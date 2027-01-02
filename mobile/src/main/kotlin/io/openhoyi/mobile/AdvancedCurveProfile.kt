package io.openhoyi.mobile

import io.openhoyi.protocol.HotSwitchFrameBuilder
import io.openhoyi.protocol.HotSwitchFramePolicy
import io.openhoyi.protocol.HotSwitchStageMode
import io.openhoyi.protocol.StartParameters
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Advanced mode (weight-first / 0x02 hot-switch) multi-stage profile supporting 1–20 stages,
 * per-stage independent pressure/flow/bloom control, and cumulative weight/time/water exits.
 *
 * Always App-only: cannot be written to physical machine lever EEPROM (`0x08`).
 */
data class AdvancedCurveProfile(
    val stages: List<Stage>,
    val compensationHundredthsGram: Int = 0,
) {
    enum class StageAction(val wireKey: String, val code: Int) {
        PRESSURE_CONSTANT("pressure_constant", 0),
        PRESSURE_FOLLOW("pressure_follow", 1),
        FLOW("flow", 2),
        BLOOM("bloom", 3);

        val isPressure: Boolean get() = this == PRESSURE_CONSTANT || this == PRESSURE_FOLLOW
        val isFlow: Boolean get() = this == FLOW
        val isBloom: Boolean get() = this == BLOOM

        fun toHotSwitchMode(): HotSwitchStageMode = when (this) {
            PRESSURE_CONSTANT -> HotSwitchStageMode.PRESSURE_CONSTANT
            PRESSURE_FOLLOW -> HotSwitchStageMode.PRESSURE_FOLLOW
            FLOW -> HotSwitchStageMode.FLOW
            BLOOM -> HotSwitchStageMode.BLOOM
        }

        companion object {
            fun fromWire(key: String): StageAction =
                entries.firstOrNull { it.wireKey == key } ?: throw IllegalArgumentException("Unknown stage action: $key")
            fun fromCode(code: Int): StageAction =
                entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Unknown stage action code: $code")
        }
    }

    enum class ExitConditionType(val wireKey: String, val code: Int) {
        WEIGHT("weight", 0),
        TIME("time", 1),
        WATER("water", 2),
        PRESSURE_OVER("pressure_over", 3),
        PRESSURE_UNDER("pressure_under", 4),
        FLOW_OVER("flow_over", 5),
        FLOW_UNDER("flow_under", 6);

        val isPressureTrigger: Boolean get() = this == PRESSURE_OVER || this == PRESSURE_UNDER
        val isFlowTrigger: Boolean get() = this == FLOW_OVER || this == FLOW_UNDER
        val isSensorTrigger: Boolean get() = isPressureTrigger || isFlowTrigger
        val isOverPolarity: Boolean get() = this == PRESSURE_OVER || this == FLOW_OVER
        val isUnderPolarity: Boolean get() = this == PRESSURE_UNDER || this == FLOW_UNDER
        val isV4Only: Boolean get() = isSensorTrigger
        val needsSafetyGuard: Boolean get() = this == WEIGHT || isSensorTrigger

        companion object {
            fun fromWire(key: String): ExitConditionType =
                entries.firstOrNull { it.wireKey == key } ?: throw IllegalArgumentException("Unknown exit condition: $key")
            fun fromCode(code: Int): ExitConditionType =
                entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Unknown exit condition code: $code")
        }
    }

    data class ExitCondition(
        val type: ExitConditionType,
        val value: Int,
    ) {
        fun validate() {
            validateExitCondition(type, value)
        }
    }

    data class Stage(
        val name: String = "",
        val action: StageAction,
        /** Tenths of bar (10..120) for pressure, tenths of mL/s (10..100) for flow, 0 for bloom. */
        val targetTenths: Int,
        val exitType: ExitConditionType,
        /**
         * WEIGHT: cumulative beverage weight in hundredths of gram (50..20000, step 10).
         * TIME: stage duration in seconds (1..120).
         * WATER: stage water volume in tenths of mL (50..3000, step 10).
         * PRESSURE_OVER / PRESSURE_UNDER: pressure threshold in tenths of bar (5..120).
         * FLOW_OVER / FLOW_UNDER: flow threshold in tenths of mL/s (5..100).
         */
        val exitValue: Int,
        /** Optional explicit timeout override in seconds (5..180); null = silent auto guard. */
        val safetyTimeoutSeconds: Int? = null,
        /** Optional explicit per-stage safety water override in mL (10..300); null = silent auto guard. */
        val safetyWaterMl: Int? = null,
        /** Optional second primary exit condition evaluated as OR (first-to-trigger). */
        val secondaryExitCondition: ExitCondition? = null,
    ) {
        val primaryExitCondition: ExitCondition
            get() = ExitCondition(exitType, exitValue)

        val primaryConditions: List<ExitCondition>
            get() = if (secondaryExitCondition != null) {
                listOf(primaryExitCondition, secondaryExitCondition)
            } else {
                listOf(primaryExitCondition)
            }

        val weightExitValue: Int?
            get() = when {
                exitType == ExitConditionType.WEIGHT -> exitValue
                secondaryExitCondition?.type == ExitConditionType.WEIGHT -> secondaryExitCondition.value
                else -> null
            }

        val isFirstDropWeight: Boolean
            get() = weightExitValue?.let { it <= FIRST_DROP_MAX_HUNDREDTHS_GRAM } == true

        val hasDeterministicExit: Boolean
            get() = primaryConditions.any { it.type == ExitConditionType.TIME || it.type == ExitConditionType.WATER }

        /** True when the stage relies on non-deterministic weight/pressure/flow triggers without a primary TIME/WATER cap. */
        val needsSafetyGuard: Boolean
            get() = primaryConditions.any { it.type.needsSafetyGuard } && !hasDeterministicExit

        val usesV4Features: Boolean
            get() = exitType.isV4Only || secondaryExitCondition != null

        fun validate() {
            require(name.length <= MAX_STAGE_NAME_LENGTH) { "Stage name exceeds $MAX_STAGE_NAME_LENGTH chars" }
            when (action) {
                StageAction.PRESSURE_CONSTANT, StageAction.PRESSURE_FOLLOW ->
                    require(targetTenths in 10..120) { "Pressure target $targetTenths outside 10..120" }
                StageAction.FLOW ->
                    require(targetTenths in 10..100) { "Flow target $targetTenths outside 10..100" }
                StageAction.BLOOM -> {
                    require(targetTenths == 0) { "Bloom stage target must be 0" }
                    require(exitType == ExitConditionType.TIME) { "Bloom stage must exit by TIME" }
                    require(secondaryExitCondition == null) { "Bloom stage cannot have secondary exit condition" }
                }
            }
            validateExitCondition(exitType, exitValue)
            secondaryExitCondition?.let { sec ->
                sec.validate()
                require(sec.type != exitType) { "Duplicate exit condition type: ${sec.type}" }
            }
            safetyTimeoutSeconds?.let {
                require(it in MIN_SAFETY_TIMEOUT_SEC..MAX_SAFETY_TIMEOUT_SEC) {
                    "Safety timeout $it outside 5..180s"
                }
            }
            safetyWaterMl?.let {
                require(it in MIN_SAFETY_WATER_ML..MAX_SAFETY_WATER_ML) {
                    "Safety water $it outside 10..300mL"
                }
            }
        }
    }

    val requiresScale: Boolean
        get() = stages.any { it.weightExitValue != null }

    /** True only when the curve uses Wave 2A v4 features (pressure/flow triggers or dual primary conditions). */
    val requiresV4ShareCodec: Boolean
        get() = stages.any { it.usesV4Features }

    val hasSensorTriggers: Boolean
        get() = stages.any { st -> st.primaryConditions.any { it.type.isSensorTrigger } }

    /** Single source of truth for cup stop weight: when final stage exits by WEIGHT, it IS the stop target. */
    val finalTargetWeightHundredthsGram: Int
        get() = stages.lastOrNull()?.weightExitValue ?: 0

    val hasPressure: Boolean get() = stages.any { it.action.isPressure }
    val hasFlow: Boolean get() = stages.any { it.action.isFlow }
    val hasBloom: Boolean get() = stages.any { it.action.isBloom }
    val isMixedMode: Boolean get() = hasPressure && hasFlow

    /** Strictly monotonic previous cumulative weight exit before [index], or 0 if none. */
    fun previousWeightExitBefore(index: Int): Int {
        for (i in (index - 1) downTo 0) {
            val w = stages.getOrNull(i)?.weightExitValue ?: continue
            return w
        }
        return 0
    }

    /** Enforces strictly increasing cumulative weight exits across all WEIGHT stages (0.1g step). */
    fun withMonotonicWeights(): AdvancedCurveProfile {
        var prevWeight = 0
        val normalized = stages.map { st ->
            when {
                st.exitType == ExitConditionType.WEIGHT -> {
                    val safe = ((st.exitValue + 5) / 10 * 10)
                        .coerceAtLeast(prevWeight + MIN_WEIGHT_EXIT_HG)
                        .coerceAtMost(MAX_WEIGHT_EXIT_HG)
                    prevWeight = safe
                    if (safe != st.exitValue) st.copy(exitValue = safe) else st
                }
                st.secondaryExitCondition?.type == ExitConditionType.WEIGHT -> {
                    val sec = st.secondaryExitCondition
                    val safe = ((sec.value + 5) / 10 * 10)
                        .coerceAtLeast(prevWeight + MIN_WEIGHT_EXIT_HG)
                        .coerceAtMost(MAX_WEIGHT_EXIT_HG)
                    prevWeight = safe
                    if (safe != sec.value) st.copy(secondaryExitCondition = sec.copy(value = safe)) else st
                }
                else -> st
            }
        }
        return if (normalized == stages) this else copy(stages = normalized)
    }

    /**
     * Deletes the stage at [index] (refusing to delete the last remaining stage), preserves strict
     * monotonic cumulative weights across remaining stages, and computes the updated selection index.
     */
    fun removeStageAt(index: Int, currentSelectedIndex: Int): Pair<AdvancedCurveProfile, Int> {
        if (stages.size <= 1 || index !in stages.indices) {
            return this to currentSelectedIndex.coerceIn(0, (stages.size - 1).coerceAtLeast(0))
        }
        val nextStages = stages.toMutableList().apply { removeAt(index) }
        val nextSelected = when {
            index < currentSelectedIndex -> (currentSelectedIndex - 1).coerceAtLeast(0)
            else -> currentSelectedIndex.coerceIn(0, nextStages.lastIndex)
        }
        return copy(stages = nextStages).withMonotonicWeights() to nextSelected
    }

    /**
     * Duplicates the stage at [index] right after itself (respecting [MAX_STAGES]) and enforces
     * monotonic cumulative weights on the cloned and subsequent weight stages.
     */
    fun duplicateStageAt(index: Int): Pair<AdvancedCurveProfile, Int> {
        if (stages.size >= MAX_STAGES || index !in stages.indices) {
            return this to index.coerceIn(0, (stages.size - 1).coerceAtLeast(0))
        }
        val source = stages[index]
        val clone = when {
            source.exitType == ExitConditionType.WEIGHT ->
                source.copy(exitValue = (source.exitValue + 500).coerceAtMost(MAX_WEIGHT_EXIT_HG))
            source.secondaryExitCondition?.type == ExitConditionType.WEIGHT ->
                source.copy(
                    secondaryExitCondition = source.secondaryExitCondition.copy(
                        value = (source.secondaryExitCondition.value + 500).coerceAtMost(MAX_WEIGHT_EXIT_HG),
                    ),
                )
            else -> source
        }
        val nextStages = stages.toMutableList().apply { add(index + 1, clone) }
        return copy(stages = nextStages).withMonotonicWeights() to (index + 1)
    }

    fun effectiveSafetyTimeoutSeconds(index: Int): Int {
        val stage = stages[index]
        stage.safetyTimeoutSeconds?.let { return it }
        val timeCond = stage.primaryConditions.firstOrNull { it.type == ExitConditionType.TIME }
        if (timeCond != null) {
            return (timeCond.value + 8).coerceIn(10, MAX_SAFETY_TIMEOUT_SEC)
        }
        val waterCond = stage.primaryConditions.firstOrNull { it.type == ExitConditionType.WATER }
        if (waterCond != null) {
            val ml = waterCond.value / 10
            val estFlow = if (stage.action.isFlow) (stage.targetTenths / 10.0).coerceAtLeast(1.0) else 2.0
            return ((ml / estFlow) * 1.8 + 10.0).roundToInt().coerceIn(15, 90)
        }
        val weightVal = stage.weightExitValue
        if (weightVal != null) {
            return if (stage.isFirstDropWeight) 18
            else {
                val prev = previousWeightExitBefore(index)
                val deltaG = ((weightVal - prev).coerceAtLeast(100)) / 100.0
                (deltaG * 1.3 + 12.0).roundToInt().coerceIn(18, 60)
            }
        }
        // Pure pressure / flow threshold stage: safe non-zero ceiling so coarse grind never deadlocks.
        return if (index == stages.lastIndex) 45 else 25
    }

    fun effectiveSafetyWaterMl(index: Int): Int {
        val stage = stages[index]
        stage.safetyWaterMl?.let { return it }
        if (stage.action.isBloom) return 15
        val waterCond = stage.primaryConditions.firstOrNull { it.type == ExitConditionType.WATER }
        if (waterCond != null) {
            return (waterCond.value / 10 + 15).coerceIn(20, MAX_SAFETY_WATER_ML)
        }
        val timeCond = stage.primaryConditions.firstOrNull { it.type == ExitConditionType.TIME }
        if (timeCond != null) {
            val estFlow = if (stage.action.isFlow) (stage.targetTenths / 10.0) else 2.5
            return (timeCond.value * estFlow + 15.0).roundToInt().coerceIn(20, 140)
        }
        val weightVal = stage.weightExitValue
        if (weightVal != null) {
            if (stage.isFirstDropWeight) return 30
            val prev = previousWeightExitBefore(index)
            val deltaG = ((weightVal - prev).coerceAtLeast(100)) / 100.0
            val wetBonus = if (index == 0 || prev == 0) 28.0 else 15.0
            return (deltaG * 1.8 + wetBonus).roundToInt().coerceIn(30, 150)
        }
        val estSec = effectiveSafetyTimeoutSeconds(index)
        val estFlow = if (stage.action.isFlow) (stage.targetTenths / 10.0) else 2.2
        return (estSec * estFlow + 15.0).roundToInt().coerceIn(30, 120)
    }

    /**
     * Summarizes total fallback duration (seconds) and water (mL) when a weight-dependent
     * advanced curve runs without a connected Bluetooth scale.
     */
    fun scaleFallbackSummary(): Pair<Int, Int> {
        var totalSec = 0
        var totalWaterMl = 0
        stages.forEachIndexed { idx, st ->
            val timeSec = st.primaryConditions.firstOrNull { it.type == ExitConditionType.TIME }?.value
                ?: effectiveSafetyTimeoutSeconds(idx)
            totalSec += timeSec
            if (!st.action.isBloom) {
                val waterMl = st.primaryConditions.firstOrNull { it.type == ExitConditionType.WATER }
                    ?.let { it.value / 10 }
                    ?: effectiveSafetyWaterMl(idx)
                totalWaterMl += waterMl
            }
        }
        return totalSec.coerceAtLeast(1) to totalWaterMl.coerceIn(15, totalSafetyWaterBudgetMl)
    }

    val totalSafetyWaterBudgetMl: Int
        get() = stages.indices.sumOf { effectiveSafetyWaterMl(it) }
            .coerceIn(30, HotSwitchFrameBuilder.MAX_SAFETY_WATER_ML)

    fun validate() {
        require(stages.size in 1..MAX_STAGES) { "Advanced curve stage count ${stages.size} outside 1..$MAX_STAGES" }
        require(compensationHundredthsGram in -10000..10000 && compensationHundredthsGram % 10 == 0) {
            "Compensation outside -10000..10000 (0.1g step)"
        }
        var lastWeight = 0
        stages.forEachIndexed { idx, stage ->
            stage.validate()
            val w = stage.weightExitValue
            if (w != null) {
                require(w > lastWeight) {
                    "Stage ${idx + 1} weight exit $w must exceed previous $lastWeight"
                }
                lastWeight = w
            }
            if (stage.needsSafetyGuard) {
                val t = effectiveSafetyTimeoutSeconds(idx)
                val water = effectiveSafetyWaterMl(idx)
                require(t in MIN_SAFETY_TIMEOUT_SEC..MAX_SAFETY_TIMEOUT_SEC) {
                    "Stage ${idx + 1} requires valid safety timeout"
                }
                require(water in MIN_SAFETY_WATER_ML..MAX_SAFETY_WATER_ML) {
                    "Stage ${idx + 1} requires valid safety water ceiling"
                }
            }
        }
        val finalWeight = finalTargetWeightHundredthsGram
        if (finalWeight > 0) {
            require(compensationHundredthsGram < finalWeight) {
                "Compensation $compensationHundredthsGram must be less than final weight $finalWeight"
            }
        }
    }

    fun buildStageParameters(
        index: Int,
        temperatureC: Int,
        remainingSafetyWaterMl: Int,
    ): StartParameters {
        val stage = stages[index]
        val clampedBudget = remainingSafetyWaterMl.coerceIn(15, HotSwitchFrameBuilder.MAX_SAFETY_WATER_ML)
        return HotSwitchFrameBuilder.build(
            mode = stage.action.toHotSwitchMode(),
            targetTenths = stage.targetTenths,
            temperatureC = temperatureC,
            remainingSafetyWaterMl = clampedBudget,
            bloomSeconds = if (stage.action.isBloom) stage.exitValue else 0,
        )
    }

    /** Checks whether [parameters] is a valid hot-switch wire frame for any stage in this profile. */
    fun permitsHotSwitchParameters(temperatureC: Int, parameters: StartParameters): Boolean {
        if (!HotSwitchFramePolicy.permits(parameters)) return false
        if (parameters.temperatureC != temperatureC) return false
        if (parameters.maximumWaterMl !in 1..totalSafetyWaterBudgetMl.coerceAtLeast(30)) return false
        return stages.indices.any { idx ->
            val expected = buildStageParameters(idx, temperatureC, parameters.maximumWaterMl)
            expected == parameters
        }
    }

    /** Produces the initial Stage-0 [CurveProfile] for library resolution and start preflight. */
    fun firstStageProfile(
        id: String,
        name: String,
        temperatureC: Int,
        scaleConnected: Boolean,
        targetOverrideHundredthsGram: Int? = null,
    ): CurveProfile? {
        if (runCatching { validate() }.isFailure) return null
        if (temperatureC !in CurveMetadataInput.temperatureRange) return null
        val params = runCatching {
            buildStageParameters(0, temperatureC, totalSafetyWaterBudgetMl)
        }.getOrNull() ?: return null
        if (!HotSwitchFramePolicy.permits(params)) return null
        val lastHasWeight = stages.last().weightExitValue != null
        val effectiveTarget = if (targetOverrideHundredthsGram != null && lastHasWeight) {
            targetOverrideHundredthsGram.coerceIn(
                (previousWeightExitBefore(stages.lastIndex) + 50).coerceAtLeast(50),
                MAX_WEIGHT_EXIT_HG,
            )
        } else finalTargetWeightHundredthsGram
        val useWeight = scaleConnected && effectiveTarget > 0
        val endLabel = when {
            effectiveTarget > 0 -> "达到目标液重后停止"
            stages.last().exitType == ExitConditionType.TIME -> "按阶段时长自动结束"
            stages.last().exitType.isSensorTrigger -> "按压力/流速阈值自动结束"
            else -> "按阶段水量自动结束"
        }
        return CurveProfile(
            id = id,
            name = name,
            endMode = endLabel,
            targetHundredthsGram = if (useWeight) effectiveTarget else 0,
            parameters = params,
            compensationHundredthsGram = if (useWeight) compensationHundredthsGram else 0,
            scaleMode = scaleConnected,
        )
    }

    /** Generates a 1..4 summary stage list so legacy summary readers never fail on Schema 4 docs. */
    fun legacySummaryStages(): List<CustomCurveDocument.Stage> =
        stages.take(4).mapIndexed { idx, st ->
            val target = when (st.action) {
                StageAction.BLOOM -> 10
                else -> st.targetTenths.coerceIn(10, 120)
            }
            val water = when (st.exitType) {
                ExitConditionType.WATER -> st.exitValue
                else -> effectiveSafetyWaterMl(idx) * 10
            }
            CustomCurveDocument.Stage(target, water)
        }

    fun toJson(): JSONObject {
        val arr = JSONArray()
        stages.forEach { st ->
            val obj = JSONObject()
                .put("name", st.name)
                .put("action", st.action.wireKey)
                .put("targetTenths", st.targetTenths)
                .put("exitType", st.exitType.wireKey)
                .put("exitValue", st.exitValue)
            st.safetyTimeoutSeconds?.let { obj.put("safetyTimeoutSeconds", it) }
            st.safetyWaterMl?.let { obj.put("safetyWaterMl", it) }
            st.secondaryExitCondition?.let { sec ->
                obj.put("secondaryExitType", sec.type.wireKey)
                obj.put("secondaryExitValue", sec.value)
            }
            arr.put(obj)
        }
        return JSONObject()
            .put("stages", arr)
            .put("compensationHundredthsGram", compensationHundredthsGram)
    }

    companion object {
        const val MAX_STAGES = 20
        const val PRESET_ID_PREFIX = "adv-preset-"
        const val MAX_STAGE_NAME_LENGTH = 40
        const val FIRST_DROP_MAX_HUNDREDTHS_GRAM = 200
        const val MIN_WEIGHT_EXIT_HG = 50
        const val MAX_WEIGHT_EXIT_HG = 20000
        const val MIN_TIME_EXIT_SEC = 1
        const val MAX_TIME_EXIT_SEC = 120
        const val MIN_WATER_EXIT_TENTHS = 50
        const val MAX_WATER_EXIT_TENTHS = 3000
        const val MIN_PRESSURE_EXIT_TENTHS = 5
        const val MAX_PRESSURE_EXIT_TENTHS = 120
        const val MIN_FLOW_EXIT_TENTHS = 5
        const val MAX_FLOW_EXIT_TENTHS = 100
        const val MIN_SAFETY_TIMEOUT_SEC = 5
        const val MAX_SAFETY_TIMEOUT_SEC = 180
        const val MIN_SAFETY_WATER_ML = 10
        const val MAX_SAFETY_WATER_ML = 300

        fun validateExitCondition(type: ExitConditionType, value: Int) {
            when (type) {
                ExitConditionType.WEIGHT ->
                    require(value in MIN_WEIGHT_EXIT_HG..MAX_WEIGHT_EXIT_HG && value % 10 == 0) {
                        "Weight exit $value outside 50..20000 (0.1g step)"
                    }
                ExitConditionType.TIME ->
                    require(value in MIN_TIME_EXIT_SEC..MAX_TIME_EXIT_SEC) {
                        "Time exit $value outside 1..120s"
                    }
                ExitConditionType.WATER ->
                    require(value in MIN_WATER_EXIT_TENTHS..MAX_WATER_EXIT_TENTHS && value % 10 == 0) {
                        "Water exit $value outside 50..3000 (1mL step)"
                    }
                ExitConditionType.PRESSURE_OVER, ExitConditionType.PRESSURE_UNDER ->
                    require(value in MIN_PRESSURE_EXIT_TENTHS..MAX_PRESSURE_EXIT_TENTHS) {
                        "Pressure exit $value outside 5..120 (0.1 bar step)"
                    }
                ExitConditionType.FLOW_OVER, ExitConditionType.FLOW_UNDER ->
                    require(value in MIN_FLOW_EXIT_TENTHS..MAX_FLOW_EXIT_TENTHS) {
                        "Flow exit $value outside 5..100 (0.1 mL/s step)"
                    }
            }
        }

        fun isPresetId(id: String): Boolean =
            id.startsWith(PRESET_ID_PREFIX) && id.removePrefix(PRESET_ID_PREFIX).matches(Regex("[a-z0-9-]+"))

        fun fromJson(obj: JSONObject): AdvancedCurveProfile {
            val keys = obj.keys().asSequence().toSet()
            require(keys == setOf("stages", "compensationHundredthsGram")) { "Unexpected advancedProfile keys" }
            val comp = CurveDocumentJson.number(obj, "compensationHundredthsGram")
            val arr = obj.getJSONArray("stages")
            require(arr.length() in 1..MAX_STAGES) { "Advanced stage count out of range" }
            val stages = (0 until arr.length()).map { i ->
                val item = arr.getJSONObject(i)
                val itemKeys = item.keys().asSequence().toSet()
                val required = setOf("name", "action", "targetTenths", "exitType", "exitValue")
                val allowed = required + setOf("safetyTimeoutSeconds", "safetyWaterMl", "secondaryExitType", "secondaryExitValue")
                require(required.all { it in itemKeys } && itemKeys.all { it in allowed }) {
                    "Unexpected advanced stage keys"
                }
                val hasSecType = item.has("secondaryExitType") && !item.isNull("secondaryExitType")
                val hasSecVal = item.has("secondaryExitValue") && !item.isNull("secondaryExitValue")
                require(hasSecType == hasSecVal) { "secondaryExitType and secondaryExitValue must appear together" }
                val secondary = if (hasSecType) {
                    ExitCondition(
                        type = ExitConditionType.fromWire(CurveDocumentJson.string(item, "secondaryExitType")),
                        value = CurveDocumentJson.number(item, "secondaryExitValue"),
                    )
                } else null
                Stage(
                    name = CurveDocumentJson.string(item, "name"),
                    action = StageAction.fromWire(CurveDocumentJson.string(item, "action")),
                    targetTenths = CurveDocumentJson.number(item, "targetTenths"),
                    exitType = ExitConditionType.fromWire(CurveDocumentJson.string(item, "exitType")),
                    exitValue = CurveDocumentJson.number(item, "exitValue"),
                    safetyTimeoutSeconds = if (item.has("safetyTimeoutSeconds") && !item.isNull("safetyTimeoutSeconds")) {
                        CurveDocumentJson.number(item, "safetyTimeoutSeconds")
                    } else null,
                    safetyWaterMl = if (item.has("safetyWaterMl") && !item.isNull("safetyWaterMl")) {
                        CurveDocumentJson.number(item, "safetyWaterMl")
                    } else null,
                    secondaryExitCondition = secondary,
                )
            }
            return AdvancedCurveProfile(stages, comp).also { it.validate() }
        }
    }
}
