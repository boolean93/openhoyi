package io.openhoyi.mobile

/**
 * Pure resolution for `MobileService.manualSafetyResource` when a committed passive shot ends and
 * attempts to clear the active `ShotRecoveryState`.
 *
 * Clearing `shotRecovery` without clearing `manualSafetyResource` leaves a stale safety banner
 * active after `shotRecovery.pending` becomes false, causing subsequent App extractions to display
 * a false non-dismissible `UnknownWrite` capsule under active extraction.
 */
internal object PassiveRecoveryResolution {
    fun nextManualSafetyResource(
        currentResource: Int?,
        cleared: Boolean,
        shotRecoveryStillPending: Boolean,
        clearFailedResource: Int,
    ): Int? = when {
        !cleared -> clearFailedResource
        !shotRecoveryStillPending -> null
        else -> currentResource
    }
}
