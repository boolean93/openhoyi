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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.openhoyi.mcp.OpenMcpScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface OpenMcpSettingsHandle {
    fun close()
    fun setPhotoMode(photo: Boolean) {}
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
 * v3 OpenMCP detail pane:
 * - Frameless Hero (`开放 MCP` + quiet status dot & inline `运行中 · Endpoint` + lightweight `复制` + right switch)
 * - No debug mDNS text, no duplicate port badges, no nested gray boxes per client
 * - Pending pair requests & external proposals pinned above the single-layer clean card
 */
internal class OpenMcpSettingsCard(
    private val activity: ThemedActivity,
    parent: LinearLayout,
    private val visual: SettingsVisualStyle,
    private val trackDialog: (AlertDialog) -> Unit = { (activity as? MainActivity)?.trackDialog(it) },
) : OpenMcpSettingsHandle {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(activity)
    private val owner = (activity.application as MobileApplication).openMcp
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val tickHandler = Handler(Looper.getMainLooper())

    private val heroIconTile: FrameLayout
    private val masterSwitch: HoyiSwitch
    private val statusIndicator = DeviceHubChrome.statusIndicator(activity, style, "settings/mcp/status-text")
    private val endpointLine: SettingsWrappingActions
    private val endpointText = style.text("", TaskProductVisualStyle.Type(13, 400, 19), "settings/mcp/endpoint-value", secondary = true).apply {
        fontFeatureSettings = "tnum"
    }
    private val heroSubView = style.text(
        activity.getString(R.string.device_hub_mcp_hero_sub),
        TaskProductVisualStyle.Type(13, 400, 19),
        "settings/mcp/subtitle",
        secondary = true,
    )
    private val copyEndpointBtn = DeviceHubChrome.ghostButton(activity, style, "settings/mcp/copy-endpoint").apply {
        text = activity.getString(R.string.device_hub_lan_copy)
        setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
        visibility = View.GONE
    }
    private val copyFeedback = style.text("", TaskProductVisualStyle.Type(12, 400, 17), "settings/mcp/copy-feedback").apply {
        setTextColor(style.accent)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(style.dp(2), 0, style.dp(2), style.dp(6))
        visibility = View.GONE
    }
    private val errorLine = DeviceHubChrome.warningBanner(style, warning, "settings/mcp/error", isDanger = true).apply {
        visibility = View.GONE
    }
    private val pendingContainer = style.column("settings/mcp/pending-container").apply { visibility = View.GONE }
    private val proposalsSection = style.column("settings/mcp/proposals-section").apply { visibility = View.GONE }
    private val proposalsTitle = style.text("", TaskProductVisualStyle.Type(14, 550, 20), "settings/mcp/proposals-title")
    private val proposalsList = style.column("settings/mcp/proposals-list")

    private val mainCard = DeviceHubChrome.cleanCard(style, "settings/mcp/card", photo = false)
    private val offRow = style.column("settings/mcp/off-banner").apply {
        setPadding(0, style.dp(12), 0, style.dp(12))
        visibility = View.GONE
    }
    private val enabledContent = style.column("settings/mcp/enabled-content")

    private val pairingSection = style.column("settings/mcp/pairing-box").apply {
        setPadding(0, style.dp(12), 0, style.dp(12))
        visibility = View.GONE
    }
    private val pairingDivider: View
    private val pinDisplay = style.text("", TaskProductVisualStyle.Type(28, 700, 34), "settings/mcp/pin-value").apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.14f
    }
    private val pinCountdown = style.text("", TaskProductVisualStyle.Type(12, 400, 17), "settings/mcp/pin-countdown", secondary = true).apply {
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
    private val addManualBtn = DeviceHubChrome.outlineButton(activity, style, "settings/mcp/add-client").apply {
        text = activity.getString(R.string.device_hub_mcp_add_short)
    }
    private val clientsList = style.column("settings/mcp/clients-list")
    private val auditBtn = DeviceHubChrome.ghostButton(activity, style, "settings/mcp/audit-log").apply {
        text = activity.getString(R.string.open_mcp_audit_button)
    }
    private val refreshBtn = DeviceHubChrome.ghostButton(activity, style, "settings/mcp/refresh-broadcast").apply {
        text = activity.getString(R.string.device_hub_lan_refresh)
    }
    private val refreshPinBtn = DeviceHubChrome.outlineButton(activity, style, "settings/mcp/refresh-pin").apply {
        text = activity.getString(R.string.open_mcp_pin_refresh)
    }

    private val observerKey = "settings-mcp-card-${System.identityHashCode(mainCard)}"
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
        heroIconTile = DeviceHubChrome.heroIconTile(activity, style, R.drawable.ic_device_open_mcp, photo = false)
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
        val titleLine = SettingsWrappingActions(activity, style.dp(10)).apply {
            tag = "settings/mcp/status-row"
            centerRows = true
            addView(
                style.text(
                    activity.getString(R.string.device_hub_mcp_title),
                    TaskProductVisualStyle.Type(22, 700, 28),
                    "settings/mcp/title",
                ),
            )
            addView(statusIndicator.row)
        }
        copyEndpointBtn.setOnClickListener { copyText("OpenHOYI MCP Endpoint", currentEndpoint) }
        endpointLine = SettingsWrappingActions(activity, style.dp(6)).apply {
            centerRows = true
            visibility = View.GONE
            addView(endpointText)
            addView(copyEndpointBtn)
        }
        val textCol = style.column().apply {
            addView(titleLine, LinearLayout.LayoutParams(-1, -2))
            addView(endpointLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
            style.add(this, heroSubView, 4)
        }
        val heroRow = style.row("settings/mcp/toggle-row").apply {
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

        style.add(proposalsSection, proposalsTitle)
        proposalsSection.addView(proposalsList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        parent.addView(proposalsSection, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })

        // Single-layer clean card
        style.add(parent, mainCard, 4)

        style.add(offRow, style.text(activity.getString(R.string.device_hub_mcp_off_title), TaskProductVisualStyle.Type(15, 500, 21)))
        style.add(
            offRow,
            style.text(activity.getString(R.string.device_hub_mcp_off_banner), TaskProductVisualStyle.Type(12, 400, 17), secondary = true),
            3,
        )
        mainCard.addView(offRow, LinearLayout.LayoutParams(-1, -2))

        mainCard.addView(enabledContent, LinearLayout.LayoutParams(-1, -2))

        style.add(pairingSection, style.text(activity.getString(R.string.open_mcp_pin_title), TaskProductVisualStyle.Type(15, 550, 21)))
        style.add(
            pairingSection,
            style.text(activity.getString(R.string.open_mcp_pin_hint), TaskProductVisualStyle.Type(12, 400, 17), secondary = true),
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

        val clientsSection = style.column().apply { setPadding(0, style.dp(10), 0, style.dp(8)) }
        val clientsHeader = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        clientsHeader.addView(
            style.text(activity.getString(R.string.open_mcp_clients_title), TaskProductVisualStyle.Type(15, 550, 21)),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        addManualBtn.setOnClickListener { showCreateClientDialog() }
        clientsHeader.addView(addManualBtn, LinearLayout.LayoutParams(-2, -2))
        clientsSection.addView(clientsHeader, LinearLayout.LayoutParams(-1, -2))
        clientsSection.addView(clientsList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        enabledContent.addView(clientsSection, LinearLayout.LayoutParams(-1, -2))

        DeviceHubChrome.hairline(style, enabledContent)

        val footerRow = SettingsWrappingActions(activity, style.dp(12)).apply {
            setPadding(0, style.dp(4), 0, style.dp(4))
        }
        auditBtn.setOnClickListener { showAuditDialog() }
        refreshBtn.setOnClickListener { owner.refreshNetworkAndBroadcast() }
        footerRow.addView(auditBtn)
        footerRow.addView(refreshBtn)
        enabledContent.addView(footerRow, LinearLayout.LayoutParams(-1, -2))

        owner.observe(observerKey, ::renderState)
    }

    override fun setPhotoMode(photo: Boolean) {
        DeviceHubChrome.applyHeroIconSurface(heroIconTile, style, photo)
        DeviceHubChrome.applyCardSurface(mainCard, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(copyEndpointBtn, activity, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(addManualBtn, activity, style, photo)
        DeviceHubChrome.applyOutlineButtonStyle(refreshPinBtn, activity, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(auditBtn, activity, style, photo)
        DeviceHubChrome.applyGhostButtonStyle(refreshBtn, activity, style, photo)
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
                style.text(activity.getString(R.string.open_mcp_pending_title), TaskProductVisualStyle.action).apply {
                    setTextColor(warning.warningInk)
                },
            )
            val devName = req.clientDeviceName.ifBlank { req.clientId }
            val requestedSummary = req.requestedScopes.joinToString(", ") { it.wire }
            style.add(
                banner,
                style.text(
                    activity.getString(R.string.open_mcp_pending_body, devName, req.confirmationPin, requestedSummary),
                    TaskProductVisualStyle.auxiliary,
                ).apply { setTextColor(warning.warningInk) },
                4,
            )
            // Default only READ checked per security baseline; user can explicitly check requested write/control scopes.
            val selectedScopes = linkedSetOf(OpenMcpScope.READ)
            val checkboxes = buildScopeCheckboxes(selectedScopes, defaultOnlyRead = true, textColor = warning.warningInk)
            banner.addView(checkboxes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

            val btnRow = SettingsWrappingActions(activity, style.dp(8))
            val approveBtn = DeviceHubChrome.primaryButton(activity, style, "settings/mcp/pending/approve/${req.pairSessionId}").apply {
                text = activity.getString(R.string.open_mcp_pending_approve)
                setOnClickListener { owner.approvePairing(req.pairSessionId, selectedScopes.toSet()) }
            }
            val rejectBtn = DeviceHubChrome.outlineButton(activity, style, "settings/mcp/pending/reject/${req.pairSessionId}").apply {
                text = activity.getString(R.string.open_mcp_pending_reject)
                setOnClickListener { owner.rejectPairing(req.pairSessionId) }
            }
            btnRow.addView(approveBtn)
            btnRow.addView(rejectBtn)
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
                style.text(
                    activity.getString(R.string.open_mcp_clients_empty),
                    TaskProductVisualStyle.Type(13, 400, 18),
                    secondary = true,
                ).apply { setPadding(0, style.dp(4), 0, style.dp(4)) },
            )
            return
        }
        state.authorizedClients.forEachIndexed { idx, client ->
            if (idx > 0) DeviceHubChrome.hairline(style, clientsList)
            val infoCol = style.column()
            val sourceLabel = if (client.source == OpenMcpClientStore.SOURCE_PAIRED) {
                activity.getString(R.string.open_mcp_source_paired)
            } else {
                activity.getString(R.string.open_mcp_source_manual)
            }
            style.add(infoCol, style.text("${client.clientName} · $sourceLabel", TaskProductVisualStyle.Type(14, 500, 20)))
            val scopesText = client.scopes.joinToString(" · ") { it.wire }
            val lastSeen = if (client.lastUsedAtMs > 0L) {
                timeFormat.format(Date(client.lastUsedAtMs))
            } else {
                activity.getString(R.string.open_mcp_never_used)
            }
            style.add(
                infoCol,
                style.text(
                    "${client.tokenPreview} · $scopesText · $lastSeen",
                    TaskProductVisualStyle.Type(12, 400, 17),
                    secondary = true,
                ).apply { fontFeatureSettings = "tnum" },
                2,
            )
            val actions = SettingsWrappingActions(activity, style.dp(4))
            val scopesBtn = DeviceHubChrome.ghostButton(activity, style).apply {
                text = activity.getString(R.string.open_mcp_edit_scopes)
                setOnClickListener { showEditScopesDialog(client) }
            }
            val revokeBtn = DeviceHubChrome.ghostButton(activity, style, danger = true).apply {
                text = activity.getString(R.string.open_mcp_revoke_client)
                setOnClickListener { confirmRevoke(client) }
            }
            actions.addView(scopesBtn)
            actions.addView(revokeBtn)
            val row = visual.pair(infoCol, actions, "settings/mcp/client/$idx", gapDp = 8).apply {
                minimumHeight = style.dp(54)
                setPadding(0, style.dp(8), 0, style.dp(8))
            }
            clientsList.addView(row, LinearLayout.LayoutParams(-1, -2))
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
        proposalsTitle.setTextColor(warning.warningInk)
        state.pendingProposals.forEachIndexed { idx, entry ->
            val box = style.column("settings/mcp/proposal/$idx").apply {
                background = GradientDrawable().apply {
                    setColor(warning.warningSurface)
                    cornerRadius = style.dp(14).toFloat()
                    setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
                }
                setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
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
            val btnRow = SettingsWrappingActions(activity, style.dp(8))
            val reviewBtn = DeviceHubChrome.primaryButton(activity, style).apply {
                text = activity.getString(R.string.open_mcp_proposal_review)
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
            val dismissBtn = DeviceHubChrome.outlineButton(activity, style).apply {
                text = activity.getString(R.string.open_mcp_proposal_dismiss)
                setOnClickListener { owner.dismissProposal(entry.proposalId) }
            }
            btnRow.addView(reviewBtn)
            btnRow.addView(dismissBtn)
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
        textColor: Int = style.ink,
    ): LinearLayout {
        val container = style.column()
        val entries = listOf(
            OpenMcpScope.READ to activity.getString(R.string.open_mcp_scope_read),
            OpenMcpScope.PROPOSE to activity.getString(R.string.open_mcp_scope_propose),
            OpenMcpScope.WRITE_NOTES to activity.getString(R.string.open_mcp_scope_write_notes),
            OpenMcpScope.WRITE_BEANS to activity.getString(R.string.open_mcp_scope_write_beans),
            OpenMcpScope.WRITE_CURVES to activity.getString(R.string.open_mcp_scope_write_curves),
            OpenMcpScope.CONTROL_DEVICE to activity.getString(R.string.open_mcp_scope_control_device),
            OpenMcpScope.CONTROL_POWER to activity.getString(R.string.open_mcp_scope_control_power),
        )
        for ((scope, label) in entries) {
            val cb = CheckBox(activity).apply {
                tag = "settings/mcp/scope/${scope.wire}"
                text = label
                style.apply(this, TaskProductVisualStyle.Type(14, 400, 20))
                isChecked = if (scope == OpenMcpScope.READ) true else (!defaultOnlyRead && scope in selected)
                isEnabled = scope != OpenMcpScope.READ
                setTextColor(textColor)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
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
            visual.input(this)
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

        currentEndpoint = state.endpointUrl
        val running = state.running && currentEndpoint.isNotBlank()
        val shortEndpoint = currentEndpoint.removePrefix("http://")
        val statusLabel = when {
            running -> activity.getString(R.string.device_hub_status_running)
            state.enabled && state.lastError != null -> activity.getString(R.string.open_mcp_status_error)
            else -> activity.getString(R.string.device_hub_status_off)
        }
        val statusTone = when {
            running -> DeviceHubChrome.StatusTone.LIVE
            state.enabled && state.lastError != null -> DeviceHubChrome.StatusTone.DANGER
            else -> DeviceHubChrome.StatusTone.NEUTRAL
        }
        DeviceHubChrome.styleStatus(
            statusIndicator,
            activity,
            style,
            warning,
            statusLabel,
            statusTone,
            alwaysMutedText = statusTone == DeviceHubChrome.StatusTone.NEUTRAL,
        )
        endpointLine.visibility = if (running) View.VISIBLE else View.GONE
        heroSubView.visibility = if (running) View.GONE else View.VISIBLE
        if (running) DeviceHubChrome.updateText(endpointText, shortEndpoint)
        copyEndpointBtn.visibility = if (running) View.VISIBLE else View.GONE
        if (!running) copyFeedback.visibility = View.GONE

        if (state.lastError != null) {
            errorLine.text = state.lastError
            errorLine.visibility = View.VISIBLE
        } else {
            errorLine.visibility = View.GONE
        }

        val showExpanded = state.enabled || state.running || state.pendingPairRequests.isNotEmpty() || state.pendingProposals.isNotEmpty()
        offRow.visibility = if (showExpanded) View.GONE else View.VISIBLE
        enabledContent.visibility = if (showExpanded) View.VISIBLE else View.GONE

        pairingSection.visibility = if (state.running) View.VISIBLE else View.GONE
        pairingDivider.visibility = if (state.running) View.VISIBLE else View.GONE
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
