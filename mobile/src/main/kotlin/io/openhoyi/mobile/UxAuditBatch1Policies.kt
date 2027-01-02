package io.openhoyi.mobile

import kotlin.math.abs

/** Pure, unit-testable policies for UX audit batch 1 fixes. */
internal object ChartGesturePolicy {
    /**
     * Only claim horizontal scrubbing after an unambiguous horizontal drag:
     * horizontal displacement exceeds [touchSlop] and strictly dominates vertical movement.
     */
    fun shouldStartHorizontalScrub(dx: Float, dy: Float, touchSlop: Int): Boolean {
        val ax = abs(dx)
        val ay = abs(dy)
        return ax > touchSlop && ax > ay
    }

    /** Yield to parent vertical ScrollView once vertical movement exceeds [touchSlop] and >= horizontal. */
    fun shouldYieldVerticalScroll(dx: Float, dy: Float, touchSlop: Int): Boolean {
        val ax = abs(dx)
        val ay = abs(dy)
        return ay > touchSlop && ay >= ax
    }
}

internal object AiCurveRecipeDiagramColors {
    /** Stage line tint is strictly determined by stage control unit, independent of light/dark UI mode. */
    fun stageColor(unit: CurveStageParameters.Unit, pressureColor: Int, flowColor: Int): Int =
        if (unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND) flowColor else pressureColor
}

internal object DefaultDoseStepPolicy {
    const val STEP_MG: Long = 500L
    const val MIN_MG: Long = 500L

    fun step(currentMg: Long?, deltaMg: Long, maxMg: Long): Long {
        val base = currentMg ?: 18_000L
        return (base + deltaMg).coerceIn(MIN_MG, maxMg)
    }
}

/** Two-press exit policy on Home to prevent accidental app exits. */
internal class BackPressExitPolicy(private val windowMs: Long = 2_000L) {
    private var lastPressAtMs: Long? = null

    /** Returns true when this press should exit the app; false when the prompt should be shown. */
    fun onBackPressed(nowMs: Long): Boolean {
        val previous = lastPressAtMs
        if (previous != null && nowMs - previous in 0L..windowMs) {
            lastPressAtMs = null
            return true
        }
        lastPressAtMs = nowMs
        return false
    }

    fun reset() {
        lastPressAtMs = null
    }
}

/**
 * Migration policy when splitting legacy single `enabled` brew feedback toggle into
 * independent `cardEnabled` (default true) and `audioEnabled` (default false).
 */
internal object BrewFeedbackPreferenceMigration {
    data class Resolved(val cardEnabled: Boolean, val audioEnabled: Boolean)

    fun resolve(
        hasLegacyKey: Boolean,
        legacyEnabled: Boolean,
        hasCardKey: Boolean,
        storedCardEnabled: Boolean,
        hasAudioKey: Boolean,
        storedAudioEnabled: Boolean,
    ): Resolved {
        if (hasCardKey || hasAudioKey) {
            return Resolved(
                cardEnabled = if (hasCardKey) storedCardEnabled else true,
                audioEnabled = if (hasAudioKey) storedAudioEnabled else false,
            )
        }
        return if (hasLegacyKey && legacyEnabled) {
            // Legacy users who opted in keep both card and voice prompt enabled.
            Resolved(cardEnabled = true, audioEnabled = true)
        } else if (hasLegacyKey) {
            // Legacy users who explicitly turned it off keep audio off; fresh default card is on only when unset.
            Resolved(cardEnabled = false, audioEnabled = false)
        } else {
            // Fresh install / never configured: card ON, English voice OFF.
            Resolved(cardEnabled = true, audioEnabled = false)
        }
    }
}

/** Strict capability & state gate for 1-tap scale tare on the live extraction screen. */
internal object ExtractionScaleTarePolicy {
    fun hasVerifiedTareCapability(capabilities: io.openhoyi.protocol.ScaleCapabilities?): Boolean {
        if (capabilities == null) return false
        return capabilities.tare || (capabilities.softwareTare && capabilities.unitVerified)
    }

    fun isAllowed(
        scaleState: io.openhoyi.session.DeviceState,
        capabilities: io.openhoyi.protocol.ScaleCapabilities?,
        shotState: io.openhoyi.session.ExtractionState,
        manualShotActive: Boolean,
        scalePreflight: Boolean,
        rightLeverAutoActive: Boolean,
        scaleWeightControlActive: Boolean,
        tareBusy: Boolean,
    ): Boolean {
        if (scaleState != io.openhoyi.session.DeviceState.READY) return false
        if (!hasVerifiedTareCapability(capabilities)) return false
        if (tareBusy || scalePreflight || rightLeverAutoActive) return false
        if (ShotGate.active(shotState)) return false
        // Allowed in idle ready state OR pure manual lever (never under stop-by-weight protection).
        if (manualShotActive && scaleWeightControlActive) return false
        return true
    }
}

/** Pure helpers for inline step parameter editing in CurveSequenceEditorActivity. */
internal object SequenceStepEditorHelper {
    fun updateWaterMl(doc: CustomCurveDocument, newWaterMl: Int): CustomCurveDocument {
        val clamped = newWaterMl.coerceIn(5, 400)
        val totalTenths = clamped * 10
        val activeCount = doc.stages.size.coerceAtLeast(1)
        val currentSum = doc.stages.sumOf { it.waterTenthsMl }.coerceAtLeast(1)
        var remaining = totalTenths
        val updatedStages = doc.stages.mapIndexed { idx, stage ->
            val nextWater = if (idx == activeCount - 1) {
                remaining.coerceAtLeast(1)
            } else {
                val share = ((stage.waterTenthsMl.toLong() * totalTenths) / currentSum).toInt().coerceAtLeast(1)
                val safe = share.coerceAtMost((remaining - (activeCount - 1 - idx)).coerceAtLeast(1))
                remaining -= safe
                safe
            }
            stage.copy(waterTenthsMl = nextWater)
        }
        return doc.copy(stages = updatedStages, totalWaterLimitMl = clamped)
    }

    fun updatePrimaryTargetTenths(doc: CustomCurveDocument, newTargetTenths: Int): CustomCurveDocument {
        val isFlow = doc.controlMode == CustomCurveDocument.ControlMode.FLOW
        val clamped = if (isFlow) newTargetTenths.coerceIn(5, 100) else newTargetTenths.coerceIn(10, 120)
        val updatedStages = doc.stages.map { it.copy(target = clamped) }
        return doc.copy(stages = updatedStages)
    }

    fun updateTemperatureC(doc: CustomCurveDocument, newTempC: Int, minTempC: Int = 50, maxTempC: Int = 100): CustomCurveDocument =
        doc.copy(temperatureC = newTempC.coerceIn(minTempC, maxTempC))
}

/** Routes Device Hub overview printer tile to receipt printer when only a receipt printer is bound. */
internal object DeviceHubPrinterTilePolicy {
    fun targetSection(labelBound: Boolean, receiptBound: Boolean): DeviceHubSection =
        if (!labelBound && receiptBound) DeviceHubSection.RECEIPT_PRINTER
        else DeviceHubSection.LABEL_PRINTER
}

/** Formatting and visibility rules for 5-minute manual disconnect scale cooldown. */
internal object ScaleCooldownPresentation {
    fun formatRemaining(remainingMs: Long): String {
        val totalSeconds = ((remainingMs.coerceAtLeast(0L) + 999L) / 1_000L).toInt()
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    fun shouldShowReconnectPrimary(
        scaleState: io.openhoyi.session.DeviceState,
        hasRememberedScale: Boolean,
    ): Boolean = scaleState != io.openhoyi.session.DeviceState.READY && hasRememberedScale
}

/** Home returning-user compact inline reconnect bar visibility policy. */
internal object HomeReconnectBannerPolicy {
    fun shouldShowReturningReconnectBar(
        coffeeState: io.openhoyi.session.DeviceState,
        hasConnectedCoffeeBefore: Boolean,
        shotActive: Boolean,
        manualShotActive: Boolean,
        hasRecoveryUi: Boolean,
    ): Boolean = hasConnectedCoffeeBefore &&
        coffeeState != io.openhoyi.session.DeviceState.READY &&
        !TaskShellDeviceStatus.connecting(coffeeState) &&
        !shotActive &&
        !manualShotActive &&
        !hasRecoveryUi
}

/** Unified coffee machine password submission gate (never conflated with scale swap guard). */
internal object CoffeePasswordSubmitGate {
    fun allowed(
        bleActionsAllowed: Boolean,
        shotState: io.openhoyi.session.ExtractionState,
        rememberedOrAttemptedAddress: String?,
        targetAddress: String,
    ): Boolean = bleActionsAllowed ||
        io.openhoyi.session.DeviceConnectionGate.mayConnectCoffee(shotState, rememberedOrAttemptedAddress, targetAddress)
}

/** Pure dirty-state detection for form editors (BrewReviewActivity, BeanEntryActivity). */
internal object UnsavedFormGuard {
    fun fingerprint(values: List<String?>): String =
        values.joinToString("\u001F") { it.orEmpty() }

    fun isDirty(initialFingerprint: String?, currentFingerprint: String): Boolean =
        initialFingerprint != null && initialFingerprint != currentFingerprint
}




