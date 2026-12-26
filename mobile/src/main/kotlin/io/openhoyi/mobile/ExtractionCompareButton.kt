package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Pure presentation rules for the promoted top-right Compare Curve capsule. */
internal object ExtractionComparePresentation {
    data class State(
        val enabled: Boolean,
        val active: Boolean,
        val compact: Boolean,
        val shortReferenceName: String? = null,
    )

    fun extractShortLabel(sourceLabel: String?): String? {
        val raw = sourceLabel?.trim()?.takeIf { it.isNotBlank() } ?: return null
        // Trim verbose prefix like "参考：" / "Reference: " if present
        val cleaned = raw
            .removePrefix("参考：").removePrefix("参考:")
            .removePrefix("Reference:").removePrefix("Ref:")
            .trim()
        return if (cleaned.length > 14) cleaned.take(14) + "…" else cleaned
    }
}

/** Crisp 16dp vector icon showing primary curve + dashed reference overlay curve. */
internal class ExtractionCompareDrawable(
    private val density: Float,
    color: Int,
) : Drawable() {
    private val primaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        alpha = 185
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(2.2f * density, 2.0f * density), 0f)
    }
    private val primaryPath = Path()
    private val dashedPath = Path()
    private val sizePx = (16f * density).toInt()

    fun setTintColor(color: Int) {
        primaryPaint.color = color
        dashedPaint.color = color
        dashedPaint.alpha = 185
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val sx = b.width() / 16f
        val sy = b.height() / 16f
        val ox = b.left.toFloat()
        val oy = b.top.toFloat()

        primaryPath.reset()
        primaryPath.moveTo(ox + 2f * sx, oy + 12f * sy)
        primaryPath.cubicTo(ox + 5f * sx, oy + 12f * sy, ox + 5.5f * sx, oy + 4.5f * sy, ox + 9f * sx, oy + 4.5f * sy)
        primaryPath.cubicTo(ox + 11.5f * sx, oy + 4.5f * sy, ox + 12.5f * sx, oy + 8f * sy, ox + 14f * sx, oy + 8f * sy)
        canvas.drawPath(primaryPath, primaryPaint)

        dashedPath.reset()
        dashedPath.moveTo(ox + 2f * sx, oy + 13f * sy)
        dashedPath.cubicTo(ox + 5.5f * sx, oy + 13f * sy, ox + 6.5f * sx, oy + 7f * sy, ox + 10f * sx, oy + 7f * sy)
        dashedPath.cubicTo(ox + 12f * sx, oy + 7f * sy, ox + 13f * sx, oy + 10f * sy, ox + 14f * sx, oy + 10f * sy)
        canvas.drawPath(dashedPath, dashedPaint)
    }

    override fun setAlpha(alpha: Int) {
        primaryPaint.alpha = alpha
        dashedPaint.alpha = (alpha * 0.72f).toInt()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        primaryPaint.colorFilter = colorFilter
        dashedPaint.colorFilter = colorFilter
    }

    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Geometrically centered crisp vector `×` for the active Compare capsule close circle. */
internal class ExtractionCompareCloseDrawable(
    private val density: Float,
    color: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.65f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val sizePx = (20f * density).toInt()
    private val halfArmPx = 3.5f * density

    fun setTintColor(color: Int) {
        paint.color = color
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val arm = halfArmPx.coerceAtMost(minOf(bounds.width(), bounds.height()) * 0.24f)
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, paint)
        canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Promoted top-right "对比" (Compare Curve) capsule placed alongside `seriesSelector` and `chartTools`.
 * 36dp visual height / 48dp touch target, Studio 999dp pill / Classic 10dp radius.
 * Tap body -> choose/switch reference curve; tap inline `×` -> clear reference in one tap.
 */
internal class ExtractionCompareButton(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    private val onChooseReference: () -> Unit,
    private val onClearReference: () -> Unit,
) : LinearLayout(context) {

    private val iconDrawable = ExtractionCompareDrawable(resources.displayMetrics.density, style.ink)
    private val closeDrawable = ExtractionCompareCloseDrawable(resources.displayMetrics.density, style.ink)
    private var state = ExtractionComparePresentation.State(enabled = true, active = false, compact = false)

    private val iconView = ImageView(context).apply {
        setImageDrawable(iconDrawable)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val labelView = TextView(context).apply {
        tag = "product/extraction/compare-label"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = TaskTypography.face(context, 500)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val clearView = ImageView(context).apply {
        tag = "product/extraction/compare-clear"
        setImageDrawable(closeDrawable)
        scaleType = ImageView.ScaleType.FIT_XY
        contentDescription = context.getString(R.string.extraction_compare_clear_desc)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setOnClickListener { onClearReference() }
    }

    init {
        tag = "product/extraction/compare-button"
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        minimumWidth = dp(48)
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(R.string.extraction_compare_desc)

        addView(iconView, LayoutParams(dp(16), dp(16)))
        addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(5)
        })
        addView(clearView, LayoutParams(dp(20), dp(20)).apply {
            marginStart = dp(5)
        })

        setOnClickListener {
            if (isEnabled) onChooseReference()
        }
        applyVisuals()
    }

    fun present(enabled: Boolean, active: Boolean, shortReferenceName: String?, compact: Boolean) {
        val next = ExtractionComparePresentation.State(
            enabled = enabled,
            active = active,
            compact = compact,
            shortReferenceName = shortReferenceName,
        )
        if (next == state) return
        state = next
        applyVisuals()
    }

    fun setCompact(compact: Boolean) {
        if (state.compact == compact) return
        state = state.copy(compact = compact)
        applyVisuals()
    }

    private fun applyVisuals() {
        isEnabled = state.enabled
        alpha = if (state.enabled) 1f else 0.45f

        val chipRadius = dp(if (style.studio) 999 else 10).toFloat()
        val borderWidth = dp(1).coerceAtLeast(1)
        val fillColor = if (state.active) {
            if (style.studio) style.primary else style.accent
        } else {
            visual.liveHeaderChipFill
        }
        val inkColor = if (state.active) {
            if (style.studio) style.onPrimary else Color.WHITE
        } else {
            style.ink
        }
        val strokeColor = if (state.active) Color.TRANSPARENT else visual.liveHeaderChipBorder

        val pill = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = chipRadius
            if (strokeColor != Color.TRANSPARENT) setStroke(borderWidth, strokeColor)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = chipRadius
        }
        val rippleColor = if (state.active) 0x33888888 else style.selected
        background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(rippleColor), pill, mask),
            0,
            dp(6),
            0,
            dp(6),
        )

        iconDrawable.setTintColor(inkColor)
        closeDrawable.setTintColor(inkColor)
        labelView.setTextColor(inkColor)
        clearView.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (this@ExtractionCompareButton.state.active) 0x38808080 else Color.TRANSPARENT)
        }

        val text = when {
            state.active && !state.compact && !state.shortReferenceName.isNullOrBlank() ->
                context.getString(R.string.extraction_compare_active, state.shortReferenceName)
            state.active ->
                context.getString(R.string.extraction_compare_active_compact)
            else ->
                context.getString(R.string.extraction_compare_button)
        }
        labelView.text = text
        clearView.visibility = if (state.active) View.VISIBLE else View.GONE

        val hPad = dp(if (state.compact) 9 else 12)
        setPadding(hPad, dp(6), if (state.active) dp(8) else hPad, dp(6))
        contentDescription = if (state.active) {
            "$text · ${context.getString(R.string.extraction_compare_desc)}"
        } else {
            context.getString(R.string.extraction_compare_desc)
        }
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}
