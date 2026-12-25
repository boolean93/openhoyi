package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface BeanShelfSyncSettingsHandle {
    fun close()
    fun setPhotoMode(photo: Boolean) {}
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
 * v3 BeanShelf LAN Sync detail pane:
 * - Frameless Hero (`豆仓同步` + quiet status dot & inline `运行中 · IP:Port` + lightweight `复制` + right switch)
 * - No debug mDNS line, no redundant port pills, no nested gray boxes inside cards
 * - Pending pairing approvals pinned at top; single-layer clean card for PIN/QR + paired devices + footer
 */
internal class BeanShelfSyncSettingsCard(
    private val activity: ThemedActivity,
    parent: LinearLayout,
    visual: SettingsVisualStyle,
    private val trackDialog: (AlertDialog) -> Unit = { (activity as? MainActivity)?.trackDialog(it) },
) : BeanShelfSyncSettingsHandle {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(activity)
    private val owner = (activity.application as MobileApplication).beanShelfSync
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val tickHandler = Handler(Looper.getMainLooper())

    private val heroIconTile: FrameLayout
    private val masterSwitch: HoyiSwitch
    private val statusIndicator = DeviceHubChrome.statusIndicator(activity, style, "settings/sync/status-text")
    private val endpointLine: SettingsWrappingActions
    private val endpointText = style.text("", TaskProductVisualStyle.Type(13, 400, 19), "settings/sync/endpoint-value", secondary = true).apply {
        fontFeatureSettings = "tnum"
    }
    private val heroSubView = style.text(
        activity.getString(R.string.device_hub_beanshelf_hero_sub),
        TaskProductVisualStyle.Type(13, 400, 19),
        "settings/sync/subtitle",
        secondary = true,
    )
    private val copyBtn = DeviceHubChrome.ghostButton(activity, style, "settings/sync/copy-endpoint").apply {
        text = activity.getString(R.string.device_hub_lan_copy)
        setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
        visibility = View.GONE
    }
    private val copyFeedback = style.text("", TaskProductVisualStyle.Type(12, 400, 17), "settings/sync/copy-feedback").apply {
        setTextColor(style.accent)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(style.dp(2), 0, style.dp(2), style.dp(6))
        visibility = View.GONE
    }
    private val errorLine = DeviceHubChrome.warningBanner(style, warning, "settings/sync/error", isDanger = true).apply {
        visibility = View.GONE
    }
    private val pendingContainer = style.column("settings/sync/pending-container").apply { visibility = View.GONE }

    private val mainCard = DeviceHubChrome.cleanCard(style, "settings/sync/card", photo = false)
    private val offRow = style.column("settings/sync/off-banner").apply {
        setPadding(0, style.dp(12), 0, style.dp(12))
        visibility = View.GONE
    }
    private val enabledContent = style.column("settings/sync/enabled-content")

    private val pairingSection = style.column("settings/sync/pairing-box").apply {
        setPadding(0, style.dp(12), 0, style.dp(12))
        visibility = View.GONE
    }
    private val pairingDivider: View
    private val pinDisplay = style.text("", TaskProductVisualStyle.Type(28, 700, 34), "settings/sync/pin-value").apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.14f
    }
    private val pinCountdown = style.text("", TaskProductVisualStyle.Type(12, 400, 17), "settings/sync/pin-countdown", secondary = true).apply {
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
    private val lastSyncText = style.text("", TaskProductVisualStyle.Type(12, 400, 17), "settings/sync/last-sync", secondary = true)
    private val refreshBtn = DeviceHubChrome.ghostButton(activity, style, "settings/sync/refresh-broadcast").apply {
        text = activity.getString(R.string.device_hub_lan_refresh)
    }
    private val refreshPinBtn = DeviceHubChrome.outlineButton(activity, style, "settings/sync/refresh-pin").apply {
        text = activity.getString(R.string.beanshelf_sync_pin_refresh)
    }

    private val observerKey = "settings-sync-card-${System.identityHashCode(mainCard)}"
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
        // Frameless Hero directly on workspace: 44dp icon tile + [Title + ● Status] + second-line endpoint/copy or subtitle + right switch
        heroIconTile = DeviceHubChrome.heroIconTile(activity, style, R.drawable.ic_device_bean_sync, photo = false)
        masterSwitch = HoyiSwitch(activity).apply {
            tag = "product/settings/sync/enabled"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = activity.getString(R.string.beanshelf_sync_toggle_title)
            setOnCheckedChangeListener { _, checked -> onMasterToggleChanged(checked) }
        }
        val titleLine = SettingsWrappingActions(activity, style.dp(10)).apply {
            tag = "settings/sync/status-row"
            centerRows = true
            addView(
                style.text(
                    activity.getString(R.string.device_hub_beanshelf_title),
                    TaskProductVisualStyle.Type(22, 700, 28),
                    "settings/sync/title",
                ),
            )
            addView(statusIndicator.row)
        }
        copyBtn.setOnClickListener { copyCurrentEndpoint() }
        endpointLine = SettingsWrappingActions(activity, style.dp(6)).apply {
            centerRows = true
            visibility = View.GONE
            addView(endpointText)
            addView(copyBtn)
        }
        val textCol = style.column().apply {
            addView(titleLine, LinearLayout.LayoutParams(-1, -2))
            addView(endpointLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
            style.add(this, heroSubView, 4)
        }
        val heroRow = style.row("settings/sync/toggle-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(2), style.dp(2), style.dp(2), style.dp(12))
            addView(heroIconTile, LinearLayout.LayoutParams(style.dp(44), style.dp(44)).apply { marginEnd = style.dp(12) })
            addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
            addView(masterSwitch, LinearLayout.LayoutParams(-2, -2))
        }
        parent.addView(heroRow, LinearLayout.LayoutParams(-1, -2))
        parent.addView(copyFeedback, LinearLayout.LayoutParams(-1, -2))
        style.add(parent, errorLine, 4)
        parent.addView(pendingContainer, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })

        // Single-layer clean card
        style.add(parent, mainCard, 4)

        style.add(offRow, style.text(activity.getString(R.string.device_hub_beanshelf_off_title), TaskProductVisualStyle.Type(15, 500, 21)))
        style.add(
            offRow,
            style.text(activity.getString(R.string.device_hub_beanshelf_off_banner), TaskProductVisualStyle.Type(12, 400, 17), secondary = true),
            3,
        )
        mainCard.addView(offRow, LinearLayout.LayoutParams(-1, -2))

        mainCard.addView(enabledContent, LinearLayout.LayoutParams(-1, -2))

        style.add(pairingSection, style.text(activity.getString(R.string.beanshelf_sync_pin_title), TaskProductVisualStyle.Type(15, 550, 21)))
        style.add(
            pairingSection,
            style.text(activity.getString(R.string.beanshelf_sync_pin_hint), TaskProductVisualStyle.Type(12, 400, 17), secondary = true),
            2,
        )
        val pairingRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val pinCol = style.column()
        refreshPinBtn.setOnClickListener { owner.rotatePairingPin() }
        style.add(pinCol, pinDisplay, 6)
        style.add(pinCol, pinCountdown, 4)
        pinCol.addView(refreshPinBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(10) })

        qrFrame.addView(qrImage, LinearLayout.LayoutParams(qrPx, qrPx))
        pairingRow.addView(pinCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        pairingRow.addView(qrFrame, LinearLayout.LayoutParams(-2, -2))
        pairingSection.addView(pairingRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        enabledContent.addView(pairingSection, LinearLayout.LayoutParams(-1, -2))

        pairingDivider = DeviceHubChrome.hairline(style, enabledContent)

        val pairedSection = style.column().apply { setPadding(0, style.dp(12), 0, style.dp(8)) }
        style.add(pairedSection, style.text(activity.getString(R.string.beanshelf_sync_paired_title), TaskProductVisualStyle.Type(15, 550, 21)))
        pairedSection.addView(pairedList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        enabledContent.addView(pairedSection, LinearLayout.LayoutParams(-1, -2))

        DeviceHubChrome.hairline(style, enabledContent)

        refreshBtn.setOnClickListener { owner.refreshNetworkAndBroadcast() }
        val footer = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(52)
            setPadding(0, style.dp(6), 0, style.dp(6))
            addView(lastSyncText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(refreshBtn, LinearLayout.LayoutParams(-2, -2))
        }
        enabledContent.addView(footer, LinearLayout.LayoutParams(-1, -2))

        owner.observe(observerKey, ::renderState)
    }

    override fun setPhotoMode(photo: Boolean) {
        DeviceHubChrome.applyHeroIconSurface(heroIconTile, style, photo)
        DeviceHubChrome.applyCardSurface(mainCard, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(copyBtn, activity, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(refreshBtn, activity, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(refreshPinBtn, activity, style, photo)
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
                background = GradientDrawable().apply {
                    setColor(warning.warningSurface)
                    cornerRadius = style.dp(14).toFloat()
                    setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
                }
                setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
                keepOwnBackdropTreatment()
            }
            style.add(
                banner,
                style.text(activity.getString(R.string.beanshelf_sync_pending_title), TaskProductVisualStyle.action).apply {
                    setTextColor(warning.warningInk)
                },
            )
            val devName = req.clientDeviceName.ifBlank { req.clientId }
            style.add(
                banner,
                style.text(
                    activity.getString(R.string.beanshelf_sync_pending_body, devName, req.confirmationPin),
                    TaskProductVisualStyle.auxiliary,
                ).apply { setTextColor(warning.warningInk) },
                4,
            )
            val btnRow = SettingsWrappingActions(activity, style.dp(8))
            val approveBtn = DeviceHubChrome.primaryButton(activity, style, "settings/sync/pending/approve/${req.pairSessionId}").apply {
                text = activity.getString(R.string.beanshelf_sync_pending_approve)
                setOnClickListener { owner.approvePairing(req.pairSessionId) }
            }
            val rejectBtn = DeviceHubChrome.outlineButton(activity, style, "settings/sync/pending/reject/${req.pairSessionId}").apply {
                text = activity.getString(R.string.beanshelf_sync_pending_reject)
                setOnClickListener { owner.rejectPairing(req.pairSessionId) }
            }
            btnRow.addView(approveBtn)
            btnRow.addView(rejectBtn)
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
                    TaskProductVisualStyle.Type(13, 400, 18),
                    "settings/sync/paired-empty",
                    secondary = true,
                ).apply { setPadding(0, style.dp(4), 0, style.dp(4)) },
            )
            return
        }
        state.pairedDevices.forEachIndexed { idx, device ->
            if (idx > 0) DeviceHubChrome.hairline(style, pairedList)
            val row = style.row("settings/sync/paired/${device.clientId}").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(52)
                setPadding(0, style.dp(8), 0, style.dp(8))
            }
            val infoCol = style.column()
            style.add(infoCol, style.text(device.deviceName, TaskProductVisualStyle.Type(14, 500, 20)))
            val syncLine = if (device.lastSyncMs > 0L) {
                val ts = timeFormat.format(Date(device.lastSyncMs))
                val base = activity.getString(R.string.beanshelf_sync_paired_last_sync, ts)
                if (device.lastSyncSummary.isNotBlank()) "$base · ${device.lastSyncSummary}" else base
            } else {
                activity.getString(R.string.beanshelf_sync_paired_never_synced)
            }
            style.add(infoCol, style.text(syncLine, TaskProductVisualStyle.Type(12, 400, 17), secondary = true), 2)
            val unpairBtn = DeviceHubChrome.ghostButton(activity, style, "settings/sync/unpair/${device.clientId}", danger = true).apply {
                text = activity.getString(R.string.beanshelf_sync_unpair)
                setOnClickListener { confirmUnpair(device) }
            }
            row.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            row.addView(unpairBtn, LinearLayout.LayoutParams(-2, -2))
            pairedList.addView(row, LinearLayout.LayoutParams(-1, -2))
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

        val running = state.running && state.boundPort > 0
        val lan = state.lanIp?.takeIf(String::isNotBlank)
        currentEndpoint = if (running) "${lan ?: "127.0.0.1"}:${state.boundPort}" else ""

        DeviceHubChrome.styleStatus(
            statusIndicator,
            activity,
            style,
            warning,
            activity.getString(if (running) R.string.device_hub_status_running else R.string.device_hub_status_off),
            if (running) DeviceHubChrome.StatusTone.LIVE else DeviceHubChrome.StatusTone.NEUTRAL,
            alwaysMutedText = !running,
        )
        endpointLine.visibility = if (running) View.VISIBLE else View.GONE
        heroSubView.visibility = if (running) View.GONE else View.VISIBLE
        if (running) DeviceHubChrome.updateText(endpointText, currentEndpoint)
        copyBtn.visibility = if (running) View.VISIBLE else View.GONE
        if (!running) copyFeedback.visibility = View.GONE

        if (!state.lastError.isNullOrBlank()) {
            errorLine.text = state.lastError
            errorLine.visibility = View.VISIBLE
        } else {
            errorLine.visibility = View.GONE
        }

        val showExpanded = state.enabled || state.running || state.pendingPairRequests.isNotEmpty()
        offRow.visibility = if (showExpanded) View.GONE else View.VISIBLE
        enabledContent.visibility = if (showExpanded) View.VISIBLE else View.GONE

        renderPendingRequests(state)

        if (running) {
            pairingSection.visibility = View.VISIBLE
            pairingDivider.visibility = View.VISIBLE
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
            pairingSection.visibility = View.GONE
            pairingDivider.visibility = View.GONE
            tickHandler.removeCallbacks(ticker)
        }

        renderPairedDevices(state)

        lastSyncText.text = if (state.lastSyncAtMs > 0L) {
            val ts = timeFormat.format(Date(state.lastSyncAtMs))
            activity.getString(
                R.string.beanshelf_sync_last_sync_summary,
                ts,
                state.lastSyncSummary.ifBlank { activity.getString(R.string.device_hub_status_running) },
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
