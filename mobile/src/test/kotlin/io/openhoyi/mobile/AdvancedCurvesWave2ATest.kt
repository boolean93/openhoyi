package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HotSwitchFramePolicy
import io.openhoyi.session.OperationResult
import io.openhoyi.session.StopReason
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AdvancedCurvesWave2ATest {
    private fun frame80(
        sec: Int,
        pressureTenths: Int = 90,
        flowTenths: Int = 20,
        waterTenths: Int = 100,
    ): ExtractionTelemetry = ExtractionTelemetry(
        slotOrPhase = 8,
        elapsedSeconds = sec,
        pressureTenthsBar = pressureTenths,
        totalWaterTenthsMl = waterTenths,
        brewTemperatureHundredthsC = 9300,
        flowTenthsMlPerSecond = flowTenths,
        statusBits = 0x40,
        manualStageRaw = 0,
        raw = ByteFrame(ByteArray(13)),
    )

    private fun docFor(profile: AdvancedCurveProfile, name: String = "Wave2A Test", tempC: Int = 93): CustomCurveDocument =
        CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = name,
            temperatureC = tempC,
            targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
            controlMode = if (profile.hasFlow && !profile.hasPressure) CustomCurveDocument.ControlMode.FLOW else CustomCurveDocument.ControlMode.PRESSURE,
            stages = profile.legacySummaryStages(),
            totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
            configuration = null,
            advancedProfile = profile,
        ).also { it.validate() }

    @Test
    fun pressureAndFlowTriggersEnforceBlankingAndContinuousHoldDebounce() {
        val profile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(
                    name = "Fill until 4 bar",
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 40,
                    exitType = AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                    exitValue = 40,
                ),
                AdvancedCurveProfile.Stage(
                    name = "Hold until flow > 2.5",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 90,
                    exitType = AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                    exitValue = 25,
                ),
                AdvancedCurveProfile.Stage(
                    name = "Decline until pressure <= 3.0",
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 18,
                    exitType = AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
                    exitValue = 30,
                ),
                AdvancedCurveProfile.Stage(
                    name = "Tail until flow <= 1.2",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 40,
                    exitType = AdvancedCurveProfile.ExitConditionType.FLOW_UNDER,
                    exitValue = 12,
                ),
            ),
        )
        val doc = docFor(profile)
        val hs = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-wave2a-debounce",
            scaleMode = false,
            startedAtMs = 1_000L,
            initiallyRunning = true,
        )

        // 1. Spike inside initial 500ms blanking period MUST NOT trigger
        hs.projectExtractionFrame(frame80(sec = 0, pressureTenths = 65, flowTenths = 40, waterTenths = 10), 1_200L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(1_200L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 0, pressureTenths = 65, flowTenths = 40, waterTenths = 15), 1_490L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(1_490L, scaleReady = false))

        // 2. Transient hit after blanking (< 400ms hold) then drop resets hold timer
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 42, flowTenths = 40, waterTenths = 25), 1_600L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(1_600L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 45, flowTenths = 40, waterTenths = 30), 1_850L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(1_850L, scaleReady = false))
        // Pressure drops below 4.0 bar -> continuous hold resets
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 35, flowTenths = 40, waterTenths = 35), 1_950L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(1_950L, scaleReady = false))

        // 3. Sustained pressure >= 4.0 bar for 400ms triggers Stage 0 -> Stage 1
        hs.projectExtractionFrame(frame80(sec = 2, pressureTenths = 40, flowTenths = 38, waterTenths = 45), 2_100L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(2_100L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 2, pressureTenths = 41, flowTenths = 35, waterTenths = 55), 2_350L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(2_350L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 2, pressureTenths = 43, flowTenths = 32, waterTenths = 65), 2_500L)
        val act1 = hs.evaluate(2_500L, scaleReady = false)
        assertTrue(act1 is HotSwitchExecutionController.Action.HotSwitch)
        act1 as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(1, act1.nextStageIndex)
        assertEquals(HotSwitchExecutionController.TriggerReason.PRESSURE_OVER, act1.trigger)
        assertTrue(HotSwitchFramePolicy.permits(act1.parameters))
        hs.onHotSwitchResult(1, OperationResult.Success(), 2_520L)

        // 4. Stage 1 (FLOW_OVER >= 2.5 mL/s): ignores blanking at 2800ms, triggers after 400ms hold
        hs.projectExtractionFrame(frame80(sec = 0, pressureTenths = 90, flowTenths = 30, waterTenths = 5), 2_800L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(2_800L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 90, flowTenths = 26, waterTenths = 20), 3_100L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(3_100L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 90, flowTenths = 27, waterTenths = 35), 3_500L)
        val act2 = hs.evaluate(3_500L, scaleReady = false)
        assertTrue(act2 is HotSwitchExecutionController.Action.HotSwitch)
        assertEquals(HotSwitchExecutionController.TriggerReason.FLOW_OVER, (act2 as HotSwitchExecutionController.Action.HotSwitch).trigger)
        hs.onHotSwitchResult(2, OperationResult.Success(), 3_520L)

        // 5. Stage 2 (PRESSURE_UNDER <= 3.0 bar)
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 28, flowTenths = 18, waterTenths = 10), 4_100L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(4_100L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 25, flowTenths = 18, waterTenths = 20), 4_500L)
        val act3 = hs.evaluate(4_500L, scaleReady = false)
        assertTrue(act3 is HotSwitchExecutionController.Action.HotSwitch)
        assertEquals(HotSwitchExecutionController.TriggerReason.PRESSURE_UNDER, (act3 as HotSwitchExecutionController.Action.HotSwitch).trigger)
        hs.onHotSwitchResult(3, OperationResult.Success(), 4_520L)

        // 6. Stage 3 (FLOW_UNDER <= 1.2 mL/s) -> completes shot with STAGE_COMPLETE
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 40, flowTenths = 11, waterTenths = 10), 5_100L)
        assertEquals(HotSwitchExecutionController.Action.None, hs.evaluate(5_100L, scaleReady = false))
        hs.projectExtractionFrame(frame80(sec = 1, pressureTenths = 40, flowTenths = 10, waterTenths = 20), 5_500L)
        val stopAct = hs.evaluate(5_500L, scaleReady = false)
        assertTrue(stopAct is HotSwitchExecutionController.Action.Stop)
        stopAct as HotSwitchExecutionController.Action.Stop
        assertEquals(StopReason.STAGE_COMPLETE, stopAct.stopReason)
        assertEquals(HotSwitchExecutionController.TriggerReason.FLOW_UNDER, stopAct.trigger)
        assertTrue(hs.completedNormally)

        // Persisted stage markers record trigger reasons cleanly
        val points = listOf(
            ShotPoint(0L, 40, 40, 10, 9300, null, null, true),
            ShotPoint(5_000L, 40, 10, 120, 9300, null, null, true),
        )
        val markers = hs.buildPersistedStageMarkers(points)
        assertEquals(4, markers.size)
        assertTrue(markers[1].summary.contains("PRESSURE_OVER"))
        assertTrue(markers[2].summary.contains("FLOW_OVER"))
        assertTrue(markers[3].summary.contains("PRESSURE_UNDER"))
    }

    @Test
    fun dualPrimaryConditionsTriggerFirstToArriveOrLogic() {
        val profile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(
                    name = "Press OR Water",
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 30,
                    exitType = AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                    exitValue = 60,
                    secondaryExitCondition = AdvancedCurveProfile.ExitCondition(
                        AdvancedCurveProfile.ExitConditionType.WATER,
                        200,
                    ),
                ),
                AdvancedCurveProfile.Stage(
                    name = "Final",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 60,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = 10,
                ),
            ),
        )
        val hs = HotSwitchExecutionController(docFor(profile), profile, "shot-or", scaleMode = false, startedAtMs = 0L)
        // Pressure stays low (2.0 bar) while water reaches 20.0 mL -> secondary WATER wins!
        hs.projectExtractionFrame(frame80(sec = 5, pressureTenths = 20, flowTenths = 30, waterTenths = 205), 5_000L)
        val act = hs.evaluate(5_000L, scaleReady = false)
        assertTrue(act is HotSwitchExecutionController.Action.HotSwitch)
        assertEquals(HotSwitchExecutionController.TriggerReason.WATER, (act as HotSwitchExecutionController.Action.HotSwitch).trigger)
    }

    @Test
    fun unconnectedScaleFallbackRunsWeightCurveToCompletionWhileMidShotDisconnectStillAborts() {
        val profile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(
                    name = "Preinfuse",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 30,
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = 150,
                    safetyTimeoutSeconds = 8,
                    safetyWaterMl = 30,
                ),
                AdvancedCurveProfile.Stage(
                    name = "Main",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 90,
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = 3600,
                    safetyTimeoutSeconds = 20,
                    safetyWaterMl = 80,
                ),
            ),
        )
        val doc = docFor(profile)

        // Case A: Deliberate start WITHOUT scale -> skips weight trigger, runs cleanly via fallback guardrails
        val noScale = HotSwitchExecutionController(doc, profile, "shot-no-scale", scaleMode = false, startedAtMs = 0L)
        assertTrue(noScale.startedWithoutScaleFallback)
        assertEquals(HotSwitchExecutionController.Action.None, noScale.evaluate(5_000L, scaleReady = false))
        assertEquals(HotSwitchExecutionController.Action.None, noScale.onScaleDisconnected())

        val cut1 = noScale.evaluate(8_000L, scaleReady = false)
        assertTrue(cut1 is HotSwitchExecutionController.Action.HotSwitch)
        assertEquals(HotSwitchExecutionController.TriggerReason.SAFETY_TIMEOUT, (cut1 as HotSwitchExecutionController.Action.HotSwitch).trigger)
        noScale.onHotSwitchResult(1, OperationResult.Success(), 8_050L)

        val stop = noScale.evaluate(28_100L, scaleReady = false)
        assertTrue(stop is HotSwitchExecutionController.Action.Stop)
        assertEquals(StopReason.STAGE_COMPLETE, (stop as HotSwitchExecutionController.Action.Stop).stopReason)
        assertTrue(noScale.completedNormally)
        assertFalse(noScale.abortedByScaleDisconnect)
        val markers = noScale.buildPersistedStageMarkers(
            listOf(ShotPoint(0L, 30, 20, 10, 9300, null, null, true), ShotPoint(28_000L, 90, 20, 100, 9300, null, null, true)),
        )
        assertEquals(2, markers.size)
        assertTrue(markers[0].summary.contains("NO_SCALE_FALLBACK"))
        assertTrue(markers[1].summary.contains("NO_SCALE"))

        // Fallback summary matches stage guards
        val (fbSec, fbWater) = profile.scaleFallbackSummary()
        assertEquals(28, fbSec)
        assertEquals(110, fbWater)

        // Case B: Started WITH scale -> mid-shot scale disconnect still aborts safely
        val withScale = HotSwitchExecutionController(doc, profile, "shot-with-scale", scaleMode = true, startedAtMs = 0L)
        assertFalse(withScale.startedWithoutScaleFallback)
        val abort = withScale.onScaleDisconnected()
        assertTrue(abort is HotSwitchExecutionController.Action.Stop)
        assertEquals(StopReason.SCALE_UNAVAILABLE, (abort as HotSwitchExecutionController.Action.Stop).stopReason)
        assertTrue(withScale.abortedByScaleDisconnect)
    }

    @Test
    fun mockDeviceRuntimeExecutesMultiStagePressureTriggerAndNoScaleFallbackEndToEnd() {
        val profile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(
                    name = "Wet",
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 30,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = 5,
                ),
                AdvancedCurveProfile.Stage(
                    name = "Main",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 85,
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = 3600,
                    safetyTimeoutSeconds = 12,
                    safetyWaterMl = 70,
                ),
            ),
        )
        val doc = docFor(profile)
        val mock = MockDeviceRuntime { "res-$it" }.apply { scaleConnected = false }
        val firstProfile = profile.firstStageProfile(doc.id, doc.name, doc.temperatureC, scaleConnected = false)!!
        assertEquals(0, firstProfile.targetHundredthsGram)
        assertEquals(false, firstProfile.scaleMode)

        val hs = HotSwitchExecutionController(doc, profile, "mock-e2e", scaleMode = false, startedAtMs = 0L)
        mock.start(0L, 7, firstProfile.parameters)
        var hotSwitches = 0
        var stopped = false
        var now = 250L
        while (now <= 25_000L && !stopped) {
            val frame = mock.sample(now).coffee as? ExtractionTelemetry
            if (frame != null) {
                hs.projectExtractionFrame(frame, now)
            }
            when (val action = hs.evaluate(now, scaleReady = mock.scaleConnected)) {
                is HotSwitchExecutionController.Action.HotSwitch -> {
                    assertTrue(HotSwitchFramePolicy.permits(action.parameters))
                    mock.hotSwitch(now, action.parameters)
                    hs.onHotSwitchResult(action.nextStageIndex, OperationResult.Success(), now)
                    hotSwitches++
                }
                is HotSwitchExecutionController.Action.Stop -> {
                    mock.stop()
                    stopped = true
                }
                HotSwitchExecutionController.Action.None -> Unit
            }
            now += 250L
        }
        assertEquals(1, hotSwitches)
        assertTrue(stopped)
        assertTrue(hs.completedNormally)
    }

    @Test
    fun schema4BackwardCompatibilityPreservesOldJsonWithoutSecondaryKeys() {
        val legacyJson = """
            {
              "stages": [
                {"name": "Pre", "action": "flow", "targetTenths": 30, "exitType": "water", "exitValue": 200},
                {"name": "Main", "action": "pressure_constant", "targetTenths": 90, "exitType": "weight", "exitValue": 3600}
              ],
              "compensationHundredthsGram": -50
            }
        """.trimIndent()
        val parsed = AdvancedCurveProfile.fromJson(JSONObject(legacyJson))
        assertEquals(2, parsed.stages.size)
        assertNull(parsed.stages[0].secondaryExitCondition)
        assertFalse(parsed.requiresV4ShareCodec)

        val reEncoded = parsed.toJson().getJSONArray("stages").getJSONObject(0)
        assertFalse(reEncoded.has("secondaryExitType"))
        assertFalse(reEncoded.has("secondaryExitValue"))
    }

    @Test
    fun decentImporterHandlesRepresentativeJsonAndTclCommunityProfiles() {
        // 1. Decent v2 JSON — Londinium (pressure_over + smooth decline + target_weight)
        val londiniumJson = """
            {
              "title": "Londinium Lever",
              "author": "Reiss Gunson",
              "notes": "Classic lever decline",
              "version": "2",
              "target_weight": "36.0",
              "steps": [
                {"name": "Preinfusion", "temperature": "93.0", "pump": "pressure", "transition": "fast", "pressure": "3.0", "flow": "0", "seconds": "15", "volume": "0", "exit": {"type": "pressure", "condition": "over", "value": "2.8"}},
                {"name": "Soak", "temperature": "93.0", "pump": "pressure", "transition": "fast", "pressure": "0.0", "flow": "0", "seconds": "6", "volume": "0"},
                {"name": "Peak", "temperature": "93.0", "pump": "pressure", "transition": "fast", "pressure": "9.0", "flow": "0", "seconds": "10", "volume": "0"},
                {"name": "Decline", "temperature": "93.0", "pump": "pressure", "transition": "smooth", "pressure": "4.0", "flow": "0", "seconds": "24", "volume": "0"}
              ]
            }
        """.trimIndent()
        assertTrue(DecentCurveImporter.looksLikeDecent(londiniumJson))
        val londinium = DecentCurveImporter.import(londiniumJson)
        assertEquals("Londinium Lever", londinium.document.name)
        assertEquals(93, londinium.document.temperatureC)
        val lProfile = requireNotNull(londinium.document.advancedProfile)
        assertEquals(3600, lProfile.finalTargetWeightHundredthsGram)
        assertEquals(AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER, lProfile.stages[0].exitType)
        assertEquals(28, lProfile.stages[0].exitValue)
        assertEquals(AdvancedCurveProfile.StageAction.BLOOM, lProfile.stages[1].action)
        assertEquals(6, lProfile.stages[1].exitValue)
        // Smooth 9 -> 4 bar decline over 24s split into staircase steps
        assertTrue("Expected smooth decline split", lProfile.stages.size >= 6)
        assertTrue(londinium.report.issues.any { it is DecentTranslationReport.Issue.SmoothRampSplit })

        // 2. Decent .tcl — Scott Rao Blooming Espresso (pure Kotlin Tcl lexer, nested braces)
        val bloomingTcl = """
            # Decent Espresso profile
            advanced_shot {{exit_if 1 flow 4.0 volume 0 max_flow_or_pressure_range 0.6 transition fast exit_flow_under 0 temperature 94.0 name {Preinfusion Fill} pressure 1.0 sensor coffee pump flow exit_type pressure_over exit_flow_over 6 seconds 18.0 exit_pressure_over 4.0 max_flow_or_pressure 0 exit_pressure_under 0} {exit_if 0 flow 0.0 volume 0 transition fast temperature 94.0 name {Bloom Pause} pressure 0.0 sensor coffee pump flow seconds 20.0 max_flow_or_pressure 0} {exit_if 0 flow 2.2 volume 0 transition fast temperature 94.0 name {Flow Extraction} pressure 9.0 sensor coffee pump flow seconds 40.0 max_flow_or_pressure 9.0}}
            author {Scott Rao}
            beverage_type espresso
            espresso_temperature 94.0
            final_desired_shot_weight_advanced 42.0
            profile_notes {Light roast blooming shot}
            profile_title {Blooming Espresso}
            settings_profile_type settings_2c
        """.trimIndent()
        assertTrue(DecentCurveImporter.looksLikeDecent(bloomingTcl))
        val blooming = DecentCurveImporter.import(bloomingTcl)
        assertEquals("Blooming Espresso", blooming.document.name)
        assertEquals(94, blooming.document.temperatureC)
        assertEquals(DecentTranslationReport.SourceFormat.TCL, blooming.report.sourceFormat)
        assertEquals("Scott Rao", blooming.report.author)
        val bProfile = requireNotNull(blooming.document.advancedProfile)
        assertEquals(3, bProfile.stages.size)
        assertEquals(AdvancedCurveProfile.StageAction.FLOW, bProfile.stages[0].action)
        assertEquals(AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER, bProfile.stages[0].exitType)
        assertEquals(40, bProfile.stages[0].exitValue)
        assertEquals(AdvancedCurveProfile.StageAction.BLOOM, bProfile.stages[1].action)
        assertEquals(20, bProfile.stages[1].exitValue)
        assertEquals(4200, bProfile.finalTargetWeightHundredthsGram)
        assertTrue(blooming.report.issues.any { it is DecentTranslationReport.Issue.DualLoopLimiterIgnored })

        // 3. Turbo Shot (lossless -> zero issues, amber banner stays hidden)
        val turboJson = """
            {
              "title": "6 Bar Turbo",
              "version": "2",
              "target_weight": 40,
              "steps": [
                {"name": "Fast Fill", "temperature": 92, "pump": "flow", "transition": "fast", "flow": 5.0, "seconds": 8, "exit": {"type": "pressure", "condition": "over", "value": 3.0}},
                {"name": "Turbo Main", "temperature": 92, "pump": "pressure", "transition": "fast", "pressure": 6.0, "seconds": 18}
              ]
            }
        """.trimIndent()
        val turbo = DecentCurveImporter.import(turboJson)
        assertTrue("Lossless Turbo should report zero issues: ${turbo.report.issues}", turbo.report.isLossless)
        assertEquals(4000, turbo.document.advancedProfile!!.finalTargetWeightHundredthsGram)

        // 4. Temperature stepping + limiter + dual conditions + ultra-low target
        val steppedJson = """
            {
              "title": "Adaptive Temp Step",
              "version": "2",
              "target_weight": 38,
              "steps": [
                {"name": "Gentle Wet", "temperature": 96, "pump": "flow", "transition": "fast", "flow": 0.6, "seconds": 8, "volume": 25, "exit": {"type": "pressure", "condition": "over", "value": 2.0}},
                {"name": "High Main", "temperature": 91, "pump": "pressure", "transition": "fast", "pressure": 8.5, "seconds": 18, "weight": 20, "exit": {"type": "flow", "condition": "over", "value": 3.0}, "limiter": {"value": 3.5, "range": 0.6}},
                {"name": "Cool Tail", "temperature": 86, "pump": "pressure", "transition": "fast", "pressure": 5.0, "seconds": 20, "exit": {"type": "pressure", "condition": "under", "value": 2.0}}
              ]
            }
        """.trimIndent()
        val stepped = DecentCurveImporter.import(steppedJson)
        // Main high-pressure stage (>= 4 bar) is 91°C!
        assertEquals(91, stepped.document.temperatureC)
        val sProfile = stepped.document.advancedProfile!!
        // Stage 0 had 0.6 mL/s -> clamped to 1.0 mL/s (10 tenths)
        assertEquals(10, sProfile.stages[0].targetTenths)
        // Stage 1 preserved dual conditions (FLOW_OVER + WEIGHT)
        assertEquals(AdvancedCurveProfile.ExitConditionType.FLOW_OVER, sProfile.stages[1].exitType)
        assertEquals(AdvancedCurveProfile.ExitConditionType.WEIGHT, sProfile.stages[1].secondaryExitCondition?.type)
        assertEquals(2000, sProfile.stages[1].secondaryExitCondition?.value)
        // Stage 2 kept final WEIGHT 38g + PRESSURE_UNDER 2.0 bar
        assertEquals(3800, sProfile.finalTargetWeightHundredthsGram)
        assertEquals(AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER, sProfile.stages[2].secondaryExitCondition?.type)
        assertTrue(stepped.report.issues.any { it is DecentTranslationReport.Issue.TemperatureStepping && it.chosenTempC == 91 })
        assertTrue(stepped.report.issues.any { it is DecentTranslationReport.Issue.DualLoopLimiterIgnored })
        assertTrue(stepped.report.issues.any { it is DecentTranslationReport.Issue.LowTargetAdjusted })

        // Report JSON round-trip preserves all issues
        val roundTrippedReport = DecentTranslationReport.fromJson(stepped.report.toJson().toString())
        assertEquals(stepped.report, roundTrippedReport)

        // 5. Filter 2.1 high-water profile clamps total safety water budget <= 500 mL
        val filterJson = """
            {
              "title": "Filter 2.1",
              "version": "2",
              "steps": [
                {"name": "Bloom", "temperature": 95, "pump": "flow", "transition": "fast", "flow": 6.0, "seconds": 12, "volume": 60},
                {"name": "Soak", "temperature": 95, "pump": "flow", "transition": "fast", "flow": 0.0, "seconds": 40},
                {"name": "Pour 1", "temperature": 95, "pump": "flow", "transition": "fast", "flow": 4.0, "seconds": 40, "volume": 160},
                {"name": "Pour 2", "temperature": 95, "pump": "flow", "transition": "fast", "flow": 4.0, "seconds": 40, "volume": 160},
                {"name": "Pour 3", "temperature": 95, "pump": "flow", "transition": "fast", "flow": 4.0, "seconds": 40, "volume": 160}
              ]
            }
        """.trimIndent()
        val filter = DecentCurveImporter.import(filterJson)
        assertTrue(filter.document.advancedProfile!!.totalSafetyWaterBudgetMl <= 500)
        assertTrue(filter.report.issues.any { it is DecentTranslationReport.Issue.WaterBudgetClamped })

        // 6. OpenHOYI JSON is never misidentified as Decent
        val openHoyiDoc = docFor(turbo.document.advancedProfile!!, "Native OpenHOYI")
        assertFalse(DecentCurveImporter.looksLikeDecent(openHoyiDoc.encode()))
    }

    @Test
    fun decentImporterMergesCloseStagesOver20AndRejectsIrreducibleOver20() {
        val mergeableSteps = (1..22).joinToString(",") { i ->
            val p = 6.0 + (i % 2) * 0.2
            """{"name":"S$i","temperature":93,"pump":"pressure","transition":"fast","pressure":$p,"seconds":3}"""
        }
        val mergeable = DecentCurveImporter.import("""{"title":"22 Close Steps","steps":[$mergeableSteps]}""")
        assertTrue(mergeable.document.advancedProfile!!.stages.size <= AdvancedCurveProfile.MAX_STAGES)
        assertTrue(mergeable.report.issues.any { it is DecentTranslationReport.Issue.StagesMergedToLimit })

        val irreducibleSteps = (1..23).joinToString(",") { i ->
            val pump = if (i % 2 == 0) "flow" else "pressure"
            """{"name":"Alt$i","temperature":93,"pump":"$pump","transition":"fast","pressure":9.0,"flow":3.0,"seconds":4}"""
        }
        try {
            DecentCurveImporter.import("""{"title":"23 Alternating Steps","steps":[$irreducibleSteps]}""")
            fail("Expected TooManyStages for 23 irreducible alternating steps")
        } catch (e: DecentImportError.TooManyStages) {
            assertEquals(23, e.count)
        }
    }

    @Test
    fun receiptStageMarkerTagPlannerPreventsHorizontalOverlapOn58And80Mm() {
        val tightMarkers = listOf(0L, 1_000L, 2_000L, 15_000L, 16_000L, 30_000L)
        for (compact in listOf(true, false)) {
            val plotLeft = if (compact) 64f else 86f
            val plotRight = if (compact) 492f else 678f
            val planned = ShotReceiptRenderer.planStageMarkerTags(
                stageMarkersMs = tightMarkers,
                plotLeft = plotLeft,
                plotRight = plotRight,
                maxTimeSec = 35f,
                compact = compact,
                measureTagWidth = { it.length * (if (compact) 8f else 9.5f) },
            )
            assertTrue("Expected at least 3 well-spaced tags", planned.size >= 3)
            assertTrue("Tightly adjacent markers must be culled to prevent overlap", planned.size < tightMarkers.size)
            val minGap = if (compact) 8f else 10f
            planned.zipWithNext().forEach { (a, b) ->
                assertTrue(
                    "Tags ${a.tag} and ${b.tag} overlap: ${a.boxRight} vs ${b.boxLeft}",
                    b.boxLeft >= a.boxRight + minGap - 0.01f,
                )
            }
        }
    }

    @Test
    fun extractionIslandControllerShowsInlineConnectActionForUnconnectedScaleSoftNotice() {
        val controller = ExtractionIslandController()
        val items = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = false,
                observeOnly = false,
                running = true,
                alarmBits = null,
                primaryAlarmShortLabel = null,
                alarmDetail = null,
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = null,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
                advancedScaleRequired = true,
            ),
        )
        val state = controller.update(items)
        assertTrue(state.visible)
        assertEquals(ExtractionIslandQueue.Item.ScaleRequiredForAdvanced, state.top)
        assertTrue(state.showInlineConnectScale)
        assertFalse(state.showInlineConfirm)

        // When scale connects, reminder disappears immediately
        val connectedItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = false,
                observeOnly = false,
                running = true,
                alarmBits = null,
                primaryAlarmShortLabel = null,
                alarmDetail = null,
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = null,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
                advancedScaleRequired = false,
            ),
        )
        assertFalse(controller.update(connectedItems).visible)
    }

    @Test
    fun canvasXAxisLabelsShowUnambiguousUnitsAndDropFinalCheckmark() {
        val pOverInt = AdvancedCurveProfile.Stage("P1", AdvancedCurveProfile.StageAction.FLOW, 40, AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER, 20)
        val pOverDec = AdvancedCurveProfile.Stage("P2", AdvancedCurveProfile.StageAction.FLOW, 40, AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER, 25)
        val pUnder = AdvancedCurveProfile.Stage("P3", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER, 40)
        val fOverInt = AdvancedCurveProfile.Stage("F1", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 90, AdvancedCurveProfile.ExitConditionType.FLOW_OVER, 30)
        val fUnderDec = AdvancedCurveProfile.Stage("F2", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.FLOW_UNDER, 15)
        val finalWeight = AdvancedCurveProfile.Stage("W", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.WEIGHT, 3800)

        assertEquals("≥2bar", AdvancedCurveCanvasView.formatExitShort(pOverInt, 0, 6))
        assertEquals("≥2.5bar", AdvancedCurveCanvasView.formatExitShort(pOverDec, 1, 6))
        assertEquals("≤4bar", AdvancedCurveCanvasView.formatExitShort(pUnder, 2, 6))
        assertEquals("≥3mL/s", AdvancedCurveCanvasView.formatExitShort(fOverInt, 3, 6))
        assertEquals("≤1.5mL/s", AdvancedCurveCanvasView.formatExitShort(fUnderDec, 4, 6))
        val finalLabel = AdvancedCurveCanvasView.formatExitShort(finalWeight, 5, 6)
        assertEquals("38g", finalLabel)
        assertFalse(finalLabel.contains("✓"))
    }

    @Test
    fun stagePillDualConditionBadgeHasZeroDanglingOrSuffix() {
        val dualCompact = AdvancedCurveProfile.Stage(
            name = "Wet",
            action = AdvancedCurveProfile.StageAction.FLOW,
            targetTenths = 30,
            exitType = AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
            exitValue = 20,
            secondaryExitCondition = AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.WATER, 250),
        )
        val dualFinal = AdvancedCurveProfile.Stage(
            name = "Finish",
            action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
            targetTenths = 60,
            exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
            exitValue = 3800,
            secondaryExitCondition = AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.TIME, 45),
        )
        val dualLong = AdvancedCurveProfile.Stage(
            name = "Long",
            action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
            targetTenths = 85,
            exitType = AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
            exitValue = 25,
            secondaryExitCondition = AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER, 15),
        )

        fun fmt(st: AdvancedCurveProfile.Stage, isLast: Boolean) = AdvancedCurveEditorPane.formatStagePillExitBadge(
            stage = st,
            isLast = isLast,
            singleWeightLabel = { g, last -> if (last) "至 $g 停机" else "至 $g 切段" },
            singleTimeLabel = { s -> "持续 ${s}s" },
            singleWaterLabel = { ml -> "注水 $ml" },
        )

        val compactBadge = fmt(dualCompact, isLast = false)
        assertEquals("≥2bar / 25mL", compactBadge)
        assertFalse(compactBadge.endsWith("· 或"))

        val finalBadge = fmt(dualFinal, isLast = true)
        assertEquals("38g / 45s", finalBadge)
        assertFalse(finalBadge.endsWith("· 或"))

        val longBadge = fmt(dualLong, isLast = false)
        assertEquals("≥2.5mL/s +1", longBadge)
        assertFalse(longBadge.contains("· 或"))
        assertFalse(longBadge.contains("· or"))
    }

    @Test
    fun webLandingCssContainsNarrowScreen560pxTwoRowChartAndSingleColStages() {
        val cssFile = listOf(File("site/curve/curve.css"), File("../site/curve/curve.css")).first { it.isFile }
        val htmlFile = listOf(File("site/curve/index.html"), File("../site/curve/index.html")).first { it.isFile }
        val jsFile = listOf(File("site/curve/curve.js"), File("../site/curve/curve.js")).first { it.isFile }
        val css = cssFile.readText()
        val html = htmlFile.readText()
        val js = jsFile.readText()
        assertTrue(css.contains("@media (max-width: 560px)"))
        assertTrue(css.contains(".stage-sub-token"))
        assertTrue(css.contains("white-space: nowrap"))
        assertTrue(css.contains("flex-direction: column"))
        assertTrue(html.contains("点击下方直接拉起 OpenHOYI 导入预览"))
        assertFalse(html.contains("点击下方按钮直接拉起 OpenHOYI 导入预览"))
        assertTrue(js.contains("点击下方直接拉起 OpenHOYI 导入预览"))
        assertFalse(js.contains("点击下方按钮直接拉起 OpenHOYI 导入预览"))
    }

    @Test
    fun aiDiagramAndProposalDecodeSupportWave2ASensorAndDualConditions() {
        val proposalCurve = org.json.JSONObject(
            """
            {
              "schema": 4,
              "kind": "openhoyi.local-curve",
              "name": "Decent Pressure Flow OR",
              "temperatureC": 92,
              "advancedProfile": {
                "compensationHundredthsGram": 0,
                "stages": [
                  {
                    "name": "Fill",
                    "action": "flow",
                    "targetTenths": 40,
                    "exitType": "pressure_over",
                    "exitValue": 20,
                    "secondaryExitType": "water",
                    "secondaryExitValue": 250,
                    "safetyTimeoutSeconds": 18,
                    "safetyWaterMl": 60
                  },
                  {
                    "name": "Finish",
                    "action": "pressure_constant",
                    "targetTenths": 60,
                    "exitType": "flow_under",
                    "exitValue": 15,
                    "secondaryExitType": "weight",
                    "secondaryExitValue": 3800,
                    "safetyTimeoutSeconds": 45,
                    "safetyWaterMl": 100
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val decoded = AiCurveWriteCoordinator.decodeProposalDocument(proposalCurve, CustomCurveDocument.newId())
        val profile = requireNotNull(decoded.advancedProfile)
        assertEquals(2, profile.stages.size)
        assertEquals(AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER, profile.stages[0].exitType)
        assertEquals(AdvancedCurveProfile.ExitConditionType.WATER, profile.stages[0].secondaryExitCondition?.type)

        val diagram = AiAdvancedCurveDiagram.from(profile)
        assertEquals("≥ 2 bar / 25 mL", diagram.exitLabel(diagram.stages[0], english = false))
        assertEquals("≤ 1.5 mL/s / 达 38 g", diagram.exitLabel(diagram.stages[1], english = false))
        assertEquals("≤ 1.5 mL/s / at 38 g", diagram.exitLabel(diagram.stages[1], english = true))

        val formattedZh = AiCurveWritePresentation.formatAdvancedStage(profile.stages[0], english = false)
        assertTrue(formattedZh.contains("压力 ≥ 2 bar"))
        assertTrue(formattedZh.contains("25 mL"))
        assertFalse(formattedZh.contains("ml"))
    }

    @Test
    fun appOnlyExplainDialogIncludesSensorDebounceCopyInBothLocales() {
        val zhXml = listOf(
            File("mobile/src/main/res/values/advanced_weight_curves.xml"),
            File("src/main/res/values/advanced_weight_curves.xml"),
        ).first { it.isFile }.readText()
        val enXml = listOf(
            File("mobile/src/main/res/values-en/advanced_weight_curves.xml"),
            File("src/main/res/values-en/advanced_weight_curves.xml"),
        ).first { it.isFile }.readText()

        assertTrue(zhXml.contains("0.5s") && zhXml.contains("0.4s"))
        assertTrue(enXml.contains("0.5s") && enXml.contains("0.4s"))
        for (key in listOf(
            "advanced_header_temp_pill",
            "advanced_canvas_summary_pill",
            "advanced_stepper_live_pressure_label",
            "advanced_stepper_live_flow_label",
            "advanced_secondary_polarity_toggle_desc",
        )) {
            assertTrue("Missing ZH key $key", zhXml.contains("name=\"$key\""))
            assertTrue("Missing EN key $key", enXml.contains("name=\"$key\""))
        }
    }
}
