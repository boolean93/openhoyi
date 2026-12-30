package io.openhoyi.session

import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.LumicurveCodec
import io.openhoyi.protocol.LumicurveFrame
import io.openhoyi.protocol.ScaleEvidence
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
    ): ByteArray {
        val b = ByteArray(size)
        b[0] = command.toByte()
        b[1] = (size - 2).toByte()
        b[2] = statusLow.toByte()
        b[3] = 0
        b[4] = (seconds and 0xFF).toByte()
        b[5] = ((seconds ushr 8) and 0xFF).toByte()
        val raw = tenthsGram
        b[6] = (raw and 0xFF).toByte()
        b[7] = ((raw ushr 8) and 0xFF).toByte()
        b[8] = ((raw ushr 16) and 0xFF).toByte()
        b[9] = ((raw ushr 24) and 0xFF).toByte()
        return b
    }

    @Test fun advertisementParsingUsesUniqueManufacturerPayloadAndExactMac() {
        val raw = adRecord(payload(battery = 88, mode = 0))
        val adv = LumicurveCodec.parseAdvertisement("LC-3456", mac, raw)!!
        assertEquals(88, adv.batteryPercent)
        assertEquals(mac, adv.macAddress)
        assertEquals(0, adv.mode)
        assertTrue(adv.isBasicMode)

        // SparseArray fallback: Android keys by battery | (MAC0 << 8) with 18-byte remainder.
        val p = payload(battery = 71)
        val companyId = 71 or ((p[1].toInt() and 0xFF) shl 8)
        val sparse = LumicurveCodec.parseAdvertisement("lc-3456", mac.lowercase(), null, listOf(companyId to p.copyOfRange(2, 20)))!!
        assertEquals(71, sparse.batteryPercent)
        assertTrue(sparse.isBasicMode)

        // Non-LC names still require the exact MAC embedded in payload.
        assertTrue(LumicurveCodec.parseAdvertisement("MAVO LUMICURVE", mac, adRecord(payload()))!!.isBasicMode)
        assertTrue(LumicurveCodec.parseAdvertisement("CK850", mac, adRecord(payload()))!!.isBasicMode)
    }

    @Test fun advertisementRejectsWrongMacBadBatteryDuplicateAdAndNonBasicModes() {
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
        // MAVO non-scale appliances and unrelated names never match.
        assertFalse(LumicurveCodec.nameMatchesPeripheral("MAVO Grinder", mac))
        assertFalse(LumicurveCodec.nameMatchesPeripheral("LC-3456 extra", mac))
        assertFalse(LumicurveCodec.isCandidateName("MAVO"))
    }

    @Test fun identityGateRequiresExactModelAndMinimumFirmware() {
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

        assertEquals("CK850", LumicurveCodec.decodeIdentityText(byteArrayOf('C'.code.toByte(), 'K'.code.toByte(), '8'.code.toByte(), '5'.code.toByte(), '0'.code.toByte(), 0, 0)))
        assertEquals("053.24", LumicurveCodec.decodeIdentityText("053.24\u0000".toByteArray(Charsets.US_ASCII)))
    }

    @Test fun frameDecodingCoversScaleUnitsLengthsStatusBitsAndIgnoredCommands() {
        val w = LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, seconds = 45))
        assertEquals(LumicurveFrame.Weight(1060, 45), w)
        assertEquals(LumicurveFrame.Weight(-360, 12), LumicurveCodec.decodeFrame(weightFrame(tenthsGram = -36)))
        assertEquals(LumicurveFrame.Weight(1060, 12), LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, size = 14)))
        assertEquals(LumicurveFrame.Weight(1060, 12), LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 106, size = 18)))
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(size = 15)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(byteArrayOf(1, 9, 0, 0)) is LumicurveFrame.Malformed)
        assertTrue(LumicurveCodec.decodeFrame(weightFrame(tenthsGram = 10_000_000)) is LumicurveFrame.Malformed)

        assertEquals(LumicurveFrame.IgnoredCommand(0x10), LumicurveCodec.decodeFrame(weightFrame(command = 0x10)))
        assertEquals(LumicurveFrame.OverloadOrUnstable, LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x40)))
        assertEquals(LumicurveFrame.NonGramUnit, LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x80)))
        assertEquals(LumicurveFrame.NonBasicMode(2), LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x02)))
        assertEquals(LumicurveFrame.NonBasicMode(3), LumicurveCodec.decodeFrame(weightFrame(statusLow = 0x43)))
    }

    @Test fun adapterCapabilitiesEvidenceAndWriteWhitelistMatchSafetyContract() {
        val adapter = LumicurveScaleProtocolAdapter
        assertEquals("lumicurve", adapter.id)
        assertFalse(adapter.transportVerified)
        assertTrue(adapter.documentedTransport)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT, adapter.observationEvidence)
        val c = adapter.capabilities
        assertTrue(c.weight && c.tare && c.battery && c.automaticTare && c.protocolSupportedWeightControl && c.unitVerified)
        assertFalse(c.deviceFlow || c.deviceTimer || c.validatedWeightControl || c.softwareTare)
        assertTrue(c.supportsTargetWeight)
        val identityChars = listOf(
            CharacteristicInfo(adapter.modelEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true),
            CharacteristicInfo(adapter.firmwareEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true),
        )
        assertNull(adapter.verifyIdentity(mapOf(adapter.modelEndpoint to "CK850".toByteArray(), adapter.firmwareEndpoint to "053.24".toByteArray()), identityChars))
        assertNotNull(adapter.verifyIdentity(mapOf(adapter.modelEndpoint to "CK850".toByteArray(), adapter.firmwareEndpoint to "053.24".toByteArray()), emptyList()))

        assertTrue(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, LumicurveCodec.tareBytes(), true)))
        assertTrue(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, LumicurveCodec.setGramsBytes(), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, LumicurveCodec.tareBytes(), false)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("6C020200"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("6C020201"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.writeEndpoint, hex("6C020202"), true)))
        assertFalse(adapter.permitsWrite(GattOperation.Write(adapter.notifyEndpoint, LumicurveCodec.tareBytes(), true)))
    }

    private inner class Fixture(
        val model: String = "CK850",
        val firmware: String = "053.24",
        val includeIdentityChars: Boolean = true,
        val failBatteryRead: Boolean = false,
    ) {
        val adapter = LumicurveScaleProtocolAdapter
        var now = 10_000L
        val submitted = mutableListOf<GattOperation>()
        private val pending = ArrayDeque<Triple<Long, Long, GattOperation>>()
        val seen = mutableListOf<io.openhoyi.protocol.ScaleObservation>()
        val closed = mutableListOf<Long>()
        val diagnostics = mutableListOf<String>()
        var state: DeviceState = DeviceState.DISCONNECTED
            private set
        var battery: Int? = 77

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
            scaleAdapter = adapter,
            scaleObservation = { seen += it },
        )

        private fun characteristics(): List<CharacteristicInfo> = buildList {
            add(CharacteristicInfo(adapter.writeEndpoint, write = true, writeWithoutResponse = false, notify = false, indicate = false, read = false))
            add(CharacteristicInfo(adapter.notifyEndpoint, write = false, writeWithoutResponse = false, notify = true, indicate = false, read = false))
            if (includeIdentityChars) {
                add(CharacteristicInfo(adapter.modelEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true))
                add(CharacteristicInfo(adapter.firmwareEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true))
            }
            if (battery != null) {
                add(CharacteristicInfo(adapter.batteryReadEndpoint, write = false, writeWithoutResponse = false, notify = false, indicate = false, read = true))
            }
        }

        private fun completeOne() {
            val (g, t, op) = pending.removeFirst()
            val result: OperationResult = when (op) {
                is GattOperation.Discover -> OperationResult.Success(characteristics())
                is GattOperation.Read -> when (op.endpoint) {
                    adapter.modelEndpoint -> OperationResult.Success(readBytes = model.toByteArray(Charsets.US_ASCII))
                    adapter.firmwareEndpoint -> OperationResult.Success(readBytes = firmware.toByteArray(Charsets.US_ASCII))
                    adapter.batteryReadEndpoint -> if (failBatteryRead) OperationResult.Failed("battery read unsupported")
                        else OperationResult.Success(readBytes = byteArrayOf(battery!!.toByte()))
                    else -> OperationResult.Failed("unexpected read")
                }
                else -> OperationResult.Success()
            }
            session.onComplete(g, t, result)
        }

        fun pump(maxSteps: Int = 40) {
            repeat(maxSteps) {
                if (state == DeviceState.READY || state == DeviceState.FAILED) return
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
            session.onNotification(session.generation, adapter.notifyEndpoint, bytes, now)
        }

        fun writes(): List<GattOperation.Write> = submitted.filterIsInstance<GattOperation.Write>()
    }

    @Test fun happyPathReadsIdentityBeforeSubscribeInitsGramsStreamsWeightAndTaresWithResponse() {
        val f = Fixture()
        f.bootToReady()

        assertTrue(f.submitted.indexOf(GattOperation.Read(f.adapter.modelEndpoint)) <
            f.submitted.indexOf(GattOperation.Read(f.adapter.firmwareEndpoint)))
        assertTrue(f.submitted.indexOf(GattOperation.Read(f.adapter.firmwareEndpoint)) <
            f.submitted.indexOf(GattOperation.Read(f.adapter.batteryReadEndpoint)))
        assertTrue(f.submitted.indexOf(GattOperation.Read(f.adapter.batteryReadEndpoint)) < f.submitted.indexOfFirst { it is GattOperation.Subscribe })
        assertTrue(f.submitted.indexOfFirst { it is GattOperation.Subscribe } < f.submitted.indexOfFirst { it is GattOperation.Write })

        assertEquals("64020100", f.writes().first().bytes.toHex())
        assertTrue(f.writes().first().withResponse)
        assertEquals(1, f.seen.size)
        val sample = f.seen.single()
        assertEquals(1060, sample.hundredthsGram)
        assertEquals(77, sample.batteryPercent)
        assertEquals(ScaleEvidence.DOCUMENTED_TRANSPORT, sample.evidence)
        assertTrue(sample.eligibleForTargetWeight)
        assertFalse(sample.eligibleForControl)

        // In non-Basic mode on FFF3 a status change after ready must reject and disconnect.
        f.notify(weightFrame(tenthsGram = 200, statusLow = 1))
        assertEquals(DeviceState.FAILED, f.state)
        assertTrue(f.session.scaleFailureReason!!.startsWith("lumicurve non-basic mode"))
        assertTrue(f.closed.isNotEmpty())
    }

    @Test fun tareSendsExactCommandWithResponseOnlyWhenReady() {
        val f = Fixture()
        var tareResult: OperationResult? = null
        f.session.tare({ true }) { tareResult = it }
        assertFalse(f.writes().any { it.bytes.toHex() == "6c020300" })

        assertTrue(tareResult.toString().contains("device not ready"))
        tareResult = null
        f.bootToReady()
        tareResult = null
        f.now += 200
        f.session.tare({ true }) { tareResult = it }
        assertEquals(2, f.writes().size)
        assertEquals("6c020300", f.writes().last().bytes.toHex())
        assertTrue(f.writes().last().withResponse)
        assertNull(tareResult)
        f.completePending()
        assertTrue(tareResult is OperationResult.Success)
    }

    @Test fun oldFirmwareFailsBeforeSubscribeOrWriteAndBatteryReadFailureIsNonFatal() {
        val old = Fixture(firmware = "053.23")
        old.session.connect("C0:FF:EE:12:34:56")
        old.pump()
        assertEquals(DeviceState.FAILED, old.state)
        assertTrue(old.session.scaleFailureReason!!.startsWith("lumicurve unsupported"))
        assertTrue(old.submitted.none { it is GattOperation.Subscribe || it is GattOperation.Write })

        val eng = Fixture(model = "CK850", firmware = "306.23")
        eng.bootToReady()
        assertEquals(DeviceState.READY, eng.state)

        val noBattery = Fixture(failBatteryRead = true)
        noBattery.bootToReady()
        assertEquals(null, noBattery.seen.single().batteryPercent)

        val missing = Fixture(includeIdentityChars = false)
        missing.session.connect("C0:FF:EE:12:34:56")
        missing.pump()
        assertEquals(DeviceState.FAILED, missing.state)
        assertTrue(missing.writes().isEmpty())
        assertTrue(missing.submitted.none { it is GattOperation.Subscribe })
    }

    @Test fun overloadInvalidatesCurrentReadingUntilFreshBasicWeightArrives() {
        val f = Fixture()
        f.bootToReady()
        f.now += 100
        f.notify(weightFrame(tenthsGram = 999, statusLow = 0x40))
        assertEquals(DeviceState.SYNCHRONIZING, f.state)
        assertEquals(1, f.seen.size)
        f.now += 100
        f.notify(weightFrame(tenthsGram = 107))
        assertEquals(DeviceState.READY, f.state)
        assertEquals(1070, f.seen.last().hundredthsGram)

        // Non-basic while synchronizing still rejects immediately.
        f.now += 100
        f.notify(weightFrame(tenthsGram = 107, statusLow = 3))
        assertEquals(DeviceState.FAILED, f.state)
        assertTrue(f.session.scaleFailureReason!!.startsWith("lumicurve non-basic mode"))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
