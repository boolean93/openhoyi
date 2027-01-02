package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.ExtractionState
import java.util.Locale

/**
 * Pure projection of stage status and recipe metadata for the fused live chart overlay,
 * Studio telemetry stepper, and expandable live recipe sheet.
 *
 * Truth boundary:
 * - Bloom pause (`statusBits & 0x20`) and sequence phases are directly observed.
 * - Single-curve stage transitions are inferred using the firmware 1.1.4 state machine
 *   (stage 1 time/water exit capturing actual V1, followed by cumulative water thresholds).
 * - Never fabricates future timestamps on the time axis.
 */
internal data class LiveChartStageOverlay(
    val mode: Mode,
    val curveName: String,
    val modeSummary: String,
    val headerSummary: String,
    val temperatureSummary: String?,
    val waterSummary: String?,
    val targetWeightSummary: String?,
    val beanSummary: String?,
    val advice: String?,
    val blueprintStages: List<BlueprintStage>,
    val observedSegments: List<ObservedSegment>,
    val upcomingStages: List<UpcomingStage>,
    val detailRows: List<DetailRow>,
    val activeStageIndex: Int,
    val totalStageCount: Int,
    val activePhase: ActivePhase,
    val activeStageProgress: Float,
    val honestyNote: String?,
    val stageCaptionOverride: String? = null,
    val nextCutYieldTargetGrams: Float? = null,
    val nextCutYieldIsFinalStage: Boolean = false,
) {
    enum class Mode { IDLE_BLUEPRINT, LIVE_ACTIVE, MANUAL, NONE }
    enum class ActivePhase { IDLE, RUNNING, BLOOM, RESTING, COMPLETED, ABORTED }
    enum class SegmentKind { STAGE, BLOOM, REST }
    enum class RowState { DONE, ACTIVE, BLOOM_ACTIVE, FUTURE }

    data class BlueprintStage(
        val id: String,
        val targetMetric: ChartMetric?,
        val targetValue: Float?,
        val targetText: String,
        val conditionText: String,
        val kind: SegmentKind,
        val weight: Float,
    )

    data class ObservedSegment(
        val startMs: Long,
        val endMs: Long,
        val id: String,
        val targetMetric: ChartMetric?,
        val targetValue: Float?,
        val targetText: String,
        val subText: String,
        val kind: SegmentKind,
        val active: Boolean,
        val progress: Float,
        val observedFact: Boolean,
    )

    data class UpcomingStage(
        val id: String,
        val targetText: String,
        val conditionText: String,
    )

    data class DetailRow(
        val label: String,
        val target: String,
        val condition: String,
        val state: RowState,
        val observedFact: Boolean = false,
    )

    data class Labels(
        val bloom: String,
        val rest: String,
        val reheat: (Int) -> String,
        val blueprintHeader: (String) -> String,
        val blueprintStages: (Int) -> String,
        val blueprintBloom: (Int) -> String,
        val targetChip: (String) -> String,
        val nextPrefix: (String) -> String,
        val remainingCount: (Int) -> String,
        val recipeAction: String,
        val totalLimit: (Int) -> String,
        val orCond: (Int, String) -> String,
        val honestySingle: String,
        val honestySequence: String,
        val honestyIdle: String,
        val honestyManual: String,
        val modePressure: (Int) -> String,
        val modeFlow: (Int) -> String,
        val modeMixed: (Int) -> String,
        val modeSequence: (Int) -> String,
        val modeRaw: (Int) -> String,
        val stageN: (Int) -> String,
        val pourN: (Int) -> String,
        val bloomTarget: String,
        val restTarget: String,
        val noWeightTarget: String,
        val manualTitle: String,
        val currentTag: String,
        val doneTag: String,
    ) {
        companion object {
            fun from(context: Context): Labels = Labels(
                bloom = context.getString(R.string.live_stage_bloom),
                rest = context.getString(R.string.live_stage_rest),
                reheat = { c -> context.getString(R.string.live_stage_reheat, c) },
                blueprintHeader = { s -> context.getString(R.string.live_stage_blueprint_header, s) },
                blueprintStages = { n -> context.getString(R.string.live_stage_blueprint_stages, n) },
                blueprintBloom = { s -> context.getString(R.string.live_stage_blueprint_bloom, s) },
                targetChip = { t -> context.getString(R.string.live_stage_target_chip, t) },
                nextPrefix = { s -> context.getString(R.string.live_stage_next_prefix, s) },
                remainingCount = { n -> context.getString(R.string.live_stage_remaining_count, n) },
                recipeAction = context.getString(R.string.live_stage_recipe_action),
                totalLimit = { ml -> context.getString(R.string.live_stage_total_limit, ml) },
                orCond = { s, ml -> context.getString(R.string.live_stage_or_cond, s, ml) },
                honestySingle = context.getString(R.string.live_stage_honesty_single),
                honestySequence = context.getString(R.string.live_stage_honesty_sequence),
                honestyIdle = context.getString(R.string.live_stage_honesty_idle),
                honestyManual = context.getString(R.string.live_stage_honesty_manual),
                modePressure = { n -> context.getString(R.string.live_recipe_sheet_mode_pressure, n) },
                modeFlow = { n -> context.getString(R.string.live_recipe_sheet_mode_flow, n) },
                modeMixed = { n -> context.getString(R.string.live_recipe_sheet_mode_mixed, n) },
                modeSequence = { n -> context.getString(R.string.live_recipe_sheet_mode_sequence, n) },
                modeRaw = { n -> context.getString(R.string.live_recipe_sheet_mode_raw, n) },
                stageN = { n -> context.getString(R.string.live_recipe_sheet_stage_n, n) },
                pourN = { n -> context.getString(R.string.live_recipe_sheet_pour_n, n) },
                bloomTarget = context.getString(R.string.live_recipe_sheet_bloom_target),
                restTarget = context.getString(R.string.live_recipe_sheet_rest_target),
                noWeightTarget = context.getString(R.string.extraction_no_weight_target),
                manualTitle = context.getString(R.string.extraction_manual_label),
                currentTag = context.getString(R.string.live_recipe_sheet_current_tag),
                doneTag = context.getString(R.string.live_recipe_sheet_done_tag),
            )
        }
    }
}

/** Independent next-stage weight target guide rendered in live extraction even when stage overlay is off. */
internal data class NextCutYieldGuide(
    val targetGrams: Float,
    val stageStartMs: Long,
    val isFinalStage: Boolean = false,
)

internal object LiveCurveStageProjection {
    private data class StageSpec(
        val index: Int, // 0-based
        val metric: ChartMetric?,
        val targetValue: Float?,
        val targetText: String,
        val waterTenths: Int,
    )

    fun resolveNextCutYieldGuide(
        stageOverlay: LiveChartStageOverlay?,
        stageMarkersMs: List<Long>,
    ): NextCutYieldGuide? {
        val target = stageOverlay?.nextCutYieldTargetGrams?.takeIf { it > 0f } ?: return null
        if (stageOverlay.mode != LiveChartStageOverlay.Mode.LIVE_ACTIVE) return null
        if (stageOverlay.activePhase != LiveChartStageOverlay.ActivePhase.RUNNING &&
            stageOverlay.activePhase != LiveChartStageOverlay.ActivePhase.BLOOM) return null
        val startMs = stageOverlay.observedSegments.lastOrNull()?.startMs
            ?: stageMarkersMs.lastOrNull()
            ?: 0L
        return NextCutYieldGuide(
            targetGrams = target,
            stageStartMs = startMs.coerceAtLeast(0L),
            isFinalStage = stageOverlay.nextCutYieldIsFinalStage,
        )
    }

    fun build(
        item: CurveLibraryItem?,
        profile: CurveProfile?,
        points: List<ShotPoint>,
        rawPointsOffsetMs: Long,
        sequenceStatus: SequenceExecutionController.LiveStatus?,
        extractionState: ExtractionState,
        isManual: Boolean,
        targetWeightHundredthsGram: Int?,
        beanSummary: String?,
        labels: LiveChartStageOverlay.Labels,
        hotSwitchStatus: HotSwitchExecutionController.LiveStatus? = null,
        abortedEarly: Boolean = false,
    ): LiveChartStageOverlay? {
        if (isManual) {
            val active = extractionState == ExtractionState.RUNNING || extractionState == ExtractionState.STOP_REQUESTED
            val completed = extractionState == ExtractionState.ENDED_OBSERVED
            return LiveChartStageOverlay(
                mode = LiveChartStageOverlay.Mode.MANUAL,
                curveName = labels.manualTitle,
                modeSummary = labels.manualTitle,
                headerSummary = labels.manualTitle,
                temperatureSummary = profile?.temperatureC?.let { "$it °C" },
                waterSummary = null,
                targetWeightSummary = null,
                beanSummary = beanSummary,
                advice = null,
                blueprintStages = emptyList(),
                observedSegments = emptyList(),
                upcomingStages = emptyList(),
                detailRows = emptyList(),
                activeStageIndex = if (active) 0 else -1,
                totalStageCount = 1,
                activePhase = when {
                    active -> LiveChartStageOverlay.ActivePhase.RUNNING
                    completed -> LiveChartStageOverlay.ActivePhase.COMPLETED
                    else -> LiveChartStageOverlay.ActivePhase.IDLE
                },
                activeStageProgress = if (completed) 1f else if (active) 0.5f else 0f,
                honestyNote = labels.honestyManual,
            )
        }

        val sequence = item?.sequenceDocument
        if (sequence != null) {
            return buildSequence(
                item = item,
                sequence = sequence,
                points = points,
                rawPointsOffsetMs = rawPointsOffsetMs,
                sequenceStatus = sequenceStatus,
                extractionState = extractionState,
                targetWeightHundredthsGram = targetWeightHundredthsGram ?: sequence.targetHundredthsGram,
                beanSummary = beanSummary,
                labels = labels,
            )
        }

        val effectiveItem = item ?: return null
        val advancedDoc = effectiveItem.customDocument?.takeIf { it.isAdvancedMode }
        if (advancedDoc?.advancedProfile != null) {
            return buildAdvancedCurve(
                item = effectiveItem,
                document = advancedDoc,
                advanced = advancedDoc.advancedProfile,
                points = points,
                rawPointsOffsetMs = rawPointsOffsetMs,
                hotSwitchStatus = hotSwitchStatus,
                extractionState = extractionState,
                targetWeightHundredthsGram = targetWeightHundredthsGram ?: advancedDoc.advancedProfile.finalTargetWeightHundredthsGram,
                beanSummary = beanSummary,
                labels = labels,
                abortedEarly = abortedEarly,
            )
        }
        return buildSingleCurve(
            item = effectiveItem,
            profile = profile,
            points = points,
            extractionState = extractionState,
            targetWeightHundredthsGram = targetWeightHundredthsGram ?: profile?.targetHundredthsGram,
            beanSummary = beanSummary,
            labels = labels,
        )
    }

    private fun buildSingleCurve(
        item: CurveLibraryItem,
        profile: CurveProfile?,
        points: List<ShotPoint>,
        extractionState: ExtractionState,
        targetWeightHundredthsGram: Int?,
        beanSummary: String?,
        labels: LiveChartStageOverlay.Labels,
    ): LiveChartStageOverlay? {
        val plan = CurveRecipePlan.from(item)
        val previewStages = plan.preview.stages
        val params = profile?.parameters ?: item.controlProfile?.parameters
        if (previewStages.isEmpty() && params == null) return null

        val specs = buildStageSpecs(previewStages, plan, params)
        if (specs.isEmpty()) return null

        val preinfusionSec = (plan.preinfusionSeconds ?: params?.preinfusionSeconds ?: 0).coerceAtLeast(0)
        val firstDurationSec = (plan.firstStageDurationSettingSeconds ?: params?.firstDurationSeconds ?: 0).coerceAtLeast(0)
        val totalLimitMl = plan.totalWaterLimitMl ?: params?.maximumWaterMl
        val tempC = profile?.temperatureC
            ?: item.customDocument?.temperatureC
            ?: item.factoryCurve?.temperatureC
            ?: item.controlProfile?.temperatureC
        val effectiveTargetHg = targetWeightHundredthsGram ?: plan.targetWeightHundredthsGram

        val modeSummary = when {
            plan.preview.mixed -> labels.modeMixed(specs.size)
            plan.preview.hasFlow -> labels.modeFlow(specs.size)
            plan.preview.hasPressure -> labels.modePressure(specs.size)
            else -> labels.modeRaw(specs.size)
        }
        val headerParts = buildList {
            add(labels.blueprintStages(specs.size))
            if (preinfusionSec > 0) add(labels.blueprintBloom(preinfusionSec))
            tempC?.let { add("$it°C") }
            totalLimitMl?.takeIf { it > 0 }?.let { add("${it}mL") }
            effectiveTargetHg?.takeIf { it > 0 }?.let { add(formatGrams(it)) }
        }
        val headerSummary = labels.blueprintHeader(headerParts.joinToString(" · "))

        val blueprint = buildSingleBlueprint(specs, preinfusionSec, firstDurationSec, totalLimitMl, labels)
        val isRunning = extractionState == ExtractionState.RUNNING ||
            extractionState == ExtractionState.STOP_REQUESTED ||
            extractionState == ExtractionState.STARTING
        val isCompleted = extractionState == ExtractionState.ENDED_OBSERVED ||
            extractionState == ExtractionState.OUTCOME_UNKNOWN

        // Idle preview before any points are recorded for this cup.
        if (points.isEmpty()) {
            val detailRows = buildSingleDetailRows(
                specs = specs,
                preinfusionSec = preinfusionSec,
                firstDurationSec = firstDurationSec,
                totalLimitMl = totalLimitMl,
                currentStageIndex = -1,
                inBloom = false,
                bloomObserved = false,
                completed = false,
                v1ActualTenths = null,
                stageProgress = 0f,
                labels = labels,
            )
            return LiveChartStageOverlay(
                mode = LiveChartStageOverlay.Mode.IDLE_BLUEPRINT,
                curveName = item.name,
                modeSummary = modeSummary,
                headerSummary = headerSummary,
                temperatureSummary = tempC?.let { "$it °C" },
                waterSummary = totalLimitMl?.takeIf { it > 0 }?.let { "$it mL" }
                    ?: plan.assignedWaterTenthsMl.takeIf { it > 0 }?.let(::formatWaterTenths),
                targetWeightSummary = formatWeightSummary(effectiveTargetHg, labels),
                beanSummary = beanSummary,
                advice = plan.advice?.takeIf { it.isNotBlank() },
                blueprintStages = blueprint,
                observedSegments = emptyList(),
                upcomingStages = emptyList(),
                detailRows = detailRows,
                activeStageIndex = -1,
                totalStageCount = specs.size,
                activePhase = LiveChartStageOverlay.ActivePhase.IDLE,
                activeStageProgress = 0f,
                honestyNote = labels.honestyIdle,
            )
        }

        // Trace observed points with the firmware 1.1.4 single-curve state machine.
        val trace = traceSingleCurve(
            points = points,
            specs = specs,
            preinfusionSec = preinfusionSec,
            firstDurationSec = firstDurationSec,
            totalLimitMl = totalLimitMl,
            isRunning = isRunning,
            isCompleted = isCompleted,
            labels = labels,
        )

        val detailRows = buildSingleDetailRows(
            specs = specs,
            preinfusionSec = preinfusionSec,
            firstDurationSec = firstDurationSec,
            totalLimitMl = totalLimitMl,
            currentStageIndex = trace.activeStageIndex,
            inBloom = trace.inBloom,
            bloomObserved = trace.bloomObserved,
            completed = isCompleted && !isRunning,
            v1ActualTenths = trace.v1ActualTenths,
            stageProgress = trace.activeStageProgress,
            labels = labels,
        )

        return LiveChartStageOverlay(
            mode = LiveChartStageOverlay.Mode.LIVE_ACTIVE,
            curveName = item.name,
            modeSummary = modeSummary,
            headerSummary = headerSummary,
            temperatureSummary = tempC?.let { "$it °C" },
            waterSummary = totalLimitMl?.takeIf { it > 0 }?.let { "$it mL" }
                ?: plan.assignedWaterTenthsMl.takeIf { it > 0 }?.let(::formatWaterTenths),
            targetWeightSummary = formatWeightSummary(effectiveTargetHg, labels),
            beanSummary = beanSummary,
            advice = plan.advice?.takeIf { it.isNotBlank() },
            blueprintStages = blueprint,
            observedSegments = trace.observedSegments,
            upcomingStages = trace.upcomingStages,
            detailRows = detailRows,
            activeStageIndex = if (isCompleted && !isRunning) specs.size else trace.activeStageIndex,
            totalStageCount = specs.size,
            activePhase = when {
                isCompleted && !isRunning -> LiveChartStageOverlay.ActivePhase.COMPLETED
                trace.inBloom -> LiveChartStageOverlay.ActivePhase.BLOOM
                isRunning -> LiveChartStageOverlay.ActivePhase.RUNNING
                else -> LiveChartStageOverlay.ActivePhase.COMPLETED
            },
            activeStageProgress = if (isCompleted && !isRunning) 1f else trace.activeStageProgress,
            honestyNote = labels.honestySingle,
        )
    }

    private fun buildAdvancedCurve(
        item: CurveLibraryItem,
        document: CustomCurveDocument,
        advanced: AdvancedCurveProfile,
        points: List<ShotPoint>,
        rawPointsOffsetMs: Long,
        hotSwitchStatus: HotSwitchExecutionController.LiveStatus?,
        extractionState: ExtractionState,
        targetWeightHundredthsGram: Int?,
        beanSummary: String?,
        labels: LiveChartStageOverlay.Labels,
        abortedEarly: Boolean = false,
    ): LiveChartStageOverlay {
        val stages = advanced.stages
        val total = stages.size
        val effectiveFinalTarget = hotSwitchStatus?.effectiveFinalTargetWeightHg
            ?: targetWeightHundredthsGram
            ?: advanced.finalTargetWeightHundredthsGram
        val modeSummary = when {
            advanced.isMixedMode -> labels.modeMixed(total)
            advanced.hasFlow -> labels.modeFlow(total)
            else -> labels.modePressure(total)
        }
        val headerParts = buildList {
            add(labels.blueprintStages(total))
            add("${document.temperatureC}°C")
            if (effectiveFinalTarget > 0) add(formatGrams(effectiveFinalTarget))
            else add("${advanced.totalSafetyWaterBudgetMl}mL")
        }
        val headerSummary = labels.blueprintHeader(headerParts.joinToString(" · "))

        fun stageMetric(st: AdvancedCurveProfile.Stage): ChartMetric? = when (st.action) {
            AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
            AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> ChartMetric.PRESSURE
            AdvancedCurveProfile.StageAction.FLOW -> ChartMetric.WATER_FLOW
            AdvancedCurveProfile.StageAction.BLOOM -> null
        }

        fun stageTargetValue(st: AdvancedCurveProfile.Stage): Float? = when (st.action) {
            AdvancedCurveProfile.StageAction.BLOOM -> null
            else -> st.targetTenths / 10f
        }

        fun stageTargetText(st: AdvancedCurveProfile.Stage): String = when (st.action) {
            AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
            AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> String.format(Locale.ROOT, "%.1f bar", st.targetTenths / 10.0)
            AdvancedCurveProfile.StageAction.FLOW -> String.format(Locale.ROOT, "%.1f mL/s", st.targetTenths / 10.0)
            AdvancedCurveProfile.StageAction.BLOOM -> labels.bloom
        }

        fun formatConditionShort(idx: Int, type: AdvancedCurveProfile.ExitConditionType, value: Int): String {
            val isLast = idx == stages.lastIndex
            return when (type) {
                AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                    val v = if (isLast && effectiveFinalTarget > 0) effectiveFinalTarget else value
                    formatGrams(v)
                }
                AdvancedCurveProfile.ExitConditionType.TIME -> "${value}s"
                AdvancedCurveProfile.ExitConditionType.WATER -> formatWaterTenths(value)
                AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
                    String.format(Locale.ROOT, "≥%.1f bar", value / 10.0)
                AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                    String.format(Locale.ROOT, "≤%.1f bar", value / 10.0)
                AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
                    String.format(Locale.ROOT, "≥%.1f mL/s", value / 10.0)
                AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                    String.format(Locale.ROOT, "≤%.1f mL/s", value / 10.0)
            }
        }

        fun stageExitLabel(idx: Int, st: AdvancedCurveProfile.Stage): String {
            val primary = formatConditionShort(idx, st.exitType, st.exitValue)
            val sec = st.secondaryExitCondition ?: return primary
            return "$primary / ${formatConditionShort(idx, sec.type, sec.value)}"
        }

        val blueprint = stages.mapIndexed { idx, st ->
            val weight = when (st.exitType) {
                AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                    val prev = advanced.previousWeightExitBefore(idx)
                    ((st.exitValue - prev).coerceAtLeast(200) / 10f)
                }
                AdvancedCurveProfile.ExitConditionType.TIME -> (st.exitValue * 20f).coerceIn(80f, 320f)
                AdvancedCurveProfile.ExitConditionType.WATER -> st.exitValue.toFloat().coerceIn(80f, 400f)
                AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
                AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                    (advanced.effectiveSafetyTimeoutSeconds(idx) * 16f).coerceIn(80f, 320f)
            }
            LiveChartStageOverlay.BlueprintStage(
                id = "#${idx + 1}",
                targetMetric = stageMetric(st),
                targetValue = stageTargetValue(st),
                targetText = stageTargetText(st),
                conditionText = stageExitLabel(idx, st),
                kind = if (st.action.isBloom) LiveChartStageOverlay.SegmentKind.BLOOM
                else LiveChartStageOverlay.SegmentKind.STAGE,
                weight = weight,
            )
        }

        val isRunning = extractionState == ExtractionState.RUNNING ||
            extractionState == ExtractionState.STOP_REQUESTED ||
            extractionState == ExtractionState.STARTING
        val isCompleted = extractionState == ExtractionState.ENDED_OBSERVED ||
            extractionState == ExtractionState.OUTCOME_UNKNOWN

        if (points.isEmpty()) {
            val rows = stages.mapIndexed { idx, st ->
                LiveChartStageOverlay.DetailRow(
                    label = st.name.ifBlank { labels.stageN(idx + 1) },
                    target = stageTargetText(st),
                    condition = stageExitLabel(idx, st),
                    state = LiveChartStageOverlay.RowState.FUTURE,
                    observedFact = true,
                )
            }
            return LiveChartStageOverlay(
                mode = LiveChartStageOverlay.Mode.IDLE_BLUEPRINT,
                curveName = item.name,
                modeSummary = modeSummary,
                headerSummary = headerSummary,
                temperatureSummary = "${document.temperatureC} °C",
                waterSummary = "${advanced.totalSafetyWaterBudgetMl} mL",
                targetWeightSummary = formatWeightSummary(effectiveFinalTarget, labels),
                beanSummary = beanSummary,
                advice = null,
                blueprintStages = blueprint,
                observedSegments = emptyList(),
                upcomingStages = emptyList(),
                detailRows = rows,
                activeStageIndex = -1,
                totalStageCount = total,
                activePhase = LiveChartStageOverlay.ActivePhase.IDLE,
                activeStageProgress = 0f,
                honestyNote = labels.honestyIdle,
                stageCaptionOverride = null,
                nextCutYieldTargetGrams = null,
            )
        }

        val lastElapsed = points.last().elapsedMs
        val currentIdx = (hotSwitchStatus?.currentStageIndex ?: 0).coerceIn(0, total - 1)
        val transitions = hotSwitchStatus?.transitions.orEmpty()
        val alignedStarts = if (transitions.isNotEmpty()) {
            transitions.mapIndexed { i, tr ->
                tr.stageIndex to if (i == 0) 0L else (tr.elapsedMs - rawPointsOffsetMs).coerceIn(0L, lastElapsed)
            }
        } else {
            listOf(0 to 0L)
        }

        val observedSegments = alignedStarts.mapIndexed { i, (stageIdx, startMs) ->
            val st = stages[stageIdx.coerceIn(0, total - 1)]
            val nextStart = alignedStarts.getOrNull(i + 1)?.second ?: lastElapsed
            val endMs = if (i == alignedStarts.lastIndex) lastElapsed else nextStart.coerceAtLeast(startMs)
            val isActiveSeg = isRunning && i == alignedStarts.lastIndex
            val curW = hotSwitchStatus?.currentBeverageWeightHg
            val subText = if (isActiveSeg) {
                val noScaleFallback = hotSwitchStatus?.startedWithoutScaleFallback == true
                when {
                    st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT && !noScaleFallback -> {
                        val curStr = curW?.let { String.format(Locale.ROOT, "%.1f", it / 100.0) } ?: "0.0"
                        "$curStr / ${stageExitLabel(stageIdx, st)}"
                    }
                    st.exitType == AdvancedCurveProfile.ExitConditionType.TIME -> {
                        val sec = ((hotSwitchStatus?.stageElapsedMs ?: (endMs - startMs)) / 1000L).toInt()
                        "${sec}/${st.exitValue}s"
                    }
                    st.exitType == AdvancedCurveProfile.ExitConditionType.WATER -> {
                        val w = hotSwitchStatus?.stageWaterTenthsMl ?: 0
                        "${formatWaterNumber(w)}/${formatWaterTenths(st.exitValue)}"
                    }
                    else -> {
                        val sec = ((hotSwitchStatus?.stageElapsedMs ?: (endMs - startMs)) / 1000L).toInt()
                        val limSec = advanced.effectiveSafetyTimeoutSeconds(stageIdx)
                        if (noScaleFallback) "${sec}/${limSec}s" else "${stageExitLabel(stageIdx, st)} · ${sec}s"
                    }
                }
            } else {
                stageExitLabel(stageIdx, st)
            }
            LiveChartStageOverlay.ObservedSegment(
                startMs = startMs,
                endMs = endMs,
                id = "#${stageIdx + 1}",
                targetMetric = stageMetric(st),
                targetValue = stageTargetValue(st),
                targetText = stageTargetText(st),
                subText = subText,
                kind = if (st.action.isBloom) LiveChartStageOverlay.SegmentKind.BLOOM
                else LiveChartStageOverlay.SegmentKind.STAGE,
                active = isActiveSeg,
                progress = if (isActiveSeg) (hotSwitchStatus?.stageProgress ?: 0.5f) else 1f,
                observedFact = true,
            )
        }

        val upcoming = if (isRunning && currentIdx < total - 1) {
            ((currentIdx + 1) until total).map { idx ->
                val st = stages[idx]
                LiveChartStageOverlay.UpcomingStage(
                    id = "#${idx + 1}",
                    targetText = stageTargetText(st),
                    conditionText = stageExitLabel(idx, st),
                )
            }
        } else emptyList()

        val stoppedAborted = isCompleted && !isRunning && (
            hotSwitchStatus?.stoppedEarly == true ||
                hotSwitchStatus?.abortedByScaleDisconnect == true ||
                (abortedEarly && hotSwitchStatus?.completedNormally != true)
            )
        val curStage = stages[currentIdx]
        val rows = stages.mapIndexed { idx, st ->
            val rowState = when {
                isCompleted && !isRunning && !stoppedAborted -> LiveChartStageOverlay.RowState.DONE
                stoppedAborted && idx < currentIdx -> LiveChartStageOverlay.RowState.DONE
                stoppedAborted -> LiveChartStageOverlay.RowState.FUTURE
                idx < currentIdx -> LiveChartStageOverlay.RowState.DONE
                idx == currentIdx && st.action.isBloom -> LiveChartStageOverlay.RowState.BLOOM_ACTIVE
                idx == currentIdx -> LiveChartStageOverlay.RowState.ACTIVE
                else -> LiveChartStageOverlay.RowState.FUTURE
            }
            val cond = if (idx == currentIdx && isRunning) {
                observedSegments.lastOrNull()?.subText ?: stageExitLabel(idx, st)
            } else stageExitLabel(idx, st)
            LiveChartStageOverlay.DetailRow(
                label = st.name.ifBlank { labels.stageN(idx + 1) },
                target = stageTargetText(st),
                condition = cond,
                state = rowState,
                observedFact = true,
            )
        }

        val liveSubText = observedSegments.lastOrNull()?.subText.orEmpty()
        val captionOverride = if (isRunning) {
            "${currentIdx + 1}/$total · ${stageTargetText(curStage)}" +
                if (liveSubText.isNotBlank()) " · $liveSubText" else ""
        } else null

        val curWeightTarget = curStage.weightExitValue
        val nextYieldTargetGrams = if (isRunning && hotSwitchStatus?.startedWithoutScaleFallback != true && curWeightTarget != null) {
            val targetHg = if (currentIdx == stages.lastIndex && effectiveFinalTarget > 0) {
                effectiveFinalTarget
            } else curWeightTarget
            targetHg / 100f
        } else null

        return LiveChartStageOverlay(
            mode = LiveChartStageOverlay.Mode.LIVE_ACTIVE,
            curveName = item.name,
            modeSummary = modeSummary,
            headerSummary = headerSummary,
            temperatureSummary = "${document.temperatureC} °C",
            waterSummary = "${advanced.totalSafetyWaterBudgetMl} mL",
            targetWeightSummary = formatWeightSummary(effectiveFinalTarget, labels),
            beanSummary = beanSummary,
            advice = null,
            blueprintStages = blueprint,
            observedSegments = observedSegments,
            upcomingStages = upcoming,
            detailRows = rows,
            activeStageIndex = when {
                stoppedAborted -> currentIdx
                isCompleted && !isRunning -> total
                else -> currentIdx
            },
            totalStageCount = total,
            activePhase = when {
                stoppedAborted -> LiveChartStageOverlay.ActivePhase.ABORTED
                isCompleted && !isRunning -> LiveChartStageOverlay.ActivePhase.COMPLETED
                curStage.action.isBloom -> LiveChartStageOverlay.ActivePhase.BLOOM
                isRunning -> LiveChartStageOverlay.ActivePhase.RUNNING
                else -> LiveChartStageOverlay.ActivePhase.COMPLETED
            },
            activeStageProgress = when {
                stoppedAborted -> (hotSwitchStatus?.stageProgress ?: 0.45f).coerceIn(0.15f, 0.9f)
                isCompleted && !isRunning -> 1f
                else -> hotSwitchStatus?.stageProgress ?: 0.2f
            },
            honestyNote = labels.honestySequence,
            stageCaptionOverride = captionOverride,
            nextCutYieldTargetGrams = nextYieldTargetGrams,
            nextCutYieldIsFinalStage = currentIdx == stages.lastIndex,
        )
    }

    private data class SingleTraceResult(
        val observedSegments: List<LiveChartStageOverlay.ObservedSegment>,
        val upcomingStages: List<LiveChartStageOverlay.UpcomingStage>,
        val activeStageIndex: Int,
        val inBloom: Boolean,
        val bloomObserved: Boolean,
        val v1ActualTenths: Int?,
        val activeStageProgress: Float,
    )

    private fun traceSingleCurve(
        points: List<ShotPoint>,
        specs: List<StageSpec>,
        preinfusionSec: Int,
        firstDurationSec: Int,
        totalLimitMl: Int?,
        isRunning: Boolean,
        isCompleted: Boolean,
        labels: LiveChartStageOverlay.Labels,
    ): SingleTraceResult {
        val segCount = specs.size
        val v1Set = specs.getOrNull(0)?.waterTenths ?: 0
        val v2Set = specs.getOrNull(1)?.waterTenths ?: 0
        val v3Set = specs.getOrNull(2)?.waterTenths ?: 0

        // Firmware states: 1 = stage1, 2 = bloom, 3 = stage2, 4 = stage3, 5 = stage4
        var fwState = 1
        var segStartMs = points.first().elapsedMs
        var segStartWaterTenths = points.first().waterTenthsMl
        var v1ActualTenths: Int? = null
        var bloomObserved = false

        data class RawSegment(
            val fwState: Int,
            val startMs: Long,
            var endMs: Long,
            val startWaterTenths: Int,
            var endWaterTenths: Int,
            val observedFact: Boolean,
        )

        val segments = mutableListOf(
            RawSegment(
                fwState = 1,
                startMs = segStartMs,
                endMs = segStartMs,
                startWaterTenths = segStartWaterTenths,
                endWaterTenths = segStartWaterTenths,
                observedFact = false,
            )
        )

        fun transitionTo(nextState: Int, pt: ShotPoint, observedFact: Boolean) {
            if (nextState == fwState) return
            segments.last().endMs = pt.elapsedMs
            segments.last().endWaterTenths = pt.waterTenthsMl
            fwState = nextState
            segStartMs = pt.elapsedMs
            segStartWaterTenths = pt.waterTenthsMl
            segments += RawSegment(
                fwState = nextState,
                startMs = pt.elapsedMs,
                endMs = pt.elapsedMs,
                startWaterTenths = pt.waterTenthsMl,
                endWaterTenths = pt.waterTenthsMl,
                observedFact = observedFact,
            )
        }

        val firstElapsedMs = points.first().elapsedMs
        for (pt in points) {
            val isBloomBit = pt.statusBits?.and(0x20) == 0x20
            val water = pt.waterTenthsMl
            val stageElapsedSec = ((pt.elapsedMs - segStartMs).coerceAtLeast(0L) / 1000L).toInt()
            val cupElapsedSec = ((pt.elapsedMs - firstElapsedMs).coerceAtLeast(0L) / 1000L).toInt()

            when (fwState) {
                1 -> {
                    if (isBloomBit) {
                        bloomObserved = true
                        v1ActualTenths = water
                        transitionTo(2, pt, observedFact = true)
                    } else if (segCount > 1) {
                        val timeExit = firstDurationSec > 0 && cupElapsedSec > firstDurationSec
                        val waterExit = v1Set > 0 && water > v1Set
                        if (timeExit || waterExit) {
                            v1ActualTenths = water
                            // Only synthesize state 2 when telemetry lacks statusBits; with statusBits present,
                            // bit5 is the authoritative bloom pause flag.
                            val hasStatusEvidence = pt.statusBits != null
                            if (preinfusionSec > 0 && !hasStatusEvidence) {
                                transitionTo(2, pt, observedFact = false)
                            } else if (preinfusionSec == 0 || !isBloomBit) {
                                transitionTo(3, pt, observedFact = false)
                            }
                        }
                    }
                }
                2 -> {
                    if (isBloomBit) {
                        bloomObserved = true
                    } else {
                        val exitedByFlag = bloomObserved && pt.brewing == true
                        val exitedByClock = !bloomObserved && preinfusionSec > 0 && stageElapsedSec >= preinfusionSec
                        if (exitedByFlag || exitedByClock) {
                            val next = if (segCount >= 2) 3 else 1
                            transitionTo(next, pt, observedFact = exitedByFlag)
                        }
                    }
                }
                3 -> {
                    if (isBloomBit && !bloomObserved) {
                        // Late observed bloom pause if bit5 arrives slightly after water threshold.
                        bloomObserved = true
                        transitionTo(2, pt, observedFact = true)
                    } else if (segCount > 2 && v2Set > 0) {
                        val base = v1ActualTenths ?: v1Set
                        if (water > base + v2Set) {
                            transitionTo(4, pt, observedFact = false)
                        }
                    }
                }
                4 -> {
                    if (segCount > 3 && v3Set > 0) {
                        val base = v1ActualTenths ?: v1Set
                        if (water >= base + v2Set + v3Set) {
                            transitionTo(5, pt, observedFact = false)
                        }
                    }
                }
                else -> Unit
            }
            segments.last().endMs = pt.elapsedMs
            segments.last().endWaterTenths = water
        }

        val lastPt = points.last()
        val lastSeg = segments.last()

        fun stageIndexForFw(state: Int): Int = when (state) {
            1 -> 0
            2 -> 0
            3 -> 1.coerceAtMost(segCount - 1)
            4 -> 2.coerceAtMost(segCount - 1)
            5 -> 3.coerceAtMost(segCount - 1)
            else -> (segCount - 1).coerceAtLeast(0)
        }

        fun progressFor(seg: RawSegment): Float {
            if (!isRunning || seg !== lastSeg) return 1f
            return when (seg.fwState) {
                1 -> {
                    val byWater = if (v1Set > 0) seg.endWaterTenths.toFloat() / v1Set.toFloat() else 0f
                    val byTime = if (firstDurationSec > 0) {
                        ((seg.endMs - seg.startMs) / 1000f) / firstDurationSec.toFloat()
                    } else 0f
                    maxOf(byWater, byTime).coerceIn(0.08f, 0.98f)
                }
                2 -> if (preinfusionSec > 0) {
                    (((seg.endMs - seg.startMs) / 1000f) / preinfusionSec.toFloat()).coerceIn(0.08f, 0.98f)
                } else 0.5f
                3 -> {
                    val delta = (seg.endWaterTenths - seg.startWaterTenths).coerceAtLeast(0)
                    val target = if (segCount > 2 && v2Set > 0) v2Set
                    else totalLimitMl?.let { (it * 10 - seg.startWaterTenths).coerceAtLeast(10) } ?: v2Set
                    if (target > 0) (delta.toFloat() / target.toFloat()).coerceIn(0.08f, 0.98f) else 0.35f
                }
                4 -> {
                    val delta = (seg.endWaterTenths - seg.startWaterTenths).coerceAtLeast(0)
                    val target = if (segCount > 3 && v3Set > 0) v3Set
                    else totalLimitMl?.let { (it * 10 - seg.startWaterTenths).coerceAtLeast(10) } ?: v3Set
                    if (target > 0) (delta.toFloat() / target.toFloat()).coerceIn(0.08f, 0.98f) else 0.35f
                }
                else -> {
                    val totalTenths = (totalLimitMl ?: 0) * 10
                    val span = (totalTenths - seg.startWaterTenths).coerceAtLeast(10)
                    val delta = (seg.endWaterTenths - seg.startWaterTenths).coerceAtLeast(0)
                    if (totalTenths > 0) (delta.toFloat() / span.toFloat()).coerceIn(0.08f, 0.98f) else 0.5f
                }
            }
        }

        val observed = segments.map { seg ->
            val isActiveSeg = isRunning && seg === lastSeg
            val prog = progressFor(seg)
            if (seg.fwState == 2) {
                val durSec = ((seg.endMs - seg.startMs).coerceAtLeast(0L) / 1000L).toInt()
                val targetTxt = if (isActiveSeg && preinfusionSec > 0) "${durSec}/${preinfusionSec}s"
                else if (preinfusionSec > 0) "${preinfusionSec}s"
                else "${durSec}s"
                LiveChartStageOverlay.ObservedSegment(
                    startMs = seg.startMs,
                    endMs = seg.endMs,
                    id = labels.bloom,
                    targetMetric = null,
                    targetValue = null,
                    targetText = targetTxt,
                    subText = "",
                    kind = LiveChartStageOverlay.SegmentKind.BLOOM,
                    active = isActiveSeg,
                    progress = prog,
                    observedFact = seg.observedFact,
                )
            } else {
                val idx = stageIndexForFw(seg.fwState)
                val spec = specs[idx]
                val stageWaterUsed = (seg.endWaterTenths - seg.startWaterTenths).coerceAtLeast(0)
                val sub = when {
                    idx == 0 && !isActiveSeg -> formatWaterTenths(seg.endWaterTenths)
                    isActiveSeg && idx == 0 && v1Set > 0 -> "${formatWaterNumber(seg.endWaterTenths)}/${formatWaterTenths(v1Set)}"
                    isActiveSeg && idx > 0 && idx < segCount - 1 && spec.waterTenths > 0 ->
                        "${formatWaterNumber(stageWaterUsed)}/${formatWaterTenths(spec.waterTenths)}"
                    isActiveSeg && totalLimitMl != null && totalLimitMl > 0 ->
                        "${formatWaterNumber(lastPt.waterTenthsMl)}/${totalLimitMl}mL"
                    else -> ""
                }
                LiveChartStageOverlay.ObservedSegment(
                    startMs = seg.startMs,
                    endMs = seg.endMs,
                    id = "#${idx + 1}",
                    targetMetric = spec.metric,
                    targetValue = spec.targetValue,
                    targetText = spec.targetText,
                    subText = sub,
                    kind = LiveChartStageOverlay.SegmentKind.STAGE,
                    active = isActiveSeg,
                    progress = prog,
                    observedFact = false,
                )
            }
        }

        val activeIdx = stageIndexForFw(lastSeg.fwState)
        val inBloom = lastSeg.fwState == 2 && isRunning
        val upcoming = buildList {
            if (!isCompleted || isRunning) {
                if (lastSeg.fwState == 1 && preinfusionSec > 0 && segCount > 1) {
                    add(LiveChartStageOverlay.UpcomingStage(labels.bloom, "${preinfusionSec}s", labels.bloomTarget))
                }
                val startUpcomingIdx = if (lastSeg.fwState == 2) 1 else activeIdx + 1
                for (i in startUpcomingIdx until segCount) {
                    val spec = specs[i]
                    val cond = stageConditionText(i, segCount, spec.waterTenths, firstDurationSec, totalLimitMl, labels)
                    add(LiveChartStageOverlay.UpcomingStage("#${i + 1}", spec.targetText, cond))
                }
            }
        }

        return SingleTraceResult(
            observedSegments = observed,
            upcomingStages = upcoming,
            activeStageIndex = activeIdx,
            inBloom = inBloom,
            bloomObserved = bloomObserved,
            v1ActualTenths = v1ActualTenths,
            activeStageProgress = progressFor(lastSeg),
        )
    }

    private fun buildSequence(
        item: CurveLibraryItem,
        sequence: CurveSequenceDocument,
        points: List<ShotPoint>,
        rawPointsOffsetMs: Long,
        sequenceStatus: SequenceExecutionController.LiveStatus?,
        extractionState: ExtractionState,
        targetWeightHundredthsGram: Int?,
        beanSummary: String?,
        labels: LiveChartStageOverlay.Labels,
    ): LiveChartStageOverlay {
        val runs = sequence.buildRuns()
        val tempSummary = if (sequence.initialTemperatureC != sequence.finalTemperatureC) {
            "${sequence.initialTemperatureC} → ${sequence.finalTemperatureC} °C"
        } else "${sequence.initialTemperatureC} °C"
        val modeSummary = labels.modeSequence(runs.size)
        val headerParts = buildList {
            add(modeSummary)
            add(tempSummary.replace(" ", ""))
            add("${sequence.totalPlannedWaterMl}mL")
            targetWeightHundredthsGram?.takeIf { it > 0 }?.let { add(formatGrams(it)) }
        }
        val headerSummary = labels.blueprintHeader(headerParts.joinToString(" · "))

        val blueprint = buildList {
            runs.forEachIndexed { idx, run ->
                val isFlow = run.parameters.variableFlowLogic
                val targetVal = run.parameters.target1 / 10f
                val targetTxt = if (isFlow) String.format(Locale.ROOT, "%.1f mL/s", targetVal)
                else String.format(Locale.ROOT, "%.1f bar", targetVal)
                add(
                    LiveChartStageOverlay.BlueprintStage(
                        id = "#${idx + 1}",
                        targetMetric = if (isFlow) ChartMetric.WATER_FLOW else ChartMetric.PRESSURE,
                        targetValue = targetVal,
                        targetText = targetTxt,
                        conditionText = "${run.plannedWaterMl}mL · ${run.desiredTemperatureC}°C",
                        kind = LiveChartStageOverlay.SegmentKind.STAGE,
                        weight = run.plannedWaterMl.coerceAtLeast(15).toFloat(),
                    )
                )
                if (idx < runs.lastIndex && run.minRestAfterSeconds > 0) {
                    add(
                        LiveChartStageOverlay.BlueprintStage(
                            id = labels.rest,
                            targetMetric = null,
                            targetValue = null,
                            targetText = "${run.minRestAfterSeconds}s",
                            conditionText = run.stepBoilerTemperatureTo?.let { "→ ${it}°C" } ?: labels.rest,
                            kind = LiveChartStageOverlay.SegmentKind.REST,
                            weight = (run.minRestAfterSeconds * 2).coerceIn(10, 45).toFloat(),
                        )
                    )
                }
            }
        }

        val isRunning = sequenceStatus != null && sequenceStatus.phase in setOf(
            SequenceExecutionController.Phase.POURING,
            SequenceExecutionController.Phase.RESTING,
            SequenceExecutionController.Phase.STOPPING,
        )
        val isCompleted = sequenceStatus?.phase == SequenceExecutionController.Phase.ENDED_OBSERVED ||
            extractionState == ExtractionState.ENDED_OBSERVED

        if (points.isEmpty()) {
            val rows = buildSequenceDetailRows(runs, sequenceStatus, completed = false, labels = labels)
            return LiveChartStageOverlay(
                mode = LiveChartStageOverlay.Mode.IDLE_BLUEPRINT,
                curveName = item.name,
                modeSummary = modeSummary,
                headerSummary = headerSummary,
                temperatureSummary = tempSummary,
                waterSummary = "${sequence.totalPlannedWaterMl} mL",
                targetWeightSummary = formatWeightSummary(targetWeightHundredthsGram, labels),
                beanSummary = beanSummary,
                advice = null,
                blueprintStages = blueprint,
                observedSegments = emptyList(),
                upcomingStages = emptyList(),
                detailRows = rows,
                activeStageIndex = -1,
                totalStageCount = runs.size,
                activePhase = LiveChartStageOverlay.ActivePhase.IDLE,
                activeStageProgress = 0f,
                honestyNote = labels.honestyIdle,
            )
        }

        val starts = if (sequenceStatus != null && sequenceStatus.stageStartElapsedMs.isNotEmpty()) {
            sequenceStatus.stageStartElapsedMs.mapIndexed { idx, ms ->
                if (idx == 0) 0L else (ms - rawPointsOffsetMs).coerceAtLeast(0L)
            }
        } else {
            SequenceStageMarkers.fromPoints(points).ifEmpty { listOf(points.first().elapsedMs) }
        }
        val lastMs = points.last().elapsedMs
        val currentRunIdx = sequenceStatus?.currentRunIndex?.coerceIn(0, (runs.lastIndex).coerceAtLeast(0))
            ?: (starts.size - 1).coerceIn(0, (runs.lastIndex).coerceAtLeast(0))

        val observed = mutableListOf<LiveChartStageOverlay.ObservedSegment>()
        for (i in starts.indices) {
            val run = runs.getOrNull(i) ?: break
            val startMs = starts[i]
            val nextStartMs = starts.getOrNull(i + 1) ?: lastMs
            // Detect rest tail inside [startMs, nextStartMs] from statusBits==64 & flow==0 points.
            val restStartPt = points.firstOrNull { pt ->
                pt.elapsedMs > startMs && pt.elapsedMs <= nextStartMs &&
                    pt.statusBits == 64 && pt.machineFlowTenthsMlPerSecond == 0
            }
            val pourEndMs = restStartPt?.elapsedMs ?: nextStartMs
            val isThisRunCurrent = isRunning && i == currentRunIdx
            val isPouringNow = isThisRunCurrent && sequenceStatus?.phase == SequenceExecutionController.Phase.POURING
            val isRestingNow = isThisRunCurrent && sequenceStatus?.phase == SequenceExecutionController.Phase.RESTING

            val isFlow = run.parameters.variableFlowLogic
            val targetVal = run.parameters.target1 / 10f
            val targetTxt = if (isFlow) String.format(Locale.ROOT, "%.1f mL/s", targetVal)
            else String.format(Locale.ROOT, "%.1f bar", targetVal)

            val pourProgress = if (isPouringNow && sequenceStatus != null) {
                val plannedTenths = (run.plannedWaterMl * 10).coerceAtLeast(1)
                val prevPlanned = runs.take(i).sumOf { it.plannedWaterMl * 10 }
                val used = (sequenceStatus.cumulativeWaterTenthsMl - prevPlanned).coerceAtLeast(0)
                (used.toFloat() / plannedTenths.toFloat()).coerceIn(0.08f, 0.98f)
            } else 1f

            observed += LiveChartStageOverlay.ObservedSegment(
                startMs = startMs,
                endMs = pourEndMs.coerceAtLeast(startMs),
                id = "#${i + 1}",
                targetMetric = if (isFlow) ChartMetric.WATER_FLOW else ChartMetric.PRESSURE,
                targetValue = targetVal,
                targetText = targetTxt,
                subText = "${run.plannedWaterMl}mL · ${run.desiredTemperatureC}°C",
                kind = LiveChartStageOverlay.SegmentKind.STAGE,
                active = isPouringNow,
                progress = pourProgress,
                observedFact = true,
            )

            if (restStartPt != null && nextStartMs > restStartPt.elapsedMs) {
                val restLabel = when {
                    isRestingNow && sequenceStatus?.waitingTemperatureC != null ->
                        labels.reheat(sequenceStatus.waitingTemperatureC)
                    else -> labels.rest
                }
                val restTarget = when {
                    isRestingNow && (sequenceStatus?.remainingRestSeconds ?: 0) > 0 ->
                        "${sequenceStatus?.remainingRestSeconds}s"
                    else -> "${((nextStartMs - restStartPt.elapsedMs) / 1000L).coerceAtLeast(1)}s"
                }
                val restProgress = if (isRestingNow && run.minRestAfterSeconds > 0 && sequenceStatus?.remainingRestSeconds != null) {
                    (1f - sequenceStatus.remainingRestSeconds.toFloat() / run.minRestAfterSeconds.toFloat()).coerceIn(0.1f, 0.95f)
                } else 1f
                observed += LiveChartStageOverlay.ObservedSegment(
                    startMs = restStartPt.elapsedMs,
                    endMs = nextStartMs,
                    id = restLabel,
                    targetMetric = null,
                    targetValue = null,
                    targetText = restTarget,
                    subText = "",
                    kind = LiveChartStageOverlay.SegmentKind.REST,
                    active = isRestingNow,
                    progress = restProgress,
                    observedFact = true,
                )
            }
        }

        val upcoming = if (isCompleted && !isRunning) emptyList() else {
            val nextIdx = (currentRunIdx + 1).coerceAtLeast(starts.size)
            runs.drop(nextIdx).map { run ->
                val isFlow = run.parameters.variableFlowLogic
                val targetTxt = if (isFlow) String.format(Locale.ROOT, "%.1f mL/s", run.parameters.target1 / 10.0)
                else String.format(Locale.ROOT, "%.1f bar", run.parameters.target1 / 10.0)
                LiveChartStageOverlay.UpcomingStage(
                    id = "#${run.index + 1}",
                    targetText = targetTxt,
                    conditionText = "${run.plannedWaterMl}mL · ${run.desiredTemperatureC}°C",
                )
            }
        }

        val phase = when {
            isCompleted && !isRunning -> LiveChartStageOverlay.ActivePhase.COMPLETED
            sequenceStatus?.phase == SequenceExecutionController.Phase.RESTING -> LiveChartStageOverlay.ActivePhase.RESTING
            isRunning -> LiveChartStageOverlay.ActivePhase.RUNNING
            else -> LiveChartStageOverlay.ActivePhase.COMPLETED
        }
        val activeProgress = observed.lastOrNull { it.active }?.progress ?: if (isCompleted) 1f else 0f

        return LiveChartStageOverlay(
            mode = LiveChartStageOverlay.Mode.LIVE_ACTIVE,
            curveName = item.name,
            modeSummary = modeSummary,
            headerSummary = headerSummary,
            temperatureSummary = tempSummary,
            waterSummary = "${sequence.totalPlannedWaterMl} mL",
            targetWeightSummary = formatWeightSummary(targetWeightHundredthsGram, labels),
            beanSummary = beanSummary,
            advice = null,
            blueprintStages = blueprint,
            observedSegments = observed,
            upcomingStages = upcoming,
            detailRows = buildSequenceDetailRows(runs, sequenceStatus, completed = isCompleted && !isRunning, labels = labels),
            activeStageIndex = if (isCompleted && !isRunning) runs.size else currentRunIdx,
            totalStageCount = runs.size,
            activePhase = phase,
            activeStageProgress = activeProgress,
            honestyNote = labels.honestySequence,
        )
    }

    private fun buildStageSpecs(
        previewStages: List<CurveStageParameters.Stage>,
        plan: CurveRecipePlan,
        params: StartParameters?,
    ): List<StageSpec> {
        if (previewStages.isNotEmpty()) {
            return previewStages.mapIndexed { idx, st ->
                val metric = when (st.unit) {
                    CurveStageParameters.Unit.PRESSURE_BAR -> ChartMetric.PRESSURE
                    CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> ChartMetric.WATER_FLOW
                    CurveStageParameters.Unit.RAW_UNKNOWN -> null
                }
                val value = if (metric != null) st.target / 10f else null
                val text = when (st.unit) {
                    CurveStageParameters.Unit.PRESSURE_BAR -> String.format(Locale.ROOT, "%.1f bar", st.target / 10.0)
                    CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> String.format(Locale.ROOT, "%.1f mL/s", st.target / 10.0)
                    CurveStageParameters.Unit.RAW_UNKNOWN -> st.target.toString()
                }
                val waterTenths = plan.stageWaterTenthsMl.getOrNull(idx) ?: when (idx) {
                    0 -> params?.firstFlowTenths ?: 0
                    1 -> params?.secondFlowTenths ?: 0
                    2 -> params?.thirdFlowTenths ?: 0
                    3 -> params?.fourthFlowTenths ?: 0
                    else -> 0
                }
                StageSpec(idx, metric, value, text, waterTenths)
            }
        }
        val p = params ?: return emptyList()
        val targets = listOf(p.target1, p.target2, p.target3, p.target4).take(p.segmentCount.coerceIn(1, 4))
        val waters = listOf(p.firstFlowTenths, p.secondFlowTenths, p.thirdFlowTenths, p.fourthFlowTenths)
        return targets.mapIndexed { idx, target ->
            val flow = p.variableFlowLogic && (idx > 0 || p.firstSegmentFlowMode)
            val metric = if (flow) ChartMetric.WATER_FLOW else ChartMetric.PRESSURE
            val text = if (flow) String.format(Locale.ROOT, "%.1f mL/s", target / 10.0)
            else String.format(Locale.ROOT, "%.1f bar", target / 10.0)
            StageSpec(idx, metric, target / 10f, text, waters.getOrElse(idx) { 0 })
        }
    }

    private fun buildSingleBlueprint(
        specs: List<StageSpec>,
        preinfusionSec: Int,
        firstDurationSec: Int,
        totalLimitMl: Int?,
        labels: LiveChartStageOverlay.Labels,
    ): List<LiveChartStageOverlay.BlueprintStage> = buildList {
        val count = specs.size
        specs.forEachIndexed { idx, spec ->
            val weight = when {
                spec.waterTenths > 0 -> spec.waterTenths.toFloat().coerceAtLeast(100f)
                idx == 0 && firstDurationSec > 0 -> (firstDurationSec * 25f).coerceAtLeast(100f)
                else -> 250f
            }
            add(
                LiveChartStageOverlay.BlueprintStage(
                    id = "#${idx + 1}",
                    targetMetric = spec.metric,
                    targetValue = spec.targetValue,
                    targetText = spec.targetText,
                    conditionText = stageConditionText(idx, count, spec.waterTenths, firstDurationSec, totalLimitMl, labels),
                    kind = LiveChartStageOverlay.SegmentKind.STAGE,
                    weight = weight,
                )
            )
            if (idx == 0 && preinfusionSec > 0 && count > 1) {
                add(
                    LiveChartStageOverlay.BlueprintStage(
                        id = labels.bloom,
                        targetMetric = null,
                        targetValue = null,
                        targetText = "${preinfusionSec}s",
                        conditionText = labels.bloom,
                        kind = LiveChartStageOverlay.SegmentKind.BLOOM,
                        weight = (preinfusionSec * 24f).coerceIn(85f, 220f),
                    )
                )
            }
        }
    }

    private fun buildSingleDetailRows(
        specs: List<StageSpec>,
        preinfusionSec: Int,
        firstDurationSec: Int,
        totalLimitMl: Int?,
        currentStageIndex: Int,
        inBloom: Boolean,
        bloomObserved: Boolean,
        completed: Boolean,
        v1ActualTenths: Int?,
        stageProgress: Float,
        labels: LiveChartStageOverlay.Labels,
    ): List<LiveChartStageOverlay.DetailRow> = buildList {
        val count = specs.size
        specs.forEachIndexed { idx, spec ->
            val rowState = when {
                completed -> LiveChartStageOverlay.RowState.DONE
                currentStageIndex < 0 -> LiveChartStageOverlay.RowState.FUTURE
                inBloom && idx == 0 -> LiveChartStageOverlay.RowState.DONE
                inBloom -> LiveChartStageOverlay.RowState.FUTURE
                idx < currentStageIndex -> LiveChartStageOverlay.RowState.DONE
                idx == currentStageIndex -> LiveChartStageOverlay.RowState.ACTIVE
                else -> LiveChartStageOverlay.RowState.FUTURE
            }
            val baseCond = stageConditionText(idx, count, spec.waterTenths, firstDurationSec, totalLimitMl, labels)
            val cond = when {
                idx == 0 && v1ActualTenths != null && rowState == LiveChartStageOverlay.RowState.DONE ->
                    "$baseCond (${formatWaterTenths(v1ActualTenths)})"
                rowState == LiveChartStageOverlay.RowState.ACTIVE ->
                    "$baseCond · ${(stageProgress * 100).toInt()}%"
                else -> baseCond
            }
            add(
                LiveChartStageOverlay.DetailRow(
                    label = labels.stageN(idx + 1),
                    target = spec.targetText,
                    condition = cond,
                    state = rowState,
                    observedFact = false,
                )
            )
            if (idx == 0 && (preinfusionSec > 0 || bloomObserved) && count > 1) {
                val bloomState = when {
                    completed -> LiveChartStageOverlay.RowState.DONE
                    inBloom -> LiveChartStageOverlay.RowState.BLOOM_ACTIVE
                    currentStageIndex >= 1 -> LiveChartStageOverlay.RowState.DONE
                    else -> LiveChartStageOverlay.RowState.FUTURE
                }
                val bloomCond = if (preinfusionSec > 0) "${preinfusionSec}s" else labels.bloom
                add(
                    LiveChartStageOverlay.DetailRow(
                        label = labels.bloom,
                        target = labels.bloomTarget,
                        condition = bloomCond,
                        state = bloomState,
                        observedFact = bloomObserved,
                    )
                )
            }
        }
    }

    private fun buildSequenceDetailRows(
        runs: List<CurveSequenceDocument.PlannedRun>,
        status: SequenceExecutionController.LiveStatus?,
        completed: Boolean,
        labels: LiveChartStageOverlay.Labels,
    ): List<LiveChartStageOverlay.DetailRow> = buildList {
        val currentIdx = status?.currentRunIndex ?: -1
        val isResting = status?.phase == SequenceExecutionController.Phase.RESTING
        val isPouring = status?.phase == SequenceExecutionController.Phase.POURING
        runs.forEachIndexed { idx, run ->
            val isFlow = run.parameters.variableFlowLogic
            val targetTxt = if (isFlow) String.format(Locale.ROOT, "%.1f mL/s · %d°C", run.parameters.target1 / 10.0, run.desiredTemperatureC)
            else String.format(Locale.ROOT, "%.1f bar · %d°C", run.parameters.target1 / 10.0, run.desiredTemperatureC)
            val rowState = when {
                completed -> LiveChartStageOverlay.RowState.DONE
                status == null -> LiveChartStageOverlay.RowState.FUTURE
                idx < currentIdx -> LiveChartStageOverlay.RowState.DONE
                idx == currentIdx && isPouring -> LiveChartStageOverlay.RowState.ACTIVE
                idx == currentIdx && isResting -> LiveChartStageOverlay.RowState.DONE
                else -> LiveChartStageOverlay.RowState.FUTURE
            }
            add(
                LiveChartStageOverlay.DetailRow(
                    label = labels.pourN(idx + 1),
                    target = targetTxt,
                    condition = "${run.plannedWaterMl} mL",
                    state = rowState,
                    observedFact = true,
                )
            )
            if (idx < runs.lastIndex && (run.minRestAfterSeconds > 0 || run.stepBoilerTemperatureTo != null)) {
                val restState = when {
                    completed -> LiveChartStageOverlay.RowState.DONE
                    status == null -> LiveChartStageOverlay.RowState.FUTURE
                    idx < currentIdx -> LiveChartStageOverlay.RowState.DONE
                    idx == currentIdx && isResting -> LiveChartStageOverlay.RowState.BLOOM_ACTIVE
                    else -> LiveChartStageOverlay.RowState.FUTURE
                }
                val restCond = buildString {
                    if (restState == LiveChartStageOverlay.RowState.BLOOM_ACTIVE && (status?.remainingRestSeconds ?: 0) > 0) {
                        append("${status?.remainingRestSeconds}s")
                    } else if (run.minRestAfterSeconds > 0) {
                        append("${run.minRestAfterSeconds}s")
                    }
                    val targetTemp = if (restState == LiveChartStageOverlay.RowState.BLOOM_ACTIVE) status?.waitingTemperatureC ?: run.stepBoilerTemperatureTo
                    else run.stepBoilerTemperatureTo
                    if (targetTemp != null) {
                        if (isNotEmpty()) append(" · ")
                        append(labels.reheat(targetTemp))
                    }
                }
                add(
                    LiveChartStageOverlay.DetailRow(
                        label = labels.rest,
                        target = labels.restTarget,
                        condition = restCond.ifEmpty { labels.rest },
                        state = restState,
                        observedFact = true,
                    )
                )
            }
        }
    }

    private fun stageConditionText(
        idx: Int,
        count: Int,
        waterTenths: Int,
        firstDurationSec: Int,
        totalLimitMl: Int?,
        labels: LiveChartStageOverlay.Labels,
    ): String = when {
        idx == 0 && firstDurationSec > 0 && waterTenths > 0 -> labels.orCond(firstDurationSec, formatWaterTenths(waterTenths))
        idx == 0 && firstDurationSec > 0 -> "${firstDurationSec}s"
        idx == 0 && waterTenths > 0 -> formatWaterTenths(waterTenths)
        idx == count - 1 && totalLimitMl != null && totalLimitMl > 0 -> labels.totalLimit(totalLimitMl)
        waterTenths > 0 -> "+${formatWaterTenths(waterTenths)}"
        totalLimitMl != null && totalLimitMl > 0 -> labels.totalLimit(totalLimitMl)
        else -> "—"
    }

    private fun formatWaterTenths(tenths: Int): String =
        if (tenths % 10 == 0) "${tenths / 10}mL"
        else String.format(Locale.ROOT, "%.1fmL", tenths / 10.0)

    private fun formatWaterNumber(tenths: Int): String =
        if (tenths % 10 == 0) "${tenths / 10}"
        else String.format(Locale.ROOT, "%.1f", tenths / 10.0)

    private fun formatGrams(hundredths: Int): String =
        if (hundredths % 100 == 0) "${hundredths / 100}g"
        else String.format(Locale.ROOT, "%.1fg", hundredths / 100.0)

    private fun formatWeightSummary(hundredths: Int?, labels: LiveChartStageOverlay.Labels): String? = when {
        hundredths == null -> null
        hundredths == 0 -> labels.noWeightTarget
        else -> String.format(Locale.ROOT, "%.1f g", hundredths / 100.0)
    }
}

/**
 * Pure geometry helpers for the idle recipe schematic preview so narrow stages never collapse
 * into unlabeled slivers and the chart Y-axes align cleanly with the blueprint target values.
 */
internal object IdleBlueprintLayout {
    fun normalizedShares(stages: List<LiveChartStageOverlay.BlueprintStage>): List<Float> {
        if (stages.isEmpty()) return emptyList()
        val total = stages.sumOf { it.weight.toDouble().coerceAtLeast(1.0) }.toFloat()
        val equal = 1f / stages.size
        val blended = stages.map { 0.65f * (it.weight.coerceAtLeast(1f) / total) + 0.35f * equal }
        val sum = blended.sum().coerceAtLeast(1e-6f)
        return blended.map { it / sum }
    }

    fun pressureAxis(stages: List<LiveChartStageOverlay.BlueprintStage>): ChartAxisScale.YAxis? {
        val maxP = stages.filter { it.targetMetric == ChartMetric.PRESSURE }
            .mapNotNull { it.targetValue }.maxOrNull() ?: return null
        val high = when {
            maxP <= 9.2f -> 10f
            maxP <= 11f -> 12f
            else -> kotlin.math.ceil((maxP + 1f) / 2f) * 2f
        }
        val step = if (high <= 12f) 2f else 3f
        return ChartAxisScale.YAxis(ChartRange(0f, high), step)
    }

    fun flowAxis(stages: List<LiveChartStageOverlay.BlueprintStage>): ChartAxisScale.YAxis? {
        val maxF = stages.filter { it.targetMetric == ChartMetric.WATER_FLOW }
            .mapNotNull { it.targetValue }.maxOrNull() ?: return null
        val high = maxOf(5f, kotlin.math.ceil(maxF + 1f))
        val step = if (high <= 6f) 1f else 2f
        return ChartAxisScale.YAxis(ChartRange(0f, high), step)
    }
}
