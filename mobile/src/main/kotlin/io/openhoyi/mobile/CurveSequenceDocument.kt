package io.openhoyi.mobile

import io.openhoyi.protocol.CustomCurveStartPolicy
import io.openhoyi.protocol.CustomPressureStartPolicy
import io.openhoyi.protocol.StartParameters
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shareable multi-curve choreography & parametric Auto Pour-Over recipe.
 *
 * Each step compiles to a standard validated temporary slot-7 [StartParameters] frame,
 * orchestrated sequentially by the app with explicit drawdown waits between runs.
 * Never carries raw wire bytes, device identities, or hardware-lever overwrite authority.
 */
data class CurveSequenceDocument(
    val id: String,
    val name: String,
    val targetHundredthsGram: Int,
    val mode: Mode,
    val autoPour: AutoPourConfig? = null,
    val customGroup: CustomGroupConfig? = null,
    /** Optional persisted reference dry coffee dose in tenths of a gram (50..500, e.g. 150 = 15.0 g). */
    val doseTenthsGram: Int? = null,
    /** Optional persisted brew preparation / reference note (e.g. grind, bypass, source notes). */
    val brewNote: String? = null,
) {
    enum class Mode { AUTO_POUR, CUSTOM_GROUP }

    data class AutoPourConfig(
        val pours: Int = 5,
        val waterPerPourMl: Int = 45,
        /** Null means identical to [waterPerPourMl] ("same"). */
        val firstPourMl: Int? = null,
        /** Tenths of mL/s, e.g. 40 = 4.0 mL/s. */
        val flowTenthsMlPerSecond: Int = 40,
        /** Target start-to-start period in seconds (e.g. 30 s). */
        val cycleEverySeconds: Int = 30,
        /** Optional custom bloom cycle period in seconds; null uses [cycleEverySeconds]. */
        val firstCycleSeconds: Int? = null,
        val startTemperatureC: Int = 93,
        /** Optional stepped boiler target for later pours; null keeps [startTemperatureC]. */
        val laterTemperatureC: Int? = null,
        /** 1-based pour index (2..pours) at which [laterTemperatureC] takes effect. */
        val changeAtPour: Int = 3,
        /** Reference dry coffee dose in tenths of a gram (e.g. 150 = 15.0 g). */
        val doseTenthsGram: Int = 150,
    ) {
        val effectiveFirstPourMl: Int get() = firstPourMl ?: waterPerPourMl
        val effectiveFirstCycleSeconds: Int get() = firstCycleSeconds ?: cycleEverySeconds
        val totalWaterMl: Int get() = effectiveFirstPourMl + (pours - 1) * waterPerPourMl
        fun pourWaterMl(indexZeroBased: Int): Int = if (indexZeroBased == 0) effectiveFirstPourMl else waterPerPourMl
        fun pourDurationSeconds(indexZeroBased: Int): Int =
            max(1, (pourWaterMl(indexZeroBased) * 10.0 / flowTenthsMlPerSecond).roundToInt())
        fun cyclePeriodSeconds(indexZeroBased: Int): Int =
            if (indexZeroBased == 0) effectiveFirstCycleSeconds else cycleEverySeconds
        fun temperatureForPour(indexZeroBased: Int): Int {
            val later = laterTemperatureC ?: return startTemperatureC
            return if (indexZeroBased + 1 >= changeAtPour) later else startTemperatureC
        }
        val temperatureChangeSeconds: Int? get() {
            if (laterTemperatureC == null || laterTemperatureC == startTemperatureC) return null
            var elapsed = 0
            for (i in 0 until (changeAtPour - 1).coerceAtLeast(1)) {
                elapsed += max(pourDurationSeconds(i) + MIN_SETTLE_SECONDS, cyclePeriodSeconds(i))
            }
            return elapsed
        }
    }

    data class GroupStep(
        val sourceCurveId: String? = null,
        val stepName: String,
        val curve: CustomCurveDocument,
        val repeatCount: Int = 1,
        val restAfterSeconds: Int = 15,
    )

    data class CustomGroupConfig(
        val steps: List<GroupStep>,
        val groupRepeatCount: Int = 1,
    )

    data class PlannedRun(
        val index: Int,
        val totalRuns: Int,
        val title: String,
        val parameters: StartParameters,
        val desiredTemperatureC: Int,
        val stepBoilerTemperatureTo: Int?,
        val plannedWaterMl: Int,
        val estimatedPourSeconds: Int,
        /** Minimum drawdown rest after the machine reports idle following this pour. */
        val minRestAfterSeconds: Int,
        /** Optional start-to-start rhythm period from the start of this pour to the next pour. */
        val cyclePeriodSeconds: Int?,
        val maxPressureTenthsBar: Int,
        /**
         * True when this run packs post-pour drawdown rest into firmware `state 2` (`preinfusionSeconds`)
         * with `firstFlowTenths = plannedWaterMl * 10` and `maximumWaterMl = plannedWaterMl`, so the
         * boiler stays in aggressive extraction PI (`run_state == 2`) while the pump is stopped and
         * `state 3` finishes immediately on `V >= maximumWaterMl`.
         */
        val hasInCurveRestBloom: Boolean = false,
    )

    internal data class TimelineSegment(
        val startSeconds: Float,
        val endSeconds: Float,
        val unit: CurveStageParameters.Unit,
        val targetTenths: Int,
        val temperatureC: Int,
        val runIndex: Int,
        val isRest: Boolean,
    )

    val isPreset: Boolean get() = isPresetId(id)
    val isUserEditable: Boolean get() = isUserId(id)
    val effectiveDoseTenthsGram: Int? get() = autoPour?.doseTenthsGram ?: doseTenthsGram

    fun validate() {
        require(isSequenceId(id)) { "Invalid sequence ID: $id" }
        require(name.isNotBlank() && name.length <= 100) { "Invalid sequence name" }
        require(targetHundredthsGram in 0..60000 && targetHundredthsGram % 10 == 0) { "Invalid sequence target weight" }
        require(doseTenthsGram == null || doseTenthsGram in 50..500) { "Dose must be 5.0..50.0 g" }
        require(brewNote == null || (brewNote.isNotBlank() && brewNote.length <= MAX_BREW_NOTE_CHARS)) {
            "Invalid brew note"
        }
        when (mode) {
            Mode.AUTO_POUR -> {
                require(customGroup == null) { "AUTO_POUR must not carry customGroup" }
                val c = requireNotNull(autoPour) { "AUTO_POUR requires autoPour config" }
                require(c.pours in 2..10) { "Pours must be 2..10" }
                require(c.waterPerPourMl in 10..200) { "Water per pour must be 10..200 mL" }
                require(c.firstPourMl == null || c.firstPourMl in 10..200) { "First pour must be 10..200 mL" }
                require(c.flowTenthsMlPerSecond in 10..100) { "Flow must be 1.0..10.0 mL/s" }
                require(c.cycleEverySeconds in 10..180) { "Cycle interval must be 10..180 s" }
                require(c.firstCycleSeconds == null || c.firstCycleSeconds in 10..180) { "First cycle must be 10..180 s" }
                require(c.startTemperatureC in CurveMetadataInput.temperatureRange) { "Invalid start temperature" }
                require(c.laterTemperatureC == null || c.laterTemperatureC in CurveMetadataInput.temperatureRange) { "Invalid later temperature" }
                require(c.changeAtPour in 2..c.pours) { "changeAtPour must be 2..pours" }
                require(c.doseTenthsGram in 50..500) { "Dose must be 5.0..50.0 g" }
                require(c.totalWaterMl in 20..1600) { "Total water out of range" }
            }
            Mode.CUSTOM_GROUP -> {
                require(autoPour == null) { "CUSTOM_GROUP must not carry autoPour" }
                val g = requireNotNull(customGroup) { "CUSTOM_GROUP requires customGroup config" }
                require(g.steps.size in 1..MAX_GROUP_STEPS) { "Steps must be 1..$MAX_GROUP_STEPS" }
                require(g.groupRepeatCount in 1..5) { "Group repeat must be 1..5" }
                var expanded = 0
                g.steps.forEach { step ->
                    require(step.stepName.isNotBlank() && step.stepName.length <= 100)
                    require(step.sourceCurveId == null || step.sourceCurveId.length in 1..128)
                    require(step.repeatCount in 1..10)
                    require(step.restAfterSeconds in MIN_SETTLE_SECONDS..180)
                    step.curve.validate()
                    require(CustomCurveAdapter.profile(step.curve, false, 7) != null) {
                        "Step curve is not executable on slot 7"
                    }
                    expanded += step.repeatCount
                }
                val totalRuns = expanded * g.groupRepeatCount
                require(totalRuns in 2..20) { "Total sequence runs must be 2..20" }
            }
        }
        val runs = buildRuns()
        require(runs.size in 2..20)
        runs.forEach { run ->
            require(CustomCurveStartPolicy.permits(run.parameters) || CustomPressureStartPolicy.permits(run.parameters)) {
                "Compiled run ${run.index} violates start policy"
            }
        }
    }

    fun buildRuns(): List<PlannedRun> = when (mode) {
        Mode.AUTO_POUR -> {
            val c = requireNotNull(autoPour)
            (0 until c.pours).map { index ->
                val waterMl = c.pourWaterMl(index)
                val firstMl = max(1, waterMl / 2)
                val secondMl = max(1, waterMl - firstMl)
                val tempC = c.temperatureForPour(index)
                val prevTempC = if (index == 0) c.startTemperatureC else c.temperatureForPour(index - 1)
                val nextTempC = if (index < c.pours - 1) c.temperatureForPour(index + 1) else null
                val stepTempTo = tempC.takeIf { index > 0 && tempC != prevTempC }
                val pourSec = c.pourDurationSeconds(index)
                val cycleSec = if (index < c.pours - 1) max(pourSec + MIN_SETTLE_SECONDS, c.cyclePeriodSeconds(index)) else null
                val minRest = if (index < c.pours - 1) max(MIN_SETTLE_SECONDS, (cycleSec ?: 0) - pourSec) else 0
                // Pack drawdown rest into firmware `state 2` (bloom) for non-cooling pours so the
                // boiler stays in aggressive extraction PI (`run_state == 2`) instead of slow idle PI,
                // leaving `BLOOM_HANDOVER_SECONDS` for idle end-confirmation and clean next-pour dispatch.
                val bloomSec = if (nextTempC != null && nextTempC >= tempC) {
                    (minRest - BLOOM_HANDOVER_SECONDS).coerceIn(0, 127)
                } else 0
                val useInCurveBloom = bloomSec > 0
                val params = StartParameters(
                    pressureLogic = false,
                    variableFlowLogic = true,
                    segmentCount = 2,
                    slot = 7,
                    temperatureC = tempC,
                    maximumWaterMl = waterMl,
                    firstSegmentFlowMode = true,
                    preinfusionSeconds = bloomSec,
                    target1 = c.flowTenthsMlPerSecond,
                    target2 = if (useInCurveBloom) 10 else c.flowTenthsMlPerSecond,
                    target3 = 0,
                    target4 = 0,
                    firstFlowTenths = if (useInCurveBloom) waterMl * 10 else firstMl * 10,
                    firstDurationSeconds = 0,
                    secondFlowTenths = if (useInCurveBloom) 10 else secondMl * 10,
                    thirdFlowTenths = 0,
                    fourthFlowTenths = 0,
                )
                PlannedRun(
                    index = index,
                    totalRuns = c.pours,
                    title = "${index + 1}/${c.pours}",
                    parameters = params,
                    desiredTemperatureC = tempC,
                    stepBoilerTemperatureTo = stepTempTo,
                    plannedWaterMl = waterMl,
                    estimatedPourSeconds = pourSec,
                    minRestAfterSeconds = minRest,
                    cyclePeriodSeconds = cycleSec,
                    maxPressureTenthsBar = 0,
                    hasInCurveRestBloom = useInCurveBloom,
                )
            }
        }
        Mode.CUSTOM_GROUP -> {
            val g = requireNotNull(customGroup)
            data class RawStep(val name: String, val curve: CustomCurveDocument, val restAfter: Int)
            val expanded = mutableListOf<RawStep>()
            repeat(g.groupRepeatCount) {
                g.steps.forEach { step ->
                    repeat(step.repeatCount) {
                        expanded += RawStep(step.stepName, step.curve, step.restAfterSeconds)
                    }
                }
            }
            expanded.mapIndexed { index, raw ->
                val baseProfile = requireNotNull(CustomCurveAdapter.profile(raw.curve, scaleConnected = false, slot = 7))
                val preview = CurveStageParameters.preview(raw.curve)
                val maxPressure = preview.stages
                    .filter { it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
                    .maxOfOrNull { it.target } ?: 0
                val waterMl = raw.curve.totalWaterLimitMl ?: max(1, raw.curve.assignedWaterTenthsMl / 10)
                val estimatedSec = estimateCurveDurationSeconds(raw.curve)
                val prevTemp = if (index == 0) raw.curve.temperatureC else expanded[index - 1].curve.temperatureC
                val stepTempTo = raw.curve.temperatureC.takeIf { index > 0 && it != prevTemp }
                val rest = if (index < expanded.lastIndex) raw.restAfter else 0
                PlannedRun(
                    index = index,
                    totalRuns = expanded.size,
                    title = "${index + 1}/${expanded.size} · ${raw.name}",
                    parameters = baseProfile.parameters,
                    desiredTemperatureC = raw.curve.temperatureC,
                    stepBoilerTemperatureTo = stepTempTo,
                    plannedWaterMl = waterMl,
                    estimatedPourSeconds = estimatedSec,
                    minRestAfterSeconds = rest,
                    cyclePeriodSeconds = null,
                    maxPressureTenthsBar = maxPressure,
                )
            }
        }
    }

    val totalRunsCount: Int get() = buildRuns().size
    val totalPlannedWaterMl: Int get() = buildRuns().sumOf { it.plannedWaterMl }
    val initialTemperatureC: Int get() = buildRuns().first().desiredTemperatureC
    val finalTemperatureC: Int get() = buildRuns().last().desiredTemperatureC
    val minTemperatureC: Int get() = buildRuns().minOf { it.desiredTemperatureC }
    val maxTemperatureC: Int get() = buildRuns().maxOf { it.desiredTemperatureC }

    val estimatedTotalSeconds: Int get() {
        val runs = buildRuns()
        var seconds = 0
        runs.forEachIndexed { index, run ->
            if (index < runs.lastIndex) {
                seconds += run.cyclePeriodSeconds ?: (run.estimatedPourSeconds + run.minRestAfterSeconds)
            } else {
                seconds += run.estimatedPourSeconds
            }
        }
        return max(1, seconds)
    }

    /** Highest pressure target in tenths of a bar across all steps (0 for pure flow pour-over). */
    val maxPressureTenthsBar: Int get() = buildRuns().maxOfOrNull { it.maxPressureTenthsBar } ?: 0

    /**
     * HOYI opens the 3-way solenoid valve to release grouphead pressure after every sub-curve.
     * Any step above 2.0 bar risks fracturing an espresso puck and causing severe channeling.
     */
    val hasHighPressureChannelingRisk: Boolean get() = maxPressureTenthsBar > HIGH_PRESSURE_WARNING_TENTHS_BAR

    fun firstStepProfile(scaleConnected: Boolean): CurveProfile? {
        if (runCatching { validate() }.isFailure) return null
        val runs = buildRuns()
        val first = runs.firstOrNull() ?: return null
        val effectiveTarget = if (scaleConnected) targetHundredthsGram else 0
        return CurveProfile(
            id = id,
            name = name,
            endMode = if (effectiveTarget > 0) "达到总目标液重或完成全部编排段后结束" else "按各段设定水量依次自动完成",
            targetHundredthsGram = effectiveTarget,
            parameters = first.parameters,
            compensationHundredthsGram = 0,
            scaleMode = scaleConnected,
        )
    }

    internal fun timelineSegments(): List<TimelineSegment> {
        val segments = mutableListOf<TimelineSegment>()
        var cursor = 0f
        when (mode) {
            Mode.AUTO_POUR -> {
                val c = requireNotNull(autoPour)
                val runs = buildRuns()
                runs.forEachIndexed { index, run ->
                    val pourSec = (c.pourWaterMl(index) * 10f / c.flowTenthsMlPerSecond).coerceAtLeast(1f)
                    segments += TimelineSegment(
                        startSeconds = cursor,
                        endSeconds = cursor + pourSec,
                        unit = CurveStageParameters.Unit.FLOW_ML_PER_SECOND,
                        targetTenths = c.flowTenthsMlPerSecond,
                        temperatureC = run.desiredTemperatureC,
                        runIndex = index,
                        isRest = false,
                    )
                    cursor += pourSec
                    if (index < runs.lastIndex) {
                        val period = max(pourSec + MIN_SETTLE_SECONDS, c.cyclePeriodSeconds(index).toFloat())
                        val restSec = (period - pourSec).coerceAtLeast(MIN_SETTLE_SECONDS.toFloat())
                        segments += TimelineSegment(
                            startSeconds = cursor,
                            endSeconds = cursor + restSec,
                            unit = CurveStageParameters.Unit.FLOW_ML_PER_SECOND,
                            targetTenths = 0,
                            temperatureC = run.desiredTemperatureC,
                            runIndex = index,
                            isRest = true,
                        )
                        cursor += restSec
                    }
                }
            }
            Mode.CUSTOM_GROUP -> {
                val g = requireNotNull(customGroup)
                val expanded = mutableListOf<GroupStep>()
                repeat(g.groupRepeatCount) {
                    g.steps.forEach { step -> repeat(step.repeatCount) { expanded += step } }
                }
                expanded.forEachIndexed { runIndex, step ->
                    val preview = CurveStageParameters.preview(step.curve)
                    step.curve.stages.forEachIndexed { stageIndex, stage ->
                        val unit = preview.stages[stageIndex].unit
                        val stageSec = when (unit) {
                            CurveStageParameters.Unit.FLOW_ML_PER_SECOND ->
                                (stage.waterTenthsMl.toFloat() / stage.target.coerceAtLeast(10)).coerceAtLeast(1f)
                            else -> (stage.waterTenthsMl / 25f).coerceAtLeast(2f)
                        }
                        segments += TimelineSegment(
                            startSeconds = cursor,
                            endSeconds = cursor + stageSec,
                            unit = unit,
                            targetTenths = stage.target,
                            temperatureC = step.curve.temperatureC,
                            runIndex = runIndex,
                            isRest = false,
                        )
                        cursor += stageSec
                    }
                    if (runIndex < expanded.lastIndex) {
                        val restUnit = preview.stages.lastOrNull()?.unit ?: CurveStageParameters.Unit.FLOW_ML_PER_SECOND
                        val restSec = step.restAfterSeconds.toFloat()
                        segments += TimelineSegment(
                            startSeconds = cursor,
                            endSeconds = cursor + restSec,
                            unit = restUnit,
                            targetTenths = 0,
                            temperatureC = step.curve.temperatureC,
                            runIndex = runIndex,
                            isRest = true,
                        )
                        cursor += restSec
                    }
                }
            }
        }
        return segments
    }

    /** Compact pulse preview for CurveLibrarySparklineView across library rows and Home shortcuts. */
    internal fun sparklinePreview(): CurveStageParameters.Preview {
        val stages = mutableListOf<CurveStageParameters.Stage>()
        timelineSegments().forEach { seg ->
            if (seg.isRest) {
                stages += CurveStageParameters.Stage(0, seg.unit)
            } else {
                stages += CurveStageParameters.Stage(seg.targetTenths.coerceIn(0, 255), seg.unit)
            }
        }
        return CurveStageParameters.Preview(stages.take(24))
    }

    /** Convert an AUTO_POUR sequence into explicit per-pour steps for asymmetric editing. */
    fun toCustomGroupDocument(newId: String = id): CurveSequenceDocument {
        if (mode == Mode.CUSTOM_GROUP) return copy(id = newId)
        val c = requireNotNull(autoPour)
        val runs = buildRuns()
        val steps = runs.mapIndexed { index, run ->
            val waterMl = c.pourWaterMl(index)
            val firstHalf = max(1, waterMl / 2) * 10
            val secondHalf = max(1, waterMl - max(1, waterMl / 2)) * 10
            val stepCurve = CustomCurveDocument(
                id = "draft-${UUID.nameUUIDFromBytes("$id-pour-$index".toByteArray(Charsets.UTF_8))}",
                name = "$name #${index + 1}",
                temperatureC = run.desiredTemperatureC,
                targetHundredthsGram = 0,
                controlMode = CustomCurveDocument.ControlMode.FLOW,
                stages = listOf(
                    CustomCurveDocument.Stage(c.flowTenthsMlPerSecond, firstHalf),
                    CustomCurveDocument.Stage(c.flowTenthsMlPerSecond, secondHalf),
                ),
                totalWaterLimitMl = waterMl,
                configuration = CustomCurveDocument.Configuration(
                    pressureLogic = false,
                    variableFlowLogic = true,
                    firstSegmentFlowMode = true,
                    preinfusionSeconds = 0,
                    firstDurationSeconds = 0,
                    compensationHundredthsGram = 0,
                    inactiveStages = listOf(CustomCurveDocument.Stage(0, 0), CustomCurveDocument.Stage(0, 0)),
                ),
            )
            GroupStep(
                sourceCurveId = null,
                stepName = String.format(Locale.ROOT, "P%d (%d mL)", index + 1, waterMl),
                curve = stepCurve,
                repeatCount = 1,
                restAfterSeconds = run.minRestAfterSeconds.coerceIn(MIN_SETTLE_SECONDS, 180),
            )
        }
        return CurveSequenceDocument(
            id = newId,
            name = name,
            targetHundredthsGram = targetHundredthsGram,
            mode = Mode.CUSTOM_GROUP,
            customGroup = CustomGroupConfig(steps = steps, groupRepeatCount = 1),
            doseTenthsGram = c.doseTenthsGram,
            brewNote = brewNote,
        ).also { it.validate() }
    }

    fun encode(): String {
        validate()
        return toJson().toString()
    }

    internal fun toJson(): JSONObject {
        val root = JSONObject()
            .put("schema", 1)
            .put("kind", KIND)
            .put("id", id)
            .put("name", name)
            .put("targetHundredthsGram", targetHundredthsGram)
            .put("mode", when (mode) { Mode.AUTO_POUR -> "auto-pour"; Mode.CUSTOM_GROUP -> "custom-group" })
        doseTenthsGram?.let { root.put("doseTenthsGram", it) }
        brewNote?.let { root.put("brewNote", it) }
        when (mode) {
            Mode.AUTO_POUR -> {
                val c = requireNotNull(autoPour)
                root.put("autoPour", JSONObject()
                    .put("pours", c.pours)
                    .put("waterPerPourMl", c.waterPerPourMl)
                    .put("firstPourMl", c.firstPourMl ?: JSONObject.NULL)
                    .put("flowTenthsMlPerSecond", c.flowTenthsMlPerSecond)
                    .put("cycleEverySeconds", c.cycleEverySeconds)
                    .put("firstCycleSeconds", c.firstCycleSeconds ?: JSONObject.NULL)
                    .put("startTemperatureC", c.startTemperatureC)
                    .put("laterTemperatureC", c.laterTemperatureC ?: JSONObject.NULL)
                    .put("changeAtPour", c.changeAtPour)
                    .put("doseTenthsGram", c.doseTenthsGram))
            }
            Mode.CUSTOM_GROUP -> {
                val g = requireNotNull(customGroup)
                val steps = JSONArray()
                g.steps.forEach { step ->
                    steps.put(JSONObject()
                        .put("sourceCurveId", step.sourceCurveId ?: JSONObject.NULL)
                        .put("stepName", step.stepName)
                        .put("curve", step.curve.toJson())
                        .put("repeatCount", step.repeatCount)
                        .put("restAfterSeconds", step.restAfterSeconds))
                }
                root.put("customGroup", JSONObject()
                    .put("groupRepeatCount", g.groupRepeatCount)
                    .put("steps", steps))
            }
        }
        return root
    }

    companion object {
        const val KIND = "openhoyi.curve-sequence"
        const val MAX_BYTES = 128 * 1024
        const val MIN_SETTLE_SECONDS = 4
        /** Reserved handover budget (~3 s idle confirmation + 1 s settle) after in-curve bloom ends. */
        const val BLOOM_HANDOVER_SECONDS = MIN_SETTLE_SECONDS
        /** Brief idle settle floor when the run already completed an observed in-curve bloom pause. */
        const val POST_BLOOM_SETTLE_SECONDS = 1
        const val MAX_GROUP_STEPS = 10
        const val MAX_BREW_NOTE_CHARS = 500
        const val HIGH_PRESSURE_WARNING_TENTHS_BAR = 20

        fun newId(): String = "seq-${UUID.randomUUID()}"

        fun isUserId(value: String): Boolean = value.startsWith("seq-") && !value.startsWith("seq-preset-") &&
            runCatching { UUID.fromString(value.removePrefix("seq-")).toString() == value.removePrefix("seq-") }
                .getOrDefault(false)

        fun isPresetId(value: String): Boolean =
            value.matches(Regex("seq-preset-[a-z0-9]+(?:-[a-z0-9]+)*"))

        fun isSequenceId(value: String): Boolean = isUserId(value) || isPresetId(value)

        fun fingerprint(document: CurveSequenceDocument): String {
            document.validate()
            val canonical = JSONArray().put(document.toJson())
            return MessageDigest.getInstance("SHA-256")
                .digest(canonical.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        fun decode(raw: String): CurveSequenceDocument {
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "Sequence document too large" }
            return fromJson(CurveDocumentJson.objectFrom(raw))
        }

        internal fun fromJson(root: JSONObject): CurveSequenceDocument {
            require(CurveDocumentJson.number(root, "schema") == 1) { "Unsupported sequence version" }
            require(CurveDocumentJson.string(root, "kind") == KIND) { "Invalid sequence kind" }
            val modeText = CurveDocumentJson.string(root, "mode")
            val id = CurveDocumentJson.string(root, "id")
            val name = CurveDocumentJson.string(root, "name")
            val target = CurveDocumentJson.number(root, "targetHundredthsGram")
            val optionalDose = if (root.has("doseTenthsGram") && !root.isNull("doseTenthsGram")) {
                CurveDocumentJson.number(root, "doseTenthsGram")
            } else null
            val optionalNote = if (root.has("brewNote") && !root.isNull("brewNote")) {
                CurveDocumentJson.string(root, "brewNote")
            } else null
            return when (modeText) {
                "auto-pour" -> {
                    val requiredKeys = setOf("schema", "kind", "id", "name", "targetHundredthsGram", "mode", "autoPour")
                    val allowedKeys = requiredKeys + setOf("doseTenthsGram", "brewNote")
                    require(requiredKeys.all(root::has)) { "Missing required sequence fields" }
                    require(root.keys().asSequence().all { it in allowedKeys }) { "Unexpected sequence fields" }
                    val c = root.getJSONObject("autoPour")
                    CurveDocumentJson.keys(c, setOf(
                        "pours", "waterPerPourMl", "firstPourMl", "flowTenthsMlPerSecond",
                        "cycleEverySeconds", "firstCycleSeconds", "startTemperatureC",
                        "laterTemperatureC", "changeAtPour", "doseTenthsGram",
                    ))
                    CurveSequenceDocument(
                        id = id,
                        name = name,
                        targetHundredthsGram = target,
                        mode = Mode.AUTO_POUR,
                        autoPour = AutoPourConfig(
                            pours = CurveDocumentJson.number(c, "pours"),
                            waterPerPourMl = CurveDocumentJson.number(c, "waterPerPourMl"),
                            firstPourMl = if (c.isNull("firstPourMl")) null else CurveDocumentJson.number(c, "firstPourMl"),
                            flowTenthsMlPerSecond = CurveDocumentJson.number(c, "flowTenthsMlPerSecond"),
                            cycleEverySeconds = CurveDocumentJson.number(c, "cycleEverySeconds"),
                            firstCycleSeconds = if (c.isNull("firstCycleSeconds")) null else CurveDocumentJson.number(c, "firstCycleSeconds"),
                            startTemperatureC = CurveDocumentJson.number(c, "startTemperatureC"),
                            laterTemperatureC = if (c.isNull("laterTemperatureC")) null else CurveDocumentJson.number(c, "laterTemperatureC"),
                            changeAtPour = CurveDocumentJson.number(c, "changeAtPour"),
                            doseTenthsGram = CurveDocumentJson.number(c, "doseTenthsGram"),
                        ),
                        doseTenthsGram = optionalDose,
                        brewNote = optionalNote,
                    ).also { it.validate() }
                }
                "custom-group" -> {
                    val requiredKeys = setOf("schema", "kind", "id", "name", "targetHundredthsGram", "mode", "customGroup")
                    val allowedKeys = requiredKeys + setOf("doseTenthsGram", "brewNote")
                    require(requiredKeys.all(root::has)) { "Missing required sequence fields" }
                    require(root.keys().asSequence().all { it in allowedKeys }) { "Unexpected sequence fields" }
                    val g = root.getJSONObject("customGroup")
                    CurveDocumentJson.keys(g, setOf("groupRepeatCount", "steps"))
                    val stepsJson = g.getJSONArray("steps")
                    require(stepsJson.length() in 1..MAX_GROUP_STEPS)
                    val steps = (0 until stepsJson.length()).map { index ->
                        val s = stepsJson.getJSONObject(index)
                        CurveDocumentJson.keys(s, setOf("sourceCurveId", "stepName", "curve", "repeatCount", "restAfterSeconds"))
                        GroupStep(
                            sourceCurveId = if (s.isNull("sourceCurveId")) null else CurveDocumentJson.string(s, "sourceCurveId"),
                            stepName = CurveDocumentJson.string(s, "stepName"),
                            curve = CustomCurveDocument.fromJson(s.getJSONObject("curve")),
                            repeatCount = CurveDocumentJson.number(s, "repeatCount"),
                            restAfterSeconds = CurveDocumentJson.number(s, "restAfterSeconds"),
                        )
                    }
                    CurveSequenceDocument(
                        id = id,
                        name = name,
                        targetHundredthsGram = target,
                        mode = Mode.CUSTOM_GROUP,
                        customGroup = CustomGroupConfig(
                            steps = steps,
                            groupRepeatCount = CurveDocumentJson.number(g, "groupRepeatCount"),
                        ),
                        doseTenthsGram = optionalDose,
                        brewNote = optionalNote,
                    ).also { it.validate() }
                }
                else -> error("Unsupported sequence mode: $modeText")
            }
        }

        private fun estimateCurveDurationSeconds(curve: CustomCurveDocument): Int {
            val preview = CurveStageParameters.preview(curve)
            var total = (curve.configuration?.preinfusionSeconds ?: 0).toDouble()
            curve.stages.forEachIndexed { index, stage ->
                val unit = preview.stages.getOrNull(index)?.unit
                total += when (unit) {
                    CurveStageParameters.Unit.FLOW_ML_PER_SECOND ->
                        stage.waterTenthsMl.toDouble() / stage.target.coerceAtLeast(10)
                    else -> stage.waterTenthsMl / 25.0
                }
            }
            return max(2, total.roundToInt())
        }
    }
}
