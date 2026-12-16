package io.openhoyi.mobile

import io.openhoyi.session.DeviceState

/** Detects when a recipe configured with a target liquid weight would silently fall back to
 * machine water-volume stop because the scale is not READY. Presentation/confirmation only;
 * never overrides service or protocol start gates. */
internal object MissingScaleFallback {
    data class Warning(
        val targetHundredthsGram: Int,
        val fallbackWaterMl: Int,
    )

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
    ): Warning? {
        if (scaleState == DeviceState.READY) return null
        val configuredTarget = configuredTargetHundredthsGram(item)
        if (configuredTarget <= 0 || profile == null) return null
        val fallbackWaterMl = item?.sequenceDocument?.totalPlannedWaterMl
            ?: profile.parameters.maximumWaterMl
        return Warning(configuredTarget, fallbackWaterMl)
    }
}
