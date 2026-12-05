package io.openhoyi.mobile

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** Decorative glyph; the existing tools button owns interaction and status badge. */
internal class ExtractionToolsDrawable(private val density: Float, color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.75f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    override fun getIntrinsicWidth() = (18 * density).toInt()
    override fun getIntrinsicHeight() = intrinsicWidth
    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 20f, bounds.height() / 20f)
        // Top slider line + knob
        canvas.drawLine(3f, 5.5f, 17f, 5.5f, paint)
        canvas.drawCircle(7.5f, 5.5f, 2.1f, fill)
        // Middle slider line + knob
        canvas.drawLine(3f, 10f, 17f, 10f, paint)
        canvas.drawCircle(13f, 10f, 2.1f, fill)
        // Bottom slider line + knob
        canvas.drawLine(3f, 14.5f, 17f, 14.5f, paint)
        canvas.drawCircle(8.5f, 14.5f, 2.1f, fill)
        canvas.restore()
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; fill.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; fill.colorFilter = colorFilter }
    @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
