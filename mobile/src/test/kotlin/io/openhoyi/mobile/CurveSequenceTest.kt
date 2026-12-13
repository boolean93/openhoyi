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

        // 2. Definite brewWait failure does not auto-retry and aborts promptly when temperature is not ready.
        val failedCtrl = SequenceExecutionController(doc, runs, "shot-fail", false, 0, startedAtMs = 0L)
        failedCtrl.projectExtractionFrame(ExtractionTelemetry(8, 6, 0, 300, 9500, 50, 65, 0, empty), 6_000L)
        failedCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 9_000L)
        assertTrue(failedCtrl.markInterPourPreheatRequesting(1, 95))
        failedCtrl.markInterPourPreheatResult(1, 95, succeeded = false, unknown = false)
        assertNull(failedCtrl.pendingInterPourPreheatTarget(true, 92, 9200, true, 0x114))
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

        // Case C: step-up (93C -> 95C) where temporary brewWait fails aborts promptly instead of waiting 90s.
        val failedStepUp = SequenceExecutionController(doc, runs, "shot-xbloom-fail", false, 0, startedAtMs = 0L)
        failedStepUp.projectExtractionFrame(ExtractionTelemetry(8, 12, 0, 493, 9048, 30, 65, 0, empty), 11_530L)
        failedStepUp.onUnderlyingState(ExtractionState.ENDED_OBSERVED, 15_350L)
        assertTrue(failedStepUp.markInterPourPreheatRequesting(1, 95))
        failedStepUp.markInterPourPreheatResult(1, 95, succeeded = false, unknown = false)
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

        // Now dispatch succeeds cleanly at exact 93°C (no +1°C hack on 0x02).
        val action = controller.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9280, boilerHeatingEnabled = true, firmwareInteger = 0x114)
        assertTrue(action is SequenceExecutionController.RestTickAction.DispatchNextRun)
        val dispatch = action as SequenceExecutionController.RestTickAction.DispatchNextRun
        assertEquals(1, dispatch.run.index)
        assertEquals(93, dispatch.effectiveParameters.temperatureC)
        assertFalse(dispatch.allowThermalLeadStart)

        // Floor protection: NTC below target - 2.0°C (90.5°C) must keep waiting instead of dispatching cold.
        val floorCtrl = SequenceExecutionController(doc, runs, "shot-floor", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 0L)
        floorCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 11_000L)
        floorCtrl.observeRestTemperature(9050, 30_000L, boilerSetpointC = 93)
        assertEquals(
            SequenceExecutionController.RestTickAction.KeepWaiting,
            floorCtrl.evaluateRestTick(30_000L, coffeeReady = true, studioMode = true, correctedHundredthsC = 9050, boilerHeatingEnabled = true, firmwareInteger = 0x114),
        )

        // Failed write must never auto-retry.
        val failCtrl = SequenceExecutionController(doc, runs, "shot-fail", scaleMode = false, totalTargetHundredthsGram = 0, startedAtMs = 0L)
        failCtrl.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 11_000L)
        failCtrl.observeRestTemperature(8950, 11_000L, boilerSetpointC = 93)
        val failCmd = requireNotNull(
            failCtrl.pendingInterPourPreheatTarget(true, 93, 8950, true, 0x114, 11_000L),
        )
        assertTrue(failCtrl.markInterPourPreheatRequesting(1, failCmd, 11_000L))
        failCtrl.markInterPourPreheatResult(1, failCmd, succeeded = false, unknown = false)
        assertNull(failCtrl.pendingInterPourPreheatTarget(true, 93, 8950, true, 0x114, 15_000L))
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
}
