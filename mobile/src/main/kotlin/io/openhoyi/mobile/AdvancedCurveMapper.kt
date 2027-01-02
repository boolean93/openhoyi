package io.openhoyi.mobile

/**
 * Lossless / guarded conversion between Traditional (stock 1–4 stage) and Advanced (1–20 stage)
 * curve models inside [CurveEditorActivity].
 */
internal object AdvancedCurveMapper {
    enum class DowngradeReason {
        TOO_MANY_STAGES,
        MIXED_PRESSURE_FLOW,
        WEIGHT_STAGE_CUTS,
        MID_TIME_STAGE_CUTS,
        SENSOR_OR_DUAL_EXITS,
        UNSUPPORTED_BLOOM_POSITION,
        SAFETY_GUARD_OVERRIDES,
    }

    data class DowngradeCheck(
        val lossless: Boolean,
        val reasons: List<DowngradeReason>,
    )

    /** Losslessly upgrades a Traditional [CustomCurveDocument] into an [AdvancedCurveProfile]. */
    fun fromTraditional(doc: CustomCurveDocument): AdvancedCurveProfile {
        doc.advancedProfile?.let { return it }
        val config = doc.configuration
        val stages = mutableListOf<AdvancedCurveProfile.Stage>()
        val isFlowCurve = doc.controlMode == CustomCurveDocument.ControlMode.FLOW
        val pressureFollow = !isFlowCurve && config?.pressureLogic == true
        val firstDuration = config?.firstDurationSeconds ?: 0
        val preinfusion = config?.preinfusionSeconds ?: 0

        doc.stages.forEachIndexed { idx, st ->
            val isFlowStage = doc.isFlowStage(idx)
            val action = when {
                isFlowStage -> AdvancedCurveProfile.StageAction.FLOW
                pressureFollow -> AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW
                else -> AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT
            }
            val target = when {
                isFlowStage -> st.target.coerceIn(10, 100)
                else -> st.target.coerceIn(10, 120)
            }
            val isLast = idx == doc.stages.lastIndex
            val (exitType, exitValue) = when {
                idx == 0 && st.waterTenthsMl == 0 && firstDuration > 0 ->
                    AdvancedCurveProfile.ExitConditionType.TIME to firstDuration.coerceIn(1, 120)
                isLast && doc.targetHundredthsGram >= AdvancedCurveProfile.MIN_WEIGHT_EXIT_HG -> {
                    val rounded = ((doc.targetHundredthsGram + 5) / 10) * 10
                    AdvancedCurveProfile.ExitConditionType.WEIGHT to
                        rounded.coerceIn(AdvancedCurveProfile.MIN_WEIGHT_EXIT_HG, AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
                }
                else -> {
                    val waterTenths = ((st.waterTenthsMl + 5) / 10) * 10
                    AdvancedCurveProfile.ExitConditionType.WATER to
                        waterTenths.coerceIn(AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS, AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS)
                }
            }
            stages += AdvancedCurveProfile.Stage(
                name = "",
                action = action,
                targetTenths = target,
                exitType = exitType,
                exitValue = exitValue,
            )
            if (idx == 0 && preinfusion > 0 && doc.stages.size >= 2) {
                stages += AdvancedCurveProfile.Stage(
                    name = "",
                    action = AdvancedCurveProfile.StageAction.BLOOM,
                    targetTenths = 0,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = preinfusion.coerceIn(1, 120),
                )
            }
        }
        val comp = ((config?.compensationHundredthsGram ?: 0) / 10) * 10
        val finalWeight = stages.lastOrNull()
            ?.takeIf { it.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT }
            ?.exitValue ?: 0
        val safeComp = if (finalWeight > 0) comp.coerceAtMost(finalWeight - 10) else comp
        return AdvancedCurveProfile(stages, safeComp).also { it.validate() }
    }

    /** Checks whether [profile] can be mapped back to Traditional (stock 1–4 stage) without losing behavior. */
    fun checkDowngrade(profile: AdvancedCurveProfile): DowngradeCheck {
        val reasons = mutableListOf<DowngradeReason>()
        val bloomIndices = profile.stages.indices.filter { profile.stages[it].action.isBloom }
        if (bloomIndices.size > 1 || (bloomIndices.size == 1 && (bloomIndices.first() != 1 || profile.stages.size < 3))) {
            reasons += DowngradeReason.UNSUPPORTED_BLOOM_POSITION
        }
        val nonBloom = profile.stages.filter { !it.action.isBloom }
        if (nonBloom.size > 4) {
            reasons += DowngradeReason.TOO_MANY_STAGES
        }
        val actions = nonBloom.map { it.action }
        val hasConst = actions.any { it == AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT }
        val hasFollow = actions.any { it == AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW }
        val hasFlow = actions.any { it == AdvancedCurveProfile.StageAction.FLOW }
        val validFlowCombo = hasFlow && !hasFollow &&
            nonBloom.drop(1).all { it.action == AdvancedCurveProfile.StageAction.FLOW } &&
            nonBloom.size in 2..4
        val validPressureCombo = !hasFlow && !(hasConst && hasFollow)
        if (!validFlowCombo && !validPressureCombo) {
            reasons += DowngradeReason.MIXED_PRESSURE_FLOW
        }
        val nonFinalStages = profile.stages.dropLast(1)
        if (nonFinalStages.any { it.weightExitValue != null }) {
            reasons += DowngradeReason.WEIGHT_STAGE_CUTS
        }
        if (profile.requiresV4ShareCodec) {
            reasons += DowngradeReason.SENSOR_OR_DUAL_EXITS
        }
        profile.stages.forEachIndexed { idx, st ->
            if (st.exitType == AdvancedCurveProfile.ExitConditionType.TIME && !st.action.isBloom && idx > 0) {
                if (DowngradeReason.MID_TIME_STAGE_CUTS !in reasons) {
                    reasons += DowngradeReason.MID_TIME_STAGE_CUTS
                }
            }
        }
        if (profile.stages.any { it.safetyTimeoutSeconds != null || it.safetyWaterMl != null }) {
            reasons += DowngradeReason.SAFETY_GUARD_OVERRIDES
        }
        return DowngradeCheck(lossless = reasons.isEmpty(), reasons = reasons)
    }

    /** Converts an [AdvancedCurveProfile] back to a valid Traditional schema-3 [CustomCurveDocument]. */
    fun toTraditionalDocument(
        id: String,
        name: String,
        temperatureC: Int,
        category: String?,
        profile: AdvancedCurveProfile,
    ): CustomCurveDocument {
        val bloomSec = profile.stages.getOrNull(1)
            ?.takeIf { it.action.isBloom }
            ?.exitValue
            ?.coerceIn(0, 127) ?: 0
        val nonBloom = profile.stages.filter { !it.action.isBloom }.take(4).ifEmpty {
            listOf(
                AdvancedCurveProfile.Stage(
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 90,
                    exitType = AdvancedCurveProfile.ExitConditionType.WATER,
                    exitValue = 400,
                )
            )
        }
        val flowStages = nonBloom.count { it.action.isFlow }
        val useFlow = flowStages > 0 && (nonBloom.size >= 2) &&
            (flowStages == nonBloom.size || (flowStages == nonBloom.size - 1 && nonBloom.first().action.isPressure))
        val firstFlow = useFlow && nonBloom.first().action.isFlow
        val pressureLogic = !useFlow && nonBloom.any { it.action == AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW }
        val firstDuration = nonBloom.firstOrNull()
            ?.takeIf { it.exitType == AdvancedCurveProfile.ExitConditionType.TIME }
            ?.exitValue
            ?.coerceIn(0, 254) ?: 0

        val mapped = nonBloom.mapIndexed { idx, st ->
            val target = if (useFlow && (idx > 0 || firstFlow)) {
                st.targetTenths.coerceIn(10, 100)
            } else if (useFlow) {
                st.targetTenths.coerceIn(5, 100)
            } else {
                st.targetTenths.coerceIn(if (idx == 0) 5 else 10, 120)
            }
            val waterTenths = when (st.exitType) {
                AdvancedCurveProfile.ExitConditionType.WATER -> ((st.exitValue + 5) / 10) * 10
                AdvancedCurveProfile.ExitConditionType.TIME -> if (idx == 0) 0 else 200
                AdvancedCurveProfile.ExitConditionType.WEIGHT,
                AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
                AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> {
                    val originalIdx = profile.stages.indexOf(st).coerceAtLeast(0)
                    (profile.effectiveSafetyWaterMl(originalIdx) * 10).coerceIn(100, 9990)
                }
            }.let { w -> if (idx > 0) w.coerceAtLeast(100) else if (firstDuration > 0) w else w.coerceAtLeast(100) }
            CustomCurveDocument.Stage(target, waterTenths.coerceAtMost(9990))
        }.let { list ->
            if (list.size == 1 && (useFlow || pressureLogic || bloomSec > 0 || firstDuration > 0)) {
                list + CustomCurveDocument.Stage(if (useFlow) 20 else 60, 200)
            } else list
        }
        val targetWeight = profile.finalTargetWeightHundredthsGram.coerceIn(0, 20000)
        val safeComp = if (targetWeight > 0) {
            profile.compensationHundredthsGram.coerceIn(-10000, targetWeight - 10)
        } else 0
        val config = CustomCurveDocument.Configuration(
            pressureLogic = pressureLogic,
            variableFlowLogic = useFlow,
            firstSegmentFlowMode = firstFlow,
            preinfusionSeconds = if (mapped.size >= 2) bloomSec else 0,
            firstDurationSeconds = firstDuration,
            compensationHundredthsGram = safeComp,
            inactiveStages = List(4 - mapped.size) { CustomCurveDocument.Stage(0, 0) },
        )
        return CustomCurveDocument(
            id = if (AdvancedCurveProfile.isPresetId(id)) CustomCurveDocument.newId() else id,
            name = name.ifBlank { "Curve" },
            temperatureC = temperatureC.coerceIn(CurveMetadataInput.temperatureRange),
            targetHundredthsGram = targetWeight,
            controlMode = if (useFlow) CustomCurveDocument.ControlMode.FLOW else CustomCurveDocument.ControlMode.PRESSURE,
            stages = mapped,
            totalWaterLimitMl = mapped.sumOf { it.waterTenthsMl } / 10,
            configuration = config,
            category = category,
            advancedProfile = null,
        ).also { it.validate() }
    }
}
