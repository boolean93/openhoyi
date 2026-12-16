package io.openhoyi.printer.supvan

import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.SupvanHardwareTuning
import io.openhoyi.printer.TransportKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.ArrayDeque

class SupvanT50ProtocolStateMachineTest {
    /** Deterministic in-memory Supvan T50 Pro wire simulator for full state-machine testing. */
    private class FakeT50Transport(
        override val transportKind: TransportKind = TransportKind.BLE_GATT,
        override val acksDataFrames: Boolean = false,
        var coverOpen: Boolean = false,
        var failPaperOutOnCopy: Int? = null,
        var simulateBufFullPolls: Int = 0,
        var hasRfidChip: Boolean = true,
        var remainingLabels: Int = 142,
    ) : LabelPrinterTransport {
        override val maxWriteChunkBytes: Int = 128
        override var isConnected: Boolean = true

        private val rxQueue = ArrayDeque<ByteArray>()
        private var writeBuf = ByteArray(0)
        private var printing = false
        private var copiesStarted = 0
        private var remainingBufFullPolls = 0
        val receivedCommands = mutableListOf<Int>()
        val receivedDataFrames = mutableListOf<ByteArray>()
        var stopPrintCount = 0
        var provisionedRfidRecord: ByteArray? = null

        override suspend fun connect(address: String, timeoutMs: Long) {
            isConnected = true
        }

        override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
            if (!isConnected) throw PrinterError.Disconnected()
            val merged = ByteArray(writeBuf.size + bytes.size)
            System.arraycopy(writeBuf, 0, merged, 0, writeBuf.size)
            System.arraycopy(bytes, 0, merged, writeBuf.size, bytes.size)
            writeBuf = merged

            while (writeBuf.size >= 4 && writeBuf[0] == Supvan7E5ACodec.MAGIC_1 && writeBuf[1] == Supvan7E5ACodec.MAGIC_2) {
                val totalLen = 4 + ((writeBuf[2].toInt() and 0xFF) or ((writeBuf[3].toInt() and 0xFF) shl 8))
                if (writeBuf.size < totalLen) break
                val frame = writeBuf.copyOfRange(0, totalLen)
                writeBuf = writeBuf.copyOfRange(totalLen, writeBuf.size)
                handleFrame(frame)
            }
        }

        private fun handleFrame(frame: ByteArray) {
            if (frame[5] == Supvan7E5ACodec.PROTO_VER_DATA) {
                receivedDataFrames += frame
                if (receivedCommands.lastOrNull() == Supvan7E5ACodec.CMD_SET_RFID_DATA) {
                    provisionedRfidRecord = frame.copyOfRange(12, 12 + Supvan7E5ACodec.RFID_RECORD_LEN)
                }
                if (acksDataFrames) {
                    rxQueue.addLast(ackFrame(Supvan7E5ACodec.CMD_NEXT_ZIPPEDBULK))
                }
                return
            }
            val cmd = frame[Supvan7E5ACodec.CMD_OFFSET].toInt() and 0xFF
            receivedCommands += cmd
            when (cmd) {
                Supvan7E5ACodec.CMD_INQUIRY_STA -> {
                    val bufFullNow = if (remainingBufFullPolls > 0) {
                        remainingBufFullPolls--
                        true
                    } else false
                    val paperOutNow = failPaperOutOnCopy != null && copiesStarted >= failPaperOutOnCopy!!
                    rxQueue.addLast(
                        statusFrame(
                            bufFull = bufFullNow,
                            coverOpen = coverOpen,
                            labelEnd = paperOutNow,
                            labelRwError = !hasRfidChip && provisionedRfidRecord == null,
                            printing = printing,
                            batteryMv = 7750,
                        ),
                    )
                }
                Supvan7E5ACodec.CMD_CHECK_DEVICE -> {
                    rxQueue.addLast(ackFrame(cmd))
                }
                Supvan7E5ACodec.CMD_START_PRINT -> {
                    copiesStarted++
                    printing = true
                    remainingBufFullPolls = simulateBufFullPolls
                    rxQueue.addLast(ackFrame(cmd))
                }
                Supvan7E5ACodec.CMD_NEXT_ZIPPEDBULK -> {
                    rxQueue.addLast(ackFrame(cmd))
                }
                Supvan7E5ACodec.CMD_BUF_FULL -> {
                    // Mark print complete immediately after receiving committed block
                    printing = false
                    rxQueue.addLast(ackFrame(cmd))
                }
                Supvan7E5ACodec.CMD_STOP_PRINT -> {
                    stopPrintCount++
                    printing = false
                    rxQueue.addLast(ackFrame(cmd))
                }
                Supvan7E5ACodec.CMD_RD_DEV_NAME -> {
                    val nameBytes = "T0145B2512010001".toByteArray(Charsets.US_ASCII)
                    val resp = ByteArray(22 + nameBytes.size)
                    resp[0] = 0x7E; resp[1] = 0x5A
                    val payloadLen = 18 + nameBytes.size
                    resp[2] = (payloadLen and 0xFF).toByte()
                    resp[3] = ((payloadLen ushr 8) and 0xFF).toByte()
                    resp[7] = cmd.toByte()
                    nameBytes.copyInto(resp, 22)
                    rxQueue.addLast(resp)
                }
                Supvan7E5ACodec.CMD_READ_FWVER -> {
                    val resp = ByteArray(23)
                    resp[0] = 0x7E; resp[1] = 0x5A; resp[2] = 19; resp[7] = cmd.toByte()
                    resp[22] = 0x24
                    rxQueue.addLast(resp)
                }
                Supvan7E5ACodec.CMD_READ_REV -> {
                    val resp = ByteArray(25)
                    resp[0] = 0x7E; resp[1] = 0x5A; resp[2] = 21; resp[7] = cmd.toByte()
                    "1.4".toByteArray(Charsets.US_ASCII).copyInto(resp, 22)
                    rxQueue.addLast(resp)
                }
                Supvan7E5ACodec.CMD_RETURN_MAT -> {
                    val resp = ByteArray(47)
                    resp[0] = 0x7E; resp[1] = 0x5A; resp[2] = 43; resp[7] = cmd.toByte()
                    if (hasRfidChip) {
                        byteArrayOf(0x1D, 0x98.toByte(), 0x78, 0x7F, 0x02, 0x10, 0x80.toByte()).copyInto(resp, 22)
                        resp[39] = 1  // DieCut
                        resp[40] = 40 // width
                        resp[41] = 30 // height
                        resp[42] = 3  // gap
                        resp[43] = (remainingLabels and 0xFF).toByte()
                    }
                    rxQueue.addLast(resp)
                }
                Supvan7E5ACodec.CMD_SET_RFID_DATA -> {
                    rxQueue.addLast(ackFrame(cmd))
                }
                else -> rxQueue.addLast(ackFrame(cmd))
            }
        }

        private fun ackFrame(cmd: Int): ByteArray = ByteArray(16).apply {
            this[0] = 0x7E; this[1] = 0x5A; this[2] = 12; this[4] = 0x10; this[5] = 0x03; this[6] = 0x55
            this[7] = cmd.toByte()
        }

        private fun statusFrame(
            bufFull: Boolean,
            coverOpen: Boolean,
            labelEnd: Boolean,
            labelRwError: Boolean,
            printing: Boolean,
            batteryMv: Int,
        ): ByteArray = ByteArray(26).apply {
            this[0] = 0x7E; this[1] = 0x5A; this[2] = 22; this[4] = 0x10; this[5] = 0x03; this[6] = 0x55
            this[7] = Supvan7E5ACodec.CMD_INQUIRY_STA.toByte()
            var b0 = 0
            if (bufFull) b0 = b0 or 0x01
            if (labelRwError) b0 = b0 or 0x02
            if (labelEnd) b0 = b0 or 0x04
            var b2 = 0
            if (coverOpen) b2 = b2 or 0x08
            if (printing) b2 = b2 or 0x40
            this[14] = b0.toByte()
            this[16] = b2.toByte()
            this[24] = (batteryMv and 0xFF).toByte()
            this[25] = ((batteryMv ushr 8) and 0xFF).toByte()
        }

        override suspend fun readNext(timeoutMs: Long): ByteArray? =
            if (rxQueue.isEmpty()) null else rxQueue.removeFirst()

        override fun drainInput() {
            rxQueue.clear()
        }

        override suspend fun disconnect() {
            isConnected = false
            rxQueue.clear()
        }
    }

    private fun fastTuning() = SupvanHardwareTuning(
        interFragmentDelayMs = 0L,
        preBufFullDelayMs = 0L,
        statusPollIntervalMs = 1L,
        bufferPollIntervalMs = 1L,
    )

    @Test
    fun handshakeAndMultiCopyPrintWithBufFullFlowControlSucceed() = runBlocking {
        val transport = FakeT50Transport(simulateBufFullPolls = 2)
        val protocol = SupvanT50Protocol(defaultTuning = fastTuning())

        val info = protocol.handshake(transport)
        assertEquals("T0145B2512010001", info.deviceName)
        assertEquals("T50 Pro", info.modelHint)
        assertEquals(0x24, info.firmwareVersion)
        assertEquals("1.4", info.protocolRevision)

        val media = protocol.queryMedia(transport, SupvanMediaCatalog.SPEC_50x30)
        assertTrue(media is DetectedMedia.RfidDetected)

        val progress = mutableListOf<PrintProgress>()
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)
        protocol.printBitmap(
            transport = transport,
            bitmap = bmp,
            config = PrintJobConfig(
                paperSpec = SupvanMediaCatalog.SPEC_40x30,
                density = 8,
                copies = 2,
                tuning = fastTuning(),
            ),
            onProgress = { progress += it },
        )

        assertEquals(PrintPhase.COMPLETED, progress.last().phase)
        assertEquals(2, progress.last().completedCopies)
        assertEquals(2, transport.receivedCommands.count { it == Supvan7E5ACodec.CMD_START_PRINT })
        assertEquals(2, transport.receivedCommands.count { it == Supvan7E5ACodec.CMD_BUF_FULL })
        assertTrue(transport.receivedDataFrames.isNotEmpty())
    }

    @Test
    fun coverOpenBlocksPrintImmediately() = runBlocking {
        val transport = FakeT50Transport(coverOpen = true)
        val protocol = SupvanT50Protocol(defaultTuning = fastTuning())
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)

        try {
            protocol.printBitmap(
                transport = transport,
                bitmap = bmp,
                config = PrintJobConfig(SupvanMediaCatalog.SPEC_40x30, tuning = fastTuning()),
            )
            fail("Expected CoverOpen error")
        } catch (err: PrinterError) {
            assertEquals(PrinterError.CoverOpen, err)
        }
    }

    @Test
    fun paperOutMidMultiCopyReportsCompletedCopiesForResume() = runBlocking {
        // Copy 1 completes; Copy 2 triggers label_end during printing
        val transport = FakeT50Transport(failPaperOutOnCopy = 2)
        val protocol = SupvanT50Protocol(defaultTuning = fastTuning())
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)

        try {
            protocol.printBitmap(
                transport = transport,
                bitmap = bmp,
                config = PrintJobConfig(SupvanMediaCatalog.SPEC_40x30, copies = 3, tuning = fastTuning()),
            )
            fail("Expected PaperOut")
        } catch (err: PrinterError.PaperOut) {
            assertEquals(1, err.completedCopies)
            assertEquals(3, err.totalCopies)
            assertTrue("STOP_PRINT should be sent to clean up failed copy", transport.stopPrintCount >= 1)
        }
    }

    @Test
    fun noChipPaperProvisionsSyntheticRfidAndPrintsCleanly() = runBlocking {
        val transport = FakeT50Transport(hasRfidChip = false)
        val protocol = SupvanT50Protocol(defaultTuning = fastTuning())

        val media = protocol.queryMedia(transport, SupvanMediaCatalog.SPEC_50x30)
        assertTrue(media is DetectedMedia.NoChipFallback)

        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_50x30)
        protocol.printBitmap(
            transport = transport,
            bitmap = bmp,
            config = PrintJobConfig(
                paperSpec = SupvanMediaCatalog.SPEC_50x30,
                noChipPaperMode = true,
                tuning = fastTuning(),
            ),
        )
        assertTrue(Supvan7E5ACodec.CMD_SET_RFID_DATA in transport.receivedCommands)
        assertEquals(50.toByte(), transport.provisionedRfidRecord!![27])
        assertEquals(30.toByte(), transport.provisionedRfidRecord!![28])
    }

    @Test
    fun cancellationSendsStopPrintAndReportsCancelled() = runBlocking {
        val transport = FakeT50Transport(simulateBufFullPolls = 500)
        val protocol = SupvanT50Protocol(
            defaultTuning = fastTuning().copy(bufferPollIntervalMs = 20L),
        )
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)
        val phases = mutableListOf<PrintPhase>()
        var caught: Throwable? = null

        val job = launch {
            try {
                protocol.printBitmap(
                    transport = transport,
                    bitmap = bmp,
                    config = PrintJobConfig(
                        SupvanMediaCatalog.SPEC_40x30,
                        tuning = fastTuning().copy(bufferPollIntervalMs = 20L),
                    ),
                    onProgress = { phases += it.phase },
                )
            } catch (t: Throwable) {
                caught = t
            }
        }
        // Cancel as soon as transmission starts polling buf_full
        kotlinx.coroutines.delay(50L)
        job.cancel(CancellationException("user cancelled"))
        job.join()

        assertTrue("Expected PrinterError.Cancelled or CancellationException, got $caught", caught is PrinterError.Cancelled || caught is CancellationException)
        assertTrue("Expected STOP_PRINT cleanup on cancel", transport.stopPrintCount >= 1)
    }
}
