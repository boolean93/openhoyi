package io.openhoyi.printer.supvan

import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.LzmaEncoder
import io.openhoyi.printer.PackedPrintheadRaster
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.PrinterStatus
import java.util.Locale

/**
 * One LZMA1-compressed transfer block ready for `NEXT_ZIPPEDBULK (0x5C)` + 512-byte data frames + `BUF_FULL (0x10)`.
 */
data class CompressedSupvanBlock(
    val compressedBytes: ByteArray,
    val sourceBufferCount: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CompressedSupvanBlock) return false
        return sourceBufferCount == other.sourceBufferCount &&
            compressedBytes.contentEquals(other.compressedBytes)
    }

    override fun hashCode(): Int = 31 * compressedBytes.contentHashCode() + sourceBufferCount
}

/**
 * Full compressed page payload + uniform feed speed (sent as `BUF_FULL` param 2).
 */
data class CompressedSupvanPage(
    val blocks: List<CompressedSupvanBlock>,
    val speed: Int,
)

/**
 * Byte-exact Supvan T50 Pro / Katasymbol T50M Pro `7E 5A` wire codec.
 *
 * Every byte offset, opcode, checksum, buffer header, and status bit is cross-verified against:
 * 1. `heeen/supvan-cups`: `crates/supvan-proto/src/{cmd,status,buffer,data,compress,rfid,speed}.rs`
 * 2. `khromov/supvan-katasymbol-printer-web-ui`: `src/lib/printer/families/{t5080,t5080-bt}.ts`
 * 3. `louisalexander/labelibre`: `supvan/protocol.py`
 */
object Supvan7E5ACodec {
    // --- Frame constants ---
    const val MAGIC_1: Byte = 0x7E
    const val MAGIC_2: Byte = 0x5A
    const val PROTO_ID: Byte = 0x10
    const val PROTO_VER_CMD: Byte = 0x01
    const val PROTO_VER_DATA: Byte = 0x02
    const val PROTO_VER_REPLY: Byte = 0x03
    const val MARKER_CMD_TX: Byte = 0xAA.toByte()
    const val MARKER_CMD_RX: Byte = 0x55
    const val DATA_MAGIC_1: Byte = 0xAA.toByte()
    const val DATA_MAGIC_2: Byte = 0xBB.toByte()
    const val CMD_FLAGS: Byte = 0x01

    const val FRAME_HEADER_LEN = 4
    const val CMD_FRAME_LEN = 16
    const val CMD_OFFSET = 7
    const val BT_STATUS_OFFSET = 14
    const val BT_STATUS_MIN_LEN = 20
    const val BT_RESP_HEADER_LEN = 22
    const val DEV_NAME_PAYLOAD_PREFIX = 18

    // --- Opcodes (`heeen/supvan-cups/crates/supvan-proto/src/cmd.rs`) ---
    const val CMD_BUF_FULL: Int = 0x10
    const val CMD_INQUIRY_STA: Int = 0x11
    const val CMD_CHECK_DEVICE: Int = 0x12
    const val CMD_START_PRINT: Int = 0x13
    const val CMD_STOP_PRINT: Int = 0x14
    const val CMD_RD_DEV_NAME: Int = 0x16
    const val CMD_READ_REV: Int = 0x17
    const val CMD_PAPER_SKIP: Int = 0x2E
    const val CMD_RETURN_MAT: Int = 0x30
    const val CMD_NEXT_ZIPPEDBULK: Int = 0x5C
    const val CMD_SET_RFID_DATA: Int = 0x5D
    const val CMD_READ_FWVER: Int = 0xC5

    // --- Print buffer constants (`buffer.rs`) ---
    const val PRINT_BUF_SIZE = 4096
    const val PRINT_BUF_HEADER = 14
    const val MAX_BUF_DATA = 4074
    const val CHECKSUM_STRIDE = 256
    const val MAX_COMPRESSED_BLOCK = 4096
    const val MAX_DENSITY = 15
    const val MARGIN_MIN_DOTS = 1
    const val MARGIN_MAX_DOTS = 900

    // PAGE_REG_BITS byte 0 flags
    const val FLAG_PAGE_ST = 0x02
    const val FLAG_PAGE_END = 0x04
    const val FLAG_PRT_END = 0x08
    const val FLAG_SAVE_PAPER = 0x80
    // PAGE_REG_BITS byte 1 material type bits [6..7]: always 1 (`Mat = 1`) for label stock
    const val MAT_LABEL_BITS = 1

    // --- Data frame constants (`data.rs`) ---
    const val DATA_PAYLOAD_SIZE = 500
    const val DATA_PACKET_LEN = 6 + DATA_PAYLOAD_SIZE // 506
    const val DATA_FRAME_LEN = 512

    // --- Synthetic RFID record (`rfid.rs`, opcode 0x5D) ---
    const val RFID_RECORD_LEN = 80
    private const val RFID_FIELD_BASE = 16
    const val RFID_NON_CATALOGUE_CODE = 30000
    const val RFID_DEFAULT_REMAINING = 480
    const val HEAT_TIME_5_STANDARD = 1700
    const val HEAT_TIME_40_STANDARD = 1200
    const val HEAT_TIME_5_BLACK_MARK = 1800
    const val HEAT_TIME_40_BLACK_MARK = 1300

    // --- Speed table (`speed.rs` / `T50PlusPrint.multiCompression`) ---
    const val MAX_SPEED = 60
    private val SPEED_STEPS = listOf(
        3000 to 10,
        2800 to 15,
        2500 to 20,
        2000 to 25,
        1500 to 40,
        1000 to 45,
        500 to 55,
    )

    /** 16-bit wrapping byte sum used for both command frames (`[10..16]`) and data packets (`[4..506]`). */
    fun checksum16(bytes: ByteArray, fromIndex: Int = 0, toIndex: Int = bytes.size): Int {
        var sum = 0
        for (i in fromIndex until toIndex) {
            sum += bytes[i].toInt() and 0xFF
        }
        return sum and 0xFFFF
    }

    /**
     * Builds a standard 16-byte `7E 5A` command frame.
     *
     * Layout (`cmd.rs::make_cmd_start_trans`):
     * `[0] 7E  [1] 5A  [2..3] 0C 00  [4] 10  [5] 01  [6] AA  [7] CMD`
     * `[8..9] checksum16(pkt[10..16]) LE  [10] 00  [11] 01  [12..13] param1 LE  [14..15] param2 LE`
     */
    fun buildCommandFrame(cmd: Int, param1: Int = 0, param2: Int = 0): ByteArray {
        val pkt = ByteArray(CMD_FRAME_LEN)
        pkt[0] = MAGIC_1
        pkt[1] = MAGIC_2
        val payloadLen = CMD_FRAME_LEN - FRAME_HEADER_LEN // 12 = 0x000C
        pkt[2] = (payloadLen and 0xFF).toByte()
        pkt[3] = ((payloadLen ushr 8) and 0xFF).toByte()
        pkt[4] = PROTO_ID
        pkt[5] = PROTO_VER_CMD
        pkt[6] = MARKER_CMD_TX
        pkt[CMD_OFFSET] = (cmd and 0xFF).toByte()
        pkt[10] = 0x00
        pkt[11] = CMD_FLAGS
        pkt[12] = (param1 and 0xFF).toByte()
        pkt[13] = ((param1 ushr 8) and 0xFF).toByte()
        pkt[14] = (param2 and 0xFF).toByte()
        pkt[15] = ((param2 ushr 8) and 0xFF).toByte()
        val chk = checksum16(pkt, 10, CMD_FRAME_LEN)
        pkt[8] = (chk and 0xFF).toByte()
        pkt[9] = ((chk ushr 8) and 0xFF).toByte()
        return pkt
    }

    /**
     * Builds one 4096-byte print buffer (`buffer.rs::build_print_buffer`).
     *
     * Layout:
     * - `[0..1]`   LE u16 checksum: `sum(buf[2..14]) + sum(buf[k * 256 - 1] for k in 1..(dataEnd / 256))`
     * - `[2..3]`   `PAGE_REG_BITS` (`b0` flags, `b1 = firstCut | (blackDensity << 2) | (1 << 6)`)
     * - `[4..5]`   column count (LE u16)
     * - `[6]`      bytes per line (48 for 384-dot T50 Pro head)
     * - `[7]`      reserved (0)
     * - `[8..9]`   marginTop (LE u16, clamped 1..900)
     * - `[10..11]` marginBottom (LE u16, clamped 1..900)
     * - `[12]`     red density trim (0..15; uniform with black density for mono)
     * - `[13]`     0
     * - `[14..]`   column-major image data (zero-padded to 4096)
     */
    fun buildPrintBuffer(
        imageChunk: ByteArray,
        bytesPerLine: Int,
        colsInBuf: Int,
        pageStart: Boolean,
        pageEnd: Boolean,
        printEnd: Boolean,
        marginTopDots: Int,
        marginBottomDots: Int,
        density: Int,
        redDensity: Int = density,
    ): ByteArray {
        val buf = ByteArray(PRINT_BUF_SIZE)
        var b0 = 0
        if (pageStart) b0 = b0 or FLAG_PAGE_ST
        if (pageEnd) b0 = b0 or FLAG_PAGE_END
        if (printEnd) b0 = b0 or FLAG_PRT_END
        val clampedBlack = density.coerceIn(0, MAX_DENSITY)
        val clampedRed = redDensity.coerceIn(0, MAX_DENSITY)
        val b1 = ((clampedBlack and 0x0F) shl 2) or (MAT_LABEL_BITS shl 6)

        buf[2] = b0.toByte()
        buf[3] = b1.toByte()
        buf[4] = (colsInBuf and 0xFF).toByte()
        buf[5] = ((colsInBuf ushr 8) and 0xFF).toByte()
        buf[6] = (bytesPerLine and 0xFF).toByte()
        buf[7] = 0x00

        val mt = marginTopDots.coerceIn(MARGIN_MIN_DOTS, MARGIN_MAX_DOTS)
        val mb = marginBottomDots.coerceIn(MARGIN_MIN_DOTS, MARGIN_MAX_DOTS)
        buf[8] = (mt and 0xFF).toByte()
        buf[9] = ((mt ushr 8) and 0xFF).toByte()
        buf[10] = (mb and 0xFF).toByte()
        buf[11] = ((mb ushr 8) and 0xFF).toByte()
        buf[12] = clampedRed.toByte()
        buf[13] = 0x00

        val copyLen = imageChunk.size.coerceAtMost(PRINT_BUF_SIZE - PRINT_BUF_HEADER)
        System.arraycopy(imageChunk, 0, buf, PRINT_BUF_HEADER, copyLen)

        val dataEnd = (colsInBuf * bytesPerLine + PRINT_BUF_HEADER).coerceAtMost(PRINT_BUF_SIZE)
        var chk = 0
        for (j in 2 until PRINT_BUF_HEADER) {
            chk += buf[j].toInt() and 0xFF
        }
        var strideIdx = CHECKSUM_STRIDE - 1
        while (strideIdx < dataEnd) {
            chk += buf[strideIdx].toInt() and 0xFF
            strideIdx += CHECKSUM_STRIDE
        }
        buf[0] = (chk and 0xFF).toByte()
        buf[1] = ((chk ushr 8) and 0xFF).toByte()
        return buf
    }

    /**
     * Splits a packed printhead raster into 4096-byte print buffers for one page (`buffer.rs::split_into_buffers`).
     */
    fun splitIntoPrintBuffers(
        raster: PackedPrintheadRaster,
        marginTopDots: Int,
        marginBottomDots: Int,
        density: Int,
        printEndOnLastBuffer: Boolean = true,
    ): List<ByteArray> {
        val bpl = raster.bytesPerLine
        require(bpl > 0) { "bytesPerLine must be > 0" }
        val maxColsPerBuf = (MAX_BUF_DATA / bpl).coerceAtLeast(1)
        val printableCols = (raster.feedColumns - marginTopDots - marginBottomDots).coerceAtLeast(0)
        val chunks = mutableListOf<Pair<Int, Int>>()
        var startCol = 0
        while (startCol < printableCols) {
            val count = (printableCols - startCol).coerceAtMost(maxColsPerBuf)
            chunks += startCol to count
            startCol += count
        }
        if (chunks.isEmpty()) {
            chunks += 0 to 0
        }
        val lastIdx = chunks.lastIndex
        return chunks.mapIndexed { idx, (colOffset, count) ->
            val srcStart = (marginTopDots + colOffset) * bpl
            val srcEnd = (srcStart + count * bpl).coerceAtMost(raster.data.size)
            val slice = if (srcStart in 0 until srcEnd) {
                raster.data.copyOfRange(srcStart, srcEnd)
            } else {
                ByteArray(0)
            }
            buildPrintBuffer(
                imageChunk = slice,
                bytesPerLine = bpl,
                colsInBuf = count,
                pageStart = idx == 0,
                pageEnd = idx == lastIdx,
                printEnd = idx == lastIdx && printEndOnLastBuffer,
                marginTopDots = marginTopDots,
                marginBottomDots = marginBottomDots,
                density = density,
            )
        }
    }

    /**
     * Vendor Android `T50PlusPrint.multiCompression` speed table (`speed.rs::calc_speed`).
     */
    fun calcSpeed(avgCompressedBytesPerBuffer: Int): Int {
        for ((threshold, speed) in SPEED_STEPS) {
            if (avgCompressedBytesPerBuffer > threshold) return speed
        }
        return MAX_SPEED
    }

    /**
     * Compresses print buffers into grouped LZMA1 blocks (`<= 4096` bytes each, up to [maxGroupBuffers]
     * concatenated 4096-byte print buffers per block) and computes the uniform page speed.
     */
    fun compressBuffersGrouped(
        buffers: List<ByteArray>,
        maxGroupBuffers: Int = 4,
        fixedSpeedOverride: Int? = null,
    ): CompressedSupvanPage {
        require(buffers.isNotEmpty()) { "buffers cannot be empty" }
        val blocks = mutableListOf<CompressedSupvanBlock>()
        var pageSpeed = MAX_SPEED
        var index = 0
        while (index < buffers.size) {
            var take = maxGroupBuffers.coerceAtLeast(1).coerceAtMost(buffers.size - index)
            var compressed: ByteArray
            while (true) {
                val combined = concatBuffers(buffers, index, take)
                compressed = LzmaEncoder.compress(combined)
                if (compressed.size <= MAX_COMPRESSED_BLOCK) break
                if (take == 1) {
                    throw PrinterError.CompressionOverflow(compressed.size)
                }
                take--
            }
            val blockSpeed = calcSpeed(compressed.size / take)
            if (blockSpeed < pageSpeed) pageSpeed = blockSpeed
            blocks += CompressedSupvanBlock(compressed, take)
            index += take
        }
        return CompressedSupvanPage(
            blocks = blocks,
            speed = fixedSpeedOverride ?: pageSpeed,
        )
    }

    private fun concatBuffers(buffers: List<ByteArray>, start: Int, count: Int): ByteArray {
        val total = (0 until count).sumOf { buffers[start + it].size }
        val out = ByteArray(total)
        var pos = 0
        for (i in 0 until count) {
            val b = buffers[start + i]
            System.arraycopy(b, 0, out, pos, b.size)
            pos += b.size
        }
        return out
    }

    /**
     * Splits a compressed block (or bulk payload) into 512-byte `7E 5A FC 01 10 02 | AA BB` data frames.
     *
     * Verified against `data.rs::build_data_frames`, `t5080-bt.ts::btDataFrames`, and `labelibre/protocol.py::data_frames`:
     * - `[0..1]` `7E 5A`
     * - `[2..3]` `FC 01` (508 LE = 512 - 4)
     * - `[4..5]` `10 02`
     * - `[6..7]` `AA BB`
     * - `[8..9]` `checksum16(frame[10..512])` LE
     * - `[10]`   packet index (0-based)
     * - `[11]`   total packet count
     * - `[12..512]` 500 bytes payload (zero-padded)
     */
    fun buildDataFrames(payload: ByteArray): List<ByteArray> {
        require(payload.isNotEmpty()) { "data payload cannot be empty" }
        val totalPackets = (payload.size + DATA_PAYLOAD_SIZE - 1) / DATA_PAYLOAD_SIZE
        require(totalPackets <= 255) { "payload requires $totalPackets packets (> 255)" }
        val frames = ArrayList<ByteArray>(totalPackets)
        val framePayloadLen = DATA_FRAME_LEN - FRAME_HEADER_LEN // 508 = 0x01FC
        for (i in 0 until totalPackets) {
            val frame = ByteArray(DATA_FRAME_LEN)
            frame[0] = MAGIC_1
            frame[1] = MAGIC_2
            frame[2] = (framePayloadLen and 0xFF).toByte()
            frame[3] = ((framePayloadLen ushr 8) and 0xFF).toByte()
            frame[4] = PROTO_ID
            frame[5] = PROTO_VER_DATA
            frame[6] = DATA_MAGIC_1
            frame[7] = DATA_MAGIC_2
            frame[10] = (i and 0xFF).toByte()
            frame[11] = (totalPackets and 0xFF).toByte()
            val srcOffset = i * DATA_PAYLOAD_SIZE
            val copyLen = (payload.size - srcOffset).coerceAtMost(DATA_PAYLOAD_SIZE)
            System.arraycopy(payload, srcOffset, frame, 12, copyLen)
            val chk = checksum16(frame, 10, DATA_FRAME_LEN)
            frame[8] = (chk and 0xFF).toByte()
            frame[9] = ((chk ushr 8) and 0xFF).toByte()
            frames += frame
        }
        return frames
    }

    /**
     * Encodes an 80-byte synthetic material record for `CMD_SET_RFID_DATA (0x5D)`, enabling
     * third-party / no-chip thermal rolls to clear `label_rw_error` (`rfid.rs::RfidMaterial::encode`).
     */
    fun buildSyntheticRfidRecord(
        spec: LabelPaperSpec,
        catalogueCode: Int = RFID_NON_CATALOGUE_CODE,
        remainingCount: Int = RFID_DEFAULT_REMAINING,
    ): ByteArray {
        val buf = ByteArray(RFID_RECORD_LEN)
        val uuidBytes = syntheticUuidBytes(catalogueCode)
        System.arraycopy(uuidBytes, 0, buf, 0, 7)

        val f = RFID_FIELD_BASE
        buf[f + 8] = (catalogueCode and 0xFF).toByte()
        buf[f + 9] = ((catalogueCode ushr 8) and 0xFF).toByte()
        buf[f + 10] = (spec.type.wireCode and 0xFF).toByte()
        buf[f + 11] = spec.widthMm.coerceAtMost(50).toByte()
        buf[f + 12] = spec.heightMm.coerceAtMost(120).toByte()
        buf[f + 13] = 1 // custom_id = 1 (vendor default for synthetic records)
        buf[f + 14] = spec.gapMm.toByte()
        buf[f + 15] = 0 // tail_mm
        putU32Le(buf, f + 16, remainingCount.toLong())
        val (heat5, heat40) = if (spec.type == LabelPaperType.BLACK_MARK) {
            HEAT_TIME_5_BLACK_MARK to HEAT_TIME_40_BLACK_MARK
        } else {
            HEAT_TIME_5_STANDARD to HEAT_TIME_40_STANDARD
        }
        putU16Le(buf, f + 20, heat5)
        putU16Le(buf, f + 22, heat40)
        // f+24..f+48 TimeStamp + padding + Cipertext stay zero (verified in rfid.rs)
        // opt_threshold = (0, 0), opt_index = 0, heat_index = 2
        buf[f + 53] = 2
        return buf
    }

    fun syntheticUuidBytes(catalogueCode: Int): ByteArray {
        val digits = catalogueCode.coerceAtLeast(0).toString().map { it - '0' }
        return ByteArray(7) { idx ->
            val hi = digits.getOrElse(idx * 2) { 0 }
            val lo = digits.getOrElse(idx * 2 + 1) { 0 }
            ((hi shl 4) or lo).toByte()
        }
    }

    // --- Response validation & parsing ---

    fun validateResponse(frame: ByteArray, expectedCmd: Int): Boolean =
        frame.size >= CMD_OFFSET + 1 &&
            frame[0] == MAGIC_1 &&
            frame[1] == MAGIC_2 &&
            (frame[CMD_OFFSET].toInt() and 0xFF) == (expectedCmd and 0xFF)

    /**
     * Parses `CMD_INQUIRY_STA` (0x11) BT response (`status.rs::parse_status` + `t5080-bt.ts::getStatus`).
     */
    fun parseStatusFrame(frame: ByteArray): PrinterStatus? {
        if (!validateResponse(frame, CMD_INQUIRY_STA) || frame.size < BT_STATUS_MIN_LEN) {
            return null
        }
        val b0 = frame[BT_STATUS_OFFSET].toInt() and 0xFF
        val b1 = frame[BT_STATUS_OFFSET + 1].toInt() and 0xFF
        val b2 = frame[BT_STATUS_OFFSET + 2].toInt() and 0xFF
        val b3 = frame[BT_STATUS_OFFSET + 3].toInt() and 0xFF
        val printCount = getU16Le(frame, BT_STATUS_OFFSET + 4)

        var batteryVolts: Float? = null
        var batteryPercent: Int? = null
        if (frame.size >= 26) {
            val mv = getU16Le(frame, 24)
            if (mv > 0) {
                val v = mv / 1000f
                batteryVolts = v
                batteryPercent = PrinterStatus.batteryPercentFromVolts(v)
            }
        }

        return PrinterStatus(
            bufFull = (b0 and 0x01) != 0,
            labelRwError = (b0 and 0x02) != 0,
            labelEnd = (b0 and 0x04) != 0,
            labelModeError = (b0 and 0x08) != 0,
            rollNotSeated = (b0 and 0x10) != 0,
            ribbonEnd = (b0 and 0x20) != 0,
            lowBattery = (b0 and 0x40) != 0,
            deviceBusy = (b1 and 0x04) != 0,
            headTempHigh = (b1 and 0x08) != 0,
            coverOpen = (b2 and 0x08) != 0,
            usbInserted = (b2 and 0x10) != 0,
            printing = (b2 and 0x40) != 0,
            labelNotInstalled = (b3 and 0x01) != 0,
            charging = (b3 and 0x80) != 0,
            printCount = printCount,
            batteryVolts = batteryVolts,
            batteryPercent = batteryPercent,
            rawRegs = byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte(), b3.toByte()),
        )
    }

    /**
     * Parses `CMD_RETURN_MAT` (0x30) BT response (`status.rs::parse_material` + `parse_material_payload`).
     *
     * Payload starts at `frame[22]`:
     * - `[0..6]`  7-byte RFID tag UID (all zero -> no-chip third-party roll)
     * - `[7..14]` 8-byte RFID code/signature
     * - `[15..16]` LE u16 label SN / catalogue code
     * - `[17]`    paper type (`PaperTypeEnum`)
     * - `[18]`    width_mm (across printhead)
     * - `[19]`    height_mm (along feed)
     * - `[20]`    gap_mm
     * - `[21..24]` LE u32 remaining labels (optional if payload length >= 25)
     */
    fun parseMaterialFrame(frame: ByteArray, fallbackSpec: LabelPaperSpec): DetectedMedia? {
        if (!validateResponse(frame, CMD_RETURN_MAT) || frame.size < BT_RESP_HEADER_LEN + 21) {
            return null
        }
        val p = BT_RESP_HEADER_LEN
        val uuidHex = hexUpper(frame, p, 7)
        val codeHex = hexUpper(frame, p + 7, 8)
        val sn = getU16Le(frame, p + 15)
        val paperTypeCode = frame[p + 17].toInt() and 0xFF
        val widthMm = frame[p + 18].toInt() and 0xFF
        val heightMm = frame[p + 19].toInt() and 0xFF
        val rawGap = frame[p + 20].toInt() and 0xFF
        val gapMm = if (rawGap > 8) 3 else rawGap
        val remaining = if (frame.size >= p + 25) getU32Le(frame, p + 21).toInt().coerceAtLeast(0) else null

        val hasRealChip = uuidHex.any { it != '0' } &&
            widthMm in LabelPaperSpec.MIN_WIDTH_MM..LabelPaperSpec.MAX_WIDTH_MM &&
            heightMm in LabelPaperSpec.MIN_HEIGHT_MM..LabelPaperSpec.MAX_HEIGHT_MM

        if (!hasRealChip) {
            return DetectedMedia.NoChipFallback(
                fallbackSpec = fallbackSpec,
                rawUuidHex = uuidHex,
            )
        }

        val paperType = LabelPaperType.fromWireCode(paperTypeCode)
        val spec = LabelPaperSpec(
            id = "rfid-${widthMm}x${heightMm}-${paperType.wireCode}",
            widthMm = widthMm,
            heightMm = heightMm,
            gapMm = if (paperType == LabelPaperType.CONTINUOUS) 0 else gapMm,
            type = paperType,
            labelCode = sn,
        )
        return DetectedMedia.RfidDetected(
            spec = spec,
            uuidHex = uuidHex,
            codeHex = codeHex,
            remainingCount = remaining,
            serialNumber = sn,
        )
    }

    /** Parses `CMD_RD_DEV_NAME` (0x16) ASCII device name (`status.rs::parse_device_name`). */
    fun parseDeviceNameFrame(frame: ByteArray): String? {
        if (!validateResponse(frame, CMD_RD_DEV_NAME) || frame.size < BT_RESP_HEADER_LEN + 1) {
            return null
        }
        val payloadLen = getU16Le(frame, 2)
        val dataLen = (payloadLen - DEV_NAME_PAYLOAD_PREFIX).coerceAtLeast(0)
            .coerceAtMost(frame.size - BT_RESP_HEADER_LEN)
        if (dataLen == 0) return null
        return nulTerminatedAscii(frame, BT_RESP_HEADER_LEN, dataLen)
    }

    /** Parses `CMD_READ_FWVER` (0xC5) single-byte firmware version (`status.rs::parse_firmware_version`). */
    fun parseFirmwareVersionFrame(frame: ByteArray): Int? {
        if (!validateResponse(frame, CMD_READ_FWVER) || frame.size < BT_RESP_HEADER_LEN + 1) {
            return null
        }
        return frame[BT_RESP_HEADER_LEN].toInt() and 0xFF
    }

    /** Parses `CMD_READ_REV` (0x17) 3-byte ASCII revision string (`status.rs::parse_version`). */
    fun parseRevisionFrame(frame: ByteArray): String? {
        if (!validateResponse(frame, CMD_READ_REV) || frame.size < BT_RESP_HEADER_LEN + 3) {
            return null
        }
        return nulTerminatedAscii(frame, BT_RESP_HEADER_LEN, 3)
    }

    /**
     * Stateful byte-stream reassembler for `7E 5A` response frames split across arbitrary
     * BLE notifications or RFCOMM reads (`ble.py::_on_notify`, `t5080-bt.ts::FrameChannel.receive`).
     */
    class FrameAccumulator(private val maxFrameBytes: Int = 2048) {
        private var pending = ByteArray(0)

        fun clear() {
            pending = ByteArray(0)
        }

        fun push(chunk: ByteArray): List<ByteArray> {
            if (chunk.isEmpty()) return emptyList()
            val buf = ByteArray(pending.size + chunk.size)
            System.arraycopy(pending, 0, buf, 0, pending.size)
            System.arraycopy(chunk, 0, buf, pending.size, chunk.size)

            val out = mutableListOf<ByteArray>()
            var i = 0
            while (i < buf.size) {
                while (i + 1 < buf.size && !(buf[i] == MAGIC_1 && buf[i + 1] == MAGIC_2)) {
                    i++
                }
                if (i + 1 >= buf.size) {
                    // Preserve a lone trailing 0x7E in case 0x5A arrives in the next chunk.
                    if (i < buf.size && buf[i] == MAGIC_1) break
                    i = buf.size
                    break
                }
                if (i + FRAME_HEADER_LEN > buf.size) break
                val totalLen = FRAME_HEADER_LEN + getU16Le(buf, i + 2)
                if (totalLen < 8 || totalLen > maxFrameBytes) {
                    // False magic hit inside noise; advance past 0x7E and resync.
                    i++
                    continue
                }
                if (i + totalLen > buf.size) break
                out += buf.copyOfRange(i, i + totalLen)
                i += totalLen
            }
            pending = if (i < buf.size) buf.copyOfRange(i, buf.size) else ByteArray(0)
            return out
        }
    }

    // --- Helpers ---

    private fun getU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun getU32Le(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)

    private fun putU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32Le(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun hexUpper(buf: ByteArray, offset: Int, len: Int): String {
        val sb = StringBuilder(len * 2)
        for (i in 0 until len) {
            sb.append(String.format(Locale.ROOT, "%02X", buf[offset + i].toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun nulTerminatedAscii(buf: ByteArray, offset: Int, len: Int): String? {
        val end = (0 until len).firstOrNull { buf[offset + it].toInt() == 0 } ?: len
        if (end <= 0) return null
        val sb = StringBuilder(end)
        for (i in 0 until end) {
            val c = buf[offset + i].toInt() and 0xFF
            if (c in 0x20..0x7E) sb.append(c.toChar())
        }
        return sb.toString().trim().takeIf(String::isNotEmpty)
    }
}
