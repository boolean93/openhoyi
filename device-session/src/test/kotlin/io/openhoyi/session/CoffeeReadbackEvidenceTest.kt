package io.openhoyi.session

import io.openhoyi.protocol.*
import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class CoffeeReadbackEvidenceTest {
    private val address = "AA:BB:CC:DD:EE:01"
    private val settings = "830113FD5C007D0F350019006E"
    private val first = "8340FE0A00071E0A00071E0A00071E0A00071E3D"
    private val second = "83800A00071E0A00071E0A00071E10"
    private fun packet(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun sleep(hex: String) = (HoyiCodec.decode(packet(hex)) as DecodeResult.Valid).value as SleepPart

    private class Driver : GattDriver {
        val submitted = mutableListOf<Triple<Long, Long, GattOperation>>()
        override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
            submitted += Triple(generation, token, operation)
            return true
        }
        override fun close(generation: Long) = Unit
    }

    private inner class Fixture(track:Boolean=false) {
        val driver = Driver()
        var now = 100L
        val legacy = mutableListOf<HoyiMessage>()
        val session = DeviceSession(DeviceRole.COFFEE, driver, { now }, coffeeFrame = { f, _ -> legacy += f }, trackCoffeeDelivery=track)
        fun connect(device: String = address, early: Boolean = false) {
            session.connect(device, CoffeeAuthentication(LocalDateTime.of(2026, 11, 1, 0, 0), "123456"))
            assertNull(session.coffeeReadbackCursor)
            complete()
            complete(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
                CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false))))
            complete()
            if (early) receive(settings)
            complete()
            if (!early) receive(settings)
            assertEquals(DeviceState.READY, session.state)
            assertNull(session.latestCoffeeReadbackFrame)
        }
        fun complete(result: OperationResult = OperationResult.Success()) {
            val (generation, token, _) = driver.submitted.last()
            session.onComplete(generation, token, result)
        }
        fun receive(hex: String, generation: Long = session.generation, endpoint: Endpoint = KnownGatt.coffeeNotify, capturedAt:Long=now) {
            session.onNotification(generation, endpoint, packet(hex),capturedAt)
        }
        fun settingsWithDisabled(bit: Int) = packet(settings).also { bytes ->
            bytes[3] = (bytes[3].toInt() and bit.inv()).toByte()
            bytes[bytes.lastIndex] = bytes.dropLast(1).fold(0) { a, b -> a xor (b.toInt() and 255) }.toByte()
        }.joinToString("") { "%02X".format(it.toInt() and 255) }
        fun latest() = requireNotNull(session.latestCoffeeReadbackFrame)
        fun cursor() = requireNotNull(session.coffeeReadbackCursor)
    }

    @Test fun realIngressMarksOnlyAuthenticatedLiveReadbackWithoutChangingLegacyCallback() {
        for (early in listOf(false, true)) {
            val f = Fixture()
            f.connect(early = early)
            assertTrue(f.legacy.single() is Settings)
            val original = f.cursor()
            f.receive(settings, endpoint = KnownGatt.coffeeWrite)
            assertEquals(original.sequence, f.cursor().sequence)
            f.now++
            f.receive(settings)
            val frame = f.latest() as CoffeeReadbackFrame.OrdinarySettings
            assertSame(f.legacy.last(), frame.value)
            assertSame(original.source, frame.cursor.source)
            assertEquals(f.now, frame.receivedAtMs)
            assertEquals(original.sequence + 1, frame.cursor.sequence)
            assertEquals(address, frame.cursor.source.address)
            assertEquals(f.session.generation, frame.cursor.source.generation)
        }
    }

    @Test fun actualSettingCutRequiresCurrentProvenanceAndBothCompanionFields() {
        val f = Fixture(track=true)
        f.connect()
        f.receive(settings)
        f.receive("400024BF2F1C770B00000000000000190321AF")
        val target = MachineSettingChange.StandbyDelay(30,53)
        var receipt: CoffeeReadbackEvidence.Setting? = null
        f.session.writeSettingWithEvidence(target,{true}) { result,cut ->
            assertTrue(result is OperationResult.Success)
            receipt=cut
        }
        val matching="830113FD5C007D1E350019007F"
        f.now=101; f.receive(matching)
        f.now=102; f.complete()
        val proof=requireNotNull(receipt)
        fun check(report:Settings=f.legacy.last() as Settings, intent:MachineSettingChange=target) =
            proof.evaluate(intent,report,f.latest(),f.cursor(),f.now)
        assertNull(check())
        f.now=103; f.receive(matching,capturedAt=101)
        assertNull(check()) // Arrived late to the owner but captured before the transport cut.
        f.now=104; f.receive("830113FD5C007D1E360019007C")
        assertEquals(CoffeeReadbackEvidence.Setting.Observation.DIFFERENT,check())
        f.now=105; f.receive(matching)
        assertEquals(CoffeeReadbackEvidence.Setting.Observation.MATCH,check())
        assertNull(check(intent=MachineSettingChange.StandbyTemperature(53,30)))
        assertNull(check(report=(f.legacy.last() as Settings).copy()))
        val stale=f.latest()
        f.now=106; f.receive(settings)
        assertNull(proof.evaluate(target,(stale as CoffeeReadbackFrame.OrdinarySettings).value,
            stale,f.cursor(),f.now))
        val latest=f.latest()
        val published=f.legacy.last()
        f.now=107; f.receive(matching,capturedAt=105)
        // Rejected at ingress. It cannot replace the current mismatch or serve as proof.
        assertSame(latest,f.latest())
        assertSame(published,f.legacy.last())
        assertEquals(CoffeeReadbackEvidence.Setting.Observation.DIFFERENT,check())
        val rejected=(HoyiCodec.decode(packet(matching)) as DecodeResult.Valid).value as Settings
        assertNull(check(report=rejected))
        val other=Fixture(track=true)
        other.connect()
        other.now=107;other.receive(matching)
        assertNull(proof.evaluate(target,other.legacy.last() as Settings,other.latest(),other.cursor(),other.now))
    }

    @Test fun weeklyMasterUsesBothNativeHalvesAndCannotEnableChangedPlanWhileQueued() {
        val f=Fixture(track=true)
        f.connect()
        f.receive("830113FC5C007D0F350019006F")
        f.receive("400024BF2F1C770B00000000000000190321AF")
        val enable=MachineSettingChange.SleepScheduleEnabled(true)
        var result:OperationResult?=null
        fun submit() {
            result=null
            f.session.writeSettingWithEvidence(enable,{true}) { value, _ -> result=value }
        }
        f.receive(first)
        var sent=f.driver.submitted.size
        submit()
        assertTrue(result is OperationResult.Failed)
        assertEquals(sent,f.driver.submitted.size)

        f.now=101; f.receive(second,capturedAt=99)
        submit()
        assertTrue(result is OperationResult.Failed) // Late P2 captured before the current P1.
        assertEquals(sent,f.driver.submitted.size)
        f.receive(second)

        f.session.setBrewWait(0,{true}) { }
        sent=f.driver.submitted.size
        submit()
        assertNull(result)
        f.now=102; f.receive("8340FE0B00071E0A00071E0A00071E0A00071E3C")
        f.now=103; f.receive(second)
        f.complete()
        assertTrue(result is OperationResult.Failed)
        assertEquals(sent,f.driver.submitted.size)
        submit()
        assertNull(result)
        assertEquals(sent+1,f.driver.submitted.size)
        assertArrayEquals(CoffeeCommands.setting(enable).frame.toByteArray(),
            (f.driver.submitted.last().third as GattOperation.Write).bytes)
    }

    @Test fun exactBoilerWaitsForPostTransportMatchingFieldAndRejectsOldConnection() {
        val f = Fixture().apply { connect(); receive(settings) }
        val original = f.latest() as CoffeeReadbackFrame.OrdinarySettings
        assertTrue(original.value.brewHeating && original.value.steamHeating)
        val requested = MachineSettingChange.BrewHeating(false)
        // Use the real GATT write path; frames seen before completion are below the cut.
        f.receive("400024BF2F1C770B00000000000000190321AF")
        var beforeDispatch: CoffeeReadbackCursor? = null
        var transportSucceeded = false
        var afterSuccess: CoffeeReadbackCursor? = null
        f.session.writeSetting(requested, { beforeDispatch = f.cursor(); true }) {
            transportSucceeded = it is OperationResult.Success
            if (transportSucceeded) afterSuccess = f.cursor()
        }
        assertTrue(f.driver.submitted.last().third is GattOperation.Write)
        f.receive(f.settingsWithDisabled(0x20))
        val preAck = f.latest()
        f.complete()
        assertTrue(transportSucceeded)
        val before = requireNotNull(beforeDispatch)
        val afterWrite = requireNotNull(afterSuccess)
        val evidence = requireNotNull(CoffeeReadbackEvidence.Boiler.start(requested, original, before, afterWrite, f.now))
        assertNull(CoffeeReadbackEvidence.Boiler.start(requested, original, afterWrite, afterWrite, f.now))
        assertFalse(evidence.matches(preAck, f.cursor(), f.now))
        assertNull(CoffeeReadbackEvidence.Boiler.start(MachineSettingChange.BrewHeating(true), original, before, afterWrite, f.now))
        f.receive(f.settingsWithDisabled(0x10)) // other boiler changes; requested field is still ON
        assertFalse(evidence.matches(f.latest(), f.cursor(), f.now))
        f.receive(second)
        assertFalse(evidence.matches(f.latest(), f.cursor(), f.now))
        f.receive(f.settingsWithDisabled(0x20))
        val matching = f.latest()
        assertTrue(evidence.matches(matching, f.cursor(), f.now))
        f.receive(settings)
        assertFalse(evidence.matches(matching, f.cursor(), f.now)) // newer conflicting readback wins
        val oldGeneration = f.session.generation
        f.session.onDisconnected(oldGeneration, "test")
        assertNull(f.session.latestCoffeeReadbackFrame)
        assertFalse(evidence.matches(matching, f.session.coffeeReadbackCursor, f.now))
        f.connect()
        f.receive(f.settingsWithDisabled(0x20), generation = oldGeneration)
        assertNull(f.session.latestCoffeeReadbackFrame)
        f.receive(f.settingsWithDisabled(0x20))
        assertFalse(evidence.matches(f.latest(), f.cursor(), f.now))
    }

    @Test fun sameNumbersFromAnotherHubCannotConfirmAndScheduleCannotReuseOldHalf() {
        val f = Fixture().apply { connect() }
        val other = Fixture().apply { connect() }
        val baseline = f.cursor()
        val sameAddress = other.cursor()
        assertEquals(baseline.source.address, sameAddress.source.address)
        assertEquals(baseline.source.generation, sameAddress.source.generation)
        assertNotSame(baseline.source, sameAddress.source)
        val week = requireNotNull(WeeklySleepSchedule.fromReadback(sleep(first), sleep(second)))
        val evidence = CoffeeReadbackEvidence.Weekly(week, baseline)
        f.receive(second)
        val earlySecond = f.latest()
        assertFalse(evidence.observe(earlySecond, f.cursor(), f.now))
        f.receive(first)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        assertFalse(evidence.observe(earlySecond, f.cursor(), f.now))
        other.receive(second)
        assertFalse(evidence.observe(other.latest(), f.cursor(), f.now))
        f.receive(settings)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.receive(second)
        assertTrue(evidence.observe(f.latest(), f.cursor(), f.now))
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
    }
    @Test fun staleScheduleFirstHalfCannotCombineWithFreshSecond() {
        val f = Fixture().apply { connect() }
        val week = requireNotNull(WeeklySleepSchedule.fromReadback(sleep(first), sleep(second)))
        val evidence = CoffeeReadbackEvidence.Weekly(week, f.cursor())
        f.receive(first)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.now += SleepScheduleFreshness.MAX_PAIR_GAP_MS + 1
        f.receive(second)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.receive(first)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.receive(second)
        assertTrue(evidence.observe(f.latest(), f.cursor(), f.now))
    }

    @Test fun scheduleCutTakenOnlyAfterActualSecondWriteAndPairMustMatchWholeTarget() {
        val f = Fixture().apply {
            connect()
            receive("400024BF2F1C770B00000000000000190321AF")
            receive(first)
            receive(second)
        }
        val expected = requireNotNull(WeeklySleepSchedule.fromReadback(sleep(first), sleep(second)))
        val changedFirst = first.replace("8340FE", "83407E")
        val target = requireNotNull(WeeklySleepSchedule.fromReadback(sleep(changedFirst), sleep(second)))
        val initialWrites = f.driver.submitted.size
        var finished: CoffeeReadbackCursor? = null
        f.session.writeSleepSchedule(target, expected) {
            assertTrue(it is OperationResult.Success)
            finished = f.cursor()
        }
        assertEquals(initialWrites + 1, f.driver.submitted.size)
        f.complete()
        assertNull(finished)
        f.now += 500
        f.session.tick()
        assertEquals(initialWrites + 2, f.driver.submitted.size)
        f.receive(changedFirst)
        val preSecondAck = f.latest()
        f.complete()
        val evidence = CoffeeReadbackEvidence.Weekly(target, requireNotNull(finished))
        assertFalse(evidence.observe(preSecondAck, f.cursor(), f.now))
        f.receive(second)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.receive(first)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.receive(second)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now)) // complete pair, wrong Sunday enable
        f.receive(changedFirst)
        assertFalse(evidence.observe(f.latest(), f.cursor(), f.now))
        f.receive(second)
        assertTrue(evidence.observe(f.latest(), f.cursor(), f.now))
    }

    @Test fun standbyBootstrapBaselinePermitsInitialStandbyDelayAndTemperatureInV2() {
        val bootstrap114 = "8301143c5c14823c3c001f027d" // fw 1.1.4, standbyMinutes=60, standbyTemp=60
        val idle114 = "400007c606f04b00000000000000001f2fa9a5"
        fun withXor(vararg bytes: Int): String {
            val out = IntArray(bytes.size + 1)
            var x = 0
            for (i in bytes.indices) { out[i] = bytes[i]; x = x xor (bytes[i] and 0xFF) }
            out[bytes.size] = x
            return out.joinToString("") { "%02x".format(it and 0xFF) }
        }
        fun connectBootstrap(): Fixture {
            val f = Fixture(track = true)
            f.session.connect(address, CoffeeAuthentication(LocalDateTime.of(2026, 12, 23, 8, 23, 28), "123456"))
            f.complete()
            f.complete(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
                CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false))))
            f.complete()
            f.complete()
            f.receive(bootstrap114)
            assertEquals(DeviceState.READY, f.session.state)
            assertNull(f.session.latestOrdinaryCoffeeSettings)
            assertNotNull(f.session.preheatSettingsBaseline)
            f.receive(idle114)
            return f
        }

        // 1) Initial StandbyDelay(30, 60) succeeds using authenticated bootstrap 0x83 without any post-READY 0x83.
        val f1 = connectBootstrap()
        val delayTarget = MachineSettingChange.StandbyDelay(30, 60)
        var delayResult: OperationResult? = null
        var delayCut: CoffeeReadbackEvidence.Setting? = null
        val beforeDelay = f1.driver.submitted.size
        f1.session.writeSettingWithEvidence(delayTarget, { true }) { res, cut -> delayResult = res; delayCut = cut }
        assertEquals(beforeDelay + 1, f1.driver.submitted.size)
        assertArrayEquals(
            CoffeeCommands.setting(delayTarget).frame.toByteArray(),
            (f1.driver.submitted.last().third as GattOperation.Write).bytes,
        )
        f1.now = 102
        f1.complete()
        assertTrue(delayResult is OperationResult.Success)
        val delayProof = requireNotNull(delayCut)
        // Bootstrap frame must NEVER confirm the write receipt (latestOrdinaryCoffeeSettings is still null).
        val bootstrapSample = requireNotNull(f1.session.preheatSettingsBaseline)
        assertNull(f1.session.latestOrdinaryCoffeeSettings)
        assertNull(delayProof.evaluate(delayTarget, bootstrapSample.value, f1.session.latestCoffeeReadbackFrame, f1.cursor(), f1.now))
        // Post-write 0x83 with updated minutes=30 and unchanged temp=60 confirms application.
        f1.now = 105
        f1.receive(withXor(0x83, 0x01, 0x14, 0x3c, 0x5c, 0x14, 0x82, 30, 60, 0x00, 0x1f, 0x02))
        assertEquals(
            CoffeeReadbackEvidence.Setting.Observation.MATCH,
            delayProof.evaluate(delayTarget, f1.legacy.last() as Settings, f1.latest(), f1.cursor(), f1.now),
        )

        // 2) Initial StandbyTemperature(65, 60) also succeeds using authenticated bootstrap 0x83.
        val f2 = connectBootstrap()
        val tempTarget = MachineSettingChange.StandbyTemperature(65, 60)
        var tempResult: OperationResult? = null
        var tempCut: CoffeeReadbackEvidence.Setting? = null
        val beforeTemp = f2.driver.submitted.size
        f2.session.writeSettingWithEvidence(tempTarget, { true }) { res, cut -> tempResult = res; tempCut = cut }
        assertEquals(beforeTemp + 1, f2.driver.submitted.size)
        assertArrayEquals(
            CoffeeCommands.setting(tempTarget).frame.toByteArray(),
            (f2.driver.submitted.last().third as GattOperation.Write).bytes,
        )
        f2.now = 102
        f2.complete()
        assertTrue(tempResult is OperationResult.Success)
        val tempProof = requireNotNull(tempCut)
        assertNull(f2.session.latestOrdinaryCoffeeSettings)
        f2.now = 105
        f2.receive(withXor(0x83, 0x01, 0x14, 0x3c, 0x5c, 0x14, 0x82, 60, 65, 0x00, 0x1f, 0x02))
        assertEquals(
            CoffeeReadbackEvidence.Setting.Observation.MATCH,
            tempProof.evaluate(tempTarget, f2.legacy.last() as Settings, f2.latest(), f2.cursor(), f2.now),
        )
    }

    @Test fun standbyBootstrapBaselineRejectsChangedCompanionAndDisconnectInV2() {
        val bootstrap114 = "8301143c5c14823c3c001f027d" // standbyMinutes=60, standbyTemp=60
        val idle114 = "400007c606f04b00000000000000001f2fa9a5"
        fun withXor(vararg bytes: Int): String {
            val out = IntArray(bytes.size + 1)
            var x = 0
            for (i in bytes.indices) { out[i] = bytes[i]; x = x xor (bytes[i] and 0xFF) }
            out[bytes.size] = x
            return out.joinToString("") { "%02x".format(it and 0xFF) }
        }
        val f = Fixture(track = true)
        f.session.connect(address, CoffeeAuthentication(LocalDateTime.of(2026, 12, 23, 8, 23, 28), "123456"))
        f.complete()
        f.complete(OperationResult.Success(listOf(
            CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
            CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false))))
        f.complete()
        f.complete()
        f.receive(bootstrap114)
        f.receive(idle114)

        // Mismatched companion rejected immediately with zero GATT writes.
        val beforeMismatch = f.driver.submitted.size
        var badDelay: OperationResult? = null
        var badTemp: OperationResult? = null
        f.session.writeSettingWithEvidence(MachineSettingChange.StandbyDelay(30, 59), { true }) { r, _ -> badDelay = r }
        f.session.writeSettingWithEvidence(MachineSettingChange.StandbyTemperature(65, 30), { true }) { r, _ -> badTemp = r }
        assertTrue(badDelay is OperationResult.Failed)
        assertTrue(badTemp is OperationResult.Failed)
        assertEquals(beforeMismatch, f.driver.submitted.size)

        // Queued standby write is rejected if a post-READY 0x83 updates the companion field before dispatch.
        f.session.writeSetting(MachineSettingChange.Light(false)) {}
        val afterLight = f.driver.submitted.size
        var queuedResult: OperationResult? = null
        f.session.writeSettingWithEvidence(MachineSettingChange.StandbyDelay(30, 60), { true }) { r, _ -> queuedResult = r }
        assertNull(queuedResult)
        f.now = 101
        f.receive(withXor(0x83, 0x01, 0x14, 0x3c, 0x5c, 0x14, 0x82, 60, 61, 0x00, 0x1f, 0x02))
        f.complete()
        assertTrue(queuedResult is OperationResult.Failed)
        assertEquals(afterLight, f.driver.submitted.size)

        // Disconnect clears the baseline and rejects standby writes.
        f.session.disconnect()
        var afterDisconnect: OperationResult? = null
        f.session.writeSettingWithEvidence(MachineSettingChange.StandbyDelay(30, 61), { true }) { r, _ -> afterDisconnect = r }
        assertTrue(afterDisconnect is OperationResult.Failed)
        assertEquals(afterLight, f.driver.submitted.size)
    }
}
