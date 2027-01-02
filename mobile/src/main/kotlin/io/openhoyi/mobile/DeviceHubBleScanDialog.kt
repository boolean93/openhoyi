package io.openhoyi.mobile

import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.openhoyi.session.DeviceConnectionGate
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState

/**
 * Unified centered AppDialog for discovering persistent core BLE devices (Coffee Machine & Scale).
 * Printers are strictly excluded from this scanner; they connect on demand in their own detail panes.
 */
internal class DeviceHubBleScanDialog(
    private val host: DeviceHubActivity,
    private val visual: SettingsVisualStyle,
    private val scopeRole: DeviceRole? = null,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(host)
    private val selection = DeviceScanSelection().apply {
        if (scopeRole != null) showRole(scopeRole) else showAll()
    }
    private val scanOwnerToken = Any()

    private var dialog: AlertDialog? = null
    private var passwordDialog: AlertDialog? = null
    private var localError: String? = null
    private var renderedKey = ""

    private lateinit var brewWarnBanner: TextView
    private lateinit var statusRow: LinearLayout
    private lateinit var spinner: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var rescanBtn: Button
    private lateinit var quickFixBar: LinearLayout
    private lateinit var candidatesHost: LinearLayout
    private lateinit var troubleshootCard: LinearLayout

    fun show() {
        val body = style.column("device-hub/scan-dialog/body").apply {
            setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(12))
        }

        style.add(
            body,
            style.text(
                host.getString(R.string.device_hub_scan_dialog_subtitle),
                TaskProductVisualStyle.auxiliary,
                "device-hub/scan-dialog/subtitle",
                secondary = true,
            ),
        )

        brewWarnBanner = style.text(
            host.getString(R.string.device_hub_extraction_scan_lock),
            TaskProductVisualStyle.auxiliary,
            "device-hub/scan-dialog/brew-warn",
        ).apply {
            setTextColor(warning.warningInk)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(warning.warningSurface)
                cornerRadius = style.dp(12).toFloat()
                setStroke(DeviceHubV3Policy.STROKE_WIDTH_PX, warning.warningBorder)
            }
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            visibility = View.GONE
        }
        style.add(body, brewWarnBanner, 10)

        spinner = ProgressBar(host).apply { visibility = View.GONE }
        statusText = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/scan-dialog/status", secondary = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        rescanBtn = DeviceHubChrome.cardSecondaryButton(host, style, "device-hub/scan-dialog/rescan").apply {
            text = host.getString(R.string.home_scan)
            setOnClickListener { startScan() }
        }
        val statusLeft = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(spinner, LinearLayout.LayoutParams(style.dp(20), style.dp(20)).apply { marginEnd = style.dp(8) })
            addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
        }
        statusRow = visual.pair(statusLeft, rescanBtn, "device-hub/scan-dialog/status-row", gapDp = 8).let { pair ->
            style.column().apply { addView(pair, LinearLayout.LayoutParams(-1, -2)) }
        }
        style.add(body, statusRow, 10)

        quickFixBar = CoffeeTroubleshootCard.buildQuickFixes(
            style = style,
            tagPrefix = "device-hub/scan-dialog/quick-fixes",
            onEnableBluetooth = { host.requestEnableBluetooth() },
            onOpenLocation = { host.openLocationSettings() },
            onOpenAppSettings = { host.openAppPermissionSettings() },
        )
        style.add(body, quickFixBar, 8)

        candidatesHost = style.column("device-hub/scan-dialog/candidates")
        style.add(body, candidatesHost, 8)

        troubleshootCard = CoffeeTroubleshootCard.build(style, "device-hub/scan-dialog/troubleshoot") {
            host.openCoffeeConnectionHelp()
        }.apply { visibility = View.GONE }
        style.add(body, troubleshootCard, 10)

        val helpLink = style.button(Button(host), outline = false).apply {
            tag = "device-hub/scan-dialog/help"
            text = host.getString(R.string.device_hub_scan_dialog_help)
            asTaskTextAction()
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { host.openCoffeeConnectionHelp() }
        }
        style.add(body, helpLink, 6)

        val scroll = ScrollView(host).apply {
            addView(body, LinearLayout.LayoutParams(-1, -2))
        }

        val built = AlertDialog.Builder(host)
            .setTitle(R.string.device_hub_scan_dialog_title)
            .setView(scroll)
            .setNegativeButton(R.string.machine_settings_done, null)
            .create()
        built.setOnDismissListener {
            passwordDialog?.dismiss()
            passwordDialog = null
            host.currentService?.endDeviceSelection()
            host.onScanDialogDismissed(this)
        }
        dialog = built
        AppDialog.show(built, styleCustomBody = false, maxWidthDp = 560)
        host.trackDialog(built)

        host.currentService?.beginDeviceSelection()
        render(host.currentService)
        startScan()
    }

    fun startScan() {
        localError = null
        renderedKey = ""
        val service = host.currentService
        if (!host.bleActionsAllowed(service)) {
            localError = host.getString(R.string.scale_active_guard)
            render(service)
            return
        }
        host.startCoreBleScan(scanOwnerToken) { errorMessage ->
            localError = errorMessage
            render(host.currentService)
        }
        render(host.currentService)
    }

    fun resumeAfterSystemAction() {
        if (dialog?.isShowing == true) startScan()
    }

    fun reportError(message: String) {
        localError = message
        render(host.currentService)
    }

    fun dismiss() {
        passwordDialog?.dismiss()
        passwordDialog = null
        dialog?.dismiss()
        dialog = null
    }

    fun render(service: MobileService?) {
        if (dialog?.isShowing != true || !::candidatesHost.isInitialized) return
        val snapshot = service?.snapshot
        val allowed = host.bleActionsAllowed(service)
        val extractionActive = host.isExtractionActive(service)
        brewWarnBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE

        val scanning = snapshot?.scanning == true
        spinner.visibility = if (scanning) View.VISIBLE else View.GONE
        rescanBtn.isEnabled = !scanning && allowed
        val btnLabel = host.getString(
            when {
                scanning -> R.string.settings_hig_scanning
                snapshot?.nearbyScanPhase == NearbyScanPhase.COMPLETE -> R.string.settings_device_scan_again
                else -> R.string.home_scan
            },
        )
        if (rescanBtn.text.toString() != btnLabel) rescanBtn.text = btnLabel

        val candidates = snapshot?.candidates.orEmpty()
            .filter { selection.includes(it.candidateRole) }
            .sortedWith(compareBy<io.openhoyi.bluetooth.DiscoveredDevice> {
                if (it.candidateRole == DeviceRole.COFFEE) 0 else 1
            }.thenBy { it.advertisedName })

        val displayMsg = when {
            !localError.isNullOrBlank() -> localError.orEmpty()
            scanning -> host.getString(R.string.settings_device_nearby_hint)
            snapshot?.nearbyScanPhase == NearbyScanPhase.FAILED ->
                snapshot.nearbyScanFailure?.render { id, args -> host.getString(id, *args) }.orEmpty()
            snapshot?.nearbyScanPhase == NearbyScanPhase.COMPLETE && candidates.isEmpty() ->
                host.getString(R.string.device_hub_scan_dialog_empty)
            else -> snapshot?.messageForDisplay { id, args -> host.getString(id, *args) }.orEmpty()
        }
        if (statusText.text.toString() != displayMsg) statusText.text = displayMsg

        val prereq = host.coffeeConnectionPrereq()
        quickFixBar.visibility = if (prereq != CoffeeConnectionGuidance.Prereq.READY) View.VISIBLE else View.GONE

        val coffeeCandidates = candidates.filter { it.candidateRole == DeviceRole.COFFEE }
        val showTroubleshoot = selection.includes(DeviceRole.COFFEE) &&
            snapshot?.coffeeState != DeviceState.READY &&
            ((snapshot?.nearbyScanPhase == NearbyScanPhase.COMPLETE && coffeeCandidates.isEmpty()) ||
                snapshot?.nearbyScanPhase == NearbyScanPhase.FAILED ||
                localError != null)
        troubleshootCard.visibility = if (showTroubleshoot) View.VISIBLE else View.GONE

        val key = "${candidates.map { "${it.address}:${it.candidateRole}:${it.scaleProtocolId}" }}|$allowed|${snapshot?.coffeeState}|${snapshot?.scaleState}|${service?.readyNearbyAddress(DeviceRole.COFFEE)}|${service?.readyNearbyAddress(DeviceRole.BOOKOO)}"
        if (key == renderedKey) return
        renderedKey = key

        candidatesHost.removeAllViews()
        var currentGroup: DeviceRole? = null
        candidates.forEach { candidate ->
            if (currentGroup != candidate.candidateRole) {
                currentGroup = candidate.candidateRole
                val groupLabel = host.getString(
                    if (currentGroup == DeviceRole.COFFEE) R.string.home_coffee else R.string.scale_title,
                )
                style.add(
                    candidatesHost,
                    style.text(groupLabel, TaskProductVisualStyle.auxiliary).apply {
                        setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
                        background = style.shape(style.selected, radius = 8)
                    },
                    6,
                )
            }
            val alreadyReady = candidate.address.equals(
                service?.readyNearbyAddress(candidate.candidateRole),
                ignoreCase = true,
            )
            val card = style.column("device-hub/scan-dialog/candidate/${candidate.address}").apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(style.page)
                    cornerRadius = style.dp(12).toFloat()
                    setStroke(DeviceHubV3Policy.STROKE_WIDTH_PX, DeviceHubChrome.cardStrokeColor(host, photo = false))
                }
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            }
            val words = style.column()
            style.add(words, style.text(candidate.advertisedName, TaskProductVisualStyle.body))
            val roleName = host.getString(
                if (candidate.candidateRole == DeviceRole.COFFEE) R.string.home_coffee else R.string.scale_title,
            )
            val meta = "$roleName · ${candidate.address}"
            style.add(
                words,
                style.text(meta, TaskProductVisualStyle.auxiliary, secondary = true).apply {
                    fontFeatureSettings = "tnum"
                },
                2,
            )
            if (candidate.candidateRole == DeviceRole.BOOKOO) {
                val tags = ScaleCapabilityPresentation.tagsForProtocol(candidate.scaleProtocolId)
                if (tags.isNotEmpty()) {
                    style.add(words, ScaleCapabilityPresentation.buildChipStrip(host, style, tags), 6)
                }
            }
            val actions = SettingsWrappingActions(host, style.dp(DeviceHubV3Policy.ACTION_GROUP_GAP_DP))
            val rememberedCoffee = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .getString("coffee", null)
            val canConnect = if (candidate.candidateRole == DeviceRole.BOOKOO) {
                allowed && !alreadyReady
            } else {
                !alreadyReady && (allowed || (service != null && DeviceConnectionGate.mayConnectCoffee(
                    service.shotState,
                    service.lastAttemptedCoffeeAddress ?: rememberedCoffee,
                    candidate.address,
                )))
            }
            val connectBtn = (if (alreadyReady) {
                DeviceHubChrome.cardSecondaryButton(host, style, "product/devices/candidate/${candidate.address}/connect")
            } else {
                DeviceHubChrome.primaryButton(host, style, "product/devices/candidate/${candidate.address}/connect")
            }).apply {
                text = host.getString(if (alreadyReady) R.string.home_connected else R.string.home_connect)
                isEnabled = canConnect
                setOnClickListener {
                    val svc = host.currentService ?: return@setOnClickListener
                    if (candidate.candidateRole == DeviceRole.BOOKOO) {
                        val protocol = candidate.scaleProtocolId ?: if (BuildConfig.MOCK_MODE) {
                            io.openhoyi.session.BookooScaleProtocolAdapter.id
                        } else null
                        if (protocol != null) {
                            svc.connectScale(candidate.address, protocol)
                            dismiss()
                        } else {
                            reportError(host.getString(R.string.scale_protocol_unsupported))
                        }
                    } else if (svc.connectRememberedCoffee(candidate.address) == RememberedCoffeeConnection.PASSWORD_REQUIRED) {
                        showPasswordDialog(candidate.address)
                    } else {
                        dismiss()
                    }
                }
            }
            actions.addView(connectBtn)
            if (candidate.candidateRole == DeviceRole.COFFEE && !BuildConfig.MOCK_MODE && !alreadyReady) {
                val pwdBtn = DeviceHubChrome.cardSecondaryButton(host, style).apply {
                    text = host.getString(R.string.home_connect_with_password)
                    isEnabled = canConnect
                    setOnClickListener { showPasswordDialog(candidate.address) }
                }
                actions.addView(pwdBtn)
            }
            card.addView(visual.pair(words, actions, "device-hub/scan-dialog/row/${candidate.address}", gapDp = 10), LinearLayout.LayoutParams(-1, -2))
            style.add(candidatesHost, card, 8)
        }
    }

    fun showPasswordDialog(address: String) {
        var passwordVisible = false
        val input = EditText(host).apply {
            tag = "device-hub/password-dialog/input"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
            hint = host.getString(R.string.home_password_hint)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            visual.input(this)
        }
        val toggleBtn = style.button(Button(host), outline = true).apply {
            tag = "device-hub/password-dialog/toggle-visibility"
            text = host.getString(R.string.ux_password_show)
            minWidth = style.dp(56)
            minimumWidth = style.dp(56)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
            setOnClickListener {
                passwordVisible = !passwordVisible
                val sel = input.selectionStart.coerceAtLeast(0)
                input.inputType = if (passwordVisible) {
                    InputType.TYPE_CLASS_NUMBER
                } else {
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                }
                input.setSelection(sel.coerceAtMost(input.text.length))
                text = host.getString(if (passwordVisible) R.string.ux_password_hide else R.string.ux_password_show)
            }
        }
        val inputRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(toggleBtn, LinearLayout.LayoutParams(-2, style.dp(48)))
        }
        val errorView = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/password-dialog/error").apply {
            setTextColor(host.getColor(R.color.mobile_danger))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            tag = "task-inline-form"
            setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(4))
            addView(inputRow, LinearLayout.LayoutParams(-1, -2))
            addView(errorView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        }
        passwordDialog?.dismiss()
        passwordDialog = AlertDialog.Builder(host)
            .setTitle(R.string.home_connect_coffee_title)
            .setMessage(R.string.coffee_guide_password_dialog_message)
            .setView(box)
            .setPositiveButton(R.string.home_connect, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .also { window ->
                window.setOnShowListener {
                    window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val pwd = input.text.toString()
                        if (!pwd.matches(Regex("[0-9]{6}"))) {
                            errorView.text = host.getString(R.string.home_password_error)
                            errorView.visibility = View.VISIBLE
                            return@setOnClickListener
                        }
                        val svc = host.currentService
                        if (svc == null) {
                            errorView.text = host.getString(R.string.home_bind_failed)
                            errorView.visibility = View.VISIBLE
                            return@setOnClickListener
                        }
                        val rememberedCoffee = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                            .getString("coffee", null)
                        val coffeeAllowed = CoffeePasswordSubmitGate.allowed(
                            bleActionsAllowed = host.bleActionsAllowed(svc),
                            shotState = svc.shotState,
                            rememberedOrAttemptedAddress = svc.lastAttemptedCoffeeAddress ?: rememberedCoffee,
                            targetAddress = address,
                        )
                        if (coffeeAllowed) {
                            errorView.visibility = View.GONE
                            svc.connectCoffee(address, pwd)
                            window.dismiss()
                            dismiss()
                        } else {
                            errorView.text = svc.snapshot.messageForDisplay { id, args -> host.getString(id, *args) }
                                .ifBlank { host.getString(R.string.coffee_connection_blocked_hint) }
                            errorView.visibility = View.VISIBLE
                        }
                    }
                }
                window.setOnDismissListener { input.text.clear() }
                AppDialog.show(window)
                host.trackDialog(window)
            }
    }
}
