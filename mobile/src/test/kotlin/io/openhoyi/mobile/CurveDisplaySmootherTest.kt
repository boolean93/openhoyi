package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class CurveDisplaySmootherTest {
    private fun point(
        ms: Long,
        weightHundredths: Int? = null,
        waterFlowTenths: Int = 20,
        pressureTenths: Int = 90,
        waterTenths: Int = (ms / 50).toInt(),
        brewing: Boolean? = true,
    ) = ShotPoint(
        elapsedMs = ms,
        pressureTenthsBar = pressureTenths,
        machineFlowTenthsMlPerSecond = waterFlowTenths,
        waterTenthsMl = waterTenths,
        temperatureHundredthsC = 9300,
        weightHundredthsGram = weightHundredths,
        scaleFlowHundredths = null,
        brewing = brewing,
        statusBits = if (brewing == true) 0x40 else 0x60,
    )

    @Test
    fun oneEuroFilterIronsSteadyMicroJitterWhileTrackingSharpStepsRapidly() {
        val filter = CurveDisplaySmoother.OneEuroFilter(minCutoffHz = 0.20, beta = 0.90, dCutoffHz = 0.50)
        // 1) Steady-state 2.0 +/- 0.20 alternating micro-jitter at 5 Hz
        val steadyRaw = (0..30).map { i -> 2.0 + if (i % 2 == 0) 0.20 else -0.20 }
        val steadyOut = steadyRaw.mapIndexed { i, v -> filter.filter(i * 200L, v) }
        val rawStd = diffStd(steadyRaw.drop(5))
        val outStd = diffStd(steadyOut.drop(5))
        assertTrue(
            "1€ Filter must iron steady micro-jitter: rawStd=$rawStd outStd=$outStd",
            outStd < rawStd * 0.35,
        )

        // 2) Sharp step transition 2.0 -> 5.0 opens adaptive cutoff rapidly
        filter.reset()
        val stepRaw = List(10) { 2.0 } + List(10) { 5.0 }
        val stepOut = stepRaw.mapIndexed { i, v -> filter.filter(i * 200L, v) }
        // Within 3 frames (600 ms) of step, adaptive cutoff must converge > 85% of the jump (> 4.55)
        assertTrue("Adaptive cutoff must track sharp step rapidly: ${stepOut.drop(9)}", stepOut[12] > 4.55)
        assertTrue("Settled value should closely match 5.0: ${stepOut.last()}", abs(stepOut.last() - 5.0) < 0.05)
    }

    @Test
    fun liveCupFlowRecoversExactLinearRampSuppressesSpikesAndIsStrictlyPrefixInvariant() {
        val points = (0..40).map { i ->
            val ms = i * 200L
            var w = (2.0 * (ms / 1000.0) * 100.0).roundToInt()
            if (i == 18) w += 110 // +1.10 g cup bump
            if (i == 28) w -= 70  // -0.70 g sudden dip
            point(ms, weightHundredths = w)
        }

        val full = CurveDisplaySmoother.liveCupFlow(points)
        assertEquals(points.size, full.size)
        // Strict 100% prefix invariance: already-drawn curves are NEVER retroactively modified.
        for (k in 1..points.size) {
            assertEquals("Prefix invariance violated at k=$k", full.take(k), CurveDisplaySmoother.liveCupFlow(points.take(k)))
        }

        // Exact linear ramp frames before spike recover exact 2.0 g/s.
        for (i in 2..17) {
            assertEquals("Linear ramp frame $i", 2.0f, full[i]!!, 0.001f)
        }

        val legacy = CupFlowProjection.values(points)
        val legacySpikePeak = legacy.slice(17..24).filterNotNull().max()
        val smoothSpikePeak = full.slice(17..24).filterNotNull().max()
        assertTrue(
            "Pre-filter spike interception must suppress bump: legacy=$legacySpikePeak vs smooth=$smoothSpikePeak",
            smoothSpikePeak < legacySpikePeak - 0.7f,
        )
        // No 1s echo crater after spike exits window
        val legacyEchoMin = legacy.slice(20..25).filterNotNull().min()
        val smoothEchoMin = full.slice(20..25).filterNotNull().min()
        assertTrue(
            "Must eliminate 1s echo dip: legacy=$legacyEchoMin vs smooth=$smoothEchoMin",
            smoothEchoMin > 1.80f && smoothEchoMin > legacyEchoMin + 0.55f,
        )
    }

    @Test
    fun liveCupFlowIronsSteadyMicroJitterAndKeepsLowLagOnFirstDropRamp() {
        // 1) Pure steady-state 2.0 g/s with realistic 0.1 g quantization + beat jitter
        val steadyPoints = (0..60).map { i ->
            val ms = i * 200L
            val jitter = 0.09 * sin(i * 2.31) + 0.07 * sin(i * 1.47)
            val w = (((2.0 * (ms / 1000.0) + jitter) * 10.0).roundToInt() * 10)
            point(ms, weightHundredths = w)
        }
        val legacySteady = CupFlowProjection.values(steadyPoints).drop(6).filterNotNull().map { it.toDouble() }
        val smoothSteady = CurveDisplaySmoother.liveCupFlow(steadyPoints).drop(6).filterNotNull().map { it.toDouble() }
        val legacySteadyStd = diffStd(legacySteady)
        val smoothSteadyStd = diffStd(smoothSteady)
        assertTrue(
            "1€ Filter must substantially iron steady-state 0.1-0.3 g/s micro-jitter: legacy=$legacySteadyStd smooth=$smoothSteadyStd",
            smoothSteadyStd < legacySteadyStd * 0.45,
        )

        // 2) First-drop ramp (0 -> 2.4 g/s) keeps low lag relative to legacy 1.0s two-point diff
        fun trueFlow(tSec: Double): Double {
            if (tSec < 3.0) return 0.0
            val rise = 1.0 / (1.0 + exp(-1.2 * (tSec - 6.5)))
            val peak = 0.55 * exp(-0.5 * ((tSec - 14.0) / 3.0) * ((tSec - 14.0) / 3.0))
            return (1.9 * rise + peak * rise)
        }

        val rampPoints = mutableListOf<ShotPoint>()
        var wAcc = 0.0
        for (i in 0..100) {
            val ms = i * 200L
            if (i > 0) wAcc += 0.5 * (trueFlow((i - 1) * 0.2) + trueFlow(i * 0.2)) * 0.2
            rampPoints += point(ms, weightHundredths = (wAcc * 100.0).roundToInt())
        }
        val legRamp = CupFlowProjection.values(rampPoints)
        val newRamp = CurveDisplaySmoother.liveCupFlow(rampPoints)
        val legCrossMs = firstCrossingMs(rampPoints, legRamp, 1.0f)
        val newCrossMs = firstCrossingMs(rampPoints, newRamp, 1.0f)
        assertTrue(
            "Short RWLS + 1€ ramp crossing must stay within ~100 ms of legacy: legacy=${legCrossMs}ms new=${newCrossMs}ms",
            newCrossMs <= legCrossMs + 120.0,
        )
    }

    @Test
    fun liveCupFlowTracksChannelingStepAndResetsAcrossSegmentBoundaries() {
        val points = mutableListOf<ShotPoint>()
        var w = 0.0
        for (i in 0..45) {
            val ms = i * 200L
            val pause = i in 22..25
            val rate = when {
                pause -> 0.0
                i < 12 -> 0.6
                i < 22 -> 4.2 // sudden channeling surge
                else -> 1.8   // post-pause fresh segment
            }
            if (i > 0) w += rate * 0.2
            points += point(ms, weightHundredths = (w * 100.0).roundToInt(), brewing = !pause)
        }
        val flow = CurveDisplaySmoother.liveCupFlow(points)
        // Channeling surge starting at i=12 reaches > 3.7 g/s within 1.0 s (i=17)
        assertTrue("Channeling surge must track rapidly: ${flow[17]}", flow[17]!! > 3.7f)
        // Bloom pause produces nulls and resets filter state cleanly
        for (i in 22..25) assertNull(flow[i])
        // Post-pause steady segment cleanly tracks 1.8 g/s without carrying over 4.2 g/s history
        assertEquals(1.8f, flow[32]!!, 0.05f)
    }

    @Test
    fun liveWaterFlowIronsPumpRippleInterceptsSpikesSnapsStopToZeroAndResetsAtSegmentBoundaries() {
        // 5 Hz stream: steady ripple around 2.5 +/- 0.2, upward bubble spike, downward Hall dropout,
        // bloom pause (reset), fresh stage at 5.5, then sustained pump stop to 0.0.
        val points = buildList {
            for (i in 0..14) {
                val ripple = if (i % 2 == 0) 27 else 23 // 2.7 / 2.3 mL/s pump ripple
                add(point(i * 200L, waterFlowTenths = ripple))
            }
            add(point(3000L, waterFlowTenths = 60)) // +3.5 mL/s air-bubble spike
            add(point(3200L, waterFlowTenths = 25))
            add(point(3400L, waterFlowTenths = 4))  // -2.1 mL/s Hall dropout
            add(point(3600L, waterFlowTenths = 25))
            add(point(3800L, waterFlowTenths = 0, brewing = false)) // bloom pause -> null + reset
            add(point(4000L, waterFlowTenths = 55, brewing = true)) // fresh segment starts raw 5.5
            add(point(4200L, waterFlowTenths = 55, brewing = true))
            add(point(4400L, waterFlowTenths = 0, brewing = true))  // pump stop frame 1
            add(point(4600L, waterFlowTenths = 0, brewing = true))  // pump stop frame 2 -> confirmed zero snap!
            add(point(4800L, waterFlowTenths = 0, brewing = true))
        }

        val smoothed = CurveDisplaySmoother.liveWaterFlow(points)
        // Strict 100% prefix invariance
        for (k in 1..points.size) {
            assertEquals(smoothed.take(k), CurveDisplaySmoother.liveWaterFlow(points.take(k)))
        }
        // Steady-state 0.4 mL/s peak-to-peak pump ripple ironed smooth
        val rawRippleStd = diffStd(points.slice(2..14).map { it.machineFlowTenthsMlPerSecond / 10.0 })
        val smoothRippleStd = diffStd(smoothed.slice(2..14).map { it!!.toDouble() })
        assertTrue(
            "1€ Filter must iron steady water-flow pump ripple: raw=$rawRippleStd smooth=$smoothRippleStd",
            smoothRippleStd < rawRippleStd * 0.50,
        )
        // Upward bubble spike heavily suppressed (< 3.4 vs raw 6.0)
        assertTrue("Upward spike suppressed: ${smoothed[15]}", smoothed[15]!! < 3.4f)
        // Downward Hall dropout heavily suppressed (> 1.8 vs raw 0.4)
        assertTrue("Downward dropout suppressed: ${smoothed[17]}", smoothed[17]!! > 1.8f)
        // Pause resets state -> null, next segment starts raw 5.5 with 0 lag
        assertNull(smoothed[19])
        assertEquals(5.5f, smoothed[20]!!, 0.001f)
        // Confirmed sustained pump stop snaps cleanly to exact 0.0 with zero lingering tail
        assertEquals(0.0f, smoothed[23]!!, 0.001f)
        assertEquals(0.0f, smoothed[24]!!, 0.001f)
    }

    @Test
    fun livePressureUltraLightOneEuroSmoothsPlateauRipplePreservesCornersAndIsPrefixInvariant() {
        // 5 Hz pressure: ramp 0 -> 9 bar (0..2s), 9 bar +/- 0.15 bar vibration ripple (2..6s), drop to 0 at pause
        val segment = (0..35).map { i ->
            val ms = i * 200L
            val v = when {
                i <= 10 -> i * 0.9f
                i <= 30 -> 9.0f + if (i % 2 == 0) 0.15f else -0.15f
                else -> 0.0f
            }
            ChartValue(ms, v)
        }
        val pauseMs = (31..35).map { it * 200L }.toSet()
        val smoothed = CurveDisplaySmoother.livePressureSegment(segment, pauseMs)

        // Prefix invariance
        for (k in 1..segment.size) {
            assertEquals(smoothed.take(k), CurveDisplaySmoother.livePressureSegment(segment.take(k), pauseMs))
        }
        // Plateau vibration micro-fuzz reduced
        val rawPlateauStd = diffStd(segment.slice(12..30).map { it.value.toDouble() })
        val smoothPlateauStd = diffStd(smoothed.slice(12..30).map { it.value.toDouble() })
        assertTrue(
            "Ultra-light 1€ must soften vibration-pump ripple: raw=$rawPlateauStd smooth=$smoothPlateauStd",
            smoothPlateauStd < rawPlateauStd * 0.70,
        )
        // Ramp stays sharp (at i=10, 9.0 bar reached closely)
        assertTrue("Ramp corner stays crisp: ${smoothed[10].value}", smoothed[10].value > 8.4f)
        // Pause baseline edge snaps cleanly to exact 0.0
        assertEquals(0.0f, smoothed[31].value, 0.001f)

        // Sparse 1 Hz segments pass untouched (protects FixedChartAxesChecks)
        val oneHz = (0..10).map { i -> ChartValue(i * 1000L, 6.0f + i * 0.1f) }
        assertEquals(oneHz, CurveDisplaySmoother.prepareLiveRenderSegment(oneHz, ChartMetric.PRESSURE))
    }

    @Test
    fun prepareLiveRenderSegmentThinsDenseSteadyKnotsWhilePreservingTipAndCorners() {
        // 5 Hz steady plateau with sharp step in the middle
        val dense = (0..40).map { i ->
            val ms = i * 200L
            val v = if (i < 20) 2.0f else if (i == 20) 3.4f else 3.5f
            ChartValue(ms, v)
        }
        val thinned = CurveDisplaySmoother.prepareLiveRenderSegment(dense, ChartMetric.FLOW)
        assertTrue("Dense 0.2s steady points should be thinned: ${thinned.size} < ${dense.size}", thinned.size < dense.size)
        assertEquals(dense.first(), thinned.first())
        assertEquals(dense.last(), thinned.last())
        // Sharp step jump at i=20 (4000ms) is preserved
        assertTrue("Sharp step corner must be preserved", thinned.any { it.elapsedMs == 4000L })
        // Feeds cleanly into LiveChartGeometry.cubics
        val cubics = LiveChartGeometry.cubics(thinned)
        assertEquals(thinned.size - 1, cubics.size)
    }

    @Test
    fun staticZeroPhaseSmoothingHasZeroPeakShiftRejectsSpikesAndPreservesExtrema() {
        val raw = (0..100).map { i ->
            val ms = i * 200L
            val dt = (ms - 10_000.0) / 2_000.0
            var v = (2.5 * exp(-0.5 * dt * dt)).toFloat()
            if (ms == 6_000L) v += 2.0f
            ChartValue(ms, v)
        }

        val smoothedNoDec = CurveDisplaySmoother.smoothStaticSegment(raw, ChartMetric.FLOW, decimate = false)
        assertEquals(raw.size, smoothedNoDec.size)
        assertEquals("Zero-phase peak must stay at exact 10_000 ms", 10_000L, smoothedNoDec.maxBy { it.value }.elapsedMs)
        assertTrue("Static Hampel + zero-phase must remove spike", smoothedNoDec.first { it.elapsedMs == 6_000L }.value < 0.7f)

        val decimated = CurveDisplaySmoother.smoothStaticSegment(raw, ChartMetric.FLOW, decimate = true)
        assertTrue("High-density 5 Hz segment should decimate lightly", decimated.size < raw.size)
        assertEquals(raw.first().elapsedMs, decimated.first().elapsedMs)
        assertEquals(raw.last().elapsedMs, decimated.last().elapsedMs)
        assertEquals(10_000L, decimated.maxBy { it.value }.elapsedMs)
        assertTrue(decimated.zipWithNext().all { (a, b) -> b.elapsedMs - a.elapsedMs <= CurveDisplaySmoother.STATIC_MAX_DECIMATION_GAP_MS })

        // Sparse 1 Hz fixture segments keep exact vertex count (protects visual migration assertions)
        val sparseOneHz = (0..14).map { i -> ChartValue(i * 1000L, 9.0f) }
        assertEquals(sparseOneHz.size, CurveDisplaySmoother.smoothStaticSegment(sparseOneHz, ChartMetric.PRESSURE).size)

        val cubics = LiveChartGeometry.cubics(decimated)
        assertEquals(decimated.size - 1, cubics.size)
        assertNotNull(cubics.firstOrNull())
    }

    @Test
    fun receiptCubicsProducesMonotoneCurvesAndRedLinesKeepRawPressureAndCsvUntouched() {
        val receiptSeg = (0..40).map { i ->
            val sec = i * 0.2f
            val v = (2.0 + 0.8 * sin(sec.toDouble())).toFloat()
            ReceiptTracePoint(sec, v)
        }
        val smoothed = CurveDisplaySmoother.smoothStaticReceiptSegment(receiptSeg, ChartMetric.WATER_FLOW)
        val cubics = CurveDisplaySmoother.receiptCubics(smoothed)
        assertEquals(smoothed.size - 1, cubics.size)

        // Red line: raw pressure in FourMetricChartProjection stays 100% raw measured (never altered by render-only 1€)
        val rawPoints = listOf(
            point(0, weightHundredths = 0, waterFlowTenths = 20, pressureTenths = 88),
            point(200, weightHundredths = 40, waterFlowTenths = 62, pressureTenths = 91),
            point(400, weightHundredths = 80, waterFlowTenths = 20, pressureTenths = 89),
        )
        val proj = FourMetricChartProjection.build(rawPoints, emptyList(), liveFlow = true, includeLiveWeight = true)
        val projPressure = proj.series.single { it.metric == ChartMetric.PRESSURE }.current.single().map { it.value }
        assertEquals(listOf(8.8f, 9.1f, 8.9f), projPressure)

        // Red line: CSV export remains 100% raw unaltered observations
        val csvLines = ShotShareCardRenderer.formatShotCsv(rawPoints).trim().lines()
        assertEquals("0.20,9.10,6.20,0.40,,93.0", csvLines[2])
    }

    @Test
    fun bridgeShortDisplayGapsMergesBriefDropoutsUpTo1500MsWithinContinuousBrewing() {
        // Reproduces real-device 5 Hz continuous brewing shot with occasional missing scale frames
        // at ~13.4s, ~46.0s, and two nearby dropouts around ~58.8s/59.8s that used to create tiny dashes.
        val missingIndices = setOf(67, 230, 231, 294, 299)
        val points = (0..320).map { i ->
            val ms = i * 200L
            val weight = if (i in missingIndices) null else (2.0 * (ms / 1000.0) * 100.0).roundToInt()
            point(ms, weightHundredths = weight, brewing = true)
        }
        val projection = FourMetricChartProjection.build(points, emptyList(), liveFlow = true, includeLiveWeight = true)
        assertTrue("Continuous brewing shot has no non-brewing breaks", projection.nonBrewingBreakMs.isEmpty())
        val rawFlowSegments = projection.series.single { it.metric == ChartMetric.FLOW }.current
        assertTrue("Raw projection keeps dropout segment splits: ${rawFlowSegments.size}", rawFlowSegments.size >= 4)

        val bridged = CurveDisplaySmoother.bridgeShortDisplayGaps(rawFlowSegments, projection.nonBrewingBreakMs)
        assertEquals("All <= 1500ms transient dropouts inside continuous brewing must merge into 1 segment", 1, bridged.size)
        val merged = bridged.single()
        assertTrue(merged.zipWithNext().all { (a, b) -> b.elapsedMs > a.elapsedMs })
        val smoothed = CurveDisplaySmoother.smoothStaticSegment(merged, ChartMetric.FLOW)
        val cubics = LiveChartGeometry.cubics(smoothed)
        assertEquals(smoothed.size - 1, cubics.size)

        // Exact boundary check: 1500 ms bridges; 1501 ms stays strictly disconnected.
        val exact1500 = listOf(listOf(ChartValue(1000L, 2.0f)), listOf(ChartValue(2500L, 2.1f)))
        assertEquals(1, CurveDisplaySmoother.bridgeShortDisplayGaps(exact1500).size)
        val over1500 = listOf(listOf(ChartValue(1000L, 2.0f)), listOf(ChartValue(2501L, 2.1f)))
        assertEquals(2, CurveDisplaySmoother.bridgeShortDisplayGaps(over1500).size)
    }

    @Test
    fun bridgeShortDisplayGapsStrictlyBreaksOnLargeGapsProlongedScaleLossAndBrewingPause() {
        // 1) Bloom/pause (brewing == false) breaks even when adjacent valid flow points are <= 1500 ms apart.
        val withShortPause = listOf(
            point(0, weightHundredths = 0, brewing = true),
            point(200, weightHundredths = 40, brewing = true),
            point(400, weightHundredths = 80, brewing = true),
            point(600, weightHundredths = 120, brewing = true),   // valid flow at 600ms
            point(800, weightHundredths = 120, brewing = false),  // short bloom pause!
            point(1000, weightHundredths = 120, brewing = true),
            point(1200, weightHundredths = 160, brewing = true),
            point(1400, weightHundredths = 200, brewing = true),  // valid flow resumes at 1400ms (gap = 800ms <= 1500ms)
            point(1600, weightHundredths = 240, brewing = true),
        )
        val pauseProj = FourMetricChartProjection.build(withShortPause, emptyList(), liveFlow = true, includeLiveWeight = true)
        assertEquals(listOf(800L), pauseProj.nonBrewingBreakMs)
        val flowSegs = pauseProj.series.single { it.metric == ChartMetric.FLOW }.current
        assertEquals(2, flowSegs.size)
        val bridgedAcrossPause = CurveDisplaySmoother.bridgeShortDisplayGaps(flowSegs, pauseProj.nonBrewingBreakMs)
        assertEquals("Must NEVER bridge across a brewing=false pause boundary", 2, bridgedAcrossPause.size)

        // 2) Prolonged scale disconnect (> 1500 ms without scale weight) remains strictly disconnected.
        val prolongedDisconnect = (0..30).map { i ->
            val ms = i * 200L
            // Scale lost from 2.0s through 4.2s (> 2.2s gap)
            val weight = if (i in 10..21) null else (2.0 * (ms / 1000.0) * 100.0).roundToInt()
            point(ms, weightHundredths = weight, brewing = true)
        }
        val disconnectProj = FourMetricChartProjection.build(prolongedDisconnect, emptyList(), liveFlow = true, includeLiveWeight = true)
        val discFlowSegs = disconnectProj.series.single { it.metric == ChartMetric.FLOW }.current
        assertEquals(2, discFlowSegs.size)
        val bridgedDisconnect = CurveDisplaySmoother.bridgeShortDisplayGaps(discFlowSegs, disconnectProj.nonBrewingBreakMs)
        assertEquals("Prolonged > 1500ms scale loss must remain disconnected", 2, bridgedDisconnect.size)
    }

    @Test
    fun bridgeShortReceiptGapsBridgesBriefDropoutsAndPreservesPauseAndLargeGaps() {
        val segs = listOf(
            listOf(ReceiptTracePoint(1.0f, 1.8f), ReceiptTracePoint(1.2f, 2.0f)),
            listOf(ReceiptTracePoint(2.0f, 2.1f), ReceiptTracePoint(2.2f, 2.1f)), // +0.8s continuous -> bridge
            listOf(ReceiptTracePoint(3.0f, 2.0f), ReceiptTracePoint(3.2f, 1.9f)), // +0.8s with pause at 2.6s -> keep broken
            listOf(ReceiptTracePoint(5.2f, 1.8f), ReceiptTracePoint(5.4f, 1.7f)), // +2.0s large gap -> keep broken
        )
        val bridged = CurveDisplaySmoother.bridgeShortReceiptGaps(segs, nonBrewingBreakSec = listOf(2.6f))
        assertEquals(3, bridged.size)
        assertEquals(4, bridged[0].size)
        assertEquals(2, bridged[1].size)
        assertEquals(2, bridged[2].size)
    }

    @Test
    fun leverOpeningRemainsRawLinearWithoutSmoothingOrDecimation() {
        val leverSeg = (0..30).map { i ->
            ChartValue(i * 200L, if (i % 5 == 0) 100f else (i * 3f).coerceAtMost(95f))
        }
        assertEquals(leverSeg, CurveDisplaySmoother.smoothStaticSegment(leverSeg, ChartMetric.LEVER_OPENING))
        assertEquals(leverSeg, CurveDisplaySmoother.prepareLiveRenderSegment(leverSeg, ChartMetric.LEVER_OPENING))
    }

    private fun diffStd(values: List<Double>): Double {
        val diffs = values.zipWithNext { a, b -> b - a }
        val mean = diffs.average()
        return sqrt(diffs.map { (it - mean) * (it - mean) }.average())
    }

    private fun firstCrossingMs(points: List<ShotPoint>, values: List<Float?>, threshold: Float): Double {
        for (i in 1 until points.size) {
            val a = values[i - 1] ?: continue
            val b = values[i] ?: continue
            if (a < threshold && b >= threshold && b > a) {
                val frac = (threshold - a).toDouble() / (b - a).toDouble()
                return points[i - 1].elapsedMs + frac * (points[i].elapsedMs - points[i - 1].elapsedMs)
            }
        }
        return Double.POSITIVE_INFINITY
    }
}
