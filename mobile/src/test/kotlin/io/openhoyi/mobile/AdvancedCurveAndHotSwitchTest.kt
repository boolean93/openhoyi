package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HotSwitchFramePolicy
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.OperationResult
import io.openhoyi.session.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedCurveAndHotSwitchTest {

    private fun advancedDocument(
        id: String,
        name: String,
        profile: AdvancedCurveProfile,
        temperatureC: Int = 93,
        category: String? = "中烘",
    ): CustomCurveDocument = CustomCurveDocument(
        id = id,
        name = name,
        temperatureC = temperatureC,
        targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
        controlMode = if (profile.hasFlow && !profile.hasPressure) {
            CustomCurveDocument.ControlMode.FLOW
        } else CustomCurveDocument.ControlMode.PRESSURE,
        stages = profile.legacySummaryStages(),
        totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
        configuration = null,
        category = category,
        advancedProfile = profile,
    ).also { it.validate() }

    private fun twentyStageProfile(): AdvancedCurveProfile {
        val stages = (0 until AdvancedCurveProfile.MAX_STAGES).map { idx ->
            when {
                idx == 1 -> AdvancedCurveProfile.Stage(
                    action = AdvancedCurveProfile.StageAction.BLOOM,
                    targetTenths = 0,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = 4,
                )
                idx % 2 == 0 -> AdvancedCurveProfile.Stage(
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = (40 + (idx % 6) * 10).coerceIn(10, 120),
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = (idx + 1) * 200,
                )
                else -> AdvancedCurveProfile.Stage(
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = (15 + (idx % 4) * 5).coerceIn(10, 100),
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = (idx + 1) * 200,
                )
            }
        }
        return AdvancedCurveProfile(stages = stages)
    }

    @Test
    fun `presets and 20-stage boundary validate and 21 stages reject`() {
        val templates = AdvancedCurveCatalog.templates()
        assertEquals(4, templates.size)
        templates.forEach { spec ->
            spec.profile.validate()
            assertTrue(spec.profile.requiresScale)
            assertTrue(spec.profile.finalTargetWeightHundredthsGram > 0)
        }

        val twenty = twentyStageProfile()
        twenty.validate()
        assertEquals(20, twenty.stages.size)

        val twentyOne = twenty.copy(
            stages = twenty.stages + AdvancedCurveProfile.Stage(
                action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                targetTenths = 60,
                exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                exitValue = 4500,
            ),
        )
        assertTrue(runCatching { twentyOne.validate() }.isFailure)
    }

    @Test
    fun `non monotonic weight and bloom non time exit reject`() {
        val nonMonotonic = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 90, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 2000),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 60, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 1500),
            ),
        )
        assertTrue(runCatching { nonMonotonic.validate() }.isFailure)

        val badBloom = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.BLOOM, targetTenths = 0, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 200),
            ),
        )
        assertTrue(runCatching { badBloom.validate() }.isFailure)
    }

    @Test
    fun `schema 4 document and share v3 roundtrip for 20 stages`() {
        val profile = twentyStageProfile()
        val doc = advancedDocument(
            id = CustomCurveDocument.newId(),
            name = "Decent 20-Stage Test",
            profile = profile,
            temperatureC = 93,
            category = "浅烘",
        )
        val encodedJson = doc.encode()
        val decodedJson = CustomCurveDocument.decode(encodedJson)
        assertTrue(decodedJson.isAdvancedMode)
        assertEquals(profile, decodedJson.advancedProfile)
        assertEquals(20, decodedJson.advancedProfile?.stages?.size)

        val shareUrl = CurveShareCodec.encodeShareUrl(doc)
        assertTrue("20-stage share payload must fit QR limit", shareUrl.length <= 2048)
        val decodedShare = CurveShareCodec.decodeImportInput(shareUrl)
        assertTrue(decodedShare.isAdvancedMode)
        assertEquals(profile, decodedShare.advancedProfile)
    }

    @Test
    fun `traditional to advanced is lossless and downgrade detects all incompatibilities`() {
        val trad = CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = "Traditional 3-Stage",
            temperatureC = 92,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(
                CustomCurveDocument.Stage(30, 150),
                CustomCurveDocument.Stage(90, 350),
                CustomCurveDocument.Stage(60, 200),
            ),
        )
        val upgraded = AdvancedCurveMapper.fromTraditional(trad)
        assertEquals(3, upgraded.stages.size)
        assertEquals(30, upgraded.stages[0].targetTenths)
        assertEquals(90, upgraded.stages[1].targetTenths)
        assertEquals(60, upgraded.stages[2].targetTenths)
        assertEquals(3600, upgraded.finalTargetWeightHundredthsGram)

        val losslessWaterOnly = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 30, exitType = AdvancedCurveProfile.ExitConditionType.WATER, exitValue = 150),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 90, exitType = AdvancedCurveProfile.ExitConditionType.WATER, exitValue = 350),
            ),
        )
        assertTrue(AdvancedCurveMapper.checkDowngrade(losslessWaterOnly).lossless)

        val twentyCheck = AdvancedCurveMapper.checkDowngrade(twentyStageProfile())
        assertFalse(twentyCheck.lossless)
        assertTrue(AdvancedCurveMapper.DowngradeReason.TOO_MANY_STAGES in twentyCheck.reasons)
        assertTrue(AdvancedCurveMapper.DowngradeReason.MIXED_PRESSURE_FLOW in twentyCheck.reasons)
        assertTrue(AdvancedCurveMapper.DowngradeReason.WEIGHT_STAGE_CUTS in twentyCheck.reasons)

        val downgraded = AdvancedCurveMapper.toTraditionalDocument(CustomCurveDocument.newId(), "Downgraded", 93, "中烘", twentyStageProfile())
        downgraded.validate()
        assertFalse(downgraded.isAdvancedMode)
        assertTrue(downgraded.stages.size in 1..4)
    }

    @Test
    fun `advanced curves are strictly blocked from physical lever resolution`() {
        val firstSpec = AdvancedCurveCatalog.templates().first()
        val userDoc = advancedDocument(CustomCurveDocument.newId(), "Advanced", firstSpec.profile)
        val library = CurveLibrary(
            factory = emptyList(),
            draftsProvider = {
                listOf(CurveLibraryItem(userDoc.id, userDoc.name, "中烘", "", null, customDocument = userDoc))
            },
            advancedPresetsProvider = {
                AdvancedCurveCatalog.templates().map { spec ->
                    val d = AdvancedCurveCatalog.toDocument(spec, spec.id)
                    CurveLibraryItem(d.id, d.name, spec.category, "", null, customDocument = d)
                }
            },
            enableCustomPressureExecution = true,
        )
        assertNull(MachineLeverRecipeResolver.resolve(library, userDoc.id, scaleMode = true))
        assertNull(MachineLeverRecipeResolver.resolve(library, userDoc.id, scaleMode = false))
        AdvancedCurveCatalog.templates().forEach { spec ->
            assertNull(MachineLeverRecipeResolver.resolve(library, spec.id, scaleMode = true))
        }
    }

    private fun tx80(
        slot: Int,
        elapsedSeconds: Int,
        pressureTenthsBar: Int,
        totalWaterTenthsMl: Int,
        temperatureHundredthsC: Int,
        flowTenthsMlPerSecond: Int,
        statusBits: Int = 0,
    ) = ExtractionTelemetry(
        slotOrPhase = slot,
        elapsedSeconds = elapsedSeconds,
        pressureTenthsBar = pressureTenthsBar,
        totalWaterTenthsMl = totalWaterTenthsMl,
        brewTemperatureHundredthsC = temperatureHundredthsC,
        flowTenthsMlPerSecond = flowTenthsMlPerSecond,
        statusBits = statusBits,
        manualStageRaw = 0,
        raw = ByteFrame(ByteArray(13)),
    )

    @Test
    fun `five stage mixed hot switch stitches 0x80 and enforces pressure frame invariants`() {
        val profile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 20, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 150),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.BLOOM, targetTenths = 0, exitType = AdvancedCurveProfile.ExitConditionType.TIME, exitValue = 5),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 90, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 1800),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.FLOW, targetTenths = 20, exitType = AdvancedCurveProfile.ExitConditionType.WATER, exitValue = 150),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 60, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 3600),
            ),
        )
        val doc = advancedDocument(CustomCurveDocument.newId(), "Five Mixed", profile, temperatureC = 93)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-5",
            scaleMode = true,
            startedAtMs = 1000L,
        )

        // Initial stage 0 telemetry (elapsed=2s, water=12.0 mL)
        val s0 = controller.projectExtractionFrame(
            tx80(7, 2, 20, 120, 9300, 15, statusBits = 0),
            nowMs = 3000L,
        )
        assertEquals(2, s0.elapsedSeconds)
        assertEquals(120, s0.totalWaterTenthsMl)

        // Seed smooth baseline 0.8g, then a mechanical cup bump spike (+3.0g in 200ms) must be rejected
        assertTrue(controller.observeBeverageWeight(80, 3000L))
        assertFalse(controller.observeBeverageWeight(380, 3200L))
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(3200L, scaleReady = true))

        // Real first drop 1.6g (2 consecutive hits for debounce) -> hot-switch to Stage 1 (Bloom)
        assertTrue(controller.observeBeverageWeight(155, 3400L))
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(3400L, scaleReady = true)) // 1st hit
        assertTrue(controller.observeBeverageWeight(165, 3600L))
        val act1 = controller.evaluate(3600L, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(1, act1.nextStageIndex)
        assertTrue(HotSwitchFramePolicy.permits(act1.parameters))
        controller.onHotSwitchResult(act1.nextStageIndex, OperationResult.Success(), 3650L)

        // Firmware resets 0x80 elapsed/water to 0 after hot-switch; controller must stitch monotonically!
        val afterBloomReset = controller.projectExtractionFrame(
            tx80(7, 0, 15, 0, 9300, 0, statusBits = 0),
            nowMs = 4200L,
        )
        assertTrue(afterBloomReset.elapsedSeconds >= 2)
        assertEquals(120, afterBloomReset.totalWaterTenthsMl)

        // Advance time 5s -> Bloom ends -> hot-switch to Stage 2 (9.0 bar pressure)
        assertTrue(controller.observeBeverageWeight(170, 8600L))
        val act2 = controller.evaluate(8700L, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(2, act2.nextStageIndex)
        val p9: StartParameters = act2.parameters
        assertTrue("Pressure hot-switch must satisfy firmware invariant", HotSwitchFramePolicy.permits(p9))
        assertEquals(254, p9.firstDurationSeconds)
        assertEquals(2, p9.segmentCount)
        assertEquals(90, p9.target1)
        assertEquals(90, p9.target2)
        controller.onHotSwitchResult(act2.nextStageIndex, OperationResult.Success(), 8750L)

        // Accumulate water in Stage 2 and reach 18.0g -> hot-switch to Stage 3 (Flow 2.0 mL/s)
        val s2 = controller.projectExtractionFrame(
            tx80(7, 10, 90, 220, 9300, 20, statusBits = 0),
            nowMs = 18750L,
        )
        assertEquals(340, s2.totalWaterTenthsMl) // 120 + 220
        // Ramp smoothly past 18.0g
        var wt = 200
        var t = 10000L
        while (wt < 1800) {
            wt += 100
            t += 500L
            assertTrue(controller.observeBeverageWeight(wt, t))
        }
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(t, scaleReady = true)) // 1st hit
        t += 200L
        assertTrue(controller.observeBeverageWeight(1820, t))
        val act3 = controller.evaluate(t, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(3, act3.nextStageIndex)
        assertTrue(act3.parameters.variableFlowLogic)
        assertTrue(act3.parameters.firstSegmentFlowMode)
        assertEquals(20, act3.parameters.target1)
        controller.onHotSwitchResult(act3.nextStageIndex, OperationResult.Success(), t + 50L)

        // Stage 3 water cut at 15.0 mL (150 tenths) -> hot-switch to Stage 4 (6.0 bar taper)
        val s3 = controller.projectExtractionFrame(
            tx80(7, 6, 72, 155, 9300, 20, statusBits = 0),
            nowMs = t + 600L,
        )
        assertEquals(495, s3.totalWaterTenthsMl) // 340 + 155
        val act4 = controller.evaluate(t + 600L, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(4, act4.nextStageIndex)
        val p6 = act4.parameters
        assertTrue(HotSwitchFramePolicy.permits(p6))
        assertEquals(60, p6.target1)
        assertEquals(60, p6.target2)
        assertTrue("Remaining safety water ceiling must decrease", p6.maximumWaterMl < p9.maximumWaterMl)
        controller.onHotSwitchResult(act4.nextStageIndex, OperationResult.Success(), t + 650L)

        // Final stage target weight 36.0g -> stops cleanly!
        var curW = 1900
        var now = t + 1000L
        while (curW < 3600) {
            curW += 100
            now += 300L
            assertTrue(controller.observeBeverageWeight(curW, now))
        }
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(now, scaleReady = true))
        now += 200L
        assertTrue(controller.observeBeverageWeight(3610, now))
        val stop = controller.evaluate(now, scaleReady = true) as HotSwitchExecutionController.Action.Stop
        assertEquals(StopReason.TARGET_WEIGHT, stop.stopReason)
        assertFalse(controller.active)
    }

    @Test
    fun `twenty stage hot switch runs all 19 transitions and stops cleanly`() {
        val profile = twentyStageProfile()
        val doc = advancedDocument(CustomCurveDocument.newId(), "Twenty Stages", profile, temperatureC = 93)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-20",
            scaleMode = true,
            startedAtMs = 1000L,
        )
        var now = 1000L
        var currentWeight = 0
        val dispatched = mutableListOf<StartParameters>()
        val visitedStages = mutableListOf(0)
        var finalStop: HotSwitchExecutionController.Action.Stop? = null

        var steps = 0
        while (controller.active && steps < 500) {
            steps++
            now += 250L
            val curStage = profile.stages[controller.currentStageIndex]
            if (!curStage.action.isBloom && now - 1000L >= 800L) {
                currentWeight += 25 // 1.0 g/s steady realistic espresso flow
            }
            assertTrue(controller.observeBeverageWeight(currentWeight, now))
            when (val action = controller.evaluate(now, scaleReady = true)) {
                is HotSwitchExecutionController.Action.HotSwitch -> {
                    dispatched += action.parameters
                    controller.onHotSwitchResult(action.nextStageIndex, OperationResult.Success(), now + 20L)
                    visitedStages += controller.currentStageIndex
                }
                is HotSwitchExecutionController.Action.Stop -> {
                    finalStop = action
                }
                HotSwitchExecutionController.Action.None -> Unit
            }
        }
        assertEquals((0 until 20).toList(), visitedStages)
        assertEquals(19, dispatched.size)
        assertEquals(StopReason.TARGET_WEIGHT, finalStop?.stopReason)
        assertFalse(controller.active)
        dispatched.forEach { params ->
            assertTrue("Every hot-switch frame must pass HotSwitchFramePolicy", HotSwitchFramePolicy.permits(params))
        }
    }

    @Test
    fun `scale disconnect aborts immediately and manual stop leaves zero residual state`() {
        val profile = AdvancedCurveCatalog.templates().first().profile
        val doc = advancedDocument(CustomCurveDocument.newId(), "Safe Abort", profile)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-safe",
            scaleMode = true,
            startedAtMs = 1000L,
        )
        val abort = controller.onScaleDisconnected() as HotSwitchExecutionController.Action.Stop
        assertEquals(StopReason.SCALE_UNAVAILABLE, abort.stopReason)
        assertTrue(controller.abortedByScaleDisconnect)
        assertFalse(controller.active)
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(90_000L, scaleReady = true))

        val controller2 = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-manual",
            scaleMode = true,
            startedAtMs = 1000L,
        )
        controller2.stopOrAbort()
        assertFalse(controller2.active)
        assertEquals(HotSwitchExecutionController.Action.None, controller2.evaluate(90_000L, scaleReady = true))
    }

    @Test
    fun `dynamic island prioritizes advanced scale disconnect and idle requirement`() {
        val disconnectedItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = false,
                observeOnly = false,
                running = true,
                alarmBits = null,
                primaryAlarmShortLabel = null,
                alarmDetail = "",
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = "",
                unknownKind = ExtractionIslandQueue.UnknownWriteKind.GENERIC,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
                advancedScaleDisconnected = true,
                advancedScaleRequired = true,
            ),
        )
        assertEquals(ExtractionIslandQueue.Item.AdvancedScaleDisconnected, disconnectedItems.first())
        assertEquals(ExtractionIslandQueue.Tone.CRIT, disconnectedItems.first().tone)

        val requiredItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = false,
                observeOnly = false,
                running = true,
                alarmBits = null,
                primaryAlarmShortLabel = null,
                alarmDetail = "",
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = "",
                unknownKind = ExtractionIslandQueue.UnknownWriteKind.GENERIC,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
                advancedScaleRequired = true,
            ),
        )
        assertEquals(ExtractionIslandQueue.Item.ScaleRequiredForAdvanced, requiredItems.first())
        assertEquals(ExtractionIslandQueue.Tone.WARN, requiredItems.first().tone)
    }
}
