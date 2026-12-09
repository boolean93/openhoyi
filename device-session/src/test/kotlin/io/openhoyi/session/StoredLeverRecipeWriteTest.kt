package io.openhoyi.session

import io.openhoyi.protocol.*
import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

/** Synthetic transport evidence only; no firmware persistence or real readback is implied. */
class StoredLeverRecipeWriteTest {
    private fun bytes(value:String)=value.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
    private val recipe=StartParameters(false,false,2,7,92,70,false,0,30,90,0,0,150,0,400,0,0)
    private class Driver:GattDriver {
        val calls=mutableListOf<Triple<Long,Long,GattOperation>>()
        override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {
            calls+=Triple(generation,token,operation);return true
        }
        override fun close(generation:Long) {}
        val recipeWrites get()=calls.mapNotNull {it.third as? GattOperation.Write}
            .filter {it.bytes.firstOrNull()?.toInt()==8}
    }
    private inner class Fixture(firmware:Int=0x13,trackV2:Boolean=false) {
        val driver=Driver();var now=0L
        val session=DeviceSession(DeviceRole.COFFEE,driver,{now},trackCoffeeDelivery=trackV2)
        init { connect(firmware) }
        fun connect(firmware:Int=0x13,address:String="coffee") {
            session.connect(address,CoffeeAuthentication(LocalDateTime.of(2026,11,12,10,0),"123456"))
            complete()
            complete(OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite,true,false,false,false),
                CharacteristicInfo(KnownGatt.coffeeNotify,false,false,true,false))))
            complete();complete()
            val settings=bytes("830113FD5C007D0F350019006E")
            settings[2]=firmware.toByte();settings[settings.lastIndex]=settings.dropLast(1).fold(0){a,b->a xor (b.toInt() and 255)}.toByte()
            receive(settings);idle()
            assertEquals(if(firmware in 0x13..0x16) DeviceState.READY else DeviceState.UNSUPPORTED,session.state)
        }
        fun complete(result:OperationResult=OperationResult.Success()) {
            val (g,t,_)=driver.calls.last();session.onComplete(g,t,result)
        }
        fun receive(frame:ByteArray)=session.onNotification(session.generation,KnownGatt.coffeeNotify,frame)
        fun settingsFrame(firmware:Int=0x13,flags:Int=0xFD):ByteArray {
            val frame=bytes("830113FD5C007D0F350019006E")
            frame[2]=firmware.toByte();frame[3]=flags.toByte()
            frame[frame.lastIndex]=frame.dropLast(1).fold(0){a,b->a xor (b.toInt() and 255)}.toByte()
            return frame
        }
        fun idle(alarm:Boolean=false) {
            val frame=bytes("400024BF2F1C770B00000000000000190321AF")
            if(alarm)frame[13]=0x01
            receive(frame)
        }
        fun extractionFrame() {
            receive(bytes("800809000c6201d9223a0e405c"))
        }
        val syncWrites get()=driver.calls.mapNotNull {it.third as? GattOperation.Write}
            .filter {it.bytes.firstOrNull()?.toInt()==1}
        fun write(guard:()->Boolean={true},done:(OperationResult)->Unit)=session.writeStoredLeverRecipe(recipe,guard,done)
    }
    @Test fun supportedFirmwareAcceptsUnselectedCustomRecipeAndSuccessOnlyReportsTransport() {
        for(firmware in listOf(0x13,0x14,0x15,0x16)) {
            val f=Fixture(firmware);var result:OperationResult?=null
            f.write {result=it}
            assertEquals(1,f.driver.recipeWrites.size)
            assertArrayEquals(CoffeeCommands.storedLeverRecipe(recipe).frame.toByteArray(),f.driver.recipeWrites.single().bytes)
            assertNull(result)
            f.complete();assertTrue(result is OperationResult.Success)
            f.now=10000;f.session.tick()
            assertEquals(1,f.driver.recipeWrites.size) // no readback refresh or resend
        }
    }
    @Test fun unsupportedFirmwareStaleAndBlockingAlarmNeverWrite() {
        var result:OperationResult?=null
        for(firmware in listOf(0x12,0x17)) {
            val unsupported=Fixture(firmware)
            unsupported.write {result=it};assertTrue(result is OperationResult.Failed);assertTrue(unsupported.driver.recipeWrites.isEmpty())
        }
        val stale=Fixture();stale.now=10000;stale.write {result=it};assertTrue(result is OperationResult.Failed)
        assertTrue(stale.driver.recipeWrites.isEmpty())
        val alarm=Fixture();alarm.idle(true);alarm.write {result=it};assertTrue(result is OperationResult.Failed)
        assertTrue(alarm.driver.recipeWrites.isEmpty())
    }
    @Test fun deniedPermissionAndConnectionChangeAtDispatchCannotWrite() {
        val f=Fixture();var result:OperationResult?=null
        f.write({false}) {result=it};assertTrue(result is OperationResult.Failed);assertTrue(f.driver.recipeWrites.isEmpty())
        val replaced=Fixture()
        replaced.write({replaced.session.disconnect();true}) {result=it}
        assertTrue(replaced.driver.recipeWrites.isEmpty())
        assertTrue(result is OperationResult.Unknown || result is OperationResult.Failed)
    }
    @Test fun inFlightWriteBlocksOtherControlsAndOtherQueueWorkBlocksRecipe() {
        val f=Fixture();var first:OperationResult?=null;var other:OperationResult?=null
        f.write {first=it}
        f.write {other=it};assertTrue(other is OperationResult.Failed)
        f.session.writeSetting(MachineSettingChange.Light(true)) {other=it};assertTrue(other is OperationResult.Failed)
        f.session.setBrewWait(92,{true}) {other=it};assertTrue(other is OperationResult.Failed)
        assertEquals(1,f.driver.recipeWrites.size);f.complete();assertTrue(first is OperationResult.Success)
        f.session.writeSetting(MachineSettingChange.Light(true)) {}
        f.write {other=it};assertTrue(other is OperationResult.Failed);assertEquals(1,f.driver.recipeWrites.size)
    }
    @Test fun timeoutDisconnectAndFailedGattNeverBecomeConfirmedOrAutoRetry() {
        for(kind in 0..2) {
            val f=Fixture();var result:OperationResult?=null
            f.write {result=it}
            when(kind) {
                0 -> {f.now=5000;f.session.tick()}
                1 -> f.session.disconnect()
                else -> f.complete(OperationResult.Failed("GATT status 133"))
            }
            assertTrue(result is OperationResult.Unknown)
            assertEquals(1,f.driver.recipeWrites.size)
            f.connect();assertEquals(1,f.driver.recipeWrites.size)
        }
    }
    @Test fun dispatchInvalidatesSettingsAndOnlySuccessArmsDelayedConfirmedSettingsSync() {
        val f=Fixture();var writeResult:OperationResult?=null;var refreshResult:OperationResult?=null;var hook=false
        assertNotNull(f.session.settingsObservedAtMs)
        f.session.writeStoredLeverRecipe(recipe,{true},{
            hook=true;assertNull(f.session.settingsObservedAtMs)
            assertTrue(f.driver.recipeWrites.isEmpty())
        }) {writeResult=it}
        assertTrue(hook);assertNull(f.session.settingsObservedAtMs)
        f.complete();assertTrue(writeResult is OperationResult.Success)
        val before=f.driver.calls.size
        f.session.refreshStoredRecipeSettings({true}) {refreshResult=it}
        // Delayed +350ms so STM32 finishes 0x08 EEPROM write before receiving 0x01.
        assertEquals(before,f.driver.calls.size)
        assertNull(refreshResult)
        assertFalse(f.session.canRefreshStaleSettings)
        f.now=349;f.session.tick()
        assertEquals(before,f.driver.calls.size)
        var secondRefresh:OperationResult?=null
        f.session.refreshStoredRecipeSettings({true}) {secondRefresh=it}
        assertTrue(secondRefresh is OperationResult.Failed)

        f.now=350;f.session.tick()
        assertEquals(before+1,f.driver.calls.size)
        assertEquals(1,f.driver.recipeWrites.size)
        assertNull(f.session.settingsObservedAtMs) // a successful write is not a 0x83
        f.complete()
        assertNull(refreshResult) // ATT write ACK alone does not confirm 0x83 arrival
        assertNull(f.session.settingsObservedAtMs)

        f.now=385;f.receive(f.settingsFrame())
        assertEquals(385L,f.session.settingsObservedAtMs)
        assertTrue(refreshResult is OperationResult.Success)
        assertTrue(f.session.canRefreshStaleSettings)

        // Advancing past retry and deadline windows sends no extra 0x01 or 0x08.
        f.now=2000;f.idle();f.session.tick()
        f.now=7000;f.idle();f.session.tick()
        assertEquals(before+1,f.driver.calls.size)
        assertEquals(1,f.driver.recipeWrites.size)
    }

    @Test fun droppedFirstSyncRetriesOnceAndRecoversSettingsWithoutReplayingRecipe() {
        val f=Fixture(firmware=0x16);var refreshResult:OperationResult?=null
        val syncsBefore=f.syncWrites.size
        f.write {};f.complete()
        f.session.refreshStoredRecipeSettings({true}) {refreshResult=it}

        // Attempt 1 at +350ms: ATT ACKed, machine drops 0x01 (no 0x83).
        f.now=350;f.session.tick()
        assertEquals(syncsBefore+1,f.syncWrites.size)
        f.complete()
        assertNull(refreshResult);assertNull(f.session.settingsObservedAtMs)

        // Keep idle fresh; no retry before +1850ms.
        f.now=1000;f.idle();f.session.tick()
        f.now=1849;f.session.tick()
        assertEquals(syncsBefore+1,f.syncWrites.size)

        // Bounded attempt 2 at +1850ms succeeds when 0x83 0x01 arrives.
        f.now=1850;f.session.tick()
        assertEquals(syncsBefore+2,f.syncWrites.size)
        assertEquals(1,f.driver.recipeWrites.size)
        f.complete()
        assertNull(refreshResult)
        f.now=1880;f.receive(f.settingsFrame(firmware=0x16,flags=0x38))
        assertTrue(refreshResult is OperationResult.Success)
        assertEquals(1880L,f.session.settingsObservedAtMs)
        assertEquals(1,f.driver.recipeWrites.size)

        // No further writes after recovery.
        f.now=7000;f.idle();f.session.tick()
        assertEquals(syncsBefore+2,f.syncWrites.size)
    }

    @Test fun droppedBothSyncsExpiresAsUnknownAndReleasesStaleSettingsRefresh() {
        val f=Fixture(firmware=0x16);var refreshResult:OperationResult?=null
        val syncsBefore=f.syncWrites.size
        f.write {};f.complete()
        f.session.refreshStoredRecipeSettings({true}) {refreshResult=it}

        f.now=350;f.session.tick();f.complete()
        f.now=1500;f.idle()
        f.now=1850;f.session.tick();f.complete()
        assertEquals(syncsBefore+2,f.syncWrites.size)
        assertNull(refreshResult)

        // No third automatic attempt; expires as Unknown at 6000ms.
        f.now=3000;f.idle();f.session.tick()
        f.now=4500;f.idle();f.session.tick()
        assertEquals(syncsBefore+2,f.syncWrites.size)
        assertNull(refreshResult)

        f.now=6000;f.idle();f.session.tick()
        assertTrue(refreshResult is OperationResult.Unknown)
        assertNull(f.session.settingsObservedAtMs)
        assertEquals(syncsBefore+2,f.syncWrites.size)
        assertEquals(1,f.driver.recipeWrites.size)

        // Explicit fallback refresh (e.g. tapping Dock/Start) is now unblocked and recovers settings.
        assertTrue(f.session.canRefreshStaleSettings)
        var fallbackResult:OperationResult?=null
        f.session.refreshStaleSettings({true}) {fallbackResult=it}
        assertEquals(syncsBefore+3,f.syncWrites.size)
        f.complete()
        f.now=6030;f.receive(f.settingsFrame(firmware=0x16,flags=0x38))
        assertTrue(fallbackResult is OperationResult.Success)
        assertEquals(6030L,f.session.settingsObservedAtMs)
    }

    @Test fun storedRecipeRefreshHandlesEarly83Unsolicited83CancelDisconnectTransportErrorAndV2Ordering() {
        // (a) Early 0x83 arriving before ATT completion waits for ATT completion then finishes Success.
        val early=Fixture();var earlyResult:OperationResult?=null
        early.write {};early.complete()
        early.session.refreshStoredRecipeSettings({true}) {earlyResult=it}
        early.now=350;early.session.tick()
        early.now=360;early.receive(early.settingsFrame())
        assertNull(earlyResult)
        early.complete()
        assertTrue(earlyResult is OperationResult.Success)

        // (b) Unsolicited 0x83 arriving during the +350ms delay completes Success with 0 sync writes.
        val unsolicited=Fixture();var unsolicitedResult:OperationResult?=null
        val beforeUnsolicited=unsolicited.syncWrites.size
        unsolicited.write {};unsolicited.complete()
        unsolicited.session.refreshStoredRecipeSettings({true}) {unsolicitedResult=it}
        unsolicited.now=100;unsolicited.receive(unsolicited.settingsFrame())
        assertTrue(unsolicitedResult is OperationResult.Success)
        assertEquals(beforeUnsolicited,unsolicited.syncWrites.size)

        // (c) Host guard turning false before +350ms cancels without sending 0x01.
        val guarded=Fixture();var allow=true;var guardResult:OperationResult?=null
        val beforeGuard=guarded.syncWrites.size
        guarded.write {};guarded.complete()
        guarded.session.refreshStoredRecipeSettings({allow}) {guardResult=it}
        allow=false;guarded.now=350;guarded.session.tick()
        assertTrue(guardResult is OperationResult.Failed)
        assertEquals(beforeGuard,guarded.syncWrites.size)

        // (d) Extraction telemetry cancels pending refresh without sending 0x01.
        val extracting=Fixture();var extractResult:OperationResult?=null
        val beforeExtract=extracting.syncWrites.size
        extracting.write {};extracting.complete()
        extracting.session.refreshStoredRecipeSettings({true}) {extractResult=it}
        extracting.now=200;extracting.extractionFrame()
        assertTrue(extractResult is OperationResult.Failed)
        extracting.now=400;extracting.session.tick()
        assertEquals(beforeExtract,extracting.syncWrites.size)

        // (e) Disconnect settles pending refresh cleanly and does not leak to next connection.
        val disc=Fixture();var discResult:OperationResult?=null
        disc.write {};disc.complete()
        disc.session.refreshStoredRecipeSettings({true}) {discResult=it}
        disc.session.disconnect()
        assertTrue(discResult is OperationResult.Failed)

        // (f) Transport failure on attempt 1 finishes Failed immediately without retrying and frees stale refresh.
        val failedTx=Fixture();var txResult:OperationResult?=null
        val beforeTx=failedTx.syncWrites.size
        failedTx.write {};failedTx.complete()
        failedTx.session.refreshStoredRecipeSettings({true}) {txResult=it}
        failedTx.now=350;failedTx.session.tick()
        failedTx.complete(OperationResult.Failed("GATT error"))
        assertTrue(txResult is OperationResult.Failed)
        assertTrue(failedTx.session.canRefreshStaleSettings)
        failedTx.now=2000;failedTx.idle();failedTx.session.tick()
        assertEquals(beforeTx+1,failedTx.syncWrites.size)

        // (g) V2 delivery mode requires post-handoff 0x83 notification (receivedAtMs > handoffAt),
        //     and a pre-handoff 0x83 must NOT falsely complete or block Attempt 2 at +1850ms.
        val v2=Fixture(firmware=0x16,trackV2=true);var v2Result:OperationResult?=null
        val v2SyncsBefore=v2.syncWrites.size
        v2.write {};v2.complete()
        v2.session.refreshStoredRecipeSettings({true}) {v2Result=it}
        v2.now=350;v2.session.tick();v2.complete()
        assertEquals(v2SyncsBefore+1,v2.syncWrites.size)
        v2.session.onNotification(v2.session.generation,KnownGatt.coffeeNotify,v2.settingsFrame(0x16,0x38),349)
        assertNull(v2Result)
        v2.now=1000;v2.idle();v2.session.tick()
        v2.now=1850;v2.session.tick()
        assertEquals(v2SyncsBefore+2,v2.syncWrites.size)
        assertNull(v2Result)
        v2.complete()
        v2.now=1880;v2.receive(v2.settingsFrame(0x16,0x38))
        assertTrue(v2Result is OperationResult.Success)
        assertEquals(1880L,v2.session.settingsObservedAtMs)

        // (h) Stale idle at the moment 0x08 completes still arms the refresh and waits for fresh idle.
        val staleIdle=Fixture(firmware=0x16);var staleIdleResult:OperationResult?=null
        val staleSyncsBefore=staleIdle.syncWrites.size
        staleIdle.write {}
        staleIdle.now=1600 // > 1500ms since last 0x40 idle when ATT completion arrives
        staleIdle.complete()
        staleIdle.session.refreshStoredRecipeSettings({true}) {staleIdleResult=it}
        assertNull(staleIdleResult)
        staleIdle.now=1950;staleIdle.session.tick() // +350ms, still stale idle -> deferred
        assertEquals(staleSyncsBefore,staleIdle.syncWrites.size)
        staleIdle.now=2000;staleIdle.idle();staleIdle.session.tick() // fresh idle arrives -> dispatches
        assertEquals(staleSyncsBefore+1,staleIdle.syncWrites.size)
        staleIdle.complete()
        staleIdle.now=2030;staleIdle.receive(staleIdle.settingsFrame(0x16,0x38))
        assertTrue(staleIdleResult is OperationResult.Success)
        assertEquals(2030L,staleIdle.session.settingsObservedAtMs)
    }
    @Test fun unknownOrChangedConnectionCannotRefreshAndDeniedDispatchKeepsSettings() {
        val denied=Fixture();denied.write({false}) {}
        assertNotNull(denied.session.settingsObservedAtMs)
        for(kind in 0..3) {
            val f=Fixture();var result:OperationResult?=null
            f.write {}
            if(kind==0) f.complete(OperationResult.Failed("GATT error")) else f.complete()
            assertNull(f.session.settingsObservedAtMs)
            if(kind==1) f.connect(address="other")
            if(kind==2) {f.now=7000;f.idle()}
            val before=f.driver.calls.size
            f.session.refreshStoredRecipeSettings({kind!=3}) {result=it}
            assertTrue(result is OperationResult.Failed)
            assertEquals(before,f.driver.calls.size)
            f.session.refreshStoredRecipeSettings({true}) {result=it}
            assertTrue(result is OperationResult.Failed)
        }
    }
    @Test fun unknownParametersCannotBypassKnownRecipeSubset() {
        val f=Fixture();var result:OperationResult?=null
        f.session.writeStoredLeverRecipe(recipe.copy(target1=255),{true}) {result=it}
        assertTrue(result is OperationResult.Failed);assertTrue(f.driver.recipeWrites.isEmpty())
    }
    @Test fun persistentFollowRejectsInvalidShapeAndUnknownVersionWithoutTransport() {
        val follow=recipe.copy(pressureLogic=true)
        for (firmware in listOf(null,CoffeeFirmware(1,1,2),CoffeeFirmware(1,1,7)))
            assertFalse(CustomCurveFirmwarePolicy.permitsStoredRecipe(follow,firmware))
        for (bad in listOf(follow.copy(firstSegmentFlowMode=true),follow.copy(firstDurationSeconds=255),
            follow.copy(target1=255),follow.copy(firstFlowTenths=0))) {
            val f=Fixture();var result:OperationResult?=null
            f.session.writeStoredLeverRecipe(bad,{true}){result=it}
            assertTrue(result is OperationResult.Failed);assertTrue(f.driver.recipeWrites.isEmpty())
        }
    }

    @Test fun storedModesMatchOfficial126CopyEncoderOracle() {
        val bloom=StartParameters(true,true,3,7,92,70,false,4,20,40,22,0,200,6,400,100,0)
        val cases=listOf(
            recipe.copy(pressureLogic=true) to "08825c0046001e5a0000009600019000000000d3",
            bloom.copy(pressureLogic=false) to "08435c0046041428160000c80601900064000044",
            bloom.copy(firstSegmentFlowMode=true) to "08c35c0046841428160000c80601900064000044")
        for ((parameters,expected) in cases) {
            val f=Fixture();f.session.writeStoredLeverRecipe(parameters,{true}){}
            assertArrayEquals(bytes(expected),f.driver.recipeWrites.single().bytes)
        }
    }

    @Test fun allSupportedFirmwareStoresOfficialModesWithExactBytesAndNoReplay() {
        val bloom=StartParameters(true,true,3,7,92,70,false,4,20,40,22,0,200,6,400,100,0)
        val follow=recipe.copy(pressureLogic=true)
        val variants=listOf(bloom,bloom.copy(pressureLogic=false),bloom.copy(firstSegmentFlowMode=true),
            bloom.copy(pressureLogic=false,firstSegmentFlowMode=true),follow)
        for (firmware in listOf(0x13,0x14,0x15,0x16)) for (parameters in variants) {
            val f=Fixture(firmware);var result:OperationResult?=null
            f.session.writeStoredLeverRecipe(parameters,{true}){result=it}
            assertArrayEquals(CoffeeCommands.storedLeverRecipe(parameters).frame.toByteArray(),f.driver.recipeWrites.single().bytes)
            f.complete();assertTrue(result is OperationResult.Success)
            f.now=10000;f.session.tick();assertEquals(1,f.driver.recipeWrites.size)
        }
        for (parameters in variants) for (fault in listOf("stale","alarm","unsupported")) {
            val f=Fixture(if(fault=="unsupported")0x17 else 0x13)
            if(fault=="stale")f.now=1501
            if(fault=="alarm")f.idle(true)
            var result:OperationResult?=null
            f.session.writeStoredLeverRecipe(parameters,{true}){result=it}
            assertTrue(result is OperationResult.Failed);assertTrue(f.driver.recipeWrites.isEmpty())
        }
    }
}
