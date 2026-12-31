package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HotSwitchFrameBuilder
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.OperationResult
import io.openhoyi.session.StopReason
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Orchestrates live 1–20 stage [AdvancedCurveProfile] extraction via zero-decompression `0x02`
 * hot-switching, cross-stage `0x80` monotonic telemetry stitching, predictive weight lookahead
 * with hand-bump spike rejection, and scale-disconnect / safety-ceiling guardrails.
 */
internal class HotSwitchExecutionController(
    val document: CustomCurveDocument,
    val profile: AdvancedCurveProfile,
    val shotId: String,
    val scaleMode: Boolean,
    val targetOverrideHundredthsGram: Int? = null,
    startedAtMs: Long,
    initiallyRunning: Boolean = true,
) {
    enum class TriggerReason {
        START,
        WEIGHT,
        TIME,
        WATER,
        SAFETY_TIMEOUT,
        SAFETY_WATER,
        SCALE_DISCONNECTED,
        MANUAL,
    }

    data class StageTransition(
        val stageIndex: Int,
        val elapsedMs: Long,
        val trigger: TriggerReason,
    )

    sealed class Action {
        data object None : Action()
        data class HotSwitch(
            val nextStageIndex: Int,
            val parameters: StartParameters,
            val trigger: TriggerReason,
        ) : Action()
        data class Stop(
            val stopReason: StopReason,
            val trigger: TriggerReason,
        ) : Action()
    }

    data class LiveStatus(
        val curveId: String,
        val curveName: String,
        val currentStageIndex: Int,
        val totalStages: Int,
        val currentStage: AdvancedCurveProfile.Stage,
        val stageElapsedMs: Long,
        val stageWaterTenthsMl: Int,
        val currentBeverageWeightHg: Int?,
        val effectiveFinalTargetWeightHg: Int,
        val stageProgress: Float,
        val stageStartElapsedMs: List<Long>,
        val transitions: List<StageTransition>,
        val stitchedElapsedSeconds: Int,
        val stitchedWaterTenthsMl: Int,
        val active: Boolean,
        val abortedByScaleDisconnect: Boolean,
        val completedNormally: Boolean = false,
        val stoppedEarly: Boolean = false,
    )

    val effectiveFinalTargetWeightHg: Int = run {
        val last = profile.stages.last()
        if (last.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT && targetOverrideHundredthsGram != null) {
            val minBound = (profile.previousWeightExitBefore(profile.stages.lastIndex) + 50).coerceAtLeast(50)
            targetOverrideHundredthsGram.coerceIn(minBound, AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
        } else {
            profile.finalTargetWeightHundredthsGram
        }
    }

    private var shotStartedAtMs: Long = startedAtMs
    private var runningStarted: Boolean = initiallyRunning
    val isRunningStarted: Boolean get() = runningStarted
    var active: Boolean = true
        private set
    var currentStageIndex: Int = 0
        private set
    var stageStartedAtMs: Long = startedAtMs
        private set
    var abortedByScaleDisconnect: Boolean = false
        private set
    var completedNormally: Boolean = false
        private set
    var stoppedEarly: Boolean = false
        private set
    var outcomeUnknown: Boolean = false
        private set

    private var stageStartWaterTenths: Int = 0
    private var hotSwitchInFlight: Boolean = false
    private var hotSwitchFailedOrHalted: Boolean = false
    private var pendingTrigger: TriggerReason? = null

    // Independent monotonic 0x80 stitching for elapsed seconds & water across 0x02 hot-switches.
    // Tracking sec & water resets separately guarantees a zero-water Bloom stage never prematurely
    // clears awaitingSecReset on a stale pre-reset frame and double-adds elapsedSeconds.
    private var hotSwitchCount: Int = 0
    private var awaitingSecReset: Boolean = false
    private var activeSecOffset: Int = 0
    private var pendingSecOffset: Int = 0
    private var awaitingWaterReset: Boolean = false
    private var activeWaterOffset: Int = 0
    private var pendingWaterOffset: Int = 0
    private var lastRawElapsedSeconds: Int = -1
    private var lastRawWaterTenths: Int = -1
    var lastStitchedElapsedSeconds: Int = 0
        private set
    var lastStitchedWaterTenths: Int = 0
        private set

    // Anti-spike & predictive flow tracking for weight triggers.
    private var lastAcceptedWeightHg: Int? = null
    private var lastAcceptedWeightAtMs: Long = 0L
    private var smoothedFlowGramsPerSec: Double = 0.0
    private var consecutiveWeightHits: Int = 0
    private var lastValidWeightTimestampMs: Long = startedAtMs
    // Separate live BLE scale frame heartbeat so a connected 10Hz scale is never falsely labeled "disconnected".
    private var lastScaleHeartbeatMs: Long = startedAtMs

    private val transitions = mutableListOf(StageTransition(0, 0L, TriggerReason.START))

    /**
     * Anchors cup/stage/scale-grace clocks to the exact moment extraction enters [ExtractionState.RUNNING]
     * so slow pre-start BLE scale taring during `STARTING` never eats into Stage-0 time or the 4s grace window.
     */
    fun onRunningStarted(nowMs: Long) {
        if (runningStarted || !active) return
        runningStarted = true
        shotStartedAtMs = nowMs
        stageStartedAtMs = nowMs
        lastValidWeightTimestampMs = nowMs
        lastScaleHeartbeatMs = nowMs
    }

    /** Records that a fresh live scale frame arrived, proving the BLE scale link is actively streaming. */
    fun observeScaleHeartbeat(atMs: Long) {
        if (!active) return
        if (atMs > lastScaleHeartbeatMs) {
            lastScaleHeartbeatMs = atMs
        }
    }

    fun stageExitValue(index: Int): Int {
        val st = profile.stages[index]
        return if (index == profile.stages.lastIndex && st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT) {
            effectiveFinalTargetWeightHg
        } else st.exitValue
    }

    fun remainingSafetyWaterMl(): Int {
        val deliveredMl = lastStitchedWaterTenths / 10
        return (profile.totalSafetyWaterBudgetMl - deliveredMl)
            .coerceIn(MIN_REMAINING_SAFETY_WATER_ML, HotSwitchFrameBuilder.MAX_SAFETY_WATER_ML)
    }

    /**
     * Projects raw firmware `0x80` telemetry onto a strictly monotonic cup timeline across
     * `0x02` hot-switches (which reset firmware `S+0x52` elapsed seconds and `S+0x13C` water).
     *
     * Clears `brewWait` (bit 0x20) on active hot-switch frames so Bloom stages keep reporting
     * continuous cup elapsed time in ShotSeries & history without jumping to 00:00.
     */
    fun projectExtractionFrame(frame: ExtractionTelemetry, nowMs: Long): ExtractionTelemetry {
        val rawSec = frame.elapsedSeconds.coerceAtLeast(0)
        val rawWater = frame.totalWaterTenthsMl.coerceAtLeast(0)
        val pastResetWindow = (nowMs - stageStartedAtMs) >= 1_500L

        val stitchedSec = if (hotSwitchCount > 0) {
            if (awaitingSecReset) {
                val secReset = (rawSec == 0 && lastRawElapsedSeconds > 0) ||
                    (lastRawElapsedSeconds >= 0 && rawSec < lastRawElapsedSeconds) ||
                    (lastRawElapsedSeconds <= 0 && rawSec <= 1) ||
                    pastResetWindow
                if (secReset) {
                    activeSecOffset = maxOf(pendingSecOffset, lastStitchedElapsedSeconds)
                    awaitingSecReset = false
                    maxOf(lastStitchedElapsedSeconds, activeSecOffset + rawSec)
                } else {
                    // Stale pre-reset frame from the ending stage during BLE flight window:
                    // keep using previous activeSecOffset so rawSec is NEVER double-counted!
                    val preReset = maxOf(lastStitchedElapsedSeconds, activeSecOffset + rawSec)
                    pendingSecOffset = maxOf(pendingSecOffset, preReset)
                    preReset
                }
            } else {
                if (lastRawElapsedSeconds >= 2 && rawSec + 1 < lastRawElapsedSeconds) {
                    activeSecOffset = maxOf(activeSecOffset, lastStitchedElapsedSeconds)
                }
                maxOf(lastStitchedElapsedSeconds, activeSecOffset + rawSec)
            }
        } else {
            maxOf(lastStitchedElapsedSeconds, rawSec)
        }.coerceIn(0, 65535)

        val stitchedWater = if (hotSwitchCount > 0) {
            if (awaitingWaterReset) {
                val waterReset = (rawWater <= 5 && lastRawWaterTenths > 5) ||
                    (lastRawWaterTenths >= 0 && rawWater + 5 < lastRawWaterTenths) ||
                    lastRawWaterTenths <= 5 ||
                    pastResetWindow
                if (waterReset) {
                    activeWaterOffset = maxOf(pendingWaterOffset, lastStitchedWaterTenths)
                    awaitingWaterReset = false
                    maxOf(lastStitchedWaterTenths, activeWaterOffset + rawWater)
                } else {
                    val preReset = maxOf(lastStitchedWaterTenths, activeWaterOffset + rawWater)
                    pendingWaterOffset = maxOf(pendingWaterOffset, preReset)
                    preReset
                }
            } else {
                if (lastRawWaterTenths >= 10 && rawWater + 10 < lastRawWaterTenths) {
                    activeWaterOffset = maxOf(activeWaterOffset, lastStitchedWaterTenths)
                }
                maxOf(lastStitchedWaterTenths, activeWaterOffset + rawWater)
            }
        } else {
            maxOf(lastStitchedWaterTenths, rawWater)
        }.coerceIn(0, 65535)

        lastRawElapsedSeconds = rawSec
        lastRawWaterTenths = rawWater
        lastStitchedElapsedSeconds = stitchedSec
        lastStitchedWaterTenths = stitchedWater

        // Keep valveOpen (0x40) active and clear brewWait (0x20) during hot-switch shots (including Bloom),
        // because ShotSeries drops displayElapsedSeconds to null (00:00) whenever brewWait is set.
        val cleanStatusBits = (frame.statusBits and 0x20.inv()) or 0x40
        return frame.copy(
            elapsedSeconds = stitchedSec,
            totalWaterTenthsMl = stitchedWater,
            statusBits = cleanStatusBits,
        )
    }

    /** Feeds a live tared beverage weight sample (hundredths of gram) with anti-spike filtering. */
    fun observeBeverageWeight(weightHundredthsGram: Int, atMs: Long): Boolean {
        if (!active) return false
        val prev = lastAcceptedWeightHg
        if (prev != null) {
            val dtMs = atMs - lastAcceptedWeightAtMs
            if (dtMs <= 0L) return false
            val delta = weightHundredthsGram - prev
            // Reject mechanical cup bump spikes (> 1.5g jump in a single <=400ms step).
            if (dtMs <= SPIKE_WINDOW_MS && abs(delta) > SPIKE_DELTA_HG) {
                return false
            }
            if (dtMs >= 50L) {
                val instantFlow = ((delta.coerceAtLeast(0)) / 100.0) / (dtMs / 1000.0)
                val clamped = instantFlow.coerceIn(0.0, 6.0)
                smoothedFlowGramsPerSec = if (smoothedFlowGramsPerSec <= 0.0) clamped
                else smoothedFlowGramsPerSec * 0.6 + clamped * 0.4
            }
        }
        lastAcceptedWeightHg = weightHundredthsGram
        lastAcceptedWeightAtMs = atMs
        lastValidWeightTimestampMs = atMs
        if (atMs > lastScaleHeartbeatMs) {
            lastScaleHeartbeatMs = atMs
        }
        return true
    }

    /**
     * Evaluates whether the active stage should hot-switch to the next stage or stop the cup.
     * Safe to invoke on every weight notification, `0x80` frame, and periodic watch tick.
     */
    fun evaluate(nowMs: Long, scaleReady: Boolean): Action {
        if (!active || !runningStarted || hotSwitchInFlight || outcomeUnknown || hotSwitchFailedOrHalted) return Action.None

        // Hard scale-disconnect safety for scale-dependent advanced curves:
        // only abort as SCALE_DISCONNECTED when the scale actually disconnects or stops streaming
        // live frames after entering RUNNING (never during STARTING preflight or on a live 10Hz scale).
        if (profile.requiresScale) {
            val heartbeatStale = nowMs - lastScaleHeartbeatMs > SCALE_STALE_ABORT_MS &&
                nowMs - shotStartedAtMs > SCALE_INITIAL_GRACE_MS
            if (!scaleReady || heartbeatStale) {
                return abortForScaleDisconnect()
            }
        }

        val idx = currentStageIndex
        val stage = profile.stages[idx]
        val isLast = idx == profile.stages.lastIndex
        val stageElapsedMs = (nowMs - stageStartedAtMs).coerceAtLeast(0L)
        val stageWaterTenths = (lastStitchedWaterTenths - stageStartWaterTenths).coerceAtLeast(0)

        // 1. Primary stage exit condition.
        when (stage.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                val weight = lastAcceptedWeightHg
                val fresh = weight != null && nowMs - lastAcceptedWeightAtMs <= SCALE_STALE_ABORT_MS
                val targetHg = stageExitValue(idx)
                val minStartMs = if (isLast) FINAL_WEIGHT_MIN_SHOT_MS else INTERMEDIATE_WEIGHT_MIN_SHOT_MS
                if (fresh && weight != null && nowMs - shotStartedAtMs >= minStartMs) {
                    val effective = if (isLast) {
                        weight + profile.compensationHundredthsGram
                    } else {
                        val leadHg = (smoothedFlowGramsPerSec * HOT_SWITCH_LEAD_SECONDS * 100.0)
                            .roundToInt()
                            .coerceIn(0, MAX_LEAD_HG)
                        weight + leadHg
                    }
                    if (effective >= targetHg) {
                        consecutiveWeightHits++
                        if (consecutiveWeightHits >= REQUIRED_CONSECUTIVE_WEIGHT_HITS) {
                            return advanceOrStop(idx, TriggerReason.WEIGHT)
                        }
                    } else {
                        consecutiveWeightHits = 0
                    }
                }
            }
            AdvancedCurveProfile.ExitConditionType.TIME -> {
                if (stageElapsedMs >= stage.exitValue * 1000L) {
                    return advanceOrStop(idx, TriggerReason.TIME)
                }
            }
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                if (stageWaterTenths >= stage.exitValue) {
                    return advanceOrStop(idx, TriggerReason.WATER)
                }
            }
        }

        // 2. Silent per-stage safety timeout & safety water guardrails.
        val timeoutSec = profile.effectiveSafetyTimeoutSeconds(idx)
        if (stageElapsedMs >= timeoutSec * 1000L) {
            return advanceOrStop(idx, TriggerReason.SAFETY_TIMEOUT)
        }
        val safetyWaterTenths = profile.effectiveSafetyWaterMl(idx) * 10
        if (!stage.action.isBloom && stageWaterTenths >= safetyWaterTenths) {
            return advanceOrStop(idx, TriggerReason.SAFETY_WATER)
        }

        return Action.None
    }

    fun onScaleDisconnected(): Action {
        if (!active || !profile.requiresScale) return Action.None
        return abortForScaleDisconnect()
    }

    private fun abortForScaleDisconnect(): Action {
        abortedByScaleDisconnect = true
        stoppedEarly = true
        completedNormally = false
        active = false
        hotSwitchInFlight = false
        return Action.Stop(StopReason.SCALE_UNAVAILABLE, TriggerReason.SCALE_DISCONNECTED)
    }

    private fun advanceOrStop(currentIdx: Int, trigger: TriggerReason): Action {
        if (currentIdx >= profile.stages.lastIndex) {
            active = false
            completedNormally = true
            stoppedEarly = false
            val stopReason = if (trigger == TriggerReason.WEIGHT) StopReason.TARGET_WEIGHT else StopReason.STAGE_COMPLETE
            return Action.Stop(stopReason, trigger)
        }
        val nextIdx = currentIdx + 1
        val nextParams = profile.buildStageParameters(
            index = nextIdx,
            temperatureC = document.temperatureC,
            remainingSafetyWaterMl = remainingSafetyWaterMl(),
        )
        hotSwitchInFlight = true
        pendingTrigger = trigger
        return Action.HotSwitch(nextIdx, nextParams, trigger)
    }

    fun onHotSwitchResult(nextStageIndex: Int, result: OperationResult, nowMs: Long) {
        hotSwitchInFlight = false
        val trigger = pendingTrigger ?: TriggerReason.TIME
        pendingTrigger = null
        when (result) {
            is OperationResult.Success -> {
                if (!active) return
                hotSwitchCount++
                pendingSecOffset = maxOf(pendingSecOffset, lastStitchedElapsedSeconds)
                pendingWaterOffset = maxOf(pendingWaterOffset, lastStitchedWaterTenths)
                awaitingSecReset = true
                awaitingWaterReset = true
                currentStageIndex = nextStageIndex.coerceIn(0, profile.stages.lastIndex)
                stageStartedAtMs = nowMs
                stageStartWaterTenths = lastStitchedWaterTenths
                consecutiveWeightHits = 0
                transitions += StageTransition(
                    stageIndex = currentStageIndex,
                    elapsedMs = (nowMs - shotStartedAtMs).coerceAtLeast(0L),
                    trigger = trigger,
                )
            }
            is OperationResult.Unknown -> {
                outcomeUnknown = true
                stoppedEarly = true
                active = false
            }
            is OperationResult.Failed, is OperationResult.Cancelled -> {
                // Do not spin-loop retrying a rejected/failed write; keep current stage under hardware water ceiling.
                hotSwitchFailedOrHalted = true
            }
        }
    }

    /**
     * Builds persisted stage-cut markers aligned to [points]'s timeline so history & review charts
     * render the exact hot-switch cut lines observed during the shot.
     */
    fun buildPersistedStageMarkers(points: List<ShotPoint>): List<ShotStageMarker> {
        if (points.isEmpty() || transitions.size <= 1) return emptyList()
        val firstMs = points.first().elapsedMs.coerceAtLeast(0L)
        val lastMs = points.last().elapsedMs.coerceAtLeast(firstMs)
        return transitions.mapNotNull { t ->
            val st = profile.stages.getOrNull(t.stageIndex) ?: return@mapNotNull null
            val alignedMs = if (t.stageIndex == 0) firstMs else (firstMs + t.elapsedMs).coerceIn(firstMs, lastMs)
            val summary = when (st.action) {
                AdvancedCurveProfile.StageAction.BLOOM -> "Bloom"
                AdvancedCurveProfile.StageAction.FLOW -> String.format(java.util.Locale.ROOT, "%.1f mL/s", st.targetTenths / 10.0)
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> String.format(java.util.Locale.ROOT, "%.1f bar", st.targetTenths / 10.0)
            }
            ShotStageMarker(stageNumber = t.stageIndex + 1, elapsedMs = alignedMs, summary = summary)
        }
    }

    fun stopOrAbort() {
        if (active && !completedNormally) {
            stoppedEarly = true
        }
        active = false
        hotSwitchInFlight = false
    }

    fun liveStatus(nowMs: Long, currentBeverageWeightHg: Int? = lastAcceptedWeightHg): LiveStatus {
        val idx = currentStageIndex.coerceIn(0, profile.stages.lastIndex)
        val stage = profile.stages[idx]
        val stageElapsedMs = (nowMs - stageStartedAtMs).coerceAtLeast(0L)
        val stageWaterTenths = (lastStitchedWaterTenths - stageStartWaterTenths).coerceAtLeast(0)
        val progress = when (stage.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                val prevW = profile.previousWeightExitBefore(idx)
                val targetW = stageExitValue(idx)
                val span = (targetW - prevW).coerceAtLeast(50)
                val cur = currentBeverageWeightHg ?: 0
                ((cur - prevW).toFloat() / span.toFloat()).coerceIn(0.04f, 1f)
            }
            AdvancedCurveProfile.ExitConditionType.TIME -> {
                val totalMs = (stage.exitValue * 1000L).coerceAtLeast(1000L)
                (stageElapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0.04f, 1f)
            }
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                val targetTenths = stage.exitValue.coerceAtLeast(10)
                (stageWaterTenths.toFloat() / targetTenths.toFloat()).coerceIn(0.04f, 1f)
            }
        }
        return LiveStatus(
            curveId = document.id,
            curveName = document.name,
            currentStageIndex = idx,
            totalStages = profile.stages.size,
            currentStage = stage,
            stageElapsedMs = stageElapsedMs,
            stageWaterTenthsMl = stageWaterTenths,
            currentBeverageWeightHg = currentBeverageWeightHg,
            effectiveFinalTargetWeightHg = effectiveFinalTargetWeightHg,
            stageProgress = progress,
            stageStartElapsedMs = transitions.map { it.elapsedMs },
            transitions = transitions.toList(),
            stitchedElapsedSeconds = lastStitchedElapsedSeconds,
            stitchedWaterTenthsMl = lastStitchedWaterTenths,
            active = active,
            abortedByScaleDisconnect = abortedByScaleDisconnect,
            completedNormally = completedNormally,
            stoppedEarly = stoppedEarly,
        )
    }

    companion object {
        const val MIN_REMAINING_SAFETY_WATER_ML = 15
        const val SPIKE_WINDOW_MS = 400L
        const val SPIKE_DELTA_HG = 150
        const val HOT_SWITCH_LEAD_SECONDS = 0.25
        const val MAX_LEAD_HG = 150
        const val REQUIRED_CONSECUTIVE_WEIGHT_HITS = 2
        const val INTERMEDIATE_WEIGHT_MIN_SHOT_MS = 800L
        const val FINAL_WEIGHT_MIN_SHOT_MS = 2_000L
        const val SCALE_STALE_ABORT_MS = 1_500L
        const val SCALE_INITIAL_GRACE_MS = 4_000L
    }
}
