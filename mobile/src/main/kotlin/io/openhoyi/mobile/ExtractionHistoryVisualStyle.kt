package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.widget.Button
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure-ARGB chart stroke/grid tokens decoupled from outer plot frames so primary axes stay
 * fully opaque and meet contrast floors across Studio/Classic and light/dark themes.
 */
internal data class ChartThemeTokens(
    val livePlotCanvas: Int,
    val livePlotFrame: Int,
    val liveAxisStroke: Int,
    val liveGridMajor: Int,
    val liveGridMinor: Int,
    val embeddedChartSurface: Int,
    val embeddedAxisStroke: Int,
    val embeddedGridMajor: Int,
    val embeddedGridMinor: Int,
    val auxSurface: Int,
    val auxAxisStroke: Int,
    val auxGridMajor: Int,
    val auxGridMinor: Int,
    val secondaryTickAlpha: Int,
    val secondaryCaptionAlpha: Int,
    val primaryTickAlpha: Int,
) {
    companion object {
        private fun argb(value: Long): Int = value.toInt()

        fun resolve(studio: Boolean, dark: Boolean): ChartThemeTokens = when {
            studio && dark -> ChartThemeTokens(
                livePlotCanvas = argb(0xFF000000),
                livePlotFrame = 0, // Transparent: Studio keeps frameless outer plot aesthetic.
                liveAxisStroke = argb(0xFF62626C),      // 3.48:1 on #000000
                liveGridMajor = argb(0xFF2E2E34),       // 1.56:1 on #000000 (vertical time grid)
                liveGridMinor = argb(0xFF26262B),       // 1.39:1 on #000000 (Studio horizontal major reference ticks)
                embeddedChartSurface = argb(0xFF000000),
                embeddedAxisStroke = argb(0xFF9A9AA0),  // 7.50:1 on #000000
                embeddedGridMajor = argb(0xFF34343B),   // 1.70:1 on #000000, 1.46:1 on #161618
                embeddedGridMinor = argb(0xFF2C2C32),   // 1.51:1 on #000000, 1.30:1 on #161618
                auxSurface = argb(0xFF161618),
                auxAxisStroke = argb(0xFF686872),       // 3.28:1 on #161618
                auxGridMajor = argb(0xFF3A3A42),        // 1.60:1 on #161618
                auxGridMinor = argb(0xFF303037),        // 1.38:1 on #161618
                secondaryTickAlpha = 204,               // >= 4.51:1 on #000000 for all live metrics
                secondaryCaptionAlpha = 220,
                primaryTickAlpha = 240,
            )
            studio && !dark -> ChartThemeTokens(
                livePlotCanvas = argb(0xFFF2F2EF),
                livePlotFrame = 0,
                liveAxisStroke = argb(0xFF8A8A8E),      // 3.07:1 on #F2F2EF
                liveGridMajor = argb(0xFFD0D0CA),       // 1.38:1 on #F2F2EF
                liveGridMinor = argb(0xFFD5D5CE),       // 1.31:1 on #F2F2EF
                embeddedChartSurface = argb(0xFFF2F2EF),
                embeddedAxisStroke = argb(0xFF66666B),  // 5.09:1 on #F2F2EF
                embeddedGridMajor = argb(0xFFD0D0CA),   // 1.38:1 on #F2F2EF, 1.53:1 on #FFFFFF
                embeddedGridMinor = argb(0xFFDADAD4),   // 1.26:1 on #F2F2EF, 1.40:1 on #FFFFFF
                auxSurface = argb(0xFFFFFFFF),
                auxAxisStroke = argb(0xFF8A8A8E),       // 3.44:1 on #FFFFFF
                auxGridMajor = argb(0xFFD8D8D2),        // 1.43:1 on #FFFFFF
                auxGridMinor = argb(0xFFE4E4E0),        // 1.27:1 on #FFFFFF
                secondaryTickAlpha = 210,
                secondaryCaptionAlpha = 225,
                primaryTickAlpha = 240,
            )
            !studio && dark -> ChartThemeTokens(
                livePlotCanvas = argb(0xFF141D1F),
                livePlotFrame = argb(0xFF2F3F41),
                liveAxisStroke = argb(0xFF5D7577),      // 3.49:1 on #141D1F
                liveGridMajor = argb(0xFF2E3D3F),       // 1.51:1 on #141D1F
                liveGridMinor = argb(0xFF222E30),       // 1.23:1 on #141D1F
                embeddedChartSurface = argb(0xFF182223),
                embeddedAxisStroke = argb(0xFFA9B9B8),  // 7.99:1 on #182223
                embeddedGridMajor = argb(0xFF3B4B4C),   // 1.78:1 on #182223, 1.71:1 on #1B2526
                embeddedGridMinor = argb(0xFF283537),   // 1.31:1 on #182223, 1.25:1 on #1B2526
                auxSurface = argb(0xFF1B2526),
                auxAxisStroke = argb(0xFF5D7577),       // 3.19:1 on #1B2526
                auxGridMajor = argb(0xFF3B4B4C),        // 1.71:1 on #1B2526
                auxGridMinor = argb(0xFF2D3B3C),        // 1.35:1 on #1B2526
                secondaryTickAlpha = 185,
                secondaryCaptionAlpha = 220,
                primaryTickAlpha = 255,
            )
            else -> ChartThemeTokens(
                livePlotCanvas = argb(0xFFFCFDFF),
                livePlotFrame = argb(0xFFEAEEF4),
                liveAxisStroke = argb(0xFF7F92A0),      // 3.16:1 on #FCFDFF
                liveGridMajor = argb(0xFFD6DFE5),       // 1.33:1 on #FCFDFF
                liveGridMinor = argb(0xFFE8EEF2),       // 1.15:1 on #FCFDFF
                embeddedChartSurface = argb(0xFFFDFEFD),
                embeddedAxisStroke = argb(0xFF657183),  // 4.90:1 on #FDFEFD
                embeddedGridMajor = argb(0xFFD6DFE5),   // 1.32:1 on #FDFEFD, 1.35:1 on #FFFFFF
                embeddedGridMinor = argb(0xFFE8EEF2),   // 1.15:1 on #FDFEFD, 1.16:1 on #FFFFFF
                auxSurface = argb(0xFFFFFFFF),
                auxAxisStroke = argb(0xFF7F92A0),       // 3.22:1 on #FFFFFF
                auxGridMajor = argb(0xFFD6DFE5),        // 1.35:1 on #FFFFFF
                auxGridMinor = argb(0xFFE5EBF0),        // 1.20:1 on #FFFFFF
                secondaryTickAlpha = 185,
                secondaryCaptionAlpha = 220,
                primaryTickAlpha = 255,
            )
        }

        fun liveMetricColor(metric: ChartMetric, studio: Boolean, dark: Boolean): Int = argb(
            if (studio) {
                if (dark) when (metric) {
                    ChartMetric.PRESSURE -> 0xFF5B8FF9
                    ChartMetric.WATER -> 0xFF9BA6BD
                    ChartMetric.WEIGHT, ChartMetric.YIELD -> 0xFFD98A56
                    ChartMetric.FLOW -> 0xFF8CC2A0
                    ChartMetric.WATER_FLOW -> 0xFF4AC3D4
                    ChartMetric.TEMPERATURE -> 0xFFE5B97B
                    ChartMetric.LEVER_OPENING -> 0xFFEEEEF4
                } else when (metric) {
                    ChartMetric.PRESSURE -> 0xFF2B62D6
                    ChartMetric.WATER -> 0xFF3C4A63
                    ChartMetric.WEIGHT, ChartMetric.YIELD -> 0xFFB8652F
                    ChartMetric.FLOW -> 0xFF2F8057
                    ChartMetric.WATER_FLOW -> 0xFF00758F
                    ChartMetric.TEMPERATURE -> 0xFFA66E1B
                    ChartMetric.LEVER_OPENING -> 0xFF1C1C21
                }
            } else {
                if (dark) when (metric) {
                    ChartMetric.PRESSURE -> 0xFF6EA8FF
                    ChartMetric.WATER -> 0xFFA89BFF
                    ChartMetric.WEIGHT, ChartMetric.YIELD -> 0xFFF485B1
                    ChartMetric.FLOW -> 0xFF4CD8A7
                    ChartMetric.WATER_FLOW -> 0xFF33C9E8
                    ChartMetric.TEMPERATURE -> 0xFFF6B655
                    ChartMetric.LEVER_OPENING -> 0xFFEEEEF4
                } else when (metric) {
                    ChartMetric.PRESSURE -> 0xFF1F6FD6
                    ChartMetric.WATER -> 0xFF6D5BD0
                    ChartMetric.WEIGHT, ChartMetric.YIELD -> 0xFFB83B6E
                    ChartMetric.FLOW -> 0xFF0D9468
                    ChartMetric.WATER_FLOW -> 0xFF007796
                    ChartMetric.TEMPERATURE -> 0xFFD97706
                    ChartMetric.LEVER_OPENING -> 0xFF1C1C21
                }
            }
        )
    }
}

/** M5-only visual input. No state, sampling or projection is changed here. */
internal class ExtractionHistoryVisualStyle(val context: Context) {
    val palette = TaskProductVisualStyle(context)
    val embeddedChartSurface = if (palette.studio) palette.page
        else androidx.core.graphics.ColorUtils.blendARGB(palette.page, palette.surface, .72f)
    // A contrasting dash remains visible over A's metric ink when both samples coincide.
    val comparisonReferenceInk = palette.ink
    val focus = TaskProductVisualStyle.Type(48, 700, 72)
    val focusUnit = TaskProductVisualStyle.Type(22, 400, 34)
    private val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val isDark: Boolean get() = dark
    val chartTokens = ChartThemeTokens.resolve(palette.studio, dark)
    private fun pick(light: String, night: String) = android.graphics.Color.parseColor(if (dark) night else light)
    val water = if (palette.studio) pick("#3C4A63", "#9BA6BD") else pick("#007E89", "#66CAD3")
    val weight = if (palette.studio) pick("#2F8057", "#8CC2A0") else pick("#00685F", "#83D6B9")
    val temperature = if (palette.studio) pick("#A66E1B", "#E5B97B") else pick("#A46500", "#F2C16D")
    val warningSurface = pick("#FFF5E8", "#382F22")
    val warningBorder = pick("#D7B782", "#A78B52")
    val warningInk = pick("#795119", "#EACB87")
    val liveSeparator = if (palette.studio) palette.border else pick("#DFE5E1", "#3B4B4C")
    val liveStart = if (palette.studio) palette.primary else AppPalette(context).liveStart
    val stop = android.graphics.Color.parseColor("#B5302D")
    fun metric(metric: ChartMetric) = when (metric) {
        ChartMetric.PRESSURE -> palette.pressure
        ChartMetric.WATER -> water
        ChartMetric.WEIGHT, ChartMetric.FLOW -> weight
        ChartMetric.WATER_FLOW -> liveMetric(ChartMetric.WATER_FLOW)
        ChartMetric.YIELD -> if (palette.studio) pick("#B8652F", "#D98A56") else pick("#C33F78", "#FF8DB9")
        ChartMetric.TEMPERATURE -> temperature
        ChartMetric.LEVER_OPENING -> liveMetric(ChartMetric.LEVER_OPENING)
    }
    /** Harmonious, hue-distinct live five-line palette; History keeps its established metric colors. */
    fun liveMetric(metric: ChartMetric) = ChartThemeTokens.liveMetricColor(metric, palette.studio, dark)
    val livePlotCanvas = chartTokens.livePlotCanvas
    val livePlotFrame = chartTokens.livePlotFrame
    val liveAxisStroke = chartTokens.liveAxisStroke
    val liveGridMajor = chartTokens.liveGridMajor
    val liveGridMinor = chartTokens.liveGridMinor
    val embeddedGridMajor = chartTokens.embeddedGridMajor
    val embeddedGridMinor = chartTokens.embeddedGridMinor
    val liveStageChipFill = if (palette.studio) palette.surface else pick("#F2F5F9", "#233033")
    val liveStageChipStroke = if (palette.studio) palette.border else pick("#DCE3EC", "#3A4B4E")
    val liveProtectedFill = if (palette.studio) palette.surface else pick("#EFF2F6", "#232F32")
    val liveProtectedBorder = if (palette.studio) palette.border else pick("#CFD7E2", "#3D4E51")
    val liveProtectedInk = if (palette.studio) palette.muted else pick("#5A6879", "#9FB0AF")
    val livePreheatingFill = pick("#FFF6E8", "#2A2013")
    val livePreheatingBorder = pick("#E8BA73", "#7A5626")
    val livePreheatingInk = pick("#8F4D06", "#FACB7A")
    val livePreheatingProgress = pick("#E58517", "#F5A63A")
    val liveCoolingFill = pick("#EEF5FF", "#162638")
    val liveCoolingBorder = pick("#97BFE9", "#345C88")
    val liveCoolingInk = pick("#185296", "#8DC3FF")
    val liveCoolingProgress = pick("#2574DB", "#6EA8FF")
    val liveHeaderChipFill = if (palette.studio) palette.surface else pick("#F5F7FA", "#222E30")
    val liveHeaderChipBorder = if (palette.studio) palette.border else pick("#DDE4ED", "#394A4D")
    fun choiceAdapter(activity: ThemedActivity, labels: List<String>) = object : android.widget.ArrayAdapter<String>(activity, android.R.layout.simple_spinner_dropdown_item, labels) {
        private fun present(view: android.view.View, selected: Boolean) = (view as android.widget.TextView).apply {
            palette.apply(this, TaskProductVisualStyle.body)
            setSingleLine(false); maxLines = Int.MAX_VALUE
            ellipsize = null
            minHeight = palette.dp(52); minimumHeight = palette.dp(52)
            layoutParams = (layoutParams ?: android.view.ViewGroup.LayoutParams(-1, -2)).apply { height = -2 }
            setPadding(palette.dp(12), palette.dp(8), palette.dp(12), palette.dp(8))
            setBackgroundColor(palette.surface); contentDescription = text
            if (selected) tag = "full-text-details"
        }
        override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup) = present(super.getView(position, convertView, parent), true)
        override fun getDropDownView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup) = present(super.getDropDownView(position, convertView, parent), false)
    }
    fun stopButton(button: Button) {
        palette.button(button, primary = true)
        button.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(palette.onDisabled, android.graphics.Color.WHITE)))
        button.background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), palette.shape(palette.disabled))
                addState(intArrayOf(), palette.shape(stop))
            }, palette.shape(android.graphics.Color.WHITE))
    }
}

/** Independent M5 Paint and actual-draw evidence; consumes the existing validated projection only. */
internal class ProductHistoryChartRenderer(private val context: Context, private val style: ExtractionHistoryVisualStyle,
    private val liveMode: Boolean = false, private val standaloneAxes: Boolean = false,
    private val embeddedHistory: Boolean = false, private val compactLiveAxes: Boolean = false,
) {
    private val axisLabelSp get() = if (compactLiveAxes && liveMode) 12 else 14
    private val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TaskTypography.face(context, 400); textSize = this@ProductHistoryChartRenderer.style.palette.sp(axisLabelSp); isFakeBoldText = false
        letterSpacingCompat()
    }
    private fun Paint.letterSpacingCompat() { textScaleX = 1f; textSkewX = 0f }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (liveMode) this@ProductHistoryChartRenderer.style.liveGridMajor
            else this@ProductHistoryChartRenderer.style.embeddedGridMajor
        strokeWidth = dp(if (liveMode) 0.75f else 1f)
        strokeCap = Paint.Cap.BUTT
    }
    /** Half-step grid in Classic; restrained major horizontal reference hairlines in Studio. */
    private val minorGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (liveMode) this@ProductHistoryChartRenderer.style.liveGridMinor
            else this@ProductHistoryChartRenderer.style.embeddedGridMinor
        strokeWidth = dp(if (this@ProductHistoryChartRenderer.style.palette.studio) 0.75f else 0.5f)
        strokeCap = Paint.Cap.BUTT
    }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (liveMode) this@ProductHistoryChartRenderer.style.liveAxisStroke
            else this@ProductHistoryChartRenderer.style.palette.muted
        strokeWidth = dp(1f); strokeCap = Paint.Cap.BUTT
    }
    private val inspectionLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
        strokeCap = Paint.Cap.BUTT
        color = (this@ProductHistoryChartRenderer.style.palette.ink and 0x00FFFFFF) or
            (if (this@ProductHistoryChartRenderer.style.isDark) 0x8C000000.toInt() else 0x73000000)
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
    }
    private val plotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = this@ProductHistoryChartRenderer.style.livePlotCanvas
    }
    private val plotFrame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = this@ProductHistoryChartRenderer.style.livePlotFrame
        strokeWidth = dp(1f)
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Rect()
    var evidence = JSONArray()
        private set
    val lastStageRailRect = RectF()
    val lastInteractiveRecipeRect = RectF()
    private fun dp(value: Float) = value * context.resources.displayMetrics.density
    private val line get() = labels.fontMetrics.descent - labels.fontMetrics.ascent
    fun minimumAxisHeight(width: Int, data: FourMetricChartData, focused: ChartMetric) =
        kotlin.math.ceil(if (liveMode) line * 4.5f + dp(32f) + liveCaptionExtra(width, data, focused)
            else line * 5 + dp(48f)).toInt()
    private val embeddedAxisTop get() = line * 1.5f + dp(4f)
    private val embeddedAxisBottom get() = line * 1.4f + dp(6f)
    fun minimumEmbeddedHistoryHeight() = kotlin.math.ceil(dp(96f) + embeddedAxisTop + embeddedAxisBottom).toInt()
    fun minimumComparisonHeight(plotMinimumDp: Float = 96f) = kotlin.math.ceil(dp(plotMinimumDp) + line * 3 + dp(24f)).toInt()
    fun minimumHeightForPlot(plotMinimumDp: Float) = HistoryPlotBudget.minimumHeight(line,
        context.resources.displayMetrics.density, liveMode, plotMinimumDp)
    val plotRendererMode get() = if (liveMode) "LIVE" else "HISTORICAL"
    private fun number(value: Float) = String.format(Locale.ROOT, "%.1f", value)
    private fun axisNumber(value: Float) = if (value == value.toLong().toFloat()) value.toLong().toString() else number(value)
    private fun seconds(value: Long) = String.format(Locale.ROOT, "%.1f", value / 1000.0)
    private fun timeSeconds(value: Long) = if (value % 1000L == 0L) (value / 1000L).toString() else seconds(value)
    private fun extent(text: String): Float { labels.getTextBounds(text, 0, text.length, ink)
        return maxOf(labels.measureText(text), ink.right.toFloat()) - minOf(0f, ink.left.toFloat()) }
    private fun metricName(metric: ChartMetric) = context.getString(when (metric) {
        ChartMetric.PRESSURE -> R.string.task_chart_pressure
        ChartMetric.WATER -> R.string.task_chart_water
        ChartMetric.YIELD -> R.string.chart_series_yield
        ChartMetric.WEIGHT -> R.string.task_extraction_scale
        ChartMetric.FLOW -> R.string.task_chart_flow
        ChartMetric.WATER_FLOW -> R.string.task_chart_water_flow
        ChartMetric.TEMPERATURE -> R.string.task_chart_temperature
        ChartMetric.LEVER_OPENING -> R.string.chart_series_lever_opening
    })
    private fun displayUnit(metric: ChartMetric) = if (liveMode && metric == ChartMetric.WATER) "mL" else metric.unit
    private fun axisTitle(metric: ChartMetric) = if (!liveMode) metric.unit else metricName(metric) + " · " + displayUnit(metric)
    // The live renderer is also reused in full-screen History. Leave that chart's
    // separately governed headings and historical/comparison geometry unchanged.
    private val stackedLiveAxes get() = liveMode && !standaloneAxes
    private val liveOuter get() = dp(if (compactLiveAxes) 6f else 10f)
    private val liveTickGap get() = dp(if (compactLiveAxes) 6f else 8f)
    private val liveColumnGap get() = dp(if (compactLiveAxes) 6f else 10f)
    /**
     * Target layout state while the realtime axis animates. Tick labels still interpolate, but the
     * axis column width stays on the final labels so the gutter does not jitter horizontally.
     */
    internal var layoutAxis: LiveAxisAnimation.AxisState? = null

    /**
     * Widest actual main-tick label drives the axis column, so a dynamic tick can never clip.
     * While the axis animates the target labels reserve room, but the current interpolated labels
     * are also measured so a transient wider value (e.g. "1.25") cannot overflow the gutter.
     */
    private fun tickContentWidth(series: MetricChartSeries): Float {
        val current = ChartAxisScale.majorTicks(series.range, series.step).map { tickText(series, it) }
        val target = layoutAxis?.ranges?.get(series.metric)?.let { range ->
            ChartAxisScale.majorTicks(range, layoutAxis?.steps?.get(series.metric) ?: series.step)
                .map { tickText(series, it) }
        }.orEmpty()
        return (current + target).maxOf(::extent)
    }
    private fun column(series: MetricChartSeries, compact: Boolean = false): Float {
        if (stackedLiveAxes) return tickContentWidth(series) + liveTickGap
        val current = ChartAxisScale.majorTicks(series.range, series.step).map { tickText(series, it) }
        val target = layoutAxis?.ranges?.get(series.metric)?.let { range ->
            ChartAxisScale.majorTicks(range, layoutAxis?.steps?.get(series.metric) ?: series.step)
                .map { tickText(series, it) }
        }.orEmpty()
        val ticks = current + target
        return (ticks + (if (compact || standaloneAxes) displayUnit(series.metric) else axisTitle(series.metric)))
            .maxOf(::extent) + dp(if (liveMode || embeddedHistory) 12f else 16f)
    }
    private fun tickText(series: MetricChartSeries, value: Float): String =
        if (liveMode || embeddedHistory) axisNumber(value) else number(value)
    private fun columnSeries(data: FourMetricChartData, unavailableMetrics: Set<ChartMetric> = emptySet()): List<MetricChartSeries> {
        val mode = SharedFlowAxis.mode(data, unavailableMetrics, historicalSnapshot = standaloneAxes || compactLiveAxes && embeddedHistory)
        return data.series.filter { s ->
            if (s.metric == ChartMetric.LEVER_OPENING) return@filter false
            when (mode) {
                SharedFlowAxis.Mode.DUAL -> s.metric != ChartMetric.FLOW
                SharedFlowAxis.Mode.WATER_ONLY -> s.metric != ChartMetric.FLOW
                else -> true
            }
        }
    }
    private fun compactAxes(width: Int, data: FourMetricChartData) = liveMode &&
        (width <= dp(600f) || width - columnSeries(data).sumOf { column(it).toDouble() } - dp(24f) < dp(96f))
    fun allAxes(width: Int, data: FourMetricChartData) = width - columnSeries(data).sumOf { column(it).toDouble() } - dp(16f) >= dp(96f)
    private fun showAllAxes(width: Int, data: FourMetricChartData): Boolean = when {
        liveMode && columnSeries(data).size > 4 -> width - columnSeries(data).sumOf { column(it, true).toDouble() } - dp(16f) >= dp(120f)
        else -> liveMode || allAxes(width, data)
    }
    private data class LiveAxis(val series: MetricChartSeries, val x: Float, val align: Paint.Align,
        val captionCenter: Float, val captionBand: Int, val rightSide: Boolean,
        val sharedFlow: Boolean = false)
    private data class LiveAxes(val left: Float, val right: Float, val axes: List<LiveAxis>, val all: Boolean, val rightCount: Int)
    private fun dualFlowNameWidth(): Float {
        val dotRadius = dp(2.2f)
        val dotsWidth = dotRadius * 4f + dp(2.2f) + dp(3.5f)
        return dotsWidth + extent(context.getString(R.string.task_chart_flow_shared))
    }
    private fun dualFlowUnitParts(narrow: Boolean): Triple<String, String, String> =
        Triple(if (narrow) "mL" else "mL/s", "·", "g/s")
    private fun dualFlowUnitWidth(narrow: Boolean): Float {
        val (left, sep, right) = dualFlowUnitParts(narrow)
        return labels.measureText(left) + labels.measureText(sep) + labels.measureText(right)
    }
    private fun liveAxes(width: Int, data: FourMetricChartData, focused: ChartMetric,
        unavailableMetrics: Set<ChartMetric> = emptySet(), historicalSnapshot: Boolean = false): LiveAxes {
        val contentWidths = data.series.associate { it.metric to tickContentWidth(it) }
        fun axes(order: List<ChartMetric>) = order.mapNotNull { metric -> data.series.firstOrNull { it.metric == metric } }
        val flowMode = SharedFlowAxis.mode(data, unavailableMetrics, historicalSnapshot)
        val flowSeries: MetricChartSeries? = when (flowMode) {
            SharedFlowAxis.Mode.WATER_ONLY -> data.series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
            SharedFlowAxis.Mode.CUP_ONLY -> data.series.firstOrNull { it.metric == ChartMetric.FLOW }
            SharedFlowAxis.Mode.DUAL -> if (focused == ChartMetric.FLOW)
                data.series.firstOrNull { it.metric == ChartMetric.FLOW }
                else data.series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
            SharedFlowAxis.Mode.NONE -> null
        }
        val allLeft = axes(listOf(ChartMetric.TEMPERATURE, ChartMetric.PRESSURE))
        val allRight = buildList {
            flowSeries?.let { add(it) }
            addAll(axes(listOf(ChartMetric.YIELD, ChartMetric.WATER)))
        }
        val narrow = compactLiveAxes || width < dp(480f)
        val outer = dp(if (narrow) 6f else 10f)
        val tickGap = dp(if (narrow) 5f else 8f)
        val prefColGap = dp(if (narrow) 6f else 10f)
        fun sideWidth(list: List<MetricChartSeries>, colGap: Float): Float =
            if (list.isEmpty()) 0f
            else list.sumOf { contentWidths.getValue(it.metric).toDouble() }.toFloat() +
                tickGap + (list.size - 1) * colGap
        val colGap = if (width - sideWidth(allLeft, prefColGap) - sideWidth(allRight, prefColGap) - 2 * outer >= dp(96f))
            prefColGap else dp(5f)
        val all = width - sideWidth(allLeft, colGap) - sideWidth(allRight, colGap) - 2 * outer >= dp(96f)
        val leftAxes = if (all) allLeft else axes(listOf(focused))
        val rightAxes = if (all) allRight else emptyList()
        val rightTotal = sideWidth(rightAxes, colGap)
        val right = (width - outer) - rightTotal
        val planned = mutableListOf<LiveAxis>()
        var x = outer
        leftAxes.forEachIndexed { index, series ->
            val content = contentWidths.getValue(series.metric)
            val trail = if (index == leftAxes.lastIndex) tickGap else colGap
            planned += LiveAxis(series, x + content, Paint.Align.RIGHT, x + content / 2f, 0, rightSide = false)
            x += content + trail
        }
        val left = x
        x = right
        rightAxes.forEachIndexed { index, series ->
            val lead = if (index == 0) tickGap else colGap
            val content = contentWidths.getValue(series.metric)
            val start = x + lead
            val isSharedFlow = flowMode == SharedFlowAxis.Mode.DUAL && series === flowSeries
            planned += LiveAxis(series, start + content, Paint.Align.RIGHT, start + content / 2f, 0, rightSide = true, sharedFlow = isSharedFlow)
            x = start + content
        }
        if (right - left < dp(96f)) return LiveAxes(left, right, emptyList(), all, rightAxes.size)
        val placements = LiveAxisHeaders.pack(planned.map { axis ->
            val captionWidth = if (axis.sharedFlow) {
                maxOf(dualFlowNameWidth(), dualFlowUnitWidth(narrow)) + dp(2f)
            } else {
                maxOf(extent(metricName(axis.series.metric)), extent(displayUnit(axis.series.metric))) + dp(2f)
            }
            LiveAxisHeaders.Caption(axis.captionCenter, captionWidth)
        }, liveOuter, width - liveOuter, dp(if (compactLiveAxes) 6f else 8f))
        return LiveAxes(left, right, planned.zip(placements) { axis, caption ->
            axis.copy(captionCenter = caption.center, captionBand = caption.band)
        }, all, rightAxes.size)
    }
    private val liveCaptionBandHeight get() = line * 2 + dp(2f)
    private fun liveCaptionExtra(axes: LiveAxes): Float =
        if (axes.axes.isEmpty()) 0f else line + (axes.axes.maxOf { it.captionBand } * liveCaptionBandHeight)
    fun liveCaptionExtra(width: Int, data: FourMetricChartData, focused: ChartMetric): Float =
        if (stackedLiveAxes) liveCaptionExtra(liveAxes(width, data, focused)) else 0f
    private data class AxisCaption(val metric: ChartMetric?, val text: String, val x: Float, val row: Int, val color: Int? = null)
    private fun captions(width: Int, data: FourMetricChartData, unavailableMetrics: Set<ChartMetric> = emptySet(),
        focused: ChartMetric = ChartMetric.PRESSURE): List<AxisCaption> {
        val half = (width / 2f - dp(16f)).coerceAtLeast(dp(1f))
        val result = mutableListOf<AxisCaption>()
        val flowMode = SharedFlowAxis.mode(data, unavailableMetrics, historicalSnapshot = standaloneAxes)
        val rightEntries = buildList<Triple<ChartMetric?, String, Int?>> {
            when (flowMode) {
                SharedFlowAxis.Mode.WATER_ONLY -> add(Triple(ChartMetric.WATER_FLOW, axisTitle(ChartMetric.WATER_FLOW), style.liveMetric(ChartMetric.WATER_FLOW)))
                SharedFlowAxis.Mode.CUP_ONLY -> add(Triple(ChartMetric.FLOW, axisTitle(ChartMetric.FLOW), style.liveMetric(ChartMetric.FLOW)))
                SharedFlowAxis.Mode.DUAL -> {
                    val c = when (focused) {
                        ChartMetric.WATER_FLOW -> style.liveMetric(ChartMetric.WATER_FLOW)
                        ChartMetric.FLOW -> style.liveMetric(ChartMetric.FLOW)
                        else -> style.palette.muted
                    }
                    add(Triple(ChartMetric.WATER_FLOW, "${context.getString(R.string.task_chart_flow_shared)} · mL/s·g/s", c))
                }
                SharedFlowAxis.Mode.NONE -> Unit
            }
            listOf(ChartMetric.YIELD, ChartMetric.WATER).filter { m -> data.series.any { it.metric == m } }.forEach { m ->
                add(Triple(m, axisTitle(m), style.liveMetric(m)))
            }
        }
        val leftEntries = listOf(ChartMetric.TEMPERATURE, ChartMetric.PRESSURE)
            .filter { m -> data.series.any { it.metric == m } }
            .map { m -> Triple<ChartMetric?, String, Int?>(m, axisTitle(m), style.liveMetric(m)) }
        listOf(leftEntries, rightEntries).forEachIndexed { side, entries ->
            var x = 0f; var row = 0
            for ((metric, text, color) in entries) {
                // Split only when even one complete caption exceeds its half-window budget.
                var chunk = ""
                val chunks = mutableListOf<String>()
                for (character in text) {
                    if (chunk.isNotEmpty() && extent(chunk + character) > half) { chunks += chunk; chunk = "" }
                    chunk += character
                }
                if (chunk.isNotEmpty()) chunks += chunk
                for (part in chunks) {
                    val size = extent(part)
                    if (x > 0 && x + size > half) { row++; x = 0f }
                    result += AxisCaption(metric, part, dp(8f) + side * width / 2f + x, row, color)
                    x += size + dp(12f)
                }
            }
        }
        val rightOffsets = result.filter { it.x >= width / 2f }.groupBy { it.row }.mapValues { (_, captions) ->
            width - dp(8f) - captions.maxOf { it.x + extent(it.text) }
        }
        return result.map { caption ->
            if (caption.x >= width / 2f) caption.copy(x = caption.x + rightOffsets.getValue(caption.row)) else caption
        }
    }
    internal var standaloneLegendBand = false
    fun standaloneCaptionInsets(width: Int, data: FourMetricChartData): Pair<Float, Float>? {
        val planned = captions(width, data)
        if (planned.any { it.row > 0 }) return null
        val left = planned.filter { it.x < width / 2f }.maxOfOrNull { it.x + extent(it.text) } ?: dp(8f)
        val right = planned.filter { it.x >= width / 2f }.minOfOrNull { it.x } ?: (width - dp(8f))
        return (left + dp(12f)) to (width - right + dp(12f))
    }
    fun standaloneLegendExtra(): Float = if (standaloneLegendBand) maxOf(0f,
        dp(52f) + line / 2 - HistoryPlotBudget.top(line, context.resources.displayMetrics.density, liveMode)) else 0f
    fun standaloneTitleExtra(width: Int, data: FourMetricChartData): Float =
        if (standaloneAxes) (captions(width, data).maxOfOrNull { it.row } ?: 0) * line else 0f
    /** Horizontal center gap between left and right stacked live-axis headers, if all headers sit on one band. */
    fun liveAxisHeaderCenterGap(
        width: Int,
        data: FourMetricChartData,
        focused: ChartMetric,
        historicalSnapshot: Boolean = standaloneAxes,
    ): Pair<Float, Float>? {
        if (!stackedLiveAxes) return null
        val planned = liveAxes(width, data, focused, historicalSnapshot = historicalSnapshot)
        if (!planned.all || planned.axes.isEmpty() || planned.axes.any { it.captionBand > 0 }) return null
        fun halfWidth(axis: LiveAxis): Float = if (axis.sharedFlow) {
            (maxOf(dualFlowNameWidth(), dualFlowUnitWidth(compactLiveAxes || width < dp(480f))) + dp(2f)) / 2f
        } else {
            (maxOf(extent(metricName(axis.series.metric)), extent(displayUnit(axis.series.metric))) + dp(2f)) / 2f
        }
        val leftRight = planned.axes.filterNot { it.rightSide }.maxOfOrNull { it.captionCenter + halfWidth(it) } ?: liveOuter
        val rightLeft = planned.axes.filter { it.rightSide }.minOfOrNull { it.captionCenter - halfWidth(it) } ?: (width - liveOuter)
        if (rightLeft <= leftRight) return null
        return (leftRight + dp(8f)) to (width - rightLeft + dp(8f))
    }
    fun minimumCompactStandaloneHeight(
        width: Int,
        data: FourMetricChartData,
        focused: ChartMetric,
        plotMinimumDp: Float,
        historicalSnapshot: Boolean = true,
    ): Int {
        val axes = liveAxes(width, data, focused, historicalSnapshot = historicalSnapshot)
        return kotlin.math.ceil(plotMinimumDp * context.resources.displayMetrics.density + liveTopMargin(axes) + liveBottomMargin()).toInt()
    }
    private fun liveTopMargin(axes: LiveAxes): Float {
        if (!compactLiveAxes || !liveMode) {
            return HistoryPlotBudget.top(line, context.resources.displayMetrics.density, true) + liveCaptionExtra(axes)
        }
        val bandsExtra = if (axes.axes.isEmpty()) 0f else axes.axes.maxOf { it.captionBand } * liveCaptionBandHeight
        val base = dp(4f) + line * 2.5f + bandsExtra
        return if (standaloneLegendBand) maxOf(base, dp(48f)) else base
    }
    private fun liveBottomMargin(): Float =
        if (compactLiveAxes && liveMode) line * 1.35f + dp(6f)
        else HistoryPlotBudget.bottom(line, context.resources.displayMetrics.density, true)
    private fun liveBounds(axes: LiveAxes, height: Int) = RectF(axes.left,
        liveTopMargin(axes),
        axes.right, height - liveBottomMargin())
    fun bounds(
        width: Int,
        height: Int,
        data: FourMetricChartData,
        focused: ChartMetric,
        comparison: Boolean,
        historicalSnapshot: Boolean = standaloneAxes,
    ): RectF {
        if (stackedLiveAxes && !comparison) return liveBounds(liveAxes(width, data, focused, historicalSnapshot = historicalSnapshot), height)
        val compactAxes = compactAxes(width, data)
        val selected = data.series.filter { comparison && it.metric == focused || !comparison }
        val all = !comparison && showAllAxes(width, data)
        val leftAxes = if (all) selected.filter { it.metric == ChartMetric.TEMPERATURE || it.metric == ChartMetric.PRESSURE } else selected.filter { it.metric == focused }
        val rightAxes = if (all) {
            val flowMode = SharedFlowAxis.mode(data, emptySet(), historicalSnapshot = standaloneAxes)
            val flowCol = when (flowMode) {
                SharedFlowAxis.Mode.WATER_ONLY -> selected.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
                SharedFlowAxis.Mode.CUP_ONLY -> selected.firstOrNull { it.metric == ChartMetric.FLOW }
                SharedFlowAxis.Mode.DUAL -> selected.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
                    ?: selected.firstOrNull { it.metric == ChartMetric.FLOW }
                SharedFlowAxis.Mode.NONE -> null
            }
            buildList {
                if (liveMode) flowCol?.let { add(it) }
                else selected.firstOrNull { it.metric == ChartMetric.WEIGHT }?.let { add(it) }
                selected.firstOrNull { it.metric == ChartMetric.YIELD }?.let { add(it) }
                selected.firstOrNull { it.metric == ChartMetric.WATER }?.let { add(it) }
            }
        } else emptyList()
        val left = dp(8f) + leftAxes.sumOf { column(it, compactAxes).toDouble() }.toFloat()
        val tailWidth = 0f // Live endpoint names live in the persistent metric tiles.
        val right = width - dp(8f) - rightAxes.sumOf { column(it, compactAxes).toDouble() }.toFloat() - tailWidth
        return if (comparison) RectF(left, line * 1.5f + dp(12f), right, height - line * 1.5f - dp(12f))
            else if (embeddedHistory) RectF(left, embeddedAxisTop, right, height - embeddedAxisBottom)
            else RectF(left, HistoryPlotBudget.top(line, context.resources.displayMetrics.density, liveMode) + standaloneTitleExtra(width, data) + standaloneLegendExtra(),
                right, height - HistoryPlotBudget.bottom(line, context.resources.displayMetrics.density, liveMode))
    }
    private data class Label(val text: String, val x: Float, val baseline: Float, val align: Paint.Align, val color: Int, val role: String, val sizeSp: Int = 14, val metric: ChartMetric? = null, val alpha: Int = 255)
    private fun glyph(label: Label): RectF {
        val oldSize = labels.textSize
        labels.textSize = style.palette.sp(label.sizeSp)
        labels.getTextBounds(label.text, 0, label.text.length, ink)
        val advance = labels.measureText(label.text)
        val origin = label.x - when (label.align) { Paint.Align.CENTER -> advance / 2; Paint.Align.RIGHT -> advance; else -> 0f }
        val bounds = RectF(origin + ink.left, label.baseline + ink.top, origin + ink.right, label.baseline + ink.bottom)
        labels.textSize = oldSize
        return bounds
    }
    private fun rect(value: RectF) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
    private fun color(value: Int) = String.format(Locale.ROOT, "#%08X", value)
    fun draw(canvas: Canvas, width: Int, height: Int, data: FourMetricChartData, focused: ChartMetric,
        selected: ChartMetric?, comparison: Boolean, inspectedTime: Long? = null,
        revealThroughMs: Long? = null, unavailableMetrics: Set<ChartMetric> = emptySet(), simpleLivePresentation: Boolean = false,
        stageMarkersMs: List<Long> = emptyList(),
        stageOverlay: LiveChartStageOverlay? = null,
        nextCutYieldGuide: NextCutYieldGuide? = null): RectF {
        evidence = JSONArray()
        lastStageRailRect.setEmpty()
        lastInteractiveRecipeRect.setEmpty()
        if (liveMode && data.pauseBaselineMs.isNotEmpty()) evidence.put(JSONObject()
            .put("operation","phase-zero-baseline").put("timesMs",JSONArray(data.pauseBaselineMs.toList()))
            .put("meaning","closed-valve pause phase, not measured zero pressure"))
        val timeEnd = data.timeEndMs
        val activeStageOverlay = stageOverlay?.takeIf {
            liveMode && !comparison && !embeddedHistory &&
                it.mode in setOf(LiveChartStageOverlay.Mode.IDLE_BLUEPRINT, LiveChartStageOverlay.Mode.LIVE_ACTIVE)
        }
        val showIdleBlueprint = activeStageOverlay?.mode == LiveChartStageOverlay.Mode.IDLE_BLUEPRINT &&
            activeStageOverlay.blueprintStages.isNotEmpty() &&
            data.observedThroughMs == null && data.series.all { it.reference.isEmpty() }
        val axisData = if (showIdleBlueprint && activeStageOverlay != null) {
            val bpPressure = IdleBlueprintLayout.pressureAxis(activeStageOverlay.blueprintStages)
            val bpFlow = IdleBlueprintLayout.flowAxis(activeStageOverlay.blueprintStages)
            data.copy(series = data.series.map { s ->
                when (s.metric) {
                    ChartMetric.PRESSURE -> bpPressure?.let { s.copy(range = it.range, step = it.step) } ?: s
                    ChartMetric.WATER_FLOW -> bpFlow?.let { s.copy(range = it.range, step = it.step) } ?: s
                    else -> s
                }
            })
        } else data
        val historicalSnapshot = standaloneAxes || (compactLiveAxes && liveMode && data.observedThroughMs != null && unavailableMetrics.isEmpty() && stageOverlay == null)
        val liveAxes = if (stackedLiveAxes && !comparison) liveAxes(width, axisData, focused, unavailableMetrics, historicalSnapshot) else null
        val rawBox = if (liveAxes != null) liveBounds(liveAxes, height) else bounds(width, height, axisData, focused, comparison)
        if (rawBox.width() < dp(96f) || rawBox.height() < line + dp(8f)) return RectF()
        val showStageRail = activeStageOverlay != null && rawBox.height() >= dp(if (compactLiveAxes) 112f else 128f)
        val railHeight = if (showStageRail) dp(if (compactLiveAxes) 18f else 21f) else 0f
        val railRect = if (showStageRail) RectF(rawBox.left, rawBox.top, rawBox.right, rawBox.top + railHeight) else null
        val box = if (railRect != null) RectF(rawBox.left, railRect.bottom, rawBox.right, rawBox.bottom) else rawBox
        if (railRect != null) {
            lastStageRailRect.set(railRect)
            lastInteractiveRecipeRect.set(
                railRect.left,
                (railRect.top - dp(8f)).coerceAtLeast(0f),
                railRect.right,
                minOf(box.bottom, railRect.bottom + dp(12f)),
            )
        }
        if (showIdleBlueprint) {
            lastInteractiveRecipeRect.set(rawBox)
        }
        val all = liveAxes?.all ?: (!comparison && showAllAxes(width, axisData))
        val series = if (comparison || !all) axisData.series.filter { it.metric == focused } else axisData.series
        val compactAxes = liveAxes == null && compactAxes(width, axisData)
        val texts = mutableListOf<Label>()
        val fm = labels.fontMetrics
        // Main rows are labeled only where the number still fits; extra minor grid lines keep
        // the cells fine when the plot is too short for every main tick to be readable.
        val maxMainLabels = ((box.height() / (line * 1.5f)).toInt() + 1).coerceIn(2, 6)
        fun labeled(ticks: List<Float>, sparse: Boolean = false): List<Float> {
            val limit = if (sparse) minOf(maxMainLabels, 3) else maxMainLabels
            if (ticks.size <= limit) return ticks
            if (sparse) {
                return if (ticks.size % 2 == 1 && ticks.size >= 3) listOf(ticks.first(), ticks[ticks.size / 2], ticks.last())
                else listOf(ticks.first(), ticks.last())
            }
            val stride = kotlin.math.ceil((ticks.size - 1).toDouble() / (limit - 1)).toInt().coerceAtLeast(1)
            val result = mutableListOf<Float>()
            var index = 0
            while (index < ticks.lastIndex) { result += ticks[index]; index += stride }
            result += ticks.last()
            return result
        }
        val rightAxisCount = liveAxes?.rightCount ?: 0
        val narrowDualUnits = compactLiveAxes || width < dp(480f)
        val dualFlowDots = mutableListOf<Triple<Float, Float, Int>>()
        fun planAxis(item: MetricChartSeries, x: Float, align: Paint.Align = Paint.Align.LEFT, stacked: LiveAxis? = null, sharedFlowNonStacked: Boolean = false) {
            val isShared = stacked?.sharedFlow == true || sharedFlowNonStacked
            val flowFocusedMetric = if (isShared && (focused == ChartMetric.WATER_FLOW || focused == ChartMetric.FLOW)) focused else null
            val metricInk = when {
                isShared && flowFocusedMetric != null -> style.liveMetric(flowFocusedMetric)
                isShared -> style.palette.muted
                liveMode -> style.liveMetric(item.metric)
                else -> style.metric(item.metric)
            }
            val isPrimary = stacked == null || item.metric == focused ||
                (isShared && flowFocusedMetric != null) ||
                (stacked.rightSide && focused !in setOf(ChartMetric.FLOW, ChartMetric.WATER_FLOW, ChartMetric.YIELD, ChartMetric.WATER) &&
                    (item.metric == ChartMetric.FLOW || item.metric == ChartMetric.WATER_FLOW))
            val captionAlpha = when {
                stacked != null && !isPrimary -> style.chartTokens.secondaryCaptionAlpha
                else -> 255
            }
            val tickAlpha = when {
                isShared && flowFocusedMetric == null -> style.chartTokens.primaryTickAlpha
                stacked != null && !isPrimary -> style.chartTokens.secondaryTickAlpha
                stacked != null -> style.chartTokens.primaryTickAlpha
                else -> 255
            }
            val sparseTicks = stacked != null && stacked.rightSide && rightAxisCount >= 3 &&
                item.metric != focused && item.metric in setOf(ChartMetric.YIELD, ChartMetric.WATER)
            if (stacked != null) {
                val captionTop = dp(if (compactLiveAxes && liveMode) 2f else 5f)
                val nameBaseline = captionTop - fm.ascent + stacked.captionBand * liveCaptionBandHeight
                if (stacked.sharedFlow) {
                    val sharedName = context.getString(R.string.task_chart_flow_shared)
                    val dotRadius = dp(2.2f)
                    val dotDiameter = dotRadius * 2f
                    val dotGap = dp(2.2f)
                    val textGap = dp(3.5f)
                    val dotsWidth = dotDiameter * 2f + dotGap + textGap
                    val totalW = dotsWidth + extent(sharedName)
                    val startX = stacked.captionCenter - totalW / 2f
                    val dotY = nameBaseline + (fm.ascent + fm.descent) / 2f
                    dualFlowDots += Triple(startX + dotRadius, dotY, style.liveMetric(ChartMetric.WATER_FLOW))
                    dualFlowDots += Triple(startX + dotDiameter + dotGap + dotRadius, dotY, style.liveMetric(ChartMetric.FLOW))
                    val nameInk = if (flowFocusedMetric != null) style.palette.ink else style.palette.muted
                    texts += Label(sharedName, startX + dotsWidth, nameBaseline, Paint.Align.LEFT,
                        nameInk, "axis-name", sizeSp = axisLabelSp, metric = flowFocusedMetric ?: item.metric, alpha = captionAlpha)
                    val (leftUnit, sep, rightUnit) = dualFlowUnitParts(narrowDualUnits)
                    val w1 = labels.measureText(leftUnit)
                    val wSep = labels.measureText(sep)
                    val w2 = labels.measureText(rightUnit)
                    val uStart = stacked.captionCenter - (w1 + wSep + w2) / 2f
                    val uBaseline = nameBaseline + line
                    texts += Label(leftUnit, uStart, uBaseline, Paint.Align.LEFT,
                        style.liveMetric(ChartMetric.WATER_FLOW), "axis-unit", sizeSp = axisLabelSp, metric = ChartMetric.WATER_FLOW, alpha = captionAlpha)
                    texts += Label(sep, uStart + w1, uBaseline, Paint.Align.LEFT,
                        style.palette.muted, "axis-unit", sizeSp = axisLabelSp, metric = null, alpha = captionAlpha)
                    texts += Label(rightUnit, uStart + w1 + wSep, uBaseline, Paint.Align.LEFT,
                        style.liveMetric(ChartMetric.FLOW), "axis-unit", sizeSp = axisLabelSp, metric = ChartMetric.FLOW, alpha = captionAlpha)
                } else {
                    texts += Label(metricName(item.metric), stacked.captionCenter, nameBaseline, Paint.Align.CENTER,
                        metricInk, "axis-name", sizeSp = axisLabelSp, metric = item.metric, alpha = captionAlpha)
                    texts += Label(displayUnit(item.metric), stacked.captionCenter, nameBaseline + line, Paint.Align.CENTER,
                        metricInk, "axis-unit", sizeSp = axisLabelSp, metric = item.metric, alpha = captionAlpha)
                }
            } else if (!standaloneAxes) texts += Label(if (compactAxes) displayUnit(item.metric) else axisTitle(item.metric), x, dp(4f) - fm.ascent, Paint.Align.LEFT, metricInk, "axis-unit", sizeSp = axisLabelSp, metric = item.metric)
            // The first and last labeled ticks always equal range.low and range.high.
            for (value in labeled(ChartAxisScale.majorTicks(item.range, item.step), sparse = sparseTicks)) {
                val py = box.bottom - box.height() * (value - item.range.low) / (item.range.high - item.range.low)
                texts += Label(tickText(item, value), x, py - (fm.ascent + fm.descent) / 2, align, metricInk, "axis-tick", sizeSp = axisLabelSp, metric = flowFocusedMetric ?: item.metric, alpha = tickAlpha)
            }
        }
        if (standaloneAxes) captions(width, axisData, unavailableMetrics, focused).forEach { caption ->
            texts += Label(caption.text, caption.x, dp(4f) - fm.ascent + caption.row * line,
                Paint.Align.LEFT, caption.color ?: caption.metric?.let(style::liveMetric) ?: style.palette.muted, "axis-unit", metric = caption.metric)
        }
        if (liveAxes != null) liveAxes.axes.forEach { planAxis(it.series, it.x, it.align, it) }
        else {
            val leftAxes = if (all) listOf(ChartMetric.TEMPERATURE, ChartMetric.PRESSURE).mapNotNull { m -> series.firstOrNull { it.metric == m } } else series
            val flowModeNonStacked = SharedFlowAxis.mode(axisData, unavailableMetrics, historicalSnapshot = standaloneAxes)
            val rightAxes = if (all) {
                if (liveMode) buildList {
                    val flowCol = when (flowModeNonStacked) {
                        SharedFlowAxis.Mode.WATER_ONLY -> series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
                        SharedFlowAxis.Mode.CUP_ONLY -> series.firstOrNull { it.metric == ChartMetric.FLOW }
                        SharedFlowAxis.Mode.DUAL -> if (focused == ChartMetric.FLOW)
                            series.firstOrNull { it.metric == ChartMetric.FLOW }
                            else series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
                        SharedFlowAxis.Mode.NONE -> null
                    }
                    flowCol?.let { add(it to (flowModeNonStacked == SharedFlowAxis.Mode.DUAL)) }
                    listOf(ChartMetric.YIELD, ChartMetric.WATER).mapNotNull { m -> series.firstOrNull { it.metric == m } }
                        .forEach { add(it to false) }
                } else listOf(ChartMetric.WEIGHT, ChartMetric.YIELD, ChartMetric.WATER)
                    .mapNotNull { m -> series.firstOrNull { it.metric == m }?.let { it to false } }
            } else emptyList()
            var x = dp(8f)
            leftAxes.forEach { planAxis(it, x); x += column(it, compactAxes) }
            x = box.right + dp(8f)
            rightAxes.forEach { (s, shared) -> planAxis(s, x, sharedFlowNonStacked = shared); x += column(s, compactAxes) }
        }
        val timeBaseline = box.bottom + (if (embeddedHistory) line * .25f + dp(2f)
            else if (compactLiveAxes && liveMode) line * .25f + dp(4f)
            else line / 2 + dp(8f)) - fm.ascent
        // Shared time grid on a nice seconds step; the final tick keeps the established
        // "<seconds> s" endpoint contract in live/comparison charts.
        // projection already snapped historical/comparison timeEndMs; never re-round here so the
        // grid, labels and the plotted data share exactly the same x mapping.
        val timeStart = data.timeStartMs
        val timeSpan = (timeEnd - timeStart).coerceAtLeast(1L)
        val timeAxis = ChartAxisScale.timeAxis(timeEnd, roundUp = false)
        fun timePx(ms: Long): Float =
            box.left + box.width() * ((ms - timeStart).toDouble() / timeSpan).toFloat()
        val timeLabels = mutableListOf<Label>()
        if (showIdleBlueprint) {
            val caption = context.getString(R.string.live_stage_blueprint_axis_caption)
            if (extent(caption) <= box.width()) {
                texts += Label(caption, box.centerX(), timeBaseline, Paint.Align.CENTER,
                    style.palette.muted, "blueprint-axis-caption", sizeSp = axisLabelSp)
            }
        } else {
            timeAxis.majorTicks.forEach { tick ->
                val isEnd = tick == timeAxis.endMs
                val tickPx = timePx(tick)
                val align = when {
                    isEnd -> Paint.Align.RIGHT
                    tick == 0L || tickPx <= box.left + dp(1f) -> Paint.Align.LEFT
                    else -> Paint.Align.CENTER
                }
                val tickX = when (align) { Paint.Align.LEFT -> box.left; Paint.Align.RIGHT -> box.right; else -> tickPx }
                val label = when {
                    isEnd -> seconds(timeAxis.endMs) + if (comparison || liveMode || embeddedHistory) " s" else ""
                    tick == 0L -> "0"
                    else -> if (liveMode) timeSeconds(tick) else seconds(tick)
                }
                timeLabels += Label(label, tickX, timeBaseline, align, style.palette.muted, "time-tick", sizeSp = axisLabelSp)
            }
        }
        // Keep the first and last labels as anchors; an intermediate label is kept only when its
        // real glyph keeps the 8dp gap to every kept label, including the usually wider end label.
        // The end label itself is placed before the intermediates so it always participates.
        if (timeLabels.isNotEmpty()) {
            val first = timeLabels.first()
            val last = timeLabels.last()
            texts += first
            if (last !== first) texts += last
            timeLabels.subList(1, maxOf(1, timeLabels.lastIndex)).forEach { candidate ->
                val ink = glyph(candidate)
                val collides = texts.filter { it.role == "time-tick" }.any { kept ->
                    val other = glyph(kept)
                    ink.left < other.right + dp(8f) && other.left < ink.right + dp(8f)
                }
                if (!collides) texts += candidate
            }
        }
        if (!comparison && !liveMode && !embeddedHistory) texts += Label(context.getString(R.string.live_time_axis), box.centerX(), height - dp(2f) - fm.descent, Paint.Align.CENTER, style.palette.muted, "time-unit")
        if (!showIdleBlueprint && ((data.observedThroughMs == null && data.series.all { it.reference.isEmpty() }) || data.series.isEmpty())) {
            val emptyRes = when {
                simpleLivePresentation && data.series.isEmpty() -> R.string.chart_series_yield_unavailable
                simpleLivePresentation -> null
                else -> R.string.chart_empty_title
            }
            if (emptyRes != null) {
                val empty = context.getString(emptyRes)
                if (extent(empty) <= box.width()) texts += Label(empty, box.centerX(), box.centerY() - (fm.ascent + fm.descent) / 2,
                    Paint.Align.CENTER, style.palette.muted, "empty-notice")
            }
        }
        val protections = texts.map { glyph(it).apply { inset(-dp(2f), -dp(2f)) } }
        protections.forEachIndexed { index, r -> evidence.put(JSONObject().put("operation", "textProtection").put("textIndex", index)
            .put("glyphBoundsPx",rect(glyph(texts[index]))).put("protectedBoundsPx", rect(r)).put("paddingDp", 2).put("paddingPx",dp(2f))) }
        evidence.put(JSONObject().put("operation", "plot").put("boundsPx", rect(box)).put("allAxes", all)
            .put("projectionTimeEndMs", timeEnd).put("observedThroughMs", data.observedThroughMs))
        fun gridLine(id: String, a: Float, b: Float, c: Float, d: Float, paint: Paint = grid) {
            val horizontal = b == d
            var intervals = listOf(if (horizontal) a to c else b to d)
            protections.forEach { protected ->
                val r = RectF(protected).apply { inset(-paint.strokeWidth / 2, -paint.strokeWidth / 2) }
                if (if (horizontal) b >= r.top && b <= r.bottom else a >= r.left && a <= r.right) {
                    val low = if (horizontal) r.left else r.top; val high = if (horizontal) r.right else r.bottom
                    intervals = intervals.flatMap { (start, end) -> if (high <= start || low >= end) listOf(start to end)
                        else listOfNotNull((start to minOf(end, low)).takeIf { it.first < it.second }, (maxOf(start, high) to end).takeIf { it.first < it.second }) }
                }
            }
            val visible = JSONArray()
            intervals.forEach { (start, end) ->
                val coords = if (horizontal) listOf(start, b, end, d) else listOf(a, start, c, end)
                canvas.drawLine(coords[0], coords[1], coords[2], coords[3], paint); visible.put(JSONArray(coords))
                evidence.put(JSONObject().put("operation", "line").put("role", "grid").put("gridId", id)
                    .put("endpointsPx", JSONArray(coords)).put("colorArgb", color(paint.color)).put("alpha", paint.alpha))
            }
            evidence.put(JSONObject().put("operation", "gridSegmentPlan").put("gridId", id).put("originalEndpointsPx", JSONArray(listOf(a,b,c,d)))
                .put("visibleSegmentsPx", visible).put("strokeWidthPx", paint.strokeWidth).put("strokeCap", paint.strokeCap.name)
                .put("colorArgb", color(paint.color)).put("alpha", paint.alpha))
        }
        if (liveMode) {
            canvas.drawRoundRect(box, dp(6f), dp(6f), plotFill)
        }
        // Main grid follows the focused physical scale; Classic adds half-step minor cells while
        // Studio keeps restrained major horizontal reference lines plus clear vertical time ticks.
        val focusAxis = axisData.series.firstOrNull { it.metric == focused } ?: series.firstOrNull()
        if (focusAxis != null) {
            if (!style.palette.studio) {
                ChartAxisScale.minorTicks(focusAxis.range, focusAxis.step).forEachIndexed { index, value ->
                    val y = box.bottom - box.height() * (value - focusAxis.range.low) / (focusAxis.range.high - focusAxis.range.low)
                    gridLine("hm$index", box.left, y, box.right, y, minorGrid)
                }
            }
            val horizontalPaint = if (style.palette.studio) minorGrid else grid
            ChartAxisScale.majorTicks(focusAxis.range, focusAxis.step).forEachIndexed { index, value ->
                val y = box.bottom - box.height() * (value - focusAxis.range.low) / (focusAxis.range.high - focusAxis.range.low)
                gridLine("h$index", box.left, y, box.right, y, horizontalPaint)
            }
        }
        if (!showIdleBlueprint) {
            if (!style.palette.studio) {
                timeAxis.minorTicks.forEachIndexed { index, tick ->
                    gridLine("vm$index", timePx(tick), box.top, timePx(tick), box.bottom, minorGrid)
                }
            }
            timeAxis.majorTicks.forEachIndexed { index, tick ->
                gridLine("v$index", timePx(tick), box.top, timePx(tick), box.bottom, grid)
            }
        }
        if (liveMode && !style.palette.studio) {
            canvas.drawRoundRect(box, dp(6f), dp(6f), plotFrame)
        }
        canvas.drawLine(box.left, box.top, box.left, box.bottom, axis)
        evidence.put(JSONObject().put("operation", "line").put("role", "axis")
            .put("endpointsPx", JSONArray(listOf(box.left, box.top, box.left, box.bottom)))
            .put("colorArgb", color(axis.color)).put("alpha", axis.alpha).put("strokeWidthPx", axis.strokeWidth))
        canvas.drawLine(box.left, box.bottom, box.right, box.bottom, axis)
        evidence.put(JSONObject().put("operation", "line").put("role", "axis")
            .put("endpointsPx", JSONArray(listOf(box.left, box.bottom, box.right, box.bottom)))
            .put("colorArgb", color(axis.color)).put("alpha", axis.alpha).put("strokeWidthPx", axis.strokeWidth))
        fun px(ms: Long) = timePx(ms)
        fun py(value: Float, range: ChartRange) = box.bottom - box.height() * (value - range.low) / (range.high - range.low)
        if (railRect != null && activeStageOverlay != null) {
            drawFusedStageRail(canvas, railRect, activeStageOverlay, timeStart, timeEnd, ::px, drawBlueprintHairline = showIdleBlueprint)
        }
        canvas.save(); canvas.clipRect(box)
        val drawStandaloneStageMarkers = !showIdleBlueprint &&
            !(activeStageOverlay?.mode == LiveChartStageOverlay.Mode.LIVE_ACTIVE && activeStageOverlay.observedSegments.isNotEmpty()) &&
            !comparison && stageMarkersMs.isNotEmpty()
        if (showIdleBlueprint && activeStageOverlay != null) {
            drawIdleRecipeBlueprint(canvas, box, activeStageOverlay, axisData, ::py)
        } else if (activeStageOverlay?.mode == LiveChartStageOverlay.Mode.LIVE_ACTIVE && activeStageOverlay.observedSegments.isNotEmpty()) {
            drawLiveStagePlotOverlay(canvas, box, activeStageOverlay, data, timeStart, timeEnd, ::px, ::py)
        } else if (drawStandaloneStageMarkers) {
            // Draw quiet vertical dashed stage-cut hairlines beneath curves; chips render on top after curves.
            val savedStrokeColor = stroke.color
            val savedStrokeAlpha = stroke.alpha
            val savedStrokeWidth = stroke.strokeWidth
            val savedStrokeEffect = stroke.pathEffect

            stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
            stroke.color = style.palette.muted; stroke.alpha = 95; stroke.strokeWidth = dp(1f)
            stroke.pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
            stageMarkersMs.forEach { markerMs ->
                if (markerMs in timeStart..timeEnd) {
                    val mx = px(markerMs)
                    if (mx > box.left + dp(1f) && mx < box.right - dp(1f)) {
                        canvas.drawLine(mx, box.top, mx, box.bottom, stroke)
                    }
                }
            }
            stroke.color = savedStrokeColor; stroke.alpha = savedStrokeAlpha
            stroke.strokeWidth = savedStrokeWidth; stroke.pathEffect = savedStrokeEffect
        }
        val effectiveYieldGuide = if (liveMode && !comparison && !embeddedHistory) {
            nextCutYieldGuide ?: activeStageOverlay?.let {
                LiveCurveStageProjection.resolveNextCutYieldGuide(it, stageMarkersMs)
            }
        } else null
        if (effectiveYieldGuide != null) {
            drawNextCutYieldGuide(canvas, box, effectiveYieldGuide, data, timeStart, timeEnd, ::px, ::py)
        }
        fun segments(item: MetricChartSeries, historic: Boolean) {
            val sourceValues = if (historic) item.reference else item.current
            val nonBrewingBreaks = if (historic) data.referenceNonBrewingBreakMs else data.nonBrewingBreakMs
            // Display-only bridging for brief <= 1500 ms transient scale/flow dropouts within a
            // continuous brewing phase; real pauses (brewing == false) and > 1500 ms gaps stay broken.
            val rawValues = if (item.metric == ChartMetric.FLOW || item.metric == ChartMetric.WATER_FLOW) {
                CurveDisplaySmoother.bridgeShortDisplayGaps(sourceValues, nonBrewingBreaks)
            } else {
                sourceValues
            }
            // Suppress isolated 1-3 sample sub-0.35 g/s zero-chatter specks on live flow when
            // meaningful flow exists elsewhere in the cup; preserves real flow and never blanks data.
            val values = if (liveMode && !historic && item.metric == ChartMetric.FLOW &&
                rawValues.any { seg -> seg.size > 3 || seg.any { it.value >= 0.35f } }) {
                rawValues.filter { seg -> seg.size > 3 || seg.any { it.value >= 0.35f } }
            } else rawValues
            canvas.save()
            if (liveMode && !historic && revealThroughMs != null)
                canvas.clipRect(box.left,box.top,px(revealThroughMs).coerceIn(box.left,box.right),box.bottom)
            stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
            stroke.color = when {
                liveMode -> style.liveMetric(item.metric)
                comparison && historic -> style.comparisonReferenceInk
                historic -> style.palette.muted
                else -> style.metric(item.metric)
            }
            val studioMode = style.palette.studio
            val isLever = item.metric == ChartMetric.LEVER_OPENING
            val emphasized = liveMode && !historic && (selected == item.metric || (selected == null && item.metric == focused))
            stroke.alpha = when {
                isLever && comparison && historic -> 255
                isLever && historic -> 135
                isLever -> 224 // ~88% monochrome opacity per visual spec
                liveMode && historic -> 135
                liveMode && selected != null && selected != item.metric -> 175
                liveMode && !emphasized -> 230
                historic && !comparison -> 125
                else -> 255
            }
            stroke.strokeWidth = dp(when {
                isLever -> 2f
                liveMode && historic -> if (studioMode) 1.4f else 1.5f
                liveMode && emphasized -> if (studioMode) 2.8f else 2.25f
                liveMode -> if (studioMode) 2.15f else 1.75f
                historic && !comparison -> 1f
                selected == item.metric && !comparison -> 3f
                studioMode -> 2.4f
                else -> 2f
            })
            stroke.strokeCap = if (isLever || liveMode || studioMode || item.metric == ChartMetric.TEMPERATURE && !comparison) Paint.Cap.ROUND else Paint.Cap.BUTT
            if (isLever || studioMode) stroke.strokeJoin = Paint.Join.ROUND
            val dash = when {
                liveMode -> null
                comparison && historic -> floatArrayOf(dp(8f), dp(5f))
                isLever -> null
                historic -> null
                item.metric == ChartMetric.WATER && !comparison -> floatArrayOf(dp(9f), dp(5f))
                item.metric == ChartMetric.TEMPERATURE && !comparison -> floatArrayOf(dp(1f), dp(4f))
                else -> null
            }
            stroke.pathEffect = dash?.let { DashPathEffect(it, 0f) }
            val useStaticSmooth = !liveMode || historicalSnapshot || comparison || historic
            values.forEachIndexed { segIndex, rawSegment ->
                val segment = when {
                    isLever || rawSegment.size <= 2 -> rawSegment
                    useStaticSmooth -> CurveDisplaySmoother.smoothStaticSegment(rawSegment, item.metric)
                    else -> CurveDisplaySmoother.prepareLiveRenderSegment(rawSegment, item.metric, data.pauseBaselineMs)
                }
                val useCubics = segment.size > 2 && (!isLever || liveMode)
                val path = Path(); val vertices = JSONArray()
                segment.forEachIndexed { index, value ->
                    val clampedVal = if (isLever) value.value.coerceIn(0f, 100f) else value.value
                    val xx = px(value.elapsedMs); val yy = py(clampedVal, item.range)
                    vertices.put(JSONArray(listOf(xx, yy)))
                    if (index == 0) path.moveTo(xx, yy)
                    else if (!useCubics) {
                        val prior = segment[index - 1]
                        if (liveMode && !historic && item.metric == ChartMetric.PRESSURE &&
                            ((prior.elapsedMs in data.pauseBaselineMs) != (value.elapsedMs in data.pauseBaselineMs)))
                            path.lineTo(xx, py(prior.value, item.range))
                        path.lineTo(xx, yy)
                    }
                }
                val controls = JSONArray()
                if (useCubics) LiveChartGeometry.cubics(segment).forEach { cubic ->
                    val c1Val = if (isLever) cubic.control1.value.coerceIn(0f, 100f) else cubic.control1.value
                    val c2Val = if (isLever) cubic.control2.value.coerceIn(0f, 100f) else cubic.control2.value
                    val endVal = if (isLever) cubic.end.value.coerceIn(0f, 100f) else cubic.end.value
                    val x1 = px(cubic.control1.elapsedMs); val y1 = py(c1Val, item.range)
                    val x2 = px(cubic.control2.elapsedMs); val y2 = py(c2Val, item.range)
                    val phaseEdge = liveMode && !historic && item.metric == ChartMetric.PRESSURE &&
                        ((cubic.start.elapsedMs in data.pauseBaselineMs) != (cubic.end.elapsedMs in data.pauseBaselineMs))
                    if (phaseEdge) {
                        path.lineTo(px(cubic.end.elapsedMs), py(cubic.start.value, item.range))
                        path.lineTo(px(cubic.end.elapsedMs), py(endVal, item.range))
                    } else {
                        path.cubicTo(x1, y1, x2, y2, px(cubic.end.elapsedMs), py(endVal, item.range))
                        controls.put(JSONArray(listOf(x1, y1, x2, y2)))
                    }
                }
                val bothFlowVisible = liveMode &&
                    data.series.any { it.metric == ChartMetric.WATER_FLOW && it.current.isNotEmpty() } &&
                    data.series.any { it.metric == ChartMetric.FLOW && it.current.isNotEmpty() }
                val isFlowMetric = item.metric == ChartMetric.WATER_FLOW || item.metric == ChartMetric.FLOW
                val allowFlowArea = !bothFlowVisible || !isFlowMetric || emphasized
                val drawLiveArea = !isLever && liveMode && !historic && segment.size > 1 && allowFlowArea &&
                    item.metric in if (studioMode) setOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.WATER_FLOW, ChartMetric.FLOW, ChartMetric.WEIGHT, ChartMetric.YIELD)
                    else setOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.WATER_FLOW, ChartMetric.FLOW)
                val drawIdleRefArea = !isLever && liveMode && historic && data.observedThroughMs == null && segment.size > 1 &&
                    item.metric in setOf(ChartMetric.PRESSURE, ChartMetric.WATER)
                val drawStudioHistoryArea = !isLever && studioMode && !liveMode && !historic && !comparison && segment.size > 1 &&
                    item.metric == (selected ?: focused)
                if (drawLiveArea || drawIdleRefArea || drawStudioHistoryArea) {
                    val area = Path(path).apply {
                        lineTo(px(segment.last().elapsedMs), box.bottom)
                        lineTo(px(segment.first().elapsedMs), box.bottom); close()
                    }
                    val topAlpha = when {
                        drawStudioHistoryArea -> 38
                        drawIdleRefArea -> 20
                        studioMode && emphasized -> 54
                        studioMode -> 16
                        emphasized -> 40
                        else -> 24
                    }
                    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        val rgb = stroke.color and 0x00FFFFFF
                        shader = android.graphics.LinearGradient(0f, box.top, 0f, box.bottom,
                            intArrayOf(rgb or (topAlpha shl 24), rgb or 0x02000000), null, android.graphics.Shader.TileMode.CLAMP)
                    }
                    canvas.drawPath(area, fill)
                    if (drawLiveArea) evidence.put(JSONObject().put("operation", "gradient-area").put("metric", item.metric.name)
                        .put("fromMs", segment.first().elapsedMs).put("toMs", segment.last().elapsedMs)
                        .put("topAlpha", topAlpha).put("bottomAlpha", 2))
                }
                canvas.drawPath(path, stroke)
                if ((studioMode || isLever) && liveMode && !historic && segIndex == values.lastIndex && segment.size > 1 && data.observedThroughMs != null) {
                    val tip = if (revealThroughMs != null) {
                        if (isLever) {
                            segment.lastOrNull { it.elapsedMs <= revealThroughMs }
                        } else {
                            LiveChartGeometry.visiblePoint(
                                segment,
                                revealThroughMs,
                                if (item.metric == ChartMetric.PRESSURE) data.pauseBaselineMs else emptySet(),
                            )
                        }
                    } else {
                        segment.last()
                    }
                    if (tip != null) {
                        val ex = px(tip.elapsedMs)
                        val ey = py(if (isLever) tip.value.coerceIn(0f, 100f) else tip.value, item.range)
                        accentPaint.style = Paint.Style.FILL
                        accentPaint.color = stroke.color
                        if (isLever) {
                            // Right-edge endpoint: solid monochrome dot + 18% light / 22% dark glow
                            accentPaint.alpha = if (style.isDark) 56 else 46
                            canvas.drawCircle(ex, ey, dp(5.5f), accentPaint)
                            accentPaint.alpha = 255
                            canvas.drawCircle(ex, ey, dp(2.8f), accentPaint)
                        } else {
                            accentPaint.alpha = if (emphasized) 72 else 36
                            canvas.drawCircle(ex, ey, dp(if (emphasized) 7.5f else 5.5f), accentPaint)
                            accentPaint.alpha = if (emphasized) 255 else 210
                            canvas.drawCircle(ex, ey, dp(if (emphasized) 3.8f else 2.8f), accentPaint)
                            if (emphasized) {
                                accentPaint.color = if (style.palette.page == android.graphics.Color.BLACK) android.graphics.Color.WHITE else style.palette.page
                                accentPaint.alpha = 235
                                canvas.drawCircle(ex, ey, dp(1.4f), accentPaint)
                            }
                        }
                    }
                }
                evidence.put(JSONObject().put("operation", "path").put("role", "data").put("metric", item.metric.name).put("reference", historic)
                    .put("verticesPx", vertices).put("cubicControlsPx", controls)
                    .put("interpolation", if (useCubics) "monotone-hermite" else "linear").put("colorArgb", color(stroke.color)).put("alpha", stroke.alpha)
                    .put("strokeWidthPx", stroke.strokeWidth).put("dashIntervalsPx", dash?.let { JSONArray(it.toList()) } ?: JSONObject.NULL))
                if (liveMode && segment.size == 1) {
                    val value = segment.first()
                    val savedEffect = stroke.pathEffect
                    stroke.pathEffect = null; stroke.style = Paint.Style.FILL
                    canvas.drawCircle(px(value.elapsedMs), py(value.value, item.range), dp(2f), stroke)
                    evidence.put(JSONObject().put("operation", "circle").put("role", "single-observation")
                        .put("metric", item.metric.name).put("reference", historic)
                        .put("centerPx", JSONArray(listOf(px(value.elapsedMs), py(value.value, item.range)))).put("radiusPx", dp(2f)))
                    stroke.style = Paint.Style.STROKE; stroke.pathEffect = savedEffect
                }
                if (!liveMode && (segment.size == 1 || !historic && !comparison && item.metric == ChartMetric.WEIGHT)) {
                    val savedEffect = stroke.pathEffect; stroke.pathEffect = null; stroke.style = Paint.Style.FILL
                    segment.forEach { value ->
                        val x = px(value.elapsedMs)
                        val y = py(value.value, item.range)
                        val radius = dp(2.5f)
                        val marker = JSONObject().put("role", "data").put("metric", item.metric.name)
                            .put("colorArgb", color(stroke.color))
                        if (comparison && historic) {
                            val bounds = RectF(x - radius, y - radius, x + radius, y + radius)
                            canvas.drawRect(bounds, stroke)
                            marker.put("operation", "rect").put("boundsPx", rect(bounds))
                        } else {
                            canvas.drawCircle(x, y, radius, stroke)
                            marker.put("operation", "circle").put("centerPx", JSONArray(listOf(x, y))).put("radiusPx", radius)
                        }
                        evidence.put(marker)
                    }
                    stroke.style = Paint.Style.STROKE; stroke.pathEffect = savedEffect
                }
            }
            canvas.restore()
        }
        if (comparison) series.forEach { segments(it,false); segments(it,true) }
        else {
            if (liveMode) data.series.forEach { segments(it, true) }
            else data.series.firstOrNull { it.metric == focused }?.let { segments(it,true) }
            data.series.sortedBy { it.metric == selected }.forEach { segments(it,false) }
        }
        if (drawStandaloneStageMarkers) {
            val savedLabelSize = labels.textSize
            val savedLabelColor = labels.color
            val savedLabelAlign = labels.textAlign
            val savedLabelAlpha = labels.alpha

            labels.textSize = style.palette.sp(10)
            labels.color = style.palette.muted
            labels.alpha = 238
            labels.textAlign = Paint.Align.LEFT
            val tagFm = labels.fontMetrics
            val padH = dp(4.5f)
            val padV = dp(2f)
            val chipTop = box.top + dp(4f)
            val chipHeight = (tagFm.descent - tagFm.ascent) + padV * 2
            val tagBaseline = OpticalTextCentering.canvasBaseline(labels, chipTop + chipHeight / 2f)
            val chipRect = RectF()
            val minChipGap = if (embeddedHistory) dp(8f) else dp(4f)
            var lastLabelRight = Float.NEGATIVE_INFINITY

            stageMarkersMs.forEachIndexed { index, markerMs ->
                if (markerMs in timeStart..timeEnd) {
                    val mx = px(markerMs)
                    val tag = "#${index + 1}"
                    val tagWidth = labels.measureText(tag)
                    val chipWidth = tagWidth + padH * 2
                    val rightGuard = if (liveMode && simpleLivePresentation) dp(84f) else dp(4f)
                    val rightCandidate = (mx + dp(4f)).coerceAtLeast(box.left + dp(6f))
                    val leftCandidate = mx - dp(4f) - chipWidth
                    val nextMarkerX = stageMarkersMs.getOrNull(index + 1)
                        ?.takeIf { it in timeStart..timeEnd }
                        ?.let(::px)
                    val rightFitsBeforeNext = !embeddedHistory || nextMarkerX == null ||
                        rightCandidate + chipWidth <= nextMarkerX - dp(2f)
                    val chipLeft = when {
                        rightFitsBeforeNext && rightCandidate >= lastLabelRight + minChipGap &&
                            rightCandidate + chipWidth <= box.right - rightGuard -> rightCandidate
                        !embeddedHistory && leftCandidate >= maxOf(box.left + dp(6f), lastLabelRight + minChipGap) &&
                            leftCandidate + chipWidth <= box.right - rightGuard -> leftCandidate
                        else -> Float.NaN
                    }
                    if (!chipLeft.isNaN()) {
                        chipRect.set(chipLeft, chipTop, chipLeft + chipWidth, chipTop + chipHeight)
                        accentPaint.style = Paint.Style.FILL
                        accentPaint.color = style.liveStageChipFill
                        accentPaint.alpha = 244
                        canvas.drawRoundRect(chipRect, dp(4f), dp(4f), accentPaint)
                        accentPaint.style = Paint.Style.STROKE
                        accentPaint.strokeWidth = dp(0.75f)
                        accentPaint.color = style.liveStageChipStroke
                        accentPaint.alpha = 215
                        canvas.drawRoundRect(chipRect, dp(4f), dp(4f), accentPaint)
                        accentPaint.style = Paint.Style.FILL
                        canvas.drawText(tag, chipLeft + padH, tagBaseline, labels)
                        lastLabelRight = chipLeft + chipWidth
                    }
                }
            }
            labels.textSize = savedLabelSize; labels.color = savedLabelColor
            labels.textAlign = savedLabelAlign; labels.alpha = savedLabelAlpha
        }
        if (!comparison) data.observedThroughMs?.let { time ->
            axis.pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(3f)), 0f)
            canvas.drawLine(px(time), box.top, px(time), box.bottom, axis)
            evidence.put(JSONObject().put("operation", "line").put("role", "observed-through")
                .put("endpointsPx", JSONArray(listOf(px(time), box.top, px(time), box.bottom)))
                .put("dashIntervalsPx", JSONArray(listOf(dp(3f), dp(3f))))
                .put("colorArgb", color(axis.color)).put("alpha", axis.alpha).put("strokeWidthPx", axis.strokeWidth))
            axis.pathEffect = null
        }
        inspectedTime?.let { time -> canvas.drawLine(px(time), box.top, px(time), box.bottom, inspectionLine)
            evidence.put(JSONObject().put("operation", "line").put("role", "inspection").put("endpointsPx", JSONArray(listOf(px(time),box.top,px(time),box.bottom)))) }
        // Live endpoint names and values remain in the persistent metric tiles.
        canvas.restore()
        texts.forEachIndexed { index, text ->
            labels.textSize = style.palette.sp(text.sizeSp)
            val textFm = labels.fontMetrics
            labels.color = text.color; labels.textAlign = text.align; labels.alpha = text.alpha; labels.pathEffect = null
            canvas.drawText(text.text, text.x, text.baseline, labels)
            evidence.put(JSONObject().put("operation", "text").put("role", text.role).put("text", text.text).put("textIndex",index).put("metric",text.metric?.name ?: JSONObject.NULL)
                .put("positionPx", JSONArray(listOf(text.x,text.baseline))).put("glyphBoundsPx",rect(glyph(text)))
                .put("textSizePx",labels.textSize).put("weight",400).put("fontAssetSha256",if (context.resources.configuration.locales[0].language == "zh") TaskProductVisualStyle.FONT_SHA else JSONObject.NULL)
                .put("colorArgb",color(labels.color)).put("alpha",labels.alpha).put("fakeBold",labels.isFakeBoldText)
                .put("paintTypefaceWeight", if (android.os.Build.VERSION.SDK_INT >= 28) labels.typeface.weight else JSONObject.NULL)
                .put("paintTypefaceItalic",labels.typeface.isItalic).put("paintTextScaleX",labels.textScaleX).put("paintTextSkewX",labels.textSkewX)
                .put("paintTypefaceIdentity",System.identityHashCode(labels.typeface))
                .put("typefaceSource","TaskTypography.face(context,400)")
                .put("matchesAssignedTaskTypeface",labels.typeface === TaskTypography.face(context,400))
                .put("fontIdentityStatus","candidate_asset_association_not_platform_glyph_identity")
                .put("fontMetrics",JSONObject().put("top",textFm.top).put("ascent",textFm.ascent).put("descent",textFm.descent).put("bottom",textFm.bottom).put("leading",textFm.leading)))
        }
        dualFlowDots.forEach { (dx, dy, dotColor) ->
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = dotColor
            accentPaint.alpha = 255
            canvas.drawCircle(dx, dy, dp(2.2f), accentPaint)
        }
        labels.textSize = style.palette.sp(14)
        return box
    }

    private fun drawFusedStageRail(
        canvas: Canvas,
        railRect: RectF,
        overlay: LiveChartStageOverlay,
        timeStart: Long,
        timeEnd: Long,
        px: (Long) -> Float,
        drawBlueprintHairline: Boolean = true,
    ) {
        val savedSize = labels.textSize
        val savedColor = labels.color
        val savedAlign = labels.textAlign
        val savedAlpha = labels.alpha
        val savedTypeface = labels.typeface
        val savedStrokeColor = stroke.color
        val savedStrokeAlpha = stroke.alpha
        val savedStrokeWidth = stroke.strokeWidth
        val savedStrokeEffect = stroke.pathEffect
        val savedStrokeCap = stroke.strokeCap
        val savedStrokeStyle = stroke.style

        val lineY = railRect.bottom
        canvas.save()
        canvas.clipRect(railRect.left - dp(2f), railRect.top - dp(2f), railRect.right + dp(2f), lineY + dp(6f))

        labels.textSize = style.palette.sp(if (compactLiveAxes) 10 else 11)
        val railFm = labels.fontMetrics
        val baseline = (lineY - dp(5f) - railFm.descent).coerceAtLeast(railRect.top - railFm.ascent)

        fun segmentAccent(seg: LiveChartStageOverlay.ObservedSegment): Int = when {
            seg.kind != LiveChartStageOverlay.SegmentKind.STAGE -> style.warningInk
            seg.targetMetric != null -> style.liveMetric(seg.targetMetric)
            else -> style.palette.primary
        }

        if (overlay.mode == LiveChartStageOverlay.Mode.IDLE_BLUEPRINT || overlay.observedSegments.isEmpty()) {
            // Subtle semantic hairline along the top edge of the blueprint plot (only when the blueprint is shown)
            val blueprintStages = overlay.blueprintStages
            if (drawBlueprintHairline && blueprintStages.isNotEmpty()) {
                val shares = IdleBlueprintLayout.normalizedShares(blueprintStages)
                var curX = railRect.left
                stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
                stroke.strokeWidth = dp(1.5f); stroke.strokeCap = Paint.Cap.BUTT
                blueprintStages.forEachIndexed { idx, stage ->
                    val segW = railRect.width() * shares[idx]
                    val endX = if (idx == blueprintStages.lastIndex) railRect.right else curX + segW
                    val isBloomOrRest = stage.kind != LiveChartStageOverlay.SegmentKind.STAGE
                    stroke.color = when {
                        isBloomOrRest -> style.warningInk
                        stage.targetMetric != null -> style.liveMetric(stage.targetMetric)
                        else -> style.palette.primary
                    }
                    stroke.alpha = if (isBloomOrRest) 125 else 85
                    val gap = dp(1f)
                    if (endX - curX > gap * 2) {
                        canvas.drawLine(curX + gap, lineY, endX - gap, lineY, stroke)
                    }
                    curX = endX
                }
            }

            val actionText = context.getString(R.string.live_stage_recipe_action)
            labels.typeface = TaskTypography.face(context, 500)
            val actionW = labels.measureText(actionText)
            val padH = dp(2f)
            labels.typeface = TaskTypography.face(context, 400)
            labels.color = style.palette.muted
            labels.alpha = 230
            labels.textAlign = Paint.Align.LEFT
            val maxHeaderW = (railRect.width() - padH * 2 - dp(10f) - actionW).coerceAtLeast(0f)
            val header = android.text.TextUtils.ellipsize(
                overlay.headerSummary,
                android.text.TextPaint(labels),
                maxHeaderW,
                android.text.TextUtils.TruncateAt.END,
            ).toString()
            canvas.drawText(header, railRect.left + padH, baseline, labels)
            if (railRect.width() > actionW + dp(8f)) {
                labels.typeface = TaskTypography.face(context, 500)
                labels.color = style.liveMetric(ChartMetric.PRESSURE)
                labels.alpha = 235
                labels.textAlign = Paint.Align.RIGHT
                canvas.drawText(actionText, railRect.right - padH, baseline, labels)
            }
        } else {
            data class RenderedSeg(
                val seg: LiveChartStageOverlay.ObservedSegment,
                val left: Float,
                val right: Float,
                val accent: Int,
            )

            val rendered = mutableListOf<RenderedSeg>()
            var lastSegRight = railRect.left
            val gap = dp(1.5f)

            // Pass 1: Draw frameless semantic top hairline strictly aligned to observed timestamps
            overlay.observedSegments.forEach { seg ->
                if (seg.endMs < timeStart || seg.startMs > timeEnd) return@forEach
                val left = px(seg.startMs.coerceIn(timeStart, timeEnd)).coerceIn(railRect.left, railRect.right)
                val right = px(seg.endMs.coerceIn(timeStart, timeEnd)).coerceIn(railRect.left, railRect.right)
                if (right < left) return@forEach
                val accent = segmentAccent(seg)
                rendered += RenderedSeg(seg, left, right, accent)
                lastSegRight = maxOf(lastSegRight, right)

                val drawL = (left + if (left > railRect.left + dp(0.5f)) gap else 0f).coerceAtMost(right)
                val drawR = right
                val isBloomOrRest = seg.kind != LiveChartStageOverlay.SegmentKind.STAGE

                stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
                stroke.color = accent
                if (seg.active) {
                    // Full-span soft base + vibrant progress hairline + live dot
                    val effectiveR = maxOf(drawR, drawL + dp(2f)).coerceAtMost(railRect.right)
                    stroke.strokeWidth = dp(2.0f)
                    stroke.alpha = if (style.isDark) 90 else 65
                    stroke.strokeCap = Paint.Cap.ROUND
                    canvas.drawLine(drawL, lineY, effectiveR, lineY, stroke)

                    val progX = drawL + (effectiveR - drawL) * seg.progress.coerceIn(0.08f, 1f)
                    stroke.strokeWidth = dp(2.4f)
                    stroke.alpha = 240
                    canvas.drawLine(drawL, lineY, progX, lineY, stroke)

                    accentPaint.style = Paint.Style.FILL
                    accentPaint.color = accent
                    accentPaint.alpha = if (style.isDark) 85 else 60
                    canvas.drawCircle(progX, lineY, dp(4.5f), accentPaint)
                    accentPaint.alpha = 255
                    canvas.drawCircle(progX, lineY, dp(2.4f), accentPaint)
                } else if (drawR - drawL >= dp(1.5f)) {
                    stroke.strokeWidth = dp(1.5f)
                    stroke.alpha = if (isBloomOrRest) 130 else 85
                    stroke.strokeCap = Paint.Cap.BUTT
                    canvas.drawLine(drawL, lineY, drawR, lineY, stroke)
                }
            }

            // Pass 2: Floating typography above the hairline (active segment prioritized so it never clips)
            val actionText = context.getString(R.string.live_stage_recipe_action)
            labels.typeface = TaskTypography.face(context, 400)
            val actionW = labels.measureText(actionText)
            val remLeft = lastSegRight + dp(10f)
            val remAvail = railRect.right - dp(2f) - remLeft
            val hasRightQueue = remAvail >= dp(36f)

            var activeReservedLeft = Float.POSITIVE_INFINITY
            val activeItem = rendered.lastOrNull { it.seg.active }
            if (activeItem != null) {
                val seg = activeItem.seg
                val isBloomOrRest = seg.kind != LiveChartStageOverlay.SegmentKind.STAGE
                val primaryPart = if (seg.targetText.isNotEmpty()) "${seg.id} ${seg.targetText}" else seg.id
                val subPart = if (seg.subText.isNotEmpty()) {
                    if (isBloomOrRest && seg.targetText.isEmpty()) " ${seg.subText}" else " · ${seg.subText}"
                } else ""

                labels.typeface = TaskTypography.face(context, 550)
                val primaryW = labels.measureText(primaryPart)
                labels.typeface = TaskTypography.face(context, 500)
                val subW = if (subPart.isNotEmpty()) labels.measureText(subPart) else 0f
                val fullW = primaryW + subW
                val segSpan = activeItem.right - activeItem.left

                val showInlineAction = !hasRightQueue && segSpan >= fullW + actionW + dp(18f)
                val maxLabelAvail = if (showInlineAction) segSpan - actionW - dp(12f)
                else maxOf(segSpan - dp(6f), dp(0f))

                val (drawPrimary, drawSub, _, startX) = when {
                    fullW <= maxLabelAvail -> {
                        val x = if (showInlineAction) activeItem.left + dp(4f)
                        else activeItem.left + (segSpan - fullW) / 2f
                        Quad(primaryPart, subPart, fullW, x)
                    }
                    primaryW <= maxLabelAvail -> {
                        val x = if (showInlineAction) activeItem.left + dp(4f)
                        else activeItem.left + (segSpan - primaryW) / 2f
                        Quad(primaryPart, "", primaryW, x)
                    }
                    else -> {
                        // Freshly started active segment at the right edge: right-align its compact label
                        // cleanly above the right edge while keeping the hairline truthful to real time.
                        val textToShow = if (primaryW <= railRect.width() * 0.45f) primaryPart else seg.id
                        labels.typeface = TaskTypography.face(context, 550)
                        val w = labels.measureText(textToShow)
                        val x = (activeItem.right - dp(2f) - w).coerceAtLeast(railRect.left + dp(2f))
                        Quad(textToShow, "", w, x)
                    }
                }

                activeReservedLeft = startX - dp(8f)
                labels.textAlign = Paint.Align.LEFT
                labels.typeface = TaskTypography.face(context, 550)
                labels.color = if (isBloomOrRest) style.warningInk else style.palette.ink
                labels.alpha = 248
                canvas.drawText(drawPrimary, startX, baseline, labels)
                if (drawSub.isNotEmpty()) {
                    labels.typeface = TaskTypography.face(context, 500)
                    labels.color = activeItem.accent
                    labels.alpha = 230
                    canvas.drawText(drawSub, startX + primaryW, baseline, labels)
                }
                if (showInlineAction) {
                    labels.typeface = TaskTypography.face(context, 400)
                    labels.color = style.palette.muted
                    labels.alpha = 200
                    labels.textAlign = Paint.Align.RIGHT
                    canvas.drawText(actionText, railRect.right - dp(2f), baseline, labels)
                }
            }

            // Completed segments: quiet frameless centered text (only if clear of active label)
            rendered.forEach { item ->
                if (item.seg.active) return@forEach
                val seg = item.seg
                val usableRight = minOf(item.right, activeReservedLeft)
                val avail = usableRight - item.left - dp(8f)
                if (avail <= dp(14f)) return@forEach
                val isBloomOrRest = seg.kind != LiveChartStageOverlay.SegmentKind.STAGE
                labels.typeface = TaskTypography.face(context, 400)
                labels.color = if (isBloomOrRest) style.warningInk else style.palette.muted
                labels.alpha = if (isBloomOrRest) 215 else 210
                labels.textAlign = Paint.Align.CENTER
                val full = buildString {
                    append(seg.id)
                    if (seg.targetText.isNotEmpty()) append(" ").append(seg.targetText)
                    if (seg.subText.isNotEmpty()) append(" · ").append(seg.subText)
                }
                val medium = if (seg.targetText.isNotEmpty()) "${seg.id} ${seg.targetText}" else seg.id
                val text = when {
                    labels.measureText(full) <= avail -> full
                    labels.measureText(medium) <= avail -> medium
                    labels.measureText(seg.id) <= avail -> seg.id
                    else -> null
                }
                if (text != null) {
                    canvas.drawText(text, (item.left + usableRight) / 2f, baseline, labels)
                }
            }

            // Upcoming stages queue in the remaining right space (never synthetic timestamps!)
            if (hasRightQueue) {
                labels.typeface = TaskTypography.face(context, 400)
                labels.color = style.palette.muted
                labels.alpha = 210
                labels.textAlign = Paint.Align.RIGHT
                val upcoming = overlay.upcomingStages
                val candidate = if (upcoming.isNotEmpty()) {
                    val fullChain = "▸ " + upcoming.joinToString(" → ") { "${it.id} ${it.targetText}" }
                    val nextOne = "▸ " + context.getString(R.string.live_stage_next_prefix, "${upcoming.first().id} ${upcoming.first().targetText}")
                    val countOnly = "▸ " + context.getString(R.string.live_stage_remaining_count, upcoming.size)
                    when {
                        labels.measureText(fullChain) <= remAvail -> fullChain
                        labels.measureText(nextOne) <= remAvail -> nextOne
                        labels.measureText(countOnly) <= remAvail -> countOnly
                        labels.measureText(actionText) <= remAvail -> actionText
                        else -> null
                    }
                } else {
                    actionText.takeIf { labels.measureText(it) <= remAvail }
                }
                if (candidate != null) {
                    canvas.drawText(candidate, railRect.right - dp(2f), baseline, labels)
                }
            }
        }

        canvas.restore()
        accentPaint.style = Paint.Style.FILL
        stroke.color = savedStrokeColor; stroke.alpha = savedStrokeAlpha
        stroke.strokeWidth = savedStrokeWidth; stroke.pathEffect = savedStrokeEffect
        stroke.strokeCap = savedStrokeCap; stroke.style = savedStrokeStyle
        labels.textSize = savedSize
        labels.color = savedColor
        labels.textAlign = savedAlign
        labels.alpha = savedAlpha
        labels.typeface = savedTypeface
    }

    private data class Quad(val a: String, val b: String, val c: Float, val d: Float)

    private fun drawIdleRecipeBlueprint(
        canvas: Canvas,
        box: RectF,
        overlay: LiveChartStageOverlay,
        data: FourMetricChartData,
        py: (Float, ChartRange) -> Float,
    ) {
        val stages = overlay.blueprintStages
        if (stages.isEmpty()) return

        val savedStrokeColor = stroke.color
        val savedStrokeAlpha = stroke.alpha
        val savedStrokeWidth = stroke.strokeWidth
        val savedStrokeEffect = stroke.pathEffect
        val savedStrokeStyle = stroke.style
        val savedLabelSize = labels.textSize
        val savedLabelColor = labels.color
        val savedLabelAlign = labels.textAlign
        val savedLabelAlpha = labels.alpha
        val savedTypeface = labels.typeface

        val shares = IdleBlueprintLayout.normalizedShares(stages)
        val pressureBlueprintRange = data.series.firstOrNull { it.metric == ChartMetric.PRESSURE }?.range
            ?: IdleBlueprintLayout.pressureAxis(stages)?.range ?: ChartRange(0f, 10f)
        val flowBlueprintRange = data.series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }?.range
            ?: IdleBlueprintLayout.flowAxis(stages)?.range ?: ChartRange(0f, 5f)
        val baseSp = if (compactLiveAxes) 10f else 11f
        val compactSp = 9f

        var curX = box.left
        val stepPath = Path()
        var lastMetric: ChartMetric? = null

        fun flushPath(metric: ChartMetric) {
            if (stepPath.isEmpty) return
            stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
            stroke.color = style.liveMetric(metric)
            stroke.alpha = if (style.isDark) 215 else 195
            stroke.strokeWidth = dp(2f)
            stroke.pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
            canvas.drawPath(stepPath, stroke)
            stepPath.reset()
        }

        fun compactTargetValue(stage: LiveChartStageOverlay.BlueprintStage): String =
            stage.targetValue?.let { String.format(Locale.ROOT, "%.1f", it) } ?: stage.targetText

        fun compactCondition(raw: String): String =
            raw.replace(" · ", " ").replace(" ", "")

        stages.forEachIndexed { idx, stage ->
            val segW = shares[idx] * box.width()
            val x0 = curX
            val x1 = if (idx == stages.lastIndex) box.right else curX + segW
            val cx = (x0 + x1) / 2f
            val isBloomOrRest = stage.kind != LiveChartStageOverlay.SegmentKind.STAGE

            if (idx > 0) {
                stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
                stroke.color = if (isBloomOrRest) style.warningBorder else style.palette.muted
                stroke.alpha = if (isBloomOrRest) 150 else 85
                stroke.strokeWidth = dp(1f)
                stroke.pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
                canvas.drawLine(x0, box.top, x0, box.bottom, stroke)
            }

            if (isBloomOrRest) {
                lastMetric?.let { flushPath(it); lastMetric = null }
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = style.warningInk
                accentPaint.alpha = if (style.isDark) 34 else 24
                canvas.drawRect(x0, box.top, x1, box.bottom, accentPaint)

                labels.typeface = TaskTypography.face(context, 550)
                labels.color = style.warningInk
                labels.alpha = 230
                labels.textAlign = Paint.Align.CENTER
                labels.textSize = style.palette.sp(baseSp.toInt())
                val single = "${stage.id} ${stage.targetText}"
                val avail = segW - dp(4f)
                if (labels.measureText(single) <= avail) {
                    canvas.drawText(single, cx, OpticalTextCentering.canvasBaseline(labels, box.centerY()), labels)
                } else {
                    val stackedSize = if (maxOf(labels.measureText(stage.id), labels.measureText(stage.targetText)) <= avail)
                        baseSp else compactSp
                    labels.textSize = style.palette.sp(stackedSize.toInt())
                    val fm = labels.fontMetrics
                    val lineH = fm.descent - fm.ascent
                    if (maxOf(labels.measureText(stage.id), labels.measureText(stage.targetText)) <= avail &&
                        box.height() >= lineH * 2.5f) {
                        val gapY = dp(1.5f)
                        val topBaseline = box.centerY() - gapY / 2f - fm.descent
                        val bottomBaseline = box.centerY() + gapY / 2f - fm.ascent
                        canvas.drawText(stage.id, cx, topBaseline, labels)
                        canvas.drawText(stage.targetText, cx, bottomBaseline, labels)
                    } else if (labels.measureText(stage.targetText) <= avail) {
                        canvas.drawText(stage.targetText, cx, OpticalTextCentering.canvasBaseline(labels, box.centerY()), labels)
                    }
                }
            } else {
                val metric = stage.targetMetric ?: ChartMetric.PRESSURE
                val range = if (metric == ChartMetric.WATER_FLOW) flowBlueprintRange else pressureBlueprintRange
                val value = (stage.targetValue ?: 0f).coerceIn(range.low, range.high)
                val y = py(value, range).coerceIn(box.top + dp(14f), box.bottom - dp(16f))

                accentPaint.style = Paint.Style.FILL
                accentPaint.color = style.liveMetric(metric)
                accentPaint.alpha = if (style.isDark) 34 else 22
                canvas.drawRect(x0 + dp(0.5f), y, x1 - dp(0.5f), box.bottom, accentPaint)

                if (lastMetric != null && lastMetric != metric) {
                    flushPath(lastMetric!!)
                    stepPath.moveTo(x0, y)
                } else if (stepPath.isEmpty) {
                    stepPath.moveTo(x0, y)
                } else {
                    stepPath.lineTo(x0, y)
                }
                stepPath.lineTo(x1, y)
                lastMetric = metric

                val avail = segW - dp(4f)
                // Target value label cleanly above step line (full -> compact numeric -> 9sp numeric)
                labels.typeface = TaskTypography.face(context, 550)
                labels.color = style.liveMetric(metric)
                labels.alpha = 235
                labels.textAlign = Paint.Align.CENTER
                labels.textSize = style.palette.sp(baseSp.toInt())
                val compactVal = compactTargetValue(stage)
                val targetToDraw = when {
                    labels.measureText(stage.targetText) <= avail -> stage.targetText
                    labels.measureText(compactVal) <= avail -> compactVal
                    else -> {
                        labels.textSize = style.palette.sp(compactSp.toInt())
                        compactVal.takeIf { labels.measureText(it) <= avail }
                    }
                }
                if (targetToDraw != null) {
                    val tfm = labels.fontMetrics
                    val labelY = (y - dp(5f) - tfm.descent).coerceAtLeast(box.top - tfm.ascent + dp(2f))
                    canvas.drawText(targetToDraw, cx, labelY, labels)
                }

                // Bottom condition label inside box (single line -> 2-line stacked -> stage id)
                labels.typeface = TaskTypography.face(context, 400)
                labels.color = style.palette.muted
                labels.alpha = 225
                labels.textAlign = Paint.Align.CENTER
                labels.textSize = style.palette.sp(baseSp.toInt())
                val fullFoot = "${stage.id} · ${stage.conditionText}"
                val fm = labels.fontMetrics
                if (labels.measureText(fullFoot) <= segW - dp(6f)) {
                    canvas.drawText(fullFoot, cx, box.bottom - dp(5f) - fm.descent, labels)
                } else {
                    val condShort = compactCondition(stage.conditionText)
                    val condPrimary = stage.conditionText.substringBefore(" · ").replace(" ", "")
                    labels.textSize = style.palette.sp(compactSp.toInt())
                    val cfm = labels.fontMetrics
                    val lineH = cfm.descent - cfm.ascent
                    val secondLine = when {
                        labels.measureText(condShort) <= avail -> condShort
                        condPrimary != condShort && labels.measureText(condPrimary) <= avail -> condPrimary
                        else -> null
                    }
                    val canStack = secondLine != null && (box.bottom - y) >= lineH * 2.2f + dp(8f)
                    if (canStack) {
                        val bottomBaseline = box.bottom - dp(4f) - cfm.descent
                        val topBaseline = bottomBaseline - lineH - dp(1f)
                        canvas.drawText(stage.id, cx, topBaseline, labels)
                        canvas.drawText(secondLine!!, cx, bottomBaseline, labels)
                    } else if (labels.measureText(stage.id) <= avail) {
                        canvas.drawText(stage.id, cx, box.bottom - dp(5f) - cfm.descent, labels)
                    }
                }
            }
            curX = x1
        }
        lastMetric?.let { flushPath(it) }

        stroke.color = savedStrokeColor; stroke.alpha = savedStrokeAlpha
        stroke.strokeWidth = savedStrokeWidth; stroke.pathEffect = savedStrokeEffect
        stroke.style = savedStrokeStyle
        labels.textSize = savedLabelSize; labels.color = savedLabelColor
        labels.textAlign = savedLabelAlign; labels.alpha = savedLabelAlpha
        labels.typeface = savedTypeface
    }

    private fun drawLiveStagePlotOverlay(
        canvas: Canvas,
        box: RectF,
        overlay: LiveChartStageOverlay,
        data: FourMetricChartData,
        timeStart: Long,
        timeEnd: Long,
        px: (Long) -> Float,
        py: (Float, ChartRange) -> Float,
    ) {
        val savedStrokeColor = stroke.color
        val savedStrokeAlpha = stroke.alpha
        val savedStrokeWidth = stroke.strokeWidth
        val savedStrokeEffect = stroke.pathEffect
        val savedStrokeStyle = stroke.style
        val savedLabelSize = labels.textSize
        val savedLabelColor = labels.color
        val savedLabelAlign = labels.textAlign
        val savedLabelAlpha = labels.alpha
        val savedTypeface = labels.typeface

        labels.textSize = style.palette.sp(10)
        val tagFm = labels.fontMetrics

        overlay.observedSegments.forEach { seg ->
            if (seg.endMs < timeStart || seg.startMs > timeEnd) return@forEach
            val x0 = px(seg.startMs.coerceIn(timeStart, timeEnd)).coerceIn(box.left, box.right)
            val x1 = px(seg.endMs.coerceIn(timeStart, timeEnd)).coerceIn(box.left, box.right)
            val isBloomOrRest = seg.kind != LiveChartStageOverlay.SegmentKind.STAGE

            // Soft amber band for observed bloom pause / sequence rest
            if (isBloomOrRest && x1 > x0) {
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = style.warningInk
                accentPaint.alpha = if (style.isDark) 34 else 24
                canvas.drawRect(x0, box.top, x1, box.bottom, accentPaint)
            }

            // Stage cut vertical dashed line
            if (seg.startMs > timeStart && x0 > box.left + dp(1f) && x0 < box.right - dp(1f)) {
                stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
                stroke.color = if (isBloomOrRest) style.warningInk else style.palette.muted
                stroke.alpha = if (isBloomOrRest) 165 else 105
                stroke.strokeWidth = dp(1.1f)
                stroke.pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
                canvas.drawLine(x0, box.top, x0, box.bottom, stroke)
            }

            // Observed / active target guide line (strictly <= observed endMs, never synthetic future)
            val targetMetric = seg.targetMetric
            val targetVal = seg.targetValue
            if (!isBloomOrRest && targetMetric != null && targetVal != null && x1 > x0 + dp(2f)) {
                val metricSeries = data.series.firstOrNull { it.metric == targetMetric }
                if (metricSeries != null) {
                    val ty = py(targetVal, metricSeries.range)
                    if (ty in box.top..box.bottom) {
                        val metricColor = style.liveMetric(targetMetric)
                        stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
                        stroke.color = metricColor
                        stroke.alpha = if (seg.active) 175 else 110
                        stroke.strokeWidth = dp(if (seg.active) 1.5f else 1.2f)
                        stroke.pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
                        canvas.drawLine(x0, ty, x1, ty, stroke)

                        if (seg.active) {
                            val chipText = context.getString(R.string.live_stage_target_chip, seg.targetText)
                            labels.typeface = TaskTypography.face(context, 500)
                            val labelW = labels.measureText(chipText)
                            val labelH = tagFm.descent - tagFm.ascent
                            // Frameless colored annotation anchored at the left start of the dashed guide line,
                            // kept well clear of LiveEndpointLabelLayer's right-edge readout badges.
                            val labelLeft = (x0 + dp(6f)).coerceAtLeast(box.left + dp(6f))
                            val endpointGuardPx = dp(86f)
                            val clearsEndpointBadges = (labelLeft + labelW <= x1 - endpointGuardPx) ||
                                (x1 < box.right - endpointGuardPx && labelLeft + labelW <= x1 - dp(6f))
                            val preferAbove = ty - dp(3f) - labelH >= box.top + dp(4f)
                            val labelBaseline = if (preferAbove) ty - dp(3f) - tagFm.descent
                            else (ty + dp(3f) - tagFm.ascent).coerceAtMost(box.bottom - dp(3f) - tagFm.descent)
                            if (clearsEndpointBadges && labelLeft + labelW <= box.right - dp(4f)) {
                                labels.color = metricColor
                                labels.alpha = 225
                                labels.textAlign = Paint.Align.LEFT
                                canvas.drawText(chipText, labelLeft, labelBaseline, labels)
                            }
                        }
                    }
                }
            }
        }

        accentPaint.style = Paint.Style.FILL
        stroke.color = savedStrokeColor; stroke.alpha = savedStrokeAlpha
        stroke.strokeWidth = savedStrokeWidth; stroke.pathEffect = savedStrokeEffect
        stroke.style = savedStrokeStyle
        labels.textSize = savedLabelSize; labels.color = savedLabelColor
        labels.textAlign = savedLabelAlign; labels.alpha = savedLabelAlpha
        labels.typeface = savedTypeface
    }

    /** Quiet 1dp horizontal dashed next-cut yield target line + minimal right label, decoupled from stage overlay toggle. */
    private fun drawNextCutYieldGuide(
        canvas: Canvas,
        box: RectF,
        guide: NextCutYieldGuide,
        data: FourMetricChartData,
        timeStart: Long,
        timeEnd: Long,
        px: (Long) -> Float,
        py: (Float, ChartRange) -> Float,
    ) {
        val nextYieldG = guide.targetGrams
        if (nextYieldG <= 0f) return
        val yieldSeries = data.series.firstOrNull { it.metric == ChartMetric.YIELD }
            ?: data.series.firstOrNull { it.metric == ChartMetric.WEIGHT }
            ?: return
        val ty = py(nextYieldG, yieldSeries.range)
        if (ty !in box.top..box.bottom) return

        val savedStrokeColor = stroke.color
        val savedStrokeAlpha = stroke.alpha
        val savedStrokeWidth = stroke.strokeWidth
        val savedStrokeEffect = stroke.pathEffect
        val savedStrokeStyle = stroke.style
        val savedLabelSize = labels.textSize
        val savedLabelColor = labels.color
        val savedLabelAlign = labels.textAlign
        val savedLabelAlpha = labels.alpha
        val savedTypeface = labels.typeface

        val yieldColor = style.liveMetric(ChartMetric.YIELD)
        val lineStartX = px(guide.stageStartMs.coerceIn(timeStart, timeEnd)).coerceIn(box.left, box.right)
        val baseDrawLeft = if (box.right - lineStartX > dp(48f)) lineStartX else box.left

        labels.textSize = style.palette.sp(10)
        val tagFm = labels.fontMetrics
        val targetTxt = context.getString(
            if (guide.isFinalStage) R.string.live_stage_final_yield_target else R.string.live_stage_next_yield_cut,
            if (nextYieldG % 1f == 0f) "${nextYieldG.toInt()}g"
            else String.format(Locale.ROOT, "%.1fg", nextYieldG),
        )
        labels.typeface = TaskTypography.face(context, 500)
        labels.color = yieldColor
        labels.alpha = 225
        // Keep minimal label clear of right-edge live endpoint readout bubbles on all viewports
        val endpointGuardPx = dp(88f)
        val labelW = labels.measureText(targetTxt)
        val labelRight = box.right - endpointGuardPx
        val labelLeft = labelRight - labelW
        val canPlaceClearRight = labelLeft >= box.left + dp(6f)
        val drawLeft = if (canPlaceClearRight) {
            minOf(baseDrawLeft, (labelLeft - dp(4f)).coerceAtLeast(box.left))
        } else {
            box.left
        }

        stroke.reset(); stroke.isAntiAlias = true; stroke.style = Paint.Style.STROKE
        stroke.color = yieldColor
        stroke.alpha = 155
        stroke.strokeWidth = dp(1f)
        stroke.pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
        canvas.drawLine(drawLeft, ty, box.right, ty, stroke)

        val labelBaseline = (ty - dp(3f) - tagFm.descent).coerceAtLeast(box.top + dp(12f))
        if (canPlaceClearRight) {
            labels.textAlign = Paint.Align.RIGHT
            canvas.drawText(targetTxt, labelRight, labelBaseline, labels)
        } else if (box.left + dp(6f) + labelW <= box.right - dp(4f)) {
            labels.textAlign = Paint.Align.LEFT
            canvas.drawText(targetTxt, box.left + dp(6f), labelBaseline, labels)
        }

        stroke.color = savedStrokeColor; stroke.alpha = savedStrokeAlpha
        stroke.strokeWidth = savedStrokeWidth; stroke.pathEffect = savedStrokeEffect
        stroke.style = savedStrokeStyle
        labels.textSize = savedLabelSize; labels.color = savedLabelColor
        labels.textAlign = savedLabelAlign; labels.alpha = savedLabelAlpha
        labels.typeface = savedTypeface
    }
}

/** A permanent atomic number/unit group. Updating it never changes its native baseline contract. */
internal class HistoryQuantity(context: Context, private val style: ExtractionHistoryVisualStyle,
    id: String, large: Boolean = true, focus: Boolean = false) : android.widget.LinearLayout(context) {
    val number = style.palette.text("—", if (focus) style.focus else if (large) TaskProductVisualStyle.largeValue else TaskProductVisualStyle.shareMetric, "$id/number")
    val unit = style.palette.text("", if (focus) style.focusUnit else TaskProductVisualStyle.auxiliary, "$id/unit", true)
    init {
        tag = id; orientation = HORIZONTAL; isBaselineAligned = true; gravity = android.view.Gravity.BOTTOM
        addView(number, LayoutParams(-2, -2)); addView(unit, LayoutParams(-2, -2).apply { marginStart = style.palette.dp(8) })
    }
    fun present(value: String, suffix: String?) {
        if (number.text.toString() != value) number.text = value
        unit.text = suffix.orEmpty(); unit.visibility = if (suffix == null) GONE else VISIBLE
        contentDescription = listOfNotNull(value, suffix).joinToString(" ")
    }
}

/** Natural-width display groups; they wrap as whole groups, never by breaking a number from its unit. */
internal class HistoryVisualFlow(context: Context, gap: Int, private val rowGap: Int = gap) : android.view.ViewGroup(context) {
    var horizontalGapPx = gap
        set(value) {
            require(value >= 0)
            if (field != value) { field = value; forceLayout() }
        }
    override fun generateDefaultLayoutParams() = LayoutParams(-2, -2)
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec)
        var x = 0; var y = 0; var row = 0
        for (index in 0 until childCount) {
            val view = getChildAt(index); if (view.visibility == GONE) continue
            view.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + view.measuredWidth > available) { y += row + rowGap; x = 0; row = 0 }
            x += view.measuredWidth + horizontalGapPx; row = maxOf(row, view.measuredHeight)
        }
        setMeasuredDimension(resolveSize(available, widthMeasureSpec), resolveSize(y + row, heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = 0; var y = 0; var row = 0
        for (index in 0 until childCount) {
            val view = getChildAt(index); if (view.visibility == GONE) continue
            if (x > 0 && x + view.measuredWidth > width) { y += row + rowGap; x = 0; row = 0 }
            val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x - view.measuredWidth else x
            view.layout(left, y, left + view.measuredWidth, y + view.measuredHeight)
            x += view.measuredWidth + horizontalGapPx; row = maxOf(row, view.measuredHeight)
        }
    }
}

/** Two permanent toolbar groups share one row only when both real natural widths can be honored. */
internal class HistoryToolbarRow(context: Context, private val gap: Int, private val rowGap: Int = gap,
    private val firstMinimum: () -> Int) : android.view.ViewGroup(context) {
    private var inline = false
    override fun generateDefaultLayoutParams() = LayoutParams(-2, -2)
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        check(childCount == 2)
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val second = getChildAt(1)
        val first = getChildAt(0)
        if (second.visibility == GONE) {
            first.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY), natural)
            setMeasuredDimension(available, resolveSize(first.measuredHeight, heightMeasureSpec))
            return
        }
        second.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), natural)
        inline = firstMinimum() + gap + second.measuredWidth <= available
        first.measure(MeasureSpec.makeMeasureSpec(if (inline) available - gap - second.measuredWidth else available, MeasureSpec.EXACTLY), natural)
        setMeasuredDimension(available, resolveSize(if (inline) maxOf(first.measuredHeight, second.measuredHeight)
            else first.measuredHeight + rowGap + second.measuredHeight, heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val first = getChildAt(0); val second = getChildAt(1)
        fun place(view: android.view.View, x: Int, y: Int) {
            val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x - view.measuredWidth else x
            view.layout(left, y, left + view.measuredWidth, y + view.measuredHeight)
        }
        place(first, 0, 0)
        if (second.visibility != GONE) {
            place(second, if (inline) first.measuredWidth + gap else 0,
                if (inline) (height - second.measuredHeight) / 2 else first.measuredHeight + rowGap)
        }
    }
}
