package io.openhoyi.session

import io.openhoyi.protocol.*
import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

/** Synthetic transport only, not physical device validation. */
class StaleSettingsRefreshTest {
    private fun hex(s:String)=s.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
    private class Driver:GattDriver {
        val calls=mutableListOf<Triple<Long,Long,GattOperation>>()
        override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {
            calls+=Triple(generation,token,operation);return true
        }
        override fun close(generation:Long) {}
        val writes get()=calls.mapNotNull {it.third as? GattOperation.Write}
    }
    private inner class Fixture(trackV2:Boolean=false) {
        val driver=Driver();var now=0L
        val wall=LocalDateTime.of(2026,11,14,12,0)
        val session=DeviceSession(DeviceRole.COFFEE,driver,{now},wallClock={wall},trackCoffeeDelivery=trackV2)
        val settings=hex("830113FD5C007D0F350019006E")
        val results=mutableListOf<OperationResult>()
        init {connect()}
        fun connect(address:String="coffee") {
            session.connect(address,CoffeeAuthentication(wall,"123456"))
            complete();complete(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite,true,false,false,false),
                CharacteristicInfo(KnownGatt.coffeeNotify,false,false,true,false))))
            complete();complete();receive(settings);idle()
            assertEquals(DeviceState.READY,session.state)
        }
        fun complete(result:OperationResult=OperationResult.Success()) {
            val(g,t,_)=driver.calls.last();session.onComplete(g,t,result)
        }
        fun receive(bytes:ByteArray)=session.onNotification(session.generation,KnownGatt.coffeeNotify,bytes)
        fun idle(sleep:Int=0,alarms:Int=0) {
            val b=hex("400024BF2F1C770B00000000000000190321AF")
            b[8]=sleep.toByte();b[12]=(alarms shr 8).toByte();b[13]=alarms.toByte();receive(b.withCoffeeNotificationChecksum())
        }
        fun stale() {now=180_001;idle()}
        fun refresh(forceFresh:Boolean=true, guard:()->Boolean={true})=
            session.refreshStaleSettings(guard, forceFreshReadback = forceFresh){results+=it}
    }
    @Test fun v2RequiresActualPostHandoffCurrentNative83AndNeverWritesBoiler() {
        val f=Fixture(trackV2=true)
        f.stale()
        val baseline=f.driver.writes.size
        val handoff=f.now
        f.refresh(); f.complete()
        f.now+=10
        f.session.onNotification(f.session.generation,KnownGatt.coffeeNotify,f.settings,handoff-1)
        assertEquals(handoff-1,f.session.settingsObservedAtMs)
        assertTrue(f.results.isEmpty())
        f.session.onNotification(f.session.generation-1,KnownGatt.coffeeNotify,f.settings,f.now)
        assertTrue(f.results.isEmpty())
        f.receive(f.settings)
        assertTrue(f.results.single() is OperationResult.Success)
        assertEquals(f.now,f.session.settingsObservedAtMs)
        assertEquals(listOf(1),f.driver.writes.drop(baseline).map { it.bytes[0].toInt() })
        // Only a later, separately invoked command may use the new baseline.
        f.session.writeSetting(MachineSettingChange.BrewHeating(false)) {}
        assertEquals(listOf(1,0x0c),f.driver.writes.drop(baseline).map { it.bytes[0].toInt() })
    }
    @Test fun v2ForcedReadDoesNotReuseNativeCacheWhenApplicationInvalidatesItsSnapshot() {
        val f=Fixture(trackV2=true)
        val baseline=f.driver.writes.size
        f.session.refreshStaleSettings({true},forceFreshReadback=true) {f.results+=it}
        assertEquals(listOf(1),f.driver.writes.drop(baseline).map {it.bytes[0].toInt()})
        f.complete();assertTrue(f.results.isEmpty())
        f.now+=1;f.receive(f.settings)
        assertTrue(f.results.single() is OperationResult.Success)
    }
    @Test fun v2ValidEarlyNative83AloneWaitsForAttCompletion() {
        val f=Fixture(trackV2=true)
        f.stale()
        val baseline=f.driver.writes.size
        f.refresh()
        f.now+=1; f.receive(f.settings)
        assertTrue(f.session.staleSettingsRefreshBusy)
        assertTrue(f.results.isEmpty())
        f.complete()
        assertTrue(f.results.single() is OperationResult.Success)
        assertEquals(listOf(1),f.driver.writes.drop(baseline).map { it.bytes[0].toInt() })
    }
    @Test fun v2AckAloneExpiresAndDoesNotReplayAnyControlOrSync() {
        val f=Fixture(trackV2=true)
        f.stale()
        val baseline=f.driver.writes.size
        f.refresh(); f.complete()
        f.now+=5000
        f.session.tick(); f.idle(); f.receive(f.settings)
        assertTrue(f.results.single() is OperationResult.Failed)
        assertEquals(listOf(1),f.driver.writes.drop(baseline).map { it.bytes[0].toInt() })
    }
    @Test fun explicitStartTakesOverOnlyAfterTheClockWriteCompletes() {
        val f = Fixture(trackV2 = true)
        f.receive(hex("830113F95C007D0F350019006A")) // Café mode, no studio temperature interlock.
        f.stale()
        val parameters = StartParameters(true,true,3,7,92,136,false,0,20,35,18,0,150,5,400,130,0)
        assertNotNull(f.session.captureStartContext(parameters))
        val before = f.driver.writes.size
        f.refresh()
        var result: OperationResult? = null
        f.session.startExtraction(parameters) { result = it }
        assertTrue(result is OperationResult.Failed)
        assertEquals(listOf(1), f.driver.writes.drop(before).map { it.bytes.first().toInt() })

        f.complete()
        assertTrue(f.session.staleSettingsRefreshBusy)
        result = null
        f.session.startExtraction(parameters) { result = it }
        assertEquals(listOf(1, 2), f.driver.writes.drop(before).map { it.bytes.first().toInt() })
        assertFalse(f.session.staleSettingsRefreshBusy)
        assertTrue(f.results.single() is OperationResult.Cancelled)
        f.complete()
        assertTrue(result is OperationResult.Success)
    }

    @Test fun expiringTheObserverCannotReleaseAnOutstandingSettingsWrite() {
        val f = Fixture(trackV2 = true)
        f.stale()
        f.refresh()
        f.now += 3_100
        f.session.tick()
        f.idle()
        assertFalse(f.session.staleSettingsRefreshBusy)
        assertFalse(f.session.yieldSettingsReadbackForStart())
        f.complete()
        assertTrue(f.session.yieldSettingsReadbackForStart())
    }

    @Test fun v2ExplicitReadAgainAfterAckOnlyTimeoutIsNotABoilerToggle() {
        val f=Fixture(trackV2=true)
        f.stale()
        val baseline=f.driver.writes.size
        f.refresh();f.complete()
        f.now+=5000;f.session.tick();f.idle()
        assertTrue(f.results.single() is OperationResult.Failed)
        assertEquals(DeviceState.READY,f.session.state)
        f.now+=1000;f.idle();f.now+=1000;f.idle()
        f.refresh();f.complete()
        assertEquals(1,f.results.size)
        f.now+=1;f.receive(f.settings)
        assertTrue(f.results.last() is OperationResult.Success)
        assertEquals(listOf(1,1),f.driver.writes.drop(baseline).map {it.bytes[0].toInt()})
    }
    @Test fun v2ReconnectAfterAcknowledgedSyncCannotCarryOldSettingsIntoNewOwner() {
        val f=Fixture(trackV2=true)
        f.stale()
        val baseline=f.driver.writes.size
        f.refresh(); f.complete()
        assertTrue(f.results.isEmpty())
        val previous=f.session.generation
        f.session.connect("replacement",CoffeeAuthentication(f.wall,"123456"))
        f.complete(); f.complete(OperationResult.Success(listOf(
            CharacteristicInfo(KnownGatt.coffeeWrite,true,false,false,false),
            CharacteristicInfo(KnownGatt.coffeeNotify,false,false,true,false))))
        f.complete(); f.complete()
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.now+=1
        f.session.onNotification(previous,KnownGatt.coffeeNotify,f.settings,f.now)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertNull(f.session.settingsObservedAtMs)
        assertTrue(f.results.single() !is OperationResult.Success)
        f.receive(f.settings); f.idle()
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(f.now,f.session.settingsObservedAtMs)
        assertEquals(1,f.results.size)
        assertEquals(listOf(1,1),f.driver.writes.drop(baseline).map { it.bytes[0].toInt() })
    }
    @Test fun freshDoesNotWriteAndForcedRefreshUsesOneAuthenticationOnly() {
        val f=Fixture();val before=f.driver.writes.size
        f.refresh(forceFresh = false);assertEquals(before,f.driver.writes.size);assertTrue(f.results.single() is OperationResult.Success)
        f.results.clear();f.stale();f.refresh(forceFresh = false)
        assertEquals(before,f.driver.writes.size);assertTrue(f.results.single() is OperationResult.Success)
        f.results.clear();f.refresh(forceFresh = true)
        assertTrue(f.session.staleSettingsRefreshBusy)
        assertArrayEquals(CoffeeCommands.authenticate(f.wall,"123456").frame.toByteArray(),f.driver.writes.last().bytes)
        f.complete();assertTrue(f.results.isEmpty());f.receive(f.settings)
        assertTrue(f.results.single() is OperationResult.Success);assertFalse(f.session.staleSettingsRefreshBusy)
        f.session.tick();assertEquals(before+1,f.driver.writes.size)
    }
    @Test fun explicitBaselineProofRequiresPostDispatchFrameEvenWithFreshCache() {
        val f = Fixture()
        val before = f.driver.writes.size
        f.session.refreshStaleSettings({ true }, forceFreshReadback = true) { f.results += it }
        assertEquals(before + 1, f.driver.writes.size)
        assertArrayEquals(CoffeeCommands.authenticate(f.wall, "123456").frame.toByteArray(), f.driver.writes.last().bytes)
        f.complete()
        assertTrue(f.results.isEmpty())
        f.receive(f.settings)
        assertTrue(f.results.single() is OperationResult.Success)
        assertEquals(before + 1, f.driver.writes.size)
    }
    @Test fun earlyNotificationWaitsForGattAndLateCallbacksCannotCompleteTwice() {
        val f=Fixture();f.stale();f.refresh();f.receive(f.settings)
        assertTrue(f.results.isEmpty());f.complete();f.complete();f.receive(f.settings);f.session.tick()
        assertEquals(1,f.results.size);assertTrue(f.results.single() is OperationResult.Success)
    }
    @Test fun singleFlightAndExpiredReadbackAreBounded() {
        val f=Fixture();f.stale();f.refresh();val before=f.driver.writes.size
        f.refresh();assertEquals(before,f.driver.writes.size);assertTrue(f.results.single() is OperationResult.Failed)
        f.results.clear();f.complete();f.now+=5000;f.idle();f.receive(f.settings);f.session.tick()
        assertEquals(1,f.results.size);assertTrue(f.results.single() is OperationResult.Failed)
        assertFalse(f.session.staleSettingsRefreshBusy)
    }
    @Test fun unsafeStatesAndCallerProtectionNeverDispatch() {
        for(kind in 0..3) {
            val f=Fixture();f.stale();val before=f.driver.writes.size
            when(kind) {0->f.idle(sleep=1);1->f.idle(alarms=1);2->f.now+=1501}
            f.refresh {kind!=3}
            assertTrue("case $kind",f.results.single() is OperationResult.Failed)
            assertEquals(before,f.driver.writes.size)
        }
        val advisory=Fixture();advisory.stale();advisory.idle(alarms=0x4000);advisory.refresh()
        assertTrue(advisory.session.staleSettingsRefreshBusy)
    }
    @Test fun changingGuardOrSleepInvalidatesRatherThanReplaying() {
        for(sleep in listOf(false,true)) {
            val f=Fixture();f.stale();var permitted=true;f.refresh {permitted};f.complete()
            if(sleep)f.idle(sleep=1) else {permitted=false;f.session.tick()}
            f.receive(f.settings);f.complete();assertEquals(1,f.results.size)
            assertTrue(f.results.single() is OperationResult.Failed)
        }
    }
    @Test fun connectionReplacementSettlesOldRequestOnce() {
        val f=Fixture();f.stale();f.refresh();val old=f.driver.calls.last()
        f.connect("replacement");f.session.onComplete(old.first,old.second,OperationResult.Success());f.receive(f.settings)
        assertEquals(1,f.results.size);assertTrue(f.results.single() is OperationResult.Failed)
        assertFalse(f.session.staleSettingsRefreshBusy)
    }
    @Test fun normalControlsCannotInterleaveWithFreshEarlyResponse() {
        val f=Fixture();f.stale();f.refresh();f.receive(f.settings)
        var blocked:OperationResult?=null
        f.session.writeSetting(MachineSettingChange.BrewHeating(false)){blocked=it}
        assertTrue(blocked is OperationResult.Failed)
        f.complete();assertTrue(f.results.single() is OperationResult.Success)
    }
    @Test fun extractionCancelsOutstandingRefreshAndPreventsNewOne() {
        val f=Fixture();f.stale();f.refresh();f.complete()
        f.receive(ByteArray(13).also {it[0]=0x80.toByte()})
        assertTrue(f.results.single() is OperationResult.Failed)
        val count=f.driver.writes.size;f.results.clear();f.refresh()
        assertTrue(f.results.single() is OperationResult.Failed);assertEquals(count,f.driver.writes.size)
    }
    @Test fun transportFailureNeverAcceptsEarlierSettingsAsSuccess() {
        val f=Fixture();f.stale();f.refresh();f.receive(f.settings)
        f.complete(OperationResult.Failed("rejected"));f.receive(f.settings);f.session.tick()
        assertEquals(1,f.results.size);assertTrue(f.results.single() is OperationResult.Failed)
    }
}
