package io.openhoyi.printer

/**
 * Dual-layer hybrid binarization engine for 203 DPI monochrome thermal labels.
 *
 * Why hybrid instead of whole-image error diffusion:
 * - Text, borders, extraction curves, and QR codes MUST be hard-thresholded so pixels stay
 *   razor-sharp and QR scanners decode reliably at small module sizes.
 * - Grayscale illustrations, badges, and shading use serpentine Floyd-Steinberg dithering
 *   (even rows L->R, odd rows R->L, weights 7/16, 3/16, 5/16, 1/16) to eliminate diagonal
 *   worm artifacts without smudging vector text.
 */
object DitherEngine {
    const val DEFAULT_HARD_THRESHOLD = 180
    const val DEFAULT_DITHER_THRESHOLD = 128

    /**
     * Converts packed ARGB_8888 pixels to 8-bit grayscale luminance (`0` = black, `255` = white).
     * Transparent/semi-transparent pixels are composited over white thermal paper.
     */
    fun argbToLuma(argb: IntArray): IntArray {
        val out = IntArray(argb.size)
        for (i in argb.indices) {
            val px = argb[i]
            val a = (px ushr 24) and 0xFF
            if (a == 0) {
                out[i] = 255
                continue
            }
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val gray = (r * 299 + g * 587 + b * 114 + 500) / 1000
            out[i] = if (a == 255) gray else ((gray * a + 255 * (255 - a) + 127) / 255)
        }
        return out
    }

    /**
     * Crisp hard-threshold binarization for text, QR codes, borders, and monochrome shot curves.
     * Pixels with luminance strictly below [threshold] become black (`true`).
     */
    fun binarizeHardThreshold(
        luma: IntArray,
        width: Int,
        height: Int,
        threshold: Int = DEFAULT_HARD_THRESHOLD,
    ): MonoBitmap {
        require(luma.size == width * height) { "luma.size=${luma.size} != ${width}x${height}" }
        val bits = BooleanArray(luma.size)
        for (i in luma.indices) {
            bits[i] = luma[i] < threshold
        }
        return MonoBitmap(width, height, bits)
    }

    /**
     * Serpentine Floyd-Steinberg error diffusion (`7/16, 3/16, 5/16, 1/16`).
     * Scans even rows left-to-right and odd rows right-to-left to suppress directional banding.
     */
    fun ditherSerpentineFloydSteinberg(
        luma: IntArray,
        width: Int,
        height: Int,
        threshold: Int = DEFAULT_DITHER_THRESHOLD,
    ): MonoBitmap {
        require(luma.size == width * height) { "luma.size=${luma.size} != ${width}x${height}" }
        val work = FloatArray(luma.size) { luma[it].coerceIn(0, 255).toFloat() }
        val bits = BooleanArray(luma.size)

        for (y in 0 until height) {
            val leftToRight = (y and 1) == 0
            val rowOffset = y * width
            val nextRowOffset = (y + 1) * width
            val xStart = if (leftToRight) 0 else width - 1
            val xEnd = if (leftToRight) width else -1
            val step = if (leftToRight) 1 else -1

            var x = xStart
            while (x != xEnd) {
                val idx = rowOffset + x
                val oldVal = work[idx].coerceIn(0f, 255f)
                val black = oldVal < threshold
                bits[idx] = black
                val newVal = if (black) 0f else 255f
                val err = oldVal - newVal

                val xNext = x + step
                val xPrev = x - step

                if (xNext in 0 until width) {
                    work[rowOffset + xNext] += err * (7f / 16f)
                }
                if (y + 1 < height) {
                    if (xPrev in 0 until width) {
                        work[nextRowOffset + xPrev] += err * (3f / 16f)
                    }
                    work[nextRowOffset + x] += err * (5f / 16f)
                    if (xNext in 0 until width) {
                        work[nextRowOffset + xNext] += err * (1f / 16f)
                    }
                }
                x += step
            }
        }
        return MonoBitmap(width, height, bits)
    }

    /**
     * Combines a crisp hard-threshold layer (text, QR, borders, curves) with an optional
     * serpentine Floyd-Steinberg halftone layer (shading, icons, badges) via bitwise OR.
     *
     * If [ditherLayerLuma] is `null`, only the hard-threshold layer is binarized.
     * If [ditherMask] is provided, only pixels where `ditherMask[i] == true` receive halftone dots
     * (guaranteeing zero stray dither dots inside protected QR or text zones).
     */
    fun composeHybrid(
        hardLayerLuma: IntArray,
        ditherLayerLuma: IntArray?,
        width: Int,
        height: Int,
        hardThreshold: Int = DEFAULT_HARD_THRESHOLD,
        ditherThreshold: Int = DEFAULT_DITHER_THRESHOLD,
        ditherMask: BooleanArray? = null,
    ): MonoBitmap {
        val hard = binarizeHardThreshold(hardLayerLuma, width, height, hardThreshold)
        if (ditherLayerLuma == null) return hard
        require(ditherLayerLuma.size == width * height) {
            "ditherLayerLuma.size=${ditherLayerLuma.size} != ${width}x${height}"
        }
        if (ditherMask != null) {
            require(ditherMask.size == width * height) {
                "ditherMask.size=${ditherMask.size} != ${width}x${height}"
            }
        }
        val halftone = ditherSerpentineFloydSteinberg(ditherLayerLuma, width, height, ditherThreshold)
        val merged = BooleanArray(width * height)
        for (i in merged.indices) {
            val ditherDot = halftone.pixels[i] && (ditherMask == null || ditherMask[i])
            merged[i] = hard.pixels[i] || ditherDot
        }
        return MonoBitmap(width, height, merged)
    }
}
