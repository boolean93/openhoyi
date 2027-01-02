package io.openhoyi.mobile

/**
 * Fixed physical units and the display-only range policy per metric.
 *
 * [initialLow]/[initialHigh] are the small realtime starting range; the observed values then
 * drive it outward (only-expand). [emptyLow]/[emptyHigh] keep the established history fallback for
 * a cup without samples. [minSpan] stops a nearly flat cup from being magnified into a misleading
 * huge swing, and [anchorZero] keeps the low-frequency physical scales (pressure/water/weight/flow)
 * anchored around zero while temperature keeps its observed interval.
 */
internal enum class ChartMetric(
    val unit: String,
    val minSpan: Float,
    val initialLow: Float,
    val initialHigh: Float,
    val emptyLow: Float,
    val emptyHigh: Float,
    val anchorZero: Boolean,
) {
    PRESSURE("bar", 4f, 0f, 2f, 0f, 10f, true),
    WATER("mL", 10f, 0f, 10f, 0f, 40f, true),
    // Weight retains independent grams, never inferred from machine water volume.
    WEIGHT("g", 10f, 0f, 10f, 0f, 40f, true),
    YIELD("g", 10f, 0f, 10f, 0f, 40f, true),
    TEMPERATURE("°C", 5f, 90f, 95f, 88f, 98f, false),
    FLOW("g/s", 2f, 0f, 1f, 0f, 4f, true),
    WATER_FLOW("mL/s", 2f, 0f, 1f, 0f, 4f, true),
    /** Left-lever manual opening (0..100%): full-height normalized overlay, never owns a Y axis. */
    LEVER_OPENING("%", 100f, 0f, 100f, 0f, 100f, true),
}

/** Realtime Y axes expand only after observed data reaches 85% of the current range. */
internal const val LIVE_EXPANSION_THRESHOLD = 0.85f
/** One expansion step reserves 40% above the observed peak and grows the old high by 60%. */
internal const val LIVE_EXPANSION_HEADROOM = 1.4f
internal const val LIVE_EXPANSION_FACTOR = 1.6f
/** The observed peak must sit in the upper 8% of the axis, otherwise the curve looks flat. */
internal const val LIVE_MAX_OBSERVED_FRACTION = 0.92f

internal val historicalMetrics = listOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.WEIGHT, ChartMetric.TEMPERATURE)
internal val liveMetrics = listOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.FLOW, ChartMetric.TEMPERATURE)

internal val selectableLiveMetrics = listOf(
    ChartMetric.PRESSURE,
    ChartMetric.WATER,
    ChartMetric.WATER_FLOW,
    ChartMetric.FLOW,
    ChartMetric.TEMPERATURE,
    ChartMetric.YIELD,
)

/** Shared flow axis & readout slot state (machine water flow mL/s vs cup scale flow g/s). */
internal object SharedFlowAxis {
    enum class Mode { NONE, WATER_ONLY, CUP_ONLY, DUAL }

    fun mode(
        data: FourMetricChartData,
        unavailableMetrics: Set<ChartMetric> = emptySet(),
        historicalSnapshot: Boolean = false,
    ): Mode {
        val water = data.series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
        val cup = data.series.firstOrNull { it.metric == ChartMetric.FLOW }
        if (water == null && cup == null) return Mode.NONE
        if (water == null) return Mode.CUP_ONLY
        if (cup == null) return Mode.WATER_ONLY
        val hasCupData = cup.current.isNotEmpty() || cup.reference.isNotEmpty()
        val cupEffective = hasCupData || (!historicalSnapshot && ChartMetric.FLOW !in unavailableMetrics)
        return if (cupEffective) Mode.DUAL else Mode.WATER_ONLY
    }

    /** Cycles focus on the dual-flow readout slot: WATER_FLOW -> FLOW -> null. */
    fun nextDualFocus(currentSelected: ChartMetric?): ChartMetric? = when (currentSelected) {
        ChartMetric.WATER_FLOW -> ChartMetric.FLOW
        ChartMetric.FLOW -> null
        else -> ChartMetric.WATER_FLOW
    }

    /** Maps WATER_FLOW onto the shared flow readout slot (keyed by FLOW in liveTiles/liveRanges). */
    fun rangeSlotMetric(metric: ChartMetric): ChartMetric =
        if (metric == ChartMetric.WATER_FLOW) ChartMetric.FLOW else metric

    /** Formats the flow axis range for both slot content descriptions and standalone info dialogs. */
    fun formatFlowRange(
        data: FourMetricChartData,
        mode: Mode,
        metric: ChartMetric,
        missingText: String,
        formatNumber: (Float) -> String,
    ): String {
        val water = data.series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
        val cup = data.series.firstOrNull { it.metric == ChartMetric.FLOW }
        return when (mode) {
            Mode.DUAL -> (water ?: cup)?.range?.let {
                "${formatNumber(it.low)}–${formatNumber(it.high)} mL/s · g/s"
            } ?: missingText
            Mode.WATER_ONLY -> (water ?: cup)?.range?.let {
                "${formatNumber(it.low)}–${formatNumber(it.high)} ${ChartMetric.WATER_FLOW.unit}"
            } ?: missingText
            Mode.CUP_ONLY, Mode.NONE -> {
                val active = if (metric == ChartMetric.WATER_FLOW) (water ?: cup) else cup
                val unit = if (metric == ChartMetric.WATER_FLOW) ChartMetric.WATER_FLOW.unit else ChartMetric.FLOW.unit
                active?.range?.let { "${formatNumber(it.low)}–${formatNumber(it.high)} $unit" } ?: missingText
            }
        }
    }

    /** Filters live/standalone series down to the user's currently visible curves. */
    fun filterVisible(
        data: FourMetricChartData,
        visibleMetrics: Set<ChartMetric>,
        liveChart: Boolean,
    ): FourMetricChartData =
        if (liveChart) data.copy(series = data.series.filter { it.metric in visibleMetrics }) else data

    /** Planned left/right axis columns from visible series, collapsing dual flow into one right column. */
    fun axisColumns(
        data: FourMetricChartData,
        unavailableMetrics: Set<ChartMetric> = emptySet(),
        historicalSnapshot: Boolean = false,
    ): Pair<List<ChartMetric>, List<ChartMetric>> {
        val left = listOf(ChartMetric.TEMPERATURE, ChartMetric.PRESSURE)
            .filter { m -> data.series.any { it.metric == m } }
        val flowMode = mode(data, unavailableMetrics, historicalSnapshot)
        val flowRepresentative = when (flowMode) {
            Mode.WATER_ONLY, Mode.DUAL -> ChartMetric.WATER_FLOW
            Mode.CUP_ONLY -> ChartMetric.FLOW
            Mode.NONE -> null
        }
        val right = buildList {
            flowRepresentative?.let { add(it) }
            listOf(ChartMetric.YIELD, ChartMetric.WATER)
                .filter { m -> data.series.any { it.metric == m } }
                .forEach { add(it) }
        }
        return left to right
    }
}

/** Shared column geometry for the dual-flow readout slot so decimal points align vertically. */
internal object DualFlowColumnLayout {
    val UNITS: List<String> = listOf(ChartMetric.WATER_FLOW.unit, ChartMetric.FLOW.unit)

    fun lockedUnitColumnWidthPx(measureText: (String) -> Float): Int =
        UNITS.maxOf { kotlin.math.ceil(measureText(it).toDouble()).toInt() }.coerceAtLeast(0)

    fun numberRightEdgePx(rowContentWidthPx: Int, unitGapPx: Int, lockedUnitWidthPx: Int): Int =
        (rowContentWidthPx - lockedUnitWidthPx - unitGapPx).coerceAtLeast(0)
}

internal data class ChartValue(val elapsedMs: Long, val value: Float, val estimated: Boolean = false)
internal data class ChartRange(val low: Float, val high: Float)
internal data class MetricChartSeries(
    val metric: ChartMetric,
    val current: List<List<ChartValue>>,
    val reference: List<List<ChartValue>>,
    val range: ChartRange,
    /** Major-tick step of [range]; range.low/high are exact multiples of it. */
    val step: Float,
)

internal data class FourMetricChartData(
    val series: List<MetricChartSeries>,
    val observedThroughMs: Long?,
    val timeEndMs: Long,
    val waterResetsMs: List<Long>,
    val referenceWaterResetsMs: List<Long>,
    val pauseBaselineMs: Set<Long> = emptySet(),
    /** Left edge of the displayed time window; whole-cup projections start at zero. */
    val timeStartMs: Long = 0L,
    /** Observed non-brewing / pause timestamps (`brewing == false`) so display gap-bridging never crosses a real pause. */
    val nonBrewingBreakMs: List<Long> = emptyList(),
    val referenceNonBrewingBreakMs: List<Long> = emptyList(),
)

/** Display-only projection: no interpolation, sampling changes, or inferred cup tare. */
internal object FourMetricChartProjection {
    /**
     * [previousRanges] belongs to the caller's same-shot display session; reset it for a new shot.
     * The realtime projection starts from the small per-metric defaults and grows only from the
     * current cup's observed values; the reference cup is still drawn but must not pre-size the
     * axes. With no current observation yet (idle preview) the reference cup supplies the axis and
     * time extent so the previous curve stays fully previewable. The history/comparison projection
     * adapts to the whole observed cup (current + reference).
     * Historical weight remains raw scale weight. Live flow is the display-only scale derivative.
     * timeEndMs is an axis bound, while observedThroughMs describes only current observations.
     */
    fun build(
        points: List<ShotPoint>,
        reference: List<ShotPoint>,
        previousRanges: Map<ChartMetric, ChartRange> = emptyMap(),
        livePauseBaseline: Boolean = false,
        liveFlow: Boolean = false,
        /** Realtime throttle: when false only a clipping (must) expansion is allowed. */
        allowLiveExpansion: Boolean = true,
        /** Recipe-derived final targets; the first needed expansion usually lands directly here. */
        expectedLiveRanges: Map<ChartMetric, ChartRange> = emptyMap(),
        /** Last rendered steps, so a throttled ("held") frame keeps range and step unchanged. */
        previousSteps: Map<ChartMetric, Float> = emptyMap(),
        /** First expansion of a cup: expand every recipe-targeted live axis in this one pass. */
        expandAllLiveAxes: Boolean = false,
        includeLiveWeight: Boolean = false,
        fixedLiveAxes: Boolean = false,
        fixedInitialTimeSeconds: Int = FixedChartAxes.DEFAULT_INITIAL_TIME_SECONDS,
        includeWaterFlow: Boolean = false,
        visibleLiveMetrics: Set<ChartMetric>? = null,
        includeLeverOpening: Boolean = false,
    ): FourMetricChartData {
        validate(points)
        validate(reference)
        expectedLiveRanges.forEach { (metric, range) ->
            require(range.low.isFinite() && range.high.isFinite() && range.low < range.high) {
                "Expected live range for $metric must be finite and increasing"
            }
        }
        // A live cup with no observations yet previews the reference cup; once the current cup
        // has any point, its own progress alone drives both axes.
        val referenceDrivesLiveAxes = liveFlow && points.isEmpty()
        val hasLeverOpeningData = points.any { it.chartLeverOpeningPercent != null } ||
            reference.any { it.chartLeverOpeningPercent != null }
        val rawMetrics = if (liveFlow) {
            (if (includeLiveWeight) selectableLiveMetrics else liveMetrics) +
                listOfNotNull(ChartMetric.LEVER_OPENING.takeIf { includeLeverOpening })
        } else {
            historicalMetrics + listOfNotNull(
                ChartMetric.WATER_FLOW.takeIf { includeWaterFlow },
                ChartMetric.YIELD.takeIf { points.any { it.beverageHundredthsGram != null } || reference.any { it.beverageHundredthsGram != null } },
                ChartMetric.LEVER_OPENING.takeIf { hasLeverOpeningData },
            )
        }
        val segmented = rawMetrics.mapNotNull { metric ->
            val current = segments(points, metric, livePauseBaseline, liveFlow)
            val historic = segments(reference, metric, livePauseBaseline = false, liveFlow = false)
            if (metric in setOf(ChartMetric.WEIGHT, ChartMetric.YIELD, ChartMetric.LEVER_OPENING) && current.isEmpty() && historic.isEmpty()) {
                return@mapNotNull null
            }
            Triple(metric, current, historic)
        }
        val shareFlowAxis = liveFlow && !fixedLiveAxes &&
            visibleLiveMetrics != null &&
            ChartMetric.WATER_FLOW in visibleLiveMetrics &&
            ChartMetric.FLOW in visibleLiveMetrics
        val sharedFlowAxis: ChartAxisScale.YAxis? = if (shareFlowAxis) {
            val flowEntries = segmented.filter { (metric, _, _) ->
                metric == ChartMetric.WATER_FLOW || metric == ChartMetric.FLOW
            }
            val combinedValues = flowEntries.flatMap { (_, current, historic) ->
                (if (referenceDrivesLiveAxes) current + historic else current).flatten().map { it.value }
            }
            val oldRanges = listOfNotNull(previousRanges[ChartMetric.WATER_FLOW], previousRanges[ChartMetric.FLOW])
            oldRanges.forEach { old ->
                require(old.low.isFinite() && old.high.isFinite() && old.low < old.high)
            }
            val combinedOld = oldRanges.takeIf { it.isNotEmpty() }?.let { list ->
                ChartRange(list.minOf { it.low }, list.maxOf { it.high })
            }
            val expectedList = listOfNotNull(expectedLiveRanges[ChartMetric.WATER_FLOW], expectedLiveRanges[ChartMetric.FLOW])
            val combinedExpected = expectedList.takeIf { it.isNotEmpty() }?.let { list ->
                ChartRange(list.minOf { it.low }, list.maxOf { it.high })
            }
            val prevStep = previousSteps[ChartMetric.WATER_FLOW] ?: previousSteps[ChartMetric.FLOW]
            val anyCurrent = flowEntries.any { (_, current, _) -> current.isNotEmpty() }
            axis(
                ChartMetric.WATER_FLOW,
                combinedValues,
                combinedOld,
                live = true,
                allowLiveExpansion = allowLiveExpansion,
                expected = combinedExpected,
                previousStep = prevStep,
                expandAll = expandAllLiveAxes && anyCurrent,
            )
        } else null
        val series = segmented.map { (metric, current, historic) ->
            val axisValues = if (!liveFlow || referenceDrivesLiveAxes) current + historic else current
            val values = axisValues.flatten().map { it.value }
            val old = previousRanges[metric]
            if (old != null) {
                require(old.low.isFinite() && old.high.isFinite() && old.low < old.high)
            }
            val axis = when {
                metric == ChartMetric.LEVER_OPENING -> ChartAxisScale.YAxis(ChartRange(0f, 100f), 20f)
                liveFlow && fixedLiveAxes -> FixedChartAxes.axis(metric)
                sharedFlowAxis != null && (metric == ChartMetric.WATER_FLOW || metric == ChartMetric.FLOW) -> sharedFlowAxis
                else -> axis(metric, values, old, live = liveFlow,
                    allowLiveExpansion = allowLiveExpansion,
                    expected = expectedLiveRanges[metric],
                    previousStep = previousSteps[metric],
                    expandAll = expandAllLiveAxes && current.isNotEmpty())
            }
            MetricChartSeries(metric, current, historic, axis.range, axis.step)
        }
        val referenceEnd = if (!liveFlow || referenceDrivesLiveAxes)
            reference.lastOrNull()?.elapsedMs ?: 0L else 0L
        val observedThrough = points.lastOrNull()?.elapsedMs
        val timeEnd = when {
            // In fixed mode, only the current cup can extend the initial time range.
            liveFlow && fixedLiveAxes -> maxOf(FixedChartAxes.initialTimeSeconds(fixedInitialTimeSeconds) * 1_000L,
                observedThrough ?: 0L)
            liveFlow -> maxOf(10_000L, observedThrough ?: referenceEnd)
            // Historical/comparison charts snap the whole-cup end to a readable time step.
            else -> ChartAxisScale.timeAxis(maxOf(1000L, observedThrough ?: 0L, referenceEnd), roundUp = true).endMs
        }
        return FourMetricChartData(
            series = series,
            observedThroughMs = observedThrough,
            timeEndMs = timeEnd,
            waterResetsMs = resets(points),
            referenceWaterResetsMs = resets(reference),
            pauseBaselineMs = if (livePauseBaseline) pauseBaselines(points) else emptySet(),
            nonBrewingBreakMs = nonBrewingBreaks(points),
            referenceNonBrewingBreakMs = nonBrewingBreaks(reference),
        )
    }

    private fun axis(metric: ChartMetric, values: List<Float>, old: ChartRange?,
        live: Boolean, allowLiveExpansion: Boolean = true,
        expected: ChartRange? = null, previousStep: Float? = null,
        expandAll: Boolean = false): ChartAxisScale.YAxis {
        if (live) {
            val observedMax = values.maxOrNull()
            val observedMin = values.minOrNull()
            if (old == null) {
                // Small initial range; a first observation that already exceeds it (clipping)
                // expands immediately and generously. The cup's first sync expansion also expands
                // every recipe-targeted axis right away.
                val insideInitial = observedMax == null || (observedMax <= metric.initialHigh &&
                    observedMin!! >= metric.initialLow)
                if (insideInitial && !(expandAll && expected != null)) {
                    return ChartAxisScale.yAxis(metric.initialLow, metric.initialHigh,
                        targetDivisions = 5)
                }
                return expandLive(metric, metric.initialLow, metric.initialHigh,
                    observedMin, observedMax,
                    highTriggered = (observedMax ?: metric.initialHigh) > metric.initialHigh ||
                        (expandAll && expected != null),
                    lowTriggered = (observedMin ?: metric.initialLow) < metric.initialLow ||
                        (expandAll && expected != null && !metric.anchorZero),
                    targetDivisions = 4, expected = expected)
            }
            val span = old.high - old.low
            val highReached = observedMax != null &&
                observedMax >= old.low + span * LIVE_EXPANSION_THRESHOLD
            val lowReached = !metric.anchorZero && observedMin != null &&
                observedMin <= old.low + span * (1f - LIVE_EXPANSION_THRESHOLD)
            val highClipped = observedMax != null && observedMax > old.high
            val lowClipped = observedMin != null && observedMin < old.low
            val mustExpand = highClipped || lowClipped
            // A throttled observation keeps the current range unchanged: identical targets mean
            // no animation, which is what removes the multi-axis random ticks.
            if (!mustExpand && !(allowLiveExpansion && (highReached || lowReached))) {
                val step = previousStep ?: ChartAxisScale.stepForRange(old)
                if (!(expandAll && expected != null)) return ChartAxisScale.YAxis(old, step)
            }
            return expandLive(metric, old.low, old.high, observedMin, observedMax,
                highTriggered = highClipped || (allowLiveExpansion && highReached) ||
                    (expandAll && expected != null),
                lowTriggered = lowClipped || (allowLiveExpansion && lowReached) ||
                    (expandAll && expected != null && !metric.anchorZero),
                targetDivisions = 4, expected = expected)
        }
        var low: Float
        var high: Float
        if (values.isEmpty()) {
            low = minOf(metric.emptyLow, old?.low ?: metric.emptyLow)
            high = maxOf(metric.emptyHigh, old?.high ?: metric.emptyHigh)
        } else {
            low = values.min()
            high = values.max()
            if (metric.anchorZero) {
                low = minOf(low, 0f)
                high = maxOf(high, 0f)
            }
            if (high - low < metric.minSpan) {
                if (metric.anchorZero) {
                    high = low + metric.minSpan
                } else {
                    val center = (low + high) / 2f
                    low = center - metric.minSpan / 2f
                    high = center + metric.minSpan / 2f
                }
            }
            old?.let {
                low = minOf(low, it.low)
                high = maxOf(high, it.high)
            }
        }
        return ChartAxisScale.yAxis(low, high, targetDivisions = 5)
    }

    /**
     * One generous expansion step: a zero-anchored physical scale reserves 40% above the observed
     * peak and grows the old high by 60%; temperature keeps its interval shape and expands the
     * triggered side by span-relative margins. The nice rounding happens afterwards.
     */
    private fun expandLive(metric: ChartMetric, low: Float, high: Float,
        observedMin: Float?, observedMax: Float?, highTriggered: Boolean, lowTriggered: Boolean,
        targetDivisions: Int, expected: ChartRange?): ChartAxisScale.YAxis {
        // Trigger decisions are made by the caller from the real (possibly initial) span; only a
        // margin span below is floored to the metric minimum.
        val marginSpan = (high - low).coerceAtLeast(metric.minSpan)
        var newLow = low
        var newHigh = high
        if (expected != null && metric == ChartMetric.TEMPERATURE) {
            // Temperature adopts the integer recipe target (+-2 C) directly and is exempt from the
            // observed/newHigh<=0.92 fill rule (approaching the setpoint bound is normal; a true
            // overshoot is covered by the integer ceiling below). Minimum span still applies.
            var targetHigh = expected.high
            var targetLow = expected.low
            if (targetHigh - targetLow < metric.minSpan) targetLow = targetHigh - metric.minSpan
            if (observedMax != null && observedMax > targetHigh)
                targetHigh = ChartAxisScale.niceCeil(observedMax, 1f)
            if (observedMin != null && observedMin < targetLow)
                targetLow = kotlin.math.floor(observedMin)
            return ChartAxisScale.yAxis(minOf(low, targetLow), maxOf(high, targetHigh),
                targetDivisions = 5)
        } else if (expected != null) {
            // Zero-anchored physical scales adopt the already-nice recipe boundary directly; a
            // genuine overshoot extends it on the same nice grid instead of re-running a coarse
            // yAxis() that could jump from 10 to 15.
            var targetLow = expected.low
            var rawHigh = expected.high
            if (observedMax != null && observedMax > rawHigh)
                rawHigh = maxOf(observedMax * 1.2f, rawHigh * 1.2f)
            if (observedMin != null && observedMin < targetLow)
                targetLow = -maxOf(-observedMin * 1.2f, -targetLow * 1.2f)
            // Round the raw cover requirement to the same nice-boundary + 2-6 nice divisions rule
            // used by the recipe seeds, so the rendered major ticks never show 8.8/11.25/17.5.
            rawHigh = maxOf(rawHigh, high, observedMax ?: rawHigh)
            val boundary = ChartAxisScale.niceBoundary(rawHigh)
            val adoptedHigh = boundary?.high ?: rawHigh
            newLow = minOf(low, targetLow)
            val range = ChartRange(newLow, adoptedHigh)
            val step = when {
                low == 0f && newLow == 0f && boundary != null -> boundary.step
                else -> ChartAxisScale.stepForNiceRange(range)
            }
            return ChartAxisScale.YAxis(range, if (step > 0f) step else ChartAxisScale.stepForNiceRange(range))
        } else if (metric.anchorZero) {
            if (highTriggered && observedMax != null)
                newHigh = maxOf(observedMax * LIVE_EXPANSION_HEADROOM,
                    if (high > 0f) high * LIVE_EXPANSION_FACTOR else observedMax * LIVE_EXPANSION_HEADROOM)
            if (lowTriggered && observedMin != null)
                newLow = minOf(observedMin * LIVE_EXPANSION_HEADROOM,
                    if (low < 0f) low * LIVE_EXPANSION_FACTOR else observedMin * LIVE_EXPANSION_HEADROOM)
        } else {
            if (highTriggered && observedMax != null)
                newHigh = maxOf(observedMax + marginSpan * 0.4f, high + marginSpan * 0.6f)
            if (lowTriggered && observedMin != null)
                newLow = minOf(observedMin - marginSpan * 0.4f, low - marginSpan * 0.6f)
        }
        newHigh = maxOf(newHigh, observedMax ?: newHigh)
        newLow = minOf(newLow, observedMin ?: newLow)
        // Never let a zero-anchored peak look flat: raise until observed/newHigh <= 0.92.
        observedMax?.let { peak ->
            if (metric.anchorZero && newHigh > 0f &&
                peak / newHigh > LIVE_MAX_OBSERVED_FRACTION)
                newHigh = peak / LIVE_MAX_OBSERVED_FRACTION
        }
        return ChartAxisScale.yAxis(newLow, newHigh, targetDivisions)
    }

    private fun validate(samples: List<ShotPoint>) {
        require(samples.all { it.elapsedMs >= 0 } &&
            samples.zipWithNext().all { (a, b) -> a.elapsedMs < b.elapsedMs }) {
            "Chart samples must have nonnegative, strictly increasing elapsed times"
        }
    }

    private fun resets(samples: List<ShotPoint>): List<Long> =
        samples.zipWithNext().mapNotNull { (a, b) ->
            b.elapsedMs.takeIf { b.waterTenthsMl < a.waterTenthsMl }
        }

    private fun nonBrewingBreaks(samples: List<ShotPoint>): List<Long> =
        samples.mapNotNull { pt -> pt.elapsedMs.takeIf { pt.brewing == false } }

    private fun value(point: ShotPoint, metric: ChartMetric): Float? = when (metric) {
        ChartMetric.PRESSURE -> point.chartPressureBar
        ChartMetric.WATER -> point.waterTenthsMl / 10f
        ChartMetric.WEIGHT -> point.weightHundredthsGram?.div(100f)
        ChartMetric.YIELD -> point.beverageHundredthsGram?.div(100f)
        ChartMetric.FLOW -> null // Derived from the complete sample timeline in segments().
        ChartMetric.WATER_FLOW -> point.chartWaterFlowMlPerSecond
        ChartMetric.TEMPERATURE -> point.displayTemperatureC
        ChartMetric.LEVER_OPENING -> point.chartLeverOpeningPercent
    }

    /** A zero here is a confirmed closed-valve phase baseline, not a measured pressure. */
    fun pauseBaselines(samples: List<ShotPoint>): Set<Long> {
        val result = linkedSetOf<Long>()
        var activeCup = false
        var previous: ShotPoint? = null
        for (point in samples) {
            val adjacent = previous?.let { point.elapsedMs - it.elapsedMs in 1..1500 } == true
            if (!adjacent) activeCup = false
            val bits = point.statusBits
            if (activeCup && adjacent && bits != null && bits and 64 == 0 && bits and 32 == 0 && point.brewing == false)
                result += point.elapsedMs
            if (point.brewing == true) activeCup = true
            else if (point.elapsedMs !in result) activeCup = false
            previous = point
        }
        return result
    }

    private fun segments(
        samples: List<ShotPoint>,
        metric: ChartMetric,
        livePauseBaseline: Boolean = false,
        liveFlow: Boolean = false,
    ): List<List<ChartValue>> {
        val result = mutableListOf<MutableList<ChartValue>>()
        val flow = if (metric == ChartMetric.FLOW) CurveDisplaySmoother.liveCupFlow(samples) else emptyList()
        val waterFlow = if (metric == ChartMetric.WATER_FLOW && liveFlow) CurveDisplaySmoother.liveWaterFlow(samples) else emptyList()
        var previous: ShotPoint? = null
        var active: MutableList<ChartValue>? = null
        val pauses = if (livePauseBaseline && metric == ChartMetric.PRESSURE) pauseBaselines(samples) else emptySet()
        for ((index, point) in samples.withIndex()) {
            val actual = when {
                metric == ChartMetric.FLOW -> flow[index]
                metric == ChartMetric.WATER_FLOW && liveFlow -> waterFlow[index]
                point.elapsedMs in pauses -> 0f
                else -> value(point, metric)
            }
            if (actual == null) {
                active = null
                previous = point
                continue
            }
            val prior = previous
            if (prior == null || point.elapsedMs - prior.elapsedMs > 1500 ||
                (metric == ChartMetric.WATER && point.waterTenthsMl < prior.waterTenthsMl) ||
                (metric == ChartMetric.YIELD && point.beverageSegmentId != prior.beverageSegmentId)) {
                active = null
            }
            if (active == null) {
                active = mutableListOf()
                result.add(active)
            }
            active.add(ChartValue(point.elapsedMs, actual, metric == ChartMetric.YIELD && point.beverageSource == BeverageWeightSource.ESTIMATED))
            previous = point
        }
        return result.map { it.toList() }
    }
}
