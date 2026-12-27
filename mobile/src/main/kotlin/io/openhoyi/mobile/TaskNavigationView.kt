package io.openhoyi.mobile

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.MetricAffectingSpan
import android.text.style.UpdateAppearance
import android.view.Gravity
import android.view.View
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.*

internal class TaskNavigationView(private val activity: Activity, private val productVisualStyle: TaskProductVisualStyle? = null,
    private val destinationProvider: () -> TaskDestination? = { TaskNavigationModel.forPage(activity.javaClass.simpleName) },
    private val onDestination: (TaskDestination) -> Unit = { open(activity, it) }) : LinearLayout(activity) {
    private val chrome = TaskShellVisualStyle(activity)
    init {
        setBackgroundColor(chrome.surface)
        (activity as? ThemedActivity)?.installPageBackdrop(this, chrome.surface, navigation = true)
    }
    private data class RenderState(
        val mode: TaskNavigationMode,
        val includeTools: Boolean,
        val compactRailGapDp: Int?,
        val visibility: NavigationVisibility,
    )
    private data class LayoutSignature(
        val mode: TaskNavigationMode,
        val width: Int,
        val height: Int,
        val paddingLeft: Int,
        val paddingTop: Int,
        val paddingRight: Int,
        val paddingBottom: Int,
        val fontScale: Float,
    )
    private data class TabEntry(
        val destination: TaskDestination,
        val item: LinearLayout,
        val glyph: View,
        val label: NavTabLabelView,
        val accessibleLabel: String,
        val brandHome: Boolean,
        val studioStyled: Boolean,
    )

    private var rendered: RenderState? = null
    private var navigationLocked = false
    private var lockedToast: Toast? = null
    private var basePadding = SystemBarInsets.ZERO
    private var systemBarInsets = SystemBarInsets.ZERO

    private val tabEntries = mutableListOf<TabEntry>()
    private val entryByItem = LinkedHashMap<View, TabEntry>()
    private var selectedDestination: TaskDestination? = null

    private val leadInterpolator = PathInterpolator(
        NavTabLiquidMotion.LEAD_X1,
        NavTabLiquidMotion.LEAD_Y1,
        NavTabLiquidMotion.LEAD_X2,
        NavTabLiquidMotion.LEAD_Y2,
    )
    private val trailInterpolator = PathInterpolator(
        NavTabLiquidMotion.TRAIL_X1,
        NavTabLiquidMotion.TRAIL_Y1,
        NavTabLiquidMotion.TRAIL_X2,
        NavTabLiquidMotion.TRAIL_Y2,
    )
    private val linearInterpolator = LinearInterpolator()
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = chrome.selected
    }
    private val liquidPath = Path()
    private val scratchRect = RectF()
    private var hasLaidOutIndicator = false
    private var hasIndicator = false
    private var lastLayoutSignature: LayoutSignature? = null
    private var liveBounds = NavTabLiquidMotion.Bounds(0f, 0f, 0f, 0f)
    private var liveFrame = NavTabLiquidMotion.FrameState(liveBounds, 0f, true)
    private var indicatorAnimator: ValueAnimator? = null
    private val animationClock = NavTabLiquidMotion.AnimationClock()
    private var animFromBounds = liveBounds
    private var animToBounds = liveBounds
    private var animProgress = 1f

    fun setSystemBarInsets(insets: SystemBarInsets) {
        if (systemBarInsets == insets) return
        systemBarInsets = insets
        applyPadding()
    }

    private fun applyPadding() {
        val extra = if (rendered?.mode == TaskNavigationMode.BOTTOM) systemBarInsets else SystemBarInsets.ZERO
        val left = basePadding.left + extra.left
        val top = basePadding.top + extra.top
        val right = basePadding.right + extra.right
        val bottom = basePadding.bottom + extra.bottom
        if (paddingLeft != left || paddingTop != top || paddingRight != right || paddingBottom != bottom) {
            setPadding(left, top, right, bottom)
        }
    }

    /** Locks all top-level navigation items while live extraction is actively running. */
    fun setNavigationLocked(locked: Boolean) {
        if (navigationLocked == locked) return
        navigationLocked = locked
        if (!locked) {
            lockedToast?.cancel()
            lockedToast = null
        }
        if (tabEntries.isNotEmpty()) {
            tabEntries.forEach { entry ->
                entry.item.contentDescription = contentDescriptionFor(entry.accessibleLabel)
            }
        } else {
            rendered = null
            requestLayout()
        }
    }

    private fun contentDescriptionFor(accessibleLabel: String): String =
        if (navigationLocked) activity.getString(R.string.extraction_nav_locked, accessibleLabel) else accessibleLabel

    private class WordmarkLineSpan(
        private val sizePx: Float,
        private val face: Typeface,
        private val spacingEm: Float,
    ) : MetricAffectingSpan() {
        override fun updateMeasureState(textPaint: TextPaint) {
            textPaint.textSize = sizePx
            textPaint.typeface = face
            textPaint.letterSpacing = spacingEm
            textPaint.isFakeBoldText = false
        }

        override fun updateDrawState(textPaint: TextPaint) {
            updateMeasureState(textPaint)
        }
    }

    private class DynamicColorSpan(private val colorProvider: () -> Int) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.color = colorProvider()
        }
    }

    private class NavTabLabelView(context: Context) : TextView(context) {
        var isBrandRailWordmark: Boolean = false
        var wordmarkBaseTint: Int = 0
        var wordmarkBaseActive: Boolean = false
        var drawTintOverride: Int? = null
        var drawActiveOverride: Boolean? = null

        override fun onDraw(canvas: Canvas) {
            val overrideColor = drawTintOverride
            if (overrideColor == null || isBrandRailWordmark) {
                super.onDraw(canvas)
                return
            }
            val textLayout = layout
            if (textLayout == null) {
                super.onDraw(canvas)
                return
            }
            val save = canvas.save()
            canvas.translate(
                compoundPaddingLeft.toFloat() - scrollX,
                totalPaddingTop.toFloat() - scrollY,
            )
            val savedColor = paint.color
            paint.color = overrideColor
            paint.drawableState = drawableState
            try {
                textLayout.draw(canvas)
            } finally {
                paint.color = savedColor
                canvas.restoreToCount(save)
            }
        }
    }

    private class NavTabTintImageView(context: Context, private var baseTint: Int) : ImageView(context) {
        var drawTintOverride: Int? = null

        fun setTintColor(color: Int) {
            if (baseTint == color) return
            baseTint = color
            imageTintList = ColorStateList.valueOf(color)
        }

        override fun onDraw(canvas: Canvas) {
            val override = drawTintOverride
            val d = drawable
            if (override == null || d == null) {
                super.onDraw(canvas)
                return
            }
            val savedCallback = d.callback
            d.callback = null
            d.setTint(override)
            try {
                super.onDraw(canvas)
            } finally {
                d.setTint(baseTint)
                d.callback = savedCallback
            }
        }
    }

    private fun measureWordmarkLine(line: String, sizeSp: Float, weight: Int, letterSpacingEm: Float): Float =
        TextPaint().apply {
            textSize = AppTextUnits.pixels(activity.resources, sizeSp)
            typeface = NavHomeWordmark.latinWordmarkTypeface(weight)
            letterSpacing = letterSpacingEm
        }.measureText(line)

    private fun buildBrandRailWordmark(spec: NavHomeWordmark.RailSpec, label: NavTabLabelView): CharSequence {
        val text = NavHomeWordmark.RAIL_TEXT
        val split = NavHomeWordmark.RAIL_TOP_LINE.length
        val openLineEnd = split + 1 // Include '\n' so line 0 adopts the compact 9sp/8.5sp metrics.
        return SpannableStringBuilder(text).apply {
            setSpan(
                WordmarkLineSpan(
                    sizePx = AppTextUnits.pixels(activity.resources, spec.openSizeSp),
                    face = NavHomeWordmark.latinWordmarkTypeface(spec.openWeight),
                    spacingEm = spec.openLetterSpacingEm,
                ),
                0,
                openLineEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                DynamicColorSpan {
                    NavHomeWordmark.openLineColor(
                        baseTint = label.drawTintOverride ?: label.wordmarkBaseTint,
                        active = label.drawActiveOverride ?: label.wordmarkBaseActive,
                    )
                },
                0,
                split,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                WordmarkLineSpan(
                    sizePx = AppTextUnits.pixels(activity.resources, spec.hoyiSizeSp),
                    face = NavHomeWordmark.latinWordmarkTypeface(spec.hoyiWeight),
                    spacingEm = spec.hoyiLetterSpacingEm,
                ),
                openLineEnd,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                DynamicColorSpan { label.drawTintOverride ?: label.wordmarkBaseTint },
                openLineEnd,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    /** Keep translated labels intact at the selected app text size, without shrinking text. */
    fun requiredRailWidth(): Int {
        val compactStudioRail = chrome.studio && activity.isStudioCompactLandscape()
        val labelSp = if (compactStudioRail) 14f else 16f
        val paint = TextPaint().apply {
            textSize = AppTextUnits.pixels(activity.resources, labelSp)
            typeface = TaskTypography.face(activity, 500)
        }
        val widest = activity.navigationVisibility().visibleAll().maxOf { destination ->
            if (activity is MainActivity && destination == TaskDestination.BREW) {
                val spec = NavHomeWordmark.railSpec(compactStudioRail)
                maxOf(
                    measureWordmarkLine(NavHomeWordmark.RAIL_TOP_LINE, spec.openSizeSp, spec.openWeight, spec.openLetterSpacingEm),
                    measureWordmarkLine(NavHomeWordmark.RAIL_BOTTOM_LINE, spec.hoyiSizeSp, spec.hoyiWeight, spec.hoyiLetterSpacingEm),
                )
            } else {
                val id = when {
                    chrome.studio && destination == TaskDestination.SCALE -> R.string.task_scale_studio_tab
                    else -> label(destination)
                }
                paint.measureText(activity.getString(id))
            }
        }
        val extraDp = if (compactStudioRail) {
            val startDp = StudioCapsuleGeometry.iconPaddingDp(48f, 18f)
            val endDp = StudioCapsuleGeometry.textPaddingDp(48f, 10f)
            startDp + 18 + 6 + endDp + 12
        } else if (chrome.studio) {
            val startDp = StudioCapsuleGeometry.iconPaddingDp(50f, 22f)
            val endDp = StudioCapsuleGeometry.textPaddingDp(50f, 15f)
            startDp + 22 + 8 + endDp + 16
        } else 24 + 8 + 16
        return kotlin.math.ceil(widest + HoyiUi.dp(activity, extraDp)).toInt()
    }

    fun refreshSelection() {
        val currentRendered = rendered
        if (currentRendered == null || tabEntries.isEmpty() || activity.navigationVisibility() != currentRendered.visibility) {
            rendered = null
            requestLayout()
            return
        }
        syncSelection(animate = true)
    }

    private fun unselectedTint(): Int = if (chrome.studio) chrome.muted else chrome.ink

    private fun tintFor(active: Boolean): Int = if (active) chrome.selectedInk else unselectedTint()

    private fun applyEntryRestingVisuals(entry: TabEntry, active: Boolean, deferTypeface: Boolean = false) {
        val tint = tintFor(active)
        entry.item.isSelected = active
        when (val g = entry.glyph) {
            is StudioNavIconView -> g.setTintColor(tint)
            is HomeVisualIcon -> g.setTintColor(tint)
            is NavTabTintImageView -> g.setTintColor(tint)
        }
        if (entry.label.isBrandRailWordmark) {
            entry.label.wordmarkBaseTint = tint
            entry.label.wordmarkBaseActive = active
            entry.label.setTextColor(tint)
            entry.label.invalidate()
        } else {
            if (!deferTypeface && !entry.brandHome && entry.studioStyled) {
                val nextTypeface = TaskTypography.face(activity, if (active) 700 else 500)
                if (entry.label.typeface != nextTypeface) {
                    entry.label.typeface = nextTypeface
                }
            }
            entry.label.setTextColor(tint)
        }
    }

    private fun applyPendingTypefaces() {
        val currentDest = selectedDestination
        for (entry in tabEntries) {
            if (entry.brandHome || !entry.studioStyled) continue
            val nextTypeface = TaskTypography.face(activity, if (entry.destination == currentDest) 700 else 500)
            if (entry.label.typeface != nextTypeface) {
                entry.label.typeface = nextTypeface
            }
        }
    }

    private fun setEntryDrawOverride(entry: TabEntry, tint: Int?, active: Boolean?) {
        when (val g = entry.glyph) {
            is StudioNavIconView -> g.drawColorOverride = tint
            is HomeVisualIcon -> g.drawTintOverride = tint
            is NavTabTintImageView -> g.drawTintOverride = tint
        }
        entry.label.drawTintOverride = tint
        entry.label.drawActiveOverride = active
    }

    private fun boundsOf(view: View): NavTabLiquidMotion.Bounds = NavTabLiquidMotion.Bounds(
        left = view.left.toFloat(),
        top = view.top.toFloat(),
        right = view.right.toFloat(),
        bottom = view.bottom.toFloat(),
    )

    private fun maxCornerRadiusPx(mode: TaskNavigationMode, targetBounds: NavTabLiquidMotion.Bounds): Float =
        NavTabLiquidMotion.resolveMaxCornerRadiusPx(
            mode = mode,
            studio = chrome.studio,
            targetBounds = targetBounds,
            bottomRadiusDp = chrome.navigationCornerRadiusDp(bottomBar = true).toFloat(),
            classicRadiusDp = chrome.navigationCornerRadiusDp(bottomBar = false).toFloat(),
            density = resources.displayMetrics.density,
        )

    private fun updateIndicatorPath(mode: TaskNavigationMode, frame: NavTabLiquidMotion.FrameState, targetBounds: NavTabLiquidMotion.Bounds) {
        liveFrame = frame
        liveBounds = frame.bounds
        val maxR = maxCornerRadiusPx(mode, targetBounds)
        val contour = NavTabLiquidMotion.buildContour(
            mode = mode,
            frame = frame,
            maxCornerRadiusPx = maxR,
            density = resources.displayMetrics.density,
        )
        NavTabLiquidMotion.writeContourToPath(contour, liquidPath, scratchRect)
    }

    private fun cancelIndicatorAnimation() {
        val current = indicatorAnimator ?: return
        indicatorAnimator = null
        current.cancel()
    }

    private fun snapToDestination(destination: TaskDestination?) {
        cancelIndicatorAnimation()
        applyPendingTypefaces()
        val mode = rendered?.mode
        val targetEntry = destination?.let { dest -> tabEntries.firstOrNull { it.destination == dest } }
        if (mode == null || targetEntry == null || targetEntry.item.width <= 0 || targetEntry.item.height <= 0) {
            hasIndicator = false
            liquidPath.rewind()
            invalidate()
            return
        }
        val targetBounds = boundsOf(targetEntry.item)
        hasIndicator = true
        hasLaidOutIndicator = true
        animFromBounds = targetBounds
        animToBounds = targetBounds
        animProgress = 1f
        updateIndicatorPath(
            mode = mode,
            frame = NavTabLiquidMotion.FrameState(bounds = targetBounds, elongation = 0f, movingForward = true),
            targetBounds = targetBounds,
        )
        invalidate()
    }

    private fun syncSelection(animate: Boolean) {
        val nextDest = destinationProvider()
        val previousDest = selectedDestination
        selectedDestination = nextDest

        val mode = rendered?.mode
        val targetEntry = nextDest?.let { dest -> tabEntries.firstOrNull { it.destination == dest } }
        val willAnimate = animate &&
            nextDest != previousDest &&
            mode != null &&
            targetEntry != null &&
            isAttachedToWindow &&
            isLaidOut &&
            width > 0 &&
            height > 0 &&
            hasLaidOutIndicator &&
            hasIndicator &&
            !liveBounds.isEmpty &&
            targetEntry.item.width > 0 &&
            targetEntry.item.height > 0 &&
            ValueAnimator.areAnimatorsEnabled() &&
            liveBounds != boundsOf(targetEntry.item)

        // Defer Studio 500<->700 typeface swap while animating so the click frame does not trigger
        // a full-window requestLayout() + PageBackdropBinding.onGlobalLayout() pass.
        tabEntries.forEach { entry ->
            applyEntryRestingVisuals(entry, active = entry.destination == nextDest, deferTypeface = willAnimate)
        }

        if (nextDest == previousDest) {
            if (indicatorAnimator?.isRunning != true && hasLaidOutIndicator) {
                snapToDestination(nextDest)
            } else {
                invalidate()
            }
            return
        }

        if (!willAnimate || mode == null || targetEntry == null) {
            snapToDestination(nextDest)
            return
        }

        val fromBounds = liveBounds
        val toBounds = boundsOf(targetEntry.item)

        cancelIndicatorAnimation()
        animationClock.reset()
        animFromBounds = fromBounds
        animToBounds = toBounds
        animProgress = 0f
        hasIndicator = true

        val density = resources.displayMetrics.density
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = NavTabLiquidMotion.DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = linearInterpolator
            addUpdateListener { anim ->
                if (indicatorAnimator !== anim) return@addUpdateListener
                val raw = animationClock.advance(AnimationUtils.currentAnimationTimeMillis())
                animProgress = raw
                if (raw >= 1f) {
                    indicatorAnimator = null
                    anim.cancel()
                    updateIndicatorPath(
                        mode = mode,
                        frame = NavTabLiquidMotion.FrameState(bounds = animToBounds, elongation = 0f, movingForward = liveFrame.movingForward),
                        targetBounds = animToBounds,
                    )
                    applyPendingTypefaces()
                    invalidate()
                    return@addUpdateListener
                }
                val frame = NavTabLiquidMotion.evaluateFrame(
                    mode = mode,
                    from = animFromBounds,
                    to = animToBounds,
                    rawProgress = raw,
                    density = density,
                    leadEasing = leadInterpolator::getInterpolation,
                    trailEasing = trailInterpolator::getInterpolation,
                )
                updateIndicatorPath(mode, frame, animToBounds)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled || indicatorAnimator !== animation) return
                    indicatorAnimator = null
                    animProgress = 1f
                    updateIndicatorPath(
                        mode = mode,
                        frame = NavTabLiquidMotion.FrameState(bounds = animToBounds, elongation = 0f, movingForward = liveFrame.movingForward),
                        targetBounds = animToBounds,
                    )
                    applyPendingTypefaces()
                    invalidate()
                }
            })
        }
        indicatorAnimator = animator
        animator.start()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val mode = rendered?.mode ?: return
        val signature = LayoutSignature(
            mode = mode,
            width = r - l,
            height = b - t,
            paddingLeft = paddingLeft,
            paddingTop = paddingTop,
            paddingRight = paddingRight,
            paddingBottom = paddingBottom,
            fontScale = resources.configuration.fontScale,
        )
        if (signature != lastLayoutSignature || !hasLaidOutIndicator) {
            lastLayoutSignature = signature
            snapToDestination(selectedDestination)
            return
        }
        val activeAnimator = indicatorAnimator
        if (activeAnimator != null && activeAnimator.isRunning) {
            val targetEntry = selectedDestination?.let { dest -> tabEntries.firstOrNull { it.destination == dest } }
            if (targetEntry != null && targetEntry.item.width > 0 && targetEntry.item.height > 0) {
                animToBounds = boundsOf(targetEntry.item)
                val frame = NavTabLiquidMotion.evaluateFrame(
                    mode = mode,
                    from = animFromBounds,
                    to = animToBounds,
                    rawProgress = animProgress,
                    density = resources.displayMetrics.density,
                    leadEasing = leadInterpolator::getInterpolation,
                    trailEasing = trailInterpolator::getInterpolation,
                )
                updateIndicatorPath(mode, frame, animToBounds)
                invalidate()
            } else {
                snapToDestination(selectedDestination)
            }
        } else {
            snapToDestination(selectedDestination)
        }
    }

    override fun onDetachedFromWindow() {
        cancelIndicatorAnimation()
        super.onDetachedFromWindow()
    }

    private fun drawTabItem(canvas: Canvas, item: LinearLayout, includeBackground: Boolean) {
        val itemSave = canvas.save()
        canvas.translate(item.left.toFloat() + item.translationX, item.top.toFloat() + item.translationY)
        try {
            if (includeBackground) {
                item.background?.let { bg ->
                    if (bg.bounds.width() != item.width || bg.bounds.height() != item.height) {
                        bg.setBounds(0, 0, item.width, item.height)
                    }
                    bg.draw(canvas)
                }
            }
            for (index in 0 until item.childCount) {
                val child = item.getChildAt(index)
                if (child.visibility != VISIBLE) continue
                val childSave = canvas.save()
                canvas.translate(child.left.toFloat() + child.translationX, child.top.toFloat() + child.translationY)
                try {
                    child.draw(canvas)
                } finally {
                    canvas.restoreToCount(childSave)
                }
            }
        } finally {
            canvas.restoreToCount(itemSave)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!hasIndicator || liquidPath.isEmpty || tabEntries.isEmpty()) {
            super.dispatchDraw(canvas)
            return
        }
        val baseTint = unselectedTint()
        val highlightTint = chrome.selectedInk
        val drawTime = drawingTime
        try {
            // Pass 1: draw non-tab children normally and draw every tab directly (bypassing stale
            // child RenderNodes) in unselected ink with its ripple/focus background.
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                if (child.visibility != VISIBLE) continue
                val entry = entryByItem[child]
                if (entry != null) {
                    setEntryDrawOverride(entry, baseTint, active = false)
                    drawTabItem(canvas, entry.item, includeBackground = true)
                } else {
                    drawChild(canvas, child, drawTime)
                }
            }

            // Middle layer: solid flat liquid capsule occluding underlying unselected pixels.
            canvas.drawPath(liquidPath, pillPaint)

            // Pass 2: clip to liquidPath and draw intersecting tab glyphs/labels in selectedInk.
            val clipSave = canvas.save()
            try {
                canvas.clipPath(liquidPath)
                for (entry in tabEntries) {
                    val item = entry.item
                    if (item.visibility != VISIBLE) continue
                    val intersects = item.left < liveBounds.right &&
                        item.right > liveBounds.left &&
                        item.top < liveBounds.bottom &&
                        item.bottom > liveBounds.top
                    if (!intersects) continue
                    setEntryDrawOverride(entry, highlightTint, active = true)
                    drawTabItem(canvas, item, includeBackground = false)
                }
            } finally {
                canvas.restoreToCount(clipSave)
            }
        } finally {
            for (entry in tabEntries) {
                setEntryDrawOverride(entry, null, null)
            }
        }
    }

    fun render(mode: TaskNavigationMode, includeTools: Boolean, compactRailGapDp: Int? = null) {
        val visibility = activity.navigationVisibility()
        val next = RenderState(mode, includeTools, compactRailGapDp, visibility)
        if (rendered == next) return
        rendered = next
        cancelIndicatorAnimation()
        hasLaidOutIndicator = false
        hasIndicator = false
        lastLayoutSignature = null
        liquidPath.rewind()
        tabEntries.clear()
        entryByItem.clear()
        removeAllViews()
        orientation = if (mode == TaskNavigationMode.RAIL) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER
        val styledRail = productVisualStyle != null && mode == TaskNavigationMode.RAIL
        val studioRail = chrome.studio && mode == TaskNavigationMode.RAIL
        val compactStudioRail = studioRail && activity.isStudioCompactLandscape()
        val studioBottom = chrome.studio && mode == TaskNavigationMode.BOTTOM
        val shellRail = styledRail && activity is MainActivity
        val shortRail = shellRail && compactRailGapDp != null
        val railGap = HoyiUi.dp(activity, compactRailGapDp ?: if (compactStudioRail) 3 else if (studioRail) 6 else 8)
        basePadding = SystemBarInsets(
            if (compactStudioRail) HoyiUi.dp(activity, 6) else if (styledRail) HoyiUi.dp(activity, 8) else if (studioBottom) HoyiUi.dp(activity, 6) else 0,
            if (shellRail) railGap else if (styledRail) HoyiUi.dp(activity, 16) else if (studioBottom) HoyiUi.dp(activity, 4) else 0,
            if (compactStudioRail) HoyiUi.dp(activity, 6) else if (styledRail) HoyiUi.dp(activity, 8) else if (studioBottom) HoyiUi.dp(activity, 6) else 0,
            if (styledRail) railGap else if (studioBottom) HoyiUi.dp(activity, 4) else 0,
        )
        applyPadding()
        if (styledRail && !shellRail) addView(productVisualStyle!!.text("HOYI", TaskProductVisualStyle.action, "product/nav/brand").apply {
            gravity = Gravity.CENTER; minimumHeight = HoyiUi.dp(activity, 32)
        }, LayoutParams(-1, -2).apply { bottomMargin = HoyiUi.dp(activity, 16) })
        val visibleTools = visibility.visibleTools()
        val firstTool = if (includeTools) visibleTools.firstOrNull() else null
        val items = visibility.visible(includeTools)
        selectedDestination = destinationProvider()
        items.forEach { destination ->
            val brandHome = activity is MainActivity && destination == TaskDestination.BREW
            val labelId = if (brandHome) R.string.task_home_tab else label(destination)
            val accessibleLabel = if (brandHome) NavHomeWordmark.CONTENT_DESCRIPTION else activity.getString(labelId)
            if (mode == TaskNavigationMode.RAIL && destination == firstTool) {
                addView(View(activity), LayoutParams(-1, railGap))
                addView(View(activity), LayoutParams(-1, 0, 1f))
            }
            val active = selectedDestination == destination
            val tint = tintFor(active)
            val itemHeightDp = if (compactStudioRail) 48 else if (shellRail) if (shortRail) 48 else if (studioRail) 50 else 60 else if (styledRail) 64 else if (studioBottom) 48 else 48
            val glyphDp = if (compactStudioRail) 18 else if (studioRail) 22 else if (styledRail && (!shellRail || !shortRail)) 24 else 20
            val item = LinearLayout(activity).apply {
                tag = "task-nav:${destination.name}"
                orientation = if (mode == TaskNavigationMode.RAIL) HORIZONTAL else VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = HoyiUi.dp(activity, itemHeightDp)
                minimumWidth = HoyiUi.dp(activity, 48)
                if (studioRail) {
                    StudioCapsuleGeometry.applyTo(
                        this,
                        heightDp = itemHeightDp.toFloat(),
                        verticalPaddingDp = if (shortRail || compactStudioRail) 0 else 4,
                        baseTextMarginDp = if (compactStudioRail) 10f else 15f,
                        leadingIconDp = glyphDp.toFloat(),
                    )
                } else {
                    setPadding(0, HoyiUi.dp(activity, if (shortRail) 0 else 4), 0,
                        HoyiUi.dp(activity, if (shortRail) 0 else 4))
                }
                contentDescription = contentDescriptionFor(accessibleLabel)
                isSelected = active
                isEnabled = true
                isClickable = true
                isFocusable = true
                alpha = 1f
                // Shared liquid capsule in dispatchDraw owns the solid active fill; keep keyboard focus ring only (no pressed ripple ghost).
                background = chrome.navigationFocusBackground(bottomBar = studioBottom)
                setOnClickListener {
                    if (navigationLocked) {
                        lockedToast?.cancel()
                        lockedToast = Toast.makeText(activity, R.string.extraction_nav_locked_toast, Toast.LENGTH_SHORT).also { it.show() }
                    } else {
                        onDestination(destination)
                        if (destinationProvider() != selectedDestination) {
                            refreshSelection()
                        }
                    }
                }
            }
            val glyph: View = if (chrome.studio) {
                StudioNavIconView(activity, destination, tint).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            } else if (productVisualStyle != null) HomeVisualIcon(activity, when (destination) {
                TaskDestination.BREW -> "coffee"
                TaskDestination.CURVES -> "curve"
                TaskDestination.HISTORY -> "history"
                TaskDestination.BEANS -> "bean"
                TaskDestination.SCALE -> "scale"
                TaskDestination.SETTINGS -> "settings"
            }, tint, strokeDp = chrome.iconStrokeDp, solidAccents = chrome.solidIcons) else NavTabTintImageView(activity, tint).apply {
                setImageResource(icon(destination))
                drawable?.mutate()
                imageTintList = ColorStateList.valueOf(tint)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val glyphSize = HoyiUi.dp(activity, glyphDp)
            item.addView(glyph, LayoutParams(glyphSize, glyphSize))
            val labelView = NavTabLabelView(activity).apply {
                if (brandHome && mode == TaskNavigationMode.RAIL) {
                    val spec = NavHomeWordmark.railSpec(compactStudioRail)
                    isBrandRailWordmark = true
                    wordmarkBaseTint = tint
                    wordmarkBaseActive = active
                    text = buildBrandRailWordmark(spec, this)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, spec.hoyiSizeSp)
                    typeface = NavHomeWordmark.latinWordmarkTypeface(spec.hoyiWeight)
                    includeFontPadding = false
                    paint.isFakeBoldText = false
                    setLineSpacing(0f, NavHomeWordmark.RAIL_LINE_SPACING_MULTIPLIER)
                    minHeight = 0
                    maxLines = 2
                    ellipsize = null
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(tint)
                } else if (brandHome) {
                    val sizeSp = NavHomeWordmark.bottomSizeSp(studio = chrome.studio)
                    val weight = NavHomeWordmark.bottomWeight(studio = chrome.studio)
                    val lineSp = NavHomeWordmark.bottomLineHeightSp(studio = chrome.studio)
                    text = NavHomeWordmark.BOTTOM_TEXT
                    textSize = sizeSp
                    productVisualStyle?.apply(this, TaskProductVisualStyle.Type(sizeSp.toInt(), 700, lineSp))
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
                    typeface = NavHomeWordmark.latinWordmarkTypeface(weight)
                    letterSpacing = NavHomeWordmark.BOTTOM_LETTER_SPACING_EM
                    paint.isFakeBoldText = false
                    // Keep maxLines=1 without setSingleLine(true), which resets minHeight(lineSp) to 1 line
                    // and caused a 2dp height mismatch vs adjacent 50dp Classic bottom tabs.
                    maxLines = 1
                    ellipsize = null
                    gravity = Gravity.CENTER
                    setTextColor(tint)
                } else {
                    text = activity.getString(when {
                        mode == TaskNavigationMode.BOTTOM && destination == TaskDestination.SCALE -> R.string.task_scale_bottom_tab
                        studioRail && destination == TaskDestination.SCALE -> R.string.task_scale_studio_tab
                        else -> labelId
                    }); textSize = if (compactStudioRail) 14f else if (mode == TaskNavigationMode.RAIL) 16f else if (studioBottom) 11f else 14f; gravity = Gravity.CENTER
                    productVisualStyle?.apply(this, TaskProductVisualStyle.Type(
                        if (compactStudioRail) 14 else if (mode == TaskNavigationMode.RAIL) 16 else if (studioBottom) 11 else 14, 500,
                        if (compactStudioRail) 20 else if (mode == TaskNavigationMode.RAIL) 24 else if (studioBottom) 16 else 22))
                    typeface = TaskTypography.face(activity, if ((studioRail || studioBottom) && active) 700 else 500)
                    if (shellRail) {
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compactStudioRail) 14f else 16f)
                        val line = productVisualStyle!!.sp(if (compactStudioRail) 20 else 24).toInt()
                        if (android.os.Build.VERSION.SDK_INT >= 28) setLineHeight(line)
                        else setLineSpacing((line - paint.fontMetricsInt.descent + paint.fontMetricsInt.ascent)
                            .coerceAtLeast(0).toFloat(), 1f)
                        minHeight = line
                    }
                    gravity = Gravity.CENTER
                    setTextColor(tint)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            item.addView(labelView, LayoutParams(if (mode == TaskNavigationMode.RAIL) -2 else -1, -2).apply {
                if (mode == TaskNavigationMode.RAIL) marginStart = HoyiUi.dp(activity, if (compactStudioRail) 6 else 8)
            })
            val entry = TabEntry(
                destination = destination,
                item = item,
                glyph = glyph,
                label = labelView,
                accessibleLabel = accessibleLabel,
                brandHome = brandHome,
                studioStyled = studioRail || studioBottom,
            )
            tabEntries += entry
            entryByItem[item] = entry
            addView(item, if (mode == TaskNavigationMode.RAIL) LayoutParams(if (studioRail) -2 else -1, -2).apply {
                if (studioRail) gravity = Gravity.CENTER_HORIZONTAL
                if (styledRail && destination != items.first() && destination != firstTool) topMargin = railGap
            } else LayoutParams(0, -2, 1f).apply {
                if (studioBottom) {
                    marginStart = HoyiUi.dp(activity, 2)
                    marginEnd = HoyiUi.dp(activity, 2)
                }
            })
        }
    }
    companion object {
        private fun label(destination: TaskDestination) = when (destination) {
            TaskDestination.BREW -> R.string.ui_brew
            TaskDestination.CURVES -> R.string.ui_curves
            TaskDestination.HISTORY -> R.string.ui_history
            TaskDestination.BEANS -> R.string.ui_beans
            TaskDestination.SCALE -> R.string.scale_title
            TaskDestination.SETTINGS -> R.string.ui_settings
        }
        private fun icon(destination: TaskDestination) = when (destination) {
            TaskDestination.BREW -> R.drawable.nav_home
            TaskDestination.CURVES -> R.drawable.nav_curves
            TaskDestination.HISTORY -> R.drawable.nav_history
            TaskDestination.BEANS -> R.drawable.nav_beans
            TaskDestination.SCALE -> R.drawable.nav_scale
            TaskDestination.SETTINGS -> R.drawable.nav_settings
        }
        private fun open(activity: Activity, destination: TaskDestination) {
            val target = when (destination) {
                TaskDestination.BREW -> HomeActivity::class.java
                TaskDestination.CURVES -> CurveActivity::class.java
                TaskDestination.HISTORY -> HistoryActivity::class.java
                TaskDestination.BEANS -> BeanInventoryActivity::class.java
                TaskDestination.SCALE -> ScaleActivity::class.java
                TaskDestination.SETTINGS -> AppSettingsActivity::class.java
            }
            if (activity.javaClass == target || destination == TaskDestination.BREW && activity is ExtractionActivity) return
            activity.startActivity(Intent(activity, target).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        fun createToolsHost(activity: Activity, onDestination: (TaskDestination) -> Unit = { open(activity, it) }): LinearLayout = LinearLayout(activity).apply {
            tag = "task-tools-host"; visibility = GONE
            addView(TextView(activity).apply {
                tag = "task-tools-menu"; text = activity.getString(R.string.task_tools); textSize = 14f
                gravity = Gravity.CENTER; minWidth = HoyiUi.dp(activity, 48); minHeight = HoyiUi.dp(activity, 48)
                setTextColor(if (activity.isStudioStyle()) TaskProductVisualStyle(activity).ink else activity.appColor(R.color.mobile_accent)); isClickable = true; isFocusable = true
                contentDescription = text
                setOnClickListener {
                    val options = activity.navigationVisibility().visibleTools()
                    val dialog = AppDialog.choices(activity, activity.getString(R.string.task_tools),
                        options.map { activity.getString(label(it)) }) { index ->
                        options.getOrNull(index)?.let(onDestination)
                    }
                    (activity as? MainActivity)?.trackDialog(dialog)
                }
            }, LayoutParams(-2, -2))
        }
    }
}
