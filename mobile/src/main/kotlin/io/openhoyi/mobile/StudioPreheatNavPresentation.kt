package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import java.util.Locale

/**
 * Minimal 2-state presentation projection for P0-3 persistent Studio preheat on navigation status
 * cards and secondary Activity header chips:
 *
 * - [Mode.STANDBY]: Normal standby OR preheat already at target (`READY` holding).
 *   Navigation cards remain visually identical to standby (`● 待机` + `[休眠]`), and secondary
 *   chips stay hidden. When [holdingReady] is true, tapping `[休眠]` still serializes
 *   `brewWait(0) -> enterSleepNow()` safely.
 * - [Mode.WARMING]: Active heating/temp-control not yet at target (including serial target switch).
 *   Navigation cards keep exact original geometry/background/border (0px change), swapping only
 *   the status dot to amber (`● 预热`) and the action button to direct 1-tap cancel (`取消预热`).
 *   Secondary Activities show a compact neutral `● 预热中` header chip.
 */
internal object StudioPreheatNavPresentation {
    enum class Mode {
        STANDBY,
        WARMING,
    }

    data class Snapshot(
        val mode: Mode,
        val holdingReady: Boolean = false,
        val targetC: Int? = null,
        val correctedHundredthsC: Int? = null,
        val curveName: String? = null,
        val canCancel: Boolean = false,
    ) {
        val isWarming: Boolean get() = mode == Mode.WARMING
        val showsSecondaryChip: Boolean get() = isWarming
        val requiresSerialCancelBeforeSleep: Boolean get() = isWarming || holdingReady

        fun formattedTemp(): String = correctedHundredthsC?.let {
            String.format(Locale.ROOT, "%.1f", it / 100.0)
        } ?: "—"
    }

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
            return Snapshot(Mode.STANDBY)
        }
        val activePrep = preparationState in setOf(
            BrewPreparation.State.WRITING,
            BrewPreparation.State.WAITING_TEMP,
            BrewPreparation.State.READY,
        ) || (preparationState == BrewPreparation.State.CANCELLING && effectiveTargetC != null)
        if (!activePrep || effectiveTargetC == null) {
            return Snapshot(Mode.STANDBY)
        }
        val atTarget = (correctedHundredthsC != null && BrewPreparation.isAtTarget(correctedHundredthsC, effectiveTargetC)) ||
            (preparationState == BrewPreparation.State.READY && correctedHundredthsC == null)
        if (atTarget) {
            return Snapshot(
                mode = Mode.STANDBY,
                holdingReady = true,
                targetC = effectiveTargetC,
                correctedHundredthsC = correctedHundredthsC,
                curveName = curveName?.takeIf { it.isNotBlank() },
                canCancel = canCancel,
            )
        }
        return Snapshot(
            mode = Mode.WARMING,
            holdingReady = false,
            targetC = effectiveTargetC,
            correctedHundredthsC = correctedHundredthsC,
            curveName = curveName?.takeIf { it.isNotBlank() },
            canCancel = canCancel,
        )
    }

    /** Amber indicator dot color for the minimal `● 预热` status line (no card tinting). */
    fun amberDotColor(dark: Boolean): Int = (if (dark) 0xFFF5A63A else 0xFFE58517).toInt()
}
