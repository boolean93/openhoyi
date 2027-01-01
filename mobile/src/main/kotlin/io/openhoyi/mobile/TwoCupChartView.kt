package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/** One shared alignment and projection for every chart in the comparison. */
internal class TwoCupComparisonData(
    first: List<ShotPoint>, second: List<ShotPoint>,
    alignedFirst: ExtractionReference.Timeline? = null,
    alignedSecond: ExtractionReference.Timeline? = null,
    val firstStageMarkersMs: List<Long> = emptyList(),
    val secondStageMarkersMs: List<Long> = emptyList(),
) {
    val firstPoints = first.toList()
    val secondPoints = second.toList()
    val firstTimeline = alignedFirst ?: ExtractionReference.align(firstPoints)
    val secondTimeline = alignedSecond ?: ExtractionReference.align(secondPoints)
    val projection = FourMetricChartProjection.build(firstTimeline.points, secondTimeline.points, includeWaterFlow = true)
    val hasAlignedSamples = firstTimeline.points.isNotEmpty() || secondTimeline.points.isNotEmpty()

    companion object {
        val Empty = TwoCupComparisonData(emptyList(), emptyList())
    }
}

/** Two saved cups, one focused physical scale. Neither source predicts the other. */
internal class TwoCupChartView(context: Context, private val visual: ExtractionHistoryVisualStyle? = null) : FrameLayout(context) {
    private val productRenderer = visual?.let { ProductHistoryChartRenderer(context, it) }
    internal val visualEvidence get() = productRenderer?.evidence ?: org.json.JSONArray()
    private var comparisonData = TwoCupComparisonData.Empty
    var firstPoints: List<ShotPoint>
        get() = comparisonData.firstPoints
        set(value) { if (firstPoints != value) setComparisonData(TwoCupComparisonData(value, secondPoints)) }
    var secondPoints: List<ShotPoint>
        get() = comparisonData.secondPoints
        set(value) { if (secondPoints != value) setComparisonData(TwoCupComparisonData(firstPoints, value)) }
    var metric: ChartMetric = ChartMetric.PRESSURE
        set(value) { if (field != value) { field = value; refreshPresentation() } }
    var comparisonMessage: String? = null
        set(value) { if (field != value) { field = value; refreshPresentation() } }
    var inspectedTimeMs: Long? = null
        set(value) {
            if (field == value) return
            field = value
            if (value == null) plot.clearScrubBounds()
            plot.invalidate()
        }
    var onInspectTimeChange: ((Long?) -> Unit)? = null
    internal val projection get() = comparisonData.projection
    internal val focusedSeries get() = projection.series.firstOrNull { it.metric == metric }
    internal val plotBounds: RectF get() = if (plot.visibility == VISIBLE) plot.bounds() else RectF()
    private val plot = ComparisonPlot(context)
    private val noticeText = TextView(context).apply {
        textSize = 14f; setTextColor(context.getColor(R.color.mobile_text))
        setPadding(dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt())
    }
    // Stacked charts already live in a ScrollView. Only the standalone chart needs its own
    // scrolling fallback when a deliberately short viewport cannot fit the notice.
    private val notice: View = (if (visual == null) ScrollView(context).apply { addView(noticeText) }
        else noticeText).apply { tag = "comparison-plot-notice" }
    init {
        tag = "two-cup-chart"
        setBackgroundColor(context.getColor(R.color.mobile_surface))
        addView(plot, LayoutParams(-1, -1)); addView(notice, LayoutParams(-1, -1))
        visual?.palette?.let { it.apply(noticeText, TaskProductVisualStyle.auxiliary, true); setBackgroundColor(it.surface) }
        refreshPresentation()
    }
    internal fun setComparisonData(data: TwoCupComparisonData) {
        if (comparisonData === data) return
        comparisonData = data
        inspectedTimeMs = null
        refreshPresentation()
    }
    private fun refreshPresentation() {
        plot.refreshReadings()
        requestLayout()
        plot.invalidate()
    }
    fun minimumChartHeight(plotMinimumDp: Float = 96f): Int = productRenderer?.minimumComparisonHeight(plotMinimumDp)
        ?: ceil(dp(plotMinimumDp) + plot.axisHeight()).toInt()
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val tooSmall = height < minimumChartHeight() || width - plot.leftGutter() - dp(8f) < dp(96f)
        val noWeight = metric == ChartMetric.WEIGHT && focusedSeries == null
        val showPlot = comparisonMessage == null && !tooSmall && !noWeight
        val plotVisibility = if (showPlot) VISIBLE else GONE
        val noticeVisibility = if (showPlot) GONE else VISIBLE
        if (plot.visibility != plotVisibility) plot.visibility = plotVisibility
        if (notice.visibility != noticeVisibility) notice.visibility = noticeVisibility
        val message = comparisonMessage ?: context.getString(if (noWeight)
            R.string.task_comparison_no_weight_both else R.string.task_comparison_short_chart)
        if (noticeText.text.toString() != message) noticeText.text = message
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
    private inner class ComparisonPlot(context: Context) : View(context) {
        private val scrubOverlay = ChartScrubOverlay(context, visual)
        private val drawnBounds = RectF()
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var hitPlotOnDown = false
        private var hitTooltipOnDown = false
        private var scrubbing = false
        private var verticalScroll = false
        private var handlingTouchClick = false
        private var activePointerId = MotionEvent.INVALID_POINTER_ID

        init {
            tag = "comparison-plot"
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            isClickable = true
        }
        private var spokenReadings: String? = null

        fun clearScrubBounds() { scrubOverlay.clearBounds() }
        fun refreshReadings() { spokenReadings = null }

        private fun applyInspectTime(next: Long?, announce: Boolean = false) {
            val callback = onInspectTimeChange
            if (callback != null) {
                if (next != inspectedTimeMs) callback(next)
            } else {
                inspectedTimeMs = next
            }
            if (announce && next != null) announceInspection(next)
        }

        private fun snapFromX(x: Float): Long? {
            val box = if (!drawnBounds.isEmpty) drawnBounds else bounds()
            if (box.width() <= 0f || !comparisonData.hasAlignedSamples) return null
            val rawMs = ChartScrubMath.timeForX(x, box.left, box.right, projection.timeStartMs, projection.timeEndMs)
            return ChartScrubMath.snapComparisonTime(
                comparisonData.firstTimeline.points,
                comparisonData.secondTimeline.points,
                rawMs,
            )
        }

        private fun announceInspection(timeMs: Long) {
            val snapshot = ChartScrubMath.buildComparisonSnapshot(focusedSeries, timeMs)
            val parts = buildList {
                add(ChartScrubMath.formatSeconds(timeMs))
                add("A ${ChartScrubMath.formatMetricValue(metric, snapshot.first?.value, snapshot.first?.estimated == true)}")
                add("B ${ChartScrubMath.formatMetricValue(metric, snapshot.second?.value, snapshot.second?.estimated == true)}")
                snapshot.delta?.let { add("Δ ${ChartScrubMath.formatDelta(metric, it)}") }
            }
            announceForAccessibility(parts.joinToString(", "))
        }

        override fun performClick(): Boolean {
            super.performClick()
            if (handlingTouchClick) return true
            if (!comparisonData.hasAlignedSamples) return false
            if (inspectedTimeMs == null) {
                val anchor = comparisonData.firstTimeline.points.lastOrNull()?.elapsedMs
                    ?: comparisonData.secondTimeline.points.lastOrNull()?.elapsedMs
                applyInspectTime(anchor, announce = true)
            } else {
                applyInspectTime(null)
            }
            return true
        }

        private fun notifyTouchClick() {
            handlingTouchClick = true
            try { performClick() } finally { handlingTouchClick = false }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!comparisonData.hasAlignedSamples) return false
            val box = if (!drawnBounds.isEmpty) drawnBounds else bounds()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    downX = event.x
                    downY = event.y
                    scrubbing = false
                    verticalScroll = false
                    hitTooltipOnDown = inspectedTimeMs != null &&
                        !scrubOverlay.lastTooltipRect.isEmpty && scrubOverlay.lastTooltipRect.contains(event.x, event.y)
                    hitPlotOnDown = !box.isEmpty && box.contains(event.x, event.y)
                    val canHandle = hitTooltipOnDown || hitPlotOnDown || inspectedTimeMs != null
                    if (canHandle && (hitPlotOnDown || hitTooltipOnDown)) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    return canHandle
                }
                MotionEvent.ACTION_MOVE -> {
                    if (verticalScroll) return false
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return true
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex < 0) return false
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    val dx = x - downX
                    val dy = y - downY
                    if (!scrubbing && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        if ((hitPlotOnDown || hitTooltipOnDown) && abs(dx) >= abs(dy) * 0.8f) {
                            scrubbing = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            applyInspectTime(snapFromX(x))
                            return true
                        } else {
                            verticalScroll = true
                            parent?.requestDisallowInterceptTouchEvent(false)
                            return false
                        }
                    }
                    if (scrubbing) {
                        applyInspectTime(snapFromX(x))
                        return true
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val liftedId = event.getPointerId(event.actionIndex)
                    if (liftedId == activePointerId) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        if (scrubbing) {
                            scrubbing = false
                            inspectedTimeMs?.let(::announceInspection)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                        scrubbing = false
                        verticalScroll = false
                        return true
                    }
                    val pointerIndex = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (scrubbing) {
                        scrubbing = false
                        applyInspectTime(snapFromX(x), announce = true)
                        return true
                    }
                    if (verticalScroll) {
                        verticalScroll = false
                        return false
                    }
                    if (hitTooltipOnDown && !scrubOverlay.lastTooltipRect.isEmpty &&
                        scrubOverlay.lastTooltipRect.contains(x, y)) {
                        applyInspectTime(null)
                        notifyTouchClick()
                        return true
                    }
                    if (!box.isEmpty && box.contains(x, y)) {
                        applyInspectTime(snapFromX(x), announce = true)
                        notifyTouchClick()
                        return true
                    }
                    if (inspectedTimeMs != null) {
                        applyInspectTime(null)
                        notifyTouchClick()
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    scrubbing = false
                    verticalScroll = false
                    return false
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            // Do not format every sample for all five charts while the page is loading.
            info.contentDescription = spokenReadings ?: formatReadings().also { spokenReadings = it }
        }

        private fun formatReadings(): String {
            val series = focusedSeries
            fun readings(segments: List<List<ChartValue>>?) = segments?.takeIf { it.isNotEmpty() }
                ?.asSequence()?.flatten()?.joinToString { value ->
                    val estimate = if (value.estimated) "≈ " else ""
                    "${seconds(value.elapsedMs)} s: $estimate${number(value.value)} ${metric.unit}"
                } ?: "—"
            return listOf(context.getString(R.string.task_comparison_scale, metric.unit),
                "A: ${readings(series?.current)}", "B: ${readings(series?.reference)}").joinToString("; ")
        }
        private val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = TaskTypography.face(context)
            textSize = AppTextUnits.pixels(resources, 12.0f)
            color = context.getColor(R.color.chart_label)
        }
        private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = context.getColor(R.color.chart_grid); strokeWidth = dp(1f)
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = dp(2.5f)
        }
        private val path = Path()
        private val dash = DashPathEffect(floatArrayOf(dp(8f), dp(5f)), 0f)
        private val textBounds = Rect()
        private val line get() = labels.fontMetrics.descent - labels.fontMetrics.ascent
        private fun extent(text: String): Float {
            labels.getTextBounds(text, 0, text.length, textBounds)
            return maxOf(labels.measureText(text), textBounds.right.toFloat()) - minOf(0f, textBounds.left.toFloat())
        }
        fun leftGutter(): Float {
            productRenderer?.let { return it.bounds(width, height, projection, metric, true).left }
            val range = focusedSeries?.range
            val ticks = if (range == null) listOf(metric.unit) else (0..4).map {
                number(range.low + (range.high - range.low) * it / 4)
            } + metric.unit
            return ticks.maxOf(::extent) + dp(14f)
        }
        // One unit/time-label line plus half of the edge tick label on each side.
        fun axisHeight() = line * 3f + dp(16f)
        fun bounds() = productRenderer?.bounds(width, height, projection, metric, true) ?: RectF(leftGutter(), line * 1.5f + dp(8f), width - dp(8f), height - line * 1.5f - dp(8f))
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val firstColor = visual?.metric(metric) ?: context.getColor(R.color.chart_pressure)
            val secondColor = visual?.comparisonReferenceInk ?: context.getColor(R.color.chart_label)
            productRenderer?.let {
                val primaryMarkers = comparisonData.firstStageMarkersMs.ifEmpty { comparisonData.secondStageMarkersMs }
                drawnBounds.set(
                    it.draw(
                        canvas = canvas,
                        width = width,
                        height = height,
                        data = projection,
                        focused = metric,
                        selected = metric,
                        comparison = true,
                        inspectedTime = inspectedTimeMs,
                        stageMarkersMs = primaryMarkers,
                    ),
                )
                if (comparisonData.firstStageMarkersMs.isNotEmpty() && comparisonData.secondStageMarkersMs.isNotEmpty() && !drawnBounds.isEmpty) {
                    val bPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        color = secondColor
                        alpha = 110
                        strokeWidth = dp(1f)
                        pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
                    }
                    val span = (projection.timeEndMs - projection.timeStartMs).coerceAtLeast(1L).toDouble()
                    canvas.save()
                    canvas.clipRect(drawnBounds)
                    comparisonData.secondStageMarkersMs.forEach { ms ->
                        if (ms in projection.timeStartMs..projection.timeEndMs) {
                            val mx = drawnBounds.left + drawnBounds.width() * ((ms - projection.timeStartMs) / span).toFloat()
                            canvas.drawLine(mx, drawnBounds.top, mx, drawnBounds.bottom, bPaint)
                        }
                    }
                    canvas.restore()
                }
                val time = inspectedTimeMs
                if (time != null) {
                    val snapshot = ChartScrubMath.buildComparisonSnapshot(focusedSeries, time)
                    scrubOverlay.drawComparison(
                        canvas = canvas,
                        plotBounds = drawnBounds,
                        projection = projection,
                        series = focusedSeries,
                        metric = metric,
                        snapshot = snapshot,
                        firstColor = firstColor,
                        secondColor = secondColor,
                        drawLine = false,
                    )
                } else {
                    scrubOverlay.clearBounds()
                }
                return
            }
            val series = focusedSeries ?: return
            val box = bounds()
            drawnBounds.set(box)
            if (box.height() < dp(96f) || box.width() < dp(96f)) { scrubOverlay.clearBounds(); return }
            val fm = labels.fontMetrics
            labels.textAlign = Paint.Align.LEFT
            canvas.drawText(metric.unit, dp(5f), dp(4f) - fm.ascent, labels)
            val rows = ((box.height() / (line + dp(8f))).toInt() + 1).coerceIn(2, 5)
            for (row in 0 until rows) {
                val fraction = row.toFloat() / (rows - 1)
                val py = box.bottom - box.height() * fraction
                canvas.drawLine(box.left, py, box.right, py, grid)
                val value = number(series.range.low + (series.range.high - series.range.low) * fraction)
                labels.getTextBounds(value, 0, value.length, textBounds)
                canvas.drawText(value, dp(5f) - minOf(0f, textBounds.left.toFloat()), py - (fm.ascent + fm.descent) / 2, labels)
            }
            val tickY = box.bottom + line / 2 + dp(4f) - fm.ascent
            val start = "0"; val end = seconds(projection.timeEndMs) + " s"
            labels.textAlign = Paint.Align.LEFT; canvas.drawText(start, box.left, tickY, labels)
            labels.textAlign = Paint.Align.RIGHT; canvas.drawText(end, box.right, tickY, labels)
            val middle = seconds(projection.timeEndMs / 2)
            if (box.width() / 2 - extent(middle) / 2 > maxOf(extent(start), extent(end)) + dp(8f)) {
                labels.textAlign = Paint.Align.CENTER; canvas.drawText(middle, box.centerX(), tickY, labels)
            }
            fun x(ms: Long) = box.left + box.width() * (ms.toDouble() / projection.timeEndMs).toFloat()
            fun y(value: Float) = box.bottom - box.height() * (value - series.range.low) / (series.range.high - series.range.low)
            canvas.save(); canvas.clipRect(box)
            val fallbackMarkers = comparisonData.firstStageMarkersMs.ifEmpty { comparisonData.secondStageMarkersMs }
            if (fallbackMarkers.isNotEmpty()) {
                val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = context.getColor(R.color.chart_label)
                    alpha = 140
                    strokeWidth = dp(1f)
                    pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
                }
                fallbackMarkers.forEach { ms ->
                    if (ms in 0L..projection.timeEndMs) {
                        val mx = x(ms)
                        canvas.drawLine(mx, box.top, mx, box.bottom, markerPaint)
                    }
                }
            }
            fun drawSegments(segments: List<List<ChartValue>>, second: Boolean) {
                stroke.color = context.getColor(R.color.chart_pressure)
                stroke.pathEffect = if (second) dash else null
                val breaks = if (second) projection.referenceNonBrewingBreakMs else projection.nonBrewingBreakMs
                val displaySegments = if (metric == ChartMetric.FLOW || metric == ChartMetric.WATER_FLOW) {
                    CurveDisplaySmoother.bridgeShortDisplayGaps(segments, breaks)
                } else {
                    segments
                }
                val isLever = metric == ChartMetric.LEVER_OPENING
                for (rawSegment in displaySegments) {
                    val segment = if (!isLever && rawSegment.size > 2) CurveDisplaySmoother.smoothStaticSegment(rawSegment, metric) else rawSegment
                    path.reset()
                    if (segment.isNotEmpty()) {
                        val first = segment.first()
                        path.moveTo(x(first.elapsedMs), y(first.value))
                        if (isLever || segment.size == 2) {
                            for (index in 1 until segment.size) {
                                val pt = segment[index]
                                path.lineTo(x(pt.elapsedMs), y(pt.value))
                            }
                        } else if (segment.size > 2) {
                            LiveChartGeometry.cubics(segment).forEach { cubic ->
                                path.cubicTo(
                                    x(cubic.control1.elapsedMs), y(cubic.control1.value),
                                    x(cubic.control2.elapsedMs), y(cubic.control2.value),
                                    x(cubic.end.elapsedMs), y(cubic.end.value),
                                )
                            }
                        }
                    }
                    canvas.drawPath(path, stroke)
                    if (segment.size == 1) {
                        val value = segment.single(); val px = x(value.elapsedMs); val py = y(value.value)
                        stroke.style = Paint.Style.FILL; stroke.pathEffect = null
                        if (second) canvas.drawRect(px - dp(3f), py - dp(3f), px + dp(3f), py + dp(3f), stroke)
                        else canvas.drawCircle(px, py, dp(3f), stroke)
                        stroke.style = Paint.Style.STROKE; stroke.pathEffect = if (second) dash else null
                    }
                }
            }
            drawSegments(series.current, false); drawSegments(series.reference, true)
            canvas.restore()
            val time = inspectedTimeMs
            if (time != null) {
                val snapshot = ChartScrubMath.buildComparisonSnapshot(series, time)
                scrubOverlay.drawComparison(
                    canvas = canvas,
                    plotBounds = box,
                    projection = projection,
                    series = series,
                    metric = metric,
                    snapshot = snapshot,
                    firstColor = firstColor,
                    secondColor = secondColor,
                    drawLine = true,
                )
            } else {
                scrubOverlay.clearBounds()
            }
        }
    }
    private fun dp(value: Float) = value * resources.displayMetrics.density
    private fun number(value: Float) = String.format(Locale.ROOT, "%.1f", value)
    private fun seconds(ms: Long) = String.format(Locale.ROOT, "%.1f", ms / 1000.0)
}
