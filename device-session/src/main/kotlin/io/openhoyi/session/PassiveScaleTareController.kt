package io.openhoyi.session

import kotlin.math.abs

/**
 * Pure policy state machine for automatic scale tare and confirmed net-weight baseline during
 * passively observed machine-lever shots (both left-lever manual `6/7` and right-lever automatic `9`).
 *
 * Behavior & safety invariants:
 * - Immediate tare (`tareDelayMs = 0L` by default, bounded to [initialTareWindowMs]): dispatches
 *   one tare as soon as passive extraction is recognized (2 consecutive valve-open `0x80` frames),
 *   avoiding the ~2 s lag and preventing early liquid from being tared away.
 * - Cup-placement compatibility: if the user pulls the lever first and places a cup on the scale
 *   within [cupPlacementWindowMs] (default `6 s`, strictly before right-lever `7 s` min-brew stop),
 *   detects the characteristic sudden positive step jump (`>= +30 g` within `1.2 s` from near-zero
 *   net weight `<= 5 g`), waits for the cup to settle (`300 ms` within `±1.0 g`), and dispatches at
 *   most ONE cup-placement re-tare. Never force-tares an unstable weight on settle timeout.
 * - Cancelled cup lift: if the user lifts the cup back off before it settles, restores the
 *   suspended baseline so live net display is not prematurely revoked.
 * - Hard safety boundaries:
 *   - Never sends any machine command (start/stop/settings).
 *   - Never auto-tares if the scale was not ready at shot start or the app attached mid-shot
 *     (`initialElapsedSeconds > 2`).
 *   - Never retries failed/unknown tare writes (cup-placement re-tare only runs if initial tare
 *     dispatch succeeded).
 *   - Immediately disarms and revokes [confirmedBaseline] on scale disconnect or epoch change.
 */
class PassiveScaleTareController(
    private val maxSampleAgeMs: Long = 1500L,
    private val tareDelayMs: Long = 0L,
    private val initialTareWindowMs: Long = 2000L,
    private val postTareZeroWindowMs: Long = 5000L,
    private val cupPlacementWindowMs: Long = 6000L,
    private val cupStepThresholdHundredthsGram: Int = 3000,
    private val preJumpMaxNetHundredthsGram: Int = 500,
    private val cupJumpMaxDurationMs: Long = 1200L,
    private val cupSettleDurationMs: Long = 300L,
    private val cupSettleToleranceHundredthsGram: Int = 100,
    private val cupSettleTimeoutMs: Long = 1500L,
) {
    enum class Action { NONE, TARE, CUP_PLACEMENT_RETARE }

    /** Display/recording evidence only: never grants target-weight stop or machine write authority. */
    data class ConfirmedBaseline(
        val shotId: String,
        val baselineHundredthsGram: Int,
        val confirmedAtMs: Long,
        val generation: Int = 1,
        val softwareTare: Boolean = false,
    )

    var active: Boolean = false
        private set
    var shotId: String? = null
        private set
    var scaleDisarmed: Boolean = false
        private set
    var tareRequested: Boolean = false
        private set
    var tareDispatchSucceeded: Boolean = false
        private set
    var cupPlacementRetareUsed: Boolean = false
        private set
    var cupPlacementPending: Boolean = false
        private set
    var retareFailed: Boolean = false
        private set
    var confirmedBaseline: ConfirmedBaseline? = null
        private set

    /** True while cup placement was detected and we are settling or awaiting the re-tare zero. */
    val reTaringForCupPlacement: Boolean
        get() = active && !scaleDisarmed && (cupPlacementPending || (cupPlacementRetareUsed && confirmedBaseline == null && !retareFailed))

    private var startedAtMs: Long = 0L
    private var armedScaleEpoch: Long = 0L
    private var tareRequestedAtMs: Long? = null
    private var tareRequestedSampleSerial: Long? = null
    private var baselineGeneration: Int = 0
    private var suspendedBaseline: ConfirmedBaseline? = null

    // Rolling pre-jump near-zero anchor for detecting a cup placed after lever pull.
    private var lastNearZeroRawHundredthsGram: Int? = null
    private var lastNearZeroAtMs: Long? = null
    private var sustainedLiquidAccumulated: Boolean = false

    // Settle window state after a cup-placement step jump is detected.
    private var cupDetectedAtMs: Long? = null
    private var settleAnchorHundredthsGram: Int? = null
    private var settleStableSinceMs: Long? = null

    fun begin(
        id: String,
        startedAtMs: Long,
        initialElapsedSeconds: Int = 0,
        scaleReadyAtStart: Boolean = true,
        initialScaleEpoch: Long = 0L,
    ) {
        reset()
        require(id.isNotBlank() && startedAtMs >= 0L)
        this.active = true
        this.shotId = id
        this.startedAtMs = startedAtMs
        this.armedScaleEpoch = initialScaleEpoch
        // Never auto-tare if the scale was not ready at start or the app attached mid-shot.
        this.scaleDisarmed = !scaleReadyAtStart || initialElapsedSeconds > 2
    }

    /** Immediately disarms automatic tare and revokes live display baseline if the scale drops. */
    fun onScaleDisconnected() {
        if (!active) return
        scaleDisarmed = true
        clearCupPlacementPending()
        suspendedBaseline = null
        confirmedBaseline = null
    }

    fun onTareResult(succeeded: Boolean, atMs: Long) {
        if (!active || !tareRequested) return
        if (succeeded) {
            tareDispatchSucceeded = true
            if (tareRequestedAtMs == null || atMs < tareRequestedAtMs!!) tareRequestedAtMs = atMs
        } else if (cupPlacementRetareUsed) {
            retareFailed = true
        }
    }

    /** Evaluates immediate auto-tare, post-tare baseline confirmation, and cup-placement re-tare. */
    fun evaluate(
        nowMs: Long,
        scaleReady: Boolean,
        scaleCanTare: Boolean,
        reading: WeightReading?,
        scaleEpoch: Long = armedScaleEpoch,
        sampleSerial: Long? = null,
        tareBusy: Boolean = false,
        scaleCanSoftwareTare: Boolean = false,
    ): Action {
        if (!active || scaleDisarmed) return Action.NONE
        if (!scaleReady || scaleEpoch != armedScaleEpoch) {
            scaleDisarmed = true
            clearCupPlacementPending()
            suspendedBaseline = null
            confirmedBaseline = null
            return Action.NONE
        }

        val elapsedWallMs = nowMs - startedAtMs
        val tareAtCheck = tareRequestedAtMs
        if (cupPlacementRetareUsed && confirmedBaseline == null && tareAtCheck != null &&
            nowMs - tareAtCheck > postTareZeroWindowMs
        ) {
            retareFailed = true
        }
        if (cupPlacementPending && (cupDetectedAtMs?.let { nowMs - it >= cupSettleTimeoutMs } == true ||
                elapsedWallMs > cupPlacementWindowMs)
        ) {
            clearCupPlacementPending()
            suspendedBaseline = null
            retareFailed = true
            return Action.NONE
        }

        val fresh = reading?.takeIf { ScaleReadingPolicy.isFresh(it.hundredthsGram, it.receivedAtMs, nowMs, maxSampleAgeMs) }

        // Seed near-zero anchor before initial tare if scale is currently empty.
        if (fresh != null && !tareRequested && ScaleReadingPolicy.isNearZero(fresh.hundredthsGram)) {
            lastNearZeroRawHundredthsGram = fresh.hundredthsGram
            lastNearZeroAtMs = fresh.receivedAtMs
        }

        // 1. Initial single-shot auto-tare (immediate by default, bounded to opening window).
        if (!tareRequested && elapsedWallMs >= tareDelayMs && elapsedWallMs <= initialTareWindowMs) {
            if (scaleCanTare && !tareBusy) {
                tareRequested = true
                tareDispatchSucceeded = false
                tareRequestedAtMs = nowMs
                tareRequestedSampleSerial = sampleSerial
                return Action.TARE
            }
            if (!scaleCanTare && scaleCanSoftwareTare && fresh != null) {
                val id = shotId ?: return Action.NONE
                tareRequested = true
                tareDispatchSucceeded = true
                tareRequestedAtMs = fresh.receivedAtMs
                tareRequestedSampleSerial = sampleSerial
                baselineGeneration += 1
                confirmedBaseline = ConfirmedBaseline(
                    shotId = id,
                    baselineHundredthsGram = fresh.hundredthsGram,
                    confirmedAtMs = fresh.receivedAtMs,
                    generation = baselineGeneration,
                    softwareTare = true,
                )
                lastNearZeroRawHundredthsGram = fresh.hundredthsGram
                lastNearZeroAtMs = fresh.receivedAtMs
                sustainedLiquidAccumulated = false
                return Action.NONE
            }
        }

        if (fresh == null) return Action.NONE

        // 2. If cup placement was detected, wait for the cup to settle, then dispatch ONE re-tare.
        if (cupPlacementPending) {
            if (!scaleCanTare && !scaleCanSoftwareTare) {
                clearCupPlacementPending()
                suspendedBaseline = null
                retareFailed = true
                return Action.NONE
            }
            // If user lifted the cup back off before it settled, cancel pending re-tare and restore proof.
            val anchorRef = lastNearZeroRawHundredthsGram ?: 0
            if (fresh.hundredthsGram - anchorRef < cupStepThresholdHundredthsGram - 500) {
                clearCupPlacementPending()
                confirmedBaseline = suspendedBaseline
                suspendedBaseline = null
                return Action.NONE
            }
            val settleAnchor = settleAnchorHundredthsGram
            val stableSince = settleStableSinceMs
            if (settleAnchor == null || stableSince == null ||
                abs(fresh.hundredthsGram - settleAnchor) > cupSettleToleranceHundredthsGram
            ) {
                settleAnchorHundredthsGram = fresh.hundredthsGram
                settleStableSinceMs = fresh.receivedAtMs
            }
            val settled = settleStableSinceMs?.let { fresh.receivedAtMs - it >= cupSettleDurationMs } == true
            if (settled) {
                if (scaleCanTare && !tareBusy) {
                    clearCupPlacementPending()
                    suspendedBaseline = null
                    cupPlacementRetareUsed = true
                    retareFailed = false
                    tareDispatchSucceeded = false
                    tareRequestedAtMs = nowMs
                    tareRequestedSampleSerial = sampleSerial
                    return Action.CUP_PLACEMENT_RETARE
                }
                if (!scaleCanTare && scaleCanSoftwareTare) {
                    val id = shotId ?: return Action.NONE
                    clearCupPlacementPending()
                    suspendedBaseline = null
                    cupPlacementRetareUsed = true
                    retareFailed = false
                    tareDispatchSucceeded = true
                    tareRequestedAtMs = fresh.receivedAtMs
                    tareRequestedSampleSerial = sampleSerial
                    baselineGeneration += 1
                    confirmedBaseline = ConfirmedBaseline(
                        shotId = id,
                        baselineHundredthsGram = fresh.hundredthsGram,
                        confirmedAtMs = fresh.receivedAtMs,
                        generation = baselineGeneration,
                        softwareTare = true,
                    )
                    lastNearZeroRawHundredthsGram = fresh.hundredthsGram
                    lastNearZeroAtMs = fresh.receivedAtMs
                    sustainedLiquidAccumulated = false
                    return Action.NONE
                }
            }
            return Action.NONE
        }

        // 3. Confirm near-zero baseline after an active hardware tare dispatch succeeded.
        val currentBaseline = confirmedBaseline
        if (currentBaseline == null && tareDispatchSucceeded && !retareFailed && scaleCanTare) {
            val tareAt = tareRequestedAtMs
            if (tareAt != null && nowMs - tareAt <= postTareZeroWindowMs) {
                val afterTare = fresh.receivedAtMs > tareAt ||
                    (fresh.receivedAtMs == tareAt && sampleSerial != null && tareRequestedSampleSerial != null &&
                        sampleSerial > tareRequestedSampleSerial!!)
                if (afterTare && ScaleReadingPolicy.isNearZero(fresh.hundredthsGram)) {
                    val id = shotId ?: return Action.NONE
                    baselineGeneration += 1
                    confirmedBaseline = ConfirmedBaseline(id, fresh.hundredthsGram, fresh.receivedAtMs, baselineGeneration)
                    lastNearZeroRawHundredthsGram = fresh.hundredthsGram
                    lastNearZeroAtMs = fresh.receivedAtMs
                    sustainedLiquidAccumulated = false
                    return Action.NONE
                }
            }
        }

        // 4. Detect cup placement after lever pull (at most once per shot, within opening window).
        if (!cupPlacementRetareUsed && !retareFailed && (scaleCanTare || scaleCanSoftwareTare) &&
            tareDispatchSucceeded && elapsedWallMs <= cupPlacementWindowMs
        ) {
            val net = if (currentBaseline != null) fresh.hundredthsGram - currentBaseline.baselineHundredthsGram
                else fresh.hundredthsGram - (lastNearZeroRawHundredthsGram ?: 0)
            val anchorRaw = lastNearZeroRawHundredthsGram
            val anchorAt = lastNearZeroAtMs
            val jumpFromAnchor = anchorRaw != null && anchorAt != null &&
                fresh.receivedAtMs >= anchorAt &&
                fresh.receivedAtMs - anchorAt <= cupJumpMaxDurationMs &&
                fresh.hundredthsGram - anchorRaw >= cupStepThresholdHundredthsGram

            if (jumpFromAnchor && !sustainedLiquidAccumulated) {
                // Cup landed on the empty scale: suspend old proof and wait for cup to settle.
                suspendedBaseline = confirmedBaseline
                confirmedBaseline = null
                cupPlacementPending = true
                cupDetectedAtMs = fresh.receivedAtMs
                settleAnchorHundredthsGram = fresh.hundredthsGram
                settleStableSinceMs = fresh.receivedAtMs
                return Action.NONE
            }

            if (currentBaseline != null) {
                if (net in -50..preJumpMaxNetHundredthsGram) {
                    lastNearZeroRawHundredthsGram = fresh.hundredthsGram
                    lastNearZeroAtMs = fresh.receivedAtMs
                } else if (net > preJumpMaxNetHundredthsGram &&
                    (anchorAt == null || fresh.receivedAtMs - anchorAt > cupJumpMaxDurationMs)
                ) {
                    sustainedLiquidAccumulated = true
                }
            }
        }

        return Action.NONE
    }

    private fun clearCupPlacementPending() {
        cupPlacementPending = false
        cupDetectedAtMs = null
        settleAnchorHundredthsGram = null
        settleStableSinceMs = null
    }

    fun reset() {
        active = false
        shotId = null
        scaleDisarmed = false
        tareRequested = false
        tareDispatchSucceeded = false
        cupPlacementRetareUsed = false
        clearCupPlacementPending()
        suspendedBaseline = null
        confirmedBaseline = null
        startedAtMs = 0L
        armedScaleEpoch = 0L
        tareRequestedAtMs = null
        tareRequestedSampleSerial = null
        baselineGeneration = 0
        retareFailed = false
        lastNearZeroRawHundredthsGram = null
        lastNearZeroAtMs = null
        sustainedLiquidAccumulated = false
    }
}
