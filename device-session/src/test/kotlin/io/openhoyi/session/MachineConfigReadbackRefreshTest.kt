package io.openhoyi.session

import io.openhoyi.protocol.*
import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

/** Synthetic transport tests for active post-write readback across all machine config writes. */
class MachineConfigReadbackRefreshTest {
    private class Driver : GattDriver {
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
            calls += Triple(generation, token, operation)
            return true
        }
        override fun close(generation: Long) {}
        val writes get() = calls.mapNotNull { it.third as? GattOperation.Write }
    }

    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private inner class Fixture(val v2: Boolean = true) {
        val driver = Driver()
        var now = 0L
        val wallTime: LocalDateTime = LocalDateTime.of(2026, 12, 8, 9, 0, 0)
        val settingsTracker = SettingsWriteTracker()
        val scheduleTracker = SleepScheduleWriteTracker()
        var settingsSerial = 0L
        var sleepFirstSerial = 0L
        var sleepSecondSerial = 0L
        var lastFirst: SleepPart? = null
        var lastSecond: SleepPart? = null
        val session: DeviceSession = DeviceSession(
            DeviceRole.COFFEE, driver, { now },
            stateChanged = { state ->
                if (state != DeviceState.READY) {
                    settingsTracker.disconnected(settingsSerial)
                    scheduleTracker.disconnected(sleepFirstSerial, sleepSecondSerial)
                }
            },
            coffeeFrame = { frame, _ ->
                when (frame) {
                    is Settings -> {
                        settingsSerial++
                        settingsTracker.observe(settingsSerial, frame)
                    }
                    is SleepPart -> {
                        if (frame.firstDaySundayIndex == 0) {
                            sleepFirstSerial++
                            lastFirst = frame
                        } else {
                            sleepSecondSerial++
                            lastSecond = frame
                        }
                        scheduleTracker.observe(sleepFirstSerial, sleepSecondSerial, lastFirst, lastSecond)
                    }
                    else -> Unit
                }
            },
            wallClock = { wallTime },
            trackCoffeeDelivery = v2,
        )
        // flags = 0xFD: bit7=1, bit6=1, bit5=1(brew), bit4=1(steam), bit3=1(light), bit2=1(studio), bit1=0(tank), bit0=1(scheduleOn)
        val initialSettings = hex("830113FD5C007D0F350019006E")
        val initialSleepFirst = hex("8340FE0A00071E0A00071E0A00071E0A00071E3D")
        val initialSleepSecond = hex("83800A00071E0A00071E0A00071E10")

        init {
            connect()
        }

        fun connect(address: String = "coffee") {
            session.connect(address, CoffeeAuthentication(wallTime, "123456"))
            complete()
            complete(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
                CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
            )))
            complete()
            complete()
            receive(initialSettings)
            receive(initialSleepFirst)
            receive(initialSleepSecond)
            idle()
            assertEquals(DeviceState.READY, session.state)
        }

        fun idle() {
            session.onNotification(session.generation, KnownGatt.coffeeNotify,
                hex("400024BF2F1C770B00000000000000190321AF"), now)
        }

        fun advance(time: Long) {
            now = time
            idle()
            session.tick()
        }

        fun complete(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = driver.calls.last()
            session.onComplete(g, t, result)
        }

        fun receive(bytes: ByteArray) {
            session.onNotification(session.generation, KnownGatt.coffeeNotify, bytes, now)
        }

        fun settingsWithFlags(flags: Int): ByteArray = initialSettings.copyOf().also {
            it[3] = flags.toByte()
            it[it.lastIndex] = it.dropLast(1).fold(0) { a, v -> a xor (v.toInt() and 255) }.toByte()
        }

        fun sleepFirstWithEnabled(bits: Int): ByteArray = initialSleepFirst.copyOf().also {
            it[2] = bits.toByte()
            it[it.lastIndex] = it.dropLast(1).fold(0) { a, v -> a xor (v.toInt() and 255) }.toByte()
        }

        fun beginSetting(change: MachineSettingChange): Long {
            val token = requireNotNull(settingsTracker.begin(change))
            session.writeSettingWithEvidence(change, { settingsTracker.permitsWrite(token) }) { result, _ ->
                settingsTracker.written(token, result, settingsSerial)
                if (result is OperationResult.Success && SettingsReadbackPolicy.supports(change)) {
                    session.refreshBoilerSettings({ settingsTracker.permitsBoilerRefresh(token) }) { _, _ -> }
                }
            }
            return token
        }

        fun beginSchedule(expected: WeeklySleepSchedule, target: WeeklySleepSchedule): Long {
            val token = requireNotNull(scheduleTracker.begin(target, sleepFirstSerial, sleepSecondSerial))
            session.writeSleepSchedule(target, expected, { scheduleTracker.permitsWrite(token) }) { result ->
                scheduleTracker.written(token, result, sleepFirstSerial, sleepSecondSerial, lastFirst, lastSecond)
                if (result is OperationResult.Success) {
                    session.refreshSleepScheduleReadback({ scheduleTracker.permitsReadbackRefresh(token) }) { _, _ -> }
                }
            }
            return token
        }
    }

    @Test fun lightWaterRunModeAndScheduleToggleTriggerBounded0x01ReadbackWithoutReplay() {
        val cases = listOf(
            MachineSettingChange.Light(false) to (0xFD and 0x08.inv()),
            MachineSettingChange.WaterSupply(true) to (0xFD or 0x02),
            MachineSettingChange.RunMode(false) to (0xFD and 0x04.inv()),
            MachineSettingChange.SleepScheduleEnabled(false) to (0xFD and 0x01.inv()),
        )
        for ((change, expectedFlags) in cases) {
            assertTrue(SettingsReadbackPolicy.supports(change))
            assertFalse(SettingsReadbackPolicy.isBoiler(change))
            val f = Fixture()
            val before = f.driver.writes.size
            val expectedCmd = CoffeeCommands.setting(change).frame.toByteArray()
            f.beginSetting(change)
            f.complete()
            assertEquals(SettingsWriteTracker.State.WAITING_READBACK, f.settingsTracker.state)

            f.advance(249)
            assertEquals(before + 1, f.driver.writes.size)
            f.advance(250)
            assertEquals(before + 2, f.driver.writes.size)
            assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
            f.complete()
            // Still waiting if 0x83 hasn't arrived yet -> second bounded 0x01 at 1250ms.
            f.advance(1250)
            assertEquals(before + 3, f.driver.writes.size)
            assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
            f.receive(f.settingsWithFlags(expectedFlags))
            f.complete()

            assertEquals(SettingsWriteTracker.State.CONFIRMED, f.settingsTracker.state)
            assertFalse(f.session.canReconnectBoilerSettings)
            assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(expectedCmd) })
        }
    }

    @Test fun ordinarySettingReadbackStillFiresIfBaselineCrosses180sDuringPostWriteGrace() {
        val f = Fixture()
        f.advance(179_900)
        val before = f.driver.writes.size
        val change = MachineSettingChange.Light(false)
        f.beginSetting(change)
        f.complete()
        f.advance(180_150)
        assertEquals(listOf(0x0E, 0x01), f.driver.writes.drop(before).map { it.bytes[0].toInt() and 0xFF })
        f.complete()
        f.receive(f.settingsWithFlags(0xFD and 0x08.inv()))
        assertEquals(SettingsWriteTracker.State.CONFIRMED, f.settingsTracker.state)
    }

    @Test fun unknownLightWriteAllowsReadOnlyRecoveryWithoutReplayingCommand() {
        val f = Fixture()
        val change = MachineSettingChange.Light(false)
        val expectedCmd = CoffeeCommands.setting(change).frame.toByteArray()
        val token = f.beginSetting(change)
        f.complete()
        f.advance(250); f.complete()
        f.advance(1250); f.complete()
        f.advance(6000)
        assertTrue(f.settingsTracker.timeout(token, f.settingsSerial))
        assertEquals(SettingsWriteTracker.State.UNKNOWN, f.settingsTracker.state)

        // Even after 180s expiry, read-only recovery is eligible without replaying Light.
        f.advance(185_000)
        assertTrue(f.session.canRefreshUnknownBoilerSettings)
        val count = f.driver.writes.size
        f.session.refreshUnknownBoilerSettings({ f.settingsTracker.permitsBoilerRecovery(token) }) { _, _ -> }
        f.advance(185_250)
        assertEquals(count + 1, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.receive(f.settingsWithFlags(0xFD and 0x08.inv()))
        f.complete()
        assertEquals(SettingsWriteTracker.State.CONFIRMED, f.settingsTracker.state)
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(expectedCmd) })
    }

    @Test fun weeklyScheduleWriteTriggersActive0x01WhenNoPassiveReadbackArrives() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val before = f.driver.writes.size
        val frames = CoffeeCommands.sleepSchedule(target)
        f.beginSchedule(expected, target)
        f.complete() // first 0x09 packet
        f.advance(500)
        f.complete() // second 0x09 packet
        assertEquals(SleepScheduleWriteTracker.State.WAITING_READBACK, f.scheduleTracker.state)
        assertEquals(before + 2, f.driver.writes.size)

        // Passive grace window: no 0x01 before +700ms (500 + 699 = 1199, avoids 350ms STM32 EEPROM write)
        f.advance(1199)
        assertEquals(before + 2, f.driver.writes.size)

        // Active 0x01 at +700ms (1200ms)
        f.advance(1200)
        assertEquals(before + 3, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.complete()

        // Must NOT send a second 0x01 before +4200ms (4700ms), so firmware's 2-tick 1Hz 0x83 0x40 -> 0x83 0x80 is never aborted.
        f.advance(2700)
        assertEquals(before + 3, f.driver.writes.size)
        f.advance(4699)
        assertEquals(before + 3, f.driver.writes.size)

        // Second bounded 0x01 at +4200ms (4700ms) if still waiting
        f.advance(4700)
        assertEquals(before + 4, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.receive(f.sleepFirstWithEnabled(0x7E))
        f.receive(f.initialSleepSecond)
        f.complete()

        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, f.scheduleTracker.state)
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(frames[0].frame.toByteArray()) })
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(frames[1].frame.toByteArray()) })
    }

    @Test fun weeklyScheduleTwoTickFirmwareCadenceConfirmsOnSingle0x01() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val before = f.driver.writes.size
        f.beginSchedule(expected, target)
        f.complete()
        f.advance(500); f.complete()
        f.advance(1200); f.complete() // single 0x01 at +700ms
        assertEquals(before + 3, f.driver.writes.size)
        // Firmware 1Hz tick 1: 0x83 0x40 ~810ms after 0x01
        f.advance(2010)
        f.receive(f.sleepFirstWithEnabled(0x7E))
        assertEquals(SleepScheduleWriteTracker.State.WAITING_READBACK, f.scheduleTracker.state)
        // Firmware 1Hz tick 2: 0x83 0x80 ~1800ms after 0x01 (3000ms) — must arrive without a second 0x01
        f.advance(3000)
        assertEquals(before + 3, f.driver.writes.size)
        f.receive(f.initialSleepSecond)
        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, f.scheduleTracker.state)
        f.advance(5200)
        assertEquals(before + 3, f.driver.writes.size)
    }

    @Test fun delayedFirstWeekly0x01StillPreserves3500msSpacingBeforeSecond0x01() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val before = f.driver.writes.size
        f.beginSchedule(expected, target)
        f.complete()
        f.advance(500); f.complete() // startedAt = 500, due = [1200, 4700]
        // Delay first tick until 2500ms so Attempt 1 dispatches late (lastDispatchAt = 2500)
        f.advance(2500)
        assertEquals(before + 3, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.complete()
        // At 4700 (original due[1]) and 5999 (2500 + 3499), Attempt 2 must NOT fire yet.
        f.advance(4700)
        assertEquals(before + 3, f.driver.writes.size)
        f.advance(5999)
        assertEquals(before + 3, f.driver.writes.size)
        // At 6000 (2500 + 3500), Attempt 2 fires cleanly inside the 10s deadline.
        f.advance(6000)
        assertEquals(before + 4, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
    }

    @Test fun weeklySchedulePacket2AcceptsPostPacket1MonThuReadbackFullAndMidPairAndRejectsUnrelated() {
        fun encodeSleepParts(plan: WeeklySleepSchedule): Pair<ByteArray, ByteArray> {
            var bits = 0
            for (d in plan.days) bits = (bits or (if (d.enabled) 1 else 0)) shl 1
            val first = ByteArray(20).apply {
                this[0] = 0x83.toByte(); this[1] = 0x40; this[2] = (bits and 0xFF).toByte()
                for (i in 0 until 4) {
                    val t = plan.days[i].time
                    this[3 + i * 4] = t.sleepHour.toByte(); this[4 + i * 4] = t.sleepMinute.toByte()
                    this[5 + i * 4] = t.wakeHour.toByte(); this[6 + i * 4] = t.wakeMinute.toByte()
                }
                this[19] = (0 until 19).fold(0) { acc, idx -> acc xor (this[idx].toInt() and 0xFF) }.toByte()
            }
            val second = ByteArray(15).apply {
                this[0] = 0x83.toByte(); this[1] = 0x80.toByte()
                for (i in 0 until 3) {
                    val t = plan.days[i + 4].time
                    this[2 + i * 4] = t.sleepHour.toByte(); this[3 + i * 4] = t.sleepMinute.toByte()
                    this[4 + i * 4] = t.wakeHour.toByte(); this[5 + i * 4] = t.wakeMinute.toByte()
                }
                this[14] = (0 until 14).fold(0) { acc, idx -> acc xor (this[idx].toInt() and 0xFF) }.toByte()
            }
            return first to second
        }
        // mode 0: full pair after Packet 1 (Mon-Thu updated, Sun/Fri/Sat baseline) -> accepted
        // mode 1: mid-pair after Packet 1 (only 0x83 0x40 arrived with Mon-Thu updated, 0x83 0x80 still baseline) -> accepted
        // mode 2: unrelated Friday mutation -> rejected as Unknown
        for (mode in 0..2) {
            val f = Fixture()
            val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
            val target = WeeklySleepSchedule(List(7) { WeeklySleepDay(false, SleepDay(22, 30, 8, 15)) })
            val afterFirst = WeeklySleepSchedule(
                listOf(expected.days[0]) + target.days.subList(1, 5) + expected.days.subList(5, 7)
            )
            var result: OperationResult? = null
            f.session.writeSleepSchedule(target, expected) { result = it }
            f.complete() // Packet 1 (Mon-Thu) written
            val writesAfterFirst = f.driver.writes.size
            val (firstPost, secondPost) = encodeSleepParts(
                if (mode == 2) WeeklySleepSchedule(afterFirst.days.mapIndexed { i, d ->
                    if (i == 5) d.copy(time = d.time.copy(sleepHour = 19)) else d
                }) else afterFirst
            )
            f.receive(firstPost)
            if (mode == 0 || mode == 2) f.receive(secondPost)
            f.advance(500)
            if (mode == 2) {
                assertTrue(result is OperationResult.Unknown)
                assertEquals(writesAfterFirst, f.driver.writes.size)
            } else {
                assertNull(result)
                assertEquals(writesAfterFirst + 1, f.driver.writes.size)
                f.complete()
                assertTrue(result is OperationResult.Success)
            }
        }
    }

    @Test fun weeklySchedulePassiveReadbackSuppressesExtra0x01() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val before = f.driver.writes.size
        f.beginSchedule(expected, target)
        f.complete()
        f.advance(500)
        f.complete()
        f.advance(510)
        f.receive(f.sleepFirstWithEnabled(0x7E))
        f.receive(f.initialSleepSecond)
        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, f.scheduleTracker.state)
        f.advance(1000)
        f.advance(3000)
        assertEquals(before + 2, f.driver.writes.size)
    }

    @Test fun weeklyScheduleUnknownRecoverySendsSingle0x01NeverReplays0x09() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val token = f.beginSchedule(expected, target)
        f.complete()
        f.advance(500); f.complete()
        f.advance(1200); f.complete()
        f.advance(4700); f.complete()
        f.advance(10500)
        assertTrue(f.scheduleTracker.timeout(token, f.sleepFirstSerial, f.sleepSecondSerial))
        assertEquals(SleepScheduleWriteTracker.State.UNKNOWN, f.scheduleTracker.state)
        assertTrue(f.session.canRefreshUnknownSleepSchedule)

        // A rejected direct writeSleepSchedule must not wipe the active readback recovery state.
        var rejected: OperationResult? = null
        f.session.writeSleepSchedule(target, target) { rejected = it }
        assertTrue(rejected is OperationResult.Failed)
        assertTrue(f.session.canRefreshUnknownSleepSchedule)

        val count = f.driver.writes.size
        f.session.refreshUnknownSleepSchedule({ f.scheduleTracker.permitsReadbackRecovery(token) }) { _, _ -> }
        assertTrue(f.session.sleepScheduleRecoveryBusy)
        f.advance(10750)
        assertEquals(count + 1, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.receive(f.sleepFirstWithEnabled(0x7E))
        f.receive(f.initialSleepSecond)
        f.complete()
        assertEquals(SleepScheduleWriteTracker.State.RECONCILED, f.scheduleTracker.state)
        assertFalse(f.scheduleTracker.permitsReadbackRecovery(token))
        f.session.disconnect()
        assertFalse(f.session.canRefreshUnknownSleepSchedule)
    }

    @Test fun weeklySchedulePast180sSendsBothPacketsAndConfirmsVia0x01() {
        val f = Fixture()
        f.advance(185_000)
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val before = f.driver.writes.size
        val frames = CoffeeCommands.sleepSchedule(target)
        f.beginSchedule(expected, target)
        f.complete() // Packet 1
        f.advance(185_500)
        assertEquals(before + 2, f.driver.writes.size)
        assertTrue(f.driver.writes.last().bytes.contentEquals(frames[1].frame.toByteArray()))
        f.complete() // Packet 2
        assertEquals(SleepScheduleWriteTracker.State.WAITING_READBACK, f.scheduleTracker.state)

        f.advance(186_200) // +700ms 0x01
        assertEquals(before + 3, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.complete()
        f.advance(187_100); f.receive(f.sleepFirstWithEnabled(0x7E))
        f.advance(188_100); f.receive(f.initialSleepSecond)
        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, f.scheduleTracker.state)
    }

    @Test fun weeklyScheduleTransientIdleGapDoesNotKillSecond0x01Retry() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val before = f.driver.writes.size
        f.beginSchedule(expected, target)
        f.complete()
        f.advance(500); f.complete()
        f.advance(1200); f.complete() // Attempt 1 (0x01)
        assertEquals(before + 3, f.driver.writes.size)

        // Simulate firmware 2-second 0x40 idle suppression while ticking without idle packets.
        f.now = 2_800; f.session.tick()
        f.now = 3_100; f.session.tick()
        // Fresh 0x40 resumes before Attempt 2 (+4200ms = 4700ms).
        f.advance(4_700)
        assertEquals(before + 4, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
    }

    @Test fun weeklyScheduleSecondPacketFailureStillPermitsSameConnectionReadOnly0x01() {
        val f = Fixture()
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(f.lastFirst, f.lastSecond))
        val target = WeeklySleepSchedule(expected.days.mapIndexed { i, d ->
            if (i == 0) d.copy(enabled = !d.enabled) else d
        })
        val frames = CoffeeCommands.sleepSchedule(target)
        val token = f.beginSchedule(expected, target)
        f.complete() // Packet 1 OK
        f.advance(500)
        f.complete(OperationResult.Failed("att write error")) // Packet 2 fails -> Unknown
        assertEquals(SleepScheduleWriteTracker.State.UNKNOWN, f.scheduleTracker.state)
        assertTrue("Same READY connection must allow read-only 0x01 refresh", f.session.canRefreshUnknownSleepSchedule)

        val before = f.driver.writes.size
        f.session.refreshUnknownSleepSchedule({ f.scheduleTracker.permitsReadbackRecovery(token) }) { _, _ -> }
        f.advance(750)
        assertEquals(before + 1, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(frames[0].frame.toByteArray()) })
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(frames[1].frame.toByteArray()) })
    }

    @Test fun settingsStayValidWithinConnectionAndFactoryUnconfiguredWeeklyScheduleIsRecognized() {
        assertFalse(SettingsFreshness.isFresh(null, 160_000))
        assertFalse(SettingsFreshness.isFresh(-1, 0))
        assertFalse(SettingsFreshness.isFresh(101, 100))
        assertTrue(SettingsFreshness.isFresh(0, 180_001))
        assertTrue(SettingsFreshness.isFresh(0, 3_600_000))

        // Real firmware 1.1.6 factory-unconfigured weekly sleep readback frames (0x7F/0xFF).
        val first = (HoyiCodec.decodeLive(hex("8340fe7fffffff7fffffff7fffffff7fffffff3d")) as DecodeResult.Valid).value as SleepPart
        val second = (HoyiCodec.decodeLive(hex("83807fffffff7fffffff7fffffff83")) as DecodeResult.Valid).value as SleepPart
        assertTrue(SleepScheduleFreshness.hasFreshPair(first, 1_000, second, 2_000, 300_000))
        assertTrue(SleepScheduleFreshness.isUnconfigured(first, second))
        assertFalse(SleepScheduleFreshness.isFresh(first, 1_000, second, 2_000, 300_000))

        // Mid-sequence grace between 0x83 0x40 and 0x83 0x80 (~1s firmware cadence).
        assertTrue(SleepScheduleFreshness.isAwaitingSecondPart(first, 1_000, null, 1_350))
        assertTrue(SleepScheduleFreshness.isAwaitingSecondPart(first, 1_000, null, 4_000))
        assertFalse(SleepScheduleFreshness.isAwaitingSecondPart(first, 1_000, null, 4_001))
        assertFalse(SleepScheduleFreshness.isAwaitingSecondPart(first, 1_000, 2_000, 2_100))
    }
}
