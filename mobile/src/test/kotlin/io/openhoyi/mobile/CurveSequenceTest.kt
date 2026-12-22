package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.CustomCurveStartPolicy
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.session.ExtractionState
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class CurveSequenceTest {
    private fun sampleAutoPour(
        id: String = CurveSequenceDocument.newId(),
        pours: Int = 5,
        waterPerPourMl: Int = 45,
        firstPourMl: Int? = null,
        flowTenths: Int = 40,
        everySec: Int = 30,
        startTempC: Int = 96,
        laterTempC: Int? = 90,
        changeAtPour: Int = 3,
        targetHundredthsGram: Int = 23000,
    ) = CurveSequenceDocument(
        id = id,
        name = "Auto Pour 5x45",
        targetHundredthsGram = targetHundredthsGram,
        mode = CurveSequenceDocument.Mode.AUTO_POUR,
        autoPour = CurveSequenceDocument.AutoPourConfig(
            pours = pours,
            waterPerPourMl = waterPerPourMl,
            firstPourMl = firstPourMl,
            flowTenthsMlPerSecond = flowTenths,
            cycleEverySeconds = everySec,
            startTemperatureC = startTempC,
            laterTemperatureC = laterTempC,
            changeAtPour = changeAtPour,
            doseTenthsGram = 150,
        ),
    )

    @Test
    fun autoPourCompilesValidSlot7FlowRunsAndRoundTripsJson() {
        val doc = sampleAutoPour()
        doc.validate()
        val encoded = doc.encode()
        val decoded = CurveSequenceDocument.decode(encoded)
        assertEquals(doc, decoded)
        assertEquals(225, doc.totalPlannedWaterMl)
        assertEquals(131, doc.estimatedTotalSeconds)
        assertEquals(60, doc.autoPour?.temperatureChangeSeconds)
        assertFalse(doc.hasHighPressureChannelingRisk)

        val runs = doc.buildRuns()
        assertEquals(5, runs.size)
        runs.forEach { run ->
            assertTrue(CustomCurveStartPolicy.permits(run.parameters))
            assertEquals(7, run.parameters.slot)
            assertEquals(45, run.parameters.maximumWaterMl)
            assertEquals(450, run.parameters.firstFlowTenths + run.parameters.secondFlowTenths)
            assertEquals(0, run.parameters.preinfusionSeconds)
        }
        assertEquals(listOf(96, 96, 90, 90, 90), runs.map { it.desiredTemperatureC })
        assertEquals(listOf(null, null, 90, null, null), runs.map { it.stepBoilerTemperatureTo })
    }

    @Test
    fun customGroupDetectsHighPressureChannelingRiskAboveTwoBar() {
        val lowPressureCurve = CustomCurveDocument(
            id = "draft-${UUID.randomUUID()}",
            name = "Gentle Infusion",
            temperatureC = 92,
            targetHundredthsGram = 0,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(15, 400), CustomCurveDocument.Stage(20, 400)),
        )
        val espressoCurve = CustomCurveDocument(
            id = "draft-${UUID.randomUUID()}",
            name = "9 Bar Espresso",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 300)),
        )
        val safeGroup = CurveSequenceDocument(
            id = CurveSequenceDocument.newId(),
            name = "Low Pressure Soak",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
            customGroup = CurveSequenceDocument.CustomGroupConfig(
                steps = listOf(CurveSequenceDocument.GroupStep(lowPressureCurve.id, "Soak", lowPressureCurve, repeatCount = 2, restAfterSeconds = 15)),
            ),
        )
        assertFalse(safeGroup.hasHighPressureChannelingRisk)

        val riskyGroup = CurveSequenceDocument(
            id = CurveSequenceDocument.newId(),
            name = "Risky Espresso Loop",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
            customGroup = CurveSequenceDocument.CustomGroupConfig(
                steps = listOf(
                    CurveSequenceDocument.GroupStep(lowPressureCurve.id, "Pre", lowPressureCurve, repeatCount = 1, restAfterSeconds = 10),
                    CurveSequenceDocument.GroupStep(espressoCurve.id, "Main", espressoCurve, repeatCount = 1, restAfterSeconds = 10),
                ),
            ),
        )
        assertTrue(riskyGroup.hasHighPressureChannelingRisk)
        assertEquals(90, riskyGroup.maxPressureTenthsBar)
    }

    @Test
    fun storeSupportsSaveDeleteSlotClearAndUndo() {
        var persisted: String? = null
        val store = CurveSequenceStore(object : CurveSequenceStore.Storage {
            override fun read(): String? = persisted
            override fun write(value: String) { persisted = value }
        })
        val doc = sampleAutoPour()
        store.save(doc)
        val boundRaw = PresetSlots.bind(doc.id)
        val library = CurveLibrary(
            emptyList(),
            enableCustomPressureExecution = true,
            presetBinding = store::presetBinding,
            sequencesProvider = store::items,
        )
        assertEquals(PresetSlots.Route.Ready(doc.id, 7, true), PresetSlots.route(2, boundRaw, library))
        val runs = doc.buildRuns()
        runs.forEach { run ->
            assertTrue(library.permitsCustomStart(doc.id, run.parameters))
        }
        // Studio cooling alignment between 96 and 90 is also permitted, while forged flow is rejected.
        assertTrue(library.permitsCustomStart(doc.id, runs[2].parameters.copy(temperatureC = 93)))
        assertFalse(library.permitsCustomStart(doc.id, runs[0].parameters.copy(target1 = 75)))

        val deletion = store.delete(doc.id, mapOf(2 to boundRaw), doc)
        assertNull(store.find(doc.id))
        assertEquals(PresetSlots.Route.Missing, PresetSlots.route(2, boundRaw, library))

        assertTrue(store.undo(deletion))
        assertEquals(doc, store.find(doc.id))
        assertEquals(PresetSlots.Route.Ready(doc.id, 7, true), PresetSlots.route(2, boundRaw, library))
    }

    @Test
    fun sequenceControllerOrchestratesPoursRestBoilerStepCumulativeWaterAndStop() {
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 40, everySec = 25, startTempC = 96, laterTempC = 90, changeAtPour = 2, targetHundredthsGram = 11000)
        val runs = doc.buildRuns()
        val controller = SequenceExecutionController(doc, runs, "shot-seq-1", scaleMode = true, totalTargetHundredthsGram = 11000, startedAtMs = 1_000L)
        val empty = ByteFrame(byteArrayOf())

        // Pour 1 active: machine reports 40.0 mL (400 tenths)
        val f1 = controller.projectExtractionFrame(
            ExtractionTelemetry(8, 10, 3, 400, 9600, 40, 64, 0, empty),
            nowMs = 11_000L,
        )
        assertEquals(400, f1.totalWaterTenthsMl)
        assertEquals(10, f1.elapsedSeconds)

        // Pour 1 finishes at 11s -> enters RESTING until 1_000 + 25_000 = 26_000ms without rewriting global boiler!
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 11_000L)
        assertNull(controller.liveStatus(11_000L).steppedBoilerTargetC)
        assertEquals(SequenceExecutionController.Phase.RESTING, controller.phase)
        assertEquals(ExtractionState.RUNNING, controller.effectiveExtractionState)

        // Rest projection preserves 400 tenths cumulative water and zero flow
        val restPoint = requireNotNull(controller.projectRestFrame(
            IdleTelemetry(9400, 12000, 0, 8, 0, 0, 10, 0, empty),
            nowMs = 15_000L,
        ))
        assertEquals(400, restPoint.totalWaterTenthsMl)
        assertEquals(0, restPoint.flowTenthsMlPerSecond)
        assertEquals(14, restPoint.elapsedSeconds)

        // Before 26_000ms, keeps waiting
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(20_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9300),
        )

        // At 26_000ms in Studio Mode while cooling (93C toward 90C), dispatches Pour 2 aligned to 93C!
        val dispatch2 = controller.evaluateRestTick(26_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9300)
        assertTrue(dispatch2 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        val next2 = dispatch2 as SequenceExecutionController.RestTickAction.DispatchNextRun
        assertEquals(1, next2.run.index)
        assertEquals(93, next2.effectiveParameters.temperatureC)
        controller.markNextRunDispatched(1, 26_000L)

        // Pour 2 reports 30.0 mL -> cumulative is 40.0 + 30.0 = 70.0 mL (700 tenths)!
        val f2 = controller.projectExtractionFrame(
            ExtractionTelemetry(8, 7, 3, 300, 9250, 40, 64, 0, empty),
            nowMs = 33_000L,
        )
        assertEquals(700, f2.totalWaterTenthsMl)
        assertEquals(32, f2.elapsedSeconds)

        // Pour 2 finishes -> enters RESTING before Pour 3; user taps STOP during rest -> stops immediately without BLE stop write!
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 36_000L)
        assertEquals(SequenceExecutionController.Phase.RESTING, controller.phase)
        val needsUnderlyingStop = controller.requestStop()
        assertFalse(needsUnderlyingStop)
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, controller.phase)
    }

    @Test
    fun mockRuntimeSimulatesSequencePourAndDrawdownWeight() {
        val doc = sampleAutoPour(pours = 2, waterPerPourMl = 40, flowTenths = 40, everySec = 20, startTempC = 95, laterTempC = 90, changeAtPour = 2)
        val runs = doc.buildRuns()
        val runtime = MockDeviceRuntime { "" }
        runtime.startSequencePour(1_000L, runs[0].parameters, firstPour = true)
        val midPour = runtime.sample(6_000L)
        val midCoffee = midPour.coffee as ExtractionTelemetry
        assertEquals(40, midCoffee.flowTenthsMlPerSecond)
        assertTrue(midCoffee.totalWaterTenthsMl in 190..210)

        // Pour 1 completes at 11_000L (40 mL @ 4.0 mL/s = 10s)
        val endPour = runtime.sample(11_500L)
        assertEquals(ExtractionState.ENDED_OBSERVED, runtime.shotState)
        assertNull(runtime.changeSetting(MachineSettingChange.BrewTemperature(90)))

        // During rest, dripper continues draining smoothly into server
        val w1 = requireNotNull(endPour.scaleObservation).hundredthsGram
        val restSample = runtime.sample(16_000L)
        val w2 = requireNotNull(restSample.scaleObservation).hundredthsGram
        assertTrue(w2 >= w1)
        assertTrue((restSample.coffee as IdleTelemetry).brewTemperatureHundredthsC < 9500)
    }

    @Test
    fun shotHistoryAcceptsPresetAndUserSequenceIdsOnSlot7AndRejectsPhysicalSlots() {
        var raw = ""
        val storage = object : ShotHistory.Storage {
            override fun read(): String = raw
            override fun write(value: String) { raw = value }
        }
        var nextId = 0
        val history = ShotHistory(storage, now = { 1_700_000_000_000L }, newId = { "seq-shot-${++nextId}" })

        // Built-in preset sequence ID on slot 7 succeeds
        val s1 = history.begin("seq-preset-light-five-pour", slot = 7)
        assertEquals("seq-shot-1", s1)
        history.transition(ExtractionState.RUNNING, null, null)
        history.transition(ExtractionState.ENDED_OBSERVED, null, 22_500)

        // User sequence UUID on slot 7 succeeds
        val userSeqId = "seq-00000000-0000-4000-8000-000000000099"
        val s2 = history.begin(userSeqId, slot = 7)
        assertEquals("seq-shot-2", s2)
        history.transition(ExtractionState.ENDED_OBSERVED, null, 21_000)

        // Physical lever slot 1..5 is rejected for sequences
        assertThrows(IllegalArgumentException::class.java) {
            history.begin("seq-preset-light-five-pour", slot = 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            history.begin(userSeqId, slot = 2)
        }
    }

    @Test
    fun idleBridgeKeepsAllFiveChartSeriesUnbrokenAcrossPourEndConfirmationAndRest() {
        val doc = sampleAutoPour(pours = 2, waterPerPourMl = 45, everySec = 10, startTempC = 93, laterTempC = 93, changeAtPour = 2)
        val runs = doc.buildRuns()
        val controller = SequenceExecutionController(doc, runs, "shot-bridge-1", scaleMode = true, totalTargetHundredthsGram = 0, startedAtMs = 1_000L)
        val series = ShotSeries()
        series.begin("shot-bridge-1", 1_000L, doc.id)
        val empty = ByteFrame(byteArrayOf())

        // Pour 1 active telemetry from t=1.2s..3.0s
        for (step in 1..10) {
            val atMs = 1_000L + step * 200L
            val frame = controller.projectExtractionFrame(
                ExtractionTelemetry(8, step / 5, 0, step * 45, 9300 - step * 3, 40, 65, 0, empty),
                nowMs = atMs,
            )
            series.machine(frame, atMs, step * 200, atMs, 350, step * 200, 1L)
        }

        // Pour 1 finishes on hardware at t=3.0s; ExtractionController waits 3s (t=3.0s..6.0s) in POURING while IdleTelemetry arrives!
        for (tick in 1..8) {
            val atMs = 3_000L + tick * 400L
            val idle = IdleTelemetry(9240 - tick * 5, 12000, 0, 8, 0, 0, 10, 0, empty)
            val bridged = requireNotNull(controller.projectRestFrame(idle, atMs))
            assertEquals(450, bridged.totalWaterTenthsMl)
            assertEquals(64, bridged.statusBits)
            series.machine(bridged, atMs, 2000 + tick * 80, atMs, 100, 2000 + tick * 80, 1L)
        }

        // ExtractionController confirms ENDED_OBSERVED at t=6.2s -> enters RESTING, continues bridging until t=11.0s
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 6_200L)
        assertEquals(SequenceExecutionController.Phase.RESTING, controller.phase)
        for (tick in 1..11) {
            val atMs = 6_200L + tick * 400L
            val idle = IdleTelemetry(9180 + tick * 8, 12000, 0, 8, 0, 0, 10, 0, empty)
            val bridged = requireNotNull(controller.projectRestFrame(idle, atMs))
            assertEquals(450, bridged.totalWaterTenthsMl)
            series.machine(bridged, atMs, 2640 + tick * 10, atMs, 10, 2640 + tick * 10, 1L)
        }

        // Pour 2 dispatches and sends live ExtractionTelemetry at t=11.0s..12.2s
        controller.markNextRunDispatched(1, 11_000L)
        for (step in 1..6) {
            val atMs = 11_000L + step * 200L
            val frame = controller.projectExtractionFrame(
                ExtractionTelemetry(8, step / 5, 0, step * 45, 9270, 40, 65, 0, empty),
                nowMs = atMs,
            )
            series.machine(frame, atMs, 2750 + step * 150, atMs, 400, 2750 + step * 150, 1L)
        }

        val chart = FourMetricChartProjection.build(series.points, emptyList(), livePauseBaseline = true, liveFlow = true, includeLiveWeight = true)
        for (metricSeries in chart.series) {
            assertEquals(
                "Expected unbroken single segment for ${metricSeries.metric}",
                1,
                metricSeries.current.size,
            )
        }
    }

    @Test
    fun abortedStartOnFirstOrLaterPourHaltsSequenceInsteadOfSkippingAhead() {
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 45, everySec = 25, startTempC = 96, laterTempC = 90, changeAtPour = 2)
        val runs = doc.buildRuns()

        // Case 1: Pour 1 aborts during preflight tare (underlying -> IDLE before any extraction frame)
        val abortedFirst = SequenceExecutionController(doc, runs, "shot-abort-1", scaleMode = true, totalTargetHundredthsGram = 22500, startedAtMs = 1_000L)
        abortedFirst.onUnderlyingState(ExtractionState.IDLE, nowMs = 3_500L)
        assertEquals(SequenceExecutionController.Phase.ABORTED_IDLE, abortedFirst.phase)
        assertEquals(ExtractionState.IDLE, abortedFirst.effectiveExtractionState)
        assertFalse(abortedFirst.active)
        assertNull(abortedFirst.terminalReason)

        // Case 2: Pour 1 completes -> enters RESTING (no global boiler write) -> Pour 2 aborts -> halts cleanly
        val abortedSecond = SequenceExecutionController(doc, runs, "shot-abort-2", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 1_000L)
        val empty = ByteFrame(byteArrayOf())
        abortedSecond.projectExtractionFrame(ExtractionTelemetry(8, 10, 0, 450, 9600, 40, 65, 0, empty), 11_000L)
        abortedSecond.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 11_000L)
        assertEquals(SequenceExecutionController.Phase.RESTING, abortedSecond.phase)
        assertNull(abortedSecond.liveStatus(12_000L).steppedBoilerTargetC)

        abortedSecond.markNextRunDispatched(1, 26_000L)
        abortedSecond.onUnderlyingState(ExtractionState.IDLE, 27_000L)
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, abortedSecond.phase)
        assertEquals("后续段未启动", abortedSecond.terminalReason)
        assertFalse(abortedSecond.active)
    }

    @Test
    fun stageMarkersAndLiveStatusTrackCumulativeWaterIntervalAndReheat() {
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 45, everySec = 25, startTempC = 93, laterTempC = null)
        val runs = doc.buildRuns()
        val controller = SequenceExecutionController(doc, runs, "shot-markers-1", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 1_000L)
        val series = ShotSeries()
        series.begin("shot-markers-1", 1_000L, doc.id)
        val empty = ByteFrame(byteArrayOf())

        // Pour 1 active frames
        for (step in 1..4) {
            val atMs = 1_000L + step * 500L
            val frame = controller.projectExtractionFrame(ExtractionTelemetry(8, step, 0, step * 110, 9300, 40, 65, 0, empty), atMs)
            series.machine(frame, atMs, null, null, null, null, null)
        }
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 11_000L)
        val duringInterval = controller.liveStatus(16_000L)
        assertEquals(SequenceExecutionController.Phase.RESTING, duringInterval.phase)
        assertEquals(440, duringInterval.cumulativeWaterTenthsMl)
        assertEquals(10, duringInterval.remainingRestSeconds)
        assertNull(duringInterval.waitingTemperatureC)
        assertEquals(listOf(0L), duringInterval.stageStartElapsedMs)

        // Bridge rest frames during interval
        for (tick in 1..6) {
            val atMs = 11_000L + tick * 500L
            val bridged = requireNotNull(controller.projectRestFrame(IdleTelemetry(9050, 12000, 0, 8, 0, 0, 10, 0, empty), atMs))
            series.machine(bridged, atMs, null, null, null, null, null)
        }

        // Interval elapsed, boiler below target -> reheating state
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(26_500L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9000),
        )
        val duringReheat = controller.liveStatus(26_500L)
        assertEquals(0, duringReheat.remainingRestSeconds)
        assertEquals(93, duringReheat.waitingTemperatureC)
        assertEquals(440, duringReheat.cumulativeWaterTenthsMl)

        // Boiler reaches 93C (9300 hundredths) -> Pour 2 dispatches
        val dispatch = controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9300)
        assertTrue(dispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        controller.markNextRunDispatched(1, 30_000L)
        assertEquals(listOf(0L, 29_000L), controller.liveStatus(30_000L).stageStartElapsedMs)

        // Pour 2 active frames -> SequenceStageMarkers.fromPoints detects both #1 and #2
        for (step in 1..3) {
            val atMs = 30_500L + step * 500L
            val frame = controller.projectExtractionFrame(ExtractionTelemetry(8, step, 0, step * 100, 9300, 40, 65, 0, empty), atMs)
            series.machine(frame, atMs, null, null, null, null, null)
        }
        val detected = SequenceStageMarkers.fromPoints(series.points)
        assertEquals(2, detected.size)
        assertEquals(500L, detected[0])
        assertEquals(30_000L, detected[1])

        // Verify intentional cooling (96 -> 90C) dispatches rhythmically at current cooling temperature in Studio Mode
        val coolingDoc = sampleAutoPour(pours = 3, waterPerPourMl = 45, everySec = 25, startTempC = 96, laterTempC = 90, changeAtPour = 2)
        val coolingCtrl = SequenceExecutionController(coolingDoc, coolingDoc.buildRuns(), "shot-cool-1", false, 0, 1_000L)
        coolingCtrl.projectExtractionFrame(ExtractionTelemetry(8, 10, 0, 450, 9600, 40, 65, 0, empty), 11_000L)
        coolingCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 11_000L)
        val coolingDispatch = coolingCtrl.evaluateRestTick(26_500L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9350)
        assertTrue(coolingDispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(94, (coolingDispatch as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)
    }

    @Test
    fun kasuyaTenPourPresetCompilesExpandsAndKeepsFifteenSecondCadence() {
        val preset = CurveSequenceCatalog.Preset.KASUYA_TEN_POUR
        val doc = CurveSequenceDocument(
            id = preset.id,
            name = "粕谷哲十段萃自动手冲",
            targetHundredthsGram = preset.targetHundredthsGram,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = preset.config,
        ).also { it.validate() }

        assertEquals(10, doc.totalRunsCount)
        assertEquals(300, doc.totalPlannedWaterMl)
        assertEquals(156, doc.estimatedTotalSeconds)
        assertEquals("1:15.0", CurveSequencePresentation.ratioText(doc))
        assertFalse(doc.hasHighPressureChannelingRisk)
        assertEquals(R.string.sequence_preset_kasuya_ten_note, CurveSequenceCatalog.preparationNoteRes(doc))
        assertEquals(
            R.string.sequence_preset_kasuya_ten_note,
            CurveSequenceCatalog.preparationNoteRes(doc.copy(id = CurveSequenceDocument.newId())),
        )

        val runs = doc.buildRuns()
        assertEquals(10, runs.size)
        assertEquals(30, runs[0].cyclePeriodSeconds)
        assertEquals(24, runs[0].minRestAfterSeconds)
        for (i in 1..8) {
            assertEquals(15, runs[i].cyclePeriodSeconds)
            assertEquals(9, runs[i].minRestAfterSeconds)
        }
        assertNull(runs[9].cyclePeriodSeconds)
        assertEquals(0, runs[9].minRestAfterSeconds)
        runs.forEach { run ->
            assertTrue(CustomCurveStartPolicy.permits(run.parameters))
            assertEquals(7, run.parameters.slot)
            assertEquals(30, run.parameters.maximumWaterMl)
            assertEquals(95, run.desiredTemperatureC)
            assertEquals(50, run.parameters.target1)
            assertNull(run.stepBoilerTemperatureTo)
        }

        // Expanding a 10-pour AutoPour into CustomGroup must succeed and round-trip JSON cleanly.
        val expanded = doc.toCustomGroupDocument(CurveSequenceDocument.newId())
        assertEquals(CurveSequenceDocument.Mode.CUSTOM_GROUP, expanded.mode)
        assertEquals(10, expanded.customGroup?.steps?.size)
        assertEquals(10, expanded.totalRunsCount)
        assertEquals(expanded, CurveSequenceDocument.decode(expanded.encode()))

        // Verify 15s cadence does not drift when ENDED_OBSERVED arrives 3s after nominal pour completion,
        // while still honoring MIN_SETTLE_SECONDS (4s) if a pour runs close to the cycle boundary.
        val controller = SequenceExecutionController(doc, runs, "shot-kasuya-1", false, 0, startedAtMs = 0L)
        val empty = ByteFrame(byteArrayOf())
        controller.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        // Pour #1 finishes with ~3s idle confirmation delay at 9s -> Pour #2 still starts on beat at 30s!
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(29_500L, coffeeReady = true, studioMode = false, correctedHundredthsC = 9500),
        )
        val dispatch2 = controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = false, correctedHundredthsC = 9500)
        assertTrue(dispatch2 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        controller.markNextRunDispatched(1, 30_000L)

        // Pour #2 (30s..45s cadence): ENDED_OBSERVED arrives at 39s (6s pour + 3s confirm).
        // Settle floor is 39 + 4 = 43s <= 45s -> dispatches on beat at 45s instead of drifting to 48s!
        controller.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 36_000L)
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 39_000L)
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(44_500L, coffeeReady = true, studioMode = false, correctedHundredthsC = 9500),
        )
        val dispatch3 = controller.evaluateRestTick(45_000L, coffeeReady = true, studioMode = false, correctedHundredthsC = 9500)
        assertTrue(dispatch3 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        controller.markNextRunDispatched(2, 45_000L)

        // Pour #3 runs slow and ENDED_OBSERVED arrives at 57s (only 3s before 60s) -> settle floor 57 + 4 = 61s wins.
        controller.projectExtractionFrame(ExtractionTelemetry(8, 12, 0, 300, 9500, 50, 65, 0, empty), 57_000L)
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 57_000L)
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(60_500L, coffeeReady = true, studioMode = false, correctedHundredthsC = 9500),
        )
        val dispatch4 = controller.evaluateRestTick(61_000L, coffeeReady = true, studioMode = false, correctedHundredthsC = 9500)
        assertTrue(dispatch4 is SequenceExecutionController.RestTickAction.DispatchNextRun)
    }

    @Test
    fun studioModeInterPourBrewWaitPreheatsEarlyAndResetsAcrossPours() {
        val preset = CurveSequenceCatalog.Preset.KASUYA_TEN_POUR
        val doc = CurveSequenceDocument(
            id = preset.id,
            name = "粕谷哲十段萃自动手冲",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = preset.config,
        ).also { it.validate() }
        val runs = doc.buildRuns()
        val controller = SequenceExecutionController(doc, runs, "shot-kasuya-preheat", false, 0, startedAtMs = 0L)
        val empty = ByteFrame(byteArrayOf())

        // Pour #1 finishes at 9s; machine global boiler setpoint is still 92C from prior espresso use.
        controller.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertEquals(SequenceExecutionController.Phase.RESTING, controller.phase)

        // Even during the 24s bloom rest (and while temp is still 94.6C), setpoint mismatch (92 != 95)
        // triggers an immediate temporary brewWait(95) so the boiler does not cool back toward 92C.
        assertEquals(
            95,
            controller.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 92,
                correctedHundredthsC = 9460,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x114,
            ),
        )
        assertTrue(controller.markInterPourPreheatRequesting(1, 95))
        assertTrue(controller.hasActiveInterPourPreheat)
        // At-most-once per run: no duplicate request while REQUESTING or ACTIVE.
        assertNull(
            controller.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 92,
                correctedHundredthsC = 9300,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x114,
            ),
        )
        // While brewWait write is still in-flight at 30s, never concurrently dispatch 0x02 start.
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9500, boilerHeatingEnabled = true, firmwareInteger = 0x114),
        )

        controller.markInterPourPreheatResult(1, 95, succeeded = true, unknown = false)
        assertEquals(SequenceExecutionController.InterPourPreheatState.ACTIVE, controller.currentInterPourPreheatState)
        // Below target band -> wait and expose waitingTemperatureC = 95.
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9320, boilerHeatingEnabled = true, firmwareInteger = 0x114),
        )
        assertEquals(95, controller.liveStatus(30_000L).waitingTemperatureC)

        // Once brewWait brings boiler into 95 +/- 1C, Pour #2 dispatches and clears preheat tracking.
        val dispatch2 = controller.evaluateRestTick(34_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9450, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(dispatch2 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        controller.markNextRunDispatched(1, 34_000L)
        assertFalse(controller.hasActiveInterPourPreheat)
        assertEquals(SequenceExecutionController.InterPourPreheatState.NONE, controller.currentInterPourPreheatState)

        // After Pour #2, if global boiler setpoint already matches 95C and temp is in band, skip brewWait.
        controller.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 40_000L)
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 43_000L)
        assertNull(
            controller.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 95,
                correctedHundredthsC = 9480,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x114,
            ),
        )
        // If boiler dips out of band (93.5C), trigger full-speed 96C vented idle boost on demand.
        assertEquals(
            96,
            controller.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 95,
                correctedHundredthsC = 9350,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x114,
            ),
        )
    }

    @Test
    fun studioModeInterPourPreheatFailureUnknownCancelAndSafetyAborts() {
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 30, everySec = 15, startTempC = 95)
        val runs = doc.buildRuns()
        val empty = ByteFrame(byteArrayOf())

        // 1. Unknown brewWait outcome halts sequence immediately as OUTCOME_UNKNOWN with no auto-retry.
        val unknownCtrl = SequenceExecutionController(doc, runs, "shot-unk", false, 0, startedAtMs = 0L)
        unknownCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        unknownCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertTrue(unknownCtrl.markInterPourPreheatRequesting(1, 95))
        unknownCtrl.markInterPourPreheatResult(1, 95, succeeded = false, unknown = true)
        assertEquals(SequenceExecutionController.Phase.OUTCOME_UNKNOWN, unknownCtrl.phase)
        assertEquals("段间预热结果未知", unknownCtrl.terminalReason)
        assertNull(unknownCtrl.pendingInterPourPreheatTarget(true, 92, 9200, true, 0x114))

        // 2. Definite unsent brewWait failure enters cooldown and aborts cleanly once retries (> 2) are exhausted.
        val failedCtrl = SequenceExecutionController(doc, runs, "shot-fail", false, 0, startedAtMs = 0L)
        failedCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        failedCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertTrue(failedCtrl.markInterPourPreheatRequesting(1, 95, 9_000L))
        failedCtrl.markInterPourPreheatResult(1, 95, succeeded = false, unknown = false, nowMs = 9_000L)
        // Inside 2s cooldown: no immediate retry.
        assertNull(failedCtrl.pendingInterPourPreheatTarget(true, 92, 9200, true, 0x114, nowMs = 10_500L))
        // Retry #1 and #2 fail -> exceeds 2 retries -> terminal FAILED.
        assertTrue(failedCtrl.markInterPourPreheatRequesting(1, 95, 11_000L))
        failedCtrl.markInterPourPreheatResult(1, 95, succeeded = false, unknown = false, nowMs = 11_000L)
        assertTrue(failedCtrl.markInterPourPreheatRequesting(1, 95, 13_000L))
        failedCtrl.markInterPourPreheatResult(1, 95, succeeded = false, unknown = false, nowMs = 13_000L)
        assertEquals(SequenceExecutionController.InterPourPreheatState.FAILED, failedCtrl.currentInterPourPreheatState)
        assertNull(failedCtrl.pendingInterPourPreheatTarget(true, 92, 9200, true, 0x114, nowMs = 16_000L))
        val failAbort = failedCtrl.evaluateRestTick(16_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9250, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(failAbort is SequenceExecutionController.RestTickAction.AbortFailed)
        assertEquals("段间预热未发送", failedCtrl.terminalReason)

        // 3. Boiler heating disabled aborts immediately instead of waiting 90s when below target.
        val heatingOffCtrl = SequenceExecutionController(doc, runs, "shot-heat-off", false, 0, startedAtMs = 0L)
        heatingOffCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        heatingOffCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertNull(heatingOffCtrl.pendingInterPourPreheatTarget(true, 92, 9200, boilerHeatingEnabled = false, firmwareInteger = 0x114))
        val heatAbort = heatingOffCtrl.evaluateRestTick(16_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9250, boilerHeatingEnabled = false, firmwareInteger = 0x114)
        assertTrue(heatAbort is SequenceExecutionController.RestTickAction.AbortFailed)
        assertEquals("段间锅炉未开启加热", heatingOffCtrl.terminalReason)

        // 4. Firmware 1.1.4 caps 0x11 brewWait at 96C: 98C target is not sent and aborts cleanly when below target.
        val hotDoc = sampleAutoPour(pours = 3, waterPerPourMl = 30, everySec = 15, startTempC = 98)
        val hotCtrl = SequenceExecutionController(hotDoc, hotDoc.buildRuns(), "shot-hot", false, 0, startedAtMs = 0L)
        hotCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9800, 50, 65, 0, empty), 6_000L)
        hotCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertNull(hotCtrl.pendingInterPourPreheatTarget(true, 92, 9200, boilerHeatingEnabled = true, firmwareInteger = 0x114))
        val hotAbort = hotCtrl.evaluateRestTick(16_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9550, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(hotAbort is SequenceExecutionController.RestTickAction.AbortFailed)
        assertEquals("当前固件段间预热上限 96°C", hotCtrl.terminalReason)

        // 5. Stopping during RESTING consumes active inter-pour preheat once so caller sends brewWait(0).
        val cancelCtrl = SequenceExecutionController(doc, runs, "shot-cancel", false, 0, startedAtMs = 0L)
        cancelCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        cancelCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertTrue(cancelCtrl.markInterPourPreheatRequesting(1, 95))
        cancelCtrl.markInterPourPreheatResult(1, 95, succeeded = true, unknown = false)
        assertFalse(cancelCtrl.requestStop())
        assertTrue(cancelCtrl.consumeInterPourPreheatForCancel())
        assertFalse(cancelCtrl.consumeInterPourPreheatForCancel())
    }

    @Test
    fun intentionalCoolingDoesNotTriggerInterPourBrewWait() {
        val coolingDoc = sampleAutoPour(pours = 4, waterPerPourMl = 45, everySec = 25, startTempC = 96, laterTempC = 90, changeAtPour = 3)
        val runs = coolingDoc.buildRuns()
        val ctrl = SequenceExecutionController(coolingDoc, runs, "shot-cool-preheat", false, 0, startedAtMs = 0L)
        val empty = ByteFrame(byteArrayOf())

        // Pour #1 -> #2 is constant 96C: with 92C global setpoint, brewWait(96) IS requested.
        ctrl.projectExtractionFrame(ExtractionTelemetry(8, 10, 0, 450, 9600, 40, 65, 0, empty), 10_000L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 12_000L)
        assertEquals(96, ctrl.pendingInterPourPreheatTarget(true, 92, 9500, true, 0x114))
        ctrl.markNextRunDispatched(1, 25_000L)

        // Pour #2 -> #3 steps down to 90C: when boiler is still above 90C (94C), never trigger brewWait;
        // keep rhythmic cooling dispatch without altering global boiler setpoint.
        ctrl.projectExtractionFrame(ExtractionTelemetry(8, 10, 0, 450, 9600, 40, 65, 0, empty), 35_000L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 37_000L)
        assertNull(ctrl.pendingInterPourPreheatTarget(true, 96, 9400, true, 0x114))
        val dispatch3 = ctrl.evaluateRestTick(50_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9400, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(dispatch3 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(94, (dispatch3 as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)
    }

    @Test
    fun xBloomLightRoastStepUpAndStepDownUsesTemporaryBrewWaitWithoutStalling() {
        val doc = CurveSequenceCatalog.XBloomPreset.LIGHT_ROAST.buildDocument(
            name = "xBloom Light Roast 浅烘",
            brewNote = "15g light roast pour-over",
        )
        val runs = doc.buildRuns()
        assertEquals(listOf(93, 95, 94, 93), runs.map { it.desiredTemperatureC })
        val empty = ByteFrame(byteArrayOf())

        // Reproduces real-device trace (fw 1.1.3, Studio Mode, global boiler setpoint 93C):
        // Pour #1 (93C) finishes and cold water pulls corrected temp down to 88.3C.
        val ctrl = SequenceExecutionController(doc, runs, "shot-xbloom-light", false, 0, startedAtMs = 0L)
        ctrl.projectExtractionFrame(ExtractionTelemetry(8, 12, 0, 493, 9048, 30, 65, 0, empty), 11_530L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 15_350L)
        assertEquals(SequenceExecutionController.Phase.RESTING, ctrl.phase)
        assertNull(ctrl.liveStatus(15_350L).steppedBoilerTargetC)

        // Pour #1 -> #2 steps UP (93C -> 95C) while boiler dipped to 88.3C: requests full-speed 96C boost.
        assertEquals(
            96,
            ctrl.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 93,
                correctedHundredthsC = 8828,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x113,
            ),
        )
        assertTrue(ctrl.markInterPourPreheatRequesting(1, 96))
        ctrl.markInterPourPreheatResult(1, 96, succeeded = true, unknown = false)

        // At 26.4s (11s rest done) temp is 92.5C -> waits for 95C; before dispatching Pour #2, restores 96 -> 95C.
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            ctrl.evaluateRestTick(26_400L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9250, boilerHeatingEnabled = true, firmwareInteger = 0x113),
        )
        assertEquals(95, ctrl.liveStatus(26_400L).waitingTemperatureC)
        assertEquals(
            95,
            ctrl.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 93,
                correctedHundredthsC = 9430,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x113,
                nowMs = 34_000L,
            ),
        )
        assertTrue(ctrl.markInterPourPreheatRequesting(1, 95, 34_000L))
        ctrl.markInterPourPreheatResult(1, 95, succeeded = true, unknown = false)
        val dispatch2 = ctrl.evaluateRestTick(34_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9430, boilerHeatingEnabled = true, firmwareInteger = 0x113)
        assertTrue(dispatch2 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(95, (dispatch2 as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)
        ctrl.markNextRunDispatched(1, 34_000L)

        // Pour #2 -> #3 steps DOWN (95C -> 94C) after stepping up:
        // Case A: cold-water inflow drops boiler to 91.2C (< 94C - 1C) -> triggers brewWait(94) so it never stalls on 93C global setpoint.
        ctrl.projectExtractionFrame(ExtractionTelemetry(8, 18, 0, 650, 9220, 35, 65, 0, empty), 52_000L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 55_000L)
        assertEquals(
            94,
            ctrl.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 93,
                correctedHundredthsC = 9120,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x113,
            ),
        )
        assertTrue(ctrl.markInterPourPreheatRequesting(2, 94))
        ctrl.markInterPourPreheatResult(2, 94, succeeded = true, unknown = false)
        val dispatch3 = ctrl.evaluateRestTick(66_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9350, boilerHeatingEnabled = true, firmwareInteger = 0x113)
        assertTrue(dispatch3 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(94, (dispatch3 as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)
        ctrl.markNextRunDispatched(2, 66_000L)

        // Pour #3 -> #4 steps DOWN (94C -> 93C): global setpoint is already 93C and temp is 93.2C -> no redundant brewWait, dispatches on time.
        ctrl.projectExtractionFrame(ExtractionTelemetry(8, 18, 0, 650, 9420, 35, 65, 0, empty), 84_000L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 87_000L)
        assertNull(ctrl.pendingInterPourPreheatTarget(true, 93, 9320, true, 0x113))
        val dispatch4 = ctrl.evaluateRestTick(96_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9320, boilerHeatingEnabled = true, firmwareInteger = 0x113)
        assertTrue(dispatch4 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(93, (dispatch4 as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)
        ctrl.markNextRunDispatched(3, 96_000L)

        // Final pour completes cleanly.
        ctrl.projectExtractionFrame(ExtractionTelemetry(8, 17, 0, 600, 9300, 35, 65, 0, empty), 113_000L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 116_000L)
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, ctrl.phase)
        assertEquals("编排完成", ctrl.terminalReason)

        // Case B: step-down after step-up (95C -> 94C) when boiler is still warm at 95.3C (> 94C + 1C):
        // does not fire brewWait and dispatches rhythmically aligned to 95C instead of stalling for passive cooling.
        val warmStepDown = SequenceExecutionController(doc, runs, "shot-xbloom-warm-down", false, 0, startedAtMs = 0L)
        warmStepDown.projectExtractionFrame(ExtractionTelemetry(8, 12, 0, 500, 9300, 30, 65, 0, empty), 12_000L)
        warmStepDown.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 15_000L)
        warmStepDown.markNextRunDispatched(1, 26_000L)
        warmStepDown.projectExtractionFrame(ExtractionTelemetry(8, 18, 0, 650, 9530, 35, 65, 0, empty), 44_000L)
        warmStepDown.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 47_000L)
        assertNull(warmStepDown.pendingInterPourPreheatTarget(true, 93, 9530, true, 0x113))
        val alignedDispatch3 = warmStepDown.evaluateRestTick(58_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9530, boilerHeatingEnabled = true, firmwareInteger = 0x113)
        assertTrue(alignedDispatch3 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(95, (alignedDispatch3 as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)

        // Case C: step-up (93C -> 95C) where temporary brewWait exhausts retries aborts promptly instead of waiting 90s.
        val failedStepUp = SequenceExecutionController(doc, runs, "shot-xbloom-fail", false, 0, startedAtMs = 0L)
        failedStepUp.projectExtractionFrame(ExtractionTelemetry(8, 12, 0, 493, 9048, 30, 65, 0, empty), 11_530L)
        failedStepUp.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 15_350L)
        for (attempt in 0..SequenceExecutionController.MAX_INTER_POUR_RETRIES) {
            val tMs = 15_350L + attempt * SequenceExecutionController.INTER_POUR_RETRY_COOLDOWN_MS
            assertTrue(failedStepUp.markInterPourPreheatRequesting(1, 95, tMs))
            failedStepUp.markInterPourPreheatResult(1, 95, succeeded = false, unknown = false, nowMs = tMs)
        }
        val abort = failedStepUp.evaluateRestTick(26_400L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9394, boilerHeatingEnabled = true, firmwareInteger = 0x113)
        assertTrue(abort is SequenceExecutionController.RestTickAction.AbortFailed)
        assertEquals("段间预热未发送", failedStepUp.terminalReason)
    }

    @Test
    fun interPourClosingFramesRestTelemetryAndScaleJitterKeepFlowAndWaterContinuous() {
        val doc = sampleAutoPour(pours = 2, waterPerPourMl = 45, everySec = 10, startTempC = 93, laterTempC = 93, changeAtPour = 2)
        val runs = doc.buildRuns()
        val controller = SequenceExecutionController(doc, runs, "shot-cont-1", scaleMode = true, totalTargetHundredthsGram = 0, startedAtMs = 1_000L)
        val series = ShotSeries()
        series.begin("shot-cont-1", 1_000L, doc.id)
        val empty = ByteFrame(byteArrayOf())

        // Pre-start frame before Pour #1 opens valve must keep raw non-brewing statusBits
        val preStart = controller.projectExtractionFrame(
            ExtractionTelemetry(8, 0, 0, 0, 9300, 0, 0, 0, empty),
            nowMs = 1_100L,
        )
        assertFalse(preStart.valveOpen)

        // Pour #1 active pouring (t=1.2s..3.0s)
        for (step in 1..10) {
            val atMs = 1_000L + step * 200L
            val frame = controller.projectExtractionFrame(
                ExtractionTelemetry(8, step / 5, 0, step * 45, 9300 - step * 3, 40, 65, 0, empty),
                nowMs = atMs,
            )
            series.machine(frame, atMs, step * 200, atMs, 350, step * 200, 1L)
        }

        // Pour #1 hardware closing frames (valveOpen=false) before idle arrives (t=3.2s..3.6s)
        for (step in 1..2) {
            val atMs = 3_000L + step * 200L
            val closing = controller.projectExtractionFrame(
                ExtractionTelemetry(8, 2, 0, 450, 9260, 0, 0, 0, empty),
                nowMs = atMs,
            )
            assertEquals(64, closing.statusBits)
            assertEquals(450, closing.totalWaterTenthsMl)
            series.machine(closing, atMs, 2000 + step * 10, atMs, 0, 2000 + step * 10, 1L)
        }

        // Enters RESTING at t=3.8s
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 3_800L)
        assertEquals(SequenceExecutionController.Phase.RESTING, controller.phase)

        // Stray ExtractionTelemetry / brewWait frame during RESTING must NOT reset water to 0 or double-count
        val restBrewWait = controller.projectExtractionFrame(
            ExtractionTelemetry(8, 0, 0, 0, 9220, 0, 32, 0, empty),
            nowMs = 4_000L,
        )
        assertEquals(64, restBrewWait.statusBits)
        assertEquals(450, restBrewWait.totalWaterTenthsMl)
        series.machine(restBrewWait, 4_000L, 2030, 4_000L, 0, 2030, 1L)

        // Drawdown rest frames with realistic ±0.10g..±0.20g scale jitter (t=4.4s..10.4s)
        val jitterWeights = listOf(2040, 2030, 2040, 2020, 2030, 2030, 2020, 2040, 2050, 2040, 2050, 2040, 2060, 2050, 2060)
        jitterWeights.forEachIndexed { idx, w ->
            val atMs = 4_400L + idx * 400L
            val idle = IdleTelemetry(9150 + idx * 10, 12000, 0, 8, 0, 0, 10, 0, empty)
            val bridged = requireNotNull(controller.projectRestFrame(idle, atMs))
            series.machine(bridged, atMs, w, atMs, 0, w, 1L)
        }

        // Pour #2 dispatches at t=10.8s; initial pre-valve-open transition frame followed by active pouring
        controller.markNextRunDispatched(1, 10_800L)
        val pour2Opening = controller.projectExtractionFrame(
            ExtractionTelemetry(8, 0, 0, 0, 9300, 0, 0, 0, empty),
            nowMs = 10_800L,
        )
        assertEquals(64, pour2Opening.statusBits)
        assertEquals(450, pour2Opening.totalWaterTenthsMl)
        series.machine(pour2Opening, 10_800L, 2060, 10_800L, 0, 2060, 1L)

        for (step in 1..6) {
            val atMs = 11_000L + step * 200L
            val frame = controller.projectExtractionFrame(
                ExtractionTelemetry(8, step / 5, 0, step * 45, 9290, 40, 65, 0, empty),
                nowMs = atMs,
            )
            series.machine(frame, atMs, 2060 + step * 150, atMs, 400, 2060 + step * 150, 1L)
        }

        val chart = FourMetricChartProjection.build(series.points, emptyList(), livePauseBaseline = true, liveFlow = true, includeLiveWeight = true)
        for (metricSeries in chart.series) {
            assertEquals(
                "Expected unbroken single segment for ${metricSeries.metric}",
                1,
                metricSeries.current.size,
            )
        }
        assertEquals(720, series.points.last().waterTenthsMl)
        assertEquals(2, SequenceStageMarkers.fromPoints(series.points).size)
    }

    @Test
    fun greyBoxGovernorBoostsBrakesToZeroPwmAndCleanlyRestoresBeforeNextPour() {
        val preset = CurveSequenceCatalog.Preset.LIGHT_FIVE
        val doc = CurveSequenceDocument(
            id = preset.id,
            name = "浅烘五段自动手冲",
            targetHundredthsGram = preset.targetHundredthsGram,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = preset.config,
        ).also { it.validate() }
        val runs = doc.buildRuns()
        assertEquals(5, runs.size)
        assertEquals(listOf(0, 0, 0, 0, 0), runs.map { it.parameters.preinfusionSeconds })
        runs.forEach { run ->
            assertTrue(CustomCurveStartPolicy.permits(run.parameters))
            assertEquals(45, run.parameters.maximumWaterMl)
            assertEquals(40, run.parameters.target1)
            assertEquals(93, run.parameters.temperatureC)
        }

        val controller = SequenceExecutionController(doc, runs, "shot-gov-1", scaleMode = true, totalTargetHundredthsGram = 0, startedAtMs = 0L)
        // Simulate Pour #1 (0..9.4s): boiler starts at 93°C and pours 45 mL at ~5 mL/s
        for (step in 0..46) {
            val tMs = step * 200L
            val flow = if (step in 4..43) 5.0 else 0.0
            val temp = 9300 - step * 4
            controller.observeTelemetry(temp, flow, isBrewing = true, boilerSetpointC = 93, nowMs = tMs)
        }
        controller.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 11_000L)
        assertEquals(SequenceExecutionController.Phase.RESTING, controller.phase)

        // Immediately upon entering RESTING below target with deficit, governor requests boost > 93°C (<= 96°C).
        controller.observeRestTemperature(8950, 11_000L, boilerSetpointC = 93)
        val firstCmd = controller.pendingInterPourPreheatTarget(
            studioMode = true,
            boilerSetpointC = 93,
            correctedHundredthsC = 8950,
            boilerHeatingEnabled = true,
            firmwareInteger = 0x114,
            nowMs = 11_000L,
        )
        assertNotNull(firstCmd)
        assertTrue("Expected boost in 94..96°C, got $firstCmd", firstCmd!! in 94..96)
        assertTrue(controller.markInterPourPreheatRequesting(1, firstCmd, 11_000L))
        controller.markInterPourPreheatResult(1, firstCmd, succeeded = true, unknown = false)

        // Anti-chatter dwell (< 2.0s after previous write) must suppress rapid re-writes.
        controller.observeRestTemperature(8980, 12_000L, boilerSetpointC = 93)
        assertNull(
            controller.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 93,
                correctedHundredthsC = 8980,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x114,
                nowMs = 12_000L,
            ),
        )

        // After prolonged high-power heating charges the core, governor commands active 0%-PWM brake (< 93°C).
        for (step in 1..45) {
            val tMs = 12_000L + step * 200L
            controller.observeRestTemperature(9000 + step * 5, tMs, boilerSetpointC = 93)
        }
        val brakeCmd = controller.pendingInterPourPreheatTarget(
            studioMode = true,
            boilerSetpointC = 93,
            correctedHundredthsC = 9225,
            boilerHeatingEnabled = true,
            firmwareInteger = 0x114,
            nowMs = 21_000L,
        )
        assertNotNull(brakeCmd)
        assertTrue("Expected active 0%-PWM brake in 75..92°C, got $brakeCmd", brakeCmd!! in 75..92)
        assertTrue(controller.markInterPourPreheatRequesting(1, brakeCmd, 21_000L))
        controller.markInterPourPreheatResult(1, brakeCmd, succeeded = true, unknown = false)

        // While active brake (88..90°C) is still armed, evaluateRestTick MUST NOT launch 0x02 before restore!
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9280, boilerHeatingEnabled = true, firmwareInteger = 0x114),
        )

        // Inside pre-pour restore window (<= 1.2s before nextRunAtMs=30_000L), governor issues 0 (brewWait cancel)
        // when boilerSetpointC == targetC (93°C) to unconditionally clear firmware S+0xd6 and restore S+0xF0.
        assertEquals(
            0,
            controller.pendingInterPourPreheatTarget(
                studioMode = true,
                boilerSetpointC = 93,
                correctedHundredthsC = 9280,
                boilerHeatingEnabled = true,
                firmwareInteger = 0x114,
                nowMs = 29_000L,
            ),
        )
        assertTrue(controller.markInterPourPreheatRequesting(1, 0, 29_000L))
        controller.markInterPourPreheatResult(1, 0, succeeded = true, unknown = false)
        assertFalse(controller.hasActiveInterPourPreheat)

        // Now dispatch succeeds cleanly at exact 93°C (no +1°C hack on 0x02), with thermal lead
        // enabled because this is a non-cooling continuation with aligned observer and no FAILED preheat.
        val action = controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9280, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(action is SequenceExecutionController.RestTickAction.DispatchNextRun)
        val dispatch = action as SequenceExecutionController.RestTickAction.DispatchNextRun
        assertEquals(1, dispatch.run.index)
        assertEquals(93, dispatch.effectiveParameters.temperatureC)
        assertTrue(dispatch.allowThermalLeadStart)

        // Floor protection: NTC below target - 2.0°C (90.5°C) must keep waiting instead of dispatching cold.
        val floorCtrl = SequenceExecutionController(doc, runs, "shot-floor", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 0L)
        floorCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 11_000L)
        floorCtrl.observeRestTemperature(9050, 30_000L, boilerSetpointC = 93)
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            floorCtrl.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9050, boilerHeatingEnabled = true, firmwareInteger = 0x114),
        )

        // Exhausting bounded retries enters FAILED and never auto-retries further.
        val failCtrl = SequenceExecutionController(doc, runs, "shot-fail", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 0L)
        failCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 11_000L)
        failCtrl.observeRestTemperature(8950, 11_000L, boilerSetpointC = 93)
        for (attempt in 0..SequenceExecutionController.MAX_INTER_POUR_RETRIES) {
            val tMs = 11_000L + attempt * SequenceExecutionController.INTER_POUR_RETRY_COOLDOWN_MS
            val failCmd = requireNotNull(
                failCtrl.pendingInterPourPreheatTarget(true, 93, 8950, true, 0x114, tMs),
            )
            assertTrue(failCtrl.markInterPourPreheatRequesting(1, failCmd, tMs))
            failCtrl.markInterPourPreheatResult(1, failCmd, succeeded = false, unknown = false, nowMs = tMs)
        }
        assertEquals(SequenceExecutionController.InterPourPreheatState.FAILED, failCtrl.currentInterPourPreheatState)
        assertNull(failCtrl.pendingInterPourPreheatTarget(true, 93, 8950, true, 0x114, 20_000L))
    }

    @Test
    fun greyBoxGovernorClosedLoopStabilizes86CAnd93CFivePourWithoutOvershoot() {
        fun simulateClosedLoop(targetC: Int): Pair<Double, Double> {
            val doc = CurveSequenceDocument(
                id = CurveSequenceDocument.newId(),
                name = "${targetC}度五段手冲",
                targetHundredthsGram = 0,
                mode = CurveSequenceDocument.Mode.AUTO_POUR,
                autoPour = CurveSequenceDocument.AutoPourConfig(
                    pours = 5,
                    waterPerPourMl = 45,
                    flowTenthsMlPerSecond = 40,
                    cycleEverySeconds = 30,
                    startTemperatureC = targetC,
                ),
            ).also { it.validate() }
            val runs = doc.buildRuns()
            val ctrl = SequenceExecutionController(doc, runs, "shot-cl-$targetC", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 0L)

            // True plant matching fitted real HOYI thermoblock
            var tNtc = targetC.toDouble()
            var tCore = tNtc + (GreyBoxThermalObserver.K_AMB / GreyBoxThermalObserver.K21) * (tNtc - GreyBoxThermalObserver.T_AMB)
            val pi = FirmwareHeaterPiModel()
            val uBuf = ArrayDeque<Double>().apply { repeat(GreyBoxThermalObserver.U_DELAY_STEPS + 1) { addLast(0.05) } }
            val fBuf = ArrayDeque<Double>().apply { repeat(GreyBoxThermalObserver.F_DELAY_STEPS + 1) { addLast(0.0) } }

            var activeMachineSetpointC = targetC.toDouble()
            var pourElapsedSec = 0.0
            var maxTemp = tNtc
            var tMs = 0L

            while (tMs <= 200_000L && ctrl.active) {
                val isPour = ctrl.phase == SequenceExecutionController.Phase.POURING
                val flow = if (isPour) {
                    when {
                        pourElapsedSec < 0.8 -> 0.0
                        pourElapsedSec < 1.6 -> 3.3
                        pourElapsedSec < 2.6 -> 5.0
                        pourElapsedSec < 7.6 -> 5.5
                        pourElapsedSec < 8.6 -> 4.4
                        else -> 0.0
                    }
                } else 0.0

                val uNow = pi.step(0.2, activeMachineSetpointC, tNtc, isPour, flow)
                uBuf.addLast(uNow)
                val uDel = uBuf.removeFirst()
                fBuf.addLast(flow)
                val fDel = fBuf.removeFirst()
                repeat(2) {
                    val h = 0.1
                    val dh1 = GreyBoxThermalObserver.K_HEAT * uDel - GreyBoxThermalObserver.K_FLOW * fDel * (tCore - GreyBoxThermalObserver.T_IN) -
                        GreyBoxThermalObserver.K12 * (tCore - tNtc) - GreyBoxThermalObserver.K_AMB * (tCore - GreyBoxThermalObserver.T_AMB)
                    val dn1 = GreyBoxThermalObserver.K21 * (tCore - tNtc) - GreyBoxThermalObserver.K_F2 * fDel * (tNtc - GreyBoxThermalObserver.T_IN) -
                        GreyBoxThermalObserver.K_AMB * (tNtc - GreyBoxThermalObserver.T_AMB)
                    val thm = tCore + 0.5 * h * dh1
                    val tnm = tNtc + 0.5 * h * dn1
                    val dh2 = GreyBoxThermalObserver.K_HEAT * uDel - GreyBoxThermalObserver.K_FLOW * fDel * (thm - GreyBoxThermalObserver.T_IN) -
                        GreyBoxThermalObserver.K12 * (thm - tnm) - GreyBoxThermalObserver.K_AMB * (thm - GreyBoxThermalObserver.T_AMB)
                    val dn2 = GreyBoxThermalObserver.K21 * (thm - tnm) - GreyBoxThermalObserver.K_F2 * fDel * (tnm - GreyBoxThermalObserver.T_IN) -
                        GreyBoxThermalObserver.K_AMB * (tnm - GreyBoxThermalObserver.T_AMB)
                    tCore += h * dh2
                    tNtc += h * dn2
                }
                if (tNtc > maxTemp) maxTemp = tNtc

                val correctedHundredths = kotlin.math.round(tNtc * 100.0).toInt()
                ctrl.observeTelemetry(correctedHundredths, flow, isPour, boilerSetpointC = targetC, nowMs = tMs)

                if (isPour) {
                    pourElapsedSec += 0.2
                    if (pourElapsedSec >= 9.4 - 1e-6) {
                        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, tMs)
                        pourElapsedSec = 0.0
                    }
                } else if (ctrl.phase == SequenceExecutionController.Phase.RESTING) {
                    val cmd = ctrl.pendingInterPourPreheatTarget(
                        studioMode = true,
                        boilerSetpointC = targetC,
                        correctedHundredthsC = correctedHundredths,
                        boilerHeatingEnabled = true,
                        firmwareInteger = 0x114,
                        nowMs = tMs,
                    )
                    if (cmd != null) {
                        assertTrue(ctrl.markInterPourPreheatRequesting(ctrl.currentRunIndex + 1, cmd, tMs))
                        ctrl.markInterPourPreheatResult(ctrl.currentRunIndex + 1, cmd, succeeded = true, unknown = false)
                        activeMachineSetpointC = if (cmd == 0) targetC.toDouble() else cmd.toDouble()
                    }
                    val tick = ctrl.evaluateRestTick(tMs, coffeeReady = true, studioMode = true, correctedHundredthsC = correctedHundredths, boilerHeatingEnabled = true, firmwareInteger = 0x114)
                    if (tick is SequenceExecutionController.RestTickAction.DispatchNextRun) {
                        assertEquals(targetC, tick.effectiveParameters.temperatureC)
                        ctrl.markNextRunDispatched(tick.run.index, tMs)
                        pourElapsedSec = 0.0
                    }
                }
                tMs += 200L
            }
            assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, ctrl.phase)
            return (tMs / 1000.0) to (maxTemp - targetC)
        }

        val (dur86, over86) = simulateClosedLoop(86)
        assertTrue("86°C total duration too slow: ${dur86}s", dur86 <= 135.0)
        assertTrue("86°C overshoot exceeded +0.5°C: +${over86}°C", over86 <= 0.50)

        val (dur93, over93) = simulateClosedLoop(93)
        assertTrue("93°C total duration too slow: ${dur93}s", dur93 <= 140.0)
        assertTrue("93°C overshoot exceeded +0.5°C: +${over93}°C", over93 <= 0.50)
    }

    @Test
    fun kasuyaTenPour85CWith93CGlobalBoilerAvoidsFalseBrakeAndCompletesAllTenStages() {
        val kasuya85Config = CurveSequenceCatalog.Preset.KASUYA_TEN_POUR.config.copy(
            startTemperatureC = 85,
            laterTemperatureC = null,
        )
        val doc = CurveSequenceDocument(
            id = CurveSequenceDocument.newId(),
            name = "粕谷哲十段萃 85°C",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = kasuya85Config,
        ).also { it.validate() }
        val runs = doc.buildRuns()
        assertEquals(10, runs.size)
        assertEquals(30, runs[0].cyclePeriodSeconds)
        assertEquals(15, runs[1].cyclePeriodSeconds)

        // Compare two controllers with identical 85°C plant telemetry: one with global boiler = 93°C,
        // one with global boiler = 85°C. During pouring, observer must track run target (85°C),
        // not fall back to global 93°C, so estCore matches and Rest #2 (t=39.2s) never fires a false brake (< 85°C).
        val ctrlGlobal93 = SequenceExecutionController(doc, runs, "shot-k85-g93", false, 0, startedAtMs = 0L)
        val ctrlGlobal85 = SequenceExecutionController(doc, runs, "shot-k85-g85", false, 0, startedAtMs = 0L)

        // Pour #1: 0..6.0s active pour at 5.0 mL/s around 85.2..85.0°C (so at true 85°C setpoint the
        // firmware does NOT trigger 100% forced heating override, whereas falling back to 93°C global
        // setpoint would falsely assume 100% forced heating and overestimate estCore by ~+3.5°C).
        for (step in 0..30) {
            val tMs = step * 200L
            val flow = if (step in 3..28) 5.0 else 0.0
            val temp = 8530 - step
            ctrlGlobal93.observeTelemetry(temp, flow, isBrewing = true, boilerSetpointC = 93, nowMs = tMs)
            ctrlGlobal85.observeTelemetry(temp, flow, isBrewing = true, boilerSetpointC = 85, nowMs = tMs)
        }
        assertEquals(ctrlGlobal85.estimatedCoreC!!, ctrlGlobal93.estimatedCoreC!!, 0.01)

        ctrlGlobal93.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        ctrlGlobal85.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        // Enter Pour #2 at 30.0s (activeBrewWaitTargetC cleared by markNextRunDispatched)
        ctrlGlobal93.markNextRunDispatched(1, 30_000L)
        ctrlGlobal85.markNextRunDispatched(1, 30_000L)

        // Pour #2: 30.0..36.0s active pour at 5.0 mL/s while temperature starts at 85.3°C and cools to 85.0°C,
        // Pour #2 (30.0..36.0s, active pumping): during isBrewing = true, observer must use the current
        // run's 85°C target (not 93°C global boiler) so global 93°C and global 85°C produce identical estCore.
        for (step in 0..30) {
            val tMs = 30_000L + step * 200L
            val flow = if (step in 3..28) 5.0 else 0.0
            val temp = 8530 - step
            ctrlGlobal93.observeTelemetry(temp, flow, isBrewing = true, boilerSetpointC = 93, nowMs = tMs)
            ctrlGlobal85.observeTelemetry(temp, flow, isBrewing = true, boilerSetpointC = 85, nowMs = tMs)
        }
        assertEquals(ctrlGlobal85.estimatedCoreC!!, ctrlGlobal93.estimatedCoreC!!, 0.01)
        assertTrue(
            "Fixed observer estCore should stay near/below 85°C during active 85°C pour, got ${ctrlGlobal93.estimatedCoreC}",
            ctrlGlobal93.estimatedCoreC!! < 86.0,
        )

        // Post-pour 36.0..39.0s idle confirmation window (isBrewing = false, flow = 0):
        // Real 1.1.4/1.1.6 firmware clears S+0xd6=0 on 0x02 START and reverts S+0xF0=S+0xF8 (93°C),
        // so !isBrewing idle confirmation tracks boilerSetpointC (avoiding -2.3°C underestimation
        // and false brewWait(96) boost verified on STM32 Unicorn VM), while when global==85°C it stays cool.
        for (step in 1..15) {
            val tMs = 36_000L + step * 200L
            val temp = 8500 - step * 4
            ctrlGlobal93.observeTelemetry(temp, 0.0, isBrewing = false, boilerSetpointC = 93, nowMs = tMs)
            ctrlGlobal85.observeTelemetry(temp, 0.0, isBrewing = false, boilerSetpointC = 85, nowMs = tMs)
        }

        // Enter short Rest #2 at 39.0s (only 6s until nextRunAtMs = 45.0s); at t = 39.2s temp is 84.4°C.
        // With global=85°C (no S+0xF8 idle heating) it must NOT emit a false 0%-PWM brake (< 85°C).
        ctrlGlobal85.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 39_000L)
        ctrlGlobal85.observeRestTemperature(8440, 39_200L, boilerSetpointC = 85)
        val cmdAt392 = ctrlGlobal85.pendingInterPourPreheatTarget(
            studioMode = true,
            boilerSetpointC = 85,
            correctedHundredthsC = 8440,
            boilerHeatingEnabled = true,
            firmwareInteger = 0x114,
            nowMs = 39_200L,
        )
        assertTrue(
            "Short rest at t=39.2s must NOT emit false 0%-PWM brake (< 85°C), got $cmdAt392",
            cmdAt392 == null || cmdAt392 >= 85,
        )

        // Advance both past the 4.91s heater transport delay under identical 85°C rest setpoint:
        // ctrlGlobal93 must show higher estCore from the 3s S+0xF8=93°C idle-confirmation heating.
        ctrlGlobal93.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 39_000L)
        for (step in 1..20) {
            val tMs = 39_200L + step * 200L
            ctrlGlobal93.observeRestTemperature(8440, tMs, boilerSetpointC = 85)
            ctrlGlobal85.observeRestTemperature(8440, tMs, boilerSetpointC = 85)
        }
        assertTrue(
            "3s S+0xF8=93°C idle confirmation heating must raise estCore above global 85°C after 4.91s transport delay",
            ctrlGlobal93.estimatedCoreC!! > ctrlGlobal85.estimatedCoreC!! + 0.5,
        )

        // Full 10-stage closed-loop simulation at 85°C with global boiler = 93°C (30s + 9x15s)
        // modeling real 1.1.4/1.1.6 idle confirmation revert (S+0xF0 = S+0xF8 = 93°C when !activeFlow and no brewWait)
        // with realistic cold open-dripper flow (5.7 mL/s, T_in = 14°C).
        val clCtrl = SequenceExecutionController(doc, runs, "shot-k85-cl", false, 0, startedAtMs = 0L)
        var tNtc = 85.0
        var tCore = tNtc + (GreyBoxThermalObserver.K_AMB / GreyBoxThermalObserver.K21) * (tNtc - GreyBoxThermalObserver.T_AMB)
        val pi = FirmwareHeaterPiModel()
        val uBuf = ArrayDeque<Double>().apply { repeat(GreyBoxThermalObserver.U_DELAY_STEPS + 1) { addLast(0.05) } }
        val fBuf = ArrayDeque<Double>().apply { repeat(GreyBoxThermalObserver.F_DELAY_STEPS + 1) { addLast(0.0) } }
        var activeBrewWaitC: Double? = null
        var pourElapsedSec = 0.0
        var tMs = 0L
        var dispatchedStages = 1
        var maxTemp = tNtc
        var maxCoreErr = 0.0

        while (tMs <= 260_000L && clCtrl.active) {
            val isPour = clCtrl.phase == SequenceExecutionController.Phase.POURING
            val activeFlow = isPour && pourElapsedSec < 5.4
            val flow = if (activeFlow && pourElapsedSec >= 0.4) 5.7 else 0.0
            val activeMachineSetpointC = if (activeFlow) 85.0 else (activeBrewWaitC ?: 93.0)

            val uNow = pi.step(0.2, activeMachineSetpointC, tNtc, activeFlow, flow)
            uBuf.addLast(uNow)
            val uDel = uBuf.removeFirst()
            fBuf.addLast(flow)
            val fDel = fBuf.removeFirst()
            repeat(2) {
                val h = 0.1
                val tIn = 14.0
                val dh1 = GreyBoxThermalObserver.K_HEAT * uDel - GreyBoxThermalObserver.K_FLOW * fDel * (tCore - tIn) -
                    GreyBoxThermalObserver.K12 * (tCore - tNtc) - GreyBoxThermalObserver.K_AMB * (tCore - GreyBoxThermalObserver.T_AMB)
                val dn1 = GreyBoxThermalObserver.K21 * (tCore - tNtc) - GreyBoxThermalObserver.K_F2 * fDel * (tNtc - tIn) -
                    GreyBoxThermalObserver.K_AMB * (tNtc - GreyBoxThermalObserver.T_AMB)
                val thm = tCore + 0.5 * h * dh1
                val tnm = tNtc + 0.5 * h * dn1
                val dh2 = GreyBoxThermalObserver.K_HEAT * uDel - GreyBoxThermalObserver.K_FLOW * fDel * (thm - tIn) -
                    GreyBoxThermalObserver.K12 * (thm - tnm) - GreyBoxThermalObserver.K_AMB * (thm - GreyBoxThermalObserver.T_AMB)
                val dn2 = GreyBoxThermalObserver.K21 * (thm - tnm) - GreyBoxThermalObserver.K_F2 * fDel * (tnm - tIn) -
                    GreyBoxThermalObserver.K_AMB * (tnm - GreyBoxThermalObserver.T_AMB)
                tCore += h * dh2
                tNtc += h * dn2
            }
            if (tNtc > maxTemp) maxTemp = tNtc

            val correctedHundredths = kotlin.math.round(tNtc * 100.0).toInt()
            clCtrl.observeTelemetry(correctedHundredths, flow, activeFlow, boilerSetpointC = 93, nowMs = tMs)
            clCtrl.estimatedCoreC?.let { est ->
                val err = kotlin.math.abs(est - tCore)
                if (err > maxCoreErr) maxCoreErr = err
            }

            if (isPour) {
                pourElapsedSec += 0.2
                if (pourElapsedSec >= 8.4 - 1e-6) {
                    clCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, tMs)
                    pourElapsedSec = 0.0
                }
            } else if (clCtrl.phase == SequenceExecutionController.Phase.RESTING) {
                val cmd = clCtrl.pendingInterPourPreheatTarget(
                    studioMode = true,
                    boilerSetpointC = 93,
                    correctedHundredthsC = correctedHundredths,
                    boilerHeatingEnabled = true,
                    firmwareInteger = 0x114,
                    nowMs = tMs,
                )
                if (cmd != null) {
                    assertTrue(clCtrl.markInterPourPreheatRequesting(clCtrl.currentRunIndex + 1, cmd, tMs))
                    clCtrl.markInterPourPreheatResult(clCtrl.currentRunIndex + 1, cmd, succeeded = true, unknown = false, nowMs = tMs)
                    activeBrewWaitC = if (cmd == 0) null else cmd.toDouble()
                }
                val tick = clCtrl.evaluateRestTick(tMs, coffeeReady = true, studioMode = true, correctedHundredthsC = correctedHundredths, boilerHeatingEnabled = true, firmwareInteger = 0x114)
                if (tick is SequenceExecutionController.RestTickAction.DispatchNextRun) {
                    assertTrue(tick.allowThermalLeadStart)
                    clCtrl.markNextRunDispatched(tick.run.index, tMs)
                    activeBrewWaitC = null
                    dispatchedStages++
                    pourElapsedSec = 0.0
                }
            }
            tMs += 200L
        }
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, clCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_COMPLETED, clCtrl.terminalReason)
        assertEquals(10, dispatchedStages)
        assertTrue("Observer estCore drifted too far from true core: ${maxCoreErr}°C", maxCoreErr <= 1.5)
        assertTrue("85°C 10-pour overshoot exceeded +1.5°C: +${maxTemp - 85.0}°C", maxTemp - 85.0 <= 1.50)
        assertTrue("85°C 10-pour duration stalled: ${tMs / 1000.0}s", tMs / 1000.0 <= 185.0)
    }

    @Test
    fun overdueLowTemperatureUnlocksPrePourRestoreAndBoostsThenRestoresCleanly() {
        val doc = sampleAutoPour(pours = 4, waterPerPourMl = 30, flowTenths = 50, everySec = 15, startTempC = 85, laterTempC = null)
        val runs = doc.buildRuns()
        val ctrl = SequenceExecutionController(doc, runs, "shot-overdue-boost", false, 0, startedAtMs = 0L)

        // Pour #1 completes at 9s -> nextRunAtMs = 15_000L.
        // Boiler cools during pour & rest so core is genuinely cold by pre-pour restore window.
        for (step in 0..30) {
            ctrl.observeTelemetry(8520 - step, 5.0, isBrewing = true, boilerSetpointC = 93, nowMs = step * 200L)
        }
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        for (step in 0..25) {
            ctrl.observeRestTemperature(8480 - step * 4, 9_000L + step * 200L, boilerSetpointC = 85)
        }

        // At 14.0s (inside 1.2s pre-pour restore window), brewWait(85) completes -> sets prePourRestoreComplete = true.
        assertEquals(
            85,
            ctrl.pendingInterPourPreheatTarget(true, 93, 8380, true, 0x114, nowMs = 14_000L),
        )
        assertTrue(ctrl.markInterPourPreheatRequesting(1, 85, 14_000L))
        ctrl.markInterPourPreheatResult(1, 85, succeeded = true, unknown = false, nowMs = 14_000L)

        // Before due time (14.5s), pre-pour restore holds steady (returns null).
        assertNull(ctrl.pendingInterPourPreheatTarget(true, 93, 8360, true, 0x114, nowMs = 14_500L))

        // Overdue (15.5s > 15.0s) but still inside 2s anti-chatter dwell after 14.0s restore:
        // must respect MIN_COMMAND_DWELL_MS and NOT chatter early.
        for (step in 1..20) {
            ctrl.observeRestTemperature(8380 - step * 4, 14_000L + step * 100L, boilerSetpointC = 93)
        }
        assertNull(ctrl.pendingInterPourPreheatTarget(true, 93, 8304, true, 0x114, nowMs = 15_500L))

        // Once 2s dwell expires (16.0s >= 14.0s + 2.0s) and still overdue below start floor (83.04°C):
        // must unlock prePourRestoreComplete and emit active boost (> 85°C)!
        val overdueBoost = ctrl.pendingInterPourPreheatTarget(true, 93, 8304, true, 0x114, nowMs = 16_000L)
        assertNotNull("Expected overdue active boost above 85°C", overdueBoost)
        assertTrue("Expected boost > 85°C, got $overdueBoost", overdueBoost!! > 85)
        assertTrue(ctrl.markInterPourPreheatRequesting(1, overdueBoost, 16_000L))
        ctrl.markInterPourPreheatResult(1, overdueBoost, succeeded = true, unknown = false, nowMs = 16_000L)

        // Within 2s dwell after overdue boost, must NOT chatter.
        assertNull(ctrl.pendingInterPourPreheatTarget(true, 93, 8310, true, 0x114, nowMs = 17_000L))

        // While boost (> 85°C) is armed, evaluateRestTick must wait for restore to 85°C.
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            ctrl.evaluateRestTick(18_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8380, boilerHeatingEnabled = true, firmwareInteger = 0x114),
        )

        // Once temperature recovers into start window (83.80°C with aligned observer), restore back to 85°C immediately.
        ctrl.observeRestTemperature(8380, 18_000L, boilerSetpointC = 93)
        assertEquals(
            85,
            ctrl.pendingInterPourPreheatTarget(true, 93, 8380, true, 0x114, nowMs = 18_000L),
        )
        assertTrue(ctrl.markInterPourPreheatRequesting(1, 85, 18_000L))
        ctrl.markInterPourPreheatResult(1, 85, succeeded = true, unknown = false, nowMs = 18_000L)

        // After restore completes, Pour #2 dispatches cleanly!
        val dispatch = ctrl.evaluateRestTick(18_200L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8380, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(dispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertTrue((dispatch as SequenceExecutionController.RestTickAction.DispatchNextRun).allowThermalLeadStart)
    }

    @Test
    fun boundaryRaceSetsThermalLeadForAlignedNonCoolingWhileKeepingCoolingUnalignedAndFailedStrict() {
        // 1. Non-cooling continuation at 84.02°C (atSteadyTarget == true) with aligned observer -> allowThermalLeadStart = true.
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 30, flowTenths = 50, everySec = 15, startTempC = 85, laterTempC = null)
        val ctrl = SequenceExecutionController(doc, doc.buildRuns(), "shot-lead-race", false, 0, startedAtMs = 0L)
        ctrl.observeTelemetry(8450, 5.0, isBrewing = true, boilerSetpointC = 93, nowMs = 6_000L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        ctrl.observeRestTemperature(8402, 15_000L, boilerSetpointC = 93)
        val alignedDispatch = ctrl.evaluateRestTick(15_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8402, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(alignedDispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertTrue((alignedDispatch as SequenceExecutionController.RestTickAction.DispatchNextRun).allowThermalLeadStart)

        // 2. Unaligned observer (uninitialized or > 0.80°C innovation) -> allowThermalLeadStart = false.
        val uninitCtrl = SequenceExecutionController(doc, doc.buildRuns(), "shot-lead-uninit", false, 0, startedAtMs = 0L)
        uninitCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        val uninitDispatch = uninitCtrl.evaluateRestTick(15_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8402, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(uninitDispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertFalse((uninitDispatch as SequenceExecutionController.RestTickAction.DispatchNextRun).allowThermalLeadStart)

        // 3. Exhausted preheat FAILED state -> allowThermalLeadStart = false even at 84.02°C.
        val failedCtrl = SequenceExecutionController(doc, doc.buildRuns(), "shot-lead-failed", false, 0, startedAtMs = 0L)
        failedCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        failedCtrl.observeRestTemperature(8402, 15_000L, boilerSetpointC = 93)
        for (attempt in 0..SequenceExecutionController.MAX_INTER_POUR_RETRIES) {
            val tMs = 9_000L + attempt * SequenceExecutionController.INTER_POUR_RETRY_COOLDOWN_MS
            assertTrue(failedCtrl.markInterPourPreheatRequesting(1, 85, tMs))
            failedCtrl.markInterPourPreheatResult(1, 85, succeeded = false, unknown = false, nowMs = tMs)
        }
        val failedDispatch = failedCtrl.evaluateRestTick(15_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8402, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(failedDispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertFalse((failedDispatch as SequenceExecutionController.RestTickAction.DispatchNextRun).allowThermalLeadStart)

        // 4. Intentional cooling step-down -> allowThermalLeadStart = false.
        val coolingDoc = sampleAutoPour(pours = 3, waterPerPourMl = 45, everySec = 25, startTempC = 96, laterTempC = 90, changeAtPour = 2)
        val coolingCtrl = SequenceExecutionController(coolingDoc, coolingDoc.buildRuns(), "shot-lead-cool", false, 0, startedAtMs = 0L)
        coolingCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 10_000L)
        coolingCtrl.observeRestTemperature(9000, 25_000L, boilerSetpointC = 96)
        val coolDispatch = coolingCtrl.evaluateRestTick(25_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9000, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(coolDispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertFalse((coolDispatch as SequenceExecutionController.RestTickAction.DispatchNextRun).allowThermalLeadStart)
    }

    @Test
    fun preTransportSubPourRejectionRollsBackToRestingWithTimeoutAndSafetyGuards() {
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 30, flowTenths = 50, everySec = 15, startTempC = 85, laterTempC = null)
        val runs = doc.buildRuns()
        val empty = ByteFrame(byteArrayOf())

        // 1. Synchronous prepareStart rejection keeps Phase.RESTING when device READY/no-alarm/heating-on,
        // then re-dispatches cleanly once ready, and times out past 90s.
        val syncCtrl = SequenceExecutionController(doc, runs, "shot-sync-reject", false, 0, startedAtMs = 0L)
        syncCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 8500, 50, 65, 0, empty), 6_000L)
        syncCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertTrue(syncCtrl.onSyncDispatchRejected(nowMs = 15_000L, canRetryInRest = true))
        assertEquals(SequenceExecutionController.Phase.RESTING, syncCtrl.phase)
        assertEquals(0, syncCtrl.currentRunIndex)
        assertEquals(85, syncCtrl.liveStatus(15_000L).waitingTemperatureC)
        // Past 90s timeout (15_000 + 90_001 = 105_001) -> terminates cleanly with timeout reason.
        assertFalse(syncCtrl.onSyncDispatchRejected(nowMs = 105_001L, canRetryInRest = true))
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, syncCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_INTER_POUR_TEMP_TIMEOUT, syncCtrl.terminalReason)

        // Sync rejection when device not READY / alarm / heating off does NOT retry.
        val unsafeSyncCtrl = SequenceExecutionController(doc, runs, "shot-sync-unsafe", false, 0, startedAtMs = 0L)
        unsafeSyncCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertFalse(unsafeSyncCtrl.onSyncDispatchRejected(nowMs = 15_000L, canRetryInRest = false))
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, unsafeSyncCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_NEXT_RUN_CONDITIONS_NOT_MET, unsafeSyncCtrl.terminalReason)

        // 2. Async GATT beforeDispatch rejection rolls back from POURING -> RESTING, preserves run index,
        // stage markers, and 90s deadline, then succeeds on re-dispatch.
        val asyncCtrl = SequenceExecutionController(doc, runs, "shot-async-reject", false, 0, startedAtMs = 0L)
        asyncCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 8500, 50, 65, 0, empty), 6_000L)
        asyncCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        asyncCtrl.observeRestTemperature(8402, 15_000L, boilerSetpointC = 93)
        asyncCtrl.markNextRunDispatched(1, 15_000L)
        assertEquals(SequenceExecutionController.Phase.POURING, asyncCtrl.phase)
        assertEquals(1, asyncCtrl.currentRunIndex)

        asyncCtrl.onUnderlyingState(
            underlying = ExtractionState.IDLE,
            nowMs = 15_100L,
            startRejectedBeforeTransport = true,
            canRetryInRest = true,
        )
        assertEquals(SequenceExecutionController.Phase.RESTING, asyncCtrl.phase)
        assertEquals(0, asyncCtrl.currentRunIndex)
        assertEquals(listOf(0L), asyncCtrl.liveStatus(15_100L).stageStartElapsedMs)
        assertEquals(85, asyncCtrl.liveStatus(15_100L).waitingTemperatureC)

        // Re-dispatch succeeds after temperature recovers.
        asyncCtrl.observeRestTemperature(8480, 18_000L, boilerSetpointC = 93)
        val retryDispatch = asyncCtrl.evaluateRestTick(18_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8480, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(retryDispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)
        asyncCtrl.markNextRunDispatched(1, 18_000L)
        asyncCtrl.onUnderlyingState(ExtractionState.RUNNING, 18_100L)
        assertEquals(SequenceExecutionController.Phase.POURING, asyncCtrl.phase)
        assertEquals(1, asyncCtrl.currentRunIndex)
        assertEquals(listOf(0L, 18_000L), asyncCtrl.liveStatus(18_100L).stageStartElapsedMs)

        // 3. Async rejection past 90s deadline terminates with timeout instead of looping forever.
        val asyncTimeoutCtrl = SequenceExecutionController(doc, runs, "shot-async-timeout", false, 0, startedAtMs = 0L)
        asyncTimeoutCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        asyncTimeoutCtrl.markNextRunDispatched(1, 105_000L)
        asyncTimeoutCtrl.onUnderlyingState(
            underlying = ExtractionState.IDLE,
            nowMs = 105_100L,
            startRejectedBeforeTransport = true,
            canRetryInRest = true,
        )
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, asyncTimeoutCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_INTER_POUR_TEMP_TIMEOUT, asyncTimeoutCtrl.terminalReason)

        // 4. OUTCOME_UNKNOWN NEVER rolls back or retries, regardless of flags.
        val unknownCtrl = SequenceExecutionController(doc, runs, "shot-async-unknown", false, 0, startedAtMs = 0L)
        unknownCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        unknownCtrl.markNextRunDispatched(1, 15_000L)
        unknownCtrl.onUnderlyingState(
            underlying = ExtractionState.OUTCOME_UNKNOWN,
            nowMs = 15_100L,
            startRejectedBeforeTransport = true,
            canRetryInRest = true,
        )
        assertEquals(SequenceExecutionController.Phase.OUTCOME_UNKNOWN, unknownCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_SUB_RUN_UNKNOWN, unknownCtrl.terminalReason)

        // 5. Async rejection when canRetryInRest == false (not READY / alarm / heating off) does NOT roll back.
        val unsafeAsyncCtrl = SequenceExecutionController(doc, runs, "shot-async-unsafe", false, 0, startedAtMs = 0L)
        unsafeAsyncCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        unsafeAsyncCtrl.markNextRunDispatched(1, 15_000L)
        unsafeAsyncCtrl.onUnderlyingState(
            underlying = ExtractionState.IDLE,
            nowMs = 15_100L,
            startRejectedBeforeTransport = true,
            canRetryInRest = false,
        )
        assertEquals(SequenceExecutionController.Phase.ENDED_OBSERVED, unsafeAsyncCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_NEXT_RUN_NOT_STARTED, unsafeAsyncCtrl.terminalReason)
    }

    @Test
    fun transientUnsentBrewWaitFailureRetriesBoundedAfterCooldownWhileUnknownNeverRetries() {
        val doc = sampleAutoPour(pours = 3, waterPerPourMl = 30, flowTenths = 50, everySec = 15, startTempC = 85, laterTempC = null)
        val runs = doc.buildRuns()

        // Case A: Initial brewWait(85) and Retry #1 fail transiently (unsent); Retry #2 succeeds -> cup continues!
        val recoverCtrl = SequenceExecutionController(doc, runs, "shot-retry-ok", false, 0, startedAtMs = 0L)
        recoverCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        recoverCtrl.observeRestTemperature(8460, 9_200L, boilerSetpointC = 93)

        // Attempt 1 at 9.2s fails (unsent).
        assertEquals(85, recoverCtrl.pendingInterPourPreheatTarget(true, 93, 8460, true, 0x114, nowMs = 9_200L))
        assertTrue(recoverCtrl.markInterPourPreheatRequesting(1, 85, 9_200L))
        recoverCtrl.markInterPourPreheatResult(1, 85, succeeded = false, unknown = false, nowMs = 9_200L)
        assertNotEquals(SequenceExecutionController.InterPourPreheatState.FAILED, recoverCtrl.currentInterPourPreheatState)

        // Inside 2s cooldown (< 11.2s): blocked.
        assertNull(recoverCtrl.pendingInterPourPreheatTarget(true, 93, 8460, true, 0x114, nowMs = 11_199L))
        assertFalse(recoverCtrl.markInterPourPreheatRequesting(1, 85, 11_199L))

        // At 11.2s (Retry #1): allowed, fails again.
        assertEquals(85, recoverCtrl.pendingInterPourPreheatTarget(true, 93, 8460, true, 0x114, nowMs = 11_200L))
        assertTrue(recoverCtrl.markInterPourPreheatRequesting(1, 85, 11_200L))
        recoverCtrl.markInterPourPreheatResult(1, 85, succeeded = false, unknown = false, nowMs = 11_200L)
        assertNotEquals(SequenceExecutionController.InterPourPreheatState.FAILED, recoverCtrl.currentInterPourPreheatState)

        // Inside second 2s cooldown (< 13.2s): blocked.
        assertNull(recoverCtrl.pendingInterPourPreheatTarget(true, 93, 8460, true, 0x114, nowMs = 13_199L))

        // At 13.2s (Retry #2): allowed and succeeds!
        assertEquals(85, recoverCtrl.pendingInterPourPreheatTarget(true, 93, 8460, true, 0x114, nowMs = 13_200L))
        assertTrue(recoverCtrl.markInterPourPreheatRequesting(1, 85, 13_200L))
        recoverCtrl.markInterPourPreheatResult(1, 85, succeeded = true, unknown = false, nowMs = 13_200L)
        assertEquals(SequenceExecutionController.InterPourPreheatState.ACTIVE, recoverCtrl.currentInterPourPreheatState)

        val dispatch = recoverCtrl.evaluateRestTick(15_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8450, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(dispatch is SequenceExecutionController.RestTickAction.DispatchNextRun)

        // Case B: Exceeding 2 retries (> 2 retries = 3 consecutive unsent failures) enters terminal FAILED and aborts.
        val exhaustCtrl = SequenceExecutionController(doc, runs, "shot-retry-exhaust", false, 0, startedAtMs = 0L)
        exhaustCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        exhaustCtrl.observeRestTemperature(8250, 9_200L, boilerSetpointC = 93)
        for (attempt in 0..SequenceExecutionController.MAX_INTER_POUR_RETRIES) {
            val tMs = 9_200L + attempt * SequenceExecutionController.INTER_POUR_RETRY_COOLDOWN_MS
            val cmd = requireNotNull(exhaustCtrl.pendingInterPourPreheatTarget(true, 93, 8250, true, 0x114, nowMs = tMs))
            assertTrue(exhaustCtrl.markInterPourPreheatRequesting(1, cmd, tMs))
            exhaustCtrl.markInterPourPreheatResult(1, cmd, succeeded = false, unknown = false, nowMs = tMs)
        }
        assertEquals(SequenceExecutionController.InterPourPreheatState.FAILED, exhaustCtrl.currentInterPourPreheatState)
        assertNull(exhaustCtrl.pendingInterPourPreheatTarget(true, 93, 8250, true, 0x114, nowMs = 20_000L))
        val abort = exhaustCtrl.evaluateRestTick(15_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 8250, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(abort is SequenceExecutionController.RestTickAction.AbortFailed)
        assertEquals(SequenceExecutionController.REASON_INTER_POUR_PREHEAT_NOT_SENT, exhaustCtrl.terminalReason)

        // Case C: Unknown outcome NEVER retries and halts immediately as OUTCOME_UNKNOWN.
        val unknownCtrl = SequenceExecutionController(doc, runs, "shot-retry-unknown", false, 0, startedAtMs = 0L)
        unknownCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertTrue(unknownCtrl.markInterPourPreheatRequesting(1, 85, 9_200L))
        unknownCtrl.markInterPourPreheatResult(1, 85, succeeded = false, unknown = true, nowMs = 9_200L)
        assertEquals(SequenceExecutionController.Phase.OUTCOME_UNKNOWN, unknownCtrl.phase)
        assertEquals(SequenceExecutionController.REASON_INTER_POUR_PREHEAT_UNKNOWN, unknownCtrl.terminalReason)
        assertNull(unknownCtrl.pendingInterPourPreheatTarget(true, 93, 8250, true, 0x114, nowMs = 20_000L))
    }

    @Test
    fun decentFilter3_15gPresetValidatesAndRoundsTripsThroughShareCodecAndQr() {
        val doc = CurveSequenceCatalog.DecentPreset.FILTER3_15G.buildDocument(
            name = "Filter3 15g 手冲",
            brewNote = "改编自 DE1 Filter3（22g→15g 缩放，非官方）：原 0.75 mL/s 按最低 1.0 mL/s 配段间停顿保持 216 mL 节奏；Wet 1b 后摇匀，末段等滴滤。粗研磨。",
        )
        doc.validate()
        assertEquals("seq-preset-decent-filter3-15g", doc.id)
        assertEquals(150, doc.doseTenthsGram)
        assertEquals(5, doc.totalRunsCount)
        assertEquals(216, doc.totalPlannedWaterMl)
        assertEquals(240, doc.estimatedTotalSeconds)

        val runs = doc.buildRuns()
        assertEquals(listOf(94, 92, 92, 90, 88), runs.map { it.desiredTemperatureC })
        assertEquals(listOf(51, 23, 22, 45, 75), runs.map { it.plannedWaterMl })
        assertEquals(listOf(34, 10, 10, 10, 10), runs.map { it.parameters.target1 })
        assertEquals(listOf(30, 7, 8, 15, 0), runs.map { it.minRestAfterSeconds })

        val shareUrl = CurveShareCodec.encodeShareUrl(doc)
        val decoded = CurveShareCodec.decodeAnyImportInput(shareUrl) as DecodedCurveShare.Sequence
        assertEquals(doc.name, decoded.document.name)
        assertEquals(doc.totalPlannedWaterMl, decoded.document.totalPlannedWaterMl)
        assertEquals(doc.buildRuns().map { it.desiredTemperatureC }, decoded.document.buildRuns().map { it.desiredTemperatureC })
        assertEquals(doc.buildRuns().map { it.plannedWaterMl }, decoded.document.buildRuns().map { it.plannedWaterMl })

        val qr = CurveQrMatrix.encode(shareUrl)
        assertTrue(qr.size in 21..177)

        // Cooling step-down from 94C -> 92C must dispatch rhythmically without waiting to cool down.
        val ctrl = SequenceExecutionController(doc, runs, "shot-filter3-15g", false, 0, startedAtMs = 0L)
        ctrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 15_000L)
        assertNull(ctrl.pendingInterPourPreheatTarget(true, 94, 9350, true, 0x114, nowMs = 15_500L))
        val dispatch2 = ctrl.evaluateRestTick(45_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9350, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(dispatch2 is SequenceExecutionController.RestTickAction.DispatchNextRun)
        assertEquals(94, (dispatch2 as SequenceExecutionController.RestTickAction.DispatchNextRun).effectiveParameters.temperatureC)
    }
}
