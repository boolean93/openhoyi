package io.openhoyi.mobile

import android.app.Instrumentation
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.widget.ScrollView
import android.widget.Spinner

/** Real controls and actual cup identities. No journal or sample mutations. */
internal object TwoCupComparisonPageChecks {
    val metrics = listOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.WATER_FLOW, ChartMetric.TEMPERATURE, ChartMetric.WEIGHT, ChartMetric.YIELD)

    fun chart(root: View, metric: ChartMetric): TwoCupChartView =
        checkNotNull(root.findViewWithTag<TwoCupChartView>("comparison-chart-${metric.name}")) { "Missing chart for $metric" }

    fun section(root: View, metric: ChartMetric): View =
        checkNotNull(root.findViewWithTag<View>("comparison-chart-section-${metric.name}")) { "Missing section for $metric" }

    fun run(test: Instrumentation, activity: BrewComparisonActivity, captureMetric: (TwoCupChartView) -> Unit) {
        fun main(action: () -> Unit) {
            var failure: Throwable? = null
            test.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        fun id(name: String) = BrewComparisonActivity::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(activity) as String?
        fun await(condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 10000
            while (true) {
                var ready = false
                main { ready = condition() }
                if (ready) return
                check(SystemClock.elapsedRealtime() < deadline) { "Two-cup control did not settle" }
                SystemClock.sleep(25)
            }
        }
        val root = activity.window.decorView
        val scroll = checkNotNull(root.findViewWithTag<ScrollView>("comparison-scroll"))
        val charts = metrics.map { chart(root, it) }
        val pressure = charts.first()
        val firstSelector = root.findViewWithTag<Spinner>("comparison-first")
        val secondSelector = root.findViewWithTag<Spinner>("comparison-second")
        val swap = root.findViewWithTag<View>("comparison-swap")
        fun summary(column: Int) = (0..2).map {
            val row = root.findViewWithTag<android.widget.LinearLayout>("comparison-summary-row-$it")
            (row.getChildAt(column + 1) as android.widget.TextView).text.toString()
        }
        val differences = root.findViewWithTag<ComparisonDifferenceSummary>("comparison-difference-summary")
        fun difference(metric: ComparisonDifferences.Metric) =
            root.findViewWithTag<android.widget.TextView>("comparison-difference-${metric.name}")
        fun assertDifference(label: Int, description: Int, metric: ComparisonDifferences.Metric, vararg args: String) {
            val line = difference(metric)
            val expected = activity.getString(R.string.comparison_difference_line, activity.getString(label),
                activity.getString(description, *args))
            check(line.text.toString() == expected) { "${metric.name}: expected $expected, got ${line.text}" }
        }
        fun assertDifferences(swapped: Boolean) {
            val aHigher = if (swapped) R.string.comparison_difference_b_higher else R.string.comparison_difference_a_higher
            assertDifference(R.string.comparison_difference_peak_pressure, aHigher, ComparisonDifferences.Metric.PRESSURE, "0.5 bar")
            assertDifference(R.string.comparison_difference_last_water, aHigher, ComparisonDifferences.Metric.WATER, "0.4 mL")
            assertDifference(R.string.comparison_difference_median_temperature, aHigher, ComparisonDifferences.Metric.TEMPERATURE, "0.5 °C")
            assertDifference(R.string.comparison_difference_last_net_weight, aHigher, ComparisonDifferences.Metric.NET_WEIGHT, "1.30 g")
        }
        var originalSummaries = emptyList<List<String>>()
        var first: String? = null
        var second: String? = null
        var originalFirstPosition = 0
        var firstSamples = emptyList<ShotPoint>()
        var secondSamples = emptyList<ShotPoint>()
        main {
            first = id("firstId"); second = id("secondId")
            check(first != null && second != null && first != second)
            firstSamples = pressure.firstPoints; secondSamples = pressure.secondPoints
            check(firstSamples.size >= 2 && secondSamples.size >= 2)
            originalSummaries = listOf(summary(0), summary(1))
            originalFirstPosition = firstSelector.selectedItemPosition
            assertDifferences(swapped = false)
            check(differences.isShown)
            check(root.findViewWithTag<View>("comparison-metric") == null) { "Comparison still has metric tabs" }
            val sections = metrics.map { section(scroll, it) }
            check(sections.all { it.isShown && it.height > 0 })
            sections.zipWithNext().forEach { (above, below) ->
                val upper = IntArray(2)
                val lower = IntArray(2)
                above.getLocationInWindow(upper); below.getLocationInWindow(lower)
                check(upper[1] + above.height <= lower[1]) { "Comparison sections are not stacked in order: ${above.tag}, ${below.tag}" }
            }
            if (activity.resources.configuration.let {
                it.screenWidthDp >= 1000 && it.screenHeightDp >= 600 && it.fontScale <= 1.05f
            }) {
                listOf(swap, firstSelector, secondSelector).forEach { control ->
                    val bounds = Rect()
                    check(control.isShown && control.getGlobalVisibleRect(bounds) &&
                        bounds.width() == control.width && bounds.height() == control.height && control.height > 0) {
                        "Comparison toolbar control clipped: ${control.tag} $bounds / ${control.width}x${control.height}"
                    }
                }
                check(pressure.width >= root.width * .8f) { "Comparison plot must span the landscape task area" }
                check(pressure.getGlobalVisibleRect(Rect())) { "Pressure should be visible without scrolling on the landscape tablet" }
            }
        }
        try {
            charts.zip(metrics).forEach { (chart, metric) ->
                val section = section(scroll, metric)
                main { section.requestRectangleOnScreen(Rect(0, 0, section.width, section.height), true) }
                test.waitForIdleSync()
                main {
                    check(chart.isShown && chart.metric == metric)
                    check(chart.firstPoints == firstSamples && chart.secondPoints == secondSamples)
                    check(chart.focusedSeries?.metric == metric && chart.plotBounds.height() >= HoyiUi.dp(activity, 96))
                    val series = requireNotNull(chart.focusedSeries)
                    check(series.current.flatten().isNotEmpty() && series.reference.flatten().isNotEmpty() &&
                        series.current != series.reference) { "Distinct two-cup fixture collapsed for $metric" }
                    val bounds = Rect()
                    check(chart.getGlobalVisibleRect(bounds) && bounds.width() == chart.width && bounds.height() == chart.height) {
                        "Comparison chart cannot be fully scrolled into view: $metric $bounds"
                    }
                    if (metric == ChartMetric.WEIGHT || metric == ChartMetric.YIELD) {
                        fun terminalValue(points: List<ShotPoint>) = requireNotNull(points.last().let {
                            if (metric == ChartMetric.WEIGHT) it.weightHundredthsGram else it.beverageHundredthsGram
                        }) / 100f
                        check(series.current.last().last().value == terminalValue(firstSamples))
                        check(series.reference.last().last().value == terminalValue(secondSamples))
                    }
                }
                captureMetric(chart)
            }
            // The real placeholder must clear identity and data, not only its displayed chip.
            main { scroll.scrollTo(0, 0); firstSelector.setSelection(0) }
            test.waitForIdleSync()
            await { id("firstId") == null && !scroll.isLayoutRequested }
            main {
                check(charts.all { !it.isShown && it.firstPoints.isEmpty() && it.secondPoints.isEmpty() })
                check(root.findViewWithTag<View>("comparison-chart-message").isShown)
                check(summary(0) == listOf("—", "—", "—")) { "Cleared cup retained stale outcome values" }
                check(differences.visibility == View.GONE) { "Cleared cup retained stale differences" }
                firstSelector.setSelection(originalFirstPosition)
            }
            test.waitForIdleSync()
            await { id("firstId") == first && pressure.firstPoints == firstSamples && pressure.secondPoints == secondSamples }
            main {
                swap.requestRectangleOnScreen(Rect(0, 0, swap.width, swap.height), true)
            }
            test.waitForIdleSync()
            main {
                val bounds = Rect()
                check(swap.getGlobalVisibleRect(bounds) && bounds.height() == swap.height && bounds.width() == swap.width)
                check(swap.isEnabled && swap.isClickable && swap.height >= HoyiUi.dp(activity, 48) && swap.performClick())
            }
            test.waitForIdleSync()
            await { id("firstId") == second && id("secondId") == first && !scroll.isLayoutRequested }
            main {
                check(charts.all { it.firstPoints == secondSamples && it.secondPoints == firstSamples })
                assertDifferences(swapped = true)
                val lastDifference = difference(ComparisonDifferences.Metric.NET_WEIGHT)
                lastDifference.requestRectangleOnScreen(Rect(0, 0, lastDifference.width, lastDifference.height), true)
                check(summary(0) == originalSummaries[1] && summary(1) == originalSummaries[0]) { "Outcome table did not follow cup identities" }
                check(firstSelector.selectedItemPosition != secondSelector.selectedItemPosition)
            }
            test.waitForIdleSync()
            main {
                val lastDifference = difference(ComparisonDifferences.Metric.NET_WEIGHT)
                val bounds = Rect()
                check(lastDifference.getGlobalVisibleRect(bounds) && bounds.height() == lastDifference.height &&
                    bounds.width() == lastDifference.width && lastDifference.height > 0) {
                    "Last difference row is not fully scrollable into view: $bounds"
                }
            }
        } finally {
            main {
                if (id("firstId") == second && id("secondId") == first) check(swap.performClick())
                if (id("firstId") == null) firstSelector.setSelection(originalFirstPosition)
                scroll.scrollTo(0, 0)
            }
            test.waitForIdleSync()
            await { id("firstId") == first && id("secondId") == second && !scroll.isLayoutRequested }
        }
    }
}
