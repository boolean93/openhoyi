package io.openhoyi.printer

import io.openhoyi.printer.supvan.SupvanMediaCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonoBitmapAndDitherTest {
    @Test
    fun narrowLabelIsCenteredAndMirroredAcross384DotHead() {
        // 40mm = 320 dots centered in 384 dots -> offset = (384 - 320) / 2 = 32 dots (4 bytes each side)
        val bmp = MonoBitmap(width = 320, height = 2)
        // Leftmost pixel (x=0, y=0) -> mirrored -> orientedX=319 -> headDot = 319 + 32 = 351 -> byte 43, bit 7
        bmp.set(0, 0, true)
        // Rightmost pixel (x=319, y=1) -> mirrored -> orientedX=0 -> headDot = 32 -> byte 4, bit 0
        bmp.set(319, 1, true)

        val packed = bmp.packColumnMajorForPrinthead(headWidthDots = 384, mirrorAcrossHead = true)
        assertEquals(2, packed.feedColumns)
        assertEquals(48, packed.bytesPerLine)
        assertEquals(2 * 48, packed.data.size)

        // Row 0: only byte 43 bit 7 set (0x80)
        assertEquals(0x80.toByte(), packed.data[43])
        for (b in 0 until 48) {
            if (b != 43) assertEquals("row 0 byte $b", 0.toByte(), packed.data[b])
        }

        // Row 1: only byte 4 bit 0 set (0x01)
        assertEquals(0x01.toByte(), packed.data[48 + 4])
        for (b in 0 until 48) {
            if (b != 4) assertEquals("row 1 byte $b", 0.toByte(), packed.data[48 + b])
        }
    }

    @Test
    fun nonMultipleOfEightWidthPacksCleanlyWithoutOutOfBounds() {
        // 10 dots wide, unmirrored, on a 24-dot head -> offset = (24 - 10) / 2 = 7
        val bmp = MonoBitmap(width = 10, height = 1)
        bmp.set(0, 0, true) // headDot = 7 -> byte 0 bit 7 (0x80)
        bmp.set(9, 0, true) // headDot = 16 -> byte 2 bit 0 (0x01)

        val packed = bmp.packColumnMajorForPrinthead(headWidthDots = 24, mirrorAcrossHead = false)
        assertEquals(3, packed.bytesPerLine)
        assertEquals(0x80.toByte(), packed.data[0])
        assertEquals(0x00.toByte(), packed.data[1])
        assertEquals(0x01.toByte(), packed.data[2])
    }

    @Test
    fun oversized50mmRollIsCroppedSymmetricallyOn48mmHead() {
        // 50mm = 400 dots on 48mm = 384-dot head -> 8 dots (1mm) cropped from left & right
        val bmp = MonoBitmap(width = 400, height = 1)
        bmp.set(0, 0, true)     // cropped out
        bmp.set(399, 0, true)   // cropped out
        bmp.set(8, 0, true)     // right edge of surviving window (mirrored -> dot 383)
        bmp.set(391, 0, true)   // left edge of surviving window (mirrored -> dot 0)

        val packed = bmp.packColumnMajorForPrinthead(headWidthDots = 384, mirrorAcrossHead = true)
        assertEquals(48, packed.bytesPerLine)
        assertEquals(0x01.toByte(), packed.data[0])
        assertEquals(0x80.toByte(), packed.data[47])
        // Only 2 dots total set
        val setBits = packed.data.sumOf { Integer.bitCount(it.toInt() and 0xFF) }
        assertEquals(2, setBits)
    }

    @Test
    fun hybridBinarizationKeepsQrZonePureCrispAndDithersGrayArea() {
        val w = 40
        val h = 20
        val hardLuma = IntArray(w * h) { 255 }
        val ditherLuma = IntArray(w * h) { 255 }
        val ditherMask = BooleanArray(w * h) { false }

        // Left half (0..19): QR checkerboard on hard layer (pure black=0 / white=255), dither masked OFF
        for (y in 0 until h) {
            for (x in 0 until 20) {
                hardLuma[y * w + x] = if (((x / 2) + (y / 2)) % 2 == 0) 0 else 255
                // Put mid-gray in dither layer under QR too to prove mask prevents bleed
                ditherLuma[y * w + x] = 128
                ditherMask[y * w + x] = false
            }
        }
        // Right half (20..39): 50% gray shading on dither layer, dither masked ON
        for (y in 0 until h) {
            for (x in 20 until w) {
                ditherLuma[y * w + x] = 128
                ditherMask[y * w + x] = true
            }
        }

        val out = DitherEngine.composeHybrid(
            hardLayerLuma = hardLuma,
            ditherLayerLuma = ditherLuma,
            width = w,
            height = h,
            ditherMask = ditherMask,
        )

        // Assert QR left half matches exact checkerboard with zero noise
        for (y in 0 until h) {
            for (x in 0 until 20) {
                val expected = ((x / 2) + (y / 2)) % 2 == 0
                assertEquals("QR pixel ($x,$y)", expected, out.get(x, y))
            }
        }
        // Assert right half produced balanced ~50% halftone dots (not all black or all white)
        var rightBlacks = 0
        for (y in 0 until h) {
            for (x in 20 until w) {
                if (out.get(x, y)) rightBlacks++
            }
        }
        val rightTotal = 20 * h
        assertTrue("Expected ~50% black halftone dots, got $rightBlacks/$rightTotal", rightBlacks in (rightTotal * 35 / 100)..(rightTotal * 65 / 100))
    }

    @Test
    fun selfTestPatternHasAsymmetricTopLeftMarkerAndNonZeroInk() {
        val pattern = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x30)
        assertEquals(320, pattern.width)
        assertEquals(240, pattern.height)
        assertTrue(pattern.blackPixelCount() > 500)
        // Top-left marker present, symmetric top-right corner empty
        assertTrue(pattern.get(15, 23))
        assertFalse(pattern.get(320 - 16, 23))
    }
}
