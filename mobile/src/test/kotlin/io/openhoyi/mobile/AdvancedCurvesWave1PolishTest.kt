package io.openhoyi.mobile

import io.openhoyi.protocol.HotSwitchFrameBuilder
import io.openhoyi.protocol.HotSwitchStageMode
import io.openhoyi.session.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedCurvesWave1PolishTest {
    private fun sixStageMixedProfile(): AdvancedCurveProfile = AdvancedCurveProfile(
        stages = listOf(
            AdvancedCurveProfile.Stage("Wet", AdvancedCurveProfile.StageAction.FLOW, 30, AdvancedCurveProfile.ExitConditionType.WATER, 200),
            AdvancedCurveProfile.Stage("Bloom", AdvancedCurveProfile.StageAction.BLOOM, 0, AdvancedCurveProfile.ExitConditionType.TIME, 18),
            AdvancedCurveProfile.Stage("Drop", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 30, AdvancedCurveProfile.ExitConditionType.WEIGHT, 150),
            AdvancedCurveProfile.Stage("Main", AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW, 90, AdvancedCurveProfile.ExitConditionType.WEIGHT, 2200),
            AdvancedCurveProfile.Stage("Taper", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.WEIGHT, 3200),
            AdvancedCurveProfile.Stage("Tail", AdvancedCurveProfile.StageAction.FLOW, 15, AdvancedCurveProfile.ExitConditionType.WEIGHT, 4000, safetyTimeoutSeconds = 40, safetyWaterMl = 55),
        ),
        compensationHundredthsGram = 150,
    )

    private fun advancedItem(profile: AdvancedCurveProfile, name: String = "Six Stage"): CurveLibraryItem {
        val doc = CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = name,
            temperatureC = 94,
            targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = profile.legacySummaryStages(),
            totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
            configuration = null,
            category = "浅烘",
            advancedProfile = profile,
        ).also { it.validate() }
        return CurveLibraryItem(doc.id, doc.name, "浅烘", "", null, customDocument = doc)
    }

    @Test
    fun homeRecipePresentationReadsRealAdvancedStageCountAndMixedMode() {
        val mixedItem = advancedItem(sixStageMixedProfile())
        val pres = HomeRecipePresentation.from(mixedItem)
        assertEquals(94, pres.temperatureC)
        assertEquals(4000, pres.weightHundredthsGram)
        assertEquals(6, pres.stages)
        assertTrue(pres.mixedMode)
        assertTrue(pres.isAdvanced)

        val pureFlowProfile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage("Wet", AdvancedCurveProfile.StageAction.FLOW, 30, AdvancedCurveProfile.ExitConditionType.WATER, 200),
                AdvancedCurveProfile.Stage("Bloom", AdvancedCurveProfile.StageAction.BLOOM, 0, AdvancedCurveProfile.ExitConditionType.TIME, 15),
                AdvancedCurveProfile.Stage("Brew", AdvancedCurveProfile.StageAction.FLOW, 22, AdvancedCurveProfile.ExitConditionType.WEIGHT, 3600),
            ),
        )
        val flowPres = HomeRecipePresentation.from(advancedItem(pureFlowProfile))
        assertEquals(3, flowPres.stages)
        assertEquals(false, flowPres.pressureMode)
        assertFalse(flowPres.mixedMode)
        assertTrue(flowPres.isAdvanced)
    }

    @Test
    fun curveDetailsTextRendersAllSixAdvancedStagesAndCompensation() {
        val item = advancedItem(sixStageMixedProfile())
        val resolver = CurveDetailsText { id, args ->
            when (id) {
                R.string.curve_parameters_basics -> "BASICS"
                R.string.curve_parameters_stages -> "STAGES"
                R.string.curve_parameters_advanced -> "ADVANCED"
                R.string.advanced_mode_badge_full -> "Advanced · Weight-First"
                R.string.curve_parameters_category -> "Category: ${args[0]}"
                R.string.curve_parameters_temperature -> "${args[0]} °C"
                R.string.curve_plan_total_limit -> "Limit ${args[0]} mL"
                R.string.curve_parameters_weight -> "Target ${args[0]}"
                R.string.advanced_action_pressure_const -> "Const"
                R.string.advanced_action_pressure_follow -> "Follow"
                R.string.advanced_action_flow -> "Flow"
                R.string.advanced_action_bloom -> "Bloom"
                R.string.advanced_exit_weight_cut -> "Cut at ${args[0]}"
                R.string.advanced_exit_weight_stop -> "Stop at ${args[0]}"
                R.string.advanced_exit_time_cut -> "Hold ${args[0]}s"
                R.string.advanced_exit_water_cut -> "Pour ${args[0]}"
                R.string.advanced_safety_summary_inline -> "Guard ${args[0]}s/${args[1]}mL"
                R.string.advanced_details_stage_line -> "S${args[0]}${args[1]}: ${args[2]} · ${args[3]}${args[4]}"
                R.string.advanced_details_compensation -> "Comp ${args[0]} g"
                R.string.advanced_details_scale_required -> "Scale required"
                R.string.advanced_app_only_desc -> "App only"
                else -> id.toString()
            }
        }
        val rendered = resolver.render(item, factoryProofAvailable = true)
        assertTrue(rendered.contains("S1 (Wet): Flow 3 mL/s · Pour 20 mL"))
        assertTrue(rendered.contains("S2 (Bloom): Bloom · Hold 18s"))
        assertTrue(rendered.contains("S6 (Tail): Flow 1.5 mL/s · Stop at 40 g · Guard 40s/55mL"))
        assertTrue(rendered.contains("Comp 1.5 g"))
        assertTrue(rendered.contains("Scale required"))
    }

    @Test
    fun analyticsNormalizesStageCompleteAsAutoWaterInsteadOfOther() {
        assertEquals("auto_water", OpenHoyiAnalyticsPolicy.normalizeStopReason(StopReason.STAGE_COMPLETE.name))
        assertEquals("auto_water", OpenHoyiAnalyticsPolicy.normalizeStopReason("曲线阶段完成"))
        assertEquals("auto_weight", OpenHoyiAnalyticsPolicy.normalizeStopReason(StopReason.TARGET_WEIGHT.name))
    }

    @Test
    fun csvAppendsExtendedColumnsOnlyWhenPresentAndKeepsFirstSixColumnsIntact() {
        val points = listOf(
            ShotPoint(
                elapsedMs = 1000L,
                pressureTenthsBar = 30,
                machineFlowTenthsMlPerSecond = 20,
                waterTenthsMl = 50,
                temperatureHundredthsC = 9300,
                weightHundredthsGram = 100,
                scaleFlowHundredths = 50,
                brewing = true,
                beverageHundredthsGram = 80,
                beverageSource = BeverageWeightSource.CONFIRMED,
                beverageSegmentId = 0,
                leverOpeningPercent = 40,
            ),
            ShotPoint(
                elapsedMs = 5000L,
                pressureTenthsBar = 90,
                machineFlowTenthsMlPerSecond = 22,
                waterTenthsMl = 180,
                temperatureHundredthsC = 9320,
                weightHundredthsGram = 1200,
                scaleFlowHundredths = 180,
                brewing = true,
                beverageHundredthsGram = 1180,
                beverageSource = BeverageWeightSource.CONFIRMED,
                beverageSegmentId = 0,
                leverOpeningPercent = 100,
            ),
        )
        val markers = listOf(
            ShotStageMarker(1, 0L, "Pre"),
            ShotStageMarker(2, 4000L, "Main"),
        )
        val csv = ShotShareCardRenderer.formatShotCsv(points, markers)
        val lines = csv.trim().lines()
        assertEquals(
            "elapsed_s,pressure_bar,water_flow_ml_s,weight_g,scale_flow_g_s,temperature_c,beverage_weight_g,stage,lever_opening_pct",
            lines[0],
        )
        assertEquals("1.00,3.00,2.00,1.00,0.50,93.0,0.80,1,40", lines[1])
        assertEquals("5.00,9.00,2.20,12.00,1.80,93.2,11.80,2,100", lines[2])
    }

    @Test
    fun extractionReferenceAlignMarkersShiftsByBrewingOrigin() {
        val raw = listOf(
            ShotPoint(500L, 0, 0, 0, 9300, 0, 0, brewing = false),
            ShotPoint(2000L, 30, 20, 40, 9300, 100, 50, brewing = true),
            ShotPoint(8000L, 90, 20, 200, 9300, 1500, 200, brewing = true),
        )
        val aligned = ExtractionReference.alignMarkers(raw, listOf(2000L, 6500L))
        assertEquals(listOf(0L, 4500L), aligned)
    }

    @Test
    fun mockDeviceRuntimeRecognizesHotSwitchBloomWithFirstFlowTenthsTen() {
        val runtime = MockDeviceRuntime { "" }
        val stage0 = HotSwitchFrameBuilder.build(HotSwitchStageMode.FLOW, 30, 94, 150)
        val bloom = HotSwitchFrameBuilder.build(HotSwitchStageMode.BLOOM, 0, 94, 120, bloomSeconds = 15)
        assertEquals(10, bloom.firstFlowTenths)

        runtime.start(1_000L, slot = 7, parameters = stage0)
        runtime.sample(2_000L)
        runtime.hotSwitch(3_000L, bloom)
        val snap = runtime.sample(4_000L)
        val telemetry = snap.coffee as io.openhoyi.protocol.ExtractionTelemetry
        // During firmware state 2 bloom pause, machine flow must be 0 mL/s
        assertEquals(0, telemetry.flowTenthsMlPerSecond)
    }

    @Test
    fun curveListRowSummaryUsesLocalizedEnglishLabelsWithoutChineseForFivePlusStageAdvanced() {
        val item = advancedItem(sixStageMixedProfile())
        val row = CurveListRowSummary.build(
            item = item,
            usageCount = 3L,
            preview = CurveStageParameters.preview(item),
            rawUnitLabel = "Raw",
            formatUsage = { "$it uses" },
            bloomLabel = "Bloom",
            advancedMixedLabel = "P/F",
            advancedFlowLabel = "Flow",
            advancedPressureLabel = "Pressure",
        )
        assertEquals("40g · P/F", row.subtitle)
        assertEquals("3 uses", row.usageBadge)
        assertFalse(row.subtitle.any { it.code > 0x2E80 })
    }
}
