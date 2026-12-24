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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import io.openhoyi.mcp.OpenMcpScope
import io.openhoyi.mcp.OpenMcpServerHost
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface OpenMcpSettingsHandle {
    fun close()
}

internal interface OpenMcpCardBinder {
    fun attach(
        activity: ThemedActivity,
        parent: LinearLayout,
        visual: SettingsVisualStyle,
        trackDialog: (AlertDialog) -> Unit = { (activity as? MainActivity)?.trackDialog(it) },
    ): OpenMcpSettingsHandle
}

internal val openMcpCardBinder: OpenMcpCardBinder = object : OpenMcpCardBinder {
    override fun attach(
        activity: ThemedActivity,
        parent: LinearLayout,
        visual: SettingsVisualStyle,
        trackDialog: (AlertDialog) -> Unit,
    ): OpenMcpSettingsHandle = OpenMcpSettingsCard(activity, parent, visual, trackDialog)
}

/**
 * OpenMCP HTTP + SSE server controls. Independent toggle and port from BeanShelf LAN Sync;
 * supports both mDNS + 6-digit PIN pairing and manual Bearer Token / MCP JSON generation,
 * Scope management, external pending proposals inbox, and local write audit log.
 */
internal class OpenMcpSettingsCard(
    private val activity: ThemedActivity,
    parent: LinearLayout,
    private val visual: SettingsVisualStyle,
    private val trackDialog: (AlertDialog) -> Unit = { (activity as? MainActivity)?.trackDialog(it) },
) : OpenMcpSettingsHandle {
    private val style = visual.palette
    private val owner = (activity.application as MobileApplication).openMcp
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val tickHandler = Handler(Looper.getMainLooper())

    private val card = style.column("settings/mcp/card").apply {
        markSettingsGroupMaterial(style)
        setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
    }
    private val masterSwitch: HoyiSwitch
    private val statusDotHost = LinearLayout(activity).apply { gravity = Gravity.CENTER }
    private val statusText = style.text("", TaskProductVisualStyle.auxiliary, "settings/mcp/status-text")
    private val envBadge = style.text("", TaskProductVisualStyle.auxiliary, "settings/mcp/env-badge").apply {
        setPadding(style.dp(8), style.dp(2), style.dp(8), style.dp(2))
        background = style.shape(style.selected, outline = true, radius = 999)
        fontFeatureSettings = "tnum"
    }
    private val mdnsText = style.text("", TaskProductVisualStyle.auxiliary, "settings/mcp/mdns-status", secondary = true)
    private val errorLine = style.text("", TaskProductVisualStyle.auxiliary, "settings/mcp/error").apply {
        setTextColor(activity.getColor(R.color.mobile_danger))
        visibility = View.GONE
    }
    private val pendingContainer = style.column("settings/mcp/pending-container").apply { visibility = View.GONE }
    private val endpointBox = style.column("settings/mcp/endpoint-box").apply {
        background = style.shape(style.page, outline = true, radius = 12)
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val endpointValue = style.text("", TaskProductVisualStyle.body, "settings/mcp/endpoint-value").apply {
        fontFeatureSettings = "tnum"
    }
    private val copyEndpointBtn = style.button(Button(activity), outline = true).apply {
        tag = "settings/mcp/copy-endpoint"
        text = activity.getString(R.string.open_mcp_copy_endpoint)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
        HomeVisualIcon.buttonIcon(this, "copy", iconSizeDp = 18, gapDp = 6)
    }
    private val copyFeedback = style.text("", TaskProductVisualStyle.auxiliary, "settings/mcp/copy-feedback").apply {
        setTextColor(style.accent)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val pairingBox = style.column("settings/mcp/pairing-box").apply {
        background = style.shape(style.page, outline = true, radius = 12)
        setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val pinDisplay = style.text("", TaskProductVisualStyle.Type(28, 700, 34), "settings/mcp/pin-value").apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.14f
    }
    private val pinCountdown = style.text("", TaskProductVisualStyle.auxiliary, "settings/mcp/pin-countdown", secondary = true).apply {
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
        tag = "settings/mcp/qr-image"
        contentDescription = activity.getString(R.string.open_mcp_qr_desc)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val addManualBtn = style.button(Button(activity), primary = true).apply {
        tag = "settings/mcp/add-client"
        text = activity.getString(R.string.open_mcp_add_client)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
    }
    private val clientsList = style.column("settings/mcp/clients-list")
    private val proposalsSection = style.column("settings/mcp/proposals-section").apply { visibility = View.GONE }
    private val proposalsTitle = style.text("", TaskProductVisualStyle.action, "settings/mcp/proposals-title")
    private val proposalsList = style.column("settings/mcp/proposals-list")
    private val offBanner = style.text(
        activity.getString(R.string.device_hub_mcp_off_banner),
        TaskProductVisualStyle.auxiliary,
        "settings/mcp/off-banner",
    ).apply {
        background = style.shape(style.selected, outline = true, radius = 12)
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }
    private val enabledContent = style.column("settings/mcp/enabled-content")
    private val auditBtn = style.button(Button(activity), outline = true).apply {
        tag = "settings/mcp/audit-log"
        text = activity.getString(R.string.open_mcp_audit_button)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
    }
    private val refreshBtn = style.button(Button(activity), outline = true).apply {
        tag = "settings/mcp/refresh-broadcast"
        text = activity.getString(R.string.open_mcp_refresh_action)
        minHeight = style.dp(48)
        minimumHeight = style.dp(48)
        HomeVisualIcon.buttonIcon(this, "retry", iconSizeDp = 18, gapDp = 6)
    }

    private val observerKey = "settings-mcp-card-${System.identityHashCode(card)}"
    private var updatingToggle = false
    private var latestState: OpenMcpOwner.UiState? = null
    private var lastQrUri: String? = null
    private var currentQrBitmap: Bitmap? = null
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

        val toggleRow = style.row("settings/mcp/toggle-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(52)
        }
        val titleCol = style.column()
        style.add(titleCol, style.text(activity.getString(R.string.open_mcp_toggle_title), TaskProductVisualStyle.body))
        style.add(
            titleCol,
            style.text(
                activity.getString(R.string.open_mcp_subtitle),
                TaskProductVisualStyle.auxiliary,
                "settings/mcp/subtitle",
                secondary = true,
            ),
            2,
        )
        masterSwitch = HoyiSwitch(activity).apply {
            tag = "product/settings/mcp/enabled"
            visual.switch(this, 48)
            useSettingsPanelInk()
            text = ""
            switchPadding = 0
            contentDescription = activity.getString(R.string.open_mcp_toggle_title)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingToggle) owner.setEnabled(checked)
            }
        }
        toggleRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        toggleRow.addView(masterSwitch, LinearLayout.LayoutParams(-2, -2))
        card.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

        val statusRow = style.row("settings/mcp/status-row").apply { gravity = Gravity.CENTER_VERTICAL }
        statusRow.addView(statusDotHost, LinearLayout.LayoutParams(style.dp(10), style.dp(10)).apply { marginEnd = style.dp(8) })
        statusRow.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        statusRow.addView(envBadge, LinearLayout.LayoutParams(-2, -2))
        card.addView(statusRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        style.add(card, mdnsText, 4)
        style.add(card, errorLine, 6)
        style.add(card, offBanner, 10)
        card.addView(enabledContent, LinearLayout.LayoutParams(-1, -2))
        enabledContent.addView(pendingContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        // Pin external pending proposals near the top when enabled (per Device Hub v2 spec).
        style.add(proposalsSection, proposalsTitle)
        proposalsSection.addView(proposalsList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        enabledContent.addView(proposalsSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        val endpointRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val endpointTextCol = style.column()
        style.add(
            endpointTextCol,
            style.text(activity.getString(R.string.open_mcp_endpoint_label), TaskProductVisualStyle.auxiliary, secondary = true),
        )
        style.add(endpointTextCol, endpointValue, 2)
        copyEndpointBtn.setOnClickListener { copyText("OpenHOYI MCP Endpoint", currentEndpoint) }
        endpointRow.addView(endpointTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        endpointRow.addView(copyEndpointBtn, LinearLayout.LayoutParams(-2, -2))
        endpointBox.addView(endpointRow, LinearLayout.LayoutParams(-1, -2))
        style.add(endpointBox, copyFeedback, 4)
        enabledContent.addView(endpointBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        style.add(pairingBox, style.text(activity.getString(R.string.open_mcp_pin_title), TaskProductVisualStyle.action))
        style.add(
            pairingBox,
            style.text(activity.getString(R.string.open_mcp_pin_hint), TaskProductVisualStyle.auxiliary, secondary = true),
            2,
        )
        val pairingRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val pinCol = style.column()
        val refreshPinBtn = style.button(Button(activity), outline = true).apply {
            tag = "settings/mcp/refresh-pin"
            text = activity.getString(R.string.open_mcp_pin_refresh)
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
        val clientsHeader = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        clientsHeader.addView(
            style.text(activity.getString(R.string.open_mcp_clients_title), TaskProductVisualStyle.action),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        addManualBtn.setOnClickListener { showCreateClientDialog() }
        clientsHeader.addView(addManualBtn, LinearLayout.LayoutParams(-2, -2))
        enabledContent.addView(clientsHeader, LinearLayout.LayoutParams(-1, -2))
        enabledContent.addView(clientsList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

        style.divider(enabledContent, 12, 10)
        val footerRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        auditBtn.setOnClickListener { showAuditDialog() }
        refreshBtn.setOnClickListener { owner.refreshNetworkAndBroadcast() }
        footerRow.addView(auditBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        footerRow.addView(refreshBtn, LinearLayout.LayoutParams(0, -2, 1f))
        enabledContent.addView(footerRow, LinearLayout.LayoutParams(-1, -2))

        owner.observe(observerKey, ::renderState)
    }

    override fun close() {
        tickHandler.removeCallbacks(ticker)
        owner.unobserve(observerKey)
        currentQrBitmap?.recycle()
        currentQrBitmap = null
    }

    private fun copyText(label: String, value: String) {
        if (value.isBlank()) return
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        copyFeedback.text = activity.getString(R.string.open_mcp_copied_feedback)
        copyFeedback.visibility = View.VISIBLE
    }

    private fun updatePinCountdown(state: OpenMcpOwner.UiState) {
        val pin = state.activePin
        val expires = state.activePinExpiresAtMs
        val now = System.currentTimeMillis()
        if (pin.isNullOrBlank()) {
            pinDisplay.text = "— — —  — — —"
            pinCountdown.text = activity.getString(R.string.open_mcp_pin_empty)
        } else {
            pinDisplay.text = if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin
            val remainingSec = ((expires - now + 999L) / 1000L).toInt()
            pinCountdown.text = if (remainingSec > 0) {
                activity.getString(R.string.open_mcp_pin_countdown, remainingSec)
            } else {
                activity.getString(R.string.open_mcp_pin_expired)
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

    private fun renderPendingRequests(state: OpenMcpOwner.UiState) {
        pendingContainer.removeAllViews()
        if (state.pendingPairRequests.isEmpty()) {
            pendingContainer.visibility = View.GONE
            return
        }
        pendingContainer.visibility = View.VISIBLE
        state.pendingPairRequests.forEachIndexed { idx, req ->
            val banner = style.column("settings/mcp/pending/$idx").apply {
                background = style.shape(style.selected, outline = true, radius = 12)
                setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
                keepOwnBackdropTreatment()
            }
            style.add(banner, style.text(activity.getString(R.string.open_mcp_pending_title), TaskProductVisualStyle.action))
            val devName = req.clientDeviceName.ifBlank { req.clientId }
            val requestedSummary = req.requestedScopes.joinToString(", ") { it.wire }
            style.add(
                banner,
                style.text(
                    activity.getString(R.string.open_mcp_pending_body, devName, req.confirmationPin, requestedSummary),
                    TaskProductVisualStyle.body,
                ),
                4,
            )
            // Default only READ checked per security baseline; user can explicitly check requested write scopes.
            val selectedScopes = linkedSetOf(OpenMcpScope.READ)
            val checkboxes = buildScopeCheckboxes(selectedScopes, defaultOnlyRead = true)
            banner.addView(checkboxes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

            val btnRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
            val approveBtn = style.button(Button(activity), primary = true).apply {
                tag = "settings/mcp/pending/approve/${req.pairSessionId}"
                text = activity.getString(R.string.open_mcp_pending_approve)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { owner.approvePairing(req.pairSessionId, selectedScopes.toSet()) }
            }
            val rejectBtn = style.button(Button(activity), outline = true).apply {
                tag = "settings/mcp/pending/reject/${req.pairSessionId}"
                text = activity.getString(R.string.open_mcp_pending_reject)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { owner.rejectPairing(req.pairSessionId) }
            }
            btnRow.addView(approveBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            btnRow.addView(rejectBtn, LinearLayout.LayoutParams(0, -2, 1f))
            banner.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            pendingContainer.addView(
                banner,
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = style.dp(8) },
            )
        }
    }

    private fun renderClients(state: OpenMcpOwner.UiState) {
        clientsList.removeAllViews()
        if (state.authorizedClients.isEmpty()) {
            style.add(
                clientsList,
                style.text(activity.getString(R.string.open_mcp_clients_empty), TaskProductVisualStyle.auxiliary, secondary = true),
            )
            return
        }
        state.authorizedClients.forEachIndexed { idx, client ->
            val row = style.column("settings/mcp/client/$idx").apply {
                background = style.shape(style.page, outline = true, radius = 10)
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                keepOwnBackdropTreatment()
            }
            val sourceLabel = if (client.source == OpenMcpClientStore.SOURCE_PAIRED) {
                activity.getString(R.string.open_mcp_source_paired)
            } else {
                activity.getString(R.string.open_mcp_source_manual)
            }
            style.add(
                row,
                style.text("${client.clientName} ($sourceLabel)", TaskProductVisualStyle.body),
            )
            val scopesText = client.scopes.joinToString(" · ") { it.wire }
            val lastSeen = if (client.lastUsedAtMs > 0L) {
                timeFormat.format(Date(client.lastUsedAtMs))
            } else {
                activity.getString(R.string.open_mcp_never_used)
            }
            style.add(
                row,
                style.text(
                    "${client.tokenPreview} · $scopesText · $lastSeen",
                    TaskProductVisualStyle.auxiliary,
                    secondary = true,
                ),
                2,
            )
            val actions = style.row().apply { gravity = Gravity.END }
            val scopesBtn = style.button(Button(activity), outline = true).apply {
                text = activity.getString(R.string.open_mcp_edit_scopes)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { showEditScopesDialog(client) }
            }
            val revokeBtn = style.button(Button(activity), outline = true).apply {
                text = activity.getString(R.string.open_mcp_revoke_client)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { confirmRevoke(client) }
            }
            actions.addView(scopesBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
            actions.addView(revokeBtn, LinearLayout.LayoutParams(-2, -2))
            row.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            clientsList.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = style.dp(8) },
            )
        }
    }

    private fun renderProposals(state: OpenMcpOwner.UiState) {
        proposalsList.removeAllViews()
        if (state.pendingProposals.isEmpty()) {
            proposalsSection.visibility = View.GONE
            return
        }
        proposalsSection.visibility = View.VISIBLE
        proposalsTitle.text = activity.getString(R.string.open_mcp_proposals_title, state.pendingProposals.size)
        state.pendingProposals.forEachIndexed { idx, entry ->
            val warning = ExtractionHistoryVisualStyle(activity)
            val box = style.column("settings/mcp/proposal/$idx").apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(warning.warningSurface)
                    cornerRadius = style.dp(12).toFloat()
                    setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
                }
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                keepOwnBackdropTreatment()
            }
            style.add(box, style.text("${entry.title} · ${entry.clientName}", TaskProductVisualStyle.body).apply {
                setTextColor(warning.warningInk)
            })
            if (entry.summary.isNotBlank()) {
                style.add(box, style.text(entry.summary, TaskProductVisualStyle.auxiliary).apply {
                    setTextColor(warning.warningInk)
                }, 2)
            }
            val btnRow = style.row().apply { gravity = Gravity.END }
            val reviewBtn = style.button(Button(activity), primary = true).apply {
                text = activity.getString(R.string.open_mcp_proposal_review)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener {
                    val opened = owner.openProposalInNativeEditor(activity, entry.proposalId)
                    if (!opened) {
                        AlertDialog.Builder(activity)
                            .setMessage(R.string.open_mcp_proposal_expired)
                            .setPositiveButton(android.R.string.ok, null)
                            .create()
                            .also { trackDialog(AppDialog.show(it)) }
                    }
                }
            }
            val dismissBtn = style.button(Button(activity), outline = true).apply {
                text = activity.getString(R.string.open_mcp_proposal_dismiss)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener { owner.dismissProposal(entry.proposalId) }
            }
            btnRow.addView(dismissBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
            btnRow.addView(reviewBtn, LinearLayout.LayoutParams(-2, -2))
            box.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            proposalsList.addView(
                box,
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = style.dp(8) },
            )
        }
    }

    private fun buildScopeCheckboxes(
        selected: MutableSet<OpenMcpScope>,
        defaultOnlyRead: Boolean,
    ): LinearLayout {
        val container = style.column()
        val entries = listOf(
            OpenMcpScope.READ to activity.getString(R.string.open_mcp_scope_read),
            OpenMcpScope.PROPOSE to activity.getString(R.string.open_mcp_scope_propose),
            OpenMcpScope.WRITE_NOTES to activity.getString(R.string.open_mcp_scope_write_notes),
            OpenMcpScope.WRITE_BEANS to activity.getString(R.string.open_mcp_scope_write_beans),
            OpenMcpScope.WRITE_CURVES to activity.getString(R.string.open_mcp_scope_write_curves),
        )
        for ((scope, label) in entries) {
            val cb = CheckBox(activity).apply {
                text = label
                isChecked = if (scope == OpenMcpScope.READ) true else (!defaultOnlyRead && scope in selected)
                isEnabled = scope != OpenMcpScope.READ
                setTextColor(style.ink)
                minHeight = style.dp(44)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected += scope else selected -= scope
                }
            }
            container.addView(cb, LinearLayout.LayoutParams(-1, -2))
        }
        return container
    }

    private fun showCreateClientDialog() {
        val body = style.column().apply {
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(8))
        }
        val nameInput = EditText(activity).apply {
            hint = activity.getString(R.string.open_mcp_client_name_hint)
            setText("Muse")
            setTextColor(style.ink)
        }
        body.addView(nameInput, LinearLayout.LayoutParams(-1, -2))
        val selectedScopes = linkedSetOf(OpenMcpScope.READ)
        body.addView(buildScopeCheckboxes(selectedScopes, defaultOnlyRead = true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        val scroll = ScrollView(activity).apply { addView(body) }
        AlertDialog.Builder(activity)
            .setTitle(R.string.open_mcp_add_client)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.open_mcp_generate_token) { _, _ ->
                val name = nameInput.text?.toString()?.trim().orEmpty().ifEmpty { "MCP Client" }
                val created = owner.createManualClient(name, selectedScopes.toSet())
                showCreatedTokenDialog(created)
            }
            .create()
            .also { trackDialog(AppDialog.show(it)) }
    }

    private fun showCreatedTokenDialog(created: OpenMcpOwner.CreatedManualClient) {
        val body = style.column().apply {
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(8))
        }
        style.add(body, style.text(activity.getString(R.string.open_mcp_token_once_notice), TaskProductVisualStyle.auxiliary, secondary = true))
        style.add(
            body,
            style.text("URL:\n${created.endpointUrl}\n\nToken:\n${created.rawToken}\n\nMCP JSON:\n${created.mcpConfigJson}", TaskProductVisualStyle.auxiliary).apply {
                setTextIsSelectable(true)
            },
            8,
        )
        val scroll = ScrollView(activity).apply { addView(body) }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.open_mcp_token_ready_title, created.record.clientName))
            .setView(scroll)
            .setNeutralButton(R.string.open_mcp_copy_token) { _, _ ->
                copyText("OpenHOYI MCP Token", created.rawToken)
            }
            .setPositiveButton(R.string.open_mcp_copy_mcp_json) { _, _ ->
                copyText("OpenHOYI MCP Config", created.mcpConfigJson)
            }
            .setNegativeButton(android.R.string.ok, null)
            .create()
            .also { trackDialog(AppDialog.show(it)) }
    }

    private fun showEditScopesDialog(client: OpenMcpClientStore.ClientRecord) {
        val selected = client.scopes.toMutableSet()
        val body = style.column().apply {
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(8))
        }
        body.addView(buildScopeCheckboxes(selected, defaultOnlyRead = false))
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.open_mcp_edit_scopes_title, client.clientName))
            .setView(ScrollView(activity).apply { addView(body) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                owner.updateClientScopes(client.clientId, selected.toSet())
            }
            .create()
            .also { trackDialog(AppDialog.show(it)) }
    }

    private fun confirmRevoke(client: OpenMcpClientStore.ClientRecord) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.open_mcp_revoke_title)
            .setMessage(activity.getString(R.string.open_mcp_revoke_message, client.clientName))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.open_mcp_revoke_client) { _, _ ->
                owner.revokeClient(client.clientId)
            }
            .create()
            .also { trackDialog(AppDialog.show(it)) }
    }

    private fun showAuditDialog() {
        val entries = latestState?.recentAudit.orEmpty()
        val text = if (entries.isEmpty()) {
            activity.getString(R.string.open_mcp_audit_empty)
        } else {
            entries.joinToString("\n\n") { e ->
                val ts = timeFormat.format(Date(e.timestampMs))
                "[$ts] ${e.clientName} · ${e.toolName} (${e.outcome})\n${e.targetId}: ${e.summary}"
            }
        }
        val tv = style.text(text, TaskProductVisualStyle.auxiliary).apply {
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(12))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.open_mcp_audit_button)
            .setView(ScrollView(activity).apply { addView(tv) })
            .setPositiveButton(android.R.string.ok, null)
            .create()
            .also { trackDialog(AppDialog.show(it)) }
    }

    private fun renderState(state: OpenMcpOwner.UiState) {
        latestState = state
        updatingToggle = true
        if (masterSwitch.isChecked != state.enabled) masterSwitch.isChecked = state.enabled
        updatingToggle = false

        val displayPort = if (state.boundPort > 0) state.boundPort else openMcpDefaultPort(state.serverAppId, BuildConfig.MOCK_MODE)
        envBadge.text = if (BuildConfig.MOCK_MODE) {
            activity.getString(R.string.open_mcp_badge_mock, displayPort)
        } else {
            activity.getString(R.string.open_mcp_badge_release, displayPort)
        }

        val dotColor = when {
            state.running -> style.accent
            state.lastError != null -> activity.getColor(R.color.mobile_danger)
            else -> ColorUtils.setAlphaComponent(style.muted, 140)
        }
        statusDotHost.background = style.shape(dotColor, radius = 999)
        statusText.text = when {
            state.running -> activity.getString(R.string.open_mcp_status_running, displayPort, state.activeSseCount)
            state.enabled && state.lastError != null -> activity.getString(R.string.open_mcp_status_error)
            else -> activity.getString(R.string.open_mcp_status_stopped)
        }

        mdnsText.text = when {
            !state.running -> activity.getString(R.string.open_mcp_mdns_idle)
            state.nsdRegistered -> activity.getString(R.string.open_mcp_mdns_registered, state.nsdServiceName)
            else -> activity.getString(R.string.open_mcp_mdns_pending)
        }

        if (state.lastError != null) {
            errorLine.text = state.lastError
            errorLine.visibility = View.VISIBLE
        } else {
            errorLine.visibility = View.GONE
        }

        val showExpanded = state.enabled || state.running || state.pendingPairRequests.isNotEmpty() || state.pendingProposals.isNotEmpty()
        offBanner.visibility = if (showExpanded) View.GONE else View.VISIBLE
        enabledContent.visibility = if (showExpanded) View.VISIBLE else View.GONE
        mdnsText.visibility = if (state.running) View.VISIBLE else View.GONE

        currentEndpoint = state.endpointUrl
        endpointValue.text = currentEndpoint
        endpointBox.visibility = if (state.running && currentEndpoint.isNotBlank()) View.VISIBLE else View.GONE

        pairingBox.visibility = if (state.running) View.VISIBLE else View.GONE
        if (state.running) {
            updatePinCountdown(state)
            renderQr(state.pairingQrUri)
            tickHandler.removeCallbacks(ticker)
            tickHandler.postDelayed(ticker, 1000L)
        } else {
            tickHandler.removeCallbacks(ticker)
            qrFrame.visibility = View.GONE
        }

        renderPendingRequests(state)
        renderClients(state)
        renderProposals(state)
        auditBtn.text = if (state.recentAudit.isEmpty()) {
            activity.getString(R.string.open_mcp_audit_button)
        } else {
            activity.getString(R.string.open_mcp_audit_button_count, state.recentAudit.size)
        }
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
