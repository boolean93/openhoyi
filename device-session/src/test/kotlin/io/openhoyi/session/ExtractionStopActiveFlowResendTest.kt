package io.openhoyi.session

import io.openhoyi.protocol.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class ExtractionStopActiveFlowResendTest {
    private val profile = StartParameters(false, false, 3, 7, 93, 180, false, 5, 20, 90, 60, 0, 200, 8, 400, 210, 0)
    private val raw = ByteFrame(byteArrayOf())
    private fun activeFrame(elapsedSec: Int = 40, statusBits: Int = 0x40) =
        ExtractionTelemetry(8, elapsedSec, 72, 988, 8900, 21, statusBits, 0x5d, raw)
    private val idleFrame = IdleTelemetry(9230, 12900, 0, 0, 0, 0, 24, 0, raw)

    private inner class Fixture {
        var now = 0L
        var ready = true
        var scaleReady = true
        var starts = 0
        var stops = 0
        var deferStop = false
        var stopCallback: ((OperationResult) -> Unit)? = null
        var nextStopResult: OperationResult = OperationResult.Success()
        val resends = mutableListOf<StopResendEvent>()
        var throwInObserver = false
        var onObserverCallback: (() -> Unit)? = null

        val coffee = object : CoffeeControl {
            override val ready get() = this@Fixture.ready
            override fun prepareStart(parameters: StartParameters) = ready
            override fun startConditionsValid(parameters: StartParameters) = ready
            override fun start(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                if (!runCatching(beforeDispatch).getOrDefault(false)) {
                    done(OperationResult.Failed("caller rejected")); return
                }
                starts++; done(OperationResult.Success())
            }
            override fun stop(done: (OperationResult) -> Unit) {
                stops++
                if (deferStop) stopCallback = done else done(nextStopResult)
            }
        }
        val scale = object : ScaleControl {
            override val ready get() = scaleReady
            override val startAllowed = true
            override val capabilities = ScaleCapabilities(weight = true, tare = true, validatedWeightControl = true)
            override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                done(if (beforeDispatch()) OperationResult.Success() else OperationResult.Failed("guard rejected"))
            }
        }
        val controller = ExtractionController(coffee, scale, { now }, { null }) { event ->
            resends += event
            onObserverCallback?.invoke()
            if (throwInObserver) error("simulated log sink failure")
        }

        fun startWeightShot(targetHundredthsGram: Int = 4500) {
            controller.weight(WeightReading(0, now))
            assertTrue(controller.start(profile, targetHundredthsGram, 0))
            now += 10
            controller.weight(WeightReading(0, now))
            assertEquals(ExtractionState.RUNNING, controller.state)
        }
    }

    @Test
    fun inFlightFrameUnder200MsDoesNotResend_thenFirstPostStopActiveFrameResendsAndSettles() {
        val f = Fixture()
        f.startWeightShot(4500)
        f.now = 40_000L
        f.controller.machineFrame(activeFrame(40), f.now)
        f.now = 40_483L
        f.controller.weight(WeightReading(4503, f.now))
        assertEquals(ExtractionState.STOP_REQUESTED, f.controller.state)
        assertEquals(StopReason.TARGET_WEIGHT, f.controller.stopReason)
        assertEquals(1, f.stops)

        // In-flight frames at +3ms and +199ms must not trigger a resend.
        f.now = 40_486L
        f.controller.machineFrame(activeFrame(40), f.now)
        f.now = 40_682L
        f.controller.machineFrame(activeFrame(40), f.now)
        assertEquals(1, f.stops)
        assertTrue(f.resends.isEmpty())

        // Fresh active frame at +221ms proves the machine is still pouring -> resend #1.
        f.now = 40_704L
        f.controller.machineFrame(activeFrame(41), f.now)
        assertEquals(2, f.stops)
        assertEquals(ExtractionState.STOP_REQUESTED, f.controller.state)
        assertEquals(StopReason.TARGET_WEIGHT, f.controller.stopReason)
        assertEquals(listOf(StopResendEvent(1, StopReason.TARGET_WEIGHT, 221L)), f.resends)

        // Machine now stops and reports IdleTelemetry past the 2800ms confirmation window.
        f.now = 43_600L
        f.controller.machineFrame(idleFrame, f.now)
        assertEquals(ExtractionState.ENDED_OBSERVED, f.controller.state)
        assertEquals(StopReason.TARGET_WEIGHT, f.controller.stopReason)
        assertFalse(f.controller.displayOutcomeWasUnknown)
        assertEquals(2, f.stops)
    }

    @Test
    fun capsAutomaticResendsAtThreeAndAllowsExplicitManualRetryAfterTimeout() {
        val f = Fixture()
        f.startWeightShot(4500)
        f.now = 40_000L
        f.controller.machineFrame(activeFrame(40), f.now)
        f.controller.weight(WeightReading(4500, f.now))
        assertEquals(1, f.stops)

        // 3 automatic resends spaced by 200ms while machine keeps reporting valveOpen=true.
        for (i in 1..3) {
            f.now += 200L
            f.controller.machineFrame(activeFrame(40 + i), f.now)
            assertEquals(1 + i, f.stops)
            assertEquals(ExtractionState.STOP_REQUESTED, f.controller.state)
        }
        assertEquals(3, f.resends.size)
        assertEquals(listOf(1, 2, 3), f.resends.map { it.resendNumber })

        // Further active frames do not exceed the cap of 3 automatic resends.
        f.now += 200L
        f.controller.machineFrame(activeFrame(44), f.now)
        f.now += 200L
        f.controller.machineFrame(activeFrame(44), f.now)
        assertEquals(4, f.stops)
        assertEquals(3, f.resends.size)

        // Confirmation timeout (5000ms after the 3rd resend write at 40_600) enters OUTCOME_UNKNOWN.
        f.now = 45_599L
        f.controller.tick()
        assertEquals(ExtractionState.STOP_REQUESTED, f.controller.state)
        f.now = 45_600L
        f.controller.tick()
        assertEquals(ExtractionState.OUTCOME_UNKNOWN, f.controller.state)
        assertTrue(f.controller.displayOutcomeWasUnknown)

        // Active frames during OUTCOME_UNKNOWN never trigger automatic resends.
        f.now = 45_800L
        f.controller.machineFrame(activeFrame(45), f.now)
        assertEquals(4, f.stops)

        // Explicit manualStop from OUTCOME_UNKNOWN resets the budget and can stop again.
        f.controller.manualStop()
        assertEquals(5, f.stops)
        assertEquals(ExtractionState.STOP_REQUESTED, f.controller.state)
        assertEquals(StopReason.MANUAL, f.controller.stopReason)
        f.now = 46_000L
        f.controller.machineFrame(activeFrame(46), f.now)
        assertEquals(6, f.stops)
        assertEquals(StopResendEvent(1, StopReason.MANUAL, 200L), f.resends.last())
    }

    @Test
    fun sparseFramesPastTwoSecondWindowCannotExtendStopTimeout() {
        val f = Fixture()
        f.startWeightShot(4500)
        f.now = 10_000L
        f.controller.machineFrame(activeFrame(10), f.now)
        f.controller.manualStop()
        assertEquals(1, f.stops)

        // Stray active frame arrives at +2000ms (at/past the 2s automatic resend window).
        f.now = 12_000L
        f.controller.machineFrame(activeFrame(12), f.now)
        assertEquals(1, f.stops)
        assertTrue(f.resends.isEmpty())

        // Still reaches OUTCOME_UNKNOWN at the original +5000ms deadline.
        f.now = 15_000L
        f.controller.tick()
        assertEquals(ExtractionState.OUTCOME_UNKNOWN, f.controller.state)
    }

    @Test
    fun neverResendsOnClosedValveBrewWaitDuplicateTimestampInFlightOrFailedWrite() {
        // 1. Closed valve, brewWait, duplicate timestamp, and in-flight stop write.
        val f = Fixture()
        f.startWeightShot(4500)
        f.now = 10_000L
        f.controller.machineFrame(activeFrame(10), f.now)
        f.deferStop = true
        f.controller.manualStop()
        assertEquals(1, f.stops)

        // Stop write still in flight -> no resend even past 200ms.
        f.now = 10_300L
        f.controller.machineFrame(activeFrame(10), f.now)
        assertEquals(1, f.stops)

        // Complete initial stop write at 10_300.
        f.stopCallback!!(OperationResult.Success())
        f.deferStop = false

        // valveOpen=false (statusBits=0x00 and preheat-only 0x20) never trigger resend.
        f.now = 10_600L
        f.controller.machineFrame(activeFrame(11, statusBits = 0x00), f.now)
        f.now = 10_900L
        f.controller.machineFrame(activeFrame(11, statusBits = 0x20), f.now)
        assertEquals(1, f.stops)

        // Duplicate / older active timestamp cannot trigger resend.
        f.now = 11_000L
        f.controller.machineFrame(activeFrame(11, statusBits = 0x40), 10_300L)
        assertEquals(1, f.stops)

        // Active bloom pause frame (valveOpen=true, brewWait=true, 0x60) does trigger resend.
        f.now = 11_100L
        f.controller.machineFrame(activeFrame(11, statusBits = 0x60), f.now)
        assertEquals(2, f.stops)

        // 2. Failed or Unknown stop write transitions straight to OUTCOME_UNKNOWN without resend.
        for (failure in listOf(OperationResult.Failed("write failed"), OperationResult.Unknown("write unknown"))) {
            val f2 = Fixture()
            f2.startWeightShot(4500)
            f2.now = 10_000L
            f2.controller.machineFrame(activeFrame(10), f2.now)
            f2.nextStopResult = failure
            f2.controller.manualStop()
            assertEquals(ExtractionState.OUTCOME_UNKNOWN, f2.controller.state)
            f2.now = 10_300L
            f2.controller.machineFrame(activeFrame(10), f2.now)
            assertEquals(1, f2.stops)
            assertTrue(f2.resends.isEmpty())
        }

        // 3. Failed or Unknown automatic resend write enters OUTCOME_UNKNOWN and stops resending.
        for (failure in listOf(OperationResult.Failed("resend failed"), OperationResult.Unknown("resend unknown"))) {
            val f3 = Fixture()
            f3.startWeightShot(4500)
            f3.now = 10_000L
            f3.controller.machineFrame(activeFrame(10), f3.now)
            f3.controller.manualStop()
            assertEquals(1, f3.stops)
            f3.nextStopResult = failure
            f3.now = 10_250L
            f3.controller.machineFrame(activeFrame(10), f3.now)
            assertEquals(2, f3.stops)
            assertEquals(ExtractionState.OUTCOME_UNKNOWN, f3.controller.state)
            assertTrue(f3.controller.displayOutcomeWasUnknown)
            f3.now = 10_500L
            f3.controller.machineFrame(activeFrame(11), f3.now)
            assertEquals(2, f3.stops)
            assertEquals(1, f3.resends.size)
        }

        // 4. Coffee disconnect during STOP_REQUESTED enters OUTCOME_UNKNOWN and never resends on reconnect.
        val f4 = Fixture()
        f4.startWeightShot(4500)
        f4.now = 10_000L
        f4.controller.machineFrame(activeFrame(10), f4.now)
        f4.controller.manualStop()
        f4.ready = false
        f4.now = 10_100L
        f4.controller.tick()
        assertEquals(ExtractionState.OUTCOME_UNKNOWN, f4.controller.state)
        f4.ready = true
        f4.now = 10_300L
        f4.controller.machineFrame(activeFrame(10), f4.now)
        assertEquals(1, f4.stops)
        assertTrue(f4.resends.isEmpty())

        // 5. Reentrant settlement inside onStopResend cancels the resend dispatch.
        val f5 = Fixture()
        f5.startWeightShot(4500)
        f5.now = 10_000L
        f5.controller.machineFrame(activeFrame(10), f5.now)
        f5.controller.manualStop()
        f5.onObserverCallback = { f5.controller.machineIdle() }
        f5.now = 10_250L
        f5.controller.machineFrame(activeFrame(10), f5.now)
        assertEquals(ExtractionState.ENDED_OBSERVED, f5.controller.state)
        assertEquals(1, f5.stops)
    }

    @Test
    fun scaleUnavailableStopResendsOnActiveFlowAndObserverFailureIsIsolated() {
        val f = Fixture()
        f.throwInObserver = true
        f.startWeightShot(4500)
        f.now = 10_000L
        f.controller.machineFrame(activeFrame(10), f.now)
        f.scaleReady = false
        f.controller.scaleDisconnected()
        assertEquals(StopReason.SCALE_UNAVAILABLE, f.controller.stopReason)
        assertEquals(1, f.stops)

        f.now = 10_250L
        f.controller.machineFrame(activeFrame(10), f.now)
        assertEquals(2, f.stops)
        assertEquals(StopReason.SCALE_UNAVAILABLE, f.controller.stopReason)
        assertEquals(ExtractionState.STOP_REQUESTED, f.controller.state)
        assertEquals(1, f.resends.size)
    }

    @Test
    fun queuedDeviceSessionResendsExactStopFrameThroughGuardedDriver() {
        val startHex = CoffeeCommands.start(profile).frame.hex()
        var now = 0L
        val writes = mutableListOf<GattOperation.Write>()
        lateinit var session: DeviceSession
        val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                when (operation) {
                    is GattOperation.Connect -> session.onComplete(generation, token, OperationResult.Success())
                    GattOperation.Discover -> session.onComplete(
                        generation, token,
                        OperationResult.Success(
                            listOf(
                                CharacteristicInfo(KnownGatt.coffeeWrite, true, true, false, false),
                                CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
                            )
                        )
                    )
                    is GattOperation.RequestMtu -> session.onComplete(generation, token, OperationResult.Success())
                    is GattOperation.Subscribe -> session.onComplete(generation, token, OperationResult.Success())
                    is GattOperation.Read -> session.onComplete(generation, token, OperationResult.Success())
                    is GattOperation.Write -> {
                        writes += operation
                        session.onComplete(generation, token, OperationResult.Success())
                    }
                }
                return true
            }
            override fun close(generation: Long) = Unit
        }
        session = DeviceSession(
            DeviceRole.COFFEE, driver, { now },
            wallClock = { LocalDateTime.of(2026, 12, 2, 10, 31, 16) },
            legacyVerifiedStartFrames = setOf(startHex),
        )
        session.connect("AA:BB:CC:DD:EE:01", CoffeeAuthentication(LocalDateTime.of(2026, 12, 2, 10, 31, 16), "123456"))
        session.onNotification(
            session.generation,
            KnownGatt.coffeeNotify,
            ByteFrame("830114bc5c14823c3c001802fa".chunked(2).map { it.toInt(16).toByte() }.toByteArray()).toByteArray()
        )
        session.onNotification(
            session.generation,
            KnownGatt.coffeeNotify,
            ByteFrame("400024c732bb0000000000000000001803486e".chunked(2).map { it.toInt(16).toByte() }.toByteArray()).toByteArray()
        )
        assertEquals(DeviceState.READY, session.state)

        val scale = object : ScaleControl {
            override val ready = false
            override val startAllowed = true
            override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) = error("no tare")
        }
        val controller = ExtractionController(CoffeeSessionControl(session), scale, { now })
        assertTrue(controller.start(profile, 0, 0))
        assertEquals(ExtractionState.RUNNING, controller.state)

        now = 1_000L
        controller.machineFrame(activeFrame(1), now)
        controller.manualStop()
        assertEquals(ExtractionState.STOP_REQUESTED, controller.state)
        val stopWritesBefore = writes.filter { it.bytes.contentEquals(CoffeeCommands.stop(7).frame.toByteArray()) }
        assertEquals(1, stopWritesBefore.size)

        now = 1_221L
        controller.machineFrame(activeFrame(1), now)
        val stopWritesAfter = writes.filter { it.bytes.contentEquals(CoffeeCommands.stop(7).frame.toByteArray()) }
        assertEquals(2, stopWritesAfter.size)
        assertTrue(stopWritesAfter.all { it.endpoint == KnownGatt.coffeeWrite && it.withResponse })
    }
}
