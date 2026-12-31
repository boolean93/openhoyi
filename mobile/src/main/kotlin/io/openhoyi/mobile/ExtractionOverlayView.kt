package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewConfiguration
import android.view.MotionEvent
import android.graphics.RectF
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/** A display-only, shared-time plot. Each metric retains its own physical range. */
internal class ExtractionOverlayView(context: Context, private val visual: ExtractionHistoryVisualStyle? = null,
    private val embeddedHistory: Boolean = false, private val standalonePlotMinimumDp: Float? = null,
    private val allowSampleInspection: Boolean = true, private val compactLiveAxes: Boolean = false,
    private val compactPhoneStandalone: Boolean = false) : LinearLayout(context) {
    private val productRenderer = visual?.let {
        ProductHistoryChartRenderer(context, it, liveMode = !embeddedHistory,
            standaloneAxes = standalonePlotMinimumDp != null && !compactPhoneStandalone, embeddedHistory = embeddedHistory,
            compactLiveAxes = compactLiveAxes || compactPhoneStandalone)
    }
    internal val standalonePlotMinimumHeightPx get() = standaloneMinimumPlotHeight(measuredWidth.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels)
    internal fun standaloneMinimumPlotHeight(width: Int) = standalonePlotMinimumDp?.let {
        configureStandaloneLegendBand(width)
        val renderer = requireNotNull(productRenderer)
        val visibleData = displayedData(data)
        if (compactPhoneStandalone) {
            renderer.minimumCompactStandaloneHeight(width, visibleData, focusMetric, it, historicalSnapshot = true)
        } else {
            renderer.minimumHeightForPlot(it) + kotlin.math.ceil(renderer.standaloneTitleExtra(
                width, visibleData) + renderer.standaloneLegendExtra()).toInt()
        }
    }
    internal fun standaloneExplanationHeight(width: Int = measuredWidth): Int {
        if (!compactPhoneStandalone || explanation.visibility != VISIBLE) return 0
        explanation.measure(
            MeasureSpec.makeMeasureSpec(width.coerceAtLeast(dp(96f).toInt()), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        return explanation.measuredHeight
    }
    internal val standaloneHeaderMinimumHeightPx: Int? get() = standalonePlotMinimumDp?.let {
        // Real whole controls and individual original text lines must remain revealable in the native scroll.
        fun lineHeight(view: View): Int = when(view) {
            is TextView -> view.layout?.let { layout -> (0 until layout.lineCount).maxOfOrNull {
                layout.getLineBottom(it)-layout.getLineTop(it) } } ?: 0
            is ViewGroup -> (0 until view.childCount).maxOfOrNull { lineHeight(view.getChildAt(it)) } ?: 0
            else -> 0
        }
        maxOf(ceil(dp(48f)).toInt(), buttons.values.maxOfOrNull { it.measuredHeight } ?: 0, lineHeight(headerContent))
    }
    internal val plotRendererMode get() = productRenderer?.plotRendererMode
    internal val visualEvidence get() = productRenderer?.evidence ?: org.json.JSONArray()
    var points: List<ShotPoint> = emptyList()
        set(value) {
            if (field == value) return
            val old = field
            val oldReveal = revealThroughMs ?: old.lastOrNull()?.elapsedMs
            val now = android.os.SystemClock.elapsedRealtime()
            val updateGap = lastPointUpdateAt?.let { now - it } ?: 250L
            if (value != old) lastPointUpdateAt = now
            lastUpdateGapMs = updateGap
            if (pendingTraceReset) {
                // The Activity sets a new cup identity before replacing its points; once the new
                // observations arrive the fresh time axis is applied.
                pendingTraceReset = false
                snapAxisOnNextBuild = true
            }
            // Keep a running axis animation; the rebuild only retargets it when needed.
            stopRevealTransition()
            field = value; rebuildProjection()
            if (liveChart && old.isNotEmpty() && value.size > old.size && value.take(old.size) == old &&
                value.last().elapsedMs-old.last().elapsedMs <= 1500 &&
                value.drop(old.size).all { it.brewing == old.last().brewing && it.statusBits == old.last().statusBits } &&
                ChartMetric.PRESSURE !in unavailableLiveMetrics)
                startRenderTransition(if (oldReveal != null) minOf(oldReveal, value.last().elapsedMs)
                    else old.last().elapsedMs, updateGap)
        }
    var reference: List<ShotPoint> = emptyList()
        set(value) {
            if (field == value) return
            stopRenderTransition()
            // A curve selection change is a new static preview context, not a progress step.
            snapAxisOnNextBuild = true
            field = value
            rebuildProjection()
        }
    var traceIdentity: String? = null
        set(value) {
            if (field == value) return
            field = value
            stopRenderTransition()
            inspectedTime = null
            cachedFlowPoints = null
            cachedFlowValues = emptyList()
            previousRanges = emptyMap()
            lastPointUpdateAt = null
            // The Activity sets identity before replacing points; do not animate or retain the
            // old cup range, and defer the fresh time axis to the points replacement.
            pendingTraceReset = true
            snapAxisOnNextBuild = true
            lastYExpansionAt = 0L
            previousSteps = emptyMap()
            yExpansionStarted = false
            rebuildProjection()
            previousRanges = emptyMap()
            lastPointUpdateAt = null
        }
    var referenceLabel: String? = null
        set(value) { if (field != value) { field = value; updateDescription() } }
    var stageMarkersMs: List<Long> = emptyList()
        set(value) { if (field != value) { field = value; plot.invalidate() } }
    var nextCutYieldGuide: NextCutYieldGuide? = null
        set(value) { if (field != value) { field = value; plot.invalidate() } }
    var stageOverlay: LiveChartStageOverlay? = null
        set(value) { if (field != value) { field = value; updatePlotEnabled(); plot.invalidate(); updateDescription() } }
    var onRecipeOverlayClick: (() -> Unit)? = null
        set(value) { if (field != value) { field = value; updatePlotEnabled() } }
    var compactRunningExplanation = false
        set(value) { if (field != value) { field = value; updateDescription() } }
    private var fullExplanation = ""
    fun overviewExplanation(): String {
        if (liveCompactChrome) return listOfNotNull(
            data.observedThroughMs?.let { context.getString(R.string.task_chart_summary_observed,seconds(it)) } ?: context.getString(R.string.live_chart_no_data),
            referenceLabel?.takeIf { reference.isNotEmpty() },
            context.getString(R.string.legacy_detail_missing_heading).takeIf { hasGaps() },
            context.getString(R.string.live_pressure_pause_explanation).takeIf { data.pauseBaselineMs.isNotEmpty() },
            stageOverlay?.honestyNote?.takeIf { it.isNotBlank() },
        ).joinToString("\n")
        return listOf(fullExplanation, explanation.text.toString(),
        context.getString(R.string.task_chart_independent, metricName(focusMetric), focusMetric.unit),
        context.getString(R.string.live_pressure_pause_explanation).takeIf { data.pauseBaselineMs.isNotEmpty() }.orEmpty())
        .filter { it.isNotBlank() }.distinct().let { blocks ->
            blocks.filter { block -> blocks.none { other -> other.length > block.length && block in other } }
        }.joinToString("\n")
    }

    internal var inspectedTime: Long? = null
        private set
    private var cachedFlowPoints: List<ShotPoint>? = null
    private var cachedFlowValues: List<Float?> = emptyList()
    private fun liveFlowValues(): List<Float?> {
        if (!liveChart) return emptyList()
        if (cachedFlowPoints !== points) {
            cachedFlowPoints = points
            cachedFlowValues = CurveDisplaySmoother.liveCupFlow(points)
        }
        return cachedFlowValues
    }
    private val axisPreferences = context.getSharedPreferences(FixedChartAxes.PREFERENCES, Context.MODE_PRIVATE)
    private var fixedAxes = axisPreferences.getBoolean(FixedChartAxes.KEY, FixedChartAxes.DEFAULT)
    private var fixedInitialTimeSeconds = FixedChartAxes.readInitialTimeSeconds(axisPreferences)
    private val axisPreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == FixedChartAxes.KEY || key == FixedChartAxes.INITIAL_TIME_SECONDS_KEY) refreshAxisPreference()
    }
    private fun refreshAxisPreference() {
        val next = axisPreferences.getBoolean(FixedChartAxes.KEY, FixedChartAxes.DEFAULT)
        val nextSeconds = FixedChartAxes.readInitialTimeSeconds(axisPreferences)
        val modeChanged = next != fixedAxes
        if (!modeChanged && nextSeconds == fixedInitialTimeSeconds) return
        fixedAxes = next
        fixedInitialTimeSeconds = nextSeconds
        if (!liveChart || (!fixedAxes && !modeChanged)) return
        stopRenderTransition()
        previousRanges = emptyMap()
        previousSteps = emptyMap()
        yExpansionStarted = false
        lastYExpansionAt = 0L
        snapAxisOnNextBuild = true
        rebuildProjection()
    }
    private var previousRanges: Map<ChartMetric, ChartRange> = emptyMap()
    private var data = FourMetricChartProjection.build(emptyList(), emptyList())
    private var selected: ChartMetric? = null
    private val seriesPreferences = context.getSharedPreferences(ChartSeriesSelection.PREFERENCES, Context.MODE_PRIVATE)
    private val seriesPreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == ChartSeriesSelection.VISIBLE_KEY || key == ChartSeriesSelection.LEVER_VISIBLE_KEY) refreshSeriesPreference()
    }
    var visibleMetrics: Set<ChartMetric> = ChartSeriesSelection.decode(seriesPreferences.getStringSet(ChartSeriesSelection.VISIBLE_KEY, null))
        private set
    private var userExplicitlyHidYieldForAdvanced = false
    var forceDefaultYieldForAdvanced: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) userExplicitlyHidYieldForAdvanced = false
            rebuildProjection()
            requestLayout()
        }
    var leverOpeningVisible: Boolean = seriesPreferences.getBoolean(ChartSeriesSelection.LEVER_VISIBLE_KEY, ChartSeriesSelection.LEVER_DEFAULT_VISIBLE)
        private set
    /**
     * Enables the monochrome left-lever opening curve on the live extraction page ONLY during pure
     * left-lever manual extraction (or when inspecting its retained trace). Always false for auto
     * curves and right-lever auto extraction.
     */
    var leverOpeningEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            rebuildProjection()
            requestLayout()
        }
    val leverOpeningAvailable: Boolean
        get() = if (standalonePlotMinimumDp != null || embeddedHistory) {
            points.any { it.chartLeverOpeningPercent != null } || reference.any { it.chartLeverOpeningPercent != null }
        } else {
            leverOpeningEnabled
        }
    val availableSelectableMetrics: List<ChartMetric>
        get() = if (leverOpeningAvailable) selectableLiveMetrics + ChartMetric.LEVER_OPENING else selectableLiveMetrics
    val effectiveVisibleMetrics: Set<ChartMetric>
        get() {
            var set = visibleMetrics
            if (forceDefaultYieldForAdvanced && !userExplicitlyHidYieldForAdvanced) {
                set = set + ChartMetric.YIELD
            }
            if (leverOpeningAvailable && leverOpeningVisible) {
                set = set + ChartMetric.LEVER_OPENING
            }
            return set
        }
    internal fun refreshSeriesPreference() {
        val next = ChartSeriesSelection.decode(seriesPreferences.getStringSet(ChartSeriesSelection.VISIBLE_KEY, null))
        val nextLever = seriesPreferences.getBoolean(ChartSeriesSelection.LEVER_VISIBLE_KEY, ChartSeriesSelection.LEVER_DEFAULT_VISIBLE)
        if (next == visibleMetrics && nextLever == leverOpeningVisible) return
        val flowChanged = (ChartMetric.WATER_FLOW in visibleMetrics) != (ChartMetric.WATER_FLOW in next) ||
            (ChartMetric.FLOW in visibleMetrics) != (ChartMetric.FLOW in next)
        visibleMetrics = next
        leverOpeningVisible = nextLever
        if (selected !in next) selected = null
        if (flowChanged) {
            previousRanges = previousRanges - setOf(ChartMetric.WATER_FLOW, ChartMetric.FLOW)
            previousSteps = previousSteps - setOf(ChartMetric.WATER_FLOW, ChartMetric.FLOW)
            snapAxisOnNextBuild = true
            rebuildProjection()
            requestLayout()
        } else {
            updateSelection()
            requestLayout()
            plot.invalidate()
            updateDescription()
        }
    }
    fun toggleMetric(metric: ChartMetric): Boolean {
        if (metric == ChartMetric.LEVER_OPENING) {
            leverOpeningVisible = !leverOpeningVisible
            seriesPreferences.edit().putBoolean(ChartSeriesSelection.LEVER_VISIBLE_KEY, leverOpeningVisible).apply()
            plot.invalidate()
            updateDescription()
            return true
        }
        if (metric == ChartMetric.YIELD && forceDefaultYieldForAdvanced) {
            val currentlyVisible = ChartMetric.YIELD in effectiveVisibleMetrics
            if (currentlyVisible && ChartMetric.YIELD !in visibleMetrics) {
                userExplicitlyHidYieldForAdvanced = true
                rebuildProjection()
                requestLayout()
                return true
            } else if (!currentlyVisible && userExplicitlyHidYieldForAdvanced) {
                userExplicitlyHidYieldForAdvanced = false
                rebuildProjection()
                requestLayout()
                return true
            }
        }
        val next = ChartSeriesSelection.toggle(visibleMetrics, metric)
        if (next == visibleMetrics) return false
        if (metric == ChartMetric.YIELD) {
            userExplicitlyHidYieldForAdvanced = ChartMetric.YIELD !in next
        }
        val flowChanged = metric == ChartMetric.WATER_FLOW || metric == ChartMetric.FLOW
        visibleMetrics = next
        seriesPreferences.edit().putStringSet(ChartSeriesSelection.VISIBLE_KEY, next.map { it.name }.toSet()).apply()
        if (selected !in next) selected = null
        if (flowChanged) {
            previousRanges = previousRanges - setOf(ChartMetric.WATER_FLOW, ChartMetric.FLOW)
            previousSteps = previousSteps - setOf(ChartMetric.WATER_FLOW, ChartMetric.FLOW)
            snapAxisOnNextBuild = true
            rebuildProjection()
            requestLayout()
        } else {
            updateSelection()
            requestLayout() // The live name/unit pairs may occupy a different number of bands.
            plot.invalidate()
            updateDescription()
        }
        return true
    }
    fun metricReadout(metric: ChartMetric): String {
        val latest = data.series.firstOrNull { it.metric == metric }?.current?.lastOrNull()?.lastOrNull()
            ?.takeIf { it.elapsedMs == data.observedThroughMs && metric !in unavailableLiveMetrics &&
                !(metric == ChartMetric.PRESSURE && it.elapsedMs in data.pauseBaselineMs) }
        if (metric == ChartMetric.LEVER_OPENING) {
            return latest?.let { "${kotlin.math.round(it.value).toInt().coerceIn(0, 100)}%" } ?: "— %"
        }
        return "${latest?.let { (if (it.estimated) "≈ " else "") + format(it.value) } ?: "—"} ${displayUnit(metric)}"
    }
    private fun displayedData(source: FourMetricChartData): FourMetricChartData =
        SharedFlowAxis.filterVisible(source, effectiveVisibleMetrics, liveChart)
    private val focusMetric get() = selected?.takeIf { !liveChart || it in visibleMetrics } ?: (if (liveChart) selectableLiveMetrics.firstOrNull { it in visibleMetrics } else null) ?: ChartMetric.PRESSURE
    private val buttons = linkedMapOf<ChartMetric, Button>()
    private val focusIndicators=linkedMapOf<ChartMetric,Drawable>()
    private val liveTiles = linkedMapOf<ChartMetric, android.widget.FrameLayout>()
    private val liveTileNames = linkedMapOf<ChartMetric, TextView>()
    private val liveValues = linkedMapOf<ChartMetric, Pair<TextView, TextView>>()
    private val liveRanges = linkedMapOf<ChartMetric, TextView>()
    private var dualFlowBody: LinearLayout? = null
    private var dualWaterName: TextView? = null
    private var dualWaterNumber: TextView? = null
    private var dualCupName: TextView? = null
    private var dualCupNumber: TextView? = null
    private var singleFlowDisplayMetric: ChartMetric = ChartMetric.FLOW
    private fun currentFlowMode(): SharedFlowAxis.Mode =
        SharedFlowAxis.mode(displayedData(data), unavailableLiveMetrics, historicalSnapshot = standalonePlotMinimumDp != null)
    private fun activeTileBody(tile: android.widget.FrameLayout): View =
        if (tile === liveTiles[ChartMetric.FLOW] && dualFlowBody?.visibility == VISIBLE) requireNotNull(dualFlowBody)
        else tile.getChildAt(0)
    private val liveChart get() = visual != null && !embeddedHistory
    private var renderTimeStart = 0L
    private var renderTimeEnd = 10_000L
    private var revealThroughMs: Long? = null
    private var lastPointUpdateAt: Long? = null
    private var renderAnimator: android.animation.ValueAnimator? = null
    /** Currently rendered axis state; [data] holds the same values while an animation runs. */
    private var renderedRanges: Map<ChartMetric, ChartRange> = emptyMap()
    private var renderedSteps: Map<ChartMetric, Float> = emptyMap()
    private var axisAnimator: android.animation.ValueAnimator? = null
    private var pendingTraceReset = false
    private var snapAxisOnNextBuild = false
    private var lastUpdateGapMs = 250L
    /** Realtime Y axes may batch at most one expansion per interval; clipping ignores it. */
    private var lastYExpansionAt = 0L
    private val yExpansionIntervalMs = 3_000L
    private var previousSteps: Map<ChartMetric, Float> = emptyMap()
    /** False until this cup's first Y expansion, which synchronises all recipe-targeted axes. */
    private var yExpansionStarted = false
    private fun stopRevealTransition() {
        val oldRender = renderAnimator
        renderAnimator = null
        oldRender?.cancel()
        revealThroughMs = null
    }
    private fun stopRenderTransition() {
        stopRevealTransition()
        // Cancelling the axis animation must not snap it to its target: keep the last interpolated
        // state so the next target redraws from what is actually on screen.
        cancelAxisAnimation()
        renderTimeStart = data.timeStartMs
        renderTimeEnd = data.timeEndMs
    }
    /** Curve reveal only; the realtime axis has its own animation (see rebuildProjection). */
    private fun startRenderTransition(oldObserved: Long, updateGap: Long) {
        val target = data.observedThroughMs ?: return
        revealThroughMs = oldObserved
        renderAnimator = android.animation.ValueAnimator.ofFloat(0f,1f).apply {
            duration = LiveChartGeometry.revealDuration(updateGap)
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { animation ->
                val fraction = animation.animatedValue as Float
                revealThroughMs = oldObserved + ((target-oldObserved)*fraction).toLong()
                plot.postInvalidateOnAnimation()
            }
            addListener(object: android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (renderAnimator === animation) { renderAnimator = null; revealThroughMs = null; plot.invalidate() }
                }
            })
            start()
        }
    }
    private var axisTargetState: LiveAxisAnimation.AxisState? = null
    /** Newest projected cup while an axis animation runs, so every frame draws current samples. */
    private var axisLatestTarget: FourMetricChartData? = null
    private fun renderedAxisState() = if (renderedRanges.isEmpty()) LiveAxisAnimation.state(data)
        else LiveAxisAnimation.AxisState(renderedRanges, renderedSteps, renderTimeEnd, renderTimeStart)

    /** Stops a running axis animation while preserving the currently rendered interpolated axis. */
    private fun cancelAxisAnimation() {
        val old = axisAnimator
        axisAnimator = null
        axisTargetState = null
        old?.cancel()
    }

    private fun snapAxis(target: FourMetricChartData) {
        cancelAxisAnimation()
        axisLatestTarget = target
        data = target
        renderTimeStart = target.timeStartMs
        renderTimeEnd = target.timeEndMs
        renderedRanges = target.series.associate { it.metric to it.range }
        renderedSteps = target.series.associate { it.metric to it.step }
        if (liveChart) buttons.forEach { (metric, button) -> updateLegendText(metric, button) }
        plot.invalidate()
    }

    private fun animationState(state: LiveAxisAnimation.AxisState) =
        ChartSeriesSelection.animationState(state, visibleMetrics)

    private fun animateAxis(target: FourMetricChartData) {
        val to = animationState(LiveAxisAnimation.state(target))
        // A later observation usually repeats the same axis target; let the running animation
        // finish instead of cancelling and restarting on every frame of data.
        if (axisAnimator != null && LiveAxisAnimation.sameTarget(axisTargetState?.let(::animationState), to)) {
            axisLatestTarget = target
            data = LiveAxisAnimation.apply(target, renderedAxisState())
            plot.invalidate()
            return
        }
        val from = animationState(renderedAxisState())
        if (axisAnimator != null) cancelAxisAnimation()
        if (LiveAxisAnimation.sameTarget(from, to)) { snapAxis(target); return }
        val plan = LiveAxisAnimation.transition(from, to, lastUpdateGapMs)
        if (plan.kind == LiveAxisAnimation.TransitionKind.NONE) { snapAxis(target); return }
        startAxisAnimation(from, to, target, plan)
    }

    private fun startAxisAnimation(from: LiveAxisAnimation.AxisState,
        to: LiveAxisAnimation.AxisState, target: FourMetricChartData,
        plan: LiveAxisAnimation.Transition) {
        cancelAxisAnimation()
        axisTargetState = to
        axisLatestTarget = target
        data = LiveAxisAnimation.apply(target, from)
        val animator = android.animation.ValueAnimator.ofFloat(0f,1f).apply {
            duration = plan.durationMs
            interpolator = if (plan.kind == LiveAxisAnimation.TransitionKind.SCROLL)
                android.view.animation.LinearInterpolator()
            else android.view.animation.DecelerateInterpolator()
            addUpdateListener { animation ->
                val state = LiveAxisAnimation.interpolate(from, to, animation.animatedValue as Float)
                renderedRanges = state.ranges
                renderedSteps = state.steps
                renderTimeStart = state.timeStartMs
                renderTimeEnd = state.timeEndMs
                // Draw the newest observed samples with the interpolated axis, not the snapshot
                // captured when this transition started.
                data = LiveAxisAnimation.apply(axisLatestTarget ?: target, state)
                plot.postInvalidateOnAnimation()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    // Keep the last interpolated frame; the caller decides the next target.
                    if (axisAnimator === animation) { axisAnimator = null; axisTargetState = null }
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (axisAnimator === animation) {
                        axisAnimator = null
                        axisTargetState = null
                        snapAxis(axisLatestTarget ?: target)
                    }
                }
            })
        }
        axisAnimator = animator
        animator.start()
    }
    /** Recipe target ranges: the realtime Y axes prefer landing on these on their first expansion. */
    var expectedRanges: Map<ChartMetric, ChartRange> = emptyMap()
        set(value) {
            if (field == value) return
            field = value
            if (!liveChart) return
            lastYExpansionAt = 0L
            // A late recipe resolution (profile still loading / selection changed) must still get
            // the cup's first synchronised expansion.
            yExpansionStarted = false
            rebuildProjection()
        }
    var unavailableLiveMetrics: Set<ChartMetric> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            if (liveChart) {
                stopRevealTransition(); plot.invalidate()
                buttons.forEach { (metric, button) -> updateLegendText(metric, button) }
                updateDescription()
            }
        }
    private val legend = LegendLayout(context)
    private var compactMode = false
    private val compactNotice = TextView(context).apply {
        tag = "chart-compact-notice"
        textSize = 14f
        text = context.getString(R.string.task_chart_compact_notice)
        setTextColor(context.getColor(R.color.chart_label))
        setPadding(dp(6f).toInt(), dp(4f).toInt(), dp(6f).toInt(), dp(4f).toInt())
        visibility = GONE
    }
    private val explanation = TextView(context).apply {
        textSize = TaskVisualTokens.SUPPORTING_SP.toFloat()
        setTextColor(context.getColor(R.color.chart_label))
        setPadding(dp(TaskVisualTokens.RELATED_GAP_DP.toFloat()).toInt(), 0,
            dp(TaskVisualTokens.RELATED_GAP_DP.toFloat()).toInt(), dp(TaskVisualTokens.RELATED_GAP_DP.toFloat()).toInt())
    }
    /** Only embedded History owns this same live TextView outside the plot header; no copied projection. */
    internal val embeddedExplanationView: TextView?
        get() = explanation.takeIf { visual != null && embeddedHistory }
    private val referenceCaption = TextView(context).apply {
        tag = "chart-reference-caption"
        textSize = TaskVisualTokens.SUPPORTING_SP.toFloat()
        setTextColor(context.getColor(R.color.chart_label))
        setPadding(dp(TaskVisualTokens.RELATED_GAP_DP.toFloat()).toInt(), 0,
            dp(TaskVisualTokens.RELATED_GAP_DP.toFloat()).toInt(), dp(TaskVisualTokens.RELATED_GAP_DP.toFloat()).toInt())
        visibility = GONE
    }
    private val fixedAxisNotice = TextView(context).apply {
        tag = "product/extraction/fixed-axis-notice"
        textSize = TaskVisualTokens.SUPPORTING_SP.toFloat()
        setTextColor(context.getColor(R.color.chart_label))
        setPadding(dp(6f).toInt(), 0, dp(6f).toInt(), dp(4f).toInt())
        visibility = GONE
    }
    private val headerContent = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(compactNotice, LayoutParams(-1, -2))
        addView(legend, LayoutParams(-1, -2))
        if ((visual == null || !embeddedHistory) && !compactPhoneStandalone) addView(explanation, LayoutParams(-1, -2))
        addView(referenceCaption, LayoutParams(-1, -2))
    }
    private val header = ScrollView(context).apply {
        if (visual != null && !embeddedHistory) tag = "product/extraction/chart-header"
        isFillViewport = false
        addView(headerContent, ViewGroup.LayoutParams(-1, -2))
    }
    private val plot = MetricPlot(context).apply { tag = "chart-plot" }
    private val compactTop = android.widget.FrameLayout(context)
    private var gauge: LivePressureGauge? = null
    var liveHeaderHeightPx: Int = dp(48f).toInt()
        set(value) {
            val next = value.coerceAtLeast(dp(40f).toInt())
            if (field != next) { field = next; requestLayout() }
        }
    var liveCompactChrome: Boolean = false
        set(value) {
            if (field == value || !liveChart) return
            field = value
            configureLiveChrome()
            requestLayout()
        }
    /** Presentation budget only: query unchanged renderer gutters, never alter an axis or range. */
    fun liveHeightForPlotAspect(width:Int,ratio:Float):Int {
        val probeHeight=dp(1000f).toInt()
        val box=productRenderer?.bounds(width,probeHeight,displayedData(data),focusMetric,false) ?: return dp(320f).toInt()
        return kotlin.math.ceil(liveHeaderHeightPx+fixedAxisNoticeHeight(width)+probeHeight-box.height()+box.width()*ratio).toInt().coerceAtLeast(dp(260f).toInt())
    }
    internal fun fixedAxisNoticeHeight(width: Int = measuredWidth): Int {
        if (fixedAxisNotice.visibility != VISIBLE) return 0
        fixedAxisNotice.measure(MeasureSpec.makeMeasureSpec(width.coerceAtLeast(dp(96f).toInt()), MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return fixedAxisNotice.measuredHeight
    }
    fun minimumLiveHeight(width: Int): Int = liveHeaderHeightPx + fixedAxisNoticeHeight(width) + (productRenderer?.let {
        it.minimumHeightForPlot(160f) + ceil(it.liveCaptionExtra(width, displayedData(data), focusMetric)).toInt()
    } ?: dp(220f).toInt())
    /** Reparents the same interactive metric controls, preserving telemetry and accessibility. */
    fun attachLiveReadouts(parent: LinearLayout) {
        check(liveCompactChrome)
        (legend.parent as? ViewGroup)?.removeView(legend)
        if (parent.orientation == VERTICAL) {
            visual?.palette?.let { style ->
                legend.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(style.surface)
                    cornerRadius = dp(12f)
                    setStroke(dp(1f).toInt().coerceAtLeast(1), style.border)
                }
                legend.setPadding(dp(4f).toInt(), dp(2f).toInt(), dp(4f).toInt(), dp(2f).toInt())
                legend.keepOwnBackdropTreatment()
            }
            parent.addView(legend, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f).toInt() })
        } else {
            parent.addView(legend, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    private fun configureLiveChrome() {
        if (!liveCompactChrome) return
        removeView(header)
        addView(compactTop,0,LayoutParams(-1,liveHeaderHeightPx))
        liveTiles.forEach { (metric,tile) ->
            tile.background = null
            val body = tile.getChildAt(0) as LinearLayout
            body.orientation = HORIZONTAL; body.gravity = android.view.Gravity.CENTER_VERTICAL
            body.setPadding(dp(8f).toInt(),0,dp(8f).toInt(),0)
            body.layoutParams = android.widget.FrameLayout.LayoutParams(-1,-2,android.view.Gravity.CENTER_VERTICAL)
            val name = body.getChildAt(0) as TextView
            // Vertical LinearLayout gave this label MATCH_PARENT width; it must not consume a horizontal row.
            name.layoutParams = LayoutParams(-2,-2)
            name.compoundDrawablePadding = dp(5f).toInt()
            requireNotNull(visual).palette.apply(name, TaskProductVisualStyle.Type(14,400,20))
            liveValues[metric]?.let { (number, unit) ->
                requireNotNull(visual).palette.apply(number, TaskProductVisualStyle.Type(17,500,24))
                number.fontFeatureSettings = "tnum"
                requireNotNull(visual).palette.apply(unit, TaskProductVisualStyle.Type(13,400,20))
                number.setTextColor(if(liveCompactChrome) requireNotNull(visual).palette.ink else metricColor(metric))
                unit.setTextColor(if(liveCompactChrome) requireNotNull(visual).palette.muted else metricColor(metric))
            }
            name.setTextColor(if(liveCompactChrome) requireNotNull(visual).palette.muted else metricColor(metric))
            val quantity = body.getChildAt(1) as LinearLayout
            quantity.layoutParams = LayoutParams(-2,-2).apply { marginStart = dp(5f).toInt() }
            quantity.visibility = VISIBLE
            liveRanges[metric]?.visibility = GONE
        }
        rebuildProjection()
    }


    init {
        orientation = VERTICAL
        setBackgroundColor(when {
            compactPhoneStandalone && visual?.palette?.studio == true -> Color.TRANSPARENT
            embeddedHistory && visual != null -> visual.embeddedChartSurface
            else -> visual?.palette?.surface ?: context.getColor(R.color.mobile_surface)
        })
        addView(header, LayoutParams(-1, -2))
        addView(fixedAxisNotice, LayoutParams(-1, -2))
        addView(plot, LayoutParams(-1, 0, 1f))
        if (compactPhoneStandalone) {
            addView(explanation, LayoutParams(-1, -2))
        }
        if (standalonePlotMinimumDp != null) {
            // Dedicated history: slim centered controls precede the axes and real plot.
            explanation.tag = "product/history/chart-explanation"
            header.bringToFront()
        }
        visual?.palette?.let { style ->
            listOf(compactNotice, explanation, referenceCaption, fixedAxisNotice).forEach { style.apply(it, TaskProductVisualStyle.auxiliary, true) }
            if (compactPhoneStandalone) {
                style.apply(explanation, TaskProductVisualStyle.Type(12, 400, 16), true)
                explanation.setPadding(dp(8f).toInt(), dp(2f).toInt(), dp(8f).toInt(), dp(4f).toInt())
            }
        }
        if (visual != null && embeddedHistory) {
            explanation.tag = "product/history/chart-explanation"
            legend.tag = "product/history/chart-legend"
        }
        rebuildProjection()
    }

    private var standaloneLegendLeft = 0
    private var standaloneLegendWidth = 0
    private var standaloneLegendCenterPx = 0f
    internal val standaloneLegendOverlapsAxes get() = standalonePlotMinimumDp != null && productRenderer?.standaloneLegendBand == true
    private fun configureStandaloneLegendBand(width: Int) {
        if (standalonePlotMinimumDp == null) return
        val renderer = requireNotNull(productRenderer)
        val visibleData = displayedData(data)
        val insets = if (compactPhoneStandalone) {
            renderer.liveAxisHeaderCenterGap(width, visibleData, focusMetric, historicalSnapshot = true)
        } else {
            renderer.standaloneCaptionInsets(width, visibleData)
        }
        val itemPaddingPx = dp(if (compactPhoneStandalone) 8f else 16f).toInt()
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var wantedHeight = dp(48f).toInt()
        val wanted = (0 until legend.childCount).sumOf { index ->
            val body = activeTileBody(legend.getChildAt(index) as android.widget.FrameLayout)
            body.measure(natural,natural);wantedHeight=maxOf(wantedHeight,body.measuredHeight)
            maxOf(dp(48f).toInt(),body.measuredWidth + itemPaddingPx)
        }
        standaloneLegendLeft = kotlin.math.ceil(insets?.first ?: 0f).toInt()
        standaloneLegendWidth = (width - standaloneLegendLeft - kotlin.math.ceil(insets?.second ?: 0f).toInt()).coerceAtLeast(0)
        val explanationBlocksOverlap = !compactPhoneStandalone && explanation.visibility == VISIBLE
        renderer.standaloneLegendBand = insets != null && !explanationBlocksOverlap && fixedAxisNotice.visibility != VISIBLE && wanted <= standaloneLegendWidth && wanted > 0 && wantedHeight <= dp(48f).toInt()
        standaloneLegendCenterPx = renderer.bounds(width, dp(1000f).toInt(), visibleData, focusMetric, false, historicalSnapshot = true).centerX() - standaloneLegendLeft
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (standalonePlotMinimumDp == null) { super.onLayout(changed,l,t,r,b); return }
        val explanationHeight = if (compactPhoneStandalone && explanation.visibility == VISIBLE) explanation.measuredHeight else 0
        if (standaloneLegendOverlapsAxes) {
            val plotBottom = (height - explanationHeight).coerceAtLeast(0)
            plot.layout(0, 0, width, plotBottom)
            header.layout(standaloneLegendLeft, 0, standaloneLegendLeft + standaloneLegendWidth, header.measuredHeight)
            if (explanationHeight > 0) explanation.layout(0, plotBottom, width, plotBottom + explanationHeight)
        } else {
            header.layout(0, 0, width, header.measuredHeight)
            val noticeHeight = fixedAxisNoticeHeight(width)
            fixedAxisNotice.layout(0, header.measuredHeight, width, header.measuredHeight + noticeHeight)
            val plotTop = header.measuredHeight + noticeHeight
            val plotBottom = if (explanationHeight > 0) (height - explanationHeight).coerceAtLeast(plotTop) else plotTop + plot.measuredHeight
            plot.layout(0, plotTop, width, plotBottom)
            if (explanationHeight > 0) explanation.layout(0, plotBottom, width, plotBottom + explanationHeight)
        }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        configureStandaloneLegendBand(width)
        val explanationHeight = if (compactPhoneStandalone && explanation.visibility == VISIBLE) {
            explanation.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            explanation.measuredHeight
        } else 0
        if (standaloneLegendOverlapsAxes) {
            header.measure(MeasureSpec.makeMeasureSpec(standaloneLegendWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(48f).toInt(), MeasureSpec.EXACTLY))
            plot.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((height - explanationHeight).coerceAtLeast(0), MeasureSpec.EXACTLY))
            setMeasuredDimension(width, height)
            return
        }
        if (liveCompactChrome) {
            if (compactTop.layoutParams.height != liveHeaderHeightPx) compactTop.layoutParams.height = liveHeaderHeightPx
            super.onMeasure(widthMeasureSpec,heightMeasureSpec)
            return
        }
        if (standalonePlotMinimumDp != null) header.measure(widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val plotMinimum = standaloneMinimumPlotHeight(width) ?: plot.minimumAxisHeight(width)
        val headerMinimum = standaloneHeaderMinimumHeightPx ?: dp(48f).toInt()
        val noticeHeight = fixedAxisNoticeHeight(width)
        val compact = height < plotMinimum + headerMinimum + noticeHeight + explanationHeight
        if (compact != compactMode) {
            compactMode = compact
            compactNotice.visibility = if (compact) VISIBLE else GONE
            plot.visibility = if (compact) GONE else VISIBLE
            // A newly necessary notice must not start below an old legend scroll offset.
            if (compact) header.scrollTo(0, 0)
        }
        // The notice replaces an unusable plot; only the native header scrolls.
        val cap = (height - noticeHeight - explanationHeight - if (compact) 0 else plotMinimum).coerceAtLeast(0)
        header.measure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        val wanted = header.measuredHeight.coerceAtMost(cap)
        if (header.layoutParams.height != wanted) header.layoutParams.height = wanted
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun rebuildProjection() {
        val now = android.os.SystemClock.elapsedRealtime()
        val allowYExpansion = lastYExpansionAt == 0L || now - lastYExpansionAt >= yExpansionIntervalMs
        fun project(expandAllLiveAxes: Boolean) = FourMetricChartProjection.build(points, reference,
            previousRanges, livePauseBaseline = liveChart, liveFlow = liveChart,
            allowLiveExpansion = allowYExpansion, expectedLiveRanges = expectedRanges,
            previousSteps = previousSteps, expandAllLiveAxes = expandAllLiveAxes, includeLiveWeight = liveChart,
            fixedLiveAxes = liveChart && fixedAxes, fixedInitialTimeSeconds = fixedInitialTimeSeconds,
            visibleLiveMetrics = if (liveChart) effectiveVisibleMetrics else null,
            includeLeverOpening = leverOpeningAvailable)
        var projected = project(false)
        val trackedLiveMetrics = if (liveChart) selectableLiveMetrics.filter { it in effectiveVisibleMetrics } else liveMetrics
        if (liveChart && !fixedAxes && !yExpansionStarted && points.isNotEmpty() && projected.series.filter { it.metric in trackedLiveMetrics }.any { series ->
                val before = previousRanges[series.metric] ?: ChartAxisScale.yAxis(
                    series.metric.initialLow, series.metric.initialHigh, targetDivisions = 5).range
                series.range != before
            }) {
            // The cup's first Y expansion expands every recipe-targeted axis in this same pass, so
            // the four axes move together once instead of each finding its own trigger moment.
            projected = project(true)
            yExpansionStarted = true
            lastYExpansionAt = now
        }
        val target: FourMetricChartData = projected
        // previousRanges tracks the committed target only; animation frames never feed back.
        // An expansion (optional or clipping) starts a new 3 s batch window so the next optional
        // expansion is evaluated for every live metric at once.
        val expanded = liveChart && points.isNotEmpty() && target.series.filter { it.metric in trackedLiveMetrics }.any { series ->
            val before = previousRanges[series.metric]
            before == null || before != series.range
        }
        previousRanges = target.series.associate { it.metric to it.range }
        previousSteps = target.series.associate { it.metric to it.step }
        if (expanded) lastYExpansionAt = now
        if (liveChart && displayedData(data).series.size != displayedData(target).series.size) requestLayout()
        // Fixed metric axes snap to the projected time bound; the trace still has its own reveal.
        // Dynamic live axes animate only progress within the same cup.
        val snap = !liveChart || fixedAxes || !isAttachedToWindow || snapAxisOnNextBuild ||
            data.observedThroughMs == null || target.observedThroughMs == null
        snapAxisOnNextBuild = false
        if (snap) snapAxis(target) else animateAxis(target)
        if (target.series.none { it.metric == selected }) selected = null
        val metrics = if (embeddedHistory) target.series.map { it.metric } else if (liveChart) liveMetrics else historicalMetrics + listOfNotNull(ChartMetric.YIELD.takeIf { target.series.any { it.metric == ChartMetric.YIELD } })
        buttons.keys.filter { it !in metrics }.toList().forEach { metric ->
            legend.removeView(buttons.remove(metric))
        }
        metrics.forEach { metric ->
            val button = buttons.getOrPut(metric) {
                Button(context).apply {
                    tag = "chart-metric:$metric"
                    textSize = 14f
                    isAllCaps = false
                    backgroundTintList = null
                    background = legendBackground()
                    typeface = TaskTypography.face(context, 400)
                    gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    elevation = 0f
                    stateListAnimator = null
                    setTextColor(metricColor(metric))
                    minWidth = dp(48f).toInt(); minimumWidth = minWidth
                    minHeight = dp(48f).toInt(); minimumHeight = minHeight
                    setPadding(dp(6f).toInt(), dp(3f).toInt(), dp(6f).toInt(), dp(3f).toInt())
                    setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                    compoundDrawablePadding = dp(4f).toInt()
                    setCompoundDrawablesRelative(MetricSwatch(metric), null, null, null)
                    setOnClickListener {
                        if (liveChart && metric == ChartMetric.FLOW) {
                            when (currentFlowMode()) {
                                SharedFlowAxis.Mode.DUAL -> {
                                    selected = SharedFlowAxis.nextDualFocus(selected)
                                    updateSelection()
                                    updateDescription()
                                    plot.invalidate()
                                    if (standalonePlotMinimumDp != null) {
                                        showStandaloneMetricInfo(selected ?: ChartMetric.WATER_FLOW)
                                    }
                                    return@setOnClickListener
                                }
                                SharedFlowAxis.Mode.WATER_ONLY -> {
                                    if (data.series.none { it.metric == ChartMetric.WATER_FLOW }) {
                                        if (standalonePlotMinimumDp != null) showStandaloneMetricInfo(ChartMetric.WATER_FLOW)
                                        return@setOnClickListener
                                    }
                                    selected = if (selected == ChartMetric.WATER_FLOW) null else ChartMetric.WATER_FLOW
                                    updateSelection()
                                    updateDescription()
                                    plot.invalidate()
                                    if (standalonePlotMinimumDp != null) showStandaloneMetricInfo(ChartMetric.WATER_FLOW)
                                    return@setOnClickListener
                                }
                                else -> Unit
                            }
                        }
                        if (data.series.none { it.metric == metric }) {
                            if (standalonePlotMinimumDp != null) showStandaloneMetricInfo(metric)
                            return@setOnClickListener
                        }
                        selected = if (selected == metric) null else metric
                        updateSelection()
                        updateDescription()
                        plot.invalidate()
                        if (standalonePlotMinimumDp != null) showStandaloneMetricInfo(metric)
                    }
                }.also { button ->
                    if (liveChart) addLiveTile(metric, button) else legend.addView(button)
                }
            }
            // Stable instances preserve accessibility focus while samples arrive.
            visual?.palette?.let { style ->
                style.apply(button, TaskProductVisualStyle.auxiliary)
                button.minHeight = style.dp(48); button.minimumHeight = style.dp(48)
                button.setTextColor(metricColor(metric))
            }
            updateLegendText(metric, button)
        }
        // Weight may appear after the temperature button was created.
        metrics.forEachIndexed { index, metric ->
            val button = buttons.getValue(metric)
            val tile = liveTiles[metric] ?: button
            if (legend.indexOfChild(tile) != index) {
                legend.removeView(tile)
                legend.addView(tile, index)
            }
        }
        if (inspectedTime != null && points.none { it.elapsedMs == inspectedTime }) {
            inspectedTime = null
            plot.clearScrubBounds()
        }
        updateSelection()
        updateDescription()
        updatePlotEnabled()
        plot.invalidate()
    }

    private fun updatePlotEnabled() {
        plot.isEnabled = points.isNotEmpty() || (liveChart && stageOverlay != null && onRecipeOverlayClick != null)
    }

    private fun rangeTextForInfo(metric: ChartMetric): String {
        val slotMetric = SharedFlowAxis.rangeSlotMetric(metric)
        liveRanges[slotMetric]?.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        if (metric == ChartMetric.WATER_FLOW || metric == ChartMetric.FLOW) {
            return SharedFlowAxis.formatFlowRange(
                data = data,
                mode = currentFlowMode(),
                metric = metric,
                missingText = context.getString(R.string.task_chart_missing_scale),
                formatNumber = ::format,
            )
        }
        return data.series.firstOrNull { it.metric == metric }?.range?.let {
            "${format(it.low)}–${format(it.high)} ${displayUnit(metric)}"
        } ?: context.getString(R.string.task_chart_missing_scale)
    }

    private fun showStandaloneMetricInfo(metric: ChartMetric) {
        val palette = requireNotNull(visual).palette
        val content = LinearLayout(context).apply { orientation = VERTICAL }
        content.addView(palette.text(rangeTextForInfo(metric), TaskProductVisualStyle.body, "chart-range:$metric"))
        content.addView(palette.text(explanation.text, TaskProductVisualStyle.auxiliary, "product/history/metric-explanation"))
        AppDialog.show(context, metricName(metric), content,
            AppDialog.Action(context.getString(android.R.string.ok)) {})
    }

    private fun displayUnit(metric: ChartMetric) = if (liveChart && metric == ChartMetric.WATER) "mL" else metric.unit

    private fun addLiveTile(metric: ChartMetric, button: Button) {
        val palette = requireNotNull(visual).palette
        val tile = android.widget.FrameLayout(context)
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            if (standalonePlotMinimumDp != null) setPadding(dp(4f).toInt(), 0, dp(4f).toInt(), 0)
            else setPadding(dp(8f).toInt(), dp(4f).toInt(), dp(8f).toInt(), dp(4f).toInt())
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val name = palette.text(if (metric == ChartMetric.WEIGHT) context.getString(R.string.task_extraction_scale)
            else metricName(metric), TaskProductVisualStyle.Type(14, 400, 20), "product/extraction/metric/$metric/name")
        name.setTextColor(if(liveCompactChrome) requireNotNull(visual).palette.ink else metricColor(metric)); name.setCompoundDrawablesRelative(MetricSwatch(metric), null, null, null)
        name.compoundDrawablePadding = dp(4f).toInt()
        body.addView(name)
        val quantity = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = true }
        val number = palette.text("—", TaskProductVisualStyle.Type(24, 500, 32), "product/extraction/metric/$metric/number")
        val unit = palette.text(displayUnit(metric), TaskProductVisualStyle.Type(14, 400, 20), "product/extraction/metric/$metric/unit")
        number.setSingleLine(true); unit.setSingleLine(true)
        number.setTextColor(if(liveCompactChrome) requireNotNull(visual).palette.ink else metricColor(metric)); unit.setTextColor(if(liveCompactChrome) requireNotNull(visual).palette.ink else metricColor(metric))
        quantity.addView(number); quantity.addView(unit, LayoutParams(-2, -2).apply { marginStart = dp(4f).toInt() })
        if (standalonePlotMinimumDp != null) {
            body.removeView(name)
            val row = StandaloneReadoutRow(context, palette.dp(if (compactPhoneStandalone) 4 else 6))
            row.addView(name, ViewGroup.LayoutParams(-2, -2)); row.addView(quantity, ViewGroup.LayoutParams(-2, -2))
            body.addView(row, LayoutParams(-1, -2))
            if (compactPhoneStandalone) {
                body.setPadding(dp(2f).toInt(), 0, dp(2f).toInt(), 0)
                palette.apply(name, TaskProductVisualStyle.Type(12, 400, 18))
                name.setTextColor(metricColor(metric))
                palette.apply(number, TaskProductVisualStyle.Type(13, 550, 18))
                number.fontFeatureSettings = "tnum"
                palette.apply(unit, TaskProductVisualStyle.Type(11, 400, 16))
            } else {
                palette.apply(number, TaskProductVisualStyle.Type(18, 500, 24))
                palette.apply(unit, TaskProductVisualStyle.Type(14, 400, 20))
            }
        } else body.addView(quantity)
        val range = palette.text("", TaskProductVisualStyle.Type(12, 400, 18), "chart-range:$metric", true)
        body.addView(range)
        if (standalonePlotMinimumDp != null) range.visibility = GONE
        button.setCompoundDrawablesRelative(null, null, null, null)
        button.text = ""; button.setPadding(0, 0, 0, 0)
        tile.addView(body, android.widget.FrameLayout.LayoutParams(-1, -2, if (standalonePlotMinimumDp != null) android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.TOP))
        if (metric == ChartMetric.FLOW) {
            val dual = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(6f).toInt(), dp(2f).toInt(), dp(6f).toInt(), dp(2f).toInt())
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                visibility = GONE
            }
            val dualUnitViews = mutableListOf<TextView>()
            fun buildDualRow(rowMetric: ChartMetric, shortLabelRes: Int, unitText: String): Pair<TextView, TextView> {
                val row = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                }
                val label = palette.text(
                    context.getString(shortLabelRes),
                    TaskProductVisualStyle.Type(11, 400, 15),
                    "product/extraction/metric/$rowMetric/dual-name",
                ).apply {
                    setSingleLine(true)
                    setTextColor(palette.muted)
                    setCompoundDrawablesRelative(MetricSwatch(rowMetric), null, null, null)
                    compoundDrawablePadding = dp(4f).toInt()
                }
                val num = palette.text(
                    "—",
                    TaskProductVisualStyle.Type(13, 500, 17),
                    "product/extraction/metric/$rowMetric/dual-number",
                ).apply {
                    setSingleLine(true)
                    fontFeatureSettings = "tnum"
                    gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                    setTextColor(palette.ink)
                }
                val unitView = palette.text(
                    unitText,
                    TaskProductVisualStyle.Type(11, 400, 15),
                    "product/extraction/metric/$rowMetric/dual-unit",
                ).apply {
                    setSingleLine(true)
                    gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    setTextColor(palette.muted)
                }
                dualUnitViews += unitView
                row.addView(label, LayoutParams(-2, -2))
                row.addView(num, LayoutParams(0, -2, 1f).apply { marginStart = dp(4f).toInt() })
                row.addView(unitView, LayoutParams(-2, -2).apply { marginStart = dp(2f).toInt() })
                dual.addView(row, LayoutParams(-1, -2))
                return label to num
            }
            val (wLabel, wNum) = buildDualRow(ChartMetric.WATER_FLOW, R.string.task_chart_water_flow_short, ChartMetric.WATER_FLOW.unit)
            val (cLabel, cNum) = buildDualRow(ChartMetric.FLOW, R.string.task_chart_cup_flow_short, ChartMetric.FLOW.unit)
            val unitPaint = dualUnitViews.first().paint
            val lockedUnitWidth = DualFlowColumnLayout.lockedUnitColumnWidthPx { unit ->
                maxOf(unitPaint.measureText(unit), android.text.Layout.getDesiredWidth(unit, unitPaint))
            }
            dualUnitViews.forEach { unitView ->
                unitView.minWidth = lockedUnitWidth
                unitView.minimumWidth = lockedUnitWidth
                unitView.layoutParams = (unitView.layoutParams as LayoutParams).apply { width = lockedUnitWidth }
            }
            dualFlowBody = dual
            dualWaterName = wLabel
            dualWaterNumber = wNum
            dualCupName = cLabel
            dualCupNumber = cNum
            tile.addView(dual, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.CENTER_VERTICAL))
        }
        tile.addView(button, android.widget.FrameLayout.LayoutParams(-1, -1))
        liveTiles[metric] = tile; liveTileNames[metric] = name; liveValues[metric] = number to unit; liveRanges[metric] = range
        legend.addView(tile)
    }

    private fun updateLegendText(metric: ChartMetric, button: Button) {
        if (liveChart && metric == ChartMetric.FLOW) {
            val mode = currentFlowMode()
            val tile = liveTiles[ChartMetric.FLOW]
            val singleBody = tile?.getChildAt(0)
            val waterSeries = data.series.firstOrNull { it.metric == ChartMetric.WATER_FLOW }
            val cupSeries = data.series.firstOrNull { it.metric == ChartMetric.FLOW }
            val waterLatest = waterSeries?.current?.lastOrNull()?.lastOrNull()?.takeIf {
                it.elapsedMs == data.observedThroughMs && ChartMetric.WATER_FLOW !in unavailableLiveMetrics
            }
            val cupLatest = cupSeries?.current?.lastOrNull()?.lastOrNull()?.takeIf {
                it.elapsedMs == data.observedThroughMs && ChartMetric.FLOW !in unavailableLiveMetrics
            }
            val waterValue = waterLatest?.let { format(it.value) } ?: "—"
            val cupValue = cupLatest?.let { format(it.value) } ?: "—"
            val palette = requireNotNull(visual).palette
            if (mode == SharedFlowAxis.Mode.DUAL && dualFlowBody != null) {
                val layoutChanged = dualFlowBody?.visibility != VISIBLE
                singleBody?.visibility = GONE
                dualFlowBody?.visibility = VISIBLE
                dualWaterNumber?.let { view ->
                    if (view.text.toString() != waterValue) view.text = waterValue
                    view.setTextColor(if (waterValue == "—") palette.muted else palette.ink)
                }
                dualCupNumber?.let { view ->
                    if (view.text.toString() != cupValue) view.text = cupValue
                    view.setTextColor(if (cupValue == "—") palette.muted else palette.ink)
                }
                val sharedRange = SharedFlowAxis.formatFlowRange(
                    data = data,
                    mode = SharedFlowAxis.Mode.DUAL,
                    metric = ChartMetric.WATER_FLOW,
                    missingText = context.getString(R.string.task_chart_missing_scale),
                    formatNumber = ::format,
                )
                liveRanges[ChartMetric.FLOW]?.let { if (it.text.toString() != sharedRange) it.text = sharedRange }
                button.contentDescription =
                    "${metricName(ChartMetric.WATER_FLOW)} $waterValue mL/s; ${metricName(ChartMetric.FLOW)} $cupValue g/s; $sharedRange; " +
                    context.getString(R.string.task_chart_hint)
                button.isEnabled = standalonePlotMinimumDp != null || waterSeries != null || cupSeries != null
                if (layoutChanged) requestLayout()
                return
            }
            val layoutChanged = dualFlowBody?.visibility == VISIBLE
            dualFlowBody?.visibility = GONE
            singleBody?.visibility = VISIBLE
            val activeMetric = if (mode == SharedFlowAxis.Mode.WATER_ONLY) ChartMetric.WATER_FLOW else ChartMetric.FLOW
            val activeSeries = if (activeMetric == ChartMetric.WATER_FLOW) waterSeries else cupSeries
            val activeLatest = if (activeMetric == ChartMetric.WATER_FLOW) waterLatest else cupLatest
            val activeValue = if (activeMetric == ChartMetric.WATER_FLOW) waterValue else cupValue
            val nameView = liveTileNames[ChartMetric.FLOW]
            if (singleFlowDisplayMetric != activeMetric && nameView != null) {
                singleFlowDisplayMetric = activeMetric
                nameView.text = metricName(activeMetric)
                nameView.setCompoundDrawablesRelative(MetricSwatch(activeMetric), null, null, null)
                if (!liveCompactChrome) {
                    val color = metricColor(activeMetric)
                    nameView.setTextColor(color)
                    liveValues[ChartMetric.FLOW]?.let { (num, unitView) ->
                        num.setTextColor(color); unitView.setTextColor(color)
                    }
                }
            }
            liveValues[ChartMetric.FLOW]?.let { (numberView, unitView) ->
                val expectedUnit = displayUnit(activeMetric)
                if (unitView.text.toString() != expectedUnit) unitView.text = expectedUnit
                if (numberView.text.toString() != activeValue) numberView.text = activeValue
                if (liveCompactChrome) {
                    numberView.setTextColor(if (activeValue == "—") palette.muted else palette.ink)
                }
            }
            val range = SharedFlowAxis.formatFlowRange(
                data = data,
                mode = mode,
                metric = activeMetric,
                missingText = context.getString(R.string.task_chart_missing_scale),
                formatNumber = ::format,
            )
            liveRanges[ChartMetric.FLOW]?.let { if (it.text.toString() != range) it.text = range }
            val sourceNote = if (activeMetric == ChartMetric.WATER_FLOW)
                context.getString(R.string.task_chart_water_flow_source)
            else context.getString(R.string.task_chart_flow_source)
            button.contentDescription = "${metricName(activeMetric)} $activeValue ${displayUnit(activeMetric)}; $range; $sourceNote; " +
                (if (activeMetric == ChartMetric.FLOW && activeLatest == null) context.getString(R.string.task_chart_flow_unavailable) + "; " else "") +
                context.getString(R.string.task_chart_hint)
            button.isEnabled = standalonePlotMinimumDp != null || activeSeries != null && (activeMetric != ChartMetric.FLOW || activeLatest != null)
            if (layoutChanged) requestLayout()
            return
        }
        val series = data.series.firstOrNull { it.metric == metric }
        if (liveChart) {
            val latest = series?.current?.lastOrNull()?.lastOrNull()?.takeIf {
                it.elapsedMs == data.observedThroughMs && metric !in unavailableLiveMetrics }
            val paused = metric == ChartMetric.PRESSURE && latest != null && latest.elapsedMs in data.pauseBaselineMs
            val value = if (paused) "—" else latest?.let { (if (it.estimated) "≈ " else "") + format(it.value) } ?: "—"
            if (metric == ChartMetric.PRESSURE) gauge?.present(if (paused) null else latest?.value,
                series?.range?.high ?: 12f,paused)
            val range = series?.range?.let { "${format(it.low)}–${format(it.high)} ${displayUnit(metric)}" }
                ?: context.getString(R.string.task_chart_missing_scale)
            liveValues[metric]?.first?.let { numberView ->
                if (numberView.text.toString() != value) numberView.text = value
                if (liveCompactChrome) {
                    val palette = requireNotNull(visual).palette
                    numberView.setTextColor(if (value == "—") palette.muted else palette.ink)
                }
            }
            liveRanges[metric]?.let { if (it.text.toString() != range) it.text = range }
            val name = if (metric == ChartMetric.WEIGHT) context.getString(R.string.task_extraction_scale) else metricName(metric)
            button.contentDescription = "$name $value ${displayUnit(metric)}; $range; " +
                (if (metric == ChartMetric.FLOW) context.getString(R.string.task_chart_flow_source) + "; " else "") +
                (if (paused) context.getString(R.string.live_pressure_pause_explanation) + "; " else "") +
                (if (metric == ChartMetric.FLOW && latest == null) context.getString(R.string.task_chart_flow_unavailable) + "; " else "") +
                context.getString(R.string.task_chart_hint)
            button.isEnabled = standalonePlotMinimumDp != null || series != null && (metric != ChartMetric.FLOW || latest != null)
            return
        }
        if (series == null) {
            val label = "${metricName(metric)} — ${metric.unit}\n${context.getString(R.string.task_chart_missing_scale)}"
            if (button.text.toString() != label) button.text = label
            button.contentDescription = label.replace('\n', ';')
            button.isEnabled = false
            return
        }
        button.isEnabled = true
        val range = series.range
        val latest = series.current.lastOrNull()?.lastOrNull()
            ?.takeIf { it.elapsedMs == data.observedThroughMs }
        val name = "${metricName(metric)} ${latest?.let { (if (it.estimated) "≈ " else "") + format(it.value) } ?: "—"} ${metric.unit}"
        val fullTitle = "$name\n${format(range.low)}–${format(range.high)} ${metric.unit}"
        val visibleTitle = if (embeddedHistory) "${embeddedLegendName(metric)} ${metric.unit}" else fullTitle
        if (button.text.toString() != visibleTitle) button.text = visibleTitle
        button.contentDescription = fullTitle.replace('\n', ';') + "; " + context.getString(R.string.task_chart_hint)
    }

    private fun legendBackground(): Drawable {
        fun fill(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(8f)
        }
        // Keep focus/press feedback without giving each legend entry a permanent card.
        val feedback = context.appColor(R.color.mobile_accent_soft)
        val content = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), fill(feedback))
            addState(intArrayOf(), fill(android.graphics.Color.TRANSPARENT))
        }
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(feedback), content, fill(android.graphics.Color.WHITE))
    }

    private fun updateSelection() {
        val flowMode = if (liveChart) currentFlowMode() else SharedFlowAxis.Mode.CUP_ONLY
        buttons.forEach { (metric, button) ->
            // The initial pressure axis is focused without dimming other current curves.
            val focused = if (liveChart && metric == ChartMetric.FLOW) {
                when (flowMode) {
                    SharedFlowAxis.Mode.DUAL -> focusMetric == ChartMetric.WATER_FLOW || focusMetric == ChartMetric.FLOW
                    SharedFlowAxis.Mode.WATER_ONLY -> focusMetric == ChartMetric.WATER_FLOW
                    else -> focusMetric == ChartMetric.FLOW
                }
            } else focusMetric == metric
            val indicatorMetric = if (liveChart && metric == ChartMetric.FLOW) {
                when {
                    focusMetric == ChartMetric.WATER_FLOW -> ChartMetric.WATER_FLOW
                    focusMetric == ChartMetric.FLOW -> ChartMetric.FLOW
                    flowMode == SharedFlowAxis.Mode.WATER_ONLY -> ChartMetric.WATER_FLOW
                    else -> ChartMetric.FLOW
                }
            } else metric
            if (liveCompactChrome) liveTiles[metric]?.let { tile ->
                val palette = requireNotNull(visual).palette
                if (metric == ChartMetric.FLOW && flowMode == SharedFlowAxis.Mode.DUAL) {
                    val waterFocused = focusMetric == ChartMetric.WATER_FLOW
                    val cupFocused = focusMetric == ChartMetric.FLOW
                    dualWaterName?.let { label ->
                        val face = TaskTypography.face(context, if (waterFocused) 500 else 400)
                        if (label.typeface !== face) label.typeface = face
                        label.setTextColor(if (waterFocused) palette.ink else palette.muted)
                    }
                    dualCupName?.let { label ->
                        val face = TaskTypography.face(context, if (cupFocused) 500 else 400)
                        if (label.typeface !== face) label.typeface = face
                        label.setTextColor(if (cupFocused) palette.ink else palette.muted)
                    }
                } else {
                    val name = liveTileNames[metric] ?: (tile.getChildAt(0) as LinearLayout).getChildAt(0) as TextView
                    val face = TaskTypography.face(context, if (focused) 500 else 400)
                    if (name.typeface !== face) name.typeface = face
                    name.setTextColor(if (focused) palette.ink else palette.muted)
                }
                val marker = if (focused) focusIndicators.getOrPut(indicatorMetric) { MetricFocusIndicator(indicatorMetric) } else null
                if (tile.foreground !== marker) tile.foreground = marker
            }
            if (button.isSelected != focused) {
                button.isSelected = focused
                liveTiles[metric]?.background = requireNotNull(visual).palette.shape(
                    if (focused && !liveCompactChrome && standalonePlotMinimumDp == null) requireNotNull(visual).palette.selected else android.graphics.Color.TRANSPARENT,
                    radius = 8)
                button.typeface = TaskTypography.face(context, if (visual != null) 400 else if (focused) 700 else 400)
            }
        }
    }

    private fun hasGaps() = listOf(points, reference).any { samples ->
        ShotSampleGapPolicy.hasGaps(samples, livePauseBaseline = liveChart)
    }

    private fun fixedAxisWarning(): String {
        if (!liveChart || !fixedAxes) return ""
        val current = FixedChartAxes.overflow(data, visibleMetrics)
        val reference = FixedChartAxes.overflow(data, visibleMetrics, reference = true)
        return listOfNotNull(
            if (current.metrics.isNotEmpty()) context.getString(R.string.fixed_chart_overflow,
                current.metrics.joinToString(" · ", transform = ::metricName)) else null,
            context.getString(R.string.fixed_chart_reference_overflow).takeIf { reference.any },
        ).joinToString("\n")
    }
    private fun updateDescription() {
        val axisWarning = fixedAxisWarning()
        if (fixedAxisNotice.text.toString() != axisWarning) fixedAxisNotice.text = axisWarning
        fixedAxisNotice.visibility = if (axisWarning.isEmpty()) GONE else VISIBLE
        val notes = mutableListOf(
            data.observedThroughMs?.let { context.getString(R.string.task_chart_summary_observed, seconds(it)) }
                ?: context.getString(R.string.task_chart_summary_waiting),
        )
        if (axisWarning.isNotEmpty()) notes += axisWarning
        val referenceNotes = if (reference.isNotEmpty()) listOfNotNull(
            referenceLabel?.takeIf { it.isNotBlank() },
            context.getString(R.string.task_chart_reference, metricName(focusMetric)).takeUnless { liveCompactChrome },
        ) else emptyList()
        val referenceText = referenceNotes.joinToString(" · ")
        if (referenceCaption.text.toString() != referenceText) referenceCaption.text = referenceText
        referenceCaption.visibility = if (referenceNotes.isEmpty()) GONE else VISIBLE
        if (data.waterResetsMs.isNotEmpty() || data.referenceWaterResetsMs.isNotEmpty())
            notes += context.getString(R.string.task_chart_water_reset)
        if (hasGaps()) notes += context.getString(R.string.task_chart_gap)
        fullExplanation = notes.joinToString(" · ")
        val compact = compactRunningExplanation && visual != null && !embeddedHistory
        if (liveChart && data.pauseBaselineMs.isNotEmpty()) notes += context.getString(R.string.live_pressure_pause_explanation)
        val warnings = notes.drop(1)
        val inline = if (standalonePlotMinimumDp != null) warnings.filter { it != axisWarning }.joinToString(" · ")
            else if (liveChart) (listOf(context.getString(R.string.task_chart_hint)) + warnings).joinToString(" · ")
            else if (compact) warnings.joinToString(" · ") else fullExplanation
        if (explanation.text.toString() != inline) explanation.text = inline
        explanation.visibility = if (standalonePlotMinimumDp != null) {
            if (inline.isEmpty()) GONE else VISIBLE
        } else if (liveCompactChrome || !liveChart && compact && warnings.isEmpty()) GONE else VISIBLE
        plot.contentDescription = (notes + (if (allowSampleInspection) context.getString(R.string.task_chart_inspect_hint) else "") + context.getString(R.string.task_chart_hint) +
            context.getString(R.string.task_chart_independent, metricName(focusMetric), displayUnit(focusMetric)) +
            referenceNotes + displayedData(data).series.map { series ->
            val latest = series.current.lastOrNull()?.lastOrNull()
                ?.takeIf { it.elapsedMs == data.observedThroughMs &&
                    (!liveChart || series.metric !in unavailableLiveMetrics) }
            val name = if (liveChart && series.metric == ChartMetric.WEIGHT)
                context.getString(R.string.task_extraction_scale) else metricName(series.metric)
            context.getString(R.string.task_chart_latest, name,
                if (liveChart && series.metric == ChartMetric.PRESSURE && latest?.elapsedMs in data.pauseBaselineMs) "—"
                    else latest?.let { (if (it.estimated) "≈ " else "") + format(it.value) } ?: "—", displayUnit(series.metric))
        }).joinToString("; ")
        // Do not group the native clickable legend into one accessibility node.
        contentDescription = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (liveChart) {
            axisPreferences.registerOnSharedPreferenceChangeListener(axisPreferenceListener)
            seriesPreferences.registerOnSharedPreferenceChangeListener(seriesPreferenceListener)
            refreshAxisPreference()
            refreshSeriesPreference()
        }
    }
    override fun onDetachedFromWindow() {
        axisPreferences.unregisterOnSharedPreferenceChangeListener(axisPreferenceListener)
        seriesPreferences.unregisterOnSharedPreferenceChangeListener(seriesPreferenceListener)
        dismissInspection()
        finishAxisAnimation()
        super.onDetachedFromWindow()
    }

    /** A hidden/detached chart must not keep a transition running; settle it immediately. */
    private fun finishAxisAnimation() {
        if (axisAnimator == null) return
        axisLatestTarget?.let(::snapAxis)
    }

    /** Fragment show/hide does not detach this view, so the host closes inspection on pause. */
    fun dismissInspection() {
        stopRevealTransition()
        finishAxisAnimation()
        if (inspectedTime != null) {
            inspectedTime = null
            plot.clearScrubBounds()
            plot.invalidate()
        }
    }

    private fun buildScrubSnapshot(targetMs: Long): ChartScrubMath.SingleCupSnapshot? =
        ChartScrubMath.buildSingleCupSnapshot(
            points = points,
            targetMs = targetMs,
            liveChart = liveChart,
            visibleMetrics = effectiveVisibleMetrics,
            pauseBaselineMs = data.pauseBaselineMs,
            flowValues = liveFlowValues(),
        )

    private fun announceInspectedSample() {
        val time = inspectedTime ?: return
        val snapshot = buildScrubSnapshot(time) ?: return
        val summary = (listOf(ChartScrubMath.formatSeconds(snapshot.elapsedMs)) + snapshot.entries.map { entry ->
            "${metricName(entry.metric)} ${ChartScrubMath.formatMetricValue(entry.metric, entry.value, entry.estimated, entry.unit)}"
        }).joinToString(", ")
        plot.announceForAccessibility(summary)
    }

    private fun metricName(metric: ChartMetric) = context.getString(when (metric) {
        ChartMetric.PRESSURE -> R.string.task_chart_pressure
        ChartMetric.WATER -> R.string.task_chart_water
        ChartMetric.WATER_FLOW -> R.string.task_chart_water_flow
        ChartMetric.YIELD -> R.string.chart_series_yield
        ChartMetric.WEIGHT -> R.string.task_chart_weight
        ChartMetric.FLOW -> R.string.task_chart_flow
        ChartMetric.TEMPERATURE -> R.string.task_chart_temperature
        ChartMetric.LEVER_OPENING -> R.string.chart_series_lever_short
    })
    private fun embeddedLegendName(metric: ChartMetric) = when (metric) {
        ChartMetric.WATER -> context.getString(R.string.history_preview_legend_water)
        ChartMetric.WEIGHT -> context.getString(R.string.history_preview_legend_scale)
        ChartMetric.TEMPERATURE -> context.getString(R.string.history_preview_legend_temperature)
        ChartMetric.YIELD -> context.getString(R.string.history_preview_legend_yield)
        ChartMetric.LEVER_OPENING -> context.getString(R.string.chart_series_lever_short)
        else -> metricName(metric)
    }
    private fun metricColor(metric: ChartMetric): Int {
        visual?.let { return if (embeddedHistory) it.metric(metric) else it.liveMetric(metric) }
        val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return Color.parseColor(when (metric) {
            ChartMetric.PRESSURE -> if (dark) "#6EA8FF" else "#1F6FD6"
            ChartMetric.WATER -> if (dark) "#A89BFF" else "#6D5BD0"
            ChartMetric.WEIGHT, ChartMetric.YIELD -> if (dark) "#F485B1" else "#B83B6E"
            ChartMetric.FLOW -> if (dark) "#4CD8A7" else "#0D9468"
            ChartMetric.WATER_FLOW -> if (dark) "#33C9E8" else "#007796"
            ChartMetric.TEMPERATURE -> if (dark) "#F6B655" else "#D97706"
            ChartMetric.LEVER_OPENING -> if (dark) "#EEEEF4" else "#1C1C21"
        })
    }

    private inner class MetricFocusIndicator(private val metric: ChartMetric):Drawable() {
        private val fillPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.FILL}
        private val strokePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeWidth=dp(1f)}
        private val rect=RectF()
        override fun draw(canvas:Canvas) {
            val insetX=dp(1f)
            val insetY=dp(6f).coerceAtMost(bounds.height() * 0.18f)
            rect.set(bounds.left+insetX,bounds.top+insetY,bounds.right-insetX,bounds.bottom-insetY)
            if(rect.width()<=0f || rect.height()<=0f) return
            val base=metricColor(metric)
            fillPaint.color=(base and 0x00ffffff) or 0x1a000000
            strokePaint.color=(base and 0x00ffffff) or 0x4d000000
            val r=dp(8f)
            canvas.drawRoundRect(rect,r,r,fillPaint)
            canvas.drawRoundRect(rect,r,r,strokePaint)
        }
        override fun setAlpha(alpha:Int) {fillPaint.alpha=alpha;strokePaint.alpha=alpha}
        override fun setColorFilter(filter:android.graphics.ColorFilter?) {fillPaint.colorFilter=filter;strokePaint.colorFilter=filter}
        @Deprecated("Deprecated in Android") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
    }

    private inner class MetricSwatch(private val metric: ChartMetric) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        init { setBounds(0, 0, dp(8f).toInt(), dp(8f).toInt()) }
        override fun draw(canvas: Canvas) {
            paint.color = metricColor(metric)
            canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), dp(3.5f), paint)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Deprecated in Android") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** Intrinsic width for the legend, with whole name/value wrapping in narrow or large-font windows. */
    private class StandaloneReadoutRow(context: Context, private val gap: Int) : ViewGroup(context) {
        private var inline = true
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val limit = if (bounded) MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST) else natural
            val name = getChildAt(0); val quantity = getChildAt(1)
            name.measure(limit, natural); quantity.measure(limit, natural)
            inline = !bounded || name.measuredWidth + gap + quantity.measuredWidth <= width
            val wantedWidth = if (inline) name.measuredWidth + gap + quantity.measuredWidth else maxOf(name.measuredWidth, quantity.measuredWidth)
            val wantedHeight = if (inline) maxOf(name.measuredHeight, quantity.measuredHeight) else name.measuredHeight + quantity.measuredHeight
            setMeasuredDimension(resolveSize(wantedWidth, widthMeasureSpec), resolveSize(wantedHeight, heightMeasureSpec))
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val name = getChildAt(0); val quantity = getChildAt(1)
            fun place(view: View, x: Int, y: Int) {
                val start = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x - view.measuredWidth else x
                view.layout(start, y, start + view.measuredWidth, y + view.measuredHeight)
            }
            place(name, 0, if (inline) (height - name.measuredHeight) / 2 else 0)
            place(quantity, if (inline) name.measuredWidth + gap else 0, if (inline) (height - quantity.measuredHeight) / 2 else name.measuredHeight)
        }
    }

    /** Four readouts stay whole; actual text measurement decides one or two rows. */
    private inner class LegendLayout(context: Context) : ViewGroup(context) {
        private val separatorPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=visual?.liveSeparator ?: context.getColor(R.color.mobile_border);strokeWidth=dp(1f) }
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if(liveCompactChrome && naturalRow) for(i in 1 until childCount) {
                val prev = getChildAt(i - 1)
                val curr = getChildAt(i)
                if (prev.foreground != null || curr.foreground != null) continue
                val x = curr.left.toFloat()
                canvas.drawLine(x, height / 2f - dp(8f), x, height / 2f + dp(8f), separatorPaint)
            }
        }
        private val gap get() = dp(4f).toInt()
        private val embeddedGap get() = dp(8f).toInt()
        private var columns = 4
        private var naturalRow = false
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = MeasureSpec.getSize(widthMeasureSpec)
            naturalRow=false
            var embeddedColumns: Int? = null
            if (embeddedHistory && childCount > 0) {
                val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                val children = (0 until childCount).map { getChildAt(it) as Button }
                children.forEach { it.measure(natural, natural) }
                val total = children.sumOf { it.measuredWidth } + embeddedGap * (childCount - 1)
                if (children.all { it.lineCount == 1 } && total <= available) {
                    val height = children.maxOf { it.measuredHeight }
                    children.forEach { child ->
                        child.measure(MeasureSpec.makeMeasureSpec(child.measuredWidth, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
                    }
                    naturalRow = true
                    setMeasuredDimension(available, height)
                    return
                }
                val widest = children.maxOf { it.measuredWidth }
                embeddedColumns = ((available + gap) / (widest + gap)).coerceIn(1, childCount)
            }
            if((liveCompactChrome && resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_PORTRAIT) || standalonePlotMinimumDp != null) {
                val unspecified=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
                val itemPad = dp(if (compactPhoneStandalone) 8f else 16f).toInt()
                val widths=(0 until childCount).map { i ->
                    val body=activeTileBody(getChildAt(i) as android.widget.FrameLayout)
                    body.measure(unspecified,unspecified)
                    maxOf(dp(48f).toInt(), body.measuredWidth + itemPad)
                }
                if(widths.sum()<=available) {
                    var wantedHeight=dp(48f).toInt()
                    widths.forEachIndexed { i,w ->
                        val body=activeTileBody(getChildAt(i) as android.widget.FrameLayout)
                        wantedHeight=maxOf(wantedHeight,body.measuredHeight)
                    }
                    widths.forEachIndexed { i,w -> getChildAt(i).measure(MeasureSpec.makeMeasureSpec(w,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(wantedHeight,MeasureSpec.EXACTLY)) }
                    naturalRow=true
                    setMeasuredDimension(available,wantedHeight)
                    return
                }
            }
            val wide = ((available - gap * 3) / 4).coerceAtLeast(1)
            var singleRowFits = true
            var standaloneNaturalWidth = 0
            fun wholeSingleLine(view: View): Boolean = if (view.visibility == GONE) true else when (view) {
                is TextView -> view.layout?.let { layout ->
                    layout.lineCount <= 1 && (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 }
                } ?: false
                is ViewGroup -> (0 until view.childCount).all { wholeSingleLine(view.getChildAt(it)) }
                else -> true
            }
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (liveChart) {
                    // Font scaling grows height normally. Only horizontal content fit decides wrapping.
                    // The body's natural width includes the name/swatch, atomic number+unit, range and padding.
                    val body = activeTileBody(child as android.widget.FrameLayout)
                    val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    body.measure(natural, natural)
                    standaloneNaturalWidth = maxOf(standaloneNaturalWidth, body.measuredWidth)
                    if (body.measuredWidth > wide || !wholeSingleLine(body)) singleRowFits = false
                } else {
                    child.measure(MeasureSpec.makeMeasureSpec(wide, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    if ((child as Button).lineCount > 2 || child.measuredHeight > dp(64f)) singleRowFits = false
                }
            }
            columns = embeddedColumns ?: if (liveCompactChrome && resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT) 2 else if (singleRowFits) 4 else 2
            if (standalonePlotMinimumDp != null && standaloneNaturalWidth > (available - gap) / 2) columns = 1
            val childWidth = ((available - gap * (columns - 1)) / columns).coerceAtLeast(1)
            var rowHeight = 0
            var totalHeight = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (liveChart) {
                    // FrameLayout's MATCH_PARENT second pass can narrow the body after its
                    // wrap-content height was chosen. Measure the final column first instead.
                    val body = activeTileBody(child as android.widget.FrameLayout)
                    body.measure(MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    val tileHeight = maxOf(dp(48f).toInt(), body.measuredHeight)
                    child.measure(MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(tileHeight, MeasureSpec.EXACTLY))
                } else child.measure(MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                rowHeight = maxOf(rowHeight, child.measuredHeight)
                if (i % columns == columns - 1 || i == childCount - 1) {
                    totalHeight += rowHeight + if (i == childCount - 1) 0 else gap
                    rowHeight = 0
                }
            }
            setMeasuredDimension(available, totalHeight)
        }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            if(naturalRow) {
                var x=if (standalonePlotMinimumDp != null) ((width - (0 until childCount).sumOf { getChildAt(it).measuredWidth }) / 2).coerceAtLeast(0) else 0
                for(i in 0 until childCount) {
                    val child=getChildAt(i)
                    val start=if(layoutDirection==View.LAYOUT_DIRECTION_RTL) width-x-child.measuredWidth else x
                    child.layout(start,0,start+child.measuredWidth,child.measuredHeight)
                    x+=child.measuredWidth + if (embeddedHistory) embeddedGap else 0
                }
                if (standalonePlotMinimumDp != null && childCount > 0) {
                    var visibleLeft = Int.MAX_VALUE; var visibleRight = Int.MIN_VALUE
                    fun include(view: View) {
                        if (view.visibility != VISIBLE) return
                        if (view is TextView && view.text.isNotEmpty()) {
                            val rect = android.graphics.Rect(0, 0, view.width, view.height)
                            offsetDescendantRectToMyCoords(view, rect)
                            visibleLeft = minOf(visibleLeft, rect.left); visibleRight = maxOf(visibleRight, rect.right)
                        } else if (view is ViewGroup) for (index in 0 until view.childCount) include(view.getChildAt(index))
                    }
                    for (index in 0 until childCount) include(activeTileBody(getChildAt(index) as android.widget.FrameLayout))
                    if (visibleLeft <= visibleRight) {
                        val target = if (standaloneLegendOverlapsAxes) standaloneLegendCenterPx else width / 2f
                        val delta = kotlin.math.round(target - (visibleLeft + visibleRight) / 2f).toInt()
                            .coerceIn(-(0 until childCount).minOf { getChildAt(it).left },
                                width - (0 until childCount).maxOf { getChildAt(it).right })
                        for (index in 0 until childCount) getChildAt(index).offsetLeftAndRight(delta)
                    }
                }
                return
            }
            var y = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                val column = i % columns
                val x = column * (child.measuredWidth + gap)
                val childLeft = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) width - x - child.measuredWidth else x
                child.layout(childLeft, y, childLeft + child.measuredWidth, y + child.measuredHeight)
                if (column == columns - 1 || i == childCount - 1) {
                    val start = i - column
                    y += (start..i).maxOf { getChildAt(it).measuredHeight } + gap
                }
            }
        }
        override fun generateDefaultLayoutParams() = ViewGroup.LayoutParams(-2, -2)
    }

    private inner class MetricPlot(context: Context) : View(context) {
        private val endpointLabels = LiveEndpointLabelLayer(context, ::metricColor)
        private val scrubOverlay = ChartScrubOverlay(context, visual)
        private val plotBounds = RectF()
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var pendingRecipeTap = false
        private var downX = 0f
        private var downY = 0f
        private var hitPlotOnDown = false
        private var hitTooltipOnDown = false
        private var scrubbing = false
        private var verticalScroll = false
        private var handlingTouchClick = false
        private var activePointerId = MotionEvent.INVALID_POINTER_ID

        fun clearScrubBounds() {
            scrubOverlay.clearBounds()
        }

        private fun updateInspectedFromX(x: Float): Boolean {
            if (!allowSampleInspection || points.isEmpty() || plotBounds.width() <= 0f) return false
            val start = if (liveChart) renderTimeStart else data.timeStartMs
            val end = if (liveChart) renderTimeEnd else data.timeEndMs
            val targetMs = ChartScrubMath.timeForX(x, plotBounds.left, plotBounds.right, start, end)
            val next = ChartInspection.nearestIndex(points, targetMs)?.let { points[it].elapsedMs }
            if (next != inspectedTime) {
                inspectedTime = next
                invalidate()
                return true
            }
            return false
        }

        init {
            isFocusable = true
            isClickable = true
        }

        override fun performClick(): Boolean {
            super.performClick()
            if (handlingTouchClick) return true
            if (pendingRecipeTap) {
                pendingRecipeTap = false
                onRecipeOverlayClick?.invoke()
                return true
            }
            if (allowSampleInspection && points.isNotEmpty()) {
                // Keyboard / TalkBack activation toggles inspection at the latest observed sample.
                if (inspectedTime == null) {
                    inspectedTime = points.last().elapsedMs
                    invalidate()
                    announceInspectedSample()
                } else {
                    inspectedTime = null
                    scrubOverlay.clearBounds()
                    invalidate()
                }
                return true
            }
            return false
        }

        private fun notifyTouchClick() {
            handlingTouchClick = true
            try { performClick() } finally { handlingTouchClick = false }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    downX = event.x
                    downY = event.y
                    scrubbing = false
                    verticalScroll = false
                    hitTooltipOnDown = inspectedTime != null &&
                        !scrubOverlay.lastTooltipRect.isEmpty && scrubOverlay.lastTooltipRect.contains(event.x, event.y)
                    val recipeHit = !hitTooltipOnDown && productRenderer?.lastInteractiveRecipeRect?.let {
                        !it.isEmpty && it.contains(event.x, event.y)
                    } == true
                    pendingRecipeTap = recipeHit && onRecipeOverlayClick != null
                    hitPlotOnDown = !plotBounds.isEmpty && plotBounds.contains(event.x, event.y)
                    val canHandle = pendingRecipeTap || hitTooltipOnDown ||
                        (allowSampleInspection && points.isNotEmpty() && (hitPlotOnDown || inspectedTime != null))
                    if (canHandle && allowSampleInspection && points.isNotEmpty() && (hitPlotOnDown || hitTooltipOnDown)) {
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
                        pendingRecipeTap = false
                        if (allowSampleInspection && points.isNotEmpty() && (hitPlotOnDown || hitTooltipOnDown) &&
                            abs(dx) >= abs(dy) * 0.8f) {
                            scrubbing = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            updateInspectedFromX(x)
                            return true
                        } else {
                            verticalScroll = true
                            parent?.requestDisallowInterceptTouchEvent(false)
                            return false
                        }
                    }
                    if (scrubbing) {
                        updateInspectedFromX(x)
                        return true
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val liftedId = event.getPointerId(event.actionIndex)
                    if (liftedId == activePointerId) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        pendingRecipeTap = false
                        if (scrubbing) {
                            scrubbing = false
                            announceInspectedSample()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                        scrubbing = false
                        verticalScroll = false
                        pendingRecipeTap = false
                        return true
                    }
                    val pointerIndex = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (scrubbing) {
                        scrubbing = false
                        updateInspectedFromX(x)
                        announceInspectedSample()
                        return true
                    }
                    if (verticalScroll) {
                        verticalScroll = false
                        return false
                    }
                    if (hitTooltipOnDown && !scrubOverlay.lastTooltipRect.isEmpty &&
                        scrubOverlay.lastTooltipRect.contains(x, y)) {
                        inspectedTime = null
                        scrubOverlay.clearBounds()
                        invalidate()
                        notifyTouchClick()
                        return true
                    }
                    val recipeHit = productRenderer?.lastInteractiveRecipeRect?.let {
                        !it.isEmpty && it.contains(x, y)
                    } == true
                    if (pendingRecipeTap && recipeHit && onRecipeOverlayClick != null) {
                        pendingRecipeTap = false
                        notifyTouchClick()
                        onRecipeOverlayClick?.invoke()
                        return true
                    }
                    pendingRecipeTap = false
                    if (allowSampleInspection && points.isNotEmpty() && !plotBounds.isEmpty && plotBounds.contains(x, y)) {
                        updateInspectedFromX(x)
                        announceInspectedSample()
                        notifyTouchClick()
                        return true
                    }
                    if (inspectedTime != null) {
                        inspectedTime = null
                        scrubOverlay.clearBounds()
                        invalidate()
                        notifyTouchClick()
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    pendingRecipeTap = false
                    scrubbing = false
                    verticalScroll = false
                    return false
                }
            }
            return super.onTouchEvent(event)
        }
        val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = TaskTypography.face(context)
            textSize = AppTextUnits.pixels(resources, 11.0f)
            color = context.getColor(R.color.chart_label)
        }
        private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = context.getColor(R.color.chart_grid); strokeWidth = dp(1f)
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val path = Path()
        fun minimumAxisHeight(width: Int): Int {
            val fm = labels.fontMetrics
            val dynamic = standalonePlotMinimumHeightPx ?: productRenderer?.let {
                if (embeddedHistory) it.minimumEmbeddedHistoryHeight() else it.minimumAxisHeight(width, displayedData(data), focusMetric)
            } ?: ceil((fm.descent - fm.ascent) * 4.5f + dp(32f)).toInt()
            return if (embeddedHistory) dynamic else maxOf(dynamic, ceil(dp(96f)).toInt())
        }
        private fun axisColumns() = data.series.associate { series ->
            val strings = (0..4).map { format(series.range.low + (series.range.high - series.range.low) * it / 4) } + series.metric.unit
            series.metric to (strings.maxOf { labels.measureText(it) } + dp(8f))
        }
        fun showsAllAxes(availableWidth: Int): Boolean {
            productRenderer?.let { return it.allAxes(availableWidth, displayedData(data)) }
            val gutters = axisColumns().values.sum() + dp(10f)
            return TaskLayoutPolicy.chartAxes((availableWidth / resources.displayMetrics.density).toInt(),
                ceil(gutters / resources.displayMetrics.density).toInt()) == TaskChartAxisMode.ALL_SCALES
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            productRenderer?.let {
                // While the axis animates, keep the gutter width on the target labels.
                it.layoutAxis = if (liveChart && axisAnimator != null) axisTargetState else null
                val rendered = if (liveChart)
                    displayedData(data.copy(timeStartMs = renderTimeStart, timeEndMs = renderTimeEnd.coerceAtLeast(1)))
                else data
                plotBounds.set(it.draw(canvas, width, height, rendered, focusMetric, selected, false, inspectedTime,
                    if (liveChart) revealThroughMs else null, if (liveChart) unavailableLiveMetrics else emptySet(),
                    simpleLivePresentation = liveCompactChrome, stageMarkersMs = stageMarkersMs,
                    stageOverlay = if (liveChart) stageOverlay else null,
                    nextCutYieldGuide = if (liveChart) nextCutYieldGuide else null))
                val activeSnapshot = if (allowSampleInspection) inspectedTime?.let(::buildScrubSnapshot) else null
                if (activeSnapshot != null) {
                    val railBottom = if (!it.lastStageRailRect.isEmpty) it.lastStageRailRect.bottom else plotBounds.top
                    val recipeClearBottom = if (!it.lastStageRailRect.isEmpty && !it.lastInteractiveRecipeRect.isEmpty &&
                        it.lastInteractiveRecipeRect.bottom < plotBounds.bottom - dp(96f)) {
                        maxOf(railBottom, it.lastInteractiveRecipeRect.bottom)
                    } else railBottom
                    scrubOverlay.drawSingleCup(
                        canvas = canvas,
                        plotBounds = plotBounds,
                        topObstructionBottom = recipeClearBottom,
                        data = rendered,
                        snapshot = activeSnapshot,
                        metricName = ::metricName,
                        metricColor = ::metricColor,
                        drawLine = false,
                    )
                } else {
                    scrubOverlay.clearBounds()
                    if (liveChart && liveCompactChrome &&
                        endpointLabels.draw(canvas, plotBounds, rendered, revealThroughMs, unavailableLiveMetrics, traceIdentity)) {
                        postInvalidateOnAnimation()
                    }
                }
                return
            }
            val fm = labels.fontMetrics
            val lineHeight = fm.descent - fm.ascent
            val outer = dp(5f)
            val axis = data.series.first { it.metric == focusMetric }
            val left = outer + axisColumns().getValue(focusMetric)
            val right = width - outer - dp(5f)
            val top = lineHeight * 2 + dp(12f)
            val bottom = height - lineHeight * 1.5f - dp(12f)
            // Parent measurement exposes the native notice instead of a too-short plot.
            // Also reject overlapping ticks if this child is ever drawn independently.
            plotBounds.setEmpty()
            if (right <= left || bottom - top < lineHeight + dp(8f)) return
            plotBounds.set(left, top, right, bottom)
            val rows = ((bottom - top) / (lineHeight + dp(18f))).toInt().plus(1).coerceIn(2, 4)
            labels.textAlign = Paint.Align.LEFT
            val columnX = outer
            fun drawAxis(series: MetricChartSeries, x: Float) {
                labels.color = metricColor(series.metric)
                labels.textAlign = Paint.Align.LEFT
                canvas.drawText(series.metric.unit, x, dp(3f) - fm.ascent, labels)
                for (row in 0 until rows) {
                    val fraction = row.toFloat() / (rows - 1)
                    val py = bottom - (bottom - top) * fraction
                    canvas.drawText(format(series.range.low + (series.range.high - series.range.low) * fraction),
                        x, py - (fm.ascent + fm.descent) / 2, labels)
                }
            }
            drawAxis(axis, columnX)
            for (row in 0 until rows) {
                val py = bottom - (bottom - top) * row / (rows - 1)
                canvas.drawLine(left, py, right, py, grid)
            }
            labels.color = context.getColor(R.color.chart_label)
            val zero = "0"; val end = seconds(data.timeEndMs) + " s"; val middle = seconds(data.timeEndMs / 2)
            val xMiddle = (left + right) / 2
            val timeY = bottom + lineHeight / 2 + dp(4f) - fm.ascent
            labels.textAlign = Paint.Align.LEFT; canvas.drawText(zero, left, timeY, labels)
            labels.textAlign = Paint.Align.RIGHT; canvas.drawText(end, right, timeY, labels)
            if (xMiddle - labels.measureText(middle) / 2 > left + labels.measureText(zero) + dp(8f) &&
                xMiddle + labels.measureText(middle) / 2 < right - labels.measureText(end) - dp(8f)) {
                labels.textAlign = Paint.Align.CENTER; canvas.drawText(middle, xMiddle, timeY, labels)
            }
            fun x(ms: Long) = left + (right - left) * (ms.toDouble() / data.timeEndMs).toFloat()
            fun y(value: Float, range: ChartRange) = bottom - (bottom - top) * (value - range.low) / (range.high - range.low)
            canvas.save()
            canvas.clipRect(left, top, right, bottom)
            fun drawSeries(series: MetricChartSeries, historic: Boolean) {
                val rawSegments = if (historic) series.reference else series.current
                val breaks = if (historic) data.referenceNonBrewingBreakMs else data.nonBrewingBreakMs
                val segments = if (series.metric == ChartMetric.FLOW || series.metric == ChartMetric.WATER_FLOW) {
                    CurveDisplaySmoother.bridgeShortDisplayGaps(rawSegments, breaks)
                } else {
                    rawSegments
                }
                stroke.color = metricColor(series.metric)
                stroke.alpha = if (historic) 135 else if (selected == null || selected == series.metric) 255 else 190
                stroke.strokeWidth = dp(if (historic) 1.5f else 2f)
                stroke.pathEffect = if (historic) DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f) else null
                stroke.strokeCap = Paint.Cap.ROUND
                for (segment in segments) {
                    path.reset()
                    segment.forEachIndexed { index, value ->
                        if (index == 0) path.moveTo(x(value.elapsedMs), y(value.value, series.range))
                        else path.lineTo(x(value.elapsedMs), y(value.value, series.range))
                    }
                    canvas.drawPath(path, stroke)
                    if (segment.size == 1) {
                        stroke.style = Paint.Style.FILL
                        val point = segment.first()
                        canvas.drawCircle(x(point.elapsedMs), y(point.value, series.range), dp(2f), stroke)
                        stroke.style = Paint.Style.STROKE
                    }
                }
            }
            data.series.forEach { drawSeries(it, true) }
            data.series.sortedBy { it.metric == selected }.forEach { drawSeries(it, false) }
            data.observedThroughMs?.let { canvas.drawLine(x(it), top, x(it), bottom, grid) }
            inspectedTime?.let { time ->
                stroke.color = context.getColor(R.color.mobile_text)
                stroke.alpha = 255
                stroke.strokeWidth = dp(1.5f)
                stroke.pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(3f)), 0f)
                canvas.drawLine(x(time), top, x(time), bottom, stroke)
                stroke.pathEffect = null
            }
            canvas.restore()
            val fallbackSnapshot = if (allowSampleInspection) inspectedTime?.let(::buildScrubSnapshot) else null
            if (fallbackSnapshot != null) {
                scrubOverlay.drawSingleCup(
                    canvas = canvas,
                    plotBounds = plotBounds,
                    topObstructionBottom = plotBounds.top,
                    data = data,
                    snapshot = fallbackSnapshot,
                    metricName = ::metricName,
                    metricColor = ::metricColor,
                    drawLine = false,
                )
            } else {
                scrubOverlay.clearBounds()
            }
            if (points.isEmpty() && reference.isEmpty()) {
                val empty = context.getString(R.string.chart_empty_title)
                if (labels.measureText(empty) <= right - left) {
                    labels.textAlign = Paint.Align.CENTER
                    canvas.drawText(empty, xMiddle, (top + bottom) / 2 - (fm.ascent + fm.descent) / 2, labels)
                }
            }
        }
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density
    private fun format(value: Float) = String.format(Locale.ROOT, "%.1f", value)
    private fun seconds(ms: Long) = String.format(Locale.ROOT, "%.1f", ms / 1000.0)
}
