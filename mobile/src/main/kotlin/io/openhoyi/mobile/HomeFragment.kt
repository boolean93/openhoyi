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
import android.text.SpannableString
import android.text.Spanned
import android.text.InputFilter
import android.text.InputType
import android.text.style.RelativeSizeSpan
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
class HomeFragment : androidx.fragment.app.Fragment() {
    private val host get() = requireActivity() as MainActivity
    private val application get() = host.application
    private val MODE_PRIVATE=android.content.Context.MODE_PRIVATE
    private val RESULT_OK=android.app.Activity.RESULT_OK
    private val serviceObserver:(MobileService?)->Unit={service=it;render()}
    private fun getColor(id:Int)=requireContext().getColor(id)
    private fun getSharedPreferences(name:String,mode:Int)=host.getSharedPreferences(name,mode)
    private fun checkSelfPermission(permission:String)=host.checkSelfPermission(permission)
    private fun <T> getSystemService(serviceClass:Class<T>):T?=host.getSystemService(serviceClass)
    internal lateinit var feedbackUi: BrewFeedbackDialog
        private set
    private val machineAlarms by lazy { MachineAlarms(host) }
    private val settingsPresentation by lazy { MachineSettingsPresentation(host) }
    private val firmwarePresentation by lazy { FirmwarePresentation(host) }
    private var service: MobileService? = null
    private var visible = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var safetyWarning: TextView
    private lateinit var recoveryNotice: HomeRecoveryNotice
    private lateinit var connectBanner: HomeConnectBanner
    private lateinit var prominentAlarm: TextView
    private lateinit var acknowledgeManual: Button
    private lateinit var coffee: TextView
    private lateinit var coffeeDot: View
    private lateinit var brewTemperature: TextView
    private val boilerExceptions = mutableMapOf<HoyiSwitch, Button>()
    private data class BoilerTargetControls(val decrease: HomeBoilerTargetButton, val increase: HomeBoilerTargetButton)
    private val boilerTargetControls = mutableMapOf<BoilerTargetSteps.Boiler, BoilerTargetControls>()
    private var renderingBoilerSwitch = false
    private val boilerDisplay = HomeBoilerDialHold()
    private val boilerDials = mutableListOf<BoilerTemperatureDial>()
    private lateinit var brewBoilerTemperature: TextView
    private lateinit var brewBoilerPressure: TextView
    private lateinit var steamBoilerTemperature: TextView
    private lateinit var steamBoilerPressure: TextView
    private lateinit var brewBoilerTarget: TextView
    private lateinit var steamBoilerTarget: TextView
    private lateinit var brewBoilerToggle: HoyiSwitch
    private lateinit var steamBoilerToggle: HoyiSwitch
    private var lastCurveReference: HomeLastCurve.Reference? = null
    private var lastCurveState: HomeLastCurve = HomeLastCurve.Empty
    private var lastCurveDirty = true
    private var previousCupActive = false
    private lateinit var quickRow: LinearLayout
    private var quickBottomSpacer: View? = null
    private lateinit var brewPressure: TextView
    private lateinit var steamTemperature: TextView
    private lateinit var steamPressure: TextView
    private lateinit var leverStatus: TextView
    private lateinit var leverButton: Button
    private lateinit var machineModes: MachineModeControls
    private lateinit var boilerRow: MachineHomeView
    private lateinit var waterTankBar: WaterTankHomeBar
    private var studioBentoFooter: HomeStudioBentoFooter? = null
    private var waterTankDetailDialog: WaterTankDetailDialog? = null
    private var unsubscribeWaterTank: (() -> Unit)? = null
    private val refreshUndoExpiry = Runnable { if (visible) render() }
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
    private lateinit var brewButton: Button
    private lateinit var browseCurvesButton: Button
    private lateinit var presetButtons: List<Button>
    private lateinit var directPresets: HomePresetGrid
    private var presetVisualsDirty = true
    private var customCurveRevision = -1L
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
    private val transientDialogs = mutableListOf<AlertDialog>()
    private fun showTransient(builder: AlertDialog.Builder) {
        transientDialogs += AppDialog.show(builder.create())
    }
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
    private val homeAccent get() = productStyle.homeAccent
    private val productStyle by lazy { TaskProductVisualStyle(host) }
    private val warningStyle by lazy { ExtractionHistoryVisualStyle(host) }
    private val presetBinding by lazy { HomePresetBinding(productStyle) }
    private lateinit var temperatureSummary: TextView
    private lateinit var usageSummary: TextView
    private lateinit var recentCurves: HomeRecentCurves
    private var selectionDetails = ""
    private lateinit var quickPresets: Button
    private val refresh = object : Runnable {
        override fun run() { render(); if (visible) handler.postDelayed(this, 250) }
    }
    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): View {
        boilerDials.clear()
        boilerExceptions.clear()
        boilerTargetControls.clear()
        studioBentoFooter = null
        feedbackUi = BrewFeedbackDialog(host, savedInstanceState)
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(productStyle.homePage)
            host.installPageBackdrop(this, productStyle.homePage)
        }
        val phoneHome = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val compactType = HomePortraitBudget.compactTypography(
            resources.configuration.screenWidthDp, resources.configuration.screenHeightDp)
        val shortHome = TaskLayoutPolicy.compactHome(resources.configuration.screenHeightDp, phoneHome)
        val phoneLandscapeHome = TaskLayoutPolicy.isPhoneLandscape(
            portrait = phoneHome,
            smallestScreenWidthDp = resources.configuration.smallestScreenWidthDp,
            availableHeightDp = resources.configuration.screenHeightDp,
        )
        val compactLandscape = !phoneHome && (shortHome || resources.configuration.screenWidthDp < 800)
        val spaciousHome = !phoneHome && !compactLandscape
        val anchorPhoneShortcuts = phoneHome && resources.configuration.screenWidthDp in 1 until 600
        // Redistribute the roomy landscape lead-in; keep the compact row budget
        // and portrait header unchanged. Portrait can scroll into its trailing inset.
        // Very short landscapes keep the existing one-dp inset so the entire
        // 48dp shortcut target remains reachable without compulsory scrolling.
        val shortcutBottomBreathingRoom = if (!shortHome) 8 else 0
        val pageSideDp = if (compactLandscape) 12 else 22
        val pageSide = dp(pageSideDp)
        val topBannerEndMargin = dp(HomeTopBannerLayout.topOverlayEndMarginDp(phoneHome, shortHome, pageSideDp))
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val inset = if (shortHome) 1 else 4
            setPadding(pageSide, dp(inset), pageSide, dp(inset + shortcutBottomBreathingRoom))
            clipToPadding = false
            // A light card's native elevation can extend outside the final row,
            // but the ScrollView still clips to the actual app viewport.
            if (!phoneHome || !HoyiUi.dark(host)) clipChildren = false
        }
        val shortcutOutset = dp(if (phoneHome) 3 else if (shortHome) 0 else 6)
        val todayMenuButton = object : FrameLayout(host) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = "product/home/today-menu"
            contentDescription = getString(R.string.today_menu_open_cd)
            tooltipText = getString(R.string.today_menu_title)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            keepOwnBackdropTreatment()
            val darkTheme = HoyiUi.dark(host)
            val fgColor = when {
                productStyle.studio && !darkTheme -> android.graphics.Color.parseColor("#3A3A3F")
                productStyle.studio && darkTheme -> android.graphics.Color.parseColor("#D8D8DE")
                !darkTheme -> android.graphics.Color.parseColor("#2E3A40")
                else -> android.graphics.Color.parseColor("#DCE6E5")
            }
            val pillRadiusPx = dp(999).toFloat()
            val wallpaperFill = GradientDrawable().apply {
                cornerRadius = pillRadiusPx
                setColor(if (darkTheme) 0xA8121215.toInt() else 0xB8FFFFFF.toInt())
                setStroke(dp(1).coerceAtLeast(1), if (darkTheme) 0x2EFFFFFF else 0x24000000)
            }
            fun pillRipple(contentDrawable: android.graphics.drawable.Drawable?) =
                android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(productStyle.selected),
                    contentDrawable,
                    GradientDrawable().apply {
                        cornerRadius = pillRadiusPx
                        setColor(android.graphics.Color.WHITE)
                    },
                )
            val visual = LinearLayout(host).apply {
                tag = "product/home/today-menu/visual"
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                isDuplicateParentStateEnabled = true
                setPaddingRelative(dp(9), 0, dp(9), 0)
                background = pillRipple(null)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(
                    HomeVisualIcon(host, "todayMenu", fgColor, strokeDp = 1.65f),
                    LinearLayout.LayoutParams(dp(17), dp(17)),
                )
                val label = productStyle.text(
                    getString(R.string.home_today_menu_short),
                    TaskProductVisualStyle.Type(12, 500, 16),
                    "product/home/today-menu/label",
                ).apply {
                    setTextColor(fgColor)
                    setSingleLine(true)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    includeFontPadding = false
                    minHeight = 0
                }
                addView(
                    label,
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(5) },
                )
            }
            visual.observeActiveWallpaper((host.application as MobileApplication).pageBackgrounds) { photo ->
                visual.background = pillRipple(if (photo) wallpaperFill else null)
            }
            addView(
                visual,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    dp(30),
                    android.view.Gravity.CENTER,
                ),
            )
            setOnClickListener { startActivity(Intent(host, TodayBeanMenuActivity::class.java)) }
        }
        val pageScroll = ScrollView(host).apply {
            tag = "product/home/page-scroll"
            isFillViewport = true
            addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        if (!phoneHome && !shortHome) {
            val viewportHost = FrameLayout(host)
            viewportHost.addView(pageScroll, FrameLayout.LayoutParams(-1, -1))
            viewportHost.addView(
                todayMenuButton,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    dp(48),
                    android.view.Gravity.TOP or android.view.Gravity.END,
                ).apply {
                    topMargin = dp(6)
                    marginEnd = dp(16)
                },
            )
            root.addView(viewportHost, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            root.addView(pageScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        emergencyStop = Button(host).apply {
            text = getString(R.string.home_stop)
            isAllCaps = false
            textSize = 18f
            minHeight = dp(56)
            if (shortHome) {
                minimumHeight = dp(56)
                includeFontPadding = false
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            setTextColor(getColor(android.R.color.white))
            background = HoyiUi.shape(host, R.color.mobile_stop_button, 12)
            visibility = View.GONE
            setOnClickListener { service?.stopShot(); render() }
        }
        root.addView(emergencyStop, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(24), dp(4), dp(24), dp(if (phoneLandscapeHome) 12 else if (shortHome) 4 else 12))
        })
        recoveryNotice = HomeRecoveryNotice(productStyle)
        content.addView(recoveryNotice, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(if (shortHome) 2 else 4)
            marginEnd = topBannerEndMargin
            bottomMargin = dp(6)
        })
        safetyWarning = text(recoveryNotice, "", 17, true).apply { visibility = View.GONE }
        acknowledgeManual = button(recoveryNotice, getString(R.string.home_recovery_button)) {
            val active=service
            if(active!=null && active.manualSafetyMessage==null && active.splitRecoveryChoices.isNotEmpty()) {
                showSplitRecovery(active)
                return@button
            }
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
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE ->
                    getString(R.string.home_recovery_schedule_message)
                MachineWriteRecoveryState.Kind.SLEEP_NOW ->
                    getString(R.string.home_recovery_sleep_message)
                MachineWriteRecoveryState.Kind.BREW_WAIT ->
                    getString(R.string.home_recovery_preheat_message)
                else -> getString(R.string.home_recovery_shot_message)
            }
            val currentSummary = when (recoveryKind) {
                MachineWriteRecoveryState.Kind.SETTING -> service?.snapshot?.settings?.let {
                    "\n\n" + getString(R.string.recovery_guide_current_machine_summary, settingsPresentation.overview(it))
                }.orEmpty()
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE ->
                    "\n\n" + getString(
                        R.string.recovery_guide_current_machine_summary,
                        settingsPresentation.scheduleDays(service?.snapshot?.sleepFirst, service?.snapshot?.sleepSecond),
                    ) + "\n\n" + getString(R.string.recovery_guide_schedule_clear_note)
                else -> ""
            }
            val guide = service?.machineRecoveryGuide()
            AlertDialog.Builder(host).setTitle(title).setMessage(message + currentSummary)
                .setPositiveButton(getString(R.string.home_recovery_clear)) { _, _ -> service?.acknowledgeManualSafety(); render() }
                .apply {
                    if (guide?.canRefreshReadback == true) {
                        setNeutralButton(getString(R.string.recovery_guide_action_refresh)) { _, _ ->
                            service?.requestMachineSettingsReadback(includeMissingSchedule = true, force = true)
                            render()
                        }
                    } else if (recoveryKind == MachineWriteRecoveryState.Kind.SETTING &&
                        service?.canRefreshUnknownBoilerSettings == true) {
                        setNeutralButton(getString(R.string.home_boiler_refresh)) { _, _ ->
                            service?.refreshUnknownBoilerSettings()?.let(::toast)
                            render()
                        }
                    }
                }
                .setNegativeButton(getString(R.string.machine_settings_cancel), null).let(::showTransient)
        }.apply { visibility = View.GONE }
        recoveryNotice.arrange(safetyWarning, acknowledgeManual)
        connectBanner = HomeConnectBanner(
            style = productStyle,
            onConnect = { host.openCoffeeConnectionWizard() },
            onHelp = { host.openCoffeeConnectionHelp() },
        )
        content.addView(connectBanner, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(if (shortHome) 2 else 4)
            marginEnd = topBannerEndMargin
            bottomMargin = dp(6)
        })
        prominentAlarm = TextView(host).apply {
            textSize = 16f
            typeface = TaskTypography.face(context, 700)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = HoyiUi.shape(host, R.color.mobile_accent_soft, 12, R.color.mobile_border)
            visibility = View.GONE
        }
        content.addView(prominentAlarm, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(12)
            marginEnd = topBannerEndMargin
        })

        // Device controls retain their live views and write gates in an explicit panel.
        // Only this auxiliary panel scrolls; the main task surface remains fixed.
        devicePanel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        val deviceCard = devicePanel
        button(deviceCard, getString(R.string.app_settings_title)) {
            host.select(TaskDestination.SETTINGS)
        }
        button(deviceCard, getString(R.string.extraction_title)) {
            host.showExtraction()
        }
        status = text(content, getString(R.string.home_not_connected_initial), 17, true).apply { productStyle.apply(this, TaskProductVisualStyle.Type(if (compactType) 14 else 18,500,if (compactType) 20 else 26)); tag = "product/home/service-status" }
        content.removeView(status)
        val machineHeading = productStyle.row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        machineModes = MachineModeControls(host, ::changeMachineMode).apply { preserveHomeBackdrop() }
        // Landscape mode controls live immediately above the shortcut cards.
        val machineRow = if (!phoneHome) machineHeading.apply {
            tag = "product/home/machine-status"
        } else MachineModeHeader(host, machineHeading, machineModes)
        content.addView(machineRow, LinearLayout.LayoutParams(-1, -2))
        machineHeading.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        boilerRow = MachineHomeView(
            host,
            compactLandscape,
            onOpenAi = {
                // Navigation only: never selects a recipe or invokes a machine command.
                startActivity(Intent(host, AiChatActivity::class.java))
            },
            compactTopAction = if (phoneHome || shortHome) todayMenuButton else null,
        ).apply { tag = "product/home/boilers" }
        content.addView(boilerRow, LinearLayout.LayoutParams(-1, -2).apply {
            if (spaciousHome) topMargin = dp(8)
        })
        fun boiler(boiler: BoilerTargetSteps.Boiler, tagName: String, change: (Boolean) -> MachineSettingChange): List<View> {
            val steam = boiler == BoilerTargetSteps.Boiler.STEAM
            val card = productStyle.column("product/home/$tagName").apply {
                setPadding(dp(if (spaciousHome) 16 else 8), dp(if (spaciousHome) 0 else if (shortHome) 0 else 4),
                    dp(if (spaciousHome) 16 else 8), dp(if (spaciousHome) 0 else if (shortHome) 0 else 4))
            }
            boilerRow.addBoiler(card)
            val heading = productStyle.text(getString(if (steam) R.string.home_steam_boiler else R.string.home_brew_boiler),
                TaskProductVisualStyle.Type(14, 500, 20))
            val value = productStyle.text("—", TaskProductVisualStyle.Type(if (spaciousHome) 48 else if (phoneHome) 36 else 19, 700,
                if (spaciousHome) 58 else if (phoneHome) 44 else 25), "product/home/$tagName/temperature")
            value.setSingleLine(true)
            value.setHorizontallyScrolling(false)
            value.setAutoSizeTextTypeUniformWithConfiguration(16, if (spaciousHome) 48 else if (phoneHome) 36 else 19, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            val pressure = productStyle.text("—", TaskProductVisualStyle.Type(if (spaciousHome) 48 else if (phoneHome) 36 else 19, 700,
                if (spaciousHome) 58 else if (phoneHome) 44 else 25), "product/home/$tagName/pressure")
            val target = productStyle.text("—", TaskProductVisualStyle.Type(if (shortHome) 14 else 16, 400, if (shortHome) 20 else 24), "product/home/$tagName/target", true)
            target.tag = "product/home/$tagName/target"
            val toggle = HoyiSwitch(host).apply {
                tag = "product/home/$tagName/toggle"
                contentDescription = heading.text
                setOnCheckedChangeListener { _, checked ->
                    if (!renderingBoilerSwitch) changeBoilerSetting(change(checked))
                }
            }
            fun stepButton(delta: Int, symbol: String, description: Int, name: String) =
                HomeBoilerTargetButton(host) { boilerTargetButtonIdentity(service, boiler, delta) }.apply {
                    productStyle.button(this)
                    text = symbol
                    contentDescription = getString(description, heading.text)
                    tag = "product/home/$tagName/target-$name"
                    minimumWidth = dp(48)
                    minimumHeight = dp(48)
                    setPadding(0, 0, 0, 0)
                    isEnabled = false
                    setOnClickListener {
                        val owner = service
                        val identity = owner?.boilerDialDisplayIdentity
                        if (owner != null && owner.isNormalPreheatActive && boiler == BoilerTargetSteps.Boiler.BREW) {
                            confirmBoilerChangeDuringPreheat(owner) {
                                if (owner.cancelPreheatAndStepBoilerTarget(boiler, delta)) {
                                    boilerDisplay.arm(identity, target = true)
                                }
                                render()
                            }
                            return@setOnClickListener
                        }
                        if (owner?.stepHomeBoilerTarget(boiler, delta) == true) boilerDisplay.arm(identity, target = true)
                        render()
                    }
                }
            val decrease = stepButton(-1, "−", R.string.home_boiler_target_decrease, "decrease")
            val increase = stepButton(1, "+", R.string.home_boiler_target_increase, "increase")
            if (productStyle.studio) {
                val panel = StudioBoilerPanel(host, productStyle, heading, value, target, pressure, toggle, decrease, increase,
                    compactLandscape = shortHome)
                card.addView(panel, LinearLayout.LayoutParams(-1, -2))
            } else {
                val dial = BoilerTemperatureDial(host, heading, value, target, pressure, toggle,
                    steam = steam, decrease = decrease, increase = increase,
                    compactLandscape = compactLandscape).apply { keepOwnBackdropTreatment() }
                boilerDials += dial
                val initialDiameter = dp(if (spaciousHome) 200 else if (compactLandscape)
                    HomeLandscapeBudget.minimumDial(resources.configuration.fontScale) else 176)
                card.addView(dial, LinearLayout.LayoutParams(initialDiameter, initialDiameter).apply {
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                })
            }
            boilerExceptions[toggle] = button(card, "") {
                val retry = toggle.readbackRetry
                if (retry != null) retry() else refreshBoilerSettings()
            }.apply {
                tag = "product/home/$tagName/exception"
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            boilerTargetControls[boiler] = BoilerTargetControls(decrease, increase)
            return listOf(value, pressure, target, toggle)
        }
        boiler(BoilerTargetSteps.Boiler.BREW, "brew-boiler") {
            MachineSettingChange.BrewHeating(it)
        }.let { (value, pressure, target, toggle) -> brewBoilerTemperature=value as TextView; brewBoilerPressure=pressure as TextView;
            brewBoilerTarget=target as TextView; brewBoilerToggle=toggle as HoyiSwitch }
        boiler(BoilerTargetSteps.Boiler.STEAM, "steam-boiler") {
            MachineSettingChange.SteamHeating(it)
        }.let { (value, pressure, target, toggle) -> steamBoilerTemperature=value as TextView; steamBoilerPressure=pressure as TextView;
            steamBoilerTarget=target as TextView; steamBoilerToggle=toggle as HoyiSwitch }
        // FillViewport supplies an exact height only when the natural stack fits.
        // Weighted empty space then absorbs the spare room, without moving the header.
        // For an overflowing window the spacer measures zero; all controls scroll normally.
        quickBottomSpacer = if (anchorPhoneShortcuts) android.widget.Space(host).also { spacer ->
            spacer.tag = "product/home/quick-bottom-spacer"
            content.addView(spacer, LinearLayout.LayoutParams(-1, 0, 1f))
        } else null
        quickRow = productStyle.column("product/home/quick-extraction").apply { clipChildren = false; clipToPadding = false }
        content.addView(quickRow, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = -shortcutOutset; marginEnd = -shortcutOutset
        })
        HomeViewportBudget.install(root, content, boilerRow, boilerDials, phoneHome, compactType,
            compactLandscapeStop = emergencyStop.takeIf { compactLandscape },
            phoneLandscapeHome = phoneLandscapeHome,
            quickRow = quickRow)
        val classicShortLandscape = !phoneHome && !productStyle.studio && (compactLandscape || shortHome)
        waterTankBar = WaterTankHomeBar(
            context = host,
            style = productStyle,
            compactLandscape = compactLandscape || shortHome,
            portrait = phoneHome,
            singleRowCompact = classicShortLandscape,
            onOpenDetail = ::openWaterTankDetail,
            onRefill = ::refillWaterTankFromHome,
            onUndo = ::undoWaterTankRefillFromHome,
        )
        if (!phoneHome) {
            if (productStyle.studio) {
                val bento = HomeStudioBentoFooter(
                    context = host,
                    style = productStyle,
                    compactLandscape = compactLandscape || shortHome,
                    waterTankCard = waterTankBar,
                    machineModes = machineModes,
                )
                studioBentoFooter = bento
                boilerRow.setStudioControlFooter(bento)
            } else {
                val modeGroup = productStyle.row("product/home/compact-mode-group").apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(productStyle.text(getString(R.string.machine_mode_title), TaskProductVisualStyle.auxiliary).apply {
                        protectRoundedBackdropContent(productStyle.surface, dp(8), horizontalOutset = dp(4), omitForPhoto = true)
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                    addView(machineModes, LinearLayout.LayoutParams(-2, -2))
                }
                if (classicShortLandscape) {
                    val classicShortRow = LinearLayout(host).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                        isBaselineAligned = false
                        clipChildren = false
                        clipToPadding = false
                        addView(waterTankBar, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                            marginEnd = dp(8)
                        })
                        addView(modeGroup, LinearLayout.LayoutParams(-2, -2))
                    }
                    content.addView(classicShortRow, content.indexOfChild(quickRow), LinearLayout.LayoutParams(-1, -2).apply {
                        marginStart = -shortcutOutset; marginEnd = -shortcutOutset
                    })
                } else {
                    content.addView(waterTankBar, content.indexOfChild(quickRow), LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = dp(6)
                        bottomMargin = dp(6)
                    })
                    content.addView(modeGroup, content.indexOfChild(quickRow), LinearLayout.LayoutParams(-2, -2).apply {
                        gravity = android.view.Gravity.END
                        marginStart = -shortcutOutset; marginEnd = -shortcutOutset
                    })
                }
            }
        } else {
            val boilerIdx = content.indexOfChild(boilerRow)
            content.addView(waterTankBar, boilerIdx + 1, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8)
                bottomMargin = dp(4)
            })
        }
        directPresets = HomePresetGrid(host, productStyle, phoneHome, shortHome,
            columnInsetPx = 2 * (dp(22) - pageSide), onSlotClick = { slot ->
            if (slot == 0) host.openLeverCurve() else host.openShortcut(slot)
        }, onNameLongClick = { fullName ->
            AlertDialog.Builder(host).setTitle(R.string.home_preset_full_name)
                .setMessage(fullName).setPositiveButton(android.R.string.ok, null).let(::showTransient)
        }, onLeverLongClick = {
            MachineLeverRecipeUi.details(host)
        }, onLastClick = ::useLastCurve).apply {
            showSlots(lever = false, showLast = false)
        }
        quickRow.addView(directPresets, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(if (shortHome) 0 else if (phoneHome) 2 else 10 - shortcutBottomBreathingRoom)
        })
        val machineChip = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        val scaleChip = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        coffeeDot = statusDot(machineChip)
        coffee = text(machineChip, getString(R.string.home_coffee_initial), 14, true)
        scaleDot = statusDot(scaleChip)
        scale = text(scaleChip, getString(R.string.home_scale_initial), 14, true)
        scanButton = button(deviceCard, getString(R.string.home_scan)) { enableAndScan() }
        candidates = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        deviceCard.addView(candidates)
        firmwareStatus = text(deviceCard, getString(R.string.home_firmware_initial), 14)
        alarmStatus = text(deviceCard, getString(R.string.home_alarm_initial), 14)
        leverStatus = text(deviceCard, getString(R.string.settings_lever_missing), 14)
        sleepStatus = text(deviceCard, getString(R.string.home_sleep_initial), 14)
        leverButton = button(deviceCard, getString(R.string.machine_mode_title)) { chooseLeverMode() }
        sleepButton = button(deviceCard, getString(R.string.home_sleep_button)) { sleepNow() }.apply {setSingleLine(true);maxLines=1}
        button(deviceCard, getString(R.string.home_settings_button)) { startActivity(Intent(host, MachineSettingsActivity::class.java)) }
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
            if (owner?.running == true) toast(getString(R.string.home_shutdown_busy)) else host.releaseServiceBinding()
            render()
        }

        val metrics = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        text(deviceCard, getString(R.string.task_brew_machine_readings), 16, true)
        deviceCard.addView(metrics, LinearLayout.LayoutParams(-1, -2))
        var metricRow: LinearLayout? = null
        var metricIndex = 0
        val metricColumns = if (HoyiUi.wide(host)) 4 else 2
        fun metric(label: String): TextView {
            if (metricIndex++ % metricColumns == 0) {
                metricRow = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
                metrics.addView(metricRow, LinearLayout.LayoutParams(-1, -2))
            }
            val box = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            metricRow!!.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
            HoyiUi.label(host, box, label, 12, muted = true)
            return HoyiUi.label(host, box, "—", 16, true)
        }
        brewTemperature = metric(getString(R.string.home_brew_temperature))
        brewPressure = metric(getString(R.string.home_brew_pressure))
        steamTemperature = metric(getString(R.string.home_steam_temperature))
        steamPressure = metric(getString(R.string.home_steam_pressure))

        val workspace = TaskWorkspaceLayout(host, boundedSecondaryViewport = true)
        devicePanel.addView(workspace, LinearLayout.LayoutParams(-1, dp(360)).apply { topMargin = dp(8) })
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
        right.addView(ScrollView(host).apply {
            tag = "product/home/cup/body-scroll"; isFillViewport = false; addView(secondary)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        val recipeIdentity = productStyle.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        primary.addView(recipeIdentity, LinearLayout.LayoutParams(-1, -2))
        val recipeWords = object : LinearLayout(host) {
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
                AlertDialog.Builder(host).setTitle(getString(R.string.home_current_curve))
                    .setMessage(selectionDetails).setPositiveButton(android.R.string.ok, null).let(::showTransient)
            }
        }
        recipeDescription = productStyle.text(getString(R.string.home_visual_unknown_mode), TaskProductVisualStyle.auxiliary,
            "product/home/recipe-description", true)
        recipeWords.addView(recipeDescription)
        browseCurvesButton = workbenchLink(recipeIdentity, getString(R.string.home_curve_browse)) {
            host.select(TaskDestination.CURVES)
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(144), -2).apply { marginStart = dp(16) } }
        recipeMetrics = TaskProductRecipeMetrics(host, productStyle).apply { visibility = View.GONE; tag = "home-recipe-metrics" }
        primary.addView(recipeMetrics, LinearLayout.LayoutParams(-1, -2))
        val summaryRule = View(host).apply { setBackgroundColor(productStyle.border); tag = "product/home/summary-divider" }
        primary.addView(summaryRule, LinearLayout.LayoutParams(-1, dp(1)))
        val stageHeading = productStyle.text(getString(R.string.curve_library_stage_heading), TaskProductVisualStyle.section, "product/home/stage-title")
        productStyle.add(primary, stageHeading, 8)
        stagePreview = CurveStageView(host).apply {
            minimumHeight = dp(160); tag = "stage-preview"; pressureColor = true; productVisualStyle = this@HomeFragment.productStyle
        }
        primary.addView(stagePreview, LinearLayout.LayoutParams(-1, 0, 1f))
        previewUnavailable = text(primary, "", 14).apply { visibility = View.GONE }
        previewNote = text(primary, getString(R.string.task_brew_preview_note), 14)
        val fallbackBody = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        stageFallbackText = text(fallbackBody, "", 14)
        stageFallback = ScrollView(host).apply {
            tag = "stage-fallback"; isFillViewport = false; visibility = View.GONE
            addView(fallbackBody)
        }
        primary.addView(stageFallback, LinearLayout.LayoutParams(-1, 0, 1f))
        recentCurves = HomeRecentCurves(host, primary, secondary,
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
            setOnClickListener { startActivity(Intent(host, BeanPreparationActivity::class.java)) }
        }
        beanRow.addView(beanSummary, LinearLayout.LayoutParams(0, -2, 1f))
        productStyle.action(beanRow, getString(R.string.home_visual_change), "product/home/change-bean", top = 0) {
            startActivity(Intent(host, BeanPreparationActivity::class.java))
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
            startActivity(Intent(host, BeanPreparationActivity::class.java))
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
            setOnClickListener { host.select(TaskDestination.HISTORY) }
        }
        presetPanel = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        button(presetPanel, getString(R.string.lever_title)) {
            presetDialog?.dismiss(); MachineLeverRecipeUi.details(host)
        }
        presetButtons = PresetSlots.userFacing.map { slot ->
            button(presetPanel, getString(R.string.home_slot, PresetSlots.label(slot))) {
                presetDialog?.dismiss()
                host.openShortcut(slot)
            }
        }
        quickPresets = workbenchLink(preparationDetails, getString(R.string.home_quick_curves)) { showQuickPresets() }
        workbenchLink(preparationDetails, getString(R.string.dose_title)) { startActivity(Intent(host, BeanPreparationActivity::class.java)) }
        workbenchLink(preparationDetails, getString(R.string.scale_title)) { host.select(TaskDestination.SCALE) }
        val actionDock = TaskActionDock(host, edgeInsetDp = 0, fullWidthContent = true).apply { tag = "product/home/dock" }
        right.addView(actionDock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val confirmation = productStyle.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        confirmation.addView(HomeVisualIcon(host, "info", productStyle.muted), LinearLayout.LayoutParams(dp(24), dp(24)))
        confirmation.addView(productStyle.text(getString(R.string.home_quick_curves_hint),
            TaskProductVisualStyle.auxiliary, "product/home/confirmation", true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        productStyle.add(actionDock, confirmation)
        brewButton = button(actionDock, getString(R.string.home_curve_select), primary = true) {
            val library = (application as MobileApplication).curves
            val item = getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)?.let(library::find)
            val active = service?.let { ShotGate.active(it.shotState) || it.manualShotActive } == true
            if (active || (item != null && library.canStart(item))) host.showExtraction()
            else host.select(TaskDestination.CURVES)
        }
        HomeVisualIcon.buttonIcon(brewButton, "chevron")
        productStyle.action(actionDock, getString(R.string.home_visual_show_details), "product/home/details") { showDevicePanel() }
        render()
        return root
    }
    private fun showQuickPresets() {
        if (presetDialog?.isShowing == true) return
        (presetPanel.parent as? android.view.ViewGroup)?.removeView(presetPanel)
        presetDialog = AlertDialog.Builder(host).setTitle(getString(R.string.home_quick_curves))
            .setMessage(getString(R.string.home_quick_curves_hint))
            .setView(ScrollView(host).apply { addView(presetPanel) })
            .setNegativeButton(android.R.string.cancel, null).create().also { dialog ->
                dialog.setOnDismissListener {
                    (presetPanel.parent as? android.view.ViewGroup)?.removeView(presetPanel)
                    presetDialog = null
                }
                AppDialog.show(dialog)
            }
    }
    private fun showDevicePanel() {
        host.openSettingsSection("devices")
    }
    private fun resolveWaterTankAddress(owner: MobileService? = service): String? {
        val store = (application as MobileApplication).waterTankStore
        return owner?.waterTankAddress
            ?: store.lastActiveMachineAddress()
            ?: getSharedPreferences("devices", MODE_PRIVATE).getString("coffee", null)
                ?.let(WaterTankMeter::normalizeAddressOrNull)
    }
    private fun resolveWaterTankDisplayState(owner: MobileService? = service, nowMs: Long = SystemClock.elapsedRealtime()): WaterTankDisplayState? {
        owner?.waterTankDisplayState(nowMs)?.let { return it }
        val store = (application as MobileApplication).waterTankStore
        val addr = resolveWaterTankAddress(owner) ?: return null
        val rec = store.recordFor(addr)
        return WaterTankPolicy.projectDisplay(
            record = rec,
            connected = false,
            liveSettings = null,
            activeC11 = false,
            activeC16 = false,
            undo = store.activeUndoFor(addr),
            nowElapsedMs = nowMs,
        )
    }
    private fun refillWaterTankFromHome() {
        val addr = resolveWaterTankAddress() ?: return
        val store = (application as MobileApplication).waterTankStore
        store.markRefilled(addr, armUndo = true)
        handler.removeCallbacks(refreshUndoExpiry)
        handler.postDelayed(refreshUndoExpiry, WaterTankPolicy.UNDO_WINDOW_MS + 50L)
        render()
    }
    private fun undoWaterTankRefillFromHome() {
        val addr = resolveWaterTankAddress() ?: return
        val store = (application as MobileApplication).waterTankStore
        if (store.undoRefill(addr)) {
            handler.removeCallbacks(refreshUndoExpiry)
            render()
        }
    }
    private fun openWaterTankDetail() {
        if (waterTankDetailDialog?.dialog?.isShowing == true) return
        val addr = resolveWaterTankAddress() ?: return
        val store = (application as MobileApplication).waterTankStore
        waterTankDetailDialog = WaterTankDetailDialog(
            activity = host,
            address = addr,
            store = store,
            liveStateProvider = { resolveWaterTankDisplayState() },
            onOpenCapacitySettings = { host.openSettingsSection("machine") },
            onDismissed = { waterTankDetailDialog = null; render() },
        )
    }
    override fun onResume() {
        super.onResume()
        feedbackUi.start()
        recentCurves.refresh()
        // Assignment happens on the library page; returning here refreshes tiles once.
        // Telemetry renders every 250 ms and must not rescan the entire curve catalog.
        presetVisualsDirty = true
        lastCurveDirty = true
        visible = true
        unsubscribeWaterTank?.invoke()
        unsubscribeWaterTank = (application as MobileApplication).waterTankStore.observe {
            handler.post { if (visible) render() }
        }
        host.observeService(serviceObserver)
        handler.post(refresh)
    }
    override fun onPause() {
        feedbackUi.leave(host.isChangingConfigurations)
        visible = false; handler.removeCallbacks(refresh); handler.removeCallbacks(refreshUndoExpiry)
        unsubscribeWaterTank?.invoke(); unsubscribeWaterTank = null
        waterTankDetailDialog?.dialog?.dismiss(); waterTankDetailDialog = null
        boilerDisplay.clear()
        boilerDials.forEach(BoilerTemperatureDial::suspendMotion)
        transientDialogs.forEach { it.dismiss() }; transientDialogs.clear()
        deviceDialog?.dismiss()
        presetDialog?.dismiss()
        recentCurves.dismiss()
        host.removeServiceObserver(serviceObserver); service=null;super.onPause()
    }
    private fun missingBle(): List<String> {
        val required = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }
    private fun enableAndScan() {
        val missing = missingBle()
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), PERMISSIONS); return }
        if (!BuildConfig.MOCK_MODE) {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null) { toast(getString(R.string.home_bluetooth_unsupported)); return }
            try { if (!adapter.isEnabled) { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE); return } }
            catch (_: SecurityException) { toast(getString(R.string.home_permission_expired)); return }
        }
        if (!host.ensureServiceForScan()) toast(getString(R.string.home_bind_failed))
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
        if (device.candidateRole == DeviceRole.BOOKOO) { device.scaleProtocolId?.let { service?.connectScale(device.address, it) }; return }
        if (service?.connectRememberedCoffee(device.address) != RememberedCoffeeConnection.PASSWORD_REQUIRED) return
        val input = EditText(host).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6)); hint = getString(R.string.home_password_hint)
            isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val dialog = AlertDialog.Builder(host).setTitle(getString(R.string.home_connect_coffee_title))
            .setMessage(getString(R.string.coffee_guide_password_dialog_message))
            .setView(input).setPositiveButton(getString(R.string.home_connect), null).setNegativeButton(getString(R.string.machine_settings_cancel), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = input.text.toString()
                if (!password.matches(Regex("[0-9]{6}"))) input.error = getString(R.string.home_password_error)
                else { service?.connectCoffee(device.address, password); input.text.clear(); dialog.dismiss() }
            }
        }
        dialog.setOnDismissListener { input.text.clear() }
        AppDialog.show(dialog)
        transientDialogs += dialog
    }
    private fun showSplitRecovery(owner:MobileService) {
        val choices=owner.splitRecoveryChoices
        if(choices.isEmpty())return
        fun title(choice:CanonicalMachineOperationBroker.RecoveryChoice):String =
            when(val target=choice.entry.target) {
                is io.openhoyi.session.SplitMachineWriteJournal.Target.Weekly -> getString(R.string.home_recovery_schedule_title)
                is io.openhoyi.session.SplitMachineWriteJournal.Target.Boiler ->
                    getString(if(target.boiler==io.openhoyi.session.SplitMachineWriteJournal.Target.BoilerId.BREW)
                        R.string.home_brew_boiler else R.string.home_steam_boiler)
                null -> getString(R.string.home_recovery_button)
            }
        AlertDialog.Builder(host).setTitle(R.string.home_recovery_button)
            .setItems(choices.map(::title).toTypedArray()) { _,index ->
                val choice=choices[index]
                fun unavailable() {
                    val message = owner.takeIf { service === it }?.splitRecoveryMessage(choice)
                        ?: R.string.service_v2_split_recovery_wait
                    toast(getString(message))
                }
                val observed=owner.takeIf {service===it}?.splitObservation(choice)
                if(observed==null) {
                    unavailable()
                } else {
                    val evidence=if(choice.entry.target==observed.observed) R.string.service_v2_split_observed_match
                        else R.string.service_v2_split_observed_different
                    val clearNote=if(choice.entry.kind==io.openhoyi.session.SplitMachineWriteJournal.Kind.SCHEDULE)
                        "\n\n"+getString(R.string.recovery_guide_schedule_clear_note) else ""
                    AlertDialog.Builder(host).setTitle(title(choice)).setMessage(
                        splitObservationText(observed.observed) + "\n\n" + getString(evidence) + clearNote)
                        .setPositiveButton(R.string.home_recovery_clear) { _,_ ->
                            if(service!==owner || !owner.resolveSplitObservation(observed))
                                unavailable()
                            render()
                        }.setNegativeButton(R.string.machine_settings_cancel,null).let(::showTransient)
                }
            }.setNegativeButton(R.string.machine_settings_cancel,null).let(::showTransient)
    }

    private fun splitObservationText(observed:io.openhoyi.session.SplitMachineWriteJournal.Target):String =
        when(observed) {
            is io.openhoyi.session.SplitMachineWriteJournal.Target.Boiler ->
                getString(if(observed.enabled) R.string.setting_on else R.string.setting_off)
            is io.openhoyi.session.SplitMachineWriteJournal.Target.Weekly -> {
                val names=listOf(R.string.machine_settings_sunday,R.string.machine_settings_monday,
                    R.string.machine_settings_tuesday,R.string.machine_settings_wednesday,R.string.machine_settings_thursday,
                    R.string.machine_settings_friday,R.string.machine_settings_saturday)
                observed.days.mapIndexed { index,day ->
                    val at=day.time
                    "${getString(names[index])} · ${getString(if(day.enabled) R.string.setting_on else R.string.setting_off)} · " +
                        "%02d:%02d–%02d:%02d".format(at.sleepHour,at.sleepMinute,at.wakeHour,at.wakeMinute)
                }.joinToString("\n")
            }
        }

    private fun changeMachineMode(change: MachineSettingChange.LeverMode) {
        if (!MachineSettingsEditGate.allowed(service)) { render(); return }
        service?.changeMachineSetting(change)?.let(::toast)
        render()
    }
    private fun chooseLeverMode() {
        val controls = MachineModeControls(host, ::changeMachineMode).apply { render(service); setPadding(dp(20), dp(4), dp(20), dp(4)) }
        dialogMachineModes = controls
        val dialog = AlertDialog.Builder(host).setTitle(R.string.machine_mode_title).setView(controls)
            .setPositiveButton(R.string.machine_settings_done, null).create()
        dialog.setOnDismissListener { dialogMachineModes = null }
        AppDialog.show(dialog); transientDialogs += dialog
    }
    private val simulatedMock: Boolean get() = BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true

    private fun preheatCurveDisplayName(owner: MobileService): String? {
        val app = application as MobileApplication
        return owner.effectivePreheatProfileId?.let { id ->
            runCatching { app.curves.find(id)?.name }.getOrNull()
        }
    }

    private fun canSoftInterceptPreheatForBrewBoiler(
        owner: MobileService?,
        snapshot: MobileSnapshot = owner?.snapshot ?: MobileSnapshot(),
        now: Long = MobileMonotonicClock.elapsedRealtime(),
    ): Boolean {
        if (owner == null || simulatedMock || !owner.isNormalPreheatActive) return false
        val idle = snapshot.coffee as? IdleTelemetry ?: return false
        val freshAwake = idle.sleepStateRaw == 0 &&
            snapshot.coffeeAt?.let { it <= now && now - it <= 1500L } == true &&
            io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)
        val blocking = owner.blockingSettingWriteState
        return snapshot.coffeeState == DeviceState.READY &&
            owner.machineSettingsFresh &&
            freshAwake &&
            !owner.manualShotActive &&
            owner.machineControlSafetyMessage == null &&
            !ShotGate.active(owner.shotState) &&
            !owner.machineSettingQueueActive &&
            blocking !in setOf(
                SettingsWriteTracker.State.WRITING,
                SettingsWriteTracker.State.WAITING_READBACK,
            ) &&
            owner.scheduleWriteState !in setOf(
                io.openhoyi.session.SleepScheduleWriteTracker.State.WRITING,
                io.openhoyi.session.SleepScheduleWriteTracker.State.WAITING_READBACK,
            ) &&
            owner.cupResetState !in setOf(
                io.openhoyi.session.CupResetTracker.State.WRITING,
                io.openhoyi.session.CupResetTracker.State.WAITING_ZERO,
            ) &&
            owner.sleepNowState !in setOf(
                SleepNowTracker.State.WRITING,
                SleepNowTracker.State.WAITING_ASLEEP,
            )
    }

    private fun boilerTargetButtonIdentity(owner: MobileService?, boiler: BoilerTargetSteps.Boiler, delta: Int): Any? {
        owner?.homeBoilerTargetInteraction(boiler, delta)?.let { return it }
        if (boiler == BoilerTargetSteps.Boiler.BREW && canSoftInterceptPreheatForBrewBoiler(owner)) {
            val observed = owner?.snapshot?.settings?.brewTemperatureC
            if (boiler.steppedTarget(observed, delta) != null) {
                return Triple("preheat-soft", boiler, observed)
            }
        }
        return null
    }

    private fun confirmBoilerChangeDuringPreheat(
        owner: MobileService,
        onKeep: () -> Unit = {},
        onStopAndChange: () -> Unit,
    ) {
        val targetC = owner.effectivePreheatTargetC ?: owner.brewPreparationTargetC ?: return
        transientDialogs += StudioPreheatConfirmDialogs.confirmBoilerChange(
            activity = host,
            targetC = targetC,
            curveName = preheatCurveDisplayName(owner),
            onKeep = {
                onKeep()
                render()
            },
            onStopAndChange = onStopAndChange,
        )
    }

    private fun sleepNow() {
        if (simulatedMock) { toast(getString(R.string.home_sleep_mock)); return }
        val owner = service
        if (owner?.isNormalPreheatActive == true) {
            val targetC = owner.effectivePreheatTargetC ?: owner.brewPreparationTargetC
            if (targetC != null) {
                transientDialogs += StudioPreheatConfirmDialogs.confirmSleep(host, targetC) {
                    service?.cancelPreheatAndEnterSleep()?.let(::toast)
                    render()
                }
                return
            }
        }
        owner?.enterSleepNow()?.let(::toast)
        render()
    }
    private fun changeBoilerSetting(change: MachineSettingChange) {
        try {
            if (simulatedMock) return
            val owner = service ?: return
            if ((change is MachineSettingChange.BrewHeating || change is MachineSettingChange.SteamHeating) &&
                canSoftInterceptPreheatForBrewBoiler(owner)
            ) {
                val identity = owner.boilerDialDisplayIdentity
                confirmBoilerChangeDuringPreheat(owner) {
                    val blocked = owner.cancelPreheatAndApplySetting(change)
                    if (blocked == null) boilerDisplay.arm(identity) else toast(blocked)
                    render()
                }
                return
            }
            val admission = BoilerHeatingAdmission.evaluate(owner)
            if (!admission.canSubmit) {
                admission.reason?.let { toast(getString(it)) }
                return
            }
            val identity = owner.boilerDialDisplayIdentity
            val blocked = owner.changeMachineSetting(change)
            if (blocked == null) boilerDisplay.arm(identity) else toast(blocked)
        } finally {
            render()
        }
    }
    private fun refreshBoilerSettings() {
        if (!simulatedMock) service?.refreshUnknownBoilerSettings()?.let(::toast)
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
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
        val boilerRecoveryActive=owner?.boilerReadbackRecoveryActive==true
        val localWriteProgress=boilerRecoveryActive || owner?.machineModeWritePending==true
        val warning = ShotSafetyAlert.resource(owner?.shotState ?: ExtractionState.IDLE, s.coffeeState)?.let { getString(it) }
            ?: owner?.manualSafetyMessage ?: owner?.machineAttentionMessage
        safetyWarning.visibility = if (warning == null) View.GONE else View.VISIBLE
        safetyWarning.show(warning.orEmpty())
        val splitRecovery=owner?.splitRecoveryChoices?.isNotEmpty()==true
        val canDismissWrite = !splitRecovery && owner?.manualSafetyMessage == null &&
            owner?.canDismissUnconfirmedWriteReminder == true
        val showAcknowledge = HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
            splitRecovery = splitRecovery,
            hasManualSafetyMessage = owner?.manualSafetyMessage != null,
            machineWriteRecoveryKind = owner?.machineWriteRecoveryKind,
            brewPreparationState = owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
            brewWaitConsumedByActiveShot = owner?.brewWaitConsumedByActiveShot == true,
            machineWriteAcknowledgementAvailable = owner?.machineWriteAcknowledgementAvailable == true,
            localWriteProgress = localWriteProgress,
            canDismissWrite = canDismissWrite,
        )
        acknowledgeManual.visibility = if (showAcknowledge) View.VISIBLE else View.GONE
        acknowledgeManual.show(getString(if (canDismissWrite) R.string.home_recovery_clear else R.string.home_recovery_button))
        acknowledgeManual.isEnabled = if (owner?.manualSafetyMessage != null)
            owner.shotRecoveryClearBlock == null else splitRecovery || canDismissWrite || owner?.machineWriteAcknowledgementAvailable == true
        recoveryNotice.updateVisibility()
        val shotActiveNow = owner?.shotState?.let(ShotGate::active) == true
        connectBanner.present(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = s.coffeeState,
            hasConnectedCoffeeBefore = host.hasConnectedCoffeeBefore(),
            shotActive = shotActiveNow,
            manualShotActive = owner?.manualShotActive == true,
            hasRecoveryNotice = recoveryNotice.visibility == View.VISIBLE,
        ))
        val alarmBanner = machineAlarms.banner(s.alarmBits, s.alarmAt, now)
        prominentAlarm.visibility = if (alarmBanner == null) View.GONE else View.VISIBLE
        prominentAlarm.show(alarmBanner?.message.orEmpty())
        prominentAlarm.setTextColor(getColor(if (alarmBanner?.blocking == true)
            R.color.mobile_danger else R.color.mobile_alarm_advisory))
        // Connection/readiness already belongs to the shell. Only exceptional shot state
        // needs a second label here; keep mode controls in their existing header.
        val manualShot = owner?.manualShotActive == true
        status.show(when {
            owner?.rightLeverAutoActive == true -> owner.rightLeverAutoStatusMessage ?: getString(R.string.lever_auto_label)
            manualShot -> getString(R.string.home_manual_shot_status)
            else -> ""
        })
        status.setTextColor(if (owner?.rightLeverAutoMismatch != null)
            warningStyle.warningInk else productStyle.ink)
        (status.parent as? View)?.visibility = if (manualShot) View.VISIBLE else View.GONE
        val bothReady = s.coffeeState == DeviceState.READY && s.scaleState == DeviceState.READY
        status.visibility = View.VISIBLE
        scanButton.visibility = if (bothReady && !s.scanning) View.GONE else View.VISIBLE
        scanButton.isEnabled = !s.scanning
        val shotActive = owner?.shotState?.let(ShotGate::active) == true
        val rightLeverStopVisible = owner?.rightLeverAutoActive == true
        val stopAction = StopActionPresentation.describe(owner?.shotState ?: ExtractionState.IDLE,
            s.coffeeState, running)
        emergencyStop.visibility = if (rightLeverStopVisible || stopAction.visible) View.VISIBLE else View.GONE
        emergencyStop.isEnabled = if (rightLeverStopVisible) {
            s.coffeeState == DeviceState.READY && owner?.rightLeverAutoStopBusy != true
        } else stopAction.enabled
        emergencyStop.show(when {
            rightLeverStopVisible -> getString(if (owner?.rightLeverAutoStopBusy == true) R.string.stop_processing else R.string.home_stop)
            owner?.scalePreflight == true -> getString(R.string.home_start_cancel)
            else -> getString(stopAction.labelResource)
        })
        val settingBusy = owner?.blockingSettingWriteState in setOf(
            SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)
        val preparationIdle = owner?.brewPreparationState == BrewPreparation.State.IDLE
        val freshAwakeIdle = s.coffee is IdleTelemetry && s.coffee.sleepStateRaw == 0 &&
            s.coffeeAt?.let { now >= it && now - it <= 1500 } == true
        leverButton.isEnabled = running && !shotActive && owner?.manualShotActive != true &&
            owner?.machineControlSafetyMessage == null && !settingBusy &&
            preparationIdle &&
            s.coffeeState == DeviceState.READY && owner?.machineSettingsFresh == true && freshAwakeIdle
        machineModes.render(owner)
        dialogMachineModes?.render(owner)
        val tankDisplay = resolveWaterTankDisplayState(owner, now)
        studioBentoFooter?.renderWaterTank(tankDisplay) ?: waterTankBar.render(tankDisplay)
        boilerRow.setMachineRunMode(NavHomeWordmark.isStudioRunMode(s.settings))
        val leverFeedback = owner?.takeIf { it.pendingSetting is MachineSettingChange.LeverMode }
            ?.let { SettingsOperationFeedback.lever(it.settingWriteState) }
        leverStatus.show(settingsPresentation.leverMode(s.settings) +
            leverFeedback?.let { " · " + getString(it) }.orEmpty())
        firmwareStatus.show(firmwarePresentation.describe(owner?.coffeeFirmware,s.coffeeState,BuildConfig.MOCK_MODE,s.coffeeFailure))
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
        coffee.show(if (compactStatus) getString(R.string.home_coffee_compact, if (coffeeDisplayFresh) getString(R.string.home_live) else DeviceStatusText.coffeeLabel(host,s.coffeeState,s.coffeeFailure))
            else getString(R.string.home_coffee_status, DeviceStatusText.coffeeLabel(host,s.coffeeState,s.coffeeFailure), if (coffeeDisplayFresh) getString(R.string.home_live_suffix) else ""))
        coffeeDot.showDot(when (s.coffeeState) {
            DeviceState.READY -> R.color.mobile_success
            DeviceState.FAILED, DeviceState.UNSUPPORTED -> R.color.mobile_danger
            else -> R.color.mobile_muted
        })
        val pending = owner?.pendingSetting
        val writeState = owner?.settingWriteState
        val ownsPending = owner?.ownsBoilerDisplayWrite == true
        fun inFlight(brew: Boolean) = HomeBoilerSwitchPresentation.pendingAppearance(
            brew, pending, writeState, ownsPending, recoveryRunning = boilerRecoveryActive)
        val boilerIdentity = owner?.boilerDialDisplayIdentity
        val dial = boilerDisplay.resolve(boilerIdentity, displayMachine, s.coffeeAt,
            s.settings.takeIf { boilerIdentity != null && owner?.machineBrewSettingsAvailable == true },
            canHold = !shotActive && owner?.manualShotActive != true && preparationIdle &&
                (displayIdle == null || io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(displayIdle.alarmBits)),
            active = inFlight(true) || inFlight(false), targetActive = owner?.boilerTargetDisplayWriteActive == true)
        val dialCompensation = dial.settings?.brewCompensationTenthsC ?: owner?.displayBrewCompensationTenthsC
        val liveCompensation = owner?.displayBrewCompensationTenthsC
        val readings = MachineHomeReadings.from(dial.frame, dialCompensation)
        val brewCurrent = BrewTemperatureDisplay.correctedOrNull(dial.frame, dialCompensation)?.div(100f)
        val warmingSession = owner?.boilerPresentationSession?.takeIf {
            !shotActive && !boilerRecoveryActive && !inFlight(true) && !inFlight(false) &&
                displayIdle != null && dial.frame === displayIdle && displayIdle.sleepStateRaw == 0 &&
                io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(displayIdle.alarmBits)
        }
        boilerDials.getOrNull(0)?.present(brewCurrent, dial.brewTarget?.toFloat(), warmingSession)
        boilerDials.getOrNull(1)?.present((dial.frame as? IdleTelemetry)?.steamTemperatureHundredthsC?.div(100f),
            dial.steamTarget?.toFloat(), warmingSession)
        // Display readings tolerate brief 0x40 gaps up to 10s; control gates still require
        // independently freshness-checked live telemetry (1500ms).
        val liveReadings = if (dial.frame === displayMachine && dialCompensation == liveCompensation) readings
            else MachineHomeReadings.from(displayMachine, liveCompensation)
        brewTemperature.show(liveReadings.brewTemperature)
        if (boilerDials.isEmpty()) brewBoilerTemperature.showMetric(readings.brewTemperature.compactTemperature())
        brewPressure.show(liveReadings.brewPressure)
        brewBoilerPressure.showBoilerPressure(readings.brewPressure)
        steamTemperature.show(liveReadings.steamTemperature)
        if (boilerDials.isEmpty()) steamBoilerTemperature.showMetric(readings.steamTemperature.compactTemperature())
        steamPressure.show(liveReadings.steamPressure)
        steamBoilerPressure.showBoilerPressure(readings.steamPressure)
        brewBoilerTarget.showTarget(dial.brewTarget)
        steamBoilerTarget.showTarget(dial.steamTarget)
        renderBoilerTargetControls(owner)
        val heatingAdmission = BoilerHeatingAdmission.evaluate(owner, s, now)
        val boilerEditable = heatingAdmission.canSubmit && !simulatedMock
        val brewRecovery=owner?.settingWriteState==SettingsWriteTracker.State.UNKNOWN && owner.pendingSetting is MachineSettingChange.BrewHeating
        val steamRecovery=owner?.settingWriteState==SettingsWriteTracker.State.UNKNOWN && owner.pendingSetting is MachineSettingChange.SteamHeating
        val softPreheatBrew = canSoftInterceptPreheatForBrewBoiler(owner, s, now)
        val softPreheatReady = softPreheatBrew && owner?.brewPreparationState == BrewPreparation.State.READY
        fun allowSwitchOrObservation(toggle:HoyiSwitch,recovery:Boolean,brew:Boolean) {
            val softAllowed = softPreheatBrew && (brew || softPreheatReady)
            val admit=(boilerEditable || softAllowed)
            val observation=if(!admit && !simulatedMock)owner?.captureBoilerReadbackRetry(recovery,brew) else null
            toggle.readbackRetry=observation?.let { retry ->
                {if(service===owner) {retry();render()}}
            }
            if(owner?.usesAutomaticBoilerSettingsSync==true) {
                toggle.authoritativeToggleIdentity={
                    service?.takeIf {it===owner}?.let { current ->
                        current.freshBoilerInteraction(brew) ?: if (canSoftInterceptPreheatForBrewBoiler(current) &&
                            (brew || current.brewPreparationState == BrewPreparation.State.READY)
                        ) "preheat-soft-boiler-toggle" else null
                    }
                }
                toggle.drawnToggleIdentity=if(admit) {
                    owner.freshBoilerInteraction(brew) ?: if (softAllowed) "preheat-soft-boiler-toggle" else null
                } else null
            } else {toggle.authoritativeToggleIdentity=null;toggle.drawnToggleIdentity=null}
            toggle.isEnabled=admit || observation!=null
        }
        allowSwitchOrObservation(brewBoilerToggle,brewRecovery,true)
        allowSwitchOrObservation(steamBoilerToggle,steamRecovery,false)

        val preheatOccupied=PreheatStatusPresentation.boilerOccupied(
            owner?.brewPreparationState ?: BrewPreparation.State.IDLE,s.coffeeState==DeviceState.READY,
            freshAwakeIdle && idle?.let {io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(it.alarmBits)}==true,
            owner?.machineSettingsFresh!=true || shotActive || owner?.manualShotActive==true ||
                owner?.machineControlSafetyMessage!=null || settingBusy || sleepBusy ||
                owner?.scheduleWriteState in setOf(io.openhoyi.session.SleepScheduleWriteTracker.State.WRITING,
                    io.openhoyi.session.SleepScheduleWriteTracker.State.WAITING_READBACK) ||
                owner?.cupResetState in setOf(io.openhoyi.session.CupResetTracker.State.WRITING,
                    io.openhoyi.session.CupResetTracker.State.WAITING_ZERO))
        renderingBoilerSwitch = true
        try {
            fun project(toggle: HoyiSwitch, brew: Boolean, checked: Boolean?) {
                val showPreheatOccupied = HomeBoilerPreheatLabelPolicy.showOccupiedLabel(
                    preparationState = owner?.brewPreparationState ?: BrewPreparation.State.IDLE,
                    preheatOccupied = preheatOccupied,
                    softInterceptAvailable = softPreheatBrew && (brew || softPreheatReady),
                )
                val label = HomeBoilerSwitchPresentation.label(brew, checked,
                    owner?.pendingSetting, owner?.settingWriteState, owner?.boilerSettingsRecoveryBusy==true,
                    owner?.boilerReadbackReconnecting==true, showPreheatOccupied,
                    heatingAdmission.reason.takeUnless { simulatedMock })
                val state = getString(label)
                val heading = getString(if (brew) R.string.home_brew_boiler else R.string.home_steam_boiler)
                boilerExceptions[toggle]?.let { status ->
                    val switchOffersRetry = toggle.readbackRetry != null
                    val refresh = label == R.string.home_boiler_refresh
                    val actionable = switchOffersRetry || refresh && owner?.canRefreshUnknownBoilerSettings == true
                    // A transient stale sample during ±1 °C needs no extra refresh row.
                    // Heating exceptions still offer their own recovery action.
                    val showAction = actionable && !boilerDisplay.targetDisplayGap
                    val visible = if (showAction || HomeBoilerSwitchPresentation.showInline(label)) View.VISIBLE else View.GONE
                    if (status.visibility != visible) status.visibility = visible
                    status.isEnabled = actionable
                    status.isClickable = actionable
                    status.show(if (actionable) getString(R.string.home_boiler_refresh) else state)
                    status.contentDescription = if (actionable)
                        "$heading · ${getString(R.string.home_boiler_refresh)} · ${getString(R.string.machine_settings_sync_retry_state)}"
                        else null
                }
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    if (toggle.stateDescription != state) toggle.stateDescription = state
                } else {
                    val description = "$heading, $state"
                    if (toggle.contentDescription != description) toggle.contentDescription = description
                }
                val reported = checked == true
                if (toggle.isChecked != reported) toggle.isChecked = reported
            }
            project(brewBoilerToggle, true, dial.settings?.brewHeating)
            project(steamBoilerToggle, false, dial.settings?.steamHeating)
        } finally {
            renderingBoilerSwitch = false
        }
        val liveScale = LiveTelemetry.scale(owner?.displayScaleObservation(s.scaleObservation) ?: s.scaleObservation, s.scaleState, now)?.hundredthsGram
        scale.show(if (compactStatus) getString(R.string.home_scale_compact, if (liveScale != null) getString(R.string.home_live) else label(s.scaleState))
            else getString(R.string.home_scale_status, label(s.scaleState), if (liveScale != null) getString(R.string.home_live_suffix) else ""))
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
        val revision = app.libraryRevision ?: -1L
        if (customCurveRevision != revision) {
            customCurveRevision = revision
            presetVisualsDirty = true
            lastCurveDirty = true
            recentCurves.refresh()
        }
        val selected = getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)?.let(library::find)
        val cupActive = shotActive || owner?.manualShotActive == true
        quickRow.visibility = if (cupActive) View.GONE else View.VISIBLE
        quickBottomSpacer?.let { spacer ->
            val visibility = if (cupActive) View.GONE else View.INVISIBLE
            if (spacer.visibility != visibility) spacer.visibility = visibility
        }
        if (!cupActive && (lastCurveDirty || previousCupActive)) {
            showLastCurve(resolveLastCurve())
            lastCurveDirty = false
        }
        previousCupActive = cupActive
        recentCurves.updateAvailability()
        val displayed = if (cupActive) owner?.chartCurveId?.let(library::find) else selected
        val title = when {
            cupActive && owner?.chartSlot == ShotHistory.RIGHT_LEVER_SLOT -> {
                if (owner.rightLeverAutoMismatch != null || owner.chartCurveId == ShotHistory.LEVER_AUTO_CURVE_ID)
                    getString(R.string.lever_auto_label)
                else (displayed?.name ?: owner.rightLeverAutoRecipeName)
                    ?.let { getString(R.string.lever_auto_named, it) }
                    ?: getString(R.string.lever_auto_label)
            }
            else -> displayed?.name ?: getString(when {
                cupActive && owner?.chartCurveId == ShotHistory.MANUAL_CURVE_ID -> R.string.extraction_manual_label
                cupActive && owner?.chartCurveId == ShotHistory.LEVER_AUTO_CURVE_ID -> R.string.lever_auto_label
                cupActive -> R.string.task_brew_curve_unknown
                else -> R.string.home_curve_missing
            })
        }
        selection.show(title)
        recipeDescription.show(displayed?.let { HomeRecipePresentation.from(it).description(host) }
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
        val leverStore = app.leverRecipes
        val leverAddress = service?.leverDeviceAddress
        val leverAttempt = leverAddress?.let(leverStore::attemptFor)
        val leverRecord = leverAddress?.let(leverStore::recordFor)
        directPresets.showSlots(
            HomeLeverShortcut.isVisible(leverRecord, leverAttempt),
            showLast = lastCurveState != HomeLastCurve.Empty,
        )
        presetBinding.bindLever(directPresets.visuals.first(), leverRecord, leverAttempt)
        if (presetVisualsDirty) {
            val presetPrefs = getSharedPreferences("presets", MODE_PRIVATE)
            val presetScale = CurveStageParameters.SharedScale.from(library.items)
            presetButtons.forEachIndexed { index, button ->
                val slot = index + 1
                val id = PresetSlots.curveId(slot, presetPrefs.getString(PresetSlots.key(slot), null), library)
                val item = library.find(id)
                val presentation = presetBinding.describeSlot(slot, id, item, library, presetScale)
                if (button.text.toString() != presentation.listLabel) button.text = presentation.listLabel
                // Home slots are direct-start shortcuts rather than a selection picker;
                // do not highlight one slot with a persistent outline based on last preference.
                presetBinding.bindSlot(directPresets.visuals[slot], presentation,
                    selected = false, enabled = presentation.homeEnabled)
            }
            presetVisualsDirty = false
        }
        val keys = s.candidates.map { "${it.address}:${it.advertisedName}:${it.scaleProtocolId}" }
        if (keys != candidateKeys) {
            candidateKeys = keys; candidates.removeAllViews()
            s.candidates.forEach { device ->
                ScaleCapabilityPresentation.candidateSummary(host, device.scaleProtocolId)?.let { summary ->
                    HoyiUi.label(host, candidates, summary, 14, muted = true)
                }
                button(candidates, getString(R.string.home_candidate, device.advertisedName, getString(if (device.candidateRole == DeviceRole.COFFEE) R.string.home_coffee else R.string.home_scale))) { choose(device) }
            }
        }
    }
    private fun label(state: DeviceState): String = when (state) {
        DeviceState.READY -> getString(R.string.home_connected); DeviceState.DISCONNECTED -> getString(R.string.device_state_disconnected); DeviceState.FAILED -> getString(R.string.device_state_failed)
        DeviceState.UNSUPPORTED -> getString(R.string.device_state_unsupported); else -> getString(R.string.device_state_connecting)
    }
    private fun resolveLastCurve(): HomeLastCurve {
        return host.resolveLastCurve()
    }

    private fun showLastCurve(state: HomeLastCurve) {
        lastCurveState = state
        lastCurveReference = host.lastCurveReference()
        val scale = (state as? HomeLastCurve.Ready)?.preview?.let {
            CurveStageParameters.SharedScale.from((application as MobileApplication).curves.items)
        }
        presetBinding.bindPrevious(directPresets.last, state, scale)
        directPresets.showLast(state != HomeLastCurve.Empty)
    }
    private fun useLastCurve() {
        val reference = host.lastCurveReference()
        val latest = host.resolveLastCurve(reference)
        if (latest != lastCurveState || reference != lastCurveReference) {
            showLastCurve(latest)
            return
        }
        val ready = latest as? HomeLastCurve.Ready ?: run {
            host.select(TaskDestination.CURVES)
            return
        }
        if (reference == null) return
        host.openLastCurve(ready, reference)
    }
    private fun TextView.show(value: String) { if (text.toString() != value) text = value }

    private fun TextView.showTarget(confirmed: Int?) {
        val label = getString(R.string.home_target_label) + " "
        val number = confirmed?.toString() ?: "—"
        val value = label + number + if (confirmed == null) "" else " °C"
        if (text.toString() == value) return
        text = SpannableString(value).apply {
            val numberEnd = label.length + number.length
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), label.length, numberEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (this@showTarget.parent is BoilerTemperatureDial) setSpan(android.text.style.RelativeSizeSpan(1.20f),
                label.length, numberEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun renderBoilerTargetControls(owner: MobileService?) {
        boilerTargetControls.forEach { (boiler, controls) ->
            controls.decrease.renderedIdentity = boilerTargetButtonIdentity(owner, boiler, -1)
            controls.increase.renderedIdentity = boilerTargetButtonIdentity(owner, boiler, 1)
        }
    }
    private fun TextView.showBoilerPressure(reading: String) {
        val label = getString(R.string.task_chart_pressure)
        val rendered = "$label $reading"
        if (text.toString() == rendered) return
        text = if (parent is BoilerTemperatureDial) SpannableString(rendered).apply {
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), label.length + 1, length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else rendered
    }
    private fun String.compactTemperature() = substringBefore(' ').toFloatOrNull()?.let { String.format(Locale.ROOT, "%.1f °C", it) } ?: this
    private fun TextView.showMetric(value: String) {
        if (text.toString() == value) return
        val unitStart = value.indexOf(' ')
        text = when {
            unitStart < 0 -> value
            else -> SpannableString(value).apply {
                setSpan(RelativeSizeSpan(0.36f), unitStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }
    private fun number(hundredths: Int) = String.format(Locale.ROOT, "%.2f", hundredths / 100.0)
    private fun toast(message: String) = Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun dotShape(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(when (color) { R.color.mobile_success -> getColor(R.color.home_device_ready); R.color.mobile_muted -> productStyle.muted; else -> getColor(color) })
    }
    private fun View.showDot(colorResource: Int) {
        val color = when (colorResource) { R.color.mobile_success -> getColor(R.color.home_device_ready); R.color.mobile_muted -> productStyle.muted; else -> getColor(colorResource) }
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

    private fun statusDot(parent: LinearLayout): View = View(host).apply {
        background = dotShape(R.color.mobile_muted)
        parent.addView(this, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(8) })
    }
    private fun text(parent: LinearLayout, value: String, size: Int, bold: Boolean = false): TextView =
        TextView(host).apply {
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
    private fun card(parent: LinearLayout, title: String) = HoyiUi.card(host, parent, title)
    private fun button(parent: LinearLayout, value: String, primary: Boolean = false, action: () -> Unit) =
        productStyle.button(HoyiUi.button(host, parent, value, primary = primary, action = action), primary).apply {
            if (primary) background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), productStyle.shape(productStyle.disabled))
                addState(intArrayOf(), productStyle.shape(productStyle.homePrimary))
            } else setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(productStyle.onDisabled, homeAccent)))
        }
    private fun workbenchLink(parent: LinearLayout, value: String, action: () -> Unit) =
        productStyle.button(HoyiUi.button(host, parent, value, action = action)).apply {
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        }
    companion object { private const val PERMISSIONS = 12; private const val ENABLE = 13; private const val EXPORT = 14 }
}
