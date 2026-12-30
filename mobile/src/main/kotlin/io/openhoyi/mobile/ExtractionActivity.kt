package io.openhoyi.mobile

import io.openhoyi.session.MachineWriteRecoveryState

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.util.TypedValue
import android.view.WindowInsets
import android.view.View
import android.widget.*
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.DeviceState
import io.openhoyi.session.StopReason
import java.util.Locale

/** A screen never owns BLE. Only an explicit start-button tap starts a cup; navigation never starts one. */
class ExtractionActivity : ThemedActivity() {
    private val chooseCurveResult = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val id = result.data?.getStringExtra("autoPreheatCurveId")
            val owner = service
            if (id != null && owner != null) {
                val profile = (application as MobileApplication).curves.resolve(id,
                    owner.scaleWeightControlActive, presetSlot)
                profile?.let { owner.useCurveForPreheat(id, it.scaleMode, presetSlot)?.let { message ->
                    PreheatToast.show(this, message)
                } }
            }
            render()
        }
    }
    private val visual by lazy { ExtractionHistoryVisualStyle(this) }
    private val style get() = visual.palette
    private val readoutGroups = mutableMapOf<TextView, HistoryQuantity>()
    internal lateinit var feedbackUi: BrewFeedbackDialog
        private set
    private val machineAlarms by lazy { MachineAlarms(this) }
    private val presetSlot: Int by lazy { intent.getIntExtra(PresetSlots.EXTRA_SLOT, 7).takeIf { it in 1..5 } ?: 7 }
    private var service: MobileService? = null
    private var bound = false
    private var visible = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var curveSummary: TextView
    private lateinit var overviewHeading: TextView
    private lateinit var recipeSummary: TaskRecipeSummary
    private lateinit var deviceSummary: TextView
    private lateinit var shotSummary: TextView
    private lateinit var readiness: TextView
    private lateinit var automaticReview: ShotReviewToolEntry
    private lateinit var reviewToolsButton: View
    private var automaticReviewId: String? = null
    private var unbindAutomaticReview: (() -> Unit)? = null
    private var stopDefaultBeanObserver: (() -> Unit)? = null
    private var automaticReviewDialog: AlertDialog? = null
    private lateinit var chooseCurve: Button
    private lateinit var connectDevices: Button
    private lateinit var detailsButton: Button
    private var toolsDialog: AlertDialog? = null
    private var toolsPanel: ExtractionToolsDialog? = null
    private lateinit var chooseBeans: Button
    private lateinit var live: TextView
    private lateinit var elapsedValue: TextView
    private lateinit var pressureValue: TextView
    private lateinit var scaleReadout: ExtractionScaleReadoutView
    private lateinit var weightValue: TextView
    private lateinit var quantityLabel: TextView
    private lateinit var temperatureValue: TextView
    private lateinit var waterValue: TextView
    private lateinit var preparationTools: LinearLayout
    private lateinit var preparationSummary: TextView
    private lateinit var flowValue: TextView
    private lateinit var weightTarget: TextView
    private lateinit var preparationStatus: TextView
    private lateinit var notificationStatus: TextView
    private lateinit var alarmStatus: TextView
    private lateinit var preheatRecoveryBanner: LinearLayout
    private lateinit var preheatRecoveryMessage: TextView
    private lateinit var missingScaleBanner: LinearLayout
    private lateinit var missingScaleMessage: TextView
    private lateinit var missingScaleConnectButton: Button
    private var lastPreheatRecoveryFeedback: String? = null
    private lateinit var chart: ExtractionOverlayView
    private lateinit var referenceStatus: TextView
    private lateinit var traceCurve: TextView
    private lateinit var referenceChoice: Button
    private lateinit var stageTargets: TextView
    private var referenceId: String? = null
    private var referenceCurveId: String? = null
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var prepare: Button
    private lateinit var cancelPrepare: Button
    private lateinit var chartHost: FrameLayout
    private lateinit var compactClock: TextView
    private lateinit var compactGuidance: TextView
    private lateinit var compactIdentity: TextView
    private lateinit var compactBean: TextView
    private lateinit var compactBeanRipple: android.graphics.drawable.Drawable
    private lateinit var beanQuickAction: ExtractionBeanQuickActionView
    private lateinit var compactBeanBinder: ExtractionHeaderBeanBinder
    private var appliedStartSurface: Pair<Boolean, Boolean>? = null
    private lateinit var identityRow: ExtractionIdentityRow
    private lateinit var pendingRecipeLabel: PendingRecipeLabel
    private lateinit var headerWords: LinearLayout
    private lateinit var pageHeader: LinearLayout
    private lateinit var liveHeading: TextView
    private lateinit var modeBadge: TextView
    // Chrome compaction must not depend on height that this same chrome consumes.
    // The workspace independently uses its actual remaining width and height.
    private val compactChrome get() = resources.configuration.screenWidthDp < 840
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as MobileService.LocalBinder).service
            render()
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null; render() }
        override fun onBindingDied(name: ComponentName) { release(); render() }
    }
    private val refresh = object : Runnable {
        override fun run() { render(); if (visible) handler.postDelayed(this, 250) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectRoot(TaskDestination.BREW, extraction = true)) return
        referenceId = savedInstanceState?.getString("referenceShotId")
        feedbackUi = BrewFeedbackDialog(this, savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.page)
            this@ExtractionActivity.installPageBackdrop(this, style.page)
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        pageHeader = HoyiUi.header(this, content, getString(R.string.extraction_title),
            if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_subtitle) else null)
        style.styleHeader(pageHeader)
        pageHeader.removeViewAt(0)
        compactIdentity = style.text("", TaskProductVisualStyle.Type(14, 500, 20), "product/extraction/identity").apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        compactBeanRipple = android.graphics.drawable.InsetDrawable(
            android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(style.selected),
                null,
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.WHITE)
                    cornerRadius = dp(8).toFloat()
                },
            ),
            0, dp(6), 0, dp(6),
        )
        compactBean = style.text("", TaskProductVisualStyle.Type(12, 400, 18), "product/extraction/bean", secondary = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(4), 0)
            visibility = View.GONE
        }
        identityRow = ExtractionIdentityRow(this, compactIdentity, compactBean, dp(6))
        compactClock = style.text("", TaskProductVisualStyle.auxiliary, "product/extraction/clock")
        compactGuidance = style.text("", TaskProductVisualStyle.auxiliary, "product/extraction/inline-guidance", true)
        headerWords = object : LinearLayout(this) {
            init { gravity = android.view.Gravity.CENTER_VERTICAL; isBaselineAligned = false }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                compactClock.measure(natural, natural); compactGuidance.measure(natural, natural)
                val available = View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                val stacked = available < dp(112) + compactClock.measuredWidth + compactGuidance.measuredWidth + dp(16)
                orientation = if (stacked) VERTICAL else HORIZONTAL
                listOf<View>(identityRow, compactClock, compactGuidance).forEachIndexed { index, child ->
                    val width = if (stacked) -1 else if (index == 0) 0 else -2
                    val weight = if (!stacked && index == 0) 1f else 0f
                    val gap = if (!stacked && index > 0) dp(8) else 0
                    val current = child.layoutParams as LayoutParams
                    if (current.width != width || current.weight != weight || current.marginStart != gap)
                        child.layoutParams = LayoutParams(width, -2, weight).apply { marginStart = gap }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        listOf<View>(identityRow, compactClock, compactGuidance).forEach { headerWords.addView(it) }
        pageHeader.addView(headerWords, 0, LinearLayout.LayoutParams(0, -2, 1f))
        pageHeader.minimumHeight = dp(48)
        pageHeader.tag = "product/extraction/header"
        // Secondary prose remains available in a details dialog, not in the plot's height budget.
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        overviewHeading = HoyiUi.label(this, details, getString(R.string.extraction_overview), 17, true)
        modeBadge = text(details, getString(R.string.extraction_mock_subtitle), 12)
        shotSummary = text(details, getString(R.string.extraction_shot_initial), 13)
        liveHeading = text(details, getString(R.string.extraction_live_data), 15)
        live = text(details, "", 13)
        weightTarget = text(details, "", 14)
        referenceStatus = text(details, getString(R.string.reference_off), 13)
        traceCurve = text(details, "", 13)
        stageTargets = text(details, "", 13)
        readiness = text(content, getString(R.string.extraction_waiting_service), 14, true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val workspace = TaskExtractionWorkspace(this, visual)
        content.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = 0 })
        val plotColumn = workspace.primaryBody
        val sidePanel = workspace.secondaryBody.apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        style.add(sidePanel, style.text(getString(R.string.task_extraction_supporting), TaskProductVisualStyle.auxiliary, secondary = true))
        curveSummary = text(sidePanel, getString(R.string.extraction_curve_initial), 16, true).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "full-text-details"
            style.apply(this, TaskProductVisualStyle.title); setPadding(0, dp(16), 0, dp(16))
        }
        recipeSummary = TaskRecipeSummary(this, visual)
        sidePanel.addView(recipeSummary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
        deviceSummary = text(sidePanel, getString(R.string.extraction_devices_initial), 14)
        val metrics = TaskLiveReadouts(this, visual)
        // Detached legacy readouts remain source inputs; the chart owns the visible metric strip.
        fun reading(label: String, quantity: Boolean = false): TextView {
            val cell = style.column("product/extraction/" + if (quantity) "quantity-cell" else "elapsed-cell")
            metrics.addView(cell)
            val heading = style.text(label, TaskProductVisualStyle.auxiliary, secondary = true)
            style.add(cell, heading)
            if (quantity) quantityLabel = heading
            val group = HistoryQuantity(this, visual, if (quantity) "product/extraction/quantity" else "product/extraction/elapsed", focus = true)
            style.add(cell, group, 8)
            return group.number.also { readoutGroups[it] = group }
        }
        elapsedValue = reading(getString(R.string.task_extraction_elapsed))
        weightValue = reading(getString(R.string.task_extraction_water), quantity = true)
        val secondaryReadings = style.row("product/extraction/readouts-support")
        metrics.addView(secondaryReadings)
        fun supportReading(label: Int, id: String): TextView {
            val row = style.row("$id/cell").apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            secondaryReadings.addView(row, LinearLayout.LayoutParams(-2, -2))
            row.addView(style.text(getString(label), TaskProductVisualStyle.auxiliary, "$id/label", true),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            val group = HistoryQuantity(this, visual, id, large = false)
            row.addView(group)
            return group.number.also { readoutGroups[it] = group }
        }
        pressureValue = supportReading(R.string.task_chart_pressure, "product/extraction/pressure")
        waterValue = supportReading(R.string.task_chart_water, "product/extraction/water")
        temperatureValue = supportReading(R.string.task_chart_temperature, "product/extraction/temperature")
        flowValue = text(details, "", 14)
        chartHost = FrameLayout(this).apply { tag = "product/extraction/chart-host" }
        chart = ExtractionOverlayView(this, visual).apply {
            tag = "product/extraction/chart"; background = style.shape(style.surface)
            liveCompactChrome = true
        }
        chartHost.addView(chart, FrameLayout.LayoutParams(-1, -1))
        // One shared 96dp budget: identity above metrics, pressure dial on their right.
        content.removeView(pageHeader)
        chartHost.addView(pageHeader, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP).apply { marginEnd = dp(128) })
        pageHeader.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> chart.liveHeaderHeightPx = pageHeader.height }
        val chartTools = Button(this).apply {
            text = getString(R.string.task_tools); contentDescription = text
            tag = "product/extraction/chart-tools"
            style.button(this, outline = true)
            minimumWidth = dp(48); minimumHeight = dp(48)
            setOnClickListener { showTools() }
        }
        reviewToolsButton = chartTools
        automaticReview = ShotReviewToolEntry(this, chartTools, style)
        pageHeader.addView(chartTools, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        plotColumn.addView(chartHost, LinearLayout.LayoutParams(-1, 0, 1f))
        workspace.onPrimarySpaceAvailable = { _, height ->
            maxOf((dp(260) * resources.configuration.fontScale).toInt(), (height * .70f).toInt())
        }
        val toolbar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sidePanel.addView(toolbar)
        fun compact(parent: LinearLayout, title: String, action: () -> Unit): Button =
            HoyiUi.button(this, parent, title, action = action).apply {
                style.button(this)
                minHeight = dp(48); minimumHeight = dp(48)
                layoutParams = if (parent.orientation == LinearLayout.VERTICAL)
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                else LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) }
            }
        chooseCurve = compact(toolbar, getString(R.string.extraction_choose_curve)) { chooseCurveResult.launch(Intent(this, CurveActivity::class.java)) }
        connectDevices = compact(toolbar, getString(R.string.extraction_connect_devices)) {
            startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        chooseBeans = compact(toolbar, getString(R.string.dose_title)) { startActivity(Intent(this, BeanPreparationActivity::class.java)) }
        val referenceTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sidePanel.addView(referenceTools, LinearLayout.LayoutParams(-1, -2))
        preparationTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sidePanel.addView(preparationTools, LinearLayout.LayoutParams(-1, -2))
        referenceChoice = compact(referenceTools, getString(R.string.reference_choose)) { chooseReference() }
        detailsButton = compact(referenceTools, getString(R.string.extraction_overview)) {
            val info = listOf(curveSummary, deviceSummary, readiness, shotSummary, live, flowValue, weightTarget, traceCurve, stageTargets, referenceStatus)
                .map { it.text.toString() }.filter { it.isNotBlank() }.joinToString("\n\n") +
                "\n\n" + recipeSummary.text + "\n\n" + getString(R.string.live_cup_flow_source)
            AlertDialog.Builder(this).setTitle(getString(R.string.extraction_overview)).setMessage(info)
                .setPositiveButton(android.R.string.ok, null).show()
        }
        style.button(detailsButton)
        curveSummary.setOnLongClickListener { detailsButton.performClick(); true }
        prepare = compact(preparationTools, getString(R.string.extraction_prepare_button)) { confirmPrepare() }
        cancelPrepare = compact(preparationTools, getString(R.string.extraction_cancel_prepare)) { service?.cancelBrewPreparation()?.let(::toast); render() }
        preparationSummary = text(sidePanel, "", 12).apply { visibility = View.GONE }
        // These can describe UNKNOWN writes or stale alarms. Keep them outside the
        // tools panel so longer translations cannot push a safety message offscreen.
        preparationStatus = text(content, getString(R.string.extraction_prepare_initial), 12)
        notificationStatus = text(content, "", 12)
        alarmStatus = text(content, getString(R.string.home_alarm_initial), 13).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        }
        // Safety messages remain fixed and full-width, outside the scrolling tools.
        listOf(preparationStatus, notificationStatus, alarmStatus).forEach { status ->
            content.removeView(status)
            content.addView(status, content.indexOfChild(workspace))
        }
        preheatRecoveryBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "product/extraction/preheat-recovery"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1), visual.warningBorder)
                cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
            preheatRecoveryMessage = TextView(this@ExtractionActivity).apply {
                text = getString(R.string.machine_recovery_brew_wait)
                textSize = 13f
                setTextColor(visual.warningInk)
            }
            addView(preheatRecoveryMessage, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(this@ExtractionActivity).apply {
                text = getString(R.string.home_recovery_clear)
                contentDescription = getString(R.string.home_recovery_button)
                tag = "product/extraction/preheat-recovery-clear"
                isAllCaps = false
                textSize = 13f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(10), dp(4), dp(6), dp(4))
                setOnClickListener {
                    val active = service
                    if (active?.dismissUnconfirmedWriteReminder() == true) {
                        lastPreheatRecoveryFeedback = null
                        render()
                        return@setOnClickListener
                    }
                    AlertDialog.Builder(this@ExtractionActivity)
                        .setTitle(getString(R.string.home_recovery_preheat_title))
                        .setMessage(getString(R.string.home_recovery_preheat_message))
                        .setPositiveButton(getString(R.string.home_recovery_clear)) { _, _ ->
                            active?.acknowledgeManualSafety()
                            lastPreheatRecoveryFeedback = if (active?.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT) {
                                active.snapshot.messageForDisplay { id, args -> getString(id, *args) }.takeIf { it.isNotBlank() }
                            } else null
                            render()
                        }
                        .setNegativeButton(getString(R.string.machine_settings_cancel), null)
                        .show()
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        content.addView(preheatRecoveryBanner, content.indexOfChild(workspace),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        missingScaleBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "product/extraction/missing-scale"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1), visual.warningBorder)
                cornerRadius = dp(10).toFloat()
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            missingScaleMessage = TextView(this@ExtractionActivity).apply {
                textSize = 13f
                setTextColor(visual.warningInk)
            }
            addView(missingScaleMessage, LinearLayout.LayoutParams(0, -2, 1f))
            missingScaleConnectButton = Button(this@ExtractionActivity).apply {
                text = getString(R.string.extraction_missing_scale_connect_action)
                tag = "product/extraction/missing-scale-connect"
                isAllCaps = false
                textSize = 13f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(10), dp(4), dp(6), dp(4))
                setOnClickListener {
                    startActivity(Intent(this@ExtractionActivity, ScaleActivity::class.java))
                }
            }
            addView(missingScaleConnectButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        content.addView(missingScaleBanner, content.indexOfChild(workspace),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        val actionDock = TaskActionDock(this, edgeInsetDp = 0)
        workspace.setFooter(actionDock)
        scaleReadout = ExtractionScaleReadoutView(this, visual)
        actionDock.addView(scaleReadout, LinearLayout.LayoutParams(-1, -2))
        pendingRecipeLabel = PendingRecipeLabel(style)
        actionDock.addView(pendingRecipeLabel, LinearLayout.LayoutParams(-1, -2))
        beanQuickAction = ExtractionBeanQuickActionView(
            context = this,
            style = style,
            visual = visual,
            minHeightPx = dp(56),
            cornerRadiusDp = if (style.studio) 14 else 12,
            compact = true,
        )
        compactBeanBinder = ExtractionHeaderBeanBinder(
            activity = this,
            beanView = compactBean,
            plainRipple = compactBeanRipple,
            quickActionView = beanQuickAction,
            style = style,
            visual = visual,
            isLocked = {
                service?.let {
                    ExtractionNavigationLock.isLocked(it.shotState, it.manualShotActive, it.scalePreflight)
                } == true
            },
            onRefresh = { if (!isFinishing && !isDestroyed) render() },
        )
        val primaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        primaryRow.addView(beanQuickAction, LinearLayout.LayoutParams(-2, -1))
        val primarySlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        primaryRow.addView(primarySlot, LinearLayout.LayoutParams(0, -2, 1f))
        actionDock.addView(primaryRow, LinearLayout.LayoutParams(-1, -2))
        start = HoyiUi.button(this, primarySlot, getString(R.string.extraction_start), primary = true) { startSelectedCurve() }
        (start.layoutParams as LinearLayout.LayoutParams).setMargins(0, 0, 0, 0)
        stop = HoyiUi.button(this, primarySlot, getString(R.string.extraction_stop), danger = true) {
            service?.stopShot(); render()
        }.apply {
            setTextColor(getColor(android.R.color.white))
            background = HoyiUi.shape(this@ExtractionActivity, R.color.mobile_stop_button, 10)
            visibility = View.GONE
        }
        (stop.layoutParams as LinearLayout.LayoutParams).setMargins(0, 0, 0, 0)
        listOf(deviceSummary, preparationSummary, referenceStatus, shotSummary, live, traceCurve, stageTargets, weightTarget).forEach {
            style.apply(it, TaskProductVisualStyle.auxiliary, true)
        }
        listOf(readiness, preparationStatus, notificationStatus, alarmStatus).forEach {
            style.apply(it, TaskProductVisualStyle.auxiliary)
            it.setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        style.button(start, primary = true); start.tag = "product/extraction/start"
        visual.stopButton(stop); stop.tag = "product/extraction/stop"
        actionDock.tag = "product/extraction/actions"; actionDock.setPadding(dp(16), dp(8), dp(16), 0)
        TaskPageFrame.install(this, root, style)
        render()
    }
    override fun onStart() {
        if (redirectedRoot) { super.onStart(); return }
        feedbackUi.start()
        super.onStart(); visible = true
        if (!bound) bound = bindService(Intent(this, MobileService::class.java), connection, 0)
        stopDefaultBeanObserver?.invoke()
        stopDefaultBeanObserver = (application as MobileApplication).defaultBeanPreferences.observe {
            handler.post { if (visible && !isFinishing && !isDestroyed) render() }
        }
        handler.post(refresh)
        if (!BuildConfig.MOCK_MODE) requestSafetyNotificationsOnce()
    }
    override fun onStop() {
        automaticReviewDialog?.dismiss(); automaticReviewDialog = null
        if (redirectedRoot) { super.onStop(); return }
        if (!isChangingConfigurations) service?.leaveAutoPreheat()?.let { PreheatToast.show(this, it) }
        feedbackUi.leave(isChangingConfigurations)
        visible = false; handler.removeCallbacks(refresh)
        toolsDialog?.dismiss(); toolsDialog = null; toolsPanel = null
        unbindAutomaticReview?.invoke(); unbindAutomaticReview = null; automaticReviewId = null
        stopDefaultBeanObserver?.invoke(); stopDefaultBeanObserver = null
        if (::automaticReview.isInitialized) automaticReview.clearMenu()
        if (::compactBeanBinder.isInitialized) compactBeanBinder.release()
        release(); super.onStop()
    }
    private fun showTools() {
        if (toolsDialog?.isShowing == true) return
        val sources = linkedMapOf(
            "choose-curve" to chooseCurve,
            "connect-devices" to connectDevices,
            "choose-beans" to chooseBeans,
            "reference-choice" to referenceChoice,
            "overview" to detailsButton,
            "prepare" to prepare,
            "cancel-prepare" to cancelPrepare,
        )
        lateinit var panel: ExtractionToolsDialog
        panel = ExtractionToolsDialog(
            activity = this,
            style = style,
            visual = visual,
            sources = sources,
            showStatusEntry = false,
            onStatusClick = null,
            onActionClick = { _, original ->
                if (original.isEnabled) {
                    toolsDialog?.dismiss()
                    original.performClick()
                }
            },
            automaticReview = automaticReview,
            onReviewClick = { review ->
                val id = automaticReviewId
                if (id != null && service?.chartTraceIdentity == id) {
                    toolsDialog?.dismiss()
                    automaticReviewDialog?.dismiss()
                    automaticReviewDialog = showShotReviewDetails(this, review)
                }
            },
            onDismissed = {
                if (toolsPanel === panel) {
                    toolsPanel = null
                    toolsDialog = null
                    automaticReview.clearMenu()
                }
            },
        )
        toolsPanel = panel
        toolsDialog = panel.dialog
        panel.syncActions { original ->
            original.visibility == View.VISIBLE && (original.parent as? View)?.visibility != View.GONE
        }
    }
    private fun release() { if (bound) { unbindService(connection); bound = false }; service = null }
    private fun notificationsAllowed(): Boolean = BuildConfig.MOCK_MODE || Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun requestSafetyNotificationsOnce() {
        if (notificationsAllowed()) return
        val prefs = getSharedPreferences("safety", MODE_PRIVATE)
        if (prefs.getBoolean("asked_for_notifications", false)) return
        prefs.edit().putBoolean("asked_for_notifications", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATIONS) render()
    }
    private fun selected(): CurveLibraryItem? {
        val library = (application as MobileApplication).curves
        val id = if (presetSlot == 7) getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        else PresetSlots.curveId(presetSlot, getSharedPreferences("presets", MODE_PRIVATE)
            .getString(PresetSlots.key(presetSlot), null), library)
        return id?.let(library::find)
    }
    private fun confirmStartWithoutScale(expected: CurveProfile, warning: MissingScaleFallback.Warning) {
        val owner = service ?: return
        AppDialog.show(AlertDialog.Builder(this)
            .setTitle(getString(R.string.extraction_missing_scale_dialog_title))
            .setMessage(getString(
                R.string.extraction_missing_scale_dialog_message,
                number(warning.targetHundredthsGram),
                warning.fallbackWaterMl,
            ))
            .setPositiveButton(getString(R.string.extraction_missing_scale_connect_action)) { _, _ ->
                startActivity(Intent(this, ScaleActivity::class.java))
                render()
            }
            .setNeutralButton(getString(R.string.extraction_missing_scale_continue_action)) { _, _ ->
                if (service !== owner || !visible) {
                    toast(getString(R.string.service_unavailable))
                    return@setNeutralButton
                }
                val library = (application as MobileApplication).curves
                val current = selected()?.let {
                    library.resolve(it.id, owner.scaleWeightControlActive, presetSlot)
                }
                if (current != expected) {
                    toast(getString(R.string.extraction_choose_startable))
                } else {
                    owner.startShot(expected.id, expected.scaleMode, presetSlot)?.let(::toast)
                }
                render()
            }
            .setNegativeButton(getString(R.string.machine_settings_cancel), null)
            .create())
    }
    private fun startSelectedCurve() {
        val owner = service ?: run { toast(getString(R.string.service_unavailable)); return }
        val library = (application as MobileApplication).curves
        val item = selected()
        val profile = item?.let { library.resolve(it.id, owner.scaleWeightControlActive, presetSlot) }
        val blocked = owner.extractionStartBlock(profile, item != null && profile == null)
        if (!ExtractionStartAction.permit(blocked, ::toast)) { render(); return }
        requireNotNull(profile)
        owner.studioStartBlock(profile)?.let { block ->
            if (!owner.machineBrewSettingsAvailable) owner.refreshBrewSettingsIfStale()
            if(DirectExtractionStart.offerPreheat(owner.studioStartReason(profile),
                    owner.currentCorrectedBrewTemperature(),profile.temperatureC))confirmPrepare(profile)
            else toast(block)
            render();return
        }
        val missingScale = MissingScaleFallback.warningFor(
            item, profile, owner.snapshot.scaleState,
            scaleWeightControlActive = owner.scaleWeightControlActive,
        )?.takeIf { it.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED }
        if (missingScale != null) {
            confirmStartWithoutScale(profile, missingScale)
            render()
            return
        }
        // The service resolves this exact selected identity/slot and rechecks scale mode and
        // dispatch safety. No request survives navigation, binding, resume or dialog dismissal.
        owner.startShot(profile.id,profile.scaleMode,presetSlot)?.let(::toast)
        render()
    }
    private fun confirmPrepare(expected:CurveProfile?=null) {
        val owner = service ?: return
        val profile = selected()?.let {
            (application as MobileApplication).curves.resolve(it.id,
                owner.scaleWeightControlActive, presetSlot)
        } ?: run { toast(getString(R.string.extraction_choose_startable)); return }
        if(expected!=null && expected!=profile) {toast(getString(R.string.extraction_choose_startable));return}
        val corrected = owner.currentCorrectedBrewTemperature()
        val current = corrected?.let { number(it) + " °C" } ?: getString(R.string.settings_unknown)
        AlertDialog.Builder(this).setTitle(if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_prepare_title) else getString(R.string.extraction_real_prepare_title))
            .setMessage(getString(R.string.extraction_prepare_message, current, profile.temperatureC.toString()) +
                if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_prepare_effect)
                else getString(R.string.extraction_real_prepare_effect))
            .setPositiveButton(if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_prepare_start) else getString(R.string.extraction_real_prepare_start)) { _, _ ->
                if(service!==owner || !visible) {toast(getString(R.string.service_unavailable));return@setPositiveButton}
                val current=selected()?.let { (application as MobileApplication).curves.resolve(it.id,
                    owner.scaleWeightControlActive,presetSlot) }
                if(current!=profile)toast(getString(R.string.extraction_choose_startable))
                else owner.prepareBrew(profile.id, profile.scaleMode, presetSlot)?.let(::toast)
                render()
            }
            .setNegativeButton(getString(R.string.machine_settings_cancel), null).show()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        if (redirectedRoot) { super.onSaveInstanceState(outState); return }
        feedbackUi.save(outState)
        outState.putString("referenceShotId",referenceId)
        super.onSaveInstanceState(outState)
    }
    private fun render() {
        if (!::readiness.isInitialized) return
        feedbackUi.update(service, visible)
        val owner = service
        val snapshot = owner?.snapshot ?: MobileSnapshot()
        val state = owner?.shotState ?: ExtractionState.IDLE
        val startObservation = owner?.shotStartObservation.takeIf {
            state == ExtractionState.STARTING || state == ExtractionState.RUNNING
        }
        val now = MobileMonotonicClock.elapsedRealtime()
        val frame = LiveTelemetry.machine(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, now)
        val displayState = ExtractionStartObservationPresentation.displayState(state, startObservation,
            requiresStartObservation = owner?.usesAutomaticBoilerSettingsSync == true,
            legacyFlowObserved = owner?.hasObservedExtractionFlow == true)
        val statusLabel = shotLabel(displayState)
        val active=owner?.manualShotActive==true || state in setOf(ExtractionState.STARTING,
            ExtractionState.RUNNING,ExtractionState.STOP_REQUESTED)
        pageHeader.visibility = View.VISIBLE
        chart.compactRunningExplanation = active
        modeBadge.visibility = if (active && compactChrome && BuildConfig.MOCK_MODE) View.VISIBLE else View.GONE
        liveHeading.visibility = if (active && compactChrome) View.GONE else View.VISIBLE
        shotSummary.visibility = if (active && compactChrome) View.GONE else View.VISIBLE
        overviewHeading.visibility=if(active) View.GONE else View.VISIBLE
        // Running cups still need an identity and live connection context in the supporting pane.
        curveSummary.visibility = View.VISIBLE
        deviceSummary.visibility = View.VISIBLE
        chooseBeans.visibility=if(active) View.GONE else View.VISIBLE
        val item = selected()
        val library = (application as MobileApplication).curves
        val weightControlActive = owner?.scaleWeightControlActive == true
        val profile = item?.let { library.resolve(it.id, weightControlActive, presetSlot) }
        val blocked = if (owner == null) getString(R.string.service_unavailable)
            else owner.extractionStartBlock(profile, item != null && profile == null)
        val unknownAdvice = if (state == ExtractionState.OUTCOME_UNKNOWN && snapshot.coffeeState != io.openhoyi.session.DeviceState.READY)
            getString(R.string.extraction_disconnect_advice_suffix) else
            owner?.manualSafetyMessage?.let { "\n$it" }.orEmpty()
        val studio = snapshot.settings?.flags?.and(0x04) == 0x04
        val corrected = owner?.currentCorrectedBrewTemperature()
        val temperatureReady = profile != null && corrected != null &&
            BrewPreparation.isAtTarget(corrected, profile.temperatureC)
        val preparation = owner?.brewPreparationState ?: BrewPreparation.State.IDLE
        val studioBlocked = if (owner != null && profile != null) owner.studioStartBlock(profile) else null
        val quietSettingsSync = owner?.machineSettingsSyncPending == true
        val studioReadinessBlock = studioBlocked.takeUnless { quietSettingsSync && owner?.machineBrewSettingsAvailable == false }
        val attention = owner?.machineControlAttentionMessage
        val readinessBlock = if (owner == null) blocked
            else owner.extractionReadinessMessage(profile, item != null && profile == null)
        val settingBusy = owner?.blockingSettingWriteState in setOf(
            SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)
        val sleepBusy = owner?.sleepNowState in setOf(SleepNowTracker.State.WRITING,
            SleepNowTracker.State.WAITING_ASLEEP)
        val slotLabel = if (presetSlot == 7) "" else getString(R.string.extraction_slot_suffix, presetSlot.toString())
        val observedCup = owner?.chartPoints?.isNotEmpty() == true || active || state == ExtractionState.OUTCOME_UNKNOWN
        val displayCurve = if (observedCup) owner?.chartCurveId?.let(library::find) else item
        val recipe = if (observedCup) owner?.activeShotRecipe?.forTrace(owner.chartTraceIdentity)
            else profile?.let { ShotRecipeSnapshot.capture("preview", it) }
        val displayCurveName = recipe?.name ?: displayCurve?.name ?: getString(if (observedCup) {
            if (owner?.chartCurveId == "manual") R.string.extraction_manual_label else R.string.profiles_missing
        } else R.string.extraction_unselected)
        val elapsed = (frame as? ExtractionTelemetry)?.takeUnless { it.brewWait }?.elapsedSeconds
        val elapsedText = elapsed?.let { String.format(Locale.ROOT, "%02d:%02d", it / 60, it % 60) } ?: "—"
        curveSummary.show(getString(R.string.extraction_curve_summary, displayCurveName,
            if (observedCup) "" else slotLabel))
        val app = application as MobileApplication
        val cupNotes = if (observedCup) owner?.chartTraceIdentity?.let {
            app.journalResult.getOrNull()?.find(it)?.notes
        } else null
        val currentPreparation = app.beanPreparationResult.getOrNull()?.current()
        val claimedCupDose = if (observedCup) currentPreparation?.takeIf {
            it.shotId != null && it.shotId == owner?.chartTraceIdentity
        } else null
        val preparedDose = if (!active) currentPreparation?.takeIf { it.shotId == null } else null
        val readyPreparedDose = preparedDose?.takeIf { it.isReadyForBrew }
        val effectiveBeanState = if (!active) app.effectiveBeanState(includeExplicitPending = true)
            else DefaultBeanResolver.EffectiveBeanState.None
        val defaultReadyBean = effectiveBeanState as? DefaultBeanResolver.EffectiveBeanState.DefaultReady
        val suppressIdleCupBean = !active && (
            effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultArchived ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultMissing
            )
        val cupBeanId = cupNotes?.beanId?.takeIf { it.isNotBlank() } ?: claimedCupDose?.beanId
        val cupBeanName = cupNotes?.let { n ->
            n.beanName?.takeIf { it.isNotBlank() }?.let { app.beanDisplayNameFor(n.beanId, it) }
        } ?: claimedCupDose?.let { app.beanDisplayNameFor(it.beanId, it.beanName) }
        val cupDoseMg = cupNotes?.doseMg ?: claimedCupDose?.amountMg
        val shownBeanName = when {
            suppressIdleCupBean -> null
            !active && readyPreparedDose != null -> app.beanDisplayNameFor(readyPreparedDose.beanId, readyPreparedDose.beanName)
            !active && defaultReadyBean != null -> defaultReadyBean.beanName
            else -> cupBeanName ?: readyPreparedDose?.let { app.beanDisplayNameFor(it.beanId, it.beanName) }
        }
        val shownDoseMg = when {
            suppressIdleCupBean -> null
            !active && readyPreparedDose != null -> readyPreparedDose.amountMg
            !active && defaultReadyBean != null -> defaultReadyBean.doseMg
            else -> cupDoseMg ?: readyPreparedDose?.amountMg
        }
        recipeSummary.present(linkedMapOf(
            R.string.task_recipe_temperature to recipe?.temperatureC?.let { "$it °C" },
            R.string.task_recipe_target to recipe?.let {
                if (it.targetHundredthsGram > 0) "${number(it.targetHundredthsGram)} g" else getString(R.string.extraction_no_weight_target)
            },
            R.string.journal_bean to shownBeanName,
            R.string.task_recipe_dose to shownDoseMg?.let { "${BeanQuantity.formatGrams(it)} g" },
        ))
        deviceSummary.show(getString(R.string.extraction_device_summary, DeviceStatusText.label(this, snapshot.coffeeState), DeviceStatusText.scaleLabel(this, snapshot.scaleState, snapshot.scaleNonGramUnit)))
        val manualOutcome = owner?.manualTerminalOutcome
        val shownShotLabel = when {
            owner?.manualShotActive == true -> getString(R.string.extraction_manual_label)
            manualOutcome == ManualShotPresentationGate.Outcome.ENDED -> shotLabel(ExtractionState.ENDED_OBSERVED)
            manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN -> shotLabel(ExtractionState.OUTCOME_UNKNOWN)
            manualOutcome == ManualShotPresentationGate.Outcome.DISCARDED -> getString(R.string.extraction_manual_label)
            owner?.scalePreflight == true -> getString(R.string.extraction_preflight_label)
            else -> statusLabel
        }
        val stopSuffix = owner?.stopReason?.takeUnless { owner.chartCurveId == "manual" }
            ?.let { getString(R.string.extraction_stop_reason_suffix, stopLabel(it)) }.orEmpty()
        shotSummary.show(getString(R.string.extraction_shot_summary, shownShotLabel, stopSuffix))
        val guidance = when {
            owner?.manualShotActive == true -> getString(R.string.extraction_manual_guidance)
            manualOutcome == ManualShotPresentationGate.Outcome.ENDED -> getString(R.string.extraction_ended_guidance)
            manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN -> getString(R.string.extraction_unknown_guidance)
            manualOutcome == ManualShotPresentationGate.Outcome.DISCARDED -> ""
            owner?.scalePreflight == true -> getString(R.string.extraction_preflight_guidance)
            startObservation == io.openhoyi.session.ShotStartObservation.NOT_CONFIRMED -> getString(R.string.extraction_start_no_observation_guidance)
            displayState == ExtractionState.STARTING -> getString(R.string.extraction_starting_guidance)
            displayState == ExtractionState.RUNNING -> getString(R.string.extraction_running_guidance)
            state == ExtractionState.STOP_REQUESTED -> getString(R.string.extraction_stopping_guidance)
            state == ExtractionState.OUTCOME_UNKNOWN -> getString(R.string.extraction_unknown_guidance)
            state == ExtractionState.ENDED_OBSERVED -> getString(R.string.extraction_ended_guidance)
            else -> attention ?: readinessBlock ?: studioReadinessBlock ?: getString(R.string.extraction_ready_guidance)
        }
        val reviewId = owner?.chartTraceIdentity?.takeIf { observedCup && !active && owner.manualShotActive != true }
        if (reviewId != automaticReviewId) {
            automaticReviewDialog?.dismiss()
            automaticReviewDialog = null
            unbindAutomaticReview?.invoke()
            unbindAutomaticReview = reviewId?.let { id ->
                (application as MobileApplication).shotReviews.observe(reviewToolsButton, id, automaticReview::present)
            }
            automaticReviewId = reviewId
        }
        readiness.show(guidance + unknownAdvice)
        // Only ordinary, complete guidance shares the compact chrome. Every warning keeps its full row.
        val inlineGuidance = owner?.manualShotActive != true && manualOutcome == null && owner?.scalePreflight != true &&
            unknownAdvice.isEmpty() && attention == null &&
            preparation == BrewPreparation.State.IDLE && !sleepBusy &&
            (displayState == ExtractionState.RUNNING || state == ExtractionState.ENDED_OBSERVED ||
                state == ExtractionState.IDLE && readinessBlock == null && studioReadinessBlock == null)
        compactIdentity.show(displayCurveName)
        compactIdentity.contentDescription = displayCurveName
        val navigationLocked = service?.let {
            ExtractionNavigationLock.isLocked(it.shotState, it.manualShotActive, it.scalePreflight)
        } == true
        val canOpenBeanPrep = !active && !navigationLocked
        compactBeanBinder.bind(
            app = app,
            active = active,
            observedCup = observedCup,
            canOpenBeanPrep = canOpenBeanPrep,
            nextPreparedDose = preparedDose,
            cupBeanId = cupBeanId,
            cupBeanName = cupBeanName,
            cupDoseMg = cupDoseMg,
            preferredBatchId = claimedCupDose?.batchId,
            effectiveBeanState = effectiveBeanState,
        )
        compactClock.show((if (inlineGuidance) "" else shownShotLabel + " · ") + elapsedText +
            if (BuildConfig.MOCK_MODE) " · Mock" else "")
        compactClock.contentDescription = compactClock.text.toString() +
            if (BuildConfig.MOCK_MODE) " · " + getString(R.string.extraction_mock_subtitle) else ""
        compactGuidance.show(if (inlineGuidance) guidance else "")
        compactGuidance.visibility = if (inlineGuidance) View.VISIBLE else View.GONE
        readiness.visibility = if (inlineGuidance) View.GONE else View.VISIBLE
        compactIdentity.setOnLongClickListener { detailsButton.performClick(); true }
        val outcomeUnknown = manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN ||
            displayState == ExtractionState.OUTCOME_UNKNOWN
        readiness.setTextColor(getColor(if (outcomeUnknown ||
            (state == ExtractionState.IDLE && (readinessBlock != null || studioReadinessBlock != null)))
            R.color.mobile_danger else R.color.mobile_text))
        chooseCurve.visibility = if (presetSlot == 7 && (item == null || profile == null || !library.canStart(item)) &&
            !ShotGate.active(state) && owner?.manualShotActive != true) View.VISIBLE else View.GONE
        chooseCurve.show(if (item == null) getString(R.string.extraction_choose_curve) else getString(R.string.home_curve_replace))
        readiness.setTextColor(if (outcomeUnknown) visual.warningInk
            else if (state == ExtractionState.IDLE && (readinessBlock != null || studioReadinessBlock != null)) visual.stop else style.ink)
        readiness.background = if (outcomeUnknown) android.graphics.drawable.GradientDrawable().apply {
            setColor(visual.warningSurface); setStroke(dp(1), visual.warningBorder); cornerRadius = dp(12).toFloat()
        } else null
        val coffeeMissing = snapshot.coffeeState != DeviceState.READY
        val missingScaleWarning = MissingScaleFallback.warningFor(
            item, profile, snapshot.scaleState,
            scaleWeightControlActive = weightControlActive,
        )
        val requiredScaleMissing = missingScaleWarning?.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED
        connectDevices.visibility = if (!ShotGate.active(state) && owner?.manualShotActive != true &&
            (coffeeMissing || requiredScaleMissing))
            View.VISIBLE else View.GONE
        connectDevices.show(when {
            coffeeMissing && requiredScaleMissing -> getString(R.string.extraction_connect_both)
            coffeeMissing -> getString(R.string.extraction_connect_coffee)
            else -> getString(R.string.extraction_connect_scale)
        })
        preparationStatus.show(if (snapshot.settings == null) getString(R.string.extraction_mode_missing) else if (!studio) getString(R.string.extraction_cafe_mode) else
            getString(R.string.extraction_studio_summary, corrected?.let(::number) ?: "—", (profile?.temperatureC ?: "—").toString()) +
                when (preparation) {
                    BrewPreparation.State.IDLE -> if (temperatureReady) getString(R.string.extraction_temperature_ready) else getString(R.string.extraction_temperature_not_ready)
                    BrewPreparation.State.WRITING -> getString(R.string.task_shell_machine_preheating)
                    BrewPreparation.State.WAITING_TEMP ->
                        getString(PreheatStatusPresentation.waitingLabel(corrected, profile?.temperatureC))
                    BrewPreparation.State.READY -> if (temperatureReady) getString(R.string.extraction_prepare_ready) else getString(R.string.extraction_prepare_off_target)
                    BrewPreparation.State.CANCELLING -> getString(R.string.extraction_prepare_cancelling)
                    BrewPreparation.State.CANCEL_WRITTEN -> getString(R.string.extraction_prepare_cancel_written)
                    BrewPreparation.State.FAILED -> getString(R.string.extraction_prepare_failed)
                    BrewPreparation.State.UNKNOWN -> getString(R.string.extraction_prepare_unknown)
                })
        // Only fresh, non-actionable idle prose may live with the supporting details.
        // Writing, temperature wait, cancellation, failures and unknown outcomes stay fixed.
        val normalPreparation = attention == null && preparation == BrewPreparation.State.IDLE &&
            (quietSettingsSync || snapshot.settings != null && owner?.machineBrewSettingsAvailable == true &&
                (!studio || temperatureReady))
        preparationSummary.show(preparationStatus.text.toString())
        preparationSummary.visibility = if (normalPreparation) View.VISIBLE else View.GONE
        preparationStatus.visibility = if (normalPreparation) View.GONE else View.VISIBLE
        notificationStatus.show(if (BuildConfig.MOCK_MODE || notificationsAllowed()) "" else
            getString(R.string.extraction_notification_warning))
        notificationStatus.visibility = if (notificationStatus.text.isEmpty()) View.GONE else View.VISIBLE
        alarmStatus.show(machineAlarms.describe(snapshot.alarmBits, snapshot.alarmAt, now))
        alarmStatus.visibility = if (machineAlarms.showExtractionStatus(active, snapshot.alarmBits, snapshot.alarmAt, now))
            View.VISIBLE else View.GONE
        elapsedValue.show(owner?.extractionElapsedSeconds(now)?.let { "$it s" } ?: "—")
        pressureValue.show(getString(R.string.task_extraction_pressure, when (frame) {
            is ExtractionTelemetry -> String.format(Locale.ROOT, "%.1f", frame.pressureTenthsBar / 10.0)
            is IdleTelemetry -> String.format(Locale.ROOT, "%.1f", frame.brewPressureTenthsBar / 10.0)
            else -> "—"
        }))
        val readoutShotActive = owner?.manualShotActive == true ||
            ShotGate.active(owner?.shotState ?: ExtractionState.IDLE)
        val readoutManuallyTared = owner?.tareState == io.openhoyi.session.StandaloneTare.State.CONFIRMED ||
            owner?.manualSoftwareTareActive == true
        scaleReadout.present(
            owner?.extractionScaleValue(now)
                ?: ExtractionScaleReadout.live(owner?.displayScaleObservation(snapshot.scaleObservation) ?: snapshot.scaleObservation, snapshot.scaleState, now),
            shotActive = readoutShotActive,
            manuallyTared = readoutManuallyTared,
        )
        val scale = LiveTelemetry.scale(snapshot.scaleObservation, snapshot.scaleState, now)?.hundredthsGram
        // Connected but stale scales stay explicitly unknown; no cup/tare evidence is inferred.
        val scaleQuantity = scale != null || snapshot.scaleState == DeviceState.READY
        quantityLabel.show(getString(if (scaleQuantity) R.string.task_extraction_scale else R.string.task_extraction_water))
        val water = (frame as? ExtractionTelemetry)?.takeUnless { it.brewWait }?.totalWaterTenthsMl
        val waterText = "${water?.let { String.format(Locale.ROOT, "%.1f", it / 10.0) } ?: "—"} ml"
        weightValue.show(if (scaleQuantity) "${scale?.let(::number) ?: "—"} g" else waterText)
        waterValue.show(getString(R.string.task_extraction_water) + " " + waterText)
        (waterValue.parent.parent as View).visibility = if (scaleQuantity) View.VISIBLE else View.GONE
        val cupFlow = if (scale != null && frame is ExtractionTelemetry && !frame.brewWait)
            CupFlowProjection.values(owner?.chartPoints.orEmpty()).lastOrNull() else null
        flowValue.show(getString(R.string.task_extraction_flow,
            cupFlow?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"))
        val displayTemperature = BrewTemperatureDisplay.correctedOrNull(frame, owner?.displayBrewCompensationTenthsC)?.let(::number) ?: "—"
        temperatureValue.show(getString(R.string.task_extraction_temperature, displayTemperature))
        live.show(getString(R.string.extraction_live_temperature, displayTemperature))
        val target = if (state != ExtractionState.IDLE) owner?.activeShotTargetHundredthsGram
            else profile?.targetHundredthsGram
        // Keep detailed target/stop guidance available in Overview, not below the action.
        weightTarget.visibility = View.GONE
        weightTarget.show(if (owner?.manualShotActive != true && target != null && target > 0) {
            val progress = getString(R.string.extraction_weight_progress, scale?.let(::number) ?: "—", number(target))
            val advice = when {
                owner?.scalePreflight == true -> getString(R.string.extraction_preflight_weight_advice)
                owner?.stopReason == StopReason.TARGET_WEIGHT.name -> getString(R.string.extraction_target_stop_advice)
                owner?.stopReason == StopReason.MANUAL.name -> getString(R.string.extraction_manual_stop_advice)
                owner?.stopReason == StopReason.SCALE_UNAVAILABLE.name -> getString(R.string.extraction_scale_stop_advice)
                displayState == ExtractionState.RUNNING -> getString(R.string.extraction_auto_stop_advice)
                state == ExtractionState.STOP_REQUESTED -> getString(R.string.extraction_pending_stop_advice)
                else -> getString(R.string.extraction_weight_control_advice)
            }
            "$progress\n$advice"
        } else if (target == 0 && profile != null) getString(R.string.extraction_no_weight_advice) else "")
        chart.traceIdentity = owner?.manualChartIdentity ?: owner?.chartTraceIdentity
        // The selected recipe defines the final Y scale; manual/unknown cups keep the margin policy.
        chart.expectedRanges = if (owner?.manualShotActive == true || owner?.chartCurveId == "manual")
            emptyMap() else ChartAxisSeed.from(profile)
        val rawPoints=owner?.chartPoints ?: emptyList()
        val points = ExtractionReference.align(rawPoints).points
        val pureManualLeverActive = owner?.manualShotActive == true && owner.rightLeverAutoActive != true
        val retainedManualLeverTrace = !active && owner?.rightLeverAutoActive != true &&
            owner?.chartCurveId == ShotHistory.MANUAL_CURVE_ID && points.any { it.chartLeverOpeningPercent != null }
        chart.leverOpeningEnabled = pureManualLeverActive || retainedManualLeverTrace
        if (chart.points != points) chart.points = points
        val plottedItem=if(rawPoints.isNotEmpty() || active || state == ExtractionState.OUTCOME_UNKNOWN) owner?.chartCurveId?.let(library::find) else item
        traceCurve.show(if(rawPoints.isNotEmpty()) getString(R.string.reference_trace_curve,
            plottedItem?.name ?: getString(if(owner?.chartCurveId=="manual") R.string.extraction_manual_label
                else R.string.profiles_missing)) else "")
        val referenceCurve = plottedItem?.id?.takeIf { owner?.manualShotActive != true }
        referenceChoice.isEnabled = referenceCurve != null
        if (referenceCurveId != referenceCurve) {
            referenceCurveId = referenceCurve
            loadReference(referenceId, referenceCurve)
        }
        stageTargets.show(plottedItem?.let { source ->
            val targets=CurveStageParameters.pressureTargets(source)
            if(targets.isNotEmpty())
                targets.mapIndexed {index,target -> getString(R.string.reference_stage,(index+1).toString(),
                    String.format(Locale.ROOT,"%.1f",target/10.0))}.joinToString("\n")
            else getString(R.string.reference_raw)
        }.orEmpty())
        prepare.isEnabled = owner?.running == true && owner.machineControlSafetyMessage == null &&
            blocked == null && owner.machineBrewSettingsAvailable && studio && !temperatureReady &&
            !settingBusy && !sleepBusy &&
            preparation == BrewPreparation.State.IDLE
        val hasUnconsumedBrewWaitRecovery =
            owner?.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
                owner.brewWaitConsumedByActiveShot != true
        cancelPrepare.isEnabled = owner?.running == true && owner?.manualShotActive != true &&
            (preparation != BrewPreparation.State.IDLE ||
                hasUnconsumedBrewWaitRecovery && preparation == BrewPreparation.State.IDLE) &&
            owner?.brewWaitCancelBlock == null
        // Only remove non-actionable preparation controls during a running cup.
        // Unresolved preparation/recovery states retain their controls and fixed status.
        val hideIdlePreparation = active && normalPreparation && !prepare.isEnabled && !cancelPrepare.isEnabled &&
            !hasUnconsumedBrewWaitRecovery
        preparationTools.visibility = if (hideIdlePreparation) View.GONE else View.VISIBLE
        cancelPrepare.show(if (preparation == BrewPreparation.State.CANCEL_WRITTEN)
            getString(R.string.extraction_cancel_prepare_again) else getString(R.string.extraction_cancel_prepare))
        // Grey means protected, not unresponsive: tapping only explains the current reason.
        start.isEnabled = true
        val startProtected = blocked != null || studioBlocked != null || settingBusy || sleepBusy
        val splitAttached = beanQuickAction.visibility == View.VISIBLE
        if (appliedStartSurface != (startProtected to splitAttached)) {
            appliedStartSurface = startProtected to splitAttached
            val r = dp(if (style.studio) 14 else 12).toFloat()
            val surface = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (startProtected) style.disabled else visual.liveStart)
                if (splitAttached) cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                else cornerRadius = r
            }
            val mask = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE)
                if (splitAttached) cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                else cornerRadius = r
            }
            start.backgroundTintList = null
            start.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(if (startProtected) style.selected else 0x33FFFFFF),
                surface,
                mask,
            )
        }
        start.setTextColor(if (startProtected) style.onDisabled else if (style.studio) style.onPrimary else android.graphics.Color.WHITE)
        val showPreheatStatus = AutoPreheatPresentation.showStudioStatus(snapshot.settings?.flags,
            owner?.autoPreheatInitialTemperature != null && preparation != BrewPreparation.State.IDLE,
            owner?.autoPreheatMessage)
        val preheatModel = AutoPreheatPresentation.describe(AutoPreheatPresentation.Facts(
            showPreheatStatus, owner?.running == true && snapshot.coffeeState == DeviceState.READY,
            preparation, profile?.id, profile?.temperatureC,
            owner?.brewPreparationProfileId, owner?.brewPreparationTargetC,
            corrected, owner?.autoPreheatInitialTemperature))
        val buttonMessage = if (showPreheatStatus)
            AutoPreheatPresentation.buttonMessage(preheatModel, preparation, owner?.autoPreheatMessage)
        else null
        AutoPreheatButton.bind(start, preheatModel, corrected, profile?.temperatureC, buttonMessage)
        start.contentDescription = listOfNotNull(start.contentDescription?.toString(), readinessBlock ?: studioReadinessBlock)
            .joinToString(" · ")
        val stopAction = StopActionPresentation.describe(state, snapshot.coffeeState, owner?.running == true)
        val observeOnly = owner?.manualShotActive == true
        stop.isEnabled = stopAction.enabled && !observeOnly
        stop.visibility = if (stopAction.visible && !observeOnly) View.VISIBLE else View.GONE
        start.visibility = if (stopAction.visible || observeOnly) View.GONE else View.VISIBLE
        // Same resolved profile/slot as startSelectedCurve(); observed records never select a recipe.
        pendingRecipeLabel.bind(PendingRecipePresentation.name(observedCup, owner?.chartCurveId,
            profile?.id, profile?.name, profile?.let(library::validated) == true,
            startVisible = !stopAction.visible && !observeOnly))
        stop.show(if (owner?.scalePreflight == true) getString(R.string.home_start_cancel) else getString(stopAction.labelResource))
        val showPreheatRecovery = !observeOnly && owner?.running == true &&
            owner.manualSafetyMessage == null &&
            hasUnconsumedBrewWaitRecovery &&
            owner.machineWriteAcknowledgementAvailable
        if (!showPreheatRecovery) lastPreheatRecoveryFeedback = null
        preheatRecoveryBanner.visibility = if (showPreheatRecovery) View.VISIBLE else View.GONE
        if (showPreheatRecovery) {
            preheatRecoveryMessage.show(
                lastPreheatRecoveryFeedback ?: owner?.machineWriteSafetyMessage ?: getString(R.string.machine_recovery_brew_wait)
            )
        }
        val showStart = !stopAction.visible && !observeOnly
        val softwareTareNotice = MissingScaleFallback.softwareTareNoticeFor(
            snapshot.scaleState,
            snapshot.scaleCapabilities,
            mockMode = BuildConfig.MOCK_MODE && owner?.isFirmwareVmActive != true,
        )
        val showMissingScaleBanner = !observeOnly && !showPreheatRecovery && missingScaleWarning != null &&
            when (missingScaleWarning.reason) {
                MissingScaleFallback.Reason.SCALE_DISCONNECTED ->
                    showStart && snapshot.coffeeState == DeviceState.READY
                MissingScaleFallback.Reason.SCALE_NO_WEIGHT_CONTROL ->
                    !outcomeUnknown && (showStart || (active && owner?.manualShotActive != true))
            }
        val showSoftwareTareBanner = !showMissingScaleBanner && !showPreheatRecovery && !outcomeUnknown &&
            softwareTareNotice != null
        missingScaleBanner.visibility = if (showMissingScaleBanner || showSoftwareTareBanner) View.VISIBLE else View.GONE
        if (showMissingScaleBanner && missingScaleWarning != null) {
            val isDisconnected = missingScaleWarning.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED
            missingScaleConnectButton.visibility = if (isDisconnected) View.VISIBLE else View.GONE
            val vPad = if (isDisconnected) dp(8) else dp(6)
            val endPad = if (isDisconnected) dp(8) else dp(12)
            if (missingScaleBanner.paddingTop != vPad || missingScaleBanner.paddingRight != endPad) {
                missingScaleBanner.setPadding(dp(12), vPad, endPad, vPad)
            }
            missingScaleMessage.show(getString(
                if (isDisconnected) R.string.extraction_missing_scale_banner
                else R.string.extraction_non_control_scale_banner,
                number(missingScaleWarning.targetHundredthsGram),
                missingScaleWarning.fallbackWaterMl,
            ))
        } else if (showSoftwareTareBanner && softwareTareNotice != null) {
            missingScaleConnectButton.visibility = View.GONE
            val vPad = dp(6)
            val endPad = dp(12)
            if (missingScaleBanner.paddingTop != vPad || missingScaleBanner.paddingRight != endPad) {
                missingScaleBanner.setPadding(dp(12), vPad, endPad, vPad)
            }
            missingScaleMessage.show(getString(
                if (softwareTareNotice == MissingScaleFallback.SoftwareTareNotice.UNVERIFIED_UNIT)
                    R.string.extraction_software_tare_unverified_unit_banner
                else R.string.extraction_software_tare_banner,
            ))
        }
    }
    private fun TextView.show(value: String) {
        val group = readoutGroups[this]
        if (group != null) {
            // Source formatting and eligibility are still the original render() result.
            val match = Regex("[+-]?[0-9]+(?:\\.[0-9]+)?|—").find(value)
            val number = match?.value ?: "—"
            val suffix = when (this) {
                elapsedValue -> if (match == null || value == "—") null else "s"
                weightValue -> if (value.endsWith(" g")) "g" else if (value.endsWith(" ml")) "ml" else null
                pressureValue -> "bar"
                waterValue -> "ml"
                temperatureValue -> "°C"
                else -> null
            }
            group.present(number, suffix); contentDescription = value
        } else if (text.toString() != value) text = value
    }
    private fun chooseReference() {
        val curveId=referenceCurveId ?: return
        val app=application as MobileApplication
        val records=app.journalResult.getOrNull()?.entries().orEmpty().filter {
            it.observation.curveId==curveId && it.observation.status=="ENDED"
        }.take(20)
        val labels=listOf(getString(R.string.reference_off))+records.map {journalDate(it.observation.startedAtMs)}
        AlertDialog.Builder(this).setTitle(R.string.reference_choose)
            .setItems(labels.toTypedArray()) {_,index ->
                render()
                if (referenceCurveId == curveId) loadReference(if(index==0) null else records[index-1].observation.id,curveId)
            }
            .setNegativeButton(R.string.machine_settings_cancel,null).show()
    }
    private fun loadReference(id:String?,curveId:String?) {
        if (curveId != referenceCurveId) return
        val app=application as MobileApplication
        val record=id?.let {app.journalResult.getOrNull()?.find(it)}
            ?.takeIf {it.observation.curveId==curveId && it.observation.status=="ENDED"}
        val timeline=record?.let {runCatching {ExtractionReference.align(app.samples.load(it.observation.id))}.getOrNull()}
        val available=timeline?.points?.isNotEmpty()==true
        referenceId=if(available) id else null
        chart.reference=if(available) requireNotNull(timeline).points else emptyList()
        val source = if (available) getString(R.string.reference_source,
            journalDate(requireNotNull(record).observation.startedAtMs),
            "").trim() else null
        referenceStatus.show(if (source != null) getString(R.string.reference_legend) + "\n" + source
            else getString(if (id == null) R.string.reference_off else R.string.reference_unavailable))
        chart.referenceLabel = source
    }
    private fun shotLabel(state: ExtractionState) = getString(ExtractionStartObservationPresentation.stateLabel(state))
    private fun stopLabel(reason: String) = getString(ExtractionStopReasonPresentation.labelRes(reason))
    private fun number(value: Int): String = String.format(Locale.ROOT, "%.2f", value / 100.0)
    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private companion object { const val NOTIFICATIONS = 31 }
    private fun text(parent: LinearLayout, value: String, size: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(getColor(R.color.mobile_text))
        setPadding(0, dp(6), 0, dp(6)); if (bold) typeface = TaskTypography.face(context, 700); parent.addView(this)
    }
    private fun card(parent: LinearLayout) = HoyiUi.card(this, parent).apply {
        if (compactChrome) {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }
    }
    private fun button(parent: LinearLayout, value: String, action: () -> Unit) =
        HoyiUi.button(this, parent, value, action = action)
}
