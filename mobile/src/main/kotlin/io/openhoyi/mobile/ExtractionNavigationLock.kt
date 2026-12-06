package io.openhoyi.mobile

import io.openhoyi.session.ExtractionState

/**
 * Pure shell navigation lock policy during live extraction.
 *
 * Keeps the user anchored to the live extraction curve page while water delivery is actively in
 * flight so accidental taps cannot hide the emergency stop button. Immediately unlocks once the
 * cup ends or enters [ExtractionState.OUTCOME_UNKNOWN] so settings, devices, and logs remain reachable.
 */
internal object ExtractionNavigationLock {
    fun isLocked(
        shotState: ExtractionState,
        manualShotActive: Boolean,
        scalePreflight: Boolean = false,
    ): Boolean {
        val activeAppShot = shotState == ExtractionState.STARTING ||
            shotState == ExtractionState.RUNNING ||
            shotState == ExtractionState.STOP_REQUESTED
        return activeAppShot || manualShotActive || scalePreflight
    }
}
