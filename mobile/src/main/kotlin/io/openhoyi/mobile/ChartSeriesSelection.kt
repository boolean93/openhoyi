package io.openhoyi.mobile

/** Display preference only. Never passed to recording or device control. */
internal object ChartSeriesSelection {
    const val PREFERENCES = "chart_series"
    const val VISIBLE_KEY = "visible"
    const val LEVER_VISIBLE_KEY = "lever_opening_visible"
    const val LEVER_DEFAULT_VISIBLE = true
    val defaults: Set<ChartMetric> = liveMetrics.toSet()
    fun decode(names: Set<String>?): Set<ChartMetric> = names?.mapNotNull { name ->
        selectableLiveMetrics.firstOrNull { it.name == name }
    }?.toSet()?.takeIf { it.isNotEmpty() } ?: defaults
    fun animationState(state: LiveAxisAnimation.AxisState, visible: Set<ChartMetric>): LiveAxisAnimation.AxisState =
        state.copy(
            ranges = state.ranges.filterKeys { it in visible && it != ChartMetric.LEVER_OPENING },
            steps = state.steps.filterKeys { it in visible && it != ChartMetric.LEVER_OPENING },
        )
    fun toggle(current: Set<ChartMetric>, metric: ChartMetric): Set<ChartMetric> =
        if (metric !in current) current + metric else (current - metric).takeIf { it.isNotEmpty() } ?: current
}

/**
 * Coordinates attach/detach listener lifecycle and `"chart_series"` preference updates so
 * cross-screen series toggles immediately refresh selector capsules without leaking listeners.
 */
internal class ChartSeriesPreferenceSync(
    private val readVisible: () -> Set<ChartMetric>,
    private val registerListener: ((String?) -> Unit) -> (() -> Unit),
    private val onVisibleChanged: (Set<ChartMetric>) -> Unit,
) {
    private var unregister: (() -> Unit)? = null
    private var lastVisible: Set<ChartMetric>? = null
    val isListening: Boolean get() = unregister != null

    fun attach() {
        if (unregister == null) {
            unregister = registerListener { key ->
                if (key == null || key == ChartSeriesSelection.VISIBLE_KEY || key == ChartSeriesSelection.LEVER_VISIBLE_KEY) sync()
            }
        }
        sync()
    }

    fun detach() {
        unregister?.invoke()
        unregister = null
    }

    fun sync(forceNotify: Boolean = false): Set<ChartMetric> {
        val current = readVisible()
        if (forceNotify || lastVisible != current) {
            lastVisible = current
            onVisibleChanged(current)
        }
        return current
    }
}
