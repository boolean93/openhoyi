package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import kotlin.math.abs

/** Geometrically centered crisp vector chevron for non-dismissible Dynamic Island items. */
private class ExtractionIslandChevronDrawable(
    private val density: Float,
    color: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val sizePx = (10f * density).toInt()

    fun setTintColor(color: Int) {
        paint.color = color
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val halfW = minOf(bounds.width(), bounds.height()) * 0.16f
        val halfH = minOf(bounds.width(), bounds.height()) * 0.34f
        path.reset()
        path.moveTo(cx - halfW, cy - halfH)
        path.lineTo(cx + halfW, cy)
        path.lineTo(cx - halfW, cy + halfH)
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** ScrollView with an explicit vertical ceiling so stacked alerts stay above the bottom dock. */
private class BoundedIslandScrollView(
    context: Context,
    private val maxHeightPx: Int,
) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val boundedHeight = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, boundedHeight)
    }
}

/**
 * Floating "Dynamic Island" micro-capsule slotted in `chartHost`'s `liveTopMargin` center gap.
 * Adds 0px layout height above the plot and keeps >= 14dp clearance from the 9 bar curve peak.
 */
internal class ExtractionDynamicIslandView(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val compactLandscape: Boolean,
    private val portraitViewport: Boolean,
    private val onInspectAlarm: () -> Unit,
    private val onVerifyUnknownWrite: (isPreheatRecovery: Boolean) -> Unit,
    private val onConfirmDose: () -> Unit,
    private val onReconnectCoffee: () -> Unit = {},
    private val onDismissReconnectedNotice: () -> Unit = {},
    private val onConnectScale: () -> Unit = {},
    private val onDismissAdvancedScaleAlert: () -> Unit = {},
) : FrameLayout(context) {

    private val controller = ExtractionIslandController()
    private val visibilityState = ExtractionIslandVisibilityState()
    private var wallpaperPhotoActive = false
    private var lastState = ExtractionIslandController.State(emptyList(), collapsed = false, popoverOpen = false)
    private var lastRenderedKey: ExtractionIslandRenderKey? = null
    private var popover: PopupWindow? = null
    private var popoverListHost: LinearLayout? = null
    private var popoverHeaderTitle: TextView? = null
    private var swipeStartY = 0f
    private var swipeStartX = 0f
    private var swipeConsumed = false

    private val pillContainer = LinearLayout(context).apply {
        tag = "product/extraction/island-pill"
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        keepOwnBackdropTreatment()
    }

    private val dotView = View(context)

    private val pillText = TextView(context).apply {
        tag = "product/extraction/island-text"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compactLandscape) 11f else 12f)
        typeface = TaskTypography.face(context, 500)
        fontFeatureSettings = "tnum"
        setSingleLine(true)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        OpticalTextCentering.centerChildLabel(this, Gravity.CENTER_VERTICAL)
    }

    private val inlineConfirmDivider = View(context).apply {
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val inlineConfirmBtn = TextView(context).apply {
        tag = "product/extraction/island-inline-confirm"
        text = context.getString(R.string.island_dose_inline_confirm)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compactLandscape) 11f else 12f)
        typeface = TaskTypography.face(context, 700)
        setSingleLine(true)
        OpticalTextCentering.centerChildLabel(this, Gravity.CENTER, padStartPx = dp(2), padEndPx = dp(2))
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setOnClickListener {
            dismissPopover()
            if (lastState.top is ExtractionIslandQueue.Item.ScaleRequiredForAdvanced) {
                onConnectScale()
            } else {
                onConfirmDose()
            }
        }
    }

    private val moreDivider = View(context).apply {
        visibility = View.GONE
    }

    private val moreLabel = TextView(context).apply {
        tag = "product/extraction/island-more"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = TaskTypography.face(context, 700)
        fontFeatureSettings = "tnum"
        setSingleLine(true)
        maxLines = 1
        OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
        visibility = View.GONE
    }

    private val dismissBtn = TextView(context).apply {
        tag = "product/extraction/island-dismiss"
        text = "✕"
        contentDescription = context.getString(R.string.island_collapse_desc)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = TaskTypography.face(context, 500)
        setSingleLine(true)
        OpticalTextCentering.centerChildLabel(this, Gravity.CENTER, padStartPx = dp(5), padEndPx = dp(2))
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setOnClickListener {
            dismissPopover()
            if (lastState.top is ExtractionIslandQueue.Item.ReconnectedNotice) {
                onDismissReconnectedNotice()
            } else {
                applyState(controller.collapseTop())
            }
        }
    }

    private val chevronDrawable = ExtractionIslandChevronDrawable(resources.displayMetrics.density, style.ink)

    private val chevronView = ImageView(context).apply {
        setImageDrawable(chevronDrawable)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        alpha = 0.82f
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        tag = "product/extraction/island-anchor"
        visibility = View.GONE
        clipChildren = false
        clipToPadding = false
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE

        pillContainer.addView(dotView, LinearLayout.LayoutParams(dp(9), dp(9)).apply {
            marginEnd = dp(6)
        })
        pillContainer.addView(pillText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        pillContainer.addView(inlineConfirmDivider, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(13)).apply {
            marginStart = dp(7)
            marginEnd = dp(7)
        })
        pillContainer.addView(inlineConfirmBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT,
        ))
        pillContainer.addView(moreDivider, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(14)).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        })
        pillContainer.addView(moreLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT,
        ))
        pillContainer.addView(dismissBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT,
        ).apply { marginStart = dp(5) })
        pillContainer.addView(chevronView, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
            marginStart = dp(6)
        })

        pillContainer.setOnClickListener {
            if (swipeConsumed) {
                swipeConsumed = false
                return@setOnClickListener
            }
            if (lastState.collapsed) {
                applyState(controller.expandFromMini())
            } else {
                val next = controller.togglePopover()
                applyState(next)
                if (next.popoverOpen) showPopover() else dismissPopover()
            }
        }

        // Upward swipe temporarily collapses dismissible (P3/P4) single pills into mini pill.
        pillContainer.setOnTouchListener { _, event ->
            val canSwipe = lastState.moreCount == 0 && !lastState.collapsed && lastState.top?.dismissible == true
            if (!canSwipe) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeStartY = event.rawY
                    swipeStartX = event.rawX
                    swipeConsumed = false
                }
                MotionEvent.ACTION_UP -> {
                    val dy = event.rawY - swipeStartY
                    val dx = event.rawX - swipeStartX
                    if (dy < -dp(16) && abs(dy) > abs(dx)) {
                        swipeConsumed = true
                        dismissPopover()
                        if (lastState.top is ExtractionIslandQueue.Item.ReconnectedNotice) {
                            onDismissReconnectedNotice()
                        } else {
                            applyState(controller.collapseTop())
                        }
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }

        addView(
            pillContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, dp(if (compactLandscape) 26 else 30), Gravity.CENTER_HORIZONTAL),
        )
        setPadding(dp(12), 0, dp(12), 0)

        (context.applicationContext as? MobileApplication)?.pageBackgrounds?.let { bg ->
            observeActiveWallpaper(bg) { photo ->
                if (wallpaperPhotoActive != photo) {
                    wallpaperPhotoActive = photo
                    applyState(lastState)
                }
            }
        }
    }

    fun present(facts: ExtractionIslandQueue.Facts) {
        val items = ExtractionIslandQueue.build(facts)
        val state = controller.update(items)
        applyState(state)
    }

    fun dismissPopover() {
        val active = popover ?: return
        popover = null
        popoverListHost = null
        popoverHeaderTitle = null
        active.setOnDismissListener(null)
        if (active.isShowing) active.dismiss()
        if (lastState.popoverOpen) {
            lastState = controller.closePopover()
        }
    }

    fun resetState() {
        dismissPopover()
        controller.reset()
        applyState(
            ExtractionIslandController.State(emptyList(), collapsed = false, popoverOpen = false),
            immediateHide = true,
        )
    }

    private fun currentViewport(): ExtractionIslandQueue.Viewport = when {
        compactLandscape -> ExtractionIslandQueue.Viewport.COMPACT_LANDSCAPE
        portraitViewport -> ExtractionIslandQueue.Viewport.PHONE_PORTRAIT
        else -> ExtractionIslandQueue.Viewport.TABLET
    }

    private fun applyState(
        state: ExtractionIslandController.State,
        immediateHide: Boolean = false,
    ) {
        lastState = state

        if (!state.visible) {
            lastRenderedKey = null
            dismissPopover()
            when (val action = visibilityState.transition(shouldBeVisible = false, immediateHide = immediateHide)) {
                is ExtractionIslandVisibilityState.Action.FadeOut -> {
                    animate().withEndAction(null).setListener(null).cancel()
                    val token = action.token
                    animate().alpha(0f).setDuration(140L).withEndAction {
                        if (visibilityState.onFadeOutEnd(token)) {
                            visibility = View.GONE
                            alpha = 1f
                        }
                    }.start()
                }
                is ExtractionIslandVisibilityState.Action.SnapGone -> {
                    animate().withEndAction(null).setListener(null).cancel()
                    if (visibility != View.GONE) visibility = View.GONE
                    if (alpha != 1f) alpha = 1f
                }
                ExtractionIslandVisibilityState.Action.None -> {
                    if (visibilityState.phase == ExtractionIslandVisibilityState.Phase.HIDDEN) {
                        if (visibility != View.GONE) visibility = View.GONE
                        if (alpha != 1f) alpha = 1f
                    }
                }
                is ExtractionIslandVisibilityState.Action.FadeIn -> Unit
            }
            return
        }

        val top = requireNotNull(state.top)
        val config = context.resources.configuration
        val dark = (config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val parentW = (parent as? View)?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val renderKey = ExtractionIslandRenderKey(
            state = state,
            dark = dark,
            studio = style.studio,
            wallpaperPhotoActive = wallpaperPhotoActive,
            compactLandscape = compactLandscape,
            portraitViewport = portraitViewport,
            parentWidthPx = parentW,
            fontScale = config.fontScale,
            localeTag = config.locales[0]?.toLanguageTag().orEmpty(),
            selectedColor = style.selected,
        )
        if (renderKey == lastRenderedKey && visibilityState.phase == ExtractionIslandVisibilityState.Phase.SHOWN) {
            if (visibility != View.VISIBLE) visibility = View.VISIBLE
            if (alpha < 1f) alpha = 1f
            if (popover?.isShowing == true && !state.popoverOpen) dismissPopover()
            return
        }
        lastRenderedKey = renderKey
        val palette = ExtractionIslandColors.resolve(top.tone, style.studio, dark, wallpaperPhotoActive)
        val vp = currentViewport()

        val pillHeightDp = when {
            state.collapsed -> 24
            compactLandscape -> if (top is ExtractionIslandQueue.Item.ScaleRequiredForAdvanced) 28 else 26
            top is ExtractionIslandQueue.Item.ScaleRequiredForAdvanced -> 32
            else -> 30
        }
        val lp = pillContainer.layoutParams as LayoutParams
        val targetH = dp(pillHeightDp)
        if (lp.height != targetH) {
            lp.height = targetH
            pillContainer.layoutParams = lp
        }
        val hPad = dp(when {
            state.collapsed -> 10
            compactLandscape -> 9
            else -> 11
        })
        pillContainer.setPadding(hPad, 0, hPad, 0)

        val pillRadius = dp(999).toFloat()
        val strokePx = dp(1).coerceAtLeast(1)
        val bgShape = GradientDrawable().apply {
            setColor(palette.fill)
            cornerRadius = pillRadius
            setStroke(strokePx, palette.border)
        }
        val rippleMask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = pillRadius
        }
        pillContainer.background = RippleDrawable(ColorStateList.valueOf(style.selected), bgShape, rippleMask)
        pillContainer.elevation = dp(4).toFloat()

        // Semantic dot with subtle halo (converged ~6-7dp solid core)
        val halo = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.dotHalo)
        }
        val core = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.dot)
        }
        dotView.background = LayerDrawable(arrayOf(halo, core)).apply {
            val inset = dp(1).coerceAtLeast(1)
            setLayerInset(1, inset, inset, inset, inset)
        }

        val displayText = if (state.collapsed) {
            miniCopy(top)
        } else {
            pillCopy(top, vp)
        }
        pillText.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (state.collapsed || compactLandscape) 11f else 12f)
        OpticalTextCentering.centerChildLabel(pillText, Gravity.CENTER_VERTICAL)
        pillText.setTextColor(palette.ink)
        if (pillText.text.toString() != displayText) {
            pillText.text = displayText
        }

        // Inline quick action (P3 UnconfirmedDose confirm, or Advanced unconnected-scale "Connect ›").
        val showInlineAction = state.showInlineConfirm || state.showInlineConnectScale
        if (showInlineAction) {
            inlineConfirmDivider.visibility = View.VISIBLE
            inlineConfirmDivider.setBackgroundColor(ColorUtils.setAlphaComponent(palette.ink, 68))
            inlineConfirmBtn.visibility = View.VISIBLE
            inlineConfirmBtn.text = context.getString(
                if (state.showInlineConnectScale) R.string.island_advanced_scale_inline_connect
                else R.string.island_dose_inline_confirm,
            )
            inlineConfirmBtn.setTextColor(palette.ink)
            inlineConfirmBtn.background = RippleDrawable(
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(palette.ink, 36)),
                null,
                GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(6).toFloat() },
            )
        } else {
            inlineConfirmDivider.visibility = View.GONE
            inlineConfirmBtn.visibility = View.GONE
        }

        // Trailing indicator: +N ▾ | ✕ | vector chevron (hidden when inline quick action already provides ›)
        if (state.collapsed) {
            moreDivider.visibility = View.GONE
            moreLabel.visibility = View.GONE
            dismissBtn.visibility = View.GONE
            chevronView.visibility = View.GONE
        } else if (state.moreCount > 0) {
            moreDivider.visibility = View.VISIBLE
            moreDivider.setBackgroundColor(ColorUtils.setAlphaComponent(palette.ink, 72))
            moreLabel.visibility = View.VISIBLE
            moreLabel.setTextColor(palette.ink)
            moreLabel.text = "+${state.moreCount} ▾"
            moreLabel.contentDescription = context.getString(R.string.island_more_desc, state.moreCount)
            dismissBtn.visibility = View.GONE
            chevronView.visibility = View.GONE
        } else if (state.showInlineConnectScale) {
            moreDivider.visibility = View.GONE
            moreLabel.visibility = View.GONE
            dismissBtn.visibility = View.GONE
            chevronView.visibility = View.GONE
        } else if (top.dismissible) {
            moreDivider.visibility = View.GONE
            moreLabel.visibility = View.GONE
            dismissBtn.visibility = View.VISIBLE
            dismissBtn.setTextColor(ColorUtils.setAlphaComponent(palette.ink, 175))
            chevronView.visibility = View.GONE
        } else {
            moreDivider.visibility = View.GONE
            moreLabel.visibility = View.GONE
            dismissBtn.visibility = View.GONE
            chevronView.visibility = View.VISIBLE
            chevronDrawable.setTintColor(palette.ink)
        }

        pillContainer.contentDescription = buildString {
            append(displayText)
            if (state.collapsed) {
                append(" · ")
                append(context.getString(R.string.island_expand_desc))
            } else if (state.moreCount > 0) {
                append(" · ")
                append(context.getString(R.string.island_more_desc, state.moreCount))
            }
        }

        // Respect max width so Y-axis labels on both edges stay clear
        val maxPillW = minOf((parentW * 0.84f).toInt(), dp(520)).coerceAtLeast(dp(140))
        pillText.maxWidth = (maxPillW - dp(80)).coerceAtLeast(dp(80))

        when (val action = visibilityState.transition(shouldBeVisible = true)) {
            is ExtractionIslandVisibilityState.Action.FadeIn -> {
                animate().withEndAction(null).setListener(null).cancel()
                if (action.resetAlphaToZero) {
                    alpha = 0f
                }
                visibility = View.VISIBLE
                val token = action.token
                animate().alpha(1f).setDuration(160L).withEndAction {
                    if (visibilityState.onFadeInEnd(token)) {
                        visibility = View.VISIBLE
                        alpha = 1f
                    }
                }.start()
            }
            ExtractionIslandVisibilityState.Action.None -> {
                if (visibilityState.phase == ExtractionIslandVisibilityState.Phase.SHOWN) {
                    if (visibility != View.VISIBLE) visibility = View.VISIBLE
                    if (alpha < 1f) alpha = 1f
                }
            }
            is ExtractionIslandVisibilityState.Action.FadeOut,
            is ExtractionIslandVisibilityState.Action.SnapGone -> Unit
        }

        if (popover?.isShowing == true) {
            if (state.popoverOpen) rebuildPopoverRows() else dismissPopover()
        }
    }

    private fun pillCopy(item: ExtractionIslandQueue.Item, vp: ExtractionIslandQueue.Viewport): String = when (item) {
        is ExtractionIslandQueue.Item.CriticalAlarm -> when (vp) {
            ExtractionIslandQueue.Viewport.TABLET -> if (item.code.isNotBlank() && !item.shortLabel.contains(item.code)) {
                context.getString(R.string.island_alarm_tablet, item.shortLabel, item.code)
            } else {
                context.getString(R.string.island_alarm_tablet_generic, item.shortLabel)
            }
            ExtractionIslandQueue.Viewport.PHONE_PORTRAIT -> if (item.isWaterTankEmpty) {
                context.getString(R.string.island_alarm_phone_water)
            } else {
                context.getString(R.string.island_alarm_phone, item.shortLabel)
            }
            ExtractionIslandQueue.Viewport.COMPACT_LANDSCAPE ->
                context.getString(R.string.island_alarm_compact, item.shortLabel)
        }
        ExtractionIslandQueue.Item.ControlUnresponsive -> when (vp) {
            ExtractionIslandQueue.Viewport.TABLET ->
                context.getString(R.string.island_downlink_unresponsive_tablet)
            ExtractionIslandQueue.Viewport.PHONE_PORTRAIT,
            ExtractionIslandQueue.Viewport.COMPACT_LANDSCAPE ->
                context.getString(R.string.island_downlink_unresponsive_narrow)
        }
        ExtractionIslandQueue.Item.StartUnresponsive ->
            context.getString(R.string.island_start_unresponsive_pill)
        is ExtractionIslandQueue.Item.UnknownWrite -> {
            val isPreheat = item.kind == ExtractionIslandQueue.UnknownWriteKind.PREHEAT || item.isPreheatRecovery
            when (vp) {
                ExtractionIslandQueue.Viewport.TABLET -> context.getString(
                    if (isPreheat) R.string.island_unknown_preheat_tablet
                    else R.string.island_unknown_generic_tablet,
                )
                ExtractionIslandQueue.Viewport.PHONE_PORTRAIT -> context.getString(
                    if (isPreheat) R.string.island_unknown_preheat_phone
                    else R.string.island_unknown_phone,
                )
                ExtractionIslandQueue.Viewport.COMPACT_LANDSCAPE -> context.getString(
                    if (isPreheat) R.string.island_unknown_preheat_compact
                    else R.string.island_unknown_compact,
                )
            }
        }
        is ExtractionIslandQueue.Item.UnconfirmedDose -> when (vp) {
            ExtractionIslandQueue.Viewport.TABLET -> context.getString(R.string.island_dose_tablet, item.beanName, item.formattedGrams)
            ExtractionIslandQueue.Viewport.PHONE_PORTRAIT -> context.getString(R.string.island_dose_phone, item.formattedGrams)
            ExtractionIslandQueue.Viewport.COMPACT_LANDSCAPE -> context.getString(R.string.island_dose_compact, item.formattedGrams)
        }
        is ExtractionIslandQueue.Item.CoolingGuide -> when (vp) {
            ExtractionIslandQueue.Viewport.TABLET ->
                context.getString(R.string.island_cooling_tablet, item.formattedCurrentC, item.targetTempC)
            ExtractionIslandQueue.Viewport.PHONE_PORTRAIT ->
                context.getString(R.string.island_cooling_phone, item.formattedCurrentC, item.targetTempC)
            ExtractionIslandQueue.Viewport.COMPACT_LANDSCAPE ->
                context.getString(R.string.island_cooling_compact, item.formattedCurrentC, item.targetTempC)
        }
        ExtractionIslandQueue.Item.ReconnectedNotice ->
            context.getString(R.string.island_downlink_reconnected_pill)
        ExtractionIslandQueue.Item.AdvancedScaleDisconnected ->
            context.getString(R.string.island_advanced_scale_disconnected_pill)
        ExtractionIslandQueue.Item.ScaleRequiredForAdvanced ->
            context.getString(
                if (portraitViewport) R.string.island_advanced_scale_required_pill_short
                else R.string.island_advanced_scale_required_pill,
            )
    }

    private fun miniCopy(item: ExtractionIslandQueue.Item): String = when (item) {
        is ExtractionIslandQueue.Item.UnconfirmedDose -> context.getString(R.string.island_dose_mini, item.formattedGrams)
        is ExtractionIslandQueue.Item.CoolingGuide -> context.getString(R.string.island_cooling_mini, item.formattedCurrentC)
        is ExtractionIslandQueue.Item.CriticalAlarm -> item.shortLabel
        ExtractionIslandQueue.Item.ControlUnresponsive -> context.getString(R.string.island_downlink_unresponsive_narrow)
        ExtractionIslandQueue.Item.StartUnresponsive -> context.getString(R.string.island_start_unresponsive_pill)
        is ExtractionIslandQueue.Item.UnknownWrite -> context.getString(
            if (item.kind == ExtractionIslandQueue.UnknownWriteKind.PREHEAT || item.isPreheatRecovery) {
                R.string.island_unknown_preheat_compact
            } else {
                R.string.island_unknown_compact
            },
        )
        ExtractionIslandQueue.Item.ReconnectedNotice -> context.getString(R.string.island_downlink_reconnected_pill)
        ExtractionIslandQueue.Item.AdvancedScaleDisconnected -> context.getString(R.string.island_advanced_scale_disconnected_pill)
        ExtractionIslandQueue.Item.ScaleRequiredForAdvanced -> context.getString(
            if (portraitViewport) R.string.island_advanced_scale_required_pill_short
            else R.string.island_advanced_scale_required_pill,
        )
    }

    private fun showPopover() {
        if (!isAttachedToWindow || windowToken == null || !lastState.visible) return
        dismissPopover()

        val dark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val topTone = lastState.top?.tone ?: ExtractionIslandQueue.Tone.COOL
        val topPalette = ExtractionIslandColors.resolve(topTone, style.studio, dark, wallpaperPhotoActive)

        val rootCard = LinearLayout(context).apply {
            tag = "product/extraction/island-popover"
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(topPalette.popoverFill)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
            elevation = dp(12).toFloat()
            keepOwnBackdropTreatment()
        }

        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(5))
        }
        val headTitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(context, 550)
            includeFontPadding = false
            setTextColor(style.muted)
        }
        val closeBtn = TextView(context).apply {
            tag = "product/extraction/island-popover-close"
            text = context.getString(R.string.island_pop_close)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(context, 500)
            includeFontPadding = false
            setTextColor(style.muted)
            setPadding(dp(10), dp(4), 0, dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissPopover() }
        }
        headRow.addView(headTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        headRow.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        rootCard.addView(headRow, LinearLayout.LayoutParams(-1, -2))
        rootCard.addView(
            View(context).apply { setBackgroundColor(ColorUtils.setAlphaComponent(style.border, 165)) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)),
        )

        val listHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val parentView = parent as? View
        val parentW = parentView?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val parentH = parentView?.height?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val anchorBottom = bottom.takeIf { it > 0 } ?: (top + pillContainer.height)
        val maxListHeight = ExtractionIslandPopoverPolicy.maxScrollListHeightPx(
            parentHeightPx = parentH,
            anchorBottomPx = anchorBottom,
            density = resources.displayMetrics.density,
        )
        val scroll = BoundedIslandScrollView(context, maxListHeight).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listHost, LayoutParams(-1, -2))
        }
        rootCard.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        popoverHeaderTitle = headTitle
        popoverListHost = listHost
        rebuildPopoverRows()

        val popWidth = ExtractionIslandPopoverPolicy.popoverWidthPx(parentW, resources.displayMetrics.density)
        val popup = PopupWindow(rootCard, popWidth, LinearLayout.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(12).toFloat()
            setOnDismissListener {
                if (popover === this) {
                    popover = null
                    popoverListHost = null
                    popoverHeaderTitle = null
                    lastState = controller.closePopover()
                }
            }
        }
        popover = popup
        val xOff = (pillContainer.width - popWidth) / 2
        popup.showAsDropDown(pillContainer, xOff, dp(5))
    }

    private fun rebuildPopoverRows() {
        val listHost = popoverListHost ?: return
        val items = lastState.items
        popoverHeaderTitle?.text = context.getString(R.string.island_pop_header, items.size)
        listHost.removeAllViews()
        val dark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val dividerColor = ColorUtils.setAlphaComponent(style.border, 145)
        val btnRadius = dp(if (style.studio) 999 else 8).toFloat()
        val strokePx = dp(1).coerceAtLeast(1)

        items.forEachIndexed { index, item ->
            if (index > 0) {
                listHost.addView(
                    View(context).apply { setBackgroundColor(dividerColor) },
                    LinearLayout.LayoutParams(-1, strokePx),
                )
            }
            val palette = ExtractionIslandColors.resolve(item.tone, style.studio, dark, wallpaperPhotoActive)
            val row = LinearLayout(context).apply {
                tag = "product/extraction/island-row-${item.id}"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            val rowDot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.dot)
                }
            }
            val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val titleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = TaskTypography.face(context, 550)
                includeFontPadding = false
                setTextColor(palette.ink)
                fontFeatureSettings = "tnum"
                maxLines = ExtractionIslandPopoverPolicy.TITLE_MAX_LINES
                ellipsize = TextUtils.TruncateAt.END
            }
            val descView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = TaskTypography.face(context, 400)
                includeFontPadding = false
                setLineSpacing(dp(2).toFloat(), 1.0f)
                setTextColor(style.muted)
                fontFeatureSettings = "tnum"
                maxLines = ExtractionIslandPopoverPolicy.DESC_MAX_LINES
                ellipsize = if (ExtractionIslandPopoverPolicy.DESC_ELLIPSIZE_ENABLED) TextUtils.TruncateAt.END else null
            }
            val actionBtn = TextView(context).apply {
                tag = "product/extraction/island-action-${item.id}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = TaskTypography.face(context, 550)
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(palette.ink)
                minWidth = dp(48)
                minimumWidth = dp(48)
                minHeight = dp(32)
                minimumHeight = dp(32)
                isClickable = true
                isFocusable = true
                setPadding(dp(10), dp(4), dp(10), dp(4))
                val outline = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = btnRadius
                    setStroke(strokePx, palette.border)
                }
                val mask = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = btnRadius
                }
                background = RippleDrawable(ColorStateList.valueOf(style.selected), outline, mask)
            }

            when (item) {
                is ExtractionIslandQueue.Item.CriticalAlarm -> {
                    titleView.text = context.getString(R.string.island_alarm_pop_title, item.shortLabel)
                    descView.text = item.detail.ifBlank { item.shortLabel }
                    actionBtn.text = context.getString(R.string.island_alarm_pop_action)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onInspectAlarm()
                    }
                }
                ExtractionIslandQueue.Item.ControlUnresponsive -> {
                    titleView.text = context.getString(R.string.island_downlink_unresponsive_pop_title)
                    descView.text = context.getString(R.string.island_downlink_unresponsive_pop_desc)
                    actionBtn.text = context.getString(R.string.island_downlink_action_reconnect)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onReconnectCoffee()
                    }
                }
                ExtractionIslandQueue.Item.StartUnresponsive -> {
                    titleView.text = context.getString(R.string.island_start_unresponsive_pop_title)
                    descView.text = context.getString(R.string.island_start_unresponsive_pop_desc)
                    actionBtn.text = context.getString(R.string.island_downlink_action_reconnect)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onReconnectCoffee()
                    }
                }
                is ExtractionIslandQueue.Item.UnknownWrite -> {
                    val titleRes = when (item.kind) {
                        ExtractionIslandQueue.UnknownWriteKind.PREHEAT -> R.string.island_unknown_pop_title_preheat
                        ExtractionIslandQueue.UnknownWriteKind.SLEEP -> R.string.island_unknown_pop_title_sleep
                        ExtractionIslandQueue.UnknownWriteKind.SETTING -> R.string.island_unknown_pop_title_setting
                        ExtractionIslandQueue.UnknownWriteKind.GENERIC -> R.string.island_unknown_pop_title
                    }
                    val fallbackDescRes = when (item.kind) {
                        ExtractionIslandQueue.UnknownWriteKind.PREHEAT -> R.string.island_unknown_pop_desc_preheat
                        ExtractionIslandQueue.UnknownWriteKind.SLEEP -> R.string.island_unknown_pop_desc_sleep
                        ExtractionIslandQueue.UnknownWriteKind.SETTING -> R.string.island_unknown_pop_desc_setting
                        ExtractionIslandQueue.UnknownWriteKind.GENERIC -> R.string.island_unknown_pop_desc
                    }
                    titleView.text = context.getString(titleRes)
                    descView.text = item.detail.ifBlank { context.getString(fallbackDescRes) }
                    actionBtn.text = context.getString(R.string.island_unknown_pop_action)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onVerifyUnknownWrite(item.isPreheatRecovery)
                    }
                }
                is ExtractionIslandQueue.Item.UnconfirmedDose -> {
                    titleView.text = context.getString(R.string.island_dose_pop_title, item.beanName, item.formattedGrams)
                    descView.text = context.getString(R.string.island_dose_pop_desc)
                    actionBtn.text = context.getString(R.string.island_dose_pop_action, item.formattedGrams)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onConfirmDose()
                    }
                }
                is ExtractionIslandQueue.Item.CoolingGuide -> {
                    titleView.text = context.getString(R.string.island_cooling_pop_title)
                    descView.text = context.getString(R.string.island_cooling_pop_desc, item.formattedCurrentC, item.targetTempC)
                    actionBtn.text = context.getString(R.string.island_cooling_pop_action)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        applyState(controller.collapseTop())
                    }
                }
                ExtractionIslandQueue.Item.ReconnectedNotice -> {
                    titleView.text = context.getString(R.string.island_downlink_reconnected_pop_title)
                    descView.text = context.getString(R.string.island_downlink_reconnected_pop_desc)
                    actionBtn.text = context.getString(R.string.island_downlink_reconnected_pop_action)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onDismissReconnectedNotice()
                    }
                }
                ExtractionIslandQueue.Item.AdvancedScaleDisconnected -> {
                    titleView.text = context.getString(R.string.island_advanced_scale_disconnected_pop_title)
                    descView.text = context.getString(R.string.island_advanced_scale_disconnected_pop_desc)
                    actionBtn.text = context.getString(R.string.island_advanced_scale_reconnect_action)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onDismissAdvancedScaleAlert()
                        onConnectScale()
                    }
                }
                ExtractionIslandQueue.Item.ScaleRequiredForAdvanced -> {
                    titleView.text = context.getString(R.string.island_advanced_scale_required_pop_title)
                    descView.text = context.getString(R.string.island_advanced_scale_required_pop_desc)
                    actionBtn.text = context.getString(R.string.island_advanced_scale_connect_action)
                    actionBtn.setOnClickListener {
                        dismissPopover()
                        onConnectScale()
                    }
                }
            }

            textCol.addView(titleView, LinearLayout.LayoutParams(-1, -2))
            textCol.addView(descView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            row.addView(rowDot, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                marginEnd = dp(8)
            })
            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            row.addView(actionBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            listHost.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
    }

    override fun onDetachedFromWindow() {
        lastRenderedKey = null
        animate().withEndAction(null).setListener(null).cancel()
        visibilityState.onDetached()
        if (visibilityState.phase == ExtractionIslandVisibilityState.Phase.HIDDEN) {
            visibility = View.GONE
            alpha = 1f
        } else {
            visibility = View.VISIBLE
            alpha = 1f
        }
        dismissPopover()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}
