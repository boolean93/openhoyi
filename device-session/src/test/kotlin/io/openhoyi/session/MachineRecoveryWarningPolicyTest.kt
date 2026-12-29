package io.openhoyi.session

import org.junit.Assert.*
import org.junit.Test

class MachineRecoveryWarningPolicyTest {
    @Test fun activePreheatDefersRecoveryWarningWithoutClearingItsKind() {
        for (state in listOf(BrewPreparation.State.WRITING, BrewPreparation.State.WAITING_TEMP, BrewPreparation.State.READY))
            assertNull(MachineRecoveryWarningPolicy.warningKind(MachineWriteRecoveryState.Kind.BREW_WAIT,state))
        for (state in listOf(BrewPreparation.State.IDLE, BrewPreparation.State.CANCELLING,
            BrewPreparation.State.CANCEL_WRITTEN, BrewPreparation.State.FAILED, BrewPreparation.State.UNKNOWN))
            assertEquals(MachineWriteRecoveryState.Kind.BREW_WAIT,
                MachineRecoveryWarningPolicy.warningKind(MachineWriteRecoveryState.Kind.BREW_WAIT,state))
    }

    @Test fun quietNonSafetyKindsNeverEmitWarningsWhileCorruptUnknownRemainsVisible() {
        val quietKinds = listOf(
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
        )
        quietKinds.forEach { kind ->
            assertTrue(MachineRecoveryWarningPolicy.isQuietNonSafety(kind))
            BrewPreparation.State.entries.forEach { phase ->
                assertNull(MachineRecoveryWarningPolicy.warningKind(kind, phase, consumedByActiveShot = false))
                assertNull(MachineRecoveryWarningPolicy.warningKind(kind, phase, consumedByActiveShot = true))
            }
        }
        assertFalse(MachineRecoveryWarningPolicy.isQuietNonSafety(MachineWriteRecoveryState.Kind.BREW_WAIT))
        assertFalse(MachineRecoveryWarningPolicy.isQuietNonSafety(MachineWriteRecoveryState.Kind.UNKNOWN))
        assertFalse(MachineRecoveryWarningPolicy.isQuietNonSafety(null))
        BrewPreparation.State.entries.forEach { phase ->
            assertEquals(
                MachineWriteRecoveryState.Kind.UNKNOWN,
                MachineRecoveryWarningPolicy.warningKind(MachineWriteRecoveryState.Kind.UNKNOWN, phase),
            )
        }
    }

    @Test fun brewWaitConsumedByActiveExtractionSuppressesFalseUnknownWarning() {
        // When startShot() consumes a READY preheat, BrewPreparation transitions to IDLE while
        // MachineWriteRecoveryState retains BREW_WAIT until the shot ends. Suppress the warning
        // during the active shot (including multi-stage pour-overs) so extraction never triggers
        // a false "unknown write" banner.
        assertNull(
            MachineRecoveryWarningPolicy.warningKind(
                MachineWriteRecoveryState.Kind.BREW_WAIT,
                BrewPreparation.State.IDLE,
                consumedByActiveShot = true,
            ),
        )
        // Corrupt UNKNOWN records are never suppressed by consumedByActiveShot.
        assertEquals(
            MachineWriteRecoveryState.Kind.UNKNOWN,
            MachineRecoveryWarningPolicy.warningKind(
                MachineWriteRecoveryState.Kind.UNKNOWN,
                BrewPreparation.State.IDLE,
                consumedByActiveShot = true,
            ),
        )
    }

    @Test fun noPendingRecordDoesNotInventAMachineWarning() {
        BrewPreparation.State.entries.forEach { phase -> assertNull(MachineRecoveryWarningPolicy.warningKind(null,phase)) }
    }
}
