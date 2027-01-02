package io.openhoyi.printer.marklife

import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.Adler32
import java.util.zip.Inflater

class ZlibWindow10EncoderTest {
    @Test
    fun headerAndTrailerMatchRfc1950WindowBits10() {
        val sample = ByteArray(1024) { (it % 17).toByte() }
        val compressed = ZlibWindow10Encoder.compress(sample)
        assertTrue(compressed.size >= 6)

        val cmf = compressed[0].toInt() and 0xFF
        val flg = compressed[1].toInt() and 0xFF
        assertEquals("CMF must declare DEFLATE + CINFO=2 (windowBits=10)", 0x28, cmf)
        assertEquals("RFC 1950 FCHECK must be divisible by 31", 0, ((cmf shl 8) or flg) % 31)
        assertEquals("FDICT flag must be 0", 0, flg and 0x20)

        val expectedAdler = Adler32().apply { update(sample) }.value.toInt()
        val tail = compressed.size - 4
        val actualAdler = ((compressed[tail].toInt() and 0xFF) shl 24) or
            ((compressed[tail + 1].toInt() and 0xFF) shl 16) or
            ((compressed[tail + 2].toInt() and 0xFF) shl 8) or
            (compressed[tail + 3].toInt() and 0xFF)
        assertEquals(expectedAdler, actualAdler)
        assertEquals(expectedAdler, ZlibWindow10Encoder.computeAdler32(sample))
    }

    @Test
    fun losslessRoundtripAcrossBoundarySizesAndPatterns() {
        val rng = Random(20270102L)
        val cases = listOf(
            "empty" to ByteArray(0),
            "1B" to byteArrayOf(0x5A),
            "2B" to byteArrayOf(0x12, 0x34),
            "3B" to byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 0xAA.toByte()),
            "exact-762B" to ByteArray(762) { (it * 31).toByte() },
            "exact-1024B" to ByteArray(1024) { (it % 48).toByte() },
            "all-white-40x60" to ByteArray(48 * 480) { 0x00 },
            "all-black-40x60" to ByteArray(48 * 480) { 0xFF.toByte() },
            "checkerboard-40x60" to ByteArray(48 * 480) { idx -> if ((idx / 48) % 2 == 0) 0xAA.toByte() else 0x55 },
            "long-48x150" to ByteArray(48 * 1200) { idx -> if (idx % 48 in 4..43 && (idx / 48) % 5 == 0) 0x3C else 0x00 },
            "high-entropy-4KB" to ByteArray(4096).also(rng::nextBytes),
            "high-entropy-70KB" to ByteArray(70_000).also(rng::nextBytes),
        )

        for ((name, raw) in cases) {
            val compressed = ZlibWindow10Encoder.compress(raw)
            // 1. Standard JDK Inflater roundtrip
            val inflated = inflateWithJdk(compressed, raw.size)
            assertArrayEquals("JDK Inflater mismatch on case=$name", raw, inflated)

            // 2. Strict RFC 1951 bitstream parser asserting every distance <= MAX_DIST (762)
            val verified = verifyStrictDeflateWindow(compressed, maxAllowedDistance = ZlibWindow10Encoder.MAX_DIST)
            assertArrayEquals("Strict window verifier mismatch on case=$name", raw, verified.output)
            assertTrue(
                "Case $name emitted distance ${verified.maxDistanceObserved} > ${ZlibWindow10Encoder.MAX_DIST}",
                verified.maxDistanceObserved <= ZlibWindow10Encoder.MAX_DIST,
            )
        }
    }

    @Test
    fun highEntropyFallsBackToStoredBlockWithoutBloating() {
        val rng = Random(999L)
        val noise = ByteArray(8192).also(rng::nextBytes)
        val compressed = ZlibWindow10Encoder.compress(noise)
        // Stored block overhead: 2B zlib header + 5B stored header + 4B adler32 = 11 bytes
        assertTrue(
            "Expected stored block fallback <= ${noise.size + 11} B, got ${compressed.size} B",
            compressed.size <= noise.size + 11,
        )
        assertArrayEquals(noise, inflateWithJdk(compressed, noise.size))
    }

    @Test
    fun selfTestLabelPatternsCompressStronglyAndStayWithinWindow() {
        val specs = listOf(
            SupvanMediaCatalog.SPEC_30x20,
            SupvanMediaCatalog.SPEC_40x30,
            SupvanMediaCatalog.SPEC_40x60,
            SupvanMediaCatalog.SPEC_48x70,
            SupvanMediaCatalog.SPEC_50x30,
            SupvanMediaCatalog.SPEC_50x80,
        )
        for (spec in specs) {
            val bmp = MonoBitmap.createSelfTestPattern(spec)
            val raster = MarklifeP50Codec.packMsbRightAligned(bmp)
            val compressed = ZlibWindow10Encoder.compress(raster.data)
            val verified = verifyStrictDeflateWindow(compressed, ZlibWindow10Encoder.MAX_DIST)
            assertArrayEquals("Mismatch on ${spec.displaySize}", raster.data, verified.output)
            assertTrue(
                "Expected strong compression on ${spec.displaySize}: ${compressed.size} vs ${raster.data.size}",
                compressed.size < raster.data.size / 3,
            )
            assertTrue(
                "Back-reference distance exceeded 762 on ${spec.displaySize}: ${verified.maxDistanceObserved}",
                verified.maxDistanceObserved <= ZlibWindow10Encoder.MAX_DIST,
            )
        }
    }

    private fun inflateWithJdk(zlibStream: ByteArray, expectedLen: Int): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(zlibStream)
            val out = ByteArrayOutputStream(expectedLen.coerceAtLeast(16))
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                }
            }
            assertTrue("Inflater did not finish cleanly", inflater.finished())
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private data class StrictVerifyResult(
        val output: ByteArray,
        val maxDistanceObserved: Int,
        val backRefCount: Int,
    )

    /**
     * Independent minimal RFC 1950 + RFC 1951 (BTYPE=00 Stored / BTYPE=01 Fixed Huffman) decoder
     * that verifies every back-reference distance is strictly within [1..maxAllowedDistance].
     */
    private fun verifyStrictDeflateWindow(zlibStream: ByteArray, maxAllowedDistance: Int): StrictVerifyResult {
        assertTrue("Stream too short", zlibStream.size >= 6)
        val cmf = zlibStream[0].toInt() and 0xFF
        val flg = zlibStream[1].toInt() and 0xFF
        assertEquals(0x28, cmf)
        assertEquals(0, ((cmf shl 8) or flg) % 31)

        val reader = BitReader(zlibStream, offset = 2, endExclusive = zlibStream.size - 4)
        val out = ByteArrayOutputStream()
        var maxDist = 0
        var backRefs = 0

        val lenBase = intArrayOf(
            3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
            35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
        )
        val lenExtra = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
            3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
        )
        val distBase = intArrayOf(
            1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
            257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
        )
        val distExtra = intArrayOf(
            0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
            7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
        )

        val window = ByteArray(ZlibWindow10Encoder.WINDOW_SIZE)
        var outPos = 0

        var bfinal = 0
        while (bfinal == 0) {
            bfinal = reader.readBitsLsb(1)
            val btype = reader.readBitsLsb(2)
            when (btype) {
                0 -> {
                    reader.alignToByte()
                    val len = reader.readByte() or (reader.readByte() shl 8)
                    val nlen = reader.readByte() or (reader.readByte() shl 8)
                    assertEquals(len xor 0xFFFF, nlen)
                    repeat(len) {
                        val b = reader.readByte().toByte()
                        out.write(b.toInt() and 0xFF)
                        window[outPos and 1023] = b
                        outPos++
                    }
                }
                1 -> {
                    while (true) {
                        val sym = reader.readFixedLitLenSymbol()
                        when {
                            sym < 256 -> {
                                val b = sym.toByte()
                                out.write(sym)
                                window[outPos and 1023] = b
                                outPos++
                            }
                            sym == 256 -> break
                            sym in 257..285 -> {
                                val lIdx = sym - 257
                                val length = lenBase[lIdx] + reader.readBitsLsb(lenExtra[lIdx])
                                val dIdx = reader.readBitsMsb(5)
                                val dist = distBase[dIdx] + reader.readBitsLsb(distExtra[dIdx])
                                assertTrue("Distance $dist <= 0", dist > 0)
                                assertTrue("Distance $dist > outPos $outPos", dist <= outPos)
                                assertTrue(
                                    "Distance $dist exceeds strict window limit $maxAllowedDistance",
                                    dist <= maxAllowedDistance,
                                )
                                if (dist > maxDist) maxDist = dist
                                backRefs++
                                repeat(length) {
                                    val b = window[(outPos - dist) and 1023]
                                    out.write(b.toInt() and 0xFF)
                                    window[outPos and 1023] = b
                                    outPos++
                                }
                            }
                            else -> error("Unexpected DEFLATE symbol $sym")
                        }
                    }
                }
                else -> error("Unexpected BTYPE=$btype in encoder output")
            }
        }

        val bytes = out.toByteArray()
        val expectedAdler = Adler32().apply { update(bytes) }.value.toInt()
        val tail = zlibStream.size - 4
        val streamAdler = ((zlibStream[tail].toInt() and 0xFF) shl 24) or
            ((zlibStream[tail + 1].toInt() and 0xFF) shl 16) or
            ((zlibStream[tail + 2].toInt() and 0xFF) shl 8) or
            (zlibStream[tail + 3].toInt() and 0xFF)
        assertEquals("Adler-32 mismatch", expectedAdler, streamAdler)
        return StrictVerifyResult(bytes, maxDist, backRefs)
    }

    private class BitReader(
        private val data: ByteArray,
        private var offset: Int,
        private val endExclusive: Int,
    ) {
        private var bitBuf = 0
        private var bitCount = 0

        fun readBitsLsb(count: Int): Int {
            if (count == 0) return 0
            while (bitCount < count) {
                bitBuf = bitBuf or ((data[offset++].toInt() and 0xFF) shl bitCount)
                bitCount += 8
            }
            val value = bitBuf and ((1 shl count) - 1)
            bitBuf = bitBuf ushr count
            bitCount -= count
            return value
        }

        fun readBitsMsb(count: Int): Int {
            var code = 0
            repeat(count) {
                code = (code shl 1) or readBitsLsb(1)
            }
            return code
        }

        fun readFixedLitLenSymbol(): Int {
            var code = readBitsMsb(7)
            if (code in 0x00..0x17) return 256 + code
            code = (code shl 1) or readBitsLsb(1)
            if (code in 0x30..0xBF) return code - 0x30
            if (code in 0xC0..0xC7) return 280 + (code - 0xC0)
            code = (code shl 1) or readBitsLsb(1)
            if (code in 0x190..0x1FF) return 144 + (code - 0x190)
            error("Invalid Fixed Huffman code: 0x${code.toString(16)}")
        }

        fun alignToByte() {
            bitBuf = 0
            bitCount = 0
        }

        fun readByte(): Int {
            require(offset < endExclusive) { "Unexpected EOF" }
            return data[offset++].toInt() and 0xFF
        }
    }
}
