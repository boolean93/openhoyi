package io.openhoyi.printer.marklife

import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

class MarklifeP50ProtocolTest {
    private class FakeP50Transport(
        override val maxWriteChunkBytes: Int = 128,
        override val hasNotifyChannel: Boolean = true,
        private val onWriteHook: (FakeP50Transport, ByteArray, Int) -> Unit = { _, _, _ -> },
    ) : LabelPrinterTransport {
        override val transportKind: TransportKind = TransportKind.BLE_GATT
        override val acksDataFrames: Boolean = false
        override var isConnected: Boolean = true

        val writes = mutableListOf<Pair<ByteArray, Boolean>>()
        val rx = Channel<ByteArray>(Channel.UNLIMITED)

        fun pushNotify(vararg bytes: Int) {
            rx.trySend(ByteArray(bytes.size) { bytes[it].toByte() })
        }

        override suspend fun connect(address: String, timeoutMs: Long) {
            isConnected = true
        }

        override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
            if (!isConnected) throw PrinterError.Disconnected()
            val copy = bytes.copyOf()
            writes += copy to withResponse
            onWriteHook(this, copy, writes.size)
        }

        override suspend fun readNext(timeoutMs: Long): ByteArray? =
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { rx.receive() }

        override fun tryReadNext(): ByteArray? = rx.tryReceive().getOrNull()

        override fun drainInput() {
            while (rx.tryReceive().isSuccess) {
                // discard
            }
        }

        override suspend fun disconnect() {
            isConnected = false
        }
    }

    private fun fastTuning(
        initialWaitMs: Long = 20L,
        bleProbeWaitMs: Long = 20L,
        firstPktWaitMs: Long = 20L,
        creditTimeoutMs: Long = 200L,
    ) = MarklifeHardwareTuning(
        flowControlInterPacketDelayMs = 0L,
        fallbackInterPacketDelayMs = 0L,
        initialCreditWaitMs = initialWaitMs,
        bleModeProbeWaitMs = bleProbeWaitMs,
        firstPacketProbeWaitMs = firstPktWaitMs,
        creditWaitTimeoutMs = creditTimeoutMs,
        interCopyDelayMs = 0L,
        postJobDisconnectDelayMs = 0L,
    )

    @Test
    fun capabilitiesAndMetadataMatchEphemeralBleSpec() = runBlocking {
        val proto = MarklifeP50Protocol(tuning = fastTuning())
        assertEquals(MarklifeP50Protocol.PROTOCOL_ID, proto.protocolId)
        assertEquals(LabelPrinterFamily.MARKLIFE_P50S, proto.family)
        assertEquals(PrinterConnectionPolicy.EPHEMERAL_PER_JOB, proto.capabilities.connectionPolicy)
        assertFalse(proto.capabilities.supportsRfid)
        assertFalse(proto.capabilities.supportsBatteryQuery)
        assertFalse(proto.capabilities.supportsClassicRfcomm)
        assertTrue(proto.capabilities.supportsHorizontalOffset)

        val transport = FakeP50Transport()
        val info = proto.handshake(transport)
        assertEquals(MarklifeP50Protocol.DEFAULT_MODEL_HINT, info.modelHint)
        val status = proto.queryStatus(transport)
        assertNull(status.batteryPercent)
        val media = proto.queryMedia(transport, SupvanMediaCatalog.SPEC_40x30)
        assertTrue(media is DetectedMedia.UnsupportedByPrinter)
        // Zero unverified §6 commands transmitted during handshake/query
        assertTrue(transport.writes.isEmpty())
    }

    @Test
    fun packMsbRightAlignedCovers40mm30mm48mm50mmFineOffsetAndMinHeight() {
        // 1. 40mm (320 dots) -> +64 left offset, MSB-first (leftmost pixel = bit 7)
        val bmp40 = MonoBitmap(320, 120)
        bmp40.set(0, 0, true) // destX = 64 -> byte 8, bit 7 (0x80)
        bmp40.set(319, 0, true) // destX = 383 -> byte 47, bit 0 (0x01)
        val packed40 = MarklifeP50Codec.packMsbRightAligned(bmp40)
        assertEquals(48, packed40.widthBytes)
        assertEquals(120, packed40.heightDots)
        assertEquals(64, packed40.appliedLeftOffsetDots)
        assertEquals(0x80.toByte(), packed40.data[8])
        assertEquals(0x01.toByte(), packed40.data[47])
        assertEquals(0x00.toByte(), packed40.data[0])

        // 2. 30mm (240 dots) -> +144 left offset
        val bmp30 = MonoBitmap(240, 120).apply { set(0, 0, true) }
        val packed30 = MarklifeP50Codec.packMsbRightAligned(bmp30)
        assertEquals(144, packed30.appliedLeftOffsetDots)
        assertEquals(0x80.toByte(), packed30.data[18]) // 144 / 8 = 18

        // 3. 48mm (384 dots) -> 0 left offset
        val bmp48 = MonoBitmap(384, 120).apply { set(0, 0, true) }
        val packed48 = MarklifeP50Codec.packMsbRightAligned(bmp48)
        assertEquals(0, packed48.appliedLeftOffsetDots)
        assertEquals(0x80.toByte(), packed48.data[0])

        // 4. 50mm (400 dots) -> centered crop (-8 dots: x=0..7 & x=392..399 cropped; x=8 -> destX=0, x=391 -> destX=383)
        val bmp50 = MonoBitmap(400, 120).apply {
            set(7, 0, true)
            set(8, 0, true)
            set(391, 0, true)
            set(392, 0, true)
        }
        val packed50 = MarklifeP50Codec.packMsbRightAligned(bmp50)
        assertEquals(-8, packed50.appliedLeftOffsetDots)
        assertEquals(0x80.toByte(), packed50.data[0])
        assertEquals(0x01.toByte(), packed50.data[47])

        // 5. Fine horizontal offset (-8 dots on 40mm -> leftOffset = 56 -> byte 7, bit 7)
        val shifted = MarklifeP50Codec.packMsbRightAligned(bmp40, horizontalOffsetDots = -8)
        assertEquals(56, shifted.appliedLeftOffsetDots)
        assertEquals(0x80.toByte(), shifted.data[7])
        assertEquals(0x00.toByte(), shifted.data[8])

        // 6. Defensive minimum height padding (< 100 dots padded to 100 dots at bottom)
        val tiny = MonoBitmap(320, 40).apply { set(0, 39, true) }
        val padded = MarklifeP50Codec.packMsbRightAligned(tiny)
        assertEquals(100, padded.heightDots)
        assertEquals(48 * 100, padded.data.size)
        assertEquals(0x80.toByte(), padded.data[39 * 48 + 8])
        // Bottom padding rows (40..99) must be pure white (0x00)
        for (i in 40 * 48 until 100 * 48) {
            assertEquals(0x00.toByte(), padded.data[i])
        }
    }

    @Test
    fun jobStreamOrderPaperTypesAndUnverifiedCommandsOmitted() {
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)

        fun verifyPaperType(spec: LabelPaperSpec, expectedCode: Byte) {
            val stream = MarklifeP50Codec.buildPrintJobStream(bmp, PrintJobConfig(paperSpec = spec))
            // [0..3]: 1F 80 01 <paperCode>
            assertArrayEquals(byteArrayOf(0x1F, 0x80.toByte(), 0x01, expectedCode), stream.copyOfRange(0, 4))
            // [4..7]: 1F C0 01 00 (start job)
            assertArrayEquals(MarklifeP50Codec.CMD_JOB_START, stream.copyOfRange(4, 8))
            // [8..10]: 1F 11 51 (align start)
            assertArrayEquals(MarklifeP50Codec.CMD_ALIGN_START, stream.copyOfRange(8, 11))
            // [11..20]: 1F 10 | widthBytes BE16 (48) | heightDots BE16 (240) | compLen BE32
            assertEquals(0x1F.toByte(), stream[11])
            assertEquals(0x10.toByte(), stream[12])
            val widthBytes = ((stream[13].toInt() and 0xFF) shl 8) or (stream[14].toInt() and 0xFF)
            val heightDots = ((stream[15].toInt() and 0xFF) shl 8) or (stream[16].toInt() and 0xFF)
            val compLen = ((stream[17].toInt() and 0xFF) shl 24) or
                ((stream[18].toInt() and 0xFF) shl 16) or
                ((stream[19].toInt() and 0xFF) shl 8) or
                (stream[20].toInt() and 0xFF)
            assertEquals(48, widthBytes)
            assertEquals(240, heightDots)
            assertEquals(21 + compLen + 7, stream.size)

            // Verify zlib payload CMF == 0x28 and inflates to exact raster
            val zlib = stream.copyOfRange(21, 21 + compLen)
            assertEquals(ZlibWindow10Encoder.ZLIB_CMF, zlib[0])
            val inflated = ByteArray(widthBytes * heightDots)
            val inflater = Inflater()
            try {
                inflater.setInput(zlib)
                assertEquals(inflated.size, inflater.inflate(inflated))
                assertTrue(inflater.finished())
            } finally {
                inflater.end()
            }

            // Tail: 1F C0 01 01 (end job) + 1F 11 50 (feed tear)
            val tailOffset = 21 + compLen
            assertArrayEquals(MarklifeP50Codec.CMD_JOB_END, stream.copyOfRange(tailOffset, tailOffset + 4))
            assertArrayEquals(MarklifeP50Codec.CMD_FEED_TEAR, stream.copyOfRange(tailOffset + 4, tailOffset + 7))
        }

        verifyPaperType(SupvanMediaCatalog.SPEC_40x30, MarklifeP50Codec.PAPER_CODE_GAP)
        verifyPaperType(SupvanMediaCatalog.SPEC_50x30_CONTINUOUS, MarklifeP50Codec.PAPER_CODE_CONTINUOUS)
        verifyPaperType(
            SupvanMediaCatalog.customSpec(40, 30, LabelPaperType.BLACK_MARK),
            MarklifeP50Codec.PAPER_CODE_BLACK_MARK,
        )
    }

    @Test
    fun flowControlCreditRulesResetOnFourAndAccumulateOtherwise() {
        assertNull(MarklifeP50Codec.parseFlowControlCredit(byteArrayOf(0x02, 0x04)))
        assertNull(MarklifeP50Codec.parseFlowControlCredit(byteArrayOf(0x01, 0x00)))
        assertNull(MarklifeP50Codec.parseFlowControlCredit(byteArrayOf(0x01)))
        assertEquals(4, MarklifeP50Codec.parseFlowControlCredit(byteArrayOf(0x01, 0x04)))
        assertEquals(2, MarklifeP50Codec.parseFlowControlCredit(byteArrayOf(0x01, 0x02)))

        // n == 4 resets to 4 instead of adding; other values accumulate
        assertEquals(4, MarklifeP50Codec.applyCreditUpdate(currentCredits = 2, creditValue = 4))
        assertEquals(3, MarklifeP50Codec.applyCreditUpdate(currentCredits = 1, creditValue = 2))
        assertEquals(2, MarklifeP50Codec.applyCreditUpdate(currentCredits = 1, creditValue = 1))
    }

    @Test
    fun stage1UnsolicitedFlowControlSends90ByteNoResponseChunksAndHandlesMultiCopy() = runBlocking {
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)
        val expectedJob = MarklifeP50Codec.buildPrintJobStream(
            bmp,
            PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_40x30, copies = 2),
        )
        val transport = FakeP50Transport(
            maxWriteChunkBytes = 128,
            hasNotifyChannel = true,
            onWriteHook = { t, _, writeIdx ->
                // Replenish credits periodically (mix of n=1 and n=4 plus unrelated status packet)
                if (writeIdx % 3 == 0) {
                    t.pushNotify(0x99, 0x00) // unrelated packet must be ignored
                    t.pushNotify(0x01, 0x04)
                } else {
                    t.pushNotify(0x01, 0x01)
                }
            },
        )
        // Unsolicited initial credit packet upon subscription
        transport.pushNotify(0x01, 0x04)

        val phases = mutableListOf<PrintProgress>()
        val proto = MarklifeP50Protocol(tuning = fastTuning())
        proto.printBitmap(
            transport = transport,
            bitmap = bmp,
            config = PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_40x30, copies = 2),
            onProgress = { phases += it },
        )

        // All writes must use Write Without Response and be <= 90 bytes
        assertTrue(transport.writes.isNotEmpty())
        assertTrue(transport.writes.all { (_, withResp) -> !withResp })
        assertTrue(transport.writes.all { (chunk, _) -> chunk.size <= 90 })
        // Stage 1 succeeded so 1F B2 00 probe must NOT have been sent
        assertFalse(transport.writes.first().first.contentEquals(MarklifeP50Codec.CMD_BLE_COMM_MODE))

        // Reassembled stream must equal exactly 2 copies of expectedJob
        val reassembled = ByteArrayOutputStream().apply {
            transport.writes.forEach { (chunk, _) -> write(chunk) }
        }.toByteArray()
        assertArrayEquals(expectedJob + expectedJob, reassembled)
        assertEquals(PrintPhase.COMPLETED, phases.last().phase)
        assertEquals(2, phases.last().completedCopies)
    }

    @Test
    fun stage2BleModeProbeWakesSilentFlowControl() = runBlocking {
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_30x20)
        val traces = mutableListOf<String>()
        val transport = FakeP50Transport(
            hasNotifyChannel = true,
            onWriteHook = { t, bytes, _ ->
                if (bytes.contentEquals(MarklifeP50Codec.CMD_BLE_COMM_MODE)) {
                    t.pushNotify(0x01, 0x04)
                } else {
                    t.pushNotify(0x01, 0x01)
                }
            },
        )

        val proto = MarklifeP50Protocol(tuning = fastTuning(), trace = { traces += it })
        proto.printBitmap(transport, bmp, PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_30x20))

        assertTrue(transport.writes.first().first.contentEquals(MarklifeP50Codec.CMD_BLE_COMM_MODE))
        assertTrue(traces.any { it.contains("p50s.flow.probe_ble_mode") })
        assertFalse(traces.any { it.contains("degraded_to_pacing") })
    }

    @Test
    fun stage3SilentFf03DegradesCleanlyToPacingInsteadOfDeadlocking() = runBlocking {
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_30x20)
        val traces = mutableListOf<String>()
        val transport = FakeP50Transport(hasNotifyChannel = true) // never pushes any FF03 packet

        val proto = MarklifeP50Protocol(tuning = fastTuning(), trace = { traces += it })
        proto.printBitmap(transport, bmp, PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_30x20))

        assertTrue(traces.any { it.contains("p50s.flow.degraded_to_pacing") })
        // First write is 1F B2 00 probe; remaining writes assemble full job stream
        val payloadWrites = transport.writes.drop(1)
        val expectedJob = MarklifeP50Codec.buildPrintJobStream(bmp, PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_30x20))
        val reassembled = ByteArrayOutputStream().apply {
            payloadWrites.forEach { (chunk, _) -> write(chunk) }
        }.toByteArray()
        assertArrayEquals(expectedJob, reassembled)
    }

    @Test
    fun absentNotifyChannelUsesFixedPacingWithoutProbesAndRespectsLowMtu() = runBlocking {
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_30x20)
        val traces = mutableListOf<String>()
        val transport = FakeP50Transport(maxWriteChunkBytes = 20, hasNotifyChannel = false)

        val proto = MarklifeP50Protocol(tuning = fastTuning(), trace = { traces += it })
        proto.printBitmap(transport, bmp, PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_30x20))

        assertTrue(traces.any { it.contains("p50s.flow.no_notify_pacing") })
        assertTrue(transport.writes.all { (chunk, withResp) -> !withResp && chunk.size <= 20 })
        val expectedJob = MarklifeP50Codec.buildPrintJobStream(bmp, PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_30x20))
        val reassembled = ByteArrayOutputStream().apply {
            transport.writes.forEach { (chunk, _) -> write(chunk) }
        }.toByteArray()
        assertArrayEquals(expectedJob, reassembled)
    }

    @Test
    fun midTransferCreditStarvationHitsHardTimeoutInsteadOfHanging() = runBlocking {
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x60)
        val transport = FakeP50Transport(hasNotifyChannel = true)
        // Give only 1 credit so chunk 0 sends, then starve chunk 1
        transport.pushNotify(0x01, 0x01)

        val proto = MarklifeP50Protocol(tuning = fastTuning(creditTimeoutMs = 80L))
        try {
            proto.printBitmap(transport, bmp, PrintJobConfig(paperSpec = SupvanMediaCatalog.SPEC_40x60))
            fail("Expected Timeout when FF03 credits stop arriving")
        } catch (err: PrinterError.Timeout) {
            assertEquals("p50s_flow_credit", err.stage)
        }
    }
}
