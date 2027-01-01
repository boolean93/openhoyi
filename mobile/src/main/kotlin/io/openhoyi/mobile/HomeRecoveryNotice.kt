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
        canDismissWrite: Boolean = false,
    ): Boolean {
        if (splitRecovery || hasManualSafetyMessage) return true
        if (localWriteProgress || (!machineWriteAcknowledgementAvailable && !canDismissWrite)) return false
        if (MachineRecoveryWarningPolicy.warningKind(
                machineWriteRecoveryKind,
                brewPreparationState,
                brewWaitConsumedByActiveShot,
            ) != null
        ) {
            return true
        }
        return machineWriteRecoveryKind == null &&
            brewPreparationState == BrewPreparation.State.UNKNOWN &&
            canDismissWrite
    }
}

/**
 * Pure geometry policy for top banners on `HomeFragment` so they never collide with the
 * floating top-right "Today's Bean Menu" button (borderless icon + short label "豆单"/"Menu",
 * budgeted up to `96dp` wide including large font + `16dp` end margin + `12dp` breathing gap).
 */
internal object HomeTopBannerLayout {
    const val TODAY_MENU_WIDTH_DP = 96
    const val TODAY_MENU_END_MARGIN_DP = 16
    const val TODAY_MENU_BREATHING_GAP_DP = 12
    const val TOP_OVERLAY_RESERVED_END_DP =
        TODAY_MENU_WIDTH_DP + TODAY_MENU_END_MARGIN_DP + TODAY_MENU_BREATHING_GAP_DP

    /**
     * Extra `marginEnd` (in dp) inside `HomeFragment`'s `content` column so top banners stay
     * comfortably clear of the floating `todayMenuButton` in wide/tablet landscape.
     * In portrait and short landscape (`720×360`), `todayMenuButton` is docked in `MachineHomeView`
     * rather than overlaid on `viewportHost`, so no extra end margin is needed.
     */
    fun topOverlayEndMarginDp(phoneHome: Boolean, shortHome: Boolean, pageSideDp: Int): Int {
        if (phoneHome || shortHome) return 0
        return (TOP_OVERLAY_RESERVED_END_DP - pageSideDp).coerceAtLeast(0)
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
        setPadding(style.dp(14), style.dp(8), style.dp(12), style.dp(8))
        visibility = GONE
    }

    fun arrange(message: TextView, action: Button) {
        message.setTextColor(warningStyle.warningInk)
        message.setSingleLine(false)
        message.maxLines = Int.MAX_VALUE
        message.ellipsize = null
        message.setLineSpacing(style.dp(2).toFloat(), 1.0f)
        message.layoutParams = if (inline) LayoutParams(0, -2, 1f) else LayoutParams(-1, -2)
        action.setSingleLine(true)
        action.maxLines = 1
        action.layoutParams = LayoutParams(-2, -2).apply {
            if (inline) marginStart = style.dp(12) else topMargin = style.dp(6)
        }
        if (inline) action.maxWidth = style.dp(resources.configuration.screenWidthDp / 3)
    }

    fun updateVisibility() {
        visibility = if ((0 until childCount).any { getChildAt(it).visibility == View.VISIBLE }) VISIBLE else GONE
    }
}
