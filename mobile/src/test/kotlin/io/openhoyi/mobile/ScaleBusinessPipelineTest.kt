package io.openhoyi.mobile

import io.openhoyi.protocol.*
import io.openhoyi.session.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Synthetic GATT only, but all observations originate from real protocol adapters and notifications. */
class ScaleBusinessPipelineTest {
    private fun hex(s:String)=s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun bookoo()=ByteArray(20).apply {
        this[0]=3;this[1]=11;this[6]=43;this[8]=7;this[9]=8;this[10]=43
        this[19]=take(19).fold(0) {a,b->a xor (b.toInt() and 255)}.toByte()
    }
    private fun felicita()=byteArrayOf(1,2,43)+"001800".toByteArray()+" g".toByteArray()+
        byteArrayOf(83,79,48,34,137.toByte(),13,10)
    private fun timemore(command:Int,vararg payload:Int)=byteArrayOf(0xA5.toByte(),0x5A,1,command.toByte(),0,payload.size.toByte())+
        payload.map(Int::toByte).toByteArray()+byteArrayOf(0,0)
    private class Driver:GattDriver {
        val operations=mutableListOf<Triple<Long,Long,GattOperation>>()
        var negotiatedMtu=23
        override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {
            if(operation is GattOperation.Connect) negotiatedMtu=23
            if(operation is GattOperation.Write) {
                val maxPayload=(negotiatedMtu-3).coerceAtLeast(20)
                if(operation.bytes.size>maxPayload) return false
            }
            operations+=Triple(generation,token,operation);return true
        }
        override fun close(generation:Long) {negotiatedMtu=23}
    }
    private class Fixture(val adapter:ScaleProtocolAdapter) {
        var now=100L
        val driver=Driver()
        var snapshot=MobileSnapshot()
        val session=DeviceSession(DeviceRole.BOOKOO,driver,{now},
            stateChanged={state->snapshot=snapshot.copy(scaleState=state,
                scaleObservation=snapshot.scaleObservation.takeIf {state==DeviceState.READY})},
            scaleAdapter=adapter,scaleObservation={sample->snapshot=snapshot.copy(scaleObservation=sample,
                scaleCapabilities=sample.capabilities)})
        fun complete(result:OperationResult=OperationResult.Success()) {
            val (g,t,op)=driver.operations.last()
            if(op is GattOperation.RequestMtu && result is OperationResult.Success && op.mtu>=23) {
                driver.negotiatedMtu=op.mtu
            }
            session.onComplete(g,t,result)
        }
        fun boot() {
            session.connect("AA:BB:CC:DD:EE:FF");complete()
            val notify=requireNotNull(adapter.notifyEndpoint)
            val write=adapter.writeEndpoint
            val common=write==notify
            val wnr=adapter.requiresWriteWithoutResponse
            val characteristics=(if(common)listOf(CharacteristicInfo(notify,true,wnr,true,false))
                else listOfNotNull(write?.let {CharacteristicInfo(it,!wnr,wnr,false,false)},
                    CharacteristicInfo(notify,false,false,true,false))) +
                adapter.preSubscribeReadEndpoints.map {
                    CharacteristicInfo(it,false,false,false,false,read=true)
                }
            complete(OperationResult.Success(characteristics))
            if(driver.operations.last().third is GattOperation.RequestMtu) complete()
            while(driver.operations.last().third is GattOperation.Read) {
                val ep=(driver.operations.last().third as GattOperation.Read).endpoint
                val bytes=when(ep) {
                    LumicurveScaleProtocolAdapter.modelEndpoint -> "CK850".toByteArray(Charsets.US_ASCII)
                    LumicurveScaleProtocolAdapter.firmwareEndpoint -> "053.24".toByteArray(Charsets.US_ASCII)
                    else -> byteArrayOf()
                }
                complete(OperationResult.Success(readBytes=bytes))
            }
            complete()
            val start=now
            for(command in adapter.initializationCommands) {
                now=start+command.delayMs;session.tick();complete()
            }
            assertEquals(DeviceState.SYNCHRONIZING,session.state)
        }
        fun notify(bytes:ByteArray) {session.onNotification(session.generation,requireNotNull(adapter.notifyEndpoint),bytes)}
        fun read():ScaleObservation=requireNotNull(snapshot.scaleObservation)
    }
    private fun read(adapter:ScaleProtocolAdapter):Fixture {
        val f=Fixture(adapter);f.boot()
        when(adapter) {
            BookooScaleProtocolAdapter,BookooUltraLegacyScaleProtocolAdapter -> f.notify(bookoo())
            FelicitaScaleProtocolAdapter,FelicitaReadOnlyScaleProtocolAdapter -> f.notify(felicita())
            DiFluidScaleProtocolAdapter,DiFluidTiScaleProtocolAdapter -> f.notify(hex("DFDF03000D000002F800000000000A27B000A9"))
            TimemoreDotScaleProtocolAdapter,TimemoreBasicLinkScaleProtocolAdapter,TimemoreEspScaleProtocolAdapter ->
                f.notify(timemore(6,0)+timemore(1,0,0,0,123,0,0,0,1,0))
            TimemoreLegacyReadOnlyScaleProtocolAdapter ->
                f.notify(byteArrayOf(0x10, 0, 0, 0, 0, 123, 0, 0, 0))
            AcaiaLegacyScaleProtocolAdapter,AcaiaPearlScaleProtocolAdapter -> {
                f.notify(hex("EFDD08035A02055A"));f.notify(hex("EFDD0C08053930000002004335"))
            }
            LumicurveScaleProtocolAdapter -> {
                // 16-byte FFF3 basic-mode gram frame: cmd=01 len=0E status=0000 sec=000C weight=106 (10.6g -> 1060)
                f.notify(hex("010E00000C006A000000000000000000"))
            }
            else -> error("Uncovered fixture ${adapter.id}")
        }
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(adapter.observationEvidence,f.read().evidence)
        return f
    }
    private val frame=ExtractionTelemetry(7,2,90,20,9200,10,0x40,0,ByteFrame(byteArrayOf()))
    @Test fun realNotificationsFeedGenericSnapshotGateSamplesHistoryAndCsv() {
        val adapters=listOf(BookooScaleProtocolAdapter,BookooUltraLegacyScaleProtocolAdapter,
            FelicitaScaleProtocolAdapter,FelicitaReadOnlyScaleProtocolAdapter,
            DiFluidScaleProtocolAdapter,DiFluidTiScaleProtocolAdapter,
            TimemoreDotScaleProtocolAdapter,TimemoreBasicLinkScaleProtocolAdapter,TimemoreEspScaleProtocolAdapter,
            AcaiaLegacyScaleProtocolAdapter,AcaiaPearlScaleProtocolAdapter,
            LumicurveScaleProtocolAdapter)
        for(adapter in adapters) {
            val f=read(adapter);val observation=f.read();val snapshot=f.snapshot
            assertSame(observation,ScaleBusinessReading.live(observation,snapshot.scaleState,f.now))
            val gate=ShotGate(DefaultStringResources::resolve,mockMode=false)
            val weighted=CurveCatalog.profiles[2]
            val idle=IdleTelemetry(0,0,0,0,0,0,0,0,ByteFrame(byteArrayOf()))
            val blocked=gate.startBlockMessage(weighted,DeviceState.READY,idle,f.now,snapshot.scaleState,
                observation,f.now,ExtractionState.IDLE,validated=true)?.resourceId
            assertEquals(adapter.id,if(observation.eligibleForTargetWeight)null else R.string.scale_control_unverified,blocked)
            val series=ShotSeries();series.begin("shot",f.now)
            ScaleBusinessReading.recordMachine(series,frame,f.now,observation,snapshot.scaleState)
            assertEquals(adapter.id,observation.hundredthsGram,series.points.single().weightHundredthsGram)
            for ((curve,slot) in listOf("factory-v3-001" to 1,"manual" to 6)) {
                var stored=""
                val history=ShotHistory(object:ShotHistory.Storage {
                    override fun read()=stored
                    override fun write(value:String){stored=value}
                },now={1000},newId={"$curve-${adapter.id}"})
                history.begin(curve,atMs=1000,slot=slot)
                history.transition(ExtractionState.ENDED_OBSERVED,null,
                    ScaleBusinessReading.terminalWeight(observation,snapshot.scaleState,f.now),atMs=2000)
                assertEquals(adapter.id,observation.hundredthsGram,history.entries.single().weightHundredthsGram)
                val output=ByteArrayOutputStream()
                ShotHistoryArchive.write(history.entries,{series.points},output)
                var csv="";var tsv=""
                ZipInputStream(ByteArrayInputStream(output.toByteArray())).use {zip->
                    while(true){val entry=zip.nextEntry?:break;val content=zip.readBytes().toString(Charsets.UTF_8)
                        if(entry.name=="history.csv")csv=content else if(entry.name.endsWith(".tsv"))tsv=content}
                }
                assertTrue(csv.contains(",${observation.hundredthsGram},"))
                assertTrue(tsv.contains("\t${observation.hundredthsGram}\t"))
            }
            f.session.disconnect()
            assertNull(ScaleBusinessReading.terminalWeight(f.snapshot.scaleObservation,f.snapshot.scaleState,f.now))
        }
    }
    @Test fun terminalWeightKeepsZeroAndNegativeButRejectsStaleDisconnectedAndInvalid() {
        val f=read(FelicitaReadOnlyScaleProtocolAdapter)
        val sample=f.read()
        for(value in listOf(0,-50_000))assertEquals(value,
            ScaleBusinessReading.terminalWeight(sample.copy(hundredthsGram=value),DeviceState.READY,f.now))
        assertNull(ScaleBusinessReading.terminalWeight(sample,DeviceState.READY,f.now+1501))
        assertNull(ScaleBusinessReading.terminalWeight(sample,DeviceState.DISCONNECTED,f.now))
        assertNull(ScaleBusinessReading.terminalWeight(sample.copy(hundredthsGram=600_001),DeviceState.READY,f.now))
    }

    @Test fun nonControlScalesFallbackToSafeVolumeStopWhileRecordingWeightAndQualifyingBeans() {
        val factory = FactoryCurve(
            id = "factory-v3-001",
            category = "dark",
            name = "Espresso深烘",
            tips = "",
            iconPath = "",
            flowMl = 70,
            weightTenthsGram = 360,
            weightCompensationTenthsGram = 0,
            preinfusionSeconds = 3,
            temperatureC = 92,
            pressureLogic = true,
            variableFlowLogic = false,
            segmentCount = 2,
            targets = listOf(20, 90, 0, 0),
            segmentFlowMl = listOf(50, 20, 0, 0),
            firstDurationSeconds = 5,
        )
        val item = CurveLibraryItem(factory.id, factory.name, "深烘", "", null, factoryCurve = factory)
        val idle = IdleTelemetry(9200, 12000, 0, 0, 0, 0, 0, 0, ByteFrame(byteArrayOf()))
        val gate = ShotGate(DefaultStringResources::resolve, mockMode = false)

        val adapters = listOf(
            BookooScaleProtocolAdapter,
            BookooUltraLegacyScaleProtocolAdapter,
            FelicitaScaleProtocolAdapter,
            FelicitaReadOnlyScaleProtocolAdapter,
            DiFluidScaleProtocolAdapter,
            DiFluidTiScaleProtocolAdapter,
            TimemoreDotScaleProtocolAdapter,
            TimemoreBasicLinkScaleProtocolAdapter,
            TimemoreEspScaleProtocolAdapter,
            TimemoreLegacyReadOnlyScaleProtocolAdapter,
            AcaiaLegacyScaleProtocolAdapter,
            AcaiaPearlScaleProtocolAdapter,
            LumicurveScaleProtocolAdapter,
        )
        for (adapter in adapters) {
            val f = read(adapter)
            val observation = f.read()
            val controlActive = MissingScaleFallback.weightControlActive(
                f.snapshot.scaleState, observation, mockMode = false,
            )
            assertTrue(adapter.id, controlActive)

            val resolved = FactoryCurveAdapter.profile(factory, scaleConnected = controlActive, slot = 7)
            val blocked = gate.startBlockMessage(
                resolved, DeviceState.READY, idle, f.now, f.snapshot.scaleState,
                observation, f.now, ExtractionState.IDLE, validated = true,
            )
            assertNull(adapter.id, blocked)

            val warning = MissingScaleFallback.warningFor(
                item, resolved, f.snapshot.scaleState, scaleWeightControlActive = controlActive,
            )
            assertEquals(adapter.id, 3600, resolved.targetHundredthsGram)
            assertEquals(adapter.id, 144, resolved.parameters.maximumWaterMl)
            assertNull(adapter.id, warning)

            val notice = MissingScaleFallback.softwareTareNoticeFor(
                f.snapshot.scaleState, adapter.capabilities, mockMode = false,
            )
            val expectedNotice = when {
                !adapter.readOnlyTransport -> null
                adapter.capabilities.unitVerified -> MissingScaleFallback.SoftwareTareNotice.VERIFIED_UNIT
                else -> MissingScaleFallback.SoftwareTareNotice.UNVERIFIED_UNIT
            }
            assertEquals(adapter.id, expectedNotice, notice)
        }

        // Verify a synthetic non-control observation (e.g. offline/no-tare) still cleanly falls back to safe water volume stop.
        val offlineObs = ScaleObservation(1000, 5000L, ScaleCapabilities(), ScaleEvidence.OFFLINE_CANDIDATE, raw = ByteFrame(byteArrayOf()))
        assertFalse(MissingScaleFallback.weightControlActive(DeviceState.READY, offlineObs, mockMode = false))
        val fallbackResolved = FactoryCurveAdapter.profile(factory, scaleConnected = false, slot = 7)
        assertEquals(0, fallbackResolved.targetHundredthsGram)
        assertEquals(70, fallbackResolved.parameters.maximumWaterMl)
        assertEquals(
            MissingScaleFallback.Warning(3600, 70, MissingScaleFallback.Reason.SCALE_NO_WEIGHT_CONTROL),
            MissingScaleFallback.warningFor(item, fallbackResolved, DeviceState.READY, scaleWeightControlActive = false),
        )
        var stops = 0
        var starts = 0
        var tares = 0
        var now = 5000L
        val coffee = object : CoffeeControl {
            override val ready = true
            override fun prepareStart(parameters: StartParameters) = true
            override fun startConditionsValid(parameters: StartParameters) = true
            override fun start(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                starts++; done(OperationResult.Success())
            }
            override fun stop(done: (OperationResult) -> Unit) { stops++; done(OperationResult.Success()) }
        }
        val scale = object : ScaleControl {
            override val ready = true
            override val startAllowed = true
            override val capabilities = ScaleCapabilities()
            override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                tares++; done(OperationResult.Success())
            }
        }
        val controller = ExtractionController(coffee, scale, { now })
        assertTrue(controller.start(fallbackResolved.parameters, fallbackResolved.targetHundredthsGram, fallbackResolved.compensationHundredthsGram))
        assertEquals(ExtractionState.RUNNING, controller.state)
        assertEquals(1, starts)
        assertEquals(0, tares)
        now += 8_000L
        controller.weight(offlineObs.copy(hundredthsGram = 5000, receivedAtMs = now))
        assertEquals(0, stops)
        assertEquals(ExtractionState.RUNNING, controller.state)

        // Live weight & completion weight still record normally and qualify for bean settlement.
        val series = ShotSeries()
        val readout = ExtractionScaleReadout()
        val origin = ExtractionScaleReadout.ScaleOrigin(1L, 0L)
        val shotStart = 5000L
        series.begin("shot-fallback", shotStart, factory.id, slot = 7)
        readout.begin("shot-fallback", fallbackResolved.targetHundredthsGram)

        val f1 = ExtractionTelemetry(7, 1, 90, 20, 9200, 10, 0x40, 0, ByteFrame(byteArrayOf()))
        val s1 = offlineObs.copy(hundredthsGram = 1000, receivedAtMs = shotStart + 1_000L)
        readout.observeFrame(f1, shotStart + 1_000L, shotStart + 1_000L, true, s1, DeviceState.READY, origin)
        ScaleBusinessReading.recordMachine(series, f1, shotStart + 1_000L, s1, DeviceState.READY, null, 1L)

        val f2 = ExtractionTelemetry(7, 12, 90, 20, 9200, 50, 0x40, 0, ByteFrame(byteArrayOf()))
        val s2 = offlineObs.copy(hundredthsGram = 4600, receivedAtMs = shotStart + 12_000L)
        readout.observeFrame(f2, shotStart + 12_000L, shotStart + 12_000L, true, s2, DeviceState.READY, origin)
        ScaleBusinessReading.recordMachine(series, f2, shotStart + 12_000L, s2, DeviceState.READY, null, 1L)

        readout.observeFrame(idle, shotStart + 13_000L, shotStart + 13_000L, true, s2, DeviceState.READY, origin)
        readout.finish(observedEnd = true)
        val (_, points) = requireNotNull(series.finish(observedEnd = true))
        val completion = requireNotNull(readout.completionWeight("shot-fallback"))
        assertEquals(3600, completion.hundredthsGram)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, completion.source)

        val classification = RealExtractionClassifier.classify(
            RealExtractionClassifier.Input(
                status = ShotHistory.Status.ENDED,
                source = RealExtractionClassifier.Source.APP_CURVE,
                curveId = factory.id,
                observedRunning = true,
                observedMachineElapsedSeconds = 12,
                points = points,
                completionWeight = completion,
            ),
        )
        assertTrue(classification.isRealExtraction)
        assertEquals(RealExtractionClassifier.Reason.QUALIFIED, classification.reason)
        assertEquals(3600, classification.netBeverageHundredthsGram)
    }
}
