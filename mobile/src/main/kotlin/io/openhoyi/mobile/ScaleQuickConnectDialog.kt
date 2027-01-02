package io.openhoyi.mobile

import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.openhoyi.session.DeviceConnectionGate
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ScaleSelectionPolicy

/**
 * 1-step in-place Bluetooth scale connect dialog launched from ScaleFragment so users stay on
 * the Scale page and ongoing weighing/dose-capture callbacks are never interrupted.
 */
internal class ScaleQuickConnectDialog(
    private val host: MainActivity,
    private val onFinished: () -> Unit = {},
) {
    private val style = TaskProductVisualStyle(host)
    private val app get() = host.application as MobileApplication
    private val scanOwnerToken = Any()
    private var dialog: AlertDialog? = null
    private var renderedKey = ""
    private var localError: String? = null
    private var latestService: MobileService? = null
    private val observer: (MobileService?) -> Unit = { svc ->
        latestService = svc
        render(svc)
    }

    private lateinit var rememberedRow: LinearLayout
    private lateinit var cooldownLabel: TextView
    private lateinit var reconnectRememberedBtn: Button
    private lateinit var spinner: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var rescanBtn: Button
    private lateinit var prereqBar: LinearLayout
    private lateinit var candidatesHost: LinearLayout

    fun show() {
        val body = style.column("scale/quick-connect/body").apply {
            setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(12))
        }
        style.add(
            body,
            style.text(
                host.getString(R.string.ux_scale_quick_connect_hint),
                TaskProductVisualStyle.auxiliary,
                "scale/quick-connect/hint",
                secondary = true,
            ),
        )

        rememberedRow = style.column("scale/quick-connect/remembered").apply {
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            background = style.shape(style.page, outline = true, radius = 12)
            visibility = View.GONE
        }
        cooldownLabel = style.text("", TaskProductVisualStyle.auxiliary, "scale/quick-connect/cooldown", secondary = true).apply {
            visibility = View.GONE
        }
        reconnectRememberedBtn = style.button(Button(host), primary = true).apply {
            tag = "scale/quick-connect/reconnect-remembered"
            text = host.getString(R.string.ux_scale_primary_reconnect)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                app.autoConnect.clearPause(DeviceRole.BOOKOO)
                host.reconnectScale()
                dismiss()
            }
        }
        style.add(rememberedRow, cooldownLabel)
        style.add(rememberedRow, reconnectRememberedBtn, 6)
        style.add(body, rememberedRow, 10)

        spinner = ProgressBar(host).apply { visibility = View.GONE }
        statusText = style.text("", TaskProductVisualStyle.auxiliary, "scale/quick-connect/status", secondary = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        rescanBtn = style.button(Button(host), outline = true).apply {
            tag = "scale/quick-connect/rescan"
            text = host.getString(R.string.home_scan)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            setOnClickListener { triggerScan() }
        }
        val statusRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(spinner, LinearLayout.LayoutParams(style.dp(20), style.dp(20)).apply { marginEnd = style.dp(8) })
            addView(statusText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(rescanBtn, LinearLayout.LayoutParams(-2, -2))
        }
        style.add(body, statusRow, 10)

        prereqBar = CoffeeTroubleshootCard.buildQuickFixes(
            style = style,
            tagPrefix = "scale/quick-connect/prereq",
            onEnableBluetooth = { host.requestEnableBluetoothForWizard() },
            onOpenLocation = { host.openLocationSettings() },
            onOpenAppSettings = { host.openAppPermissionSettings() },
        ).apply { visibility = View.GONE }
        style.add(body, prereqBar, 8)

        candidatesHost = style.column("scale/quick-connect/candidates")
        style.add(body, candidatesHost, 8)

        val scroll = ScrollView(host).apply {
            addView(body, LinearLayout.LayoutParams(-1, -2))
        }
        val built = AlertDialog.Builder(host)
            .setTitle(R.string.ux_scale_quick_connect_title)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        built.setOnDismissListener {
            host.removeServiceObserver(observer)
            latestService?.endDeviceSelection()
            dialog = null
            onFinished()
        }
        dialog = built
        AppDialog.show(built, styleCustomBody = false, maxWidthDp = 520)
        host.trackDialog(built)
        host.observeService(observer)
        latestService?.beginDeviceSelection()
        triggerScan()
    }

    private fun triggerScan() {
        localError = null
        renderedKey = ""
        val svc = latestService ?: host.currentService
        if (svc != null && (svc.manualShotActive || !DeviceConnectionGate.mayChangeScale(svc.shotState))) {
            localError = host.getString(R.string.scale_active_guard)
            render(svc)
            return
        }
        val prereq = host.coffeeConnectionPrereq()
        if (prereq != CoffeeConnectionGuidance.Prereq.READY) {
            render(svc)
            return
        }
        if (!host.ensureServiceForScan(scanOwnerToken)) {
            localError = host.getString(R.string.home_bind_failed)
        }
        render(latestService ?: host.currentService)
    }

    private fun render(service: MobileService?) {
        if (dialog?.isShowing != true || !::candidatesHost.isInitialized) return
        val snapshot = service?.snapshot
        if (snapshot?.scaleState == DeviceState.READY) {
            dismiss()
            return
        }
        val prefs = host.getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val remembered = ScaleSelectionPolicy.remembered(
            prefs.getString("scale", null),
            prefs.getString("scaleProtocol", null),
        )?.takeIf { BluetoothAdapter.checkBluetoothAddress(it.address) }
        val paused = app.autoConnect.paused(DeviceRole.BOOKOO)
        val remainingMs = app.autoConnect.remainingPauseMs(DeviceRole.BOOKOO)
        rememberedRow.visibility = if (remembered != null) View.VISIBLE else View.GONE
        if (remembered != null) {
            if (paused) {
                cooldownLabel.text = remainingMs?.let {
                    host.getString(R.string.ux_scale_cooldown_countdown, ScaleCooldownPresentation.formatRemaining(it))
                } ?: host.getString(R.string.ux_scale_cooldown_paused)
                cooldownLabel.visibility = View.VISIBLE
                reconnectRememberedBtn.text = host.getString(R.string.ux_scale_reconnect_now)
            } else {
                cooldownLabel.visibility = View.GONE
                reconnectRememberedBtn.text = host.getString(R.string.ux_scale_primary_reconnect)
            }
        }

        val prereq = host.coffeeConnectionPrereq()
        prereqBar.visibility = if (prereq != CoffeeConnectionGuidance.Prereq.READY) View.VISIBLE else View.GONE

        val scanning = snapshot?.scanning == true
        spinner.visibility = if (scanning) View.VISIBLE else View.GONE
        rescanBtn.isEnabled = !scanning
        val scales = snapshot?.candidates.orEmpty().filter { it.candidateRole == DeviceRole.BOOKOO }
        val displayMsg = when {
            !localError.isNullOrBlank() -> localError.orEmpty()
            scanning -> host.getString(R.string.settings_device_nearby_hint)
            snapshot?.nearbyScanPhase == NearbyScanPhase.FAILED ->
                snapshot.nearbyScanFailure?.render { id, args -> host.getString(id, *args) }.orEmpty()
            snapshot?.nearbyScanPhase == NearbyScanPhase.COMPLETE && scales.isEmpty() ->
                host.getString(R.string.device_hub_scan_dialog_empty)
            else -> host.getString(R.string.settings_device_nearby_hint)
        }
        if (statusText.text.toString() != displayMsg) statusText.text = displayMsg

        val key = scales.joinToString("|") { "${it.address}:${it.scaleProtocolId}:${it.advertisedName}" } + "|$scanning|${snapshot?.scaleState}"
        if (key == renderedKey) return
        renderedKey = key
        candidatesHost.removeAllViews()
        scales.forEach { candidate ->
            val card = style.row("scale/quick-connect/candidate/${candidate.address}").apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                background = style.shape(style.page, outline = true, radius = 12)
            }
            val words = style.column()
            style.add(words, style.text(candidate.advertisedName, TaskProductVisualStyle.body))
            style.add(words, style.text(candidate.address, TaskProductVisualStyle.auxiliary, secondary = true), 2)
            val tags = ScaleCapabilityPresentation.tagsForProtocol(candidate.scaleProtocolId)
            if (tags.isNotEmpty()) {
                style.add(words, ScaleCapabilityPresentation.buildChipStrip(host, style, tags), 4)
            }
            val connectBtn = style.button(Button(host), primary = true).apply {
                tag = "scale/quick-connect/connect/${candidate.address}"
                text = host.getString(R.string.home_connect)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
                setOnClickListener {
                    val svc = latestService ?: host.currentService ?: return@setOnClickListener
                    val protocol = candidate.scaleProtocolId ?: if (BuildConfig.MOCK_MODE) {
                        io.openhoyi.session.BookooScaleProtocolAdapter.id
                    } else null
                    if (protocol != null) {
                        app.autoConnect.clearPause(DeviceRole.BOOKOO)
                        svc.connectScale(candidate.address, protocol)
                        dismiss()
                    } else {
                        localError = host.getString(R.string.scale_protocol_unsupported)
                        render(svc)
                    }
                }
            }
            card.addView(words, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            card.addView(connectBtn, LinearLayout.LayoutParams(-2, -2))
            style.add(candidatesHost, card, 8)
        }
    }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }
}
