package io.openhoyi.session

/** Additional host preflight shared by scan-start and the last-moment scan-result callback.
 * Coffee target/recovery matching and credential authorization still run at dispatch in the host. */
object AutomaticConnectionGate {
    fun allows(role:DeviceRole,enabled:Boolean,paused:Boolean,visible:Boolean,selecting:Boolean,
        manualShot:Boolean,shot:ExtractionState,shotRecoveryPending:Boolean,settingsRecoveryPending:Boolean,
        ordinaryWorkBusy:Boolean):Boolean {
        if(!enabled || paused || selecting || manualShot || ordinaryWorkBusy)return false
        return if(role==DeviceRole.COFFEE)
            (visible || DeviceConnectionGate.unsettled(shot)) && shot !in setOf(
                ExtractionState.STARTING,ExtractionState.RUNNING,ExtractionState.STOP_REQUESTED)
        else visible && !DeviceConnectionGate.unsettled(shot) && !shotRecoveryPending && !settingsRecoveryPending
    }

    /** Active Studio preheat only uses the coffee channel and must not block scale auto-reconnect.
     * Residual quiet non-safety writes (`SETTING`, `CUP_RESET`, `SLEEP_SCHEDULE`, `SLEEP_NOW`) never
     * silently deadlock auto-reconnect; active in-flight writes remain gated via `cupOrScheduleBusy`.
     * Unresolved/cancelling preheat and corrupt `UNKNOWN` records still gate both roles. */
    fun allows(
        role: DeviceRole,
        enabled: Boolean,
        paused: Boolean,
        visible: Boolean,
        selecting: Boolean,
        manualShot: Boolean,
        shot: ExtractionState,
        shotRecoveryPending: Boolean,
        machineWriteRecoveryKind: MachineWriteRecoveryState.Kind?,
        cupOrScheduleBusy: Boolean,
        brewPreparationState: BrewPreparation.State,
    ): Boolean {
        val normalPreheat = brewPreparationState in setOf(
            BrewPreparation.State.WRITING,
            BrewPreparation.State.WAITING_TEMP,
            BrewPreparation.State.READY,
        )
        val blockingKind = machineWriteRecoveryKind != null &&
            !MachineRecoveryWarningPolicy.isQuietNonSafety(machineWriteRecoveryKind)
        val writeRecoveryPending = if (role == DeviceRole.BOOKOO) {
            blockingKind &&
                !(machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT && normalPreheat)
        } else {
            blockingKind
        }
        val ordinaryWorkBusy = if (role == DeviceRole.BOOKOO) {
            cupOrScheduleBusy || (brewPreparationState != BrewPreparation.State.IDLE && !normalPreheat)
        } else {
            cupOrScheduleBusy || brewPreparationState != BrewPreparation.State.IDLE
        }
        return allows(
            role, enabled, paused, visible, selecting, manualShot, shot,
            shotRecoveryPending, writeRecoveryPending, ordinaryWorkBusy,
        )
    }
}
