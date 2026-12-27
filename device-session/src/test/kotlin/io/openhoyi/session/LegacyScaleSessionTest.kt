package io.openhoyi.session

import io.openhoyi.protocol.*
import org.junit.Assert.*
import org.junit.Test

class LegacyScaleSessionTest {
    private fun hex(s:String)=s.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
    private val unit=hex("EFDD08035A02055A")
    private val weight=hex("EFDD0C08053930000002004335")
    private fun felicita(unit:String=" g")=byteArrayOf(1,2,43)+"001800".toByteArray()+unit.toByteArray()+byteArrayOf(83,79,48,34,137.toByte(),13,10)
    private class Driver:GattDriver {
        val operations=mutableListOf<Triple<Long,Long,GattOperation>>()
        val rejectedWrites=mutableListOf<GattOperation.Write>()
        val closed=mutableListOf<Long>()
        var negotiatedMtu=23
        override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {
            if(operation is GattOperation.Connect) negotiatedMtu=23
            if(operation is GattOperation.Write) {
                val maxPayload=(negotiatedMtu-3).coerceAtLeast(20)
                if(operation.bytes.size>maxPayload) {
                    rejectedWrites+=operation
                    return false
                }
            }
            operations+=Triple(generation,token,operation);return true
        }
        override fun close(generation:Long) {negotiatedMtu=23;closed+=generation}
    }
    private class Fixture(val adapter:ScaleProtocolAdapter,onState:(DeviceState)->Unit={}) {
        var now=100L
        val driver=Driver()
        val seen=mutableListOf<ScaleObservation>()
        val diagnostics=mutableListOf<String>()
        val session=DeviceSession(DeviceRole.BOOKOO,driver,{now},stateChanged=onState,
            diagnostic={diagnostics+=it},scaleAdapter=adapter,scaleObservation={seen+=it})
        fun complete(result:OperationResult=OperationResult.Success()) {
            val(g,t,op)=driver.operations.last()
            if(op is GattOperation.RequestMtu && result is OperationResult.Success && op.mtu>=23) {
                driver.negotiatedMtu=op.mtu
            }
            session.onComplete(g,t,result)
        }
        fun characteristics():List<CharacteristicInfo> {
            val notify=requireNotNull(adapter.notifyEndpoint)
            val write=adapter.writeEndpoint
            return if(write==notify)listOf(CharacteristicInfo(notify,true,false,true,false))
                else listOfNotNull(write?.let {CharacteristicInfo(it,true,false,false,false)},
                    CharacteristicInfo(notify,false,false,true,false))
        }
        fun subscribe() {
            session.connect("AA:BB:CC:DD:EE:FF");complete()
            complete(OperationResult.Success(characteristics()))
            if(driver.operations.last().third is GattOperation.RequestMtu) complete()
            complete()
        }
        fun boot() {
            subscribe();val start=now
            for(command in adapter.initializationCommands) {now=start+command.delayMs;session.tick();complete()}
            assertEquals(DeviceState.SYNCHRONIZING,session.state)
        }
        fun notify(bytes:ByteArray, capturedAt:Long=now) {session.onNotification(session.generation,requireNotNull(adapter.notifyEndpoint),bytes,capturedAt)}
        fun writes()=driver.operations.mapNotNull {it.third as? GattOperation.Write}
    }
    @Test fun queuedWeightRetainsOriginalTimestampAndExpiredWeightCannotBecomeReady() {
        val f=Fixture(FelicitaScaleProtocolAdapter);f.boot()
        val captured=f.now
        f.now+=2_900
        f.notify(felicita(),captured)
        assertTrue(f.seen.isEmpty())
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.notify(felicita(),f.now-100)
        assertEquals(1800,f.seen.single().hundredthsGram)
        assertEquals(f.now-100,f.seen.single().receivedAtMs)
        assertEquals(DeviceState.READY,f.session.state)
    }
    private fun eventRecords(vararg records: ByteArray): ByteArray {
        val chain=records.fold(byteArrayOf()) { a,b->a+b }
        val payload=byteArrayOf((chain.size+1).toByte())+chain
        val sum=IntArray(2)
        payload.forEachIndexed { i,b->sum[i%2]=(sum[i%2]+(b.toInt() and 255)) and 255 }
        return hex("efdd0c")+payload+byteArrayOf(sum[0].toByte(),sum[1].toByte())
    }
    @Test fun acaiaRestartKeepsUnitsButRealCorruptionRevokesThem() {
        val f=Fixture(AcaiaLegacyScaleProtocolAdapter);f.boot();f.notify(unit+weight)
        val zero=hex("EFDD0C08050000000002000A05")
        f.notify(zero.copyOf(6));f.notify(zero)
        assertEquals(2,f.seen.size)
        assertEquals(0,f.seen.last().hundredthsGram)
        assertEquals(DeviceState.READY,f.session.state)
        f.notify(zero.copyOf().apply {this[lastIndex]=0})
        f.notify(zero)
        assertEquals(2,f.seen.size)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.notify(unit+zero);assertEquals(3,f.seen.size)
    }
    @Test fun acaiaRecordChainsPreserveUnitFreshnessAndControlBoundaries() {
        val f=Fixture(AcaiaPearlScaleProtocolAdapter);f.boot()
        val record=hex("05393000000200")
        val chain=eventRecords(hex("0b0000"),hex("07000503"),record,hex("065a"))
        f.notify(chain);assertTrue(f.seen.isEmpty()) // Weight never implies grams.
        f.notify(unit);f.notify(chain)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(12345,f.seen.last().hundredthsGram)
        assertFalse(f.seen.last().eligibleForControl)
        assertTrue(f.seen.last().eligibleForTargetWeight)
        assertTrue(f.seen.last().capabilities.tare)
        assertTrue(f.seen.last().capabilities.automaticTare)
        val count=f.seen.size;val at=f.seen.last().receivedAtMs
        f.now+=100;f.notify(eventRecords(hex("07000503"),hex("065a")))
        f.notify(eventRecords(record,hex("63"),record))
        assertEquals(count,f.seen.size);assertEquals(at,f.seen.last().receivedAtMs)
        f.notify(chain);assertEquals(count+1,f.seen.size) // Unknown event did not revoke gram trust.
        f.notify(eventRecords(record,hex("0700"))) // Truncated known record invalidates entire frame.
        f.notify(chain);assertEquals(count+1,f.seen.size)
        f.notify(unit+chain);assertEquals(count+2,f.seen.size)
        f.notify(eventRecords(hex("05400d03000200")));assertEquals(count+3,f.seen.size)
        assertEquals(200_000,f.seen.last().hundredthsGram) // 2000.00g 3-byte u32 weight decodes cleanly.
        f.notify(eventRecords(hex("05393000010200")));f.notify(chain)
        assertEquals(count+3,f.seen.size) // Out-of-range u32 magnitude never becomes trusted weight.
        f.notify(unit+chain);assertEquals(count+4,f.seen.size)
        f.notify(hex("efdd08035a82855a"));f.notify(chain)
        assertEquals(count+4,f.seen.size) // An unproven status flag cannot assert grams.
        f.notify(unit+chain);assertEquals(count+5,f.seen.size)
        f.session.disconnect();f.boot();f.notify(chain)
        assertEquals(count+5,f.seen.size) // Unit trust is connection-local.
        assertTrue(f.adapter.capabilities.protocolSupportedWeightControl)
        assertTrue(f.adapter.capabilities.automaticTare)
    }

    /** Anonymized wire samples from real legacy PROCHBT001 (1820/2A80) diagnostic capture. */
    @Test fun prochbtLegacyDiagnosticCaptureReachesReadyStreamsBatteryAndRevokesOnLegacyOunces() {
        val f=Fixture(AcaiaLegacyScaleProtocolAdapter)
        val legacyEp=AcaiaLegacyScaleProtocolAdapter.writeEndpoint
        val discovered=listOf(
            CharacteristicInfo(Endpoint("00001800-0000-1000-8000-00805f9b34fb","00002a00-0000-1000-8000-00805f9b34fb"),false,false,false,false),
            CharacteristicInfo(Endpoint("00001800-0000-1000-8000-00805f9b34fb","00002a01-0000-1000-8000-00805f9b34fb"),false,false,false,false),
            CharacteristicInfo(Endpoint("00001800-0000-1000-8000-00805f9b34fb","00002a04-0000-1000-8000-00805f9b34fb"),false,false,false,false),
            CharacteristicInfo(Endpoint("00001800-0000-1000-8000-00805f9b34fb","00002a99-0000-1000-8000-00805f9b34fb"),false,true,false,false),
            // Real PROCHBT001 1820/2A80 properties: 0x14 (NOTIFY | WRITE_NO_RESPONSE).
            CharacteristicInfo(legacyEp,false,true,true,false),
            CharacteristicInfo(Endpoint("0000180f-0000-1000-8000-00805f9b34fb","00002a19-0000-1000-8000-00805f9b34fb"),false,false,true,false),
        )
        f.session.connect("AA:BB:CC:DD:EE:01");f.complete()
        f.complete(OperationResult.Success(discovered))
        assertTrue(f.diagnostics.any { it == "scale.gatt.bound requested=acaia-a-legacy bound=acaia-a-legacy write=00002a80 notify=00002a80" })
        f.complete() // Subscribe
        assertEquals(DeviceState.INITIALIZING,f.session.state)

        val info=hex("efdd0707020a02000900110d")
        val status72=hex("efdd080948000201000101010c4b")
        val status73=hex("efdd080949000201000101010c4c")
        val statusOz=hex("efdd080948010201000101010d4b")
        val weightZero=hex("efdd0c08050000000001000905")
        val ackWeightZero=hex("efdd0c0b0b00e00500000000010010ec")

        val start=f.now
        // Unsolicited 0x07 INFO arrives before IDENTIFY and is cleanly ignored.
        f.now=start+160;f.notify(info)
        for(command in f.adapter.initializationCommands) {
            f.now=start+command.delayMs;f.session.tick();f.complete()
            if(command.delayMs==500L) {
                // Real PROCHBT001 sends 0x08 status (unit=0 grams, battery=72%) ~80ms after IDENTIFY,
                // then immediately streams 0x0C weight during INITIALIZING.
                f.now+=80;f.notify(status72)
                f.now+=60;f.notify(weightZero)
            }
        }
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertTrue(f.writes().all { !it.withResponse && it.endpoint==legacyEp })
        assertTrue(f.seen.isEmpty())

        // First post-init ACK+weight frame immediately enters READY with 0.00g and 72% battery.
        f.now+=115;f.notify(ackWeightZero)
        assertEquals(DeviceState.READY,f.session.state)
        assertNull(f.session.scaleNonGramUnit)
        assertEquals(0,f.seen.single().hundredthsGram)
        assertEquals(72,f.seen.single().batteryPercent)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT,f.seen.single().evidence)
        assertFalse(f.seen.single().eligibleForControl)

        // Fresh status updates battery to 73% and subsequent 0x0C weight keeps READY.
        f.now+=100;f.notify(status73)
        f.now+=90;f.notify(weightZero)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(73,f.seen.last().batteryPercent)

        // Legacy oz status (unit=1) revokes READY, exposes "oz" hint, and blocks subsequent weights.
        val countBeforeOz=f.seen.size
        f.now+=100;f.notify(statusOz)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals("oz",f.session.scaleNonGramUnit)
        f.now+=90;f.notify(hex("efdd0c08050000000003000b05"))
        assertEquals(countBeforeOz,f.seen.size)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)

        // Returning to legacy grams (unit=0) recovers READY and clears "oz" hint.
        f.now+=100;f.notify(status72)
        f.now+=90;f.notify(weightZero)
        assertEquals(DeviceState.READY,f.session.state)
        assertNull(f.session.scaleNonGramUnit)
        assertEquals(countBeforeOz+1,f.seen.size)

        // Unproven bit7-set unit byte (0x80) still revokes gram trust.
        f.now+=100;f.notify(hex("efdd08035a80835a"))
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.now+=90;f.notify(weightZero)
        assertEquals(countBeforeOz+1,f.seen.size)
        assertTrue(f.driver.closed.isEmpty())
    }

    /** Anonymized wire samples from lunar-diag.1; no identifiers or wall-clock timestamps. */
    @Test fun lunarDiagnosticCombinedWeightAndTimerReachesReadyAndKeepsStreaming() {
        val f=Fixture(AcaiaPearlScaleProtocolAdapter)
        f.subscribe()
        val start=f.now
        // The real scale reports its gram status during initialization, before subscription completes.
        for(command in f.adapter.initializationCommands) {
            f.now=start+command.delayMs;f.session.tick();f.complete()
            if(command.delayMs==300L) f.notify(hex("efdd080929020301000101010e2d"))
        }
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.now+=200
        f.notify(hex("efdd0c0c05000000000100070000021407"))
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(0,f.seen.last().hundredthsGram)
        assertEquals(41,f.seen.last().batteryPercent) // 0x29 = 41% from real lunar-diag.1 0x08 status frame.
        // A real notification was split after the four-byte header.
        val before=f.seen.size
        f.now+=200;f.notify(hex("efdd0c0c"))
        assertEquals(before,f.seen.size)
        f.notify(hex("05000000000100070000021407"))
        assertEquals(before+1,f.seen.size)
        val samples=listOf(
            "efdd0c0c05200000000101070000023408" to 320,
            "efdd0c0c05b60d0000010107000002ca15" to 35100,
            "efdd0c0c0513160000010107000002271e" to 56510,
            "efdd0c0c05230a00000101070000023712" to 25950,
            "efdd0c0c05060000000101070000021a08" to 60)
        for((frame,expected) in samples) {
            f.now+=200;f.notify(hex(frame))
            assertEquals(expected,f.seen.last().hundredthsGram)
            assertEquals(f.now,f.seen.last().receivedAtMs)
            assertEquals(DeviceState.READY,f.session.state)
        }
        assertTrue(f.driver.closed.isEmpty())
        assertFalse(f.seen.last().eligibleForControl)
        assertTrue(f.seen.last().eligibleForTargetWeight)
        assertTrue(f.seen.last().capabilities.automaticTare)
    }

    @Test fun explicitProfileSelectionsArePersistentAndDoNotUpgradeOldReadOnlyBinding() {
        val address="AA:BB:CC:DD:EE:FF"
        for(adapter in ScaleProtocolRegistry.connectable+ScaleProtocolRegistry.readOnlyCandidates) {
            val selection=ScaleSelectionPolicy.remembered(address,adapter.id)!!
            assertSame(adapter,ScaleSelectionPolicy.adapter(selection.protocolId))
        }
        assertSame(FelicitaReadOnlyScaleProtocolAdapter,ScaleSelectionPolicy.adapter("felicita-ascii-read-only"))
        assertFalse(FelicitaReadOnlyScaleProtocolAdapter.capabilities.tare)
        assertNotEquals(FelicitaReadOnlyScaleProtocolAdapter.id,FelicitaScaleProtocolAdapter.id)
        assertNull(ScaleSelectionPolicy.adapter("acaia"));assertNull(ScaleSelectionPolicy.adapter("difluid"))
    }
    @Test fun felicitaHasNoConnectionWritesAndRequiresGramReadingBeforeExplicitTare() {
        val f=Fixture(FelicitaScaleProtocolAdapter);f.boot()
        assertTrue(f.writes().isEmpty());f.notify(felicita("oz"))
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state);assertTrue(f.seen.isEmpty())
        f.notify(felicita());assertEquals(DeviceState.READY,f.session.state)
        assertEquals(1800,f.seen.last().hundredthsGram)
        var result:OperationResult?=null
        f.session.tare({true}) {result=it}
        assertEquals("54",ByteFrame(f.writes().single().bytes).hex())
        assertNull(result);f.complete();assertTrue(result is OperationResult.Success)
        assertFalse(f.seen.last().eligibleForControl);assertTrue(f.seen.last().capabilities.automaticTare)
    }
    @Test fun duplicateWritableUuidWithOneNonWritableInstanceFailsBeforeSelection() {
        val f=Fixture(FelicitaScaleProtocolAdapter)
        val write=requireNotNull(FelicitaScaleProtocolAdapter.writeEndpoint)
        val notify=requireNotNull(FelicitaScaleProtocolAdapter.notifyEndpoint)
        f.session.connect("AA:BB:CC:DD:EE:FF");f.complete()
        f.complete(OperationResult.Success(listOf(
            CharacteristicInfo(write,false,false,false,false),
            CharacteristicInfo(write,true,false,false,false),
            CharacteristicInfo(notify,false,false,true,false))))
        assertEquals(DeviceState.FAILED,f.session.state)
        assertTrue(f.writes().isEmpty())
    }
    @Test fun felicitaEmptyInitializationStillRequiresUniqueWritableEndpoint() {
        val f=Fixture(FelicitaScaleProtocolAdapter)
        f.session.connect("fixture");f.complete()
        val endpoint=requireNotNull(f.adapter.notifyEndpoint)
        f.complete(OperationResult.Success(listOf(CharacteristicInfo(endpoint,false,false,true,false))))
        assertEquals(DeviceState.FAILED,f.session.state);assertTrue(f.writes().isEmpty())
    }
    @Test fun acaiaProfilesUseDifferentEndpointsInitializationAndOnlyConfirmedGrams() {
        for(adapter in listOf(AcaiaLegacyScaleProtocolAdapter,AcaiaPearlScaleProtocolAdapter)) {
            val f=Fixture(adapter);f.boot()
            assertEquals(adapter.initializationCommands.map {it.frame.hex()},f.writes().map {ByteFrame(it.bytes).hex()})
            assertTrue(f.writes().all {it.endpoint==adapter.writeEndpoint})
            f.notify(weight);assertTrue(f.seen.isEmpty());assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
            f.notify(unit);assertTrue(f.seen.isEmpty())
            f.notify(weight);assertEquals(DeviceState.READY,f.session.state)
            assertEquals(12345,f.seen.last().hundredthsGram)
            assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT,f.seen.last().evidence)
            assertFalse(f.seen.last().eligibleForControl)
            assertTrue(f.seen.last().eligibleForTargetWeight)
            assertTrue(f.seen.last().capabilities.automaticTare)
            assertTrue(f.seen.last().capabilities.protocolSupportedWeightControl)
        }
        assertEquals(KnownGatt.coffeeWrite.characteristic,AcaiaPearlScaleProtocolAdapter.writeEndpoint.characteristic)
        assertNotEquals(KnownGatt.coffeeWrite.service,AcaiaPearlScaleProtocolAdapter.writeEndpoint.service)
    }
    @Test fun earlyUnitPacketsCannotSeedSubscriptionAndReconnectClearsUnitState() {
        val f=Fixture(AcaiaLegacyScaleProtocolAdapter)
        f.session.connect("fixture")
        f.notify(unit);f.complete();f.complete(OperationResult.Success(f.characteristics()))
        f.notify(unit);f.complete()
        val start=f.now
        for(command in f.adapter.initializationCommands) {f.now=start+command.delayMs;f.session.tick();f.complete()}
        f.notify(weight);assertTrue(f.seen.isEmpty())
        f.notify(unit+weight);assertEquals(1,f.seen.size)
        f.session.disconnect();f.boot();f.notify(weight);assertEquals(1,f.seen.size)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
    }
    @Test fun acaiaHeartbeatIsSingleFlightAndMissedIntervalsAreNotReplayed() {
        val f=Fixture(AcaiaLegacyScaleProtocolAdapter);f.boot();f.notify(unit+weight)
        val initCount=f.writes().size
        f.now+=4499;f.session.tick();assertEquals(initCount,f.writes().size)
        f.now+=60_000;f.session.tick();assertEquals(initCount+1,f.writes().size)
        repeat(3) {f.session.tick()};assertEquals(initCount+1,f.writes().size)
        assertEquals(AcaiaCodec.heartbeat().frame.hex(),ByteFrame(f.writes().last().bytes).hex())
        f.complete();f.session.tick();assertEquals(initCount+1,f.writes().size)
        f.now+=4500;f.session.tick();assertEquals(initCount+2,f.writes().size)
    }
    @Test fun synchronousReadyObserverCannotSuppressHeartbeatScheduling() {
        lateinit var f:Fixture
        f=Fixture(AcaiaLegacyScaleProtocolAdapter) {state->if(state==DeviceState.SYNCHRONIZING)f.notify(unit+weight)}
        f.subscribe();val start=f.now
        for(command in f.adapter.initializationCommands) {f.now=start+command.delayMs;f.session.tick();f.complete()}
        assertEquals(DeviceState.READY,f.session.state)
        val count=f.writes().size
        f.now+=4500;f.session.tick();assertEquals(count+1,f.writes().size)
        assertEquals(AcaiaCodec.heartbeat().frame.hex(),ByteFrame(f.writes().last().bytes).hex())
    }
    @Test fun failedOrUnknownHeartbeatStopsConnectionWithoutRetry() {
        for(failure in listOf(OperationResult.Failed("rejected"),OperationResult.Unknown("unknown"))) {
            val f=Fixture(AcaiaPearlScaleProtocolAdapter);f.boot();f.notify(unit+weight)
            f.now+=4500;f.session.tick();val count=f.writes().size
            f.complete(failure);assertEquals(DeviceState.FAILED,f.session.state)
            f.now+=60_000;f.session.tick();assertEquals(count,f.writes().size)
        }
    }
    @Test fun timeoutAndOldHeartbeatCompletionCannotRearmOrClearReplacementOwner() {
        val f=Fixture(AcaiaLegacyScaleProtocolAdapter);f.boot();f.notify(unit+weight)
        f.now+=4500;f.session.tick();val old=f.driver.operations.last()
        f.now+=5000;f.session.tick();assertEquals(DeviceState.FAILED,f.session.state)
        f.boot();f.notify(unit+weight);val initCount=f.writes().size
        f.session.onComplete(old.first,old.second,OperationResult.Success())
        f.now+=4500;f.session.tick();assertEquals(initCount+1,f.writes().size)
        f.session.onComplete(old.first,old.second,OperationResult.Success())
        f.session.tick();assertEquals(initCount+1,f.writes().size)
        f.session.disconnect();f.now+=10_000;f.session.tick();assertEquals(initCount+1,f.writes().size)
    }
    @Test fun malformedUnitOrWeightRevokesTrustAndDoesNotRefreshReading() {
        val f=Fixture(AcaiaLegacyScaleProtocolAdapter);f.boot();f.notify(unit+weight)
        f.notify(weight.copyOf().apply {this[lastIndex]=0})
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state);assertEquals(1,f.seen.size)
        f.notify(weight);assertEquals(1,f.seen.size)
        f.notify(unit+weight);assertEquals(2,f.seen.size)
        f.notify(hex("EFDD08035A05055D"));f.notify(weight)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state);assertEquals(2,f.seen.size)
    }
    @Test fun difluidUsesPerFrameGramUnitAndDiscoveredServiceWithoutTaringOnConnect() {
        val sample=hex("DFDF03000D000002F800000000000A27B000A9") // Official 76 g sample.
        for(adapter in listOf(DiFluidScaleProtocolAdapter,DiFluidTiScaleProtocolAdapter)) {
            val f=Fixture(adapter);f.boot()
            assertEquals(listOf("DFDF01000101C1","DFDF01040100C4","DFDF010400C3","DFDF030500C6"),f.writes().map {ByteFrame(it.bytes).hex()})
            assertTrue(f.writes().all {it.endpoint==adapter.writeEndpoint})
            f.notify(hex("DFDF01040100C4"));assertTrue(f.seen.isEmpty()) // A unit ACK is not a weight.
            f.notify(sample.copyOfRange(0,10));assertTrue(f.seen.isEmpty())
            f.notify(sample.copyOfRange(10,sample.size));assertEquals(DeviceState.READY,f.session.state)
            assertEquals(7600,f.seen.last().hundredthsGram);assertFalse(f.seen.last().eligibleForControl)
            val ounce=sample.copyOf().apply {this[17]=1;this[lastIndex]=0xAA.toByte()}
            f.notify(ounce);assertEquals(DeviceState.SYNCHRONIZING,f.session.state);assertEquals(1,f.seen.size)
            f.notify(sample);assertEquals(DeviceState.READY,f.session.state)
            var result:OperationResult?=null;f.session.tare({true}) {result=it}
            assertEquals("DFDF03020101C5",ByteFrame(f.writes().last().bytes).hex())
            assertNull(result);f.complete();assertTrue(result is OperationResult.Success)
        }
        val f=Fixture(DiFluidTiScaleProtocolAdapter);f.session.connect("fixture");f.complete()
        f.complete(OperationResult.Success(Fixture(DiFluidScaleProtocolAdapter).characteristics()))
        assertEquals(DeviceState.SUBSCRIBING,f.session.state);assertTrue(f.writes().isEmpty())
    }
    @Test fun ultraRetainsReadingsButNotBookooVerifiedControlEvidenceOrLegacyCallback() {
        val sample=ByteArray(20).apply {
            this[0]=3;this[1]=11;this[6]=43;this[8]=7;this[9]=8;this[10]=43
            this[19]=take(19).fold(0) {a,b->a xor (b.toInt() and 255)}.toByte()
        }
        val f=Fixture(BookooUltraLegacyScaleProtocolAdapter);f.boot();f.notify(sample)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(1800,f.seen.last().hundredthsGram)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT,f.seen.last().evidence)
        assertFalse(f.seen.last().eligibleForControl);assertTrue(f.seen.last().capabilities.automaticTare)
        assertEquals(BookooCodec.initializationCommands().map {it.frame.hex()},f.writes().map {ByteFrame(it.bytes).hex()})
    }
    @Test fun newProfilesCannotExpandWritesOrControlToOtherGattOrFrames() {
        val adapters=listOf(FelicitaScaleProtocolAdapter,BookooUltraLegacyScaleProtocolAdapter,
            AcaiaLegacyScaleProtocolAdapter,AcaiaPearlScaleProtocolAdapter,DiFluidScaleProtocolAdapter,DiFluidTiScaleProtocolAdapter)
        for(adapter in adapters) {
            assertFalse(adapter.transportVerified);assertTrue(adapter.documentedTransport)
            assertFalse(adapter.capabilities.validatedWeightControl)
            assertTrue(adapter.capabilities.automaticTare)
            assertTrue(adapter.capabilities.protocolSupportedWeightControl)
            val endpoint=requireNotNull(adapter.writeEndpoint)
            for(command in adapter.initializationCommands.map {it.frame}+listOfNotNull(adapter.tareCommand?.frame,adapter.heartbeat?.command?.frame)) {
                assertTrue(OutboundWritePolicy.permits(DeviceRole.BOOKOO,GattOperation.Write(endpoint,command.toByteArray(),true),adapter))
                assertFalse(OutboundWritePolicy.permits(DeviceRole.BOOKOO,GattOperation.Write(KnownGatt.coffeeWrite,command.toByteArray(),true),adapter))
                val corrupt=command.toByteArray().apply {this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()}
                assertFalse(OutboundWritePolicy.permits(DeviceRole.BOOKOO,GattOperation.Write(endpoint,corrupt,true),adapter))
            }
            assertFalse(adapter.initializationCommands.any {it.frame.hex() in listOf("54","DFDF03020101C5","030A0700000E","EFDD04000000")})
        }
        // Acaia AP exposes documented 6-byte Pyxis tare with automatic tare and protocol-supported target weight.
        assertEquals("EFDD04000000",AcaiaPearlScaleProtocolAdapter.tareCommand.frame.hex())
        assertTrue(AcaiaPearlScaleProtocolAdapter.capabilities.tare)
        assertTrue(AcaiaPearlScaleProtocolAdapter.capabilities.automaticTare)
        assertTrue(AcaiaPearlScaleProtocolAdapter.capabilities.protocolSupportedWeightControl)
        assertFalse(OutboundWritePolicy.permits(DeviceRole.BOOKOO,
            GattOperation.Write(AcaiaPearlScaleProtocolAdapter.writeEndpoint,AcaiaCodec.tare().frame.toByteArray(),false),
            AcaiaPearlScaleProtocolAdapter))
        val f=Fixture(AcaiaPearlScaleProtocolAdapter);f.boot();f.notify(unit+weight)
        assertTrue(f.diagnostics.any { it.startsWith("scale.gatt.bound requested=acaia-ap-legacy bound=acaia-ap-legacy") })
        val zero=hex("EFDD0C08050000000002000A05")
        val tracker=StandaloneTare(clock={f.now})
        val token=requireNotNull(tracker.begin())
        var tareWriteResult:OperationResult?=null
        f.session.tare({true}) {tareWriteResult=it;tracker.written(token,it,f.seen.size.toLong())}
        val lastWrite=f.writes().last()
        assertEquals("EFDD04000000",ByteFrame(lastWrite.bytes).hex())
        assertEquals(AcaiaPearlScaleProtocolAdapter.writeEndpoint,lastWrite.endpoint)
        f.complete()
        assertTrue(tareWriteResult is OperationResult.Success)
        assertEquals(StandaloneTare.State.WAITING_ZERO,tracker.state)
        f.now+=100;f.notify(zero)
        tracker.sample(f.seen.size.toLong(),f.seen.last().hundredthsGram,f.seen.last().receivedAtMs)
        assertEquals(StandaloneTare.State.CONFIRMED,tracker.state)
        // Timeout without near-zero readback stays UNKNOWN without auto-retry.
        val timeoutTracker=StandaloneTare(clock={f.now})
        val timeoutToken=requireNotNull(timeoutTracker.begin())
        val writesBeforeTimeout=f.writes().size
        f.session.tare({true}) {timeoutTracker.written(timeoutToken,it,f.seen.size.toLong())}
        f.complete()
        f.now+=5001;timeoutTracker.tick()
        assertEquals(StandaloneTare.State.UNKNOWN,timeoutTracker.state)
        assertEquals(writesBeforeTimeout+1,f.writes().size)
    }
    @Test fun felicitaCoalescedAndSplitNotificationsStayReadyWithoutDiagnosticsAndReconnectClearsFragment() {
        val states=mutableListOf<DeviceState>()
        val f=Fixture(FelicitaScaleProtocolAdapter,onState={states+=it});f.boot()
        val f0=hex("01022b303030303030206743e34f55990d0a")
        val f1=hex("01022b303031383030206743e34f55990d0a")
        val f2=hex("01022b303033343030206743e34f55990d0a")
        f.notify(f0);assertEquals(DeviceState.READY,f.session.state)
        states.clear();f.diagnostics.clear()
        // Real 20B + 16B split across BLE ATT MTU boundary.
        f.now+=70;f.notify(f0+f1.copyOf(2))
        f.now+=10;f.notify(f1.copyOfRange(2,f1.size))
        assertEquals(DeviceState.READY,f.session.state)
        assertTrue(states.isEmpty())
        assertTrue(f.diagnostics.isEmpty())
        assertEquals(listOf(0,0,1800),f.seen.map {it.hundredthsGram})
        // Mid-frame 10B + 8B split keeps READY without revoking the reading.
        f.now+=70;f.notify(f2.copyOf(10))
        assertEquals(DeviceState.READY,f.session.state)
        assertTrue(states.isEmpty())
        f.now+=10;f.notify(f2.copyOfRange(10,f2.size))
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(3400,f.seen.last().hundredthsGram)
        // A later ounce, unknown unit, or malformed frame in the same notification still revokes trust and discards the earlier gram frame.
        val beforeRevoke=f.seen.size
        f.now+=70;f.notify(f0+felicita("oz"))
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals(beforeRevoke,f.seen.size)
        f.now+=70;f.notify(f0);assertEquals(DeviceState.READY,f.session.state)
        val beforeUnknownUnit=f.seen.size
        f.now+=70;f.notify(f0+felicita("kg"))
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals(beforeUnknownUnit,f.seen.size)
        f.now+=70;f.notify(f0);assertEquals(DeviceState.READY,f.session.state)
        val beforeMalformed=f.seen.size
        f.now+=70;f.notify(f0+f1.copyOf().apply {this[17]=0})
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals(beforeMalformed,f.seen.size)
        f.now+=70;f.notify(f1);assertEquals(DeviceState.READY,f.session.state)
        // Disconnect clears buffered prefix so a new connection cannot stitch old fragments.
        f.now+=70;f.notify(f0+f2.copyOf(2))
        f.session.disconnect();f.boot()
        val beforeReconnect=f.seen.size
        f.now+=70;f.notify(f2.copyOfRange(2,f2.size))
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals(beforeReconnect,f.seen.size)
    }
    @Test fun felicitaCoalescedSplitDuringTargetWeightShotDoesNotTriggerSafetyStop() {
        var now=100L
        var stopCount=0
        val coffee=object:CoffeeControl {
            override val ready=true
            override fun prepareStart(parameters:StartParameters)=true
            override fun startConditionsValid(parameters:StartParameters)=true
            override fun start(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
                assertTrue(beforeDispatch());done(OperationResult.Success())
            }
            override fun stop(done:(OperationResult)->Unit) {stopCount++;done(OperationResult.Success())}
        }
        val driver=Driver();val tare=StandaloneTare {now}
        var sampleSerial=0L
        lateinit var extraction:ExtractionController
        lateinit var scale:DeviceSession
        scale=DeviceSession(DeviceRole.BOOKOO,driver,{now},
            stateChanged={if(it!=DeviceState.READY){tare.disconnected();extraction.scaleDisconnected()}},
            scaleAdapter=FelicitaScaleProtocolAdapter,
            scaleObservation={sample->
                tare.sample(++sampleSerial,sample.hundredthsGram,sample.receivedAtMs)
                extraction.weight(sample)
            })
        extraction=ExtractionController(coffee,ScaleSessionControl(scale,tare,{sampleSerial}),{now},{sampleSerial})
        fun complete(result:OperationResult=OperationResult.Success()) {
            val(g,t,_)=driver.operations.last();scale.onComplete(g,t,result)
        }
        val ep=requireNotNull(FelicitaScaleProtocolAdapter.notifyEndpoint)
        scale.connect("AA:BB:CC:DD:EE:FF");complete()
        complete(OperationResult.Success(listOf(CharacteristicInfo(ep,true,false,true,false))));complete()
        val zero=hex("01022b303030303030206743e34f55990d0a")
        val mid=hex("01022b303031323030206743e34f55990d0a")
        val target=hex("01022b303033343030206743e34f55990d0a")
        scale.onNotification(scale.generation,ep,zero,now)
        assertEquals(DeviceState.READY,scale.state)
        val params=StartParameters(true,true,3,7,92,136,false,0,20,35,18,0,150,5,400,130,0)
        assertTrue(extraction.start(params,targetHundredthsGram=3400,compensationHundredthsGram=0))
        now+=50;complete() // Tare write completed.
        now+=60;scale.onNotification(scale.generation,ep,zero,now)
        assertEquals(ExtractionState.RUNNING,extraction.state)
        assertEquals(0,stopCount)
        // Reproduces the 20B + 16B split at ~3s that previously caused immediate SCALE_UNAVAILABLE stop.
        repeat(3) {
            now+=1000;scale.onNotification(scale.generation,ep,zero,now);extraction.tick()
        }
        now+=500;scale.onNotification(scale.generation,ep,zero+mid.copyOf(2),now);extraction.tick()
        now+=10;scale.onNotification(scale.generation,ep,mid.copyOfRange(2,mid.size),now);extraction.tick()
        assertEquals(DeviceState.READY,scale.state)
        assertEquals(ExtractionState.RUNNING,extraction.state)
        assertEquals(0,stopCount)
        // Keep streaming past the 7s minimum brew window; reaching target weight stops normally with TARGET_WEIGHT.
        repeat(4) {
            now+=1000;scale.onNotification(scale.generation,ep,mid,now);extraction.tick()
        }
        now+=500;scale.onNotification(scale.generation,ep,target,now);extraction.tick()
        assertEquals(ExtractionState.STOP_REQUESTED,extraction.state)
        assertEquals(StopReason.TARGET_WEIGHT,extraction.stopReason)
        assertEquals(1,stopCount)
        // Genuine corrupted frame during a later shot still triggers SCALE_UNAVAILABLE safety stop.
        extraction.machineIdle()
        now+=100;scale.onNotification(scale.generation,ep,zero,now)
        assertTrue(extraction.start(params,targetHundredthsGram=3400,compensationHundredthsGram=0))
        now+=50;complete()
        now+=60;scale.onNotification(scale.generation,ep,zero,now)
        assertEquals(ExtractionState.RUNNING,extraction.state)
        now+=500;scale.onNotification(scale.generation,ep,mid.copyOf().apply {this[17]=0},now)
        assertEquals(DeviceState.SYNCHRONIZING,scale.state)
        assertEquals(ExtractionState.STOP_REQUESTED,extraction.state)
        assertEquals(StopReason.SCALE_UNAVAILABLE,extraction.stopReason)
        assertEquals(2,stopCount)
    }

    @Test fun acaiaGattBindingResolvesDiscoveredServiceAcrossNameMismatch() {
        // Starts with AP adapter (e.g. "PEARL-..." name) but device exposes legacy 1820/2a80.
        val legacyDriver=Driver()
        var now=100L
        val seen=mutableListOf<ScaleObservation>()
        val legacySession=DeviceSession(DeviceRole.BOOKOO,legacyDriver,{now},
            scaleAdapter=AcaiaPearlScaleProtocolAdapter,scaleObservation={seen+=it})
        fun complete(driver:Driver,session:DeviceSession,result:OperationResult=OperationResult.Success()) {
            val (g,t,op)=driver.operations.last()
            if(op is GattOperation.RequestMtu && result is OperationResult.Success && op.mtu>=23) {
                driver.negotiatedMtu=op.mtu
            }
            session.onComplete(g,t,result)
        }
        legacySession.connect("AA:BB:CC:DD:EE:01");complete(legacyDriver,legacySession)
        val legacyEp=AcaiaLegacyScaleProtocolAdapter.writeEndpoint
        complete(legacyDriver,legacySession,OperationResult.Success(listOf(CharacteristicInfo(legacyEp,true,false,true,false))))
        // Bound to Legacy A: no RequestMtu, directly subscribes to 1820/2a80 and exposes Legacy capabilities.
        assertTrue(legacyDriver.operations.last().third is GattOperation.Subscribe)
        assertEquals(legacyEp,(legacyDriver.operations.last().third as GattOperation.Subscribe).endpoint)
        assertTrue(legacySession.scaleCapabilities.tare)
        complete(legacyDriver,legacySession)
        val start=now
        for(cmd in AcaiaLegacyScaleProtocolAdapter.initializationCommands) {
            now=start+cmd.delayMs;legacySession.tick();complete(legacyDriver,legacySession)
        }
        assertEquals(DeviceState.SYNCHRONIZING,legacySession.state)
        legacySession.onNotification(legacySession.generation,legacyEp,unit+weight,now)
        assertEquals(DeviceState.READY,legacySession.state)
        assertEquals(12345,seen.single().hundredthsGram)

        // Starts with Legacy A adapter (e.g. "ACAIA..." name) but device exposes AP 49535343.
        val apDriver=Driver()
        var apNow=100L
        val apSeen=mutableListOf<ScaleObservation>()
        val apSession=DeviceSession(DeviceRole.BOOKOO,apDriver,{apNow},
            scaleAdapter=AcaiaLegacyScaleProtocolAdapter,scaleObservation={apSeen+=it})
        apSession.connect("AA:BB:CC:DD:EE:02");complete(apDriver,apSession)
        val apWrite=AcaiaPearlScaleProtocolAdapter.writeEndpoint
        val apNotify=AcaiaPearlScaleProtocolAdapter.notifyEndpoint
        complete(apDriver,apSession,OperationResult.Success(listOf(
            CharacteristicInfo(apWrite,true,true,false,false),
            CharacteristicInfo(apNotify,false,false,true,false))))
        // Bound to AP: negotiates MTU 247, uses writeWithoutResponse, and keeps AP tare + auto-tare capabilities.
        assertEquals(GattOperation.RequestMtu(247),apDriver.operations.last().third)
        assertTrue(apSession.scaleCapabilities.tare)
        assertTrue(apSession.scaleCapabilities.automaticTare)
        assertTrue(apSession.scaleCapabilities.protocolSupportedWeightControl)
        complete(apDriver,apSession) // MTU
        complete(apDriver,apSession) // Subscribe
        val apStart=apNow
        for(cmd in AcaiaPearlScaleProtocolAdapter.initializationCommands) {
            apNow=apStart+cmd.delayMs;apSession.tick()
            val w=apDriver.operations.last().third as GattOperation.Write
            assertFalse(w.withResponse)
            complete(apDriver,apSession)
        }
        apSession.onNotification(apSession.generation,apNotify,unit+weight,apNow)
        assertEquals(DeviceState.READY,apSession.state)
        assertEquals(12345,apSeen.single().hundredthsGram)

        // Ambiguous device exposing BOTH 1820/2a80 and 49535343 must fail cleanly.
        val bothDriver=Driver()
        val bothSession=DeviceSession(DeviceRole.BOOKOO,bothDriver,{100L},scaleAdapter=AcaiaPearlScaleProtocolAdapter)
        bothSession.connect("AA:BB:CC:DD:EE:03");complete(bothDriver,bothSession)
        complete(bothDriver,bothSession,OperationResult.Success(listOf(
            CharacteristicInfo(legacyEp,true,false,true,false),
            CharacteristicInfo(apWrite,true,true,false,false),
            CharacteristicInfo(apNotify,false,false,true,false))))
        assertEquals(DeviceState.FAILED,bothSession.state)
    }

    @Test fun acaiaStatusQueryAndStaleStreamRevivalAndNonGramHint() {
        val f=Fixture(AcaiaPearlScaleProtocolAdapter);f.boot()
        val syncStart=f.now
        // After 2000ms in SYNCHRONIZING without a trusted reading, session sends one 0x06 status query.
        f.now=syncStart+2000;f.session.tick()
        assertEquals(AcaiaCodec.getSettings().frame.hex(),ByteFrame(f.writes().last().bytes).hex())
        f.complete()
        // Responding with grams + weight reaches READY and clears any non-gram hint.
        f.notify(unit+weight)
        assertEquals(DeviceState.READY,f.session.state)
        assertNull(f.session.scaleNonGramUnit)

        // Healthy stream: fresh weight just before heartbeat sends ONLY single HEARTBEAT.
        f.now=syncStart+4400;f.notify(weight)
        f.now=syncStart+4500;f.session.tick()
        val hbBefore=f.writes().size
        assertEquals(AcaiaCodec.heartbeat().frame.hex(),ByteFrame(f.writes().last().bytes).hex())
        f.complete()

        // Stalled AP stream: 9000ms (>= 2 heartbeat intervals) pass in READY with no weight -> revival sends IDENT(AP), SUB, HEARTBEAT.
        f.now+=9000;f.session.tick()
        assertEquals(AcaiaCodec.identify(AcaiaVariant.AP).frame.hex(),ByteFrame(f.writes().last().bytes).hex())
        f.complete()
        assertEquals(AcaiaCodec.subscribe(AcaiaVariant.A).frame.hex(),ByteFrame(f.writes().last().bytes).hex())
        f.complete()
        assertEquals(AcaiaCodec.heartbeat().frame.hex(),ByteFrame(f.writes().last().bytes).hex())
        f.complete()
        assertEquals(hbBefore+3,f.writes().size)

        // Non-gram oz status revokes READY, exposes "oz" hint across FAILED, and clears on reconnect.
        val ozStatus=hex("efdd081f600005010200000101010001000001000000020200033c002c01840301012d58")
        f.notify(ozStatus)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals("oz",f.session.scaleNonGramUnit)
        f.now+=5000;f.session.tick()
        assertEquals(DeviceState.FAILED,f.session.state)
        assertEquals("oz",f.session.scaleNonGramUnit)
        f.session.disconnect()
        assertNull(f.session.scaleNonGramUnit)
    }

    @Test fun acaiaStatusQueryRespectsNegotiatedMtuAndDegradesGracefullyWhenMtuFails() {
        val f=Fixture(AcaiaPearlScaleProtocolAdapter)
        f.session.connect("AA:BB:CC:DD:EE:FF");f.complete()
        f.complete(OperationResult.Success(f.characteristics()))
        assertEquals(GattOperation.RequestMtu(247),f.driver.operations.last().third)
        f.complete(OperationResult.Failed("MTU request timeout")) // MTU stays at default 23 (20B ATT limit).
        f.complete() // Subscribe
        val start=f.now
        for(command in f.adapter.initializationCommands) {
            f.now=start+command.delayMs;f.session.tick();f.complete()
        }
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        // 21-byte 0x06 status query exceeds 20B default ATT limit -> rejected by driver, session stays alive.
        f.now+=2000;f.session.tick()
        assertEquals(1,f.driver.rejectedWrites.size)
        assertEquals(21,f.driver.rejectedWrites.single().bytes.size)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        // Session still reaches READY when unsolicited/delayed grams status + weight arrive.
        f.notify(unit+weight)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(12345,f.seen.single().hundredthsGram)
        assertEquals(90,f.seen.single().batteryPercent)
    }

    @Test fun acaiaBatteryDecodesStatusTimerBitEventChainAndClearsOnInvalidOrReconnect() {
        fun acaiaStatus(rawBattery:Int,unitByte:Int=2):ByteArray {
            val payload=byteArrayOf(3,rawBattery.toByte(),unitByte.toByte())
            val sums=IntArray(2)
            payload.forEachIndexed { i,b->sums[i%2]=(sums[i%2]+(b.toInt() and 255)) and 255 }
            return hex("efdd08")+payload+byteArrayOf(sums[0].toByte(),sums[1].toByte())
        }
        val pearlSGrams=hex("efdd081f600002010200000101010001000001000000020200033c002c01840301012d55")
        val recordWeight=hex("05393000000200")
        for(adapter in listOf(AcaiaLegacyScaleProtocolAdapter,AcaiaPearlScaleProtocolAdapter)) {
            assertTrue(adapter.capabilities.battery)
            val f=Fixture(adapter);f.boot()
            // Pearl S real 31-byte status capture: b[4]=0x60 -> 96%.
            f.notify(pearlSGrams)
            f.notify(weight)
            assertEquals(DeviceState.READY,f.session.state)
            assertEquals(96,f.seen.last().batteryPercent)
            // Timer-running bit7 (0x80) on 0x08 status must be masked off (0x80 | 82 -> 82%).
            f.now+=100;f.notify(acaiaStatus(0x80 or 82))
            f.notify(weight)
            assertEquals(82,f.seen.last().batteryPercent)
            // 0x08 status with 0xFF (unknown) or >100 clears cached battery without revoking grams.
            for(unknownBattery in listOf(0xFF,101,0x80 or 101)) {
                f.now+=100;f.notify(acaiaStatus(unknownBattery))
                f.notify(weight)
                assertEquals(DeviceState.READY,f.session.state)
                assertNull(f.seen.last().batteryPercent)
            }
            // Standalone 0x0C tag==6 battery event updates cache without emitting a fake weight sample.
            val countBeforeEvent=f.seen.size;val lastTime=f.seen.last().receivedAtMs
            f.now+=100;f.notify(eventRecords(hex("07000503"),hex("064b"))) // 0x4B = 75%
            assertEquals(countBeforeEvent,f.seen.size)
            assertEquals(lastTime,f.seen.last().receivedAtMs)
            f.now+=100;f.notify(weight)
            assertEquals(75,f.seen.last().batteryPercent)
            // Combined 0x0C tag==5 + tag==6 updates battery atomically on the emitted observation.
            f.now+=100;f.notify(eventRecords(recordWeight,hex("063c"))) // 0x3C = 60%
            assertEquals(60,f.seen.last().batteryPercent)
            // Combined 0x0C tag==5 + tag==6 with 0xFF clears stale battery without rejecting weight.
            f.now+=100;f.notify(eventRecords(recordWeight,hex("06ff")))
            assertEquals(DeviceState.READY,f.session.state)
            assertNull(f.seen.last().batteryPercent)
            // Re-establish battery, then corrupt frame clears battery and revokes unit trust.
            f.now+=100;f.notify(acaiaStatus(88));f.notify(weight)
            assertEquals(88,f.seen.last().batteryPercent)
            f.now+=100;f.notify(weight.copyOf().apply {this[lastIndex]=0})
            assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
            f.now+=100;f.notify(acaiaStatus(0xFF));f.notify(weight)
            assertEquals(DeviceState.READY,f.session.state)
            assertNull(f.seen.last().batteryPercent)
            // Reconnect creates a fresh decoder with no leaked battery.
            f.now+=100;f.notify(acaiaStatus(91));f.notify(weight)
            assertEquals(91,f.seen.last().batteryPercent)
            f.session.disconnect();f.boot()
            f.now+=100;f.notify(acaiaStatus(0xFF));f.notify(weight)
            assertEquals(DeviceState.READY,f.session.state)
            assertNull(f.seen.last().batteryPercent)
        }
    }

    @Test fun felicitaBatteryDebouncesHandlesOutOfRangeWithoutAffectingWeightAndResetsOnReconnect() {
        fun frameWithBattery(rawBattery:Int,digits:String="001800"):ByteArray =
            byteArrayOf(1,2,43)+digits.toByteArray()+(" g").toByteArray()+
                byteArrayOf(83,79,48,34,rawBattery.toByte(),13,10)
        val f=Fixture(FelicitaScaleProtocolAdapter);f.boot()
        assertTrue(FelicitaScaleProtocolAdapter.capabilities.battery)
        // Initial real-capture byte 0x99 (153) -> 80%.
        f.notify(frameWithBattery(0x99))
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(1800,f.seen.last().hundredthsGram)
        assertEquals(80,f.seen.last().batteryPercent)
        // 157 <-> 158 stays 100%, and 156 <-> 157 boundary wobble stays debounced.
        f.now+=100;f.notify(frameWithBattery(158,"001810"))
        assertEquals(100,f.seen.last().batteryPercent)
        f.now+=100;f.notify(frameWithBattery(157,"001820"))
        assertEquals(100,f.seen.last().batteryPercent)
        f.now+=100;f.notify(frameWithBattery(156,"001830"))
        assertEquals(90,f.seen.last().batteryPercent)
        f.now+=100;f.notify(frameWithBattery(157,"001840"))
        assertEquals(90,f.seen.last().batteryPercent) // 1-LSB bounce suppressed.
        // Out-of-range bytes (<129 or >158) clear battery to null but NEVER disrupt weight or READY.
        for(outOfRange in listOf(0,128,159,255)) {
            f.now+=100;f.notify(frameWithBattery(outOfRange,"001900"))
            assertEquals(DeviceState.READY,f.session.state)
            assertEquals(1900,f.seen.last().hundredthsGram)
            assertNull(f.seen.last().batteryPercent)
        }
        // Valid byte after out-of-range recovers battery immediately.
        f.now+=100;f.notify(frameWithBattery(137,"001950"))
        assertEquals(30,f.seen.last().batteryPercent)
        // Disconnect/reconnect resets debounce anchor cleanly.
        f.session.disconnect();f.boot()
        f.now+=100;f.notify(frameWithBattery(157,"002000"))
        assertEquals(100,f.seen.last().batteryPercent)
        f.now+=100;f.notify(frameWithBattery(156,"002010"))
        assertEquals(100,f.seen.last().batteryPercent) // Fresh anchor at 157 holds against 156.
    }
}
