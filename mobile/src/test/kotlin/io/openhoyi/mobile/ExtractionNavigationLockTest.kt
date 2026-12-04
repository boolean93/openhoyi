package io.openhoyi.mobile

import io.openhoyi.session.ExtractionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionNavigationLockTest {
    @Test
    fun locksDuringActiveAppExtractionPreflightAndPassiveShots() {
        assertTrue(ExtractionNavigationLock.isLocked(ExtractionState.STARTING, manualShotActive = false))
        assertTrue(ExtractionNavigationLock.isLocked(ExtractionState.RUNNING, manualShotActive = false))
        assertTrue(ExtractionNavigationLock.isLocked(ExtractionState.STOP_REQUESTED, manualShotActive = false))
        assertTrue(ExtractionNavigationLock.isLocked(ExtractionState.IDLE, manualShotActive = true))
        assertTrue(ExtractionNavigationLock.isLocked(ExtractionState.IDLE, manualShotActive = false, scalePreflight = true))
    }

    @Test
    fun unlocksImmediatelyWhenIdleEndedOrOutcomeUnknown() {
        assertFalse(ExtractionNavigationLock.isLocked(ExtractionState.IDLE, manualShotActive = false))
        assertFalse(ExtractionNavigationLock.isLocked(ExtractionState.ENDED_OBSERVED, manualShotActive = false))
        assertFalse(ExtractionNavigationLock.isLocked(ExtractionState.OUTCOME_UNKNOWN, manualShotActive = false))
    }
}
