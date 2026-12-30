package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Pure inspection math and tooltip geometry for inline chart scrubbing.
 * Only actual observations are reported; values are never interpolated across time or gaps.
 */
internal object ChartScrubMath {
    /** Matches ExtractionOverlayView's gap threshold so missing segments stay explicit. */
    const val MAX_COMPARISON_SNAP_GAP_MS = 1_500L
    /** Small endpoint alignment margin (~1 sample cadence) that never bridges a >1500 ms gap. */
    const val MAX_COMPARISON_EDGE_TOLERANCE_MS = 300L

    data class SingleCupEntry(
        val metric: ChartMetric,
        val value: Float?,
        val estimated: Boolean = false,
        val unit: String,
    )

    data class SingleCupSnapshot(
        val elapsedMs: Long,
        val entries: List<SingleCupEntry>,
    )

    data class ComparisonSnapshot(
        val targetMs: Long,
        val first: ChartValue?,
        val second: ChartValue?,
        val delta: Float?,
    )

    data class TooltipPlacement(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val columns: Int,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    fun timeForX(x: Float, plotLeft: Float, plotRight: Float, timeStartMs: Long, timeEndMs: Long): Long {
        val width = (plotRight - plotLeft).coerceAtLeast(1f)
        val span = (timeEndMs - timeStartMs).coerceAtLeast(1L)
        val fraction = ((x - plotLeft) / width).coerceIn(0f, 1f)
        return timeStartMs + (fraction.toDouble() * span).toLong()
    }

    fun xForTime(timeMs: Long, plotLeft: Float, plotRight: Float, timeStartMs: Long, timeEndMs: Long): Float {
        val span = (timeEndMs - timeStartMs).coerceAtLeast(1L)
        return plotLeft + (plotRight - plotLeft) * ((timeMs - timeStartMs).toDouble() / span).toFloat()
    }

    fun yForValue(value: Float, range: ChartRange, plotTop: Float, plotBottom: Float): Float {
        val span = (range.high - range.low).takeIf { it > 0f } ?: 1f
        return plotBottom - (plotBottom - plotTop) * ((value - range.low) / span)
    }

    fun buildSingleCupSnapshot(
        points: List<ShotPoint>,
        targetMs: Long,
        liveChart: Boolean,
        visibleMetrics: Set<ChartMetric>,
        pauseBaselineMs: Set<Long> = emptySet(),
        flowValues: List<Float?>? = null,
    ): SingleCupSnapshot? {
        val index = ChartInspection.nearestIndex(points, targetMs) ?: return null
        val point = points[index]
        val flow = if (liveChart) (flowValues ?: CupFlowProjection.values(points)).getOrNull(index) else null
        val raw = ChartInspection.values(point, liveFlow = liveChart, flow = flow, includeLiveWeight = liveChart)
        val entries = raw.entries
            .filter { !liveChart || it.key in visibleMetrics }
            .map { (metric, value) ->
                val paused = liveChart && metric == ChartMetric.PRESSURE && point.elapsedMs in pauseBaselineMs
                val unit = if (liveChart && metric == ChartMetric.WATER) "mL" else metric.unit
                val estimated = metric == ChartMetric.YIELD && point.beverageSource == BeverageWeightSource.ESTIMATED && value != null
                SingleCupEntry(metric, if (paused) null else value, estimated, unit)
            }
        return SingleCupSnapshot(point.elapsedMs, entries)
    }

    /** Snaps a scrub time to the nearest real sample time from either cup in a two-cup comparison. */
    fun snapComparisonTime(first: List<ShotPoint>, second: List<ShotPoint>, targetMs: Long): Long? {
        val firstTime = ChartInspection.nearestIndex(first, targetMs)?.let { first[it].elapsedMs }
        val secondTime = ChartInspection.nearestIndex(second, targetMs)?.let { second[it].elapsedMs }
        return when {
            firstTime == null -> secondTime
            secondTime == null -> firstTime
            abs(firstTime - targetMs) <= abs(secondTime - targetMs) -> firstTime
            else -> secondTime
        }
    }

    /**
     * Finds the nearest actual series value inside an observed continuous segment
     * (within [edgeToleranceMs] at segment endpoints so shorter cups and >1500 ms gaps stay explicit).
     */
    fun nearestSeriesValue(
        segments: List<List<ChartValue>>,
        targetMs: Long,
        maxGapMs: Long = MAX_COMPARISON_SNAP_GAP_MS,
        edgeToleranceMs: Long = MAX_COMPARISON_EDGE_TOLERANCE_MS,
    ): ChartValue? {
        val edge = edgeToleranceMs.coerceIn(0L, maxGapMs)
        var best: ChartValue? = null
        var bestDiff = Long.MAX_VALUE
        for (segment in segments) {
            if (segment.isEmpty()) continue
            val firstMs = segment.first().elapsedMs
            val lastMs = segment.last().elapsedMs
            if (targetMs < firstMs - edge || targetMs > lastMs + edge) continue
            val candidate = nearestInSegment(segment, targetMs) ?: continue
            val diff = abs(candidate.elapsedMs - targetMs)
            val limit = if (targetMs < firstMs || targetMs > lastMs) edge else maxGapMs
            if (diff <= limit && diff < bestDiff) {
                bestDiff = diff
                best = candidate
            }
        }
        return best
    }

    private fun nearestInSegment(segment: List<ChartValue>, targetMs: Long): ChartValue? {
        if (segment.isEmpty()) return null
        val found = segment.binarySearchBy(targetMs) { it.elapsedMs }
        if (found >= 0) return segment[found]
        val after = -found - 1
        if (after == 0) return segment.first()
        if (after == segment.size) return segment.last()
        val prev = segment[after - 1]
        val next = segment[after]
        return if (targetMs - prev.elapsedMs <= next.elapsedMs - targetMs) prev else next
    }

    fun buildComparisonSnapshot(
        series: MetricChartSeries?,
        targetMs: Long,
        maxGapMs: Long = MAX_COMPARISON_SNAP_GAP_MS,
    ): ComparisonSnapshot {
        val first = series?.let { nearestSeriesValue(it.current, targetMs, maxGapMs) }
        val second = series?.let { nearestSeriesValue(it.reference, targetMs, maxGapMs) }
        val delta = if (first != null && second != null) first.value - second.value else null
        return ComparisonSnapshot(targetMs, first, second, delta)
    }

    fun formatMetricValue(metric: ChartMetric, value: Float?, estimated: Boolean = false, unit: String = metric.unit): String {
        if (value == null) return "—"
        if (metric == ChartMetric.LEVER_OPENING) {
            return "${kotlin.math.round(value).toInt().coerceIn(0, 100)}%"
        }
        val prefix = if (estimated) "≈ " else ""
        val digits = if (metric == ChartMetric.WEIGHT || metric == ChartMetric.FLOW || metric == ChartMetric.TEMPERATURE) "%.2f" else "%.1f"
        return "$prefix${String.format(Locale.ROOT, digits, value)} $unit"
    }

    fun formatDelta(metric: ChartMetric, delta: Float): String {
        if (metric == ChartMetric.LEVER_OPENING) {
            val rounded = kotlin.math.round(delta).toInt()
            return if (rounded == 0) "0%" else String.format(Locale.ROOT, "%+d%%", rounded)
        }
        val twoDecimals = metric == ChartMetric.WEIGHT || metric == ChartMetric.FLOW || metric == ChartMetric.TEMPERATURE
        val halfStep = if (twoDecimals) 0.005f else 0.05f
        if (abs(delta) < halfStep) {
            val zero = if (twoDecimals) "0.00" else "0.0"
            return "$zero ${metric.unit}"
        }
        val digits = if (twoDecimals) "%+.2f" else "%+.1f"
        val formatted = String.format(Locale.ROOT, digits, delta)
        return "$formatted ${metric.unit}"
    }

    /** Allocates two-column tooltip widths proportionally to measured content rather than splitting 50/50. */
    fun splitTwoColumns(innerWidth: Float, leftMeasured: Float, rightMeasured: Float): Pair<Float, Float> {
        val safeInner = innerWidth.coerceAtLeast(2f)
        val safeLeft = leftMeasured.coerceAtLeast(0f)
        val safeRight = rightMeasured.coerceAtLeast(0f)
        val total = safeLeft + safeRight
        if (total <= 0f) {
            val half = safeInner / 2f
            return half to (safeInner - half)
        }
        val leftWidth = if (total <= safeInner) {
            safeLeft + (safeInner - total) / 2f
        } else {
            (safeInner * (safeLeft / total)).coerceIn(1f, safeInner - 1f)
        }
        return leftWidth to (safeInner - leftWidth).coerceAtLeast(1f)
    }

    fun formatSeconds(ms: Long): String = String.format(Locale.ROOT, "%.1f s", ms / 1000.0)

    /**
     * Places the tooltip on the side opposite to the crosshair within [plotLeft..plotRight],
     * falling back to a 2-column grid when vertical height is tight (e.g. compact landscape or large font).
     */
    fun placeTooltip(
        crosshairX: Float,
        plotLeft: Float,
        plotTop: Float,
        plotRight: Float,
        plotBottom: Float,
        singleColWidth: Float,
        singleColHeight: Float,
        twoColWidth: Float,
        twoColHeight: Float,
        margin: Float,
        gapFromLine: Float,
    ): TooltipPlacement {
        val availableWidth = (plotRight - plotLeft - margin * 2f).coerceAtLeast(1f)
        val availableHeight = (plotBottom - plotTop - margin * 2f).coerceAtLeast(1f)
        val useTwoCol = singleColHeight > availableHeight && twoColHeight < singleColHeight && twoColWidth <= availableWidth
        val cardWidth = (if (useTwoCol) twoColWidth else singleColWidth).coerceAtMost(availableWidth)
        val cardHeight = (if (useTwoCol) twoColHeight else singleColHeight).coerceAtMost(availableHeight)
        val preferRight = crosshairX < (plotLeft + plotRight) / 2f
        val rightX = crosshairX + gapFromLine
        val leftX = crosshairX - gapFromLine - cardWidth
        val rawLeft = when {
            preferRight && rightX + cardWidth <= plotRight - margin -> rightX
            !preferRight && leftX >= plotLeft + margin -> leftX
            rightX + cardWidth <= plotRight - margin -> rightX
            leftX >= plotLeft + margin -> leftX
            else -> ((plotLeft + plotRight) - cardWidth) / 2f
        }
        val clampedLeft = rawLeft.coerceIn(plotLeft + margin, (plotRight - margin - cardWidth).coerceAtLeast(plotLeft + margin))
        val clampedTop = (plotTop + margin).coerceAtMost((plotBottom - margin - cardHeight).coerceAtLeast(plotTop + margin))
        return TooltipPlacement(clampedLeft, clampedTop, clampedLeft + cardWidth, clampedTop + cardHeight, if (useTwoCol) 2 else 1)
    }
}

/**
 * Shared canvas overlay that draws inline crosshair dots and a high-contrast floating readout card.
 * Respects app font scaling ([AppTextUnits]) and dark/light/wallpaper palettes.
 */
internal class ChartScrubOverlay(
    private val context: Context,
    private val visual: ExtractionHistoryVisualStyle? = null,
) {
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    private val dark: Boolean
        get() = visual?.isDark ?: (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)

    private val inkColor: Int
        get() = visual?.palette?.ink ?: context.getColor(R.color.mobile_text)

    private val mutedColor: Int
        get() = visual?.palette?.muted ?: context.getColor(R.color.chart_label)

    private val surfaceColor: Int
        get() = visual?.palette?.surface ?: context.getColor(R.color.mobile_surface)

    private val borderColor: Int
        get() = visual?.palette?.border ?: context.getColor(R.color.mobile_border)

    private val dotHaloColor: Int
        get() = visual?.livePlotCanvas ?: surfaceColor

    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TaskTypography.face(context, 700)
        textSize = AppTextUnits.pixels(context.resources, 12.5f)
        fontFeatureSettings = "tnum"
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TaskTypography.face(context, 400)
        textSize = AppTextUnits.pixels(context.resources, 12f)
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TaskTypography.face(context, 500)
        textSize = AppTextUnits.pixels(context.resources, 12f)
        fontFeatureSettings = "tnum"
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
    }
    private val crosshairDash = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
    private val headerFm = Paint.FontMetrics()
    private val valueFm = Paint.FontMetrics()
    private val labelFm = Paint.FontMetrics()

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f).coerceAtLeast(1f)
    }
    private val closePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        strokeCap = Paint.Cap.ROUND
    }

    val lastTooltipRect = RectF()

    data class TooltipRow(
        val label: String,
        val value: String,
        val swatchColor: Int?,
        val squareSwatch: Boolean = false,
    )

    fun clearBounds() {
        lastTooltipRect.setEmpty()
    }

    fun drawSingleCup(
        canvas: Canvas,
        plotBounds: RectF,
        topObstructionBottom: Float,
        data: FourMetricChartData,
        snapshot: ChartScrubMath.SingleCupSnapshot,
        metricName: (ChartMetric) -> String,
        metricColor: (ChartMetric) -> Int,
        drawLine: Boolean = true,
    ) {
        lastTooltipRect.setEmpty()
        if (plotBounds.isEmpty || plotBounds.width() < dp(48f) || plotBounds.height() < dp(36f)) return
        val x = ChartScrubMath.xForTime(snapshot.elapsedMs, plotBounds.left, plotBounds.right, data.timeStartMs, data.timeEndMs)
        if (x < plotBounds.left - dp(2f) || x > plotBounds.right + dp(2f)) return
        val clampedX = x.coerceIn(plotBounds.left, plotBounds.right)

        canvas.save()
        canvas.clipRect(plotBounds)

        if (drawLine) drawCrosshairLine(canvas, clampedX, plotBounds.top, plotBounds.bottom)

        // Highlight dots at each visible curve's real sample value
        val seriesByMetric = data.series.associateBy { it.metric }
        dotHaloPaint.color = dotHaloColor
        for (entry in snapshot.entries) {
            val value = entry.value ?: continue
            val series = seriesByMetric[entry.metric] ?: continue
            val y = ChartScrubMath.yForValue(value, series.range, plotBounds.top, plotBounds.bottom)
            if (y < plotBounds.top - dp(4f) || y > plotBounds.bottom + dp(4f)) continue
            val clampedY = y.coerceIn(plotBounds.top, plotBounds.bottom)
            canvas.drawCircle(clampedX, clampedY, dp(4.5f), dotHaloPaint)
            dotPaint.color = metricColor(entry.metric)
            canvas.drawCircle(clampedX, clampedY, dp(2.9f), dotPaint)
        }

        val rows = snapshot.entries.map { entry ->
            TooltipRow(
                label = metricName(entry.metric),
                value = ChartScrubMath.formatMetricValue(entry.metric, entry.value, entry.estimated, entry.unit),
                swatchColor = metricColor(entry.metric),
            )
        }
        val safeTop = maxOf(plotBounds.top, topObstructionBottom)
        drawTooltipCard(
            canvas = canvas,
            crosshairX = clampedX,
            plotLeft = plotBounds.left,
            plotTop = safeTop,
            plotRight = plotBounds.right,
            plotBottom = plotBounds.bottom,
            title = ChartScrubMath.formatSeconds(snapshot.elapsedMs),
            rows = rows,
        )
        canvas.restore()
    }

    fun drawComparison(
        canvas: Canvas,
        plotBounds: RectF,
        projection: FourMetricChartData,
        series: MetricChartSeries?,
        metric: ChartMetric,
        snapshot: ChartScrubMath.ComparisonSnapshot,
        firstColor: Int,
        secondColor: Int,
        drawLine: Boolean = true,
    ) {
        lastTooltipRect.setEmpty()
        if (plotBounds.isEmpty || plotBounds.width() < dp(48f) || plotBounds.height() < dp(36f)) return
        val x = ChartScrubMath.xForTime(snapshot.targetMs, plotBounds.left, plotBounds.right, projection.timeStartMs, projection.timeEndMs)
        if (x < plotBounds.left - dp(2f) || x > plotBounds.right + dp(2f)) return
        val clampedX = x.coerceIn(plotBounds.left, plotBounds.right)

        canvas.save()
        canvas.clipRect(plotBounds)

        if (drawLine) drawCrosshairLine(canvas, clampedX, plotBounds.top, plotBounds.bottom)

        if (series != null) {
            dotHaloPaint.color = dotHaloColor
            snapshot.first?.let { sample ->
                val sx = ChartScrubMath.xForTime(sample.elapsedMs, plotBounds.left, plotBounds.right, projection.timeStartMs, projection.timeEndMs)
                    .coerceIn(plotBounds.left, plotBounds.right)
                val sy = ChartScrubMath.yForValue(sample.value, series.range, plotBounds.top, plotBounds.bottom)
                    .coerceIn(plotBounds.top, plotBounds.bottom)
                canvas.drawCircle(sx, sy, dp(4.5f), dotHaloPaint)
                dotPaint.color = firstColor
                canvas.drawCircle(sx, sy, dp(2.9f), dotPaint)
            }
            snapshot.second?.let { sample ->
                val sx = ChartScrubMath.xForTime(sample.elapsedMs, plotBounds.left, plotBounds.right, projection.timeStartMs, projection.timeEndMs)
                    .coerceIn(plotBounds.left, plotBounds.right)
                val sy = ChartScrubMath.yForValue(sample.value, series.range, plotBounds.top, plotBounds.bottom)
                    .coerceIn(plotBounds.top, plotBounds.bottom)
                val outer = dp(4.2f)
                val inner = dp(2.8f)
                canvas.drawRect(sx - outer, sy - outer, sx + outer, sy + outer, dotHaloPaint)
                dotPaint.color = secondColor
                canvas.drawRect(sx - inner, sy - inner, sx + inner, sy + inner, dotPaint)
            }
        }

        val rows = buildList {
            add(TooltipRow(
                label = "A",
                value = ChartScrubMath.formatMetricValue(metric, snapshot.first?.value, snapshot.first?.estimated == true),
                swatchColor = firstColor,
                squareSwatch = false,
            ))
            add(TooltipRow(
                label = "B",
                value = ChartScrubMath.formatMetricValue(metric, snapshot.second?.value, snapshot.second?.estimated == true),
                swatchColor = secondColor,
                squareSwatch = true,
            ))
            snapshot.delta?.let { delta ->
                add(TooltipRow(
                    label = "Δ",
                    value = ChartScrubMath.formatDelta(metric, delta),
                    swatchColor = null,
                ))
            }
        }
        drawTooltipCard(
            canvas = canvas,
            crosshairX = clampedX,
            plotLeft = plotBounds.left,
            plotTop = plotBounds.top,
            plotRight = plotBounds.right,
            plotBottom = plotBounds.bottom,
            title = ChartScrubMath.formatSeconds(snapshot.targetMs),
            rows = rows,
        )
        canvas.restore()
    }

    private fun drawCrosshairLine(canvas: Canvas, x: Float, top: Float, bottom: Float) {
        val base = inkColor
        linePaint.color = (base and 0x00FFFFFF) or (if (dark) 0x8C000000.toInt() else 0x73000000)
        linePaint.pathEffect = crosshairDash
        canvas.drawLine(x, top, x, bottom, linePaint)
        linePaint.pathEffect = null
    }

    private fun drawTooltipCard(
        canvas: Canvas,
        crosshairX: Float,
        plotLeft: Float,
        plotTop: Float,
        plotRight: Float,
        plotBottom: Float,
        title: String,
        rows: List<TooltipRow>,
    ) {
        if (rows.isEmpty()) return
        headerPaint.textSize = AppTextUnits.pixels(context.resources, 12.5f)
        labelPaint.textSize = AppTextUnits.pixels(context.resources, 11.5f)
        valuePaint.textSize = AppTextUnits.pixels(context.resources, 11.5f)

        val padH = dp(9f)
        val padV = dp(7f)
        val swatchSlot = dp(11f)
        val labelGap = dp(10f)
        val colGap = dp(10f)
        val rowGap = dp(3f)
        val headerGap = dp(5f)
        val closeSize = dp(8f)

        headerPaint.getFontMetrics(headerFm)
        val headerHeight = headerFm.descent - headerFm.ascent
        valuePaint.getFontMetrics(valueFm)
        labelPaint.getFontMetrics(labelFm)
        val rowHeight = maxOf(valueFm.descent - valueFm.ascent, labelFm.descent - labelFm.ascent)

        val rowWidths = rows.map { row ->
            val leading = if (row.swatchColor != null) swatchSlot else 0f
            leading + labelPaint.measureText(row.label) + labelGap + valuePaint.measureText(row.value)
        }
        val titleWidth = headerPaint.measureText(title) + dp(12f) + closeSize

        val singleContentW = maxOf(titleWidth, rowWidths.maxOrNull() ?: 0f)
        val singleW = padH * 2f + singleContentW
        val singleH = padV * 2f + headerHeight + headerGap + rows.size * rowHeight + (rows.size - 1).coerceAtLeast(0) * rowGap

        val twoColCount = ceil(rows.size / 2.0).toInt().coerceAtLeast(1)
        val leftColMax = rows.filterIndexed { i, _ -> i % 2 == 0 }.maxOfOrNull { row ->
            (if (row.swatchColor != null) swatchSlot else 0f) + labelPaint.measureText(row.label) + labelGap + valuePaint.measureText(row.value)
        } ?: 0f
        val rightColMax = rows.filterIndexed { i, _ -> i % 2 == 1 }.maxOfOrNull { row ->
            (if (row.swatchColor != null) swatchSlot else 0f) + labelPaint.measureText(row.label) + labelGap + valuePaint.measureText(row.value)
        } ?: 0f
        val twoColContentW = maxOf(titleWidth, leftColMax + colGap + rightColMax)
        val twoW = padH * 2f + twoColContentW
        val twoH = padV * 2f + headerHeight + headerGap + twoColCount * rowHeight + (twoColCount - 1).coerceAtLeast(0) * rowGap

        val placement = ChartScrubMath.placeTooltip(
            crosshairX = crosshairX,
            plotLeft = plotLeft,
            plotTop = plotTop,
            plotRight = plotRight,
            plotBottom = plotBottom,
            singleColWidth = singleW,
            singleColHeight = singleH,
            twoColWidth = twoW,
            twoColHeight = twoH,
            margin = dp(6f),
            gapFromLine = dp(8f),
        )
        lastTooltipRect.set(placement.left, placement.top, placement.right, placement.bottom)

        val radius = dp(10f)
        cardFillPaint.color = (surfaceColor and 0x00FFFFFF) or (if (dark) 0xEC000000.toInt() else 0xF2000000.toInt())
        cardBorderPaint.color = (borderColor and 0x00FFFFFF) or (if (dark) 0xCC000000.toInt() else 0xB3000000.toInt())
        canvas.drawRoundRect(lastTooltipRect, radius, radius, cardFillPaint)
        canvas.drawRoundRect(lastTooltipRect, radius, radius, cardBorderPaint)

        canvas.save()
        canvas.clipRect(lastTooltipRect)

        // Header row: timestamp + subtle '×' dismiss cue
        val headerBaseline = placement.top + padV - headerFm.ascent
        headerPaint.color = inkColor
        headerPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(title, placement.left + padH, headerBaseline, headerPaint)

        val cx = placement.right - padH - closeSize / 2f
        val cy = placement.top + padV + headerHeight / 2f
        val halfClose = closeSize * 0.42f
        closePaint.color = mutedColor
        canvas.drawLine(cx - halfClose, cy - halfClose, cx + halfClose, cy + halfClose, closePaint)
        canvas.drawLine(cx + halfClose, cy - halfClose, cx - halfClose, cy + halfClose, closePaint)

        // Divider hairline under timestamp
        val dividerY = placement.top + padV + headerHeight + headerGap * 0.45f
        linePaint.color = (borderColor and 0x00FFFFFF) or 0x66000000
        linePaint.strokeWidth = dp(0.75f).coerceAtLeast(1f)
        canvas.drawLine(placement.left + padH, dividerY, placement.right - padH, dividerY, linePaint)
        linePaint.strokeWidth = dp(1.25f)

        val bodyTop = placement.top + padV + headerHeight + headerGap
        if (placement.columns == 1) {
            rows.forEachIndexed { index, row ->
                val yTop = bodyTop + index * (rowHeight + rowGap)
                drawRow(
                    canvas = canvas,
                    row = row,
                    xLeft = placement.left + padH,
                    xRight = placement.right - padH,
                    yTop = yTop,
                    rowHeight = rowHeight,
                    rowFm = valueFm,
                    swatchSlot = swatchSlot,
                )
            }
        } else {
            val (leftWidth, rightWidth) = ChartScrubMath.splitTwoColumns(
                innerWidth = placement.width - padH * 2f - colGap,
                leftMeasured = leftColMax,
                rightMeasured = rightColMax,
            )
            rows.forEachIndexed { index, row ->
                val col = index % 2
                val r = index / 2
                val xLeft = if (col == 0) placement.left + padH else placement.left + padH + leftWidth + colGap
                val xRight = xLeft + if (col == 0) leftWidth else rightWidth
                val yTop = bodyTop + r * (rowHeight + rowGap)
                drawRow(
                    canvas = canvas,
                    row = row,
                    xLeft = xLeft,
                    xRight = xRight,
                    yTop = yTop,
                    rowHeight = rowHeight,
                    rowFm = valueFm,
                    swatchSlot = swatchSlot,
                )
            }
        }
        canvas.restore()
    }

    private fun drawRow(
        canvas: Canvas,
        row: TooltipRow,
        xLeft: Float,
        xRight: Float,
        yTop: Float,
        rowHeight: Float,
        rowFm: Paint.FontMetrics,
        swatchSlot: Float,
    ) {
        val baseline = yTop - rowFm.ascent
        val centerY = yTop + rowHeight / 2f
        var labelStart = xLeft
        if (row.swatchColor != null) {
            dotPaint.color = row.swatchColor
            val cx = xLeft + dp(3.5f)
            if (row.squareSwatch) {
                val half = dp(2.7f)
                canvas.drawRect(cx - half, centerY - half, cx + half, centerY + half, dotPaint)
            } else {
                canvas.drawCircle(cx, centerY, dp(3f), dotPaint)
            }
            labelStart += swatchSlot
        }
        labelPaint.color = mutedColor
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(row.label, labelStart, baseline, labelPaint)

        valuePaint.color = if (row.value == "—") mutedColor else inkColor
        valuePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(row.value, xRight, baseline, valuePaint)
    }
}
