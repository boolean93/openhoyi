package io.openhoyi.mobile

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.Button
import kotlin.math.roundToInt

/** Pure sizing and centering math for the leading X-MORE mark inside the live start button. */
internal object XmoreStartIconLayout {
    const val VIEWBOX_WIDTH = 28f
    const val VIEWBOX_HEIGHT = 20f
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
        val heightPx = (safeTextSize * 0.94f).roundToInt().coerceAtLeast(1)
        val widthPx = (heightPx * ASPECT_RATIO).roundToInt().coerceAtLeast(1)
        val gapPx = (safeTextSize * 0.36f).roundToInt().coerceAtLeast(1)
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
    private val leftWing = Path().apply {
        moveTo(8.1f, 2.5f)
        lineTo(2.9f, 7.3f)
        lineTo(2.9f, 12.7f)
        lineTo(8.1f, 17.5f)
    }
    private val rightWing = Path().apply {
        moveTo(19.9f, 2.5f)
        lineTo(25.1f, 7.3f)
        lineTo(25.1f, 12.7f)
        lineTo(19.9f, 17.5f)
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
        val scale = minOf(
            drawWidth / XmoreStartIconLayout.VIEWBOX_WIDTH,
            drawHeight / XmoreStartIconLayout.VIEWBOX_HEIGHT,
        )
        val offsetX = bounds.left + shiftX + (drawWidth - XmoreStartIconLayout.VIEWBOX_WIDTH * scale) / 2f
        val offsetY = bounds.top + (drawHeight - XmoreStartIconLayout.VIEWBOX_HEIGHT * scale) / 2f

        paint.color = host.currentTextColor
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)
        canvas.drawPath(leftWing, paint)
        canvas.drawPath(rightWing, paint)
        canvas.drawLine(3.3f, 10f, 10.4f, 10f, paint)
        canvas.drawLine(17.6f, 10f, 24.7f, 10f, paint)
        canvas.drawCircle(14f, 10f, 3.55f, paint)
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

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
