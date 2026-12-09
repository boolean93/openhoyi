package io.openhoyi.session

import io.openhoyi.protocol.CoffeeCommands
import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.HoyiCodec
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.Settings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class CupResetRecoveryAndRefreshTest {
    private class MemoryStorage(initial: MachineWriteRecoveryState.Record = MachineWriteRecoveryState.Record(null, null)) :
        MachineWriteRecoveryState.Storage {
        var record = initial
        override fun read() = record
        override fun write(record: MachineWriteRecoveryState.Record): Boolean {
            this.record = record
            return true
        }
    }

    private fun decodeSettings(hex: String): Settings =
        (HoyiCodec.decodeLive(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) as DecodeResult.Valid).value as Settings

    private fun decodeIdle(hex: String): IdleTelemetry =
        (HoyiCodec.decodeLive(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) as DecodeResult.Valid).value as IdleTelemetry

    @Test fun manualCupResetEvidenceAcceptsFreshBootstrapAfterRestartOrReconnectButNotSameConnection() {
        val f = CoffeeSessionFixture(trackCoffeeDelivery = true)
        val s = f.session
        val currentSource = requireNotNull(s.coffeeReadbackCursor).source
        val baseline = requireNotNull(s.preheatSettingsBaseline)
        assertNull(s.latestOrdinaryCoffeeSettings)

        // Post-restart (requestSource == null): fresh bootstrap Settings on current connection succeeds.
        assertEquals(
            baseline.capturedAtMs,
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = null,
                snapshotSettings = baseline.value,
                ordinary = s.latestOrdinaryCoffeeSettings,
                baseline = baseline,
                nowMs = 1_000L,
            ),
        )

        // Reconnect from an earlier connection source: fresh bootstrap Settings on new connection succeeds.
        val earlierSource = CoffeeReadbackSource("device", s.generation - 1)
        assertEquals(
            baseline.capturedAtMs,
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = earlierSource,
                snapshotSettings = baseline.value,
                ordinary = s.latestOrdinaryCoffeeSettings,
                baseline = baseline,
                nowMs = 1_000L,
            ),
        )

        // Same connection: pre-write bootstrap Settings MUST be rejected while ordinary is absent.
        assertNull(
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = currentSource,
                snapshotSettings = baseline.value,
                ordinary = s.latestOrdinaryCoffeeSettings,
                baseline = baseline,
                nowMs = 1_000L,
            ),
        )

        // Bootstrap remains valid within the current connection past 180s; inverted clock or snapshot mismatch MUST be rejected.
        assertEquals(
            baseline.capturedAtMs,
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = null,
                snapshotSettings = baseline.value,
                ordinary = null,
                baseline = baseline,
                nowMs = SettingsFreshness.MAX_AGE_MS + 1L,
            ),
        )
        assertNull(
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = null,
                snapshotSettings = baseline.value,
                ordinary = null,
                baseline = baseline,
                nowMs = -1L,
            ),
        )
        val otherSettings = decodeSettings("8301143c5c00803c3c00000076")
        assertNull(
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = null,
                snapshotSettings = otherSettings,
                ordinary = null,
                baseline = baseline,
                nowMs = 1_000L,
            ),
        )

        // Same connection once a live READY ordinary Settings arrives: accepted.
        f.now = 500L
        s.onNotification(s.generation, KnownGatt.coffeeNotify, f.hex("8301143c5c00803c3c00000076"), 500L)
        val ordinary = requireNotNull(s.latestOrdinaryCoffeeSettings)
        assertEquals(
            500L,
            ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = currentSource,
                requestSource = currentSource,
                snapshotSettings = ordinary.value,
                ordinary = ordinary,
                baseline = s.preheatSettingsBaseline,
                nowMs = 1_000L,
            ),
        )
    }

    @Test fun manualSettingEvidenceAcceptsBootstrapOnlyOnNewConnectionWhenBoilerFallbackInactive() {
        val f = CoffeeSessionFixture(trackCoffeeDelivery = true)
        val s = f.session
        val currentSource = requireNotNull(s.coffeeReadbackCursor).source
        val baseline = requireNotNull(s.preheatSettingsBaseline)
        assertNull(s.latestOrdinaryCoffeeSettings)

        // Post-restart (originalSource == null) without active boiler fallback: accepted.
        val postRestart = ManualRecoverySettingsEvidence.settingSample(
            currentSource = currentSource,
            originalSource = null,
            ordinary = null,
            reassessed = null,
            allowReconnectedBaseline = true,
            baseline = baseline,
        )
        assertNotNull(postRestart)
        assertSame(baseline.value, postRestart!!.value)
        assertSame(currentSource, postRestart.source)
        assertEquals(baseline.capturedAtMs, postRestart.receivedAtMs)

        // Same connection (originalSource === currentSource): rejected.
        assertNull(
            ManualRecoverySettingsEvidence.settingSample(
                currentSource = currentSource,
                originalSource = currentSource,
                ordinary = null,
                reassessed = null,
                allowReconnectedBaseline = true,
                baseline = baseline,
            ),
        )

        // Active boiler fallback (allowReconnectedBaseline == false) with no qualified reassessed: rejected.
        assertNull(
            ManualRecoverySettingsEvidence.settingSample(
                currentSource = currentSource,
                originalSource = null,
                ordinary = null,
                reassessed = null,
                allowReconnectedBaseline = false,
                baseline = baseline,
            ),
        )
    }

    @Test fun persistedCupResetAfterRestartAcknowledgesWithBootstrapSettingsAndMatchingIdle() {
        val address = "AA:BB:CC:DD:EE:01"
        val storage = MemoryStorage(MachineWriteRecoveryState.Record(MachineWriteRecoveryState.Kind.CUP_RESET, address))
        val recovery = MachineWriteRecoveryState(storage)

        var now = 100L
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                calls += Triple(generation, token, operation)
                return true
            }
            override fun close(generation: Long) = Unit
        }
        val session = DeviceSession(DeviceRole.COFFEE, driver, { now }, trackCoffeeDelivery = true)
        fun complete(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = calls.last()
            session.onComplete(g, t, result)
        }
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        // Exact firmware 1.1.4 post-restart reconnect trace (bootstrap 0x8301 cupCount=0 + 0x40 cupCount=0).
        session.connect(address, CoffeeAuthentication(LocalDateTime.of(2026, 12, 4, 6, 44, 17), "123456"))
        complete()
        complete(OperationResult.Success(listOf(
            CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
            CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
        )))
        complete(); complete()
        now = 200L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("8301143c5c00803c3c00000076"), now)
        assertEquals(DeviceState.READY, session.state)
        assertNull(session.latestOrdinaryCoffeeSettings)
        val bootstrap = requireNotNull(session.preheatSettingsBaseline)
        assertEquals(0, bootstrap.value.cupCount)

        now = 300L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("400023d0320c630f0000000000000000035dbf"), now)
        val idle = requireNotNull(session.latestNativeIdle)
        assertEquals(0, idle.value.cupCount)

        val settingsAt = ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
            currentSource = session.coffeeReadbackCursor?.source,
            requestSource = null,
            snapshotSettings = bootstrap.value,
            ordinary = session.latestOrdinaryCoffeeSettings,
            baseline = bootstrap,
            nowMs = now,
        )
        assertNotNull(settingsAt)

        // Wrong machine address still blocks acknowledgement.
        val wrongMachine = MachineWriteRecoveryState.CupResetEvidence(
            address = "AA:BB:CC:DD:EE:02",
            settingsCount = bootstrap.value.cupCount,
            settingsSerial = 1L,
            idleCount = idle.value.cupCount,
            idleSerial = 1L,
            idleAtMs = idle.capturedAtMs,
            nowMs = now,
            writeActive = false,
        )
        assertEquals(
            MachineWriteAcknowledgement.Result.WAITING,
            MachineWriteAcknowledgement.acknowledge(
                recovery, true, MachineWriteAcknowledgement.Request.CupReset(wrongMachine, 0L, 0L),
            ),
        )
        assertTrue(recovery.pending)

        // Mismatched cup count still blocks acknowledgement.
        val mismatched = MachineWriteRecoveryState.CupResetEvidence(
            address = session.address,
            settingsCount = bootstrap.value.cupCount,
            settingsSerial = 1L,
            idleCount = 1,
            idleSerial = 1L,
            idleAtMs = idle.capturedAtMs,
            nowMs = now,
            writeActive = false,
        )
        assertEquals(
            MachineWriteAcknowledgement.Result.WAITING,
            MachineWriteAcknowledgement.acknowledge(
                recovery, true, MachineWriteAcknowledgement.Request.CupReset(mismatched, 0L, 0L),
            ),
        )
        assertTrue(recovery.pending)

        // Matching original machine with fresh bootstrap Settings(0) + Idle(0) clears recovery.
        val evidence = MachineWriteRecoveryState.CupResetEvidence(
            address = session.address,
            settingsCount = bootstrap.value.cupCount,
            settingsSerial = 1L,
            idleCount = idle.value.cupCount,
            idleSerial = 1L,
            idleAtMs = idle.capturedAtMs,
            nowMs = now,
            writeActive = false,
        )
        assertEquals(
            MachineWriteAcknowledgement.Result.ACKNOWLEDGED,
            MachineWriteAcknowledgement.acknowledge(
                recovery, true, MachineWriteAcknowledgement.Request.CupReset(evidence, 0L, 0L),
                expectedOwner = recovery.captureOwnership(),
            ),
        )
        assertFalse(recovery.pending)
    }

    @Test fun firmware114CupResetTriggersOneBoundedSettingsSyncAndConfirmsWithoutTimeout() {
        val address = "AA:BB:CC:DD:EE:01"
        val recovery = MachineWriteRecoveryState(MemoryStorage())
        var now = 100L
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                calls += Triple(generation, token, operation)
                return true
            }
            override fun close(generation: Long) = Unit
        }
        val session = DeviceSession(DeviceRole.COFFEE, driver, { now }, trackCoffeeDelivery = true)
        fun complete(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = calls.last()
            session.onComplete(g, t, result)
        }
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        // Connect with firmware 1.1.4 cupCount=22 (exact wire frames from trace-265 / trace-273).
        session.connect(address, CoffeeAuthentication(LocalDateTime.of(2026, 12, 3, 7, 3, 34), "123456"))
        complete()
        complete(OperationResult.Success(listOf(
            CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
            CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
        )))
        complete(); complete()
        now = 200L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("8301143c5c0a803c3c0016006a"), now)
        now = 300L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("400023de320c550f0000000000000016035894"), now)
        assertEquals(DeviceState.READY, session.state)
        assertNull(session.latestOrdinaryCoffeeSettings)

        val tracker = CupResetTracker()
        val reg = MachineWriteRegistration.begin(
            recovery, address, MachineWriteRegistration.Request.CupReset(tracker, 22, 1L, 1L),
        ) as MachineWriteRegistration.Result.Registered
        val owner = requireNotNull(recovery.captureOwnership())
        val source = requireNotNull(session.coffeeReadbackCursor).source

        var cut: PassiveCoffeeReadback? = null
        var resetResult: OperationResult? = null
        session.resetCupCount(22) { res ->
            resetResult = res
            val outcome = MachineWriteResult.apply(reg.token, res, MachineWriteResult.Request.CupReset(tracker, 1L, 1L))
            assertEquals(MachineWriteResult.Outcome.WAITING, outcome)
            cut = PassiveCoffeeReadback.after(source, session.coffeeReadbackCursor, now)
        }
        assertArrayEquals(
            CoffeeCommands.resetCupCount().frame.toByteArray(),
            (calls.last().third as GattOperation.Write).bytes,
        )
        assertFalse(session.canRefreshCupResetSettings)
        assertFalse(tracker.permitsSettingsRefresh(reg.token))

        now = 335L
        complete()
        assertTrue(resetResult is OperationResult.Success)
        assertEquals(CupResetTracker.State.WAITING_ZERO, tracker.state)
        assertTrue(session.canRefreshCupResetSettings)
        assertTrue(tracker.permitsSettingsRefresh(reg.token))
        assertTrue(
            MachineWriteDispatchPermit.allows(
                reg.token,
                MachineWriteDispatchPermit.Request.CupResetSettingsRefresh(tracker),
                MachineWriteDispatchPermit.Context(recovery, address, session.address, false, false, false, false),
            ),
        )

        // Machine sends 8A02A5A588 ACK (unknown) and IdleTelemetry(cupCount=0), with NO unsolicited 0x8301.
        now = 390L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("8a02a5a588"), now)
        now = 1_380L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("400023d8320c570f0000000000000000035987"), now)
        val idleZero = requireNotNull(session.latestNativeIdle)
        assertEquals(0, idleZero.value.cupCount)
        assertTrue(requireNotNull(cut).idle(idleZero, idleZero.value, now))
        assertFalse(requireNotNull(cut).cupPair(session.latestOrdinaryCoffeeSettings, idleZero, now))

        // Trigger one-shot authenticated settings sync (0x01, never retrying 0x0A).
        val writesBeforeSync = calls.count { it.third is GattOperation.Write }
        var syncResult: OperationResult? = null
        session.refreshCupResetSettings({
            recovery.owns(owner) && MachineWriteDispatchPermit.allows(
                reg.token,
                MachineWriteDispatchPermit.Request.CupResetSettingsRefresh(tracker),
                MachineWriteDispatchPermit.Context(recovery, address, session.address, false, false, false, false),
            )
        }) { syncResult = it }
        assertEquals(writesBeforeSync + 1, calls.count { it.third is GattOperation.Write })
        val syncWrite = calls.last().third as GattOperation.Write
        assertEquals(15, syncWrite.bytes.size)
        assertEquals(1, syncWrite.bytes[0].toInt() and 0xFF)
        assertFalse(session.canRefreshCupResetSettings)

        now = 1_410L
        complete()
        assertTrue(syncResult is OperationResult.Success)

        // Second refresh attempt MUST fail (strictly one-shot).
        var secondSync: OperationResult? = null
        session.refreshCupResetSettings({ true }) { secondSync = it }
        assertTrue(secondSync is OperationResult.Failed)
        assertEquals(writesBeforeSync + 1, calls.count { it.third is GattOperation.Write })

        // Machine responds with 0x8301 (cupCount=0) in READY -> paired readback confirms & clears recovery!
        now = 1_460L
        session.onNotification(session.generation, KnownGatt.coffeeNotify, hex("8301143c5c00803c3c00000076"), now)
        val ordinaryZero = requireNotNull(session.latestOrdinaryCoffeeSettings)
        assertEquals(0, ordinaryZero.value.cupCount)
        assertTrue(requireNotNull(cut).cupPair(ordinaryZero, idleZero, now))

        val events = CupResetReadback.observePair(
            tracker,
            recovery,
            CupResetReadback.Sample.Settings(2L, ordinaryZero.value.cupCount),
            CupResetReadback.Sample.Idle(2L, idleZero.value.cupCount),
        ) { recovery.clear(owner) }
        assertEquals(listOf(CupResetReadback.Event.CONFIRMED), events)
        assertEquals(CupResetTracker.State.CONFIRMED, tracker.state)
        assertFalse(recovery.pending)
        assertFalse(tracker.permitsSettingsRefresh(reg.token))
    }

    @Test fun cupResetRefreshBoundsDisconnectExpiryAndFailedReset() {
        // Failed 0x0A must not arm settings refresh.
        run {
            val f = CoffeeSessionFixture(trackCoffeeDelivery = true)
            f.now = 10L
            f.session.resetCupCount(25) { }
            f.complete(OperationResult.Failed("gatt write failed"))
            assertFalse(f.session.canRefreshCupResetSettings)
        }

        // Disconnect clears armed refresh.
        run {
            val f = CoffeeSessionFixture(trackCoffeeDelivery = true)
            f.now = 10L
            f.session.resetCupCount(25) { }
            f.complete()
            assertTrue(f.session.canRefreshCupResetSettings)
            f.session.disconnect()
            assertFalse(f.session.canRefreshCupResetSettings)
        }

        // Deadline (12s) expires armed refresh without writing.
        run {
            val f = CoffeeSessionFixture(trackCoffeeDelivery = true)
            f.now = 10L
            f.session.resetCupCount(25) { }
            f.complete()
            assertTrue(f.session.canRefreshCupResetSettings)
            f.now = 12_010L
            f.idle(f.now)
            assertFalse(f.session.canRefreshCupResetSettings)
            val writesBefore = f.calls.count { it.third is GattOperation.Write }
            var res: OperationResult? = null
            f.session.refreshCupResetSettings({ true }) { res = it }
            assertTrue(res is OperationResult.Failed)
            assertEquals(writesBefore, f.calls.count { it.third is GattOperation.Write })
        }

        // Permit rejects wrong address, active shot, and non-WAITING_ZERO states.
        run {
            val address = "AA:BB:CC:DD:EE:01"
            val recovery = MachineWriteRecoveryState(MemoryStorage())
            val tracker = CupResetTracker()
            val reg = MachineWriteRegistration.begin(
                recovery, address, MachineWriteRegistration.Request.CupReset(tracker, 22, 1L, 1L),
            ) as MachineWriteRegistration.Result.Registered
            val req = MachineWriteDispatchPermit.Request.CupResetSettingsRefresh(tracker)
            // WRITING is not eligible for post-write sync.
            assertFalse(
                MachineWriteDispatchPermit.allows(
                    reg.token, req,
                    MachineWriteDispatchPermit.Context(recovery, address, address, false, false, false, false),
                ),
            )
            tracker.written(reg.token, OperationResult.Success(), 1L, 1L)
            assertTrue(
                MachineWriteDispatchPermit.allows(
                    reg.token, req,
                    MachineWriteDispatchPermit.Context(recovery, address, address, false, false, false, false),
                ),
            )
            assertFalse(
                MachineWriteDispatchPermit.allows(
                    reg.token, req,
                    MachineWriteDispatchPermit.Context(recovery, address, "AA:BB:CC:DD:EE:02", false, false, false, false),
                ),
            )
            assertFalse(
                MachineWriteDispatchPermit.allows(
                    reg.token, req,
                    MachineWriteDispatchPermit.Context(recovery, address, address, false, false, true, false),
                ),
            )
            tracker.timeout(reg.token, 1L, 1L)
            assertFalse(
                MachineWriteDispatchPermit.allows(
                    reg.token, req,
                    MachineWriteDispatchPermit.Context(recovery, address, address, false, false, false, false),
                ),
            )
        }
    }
}
