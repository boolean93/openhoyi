package io.openhoyi.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import io.openhoyi.printer.MonoBitmap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * True 1-bit WYSIWYG thermal label preview view.
 *
 * Always renders pure `#FFFFFF` die-cut label paper and `#141414` charcoal dots directly from
 * the exact [MonoBitmap] sent to the T50 Pro printhead (never an anti-aliased color mock),
 * and calls [keepOwnBackdropTreatment] so dark mode and photo wallpapers preserve absolute contrast.
 */
internal class LabelPreviewView(context: Context) : View(context) {
    private var currentMono: MonoBitmap? = null
    private var renderedBitmap: Bitmap? = null
    private var monoWidth: Int = 320
    private var monoHeight: Int = 240

    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.2f
    }
    private val bitmapPaint = Paint().apply {
        isFilterBitmap = false
        isDither = false
        isAntiAlias = false
    }
    private val cardRect = RectF()
    private val srcRect = Rect()
    private val dstRect = RectF()

    init {
        tag = "product/label-print/preview"
        keepOwnBackdropTreatment()
    }

    fun present(mono: MonoBitmap?) {
        currentMono = mono
        val old = renderedBitmap
        if (mono == null) {
            renderedBitmap = null
            old?.recycle()
            invalidate()
            return
        }
        val sizeChanged = mono.width != monoWidth || mono.height != monoHeight
        monoWidth = mono.width
        monoHeight = mono.height
        renderedBitmap = LabelCanvasSupport.monoToPreviewBitmap(mono, scale = 1)
        old?.recycle()
        if (sizeChanged) requestLayout()
        invalidate()
    }

    private fun ensureBitmap(): Bitmap? {
        val existing = renderedBitmap
        if (existing != null && !existing.isRecycled) return existing
        val mono = currentMono ?: return null
        val rebuilt = LabelCanvasSupport.monoToPreviewBitmap(mono, scale = 1)
        renderedBitmap = rebuilt
        return rebuilt
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (currentMono != null && (renderedBitmap == null || renderedBitmap?.isRecycled == true)) {
            ensureBitmap()
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        renderedBitmap?.recycle()
        renderedBitmap = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val ratio = monoHeight.toFloat() / monoWidth.coerceAtLeast(1).toFloat()
        val maxPreviewHeight = (resources.displayMetrics.density * 340f).roundToInt()
        val desiredH = (availW * ratio).roundToInt().coerceAtMost(maxPreviewHeight).coerceAtLeast(120)
        val resolvedH = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> min(desiredH, MeasureSpec.getSize(heightMeasureSpec))
            else -> desiredH
        }
        setMeasuredDimension(availW, resolvedH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = ensureBitmap() ?: return
        val cw = bmp.width.toFloat().coerceAtLeast(1f)
        val ch = bmp.height.toFloat().coerceAtLeast(1f)
        val pad = resources.displayMetrics.density * 4f
        val availW = (width - pad * 2f).coerceAtLeast(1f)
        val availH = (height - pad * 2f).coerceAtLeast(1f)
        val scale = min(availW / cw, availH / ch)
        val drawnW = cw * scale
        val drawnH = ch * scale
        val dx = (width - drawnW) / 2f
        val dy = (height - drawnH) / 2f
        val radius = resources.displayMetrics.density * 8f

        cardRect.set(dx, dy, dx + drawnW, dy + drawnH)
        canvas.drawRoundRect(cardRect, radius, radius, paperPaint)

        srcRect.set(0, 0, bmp.width, bmp.height)
        dstRect.set(dx, dy, dx + drawnW, dy + drawnH)
        canvas.save()
        val clipPath = android.graphics.Path().apply {
            addRoundRect(cardRect, radius, radius, android.graphics.Path.Direction.CW)
        }
        canvas.clipPath(clipPath)
        canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
        canvas.restore()

        canvas.drawRoundRect(cardRect, radius, radius, borderPaint)
    }
}
