package io.openhoyi.session

import io.openhoyi.protocol.*
import org.junit.Assert.*
import org.junit.Test

/** Real scale session/decoder/tare + controller. Fake BLE and coffee, not hardware acceptance. */
class ProtocolTargetWeightTest {
    private val adapters = listOf(FelicitaScaleProtocolAdapter, DiFluidScaleProtocolAdapter, DiFluidTiScaleProtocolAdapter)
    private class Coffee : CoffeeControl {
        override var ready = true
        var starts = 0; var stops = 0
        override fun prepareStart(parameters: StartParameters) = ready
        override fun startConditionsValid(parameters: StartParameters) = ready
        override fun start(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
            if (beforeDispatch()) { starts++; done(OperationResult.Success()) } else done(OperationResult.Cancelled("guard"))
        }
        override fun stop(done: (OperationResult) -> Unit) { stops++; done(OperationResult.Success()) }
    }
    private class Fixture(val adapter: ScaleProtocolAdapter, val ordered: Boolean = false,
                          pendingTare: Boolean = false, strictSampleTime: Boolean = false) {
        var now = 100L; var sampleSerial = 0L
        val calls = mutableListOf<Triple<Long,Long,GattOperation>>()
        val coffee = Coffee()
        var persistedTare = pendingTare
        var failToClearTare = false
        val tare = StandaloneTare(object : StandaloneTare.Storage {
            override fun read() = persistedTare
            override fun write(pending: Boolean): Boolean {
                if (!pending && failToClearTare) return false
                persistedTare = pending
                return true
            }
        }) { now }
        val session: DeviceSession = DeviceSession(DeviceRole.BOOKOO, object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                calls += Triple(generation,token,operation); return true
            }
            override fun close(generation: Long) = Unit
        }, { now }, stateChanged = {
            // Same ordering as NativeDeviceHub: revoke zero evidence and controller input on loss of READY.
            if (it != DeviceState.READY) { tare.disconnected(); controller.scaleDisconnected() }
        }, scaleAdapter = adapter, scaleObservation = {
            tare.sample(++sampleSerial, it.hundredthsGram, it.receivedAtMs.takeIf { strictSampleTime })
            controller.weight(it)
        })
        val scaleControl = ScaleSessionControl(session, tare) { sampleSerial }
        val controller: ExtractionController = ExtractionController(coffee,
            DynamicScaleControl({ scaleControl }, { tare.unresolved }), {now}, {if(ordered) sampleSerial else null})
        val parameters = StartParameters(true,true,3,7,92,136,false,0,20,35,18,0,150,5,400,130,0)
        fun complete(result: OperationResult = OperationResult.Success()) {
            val (g,t,_) = calls.last(); session.onComplete(g,t,result)
        }
        fun boot() {
            session.connect("fixture"); complete()
            val n = requireNotNull(adapter.notifyEndpoint); val w = requireNotNull(adapter.writeEndpoint)
            val endpoints = if(n==w) listOf(CharacteristicInfo(n,true,false,true,false)) else
                listOf(CharacteristicInfo(w,true,false,false,false),CharacteristicInfo(n,false,false,true,false))
            complete(OperationResult.Success(endpoints)); complete()
            val connected = now
            for (command in adapter.initializationCommands) { now=connected+command.delayMs;session.tick();complete() }
        }
        fun notify(bytes: ByteArray) = session.onNotification(session.generation,requireNotNull(adapter.notifyEndpoint),bytes)
        fun reading(value: Int, unit: Int = 0, unitless: Boolean = false): ByteArray {
            if(adapter===FelicitaScaleProtocolAdapter)
                return byteArrayOf(1,2,43) + "%06d".format(value).toByteArray() +
                    (if(unit==0) " g" else "oz").toByteArray() + byteArrayOf(83,79,48,34,137.toByte(),13,10)
            val tenths = value/10
            val payload = ByteArray(if(unitless) 12 else 13).apply {
                for (i in 0..3) this[i]=(tenths ushr (24-i*8)).toByte()
                if(!unitless) this[12]=unit.toByte()
            }
            val body = byteArrayOf(0xDF.toByte(),0xDF.toByte(),3,0,payload.size.toByte())+payload
            return body+byteArrayOf((body.sumOf {it.toInt() and 255} and 255).toByte())
        }
        fun begin() {
            boot(); notify(reading(1800)); assertEquals(DeviceState.READY,session.state)
            assertTrue(controller.start(parameters,3400,0)); assertEquals(0,coffee.starts)
        }
        fun running() {
            begin(); complete(); now++; notify(reading(0))
            assertEquals(1,coffee.starts); assertEquals(ExtractionState.RUNNING,controller.state)
        }
    }
    @Test fun diagnosticDffdBoundaryRestartDoesNotInvalidateTareOrReady() {
        fun hex(s:String)=s.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
        for(adapter in adapters.drop(1)) {
            val f=Fixture(adapter,ordered=true);f.begin();f.complete()
            f.now+=34;f.notify(hex("dfdf03020103c7dfdf03020101c5dfdf03000dff"))
            assertEquals(DeviceState.READY,f.session.state)
            assertEquals(StandaloneTare.State.WAITING_ZERO,f.tare.state)
            f.now+=222;f.notify(hex("dfdf03000d00000000000000000015c2e6008b"))
            assertEquals(DeviceState.READY,f.session.state)
            assertEquals(StandaloneTare.State.CONFIRMED,f.tare.state)
            assertEquals(1,f.coffee.starts)
        }
    }
    @Test fun boundaryRestartStillRejectsWrongUnitAndCannotReviveExpiredStart() {
        fun hex(s:String)=s.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
        val fragment=hex("dfdf03020103c7dfdf03020101c5dfdf03000dff")
        for(adapter in adapters.drop(1)) {
            val wrong=Fixture(adapter,ordered=true);wrong.begin();wrong.complete()
            wrong.now++;wrong.notify(fragment);wrong.now++;wrong.notify(wrong.reading(0,unit=1))
            assertEquals(DeviceState.SYNCHRONIZING,wrong.session.state)
            assertEquals(StandaloneTare.State.UNKNOWN,wrong.tare.state)
            assertEquals(0,wrong.coffee.starts)
            val late=Fixture(adapter,ordered=true);late.begin();late.now+=4000;late.complete()
            late.notify(fragment);late.now+=1000
            late.notify(hex("dfdf03000d00000000000000000015c2e6008b"))
            assertEquals(StandaloneTare.State.CONFIRMED,late.tare.state)
            assertEquals(0,late.coffee.starts)
            assertEquals(ExtractionState.IDLE,late.controller.state)
        }
    }
    @Test fun postCallbackZeroInSameMillisecondUsesHostOrder() {
        for(adapter in adapters) {
            val f=Fixture(adapter,ordered=true);f.begin();f.complete()
            f.notify(f.reading(0)) // New callback, but clock has not ticked.
            assertEquals(StandaloneTare.State.CONFIRMED,f.tare.state)
            assertEquals(1,f.coffee.starts)
        }
    }
    @Test fun orderedRunningStillRejectsSameTimestampWeight() {
        val f=Fixture(FelicitaScaleProtocolAdapter,ordered=true);f.begin();f.complete();f.notify(f.reading(0))
        assertEquals(1,f.coffee.starts)
        f.now+=7001;f.notify(f.reading(1000))
        f.notify(f.reading(3500)) // New sequence, same timestamp: not a preflight relaxation.
        assertEquals(0,f.coffee.stops)
        f.now++;f.notify(f.reading(3500));assertEquals(1,f.coffee.stops)
    }
    @Test fun sequenceDoesNotReplayPreCallbackOrRepeatedOrOlderZero() {
        val f=Fixture(FelicitaScaleProtocolAdapter,ordered=true);f.begin()
        f.notify(f.reading(0));f.complete()
        f.controller.weight(WeightReading(0,f.now)) // Same serial: already received before successful write.
        assertEquals(0,f.coffee.starts)
        f.sampleSerial--
        f.controller.weight(WeightReading(0,f.now))
        assertEquals(0,f.coffee.starts)
        f.sampleSerial+=2
        f.controller.weight(WeightReading(0,f.now-1)) // New serial never permits an older timestamp.
        assertEquals(0,f.coffee.starts)
        f.now++;f.notify(f.reading(0));assertEquals(1,f.coffee.starts)
    }
    @Test fun lateZeroReleasesTareButNeverRevivesExpiredStart() {
        val f=Fixture(FelicitaScaleProtocolAdapter,ordered=true);f.begin()
        f.now+=4000;f.complete() // Standalone confirmation deadline is later than launch intent.
        f.now+=1000;f.controller.tick()
        assertEquals(ExtractionState.IDLE,f.controller.state)
        assertEquals(StandaloneTare.State.WAITING_ZERO,f.tare.state)
        f.notify(f.reading(0))
        assertEquals(StandaloneTare.State.CONFIRMED,f.tare.state)
        assertEquals(0,f.coffee.starts)
        assertEquals(StopReason.TARE_UNCONFIRMED,f.controller.stopReason)
    }
    @Test fun deadlineZeroWithoutTickNeverStartsEvenWithNewSequence() {
        val f=Fixture(FelicitaScaleProtocolAdapter,ordered=true);f.begin()
        f.now+=4000;f.complete();f.now+=1000
        f.notify(f.reading(0))
        assertEquals(0,f.coffee.starts)
        assertEquals(ExtractionState.IDLE,f.controller.state)
    }
    @Test fun unorderedCallerKeepsStrictTimestampEvidence() {
        val f=Fixture(FelicitaScaleProtocolAdapter);f.begin();f.complete();f.notify(f.reading(0))
        assertEquals(0,f.coffee.starts)
        f.now++;f.notify(f.reading(0));assertEquals(1,f.coffee.starts)
    }
    @Test fun supportedProtocolsTareConfirmNewZeroStartAndStopAtTarget() {
        for(adapter in adapters) {
            val f=Fixture(adapter); f.begin()
            assertFalse(adapter.transportVerified); assertFalse(adapter.capabilities.validatedWeightControl)
            val tareWrite=f.calls.last().third as GattOperation.Write
            assertArrayEquals(adapter.tareCommand!!.frame.toByteArray(),tareWrite.bytes)
            f.now++; f.notify(f.reading(0)); assertEquals(0,f.coffee.starts) // A zero before write completion is not proof.
            f.complete(); f.now++; f.notify(f.reading(0)); assertEquals(1,f.coffee.starts)
            val writes=f.calls.size
            f.now+=1500; f.controller.tick() // No extra automatic tare.
            assertEquals(writes,f.calls.size)
            assertEquals(StandaloneTare.State.CONFIRMED,f.tare.state)
            f.now+=5601; f.notify(f.reading(3500))
            assertEquals(1,f.coffee.stops); assertEquals(StopReason.TARGET_WEIGHT,f.controller.stopReason)
            f.controller.tick(); assertEquals(1,f.coffee.stops)
        }
    }
    @Test fun failedUnknownOrUnconfirmedTareNeverStartsOrRetries() {
        for(adapter in adapters) {
            for(result in listOf(OperationResult.Failed("rejected"),OperationResult.Unknown("unknown"))) {
                val f=Fixture(adapter);f.begin();val count=f.calls.size;f.complete(result)
                f.now++;f.notify(f.reading(0));f.now+=5000;f.controller.tick()
                assertEquals(0,f.coffee.starts);assertEquals(count,f.calls.size)
            }
            val f=Fixture(adapter);f.begin();f.complete();f.now++;f.notify(f.reading(1800))
            f.now+=5000;f.controller.tick();assertEquals(0,f.coffee.starts)
            assertEquals(StopReason.TARE_UNCONFIRMED,f.controller.stopReason)
        }
    }
    @Test fun timedOutDiFluidTareAllowsExplicitWeightPreflightRetryEvenWithCupOnScale() {
        fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val f = Fixture(DiFluidTiScaleProtocolAdapter, ordered = true, strictSampleTime = true)
        f.begin()
        f.complete()
        val recordedNegative = hex("dfdf03000dfffffff1000000000000384a003e")
        f.now += 100
        f.notify(hex("dfdf03020103c7dfdf03020101c5"))
        f.notify(recordedNegative)
        f.now += 4900
        f.tare.tick()
        f.controller.tick()
        val writesBeforeNewStart = f.calls.size
        assertEquals(ExtractionState.IDLE, f.controller.state)
        assertEquals(StandaloneTare.State.UNKNOWN, f.tare.state)
        // Before any fresh observation after UNKNOWN, retry is still blocked.
        assertFalse(f.controller.canRetryTareForWeightStart())
        assertFalse(f.controller.start(f.parameters, 1700, 0))

        f.now++
        f.notify(f.reading(3780)) // Cup sitting on scale (37.8 g)
        assertTrue(f.persistedTare)
        assertEquals(StandaloneTare.State.UNKNOWN, f.tare.state)
        assertEquals(ExtractionState.IDLE, f.controller.state)
        assertEquals(writesBeforeNewStart, f.calls.size)
        assertEquals(0, f.coffee.starts)
        assertTrue(f.controller.canRetryTareForWeightStart())
        assertFalse(f.controller.start(f.parameters, 0, 0))

        assertTrue(f.controller.start(f.parameters, 1700, 0))
        assertEquals(writesBeforeNewStart + 1, f.calls.size)
        val write = f.calls.last().third as GattOperation.Write
        assertArrayEquals(DiFluidCodec.tare().frame.toByteArray(), write.bytes)
        val recordedZero = hex("dfdf03000d000000000000000000006cb600f0")
        f.now++
        f.notify(recordedZero) // Still before the second tare write result.
        f.complete()
        f.notify(recordedZero) // Same millisecond is still too early for the durable tare check.
        assertTrue(f.persistedTare)
        assertEquals(0, f.coffee.starts)
        assertTrue(f.controller.preparingScale)
        f.now++
        f.notify(recordedNegative) // Non-zero after write still cannot start coffee.
        assertTrue(f.persistedTare)
        assertEquals(0, f.coffee.starts)
        assertTrue(f.controller.preparingScale)
        f.now++
        f.notify(recordedZero)
        assertFalse(f.persistedTare)
        assertEquals(1, f.coffee.starts)
    }

    @Test fun restoredUnknownCannotBypassFreshReadingOrDurableTareConfirmation() {
        val f = Fixture(DiFluidTiScaleProtocolAdapter, ordered = true, pendingTare = true, strictSampleTime = true)
        f.boot()
        f.notify(f.reading(3780))
        assertTrue(f.controller.canRetryTareForWeightStart())
        val oldGeneration = f.session.generation
        f.session.disconnect()
        f.boot()
        f.session.onNotification(oldGeneration, DiFluidTiScaleProtocolAdapter.notifyEndpoint, f.reading(0))
        assertFalse(f.controller.canRetryTareForWeightStart())
        f.notify(f.reading(0, unit = 1))
        assertFalse(f.controller.start(f.parameters, 1700, 0))
        f.now++
        f.notify(f.reading(3780))
        f.now += 1501
        assertFalse(f.controller.start(f.parameters, 1700, 0))

        val writesBeforeNewStart = f.calls.size
        f.notify(f.reading(3780))
        assertTrue(f.persistedTare)
        assertEquals(writesBeforeNewStart, f.calls.size)
        assertTrue(f.controller.start(f.parameters, 1700, 0))
        assertEquals(writesBeforeNewStart + 1, f.calls.size)
        f.complete()
        f.failToClearTare = true
        f.now++
        f.notify(f.reading(0))
        assertTrue(f.persistedTare)
        assertEquals(StandaloneTare.State.UNKNOWN, f.tare.state)
        assertEquals(0, f.coffee.starts)
        assertEquals(ExtractionState.IDLE, f.controller.state)
    }

    @Test fun passiveBestEffortTareTimeoutDoesNotPoisonSubsequentStarts() {
        val f = Fixture(DiFluidTiScaleProtocolAdapter, ordered = true, strictSampleTime = true)
        f.boot()
        f.notify(f.reading(70))
        var result: OperationResult? = null
        f.scaleControl.tareBestEffort({ true }) { result = it }
        assertEquals(StandaloneTare.State.WRITING, f.tare.state)
        assertFalse(f.persistedTare)
        f.complete()
        assertTrue(result is OperationResult.Success)
        assertEquals(StandaloneTare.State.WAITING_ZERO, f.tare.state)
        // Splash weights during a 2s grouphead flush keep reading > 0.5 g through the 5s window.
        for (weight in listOf(280, 920, 1360, 1060, 470)) {
            f.now += 1000
            f.notify(f.reading(weight))
        }
        f.tare.tick()
        assertEquals(StandaloneTare.State.IDLE, f.tare.state)
        assertFalse(f.persistedTare)
        assertTrue(f.scaleControl.startAllowed)

        // Cup placed on scale after flush: target-weight start succeeds in a single tap.
        f.now += 500
        f.notify(f.reading(3780))
        assertTrue(f.controller.start(f.parameters, 3300, 0))
        f.complete()
        f.now++
        f.notify(f.reading(0))
        assertEquals(1, f.coffee.starts)
        assertFalse(f.persistedTare)
    }
    @Test fun invalidUnitOrBadFrameRevokesReadyAndProtectsBeforeAndDuringShot() {
        for(adapter in adapters) for(active in listOf(false,true)) {
            val f=Fixture(adapter)
            if(active) f.running() else {f.begin();f.complete()}
            f.now++;f.notify(f.reading(0,unit=1))
            assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
            assertEquals(if(active) 1 else 0,f.coffee.stops)
            assertEquals(if(active) ExtractionState.STOP_REQUESTED else ExtractionState.IDLE,f.controller.state)
            assertEquals(if(active) 1 else 0,f.coffee.starts)
        }
        for(adapter in adapters) {
            val f=Fixture(adapter);f.running();f.now++
            f.notify(f.reading(0).copyOf().apply {this[lastIndex]=0})
            assertEquals(DeviceState.SYNCHRONIZING,f.session.state);assertEquals(1,f.coffee.stops)
        }
    }
    @Test fun lossOrExpiredReadingsStopWithoutDuplicateWrites() {
        for(adapter in adapters) {
            val f=Fixture(adapter);f.running();f.session.disconnect()
            assertEquals(1,f.coffee.stops);f.controller.tick();assertEquals(1,f.coffee.stops)
            val stale=Fixture(adapter);stale.running();stale.now+=1501;stale.controller.tick()
            assertEquals(1,stale.coffee.stops)
        }
    }
    @Test fun difluidUnitlessWeightNeedsThisConnectionsGramConfirmation() {
        for(adapter in adapters.drop(1)) {
            val f=Fixture(adapter);f.boot();f.notify(f.reading(0,unitless=true))
            assertEquals(DeviceState.SYNCHRONIZING,f.session.state)
            assertFalse(f.controller.start(f.parameters,3400,0));assertEquals(0,f.coffee.starts)
            f.notify(DiFluidCodec.setGrams().frame.toByteArray()+f.reading(1800,unitless=true))
            assertEquals(DeviceState.READY,f.session.state)
            assertTrue(f.controller.start(f.parameters,3400,0));f.complete();f.now++
            f.notify(f.reading(0,unitless=true));assertEquals(1,f.coffee.starts)
            f.now++;f.notify(f.reading(0,unit=1));assertEquals(1,f.coffee.stops)
        }
    }

    @Test fun stageAUnlockedWritableScalesTareStartStopAndRevokeOnNonGramOrDisconnect() {
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun timemoreFrame(opcode: Int, command: Int, payload: ByteArray): ByteArray {
            val b = byteArrayOf(0xA5.toByte(), 0x5A, opcode.toByte(), command.toByte(),
                (payload.size shr 8).toByte(), payload.size.toByte()) + payload + byteArrayOf(0, 0)
            var crc = 0xFFFF
            for (i in 0 until b.size - 2) {
                crc = crc xor (b[i].toInt() and 0xFF)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
            }
            b[b.size - 2] = (crc shr 8).toByte(); b[b.size - 1] = crc.toByte()
            return b
        }
        fun timemoreWeight(hundredths: Int): ByteArray {
            val tenths = hundredths / 10
            val p = ByteArray(9).apply {
                this[0] = (tenths ushr 24).toByte(); this[1] = (tenths ushr 16).toByte()
                this[2] = (tenths ushr 8).toByte(); this[3] = tenths.toByte()
            }
            return timemoreFrame(0x01, 0x01, p)
        }
        fun bookooWeight(hundredths: Int): ByteArray = ByteArray(20).apply {
            this[0] = 3; this[1] = 11; this[6] = '+'.code.toByte()
            this[7] = (hundredths ushr 16).toByte(); this[8] = (hundredths ushr 8).toByte(); this[9] = hundredths.toByte()
            this[10] = '+'.code.toByte()
            this[19] = take(19).fold(0) { a, x -> a xor (x.toInt() and 0xFF) }.toByte()
        }
        fun acaiaFrame(type: Int, payload: ByteArray): ByteArray {
            var even = 0; var odd = 0
            payload.forEachIndexed { idx, v -> if (idx % 2 == 0) even += v.toInt() and 0xFF else odd += v.toInt() and 0xFF }
            return byteArrayOf(0xEF.toByte(), 0xDD.toByte(), type.toByte()) + payload +
                byteArrayOf((even and 0xFF).toByte(), (odd and 0xFF).toByte())
        }
        fun acaiaWeight(hundredths: Int): ByteArray = acaiaFrame(12, byteArrayOf(
            8, 5, (hundredths and 0xFF).toByte(), ((hundredths ushr 8) and 0xFF).toByte(), 0, 0, 2, 0,
        ))
        val acaiaGrams = acaiaFrame(8, byteArrayOf(3, 0x5A, 2))
        val acaiaOz = acaiaFrame(8, byteArrayOf(3, 0x5A, 5))

        val stageAAdapters = listOf(
            TimemoreDotScaleProtocolAdapter,
            TimemoreBasicLinkScaleProtocolAdapter,
            BookooUltraLegacyScaleProtocolAdapter,
            AcaiaLegacyScaleProtocolAdapter,
            AcaiaPearlScaleProtocolAdapter,
        )
        for (adapter in stageAAdapters) {
            assertTrue(adapter.id, adapter.capabilities.automaticTare)
            assertTrue(adapter.id, adapter.capabilities.protocolSupportedWeightControl)
            assertTrue(adapter.id, adapter.capabilities.supportsTargetWeight)
            assertFalse(adapter.id, adapter.capabilities.validatedWeightControl)

            val f = Fixture(adapter, ordered = true)
            f.session.connect("fixture-${adapter.id}"); f.complete()
            val n = requireNotNull(adapter.notifyEndpoint); val w = requireNotNull(adapter.writeEndpoint)
            val endpoints = if (n == w) listOf(CharacteristicInfo(n, true, true, true, false))
            else listOf(CharacteristicInfo(w, true, true, false, false), CharacteristicInfo(n, false, false, true, false))
            f.complete(OperationResult.Success(endpoints))
            if (adapter.preferredMtu != null) f.complete() // RequestMtu
            f.complete() // Subscribe
            val connected = f.now
            for (cmd in adapter.initializationCommands) { f.now = connected + cmd.delayMs; f.session.tick(); f.complete() }

            fun weightBytes(g: Int): ByteArray = when (adapter) {
                is TimemoreDocumentedScaleProtocolAdapter -> timemoreWeight(g)
                is BookooUltraLegacyScaleProtocolAdapter -> bookooWeight(g)
                is AcaiaScaleProtocolAdapter -> acaiaWeight(g)
                else -> error("unexpected")
            }

            if (adapter is TimemoreDocumentedScaleProtocolAdapter) f.notify(timemoreFrame(0x02, 0x06, byteArrayOf(0)))
            if (adapter is AcaiaScaleProtocolAdapter) f.notify(acaiaGrams)
            f.now += 50; f.notify(weightBytes(1800))
            assertEquals(adapter.id, DeviceState.READY, f.session.state)

            assertTrue(adapter.id, f.controller.start(f.parameters, 3400, 0))
            assertEquals(adapter.id, 0, f.coffee.starts)
            val tareWrite = f.calls.last().third as GattOperation.Write
            assertArrayEquals(adapter.id, adapter.tareCommand!!.frame.toByteArray(), tareWrite.bytes)
            f.complete()
            if (adapter.requiresTareAcknowledgement) {
                f.now += 20; f.notify(timemoreFrame(0x03, 0x0D, byteArrayOf(1)))
            }
            f.now += 30; f.notify(weightBytes(0))
            assertEquals(adapter.id, 1, f.coffee.starts)
            assertEquals(adapter.id, ExtractionState.RUNNING, f.controller.state)

            // Before 7s: does not stop even if weight spikes
            f.now += 1000; f.notify(weightBytes(2000))
            assertEquals(adapter.id, 0, f.coffee.stops)
            // After 7s reaching target: stops with TARGET_WEIGHT
            f.now += 6100; f.notify(weightBytes(3450))
            assertEquals(adapter.id, 1, f.coffee.stops)
            assertEquals(adapter.id, StopReason.TARGET_WEIGHT, f.controller.stopReason)

            // Non-gram unit revokes control mid-shot for unit-bearing adapters
            if (adapter is AcaiaScaleProtocolAdapter || adapter is TimemoreDocumentedScaleProtocolAdapter) {
                val rev = Fixture(adapter, ordered = true)
                rev.session.connect("rev-${adapter.id}"); rev.complete()
                rev.complete(OperationResult.Success(endpoints))
                if (adapter.preferredMtu != null) rev.complete()
                rev.complete()
                val t0 = rev.now
                for (cmd in adapter.initializationCommands) { rev.now = t0 + cmd.delayMs; rev.session.tick(); rev.complete() }
                if (adapter is TimemoreDocumentedScaleProtocolAdapter) rev.notify(timemoreFrame(0x02, 0x06, byteArrayOf(0)))
                if (adapter is AcaiaScaleProtocolAdapter) rev.notify(acaiaGrams)
                rev.now += 50; rev.notify(weightBytes(1800))
                assertTrue(rev.controller.start(rev.parameters, 3400, 0))
                rev.complete()
                if (adapter.requiresTareAcknowledgement) {
                    rev.now += 20; rev.notify(timemoreFrame(0x03, 0x0D, byteArrayOf(1)))
                }
                rev.now += 30; rev.notify(weightBytes(0))
                assertEquals(ExtractionState.RUNNING, rev.controller.state)
                rev.now += 500
                rev.notify(if (adapter is AcaiaScaleProtocolAdapter) acaiaOz else timemoreFrame(0x02, 0x06, byteArrayOf(1)))
                assertEquals(adapter.id, DeviceState.SYNCHRONIZING, rev.session.state)
                assertEquals(adapter.id, 1, rev.coffee.stops)
                assertEquals(adapter.id, StopReason.SCALE_UNAVAILABLE, rev.controller.stopReason)
            }
        }
    }

    @Test fun readOnlySoftwareTareScalesStartWithNonZeroCupStopAtTargetAndNeverWriteBle() {
        fun timemoreLegacyFrame(primaryHundredths: Int, secondaryHundredths: Int = 0): ByteArray {
            val p = primaryHundredths / 10
            val s = secondaryHundredths / 10
            return byteArrayOf(
                0x10,
                (s and 0xFF).toByte(), ((s ushr 8) and 0xFF).toByte(), ((s ushr 16) and 0xFF).toByte(), ((s ushr 24) and 0xFF).toByte(),
                (p and 0xFF).toByte(), ((p ushr 8) and 0xFF).toByte(), ((p ushr 16) and 0xFF).toByte(), ((p ushr 24) and 0xFF).toByte(),
            )
        }
        fun felicitaFrame(hundredths: Int): ByteArray =
            byteArrayOf(1, 2, '+'.code.toByte()) + "%06d".format(hundredths).toByteArray() +
                " g".toByteArray() + byteArrayOf(83, 79, 48, 34, 145.toByte(), 13, 10)

        for (adapter in listOf(TimemoreLegacyReadOnlyScaleProtocolAdapter, FelicitaReadOnlyScaleProtocolAdapter)) {
            assertTrue(adapter.id, adapter.readOnlyTransport)
            assertFalse(adapter.id, adapter.capabilities.tare)
            assertTrue(adapter.id, adapter.capabilities.softwareTare)
            assertTrue(adapter.id, adapter.capabilities.supportsTargetWeight)
            assertEquals(adapter.id, adapter === FelicitaReadOnlyScaleProtocolAdapter, adapter.capabilities.unitVerified)

            val f = Fixture(adapter, ordered = true)
            f.session.connect("ro-${adapter.id}"); f.complete()
            val n = requireNotNull(adapter.notifyEndpoint)
            f.complete(OperationResult.Success(listOf(CharacteristicInfo(n, false, false, true, false))))
            f.complete() // Subscribe

            fun frame(g: Int) = if (adapter === TimemoreLegacyReadOnlyScaleProtocolAdapter) timemoreLegacyFrame(g) else felicitaFrame(g)

            // Cup weighing 180.00g already sits on scale (no hardware tare possible).
            f.now += 50; f.notify(frame(18000))
            assertEquals(adapter.id, DeviceState.READY, f.session.state)

            // Target 36.00g with 1.00g compensation: starts immediately via software tare baseline = 180.00g.
            assertTrue(adapter.id, f.controller.start(f.parameters, 3600, 100))
            assertEquals(adapter.id, 1, f.coffee.starts)
            assertEquals(adapter.id, ExtractionState.RUNNING, f.controller.state)
            assertEquals(adapter.id, 18000, f.controller.displayTareBaseline?.baselineHundredthsGram)
            assertEquals(adapter.id, true, f.controller.displayTareBaseline?.softwareTare)
            // Zero BLE writes anywhere!
            assertTrue(adapter.id, f.calls.none { it.third is GattOperation.Write })

            // Before 7s: even reaching 36g net does not stop.
            f.now += 1500; f.notify(frame(19500))
            f.now += 1500; f.notify(frame(21500))
            assertEquals(adapter.id, 0, f.coffee.stops)

            // After 7s: 180.00 + 34.90 + 1.00 comp = 35.90g < 36.00g (does not stop yet)
            f.now += 1000; f.notify(frame(20000))
            f.now += 1000; f.notify(frame(20500))
            f.now += 1000; f.notify(frame(21000))
            f.now += 1100; f.notify(frame(21490))
            assertEquals(adapter.id, 0, f.coffee.stops)

            // Reaches 180.00 + 35.00 + 1.00 comp = 36.00g -> stops!
            f.now += 200; f.notify(frame(21500))
            assertEquals(adapter.id, 1, f.coffee.stops)
            assertEquals(adapter.id, StopReason.TARGET_WEIGHT, f.controller.stopReason)
            assertTrue(adapter.id, f.calls.none { it.third is GattOperation.Write })

            // Disconnect or stale reading mid-shot still stops immediately.
            val drop = Fixture(adapter, ordered = true)
            drop.session.connect("ro-drop-${adapter.id}"); drop.complete()
            drop.complete(OperationResult.Success(listOf(CharacteristicInfo(n, false, false, true, false))))
            drop.complete()
            drop.now += 50; drop.notify(frame(18000))
            assertTrue(drop.controller.start(drop.parameters, 3600, 0))
            drop.now += 1501; drop.controller.tick()
            assertEquals(adapter.id, 1, drop.coffee.stops)
            assertEquals(adapter.id, StopReason.SCALE_UNAVAILABLE, drop.controller.stopReason)
            assertTrue(adapter.id, drop.calls.none { it.third is GattOperation.Write })
        }
    }
}
