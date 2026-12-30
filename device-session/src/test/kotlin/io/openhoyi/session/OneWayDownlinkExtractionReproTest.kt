package io.openhoyi.session

import io.openhoyi.protocol.CoffeeCommands
import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiCodec
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.Settings
import io.openhoyi.protocol.StartParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * Deterministic verification for the 2026-12-27 one-way BLE downlink stall incident
 * (App 0.2.0-dev.324, HOYI firmware 1.1.6, diagnostics zip 1798346593399) and the
 * 3-step self-recovery state machine + 3s tare preflight jitter tolerance:
 *
 * 1. Exact wire replay of 1.1.6 frames and 9B truncated notification 0000000024F20399BF.
 * 2. Entry A truncated-packet sentinel: transient drop -> silent healthy; wedged -> single
 *    bounded coffee-only reconnect (silent if healed, P1 CONTROL_UNRESPONSIVE if still wedged).
 * 3. Entry B start unresponsive at 7s (excluding tare), one-tap Reconnect auto-cleanup,
 *    and >=3s early manual stop triggering post-stop read-only probe.
 * 4. Safety invariants: never resends 0x02, max 1 auto-probe + 1 auto-reconnect per cycle,
 *    manual reconnect & reboot handshake reset counters, manual lever aborts 3s probe,
 *    manual lever still records normally during CONTROL_UNRESPONSIVE.
 * 5. Tare window 3s single-frame idle jitter tolerance vs instant block on real state changes
 *    (sleep, blocking alarm, manual lever, BLE disconnect).
 */
class OneWayDownlinkExtractionReproTest {

    private val brightCurve = StartParameters(
        pressureLogic = false, variableFlowLogic = false, segmentCount = 3, slot = 7,
        temperatureC = 92, maximumWaterMl = 144, firstSegmentFlowMode = false, preinfusionSeconds = 0,
        target1 = 30, target2 = 90, target3 = 60, target4 = 0,
        firstFlowTenths = 180, firstDurationSeconds = 7,
        secondFlowTenths = 430, thirdFlowTenths = 160, fourthFlowTenths = 0,
    )
    private val ultraCurve = StartParameters(
        pressureLogic = true, variableFlowLogic = true, segmentCount = 3, slot = 7,
        temperatureC = 92, maximumWaterMl = 280, firstSegmentFlowMode = false, preinfusionSeconds = 0,
        target1 = 60, target2 = 50, target3 = 20, target4 = 0,
        firstFlowTenths = 300, firstDurationSeconds = 15,
        secondFlowTenths = 350, thirdFlowTenths = 500, fourthFlowTenths = 0,
    )

    private val settings116Hex = "8301163A5C007C3C1924F2007D"
    private val idleAwakeHex = "4000240F3059520B00000000000024F2034BC5"
    private val idleAsleepHex = "4000240F3059520B01000000000024F2034BC4"
    private val idleC11AlarmHex = "4000240F3059520B00000000040024F2034BC1"
    private val truncatedIdleSeq46534Hex = "0000000024F20399BF"
    private val manualLeverFrame1Hex = "80080700000000042429324003"
    private val manualLeverFrame2Hex = "800807000000000F2429234045"
    private val manualLeverFrame3Hex = "800807000100001E24272D404D"
    private val appStartFrame1Hex = "800808000000000024AD21515C"
    private val appStartFrame2Hex = "800808000100003824AB32515C"

    private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private class FakeScale : ScaleControl {
        override var ready = true
        override var startAllowed = true
        override val capabilities = ScaleCapabilities(weight = true, tare = true, validatedWeightControl = true)
        var tareCount = 0
        override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
            if (!beforeDispatch()) {
                done(OperationResult.Cancelled("guard"))
                return
            }
            tareCount++
            done(OperationResult.Success())
        }
    }

    private inner class Harness {
        val now = longArrayOf(1_000L)
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        val recovery = CoffeeDownlinkRecovery()
        val passiveDetector = PassiveShotDetector()
        val scale = FakeScale()
        var malformedCount = 0
        var reconnectExecutions = 0
        var scaleTouchedByRecovery = false
        var lastProbeResult: OperationResult? = null
        var downlinkBlackhole = false

        val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                calls += Triple(generation, token, operation)
                return true
            }
            override fun close(generation: Long) {}
        }

        val session: DeviceSession = DeviceSession(
            role = DeviceRole.COFFEE,
            driver = driver,
            clock = { now[0] },
            customPressureStartPermit = { true },
            customCurveStartPermit = { true },
            trackCoffeeDelivery = true,
            onMalformedCoffeeFrame = { atMs ->
                malformedCount++
                recovery.onMalformedCoffeeFrame(session.generation, atMs)
            },
        )
        val coffee = CoffeeSessionControl(session)
        val controller = ExtractionController(coffee, scale, { now[0] })

        fun completeLast(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = calls.last()
            session.onComplete(g, t, result)
        }

        fun connect(preserveUplink: Boolean = false, deliverSettings: Boolean = true) {
            val auth = CoffeeAuthentication(LocalDateTime.of(2026, 12, 27, 12, 0), "123456")
            session.connect("AA:BB:CC:DD:EE:01", auth, preserveUplinkOnSyncTimeout = preserveUplink)
            completeLast() // connect
            completeLast(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, write = true, writeWithoutResponse = true, notify = false, indicate = false),
                CharacteristicInfo(KnownGatt.coffeeNotify, write = false, writeWithoutResponse = false, notify = true, indicate = false),
            )))
            completeLast() // subscribe
            completeLast() // auth 0x01
            if (deliverSettings) {
                session.onNotification(session.generation, KnownGatt.coffeeNotify, hex(settings116Hex), now[0])
                assertEquals(DeviceState.READY, session.state)
                assertFalse(session.downlinkUnresponsive)
                recovery.onCoffeeConnectedReady(
                    generation = session.generation,
                    freshSettingsHandshake = true,
                    uplinkOnlyDegraded = false,
                )
            }
        }

        fun emitIdle(atMs: Long, rawHex: String = idleAwakeHex) {
            now[0] = atMs
            val raw = hex(rawHex)
            session.onNotification(session.generation, KnownGatt.coffeeNotify, raw, atMs)
            val decoded = (HoyiCodec.decodeLive(raw) as DecodeResult.Valid).value
            controller.machineFrame(decoded, atMs)
            passiveDetector.observe(decoded, atMs, appShotInProgress = controller.state in setOf(
                ExtractionState.STARTING, ExtractionState.RUNNING, ExtractionState.STOP_REQUESTED
            ))
        }

        fun emitExtraction(atMs: Long, rawHex: String) {
            now[0] = atMs
            val raw = hex(rawHex)
            session.onNotification(session.generation, KnownGatt.coffeeNotify, raw, atMs)
            val decoded = (HoyiCodec.decodeLive(raw) as DecodeResult.Valid).value
            controller.machineFrame(decoded, atMs)
            val actions = recovery.onExtractionTelemetryObserved(session.generation, atMs)
            executeActions(actions)
            passiveDetector.observe(decoded, atMs, appShotInProgress = controller.state in setOf(
                ExtractionState.STARTING, ExtractionState.RUNNING, ExtractionState.STOP_REQUESTED
            ))
        }

        fun tick(atMs: Long = now[0]) {
            now[0] = atMs
            session.tick()
            controller.tick()
            val actions = recovery.tick(
                nowMs = atMs,
                coffeeState = session.state,
                generation = session.generation,
                shotState = controller.state,
                isMachineAwakeIdle = session.state == DeviceState.READY && !session.downlinkUnresponsive &&
                    session.latestNativeIdle?.let { TelemetryFreshness.isFresh(it.capturedAtMs, atMs) && it.value.sleepStateRaw == 0 } == true,
                isManualLeverActive = passiveDetector.active,
                canProbeNow = session.canProbeDownlink,
            )
            executeActions(actions)
        }

        fun executeActions(actions: List<CoffeeDownlinkAction>) {
            for (action in actions) {
                when (action) {
                    CoffeeDownlinkAction.StartReadOnlyProbe -> {
                        val gen = session.generation
                        session.probeDownlinkReadOnly(beforeDispatch = { !passiveDetector.active }) { result ->
                            lastProbeResult = result
                            val outcome = when {
                                result is OperationResult.Success -> CoffeeDownlinkProbeOutcome.REPLIED_OK
                                result is OperationResult.Unknown -> CoffeeDownlinkProbeOutcome.TIMED_OUT
                                result is OperationResult.Cancelled && result.reason == "machine active" ->
                                    CoffeeDownlinkProbeOutcome.ABORTED_ACTIVE
                                else -> CoffeeDownlinkProbeOutcome.CANCELLED_OR_OTHER
                            }
                            executeActions(recovery.onProbeResult(gen, outcome))
                        }
                    }
                    CoffeeDownlinkAction.CancelReadOnlyProbe -> session.cancelDownlinkProbe("machine active")
                    CoffeeDownlinkAction.ExecuteBoundedAutoReconnect -> {
                        reconnectExecutions++
                        // Never touch scale; reconnect coffee with uplink fallback enabled
                        connect(preserveUplink = true, deliverSettings = !downlinkBlackhole)
                    }
                    CoffeeDownlinkAction.BeginStopCleanupThenManualReconnect -> {
                        controller.manualStop()
                    }
                    CoffeeDownlinkAction.ExecuteManualReconnectNow -> {
                        reconnectExecutions++
                        connect(preserveUplink = true, deliverSettings = !downlinkBlackhole)
                    }
                }
            }
        }

        fun startWriteCount(): Int = calls.count { (_, _, op) ->
            op is GattOperation.Write && op.bytes.size == 20 && (op.bytes[0].toInt() and 0xFF) == 0x02
        }
    }

    @Test
    fun exactTraceHexFramesMatchProtocolAndTruncatedSeq46534DecodesUnknown() {
        assertEquals("021F5C0090001E5A3C0000B40701AE00A0000015", CoffeeCommands.start(brightCurve).frame.hex())
        assertEquals("02DF5C0118003C321400012C0F015E01F400000A", CoffeeCommands.start(ultraCurve).frame.hex())

        val settings = (HoyiCodec.decodeLive(hex(settings116Hex)) as DecodeResult.Valid).value as Settings
        assertEquals(1, settings.firmwareMajor)
        assertEquals(1, settings.firmwareMinor)
        assertEquals(6, settings.firmwarePatch)
        assertEquals(0, settings.flags and 0x04)
        assertTrue(settings.brewHeating)
        assertTrue(settings.steamHeating)
        assertEquals(9458, settings.cupCount)

        val idle = (HoyiCodec.decodeLive(hex(idleAwakeHex)) as DecodeResult.Valid).value as IdleTelemetry
        assertEquals(0, idle.sleepStateRaw)
        assertEquals(0, idle.alarmBits)
        assertEquals(9458, idle.cupCount)

        assertTrue(HoyiCodec.decodeLive(hex(truncatedIdleSeq46534Hex)) is DecodeResult.Unknown)

        val manual = (HoyiCodec.decodeLive(hex(manualLeverFrame1Hex)) as DecodeResult.Valid).value as ExtractionTelemetry
        assertEquals(7, manual.slotOrPhase)
        assertTrue(manual.valveOpen)
    }

    @Test
    fun entryASentinelSilentProbeTransientDropAndSilentAutoReconnectSuccessNeverResends0x02() {
        // Case 1: Transient drop -> 9B truncated packet -> silent 0x01 probe -> 0x83 replies -> stays HEALTHY silently
        val h1 = Harness()
        h1.connect()
        h1.emitIdle(2_000L)
        h1.session.onNotification(h1.session.generation, KnownGatt.coffeeNotify, hex(truncatedIdleSeq46534Hex), 2_200L)
        assertEquals(1, h1.malformedCount)
        assertTrue(h1.recovery.snapshot.pendingSentinelProbe)

        h1.tick(2_300L)
        assertEquals(CoffeeDownlinkPhase.PROBING, h1.recovery.snapshot.phase)
        val probeWrite = h1.calls.last().third as GattOperation.Write
        assertEquals(0x01, probeWrite.bytes[0].toInt() and 0xFF)
        h1.completeLast() // GATT ACK for 0x01
        h1.now[0] = 2_450L
        h1.session.onNotification(h1.session.generation, KnownGatt.coffeeNotify, hex(settings116Hex), 2_450L)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h1.recovery.snapshot.phase)
        assertFalse(h1.recovery.snapshot.showReconnectedNotice)
        assertEquals(0, h1.reconnectExecutions)
        assertEquals(0, h1.startWriteCount())

        // Case 2: Real downlink wedge healed by bounded single auto-reconnect -> SILENT recovery (no notice!)
        val h2 = Harness()
        h2.connect()
        h2.emitIdle(2_000L)
        h2.session.onNotification(h2.session.generation, KnownGatt.coffeeNotify, hex(truncatedIdleSeq46534Hex), 2_200L)
        h2.tick(2_300L)
        assertEquals(CoffeeDownlinkPhase.PROBING, h2.recovery.snapshot.phase)
        h2.completeLast() // 0x01 written, no 0x83 arrives
        h2.tick(5_300L) // +3000ms timeout -> Step 2 bounded auto-reconnect -> heals!
        assertEquals(1, h2.reconnectExecutions)
        assertEquals(2L, h2.session.generation)
        assertEquals(DeviceState.READY, h2.session.state)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h2.recovery.snapshot.phase)
        assertFalse("Background sentinel recovery must stay silent", h2.recovery.snapshot.showReconnectedNotice)
        assertFalse(h2.scaleTouchedByRecovery)
        assertEquals(0, h2.startWriteCount())
    }

    @Test
    fun persistentBlackholeEntersP1ControlUnresponsivePreservesManualLeverAndAutoClearsOnReboot() {
        val h = Harness()
        h.connect()
        h.emitIdle(2_000L)
        h.downlinkBlackhole = true

        // 9B truncated packet triggers Step 1 probe -> 3s timeout -> Step 2 auto-reconnect (still wedged)
        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(truncatedIdleSeq46534Hex), 2_200L)
        h.tick(2_300L)
        h.completeLast() // 0x01 written
        h.tick(5_300L) // probe timeout -> reconnect gen=2 with preserveUplink=true, no 0x83
        assertEquals(2L, h.session.generation)
        assertEquals(DeviceState.SYNCHRONIZING, h.session.state)

        // Machine keeps emitting 0x40 uplink telemetry during SYNCHRONIZING, zero 0x83
        h.now[0] = 6_000L
        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(idleAwakeHex), 6_000L)
        h.now[0] = 10_400L // past RECOVERY_SYNC_TIMEOUT_MS (5s) -> uplink-only degraded READY!
        h.session.tick()
        assertEquals(DeviceState.READY, h.session.state)
        assertTrue(h.session.downlinkUnresponsive)
        h.recovery.onCoffeeConnectedReady(h.session.generation, freshSettingsHandshake = false, uplinkOnlyDegraded = true)
        assertEquals(CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE, h.recovery.snapshot.phase)

        // All curve starts are blocked while CONTROL_UNRESPONSIVE
        assertEquals(
            ExtractionStartGate.Block.DOWNLINK_UNRESPONSIVE,
            ExtractionStartGate.block(
                targetHundredthsGram = 7000, validated = true, coffee = h.session.state,
                coffeeFrame = (HoyiCodec.decodeLive(hex(idleAwakeHex)) as DecodeResult.Valid).value,
                coffeeAt = h.now[0], scale = DeviceState.READY, weightAt = h.now[0],
                now = h.now[0], shot = h.controller.state, downlinkUnresponsive = true,
            ),
        )
        assertEquals(null, h.session.captureStartContext(ultraCurve))

        // Safety rule 4: Physical manual lever STILL streams and records cleanly during CONTROL_UNRESPONSIVE!
        val leverT = 12_000L
        h.emitExtraction(leverT, manualLeverFrame1Hex)
        assertFalse(h.passiveDetector.active)
        h.emitExtraction(leverT + 200L, manualLeverFrame2Hex)
        assertTrue(h.passiveDetector.active)
        assertEquals(PassiveShotDetector.Kind.MANUAL, h.passiveDetector.kind)
        h.emitExtraction(leverT + 400L, manualLeverFrame3Hex)
        // CONTROL_UNRESPONSIVE must NOT falsely clear just because manual lever uplink works
        assertEquals(CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE, h.recovery.snapshot.phase)
        for (sec in 1..4) h.emitIdle(leverT + 400L + sec * 1_000L)
        assertFalse(h.passiveDetector.active)

        // User power-cycles machine -> external disconnect -> reboots -> gen=3 completes 0x01->0x83 handshake!
        h.now[0] = 20_000L
        h.session.onDisconnected(h.session.generation, "GATT disconnected: 8")
        h.recovery.onCoffeeDisconnectedOrFailed(h.session.generation, isExpectedReconnectTransition = false)
        assertEquals(CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE, h.recovery.snapshot.phase)

        h.downlinkBlackhole = false
        h.now[0] = 25_000L
        h.connect(preserveUplink = false, deliverSettings = true)
        assertEquals(3L, h.session.generation)
        assertEquals(DeviceState.READY, h.session.state)
        assertFalse(h.session.downlinkUnresponsive)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertTrue("Reboot recovery after P1 fault must show lightweight reconnected hint", h.recovery.snapshot.showReconnectedNotice)
        assertEquals("Reboot handshake resets auto-probe budget", 0, h.recovery.snapshot.autoProbesUsedInCycle)
        assertEquals("Reboot handshake resets auto-reconnect budget", 0, h.recovery.snapshot.autoReconnectsUsedInCycle)
        assertEquals("Never auto-resends 0x02", 0, h.startWriteCount())
    }

    @Test
    fun entryBStartUnresponsiveAt7sAndOneTapReconnectAutoCleansUpWithoutForcingManualStopFirst() {
        val h = Harness()
        h.connect()
        h.emitIdle(1_000L)
        h.controller.weight(WeightReading(0, 1_000L))

        // Start curve -> tare takes 1.5s -> 0x02 sent at t=2500ms (tare wait MUST NOT count toward 7s threshold!)
        assertTrue(h.controller.start(ultraCurve, 7000, 0))
        h.emitIdle(2_000L)
        h.now[0] = 2_500L
        h.controller.weight(WeightReading(0, 2_500L))
        h.completeLast() // 0x02 ACKed at 2500ms
        assertEquals(ExtractionState.RUNNING, h.controller.state)
        assertEquals(2_500L, h.controller.machineStartSentAtMs)
        h.recovery.onStartCommandSent(h.session.generation, 2_500L)

        // Keep scale & 0x40 IDLE streaming every 1s up to +6.9s (9400ms): still waiting, NOT yet START_UNRESPONSIVE
        for (sec in 1..6) {
            val t = 2_500L + sec * 1_000L
            h.emitIdle(t)
            h.controller.weight(WeightReading(0, t))
            h.tick(t)
            assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        }
        h.emitIdle(9_400L)
        h.controller.weight(WeightReading(0, 9_400L))
        h.tick(9_400L)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)

        // At +7.0s (9500ms): enters START_UNRESPONSIVE!
        h.emitIdle(9_500L)
        h.controller.weight(WeightReading(0, 9_500L))
        h.tick(9_500L)
        assertEquals(CoffeeDownlinkPhase.START_UNRESPONSIVE, h.recovery.snapshot.phase)
        assertEquals(1, h.startWriteCount())

        // User taps Reconnect directly in Dynamic Island (without tapping Stop first!)
        val actions = h.recovery.onManualReconnectRequested(h.controller.state, isManualLeverActive = false)
        assertEquals(listOf(CoffeeDownlinkAction.BeginStopCleanupThenManualReconnect), actions)
        h.executeActions(actions)
        h.completeLast() // 0x0200070000 STOP ACKed
        assertEquals(ExtractionState.STOP_REQUESTED, h.controller.state)

        // Idle frames settle stop -> ENDED_OBSERVED -> automatically executes coffee-only reconnect!
        for (sec in 1..4) h.emitIdle(9_500L + sec * 1_000L)
        assertEquals(ExtractionState.ENDED_OBSERVED, h.controller.state)
        h.tick(13_600L)
        assertEquals(1, h.reconnectExecutions)
        assertEquals(2L, h.session.generation)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertTrue(h.recovery.snapshot.showReconnectedNotice)
        assertEquals("Never auto-resends 0x02 after reconnect", 1, h.startWriteCount())
    }

    @Test
    fun entryBEarlyManualStopThreshold3sAndManualLeverAbortsProbeAndLoopBudgetEnforced() {
        val h = Harness()
        h.connect()
        h.emitIdle(1_000L)
        h.controller.weight(WeightReading(0, 1_000L))

        // Early manual stop at +2.0s (< 3s) does NOT arm probe
        h.recovery.onStartCommandSent(h.session.generation, 1_000L)
        h.recovery.onManualStopRequested(h.session.generation, 3_000L)
        assertFalse(h.recovery.snapshot.pendingEarlyStopProbe)

        // Early manual stop at +3.0s (>= 3s) with zero 0x80 arms Step 1 probe
        h.recovery.onStartCommandSent(h.session.generation, 4_000L)
        h.recovery.onManualStopRequested(h.session.generation, 7_000L)
        assertTrue(h.recovery.snapshot.pendingEarlyStopProbe)

        // Probe starts once idle
        h.emitIdle(7_500L)
        h.tick(7_500L)
        assertEquals(CoffeeDownlinkPhase.PROBING, h.recovery.snapshot.phase)
        h.completeLast() // 0x01 written

        // Safety rule 3: Manual lever pulled 1s into the 3s probe IMMEDIATELY aborts probe, zero reconnect!
        h.emitExtraction(8_500L, manualLeverFrame1Hex)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertTrue(h.lastProbeResult is OperationResult.Cancelled)
        assertEquals(0, h.reconnectExecutions)

        // Safety rule 2: Anti-loop cap (already used 1 auto-probe in this cycle -> second malformed frame does not re-probe)
        for (sec in 1..4) h.emitIdle(8_500L + sec * 1_000L)
        h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(truncatedIdleSeq46534Hex), 12_800L)
        h.tick(12_900L)
        assertEquals(CoffeeDownlinkPhase.HEALTHY, h.recovery.snapshot.phase)
        assertEquals(1, h.recovery.snapshot.autoProbesUsedInCycle)

        // Manual reconnect resets budget back to 0!
        val manualActions = h.recovery.onManualReconnectRequested(ExtractionState.IDLE, isManualLeverActive = false)
        assertEquals(listOf(CoffeeDownlinkAction.ExecuteManualReconnectNow), manualActions)
        h.executeActions(manualActions)
        assertEquals(0, h.recovery.snapshot.autoProbesUsedInCycle)
        assertEquals(0, h.recovery.snapshot.autoReconnectsUsedInCycle)
    }

    @Test
    fun tareWindowToleratesSingleFrameJitterUpTo3sWhileInstantlyBlockingRealStateChanges() {
        // 1. Single truncated packet (2600ms gap <= 3000ms) is TOLERATED and start succeeds!
        run {
            val h = Harness()
            h.connect()
            h.emitIdle(1_000L)
            h.controller.weight(WeightReading(0, 1_000L))
            assertTrue(h.controller.start(brightCurve, 3600, 0))
            assertTrue(h.controller.preparingScale)

            h.now[0] = 2_600L
            h.session.onNotification(h.session.generation, KnownGatt.coffeeNotify, hex(truncatedIdleSeq46534Hex), 2_600L)
            h.controller.weight(WeightReading(0, 2_600L))
            h.completeLast()
            assertEquals(ExtractionState.RUNNING, h.controller.state)
            assertEquals(1, h.startWriteCount())
        }

        // 2. Continuous >3000ms gap (3100ms) without valid idle still blocks with START_CONDITIONS_CHANGED
        run {
            val h = Harness()
            h.connect()
            h.emitIdle(1_000L)
            h.controller.weight(WeightReading(0, 1_000L))
            assertTrue(h.controller.start(brightCurve, 3600, 0))
            val writesBefore = h.calls.size

            h.now[0] = 4_100L // 3100ms since last valid 0x40 idle
            h.controller.weight(WeightReading(0, 4_100L))
            assertEquals(ExtractionState.IDLE, h.controller.state)
            assertEquals(StopReason.START_CONDITIONS_CHANGED, h.controller.stopReason)
            assertEquals(writesBefore, h.calls.size)
        }

        // 3. Real state change: machine enters SLEEP during tare -> blocked INSTANTLY (at +100ms)
        run {
            val h = Harness()
            h.connect()
            h.emitIdle(1_000L)
            h.controller.weight(WeightReading(0, 1_000L))
            assertTrue(h.controller.start(brightCurve, 3600, 0))
            h.emitIdle(1_100L, idleAsleepHex)
            h.controller.weight(WeightReading(0, 1_100L))
            assertEquals(ExtractionState.IDLE, h.controller.state)
            assertEquals(StopReason.START_CONDITIONS_CHANGED, h.controller.stopReason)
            assertEquals(0, h.startWriteCount())
        }

        // 4. Real state change: blocking ALARM (C11) during tare -> blocked INSTANTLY
        run {
            val h = Harness()
            h.connect()
            h.emitIdle(1_000L)
            h.controller.weight(WeightReading(0, 1_000L))
            assertTrue(h.controller.start(brightCurve, 3600, 0))
            h.emitIdle(1_100L, idleC11AlarmHex)
            h.controller.weight(WeightReading(0, 1_100L))
            assertEquals(ExtractionState.IDLE, h.controller.state)
            assertEquals(StopReason.START_CONDITIONS_CHANGED, h.controller.stopReason)
            assertEquals(0, h.startWriteCount())
        }

        // 5. Real state change: manual lever (0x80) during tare -> blocked INSTANTLY
        run {
            val h = Harness()
            h.connect()
            h.emitIdle(1_000L)
            h.controller.weight(WeightReading(0, 1_000L))
            assertTrue(h.controller.start(brightCurve, 3600, 0))
            h.emitExtraction(1_100L, manualLeverFrame1Hex)
            h.controller.weight(WeightReading(0, 1_100L))
            assertEquals(ExtractionState.IDLE, h.controller.state)
            assertEquals(StopReason.START_CONDITIONS_CHANGED, h.controller.stopReason)
            assertEquals(0, h.startWriteCount())
        }

        // 6. Real state change: BLE disconnect during tare -> blocked INSTANTLY
        run {
            val h = Harness()
            h.connect()
            h.emitIdle(1_000L)
            h.controller.weight(WeightReading(0, 1_000L))
            assertTrue(h.controller.start(brightCurve, 3600, 0))
            h.now[0] = 1_100L
            h.session.onDisconnected(h.session.generation, "GATT disconnected: 8")
            h.controller.weight(WeightReading(0, 1_100L))
            assertEquals(ExtractionState.IDLE, h.controller.state)
            assertEquals(0, h.startWriteCount())
        }
    }

    @Test
    fun midExtractionReconnectMissing0x83ResyncsAndPreservesUplinkAfterGraceWithout10sTimeout() {
        // Exact replay of 2026-12-30 dev.338 g=28: truncated 005c prefix + valid 0x80 frame, zero 0x83.
        val h = Harness()
        val diagnostics = mutableListOf<String>()
        val received = mutableListOf<ExtractionTelemetry>()
        val session = DeviceSession(
            role = DeviceRole.COFFEE,
            driver = h.driver,
            clock = { h.now[0] },
            coffeeFrame = { frame, _ -> if (frame is ExtractionTelemetry) received += frame },
            diagnostic = { diagnostics += it },
            trackCoffeeDelivery = true,
        )
        val auth = CoffeeAuthentication(LocalDateTime.of(2026, 12, 30, 14, 48), "123456")
        h.now[0] = 10_000L
        session.connect("AA:BB:CC:DD:EE:01", auth, preserveUplinkOnSyncTimeout = false)
        h.calls.last().let { (g, t, _) -> session.onComplete(g, t, OperationResult.Success()) }
        h.calls.last().let { (g, t, _) ->
            session.onComplete(g, t, OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, write = true, writeWithoutResponse = true, notify = false, indicate = false),
                CharacteristicInfo(KnownGatt.coffeeNotify, write = false, writeWithoutResponse = false, notify = true, indicate = false),
            )))
        }
        h.calls.last().let { (g, t, _) -> session.onComplete(g, t, OperationResult.Success()) } // subscribe
        h.calls.last().let { (g, t, _) -> session.onComplete(g, t, OperationResult.Success()) } // auth 0x01
        assertEquals(DeviceState.SYNCHRONIZING, session.state)

        // First packet has truncated 005c prefix before a valid 13-byte 0x80 (sec=31).
        h.now[0] = 10_200L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("005c800808001f3d0382242915415c"), h.now[0])
        assertTrue(diagnostics.contains("coffee frame boundary resynchronized"))
        assertEquals(DeviceState.SYNCHRONIZING, session.state)

        // Second 0x80 arrives 200ms later; still within grace so no premature degraded state.
        h.now[0] = 10_400L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("80080800203d0387242815415c"), h.now[0])
        session.tick()
        assertEquals(DeviceState.SYNCHRONIZING, session.state)

        // Past 1.5s extraction sync grace (well before 10s protocol initialization timeout):
        // promotes to uplink-only READY with control writes blocked.
        h.now[0] = 11_750L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("80080800213a039c242415415c"), h.now[0])
        session.tick()
        assertEquals(DeviceState.READY, session.state)
        assertTrue(session.downlinkUnresponsive)
        assertTrue(diagnostics.contains("coffee.downlink_unresponsive.uplink_preserved"))
        assertEquals(33, received.last().elapsedSeconds)

        // Subsequent 0x80 frames keep flowing into the live curve.
        h.now[0] = 11_950L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("80080800223a03a0242415415c"), h.now[0])
        assertEquals(34, received.last().elapsedSeconds)

        // A late valid 0x83 restores normal control readiness automatically.
        h.now[0] = 12_500L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("8301133d5d0a7d000001db005c"), h.now[0])
        assertEquals(DeviceState.READY, session.state)
        assertFalse(session.downlinkUnresponsive)
    }

    @Test
    fun reconnectWithZeroNotificationsStillTimesOutAt10s() {
        // Exact replay of g=19: auth write succeeds, zero notifications arrive -> must still fail at 10s.
        val h = Harness()
        val diagnostics = mutableListOf<String>()
        val session = DeviceSession(
            role = DeviceRole.COFFEE,
            driver = h.driver,
            clock = { h.now[0] },
            diagnostic = { diagnostics += it },
            trackCoffeeDelivery = true,
        )
        val auth = CoffeeAuthentication(LocalDateTime.of(2026, 12, 30, 14, 46), "123456")
        h.now[0] = 10_000L
        session.connect("AA:BB:CC:DD:EE:01", auth, preserveUplinkOnSyncTimeout = false)
        h.calls.last().let { (g, t, _) -> session.onComplete(g, t, OperationResult.Success()) }
        h.calls.last().let { (g, t, _) ->
            session.onComplete(g, t, OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, write = true, writeWithoutResponse = true, notify = false, indicate = false),
                CharacteristicInfo(KnownGatt.coffeeNotify, write = false, writeWithoutResponse = false, notify = true, indicate = false),
            )))
        }
        h.calls.last().let { (g, t, _) -> session.onComplete(g, t, OperationResult.Success()) }
        h.calls.last().let { (g, t, _) -> session.onComplete(g, t, OperationResult.Success()) }
        assertEquals(DeviceState.SYNCHRONIZING, session.state)

        h.now[0] = 19_999L
        session.tick()
        assertEquals(DeviceState.SYNCHRONIZING, session.state)

        h.now[0] = 20_000L
        session.tick()
        assertEquals(DeviceState.FAILED, session.state)
        assertTrue(diagnostics.contains("protocol initialization timeout"))
    }
}
