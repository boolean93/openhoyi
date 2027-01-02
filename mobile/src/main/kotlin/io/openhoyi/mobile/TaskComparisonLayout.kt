package io.openhoyi.mobile

import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import kotlin.math.ceil

private val comparisonMetrics = listOf(
    ChartMetric.PRESSURE,
    ChartMetric.WATER,
    ChartMetric.WATER_FLOW,
    ChartMetric.TEMPERATURE,
    ChartMetric.WEIGHT,
    ChartMetric.YIELD,
    ChartMetric.LEVER_OPENING,
)

/** One scroll surface for the cup controls, individual metrics and record details. */
internal class TaskComparisonLayout(activity: ThemedActivity, visual: ExtractionHistoryVisualStyle) : ScrollView(activity) {
    private val style = visual.palette
    val toolbar = style.column("product/comparison/toolbar-body")
    val summary = style.column("product/comparison/summary")
    val details = style.column("product/comparison/details")
    private val message = style.text("", TaskProductVisualStyle.auxiliary, "comparison-chart-message", secondary = true)
    private val charts = style.column("comparison-charts")
    private var renderedData: TwoCupComparisonData? = null
    private var sharedInspectedTimeMs: Long? = null
    private val sections = comparisonMetrics.map { metric ->
        ComparisonChartSection(activity, visual, metric) { nextTime ->
            updateSharedInspectTime(nextTime)
        }
    }

    private fun updateSharedInspectTime(nextTime: Long?) {
        if (sharedInspectedTimeMs == nextTime && sections.all { it.inspectedTimeMs == nextTime }) return
        sharedInspectedTimeMs = nextTime
        sections.forEach { it.setInspectedTime(nextTime) }
    }

    init {
        tag = "comparison-scroll"
        val content = style.column("product/comparison/workspace")
        addView(content, LayoutParams(-1, -2))
        style.add(content, toolbar)
        style.add(content, summary)
        style.add(content, message, 12)
        style.add(content, charts, 12)
        sections.forEachIndexed { index, section -> style.add(charts, section, if (index == 0) 0 else 16) }
        style.add(content, details, 16)
    }

    fun showCharts(data: TwoCupComparisonData, status: String) {
        if (message.text.toString() != status) message.text = status
        message.visibility = if (status.isEmpty()) GONE else VISIBLE
        charts.visibility = if (data.hasAlignedSamples) VISIBLE else GONE
        val dataChanged = renderedData !== data
        renderedData = data
        if (dataChanged) {
            sharedInspectedTimeMs = null
        }
        sections.forEach { it.show(data) }
        if (dataChanged) {
            sections.forEach { it.setInspectedTime(null) }
        }
    }
}

private class ComparisonChartSection(
    private val activity: ThemedActivity,
    visual: ExtractionHistoryVisualStyle,
    private val metric: ChartMetric,
    onInspectTimeChange: (Long?) -> Unit,
) : LinearLayout(activity) {
    private val style = visual.palette
    private val firstInk = visual.metric(metric)
    private val secondInk = visual.comparisonReferenceInk
    private val title = style.text(when (metric) {
        ChartMetric.PRESSURE -> activity.getString(R.string.task_comparison_pressure)
        ChartMetric.WATER -> activity.getString(R.string.task_comparison_water)
        ChartMetric.WATER_FLOW -> activity.getString(R.string.task_comparison_water_flow)
        ChartMetric.TEMPERATURE -> activity.getString(R.string.task_comparison_temperature)
        ChartMetric.WEIGHT -> activity.getString(R.string.task_comparison_weight)
        ChartMetric.YIELD -> activity.getString(R.string.task_comparison_yield)
        ChartMetric.LEVER_OPENING -> activity.getString(R.string.task_comparison_lever_opening, "%")
        ChartMetric.FLOW -> error("Flow is not a saved comparison metric")
    }, TaskProductVisualStyle.section)
    private val legend = style.text("", TaskProductVisualStyle.auxiliary, "comparison-source-legend-${metric.name}")
    private val chart = TwoCupChartView(activity, visual).apply {
        this.metric = this@ComparisonChartSection.metric
        tag = "comparison-chart-${metric.name}"
        this.onInspectTimeChange = onInspectTimeChange
    }
    private val notice = style.text("", TaskProductVisualStyle.auxiliary, "comparison-chart-notice-${metric.name}", secondary = true)
    private var renderedData: TwoCupComparisonData? = null

    init {
        tag = "comparison-chart-section-${metric.name}"
        orientation = VERTICAL
        val padding = style.dp(12)
        setPadding(padding, padding, padding, padding)
        background = style.shape(style.surface, true)
        keepOwnBackdropTreatment()
        ViewCompat.setAccessibilityHeading(title, true)
        val header = HistoryToolbarRow(activity, style.dp(16), style.dp(4)) {
            ceil(Layout.getDesiredWidth(title.text, title.paint)).toInt()
        }
        header.addView(title)
        header.addView(legend)
        style.add(this, header)
        addView(chart, LayoutParams(-1, chart.minimumChartHeight(plotMinimumDp = 160f)).apply { topMargin = style.dp(4) })
        style.add(this, notice, 4)
    }

    val inspectedTimeMs: Long? get() = chart.inspectedTimeMs

    fun setInspectedTime(timeMs: Long?) {
        chart.inspectedTimeMs = timeMs
    }

    fun show(data: TwoCupComparisonData) {
        if (renderedData === data) return
        renderedData = data
        chart.setComparisonData(data)
        val series = chart.focusedSeries
        val hasFirst = series?.current?.isNotEmpty() == true
        val hasSecond = series?.reference?.isNotEmpty() == true
        if (metric == ChartMetric.LEVER_OPENING && !hasFirst && !hasSecond) {
            visibility = GONE
            return
        }
        visibility = VISIBLE
        chart.visibility = if (hasFirst || hasSecond) VISIBLE else GONE
        legend.visibility = chart.visibility
        legend.text = SpannableStringBuilder().apply {
            fun label(value: String, color: Int) {
                if (isNotEmpty()) append("\u2003")
                val start = length
                append(value)
                setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (hasFirst) label("A ━ ${activity.getString(R.string.journal_first)}", firstInk)
            if (hasSecond) label("B ┄ ${activity.getString(R.string.journal_second)}", secondInk)
        }
        val unavailable = when (metric) {
            ChartMetric.WEIGHT -> availability(data, hasFirst, hasSecond,
                R.string.task_comparison_no_weight, R.string.task_comparison_no_weight_both)
            ChartMetric.YIELD -> availability(data, hasFirst, hasSecond,
                R.string.task_comparison_no_yield, R.string.task_comparison_no_yield_both)
            ChartMetric.LEVER_OPENING -> availability(data, hasFirst, hasSecond,
                R.string.task_comparison_no_lever_opening, R.string.task_comparison_no_lever_opening_both)
            else -> null
        }
        val estimates = if (metric == ChartMetric.YIELD && series != null) estimatedYield(series) else null
        val explanation = listOfNotNull(unavailable, estimates).joinToString("\n")
        notice.text = explanation
        notice.visibility = if (explanation.isEmpty()) GONE else VISIBLE
    }

    private fun estimatedYield(series: MetricChartSeries): String? {
        val estimatedCups = listOfNotNull(
            "A".takeIf { series.current.any { segment -> segment.any(ChartValue::estimated) } },
            "B".takeIf { series.reference.any { segment -> segment.any(ChartValue::estimated) } },
        )
        return estimatedCups.takeIf { it.isNotEmpty() }?.let {
            activity.getString(R.string.task_comparison_estimated_yield, it.joinToString(" / "))
        }
    }

    private fun availability(data: TwoCupComparisonData, hasFirst: Boolean, hasSecond: Boolean,
        missingOne: Int, missingBoth: Int): String? = when {
        !hasFirst && !hasSecond -> activity.getString(missingBoth)
        !hasFirst && data.firstTimeline.points.isNotEmpty() -> activity.getString(missingOne, "A")
        !hasSecond && data.secondTimeline.points.isNotEmpty() -> activity.getString(missingOne, "B")
        else -> null // A cup with no matching timeline is already flagged once above the charts.
    }
}
