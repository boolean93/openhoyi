package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.CupResetTracker
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.SleepScheduleWriteTracker
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import android.widget.Toast
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.SleepDay
import io.openhoyi.protocol.WeeklySleepDay
import io.openhoyi.protocol.WeeklySleepSchedule
import io.openhoyi.session.DeviceState
import java.util.Locale

internal fun weeklyTileHeadingInk(style: TaskProductVisualStyle, wide: Boolean, enabled: Boolean): Int =
    when {
        !enabled -> style.ink
        !wide || androidx.core.graphics.ColorUtils.calculateContrast(style.accent, style.selected) >= 4.5 -> style.accent
        else -> style.ink
    }

/** Only known setting commands are exposed; applied state requires a subsequent 0x83 readback. */
internal class MachineSettingsControls(private val host: ThemedActivity, suppliedVisual: SettingsVisualStyle? = null) : android.content.ContextWrapper(host) {
    private val visual by lazy {suppliedVisual ?: SettingsVisualStyle(this)}
    val productLayoutEvidence get()=visual.evidence
    private lateinit var brewTemperatureUnit:TextView
    private lateinit var steamTemperatureUnit:TextView
    private val settingsPresentation by lazy { MachineSettingsPresentation(this) }
    private data class ScheduleCard(val heading: TextView, val period: TextView, var enabled: Boolean = false)
    private var wideScheduleTiles = false
    private var machineModes:MachineModeControls?=null
    private var waterTankSettingsCard: WaterTankSettingsCard? = null
    private var waterTankDetailDialog: WaterTankDetailDialog? = null
    private var documentMode = false
    var statusChanged: (String) -> Unit = {}
    var cupCountChanged: (String) -> Unit = {}
    var openSection: (String) -> Unit = {}
    private val dialogs = mutableListOf<AlertDialog>()
    private var service: MobileService? = null
    private val simulatedMock: Boolean get() = BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true
    private var bound = false
    private var visible = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var recoveryCard: MachineRecoveryCard
    private var scheduleRecoveryCard: MachineRecoveryCard? = null
    private var maintenanceRecoveryCard: MachineRecoveryCard? = null
    private var maintenanceBlockedBanner: TextView? = null
    private var disclaimerView: TextView? = null
    private data class QueueBannerView(
        val root: LinearLayout,
        val text: TextView,
        val chips: SettingsWrappingActions,
        val tagPrefix: String,
        var renderedSignature: String = "",
    )
    private lateinit var queueBannerView: QueueBannerView
    private var scheduleQueueBannerView: QueueBannerView? = null
    private var transientBlockedBanner: String? = null
    private var transientScheduleBlockedBanner: String? = null
    private var transientMaintenanceBanner: String? = null
    private lateinit var connectionState: TextView
    private lateinit var settings: TextView
    private lateinit var settingsOverview: TextView
    private lateinit var brewTemperatureValue: TextView
    private lateinit var steamTemperatureValue: TextView
    private lateinit var runModeValue: TextView
    private lateinit var supplyValue: TextView
    private lateinit var settingsToggle: Button
    private var detailsExpanded = false
    private lateinit var schedule: TextView
    private lateinit var scheduleGrid: LinearLayout
    private val targetRows = mutableListOf<SettingsBoilerTargetRow>()
    private val scheduleCards = mutableListOf<ScheduleCard>()
    private lateinit var writeStatus: TextView
    private lateinit var writeCard: LinearLayout
    private var inlineWriteCard = false
    private lateinit var scheduleWriteStatus: TextView
    private lateinit var cupCountValue: TextView
    private lateinit var cupResetStatus: TextView
    private lateinit var cupResetButton: Button
    private lateinit var brewInput: EditText
    private lateinit var compensationInput: EditText
    private lateinit var steamInput: EditText
    private lateinit var standbyTemperatureInput: EditText
    private lateinit var brewSetButton: Button
    private lateinit var compensationSetButton: Button
    private lateinit var steamSetButton: Button
    private lateinit var standbySetButton: Button
    private lateinit var standbyDelayButton: Button
    private var embeddedStandbyDelay: Button? = null
    private lateinit var brewHeatingButton: Button
    private lateinit var steamHeatingButton: Button
    private lateinit var lightButton: Button
    private lateinit var waterSupplyButton: View
    private lateinit var runModeButton: View
    private lateinit var sleepScheduleButton: Button
    private var selectedSettingsSection = 0
    private val settingSections = mutableListOf<LinearLayout>()
    private val settingTabs = mutableListOf<TextView>()
    private val temperatureRows = mutableListOf<SettingsTemperatureRow>()
    private val controlButtons = mutableListOf<View>()
    private val scheduleButtons = mutableListOf<View>()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as MobileService.LocalBinder).service
            if (!simulatedMock) service?.requestMachineSettingsReadback(includeMissingSchedule = true)
            render()
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null; render() }
        override fun onBindingDied(name: ComponentName) { release(); render() }
    }
    private val refresh = object : Runnable {
        override fun run() { render(); if (visible) handler.postDelayed(this, 500) }
    }

    fun create(body: LinearLayout, savedInstanceState: Bundle?, embedded: Boolean = false, documentSections: Map<String, LinearLayout>? = null) {
        documentMode = documentSections != null
        detailsExpanded = savedInstanceState?.getBoolean("settingsExpanded") ?: false
        selectedSettingsSection = savedInstanceState?.getInt("settingsSection") ?: 0
        val style=visual.palette
        if (!embedded) disclaimerView = text(body, if (simulatedMock) getString(R.string.machine_settings_mock_disclaimer)
            else getString(R.string.machine_settings_real_disclaimer), 14).apply {
            val warning=ExtractionHistoryVisualStyle(this@MachineSettingsControls)
            setTextColor(warning.warningInk);setPadding(dp(16),dp(16),dp(16),dp(16))
            background=style.shape(warning.warningSurface,true)
            (layoutParams as LinearLayout.LayoutParams).topMargin=dp(16)
        }
        recoveryCard = MachineRecoveryCard(
            context = host,
            style = style,
            onConnect = {
                if (documentMode) openSection("devices")
                else host.startActivity(Intent(host, DeviceConnectionActivity::class.java))
            },
            onRefreshReadback = {
                refreshReadback()
            },
            onAcknowledge = { showRecoveryConfirmDialog() },
            onOpenMaintenance = {
                if (documentMode) openSection("maintenance")
                else host.startActivity(Intent(host, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.SETTINGS.name)
                    .putExtra("settingsSection", "maintenance"))
            },
            onDismiss = {
                service?.dismissUnconfirmedWriteReminder()
                render()
            },
        )
        fun buildQueueBanner(tagPrefix: String, fillColor: Int = style.surface): QueueBannerView {
            val root = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                tag = "$tagPrefix/queue-banner"
                background = style.shape(fillColor, outline = true, radius = 12)
                keepOwnBackdropTreatment()
                setPadding(dp(14), dp(10), dp(14), dp(10))
                visibility = View.GONE
            }
            val text = style.text("", TaskProductVisualStyle.auxiliary, "$tagPrefix/queue-banner/text").apply {
                setTextColor(style.ink)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val chips = SettingsWrappingActions(host, dp(6))
            root.addView(text, LinearLayout.LayoutParams(-1, -2))
            root.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            return QueueBannerView(root, text, chips, tagPrefix)
        }
        queueBannerView = buildQueueBanner("settings/machine")
        val overview = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val controlsPane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val columnsEvidence=org.json.JSONObject();productLayoutEvidence.put("columns",columnsEvidence)
        if (embedded) body.addView(controlsPane, LinearLayout.LayoutParams(-1,-2))
        else body.addView(SettingsColumns(this,style,overview,controlsPane,columnsEvidence),LinearLayout.LayoutParams(-1,-2))
        val summaryCard = card(overview, getString(R.string.machine_settings_connection_title))
        connectionState = text(summaryCard, getString(R.string.machine_settings_disconnected), 16).apply {tag="product/settings/machine/connection"}
        val settingsCard = card(overview, getString(R.string.machine_settings_readback_title))
        fun settingRow(label: Int): TextView {
            settingsDivider(host, settingsCard, visual)
            val key=when(label) {R.string.machine_settings_brew_label->"brew";R.string.machine_settings_steam_label->"steam";R.string.machine_settings_run_mode_label->"run-mode";else->"supply"}
            val name=style.text(getString(label),TaskProductVisualStyle.auxiliary,"product/settings/machine/readback/$key/label",true)
            val value=style.text("—",TaskProductVisualStyle.body,"product/settings/machine/readback/$key/number")
            val quantity=style.row().apply {isBaselineAligned=true;gravity=Gravity.TOP or Gravity.END}
            quantity.addView(value,LinearLayout.LayoutParams(-2,-2))
            if(label in listOf(R.string.machine_settings_brew_label,R.string.machine_settings_steam_label)) {
                val unit=style.text("°C",TaskProductVisualStyle.auxiliary,"product/settings/machine/readback/$key/unit",true)
                quantity.addView(unit,LinearLayout.LayoutParams(-2,-2).apply {marginStart=dp(8)})
                unit.visibility=View.GONE
                if(label==R.string.machine_settings_brew_label)brewTemperatureUnit=unit else steamTemperatureUnit=unit
            }
            style.add(settingsCard,visual.pair(name,quantity,"product/settings/machine/readback/$key/row"))
            return value
        }
        brewTemperatureValue = settingRow(R.string.machine_settings_brew_label)
        steamTemperatureValue = settingRow(R.string.machine_settings_steam_label)
        runModeValue = settingRow(R.string.machine_settings_run_mode_label)
        supplyValue = settingRow(R.string.machine_settings_supply_label)
        settingsDivider(host, settingsCard, visual)
        settingsOverview = text(settingsCard, getString(R.string.machine_settings_readback_missing), TaskVisualTokens.SUPPORTING_SP)
        settings = text(settingsCard, "", 14).apply {
            visibility = if (detailsExpanded) View.VISIBLE else View.GONE
        }
        settingsToggle = action(settingsCard, if (detailsExpanded) getString(R.string.machine_settings_readback_collapse) else getString(R.string.machine_settings_readback_expand)) {
            detailsExpanded = !detailsExpanded
            settings.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
            updateReadbackActionLabel()
        }.apply { asTaskTextAction(); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            visual.action(this,icon="chevron",atEnd=true)
        }
        action(settingsCard, getString(R.string.app_settings_title)) {
            startActivity(Intent(this, AppSettingsActivity::class.java))
        }.apply { asTaskTextAction(); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            visual.action(this,icon="chevron",atEnd=true)
        }
        inlineWriteCard = !embedded
        if (!documentMode) {
            controlsPane.addView(recoveryCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            controlsPane.addView(queueBannerView.root, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        writeCard = card(controlsPane, getString(R.string.machine_settings_feedback_title))
        writeStatus = text(writeCard, getString(R.string.machine_settings_feedback_initial), 16).apply {tag="product/settings/machine/write-status"}
        val tabsScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        controlsPane.addView(tabsScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabsScroll.addView(tabs)
        fun section(label: String): LinearLayout {
            val index = settingSections.size
            val tab = TextView(this).apply {
                text = label
                style.apply(this,TaskProductVisualStyle.action)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                isFocusable = true
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener { showSettingsSection(index) }
            }
            tabs.addView(tab, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            settingTabs += tab
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                controlsPane.addView(this)
                settingSections += this
            }
        }
        val temperatureSection = section(getString(R.string.machine_settings_tab_temperature))
        val functionsSection = section(getString(R.string.machine_settings_tab_functions))
        val standbySection = section(getString(R.string.machine_settings_tab_standby))
        val sleepSection = section(getString(R.string.machine_settings_tab_schedule))
        val maintenanceSection = section(getString(R.string.machine_settings_tab_maintenance))
        val controls = card(temperatureSection, getString(R.string.machine_settings_temperature_title))
        brewInput = temperatureInput(controls, getString(R.string.machine_settings_brew_input))
        brewSetButton = action(controls, getString(R.string.machine_settings_brew_set)) {
            val c = brewInput.text.toString().toIntOrNull()
            if (c == null || c !in 75..105) brewInput.error = getString(R.string.machine_settings_brew_error)
            else confirm(MachineSettingChange.BrewTemperature(c))
        }
        controlButtons += brewSetButton
        compensationInput = temperatureInput(controls, getString(R.string.machine_settings_compensation_input))
        compensationSetButton = action(controls, getString(R.string.machine_settings_compensation_set)) {
            val c = compensationInput.text.toString().toIntOrNull()
            if (c == null || c !in 0..5) compensationInput.error = getString(R.string.machine_settings_compensation_error)
            else confirm(MachineSettingChange.BrewCompensation(c))
        }
        controlButtons += compensationSetButton
        steamInput = temperatureInput(controls, getString(R.string.machine_settings_steam_input))
        steamSetButton = action(controls, getString(R.string.machine_settings_steam_set)) {
            val c = steamInput.text.toString().toIntOrNull()
            if (c == null || c !in 110..145) steamInput.error = getString(R.string.machine_settings_steam_error)
            else confirm(MachineSettingChange.SteamTemperature(c))
        }
        controlButtons += steamSetButton
        compactTemperatureRows(controls, listOf(brewInput, compensationInput, steamInput),listOf("brew","compensation","steam"),
            listOf(R.string.m8_brew_label,R.string.m8_compensation_label,R.string.m8_steam_label),
            listOf(R.string.m8_brew_range,R.string.m8_compensation_range,R.string.m8_steam_range))
        visual.palette.add(controls,visual.palette.text(getString(R.string.machine_settings_readback_warning),TaskProductVisualStyle.auxiliary,secondary=true),16)
        val functionsCard = card(functionsSection, getString(R.string.machine_settings_functions_title))
        fun reportedSwitch(parent: LinearLayout, key: String, label: Int, legacyLabel: Int, report: () -> Boolean?, onChange: (Boolean) -> Unit): Button {
            if (!documentMode) return action(parent, getString(legacyLabel)) { report()?.let { onChange(!it) } }
            val control = HoyiSwitch(host).apply {
                visual.switch(this, 48)
                switchPadding = 0
                useSettingsPanelInk()
                text = ""
                tag = "settings/machine/switch/$key"
                contentDescription = getString(label)
            }
            parent.addView(SettingsObservedSwitch(control, style, compactKnown = key != "schedule") { chosen ->
                // Check the actual snapshot again; the rendered readback may have
                // aged between the last frame and the user's input.
                report()?.takeIf { it != chosen }?.let { onChange(chosen) }
            }, LinearLayout.LayoutParams(-2, -2))
            return control
        }
        brewHeatingButton = reportedSwitch(functionsCard, "brew", R.string.settings_hig_brew_heat, R.string.machine_settings_brew_heating_toggle,
            { service?.snapshot?.settings?.brewHeating }) { confirm(MachineSettingChange.BrewHeating(it)) }
        steamHeatingButton = reportedSwitch(functionsCard, "steam", R.string.setting_steam_heating, R.string.machine_settings_steam_heating_toggle,
            { service?.snapshot?.settings?.steamHeating }) { confirm(MachineSettingChange.SteamHeating(it)) }
        lightButton = reportedSwitch(functionsCard, "light", R.string.setting_light, R.string.machine_settings_light_toggle,
            { service?.snapshot?.settings?.let { it.flags and 0x08 != 0 } }) { confirm(MachineSettingChange.Light(it)) }
        fun enumChoice(key: String, first: Int, second: Int, legacyLabel: Int, report: () -> Boolean?, onChange: (Boolean) -> Unit): View {
            if (!documentMode) return action(functionsCard, getString(legacyLabel)) { report()?.let { onChange(!it) } }
            return SettingsBinaryChoice(host, style, getString(first), getString(second)) { chosen ->
                report()?.takeIf { it != chosen }?.let { onChange(chosen) }
            }.apply {
                tag = "settings/machine/choice/$key"
                functionsCard.addView(this, LinearLayout.LayoutParams(-2, -2))
            }
        }
        waterSupplyButton = enumChoice("supply", R.string.setting_water_tank, R.string.setting_water_piped,
            R.string.machine_settings_supply_toggle, { service?.snapshot?.settings?.let { it.flags and 0x02 != 0 } }) {
            confirm(MachineSettingChange.WaterSupply(it))
        }
        runModeButton = enumChoice("run-mode", R.string.setting_run_cafe, R.string.setting_run_studio,
            R.string.machine_settings_run_mode_toggle, { service?.snapshot?.settings?.let { it.flags and 0x04 != 0 } }) {
            confirm(MachineSettingChange.RunMode(it))
        }
        controlButtons += listOf(brewHeatingButton, steamHeatingButton, lightButton, waterSupplyButton, runModeButton)
        if (!documentMode) {
            waterTankSettingsCard = WaterTankSettingsCard(host, visual, ::openWaterTankDetail).also { card ->
                functionsSection.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            }
        }
        val standbyCard = card(standbySection, getString(R.string.machine_settings_standby_title))
        val standbyDelay = action(standbyCard, getString(R.string.machine_settings_standby_delay_set)) { chooseStandbyDelay() }
        standbyDelayButton = standbyDelay
        controlButtons += standbyDelay
        standbyTemperatureInput = temperatureInput(standbyCard, getString(R.string.machine_settings_standby_input))
        standbySetButton = action(standbyCard, getString(R.string.machine_settings_standby_set)) {
            val c = standbyTemperatureInput.text.toString().toIntOrNull()
            if (c == null || c !in 0..100) standbyTemperatureInput.error = getString(R.string.machine_settings_standby_error)
            else {
                val minutes = service?.snapshot?.settings?.standbyMinutes
                if (minutes == null || minutes !in listOf(0, 15, 30, 60, 120))
                    showScheduleBlockedBanner(getString(R.string.machine_settings_standby_unknown))
                else confirm(MachineSettingChange.StandbyTemperature(c, minutes))
            }
        }
        controlButtons += standbySetButton
        compactTemperatureRows(standbyCard,listOf(standbyTemperatureInput),listOf("standby"),
            listOf(R.string.m8_standby_label),listOf(R.string.m8_standby_range))
        val sleepCard = card(sleepSection, getString(R.string.machine_settings_schedule_title))
        schedule = text(sleepCard, getString(R.string.machine_settings_schedule_missing), 16)
        scheduleWriteStatus = text(sleepCard, getString(R.string.machine_settings_schedule_initial), 14)
        sleepScheduleButton = reportedSwitch(sleepCard, "schedule", R.string.machine_settings_schedule_title,
            R.string.machine_settings_schedule_toggle, { service?.snapshot?.settings?.let { it.flags and 0x01 != 0 } }) {
            confirm(MachineSettingChange.SleepScheduleEnabled(it))
        }
        if (documentMode) {
            val switch = sleepScheduleButton.parent as SettingsObservedSwitch
            sleepCard.removeView(switch)
            val toggleRow = visual.pair(style.text(getString(R.string.settings_category_weekly_active),
                TaskProductVisualStyle.Type(16, 550, 24)), switch, "settings/machine/weekly-enabled", gapDp = 12)
            val allDays = action(sleepCard, getString(R.string.machine_settings_schedule_every_day)) {
                editScheduleDay(null, getString(R.string.machine_settings_schedule_every_day))
            }.apply {
                tag = "settings/machine/weekly-every-day"
                visual.action(this, outline = true, icon = "chevron", atEnd = true)
                minimumWidth = dp(96)
            }
            sleepCard.removeView(allDays)
            scheduleButtons += allDays
            val batch = android.widget.FrameLayout(this).apply {
                addView(allDays, android.widget.FrameLayout.LayoutParams(-2, -2,
                    (if (style.studio) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL))
            }
            if (style.studio) {
                allDays.background = style.shape(style.page, outline = true, radius = 10)
                allDays.setPaddingRelative(dp(12), dp(6), dp(10), dp(6))
            }
            // SettingsPairLayout needs a finite measure width. Nesting it as the
            // natural-size child of another pair gave it width 0 and made the
            // weekly action label consume several invisible lines at the landing.
            style.add(sleepCard, SettingsColumns(this, style, toggleRow, batch, org.json.JSONObject(),
                firstFraction = if (style.studio) .45f else .30f, minimumFirstWidth = { dp(190) }, minimumSecondWidth = { dp(96) },
                gapDp = 16, stackGapDp = 4).apply { tag = "settings/machine/weekly-actions" }, 2)
        } else scheduleButtons += action(sleepCard, getString(R.string.machine_settings_schedule_every_day)) {
            editScheduleDay(null, getString(R.string.machine_settings_schedule_every_day))
        }
        controlButtons += sleepScheduleButton
        val dayNames = listOf(R.string.machine_settings_sunday, R.string.machine_settings_monday,
            R.string.machine_settings_tuesday, R.string.machine_settings_wednesday,
            R.string.machine_settings_thursday, R.string.machine_settings_friday, R.string.machine_settings_saturday)
        scheduleGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "settings/machine/week-tiles-section" }
        sleepCard.addView(scheduleGrid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val dayGrid = if (documentMode) SettingsWideGrid(this, style, 7, 88, 664, 8,
            stackUntilWide = true, equalizeRowHeight = true) { columns ->
            // The wide tile uses a tinted surface; ordinary body ink passes on it
            // in both appearances. Narrow documents retain their existing projection.
            wideScheduleTiles = columns > 1
            scheduleCards.forEach {
                it.period.setTextColor(if (wideScheduleTiles) style.ink else style.muted)
                it.heading.setTextColor(weeklyTileHeadingInk(style, wideScheduleTiles, it.enabled))
            }
        }.apply {
            tag = "settings/machine/weekly-grid"
            scheduleGrid.addView(this, LinearLayout.LayoutParams(-1, -2))
        } else null
        val scheduleColumns = if (resources.configuration.screenWidthDp >= 900) 2 else 1
        (0..6).chunked(scheduleColumns).forEach { days ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (dayGrid == null) scheduleGrid.addView(row)
            days.forEach { day ->
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val horizontal = dp(if (documentMode) 8 else 16)
                    setPadding(horizontal, dp(8), horizontal, dp(8))
                    background = style.shape(style.selected)
                    minimumHeight = dp(if (documentMode) 64 else 48)
                    tag = "product/settings/machine/schedule/day/$day"
                    isFocusable = true
                    setOnClickListener { editScheduleDay(day, getString(dayNames[day])) }
                }
                scheduleButtons += cell
                if (dayGrid != null) dayGrid.addView(cell)
                else row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    topMargin = dp(8)
                    if (day != days.last()) marginEnd = dp(8)
                })
                val heading = style.text("",TaskProductVisualStyle.action).also {style.add(cell,it)}
                val period = style.text("",TaskProductVisualStyle.auxiliary,secondary=true).also {
                    if (documentMode) it.fontFeatureSettings = "tnum"
                    style.add(cell,it,4)
                }
                scheduleCards += ScheduleCard(heading, period)
            }
            if (dayGrid == null && days.size < scheduleColumns)
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        }
        val cupCard = if (documentMode) maintenanceSection else
            card(maintenanceSection, getString(R.string.machine_settings_cups_title))
        cupCountValue = text(cupCard, if (documentMode) getString(R.string.settings_maintenance_no_cup_count)
            else settingsPresentation.cupCount(null, false), 16)
        cupCountValue.tag = "product/settings/machine/cup-count"
        cupResetStatus = text(cupCard, getString(R.string.machine_settings_cups_initial), 14)
        cupResetButton = action(cupCard, getString(R.string.machine_settings_cups_reset)) { confirmCupReset() }.also {
            if (documentMode) visual.maintenanceAction(it, danger = true)
        }
        listOf(brewInput, compensationInput, steamInput, standbyTemperatureInput).forEachIndexed { index, input ->
            savedInstanceState?.getString("machineDraft$index")?.let { input.setText(it) }
            input.tag = savedInstanceState?.getString("machineReadback$index")
        }
        if (documentSections != null) {
            body.removeView(controlsPane)
            overview.visibility = View.GONE
            temperatureSection.removeView(controls); functionsSection.removeView(functionsCard)
            controls.getChildAt(controls.childCount-1).visibility = View.GONE
            listOf(controls, functionsCard, standbyCard, sleepCard).forEach { it.markSettingsGroupMaterial(style) }
            controls.tag = "settings/machine/temperature-card"
            style.apply(functionsCard.getChildAt(0) as TextView, TaskProductVisualStyle.Type(18, 700, 26))
            controls.getChildAt(0).visibility = View.GONE // The page heading already names this group.
            val grouped = temperatureRows.take(3)
            val temperatureGrid = style.column("settings/machine/temperature-grid")
            for ((index, draft) in listOf(grouped[0], grouped[2], grouped[1]).withIndex()) {
                controls.removeView(draft)
                val row = if (index < 2) {
                    val boiler = if (index == 0) BoilerTargetSteps.Boiler.BREW else BoilerTargetSteps.Boiler.STEAM
                    val label = getString(if (index == 0) R.string.settings_hig_brew_temp else R.string.settings_hig_steam_temp)
                    SettingsBoilerTargetRow(host, visual, boiler, label,
                        refresh = { service?.refreshBoilerTargetBaseline(); render() }) { delta ->
                        service?.stepBoilerTarget(boiler, delta)
                        render()
                    }.also(targetRows::add)
                } else draft.apply {
                    background = null
                    setPadding(0, dp(4), 0, dp(4))
                    usePanelField()
                }
                if (temperatureGrid.childCount > 0) style.divider(temperatureGrid, top = 0, bottom = 0)
                temperatureGrid.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
            controls.addView(temperatureGrid, 1, LinearLayout.LayoutParams(-1, -2))
            val standbyRow = temperatureRows.last().apply {
                usePanelField()
                background = null
                setPadding(0, dp(4), 0, dp(4))
            }
            embeddedStandbyDelay = standbyDelay
            standbyCard.removeView(standbyDelay)
            standbyCard.removeView(standbyRow)
            val standbyGrid = SettingsWideGrid(this, style, 2, 240, 560, if (style.studio) 28 else 12) { columns ->
                standbyRow.setWideDraftLayout(columns > 1)
            }.apply {
                tag = "settings/machine/standby-grid"
                val delay = visual.pair(style.text(getString(R.string.machine_settings_standby_delay_title),
                    TaskProductVisualStyle.action), standbyDelay, "settings/machine/standby-delay")
                standbyDelay.minimumWidth = dp(112)
                visual.action(standbyDelay, outline = true, icon = "chevron", atEnd = true)
                if (style.studio) {
                    standbyDelay.background = style.shape(style.page, outline = true, radius = 10)
                    standbyDelay.setPaddingRelative(dp(12), dp(6), dp(10), dp(6))
                }
                addView(delay)
                addView(standbyRow)
            }
            standbyCard.tag = "settings/machine/standby-and-plan"
            standbyCard.getChildAt(0).visibility = View.GONE
            val scheduleBanner = buildQueueBanner("settings/schedule", if (style.studio) style.page else style.surface).also {
                scheduleQueueBannerView = it
            }
            standbyCard.addView(scheduleBanner.root, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            style.add(standbyCard, standbyGrid, 0)
            style.divider(standbyCard, top = 4, bottom = 4)
            standbyCard.getChildAt(standbyCard.childCount - 1).tag = "settings/machine/standby-divider"
            sleepCard.getChildAt(0).visibility = View.GONE
            while (sleepCard.childCount > 0) {
                val child = sleepCard.getChildAt(0)
                val params = child.layoutParams
                sleepCard.removeViewAt(0)
                standbyCard.addView(child, params)
            }
            val pairs=listOf(brewHeatingButton to R.string.settings_hig_brew_heat,steamHeatingButton to R.string.setting_steam_heating,
                lightButton to R.string.setting_light,waterSupplyButton to R.string.machine_settings_supply_label,runModeButton to R.string.machine_settings_run_mode_label)
            val functionGrid = SettingsWideGrid(this, style, 3, if (style.studio) 132 else 102, if (style.studio) 420 else 322, if (style.studio) 10 else 8).apply {
                tag = "settings/machine/function-grid"
            }
            val choiceGrid = SettingsWideGrid(this, style, if (style.studio) 1 else 2, 158, if (style.studio) 9999 else 326, 12).apply {
                tag = "settings/machine/setting-choices"
            }
            pairs.forEach {(button,label)->
                val control = if (button is HoyiSwitch) button.parent as SettingsObservedSwitch else button
                functionsCard.removeView(control)
                val caption = when (label) {
                    R.string.machine_settings_supply_label -> R.string.settings_hig_supply_short
                    R.string.machine_settings_run_mode_label -> R.string.settings_hig_run_short
                    else -> label
                }
                val row = visual.pair(style.text(getString(caption),TaskProductVisualStyle.Type(if (style.studio && button is HoyiSwitch) 14 else 16, 550, 22)), control,
                    "settings/machine/function/$label", gapDp = if (button is HoyiSwitch) (if (style.studio) 8 else 4) else (if (style.studio) 12 else 6))
                if (style.studio && button is HoyiSwitch) {
                    row.background = style.shape(style.page, radius = 12)
                    row.setPadding(dp(12), dp(2), dp(8), dp(2))
                } else if (style.studio) {
                    row.setPadding(0, dp(4), 0, dp(4))
                } else {
                    row.setPadding(0, 0, 0, 0)
                }
                (if (button is HoyiSwitch) functionGrid else choiceGrid).addView(row)
            }
            style.divider(controls, top = 4, bottom = 4)
            style.add(controls, choiceGrid, 0)
            style.add(functionsCard, functionGrid, 4)
            style.divider(functionsCard, top = 4, bottom = 4)
            machineModes = MachineModeControls(host, settingsPanel = true) { change ->
                submitSetting(change)
                render()
            }.also { functionsCard.addView(it, LinearLayout.LayoutParams(-1,-2)) }
            body.addView(recoveryCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            val tankCard = WaterTankSettingsCard(host, visual, ::openWaterTankDetail).also {
                waterTankSettingsCard = it
            }
            val wideMachineColumns = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_PORTRAIT &&
                resources.configuration.screenWidthDp >= 780
            if (wideMachineColumns) {
                style.add(body, SettingsColumns(host, style, controls, functionsCard, org.json.JSONObject(),
                    firstFraction = .48f, gapDp = 14, minimumFirstWidth = { dp(345) }, minimumSecondWidth = { dp(380) },
                    stackGapDp = 12, equalizeHeight = true, onMeasuredSplit = { split ->
                        grouped.forEach { it.setWideDraftLayout(split) }
                        val tablet = split && resources.configuration.smallestScreenWidthDp >= 600
                        grouped[1].setTabletQuantityAlignment(tablet)
                        targetRows.forEach { it.alignTabletQuantities(tablet) }
                        machineModes?.setWidePanel(split)
                    }).apply { tag = "settings/machine/main-columns" })
                body.addView(tankCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            } else {
                // Portrait / narrow: keep water tank card immediately below `供水` (controls), before `加热与机器功能` (functionsCard).
                grouped.forEach { it.setWideDraftLayout(false) }
                grouped[1].setTabletQuantityAlignment(false)
                targetRows.forEach { it.alignTabletQuantities(false) }
                machineModes?.setWidePanel(false)
                val stackedColumns = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    tag = "settings/machine/main-columns"
                    addView(controls, LinearLayout.LayoutParams(-1, -2))
                    addView(tankCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
                    addView(functionsCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
                }
                style.add(body, stackedColumns)
            }
            body.addView(queueBannerView.root, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            (settings.parent as? android.view.ViewGroup)?.removeView(settings)
            body.addView(settings)
            standbySection.removeView(standbyCard)
            val scheduleSection = documentSections.getValue("schedule")
            val schedRecovery = MachineRecoveryCard(
                context = host,
                style = style,
                onConnect = { openSection("devices") },
                onRefreshReadback = { refreshReadback() },
                onAcknowledge = { showRecoveryConfirmDialog() },
                onOpenMaintenance = { openSection("maintenance") },
                onDismiss = {
                    service?.dismissUnconfirmedWriteReminder()
                    render()
                },
            ).also { scheduleRecoveryCard = it }
            scheduleSection.addView(schedRecovery, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            style.add(scheduleSection, standbyCard)
            controlsPane.removeView(maintenanceSection)
            val maintenanceTarget = documentSections["maintenance"]
            if (maintenanceTarget != null) {
                maintenanceSection.visibility = View.VISIBLE
                val maintRecovery = MachineRecoveryCard(
                    context = host,
                    style = style,
                    onConnect = { openSection("devices") },
                    onRefreshReadback = { refreshReadback() },
                    onAcknowledge = { showRecoveryConfirmDialog() },
                    onOpenMaintenance = { openSection("maintenance") },
                    onDismiss = {
                        service?.dismissUnconfirmedWriteReminder()
                        render()
                    },
                ).also { maintenanceRecoveryCard = it }
                val maintWarning = ExtractionHistoryVisualStyle(host)
                val maintBanner = style.text("", TaskProductVisualStyle.auxiliary, "settings/maintenance/blocked-banner").apply {
                    setTextColor(maintWarning.warningInk)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = style.shape(maintWarning.warningSurface, outline = true, radius = 12)
                    keepOwnBackdropTreatment()
                    visibility = View.GONE
                }.also { maintenanceBlockedBanner = it }
                maintenanceSection.addView(maintRecovery, 0, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
                maintenanceSection.addView(maintBanner, 1, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
                maintenanceTarget.addView(maintenanceSection)
            }
        } else         if (embedded) {
            overview.visibility = View.GONE
            tabsScroll.visibility = View.GONE
            settingSections.forEachIndexed { index, section -> section.visibility = if (index < 2) View.VISIBLE else View.GONE }
            writeCard.visibility = View.GONE // Status remains outside the collapsible editor.
            temperatureRows.take(3).forEach { row -> row.setPadding(row.paddingLeft, dp(4), row.paddingRight, dp(4)) }
            listOf(controls, functionsCard).forEach { card -> card.setPadding(dp(8), dp(8), dp(8), dp(8)) }
            controls.getChildAt(controls.childCount - 1).visibility = View.GONE
            listOf(brewHeatingButton, steamHeatingButton, lightButton, waterSupplyButton, runModeButton).forEach {
                (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
            }
            controlsPane.removeView(temperatureSection); controlsPane.removeView(functionsSection)
            controlsPane.addView(SettingsColumns(host, style, temperatureSection, functionsSection, org.json.JSONObject(),
                firstFraction=.62f,
                minimumFirstWidth={ temperatureRows.take(3).maxOf { it.minimumInlineWidthPx() } + controls.paddingLeft + controls.paddingRight },
                minimumSecondWidth={ listOf(brewHeatingButton, steamHeatingButton, lightButton, waterSupplyButton, runModeButton)
                    .maxOf { view ->
                        val it = view as Button
                        kotlin.math.ceil(it.paint.measureText(it.text.toString())).toInt() + it.compoundPaddingLeft + it.compoundPaddingRight
                    }
                    + functionsCard.paddingLeft + functionsCard.paddingRight }), 0, LinearLayout.LayoutParams(-1, -2))
            val advanced = listOf(R.string.machine_settings_tab_standby, R.string.machine_settings_tab_schedule, R.string.machine_settings_tab_maintenance)
                .joinToString(" · ") { getString(it) }
            action(body, advanced) { host.startActivity(Intent(host, MachineSettingsActivity::class.java).putExtra("section", 2)) }.apply {
                minimumHeight = dp(48)
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(4)
            }

        } else showSettingsSection(savedInstanceState?.getInt("settingsSection") ?: host.intent.getIntExtra("section", 0))
        render()
    }

    fun attachReadbackAction(header: LinearLayout) {
        (settingsToggle.parent as? android.view.ViewGroup)?.removeView(settingsToggle)
        settingsToggle.tag = "settings/machine/readback-action"
        settingsToggle.minimumHeight = dp(48)
        header.addView(settingsToggle, LinearLayout.LayoutParams(-2, -2))
        updateReadbackActionLabel()
    }

    private fun updateReadbackActionLabel() {
        val caption = if (documentMode) {
            if (detailsExpanded) R.string.settings_hig_readback_hide else R.string.settings_hig_readback_details
        } else if (detailsExpanded) R.string.machine_settings_readback_collapse else R.string.machine_settings_readback_expand
        settingsToggle.text = getString(caption)
    }

    fun start() {
        visible = true
        if (!bound) bound = bindService(Intent(this, MobileService::class.java), connection, 0)
        if (!simulatedMock) service?.requestMachineSettingsReadback(includeMissingSchedule = true)
        handler.post(refresh)
    }
    fun refreshReadback(): Boolean {
        if (simulatedMock) return false
        val started = service?.requestMachineSettingsReadback(includeMissingSchedule = true, force = true) == true
        render()
        return started
    }
    fun stop() {
        dialogs.forEach { it.dismiss() }; dialogs.clear()
        waterTankDetailDialog?.dialog?.dismiss(); waterTankDetailDialog = null
        visible = false
        handler.removeCallbacks(refresh)
        release()
    }
    fun save(outState: Bundle) {
        outState.putBoolean("settingsExpanded", detailsExpanded)
        outState.putInt("settingsSection", selectedSettingsSection)
        listOf(brewInput, compensationInput, steamInput, standbyTemperatureInput).forEachIndexed { index, input ->
            outState.putString("machineDraft$index", input.text.toString())
            outState.putString("machineReadback$index", input.tag as? String)
        }
    }
    private fun showSettingsSection(index: Int) {
        selectedSettingsSection = index.coerceIn(settingSections.indices)
        settingSections.forEachIndexed { position, section ->
            val selected = position == selectedSettingsSection
            section.visibility = if (selected) View.VISIBLE else View.GONE
            settingTabs[position].apply {
                visual.palette.apply(this,if(selected)TaskProductVisualStyle.action else TaskProductVisualStyle.body,!selected)
                minimumHeight = dp(48); minHeight = dp(48)
                setTextColor(if(selected)visual.palette.accent else visual.palette.muted)
                isSelected = selected
                typeface = TaskTypography.face(context, if (selected) 500 else 400)
                val baseline = GradientDrawable().apply { setColor(visual.palette.border) }
                val indicator = GradientDrawable().apply {
                    setColor(if(selected)visual.palette.accent else visual.palette.border)
                    cornerRadius = dp(2).toFloat()
                }
                background = android.graphics.drawable.LayerDrawable(arrayOf(baseline, indicator)).apply {
                    setLayerHeight(0, dp(1))
                    setLayerGravity(0, Gravity.BOTTOM)
                    setLayerHeight(1, dp(if (selected) 3 else 1))
                    setLayerGravity(1, Gravity.BOTTOM)
                    setLayerInset(1, dp(8), 0, dp(8), 0)
                }
            }
        }
    }
    private fun release() {
        if (bound) { unbindService(connection); bound = false }
        service = null
    }
    private fun render() {
        try { renderContent() } finally {
            if (::connectionState.isInitialized && ::writeStatus.isInitialized) {
                val snapshot = service?.snapshot
                val syncing = snapshot?.coffeeState == DeviceState.READY && service?.machineSettingsSyncPending == true
                val effectiveFresh = snapshot?.coffeeState == DeviceState.READY &&
                    (service?.machineSettingsFresh == true || (syncing && service?.settingsReadbackWithinWindow == true))
                val freshness = getString(when {
                    snapshot?.settings == null -> R.string.machine_settings_readback_missing
                    effectiveFresh -> R.string.machine_settings_readback_current
                    syncing -> R.string.machine_settings_sync_pending
                    else -> R.string.machine_settings_readback_stale
                })
                val connection = if (simulatedMock && documentMode) "Mock" else connectionState.text.toString()
                val activityStatus = service?.let(::extractionStatus)
                val base = listOfNotNull(connection, freshness, activityStatus).joinToString(" · ")
                val ready = documentMode && snapshot?.coffeeState == DeviceState.READY &&
                    snapshot.settings != null && effectiveFresh && activityStatus == null
                val concise = if (ready) getString(R.string.settings_hig_machine_read_back) else base
                val queueBadge = service?.let { owner ->
                    if (owner.machineSettingQueueActive) {
                        val queued = owner.machineSettingQueueCount
                        if (queued > 0) getString(R.string.settings_queue_pending_count, queued) else null
                    } else null
                }
                val feedback = writeStatus.text.takeIf { it.isNotBlank() }
                statusChanged(listOfNotNull(concise, queueBadge, feedback).joinToString("\n"))
            }
        }
    }
    private fun extractionStatus(owner: MobileService): String? {
        if (owner.manualShotActive) return getString(R.string.settings_hig_machine_extracting)
        val state = owner.shotState
        if (!ShotGate.active(state)) return null
        val displayState = ExtractionStartObservationPresentation.displayState(state, owner.shotStartObservation,
            requiresStartObservation = owner.usesAutomaticBoilerSettingsSync,
            legacyFlowObserved = owner.hasObservedExtractionFlow)
        return getString(ExtractionStartObservationPresentation.stateLabel(displayState))
    }

    private fun renderContent() {
        if (!::connectionState.isInitialized) return
        val owner = service
        val snapshot = owner?.snapshot ?: MobileSnapshot()
        val ready = snapshot.coffeeState == DeviceState.READY
        disclaimerView?.update(if (simulatedMock) getString(R.string.machine_settings_mock_disclaimer)
            else getString(R.string.machine_settings_real_disclaimer))
        connectionState.update(if (simulatedMock) getString(R.string.machine_settings_mock_connection) else
            getString(R.string.machine_settings_connection_summary,
                DeviceStatusText.label(this, snapshot.coffeeState), getString(if (ready)
                    R.string.machine_settings_authenticated else R.string.machine_settings_not_current)))
        val reported = snapshot.settings
        val syncing = ready && owner?.machineSettingsSyncPending == true
        val effectiveFresh = ready && (owner?.machineSettingsFresh == true ||
            (syncing && owner?.settingsReadbackWithinWindow == true))
        settingsOverview.update(if (reported == null) getString(R.string.machine_settings_readback_missing) else
            getString(R.string.machine_settings_readback_summary,
                getString(when {
                    effectiveFresh -> R.string.machine_settings_readback_current
                    syncing -> R.string.machine_settings_sync_pending
                    else -> R.string.machine_settings_readback_stale
                }),
                settingsPresentation.standbyDelay(reported.standbyMinutes),
                reported.cupCount.toString()))
        brewTemperatureValue.update(reported?.let { it.brewTemperatureC.toString() } ?: "—")
        steamTemperatureValue.update(reported?.let { it.steamTemperatureC.toString() } ?: "—")
        brewTemperatureUnit.visibility=if(reported==null)View.GONE else View.VISIBLE
        steamTemperatureUnit.visibility=if(reported==null)View.GONE else View.VISIBLE
        runModeValue.update(reported?.let { if (it.flags and 0x04 != 0) getString(R.string.setting_run_studio) else getString(R.string.setting_run_cafe) } ?: "—")
        supplyValue.update(reported?.let { if (it.flags and 0x02 != 0) getString(R.string.setting_water_piped) else getString(R.string.setting_water_tank) } ?: "—")
        if (ready && reported != null) {
            prefill(brewInput, reported.brewTemperatureC)
            prefill(steamInput, reported.steamTemperatureC)
            prefill(standbyTemperatureInput, reported.standbyTemperatureC)
            reported.brewCompensationTenthsC.takeIf { it % 10 == 0 }?.let {
                prefill(compensationInput, it / 10)
            }
        }
        settings.update(settingsPresentation.settings(snapshot.settings))
        settingsToggle.visibility = if (reported == null) View.GONE else View.VISIBLE
        settings.visibility = if (reported != null && detailsExpanded) View.VISIBLE else View.GONE
        val scheduleUnconfigured = io.openhoyi.session.SleepScheduleFreshness.isUnconfigured(
            snapshot.sleepFirst, snapshot.sleepSecond)
        schedule.update(when {
            snapshot.sleepFirst == null && snapshot.sleepSecond == null -> getString(R.string.machine_settings_schedule_missing)
            scheduleUnconfigured -> getString(R.string.machine_settings_schedule_unconfigured)
            WeeklySleepSchedule.fromReadback(snapshot.sleepFirst, snapshot.sleepSecond) == null ->
                getString(R.string.machine_settings_schedule_incomplete)
            owner?.sleepScheduleFresh != true -> getString(R.string.machine_settings_schedule_stale)
            else -> getString(R.string.machine_settings_schedule_current)
        })
        if (documentMode) schedule.visibility = if (owner?.sleepScheduleFresh == true &&
            WeeklySleepSchedule.fromReadback(snapshot.sleepFirst, snapshot.sleepSecond) != null) View.GONE else View.VISIBLE
        scheduleGrid.visibility = if ((snapshot.sleepFirst == null && snapshot.sleepSecond == null) || scheduleUnconfigured) View.GONE else View.VISIBLE
        settingsPresentation.scheduleDaySummaries(snapshot.sleepFirst, snapshot.sleepSecond)
            .forEachIndexed { index, day ->
                scheduleCards[index].heading.update(
                    if (documentMode) "${day.name}  ›" else "${day.name} · ${day.state}")
                val period = scheduleCards[index].period
                if (documentMode && day.enabled == true) {
                    period.update(day.compactPeriod)
                    if (period.contentDescription != day.period) period.contentDescription = day.period
                } else {
                    period.update(if (documentMode) day.state else day.period)
                    if (period.contentDescription != null) period.contentDescription = null
                }
                val tile = scheduleCards[index]
                tile.enabled = day.enabled == true
                tile.heading.setTextColor(weeklyTileHeadingInk(visual.palette, wideScheduleTiles, tile.enabled))
            }
        val scheduleState = owner?.scheduleWriteState
        val scheduleFeedback = SettingsOperationFeedback.schedule(scheduleState)
            ?: R.string.machine_settings_unchanged.takeIf {
                !documentMode && (scheduleState == null || scheduleState == SleepScheduleWriteTracker.State.IDLE)
            }
        scheduleWriteStatus.visibility = if (scheduleFeedback == null) View.GONE else View.VISIBLE
        scheduleWriteStatus.update(scheduleFeedback?.let {
            getString(R.string.machine_settings_schedule_status_prefix) + getString(it)
        }.orEmpty())
        val cupCountFresh = ready && owner?.machineSettingsFresh == true
        val cups = if (documentMode) reported?.cupCount?.takeIf { cupCountFresh }?.let {
            resources.getQuantityString(R.plurals.settings_maintenance_cup_count, it, it)
        } ?: getString(R.string.settings_maintenance_no_cup_count)
        else settingsPresentation.cupCount(reported, cupCountFresh)
        cupCountValue.update(cups)
        cupCountChanged(cups)
        val cupState = owner?.cupResetState
        val cupFeedback = SettingsOperationFeedback.cups(cupState)
            ?: R.string.machine_settings_cups_initial.takeIf { cupState == null || cupState == CupResetTracker.State.IDLE }
        cupResetStatus.visibility = if (cupFeedback == null) View.GONE else View.VISIBLE
        cupResetStatus.update(cupFeedback?.let {
            getString(R.string.machine_settings_cup_status_prefix) + getString(it)
        }.orEmpty())
        val settingState = owner?.settingWriteState
        val settingFeedback = SettingsOperationFeedback.setting(settingState)
        val settingMessage = settingFeedback?.let {
            val change = owner?.pendingSetting?.let(settingsPresentation::change)
                ?: getString(R.string.machine_settings_generic_setting)
            "$change · ${getString(it)}"
        } ?: getString(R.string.machine_settings_feedback_initial).takeIf {
            !documentMode && (settingState == null || settingState == SettingsWriteTracker.State.IDLE)
        }.orEmpty()
        writeCard.visibility = if (inlineWriteCard && settingMessage.isNotEmpty()) View.VISIBLE else View.GONE
        writeStatus.update(settingMessage)
        val idle = snapshot.coffee as? io.openhoyi.protocol.IdleTelemetry
        val now = android.os.SystemClock.elapsedRealtime()
        val editable = MachineSettingsEditGate.allowed(owner, snapshot, now)
        val strictEditable = editable && owner?.machineSettingQueueActive != true
        fun slotEditable(slot: MachineSettingsWriteQueue.Slot): Boolean =
            MachineSettingsEditGate.canQueueSetting(owner, slot, snapshot, now)
        val brewHeatEditable = slotEditable(MachineSettingsWriteQueue.Slot.BREW_HEATING)
        val steamHeatEditable = slotEditable(MachineSettingsWriteQueue.Slot.STEAM_HEATING)
        val lightEditable = slotEditable(MachineSettingsWriteQueue.Slot.LIGHT)
        val runModeEditable = slotEditable(MachineSettingsWriteQueue.Slot.RUN_MODE)
        val compensationEditable = slotEditable(MachineSettingsWriteQueue.Slot.BREW_COMPENSATION)
        val standbyDelayEditable = slotEditable(MachineSettingsWriteQueue.Slot.STANDBY_DELAY)
        val standbyTempEditable = slotEditable(MachineSettingsWriteQueue.Slot.STANDBY_TEMPERATURE)
        val sleepSwitchEditable = slotEditable(MachineSettingsWriteQueue.Slot.SLEEP_SCHEDULE_ENABLED)
        brewSetButton.isEnabled = strictEditable
        steamSetButton.isEnabled = strictEditable
        compensationSetButton.isEnabled = compensationEditable
        standbySetButton.isEnabled = standbyTempEditable
        standbyDelayButton.isEnabled = standbyDelayEditable
        brewHeatingButton.isEnabled = brewHeatEditable
        steamHeatingButton.isEnabled = steamHeatEditable
        lightButton.isEnabled = lightEditable
        runModeButton.isEnabled = runModeEditable
        waterSupplyButton.isEnabled = strictEditable
        if (documentMode) {
            val observedTenths = listOf(reported?.brewTemperatureC?.times(10),
                reported?.brewCompensationTenthsC, reported?.steamTemperatureC?.times(10),
                reported?.standbyTemperatureC?.times(10))
            val rowEditables = listOf(strictEditable, compensationEditable, strictEditable, standbyTempEditable)
            temperatureRows.forEachIndexed { index, row -> row.presentDraftBaseline(observedTenths[index], rowEditables[index]) }
            targetRows.forEach { row ->
                row.show(owner?.boilerTargetDisplay(row.boiler), owner?.mayStepBoilerTarget() == true && owner.machineSettingQueueActive != true,
                    owner?.boilerTargetFeedback(row.boiler), owner?.boilerTargetNeedsReadback() == true,
                    owner?.canRefreshBoilerTarget() == true)
            }
        }
        cupResetButton.isEnabled = strictEditable && snapshot.settings?.cupCount?.let { it > 0 && it == idle?.cupCount } == true &&
            owner?.sleepNowState !in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP)
        scheduleButtons.forEach { it.isEnabled = strictEditable &&
            owner?.sleepScheduleFresh == true }
        sleepScheduleButton.isEnabled = sleepSwitchEditable &&
            (snapshot.settings?.flags?.and(0x01) == 1 ||
                owner?.sleepScheduleFresh == true)
        val recoveryGuide = if (simulatedMock) null else owner?.machineRecoveryGuide()
        recoveryCard.present(recoveryGuide, settingsPresentation)
        scheduleRecoveryCard?.present(recoveryGuide, settingsPresentation)
        maintenanceRecoveryCard?.present(recoveryGuide, settingsPresentation)
        maintenanceBlockedBanner?.let { banner ->
            val msg = transientMaintenanceBanner?.takeIf { recoveryGuide == null }.orEmpty()
            banner.update(msg)
            val vis = if (msg.isEmpty()) View.GONE else View.VISIBLE
            if (banner.visibility != vis) banner.visibility = vis
        }
        renderQueueBanner(owner, recoveryGuide != null)
        fun status(control:View,label:Int,value:Int,format:Int=R.string.setting_toggle_status) {
            if (control is SettingsBinaryChoice) {
                control.present(snapshot.settings?.let {
                    val bit = if (label == R.string.machine_settings_supply_label) 0x02 else 0x04
                    it.flags and bit != 0
                })
                return
            }
            val button = control as Button
            if (button is HoyiSwitch) {
                val brew=button===brewHeatingButton
                val boiler=brew || button===steamHeatingButton
                val light=button===lightButton
                val slotEnabled = when {
                    brew -> brewHeatEditable
                    button === steamHeatingButton -> steamHeatEditable
                    light -> lightEditable
                    else -> editable
                }
                val recovery=owner?.settingWriteState==SettingsWriteTracker.State.UNKNOWN && when {
                    brew -> owner.pendingSetting is MachineSettingChange.BrewHeating
                    button===steamHeatingButton -> owner.pendingSetting is MachineSettingChange.SteamHeating
                    light -> owner.pendingSetting is MachineSettingChange.Light
                    else -> false
                }
                val retry=if(!slotEnabled && !simulatedMock) when {
                    boiler -> owner?.captureBoilerReadbackRetry(recovery,brew)
                    light -> owner?.captureSettingReadbackRetry(recovery) { it is MachineSettingChange.Light }
                    else -> null
                } else null
                button.readbackRetry=retry?.let {action -> {if(service===owner){action();render()}}}
                if(boiler && owner?.usesAutomaticBoilerSettingsSync==true) {
                    button.authoritativeToggleIdentity={service?.takeIf {it===owner}?.freshSettingsBoilerInteraction(brew)}
                    button.drawnToggleIdentity=if(slotEnabled)owner.freshSettingsBoilerInteraction(brew) else null
                } else {button.authoritativeToggleIdentity=null;button.drawnToggleIdentity=null}
                (button.parent as SettingsObservedSwitch).present(
                    snapshot.settings?.let { value == R.string.setting_on }, slotEnabled || retry!=null)
                return
            }
            val text=when {
                documentMode && snapshot.settings==null->getString(R.string.settings_unknown)
                documentMode->getString(value)
                format==R.string.setting_water_supply_status->getString(R.string.setting_water_supply_status,getString(value))
                format==R.string.setting_run_mode_status->getString(R.string.setting_run_mode_status,getString(value))
                else->getString(R.string.setting_toggle_status,getString(label),getString(value))
            }
            button.update(text)
        }
        embeddedStandbyDelay?.let { button ->
            val text = settingsPresentation.standbyDelay(snapshot.settings?.standbyMinutes)
            button.update(text)
            button.contentDescription = "${getString(R.string.machine_settings_standby_delay_title)} · $text"
        }
        status(brewHeatingButton,R.string.setting_brew_heating,if(snapshot.settings?.brewHeating==true)R.string.setting_on else R.string.setting_off)
        status(steamHeatingButton,R.string.setting_steam_heating,if(snapshot.settings?.steamHeating==true)R.string.setting_on else R.string.setting_off)
        status(lightButton,R.string.setting_light,if(snapshot.settings?.flags?.and(0x08)==0x08)R.string.setting_on else R.string.setting_off)
        status(waterSupplyButton,R.string.machine_settings_supply_label,if(snapshot.settings?.flags?.and(0x02)==0x02)R.string.setting_water_piped else R.string.setting_water_tank,R.string.setting_water_supply_status)
        status(runModeButton,R.string.machine_settings_run_mode_label,if(snapshot.settings?.flags?.and(0x04)==0x04)R.string.setting_run_studio else R.string.setting_run_cafe,R.string.setting_run_mode_status)
        machineModes?.render(service)
        waterTankSettingsCard?.render(service)
        if (sleepScheduleButton is HoyiSwitch) {
            val switchControl = sleepScheduleButton as HoyiSwitch
            val recovery = owner?.settingWriteState == SettingsWriteTracker.State.UNKNOWN &&
                owner.pendingSetting is MachineSettingChange.SleepScheduleEnabled
            val retry = if (!sleepScheduleButton.isEnabled && !simulatedMock) {
                owner?.captureSettingReadbackRetry(recovery) { it is MachineSettingChange.SleepScheduleEnabled }
            } else null
            switchControl.readbackRetry = retry?.let { action -> { if (service === owner) { action(); render() } } }
            (sleepScheduleButton.parent as SettingsObservedSwitch).present(
                snapshot.settings?.let { it.flags and 0x01 == 1 }, sleepScheduleButton.isEnabled || retry != null)
        } else sleepScheduleButton.update(getString(when(snapshot.settings?.flags?.and(0x01)) {
            1->R.string.setting_sleep_schedule_on
            0->R.string.setting_sleep_schedule_off
            else->R.string.setting_sleep_schedule_unknown
        }))
    }
    private val scheduleQueueSlots = setOf(
        MachineSettingsWriteQueue.Slot.STANDBY_DELAY,
        MachineSettingsWriteQueue.Slot.STANDBY_TEMPERATURE,
        MachineSettingsWriteQueue.Slot.SLEEP_SCHEDULE_ENABLED,
    )
    private fun isScheduleChange(change: MachineSettingChange): Boolean =
        change is MachineSettingChange.StandbyDelay ||
            change is MachineSettingChange.StandbyTemperature ||
            change is MachineSettingChange.SleepScheduleEnabled

    private fun openWaterTankDetail(address: String) {
        if (waterTankDetailDialog?.dialog?.isShowing == true) return
        val store = (host.application as MobileApplication).waterTankStore
        waterTankDetailDialog = WaterTankDetailDialog(
            activity = host,
            address = address,
            store = store,
            liveStateProvider = { service?.waterTankDisplayState() },
            onOpenCapacitySettings = { /* Already on machine settings */ },
            onDismissed = { waterTankDetailDialog = null; render() },
        )
    }

    private fun showBlockedBanner(message: String) {
        transientBlockedBanner = message
        render()
    }
    private fun showScheduleBlockedBanner(message: String) {
        if (documentMode) {
            transientScheduleBlockedBanner = message
            render()
        } else {
            showBlockedBanner(message)
        }
    }
    private fun showMaintenanceBlockedBanner(message: String) {
        if (documentMode) {
            transientMaintenanceBanner = message
            render()
        } else {
            showBlockedBanner(message)
        }
    }

    private fun submitSetting(change: MachineSettingChange) {
        val scheduleSection = documentMode && isScheduleChange(change)
        if (scheduleSection) transientScheduleBlockedBanner = null else transientBlockedBanner = null
        val owner = service ?: return
        owner.submitMachineSetting(change)?.let {
            if (scheduleSection) showScheduleBlockedBanner(it) else showBlockedBanner(it)
        }
    }

    private fun slotDisplayName(slot: MachineSettingsWriteQueue.Slot): String = getString(when (slot) {
        MachineSettingsWriteQueue.Slot.BREW_HEATING -> R.string.setting_brew_heating
        MachineSettingsWriteQueue.Slot.STEAM_HEATING -> R.string.setting_steam_heating
        MachineSettingsWriteQueue.Slot.LIGHT -> R.string.setting_light
        MachineSettingsWriteQueue.Slot.RUN_MODE -> R.string.machine_settings_run_mode_label
        MachineSettingsWriteQueue.Slot.LEVER_MODE -> R.string.machine_mode_title
        MachineSettingsWriteQueue.Slot.SLEEP_SCHEDULE_ENABLED -> R.string.machine_settings_schedule_title
        MachineSettingsWriteQueue.Slot.BREW_COMPENSATION -> R.string.m8_compensation_label
        MachineSettingsWriteQueue.Slot.STANDBY_DELAY -> R.string.machine_settings_standby_delay_title
        MachineSettingsWriteQueue.Slot.STANDBY_TEMPERATURE -> R.string.m8_standby_label
    })

    private fun intentDisplayLabel(intent: MachineSettingsWriteQueue.Intent, observed: io.openhoyi.protocol.Settings?): String {
        val change = observed?.let(intent::resolve)
        return if (change != null) settingsPresentation.change(change) else slotDisplayName(intent.slot)
    }

    private fun renderQueueBanner(owner: MobileService?, showingRecoveryCard: Boolean) {
        if (documentMode && scheduleQueueBannerView != null) {
            val machineSlots = MachineSettingsWriteQueue.Slot.entries.filterNot { it in scheduleQueueSlots }.toSet()
            renderQueueBannerInto(
                banner = queueBannerView,
                owner = owner,
                slots = machineSlots,
                blockedMessage = transientBlockedBanner,
                showingRecoveryCard = showingRecoveryCard,
                clearBlocked = { transientBlockedBanner = null },
            )
            renderQueueBannerInto(
                banner = requireNotNull(scheduleQueueBannerView),
                owner = owner,
                slots = scheduleQueueSlots,
                blockedMessage = transientScheduleBlockedBanner,
                showingRecoveryCard = showingRecoveryCard,
                clearBlocked = { transientScheduleBlockedBanner = null },
            )
        } else {
            renderQueueBannerInto(
                banner = queueBannerView,
                owner = owner,
                slots = MachineSettingsWriteQueue.Slot.entries.toSet(),
                blockedMessage = transientBlockedBanner,
                showingRecoveryCard = showingRecoveryCard,
                clearBlocked = { transientBlockedBanner = null },
            )
        }
    }

    private fun renderQueueBannerInto(
        banner: QueueBannerView,
        owner: MobileService?,
        slots: Set<MachineSettingsWriteQueue.Slot>,
        blockedMessage: String?,
        showingRecoveryCard: Boolean,
        clearBlocked: () -> Unit,
    ) {
        val observed = owner?.snapshot?.settings
        val lines = mutableListOf<String>()
        val queuedSlots = mutableListOf<Pair<MachineSettingsWriteQueue.Slot, String>>()
        val unsentSlots = mutableListOf<String>()
        val failedSlots = mutableListOf<String>()

        if (owner != null) {
            MachineSettingsWriteQueue.Slot.entries.filter { it in slots }.forEach { slot ->
                when (owner.machineSettingSlotFeedback(slot)) {
                    MachineSettingsWriteQueue.Feedback.CONFIRMING -> {
                        val pendingLabel = owner.pendingSetting?.let(settingsPresentation::change)
                            ?: slotDisplayName(slot)
                        lines += getString(R.string.settings_queue_syncing, pendingLabel)
                    }
                    MachineSettingsWriteQueue.Feedback.QUEUED -> {
                        val intent = owner.machineSettingQueuedIntent(slot)
                        val label = intent?.let { intentDisplayLabel(it, observed) } ?: slotDisplayName(slot)
                        queuedSlots += slot to label
                    }
                    MachineSettingsWriteQueue.Feedback.NOT_SENT -> unsentSlots += slotDisplayName(slot)
                    MachineSettingsWriteQueue.Feedback.FAILED,
                    MachineSettingsWriteQueue.Feedback.FAILED_WITH_UNSENT -> failedSlots += slotDisplayName(slot)
                    else -> Unit
                }
            }
        }
        if (failedSlots.isNotEmpty()) {
            lines += getString(R.string.settings_queue_failed_notice, failedSlots.joinToString("、"))
        }
        if (unsentSlots.isNotEmpty() && !showingRecoveryCard) {
            lines += getString(R.string.settings_queue_unsent_notice, unsentSlots.joinToString("、"))
        }
        blockedMessage?.let { lines += it }

        val show = lines.isNotEmpty() || queuedSlots.isNotEmpty()
        if (!show) {
            if (banner.root.visibility != View.GONE) banner.root.visibility = View.GONE
            banner.renderedSignature = ""
            return
        }
        val hasDismissibleNotice = (failedSlots.isNotEmpty() || unsentSlots.isNotEmpty() || blockedMessage != null) &&
            queuedSlots.isEmpty() && owner?.machineSettingQueueActive != true
        val signature = lines.joinToString("|") + "#" + queuedSlots.joinToString(",") + "#" + hasDismissibleNotice
        if (signature == banner.renderedSignature) return
        banner.renderedSignature = signature

        banner.root.visibility = View.VISIBLE
        val textContent = lines.joinToString("\n")
        banner.text.visibility = if (textContent.isEmpty()) View.GONE else View.VISIBLE
        banner.text.update(textContent)

        banner.chips.removeAllViews()
        queuedSlots.forEach { (slot, label) ->
            val chip = visual.palette.button(Button(host), outline = true).apply {
                text = getString(R.string.settings_queue_chip_cancel, label)
                minHeight = dp(48)
                minimumHeight = minHeight
                tag = "${banner.tagPrefix}/queue/cancel/${slot.name}"
                setOnClickListener {
                    service?.cancelQueuedMachineSetting(slot)
                    render()
                }
            }
            banner.chips.addView(chip)
        }
        if (hasDismissibleNotice) {
            val dismiss = visual.palette.button(Button(host), outline = true).apply {
                text = getString(R.string.settings_queue_dismiss)
                minHeight = dp(48)
                minimumHeight = minHeight
                tag = "${banner.tagPrefix}/queue/dismiss"
                setOnClickListener {
                    clearBlocked()
                    service?.clearMachineSettingQueueNotices(slots)
                    render()
                }
            }
            banner.chips.addView(dismiss)
        }
        banner.chips.visibility = if (banner.chips.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun showRecoveryConfirmDialog() {
        val owner = service ?: return
        if (owner.manualSafetyMessage == null && owner.splitRecoveryChoices.isNotEmpty()) {
            val choices = owner.splitRecoveryChoices
            val first = choices.firstOrNull() ?: return
            val obs = owner.splitObservation(first)
            val isSchedule = first.entry.kind == io.openhoyi.session.SplitMachineWriteJournal.Kind.SCHEDULE
            if (obs == null) {
                val msg = getString(owner.splitRecoveryMessage(first))
                if (isSchedule) showScheduleBlockedBanner(msg) else showBlockedBanner(msg)
                return
            }
            val evidenceRes = if (first.entry.target == obs.observed)
                R.string.service_v2_split_observed_match else R.string.service_v2_split_observed_different
            val summary = if (isSchedule) {
                getString(
                    R.string.recovery_guide_current_machine_summary,
                    settingsPresentation.scheduleDays(owner.snapshot.sleepFirst, owner.snapshot.sleepSecond),
                )
            } else {
                owner.snapshot.settings?.let {
                    getString(R.string.recovery_guide_current_machine_summary, settingsPresentation.overview(it))
                }.orEmpty()
            }
            val message = listOfNotNull(
                summary.takeIf { it.isNotBlank() },
                getString(evidenceRes),
                getString(R.string.recovery_guide_schedule_clear_note).takeIf { isSchedule },
            ).joinToString("\n\n")
            AlertDialog.Builder(host)
                .setTitle(if (isSchedule) R.string.home_recovery_schedule_title else R.string.home_recovery_setting_title)
                .setMessage(message)
                .setPositiveButton(R.string.home_recovery_clear) { _, _ ->
                    if (service === owner && !owner.resolveSplitObservation(obs)) {
                        val msg = getString(owner.splitRecoveryMessage(first))
                        if (isSchedule) showScheduleBlockedBanner(msg) else showBlockedBanner(msg)
                    }
                    render()
                }
                .setNegativeButton(R.string.machine_settings_cancel, null)
                .show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
            return
        }
        val kind = if (owner.manualSafetyMessage == null) owner.machineWriteRecoveryKind else null
        val title = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.CUP_RESET -> getString(R.string.home_recovery_cups_title)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> getString(R.string.home_recovery_setting_title)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> getString(R.string.home_recovery_schedule_title)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_NOW -> getString(R.string.home_recovery_sleep_title)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT -> getString(R.string.home_recovery_preheat_title)
            else -> getString(R.string.home_recovery_shot_title)
        }
        val baseMessage = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.CUP_RESET -> getString(R.string.home_recovery_cups_message)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> getString(R.string.home_recovery_setting_message)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> getString(R.string.home_recovery_schedule_message)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_NOW -> getString(R.string.home_recovery_sleep_message)
            io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT -> getString(R.string.home_recovery_preheat_message)
            else -> getString(R.string.home_recovery_shot_message)
        }
        val currentSummary = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> owner.snapshot.settings?.let {
                "\n\n" + getString(R.string.recovery_guide_current_machine_summary, settingsPresentation.overview(it))
            }.orEmpty()
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE ->
                "\n\n" + getString(
                    R.string.recovery_guide_current_machine_summary,
                    settingsPresentation.scheduleDays(owner.snapshot.sleepFirst, owner.snapshot.sleepSecond),
                ) + "\n\n" + getString(R.string.recovery_guide_schedule_clear_note)
            else -> ""
        }
        AlertDialog.Builder(host)
            .setTitle(title)
            .setMessage(baseMessage + currentSummary)
            .setPositiveButton(R.string.home_recovery_clear) { _, _ ->
                service?.acknowledgeManualSafety()
                render()
            }
            .setNegativeButton(R.string.machine_settings_cancel, null)
            .show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
    }

    private fun confirm(change: MachineSettingChange) {
        if (simulatedMock) {
            if (change is MachineSettingChange.WaterSupply) {
                AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_mock_confirm_title))
                    .setMessage(getString(R.string.machine_settings_mock_confirm_message, settingsPresentation.change(change)))
                    .setPositiveButton(getString(R.string.machine_settings_done)) { _, _ ->
                        service?.changeMachineSetting(change)
                        render()
                    }
                    .setNegativeButton(getString(R.string.machine_settings_cancel), null)
                    .show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
                return
            }
            AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_mock_confirm_title))
                .setMessage(getString(R.string.machine_settings_mock_confirm_message, settingsPresentation.change(change)))
                .setPositiveButton(getString(R.string.machine_settings_done), null).show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
            return
        }
        if (!MachineSettingsConfirmPolicy.requiresConfirmation(change)) {
            submitSetting(change)
            render()
            return
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_confirm_title))
            .setMessage(settingsPresentation.change(change) +
                if (change is MachineSettingChange.WaterSupply)
                    ("\n" + getString(R.string.machine_settings_water_warning))
                else if (change is MachineSettingChange.RunMode)
                    ("\n" + getString(R.string.machine_settings_run_warning))
                else if (change is MachineSettingChange.BrewCompensation)
                    ("\n" + getString(R.string.machine_settings_compensation_warning))
                else ("\n" + getString(R.string.machine_settings_readback_warning)))
            .setPositiveButton(getString(R.string.machine_settings_send)) { _, _ ->
                submitSetting(change)
                render()
            }
            .setNegativeButton(getString(R.string.machine_settings_cancel), null).show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
    }
    private fun confirmCupReset() {
        if (simulatedMock) {
            Toast.makeText(this, getString(R.string.machine_settings_mock_cup_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        val expected = service?.snapshot?.settings?.cupCount ?: return
        val input = EditText(this).apply {
            hint = getString(R.string.machine_settings_cup_input_hint, expected.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        visual.input(input)
        val viewport=SettingsDialogViewport(this).apply {addView(input)}
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_cup_check_title))
            .setMessage(getString(R.string.machine_settings_cup_check_message))
            .setView(viewport).setPositiveButton(getString(R.string.machine_settings_next), null).setNegativeButton(getString(R.string.machine_settings_cancel), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().toIntOrNull() != expected) {
                    input.error = getString(R.string.machine_settings_cup_input_error, expected.toString())
                    return@setOnClickListener
                }
                dialog.dismiss()
                AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_cup_confirm_title))
                    .setMessage(getString(R.string.machine_settings_cup_confirm_message, expected.toString()))
                    .setPositiveButton(getString(R.string.machine_settings_cup_send)) { _, _ ->
                        transientMaintenanceBanner = null
                        service?.resetCupCount(expected)?.let(::showMaintenanceBlockedBanner)
                        render()
                    }.setNegativeButton(getString(R.string.machine_settings_cancel), null).show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
            }
        }
        dialog.show()
        visual.dialog(dialog,viewport)
        AppDialog.styleShown(dialog); dialogs += dialog
    }
    private fun chooseStandbyDelay() {
        val values = listOf(15, 30, 60, 120, 0)
        val labels = arrayOf(getString(R.string.machine_settings_standby_15), getString(R.string.machine_settings_standby_30), getString(R.string.machine_settings_standby_60), getString(R.string.machine_settings_standby_120), getString(R.string.machine_settings_standby_never))
        AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_standby_delay_title))
            .setItems(labels) { _, index ->
                val temperature = service?.snapshot?.settings?.standbyTemperatureC
                if (temperature == null) showScheduleBlockedBanner(getString(R.string.machine_settings_readback_missing))
                else if (temperature !in 0..100) showScheduleBlockedBanner(getString(R.string.machine_settings_standby_temperature_invalid))
                else confirm(MachineSettingChange.StandbyDelay(values[index], temperature))
            }.show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
    }
    private fun editScheduleDay(index: Int?, name: String) {
        val baseline = service?.snapshot?.let {
            WeeklySleepSchedule.fromReadback(it.sleepFirst, it.sleepSecond)
        } ?: return
        val allDaysPrefill = if (index == null) {
            SleepScheduleEdit.prefillForAllDays(baseline, java.time.LocalDate.now().dayOfWeek.value % 7)
        } else null
        val previous = allDaysPrefill?.day ?: baseline.days[index!!]
        val style = visual.palette
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        if (allDaysPrefill != null && !allDaysPrefill.uniform) {
            val warning = ExtractionHistoryVisualStyle(host)
            val diffNotice = style.text(
                getString(R.string.machine_settings_schedule_diff_notice),
                TaskProductVisualStyle.auxiliary,
                "product/settings/machine/schedule/diff-notice",
            ).apply {
                setTextColor(warning.warningInk)
                background = style.shape(warning.warningSurface, outline = true, radius = 10)
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            form.addView(diffNotice, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        val enabled = CheckBox(this).apply {
            text = getString(R.string.machine_settings_day_enabled)
            isChecked = previous.enabled
            style.apply(this, TaskProductVisualStyle.body)
            minimumHeight = dp(48)
            minHeight = dp(48)
            form.addView(this)
        }
        val sleepCard = ScheduleTimeWheelCard(
            context = this,
            style = style,
            title = getString(R.string.machine_settings_schedule_sleep_time),
            hourLabel = getString(R.string.machine_settings_sleep_hour),
            minuteLabel = getString(R.string.machine_settings_sleep_minute),
            initialHour = previous.time.sleepHour,
            initialMinute = previous.time.sleepMinute,
            tagPrefix = "product/settings/machine/schedule/sleep",
        )
        val wakeCard = ScheduleTimeWheelCard(
            context = this,
            style = style,
            title = getString(R.string.machine_settings_schedule_wake_time),
            hourLabel = getString(R.string.machine_settings_wake_hour),
            minuteLabel = getString(R.string.machine_settings_wake_minute),
            initialHour = previous.time.wakeHour,
            initialMinute = previous.time.wakeMinute,
            tagPrefix = "product/settings/machine/schedule/wake",
        )
        val cardsLayout = ScheduleTimeCardsLayout(
            context = this,
            first = sleepCard,
            second = wakeCard,
            gapPx = dp(12),
            minSideBySideWidthPx = dp(360),
        ).apply {
            tag = "product/settings/machine/schedule/wheels"
        }
        form.addView(cardsLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.selected, radius = 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val previewText = style.text("", TaskProductVisualStyle.body, "product/settings/machine/schedule/preview").also {
            previewBox.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        style.text(
            getString(
                when {
                    simulatedMock -> R.string.machine_settings_schedule_mock_message
                    index == null -> R.string.machine_settings_schedule_sync_hint_all
                    else -> R.string.machine_settings_schedule_sync_hint_day
                },
            ),
            TaskProductVisualStyle.auxiliary,
            secondary = true,
        ).also {
            previewBox.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        form.addView(previewBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        fun updatePreview() {
            previewText.text = String.format(
                Locale.getDefault(),
                getString(R.string.machine_settings_schedule_preview_live),
                name,
                getString(if (enabled.isChecked) R.string.machine_settings_preview_enabled else R.string.setting_off),
                sleepCard.hour, sleepCard.minute, wakeCard.hour, wakeCard.minute,
            )
        }
        fun syncCardsEnabled() {
            sleepCard.setInteractiveEnabled(enabled.isChecked)
            wakeCard.setInteractiveEnabled(enabled.isChecked)
        }
        sleepCard.onTimeChanged = { _, _ -> updatePreview() }
        wakeCard.onTimeChanged = { _, _ -> updatePreview() }
        enabled.setOnCheckedChangeListener { _, _ ->
            syncCardsEnabled()
            updatePreview()
        }
        syncCardsEnabled()
        updatePreview()

        val viewport = SettingsDialogViewport(this).apply { tag = "product/settings/machine/schedule/dialog-scroll"; addView(form) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.machine_settings_schedule_day_title, name))
            .setView(viewport)
            .setPositiveButton(getString(R.string.machine_settings_schedule_save_sync), null)
            .setNegativeButton(getString(R.string.machine_settings_cancel), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val sh = sleepCard.hour
                val sm = sleepCard.minute
                val wh = wakeCard.hour
                val wm = wakeCard.minute
                val target = SleepScheduleEdit.target(
                    baseline, index,
                    WeeklySleepDay(enabled.isChecked, SleepDay(sh, sm, wh, wm)),
                )
                dialog.dismiss()
                if (simulatedMock) {
                    AlertDialog.Builder(this).setTitle(getString(R.string.machine_settings_schedule_mock_title))
                        .setMessage(String.format(Locale.CHINA,
                            getString(R.string.machine_settings_schedule_preview_mock),
                            name, getString(if (enabled.isChecked) R.string.machine_settings_preview_enabled
                                else R.string.setting_off), sh, sm, wh, wm))
                        .setPositiveButton(getString(R.string.machine_settings_done), null).show().also { visual.dialog(it); AppDialog.styleShown(it); dialogs += it }
                    return@setOnClickListener
                }
                transientScheduleBlockedBanner = null
                service?.changeSleepSchedule(baseline, target, allDays = index == null)?.let(::showScheduleBlockedBanner)
                render()
            }
        }
        dialog.show()
        visual.dialog(dialog, viewport)
        AppDialog.styleShown(dialog, styleCustomBody = false)
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        dialogs += dialog
    }
    private fun temperatureInput(parent: LinearLayout, hintText: String): EditText = EditText(this).apply {
        id = View.generateViewId()
        val fieldId = id
        HoyiUi.label(host, parent, hintText, TaskVisualTokens.SUPPORTING_SP, muted = true).apply {
            labelFor = fieldId
            setPadding(0, dp(8), 0, dp(8))
        }
        hint = hintText;contentDescription=hintText
        textSize = TaskVisualTokens.BODY_SP.toFloat()
        typeface = TaskTypography.face(this@MachineSettingsControls, 400)
        inputType = InputType.TYPE_CLASS_NUMBER
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = HoyiUi.shape(host, R.color.mobile_surface, 12, R.color.mobile_border)
        visual.input(this)
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
    }
    private fun compactTemperatureRows(parent:LinearLayout,inputs:List<EditText>,keys:List<String>,labels:List<Int>,ranges:List<Int>) {
        inputs.forEachIndexed {index,input->
            val inputIndex=parent.indexOfChild(input)
            val button=parent.getChildAt(inputIndex+1) as Button
            val label=parent.getChildAt(inputIndex-1) as TextView
            check(label.labelFor==input.id)
            parent.removeView(label);parent.removeView(input);parent.removeView(button)
            label.text=getString(if (documentMode) when (keys[index]) {
                "brew" -> R.string.settings_hig_brew_temp
                "steam" -> R.string.settings_hig_steam_temp
                else -> labels[index]
            } else labels[index])
            label.setPadding(0,0,0,0)
            visual.palette.apply(label,if(documentMode)TaskProductVisualStyle.Type(16, 550, 24) else TaskProductVisualStyle.body)
            val words=visual.palette.column()
            visual.palette.add(words,label)
            if (!documentMode) {
                visual.palette.add(words,visual.palette.text(getString(ranges[index]),TaskProductVisualStyle.auxiliary,secondary=true),8)
            } else {
                val range = visual.palette.text(getString(ranges[index]), TaskProductVisualStyle.auxiliary, secondary = true)
                range.visibility = View.GONE
                visual.palette.add(words, range, 2)
                input.setOnFocusChangeListener { _, focused -> range.visibility = if (focused) View.VISIBLE else View.GONE }
            }
            val quantity=visual.palette.row("product/settings/machine/${keys[index]}/quantity").apply {isBaselineAligned=true;gravity=Gravity.TOP}
            quantity.addView(input,LinearLayout.LayoutParams(dp(96),-2))
            quantity.addView(visual.palette.text("°C",TaskProductVisualStyle.auxiliary,"product/settings/machine/${keys[index]}/unit",true),
                LinearLayout.LayoutParams(-2,-2).apply {marginStart=dp(8)})
            button.tag="product/settings/machine/${keys[index]}/action"
            val rowEvidence=org.json.JSONObject();productLayoutEvidence.put(keys[index],rowEvidence)
            val row=SettingsTemperatureRow(this,visual.palette,words,quantity,input,button,rowEvidence)
                .apply {tag="product/settings/machine/${keys[index]}/row"}
            if (documentMode) row.bindDraftAction(
                getString(R.string.settings_category_apply),
                when (keys[index]) {
                    "brew" -> 75..105
                    "steam" -> 110..145
                    "compensation" -> 0..5
                    else -> 0..100
                })
            temperatureRows += row
            parent.addView(row,inputIndex-1,LinearLayout.LayoutParams(-1,-2).apply {topMargin=dp(8)})
        }
    }

    private fun prefill(input: EditText, readback: Int) {
        val current = input.text.toString()
        val suggestion = ReadbackPrefill.next(current, input.tag as? String, readback, input.hasFocus()) ?: return
        if (current != suggestion) input.setText(suggestion)
        input.tag = suggestion
    }
    private fun action(parent: LinearLayout, title: String, onClick: () -> Unit): Button =
        HoyiUi.button(host, parent, title, action = onClick).also {visual.action(it,outline=true)}
    private fun TextView.update(value: String) { if (text.toString() != value) text = value }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun text(parent:LinearLayout,value:String,size:Int,bold:Boolean=false):TextView =
        visual.palette.text(value,if(bold)TaskProductVisualStyle.section else if(size<=14)TaskProductVisualStyle.auxiliary else TaskProductVisualStyle.body,
            secondary=size<=14).also {visual.palette.add(parent,it,8)}
    private fun card(parent:LinearLayout,title:String)=visual.card(parent,title)
}
