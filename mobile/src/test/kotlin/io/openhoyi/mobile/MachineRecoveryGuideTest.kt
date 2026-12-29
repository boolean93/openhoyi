package io.openhoyi.mobile

import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.MachineWriteRecoveryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineRecoveryGuideTest {
    @Test fun settingRecoveryShowsThreeStepChecklistAndReadOnlyRefreshWhenDisconnectedOrStale() {
        val disconnected = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SETTING,
            connectedOriginal = false,
            awakeIdle = false,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = false,
            refreshBusy = false,
            pendingChange = MachineSettingChange.Light(true),
            unsentQueueCount = 2,
        )
        assertEquals(3, disconnected.steps.size)
        assertTrue(disconnected.canConnect)
        assertFalse(disconnected.canRefreshReadback)
        assertFalse(disconnected.canAcknowledge)
        assertEquals(2, disconnected.unsentQueueCount)

        val needsReadback = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SETTING,
            connectedOriginal = true,
            awakeIdle = true,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = true,
            refreshBusy = false,
        )
        assertFalse(needsReadback.canConnect)
        assertTrue(needsReadback.canRefreshReadback)
        assertFalse(needsReadback.canAcknowledge)
        assertTrue(needsReadback.steps[0].satisfied)
        assertTrue(needsReadback.steps[1].satisfied)
        assertFalse(needsReadback.steps[2].satisfied)

        val needsReconnect = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SETTING,
            connectedOriginal = true,
            awakeIdle = true,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = false,
            refreshBusy = false,
        )
        assertTrue(needsReconnect.needsReconnectForBaseline)
        assertFalse(needsReconnect.canAcknowledge)

        val readyToClear = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SETTING,
            connectedOriginal = true,
            awakeIdle = true,
            freshEvidenceReady = true,
            canAcknowledge = true,
            canRefreshReadback = false,
            refreshBusy = false,
        )
        assertTrue(readyToClear.canAcknowledge)
        assertTrue(readyToClear.steps.all { it.satisfied })

        // Transient idle gap (awakeIdle = false) must not trigger false reconnect prompts.
        val transientIdleGap = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SLEEP_SCHEDULE,
            connectedOriginal = true,
            awakeIdle = false,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = false,
            refreshBusy = false,
        )
        assertFalse(transientIdleGap.needsReconnectForBaseline)
        assertFalse(transientIdleGap.canConnect)
        assertFalse(transientIdleGap.canAcknowledge)

        // Connected & awake schedule recovery with read-only 0x01 available never asks to reconnect.
        val sameConnectionScheduleRefresh = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SLEEP_SCHEDULE,
            connectedOriginal = true,
            awakeIdle = true,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = true,
            refreshBusy = false,
        )
        assertFalse(sameConnectionScheduleRefresh.needsReconnectForBaseline)
        assertTrue(sameConnectionScheduleRefresh.canRefreshReadback)
        assertFalse(sameConnectionScheduleRefresh.canConnect)
    }

    @Test fun unrecognizedRecordNeverAllowsClearOrConnectBypass() {
        val guide = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.fromWriteKind(MachineWriteRecoveryState.Kind.UNKNOWN),
            connectedOriginal = true,
            awakeIdle = true,
            freshEvidenceReady = true,
            canAcknowledge = true,
            canRefreshReadback = true,
            refreshBusy = false,
        )
        assertTrue(guide.isUnrecognized)
        assertTrue(guide.steps.isEmpty())
        assertFalse(guide.canAcknowledge)
        assertFalse(guide.canDismiss)
        assertFalse(guide.canConnect)
        assertFalse(guide.canRefreshReadback)
    }

    @Test fun quietNonSafetyWriteKindsSuppressRecoveryGuideWhileSafetyKindsRemainVisible() {
        for (quietKind in listOf(
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
        )) {
            assertNull(MachineRecoveryGuide.visibleKindForWrite(quietKind))
            assertNull(MachineRecoveryGuide.visibleKindForWrite(quietKind, BrewPreparation.State.UNKNOWN))
        }
        assertEquals(
            MachineRecoveryGuide.Kind.BREW_WAIT,
            MachineRecoveryGuide.visibleKindForWrite(MachineWriteRecoveryState.Kind.BREW_WAIT, BrewPreparation.State.IDLE),
        )
        assertEquals(
            MachineRecoveryGuide.Kind.BREW_WAIT,
            MachineRecoveryGuide.visibleKindForWrite(MachineWriteRecoveryState.Kind.BREW_WAIT, BrewPreparation.State.UNKNOWN),
        )
        assertNull(
            MachineRecoveryGuide.visibleKindForWrite(
                MachineWriteRecoveryState.Kind.BREW_WAIT,
                BrewPreparation.State.IDLE,
                consumedByActiveShot = true,
            ),
        )
        assertEquals(
            MachineRecoveryGuide.Kind.UNKNOWN,
            MachineRecoveryGuide.visibleKindForWrite(MachineWriteRecoveryState.Kind.UNKNOWN),
        )
    }

    @Test fun brewWaitRecoveryAllowsOfflineDismissWhileShotAndSplitNeverRelaxSafetyGate() {
        val offlinePreheat = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.BREW_WAIT,
            connectedOriginal = false,
            awakeIdle = false,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = false,
            refreshBusy = false,
            canDismiss = true,
        )
        assertTrue("Expected offline dismiss enabled for BREW_WAIT", offlinePreheat.canDismiss)
        assertFalse(offlinePreheat.canAcknowledge)
        assertTrue("Dismissible preheat reminder must omit redundant step checklist", offlinePreheat.steps.isEmpty())

        val shotOffline = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SHOT,
            connectedOriginal = false,
            awakeIdle = false,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = false,
            refreshBusy = false,
            canDismiss = true,
        )
        assertFalse(shotOffline.canDismiss)
        assertEquals(2, shotOffline.steps.size)

        val splitOffline = MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.Kind.SPLIT,
            connectedOriginal = false,
            awakeIdle = false,
            freshEvidenceReady = false,
            canAcknowledge = false,
            canRefreshReadback = false,
            refreshBusy = false,
            isSplit = true,
            canDismiss = true,
        )
        assertFalse(splitOffline.canDismiss)
        assertEquals(3, splitOffline.steps.size)
    }
}
