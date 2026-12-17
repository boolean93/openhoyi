package io.openhoyi.printer.supvan

import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.MonoBitmap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden wire-format test vectors cross-verified against:
 * - `heeen/supvan-cups` (`crates/supvan-proto/src/{cmd,status,buffer,data,rfid,speed}.rs`)
 * - `khromov/supvan-katasymbol-printer-web-ui` (`src/lib/printer/families/t5080-bt.ts`)
 * - `louisalexander/labelibre` (`supvan/protocol.py`)
 */
class Supvan7E5ACodecGoldenTest {
    @Test
    fun goldenCheckDeviceCommandFrameMatchesReferenceBytes() {
        // Golden vector from heeen/supvan-cups/src/cmd.rs::test_make_cmd_check_device
        val frame = Supvan7E5ACodec.buildCommandFrame(Supvan7E5ACodec.CMD_CHECK_DEVICE, 0, 0)
        val expected = byteArrayOf(
            0x7E, 0x5A, 0x0C, 0x00, 0x10, 0x01, 0xAA.toByte(), 0x12,
            0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
        )
        assertArrayEquals(expected, frame)
    }

    @Test
    fun goldenNextZippedBulkCommandFrameMatchesReferenceBytes() {
        // Golden vector from heeen/supvan-cups/src/cmd.rs::test_make_cmd_start_trans(0x5C, 512, 3)
        // Checksum = 0x00 + 0x01 + 0x00 + 0x02 + 0x03 + 0x00 = 0x0006
        val frame = Supvan7E5ACodec.buildCommandFrame(Supvan7E5ACodec.CMD_NEXT_ZIPPEDBULK, 512, 3)
        val expected = byteArrayOf(
            0x7E, 0x5A, 0x0C, 0x00, 0x10, 0x01, 0xAA.toByte(), 0x5C,
            0x06, 0x00, 0x00, 0x01, 0x00, 0x02, 0x03, 0x00,
        )
        assertArrayEquals(expected, frame)
    }

    @Test
    fun goldenDataFrameLayoutAndChecksumMatchReference() {
        // 1100 bytes -> 3 packets (500 + 500 + 100 zero-padded)
        val payload = ByteArray(1100) { 0x42 }
        val frames = Supvan7E5ACodec.buildDataFrames(payload)
        assertEquals(3, frames.size)

        frames.forEachIndexed { idx, frame ->
            assertEquals(512, frame.size)
            assertEquals(0x7E.toByte(), frame[0])
            assertEquals(0x5A.toByte(), frame[1])
            assertEquals(0xFC.toByte(), frame[2])
            assertEquals(0x01.toByte(), frame[3])
            assertEquals(0x10.toByte(), frame[4])
            assertEquals(0x02.toByte(), frame[5])
            assertEquals(0xAA.toByte(), frame[6])
            assertEquals(0xBB.toByte(), frame[7])
            assertEquals(idx.toByte(), frame[10])
            assertEquals(3.toByte(), frame[11])
            val expectedChk = Supvan7E5ACodec.checksum16(frame, 10, 512)
            assertEquals((expectedChk and 0xFF).toByte(), frame[8])
            assertEquals(((expectedChk ushr 8) and 0xFF).toByte(), frame[9])
        }
        // Last packet: 100 bytes of 0x42 followed by 400 zero bytes
        for (i in 0 until 100) assertEquals(0x42.toByte(), frames[2][12 + i])
        for (i in 100 until 500) assertEquals(0x00.toByte(), frames[2][12 + i])
    }

    @Test
    fun goldenPrintBufferHeaderPageRegBitsAndStrideChecksum() {
        // Verified against heeen/supvan-cups/src/buffer.rs::test_build_page_reg_bits_first_last & test_build_print_buffer_checksum
        val imageData = ByteArray(84 * 48) { 0x55 }
        val buf = Supvan7E5ACodec.buildPrintBuffer(
            imageChunk = imageData,
            bytesPerLine = 48,
            colsInBuf = 84,
            pageStart = true,
            pageEnd = true,
            printEnd = true,
            marginTopDots = 8,
            marginBottomDots = 8,
            density = 4,
        )
        assertEquals(4096, buf.size)
        // PAGE_REG_BITS: b0 = PageSt(0x02)|PageEnd(0x04)|PrtEnd(0x08) = 0x0E
        assertEquals(0x0E.toByte(), buf[2])
        // b1 = first_cut(0) | (nodu=4 << 2 = 0x10) | (mat=1 << 6 = 0x40) = 0x50
        assertEquals(0x50.toByte(), buf[3])
        assertEquals(84.toByte(), buf[4])
        assertEquals(0.toByte(), buf[5])
        assertEquals(48.toByte(), buf[6])
        assertEquals(8.toByte(), buf[8])
        assertEquals(8.toByte(), buf[10])
        assertEquals(4.toByte(), buf[12])

        // Verify stride-256 checksum matches independent computation
        val dataEnd = 84 * 48 + 14 // 4046 -> strides at 255, 511, ..., 3839 (15 strides)
        var expected = (2 until 14).sumOf { buf[it].toInt() and 0xFF }
        var k = 255
        while (k < dataEnd) {
            expected += buf[k].toInt() and 0xFF
            k += 256
        }
        val actual = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
        assertEquals(expected and 0xFFFF, actual)
    }

    @Test
    fun goldenSplit40x30LabelProduces3PrintBuffers() {
        // 40x30mm = 240 cols, margins 8+8 -> 224 printable cols, max 84 cols/buf -> 84+84+56 = 3 buffers
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)
        val raster = bmp.packColumnMajorForPrinthead()
        val buffers = Supvan7E5ACodec.splitIntoPrintBuffers(raster, marginTopDots = 8, marginBottomDots = 8, density = 8)
        assertEquals(3, buffers.size)
        // First buffer: PageSt only (0x02)
        assertEquals(0x02.toByte(), buffers[0][2])
        // Middle buffer: no start/end flags (0x00)
        assertEquals(0x00.toByte(), buffers[1][2])
        // Last buffer: PageEnd | PrtEnd (0x0C)
        assertEquals(0x0C.toByte(), buffers[2][2])
    }

    @Test
    fun goldenSyntheticRfidRecordMatchesVendorOffsets() {
        // Verified against heeen/supvan-cups/src/rfid.rs tests
        val record = Supvan7E5ACodec.buildSyntheticRfidRecord(SupvanMediaCatalog.SPEC_40x30)
        assertEquals(80, record.size)
        // UUID for 30000 -> [0x30, 0, 0, 0, 0, 0, 0]
        assertArrayEquals(byteArrayOf(0x30, 0, 0, 0, 0, 0, 0), record.copyOfRange(0, 7))
        // MatType = DieCut(1) at offset 26
        assertEquals(1.toByte(), record[26])
        // width=40 at 27, length=30 at 28, custom_id=1 at 29, gap=3 at 30
        assertEquals(40.toByte(), record[27])
        assertEquals(30.toByte(), record[28])
        assertEquals(1.toByte(), record[29])
        assertEquals(3.toByte(), record[30])
        // HeatTime5 = 1700 (0x06A4) at [36..37], HeatTime40 = 1200 (0x04B0) at [38..39]
        assertEquals(0xA4.toByte(), record[36])
        assertEquals(0x06.toByte(), record[37])
        assertEquals(0xB0.toByte(), record[38])
        assertEquals(0x04.toByte(), record[39])
        // Anti-counterfeit TimeStamp + Cipertext [40..63] stay zero
        assertTrue(record.copyOfRange(40, 64).all { it == 0.toByte() })
        // HeatIndex = 2 at offset 69
        assertEquals(2.toByte(), record[69])
    }

    @Test
    fun statusFrameParsesFlagsAndBatteryVoltage() {
        val frame = ByteArray(26)
        frame[0] = 0x7E
        frame[1] = 0x5A
        frame[2] = 22
        frame[7] = Supvan7E5ACodec.CMD_INQUIRY_STA.toByte()
        frame[14] = 0x41.toByte() // bufFull | lowBattery
        frame[15] = 0x04.toByte() // deviceBusy
        frame[16] = 0x48.toByte() // coverOpen | printing
        frame[17] = 0x81.toByte() // labelNotInstalled | charging
        frame[18] = 0x05          // printCount = 5
        // Battery voltage: 7400 mV (0x1CE8 LE)
        frame[24] = 0xE8.toByte()
        frame[25] = 0x1C.toByte()

        val status = Supvan7E5ACodec.parseStatusFrame(frame)
        assertNotNull(status)
        status!!
        assertTrue(status.bufFull)
        assertTrue(status.lowBattery)
        assertTrue(status.deviceBusy)
        assertTrue(status.coverOpen)
        assertTrue(status.printing)
        assertTrue(status.labelNotInstalled)
        assertTrue(status.charging)
        assertEquals(5, status.printCount)
        assertEquals(7.4f, status.batteryVolts!!, 0.001f)
        assertEquals(50, status.batteryPercent)
    }

    @Test
    fun materialFrameDistinguishesGenuineRfidFromNoChipRoll() {
        // Genuine RFID roll: 40x30mm DieCut, 142 remaining
        val rfidFrame = ByteArray(47)
        rfidFrame[0] = 0x7E; rfidFrame[1] = 0x5A; rfidFrame[2] = 43
        rfidFrame[7] = Supvan7E5ACodec.CMD_RETURN_MAT.toByte()
        // UID at 22..28
        byteArrayOf(0x1D, 0x98.toByte(), 0x78, 0x7F, 0x02, 0x10, 0x80.toByte()).copyInto(rfidFrame, 22)
        // SN at 37..38 = 5401 (0x1519)
        rfidFrame[37] = 0x19; rfidFrame[38] = 0x15
        rfidFrame[39] = LabelPaperType.DIE_CUT.wireCode.toByte()
        rfidFrame[40] = 40 // width
        rfidFrame[41] = 30 // height
        rfidFrame[42] = 3  // gap
        rfidFrame[43] = 142.toByte() // remaining LE u32

        val media = Supvan7E5ACodec.parseMaterialFrame(rfidFrame, SupvanMediaCatalog.SPEC_50x30)
        assertTrue(media is DetectedMedia.RfidDetected)
        val rfid = media as DetectedMedia.RfidDetected
        assertEquals("1D98787F021080", rfid.uuidHex)
        assertEquals(40, rfid.spec.widthMm)
        assertEquals(30, rfid.spec.heightMm)
        assertEquals(142, rfid.remainingCount)

        // All-zero UID -> NoChipFallback using user's fallback spec
        val noChipFrame = ByteArray(47)
        noChipFrame[0] = 0x7E; noChipFrame[1] = 0x5A; noChipFrame[2] = 43
        noChipFrame[7] = Supvan7E5ACodec.CMD_RETURN_MAT.toByte()
        val fallback = Supvan7E5ACodec.parseMaterialFrame(noChipFrame, SupvanMediaCatalog.SPEC_50x30)
        assertTrue(fallback is DetectedMedia.NoChipFallback)
        assertEquals(SupvanMediaCatalog.SPEC_50x30, (fallback as DetectedMedia.NoChipFallback).fallbackSpec)
    }

    @Test
    fun frameAccumulatorReassemblesSplitAndNoisyBleNotifications() {
        val acc = Supvan7E5ACodec.FrameAccumulator()
        val fullFrame = ByteArray(20).apply {
            this[0] = 0x7E; this[1] = 0x5A; this[2] = 16; this[3] = 0
            this[7] = Supvan7E5ACodec.CMD_INQUIRY_STA.toByte()
            this[14] = 0x01
        }
        // Prefix garbage + split right between 0x7E and 0x5A + second half
        assertTrue(acc.push(byteArrayOf(0x00, 0xFF.toByte(), 0x7E)).isEmpty())
        assertTrue(acc.push(fullFrame.copyOfRange(1, 10)).isEmpty())
        val frames = acc.push(fullFrame.copyOfRange(10, 20))
        assertEquals(1, frames.size)
        assertArrayEquals(fullFrame, frames[0])
    }

    @Test
    fun speedTableMatchesReferenceThresholds() {
        assertEquals(10, Supvan7E5ACodec.calcSpeed(3001))
        assertEquals(15, Supvan7E5ACodec.calcSpeed(3000))
        assertEquals(20, Supvan7E5ACodec.calcSpeed(2501))
        assertEquals(25, Supvan7E5ACodec.calcSpeed(2001))
        assertEquals(40, Supvan7E5ACodec.calcSpeed(1501))
        assertEquals(45, Supvan7E5ACodec.calcSpeed(1001))
        assertEquals(55, Supvan7E5ACodec.calcSpeed(501))
        assertEquals(60, Supvan7E5ACodec.calcSpeed(500))
    }

    @Test
    fun mediaCatalogIdentifiesT50ProPrefixesAndRejectsNonSupvanDevices() {
        assertEquals("T50 Pro", SupvanMediaCatalog.identifyModel("T0145B2501010001"))
        assertEquals("T50M Pro", SupvanMediaCatalog.identifyModel("T0117A2410211517"))
        assertEquals("Supvan T50", SupvanMediaCatalog.identifyModel("SUPVAN-T50PRO"))
        assertNull(SupvanMediaCatalog.identifyModel("HOYI-COFFEE-01"))
        assertNull(SupvanMediaCatalog.identifyModel("BOOKOO_SC"))
        assertFalse(SupvanMediaCatalog.isCandidateSupvanPrinter("HOYI-COFFEE-01", "11:22:33:44:55:66"))
        assertTrue(SupvanMediaCatalog.isCandidateSupvanPrinter(null, "A4:93:40:12:34:56"))
        assertTrue(
            SupvanMediaCatalog.isCandidateSupvanPrinter(
                null,
                "11:22:33:44:55:66",
                listOf(SupvanMediaCatalog.PRIMARY_BLE_SERVICE_UUID),
            ),
        )
    }
}
