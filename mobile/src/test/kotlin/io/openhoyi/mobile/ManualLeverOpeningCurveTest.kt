package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.PassiveShotDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipInputStream

class ManualLeverOpeningCurveTest {
    private val emptyRaw = ByteFrame(byteArrayOf())

    private fun telemetry(
        slotOrPhase: Int,
        elapsedSeconds: Int,
        waterTenthsMl: Int,
        manualStageRaw: Int,
        pressureTenths: Int = 85,
        statusBits: Int = 0x40,
    ) = ExtractionTelemetry(
        slotOrPhase = slotOrPhase,
        elapsedSeconds = elapsedSeconds,
        pressureTenthsBar = pressureTenths,
        totalWaterTenthsMl = waterTenthsMl,
        brewTemperatureHundredthsC = 9300,
        flowTenthsMlPerSecond = 20,
        statusBits = statusBits,
        manualStageRaw = manualStageRaw,
        raw = emptyRaw,
    )

    private fun point(
        ms: Long,
        pressureTenths: Int = 85,
        waterFlowTenths: Int = 20,
        waterTenths: Int = 100,
        tempHundredths: Int = 9300,
        weightHundredths: Int? = 500,
        brewing: Boolean? = true,
        statusBits: Int? = if (brewing == true) 0x40 else 0x00,
        leverOpeningPercent: Int? = null,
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
        beverageHundredthsGram = weightHundredths,
        beverageSource = weightHundredths?.let { BeverageWeightSource.CONFIRMED },
        beverageSegmentId = weightHundredths?.let { 0 },
        leverOpeningPercent = leverOpeningPercent,
    )

    @Test
    fun shotSeriesRecordsLeverOpeningOnlyForPassiveLeftLeverShots() {
        // Pure left-lever manual passive shot (slot 7)
        val manualSeries = ShotSeries()
        manualSeries.begin("manual-1", 1_000L, ShotHistory.MANUAL_CURVE_ID, passive = true, slot = 6)
        manualSeries.machine(telemetry(slotOrPhase = 7, elapsedSeconds = 1, waterTenthsMl = 10, manualStageRaw = 35), 1_200L, 0, 1_200L)
        manualSeries.machine(telemetry(slotOrPhase = 7, elapsedSeconds = 2, waterTenthsMl = 25, manualStageRaw = 85), 2_000L, 120, 2_000L)
        manualSeries.machine(telemetry(slotOrPhase = 7, elapsedSeconds = 3, waterTenthsMl = 25, manualStageRaw = 0xFF), 2_500L, 150, 2_500L)
        assertEquals(listOf(35, 85, null), manualSeries.points.map { it.leverOpeningPercent })

        // Right-lever auto passive shot (slot 9 with byte[12] = 92°C) must stay strictly null
        val rightLeverSeries = ShotSeries()
        rightLeverSeries.begin("right-1", 1_000L, ShotHistory.LEVER_AUTO_CURVE_ID, passive = true, slot = 9)
        rightLeverSeries.machine(telemetry(slotOrPhase = 9, elapsedSeconds = 1, waterTenthsMl = 10, manualStageRaw = 92), 1_200L, 0, 1_200L)
        rightLeverSeries.machine(telemetry(slotOrPhase = 9, elapsedSeconds = 2, waterTenthsMl = 25, manualStageRaw = 92), 2_000L, 120, 2_000L)
        assertTrue(rightLeverSeries.points.all { it.leverOpeningPercent == null })

        // App-initiated auto shot (even if slot=8 or slot=6) must never record lever opening
        val appSeries = ShotSeries()
        appSeries.begin("auto-1", 1_000L, "factory-v3-001", passive = false, slot = 7)
        appSeries.machine(telemetry(slotOrPhase = 8, elapsedSeconds = 1, waterTenthsMl = 10, manualStageRaw = 93), 1_200L, 0, 1_200L)
        appSeries.machine(telemetry(slotOrPhase = 6, elapsedSeconds = 2, waterTenthsMl = 20, manualStageRaw = 50), 2_000L, 100, 2_000L)
        assertTrue(appSeries.points.all { it.leverOpeningPercent == null })
    }

    @Test
    fun samplesStoreV5RoundTripsLeverOpeningAndPreservesV1ToV4Compatibility() {
        val dir = Files.createTempDirectory("lever-samples-store").toFile()
        try {
            val store = ShotSamplesStore(dir)

            // Auto cup without lever opening stays v4 (zero extra columns)
            val autoPoints = listOf(
                point(0, leverOpeningPercent = null),
                point(500, leverOpeningPercent = null),
            )
            store.save("auto-cup", autoPoints)
            assertEquals("# openhoyi-shot-points-v4", dir.resolve("samples-auto-cup.tsv").readLines().first())
            assertEquals(autoPoints, store.load("auto-cup"))

            // Manual cup with lever opening writes v5 and preserves sidecars + null closing frame
            val manualPoints = listOf(
                point(0, leverOpeningPercent = 3).copy(brewCompensationTenthsC = 20),
                point(500, leverOpeningPercent = 68).copy(brewCompensationTenthsC = 20),
                point(1000, leverOpeningPercent = 100).copy(brewCompensationTenthsC = 20),
                point(1500, brewing = false, statusBits = 0x00, leverOpeningPercent = null).copy(brewCompensationTenthsC = 20),
            )
            store.save("manual-cup", manualPoints)
            assertEquals("# openhoyi-shot-points-v5", dir.resolve("samples-manual-cup.tsv").readLines().first())
            assertEquals(manualPoints, store.load("manual-cup"))

            // Legacy v1..v4 files load with leverOpeningPercent = null
            dir.resolve("samples-v1.tsv").writeText("# openhoyi-shot-points-v1\n0\t90\t20\t10\t9300\t100\n")
            dir.resolve("samples-v4.tsv").writeText("# openhoyi-shot-points-v4\n0\t90\t20\t10\t9300\t100\t12\ttrue\t64\n")
            assertNull(store.load("v1").single().leverOpeningPercent)
            assertNull(store.load("v4").single().leverOpeningPercent)

            // Malformed v5 lever values are rejected
            val badFile = dir.resolve("samples-bad-v5.tsv")
            for (bad in listOf("-1", "101", "255", "lever")) {
                badFile.writeText("# openhoyi-shot-points-v5\n0\t90\t20\t10\t9300\t\t\ttrue\t64\t$bad\n")
                assertThrows(IOException::class.java) { store.load("bad-v5") }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun shotHistoryArchiveExportsLeverColumnOnlyWhenPresent() {
        val autoEntry = ShotHistory.Entry("auto-1", "curve-1", 1_000, 20_000, 19_000, ShotHistory.Status.ENDED, null, 3600, 7)
        val manualEntry = ShotHistory.Entry("manual-1", ShotHistory.MANUAL_CURVE_ID, 30_000, 60_000, 30_000, ShotHistory.Status.ENDED, null, 3800, 6)
        val autoPoints = listOf(point(0, leverOpeningPercent = null), point(1000, leverOpeningPercent = null))
        val manualPoints = listOf(point(0, leverOpeningPercent = 35), point(1000, leverOpeningPercent = 85), point(1500, brewing = false, leverOpeningPercent = null))

        val output = ByteArrayOutputStream()
        val report = ShotHistoryArchive.write(
            listOf(autoEntry, manualEntry),
            { id -> if (id == "auto-1") autoPoints else manualPoints },
            output,
        )
        assertEquals(2, report.records)
        assertEquals(2, report.sampleFiles)

        val files = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                files[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(files.getValue("README.txt").contains("leverOpeningPercent"))
        val autoLines = files.getValue("shots/0001.tsv").lines().filter { it.isNotEmpty() }
        assertTrue("Auto shot archive must stay unchanged 8 columns", autoLines.first().endsWith("\tbrewing"))
        val manualLines = files.getValue("shots/0002.tsv").lines().filter { it.isNotEmpty() }
        assertTrue("Manual shot archive must export leverOpeningPercent", manualLines.first().endsWith("\tleverOpeningPercent"))
        assertTrue(manualLines[1].endsWith("\t35"))
        assertTrue(manualLines[2].endsWith("\t85"))
        assertTrue(manualLines[3].endsWith("\t"))
    }

    @Test
    fun leverProjectionAlwaysUses0To100WithoutAddingSixthYAxis() {
        val manualPoints = listOf(
            point(0, pressureTenths = 20, leverOpeningPercent = 10),
            point(1000, pressureTenths = 90, leverOpeningPercent = 85),
            point(2000, pressureTenths = 65, leverOpeningPercent = 68),
        )
        // Live dynamic axes
        val liveDynamic = FourMetricChartProjection.build(
            manualPoints, emptyList(),
            liveFlow = true, includeLiveWeight = true, fixedLiveAxes = false,
            visibleLiveMetrics = selectableLiveMetrics.toSet(),
            includeLeverOpening = true,
        )
        val leverDynamic = liveDynamic.series.single { it.metric == ChartMetric.LEVER_OPENING }
        assertEquals(ChartRange(0f, 100f), leverDynamic.range)
        assertEquals(20f, leverDynamic.step, 0f)
        assertEquals(listOf(10f, 85f, 68f), leverDynamic.current.flatten().map { it.value })

        // Live fixed axes
        val liveFixed = FourMetricChartProjection.build(
            manualPoints, emptyList(),
            liveFlow = true, includeLiveWeight = true, fixedLiveAxes = true,
            visibleLiveMetrics = selectableLiveMetrics.toSet(),
            includeLeverOpening = true,
        )
        val leverFixed = liveFixed.series.single { it.metric == ChartMetric.LEVER_OPENING }
        assertEquals(ChartRange(0f, 100f), leverFixed.range)
        assertEquals(20f, leverFixed.step, 0f)

        // Never creates a 6th Y axis column
        val (leftAxes, rightAxes) = SharedFlowAxis.axisColumns(liveDynamic)
        assertFalse(ChartMetric.LEVER_OPENING in leftAxes)
        assertFalse(ChartMetric.LEVER_OPENING in rightAxes)
        assertTrue("Total Y-axis columns must remain <= 5", leftAxes.size + rightAxes.size <= 5)

        // Auto cup (includeLeverOpening = false) never emits LEVER_OPENING in live mode
        val autoLive = FourMetricChartProjection.build(
            manualPoints.map { it.copy(leverOpeningPercent = null) }, emptyList(),
            liveFlow = true, includeLiveWeight = true, includeLeverOpening = false,
        )
        assertTrue(autoLive.series.none { it.metric == ChartMetric.LEVER_OPENING })

        // Historical cup with lever data auto-includes LEVER_OPENING; auto historical cup does not
        val historyManual = FourMetricChartProjection.build(manualPoints, emptyList(), liveFlow = false)
        assertNotNull(historyManual.series.singleOrNull { it.metric == ChartMetric.LEVER_OPENING })
        val historyAuto = FourMetricChartProjection.build(
            manualPoints.map { it.copy(leverOpeningPercent = null) }, emptyList(), liveFlow = false,
        )
        assertNull(historyAuto.series.singleOrNull { it.metric == ChartMetric.LEVER_OPENING })

        // Axis animation excludes LEVER_OPENING
        val animState = ChartSeriesSelection.animationState(
            LiveAxisAnimation.state(liveDynamic),
            ChartSeriesSelection.defaults + ChartMetric.LEVER_OPENING,
        )
        assertFalse(ChartMetric.LEVER_OPENING in animState.ranges)
        assertFalse(ChartMetric.LEVER_OPENING in animState.steps)
    }

    @Test
    fun monochromePaletteSmoothingTooltipAndComparisonParity() {
        // Pure monochrome tokens across Studio/Classic & light/dark
        assertEquals(0xFF1C1C21.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.LEVER_OPENING, studio = true, dark = false))
        assertEquals(0xFF1C1C21.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.LEVER_OPENING, studio = false, dark = false))
        assertEquals(0xFFEEEEF4.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.LEVER_OPENING, studio = true, dark = true))
        assertEquals(0xFFEEEEF4.toInt(), ChartThemeTokens.liveMetricColor(ChartMetric.LEVER_OPENING, studio = false, dark = true))

        // 180ms smooth interpolation bounds and monotonicity
        assertEquals(35f, LiveEndpointLabelLayer.smoothedLeverValue(35f, 85f, 0L), 0.001f)
        val mid = LiveEndpointLabelLayer.smoothedLeverValue(35f, 85f, 90L)
        assertTrue("Midpoint should advance smoothly between 35 and 85: $mid", mid > 60f && mid < 85f)
        assertEquals(85f, LiveEndpointLabelLayer.smoothedLeverValue(35f, 85f, 180L), 0.001f)
        assertEquals(85f, LiveEndpointLabelLayer.smoothedLeverValue(35f, 85f, 500L), 0.001f)

        // Scrub tooltip includes LEVER_OPENING when visible and formats integer %
        val samples = listOf(point(0, leverOpeningPercent = 35), point(1000, leverOpeningPercent = 68))
        val visibleSnap = ChartScrubMath.buildSingleCupSnapshot(
            points = samples, targetMs = 1000L, liveChart = true,
            visibleMetrics = ChartSeriesSelection.defaults + ChartMetric.LEVER_OPENING,
        )!!
        val leverEntry = visibleSnap.entries.single { it.metric == ChartMetric.LEVER_OPENING }
        assertEquals(68f, leverEntry.value!!, 0.001f)
        assertEquals("68%", ChartScrubMath.formatMetricValue(ChartMetric.LEVER_OPENING, leverEntry.value))

        val hiddenSnap = ChartScrubMath.buildSingleCupSnapshot(
            points = samples, targetMs = 1000L, liveChart = true,
            visibleMetrics = ChartSeriesSelection.defaults,
        )!!
        assertTrue(hiddenSnap.entries.none { it.metric == ChartMetric.LEVER_OPENING })

        // Two-cup comparison: included when >= 1 cup has lever data, omitted otherwise
        val cupA = listOf(point(0, leverOpeningPercent = 35), point(1000, leverOpeningPercent = 68))
        val cupB = listOf(point(0, leverOpeningPercent = 30), point(1000, leverOpeningPercent = 52))
        val compManual = TwoCupComparisonData(cupA, cupB)
        val compSeries = compManual.projection.series.single { it.metric == ChartMetric.LEVER_OPENING }
        val compSnap = ChartScrubMath.buildComparisonSnapshot(compSeries, 1000L)
        assertEquals(68f, compSnap.first!!.value, 0.001f)
        assertEquals(52f, compSnap.second!!.value, 0.001f)
        assertEquals("+16%", ChartScrubMath.formatDelta(ChartMetric.LEVER_OPENING, compSnap.delta!!))
        assertEquals("0%", ChartScrubMath.formatDelta(ChartMetric.LEVER_OPENING, 0.2f))

        val compAuto = TwoCupComparisonData(
            cupA.map { it.copy(leverOpeningPercent = null) },
            cupB.map { it.copy(leverOpeningPercent = null) },
        )
        assertNull(compAuto.projection.series.singleOrNull { it.metric == ChartMetric.LEVER_OPENING })
    }

    @Test
    fun studioHeaderDenoisingAndPhonePortraitBottomBarCollapsePolicies() {
        // Tablet pure left-lever manual -> monochrome "萃取模式 / 手动拨杆", no stepper
        val tabletManual = StudioManualHeaderPresentation.resolve(compactPhonePortrait = false, pureManualLeverActive = true)
        assertFalse(tabletManual.showStepper)
        assertEquals(R.string.studio_manual_lever_mode_label, tabletManual.secondaryTextRes)
        assertEquals(R.string.studio_manual_lever_mode_value, tabletManual.primaryTextRes)

        // Phone portrait pure left-lever manual -> monochrome "手动拨杆萃取 / 物理左拨杆控制启停", no stepper
        val phoneManual = StudioManualHeaderPresentation.resolve(compactPhonePortrait = true, pureManualLeverActive = true)
        assertFalse(phoneManual.showStepper)
        assertEquals(R.string.studio_manual_lever_phone_title, phoneManual.primaryTextRes)
        assertEquals(R.string.studio_manual_lever_phone_hint, phoneManual.secondaryTextRes)

        // Auto & right-lever auto keep stage stepper
        assertTrue(StudioManualHeaderPresentation.resolve(compactPhonePortrait = false, pureManualLeverActive = false).showStepper)
        assertTrue(StudioManualHeaderPresentation.resolve(compactPhonePortrait = true, pureManualLeverActive = false).showStepper)

        // Phone portrait + Studio (scale readout hidden in top bar, stop button hidden) -> collapse footer
        assertTrue(ExtractionActionDockPolicy.shouldCollapseFooter(
            isPhone = true, portrait = true, pureManualLeverActive = true,
            scaleReadoutVisible = false, actionButtonsVisible = false,
        ))
        // Phone portrait + Classic (scale readout visible in bottom dock) -> keep footer for scale readout
        assertFalse(ExtractionActionDockPolicy.shouldCollapseFooter(
            isPhone = true, portrait = true, pureManualLeverActive = true,
            scaleReadoutVisible = true, actionButtonsVisible = false,
        ))
        // Tablet keeps steady footer without jumping
        assertFalse(ExtractionActionDockPolicy.shouldCollapseFooter(
            isPhone = false, portrait = true, pureManualLeverActive = true,
            scaleReadoutVisible = false, actionButtonsVisible = false,
        ))
        assertFalse(ExtractionActionDockPolicy.shouldCollapseFooter(
            isPhone = false, portrait = false, pureManualLeverActive = true,
            scaleReadoutVisible = false, actionButtonsVisible = false,
        ))
        // Auto / right-lever auto never collapses footer
        assertFalse(ExtractionActionDockPolicy.shouldCollapseFooter(
            isPhone = true, portrait = true, pureManualLeverActive = false,
            scaleReadoutVisible = false, actionButtonsVisible = false,
        ))
    }

    @Test
    fun mockManualLeverSimulationDrivesPassiveShotDetectorToManualActiveAndCommitsHistory() {
        val runtime = MockDeviceRuntime { DefaultStringResources.resolve(it, emptyArray()) }
        val detector = PassiveShotDetector()
        val series = ShotSeries()

        assertNull(runtime.startManualLever(1_000L))
        assertTrue(runtime.manualLeverActive)

        var started = false
        var committed = false
        var ended = false
        val openings = mutableListOf<Int>()

        for (offsetMs in 0L..34_000L step 200L) {
            val now = 1_000L + offsetMs
            val snap = runtime.sample(now)
            val coffee = snap.coffee!!
            if (offsetMs < MockDeviceRuntime.MANUAL_LEVER_DURATION_MS) {
                val frame = coffee as ExtractionTelemetry
                assertEquals(MockDeviceRuntime.MANUAL_LEVER_SLOT, frame.slotOrPhase)
                assertTrue(frame.valveOpen && !frame.brewWait)
                assertTrue(frame.manualStageRaw in 0..100)
                openings += frame.manualStageRaw
            } else {
                assertTrue(coffee is IdleTelemetry)
            }
            val events = detector.observe(coffee, now, appShotInProgress = false)
            events.forEach { event ->
                when (event) {
                    is PassiveShotDetector.Event.Started -> {
                        started = true
                        assertEquals(PassiveShotDetector.Kind.MANUAL, event.kind)
                        series.begin("mock-manual", event.first.atMs, ShotHistory.MANUAL_CURVE_ID, passive = true, slot = 6)
                        series.machine(event.first.frame, event.first.atMs, snap.scaleObservation?.hundredthsGram, now)
                        series.machine(event.second.frame, event.second.atMs, snap.scaleObservation?.hundredthsGram, now)
                    }
                    is PassiveShotDetector.Event.Point -> {
                        assertEquals(PassiveShotDetector.Kind.MANUAL, detector.kind)
                        series.machine(event.value.frame, event.value.atMs, snap.scaleObservation?.hundredthsGram, now)
                    }
                    PassiveShotDetector.Event.Committed -> committed = true
                    PassiveShotDetector.Event.Ended -> ended = true
                    PassiveShotDetector.Event.Interrupted -> Unit
                }
            }
        }

        assertTrue("PassiveShotDetector must start on Mock manual lever frames", started)
        assertTrue("30s Mock manual lever shot must commit to history (>=12s)", committed)
        assertTrue("PassiveShotDetector must end cleanly after auto-stop idle tail", ended)
        assertFalse(runtime.manualLeverActive)
        // Verify realistic barista opening profile span (pre-infusion -> 85% peak -> 68% -> 42% -> 12% close)
        assertEquals(3, openings.first())
        assertEquals(85, openings.maxOrNull())
        assertTrue(openings.contains(35))
        assertTrue(openings.contains(68))
        assertTrue(openings.contains(42))
        assertTrue(openings.last() <= 15)
        // Every recorded brewing point must preserve valid leverOpeningPercent
        assertTrue(series.points.size > 100)
        assertTrue(series.points.all { it.leverOpeningPercent != null && it.leverOpeningPercent in 0..100 })
    }
}
