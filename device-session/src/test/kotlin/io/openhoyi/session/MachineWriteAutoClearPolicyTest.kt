package io.openhoyi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineWriteAutoClearPolicyTest {
    private fun baseAutoFacts(
        recoveryKind: MachineWriteRecoveryState.Kind? = MachineWriteRecoveryState.Kind.BREW_WAIT,
        recoveryMatchesConnectedDevice: Boolean = true,
        connectedReady: Boolean = true,
        connectedAddressPresent: Boolean = true,
        downlinkControlUnresponsive: Boolean = false,
        opaqueV2RecoveryFence: Boolean = false,
        splitOwned: Boolean = false,
        frame: MachineWriteAutoClearPolicy.LiveStatusFrame = MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_AWAKE_CLEAR,
        frameFresh: Boolean = true,
        brewState: BrewPreparation.State = BrewPreparation.State.UNKNOWN,
        brewWaitConsumedByActiveShot: Boolean = false,
        settingsState: SettingsWriteTracker.State = SettingsWriteTracker.State.IDLE,
        cupResetState: CupResetTracker.State = CupResetTracker.State.IDLE,
        scheduleState: SleepScheduleWriteTracker.State = SleepScheduleWriteTracker.State.IDLE,
        sleepNowState: SleepNowTracker.State = SleepNowTracker.State.IDLE,
        idleSerialAfterBoundary: Boolean = true,
        sleepSerialAfterBoundary: Boolean = true,
        settingsFreshAfterBoundary: Boolean = true,
        cupPairMatchedAfterBoundary: Boolean = true,
        schedulePairFreshAfterBoundary: Boolean = true,
        hasFreshAwakeOrAsleepIdle: Boolean = true,
    ) = MachineWriteAutoClearPolicy.AutoClearFacts(
        recoveryKind = recoveryKind,
        recoveryMatchesConnectedDevice = recoveryMatchesConnectedDevice,
        connectedReady = connectedReady,
        connectedAddressPresent = connectedAddressPresent,
        downlinkControlUnresponsive = downlinkControlUnresponsive,
        opaqueV2RecoveryFence = opaqueV2RecoveryFence,
        splitOwned = splitOwned,
        frame = frame,
        frameFresh = frameFresh,
        brewState = brewState,
        brewWaitConsumedByActiveShot = brewWaitConsumedByActiveShot,
        settingsState = settingsState,
        cupResetState = cupResetState,
        scheduleState = scheduleState,
        sleepNowState = sleepNowState,
        idleSerialAfterBoundary = idleSerialAfterBoundary,
        sleepSerialAfterBoundary = sleepSerialAfterBoundary,
        settingsFreshAfterBoundary = settingsFreshAfterBoundary,
        cupPairMatchedAfterBoundary = cupPairMatchedAfterBoundary,
        schedulePairFreshAfterBoundary = schedulePairFreshAfterBoundary,
        hasFreshAwakeOrAsleepIdle = hasFreshAwakeOrAsleepIdle,
    )

    @Test fun sameMachineFreshIdleOrActiveExtractionAutoClearsBrewWaitUnknown() {
        // Fresh awake clear idle frame auto-clears BREW_WAIT (both UNKNOWN and post-restart IDLE).
        for (state in listOf(
            BrewPreparation.State.UNKNOWN,
            BrewPreparation.State.IDLE,
            BrewPreparation.State.CANCEL_WRITTEN,
            BrewPreparation.State.FAILED,
        )) {
            assertEquals(
                MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD,
                MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(brewState = state)),
            )
        }
        // Fresh sleeping idle frame (machine asleep -> definitely not preheating) also auto-clears.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(frame = MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_ASLEEP),
            ),
        )
        // Fresh active extraction frame (!brewWait) auto-clears stale BREW_WAIT.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    frame = MachineWriteAutoClearPolicy.LiveStatusFrame.EXTRACTION_ACTIVE,
                    idleSerialAfterBoundary = false,
                ),
            ),
        )
        // Extraction frame with brewWait=true means machine IS still in preheat wait -> do NOT auto-clear.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(frame = MachineWriteAutoClearPolicy.LiveStatusFrame.EXTRACTION_BREW_WAIT),
            ),
        )
        // Stale idle serial (not strictly after boundary) -> do NOT auto-clear.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(idleSerialAfterBoundary = false)),
        )
    }

    @Test fun crossMachineIsolationNeverClearsMachineARecordFromMachineBTelemetry() {
        val memory = object : MachineWriteRecoveryState.Storage {
            private var record = MachineWriteRecoveryState.Record(null, null)
            override fun read() = record
            override fun write(record: MachineWriteRecoveryState.Record): Boolean {
                this.record = record
                return true
            }
        }
        val recovery = MachineWriteRecoveryState(memory)
        assertTrue(recovery.arm(MachineWriteRecoveryState.Kind.BREW_WAIT, "AA:BB:CC:DD:EE:01"))
        assertFalse(recovery.matchesDevice("AA:BB:CC:DD:EE:02"))
        assertTrue(recovery.matchesDevice("aa:bb:cc:dd:ee:01"))

        for (kind in listOf(
            MachineWriteRecoveryState.Kind.BREW_WAIT,
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
        )) {
            assertEquals(
                MachineWriteAutoClearPolicy.Target.NONE,
                MachineWriteAutoClearPolicy.evaluateAutoClear(
                    baseAutoFacts(
                        recoveryKind = kind,
                        recoveryMatchesConnectedDevice = recovery.matchesDevice("AA:BB:CC:DD:EE:02"),
                        frame = MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_AWAKE_CLEAR,
                    ),
                ),
            )
            assertEquals(
                MachineWriteAutoClearPolicy.Target.NONE,
                MachineWriteAutoClearPolicy.evaluateAutoClear(
                    baseAutoFacts(
                        recoveryKind = kind,
                        recoveryMatchesConnectedDevice = recovery.matchesDevice("AA:BB:CC:DD:EE:02"),
                        frame = MachineWriteAutoClearPolicy.LiveStatusFrame.EXTRACTION_ACTIVE,
                    ),
                ),
            )
        }
    }

    @Test fun downlinkFaultInFlightBusyAndCorruptRecordsNeverAutoClear() {
        // PR #363 uplink-only degraded mode must NEVER auto-clear unknown writes.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(downlinkControlUnresponsive = true)),
        )
        // Disconnected or stale frame never auto-clears.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(connectedReady = false)),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(frameFresh = false)),
        )
        // Active in-flight preheat or cancel must NEVER auto-clear.
        for (busy in listOf(
            BrewPreparation.State.WRITING,
            BrewPreparation.State.WAITING_TEMP,
            BrewPreparation.State.READY,
            BrewPreparation.State.CANCELLING,
        )) {
            assertEquals(
                MachineWriteAutoClearPolicy.Target.NONE,
                MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(brewState = busy)),
            )
        }
        // BREW_WAIT currently consumed by an active app shot is owned by watchShot completion, not auto-clear.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    brewState = BrewPreparation.State.IDLE,
                    brewWaitConsumedByActiveShot = true,
                    frame = MachineWriteAutoClearPolicy.LiveStatusFrame.EXTRACTION_ACTIVE,
                ),
            ),
        )
        // Corrupt Kind.UNKNOWN and opaque V2 fences never auto-clear.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(recoveryKind = MachineWriteRecoveryState.Kind.UNKNOWN),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(opaqueV2RecoveryFence = true)),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(baseAutoFacts(splitOwned = true)),
        )
    }

    @Test fun settingSleepCupAndScheduleAutoClearOnlyWithFreshSameMachineEvidence() {
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SLEEP_NOW_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SLEEP_NOW,
                    sleepNowState = SleepNowTracker.State.UNKNOWN,
                ),
            ),
        )
        // Busy WAITING_ASLEEP or just-CONFIRMED must not be intercepted by auto-clear.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SLEEP_NOW,
                    sleepNowState = SleepNowTracker.State.WAITING_ASLEEP,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SLEEP_NOW,
                    sleepNowState = SleepNowTracker.State.CONFIRMED,
                ),
            ),
        )

        // SETTING requires fresh settings readback + fresh idle/extraction.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SETTING_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SETTING,
                    settingsState = SettingsWriteTracker.State.UNKNOWN,
                    frame = MachineWriteAutoClearPolicy.LiveStatusFrame.SETTINGS,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SETTING,
                    settingsState = SettingsWriteTracker.State.UNKNOWN,
                    settingsFreshAfterBoundary = false,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SETTING,
                    settingsState = SettingsWriteTracker.State.CONFIRMED,
                ),
            ),
        )

        // CUP_RESET and SLEEP_SCHEDULE auto-clear only once matched fresh pairs arrive.
        assertEquals(
            MachineWriteAutoClearPolicy.Target.CUP_RESET_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.CUP_RESET,
                    cupResetState = CupResetTracker.State.UNKNOWN,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.CUP_RESET,
                    cupResetState = CupResetTracker.State.UNKNOWN,
                    cupPairMatchedAfterBoundary = false,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SLEEP_SCHEDULE_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
                    scheduleState = SleepScheduleWriteTracker.State.UNKNOWN,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
                    scheduleState = SleepScheduleWriteTracker.State.UNKNOWN,
                    schedulePairFreshAfterBoundary = false,
                ),
            ),
        )
    }

    @Test fun standaloneMemoryUnknownTrackersAutoClearOnSameMachineHealthyTelemetry() {
        assertEquals(
            MachineWriteAutoClearPolicy.Target.BREW_PREPARATION_MEMORY_ONLY,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(recoveryKind = null, brewState = BrewPreparation.State.UNKNOWN),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SLEEP_NOW_MEMORY_ONLY,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = null,
                    brewState = BrewPreparation.State.IDLE,
                    sleepNowState = SleepNowTracker.State.UNKNOWN,
                ),
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SETTING_MEMORY_ONLY,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                baseAutoFacts(
                    recoveryKind = null,
                    brewState = BrewPreparation.State.IDLE,
                    settingsState = SettingsWriteTracker.State.UNKNOWN,
                ),
            ),
        )
    }

    @Test fun offlineUserDismissPermitsManualClearWhileBlockingActiveCorruptOrManualShotSafety() {
        fun dismiss(
            kind: MachineWriteRecoveryState.Kind? = MachineWriteRecoveryState.Kind.BREW_WAIT,
            manualSafetyPending: Boolean = false,
            opaqueV2RecoveryFence: Boolean = false,
            splitOwned: Boolean = false,
            shotActive: Boolean = false,
            brewWaitConsumedByActiveShot: Boolean = false,
            brewState: BrewPreparation.State = BrewPreparation.State.UNKNOWN,
            settingsState: SettingsWriteTracker.State = SettingsWriteTracker.State.IDLE,
            sleepNowState: SleepNowTracker.State = SleepNowTracker.State.IDLE,
        ) = MachineWriteAutoClearPolicy.evaluateUserDismiss(
            MachineWriteAutoClearPolicy.UserDismissFacts(
                recoveryKind = kind,
                manualSafetyPending = manualSafetyPending,
                opaqueV2RecoveryFence = opaqueV2RecoveryFence,
                splitOwned = splitOwned,
                shotActive = shotActive,
                brewWaitConsumedByActiveShot = brewWaitConsumedByActiveShot,
                brewState = brewState,
                settingsState = settingsState,
                cupResetState = CupResetTracker.State.IDLE,
                scheduleState = SleepScheduleWriteTracker.State.IDLE,
                sleepNowState = sleepNowState,
            ),
        )

        assertEquals(MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD, dismiss())
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SETTING_RECORD,
            dismiss(kind = MachineWriteRecoveryState.Kind.SETTING, settingsState = SettingsWriteTracker.State.UNKNOWN),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.SLEEP_NOW_RECORD,
            dismiss(kind = MachineWriteRecoveryState.Kind.SLEEP_NOW, sleepNowState = SleepNowTracker.State.UNKNOWN),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            dismiss(kind = MachineWriteRecoveryState.Kind.UNKNOWN),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            dismiss(manualSafetyPending = true),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            dismiss(opaqueV2RecoveryFence = true),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            dismiss(shotActive = true),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            dismiss(brewState = BrewPreparation.State.WAITING_TEMP),
        )
    }
}
