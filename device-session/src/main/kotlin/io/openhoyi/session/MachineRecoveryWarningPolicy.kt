package io.openhoyi.session

/** Selects the existing recovery warning without storing, clearing, confirming or replaying a write.
 * Non-safety routine writes (`SETTING`, `CUP_RESET`, `SLEEP_SCHEDULE`, `SLEEP_NOW`) are reconciled
 * silently in the background without surfacing warnings or deadlocking user actions.
 * Normal preheat progress is displayed elsewhere; hiding its advisory never clears the durable kind.
 */
object MachineRecoveryWarningPolicy {
    fun isQuietNonSafety(kind: MachineWriteRecoveryState.Kind?): Boolean = kind in setOf(
        MachineWriteRecoveryState.Kind.SETTING,
        MachineWriteRecoveryState.Kind.CUP_RESET,
        MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
        MachineWriteRecoveryState.Kind.SLEEP_NOW,
    )

    fun warningKind(
        kind: MachineWriteRecoveryState.Kind?,
        preparation: BrewPreparation.State,
        consumedByActiveShot: Boolean = false,
    ): MachineWriteRecoveryState.Kind? =
        when (kind) {
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW -> null
            MachineWriteRecoveryState.Kind.BREW_WAIT -> if (consumedByActiveShot || preparation in setOf(
                BrewPreparation.State.WRITING, BrewPreparation.State.WAITING_TEMP,
                BrewPreparation.State.READY)) null else kind
            else -> kind
        }
}
