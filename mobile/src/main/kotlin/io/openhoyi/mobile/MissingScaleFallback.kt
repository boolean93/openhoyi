package io.openhoyi.mobile

import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.DeviceState

/** Detects when a recipe configured with a target liquid weight will fall back to machine
 * water-volume stop because no scale is READY or the connected scale is not eligible for
 * target-weight stop. Presentation/confirmation only; never overrides service or protocol gates. */
internal object MissingScaleFallback {
    enum class Reason {
        SCALE_DISCONNECTED,
        SCALE_NO_WEIGHT_CONTROL,
    }

    data class Warning(
        val targetHundredthsGram: Int,
        val fallbackWaterMl: Int,
        val reason: Reason = Reason.SCALE_DISCONNECTED,
    )

    /** Matches ShotGate target-weight eligibility so curve resolution and start preflight never diverge. */
    fun weightControlActive(
        scaleState: DeviceState,
        scaleObservation: ScaleObservation?,
        mockMode: Boolean = false,
    ): Boolean = scaleState == DeviceState.READY &&
        (mockMode || scaleObservation?.eligibleForTargetWeight == true)

    fun configuredTargetHundredthsGram(item: CurveLibraryItem?): Int {
        if (item == null) return 0
        return when {
            item.sequenceDocument != null -> item.sequenceDocument.targetHundredthsGram
            item.customDocument != null -> item.customDocument.targetHundredthsGram
            item.factoryCurve != null -> item.factoryCurve.weightTenthsGram * 10
            item.controlProfile != null -> item.controlProfile.targetHundredthsGram
            else -> 0
        }.coerceAtLeast(0)
    }

    fun warningFor(
        item: CurveLibraryItem?,
        profile: CurveProfile?,
        scaleState: DeviceState,
        scaleWeightControlActive: Boolean = scaleState == DeviceState.READY,
    ): Warning? {
        val reason = when {
            scaleState != DeviceState.READY -> Reason.SCALE_DISCONNECTED
            !scaleWeightControlActive -> Reason.SCALE_NO_WEIGHT_CONTROL
            else -> return null
        }
        val configuredTarget = configuredTargetHundredthsGram(item)
        if (configuredTarget <= 0 || profile == null) return null
        val fallbackWaterMl = item?.sequenceDocument?.totalPlannedWaterMl
            ?: profile.parameters.maximumWaterMl
        return Warning(configuredTarget, fallbackWaterMl, reason)
    }
}
