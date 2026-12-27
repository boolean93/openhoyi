package io.openhoyi.bluetooth

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.AcaiaCodec
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.*
import org.junit.Assert.*
import org.junit.Test

/** Real classifier/registry/session/decoder path with a simulated GATT boundary, not device acceptance. */
class LunarConnectionPathTest {
    private fun hex(value:String)=value.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
    private val grams=hex("EFDD08035A02055A")
    private val weight=hex("EFDD0C08053930000002004335")
    private val weightAndTimer=hex("EFDD0C0C05E80000000100070005030108")
    private val notify=Endpoint("49535343-fe7d-4ae5-8fa9-9fafd205e455","49535343-1e4d-4bd9-ba61-23c647249616")
    private val write=Endpoint(notify.service,"49535343-8841-43f4-a8d4-ecbe34729bb3")

    private inner class Fixture {
        var now=0L
        val observations=mutableListOf<ScaleObservation>()
        val operations=mutableListOf<Triple<Long,Long,GattOperation>>()
        val writeTimes=mutableListOf<Long>()
        val closed=mutableListOf<Long>()
        private var completed=0
        private var negotiatedMtu=23
        private val driver=object:GattDriver {
            override fun execute(generation:Long,token:Long,operation:GattOperation):Boolean {
                if(operation is GattOperation.Connect) negotiatedMtu=23
                if(operation is GattOperation.Write) {
                    val maxPayload=(negotiatedMtu-3).coerceAtLeast(20)
                    if(operation.bytes.size>maxPayload) return false
                    writeTimes+=now
                }
                operations+=Triple(generation,token,operation)
                return true
            }
            override fun close(generation:Long) {negotiatedMtu=23;closed+=generation}
        }
        // Use the live advertisement rather than a stale generic cached name, as ScanCoordinator does.
        private val name=ScaleAdvertisementClassifier.discoveryName("ACAIA","LUNAR 123456")
        private val protocolId=requireNotNull(ScaleAdvertisementClassifier.protocolId(name))
        val adapter=requireNotNull(ScaleSelectionPolicy.adapter(protocolId))
        val session=DeviceSession(DeviceRole.BOOKOO,driver,{now},scaleAdapter=adapter,
            scaleObservation={observations+=it})

        private fun complete(result:OperationResult=OperationResult.Success()) {
            assertTrue("No queued GATT operation to complete",completed<operations.size)
            val (generation,token,op)=operations[completed++]
            if(op is GattOperation.RequestMtu && result is OperationResult.Success && op.mtu>=23) {
                negotiatedMtu=op.mtu
            }
            session.onComplete(generation,token,result)
        }
        fun boot(mtuResult:OperationResult=OperationResult.Success(), writeWithoutResponse:Boolean=true) {
            assertEquals("LUNAR 123456",name)
            assertSame(AcaiaPearlScaleProtocolAdapter,adapter)
            session.connect("AA:BB:CC:DD:EE:FF")
            assertTrue(operations.last().third is GattOperation.Connect)
            complete()
            assertEquals(GattOperation.Discover,operations.last().third)
            complete(OperationResult.Success(listOf(
                CharacteristicInfo(write,true,writeWithoutResponse,false,false),
                CharacteristicInfo(notify,true,false,true,false))))
            assertEquals(GattOperation.RequestMtu(247),operations.last().third)
            complete(mtuResult)
            val subscription=operations.last().third as GattOperation.Subscribe
            assertEquals(notify,subscription.endpoint)
            assertFalse(subscription.indication)
            complete()
            assertEquals(DeviceState.INITIALIZING,session.state)
            advanceTo(1800)
            assertEquals(DeviceState.SYNCHRONIZING,session.state)
            assertEquals(listOf(300L,600L,1500L,1800L),writeTimes)
            assertEquals(listOf(
                "EFDD0B3031323334353637383930313233349A6D",
                "EFDD0C0900010102020503041506",
                "EFDD0B2D2D2D2D2D2D2D2D2D2D2D2D2D2D2D683B",
                "EFDD0C0900010102020503041506"),writes().map {ByteFrame(it.bytes).hex()})
            assertTrue(writes().all {it.endpoint==write})
            assertTrue(writes().all {it.withResponse==!writeWithoutResponse})
        }
        /** Run the production tick/queue and GATT callbacks, not a separate timing model. */
        fun advanceTo(target:Long) {
            require(target>=now)
            while(now<target) {
                now=minOf(now+100,target)
                session.tick()
                while(completed<operations.size) {
                    assertTrue("Only initialization/heartbeat writes expected",operations[completed].third is GattOperation.Write)
                    complete()
                }
            }
        }
        fun notify(bytes:ByteArray) {session.onNotification(session.generation,notify,bytes)}
        fun writes()=operations.mapNotNull {it.third as? GattOperation.Write}
    }

    @Test fun lunarApHasFullSynchronizationWindowAfterInitializationAndNeedsStatusPlusWeight() {
        val f=Fixture();f.boot()
        f.notify(grams)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertTrue(f.observations.isEmpty())
        f.advanceTo(6_799) // 4,999ms after the final AP initialization callback.
        f.notify(weight)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(12345,f.observations.single().hundredthsGram)
        assertEquals(6_799L,f.observations.single().receivedAtMs)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT,f.observations.single().evidence)
        assertFalse(f.observations.single().eligibleForControl)
        assertTrue(f.observations.single().eligibleForTargetWeight)
        assertTrue(f.observations.single().capabilities.automaticTare)
        assertTrue(f.observations.single().capabilities.protocolSupportedWeightControl)
    }

    @Test fun lunarApWeightWithoutStatusCannotBecomeReadyAndFailsAtSynchronizationDeadline() {
        val f=Fixture();f.boot()
        f.notify(weightAndTimer)
        f.notify(weight)
        f.advanceTo(6_799);f.notify(weight)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        assertTrue(f.observations.isEmpty())
        f.advanceTo(6_800)
        assertEquals(DeviceState.FAILED,f.session.state)
        assertTrue(f.closed.isNotEmpty())
        assertTrue(f.observations.isEmpty())
        assertEquals(6,f.writes().size) // Four init writes, one bounded 0x06 status query, and one heartbeat.
        assertEquals("EFDD06" + "00".repeat(16) + "0000",ByteFrame(f.writes()[4].bytes).hex())
        assertEquals("EFDD0002000200",ByteFrame(f.writes().last().bytes).hex())
    }

    @Test fun pearlSMtuFailureFallsThroughAndUsesWriteWithoutResponse() {
        assertEquals(AcaiaPearlScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("PEARLS57D548"))
        assertEquals(AcaiaPearlScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("CINCO1234"))
        assertEquals(AcaiaPearlScaleProtocolAdapter.id,ScaleAdvertisementClassifier.protocolId("ACAIAS-P001"))
        val f=Fixture()
        f.boot(mtuResult=OperationResult.Failed("MTU request timeout"), writeWithoutResponse=true)
        f.notify(grams)
        f.notify(weight)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(12345,f.observations.single().hundredthsGram)
    }

    @Test fun pearlSRealCaptureGramsBecomesReadyAndOuncesRevokesTrust() {
        val info = hex("efdd0707035c01000801640c")
        val statusGrams = hex("efdd081f600002010200000101010001000001000000020200033c002c01840301012d55")
        val statusOunces = hex("efdd081f600005010200000101010001000001000000020200033c002c01840301012d58")
        val zeroWeight = hex("efdd0c08050000000001000905")
        val f = Fixture()
        f.boot()
        // Unsolicited 0x07 INFO + real 36-byte grams status + fragmented 1B+6B+6B weight frame.
        f.notify(info + info)
        f.notify(statusGrams.copyOf(10))
        f.notify(statusGrams.copyOfRange(10, statusGrams.size))
        f.notify(zeroWeight.copyOf(1))
        f.notify(zeroWeight.copyOfRange(1, 7))
        f.notify(zeroWeight.copyOfRange(7, zeroWeight.size))
        assertEquals(DeviceState.READY, f.session.state)
        assertEquals(0, f.observations.single().hundredthsGram)
        // Switching to ounces revokes gram trust, surfaces "oz" hint, and blocks oz weight readings.
        f.notify(statusOunces)
        assertEquals(DeviceState.SYNCHRONIZING, f.session.state)
        assertEquals("oz", f.session.scaleNonGramUnit)
        f.notify(hex("efdd0c08050000000003000b05"))
        assertEquals(1, f.observations.size)
        assertEquals(DeviceState.SYNCHRONIZING, f.session.state)
        assertEquals("oz", f.session.scaleNonGramUnit)
    }

    @Test fun lunarApFragmentsWorkAndBadFrameRequiresFreshGramStatusToRecover() {
        val f=Fixture();f.boot()
        f.notify(grams.copyOfRange(0,4))
        f.notify(grams.copyOfRange(4,grams.size)+weight.copyOfRange(0,7))
        assertTrue(f.observations.isEmpty())
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.notify(weight.copyOfRange(7,weight.size))
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(1,f.observations.size)
        f.notify(weight.copyOf().apply {this[lastIndex]=0})
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.notify(weight)
        assertEquals(1,f.observations.size)
        assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
        f.notify(grams.copyOfRange(0,5))
        f.notify(grams.copyOfRange(5,grams.size)+weight)
        assertEquals(DeviceState.READY,f.session.state)
        assertEquals(listOf(12345,12345),f.observations.map {it.hundredthsGram})
    }

    @Test fun lunarApCombinedWeightAndTimerMustReadWeightWithoutRevokingGramStatus() {
        val f=Fixture();f.boot();f.notify(grams)
        // Length 12: normal six-byte weight (232 / 10 = 23.2g), followed by a timer event.
        // Checksums independently sum alternating payload bytes to 0x01 / 0x08.
        val combined=weightAndTimer
        f.notify(combined)
        val afterCombined=f.session.state
        val combinedReadings=f.observations.map {it.hundredthsGram}
        f.notify(weight)
        val afterNormalWeight=f.session.state
        val normalReadings=f.observations.map {it.hundredthsGram}
        f.notify(grams+weight)
        assertEquals("Fresh status plus standard weight must still recover",DeviceState.READY,f.session.state)
        assertEquals("parse=${AcaiaCodec.decode(combined)}; after standard weight=$afterNormalWeight/$normalReadings; fresh status recovery=${f.session.state}",
            DeviceState.READY,afterCombined)
        assertEquals(listOf(2320),combinedReadings)
        assertEquals(DeviceState.READY,afterNormalWeight)
        assertEquals(listOf(2320,12345),normalReadings)
    }

    @Test fun prochbtLegacyConnectionPathUsesRealAdvertisementUuidAndFrames() {
        val advertisedService = "00001820-0000-1000-8000-00805f9b34fb"
        val name = ScaleAdvertisementClassifier.discoveryName("PROCHBT001", "PROCHBT001", listOf(advertisedService))
        assertEquals("PROCHBT001", name)
        val protocolId = requireNotNull(ScaleAdvertisementClassifier.protocolId(name, listOf(advertisedService)))
        assertEquals(AcaiaLegacyScaleProtocolAdapter.id, protocolId)
        val adapter = requireNotNull(ScaleSelectionPolicy.adapter(protocolId))
        assertSame(AcaiaLegacyScaleProtocolAdapter, adapter)

        var now = 0L
        val observations = mutableListOf<ScaleObservation>()
        val operations = mutableListOf<Triple<Long, Long, GattOperation>>()
        var completed = 0
        val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                operations += Triple(generation, token, operation)
                return true
            }
            override fun close(generation: Long) {}
        }
        val session = DeviceSession(DeviceRole.BOOKOO, driver, { now }, scaleAdapter = adapter, scaleObservation = { observations += it })
        fun complete(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = operations[completed++]
            session.onComplete(g, t, result)
        }
        val legacyEp = AcaiaLegacyScaleProtocolAdapter.writeEndpoint
        session.connect("AA:BB:CC:DD:EE:01"); complete()
        complete(OperationResult.Success(listOf(CharacteristicInfo(legacyEp, false, true, true, false))))
        complete() // Subscribe (no MTU negotiation on Legacy A).
        assertEquals(DeviceState.INITIALIZING, session.state)

        // Advance through 500ms IDENTIFY -> scale sends 0x08 status (unit=0, battery=73%), then 1000ms SUB, 1200ms HB.
        now = 500L; session.tick(); complete()
        now = 580L; session.onNotification(session.generation, legacyEp, hex("efdd080949000201000101010c4c"))
        now = 640L; session.onNotification(session.generation, legacyEp, hex("efdd0c08050000000001000905"))
        now = 1000L; session.tick(); complete()
        now = 1200L; session.tick(); complete()
        assertEquals(DeviceState.SYNCHRONIZING, session.state)

        now = 1330L; session.onNotification(session.generation, legacyEp, hex("efdd0c0b0b00e00500000000010010ec"))
        assertEquals(DeviceState.READY, session.state)
        assertEquals(0, observations.single().hundredthsGram)
        assertEquals(73, observations.single().batteryPercent)
        assertNull(session.scaleNonGramUnit)

        // Switching legacy scale to ounces (unit=1) revokes READY and surfaces "oz" hint.
        now = 1500L; session.onNotification(session.generation, legacyEp, hex("efdd080949010201000101010d4c"))
        assertEquals(DeviceState.SYNCHRONIZING, session.state)
        assertEquals("oz", session.scaleNonGramUnit)
    }
}
