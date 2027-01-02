package io.openhoyi.printer.marklife

import java.io.ByteArrayOutputStream

/**
 * Clean-room pure-Kotlin RFC 1950 (zlib) + RFC 1951 (DEFLATE) compressor with a strict
 * `windowBits = 10` (1 KiB) sliding window for Marklife / Ningyou P50S printer firmware.
 *
 * Design notes:
 * - JDK / Android `java.util.zip.Deflater` hardcodes `windowBits = 15` (32 KiB, `CMF = 0x78`),
 *   which exceeds the P50S MCU's decompression window.
 * - Emits a standard RFC 1950 2-byte header (`CMF = 0x28` -> `CM=8, CINFO=2`, `FLG = 0x91` ->
 *   `FLEVEL=2, FDICT=0, FCHECK=0x11`, `(0x2891 % 31) == 0`) and 4-byte big-endian Adler-32 trailer.
 * - Compresses with LZ77 + Fixed Huffman (`BTYPE = 01`) with a hard maximum match distance of
 *   `MAX_DIST = 762` bytes (`1024 - 262`, matching standard `zlib.compressobj(..., wbits=10)`
 *   `MAX_DIST = w_size - MIN_LOOKAHEAD`), automatically falling back to Stored Blocks (`BTYPE = 00`)
 *   when high-entropy input would expand under Fixed Huffman.
 */
object ZlibWindow10Encoder {
    const val WINDOW_BITS = 10
    const val WINDOW_SIZE = 1 shl WINDOW_BITS // 1024 bytes
    private const val WINDOW_MASK = WINDOW_SIZE - 1

    /** Matches zlib `MAX_DIST = w_size - MIN_LOOKAHEAD = 1024 - 262 = 762`. */
    const val MAX_DIST = 762
    const val MIN_MATCH = 3
    const val MAX_MATCH = 258

    /** RFC 1950 CMF byte: CM = 8 (DEFLATE), CINFO = 2 (windowBits = 10 -> 1 KiB). */
    const val ZLIB_CMF: Byte = 0x28

    /** RFC 1950 FLG byte: FLEVEL = 2, FDICT = 0, FCHECK = 0x11 -> (0x2891 % 31 == 0). */
    const val ZLIB_FLG: Byte = 0x91.toByte()

    private const val HASH_BITS = 12
    private const val HASH_SIZE = 1 shl HASH_BITS
    private const val HASH_MASK = HASH_SIZE - 1
    private const val MAX_CHAIN_STEPS = 48
    private const val MAX_STORED_BLOCK = 65_535

    // RFC 1951 §3.2.5 length codes 257..285
    private val LENGTH_BASE = intArrayOf(
        3, 4, 5, 6, 7, 8, 9, 10,
        11, 13, 15, 17,
        19, 23, 27, 31,
        35, 43, 51, 59,
        67, 83, 99, 115,
        131, 163, 195, 227,
        258,
    )
    private val LENGTH_EXTRA_BITS = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 1, 1,
        2, 2, 2, 2,
        3, 3, 3, 3,
        4, 4, 4, 4,
        5, 5, 5, 5,
        0,
    )

    // RFC 1951 §3.2.5 distance codes 0..19 (covers 1..1024)
    private val DIST_BASE = intArrayOf(
        1, 2, 3, 4,
        5, 7, 9, 13,
        17, 25, 33, 49,
        65, 97, 129, 193,
        257, 385, 513, 769,
    )
    private val DIST_EXTRA_BITS = intArrayOf(
        0, 0, 0, 0,
        1, 1, 2, 2,
        3, 3, 4, 4,
        5, 5, 6, 6,
        7, 7, 8, 8,
    )

    /**
     * Compresses [input] into an RFC 1950 zlib stream with `windowBits = 10` (`CMF = 0x28`).
     */
    fun compress(input: ByteArray, maxDistance: Int = MAX_DIST): ByteArray {
        require(maxDistance in 1..WINDOW_SIZE) { "maxDistance=$maxDistance outside 1..$WINDOW_SIZE" }
        val fixedDeflate = compressFixedHuffmanDeflate(input, maxDistance)
        val storedSize = computeStoredBlocksSize(input.size)
        val deflateBody = if (fixedDeflate.size <= storedSize) {
            fixedDeflate
        } else {
            encodeStoredBlocks(input)
        }

        val out = ByteArray(2 + deflateBody.size + 4)
        out[0] = ZLIB_CMF
        out[1] = ZLIB_FLG
        System.arraycopy(deflateBody, 0, out, 2, deflateBody.size)
        val adler = computeAdler32(input)
        val trailerOffset = 2 + deflateBody.size
        out[trailerOffset] = ((adler ushr 24) and 0xFF).toByte()
        out[trailerOffset + 1] = ((adler ushr 16) and 0xFF).toByte()
        out[trailerOffset + 2] = ((adler ushr 8) and 0xFF).toByte()
        out[trailerOffset + 3] = (adler and 0xFF).toByte()
        return out
    }

    /** Computes standard RFC 1950 Adler-32 checksum (64-bit accumulators prevent signed overflow). */
    fun computeAdler32(data: ByteArray): Int {
        var s1 = 1L
        var s2 = 0L
        var i = 0
        val n = data.size
        while (i < n) {
            val end = minOf(i + 5552, n)
            while (i < end) {
                s1 += (data[i].toInt() and 0xFF).toLong()
                s2 += s1
                i++
            }
            s1 %= 65521L
            s2 %= 65521L
        }
        return ((s2 shl 16) or s1).toInt()
    }

    private fun compressFixedHuffmanDeflate(input: ByteArray, maxDistance: Int): ByteArray {
        val bits = BitWriter(initialCapacity = (input.size / 3).coerceAtLeast(32))
        // BFINAL = 1 (1 bit), BTYPE = 01 (2 bits, Fixed Huffman)
        bits.writeBitsLsb(1, 1)
        bits.writeBitsLsb(1, 2)

        val n = input.size
        if (n > 0) {
            val head = IntArray(HASH_SIZE) { -1 }
            val prev = IntArray(WINDOW_SIZE) { -1 }

            var pos = 0
            while (pos < n) {
                val match = findBestMatch(input, pos, head, prev, maxDistance)
                insertHash(input, pos, head, prev)

                if (match != null) {
                    var bestLen = match.length
                    var bestDist = match.distance

                    // Simple 1-step lazy match evaluation when the current match is modest
                    if (bestLen < 32 && pos + 1 + MIN_MATCH <= n) {
                        val nextMatch = findBestMatch(input, pos + 1, head, prev, maxDistance)
                        if (nextMatch != null && nextMatch.length >= bestLen + 2) {
                            writeLiteralOrLength(bits, input[pos].toInt() and 0xFF)
                            pos++
                            insertHash(input, pos, head, prev)
                            bestLen = nextMatch.length
                            bestDist = nextMatch.distance
                        }
                    }

                    writeLengthDistance(bits, bestLen, bestDist)
                    // Index all interior positions of the matched run so subsequent lookups see them
                    val limit = minOf(pos + bestLen, n)
                    var k = pos + 1
                    while (k < limit) {
                        insertHash(input, k, head, prev)
                        k++
                    }
                    pos += bestLen
                } else {
                    writeLiteralOrLength(bits, input[pos].toInt() and 0xFF)
                    pos++
                }
            }
        }

        // End-of-block symbol (256)
        writeLiteralOrLength(bits, 256)
        bits.flush()
        return bits.toByteArray()
    }

    private data class Match(val length: Int, val distance: Int)

    private fun hash3(data: ByteArray, pos: Int): Int {
        val b0 = data[pos].toInt() and 0xFF
        val b1 = data[pos + 1].toInt() and 0xFF
        val b2 = data[pos + 2].toInt() and 0xFF
        return ((b0 shl 10) xor (b1 shl 5) xor b2) and HASH_MASK
    }

    private fun insertHash(data: ByteArray, pos: Int, head: IntArray, prev: IntArray) {
        if (pos + MIN_MATCH > data.size) return
        val h = hash3(data, pos)
        prev[pos and WINDOW_MASK] = head[h]
        head[h] = pos
    }

    private fun findBestMatch(
        data: ByteArray,
        pos: Int,
        head: IntArray,
        prev: IntArray,
        maxDistance: Int,
    ): Match? {
        val remaining = data.size - pos
        if (remaining < MIN_MATCH) return null
        val maxLen = minOf(MAX_MATCH, remaining)

        var cand = head[hash3(data, pos)]
        var bestLen = MIN_MATCH - 1
        var bestDist = 0
        var steps = 0

        while (cand >= 0 && steps < MAX_CHAIN_STEPS) {
            val dist = pos - cand
            if (dist <= 0 || dist > maxDistance) break

            // Quick reject using the current best end byte + first byte
            if (data[cand + bestLen] == data[pos + bestLen] && data[cand] == data[pos]) {
                var len = 0
                while (len < maxLen && data[cand + len] == data[pos + len]) {
                    len++
                }
                if (len > bestLen) {
                    bestLen = len
                    bestDist = dist
                    if (bestLen == maxLen) break
                }
            }

            val nextCand = prev[cand and WINDOW_MASK]
            if (nextCand >= cand) break
            cand = nextCand
            steps++
        }

        return if (bestLen >= MIN_MATCH) Match(bestLen, bestDist) else null
    }

    private fun writeLiteralOrLength(bits: BitWriter, symbol: Int) {
        when (symbol) {
            in 0..143 -> bits.writeBitsMsb(0x30 + symbol, 8)
            in 144..255 -> bits.writeBitsMsb(0x190 + (symbol - 144), 9)
            in 256..279 -> bits.writeBitsMsb(symbol - 256, 7)
            in 280..287 -> bits.writeBitsMsb(0xC0 + (symbol - 280), 8)
            else -> error("Invalid fixed Huffman symbol: $symbol")
        }
    }

    private fun writeLengthDistance(bits: BitWriter, length: Int, distance: Int) {
        // Length code (257..285)
        var lenIdx = LENGTH_BASE.lastIndex
        while (lenIdx > 0 && length < LENGTH_BASE[lenIdx]) {
            lenIdx--
        }
        writeLiteralOrLength(bits, 257 + lenIdx)
        val lenExtra = LENGTH_EXTRA_BITS[lenIdx]
        if (lenExtra > 0) {
            bits.writeBitsLsb(length - LENGTH_BASE[lenIdx], lenExtra)
        }

        // Distance code (0..19) — 5 bits MSB-first per RFC 1951 §3.2.6
        var distIdx = DIST_BASE.lastIndex
        while (distIdx > 0 && distance < DIST_BASE[distIdx]) {
            distIdx--
        }
        bits.writeBitsMsb(distIdx, 5)
        val distExtra = DIST_EXTRA_BITS[distIdx]
        if (distExtra > 0) {
            bits.writeBitsLsb(distance - DIST_BASE[distIdx], distExtra)
        }
    }

    private fun computeStoredBlocksSize(inputSize: Int): Int {
        if (inputSize == 0) return 5
        val blockCount = (inputSize + MAX_STORED_BLOCK - 1) / MAX_STORED_BLOCK
        return inputSize + blockCount * 5
    }

    private fun encodeStoredBlocks(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(computeStoredBlocksSize(input.size))
        if (input.isEmpty()) {
            out.write(0x01) // BFINAL=1, BTYPE=00
            out.write(0x00); out.write(0x00)
            out.write(0xFF); out.write(0xFF)
            return out.toByteArray()
        }
        var offset = 0
        while (offset < input.size) {
            val len = minOf(MAX_STORED_BLOCK, input.size - offset)
            val isFinal = (offset + len) >= input.size
            out.write(if (isFinal) 0x01 else 0x00) // BFINAL | BTYPE=00
            out.write(len and 0xFF)
            out.write((len ushr 8) and 0xFF)
            val nlen = len xor 0xFFFF
            out.write(nlen and 0xFF)
            out.write((nlen ushr 8) and 0xFF)
            out.write(input, offset, len)
            offset += len
        }
        return out.toByteArray()
    }

    private class BitWriter(initialCapacity: Int) {
        private val out = ByteArrayOutputStream(initialCapacity)
        private var currentByte = 0
        private var bitCount = 0

        fun writeBitsLsb(value: Int, count: Int) {
            var v = value
            for (i in 0 until count) {
                currentByte = currentByte or ((v and 1) shl bitCount)
                v = v ushr 1
                bitCount++
                if (bitCount == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitCount = 0
                }
            }
        }

        fun writeBitsMsb(code: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                val bit = (code ushr i) and 1
                currentByte = currentByte or (bit shl bitCount)
                bitCount++
                if (bitCount == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitCount = 0
                }
            }
        }

        fun flush() {
            if (bitCount > 0) {
                out.write(currentByte)
                currentByte = 0
                bitCount = 0
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
