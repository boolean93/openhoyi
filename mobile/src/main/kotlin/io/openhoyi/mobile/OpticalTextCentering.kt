package io.openhoyi.mobile

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.Gravity
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Optical vertical centering for CJK + Latin typography across capsules, pills, buttons, and Canvas labels.
 *
 * Bundled `Noto Sans SC` (`hhea` ascent=+1160 / descent=-288, UPM=1000) and several OEM CJK system fonts
 * report font-metrics midpoints noticeably above actual glyph ink centers. Relying on default Android
 * `includeFontPadding = true`, inherited multi-line `lineHeight`, or naive `(ascent + descent) / 2`
 * Canvas math pushes Chinese labels visibly below the capsule centerline and adjacent geometric icons.
 *
 * Measuring live visible ink bounds against a descender-free CJK+Latin reference (`"中H"`) calibrates
 * both Canvas baselines and single-line TextView/Button vertical alignment across all locales, OEM fonts,
 * and App font-size settings while keeping `translationY == 0f` and preserving 48dp touch targets.
 */
internal object OpticalTextCentering {
    /** Descender-free reference combining CJK body height and Latin cap height for a stable optical axis. */
    const val REFERENCE_GLYPHS = "中H"

    /**
     * Exact Canvas baseline Y so the visible ink of [REFERENCE_GLYPHS] is centered at [centerY].
     */
    fun canvasBaseline(centerY: Float, referenceBoundsExactCenterY: Float): Float =
        centerY - referenceBoundsExactCenterY

    /**
     * Residual vertical offset (px) that standard font-metrics centering `(ascent + descent) / 2`
     * introduces relative to actual visible glyph ink center (`bounds.exactCenterY()`).
     *
     * Negative values indicate font-metrics centering places glyphs too LOW by `|shift|` px,
     * so applying `shift` lifts glyphs upward into exact optical alignment with capsule borders and icons.
     */
    fun verticalOpticalShiftPx(
        ascent: Float,
        descent: Float,
        referenceBoundsExactCenterY: Float,
    ): Float {
        val metricsMid = (ascent + descent) / 2f
        val shift = metricsMid - referenceBoundsExactCenterY
        val maxShift = abs(ascent - descent) * 0.25f
        return shift.coerceIn(-maxShift, maxShift)
    }

    /**
     * Computes optically adjusted vertical padding `(topPx, bottomPx)` for a pill/button that owns its
     * own background drawable, preserving `topPx + bottomPx` (and therefore total view height) exactly.
     *
     * Because `Gravity.CENTER` places the text midpoint at `H/2 + (top - bottom) / 2`, shifting top by
     * `+delta` and bottom by `-delta` moves the text by exactly `delta` px without moving the pill border.
     */
    fun adjustedVerticalPadding(
        padTopPx: Int,
        padBottomPx: Int,
        opticalShiftPx: Float,
    ): Pair<Int, Int> {
        val delta = opticalShiftPx.roundToInt()
        if (delta == 0) return padTopPx to padBottomPx
        val clamped = if (delta < 0) {
            -minOf(-delta, padTopPx)
        } else {
            minOf(delta, padBottomPx)
        }
        return (padTopPx + clamped) to (padBottomPx - clamped)
    }

    /**
     * Computes optically adjusted vertical padding `(topPx, bottomPx)` for a child label hosted inside a
     * fixed-height (`MATCH_PARENT`) parent pill container where `padTopPx`/`padBottomPx` may start at 0.
     * When `padTopPx` cannot shrink further, doubles the remaining shift onto the opposite edge so
     * `(top - bottom) / 2` still equals `opticalShiftPx` while keeping `translationY == 0f`.
     */
    fun adjustedChildPadding(
        padTopPx: Int,
        padBottomPx: Int,
        opticalShiftPx: Float,
    ): Pair<Int, Int> {
        val targetDiff = (opticalShiftPx * 2f).roundToInt() // desired (newTop - newBottom) - (oldTop - oldBottom)
        if (targetDiff == 0) return padTopPx to padBottomPx
        return if (targetDiff < 0) {
            val need = -targetDiff
            val fromTop = minOf(padTopPx, need / 2)
            val toBottom = need - fromTop
            (padTopPx - fromTop) to (padBottomPx + toBottom)
        } else {
            val fromBottom = minOf(padBottomPx, targetDiff / 2)
            val toTop = targetDiff - fromBottom
            (padTopPx + toTop) to (padBottomPx - fromBottom)
        }
    }

    fun canvasBaseline(paint: Paint, centerY: Float): Float {
        val bounds = Rect()
        paint.getTextBounds(REFERENCE_GLYPHS, 0, REFERENCE_GLYPHS.length, bounds)
        if (bounds.isEmpty) {
            val fm = paint.fontMetrics
            return centerY - (fm.ascent + fm.descent) / 2f
        }
        return canvasBaseline(centerY, bounds.exactCenterY())
    }

    fun verticalOpticalShiftPx(paint: Paint): Float {
        val bounds = Rect()
        paint.getTextBounds(REFERENCE_GLYPHS, 0, REFERENCE_GLYPHS.length, bounds)
        if (bounds.isEmpty) return 0f
        val fm = paint.fontMetrics
        return verticalOpticalShiftPx(fm.ascent, fm.descent, bounds.exactCenterY())
    }

    /**
     * Optically centers a single-line [TextView] hosted inside a parent pill/capsule container
     * (where the parent owns the pill background and sibling icons). Uses pure padding adjustment
     * (keeping `translationY == 0f`) so view-transform checks and sibling alignment stay pristine.
     */
    fun centerChildLabel(
        view: TextView,
        gravity: Int = Gravity.CENTER_VERTICAL,
        padStartPx: Int = view.paddingStart,
        padTopPx: Int = 0,
        padEndPx: Int = view.paddingEnd,
        padBottomPx: Int = 0,
    ) {
        view.includeFontPadding = false
        view.gravity = gravity
        clearSingleLineHeightBias(view)
        val (optTop, optBottom) = adjustedChildPadding(
            padTopPx = padTopPx,
            padBottomPx = padBottomPx,
            opticalShiftPx = verticalOpticalShiftPx(view.paint),
        )
        view.setPaddingRelative(padStartPx, optTop, padEndPx, optBottom)
    }

    /**
     * Optically centers text inside a single-line [TextView] or [android.widget.Button] that owns its
     * own pill/capsule background. Shifts inner top/bottom padding symmetrically so the pill border
     * and total view height (including 48dp touch targets) stay 100% anchored.
     */
    fun centerPillButton(
        view: TextView,
        padStartPx: Int,
        padTopPx: Int,
        padEndPx: Int,
        padBottomPx: Int,
        gravity: Int = Gravity.CENTER,
    ) {
        view.includeFontPadding = false
        view.gravity = gravity
        clearSingleLineHeightBias(view)
        val (optTop, optBottom) = adjustedVerticalPadding(
            padTopPx = padTopPx,
            padBottomPx = padBottomPx,
            opticalShiftPx = verticalOpticalShiftPx(view.paint),
        )
        view.setPaddingRelative(padStartPx, optTop, padEndPx, optBottom)
    }

    /**
     * Optically centers text AND optional start/end vector icons on a single-line [TextView]/[Button].
     *
     * Because Android draws compound drawables centered in the padded content box `H/2 + (top - bottom)/2`,
     * shifting `(padTop, padBottom)` by `opticalShiftPx` to lift CJK text up would also lift compound icons
     * by `opticalShiftPx`. Compensating each [StudioOpticalIconDrawable] by `-appliedShiftPx` keeps the
     * text glyph ink center, icon geometric center, and pill border center on the exact same horizontal axis
     * while preserving `translationY == 0f` and total height.
     */
    fun centerPillButtonWithIcons(
        view: TextView,
        padStartPx: Int,
        padTopPx: Int,
        padEndPx: Int,
        padBottomPx: Int,
        startIcon: StudioOpticalIconDrawable? = null,
        endIcon: StudioOpticalIconDrawable? = null,
        iconGapPx: Int = 0,
        gravity: Int = Gravity.CENTER,
    ) {
        view.includeFontPadding = false
        view.gravity = gravity
        clearSingleLineHeightBias(view)
        val rawShift = verticalOpticalShiftPx(view.paint)
        val (optTop, optBottom) = adjustedVerticalPadding(
            padTopPx = padTopPx,
            padBottomPx = padBottomPx,
            opticalShiftPx = rawShift,
        )
        val appliedShift = ((optTop - optBottom) - (padTopPx - padBottomPx)) / 2f
        val iconCompensation = -appliedShift
        startIcon?.verticalOffsetPx = iconCompensation
        endIcon?.verticalOffsetPx = iconCompensation
        view.setPaddingRelative(padStartPx, optTop, padEndPx, optBottom)
        view.compoundDrawablePadding = iconGapPx
        view.setCompoundDrawablesRelative(startIcon, null, endIcon, null)
    }

    /**
     * Renders [label] + compact [gapPx] + [icon] as a single cohesive inline-centered span inside
     * a pill [TextView]/[Button]. Unlike `drawableEnd` (which sticks to the right border when a
     * button stretches to fill weight on phones), an inline [OpticalInlineIconSpan] keeps text and
     * trailing icon compactly centered together at any width while aligning the icon's geometric
     * center with the exact optical ink center of [REFERENCE_GLYPHS].
     */
    fun setCenteredInlineTrailingIcon(
        view: TextView,
        label: String,
        icon: StudioOpticalIconDrawable,
        gapPx: Int,
        padStartPx: Int,
        padTopPx: Int,
        padEndPx: Int,
        padBottomPx: Int,
        gravity: Int = Gravity.CENTER,
    ) {
        view.setCompoundDrawablesRelative(null, null, null, null)
        view.compoundDrawablePadding = 0
        val spannable = SpannableStringBuilder(label).apply {
            val start = length
            append("\uFFFC")
            setSpan(
                OpticalInlineIconSpan(icon, gapStartPx = gapPx),
                start,
                length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        view.text = spannable
        view.contentDescription = label
        centerPillButton(
            view = view,
            padStartPx = padStartPx,
            padTopPx = padTopPx,
            padEndPx = padEndPx,
            padBottomPx = padBottomPx,
            gravity = gravity,
        )
    }

    /**
     * Re-applies optical vertical padding using the view's existing padding (e.g. right after
     * `StudioCapsuleGeometry.applyTo(...)` or `style.button(...)`).
     */
    fun refineExistingPillPadding(view: TextView, gravity: Int = Gravity.CENTER) {
        centerPillButton(
            view = view,
            padStartPx = view.paddingStart,
            padTopPx = view.paddingTop,
            padEndPx = view.paddingEnd,
            padBottomPx = view.paddingBottom,
            gravity = gravity,
        )
    }

    private fun clearSingleLineHeightBias(view: TextView) {
        view.setLineSpacing(0f, 1f)
        if (Build.VERSION.SDK_INT >= 28) {
            view.isFallbackLineSpacing = false
        }
    }
}

/**
 * Geometrically centered vector icon drawable for Studio pills, steppers, stage close badges,
 * and full-pill CTA arrows. Draws directly around `(bounds.exactCenterX(), bounds.exactCenterY())`
 * with optional [verticalOffsetPx] to cancel optical text padding shifts so glyphs & icons share
 * the exact pill centerline across all OEM fonts and app font sizes.
 */
internal class StudioOpticalIconDrawable(
    private val kind: Kind,
    color: Int,
    private val sizePx: Int,
    private val strokeWidthPx: Float,
    var verticalOffsetPx: Float = 0f,
) : Drawable() {
    enum class Kind {
        CLOSE_X,
        MINUS,
        PLUS,
        ARROW_RIGHT,
        CHEVRON_DOWN,
        CHEVRON_UP,
        MORE_DOTS,
        EDIT_PEN,
        INFO_I,
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    private val path = Path()

    init {
        setBounds(0, 0, sizePx, sizePx)
    }

    fun setIconColor(color: Int) {
        if (strokePaint.color == color) return
        strokePaint.color = color
        fillPaint.color = color
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY() + verticalOffsetPx
        val s = minOf(b.width(), b.height()).toFloat()
        val r = s * 0.34f

        when (kind) {
            Kind.CLOSE_X -> {
                val half = s * 0.27f
                canvas.drawLine(cx - half, cy - half, cx + half, cy + half, strokePaint)
                canvas.drawLine(cx + half, cy - half, cx - half, cy + half, strokePaint)
            }
            Kind.MINUS -> {
                val half = s * 0.30f
                canvas.drawLine(cx - half, cy, cx + half, cy, strokePaint)
            }
            Kind.PLUS -> {
                val half = s * 0.30f
                canvas.drawLine(cx - half, cy, cx + half, cy, strokePaint)
                canvas.drawLine(cx, cy - half, cx, cy + half, strokePaint)
            }
            Kind.ARROW_RIGHT -> {
                val halfW = s * 0.34f
                val head = s * 0.22f
                val x0 = cx - halfW
                val x1 = cx + halfW
                canvas.drawLine(x0, cy, x1, cy, strokePaint)
                path.reset()
                path.moveTo(x1 - head, cy - head)
                path.lineTo(x1, cy)
                path.lineTo(x1 - head, cy + head)
                canvas.drawPath(path, strokePaint)
            }
            Kind.CHEVRON_DOWN -> {
                val halfW = s * 0.27f
                val halfH = s * 0.14f
                path.reset()
                path.moveTo(cx - halfW, cy - halfH)
                path.lineTo(cx, cy + halfH)
                path.lineTo(cx + halfW, cy - halfH)
                canvas.drawPath(path, strokePaint)
            }
            Kind.CHEVRON_UP -> {
                val halfW = s * 0.27f
                val halfH = s * 0.14f
                path.reset()
                path.moveTo(cx - halfW, cy + halfH)
                path.lineTo(cx, cy - halfH)
                path.lineTo(cx + halfW, cy + halfH)
                canvas.drawPath(path, strokePaint)
            }
            Kind.MORE_DOTS -> {
                val dotR = (s * 0.085f).coerceAtLeast(1.4f)
                val gap = s * 0.27f
                canvas.drawCircle(cx - gap, cy, dotR, fillPaint)
                canvas.drawCircle(cx, cy, dotR, fillPaint)
                canvas.drawCircle(cx + gap, cy, dotR, fillPaint)
            }
            Kind.EDIT_PEN -> {
                val d = s * 0.32f
                path.reset()
                path.moveTo(cx + d * 0.28f, cy - d * 0.92f)
                path.lineTo(cx + d * 0.92f, cy - d * 0.28f)
                path.lineTo(cx - d * 0.28f, cy + d * 0.92f)
                path.lineTo(cx - d * 0.92f, cy + d * 0.92f)
                path.lineTo(cx - d * 0.92f, cy + d * 0.28f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            Kind.INFO_I -> {
                val circleR = s * 0.42f
                canvas.drawCircle(cx, cy, circleR, strokePaint)
                val dotR = (strokeWidthPx * 0.65f).coerceAtLeast(1.2f)
                canvas.drawCircle(cx, cy - r * 0.55f, dotR, fillPaint)
                canvas.drawLine(cx, cy - r * 0.08f, cx, cy + r * 0.68f, strokePaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Inline [ReplacementSpan] that places a [StudioOpticalIconDrawable] right after text with a fixed
 * [gapStartPx] and centers it vertically on the exact visible ink center of [OpticalTextCentering.REFERENCE_GLYPHS].
 */
internal class OpticalInlineIconSpan(
    private val drawable: StudioOpticalIconDrawable,
    private val gapStartPx: Int,
) : ReplacementSpan() {
    private val refBounds = Rect()

    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int = gapStartPx + drawable.intrinsicWidth

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        paint.getTextBounds(
            OpticalTextCentering.REFERENCE_GLYPHS,
            0,
            OpticalTextCentering.REFERENCE_GLYPHS.length,
            refBounds,
        )
        val opticalCenterY = if (refBounds.isEmpty) {
            val fm = paint.fontMetrics
            y + (fm.ascent + fm.descent) / 2f
        } else {
            y + refBounds.exactCenterY()
        }
        val iconW = drawable.intrinsicWidth
        val iconH = drawable.intrinsicHeight
        val left = (x + gapStartPx).roundToInt()
        val drawTop = (opticalCenterY - iconH / 2f).roundToInt()
        drawable.verticalOffsetPx = 0f
        drawable.setBounds(left, drawTop, left + iconW, drawTop + iconH)
        drawable.draw(canvas)
    }
}
