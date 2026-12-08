package io.openhoyi.mobile

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

/** Moves views, never recreates page content or owns machine state. Insets remain on the parent. */
internal class TaskPageFrame private constructor(private val activity: Activity, private val productVisualStyle: TaskProductVisualStyle? = null,
    destinationProvider: () -> TaskDestination? = { TaskNavigationModel.forPage(activity.javaClass.simpleName) },
    onDestination: (TaskDestination) -> Unit = {}) : LinearLayout(activity) {
    val pageContent = LinearLayout(activity).apply { orientation = VERTICAL }
    val navigation = if (onDestination === NO_ACTION) TaskNavigationView(activity, productVisualStyle)
        else TaskNavigationView(activity, productVisualStyle, destinationProvider, onDestination)
    private val railScroll = ScrollView(activity).apply {
        tag = "task-rail-scroll"; isFillViewport = true; clipToPadding = false
        val chrome = TaskShellVisualStyle(activity)
        setBackgroundColor(chrome.surface)
        if (chrome.studio) {
            foreground = object : android.graphics.drawable.Drawable() {
                private val paint = android.graphics.Paint().apply { color = chrome.border }
                override fun draw(canvas: android.graphics.Canvas) {
                    val w = resources.displayMetrics.density.coerceAtLeast(1f)
                    val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) 0f else bounds.right - w
                    canvas.drawRect(x, 0f, x + w, bounds.bottom.toFloat(), paint)
                }
                override fun setAlpha(alpha: Int) { paint.alpha = alpha }
                override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
                @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            }
        }
        (activity as? ThemedActivity)?.installPageBackdrop(this, chrome.surface, navigation = true)
    }
    private val railColumn = LinearLayout(activity).apply { tag = "task-rail-column"; orientation = VERTICAL }
    private var shellStatus: View? = null
    private val fallbackTools = TaskNavigationView.createToolsHost(activity, if (onDestination === NO_ACTION) { destination ->
        activity.startActivity(android.content.Intent(activity, when (destination) {
            TaskDestination.BREW -> HomeActivity::class.java
            TaskDestination.CURVES -> CurveActivity::class.java
            TaskDestination.HISTORY -> HistoryActivity::class.java
            TaskDestination.BEANS -> BeanInventoryActivity::class.java
            TaskDestination.SCALE -> ScaleActivity::class.java
            TaskDestination.SETTINGS -> AppSettingsActivity::class.java
        }))
    } else onDestination).apply { tag = "task-tools-fallback"; productVisualStyle?.styleHeader(this) }
    private var fullRailHeight = -1
    private var measuredFontScale = -1f
    private var measuredRailWidthDp = -1
    private var measuredVisibility: NavigationVisibility? = null
    var mode = TaskNavigationMode.BOTTOM
        private set
    var toolsInTopBar = true
        private set
    private var configuredMode: TaskNavigationMode? = null
    private var allDestinations = false
    private var secondaryPage = false
    private var rawSystemBarInsets = SystemBarInsets.ZERO
    private var rawImeBottom = 0
    private val railWidthDp: Int get() {
        val baseline = if (allDestinations && activity is MainActivity) 104
            else if (productVisualStyle == null) TaskLayoutPolicy.RAIL_WIDTH_DP else 80
        val required = maxOf(navigation.requiredRailWidth(),
            (shellStatus as? TaskShellStatusView)?.requiredRailWidth() ?: 0)
        return maxOf(baseline, kotlin.math.ceil(required / resources.displayMetrics.density).toInt())
    }

    init {
        tag = TAG
        railScroll.addView(railColumn, android.widget.FrameLayout.LayoutParams(-1, -2))
        // FragmentManager restores pages in FragmentActivity.onStart, before this view's
        // first measure. Keep the page container attached as soon as setContentView runs.
        orientation = VERTICAL
        addView(pageContent, LayoutParams(-1, 0, 1f))
        addView(navigation, LayoutParams(-1, -2))
        configuredMode = TaskNavigationMode.BOTTOM
    }

    fun installShellStatus(view: View) {
        require(allDestinations) { "Shell status belongs to MainActivity only" }
        shellStatus = view
        applyCurrentInsets()
        requestLayout()
    }

    fun setSystemBarInsets(bars: SystemBarInsets, imeBottom: Int = 0) {
        val safeIme = imeBottom.coerceAtLeast(0)
        if (rawSystemBarInsets == bars && rawImeBottom == safeIme) return
        rawSystemBarInsets = bars
        rawImeBottom = safeIme
        applyCurrentInsets()
        requestLayout()
    }

    private fun resolveInsetLayout(): TaskPageFrameInsetLayout = TaskPageFrameInsetPolicy.resolve(
        mode = mode,
        secondaryPage = secondaryPage,
        hasShellStatus = shellStatus != null,
        bars = rawSystemBarInsets,
        imeBottom = rawImeBottom,
        bottomNavHeight = if (mode == TaskNavigationMode.BOTTOM && navigation.visibility == VISIBLE) {
            navigation.measuredHeight
        } else {
            0
        },
        rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL,
    )

    private fun railBaseInset(): Int =
        if (allDestinations && activity is MainActivity && mode == TaskNavigationMode.RAIL &&
            resources.configuration.smallestScreenWidthDp >= 600
        ) HoyiUi.dp(activity, 4) else 0

    fun applyCurrentInsets() {
        val layout = resolveInsetLayout()
        val railInset = railBaseInset()
        val railLeft = railInset + layout.rail.left
        val railTop = layout.rail.top
        val railRight = railInset + layout.rail.right
        val railBottom = layout.rail.bottom
        if (railScroll.paddingLeft != railLeft || railScroll.paddingTop != railTop ||
            railScroll.paddingRight != railRight || railScroll.paddingBottom != railBottom
        ) {
            railScroll.setPadding(railLeft, railTop, railRight, railBottom)
        }
        (shellStatus as? TaskShellStatusView)?.setSystemBarInsets(layout.topBar)
        navigation.setSystemBarInsets(layout.bottomNav)
        val tabContainer = pageContent.findViewWithTag<android.view.ViewGroup>("task-tab-content")
        if (tabContainer != null) {
            for (index in 0 until tabContainer.childCount) {
                val fragmentRoot = tabContainer.getChildAt(index)
                val target = if (fragmentRoot is android.widget.FrameLayout &&
                    fragmentRoot.background !is PageBackdrop &&
                    fragmentRoot.childCount == 1
                ) {
                    fragmentRoot.getChildAt(0)
                } else {
                    fragmentRoot
                }
                EdgeToEdgeWindow.applyPaddingPreservingBase(target, layout.content)
            }
        }
    }

    fun refreshNavigationVisibility() {
        measuredVisibility = null
        fullRailHeight = -1
        navigation.refreshSelection()
        applyCurrentInsets()
        requestLayout()
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val usableHeight = (height - rawSystemBarInsets.top - rawSystemBarInsets.bottom).coerceAtLeast(0)
        val widthDp = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED)
            resources.configuration.screenWidthDp
        else ((MeasureSpec.getSize(widthMeasureSpec) - rawSystemBarInsets.left - rawSystemBarInsets.right)
            .coerceAtLeast(1) / density).toInt()
        val policy = TaskLayoutPolicy.decide(widthDp.coerceAtLeast(1), (usableHeight / density).toInt(),
            portrait = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
        val visibility = activity.navigationVisibility()
        // Measure actual labels at the rail width; font scaling or hidden tabs can change rail height.
        if (fullRailHeight < 0 || measuredFontScale != resources.configuration.fontScale ||
            measuredRailWidthDp != railWidthDp || measuredVisibility != visibility) {
            navigation.render(TaskNavigationMode.RAIL, true)
            navigation.measure(MeasureSpec.makeMeasureSpec(HoyiUi.dp(activity, railWidthDp), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            fullRailHeight = navigation.measuredHeight
            measuredFontScale = resources.configuration.fontScale
            measuredRailWidthDp = railWidthDp
            measuredVisibility = visibility
        }
        val compactTools = !secondaryPage && !allDestinations &&
            (policy.toolsInTopBar || policy.navigation == TaskNavigationMode.RAIL && fullRailHeight > usableHeight)
        mode = policy.navigation
        toolsInTopBar = compactTools
        val insetLayout = resolveInsetLayout()
        val railInset = railBaseInset()
        val railOuterWidth = HoyiUi.dp(activity, railWidthDp) + 2 * railInset + insetLayout.rail.left + insetLayout.rail.right
        val statusHeight = if (mode == TaskNavigationMode.RAIL)
            (shellStatus as? TaskShellStatusView)?.requiredRailHeight(HoyiUi.dp(activity, railWidthDp)) ?: 0 else 0
        val compactRailGapDp = if (allDestinations && mode == TaskNavigationMode.RAIL && fullRailHeight + statusHeight > usableHeight) {
            // Fit the six page destinations before spending space on their gutters.
            // The device section stays in the same scrollable column.
            val count = visibility.visibleAll().size
            (((usableHeight / density).toInt() - count * 48) / (count + 1)).coerceIn(0, 8)
        } else null
        navigation.render(mode, allDestinations || mode == TaskNavigationMode.RAIL && !compactTools,
            compactRailGapDp = compactRailGapDp)
        navigation.visibility = if (secondaryPage) GONE else VISIBLE
        railScroll.visibility = if (secondaryPage) GONE else VISIBLE
        if (configuredMode != mode) {
            configuredMode = mode
            removeAllViews()
            if (navigation.parent === this) removeView(navigation)
            if (navigation.parent === railColumn) railColumn.removeView(navigation)
            orientation = if (mode == TaskNavigationMode.RAIL) HORIZONTAL else VERTICAL
            if (mode == TaskNavigationMode.RAIL) {
                railColumn.addView(navigation, 0, LayoutParams(-1, 0, 1f))
                addView(railScroll, LayoutParams(railOuterWidth, -1))
                addView(pageContent, LayoutParams(0, -1, 1f))
            } else {
                addView(pageContent, LayoutParams(-1, 0, 1f))
                addView(navigation, LayoutParams(-1, -2))
            }
        }
        if (mode == TaskNavigationMode.RAIL && railScroll.layoutParams.width != railOuterWidth)
            railScroll.layoutParams = LayoutParams(railOuterWidth, -1)
        shellStatus?.let { status ->
            val railStatus = mode == TaskNavigationMode.RAIL
            val target = if (railStatus) railColumn else pageContent
            if (status.parent !== target) {
                (status.parent as? android.view.ViewGroup)?.removeView(status)
                if (target === railColumn) target.addView(status, LayoutParams(-1, -2))
                else target.addView(status, 0, LayoutParams(-1, -2))
            }
            (status as? TaskShellStatusView)?.renderMode(if (railStatus) TaskNavigationMode.RAIL else TaskNavigationMode.BOTTOM)
        }
        val host = pageContent.findViewWithTag<View>("task-tools-host")
        // Settings retain their original scrolling content. Tools must not scroll away with its header.
        var ancestor = host?.parent
        var scrollingHeader = false
        while (ancestor is View && ancestor !== pageContent) {
            if (ancestor is ScrollView || ancestor is android.widget.HorizontalScrollView) scrollingHeader = true
            ancestor = ancestor.parent
        }
        if (host != null && !scrollingHeader) {
            host.visibility = if (compactTools) VISIBLE else GONE
            if (fallbackTools.parent === pageContent) pageContent.removeView(fallbackTools)
        } else if (compactTools) {
            host?.visibility = GONE
            if (fallbackTools.parent == null) pageContent.addView(fallbackTools, 0, LayoutParams(-1, -2))
            fallbackTools.visibility = VISIBLE
        } else {
            host?.visibility = GONE
            fallbackTools.visibility = GONE
        }
        applyCurrentInsets()
        val beforeBottomNavHeight = navigation.measuredHeight
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (mode == TaskNavigationMode.BOTTOM && rawImeBottom > 0 && navigation.measuredHeight != beforeBottomNavHeight) {
            applyCurrentInsets()
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    companion object {
        const val TAG = "task-page-frame"
        private val NO_ACTION: (TaskDestination) -> Unit = {}
        fun refreshInsets(view: View) {
            var current: Any? = view.parent
            while (current is View && current !is TaskPageFrame) current = current.parent
            (current as? TaskPageFrame)?.applyCurrentInsets()
        }
        fun host(activity: Activity, style: TaskProductVisualStyle, selected: () -> TaskDestination,
            onDestination: (TaskDestination) -> Unit): TaskPageFrame =
            TaskPageFrame(activity, style, selected, onDestination).apply { allDestinations = true }
        fun install(activity: Activity, parent: LinearLayout, productVisualStyle: TaskProductVisualStyle? = null): TaskPageFrame {
            (parent.findViewWithTag<View>(TAG) as? TaskPageFrame)?.let {
                check(productVisualStyle == null || it.productVisualStyle === productVisualStyle) { "Page style must be supplied on initial frame installation" }
                return it
            }
            val frame = TaskPageFrame(activity, productVisualStyle, onDestination = NO_ACTION).apply {
                secondaryPage = activity.javaClass.simpleName !in setOf("HomeActivity", "ExtractionActivity", "CurveActivity",
                    "HistoryActivity", "BeanInventoryActivity", "ScaleActivity", "AppSettingsActivity") ||
                    (activity is ScaleActivity && activity.intent.getBooleanExtra(ScaleActivity.EXTRA_CAPTURE_BEAN_DOSE, false))
            }
            while (parent.childCount > 0) {
                val child = parent.getChildAt(0)
                val params = child.layoutParams
                parent.removeViewAt(0)
                frame.pageContent.addView(child, params)
            }
            parent.addView(frame, LayoutParams(-1, -1))
            return frame
        }
    }
}
