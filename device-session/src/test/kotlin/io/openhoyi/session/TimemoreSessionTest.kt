package io.openhoyi.session

import io.openhoyi.protocol.*
import org.junit.Assert.*
import org.junit.Test

class TimemoreSessionTest {
    // Reserved CRC=0000 is existing compatibility interpretation, not hardware evidence.
    private fun notify(command:Int,vararg payload:Int)=byteArrayOf(0xA5.toByte(),0x5A,1,command.toByte(),0,payload.size.toByte())+
        payload.map(Int::toByte).toByteArray()+byteArrayOf(0,0)
    private fun unit(value:Int=0)=notify(6,value)
    private fun weight(tenths:Int=0)=notify(1,tenths ushr 24,tenths ushr 16,tenths ushr 8,tenths,0,0,0,1,0)
    private fun ack(success:Boolean,command:Int=0x0D):ByteArray {
        val body=byteArrayOf(0xA5.toByte(),0x5A,3,command.toByte(),0,1,if(success)1 else 0)
        var crc=0xFFFF
        for(byte in body)for(bit in 0..7) {
            val feedback=(crc xor (byte.toInt() ushr bit)) and 1
            crc=(crc ushr 1) xor if(feedback==1)0xA001 else 0
        }
        return body+byteArrayOf((crc ushr 8).toByte(),crc.toByte())
    }
    private class Driver:GattDriver {
        val operations=mutableListOf<Triple<Long,Long,GattOperation>>()
        override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {operations+=Triple(generation,token,operation);return true}
        override fun close(generation:Long) {}
    }
    private inner class Fixture(val adapter:ScaleProtocolAdapter=TimemoreDotScaleProtocolAdapter, onState:(DeviceState)->Unit={}) {
        var now=0L
        val driver=Driver()
        val samples=mutableListOf<ScaleObservation>()
        val diagnostics=mutableListOf<String>()
        var observed:((ScaleObservation)->Unit)?=null
        val session=DeviceSession(DeviceRole.BOOKOO,driver,{now},stateChanged=onState,diagnostic={diagnostics+=it},scaleObservation={samples+=it;observed?.invoke(it)},scaleAdapter=adapter)
        val endpoint get()=adapter.notifyEndpoint!!
        fun complete(result:OperationResult=OperationResult.Success()) {val(g,t,_)=driver.operations.last();session.onComplete(g,t,result)}
        fun start(wnr:Boolean=true,notify:Boolean=true) {
            session.connect("scale");complete()
            val characteristics=mutableListOf(CharacteristicInfo(endpoint,false,false,notify,!notify))
            adapter.writeEndpoint?.let {characteristics+=CharacteristicInfo(it,true,wnr,false,false)}
            complete(OperationResult.Success(characteristics))
            if(session.state==DeviceState.FAILED)return
            complete() // subscription
            for(command in adapter.initializationCommands) {now+=command.delayMs;session.tick();complete()}
        }
        fun receive(bytes:ByteArray)=session.onNotification(session.generation,endpoint,bytes)
        fun ready() {start();receive(unit()+weight());assertEquals(DeviceState.READY,session.state)}
        fun writes()=driver.operations.mapNotNull {it.third as? GattOperation.Write}
    }
    @Test fun ambiguousRestartRevokesUnitsAndCannotConfirmPendingTare() {
        val tracker=StandaloneTare(clock={0L})
        val f=Fixture(onState={ if(it!=DeviceState.READY)tracker.disconnected() });f.ready()
        var serial=0L
        f.observed={tracker.sample(++serial,it.hundredthsGram)}
        val token=tracker.begin()!!
        f.session.tare({true}) {tracker.written(token,it,serial)}
        f.complete()
        val zero=byteArrayOf(0xA5.toByte(),0x5A,1,1,0,9,0,0,0,0,0,0,0,0,0,0xF3.toByte(),0x50)
        f.receive(zero.copyOf(7));f.receive(zero.copyOf(7))
        assertEquals(1,f.samples.size)
        f.receive(zero.copyOfRange(7,zero.size))
        f.receive(ack(true));f.receive(weight())
        assertEquals(1,f.samples.size)
        assertEquals(StandaloneTare.State.UNKNOWN,tracker.state)
        f.receive(unit()+weight())
        assertEquals(2,f.samples.size)
        assertEquals(StandaloneTare.State.UNKNOWN,tracker.state)
        assertEquals(4,f.writes().size)
    }
    @Test fun allDocumentedModelsRequireReadbackAndExactGattProperties() {
        for(adapter in listOf(TimemoreDotScaleProtocolAdapter,TimemoreBasicLinkScaleProtocolAdapter)) {
            val f=Fixture(adapter);f.start()
            assertEquals(listOf(TimemoreCodec.setGrams().frame,TimemoreCodec.readUnit().frame,TimemoreCodec.readBattery().frame),
                f.writes().map {ByteFrame(it.bytes)})
            assertTrue(f.writes().all {!it.withResponse})
            f.receive(weight(123));assertTrue(f.samples.isEmpty())
            assertEquals(listOf("scale decode: Unknown"),f.diagnostics)
            f.receive(ack(true,6)+weight());assertTrue(f.samples.isEmpty()) // Write ACK is not unit readback.
            f.receive(unit(1)+weight());assertTrue(f.samples.isEmpty()) // oz cannot authorize grams.
            f.receive(unit()+weight(-123));assertEquals(-1230,f.samples.single().hundredthsGram)
            assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT,f.samples.single().evidence)
            assertFalse(f.samples.single().eligibleForControl);assertTrue(adapter.capabilities.automaticTare)
            val unsupported=Fixture(adapter);unsupported.start(wnr=false);assertEquals(DeviceState.FAILED,unsupported.session.state)
            val indicateOnly=Fixture(adapter);indicateOnly.start(notify=false);assertEquals(DeviceState.FAILED,indicateOnly.session.state)
        }
    }
    @Test fun espAcceptsRealHardwareWeightWithoutUnitReadbackAndAllowsBondingSubscribeWindow() {
        val adapter=TimemoreEspScaleProtocolAdapter
        val f=Fixture(adapter)
        f.session.connect("scale");f.complete()
        f.complete(OperationResult.Success(listOf(
            CharacteristicInfo(f.endpoint,false,false,true,false),
            CharacteristicInfo(adapter.writeEndpoint!!,false,true,false,false),
        )))
        assertEquals(DeviceState.SUBSCRIBING,f.session.state)
        // First-time BLE bonding takes >5s while user confirms Android pairing prompt; must not time out at 5s.
        f.now+=20_000;f.session.tick()
        assertEquals(DeviceState.SUBSCRIBING,f.session.state)
        f.complete() // subscription succeeds once bonded
        assertEquals(DeviceState.INITIALIZING,f.session.state)
        assertTrue(f.writes().isEmpty()) // waits 500ms after subscribe before querying battery
        f.now+=500;f.session.tick();f.complete()
        assertEquals(listOf(TimemoreCodec.readBattery().frame),f.writes().map {ByteFrame(it.bytes)})
        assertTrue(f.writes().all {!it.withResponse})
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        // Real BM-ESP frame from dev-252 diagnostic log: -1.7g, valid CRC 0x9343, no 0x06 response ever arrives.
        val capturedWeight="A55A01010009FFFFFFEF00000000009343".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        f.receive(capturedWeight)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(-170,f.samples.single().hundredthsGram)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT,f.samples.single().evidence)
        assertFalse(f.samples.single().eligibleForControl);assertTrue(f.samples.single().eligibleForTargetWeight)
        assertTrue(adapter.capabilities.automaticTare);assertTrue(adapter.capabilities.supportsTargetWeight)
        // Battery readback attaches cleanly without disturbing READY.
        f.receive(notify(5,0,85))
        f.receive(weight(100))
        assertEquals(85,f.samples.last().batteryPercent)
        // Explicit oz notification still revokes grams immediately.
        f.receive(unit(1));assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.receive(weight(100));assertEquals(2,f.samples.size)
        f.receive(unit(0)+weight(100));assertEquals(DeviceState.READY,f.session.state);assertEquals(3,f.samples.size)
        // Subscribe still times out cleanly at 35s if bonding never finishes.
        val timeout=Fixture(adapter)
        timeout.session.connect("scale");timeout.complete()
        timeout.complete(OperationResult.Success(listOf(
            CharacteristicInfo(timeout.endpoint,false,false,true,false),
            CharacteristicInfo(adapter.writeEndpoint!!,false,true,false,false),
        )))
        timeout.now+=35_000;timeout.session.tick()
        assertEquals(DeviceState.FAILED,timeout.session.state)
        val unsupported=Fixture(adapter);unsupported.start(wnr=false);assertEquals(DeviceState.FAILED,unsupported.session.state)
        val indicateOnly=Fixture(adapter);indicateOnly.start(notify=false);assertEquals(DeviceState.FAILED,indicateOnly.session.state)
    }
    @Test fun unitRevocationAndReconnectDiscardBufferedAuthorization() {
        val f=Fixture();f.ready();val old=f.session.generation
        f.receive(unit(1));assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.receive(weight());assertEquals(1,f.samples.size)
        f.receive(unit()+weight());assertEquals(DeviceState.READY,f.session.state)
        val partial=unit();f.receive(partial.copyOfRange(0,4));f.session.disconnect();f.start()
        f.session.onNotification(old,f.endpoint,unit()+weight())
        f.receive(partial.copyOfRange(4,partial.size)+weight());assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertEquals(2,f.samples.size)
        f.receive(unit()+weight());assertEquals(DeviceState.READY,f.session.state)
    }
    @Test fun malformedUnitRevokesGramsAndConflictingTareAckCannotConfirmZero() {
        val f=Fixture();f.ready()
        f.receive(weight()+unit(2))
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.receive(weight());assertEquals(1,f.samples.size)
        f.receive(unit()+weight());assertEquals(DeviceState.READY,f.session.state)
        val results=mutableListOf<OperationResult>()
        f.session.tare({true}) {results+=it};f.complete()
        f.receive(ack(true)+ack(false)+weight())
        assertTrue(results.single() is OperationResult.Failed)
    }
    @Test fun tareNeedsGattAndAckThenSubsequentZeroAndDoesNotReplayPreAckWeight() {
        val f=Fixture();f.ready()
        val tracker=StandaloneTare(clock={f.now});var serial=0L
        f.observed={tracker.sample(++serial,it.hundredthsGram)}
        val token=tracker.begin()!!
        f.session.tare({true}) {tracker.written(token,it,serial)}
        f.receive(weight()+ack(true)) // Early ACK; earlier weight cannot confirm it.
        assertEquals(StandaloneTare.State.WRITING,tracker.state)
        f.complete();assertEquals(StandaloneTare.State.WAITING_ZERO,tracker.state)
        f.receive(weight());assertEquals(StandaloneTare.State.CONFIRMED,tracker.state)
        assertEquals(4,f.writes().size) // Three init commands (setGrams, readUnit, readBattery) plus one explicit tare only.
    }
    @Test fun negativeAckTimeoutAndDisconnectNeverConfirmTare() {
        val f=Fixture();f.ready();val results=mutableListOf<OperationResult>()
        f.session.tare({true}) {results+=it};f.receive(ack(false)+weight());assertTrue(results.isEmpty())
        f.complete();assertTrue(results.single() is OperationResult.Failed)
        results.clear();f.session.tare({true}) {results+=it};f.complete();f.receive(weight())
        f.now+=5000;f.session.tick();assertTrue(results.single() is OperationResult.Unknown)
        results.clear();f.session.tare({true}) {results+=it};f.session.disconnect()
        assertTrue(results.single() is OperationResult.Unknown)
        assertEquals(6,f.writes().size)
    }
    @Test fun lateAckOrGattCallbackBeforeTickCannotClearUnknownTare() {
        for(gattCompleted in listOf(false,true)) {
            val f=Fixture();f.ready()
            val tracker=StandaloneTare(clock={f.now});var serial=0L
            f.observed={tracker.sample(++serial,it.hundredthsGram)}
            val token=tracker.begin()!!
            f.session.tare({true}) {tracker.written(token,it,serial)}
            if(gattCompleted)f.complete() else f.receive(ack(true))
            f.now+=5000 // No tick: the callback itself must enforce the acknowledgement deadline.
            if(gattCompleted)f.receive(ack(true)+weight()) else f.complete()
            assertEquals(StandaloneTare.State.UNKNOWN,tracker.state)
            f.receive(weight());assertEquals(StandaloneTare.State.UNKNOWN,tracker.state)
        }
    }
    @Test fun strictAllowlistAndLegacyReadOnlyRemainSeparate() {
        val adapter=TimemoreDotScaleProtocolAdapter
        fun permits(operation:GattOperation.Write,target:ScaleProtocolAdapter=adapter)=OutboundWritePolicy.permits(DeviceRole.BOOKOO,operation,target)
        assertTrue(permits(GattOperation.Write(adapter.writeEndpoint!!,TimemoreCodec.readBattery().frame.toByteArray(),false)))
        assertFalse(permits(GattOperation.Write(adapter.writeEndpoint!!,TimemoreCodec.readBattery().frame.toByteArray(),true)))
        assertTrue(permits(GattOperation.Write(TimemoreBasicLinkScaleProtocolAdapter.writeEndpoint!!,
            TimemoreCodec.readBattery().frame.toByteArray(),false),TimemoreBasicLinkScaleProtocolAdapter))
        assertTrue(permits(GattOperation.Write(adapter.writeEndpoint!!,TimemoreCodec.tare().frame.toByteArray(),false)))
        assertFalse(permits(GattOperation.Write(adapter.writeEndpoint!!,TimemoreCodec.tare().frame.toByteArray(),true)))
        assertFalse(permits(GattOperation.Write(KnownGatt.bookooWrite,TimemoreCodec.tare().frame.toByteArray(),false)))
        assertFalse(permits(GattOperation.Write(adapter.writeEndpoint!!,TimemoreCodec.tareEspro().frame.toByteArray(),false)))
        val esp=TimemoreEspScaleProtocolAdapter
        assertTrue(permits(GattOperation.Write(esp.writeEndpoint!!,TimemoreCodec.readBattery().frame.toByteArray(),false),esp))
        assertTrue(permits(GattOperation.Write(esp.writeEndpoint!!,TimemoreCodec.tareEspro().frame.toByteArray(),false),esp))
        assertFalse(permits(GattOperation.Write(esp.writeEndpoint!!,TimemoreCodec.tareEspro().frame.toByteArray(),true),esp))
        assertFalse(permits(GattOperation.Write(esp.writeEndpoint!!,TimemoreCodec.tare().frame.toByteArray(),false),esp))
        assertFalse(permits(GattOperation.Write(esp.writeEndpoint!!,TimemoreCodec.setGrams().frame.toByteArray(),false),esp))
        val espSession=Fixture(esp);espSession.start();espSession.receive(weight());assertEquals(DeviceState.READY,espSession.session.state)
        val tracker=StandaloneTare(clock={espSession.now});var serial=0L
        espSession.observed={tracker.sample(++serial,it.hundredthsGram)}
        val token=tracker.begin()!!
        espSession.session.tare({true}) {tracker.written(token,it,serial)}
        assertEquals(TimemoreCodec.tareEspro().frame,ByteFrame(espSession.writes().last().bytes))
        espSession.complete();espSession.receive(ack(true));espSession.receive(weight())
        assertEquals(StandaloneTare.State.CONFIRMED,tracker.state)
        val f=Fixture(TimemoreLegacyReadOnlyScaleProtocolAdapter);f.start()
        f.receive(byteArrayOf(0x10,20,0,0,0,30,0,0,0))
        assertEquals(DeviceState.READY,f.session.state);assertTrue(f.writes().isEmpty())
        assertEquals(300,f.samples.single().hundredthsGram);assertEquals(200,f.samples.single().secondaryHundredthsGram)
        var result:OperationResult?=null;f.session.tare({true}) {result=it}
        assertTrue(result is OperationResult.Failed);assertTrue(f.writes().isEmpty())
    }
    @Test fun espTargetWeightExtractionRunsPreflightTareAckZeroAndTargetStopWithoutAutoTare() {
        val adapter=TimemoreEspScaleProtocolAdapter
        var now=100L;var sampleSerial=0L
        val driver=Driver()
        val coffee=object:CoffeeControl {
            override var ready=true
            var starts=0;var stops=0
            override fun prepareStart(parameters:StartParameters)=ready
            override fun startConditionsValid(parameters:StartParameters)=ready
            override fun start(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
                if(beforeDispatch()){starts++;done(OperationResult.Success())} else done(OperationResult.Cancelled("guard"))
            }
            override fun stop(done:(OperationResult)->Unit){stops++;done(OperationResult.Success())}
        }
        val tare=StandaloneTare(clock={now})
        lateinit var controller:ExtractionController
        val session=DeviceSession(DeviceRole.BOOKOO,driver,{now},stateChanged={
            if(it!=DeviceState.READY){tare.disconnected();controller.scaleDisconnected()}
        },scaleAdapter=adapter,scaleObservation={
            tare.sample(++sampleSerial,it.hundredthsGram)
            controller.weight(it)
        })
        val scaleControl=ScaleSessionControl(session,tare){sampleSerial}
        controller=ExtractionController(coffee,DynamicScaleControl({scaleControl},{tare.unresolved}),{now},{sampleSerial})
        fun complete(result:OperationResult=OperationResult.Success()) {val(g,t,_)=driver.operations.last();session.onComplete(g,t,result)}
        session.connect("bm-esp");complete()
        complete(OperationResult.Success(listOf(
            CharacteristicInfo(adapter.notifyEndpoint!!,false,false,true,false),
            CharacteristicInfo(adapter.writeEndpoint!!,false,true,false,false),
        )))
        complete()
        now+=500;session.tick();complete()
        session.onNotification(session.generation,adapter.notifyEndpoint!!,weight(2129))
        assertEquals(DeviceState.READY,session.state)
        val params=StartParameters(true,true,3,7,92,136,false,0,20,35,18,0,150,5,400,130,0)
        assertTrue(controller.start(params,3600,0))
        assertEquals(0,coffee.starts)
        val tareWrite=driver.operations.last().third as GattOperation.Write
        assertEquals(TimemoreCodec.tareEspro().frame,ByteFrame(tareWrite.bytes))
        assertFalse(tareWrite.withResponse)
        complete() // WNR write completed; still waiting for 0x0D ACK and post-ACK zero.
        assertEquals(0,coffee.starts)
        session.onNotification(session.generation,adapter.notifyEndpoint!!,ack(true,0x0D))
        assertEquals(0,coffee.starts)
        now+=100
        session.onNotification(session.generation,adapter.notifyEndpoint!!,weight(0))
        assertEquals(1,coffee.starts)
        assertEquals(ExtractionState.RUNNING,controller.state)
        // Before 7s guard, target weight does not stop.
        now+=6500
        session.onNotification(session.generation,adapter.notifyEndpoint!!,weight(370))
        assertEquals(0,coffee.stops)
        // After 7s guard, target weight stops extraction cleanly.
        now+=1000
        session.onNotification(session.generation,adapter.notifyEndpoint!!,weight(370))
        assertEquals(1,coffee.stops)
        assertEquals(ExtractionState.STOP_REQUESTED,controller.state)
    }
    @Test fun batteryBoundariesInvalidFramesAndReconnectClearStaleReading() {
        for (adapter in listOf(TimemoreDotScaleProtocolAdapter, TimemoreBasicLinkScaleProtocolAdapter, TimemoreEspScaleProtocolAdapter)) {
            val f = Fixture(adapter)
            f.start()
            val readyPrefix = if (adapter === TimemoreEspScaleProtocolAdapter) byteArrayOf() else unit()
            f.receive(readyPrefix + weight(100))
            assertEquals(DeviceState.READY, f.session.state)
            assertNull(f.samples.last().batteryPercent)

            for (pct in listOf(0, 1, 20, 21, 82, 100)) {
                f.receive(notify(5, 0, pct))
                f.receive(weight(100))
                assertEquals(pct, f.samples.last().batteryPercent)
            }

            // Out-of-range battery (>100) must clear stale cached battery instead of retaining 100%.
            f.receive(notify(5, 0, 101))
            f.receive(readyPrefix + weight(120))
            assertEquals(DeviceState.READY, f.session.state)
            assertNull(f.samples.last().batteryPercent)

            // Re-establish valid battery, then disconnect/reconnect and verify stale battery does not leak.
            f.receive(notify(5, 0, 82))
            f.receive(weight(130))
            assertEquals(82, f.samples.last().batteryPercent)
            f.session.disconnect()
            f.start()
            f.receive(readyPrefix + weight(140))
            assertEquals(DeviceState.READY, f.session.state)
            assertNull(f.samples.last().batteryPercent)
        }
    }
}
