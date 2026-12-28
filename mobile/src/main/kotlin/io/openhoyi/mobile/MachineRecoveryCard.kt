package io.openhoyi.mobile

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * In-place, persistent recovery guidance card shared by Settings and standalone Machine Settings.
 * Displays real-time verification steps without weakening any underlying safety gate.
 */
internal class MachineRecoveryCard(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val onConnect: () -> Unit,
    private val onRefreshReadback: () -> Unit,
    private val onAcknowledge: () -> Unit,
    private val onOpenMaintenance: () -> Unit,
    private val onDismiss: () -> Unit = {},
) : LinearLayout(context) {
    private val warning = ExtractionHistoryVisualStyle(context)
    private val titleView = style.text("", TaskProductVisualStyle.Type(16, 700, 22), "settings/machine/recovery/title").apply {
        setTextColor(warning.warningInk)
    }
    private val bodyView = style.text("", TaskProductVisualStyle.auxiliary, "settings/machine/recovery/body").apply {
        setTextColor(warning.warningInk)
    }
    private val stepsContainer = LinearLayout(context).apply {
        orientation = VERTICAL
        tag = "settings/machine/recovery/steps"
    }
    private val actions = SettingsWrappingActions(context, style.dp(8))
    private val connectButton = makeButton(R.string.recovery_guide_action_connect, primary = false) { onConnect() }.apply {
        tag = "settings/machine/recovery/connect"
    }
    private val refreshButton = makeButton(R.string.recovery_guide_action_refresh, primary = false) { onRefreshReadback() }.apply {
        tag = "settings/machine/recovery/refresh"
    }
    private var dismissActionActive = false
    private val acknowledgeButton = makeButton(R.string.recovery_guide_action_acknowledge, primary = true) {
        if (dismissActionActive) onDismiss() else onAcknowledge()
    }.apply {
        tag = "settings/machine/recovery/acknowledge"
    }
    private val maintenanceButton = makeButton(R.string.recovery_guide_action_maintenance, primary = false) { onOpenMaintenance() }.apply {
        tag = "settings/machine/recovery/maintenance"
    }
    private var renderedSignature: String = ""

    init {
        orientation = VERTICAL
        tag = "settings/machine/recovery-card"
        background = style.shape(warning.warningSurface, radius = 14).apply {
            setStroke(style.dp(1), warning.warningBorder)
        }
        keepOwnBackdropTreatment()
        val pad = style.dp(14)
        setPadding(pad, style.dp(12), pad, style.dp(12))
        visibility = GONE
        addView(titleView, LayoutParams(-1, -2))
        addView(bodyView, LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        addView(stepsContainer, LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        listOf(connectButton, refreshButton, acknowledgeButton, maintenanceButton).forEach(actions::addView)
        addView(actions, LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
    }

    private fun makeButton(labelRes: Int, primary: Boolean, onClick: () -> Unit): Button =
        style.button(Button(context), primary = primary, outline = !primary).apply {
            text = context.getString(labelRes)
            minHeight = style.dp(48)
            minimumHeight = minHeight
            setOnClickListener { onClick() }
        }

    fun present(guide: MachineRecoveryGuide?, presentation: MachineSettingsPresentation) {
        if (guide == null) {
            if (visibility != GONE) visibility = GONE
            renderedSignature = ""
            return
        }
        if (visibility != VISIBLE) visibility = VISIBLE
        val title = context.getString(guide.titleRes)
        val detail = buildString {
            val change = guide.pendingChange?.let(presentation::change)
            if (change != null && guide.kind == MachineRecoveryGuide.Kind.SETTING) {
                append(context.getString(R.string.recovery_guide_body_setting_item, change))
            } else {
                append(context.getString(guide.bodyRes))
            }
            if (guide.unsentQueueCount > 0) {
                append("\n")
                append(context.getString(R.string.recovery_guide_unsent_summary, guide.unsentQueueCount))
            }
        }
        val signature = "$title|$detail|${guide.steps}|${guide.canConnect}|${guide.needsReconnectForBaseline}|${guide.canRefreshReadback}|${guide.refreshBusy}|${guide.canAcknowledge}|${guide.canDismiss}|${guide.isUnrecognized}"
        if (signature == renderedSignature) return
        renderedSignature = signature

        if (titleView.text.toString() != title) titleView.text = title
        if (bodyView.text.toString() != detail) bodyView.text = detail

        stepsContainer.removeAllViews()
        stepsContainer.visibility = if (guide.steps.isEmpty()) GONE else VISIBLE
        guide.steps.forEachIndexed { index, step ->
            val prefix = if (step.satisfied) "✓ " else "○ "
            val labelRes = if (guide.needsReconnectForBaseline && !step.satisfied && index == guide.steps.lastIndex) {
                R.string.recovery_guide_step_reconnect_settings
            } else {
                step.labelRes
            }
            val label = prefix + context.getString(labelRes)
            val row = style.text(label, TaskProductVisualStyle.auxiliary).apply {
                setTextColor(if (step.satisfied) style.accent else warning.warningInk)
                gravity = Gravity.CENTER_VERTICAL
            }
            stepsContainer.addView(row, LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = style.dp(3)
            })
        }

        connectButton.visibility = if (guide.canConnect || guide.needsReconnectForBaseline) VISIBLE else GONE
        connectButton.text = context.getString(
            if (guide.needsReconnectForBaseline) R.string.recovery_guide_action_reconnect
            else R.string.recovery_guide_action_connect
        )
        refreshButton.visibility = if (guide.canRefreshReadback || guide.refreshBusy) VISIBLE else GONE
        refreshButton.isEnabled = guide.canRefreshReadback && !guide.refreshBusy
        refreshButton.text = context.getString(
            if (guide.refreshBusy) R.string.recovery_guide_action_refreshing
            else R.string.recovery_guide_action_refresh
        )
        acknowledgeButton.visibility = if (guide.isUnrecognized) GONE else VISIBLE
        dismissActionActive = !guide.canAcknowledge && guide.canDismiss
        acknowledgeButton.isEnabled = guide.canAcknowledge || guide.canDismiss
        acknowledgeButton.text = context.getString(
            if (dismissActionActive) R.string.home_recovery_clear
            else R.string.recovery_guide_action_acknowledge,
        )
        maintenanceButton.visibility = if (guide.isUnrecognized) VISIBLE else GONE
    }
}
