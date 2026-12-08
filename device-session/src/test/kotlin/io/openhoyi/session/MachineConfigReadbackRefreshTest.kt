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

        // Passive grace window: no 0x01 before +350ms (500 + 349 = 849)
        f.advance(849)
        assertEquals(before + 2, f.driver.writes.size)

        // Active 0x01 at +350ms (850ms)
        f.advance(850)
        assertEquals(before + 3, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.complete()

        // Second bounded 0x01 at +1850ms (2350ms) if still waiting
        f.advance(2350)
        assertEquals(before + 4, f.driver.writes.size)
        assertEquals(0x01, f.driver.writes.last().bytes[0].toInt() and 0xFF)
        f.receive(f.sleepFirstWithEnabled(0x7E))
        f.receive(f.initialSleepSecond)
        f.complete()

        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, f.scheduleTracker.state)
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(frames[0].frame.toByteArray()) })
        assertEquals(1, f.driver.writes.count { it.bytes.contentEquals(frames[1].frame.toByteArray()) })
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
        f.advance(850); f.complete()
        f.advance(2350); f.complete()
        f.advance(8500)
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
        f.advance(8750)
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

    @Test fun proactiveRefreshWindowTriggersBefore180sExpiry() {
        assertFalse(SettingsFreshness.needsProactiveRefresh(null, 160_000))
        assertFalse(SettingsFreshness.needsProactiveRefresh(0, 149_999))
        assertTrue(SettingsFreshness.needsProactiveRefresh(0, 150_000))
        assertTrue(SettingsFreshness.needsProactiveRefresh(0, 180_000))
        assertFalse(SettingsFreshness.needsProactiveRefresh(0, 180_001))
    }
}
