package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class ChartScrubMathTest {
    private fun point(
        ms: Long,
        pressureTenths: Int = 90,
        waterTenths: Int = 185,
        tempHundredths: Int = 9280,
        weightHundredths: Int? = 1234,
        brewing: Boolean? = true,
        beverageHundredths: Int? = weightHundredths,
        beverageSource: BeverageWeightSource = BeverageWeightSource.CONFIRMED,
    ) = ShotPoint(
        elapsedMs = ms,
        pressureTenthsBar = pressureTenths,
        machineFlowTenthsMlPerSecond = 0,
        waterTenthsMl = waterTenths,
        temperatureHundredthsC = tempHundredths,
        weightHundredthsGram = weightHundredths,
        scaleFlowHundredths = 0,
        brewing = brewing,
        statusBits = if (brewing == true) 64 else 0,
        beverageHundredthsGram = beverageHundredths,
        beverageSource = beverageSource,
    )

    @Test fun timeAndXMappingClampsToPlotBounds() {
        assertEquals(0L, ChartScrubMath.timeForX(-20f, 100f, 300f, 0L, 20_000L))
        assertEquals(10_000L, ChartScrubMath.timeForX(200f, 100f, 300f, 0L, 20_000L))
        assertEquals(20_000L, ChartScrubMath.timeForX(500f, 100f, 300f, 0L, 20_000L))
        assertEquals(150f, ChartScrubMath.xForTime(5_000L, 100f, 300f, 0L, 20_000L), 0.01f)
    }

    @Test fun singleCupSnapshotRespectsVisibleMetricsPauseBaselineAndEstimatedYield() {
        val samples = listOf(
            point(0L, pressureTenths = 30, waterTenths = 40, weightHundredths = 0, beverageHundredths = 0),
            point(1_000L, pressureTenths = 73, waterTenths = 80, weightHundredths = 120,
                beverageHundredths = 120, beverageSource = BeverageWeightSource.ESTIMATED),
            point(2_000L, pressureTenths = 90, waterTenths = 150, weightHundredths = 340, beverageHundredths = 340),
        )
        val live = requireNotNull(
            ChartScrubMath.buildSingleCupSnapshot(
                points = samples,
                targetMs = 1_100L,
                liveChart = true,
                visibleMetrics = setOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.YIELD),
                pauseBaselineMs = setOf(1_000L),
            ),
        )
        assertEquals(1_000L, live.elapsedMs)
        assertEquals(listOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.YIELD), live.entries.map { it.metric })
        assertNull(live.entries.first { it.metric == ChartMetric.PRESSURE }.value)
        val water = live.entries.first { it.metric == ChartMetric.WATER }
        assertEquals("mL", water.unit)
        assertEquals(8.0f, water.value!!, 0.001f)
        val yieldEntry = live.entries.first { it.metric == ChartMetric.YIELD }
        assertTrue(yieldEntry.estimated)
        assertEquals("≈ 1.2 g", ChartScrubMath.formatMetricValue(yieldEntry.metric, yieldEntry.value, yieldEntry.estimated, yieldEntry.unit))
    }

    @Test fun comparisonSnapshotNeverFakesValuesBeyondShorterCupOrGap() {
        val first = listOf(point(0L, pressureTenths = 40), point(5_000L, pressureTenths = 90))
        val second = listOf(
            point(0L, pressureTenths = 35),
            point(5_200L, pressureTenths = 86),
            point(15_000L, pressureTenths = 80),
        )
        assertEquals(5_200L, ChartScrubMath.snapComparisonTime(first, second, 5_150L))
        assertEquals(15_000L, ChartScrubMath.snapComparisonTime(first, second, 14_900L))

        val series = MetricChartSeries(
            metric = ChartMetric.PRESSURE,
            current = listOf(listOf(ChartValue(0L, 4.0f), ChartValue(5_000L, 9.0f))),
            reference = listOf(listOf(ChartValue(0L, 3.5f), ChartValue(5_200L, 8.6f)), listOf(ChartValue(15_000L, 8.0f))),
            range = ChartRange(0f, 12f),
            step = 2f,
        )
        val overlap = ChartScrubMath.buildComparisonSnapshot(series, 5_100L)
        assertEquals(9.0f, overlap.first!!.value, 0.001f)
        assertEquals(8.6f, overlap.second!!.value, 0.001f)
        val delta = requireNotNull(overlap.delta)
        assertEquals(0.4f, delta, 0.001f)
        assertEquals("+0.4 bar", ChartScrubMath.formatDelta(ChartMetric.PRESSURE, delta))

        val beyondFirst = ChartScrubMath.buildComparisonSnapshot(series, 15_000L)
        assertNull(beyondFirst.first)
        assertEquals(8.0f, beyondFirst.second!!.value, 0.001f)
        assertNull(beyondFirst.delta)

        val insideGap = ChartScrubMath.buildComparisonSnapshot(series, 10_000L)
        assertNull(insideGap.first)
        assertNull(insideGap.second)
        assertNull(insideGap.delta)

        // Never extrapolate >300 ms past shorter cup's end, and never bridge a 2500 ms telemetry gap.
        val justAfterFirstEnd = ChartScrubMath.buildComparisonSnapshot(series, 5_400L)
        assertNull(justAfterFirstEnd.first)
        assertEquals(8.6f, justAfterFirstEnd.second!!.value, 0.001f)
        assertNull(justAfterFirstEnd.delta)

        val gappedSeries = MetricChartSeries(
            metric = ChartMetric.PRESSURE,
            current = listOf(
                listOf(ChartValue(0L, 4.0f), ChartValue(5_000L, 9.0f)),
                listOf(ChartValue(7_500L, 8.5f), ChartValue(10_000L, 8.0f)),
            ),
            reference = emptyList(),
            range = ChartRange(0f, 12f),
            step = 2f,
        )
        assertNull(ChartScrubMath.nearestSeriesValue(gappedSeries.current, 6_200L))
        assertEquals(9.0f, ChartScrubMath.nearestSeriesValue(gappedSeries.current, 5_000L)!!.value, 0.001f)
    }

    @Test fun formatDeltaSuppressesNegativeZero() {
        assertEquals("0.0 bar", ChartScrubMath.formatDelta(ChartMetric.PRESSURE, -0.02f))
        assertEquals("0.0 bar", ChartScrubMath.formatDelta(ChartMetric.PRESSURE, 0.02f))
        assertEquals("0.00 °C", ChartScrubMath.formatDelta(ChartMetric.TEMPERATURE, -0.002f))
        assertEquals("-0.1 bar", ChartScrubMath.formatDelta(ChartMetric.PRESSURE, -0.1f))
        assertEquals("+0.05 °C", ChartScrubMath.formatDelta(ChartMetric.TEMPERATURE, 0.05f))
    }

    @Test fun splitTwoColumnsRespectsAsymmetricContentWidths() {
        val (left, right) = ChartScrubMath.splitTwoColumns(innerWidth = 210f, leftMeasured = 140f, rightMeasured = 70f)
        assertEquals(140f, left, 0.01f)
        assertEquals(70f, right, 0.01f)

        val (clampedLeft, clampedRight) = ChartScrubMath.splitTwoColumns(innerWidth = 150f, leftMeasured = 140f, rightMeasured = 70f)
        assertEquals(100f, clampedLeft, 0.01f)
        assertEquals(50f, clampedRight, 0.01f)
    }

    @Test fun tooltipPlacementAvoidsCrosshairAndFallsBackToTwoColumnsInTightHeight() {
        val rightSide = ChartScrubMath.placeTooltip(
            crosshairX = 120f,
            plotLeft = 50f, plotTop = 20f, plotRight = 450f, plotBottom = 260f,
            singleColWidth = 140f, singleColHeight = 110f,
            twoColWidth = 220f, twoColHeight = 70f,
            margin = 6f, gapFromLine = 8f,
        )
        assertEquals(1, rightSide.columns)
        assertTrue(rightSide.left >= 128f)
        assertTrue(rightSide.right <= 444f)

        val leftSide = ChartScrubMath.placeTooltip(
            crosshairX = 380f,
            plotLeft = 50f, plotTop = 20f, plotRight = 450f, plotBottom = 260f,
            singleColWidth = 140f, singleColHeight = 110f,
            twoColWidth = 220f, twoColHeight = 70f,
            margin = 6f, gapFromLine = 8f,
        )
        assertEquals(1, leftSide.columns)
        assertTrue(leftSide.right <= 372f)
        assertTrue(leftSide.left >= 56f)

        val tightHeight = ChartScrubMath.placeTooltip(
            crosshairX = 120f,
            plotLeft = 50f, plotTop = 20f, plotRight = 450f, plotBottom = 115f,
            singleColWidth = 140f, singleColHeight = 110f,
            twoColWidth = 220f, twoColHeight = 70f,
            margin = 6f, gapFromLine = 8f,
        )
        assertEquals(2, tightHeight.columns)
        assertTrue(tightHeight.top >= 26f && tightHeight.bottom <= 109f)
        assertTrue(tightHeight.left >= 56f && tightHeight.right <= 444f)
    }
}
