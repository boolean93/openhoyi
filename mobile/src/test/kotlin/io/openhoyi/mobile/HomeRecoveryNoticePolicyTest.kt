package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.MachineWriteRecoveryState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecoveryNoticePolicyTest {
    @Test
    fun quietNonSafetyKindsNeverShowHomeAcknowledgeButton() {
        val quietKinds = listOf(
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
        )
        for (kind in quietKinds) {
            for (phase in BrewPreparation.State.entries) {
                assertFalse(
                    "Home recovery notice must stay hidden for $kind in $phase",
                    HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                        splitRecovery = false,
                        hasManualSafetyMessage = false,
                        machineWriteRecoveryKind = kind,
                        brewPreparationState = phase,
                        brewWaitConsumedByActiveShot = false,
                        machineWriteAcknowledgementAvailable = true,
                        localWriteProgress = false,
                        canDismissWrite = true,
                    ),
                )
            }
        }
    }

    @Test
    fun realSafetyKindsShotSplitDisconnectedBrewWaitAndCorruptUnknownKeepHomeNoticeVisible() {
        // 1. SHOT (manualSafetyMessage)
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = true,
                machineWriteRecoveryKind = null,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = false,
                localWriteProgress = false,
            ),
        )
        // 2. SPLIT recovery
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = true,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = null,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = false,
                localWriteProgress = false,
            ),
        )
        // 3. True disconnected BREW_WAIT (unconsumed, not normal preheat, including offline dismiss)
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = MachineWriteRecoveryState.Kind.BREW_WAIT,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = true,
                localWriteProgress = false,
            ),
        )
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = MachineWriteRecoveryState.Kind.BREW_WAIT,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = false,
                localWriteProgress = false,
                canDismissWrite = true,
            ),
        )
        // Active normal preheat or shot-consumed BREW_WAIT stays quiet
        assertFalse(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = MachineWriteRecoveryState.Kind.BREW_WAIT,
                brewPreparationState = BrewPreparation.State.WAITING_TEMP,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = true,
                localWriteProgress = false,
            ),
        )
        assertFalse(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = MachineWriteRecoveryState.Kind.BREW_WAIT,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = true,
                machineWriteAcknowledgementAvailable = true,
                localWriteProgress = false,
            ),
        )
        // 4. Local write progress suppresses acknowledge button
        assertFalse(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = MachineWriteRecoveryState.Kind.BREW_WAIT,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = true,
                localWriteProgress = true,
            ),
        )
    }
}
