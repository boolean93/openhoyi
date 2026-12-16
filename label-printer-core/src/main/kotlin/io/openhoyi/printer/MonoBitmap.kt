package io.openhoyi.printer

/**
 * Column-major, LSB-first 1-bit raster packed for the Supvan T50 Pro thermal printhead.
 *
 * Each feed column ([feedColumns] total, matching image height along the feed axis) occupies
 * [bytesPerLine] bytes (`headWidthDots / 8`, i.e. 48 bytes for the 384-dot T50 Pro head).
 * Bit `d and 7` of byte `col * bytesPerLine + (d shr 3)` drives physical printhead dot `d`.
 */
data class PackedPrintheadRaster(
    val data: ByteArray,
    val feedColumns: Int,
    val bytesPerLine: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PackedPrintheadRaster) return false
        return feedColumns == other.feedColumns &&
            bytesPerLine == other.bytesPerLine &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + feedColumns
        result = 31 * result + bytesPerLine
        return result
    }
}

/**
 * Platform-independent 1-bit monochrome bitmap (`true` = black dot / burned pixel, `false` = white).
 *
 * Coordinate convention:
 * - [width]: dots across the printhead (X axis, left to right as viewed upright on the label)
 * - [height]: dots along the paper feed direction (Y axis, top to bottom)
 */
class MonoBitmap(
    val width: Int,
    val height: Int,
    val pixels: BooleanArray = BooleanArray(width * height),
) {
    init {
        require(width > 0) { "width must be > 0, got $width" }
        require(height > 0) { "height must be > 0, got $height" }
        require(pixels.size == width * height) {
            "pixels.size=${pixels.size} does not match ${width}x${height}"
        }
    }

    fun get(x: Int, y: Int): Boolean {
        if (x !in 0 until width || y !in 0 until height) return false
        return pixels[y * width + x]
    }

    fun set(x: Int, y: Int, black: Boolean) {
        if (x in 0 until width && y in 0 until height) {
            pixels[y * width + x] = black
        }
    }

    fun blackPixelCount(): Int {
        var count = 0
        for (p in pixels) if (p) count++
        return count
    }

    /** Returns a copy rotated 90 degrees clockwise (useful for landscape-designed labels on portrait rolls). */
    fun rotate90Clockwise(): MonoBitmap {
        val out = MonoBitmap(width = height, height = width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (get(x, y)) {
                    out.set(height - 1 - y, x, true)
                }
            }
        }
        return out
    }

    /** Returns a copy rotated 180 degrees. */
    fun rotate180(): MonoBitmap {
        val out = MonoBitmap(width = width, height = height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (get(x, y)) {
                    out.set(width - 1 - x, height - 1 - y, true)
                }
            }
        }
        return out
    }

    /**
     * Packs this 1-bit image into Supvan T50 Pro column-major, LSB-first printhead lines,
     * centered on the physical printhead ([headWidthDots], default 384 dots = 48 mm).
     *
     * Verified against:
     * - `louisalexander/labelibre/supvan/protocol.py` (`to_head_lines`)
     * - `heeen/supvan-cups/crates/supvan-proto/src/bitmap.rs` (`center_in_printhead`, `raster_to_column_major`)
     * - `khromov/supvan-katasymbol-printer-web-ui/src/lib/printer/bitmap.ts` (`packColumns`, `cropRowsCentered`)
     *
     * Rules:
     * - `bytesPerLine = headWidthDots / 8` (48 bytes for 384 dots; usable dots = `bytesPerLine * 8`).
     * - Narrow labels (`width < usable`, e.g. 20/30/40 mm) are centered symmetrically (`offset = (usable - width) / 2`).
     * - Oversized labels (`width > usable`, e.g. 50 mm = 400 dots on 48 mm = 384-dot head) are cropped
     *   symmetrically (`offset = (usable - width) / 2` is negative, losing equal dots left & right).
     * - When [mirrorAcrossHead] is `true` (default per `labelibre` and `web-ui`), dot 0 sits at the
     *   image's right edge (`srcX = width - 1 - x`).
     */
    fun packColumnMajorForPrinthead(
        headWidthDots: Int = LabelPaperSpec.T50_HEAD_WIDTH_DOTS,
        mirrorAcrossHead: Boolean = true,
    ): PackedPrintheadRaster {
        require(headWidthDots >= 8) { "headWidthDots must be >= 8, got $headWidthDots" }
        val bpl = headWidthDots / 8
        val usableDots = bpl * 8
        // Positive offset pads narrower media symmetrically; negative offset crops oversized media symmetrically.
        val offset = Math.floorDiv(usableDots - width, 2)
        val out = ByteArray(height * bpl)
        for (y in 0 until height) {
            val rowBase = y * width
            val colBase = y * bpl
            for (x in 0 until width) {
                if (!pixels[rowBase + x]) continue
                val orientedX = if (mirrorAcrossHead) (width - 1 - x) else x
                val headDot = orientedX + offset
                if (headDot in 0 until usableDots) {
                    val byteIndex = colBase + (headDot ushr 3)
                    out[byteIndex] = (out[byteIndex].toInt() or (1 shl (headDot and 7))).toByte()
                }
            }
        }
        return PackedPrintheadRaster(
            data = out,
            feedColumns = height,
            bytesPerLine = bpl,
        )
    }

    /**
     * Converts this 1-bit bitmap to ARGB_8888 pixels for WYSIWYG thermal paper preview.
     */
    fun toArgbPixels(
        inkArgb: Int = 0xFF141414.toInt(),
        paperArgb: Int = 0xFFFFFFFF.toInt(),
    ): IntArray {
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            out[i] = if (pixels[i]) inkArgb else paperArgb
        }
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MonoBitmap) return false
        return width == other.width && height == other.height && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + pixels.contentHashCode()
        return result
    }

    companion object {
        /**
         * Generates a 203 DPI alignment & orientation self-test label matching physical dimensions.
         * Contains an outer border, asymmetric top-left orientation arrow/marker (so mirror/feed
         * direction is unmistakable on first hardware print), 10 mm scale ticks, and 1 px / 2 px
         * resolution bars.
         */
        fun createSelfTestPattern(spec: LabelPaperSpec): MonoBitmap {
            val w = spec.widthDots
            val h = spec.heightDots
            val bmp = MonoBitmap(w, h)

            // 1. Outer 2-dot border (inset by 1 mm = 8 dots if oversized for 48 mm head)
            val insetX = if (spec.exceedsPrintheadWidth) (w - LabelPaperSpec.T50_HEAD_WIDTH_DOTS) / 2 + 2 else 2
            val insetY = 10
            val left = insetX.coerceIn(0, w - 1)
            val right = (w - 1 - insetX).coerceIn(left, w - 1)
            val top = insetY.coerceIn(0, h - 1)
            val bottom = (h - 1 - insetY).coerceIn(top, h - 1)

            for (x in left..right) {
                for (t in 0 until 2) {
                    bmp.set(x, (top + t).coerceAtMost(bottom), true)
                    bmp.set(x, (bottom - t).coerceAtLeast(top), true)
                }
            }
            for (y in top..bottom) {
                for (t in 0 until 2) {
                    bmp.set((left + t).coerceAtMost(right), y, true)
                    bmp.set((right - t).coerceAtLeast(left), y, true)
                }
            }

            // 2. Asymmetric top-left "L" orientation bracket + upward arrow so mirror/inversion is obvious
            val ox = left + 12
            val oy = top + 12
            for (i in 0 until 28) {
                for (t in 0 until 4) {
                    bmp.set(ox + t, oy + i, true)
                    bmp.set(ox + i, oy + t, true)
                }
            }
            // Diagonal crosshair inside top-left marker
            for (i in 0 until 20) {
                bmp.set(ox + 6 + i, oy + 6 + i, true)
                bmp.set(ox + 7 + i, oy + 6 + i, true)
            }

            // 3. 10 mm (80-dot) ruler ticks along top and left edges
            var tx = left + 80
            while (tx < right - 8) {
                for (dy in 0 until 12) bmp.set(tx, top + 2 + dy, true)
                tx += 80
            }
            var ty = top + 80
            while (ty < bottom - 8) {
                for (dx in 0 until 12) bmp.set(left + 2 + dx, ty, true)
                ty += 80
            }

            // 4. Center alignment crosshair
            val cx = (left + right) / 2
            val cy = (top + bottom) / 2
            for (d in -16..16) {
                bmp.set(cx + d, cy, true)
                bmp.set(cx, cy + d, true)
            }

            // 5. Fine-line resolution bars in lower half (1-dot, 2-dot, checkerboard)
            val barTop = (cy + 24).coerceAtMost(bottom - 24)
            val barBottom = (barTop + 18).coerceAtMost(bottom - 6)
            if (barBottom > barTop + 4) {
                val span = (right - left - 24).coerceAtLeast(24)
                val seg = span / 3
                val x0 = left + 12
                for (y in barTop until barBottom) {
                    for (x in x0 until x0 + seg) {
                        if ((x - x0) % 2 == 0) bmp.set(x, y, true)
                    }
                    for (x in x0 + seg until x0 + seg * 2) {
                        if (((x - x0) / 2) % 2 == 0) bmp.set(x, y, true)
                    }
                    for (x in x0 + seg * 2 until (x0 + span).coerceAtMost(right - 4)) {
                        if (((x + y) and 1) == 0) bmp.set(x, y, true)
                    }
                }
            }

            return bmp
        }
    }
}
