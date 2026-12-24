package io.openhoyi.mobile

import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.TransportKind
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.session.CupResetTracker
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ScaleSelectionPolicy
import io.openhoyi.session.SleepNowTracker

internal object DeviceHubChrome {
    fun surfaceCard(style: TaskProductVisualStyle, tag: String, photo: Boolean): LinearLayout =
        style.column(tag).apply {
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
            keepOwnBackdropTreatment()
            applySurface(this, style, photo)
        }

    fun applySurface(card: View, style: TaskProductVisualStyle, photo: Boolean) {
        card.background = style.shape(
            if (photo) wallpaperTint(style.surface, 108) else style.surface,
            outline = true,
            radius = 16,
        )
    }

    fun subPanel(style: TaskProductVisualStyle, tag: String? = null, photo: Boolean = false): LinearLayout =
        style.column(tag).apply {
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            keepOwnBackdropTreatment()
            applySubPanelSurface(this, style, photo)
        }

    fun applySubPanelSurface(panel: View, style: TaskProductVisualStyle, photo: Boolean) {
        panel.background = style.shape(
            if (photo) Color.TRANSPARENT else if (style.studio) style.page else style.surface,
            outline = true,
            radius = 12,
        )
    }

    fun banner(
        context: Context,
        style: TaskProductVisualStyle,
        warning: ExtractionHistoryVisualStyle,
        tag: String,
        isWarning: Boolean,
    ): TextView = style.text("", TaskProductVisualStyle.auxiliary, tag).apply {
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        keepOwnBackdropTreatment()
        styleBanner(this, style, warning, isWarning)
    }

    fun styleBanner(
        view: TextView,
        style: TaskProductVisualStyle,
        warning: ExtractionHistoryVisualStyle,
        isWarning: Boolean,
    ) {
        if (isWarning) {
            view.setTextColor(warning.warningInk)
            view.background = GradientDrawable().apply {
                setColor(warning.warningSurface)
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
            }
        } else {
            view.setTextColor(style.ink)
            view.background = style.shape(style.selected, outline = true, radius = 12)
        }
    }

    enum class PillTone { LIVE, WARN, NEUTRAL, DANGER }

    fun pill(style: TaskProductVisualStyle, tag: String? = null): TextView =
        style.text("", TaskProductVisualStyle.Type(12, 550, 16), tag).apply {
            fontFeatureSettings = "tnum"
            setPadding(style.dp(9), style.dp(3), style.dp(9), style.dp(3))
            gravity = Gravity.CENTER_VERTICAL
        }

    fun stylePill(
        view: TextView,
        style: TaskProductVisualStyle,
        warning: ExtractionHistoryVisualStyle,
        tone: PillTone,
    ) {
        val dark = view.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        when (tone) {
            PillTone.LIVE -> {
                val fg = ScaleStudioChrome.toneColor(style, ScaleStatusTone.LIVE)
                view.setTextColor(fg)
                view.background = GradientDrawable().apply {
                    cornerRadius = style.dp(999).toFloat()
                    setColor(wallpaperTint(fg, if (dark) 44 else 24))
                }
            }
            PillTone.WARN -> {
                view.setTextColor(warning.warningInk)
                view.background = GradientDrawable().apply {
                    cornerRadius = style.dp(999).toFloat()
                    setColor(warning.warningSurface)
                    setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
                }
            }
            PillTone.DANGER -> {
                val fg = view.context.getColor(R.color.mobile_danger)
                view.setTextColor(fg)
                view.background = GradientDrawable().apply {
                    cornerRadius = style.dp(999).toFloat()
                    setColor(wallpaperTint(fg, if (dark) 44 else 24))
                }
            }
            PillTone.NEUTRAL -> {
                view.setTextColor(style.muted)
                view.background = style.shape(style.selected, outline = true, radius = 999)
            }
        }
    }

    fun kvRow(
        visual: SettingsVisualStyle,
        label: String,
        desc: String?,
        trailing: View,
        tag: String,
    ): View {
        val style = visual.palette
        val left = style.column().apply {
            addView(style.text(label, TaskProductVisualStyle.body), LinearLayout.LayoutParams(-1, -2))
            if (!desc.isNullOrBlank()) {
                style.add(this, style.text(desc, TaskProductVisualStyle.auxiliary, secondary = true), 2)
            }
        }
        return visual.pair(left, trailing, tag, gapDp = 12).apply {
            setPadding(0, style.dp(4), 0, style.dp(4))
        }
    }

    fun updateText(view: TextView, next: String) {
        if (view.text.toString() != next) view.text = next
    }
}

/** Tier 1 · Coffee Machine Detail Pane (status, auto-reconnect switch, bidirectional Settings shortcut, hardware info & cup reset). */
internal class CoffeeDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
    initialShowReadback: Boolean,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val app = host.application as MobileApplication
    private val presentation = MachineSettingsPresentation(host)

    var showRawReadback: Boolean = initialShowReadback
        private set

    private val brewLockBanner: TextView
    private val statusCard: LinearLayout
    private val statusPill: TextView
    private val firmwareBadge: TextView
    private val subtitleText: TextView
    private val changeBtn: Button
    private val primaryConnBtn: Button
    private val autoReconnectSwitch: HoyiSwitch
    private var updatingAutoSwitch = false

    private val paramsCard: LinearLayout
    private val paramsDesc: TextView

    private val hwCard: LinearLayout
    private val readbackToggleBtn: Button
    private val rawReadbackText: TextView
    private val firmwareValue: TextView
    private val alarmPill: TextView
    private val cupCountDesc: TextView
    private val cupResetStatus: TextView
    private val cupResetBtn: Button
    private val recoveryCard: MachineRecoveryCard
    private val cupBlockedBanner: TextView
    private val autoBox: LinearLayout
    private val hwList: LinearLayout
    private var transientCupBlocked: String? = null

    init {
        brewLockBanner = DeviceHubChrome.banner(host, style, warning, "device-hub/coffee/brew-lock", isWarning = true).apply {
            text = host.getString(R.string.device_hub_extraction_ble_lock)
            visibility = View.GONE
        }
        style.add(parent, brewLockBanner)

        statusCard = DeviceHubChrome.surfaceCard(style, "device-hub/coffee/status-card", photo = false)
        style.add(parent, statusCard, 0)

        val titleWrap = SettingsWrappingActions(host, style.dp(8)).apply { centerRows = true }
        titleWrap.addView(style.text(host.getString(R.string.home_coffee), TaskProductVisualStyle.section))
        statusPill = DeviceHubChrome.pill(style, "device-hub/coffee/status-pill").also(titleWrap::addView)
        firmwareBadge = DeviceHubChrome.pill(style, "device-hub/coffee/firmware-badge").also(titleWrap::addView)

        subtitleText = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/coffee/subtitle", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        val headLeft = style.column().apply {
            addView(titleWrap, LinearLayout.LayoutParams(-1, -2))
            style.add(this, subtitleText, 4)
        }

        val headActions = SettingsWrappingActions(host, style.dp(8))
        changeBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/coffee/change"
            text = host.getString(R.string.device_hub_coffee_change)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { host.openBleScanDialog(DeviceRole.COFFEE) }
        }
        primaryConnBtn = style.button(Button(host), primary = true).apply {
            tag = "device-hub/coffee/connect-toggle"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { onPrimaryConnectionClick() }
        }
        headActions.addView(changeBtn)
        headActions.addView(primaryConnBtn)
        statusCard.addView(visual.pair(headLeft, headActions, "device-hub/coffee/head", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        autoBox = DeviceHubChrome.subPanel(style, "device-hub/coffee/auto-panel")
        autoReconnectSwitch = HoyiSwitch(host).apply {
            tag = "device-hub/coffee/auto-reconnect"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = host.getString(R.string.device_hub_coffee_auto_title)
            isChecked = app.autoConnect.enabled(DeviceRole.COFFEE)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingAutoSwitch) {
                    app.autoConnect.setEnabled(DeviceRole.COFFEE, checked)
                    host.refreshAll()
                }
            }
        }
        autoBox.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_coffee_auto_title),
                host.getString(R.string.device_hub_coffee_auto_desc),
                autoReconnectSwitch,
                "device-hub/coffee/auto-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.add(statusCard, autoBox, 12)

        // Bidirectional shortcut card -> Settings first-level Machine Parameters (zero duplicate controls!)
        paramsCard = DeviceHubChrome.surfaceCard(style, "device-hub/coffee/params-card", photo = false)
        style.add(parent, paramsCard, 12)
        val paramsLeft = style.column()
        style.add(paramsLeft, style.text(host.getString(R.string.device_hub_coffee_params_title), TaskProductVisualStyle.action))
        paramsDesc = style.text(
            host.getString(R.string.device_hub_coffee_params_desc_empty),
            TaskProductVisualStyle.auxiliary,
            "device-hub/coffee/params-desc",
            secondary = true,
        ).apply { fontFeatureSettings = "tnum" }
        style.add(paramsLeft, paramsDesc, 2)
        val openParamsBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/coffee/open-machine-settings"
            text = host.getString(R.string.device_hub_coffee_params_action)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 16, gapDp = 4)
            setOnClickListener { host.openSettingsMachineSection() }
        }
        paramsCard.addView(visual.pair(paramsLeft, openParamsBtn, "device-hub/coffee/params-row", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        // Hardware Info & Maintenance Card (migrated from Settings bottom Maintenance!)
        hwCard = DeviceHubChrome.surfaceCard(style, "device-hub/coffee/hw-card", photo = false)
        style.add(parent, hwCard, 12)
        val hwHeadLeft = style.column()
        style.add(hwHeadLeft, style.text(host.getString(R.string.device_hub_coffee_hw_title), TaskProductVisualStyle.action))
        style.add(hwHeadLeft, style.text(host.getString(R.string.device_hub_coffee_hw_subtitle), TaskProductVisualStyle.auxiliary, secondary = true), 2)
        readbackToggleBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/coffee/readback-toggle"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                showRawReadback = !showRawReadback
                if (showRawReadback && !BuildConfig.MOCK_MODE) {
                    host.currentService?.requestMachineSettingsReadback(includeMissingSchedule = true, force = true)
                }
                render(host.currentService)
            }
        }
        hwCard.addView(visual.pair(hwHeadLeft, readbackToggleBtn, "device-hub/coffee/hw-head", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        rawReadbackText = DeviceHubChrome.banner(host, style, warning, "device-hub/coffee/raw-readback", isWarning = false).apply {
            fontFeatureSettings = "tnum"
            visibility = View.GONE
        }
        style.add(hwCard, rawReadbackText, 10)

        recoveryCard = MachineRecoveryCard(
            context = host,
            style = style,
            onConnect = { host.openBleScanDialog(DeviceRole.COFFEE) },
            onRefreshReadback = { host.currentService?.requestMachineSettingsReadback(includeMissingSchedule = true, force = true) },
            onAcknowledge = { showRecoveryConfirmDialog() },
            onOpenMaintenance = { host.openSettingsMachineSection() },
        )
        style.add(hwCard, recoveryCard, 8)

        cupBlockedBanner = DeviceHubChrome.banner(host, style, warning, "device-hub/coffee/cup-blocked", isWarning = true).apply {
            visibility = View.GONE
        }
        style.add(hwCard, cupBlockedBanner, 8)

        hwList = DeviceHubChrome.subPanel(style, "device-hub/coffee/hw-list")
        firmwareValue = DeviceHubChrome.pill(style, "device-hub/coffee/firmware-value")
        hwList.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_coffee_firmware_label),
                host.getString(R.string.device_hub_coffee_firmware_desc),
                firmwareValue,
                "device-hub/coffee/firmware-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(hwList, 6, 6)

        alarmPill = DeviceHubChrome.pill(style, "device-hub/coffee/alarm-value")
        hwList.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_coffee_alarm_label),
                host.getString(R.string.device_hub_coffee_alarm_desc),
                alarmPill,
                "device-hub/coffee/alarm-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(hwList, 6, 6)

        val cupsLeft = style.column()
        style.add(cupsLeft, style.text(host.getString(R.string.device_hub_coffee_cups_label), TaskProductVisualStyle.body))
        cupCountDesc = style.text(
            host.getString(R.string.device_hub_coffee_cups_desc),
            TaskProductVisualStyle.auxiliary,
            "product/settings/machine/cup-count",
            secondary = true,
        ).apply { fontFeatureSettings = "tnum" }
        style.add(cupsLeft, cupCountDesc, 2)
        cupResetStatus = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/coffee/cup-reset-status", secondary = true).apply {
            visibility = View.GONE
        }
        style.add(cupsLeft, cupResetStatus, 2)
        cupResetBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/coffee/cup-reset"
            text = host.getString(R.string.machine_settings_cups_reset)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setTextColor(host.getColor(R.color.mobile_danger))
            setOnClickListener { confirmCupReset() }
        }
        hwList.addView(visual.pair(cupsLeft, cupResetBtn, "device-hub/coffee/cups-row", gapDp = 12), LinearLayout.LayoutParams(-1, -2))
        style.add(hwCard, hwList, 10)
    }

    fun setPhotoMode(photo: Boolean) {
        listOf(statusCard, paramsCard, hwCard).forEach { DeviceHubChrome.applySurface(it, style, photo) }
        listOf(autoBox, hwList).forEach { DeviceHubChrome.applySubPanelSurface(it, style, photo) }
    }

    fun render(service: MobileService?) {
        val snapshot = service?.snapshot
        val state = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        val ready = state == DeviceState.READY
        val extractionActive = host.isExtractionActive(service)
        val allowed = host.bleActionsAllowed(service)

        brewLockBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE
        (statusCard.layoutParams as? LinearLayout.LayoutParams)?.topMargin = style.dp(if (extractionActive) 10 else 0)

        DeviceHubChrome.updateText(statusPill, DeviceStatusText.coffeeLabel(host, state, snapshot?.coffeeFailure))
        DeviceHubChrome.stylePill(
            statusPill,
            style,
            warning,
            when {
                ready -> DeviceHubChrome.PillTone.LIVE
                state == DeviceState.FAILED || state == DeviceState.UNSUPPORTED -> DeviceHubChrome.PillTone.DANGER
                TaskShellDeviceStatus.connecting(state) -> DeviceHubChrome.PillTone.WARN
                else -> DeviceHubChrome.PillTone.NEUTRAL
            },
        )

        val fw = service?.coffeeFirmware
        val fwShort = fw?.let { "v${it.major}.${it.minor}.${it.patch}" } ?: "—"
        DeviceHubChrome.updateText(firmwareBadge, host.getString(R.string.device_hub_coffee_firmware_badge, fwShort))
        DeviceHubChrome.stylePill(firmwareBadge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)

        val prefs = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val rememberedMac = if (BuildConfig.MOCK_MODE) "MOCK" else prefs.getString("coffee", null) ?: "—"
        val reported = snapshot?.settings
        val brewT = reported?.brewTemperatureC ?: (snapshot?.coffee as? io.openhoyi.protocol.IdleTelemetry)?.brewTemperatureHundredthsC?.div(100)
        val steamT = reported?.steamTemperatureC ?: (snapshot?.coffee as? io.openhoyi.protocol.IdleTelemetry)?.steamTemperatureHundredthsC?.div(100)
        val subParts = buildList {
            add(host.getString(R.string.device_hub_coffee_mac_meta, rememberedMac))
            if (brewT != null && steamT != null) {
                add(host.getString(R.string.device_hub_coffee_temp_meta, brewT, steamT))
            }
        }.joinToString(" · ")
        DeviceHubChrome.updateText(subtitleText, subParts)

        changeBtn.isEnabled = allowed
        val actionKind = CoffeeConnectionGuidance.actionKind(
            state = state,
            failure = snapshot?.coffeeFailure,
            hasRememberedCoffee = host.hasRememberedCoffee(),
        )
        val connLabel = if (ready) {
            host.getString(R.string.home_coffee_disconnect)
        } else {
            host.getString(
                when (actionKind) {
                    CoffeeConnectionGuidance.CoffeeActionKind.CONNECTING -> R.string.task_shell_action_connecting
                    CoffeeConnectionGuidance.CoffeeActionKind.CONNECT -> R.string.coffee_guide_connect_coffee
                    CoffeeConnectionGuidance.CoffeeActionKind.REENTER_PASSWORD -> R.string.coffee_guide_password_reenter
                    CoffeeConnectionGuidance.CoffeeActionKind.RETRY -> R.string.coffee_connection_retry
                },
            )
        }
        DeviceHubChrome.updateText(primaryConnBtn, connLabel)
        primaryConnBtn.isEnabled = allowed && (ready || actionKind != CoffeeConnectionGuidance.CoffeeActionKind.CONNECTING)

        updatingAutoSwitch = true
        val autoOn = app.autoConnect.enabled(DeviceRole.COFFEE)
        if (autoReconnectSwitch.isChecked != autoOn) autoReconnectSwitch.isChecked = autoOn
        autoReconnectSwitch.isEnabled = !BuildConfig.MANUAL_REAL_BLE_EXISTING_ID
        updatingAutoSwitch = false

        // Bidirectional shortcut summary
        val paramsSummary = if (reported != null) {
            host.getString(
                R.string.device_hub_coffee_params_desc,
                "${reported.brewTemperatureC}°C",
                "${reported.steamTemperatureC}°C",
                presentation.standbyDelay(reported.standbyMinutes),
            )
        } else {
            host.getString(R.string.device_hub_coffee_params_desc_empty)
        }
        DeviceHubChrome.updateText(paramsDesc, paramsSummary)

        // Hardware Info & Maintenance
        DeviceHubChrome.updateText(
            readbackToggleBtn,
            host.getString(if (showRawReadback) R.string.device_hub_coffee_readback_hide else R.string.device_hub_coffee_readback_show),
        )
        if (showRawReadback) {
            DeviceHubChrome.updateText(rawReadbackText, presentation.settings(reported))
            rawReadbackText.visibility = View.VISIBLE
        } else {
            rawReadbackText.visibility = View.GONE
        }

        val fwDescribe = FirmwarePresentation(host).describe(fw, state, BuildConfig.MOCK_MODE, snapshot?.coffeeFailure)
        DeviceHubChrome.updateText(firmwareValue, if (fw != null) fwShort else fwDescribe)
        DeviceHubChrome.stylePill(firmwareValue, style, warning, DeviceHubChrome.PillTone.NEUTRAL)

        val alarmText = MachineAlarms(host).describe(snapshot?.alarmBits, snapshot?.alarmAt, SystemClock.elapsedRealtime())
        val hasAlarm = (snapshot?.alarmBits ?: 0) != 0
        DeviceHubChrome.updateText(alarmPill, alarmText)
        DeviceHubChrome.stylePill(
            alarmPill,
            style,
            warning,
            when {
                hasAlarm -> DeviceHubChrome.PillTone.DANGER
                ready -> DeviceHubChrome.PillTone.LIVE
                else -> DeviceHubChrome.PillTone.NEUTRAL
            },
        )

        val simulatedMock = BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true
        val cupCountFresh = ready && service?.machineSettingsFresh == true
        val cupsText = reported?.cupCount?.takeIf { cupCountFresh }?.let {
            host.resources.getQuantityString(R.plurals.settings_maintenance_cup_count, it, it)
        } ?: host.getString(R.string.settings_maintenance_no_cup_count)
        DeviceHubChrome.updateText(cupCountDesc, "$cupsText · ${host.getString(R.string.device_hub_coffee_cups_desc)}")

        val cupFeedback = SettingsOperationFeedback.cups(service?.cupResetState)
        if (cupFeedback != null) {
            DeviceHubChrome.updateText(
                cupResetStatus,
                host.getString(R.string.machine_settings_cup_status_prefix) + host.getString(cupFeedback),
            )
            cupResetStatus.visibility = View.VISIBLE
        } else {
            cupResetStatus.visibility = View.GONE
        }

        val now = SystemClock.elapsedRealtime()
        val idle = snapshot?.coffee as? io.openhoyi.protocol.IdleTelemetry
        val editable = snapshot != null && MachineSettingsEditGate.allowed(service, snapshot, now)
        val strictEditable = editable && service?.machineSettingQueueActive != true
        cupResetBtn.isEnabled = !simulatedMock && strictEditable &&
            reported?.cupCount?.let { it > 0 && it == idle?.cupCount } == true &&
            service?.cupResetState != CupResetTracker.State.UNKNOWN &&
            service?.sleepNowState !in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP)

        val recoveryGuide = if (simulatedMock) null else service?.machineRecoveryGuide()
        recoveryCard.present(recoveryGuide, presentation)
        val blockedMsg = transientCupBlocked?.takeIf { recoveryGuide == null }.orEmpty()
        cupBlockedBanner.visibility = if (blockedMsg.isEmpty()) View.GONE else View.VISIBLE
        if (blockedMsg.isNotEmpty()) DeviceHubChrome.updateText(cupBlockedBanner, blockedMsg)
    }

    private fun onPrimaryConnectionClick() {
        val service = host.currentService
        val snapshot = service?.snapshot
        val state = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        if (!host.bleActionsAllowed(service)) {
            Toast.makeText(host, R.string.scale_active_guard, Toast.LENGTH_SHORT).show()
            return
        }
        if (state == DeviceState.READY) {
            service?.disconnect(DeviceRole.COFFEE)
            host.refreshAll()
            return
        }
        val kind = CoffeeConnectionGuidance.actionKind(
            state = state,
            failure = snapshot?.coffeeFailure,
            hasRememberedCoffee = host.hasRememberedCoffee(),
        )
        when (kind) {
            CoffeeConnectionGuidance.CoffeeActionKind.CONNECT -> host.openBleScanDialog(DeviceRole.COFFEE)
            CoffeeConnectionGuidance.CoffeeActionKind.REENTER_PASSWORD -> {
                val targetAddress = service?.lastAttemptedCoffeeAddress
                    ?: host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
                        .getString("coffee", null)?.takeIf(BluetoothAdapter::checkBluetoothAddress)
                if (targetAddress != null) host.openBlePasswordDialog(targetAddress)
                else host.openBleScanDialog(DeviceRole.COFFEE)
            }
            else -> host.reconnectRememberedCoffee()
        }
    }

    private fun confirmCupReset() {
        val service = host.currentService
        val simulatedMock = BuildConfig.MOCK_MODE && service?.isFirmwareVmActive != true
        if (simulatedMock) {
            Toast.makeText(host, host.getString(R.string.machine_settings_mock_cup_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        val expected = service?.snapshot?.settings?.cupCount ?: return
        val input = EditText(host).apply {
            hint = host.getString(R.string.machine_settings_cup_input_hint, expected.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
            visual.input(this)
        }
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(4))
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val firstDialog = AlertDialog.Builder(host)
            .setTitle(R.string.machine_settings_cup_check_title)
            .setMessage(R.string.machine_settings_cup_check_message)
            .setView(box)
            .setPositiveButton(R.string.machine_settings_next, null)
            .setNegativeButton(R.string.machine_settings_cancel, null)
            .create()
        firstDialog.setOnShowListener {
            firstDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().toIntOrNull() != expected) {
                    input.error = host.getString(R.string.machine_settings_cup_input_error, expected.toString())
                    return@setOnClickListener
                }
                firstDialog.dismiss()
                val secondDialog = AlertDialog.Builder(host)
                    .setTitle(R.string.machine_settings_cup_confirm_title)
                    .setMessage(host.getString(R.string.machine_settings_cup_confirm_message, expected.toString()))
                    .setPositiveButton(R.string.machine_settings_cup_send) { _, _ ->
                        transientCupBlocked = null
                        val blocked = host.currentService?.resetCupCount(expected)
                        if (blocked != null) transientCupBlocked = blocked
                        host.refreshAll()
                    }
                    .setNegativeButton(R.string.machine_settings_cancel, null)
                    .create()
                host.trackDialog(AppDialog.show(secondDialog))
            }
        }
        host.trackDialog(AppDialog.show(firstDialog))
    }

    private fun showRecoveryConfirmDialog() {
        val service = host.currentService ?: return
        val kind = if (service.manualSafetyMessage == null) service.machineWriteRecoveryKind else null
        val titleRes = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.CUP_RESET -> R.string.home_recovery_cups_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> R.string.home_recovery_setting_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> R.string.home_recovery_schedule_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_NOW -> R.string.home_recovery_sleep_title
            io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT -> R.string.home_recovery_preheat_title
            else -> R.string.home_recovery_shot_title
        }
        val msgRes = when (kind) {
            io.openhoyi.session.MachineWriteRecoveryState.Kind.CUP_RESET -> R.string.home_recovery_cups_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING -> R.string.home_recovery_setting_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> R.string.home_recovery_schedule_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.SLEEP_NOW -> R.string.home_recovery_sleep_message
            io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT -> R.string.home_recovery_preheat_message
            else -> R.string.home_recovery_shot_message
        }
        val dialog = AlertDialog.Builder(host)
            .setTitle(titleRes)
            .setMessage(msgRes)
            .setPositiveButton(R.string.home_recovery_clear) { _, _ ->
                service.acknowledgeManualSafety()
                host.refreshAll()
            }
            .setNegativeButton(R.string.machine_settings_cancel, null)
            .create()
        host.trackDialog(AppDialog.show(dialog))
    }
}

/** Tier 1 · Scale Detail Pane (status, battery, 7 capability chips, auto-reconnect switch, precision, scale tool). */
internal class ScaleDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val app = host.application as MobileApplication

    private val brewLockBanner: TextView
    private val statusCard: LinearLayout
    private val statusPill: TextView
    private val subtitleText: TextView
    private val changeBtn: Button
    private val primaryConnBtn: Button
    private val nonGramWarn: TextView
    private val chipsHost: LinearLayout
    private var renderedCapKey = ""

    private val prefsCard: LinearLayout
    private val prefsList: LinearLayout
    private val autoReconnectSwitch: HoyiSwitch
    private val precisionSwitch: HoyiSwitch
    private var updatingAutoSwitch = false
    private var updatingPrecision = false

    init {
        brewLockBanner = DeviceHubChrome.banner(host, style, warning, "device-hub/scale/brew-lock", isWarning = true).apply {
            text = host.getString(R.string.device_hub_extraction_ble_lock)
            visibility = View.GONE
        }
        style.add(parent, brewLockBanner)

        statusCard = DeviceHubChrome.surfaceCard(style, "device-hub/scale/status-card", photo = false)
        style.add(parent, statusCard, 0)

        val titleWrap = SettingsWrappingActions(host, style.dp(8)).apply { centerRows = true }
        titleWrap.addView(style.text(host.getString(R.string.scale_title), TaskProductVisualStyle.section))
        statusPill = DeviceHubChrome.pill(style, "device-hub/scale/status-pill").also(titleWrap::addView)

        subtitleText = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/scale/subtitle", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        val headLeft = style.column().apply {
            addView(titleWrap, LinearLayout.LayoutParams(-1, -2))
            style.add(this, subtitleText, 4)
        }
        val headActions = SettingsWrappingActions(host, style.dp(8))
        changeBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/scale/change"
            text = host.getString(R.string.device_hub_scale_change)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { host.openBleScanDialog(DeviceRole.BOOKOO) }
        }
        primaryConnBtn = style.button(Button(host), primary = true).apply {
            tag = "device-hub/scale/connect-toggle"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { onPrimaryClick() }
        }
        headActions.addView(changeBtn)
        headActions.addView(primaryConnBtn)
        statusCard.addView(visual.pair(headLeft, headActions, "device-hub/scale/head", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        nonGramWarn = DeviceHubChrome.banner(host, style, warning, "device-hub/scale/non-gram", isWarning = true).apply {
            text = host.getString(R.string.device_state_scale_non_gram)
            visibility = View.GONE
        }
        style.add(statusCard, nonGramWarn, 10)

        chipsHost = style.column("device-hub/scale/capabilities-chips")
        style.add(statusCard, chipsHost, 10)

        prefsCard = DeviceHubChrome.surfaceCard(style, "device-hub/scale/prefs-card", photo = false)
        style.add(parent, prefsCard, 12)

        val prefsHeadLeft = style.column()
        style.add(prefsHeadLeft, style.text(host.getString(R.string.device_hub_scale_prefs_title), TaskProductVisualStyle.action))
        style.add(prefsHeadLeft, style.text(host.getString(R.string.device_hub_scale_prefs_subtitle), TaskProductVisualStyle.auxiliary, secondary = true), 2)
        val openToolBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/scale/open-tool"
            text = host.getString(R.string.device_hub_scale_open_tool)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 16, gapDp = 4)
            setOnClickListener { host.openScaleTool() }
        }
        prefsCard.addView(visual.pair(prefsHeadLeft, openToolBtn, "device-hub/scale/prefs-head", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        prefsList = DeviceHubChrome.subPanel(style, "device-hub/scale/prefs-list")
        autoReconnectSwitch = HoyiSwitch(host).apply {
            tag = "device-hub/scale/auto-reconnect"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = host.getString(R.string.device_hub_scale_auto_title)
            isChecked = app.autoConnect.enabled(DeviceRole.BOOKOO)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingAutoSwitch) {
                    app.autoConnect.setEnabled(DeviceRole.BOOKOO, checked)
                    host.refreshAll()
                }
            }
        }
        prefsList.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_scale_auto_title),
                host.getString(R.string.device_hub_scale_auto_desc),
                autoReconnectSwitch,
                "device-hub/scale/auto-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(prefsList, 6, 6)

        val scaleToolPrefs = host.getSharedPreferences("scale_tool", Context.MODE_PRIVATE)
        precisionSwitch = HoyiSwitch(host).apply {
            tag = "product/settings/scale/precision"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = host.getString(R.string.scale_precision_short)
            isChecked = scaleToolPrefs.getBoolean("one_decimal", false)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingPrecision) {
                    scaleToolPrefs.edit().putBoolean("one_decimal", checked).apply()
                }
            }
        }
        prefsList.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.scale_precision_short),
                host.getString(R.string.scale_precision_off_hint),
                precisionSwitch,
                "device-hub/scale/precision-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.add(prefsCard, prefsList, 10)
    }

    fun setPhotoMode(photo: Boolean) {
        listOf(statusCard, prefsCard).forEach { DeviceHubChrome.applySurface(it, style, photo) }
        DeviceHubChrome.applySubPanelSurface(prefsList, style, photo)
    }

    fun render(service: MobileService?) {
        val snapshot = service?.snapshot
        val state = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val ready = state == DeviceState.READY
        val extractionActive = host.isExtractionActive(service)
        val allowed = host.bleActionsAllowed(service)

        brewLockBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE
        (statusCard.layoutParams as? LinearLayout.LayoutParams)?.topMargin = style.dp(if (extractionActive) 10 else 0)

        val battery = if (ready) service?.settingsScaleBatteryAt(MobileMonotonicClock.elapsedRealtime()) else null
        val lowBattery = battery != null && battery in 0..DeviceHubSummaryCalculator.LOW_BATTERY_THRESHOLD_PERCENT
        val label = DeviceStatusText.scaleLabel(host, state, snapshot?.scaleNonGramUnit)
        val pillLabel = if (ready && battery != null) "$label · $battery%" else label
        DeviceHubChrome.updateText(statusPill, pillLabel)
        DeviceHubChrome.stylePill(
            statusPill,
            style,
            warning,
            when {
                ready && lowBattery -> DeviceHubChrome.PillTone.DANGER
                ready -> DeviceHubChrome.PillTone.LIVE
                TaskShellDeviceStatus.connecting(state) -> DeviceHubChrome.PillTone.WARN
                else -> DeviceHubChrome.PillTone.NEUTRAL
            },
        )

        val devicePrefs = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val protoId = devicePrefs.getString("scaleProtocol", null)
        val protoName = DeviceHubRouting.scaleProtocolDisplayName(protoId) ?: "—"
        val mac = if (BuildConfig.MOCK_MODE) "MOCK" else devicePrefs.getString("scale", null) ?: "—"
        val evidenceText = when (snapshot?.scaleObservation?.evidence) {
            ScaleEvidence.VERIFIED_TRANSPORT -> host.getString(R.string.scale_capability_yes)
            ScaleEvidence.DOCUMENTED_TRANSPORT -> host.getString(R.string.scale_capability_documented)
            ScaleEvidence.LIVE_READ_ONLY -> host.getString(R.string.scale_capability_read_only)
            ScaleEvidence.OFFLINE_CANDIDATE, null -> null
        }
        val protoSummary = listOfNotNull(
            host.getString(R.string.device_hub_scale_protocol_meta, protoName),
            evidenceText,
            "MAC $mac",
        ).joinToString(" · ")
        DeviceHubChrome.updateText(subtitleText, protoSummary)

        changeBtn.isEnabled = allowed
        DeviceHubChrome.updateText(
            primaryConnBtn,
            host.getString(if (ready) R.string.home_scale_disconnect else R.string.home_connect),
        )
        primaryConnBtn.isEnabled = allowed && (ready || !TaskShellDeviceStatus.connecting(state))

        val realScale = !BuildConfig.MOCK_MODE || service?.isFirmwareVmActive == true
        nonGramWarn.visibility = if (realScale && snapshot?.scaleNonGramUnit != null) View.VISIBLE else View.GONE

        val caps: ScaleCapabilities? = snapshot?.scaleCapabilities?.takeIf { ready && realScale }
            ?: protoId?.let(ScaleSelectionPolicy::adapter)?.capabilities
        val capKey = "$caps|${snapshot?.scaleObservation?.evidence}|$ready"
        if (capKey != renderedCapKey) {
            renderedCapKey = capKey
            chipsHost.removeAllViews()
            val sevenTags = listOf(
                ScaleCapabilityTag(R.string.device_hub_scale_cap_weight, supported = caps?.weight == true),
                ScaleCapabilityTag(R.string.device_hub_scale_cap_tare, supported = caps?.tare == true),
                ScaleCapabilityTag(R.string.device_hub_scale_cap_auto_tare, supported = caps?.automaticTare == true),
                ScaleCapabilityTag(R.string.device_hub_scale_cap_target_stop, supported = caps?.supportsTargetWeight == true),
                ScaleCapabilityTag(R.string.device_hub_scale_cap_flow, supported = caps?.deviceFlow == true),
                ScaleCapabilityTag(R.string.device_hub_scale_cap_battery, supported = caps?.battery == true),
                ScaleCapabilityTag(
                    if (caps?.deviceTimer == true) R.string.device_hub_scale_cap_timer_hw else R.string.device_hub_scale_cap_timer_local,
                    supported = caps?.deviceTimer == true,
                ),
            )
            chipsHost.addView(
                ScaleCapabilityPresentation.buildChipStrip(host, style, sevenTags, "device-hub/scale/seven-chips"),
                LinearLayout.LayoutParams(-1, -2),
            )
        }

        updatingAutoSwitch = true
        val autoOn = app.autoConnect.enabled(DeviceRole.BOOKOO)
        if (autoReconnectSwitch.isChecked != autoOn) autoReconnectSwitch.isChecked = autoOn
        autoReconnectSwitch.isEnabled = !BuildConfig.MANUAL_REAL_BLE_EXISTING_ID
        updatingAutoSwitch = false

        val scaleToolPrefs = host.getSharedPreferences("scale_tool", Context.MODE_PRIVATE)
        updatingPrecision = true
        val oneDecimal = scaleToolPrefs.getBoolean("one_decimal", false)
        if (precisionSwitch.isChecked != oneDecimal) precisionSwitch.isChecked = oneDecimal
        updatingPrecision = false
    }

    private fun onPrimaryClick() {
        val service = host.currentService
        val state = service?.snapshot?.scaleState ?: DeviceState.DISCONNECTED
        if (!host.bleActionsAllowed(service)) {
            Toast.makeText(host, R.string.scale_active_guard, Toast.LENGTH_SHORT).show()
            return
        }
        if (state == DeviceState.READY) {
            if (service?.disconnect(DeviceRole.BOOKOO) == true) {
                Toast.makeText(host, R.string.scale_manual_disconnect_pause_toast, Toast.LENGTH_SHORT).show()
            }
            host.refreshAll()
        } else {
            host.openBleScanDialog(DeviceRole.BOOKOO)
        }
    }
}

/** Tier 2 · Label Printer Detail Pane (Supvan T50 Pro — calm "Bound · Standby", 45s idle release, extraction lock). */
internal class LabelPrinterDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val app = host.application as MobileApplication
    private val manager = app.labelPrinters

    private val infoBanner: TextView
    private val statusCard: LinearLayout
    private val titleText: TextView
    private val statusPill: TextView
    private val mediaText: TextView
    private val errorLine: TextView
    private val primaryBtn: Button
    private val rebindBtn: Button
    private val unbindBtn: Button

    private val configCard: LinearLayout
    private val configPanel: LinearLayout
    private val densityWrap: SettingsWrappingActions
    private val selfTestBtn: Button

    private var latestSnap: LabelPrinterSnapshot = manager.snapshot
    private var unobserve: (() -> Unit)? = null

    init {
        infoBanner = DeviceHubChrome.banner(host, style, warning, "device-hub/label/banner", isWarning = false)
        style.add(parent, infoBanner)

        statusCard = DeviceHubChrome.surfaceCard(style, "device-hub/label/status-card", photo = false)
        style.add(parent, statusCard, 10)

        val titleWrap = SettingsWrappingActions(host, style.dp(8)).apply { centerRows = true }
        titleText = style.text(host.getString(R.string.label_printer_settings_section), TaskProductVisualStyle.section, "device-hub/label/title")
        statusPill = DeviceHubChrome.pill(style, "device-hub/label/status-pill")
        titleWrap.addView(titleText)
        titleWrap.addView(statusPill)

        mediaText = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/label/media", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        val headLeft = style.column().apply {
            addView(titleWrap, LinearLayout.LayoutParams(-1, -2))
            style.add(this, mediaText, 4)
        }

        val actions = SettingsWrappingActions(host, style.dp(8))
        primaryBtn = style.button(Button(host), primary = true).apply {
            tag = "device-hub/label/primary"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { onPrimaryClick() }
        }
        rebindBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/label/rebind"
            text = host.getString(R.string.device_hub_label_rebind)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { openPicker() }
        }
        unbindBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/label/unbind"
            text = host.getString(R.string.label_print_action_unbind)
            setTextColor(host.getColor(R.color.mobile_danger))
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                if (host.isExtractionActive(host.currentService) || manager.isExtractionActive()) return@setOnClickListener
                manager.unbindPrinter()
                host.refreshAll()
            }
        }
        actions.addView(primaryBtn)
        actions.addView(rebindBtn)
        actions.addView(unbindBtn)
        statusCard.addView(visual.pair(headLeft, actions, "device-hub/label/head", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        errorLine = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/label/error").apply {
            setTextColor(host.getColor(R.color.mobile_danger))
            visibility = View.GONE
        }
        style.add(statusCard, errorLine, 8)

        configCard = DeviceHubChrome.surfaceCard(style, "device-hub/label/config-card", photo = false)
        style.add(parent, configCard, 12)
        configPanel = DeviceHubChrome.subPanel(style, "device-hub/label/config-panel")

        densityWrap = SettingsWrappingActions(host, style.dp(6))
        configPanel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.label_print_density_label),
                host.getString(R.string.device_hub_label_density_desc),
                densityWrap,
                "device-hub/label/density-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(configPanel, 8, 8)

        selfTestBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/label/self-test"
            text = host.getString(R.string.label_print_action_self_test)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                if (manager.isExtractionActive()) return@setOnClickListener
                host.startActivity(LabelPrintActivity.intentForSelfTest(host))
            }
        }
        configPanel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.device_hub_label_self_test_title),
                host.getString(R.string.device_hub_label_self_test_desc),
                selfTestBtn,
                "device-hub/label/self-test-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        configCard.addView(configPanel, LinearLayout.LayoutParams(-1, -2))

        unobserve = manager.observe { snap ->
            latestSnap = snap
            render(host.currentService)
        }
    }

    fun setPhotoMode(photo: Boolean) {
        listOf(statusCard, configCard).forEach { DeviceHubChrome.applySurface(it, style, photo) }
        DeviceHubChrome.applySubPanelSurface(configPanel, style, photo)
    }

    fun close() {
        unobserve?.invoke()
        unobserve = null
    }

    fun render(service: MobileService?) {
        val current = manager.preferences.current()
        val snap = latestSnap
        val extractionActive = host.isExtractionActive(service) || manager.isExtractionActive()

        DeviceHubChrome.styleBanner(infoBanner, style, warning, isWarning = extractionActive)
        DeviceHubChrome.updateText(
            infoBanner,
            host.getString(if (extractionActive) R.string.label_print_err_extraction_active else R.string.device_hub_label_info_banner),
        )

        val displayModel = (current.boundModelHint ?: current.boundName)?.takeIf(String::isNotBlank)
        val headerName = if (displayModel != null) {
            "${host.getString(R.string.label_printer_settings_section)} · $displayModel"
        } else {
            host.getString(R.string.label_printer_settings_section)
        }
        DeviceHubChrome.updateText(titleText, headerName)

        when {
            extractionActive -> {
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_tile_printer_locked))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.WARN)
            }
            snap.isConnected -> {
                val battery = snap.status?.batteryPercent?.let { " · $it%" }.orEmpty()
                DeviceHubChrome.updateText(statusPill, "${host.getString(R.string.device_hub_label_badge_connected)}$battery")
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.LIVE)
            }
            snap.connectionState == LabelPrinterConnectionState.CONNECTING -> {
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_label_badge_connecting))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.WARN)
            }
            current.isBound -> {
                // Calm standby pill — never red offline!
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_label_badge_standby))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
            }
            else -> {
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_label_badge_unbound))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
            }
        }

        val activeSpec = (snap.detectedMedia as? DetectedMedia.RfidDetected)?.spec ?: current.lastManualSpec
        val rfidRem = (snap.detectedMedia as? DetectedMedia.RfidDetected)?.remainingCount
        val mediaSummary = if (snap.isConnected) {
            LabelPrinterPresentation.statusCapsuleText(host, snap, current, activeSpec)
        } else {
            val base = host.getString(R.string.label_printer_settings_last_spec, activeSpec.displaySize)
            if (rfidRem != null && rfidRem > 0) "$base · $rfidRem" else base
        }
        DeviceHubChrome.updateText(mediaText, mediaSummary)

        val primaryLabel = when {
            snap.isConnected -> host.getString(R.string.device_hub_label_disconnect)
            current.isBound -> host.getString(R.string.device_hub_label_check_connect)
            else -> host.getString(R.string.device_hub_label_bind)
        }
        DeviceHubChrome.updateText(primaryBtn, primaryLabel)
        val actionState = LabelPrinterActionPolicy.evaluate(
            extractionActive = extractionActive,
            connecting = snap.connectionState == LabelPrinterConnectionState.CONNECTING,
            isBound = current.isBound,
        )
        primaryBtn.isEnabled = actionState.primaryEnabled
        rebindBtn.visibility = if (current.isBound) View.VISIBLE else View.GONE
        rebindBtn.isEnabled = actionState.rebindEnabled
        unbindBtn.visibility = if (current.isBound) View.VISIBLE else View.GONE
        unbindBtn.isEnabled = actionState.unbindEnabled
        selfTestBtn.isEnabled = actionState.selfTestEnabled

        val err = snap.lastError
        if (err != null) {
            DeviceHubChrome.updateText(errorLine, LabelPrinterPresentation.errorMessage(host, err))
            errorLine.visibility = View.VISIBLE
        } else {
            errorLine.visibility = View.GONE
        }

        renderDensityChips(current)
    }

    private fun renderDensityChips(current: LabelPrinterSettings) {
        densityWrap.removeAllViews()
        for (level in 1..4) {
            val selected = current.densityPreset == level
            val chip = style.button(Button(host), primary = selected, outline = !selected).apply {
                text = LabelPrinterPresentation.densityLabel(host, level)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
                setOnClickListener {
                    manager.preferences.save(current.copy(densityPreset = level))
                    render(host.currentService)
                    host.refreshAll()
                }
            }
            densityWrap.addView(chip)
        }
    }

    private fun onPrimaryClick() {
        if (manager.isExtractionActive()) return
        val current = manager.preferences.current()
        if (latestSnap.isConnected) {
            manager.disconnectIfIdle("manual_device_hub")
            return
        }
        if (current.isBound) {
            val missing = manager.missingPermissions()
            if (missing.isNotEmpty() && MockLabelPrinterSupport.mockDiscoveredPrinters().isEmpty()) {
                host.requestBlePermissions(missing.toTypedArray())
                return
            }
            manager.connectBound()
        } else {
            openPicker()
        }
    }

    private fun openPicker() {
        if (manager.isExtractionActive()) return
        val missing = manager.missingPermissions()
        if (missing.isNotEmpty() && MockLabelPrinterSupport.mockDiscoveredPrinters().isEmpty()) {
            host.requestBlePermissions(missing.toTypedArray())
            return
        }
        val dialog = LabelPrinterPickerDialog.show(host, manager, style) { picked ->
            val preferred = when {
                MockLabelPrinterSupport.isMockAddress(picked.address) -> TransportKind.MOCK
                picked.supportsBle -> TransportKind.BLE_GATT
                picked.supportsClassicBonded -> TransportKind.CLASSIC_RFCOMM
                else -> TransportKind.BLE_GATT
            }
            manager.connectDevice(
                address = picked.address,
                displayName = picked.name,
                modelHint = picked.modelHint,
                preferredKind = preferred,
            )
            host.refreshAll()
        }
        host.trackDialog(dialog)
    }
}

/**
 * Tier 2 · Thermal Receipt Printer Detail Pane (80/58mm ESC/POS).
 * Reuses `shot_print_preferences`, chooses strictly from system-paired Bluetooth devices
 * (never calling Classic BT `startDiscovery()`), closes socket immediately after sending,
 * and locks Bluetooth output while extraction is active.
 */
internal class ReceiptPrinterDetailPane(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    parent: LinearLayout,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val rawPrefs = host.getSharedPreferences("shot_print_preferences", Context.MODE_PRIVATE)
    private val preferences = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
        override fun read(key: String): String? = rawPrefs.getString(key, null)
        override fun write(values: Map<String, String?>): Boolean {
            val editor = rawPrefs.edit()
            values.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putString(k, v) }
            return editor.commit()
        }
    })
    private var options: ShotPrintOptions = preferences.current()
    private var printingTest = false

    private val infoBanner: TextView
    private val statusCard: LinearLayout
    private val titleText: TextView
    private val statusPill: TextView
    private val selectBtn: Button
    private val testPrintBtn: Button
    private val statusLine: TextView

    private val configCard: LinearLayout
    private val configPanel: LinearLayout
    private val paperChoice: SettingsBinaryChoice
    private val signatureBtn: Button
    private val autoCutSwitch: HoyiSwitch
    private val flavorSwitch: HoyiSwitch
    private val notesSwitch: HoyiSwitch
    private val recipeSwitch: HoyiSwitch
    private val compactPriorityRow: View
    private val compactPriorityBtn: Button
    private var updatingControls = false

    init {
        infoBanner = DeviceHubChrome.banner(host, style, warning, "device-hub/receipt/banner", isWarning = false)
        style.add(parent, infoBanner)

        statusCard = DeviceHubChrome.surfaceCard(style, "device-hub/receipt/status-card", photo = false)
        style.add(parent, statusCard, 10)

        val titleWrap = SettingsWrappingActions(host, style.dp(8)).apply { centerRows = true }
        titleText = style.text(host.getString(R.string.device_hub_receipt_title), TaskProductVisualStyle.section, "device-hub/receipt/title")
        statusPill = DeviceHubChrome.pill(style, "device-hub/receipt/status-pill")
        titleWrap.addView(titleText)
        titleWrap.addView(statusPill)

        val headLeft = style.column().apply {
            addView(titleWrap, LinearLayout.LayoutParams(-1, -2))
            style.add(this, style.text(host.getString(R.string.device_hub_receipt_subtitle), TaskProductVisualStyle.auxiliary, secondary = true), 4)
        }
        val actions = SettingsWrappingActions(host, style.dp(8))
        selectBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/receipt/select"
            text = host.getString(R.string.device_hub_receipt_select)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                if (host.isExtractionActive(host.currentService)) return@setOnClickListener
                host.withBluetoothConnectPermission(::showPairedPrinterPicker)
            }
        }
        testPrintBtn = style.button(Button(host), primary = true).apply {
            tag = "device-hub/receipt/test-print"
            text = host.getString(R.string.device_hub_receipt_test_print)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                if (host.isExtractionActive(host.currentService)) return@setOnClickListener
                host.withBluetoothConnectPermission(::performTestPrint)
            }
        }
        actions.addView(selectBtn)
        actions.addView(testPrintBtn)
        statusCard.addView(visual.pair(headLeft, actions, "device-hub/receipt/head", gapDp = 12), LinearLayout.LayoutParams(-1, -2))

        statusLine = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/receipt/status", secondary = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        style.add(statusCard, statusLine, 8)

        configCard = DeviceHubChrome.surfaceCard(style, "device-hub/receipt/config-card", photo = false)
        style.add(parent, configCard, 12)
        configPanel = DeviceHubChrome.subPanel(style, "device-hub/receipt/config-panel")
        val panel = configPanel

        paperChoice = SettingsBinaryChoice(
            host,
            style,
            host.getString(R.string.shot_print_paper_80),
            host.getString(R.string.shot_print_paper_58),
        ) { select58 ->
            val next = if (select58) ThermalPaperSpec.PAPER_58MM else ThermalPaperSpec.PAPER_80MM
            saveOptions(options.copy(paper = next))
        }.apply { tag = "device-hub/receipt/paper-choice" }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_paper_width),
                host.getString(R.string.device_hub_receipt_width_desc),
                paperChoice,
                "device-hub/receipt/paper-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(panel, 6, 6)

        signatureBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/receipt/signature"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 16, gapDp = 4)
            setOnClickListener { showSignatureDialog() }
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_shop_signature),
                host.getString(R.string.device_hub_receipt_signature_shared),
                signatureBtn,
                "device-hub/receipt/signature-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(panel, 6, 6)

        autoCutSwitch = buildSwitch("device-hub/receipt/auto-cut", host.getString(R.string.shot_print_auto_cut)) { checked ->
            saveOptions(options.copy(autoCut = checked))
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_auto_cut),
                host.getString(R.string.device_hub_receipt_auto_cut_desc),
                autoCutSwitch,
                "device-hub/receipt/auto-cut-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(panel, 6, 6)

        flavorSwitch = buildSwitch("device-hub/receipt/flavor", host.getString(R.string.shot_print_include_bean_flavor)) { checked ->
            saveOptions(options.copy(includeBeanFlavor = checked))
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_include_bean_flavor),
                null,
                flavorSwitch,
                "device-hub/receipt/flavor-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        notesSwitch = buildSwitch("device-hub/receipt/notes", host.getString(R.string.shot_print_include_notes)) { checked ->
            saveOptions(options.copy(includeNotes = checked))
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_include_notes),
                null,
                notesSwitch,
                "device-hub/receipt/notes-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        recipeSwitch = buildSwitch("device-hub/receipt/recipe", host.getString(R.string.shot_print_include_recipe)) { checked ->
            saveOptions(options.copy(includeRecipeInfo = checked))
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                host.getString(R.string.shot_print_include_recipe),
                host.getString(R.string.device_hub_receipt_content_desc),
                recipeSwitch,
                "device-hub/receipt/recipe-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )

        compactPriorityBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/receipt/compact-priority"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 16, gapDp = 4)
            setOnClickListener { showCompactPriorityDialog() }
        }
        compactPriorityRow = DeviceHubChrome.kvRow(
            visual,
            host.getString(R.string.shot_print_compact_priority),
            null,
            compactPriorityBtn,
            "device-hub/receipt/compact-priority-row",
        ).apply { visibility = View.GONE }
        panel.addView(compactPriorityRow, LinearLayout.LayoutParams(-1, -2))
        configCard.addView(panel, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildSwitch(tag: String, label: String, onToggle: (Boolean) -> Unit): HoyiSwitch =
        HoyiSwitch(host).apply {
            this.tag = tag
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = label
            setOnCheckedChangeListener { _, checked ->
                if (!updatingControls) onToggle(checked)
            }
        }

    fun setPhotoMode(photo: Boolean) {
        listOf(statusCard, configCard).forEach { DeviceHubChrome.applySurface(it, style, photo) }
        DeviceHubChrome.applySubPanelSurface(configPanel, style, photo)
    }

    private fun saveOptions(next: ShotPrintOptions) {
        options = next
        preferences.save(next)
        render(host.currentService)
        host.refreshAll()
    }

    fun render(service: MobileService?) {
        options = preferences.current()
        val extractionActive = host.isExtractionActive(service)

        DeviceHubChrome.styleBanner(infoBanner, style, warning, isWarning = extractionActive)
        DeviceHubChrome.updateText(
            infoBanner,
            host.getString(if (extractionActive) R.string.device_hub_extraction_receipt_lock else R.string.device_hub_receipt_info_banner),
        )

        val printerName = options.printerName?.takeIf(String::isNotBlank)
        val fullTitle = if (printerName != null) {
            "${host.getString(R.string.device_hub_receipt_title)} · $printerName"
        } else {
            host.getString(R.string.device_hub_receipt_title)
        }
        DeviceHubChrome.updateText(titleText, fullTitle)

        when {
            extractionActive -> {
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_tile_printer_locked))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.WARN)
            }
            !options.printerAddress.isNullOrBlank() -> {
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_receipt_badge_standby))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
            }
            else -> {
                DeviceHubChrome.updateText(statusPill, host.getString(R.string.device_hub_receipt_badge_unbound))
                DeviceHubChrome.stylePill(statusPill, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
            }
        }

        selectBtn.isEnabled = !extractionActive && !printingTest
        testPrintBtn.isEnabled = !extractionActive && !printingTest

        updatingControls = true
        paperChoice.present(options.paper == ThermalPaperSpec.PAPER_58MM)
        DeviceHubChrome.updateText(
            signatureBtn,
            options.shopSignature.ifBlank { host.getString(R.string.shot_print_shop_signature_empty) },
        )
        if (autoCutSwitch.isChecked != options.autoCut) autoCutSwitch.isChecked = options.autoCut
        if (flavorSwitch.isChecked != options.includeBeanFlavor) flavorSwitch.isChecked = options.includeBeanFlavor
        if (notesSwitch.isChecked != options.includeNotes) notesSwitch.isChecked = options.includeNotes
        if (recipeSwitch.isChecked != options.includeRecipeInfo) recipeSwitch.isChecked = options.includeRecipeInfo

        val enabledPriorities = enabledCompactPriorities()
        val showCompact = options.paper == ThermalPaperSpec.PAPER_58MM && enabledPriorities.size >= 2
        compactPriorityRow.visibility = if (showCompact) View.VISIBLE else View.GONE
        if (showCompact) {
            val active = options.compactPriority.takeIf { it in enabledPriorities } ?: enabledPriorities.first()
            DeviceHubChrome.updateText(compactPriorityBtn, priorityLabel(active))
        }
        updatingControls = false
    }

    private fun enabledCompactPriorities(): List<CompactTextPriority> = buildList {
        if (options.includeBeanFlavor) add(CompactTextPriority.BEAN_FLAVOR)
        if (options.includeNotes) add(CompactTextPriority.TASTING_NOTE)
        if (options.includeRecipeInfo) add(CompactTextPriority.RECIPE_INFO)
    }

    private fun priorityLabel(priority: CompactTextPriority): String = host.getString(
        when (priority) {
            CompactTextPriority.BEAN_FLAVOR -> R.string.shot_print_priority_flavor
            CompactTextPriority.TASTING_NOTE -> R.string.shot_print_priority_taste
            CompactTextPriority.RECIPE_INFO -> R.string.shot_print_priority_recipe
        },
    )

    private fun showCompactPriorityDialog() {
        val choices = enabledCompactPriorities()
        if (choices.size < 2) return
        val labels = choices.map(::priorityLabel).toTypedArray()
        val selected = choices.indexOf(options.compactPriority).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(host)
            .setTitle(R.string.shot_print_compact_priority)
            .setSingleChoiceItems(labels, selected) { dlg, which ->
                choices.getOrNull(which)?.let { saveOptions(options.copy(compactPriority = it)) }
                dlg.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        host.trackDialog(AppDialog.show(dialog))
    }

    private fun showSignatureDialog() {
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(24), style.dp(12), style.dp(24), style.dp(4))
        }
        val input = EditText(host).apply {
            style.apply(this, TaskProductVisualStyle.body)
            setText(options.shopSignature)
            setSelection(text.length)
            hint = host.getString(R.string.shot_print_shop_signature_hint)
            filters = arrayOf(InputFilter.LengthFilter(ShotPrintPreferences.MAX_SIGNATURE_CHARS))
            setSingleLine(true)
            visual.input(this)
        }
        box.addView(input, LinearLayout.LayoutParams(-1, -2))
        val dialog = AlertDialog.Builder(host)
            .setTitle(R.string.shot_print_shop_signature)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                saveOptions(options.copy(shopSignature = input.text?.toString().orEmpty()))
            }
            .setNeutralButton(R.string.shot_print_clear_signature) { _, _ ->
                saveOptions(options.copy(shopSignature = ""))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        host.trackDialog(AppDialog.show(dialog))
    }

    private fun showPairedPrinterPicker() {
        val result = ShotPrintTransport.listPairedPrinters(host)
        result.onFailure { err ->
            showStatus(err.message ?: host.getString(R.string.shot_print_bt_unavailable))
            return
        }
        val devices = result.getOrThrow()
        if (devices.isEmpty()) {
            val dialog = AlertDialog.Builder(host)
                .setTitle(R.string.shot_print_select_printer)
                .setMessage(R.string.shot_print_no_paired_printers)
                .setPositiveButton(R.string.shot_print_open_bt_settings) { _, _ ->
                    runCatching { host.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            host.trackDialog(AppDialog.show(dialog))
            return
        }
        val labels = devices.map { dev ->
            if (dev.likelyPrinter) "${dev.name} (${dev.address})" else "${dev.name} · ${dev.address}"
        }
        val dialog = AppDialog.choices(host, host.getString(R.string.shot_print_select_printer), labels) { idx ->
            val picked = devices.getOrNull(idx) ?: return@choices
            saveOptions(options.copy(printerAddress = picked.address, printerName = picked.name))
            showStatus(host.getString(R.string.shot_print_printer_selected, picked.name))
        }
        host.trackDialog(dialog)
    }

    private fun performTestPrint() {
        if (printingTest) return
        if (host.isExtractionActive(host.currentService)) {
            showStatus(host.getString(R.string.device_hub_extraction_receipt_lock))
            return
        }
        if (BuildConfig.MOCK_MODE) {
            showStatus(host.getString(R.string.device_hub_receipt_test_mock))
            return
        }
        val address = options.printerAddress
        if (address.isNullOrBlank()) {
            showPairedPrinterPicker()
            return
        }
        val targetName = options.printerName ?: address
        val model = ShotPrintTestReceiptFactory.buildTestModel(options)
        val currentOptions = options
        printingTest = true
        render(host.currentService)
        showStatus(host.getString(R.string.shot_print_sending, targetName))

        Thread({
            val result = ShotPrintTransport.sendEscPosOverBluetooth(host, address, model, currentOptions)
            host.runOnUiThread {
                if (host.isFinishing || host.isDestroyed) return@runOnUiThread
                printingTest = false
                render(host.currentService)
                result.onSuccess {
                    val ok = host.getString(R.string.shot_print_sent_ok, targetName)
                    showStatus(ok)
                    Toast.makeText(host, ok, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    val detail = err.localizedMessage?.takeIf(String::isNotBlank) ?: err.javaClass.simpleName
                    showStatus(host.getString(R.string.shot_print_send_failed, detail))
                }
            }
        }, "device-hub-receipt-test").start()
    }

    private fun showStatus(message: String) {
        DeviceHubChrome.updateText(statusLine, message)
        statusLine.visibility = View.VISIBLE
    }
}
