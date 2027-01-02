package io.openhoyi.mobile

import io.openhoyi.bluetooth.printer.DiscoveredLabelPrinter
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.marklife.MarklifeP50Codec
import io.openhoyi.printer.marklife.MarklifeP50Protocol
import io.openhoyi.printer.marklife.ZlibWindow10Encoder
import io.openhoyi.printer.supvan.Supvan7E5ACodec
import io.openhoyi.printer.supvan.SupvanT50Protocol
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.zip.Inflater

/**
 * Mock-only virtual label printer transports (Supvan T50 Pro & Marklife P50S) for hardware-free
 * UI & state-machine verification. Strictly compiled ONLY into the `mock` (and `updateFixture`)
 * buildTypes; `debug` and `release` compile against `src/firmwareVmStub/kotlin/.../MockLabelPrinterSupport.kt`.
 */
internal object MockLabelPrinterSupport {
    const val MOCK_ADDRESS_RFID = "A4:93:40:00:50:01"
    const val MOCK_ADDRESS_NO_CHIP = "A4:93:40:00:50:02"
    const val MOCK_ADDRESS_MARKLIFE_P50S = "B0:50:50:00:00:01"

    data class DecodedMarklifeJob(
        val paperTypeCode: Byte,
        val widthBytes: Int,
        val heightDots: Int,
        val compressedSize: Int,
        val rasterBytes: ByteArray,
    )

    @Volatile var simulatedCoverOpen: Boolean = false
    @Volatile var simulatedPaperOut: Boolean = false
    @Volatile var simulatedRemainingLabels: Int = 142
    @Volatile var lastDecodedMarklifeJob: DecodedMarklifeJob? = null
    @Volatile var lastMarklifeDisconnectCount: Int = 0

    fun mockDiscoveredPrinters(): List<DiscoveredLabelPrinter> = listOf(
        DiscoveredLabelPrinter(
            address = MOCK_ADDRESS_MARKLIFE_P50S,
            name = "P50S-MOCK-BLE",
            modelHint = MarklifeP50Protocol.DEFAULT_MODEL_HINT,
            rssi = -44,
            supportsBle = true,
            supportsClassicBonded = false,
            protocolId = MarklifeP50Protocol.PROTOCOL_ID,
        ),
        DiscoveredLabelPrinter(
            address = MOCK_ADDRESS_RFID,
            name = "T0145B-MOCK-RFID",
            modelHint = "T50 Pro (Mock RFID 40×30)",
            rssi = -42,
            supportsBle = true,
            supportsClassicBonded = false,
            protocolId = SupvanT50Protocol.PROTOCOL_ID,
        ),
        DiscoveredLabelPrinter(
            address = MOCK_ADDRESS_NO_CHIP,
            name = "T0145B-MOCK-NOCHIP",
            modelHint = "T50 Pro (Mock No-Chip)",
            rssi = -48,
            supportsBle = true,
            supportsClassicBonded = false,
            protocolId = SupvanT50Protocol.PROTOCOL_ID,
        ),
    )

    fun isMockAddress(address: String?): Boolean =
        address.equals(MOCK_ADDRESS_RFID, ignoreCase = true) ||
            address.equals(MOCK_ADDRESS_NO_CHIP, ignoreCase = true) ||
            address.equals(MOCK_ADDRESS_MARKLIFE_P50S, ignoreCase = true)

    fun createTransportIfMock(address: String): LabelPrinterTransport? = when {
        address.equals(MOCK_ADDRESS_MARKLIFE_P50S, ignoreCase = true) -> MockMarklifeP50Transport()
        address.equals(MOCK_ADDRESS_RFID, ignoreCase = true) -> MockSupvanT50Transport(hasRfidChip = true)
        address.equals(MOCK_ADDRESS_NO_CHIP, ignoreCase = true) -> MockSupvanT50Transport(hasRfidChip = false)
        else -> null
    }
}

internal class MockSupvanT50Transport(
    private val hasRfidChip: Boolean = true,
) : LabelPrinterTransport {
    override val transportKind: TransportKind = TransportKind.MOCK
    override val maxWriteChunkBytes: Int = 128
    override val acksDataFrames: Boolean = false
    override var isConnected: Boolean = false

    private val rxQueue = ArrayDeque<ByteArray>()
    private var writeBuf = ByteArray(0)
    private var printing = false
    private var provisioned = false

    override suspend fun connect(address: String, timeoutMs: Long) {
        delay(180L)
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

    private suspend fun handleFrame(frame: ByteArray) {
        if (frame[5] == Supvan7E5ACodec.PROTO_VER_DATA) {
            delay(15L)
            return
        }
        val cmd = frame[Supvan7E5ACodec.CMD_OFFSET].toInt() and 0xFF
        when (cmd) {
            Supvan7E5ACodec.CMD_INQUIRY_STA -> {
                val resp = ByteArray(26).apply {
                    this[0] = 0x7E; this[1] = 0x5A; this[2] = 22
                    this[4] = 0x10; this[5] = 0x03; this[6] = 0x55; this[7] = cmd.toByte()
                    var b0 = 0
                    if (!hasRfidChip && !provisioned) b0 = b0 or 0x02
                    if (MockLabelPrinterSupport.simulatedPaperOut) b0 = b0 or 0x04
                    var b2 = 0
                    if (MockLabelPrinterSupport.simulatedCoverOpen) b2 = b2 or 0x08
                    if (printing) b2 = b2 or 0x40
                    this[14] = b0.toByte()
                    this[16] = b2.toByte()
                    // 7.92 V (85%)
                    this[24] = (7920 and 0xFF).toByte()
                    this[25] = ((7920 ushr 8) and 0xFF).toByte()
                }
                rxQueue.addLast(resp)
            }
            Supvan7E5ACodec.CMD_RD_DEV_NAME -> {
                val name = (if (hasRfidChip) "T0145B-MOCK-RFID" else "T0145B-MOCK-NOCHIP").toByteArray(Charsets.US_ASCII)
                val resp = ByteArray(22 + name.size).apply {
                    this[0] = 0x7E; this[1] = 0x5A
                    val plen = 18 + name.size
                    this[2] = (plen and 0xFF).toByte(); this[3] = ((plen ushr 8) and 0xFF).toByte()
                    this[7] = cmd.toByte()
                    name.copyInto(this, 22)
                }
                rxQueue.addLast(resp)
            }
            Supvan7E5ACodec.CMD_READ_FWVER -> {
                rxQueue.addLast(ByteArray(23).apply {
                    this[0] = 0x7E; this[1] = 0x5A; this[2] = 19; this[7] = cmd.toByte(); this[22] = 0x24
                })
            }
            Supvan7E5ACodec.CMD_READ_REV -> {
                rxQueue.addLast(ByteArray(25).apply {
                    this[0] = 0x7E; this[1] = 0x5A; this[2] = 21; this[7] = cmd.toByte()
                    "1.4".toByteArray(Charsets.US_ASCII).copyInto(this, 22)
                })
            }
            Supvan7E5ACodec.CMD_RETURN_MAT -> {
                val resp = ByteArray(47).apply {
                    this[0] = 0x7E; this[1] = 0x5A; this[2] = 43; this[7] = cmd.toByte()
                    if (hasRfidChip) {
                        byteArrayOf(0x1D, 0x98.toByte(), 0x78, 0x7F, 0x02, 0x10, 0x80.toByte()).copyInto(this, 22)
                        this[39] = 1  // DieCut
                        this[40] = 40 // width
                        this[41] = 30 // height
                        this[42] = 3  // gap
                        this[43] = (MockLabelPrinterSupport.simulatedRemainingLabels and 0xFF).toByte()
                    }
                }
                rxQueue.addLast(resp)
            }
            Supvan7E5ACodec.CMD_SET_RFID_DATA -> {
                provisioned = true
                rxQueue.addLast(ackFrame(cmd))
            }
            Supvan7E5ACodec.CMD_START_PRINT -> {
                printing = true
                rxQueue.addLast(ackFrame(cmd))
            }
            Supvan7E5ACodec.CMD_BUF_FULL -> {
                delay(220L)
                if (hasRfidChip && MockLabelPrinterSupport.simulatedRemainingLabels > 0) {
                    MockLabelPrinterSupport.simulatedRemainingLabels--
                }
                printing = false
                rxQueue.addLast(ackFrame(cmd))
            }
            Supvan7E5ACodec.CMD_STOP_PRINT -> {
                printing = false
                rxQueue.addLast(ackFrame(cmd))
            }
            else -> rxQueue.addLast(ackFrame(cmd))
        }
    }

    private fun ackFrame(cmd: Int) = ByteArray(16).apply {
        this[0] = 0x7E; this[1] = 0x5A; this[2] = 12; this[4] = 0x10; this[5] = 0x03; this[6] = 0x55
        this[7] = cmd.toByte()
    }

    override suspend fun readNext(timeoutMs: Long): ByteArray? =
        if (rxQueue.isEmpty()) null else rxQueue.removeFirst()

    override fun drainInput() {
        rxQueue.clear()
    }

    override suspend fun disconnect() {
        isConnected = false
        printing = false
        rxQueue.clear()
    }
}

/**
 * Virtual Marklife P50S BLE transport for hardware-free QA and mock-build testing.
 * Simulates `FF03` credit notifications (`[0x01, 4]` on connect, `[0x01, 1]` per chunk),
 * validates 90 B Write-Without-Response chunking, and decompresses the `1F 10` zlib (`CMF=0x28`)
 * image frame to verify raster geometry end-to-end.
 */
internal class MockMarklifeP50Transport(
    override val hasNotifyChannel: Boolean = true,
) : LabelPrinterTransport {
    override val transportKind: TransportKind = TransportKind.MOCK
    override val maxWriteChunkBytes: Int = 128
    override val acksDataFrames: Boolean = false
    override var isConnected: Boolean = false

    private val rxQueue = ArrayDeque<ByteArray>()
    private val streamBuffer = ByteArrayOutputStream()

    override suspend fun connect(address: String, timeoutMs: Long) {
        delay(120L)
        isConnected = true
        streamBuffer.reset()
        rxQueue.clear()
        if (hasNotifyChannel) {
            rxQueue.addLast(byteArrayOf(MarklifeP50Codec.FLOW_CREDIT_TAG, 4))
        }
    }

    override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
        if (!isConnected) throw PrinterError.Disconnected()
        if (withResponse) {
            throw PrinterError.ProtocolRejected("P50S expects Write Without Response")
        }
        if (bytes.size > 90) {
            throw PrinterError.ProtocolRejected("P50S chunk exceeds 90 bytes: ${bytes.size}")
        }
        if (!bytes.contentEquals(MarklifeP50Codec.CMD_BLE_COMM_MODE)) {
            streamBuffer.write(bytes)
            tryDecodeCompleteJob()
        }
        if (hasNotifyChannel) {
            rxQueue.addLast(byteArrayOf(MarklifeP50Codec.FLOW_CREDIT_TAG, 1))
        }
    }

    override suspend fun readNext(timeoutMs: Long): ByteArray? {
        if (rxQueue.isNotEmpty()) return rxQueue.removeFirst()
        delay(minOf(timeoutMs, 15L))
        return if (rxQueue.isNotEmpty()) rxQueue.removeFirst() else null
    }

    override fun tryReadNext(): ByteArray? =
        if (rxQueue.isEmpty()) null else rxQueue.removeFirst()

    override fun drainInput() {
        rxQueue.clear()
    }

    override suspend fun disconnect() {
        if (isConnected) {
            MockLabelPrinterSupport.lastMarklifeDisconnectCount++
        }
        isConnected = false
        rxQueue.clear()
        streamBuffer.reset()
    }

    private fun tryDecodeCompleteJob() {
        val raw = streamBuffer.toByteArray()
        // Minimum framing: 4 (paper) + 4 (start) + 3 (align) + 10 (img hdr) + 4 (end) + 3 (feed) = 28 B
        if (raw.size < 28) return
        if (raw[0] != 0x1F.toByte() || raw[1] != 0x80.toByte() || raw[2] != 0x01.toByte()) return
        val paperTypeCode = raw[3]
        // Locate 1F 10 image header at fixed offset 11
        if (raw[11] != 0x1F.toByte() || raw[12] != 0x10.toByte()) return
        val widthBytes = ((raw[13].toInt() and 0xFF) shl 8) or (raw[14].toInt() and 0xFF)
        val heightDots = ((raw[15].toInt() and 0xFF) shl 8) or (raw[16].toInt() and 0xFF)
        val compressedLen = ((raw[17].toInt() and 0xFF) shl 24) or
            ((raw[18].toInt() and 0xFF) shl 16) or
            ((raw[19].toInt() and 0xFF) shl 8) or
            (raw[20].toInt() and 0xFF)
        val expectedTotal = 21 + compressedLen + 7
        if (raw.size < expectedTotal) return
        val compressed = raw.copyOfRange(21, 21 + compressedLen)
        if (compressed.isEmpty() || compressed[0] != ZlibWindow10Encoder.ZLIB_CMF) {
            throw PrinterError.ProtocolRejected("Mock P50S rejected zlib CMF (expected 0x28)")
        }
        val expectedRasterSize = widthBytes * heightDots
        val inflater = Inflater()
        val decompressed = ByteArray(expectedRasterSize)
        try {
            inflater.setInput(compressed)
            val count = inflater.inflate(decompressed)
            if (count != expectedRasterSize || !inflater.finished()) {
                throw PrinterError.ProtocolRejected("Mock P50S zlib inflate size mismatch ($count != $expectedRasterSize)")
            }
        } finally {
            inflater.end()
        }
        MockLabelPrinterSupport.lastDecodedMarklifeJob = MockLabelPrinterSupport.DecodedMarklifeJob(
            paperTypeCode = paperTypeCode,
            widthBytes = widthBytes,
            heightDots = heightDots,
            compressedSize = compressedLen,
            rasterBytes = decompressed,
        )
        // Consume this completed job so multi-copy streams decode cleanly too
        val remaining = raw.copyOfRange(expectedTotal, raw.size)
        streamBuffer.reset()
        if (remaining.isNotEmpty()) streamBuffer.write(remaining)
    }
}
