package io.openhoyi.mobile

import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.HoyiCodec
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.CharacteristicInfo
import io.openhoyi.session.CoffeeAuthentication
import io.openhoyi.session.CoffeeDownlinkAction
import io.openhoyi.session.CoffeeDownlinkPhase
import io.openhoyi.session.CoffeeDownlinkProbeOutcome
import io.openhoyi.session.CoffeeDownlinkRecovery
import io.openhoyi.session.CoffeeSessionControl
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceSession
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionController
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.GattDriver
import io.openhoyi.session.GattOperation
import io.openhoyi.session.KnownGatt
import io.openhoyi.session.OperationResult
import io.openhoyi.session.PassiveShotDetector
import io.openhoyi.session.ScaleControl
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.TelemetryFreshness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * Regression suite for:
 * 1. P0 QA defect: MobileService must split probe admission (requires canProbeCoffeeDownlink) from
 *    the pre-dispatch beforeDispatch closure passed to DeviceSession.probeDownlinkReadOnly, so the
 *    probe never self-cancels in 1ms after registering downlinkProbe on DeviceSession.
 * 2. P2 display policy: P1 uplink-preserved mode reuses the SAME machine's last known 0x83
 *    brewCompensationTenthsC for temperature display (never raw uncompensated temp, never cross-device).
 */
class CoffeeDownlinkProbeGuardTest {
    private val settings116Hex = "8301163A5C007C3C1924F2007D"
    private val idleAwakeHex = "4000240F3059520B00000000000024F2034BC5"
    private val truncated9BHex = "0000000024F20399BF"
    private val manualLeverFrame1Hex = "80080700000000042429324003"
    private val brightCurve = StartParameters(
        pressureLogic = false, variableFlowLogic = false, segmentCount = 3, slot = 7,
        temperatureC = 92, maximumWaterMl = 144, firstSegmentFlowMode = false, preinfusionSeconds = 0,
        target1 = 30, target2 = 90, target3 = 60, target4 = 0,
        firstFlowTenths = 180, firstDurationSeconds = 7,
        secondFlowTenths = 430, thirdFlowTenths = 160, fourthFlowTenths = 0,
    )

    private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private class FakeScale : ScaleControl {
        override var ready = true
        override var startAllowed = true
        override val capabilities = ScaleCapabilities(weight = true, tare = true, validatedWeightControl = true)
        override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
            done(if (beforeDispatch()) OperationResult.Success() else OperationResult.Cancelled("guard"))
        }
    }

    /**
     * Mirrors MobileService's exact admission/dispatch wiring around real DeviceSession.probeDownlinkReadOnly.
     */
    private inner class MobileServiceProbeHarness {
        var nowMs = 1_000L
        val writes = mutableListOf<Triple<Long, Long, GattOperation>>()
        val recovery = CoffeeDownlinkRecovery()
        val passive = PassiveShotDetector()
        val scale = FakeScale()
        var downlinkBlackhole = false
        var reconnectCount = 0
        var probeResults = mutableListOf<OperationResult>()

        var brewPrepActive = false
        var sleepNowState = SleepNowTracker.State.IDLE
        var blockingSettingWriteState = SettingsWriteTracker.State.IDLE
        var sameHub = true

        private val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                writes += Triple(generation, token, operation)
                return true
            }
            override fun close(generation: Long) {}
        }

        val session: DeviceSession = DeviceSession(
            role = DeviceRole.COFFEE,
            driver = driver,
            clock = { nowMs },
            customPressureStartPermit = { true },
            customCurveStartPermit = { true },
            trackCoffeeDelivery = true,
            onMalformedCoffeeFrame = { atMs ->
                recovery.onMalformedCoffeeFrame(session.generation, atMs)
            },
        )
        val coffee = CoffeeSessionControl(session)
        val controller = ExtractionController(coffee, scale, { nowMs })

        fun guardContext(expectedGeneration: Long): CoffeeDownlinkProbeGuard.Context =
            CoffeeDownlinkProbeGuard.Context(
                sameHub = sameHub,
                sameGeneration = session.generation == expectedGeneration,
                coffeeState = session.state,
                downlinkControlUnresponsive = recovery.snapshot.isControlUnresponsive || session.downlinkUnresponsive,
                shotState = controller.state,
                manualShotActive = passive.active,
                brewPreparationActive = brewPrepActive,
                cupResetBusy = false,
                scheduleBusy = false,
                machineWriteRecoveryPending = false,
                shotRecoveryPending = false,
                sleepNowState = sleepNowState,
                blockingSettingWriteState = blockingSettingWriteState,
            )

        fun completeLast(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = writes.last()
            session.onComplete(g, t, result)
        }

        fun connect(preserveUplink: Boolean = false, deliverSettings: Boolean = true) {
            val auth = CoffeeAuthentication(LocalDateTime.of(2026, 12, 27, 12, 0), "123456")
            session.connect("AA:BB:CC:DD:EE:01", auth, preserveUplinkOnSyncTimeout = preserveUplink)
            completeLast()
            completeLast(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, true, true, false, false),
                CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
            )))
            completeLast() // subscribe
            completeLast() // auth 0x01
            if (deliverSettings) {
                session.onNotification(session.generation, KnownGatt.coffeeNotify, hex(settings116Hex), nowMs)
                recovery.onCoffeeConnectedReady(session.generation, freshSettingsHandshake = true, uplinkOnlyDegraded = false)
            }
        }

        fun emitIdle(atMs: Long) {
            nowMs = atMs
            val raw = hex(idleAwakeHex)
            session.onNotification(session.generation, KnownGatt.coffeeNotify, raw, atMs)
            val decoded = (HoyiCodec.decodeLive(raw) as DecodeResult.Valid).value
            controller.machineFrame(decoded, atMs)
            passive.observe(decoded, atMs, appShotInProgress = ShotGate.active(controller.state))
        }

        fun emitManualLever(atMs: Long) {
            nowMs = atMs
            val raw = hex(manualLeverFrame1Hex)
            session.onNotification(session.generation, KnownGatt.coffeeNotify, raw, atMs)
            val decoded = (HoyiCodec.decodeLive(raw) as DecodeResult.Valid).value
            controller.machineFrame(decoded, atMs)
            executeActions(recovery.onExtractionTelemetryObserved(session.generation, atMs))
            passive.observe(decoded, atMs, appShotInProgress = ShotGate.active(controller.state))
        }

        fun tick(atMs: Long) {
            nowMs = atMs
            session.tick()
            controller.tick()
            val canAdmit = CoffeeDownlinkProbeGuard.canAdmit(
                canProbeCoffeeDownlink = session.canProbeDownlink && !ShotGate.active(controller.state),
                context = guardContext(session.generation),
            )
            val awakeIdle = session.state == DeviceState.READY && !session.downlinkUnresponsive &&
                session.latestNativeIdle?.let { TelemetryFreshness.isFresh(it.capturedAtMs, atMs) && it.value.sleepStateRaw == 0 } == true
            val actions = recovery.tick(
                nowMs = atMs,
                coffeeState = session.state,
                generation = session.generation,
                shotState = controller.state,
                isMachineAwakeIdle = awakeIdle,
                isManualLeverActive = passive.active,
                canProbeNow = canAdmit,
            )
            executeActions(actions)
        }

        fun executeActions(actions: List<CoffeeDownlinkAction>) {
            for (action in actions) {
                when (action) {
                    CoffeeDownlinkAction.StartReadOnlyProbe -> {
                        val probeGen = session.generation
                        session.probeDownlinkReadOnly(
                            timeoutMs = CoffeeDownlinkRecovery.PROBE_TIMEOUT_MS,
                            beforeDispatch = { CoffeeDownlinkProbeGuard.canDispatch(guardContext(probeGen)) },
                        ) { opResult ->
                            probeResults += opResult
                            val outcome = when {
                                opResult is OperationResult.Success -> CoffeeDownlinkProbeOutcome.REPLIED_OK
                                opResult is OperationResult.Unknown -> CoffeeDownlinkProbeOutcome.TIMED_OUT
                                opResult is OperationResult.Cancelled && opResult.reason == "machine active" ->
                                    CoffeeDownlinkProbeOutcome.ABORTED_ACTIVE
                                else -> CoffeeDownlinkProbeOutcome.CANCELLED_OR_OTHER
                            }
                            executeActions(recovery.onProbeResult(probeGen, outcome))
                        }
                    }
                    CoffeeDownlinkAction.CancelReadOnlyProbe -> session.cancelDownlinkProbe("machine active")
                    CoffeeDownlinkAction.ExecuteBoundedAutoReconnect -> {
                        reconnectCount++
                        connect(preserveUplink = true, deliverSettings = !downlinkBlackhole)
                    }
                    CoffeeDownlinkAction.BeginStopCleanupThenManualReconnect -> controller.manualStop()
                    CoffeeDownlinkAction.ExecuteManualReconnectNow -> {
                        reconnectCount++
                        connect(preserveUplink = true, deliverSettings = !downlinkBlackhole)
                    }
                }
            }
        }

        fun probe0x01WriteCountOnGeneration(gen: Long): Int = writes.count { (g, _, op) ->
            g == gen && op is GattOperation.Write && (op.bytes[0].toInt() and 0xFF) == 0x01
        }
    }

    @Test
    fun truncatedPacketHealthyMachineActuallyDispatches0x01AndReturnsSilentlyToStandby() {
        val h = MobileServiceProbeHarness()
        h.connect()
        h.emitIdle(2_000L)
        val authWritesBefore = h.probe0x01WriteCountOnGeneration(1L)
        assertEquals(1, authWritesBefore) // initial auth 0x01 only

        // Inject 9B truncated packet -> tick admits and dispatches REAL 0x01 (must NOT 1ms self-cancel!)
        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(truncated9BHex), 2_200L)
        h.tick(2_300L)

        assertEquals(CoffeeDownlinkPhase.PROBING, h.recovery.snapshot.phase)
        assertEquals("Probe must actually write 0x01 on GATT", 2, h.probe0x01WriteCountOnGeneration(1L))
        assertTrue("Probe must still be awaiting 0x83, not 1ms self-cancelled", h.probeResults.isEmpty())

        // Machine replies 0x83 -> silent return to HEALTHY
        h.completeLast()
        h.nowMs = 2_450L
        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(settings116Hex), 2_450L)

        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertTrue(h.probeResults.single() is OperationResult.Success)
        assertFalse(h.recovery.snapshot.showReconnectedNotice)
        assertEquals(0, h.reconnectCount)
    }

    @Test
    fun truncatedPacketUnderBlackholeDispatches0x01WaitsFull3sThenSilentlySelfHealsOnReconnect() {
        val h = MobileServiceProbeHarness()
        h.connect()
        h.emitIdle(2_000L)

        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(truncated9BHex), 2_200L)
        h.tick(2_300L)

        assertEquals(CoffeeDownlinkPhase.PROBING, h.recovery.snapshot.phase)
        assertEquals("Probe must actually dispatch 0x01", 2, h.probe0x01WriteCountOnGeneration(1L))
        h.completeLast() // GATT ACK=0, but MCU never receives 0x01 -> no 0x83 arrives

        // At +2.9s (5200ms): still waiting, not yet timed out
        h.emitIdle(5_200L)
        h.tick(5_200L)
        assertEquals(CoffeeDownlinkPhase.PROBING, h.recovery.snapshot.phase)
        assertEquals(0, h.reconnectCount)

        // At +3.0s (5300ms): probe times out -> triggers bounded single reconnect -> heals silently!
        h.tick(5_300L)
        assertTrue(h.probeResults.single() is OperationResult.Unknown)
        assertEquals(1, h.reconnectCount)
        assertEquals(2L, h.session.generation)
        assertEquals(DeviceState.READY, h.session.state)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertFalse("Background sentinel self-heal must stay silent", h.recovery.snapshot.showReconnectedNotice)
    }

    @Test
    fun earlyManualStopAfter3sDispatchesReal0x01ProbeOnceSettledBackToIdle() {
        val h = MobileServiceProbeHarness()
        h.connect()
        h.emitIdle(1_000L)

        // Start flow-only curve -> 0x02 sent at t=1000ms
        assertTrue(h.controller.start(brightCurve, 0, 0))
        h.completeLast()
        assertEquals(ExtractionState.RUNNING, h.controller.state)
        h.recovery.onStartCommandSent(h.session.generation, requireNotNull(h.controller.machineStartSentAtMs))

        // Wait 3.5s with zero 0x80 -> user taps manual Stop
        h.emitIdle(2_000L)
        h.emitIdle(3_000L)
        h.emitIdle(4_500L)
        h.recovery.onManualStopRequested(h.session.generation, 4_500L)
        h.controller.manualStop()
        h.completeLast() // STOP written at 4500ms

        // Settle STOP via continuous 0x40 IDLE -> ENDED_OBSERVED
        for (sec in 1..4) h.emitIdle(4_500L + sec * 1_000L)
        assertEquals(ExtractionState.ENDED_OBSERVED, h.controller.state)

        // Next tick back in idle must actually dispatch 0x01 (NOT 1ms self-cancel!)
        h.tick(8_600L)
        assertEquals(CoffeeDownlinkPhase.PROBING, h.recovery.snapshot.phase)
        assertEquals("Early-stop probe must actually write 0x01", 2, h.probe0x01WriteCountOnGeneration(1L))
        assertTrue(h.probeResults.isEmpty())
    }

    @Test
    fun probeAbortsOnManualLeverAndDispatchGuardRejectsGenerationChangeOrControlWrite() {
        val h = MobileServiceProbeHarness()
        h.connect()
        h.emitIdle(2_000L)

        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(truncated9BHex), 2_200L)
        h.tick(2_300L)
        assertEquals(CoffeeDownlinkPhase.PROBING, h.recovery.snapshot.phase)
        assertEquals(2, h.probe0x01WriteCountOnGeneration(1L))
        h.completeLast()

        // Physical manual lever (0x80) arrives during 3s wait -> aborts immediately, zero reconnect!
        h.emitManualLever(3_000L)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertTrue(h.probeResults.single() is OperationResult.Cancelled)
        assertEquals(0, h.reconnectCount)

        // Direct guard unit checks: generation mismatch, active extraction, manual shot, or control write all block dispatch.
        val healthy = h.guardContext(expectedGeneration = 1L)
        assertTrue(CoffeeDownlinkProbeGuard.canDispatch(healthy))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(sameGeneration = false)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(sameHub = false)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(manualShotActive = true)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(shotState = ExtractionState.RUNNING)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(brewPreparationActive = true)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(blockingSettingWriteState = SettingsWriteTracker.State.WRITING)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(sleepNowState = SleepNowTracker.State.WRITING)))
        assertFalse(CoffeeDownlinkProbeGuard.canDispatch(healthy.copy(downlinkControlUnresponsive = true)))
    }

    @Test
    fun uplinkPreservedTemperatureUsesSameMachineLastKnownCompensationAndNeverRawTemp() {
        val cache = LastKnownCoffeeCompensation()
        val rawIdle = (HoyiCodec.decodeLive(hex(idleAwakeHex)) as DecodeResult.Valid).value as IdleTelemetry
        // rawIdle brewTemperatureHundredthsC = 0x240F = 9231 (92.31°C)
        assertEquals(9231, rawIdle.brewTemperatureHundredthsC)

        // 1. Cold start / never received 0x83 -> MUST return null and format as "—" (never raw 92.3°C!)
        assertNull(
            cache.forUplinkPreservedDisplay(
                coffeeAddress = "AA:BB:CC:DD:EE:01",
                coffeeState = DeviceState.READY,
                uplinkPreservedDownlinkFault = true,
            ),
        )
        val coldReading = ExtractionHeaderTemperature.format(rawIdle, compensationTenthsC = null)
        assertEquals("— °C", coldReading.text)
        assertFalse(coldReading.available)

        // 2. Record 0x83 compensation (+15 tenths = +1.5°C) for machine AA:...:01
        cache.record("AA:BB:CC:DD:EE:01", brewCompensationTenthsC = 15)

        // 3. Same machine enters P1 uplink-preserved mode -> reuses +15 tenths -> 92.31 - 1.50 = 90.81°C -> "90.8 °C"
        val reusedComp = cache.forUplinkPreservedDisplay(
            coffeeAddress = "aa:bb:cc:dd:ee:01",
            coffeeState = DeviceState.READY,
            uplinkPreservedDownlinkFault = true,
        )
        assertEquals(15, reusedComp)
        assertEquals("90.8 °C", ExtractionHeaderTemperature.format(rawIdle, reusedComp).text)
        assertEquals(9081, BrewTemperatureDisplay.correctedOrNull(rawIdle, reusedComp))

        // 4. Different machine address -> MUST NOT reuse another machine's compensation!
        assertNull(
            cache.forUplinkPreservedDisplay(
                coffeeAddress = "AA:BB:CC:DD:EE:02",
                coffeeState = DeviceState.READY,
                uplinkPreservedDownlinkFault = true,
            ),
        )

        // 5. Normal non-P1 mode or non-READY state -> MUST return null (never substitute for live 0x83!)
        assertNull(
            cache.forUplinkPreservedDisplay(
                coffeeAddress = "AA:BB:CC:DD:EE:01",
                coffeeState = DeviceState.READY,
                uplinkPreservedDownlinkFault = false,
            ),
        )
        assertNull(
            cache.forUplinkPreservedDisplay(
                coffeeAddress = "AA:BB:CC:DD:EE:01",
                coffeeState = DeviceState.FAILED,
                uplinkPreservedDownlinkFault = true,
            ),
        )

        // 6. Clear on shutdown resets cache
        cache.clear()
        assertNull(
            cache.forUplinkPreservedDisplay(
                coffeeAddress = "AA:BB:CC:DD:EE:01",
                coffeeState = DeviceState.READY,
                uplinkPreservedDownlinkFault = true,
            ),
        )
    }
}
