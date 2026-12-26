package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Scroller
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Pure math helpers for circular 24-hour wheel scrolling and snapping. */
internal object TimeWheelMath {
    fun wrapValue(rawIndex: Int, minValue: Int, maxValue: Int): Int {
        val count = (maxValue - minValue + 1).coerceAtLeast(1)
        val mod = ((rawIndex % count) + count) % count
        return minValue + mod
    }

    fun indexForOffset(scrollOffsetPx: Float, rowHeightPx: Int): Int {
        require(rowHeightPx > 0)
        return (scrollOffsetPx / rowHeightPx.toFloat()).roundToInt()
    }

    fun snappedOffsetPx(scrollOffsetPx: Float, rowHeightPx: Int): Float =
        indexForOffset(scrollOffsetPx, rowHeightPx) * rowHeightPx.toFloat()

    fun stepForTap(tapY: Float, heightPx: Int): Int {
        if (heightPx <= 0) return 0
        return when {
            tapY < heightPx / 3f -> -1
            tapY > heightPx * 2f / 3f -> 1
            else -> 0
        }
    }

    fun formatTwoDigits(value: Int): String = String.format(Locale.US, "%02d", value)
}

/**
 * Embedded vertical 3-row wheel column (00..23 or 00..59) with zero EditText and zero IME trigger.
 * Respects AppFontSizePreference via AppTextUnits and TaskTypography weights.
 */
internal class TimeWheelColumnView(
    context: Context,
    private val style: TaskProductVisualStyle,
    val minValue: Int,
    val maxValue: Int,
    private val accessibilityLabel: String,
    initialValue: Int,
) : View(context) {
    private val itemCount = (maxValue - minValue + 1).coerceAtLeast(1)
    private val selectedTextPx = AppTextUnits.pixels(resources, 26f)
    private val adjacentTextPx = AppTextUnits.pixels(resources, 19f)
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = TaskTypography.face(context, 700)
        fontFeatureSettings = "tnum"
        textSize = selectedTextPx
    }
    private val adjacentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = TaskTypography.face(context, 400)
        fontFeatureSettings = "tnum"
        textSize = adjacentTextPx
    }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private val scroller = Scroller(context)
    private var velocityTracker: VelocityTracker? = null
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false

    val rowHeightPx: Int = maxOf(
        style.dp(46),
        ceil((selectedPaint.fontMetrics.descent - selectedPaint.fontMetrics.ascent) * 1.48f).toInt(),
    )
    private val preferredWidthPx: Int = maxOf(
        style.dp(64),
        ceil(selectedPaint.measureText("88")).toInt() + style.dp(24),
    )

    private var currentValue: Int = initialValue.coerceIn(minValue, maxValue)
    private var scrollOffsetPx: Float = (currentValue - minValue) * rowHeightPx.toFloat()

    var onValueChanged: ((Int) -> Unit)? = null

    var value: Int
        get() = currentValue
        set(newValue) {
            val coerced = newValue.coerceIn(minValue, maxValue)
            scroller.abortAnimation()
            scrollOffsetPx = (coerced - minValue) * rowHeightPx.toFloat()
            val changed = coerced != currentValue
            currentValue = coerced
            updateContentDescription()
            invalidate()
            if (changed) onValueChanged?.invoke(coerced)
        }

    init {
        isFocusable = true
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        updateContentDescription()
    }

    override fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        super.setEnabled(enabled)
        if (!enabled) {
            scroller.abortAnimation()
            scrollOffsetPx = (currentValue - minValue) * rowHeightPx.toFloat()
            releaseVelocityTracker()
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = preferredWidthPx + paddingLeft + paddingRight
        val desiredH = rowHeightPx * VISIBLE_ROWS + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val centerX = width / 2f
        val centerY = height / 2f
        val exactStep = scrollOffsetPx / rowHeightPx.toFloat()
        val baseStep = floor(exactStep).toInt()
        for (step in (baseStep - 2)..(baseStep + 2)) {
            val delta = step - exactStep
            val absDelta = abs(delta)
            if (absDelta > 1.75f) continue
            val y = centerY + delta * rowHeightPx
            val fraction = absDelta.coerceAtMost(1f)
            val paint = if (absDelta < 0.45f) selectedPaint else adjacentPaint
            paint.textSize = selectedTextPx + (adjacentTextPx - selectedTextPx) * fraction
            val baseColor = when {
                !isEnabled -> style.onDisabled
                absDelta < 0.45f -> style.ink
                else -> style.muted
            }
            val alphaFraction = when {
                !isEnabled -> if (absDelta < 0.45f) 0.65f else (0.35f * (1f - (absDelta - 0.45f) / 1.3f)).coerceIn(0f, 0.35f)
                absDelta <= 1f -> 1f - 0.52f * fraction
                else -> (0.48f * (1f - (absDelta - 1f) / 0.75f)).coerceIn(0f, 0.48f)
            }
            val alpha = (Color.alpha(baseColor) * alphaFraction).roundToInt().coerceIn(0, 255)
            paint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            val fm = paint.fontMetrics
            val baseline = y - (fm.ascent + fm.descent) / 2f
            val digit = TimeWheelMath.formatTwoDigits(TimeWheelMath.wrapValue(step, minValue, maxValue))
            canvas.drawText(digit, centerX, baseline, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (!scroller.isFinished) scroller.abortAnimation()
                downY = event.y
                lastY = event.y
                dragging = false
                releaseVelocityTracker()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dy = event.y - lastY
                if (!dragging && abs(event.y - downY) >= touchSlop) {
                    dragging = true
                }
                if (dragging) {
                    scrollOffsetPx -= dy
                    syncValueFromOffset(haptic = true)
                    invalidate()
                }
                lastY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                if (!dragging) {
                    val tapStep = TimeWheelMath.stepForTap(event.y, height)
                    if (tapStep != 0) {
                        animateBySteps(tapStep)
                    } else {
                        snapToNearest()
                    }
                    performClick()
                } else {
                    val tracker = velocityTracker
                    tracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                    val vy = tracker?.yVelocity?.toInt() ?: 0
                    if (abs(vy) >= minFlingVelocity) {
                        val startY = scrollOffsetPx.roundToInt()
                        scroller.fling(
                            0, startY,
                            0, -vy,
                            0, 0,
                            Int.MIN_VALUE / 4, Int.MAX_VALUE / 4,
                        )
                        scroller.finalY = TimeWheelMath.snappedOffsetPx(scroller.finalY.toFloat(), rowHeightPx).roundToInt()
                        postInvalidateOnAnimation()
                    } else {
                        snapToNearest()
                    }
                }
                releaseVelocityTracker()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                snapToNearest()
                releaseVelocityTracker()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollOffsetPx = scroller.currY.toFloat()
            syncValueFromOffset(haptic = true)
            postInvalidateOnAnimation()
        } else {
            val cyclePx = itemCount * rowHeightPx.toFloat()
            if (cyclePx > 0f && (scrollOffsetPx < 0f || scrollOffsetPx >= cyclePx)) {
                scrollOffsetPx = ((scrollOffsetPx % cyclePx) + cyclePx) % cyclePx
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!isEnabled) return false
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                animateBySteps(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                animateBySteps(1)
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.contentDescription = contentDescription
        info.isScrollable = isEnabled
        if (isEnabled) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!isEnabled) return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                stepImmediately(1)
                true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                stepImmediately(-1)
                true
            }
            else -> super.performAccessibilityAction(action, arguments)
        }
    }

    private fun stepImmediately(delta: Int) {
        value = TimeWheelMath.wrapValue((currentValue - minValue) + delta, minValue, maxValue)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun animateBySteps(deltaSteps: Int) {
        val startY = scrollOffsetPx.roundToInt()
        val targetY = (TimeWheelMath.indexForOffset(scrollOffsetPx, rowHeightPx) + deltaSteps) * rowHeightPx
        scroller.abortAnimation()
        scroller.startScroll(0, startY, 0, targetY - startY, STEP_DURATION_MS)
        postInvalidateOnAnimation()
    }

    private fun snapToNearest() {
        val startY = scrollOffsetPx.roundToInt()
        val targetY = TimeWheelMath.snappedOffsetPx(scrollOffsetPx, rowHeightPx).roundToInt()
        if (startY == targetY) {
            scrollOffsetPx = targetY.toFloat()
            syncValueFromOffset(haptic = false)
            invalidate()
            return
        }
        scroller.abortAnimation()
        scroller.startScroll(0, startY, 0, targetY - startY, SNAP_DURATION_MS)
        postInvalidateOnAnimation()
    }

    private fun syncValueFromOffset(haptic: Boolean) {
        val step = TimeWheelMath.indexForOffset(scrollOffsetPx, rowHeightPx)
        val wrapped = TimeWheelMath.wrapValue(step, minValue, maxValue)
        if (wrapped != currentValue) {
            currentValue = wrapped
            updateContentDescription()
            if (haptic) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onValueChanged?.invoke(wrapped)
        }
    }

    private fun updateContentDescription() {
        contentDescription = "$accessibilityLabel ${TimeWheelMath.formatTwoDigits(currentValue)}"
    }

    private fun releaseVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    companion object {
        private const val VISIBLE_ROWS = 3
        private const val STEP_DURATION_MS = 180
        private const val SNAP_DURATION_MS = 160
    }
}

/** One rounded card holding a title and a 24-hour embedded HH:MM wheel pair. */
internal class ScheduleTimeWheelCard(
    context: Context,
    private val style: TaskProductVisualStyle,
    title: String,
    hourLabel: String,
    minuteLabel: String,
    initialHour: Int,
    initialMinute: Int,
    tagPrefix: String,
) : LinearLayout(context) {
    val hourWheel: TimeWheelColumnView
    val minuteWheel: TimeWheelColumnView
    private val colonView: TextView
    private val titleView: TextView

    var onTimeChanged: ((Int, Int) -> Unit)? = null

    val hour: Int get() = hourWheel.value
    val minute: Int get() = minuteWheel.value

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        tag = tagPrefix
        val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val cardFill = if (dark && style.studio) style.studioCard else style.page
        background = style.shape(cardFill, outline = true, radius = 14)
        setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))

        titleView = style.text(title, TaskProductVisualStyle.action, "$tagPrefix/title").apply {
            gravity = Gravity.CENTER
            setSingleLine(false)
            maxLines = 2
        }
        addView(titleView, LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })

        hourWheel = TimeWheelColumnView(context, style, 0, 23, hourLabel, initialHour).apply {
            tag = "$tagPrefix/hour"
        }
        minuteWheel = TimeWheelColumnView(context, style, 0, 59, minuteLabel, initialMinute).apply {
            tag = "$tagPrefix/minute"
        }
        colonView = TextView(context).apply {
            text = ":"
            tag = "$tagPrefix/colon"
            typeface = TaskTypography.face(context, 700)
            fontFeatureSettings = "tnum"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(style.ink)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(style.dp(6), 0, style.dp(6), 0)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val wheelFrame = FrameLayout(context).apply {
            clipChildren = false
        }
        val selectionBand = View(context).apply {
            background = style.shape(style.selected, radius = 10)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        wheelFrame.addView(
            selectionBand,
            FrameLayout.LayoutParams(-1, hourWheel.rowHeightPx, Gravity.CENTER),
        )
        val wheelsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isBaselineAligned = false
            addView(hourWheel, LayoutParams(-2, -2))
            addView(colonView, LayoutParams(-2, -2))
            addView(minuteWheel, LayoutParams(-2, -2))
        }
        wheelFrame.addView(
            wheelsRow,
            FrameLayout.LayoutParams(-1, -2, Gravity.CENTER),
        )
        addView(wheelFrame, LayoutParams(-1, -2))

        hourWheel.onValueChanged = { onTimeChanged?.invoke(hourWheel.value, minuteWheel.value) }
        minuteWheel.onValueChanged = { onTimeChanged?.invoke(hourWheel.value, minuteWheel.value) }
    }

    fun setInteractiveEnabled(enabled: Boolean) {
        hourWheel.isEnabled = enabled
        minuteWheel.isEnabled = enabled
        colonView.setTextColor(if (enabled) style.ink else style.onDisabled)
        titleView.setTextColor(if (enabled) style.ink else style.onDisabled)
        alpha = if (enabled) 1f else 0.45f
    }
}

/** Places the sleep & wake wheel cards side-by-side when the dialog has room, or stacked on narrow windows. */
internal class ScheduleTimeCardsLayout(
    context: Context,
    private val first: View,
    private val second: View,
    private val gapPx: Int,
    private val minSideBySideWidthPx: Int,
) : ViewGroup(context) {
    private var sideBySide = false

    init {
        addView(first)
        addView(second)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        first.measure(free, free)
        second.measure(free, free)
        val neededHalf = maxOf(first.measuredWidth, second.measuredWidth)
        sideBySide = available >= minSideBySideWidthPx && neededHalf * 2 + gapPx <= available

        if (sideBySide) {
            val columnWidth = ((available - gapPx) / 2).coerceAtLeast(1)
            val colSpec = MeasureSpec.makeMeasureSpec(columnWidth, MeasureSpec.EXACTLY)
            first.measure(colSpec, free)
            second.measure(colSpec, free)
            val rowHeight = maxOf(first.measuredHeight, second.measuredHeight)
            val exactHeight = MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY)
            first.measure(colSpec, exactHeight)
            second.measure(colSpec, exactHeight)
            setMeasuredDimension(
                resolveSize(available + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(rowHeight + paddingTop + paddingBottom, heightMeasureSpec),
            )
        } else {
            val fullSpec = MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY)
            first.measure(fullSpec, free)
            second.measure(fullSpec, free)
            val totalHeight = first.measuredHeight + gapPx + second.measuredHeight
            setMeasuredDimension(
                resolveSize(available + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec),
            )
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val x = paddingLeft
        val y = paddingTop
        if (sideBySide) {
            first.layout(x, y, x + first.measuredWidth, y + first.measuredHeight)
            val secondX = x + first.measuredWidth + gapPx
            second.layout(secondX, y, secondX + second.measuredWidth, y + second.measuredHeight)
        } else {
            first.layout(x, y, x + first.measuredWidth, y + first.measuredHeight)
            val secondY = y + first.measuredHeight + gapPx
            second.layout(x, secondY, x + second.measuredWidth, secondY + second.measuredHeight)
        }
    }
}
