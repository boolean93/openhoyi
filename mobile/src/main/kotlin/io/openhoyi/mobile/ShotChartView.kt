package io.openhoyi.mobile

import android.content.Context
import android.widget.FrameLayout

/** Historical samples use the same physical units, independent ranges and gaps as the live plot. */
class ShotChartView(context: Context) : FrameLayout(context) {
    internal constructor(
        context: Context,
        visual: ExtractionHistoryVisualStyle,
        embeddedHistory: Boolean = false,
        standalonePlotMinimumDp: Float? = null,
        compactPhoneStandalone: Boolean = false,
    ) : this(context) {
        removeView(chart)
        chart = ExtractionOverlayView(
            context,
            visual,
            embeddedHistory,
            standalonePlotMinimumDp,
            compactPhoneStandalone = compactPhoneStandalone,
        )
        addView(chart, LayoutParams(-1, -1))
    }
    private var chart = ExtractionOverlayView(context)
    internal val standaloneLegendOverlapsAxes get() = chart.standaloneLegendOverlapsAxes
    internal fun standaloneMinimumPlotHeight(width: Int) = chart.standaloneMinimumPlotHeight(width)
    internal fun standaloneExplanationHeight(width: Int) = chart.standaloneExplanationHeight(width)
    internal val standalonePlotMinimumHeightPx get() = chart.standalonePlotMinimumHeightPx
    internal val standaloneHeaderMinimumHeightPx get() = chart.standaloneHeaderMinimumHeightPx
    internal val plotRendererMode get() = chart.plotRendererMode
    internal val visualEvidence get() = chart.visualEvidence
    internal val embeddedExplanationView get() = chart.embeddedExplanationView
    internal fun createSeriesSelector(compactHeight: Boolean = false): ChartSeriesSelector =
        ChartSeriesSelector(chart, compactHeight = compactHeight)
    private var revision = 0L

    var stageMarkersMs: List<Long>
        get() = chart.stageMarkersMs
        set(value) { chart.stageMarkersMs = value }

    var points: List<ShotPoint> = emptyList()
        set(value) {
            field = value
            // A history selection is a complete source, not an expanding live-cup range.
            chart.traceIdentity = "history-${++revision}"
            chart.points = value
        }

    init { addView(chart, LayoutParams(-1, -1)) }
}
