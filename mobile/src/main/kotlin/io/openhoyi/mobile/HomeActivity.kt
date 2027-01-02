package io.openhoyi.mobile

import io.openhoyi.session.MachineWriteRecoveryState

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.StandaloneTare
import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.*
import io.openhoyi.bluetooth.DiscoveredDevice
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import java.util.Locale

/** First native product screen: BLE connection, live values, and a selected captured curve. */
class HomeActivity : ThemedActivity() {
    internal lateinit var feedbackUi: BrewFeedbackDialog
        private set
    private val machineAlarms by lazy { MachineAlarms(this) }
    private val settingsPresentation by lazy { MachineSettingsPresentation(this) }
    private val firmwarePresentation by lazy { FirmwarePresentation(this) }
    private var service: MobileService? = null
    private var bound = false
    private var visible = false
    private var scanAfterBind = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var safetyWarning: TextView
    private lateinit var recoveryNotice: HomeRecoveryNotice
    private lateinit var prominentAlarm: TextView
    private lateinit var acknowledgeManual: Button
    private lateinit var coffee: TextView
    private lateinit var coffeeDot: View
    private lateinit var brewTemperature: TextView
    private lateinit var brewPressure: TextView
    private lateinit var steamTemperature: TextView
    private lateinit var steamPressure: TextView
    private lateinit var leverStatus: TextView
    private lateinit var leverButton: Button
    private var dialogMachineModes: MachineModeControls? = null
    private lateinit var sleepStatus: TextView
    private lateinit var sleepButton: Button
    private lateinit var emergencyStop: Button
    private lateinit var firmwareStatus: TextView
    private lateinit var alarmStatus: TextView
    private lateinit var scale: TextView
    private lateinit var scaleDot: View
    private lateinit var scaleWeight: TextView
    private lateinit var tareStatus: TextView
    private lateinit var selection: TextView
    private lateinit var recipeDescription: TextView
    private lateinit var machineCardState: TextView
    private lateinit var scaleCardState: TextView
    private lateinit var machineStatusCard: LinearLayout
    private lateinit var scaleStatusCard: LinearLayout
    private lateinit var brewButton: Button
    private lateinit var browseCurvesButton: Button
    private lateinit var presetButtons: List<Button>
    private lateinit var candidates: LinearLayout
    private lateinit var scanButton: Button
    private lateinit var coffeeDisconnect: Button
    private lateinit var scaleDisconnect: Button
    private lateinit var tareButton: Button
    private var candidateKeys = emptyList<String>()
    private lateinit var devicePanel: LinearLayout
    private var deviceDialog: AlertDialog? = null
    private lateinit var presetPanel: LinearLayout
    private var presetDialog: AlertDialog? = null
    private lateinit var stagePreview: CurveStageView
    private var hasRecipeMetrics = false
    private lateinit var recipeMetrics: TaskProductRecipeMetrics
    private lateinit var previewNote: TextView
    private lateinit var previewUnavailable: TextView
    private lateinit var stageFallback: ScrollView
    private lateinit var stageFallbackText: TextView
    private var textStagePreview = false
    private lateinit var beanSummary: TextView
    private lateinit var doseStateSummary: TextView
    private lateinit var doseQuantity: TextView
    private lateinit var doseUnit: TextView
    private val productStyle by lazy { TaskProductVisualStyle(this) }
    private lateinit var temperatureSummary: TextView
    private lateinit var usageSummary: TextView
    private lateinit var recentCurves: HomeRecentCurves
    private var selectionDetails = ""
    private lateinit var quickPresets: Button
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as MobileService.LocalBinder).service
            if (scanAfterBind) { scanAfterBind = false; service?.scan() }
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
        if (redirectRoot(TaskDestination.BREW)) return
        feedbackUi = BrewFeedbackDialog(this, savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(productStyle.page)
            this@HomeActivity.installPageBackdrop(this, productStyle.page)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        emergencyStop = Button(this).apply {
            text = getString(R.string.home_stop)
            isAllCaps = false
            textSize = 18f
            minHeight = dp(56)
            setTextColor(getColor(android.R.color.white))
            background = HoyiUi.shape(this@HomeActivity, R.color.mobile_stop_button, 12)
            visibility = View.GONE
            setOnClickListener { service?.stopShot(); render() }
        }
        root.addView(emergencyStop, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(24), dp(4), dp(24), dp(12))
        })
        TaskPageFrame.install(this, root, productStyle)
        setContentView(root)
        val oldHeader = HoyiUi.header(this, content, getString(R.string.task_brew_title),
            if (BuildConfig.MOCK_MODE) getString(R.string.home_mock_subtitle) else getString(R.string.ui_brew))
        productStyle.styleHeader(oldHeader)
        val words = oldHeader.getChildAt(0)
        val tools = oldHeader.getChildAt(1)
        ((words as LinearLayout).getChildAt(1) as? TextView)?.let {
            productStyle.apply(it, TaskProductVisualStyle.auxiliary, secondary = true)
            it.setPadding(0, 0, 0, 0)
            (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }
        oldHeader.removeAllViews(); content.removeView(oldHeader)
        val cards = productStyle.row("product/home/device-cards")
        fun statusCard(labelResource: Int, kind: String, id: String): Pair<LinearLayout, TextView> {
            val label = getString(labelResource)
            val card = productStyle.row(id).apply {
                minimumHeight = dp(64); gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8)); isClickable = true; isFocusable = true
                background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(productStyle.selected),
                    productStyle.shape(productStyle.disabled), productStyle.shape(android.graphics.Color.WHITE))
                contentDescription = getString(R.string.home_visual_open_device_status, label)
                setOnClickListener { showDevicePanel() }
            }
            card.addView(HomeVisualIcon(this, kind, productStyle.muted), LinearLayout.LayoutParams(dp(24), dp(24)))
            val labels = productStyle.column()
            productStyle.add(labels, productStyle.text(label, TaskProductVisualStyle.auxiliary, secondary = true))
            val state = productStyle.text(this@HomeActivity.label(DeviceState.DISCONNECTED), TaskProductVisualStyle.auxiliary.copy(weight = 500), "$id/state")
            productStyle.add(labels, state)
            card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            return card to state
        }
        statusCard(R.string.home_coffee, "coffeeMachine", "product/home/machine-card").let { (card, state) ->
            machineStatusCard = card; machineCardState = state
            cards.addView(card, LinearLayout.LayoutParams(0, -2, 1f))
        }
        statusCard(R.string.home_scale, "scale", "product/home/scale-card").let { (card, state) ->
            scaleStatusCard = card; scaleCardState = state
            cards.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        }
        val header = object : LinearLayout(this) {
            init {
                tag = "product/home/header"; minimumHeight = dp(80)
                gravity = android.view.Gravity.CENTER_VERTICAL; isBaselineAligned = false
                addView(words, LayoutParams(0, -2, 1f))
                addView(tools, LayoutParams(-2, -2))
                addView(cards, LayoutParams(dp(308), -2).apply { marginStart = dp(16) })
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = (View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                val title = (words as LinearLayout).getChildAt(0) as TextView
                val titleWidth = title.paint.measureText(title.text.toString()).toInt()
                val toolsWidth = if (tools.visibility == View.GONE) 0 else dp(48)
                val stacked = available < titleWidth + dp(308 + 16) + toolsWidth
                orientation = if (stacked) VERTICAL else HORIZONTAL
                (words.layoutParams as LayoutParams).apply { width = if (stacked) -1 else 0; weight = if (stacked) 0f else 1f }
                (cards.layoutParams as LayoutParams).apply {
                    width = minOf(available, dp(308)); marginStart = if (stacked) 0 else dp(16); topMargin = if (stacked) dp(8) else 0
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        content.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        content.addView(View(this).apply { setBackgroundColor(productStyle.border) }, LinearLayout.LayoutParams(-1, dp(1)))
        recoveryNotice = HomeRecoveryNotice(productStyle)
        content.addView(recoveryNotice, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        safetyWarning = text(recoveryNotice, "", 17, true).apply { visibility = View.GONE }
        acknowledgeManual = button(recoveryNotice, getString(R.string.home_recovery_button)) {
            val active = service
            if (active != null && active.manualSafetyMessage == null && active.dismissUnconfirmedWriteReminder()) {
                render()
                return@button
            }
            val recoveryKind = if (service?.manualSafetyMessage == null)
                service?.machineWriteRecoveryKind else null
            val title = when (recoveryKind) {
                MachineWriteRecoveryState.Kind.CUP_RESET -> getString(R.string.home_recovery_cups_title)
                MachineWriteRecoveryState.Kind.SETTING -> getString(R.string.home_recovery_setting_title)
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> getString(R.string.home_recovery_schedule_title)
                MachineWriteRecoveryState.Kind.SLEEP_NOW -> getString(R.string.home_recovery_sleep_title)
                MachineWriteRecoveryState.Kind.BREW_WAIT -> getString(R.string.home_recovery_preheat_title)
                else -> getString(R.string.home_recovery_shot_title)
            }
            val message = when (recoveryKind) {
                MachineWriteRecoveryState.Kind.CUP_RESET ->
                    getString(R.string.home_recovery_cups_message)
                MachineWriteRecoveryState.Kind.SETTING ->
                    getString(R.string.home_recovery_setting_message)
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> {
                    val snapshot = service?.snapshot
                    val summary = if (snapshot != null) {
                        "\n\n" + getString(
                            R.string.recovery_guide_current_machine_summary,
                            settingsPresentation.scheduleDays(snapshot.sleepFirst, snapshot.sleepSecond),
                        )
                    } else ""
                    getString(R.string.home_recovery_schedule_message) + summary +
                        "\n\n" + getString(R.string.recovery_guide_schedule_clear_note)
                }
                MachineWriteRecoveryState.Kind.SLEEP_NOW ->
                    getString(R.string.home_recovery_sleep_message)
                MachineWriteRecoveryState.Kind.BREW_WAIT ->
                    getString(R.string.home_recovery_preheat_message)
                else -> getString(R.string.home_recovery_shot_message)
            }
            AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton(getString(R.string.home_recovery_clear)) { _, _ -> service?.acknowledgeManualSafety(); render() }
                .apply {
                    if (recoveryKind == MachineWriteRecoveryState.Kind.SETTING &&
                        service?.canRefreshUnknownBoilerSettings == true)
                        setNeutralButton(getString(R.string.home_boiler_refresh)) { _, _ ->
                            service?.refreshUnknownBoilerSettings()?.let(::toast)
                            render()
                        }
                }
                .setNegativeButton(getString(R.string.machine_settings_cancel), null).show()
        }.apply { visibility = View.GONE }
        recoveryNotice.arrange(safetyWarning, acknowledgeManual)
        prominentAlarm = TextView(this).apply {
            textSize = 16f
            typeface = TaskTypography.face(context, 700)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = HoyiUi.shape(this@HomeActivity, R.color.mobile_accent_soft, 12, R.color.mobile_border)
            visibility = View.GONE
        }
        content.addView(prominentAlarm, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        // Device controls retain their live views and write gates in an explicit panel.
        // Only this auxiliary panel scrolls; the main task surface remains fixed.
        devicePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        val deviceCard = devicePanel
        button(deviceCard, getString(R.string.app_settings_title)) {
            startActivity(Intent(this, AppSettingsActivity::class.java))
        }
        button(deviceCard, getString(R.string.extraction_title)) {
            startActivity(Intent(this, ExtractionActivity::class.java))
        }
        status = text(content, getString(R.string.home_not_connected_initial), 14).apply { tag = "product/home/service-status" }
        val machineChip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        val scaleChip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        coffeeDot = statusDot(machineChip)
        coffee = text(machineChip, getString(R.string.home_coffee_initial), 14, true)
        scaleDot = statusDot(scaleChip)
        scale = text(scaleChip, getString(R.string.home_scale_initial), 14, true)
        scanButton = button(deviceCard, getString(R.string.home_scan)) { enableAndScan() }
        candidates = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        deviceCard.addView(candidates)
        firmwareStatus = text(deviceCard, getString(R.string.home_firmware_initial), 14)
        alarmStatus = text(deviceCard, getString(R.string.home_alarm_initial), 14)
        leverStatus = text(deviceCard, getString(R.string.settings_lever_missing), 14)
        sleepStatus = text(deviceCard, getString(R.string.home_sleep_initial), 14)
        leverButton = button(deviceCard, getString(R.string.machine_mode_title)) { chooseLeverMode() }
        sleepButton = button(deviceCard, getString(R.string.home_sleep_button)) { sleepNow() }.apply {setSingleLine(true);maxLines=1}
        button(deviceCard, getString(R.string.home_settings_button)) { startActivity(Intent(this, MachineSettingsActivity::class.java)) }
        coffeeDisconnect = button(deviceCard, getString(R.string.home_coffee_disconnect)) { service?.disconnect(DeviceRole.COFFEE) }
        scaleWeight = text(deviceCard, "— g", 27, true)
        tareStatus = text(deviceCard, getString(R.string.home_tare_initial), 14)
        tareButton = button(deviceCard, getString(R.string.home_tare_button)) { service?.tareScale()?.let(::toast); render() }
        scaleDisconnect = button(deviceCard, getString(R.string.home_scale_disconnect)) {
            if (service?.disconnect(DeviceRole.BOOKOO) == true) toast(getString(R.string.scale_manual_disconnect_pause_toast))
        }
        button(deviceCard, getString(R.string.home_shutdown)) {
            val owner = service
            owner?.shutdown()
            if (owner?.running == true) toast(getString(R.string.home_shutdown_busy)) else release()
            render()
        }

        val metrics = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text(deviceCard, getString(R.string.task_brew_machine_readings), 16, true)
        deviceCard.addView(metrics, LinearLayout.LayoutParams(-1, -2))
        var metricRow: LinearLayout? = null
        var metricIndex = 0
        val metricColumns = if (HoyiUi.wide(this)) 4 else 2
        fun metric(label: String): TextView {
            if (metricIndex++ % metricColumns == 0) {
                metricRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                metrics.addView(metricRow, LinearLayout.LayoutParams(-1, -2))
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            metricRow!!.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
            HoyiUi.label(this, box, label, 12, muted = true)
            return HoyiUi.label(this, box, "—", 16, true)
        }
        brewTemperature = metric(getString(R.string.home_brew_temperature))
        brewPressure = metric(getString(R.string.home_brew_pressure))
        steamTemperature = metric(getString(R.string.home_steam_temperature))
        steamPressure = metric(getString(R.string.home_steam_pressure))

        val workspace = TaskWorkspaceLayout(this, boundedSecondaryViewport = true)
        content.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        val primary = workspace.primaryBody.apply { tag = "product/home/main" }
        workspace.foreground = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = productStyle.border; strokeWidth = resources.displayMetrics.density }
            override fun draw(canvas: android.graphics.Canvas) {
                // The actual 24dp split-pane gap is untouched; only its centre is drawn.
                val secondaryHost = workspace.getChildAt(1)
                if (workspace.orientation == LinearLayout.HORIZONTAL) {
                    val x = (primary.right + secondaryHost.left) / 2f
                    canvas.drawLine(x, primary.top.toFloat(), x, primary.bottom.toFloat(), paint)
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val right = workspace.secondaryBody
        workspace.fillSecondaryViewport = true
        val secondary = productStyle.column("product/home/cup/body")
        right.addView(ScrollView(this).apply {
            tag = "product/home/cup/body-scroll"; isFillViewport = false; addView(secondary)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        val recipeIdentity = productStyle.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        primary.addView(recipeIdentity, LinearLayout.LayoutParams(-1, -2))
        val recipeWords = object : LinearLayout(this) {
            init { isBaselineAligned = true; gravity = android.view.Gravity.BOTTOM }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val needed = selection.paint.measureText(selection.text.toString()) +
                    recipeDescription.paint.measureText(recipeDescription.text.toString()) + dp(16)
                val stacked = View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED &&
                    needed > View.MeasureSpec.getSize(widthMeasureSpec)
                orientation = if (stacked) VERTICAL else HORIZONTAL
                (selection.layoutParams as LayoutParams).width = if (stacked) -1 else -2
                (recipeDescription.layoutParams as LayoutParams).apply { width = if (stacked) -1 else -2; marginStart = if (stacked) 0 else dp(16) }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        recipeIdentity.addView(recipeWords, LinearLayout.LayoutParams(0, -2, 1f))
        selection = text(recipeWords, getString(R.string.home_curve_missing), 24, true).apply {
            productStyle.apply(this, TaskProductVisualStyle.title)
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            minimumHeight = dp(48)
            setOnClickListener {
                AlertDialog.Builder(this@HomeActivity).setTitle(getString(R.string.home_current_curve))
                    .setMessage(selectionDetails).setPositiveButton(android.R.string.ok, null).show()
            }
        }
        recipeDescription = productStyle.text(getString(R.string.home_visual_unknown_mode), TaskProductVisualStyle.auxiliary,
            "product/home/recipe-description", true)
        recipeWords.addView(recipeDescription)
        browseCurvesButton = workbenchLink(recipeIdentity, getString(R.string.home_curve_browse)) {
            startActivity(Intent(this, CurveActivity::class.java))
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(144), -2).apply { marginStart = dp(16) } }
        recipeMetrics = TaskProductRecipeMetrics(this, productStyle).apply { visibility = View.GONE; tag = "home-recipe-metrics" }
        primary.addView(recipeMetrics, LinearLayout.LayoutParams(-1, -2))
        val summaryRule = View(this).apply { setBackgroundColor(productStyle.border); tag = "product/home/summary-divider" }
        primary.addView(summaryRule, LinearLayout.LayoutParams(-1, dp(1)))
        val stageHeading = productStyle.text(getString(R.string.curve_library_stage_heading), TaskProductVisualStyle.section, "product/home/stage-title")
        productStyle.add(primary, stageHeading, 8)
        stagePreview = CurveStageView(this).apply {
            minimumHeight = dp(160); tag = "stage-preview"; pressureColor = true; productVisualStyle = this@HomeActivity.productStyle
        }
        primary.addView(stagePreview, LinearLayout.LayoutParams(-1, 0, 1f))
        previewUnavailable = text(primary, "", 14).apply { visibility = View.GONE }
        previewNote = text(primary, getString(R.string.task_brew_preview_note), 14)
        val fallbackBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        stageFallbackText = text(fallbackBody, "", 14)
        stageFallback = ScrollView(this).apply {
            tag = "stage-fallback"; isFillViewport = false; visibility = View.GONE
            addView(fallbackBody)
        }
        primary.addView(stageFallback, LinearLayout.LayoutParams(-1, 0, 1f))
        recentCurves = HomeRecentCurves(this, primary, secondary,
            active = { service?.let { ShotGate.active(it.shotState) || it.manualShotActive } == true }) { item ->
            getSharedPreferences("curves", MODE_PRIVATE).edit().putString("selected", item.id).apply()
            render()
        }
        recentCurves.refresh()
        workspace.onPrimarySpaceAvailable = { width, height ->
            val lines = if (height < dp(240)) 1 else 2
            if (selection.maxLines != lines) selection.maxLines = lines
            val exactWidth = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            val naturalHeight = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            // Measure actual localized text, including font scale and padding. Do not infer its height.
            val fixed = listOf(recipeIdentity, stageHeading, previewNote) +
                (if (hasRecipeMetrics) listOf(recipeMetrics, summaryRule) else emptyList()) +
                (if (stagePreview.targets.isEmpty()) listOf(previewUnavailable) else emptyList())
            val fixedHeight = fixed.sumOf { child ->
                val params = child.layoutParams as LinearLayout.LayoutParams
                child.measure(exactWidth, if (params.height > 0) View.MeasureSpec.makeMeasureSpec(params.height, View.MeasureSpec.EXACTLY) else naturalHeight)
                child.measuredHeight + params.topMargin + params.bottomMargin
            }
            val required = fixedHeight + if (stagePreview.targets.isEmpty()) 0 else dp(160)
            val recentHeight = recentCurves.fit(width, height - required)
            textStagePreview = height < required
            updateStagePreviewVisibility()
            summaryRule.visibility = if (hasRecipeMetrics && !textStagePreview) View.VISIBLE else View.GONE
            stageHeading.visibility = if (textStagePreview) View.GONE else View.VISIBLE
            // This budget already excludes the supporting viewport; only stage details scroll here.
            if (textStagePreview) height else required + recentHeight
        }
        val cupTitle = productStyle.row().apply { minimumHeight = dp(42); gravity = android.view.Gravity.CENTER_VERTICAL }
        productStyle.add(cupTitle, productStyle.text(getString(R.string.task_brew_cup_summary), TaskProductVisualStyle.section))
        productStyle.add(secondary, cupTitle)
        productStyle.divider(secondary, 2, 7)
        productStyle.add(secondary, productStyle.text(getString(R.string.home_visual_bean_label), TaskProductVisualStyle.auxiliary, secondary = true))
        val beanRow = productStyle.row().apply { minimumHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL }
        beanSummary = productStyle.text("", TaskProductVisualStyle.title).apply {
            minimumHeight = dp(48)
            setOnClickListener { startActivity(Intent(this@HomeActivity, BeanPreparationActivity::class.java)) }
        }
        beanRow.addView(beanSummary, LinearLayout.LayoutParams(0, -2, 1f))
        productStyle.action(beanRow, getString(R.string.home_visual_change), "product/home/change-bean", top = 0) {
            startActivity(Intent(this, BeanPreparationActivity::class.java))
        }.layoutParams = LinearLayout.LayoutParams(dp(64), -2).apply { marginStart = dp(8) }
        productStyle.add(secondary, beanRow)
        productStyle.divider(secondary, 8, 7)
        val doseGroup = productStyle.column()
        productStyle.add(secondary, doseGroup)
        doseStateSummary = text(doseGroup, "", TaskVisualTokens.SUPPORTING_SP)
        val doseRow = productStyle.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val doseValues = productStyle.row("product/home/dose").apply { isBaselineAligned = true; gravity = android.view.Gravity.BOTTOM }
        doseRow.addView(doseValues, LinearLayout.LayoutParams(0, -2, 1f))
        doseQuantity = text(doseValues, "", 40, true).apply {
            tag = "home-dose-quantity"; fontFeatureSettings = "tnum"; visibility = View.GONE
        }
        doseUnit = productStyle.text("g", TaskProductVisualStyle.auxiliary, "product/home/dose/unit", true).apply { visibility = View.GONE }
        doseValues.addView(doseUnit, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        productStyle.action(doseRow, getString(R.string.home_visual_edit), "product/home/edit-dose", top = 0) {
            startActivity(Intent(this, BeanPreparationActivity::class.java))
        }.layoutParams = LinearLayout.LayoutParams(dp(64), -2).apply { marginStart = dp(24) }
        productStyle.add(doseGroup, doseRow, 8)
        productStyle.divider(secondary, 8, 7)
        coffee.tag = "product/home/state-machine"; scale.tag = "product/home/state-scale"
        productStyle.apply(coffee, TaskProductVisualStyle.body); productStyle.apply(scale, TaskProductVisualStyle.body)
        secondary.addView(machineChip, LinearLayout.LayoutParams(-1, -2))
        productStyle.divider(secondary, 8, 7)
        secondary.addView(scaleChip, LinearLayout.LayoutParams(-1, -2))
        productStyle.divider(secondary, 8, 7)
        val preparationDetails = productStyle.column("product/home/details-group")
        productStyle.add(devicePanel, preparationDetails, 16)
        productStyle.add(preparationDetails, productStyle.text(getString(R.string.home_visual_details), TaskProductVisualStyle.section))
        temperatureSummary = text(preparationDetails, "", 14)
        usageSummary = text(preparationDetails, "", 14).apply {
            minimumHeight = dp(48)
            setOnClickListener { startActivity(Intent(this@HomeActivity, HistoryActivity::class.java)) }
        }
        presetPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        presetButtons = PresetSlots.userFacing.map { slot ->
            button(presetPanel, getString(R.string.home_slot, PresetSlots.label(slot))) {
                presetDialog?.dismiss()
                val library = (application as MobileApplication).curves
                val id = PresetSlots.curveId(slot, getSharedPreferences("presets", MODE_PRIVATE)
                    .getString(PresetSlots.key(slot), null), library)
                if (id == PresetSlots.EMPTY) startActivity(Intent(this, CurveActivity::class.java))
                else startActivity(Intent(this, ExtractionActivity::class.java).putExtra(PresetSlots.EXTRA_SLOT, slot))
            }
        }
        quickPresets = workbenchLink(preparationDetails, getString(R.string.home_quick_curves)) { showQuickPresets() }
        workbenchLink(preparationDetails, getString(R.string.dose_title)) { startActivity(Intent(this, BeanPreparationActivity::class.java)) }
        workbenchLink(preparationDetails, getString(R.string.scale_title)) { startActivity(Intent(this, ScaleActivity::class.java)) }
        val actionDock = TaskActionDock(this, edgeInsetDp = 0, fullWidthContent = true).apply { tag = "product/home/dock" }
        right.addView(actionDock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val confirmation = productStyle.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        confirmation.addView(HomeVisualIcon(this, "info", productStyle.muted), LinearLayout.LayoutParams(dp(24), dp(24)))
        confirmation.addView(productStyle.text(getString(R.string.home_quick_curves_hint),
            TaskProductVisualStyle.auxiliary, "product/home/confirmation", true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        productStyle.add(actionDock, confirmation)
        brewButton = button(actionDock, getString(R.string.home_curve_select), primary = true) {
            val library = (application as MobileApplication).curves
            val item = getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)?.let(library::find)
            val active = service?.let { ShotGate.active(it.shotState) || it.manualShotActive } == true
            startActivity(Intent(this, if (active || (item != null && library.canStart(item)))
                ExtractionActivity::class.java else CurveActivity::class.java))
        }
        HomeVisualIcon.buttonIcon(brewButton, "chevron")
        productStyle.action(actionDock, getString(R.string.home_visual_show_details), "product/home/details") { showDevicePanel() }
        render()
    }
    private fun showQuickPresets() {
        if (presetDialog?.isShowing == true) return
        (presetPanel.parent as? android.view.ViewGroup)?.removeView(presetPanel)
        presetDialog = AlertDialog.Builder(this).setTitle(getString(R.string.home_quick_curves))
            .setMessage(getString(R.string.home_quick_curves_hint))
            .setView(ScrollView(this).apply { addView(presetPanel) })
            .setNegativeButton(android.R.string.cancel, null).create().also { dialog ->
                dialog.setOnDismissListener {
                    (presetPanel.parent as? android.view.ViewGroup)?.removeView(presetPanel)
                    presetDialog = null
                }
                dialog.show()
            }
    }
    private fun showDevicePanel() {
        if (deviceDialog?.isShowing == true) return
        (devicePanel.parent as? android.view.ViewGroup)?.removeView(devicePanel)
        val scroll = ScrollView(this).apply { addView(devicePanel) }
        deviceDialog = AlertDialog.Builder(this).setTitle(getString(R.string.home_visual_panel_title))
            .setView(scroll).setPositiveButton(android.R.string.ok, null).create().also { dialog ->
                dialog.setOnDismissListener { (devicePanel.parent as? android.view.ViewGroup)?.removeView(devicePanel); deviceDialog = null }
                dialog.show()
            }
        render()
    }
    override fun onStart() {
        if (redirectedRoot) { super.onStart(); return }
        feedbackUi.start()
        super.onStart()
        recentCurves.refresh()
        visible = true
        if (!startRememberedScaleService()) bindExisting()
        handler.post(refresh)
    }
    override fun onStop() {
        if (redirectedRoot) { super.onStop(); return }
        feedbackUi.leave(isChangingConfigurations)
        visible = false; handler.removeCallbacks(refresh)
        deviceDialog?.dismiss()
        presetDialog?.dismiss()
        recentCurves.dismiss()
        release(); super.onStop()
    }
    private fun bindExisting() { if (!bound) bound = bindService(Intent(this, MobileService::class.java), connection, 0) }
    private fun startRememberedScaleService(): Boolean {
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)return false
        if (BuildConfig.MOCK_MODE) {
            startService(Intent(this, MobileService::class.java))
            if (!bound) bound = bindService(Intent(this, MobileService::class.java), connection, Context.BIND_AUTO_CREATE)
            return bound
        }
        val prefs = getSharedPreferences("devices", MODE_PRIVATE)
        val selection = io.openhoyi.session.ScaleSelectionPolicy.remembered(prefs.getString("scale", null), prefs.getString("scaleProtocol", null)) ?: return false
        val address = selection.address
        if (!BluetoothAdapter.checkBluetoothAddress(address) || missingBle().isNotEmpty())
            return false
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        return try {
            if (!adapter.isEnabled) return false
            startForegroundService(Intent(this, MobileService::class.java).setAction(MobileService.AUTO_SCALE))
            if (!bound) bound = bindService(Intent(this, MobileService::class.java), connection, Context.BIND_AUTO_CREATE)
            bound
        } catch (_: SecurityException) { false }
        catch (_: RuntimeException) { false }
    }
    private fun release() { if (bound) { unbindService(connection); bound = false }; service = null }
    private fun missingBle(): List<String> {
        val required = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }
    private fun enableAndScan() {
        if (BuildConfig.MOCK_MODE) {
            if (service?.running == true) service?.scan()
            else {
                startService(Intent(this, MobileService::class.java))
                scanAfterBind = true
                if (!bound) bound = bindService(Intent(this, MobileService::class.java), connection, Context.BIND_AUTO_CREATE)
            }
            return
        }
        val missing = missingBle()
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), PERMISSIONS); return }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) { toast(getString(R.string.home_bluetooth_unsupported)); return }
        try {
            if (!adapter.isEnabled) { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE); return }
            if (service?.running == true) { service?.scan(); return }
            release()
            startForegroundService(Intent(this, MobileService::class.java))
            scanAfterBind = true
            bound = bindService(Intent(this, MobileService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) { scanAfterBind = false; toast(getString(R.string.home_bind_failed)) }
        } catch (_: SecurityException) { toast(getString(R.string.home_permission_expired)) }
        catch (error: RuntimeException) { toast(getString(R.string.home_start_failed, error.javaClass.simpleName)) }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSIONS) {
            if (missingBle().isEmpty()) {
                if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)toast(getString(R.string.manual_real_ble_scan_again))
                else enableAndScan()
            } else toast(getString(R.string.home_permission_required))
        }
    }
    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ENABLE && resultCode == RESULT_OK) {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)toast(getString(R.string.manual_real_ble_scan_again))
            else enableAndScan()
        }
        if (requestCode == EXPORT && resultCode == RESULT_OK) data?.data?.let { (application as MobileApplication).export(it) }
    }
    private fun choose(device: DiscoveredDevice) {
        if (BuildConfig.MOCK_MODE) {
            if (device.candidateRole == DeviceRole.BOOKOO) device.scaleProtocolId?.let { service?.connectScale(device.address, it) }
            else service?.connectCoffee(device.address, "000000")
            render()
            return
        }
        if (device.candidateRole == DeviceRole.BOOKOO) {
            device.scaleProtocolId?.let { protocol ->
                val svc = service
                when (ScaleQuickReconnectPolicy.candidateActionFor(
                    protocolId = protocol,
                    mockMode = BuildConfig.MOCK_MODE,
                    advertisedModeReady = device.scaleModeReady,
                    liveModeReady = svc?.scaleModeReady(device.address, protocol) == true,
                )) {
                    ScaleCandidateTapAction.CONNECT, ScaleCandidateTapAction.PROMPT_BASIC_MODE ->
                        svc?.connectScale(device.address, protocol)
                    ScaleCandidateTapAction.RESCAN -> enableAndScan()
                }
            }
            return
        }
        if (service?.connectRememberedCoffee(device.address) != RememberedCoffeeConnection.PASSWORD_REQUIRED) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6)); hint = getString(R.string.home_password_hint)
            isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.home_connect_coffee_title))
            .setMessage(getString(R.string.home_password_message))
            .setView(input).setPositiveButton(getString(R.string.home_connect), null).setNegativeButton(getString(R.string.machine_settings_cancel), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = input.text.toString()
                if (!password.matches(Regex("[0-9]{6}"))) input.error = getString(R.string.home_password_error)
                else { service?.connectCoffee(device.address, password); input.text.clear(); dialog.dismiss() }
            }
        }
        dialog.setOnDismissListener { input.text.clear() }
        dialog.show()
    }
    private fun chooseLeverMode() {
        val controls = MachineModeControls(this) { change ->
            if (MachineSettingsEditGate.allowed(service)) service?.changeMachineSetting(change)?.let(::toast)
            render()
        }.apply { render(service); setPadding(dp(20), dp(4), dp(20), dp(4)) }
        dialogMachineModes = controls
        val dialog = AlertDialog.Builder(this).setTitle(R.string.machine_mode_title).setView(controls)
            .setPositiveButton(R.string.machine_settings_done, null).create()
        dialog.setOnDismissListener { dialogMachineModes = null }
        AppDialog.show(dialog)
    }
    private fun sleepNow() {
        if (BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true) { toast(getString(R.string.home_sleep_mock)); return }
        service?.enterSleepNow()?.let(::toast)
        render()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        if (redirectedRoot) { super.onSaveInstanceState(outState); return }
        feedbackUi.save(outState)
        super.onSaveInstanceState(outState)
    }
    private fun render() {
        if (!::status.isInitialized) return
        feedbackUi.update(service, visible)
        val owner = service
        val s = owner?.snapshot ?: MobileSnapshot()
        val now = SystemClock.elapsedRealtime()
        val running = owner?.running == true
        val warning = ShotSafetyAlert.resource(owner?.shotState ?: ExtractionState.IDLE, s.coffeeState)?.let { getString(it) }
            ?: owner?.manualSafetyMessage ?: owner?.machineAttentionMessage
        safetyWarning.visibility = if (warning == null) View.GONE else View.VISIBLE
        safetyWarning.show(warning.orEmpty())
        val canDismissWrite = owner?.manualSafetyMessage == null && owner?.canDismissUnconfirmedWriteReminder == true
        val showAcknowledge = HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
            splitRecovery = false,
            hasManualSafetyMessage = owner?.manualSafetyMessage != null,
            machineWriteRecoveryKind = owner?.machineWriteRecoveryKind,
            brewPreparationState = owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
            brewWaitConsumedByActiveShot = owner?.brewWaitConsumedByActiveShot == true,
            machineWriteAcknowledgementAvailable = owner?.machineWriteAcknowledgementAvailable == true,
            localWriteProgress = owner?.machineModeWritePending == true,
            canDismissWrite = canDismissWrite,
        )
        acknowledgeManual.visibility = if (showAcknowledge) View.VISIBLE else View.GONE
        acknowledgeManual.show(getString(if (canDismissWrite) R.string.home_recovery_clear else R.string.home_recovery_button))
        acknowledgeManual.isEnabled = if (owner?.manualSafetyMessage != null)
            owner.shotRecoveryClearBlock == null else canDismissWrite || owner?.machineWriteAcknowledgementAvailable == true
        recoveryNotice.updateVisibility()
        val alarmBanner = machineAlarms.banner(s.alarmBits, s.alarmAt, now)
        prominentAlarm.visibility = if (alarmBanner == null) View.GONE else View.VISIBLE
        prominentAlarm.show(alarmBanner?.message.orEmpty())
        prominentAlarm.setTextColor(getColor(if (alarmBanner?.blocking == true)
            R.color.mobile_danger else R.color.mobile_alarm_advisory))
        status.show(if (owner?.manualShotActive == true)
            getString(R.string.home_manual_shot_status) else if (running) s.messageForDisplay { id, args -> getString(id, *args) } else getString(R.string.home_scan_service_hint))
        val bothReady = s.coffeeState == DeviceState.READY && s.scaleState == DeviceState.READY
        status.visibility = if (bothReady && !s.scanning && owner?.manualShotActive != true)
            View.GONE else View.VISIBLE
        scanButton.visibility = if (bothReady && !s.scanning) View.GONE else View.VISIBLE
        scanButton.isEnabled = !s.scanning
        val shotActive = owner?.shotState?.let(ShotGate::active) == true
        val stopAction = StopActionPresentation.describe(owner?.shotState ?: ExtractionState.IDLE,
            s.coffeeState, running)
        emergencyStop.visibility = if (stopAction.visible) View.VISIBLE else View.GONE
        emergencyStop.isEnabled = stopAction.enabled
        emergencyStop.show(if (owner?.scalePreflight == true) getString(R.string.home_start_cancel) else getString(stopAction.labelResource))
        val settingBusy = owner?.blockingSettingWriteState in setOf(
            SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)
        val preparationIdle = owner?.brewPreparationState == BrewPreparation.State.IDLE
        val freshAwakeIdle = s.coffee is IdleTelemetry && s.coffee.sleepStateRaw == 0 &&
            s.coffeeAt?.let { now >= it && now - it <= 1500 } == true
        leverButton.isEnabled = running && !shotActive && owner?.manualShotActive != true &&
            owner?.machineControlSafetyMessage == null && !settingBusy &&
            preparationIdle &&
            s.coffeeState == DeviceState.READY && owner?.machineSettingsFresh == true && freshAwakeIdle
        dialogMachineModes?.render(owner)
        val leverFeedback = owner?.takeIf { it.pendingSetting is MachineSettingChange.LeverMode }
            ?.let { SettingsOperationFeedback.lever(it.settingWriteState) }
        leverStatus.show(settingsPresentation.leverMode(s.settings) +
            leverFeedback?.let { " · " + getString(it) }.orEmpty())
        firmwareStatus.show(firmwarePresentation.describe(owner?.coffeeFirmware,s.coffeeState,BuildConfig.MOCK_MODE && owner?.isFirmwareVmActive != true,s.coffeeFailure))
        coffeeDisconnect.isEnabled = running && !shotActive && owner?.manualShotActive != true && s.coffeeState != DeviceState.DISCONNECTED
        scaleDisconnect.isEnabled = running && !shotActive && owner?.manualShotActive != true && s.scaleState != DeviceState.DISCONNECTED
        tareButton.isEnabled = running && !shotActive && owner?.manualShotActive != true && s.scaleState == DeviceState.READY &&
            owner?.tareState !in setOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO)
        tareStatus.show(getString(when {
            owner?.manualSoftwareTareActive == true -> R.string.scale_tare_software_active
            else -> when (owner?.tareState ?: StandaloneTare.State.IDLE) {
                StandaloneTare.State.IDLE -> R.string.scale_tare_idle
                StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO -> R.string.scale_tare_waiting
                StandaloneTare.State.CONFIRMED -> R.string.scale_tare_confirmed
                StandaloneTare.State.FAILED -> R.string.scale_tare_failed
                StandaloneTare.State.UNKNOWN -> R.string.scale_tare_unknown
            }
        }))
        val liveMachine = LiveTelemetry.machine(s.coffee, s.coffeeState, s.coffeeAt, now)
        val displayMachine = LiveTelemetry.machineDisplay(s.coffee, s.coffeeState, s.coffeeAt, now)
        val coffeeFresh = liveMachine != null
        val coffeeDisplayFresh = displayMachine != null
        val idle = liveMachine as? IdleTelemetry
        val displayIdle = displayMachine as? IdleTelemetry
        val sleepBusy = owner?.sleepNowState in setOf(SleepNowTracker.State.WRITING,
            SleepNowTracker.State.WAITING_ASLEEP)
        sleepButton.isEnabled = running && !shotActive && owner?.manualShotActive != true &&
            owner?.machineControlSafetyMessage == null && !settingBusy && !sleepBusy && preparationIdle && coffeeFresh &&
            idle?.sleepStateRaw == 0
        val sleepLabel=SleepPresentation.status(owner?.sleepNowState,displayIdle?.sleepStateRaw,(s.coffee as? IdleTelemetry)?.sleepStateRaw)
        val sleepHint=SleepPresentation.hint(owner?.sleepNowState,displayIdle?.sleepStateRaw,(s.coffee as? IdleTelemetry)?.sleepStateRaw)
        sleepButton.show(getString(if((displayIdle?.sleepStateRaw==1 || sleepLabel==R.string.sleep_status_last_confirmed) && !sleepBusy) R.string.task_shell_machine_asleep else R.string.home_sleep_button))
        sleepStatus.show(getString(sleepLabel)+(sleepHint?.let { " · "+getString(it) } ?: ""))
        alarmStatus.show(machineAlarms.describe(s.alarmBits, s.alarmAt, now))
        val compactStatus = resources.configuration.screenWidthDp < 400
        coffee.show(if (compactStatus) getString(R.string.home_coffee_compact, if (coffeeDisplayFresh) getString(R.string.home_live) else DeviceStatusText.coffeeLabel(this,s.coffeeState,s.coffeeFailure))
            else getString(R.string.home_coffee_status, DeviceStatusText.coffeeLabel(this,s.coffeeState,s.coffeeFailure), if (coffeeDisplayFresh) getString(R.string.home_live_suffix) else ""))
        coffeeDot.showDot(when (s.coffeeState) {
            DeviceState.READY -> R.color.mobile_success
            DeviceState.FAILED, DeviceState.UNSUPPORTED -> R.color.mobile_danger
            else -> R.color.mobile_muted
        })
        val liveCompensation = owner?.displayBrewCompensationTenthsC
        when (val frame = displayMachine) {
            is IdleTelemetry -> {
                brewTemperature.show(BrewTemperatureDisplay.correctedOrNull(frame, liveCompensation)?.let { "${number(it)} °C" } ?: "—")
                brewPressure.show("${frame.brewPressureTenthsBar / 10.0} bar")
                steamTemperature.show("${number(frame.steamTemperatureHundredthsC)} °C")
                steamPressure.show("${frame.steamPressureTenthsBar / 10.0} bar")
            }
            is ExtractionTelemetry -> {
                brewTemperature.show(BrewTemperatureDisplay.correctedOrNull(frame, liveCompensation)?.let { "${number(it)} °C" } ?: "—")
                brewPressure.show("${frame.pressureTenthsBar / 10.0} bar")
                steamTemperature.show("—")
                steamPressure.show("—")
            }
            else -> listOf(brewTemperature, brewPressure, steamTemperature, steamPressure).forEach { it.show("—") }
        }
        val liveScale = LiveTelemetry.scale(owner?.displayScaleObservation(s.scaleObservation) ?: s.scaleObservation, s.scaleState, now)?.hundredthsGram
        scale.show(if (compactStatus) getString(R.string.home_scale_compact, if (liveScale != null) getString(R.string.home_live) else label(s.scaleState))
            else getString(R.string.home_scale_status, label(s.scaleState), if (liveScale != null) getString(R.string.home_live_suffix) else ""))
        machineCardState.show(DeviceStatusText.coffeeLabel(this,s.coffeeState,s.coffeeFailure) + if (coffeeDisplayFresh) getString(R.string.home_live_suffix) else "")
        scaleCardState.show(label(s.scaleState) + if (liveScale != null) getString(R.string.home_live_suffix) else "")
        fun cardColor(state: DeviceState, live: Boolean) = if (state in setOf(DeviceState.FAILED, DeviceState.UNSUPPORTED))
            getColor(R.color.mobile_danger) else if (live) getColor(R.color.home_legacy_device_ready) else productStyle.muted
        machineCardState.setTextColor(cardColor(s.coffeeState, coffeeDisplayFresh))
        scaleCardState.setTextColor(cardColor(s.scaleState, liveScale != null))
        machineStatusCard.contentDescription = getString(R.string.home_visual_open_device_status, getString(R.string.home_coffee)) + ": " + machineCardState.text
        scaleStatusCard.contentDescription = getString(R.string.home_visual_open_device_status, getString(R.string.home_scale)) + ": " + scaleCardState.text
        scaleDot.showDot(when (s.scaleState) {
            DeviceState.READY -> R.color.mobile_success
            DeviceState.FAILED, DeviceState.UNSUPPORTED -> R.color.mobile_danger
            else -> R.color.mobile_muted
        })
        val liveDeviceFlow = LiveTelemetry.scale(s.scaleObservation, s.scaleState, now)?.let {
            it.deviceFlowHundredths.takeIf { _ -> it.capabilities.deviceFlow }
        }
        scaleWeight.show("${liveScale?.let(::number) ?: "—"} g" +
            "  ·  ${liveDeviceFlow?.let(::number) ?: "—"} g/s")
        val app = application as MobileApplication
        val library = app.curves
        val selected = getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)?.let(library::find)
        val cupActive = shotActive || owner?.manualShotActive == true
        recentCurves.updateAvailability()
        val displayed = if (cupActive) owner?.chartCurveId?.let(library::find) else selected
        val title = displayed?.name ?: getString(if (cupActive && owner?.chartCurveId == "manual") R.string.extraction_manual_label
            else if (cupActive) R.string.task_brew_curve_unknown else R.string.home_curve_missing)
        selection.show(title)
        recipeDescription.show(displayed?.let { HomeRecipePresentation.from(it).description(this) }
            ?: getString(R.string.home_visual_unknown_mode))
        displayed?.let(recipeMetrics::present)
        hasRecipeMetrics = displayed != null
        selectionDetails = title + "\n\n" + (displayed?.let { getString(if (library.canStart(it))
            R.string.home_curve_startable else R.string.home_curve_readonly) + "\n" + it.details } ?: "") + "\n\n" + getString(R.string.task_brew_preview_note)
        val targets = displayed?.let(CurveStageParameters::pressureTargets).orEmpty()
        if (stagePreview.targets != targets) stagePreview.targets = targets
        val previewDescription = getString(R.string.task_brew_preview_note) + " " +
            targets.mapIndexed { index, target -> getString(R.string.chart_stage, (index + 1).toString()) +
                " " + String.format(Locale.ROOT, "%.1f bar", target / 10.0) }.joinToString(", ")
        if (stagePreview.contentDescription?.toString() != previewDescription)
            stagePreview.contentDescription = previewDescription
        previewUnavailable.show(getString(R.string.task_brew_no_pressure_preview))
        stageFallbackText.show(getString(R.string.task_brew_compact_preview) + "\n" +
            getString(R.string.task_brew_preview_note) + "\n" +
            (if (hasRecipeMetrics) recipeMetrics.contentDescription.toString() + "\n" else "") +
            if (targets.isEmpty()) getString(R.string.task_brew_no_pressure_preview) else
                targets.mapIndexed { index, target -> getString(R.string.chart_stage, (index + 1).toString()) +
                    " · " + String.format(Locale.ROOT, "%.1f bar", target / 10.0) }.joinToString("\n"))
        updateStagePreviewVisibility()
        brewButton.show(when {
            cupActive -> getString(R.string.task_brew_live_state)
            selected == null -> getString(R.string.home_curve_select)
            !library.canStart(selected) -> getString(R.string.home_curve_replace)
            else -> getString(R.string.home_curve_prepare)
        })
        browseCurvesButton.visibility = View.VISIBLE
        val profile = displayed?.let { library.resolve(it.id, owner?.scaleWeightControlActive == true) }
        temperatureSummary.show(getString(R.string.task_brew_temperature,
            owner?.currentCorrectedBrewTemperature()?.let(::number) ?: "—", profile?.temperatureC?.toString() ?: "—"))
        val doseResult = app.beanPreparationResult
        val dose = doseResult.getOrNull()?.current()
        val effectiveBean = if (doseResult.isSuccess) app.effectiveBeanState(includeExplicitPending = true)
            else DefaultBeanResolver.EffectiveBeanState.None
        val useEffectiveDefault = doseResult.isSuccess && (dose == null || (dose.shotId != null && dose.associated)) &&
            effectiveBean !is DefaultBeanResolver.EffectiveBeanState.None &&
            effectiveBean !is DefaultBeanResolver.EffectiveBeanState.ExplicitOverride
        if (useEffectiveDefault) {
            when (effectiveBean) {
                is DefaultBeanResolver.EffectiveBeanState.DefaultReady -> {
                    beanSummary.show(effectiveBean.beanName)
                    doseStateSummary.show(getString(R.string.home_dose_default_ready))
                    doseQuantity.visibility = View.VISIBLE
                    doseUnit.visibility = View.VISIBLE
                    doseQuantity.show(BeanQuantity.formatGrams(effectiveBean.doseMg))
                }
                is DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot -> {
                    beanSummary.show(effectiveBean.defaultBeanName)
                    doseStateSummary.show(getString(R.string.home_dose_default_skipped))
                    doseQuantity.visibility = View.GONE
                    doseUnit.visibility = View.GONE
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient -> {
                    beanSummary.show(effectiveBean.beanName)
                    doseStateSummary.show(getString(R.string.home_dose_default_unavailable))
                    doseQuantity.visibility = View.VISIBLE
                    doseUnit.visibility = View.VISIBLE
                    doseQuantity.show(BeanQuantity.formatGrams(effectiveBean.remainingMg))
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted -> {
                    beanSummary.show(effectiveBean.beanName)
                    doseStateSummary.show(getString(R.string.home_dose_default_unavailable))
                    doseQuantity.visibility = View.GONE
                    doseUnit.visibility = View.GONE
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultArchived -> {
                    beanSummary.show(effectiveBean.beanName)
                    doseStateSummary.show(getString(R.string.home_dose_default_unavailable))
                    doseQuantity.visibility = View.GONE
                    doseUnit.visibility = View.GONE
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultMissing -> {
                    beanSummary.show(effectiveBean.beanName ?: getString(R.string.task_brew_dose_entry))
                    doseStateSummary.show(getString(R.string.home_dose_default_unavailable))
                    doseQuantity.visibility = View.GONE
                    doseUnit.visibility = View.GONE
                }
                else -> Unit
            }
        } else {
            val matches = dose?.let { value -> app.beanInventoryResult.getOrNull()?.events()?.any {
                it.eventId == value.eventId && it.batchId == value.batchId &&
                    it.kind == io.openhoyi.bean.InventoryEventKind.CONSUME && it.deltaMg == -value.amountMg
            } }
            val doseState = when {
                doseResult.isFailure -> R.string.task_brew_dose_unavailable
                dose == null -> R.string.task_brew_dose_missing
                dose.shotId != null && !dose.associated -> R.string.task_brew_dose_association
                dose.shotId != null -> R.string.task_brew_dose_previous
                dose.deductOnBrew -> R.string.task_brew_dose_prepared
                dose.attempted && !dose.confirmed -> R.string.task_brew_dose_pending
                dose.confirmed && matches != true -> R.string.task_brew_dose_conflict
                dose.confirmed -> R.string.task_brew_dose_confirmed
                else -> R.string.task_brew_dose_selected
            }
            beanSummary.show(dose?.let { app.beanDisplayNameFor(it.beanId, it.beanName) } ?: getString(R.string.task_brew_dose_entry))
            doseStateSummary.show(getString(doseState))
            doseQuantity.visibility = if (dose == null) View.GONE else View.VISIBLE
            doseUnit.visibility = doseQuantity.visibility
            if (dose != null) doseQuantity.show(BeanQuantity.formatGrams(dose.amountMg))
        }
        val stats = displayed?.let { app.curveUsageResult.getOrNull()?.stats(it.id) }
        usageSummary.show(when {
            app.curveUsageResult.isFailure -> getString(R.string.task_brew_usage_unavailable)
            stats == null || (stats.count == 0L && stats.lastUsedAtMs == null) -> getString(R.string.task_brew_usage_empty)
            else -> getString(R.string.task_brew_usage, stats.count.toString(), stats.lastUsedAtMs?.let {
                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT,
                    app.languagePreferences.current.locale).format(java.util.Date(it))
            } ?: "—")
        } + "\n" + getString(R.string.task_brew_history_entry))
        val presetPrefs = getSharedPreferences("presets", MODE_PRIVATE)
        presetButtons.forEachIndexed { index, button ->
            val slot = index + 1
            val id = PresetSlots.curveId(slot, presetPrefs.getString(PresetSlots.key(slot), null), library)
            val item = library.find(id)
            val label = getString(R.string.home_slot_curve, PresetSlots.label(slot), if (id == PresetSlots.EMPTY) getString(R.string.curve_slot_choose) else item?.name ?: id)
            if (button.text.toString() != label) button.text = label
        }
        val keys = s.candidates.map { "${it.address}:${it.advertisedName}:${it.scaleProtocolId}:${it.scaleModeReady}:${service?.scaleModeReady(it.address, it.scaleProtocolId)}" }
        if (keys != candidateKeys) {
            candidateKeys = keys; candidates.removeAllViews()
            s.candidates.forEach { device ->
                ScaleCapabilityPresentation.candidateSummary(this, device.scaleProtocolId)?.let { summary ->
                    HoyiUi.label(this, candidates, summary, 14, muted = true)
                }
                if (device.candidateRole == DeviceRole.BOOKOO &&
                    device.scaleProtocolId == io.openhoyi.session.LumicurveScaleProtocolAdapter.id &&
                    !device.scaleModeReady
                ) {
                    HoyiUi.label(this, candidates, getString(R.string.scale_lumicurve_switch_basic_hint), 12, muted = true)
                }
                button(candidates, getString(R.string.home_candidate, device.advertisedName, getString(if (device.candidateRole == DeviceRole.COFFEE) R.string.home_coffee else R.string.home_scale))) { choose(device) }
            }
        }
    }
    private fun label(state: DeviceState): String = when (state) {
        DeviceState.READY -> getString(R.string.home_connected); DeviceState.DISCONNECTED -> getString(R.string.device_state_disconnected); DeviceState.FAILED -> getString(R.string.device_state_failed)
        DeviceState.UNSUPPORTED -> getString(R.string.device_state_unsupported); else -> getString(R.string.device_state_connecting)
    }
    private fun TextView.show(value: String) { if (text.toString() != value) text = value }
    private fun number(hundredths: Int) = String.format(Locale.ROOT, "%.2f", hundredths / 100.0)
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun dotShape(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(when (color) { R.color.mobile_success -> getColor(R.color.home_legacy_device_ready); R.color.mobile_muted -> productStyle.muted; else -> getColor(color) })
    }
    private fun View.showDot(colorResource: Int) {
        val color = when (colorResource) { R.color.mobile_success -> getColor(R.color.home_legacy_device_ready); R.color.mobile_muted -> productStyle.muted; else -> getColor(colorResource) }
        val dot = background as? GradientDrawable
        // Replacing an unchanged background emits native accessibility subtree events.
        if (dot == null) background = dotShape(colorResource)
        else if (dot.color?.defaultColor != color) dot.setColor(color)
    }
    private fun updateStagePreviewVisibility() {
        fun View.visibleWhen(show: Boolean) {
            val next = if (show) View.VISIBLE else View.GONE
            if (visibility != next) visibility = next
        }
        recipeMetrics.visibleWhen(hasRecipeMetrics && !textStagePreview)
        stagePreview.visibleWhen(!textStagePreview && stagePreview.targets.isNotEmpty())
        previewUnavailable.visibleWhen(!textStagePreview && stagePreview.targets.isEmpty())
        previewNote.visibleWhen(!textStagePreview)
        stageFallback.visibleWhen(textStagePreview)
    }

    private fun statusDot(parent: LinearLayout): View = View(this).apply {
        background = dotShape(R.color.mobile_muted)
        parent.addView(this, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(8) })
    }
    private fun text(parent: LinearLayout, value: String, size: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value; textSize = size.toFloat(); setTextColor(getColor(R.color.mobile_text))
            includeFontPadding = false
            productStyle.apply(this, when {
                size >= 40 -> TaskProductVisualStyle.largeValue
                size >= 24 -> TaskProductVisualStyle.title
                size >= 20 -> TaskProductVisualStyle.section
                size <= 14 -> TaskProductVisualStyle.auxiliary
                bold -> TaskProductVisualStyle.action
                else -> TaskProductVisualStyle.body
            }, secondary = size <= 14)
            setPadding(0, 0, 0, 0)
            parent.addView(this)
        }
    private fun card(parent: LinearLayout, title: String) = HoyiUi.card(this, parent, title)
    private fun button(parent: LinearLayout, value: String, primary: Boolean = false, action: () -> Unit) =
        productStyle.button(HoyiUi.button(this, parent, value, primary = primary, action = action), primary)
    private fun workbenchLink(parent: LinearLayout, value: String, action: () -> Unit) =
        productStyle.button(HoyiUi.button(this, parent, value, action = action)).apply {
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        }
    companion object { private const val PERMISSIONS = 12; private const val ENABLE = 13; private const val EXPORT = 14 }
}
