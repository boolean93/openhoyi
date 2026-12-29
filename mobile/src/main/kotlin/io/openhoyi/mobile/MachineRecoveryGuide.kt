package io.openhoyi.mobile

import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.MachineRecoveryWarningPolicy
import io.openhoyi.session.MachineWriteRecoveryState

/**
 * Pure presentation model for in-place recovery guidance.
 * It strictly mirrors service-side evidence and never relaxes any acknowledgement gate.
 */
internal data class MachineRecoveryGuide(
    val kind: Kind,
    val titleRes: Int,
    val bodyRes: Int,
    val pendingChange: MachineSettingChange? = null,
    val unsentQueueCount: Int = 0,
    val steps: List<Step>,
    val canConnect: Boolean,
    val needsReconnectForBaseline: Boolean = false,
    val canRefreshReadback: Boolean,
    val refreshBusy: Boolean,
    val canAcknowledge: Boolean,
    val canDismiss: Boolean = false,
    val isSplit: Boolean = false,
    val isUnrecognized: Boolean = false,
) {
    enum class Kind { SETTING, SLEEP_SCHEDULE, CUP_RESET, SLEEP_NOW, BREW_WAIT, SHOT, SPLIT, UNKNOWN }
    data class Step(val labelRes: Int, val satisfied: Boolean)

    companion object {
        fun build(
            kind: Kind,
            connectedOriginal: Boolean,
            awakeIdle: Boolean,
            freshEvidenceReady: Boolean,
            canAcknowledge: Boolean,
            canRefreshReadback: Boolean,
            refreshBusy: Boolean,
            pendingChange: MachineSettingChange? = null,
            unsentQueueCount: Int = 0,
            isSplit: Boolean = false,
            canDismiss: Boolean = false,
        ): MachineRecoveryGuide {
            val isUnrecognized = kind == Kind.UNKNOWN
            val titleRes = when (kind) {
                Kind.SETTING -> R.string.recovery_guide_title_setting
                Kind.SLEEP_SCHEDULE -> R.string.recovery_guide_title_schedule
                Kind.CUP_RESET -> R.string.recovery_guide_title_cups
                Kind.SLEEP_NOW -> R.string.recovery_guide_title_sleep
                Kind.BREW_WAIT -> R.string.recovery_guide_title_preheat
                Kind.SHOT -> R.string.recovery_guide_title_shot
                Kind.SPLIT -> R.string.recovery_guide_title_setting
                Kind.UNKNOWN -> R.string.recovery_guide_title_unknown
            }
            val bodyRes = when (kind) {
                Kind.SETTING -> R.string.recovery_guide_body_setting
                Kind.SLEEP_SCHEDULE -> R.string.recovery_guide_body_schedule
                Kind.CUP_RESET -> R.string.recovery_guide_body_cups
                Kind.SLEEP_NOW -> R.string.recovery_guide_body_sleep
                Kind.BREW_WAIT -> R.string.recovery_guide_body_preheat
                Kind.SHOT -> R.string.recovery_guide_body_shot
                Kind.SPLIT -> R.string.recovery_guide_body_setting
                Kind.UNKNOWN -> R.string.recovery_guide_body_unknown
            }
            val allowDismiss = canDismiss && !isUnrecognized && !isSplit && kind != Kind.SHOT
            val steps = if (allowDismiss) {
                emptyList()
            } else {
                when (kind) {
                    Kind.UNKNOWN -> emptyList()
                    Kind.SLEEP_NOW -> listOf(
                        Step(R.string.recovery_guide_step_connect, connectedOriginal),
                        Step(R.string.recovery_guide_step_sleep_state, freshEvidenceReady),
                    )
                    Kind.SHOT -> listOf(
                        Step(R.string.recovery_guide_step_connect, connectedOriginal),
                        Step(R.string.recovery_guide_step_awake, awakeIdle),
                    )
                    Kind.BREW_WAIT -> listOf(
                        Step(R.string.recovery_guide_step_connect, connectedOriginal),
                        Step(R.string.recovery_guide_step_awake, awakeIdle && freshEvidenceReady),
                    )
                    Kind.SLEEP_SCHEDULE -> listOf(
                        Step(R.string.recovery_guide_step_connect, connectedOriginal),
                        Step(R.string.recovery_guide_step_awake, awakeIdle),
                        Step(R.string.recovery_guide_step_schedule, freshEvidenceReady),
                    )
                    Kind.CUP_RESET -> listOf(
                        Step(R.string.recovery_guide_step_connect, connectedOriginal),
                        Step(R.string.recovery_guide_step_awake, awakeIdle),
                        Step(R.string.recovery_guide_step_cups, freshEvidenceReady),
                    )
                    Kind.SETTING, Kind.SPLIT -> listOf(
                        Step(R.string.recovery_guide_step_connect, connectedOriginal),
                        Step(R.string.recovery_guide_step_awake, awakeIdle),
                        Step(R.string.recovery_guide_step_settings, freshEvidenceReady),
                    )
                }
            }
            val needsReconnect = connectedOriginal && awakeIdle && !freshEvidenceReady && !canRefreshReadback &&
                !refreshBusy && !isUnrecognized &&
                kind in setOf(Kind.SETTING, Kind.SPLIT, Kind.SLEEP_SCHEDULE, Kind.CUP_RESET)
            return MachineRecoveryGuide(
                kind = kind,
                titleRes = titleRes,
                bodyRes = bodyRes,
                pendingChange = pendingChange,
                unsentQueueCount = unsentQueueCount,
                steps = steps,
                canConnect = !connectedOriginal && !isUnrecognized,
                needsReconnectForBaseline = needsReconnect,
                canRefreshReadback = connectedOriginal && !freshEvidenceReady && canRefreshReadback && !isUnrecognized,
                refreshBusy = refreshBusy,
                canAcknowledge = canAcknowledge && !isUnrecognized,
                canDismiss = allowDismiss,
                isSplit = isSplit,
                isUnrecognized = isUnrecognized,
            )
        }

        fun fromWriteKind(kind: MachineWriteRecoveryState.Kind): Kind = when (kind) {
            MachineWriteRecoveryState.Kind.SETTING -> Kind.SETTING
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> Kind.SLEEP_SCHEDULE
            MachineWriteRecoveryState.Kind.CUP_RESET -> Kind.CUP_RESET
            MachineWriteRecoveryState.Kind.SLEEP_NOW -> Kind.SLEEP_NOW
            MachineWriteRecoveryState.Kind.BREW_WAIT -> Kind.BREW_WAIT
            MachineWriteRecoveryState.Kind.UNKNOWN -> Kind.UNKNOWN
        }

        /**
         * Resolves the user-visible recovery guide kind for a durable [MachineWriteRecoveryState.Kind].
         * Non-safety writes (`SETTING`, `CUP_RESET`, `SLEEP_SCHEDULE`, `SLEEP_NOW`) are reconciled
         * silently in the background and return `null` so no recovery card is surfaced.
         */
        fun visibleKindForWrite(
            kind: MachineWriteRecoveryState.Kind?,
            preparation: BrewPreparation.State = BrewPreparation.State.IDLE,
            consumedByActiveShot: Boolean = false,
        ): Kind? = MachineRecoveryWarningPolicy.warningKind(kind, preparation, consumedByActiveShot)
            ?.let(::fromWriteKind)
    }
}
