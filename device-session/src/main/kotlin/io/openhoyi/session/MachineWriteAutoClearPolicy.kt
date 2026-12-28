package io.openhoyi.session

/**
 * Pure, deterministic policy for:
 * 1. Auto-clearing stale unconfirmed machine write reminders when the **same** coffee machine
 *    reconnects (or resumes healthy telemetry) and reports a definite live status frame.
 * 2. Allowing explicit user-confirmed dismissal of non-corrupt reminders (including while offline
 *    or connected to a different coffee machine) without ever dispatching outbound BLE commands.
 *
 * Safety invariants:
 * - Cross-machine isolation: telemetry from machine B never clears a pending record bound to machine A.
 * - Downlink fault preservation: PR #363 uplink-only degraded mode (`downlinkControlUnresponsive`)
 *   never auto-clears pending writes.
 * - In-flight protection: active writes (`WRITING`, `WAITING_*`, `CANCELLING`, `READY`) are never
 *   cleared by incoming telemetry or dismissal.
 * - Corrupt records (`Kind.UNKNOWN`) and opaque V2 fences are never auto-cleared or blindly dismissed.
 */
object MachineWriteAutoClearPolicy {
    enum class LiveStatusFrame {
        IDLE_AWAKE_CLEAR,
        IDLE_ASLEEP,
        IDLE_OTHER,
        EXTRACTION_ACTIVE,
        EXTRACTION_BREW_WAIT,
        SETTINGS,
        SLEEP_PART,
    }

    data class AutoClearFacts(
        val recoveryKind: MachineWriteRecoveryState.Kind?,
        val recoveryMatchesConnectedDevice: Boolean,
        val connectedReady: Boolean,
        val connectedAddressPresent: Boolean,
        val downlinkControlUnresponsive: Boolean,
        val opaqueV2RecoveryFence: Boolean,
        val splitOwned: Boolean,
        val frame: LiveStatusFrame,
        val frameFresh: Boolean,
        val brewState: BrewPreparation.State,
        val brewWaitConsumedByActiveShot: Boolean,
        val settingsState: SettingsWriteTracker.State,
        val cupResetState: CupResetTracker.State,
        val scheduleState: SleepScheduleWriteTracker.State,
        val sleepNowState: SleepNowTracker.State,
        val idleSerialAfterBoundary: Boolean,
        val sleepSerialAfterBoundary: Boolean,
        val settingsFreshAfterBoundary: Boolean,
        val cupPairMatchedAfterBoundary: Boolean,
        val schedulePairFreshAfterBoundary: Boolean,
        val hasFreshAwakeOrAsleepIdle: Boolean,
    )

    enum class Target {
        NONE,
        BREW_WAIT_RECORD,
        BREW_PREPARATION_MEMORY_ONLY,
        SLEEP_NOW_RECORD,
        SLEEP_NOW_MEMORY_ONLY,
        SETTING_RECORD,
        SETTING_MEMORY_ONLY,
        CUP_RESET_RECORD,
        SLEEP_SCHEDULE_RECORD,
    }

    fun evaluateAutoClear(facts: AutoClearFacts): Target {
        if (!facts.connectedReady ||
            !facts.connectedAddressPresent ||
            facts.downlinkControlUnresponsive ||
            facts.opaqueV2RecoveryFence ||
            facts.splitOwned ||
            !facts.frameFresh
        ) {
            return Target.NONE
        }
        val kind = facts.recoveryKind
        if (kind != null) {
            if (kind == MachineWriteRecoveryState.Kind.UNKNOWN || !facts.recoveryMatchesConnectedDevice) {
                return Target.NONE
            }
            return when (kind) {
                MachineWriteRecoveryState.Kind.BREW_WAIT -> {
                    if (facts.brewWaitConsumedByActiveShot || MachineRecoveryActivity.isBusy(facts.brewState)) {
                        Target.NONE
                    } else if (qualifiesForBrewWait(facts)) {
                        Target.BREW_WAIT_RECORD
                    } else {
                        Target.NONE
                    }
                }
                MachineWriteRecoveryState.Kind.SLEEP_NOW -> {
                    if (MachineRecoveryActivity.isBusy(facts.sleepNowState) ||
                        facts.sleepNowState == SleepNowTracker.State.CONFIRMED
                    ) {
                        Target.NONE
                    } else if (qualifiesForSleepNow(facts)) {
                        Target.SLEEP_NOW_RECORD
                    } else {
                        Target.NONE
                    }
                }
                MachineWriteRecoveryState.Kind.SETTING -> {
                    if (MachineRecoveryActivity.isBusy(facts.settingsState) ||
                        facts.settingsState == SettingsWriteTracker.State.CONFIRMED
                    ) {
                        Target.NONE
                    } else if (qualifiesForSetting(facts)) {
                        Target.SETTING_RECORD
                    } else {
                        Target.NONE
                    }
                }
                MachineWriteRecoveryState.Kind.CUP_RESET -> {
                    if (MachineRecoveryActivity.isBusy(facts.cupResetState) ||
                        facts.cupResetState == CupResetTracker.State.CONFIRMED
                    ) {
                        Target.NONE
                    } else if (qualifiesForCupReset(facts)) {
                        Target.CUP_RESET_RECORD
                    } else {
                        Target.NONE
                    }
                }
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> {
                    if (MachineRecoveryActivity.isBusy(facts.scheduleState) ||
                        facts.scheduleState == SleepScheduleWriteTracker.State.CONFIRMED
                    ) {
                        Target.NONE
                    } else if (qualifiesForSleepSchedule(facts)) {
                        Target.SLEEP_SCHEDULE_RECORD
                    } else {
                        Target.NONE
                    }
                }
                MachineWriteRecoveryState.Kind.UNKNOWN -> Target.NONE
            }
        }

        // No durable machineWriteRecovery record, but an in-memory tracker may still be UNKNOWN.
        if (facts.brewState == BrewPreparation.State.UNKNOWN && qualifiesForBrewWait(facts)) {
            return Target.BREW_PREPARATION_MEMORY_ONLY
        }
        if (facts.sleepNowState == SleepNowTracker.State.UNKNOWN && qualifiesForSleepNow(facts)) {
            return Target.SLEEP_NOW_MEMORY_ONLY
        }
        if (facts.settingsState == SettingsWriteTracker.State.UNKNOWN && qualifiesForSetting(facts)) {
            return Target.SETTING_MEMORY_ONLY
        }
        return Target.NONE
    }

    private fun qualifiesForBrewWait(facts: AutoClearFacts): Boolean = when (facts.frame) {
        LiveStatusFrame.IDLE_AWAKE_CLEAR,
        LiveStatusFrame.IDLE_ASLEEP -> facts.idleSerialAfterBoundary
        LiveStatusFrame.EXTRACTION_ACTIVE -> true
        LiveStatusFrame.EXTRACTION_BREW_WAIT,
        LiveStatusFrame.IDLE_OTHER,
        LiveStatusFrame.SETTINGS,
        LiveStatusFrame.SLEEP_PART -> false
    }

    private fun qualifiesForSleepNow(facts: AutoClearFacts): Boolean = when (facts.frame) {
        LiveStatusFrame.IDLE_AWAKE_CLEAR,
        LiveStatusFrame.IDLE_ASLEEP -> facts.sleepSerialAfterBoundary
        LiveStatusFrame.EXTRACTION_ACTIVE -> true
        else -> false
    }

    private fun qualifiesForSetting(facts: AutoClearFacts): Boolean {
        if (!facts.settingsFreshAfterBoundary) return false
        return when (facts.frame) {
            LiveStatusFrame.IDLE_AWAKE_CLEAR,
            LiveStatusFrame.IDLE_ASLEEP,
            LiveStatusFrame.EXTRACTION_ACTIVE -> true
            LiveStatusFrame.SETTINGS -> facts.hasFreshAwakeOrAsleepIdle
            else -> false
        }
    }

    private fun qualifiesForCupReset(facts: AutoClearFacts): Boolean {
        if (!facts.cupPairMatchedAfterBoundary) return false
        return when (facts.frame) {
            LiveStatusFrame.IDLE_AWAKE_CLEAR,
            LiveStatusFrame.IDLE_ASLEEP,
            LiveStatusFrame.SETTINGS -> facts.hasFreshAwakeOrAsleepIdle
            else -> false
        }
    }

    private fun qualifiesForSleepSchedule(facts: AutoClearFacts): Boolean {
        if (!facts.schedulePairFreshAfterBoundary) return false
        return when (facts.frame) {
            LiveStatusFrame.IDLE_AWAKE_CLEAR,
            LiveStatusFrame.IDLE_ASLEEP,
            LiveStatusFrame.SLEEP_PART -> facts.hasFreshAwakeOrAsleepIdle
            else -> false
        }
    }

    data class UserDismissFacts(
        val recoveryKind: MachineWriteRecoveryState.Kind?,
        val manualSafetyPending: Boolean,
        val opaqueV2RecoveryFence: Boolean,
        val splitOwned: Boolean,
        val shotActive: Boolean,
        val brewWaitConsumedByActiveShot: Boolean,
        val brewState: BrewPreparation.State,
        val settingsState: SettingsWriteTracker.State,
        val cupResetState: CupResetTracker.State,
        val scheduleState: SleepScheduleWriteTracker.State,
        val sleepNowState: SleepNowTracker.State,
    )

    fun evaluateUserDismiss(facts: UserDismissFacts): Target {
        if (facts.manualSafetyPending || facts.opaqueV2RecoveryFence || facts.splitOwned) {
            return Target.NONE
        }
        val kind = facts.recoveryKind
        if (kind != null) {
            return when (kind) {
                MachineWriteRecoveryState.Kind.BREW_WAIT ->
                    if (!facts.shotActive && !facts.brewWaitConsumedByActiveShot &&
                        !MachineRecoveryActivity.isBusy(facts.brewState)
                    ) Target.BREW_WAIT_RECORD else Target.NONE
                MachineWriteRecoveryState.Kind.SLEEP_NOW ->
                    if (!MachineRecoveryActivity.isBusy(facts.sleepNowState)) Target.SLEEP_NOW_RECORD else Target.NONE
                MachineWriteRecoveryState.Kind.SETTING ->
                    if (!MachineRecoveryActivity.isBusy(facts.settingsState)) Target.SETTING_RECORD else Target.NONE
                MachineWriteRecoveryState.Kind.CUP_RESET ->
                    if (!MachineRecoveryActivity.isBusy(facts.cupResetState)) Target.CUP_RESET_RECORD else Target.NONE
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE ->
                    if (!MachineRecoveryActivity.isBusy(facts.scheduleState)) Target.SLEEP_SCHEDULE_RECORD else Target.NONE
                MachineWriteRecoveryState.Kind.UNKNOWN -> Target.NONE
            }
        }
        return when {
            facts.brewState == BrewPreparation.State.UNKNOWN && !facts.shotActive -> Target.BREW_PREPARATION_MEMORY_ONLY
            facts.sleepNowState == SleepNowTracker.State.UNKNOWN -> Target.SLEEP_NOW_MEMORY_ONLY
            facts.settingsState == SettingsWriteTracker.State.UNKNOWN -> Target.SETTING_MEMORY_ONLY
            else -> Target.NONE
        }
    }
}
