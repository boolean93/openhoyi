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
        WATER("water", 2);

        companion object {
            fun fromWire(key: String): ExitConditionType =
                entries.firstOrNull { it.wireKey == key } ?: throw IllegalArgumentException("Unknown exit condition: $key")
            fun fromCode(code: Int): ExitConditionType =
                entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Unknown exit condition code: $code")
        }
    }

    data class Stage(
        val name: String = "",
        val action: StageAction,
        /** Tenths of bar (10..120) for pressure, tenths of mL/s (10..100) for flow, 0 for bloom. */
        val targetTenths: Int,
        val exitType: ExitConditionType,
        /**
         * WEIGHT: cumulative beverage weight in hundredths of gram (50..20000).
         * TIME: stage duration in seconds (1..120).
         * WATER: stage water volume in tenths of mL (50..3000, multiple of 10).
         */
        val exitValue: Int,
        /** Optional explicit timeout override in seconds (5..180); null = silent auto guard. */
        val safetyTimeoutSeconds: Int? = null,
        /** Optional explicit per-stage safety water override in mL (10..300); null = silent auto guard. */
        val safetyWaterMl: Int? = null,
    ) {
        val isFirstDropWeight: Boolean
            get() = exitType == ExitConditionType.WEIGHT && exitValue <= FIRST_DROP_MAX_HUNDREDTHS_GRAM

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
                }
            }
            when (exitType) {
                ExitConditionType.WEIGHT ->
                    require(exitValue in MIN_WEIGHT_EXIT_HG..MAX_WEIGHT_EXIT_HG && exitValue % 10 == 0) {
                        "Weight exit $exitValue outside 50..20000 (0.1g step)"
                    }
                ExitConditionType.TIME ->
                    require(exitValue in MIN_TIME_EXIT_SEC..MAX_TIME_EXIT_SEC) {
                        "Time exit $exitValue outside 1..120s"
                    }
                ExitConditionType.WATER ->
                    require(exitValue in MIN_WATER_EXIT_TENTHS..MAX_WATER_EXIT_TENTHS && exitValue % 10 == 0) {
                        "Water exit $exitValue outside 50..3000 (1mL step)"
                    }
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
        get() = stages.any { it.exitType == ExitConditionType.WEIGHT }

    /** Single source of truth for cup stop weight: when final stage exits by WEIGHT, it IS the stop target. */
    val finalTargetWeightHundredthsGram: Int
        get() = stages.lastOrNull()?.takeIf { it.exitType == ExitConditionType.WEIGHT }?.exitValue ?: 0

    val hasPressure: Boolean get() = stages.any { it.action.isPressure }
    val hasFlow: Boolean get() = stages.any { it.action.isFlow }
    val hasBloom: Boolean get() = stages.any { it.action.isBloom }
    val isMixedMode: Boolean get() = hasPressure && hasFlow

    /** Strictly monotonic previous cumulative weight exit before [index], or 0 if none. */
    fun previousWeightExitBefore(index: Int): Int {
        for (i in (index - 1) downTo 0) {
            val stage = stages.getOrNull(i) ?: continue
            if (stage.exitType == ExitConditionType.WEIGHT) return stage.exitValue
        }
        return 0
    }

    /** Enforces strictly increasing cumulative weight exits across all WEIGHT stages (0.1g step). */
    fun withMonotonicWeights(): AdvancedCurveProfile {
        var prevWeight = 0
        val normalized = stages.map { st ->
            if (st.exitType == ExitConditionType.WEIGHT) {
                val safe = ((st.exitValue + 5) / 10 * 10)
                    .coerceAtLeast(prevWeight + MIN_WEIGHT_EXIT_HG)
                    .coerceAtMost(MAX_WEIGHT_EXIT_HG)
                prevWeight = safe
                if (safe != st.exitValue) st.copy(exitValue = safe) else st
            } else st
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
        val clone = if (source.exitType == ExitConditionType.WEIGHT) {
            source.copy(exitValue = (source.exitValue + 500).coerceAtMost(MAX_WEIGHT_EXIT_HG))
        } else source
        val nextStages = stages.toMutableList().apply { add(index + 1, clone) }
        return copy(stages = nextStages).withMonotonicWeights() to (index + 1)
    }

    fun effectiveSafetyTimeoutSeconds(index: Int): Int {
        val stage = stages[index]
        stage.safetyTimeoutSeconds?.let { return it }
        return when (stage.exitType) {
            ExitConditionType.TIME -> (stage.exitValue + 8).coerceIn(10, MAX_SAFETY_TIMEOUT_SEC)
            ExitConditionType.WATER -> {
                val ml = stage.exitValue / 10
                val estFlow = if (stage.action.isFlow) (stage.targetTenths / 10.0).coerceAtLeast(1.0) else 2.0
                ((ml / estFlow) * 1.8 + 10.0).roundToInt().coerceIn(15, 90)
            }
            ExitConditionType.WEIGHT -> {
                if (stage.isFirstDropWeight) 18
                else {
                    val prev = previousWeightExitBefore(index)
                    val deltaG = ((stage.exitValue - prev).coerceAtLeast(100)) / 100.0
                    (deltaG * 1.3 + 12.0).roundToInt().coerceIn(18, 60)
                }
            }
        }
    }

    fun effectiveSafetyWaterMl(index: Int): Int {
        val stage = stages[index]
        stage.safetyWaterMl?.let { return it }
        return when {
            stage.action.isBloom -> 15
            stage.exitType == ExitConditionType.WATER ->
                (stage.exitValue / 10 + 15).coerceIn(20, MAX_SAFETY_WATER_ML)
            stage.exitType == ExitConditionType.TIME -> {
                val estFlow = if (stage.action.isFlow) (stage.targetTenths / 10.0) else 2.5
                (stage.exitValue * estFlow + 15.0).roundToInt().coerceIn(20, 140)
            }
            stage.isFirstDropWeight -> 30
            else -> {
                val prev = previousWeightExitBefore(index)
                val deltaG = ((stage.exitValue - prev).coerceAtLeast(100)) / 100.0
                val wetBonus = if (index == 0 || prev == 0) 28.0 else 15.0
                (deltaG * 1.8 + wetBonus).roundToInt().coerceIn(30, 150)
            }
        }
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
            if (stage.exitType == ExitConditionType.WEIGHT) {
                require(stage.exitValue > lastWeight) {
                    "Stage ${idx + 1} weight exit ${stage.exitValue} must exceed previous $lastWeight"
                }
                lastWeight = stage.exitValue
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
        val effectiveTarget = if (targetOverrideHundredthsGram != null && stages.last().exitType == ExitConditionType.WEIGHT) {
            targetOverrideHundredthsGram.coerceIn(
                (previousWeightExitBefore(stages.lastIndex) + 50).coerceAtLeast(50),
                MAX_WEIGHT_EXIT_HG,
            )
        } else finalTargetWeightHundredthsGram
        val useWeight = scaleConnected && effectiveTarget > 0
        val endLabel = when {
            effectiveTarget > 0 -> "达到目标液重后停止"
            stages.last().exitType == ExitConditionType.TIME -> "按阶段时长自动结束"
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
        stages.take(4).map { st ->
            val target = when (st.action) {
                StageAction.BLOOM -> 10
                else -> st.targetTenths.coerceIn(10, 120)
            }
            val water = when (st.exitType) {
                ExitConditionType.WATER -> st.exitValue
                else -> effectiveSafetyWaterMl(stages.indexOf(st).coerceAtLeast(0)) * 10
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
        const val MIN_SAFETY_TIMEOUT_SEC = 5
        const val MAX_SAFETY_TIMEOUT_SEC = 180
        const val MIN_SAFETY_WATER_ML = 10
        const val MAX_SAFETY_WATER_ML = 300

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
                val allowed = required + setOf("safetyTimeoutSeconds", "safetyWaterMl")
                require(required.all { it in itemKeys } && itemKeys.all { it in allowed }) {
                    "Unexpected advanced stage keys"
                }
                Stage(
                    name = CurveDocumentJson.string(item, "name"),
                    action = StageAction.fromWire(CurveDocumentJson.string(item, "action")),
                    targetTenths = CurveDocumentJson.number(item, "targetTenths"),
                    exitType = ExitConditionType.fromWire(CurveDocumentJson.string(item, "exitType")),
                    exitValue = CurveDocumentJson.number(item, "exitValue"),
                    safetyTimeoutSeconds = if (item.has("safetyTimeoutSeconds")) {
                        CurveDocumentJson.number(item, "safetyTimeoutSeconds")
                    } else null,
                    safetyWaterMl = if (item.has("safetyWaterMl")) {
                        CurveDocumentJson.number(item, "safetyWaterMl")
                    } else null,
                )
            }
            return AdvancedCurveProfile(stages, comp).also { it.validate() }
        }
    }
}
