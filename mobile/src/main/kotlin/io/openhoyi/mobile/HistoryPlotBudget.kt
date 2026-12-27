package io.openhoyi.mobile

/** The vertical bands used by the real non-comparison Canvas bounds. */
internal object HistoryPlotBudget {
    fun top(line: Float, density: Float, live: Boolean) = line * 1.5f + (if (live) 8f else 16f) * density
    fun bottom(line: Float, density: Float, live: Boolean) = line * (if (live) 1.5f else 2.5f) + (if (live) 12f else 24f) * density
    fun minimumHeight(line: Float, density: Float, live: Boolean, plotDp: Float): Int {
        require(line.isFinite() && density.isFinite() && plotDp.isFinite() && line > 0f && density > 0f && plotDp > 0f)
        return kotlin.math.ceil(plotDp * density + top(line, density, live) + bottom(line, density, live)).toInt()
    }
}

/**
 * Pure chart height budget for [StandaloneHistoryPlot].
 *
 * Tablets (`phoneLandscape == false`) preserve the exact legacy formula.
 * Short phone landscape viewports size the chart to fill the remaining first-screen viewport below
 * the merged header so the entire four-axis plot and bottom X-axis fit on screen without clipping,
 * while footer metrics and personal notes remain smoothly reachable by scrolling down.
 */
internal object StandaloneHistoryViewportBudget {
    const val TABLET_PLOT_MINIMUM_DP = 160f
    const val PHONE_LANDSCAPE_PLOT_MINIMUM_DP = 112f

    data class Result(
        val chartHeightPx: Int,
        val contentHeightPx: Int,
        val firstScreenChartBottomPx: Int,
    )

    fun compute(
        viewportHeightPx: Int,
        topChromePx: Int,
        footerChromePx: Int,
        chartMarginsPx: Int,
        chartMinimumPx: Int,
        notesHeightPx: Int,
        initialNotesCapPx: Int,
        phoneLandscape: Boolean,
    ): Result {
        val chartHeight = if (phoneLandscape) {
            val firstScreenAvailable = (viewportHeightPx - topChromePx - chartMarginsPx).coerceAtLeast(0)
            maxOf(chartMinimumPx, firstScreenAvailable)
        } else {
            val chrome = topChromePx + footerChromePx
            val initialNotesSpace = minOf(notesHeightPx, initialNotesCapPx)
            maxOf(chartMinimumPx, viewportHeightPx - chrome - chartMarginsPx - initialNotesSpace)
        }
        val contentHeight = topChromePx + chartMarginsPx + chartHeight + footerChromePx + notesHeightPx
        val firstScreenBottom = topChromePx + chartMarginsPx + chartHeight
        return Result(
            chartHeightPx = chartHeight,
            contentHeightPx = contentHeight,
            firstScreenChartBottomPx = firstScreenBottom,
        )
    }
}

/**
 * Pure gap detection shared by live and historical single-cup charts.
 *
 * Leading/trailing non-brewing lever transition frames (`brewing == false`) and initial pre-scale
 * frames before the first scale weight reading do not split a continuous shot into segments, so
 * they must not trigger false-positive gap warnings. Genuine >1500 ms telemetry stalls, mid-shot
 * pressure dropouts (outside confirmed closed-valve pause baselines), and mid-shot scale dropouts
 * are still reported accurately.
 */
internal object ShotSampleGapPolicy {
    fun hasGaps(samples: List<ShotPoint>, livePauseBaseline: Boolean = false): Boolean {
        if (samples.isEmpty()) return false
        if (samples.zipWithNext().any { (a, b) -> b.elapsedMs - a.elapsedMs > 1500L }) return true
        val firstWeight = samples.indexOfFirst { it.weightHundredthsGram != null }
        val lastWeight = samples.indexOfLast { it.weightHundredthsGram != null }
        if (firstWeight >= 0 && lastWeight > firstWeight) {
            for (index in (firstWeight + 1) until lastWeight) {
                if (samples[index].weightHundredthsGram == null) return true
            }
        }
        val pauses = if (livePauseBaseline) FourMetricChartProjection.pauseBaselines(samples) else emptySet()
        fun hasPressure(point: ShotPoint): Boolean =
            point.chartPressureBar != null || point.elapsedMs in pauses
        val firstPressure = samples.indexOfFirst(::hasPressure)
        val lastPressure = samples.indexOfLast(::hasPressure)
        if (firstPressure >= 0 && lastPressure > firstPressure) {
            for (index in (firstPressure + 1) until lastPressure) {
                if (!hasPressure(samples[index])) return true
            }
        }
        return false
    }
}
