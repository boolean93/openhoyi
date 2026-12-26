package io.openhoyi.mobile

import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.ScaleSelectionPolicy
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker

/** Read-only device facts sit beside separate gated shell actions. */
internal class TaskShellStatusView(
    private val host: MainActivity,
    onSleep: () -> Unit,
    onScale: () -> Unit,
    onReconnectScale: () -> Unit,
    onDisconnectScale: () -> Unit,
    onReconnectCoffee: () -> Unit = {},
    onSleepReconnect: () -> Unit = {},
) : LinearLayout(host) {
    private val style = TaskProductVisualStyle(host)
    private val chrome = TaskShellVisualStyle(host)
    private var mode: TaskNavigationMode? = null
    private var compactRailMode: Boolean = false
    private var quickDeviceDialog: AlertDialog? = null
    private var quickDialogPreheatPanel: LinearLayout? = null
    private var quickDialogPreheatTitle: TextView? = null
    private var quickDialogPreheatSub: TextView? = null
    private var quickDialogGoBtn: Button? = null
    private var quickDialogCancelBtn: Button? = null
    private var basePadding = SystemBarInsets.ZERO
    private var systemBarInsets = SystemBarInsets.ZERO
    private val uiHandler = Handler(Looper.getMainLooper())
    private val navTwoStepCancel = TwoStepCancelController()
    private val quickDialogTwoStepCancel = TwoStepCancelController()
    private var lastOwner: MobileService? = null
    private var lastPreheatPhase = StudioPreheatNavPresentation.Phase.IDLE
    private var currentPreheatSnapshot = StudioPreheatNavPresentation.Snapshot(StudioPreheatNavPresentation.Phase.IDLE)
    private var appliedCoffeeCardPreheatKey: String? = null
    private var appliedCompactPreheatKey: String? = null
    private val resetNavArmTask = Runnable { present(lastOwner) }
    private val resetQuickArmTask = Runnable { updateQuickDialogPreheatUi() }

    fun setSystemBarInsets(insets: SystemBarInsets) {
        if (systemBarInsets == insets) return
        systemBarInsets = insets
        applyPadding()
    }

    private fun applyPadding() {
        val extra = if (mode == TaskNavigationMode.BOTTOM) systemBarInsets else SystemBarInsets.ZERO
        val left = basePadding.left + extra.left
        val top = basePadding.top + extra.top
        val right = basePadding.right + extra.right
        val bottom = basePadding.bottom + extra.bottom
        if (paddingLeft != left || paddingTop != top || paddingRight != right || paddingBottom != bottom) {
            setPadding(left, top, right, bottom)
        }
    }
    private val divider = View(host).apply { tag = "task-shell-divider"; setBackgroundColor(style.border) }
    private var wallpaperPhotoActive = false
    private fun secondaryStatusColor(): Int =
        if (wallpaperPhotoActive && !HoyiUi.dark(host)) 0xff455451.toInt() else chrome.muted
    private fun statusText(id: String, ink: Boolean = false) = TextView(host).apply {
        tag = id
        style.apply(this, TaskProductVisualStyle.Type(14, if (ink) 500 else 400, 20), !ink)
        setTextColor(if (ink) chrome.ink else secondaryStatusColor())
        gravity = Gravity.CENTER; setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
    }
    private fun group(id: String) = LinearLayout(host).apply {
        tag = id; orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, style.dp(4), 0, style.dp(4))
        background = chrome.cardBackground()
        tintPanelForWallpaper((host.application as MobileApplication).pageBackgrounds,
            chrome.cardBackground(withWallpaper = true))
    }
    private val coffeeGroup = group("task-shell-coffee-group")
    private val scaleGroup = group("task-shell-scale-group")
    private val coffeeName = statusText("task-shell-coffee-name", true).apply { text = host.getString(R.string.home_coffee) }
    private val coffeeStatus = statusText("task-shell-coffee-status")
    private val scaleName = statusText("task-shell-scale-name", true).apply { text = host.getString(R.string.home_scale) }
    private val scaleStatus = statusText("task-shell-scale")
    private fun facts(id: String, name: TextView, status: TextView) = LinearLayout(host).apply {
        tag = id; orientation = VERTICAL; gravity = Gravity.CENTER
        minimumHeight = style.dp(48)
        isClickable = true; isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        background = RippleDrawable(ColorStateList.valueOf(style.border), null,
            style.shape(android.graphics.Color.WHITE, radius = 8))
        name.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        status.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(name, LayoutParams(-1, -2)); addView(status, LayoutParams(-1, -2))
        setOnClickListener {
            dismissQuickDeviceDialog()
            if (id == "task-shell-coffee-facts" && currentPreheatSnapshot.active && !host.isExtractionVisible) {
                host.showExtraction()
            } else {
                host.openSettingsSection("devices")
            }
        }
    }
    private val coffeeFacts = facts("task-shell-coffee-facts", coffeeName, coffeeStatus)
    private val scaleFacts = facts("task-shell-scale-facts", scaleName, scaleStatus)
    private val hiddenDetailHolder = LinearLayout(host).apply {
        orientation = VERTICAL
        visibility = GONE
    }
    private fun compactStatusText(id: String, ink: Boolean = false) = TextView(host).apply {
        tag = id
        style.apply(this, TaskProductVisualStyle.Type(11, if (ink) 500 else 400, 13), !ink)
        setTextColor(if (ink) chrome.ink else secondaryStatusColor())
        gravity = Gravity.CENTER
        setSingleLine(false)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val compactCoffeeName = compactStatusText("task-shell-compact-coffee-name", ink = true).apply {
        text = host.getString(R.string.home_coffee)
    }
    private val compactCoffeeStatus = compactStatusText("task-shell-compact-coffee-status")
    private val compactScaleName = compactStatusText("task-shell-compact-scale-name", ink = true).apply {
        text = host.getString(R.string.home_scale)
    }
    private val compactScaleStatus = compactStatusText("task-shell-compact-scale-status")
    private val compactSummaryDivider = View(host).apply {
        setBackgroundColor(style.border)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val compactSummaryCard = LinearLayout(host).apply {
        tag = "task-shell-compact-summary"
        orientation = VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = style.dp(48)
        setPadding(style.dp(6), style.dp(4), style.dp(6), style.dp(4))
        background = chrome.cardBackground()
        tintPanelForWallpaper((host.application as MobileApplication).pageBackgrounds,
            chrome.cardBackground(withWallpaper = true))
        foreground = RippleDrawable(
            ColorStateList.valueOf(style.border),
            null,
            style.shape(android.graphics.Color.WHITE, radius = if (chrome.studio) 14 else 10),
        )
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        tooltipText = host.getString(R.string.home_device_connection)
        addView(compactCoffeeName, LayoutParams(-1, -2))
        addView(compactCoffeeStatus, LayoutParams(-1, -2))
        addView(compactSummaryDivider, LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply {
            topMargin = style.dp(2)
            bottomMargin = style.dp(2)
            marginStart = style.dp(2)
            marginEnd = style.dp(2)
        })
        addView(compactScaleName, LayoutParams(-1, -2))
        addView(compactScaleStatus, LayoutParams(-1, -2))
        setOnClickListener { showQuickDeviceDialog() }
    }
    private fun action(id: String, click: () -> Unit) = Button(host).apply {
        tag = id; style.button(this); setOnClickListener { click() }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        val line = style.sp(20).toInt()
        if (android.os.Build.VERSION.SDK_INT >= 28) setLineHeight(line)
        else setLineSpacing((line - paint.fontMetricsInt.descent + paint.fontMetricsInt.ascent)
            .coerceAtLeast(0).toFloat(), 1f)
        isSingleLine = false; maxLines = Int.MAX_VALUE; ellipsize = null
        gravity = Gravity.CENTER; minHeight = style.dp(48); minimumHeight = style.dp(48)
        chrome.action(this)
        setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
    }
    private val coffeeHint=statusText("task-shell-coffee-hint")
    private val coffeeRetry=action("task-shell-coffee-retry",onReconnectCoffee)
    private var retryAfterSleep = false
    private val sleep = action("task-shell-sleep") {
        if (currentPreheatSnapshot.active) {
            handleNavCancelTap()
        } else if (retryAfterSleep) {
            onSleepReconnect()
        } else {
            onSleep()
        }
    }.apply {
        setSingleLine(true);maxLines=1
    }
    private val reconnect = action("task-shell-scale-reconnect") {
        if (host.currentService?.snapshot?.scaleState == DeviceState.UNSUPPORTED) {
            dismissQuickDeviceDialog()
            onScale()
        } else onReconnectScale()
    }
    private val disconnect = action("task-shell-scale-disconnect", onDisconnectScale)
    private var coffeeRetryIcon = ""
    private var sleepIcon = ""
    private var reconnectIcon = ""
    private var disconnectIcon = ""
    private data class ScaleStatusRender(
        val label: String,
        val batteryState: TaskShellScaleBattery.State,
    )
    private data class ScaleStatusRenderKey(
        val label: String,
        val batteryState: TaskShellScaleBattery.State,
        val compactIcon: Boolean,
        val textColor: Int,
        val iconColor: Int,
    )
    private var lastScaleStatusRender: ScaleStatusRender? = null
    private var renderedScaleStatusKey: ScaleStatusRenderKey? = null

    init {
        tag = "task-shell-status"
        setBackgroundColor(chrome.surface)
        // Same crop and surface strength as the navigation rail and bottom navigation.
        host.installPageBackdrop(this, chrome.surface, navigation = true)
        observeActiveWallpaper((host.application as MobileApplication).pageBackgrounds) { photo ->
            wallpaperPhotoActive = photo
            appliedCoffeeCardPreheatKey = null
            appliedCompactPreheatKey = null
            val secondary = secondaryStatusColor()
            coffeeStatus.setTextColor(secondary)
            compactCoffeeStatus.setTextColor(secondary)
            coffeeHint.setTextColor(secondary)
            lastScaleStatusRender?.let(::applyScaleStatus) ?: run {
                scaleStatus.setTextColor(secondary)
                compactScaleStatus.setTextColor(secondary)
            }
            if (currentPreheatSnapshot.active) present(lastOwner)
        }
        coffeeGroup.addView(coffeeFacts, LayoutParams(-1, -2))
        coffeeFacts.addView(coffeeHint,LayoutParams(-1,-2))
        coffeeGroup.addView(coffeeRetry,actionParams())
        coffeeGroup.addView(sleep, actionParams())
        scaleGroup.addView(scaleFacts, LayoutParams(-1, -2))
        scaleGroup.addView(reconnect, actionParams())
        scaleGroup.addView(disconnect, actionParams())
        renderMode(TaskNavigationMode.BOTTOM)
        present(null)
    }

    private fun actionParams() = LayoutParams(-1, -2).apply {
        marginStart = style.dp(4); marginEnd = style.dp(4); topMargin = style.dp(4)
    }

    /** Crisp horizontal rounded micro-battery replacing the connected green dot with +0dp extra height. */
    private inner class ScaleBatterySpan(
        private val view: TextView,
        percent: Int,
        compact: Boolean,
        color: Int,
    ) : ReplacementSpan() {
        private val density = host.resources.displayMetrics.density
        private val geometry = TaskShellScaleBattery.geometry(percent, compact)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = geometry.strokeWidthDp * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = geometry.capStrokeWidthDp * density
            strokeCap = Paint.Cap.ROUND
        }
        private val rect = android.graphics.RectF()

        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int = kotlin.math.ceil((geometry.totalWidthDp + geometry.gapAfterDp) * density).toInt()

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) {
            val metrics = paint.fontMetricsInt
            val centerY = y + (metrics.ascent + metrics.descent) / 2f
            val totalH = geometry.totalHeightDp * density
            val originX = x + if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) geometry.gapAfterDp * density else 0f
            val originY = centerY - totalH / 2f

            val halfStroke = strokePaint.strokeWidth / 2f
            val bodyW = geometry.bodyWidthDp * density
            val bodyR = geometry.bodyCornerRadiusDp * density
            rect.set(
                originX + halfStroke,
                originY + halfStroke,
                originX + bodyW - halfStroke,
                originY + totalH - halfStroke,
            )
            canvas.drawRoundRect(rect, bodyR, bodyR, strokePaint)

            if (geometry.fillWidthDp > 0f) {
                val fillLeft = originX + geometry.innerLeftDp * density
                val fillTop = originY + geometry.innerTopDp * density
                val fillW = geometry.fillWidthDp * density
                val fillBottom = originY + geometry.innerBottomDp * density
                val fillH = (fillBottom - fillTop).coerceAtLeast(0f)
                if (fillW > 0f && fillH > 0f) {
                    val fillR = minOf(geometry.innerCornerRadiusDp * density, fillW / 2f, fillH / 2f)
                    rect.set(fillLeft, fillTop, fillLeft + fillW, fillBottom)
                    canvas.drawRoundRect(rect, fillR, fillR, fillPaint)
                }
            }

            val capX = originX + geometry.capCenterXDp * density
            canvas.drawLine(
                capX,
                originY + geometry.capTopDp * density,
                capX,
                originY + geometry.capBottomDp * density,
                capPaint,
            )
        }
    }

    private fun applyScaleStatus(render: ScaleStatusRender) {
        lastScaleStatusRender = render
        val compactIcon = mode != TaskNavigationMode.RAIL || host.isStudioCompactLandscape()
        val batteryState = render.batteryState
        val iconColor = when (batteryState.indicator) {
            TaskShellScaleBattery.Indicator.DOT_MUTED -> style.muted
            TaskShellScaleBattery.Indicator.DOT_CONNECTED,
            TaskShellScaleBattery.Indicator.BATTERY_NORMAL -> host.getColor(R.color.mobile_success)
            TaskShellScaleBattery.Indicator.BATTERY_LOW -> host.getColor(R.color.mobile_danger)
        }
        val textColor = if (batteryState.lowBattery) host.getColor(R.color.mobile_danger) else secondaryStatusColor()
        val key = ScaleStatusRenderKey(render.label, batteryState, compactIcon, textColor, iconColor)
        if (renderedScaleStatusKey == key) return
        renderedScaleStatusKey = key
        val targetTypeface = TaskTypography.face(host, if (batteryState.lowBattery) 500 else 400)
        if (scaleStatus.typeface != targetTypeface) scaleStatus.typeface = targetTypeface
        if (scaleStatus.currentTextColor != textColor) scaleStatus.setTextColor(textColor)
        if (compactScaleStatus.typeface != targetTypeface) compactScaleStatus.typeface = targetTypeface
        if (compactScaleStatus.currentTextColor != textColor) compactScaleStatus.setTextColor(textColor)
        fun formatScaleText(targetView: TextView, compact: Boolean): CharSequence = if (batteryState.showsBattery) {
            val pct = requireNotNull(batteryState.batteryPercent)
            SpannableString("\uFFFC${render.label}").apply {
                setSpan(ScaleBatterySpan(targetView, pct, compact, iconColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            SpannableString("● ${render.label}").apply {
                setSpan(ForegroundColorSpan(iconColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        scaleStatus.text = formatScaleText(scaleStatus, compactIcon)
        compactScaleStatus.text = formatScaleText(compactScaleStatus, compact = true)
    }

    /** Inline icon follows the same centered line layout as its label, including RTL/wrapping. */
    private inner class ActionIconSpan(private val button: Button, private val drawable: Drawable) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int,
            fm: Paint.FontMetricsInt?): Int = style.dp(28)

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
            top: Int, y: Int, bottom: Int, paint: Paint) {
            val metrics = paint.fontMetricsInt
            val center = y + (metrics.ascent + metrics.descent) / 2f
            canvas.save()
            canvas.translate(x + if (button.layoutDirection == View.LAYOUT_DIRECTION_RTL) style.dp(8) else 0,
                center - style.dp(20) / 2f)
            drawable.draw(canvas)
            canvas.restore()
        }
    }

    private fun icon(button: Button, kind: String) {
        if (button === coffeeRetry && coffeeRetryIcon == kind || button === sleep && sleepIcon == kind || button === reconnect && reconnectIcon == kind ||
            button === disconnect && disconnectIcon == kind) return
        val drawable = HomeVisualIcon.drawable(host, kind, button.currentTextColor,
            currentTint = { button.currentTextColor }, strokeDp = chrome.iconStrokeDp, solidAccents = chrome.solidIcons).apply { setBounds(0, 0, style.dp(20), style.dp(20)) }
        val label = button.text.toString().removePrefix("\uFFFC")
        button.text = SpannableString("\uFFFC$label").apply {
            setSpan(ActionIconSpan(button, drawable), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (button === coffeeRetry) coffeeRetryIcon = kind
        if (button === sleep) sleepIcon = kind
        if (button === reconnect) reconnectIcon = kind
        if (button === disconnect) disconnectIcon = kind
    }
    private fun clearRetryIcon(button:Button) {
        val cached=if(button===coffeeRetry)coffeeRetryIcon else reconnectIcon
        if(cached.isEmpty())return
        button.text=button.text.toString().removePrefix("\uFFFC")
        if(button===coffeeRetry)coffeeRetryIcon="" else reconnectIcon=""
    }
    private fun Button.label(value: String) {
        if (text.toString().removePrefix("\uFFFC") == value) return
        val span = (text as? Spanned)?.getSpans(0, text.length, ActionIconSpan::class.java)?.firstOrNull()
        text = if (span == null) value else SpannableString("\uFFFC$value").apply {
            setSpan(span, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    private fun Button.describe(value: String) {
        if (contentDescription?.toString() != value) contentDescription = value
        if (tooltipText?.toString() != value) tooltipText = value
    }

    private fun typography(rail: Boolean) {
        fun metrics(view: TextView, size: Int, lineSp: Int) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
            val line = style.sp(lineSp).toInt()
            if (android.os.Build.VERSION.SDK_INT >= 28) view.setLineHeight(line)
            else view.setLineSpacing((line - view.paint.fontMetricsInt.descent + view.paint.fontMetricsInt.ascent)
                .coerceAtLeast(0).toFloat(), 1f)
            if (view !is Button) view.minHeight = line
        }
        listOf(coffeeName, scaleName).forEach { metrics(it, if (rail) 16 else 14, if (rail) 24 else 20) }
        listOf(coffeeStatus, scaleStatus).forEach { metrics(it, if (rail) 15 else 14, if (rail) 22 else 20) }
        listOf(sleep, coffeeRetry, reconnect, disconnect).forEach { metrics(it, if (rail) 16 else 14, if (rail) 24 else 20) }
    }

    /** Stable across connection transitions: budget all actions, not just today's visible one. */
    fun requiredRailWidth(): Int {
        val paint = android.text.TextPaint(disconnect.paint).apply { textSize = this@TaskShellStatusView.style.sp(16) }
        val iconActions = listOf(R.string.task_shell_action_disconnect, R.string.task_shell_action_retry,
            R.string.task_shell_action_connect, R.string.task_shell_action_select, R.string.coffee_connection_retry)
        val plainActions = listOf(R.string.task_shell_action_connecting, R.string.task_shell_action_sleep,
            R.string.task_shell_machine_asleep, R.string.task_shell_sleep_wake,
            R.string.coffee_guide_password_reenter_short, R.string.preheat_nav_cancel,
            R.string.preheat_nav_cancel_confirm)
        val widest = maxOf(iconActions.maxOf { paint.measureText(host.getString(it)) + style.dp(28) },
            plainActions.maxOf { paint.measureText(host.getString(it)) })
        // Status padding 16 + action margins 8 + action padding 8. No change to 48dp targets.
        return kotlin.math.ceil(widest + style.dp(32)).toInt()
    }

    /** Rail eligibility must be independent of the currently attached fallback arrangement. */
    fun requiredRailHeight(width: Int): Int {
        val inner = (width - style.dp(16)).coerceAtLeast(0)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        fun natural(view: View, available: Int): Int {
            view.measure(MeasureSpec.makeMeasureSpec(available.coerceAtLeast(0), MeasureSpec.EXACTLY), heightSpec)
            return view.measuredHeight
        }
        fun groupHeight(facts: LinearLayout, name: TextView, status: TextView, vararg actions: Button): Int =
            style.dp(8) + maxOf(facts.minimumHeight, natural(facts,inner)) +
                actions.filter { it.visibility != GONE }.sumOf { style.dp(4)+natural(it,inner-style.dp(8)) }
        val temporaryRailTypography = mode != TaskNavigationMode.RAIL
        if (temporaryRailTypography) typography(true)
        return try {
            style.dp(29 + 8) + groupHeight(coffeeFacts, coffeeName, coffeeStatus, sleep, coffeeRetry) +
                groupHeight(scaleFacts, scaleName, scaleStatus, reconnect, disconnect)
        } finally { if (temporaryRailTypography) typography(false) }
    }

    /** Exact height of the pinned compact hardware summary card used on phone landscape rails. */
    fun requiredCompactRailHeight(width: Int): Int {
        val inner = (width - style.dp(12)).coerceAtLeast(0)
        compactSummaryCard.measure(
            MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        return style.dp(8) + maxOf(compactSummaryCard.minimumHeight, compactSummaryCard.measuredHeight)
    }

    private fun detachGroup(group: LinearLayout) {
        (group.parent as? android.view.ViewGroup)?.removeView(group)
    }

    private fun restoreGroupsToHiddenHolderIfCompact() {
        if (!compactRailMode) return
        detachGroup(coffeeGroup)
        detachGroup(scaleGroup)
        coffeeFacts.layoutParams = LayoutParams(-1, -2)
        scaleFacts.layoutParams = LayoutParams(-1, -2)
        hiddenDetailHolder.removeAllViews()
        hiddenDetailHolder.addView(coffeeGroup, LayoutParams(-1, -2))
        hiddenDetailHolder.addView(scaleGroup, LayoutParams(-1, -2))
    }

    private fun dismissQuickDeviceDialog() {
        val dialog = quickDeviceDialog ?: return
        quickDeviceDialog = null
        quickDialogPreheatPanel = null
        quickDialogPreheatTitle = null
        quickDialogPreheatSub = null
        quickDialogGoBtn = null
        quickDialogCancelBtn = null
        quickDialogTwoStepCancel.reset()
        uiHandler.removeCallbacks(resetQuickArmTask)
        // Clear listener before dismiss so Android's async DISMISS callback cannot
        // detach views already reparented by a newer mode switch or dialog instance.
        dialog.setOnDismissListener(null)
        if (dialog.isShowing) dialog.dismiss()
        restoreGroupsToHiddenHolderIfCompact()
    }

    private fun handleNavCancelTap() {
        val now = MobileMonotonicClock.elapsedRealtime()
        when (navTwoStepCancel.tap(now)) {
            TwoStepCancelController.Outcome.ARMED -> {
                uiHandler.removeCallbacks(resetNavArmTask)
                uiHandler.postDelayed(resetNavArmTask, StudioPreheatBackgroundPolicy.TWO_STEP_ARM_TIMEOUT_MS)
                present(lastOwner)
            }
            TwoStepCancelController.Outcome.CONFIRMED -> {
                uiHandler.removeCallbacks(resetNavArmTask)
                host.cancelBrewPreparationFromShell()
            }
        }
    }

    private fun handleQuickDialogCancelTap() {
        val now = MobileMonotonicClock.elapsedRealtime()
        when (quickDialogTwoStepCancel.tap(now)) {
            TwoStepCancelController.Outcome.ARMED -> {
                uiHandler.removeCallbacks(resetQuickArmTask)
                uiHandler.postDelayed(resetQuickArmTask, StudioPreheatBackgroundPolicy.TWO_STEP_ARM_TIMEOUT_MS)
                updateQuickDialogPreheatUi()
            }
            TwoStepCancelController.Outcome.CONFIRMED -> {
                uiHandler.removeCallbacks(resetQuickArmTask)
                dismissQuickDeviceDialog()
                host.cancelBrewPreparationFromShell()
            }
        }
    }

    private fun showQuickDeviceDialog() {
        if (quickDeviceDialog != null || !compactRailMode || host.isFinishing || host.isDestroyed) return
        quickDialogTwoStepCancel.reset()
        detachGroup(coffeeGroup)
        detachGroup(scaleGroup)
        coffeeGroup.visibility = View.VISIBLE
        scaleGroup.visibility = View.VISIBLE
        // Keep facts weighted inside each column so both bottom action buttons align on one horizontal baseline.
        coffeeFacts.layoutParams = LayoutParams(-1, LayoutParams.WRAP_CONTENT, 1f)
        scaleFacts.layoutParams = LayoutParams(-1, LayoutParams.WRAP_CONTENT, 1f)

        val leftHost = LinearLayout(host).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val preheatPanel = LinearLayout(host).apply {
            tag = "task-shell-quick-dialog-preheat"
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
        }
        val qdTitle = TextView(host).apply {
            style.apply(this, TaskProductVisualStyle.Type(15, 700, 20))
            fontFeatureSettings = "tnum"
        }
        val qdSub = TextView(host).apply {
            style.apply(this, TaskProductVisualStyle.Type(13, 400, 18), secondary = true)
            fontFeatureSettings = "tnum"
        }
        val qdBtnRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val qdGo = Button(host).apply {
            tag = "task-shell-quick-dialog-return-extraction"
            style.button(this, primary = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            text = host.getString(R.string.preheat_nav_return_extraction)
            setOnClickListener {
                dismissQuickDeviceDialog()
                host.showExtraction()
            }
        }
        val qdCancel = Button(host).apply {
            tag = "task-shell-quick-dialog-cancel-preheat"
            style.button(this, outline = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { handleQuickDialogCancelTap() }
        }
        qdBtnRow.addView(qdGo, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = style.dp(6) })
        qdBtnRow.addView(qdCancel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        preheatPanel.addView(qdTitle, LayoutParams(-1, -2))
        preheatPanel.addView(qdSub, LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        preheatPanel.addView(qdBtnRow, LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        quickDialogPreheatPanel = preheatPanel
        quickDialogPreheatTitle = qdTitle
        quickDialogPreheatSub = qdSub
        quickDialogGoBtn = qdGo
        quickDialogCancelBtn = qdCancel

        leftHost.addView(preheatPanel, LayoutParams(-1, -2))
        leftHost.addView(coffeeGroup, LayoutParams(-1, -2))

        val body = LinearLayout(host).apply {
            orientation = HORIZONTAL
            isBaselineAligned = false
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
            addView(leftHost, LayoutParams(0, LayoutParams.MATCH_PARENT, 1.25f))
            addView(View(host).apply { setBackgroundColor(style.border) }, LayoutParams(style.dp(1).coerceAtLeast(1), LayoutParams.MATCH_PARENT).apply {
                marginStart = style.dp(12)
                marginEnd = style.dp(12)
            })
            addView(scaleGroup, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.9f))
        }
        val scroll = android.widget.ScrollView(host).apply {
            addView(body, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(host)
            .setTitle(R.string.home_device_connection)
            .setView(scroll)
            .setNeutralButton(R.string.ui_settings) { _, _ -> host.openSettingsSection("devices") }
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnDismissListener {
            if (quickDeviceDialog !== dialog) return@setOnDismissListener
            quickDeviceDialog = null
            quickDialogPreheatPanel = null
            quickDialogPreheatTitle = null
            quickDialogPreheatSub = null
            quickDialogGoBtn = null
            quickDialogCancelBtn = null
            quickDialogTwoStepCancel.reset()
            uiHandler.removeCallbacks(resetQuickArmTask)
            restoreGroupsToHiddenHolderIfCompact()
        }
        quickDeviceDialog = dialog
        updateQuickDialogPreheatUi()
        host.trackDialog(dialog)
        try {
            AppDialog.show(dialog)
        } catch (_: RuntimeException) {
            dialog.setOnDismissListener(null)
            quickDeviceDialog = null
            quickDialogPreheatPanel = null
            quickDialogPreheatTitle = null
            quickDialogPreheatSub = null
            quickDialogGoBtn = null
            quickDialogCancelBtn = null
            restoreGroupsToHiddenHolderIfCompact()
        }
    }

    private fun updateQuickDialogPreheatUi() {
        val panel = quickDialogPreheatPanel ?: return
        val model = currentPreheatSnapshot
        if (!model.active) {
            panel.visibility = GONE
            coffeeGroup.visibility = VISIBLE
            return
        }
        panel.visibility = VISIBLE
        coffeeGroup.visibility = GONE
        val dark = HoyiUi.dark(host)
        val palette = StudioPreheatNavPresentation.colors(model.phase, chrome.studio, dark, wallpaperPhotoActive)
        val target = model.targetC ?: return
        val temp = model.formattedTemp()
        val titleRaw = "● " + when (model.phase) {
            StudioPreheatNavPresentation.Phase.READY -> host.getString(R.string.preheat_qd_ready_title, model.correctedHundredthsC?.let { temp } ?: model.formattedTargetTemp())
            StudioPreheatNavPresentation.Phase.COOLING -> host.getString(R.string.preheat_qd_cooling_title, target)
            StudioPreheatNavPresentation.Phase.HEATING -> host.getString(R.string.preheat_qd_heating_title, target)
            StudioPreheatNavPresentation.Phase.IDLE -> ""
        }
        quickDialogPreheatTitle?.text = SpannableString(titleRaw).apply {
            setSpan(ForegroundColorSpan(palette.dot), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        quickDialogPreheatSub?.text = when (model.phase) {
            StudioPreheatNavPresentation.Phase.READY -> host.getString(R.string.preheat_qd_ready_hint)
            StudioPreheatNavPresentation.Phase.COOLING -> host.getString(R.string.preheat_qd_cooling_hint, temp)
            StudioPreheatNavPresentation.Phase.HEATING -> model.curveName?.let {
                host.getString(R.string.preheat_qd_temp_with_curve, temp, it)
            } ?: host.getString(R.string.preheat_qd_temp_only, temp)
            StudioPreheatNavPresentation.Phase.IDLE -> ""
        }
        quickDialogGoBtn?.visibility = if (host.isExtractionVisible) GONE else VISIBLE
        val cancelBtn = quickDialogCancelBtn ?: return
        val armed = quickDialogTwoStepCancel.isArmed(MobileMonotonicClock.elapsedRealtime())
        cancelBtn.isEnabled = model.canCancel
        if (armed) {
            cancelBtn.text = host.getString(R.string.preheat_nav_cancel_confirm)
            cancelBtn.setTextColor(palette.dangerInk)
            cancelBtn.background = GradientDrawable().apply {
                setColor(palette.dangerBg)
                cornerRadius = style.dp(if (chrome.studio) 14 else 12).toFloat()
            }
        } else {
            cancelBtn.text = host.getString(R.string.preheat_nav_cancel)
            style.button(cancelBtn, outline = true)
            cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            cancelBtn.minHeight = style.dp(48)
            cancelBtn.minimumHeight = style.dp(48)
        }
    }

    override fun onDetachedFromWindow() {
        uiHandler.removeCallbacks(resetNavArmTask)
        uiHandler.removeCallbacks(resetQuickArmTask)
        dismissQuickDeviceDialog()
        super.onDetachedFromWindow()
    }

    private fun arrangeGroup(group: LinearLayout, facts: LinearLayout, vararg actions: Button) {
        // Reparent only on a presentation transition; the labels and action instances stay stable.
        listOf(facts, *actions).forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        group.removeAllViews()
        val rail = mode == TaskNavigationMode.RAIL
        group.orientation = if (rail) VERTICAL else HORIZONTAL
        group.gravity = Gravity.CENTER_VERTICAL
        if (rail) {
            facts.setPadding(0, 0, 0, 0)
            group.addView(facts, LayoutParams(-1, -2))
            actions.forEach { group.addView(it, actionParams()) }
        } else {
            facts.setPadding(style.dp(8), 0, style.dp(8), 0)
            group.addView(facts, LayoutParams(0, -2, 1f))
            actions.forEach { group.addView(it, LayoutParams(-2, -2).apply { marginEnd = style.dp(4) }) }
        }
    }

    fun renderMode(next: TaskNavigationMode, compactRail: Boolean = false) {
        val nextCompact = next == TaskNavigationMode.RAIL && compactRail
        if (mode == next && compactRailMode == nextCompact) return
        dismissQuickDeviceDialog()
        mode = next
        compactRailMode = nextCompact
        typography(next == TaskNavigationMode.RAIL)
        detachGroup(coffeeGroup)
        detachGroup(scaleGroup)
        hiddenDetailHolder.removeAllViews()
        removeAllViews()
        lastScaleStatusRender?.let(::applyScaleStatus)
        arrangeGroup(coffeeGroup, coffeeFacts, sleep, coffeeRetry)
        arrangeGroup(scaleGroup, scaleFacts, reconnect, disconnect)
        if (nextCompact) {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            basePadding = SystemBarInsets(style.dp(6), style.dp(2), style.dp(6), style.dp(6))
            applyPadding()
            addView(compactSummaryCard, LayoutParams(-1, -2))
            hiddenDetailHolder.addView(coffeeGroup, LayoutParams(-1, -2))
            hiddenDetailHolder.addView(scaleGroup, LayoutParams(-1, -2))
            addView(hiddenDetailHolder, LayoutParams(0, 0))
            return
        }
        orientation = if (next == TaskNavigationMode.RAIL) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        basePadding = SystemBarInsets(
            style.dp(8),
            if (next == TaskNavigationMode.RAIL) style.dp(12) else style.dp(4),
            style.dp(8),
            if (next == TaskNavigationMode.RAIL) style.dp(8) else style.dp(4),
        )
        applyPadding()
        if (next == TaskNavigationMode.RAIL) {
            if (!style.studio) addView(divider, LayoutParams(-1, style.dp(1)))
            addView(coffeeGroup, LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            addView(scaleGroup, LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        } else {
            addView(coffeeGroup, LayoutParams(0, -2, 1f))
            addView(scaleGroup, LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) })
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (mode == TaskNavigationMode.BOTTOM) {
            val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            fun wanted(name: TextView, status: TextView, vararg actions: Button): Int {
                name.measure(natural, natural); status.measure(natural, natural)
                val actionWidth = actions.filter { it.visibility != GONE }.sumOf { button ->
                    // A prior fallback width cap must not influence the next presentation decision.
                    val previousMaxWidth = button.maxWidth
                    try {
                        if (previousMaxWidth != Int.MAX_VALUE) button.maxWidth = Int.MAX_VALUE
                        button.measure(natural, natural)
                        button.measuredWidth.coerceAtLeast(style.dp(80))
                    } finally {
                        if (button.maxWidth != previousMaxWidth) button.maxWidth = previousMaxWidth
                    }
                }
                return maxOf(name.measuredWidth, status.measuredWidth) + actionWidth + style.dp(20)
            }
            val stacked = wanted(coffeeName, coffeeStatus, sleep, coffeeRetry) + wanted(scaleName, scaleStatus, reconnect, disconnect) + style.dp(8) > available
            val next = if (stacked) VERTICAL else HORIZONTAL
            if (orientation != next) orientation = next
            listOf(coffeeGroup, scaleGroup).forEachIndexed { index, group ->
                val old = group.layoutParams as LayoutParams
                val width = if (stacked) -1 else 0
                val weight = if (stacked) 0f else 1f
                val start = if (!stacked && index == 1) style.dp(8) else 0
                val top = if (stacked && index == 1) style.dp(4) else 0
                if (old.width != width || old.weight != weight || old.marginStart != start || old.topMargin != top)
                    group.layoutParams = LayoutParams(width, -2, weight).apply { marginStart = start; topMargin = top }
                val actionCap = (if (stacked) available else (available - style.dp(8)) / 2) / 2
                listOf(sleep, coffeeRetry, reconnect, disconnect).filter { it.parent === group }.forEach { button ->
                    val cap = actionCap.coerceAtLeast(style.dp(48))
                    if (button.maxWidth != cap) button.maxWidth = cap
                }
            }
        } else listOf(sleep, coffeeRetry, reconnect, disconnect).forEach { if (it.maxWidth != Int.MAX_VALUE) it.maxWidth = Int.MAX_VALUE }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun present(owner: MobileService?) {
        lastOwner = owner
        val snapshot = owner?.snapshot ?: MobileSnapshot()
        val now = MobileMonotonicClock.elapsedRealtime()
        val idle = LiveTelemetry.machineDisplay(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt,
            now) as? IdleTelemetry
        val active = owner?.manualShotActive == true || owner?.shotState in setOf(
            ExtractionState.STARTING, ExtractionState.RUNNING, ExtractionState.STOP_REQUESTED)
        val settingBusy = owner?.blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING,
            SettingsWriteTracker.State.WAITING_READBACK, SettingsWriteTracker.State.UNKNOWN)
        val statusId = TaskShellDeviceStatus.coffee(
            owner?.manualShotActive == true, owner?.sleepNowState, owner?.machineSettingStatusState,
            owner?.machineControlAttentionMessage != null ||
                idle?.let {!io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(it.alarmBits)}==true,
            owner?.running == true,
            snapshot.coffeeState, idle?.sleepStateRaw, snapshot.coffeeFailure,(snapshot.coffee as? IdleTelemetry)?.sleepStateRaw,
            owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
            owner?.brewPreparationTargetC?.let {target->owner.currentCorrectedBrewTemperature()?.let {
                BrewPreparation.isAtTarget(it,target)
            }}==true,
            alarmBlocked=idle?.let {!io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(it.alarmBits)}==true,
            shot=owner?.shotState ?: ExtractionState.IDLE,
            shotObservation=owner?.shotStartObservation,
            requiresStartObservation=owner?.usesAutomaticBoilerSettingsSync==true,
            legacyFlowObserved=owner?.hasObservedExtractionFlow==true)
        val status = host.getString(statusId)
        val compactStatus=host.getString(SleepPresentation.compactStatus(statusId))
        val coffeeLine = "● $compactStatus"
        if (coffeeStatus.text.toString() != coffeeLine || compactCoffeeStatus.text.toString() != coffeeLine) {
            val colored = SpannableString(coffeeLine)
            colored.setSpan(ForegroundColorSpan(if (statusId == R.string.task_shell_machine_awake)
                host.getColor(R.color.mobile_success) else style.muted), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            coffeeStatus.text = colored
            compactCoffeeStatus.text = colored
        }
        val sleepHint=SleepPresentation.hint(owner?.sleepNowState,idle?.sleepStateRaw,(snapshot.coffee as? IdleTelemetry)?.sleepStateRaw)
        val fullHint=sleepHint
        val hint=SleepPresentation.compactHint(sleepHint)
        coffeeHint.visibility=if(hint==null)View.GONE else View.VISIBLE
        if(hint!=null)coffeeHint.text=host.getString(hint)
        coffeeRetry.visibility=if(snapshot.coffeeState==DeviceState.READY)View.GONE else View.VISIBLE
        val coffeeActionKind = CoffeeConnectionGuidance.actionKind(
            state = snapshot.coffeeState,
            failure = snapshot.coffeeFailure,
            hasRememberedCoffee = host.hasRememberedCoffee(),
        )
        val coffeeAction = host.getString(when (coffeeActionKind) {
            CoffeeConnectionGuidance.CoffeeActionKind.CONNECTING -> R.string.task_shell_action_connecting
            CoffeeConnectionGuidance.CoffeeActionKind.REENTER_PASSWORD -> R.string.coffee_guide_password_reenter_short
            CoffeeConnectionGuidance.CoffeeActionKind.CONNECT -> R.string.task_shell_action_connect
            CoffeeConnectionGuidance.CoffeeActionKind.RETRY -> R.string.coffee_connection_retry
        })
        coffeeRetry.label(coffeeAction)
        if (snapshot.coffeeState != DeviceState.READY &&
            coffeeActionKind in setOf(CoffeeConnectionGuidance.CoffeeActionKind.CONNECT,
                CoffeeConnectionGuidance.CoffeeActionKind.RETRY)) {
            icon(coffeeRetry, if (coffeeActionKind == CoffeeConnectionGuidance.CoffeeActionKind.CONNECT) "new" else "retry")
        } else clearRetryIcon(coffeeRetry)
        coffeeRetry.isEnabled=TaskShellDeviceStatus.canReconnect(snapshot.coffeeState,active)
        coffeeRetry.describe(coffeeName.text.toString()+" · "+status+" · "+coffeeAction)
        val asleep = statusId in setOf(R.string.task_shell_machine_asleep,R.string.sleep_status_last_confirmed)
        sleep.visibility=if(snapshot.coffeeState==DeviceState.READY || owner?.sleepNowState in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP,SleepNowTracker.State.UNKNOWN))View.VISIBLE else View.GONE
        retryAfterSleep = asleep
        val sleepAction = host.getString(if (asleep) R.string.task_shell_sleep_wake
            else R.string.task_shell_action_sleep)
        sleep.label(sleepAction) // Text alone preserves the full label at the actual 104dp rail width.
        val sleepReason = when {
            asleep -> host.getString(R.string.task_shell_sleep_wake_hint)
            owner?.machineControlAttentionMessage != null -> owner.machineControlAttentionMessage
            owner != null && owner.brewPreparationState != BrewPreparation.State.IDLE ->
                host.getString(R.string.task_shell_sleep_preparing_reason)
            else -> null
        }
        sleep.describe(coffeeName.text.toString() + " · " + status + " · " + sleepAction +
            (sleepReason?.let { " · $it" } ?: ""))
        sleep.isEnabled = if (asleep) owner?.canReconnectAfterSleep == true else owner?.running == true && !active && !settingBusy &&
            owner.brewPreparationState == BrewPreparation.State.IDLE && idle?.sleepStateRaw == 0 &&
            owner.sleepNowState !in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP,
                SleepNowTracker.State.UNKNOWN) && owner.machineControlSafetyMessage == null

        val app = host.application as MobileApplication
        val preheatCurveName = owner?.effectivePreheatProfileId?.let { id ->
            runCatching { app.curves.find(id)?.name }.getOrNull()
        }
        val preheatSnap = StudioPreheatNavPresentation.resolve(
            running = owner?.running == true,
            coffeeState = snapshot.coffeeState,
            preparationState = owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
            effectiveTargetC = owner?.effectivePreheatTargetC,
            correctedHundredthsC = owner?.displayCorrectedBrewTemperature(now) ?: owner?.currentCorrectedBrewTemperature(),
            curveName = preheatCurveName,
            canCancel = owner?.running == true && owner.manualShotActive != true && owner.brewWaitCancelBlock == null,
            shotActive = active,
            sleepRaw = idle?.sleepStateRaw,
        )
        if (StudioPreheatNavPresentation.shouldTriggerReadyHaptic(lastPreheatPhase, preheatSnap.phase, host.isExtractionVisible)) {
            performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                else HapticFeedbackConstants.LONG_PRESS,
            )
        }
        lastPreheatPhase = preheatSnap.phase
        currentPreheatSnapshot = preheatSnap
        applyPreheatCardPresentation(preheatSnap, now)
        updateQuickDialogPreheatUi()

        val state = snapshot.scaleState
        val connecting = TaskShellDeviceStatus.connecting(state)
        val prefs = host.getSharedPreferences("devices", Context.MODE_PRIVATE)
        val remembered = ScaleSelectionPolicy.remembered(
            prefs.getString("scale", null), prefs.getString("scaleProtocol", null))
            ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it.address) } != null
        val suppressed = (host.application as? MobileApplication)?.autoConnectOrNull?.paused(DeviceRole.BOOKOO)
            ?: host.getSharedPreferences(DeviceAutoConnectSessionStore.PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED, false)
        val nonGramNotice = snapshot.scaleNonGramUnit != null && state in setOf(DeviceState.SYNCHRONIZING, DeviceState.FAILED)
        val scaleLabel = host.getString(if (!nonGramNotice && state != DeviceState.READY && owner?.automaticScaleWaiting == true)
            R.string.device_state_connecting else TaskShellDeviceStatus.scale(state, suppressed, snapshot.scaleNonGramUnit))
        val scaleBattery = if (state == DeviceState.READY)
            owner?.scaleBatteryAt(MobileMonotonicClock.elapsedRealtime()) else null
        val batteryState = TaskShellScaleBattery.resolve(state, scaleBattery, chrome.studio)
        val visibleScaleLabel = if (batteryState.lowBattery)
            host.getString(R.string.task_shell_scale_battery_low) else scaleLabel
        applyScaleStatus(ScaleStatusRender(visibleScaleLabel, batteryState))
        val scaleStatusDescription = when (batteryState.indicator) {
            TaskShellScaleBattery.Indicator.BATTERY_NORMAL ->
                host.getString(R.string.task_shell_scale_connected_battery_desc, requireNotNull(batteryState.batteryPercent))
            TaskShellScaleBattery.Indicator.BATTERY_LOW ->
                host.getString(R.string.task_shell_scale_low_battery_desc, requireNotNull(batteryState.batteryPercent))
            TaskShellScaleBattery.Indicator.DOT_CONNECTED,
            TaskShellScaleBattery.Indicator.DOT_MUTED -> scaleLabel
        }
        coffeeFacts.contentDescription = "${coffeeName.text} · $status" +
            (fullHint?.let {" · "+host.getString(it)} ?: "") + " · ${host.getString(R.string.home_device_connection)}"
        val nextScaleFactsDesc = "${scaleName.text} · $scaleStatusDescription · ${host.getString(R.string.home_device_connection)}"
        if (scaleFacts.contentDescription?.toString() != nextScaleFactsDesc) {
            scaleFacts.contentDescription = nextScaleFactsDesc
        }
        if (scaleStatus.contentDescription?.toString() != scaleStatusDescription) {
            scaleStatus.contentDescription = scaleStatusDescription
        }
        val compactSummaryDesc = "${coffeeName.text} · $status · ${scaleName.text} · $scaleStatusDescription · ${host.getString(R.string.home_device_connection)}"
        if (compactSummaryCard.contentDescription?.toString() != compactSummaryDesc) {
            compactSummaryCard.contentDescription = compactSummaryDesc
        }
        val connected = state == DeviceState.READY
        reconnect.visibility = if (connected) View.GONE else View.VISIBLE
        disconnect.visibility = if (connected) View.VISIBLE else View.GONE
        val actionId = when {
            state == DeviceState.UNSUPPORTED -> R.string.task_shell_action_select
            connecting -> R.string.task_shell_action_connecting
            !remembered || host.missingBle().isNotEmpty() -> R.string.task_shell_action_connect
            else -> R.string.task_shell_action_retry
        }
        val action = host.getString(actionId)
        reconnect.label(action)
        if(connecting)clearRetryIcon(reconnect) else icon(reconnect, when {
            state == DeviceState.UNSUPPORTED -> "select"
            actionId == R.string.task_shell_action_connect -> "new"
            else -> "retry"
        })
        reconnect.isEnabled = TaskShellDeviceStatus.canReconnect(state, active)
        reconnect.describe(scaleName.text.toString() + " · " + scaleStatusDescription + " · " + action)
        val disconnectLabel = host.getString(R.string.task_shell_action_disconnect)
        disconnect.label(disconnectLabel); icon(disconnect, "disconnect")
        disconnect.isEnabled = !active && owner != null
        disconnect.describe(scaleName.text.toString() + " · " + scaleStatusDescription + " · " + disconnectLabel)
    }

    private fun applyPreheatCardPresentation(model: StudioPreheatNavPresentation.Snapshot, now: Long) {
        val dark = HoyiUi.dark(host)
        val radiusDp = if (chrome.studio) 14 else 10
        val radiusPx = style.dp(radiusDp).toFloat()
        val strokePx = style.dp(1).coerceAtLeast(1)

        if (!model.active) {
            navTwoStepCancel.reset()
            uiHandler.removeCallbacks(resetNavArmTask)
            if (appliedCoffeeCardPreheatKey != null) {
                appliedCoffeeCardPreheatKey = null
                coffeeGroup.background = chrome.cardBackground(withWallpaper = wallpaperPhotoActive)
                coffeeName.text = host.getString(R.string.home_coffee)
                coffeeName.setTextColor(chrome.ink)
                coffeeName.fontFeatureSettings = null
                coffeeStatus.setTextColor(secondaryStatusColor())
                coffeeStatus.fontFeatureSettings = null
                chrome.action(sleep)
            }
            if (appliedCompactPreheatKey != null) {
                appliedCompactPreheatKey = null
                compactSummaryCard.background = chrome.cardBackground(withWallpaper = wallpaperPhotoActive)
                compactCoffeeName.text = host.getString(R.string.home_coffee)
                compactCoffeeName.setTextColor(chrome.ink)
                compactCoffeeStatus.setTextColor(secondaryStatusColor())
            }
            return
        }

        val palette = StudioPreheatNavPresentation.colors(model.phase, chrome.studio, dark, wallpaperPhotoActive)
        val armed = navTwoStepCancel.isArmed(now)
        val target = model.targetC ?: return
        val temp = model.formattedTemp()
        val readyTemp = model.correctedHundredthsC?.let { temp } ?: model.formattedTargetTemp()
        val onExtraction = host.isExtractionVisible

        // 1. Tablet RAIL & Phone Portrait BOTTOM coffeeGroup card (0px added height)
        val cardKey = "${model.phase}|$dark|$wallpaperPhotoActive|$armed|$mode"
        if (appliedCoffeeCardPreheatKey != cardKey) {
            appliedCoffeeCardPreheatKey = cardKey
            coffeeGroup.background = GradientDrawable().apply {
                setColor(palette.background)
                cornerRadius = radiusPx
                setStroke(strokePx, palette.border)
            }
            coffeeName.setTextColor(palette.ink)
            coffeeName.fontFeatureSettings = "tnum"
            coffeeStatus.setTextColor(chrome.ink)
            coffeeStatus.fontFeatureSettings = "tnum"
            if (armed) {
                sleep.background = GradientDrawable().apply {
                    setColor(palette.dangerBg)
                    cornerRadius = radiusPx
                }
                sleep.setTextColor(palette.dangerInk)
            } else {
                chrome.action(sleep)
            }
        }

        val isBottom = mode == TaskNavigationMode.BOTTOM
        val line1Text = when (model.phase) {
            StudioPreheatNavPresentation.Phase.READY ->
                if (isBottom && !onExtraction) "${host.getString(R.string.preheat_nav_ready_title)} ↗"
                else host.getString(R.string.preheat_nav_ready_title)
            StudioPreheatNavPresentation.Phase.COOLING ->
                host.getString(R.string.preheat_nav_cooling_target, target) + if (isBottom && !onExtraction) " ↗" else ""
            StudioPreheatNavPresentation.Phase.HEATING ->
                host.getString(R.string.preheat_nav_heating_target, target) + if (isBottom && !onExtraction) " ↗" else ""
            StudioPreheatNavPresentation.Phase.IDLE -> host.getString(R.string.home_coffee)
        }
        val line1Span = SpannableString("● $line1Text").apply {
            setSpan(ForegroundColorSpan(palette.dot), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (coffeeName.text.toString() != line1Span.toString()) {
            coffeeName.text = line1Span
        }

        val line2Text = if (isBottom) {
            if (model.phase == StudioPreheatNavPresentation.Phase.READY) {
                host.getString(R.string.preheat_nav_ready_sub, readyTemp)
            } else {
                host.getString(R.string.preheat_nav_current_temp, temp)
            }
        } else {
            val suffix = if (onExtraction) "" else {
                "  " + host.getString(
                    if (model.phase == StudioPreheatNavPresentation.Phase.READY) R.string.preheat_nav_go_brew_now
                    else R.string.preheat_nav_go_extraction,
                )
            }
            val displayT = if (model.phase == StudioPreheatNavPresentation.Phase.READY) "${readyTemp}°C" else "${temp}°C"
            "$displayT$suffix"
        }
        val line2Span = SpannableString(line2Text).apply {
            if (!isBottom && !onExtraction) {
                val idx = line2Text.indexOf("  ")
                if (idx >= 0) {
                    setSpan(ForegroundColorSpan(palette.ink), idx, line2Text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        if (coffeeStatus.text.toString() != line2Span.toString()) {
            coffeeStatus.text = line2Span
        }

        val cancelLabel = host.getString(
            when {
                armed && isBottom -> R.string.preheat_nav_cancel_confirm_short
                armed -> R.string.preheat_nav_cancel_confirm
                isBottom -> R.string.preheat_nav_cancel_short
                else -> R.string.preheat_nav_cancel
            },
        )
        sleep.visibility = View.VISIBLE
        sleep.label(cancelLabel)
        sleep.isEnabled = model.canCancel
        sleep.describe("$line1Text · $line2Text · $cancelLabel")

        // 2. Phone 720x360 compactSummaryCard (0px added height, 3dp semantic left bar)
        val compactKey = "${model.phase}|$dark|$wallpaperPhotoActive"
        if (appliedCompactPreheatKey != compactKey) {
            appliedCompactPreheatKey = compactKey
            val cardBg = chrome.cardBackground(withWallpaper = wallpaperPhotoActive)
            val accentBar = GradientDrawable().apply {
                setColor(palette.dot)
                val barR = style.dp(3).toFloat()
                cornerRadii = floatArrayOf(0f, 0f, barR, barR, barR, barR, 0f, 0f)
            }
            compactSummaryCard.background = LayerDrawable(arrayOf(cardBg, accentBar)).apply {
                setLayerGravity(1, Gravity.START or Gravity.TOP)
                setLayerWidth(1, style.dp(3))
                setLayerHeight(1, style.dp(24))
                setLayerInset(1, 0, style.dp(4), 0, 0)
            }
            compactCoffeeName.setTextColor(palette.ink)
            compactCoffeeStatus.setTextColor(secondaryStatusColor())
        }
        val compactL1 = when (model.phase) {
            StudioPreheatNavPresentation.Phase.READY -> "● " + host.getString(R.string.preheat_nav_ready_target, target) + " ›"
            StudioPreheatNavPresentation.Phase.COOLING -> "● " + host.getString(R.string.preheat_nav_cooling_target, target) + " ›"
            StudioPreheatNavPresentation.Phase.HEATING -> "● " + host.getString(R.string.preheat_nav_heating_target, target) + " ›"
            StudioPreheatNavPresentation.Phase.IDLE -> host.getString(R.string.home_coffee)
        }
        val compactL1Span = SpannableString(compactL1).apply {
            setSpan(ForegroundColorSpan(palette.dot), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (compactCoffeeName.text.toString() != compactL1Span.toString()) {
            compactCoffeeName.text = compactL1Span
        }
        val compactL2 = if (model.phase == StudioPreheatNavPresentation.Phase.READY) {
            host.getString(R.string.preheat_nav_go_extraction_short)
        } else {
            "${temp}°C"
        }
        if (compactCoffeeStatus.text.toString() != compactL2) {
            compactCoffeeStatus.text = compactL2
        }
    }
}
