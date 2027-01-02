package io.openhoyi.mobile

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

internal class WaterTankPalette(context: Context, style: TaskProductVisualStyle) {
    val dark: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val studio: Boolean = style.studio

    val normalFill: Int = when {
        studio && dark -> Color.parseColor("#EAEAEA")
        studio && !dark -> Color.parseColor("#181818")
        dark -> Color.parseColor("#DCE3EA")
        else -> Color.parseColor("#1F2933")
    }
    val normalTrack: Int = when {
        studio && dark -> 0x1FFFFFFF // rgba(255,255,255,0.12)
        studio && !dark -> Color.parseColor("#E5E5E8")
        dark -> 0x24FFFFFF // rgba(255,255,255,0.14)
        else -> Color.parseColor("#E1E7EC")
    }
    val dashedTrackStroke: Int = if (dark) 0x42FFFFFF else 0x38000000

    val lowAmber: Int = if (dark) Color.parseColor("#D99B38") else Color.parseColor("#B87A14")
    val lowAmberSoftFill: Int = if (dark) 0x24D99B38 else 0x1AB87A14
    val lowAmberStroke: Int = if (dark) 0x66D99B38 else 0x55B87A14

    val emptyRed: Int = if (dark) Color.parseColor("#E05A54") else Color.parseColor("#C93B36")
    val emptyRedTrackTint: Int = if (dark) 0x22E05A54 else 0x18C93B36
    val emptyRedSlotStroke: Int = if (dark) 0x5CE05A54 else 0x4CC93B36

    val primaryPillFill: Int = if (dark) Color.parseColor("#EAEAEA") else Color.parseColor("#181818")
    val primaryPillText: Int = if (dark) Color.parseColor("#121215") else Color.WHITE

    val secondaryPillFill: Int = if (dark) 0x14FFFFFF else 0x0A000000
    val secondaryPillStroke: Int = if (dark) 0x2BFFFFFF else 0x1F000000

    val undoPillFill: Int = if (dark) 0x22FFFFFF else 0x12000000
    val undoPillStroke: Int = if (dark) 0x44FFFFFF else 0x33000000

    val thresholdTickUncovered: Int = if (dark) 0xCCFFFFFF.toInt() else 0xAA181818.toInt()
    val thresholdTickCovered: Int = if (dark) Color.parseColor("#18181B") else Color.WHITE
    val cardInnerSurface: Int = if (dark) Color.parseColor("#1E1E21") else Color.parseColor("#F5F5F3")
}

/** Minimalist 15dp single-stroke teardrop vector icon. */
internal class WaterDropIconDrawable(
    private val density: Float,
    color: Int,
    private val sizeDp: Float = 15f,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.65f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    var tintColor: Int
        get() = paint.color
        set(value) {
            if (paint.color != value) {
                paint.color = value
                invalidateSelf()
            }
        }

    override fun getIntrinsicWidth(): Int = (sizeDp * density).toInt()
    override fun getIntrinsicHeight(): Int = (sizeDp * density).toInt()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.left + w / 2f
        val top = b.top + h * 0.12f
        val bottom = b.top + h * 0.88f
        val rx = w * 0.34f
        val cy = b.top + h * 0.60f

        path.reset()
        path.moveTo(cx, top)
        path.cubicTo(cx + rx * 0.45f, b.top + h * 0.34f, cx + rx, b.top + h * 0.47f, cx + rx, cy)
        path.cubicTo(cx + rx, bottom, cx - rx, bottom, cx - rx, cy)
        path.cubicTo(cx - rx, b.top + h * 0.47f, cx - rx * 0.45f, b.top + h * 0.34f, cx, top)
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Slim 12dp single-stroke right chevron vector icon. */
internal class WaterTankChevronDrawable(
    private val density: Float,
    color: Int,
    private val sizeDp: Float = 12f,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.55f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    var tintColor: Int
        get() = paint.color
        set(value) {
            if (paint.color != value) {
                paint.color = value
                invalidateSelf()
            }
        }

    override fun getIntrinsicWidth(): Int = (sizeDp * density).toInt()
    override fun getIntrinsicHeight(): Int = (sizeDp * density).toInt()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        path.reset()
        path.moveTo(b.left + w * 0.36f, b.top + h * 0.22f)
        path.lineTo(b.left + w * 0.68f, b.top + h * 0.50f)
        path.lineTo(b.left + w * 0.36f, b.top + h * 0.78f)
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Crisp vector close `×` icon for modal sheet header. */
internal class WaterTankCloseDrawable(
    private val density: Float,
    color: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val r = 5.5f * density
        canvas.drawLine(cx - r, cy - r, cx + r, cy + r, paint)
        canvas.drawLine(cx + r, cy - r, cx - r, cy + r, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; invalidateSelf() }
    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Pure JVM helper computing lit segment count (0..14) and full-width edge-to-edge layout
 * for the 14-segment precision grid gauge.
 */
internal object WaterTankSegmentGaugePolicy {
    const val SEGMENT_COUNT = 14
    private const val GAP_RATIO = 0.32f

    data class LayoutMetrics(
        val barWidthPx: Float,
        val gapPx: Float,
    ) {
        fun leftOf(index: Int): Float = index * (barWidthPx + gapPx)
        fun rightOf(index: Int): Float = leftOf(index) + barWidthPx
    }

    /** Distributes all 14 segments edge-to-edge across [availableWidthPx] without leaving right void. */
    fun computeLayout(availableWidthPx: Float, density: Float): LayoutMetrics {
        if (availableWidthPx <= 0f) return LayoutMetrics(0f, 0f)
        val count = SEGMENT_COUNT
        val minGap = (1.5f * density).coerceAtMost(availableWidthPx / (count * 3f))
        val proportionalBarW = availableWidthPx / (count + (count - 1) * GAP_RATIO)
        val proportionalGap = (availableWidthPx - count * proportionalBarW) / (count - 1)
        return if (proportionalGap >= minGap) {
            LayoutMetrics(barWidthPx = proportionalBarW, gapPx = proportionalGap)
        } else {
            val barW = ((availableWidthPx - (count - 1) * minGap) / count).coerceAtLeast(1f)
            val gap = ((availableWidthPx - count * barW) / (count - 1)).coerceAtLeast(0f)
            LayoutMetrics(barWidthPx = barW, gapPx = gap)
        }
    }

    fun targetLitSegments(
        visualState: WaterTankVisualState,
        fillFraction: Float,
    ): Int = when (visualState) {
        WaterTankVisualState.HIDDEN,
        WaterTankVisualState.UNCALIBRATED,
        WaterTankVisualState.EMPTY -> 0
        WaterTankVisualState.NORMAL,
        WaterTankVisualState.LOW,
        WaterTankVisualState.TAIL_WATER_C16 -> {
            val clamped = fillFraction.coerceIn(0f, 1f)
            if (clamped <= 0f) 0 else (clamped * SEGMENT_COUNT).roundToInt().coerceIn(1, SEGMENT_COUNT)
        }
    }
}

/**
 * Scheme A · 14-segment precision grid water-level gauge echoing Studio's dot-matrix LED DNA.
 *
 * - 14 equal-width rounded segments automatically spanning the full available width edge-to-edge.
 * - 240ms smooth sweep transition when refilling or draining.
 * - Uncalibrated: 14 subtle 1dp dashed empty frames (never fakes 100%).
 * - Empty / C11: 14 empty slots with subtle soft-red outline & tint.
 * - Low / C16: lit segments turn warm amber.
 */
internal class WaterTankSegmentGaugeView(
    context: Context,
    private val barHeightDp: Float = 16f,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val litPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val unlitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val emptyStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val dashedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        pathEffect = DashPathEffect(floatArrayOf(2.2f * density, 2.0f * density), 0f)
    }
    private val slotRect = RectF()

    private var targetLit: Float = 0f
    private var displayLit: Float = 0f
    private var hasInitialized = false
    private var dashedEmpty = false
    private var emptyRedSlots = false
    private var animator: ValueAnimator? = null

    fun render(
        litSegments: Int,
        litColor: Int,
        unlitColor: Int,
        dashedEmpty: Boolean = false,
        dashedStrokeColor: Int = unlitColor,
        emptyRedSlots: Boolean = false,
        emptyRedStrokeColor: Int = unlitColor,
        animate: Boolean = true,
    ) {
        val clamped = litSegments.coerceIn(0, WaterTankSegmentGaugePolicy.SEGMENT_COUNT).toFloat()
        val styleChanged = litPaint.color != litColor ||
            unlitPaint.color != unlitColor ||
            dashedStrokePaint.color != dashedStrokeColor ||
            emptyStrokePaint.color != emptyRedStrokeColor ||
            this.dashedEmpty != dashedEmpty ||
            this.emptyRedSlots != emptyRedSlots

        litPaint.color = litColor
        unlitPaint.color = unlitColor
        dashedStrokePaint.color = dashedStrokeColor
        emptyStrokePaint.color = emptyRedStrokeColor
        this.dashedEmpty = dashedEmpty
        this.emptyRedSlots = emptyRedSlots

        val shouldAnimate = animate && hasInitialized && isAttachedToWindow && abs(clamped - targetLit) > 0.01f
        targetLit = clamped
        hasInitialized = true

        if (shouldAnimate) {
            animator?.cancel()
            val start = displayLit
            animator = ValueAnimator.ofFloat(start, clamped).apply {
                duration = 240L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    displayLit = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            animator?.cancel()
            if (abs(displayLit - clamped) > 0.001f || styleChanged) {
                displayLit = clamped
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = (barHeightDp * density).toInt().coerceAtLeast(1)
        val minW = (64f * density).toInt()
        val w = resolveSize(maxOf(suggestedMinimumWidth, minW), widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val count = WaterTankSegmentGaugePolicy.SEGMENT_COUNT
        val barH = (barHeightDp * density).coerceAtMost(h)
        val top = (h - barH) / 2f
        val bottom = top + barH

        val metrics = WaterTankSegmentGaugePolicy.computeLayout(w, density)
        val radius = minOf(metrics.barWidthPx / 2f, barH / 2f, 3.5f * density)
        val strokeInset = 0.5f * density

        for (i in 0 until count) {
            val left = metrics.leftOf(i)
            val right = if (i == count - 1) w else metrics.rightOf(i)
            if (dashedEmpty) {
                slotRect.set(left + strokeInset, top + strokeInset, right - strokeInset, bottom - strokeInset)
                canvas.drawRoundRect(slotRect, radius, radius, dashedStrokePaint)
            } else if (emptyRedSlots) {
                slotRect.set(left, top, right, bottom)
                canvas.drawRoundRect(slotRect, radius, radius, unlitPaint)
                slotRect.set(left + strokeInset, top + strokeInset, right - strokeInset, bottom - strokeInset)
                canvas.drawRoundRect(slotRect, radius, radius, emptyStrokePaint)
            } else {
                slotRect.set(left, top, right, bottom)
                canvas.drawRoundRect(slotRect, radius, radius, unlitPaint)
                val segFill = (displayLit - i).coerceIn(0f, 1f)
                if (segFill > 0.01f) {
                    val savedAlpha = litPaint.alpha
                    litPaint.alpha = (savedAlpha * segFill).roundToInt().coerceIn(0, 255)
                    canvas.drawRoundRect(slotRect, radius, radius, litPaint)
                    litPaint.alpha = savedAlpha
                }
            }
        }
    }
}

/**
 * Custom rounded water-level progress bar for the detail sheet:
 * - Smooth 240ms fill transitions
 * - 1dp dashed empty slot when uncalibrated
 * - Optional 1.5dp threshold tick line with automatic inverted contrast when covered by fill
 */
internal class WaterTankProgressBarView(
    context: Context,
    private val barHeightDp: Float = 10f,
    private val showThresholdTick: Boolean = false,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        pathEffect = DashPathEffect(floatArrayOf(3.5f * density, 3f * density), 0f)
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val tickOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val trackRect = RectF()
    private val fillRect = RectF()

    private var targetFraction: Float = 0f
    private var displayFraction: Float = 0f
    private var hasInitialized = false
    private var dashedEmpty: Boolean = false
    private var thresholdFraction: Float = 0f
    private var uncoveredTickColor: Int = Color.WHITE
    private var coveredTickColor: Int = Color.BLACK
    private var animator: ValueAnimator? = null

    fun render(
        fraction: Float,
        fillColor: Int,
        trackColor: Int,
        dashedEmpty: Boolean = false,
        dashedStrokeColor: Int = trackColor,
        thresholdFraction: Float = 0f,
        tickColor: Int = fillColor,
        coveredTickColor: Int = trackColor,
        animate: Boolean = true,
    ) {
        val clamped = fraction.coerceIn(0f, 1f)
        val clampedThreshold = thresholdFraction.coerceIn(0f, 1f)
        val colorsChanged = fillPaint.color != fillColor ||
            trackPaint.color != trackColor ||
            dashedPaint.color != dashedStrokeColor ||
            this.uncoveredTickColor != tickColor ||
            this.coveredTickColor != coveredTickColor ||
            this.dashedEmpty != dashedEmpty ||
            abs(this.thresholdFraction - clampedThreshold) > 0.001f

        fillPaint.color = fillColor
        trackPaint.color = trackColor
        dashedPaint.color = dashedStrokeColor
        this.uncoveredTickColor = tickColor
        this.coveredTickColor = coveredTickColor
        this.dashedEmpty = dashedEmpty
        this.thresholdFraction = clampedThreshold

        val shouldAnimate = animate && hasInitialized && isAttachedToWindow && abs(clamped - targetFraction) > 0.002f
        targetFraction = clamped
        hasInitialized = true

        if (shouldAnimate) {
            animator?.cancel()
            val start = displayFraction
            animator = ValueAnimator.ofFloat(start, clamped).apply {
                duration = 240L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    displayFraction = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            animator?.cancel()
            if (abs(displayFraction - clamped) > 0.0001f || colorsChanged) {
                displayFraction = clamped
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val barPx = (barHeightDp * density).toInt().coerceAtLeast(1)
        val desiredH = if (showThresholdTick) barPx + (4f * density).toInt() else barPx
        val w = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barH = (barHeightDp * density).coerceAtMost(h)
        val top = (h - barH) / 2f
        val bottom = top + barH
        val radius = barH / 2f

        if (dashedEmpty) {
            val inset = dashedPaint.strokeWidth / 2f
            trackRect.set(inset, top + inset, w - inset, bottom - inset)
            canvas.drawRoundRect(trackRect, radius, radius, dashedPaint)
            return
        }

        trackRect.set(0f, top, w, bottom)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        var fillW = 0f
        if (displayFraction > 0.001f) {
            fillW = (w * displayFraction).coerceAtLeast(barH).coerceAtMost(w)
            fillRect.set(0f, top, fillW, bottom)
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
        }

        if (showThresholdTick && thresholdFraction in 0.02f..0.98f) {
            val tickX = (w * thresholdFraction).coerceIn(density, w - density)
            val tickPad = 1.8f * density
            val coveredByFill = fillW >= tickX - density * 0.5f
            if (coveredByFill) {
                // Draw crisp outer ears above/below bar in uncovered color, and inner bar-cut line in high-contrast inverted color
                tickOuterPaint.color = uncoveredTickColor
                canvas.drawLine(tickX, (top - tickPad).coerceAtLeast(0f), tickX, top, tickOuterPaint)
                canvas.drawLine(tickX, bottom, tickX, (bottom + tickPad).coerceAtMost(h), tickOuterPaint)
                tickPaint.color = coveredTickColor
                canvas.drawLine(tickX, top + 0.5f * density, tickX, bottom - 0.5f * density, tickPaint)
            } else {
                tickPaint.color = uncoveredTickColor
                canvas.drawLine(tickX, (top - tickPad).coerceAtLeast(0f), tickX, (bottom + tickPad).coerceAtMost(h), tickPaint)
            }
        }
    }
}

/**
 * Expands a compact visual capsule button's touch area to >= 48x48dp inside [parent],
 * properly translating descendant coordinates even when [child] is nested inside a sub-row.
 */
internal fun installExpandedTouchDelegate(parent: ViewGroup, child: View, minTouchDp: Int = 48) {
    val density = parent.resources.displayMetrics.density
    val minPx = (minTouchDp * density).toInt()
    parent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) {
            parent.touchDelegate = null
            return@addOnLayoutChangeListener
        }
        val rect = Rect()
        child.getDrawingRect(rect)
        runCatching { parent.offsetDescendantRectToMyCoords(child, rect) }
            .onFailure { child.getHitRect(rect) }
        val extraW = ((minPx - rect.width()) / 2).coerceAtLeast(0)
        val extraH = ((minPx - rect.height()) / 2).coerceAtLeast(0)
        rect.inset(-extraW, -extraH)
        parent.touchDelegate = TouchDelegate(rect, child)
    }
}
