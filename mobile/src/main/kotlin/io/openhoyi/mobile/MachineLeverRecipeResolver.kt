package io.openhoyi.mobile

import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.session.DeviceState

/** Resolves the transmitted 0x08 wire profile and persisted weight-stop metadata for a stored lever recipe. */
internal object MachineLeverRecipeResolver {
    data class Resolved(
        val wireProfile: CurveProfile,
        val targetHundredthsGram: Int,
        val compensationHundredthsGram: Int,
    )

    /** Matches official copy2Hoyi() scale-aware water limit while excluding read-only scales on real BLE. */
    fun scaleMode(
        scaleState: DeviceState,
        scaleCapabilities: ScaleCapabilities?,
        mockMode: Boolean = false,
    ): Boolean = scaleState == DeviceState.READY &&
        (mockMode || scaleCapabilities?.supportsTargetWeight == true)

    /**
     * Resolves the 0x08 transmission profile for [scaleMode] while always preserving the recipe's
     * configured target weight and compensation so a scale connected later still arms right-lever stop.
     */
    fun resolve(library: CurveLibrary, curveId: String, scaleMode: Boolean): Resolved? {
        if (CurveSequenceDocument.isSequenceId(curveId)) return null
        if (AdvancedCurveProfile.isPresetId(curveId)) return null
        if (library.find(curveId)?.customDocument?.isAdvancedMode == true) return null
        val wireProfile = library.resolve(curveId, scaleMode, 7) ?: return null
        if (!library.validated(wireProfile)) return null
        val weightProfile = if (scaleMode) wireProfile else library.resolve(curveId, true, 7)
        return Resolved(
            wireProfile = wireProfile,
            targetHundredthsGram = weightProfile?.targetHundredthsGram ?: wireProfile.targetHundredthsGram,
            compensationHundredthsGram = weightProfile?.compensationHundredthsGram ?: wireProfile.compensationHundredthsGram,
        )
    }
}
