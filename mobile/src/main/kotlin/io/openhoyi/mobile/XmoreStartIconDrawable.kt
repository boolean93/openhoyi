package io.openhoyi.mobile

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.Button
import kotlin.math.roundToInt

/** Pure sizing and centering math for the leading X-MORE mark inside the live start button. */
internal object XmoreStartIconLayout {
    const val VIEWBOX_WIDTH = 24.5f
    const val VIEWBOX_HEIGHT = 17.3f
    const val ASPECT_RATIO = VIEWBOX_WIDTH / VIEWBOX_HEIGHT

    data class Metrics(val widthPx: Int, val heightPx: Int, val gapPx: Int)

    fun showIcon(
        phase: AutoPreheatPresentation.Phase,
        message: String?,
        hasTwoLines: Boolean,
        hasProgress: Boolean,
    ): Boolean = phase == AutoPreheatPresentation.Phase.HIDDEN &&
        message.isNullOrBlank() &&
        !hasTwoLines &&
        !hasProgress

    fun metrics(textSizePx: Float): Metrics {
        val safeTextSize = textSizePx.coerceAtLeast(1f)
        val heightPx = (safeTextSize * 0.88f).roundToInt().coerceAtLeast(1)
        val widthPx = (heightPx * ASPECT_RATIO).roundToInt().coerceAtLeast(1)
        val gapPx = (safeTextSize * 0.28f).roundToInt().coerceAtLeast(1)
        return Metrics(widthPx = widthPx, heightPx = heightPx, gapPx = gapPx)
    }

    /**
     * Compound start drawables are anchored to the button's start padding while centered text is
     * laid out inside `[compoundPaddingLeft, width - compoundPaddingRight]`. Translating the
     * icon inward by half the horizontal slack places `[icon + gap + text]` centered as one unit.
     */
    fun inlineShiftPx(textBoxWidthPx: Float, maxLineWidthPx: Float, isRtl: Boolean): Float {
        val slack = (textBoxWidthPx - maxLineWidthPx).coerceAtLeast(0f)
        val shift = slack / 2f
        return if (isRtl) -shift else shift
    }

    /**
     * Aligns the icon's vertical center to the actual rendered glyph bounds rather than the raw
     * line-height box, compensating for extra `setLineHeight` top leading and descender asymmetry.
     */
    fun inlineShiftYPx(
        layoutHeightPx: Float,
        firstBaselinePx: Float,
        lastBaselinePx: Float,
        firstLineGlyphTopPx: Float,
        lastLineGlyphBottomPx: Float,
    ): Float = (firstBaselinePx + lastBaselinePx + firstLineGlyphTopPx + lastLineGlyphBottomPx - layoutHeightPx) / 2f
}

/** Redrawn rounded-stroke X-MORE emblem tailored to sit inline before the live start label. */
internal class XmoreStartIconDrawable(
    private val host: Button,
    private val widthPx: Int,
    private val heightPx: Int,
    color: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 2.05f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textBounds = Rect()
    private val leftWing = Path().apply {
        moveTo(6.35f, 1.15f)
        lineTo(1.15f, 5.95f)
        lineTo(1.15f, 11.35f)
        lineTo(6.35f, 16.15f)
    }
    private val rightWing = Path().apply {
        moveTo(18.15f, 1.15f)
        lineTo(23.35f, 5.95f)
        lineTo(23.35f, 11.35f)
        lineTo(18.15f, 16.15f)
    }

    init {
        setBounds(0, 0, widthPx, heightPx)
    }

    fun updateColor(color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int = widthPx
    override fun getIntrinsicHeight(): Int = heightPx

    override fun draw(canvas: Canvas) {
        val drawWidth = bounds.width().takeIf { it > 0 } ?: widthPx
        val drawHeight = bounds.height().takeIf { it > 0 } ?: heightPx
        if (drawWidth <= 0 || drawHeight <= 0) return

        val shiftX = computeInlineShiftX()
        val shiftY = computeInlineShiftY()
        val scale = minOf(
            drawWidth / XmoreStartIconLayout.VIEWBOX_WIDTH,
            drawHeight / XmoreStartIconLayout.VIEWBOX_HEIGHT,
        )
        val offsetX = bounds.left + shiftX + (drawWidth - XmoreStartIconLayout.VIEWBOX_WIDTH * scale) / 2f
        val offsetY = bounds.top + shiftY + (drawHeight - XmoreStartIconLayout.VIEWBOX_HEIGHT * scale) / 2f

        paint.color = host.currentTextColor
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)
        canvas.drawPath(leftWing, paint)
        canvas.drawPath(rightWing, paint)
        canvas.drawLine(1.55f, 8.65f, 8.65f, 8.65f, paint)
        canvas.drawLine(15.85f, 8.65f, 22.95f, 8.65f, paint)
        canvas.drawCircle(12.25f, 8.65f, 3.55f, paint)
        canvas.restore()
    }

    private fun computeInlineShiftX(): Float {
        val layout = host.layout ?: return 0f
        if (layout.lineCount <= 0 || host.width <= 0) return 0f
        var maxLineWidth = 0f
        for (line in 0 until layout.lineCount) {
            val lineWidth = layout.getLineWidth(line)
            if (lineWidth > maxLineWidth) maxLineWidth = lineWidth
        }
        val textBoxWidth = (host.width - host.compoundPaddingLeft - host.compoundPaddingRight)
            .coerceAtLeast(0)
            .toFloat()
        val isRtl = host.layoutDirection == View.LAYOUT_DIRECTION_RTL
        return XmoreStartIconLayout.inlineShiftPx(textBoxWidth, maxLineWidth, isRtl)
    }

    private fun computeInlineShiftY(): Float {
        val layout = host.layout ?: return 0f
        val lineCount = layout.lineCount
        val label = host.text?.toString().orEmpty()
        if (lineCount <= 0 || label.isEmpty()) return 0f
        val firstStart = layout.getLineStart(0).coerceIn(0, label.length)
        val firstEnd = layout.getLineEnd(0).coerceIn(firstStart, label.length)
        if (firstEnd <= firstStart) return 0f
        host.paint.getTextBounds(label, firstStart, firstEnd, textBounds)
        val firstTop = textBounds.top.toFloat()
        val lastBottom = if (lineCount == 1) {
            textBounds.bottom.toFloat()
        } else {
            val lastStart = layout.getLineStart(lineCount - 1).coerceIn(0, label.length)
            val lastEnd = layout.getLineEnd(lineCount - 1).coerceIn(lastStart, label.length)
            if (lastEnd > lastStart) {
                host.paint.getTextBounds(label, lastStart, lastEnd, textBounds)
                textBounds.bottom.toFloat()
            } else {
                textBounds.bottom.toFloat()
            }
        }
        return XmoreStartIconLayout.inlineShiftYPx(
            layoutHeightPx = layout.height.toFloat(),
            firstBaselinePx = layout.getLineBaseline(0).toFloat(),
            lastBaselinePx = layout.getLineBaseline(lineCount - 1).toFloat(),
            firstLineGlyphTopPx = firstTop,
            lastLineGlyphBottomPx = lastBottom,
        )
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
