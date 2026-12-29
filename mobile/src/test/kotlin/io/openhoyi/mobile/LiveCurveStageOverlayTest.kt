package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.ExtractionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCurveStageOverlayTest {
    private val labels = LiveChartStageOverlay.Labels(
        bloom = "闷蒸",
        rest = "静置",
        reheat = { "调温 ${it}°C" },
        blueprintHeader = { "配方预览 · $it" },
        blueprintStages = { "${it} 段" },
        blueprintBloom = { "含 ${it}s 闷蒸" },
        targetChip = { "目标 $it" },
        nextPrefix = { "下段 $it" },
        remainingCount = { "还有 ${it} 段" },
        recipeAction = "配方 ▸",
        totalLimit = { "总量 ${it} mL 止" },
        orCond = { s, ml -> "${s}s 或 $ml" },
        honestySingle = "single-honesty",
        honestySequence = "seq-honesty",
        honestyIdle = "idle-honesty",
        honestyManual = "manual-honesty",
        modePressure = { "压力模式 · $it 段" },
        modeFlow = { "流量模式 · $it 段" },
        modeMixed = { "混合模式 · $it 段" },
        modeSequence = { "多段序列 · $it 次注水" },
        modeRaw = { "原始参数 · $it 段" },
        stageN = { "阶段 $it" },
        pourN = { "注水 $it" },
        bloomTarget = "停泵闷蒸",
        restTarget = "段间静置",
        noWeightTarget = "不限液重",
        manualTitle = "手动萃取",
        currentTag = "进行中",
        doneTag = "已完成",
    )

    private fun fourStagePressureItem(): Pair<CurveLibraryItem, CurveProfile> {
        val params = StartParameters(
            slot = 7,
            pressureLogic = true,
            variableFlowLogic = false,
            segmentCount = 4,
            temperatureC = 92,
            maximumWaterMl = 90,
            firstSegmentFlowMode = false,
            preinfusionSeconds = 5,
            target1 = 30,
            target2 = 90,
            target3 = 60,
            target4 = 30,
            firstFlowTenths = 200, // 20.0 mL
            firstDurationSeconds = 5,
            secondFlowTenths = 300, // +30.0 mL
            thirdFlowTenths = 250, // +25.0 mL
            fourthFlowTenths = 150,
        )
        val profile = CurveProfile("test-4p", "经典四段", "weight", 3600, params, 0, scaleMode = true)
        val item = CurveLibraryItem(
            id = profile.id,
            name = profile.name,
            category = "Espresso",
            details = "",
            controlProfile = profile,
        )
        return item to profile
    }

    @Test
    fun idlePreviewGeneratesBlueprintWithBloomAndStages() {
        val (item, profile) = fourStagePressureItem()
        val overlay = LiveCurveStageProjection.build(
            item = item,
            profile = profile,
            points = emptyList(),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = ExtractionState.IDLE,
            isManual = false,
            targetWeightHundredthsGram = 3600,
            beanSummary = "埃塞水洗 · 18.0 g",
            labels = labels,
        )
        assertNotNull(overlay)
        overlay!!
        assertEquals(LiveChartStageOverlay.Mode.IDLE_BLUEPRINT, overlay.mode)
        assertEquals(LiveChartStageOverlay.ActivePhase.IDLE, overlay.activePhase)
        assertEquals(5, overlay.blueprintStages.size) // #1, bloom, #2, #3, #4
        assertEquals(LiveChartStageOverlay.SegmentKind.BLOOM, overlay.blueprintStages[1].kind)
        assertEquals(ChartMetric.PRESSURE, overlay.blueprintStages[2].targetMetric)
        assertEquals(9.0f, overlay.blueprintStages[2].targetValue!!, 0.01f)
        assertTrue(overlay.observedSegments.isEmpty())
    }

    @Test
    fun singleCurveTraceUsesObservedBloomAndV1ActualForSubsequentThresholds() {
        val (item, profile) = fourStagePressureItem()
        // Stage 1 runs 0..5s and reaches only 15.0 mL (150 tenths) before entering observed bloom (bit5=0x20).
        // Bloom runs 5..10s with statusBits=0x60.
        // Stage 2 starts at 10s (water=150) and exits into Stage 3 once water > V1_actual(150) + V2(300) = 450!
        // Note: configured V1(200) + V2(300) would be 500, so water=460 proves V1_actual override works!
        val points = listOf(
            ShotPoint(0L, 10, 20, 10, 9200, 0, 0, brewing = true, statusBits = 0x40),
            ShotPoint(4_000L, 30, 22, 140, 9210, 0, 0, brewing = true, statusBits = 0x40),
            ShotPoint(5_000L, 24, 0, 150, 9210, 0, 0, brewing = false, statusBits = 0x60),
            ShotPoint(9_000L, 11, 0, 150, 9205, 50, 0, brewing = false, statusBits = 0x60),
            ShotPoint(10_000L, 65, 25, 165, 9220, 120, 40, brewing = true, statusBits = 0x40),
            ShotPoint(18_000L, 90, 24, 380, 9230, 1800, 160, brewing = true, statusBits = 0x40),
            ShotPoint(21_000L, 62, 22, 460, 9235, 2400, 150, brewing = true, statusBits = 0x40),
        )
        val overlay = LiveCurveStageProjection.build(
            item = item,
            profile = profile,
            points = points,
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = ExtractionState.RUNNING,
            isManual = false,
            targetWeightHundredthsGram = 3600,
            beanSummary = null,
            labels = labels,
        )!!
        assertEquals(LiveChartStageOverlay.Mode.LIVE_ACTIVE, overlay.mode)
        assertEquals(4, overlay.observedSegments.size) // #1, bloom, #2, #3
        assertEquals("#1", overlay.observedSegments[0].id)
        assertEquals(LiveChartStageOverlay.SegmentKind.BLOOM, overlay.observedSegments[1].kind)
        assertTrue(overlay.observedSegments[1].observedFact)
        assertEquals("5s", overlay.observedSegments[1].targetText)
        assertEquals("", overlay.observedSegments[1].subText)
        assertEquals("5s", overlay.detailRows[1].condition)
        assertEquals(5_000L, overlay.observedSegments[1].startMs)
        assertEquals("#2", overlay.observedSegments[2].id)
        assertEquals(10_000L, overlay.observedSegments[2].startMs)
        assertEquals("#3", overlay.observedSegments[3].id)
        assertTrue(overlay.observedSegments[3].active)
        assertEquals(21_000L, overlay.observedSegments[3].startMs)
        assertEquals(2, overlay.activeStageIndex)
        assertEquals(listOf("#4"), overlay.upcomingStages.map { it.id })
    }

    @Test
    fun activeBloomSegmentShowsDurationWithoutMeasuredTag() {
        val (item, profile) = fourStagePressureItem()
        val points = listOf(
            ShotPoint(0L, 10, 20, 10, 9200, 0, 0, brewing = true, statusBits = 0x40),
            ShotPoint(5_000L, 24, 0, 150, 9210, 0, 0, brewing = false, statusBits = 0x60),
            ShotPoint(7_000L, 15, 0, 150, 9208, 20, 0, brewing = false, statusBits = 0x60),
        )
        val overlay = LiveCurveStageProjection.build(
            item = item,
            profile = profile,
            points = points,
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = ExtractionState.RUNNING,
            isManual = false,
            targetWeightHundredthsGram = 3600,
            beanSummary = null,
            labels = labels,
        )!!
        assertEquals(LiveChartStageOverlay.ActivePhase.BLOOM, overlay.activePhase)
        val bloomSeg = overlay.observedSegments.last()
        assertEquals(LiveChartStageOverlay.SegmentKind.BLOOM, bloomSeg.kind)
        assertTrue(bloomSeg.active)
        assertTrue(bloomSeg.observedFact)
        assertEquals("闷蒸", bloomSeg.id)
        assertEquals("2/5s", bloomSeg.targetText)
        assertEquals("", bloomSeg.subText)
        assertEquals("5s", overlay.detailRows[1].condition)
    }

    @Test
    fun mixedCurveMapsStage1PressureAndLaterStagesFlow() {
        val params = StartParameters(
            slot = 7,
            pressureLogic = false,
            variableFlowLogic = true,
            segmentCount = 3,
            temperatureC = 93,
            maximumWaterMl = 80,
            firstSegmentFlowMode = false,
            preinfusionSeconds = 0,
            target1 = 25, // 2.5 bar
            target2 = 35, // 3.5 mL/s
            target3 = 20, // 2.0 mL/s
            target4 = 0,
            firstFlowTenths = 150,
            firstDurationSeconds = 5,
            secondFlowTenths = 350,
            thirdFlowTenths = 300,
            fourthFlowTenths = 0,
        )
        val profile = CurveProfile("mixed-1", "混合曲线", "weight", 4000, params, 0, scaleMode = true)
        val item = CurveLibraryItem(profile.id, profile.name, "Espresso", "", controlProfile = profile)

        val overlay = LiveCurveStageProjection.build(
            item = item,
            profile = profile,
            points = emptyList(),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = ExtractionState.IDLE,
            isManual = false,
            targetWeightHundredthsGram = 4000,
            beanSummary = null,
            labels = labels,
        )!!
        assertEquals(ChartMetric.PRESSURE, overlay.blueprintStages[0].targetMetric)
        assertEquals(ChartMetric.WATER_FLOW, overlay.blueprintStages[1].targetMetric)
        assertEquals(ChartMetric.WATER_FLOW, overlay.blueprintStages[2].targetMetric)
    }

    @Test
    fun manualShotHasNoSyntheticRecipeStages() {
        val overlay = LiveCurveStageProjection.build(
            item = null,
            profile = null,
            points = listOf(ShotPoint(0L, 90, 20, 10, 9200, 0, 0, brewing = true, statusBits = 0x40)),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = ExtractionState.RUNNING,
            isManual = true,
            targetWeightHundredthsGram = null,
            beanSummary = null,
            labels = labels,
        )!!
        assertEquals(LiveChartStageOverlay.Mode.MANUAL, overlay.mode)
        assertTrue(overlay.observedSegments.isEmpty())
        assertTrue(overlay.blueprintStages.isEmpty())
        assertEquals("manual-honesty", overlay.honestyNote)
    }

    @Test
    fun mockRuntimeWithParametersSimulatesBloomAndStages() {
        val (_, profile) = fourStagePressureItem()
        val runtime = MockDeviceRuntime { "" }
        runtime.start(1000L, 7, profile.parameters)
        var sawBloom = false
        var maxWater = 0
        var sawHighPressure = false
        for (ms in 0L..28_000L step 250L) {
            val frame = runtime.sample(1000L + ms).coffee as? ExtractionTelemetry ?: break
            if (frame.brewWait) sawBloom = true
            if (frame.pressureTenthsBar >= 80) sawHighPressure = true
            if (frame.totalWaterTenthsMl > maxWater) maxWater = frame.totalWaterTenthsMl
        }
        assertTrue("Expected mock single curve to emit observed bloom bit5", sawBloom)
        assertTrue("Expected mock single curve to reach stage 2 target pressure", sawHighPressure)
        assertTrue("Expected mock single curve water to progress past stage 2", maxWater > 450)
        assertFalse(runtime.preheatActive)
    }

    @Test
    fun stageRecipeOverlayPreferenceDefaultsOff() {
        assertEquals(false, LiveStageRecipePreference.DEFAULT)
        assertEquals(FixedChartAxes.PREFERENCES, LiveStageRecipePreference.PREFERENCES)
        assertEquals("stage_recipe_overlay", LiveStageRecipePreference.KEY)
    }

    @Test
    fun idleBlueprintLayoutFloorsNarrowSegmentsAndAlignsAxes() {
        val stages = listOf(
            LiveChartStageOverlay.BlueprintStage("#1", ChartMetric.PRESSURE, 5f, "5.0 bar", "5s 或 30mL", LiveChartStageOverlay.SegmentKind.STAGE, 300f),
            LiveChartStageOverlay.BlueprintStage("闷蒸", null, null, "10s", "闷蒸", LiveChartStageOverlay.SegmentKind.BLOOM, 220f),
            LiveChartStageOverlay.BlueprintStage("#2", ChartMetric.PRESSURE, 9f, "9.0 bar", "+45mL", LiveChartStageOverlay.SegmentKind.STAGE, 450f),
            LiveChartStageOverlay.BlueprintStage("#3", ChartMetric.PRESSURE, 6f, "6.0 bar", "总量 80 mL 止", LiveChartStageOverlay.SegmentKind.STAGE, 100f),
        )
        val shares = IdleBlueprintLayout.normalizedShares(stages)
        assertEquals(4, shares.size)
        assertEquals(1f, shares.sum(), 1e-4f)
        // Narrow 5 mL tail stage (#3) stays well above 13% instead of collapsing to 9.3%
        assertTrue("Expected narrow tail stage share >= 0.14f, got ${shares[3]}", shares[3] >= 0.14f)
        // Main stage (#2) remains widest
        assertTrue(shares[2] > shares[0] && shares[0] > shares[3])

        val pAxis = IdleBlueprintLayout.pressureAxis(stages)!!
        assertEquals(ChartRange(0f, 10f), pAxis.range)
        assertEquals(2f, pAxis.step, 1e-4f)
        assertNull(IdleBlueprintLayout.flowAxis(stages))

        val flowStages = listOf(
            LiveChartStageOverlay.BlueprintStage("#1", ChartMetric.WATER_FLOW, 4f, "4.0 mL/s", "45mL · 93°C", LiveChartStageOverlay.SegmentKind.STAGE, 45f),
        )
        val fAxis = IdleBlueprintLayout.flowAxis(flowStages)!!
        assertEquals(ChartRange(0f, 5f), fAxis.range)
        assertEquals(1f, fAxis.step, 1e-4f)
    }
}
