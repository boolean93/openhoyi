package io.openhoyi.mobile

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import io.openhoyi.printer.DitherEngine
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.MonoBitmap
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class LabelTemplateId(val key: String) {
    BEAN_JAR("bean_jar"),
    SHOT_MINI_RECEIPT("shot_mini_receipt"),
    AI_CUP_STICKER("ai_cup_sticker"),
    SELF_TEST("self_test");

    companion object {
        fun fromKey(key: String?): LabelTemplateId? = entries.firstOrNull { it.key == key }
    }
}

internal data class LabelRenderOptions(
    val includeFlavor: Boolean = true,
    val includeQr: Boolean = true,
    val includeAiReview: Boolean = true,
    val shopSignature: String = "",
    val hardThreshold: Int = DitherEngine.DEFAULT_HARD_THRESHOLD,
    val ditherEnabled: Boolean = true,
)

/**
 * Renders a business domain model onto a 203 DPI monochrome thermal label ([MonoBitmap]).
 * All coordinates and text sizes inside renderers are fixed physical dots (`1 mm = 8 dots`)
 * independent of display density or app UI font scale.
 */
internal interface LabelRenderer<TModel> {
    val templateId: LabelTemplateId
    fun renderToMono(
        context: Context,
        model: TModel,
        spec: LabelPaperSpec,
        options: LabelRenderOptions,
    ): MonoBitmap
}

internal object LabelCanvasSupport {
    /**
     * Renders a two-layer hybrid thermal label:
     * - [drawHardLayer] renders crisp text, borders, curves, and QR codes (hard-thresholded).
     * - [drawDitherLayer] (optional) renders grayscale shading/accents (serpentine Floyd-Steinberg)
     *   and is masked out from any protected rectangles registered via [protectRect] (e.g., QR zone).
     */
    fun renderHybridCanvas(
        spec: LabelPaperSpec,
        options: LabelRenderOptions,
        drawDitherLayer: ((Canvas, RectF) -> Unit)? = null,
        drawHardLayer: (Canvas, RectF, protectRect: (RectF) -> Unit) -> Unit,
    ): MonoBitmap {
        val w = spec.widthDots
        val h = spec.heightDots
        // Leave 1 mm (8 dots) side safety inset when a 50 mm roll sits on the 48 mm printhead.
        val sideSafety = if (spec.exceedsPrintheadWidth) ((w - LabelPaperSpec.T50_HEAD_WIDTH_DOTS) / 2f) + 6f else 8f
        val safeRect = RectF(sideSafety, 10f, w - sideSafety, h - 10f)
        val protectedRects = mutableListOf<RectF>()

        val hardBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val hardLuma = try {
            val canvas = Canvas(hardBmp)
            canvas.drawColor(Color.WHITE)
            drawHardLayer(canvas, safeRect) { rect -> protectedRects += RectF(rect) }
            val pixels = IntArray(w * h)
            hardBmp.getPixels(pixels, 0, w, 0, 0, w, h)
            DitherEngine.argbToLuma(pixels)
        } finally {
            hardBmp.recycle()
        }

        if (drawDitherLayer == null || !options.ditherEnabled) {
            return DitherEngine.binarizeHardThreshold(hardLuma, w, h, options.hardThreshold)
        }

        val ditherBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val ditherLuma = try {
            val canvas = Canvas(ditherBmp)
            canvas.drawColor(Color.WHITE)
            drawDitherLayer(canvas, safeRect)
            val pixels = IntArray(w * h)
            ditherBmp.getPixels(pixels, 0, w, 0, 0, w, h)
            DitherEngine.argbToLuma(pixels)
        } finally {
            ditherBmp.recycle()
        }

        val mask = if (protectedRects.isEmpty()) null else BooleanArray(w * h) { true }.also { m ->
            for (rect in protectedRects) {
                val x0 = floor(rect.left).toInt().coerceIn(0, w - 1)
                val x1 = rect.right.roundToInt().coerceIn(0, w)
                val y0 = floor(rect.top).toInt().coerceIn(0, h - 1)
                val y1 = rect.bottom.roundToInt().coerceIn(0, h)
                for (y in y0 until y1) {
                    val row = y * w
                    for (x in x0 until x1) m[row + x] = false
                }
            }
        }

        return DitherEngine.composeHybrid(
            hardLayerLuma = hardLuma,
            ditherLayerLuma = ditherLuma,
            width = w,
            height = h,
            hardThreshold = options.hardThreshold,
            ditherMask = mask,
        )
    }

    /**
     * Draws a crisp integer-module-sized QR code with zero anti-aliasing and white quiet zone
     * so 203 DPI thermal scans stay 100% reliable.
     *
     * Returns the drawn outer bounding box (including quiet zone), or `null` if the payload
     * cannot fit at least 2 dots per module inside [targetBox].
     */
    fun drawCrispQr(
        canvas: Canvas,
        payload: String,
        targetBox: RectF,
    ): RectF? {
        val qr = runCatching { CurveQrMatrix.encode(payload) }.getOrNull() ?: return null
        val quietModules = 2
        val totalModules = qr.size + quietModules * 2
        val availSide = min(targetBox.width(), targetBox.height())
        val modulePx = floor(availSide / totalModules.toFloat()).toInt()
        if (modulePx < 2) return null

        val qrTotalPx = totalModules * modulePx
        val originX = floor(targetBox.left + (targetBox.width() - qrTotalPx) / 2f).toInt()
        val originY = floor(targetBox.top + (targetBox.height() - qrTotalPx) / 2f).toInt()
        val outerRect = RectF(
            originX.toFloat(),
            originY.toFloat(),
            (originX + qrTotalPx).toFloat(),
            (originY + qrTotalPx).toFloat(),
        )

        val whitePaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        val blackPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        canvas.drawRect(outerRect, whitePaint)

        val startX = originX + quietModules * modulePx
        val startY = originY + quietModules * modulePx
        val moduleRect = Rect()
        for (my in 0 until qr.size) {
            val top = startY + my * modulePx
            for (mx in 0 until qr.size) {
                if (qr.get(mx, my)) {
                    val left = startX + mx * modulePx
                    moduleRect.set(left, top, left + modulePx, top + modulePx)
                    canvas.drawRect(moduleRect, blackPaint)
                }
            }
        }
        return outerRect
    }

    fun drawWrappedText(
        canvas: Canvas,
        text: String,
        x: Float,
        topY: Float,
        maxWidth: Float,
        paint: TextPaint,
        maxLines: Int,
        lineMult: Float = 1.08f,
    ): Float {
        if (text.isBlank() || maxWidth < 12f) return topY
        val w = maxWidth.roundToInt().coerceAtLeast(16)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, lineMult)
            .setMaxLines(maxLines.coerceAtLeast(1))
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        canvas.save()
        canvas.translate(x, topY)
        layout.draw(canvas)
        canvas.restore()
        return topY + layout.height
    }

    fun drawInvertedPill(
        canvas: Canvas,
        text: String,
        rightX: Float,
        topY: Float,
        textPaint: TextPaint,
        padH: Float = 8f,
        padV: Float = 4f,
        radius: Float = 6f,
    ): RectF {
        val tw = textPaint.measureText(text)
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val pillW = tw + padH * 2f
        val pillH = textH + padV * 2f
        val rect = RectF(rightX - pillW, topY, rightX, topY + pillH)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, radius, radius, fill)
        val whiteText = TextPaint(textPaint).apply { color = Color.WHITE }
        canvas.drawText(text, rect.left + padH, rect.top + padV - fm.ascent, whiteText)
        return rect
    }

    fun monoToPreviewBitmap(
        mono: MonoBitmap,
        scale: Int = 1,
        inkArgb: Int = 0xFF141414.toInt(),
        paperArgb: Int = 0xFFFFFFFF.toInt(),
    ): Bitmap {
        val base = Bitmap.createBitmap(mono.width, mono.height, Bitmap.Config.ARGB_8888)
        base.setPixels(mono.toArgbPixels(inkArgb, paperArgb), 0, mono.width, 0, 0, mono.width, mono.height)
        if (scale <= 1) return base
        val scaled = Bitmap.createScaledBitmap(base, mono.width * scale, mono.height * scale, false)
        base.recycle()
        return scaled
    }

    fun saveMonoLabelPngToMediaStore(
        context: Context,
        mono: MonoBitmap,
        prefix: String,
    ): Result<Uri> = runCatching {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "MediaStore requires API 29+" }
        val fileName = "openhoyi-label-$prefix-${System.currentTimeMillis() % 100000}.png"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OpenHOYI")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Unable to create MediaStore entry")
        try {
            val bmp = monoToPreviewBitmap(mono, scale = 3)
            try {
                val out = resolver.openOutputStream(uri) ?: error("Unable to open image stream")
                out.use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bmp.recycle()
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    fun writeMonoLabelPngToUri(
        context: Context,
        uri: Uri,
        mono: MonoBitmap,
    ): Result<Unit> = runCatching {
        val bmp = monoToPreviewBitmap(mono, scale = 3)
        try {
            val out = context.contentResolver.openOutputStream(uri) ?: error("Unable to open output stream")
            out.use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bmp.recycle()
        }
    }
}
