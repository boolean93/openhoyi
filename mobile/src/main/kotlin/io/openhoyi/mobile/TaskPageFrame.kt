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
    private val railChrome = TaskShellVisualStyle(activity)
    private fun studioRailDividerDrawable(): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = railChrome.border }
            override fun draw(canvas: android.graphics.Canvas) {
                val w = resources.displayMetrics.density.coerceAtLeast(1f)
                val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) 0f else bounds.right - w
                canvas.drawRect(x, 0f, x + w, bounds.bottom.toFloat(), paint)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
    private val railScroll = ScrollView(activity).apply {
        tag = "task-rail-scroll"; isFillViewport = true; clipToPadding = false
        setBackgroundColor(railChrome.surface)
        if (railChrome.studio) foreground = studioRailDividerDrawable()
        (activity as? ThemedActivity)?.installPageBackdrop(this, railChrome.surface, navigation = true)
    }
    private val railHostLazy = lazy(LazyThreadSafetyMode.NONE) {
        LinearLayout(activity).apply {
            tag = "task-rail-host"; orientation = VERTICAL; clipToPadding = false
            setBackgroundColor(railChrome.surface)
            if (railChrome.studio) foreground = studioRailDividerDrawable()
            (activity as? ThemedActivity)?.installPageBackdrop(this, railChrome.surface, navigation = true)
        }
    }
    private val railHost: LinearLayout get() = railHostLazy.value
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
    private var configuredCompactRail = false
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
        if (configuredCompactRail) {
            // The phone landscape rail hugs the left edge clear of the centered bottom gesture bar;
            // TaskShellStatusView already provides a 6dp bottom margin, so omit extra bottom bar inset here.
            val compactRailBottom = 0
            if (railHost.paddingLeft != railLeft || railHost.paddingTop != railTop ||
                railHost.paddingRight != railRight || railHost.paddingBottom != compactRailBottom
            ) {
                railHost.setPadding(railLeft, railTop, railRight, compactRailBottom)
            }
            if (railScroll.paddingLeft != 0 || railScroll.paddingTop != 0 ||
                railScroll.paddingRight != 0 || railScroll.paddingBottom != 0
            ) {
                railScroll.setPadding(0, 0, 0, 0)
            }
        } else {
            if (railScroll.paddingLeft != railLeft || railScroll.paddingTop != railTop ||
                railScroll.paddingRight != railRight || railScroll.paddingBottom != railBottom
            ) {
                railScroll.setPadding(railLeft, railTop, railRight, railBottom)
            }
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
        val portrait = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val usableHeightDp = (usableHeight / density).toInt()
        val policy = TaskLayoutPolicy.decide(widthDp.coerceAtLeast(1), usableHeightDp, portrait = portrait)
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
        val railContentWidth = HoyiUi.dp(activity, railWidthDp)
        val railOuterWidth = railContentWidth + 2 * railInset + insetLayout.rail.left + insetLayout.rail.right
        val phoneLandscapeRail = allDestinations && activity is MainActivity && mode == TaskNavigationMode.RAIL &&
            shellStatus is TaskShellStatusView &&
            TaskLayoutPolicy.isPhoneLandscape(portrait, resources.configuration.smallestScreenWidthDp, usableHeightDp)
        val statusHeight = if (mode == TaskNavigationMode.RAIL) {
            val statusView = shellStatus as? TaskShellStatusView
            if (phoneLandscapeRail) statusView?.requiredCompactRailHeight(railContentWidth) ?: 0
            else statusView?.requiredRailHeight(railContentWidth) ?: 0
        } else 0
        val compactRailGapDp = if (allDestinations && mode == TaskNavigationMode.RAIL &&
            (phoneLandscapeRail || fullRailHeight + statusHeight > usableHeight)
        ) {
            val count = visibility.visibleAll().size
            if (phoneLandscapeRail) {
                val railAvailableDp = ((height - rawSystemBarInsets.top).coerceAtLeast(0) / density).toInt()
                TaskLayoutPolicy.phoneLandscapeRailNavGapDp(
                    availableRailHeightDp = railAvailableDp,
                    statusHeightDp = kotlin.math.ceil(statusHeight / density).toInt(),
                    visibleItemCount = count,
                )
            } else {
                (((usableHeightDp - count * 48) / (count + 1)).coerceIn(0, 8))
            }
        } else null
        navigation.render(mode, allDestinations || mode == TaskNavigationMode.RAIL && !compactTools,
            compactRailGapDp = compactRailGapDp)
        navigation.visibility = if (secondaryPage) GONE else VISIBLE
        railScroll.visibility = if (secondaryPage) GONE else VISIBLE
        if (railHostLazy.isInitialized()) railHost.visibility = if (secondaryPage) GONE else VISIBLE
        if (configuredMode != mode || configuredCompactRail != phoneLandscapeRail) {
            configuredMode = mode
            configuredCompactRail = phoneLandscapeRail
            removeAllViews()
            if (railHostLazy.isInitialized()) railHost.removeAllViews()
            if (navigation.parent === this) removeView(navigation)
            if (navigation.parent === railColumn) railColumn.removeView(navigation)
            (railScroll.parent as? android.view.ViewGroup)?.removeView(railScroll)
            (shellStatus?.parent as? android.view.ViewGroup)?.removeView(shellStatus)
            orientation = if (mode == TaskNavigationMode.RAIL) HORIZONTAL else VERTICAL
            if (mode == TaskNavigationMode.RAIL && phoneLandscapeRail) {
                railScroll.background = null
                railScroll.foreground = null
                railScroll.isVerticalScrollBarEnabled = false
                railScroll.isVerticalFadingEdgeEnabled = true
                railScroll.setFadingEdgeLength(HoyiUi.dp(activity, 12))
                railColumn.addView(navigation, 0, LayoutParams(-1, 0, 1f))
                railHost.addView(railScroll, LayoutParams(-1, 0, 1f))
                addView(railHost, LayoutParams(railOuterWidth, -1))
                addView(pageContent, LayoutParams(0, -1, 1f))
            } else if (mode == TaskNavigationMode.RAIL) {
                railScroll.isVerticalScrollBarEnabled = true
                railScroll.isVerticalFadingEdgeEnabled = false
                railScroll.setBackgroundColor(railChrome.surface)
                railScroll.foreground = if (railChrome.studio) studioRailDividerDrawable() else null
                (activity as? ThemedActivity)?.installPageBackdrop(railScroll, railChrome.surface, navigation = true)
                railColumn.addView(navigation, 0, LayoutParams(-1, 0, 1f))
                addView(railScroll, LayoutParams(railOuterWidth, -1))
                addView(pageContent, LayoutParams(0, -1, 1f))
            } else {
                addView(pageContent, LayoutParams(-1, 0, 1f))
                addView(navigation, LayoutParams(-1, -2))
            }
        }
        if (mode == TaskNavigationMode.RAIL) {
            val activeRail = if (phoneLandscapeRail) railHost else railScroll
            if (activeRail.layoutParams.width != railOuterWidth) activeRail.layoutParams = LayoutParams(railOuterWidth, -1)
        }
        shellStatus?.let { status ->
            val railStatus = mode == TaskNavigationMode.RAIL
            val target = when {
                railStatus && phoneLandscapeRail -> railHost
                railStatus -> railColumn
                else -> pageContent
            }
            if (status.parent !== target) {
                (status.parent as? android.view.ViewGroup)?.removeView(status)
                if (target === railColumn || target === railHost) target.addView(status, LayoutParams(-1, -2))
                else target.addView(status, 0, LayoutParams(-1, -2))
            }
            (status as? TaskShellStatusView)?.renderMode(
                if (railStatus) TaskNavigationMode.RAIL else TaskNavigationMode.BOTTOM,
                compactRail = phoneLandscapeRail,
            )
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
