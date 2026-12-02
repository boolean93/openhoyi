package io.openhoyi.mobile

/**
 * Pure ESC/POS 1-bit raster encoder for 203dpi thermal receipt printers (80mm = 576 dots, 58mm = 384 dots).
 *
 * Landscape cards (e.g. 1248x576) are rotated 90 degrees clockwise so the landscape height maps 1:1
 * onto the physical thermal printhead width without scaling blur.
 */
internal object EscPosThermalEncoder {
    private const val DEFAULT_THRESHOLD = 196
    private const val DEFAULT_BAND_ROWS = 192

    data class RotatedBitmap(val argbPixels: IntArray, val widthDots: Int, val heightDots: Int)

    /** Rotates a landscape [width]x[height] ARGB buffer 90° clockwise into [height]x[width] for roll feed. */
    fun rotate90ClockwiseForRoll(argbPixels: IntArray, width: Int, height: Int): RotatedBitmap {
        require(width > 0 && height > 0) { "Dimensions must be positive" }
        require(argbPixels.size == width * height) { "Pixel buffer length does not match width * height" }
        val rotatedWidth = height
        val rotatedHeight = width
        val out = IntArray(argbPixels.size)
        for (y in 0 until height) {
            val srcRow = y * width
            val dstX = height - 1 - y
            for (x in 0 until width) {
                out[x * rotatedWidth + dstX] = argbPixels[srcRow + x]
            }
        }
        return RotatedBitmap(out, rotatedWidth, rotatedHeight)
    }

    /**
     * Packs ARGB pixels into 1-bit MSB-first monochrome rows (`1` = black dot, `0` = paper).
     * Output byte length is strictly `ceil(width / 8) * height`.
     */
    fun packMonochromeRaster(
        argbPixels: IntArray,
        width: Int,
        height: Int,
        threshold: Int = DEFAULT_THRESHOLD,
    ): ByteArray {
        require(width > 0 && height > 0) { "Dimensions must be positive" }
        require(argbPixels.size == width * height) { "Pixel buffer length does not match width * height" }
        require(threshold in 1..254) { "Threshold must be between 1 and 254" }
        val rowBytes = (width + 7) / 8
        val raster = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            val srcOffset = y * width
            val dstOffset = y * rowBytes
            for (x in 0 until width) {
                val pixel = argbPixels[srcOffset + x]
                val alpha = (pixel ushr 24) and 0xFF
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                // Composite translucent strokes onto white paper before luminance thresholding.
                val wr = if (alpha == 255) r else (r * alpha + 255 * (255 - alpha)) / 255
                val wg = if (alpha == 255) g else (g * alpha + 255 * (255 - alpha)) / 255
                val wb = if (alpha == 255) b else (b * alpha + 255 * (255 - alpha)) / 255
                val luma = (wr * 299 + wg * 587 + wb * 114) / 1000
                if (luma < threshold) {
                    val byteIndex = dstOffset + (x ushr 3)
                    val bitMask = 0x80 ushr (x and 7)
                    raster[byteIndex] = (raster[byteIndex].toInt() or bitMask).toByte()
                }
            }
        }
        return raster
    }

    /**
     * Assembles a complete ESC/POS job using banded `GS v 0` (`1D 76 30 00`) commands so printers
     * with small receive buffers never overflow mid-ticket.
     */
    fun encodeEscPosJob(
        rasterBytes: ByteArray,
        widthDots: Int,
        heightDots: Int,
        feedLines: Int = 4,
        autoCut: Boolean = true,
        maxBandRows: Int = DEFAULT_BAND_ROWS,
    ): List<ByteArray> {
        require(widthDots in 64..2048) { "Unsupported thermal widthDots: $widthDots" }
        require(heightDots in 1..16384) { "Unsupported thermal heightDots: $heightDots" }
        require(feedLines in 0..16) { "feedLines out of range" }
        require(maxBandRows in 16..1024) { "maxBandRows out of range" }
        val rowBytes = (widthDots + 7) / 8
        require(rasterBytes.size == rowBytes * heightDots) {
            "Expected ${rowBytes * heightDots} raster bytes for ${widthDots}x$heightDots, got ${rasterBytes.size}"
        }

        val chunks = mutableListOf<ByteArray>()
        // ESC @ (Initialize) + ESC a 1 (Center alignment)
        chunks += byteArrayOf(0x1B, 0x40, 0x1B, 0x61, 0x01)

        var y = 0
        while (y < heightDots) {
            val rows = minOf(maxBandRows, heightDots - y)
            val bandLength = rows * rowBytes
            val header = byteArrayOf(
                0x1D, 0x76, 0x30, 0x00,
                (rowBytes and 0xFF).toByte(),
                ((rowBytes ushr 8) and 0xFF).toByte(),
                (rows and 0xFF).toByte(),
                ((rows ushr 8) and 0xFF).toByte(),
            )
            val packet = ByteArray(header.size + bandLength)
            System.arraycopy(header, 0, packet, 0, header.size)
            System.arraycopy(rasterBytes, y * rowBytes, packet, header.size, bandLength)
            chunks += packet
            y += rows
        }

        val trailer = java.io.ByteArrayOutputStream()
        if (feedLines > 0) {
            trailer.write(byteArrayOf(0x1B, 0x64, feedLines.toByte()))
        }
        if (autoCut) {
            // GS V B 0: standard partial cut after feed; ignored gracefully on tear-bar models.
            trailer.write(byteArrayOf(0x1D, 0x56, 0x42, 0x00))
        }
        trailer.write(byteArrayOf(0x1B, 0x40))
        chunks += trailer.toByteArray()
        return chunks
    }
}
