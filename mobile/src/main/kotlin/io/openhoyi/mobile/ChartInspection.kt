package io.openhoyi.mobile

/** An actual observation, never an interpolated or independently carried-forward metric. */
internal object ChartInspection {
    fun nearestIndex(points: List<ShotPoint>, elapsedMs: Long): Int? {
        if (points.isEmpty()) return null
        val target = elapsedMs.coerceAtLeast(0)
        val found = points.binarySearchBy(target) { it.elapsedMs }
        if (found >= 0) return found
        val after = -found - 1
        if (after == 0) return 0
        if (after == points.size) return points.lastIndex
        return if (target - points[after - 1].elapsedMs <= points[after].elapsedMs - target) after - 1 else after
    }
    fun values(point: ShotPoint, liveFlow: Boolean = false, flow: Float? = null, includeLiveWeight: Boolean = false): Map<ChartMetric, Float?> = linkedMapOf<ChartMetric, Float?>().apply {
        put(ChartMetric.PRESSURE, point.chartPressureBar)
        put(ChartMetric.WATER, point.waterTenthsMl / 10f)
        if (liveFlow && includeLiveWeight) put(ChartMetric.WATER_FLOW, point.chartWaterFlowMlPerSecond)
        put(if (liveFlow) ChartMetric.FLOW else ChartMetric.WEIGHT,
            if (liveFlow) flow else point.weightHundredthsGram?.div(100f))
        put(ChartMetric.TEMPERATURE, point.displayTemperatureC)
        if ((liveFlow && includeLiveWeight) || (!liveFlow && point.beverageHundredthsGram != null)) {
            put(ChartMetric.YIELD, point.beverageHundredthsGram?.div(100f))
        }
        point.chartLeverOpeningPercent?.let { put(ChartMetric.LEVER_OPENING, it) }
    }
}
