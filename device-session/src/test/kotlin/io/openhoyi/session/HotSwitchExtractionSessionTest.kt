package io.openhoyi.session

import io.openhoyi.protocol.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class HotSwitchExtractionSessionTest {
    private fun frame80(sec: Int, pressureTenths: Int = 90, waterTenths: Int = 100): ExtractionTelemetry =
        ExtractionTelemetry(8, sec, pressureTenths, waterTenths, 9300, 20, 0x40, 0, ByteFrame(ByteArray(13)))

    @Test fun hotSwitchDispatchesWhileExtractingWithoutFreshIdleAndRejectsWrongGeneration() {
        var now = 0L
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        val session = DeviceSession(DeviceRole.COFFEE, object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                calls += Triple(generation, token, operation); return true
            }
            override fun close(generation: Long) = Unit
        }, { now }, customCurveStartPermit = { true })

        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun complete(result: OperationResult = OperationResult.Success()) {
            val call = calls.last(); session.onComplete(call.first, call.second, result)
        }
        session.connect("AA:BB:CC:DD:EE:FF", CoffeeAuthentication(LocalDateTime.of(2026, 12, 31, 12, 0), "123456"))
        complete()
        complete(OperationResult.Success(listOf(
            CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
            CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
        )))
        complete(); complete()
        val settings = bytes("830114FD5D007D0F350019006E")
        settings[settings.lastIndex] = settings.dropLast(1).fold(0) { acc, b -> acc xor (b.toInt() and 255) }.toByte()
        session.onNotification(session.generation, KnownGatt.coffeeNotify, settings)
        session.onNotification(session.generation, KnownGatt.coffeeNotify,
            bytes("400024542F1C770B00000000000000190321AF"))
        assertEquals(DeviceState.READY, session.state)

        // Advance clock past idle freshness window to simulate mid-extraction (no recent 0x40).
        now = 10_000L
        val p6 = HotSwitchFrameBuilder.build(HotSwitchStageMode.PRESSURE_CONSTANT, 60, 93, 60)
        var res: OperationResult? = null
        val before = calls.size
        session.hotSwitchExtraction(p6, "AA:BB:CC:DD:EE:FF", session.generation) { res = it }
        assertEquals(before + 1, calls.size)
        assertArrayEquals(CoffeeCommands.start(p6).frame.toByteArray(), (calls.last().third as GattOperation.Write).bytes)
        complete()
        assertTrue(res is OperationResult.Success)

        // Wrong generation is rejected with zero GATT write.
        var wrongGenRes: OperationResult? = null
        val beforeWrong = calls.size
        session.hotSwitchExtraction(p6, "AA:BB:CC:DD:EE:FF", session.generation + 1) { wrongGenRes = it }
        assertEquals(beforeWrong, calls.size)
        assertTrue(wrongGenRes is OperationResult.Failed)

        // Unsafe pressure frame (firstDurationSeconds=0) is rejected.
        var unsafeRes: OperationResult? = null
        session.hotSwitchExtraction(p6.copy(firstDurationSeconds = 0), "AA:BB:CC:DD:EE:FF", session.generation) { unsafeRes = it }
        assertEquals(beforeWrong, calls.size)
        assertTrue(unsafeRes is OperationResult.Failed)
    }

    @Test fun extractionControllerStitchesElapsedAcrossHotSwitchSoTargetStopIsNotBlocked() {
        var now = 1_000L
        val hotSwitches = mutableListOf<StartParameters>()
        var stopCount = 0
        val coffee = object : CoffeeControl {
            override val ready: Boolean = true
            override fun prepareStart(parameters: StartParameters): Boolean = true
            override fun startConditionsValid(parameters: StartParameters): Boolean = true
            override fun start(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                done(OperationResult.Success())
            }
            override fun hotSwitch(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                hotSwitches += parameters
                done(OperationResult.Success())
            }
            override fun stop(done: (OperationResult) -> Unit) {
                stopCount++
                done(OperationResult.Success())
            }
        }
        val scale = object : ScaleControl {
            override val ready: Boolean = true
            override val startAllowed: Boolean = true
            override val capabilities: ScaleCapabilities = ScaleObservationDecoder.bookooCapabilities
            override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                done(OperationResult.Success())
            }
        }
        val controller = ExtractionController(coffee, scale, { now })
        controller.weight(WeightReading(100, now))

        val p9 = HotSwitchFrameBuilder.build(HotSwitchStageMode.PRESSURE_CONSTANT, 90, 93, 100)
        assertTrue(controller.start(p9, targetHundredthsGram = 3600, compensationHundredthsGram = 0))
        now = 1_100L
        controller.weight(WeightReading(0, now))
        assertEquals(ExtractionState.RUNNING, controller.state)

        // Run 5 seconds in stage 1 (9 bar)
        now = 6_100L
        controller.machineFrame(frame80(sec = 5, pressureTenths = 90, waterTenths = 300), now)
        controller.weight(WeightReading(2500, now))
        assertEquals(ExtractionState.RUNNING, controller.state)

        // Hot-switch to 6 bar; firmware resets sec -> 0 on subsequent 0x80 frames.
        val p6 = HotSwitchFrameBuilder.build(HotSwitchStageMode.PRESSURE_CONSTANT, 60, 93, 70)
        assertTrue(controller.hotSwitch(p6))
        assertEquals(1, hotSwitches.size)
        assertEquals(1, controller.hotSwitchCount)

        // 3 seconds into stage 2 -> stitched elapsed is 5 + 3 = 8s >= 7s minimum gate!
        now = 9_100L
        controller.machineFrame(frame80(sec = 0, pressureTenths = 60, waterTenths = 10), 6_300L.coerceAtLeast(now - 1000))
        controller.machineFrame(frame80(sec = 3, pressureTenths = 60, waterTenths = 120), now)
        controller.weight(WeightReading(3600, now))

        assertEquals(ExtractionState.STOP_REQUESTED, controller.state)
        assertEquals(StopReason.TARGET_WEIGHT, controller.stopReason)
        assertEquals(1, stopCount)
    }

    @Test fun preflightTareBaselineWithZeroTargetEstablishesDisplayBaselineWithoutUnderlyingTargetStop() {
        var now = 1_000L
        var tareCount = 0
        var startCount = 0
        var stopCount = 0
        var scaleReady = true
        val coffee = object : CoffeeControl {
            override val ready: Boolean = true
            override fun prepareStart(parameters: StartParameters): Boolean = true
            override fun startConditionsValid(parameters: StartParameters): Boolean = true
            override fun start(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                startCount++
                done(OperationResult.Success())
            }
            override fun stop(done: (OperationResult) -> Unit) {
                stopCount++
                done(OperationResult.Success())
            }
        }
        val scale = object : ScaleControl {
            override val ready: Boolean get() = scaleReady
            override val startAllowed: Boolean = true
            override val capabilities: ScaleCapabilities = ScaleObservationDecoder.bookooCapabilities
            override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                tareCount++
                done(OperationResult.Success())
            }
        }
        val controller = ExtractionController(coffee, scale, { now })
        controller.weight(WeightReading(12_300, now)) // 123g cup on scale

        val stage0 = HotSwitchFrameBuilder.build(HotSwitchStageMode.FLOW, 30, 93, 180)
        assertTrue(
            controller.start(
                parameters = stage0,
                targetHundredthsGram = 0,
                compensationHundredthsGram = 0,
                suppressAutomaticTare = false,
                allowThermalLeadStart = false,
                requirePreflightTareBaseline = true,
            ) { true },
        )
        // Must run pre-start tare BEFORE sending coffee start frame!
        assertEquals(ExtractionState.STARTING, controller.state)
        assertTrue(controller.preparingScale)
        assertEquals(1, tareCount)
        assertEquals(0, startCount)

        // Post-tare zero reading arrives -> coffee starts and confirmedDisplayBaseline is established!
        now = 1_300L
        controller.weight(WeightReading(5, now))
        assertEquals(ExtractionState.RUNNING, controller.state)
        assertEquals(1, startCount)
        val baseline = controller.displayTareBaseline
        assertNotNull("displayTareBaseline must be established even when target==0", baseline)
        assertEquals(5, baseline!!.baselineHundredthsGram)
        assertEquals(controller.displayShotSerial, baseline.shotSerial)

        // Advance past 15s and 50g beverage weight -> NO redundant +1.5s tare and NO underlying target stop!
        now = 4_000L
        controller.tick()
        assertEquals(1, tareCount)
        now = 16_000L
        controller.machineFrame(frame80(sec = 15, pressureTenths = 90, waterTenths = 600), now)
        controller.weight(WeightReading(5_005, now))
        controller.tick()
        assertEquals(ExtractionState.RUNNING, controller.state)
        assertEquals(0, stopCount)

        // True scale disconnect mid-shot still safely stops with SCALE_UNAVAILABLE.
        scaleReady = false
        now = 16_500L
        controller.tick()
        assertEquals(ExtractionState.STOP_REQUESTED, controller.state)
        assertEquals(StopReason.SCALE_UNAVAILABLE, controller.stopReason)
        assertEquals(1, stopCount)
    }
}
