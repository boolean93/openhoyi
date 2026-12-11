package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.StopReason
import kotlin.math.max

/**
 * Orchestrates a [CurveSequenceDocument] across multiple sequential sub-curves and drawdown rests
 * as one unified cup in [MobileService], [ShotSeries], and [ShotHistory].
 *
 * Safety invariants:
 * - Never fabricates BLE acknowledgements or retries an `OUTCOME_UNKNOWN` sub-curve.
 * - Any transport disconnect, failed dispatch, or `OUTCOME_UNKNOWN` immediately halts remaining steps.
 * - Scale tare runs at most once before Step 1; subsequent pours preserve cumulative beverage weight.
 */
internal class SequenceExecutionController(
    val document: CurveSequenceDocument,
    val runs: List<CurveSequenceDocument.PlannedRun>,
    val shotId: String,
    val scaleMode: Boolean,
    val totalTargetHundredthsGram: Int,
    startedAtMs: Long,
) {
    enum class Phase {
        POURING,
        RESTING,
        STOPPING,
        ABORTED_IDLE,
        ENDED_OBSERVED,
        OUTCOME_UNKNOWN,
    }

    /** Tracks at-most-once temporary Studio Mode `0x11 brewWait` preheat during [Phase.RESTING]. */
    enum class InterPourPreheatState {
        NONE,
        REQUESTING,
        ACTIVE,
        FAILED,
        UNKNOWN,
    }

    data class LiveStatus(
        val sequenceId: String,
        val sequenceName: String,
        val phase: Phase,
        val currentRunIndex: Int,
        val totalRuns: Int,
        val currentRunWaterMl: Int,
        val currentFlowTenths: Int,
        val remainingRestSeconds: Int?,
        val waitingTemperatureC: Int?,
        val steppedBoilerTargetC: Int?,
        val plannedTotalWaterMl: Int,
        val cumulativeWaterTenthsMl: Int = 0,
        val stageStartElapsedMs: List<Long> = emptyList(),
    )

    var phase: Phase = Phase.POURING
        private set

    var sequenceStartedAtMs: Long = startedAtMs
        private set

    var currentRunIndex: Int = 0
        private set

    var currentPourStartedAtMs: Long = startedAtMs
        private set

    private val pourStartElapsedMs = mutableListOf(0L)
    private var completedWaterTenthsMl: Int = 0
    private var currentSubCurveWaterTenthsMl: Int = 0
    private var nextRunAtMs: Long = 0L
    private var lastExtractionFrameAtMs: Long = 0L
    private var lastRestPointAtMs: Long = 0L
    private var hasObservedBrewingFrame: Boolean = false
    private var hasObservedCurrentRunBrewingFrame: Boolean = false
    private var inCurveBloomObserved: Boolean = false
    private var waitingTemperatureC: Int? = null
    private var interPourPreheatState: InterPourPreheatState = InterPourPreheatState.NONE
    private var interPourPreheatTargetC: Int? = null
    private var interPourPreheatRunIndex: Int = -1
    var terminalReason: String? = null
        private set

    val currentInterPourPreheatState: InterPourPreheatState
        get() = interPourPreheatState

    val currentInterPourPreheatTargetC: Int?
        get() = interPourPreheatTargetC

    val hasActiveInterPourPreheat: Boolean
        get() = interPourPreheatState == InterPourPreheatState.ACTIVE ||
            interPourPreheatState == InterPourPreheatState.REQUESTING

    val active: Boolean
        get() = phase in setOf(Phase.POURING, Phase.RESTING, Phase.STOPPING)

    val effectiveExtractionState: ExtractionState
        get() = when (phase) {
            Phase.POURING, Phase.RESTING -> ExtractionState.RUNNING
            Phase.STOPPING -> ExtractionState.STOP_REQUESTED
            Phase.ABORTED_IDLE -> ExtractionState.IDLE
            Phase.ENDED_OBSERVED -> ExtractionState.ENDED_OBSERVED
            Phase.OUTCOME_UNKNOWN -> ExtractionState.OUTCOME_UNKNOWN
        }

    fun referencedCurveIds(): Set<String> = buildSet {
        add(document.id)
        document.customGroup?.steps?.mapNotNull { it.sourceCurveId }?.let(::addAll)
    }

    fun liveStatus(nowMs: Long): LiveStatus {
        val run = runs[currentRunIndex.coerceIn(0, runs.lastIndex)]
        val projectedInCurveRest = phase == Phase.POURING && run.hasInCurveRestBloom && inCurveBloomObserved
        val displayPhase = if (projectedInCurveRest) Phase.RESTING else phase
        val remainingSec = when {
            phase == Phase.RESTING -> max(0, ((nextRunAtMs - nowMs + 999L) / 1000L).toInt())
            projectedInCurveRest -> {
                val plannedNextMs = run.cyclePeriodSeconds?.let { currentPourStartedAtMs + it * 1000L }
                    ?: (currentPourStartedAtMs + (run.estimatedPourSeconds + run.minRestAfterSeconds) * 1000L)
                max(0, ((plannedNextMs - nowMs + 999L) / 1000L).toInt())
            }
            else -> null
        }
        val cumulativeWater = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceIn(0, 65535)
        return LiveStatus(
            sequenceId = document.id,
            sequenceName = document.name,
            phase = displayPhase,
            currentRunIndex = currentRunIndex,
            totalRuns = runs.size,
            currentRunWaterMl = run.plannedWaterMl,
            currentFlowTenths = run.parameters.target1,
            remainingRestSeconds = remainingSec,
            waitingTemperatureC = waitingTemperatureC,
            steppedBoilerTargetC = null,
            plannedTotalWaterMl = document.totalPlannedWaterMl,
            cumulativeWaterTenthsMl = cumulativeWater,
            stageStartElapsedMs = pourStartElapsedMs.toList(),
        )
    }

    /** Projects a sub-curve [ExtractionTelemetry] onto the unified cumulative timeline. */
    fun projectExtractionFrame(frame: ExtractionTelemetry, nowMs: Long): ExtractionTelemetry {
        lastExtractionFrameAtMs = nowMs
        val activePourPhase = phase == Phase.POURING || phase == Phase.STOPPING
        if (activePourPhase && frame.totalWaterTenthsMl > currentSubCurveWaterTenthsMl) {
            currentSubCurveWaterTenthsMl = frame.totalWaterTenthsMl
        }
        val activePourFrame = activePourPhase && frame.valveOpen && !frame.brewWait
        if (activePourFrame) {
            hasObservedBrewingFrame = true
            hasObservedCurrentRunBrewingFrame = true
        }
        val currentRun = runs[currentRunIndex.coerceIn(0, runs.lastIndex)]
        if (phase == Phase.POURING && currentRun.hasInCurveRestBloom && hasObservedCurrentRunBrewingFrame && frame.brewWait) {
            inCurveBloomObserved = true
        }
        val cumulativeWater = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceIn(0, 65535)
        val cumulativeElapsed = ((nowMs - sequenceStartedAtMs).coerceAtLeast(0L) / 1000L).toInt().coerceIn(0, 65535)
        if (phase == Phase.RESTING) {
            lastRestPointAtMs = nowMs
            return frame.copy(
                slotOrPhase = 8,
                elapsedSeconds = cumulativeElapsed,
                pressureTenthsBar = 0,
                totalWaterTenthsMl = cumulativeWater,
                flowTenthsMlPerSecond = 0,
                statusBits = 64,
                manualStageRaw = 0,
            )
        }
        if (activePourPhase && hasObservedBrewingFrame && (!frame.valveOpen || frame.brewWait)) {
            return frame.copy(
                elapsedSeconds = cumulativeElapsed,
                pressureTenthsBar = 0,
                totalWaterTenthsMl = cumulativeWater,
                flowTenthsMlPerSecond = 0,
                statusBits = 64,
                manualStageRaw = 0,
            )
        }
        return frame.copy(
            elapsedSeconds = cumulativeElapsed,
            totalWaterTenthsMl = cumulativeWater,
        )
    }

    /**
     * Bridges live [IdleTelemetry] across the ~3s pour-end confirmation window, drawdown [Phase.RESTING],
     * and inter-pour start transitions so all 5 curves (water, yield, flow, temperature, pressure) stay
     * continuous without hitting the chart's 1.5s gap break.
     *
     * Uses `statusBits = 64` (active cup / open-dripper drawdown, distinct from live pump `65`) with
     * `flowTenthsMlPerSecond = 0` and `pressureTenthsBar = 0` so cup scale-derived flow and pressure
     * remain continuous while coffee drips into the server.
     */
    fun projectRestFrame(idle: IdleTelemetry, nowMs: Long): ExtractionTelemetry? {
        if (!active || lastExtractionFrameAtMs == 0L) return null
        if (nowMs - lastExtractionFrameAtMs < 350L) return null
        if (lastRestPointAtMs != 0L && nowMs - lastRestPointAtMs < 350L) return null
        lastRestPointAtMs = nowMs
        val cumulativeWater = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceIn(0, 65535)
        val cumulativeElapsed = ((nowMs - sequenceStartedAtMs).coerceAtLeast(0L) / 1000L).toInt().coerceIn(0, 65535)
        return ExtractionTelemetry(
            slotOrPhase = 8,
            elapsedSeconds = cumulativeElapsed,
            pressureTenthsBar = 0,
            totalWaterTenthsMl = cumulativeWater,
            brewTemperatureHundredthsC = idle.brewTemperatureHundredthsC,
            flowTenthsMlPerSecond = 0,
            statusBits = 64,
            manualStageRaw = 0,
            raw = idle.raw,
        )
    }

    /** Returns true if total beverage/scale weight has reached the sequence cutoff. */
    fun checkTotalWeightReached(currentBeverageOrWeightHundredths: Int?): Boolean {
        if (!scaleMode || totalTargetHundredthsGram <= 0 || currentBeverageOrWeightHundredths == null) return false
        return currentBeverageOrWeightHundredths >= totalTargetHundredthsGram
    }

    /**
     * Returns the target temperature (°C) if [Phase.RESTING] in Studio Mode should issue a temporary
     * `0x11 brewWait` preheat for the upcoming pour without altering the machine's global boiler setpoint.
     *
     * Handles constant-temperature holds, inter-pour step-ups (e.g. xBloom 93°C -> 95°C), and
     * step-down pours whose cold-water inflow pulled the boiler below the next target.
     * Dispatched at most once per upcoming run so failed or unknown writes are never auto-retried.
     */
    fun pendingInterPourPreheatTarget(
        studioMode: Boolean,
        boilerSetpointC: Int?,
        correctedHundredthsC: Int?,
        boilerHeatingEnabled: Boolean?,
        firmwareInteger: Int?,
    ): Int? {
        if (phase != Phase.RESTING || !studioMode) return null
        val nextIndex = currentRunIndex + 1
        if (nextIndex >= runs.size) return null
        val nextRun = runs[nextIndex]
        val targetC = nextRun.desiredTemperatureC
        if (targetC !in 75..105) return null
        if (boilerHeatingEnabled == false) return null
        if (firmwareInteger == 0x114 && targetC > 96) return null
        if (interPourPreheatRunIndex == nextIndex && interPourPreheatState != InterPourPreheatState.NONE) return null

        val prevTempC = runs[currentRunIndex].desiredTemperatureC
        val initialTempC = runs.first().desiredTemperatureC
        val isStepDown = targetC < prevTempC || targetC < initialTempC
        val belowBand = correctedHundredthsC != null && correctedHundredthsC < targetC * 100 - 100
        val belowTarget = correctedHundredthsC != null && correctedHundredthsC < targetC * 100
        val boilerLowerThanTarget = boilerSetpointC != null && boilerSetpointC < targetC

        if (isStepDown) {
            return targetC.takeIf { belowBand || (boilerLowerThanTarget && belowTarget) }
        }

        val setpointMismatch = boilerSetpointC != null && boilerSetpointC != targetC
        val tempOutOfBand = correctedHundredthsC != null && !BrewPreparation.isAtTarget(correctedHundredthsC, targetC)
        return targetC.takeIf { setpointMismatch || tempOutOfBand }
    }

    /** Marks that a temporary `0x11 brewWait` write for [runIndex] has been queued to the machine. */
    fun markInterPourPreheatRequesting(runIndex: Int, targetC: Int): Boolean {
        if (phase != Phase.RESTING || runIndex != currentRunIndex + 1) return false
        if (interPourPreheatRunIndex == runIndex && interPourPreheatState != InterPourPreheatState.NONE) return false
        interPourPreheatRunIndex = runIndex
        interPourPreheatTargetC = targetC
        interPourPreheatState = InterPourPreheatState.REQUESTING
        return true
    }

    /** Applies the terminal transport result for an in-flight inter-pour `0x11 brewWait` write. */
    fun markInterPourPreheatResult(runIndex: Int, targetC: Int, succeeded: Boolean, unknown: Boolean) {
        if (interPourPreheatRunIndex != runIndex || interPourPreheatTargetC != targetC) return
        if (interPourPreheatState != InterPourPreheatState.REQUESTING) return
        when {
            succeeded -> {
                interPourPreheatState = InterPourPreheatState.ACTIVE
            }
            unknown -> {
                interPourPreheatState = InterPourPreheatState.UNKNOWN
                if (phase == Phase.RESTING) {
                    waitingTemperatureC = null
                    phase = Phase.OUTCOME_UNKNOWN
                    terminalReason = "段间预热结果未知"
                }
            }
            else -> {
                interPourPreheatState = InterPourPreheatState.FAILED
            }
        }
    }

    /**
     * Consumes any active/in-flight inter-pour `brewWait` state so the caller sends at most one
     * `brewWait(0)` cancellation when aborting or stopping out of [Phase.RESTING].
     */
    fun consumeInterPourPreheatForCancel(): Boolean {
        val needsCancel = hasActiveInterPourPreheat
        clearInterPourPreheat()
        return needsCancel
    }

    private fun clearInterPourPreheat() {
        interPourPreheatState = InterPourPreheatState.NONE
        interPourPreheatTargetC = null
        interPourPreheatRunIndex = -1
    }

    /**
     * Called when the underlying single-curve engine transitions while [Phase.POURING] or [Phase.STOPPING].
     * Inter-pour temperature targets are never written to the machine's global boiler setpoint (`0x04`);
     * Studio Mode handles reheating via temporary `0x11 brewWait` during [Phase.RESTING].
     */
    fun onUnderlyingState(underlying: ExtractionState, nowMs: Long) {
        when (phase) {
            Phase.POURING -> when (underlying) {
                ExtractionState.OUTCOME_UNKNOWN -> {
                    phase = Phase.OUTCOME_UNKNOWN
                    terminalReason = "子段状态未知"
                    return
                }
                ExtractionState.IDLE -> {
                    // Underlying IDLE during POURING means preflight tare or start failed/aborted
                    // before brewing began — never treat an aborted start as a completed pour!
                    waitingTemperatureC = null
                    if (currentRunIndex == 0 && lastExtractionFrameAtMs == 0L) {
                        phase = Phase.ABORTED_IDLE
                        terminalReason = null
                    } else {
                        completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                        currentSubCurveWaterTenthsMl = 0
                        phase = Phase.ENDED_OBSERVED
                        terminalReason = "后续段未启动"
                    }
                    return
                }
                ExtractionState.ENDED_OBSERVED -> {
                    completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                    currentSubCurveWaterTenthsMl = 0
                    if (currentRunIndex >= runs.lastIndex) {
                        phase = Phase.ENDED_OBSERVED
                        terminalReason = "编排完成"
                        return
                    }
                    val finishedRun = runs[currentRunIndex]
                    val cyclePeriod = finishedRun.cyclePeriodSeconds
                    val settleSeconds = if (finishedRun.hasInCurveRestBloom && inCurveBloomObserved) {
                        CurveSequenceDocument.POST_BLOOM_SETTLE_SECONDS
                    } else {
                        CurveSequenceDocument.MIN_SETTLE_SECONDS
                    }
                    nextRunAtMs = if (cyclePeriod != null) {
                        val settleFloor = nowMs + settleSeconds * 1000L
                        val cycleTarget = currentPourStartedAtMs + cyclePeriod * 1000L
                        maxOf(settleFloor, cycleTarget)
                    } else {
                        nowMs + finishedRun.minRestAfterSeconds * 1000L
                    }
                    phase = Phase.RESTING
                    waitingTemperatureC = null
                    hasObservedCurrentRunBrewingFrame = false
                    inCurveBloomObserved = false
                    clearInterPourPreheat()
                    return
                }
                else -> return
            }
            Phase.STOPPING -> when (underlying) {
                ExtractionState.ENDED_OBSERVED, ExtractionState.IDLE -> {
                    completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                    currentSubCurveWaterTenthsMl = 0
                    phase = Phase.ENDED_OBSERVED
                    if (terminalReason == null) terminalReason = StopReason.MANUAL.name
                }
                ExtractionState.OUTCOME_UNKNOWN -> {
                    phase = Phase.OUTCOME_UNKNOWN
                }
                else -> Unit
            }
            else -> Unit
        }
    }

    sealed interface RestTickAction {
        data object KeepWaiting : RestTickAction
        data class DispatchNextRun(val run: CurveSequenceDocument.PlannedRun, val effectiveParameters: StartParameters) : RestTickAction
        data class AbortFailed(val reason: String) : RestTickAction
    }

    /**
     * Evaluates whether [Phase.RESTING] is ready to launch the next pour.
     */
    fun evaluateRestTick(
        nowMs: Long,
        coffeeReady: Boolean,
        studioMode: Boolean,
        correctedHundredthsC: Int?,
        boilerHeatingEnabled: Boolean? = null,
        firmwareInteger: Int? = null,
    ): RestTickAction {
        if (phase != Phase.RESTING) return RestTickAction.KeepWaiting
        if (!coffeeReady) {
            phase = Phase.OUTCOME_UNKNOWN
            terminalReason = "段间连接中断"
            return RestTickAction.AbortFailed("段间连接中断")
        }
        if (interPourPreheatState == InterPourPreheatState.UNKNOWN) {
            waitingTemperatureC = null
            phase = Phase.OUTCOME_UNKNOWN
            terminalReason = "段间预热结果未知"
            return RestTickAction.AbortFailed("段间预热结果未知")
        }
        if (nowMs < nextRunAtMs) return RestTickAction.KeepWaiting

        val nextIndex = currentRunIndex + 1
        val nextRun = runs[nextIndex]
        val prevTempC = runs[currentRunIndex].desiredTemperatureC
        val initialTempC = runs.first().desiredTemperatureC
        val peakPriorTempC = runs.take(nextIndex).maxOf { it.desiredTemperatureC }
        val isIntentionalCooling = nextRun.desiredTemperatureC < prevTempC || nextRun.desiredTemperatureC < initialTempC

        if (studioMode) {
            if (interPourPreheatState == InterPourPreheatState.REQUESTING) {
                if (nowMs - nextRunAtMs > 90_000L) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = "段间等待温度超时"
                    return RestTickAction.AbortFailed("段间等待温度超时")
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
            if (correctedHundredthsC == null) {
                if (nowMs - nextRunAtMs > 90_000L) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = "段间等待温度超时"
                    return RestTickAction.AbortFailed("段间等待温度超时")
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
            if (!BrewPreparation.isAtTarget(correctedHundredthsC, nextRun.desiredTemperatureC)) {
                val actualWholeC = (correctedHundredthsC + 50) / 100
                if (isIntentionalCooling && actualWholeC in nextRun.desiredTemperatureC..(peakPriorTempC + 2)) {
                    // Next pour steps down while the boiler is still above target; dispatch rhythmically
                    // at current cooling temperature so Studio Mode's ±1°C start check passes without blocking
                    // for minutes of passive cooling.
                    waitingTemperatureC = null
                    val aligned = nextRun.parameters.copy(temperatureC = actualWholeC.coerceIn(75, 105))
                    return RestTickAction.DispatchNextRun(nextRun, aligned)
                }
                if (boilerHeatingEnabled == false) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = "段间锅炉未开启加热"
                    return RestTickAction.AbortFailed("段间锅炉未开启加热")
                }
                if (firmwareInteger == 0x114 && nextRun.desiredTemperatureC > 96) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = "当前固件段间预热上限 96°C"
                    return RestTickAction.AbortFailed("当前固件段间预热上限 96°C")
                }
                if (interPourPreheatState == InterPourPreheatState.FAILED) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = "段间预热未发送"
                    return RestTickAction.AbortFailed("段间预热未发送")
                }
                if (nowMs - nextRunAtMs > 90_000L) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = "段间等待温度超时"
                    return RestTickAction.AbortFailed("段间等待温度超时")
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
        }

        waitingTemperatureC = null
        return RestTickAction.DispatchNextRun(nextRun, nextRun.parameters)
    }

    fun markNextRunDispatched(runIndex: Int, nowMs: Long) {
        currentRunIndex = runIndex
        currentPourStartedAtMs = nowMs
        currentSubCurveWaterTenthsMl = 0
        waitingTemperatureC = null
        hasObservedCurrentRunBrewingFrame = false
        inCurveBloomObserved = false
        clearInterPourPreheat()
        val elapsedMs = (nowMs - sequenceStartedAtMs).coerceAtLeast(0L)
        if (pourStartElapsedMs.size <= runIndex) {
            pourStartElapsedMs += elapsedMs
        } else {
            pourStartElapsedMs[runIndex] = elapsedMs
        }
        phase = Phase.POURING
    }

    fun markDispatchFailed(reason: String, unknown: Boolean = false) {
        terminalReason = reason
        phase = if (unknown) Phase.OUTCOME_UNKNOWN else Phase.ENDED_OBSERVED
    }

    /**
     * Requests stopping the entire sequence.
     * Returns `true` if the underlying machine is currently pouring and must receive a `stop` command;
     * returns `false` if the machine is already idle in [Phase.RESTING] (stopped immediately!).
     */
    fun requestStop(reason: String = StopReason.MANUAL.name): Boolean {
        terminalReason = reason
        return when (phase) {
            Phase.RESTING -> {
                waitingTemperatureC = null
                phase = Phase.ENDED_OBSERVED
                false
            }
            Phase.POURING -> {
                phase = Phase.STOPPING
                true
            }
            else -> false
        }
    }
}

/**
 * Extracts per-pour start timestamps (`#1`, `#2`, ...) from recorded sequence [ShotPoint] timelines
 * for subtle vertical stage markers on completed and historical multi-pour charts.
 */
internal object SequenceStageMarkers {
    fun fromPoints(points: List<ShotPoint>): List<Long> {
        if (points.isEmpty()) return emptyList()
        fun isRestFrame(point: ShotPoint): Boolean =
            point.statusBits == 64 && point.machineFlowTenthsMlPerSecond == 0
        fun isPourFrame(point: ShotPoint): Boolean =
            point.machineFlowTenthsMlPerSecond > 0 ||
                (point.statusBits != null && point.statusBits != 64 && point.statusBits != 0 && point.brewing != false)

        val markers = mutableListOf<Long>()
        var sawRestOrGap = false
        var previous: ShotPoint? = null
        for (point in points) {
            val prev = previous
            if (prev != null && point.elapsedMs - prev.elapsedMs > 2_000L) {
                sawRestOrGap = true
            }
            if (isRestFrame(point)) {
                sawRestOrGap = true
            } else if (isPourFrame(point)) {
                if (markers.isEmpty()) {
                    markers += point.elapsedMs
                    sawRestOrGap = false
                } else if (sawRestOrGap && point.elapsedMs - markers.last() >= 2_000L) {
                    markers += point.elapsedMs
                    sawRestOrGap = false
                }
            }
            previous = point
        }
        return markers
    }
}
