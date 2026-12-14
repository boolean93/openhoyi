package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/** Interactive equal-width stages schematic. Tapping a stage highlights and focuses its card. */
internal class CurveEditorPreviewView(context: Context, private val style: TaskProductVisualStyle) : View(context) {
    var model = CurveEditorPreview.Model(emptyList())
        set(value) {
            field = value
            if (selectedStageIndex >= value.stages.size) selectedStageIndex = -1
            contentDescription = value.stages.mapIndexed { index, stage ->
                context.getString(R.string.profiles_stage, index + 1) + ": " +
                    (stage.target?.let { CurveDraftNumber.format(it, 1) + if (stage.flow) " mL/s" else " bar" } ?: "—") +
                    ", " + (stage.water?.let { CurveDraftNumber.format(it, 1) + " mL" } ?: "—")
            }.joinToString("; ")
            requestLayout(); invalidate()
        }
    var selectedStageIndex: Int = -1
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var onStageTapped: ((Int) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = TaskTypography.face(context, 400) }
    private val stageRects = mutableListOf<RectF>()

    init {
        isClickable = true
        isFocusable = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        paint.textSize = AppTextUnits.pixels(resources, 14f)
        val required = (paint.measureText("10 mL/s") + style.dp(16)) * model.stages.size + style.dp(84)
        setMeasuredDimension(maxOf(MeasureSpec.getSize(widthMeasureSpec), required.toInt()), MeasureSpec.getSize(heightMeasureSpec))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && stageRects.isNotEmpty()) {
            val tapped = stageRects.indexOfFirst { it.contains(event.x, event.y) }
            if (tapped >= 0) {
                selectedStageIndex = tapped
                onStageTapped?.invoke(tapped)
                performClick()
                return true
            }
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        stageRects.clear()
        fun dp(n: Int) = style.dp(n).toFloat()
        paint.textSize = AppTextUnits.pixels(resources, 13f)
        val lineHeight = paint.fontSpacing
        val left = dp(38); val right = width - dp(42)
        val top = lineHeight + dp(10); val bottom = height - lineHeight * 2 - dp(12)
        if (right <= left || bottom <= top || model.stages.isEmpty()) return
        fun text(value: String, x: Float, y: Float, color: Int, align: Paint.Align = Paint.Align.CENTER, bold: Boolean = false) {
            paint.style = Paint.Style.FILL; paint.color = color; paint.textAlign = align
            paint.typeface = TaskTypography.face(context, if (bold) 700 else 400)
            canvas.drawText(value, x, y, paint)
        }
        fun line(x: Float, y: Float, x2: Float, y2: Float, color: Int, thick: Boolean = false) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(if (thick) 3 else 1); paint.color = color
            canvas.drawLine(x, y, x2, y2, paint)
        }
        val hasPressure = model.stages.any { !it.flow }; val hasFlow = model.stages.any { it.flow }
        val flowMax = if (model.stages.filter { it.flow }.any { (it.target ?: 0) > 60 }) 10 else 6
        text(if (hasPressure) "bar" else "mL/s", left, lineHeight, style.muted, Paint.Align.LEFT)
        text(if (hasPressure) "12" else "$flowMax", left - dp(6), top + lineHeight / 3, style.muted, Paint.Align.RIGHT)
        text("0", left - dp(6), bottom, style.muted, Paint.Align.RIGHT)
        line(left, top, left, bottom, style.border); line(left, bottom, right, bottom, style.border)
        if (hasPressure && hasFlow) {
            line(right, top, right, bottom, style.border)
            text("mL/s", right, lineHeight, style.muted, Paint.Align.RIGHT)
            text("$flowMax", right + dp(6), top + lineHeight / 3, style.muted, Paint.Align.LEFT)
            text("0", right + dp(6), bottom, style.muted, Paint.Align.LEFT)
        }
        val step = (right - left) / model.stages.size
        val colors = CurveEditorColors(context)
        model.stages.forEachIndexed { index, stage ->
            val x = left + step * index; val center = x + step / 2
            stageRects += RectF(x, 0f, x + step, height.toFloat())
            val selected = index == selectedStageIndex
            if (index > 0) {
                paint.pathEffect = DashPathEffect(floatArrayOf(dp(4), dp(3)), 0f)
                line(x, top, x, bottom, style.border); paint.pathEffect = null
            }
            val color = colors.ink(stage.flow)
            if (stage.target != null) {
                val max = if (stage.flow) flowMax * 10 else 120
                val y = bottom - (bottom - top) * stage.target / max
                val barRect = RectF(x + dp(4), y, x + step - dp(4), bottom)
                paint.style = Paint.Style.FILL
                paint.color = (color and 0x00FFFFFF) or ((if (selected) 0x3C else 0x1E) shl 24)
                canvas.drawRoundRect(barRect, dp(4), dp(4), paint)
                if (selected) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = dp(2)
                    paint.color = color
                    canvas.drawRoundRect(barRect, dp(4), dp(4), paint)
                }
                line(x + dp(4), y, x + step - dp(4), y, color, true)
                val baseline = if (y - dp(7) + paint.fontMetrics.ascent >= top + dp(2)) y - dp(7)
                    else y + dp(7) - paint.fontMetrics.ascent
                text(CurveDraftNumber.format(stage.target, 1) + if (stage.flow) " mL/s" else " bar", center,
                    baseline, color, bold = selected)
            } else text("—", center, (top + bottom) / 2, style.muted)
            text(context.getString(R.string.profiles_stage, index + 1), center, bottom + lineHeight + dp(2),
                if (selected) color else style.ink, bold = selected)
            text(stage.water?.let { CurveDraftNumber.format(it, 1) + " mL" } ?: "— mL", center,
                bottom + lineHeight * 2 + dp(4), style.muted)
        }
    }
}
