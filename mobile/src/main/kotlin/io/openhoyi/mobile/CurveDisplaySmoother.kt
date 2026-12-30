package io.openhoyi.mobile

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sign

/**
 * Pure display-layer curve smoothing for live extraction charts and static historical reviews.
 *
 * Strictly display-only: never mutates [ShotPoint] storage, [ShotSeries] collection, TSV/CSV
 * persistence, AI/MCP exports, or [io.openhoyi.session.ExtractionController] stop logic.
 *
 * Architecture:
 * 1. [liveCupFlow]: pre-filter causal weight-spike interception -> short-window (~0.75 s)
 *    recency-weighted linear regression -> adaptive 1€ Filter (Casiez et al. 2012) with segment
 *    reset. Irons 0.1–0.3 g/s steady-state micro-jitter into a ribbon while opening cutoff wide on
 *    first drops, channeling, and rapid ramps, with strict 100% prefix invariance.
 * 2. [liveWaterFlow]: pre-filter single-frame impulse/Hall-dropout interception -> adaptive
 *    1€ Filter -> confirmed pump-stop fast zero snap and segment-boundary reset, with strict 100%
 *    prefix invariance.
 * 3. [livePressureSegment] & [prepareLiveRenderSegment]: ultra-light render-only 1€ Filter for
 *    live pressure (keeping numeric pressure readouts 100% raw measured) plus causal live knot
 *    thinning to prevent 0.2 s dense Fritsch–Carlson micro-lumps.
 * 4. [smoothStaticSegment] / [smoothStaticReceiptSegment]: zero-phase (0 ms shift) symmetric
 *    time-domain smoothing with conditional spike rejection and extrema-preserving light decimation,
 *    feeding directly into [LiveChartGeometry.cubics] across history, comparison, receipt, and share cards.
 */
internal object CurveDisplaySmoother {
    // --- Real-time cup flow (FLOW): short-window RWLS + 1€ Filter ---
    internal const val LIVE_FLOW_WINDOW_MS = 750L
    internal const val LIVE_FLOW_WINDOW_SLACK_MS = 50L
    internal const val LIVE_FLOW_MIN_SPAN_MS = 250L
    internal const val LIVE_FLOW_MAX_GAP_MS = 1_500L
    internal const val LIVE_FLOW_RECENCY_DECAY = 0.65
    internal const val LIVE_FLOW_WEIGHT_SPIKE_BASE_G = 0.22
    internal const val LIVE_FLOW_WEIGHT_SPIKE_SLOPE_G_PER_S = 0.75
    internal const val LIVE_FLOW_WEIGHT_SPIKE_MIN_TOL_G = 0.35
    internal const val LIVE_FLOW_SPIKE_CLAMP_RATIO = 0.20
    internal const val LIVE_FLOW_ONE_EURO_MIN_CUTOFF_HZ = 0.20
    internal const val LIVE_FLOW_ONE_EURO_BETA = 0.90
    internal const val LIVE_FLOW_ONE_EURO_D_CUTOFF_HZ = 0.50

    private const val RESET_DROP_HUNDREDTHS = 100
    private const val TARE_PREVIOUS_MIN_HUNDREDTHS = 80
    private const val TARE_ZERO_MAX_HUNDREDTHS = 50

    // --- Real-time machine water flow (WATER_FLOW): spike guard + 1€ Filter ---
    internal const val LIVE_WATER_MAX_GAP_MS = 1_500L
    internal const val LIVE_WATER_MAX_DAMP_DT_MS = 400L
    internal const val LIVE_WATER_UP_PASS_RATE = 4.2f
    internal const val LIVE_WATER_DOWN_PASS_RATE = 3.8f
    internal const val LIVE_WATER_UP_PASS_MIN = 0.75f
    internal const val LIVE_WATER_UP_PASS_MAX = 1.35f
    internal const val LIVE_WATER_DOWN_PASS_MIN = 0.65f
    internal const val LIVE_WATER_DOWN_PASS_MAX = 1.25f
    internal const val LIVE_WATER_UP_DAMP_FIRST = 0.18f
    internal const val LIVE_WATER_DOWN_DAMP_FIRST = 0.25f
    internal const val LIVE_WATER_CONFIRM_ALPHA = 0.72f
    internal const val LIVE_WATER_ONE_EURO_MIN_CUTOFF_HZ = 0.35
    internal const val LIVE_WATER_ONE_EURO_BETA = 0.90
    internal const val LIVE_WATER_ONE_EURO_D_CUTOFF_HZ = 0.70
    internal const val LIVE_WATER_ZERO_SNAP_THRESHOLD = 0.05f

    // --- Real-time pressure (PRESSURE): ultra-light render-only 1€ Filter ---
    internal const val LIVE_PRESSURE_MAX_DAMP_DT_MS = 400L
    internal const val LIVE_PRESSURE_ONE_EURO_MIN_CUTOFF_HZ = 0.80
    internal const val LIVE_PRESSURE_ONE_EURO_BETA = 1.00
    internal const val LIVE_PRESSURE_ONE_EURO_D_CUTOFF_HZ = 1.00

    // --- Causal live render knot thinning (eliminates 0.2 s micro-lumps) ---
    internal const val LIVE_THIN_FLOW_MIN_INTERVAL_MS = 380L
    internal const val LIVE_THIN_PRESSURE_MIN_INTERVAL_MS = 320L
    internal const val LIVE_THIN_FLOW_SIGNIFICANT_DELTA = 0.20f
    internal const val LIVE_THIN_WATER_FLOW_SIGNIFICANT_DELTA = 0.25f
    internal const val LIVE_THIN_PRESSURE_SIGNIFICANT_DELTA = 0.35f
    internal const val LIVE_THIN_FLOW_BEND_EPSILON = 0.05f
    internal const val LIVE_THIN_PRESSURE_BEND_EPSILON = 0.10f

    // --- Display-only short transient gap bridging ---
    internal const val DISPLAY_GAP_BRIDGE_MAX_MS = 1_500L

    // --- Static zero-phase smoothing & extrema-preserving decimation ---
    internal const val STATIC_SIGMA_FLOW_MS = 260.0
    internal const val STATIC_SIGMA_PRESSURE_MS = 180.0
    internal const val STATIC_SIGMA_TEMP_MS = 300.0
    internal const val STATIC_SIGMA_CUMULATIVE_MS = 160.0
    internal const val STATIC_MAX_DECIMATION_GAP_MS = 2_000L
    internal const val STATIC_DECIMATION_MIN_POINTS = 24
    internal const val STATIC_DECIMATION_MAX_MEDIAN_DT_MS = 500L

    /**
     * Canonical 1€ adaptive low-pass filter (Casiez, Roussel, Vogel — CHI 2012).
     * Cutoff adapts dynamically with signal speed: `fc = minCutoffHz + beta * |dx/dt|`.
     * Strictly causal and stateless across [reset] boundaries.
     */
    internal class OneEuroFilter(
        private val minCutoffHz: Double,
        private val beta: Double,
        private val dCutoffHz: Double,
    ) {
        private var prevX: Double? = null
        private var prevDxHat: Double = 0.0
        private var prevTimeMs: Long = 0L

        fun reset() {
            prevX = null
            prevDxHat = 0.0
            prevTimeMs = 0L
        }

        fun snapTo(timeMs: Long, value: Double): Double {
            prevX = value
            prevDxHat = 0.0
            prevTimeMs = timeMs
            return value
        }

        fun filter(timeMs: Long, raw: Double): Double {
            val lastX = prevX
            if (lastX == null || timeMs <= prevTimeMs) {
                return snapTo(timeMs, raw)
            }
            val dtSec = (timeMs - prevTimeMs) / 1000.0
            val aD = smoothingAlpha(dCutoffHz, dtSec)
            val dx = (raw - lastX) / dtSec
            val dxHat = aD * dx + (1.0 - aD) * prevDxHat
            val cutoff = minCutoffHz + beta * abs(dxHat)
            val a = smoothingAlpha(cutoff, dtSec)
            val xHat = a * raw + (1.0 - a) * lastX
            prevX = xHat
            prevDxHat = dxHat
            prevTimeMs = timeMs
            return xHat
        }

        private fun smoothingAlpha(cutoffHz: Double, dtSec: Double): Double {
            if (cutoffHz <= 0.0 || dtSec <= 0.0) return 1.0
            val tau = 1.0 / (2.0 * PI * cutoffHz)
            return 1.0 / (1.0 + tau / dtSec)
        }
    }

    private data class WeightSample(
        val elapsedMs: Long,
        val rawWeightG: Double,
        var cleanWeightG: Double,
        var isOutlier: Boolean,
        val rawWeightHundredths: Int,
    )

    private fun isWeightReset(previousWeight: Int, currentWeight: Int): Boolean =
        previousWeight - currentWeight >= RESET_DROP_HUNDREDTHS ||
            (previousWeight > TARE_PREVIOUS_MIN_HUNDREDTHS && currentWeight <= TARE_ZERO_MAX_HUNDREDTHS)

    /**
     * Strictly causal real-time cup flow (g/s).
     *
     * Pipeline:
     * 1) Pre-filter causal weight-spike interception (prevents cup bumps / droplet impacts from
     *    polluting the regression window or 1€ Filter and eliminates 1 s echo dips).
     * 2) Short-window (~0.75 s) recency-weighted linear regression for low-latency velocity.
     * 3) Adaptive 1€ Filter that irons steady-state 0.1–0.3 g/s micro-jitter into a smooth ribbon
     *    while opening cutoff wide on first drops, channeling surges, and sharp stops.
     *
     * Guarantees 100% prefix invariance: for any k <= points.size,
     * `liveCupFlow(points.take(k)) == liveCupFlow(points).take(k)`.
     */
    fun liveCupFlow(points: List<ShotPoint>): List<Float?> {
        if (points.isEmpty()) return emptyList()
        val window = ArrayDeque<WeightSample>()
        val oneEuro = OneEuroFilter(
            minCutoffHz = LIVE_FLOW_ONE_EURO_MIN_CUTOFF_HZ,
            beta = LIVE_FLOW_ONE_EURO_BETA,
            dCutoffHz = LIVE_FLOW_ONE_EURO_D_CUTOFF_HZ,
        )
        var previousPoint: ShotPoint? = null
        var prevSlope = 0.0
        var prevFittedWeightG = 0.0
        var prevFittedMs = 0L
        var hasSlope = false
        var pendingOutlierSign = 0

        fun resetState() {
            window.clear()
            oneEuro.reset()
            prevSlope = 0.0
            prevFittedWeightG = 0.0
            prevFittedMs = 0L
            hasSlope = false
            pendingOutlierSign = 0
        }

        return points.map { point ->
            val weightHundredths = point.weightHundredthsGram
            val lastPoint = previousPoint
            previousPoint = point

            if (point.brewing == false || weightHundredths == null ||
                weightHundredths < CupFlowProjection.MIN_VALID_WEIGHT_HUNDREDTHS
            ) {
                resetState()
                return@map null
            }

            val lastWeight = lastPoint?.weightHundredthsGram
            if (lastPoint == null || lastWeight == null ||
                lastWeight < CupFlowProjection.MIN_VALID_WEIGHT_HUNDREDTHS ||
                point.elapsedMs <= lastPoint.elapsedMs ||
                point.elapsedMs - lastPoint.elapsedMs > LIVE_FLOW_MAX_GAP_MS ||
                isWeightReset(lastWeight, weightHundredths)
            ) {
                resetState()
            }

            while (window.isNotEmpty() && point.elapsedMs - window.first().elapsedMs > LIVE_FLOW_MAX_GAP_MS) {
                window.removeFirst()
            }

            val nearestBase = window.filter { point.elapsedMs - it.elapsedMs >= LIVE_FLOW_MIN_SPAN_MS }
                .minByOrNull { abs(point.elapsedMs - it.elapsedMs - LIVE_FLOW_WINDOW_MS) }
            if (nearestBase != null && isWeightReset(nearestBase.rawWeightHundredths, weightHundredths)) {
                resetState()
                val rawG = weightHundredths / 100.0
                window.addLast(WeightSample(point.elapsedMs, rawG, rawG, false, weightHundredths))
                return@map null
            }

            val rawG = weightHundredths / 100.0
            val lastEntry = window.lastOrNull()
            val currentEntry: WeightSample

            if (lastEntry != null && hasSlope) {
                val dtSec = (point.elapsedMs - prevFittedMs) / 1000.0
                val predictedG = prevFittedWeightG + prevSlope * dtSec
                val residual = rawG - predictedG
                val tolerance = max(
                    LIVE_FLOW_WEIGHT_SPIKE_MIN_TOL_G,
                    LIVE_FLOW_WEIGHT_SPIKE_BASE_G + LIVE_FLOW_WEIGHT_SPIKE_SLOPE_G_PER_S * dtSec,
                )
                if (pendingOutlierSign != 0) {
                    val confirmed = sign(residual).toInt() == pendingOutlierSign &&
                        abs(rawG - lastEntry.rawWeightG) <= tolerance * 1.25
                    if (confirmed) {
                        lastEntry.cleanWeightG = lastEntry.rawWeightG
                        lastEntry.isOutlier = false
                    }
                    pendingOutlierSign = 0
                    currentEntry = WeightSample(point.elapsedMs, rawG, rawG, false, weightHundredths)
                } else if (abs(residual) > tolerance) {
                    val clampedG = predictedG + sign(residual) * (tolerance * LIVE_FLOW_SPIKE_CLAMP_RATIO)
                    pendingOutlierSign = sign(residual).toInt()
                    currentEntry = WeightSample(point.elapsedMs, rawG, clampedG, true, weightHundredths)
                } else {
                    currentEntry = WeightSample(point.elapsedMs, rawG, rawG, false, weightHundredths)
                }
            } else {
                pendingOutlierSign = 0
                currentEntry = WeightSample(point.elapsedMs, rawG, rawG, false, weightHundredths)
            }

            window.addLast(currentEntry)

            val targetCutoff = point.elapsedMs - (LIVE_FLOW_WINDOW_MS + LIVE_FLOW_WINDOW_SLACK_MS)
            var active = window.filterIndexed { idx, sample ->
                (idx == window.lastIndex || !sample.isOutlier) && sample.elapsedMs >= targetCutoff
            }
            if (active.size < 2 || point.elapsedMs - active.first().elapsedMs < LIVE_FLOW_MIN_SPAN_MS) {
                active = window.filterIndexed { idx, sample ->
                    idx == window.lastIndex || !sample.isOutlier
                }
            }
            if (active.size < 2) return@map null
            val spanMs = point.elapsedMs - active.first().elapsedMs
            if (spanMs < LIVE_FLOW_MIN_SPAN_MS || spanMs > LIVE_FLOW_MAX_GAP_MS) return@map null

            val (slope, fittedNowG) = recencyWeightedFit(active, point.elapsedMs, spanMs)
            val rawFlow = slope.coerceAtLeast(0.0)
            prevSlope = rawFlow
            prevFittedWeightG = fittedNowG
            prevFittedMs = point.elapsedMs
            hasSlope = true

            val filtered = oneEuro.filter(point.elapsedMs, rawFlow).coerceAtLeast(0.0)
            filtered.toFloat()
        }
    }

    private fun recencyWeightedFit(samples: List<WeightSample>, nowMs: Long, spanMs: Long): Pair<Double, Double> {
        if (samples.size == 2) {
            val a = samples[0]
            val b = samples[1]
            val dtSec = (b.elapsedMs - a.elapsedMs) / 1000.0
            val slope = if (dtSec > 0.0) (b.cleanWeightG - a.cleanWeightG) / dtSec else 0.0
            return slope to b.cleanWeightG
        }
        val spanSec = max(spanMs / 1000.0, 0.25)
        var sumW = 0.0
        var sumWX = 0.0
        var sumWY = 0.0
        for (sample in samples) {
            val x = (sample.elapsedMs - nowMs) / 1000.0
            val ageFrac = ((nowMs - sample.elapsedMs) / 1000.0 / spanSec).coerceIn(0.0, 1.0)
            val w = exp(-LIVE_FLOW_RECENCY_DECAY * ageFrac)
            sumW += w
            sumWX += w * x
            sumWY += w * sample.cleanWeightG
        }
        if (sumW <= 1e-12) return 0.0 to samples.last().cleanWeightG
        val meanX = sumWX / sumW
        val meanY = sumWY / sumW
        var num = 0.0
        var den = 0.0
        for (sample in samples) {
            val x = (sample.elapsedMs - nowMs) / 1000.0
            val ageFrac = ((nowMs - sample.elapsedMs) / 1000.0 / spanSec).coerceIn(0.0, 1.0)
            val w = exp(-LIVE_FLOW_RECENCY_DECAY * ageFrac)
            val dx = x - meanX
            num += w * dx * (sample.cleanWeightG - meanY)
            den += w * dx * dx
        }
        val slope = if (den > 1e-9) num / den else 0.0
        val fittedNowG = meanY - slope * meanX
        return slope to fittedNowG
    }

    /**
     * Strictly causal real-time machine water flow (mL/s).
     *
     * Pipeline at 5 Hz cadence (`dt <= 400 ms`):
     * 1) Pre-filter asymmetric single-point pulse / Hall-dropout guard (blocks isolated glitches
     *    before they enter the 1€ Filter; sustained step changes confirm on the next frame).
     * 2) Adaptive 1€ Filter smoothing steady-state 0.1–0.3 mL/s pump pulsation while tracking
     *    real flow steps responsively and snapping cleanly to 0.0 mL/s on confirmed pump stop.
     *
     * Resets cleanly at every segment boundary (pause, gap > 1500 ms, water counter reset, or
     * sparse `dt > 400 ms` intervals). Guarantees 100% prefix invariance.
     */
    fun liveWaterFlow(points: List<ShotPoint>): List<Float?> {
        if (points.isEmpty()) return emptyList()
        val oneEuro = OneEuroFilter(
            minCutoffHz = LIVE_WATER_ONE_EURO_MIN_CUTOFF_HZ,
            beta = LIVE_WATER_ONE_EURO_BETA,
            dCutoffHz = LIVE_WATER_ONE_EURO_D_CUTOFF_HZ,
        )
        var previousPoint: ShotPoint? = null
        var prevDisplayed: Float? = null
        var prevDisplayedMs = 0L
        var consecutiveDampedDir = 0
        var consecutiveZeroCount = 0

        fun resetState() {
            oneEuro.reset()
            prevDisplayed = null
            consecutiveDampedDir = 0
            consecutiveZeroCount = 0
        }

        return points.map { point ->
            val raw = point.chartWaterFlowMlPerSecond
            val last = previousPoint
            previousPoint = point

            if (raw == null) {
                resetState()
                return@map null
            }

            val segmentBreak = last == null ||
                prevDisplayed == null ||
                point.elapsedMs <= last.elapsedMs ||
                point.elapsedMs - last.elapsedMs > LIVE_WATER_MAX_GAP_MS ||
                point.waterTenthsMl < last.waterTenthsMl
            if (segmentBreak) {
                oneEuro.snapTo(point.elapsedMs, raw.toDouble())
                prevDisplayed = raw
                prevDisplayedMs = point.elapsedMs
                consecutiveDampedDir = 0
                consecutiveZeroCount = if (raw == 0f) 1 else 0
                return@map raw
            }

            val dtMs = point.elapsedMs - prevDisplayedMs
            if (dtMs <= 0L || dtMs > LIVE_WATER_MAX_DAMP_DT_MS) {
                // Sparse samples (> 400 ms cadence) pass raw and re-anchor the filter.
                oneEuro.snapTo(point.elapsedMs, raw.toDouble())
                prevDisplayed = raw
                prevDisplayedMs = point.elapsedMs
                consecutiveDampedDir = 0
                consecutiveZeroCount = if (raw == 0f) 1 else 0
                return@map raw
            }

            val dtSec = dtMs / 1000f
            val prev = requireNotNull(prevDisplayed)
            val delta = raw - prev
            val upPass = (LIVE_WATER_UP_PASS_RATE * dtSec).coerceIn(LIVE_WATER_UP_PASS_MIN, LIVE_WATER_UP_PASS_MAX)
            val downPass = (LIVE_WATER_DOWN_PASS_RATE * dtSec).coerceIn(LIVE_WATER_DOWN_PASS_MIN, LIVE_WATER_DOWN_PASS_MAX)

            consecutiveZeroCount = if (raw == 0f) consecutiveZeroCount + 1 else 0

            val despiked = when {
                delta >= 0f && delta <= upPass -> {
                    consecutiveDampedDir = 0
                    raw
                }
                delta < 0f && -delta <= downPass -> {
                    consecutiveDampedDir = 0
                    raw
                }
                delta > upPass -> {
                    val next = when {
                        consecutiveDampedDir >= 2 -> raw
                        consecutiveDampedDir == 1 -> prev + delta * LIVE_WATER_CONFIRM_ALPHA
                        else -> prev + delta * LIVE_WATER_UP_DAMP_FIRST
                    }
                    consecutiveDampedDir = if (consecutiveDampedDir > 0) consecutiveDampedDir + 1 else 1
                    next
                }
                else -> {
                    val next = when {
                        consecutiveDampedDir <= -2 -> raw
                        consecutiveDampedDir == -1 -> if (raw == 0f) 0f else prev + delta * LIVE_WATER_CONFIRM_ALPHA
                        else -> prev + delta * LIVE_WATER_DOWN_DAMP_FIRST
                    }
                    consecutiveDampedDir = if (consecutiveDampedDir < 0) consecutiveDampedDir - 1 else -1
                    next
                }
            }.coerceAtLeast(0f)

            val displayed = if (raw == 0f && consecutiveZeroCount >= 2) {
                // Confirmed pump stop / multi-pour zero-flow rest: snap cleanly to 0 with zero tail.
                oneEuro.snapTo(point.elapsedMs, 0.0).toFloat()
            } else {
                val filtered = oneEuro.filter(point.elapsedMs, despiked.toDouble()).toFloat().coerceAtLeast(0f)
                if (raw == 0f && filtered < LIVE_WATER_ZERO_SNAP_THRESHOLD) {
                    oneEuro.snapTo(point.elapsedMs, 0.0).toFloat()
                } else {
                    filtered
                }
            }

            prevDisplayed = displayed
            prevDisplayedMs = point.elapsedMs
            displayed
        }
    }

    /**
     * Ultra-light render-only causal 1€ Filter for live [ChartMetric.PRESSURE] curves.
     *
     * Softens 5 Hz vibration-pump micro-fuzz while preserving sharp ramp-up and depressurization
     * corners. Never modifies numeric pressure readouts or [FourMetricChartProjection] ranges.
     * Resets across [pauseBaselineMs] phase edges and sparse (`dt > 400 ms`) intervals.
     * Guarantees 100% prefix invariance.
     */
    fun livePressureSegment(
        segment: List<ChartValue>,
        pauseBaselineMs: Set<Long> = emptySet(),
    ): List<ChartValue> {
        if (segment.size <= 1) return segment
        val oneEuro = OneEuroFilter(
            minCutoffHz = LIVE_PRESSURE_ONE_EURO_MIN_CUTOFF_HZ,
            beta = LIVE_PRESSURE_ONE_EURO_BETA,
            dCutoffHz = LIVE_PRESSURE_ONE_EURO_D_CUTOFF_HZ,
        )
        val out = ArrayList<ChartValue>(segment.size)
        var prevMs = segment[0].elapsedMs
        var prevPaused = prevMs in pauseBaselineMs
        oneEuro.snapTo(prevMs, segment[0].value.toDouble())
        out.add(segment[0])

        for (i in 1 until segment.size) {
            val pt = segment[i]
            val paused = pt.elapsedMs in pauseBaselineMs
            val dtMs = pt.elapsedMs - prevMs
            val value = if (paused || prevPaused || dtMs <= 0L || dtMs > LIVE_PRESSURE_MAX_DAMP_DT_MS) {
                oneEuro.snapTo(pt.elapsedMs, pt.value.toDouble()).toFloat()
            } else {
                oneEuro.filter(pt.elapsedMs, pt.value.toDouble()).toFloat()
            }
            out.add(pt.copy(value = value))
            prevMs = pt.elapsedMs
            prevPaused = paused
        }
        return out
    }

    /**
     * Prepares a live growing curve segment for [LiveChartGeometry.cubics] rendering:
     * 1) For [ChartMetric.PRESSURE], applies ultra-light causal 1€ filtering.
     * 2) For dense 5 Hz (~200 ms) [ChartMetric.FLOW], [ChartMetric.WATER_FLOW], and
     *    [ChartMetric.PRESSURE] segments, applies causal knot thinning to avoid over-dense
     *    0.2 s Fritsch–Carlson micro-lumps while always keeping the live tip, sharp corners,
     *    significant jumps, and phase edges.
     */
    fun prepareLiveRenderSegment(
        segment: List<ChartValue>,
        metric: ChartMetric,
        pauseBaselineMs: Set<Long> = emptySet(),
    ): List<ChartValue> {
        if (segment.size <= 1) return segment
        val prepared = if (metric == ChartMetric.PRESSURE) {
            livePressureSegment(segment, pauseBaselineMs)
        } else {
            segment
        }
        return when (metric) {
            ChartMetric.FLOW -> thinLiveRenderSegment(
                prepared,
                minIntervalMs = LIVE_THIN_FLOW_MIN_INTERVAL_MS,
                significantDelta = LIVE_THIN_FLOW_SIGNIFICANT_DELTA,
                bendEpsilon = LIVE_THIN_FLOW_BEND_EPSILON,
                anchorTimesMs = emptySet(),
            )
            ChartMetric.WATER_FLOW -> thinLiveRenderSegment(
                prepared,
                minIntervalMs = LIVE_THIN_FLOW_MIN_INTERVAL_MS,
                significantDelta = LIVE_THIN_WATER_FLOW_SIGNIFICANT_DELTA,
                bendEpsilon = LIVE_THIN_FLOW_BEND_EPSILON,
                anchorTimesMs = emptySet(),
            )
            ChartMetric.PRESSURE -> thinLiveRenderSegment(
                prepared,
                minIntervalMs = LIVE_THIN_PRESSURE_MIN_INTERVAL_MS,
                significantDelta = LIVE_THIN_PRESSURE_SIGNIFICANT_DELTA,
                bendEpsilon = LIVE_THIN_PRESSURE_BEND_EPSILON,
                anchorTimesMs = pauseBaselineMs,
            )
            else -> prepared
        }
    }

    /**
     * Causal knot thinning for live rendering:
     * Committed knots depend only on points up to the next committed knot (already-drawn spans
     * stay frozen), while the newest observed point is always appended as the live tip.
     * Sparse segments (`dt >= minIntervalMs`, such as 1 Hz fixtures) pass through untouched.
     */
    internal fun thinLiveRenderSegment(
        segment: List<ChartValue>,
        minIntervalMs: Long,
        significantDelta: Float,
        bendEpsilon: Float,
        anchorTimesMs: Set<Long>,
    ): List<ChartValue> {
        val n = segment.size
        if (n <= 3) return segment
        val out = ArrayList<ChartValue>(n)
        var lastCommittedIdx = 0
        out.add(segment[0])

        var i = 1
        while (i < n - 1) {
            val prev = segment[lastCommittedIdx]
            val curr = segment[i]
            val prevAnchored = prev.elapsedMs in anchorTimesMs
            val currAnchored = curr.elapsedMs in anchorTimesMs
            val nextAnchored = segment[i + 1].elapsedMs in anchorTimesMs
            val dt = curr.elapsedMs - prev.elapsedMs
            val dv = abs(curr.value - prev.value)

            val mustCommit = dt >= minIntervalMs ||
                dv >= significantDelta ||
                currAnchored ||
                prevAnchored != currAnchored ||
                currAnchored != nextAnchored

            if (mustCommit) {
                // Before committing curr, check if any skipped midpoint between lastCommittedIdx and i
                // represents a genuine sharp corner/extremum exceeding bendEpsilon.
                if (i - lastCommittedIdx > 1) {
                    val cornerIdx = maxDeviationIndex(segment, lastCommittedIdx, i, bendEpsilon)
                    if (cornerIdx >= 0) {
                        out.add(segment[cornerIdx])
                    }
                }
                out.add(curr)
                lastCommittedIdx = i
            }
            i++
        }

        // Always include the newest live tip so visual progress has 0 ms tip lag.
        if (n - 1 - lastCommittedIdx > 1) {
            val cornerIdx = maxDeviationIndex(segment, lastCommittedIdx, n - 1, bendEpsilon)
            if (cornerIdx >= 0) {
                out.add(segment[cornerIdx])
            }
        }
        out.add(segment[n - 1])
        return out
    }

    private fun maxDeviationIndex(segment: List<ChartValue>, start: Int, end: Int, epsilon: Float): Int {
        val a = segment[start]
        val b = segment[end]
        val dt = (b.elapsedMs - a.elapsedMs).toDouble()
        if (dt <= 0.0) return -1
        var bestIdx = -1
        var bestErr = epsilon
        for (k in start + 1 until end) {
            val p = segment[k]
            val frac = (p.elapsedMs - a.elapsedMs).toDouble() / dt
            val interp = a.value + (b.value - a.value) * frac.toFloat()
            val err = abs(p.value - interp)
            if (err > bestErr) {
                bestErr = err
                bestIdx = k
            }
        }
        return bestIdx
    }

    /**
     * Display-only bridging for brief transient dropouts (e.g. 1–few missing BLE scale frames)
     * inside a continuous brewing phase.
     *
     * Merges adjacent segments when:
     * 1) `next.first().elapsedMs - prev.last().elapsedMs <= maxGapMs` (default 1500 ms), AND
     * 2) No observed non-brewing / pause sample (`brewing == false`) falls in `[prevEnd, nextStart]`.
     *
     * Genuine large sampling gaps (> 1500 ms), prolonged scale disconnects, and bloom/pause
     * boundaries (`brewing == false`) remain strictly disconnected.
     */
    fun bridgeShortDisplayGaps(
        segments: List<List<ChartValue>>,
        nonBrewingBreakMs: List<Long> = emptyList(),
        maxGapMs: Long = DISPLAY_GAP_BRIDGE_MAX_MS,
    ): List<List<ChartValue>> {
        if (segments.size <= 1) return segments
        val sortedBreaks = if (nonBrewingBreakMs.size <= 1) nonBrewingBreakMs else nonBrewingBreakMs.sorted()
        val merged = mutableListOf<MutableList<ChartValue>>()
        for (segment in segments) {
            if (segment.isEmpty()) continue
            val current = merged.lastOrNull()
            if (current != null) {
                val prevEnd = current.last().elapsedMs
                val nextStart = segment.first().elapsedMs
                val gap = nextStart - prevEnd
                if (gap in 1..maxGapMs && !hasBreakInRange(sortedBreaks, prevEnd, nextStart)) {
                    current.addAll(segment)
                    continue
                }
            }
            merged.add(segment.toMutableList())
        }
        return merged.map { it.toList() }
    }

    /** Display-only short-gap bridging adapted for [ReceiptTracePoint] segments (receipt & share card). */
    fun bridgeShortReceiptGaps(
        segments: List<List<ReceiptTracePoint>>,
        nonBrewingBreakSec: List<Float> = emptyList(),
        maxGapSec: Float = DISPLAY_GAP_BRIDGE_MAX_MS / 1000f,
    ): List<List<ReceiptTracePoint>> {
        if (segments.size <= 1) return segments
        val breakMs = nonBrewingBreakSec.map { (it * 1000.0).roundToLong() }.sorted()
        val maxGapMs = (maxGapSec * 1000.0).roundToLong()
        val merged = mutableListOf<MutableList<ReceiptTracePoint>>()
        for (segment in segments) {
            if (segment.isEmpty()) continue
            val current = merged.lastOrNull()
            if (current != null) {
                val prevEndMs = (current.last().seconds * 1000.0).roundToLong()
                val nextStartMs = (segment.first().seconds * 1000.0).roundToLong()
                val gapMs = nextStartMs - prevEndMs
                if (gapMs in 1..maxGapMs && !hasBreakInRange(breakMs, prevEndMs, nextStartMs)) {
                    current.addAll(segment)
                    continue
                }
            }
            merged.add(segment.toMutableList())
        }
        return merged.map { it.toList() }
    }

    private fun hasBreakInRange(sortedBreaks: List<Long>, startMs: Long, endMs: Long): Boolean {
        if (sortedBreaks.isEmpty()) return false
        var lo = 0
        var hi = sortedBreaks.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sortedBreaks[mid] < startMs) lo = mid + 1 else hi = mid
        }
        return lo < sortedBreaks.size && sortedBreaks[lo] <= endMs
    }

    /**
     * Static review pipeline for one evidence-contiguous segment:
     * 1) Conditional 3-point Hampel spike rejection (0 phase shift)
     * 2) Symmetric time-domain Gaussian zero-phase smoothing (0 ms shift, reflected edges)
     * 3) Extrema-preserving light RDP decimation for high-density shots, feeding [LiveChartGeometry.cubics]
     */
    fun smoothStaticSegment(
        segment: List<ChartValue>,
        metric: ChartMetric,
        decimate: Boolean = true,
    ): List<ChartValue> {
        if (segment.size <= 2 || metric == ChartMetric.LEVER_OPENING) return segment
        val isCumulative = metric == ChartMetric.WATER || metric == ChartMetric.WEIGHT || metric == ChartMetric.YIELD
        if (isCumulative && segment.size < 5) return segment

        val despiked = conditionalHampel(segment, hampelThreshold(metric))
        val sigmaMs = staticSigmaMs(metric)
        val smoothed = zeroPhaseGaussian(
            despiked,
            sigmaMs,
            nonNegative = metric.anchorZero && segment.all { it.value >= 0f },
        )
        if (!decimate || !shouldDecimateStatic(smoothed)) return smoothed
        return decimatePreservingExtrema(smoothed, decimationEpsilon(smoothed, metric))
    }

    private fun shouldDecimateStatic(segment: List<ChartValue>): Boolean {
        if (segment.size < STATIC_DECIMATION_MIN_POINTS) return false
        val dts = LongArray(segment.size - 1) { i -> segment[i + 1].elapsedMs - segment[i].elapsedMs }
        dts.sort()
        val medianDt = dts[dts.size / 2]
        return medianDt <= STATIC_DECIMATION_MAX_MEDIAN_DT_MS
    }

    /** Static review pipeline adapted for [ReceiptTracePoint] segments (receipt & share card). */
    fun smoothStaticReceiptSegment(
        segment: List<ReceiptTracePoint>,
        metric: ChartMetric,
        decimate: Boolean = true,
    ): List<ReceiptTracePoint> {
        if (segment.size <= 2) return segment
        val chartValues = toMonotonicChartValues(segment)
        if (chartValues.size <= 2) return segment
        val smoothed = smoothStaticSegment(chartValues, metric, decimate = decimate)
        return smoothed.map { ReceiptTracePoint(it.elapsedMs / 1000f, it.value) }
    }

    /** Converts a [ReceiptTracePoint] segment into monotone Hermite [LiveChartGeometry.Cubic] pieces. */
    fun receiptCubics(segment: List<ReceiptTracePoint>): List<LiveChartGeometry.Cubic> {
        val chartValues = toMonotonicChartValues(segment)
        return LiveChartGeometry.cubics(chartValues)
    }

    private fun toMonotonicChartValues(segment: List<ReceiptTracePoint>): List<ChartValue> {
        val result = ArrayList<ChartValue>(segment.size)
        for (pt in segment) {
            val ms = (pt.seconds * 1000.0).roundToLong()
            val last = result.lastOrNull()
            if (last == null) {
                result.add(ChartValue(ms, pt.value))
            } else if (ms > last.elapsedMs) {
                result.add(ChartValue(ms, pt.value))
            } else if (ms == last.elapsedMs) {
                result[result.lastIndex] = ChartValue(ms, pt.value)
            }
        }
        return result
    }

    private fun hampelThreshold(metric: ChartMetric): Float = when (metric) {
        ChartMetric.FLOW, ChartMetric.WATER_FLOW -> 0.35f
        ChartMetric.PRESSURE -> 0.45f
        ChartMetric.TEMPERATURE -> 0.35f
        ChartMetric.WATER, ChartMetric.WEIGHT, ChartMetric.YIELD -> 0.60f
        ChartMetric.LEVER_OPENING -> Float.POSITIVE_INFINITY
    }

    private fun staticSigmaMs(metric: ChartMetric): Double = when (metric) {
        ChartMetric.FLOW, ChartMetric.WATER_FLOW -> STATIC_SIGMA_FLOW_MS
        ChartMetric.PRESSURE -> STATIC_SIGMA_PRESSURE_MS
        ChartMetric.TEMPERATURE -> STATIC_SIGMA_TEMP_MS
        ChartMetric.WATER, ChartMetric.WEIGHT, ChartMetric.YIELD -> STATIC_SIGMA_CUMULATIVE_MS
        ChartMetric.LEVER_OPENING -> 0.0
    }

    private fun decimationEpsilon(segment: List<ChartValue>, metric: ChartMetric): Float {
        val minV = segment.minOf { it.value }
        val maxV = segment.maxOf { it.value }
        val span = (maxV - minV).coerceAtLeast(1f)
        val floor = when (metric) {
            ChartMetric.FLOW, ChartMetric.WATER_FLOW -> 0.025f
            ChartMetric.PRESSURE -> 0.04f
            ChartMetric.TEMPERATURE -> 0.04f
            ChartMetric.WATER, ChartMetric.WEIGHT, ChartMetric.YIELD -> 0.06f
            ChartMetric.LEVER_OPENING -> 0.0f
        }
        return max(floor, span * 0.008f)
    }

    private fun conditionalHampel(segment: List<ChartValue>, threshold: Float): List<ChartValue> {
        if (segment.size < 3) return segment
        val out = segment.toMutableList()
        for (i in 1 until segment.lastIndex) {
            val a = segment[i - 1].value
            val b = segment[i].value
            val c = segment[i + 1].value
            val med = median3(a, b, c)
            if (abs(b - med) > threshold) {
                out[i] = segment[i].copy(value = med)
            }
        }
        return out
    }

    private fun median3(a: Float, b: Float, c: Float): Float =
        max(min(a, b), min(max(a, b), c))

    /**
     * Time-domain symmetric Gaussian filter with odd boundary reflection.
     * Kernel h(-dt) == h(+dt) guarantees exact 0.0 ms phase shift even on irregular BLE timestamps.
     * Endpoints stay anchored to preserve observed segment start/end values.
     */
    internal fun zeroPhaseGaussian(
        segment: List<ChartValue>,
        sigmaMs: Double,
        nonNegative: Boolean = false,
    ): List<ChartValue> {
        val n = segment.size
        if (n <= 2 || sigmaMs <= 0.0) return segment
        val radiusMs = sigmaMs * 3.0
        val invTwoSigmaSq = 1.0 / (2.0 * sigmaMs * sigmaMs)
        val t0 = segment.first().elapsedMs.toDouble()
        val tEnd = segment.last().elapsedMs.toDouble()
        val v0 = segment.first().value.toDouble()
        val vEnd = segment.last().value.toDouble()

        val result = ArrayList<ChartValue>(n)
        result.add(segment.first())

        for (i in 1 until n - 1) {
            val ti = segment[i].elapsedMs.toDouble()
            var sumW = 0.0
            var sumWV = 0.0
            for (j in 0 until n) {
                val tj = segment[j].elapsedMs.toDouble()
                val vj = segment[j].value.toDouble()
                val dt = tj - ti
                if (abs(dt) <= radiusMs) {
                    val w = exp(-dt * dt * invTwoSigmaSq)
                    sumW += w
                    sumWV += w * vj
                }
                if (ti - t0 < radiusMs && j > 0) {
                    val reflT = 2.0 * t0 - tj
                    val dtRefl = reflT - ti
                    if (abs(dtRefl) <= radiusMs) {
                        val reflV = 2.0 * v0 - vj
                        val w = exp(-dtRefl * dtRefl * invTwoSigmaSq)
                        sumW += w
                        sumWV += w * reflV
                    }
                }
                if (tEnd - ti < radiusMs && j < n - 1) {
                    val reflT = 2.0 * tEnd - tj
                    val dtRefl = reflT - ti
                    if (abs(dtRefl) <= radiusMs) {
                        val reflV = 2.0 * vEnd - vj
                        val w = exp(-dtRefl * dtRefl * invTwoSigmaSq)
                        sumW += w
                        sumWV += w * reflV
                    }
                }
            }
            var smoothedVal = if (sumW > 1e-12) (sumWV / sumW).toFloat() else segment[i].value
            if (nonNegative) smoothedVal = smoothedVal.coerceAtLeast(0f)
            result.add(segment[i].copy(value = smoothedVal))
        }

        result.add(segment.last())
        return result
    }

    /**
     * Extrema-preserving light RDP decimation:
     * Always keeps segment endpoints, global min/max, prominent local extrema, and enforces
     * a maximum inter-knot time gap so monotone cubic interpolation stays faithful.
     */
    internal fun decimatePreservingExtrema(
        segment: List<ChartValue>,
        epsilon: Float,
        maxGapMs: Long = STATIC_MAX_DECIMATION_GAP_MS,
    ): List<ChartValue> {
        val n = segment.size
        if (n <= 3 || epsilon <= 0f) return segment
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true

        var minIdx = 0
        var maxIdx = 0
        for (i in 1 until n) {
            if (segment[i].value < segment[minIdx].value) minIdx = i
            if (segment[i].value > segment[maxIdx].value) maxIdx = i
        }
        keep[minIdx] = true
        keep[maxIdx] = true

        val prominenceFloor = epsilon * 2f
        for (i in 1 until n - 1) {
            val prev = segment[i - 1].value
            val curr = segment[i].value
            val next = segment[i + 1].value
            val isPeak = curr >= prev && curr >= next && (curr > prev || curr > next)
            val isValley = curr <= prev && curr <= next && (curr < prev || curr < next)
            if (isPeak || isValley) {
                val lo = max(0, i - 5)
                val hi = min(n - 1, i + 5)
                var maxDiff = 0f
                for (k in lo..hi) {
                    maxDiff = max(maxDiff, abs(curr - segment[k].value))
                }
                if (maxDiff >= prominenceFloor) {
                    keep[i] = true
                }
            }
        }

        var anchorStart = 0
        while (anchorStart < n - 1) {
            var anchorEnd = anchorStart + 1
            while (anchorEnd < n - 1 && !keep[anchorEnd]) anchorEnd++
            rdpMark(segment, anchorStart, anchorEnd, epsilon, maxGapMs, keep)
            anchorStart = anchorEnd
        }

        val out = ArrayList<ChartValue>(n)
        for (i in 0 until n) {
            if (keep[i]) out.add(segment[i])
        }
        return out
    }

    private fun rdpMark(
        segment: List<ChartValue>,
        start: Int,
        end: Int,
        epsilon: Float,
        maxGapMs: Long,
        keep: BooleanArray,
    ) {
        if (end - start <= 1) return
        val a = segment[start]
        val b = segment[end]
        val dt = (b.elapsedMs - a.elapsedMs).toDouble()
        var bestIdx = -1
        var bestErr = -1f
        for (i in start + 1 until end) {
            val p = segment[i]
            val frac = if (dt > 0.0) (p.elapsedMs - a.elapsedMs).toDouble() / dt else 0.0
            val interp = a.value + (b.value - a.value) * frac.toFloat()
            val err = abs(p.value - interp)
            if (err > bestErr) {
                bestErr = err
                bestIdx = i
            }
        }
        if (bestIdx != -1 && (bestErr > epsilon || b.elapsedMs - a.elapsedMs > maxGapMs)) {
            keep[bestIdx] = true
            rdpMark(segment, start, bestIdx, epsilon, maxGapMs, keep)
            rdpMark(segment, bestIdx, end, epsilon, maxGapMs, keep)
        }
    }
}
