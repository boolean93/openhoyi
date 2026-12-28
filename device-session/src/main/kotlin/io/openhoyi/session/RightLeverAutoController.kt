package io.openhoyi.session

import io.openhoyi.protocol.ExtractionTelemetry

/**
 * Pure policy state machine for right-lever automatic recipe shots (`0x80` `slotOrPhase == 9`).
 *
 * Unlike left-lever manual shots (`slotOrPhase == 6/7`), the physical right lever springs back to
 * neutral after triggering the machine's stored recipe (index 0). When the local app previously
 * sent a stored lever recipe with a target liquid weight (`targetHundredthsGram > 0`) for the same
 * machine, this controller coordinates:
 * 1. Lightweight mismatch detection against live `0x80` mode bits and recipe temperature (`b[12]`);
 *    any mismatch immediately disarms automatic weight stop to avoid stopping on stale parameters.
 * 2. One-shot post-start automatic scale tare (`1500 ms` after start) and safe net-weight baseline
 *    locking (near-zero confirmation or fallback baseline at `2500 ms`, with late-zero rebase up to
 *    `5000 ms`).
 * 3. Single-shot target-weight stop request once minimum brew duration (`7 s`) and net weight
 *    (including compensation) reach target on a fresh scale sample.
 *
 * Callers own actual BLE dispatch (`CoffeeCommands.stop(7)` and scale tare) and never auto-retry
 * unconfirmed writes.
 */
class RightLeverAutoController(
    private val maxSampleAgeMs: Long = 1500L,
    private val tareDelayMs: Long = 1500L,
    private val baselineFallbackDelayMs: Long = 2500L,
    private val lateZeroWindowMs: Long = 5000L,
    private val minimumBrewMs: Long = 7000L,
) {
    data class SnapshotExpectation(
        val targetHundredthsGram: Int,
        val compensationHundredthsGram: Int,
        val pressureLogic: Boolean,
        val variableFlowLogic: Boolean,
        val temperatureC: Int,
    ) {
        init {
            require(targetHundredthsGram in 0..600_000)
            require(compensationHundredthsGram in -10_000..10_000)
            require(targetHundredthsGram == 0 || compensationHundredthsGram < targetHundredthsGram)
        }

        companion object {
            /** Parses control-mode bits and recipe temperature from a validated 20-byte `0x08` hex frame. */
            fun fromStoredFrameHex(
                frameHex: String,
                targetHundredthsGram: Int,
                compensationHundredthsGram: Int,
            ): SnapshotExpectation? {
                if (frameHex.length != 40) return null
                val b1 = frameHex.substring(2, 4).toIntOrNull(16) ?: return null
                val b2 = frameHex.substring(4, 6).toIntOrNull(16) ?: return null
                if (targetHundredthsGram !in 0..600_000 || compensationHundredthsGram !in -10_000..10_000) return null
                if (targetHundredthsGram > 0 && compensationHundredthsGram >= targetHundredthsGram) return null
                return SnapshotExpectation(
                    targetHundredthsGram = targetHundredthsGram,
                    compensationHundredthsGram = compensationHundredthsGram,
                    pressureLogic = (b1 and 0x80) != 0,
                    variableFlowLogic = (b1 and 0x40) != 0,
                    temperatureC = b2 and 0xFF,
                )
            }
        }
    }

    enum class MismatchReason { CONTROL_MODE, TEMPERATURE }
    enum class Action { NONE, TARE, STOP_TARGET_WEIGHT }
    enum class StopOutcome { SUCCEEDED, UNKNOWN, NOT_SENT }

    var active: Boolean = false
        private set
    var shotId: String? = null
        private set
    var mismatch: MismatchReason? = null
        private set
    var stopReason: StopReason? = null
        private set
    var baselineHundredthsGram: Int? = null
        private set
    var tareRequested: Boolean = false
        private set
    var tareConfirmed: Boolean = false
        private set
    var autoStopIssued: Boolean = false
        private set
    var stopInFlight: Boolean = false
        private set
    var scaleDisarmed: Boolean = false
        private set

    val stopIssued: Boolean
        get() = autoStopIssued || stopInFlight || stopReason != null

    private var startedAtMs: Long = 0L
    private var armedScaleEpoch: Long = 0L
    private var expectation: SnapshotExpectation? = null
    private var tareRequestedAtMs: Long? = null
    private var tareDispatchSucceeded: Boolean = false
    private var baselineFromFallback: Boolean = false
    private var baselineSetAtMs: Long = 0L
    private var lastSampleAtMs: Long? = null
    private var machineElapsedSeconds: Int? = null
    private var machineElapsedAtMs: Long? = null
    private var cupRebaseInProgress: Boolean = false
    private var cupRebaseStartedAtMs: Long? = null
    private var lastRetareWindowStartMs: Long? = null
    private var savedBaselineHundredthsGram: Int? = null
    private var savedBaselineSetAtMs: Long = 0L
    private var savedBaselineFromFallback: Boolean = false
    private var savedTareConfirmed: Boolean = false
    private var savedTareDispatchSucceeded: Boolean = false

    val targetHundredthsGram: Int
        get() = expectation?.takeIf { mismatch == null && !scaleDisarmed }?.targetHundredthsGram ?: 0

    val weightStopArmed: Boolean
        get() = active && mismatch == null && !scaleDisarmed && !autoStopIssued && !stopInFlight &&
            (expectation?.targetHundredthsGram ?: 0) > 0

    fun begin(
        id: String,
        startedAtMs: Long,
        expectation: SnapshotExpectation?,
        initialElapsedSeconds: Int = 0,
        scaleReadyAtStart: Boolean = true,
        initialScaleEpoch: Long = 0L,
    ) {
        reset()
        require(id.isNotBlank() && startedAtMs >= 0L)
        this.active = true
        this.shotId = id
        this.startedAtMs = startedAtMs
        this.expectation = expectation
        this.armedScaleEpoch = initialScaleEpoch
        // Never auto-tare or auto-stop if the scale was not already ready at start or the app attached mid-shot.
        this.scaleDisarmed = !scaleReadyAtStart || initialElapsedSeconds > 2
    }

    /** Immediately disarms automatic tare and weight-stop if the scale session drops or changes mid-shot. */
    fun onScaleDisconnected() {
        if (!active) return
        scaleDisarmed = true
    }

    /** Observes an active `0x80` frame for elapsed timing and recipe consistency. */
    fun observeMachineFrame(frame: ExtractionTelemetry, atMs: Long): MismatchReason? {
        if (!active || atMs < startedAtMs) return null
        if (frame.valveOpen && frame.slotOrPhase in setOf(6, 7)) {
            reset()
            return null
        }
        if (frame.elapsedSeconds >= 0 && (machineElapsedAtMs == null || atMs > machineElapsedAtMs!!)) {
            machineElapsedSeconds = frame.elapsedSeconds
            machineElapsedAtMs = atMs
        }
        if (mismatch == null && frame.valveOpen && !frame.brewWait &&
            frame.slotOrPhase == PassiveShotDetector.RIGHT_LEVER_AUTO_SLOT
        ) {
            val expected = expectation
            if (expected != null) {
                val detected = detectMismatch(frame, expected)
                if (detected != null) {
                    mismatch = detected
                    return detected
                }
            }
        }
        return null
    }

    /** Suspends target-weight baseline while a post-start cup placement is settling for re-tare. */
    fun onCupPlacementRebaseStart(atMs: Long) {
        if (!active) return
        savedBaselineHundredthsGram = baselineHundredthsGram
        savedBaselineSetAtMs = baselineSetAtMs
        savedBaselineFromFallback = baselineFromFallback
        savedTareConfirmed = tareConfirmed
        savedTareDispatchSucceeded = tareDispatchSucceeded
        cupRebaseInProgress = true
        cupRebaseStartedAtMs = atMs
        baselineHundredthsGram = null
        baselineFromFallback = false
        tareConfirmed = false
        tareDispatchSucceeded = false
    }

    /** Restores the suspended baseline if the cup was lifted back off before re-tare dispatched. */
    fun onCupPlacementRebaseCancelled() {
        if (!active || !cupRebaseInProgress) return
        cupRebaseInProgress = false
        cupRebaseStartedAtMs = null
        baselineHundredthsGram = savedBaselineHundredthsGram
        baselineSetAtMs = savedBaselineSetAtMs
        baselineFromFallback = savedBaselineFromFallback
        tareConfirmed = savedTareConfirmed
        tareDispatchSucceeded = savedTareDispatchSucceeded
        clearSavedBaseline()
    }

    /** Records a tare already dispatched by the shared passive tare coordinator for this same shot. */
    fun onExternalTareDispatched(requestedAtMs: Long, allowRetare: Boolean = false) {
        if (!active || (!allowRetare && tareRequested)) return
        tareRequested = true
        tareDispatchSucceeded = false
        tareRequestedAtMs = requestedAtMs
        if (allowRetare) {
            clearSavedBaseline()
            cupRebaseInProgress = true
            cupRebaseStartedAtMs = requestedAtMs
            lastRetareWindowStartMs = requestedAtMs
            baselineHundredthsGram = null
            baselineFromFallback = false
            tareConfirmed = false
        }
    }

    /** Records an App-side software tare baseline established by the shared passive tare coordinator. */
    fun onSoftwareBaselineLocked(baselineHundredthsGram: Int, atMs: Long) {
        if (!active || scaleDisarmed) return
        if (!ScaleReadingPolicy.supportedWeight(baselineHundredthsGram)) return
        clearSavedBaseline()
        tareRequested = true
        tareDispatchSucceeded = true
        tareRequestedAtMs = atMs
        this.baselineHundredthsGram = baselineHundredthsGram
        baselineSetAtMs = atMs
        baselineFromFallback = false
        tareConfirmed = true
        cupRebaseInProgress = false
        cupRebaseStartedAtMs = null
        lastSampleAtMs = atMs
    }

    private fun clearSavedBaseline() {
        savedBaselineHundredthsGram = null
        savedBaselineSetAtMs = 0L
        savedBaselineFromFallback = false
        savedTareConfirmed = false
        savedTareDispatchSucceeded = false
    }

    fun onTareResult(succeeded: Boolean, atMs: Long) {
        if (!active || !tareRequested) return
        if (succeeded) {
            tareDispatchSucceeded = true
            if (tareRequestedAtMs == null || atMs < tareRequestedAtMs!!) tareRequestedAtMs = atMs
        }
    }

    /** Evaluates pending auto-tare, baseline locking, and target-weight stop on the latest scale sample. */
    fun evaluate(
        nowMs: Long,
        scaleReady: Boolean,
        scaleSupportsTargetWeight: Boolean,
        scaleCanTare: Boolean,
        reading: WeightReading?,
        scaleEpoch: Long = armedScaleEpoch,
    ): Action {
        if (!active || !weightStopArmed) return Action.NONE
        val expected = expectation ?: return Action.NONE
        if (expected.targetHundredthsGram <= 0) return Action.NONE
        if (!scaleReady || !scaleSupportsTargetWeight || scaleEpoch != armedScaleEpoch) {
            scaleDisarmed = true
            return Action.NONE
        }

        val elapsedWallMs = nowMs - startedAtMs
        if (!tareRequested && scaleCanTare && elapsedWallMs >= tareDelayMs) {
            tareRequested = true
            tareRequestedAtMs = nowMs
            return Action.TARE
        }

        val fresh = reading?.takeIf { ScaleReadingPolicy.isFresh(it.hundredthsGram, it.receivedAtMs, nowMs, maxSampleAgeMs) }
            ?: return Action.NONE

        val tareAt = tareRequestedAtMs
        val afterTare = tareAt != null && fresh.receivedAtMs > tareAt
        val nearZero = fresh.hundredthsGram in -50..45

        if (baselineHundredthsGram == null) {
            if (tareDispatchSucceeded && afterTare && nearZero) {
                baselineHundredthsGram = fresh.hundredthsGram
                baselineSetAtMs = fresh.receivedAtMs
                baselineFromFallback = false
                tareConfirmed = true
                cupRebaseInProgress = false
                cupRebaseStartedAtMs = null
                lastSampleAtMs = fresh.receivedAtMs
                return Action.NONE
            }
            val fallbackReady = if (cupRebaseInProgress) {
                val rebaseAt = cupRebaseStartedAtMs ?: nowMs
                nowMs - rebaseAt >= baselineFallbackDelayMs
            } else {
                elapsedWallMs >= baselineFallbackDelayMs
            }
            if (fallbackReady) {
                baselineHundredthsGram = fresh.hundredthsGram
                baselineSetAtMs = fresh.receivedAtMs
                baselineFromFallback = true
                tareConfirmed = nearZero
                cupRebaseInProgress = false
                cupRebaseStartedAtMs = null
                lastSampleAtMs = fresh.receivedAtMs
                return Action.NONE
            }
            return Action.NONE
        }

        // If tare settled slightly after the fallback lock, rebase to the zeroed scale once.
        val currentBaseline = baselineHundredthsGram!!
        val lateZeroOpen = lastRetareWindowStartMs?.let { nowMs - it <= lateZeroWindowMs }
            ?: (elapsedWallMs <= lateZeroWindowMs)
        if (baselineFromFallback && lateZeroOpen && currentBaseline > 80 && nearZero &&
            (!tareRequested || afterTare)
        ) {
            baselineHundredthsGram = fresh.hundredthsGram
            baselineSetAtMs = fresh.receivedAtMs
            baselineFromFallback = false
            tareConfirmed = true
            lastSampleAtMs = fresh.receivedAtMs
            return Action.NONE
        }

        if (fresh.receivedAtMs <= baselineSetAtMs) return Action.NONE
        if (lastSampleAtMs != null && fresh.receivedAtMs <= lastSampleAtMs!!) return Action.NONE
        lastSampleAtMs = fresh.receivedAtMs

        val freshMachineSeconds = machineElapsedSeconds?.takeIf {
            machineElapsedAtMs?.let { at -> at <= nowMs && nowMs - at <= maxSampleAgeMs } == true
        }
        val elapsedEnough = freshMachineSeconds?.let { it.toLong() * 1000L >= minimumBrewMs }
            ?: (elapsedWallMs >= minimumBrewMs)
        if (!elapsedEnough) return Action.NONE

        val net = fresh.hundredthsGram.toLong() - baselineHundredthsGram!! + expected.compensationHundredthsGram
        if (net >= expected.targetHundredthsGram) {
            autoStopIssued = true
            stopInFlight = true
            return Action.STOP_TARGET_WEIGHT
        }
        return Action.NONE
    }

    /** Admits an explicit manual stop click whenever no stop write is currently in flight. */
    fun requestManualStop(): Boolean {
        if (!active || stopInFlight) return false
        stopInFlight = true
        return true
    }

    /** Settles a dispatched stop write. Auto-stop never retries automatically; manual stop may retry after failure. */
    fun onStopResult(reason: StopReason, outcome: StopOutcome) {
        if (!active) return
        stopInFlight = false
        if (outcome == StopOutcome.SUCCEEDED) {
            stopReason = reason
        }
    }

    fun reset() {
        active = false
        shotId = null
        mismatch = null
        stopReason = null
        baselineHundredthsGram = null
        tareRequested = false
        tareConfirmed = false
        autoStopIssued = false
        stopInFlight = false
        scaleDisarmed = false
        startedAtMs = 0L
        armedScaleEpoch = 0L
        expectation = null
        tareRequestedAtMs = null
        tareDispatchSucceeded = false
        baselineFromFallback = false
        baselineSetAtMs = 0L
        lastSampleAtMs = null
        machineElapsedSeconds = null
        machineElapsedAtMs = null
        cupRebaseInProgress = false
        cupRebaseStartedAtMs = null
        lastRetareWindowStartMs = null
        clearSavedBaseline()
    }

    companion object {
        internal fun detectMismatch(frame: ExtractionTelemetry, expected: SnapshotExpectation): MismatchReason? {
            val modeNibble = frame.statusBits and 0x0F
            if (modeNibble == 0 || modeNibble == 1) {
                val observedFlow = modeNibble == 1
                val observedPressureLogic = (frame.statusBits and 0x10) != 0
                if (observedFlow != expected.variableFlowLogic || observedPressureLogic != expected.pressureLogic) {
                    return MismatchReason.CONTROL_MODE
                }
            }
            val observedTempC = frame.manualStageRaw
            if (observedTempC in 75..105 && expected.temperatureC in 75..105 && observedTempC != expected.temperatureC) {
                return MismatchReason.TEMPERATURE
            }
            return null
        }
    }
}
