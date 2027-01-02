package io.openhoyi.printer.marklife

import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import java.io.ByteArrayOutputStream

/**
 * Hardware calibration & BLE flow-control timing parameters for Marklife / Ningyou P50S.
 */
data class MarklifeHardwareTuning(
    /** Physical printhead width in dots (384 dots = 48 mm at 203 DPI). */
    val headWidthDots: Int = LabelPaperSpec.T50_HEAD_WIDTH_DOTS,
    /** Minimum raster height in dots enforced defensively before framing. */
    val minHeightDots: Int = 100,
    /** Protocol chunk upper bound per Write Without Response packet (90 bytes per spec). */
    val maxChunkBytes: Int = 90,
    /** Inter-packet pacing when `FF03` credit flow control is active. */
    val flowControlInterPacketDelayMs: Long = 5L,
    /** Fallback inter-packet pacing when `FF03` notify is unavailable or silent. */
    val fallbackInterPacketDelayMs: Long = 30L,
    /** Stage 1 wait for unsolicited initial `FF03` credits after subscribing. */
    val initialCreditWaitMs: Long = 250L,
    /** Stage 2 wait after sending optional `1F B2 00` BLE communication mode command. */
    val bleModeProbeWaitMs: Long = 250L,
    /** Stage 3 wait after sending the first packet before degrading to 30 ms pacing. */
    val firstPacketProbeWaitMs: Long = 300L,
    /** Hard timeout waiting for `FF03` credits during active flow-controlled transmission. */
    val creditWaitTimeoutMs: Long = 4_000L,
    /** Pause between copies when printing multiple copies in a single BLE session. */
    val interCopyDelayMs: Long = 1_000L,
    /** Flush settle delay after the last packet before closing the exclusive BLE link. */
    val postJobDisconnectDelayMs: Long = 400L,
    /** Reserved §6 unverified command toggle — kept `false` in Phase 2. */
    val sendDensityCommand: Boolean = false,
    /** Reserved §6 unverified command toggle — kept `false` in Phase 2. */
    val sendSpeedCommand: Boolean = false,
    /** Optional speed value (`0/1/2`) if [sendSpeedCommand] is explicitly enabled later. */
    val speedLevel: Int = 1,
)

/**
 * Row-major, MSB-first 1-bit raster aligned to the 384-dot Marklife P50S printhead.
 */
data class PackedMarklifeRaster(
    val data: ByteArray,
    val widthBytes: Int,
    val heightDots: Int,
    val appliedLeftOffsetDots: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PackedMarklifeRaster) return false
        return widthBytes == other.widthBytes &&
            heightDots == other.heightDots &&
            appliedLeftOffsetDots == other.appliedLeftOffsetDots &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + widthBytes
        result = 31 * result + heightDots
        result = 31 * result + appliedLeftOffsetDots
        return result
    }
}

/**
 * Clean-room binary codec for Marklife / Ningyou P50S BLE thermal label printers.
 *
 * Wire format summary:
 * - Paper type:  `1F 80 01 <20=gap | 10=continuous | 30=black_mark>`
 * - Start job:   `1F C0 01 00`
 * - Align start: `1F 11 51`
 * - Image frame: `1F 10 | widthBytes BE16 | heightDots BE16 | compressedLen BE32 | zlib(wbits=10)`
 * - End job:     `1F C0 01 01`
 * - Feed tear:   `1F 11 50`
 */
object MarklifeP50Codec {
    const val BLE_SERVICE_UUID = "0000ff00-0000-1000-8000-00805f9b34fb"
    const val BLE_WRITE_CHAR_UUID = "0000ff02-0000-1000-8000-00805f9b34fb"
    const val BLE_NOTIFY_CHAR_UUID = "0000ff03-0000-1000-8000-00805f9b34fb"

    const val PAPER_CODE_CONTINUOUS: Byte = 0x10
    const val PAPER_CODE_GAP: Byte = 0x20
    const val PAPER_CODE_BLACK_MARK: Byte = 0x30

    const val FLOW_CREDIT_TAG: Byte = 0x01
    const val FLOW_CREDIT_RESET_VALUE: Int = 4

    // Verified core job commands
    val CMD_BLE_COMM_MODE: ByteArray = byteArrayOf(0x1F, 0xB2.toByte(), 0x00)
    val CMD_JOB_START: ByteArray = byteArrayOf(0x1F, 0xC0.toByte(), 0x01, 0x00)
    val CMD_ALIGN_START: ByteArray = byteArrayOf(0x1F, 0x11, 0x51)
    val CMD_JOB_END: ByteArray = byteArrayOf(0x1F, 0xC0.toByte(), 0x01, 0x01)
    val CMD_FEED_TEAR: ByteArray = byteArrayOf(0x1F, 0x11, 0x50)

    // Reserved §6 unverified commands (not transmitted by default in Phase 2)
    val CMD_QUERY_STATUS: ByteArray = byteArrayOf(0x1F, 0x20, 0x00)
    val CMD_SELF_TEST_PAGE: ByteArray = byteArrayOf(0x1F, 0x40)
    val CMD_CALIBRATE_PAPER: ByteArray = byteArrayOf(0x1F, 0x30, 0x60)
    val CMD_QUERY_BATTERY: ByteArray = byteArrayOf(0x10, 0xFF.toByte(), 0x50, 0xF1.toByte())
    val CMD_QUERY_FIRMWARE: ByteArray = byteArrayOf(0x10, 0xFF.toByte(), 0x20, 0xF1.toByte())
    val CMD_QUERY_SERIAL: ByteArray = byteArrayOf(0x10, 0xFF.toByte(), 0x20, 0xF2.toByte())
    val CMD_QUERY_MODEL: ByteArray = byteArrayOf(0x10, 0xFF.toByte(), 0x20, 0xF0.toByte())
    val CMD_QUERY_MAC: ByteArray = byteArrayOf(0x10, 0xFF.toByte(), 0x30, 0x11)

    fun paperTypeCode(type: LabelPaperType): Byte = when (type) {
        LabelPaperType.CONTINUOUS -> PAPER_CODE_CONTINUOUS
        LabelPaperType.BLACK_MARK -> PAPER_CODE_BLACK_MARK
        else -> PAPER_CODE_GAP
    }

    fun buildSetPaperType(type: LabelPaperType): ByteArray =
        byteArrayOf(0x1F, 0x80.toByte(), 0x01, paperTypeCode(type))

    /** Reserved §6 density command (`1F 70 01 <1..15>`). */
    fun buildSetDensity(level: Int): ByteArray =
        byteArrayOf(0x1F, 0x70, 0x01, level.coerceIn(1, 15).toByte())

    /** Reserved §6 speed command (`1F 60 01 <0..2>`). */
    fun buildSetSpeed(level: Int): ByteArray =
        byteArrayOf(0x1F, 0x60, 0x01, level.coerceIn(0, 2).toByte())

    /**
     * Computes the baseline left offset in dots on a [headWidthDots] (384-dot) printhead:
     * - Media `<= 384 dots` (e.g. 40 mm = 320 dots): right-aligned (`384 - width = +64`).
     * - Media `> 384 dots` (e.g. 50 mm = 400 dots): centered crop (`(384 - width) / 2 = -8`),
     *   matching `LabelRenderer`'s 1 mm left/right safety inset.
     */
    fun computeBaseLeftOffset(bitmapWidthDots: Int, headWidthDots: Int = LabelPaperSpec.T50_HEAD_WIDTH_DOTS): Int =
        if (bitmapWidthDots <= headWidthDots) {
            headWidthDots - bitmapWidthDots
        } else {
            Math.floorDiv(headWidthDots - bitmapWidthDots, 2)
        }

    /**
     * Packs [bitmap] into row-major, MSB-first 1-bit bytes (`1` = black, `0` = white) on a fixed
     * 384-dot canvas with right-alignment (or centered crop for 50 mm media), user horizontal fine
     * offset, and defensive minimum height padding (`>= minHeightDots`).
     */
    fun packMsbRightAligned(
        bitmap: MonoBitmap,
        headWidthDots: Int = LabelPaperSpec.T50_HEAD_WIDTH_DOTS,
        horizontalOffsetDots: Int = 0,
        minHeightDots: Int = 100,
    ): PackedMarklifeRaster {
        require(headWidthDots >= 8 && headWidthDots % 8 == 0) {
            "headWidthDots must be a positive multiple of 8, got $headWidthDots"
        }
        val widthBytes = headWidthDots / 8
        val outHeight = maxOf(bitmap.height, minHeightDots)
        val baseOffset = computeBaseLeftOffset(bitmap.width, headWidthDots)
        val finalOffset = baseOffset + horizontalOffsetDots
        val out = ByteArray(widthBytes * outHeight)

        for (y in 0 until bitmap.height) {
            val srcRow = y * bitmap.width
            val dstRow = y * widthBytes
            for (x in 0 until bitmap.width) {
                if (!bitmap.pixels[srcRow + x]) continue
                val destX = x + finalOffset
                if (destX in 0 until headWidthDots) {
                    val byteIdx = dstRow + (destX ushr 3)
                    val bitMask = 1 shl (7 - (destX and 7))
                    out[byteIdx] = (out[byteIdx].toInt() or bitMask).toByte()
                }
            }
        }
        return PackedMarklifeRaster(
            data = out,
            widthBytes = widthBytes,
            heightDots = outHeight,
            appliedLeftOffsetDots = finalOffset,
        )
    }

    /**
     * Builds the `1F 10` image frame:
     * `1F 10 | widthBytes BE16 | heightDots BE16 | compressedLen BE32 | compressedPayload`.
     */
    fun buildImageFrame(raster: PackedMarklifeRaster, compressedPayload: ByteArray): ByteArray {
        val frame = ByteArray(10 + compressedPayload.size)
        frame[0] = 0x1F
        frame[1] = 0x10
        frame[2] = ((raster.widthBytes ushr 8) and 0xFF).toByte()
        frame[3] = (raster.widthBytes and 0xFF).toByte()
        frame[4] = ((raster.heightDots ushr 8) and 0xFF).toByte()
        frame[5] = (raster.heightDots and 0xFF).toByte()
        val len = compressedPayload.size
        frame[6] = ((len ushr 24) and 0xFF).toByte()
        frame[7] = ((len ushr 16) and 0xFF).toByte()
        frame[8] = ((len ushr 8) and 0xFF).toByte()
        frame[9] = (len and 0xFF).toByte()
        System.arraycopy(compressedPayload, 0, frame, 10, len)
        return frame
    }

    /**
     * Builds one complete print job byte stream ready for 90-byte BLE chunking.
     */
    fun buildPrintJobStream(
        bitmap: MonoBitmap,
        config: PrintJobConfig,
        tuning: MarklifeHardwareTuning = MarklifeHardwareTuning(),
    ): ByteArray {
        val raster = packMsbRightAligned(
            bitmap = bitmap,
            headWidthDots = tuning.headWidthDots,
            horizontalOffsetDots = config.horizontalOffsetDots,
            minHeightDots = tuning.minHeightDots,
        )
        val compressed = ZlibWindow10Encoder.compress(raster.data)
        val imageFrame = buildImageFrame(raster, compressed)

        val out = ByteArrayOutputStream(imageFrame.size + 32)
        out.write(buildSetPaperType(config.paperSpec.type))
        if (tuning.sendDensityCommand) {
            val mapped = ((PrintJobConfig.presetForHardwareDensity(config.density) - 1) + 2).coerceIn(1, 15)
            out.write(buildSetDensity(mapped))
        }
        if (tuning.sendSpeedCommand) {
            out.write(buildSetSpeed(tuning.speedLevel))
        }
        out.write(CMD_JOB_START)
        out.write(CMD_ALIGN_START)
        out.write(imageFrame)
        out.write(CMD_JOB_END)
        out.write(CMD_FEED_TEAR)
        return out.toByteArray()
    }

    /**
     * Parses an `FF03` flow-control notification `[0x01, n]`.
     * Returns `n` (positive int) for valid flow-control packets, or `null` for non-flow notifications.
     */
    fun parseFlowControlCredit(packet: ByteArray): Int? {
        if (packet.size < 2 || packet[0] != FLOW_CREDIT_TAG) return null
        val n = packet[1].toInt() and 0xFF
        return n.takeIf { it > 0 }
    }

    /**
     * Applies the P50S credit rule: `n == 4` resets available credits to `4`, otherwise adds `n`.
     */
    fun applyCreditUpdate(currentCredits: Int, creditValue: Int): Int =
        if (creditValue == FLOW_CREDIT_RESET_VALUE) FLOW_CREDIT_RESET_VALUE else currentCredits + creditValue

    /**
     * Splits [bytes] into contiguous chunks of at most [chunkSize] bytes.
     */
    fun chunkBytes(bytes: ByteArray, chunkSize: Int): List<ByteArray> {
        require(chunkSize > 0) { "chunkSize must be > 0, got $chunkSize" }
        if (bytes.isEmpty()) return emptyList()
        val result = ArrayList<ByteArray>((bytes.size + chunkSize - 1) / chunkSize)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunkSize, bytes.size)
            result += bytes.copyOfRange(offset, end)
            offset = end
        }
        return result
    }
}
