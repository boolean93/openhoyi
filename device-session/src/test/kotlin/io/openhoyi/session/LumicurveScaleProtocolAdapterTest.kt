package io.openhoyi.session

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.LumicurveCodec
import io.openhoyi.protocol.LumicurveFrame
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.StartParameters
import io.openhoyi.protocol.TimedCommand
import org.junit.Assert.*
import org.junit.Test

class LumicurveScaleProtocolAdapterTest {
    private val mac = "C0:FF:EE:12:34:56"

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun adRecord(payload: ByteArray, extraTail: ByteArray = byteArrayOf()): ByteArray {
        assertEquals(20, payload.size)
        val head = byteArrayOf(0x15.toByte(), 0xFF.toByte()) + payload
        val nameAd = byteArrayOf(4, 0x09, 'L'.code.toByte(), 'C'.code.toByte(), 0) // length 4 (type+3 bytes)
        return nameAd + head + extraTail
    }

    private fun payload(
        battery: Int = 88,
        macHex: String = mac.replace(":", ""),
        mode: Int = 0,
    ): ByteArray {
        val out = ByteArray(20)
        out[0] = battery.toByte()
        val m = hex(macHex)
        System.arraycopy(m, 0, out, 1, 6)
        out[7] = mode.toByte()
        return out
    }

    private fun weightFrame(
        tenthsGram: Int = 106,
        seconds: Int = 12,
        statusLow: Int = 0,
        command: Int = 1,
        size: Int = 16,
        lengthField: Int = size - 2,
    ): ByteArray {
        val b = ByteArray(size)
        b[0] = command.toByte()
        if (size > 1) b[1] = lengthField.toByte()
        if (size > 2) b[2] = statusLow.toByte()
        if (size > 3) b[3] = 0
        if (size > 5) {
            b[4] = (seconds and 0xFF).toByte()
            b[5] = ((seconds ushr 8) and 0xFF).toByte()
        }
        if (size > 9) {
            val raw = tenthsGram
            b[6] = (raw and 0xFF).toByte()
            b[7] = ((raw ushr 8) and 0xFF).toByte()
            b[8] = ((raw ushr 16) and 0xFF).toByte()
            b[9] = ((raw ushr 24) and 0xFF).toByte()
        }
        return b
    }

    @Test fun advertisementParsingUsesUniqueManufacturerPayloadAndStrictSparseArrayFallback() {
        val raw = adRecord(payload(battery = 88, mode = 0))
        val adv = LumicurveCodec.parseAdvertisement("LC-3456", mac, raw)!!
        assertEquals(88, adv.batteryPercent)
        assertEquals(mac, adv.macAddress)
        assertEquals(0, adv.mode)
        assertTrue(adv.isBasicMode)

        // SparseArray fallback ONLY when scanRecordBytes == null, single entry, 18-byte value.
        val p = payload(battery = 71)
        val companyId = 71 or ((p[1].toInt() and 0xFF) shl 8)
        val validEntry = companyId to p.copyOfRange(2, 20)
        val sparse = LumicurveCodec.parseAdvertisement("lc-3456", mac.lowercase(), null, listOf(validEntry))!!
        assertEquals(71, sparse.batteryPercent)
        assertTrue(sparse.isBasicMode)

        // P0-3: When scanRecordBytes != null, NEVER fall through to manufacturerEntries even if raw parsing fails.
        val duplicateAds = adRecord(payload()) + byteArrayOf(0x15, 0xFF.toByte()) + payload()
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, duplicateAds, listOf(validEntry)))
        val wrongLenAd = byteArrayOf(24, 0xFF.toByte()) + ByteArray(23)
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, wrongLenAd, listOf(validEntry)))
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, byteArrayOf(), listOf(validEntry)))

        // P0-3: SparseArray rejects multiple entries and non-18-byte values (e.g. 20B or 23B shifted payload).
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, null, listOf(validEntry, validEntry)))
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, null, listOf(companyId to p)))
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, null, listOf(companyId to ByteArray(23))))
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, null, emptyList()))
    }

    @Test fun advertisementEnforcesStrictLcNameMacMatchBatteryAndBasicMode() {
        assertNull(LumicurveCodec.parseAdvertisement("LC-3457", mac, adRecord(payload())))
        assertNull(LumicurveCodec.parseAdvertisement("LC-1234", mac, adRecord(payload())))
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", "C0:FF:EE:12:34:57", adRecord(payload())))
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, adRecord(payload(battery = 101))))
        val twoAds = adRecord(payload()) + byteArrayOf(0x15, 0xFF.toByte()) + payload()
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, twoAds))
        // Truncated AD structure must be rejected, never read past end.
        assertNull(LumicurveCodec.parseAdvertisement("LC-3456", mac, byteArrayOf(0x15, 0xFF.toByte(), 88)))

        for (mode in listOf(1, 2, 3, 4, 5, 6, 7)) {
            val adv = LumicurveCodec.parseAdvertisement("LC-3456", mac, adRecord(payload(mode = mode)))!!
            assertEquals(mode, adv.mode)
            assertFalse(adv.isBasicMode)
        }

        // P1-3: Relaxed MAVO LUMICURVE / CK850 names are rejected; strictly ^LC-[0-9A-Fa-f]{4}$ + MAC suffix.
        for (rejected in listOf("MAVO LUMICURVE", "Lumicurve CK850", "CK850", "MAVO", "MAVO Grinder", "LC-3456 extra", "LC-345")) {
            assertFalse(rejected, LumicurveCodec.isCandidateName(rejected))
            assertFalse(rejected, LumicurveCodec.nameMatchesPeripheral(rejected, mac))
            assertNull(rejected, LumicurveCodec.parseAdvertisement(rejected, mac, adRecord(payload())))
        }
    }

    @Test fun identityGateRequiresExactModelMinimumFirmwareAndTruncatesAtFirstNul() {
        assertTrue(LumicurveCodec.isSupportedIdentity("CK850", "053.24"))
        assertTrue(LumicurveCodec.isSupportedIdentity("CK850", "053.25"))
        assertFalse(LumicurveCodec.isSupportedIdentity("CK850", "053.23"))
        assertFalse(LumicurveCodec.isSupportedIdentity("CK850", "008.06"))
        assertTrue(LumicurveCodec.isSupportedIdentity("CK850", "306.23"))
        assertFalse(LumicurveCodec.isSupportedIdentity("CK850", "306.24"))
        assertTrue(LumicurveCodec.isSupportedIdentity("CK850_EN", "011.09"))
        assertFalse(LumicurveCodec.isSupportedIdentity("CK850_EN", "011.08"))
        assertTrue(LumicurveCodec.isSupportedIdentity("CK850_JP", "012.10"))
        assertFalse(LumicurveCodec.isSupportedIdentity("CK850_JP", "012.09"))
        assertFalse(LumicurveCodec.isSupportedIdentity("CK850", "53.24"))
        assertFalse(LumicurveCodec.isSupportedIdentity("ck850", "053.24"))

        // P2: Truncate at first NUL byte so trailing garbage in firmware buffers cannot corrupt identity.
        assertEquals("CK850", LumicurveCodec.decodeIdentityText("CK850\u0000\u0000".toByteArray(Charsets.US_ASCII)))
        assertEquals("CK850", LumicurveCodec.decodeIdentityText("CK850\u0000GARBAGE".toByteArray(Charsets.US_ASCII)))
        assertEquals("053.24", LumicurveCodec.decodeIdentityText("053.24\u0000EXTRA".toByteArray(Charsets.US_ASCII)))
        assertNull(LumicurveCodec.decodeIdentityText("\u0000CK850".toByteArray(Charsets.US_ASCII)))
    }

    @Test fun frameDecodingEnforcesDe1App384Strict16ByteGramsAndCommandFirstOrder() {
        val w = LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, seconds = 45))
        assertEquals(LumicurveFrame.Weight(1060, 45), w)
        assertEquals(LumicurveFrame.Weight(-360, 12), LumicurveCodec.decodeFrame(weightFrame(tenthsGram = -36)))
        // P0-2b: de1app#384 hardware tests confirm status & 0x80 is a valid gram weight frame.
        assertEquals(LumicurveFrame.Weight(1060, 12), LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, statusLow = 0x80)))

        // P0-2c: Strict 16-byte cmd==0x01 && len==14; 14/18/15/short/bad-len/empty are Malformed.
        assertTrue(LumicurveCodec.decodeFrame(byteArrayOf()) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, size = 14)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, size = 18)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(size = 15)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(size = 16, lengthField = 12)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(byteArrayOf(1, 9, 0, 0)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 10_000_000)) is LumicurveFrame.Malformed)

        // P2: Non-0x01 commands are ignored BEFORE length checks (even for short reply frames).
        assertEquals(LumicurveFrame.IgnoredCommand(0x10), LumicurveCodec.decodeFrame(weightFrame(command = 0x10)))
        assertEquals(LumicurveFrame.IgnoredCommand(0x10), LumicurveCodec.decodeFrame(byteArrayOf(0x10, 0x02, 0x00, 0x00)))
        assertEquals(LumicurveFrame.IgnoredCommand(0x6C), LumicurveCodec.decodeFrame(byteArrayOf(0x6C)))

        assertEquals(LumicurveFrame.OverloadOrUnstable, LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x40)))
        assertEquals(LumicurveFrame.NonBasicMode(2), LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x02)))
        assertEquals(LumicurveFrame.NonBasicMode(3), LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x43)))
    }

    @Test fun adapterCapabilitiesEvidenceAndWriteWhitelistMatchSafetyContract() {
        val adapter = LumicurveScaleProtocolAdapter
        assertEquals("lumicurve", adapter.id)
        assertFalse(adapter.transportVerified)
        assertTrue(adapter.documentedTransport)
        assertTrue(adapter.initializationCommands.isEmpty())
        assertTrue(adapter.requiresWriteWithResponse)
        assertNull(adapter.batteryReadEndpoint)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT, adapter.observationEvidence)
        val c = adapter.capabilities
        assertTrue(c.weight && c.tare && c.automaticTare && c.protocolSupportedWeightControl && c.unitVerified)
        assertFalse(c.battery || c.deviceFlow || c.deviceTimer || c.validatedWeightControl || c.softwareTare)
        assertTrue(c.supportsTargetWeight)

        val identityChars = listOf(
            CharacteristicInfo(adapter.modelEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true),
            CharacteristicInfo(adapter.firmwareEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true),
        )
        assertEquals(
            ScaleIdentityResult.Supported,
            adapter.verifyIdentity(mapOf(adapter.modelEndpoint to "CK850".toByteArray(), adapter.firmwareEndpoint to "053.24".toByteArray()), identityChars),
        )
        assertTrue(
            adapter.verifyIdentity(mapOf(adapter.modelEndpoint to "CK850".toByteArray(), adapter.firmwareEndpoint to "053.23".toByteArray()), identityChars)
                is ScaleIdentityResult.Unsupported,
        )
        assertTrue(
            adapter.verifyIdentity(mapOf(adapter.modelEndpoint to "CK850".toByteArray(), adapter.firmwareEndpoint to "053.24".toByteArray()), emptyList())
                is ScaleIdentityResult.TransientFailure,
        )

        // P0-2a: Only FFF1 with-response tare frame 6C020300 is permitted; setGrams 64020100 is rejected.
        assertTrue(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, LumicurveCodec.tareBytes(), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("64020100"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, LumicurveCodec.tareBytes(), false)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("6C020200"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("6C020201"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("6C020202"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.notifyEndpoint, LumicurveCodec.tareBytes(), true)))
    }

    @Test fun operationResultSuccessUsesByteArrayValueEqualityAndDefensiveCopy() {
        val input = byteArrayOf(1, 2, 3)
        val a = OperationResult.Success(readBytes = input)
        val b = OperationResult.Success(readBytes = byteArrayOf(1, 2, 3))
        val c = OperationResult.Success(readBytes = byteArrayOf(1, 2, 4))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        // Mutating original or returned arrays must not affect stored payload.
        input[0] = 99
        assertArrayEquals(byteArrayOf(1, 2, 3), a.readBytes)
        val out = a.readBytes!!
        out[0] = 88
        assertArrayEquals(byteArrayOf(1, 2, 3), a.readBytes)
    }

    private inner class Fixture(
        val model: String = "CK850",
        val firmware: String = "053.24",
        val includeIdentityChars: Boolean = true,
        val identityReadable: Boolean = true,
        val writeHasPropertyWrite: Boolean = true,
        val writeHasPropertyWnr: Boolean = false,
        val failFirmwareRead: Boolean = false,
        val customAdapter: ScaleProtocolAdapter = LumicurveScaleProtocolAdapter,
    ) {
        val adapter = LumicurveScaleProtocolAdapter
        var now = 10_000L
        val submitted = mutableListOf<GattOperation>()
        private val pending = ArrayDeque<Triple<Long, Long, GattOperation>>()
        val seen = mutableListOf<ScaleObservation>()
        val closed = mutableListOf<Long>()
        val diagnostics = mutableListOf<String>()
        var state: DeviceState = DeviceState.DISCONNECTED
            private set

        private val driver = object : GattDriver {
            override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                submitted += operation
                pending.addLast(Triple(generation, token, operation))
                return true
            }
            override fun close(generation: Long) {
                closed += generation
            }
        }

        val session = DeviceSession(
            DeviceRole.BOOKOO, driver, { now },
            stateChanged = { state = it },
            diagnostic = { diagnostics += it },
            scaleAdapter = customAdapter,
            scaleObservation = { seen += it },
        )

        private fun characteristics(): List<CharacteristicInfo> = buildList {
            add(CharacteristicInfo(requireNotNull(customAdapter.writeEndpoint), write = writeHasPropertyWrite, writeWithoutResponse = writeHasPropertyWnr, notify = false, indicate = false, read = false))
            add(CharacteristicInfo(requireNotNull(customAdapter.notifyEndpoint), write = false, writeWithoutResponse = false, notify = true, indicate = false, read = false))
            if (includeIdentityChars) {
                for (ep in customAdapter.preSubscribeReadEndpoints) {
                    add(CharacteristicInfo(ep, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = identityReadable))
                }
            }
            customAdapter.batteryReadEndpoint?.let { ep ->
                add(CharacteristicInfo(ep, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true))
            }
        }

        private fun completeOne() {
            val (g, t, op) = pending.removeFirst()
            val result: OperationResult = when (op) {
                is GattOperation.Discover -> OperationResult.Success(characteristics())
                is GattOperation.Read -> when (op.endpoint) {
                    adapter.modelEndpoint -> OperationResult.Success(readBytes = model.toByteArray(Charsets.US_ASCII))
                    adapter.firmwareEndpoint -> if (failFirmwareRead) OperationResult.Failed("GATT read timeout")
                        else OperationResult.Success(readBytes = firmware.toByteArray(Charsets.US_ASCII))
                    else -> OperationResult.Failed("GATT read timeout")
                }
                else -> OperationResult.Success()
            }
            session.onComplete(g, t, result)
        }

        fun pump(maxSteps: Int = 40) {
            repeat(maxSteps) {
                if (state in listOf(DeviceState.READY, DeviceState.FAILED, DeviceState.UNSUPPORTED)) return
                if (pending.isEmpty()) {
                    now += 200
                    session.tick()
                    if (pending.isEmpty()) return
                } else {
                    completeOne()
                }
            }
        }

        fun bootToReady() {
            session.connect("C0:FF:EE:12:34:56")
            pump()
            assertEquals(DeviceState.SYNCHRONIZING, state)
            notify(weightFrame(tenthsGram = 106))
            assertEquals(DeviceState.READY, state)
        }

        fun completePending() {
            while (pending.isNotEmpty()) completeOne()
        }

        fun notify(bytes: ByteArray) {
            session.onNotification(session.generation, requireNotNull(customAdapter.notifyEndpoint), bytes, now)
        }

        fun writes(): List<GattOperation.Write> = submitted.filterIsInstance<GattOperation.Write>()
    }

    @Test fun happyPathReadsIdentitySubscribesWithZeroInitWritesAndNeverReadsBattery() {
        val f = Fixture()
        f.bootToReady()

        assertTrue(f.submitted.indexOf(GattOperation.Read(f.adapter.modelEndpoint)) <
            f.submitted.indexOf(GattOperation.Read(f.adapter.firmwareEndpoint)))
        assertTrue(f.submitted.indexOf(GattOperation.Read(f.adapter.firmwareEndpoint)) <
            f.submitted.indexOfFirst { it is GattOperation.Subscribe })
        // P0-2a & P0-4: Zero writes on init and zero battery reads.
        assertEquals(2, f.submitted.count { it is GattOperation.Read })
        assertTrue(f.writes().isEmpty())

        assertEquals(1, f.seen.size)
        val sample = f.seen.single()
        assertEquals(1060, sample.hundredthsGram)
        assertNull(sample.batteryPercent)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT, sample.evidence)
        assertTrue(sample.eligibleForTargetWeight)
        assertFalse(sample.eligibleForControl)

        // 0x80 bit is a valid gram weight frame (never sets scaleNonGramUnit).
        f.now += 100
        f.notify(weightFrame(tenthsGram = 123, statusLow = 0x80))
        assertEquals(DeviceState.READY, f.state)
        assertNull(f.session.scaleNonGramUnit)
        assertEquals(1230, f.seen.last().hundredthsGram)

        // Non-0x01 command frame of short length is ignored without losing READY.
        f.now += 100
        f.notify(byteArrayOf(0x10, 0x02, 0x00, 0x00))
        assertEquals(DeviceState.READY, f.state)
    }

    @Test fun tareSendsExactCommandWithResponseOnlyWhenReady() {
        val f = Fixture()
        var tareResult: OperationResult? = null
        f.session.tare({ true }) { tareResult = it }
        assertTrue(f.writes().isEmpty())
        assertTrue(tareResult.toString().contains("device not ready"))

        tareResult = null
        f.bootToReady()
        assertTrue(f.writes().isEmpty())
        f.now += 200
        f.session.tare({ true }) { tareResult = it }
        assertEquals(1, f.writes().size)
        assertEquals("6c020300", f.writes().single().bytes.toHex())
        assertTrue(f.writes().single().withResponse)
        assertNull(tareResult)
        f.completePending()
        assertTrue(tareResult is OperationResult.Success)
    }

    @Test fun oldFirmwareBecomesPermanentUnsupportedAndDisablesReconnectPolicy() {
        val old = Fixture(firmware = "053.23")
        val reconnect = ReconnectPolicy()
        reconnect.foreground(1_000L, hasRememberedScale = true)
        assertTrue(reconnect.recoveryEnabled)

        old.session.connect("C0:FF:EE:12:34:56")
        old.pump()
        // P0-1: Permanent incompatibility transitions to UNSUPPORTED, closes GATT, retains scaleFailureReason.
        assertEquals(DeviceState.UNSUPPORTED, old.state)
        assertTrue(old.closed.isNotEmpty())
        assertTrue(old.session.scaleFailureReason!!.startsWith("lumicurve unsupported"))
        assertTrue(old.submitted.none { it is GattOperation.Subscribe || it is GattOperation.Write })

        // ReconnectPolicy permanently disables auto-reconnect across foreground cycles.
        reconnect.observeScaleState(2_000L, old.state)
        assertFalse(reconnect.recoveryEnabled)
        assertFalse(reconnect.shouldAttempt(10_000L, scaleReady = false))
        reconnect.background()
        reconnect.foreground(20_000L, hasRememberedScale = true)
        assertFalse(reconnect.recoveryEnabled)
        assertFalse(reconnect.shouldAttempt(25_000L, scaleReady = false))

        // Transient read failure stays FAILED (retryable), NOT UNSUPPORTED.
        val transientRead = Fixture(failFirmwareRead = true)
        transientRead.session.connect("C0:FF:EE:12:34:56")
        transientRead.pump()
        assertEquals(DeviceState.FAILED, transientRead.state)
        assertTrue(transientRead.submitted.none { it is GattOperation.Subscribe })

        // Engineering sample CK850 306.23 remains supported.
        val eng = Fixture(model = "CK850", firmware = "306.23")
        eng.bootToReady()
        assertEquals(DeviceState.READY, eng.state)
    }

    @Test fun discoveryEnforcesReadPropertyOnIdentityAndWriteWithResponseOnFff1() {
        // P1-4: Unreadable identity characteristic fails at discovery before any Read/Subscribe.
        val unreadableIdentity = Fixture(identityReadable = false)
        unreadableIdentity.session.connect(mac)
        unreadableIdentity.pump()
        assertEquals(DeviceState.FAILED, unreadableIdentity.state)
        assertTrue(unreadableIdentity.submitted.none { it is GattOperation.Read || it is GattOperation.Subscribe })

        // P1-4: Missing identity characteristic fails at discovery.
        val missingIdentity = Fixture(includeIdentityChars = false)
        missingIdentity.session.connect(mac)
        missingIdentity.pump()
        assertEquals(DeviceState.FAILED, missingIdentity.state)
        assertTrue(missingIdentity.submitted.none { it is GattOperation.Read || it is GattOperation.Subscribe })

        // P1-4: FFF1 with only writeWithoutResponse (PROPERTY_WRITE missing) fails at discovery.
        val wnrOnly = Fixture(writeHasPropertyWrite = false, writeHasPropertyWnr = true)
        wnrOnly.session.connect(mac)
        wnrOnly.pump()
        assertEquals(DeviceState.FAILED, wnrOnly.state)
        assertTrue(wnrOnly.submitted.none { it is GattOperation.Read || it is GattOperation.Subscribe || it is GattOperation.Write })
    }

    @Test fun disconnectNonBasicMalformedAndOverloadAllRevokeReadyAndStopWeightedExtraction() {
        data class RevocationCase(val name: String, val expectedState: DeviceState, val trigger: (Fixture) -> Unit)
        val cases = listOf(
            RevocationCase("disconnect", DeviceState.FAILED) { f ->
                f.session.onDisconnected(f.session.generation, "GATT disconnected: 8")
            },
            RevocationCase("non-basic-mode", DeviceState.FAILED) { f ->
                f.notify(weightFrame(tenthsGram = 200, statusLow = 0x02))
            },
            RevocationCase("malformed-14b-frame", DeviceState.SYNCHRONIZING) { f ->
                f.notify(weightFrame(tenthsGram = 200, size = 14))
            },
            RevocationCase("malformed-18b-frame", DeviceState.SYNCHRONIZING) { f ->
                f.notify(weightFrame(tenthsGram = 200, size = 18))
            },
            RevocationCase("malformed-length-field", DeviceState.SYNCHRONIZING) { f ->
                f.notify(weightFrame(tenthsGram = 200, size = 16, lengthField = 12))
            },
            RevocationCase("overload-0x40", DeviceState.SYNCHRONIZING) { f ->
                f.notify(weightFrame(tenthsGram = 200, statusLow = 0x40))
            },
        )

        for (case in cases) {
            var stopCalls = 0
            var sampleSerial = 0L
            lateinit var controller: ExtractionController
            val f = Fixture()
            val scaleControl = object : ScaleControl {
                override val ready: Boolean get() = f.session.state == DeviceState.READY
                override val startAllowed: Boolean get() = ready
                override val capabilities: ScaleCapabilities get() = f.session.scaleCapabilities
                override fun tare(beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                    f.session.tare(beforeDispatch, done)
                }
            }
            val coffeeControl = object : CoffeeControl {
                override val ready = true
                override fun prepareStart(parameters: StartParameters) = true
                override fun startConditionsValid(parameters: StartParameters) = true
                override fun start(parameters: StartParameters, beforeDispatch: () -> Boolean, done: (OperationResult) -> Unit) {
                    done(OperationResult.Success())
                }
                override fun stop(done: (OperationResult) -> Unit) {
                    stopCalls++
                    done(OperationResult.Success())
                }
            }
            controller = ExtractionController(coffeeControl, scaleControl, { f.now }, { sampleSerial })

            // Boot to READY and feed the initial fresh observation before starting a target-weight extraction.
            f.bootToReady()
            controller.weight(f.seen.last().also { sampleSerial++ })
            val params = StartParameters(
                pressureLogic = true, variableFlowLogic = false, segmentCount = 2, slot = 1,
                temperatureC = 92, maximumWaterMl = 100, firstSegmentFlowMode = false, preinfusionSeconds = 3,
                target1 = 20, target2 = 90, target3 = 0, target4 = 0,
                firstFlowTenths = 30, firstDurationSeconds = 5, secondFlowTenths = 20,
                thirdFlowTenths = 0, fourthFlowTenths = 0,
            )
            assertTrue(case.name, controller.start(params, targetHundredthsGram = 3600, compensationHundredthsGram = 0))
            assertEquals(case.name, ExtractionState.STARTING, controller.state)
            f.completePending() // tare write completes
            f.now += 100
            f.notify(weightFrame(tenthsGram = 0))
            controller.weight(f.seen.last().also { sampleSerial++ })
            assertEquals(case.name, ExtractionState.RUNNING, controller.state)

            val observationsBefore = f.seen.size
            f.now += 200
            case.trigger(f)
            assertEquals(case.name, case.expectedState, f.state)
            assertEquals(case.name, observationsBefore, f.seen.size)
            // Mirror NativeDeviceHub: leaving READY immediately revokes scale trust in ExtractionController.
            if (f.state != DeviceState.READY) controller.scaleDisconnected()
            assertEquals(case.name, ExtractionState.STOP_REQUESTED, controller.state)
            assertEquals(case.name, StopReason.SCALE_UNAVAILABLE, controller.stopReason)
            assertEquals(case.name, 1, stopCalls)
        }
    }

    @Test fun decoupledOptionalBatteryReadRunsWithoutPreSubscribeEndpointsAndSurvivesDriverTimeout() {
        val batteryEp = Endpoint("0000180f-0000-1000-8000-00805f9b34fb", "00002a19-0000-1000-8000-00805f9b34fb")
        val batteryOnlyAdapter = object : ScaleProtocolAdapter by BookooScaleProtocolAdapter {
            override val id = "battery-only-test"
            override val initializationCommands: List<TimedCommand> = emptyList()
            override val preSubscribeReadEndpoints: List<Endpoint> = emptyList()
            override val batteryReadEndpoint: Endpoint = batteryEp
        }
        val f = Fixture(customAdapter = batteryOnlyAdapter)
        f.session.connect(mac)
        f.pump()
        // Optional battery read was attempted even though preSubscribeReadEndpoints is empty,
        // and its driver-level timeout ("GATT read timeout") did NOT kill the connection!
        assertTrue(f.submitted.any { it == GattOperation.Read(batteryEp) })
        assertTrue(f.submitted.any { it is GattOperation.Subscribe })
        assertEquals(DeviceState.SYNCHRONIZING, f.state)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
