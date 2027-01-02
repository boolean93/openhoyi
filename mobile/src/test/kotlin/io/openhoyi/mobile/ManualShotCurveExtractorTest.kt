package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class ManualShotCurveExtractorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * Synthesizes a realistic manual lever espresso shot with:
     * - Leading idle non-brewing wait (2s)
     * - Phase 1 (0–5s): low-pressure preinfusion (~1.0 bar, 2.6 mL/s, lever 30%, no yield yet)
     * - Phase 2 (5–11s): zero-flow bloom pause (0.0–0.1 mL/s, lever 0%, pressure decaying 1.1->0.7 bar)
     * - Phase 3 (11–21s): main extraction (~8.8–9.0 bar, 2.1 mL/s, lever 95%, yield 0.8g -> 24g)
     * - Phase 4 (21–31s): gentle pressure taper (6.2 -> 4.2 bar, 1.7 mL/s, lever 60% -> 45%, yield 24g -> 38g)
     * - Trailing non-brewing depressurization tail (2s)
     */
    private fun syntheticManualShot(
        withScale: Boolean = true,
        compensationTenthsC: Int? = 20, // +2.0°C compensation -> raw 95.0°C displays as 93.0°C
        pumpNoiseTenthsBar: Int = 0,
    ): List<ShotPoint> {
        val points = mutableListOf<ShotPoint>()
        // Leading non-brewing idle wait (must be trimmed)
        for (sec in 0..3) {
            points += ShotPoint(
                elapsedMs = sec * 500L,
                pressureTenthsBar = 0,
                machineFlowTenthsMlPerSecond = 0,
                waterTenthsMl = 0,
                temperatureHundredthsC = 9500,
                weightHundredthsGram = if (withScale) 0 else null,
                scaleFlowHundredths = if (withScale) 0 else null,
                brewing = false,
                statusBits = 0x00,
                beverageHundredthsGram = if (withScale) 0 else null,
                beverageSource = if (withScale) BeverageWeightSource.CONFIRMED else null,
                beverageSegmentId = if (withScale) 0 else null,
                brewCompensationTenthsC = compensationTenthsC,
                leverOpeningPercent = 0,
            )
        }

        val originMs = 2_000L
        var cumWaterTenths = 0.0
        var cumWeightHg = 0.0
        // Sample every 500ms over 32s active brewing = 65 active points
        for (step in 0..64) {
            val relMs = step * 500L
            val t = relMs / 1000.0
            val noise = if (pumpNoiseTenthsBar == 0) 0 else {
                // Alternating spikes simulating harsh rotary/vibration pump pulsation
                when (step % 5) {
                    0 -> pumpNoiseTenthsBar
                    1 -> -pumpNoiseTenthsBar
                    2 -> pumpNoiseTenthsBar / 2
                    3 -> -pumpNoiseTenthsBar / 2
                    else -> 0
                }
            }
            val pressure: Int
            val flow: Int
            val lever: Int
            val weightRateHgPerHalfSec: Double
            when {
                t < 5.0 -> {
                    // Low-pressure wet preinfusion (< 1.5 bar)
                    pressure = (10 + noise / 4).coerceAtLeast(2)
                    flow = 26
                    lever = 30
                    weightRateHgPerHalfSec = 0.0
                }
                t < 11.0 -> {
                    // Bloom pause: lever 0%, flow 0.0 mL/s, pressure naturally decaying
                    pressure = (11 - ((t - 5.0) * 0.7).roundToInt()).coerceAtLeast(5)
                    flow = if (step % 7 == 0) 1 else 0
                    lever = 0
                    weightRateHgPerHalfSec = 0.0
                }
                t < 21.0 -> {
                    // Main extraction at 9.0 bar with slight puck resistance fade (9.0 -> 8.6)
                    val base = (90 - ((t - 11.0) * 0.4).roundToInt())
                    pressure = (base + noise).coerceIn(10, 120)
                    flow = 21
                    lever = 95
                    weightRateHgPerHalfSec = 115.0 // ~23g over 10s
                }
                t < 26.5 -> {
                    // Mid taper: lever pulled back to 65%, pressure ~6.4 bar
                    pressure = (64 + noise).coerceIn(10, 120)
                    flow = 18
                    lever = 65
                    weightRateHgPerHalfSec = 82.0 // ~9g over 5.5s
                }
                else -> {
                    // Soft tail: lever pulled back to 45%, pressure ~4.4 -> 3.8 bar
                    val base = (44 - ((t - 26.5) * 1.0).roundToInt())
                    pressure = (base + noise).coerceIn(10, 120)
                    flow = 15
                    lever = 45
                    weightRateHgPerHalfSec = 55.0 // ~6g over 5.5s -> total ~38g
                }
            }
            cumWaterTenths += flow * 0.5
            cumWeightHg += weightRateHgPerHalfSec
            val netHg = cumWeightHg.roundToInt()
            points += ShotPoint(
                elapsedMs = originMs + relMs,
                pressureTenthsBar = pressure,
                machineFlowTenthsMlPerSecond = flow,
                waterTenthsMl = cumWaterTenths.roundToInt(),
                temperatureHundredthsC = 9500 + (step % 3 - 1) * 10, // median 95.0°C -> compensated 93°C
                weightHundredthsGram = if (withScale) netHg + 12000 else null,
                scaleFlowHundredths = if (withScale) (weightRateHgPerHalfSec * 2).roundToInt() else null,
                brewing = true,
                statusBits = 0x20,
                beverageHundredthsGram = if (withScale) netHg else null,
                beverageSource = if (withScale) BeverageWeightSource.CONFIRMED else null,
                beverageSegmentId = if (withScale) 0 else null,
                brewCompensationTenthsC = compensationTenthsC,
                leverOpeningPercent = lever,
            )
        }

        // Trailing non-brewing depressurization tail (must be trimmed)
        val tailBase = originMs + 65 * 500L
        for (i in 1..4) {
            points += ShotPoint(
                elapsedMs = tailBase + i * 500L,
                pressureTenthsBar = (10 - i * 2).coerceAtLeast(0),
                machineFlowTenthsMlPerSecond = 0,
                waterTenthsMl = cumWaterTenths.roundToInt(),
                temperatureHundredthsC = 9500,
                weightHundredthsGram = if (withScale) cumWeightHg.roundToInt() + 12000 else null,
                scaleFlowHundredths = if (withScale) 0 else null,
                brewing = false,
                statusBits = 0x00,
                beverageHundredthsGram = if (withScale) cumWeightHg.roundToInt() else null,
                beverageSource = if (withScale) BeverageWeightSource.CONFIRMED else null,
                beverageSegmentId = if (withScale) 0 else null,
                brewCompensationTenthsC = compensationTenthsC,
                leverOpeningPercent = 0,
            )
        }
        return points
    }

    private fun entry(
        id: String = "shot-001",
        curveId: String = ShotHistory.MANUAL_CURVE_ID,
        status: ShotHistory.Status = ShotHistory.Status.ENDED,
        startedAtMs: Long = 1_760_000_000_000L,
    ) = ShotHistory.Entry(
        id = id,
        curveId = curveId,
        startedAtMs = startedAtMs,
        endedAtMs = if (status == ShotHistory.Status.ENDED) startedAtMs + 34_000L else null,
        elapsedMs = if (status == ShotHistory.Status.ENDED) 34_000L else null,
        status = status,
        reason = if (status == ShotHistory.Status.ENDED) "手动结束" else null,
        weightHundredthsGram = 3800,
        slot = if (curveId == ShotHistory.MANUAL_CURVE_ID) 6 else 7,
    )

    @Test
    fun extractsScaleBackedManualShotAcrossAllThreeGranularitiesWithValidMonotonicWeights() {
        val points = syntheticManualShot(withScale = true, compensationTenthsC = 20)
        val shotEntry = entry()

        val simple = ManualShotCurveExtractor.extract(shotEntry, points, ExtractionGranularity.SIMPLE, beanName = "耶加雪菲")
        val standard = ManualShotCurveExtractor.extract(shotEntry, points, ExtractionGranularity.STANDARD, beanName = "耶加雪菲")
        val detailed = ManualShotCurveExtractor.extract(shotEntry, points, ExtractionGranularity.DETAILED, beanName = "耶加雪菲")

        assertNotNull(simple)
        assertNotNull(standard)
        assertNotNull(detailed)
        simple!!; standard!!; detailed!!

        // Stage count bands: SIMPLE 3-4, STANDARD 4-6, DETAILED 6-8
        assertTrue("SIMPLE stage count ${simple.profile.stages.size}", simple.profile.stages.size in 3..4)
        assertTrue("STANDARD stage count ${standard.profile.stages.size}", standard.profile.stages.size in 4..6)
        assertTrue("DETAILED stage count ${detailed.profile.stages.size}", detailed.profile.stages.size in 6..8)
        assertTrue(simple.profile.stages.size <= standard.profile.stages.size)
        assertTrue(standard.profile.stages.size <= detailed.profile.stages.size)

        // Compensated temperature: raw 95.0°C - 2.0°C = 93°C
        assertEquals(93, standard.temperatureC)
        assertFalse(standard.extractedWithoutScale)
        assertEquals("手拨提取 · 耶加雪菲", standard.suggestedName)

        // Standard profile detects low-pressure FLOW preinfusion, BLOOM (TIME), high-pressure main, and taper
        val stages = standard.profile.stages
        assertEquals(AdvancedCurveProfile.StageAction.FLOW, stages.first().action)
        assertTrue("Expected bloom stage", stages.any {
            it.action == AdvancedCurveProfile.StageAction.BLOOM &&
                it.exitType == AdvancedCurveProfile.ExitConditionType.TIME
        })
        assertTrue("Expected ~9 bar main pressure stage", stages.any {
            it.action == AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT && it.targetTenths in 82..95
        })
        assertTrue("Expected tapered lower pressure stage", stages.any {
            it.action == AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT && it.targetTenths in 35..70
        })

        // Weight-first exits strictly increasing by >= 0.5g (50 hg), final stage lands near actual 38g
        val weightStages = stages.filter { it.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT }
        assertTrue("Expected weight exit stages", weightStages.size >= 2)
        assertEquals(AdvancedCurveProfile.ExitConditionType.WEIGHT, stages.last().exitType)
        assertTrue("Final target weight near 38g: ${stages.last().exitValue}", stages.last().exitValue in 3600..4000)
        weightStages.zipWithNext().forEach { (a, b) ->
            assertTrue("Expected >= 0.5g step: ${a.exitValue} -> ${b.exitValue}", b.exitValue - a.exitValue >= 50)
        }
        // Every weight stage carries explicit safety guardrails and total budget <= 500 mL
        weightStages.forEach { st ->
            assertNotNull(st.safetyTimeoutSeconds)
            assertNotNull(st.safetyWaterMl)
        }
        listOf(simple, standard, detailed).forEach { res ->
            res.profile.validate()
            val totalBudget = res.profile.stages.indices.sumOf { res.profile.effectiveSafetyWaterMl(it) }
            assertTrue("Total safety water budget $totalBudget exceeds 500 mL", totalBudget <= 500)
            assertEquals(res.profile.stages.size, res.stageEndMs.size)
            assertEquals(res.profile.stages.size, res.overlayTrace.stageEndMs.size)
            assertTrue(res.overlayTrace.samples.size >= 15)
        }
    }

    @Test
    fun extractsScaleLessManualShotWithTimeAndWaterFallbackAndSetsFlag() {
        val points = syntheticManualShot(withScale = false)
        val result = ManualShotCurveExtractor.extract(
            entry = entry(),
            points = points,
            granularity = ExtractionGranularity.STANDARD,
            beanName = null,
            namePrefix = "Manual Extract",
        )
        assertNotNull(result)
        result!!
        assertTrue(result.extractedWithoutScale)
        assertFalse(result.profile.requiresScale)
        assertTrue(result.profile.stages.none { it.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT })
        assertTrue(result.profile.stages.any { it.exitType == AdvancedCurveProfile.ExitConditionType.TIME })
        assertTrue(result.profile.stages.any { it.exitType == AdvancedCurveProfile.ExitConditionType.WATER })
        result.profile.validate()

        val expectedStamp = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(entry().startedAtMs))
        assertEquals("Manual Extract · $expectedStamp", result.suggestedName)
    }

    @Test
    fun rejectsShortRinseSparseSamplesAndNonEndedShots() {
        // 1. Short rinse: 5 seconds (< 8s) even with 20 points
        val shortRinse = (0 until 20).map { i ->
            ShotPoint(
                elapsedMs = i * 250L,
                pressureTenthsBar = 30,
                machineFlowTenthsMlPerSecond = 25,
                waterTenthsMl = i * 10,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = null,
                brewing = true,
            )
        }
        assertFalse(ShotCurveActionEligibility.isEligibleManualShot(entry(), shortRinse))
        assertNull(ManualShotCurveExtractor.extract(entry(), shortRinse))

        // 2. Sparse samples: 12 points (< 15) even over 20 seconds
        val sparse = (0 until 12).map { i ->
            ShotPoint(
                elapsedMs = i * 2_000L,
                pressureTenthsBar = 90,
                machineFlowTenthsMlPerSecond = 20,
                waterTenthsMl = i * 40,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = i * 300,
                brewing = true,
                beverageHundredthsGram = i * 300,
                beverageSource = BeverageWeightSource.CONFIRMED,
                beverageSegmentId = 0,
            )
        }
        assertFalse(ShotCurveActionEligibility.isEligibleManualShot(entry(), sparse))
        assertNull(ManualShotCurveExtractor.extract(entry(), sparse))

        // 3. Non-ENDED abnormal shots (UNKNOWN / RUNNING / NOT_STARTED)
        val goodPoints = syntheticManualShot(withScale = true)
        listOf(
            ShotHistory.Status.UNKNOWN,
            ShotHistory.Status.RUNNING,
            ShotHistory.Status.NOT_STARTED,
            ShotHistory.Status.STOP_REQUESTED,
        ).forEach { badStatus ->
            val badEntry = entry(status = badStatus)
            assertFalse(ShotCurveActionEligibility.isEligibleManualShot(badEntry, goodPoints))
            assertNull(ManualShotCurveExtractor.extract(badEntry, goodPoints))
        }
    }

    @Test
    fun denoisesHeavyPumpPulsationWithoutSawtoothFragmentation() {
        // Inject +/- 1.8 bar (18 tenths) alternating pulsation spikes across the whole shot
        val noisyPoints = syntheticManualShot(withScale = true, pumpNoiseTenthsBar = 18)
        val result = ManualShotCurveExtractor.extract(entry(), noisyPoints, ExtractionGranularity.STANDARD)
        assertNotNull(result)
        result!!
        assertTrue("Noisy shot should still converge cleanly to 4-6 stages, got ${result.profile.stages.size}",
            result.profile.stages.size in 4..6)
        result.profile.validate()
        // Main extraction stage should still sit solidly near ~8.8 bar despite +/- 1.8 bar spikes
        val mainStages = result.profile.stages.filter { it.action == AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT }
        assertTrue(mainStages.any { it.targetTenths in 80..96 })
        // No alternating high-low-high sawtooth spikes
        for (i in 1 until mainStages.lastIndex) {
            val prev = mainStages[i - 1].targetTenths
            val cur = mainStages[i].targetTenths
            val next = mainStages[i + 1].targetTenths
            val sawtooth = (cur - prev > 20 && cur - next > 20) || (prev - cur > 20 && next - cur > 20)
            assertFalse("Unexpected sawtooth oscillation in $mainStages", sawtooth)
        }
    }

    @Test
    fun roundTripsThroughShotSamplesStoreAndCustomCurveStoreSerialization() {
        val sampleDir = tempFolder.newFolder("samples")
        val sampleStore = ShotSamplesStore(sampleDir)
        val rawPoints = syntheticManualShot(withScale = true, compensationTenthsC = 20)
        sampleStore.save("manual-001", rawPoints)

        // Reload from samples-*.tsv + beverage-samples-*.tsv + compensation-samples-*.tsv
        val loaded = sampleStore.load("manual-001")
        val extracted = ManualShotCurveExtractor.extract(
            entry = entry(id = "manual-001"),
            points = loaded,
            granularity = ExtractionGranularity.STANDARD,
            beanName = "瑰夏",
        )
        assertNotNull(extracted)
        extracted!!
        assertEquals(93, extracted.temperatureC)
        assertFalse(extracted.extractedWithoutScale)

        // Encode -> Decode -> Persist in CustomCurveStore
        val draftDoc = extracted.toDraftDocument()
        val encoded = draftDoc.encode()
        val decoded = CustomCurveDocument.decode(encoded)
        assertEquals(draftDoc, decoded)

        var storedJson: String? = null
        val storage = object : CustomCurveStore.Storage {
            override fun read(): String? = storedJson
            override fun write(value: String) { storedJson = value }
        }
        val curveStore = CustomCurveStore(storage)
        curveStore.save(decoded)
        val reloadedDoc = CustomCurveStore(storage).find(decoded.id)
        assertEquals(decoded, reloadedDoc)
        assertTrue(reloadedDoc!!.isAdvancedMode)

        // Verify share codec export/import compatibility without modifying CurveShareCodec
        val sharePayload = CurveShareCodec.encodePayload(decoded)
        val importedDoc = CurveShareCodec.decodePayload(sharePayload)
        assertEquals(decoded.temperatureC, importedDoc.temperatureC)
        assertEquals(decoded.advancedProfile, importedDoc.advancedProfile)
    }

    @Test
    fun resolvesHistoryTuneEligibilityAndPresetVsCustomSavePolicy() {
        val presetSpec = AdvancedCurveCatalog.templates().first()
        val presetDoc = AdvancedCurveCatalog.toDocument(presetSpec, "Classic 9to6")
        val presetItem = CurveLibraryItem(presetDoc.id, presetDoc.name, "中烘", "", null, customDocument = presetDoc)

        val customAdvId = CustomCurveDocument.newId()
        val customAdvDoc = presetDoc.copy(id = customAdvId, name = "My Custom Adv")
        val customAdvItem = CurveLibraryItem(customAdvDoc.id, customAdvDoc.name, "中烘", "", null, customDocument = customAdvDoc)

        val tradId = CustomCurveDocument.newId()
        val tradDoc = CustomCurveDocument(
            id = tradId,
            name = "Legacy 4-stage",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)),
        )
        val tradItem = CurveLibraryItem(tradDoc.id, tradDoc.name, "中烘", "", null, customDocument = tradDoc)

        val catalog = mapOf(
            presetItem.id to presetItem,
            customAdvItem.id to customAdvItem,
            tradItem.id to tradItem,
        )
        val points = syntheticManualShot(withScale = true)

        assertEquals(
            HistoryCurveActionKind.EXTRACT_MANUAL,
            ShotCurveActionEligibility.resolve(entry(curveId = ShotHistory.MANUAL_CURVE_ID), points, catalog::get),
        )
        assertEquals(
            HistoryCurveActionKind.TUNE_ADVANCED,
            ShotCurveActionEligibility.resolve(entry(curveId = presetItem.id), points, catalog::get),
        )
        assertEquals(
            HistoryCurveActionKind.TUNE_ADVANCED,
            ShotCurveActionEligibility.resolve(entry(curveId = customAdvItem.id), points, catalog::get),
        )
        assertEquals(
            HistoryCurveActionKind.NONE,
            ShotCurveActionEligibility.resolve(entry(curveId = tradItem.id), points, catalog::get),
        )
        assertEquals(
            HistoryCurveActionKind.NONE,
            ShotCurveActionEligibility.resolve(entry(curveId = customAdvItem.id, status = ShotHistory.Status.UNKNOWN), points, catalog::get),
        )
        assertEquals(
            HistoryCurveActionKind.NONE,
            ShotCurveActionEligibility.resolve(entry(curveId = customAdvItem.id), emptyList(), catalog::get),
        )

        // Built-in preset defaults to Save as Copy; custom advanced curve retains original ID for overwrite
        val freshDraft = CustomCurveDocument.newId()
        val presetTarget = ShotCurveTunePolicy.resolveSaveTarget(presetItem.id, freshDraft)
        assertTrue(presetTarget.saveAsCopyByDefault)
        assertTrue(presetTarget.preservesOriginalPreset)
        assertFalse(presetTarget.isLocalOverwriteCapable)
        assertEquals(freshDraft, presetTarget.effectiveDraftId)

        val customTarget = ShotCurveTunePolicy.resolveSaveTarget(customAdvItem.id, freshDraft)
        assertFalse(customTarget.saveAsCopyByDefault)
        assertFalse(customTarget.preservesOriginalPreset)
        assertTrue(customTarget.isLocalOverwriteCapable)
        assertEquals(customAdvItem.id, customTarget.effectiveDraftId)
    }

    @Test
    fun granularityBarCollapsesPermanentlyOnManualEditWhileKeepingOverlayToggleAlive() {
        var state = ManualExtractEditorOverlayState(
            isManualExtractMode = true,
            hasOverlayTrace = true,
            granularity = ExtractionGranularity.STANDARD,
            extractedWithoutScale = true,
        )
        assertTrue(state.showGranularityBar)
        assertTrue(state.showOverlayToggle)
        assertTrue(state.showActualOverlay)
        assertTrue(state.showNoScaleNotice)

        // Switching granularity works before manual edits
        state = state.onSelectGranularity(ExtractionGranularity.DETAILED)
        assertEquals(ExtractionGranularity.DETAILED, state.granularity)
        assertTrue(state.showGranularityBar)

        // Any manual edit collapses the 3-level bar permanently (anti-overwrite hard rule)
        state = state.onUserManualEdit()
        assertFalse(state.showGranularityBar)
        val ignored = state.onSelectGranularity(ExtractionGranularity.SIMPLE)
        assertEquals(ExtractionGranularity.DETAILED, ignored.granularity)

        // Top-right actual overlay toggle remains fully functional after manual edit
        assertTrue(state.showOverlayToggle)
        state = state.onToggleActualOverlay()
        assertFalse(state.showActualOverlay)
        state = state.onToggleActualOverlay()
        assertTrue(state.showActualOverlay)

        // Scale-less notice dismisses cleanly
        state = state.onDismissNoScaleNotice()
        assertFalse(state.showNoScaleNotice)

        // History tune mode never shows granularity bar or scale-less notice, only overlay toggle
        val tuneState = ManualExtractEditorOverlayState(
            isManualExtractMode = false,
            hasOverlayTrace = true,
            extractedWithoutScale = false,
        )
        assertFalse(tuneState.showGranularityBar)
        assertFalse(tuneState.showNoScaleNotice)
        assertTrue(tuneState.showOverlayToggle)
        assertTrue(tuneState.showActualOverlay)
    }

    @Test
    fun overlayAxisMapperAlignsPiecewiseWithStagesAndFallsBackSmoothlyAfterStageCountChanges() {
        val trace = ActualShotOverlayTrace(
            samples = listOf(
                ActualShotOverlayTrace.Sample(0L, 1.0f, 2.5f),
                ActualShotOverlayTrace.Sample(5_000L, 2.0f, 2.0f),
                ActualShotOverlayTrace.Sample(15_000L, 9.0f, 2.1f),
                ActualShotOverlayTrace.Sample(30_000L, 5.0f, 1.6f),
            ),
            totalElapsedMs = 30_000L,
            hasFlowData = true,
            stageEndMs = listOf(5_000L, 15_000L, 30_000L),
        )
        val lefts = floatArrayOf(100f, 200f, 300f)
        val rights = floatArrayOf(200f, 300f, 400f)

        // Exact piecewise stage alignment
        assertEquals(100f, ActualOverlayAxisMapper.mapSampleX(0L, trace, lefts, rights, 100f, 400f), 0.01f)
        assertEquals(200f, ActualOverlayAxisMapper.mapSampleX(5_000L, trace, lefts, rights, 100f, 400f), 0.01f)
        assertEquals(250f, ActualOverlayAxisMapper.mapSampleX(10_000L, trace, lefts, rights, 100f, 400f), 0.01f)
        assertEquals(300f, ActualOverlayAxisMapper.mapSampleX(15_000L, trace, lefts, rights, 100f, 400f), 0.01f)
        assertEquals(400f, ActualOverlayAxisMapper.mapSampleX(30_000L, trace, lefts, rights, 100f, 400f), 0.01f)

        // After user adds a 4th stage, stageEndMs size differs -> smooth linear elapsed-time fallback
        val lefts4 = floatArrayOf(100f, 175f, 250f, 325f)
        val rights4 = floatArrayOf(175f, 250f, 325f, 400f)
        assertEquals(250f, ActualOverlayAxisMapper.mapSampleX(15_000L, trace, lefts4, rights4, 100f, 400f), 0.01f)
    }
}
