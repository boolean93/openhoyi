package io.openhoyi.mobile

import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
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
    private var preheatInfoDialog: AlertDialog? = null
    private var preheatInfoBody: TextView? = null
    private var downlinkUnresponsiveDialog: AlertDialog? = null
    private var quickDialogPreheatPanel: LinearLayout? = null
    private var quickDialogPreheatTitle: TextView? = null
    private var quickDialogPreheatSub: TextView? = null
    private var quickDialogCancelBtn: Button? = null
    private var quickDialogDownlinkPanel: LinearLayout? = null
    private var quickDialogDownlinkTitle: TextView? = null
    private var quickDialogDownlinkSub: TextView? = null
    private var quickDialogDownlinkReconnectBtn: Button? = null
    private var basePadding = SystemBarInsets.ZERO
    private var systemBarInsets = SystemBarInsets.ZERO
    private var currentPreheatSnapshot = StudioPreheatNavPresentation.Snapshot(StudioPreheatNavPresentation.Mode.STANDBY)
    private var currentDownlinkUnresponsive = false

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
            if (id == "task-shell-coffee-facts" && currentDownlinkUnresponsive) {
                showDownlinkUnresponsiveDialog()
            } else if (id == "task-shell-coffee-facts" && currentPreheatSnapshot.isWarming) {
                showPreheatInfoDialog()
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
        if (currentDownlinkUnresponsive) {
            dismissDownlinkUnresponsiveDialog()
            host.reconnectCoffeeForDownlinkRecovery()
        } else if (currentPreheatSnapshot.isWarming) {
            dismissPreheatInfoDialog()
            host.cancelBrewPreparationFromShell()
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
            val secondary = secondaryStatusColor()
            coffeeStatus.setTextColor(secondary)
            compactCoffeeStatus.setTextColor(secondary)
            coffeeHint.setTextColor(secondary)
            lastScaleStatusRender?.let(::applyScaleStatus) ?: run {
                scaleStatus.setTextColor(secondary)
                compactScaleStatus.setTextColor(secondary)
            }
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
            val d = host.resources.displayMetrics.density
            SpannableString("● ${render.label}").apply {
                setSpan(
                    StatusDotSpan(diameterPx = (if (compact) 5.5f else 6.5f) * d, color = iconColor),
                    0,
                    1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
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
            R.string.task_shell_action_downlink_retry,
            R.string.coffee_guide_password_reenter_short)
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

    private fun dismissPreheatInfoDialog() {
        val dialog = preheatInfoDialog ?: return
        preheatInfoDialog = null
        preheatInfoBody = null
        dialog.setOnDismissListener(null)
        if (dialog.isShowing) dialog.dismiss()
    }

    private fun dismissDownlinkUnresponsiveDialog() {
        val dialog = downlinkUnresponsiveDialog ?: return
        downlinkUnresponsiveDialog = null
        dialog.setOnDismissListener(null)
        if (dialog.isShowing) dialog.dismiss()
    }

    private fun showDownlinkUnresponsiveDialog() {
        if (!currentDownlinkUnresponsive || downlinkUnresponsiveDialog != null || host.isFinishing || host.isDestroyed) return
        val body = TextView(host).apply {
            tag = "task-shell-downlink-unresponsive-body"
            style.apply(this, TaskProductVisualStyle.Type(14, 400, 20), secondary = true)
            setPadding(0, style.dp(4), 0, style.dp(4))
            text = host.getString(R.string.downlink_unresponsive_dialog_body)
        }
        val dialog = try {
            AppDialog.show(
                context = host,
                title = host.getString(R.string.downlink_unresponsive_dialog_title),
                body = body,
                positive = AppDialog.Action(host.getString(R.string.downlink_unresponsive_dialog_got_it)) {},
                negative = AppDialog.Action(host.getString(R.string.island_downlink_action_reconnect)) {
                    host.reconnectCoffeeForDownlinkRecovery()
                },
            )
        } catch (_: RuntimeException) {
            return
        }
        dialog.setOnDismissListener {
            if (downlinkUnresponsiveDialog === dialog) {
                downlinkUnresponsiveDialog = null
            }
        }
        downlinkUnresponsiveDialog = dialog
        host.trackDialog(dialog)
    }

    private fun preheatInfoText(model: StudioPreheatNavPresentation.Snapshot): String {
        val target = model.targetC ?: return ""
        val temp = model.formattedTemp()
        return model.curveName?.let { name ->
            host.getString(R.string.preheat_info_body_with_curve, name, temp, target)
        } ?: host.getString(R.string.preheat_info_body_no_curve, temp, target)
    }

    private fun showPreheatInfoDialog() {
        val model = currentPreheatSnapshot
        if (!model.isWarming || preheatInfoDialog != null || host.isFinishing || host.isDestroyed) return
        val body = TextView(host).apply {
            tag = "task-shell-preheat-info-body"
            style.apply(this, TaskProductVisualStyle.Type(14, 400, 20), secondary = true)
            fontFeatureSettings = "tnum"
            setPadding(0, style.dp(4), 0, style.dp(4))
            text = preheatInfoText(model)
        }
        val dialog = try {
            AppDialog.show(
                context = host,
                title = host.getString(R.string.preheat_info_title),
                body = body,
                positive = AppDialog.Action(host.getString(R.string.preheat_info_got_it)) {},
                negative = AppDialog.Action(host.getString(R.string.preheat_nav_cancel), danger = true) {
                    host.cancelBrewPreparationFromShell()
                },
            )
        } catch (_: RuntimeException) {
            return
        }
        dialog.setOnDismissListener {
            if (preheatInfoDialog === dialog) {
                preheatInfoDialog = null
                preheatInfoBody = null
            }
        }
        preheatInfoDialog = dialog
        preheatInfoBody = body
        host.trackDialog(dialog)
    }

    private fun dismissQuickDeviceDialog() {
        val dialog = quickDeviceDialog ?: return
        quickDeviceDialog = null
        quickDialogPreheatPanel = null
        quickDialogPreheatTitle = null
        quickDialogPreheatSub = null
        quickDialogCancelBtn = null
        quickDialogDownlinkPanel = null
        quickDialogDownlinkTitle = null
        quickDialogDownlinkSub = null
        quickDialogDownlinkReconnectBtn = null
        // Clear listener before dismiss so Android's async DISMISS callback cannot
        // detach views already reparented by a newer mode switch or dialog instance.
        dialog.setOnDismissListener(null)
        if (dialog.isShowing) dialog.dismiss()
        restoreGroupsToHiddenHolderIfCompact()
    }

    private fun showQuickDeviceDialog() {
        if (quickDeviceDialog != null || !compactRailMode || host.isFinishing || host.isDestroyed) return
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
        val qdCancel = Button(host).apply {
            tag = "task-shell-quick-dialog-cancel-preheat"
            style.button(this, outline = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            text = host.getString(R.string.preheat_nav_cancel)
            setOnClickListener {
                dismissQuickDeviceDialog()
                host.cancelBrewPreparationFromShell()
            }
        }
        preheatPanel.addView(qdTitle, LayoutParams(-1, -2))
        preheatPanel.addView(qdSub, LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        preheatPanel.addView(qdCancel, LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        quickDialogPreheatPanel = preheatPanel
        quickDialogPreheatTitle = qdTitle
        quickDialogPreheatSub = qdSub
        quickDialogCancelBtn = qdCancel

        val downlinkPanel = LinearLayout(host).apply {
            tag = "task-shell-quick-dialog-downlink"
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
        }
        val qdDownlinkTitle = TextView(host).apply {
            style.apply(this, TaskProductVisualStyle.Type(15, 700, 20))
        }
        val qdDownlinkSub = TextView(host).apply {
            style.apply(this, TaskProductVisualStyle.Type(13, 400, 18), secondary = true)
        }
        val qdDownlinkReconnect = Button(host).apply {
            tag = "task-shell-quick-dialog-reconnect-coffee"
            style.button(this, outline = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            text = host.getString(R.string.island_downlink_action_reconnect)
            setOnClickListener {
                dismissQuickDeviceDialog()
                host.reconnectCoffeeForDownlinkRecovery()
            }
        }
        downlinkPanel.addView(qdDownlinkTitle, LayoutParams(-1, -2))
        downlinkPanel.addView(qdDownlinkSub, LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        downlinkPanel.addView(qdDownlinkReconnect, LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        quickDialogDownlinkPanel = downlinkPanel
        quickDialogDownlinkTitle = qdDownlinkTitle
        quickDialogDownlinkSub = qdDownlinkSub
        quickDialogDownlinkReconnectBtn = qdDownlinkReconnect

        leftHost.addView(downlinkPanel, LayoutParams(-1, -2))
        leftHost.addView(preheatPanel, LayoutParams(-1, -2))
        leftHost.addView(coffeeGroup, LayoutParams(-1, -2))

        val body = LinearLayout(host).apply {
            orientation = HORIZONTAL
            isBaselineAligned = false
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
            addView(leftHost, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            addView(View(host).apply { setBackgroundColor(style.border) }, LayoutParams(style.dp(1).coerceAtLeast(1), LayoutParams.MATCH_PARENT).apply {
                marginStart = style.dp(12)
                marginEnd = style.dp(12)
            })
            addView(scaleGroup, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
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
            quickDialogCancelBtn = null
            quickDialogDownlinkPanel = null
            quickDialogDownlinkTitle = null
            quickDialogDownlinkSub = null
            quickDialogDownlinkReconnectBtn = null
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
            quickDialogCancelBtn = null
            quickDialogDownlinkPanel = null
            quickDialogDownlinkTitle = null
            quickDialogDownlinkSub = null
            quickDialogDownlinkReconnectBtn = null
            restoreGroupsToHiddenHolderIfCompact()
        }
    }

    private fun updateQuickDialogPreheatUi() {
        val downlinkPanel = quickDialogDownlinkPanel
        val panel = quickDialogPreheatPanel ?: return
        if (currentDownlinkUnresponsive && downlinkPanel != null) {
            downlinkPanel.visibility = VISIBLE
            panel.visibility = GONE
            coffeeGroup.visibility = GONE
            val danger = host.getColor(R.color.mobile_danger)
            val titleRaw = "● ${host.getString(R.string.downlink_unresponsive_dialog_title)}"
            quickDialogDownlinkTitle?.text = SpannableString(titleRaw).apply {
                setSpan(
                    StatusDotSpan(diameterPx = 6.5f * host.resources.displayMetrics.density, color = danger),
                    0,
                    1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            quickDialogDownlinkSub?.text = host.getString(R.string.downlink_unresponsive_dialog_body)
            val active = host.currentService?.let {
                it.manualShotActive || it.shotState in setOf(
                    ExtractionState.STARTING,
                    ExtractionState.RUNNING,
                    ExtractionState.STOP_REQUESTED,
                )
            } == true
            quickDialogDownlinkReconnectBtn?.isEnabled = !active
            return
        }
        downlinkPanel?.visibility = GONE
        val model = currentPreheatSnapshot
        if (!model.isWarming) {
            panel.visibility = GONE
            coffeeGroup.visibility = VISIBLE
            return
        }
        panel.visibility = VISIBLE
        coffeeGroup.visibility = GONE
        val amber = StudioPreheatNavPresentation.amberDotColor(HoyiUi.dark(host))
        val titleRaw = "● ${host.getString(R.string.preheat_info_title)}"
        quickDialogPreheatTitle?.text = SpannableString(titleRaw).apply {
            setSpan(
                StatusDotSpan(diameterPx = 6.5f * host.resources.displayMetrics.density, color = amber),
                0,
                1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        quickDialogPreheatSub?.text = preheatInfoText(model)
        quickDialogCancelBtn?.isEnabled = model.canCancel
    }

    override fun onDetachedFromWindow() {
        dismissPreheatInfoDialog()
        dismissDownlinkUnresponsiveDialog()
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
        val snapshot = owner?.snapshot ?: MobileSnapshot()
        val now = MobileMonotonicClock.elapsedRealtime()
        val idle = LiveTelemetry.machineDisplay(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt,
            now) as? IdleTelemetry
        val active = owner?.manualShotActive == true || owner?.shotState in setOf(
            ExtractionState.STARTING, ExtractionState.RUNNING, ExtractionState.STOP_REQUESTED)
        val settingBusy = owner?.blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING,
            SettingsWriteTracker.State.WAITING_READBACK, SettingsWriteTracker.State.UNKNOWN)
        val downlinkUnresponsive = owner?.running == true &&
            owner.coffeeDownlinkControlUnresponsive &&
            !TaskShellDeviceStatus.connecting(snapshot.coffeeState)
        currentDownlinkUnresponsive = downlinkUnresponsive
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
            legacyFlowObserved=owner?.hasObservedExtractionFlow==true,
            downlinkUnresponsive=downlinkUnresponsive)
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
        currentPreheatSnapshot = preheatSnap
        val displayStatusId = if (!downlinkUnresponsive && preheatSnap.holdingReady && statusId in setOf(
                R.string.auto_preheat_heating,
                R.string.task_shell_machine_preheat_ready,
                R.string.home_boiler_preheat_occupied,
            )) R.string.task_shell_machine_awake else statusId
        val status = if (!downlinkUnresponsive && preheatSnap.isWarming) host.getString(R.string.preheat_nav_status_warming)
            else host.getString(displayStatusId)
        val compactStatus = if (!downlinkUnresponsive && preheatSnap.isWarming) host.getString(R.string.preheat_nav_status_warming)
            else host.getString(SleepPresentation.compactStatus(displayStatusId))
        val coffeeLine = "● $compactStatus"
        val dotColor = when {
            downlinkUnresponsive -> host.getColor(R.color.mobile_danger)
            preheatSnap.isWarming -> StudioPreheatNavPresentation.amberDotColor(HoyiUi.dark(host))
            displayStatusId == R.string.task_shell_machine_awake -> host.getColor(R.color.mobile_success)
            else -> style.muted
        }
        val density = host.resources.displayMetrics.density
        val existingDotColor = (coffeeStatus.text as? Spanned)
            ?.getSpans(0, 1, StatusDotSpan::class.java)
            ?.firstOrNull()?.color
        if (coffeeStatus.text.toString() != coffeeLine || existingDotColor != dotColor) {
            coffeeStatus.text = SpannableString(coffeeLine).apply {
                setSpan(StatusDotSpan(diameterPx = 6.5f * density, color = dotColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            compactCoffeeStatus.text = SpannableString(coffeeLine).apply {
                setSpan(StatusDotSpan(diameterPx = 5.5f * density, color = dotColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val sleepHint=SleepPresentation.hint(owner?.sleepNowState,idle?.sleepStateRaw,(snapshot.coffee as? IdleTelemetry)?.sleepStateRaw)
        val fullHint=sleepHint
        val hint=if (downlinkUnresponsive) null else SleepPresentation.compactHint(sleepHint)
        coffeeHint.visibility=if(hint==null)View.GONE else View.VISIBLE
        if(hint!=null)coffeeHint.text=host.getString(hint)
        coffeeRetry.visibility=if(downlinkUnresponsive || snapshot.coffeeState==DeviceState.READY)View.GONE else View.VISIBLE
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
        if (!downlinkUnresponsive && snapshot.coffeeState != DeviceState.READY &&
            coffeeActionKind in setOf(CoffeeConnectionGuidance.CoffeeActionKind.CONNECT,
                CoffeeConnectionGuidance.CoffeeActionKind.RETRY)) {
            icon(coffeeRetry, if (coffeeActionKind == CoffeeConnectionGuidance.CoffeeActionKind.CONNECT) "new" else "retry")
        } else clearRetryIcon(coffeeRetry)
        coffeeRetry.isEnabled=TaskShellDeviceStatus.canReconnect(snapshot.coffeeState,active)
        coffeeRetry.describe(coffeeName.text.toString()+" · "+status+" · "+coffeeAction)
        val asleep = !downlinkUnresponsive && displayStatusId in setOf(R.string.task_shell_machine_asleep,R.string.sleep_status_last_confirmed)
        sleep.visibility=if(downlinkUnresponsive || snapshot.coffeeState==DeviceState.READY || owner?.sleepNowState in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP,SleepNowTracker.State.UNKNOWN))View.VISIBLE else View.GONE
        retryAfterSleep = asleep
        val sleepAction = when {
            downlinkUnresponsive -> host.getString(R.string.task_shell_action_downlink_retry)
            preheatSnap.isWarming -> host.getString(
                if (mode == TaskNavigationMode.BOTTOM) R.string.preheat_nav_cancel_short else R.string.preheat_nav_cancel,
            )
            asleep -> host.getString(R.string.task_shell_sleep_wake)
            else -> host.getString(R.string.task_shell_action_sleep)
        }
        sleep.label(sleepAction) // Text alone preserves the full label at the actual 104dp rail width.
        val sleepReason = when {
            downlinkUnresponsive -> host.getString(R.string.downlink_unresponsive_dialog_body)
            preheatSnap.isWarming -> null
            asleep -> host.getString(R.string.task_shell_sleep_wake_hint)
            owner?.machineControlAttentionMessage != null -> owner.machineControlAttentionMessage
            owner != null && owner.brewPreparationState != BrewPreparation.State.IDLE && !preheatSnap.holdingReady ->
                host.getString(R.string.task_shell_sleep_preparing_reason)
            else -> null
        }
        sleep.describe(coffeeName.text.toString() + " · " + status + " · " + sleepAction +
            (sleepReason?.let { " · $it" } ?: ""))
        sleep.isEnabled = if (downlinkUnresponsive) !active
            else if (preheatSnap.isWarming) preheatSnap.canCancel
            else if (asleep) owner?.canReconnectAfterSleep == true else owner?.running == true && !active && !settingBusy &&
            (owner.brewPreparationState == BrewPreparation.State.IDLE || preheatSnap.holdingReady) && idle?.sleepStateRaw == 0 &&
            owner.sleepNowState !in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP,
                SleepNowTracker.State.UNKNOWN) && owner.machineControlSafetyMessage == null

        if (!downlinkUnresponsive) {
            dismissDownlinkUnresponsiveDialog()
        }
        if (preheatSnap.isWarming && !downlinkUnresponsive) {
            preheatInfoBody?.text = preheatInfoText(preheatSnap)
        } else {
            dismissPreheatInfoDialog()
        }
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
}
