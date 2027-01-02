package io.openhoyi.mobile

import io.openhoyi.protocol.HotSwitchFrameBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Fitting precision preset for manual lever shot extraction. */
internal enum class ExtractionGranularity(
    val minStages: Int,
    val maxStages: Int,
    val mergePressureThresholdTenths: Double,
    val mergeFlowThresholdTenths: Double,
    val splitPressureRangeTenths: Int,
) {
    /** 更简: converges to 3–4 stages. */
    SIMPLE(
        minStages = 3,
        maxStages = 4,
        mergePressureThresholdTenths = 12.0,
        mergeFlowThresholdTenths = 8.0,
        splitPressureRangeTenths = 15,
    ),

    /** 标准 (default): converges to 4–6 stages. */
    STANDARD(
        minStages = 4,
        maxStages = 6,
        mergePressureThresholdTenths = 7.0,
        mergeFlowThresholdTenths = 5.0,
        splitPressureRangeTenths = 10,
    ),

    /** 更贴合: converges to 6–8 stages. */
    DETAILED(
        minStages = 6,
        maxStages = 8,
        mergePressureThresholdTenths = 3.5,
        mergeFlowThresholdTenths = 3.0,
        splitPressureRangeTenths = 6,
    ),
}

/** Optional localized stage labels passed by Android UI; defaults stay concise and neutral. */
internal data class ExtractedStageLabels(
    val preinfuse: String = "Preinfuse",
    val bloom: String = "Bloom",
    val main: String = "Main",
    val taper: String = "Taper",
    val finish: String = "Finish",
)

/**
 * Compact actual-shot waveform trace rendered as a faint 1.35dp dashed backdrop behind the
 * foreground stage steps in [AdvancedCurveCanvasView].
 */
internal data class ActualShotOverlayTrace(
    val samples: List<Sample>,
    val totalElapsedMs: Long,
    val hasFlowData: Boolean,
    /** End timestamp (0-based ms) of each aligned stage when known (e.g., extracted stages or persisted markers). */
    val stageEndMs: List<Long> = emptyList(),
) {
    data class Sample(
        val elapsedMs: Long,
        val pressureBar: Float,
        val flowMlPerSecond: Float,
    )

    companion object {
        private const val MAX_RENDER_SAMPLES = 240

        /**
         * Builds a 0-based overlay trace from raw [ShotPoint]s.
         * Keeps active `brewing == true` span (falling back to all non-false points for legacy v1/v2 records).
         */
        fun fromShotPoints(
            points: List<ShotPoint>,
            stageMarkersMs: List<Long> = emptyList(),
            explicitStageEndMs: List<Long> = emptyList(),
        ): ActualShotOverlayTrace? {
            if (points.size < 2) return null
            val active = ManualShotCurveExtractor.extractActiveBrewingSpan(points)
                .ifEmpty { points.filter { it.brewing != false } }
            if (active.size < 2) return null
            val originMs = active.first().elapsedMs
            val totalMs = (active.last().elapsedMs - originMs).coerceAtLeast(1L)
            val downsampled = downsample(active, MAX_RENDER_SAMPLES)
            val samples = downsampled.map { pt ->
                Sample(
                    elapsedMs = (pt.elapsedMs - originMs).coerceAtLeast(0L),
                    pressureBar = (pt.pressureTenthsBar / 10f).coerceIn(0f, 15f),
                    flowMlPerSecond = (pt.machineFlowTenthsMlPerSecond / 10f).coerceIn(0f, 12f),
                )
            }
            val hasFlow = samples.any { it.flowMlPerSecond >= 0.1f }
            val resolvedStageEndMs = when {
                explicitStageEndMs.isNotEmpty() -> explicitStageEndMs
                stageMarkersMs.isNotEmpty() -> alignMarkerBoundaries(originMs, totalMs, stageMarkersMs)
                else -> emptyList()
            }
            return ActualShotOverlayTrace(
                samples = samples,
                totalElapsedMs = totalMs,
                hasFlowData = hasFlow,
                stageEndMs = resolvedStageEndMs,
            )
        }

        /**
         * Converts stage-start transition markers (absolute ms from shot start) into stage-end timestamps
         * (relative to brewing origin) so each stage maps to `[prevBoundary, stageEndMs[i]]`.
         */
        internal fun alignMarkerBoundaries(
            originMs: Long,
            totalMs: Long,
            stageMarkersMs: List<Long>,
        ): List<Long> {
            val shiftedStarts = stageMarkersMs
                .map { (it - originMs).coerceIn(0L, totalMs) }
                .distinct()
                .sorted()
            if (shiftedStarts.isEmpty()) return emptyList()
            // Markers record when each stage started. Filter out leading 0ms marker to get internal cuts.
            val cuts = shiftedStarts.filter { it in 1L until totalMs }
            return cuts + totalMs
        }

        private fun downsample(points: List<ShotPoint>, maxCount: Int): List<ShotPoint> {
            if (points.size <= maxCount) return points
            val step = (points.size - 1).toDouble() / (maxCount - 1).toDouble()
            return List(maxCount) { i ->
                val idx = (i * step).roundToInt().coerceIn(0, points.lastIndex)
                points[idx]
            }
        }
    }
}

/**
 * Maps recorded shot timestamps onto the canvas horizontal stage spans so the actual dashed trace
 * aligns with foreground stages whenever stage boundaries match, and falls back smoothly to
 * linear elapsed-time mapping after manual stage add/remove edits.
 */
internal object ActualOverlayAxisMapper {
    fun mapSampleX(
        elapsedMs: Long,
        trace: ActualShotOverlayTrace,
        stageLefts: FloatArray,
        stageRights: FloatArray,
        plotLeft: Float,
        plotRight: Float,
    ): Float {
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val totalMs = trace.totalElapsedMs.coerceAtLeast(1L)
        val clampedMs = elapsedMs.coerceIn(0L, totalMs)
        val n = stageLefts.size
        if (n > 0 && n == stageRights.size && trace.stageEndMs.size == n) {
            var prevMs = 0L
            for (i in 0 until n) {
                val endMs = trace.stageEndMs[i].coerceIn(prevMs, totalMs)
                if (clampedMs <= endMs || i == n - 1) {
                    val spanMs = (endMs - prevMs).coerceAtLeast(1L)
                    val frac = ((clampedMs - prevMs).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f)
                    return stageLefts[i] + frac * (stageRights[i] - stageLefts[i])
                }
                prevMs = endMs
            }
        }
        val frac = (clampedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
        return plotLeft + frac * plotW
    }
}

/** Action available from a history record detail screen. */
internal enum class HistoryCurveActionKind {
    NONE,
    EXTRACT_MANUAL,
    TUNE_ADVANCED,
}

/** Shared eligibility gate used by both History detail UI and offline extractor pre-validation. */
internal object ShotCurveActionEligibility {
    const val MIN_MANUAL_DURATION_MS = 8_000L
    const val MIN_MANUAL_SAMPLE_COUNT = 15
    const val MIN_ADVANCED_SAMPLE_COUNT = 2
    const val MIN_ADVANCED_DURATION_MS = 1_000L

    fun isEligibleManualShot(entry: ShotHistory.Entry, points: List<ShotPoint>): Boolean {
        if (entry.curveId != ShotHistory.MANUAL_CURVE_ID) return false
        if (entry.status != ShotHistory.Status.ENDED) return false
        return hasValidManualSamples(points)
    }

    fun hasValidManualSamples(points: List<ShotPoint>): Boolean {
        val brewing = points.filter { it.brewing == true }
        if (brewing.size < MIN_MANUAL_SAMPLE_COUNT) return false
        val durationMs = brewing.last().elapsedMs - brewing.first().elapsedMs
        return durationMs >= MIN_MANUAL_DURATION_MS
    }

    fun isEligibleAdvancedShot(
        entry: ShotHistory.Entry,
        points: List<ShotPoint>,
        resolveCurve: (String) -> CurveLibraryItem?,
    ): Boolean {
        if (entry.status != ShotHistory.Status.ENDED) return false
        if (ShotHistory.isPassiveCurveId(entry.curveId)) return false
        val item = resolveCurve(entry.curveId) ?: return false
        if (item.customDocument?.isAdvancedMode != true) return false
        val active = ManualShotCurveExtractor.extractActiveBrewingSpan(points)
            .ifEmpty { points.filter { it.brewing != false } }
        if (active.size < MIN_ADVANCED_SAMPLE_COUNT) return false
        return (active.last().elapsedMs - active.first().elapsedMs) >= MIN_ADVANCED_DURATION_MS
    }

    fun resolve(
        entry: ShotHistory.Entry,
        points: List<ShotPoint>,
        resolveCurve: (String) -> CurveLibraryItem?,
    ): HistoryCurveActionKind = when {
        isEligibleManualShot(entry, points) -> HistoryCurveActionKind.EXTRACT_MANUAL
        isEligibleAdvancedShot(entry, points, resolveCurve) -> HistoryCurveActionKind.TUNE_ADVANCED
        else -> HistoryCurveActionKind.NONE
    }
}

/**
 * Pure save-policy helper for "Tune from Shot" (`基于本次微调`):
 * - Built-in read-only presets (`adv-preset-*`) ALWAYS default to save-as-copy (`draft-*`).
 * - Custom advanced curves (`draft-*`) retain their original ID for direct overwrite while also
 *   offering "Save as Copy".
 */
internal object ShotCurveTunePolicy {
    data class SaveTarget(
        val effectiveDraftId: String,
        val isLocalOverwriteCapable: Boolean,
        val saveAsCopyByDefault: Boolean,
        val preservesOriginalPreset: Boolean,
    )

    fun resolveSaveTarget(sourceCurveId: String, freshDraftId: String): SaveTarget =
        if (AdvancedCurveProfile.isPresetId(sourceCurveId)) {
            SaveTarget(
                effectiveDraftId = freshDraftId,
                isLocalOverwriteCapable = false,
                saveAsCopyByDefault = true,
                preservesOriginalPreset = true,
            )
        } else if (sourceCurveId.startsWith("draft-")) {
            SaveTarget(
                effectiveDraftId = sourceCurveId,
                isLocalOverwriteCapable = true,
                saveAsCopyByDefault = false,
                preservesOriginalPreset = false,
            )
        } else {
            SaveTarget(
                effectiveDraftId = freshDraftId,
                isLocalOverwriteCapable = false,
                saveAsCopyByDefault = true,
                preservesOriginalPreset = false,
            )
        }
}

/**
 * Pure state machine governing the editor's actual-shot overlay toggle, the manual-extract 3-level
 * granularity bar (with anti-overwrite auto-collapse), and the dismissible scale-less notice.
 */
internal data class ManualExtractEditorOverlayState(
    val isManualExtractMode: Boolean = false,
    val hasOverlayTrace: Boolean = false,
    val granularity: ExtractionGranularity = ExtractionGranularity.STANDARD,
    val userEdited: Boolean = false,
    val showActualOverlay: Boolean = true,
    val extractedWithoutScale: Boolean = false,
    val noScaleNoticeDismissed: Boolean = false,
) {
    val showOverlayToggle: Boolean get() = hasOverlayTrace
    val showGranularityBar: Boolean get() = isManualExtractMode && !userEdited
    val showNoScaleNotice: Boolean get() = isManualExtractMode && extractedWithoutScale && !noScaleNoticeDismissed

    fun onSelectGranularity(next: ExtractionGranularity): ManualExtractEditorOverlayState {
        if (!showGranularityBar || next == granularity) return this
        return copy(granularity = next)
    }

    /** Hard anti-overwrite rule: any manual edit permanently collapses the 3-level switcher. */
    fun onUserManualEdit(): ManualExtractEditorOverlayState {
        if (userEdited) return this
        return copy(userEdited = true)
    }

    fun onToggleActualOverlay(): ManualExtractEditorOverlayState {
        if (!hasOverlayTrace) return this
        return copy(showActualOverlay = !showActualOverlay)
    }

    fun onDismissNoScaleNotice(): ManualExtractEditorOverlayState {
        if (noScaleNoticeDismissed) return this
        return copy(noScaleNoticeDismissed = true)
    }
}

/**
 * Pure Kotlin 6-step offline curve extractor converting a recorded manual lever shot (`samples-*.tsv`
 * + `beverage-samples-*.tsv` + `compensation-samples-*.tsv`, already merged by [ShotSamplesStore])
 * into a validated Schema-4 [AdvancedCurveProfile].
 */
internal object ManualShotCurveExtractor {
    private const val BLOOM_MAX_FLOW_TENTHS = 2 // <= 0.2 mL/s
    private const val BLOOM_MAX_LEVER_PERCENT = 5
    private const val BLOOM_MIN_DURATION_MS = 2_000L
    private const val LOW_PRESSURE_FLOW_THRESHOLD_TENTHS = 15 // < 1.5 bar
    private const val MIN_RELIABLE_NET_WEIGHT_HG = 500 // >= 5.0 g final net beverage weight
    private const val MIN_WEIGHT_STEP_HG = 50 // >= 0.5 g strictly increasing step
    private const val LEVER_STEP_THRESHOLD_PERCENT = 15
    private const val LEVER_ANCHOR_REFRACTORY_MS = 1_500L
    private const val MAX_TOTAL_SAFETY_WATER_ML = HotSwitchFrameBuilder.MAX_SAFETY_WATER_ML // 500 mL

    data class ExtractionResult(
        val profile: AdvancedCurveProfile,
        val temperatureC: Int,
        val granularity: ExtractionGranularity,
        val extractedWithoutScale: Boolean,
        val suggestedName: String,
        val overlayTrace: ActualShotOverlayTrace,
        val stageEndMs: List<Long>,
    ) {
        fun toDraftDocument(id: String = CustomCurveDocument.newId(), category: String? = null): CustomCurveDocument =
            CustomCurveDocument(
                id = id,
                name = suggestedName,
                temperatureC = temperatureC,
                targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
                controlMode = if (profile.hasFlow && !profile.hasPressure) {
                    CustomCurveDocument.ControlMode.FLOW
                } else CustomCurveDocument.ControlMode.PRESSURE,
                stages = profile.legacySummaryStages(),
                totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
                configuration = null,
                category = category,
                advancedProfile = profile,
            ).also { it.validate() }
    }

    private data class CleanedSample(
        val index: Int,
        val relMs: Long,
        val relWaterTenths: Int,
        val rawPressureTenths: Int,
        val smoothPressureTenths: Int,
        val rawFlowTenths: Int,
        val smoothFlowTenths: Int,
        val displayTempHundredthsC: Int,
        val beverageHundredthsGram: Int?,
        val smoothLeverPercent: Int?,
    )

    private data class Segment(
        val startIdx: Int,
        val endIdx: Int,
        val isBloom: Boolean,
        val leverBoundaryBefore: Boolean,
    ) {
        val count: Int get() = endIdx - startIdx + 1
    }

    fun buildSuggestedName(
        beanName: String?,
        startedAtMs: Long,
        namePrefix: String = "手拨提取",
    ): String {
        val cleanPrefix = namePrefix.trim().ifEmpty { "Manual Extract" }
        val cleanBean = beanName?.trim()?.takeIf { it.isNotEmpty() }
        val suffix = cleanBean ?: SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(startedAtMs))
        return "$cleanPrefix · $suffix".take(60)
    }

    /** Extracts only the contiguous active `brewing == true` span (excluding leading idle wait and trailing tail). */
    internal fun extractActiveBrewingSpan(points: List<ShotPoint>): List<ShotPoint> {
        val firstIdx = points.indexOfFirst { it.brewing == true }
        val lastIdx = points.indexOfLast { it.brewing == true }
        if (firstIdx < 0 || lastIdx < firstIdx) return emptyList()
        return points.subList(firstIdx, lastIdx + 1).filter { pt ->
            pt.brewing == true || (pt.statusBits?.and(0x80) == 0x80)
        }
    }

    /** Full extraction with shot-entry eligibility pre-check. Returns null if the shot fails the admission gate. */
    fun extract(
        entry: ShotHistory.Entry,
        points: List<ShotPoint>,
        granularity: ExtractionGranularity = ExtractionGranularity.STANDARD,
        beanName: String? = null,
        namePrefix: String = "手拨提取",
        stageLabels: ExtractedStageLabels = ExtractedStageLabels(),
    ): ExtractionResult? {
        if (!ShotCurveActionEligibility.isEligibleManualShot(entry, points)) return null
        return extractFromPoints(
            points = points,
            granularity = granularity,
            startedAtMs = entry.startedAtMs,
            beanName = beanName,
            namePrefix = namePrefix,
            stageLabels = stageLabels,
        )
    }

    /** Pure sample-based extraction (validates >= 8s and >= 15 `brewing == true` points). */
    fun extractFromPoints(
        points: List<ShotPoint>,
        granularity: ExtractionGranularity = ExtractionGranularity.STANDARD,
        startedAtMs: Long = 0L,
        beanName: String? = null,
        namePrefix: String = "手拨提取",
        stageLabels: ExtractedStageLabels = ExtractedStageLabels(),
    ): ExtractionResult? {
        if (!ShotCurveActionEligibility.hasValidManualSamples(points)) return null
        val active = extractActiveBrewingSpan(points)
        if (active.size < ShotCurveActionEligibility.MIN_MANUAL_SAMPLE_COUNT) return null
        val originMs = active.first().elapsedMs
        val totalMs = active.last().elapsedMs - originMs
        if (totalMs < ShotCurveActionEligibility.MIN_MANUAL_DURATION_MS) return null

        // Step 1: Clean samples & compute single global brew temperature (median of corrected temp)
        val cleaned = cleanAndDenoise(active)
        val temperatureC = computeGlobalTemperatureC(cleaned)

        // Step 2: Detect bloom intervals (>= 2s, flow <= 0.2 mL/s & lever <= 5% or decaying pressure)
        val bloomMask = detectBloomMask(cleaned)

        // Step 3: Detect lever anchors + build atomic segments + bottom-up merge to target granularity
        val leverAnchors = detectLeverAnchors(cleaned, bloomMask)
        val segments = segmentAndMerge(cleaned, bloomMask, leverAnchors, granularity)
        if (segments.isEmpty()) return null

        // Step 4 & 5: Classify Pressure/Flow/Bloom & assign Weight-First (or Time/Water fallback) exits
        val (hasReliableScale, finalNetWeightHg) = assessNetBeverageWeight(cleaned)
        val extractedWithoutScale = !hasReliableScale
        val rawStages = buildStages(
            cleaned = cleaned,
            segments = segments,
            hasReliableScale = hasReliableScale,
            finalNetWeightHg = finalNetWeightHg,
            labels = stageLabels,
        )
        val budgetedStages = enforceTotalSafetyWaterBudget(rawStages)

        // Step 6: Validate strictly via AdvancedCurveProfile.validate()
        val profile = AdvancedCurveProfile(
            stages = budgetedStages,
            compensationHundredthsGram = 0,
        ).withMonotonicWeights()
        profile.validate()

        val stageEndMs = segments.map { seg -> cleaned[seg.endIdx].relMs.coerceAtLeast(1L) }
        val overlayTrace = ActualShotOverlayTrace.fromShotPoints(
            points = active,
            explicitStageEndMs = stageEndMs,
        ) ?: return null

        val suggestedName = buildSuggestedName(
            beanName = beanName,
            startedAtMs = startedAtMs,
            namePrefix = namePrefix,
        )
        return ExtractionResult(
            profile = profile,
            temperatureC = temperatureC,
            granularity = granularity,
            extractedWithoutScale = extractedWithoutScale,
            suggestedName = suggestedName,
            overlayTrace = overlayTrace,
            stageEndMs = stageEndMs,
        )
    }

    // --- Step 1: Cleaning, denoising, and global temperature ---

    private fun cleanAndDenoise(active: List<ShotPoint>): List<CleanedSample> {
        val originMs = active.first().elapsedMs
        val originWater = active.first().waterTenthsMl
        val rawPressures = IntArray(active.size) { active[it].pressureTenthsBar.coerceAtLeast(0) }
        val rawFlows = IntArray(active.size) { active[it].machineFlowTenthsMlPerSecond.coerceAtLeast(0) }
        val pressureWindow = if (active.size >= 25) 5 else 3
        val smoothPressures = medianFilter(rawPressures, pressureWindow)
        val smoothFlows = medianFilter(rawFlows, 3)

        val hasLever = active.any { it.leverOpeningPercent != null }
        val smoothLevers: IntArray? = if (hasLever) {
            val filled = IntArray(active.size)
            var last = active.firstNotNullOf { it.leverOpeningPercent }
            for (i in active.indices) {
                last = active[i].leverOpeningPercent ?: last
                filled[i] = last.coerceIn(0, 100)
            }
            medianFilter(filled, 3)
        } else null

        return active.mapIndexed { i, pt ->
            CleanedSample(
                index = i,
                relMs = (pt.elapsedMs - originMs).coerceAtLeast(0L),
                relWaterTenths = (pt.waterTenthsMl - originWater).coerceAtLeast(0),
                rawPressureTenths = rawPressures[i],
                smoothPressureTenths = smoothPressures[i],
                rawFlowTenths = rawFlows[i],
                smoothFlowTenths = smoothFlows[i],
                displayTempHundredthsC = pt.displayTemperatureHundredthsC,
                beverageHundredthsGram = pt.beverageHundredthsGram?.takeIf { it >= 0 },
                smoothLeverPercent = smoothLevers?.get(i),
            )
        }
    }

    private fun computeGlobalTemperatureC(samples: List<CleanedSample>): Int {
        val validTemps = samples
            .map { it.displayTempHundredthsC }
            .filter { it in 5000..12000 }
        if (validTemps.isEmpty()) return 93
        val medHundredths = medianInt(validTemps)
        return (medHundredths / 100.0).roundToInt().coerceIn(75, 105)
    }

    // --- Step 2: Bloom detection ---

    private fun detectBloomMask(samples: List<CleanedSample>): BooleanArray {
        val n = samples.size
        val raw = BooleanArray(n)
        for (i in 0 until n) {
            val s = samples[i]
            val lowFlow = s.smoothFlowTenths <= BLOOM_MAX_FLOW_TENTHS
            if (!lowFlow) continue
            val leverClosed = s.smoothLeverPercent != null && s.smoothLeverPercent <= BLOOM_MAX_LEVER_PERCENT
            val prevP = samples[(i - 1).coerceAtLeast(0)].smoothPressureTenths
            val pressureNotRising = s.smoothPressureTenths <= prevP + 2
            raw[i] = leverClosed || (s.smoothLeverPercent == null && pressureNotRising)
        }
        // Close single-frame glitches (gap <= 500ms) inside a bloom pause
        val closed = raw.copyOf()
        var i = 0
        while (i < n) {
            if (!closed[i]) {
                val gapStart = i
                while (i < n && !closed[i]) i++
                val gapEnd = i - 1
                if (gapStart > 0 && i < n) {
                    val gapDuration = samples[i].relMs - samples[gapStart - 1].relMs
                    if (gapDuration <= 600L) {
                        for (k in gapStart..gapEnd) closed[k] = true
                    }
                }
            } else {
                i++
            }
        }
        // Keep only bloom runs lasting >= 2 seconds, excluding leading dry wait (before any water/pressure)
        // and trailing end-of-shot depressurization tail (when pressure drops near 0 at the very end).
        val mask = BooleanArray(n)
        var idx = 0
        while (idx < n) {
            if (!closed[idx]) {
                idx++
                continue
            }
            val start = idx
            while (idx < n && closed[idx]) idx++
            val end = idx - 1
            val durationMs = samples[end].relMs - samples[start].relMs
            val isLeadingDry = start == 0 && samples[end].relWaterTenths < 20 &&
                (start..end).all { samples[it].smoothPressureTenths < 5 }
            val isTrailingTail = end == n - 1 &&
                samples[end].smoothPressureTenths <= 5 &&
                (start..end).count { samples[it].smoothPressureTenths <= 5 } >= (end - start + 1) / 2
            if (durationMs >= BLOOM_MIN_DURATION_MS && !isLeadingDry && !isTrailingTail) {
                for (k in start..end) mask[k] = true
            }
        }
        return mask
    }

    // --- Step 3: Lever action anchors & bottom-up piecewise-constant merging ---

    private fun detectLeverAnchors(samples: List<CleanedSample>, bloomMask: BooleanArray): Set<Int> {
        if (samples.all { it.smoothLeverPercent == null }) return emptySet()
        val n = samples.size
        val anchors = mutableSetOf<Int>()
        var lastAnchorMs = -LEVER_ANCHOR_REFRACTORY_MS
        for (i in 2 until n - 2) {
            if (bloomMask[i] || bloomMask[i - 1]) continue
            val t = samples[i].relMs
            if (t - lastAnchorMs < LEVER_ANCHOR_REFRACTORY_MS) continue
            // Compare median lever opening in ~1s window before i vs ~1s window from i onward
            val before = mutableListOf<Int>()
            var j = i - 1
            while (j >= 0 && t - samples[j].relMs <= 1_200L && !bloomMask[j]) {
                samples[j].smoothLeverPercent?.let(before::add)
                j--
            }
            val after = mutableListOf<Int>()
            var k = i
            while (k < n && samples[k].relMs - t <= 1_200L && !bloomMask[k]) {
                samples[k].smoothLeverPercent?.let(after::add)
                k++
            }
            if (before.isEmpty() || after.isEmpty()) continue
            val diff = abs(medianInt(after) - medianInt(before))
            if (diff >= LEVER_STEP_THRESHOLD_PERCENT) {
                // Refine anchor to steepest local lever jump within +/- 2 samples
                var bestIdx = i
                var bestJump = -1
                for (cand in (i - 1).coerceAtLeast(1)..(i + 1).coerceAtMost(n - 2)) {
                    if (bloomMask[cand] || bloomMask[cand - 1]) continue
                    val prevL = samples[cand - 1].smoothLeverPercent ?: continue
                    val curL = samples[cand].smoothLeverPercent ?: continue
                    val jump = abs(curL - prevL)
                    if (jump > bestJump) {
                        bestJump = jump
                        bestIdx = cand
                    }
                }
                anchors += bestIdx
                lastAnchorMs = samples[bestIdx].relMs
            }
        }
        return anchors
    }

    private fun segmentAndMerge(
        samples: List<CleanedSample>,
        bloomMask: BooleanArray,
        leverAnchors: Set<Int>,
        granularity: ExtractionGranularity,
    ): List<Segment> {
        val n = samples.size
        // 3a. Partition into contiguous runs split by bloom boundaries and lever anchors
        val hardBoundaries = sortedSetOf(0, n)
        for (i in 1 until n) {
            if (bloomMask[i] != bloomMask[i - 1]) hardBoundaries += i
            else if (i in leverAnchors) hardBoundaries += i
        }
        val boundaryList = hardBoundaries.toList()
        val atomic = mutableListOf<Segment>()
        for (b in 0 until boundaryList.lastIndex) {
            val start = boundaryList[b]
            val end = boundaryList[b + 1] - 1
            if (end < start) continue
            val isBloom = bloomMask[start]
            val leverBefore = start in leverAnchors
            if (isBloom) {
                atomic += Segment(start, end, isBloom = true, leverBoundaryBefore = false)
            } else {
                // Subdivide long or varying non-bloom spans into fine atomic pieces (~2s or clear step)
                val sub = subdivideNonBloomRun(samples, start, end, leverBefore)
                atomic += sub
            }
        }

        // 3b. Merge micro noise fragments (< 1.0s) into their closer non-bloom neighbor when abundant
        val segs = atomic.toMutableList()
        var changed = true
        while (changed && segs.size > granularity.minStages) {
            changed = false
            val tinyIdx = segs.indices.firstOrNull { idx ->
                !segs[idx].isBloom && segmentDurationMs(samples, segs[idx]) < 1_000L && segs[idx].count < 3
            }
            if (tinyIdx != null) {
                val mergeTarget = chooseBestNeighborToMerge(samples, segs, tinyIdx)
                if (mergeTarget != null) {
                    val left = minOf(tinyIdx, mergeTarget)
                    mergeAdjacent(segs, left)
                    changed = true
                }
            }
        }

        // 3c. Bottom-up greedy merging down to [minStages, maxStages]
        while (segs.size > granularity.maxStages) {
            val bestLeft = findCheapestMergePair(samples, segs, allowBloomMerge = false)
                ?: findCheapestMergePair(samples, segs, allowBloomMerge = true)
                ?: break
            mergeAdjacent(segs, bestLeft)
        }

        // Continue merging very similar adjacent non-bloom segments down to minStages
        while (segs.size > granularity.minStages) {
            val bestLeft = findCheapestMergePair(samples, segs, allowBloomMerge = false) ?: break
            val a = segs[bestLeft]
            val b = segs[bestLeft + 1]
            if (shouldMergeWithinTarget(samples, a, b, granularity)) {
                mergeAdjacent(segs, bestLeft)
            } else {
                break
            }
        }

        // 3d. If a long varying shot has fewer segments than minStages (e.g. DETAILED on a smooth ramp/taper),
        // split the highest-variation non-bloom segment so DETAILED genuinely tracks slopes closer than SIMPLE.
        while (segs.size < granularity.minStages) {
            val splitCandidate = findBestSegmentToSplit(samples, segs, granularity) ?: break
            val (segIdx, splitIdx) = splitCandidate
            val orig = segs[segIdx]
            segs[segIdx] = Segment(orig.startIdx, splitIdx - 1, isBloom = false, leverBoundaryBefore = orig.leverBoundaryBefore)
            segs.add(segIdx + 1, Segment(splitIdx, orig.endIdx, isBloom = false, leverBoundaryBefore = false))
        }

        // Absolute protocol cap <= 20 stages
        while (segs.size > AdvancedCurveProfile.MAX_STAGES) {
            val bestLeft = findCheapestMergePair(samples, segs, allowBloomMerge = true) ?: break
            mergeAdjacent(segs, bestLeft)
        }

        return segs
    }

    private fun subdivideNonBloomRun(
        samples: List<CleanedSample>,
        start: Int,
        end: Int,
        leverBefore: Boolean,
    ): List<Segment> {
        val duration = samples[end].relMs - samples[start].relMs
        if (duration <= 2_500L || end - start + 1 <= 4) {
            return listOf(Segment(start, end, isBloom = false, leverBoundaryBefore = leverBefore))
        }
        val result = mutableListOf<Segment>()
        var curStart = start
        var isFirst = true
        var i = start + 1
        while (i <= end) {
            val elapsed = samples[i].relMs - samples[curStart].relMs
            val lowPPrev = samples[i - 1].smoothPressureTenths < LOW_PRESSURE_FLOW_THRESHOLD_TENTHS
            val lowPCur = samples[i].smoothPressureTenths < LOW_PRESSURE_FLOW_THRESHOLD_TENTHS
            val regimeFlip = lowPPrev != lowPCur && elapsed >= 1_000L
            val chunkReached = elapsed >= 2_200L && (samples[end].relMs - samples[i].relMs) >= 1_200L
            if (regimeFlip || chunkReached) {
                result += Segment(curStart, i - 1, isBloom = false, leverBoundaryBefore = if (isFirst) leverBefore else false)
                curStart = i
                isFirst = false
            }
            i++
        }
        result += Segment(curStart, end, isBloom = false, leverBoundaryBefore = if (isFirst) leverBefore else false)
        return result
    }

    private fun segmentDurationMs(samples: List<CleanedSample>, seg: Segment): Long {
        val startMs = if (seg.startIdx > 0) samples[seg.startIdx - 1].relMs else samples[seg.startIdx].relMs
        return (samples[seg.endIdx].relMs - startMs).coerceAtLeast(0L)
    }

    private fun isLowPressureFlowSegment(samples: List<CleanedSample>, seg: Segment): Boolean {
        if (seg.isBloom) return false
        var lowCount = 0
        val pressures = ArrayList<Int>(seg.count)
        for (i in seg.startIdx..seg.endIdx) {
            val p = samples[i].smoothPressureTenths
            pressures += p
            if (p < LOW_PRESSURE_FLOW_THRESHOLD_TENTHS) lowCount++
        }
        val medP = medianInt(pressures)
        return medP < LOW_PRESSURE_FLOW_THRESHOLD_TENTHS && lowCount * 4 >= seg.count * 3
    }

    private fun segmentMedianPressure(samples: List<CleanedSample>, seg: Segment): Int =
        medianInt((seg.startIdx..seg.endIdx).map { samples[it].smoothPressureTenths })

    private fun segmentMedianFlow(samples: List<CleanedSample>, seg: Segment): Int =
        medianInt((seg.startIdx..seg.endIdx).map { samples[it].smoothFlowTenths })

    private fun chooseBestNeighborToMerge(
        samples: List<CleanedSample>,
        segs: List<Segment>,
        idx: Int,
    ): Int? {
        val leftOk = idx > 0 && !segs[idx - 1].isBloom
        val rightOk = idx < segs.lastIndex && !segs[idx + 1].isBloom
        return when {
            leftOk && rightOk -> {
                val cLeft = mergeCost(samples, segs[idx - 1], segs[idx])
                val cRight = mergeCost(samples, segs[idx], segs[idx + 1])
                if (cLeft <= cRight) idx - 1 else idx + 1
            }
            leftOk -> idx - 1
            rightOk -> idx + 1
            else -> null
        }
    }

    private fun mergeAdjacent(segs: MutableList<Segment>, leftIdx: Int) {
        val a = segs[leftIdx]
        val b = segs[leftIdx + 1]
        segs[leftIdx] = Segment(
            startIdx = a.startIdx,
            endIdx = b.endIdx,
            isBloom = a.isBloom && b.isBloom,
            leverBoundaryBefore = a.leverBoundaryBefore,
        )
        segs.removeAt(leftIdx + 1)
    }

    private fun findCheapestMergePair(
        samples: List<CleanedSample>,
        segs: List<Segment>,
        allowBloomMerge: Boolean,
    ): Int? {
        var bestIdx: Int? = null
        var bestCost = Double.POSITIVE_INFINITY
        for (i in 0 until segs.lastIndex) {
            val a = segs[i]
            val b = segs[i + 1]
            if (!allowBloomMerge && (a.isBloom != b.isBloom)) continue
            val cost = mergeCost(samples, a, b)
            if (cost < bestCost) {
                bestCost = cost
                bestIdx = i
            }
        }
        return bestIdx
    }

    /** Ward-like SSE increase in pressure/flow space with lever-anchor and control-regime protection. */
    private fun mergeCost(samples: List<CleanedSample>, a: Segment, b: Segment): Double {
        if (a.isBloom && b.isBloom) return 0.0
        if (a.isBloom != b.isBloom) return 1e9

        val aFlow = isLowPressureFlowSegment(samples, a)
        val bFlow = isLowPressureFlowSegment(samples, b)
        val aP = segmentMedianPressure(samples, a).toDouble()
        val bP = segmentMedianPressure(samples, b).toDouble()
        val aF = segmentMedianFlow(samples, a).toDouble()
        val bF = segmentMedianFlow(samples, b).toDouble()

        val nA = a.count.toDouble()
        val nB = b.count.toDouble()
        val wardWeight = (nA * nB) / (nA + nB)

        val deltaP = abs(aP - bP)
        val deltaF = abs(aF - bF)
        var cost = if (aFlow && bFlow) {
            wardWeight * (deltaF * deltaF * 4.0 + deltaP * deltaP)
        } else {
            wardWeight * (deltaP * deltaP + 0.15 * deltaF * deltaF)
        }

        // Strongly prefer keeping low-pressure FLOW preinfusion separate from high-pressure stages
        if (aFlow != bFlow) {
            cost = (cost + 400.0) * 3.0
        }
        // Protect intentional human lever movements from being merged away before natural puck decay
        if (b.leverBoundaryBefore && (deltaP >= 5.0 || deltaF >= 4.0 || aFlow != bFlow)) {
            cost = (cost + 80.0) * 2.8
        }
        return cost
    }

    private fun shouldMergeWithinTarget(
        samples: List<CleanedSample>,
        a: Segment,
        b: Segment,
        granularity: ExtractionGranularity,
    ): Boolean {
        if (a.isBloom && b.isBloom) return true
        if (a.isBloom || b.isBloom) return false
        val aFlow = isLowPressureFlowSegment(samples, a)
        val bFlow = isLowPressureFlowSegment(samples, b)
        if (aFlow != bFlow) return false
        val deltaP = abs(segmentMedianPressure(samples, a) - segmentMedianPressure(samples, b)).toDouble()
        val deltaF = abs(segmentMedianFlow(samples, a) - segmentMedianFlow(samples, b)).toDouble()
        // Never silently merge across an intentional lever anchor when pressure/flow actually changed
        if (b.leverBoundaryBefore && granularity != ExtractionGranularity.SIMPLE &&
            (deltaP >= 6.0 || (aFlow && deltaF >= 4.0))
        ) {
            return false
        }
        return if (aFlow && bFlow) {
            deltaF <= granularity.mergeFlowThresholdTenths
        } else {
            deltaP <= granularity.mergePressureThresholdTenths
        }
    }

    private fun findBestSegmentToSplit(
        samples: List<CleanedSample>,
        segs: List<Segment>,
        granularity: ExtractionGranularity,
    ): Pair<Int, Int>? {
        var bestSegIdx = -1
        var bestSplitIdx = -1
        var bestGain = 0.0
        for (idx in segs.indices) {
            val seg = segs[idx]
            if (seg.isBloom || seg.count < 6) continue
            val durMs = segmentDurationMs(samples, seg)
            if (durMs < 3_500L) continue
            val pMin = (seg.startIdx..seg.endIdx).minOf { samples[it].smoothPressureTenths }
            val pMax = (seg.startIdx..seg.endIdx).maxOf { samples[it].smoothPressureTenths }
            if (pMax - pMin < granularity.splitPressureRangeTenths) continue

            val totalSse = pressureSse(samples, seg.startIdx, seg.endIdx)
            for (cut in (seg.startIdx + 2)..(seg.endIdx - 2)) {
                val leftDur = samples[cut - 1].relMs - samples[seg.startIdx].relMs
                val rightDur = samples[seg.endIdx].relMs - samples[cut].relMs
                if (leftDur < 1_500L || rightDur < 1_500L) continue
                val gain = totalSse - (pressureSse(samples, seg.startIdx, cut - 1) + pressureSse(samples, cut, seg.endIdx))
                if (gain > bestGain) {
                    bestGain = gain
                    bestSegIdx = idx
                    bestSplitIdx = cut
                }
            }
        }
        return if (bestSegIdx >= 0 && bestGain > 25.0) bestSegIdx to bestSplitIdx else null
    }

    private fun pressureSse(samples: List<CleanedSample>, start: Int, end: Int): Double {
        var sum = 0.0
        val count = end - start + 1
        for (i in start..end) sum += samples[i].smoothPressureTenths
        val mean = sum / count
        var sse = 0.0
        for (i in start..end) {
            val diff = samples[i].smoothPressureTenths - mean
            sse += diff * diff
        }
        return sse
    }

    // --- Step 4 & 5: Stage action classification + weight-first / fallback exit synthesis ---

    private fun assessNetBeverageWeight(samples: List<CleanedSample>): Pair<Boolean, Int> {
        val withWeight = samples.mapNotNull { s -> s.beverageHundredthsGram?.let { s.index to it } }
        if (withWeight.size < 4) return false to 0
        val secondHalfStart = samples.size / 2
        val secondHalfTotal = (samples.size - secondHalfStart).coerceAtLeast(1)
        val secondHalfWeighted = withWeight.count { it.first >= secondHalfStart }
        if (secondHalfWeighted * 10 < secondHalfTotal * 4) return false to 0

        val tailValues = withWeight.takeLast(minOf(3, withWeight.size)).map { it.second }
        val headValues = withWeight.take(minOf(3, withWeight.size)).map { it.second }
        val finalNet = medianInt(tailValues)
        val startNet = medianInt(headValues)
        val growth = finalNet - startNet
        val reliable = finalNet in MIN_RELIABLE_NET_WEIGHT_HG..AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG &&
            growth >= MIN_RELIABLE_NET_WEIGHT_HG
        return reliable to quantizeTenthGram(finalNet.coerceIn(MIN_WEIGHT_STEP_HG, AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG))
    }

    private fun buildStages(
        cleaned: List<CleanedSample>,
        segments: List<Segment>,
        hasReliableScale: Boolean,
        finalNetWeightHg: Int,
        labels: ExtractedStageLabels,
    ): List<AdvancedCurveProfile.Stage> {
        val result = ArrayList<AdvancedCurveProfile.Stage>(segments.size)
        var prevWeightExitHg = 0

        for (i in segments.indices) {
            val seg = segments[i]
            val isLast = i == segments.lastIndex
            val segDurationMs = segmentDurationMs(cleaned, seg)
            val segDurationSec = (segDurationMs / 1000.0).roundToInt()
                .coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC)
            val startWater = if (seg.startIdx > 0) cleaned[seg.startIdx - 1].relWaterTenths else cleaned[seg.startIdx].relWaterTenths
            val deltaWaterTenths = (cleaned[seg.endIdx].relWaterTenths - startWater).coerceAtLeast(0)
            val deltaWaterMl = (deltaWaterTenths / 10.0).roundToInt()

            // Action & Target
            val action: AdvancedCurveProfile.StageAction
            val targetTenths: Int
            when {
                seg.isBloom -> {
                    action = AdvancedCurveProfile.StageAction.BLOOM
                    targetTenths = 0
                }
                isLowPressureFlowSegment(cleaned, seg) -> {
                    action = AdvancedCurveProfile.StageAction.FLOW
                    targetTenths = segmentMedianFlow(cleaned, seg).coerceIn(10, 100)
                }
                else -> {
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT
                    targetTenths = segmentMedianPressure(cleaned, seg).coerceIn(10, 120)
                }
            }

            // Stage display name
            val stageName = chooseStageName(
                index = i,
                total = segments.size,
                action = action,
                targetTenths = targetTenths,
                prevTargetTenths = result.lastOrNull()?.targetTenths,
                labels = labels,
            )

            // Exit condition & safety guardrails
            if (action == AdvancedCurveProfile.StageAction.BLOOM) {
                result += AdvancedCurveProfile.Stage(
                    name = stageName,
                    action = action,
                    targetTenths = 0,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = segDurationSec,
                )
                continue
            }

            if (hasReliableScale) {
                val segEndWeightHg = segmentEndNetWeightHg(cleaned, seg)
                val quantizedEnd = segEndWeightHg?.let(::quantizeTenthGram) ?: 0
                val minAllowedWeight = prevWeightExitHg + MIN_WEIGHT_STEP_HG
                val canUseWeight = if (isLast) {
                    finalNetWeightHg >= minAllowedWeight
                } else {
                    quantizedEnd >= minAllowedWeight && (finalNetWeightHg - quantizedEnd) >= MIN_WEIGHT_STEP_HG
                }

                if (canUseWeight) {
                    val exitWeight = if (isLast) {
                        finalNetWeightHg.coerceIn(minAllowedWeight, AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
                    } else {
                        quantizedEnd.coerceIn(minAllowedWeight, (finalNetWeightHg - MIN_WEIGHT_STEP_HG).coerceAtLeast(minAllowedWeight))
                    }
                    prevWeightExitHg = exitWeight
                    val safetyTimeout = maxOf((segDurationSec * 1.6 + 8.0).roundToInt(), segDurationSec + 10)
                        .coerceIn(AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC, 120)
                    val safetyWater = maxOf((deltaWaterMl * 1.5 + 15.0).roundToInt(), deltaWaterMl + 15)
                        .coerceIn(20, 150)
                    result += AdvancedCurveProfile.Stage(
                        name = stageName,
                        action = action,
                        targetTenths = targetTenths,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = exitWeight,
                        safetyTimeoutSeconds = safetyTimeout,
                        safetyWaterMl = safetyWater,
                    )
                } else {
                    // Pre-yield (before first drop) or zero-yield stage: use WATER if meaningful pour, else TIME
                    result += buildTimeOrWaterStage(
                        name = stageName,
                        action = action,
                        targetTenths = targetTenths,
                        segDurationSec = segDurationSec,
                        deltaWaterMl = deltaWaterMl,
                    )
                }
            } else {
                // Scale-less fallback: TIME / WATER exits
                result += buildTimeOrWaterStage(
                    name = stageName,
                    action = action,
                    targetTenths = targetTenths,
                    segDurationSec = segDurationSec,
                    deltaWaterMl = deltaWaterMl,
                )
            }
        }
        return result
    }

    private fun buildTimeOrWaterStage(
        name: String,
        action: AdvancedCurveProfile.StageAction,
        targetTenths: Int,
        segDurationSec: Int,
        deltaWaterMl: Int,
    ): AdvancedCurveProfile.Stage {
        return if (deltaWaterMl >= 5) {
            val waterTenths = (deltaWaterMl.coerceIn(5, 300) * 10)
            AdvancedCurveProfile.Stage(
                name = name,
                action = action,
                targetTenths = targetTenths,
                exitType = AdvancedCurveProfile.ExitConditionType.WATER,
                exitValue = waterTenths,
            )
        } else {
            AdvancedCurveProfile.Stage(
                name = name,
                action = action,
                targetTenths = targetTenths,
                exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                exitValue = segDurationSec,
            )
        }
    }

    private fun segmentEndNetWeightHg(samples: List<CleanedSample>, seg: Segment): Int? {
        val tail = mutableListOf<Int>()
        for (i in seg.endIdx downTo seg.startIdx) {
            samples[i].beverageHundredthsGram?.let {
                tail += it
                if (tail.size >= 3) return medianInt(tail)
            }
        }
        return if (tail.isEmpty()) null else medianInt(tail)
    }

    private fun chooseStageName(
        index: Int,
        total: Int,
        action: AdvancedCurveProfile.StageAction,
        targetTenths: Int,
        prevTargetTenths: Int?,
        labels: ExtractedStageLabels,
    ): String = when {
        action == AdvancedCurveProfile.StageAction.BLOOM -> labels.bloom
        index == 0 && (action == AdvancedCurveProfile.StageAction.FLOW || targetTenths <= 45) -> labels.preinfuse
        index == total - 1 && total >= 3 -> labels.finish
        prevTargetTenths != null && action.isPressure && targetTenths < prevTargetTenths - 10 -> labels.taper
        else -> labels.main
    }.take(AdvancedCurveProfile.MAX_STAGE_NAME_LENGTH)

    /** Guarantees sum of per-stage effective safety water budgets stays strictly <= 500 mL. */
    private fun enforceTotalSafetyWaterBudget(
        stages: List<AdvancedCurveProfile.Stage>,
    ): List<AdvancedCurveProfile.Stage> {
        val probe = AdvancedCurveProfile(stages)
        val rawSum = stages.indices.sumOf { probe.effectiveSafetyWaterMl(it) }
        if (rawSum <= MAX_TOTAL_SAFETY_WATER_ML) return stages

        val scale = (MAX_TOTAL_SAFETY_WATER_ML - stages.size * 2).toDouble() / rawSum.toDouble()
        val scaled = stages.mapIndexed { idx, st ->
            val current = probe.effectiveSafetyWaterMl(idx)
            val reduced = (current * scale).toInt()
                .coerceIn(AdvancedCurveProfile.MIN_SAFETY_WATER_ML, AdvancedCurveProfile.MAX_SAFETY_WATER_ML)
            st.copy(safetyWaterMl = reduced)
        }.toMutableList()

        // Final trim if rounding pushed sum slightly over 500 mL
        var checkProfile = AdvancedCurveProfile(scaled)
        var excess = scaled.indices.sumOf { checkProfile.effectiveSafetyWaterMl(it) } - MAX_TOTAL_SAFETY_WATER_ML
        while (excess > 0) {
            val widest = scaled.indices.maxByOrNull { checkProfile.effectiveSafetyWaterMl(it) } ?: break
            val cur = checkProfile.effectiveSafetyWaterMl(widest)
            if (cur <= AdvancedCurveProfile.MIN_SAFETY_WATER_ML) break
            val cut = minOf(excess, cur - AdvancedCurveProfile.MIN_SAFETY_WATER_ML)
            scaled[widest] = scaled[widest].copy(safetyWaterMl = cur - cut)
            checkProfile = AdvancedCurveProfile(scaled)
            excess -= cut
        }
        return scaled
    }

    private fun quantizeTenthGram(hundredths: Int): Int = ((hundredths + 5) / 10) * 10

    private fun medianFilter(input: IntArray, window: Int): IntArray {
        val n = input.size
        if (n <= 2 || window <= 1) return input.copyOf()
        val half = window / 2
        val out = IntArray(n)
        val buf = IntArray(window)
        for (i in 0 until n) {
            var count = 0
            val lo = (i - half).coerceAtLeast(0)
            val hi = (i + half).coerceAtMost(n - 1)
            for (k in lo..hi) buf[count++] = input[k]
            buf.sort(0, count)
            out[i] = buf[count / 2]
        }
        return out
    }

    private fun medianInt(values: List<Int>): Int {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }
}
