package io.openhoyi.printer

import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Pure-JVM LZMA1 ("alone") encoder tailored to the Supvan T50 Pro firmware decoder.
 *
 * Cross-verified firmware constraints (from `heeen/supvan-cups/crates/supvan-proto/src/compress.rs`,
 * `louisalexander/labelibre/supvan/protocol.py`, and vendor Android `LzmaUtils.java`):
 * 1. **13-byte `.lzma` ("alone") header**:
 *    - `[0]`: properties byte `0x5D` (`lc = 3, lp = 0, pb = 2`)
 *    - `[1..4]`: dictionary size `8192` (8 KiB) as little-endian u32 (`00 20 00 00`)
 *      (Hard MCU RAM limit on T50 Pro — larger dictionaries can fail decompression.)
 *    - `[5..12]`: exact uncompressed size as little-endian u64
 * 2. **NO end-of-payload marker (EOPM)**:
 *    - Passing the exact `data.size.toLong()` to `org.tukaani.xz.LZMAOutputStream` instructs
 *      Tukaani XZ to write the exact size in the header and omit the EOPM (`useEndMarker = false`).
 *    - As documented in `heeen/supvan-cups/docs/PROTOCOL.md`, emitting an EOPM causes T50 Pro
 *      firmware to drop the final buffer of a block or abort multi-block labels mid-page.
 * 3. **Zero native `.so` dependencies**: powered by pure-Java `org.tukaani:xz:1.10`.
 */
object LzmaEncoder {
    const val DICT_SIZE_BYTES = 8192
    const val LC = 3
    const val LP = 0
    const val PB = 2
    const val NICE_LEN = 128
    const val EXPECTED_PROPS_BYTE: Byte = 0x5D
    const val ALONE_HEADER_LEN = 13

    /**
     * Compresses [data] into a T50 Pro compatible LZMA1 "alone" stream with 8 KiB dictionary
     * and NO end-of-payload marker.
     */
    fun compress(data: ByteArray, dictSize: Int = DICT_SIZE_BYTES): ByteArray {
        val options = LZMA2Options().apply {
            setDictSize(dictSize)
            setLcLp(LC, LP)
            setPb(PB)
            setMode(LZMA2Options.MODE_NORMAL)
            setNiceLen(NICE_LEN)
            setMatchFinder(LZMA2Options.MF_BT4)
        }
        val out = ByteArrayOutputStream(ALONE_HEADER_LEN + data.size / 2)
        // Passing exact inputSize >= 0 writes the 13-byte header with exact u64 LE length
        // and disables the end-of-payload marker (`useEndMarker = false`).
        LZMAOutputStream(out, options, data.size.toLong()).use { lzma ->
            lzma.write(data)
        }
        return out.toByteArray()
    }

    /**
     * Decompresses an LZMA1 "alone" stream back to raw bytes.
     * Used for lossless roundtrip verification and mock printer decoding.
     */
    fun decompress(compressed: ByteArray): ByteArray {
        require(compressed.size >= ALONE_HEADER_LEN) {
            "LZMA stream shorter than $ALONE_HEADER_LEN-byte header: ${compressed.size}"
        }
        val bais = ByteArrayInputStream(compressed)
        LZMAInputStream(bais).use { input ->
            val result = input.readBytes()
            return result
        }
    }

    /**
     * Parses the uncompressed size field `[5..12]` (u64 LE) from a 13-byte LZMA alone header.
     */
    fun readHeaderUncompressedSize(compressed: ByteArray): Long {
        require(compressed.size >= ALONE_HEADER_LEN) { "LZMA stream too short" }
        var size = 0L
        for (i in 0 until 8) {
            size = size or ((compressed[5 + i].toLong() and 0xFFL) shl (8 * i))
        }
        return size
    }

    /**
     * Parses the dictionary size field `[1..4]` (u32 LE) from a 13-byte LZMA alone header.
     */
    fun readHeaderDictSize(compressed: ByteArray): Int {
        require(compressed.size >= ALONE_HEADER_LEN) { "LZMA stream too short" }
        return (compressed[1].toInt() and 0xFF) or
            ((compressed[2].toInt() and 0xFF) shl 8) or
            ((compressed[3].toInt() and 0xFF) shl 16) or
            ((compressed[4].toInt() and 0xFF) shl 24)
    }
}
