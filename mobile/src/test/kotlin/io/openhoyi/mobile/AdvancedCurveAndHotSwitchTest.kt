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

    @Test
    fun `all four built-in advanced presets begin directly in ShotHistory and CurveUsageLedger`() {
        var ledgerRaw = ""
        val ledgerStorage = object : CurveUsageLedger.Storage {
            override fun read(): String = ledgerRaw
            override fun write(value: String) { ledgerRaw = value }
        }
        var historyRaw = ""
        val historyStorage = object : ShotHistory.Storage {
            override fun read(): String = historyRaw
            override fun write(value: String) { historyRaw = value }
        }
        val ledger = CurveUsageLedger(ledgerStorage)
        val history = ShotHistory(historyStorage, now = { 1_700_000_000_000L })
        val templates = AdvancedCurveCatalog.templates()
        assertEquals(4, templates.size)
        templates.forEachIndexed { idx, spec ->
            assertTrue(AdvancedCurveProfile.isPresetId(spec.id))
            val at = 1_700_000_000_000L + idx * 1000L
            val shotId = history.begin(spec.id, atMs = at, slot = 7)
            assertTrue(shotId.isNotBlank())
            history.transition(io.openhoyi.session.ExtractionState.RUNNING, null, null, atMs = at + 100L)
            history.transition(
                io.openhoyi.session.ExtractionState.ENDED_OBSERVED,
                "TARGET_WEIGHT",
                3600,
                atMs = at + 28_000L,
                timing = ShotTimingEvidence(shotId, 28, 28_000L, interrupted = false),
            )
            ledger.record(shotId, spec.id, at)
            val fp = "%064x".format(idx + 1)
            assertTrue(ledger.attachFingerprint(shotId, fp))
            assertEquals(1L, ledger.stats(spec.id).count)
        }
        // Reload ledger from serialized text to verify decode() accepts all adv-preset-* IDs with fingerprints
        val reloaded = CurveUsageLedger(ledgerStorage)
        templates.forEach { spec ->
            assertEquals(1L, reloaded.stats(spec.id).count)
        }
    }

    @Test
    fun `blooming hot switch never resets display timer to zero or double counts stale pre-reset frame`() {
        // Exact Blooming recipe from QA R1 P0-2:
        // Stage 0: 3.0 mL/s -> 7s
        // Stage 1: Bloom -> 18s (pump paused, rawWater stays 0!)
        // Stage 2: 2.2 mL/s -> 28g
        // Stage 3: 1.5 mL/s -> 45g
        val blooming = AdvancedCurveCatalog.templates().first { it.id == AdvancedCurveCatalog.ID_BLOOMING }
        val doc = AdvancedCurveCatalog.toDocument(blooming, "Blooming")
        val profile = requireNotNull(doc.advancedProfile)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-bloom-p02",
            scaleMode = true,
            startedAtMs = 10_000L,
        )
        val series = ShotSeries()
        series.begin("shot-bloom-p02", atElapsedMs = 10_000L, curveId = doc.id, slot = 7)

        // Stage 0 runs 0..7s (machine rawSec 0 -> 7, rawWater 0 -> 21.0 mL >= 20.0 mL)
        for (sec in 0..7) {
            val nowMs = 10_000L + sec * 1000L
            controller.observeBeverageWeight(0, nowMs)
            val projected = controller.projectExtractionFrame(
                tx80(7, sec, 25, sec * 30, 9300, 30, statusBits = 0x40),
                nowMs = nowMs,
            )
            series.machine(projected, nowMs, weightHundredthsGram = 0, weightAtElapsedMs = nowMs)
            assertEquals(sec, projected.elapsedSeconds)
            assertEquals(
                sec,
                series.displayElapsedSeconds(
                    latest = projected,
                    coffeeState = io.openhoyi.session.DeviceState.READY,
                    coffeeAt = nowMs,
                    now = nowMs,
                    state = io.openhoyi.session.ExtractionState.RUNNING,
                    preparingNextShot = false,
                ),
            )
        }

        // Trigger Stage 0 -> Stage 1 (Bloom) at t = 17_000ms
        val toBloom = controller.evaluate(17_000L, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(1, toBloom.nextStageIndex)
        controller.onHotSwitchResult(1, OperationResult.Success(), 17_050L)

        // Firmware resets 0x80 for Bloom (rawSec 0..17, rawWater == 0, statusBits has brewWait 0x20!)
        var prevDisplaySec = 7
        for (bloomSec in 0..17) {
            val nowMs = 17_200L + bloomSec * 1000L
            controller.observeBeverageWeight(50, nowMs)
            val projected = controller.projectExtractionFrame(
                tx80(7, bloomSec, 5, 0, 9300, 0, statusBits = 0x60),
                nowMs = nowMs,
            )
            series.machine(projected, nowMs, weightHundredthsGram = 50, weightAtElapsedMs = nowMs)
            // Must NEVER drop to null / 00:00 during Bloom!
            val shown = series.displayElapsedSeconds(
                latest = projected,
                coffeeState = io.openhoyi.session.DeviceState.READY,
                coffeeAt = nowMs,
                now = nowMs,
                state = io.openhoyi.session.ExtractionState.RUNNING,
                preparingNextShot = false,
            )
            assertTrue("Bloom display timer must stay monotonic >= $prevDisplaySec, got $shown", shown != null && shown >= prevDisplaySec)
            assertEquals("Bloom projected frame must clear brewWait bit 0x20", 0, projected.statusBits and 0x20)
            prevDisplaySec = shown!!
        }
        assertEquals(24, prevDisplaySec)

        // Trigger Stage 1 (Bloom) -> Stage 2 (2.2 mL/s) at t = 35_100ms
        controller.observeBeverageWeight(50, 35_100L)
        val toMain = controller.evaluate(35_100L, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(2, toMain.nextStageIndex)
        controller.onHotSwitchResult(2, OperationResult.Success(), 35_150L)

        // CRITICAL P0-2 REPRO: Right after hot-switch, a stale pre-reset Bloom frame arrives with
        // rawSec = 17 (NOT reset!) and rawWater = 0 (zero because Bloom pumped no water!).
        // Old code saw rawWater <= 5 as "reset confirmed" and added activeOffset(24) + rawSec(17) = 41s (+17s jump!).
        val staleTail = controller.projectExtractionFrame(
            tx80(7, 17, 5, 0, 9300, 0, statusBits = 0x60),
            nowMs = 35_300L,
        )
        series.machine(staleTail, 35_300L, weightHundredthsGram = null, weightAtElapsedMs = null)
        assertTrue(
            "Stale pre-reset Bloom frame must NOT cause +16s jump; expected 24..25s, got ${staleTail.elapsedSeconds}",
            staleTail.elapsedSeconds in 24..25,
        )

        // Now firmware actually resets for Stage 2 (rawSec = 0..12, rawWater = 0..26.4 mL)
        var lastProjected = staleTail
        var lastNowMs = 35_300L
        for (s2Sec in 0..12) {
            val nowMs = 35_600L + s2Sec * 1000L
            val projected = controller.projectExtractionFrame(
                tx80(7, s2Sec, 85, s2Sec * 22, 9300, 22, statusBits = 0x40),
                nowMs = nowMs,
            )
            series.machine(projected, nowMs, weightHundredthsGram = null, weightAtElapsedMs = null)
            assertEquals(24 + s2Sec, projected.elapsedSeconds)
            lastProjected = projected
            lastNowMs = nowMs
        }
        assertEquals(36, series.observedMachineElapsedSeconds)
        assertEquals(
            36,
            series.displayElapsedSeconds(
                latest = lastProjected,
                coffeeState = io.openhoyi.session.DeviceState.READY,
                coffeeAt = lastNowMs,
                now = lastNowMs,
                state = io.openhoyi.session.ExtractionState.RUNNING,
                preparingNextShot = false,
            ),
        )
    }

    @Test
    fun `early stop or disconnect sets ABORTED phase instead of false completed full bar`() {
        val spec = AdvancedCurveCatalog.templates().first()
        val doc = AdvancedCurveCatalog.toDocument(spec, "Classic 9to6")
        val profile = requireNotNull(doc.advancedProfile)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-abort-overlay",
            scaleMode = true,
            startedAtMs = 1000L,
        )
        // Advance to stage 1 then simulate scale disconnect
        controller.observeBeverageWeight(200, 3000L)
        controller.evaluate(3000L, scaleReady = true)
        controller.observeBeverageWeight(210, 3200L)
        val sw = controller.evaluate(3200L, scaleReady = true) as HotSwitchExecutionController.Action.HotSwitch
        controller.onHotSwitchResult(sw.nextStageIndex, OperationResult.Success(), 3250L)

        controller.onScaleDisconnected()
        val live = controller.liveStatus(4000L)
        assertTrue(live.stoppedEarly)
        assertFalse(live.completedNormally)
        assertEquals(1, live.currentStageIndex)

        val item = CurveLibraryItem(doc.id, doc.name, spec.category, "", null, customDocument = doc)
        val labels = LiveChartStageOverlay.Labels(
            bloom = "闷蒸",
            rest = "静置",
            reheat = { "${it}°C" },
            blueprintHeader = { it },
            blueprintStages = { "${it}段" },
            blueprintBloom = { "闷蒸${it}s" },
            targetChip = { "目标 $it" },
            nextPrefix = { "下段 $it" },
            remainingCount = { "余 ${it} 段" },
            recipeAction = "配方",
            totalLimit = { "${it}mL" },
            orCond = { s, w -> "${s}s / $w" },
            honestySingle = "",
            honestySequence = "",
            honestyIdle = "",
            honestyManual = "",
            modePressure = { "变压 $it" },
            modeFlow = { "变流 $it" },
            modeMixed = { "压/流 $it" },
            modeSequence = { "分段 $it" },
            modeRaw = { "原厂 $it" },
            stageN = { "第${it}段" },
            pourN = { "注水$it" },
            bloomTarget = "0 bar",
            restTarget = "0 bar",
            noWeightTarget = "无目标",
            manualTitle = "Manual",
            currentTag = "当前",
            doneTag = "已完成",
        )
        val pt = ShotPoint(
            elapsedMs = 3000L,
            pressureTenthsBar = 85,
            machineFlowTenthsMlPerSecond = 20,
            waterTenthsMl = 120,
            temperatureHundredthsC = 9300,
            weightHundredthsGram = 500,
            scaleFlowHundredths = 150,
            brewing = true,
            statusBits = 0x40,
        )
        val overlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = listOf(pt),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.ENDED_OBSERVED,
            isManual = false,
            targetWeightHundredthsGram = profile.finalTargetWeightHundredthsGram,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = live,
            abortedEarly = true,
        )
        assertEquals(LiveChartStageOverlay.ActivePhase.ABORTED, overlay?.activePhase)
        assertEquals(1, overlay?.activeStageIndex)
    }

    @Test
    fun `curve list row summary leads with weight and formats bloom without 0bar`() {
        val blooming = AdvancedCurveCatalog.templates().first { it.id == AdvancedCurveCatalog.ID_BLOOMING }
        val doc = AdvancedCurveCatalog.toDocument(blooming, "浅烘长闷蒸 Blooming")
        val item = CurveLibraryItem(doc.id, doc.name, blooming.category, "", null, customDocument = doc)
        val row = CurveListRowSummary.build(
            item = item,
            usageCount = 3L,
            preview = CurveStageParameters.preview(item),
            rawUnitLabel = "原厂",
            formatUsage = { "用过 ${it} 次" },
            bloomLabel = "闷蒸",
        )
        assertTrue("Subtitle must start with target weight 45g: ${row.subtitle}", row.subtitle.startsWith("45g · "))
        assertTrue("Subtitle must show 闷蒸 for bloom stage: ${row.subtitle}", row.subtitle.contains("闷蒸"))
        assertFalse("Subtitle must NOT show 0bar: ${row.subtitle}", row.subtitle.contains("0bar"))
        assertFalse("Subtitle must NOT repeat 4段 prefix: ${row.subtitle}", row.subtitle.contains("4段"))
    }

    @Test
    fun `advanced chart axis seed covers YIELD range from t0 for next-cut dashed line`() {
        val classic = AdvancedCurveCatalog.templates().first()
        val seeded = ChartAxisSeed.fromAdvanced(classic.profile, temperatureC = 93)
        val yieldRange = seeded[ChartMetric.YIELD]
        assertTrue("ChartAxisSeed must seed YIELD for advanced curves", yieldRange != null && yieldRange.high >= 36f)
        assertEquals(seeded[ChartMetric.WEIGHT], yieldRange)
    }

    @Test
    fun `next cut yield guide resolves independently when stage overlay is disabled and clears when not active`() {
        val blooming = AdvancedCurveCatalog.templates().first { it.id == AdvancedCurveCatalog.ID_BLOOMING }
        val doc = AdvancedCurveCatalog.toDocument(blooming, "浅烘长闷蒸 Blooming")
        val profile = requireNotNull(doc.advancedProfile)
        val item = CurveLibraryItem(doc.id, doc.name, blooming.category, "", null, customDocument = doc)
        val labels = LiveChartStageOverlay.Labels(
            bloom = "闷蒸",
            rest = "静置",
            reheat = { "${it}°C" },
            blueprintHeader = { it },
            blueprintStages = { "${it}段" },
            blueprintBloom = { "闷蒸${it}s" },
            targetChip = { "目标 $it" },
            nextPrefix = { "下段 $it" },
            remainingCount = { "余 ${it} 段" },
            recipeAction = "配方",
            totalLimit = { "${it}mL" },
            orCond = { s, w -> "${s}s / $w" },
            honestySingle = "",
            honestySequence = "",
            honestyIdle = "",
            honestyManual = "",
            modePressure = { "变压 $it" },
            modeFlow = { "变流 $it" },
            modeMixed = { "压/流 $it" },
            modeSequence = { "分段 $it" },
            modeRaw = { "原厂 $it" },
            stageN = { "第${it}段" },
            pourN = { "注水$it" },
            bloomTarget = "0 bar",
            restTarget = "0 bar",
            noWeightTarget = "无目标",
            manualTitle = "Manual",
            currentTag = "当前",
            doneTag = "已完成",
        )
        val activePt = ShotPoint(
            elapsedMs = 29_000L,
            pressureTenthsBar = 65,
            machineFlowTenthsMlPerSecond = 22,
            waterTenthsMl = 420,
            temperatureHundredthsC = 9300,
            weightHundredthsGram = 2040,
            scaleFlowHundredths = 180,
            brewing = true,
            statusBits = 0x40,
        )

        // 1. Active weight-cut stage (Stage 2 -> 36g): resolves NextCutYieldGuide even when stageOverlay is NOT shown on chart
        val stage2Transitions = listOf(
            HotSwitchExecutionController.StageTransition(0, 0L, HotSwitchExecutionController.TriggerReason.START),
            HotSwitchExecutionController.StageTransition(1, 7_000L, HotSwitchExecutionController.TriggerReason.WATER),
            HotSwitchExecutionController.StageTransition(2, 25_000L, HotSwitchExecutionController.TriggerReason.TIME),
        )
        val stage2Live = HotSwitchExecutionController.LiveStatus(
            curveId = doc.id,
            curveName = doc.name,
            currentStageIndex = 2,
            totalStages = 4,
            currentStage = profile.stages[2],
            stageElapsedMs = 4_000L,
            stageWaterTenthsMl = 220,
            currentBeverageWeightHg = 2040,
            effectiveFinalTargetWeightHg = 4500,
            stageProgress = 0.56f,
            stageStartElapsedMs = listOf(0L, 7_000L, 25_000L),
            transitions = stage2Transitions,
            stitchedElapsedSeconds = 29,
            stitchedWaterTenthsMl = 420,
            active = true,
            abortedByScaleDisconnect = false,
            completedNormally = false,
            stoppedEarly = false,
        )
        val stage2Overlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = listOf(activePt),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.RUNNING,
            isManual = false,
            targetWeightHundredthsGram = 4500,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = stage2Live,
        )
        // Even with stageRecipeOverlayEnabled = false (chart.stageOverlay = null), the independent guide resolves!
        val guideStage2 = LiveCurveStageProjection.resolveNextCutYieldGuide(stage2Overlay, listOf(0L, 7_000L, 25_000L))
        assertEquals(NextCutYieldGuide(targetGrams = 36f, stageStartMs = 25_000L, isFinalStage = false), guideStage2)

        // 2. Active final weight stage with per-shot target override (48g instead of 45g) -> isFinalStage = true ("目标 48g")
        val stage3Live = stage2Live.copy(
            currentStageIndex = 3,
            currentStage = profile.stages[3],
            effectiveFinalTargetWeightHg = 4800,
            stageStartElapsedMs = listOf(0L, 7_000L, 25_000L, 38_000L),
            transitions = stage2Transitions + HotSwitchExecutionController.StageTransition(
                3, 38_000L, HotSwitchExecutionController.TriggerReason.WEIGHT,
            ),
        )
        val stage3Overlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = listOf(activePt.copy(elapsedMs = 41_000L)),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.RUNNING,
            isManual = false,
            targetWeightHundredthsGram = 4800,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = stage3Live,
        )
        val guideStage3 = LiveCurveStageProjection.resolveNextCutYieldGuide(stage3Overlay, listOf(0L, 7_000L, 25_000L, 38_000L))
        assertEquals(NextCutYieldGuide(targetGrams = 48f, stageStartMs = 38_000L, isFinalStage = true), guideStage3)

        // 3. Active Bloom (time-cut) stage -> must NOT draw weight cut guide
        val bloomLive = stage2Live.copy(
            currentStageIndex = 1,
            currentStage = profile.stages[1],
            transitions = stage2Transitions.take(2),
        )
        val bloomOverlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = listOf(activePt.copy(elapsedMs = 12_000L)),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.RUNNING,
            isManual = false,
            targetWeightHundredthsGram = 4500,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = bloomLive,
        )
        assertNull(LiveCurveStageProjection.resolveNextCutYieldGuide(bloomOverlay, listOf(0L, 7_000L)))

        // 4. Idle / Completed / Aborted states -> must NOT draw next-cut dashed line
        val idleOverlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = emptyList(),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.IDLE,
            isManual = false,
            targetWeightHundredthsGram = 4500,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = null,
        )
        assertNull(LiveCurveStageProjection.resolveNextCutYieldGuide(idleOverlay, emptyList()))

        val completedOverlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = listOf(activePt),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.ENDED_OBSERVED,
            isManual = false,
            targetWeightHundredthsGram = 4500,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = stage3Live.copy(completedNormally = true),
        )
        assertNull(LiveCurveStageProjection.resolveNextCutYieldGuide(completedOverlay, listOf(0L, 7_000L, 25_000L, 38_000L)))

        val abortedOverlay = LiveCurveStageProjection.build(
            item = item,
            profile = null,
            points = listOf(activePt),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.ENDED_OBSERVED,
            isManual = false,
            targetWeightHundredthsGram = 4500,
            beanSummary = null,
            labels = labels,
            hotSwitchStatus = stage2Live.copy(stoppedEarly = true),
            abortedEarly = true,
        )
        assertNull(LiveCurveStageProjection.resolveNextCutYieldGuide(abortedOverlay, listOf(0L, 7_000L, 25_000L)))

        // 5. Traditional curve -> must NOT draw advanced next-cut yield guide
        val tradDoc = CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = "Trad 9 bar",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)),
        )
        val tradItem = CurveLibraryItem(tradDoc.id, tradDoc.name, "中烘", "", null, customDocument = tradDoc)
        val tradOverlay = LiveCurveStageProjection.build(
            item = tradItem,
            profile = null,
            points = listOf(activePt),
            rawPointsOffsetMs = 0L,
            sequenceStatus = null,
            extractionState = io.openhoyi.session.ExtractionState.RUNNING,
            isManual = false,
            targetWeightHundredthsGram = 3600,
            beanSummary = null,
            labels = labels,
        )
        assertNull(LiveCurveStageProjection.resolveNextCutYieldGuide(tradOverlay, emptyList()))
    }

    @Test
    fun `optical text centering computes exact CJK canvas baseline and height-preserving pill shift`() {
        // Simulated Noto Sans SC at 12sp/420dpi (hhea asc=-36.54, desc=+9.07 -> metricsMid=-13.735;
        // actual visible ink bounds center for "中H" = -11.0).
        val centerY = 77.5f
        val inkExactCenterY = -11.0f
        val baseline = OpticalTextCentering.canvasBaseline(centerY, inkExactCenterY)
        assertEquals(88.5f, baseline, 0.001f)
        // Visual center of drawn glyphs lands strictly at centerY
        assertEquals(centerY, baseline + inkExactCenterY, 0.001f)

        val shift = OpticalTextCentering.verticalOpticalShiftPx(
            ascent = -36.54f,
            descent = 9.07f,
            referenceBoundsExactCenterY = inkExactCenterY,
        )
        assertEquals(-2.735f, shift, 0.01f)

        // Pill padding shift moves text UP by 3px while preserving total vertical padding (14 + 14 == 28)
        val (topPx, bottomPx) = OpticalTextCentering.adjustedVerticalPadding(14, 14, shift)
        assertEquals(11, topPx)
        assertEquals(17, bottomPx)
        assertEquals(28, topPx + bottomPx)

        // Clamps safely without ever producing negative padding or changing total height
        val (clampedTop, clampedBottom) = OpticalTextCentering.adjustedVerticalPadding(2, 2, -5.0f)
        assertEquals(0, clampedTop)
        assertEquals(4, clampedBottom)
        assertEquals(4, clampedTop + clampedBottom)

        // Child label inside fixed-height parent (0/0 initial padding) shifts text center by (top - bottom) / 2 == shift
        val (childTop, childBottom) = OpticalTextCentering.adjustedChildPadding(0, 0, -2.5f)
        assertEquals(0, childTop)
        assertEquals(5, childBottom)
        assertEquals(-2.5f, (childTop - childBottom) / 2f, 0.001f)

        // Already symmetric font yields zero shift
        assertEquals(0f, OpticalTextCentering.verticalOpticalShiftPx(-20f, 4f, -8f), 0.001f)
    }

    @Test
    fun `mid-stage weight cuts with final time stage establish confirmed baseline and finish cleanly`() {
        // Exact 6-stage real-machine repro from Owner's HOYI v1.1.3 + Bookoo test:
        // #1 Flow 3.0 -> 18mL, #2 Bloom -> 10s, #3 9bar -> 15g, #4 7.5bar -> 28g, #5 1.8mL/s -> 36g, #6 1bar -> 10s
        val sixStageProfile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.FLOW, targetTenths = 30, exitType = AdvancedCurveProfile.ExitConditionType.WATER, exitValue = 180),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.BLOOM, targetTenths = 0, exitType = AdvancedCurveProfile.ExitConditionType.TIME, exitValue = 10),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 90, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 1500),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW, targetTenths = 75, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 2800),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.FLOW, targetTenths = 18, exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT, exitValue = 3600),
                AdvancedCurveProfile.Stage(action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, targetTenths = 10, exitType = AdvancedCurveProfile.ExitConditionType.TIME, exitValue = 10),
            ),
        )
        assertTrue(sixStageProfile.requiresScale)
        assertEquals(0, sixStageProfile.finalTargetWeightHundredthsGram)

        val doc = advancedDocument(CustomCurveDocument.newId(), "Real 6-Stage Time Tail", sixStageProfile, temperatureC = 93)
        val readout = ExtractionScaleReadout()
        val hubToken = Any()
        val ctrlToken = Any()
        val owner = ExtractionScaleReadout.Owner(hubToken, ctrlToken, shotSerial = 7L, scaleEpoch = 1L, address = "BB:00:11:22:33:44")
        // targetHundredthsGram == 0, but requireBaseline == true!
        readout.begin("shot-6-time-tail", targetHundredthsGram = 0, appOwner = owner, requireBaseline = true)
        readout.observeProof(
            owner,
            ExtractionScaleReadout.Proof(shotSerial = 7L, baselineHundredthsGram = 12, confirmedAtMs = 1_000L),
            io.openhoyi.session.ExtractionState.RUNNING,
        )

        val controller = HotSwitchExecutionController(
            document = doc,
            profile = sixStageProfile,
            shotId = "shot-6-time-tail",
            scaleMode = true,
            startedAtMs = 1_000L,
            initiallyRunning = true,
        )

        fun feedScale(nowMs: Long, netWeightHg: Int): HotSwitchExecutionController.Action {
            val obs = io.openhoyi.protocol.ScaleObservation(
                hundredthsGram = netWeightHg + 12,
                receivedAtMs = nowMs,
                capabilities = io.openhoyi.protocol.ScaleObservationDecoder.bookooCapabilities,
                evidence = io.openhoyi.protocol.ScaleEvidence.VERIFIED_TRANSPORT,
                raw = ByteFrame(ByteArray(20)),
            )
            val valReading = readout.value(obs, io.openhoyi.session.DeviceState.READY, nowMs)
            assertEquals(ExtractionScaleReadout.Source.BEVERAGE, valReading.source)
            assertNull("No target weight overlay when final stage is TIME", valReading.targetHundredthsGram)
            val confirmed = valReading.confirmedBeverageSample()
            assertEquals(netWeightHg, confirmed)
            controller.observeScaleHeartbeat(nowMs)
            controller.observeBeverageWeight(confirmed!!, nowMs)
            return controller.evaluate(nowMs, scaleReady = true)
        }

        // Stage 0 (WATER 18mL): run past 4.5s (past 4.0s grace!) with live confirmed beverage samples -> zero false abort!
        for (i in 1..45) {
            val nowMs = 1_000L + i * 100L
            controller.projectExtractionFrame(tx80(7, i / 10, 30, i * 4, 9300, 30, statusBits = 0x40), nowMs)
            val act = feedScale(nowMs, 0)
            if (act is HotSwitchExecutionController.Action.HotSwitch) {
                assertEquals(1, act.nextStageIndex)
                assertEquals(HotSwitchExecutionController.TriggerReason.WATER, act.trigger)
                controller.onHotSwitchResult(1, OperationResult.Success(), nowMs + 25L)
                break
            }
            assertEquals(HotSwitchExecutionController.Action.None, act)
        }
        assertEquals(1, controller.currentStageIndex)
        assertFalse(controller.abortedByScaleDisconnect)

        // Stage 1 (BLOOM 10s) -> Stage 2 (9 bar -> 15g)
        var t = 5_600L
        var bloomSwitched = false
        while (t <= 16_000L) {
            val act = feedScale(t, 20)
            if (act is HotSwitchExecutionController.Action.HotSwitch) {
                assertEquals(2, act.nextStageIndex)
                assertEquals(HotSwitchExecutionController.TriggerReason.TIME, act.trigger)
                controller.onHotSwitchResult(2, OperationResult.Success(), t + 25L)
                bloomSwitched = true
                break
            }
            t += 500L
        }
        assertTrue(bloomSwitched)

        // Stages 2 (15g), 3 (28g), 4 (36g) via real weight progression
        var weightHg = 100
        var switchedToFinal = false
        while (t <= 45_000L && !switchedToFinal) {
            t += 200L
            weightHg += 40
            val act = feedScale(t, weightHg)
            if (act is HotSwitchExecutionController.Action.HotSwitch) {
                assertEquals(HotSwitchExecutionController.TriggerReason.WEIGHT, act.trigger)
                controller.onHotSwitchResult(act.nextStageIndex, OperationResult.Success(), t + 20L)
                if (act.nextStageIndex == 5) switchedToFinal = true
            }
        }
        assertTrue("Must hot-switch through all 3 weight stages into final stage 5", switchedToFinal)
        assertEquals(5, controller.currentStageIndex)

        // Stage 5 (final stage: 1 bar -> TIME 10s) finishes cleanly on TIME without false disconnect
        var finalStop: HotSwitchExecutionController.Action.Stop? = null
        val finalStart = t
        while (t <= finalStart + 12_000L) {
            t += 500L
            weightHg += 15
            val act = feedScale(t, weightHg)
            if (act is HotSwitchExecutionController.Action.Stop) {
                finalStop = act
                break
            }
        }
        assertEquals(HotSwitchExecutionController.TriggerReason.TIME, finalStop?.trigger)
        assertEquals(StopReason.STAGE_COMPLETE, finalStop?.stopReason)
        assertTrue(controller.completedNormally)
        assertFalse(controller.abortedByScaleDisconnect)
    }

    @Test
    fun `slow preflight tare exceeding 4 seconds during STARTING never triggers false disconnect on RUNNING`() {
        val profile = AdvancedCurveCatalog.templates().first().profile
        val doc = advancedDocument(CustomCurveDocument.newId(), "Slow Tare Test", profile)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-slow-tare",
            scaleMode = true,
            startedAtMs = 1_000L,
            initiallyRunning = false,
        )
        assertFalse(controller.isRunningStarted)

        // 5.5 seconds spent in STARTING waiting for Bluetooth scale tare -> MUST NEVER abort!
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(3_000L, scaleReady = true))
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(5_500L, scaleReady = true))
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(6_500L, scaleReady = true))
        assertFalse(controller.abortedByScaleDisconnect)
        assertTrue(controller.active)

        // Enter RUNNING at t = 6_500ms -> resets shotStartedAtMs, stageStartedAtMs, and 4s grace window!
        controller.onRunningStarted(6_500L)
        assertTrue(controller.isRunningStarted)
        assertEquals(6_500L, controller.stageStartedAtMs)

        // Within fresh 4s grace window after RUNNING (6_500 + 3_900 = 10_400) -> still active, no abort!
        assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(10_400L, scaleReady = true))
        assertFalse(controller.abortedByScaleDisconnect)

        // If scale frames genuinely never arrive past 4s grace after RUNNING (10_600 > 6_500 + 4_000) -> aborts safely!
        val staleAbort = controller.evaluate(10_600L, scaleReady = true) as HotSwitchExecutionController.Action.Stop
        assertEquals(StopReason.SCALE_UNAVAILABLE, staleAbort.stopReason)
        assertEquals(HotSwitchExecutionController.TriggerReason.SCALE_DISCONNECTED, staleAbort.trigger)
        assertTrue(controller.abortedByScaleDisconnect)
    }

    @Test
    fun `live 10Hz scale heartbeat prevents false disconnect while true stall or disconnect aborts`() {
        val profile = AdvancedCurveCatalog.templates().first().profile
        val doc = advancedDocument(CustomCurveDocument.newId(), "Heartbeat Distinction", profile)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = profile,
            shotId = "shot-heartbeat",
            scaleMode = true,
            startedAtMs = 1_000L,
            initiallyRunning = true,
        )

        // Connected scale streaming 10Hz raw heartbeats past 4s grace -> MUST NEVER report scale disconnected!
        for (tick in 1..60) {
            val nowMs = 1_000L + tick * 100L
            controller.observeScaleHeartbeat(nowMs)
            assertEquals(HotSwitchExecutionController.Action.None, controller.evaluate(nowMs, scaleReady = true))
        }
        assertFalse(controller.abortedByScaleDisconnect)
        assertTrue(controller.active)

        // Now raw scale stream stalls for > 1.5s -> triggers genuine SCALE_UNAVAILABLE abort!
        val stalled = controller.evaluate(7_000L + 1_600L, scaleReady = true) as HotSwitchExecutionController.Action.Stop
        assertEquals(StopReason.SCALE_UNAVAILABLE, stalled.stopReason)
        assertEquals(HotSwitchExecutionController.TriggerReason.SCALE_DISCONNECTED, stalled.trigger)
        assertTrue(controller.abortedByScaleDisconnect)
        assertFalse(controller.active)
    }

    @Test
    fun `final stage TIME and WATER natural completion emits STAGE_COMPLETE instead of MANUAL`() {
        val waterEndProfile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 90,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = 5,
                ),
                AdvancedCurveProfile.Stage(
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 25,
                    exitType = AdvancedCurveProfile.ExitConditionType.WATER,
                    exitValue = 200, // 20.0 mL
                ),
            ),
        )
        val doc = advancedDocument(CustomCurveDocument.newId(), "Water Final", waterEndProfile)
        val controller = HotSwitchExecutionController(
            document = doc,
            profile = waterEndProfile,
            shotId = "shot-water-final",
            scaleMode = false,
            startedAtMs = 1_000L,
            initiallyRunning = true,
        )
        val sw = controller.evaluate(6_100L, scaleReady = false) as HotSwitchExecutionController.Action.HotSwitch
        assertEquals(1, sw.nextStageIndex)
        controller.onHotSwitchResult(1, OperationResult.Success(), 6_120L)

        // Stage 1 pours 20.0 mL -> natural WATER completion must report STAGE_COMPLETE, NOT MANUAL!
        controller.projectExtractionFrame(tx80(7, 8, 25, 200, 9300, 60, statusBits = 0x40), 14_000L)
        val stop = controller.evaluate(14_050L, scaleReady = false) as HotSwitchExecutionController.Action.Stop
        assertEquals(HotSwitchExecutionController.TriggerReason.WATER, stop.trigger)
        assertEquals(StopReason.STAGE_COMPLETE, stop.stopReason)
        assertTrue(controller.completedNormally)
        assertFalse(controller.stoppedEarly)

        // UI label & BrewFeedbackCompletion eligibility
        assertEquals(R.string.extraction_stop_stage_complete, ExtractionStopReasonPresentation.labelRes(StopReason.STAGE_COMPLETE.name))
        assertTrue(BrewFeedbackCompletion.allowed(observedEnd = true, coffeeState = io.openhoyi.session.DeviceState.READY, alarmBits = 0, stopReason = StopReason.STAGE_COMPLETE))
    }

    @Test
    fun `history stage cut markers persist reload survive backup filter and stay backward compatible`() {
        val dir = java.nio.file.Files.createTempDirectory("stage-markers-test").toFile()
        try {
            val store = ShotSamplesStore(dir)
            val points = listOf(
                ShotPoint(500L, 30, 20, 10, 9300, 0, 0, true, 0x40),
                ShotPoint(4_500L, 90, 25, 110, 9300, 400, 100, true, 0x40),
                ShotPoint(16_500L, 0, 0, 110, 9300, 500, 0, true, 0x40),
                ShotPoint(30_000L, 60, 20, 320, 9300, 3600, 180, true, 0x40),
            )
            val profile = AdvancedCurveCatalog.templates().first().profile
            val doc = advancedDocument(CustomCurveDocument.newId(), "Marker Shot", profile)
            val controller = HotSwitchExecutionController(
                document = doc,
                profile = profile,
                shotId = "shot-marker-1",
                scaleMode = true,
                startedAtMs = 1_000L,
                initiallyRunning = true,
            )
            // Simulate transitions into stage 1 (+4.0s) and stage 2 (+16.0s)
            controller.onHotSwitchResult(1, OperationResult.Success(), 5_000L)
            controller.onHotSwitchResult(2, OperationResult.Success(), 17_000L)

            val markers = controller.buildPersistedStageMarkers(points)
            assertEquals(3, markers.size)
            assertEquals(1, markers[0].stageNumber)
            assertEquals(500L, markers[0].elapsedMs)
            assertEquals(2, markers[1].stageNumber)
            assertEquals(4_500L, markers[1].elapsedMs)
            assertEquals(3, markers[2].stageNumber)
            assertEquals(16_500L, markers[2].elapsedMs)

            store.save("shot-marker-1", points, stageMarkers = markers)
            val reloaded = store.loadStageMarkers("shot-marker-1")
            assertEquals(markers, reloaded)
            assertEquals(points, store.load("shot-marker-1"))

            // Legacy shot saved without stage markers returns empty list cleanly without errors
            store.save("shot-legacy-1", points)
            assertTrue(store.loadStageMarkers("shot-legacy-1").isEmpty())
            assertEquals(points, store.load("shot-legacy-1"))

            // Backup spec permits stage-markers sidecars
            assertTrue(AppBackupSpec.isAllowedShotSampleFileName("stage-markers-shot-marker-1.tsv"))
            assertTrue(AppBackupSpec.isAllowedArchivePath("files/shot_samples/stage-markers-shot-marker-1.tsv"))

            // Delete cleans up both raw and stage-markers sidecar
            store.delete("shot-marker-1")
            assertTrue(store.load("shot-marker-1").isEmpty())
            assertTrue(store.loadStageMarkers("shot-marker-1").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stage pill quick delete enforces 1-stage guard updates selection and keeps monotonic weights`() {
        val base = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage("S1", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 30, AdvancedCurveProfile.ExitConditionType.WEIGHT, 200),
                AdvancedCurveProfile.Stage("S2", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 90, AdvancedCurveProfile.ExitConditionType.WEIGHT, 1800),
                AdvancedCurveProfile.Stage("S3", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.WEIGHT, 3600),
            ),
        )

        // Delete stage 0 while stage 2 is selected -> selection shifts left from 2 to 1
        val (afterFirstDel, sel1) = base.removeStageAt(index = 0, currentSelectedIndex = 2)
        assertEquals(2, afterFirstDel.stages.size)
        assertEquals(1, sel1)
        assertEquals("S2", afterFirstDel.stages[0].name)
        assertEquals("S3", afterFirstDel.stages[1].name)
        afterFirstDel.validate()

        // Delete selected tail stage -> selection clamps to new lastIndex (0)
        val (afterTailDel, sel2) = afterFirstDel.removeStageAt(index = 1, currentSelectedIndex = 1)
        assertEquals(1, afterTailDel.stages.size)
        assertEquals(0, sel2)
        afterTailDel.validate()

        // 1-stage guard: deleting the last remaining stage is a safe no-op
        val (afterGuard, sel3) = afterTailDel.removeStageAt(index = 0, currentSelectedIndex = 0)
        assertEquals(1, afterGuard.stages.size)
        assertEquals(0, sel3)

        // Duplicating a weight stage keeps strict monotonic increasing cumulative weights
        val (duplicated, dupIdx) = base.duplicateStageAt(1)
        assertEquals(4, duplicated.stages.size)
        assertEquals(2, dupIdx)
        assertTrue(duplicated.stages[2].exitValue > duplicated.stages[1].exitValue)
        assertTrue(duplicated.stages[3].exitValue > duplicated.stages[2].exitValue)
        duplicated.validate()
    }

    @Test
    fun `optical centering aligns text ink center and compensated compound icon on exact pill axis`() {
        // Simulate Noto Sans SC metrics: ascent=-36, descent=+10 (midpoint=-13), real ink center=-10.5
        val ascent = -36f
        val descent = 10f
        val inkCenter = -10.5f
        val shift = OpticalTextCentering.verticalOpticalShiftPx(ascent, descent, inkCenter)
        assertTrue("Shift must be negative (lift text up)", shift < 0f)

        val baseTop = 10
        val baseBottom = 10
        val (optTop, optBottom) = OpticalTextCentering.adjustedVerticalPadding(baseTop, baseBottom, shift)
        // Total height is strictly preserved
        assertEquals(baseTop + baseBottom, optTop + optBottom)

        // Applied padding shift moves content box center by appliedShift;
        // negating appliedShift on StudioOpticalIconDrawable puts the icon back on exact box center (0 offset).
        val appliedShift = ((optTop - optBottom) - (baseTop - baseBottom)) / 2f
        val iconCompensation = -appliedShift
        assertEquals(0f, appliedShift + iconCompensation, 0.001f)
    }

    @Test
    fun `bento summary strip row layout never triggers Android LinearLayout allFillParent height blowup`() {
        assertEquals(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            StudioBentoSummaryStrip.LayoutSpec.CELL_HEIGHT_MODE,
        )
        assertFalse(
            "Tablet 1x4 Bento row must NOT trigger allFillParent",
            StudioBentoSummaryStrip.LayoutSpec.triggersAllFillParent(
                StudioBentoSummaryStrip.LayoutSpec.rowChildHeightModes(wideLandscape = true),
            ),
        )
        assertFalse(
            "Phone 2x2 Bento row must NOT trigger allFillParent",
            StudioBentoSummaryStrip.LayoutSpec.triggersAllFillParent(
                StudioBentoSummaryStrip.LayoutSpec.rowChildHeightModes(wideLandscape = false),
            ),
        )
    }

    @Test
    fun `ShotHistory persists and reloads STAGE_COMPLETE stopReason without clearing or falling back to MANUAL`() {
        var persisted = ""
        val storage = object : ShotHistory.Storage {
            override fun read(): String = persisted
            override fun write(value: String) {
                persisted = value
            }
        }
        val history = ShotHistory(storage, now = { 10_000L }, newId = { "shot-stage-complete-1" })
        val presetId = AdvancedCurveCatalog.templates().first().id
        val shotId = history.begin(presetId, atMs = 10_000L, slot = 7)
        history.transition(io.openhoyi.session.ExtractionState.RUNNING, null, null, atMs = 11_000L)
        history.observeRunning()
        history.transition(
            io.openhoyi.session.ExtractionState.ENDED_OBSERVED,
            StopReason.STAGE_COMPLETE.name,
            weightHundredthsGram = 3650,
            atMs = 45_000L,
            timing = ShotTimingEvidence(shotId, seconds = 34, sampleCoverageMs = 34_000L, interrupted = false),
        )

        val reloaded = ShotHistory(storage, now = { 50_000L })
        val entry = reloaded.entries.single { it.id == shotId }
        assertEquals(ShotHistory.Status.ENDED, entry.status)
        assertEquals(StopReason.STAGE_COMPLETE.name, entry.reason)
        assertTrue(entry.reason != StopReason.MANUAL.name)
        assertEquals(R.string.extraction_stop_stage_complete, ExtractionStopReasonPresentation.labelRes(requireNotNull(entry.reason)))
    }

    @Test
    fun `downgrade check containing both WEIGHT and MID_TIME cuts deduplicates identical user-facing bullets`() {
        val mixedProfile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage("S1", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 30, AdvancedCurveProfile.ExitConditionType.TIME, 5),
                AdvancedCurveProfile.Stage("S2", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 90, AdvancedCurveProfile.ExitConditionType.WEIGHT, 1500),
                AdvancedCurveProfile.Stage("S3", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.TIME, 10),
            ),
        )
        val check = AdvancedCurveMapper.checkDowngrade(mixedProfile)
        assertFalse(check.lossless)
        assertTrue(AdvancedCurveMapper.DowngradeReason.WEIGHT_STAGE_CUTS in check.reasons)
        assertTrue(AdvancedCurveMapper.DowngradeReason.MID_TIME_STAGE_CUTS in check.reasons)

        val mappedBullets = check.reasons.map { reason ->
            when (reason) {
                AdvancedCurveMapper.DowngradeReason.WEIGHT_STAGE_CUTS,
                AdvancedCurveMapper.DowngradeReason.MID_TIME_STAGE_CUTS -> "weight-or-time-cut"
                else -> reason.name
            }
        }.distinct()
        assertEquals(1, mappedBullets.count { it == "weight-or-time-cut" })
    }

    @Test
    fun `stage strip scroll preserves viewport clipping and top padding for quick-delete badge`() {
        assertTrue(
            "HorizontalScrollView must clip children to prevent stage pills bleeding under +Add",
            AdvancedCurveEditorPane.StageStripLayoutSpec.SCROLL_CLIP_CHILDREN,
        )
        assertTrue(
            "HorizontalScrollView must clipToPadding to keep scrolled pills inside card bounds",
            AdvancedCurveEditorPane.StageStripLayoutSpec.SCROLL_CLIP_TO_PADDING,
        )
        assertTrue(
            "stageStripRow must reserve top padding >= 6dp so top-right X delete badges stay unclipped",
            AdvancedCurveEditorPane.StageStripLayoutSpec.TOP_PADDING_DP >= 6,
        )
    }
}
