package io.openhoyi.mobile

import android.graphics.Color
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import java.util.Locale

/**
 * Pure presentation projection for P0-3 persistent cross-page Studio preheat
 * across tablet rail, phone portrait top bar, 720x360 compact rail + quick dialog,
 * and secondary Activity header chips.
 */
internal object StudioPreheatNavPresentation {
    enum class Phase {
        IDLE,
        HEATING,
        COOLING,
        READY,
    }

    data class Snapshot(
        val phase: Phase,
        val targetC: Int? = null,
        val correctedHundredthsC: Int? = null,
        val curveName: String? = null,
        val canCancel: Boolean = false,
    ) {
        val active: Boolean get() = phase != Phase.IDLE

        fun formattedTemp(): String = correctedHundredthsC?.let {
            String.format(Locale.ROOT, "%.1f", it / 100.0)
        } ?: "—"

        fun formattedTargetTemp(): String = targetC?.let {
            String.format(Locale.ROOT, "%.1f", it.toDouble())
        } ?: "—"
    }

    data class SemanticColors(
        val background: Int,
        val border: Int,
        val ink: Int,
        val dot: Int,
        val dangerBg: Int,
        val dangerInk: Int,
    )

    fun resolve(
        running: Boolean,
        coffeeState: DeviceState,
        preparationState: BrewPreparation.State,
        effectiveTargetC: Int?,
        correctedHundredthsC: Int?,
        curveName: String?,
        canCancel: Boolean,
        shotActive: Boolean,
        sleepRaw: Int?,
    ): Snapshot {
        if (!running || coffeeState != DeviceState.READY || shotActive || sleepRaw == 1) {
            return Snapshot(Phase.IDLE)
        }
        val activePrep = preparationState in setOf(
            BrewPreparation.State.WRITING,
            BrewPreparation.State.WAITING_TEMP,
            BrewPreparation.State.READY,
        ) || (preparationState == BrewPreparation.State.CANCELLING && effectiveTargetC != null)
        if (!activePrep || effectiveTargetC == null) {
            return Snapshot(Phase.IDLE)
        }
        val phase = when {
            correctedHundredthsC != null && BrewPreparation.isAtTarget(correctedHundredthsC, effectiveTargetC) -> Phase.READY
            correctedHundredthsC != null && correctedHundredthsC > effectiveTargetC * 100 + 100 -> Phase.COOLING
            preparationState == BrewPreparation.State.READY && correctedHundredthsC == null -> Phase.READY
            else -> Phase.HEATING
        }
        return Snapshot(
            phase = phase,
            targetC = effectiveTargetC,
            correctedHundredthsC = correctedHundredthsC,
            curveName = curveName?.takeIf { it.isNotBlank() },
            canCancel = canCancel,
        )
    }

    /** Gentle single haptic only when transitioning from active heating/cooling to READY off the extraction screen. */
    fun shouldTriggerReadyHaptic(previous: Phase, current: Phase, onExtractionScreen: Boolean): Boolean =
        !onExtractionScreen && current == Phase.READY && previous in setOf(Phase.HEATING, Phase.COOLING)

    /** Exact 4-theme token palette matching preheat-nav-spec-v1.html. */
    fun colors(phase: Phase, studio: Boolean, dark: Boolean, photoWallpaper: Boolean): SemanticColors {
        val dangerBg = (if (dark || photoWallpaper) 0xFFD9413C else 0xFFC73D38).toInt()
        val dangerInk = 0xFFFFFFFF.toInt()
        if (photoWallpaper && studio) {
            return when (phase) {
                Phase.HEATING -> SemanticColors(
                    background = (if (dark) 0xEB2E2112 else 0xF0FFF6E8).toInt(),
                    border = (if (dark) 0xFF966B33 else 0xFFE8BA73).toInt(),
                    ink = (if (dark) 0xFFFAD089 else 0xFF8F4D06).toInt(),
                    dot = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                    dangerBg = dangerBg,
                    dangerInk = dangerInk,
                )
                Phase.COOLING -> SemanticColors(
                    background = (if (dark) 0xEB142436 else 0xF0EEF5FF).toInt(),
                    border = (if (dark) 0xFF3E6B9C else 0xFF97BFE9).toInt(),
                    ink = (if (dark) 0xFF9BCEFF else 0xFF185296).toInt(),
                    dot = (if (dark) 0xFF6EA8FF else 0xFF2574DB).toInt(),
                    dangerBg = dangerBg,
                    dangerInk = dangerInk,
                )
                Phase.READY, Phase.IDLE -> SemanticColors(
                    background = (if (dark) 0xEB122A1F else 0xF0ECF9F2).toInt(),
                    border = (if (dark) 0xFF368D63 else 0xFF78C7A0).toInt(),
                    ink = (if (dark) 0xFF7CE8BA else 0xFF0B7A55).toInt(),
                    dot = (if (dark) 0xFF39D4A0 else 0xFF0B9D70).toInt(),
                    dangerBg = dangerBg,
                    dangerInk = dangerInk,
                )
            }
        }
        return when (phase) {
            Phase.HEATING -> SemanticColors(
                background = (if (dark) 0xFF2A2013 else 0xFFFFF6E8).toInt(),
                border = (if (dark) 0xFF7A5626 else 0xFFE8BA73).toInt(),
                ink = (if (dark) 0xFFFACB7A else 0xFF8F4D06).toInt(),
                dot = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt(),
                dangerBg = dangerBg,
                dangerInk = dangerInk,
            )
            Phase.COOLING -> SemanticColors(
                background = (if (dark) 0xFF162638 else 0xFFEEF5FF).toInt(),
                border = (if (dark) 0xFF345C88 else 0xFF97BFE9).toInt(),
                ink = (if (dark) 0xFF8DC3FF else 0xFF185296).toInt(),
                dot = (if (dark) 0xFF6EA8FF else 0xFF2574DB).toInt(),
                dangerBg = dangerBg,
                dangerInk = dangerInk,
            )
            Phase.READY, Phase.IDLE -> SemanticColors(
                background = (if (dark) 0xFF13281E else if (studio) 0xFFECF9F2 else 0xFFE7F7F0).toInt(),
                border = (if (dark) 0xFF2E7D57 else if (studio) 0xFF78C7A0 else 0xFF6BC19B).toInt(),
                ink = (if (dark) 0xFF6FE3B2 else if (studio) 0xFF0B7A55 else 0xFF087A56).toInt(),
                dot = (if (dark) 0xFF39D4A0 else 0xFF0B9D70).toInt(),
                dangerBg = dangerBg,
                dangerInk = dangerInk,
            )
        }
    }
}
