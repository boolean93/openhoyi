package io.openhoyi.mobile

import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.MachineRecoveryWarningPolicy
import io.openhoyi.session.MachineWriteRecoveryState

/**
 * Pure visibility policy for the Home recovery banner and its acknowledge button.
 * Keeps `SETTING`, `CUP_RESET`, `SLEEP_SCHEDULE`, and `SLEEP_NOW` completely quiet while
 * preserving `SHOT`, `SPLIT`, unconsumed `BREW_WAIT`, and corrupt `UNKNOWN` alerts.
 */
internal object HomeRecoveryNoticePolicy {
    fun shouldShowAcknowledgeButton(
        splitRecovery: Boolean,
        hasManualSafetyMessage: Boolean,
        machineWriteRecoveryKind: MachineWriteRecoveryState.Kind?,
        brewPreparationState: BrewPreparation.State,
        brewWaitConsumedByActiveShot: Boolean,
        machineWriteAcknowledgementAvailable: Boolean,
        localWriteProgress: Boolean,
    ): Boolean {
        if (splitRecovery || hasManualSafetyMessage) return true
        if (localWriteProgress || !machineWriteAcknowledgementAvailable) return false
        return MachineRecoveryWarningPolicy.warningKind(
            machineWriteRecoveryKind,
            brewPreparationState,
            brewWaitConsumedByActiveShot,
        ) != null
    }
}

/** Only the recovery message and its existing acknowledgment share this surface. */
internal class HomeRecoveryNotice(private val style: TaskProductVisualStyle) : LinearLayout(style.context) {
    private val warningStyle = ExtractionHistoryVisualStyle(context)
    private val inline = resources.configuration.screenWidthDp >= 840

    init {
        tag = "product/home/recovery-notice"
        orientation = if (inline) HORIZONTAL else VERTICAL
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
        background = style.shape(warningStyle.warningSurface, radius = 12).apply {
            setStroke(style.dp(1), warningStyle.warningBorder)
        }
        keepOwnBackdropTreatment()
        setPadding(style.dp(14), style.dp(6), style.dp(10), style.dp(6))
        visibility = GONE
    }

    fun arrange(message: TextView, action: Button) {
        message.setTextColor(warningStyle.warningInk)
        message.layoutParams = if (inline) LayoutParams(0, -2, 1f) else LayoutParams(-1, -2)
        action.layoutParams = LayoutParams(-2, -2).apply {
            if (inline) marginStart = style.dp(12) else topMargin = style.dp(2)
        }
        if (inline) action.maxWidth = style.dp(resources.configuration.screenWidthDp / 3)
    }

    fun updateVisibility() {
        visibility = if ((0 until childCount).any { getChildAt(it).visibility == View.VISIBLE }) VISIBLE else GONE
    }
}
