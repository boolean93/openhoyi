package io.openhoyi.session

import io.openhoyi.protocol.CoffeeCommands
import io.openhoyi.protocol.StartParameters
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

/** Verifies Studio Mode thermal lead isolation and pre-transport rejection classification. */
class ThermalLeadAndPreTransportRejectTest {
    private val pour85C = StartParameters(
        pressureLogic = false,
        variableFlowLogic = true,
        segmentCount = 2,
        slot = 7,
        temperatureC = 85,
        maximumWaterMl = 30,
        firstSegmentFlowMode = true,
        preinfusionSeconds = 0,
        target1 = 50,
        target2 = 50,
        target3 = 0,
        target4 = 0,
        firstFlowTenths = 150,
        firstDurationSeconds = 0,
        secondFlowTenths = 150,
        thirdFlowTenths = 0,
        fourthFlowTenths = 0,
    )

    private class NoScale : ScaleControl {
        override val ready = false
        override val startAllowed = true
        override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) =
            error("flow-only sequence sub-pour must not tare")
    }

    private class StudioFixture {
        var now = 0L
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        val session = DeviceSession(
            role = DeviceRole.COFFEE,
            driver = object : GattDriver {
                override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                    calls += Triple(generation, token, operation)
                    return true
                }
                override fun close(generation: Long) = Unit
            },
            clock = { now },
            customCurveStartPermit = { true },
        )

        private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        fun complete(result: OperationResult = OperationResult.Success()) {
            val (gen, token, _) = calls.last()
            session.onComplete(gen, token, result)
        }

        fun studioSettings(globalTempC: Int = 93) {
            val frame = hex("830114FD5C007D0F350019006E")
            frame[3] = 0xFD.toByte() // Studio Mode (0x04) + heating enabled
            frame[4] = globalTempC.toByte()
            frame[5] = 0x00 // 0.0C compensation
            frame.withCoffeeNotificationChecksum()
            session.onNotification(session.generation, KnownGatt.coffeeNotify, frame)
        }

        fun idleTemp(hundredthsC: Int, atMs: Long = now) {
            now = atMs
            val frame = hex("400024BF2F1C770B00000000000000190321AF")
            frame[2] = ((hundredthsC shr 8) and 0xFF).toByte()
            frame[3] = (hundredthsC and 0xFF).toByte()
            frame.withCoffeeNotificationChecksum()
            session.onNotification(session.generation, KnownGatt.coffeeNotify, frame)
        }

        fun enqueueBarrier(): Triple<Long, Long, GattOperation> {
            val queue = DeviceSession::class.java.getDeclaredField("queue")
                .apply { isAccessible = true }.get(session) as GattQueue
            queue.enqueue(GattOperation.Discover, 5_000L) {}
            return calls.last()
        }

        init {
            session.connect("coffee-1", CoffeeAuthentication(LocalDateTime.of(2026, 12, 20, 12, 0), "123456"))
            complete()
            complete(
                OperationResult.Success(
                    listOf(
                        CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
                        CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
                    ),
                ),
            )
            complete()
            complete()
            studioSettings(93)
            check(session.state == DeviceState.READY)
            idleTemp(8500, 0L)
        }
    }

    @Test
    fun singleCupManualStartStrictlyEnforcesOneDegreeWhileSequenceLeadAbsorbsBoundaryDip() {
        val f = StudioFixture()
        val controller = ExtractionController(CoffeeSessionControl(f.session), NoScale(), { f.now })

        // Single-cup manual start (allowThermalLeadStart = false) rejects 83.95°C for 85°C curve.
        f.idleTemp(8395, 100L)
        assertFalse(controller.start(pour85C, 0, 0, suppressAutomaticTare = true, allowThermalLeadStart = false) { true })
        assertEquals(ExtractionState.IDLE, controller.state)

        // Single-cup manual start also rejects an async 84.02 -> 83.95°C dip before GATT dequeue,
        // and explicitly marks lastStartRejectedBeforeTransport = true without sending BLE bytes.
        f.idleTemp(8402, 200L)
        val barrier1 = f.enqueueBarrier()
        val countBeforeManual = f.calls.size
        assertTrue(controller.start(pour85C, 0, 0, suppressAutomaticTare = true, allowThermalLeadStart = false) { true })
        assertEquals(ExtractionState.STARTING, controller.state)
        assertFalse(controller.lastStartRejectedBeforeTransport)
        f.idleTemp(8395, 250L)
        f.session.onComplete(barrier1.first, barrier1.second, OperationResult.Success())
        assertEquals(countBeforeManual, f.calls.size)
        assertEquals(ExtractionState.IDLE, controller.state)
        assertTrue(controller.lastStartRejectedBeforeTransport)

        // Sequence continuation (allowThermalLeadStart = true) absorbs 84.02 -> 83.95°C across GATT dequeue.
        f.idleTemp(8402, 300L)
        val barrier2 = f.enqueueBarrier()
        val countBeforeSeq = f.calls.size
        assertTrue(controller.start(pour85C, 0, 0, suppressAutomaticTare = true, allowThermalLeadStart = true) { true })
        assertEquals(ExtractionState.STARTING, controller.state)
        assertFalse(controller.lastStartRejectedBeforeTransport)
        f.idleTemp(8395, 350L)
        f.session.onComplete(barrier2.first, barrier2.second, OperationResult.Success())
        assertEquals(countBeforeSeq + 1, f.calls.size)
        val write = f.calls.last().third as GattOperation.Write
        assertArrayEquals(CoffeeCommands.start(pour85C).frame.toByteArray(), write.bytes)
        f.complete(OperationResult.Success())
        assertEquals(ExtractionState.RUNNING, controller.state)
        assertFalse(controller.lastStartRejectedBeforeTransport)
        f.session.disconnect()
    }

    @Test
    fun asyncPreTransportRejectionSetsFlagWhileUnknownOutcomeNeverDoes() {
        val f = StudioFixture()
        val controller = ExtractionController(CoffeeSessionControl(f.session), NoScale(), { f.now })

        // Case 1: Async GATT beforeDispatch rejects when temp drops below -2.5°C floor (82.40°C).
        f.idleTemp(8350, 100L)
        val barrier = f.enqueueBarrier()
        val countBefore = f.calls.size
        assertTrue(controller.start(pour85C, 0, 0, suppressAutomaticTare = true, allowThermalLeadStart = true) { true })
        assertEquals(ExtractionState.STARTING, controller.state)
        f.idleTemp(8240, 150L)
        f.session.onComplete(barrier.first, barrier.second, OperationResult.Success())
        assertEquals(countBefore, f.calls.size)
        assertEquals(ExtractionState.IDLE, controller.state)
        assertTrue(controller.lastStartRejectedBeforeTransport)

        // Case 2: Transport Unknown after handoff must transition to OUTCOME_UNKNOWN with flag = false.
        f.idleTemp(8450, 200L)
        assertTrue(controller.start(pour85C, 0, 0, suppressAutomaticTare = true, allowThermalLeadStart = true) { true })
        assertEquals(ExtractionState.STARTING, controller.state)
        assertFalse(controller.lastStartRejectedBeforeTransport)
        f.complete(OperationResult.Unknown("GATT write status 133"))
        assertEquals(ExtractionState.OUTCOME_UNKNOWN, controller.state)
        assertFalse(controller.lastStartRejectedBeforeTransport)
        f.session.disconnect()
    }
}
