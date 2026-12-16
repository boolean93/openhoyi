package io.openhoyi.printer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMAInputStream
import java.io.ByteArrayInputStream

class LzmaEncoderTest {
    @Test
    fun headerHasExactProps8KiBDictAndLittleEndianUncompressedSize() {
        val payload = ByteArray(4096) { (it % 17).toByte() }
        val compressed = LzmaEncoder.compress(payload)

        assertTrue(compressed.size > LzmaEncoder.ALONE_HEADER_LEN)
        // Props byte 0x5D (lc=3, lp=0, pb=2)
        assertEquals(0x5D.toByte(), compressed[0])
        // Dict size = 8192 = 0x00002000 LE
        assertArrayEquals(byteArrayOf(0x00, 0x20, 0x00, 0x00), compressed.copyOfRange(1, 5))
        assertEquals(8192, LzmaEncoder.readHeaderDictSize(compressed))
        // Uncompressed size = 4096 = 0x0000000000001000 LE
        assertArrayEquals(
            byteArrayOf(0x00, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            compressed.copyOfRange(5, 13),
        )
        assertEquals(4096L, LzmaEncoder.readHeaderUncompressedSize(compressed))
    }

    @Test
    fun roundtripIsLosslessForSingleAndMultiBufferPayloads() {
        val sizes = listOf(1, 512, 4096, 8192, 16384)
        for (size in sizes) {
            val raw = ByteArray(size) { i -> ((i * 31 + (i ushr 4)) and 0xFF).toByte() }
            val compressed = LzmaEncoder.compress(raw)
            val restored = LzmaEncoder.decompress(compressed)
            assertArrayEquals("Roundtrip mismatch for size=$size", raw, restored)
        }
    }

    @Test
    fun strictNoEndOfPayloadMarkerConsumesExactRawStream() {
        // Verify the stream has no trailing EOPM bytes when decoded with explicit uncompressed size
        // via raw LZMAInputStream(in, uncompSize, propsByte, dictSize).
        val raw = ByteArray(3 * 4096) { (it % 7).toByte() }
        val compressed = LzmaEncoder.compress(raw)
        val rawStream = ByteArrayInputStream(compressed, LzmaEncoder.ALONE_HEADER_LEN, compressed.size - LzmaEncoder.ALONE_HEADER_LEN)
        val decoded = LZMAInputStream(
            rawStream,
            raw.size.toLong(),
            compressed[0],
            LzmaEncoder.DICT_SIZE_BYTES,
        ).use { it.readBytes() }
        assertArrayEquals(raw, decoded)
        assertEquals("No trailing EOPM bytes should remain", 0, rawStream.available())
    }
}
