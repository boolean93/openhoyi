package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class WaterFlowChartTest {
    private fun point(
        ms: Long,
        pressureTenths: Int = 90,
        waterFlowTenths: Int = 24,
        waterTenths: Int = 120,
        tempHundredths: Int = 9300,
        weightHundredths: Int? = 500,
        brewing: Boolean? = true,
        statusBits: Int? = if (brewing == true) 0x40 else 0x60,
        beverageHundredths: Int? = weightHundredths,
    ) = ShotPoint(
        elapsedMs = ms,
        pressureTenthsBar = pressureTenths,
        machineFlowTenthsMlPerSecond = waterFlowTenths,
        waterTenthsMl = waterTenths,
        temperatureHundredthsC = tempHundredths,
        weightHundredthsGram = weightHundredths,
        scaleFlowHundredths = null,
        brewing = brewing,
        statusBits = statusBits,
        beverageHundredthsGram = beverageHundredths,
        beverageSource = beverageHundredths?.let { BeverageWeightSource.CONFIRMED },
        beverageSegmentId = beverageHundredths?.let { 0 },
    )

    @Test fun waterFlowProjectionAccuracyAndPauseRestContinuity() {
        // Single-curve bloom pause (brewing = false) breaks segment; multi-pour rest (brewing = true, flow = 0) stays continuous.
        val singleCurveWithBloom = listOf(
            point(0, waterFlowTenths = 43, brewing = true, statusBits = 0x40),
            point(500, waterFlowTenths = 65, brewing = true, statusBits = 0x40),
            point(1000, waterFlowTenths = 0, brewing = false, statusBits = 0x60),
            point(1500, waterFlowTenths = 0, brewing = false, statusBits = 0x60),
            point(2000, waterFlowTenths = 18, brewing = true, statusBits = 0x40),
        )
        val singleProjected = FourMetricChartProjection.build(
            singleCurveWithBloom,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
        )
        val waterFlowSegments = singleProjected.series.single { it.metric == ChartMetric.WATER_FLOW }.current
        assertEquals(2, waterFlowSegments.size)
        assertEquals(listOf(4.3f, 6.5f), waterFlowSegments[0].map { it.value })
        assertEquals(listOf(1.8f), waterFlowSegments[1].map { it.value })

        val sequenceWithRest = listOf(
            point(0, waterFlowTenths = 40, brewing = true, statusBits = 64),
            point(500, waterFlowTenths = 0, brewing = true, statusBits = 64),
            point(1000, waterFlowTenths = 0, brewing = true, statusBits = 64),
            point(1500, waterFlowTenths = 40, brewing = true, statusBits = 64),
        )
        val seqProjected = FourMetricChartProjection.build(
            sequenceWithRest,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
        )
        val seqSegments = seqProjected.series.single { it.metric == ChartMetric.WATER_FLOW }.current
        assertEquals(1, seqSegments.size)
        assertEquals(listOf(4.0f, 0.0f, 0.0f, 4.0f), seqSegments.single().map { it.value })
    }

    @Test fun defaultVisibleSeriesExcludesWaterFlowAndOrderMatchesSpec() {
        assertEquals(
            setOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.FLOW, ChartMetric.TEMPERATURE),
            ChartSeriesSelection.defaults,
        )
        assertFalse(ChartMetric.WATER_FLOW in ChartSeriesSelection.defaults)
        assertEquals(
            listOf(
                ChartMetric.PRESSURE,
                ChartMetric.WATER,
                ChartMetric.WATER_FLOW,
                ChartMetric.FLOW,
                ChartMetric.TEMPERATURE,
                ChartMetric.YIELD,
            ),
            selectableLiveMetrics,
        )
        // Legacy saved preferences keep working without auto-enabling WATER_FLOW.
        assertEquals(
            setOf(ChartMetric.PRESSURE, ChartMetric.FLOW),
            ChartSeriesSelection.decode(setOf("PRESSURE", "FLOW")),
        )
        val enabled = ChartSeriesSelection.toggle(ChartSeriesSelection.defaults, ChartMetric.WATER_FLOW)
        assertTrue(ChartMetric.WATER_FLOW in enabled)
        assertEquals(5, enabled.size)
        assertEquals(enabled, ChartSeriesSelection.decode(enabled.map { it.name }.toSet()))
    }

    @Test fun sharedFlowAxisThreeModesAndFocusCycling() {
        val withScale = listOf(
            point(0, waterFlowTenths = 40, weightHundredths = 0),
            point(1000, waterFlowTenths = 35, weightHundredths = 180),
        )
        val withoutScale = listOf(
            point(0, waterFlowTenths = 40, weightHundredths = null),
            point(1000, waterFlowTenths = 35, weightHundredths = null),
        )
        val fullWithScale = FourMetricChartProjection.build(withScale, emptyList(), liveFlow = true, includeLiveWeight = true)
        val fullWithoutScale = FourMetricChartProjection.build(withoutScale, emptyList(), liveFlow = true, includeLiveWeight = true)

        // Default: only FLOW visible -> CUP_ONLY
        val defaultOnly = fullWithScale.copy(series = fullWithScale.series.filter { it.metric in ChartSeriesSelection.defaults })
        assertEquals(SharedFlowAxis.Mode.CUP_ONLY, SharedFlowAxis.mode(defaultOnly))

        // WATER_FLOW on + FLOW hidden -> WATER_ONLY
        val waterOnlyVisible = fullWithScale.copy(series = fullWithScale.series.filter { it.metric != ChartMetric.FLOW })
        assertEquals(SharedFlowAxis.Mode.WATER_ONLY, SharedFlowAxis.mode(waterOnlyVisible))

        // WATER_FLOW on + FLOW checked, but scale disconnected -> WATER_ONLY
        assertEquals(
            SharedFlowAxis.Mode.WATER_ONLY,
            SharedFlowAxis.mode(fullWithoutScale, unavailableMetrics = setOf(ChartMetric.FLOW)),
        )

        // WATER_FLOW on + FLOW checked + scale connected -> DUAL
        assertEquals(SharedFlowAxis.Mode.DUAL, SharedFlowAxis.mode(fullWithScale))

        // Historical snapshot without scale data -> WATER_ONLY; with scale data -> DUAL
        assertEquals(
            SharedFlowAxis.Mode.WATER_ONLY,
            SharedFlowAxis.mode(fullWithoutScale, historicalSnapshot = true),
        )
        assertEquals(
            SharedFlowAxis.Mode.DUAL,
            SharedFlowAxis.mode(fullWithScale, historicalSnapshot = true),
        )

        // Both flows hidden -> NONE
        val noFlows = fullWithScale.copy(series = fullWithScale.series.filter {
            it.metric != ChartMetric.FLOW && it.metric != ChartMetric.WATER_FLOW
        })
        assertEquals(SharedFlowAxis.Mode.NONE, SharedFlowAxis.mode(noFlows))

        // Dual-flow click focus cycle: WATER_FLOW -> FLOW -> null
        assertEquals(ChartMetric.WATER_FLOW, SharedFlowAxis.nextDualFocus(null))
        assertEquals(ChartMetric.WATER_FLOW, SharedFlowAxis.nextDualFocus(ChartMetric.PRESSURE))
        assertEquals(ChartMetric.FLOW, SharedFlowAxis.nextDualFocus(ChartMetric.WATER_FLOW))
        assertNull(SharedFlowAxis.nextDualFocus(ChartMetric.FLOW))
    }

    @Test fun sharedDynamicFlowAxisSynchronizesRangeOnlyWhenBothVisible() {
        val points = listOf(
            point(0, waterFlowTenths = 72, weightHundredths = 0),
            point(1000, waterFlowTenths = 68, weightHundredths = 120),
        )
        // Default visible (WATER_FLOW hidden): FLOW keeps tight cup-flow scale (< 4 g/s), unaffected by 7.2 mL/s water flow.
        val defaultVisible = FourMetricChartProjection.build(
            points,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
            visibleLiveMetrics = ChartSeriesSelection.defaults,
        )
        val cupRangeDefault = defaultVisible.series.single { it.metric == ChartMetric.FLOW }.range
        assertTrue("Hidden WATER_FLOW must not inflate FLOW axis: $cupRangeDefault", cupRangeDefault.high < 4f)

        // Both visible: WATER_FLOW and FLOW share exact same range and step covering 7.2 mL/s without clipping.
        val bothVisible = FourMetricChartProjection.build(
            points,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
            visibleLiveMetrics = ChartSeriesSelection.defaults + ChartMetric.WATER_FLOW,
        )
        val waterSeries = bothVisible.series.single { it.metric == ChartMetric.WATER_FLOW }
        val cupSeries = bothVisible.series.single { it.metric == ChartMetric.FLOW }
        assertEquals(waterSeries.range, cupSeries.range)
        assertEquals(waterSeries.step, cupSeries.step, 0f)
        assertTrue("Shared flow range must cover 7.2 mL/s peak: ${waterSeries.range}", waterSeries.range.high >= 7.2f)
    }

    @Test fun fixedAxesWaterFlowMatchesCupFlowGranularityExactly() {
        val flowAxis = FixedChartAxes.axis(ChartMetric.FLOW)
        val waterFlowAxis = FixedChartAxes.axis(ChartMetric.WATER_FLOW)
        assertEquals(ChartRange(0f, 5f), waterFlowAxis.range)
        assertEquals(1f, waterFlowAxis.step, 0f)
        assertEquals(flowAxis, waterFlowAxis)

        val points = listOf(
            point(0, waterFlowTenths = 50, weightHundredths = 0),
            point(1000, waterFlowTenths = 51, weightHundredths = 200),
        )
        val data = FourMetricChartProjection.build(
            points,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
            fixedLiveAxes = true,
            visibleLiveMetrics = ChartSeriesSelection.defaults + ChartMetric.WATER_FLOW,
        )
        val waterSeries = data.series.single { it.metric == ChartMetric.WATER_FLOW }
        assertEquals(ChartRange(0f, 5f), waterSeries.range)
        assertEquals(1f, waterSeries.step, 0f)
        assertEquals(5.1f, waterSeries.current.flatten().last().value, 0f)
        val overflow = FixedChartAxes.overflow(data, setOf(ChartMetric.WATER_FLOW, ChartMetric.FLOW))
        assertEquals(setOf(ChartMetric.WATER_FLOW), overflow.metrics)
    }

    @Test fun waterFlowCyanPaletteMatchesFourThemeSpec() {
        assertEquals(0xFF4AC3D4.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.WATER_FLOW, studio = true, dark = true))
        assertEquals(0xFF00758F.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.WATER_FLOW, studio = true, dark = false))
        assertEquals(0xFF007796.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.WATER_FLOW, studio = false, dark = false))
        assertEquals(0xFF33C9E8.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.WATER_FLOW, studio = false, dark = true))
    }

    @Test fun twoCupComparisonIncludesWaterFlowSeriesAndDelta() {
        val cupA = listOf(
            point(0, waterFlowTenths = 42),
            point(2000, waterFlowTenths = 36),
        )
        val cupB = listOf(
            point(0, waterFlowTenths = 30),
            point(2000, waterFlowTenths = 22),
        )
        val comparison = TwoCupComparisonData(cupA, cupB)
        val waterFlow = comparison.projection.series.singleOrNull { it.metric == ChartMetric.WATER_FLOW }
        assertNotNull("Two-cup comparison must include WATER_FLOW series", waterFlow)
        waterFlow!!
        val snapshot = ChartScrubMath.buildComparisonSnapshot(waterFlow, 2000L)
        assertEquals(3.6f, snapshot.first!!.value, 0.001f)
        assertEquals(2.2f, snapshot.second!!.value, 0.001f)
        assertEquals(1.4f, snapshot.delta!!, 0.001f)
        assertEquals("+1.4 mL/s", ChartScrubMath.formatDelta(ChartMetric.WATER_FLOW, snapshot.delta))
        assertEquals("0.0 mL/s", ChartScrubMath.formatDelta(ChartMetric.WATER_FLOW, -0.02f))
    }

    @Test fun scrubSnapshotOrdersSixMetricsAndHidesWaterFlowWhenNotVisible() {
        val samples = listOf(
            point(0, waterFlowTenths = 45, weightHundredths = 0),
            point(1000, waterFlowTenths = 32, weightHundredths = 160),
        )
        val allVisible = ChartScrubMath.buildSingleCupSnapshot(
            points = samples,
            targetMs = 1000L,
            liveChart = true,
            visibleMetrics = selectableLiveMetrics.toSet(),
        )!!
        assertEquals(selectableLiveMetrics, allVisible.entries.map { it.metric })
        val wf = allVisible.entries.single { it.metric == ChartMetric.WATER_FLOW }
        assertEquals(3.2f, wf.value!!, 0.001f)
        assertEquals("mL/s", wf.unit)
        assertEquals("3.2 mL/s", ChartScrubMath.formatMetricValue(wf.metric, wf.value, wf.estimated, wf.unit))

        val defaultVisible = ChartScrubMath.buildSingleCupSnapshot(
            points = samples,
            targetMs = 1000L,
            liveChart = true,
            visibleMetrics = ChartSeriesSelection.defaults,
        )!!
        assertFalse(defaultVisible.entries.any { it.metric == ChartMetric.WATER_FLOW })
    }

    @Test fun dualFlowUnitColumnLockAlignsDecimalPointsAcrossRows() {
        val widthsNormal = mapOf("mL/s" to 26.3f, "g/s" to 17.8f)
        val lockedNormal = DualFlowColumnLayout.lockedUnitColumnWidthPx { widthsNormal.getValue(it) }
        assertEquals(27, lockedNormal)
        assertTrue(lockedNormal >= widthsNormal.getValue("mL/s"))
        assertTrue(lockedNormal >= widthsNormal.getValue("g/s"))

        // Both rows share the exact same row width and locked unit column width, so the right edge
        // of the right-aligned tnum number column is identical (decimal points vertically aligned).
        val rowContentWidth = 148
        val unitGap = 4
        val waterNumberRightEdge = DualFlowColumnLayout.numberRightEdgePx(rowContentWidth, unitGap, lockedNormal)
        val cupNumberRightEdge = DualFlowColumnLayout.numberRightEdgePx(rowContentWidth, unitGap, lockedNormal)
        assertEquals(waterNumberRightEdge, cupNumberRightEdge)
        assertEquals(117, waterNumberRightEdge)

        // Large app font size scales the locked column proportionally without clipping "mL/s".
        val lockedLarge = DualFlowColumnLayout.lockedUnitColumnWidthPx { widthsNormal.getValue(it) * 1.2f }
        assertEquals(32, lockedLarge)
        assertTrue(lockedLarge > lockedNormal)
    }

    @Test fun sharedFlowRangeTextResolvesWaterFlowNonEmptyAcrossModes() {
        assertEquals(ChartMetric.FLOW, SharedFlowAxis.rangeSlotMetric(ChartMetric.WATER_FLOW))
        assertEquals(ChartMetric.FLOW, SharedFlowAxis.rangeSlotMetric(ChartMetric.FLOW))
        assertEquals(ChartMetric.PRESSURE, SharedFlowAxis.rangeSlotMetric(ChartMetric.PRESSURE))

        val fmt: (Float) -> String = { String.format(java.util.Locale.ROOT, "%.1f", it) }
        val withScale = listOf(
            point(0, waterFlowTenths = 60, weightHundredths = 0),
            point(1000, waterFlowTenths = 55, weightHundredths = 180),
        )
        val withoutScale = listOf(
            point(0, waterFlowTenths = 60, weightHundredths = null),
            point(1000, waterFlowTenths = 55, weightHundredths = null),
        )
        val dualData = FourMetricChartProjection.build(
            withScale,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
            visibleLiveMetrics = ChartSeriesSelection.defaults + ChartMetric.WATER_FLOW,
        )
        val dualWaterRange = SharedFlowAxis.formatFlowRange(
            dualData, SharedFlowAxis.Mode.DUAL, ChartMetric.WATER_FLOW, "missing", fmt,
        )
        val dualCupRange = SharedFlowAxis.formatFlowRange(
            dualData, SharedFlowAxis.Mode.DUAL, ChartMetric.FLOW, "missing", fmt,
        )
        assertTrue("Dual range for WATER_FLOW must be non-blank and carry shared unit: $dualWaterRange",
            dualWaterRange.isNotBlank() && dualWaterRange.endsWith("mL/s · g/s"))
        assertEquals(dualCupRange, dualWaterRange)

        val waterOnlyData = FourMetricChartProjection.build(
            withoutScale,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
            visibleLiveMetrics = setOf(ChartMetric.PRESSURE, ChartMetric.WATER_FLOW),
        )
        val waterOnlyRange = SharedFlowAxis.formatFlowRange(
            waterOnlyData, SharedFlowAxis.Mode.WATER_ONLY, ChartMetric.WATER_FLOW, "missing", fmt,
        )
        assertTrue("Water-only range must be non-blank and use mL/s: $waterOnlyRange",
            waterOnlyRange.isNotBlank() && waterOnlyRange.endsWith("mL/s") && !waterOnlyRange.contains("g/s"))

        val cupOnlyRange = SharedFlowAxis.formatFlowRange(
            dualData, SharedFlowAxis.Mode.CUP_ONLY, ChartMetric.FLOW, "missing", fmt,
        )
        assertTrue("Cup-only range must use g/s: $cupOnlyRange", cupOnlyRange.endsWith("g/s") && !cupOnlyRange.contains("mL/s"))

        val emptySeries = dualData.copy(series = emptyList())
        assertEquals(
            "missing",
            SharedFlowAxis.formatFlowRange(emptySeries, SharedFlowAxis.Mode.WATER_ONLY, ChartMetric.WATER_FLOW, "missing", fmt),
        )
    }

    @Test fun seriesPreferenceSyncRefreshesCountOnExternalChangeAndCleansUpOnDetach() {
        var persisted: Set<String>? = null
        val listeners = mutableListOf<(String?) -> Unit>()
        var chartVisible = ChartSeriesSelection.defaults
        val observedCounts = mutableListOf<Int>()

        val sync = ChartSeriesPreferenceSync(
            readVisible = {
                // Mirrors chart.refreshSeriesPreference() + chart.visibleMetrics so listener order never causes stale reads.
                chartVisible = ChartSeriesSelection.decode(persisted)
                chartVisible
            },
            registerListener = { listener ->
                listeners += listener
                { listeners.remove(listener) }
            },
            onVisibleChanged = { visible -> observedCounts += visible.size },
        )

        assertFalse(sync.isListening)
        sync.attach()
        assertTrue(sync.isListening)
        assertEquals(listOf(4), observedCounts)

        // Unrelated preference key is ignored.
        listeners.toList().forEach { it("unrelated_key") }
        assertEquals(listOf(4), observedCounts)

        // External screen toggles WATER_FLOW on -> immediately refreshes button count to 5.
        persisted = (ChartSeriesSelection.defaults + ChartMetric.WATER_FLOW).map { it.name }.toSet()
        listeners.toList().forEach { it(ChartSeriesSelection.VISIBLE_KEY) }
        assertEquals(listOf(4, 5), observedCounts)

        // Detach unregisters cleanly so further changes do not leak callbacks.
        sync.detach()
        assertFalse(sync.isListening)
        assertTrue(listeners.isEmpty())

        // External change while detached is ignored until re-attached or manually synced (onResume/refreshReadings).
        persisted = selectableLiveMetrics.map { it.name }.toSet()
        assertEquals(listOf(4, 5), observedCounts)
        sync.sync()
        assertEquals(listOf(4, 5, 6), observedCounts)

        // External change back to 4 while detached is caught up immediately on re-attach.
        persisted = ChartSeriesSelection.defaults.map { it.name }.toSet()
        sync.attach()
        assertEquals(listOf(4, 5, 6, 4), observedCounts)
        sync.detach()
    }

    @Test fun standaloneVisibleFilteringAndAxisColumnsExcludeHiddenSeriesAndMergeDualFlow() {
        val samples = listOf(
            point(0, waterFlowTenths = 42, weightHundredths = 0, beverageHundredths = 0),
            point(1000, waterFlowTenths = 38, weightHundredths = 180, beverageHundredths = 180),
        )
        val fullProjection = FourMetricChartProjection.build(
            samples,
            emptyList(),
            liveFlow = true,
            includeLiveWeight = true,
        )
        assertEquals(6, fullProjection.series.size)

        // Default 4 visible curves must exclude hidden WATER_FLOW and YIELD from standalone legend/axis estimates.
        val visibleDefault = SharedFlowAxis.filterVisible(fullProjection, ChartSeriesSelection.defaults, liveChart = true)
        assertEquals(4, visibleDefault.series.size)
        val (leftDefault, rightDefault) = SharedFlowAxis.axisColumns(visibleDefault, historicalSnapshot = true)
        assertEquals(listOf(ChartMetric.TEMPERATURE, ChartMetric.PRESSURE), leftDefault)
        assertEquals(listOf(ChartMetric.FLOW, ChartMetric.WATER), rightDefault)

        // Unfiltered 6-series data would wrongly include YIELD as a 3rd right column.
        val (_, rightUnfiltered) = SharedFlowAxis.axisColumns(fullProjection, historicalSnapshot = true)
        assertEquals(listOf(ChartMetric.WATER_FLOW, ChartMetric.YIELD, ChartMetric.WATER), rightUnfiltered)

        // Enabling WATER_FLOW merges dual flow into 1 shared right column (still 2 right columns when YIELD is off).
        val visibleFive = SharedFlowAxis.filterVisible(
            fullProjection,
            ChartSeriesSelection.defaults + ChartMetric.WATER_FLOW,
            liveChart = true,
        )
        val (_, rightFive) = SharedFlowAxis.axisColumns(visibleFive, historicalSnapshot = true)
        assertEquals(listOf(ChartMetric.WATER_FLOW, ChartMetric.WATER), rightFive)

        // Historical non-live mode preserves full series untouched.
        assertEquals(fullProjection, SharedFlowAxis.filterVisible(fullProjection, setOf(ChartMetric.PRESSURE), liveChart = false))
    }
}
