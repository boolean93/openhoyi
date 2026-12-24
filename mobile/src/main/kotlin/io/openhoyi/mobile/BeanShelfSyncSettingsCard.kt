package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface BeanShelfSyncSettingsHandle {
    fun close()
}

internal interface BeanShelfSyncCardBinder {
    fun attach(
        activity: ThemedActivity,
        parent: LinearLayout,
        visual: SettingsVisualStyle,
        trackDialog: (AlertDialog) -> Unit = { (activity as? MainActivity)?.trackDialog(it) },
    ): BeanShelfSyncSettingsHandle
}

internal val beanShelfSyncCardBinder: BeanShelfSyncCardBinder = object : BeanShelfSyncCardBinder {
    override fun attach(
        activity: ThemedActivity,
        parent: LinearLayout,
        visual: SettingsVisualStyle,
        trackDialog: (AlertDialog) -> Unit,
    ): BeanShelfSyncSettingsHandle = BeanShelfSyncSettingsCard(activity, parent, visual, trackDialog)
}

/**
 * BeanShelf LAN Sync server controls, IP:Port fallback copy, 6-digit dynamic PIN +
 * countdown + offline pairing QR, pending pair request approval/rejection, paired devices list,
 * and last sync summary. Collapses to a concise explanation when disabled.
 */
internal class BeanShelfSyncSettingsCard(
    private val activity: ThemedActivity,
    parent: LinearLayout,
    visual: SettingsVisualStyle,
    private val trackDialog: (AlertDialog) -> Unit = { (activity as? MainActivity)?.trackDialog(it) },
) : BeanShelfSyncSettingsHandle {
    private val style = visual.palette
    private val owner = (activity.application as MobileApplication).beanShelfSync
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val tickHandler = Handler(Looper.getMainLooper())

    private val card = style.column("settings/sync/card").apply {
        markSettingsGroupMaterial(style)
        setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
    }
    private val masterSwitch: HoyiSwitch
    private val statusDotHost = LinearLayout(activity).apply { gravity = Gravity.CENTER }
    private val statusText = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/status-text")
    private val envBadge = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/env-badge").apply {
        setPadding(style.dp(8), style.dp(2), style.dp(8), style.dp(2))
        background = style.shape(style.selected, outline = true, radius = 999)
        fontFeatureSettings = "tnum"
    }
    private val mdnsText = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/mdns-status", secondary = true)
    private val errorLine = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/error").apply {
        setTextColor(activity.getColor(R.color.mobile_danger))
        visibility = View.GONE
    }
    private val pendingContainer = style.column("settings/sync/pending-container").apply { visibility = View.GONE }
    private val endpointBox = style.column("settings/sync/endpoint-box").apply {
        background = style.shape(style.page, outline = true, radius = 12)
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val endpointValue = style.text("", TaskProductVisualStyle.body, "settings/sync/endpoint-value").apply {
        fontFeatureSettings = "tnum"
    }
    private val copyBtn = style.button(Button(activity), outline = true).apply {
        tag = "settings/sync/copy-endpoint"
        text = activity.getString(R.string.beanshelf_sync_copy_endpoint)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
        HomeVisualIcon.buttonIcon(this, "copy", iconSizeDp = 18, gapDp = 6)
    }
    private val copyFeedback = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/copy-feedback").apply {
        setTextColor(style.accent)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val pairingBox = style.column("settings/sync/pairing-box").apply {
        background = style.shape(style.page, outline = true, radius = 12)
        setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val pinDisplay = style.text("", TaskProductVisualStyle.Type(28, 700, 34), "settings/sync/pin-value").apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.14f
    }
    private val pinCountdown = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/pin-countdown", secondary = true).apply {
        fontFeatureSettings = "tnum"
    }
    private val qrPx = style.dp(124)
    private val qrFrame = LinearLayout(activity).apply {
        gravity = Gravity.CENTER
        setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
        background = style.shape(Color.WHITE, outline = true, radius = 10)
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val qrImage = ImageView(activity).apply {
        tag = "settings/sync/qr-image"
        contentDescription = activity.getString(R.string.beanshelf_sync_qr_desc)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val pairedList = style.column("settings/sync/paired-list")
    private val lastSyncText = style.text("", TaskProductVisualStyle.auxiliary, "settings/sync/last-sync", secondary = true)
    private val offBanner = style.text(
        activity.getString(R.string.device_hub_beanshelf_off_banner),
        TaskProductVisualStyle.auxiliary,
        "settings/sync/off-banner",
    ).apply {
        background = style.shape(style.selected, outline = true, radius = 12)
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val enabledContent = style.column("settings/sync/enabled-content")
    private val refreshBtn = style.button(Button(activity), outline = true).apply {
        tag = "settings/sync/refresh-broadcast"
        text = activity.getString(R.string.beanshelf_sync_refresh_action)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
        HomeVisualIcon.buttonIcon(this, "retry", iconSizeDp = 18, gapDp = 6)
    }

    private val observerKey = "settings-sync-card-${System.identityHashCode(card)}"
    private var updatingToggle = false
    private var latestState: BeanShelfSyncOwner.UiState? = null
    private var lastQrUri: String? = null
    private var currentQrBitmap: Bitmap? = null
    private var autoPinEnsured = false
    private var currentEndpoint: String = ""

    private val ticker = object : Runnable {
        override fun run() {
            val snap = latestState
            if (snap != null && snap.running) {
                updatePinCountdown(snap)
                tickHandler.postDelayed(this, 1000L)
            }
        }
    }

    init {
        style.add(parent, card)

        val toggleRow = style.row("settings/sync/toggle-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(52)
        }
        val titleCol = style.column()
        style.add(titleCol, style.text(activity.getString(R.string.beanshelf_sync_toggle_title), TaskProductVisualStyle.body))
        style.add(
            titleCol,
            style.text(
                activity.getString(R.string.beanshelf_sync_subtitle),
                TaskProductVisualStyle.auxiliary,
                "settings/sync/subtitle",
                secondary = true,
            ),
            2,
        )
        masterSwitch = HoyiSwitch(activity).apply {
            tag = "product/settings/sync/enabled"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = activity.getString(R.string.beanshelf_sync_toggle_title)
            setOnCheckedChangeListener { _, checked -> onMasterToggleChanged(checked) }
        }
        toggleRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        toggleRow.addView(masterSwitch, LinearLayout.LayoutParams(-2, -2))
        card.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

        val statusRow = style.row("settings/sync/status-row").apply { gravity = Gravity.CENTER_VERTICAL }
        statusRow.addView(statusDotHost, LinearLayout.LayoutParams(style.dp(10), style.dp(10)).apply { marginEnd = style.dp(8) })
        statusRow.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        statusRow.addView(envBadge, LinearLayout.LayoutParams(-2, -2))
        card.addView(statusRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        style.add(card, mdnsText, 4)
        style.add(card, errorLine, 6)
        style.add(card, offBanner, 10)
        card.addView(enabledContent, LinearLayout.LayoutParams(-1, -2))
        enabledContent.addView(pendingContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        val endpointRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val endpointTextCol = style.column()
        style.add(
            endpointTextCol,
            style.text(activity.getString(R.string.beanshelf_sync_endpoint_label), TaskProductVisualStyle.auxiliary, secondary = true),
        )
        style.add(endpointTextCol, endpointValue, 2)
        copyBtn.setOnClickListener { copyCurrentEndpoint() }
        endpointRow.addView(endpointTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        endpointRow.addView(copyBtn, LinearLayout.LayoutParams(-2, -2))
        endpointBox.addView(endpointRow, LinearLayout.LayoutParams(-1, -2))
        style.add(endpointBox, copyFeedback, 4)
        enabledContent.addView(endpointBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        style.add(pairingBox, style.text(activity.getString(R.string.beanshelf_sync_pin_title), TaskProductVisualStyle.action))
        style.add(
            pairingBox,
            style.text(activity.getString(R.string.beanshelf_sync_pin_hint), TaskProductVisualStyle.auxiliary, secondary = true),
            2,
        )
        val pairingRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val pinCol = style.column()
        val refreshPinBtn = style.button(Button(activity), outline = true).apply {
            tag = "settings/sync/refresh-pin"
            text = activity.getString(R.string.beanshelf_sync_pin_refresh)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            HomeVisualIcon.buttonIcon(this, "retry", iconSizeDp = 18, gapDp = 6)
            setOnClickListener { owner.rotatePairingPin() }
        }
        style.add(pinCol, pinDisplay, 6)
        style.add(pinCol, pinCountdown, 4)
        pinCol.addView(refreshPinBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(8) })

        qrFrame.addView(qrImage, LinearLayout.LayoutParams(qrPx, qrPx))
        pairingRow.addView(pinCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        pairingRow.addView(qrFrame, LinearLayout.LayoutParams(-2, -2))
        pairingBox.addView(pairingRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        enabledContent.addView(pairingBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        style.divider(enabledContent, 12, 10)
        style.add(enabledContent, style.text(activity.getString(R.string.beanshelf_sync_paired_title), TaskProductVisualStyle.action))
        enabledContent.addView(pairedList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

        style.divider(enabledContent, 10, 10)
        style.add(enabledContent, lastSyncText)
        refreshBtn.setOnClickListener { owner.refreshNetworkAndBroadcast() }
        enabledContent.addView(refreshBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        owner.observe(observerKey, ::renderState)
    }

    override fun close() {
        tickHandler.removeCallbacks(ticker)
        owner.unobserve(observerKey)
        currentQrBitmap?.recycle()
        currentQrBitmap = null
    }

    private fun onMasterToggleChanged(checked: Boolean) {
        if (!updatingToggle) {
            owner.setEnabled(checked)
        }
    }

    private fun copyCurrentEndpoint() {
        val endpoint = currentEndpoint
        if (endpoint.isBlank()) return
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("OpenHOYI BeanShelf Sync", endpoint))
        copyFeedback.text = activity.getString(R.string.beanshelf_sync_copied_endpoint, endpoint)
        copyFeedback.visibility = View.VISIBLE
    }

    private fun updatePinCountdown(state: BeanShelfSyncOwner.UiState) {
        val pin = state.activePin
        val expires = state.activePinExpiresAtMs
        val now = System.currentTimeMillis()
        if (pin.isNullOrBlank()) {
            pinDisplay.text = "— — —  — — —"
            pinCountdown.text = activity.getString(R.string.beanshelf_sync_pin_empty)
        } else {
            pinDisplay.text = if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin
            val remainingSec = ((expires - now + 999L) / 1000L).toInt()
            pinCountdown.text = if (remainingSec > 0) {
                activity.getString(R.string.beanshelf_sync_pin_countdown, remainingSec)
            } else {
                activity.getString(R.string.beanshelf_sync_pin_expired)
            }
        }
    }

    private fun renderQr(uri: String?) {
        if (uri.isNullOrBlank()) {
            lastQrUri = null
            qrFrame.visibility = View.GONE
            return
        }
        if (uri == lastQrUri) {
            qrFrame.visibility = View.VISIBLE
            return
        }
        val bitmap = runCatching { renderQrBitmap(CurveQrMatrix.encode(uri), qrPx) }.getOrNull()
        if (bitmap != null) {
            lastQrUri = uri
            qrImage.setImageBitmap(bitmap)
            currentQrBitmap?.recycle()
            currentQrBitmap = bitmap
            qrFrame.visibility = View.VISIBLE
        } else {
            qrFrame.visibility = View.GONE
        }
    }

    private fun renderPendingRequests(state: BeanShelfSyncOwner.UiState) {
        pendingContainer.removeAllViews()
        if (state.pendingPairRequests.isEmpty()) {
            pendingContainer.visibility = View.GONE
            return
        }
        pendingContainer.visibility = View.VISIBLE
        state.pendingPairRequests.forEachIndexed { idx, req ->
            val banner = style.column("settings/sync/pending/$idx").apply {
                background = style.shape(style.selected, outline = true, radius = 12)
                setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
                keepOwnBackdropTreatment()
            }
            style.add(banner, style.text(activity.getString(R.string.beanshelf_sync_pending_title), TaskProductVisualStyle.action))
            val devName = req.clientDeviceName.ifBlank { req.clientId }
            style.add(
                banner,
                style.text(
                    activity.getString(R.string.beanshelf_sync_pending_body, devName, req.confirmationPin),
                    TaskProductVisualStyle.body,
                ),
                4,
            )
            val btnRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
            val approveBtn = style.button(Button(activity), primary = true).apply {
                tag = "settings/sync/pending/approve/${req.pairSessionId}"
                text = activity.getString(R.string.beanshelf_sync_pending_approve)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { owner.approvePairing(req.pairSessionId) }
            }
            val rejectBtn = style.button(Button(activity), outline = true).apply {
                tag = "settings/sync/pending/reject/${req.pairSessionId}"
                text = activity.getString(R.string.beanshelf_sync_pending_reject)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { owner.rejectPairing(req.pairSessionId) }
            }
            btnRow.addView(approveBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            btnRow.addView(rejectBtn, LinearLayout.LayoutParams(0, -2, 1f))
            banner.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            pendingContainer.addView(
                banner,
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = style.dp(8) },
            )
        }
    }

    private fun renderPairedDevices(state: BeanShelfSyncOwner.UiState) {
        pairedList.removeAllViews()
        if (state.pairedDevices.isEmpty()) {
            style.add(
                pairedList,
                style.text(
                    activity.getString(R.string.beanshelf_sync_paired_empty),
                    TaskProductVisualStyle.auxiliary,
                    "settings/sync/paired-empty",
                    secondary = true,
                ),
            )
            return
        }
        state.pairedDevices.forEachIndexed { idx, device ->
            val row = style.row("settings/sync/paired/${device.clientId}").apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(6), 0, style.dp(6))
            }
            val infoCol = style.column()
            style.add(infoCol, style.text(device.deviceName, TaskProductVisualStyle.body))
            val syncLine = if (device.lastSyncMs > 0L) {
                val ts = timeFormat.format(Date(device.lastSyncMs))
                val base = activity.getString(R.string.beanshelf_sync_paired_last_sync, ts)
                if (device.lastSyncSummary.isNotBlank()) "$base · ${device.lastSyncSummary}" else base
            } else {
                activity.getString(R.string.beanshelf_sync_paired_never_synced)
            }
            style.add(infoCol, style.text(syncLine, TaskProductVisualStyle.auxiliary, secondary = true), 2)
            val unpairBtn = style.button(Button(activity), primary = false, outline = false).apply {
                tag = "settings/sync/unpair/${device.clientId}"
                text = activity.getString(R.string.beanshelf_sync_unpair)
                setTextColor(activity.getColor(R.color.mobile_danger))
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { confirmUnpair(device) }
            }
            row.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            row.addView(unpairBtn, LinearLayout.LayoutParams(-2, -2))
            pairedList.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = style.dp(4) },
            )
        }
    }

    private fun confirmUnpair(device: BeanShelfSyncOwner.PairedDeviceUi) {
        val confirm = AlertDialog.Builder(activity)
            .setTitle(R.string.beanshelf_sync_unpair_title)
            .setMessage(activity.getString(R.string.beanshelf_sync_unpair_message, device.deviceName))
            .setNegativeButton(R.string.beans_cancel, null)
            .setPositiveButton(R.string.beanshelf_sync_unpair) { _, _ ->
                owner.unpairDevice(device.clientId)
            }
            .create()
        trackDialog(AppDialog.show(confirm))
    }

    private fun renderState(state: BeanShelfSyncOwner.UiState) {
        latestState = state
        updatingToggle = true
        if (masterSwitch.isChecked != state.enabled) {
            masterSwitch.isChecked = state.enabled
        }
        updatingToggle = false

        statusDotHost.removeAllViews()
        val dotColor = if (state.running) style.accent else ColorUtils.setAlphaComponent(style.muted, 140)
        statusDotHost.addView(HomeVisualIcon(activity, "statusDot", dotColor), LinearLayout.LayoutParams(style.dp(10), style.dp(10)))
        statusText.text = activity.getString(
            if (state.running) R.string.beanshelf_sync_status_running else R.string.beanshelf_sync_status_stopped,
        )
        val displayPort = if (state.boundPort > 0) state.boundPort else beanShelfSyncDefaultPort(state.serverAppId, BuildConfig.MOCK_MODE)
        envBadge.text = activity.getString(
            if (BuildConfig.MOCK_MODE || state.serverAppId.endsWith(".mock")) {
                R.string.beanshelf_sync_env_mock
            } else {
                R.string.beanshelf_sync_env_formal
            },
            displayPort,
        )

        mdnsText.visibility = if (state.running) View.VISIBLE else View.GONE
        mdnsText.text = if (state.nsdRegistered && state.nsdServiceName.isNotBlank()) {
            activity.getString(R.string.beanshelf_sync_mdns_online, state.nsdServiceName)
        } else {
            activity.getString(R.string.beanshelf_sync_mdns_offline)
        }

        if (!state.lastError.isNullOrBlank()) {
            errorLine.text = state.lastError
            errorLine.visibility = View.VISIBLE
        } else {
            errorLine.visibility = View.GONE
        }

        val showExpanded = state.enabled || state.running || state.pendingPairRequests.isNotEmpty()
        offBanner.visibility = if (showExpanded) View.GONE else View.VISIBLE
        enabledContent.visibility = if (showExpanded) View.VISIBLE else View.GONE

        renderPendingRequests(state)

        if (state.running && state.boundPort > 0) {
            endpointBox.visibility = View.VISIBLE
            pairingBox.visibility = View.VISIBLE
            val lan = state.lanIp
            currentEndpoint = if (!lan.isNullOrBlank()) "$lan:${state.boundPort}" else "127.0.0.1:${state.boundPort}"
            endpointValue.text = if (!lan.isNullOrBlank()) {
                currentEndpoint
            } else {
                activity.getString(R.string.beanshelf_sync_endpoint_unavailable, state.boundPort)
            }

            if (state.activePin.isNullOrBlank() && !autoPinEnsured) {
                autoPinEnsured = true
                owner.ensurePairingPin()
            }
            updatePinCountdown(state)
            renderQr(state.pairingQrUri)
            tickHandler.removeCallbacks(ticker)
            tickHandler.postDelayed(ticker, 1000L)
        } else {
            autoPinEnsured = false
            currentEndpoint = ""
            endpointBox.visibility = View.GONE
            pairingBox.visibility = View.GONE
            copyFeedback.visibility = View.GONE
            tickHandler.removeCallbacks(ticker)
        }

        renderPairedDevices(state)

        lastSyncText.text = if (state.lastSyncAtMs > 0L) {
            val ts = timeFormat.format(Date(state.lastSyncAtMs))
            activity.getString(
                R.string.beanshelf_sync_last_sync_summary,
                ts,
                state.lastSyncSummary.ifBlank { activity.getString(R.string.beanshelf_sync_status_running) },
            )
        } else {
            activity.getString(R.string.beanshelf_sync_last_sync_none)
        }
        refreshBtn.isEnabled = state.enabled
    }

    companion object {
        private fun renderQrBitmap(matrix: CurveQrMatrix, targetPx: Int): Bitmap {
            val quiet = 2
            val totalModules = matrix.size + quiet * 2
            val cellPx = (targetPx / totalModules).coerceAtLeast(2)
            val sizePx = cellPx * totalModules
            val pixels = IntArray(sizePx * sizePx) { Color.WHITE }
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (!matrix.get(x, y)) continue
                    val startX = (x + quiet) * cellPx
                    val startY = (y + quiet) * cellPx
                    for (dy in 0 until cellPx) {
                        val rowOffset = (startY + dy) * sizePx + startX
                        for (dx in 0 until cellPx) {
                            pixels[rowOffset + dx] = Color.BLACK
                        }
                    }
                }
            }
            return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
        }
    }
}
