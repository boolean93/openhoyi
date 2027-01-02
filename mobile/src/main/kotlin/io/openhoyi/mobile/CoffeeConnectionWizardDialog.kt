package io.openhoyi.mobile

import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import io.openhoyi.bluetooth.DiscoveredDevice
import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState

/**
 * Compact 3-step guided pairing dialog launched directly from Home or the shell status card.
 * Reuses the existing MobileService scan, credential store, and coffee connection gates.
 */
internal class CoffeeConnectionWizardDialog(
    private val host: MainActivity,
    initialPasswordAddress: String? = null,
    initialDeviceName: String? = null,
    startInAuthFailure: Boolean = false,
) {
    private val style = TaskProductVisualStyle(host)
    private val scanOwner = Any()
    private var dialog: AlertDialog? = null
    private var helpDialog: AlertDialog? = null
    private var autoScanTriggered = false
    private var selectedAddress: String? = initialPasswordAddress
    private var selectedName: String? = initialDeviceName
    private var enteringPassword: Boolean = initialPasswordAddress != null && !startInAuthFailure
    private var connectionAttempted: Boolean = startInAuthFailure
    private var lastCandidatesKey = ""
    private var lastStep: CoffeeConnectionGuidance.WizardStep? = null

    private lateinit var scroller: ScrollView
    private lateinit var stepPrepareBadge: TextView
    private lateinit var stepScanBadge: TextView
    private lateinit var stepPasswordBadge: TextView

    private lateinit var preparePane: LinearLayout
    private lateinit var prepareBody: TextView

    private lateinit var scanPane: LinearLayout
    private lateinit var scanSpinner: ProgressBar
    private lateinit var scanStatus: TextView
    private lateinit var rescanButton: Button
    private lateinit var candidateList: LinearLayout
    private lateinit var scanError: TextView

    private lateinit var passwordPane: LinearLayout
    private lateinit var passwordDeviceChip: TextView
    private lateinit var passwordInput: EditText
    private lateinit var passwordError: TextView

    private lateinit var connectingPane: LinearLayout
    private lateinit var connectingStatus: TextView

    private lateinit var authFailedPane: LinearLayout
    private lateinit var authFailedDevice: TextView
    private lateinit var authFailedTitle: TextView
    private lateinit var authFailedBody: TextView

    private lateinit var connectedPane: LinearLayout

    private lateinit var footerBar: LinearLayout
    private lateinit var footerSecondary: Button
    private lateinit var footerPrimary: Button

    val isShowing: Boolean get() = dialog?.isShowing == true

    fun show() {
        val shell = LinearLayout(host).apply {
            tag = "coffee-connect-wizard"
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
            }
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(18))
        }

        val header = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val title = style.text(host.getString(R.string.coffee_guide_wizard_title),
            TaskProductVisualStyle.section, "coffee-connect-wizard/title").apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        val closeButton = Button(host).apply {
            tag = "coffee-connect-wizard/close"
            text = "✕"
            contentDescription = host.getString(android.R.string.cancel)
            style.button(this, primary = false, outline = true)
            minHeight = style.dp(40); minimumHeight = style.dp(40)
            minWidth = style.dp(44); minimumWidth = style.dp(44)
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
            setOnClickListener { dismiss() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(closeButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        shell.addView(header, LinearLayout.LayoutParams(-1, -2))

        val stepsRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        fun stepPill(labelId: Int, key: String) = style.text(host.getString(labelId),
            TaskProductVisualStyle.auxiliary, "coffee-connect-wizard/step/$key").apply {
            gravity = Gravity.CENTER
            setPadding(style.dp(8), style.dp(6), style.dp(8), style.dp(6))
            setSingleLine(true)
        }
        stepPrepareBadge = stepPill(R.string.coffee_guide_step_prepare, "prepare")
        stepScanBadge = stepPill(R.string.coffee_guide_step_scan, "scan")
        stepPasswordBadge = stepPill(R.string.coffee_guide_step_password, "password")
        listOf(stepPrepareBadge, stepScanBadge, stepPasswordBadge).forEachIndexed { index, badge ->
            stepsRow.addView(badge, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 0) marginStart = style.dp(6)
            })
        }
        shell.addView(stepsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        val bodyHost = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        preparePane = buildPreparePane()
        scanPane = buildScanPane()
        passwordPane = buildPasswordPane()
        connectingPane = buildConnectingPane()
        authFailedPane = buildAuthFailedPane()
        connectedPane = buildConnectedPane()
        listOf(preparePane, scanPane, passwordPane, connectingPane, authFailedPane, connectedPane).forEach {
            bodyHost.addView(it, LinearLayout.LayoutParams(-1, -2))
        }

        scroller = ScrollView(host).apply {
            isFillViewport = false
            addView(bodyHost, LinearLayout.LayoutParams(-1, -2))
        }
        shell.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = style.dp(14) })

        footerBar = LinearLayout(host).apply {
            tag = "coffee-connect-wizard/footer"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            visibility = View.GONE
        }
        footerSecondary = Button(host).apply {
            tag = "coffee-connect-wizard/footer/secondary"
            style.button(this, primary = false, outline = true)
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
        }
        footerPrimary = Button(host).apply {
            tag = "coffee-connect-wizard/footer/primary"
            style.button(this, primary = true)
            setPadding(style.dp(18), style.dp(8), style.dp(18), style.dp(8))
        }
        footerBar.addView(footerSecondary, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
        footerBar.addView(footerPrimary, LinearLayout.LayoutParams(-2, -2))
        shell.addView(footerBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })

        dialog = AlertDialog.Builder(host).setView(shell).create().also { window ->
            window.setOnDismissListener {
                passwordInput.text.clear()
                helpDialog?.dismiss()
                helpDialog = null
                host.currentService?.endDeviceSelection()
                host.onCoffeeWizardDismissed(this)
            }
            AppDialog.show(window, styleCustomBody = false, maxWidthDp = 640)
        }
        render(host.currentService)
    }

    private fun buildPreparePane(): LinearLayout = LinearLayout(host).apply {
        tag = "coffee-connect-wizard/pane/prepare"
        orientation = LinearLayout.VERTICAL
        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.page, outline = true, radius = 12)
            setPadding(style.dp(14), style.dp(14), style.dp(14), style.dp(14))
        }
        val heading = style.text(host.getString(R.string.coffee_guide_prepare_title),
            TaskProductVisualStyle.action).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        prepareBody = style.text("", TaskProductVisualStyle.body, secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        box.addView(heading, LinearLayout.LayoutParams(-1, -2))
        box.addView(prepareBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        addView(box, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildScanPane(): LinearLayout = LinearLayout(host).apply {
        tag = "coffee-connect-wizard/pane/scan"
        orientation = LinearLayout.VERTICAL

        val scanCard = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.page, outline = true, radius = 12)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
        }
        val statusRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        scanSpinner = ProgressBar(host).apply { visibility = View.GONE }
        scanStatus = style.text(host.getString(R.string.coffee_guide_scanning),
            TaskProductVisualStyle.body, "coffee-connect-wizard/scan/status").apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        rescanButton = Button(host).apply {
            tag = "coffee-connect-wizard/scan/rescan"
            text = host.getString(R.string.coffee_guide_scan_again)
            style.button(this, primary = false, outline = true)
            minHeight = style.dp(44); minimumHeight = style.dp(44)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            setOnClickListener { triggerScan() }
        }
        statusRow.addView(scanSpinner, LinearLayout.LayoutParams(style.dp(20), style.dp(20)).apply { marginEnd = style.dp(8) })
        statusRow.addView(scanStatus, LinearLayout.LayoutParams(0, -2, 1f))
        statusRow.addView(rescanButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        scanCard.addView(statusRow, LinearLayout.LayoutParams(-1, -2))

        scanError = style.text("", TaskProductVisualStyle.auxiliary, "coffee-connect-wizard/scan/error").apply {
            setTextColor(host.getColor(R.color.mobile_danger))
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
            visibility = View.GONE
        }
        scanCard.addView(scanError, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

        candidateList = LinearLayout(host).apply {
            tag = "coffee-connect-wizard/scan/candidates"
            orientation = LinearLayout.VERTICAL
        }
        scanCard.addView(candidateList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
        addView(scanCard, LinearLayout.LayoutParams(-1, -2))

        val troubleshoot = CoffeeTroubleshootCard.build(style, "coffee-connect-wizard/troubleshoot") {
            helpDialog?.dismiss()
            helpDialog = CoffeeConnectionHelpDialog.show(host)
        }
        addView(troubleshoot, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
    }

    private fun buildPasswordPane(): LinearLayout = LinearLayout(host).apply {
        tag = "coffee-connect-wizard/pane/password"
        orientation = LinearLayout.VERTICAL

        passwordDeviceChip = style.text("", TaskProductVisualStyle.auxiliary,
            "coffee-connect-wizard/password/device").apply {
            setTextColor(style.accent)
            background = style.shape(style.selected, outline = false, radius = 999)
            setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
        }
        addView(passwordDeviceChip, LinearLayout.LayoutParams(-2, -2))

        val hintBox = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.page, outline = true, radius = 12)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
        }
        hintBox.addView(style.text(host.getString(R.string.coffee_guide_password_heading),
            TaskProductVisualStyle.action).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2))
        hintBox.addView(style.text(host.getString(R.string.coffee_guide_password_detail),
            TaskProductVisualStyle.auxiliary, secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        addView(hintBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        var passwordVisible = false
        passwordInput = EditText(host).apply {
            tag = "coffee-connect-wizard/password/input"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(6))
            hint = host.getString(R.string.home_password_hint)
            setTextColor(style.ink)
            setHintTextColor(style.muted)
            background = style.shape(style.page, outline = true, radius = 10)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            minHeight = style.dp(52)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) { submitPassword(); true } else false
            }
        }
        val visibilityToggle = style.button(Button(host), outline = true).apply {
            tag = "coffee-connect-wizard/password/toggle-visibility"
            text = host.getString(R.string.ux_password_show)
            minWidth = style.dp(56)
            minimumWidth = style.dp(56)
            minHeight = style.dp(52)
            minimumHeight = style.dp(52)
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
            setOnClickListener {
                passwordVisible = !passwordVisible
                val sel = passwordInput.selectionStart.coerceAtLeast(0)
                passwordInput.inputType = if (passwordVisible) {
                    InputType.TYPE_CLASS_NUMBER
                } else {
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                }
                passwordInput.setSelection(sel.coerceAtMost(passwordInput.text.length))
                text = host.getString(if (passwordVisible) R.string.ux_password_hide else R.string.ux_password_show)
            }
        }
        val passwordRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(passwordInput, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(visibilityToggle, LinearLayout.LayoutParams(-2, style.dp(52)))
        }
        addView(passwordRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        passwordError = style.text("", TaskProductVisualStyle.auxiliary, "coffee-connect-wizard/password/error").apply {
            setTextColor(host.getColor(R.color.mobile_danger))
            visibility = View.GONE
        }
        addView(passwordError, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
    }

    private fun buildConnectingPane(): LinearLayout = LinearLayout(host).apply {
        tag = "coffee-connect-wizard/pane/connecting"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(style.dp(16), style.dp(24), style.dp(16), style.dp(24))
        addView(ProgressBar(host), LinearLayout.LayoutParams(style.dp(36), style.dp(36)))
        connectingStatus = style.text(host.getString(R.string.coffee_guide_connecting_title),
            TaskProductVisualStyle.section).apply {
            gravity = Gravity.CENTER
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        addView(connectingStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        addView(style.text(host.getString(R.string.coffee_guide_connecting_body),
            TaskProductVisualStyle.auxiliary, secondary = true).apply {
            gravity = Gravity.CENTER
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
    }

    private fun buildAuthFailedPane(): LinearLayout = LinearLayout(host).apply {
        tag = "coffee-connect-wizard/pane/auth-failed"
        orientation = LinearLayout.VERTICAL

        authFailedDevice = style.text("", TaskProductVisualStyle.auxiliary,
            "coffee-connect-wizard/auth-failed/device").apply {
            setTextColor(style.accent)
            background = style.shape(style.selected, outline = false, radius = 999)
            setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
            visibility = View.GONE
        }
        addView(authFailedDevice, LinearLayout.LayoutParams(-2, -2))

        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val danger = host.getColor(R.color.mobile_danger)
            background = GradientDrawable().apply {
                setColor(ColorUtils.blendARGB(style.page, danger, 0.14f))
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1), ColorUtils.setAlphaComponent(danger, 130))
            }
            setPadding(style.dp(14), style.dp(14), style.dp(14), style.dp(14))
        }
        authFailedTitle = style.text(host.getString(R.string.coffee_guide_auth_failed_title),
            TaskProductVisualStyle.action).apply {
            setTextColor(host.getColor(R.color.mobile_danger))
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        authFailedBody = style.text(host.getString(R.string.coffee_guide_auth_failed_body),
            TaskProductVisualStyle.auxiliary).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        box.addView(authFailedTitle, LinearLayout.LayoutParams(-1, -2))
        box.addView(authFailedBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
    }

    private fun buildConnectedPane(): LinearLayout = LinearLayout(host).apply {
        tag = "coffee-connect-wizard/pane/connected"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(style.dp(16), style.dp(20), style.dp(16), style.dp(8))
        addView(style.text(host.getString(R.string.coffee_guide_connected_title),
            TaskProductVisualStyle.section).apply {
            setTextColor(style.accent)
            gravity = Gravity.CENTER
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2))
        addView(style.text(host.getString(R.string.coffee_guide_connected_body),
            TaskProductVisualStyle.body, secondary = true).apply {
            gravity = Gravity.CENTER
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
    }

    private fun submitPassword() {
        val address = selectedAddress ?: return
        val password = passwordInput.text.toString()
        if (!password.matches(Regex("[0-9]{6}"))) {
            passwordError.text = host.getString(R.string.home_password_error)
            passwordError.visibility = View.VISIBLE
            return
        }
        passwordError.visibility = View.GONE
        val service = host.currentService
        if (service == null || !service.running) {
            passwordError.text = host.getString(R.string.home_bind_failed)
            passwordError.visibility = View.VISIBLE
            return
        }
        val rememberedCoffee = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .getString("coffee", null)
        val coffeeAllowed = CoffeePasswordSubmitGate.allowed(
            bleActionsAllowed = !service.manualShotActive && io.openhoyi.session.DeviceConnectionGate.mayChangeScale(service.shotState),
            shotState = service.shotState,
            rememberedOrAttemptedAddress = service.lastAttemptedCoffeeAddress ?: rememberedCoffee,
            targetAddress = address,
        )
        if (!coffeeAllowed) {
            passwordError.text = service.snapshot.messageForDisplay { id, args -> host.getString(id, *args) }
                .ifBlank { host.getString(R.string.coffee_connection_blocked_hint) }
            passwordError.visibility = View.VISIBLE
            return
        }
        enteringPassword = false
        connectionAttempted = true
        service.connectCoffee(address, password)
        passwordInput.text.clear()
        render(service)
    }

    fun resumeAfterSystemAction() {
        autoScanTriggered = false
        render(host.currentService)
    }

    private fun triggerScan() {
        scanError.visibility = View.GONE
        val prereq = host.coffeeConnectionPrereq()
        if (prereq != CoffeeConnectionGuidance.Prereq.READY) {
            render(host.currentService)
            return
        }
        autoScanTriggered = true
        if (!host.ensureServiceForScan(scanOwner)) {
            scanError.text = host.getString(R.string.home_bind_failed)
            scanError.visibility = View.VISIBLE
        }
    }

    fun render(service: MobileService?) {
        if (dialog == null || dialog?.isShowing != true) return
        val snapshot = service?.snapshot ?: MobileSnapshot()
        val prereq = host.coffeeConnectionPrereq()
        val step = CoffeeConnectionGuidance.resolveWizardStep(
            prereq = prereq,
            coffeeState = snapshot.coffeeState,
            coffeeFailure = snapshot.coffeeFailure,
            selectedAddress = selectedAddress,
            enteringPassword = enteringPassword,
            connectionAttempted = connectionAttempted,
        )

        if (step == CoffeeConnectionGuidance.WizardStep.SCAN && !autoScanTriggered && !snapshot.scanning) {
            triggerScan()
        }

        if (step != lastStep) {
            lastStep = step
            scroller.scrollTo(0, 0)
            dialog?.window?.let { win ->
                val metrics = host.resources.displayMetrics
                val width = minOf(style.dp(640), metrics.widthPixels - style.dp(32)).coerceAtLeast(1)
                win.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
            }
        }
        styleStepIndicator(step)
        preparePane.visibility = if (step == CoffeeConnectionGuidance.WizardStep.PREPARE) View.VISIBLE else View.GONE
        scanPane.visibility = if (step == CoffeeConnectionGuidance.WizardStep.SCAN) View.VISIBLE else View.GONE
        passwordPane.visibility = if (step == CoffeeConnectionGuidance.WizardStep.PASSWORD) View.VISIBLE else View.GONE
        connectingPane.visibility = if (step == CoffeeConnectionGuidance.WizardStep.CONNECTING) View.VISIBLE else View.GONE
        authFailedPane.visibility = if (step in setOf(CoffeeConnectionGuidance.WizardStep.AUTH_FAILED,
                CoffeeConnectionGuidance.WizardStep.CONNECT_FAILED)) View.VISIBLE else View.GONE
        connectedPane.visibility = if (step == CoffeeConnectionGuidance.WizardStep.CONNECTED) View.VISIBLE else View.GONE

        when (step) {
            CoffeeConnectionGuidance.WizardStep.PREPARE -> renderPrepare(prereq)
            CoffeeConnectionGuidance.WizardStep.SCAN -> {
                footerBar.visibility = View.GONE
                renderScan(service, snapshot)
            }
            CoffeeConnectionGuidance.WizardStep.PASSWORD -> renderPassword()
            CoffeeConnectionGuidance.WizardStep.CONNECTING -> {
                footerBar.visibility = View.GONE
                connectingStatus.text = DeviceStatusText.coffeeLabel(host, snapshot.coffeeState, snapshot.coffeeFailure)
            }
            CoffeeConnectionGuidance.WizardStep.AUTH_FAILED -> renderFailure(authFailed = true)
            CoffeeConnectionGuidance.WizardStep.CONNECT_FAILED -> renderFailure(authFailed = false)
            CoffeeConnectionGuidance.WizardStep.CONNECTED -> renderConnected()
        }
    }

    private fun styleStepIndicator(step: CoffeeConnectionGuidance.WizardStep) {
        val activeIndex = when (step) {
            CoffeeConnectionGuidance.WizardStep.PREPARE -> 0
            CoffeeConnectionGuidance.WizardStep.SCAN -> 1
            CoffeeConnectionGuidance.WizardStep.PASSWORD,
            CoffeeConnectionGuidance.WizardStep.CONNECTING,
            CoffeeConnectionGuidance.WizardStep.AUTH_FAILED,
            CoffeeConnectionGuidance.WizardStep.CONNECT_FAILED -> 2
            CoffeeConnectionGuidance.WizardStep.CONNECTED -> 3
        }
        val stepRadius = if (style.studio) 999 else 10
        listOf(stepPrepareBadge, stepScanBadge, stepPasswordBadge).forEachIndexed { index, badge ->
            when {
                index < activeIndex -> {
                    badge.background = style.shape(style.selected, outline = false, radius = stepRadius)
                    badge.setTextColor(style.accent)
                }
                index == activeIndex -> {
                    badge.background = GradientDrawable().apply {
                        setColor(style.selected)
                        cornerRadius = style.dp(stepRadius).toFloat()
                        setStroke(style.dp(1), style.accent)
                    }
                    badge.setTextColor(style.ink)
                }
                else -> {
                    badge.background = style.shape(style.page, outline = true, radius = stepRadius)
                    badge.setTextColor(style.muted)
                }
            }
        }
    }

    private fun setFooter(
        primaryLabel: String? = null,
        onPrimary: (() -> Unit)? = null,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
    ) {
        val any = primaryLabel != null || secondaryLabel != null
        footerBar.visibility = if (any) View.VISIBLE else View.GONE
        if (secondaryLabel != null) {
            footerSecondary.visibility = View.VISIBLE
            if (footerSecondary.text.toString() != secondaryLabel) footerSecondary.text = secondaryLabel
            footerSecondary.setOnClickListener { onSecondary?.invoke() }
        } else footerSecondary.visibility = View.GONE
        if (primaryLabel != null) {
            footerPrimary.visibility = View.VISIBLE
            if (footerPrimary.text.toString() != primaryLabel) footerPrimary.text = primaryLabel
            footerPrimary.setOnClickListener { onPrimary?.invoke() }
        } else footerPrimary.visibility = View.GONE
    }

    private fun renderPrepare(prereq: CoffeeConnectionGuidance.Prereq) {
        when (prereq) {
            CoffeeConnectionGuidance.Prereq.MISSING_PERMISSIONS -> {
                val permanentlyDenied = host.blePermissionsPermanentlyDenied()
                prepareBody.text = host.getString(if (permanentlyDenied)
                    R.string.coffee_guide_prepare_permissions_denied_body
                else R.string.coffee_guide_prepare_permissions_body)
                setFooter(
                    primaryLabel = host.getString(if (permanentlyDenied)
                        R.string.coffee_guide_action_open_app_settings
                    else R.string.coffee_guide_action_grant_permissions),
                    onPrimary = {
                        if (permanentlyDenied) host.openAppPermissionSettings()
                        else host.requestBlePermissionsForWizard()
                    },
                    secondaryLabel = if (permanentlyDenied) null else host.getString(R.string.coffee_guide_action_open_app_settings),
                    onSecondary = { host.openAppPermissionSettings() },
                )
            }
            CoffeeConnectionGuidance.Prereq.LOCATION_DISABLED -> {
                prepareBody.text = host.getString(R.string.coffee_guide_prepare_location_body)
                setFooter(
                    primaryLabel = host.getString(R.string.coffee_guide_action_open_location),
                    onPrimary = { host.openLocationSettings() },
                )
            }
            CoffeeConnectionGuidance.Prereq.BLUETOOTH_DISABLED -> {
                prepareBody.text = host.getString(R.string.coffee_guide_prepare_bluetooth_body)
                setFooter(
                    primaryLabel = host.getString(R.string.coffee_guide_action_enable_bluetooth),
                    onPrimary = { host.requestEnableBluetoothForWizard() },
                )
            }
            CoffeeConnectionGuidance.Prereq.BLUETOOTH_UNSUPPORTED -> {
                prepareBody.text = host.getString(R.string.coffee_guide_prepare_unsupported_body)
                setFooter()
            }
            CoffeeConnectionGuidance.Prereq.READY -> setFooter()
        }
    }

    private fun renderScan(service: MobileService?, snapshot: MobileSnapshot) {
        val coffees = snapshot.candidates.filter { it.candidateRole == DeviceRole.COFFEE }
        val scanning = snapshot.scanning
        scanSpinner.visibility = if (scanning) View.VISIBLE else View.GONE
        rescanButton.isEnabled = !scanning
        scanStatus.text = when {
            scanning -> host.getString(R.string.coffee_guide_scanning)
            coffees.isNotEmpty() -> host.getString(R.string.coffee_guide_scan_found, coffees.size)
            snapshot.nearbyScanPhase == NearbyScanPhase.COMPLETE -> host.getString(R.string.coffee_guide_scan_empty)
            else -> host.getString(R.string.coffee_guide_scanning)
        }
        val failureText = if (!scanning && snapshot.nearbyScanPhase == NearbyScanPhase.FAILED) {
            snapshot.nearbyScanFailure?.render { id, args -> host.getString(id, *args) }.orEmpty()
        } else ""
        scanError.text = failureText
        scanError.visibility = if (failureText.isBlank()) View.GONE else View.VISIBLE

        val key = coffees.joinToString("|") { "${it.address}:${it.advertisedName}" } + "|$scanning"
        if (key == lastCandidatesKey) return
        lastCandidatesKey = key
        candidateList.removeAllViews()
        coffees.forEachIndexed { index, candidate ->
            candidateList.addView(buildCandidateRow(service, candidate), LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = style.dp(8)
            })
        }
    }

    private fun buildCandidateRow(service: MobileService?, candidate: DiscoveredDevice): LinearLayout {
        val hasSavedPassword = !BuildConfig.MOCK_MODE &&
            CoffeeCredentialStore(host).readState(candidate.address) is CoffeeCredentialRead.Available
        val suffix = candidate.address.filter(Char::isLetterOrDigit).takeLast(4)
        val row = LinearLayout(host).apply {
            tag = "coffee-connect-wizard/candidate/${candidate.address}"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1), ColorUtils.setAlphaComponent(style.accent, 130))
            }
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        }
        val words = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        words.addView(style.text(candidate.advertisedName, TaskProductVisualStyle.action).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2))
        words.addView(style.text(
            host.getString(if (hasSavedPassword) R.string.coffee_guide_candidate_saved_hint
                else R.string.coffee_guide_candidate_first_hint, suffix),
            TaskProductVisualStyle.auxiliary, secondary = true,
        ).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

        val connect = Button(host).apply {
            tag = "coffee-connect-wizard/candidate/${candidate.address}/connect"
            text = host.getString(R.string.coffee_guide_connect_this)
            style.button(this, primary = true)
            minHeight = style.dp(44); minimumHeight = style.dp(44)
            setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
            setOnClickListener {
                selectedAddress = candidate.address
                selectedName = candidate.advertisedName
                val active = service ?: host.currentService
                if (active == null) {
                    scanError.text = host.getString(R.string.home_bind_failed)
                    scanError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (hasSavedPassword) {
                    when (active.connectRememberedCoffee(candidate.address)) {
                        RememberedCoffeeConnection.STARTED -> {
                            connectionAttempted = true
                            enteringPassword = false
                        }
                        RememberedCoffeeConnection.PASSWORD_REQUIRED -> {
                            enteringPassword = true
                        }
                        RememberedCoffeeConnection.BLOCKED -> {
                            scanError.text = active.snapshot.messageForDisplay { id, args -> host.getString(id, *args) }
                                .ifBlank { host.getString(R.string.coffee_connection_blocked_hint) }
                            scanError.visibility = View.VISIBLE
                        }
                    }
                } else {
                    passwordInput.text.clear()
                    passwordError.visibility = View.GONE
                    enteringPassword = true
                }
                render(active)
            }
        }
        row.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(connect, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(10) })
        return row
    }

    private fun renderPassword() {
        val suffix = selectedAddress?.filter(Char::isLetterOrDigit)?.takeLast(4).orEmpty()
        val label = listOfNotNull(selectedName?.takeIf { it.isNotBlank() },
            suffix.takeIf { it.isNotBlank() }?.let { host.getString(R.string.settings_device_address_suffix, it) })
            .joinToString(" · ")
        passwordDeviceChip.text = label.ifBlank { host.getString(R.string.home_coffee) }
        setFooter(
            primaryLabel = host.getString(R.string.coffee_guide_password_submit),
            onPrimary = { submitPassword() },
            secondaryLabel = host.getString(R.string.coffee_guide_back_to_scan),
            onSecondary = {
                passwordInput.text.clear()
                passwordError.visibility = View.GONE
                enteringPassword = false
                connectionAttempted = false
                triggerScan()
                render(host.currentService)
            },
        )
    }

    private fun renderFailure(authFailed: Boolean) {
        val suffix = selectedAddress?.filter(Char::isLetterOrDigit)?.takeLast(4).orEmpty()
        val label = listOfNotNull(selectedName?.takeIf { it.isNotBlank() },
            suffix.takeIf { it.isNotBlank() }?.let { host.getString(R.string.settings_device_address_suffix, it) })
            .joinToString(" · ")
        authFailedDevice.text = label
        authFailedDevice.visibility = if (label.isBlank()) View.GONE else View.VISIBLE
        authFailedTitle.text = host.getString(if (authFailed) R.string.coffee_guide_auth_failed_title
            else R.string.coffee_guide_connect_failed_title)
        authFailedBody.text = host.getString(if (authFailed) R.string.coffee_guide_auth_failed_body
            else R.string.coffee_guide_connect_failed_body)
        if (!authFailed) {
            setFooter(
                primaryLabel = host.getString(R.string.ux_coffee_retry_connect),
                onPrimary = {
                    val addr = selectedAddress
                    val active = host.currentService
                    if (addr != null && active != null) {
                        when (active.connectRememberedCoffee(addr)) {
                            RememberedCoffeeConnection.STARTED -> {
                                connectionAttempted = true
                                enteringPassword = false
                            }
                            RememberedCoffeeConnection.PASSWORD_REQUIRED -> {
                                passwordInput.text.clear()
                                passwordError.visibility = View.GONE
                                enteringPassword = true
                            }
                            RememberedCoffeeConnection.BLOCKED -> {
                                authFailedBody.text = active.snapshot.messageForDisplay { id, args -> host.getString(id, *args) }
                                    .ifBlank { host.getString(R.string.coffee_connection_blocked_hint) }
                            }
                        }
                        render(active)
                    } else {
                        enteringPassword = false
                        connectionAttempted = false
                        triggerScan()
                        render(host.currentService)
                    }
                },
                secondaryLabel = host.getString(R.string.coffee_guide_change_device),
                onSecondary = {
                    enteringPassword = false
                    connectionAttempted = false
                    triggerScan()
                    render(host.currentService)
                },
            )
            return
        }
        setFooter(
            primaryLabel = host.getString(R.string.coffee_guide_password_reenter),
            onPrimary = {
                if (selectedAddress != null) {
                    passwordInput.text.clear()
                    passwordError.visibility = View.GONE
                    enteringPassword = true
                    render(host.currentService)
                } else {
                    enteringPassword = false
                    connectionAttempted = false
                    triggerScan()
                    render(host.currentService)
                }
            },
            secondaryLabel = host.getString(R.string.coffee_guide_change_device),
            onSecondary = {
                enteringPassword = false
                connectionAttempted = false
                triggerScan()
                render(host.currentService)
            },
        )
    }

    private fun renderConnected() {
        setFooter(
            primaryLabel = host.getString(R.string.coffee_guide_done),
            onPrimary = { dismiss() },
        )
    }

    fun dismiss() {
        helpDialog?.dismiss()
        helpDialog = null
        dialog?.dismiss()
        dialog = null
    }
}
