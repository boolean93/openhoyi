package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.StartParameters
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.StopReason
import kotlin.math.abs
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

    private data class RestRollbackSnapshot(
        val previousRunIndex: Int,
        val previousPourStartedAtMs: Long,
        val previousPourStartElapsedMsSize: Int,
        val previousNextRunAtMs: Long,
        val previousActiveBrewWaitTargetC: Int?,
        val previousInterPourPreheatState: InterPourPreheatState,
        val previousInterPourPreheatTargetC: Int?,
        val previousInterPourPreheatRunIndex: Int,
        val previousLastInterPourWriteSentAtMs: Long,
        val previousPrePourRestoreComplete: Boolean,
        val previousInterPourFailureCount: Int,
        val previousInterPourRetryNotBeforeMs: Long,
    )

    private val pourStartElapsedMs = mutableListOf(0L)
    private var completedWaterTenthsMl: Int = 0
    private var currentSubCurveWaterTenthsMl: Int = 0
    private var nextRunAtMs: Long = 0L
    private var lastExtractionFrameAtMs: Long = 0L
    private var lastRestPointAtMs: Long = 0L
    private var hasObservedBrewingFrame: Boolean = false
    private var currentRunObservedBrewingFrame: Boolean = false
    private var waitingTemperatureC: Int? = null
    private var interPourPreheatState: InterPourPreheatState = InterPourPreheatState.NONE
    private var interPourPreheatTargetC: Int? = null
    private var activeBrewWaitTargetC: Int? = null
    private var interPourPreheatRunIndex: Int = -1
    private var lastInterPourWriteSentAtMs: Long = Long.MIN_VALUE
    private var prePourRestoreComplete: Boolean = false
    private var interPourFailureCount: Int = 0
    private var interPourRetryNotBeforeMs: Long = Long.MIN_VALUE
    private var pendingRestRollback: RestRollbackSnapshot? = null
    private val thermalObserver = GreyBoxThermalObserver()
    var terminalReason: String? = null
        private set

    val currentInterPourPreheatState: InterPourPreheatState
        get() = interPourPreheatState

    val currentInterPourPreheatTargetC: Int?
        get() = interPourPreheatTargetC

    val estimatedCoreC: Double?
        get() = if (thermalObserver.isInitialized) thermalObserver.estimatedCoreC else null

    val hasActiveInterPourPreheat: Boolean
        get() = interPourPreheatState == InterPourPreheatState.REQUESTING || activeBrewWaitTargetC != null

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
        val remainingSec = if (phase == Phase.RESTING) {
            max(0, ((nextRunAtMs - nowMs + 999L) / 1000L).toInt())
        } else null
        val cumulativeWater = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceIn(0, 65535)
        return LiveStatus(
            sequenceId = document.id,
            sequenceName = document.name,
            phase = phase,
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
            if (phase == Phase.POURING) {
                currentRunObservedBrewingFrame = true
            }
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
     * Feeds a live corrected boiler temperature and flow sample into the continuous 2-node grey-box
     * Kalman thermal observer across both [Phase.POURING] and [Phase.RESTING].
     */
    fun observeTelemetry(
        correctedHundredthsC: Int?,
        flowMlPerSec: Double,
        isBrewing: Boolean,
        boilerSetpointC: Int?,
        nowMs: Long,
    ) {
        if (!active || correctedHundredthsC == null) return
        val currentRunTempC = runs.getOrNull(currentRunIndex)?.desiredTemperatureC
        // During active brewing (`isBrewing`), prefer active brewWait or current run target so
        // step-down recipes do not falsely assume global boiler heating while pumping. Once
        // pumping stops (`!isBrewing`, including the post-pour idle confirmation window where
        // stock 1.1.4/1.1.6 firmware has already cleared S+0xd6=0 and reverted S+0xF0=S+0xF8),
        // fall back to boilerSetpointC so idle confirmation heating is accurately observed.
        val activeSetpointC = if (isBrewing) {
            activeBrewWaitTargetC ?: currentRunTempC ?: boilerSetpointC
        } else {
            activeBrewWaitTargetC ?: boilerSetpointC ?: currentRunTempC
        }?.toDouble() ?: return
        thermalObserver.observe(
            tempC = correctedHundredthsC / 100.0,
            activeSetpointC = activeSetpointC,
            isBrewing = isBrewing,
            flowMlPerSec = flowMlPerSec,
            nowMs = nowMs,
        )
    }

    /** Convenience overload for idle drawdown rest ticks (`flow = 0`, `isBrewing = false`). */
    fun observeRestTemperature(
        correctedHundredthsC: Int?,
        nowMs: Long,
        boilerSetpointC: Int? = null,
    ) {
        if (phase != Phase.RESTING) return
        observeTelemetry(
            correctedHundredthsC = correctedHundredthsC,
            flowMlPerSec = 0.0,
            isBrewing = false,
            boilerSetpointC = boilerSetpointC,
            nowMs = nowMs,
        )
    }

    /** Predicts the 12 s zero-heat coast-up peak (°C × 100) from the grey-box Kalman observer. */
    internal fun predictedZeroHeatPeakHundredthsC(correctedHundredthsC: Int): Int {
        val peakC = ThermalCommandGovernor.predictedZeroHeatPeakC(thermalObserver, correctedHundredthsC / 100.0)
        return kotlin.math.round(peakC * 100.0).toInt()
    }

    private fun isObserverAligned(correctedHundredthsC: Int): Boolean =
        thermalObserver.isInitialized &&
            abs(thermalObserver.estimatedNtcC * 100.0 - correctedHundredthsC) <= 80.0

    private fun isWithinLeadStartWindow(correctedHundredthsC: Int, targetC: Int): Boolean {
        val targetHundredths = targetC * 100
        val predPeakHundredths = predictedZeroHeatPeakHundredthsC(correctedHundredthsC)
        return correctedHundredthsC in (targetHundredths - LEAD_START_DIRECT_FLOOR_HUNDREDTHS)..(targetHundredths + LEAD_START_OVERSHOOT_CEIL_HUNDREDTHS) ||
            (correctedHundredthsC in (targetHundredths - LEAD_START_FLOOR_DELTA_HUNDREDTHS)..(targetHundredths + LEAD_START_OVERSHOOT_CEIL_HUNDREDTHS) &&
                predPeakHundredths >= targetHundredths - LEAD_PEAK_MARGIN_HUNDREDTHS)
    }

    private fun canDispatchNonCoolingAtTemperature(correctedHundredthsC: Int, targetC: Int): Boolean {
        if (BrewPreparation.isAtTarget(correctedHundredthsC, targetC)) return true
        if (interPourPreheatState == InterPourPreheatState.FAILED || !isObserverAligned(correctedHundredthsC)) return false
        return isWithinLeadStartWindow(correctedHundredthsC, targetC)
    }

    /**
     * Returns the desired temporary `0x11 brewWait` command (`75..96` °C, or `0` to cancel back to
     * global setpoint `S+0xF8` and unconditionally clear firmware `S+0xd6`) during [Phase.RESTING]
     * in Studio Mode.
     *
     * Uses [ThermalCommandGovernor] (2-node grey-box Kalman observer + exact firmware PI forward
     * rollout) for both predictive boost and active `0%-PWM` coast-up braking, with a 2 s dwell
     * anti-chatter filter and a pre-pour restore window (~1.2 s before [nextRunAtMs]). Definite
     * unsent transport failures allow bounded retries after cooldown; `UNKNOWN` is never retried.
     */
    fun pendingInterPourPreheatTarget(
        studioMode: Boolean,
        boilerSetpointC: Int?,
        correctedHundredthsC: Int?,
        boilerHeatingEnabled: Boolean?,
        firmwareInteger: Int?,
        nowMs: Long = 0L,
    ): Int? {
        if (phase != Phase.RESTING || !studioMode) return null
        val nextIndex = currentRunIndex + 1
        if (nextIndex >= runs.size) return null
        val nextRun = runs[nextIndex]
        val targetC = nextRun.desiredTemperatureC
        if (targetC !in 75..105) return null
        if (boilerHeatingEnabled == false) return null
        if (firmwareInteger == 0x114 && targetC > 96) return null

        // Never issue overlapping writes or auto-retry terminal failed/unknown transport outcomes.
        if (interPourPreheatRunIndex == nextIndex &&
            interPourPreheatState in setOf(
                InterPourPreheatState.REQUESTING,
                InterPourPreheatState.FAILED,
                InterPourPreheatState.UNKNOWN,
            )
        ) {
            return null
        }

        // Respect retry cooldown after a definite unsent transient 0x11 failure.
        if (interPourPreheatRunIndex == nextIndex &&
            interPourRetryNotBeforeMs != Long.MIN_VALUE &&
            nowMs < interPourRetryNotBeforeMs
        ) {
            return null
        }

        val prevTempC = runs[currentRunIndex].desiredTemperatureC
        val initialTempC = runs.first().desiredTemperatureC
        val isStepDown = targetC < prevTempC || targetC < initialTempC
        if (isStepDown) {
            if (interPourPreheatRunIndex == nextIndex && interPourPreheatState != InterPourPreheatState.NONE) {
                return null
            }
            val belowBand = correctedHundredthsC != null && correctedHundredthsC < targetC * 100 - 100
            val belowTarget = correctedHundredthsC != null && correctedHundredthsC < targetC * 100
            val boilerLowerThanTarget = boilerSetpointC != null && boilerSetpointC < targetC
            return targetC.takeIf { belowBand || (boilerLowerThanTarget && belowTarget) }
        }

        val effectiveMachineTargetC = activeBrewWaitTargetC ?: boilerSetpointC
        val remainingToDueMs = nextRunAtMs - nowMs
        val targetHundredths = targetC * 100
        val overdueBelowStartFloor = nowMs > nextRunAtMs &&
            correctedHundredthsC != null &&
            correctedHundredthsC < targetHundredths - 100 &&
            !canDispatchNonCoolingAtTemperature(correctedHundredthsC, targetC)
        val inPrePourRestoreWindow = remainingToDueMs <= ThermalCommandGovernor.PRE_POUR_RESTORE_WINDOW_MS &&
            !overdueBelowStartFloor

        // Pre-pour clean restore: ensure S+0xF0 matches targetC (and S+0xd6 is cleared!) before 0x02 launches.
        if (inPrePourRestoreWindow) {
            if (activeBrewWaitTargetC != null && activeBrewWaitTargetC != targetC) {
                return if (boilerSetpointC == targetC) 0 else targetC
            }
            if (activeBrewWaitTargetC == null && boilerSetpointC != null && boilerSetpointC != targetC) {
                return targetC
            }
            // If we already finished pre-pour restore (or never needed boost/brake), hold steady unless
            // we are past due and still below the ±1°C band with no active brewWait.
            if (prePourRestoreComplete || activeBrewWaitTargetC == targetC) {
                return null
            }
            val tempOutOfBand = correctedHundredthsC != null && !BrewPreparation.isAtTarget(correctedHundredthsC, targetC)
            return targetC.takeIf { tempOutOfBand }
        }

        // During active drawdown rest (> 1.2 s before nextRunAtMs) or overdue low-temp recovery:
        // run Two-Sided Command Governor, always respecting the 2 s anti-chatter dwell after any
        // prior write (including pre-pour restore) so borderline recovery never chatters.
        val isFirstCommandThisRest = (interPourPreheatRunIndex != nextIndex || interPourPreheatState == InterPourPreheatState.NONE)
        if (!isFirstCommandThisRest &&
            lastInterPourWriteSentAtMs != Long.MIN_VALUE &&
            nowMs - lastInterPourWriteSentAtMs < ThermalCommandGovernor.MIN_COMMAND_DWELL_MS
        ) {
            return null
        }

        if (correctedHundredthsC == null) {
            val setpointMismatch = boilerSetpointC != null && boilerSetpointC != targetC
            return targetC.takeIf { isFirstCommandThisRest && setpointMismatch }
        }
        if (!thermalObserver.isInitialized) {
            observeRestTemperature(correctedHundredthsC, nowMs, boilerSetpointC)
        }

        val maxCmdC = if (firmwareInteger == 0x114) {
            ThermalCommandGovernor.MAX_PREHEAT_C
        } else {
            max(targetC, ThermalCommandGovernor.MAX_PREHEAT_C).coerceAtMost(105)
        }
        val rawDesiredC = ThermalCommandGovernor.chooseRestSetpoint(
            observer = thermalObserver,
            measuredTempC = correctedHundredthsC / 100.0,
            targetC = targetC,
            remainingToDueMs = remainingToDueMs,
            maxCommandC = maxCmdC,
        )
        // While overdue and already below the start floor, never emit a 0%-PWM brake (< targetC):
        // clamp to targetC so we either boost (> targetC) or cleanly hold/restore targetC ready to launch.
        val desiredC = if (overdueBelowStartFloor) max(rawDesiredC, targetC) else rawDesiredC

        val currentC = effectiveMachineTargetC ?: targetC
        if (isFirstCommandThisRest) {
            // Skip redundant first write if desired already equals machine's steady setpoint and temp is in band.
            val tempOutOfBand = !BrewPreparation.isAtTarget(correctedHundredthsC, targetC)
            if (desiredC == currentC && !tempOutOfBand) return null
            if (desiredC == targetC && boilerSetpointC == targetC) {
                return targetC.takeIf { tempOutOfBand }
            }
            return desiredC
        }

        // Anti-chatter for subsequent governor updates: emit on mode cross (boost <-> hold <-> brake) or >= 2°C step.
        val crossedMode = (desiredC < targetC) != (currentC < targetC) ||
            (desiredC > targetC) != (currentC > targetC)
        if (!crossedMode && abs(desiredC - currentC) < 2) return null

        // When returning to targetC and machine's saved boiler setpoint already equals targetC,
        // emit 0 (`brewWait(0)`) to unconditionally clear S+0xd6 and restore S+0xF0 = S+0xF8.
        return if (desiredC == targetC && boilerSetpointC == targetC) 0 else desiredC
    }

    /** Marks that a temporary `0x11 brewWait` write (`75..105` or `0` cancel) for [runIndex] has been queued. */
    fun markInterPourPreheatRequesting(runIndex: Int, targetC: Int, nowMs: Long = 0L): Boolean {
        if (phase != Phase.RESTING || runIndex != currentRunIndex + 1) return false
        if (interPourPreheatRunIndex == runIndex &&
            interPourPreheatState in setOf(
                InterPourPreheatState.REQUESTING,
                InterPourPreheatState.FAILED,
                InterPourPreheatState.UNKNOWN,
            )
        ) {
            return false
        }
        if (interPourPreheatRunIndex == runIndex &&
            interPourRetryNotBeforeMs != Long.MIN_VALUE &&
            nowMs < interPourRetryNotBeforeMs
        ) {
            return false
        }
        interPourPreheatRunIndex = runIndex
        interPourPreheatTargetC = targetC
        interPourPreheatState = InterPourPreheatState.REQUESTING
        val nextTargetC = runs.getOrNull(runIndex)?.desiredTemperatureC
        if (targetC != 0 && targetC != nextTargetC) {
            prePourRestoreComplete = false
        }
        if (nowMs > 0L) {
            lastInterPourWriteSentAtMs = nowMs
        }
        return true
    }

    /** Applies the terminal transport result for an in-flight inter-pour `0x11 brewWait` write. */
    fun markInterPourPreheatResult(
        runIndex: Int,
        targetC: Int,
        succeeded: Boolean,
        unknown: Boolean,
        nowMs: Long = 0L,
    ) {
        if (interPourPreheatRunIndex != runIndex || interPourPreheatTargetC != targetC) return
        if (interPourPreheatState != InterPourPreheatState.REQUESTING) return
        when {
            succeeded -> {
                interPourPreheatState = InterPourPreheatState.ACTIVE
                interPourFailureCount = 0
                interPourRetryNotBeforeMs = Long.MIN_VALUE
                activeBrewWaitTargetC = if (targetC == 0) null else targetC
                val nextTargetC = runs.getOrNull(runIndex)?.desiredTemperatureC
                if (targetC == 0 || targetC == nextTargetC) {
                    if (lastInterPourWriteSentAtMs >= nextRunAtMs - ThermalCommandGovernor.PRE_POUR_RESTORE_WINDOW_MS) {
                        prePourRestoreComplete = true
                    }
                } else {
                    prePourRestoreComplete = false
                }
            }
            unknown -> {
                interPourPreheatState = InterPourPreheatState.UNKNOWN
                interPourRetryNotBeforeMs = Long.MIN_VALUE
                if (phase == Phase.RESTING) {
                    waitingTemperatureC = null
                    phase = Phase.OUTCOME_UNKNOWN
                    terminalReason = REASON_INTER_POUR_PREHEAT_UNKNOWN
                }
            }
            else -> {
                interPourFailureCount += 1
                if (interPourFailureCount > MAX_INTER_POUR_RETRIES) {
                    interPourPreheatState = InterPourPreheatState.FAILED
                    interPourRetryNotBeforeMs = Long.MIN_VALUE
                } else {
                    val failedAtMs = when {
                        nowMs > 0L -> nowMs
                        lastInterPourWriteSentAtMs != Long.MIN_VALUE -> lastInterPourWriteSentAtMs
                        else -> 0L
                    }
                    interPourRetryNotBeforeMs = failedAtMs + INTER_POUR_RETRY_COOLDOWN_MS
                    interPourPreheatState = if (activeBrewWaitTargetC != null) {
                        InterPourPreheatState.ACTIVE
                    } else {
                        InterPourPreheatState.NONE
                    }
                }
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
        activeBrewWaitTargetC = null
        interPourPreheatRunIndex = -1
        lastInterPourWriteSentAtMs = Long.MIN_VALUE
        prePourRestoreComplete = false
        interPourFailureCount = 0
        interPourRetryNotBeforeMs = Long.MIN_VALUE
    }

    /**
     * Called when the underlying single-curve engine transitions while [Phase.POURING] or [Phase.STOPPING].
     * Inter-pour temperature targets are never written to the machine's global boiler setpoint (`0x04`);
     * Studio Mode handles reheating via temporary `0x11 brewWait` during [Phase.RESTING].
     */
    fun onUnderlyingState(
        underlying: ExtractionState,
        nowMs: Long,
        startRejectedBeforeTransport: Boolean = false,
        canRetryInRest: Boolean = false,
    ) {
        when (phase) {
            Phase.POURING -> when (underlying) {
                ExtractionState.RUNNING -> {
                    pendingRestRollback = null
                    return
                }
                ExtractionState.OUTCOME_UNKNOWN -> {
                    pendingRestRollback = null
                    phase = Phase.OUTCOME_UNKNOWN
                    terminalReason = REASON_SUB_RUN_UNKNOWN
                    return
                }
                ExtractionState.IDLE -> {
                    // Underlying IDLE during POURING means preflight tare or start failed/aborted
                    // before brewing began — never treat an aborted start as a completed pour!
                    val rollback = pendingRestRollback
                    pendingRestRollback = null
                    waitingTemperatureC = null
                    if (currentRunIndex == 0 && lastExtractionFrameAtMs == 0L) {
                        phase = Phase.ABORTED_IDLE
                        terminalReason = null
                    } else if (startRejectedBeforeTransport &&
                        canRetryInRest &&
                        rollback != null &&
                        !currentRunObservedBrewingFrame
                    ) {
                        if (nowMs - rollback.previousNextRunAtMs > REST_WAIT_TIMEOUT_MS) {
                            activeBrewWaitTargetC = rollback.previousActiveBrewWaitTargetC
                            completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                            currentSubCurveWaterTenthsMl = 0
                            phase = Phase.ENDED_OBSERVED
                            terminalReason = REASON_INTER_POUR_TEMP_TIMEOUT
                        } else {
                            restoreFromRollback(rollback)
                            waitingTemperatureC = runs.getOrNull(currentRunIndex + 1)?.desiredTemperatureC
                            phase = Phase.RESTING
                        }
                    } else {
                        if (rollback != null && rollback.previousActiveBrewWaitTargetC != null) {
                            activeBrewWaitTargetC = rollback.previousActiveBrewWaitTargetC
                        }
                        completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                        currentSubCurveWaterTenthsMl = 0
                        phase = Phase.ENDED_OBSERVED
                        terminalReason = REASON_NEXT_RUN_NOT_STARTED
                    }
                    return
                }
                ExtractionState.ENDED_OBSERVED -> {
                    pendingRestRollback = null
                    completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                    currentSubCurveWaterTenthsMl = 0
                    if (currentRunIndex >= runs.lastIndex) {
                        phase = Phase.ENDED_OBSERVED
                        terminalReason = REASON_COMPLETED
                        return
                    }
                    val finishedRun = runs[currentRunIndex]
                    val cyclePeriod = finishedRun.cyclePeriodSeconds
                    nextRunAtMs = if (cyclePeriod != null) {
                        val settleFloor = nowMs + CurveSequenceDocument.MIN_SETTLE_SECONDS * 1000L
                        val cycleTarget = currentPourStartedAtMs + cyclePeriod * 1000L
                        maxOf(settleFloor, cycleTarget)
                    } else {
                        nowMs + finishedRun.minRestAfterSeconds * 1000L
                    }
                    phase = Phase.RESTING
                    waitingTemperatureC = null
                    clearInterPourPreheat()
                    return
                }
                else -> return
            }
            Phase.STOPPING -> when (underlying) {
                ExtractionState.ENDED_OBSERVED, ExtractionState.IDLE -> {
                    pendingRestRollback = null
                    completedWaterTenthsMl = (completedWaterTenthsMl + currentSubCurveWaterTenthsMl).coerceAtMost(65535)
                    currentSubCurveWaterTenthsMl = 0
                    phase = Phase.ENDED_OBSERVED
                    if (terminalReason == null) terminalReason = StopReason.MANUAL.name
                }
                ExtractionState.OUTCOME_UNKNOWN -> {
                    pendingRestRollback = null
                    phase = Phase.OUTCOME_UNKNOWN
                }
                else -> Unit
            }
            else -> Unit
        }
    }

    private fun restoreFromRollback(rollback: RestRollbackSnapshot) {
        currentRunIndex = rollback.previousRunIndex
        currentPourStartedAtMs = rollback.previousPourStartedAtMs
        while (pourStartElapsedMs.size > rollback.previousPourStartElapsedMsSize) {
            pourStartElapsedMs.removeAt(pourStartElapsedMs.lastIndex)
        }
        nextRunAtMs = rollback.previousNextRunAtMs
        activeBrewWaitTargetC = rollback.previousActiveBrewWaitTargetC
        interPourPreheatState = rollback.previousInterPourPreheatState
        interPourPreheatTargetC = rollback.previousInterPourPreheatTargetC
        interPourPreheatRunIndex = rollback.previousInterPourPreheatRunIndex
        lastInterPourWriteSentAtMs = rollback.previousLastInterPourWriteSentAtMs
        prePourRestoreComplete = rollback.previousPrePourRestoreComplete
        interPourFailureCount = rollback.previousInterPourFailureCount
        interPourRetryNotBeforeMs = rollback.previousInterPourRetryNotBeforeMs
        currentSubCurveWaterTenthsMl = 0
        currentRunObservedBrewingFrame = false
    }

    /**
     * Handles a synchronous pre-transport rejection when attempting to dispatch the next sub-pour
     * from [Phase.RESTING]. Returns `true` if kept in [Phase.RESTING] to wait and retry (bounded
     * by [REST_WAIT_TIMEOUT_MS]), or `false` if the sequence has terminated cleanly.
     */
    fun onSyncDispatchRejected(nowMs: Long, canRetryInRest: Boolean): Boolean {
        if (phase != Phase.RESTING || currentRunIndex + 1 >= runs.size) return false
        if (canRetryInRest && nowMs - nextRunAtMs <= REST_WAIT_TIMEOUT_MS) {
            waitingTemperatureC = runs[currentRunIndex + 1].desiredTemperatureC
            return true
        }
        waitingTemperatureC = null
        phase = Phase.ENDED_OBSERVED
        terminalReason = if (canRetryInRest) {
            REASON_INTER_POUR_TEMP_TIMEOUT
        } else {
            REASON_NEXT_RUN_CONDITIONS_NOT_MET
        }
        return false
    }

    sealed interface RestTickAction {
        data object KeepWaiting : RestTickAction
        data class DispatchNextRun(
            val run: CurveSequenceDocument.PlannedRun,
            val effectiveParameters: StartParameters,
            val allowThermalLeadStart: Boolean = false,
        ) : RestTickAction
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
            terminalReason = REASON_INTER_POUR_DISCONNECTED
            return RestTickAction.AbortFailed(REASON_INTER_POUR_DISCONNECTED)
        }
        if (interPourPreheatState == InterPourPreheatState.UNKNOWN) {
            waitingTemperatureC = null
            phase = Phase.OUTCOME_UNKNOWN
            terminalReason = REASON_INTER_POUR_PREHEAT_UNKNOWN
            return RestTickAction.AbortFailed(REASON_INTER_POUR_PREHEAT_UNKNOWN)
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
                if (nowMs - nextRunAtMs > REST_WAIT_TIMEOUT_MS) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_TEMP_TIMEOUT
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_TEMP_TIMEOUT)
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
            // Wait for pre-pour S+0xF0 restore if boost or 0%-PWM brake is still armed.
            if (!isIntentionalCooling &&
                activeBrewWaitTargetC != null &&
                activeBrewWaitTargetC != nextRun.desiredTemperatureC
            ) {
                if (interPourPreheatState == InterPourPreheatState.FAILED) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_PREHEAT_NOT_SENT
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_PREHEAT_NOT_SENT)
                }
                if (nowMs - nextRunAtMs > REST_WAIT_TIMEOUT_MS) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_TEMP_TIMEOUT
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_TEMP_TIMEOUT)
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
            if (correctedHundredthsC == null) {
                if (nowMs - nextRunAtMs > REST_WAIT_TIMEOUT_MS) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_TEMP_TIMEOUT
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_TEMP_TIMEOUT)
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
            val atSteadyTarget = BrewPreparation.isAtTarget(correctedHundredthsC, nextRun.desiredTemperatureC)
            val allowLead = !isIntentionalCooling &&
                interPourPreheatState != InterPourPreheatState.FAILED &&
                isObserverAligned(correctedHundredthsC)
            val atLeadTarget = allowLead && isWithinLeadStartWindow(correctedHundredthsC, nextRun.desiredTemperatureC)
            if (!atSteadyTarget && !atLeadTarget) {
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
                    terminalReason = REASON_INTER_POUR_HEATING_OFF
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_HEATING_OFF)
                }
                if (firmwareInteger == 0x114 && nextRun.desiredTemperatureC > 96) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_FW114_CAP
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_FW114_CAP)
                }
                if (interPourPreheatState == InterPourPreheatState.FAILED) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_PREHEAT_NOT_SENT
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_PREHEAT_NOT_SENT)
                }
                if (nowMs - nextRunAtMs > REST_WAIT_TIMEOUT_MS) {
                    waitingTemperatureC = null
                    phase = Phase.ENDED_OBSERVED
                    terminalReason = REASON_INTER_POUR_TEMP_TIMEOUT
                    return RestTickAction.AbortFailed(REASON_INTER_POUR_TEMP_TIMEOUT)
                }
                waitingTemperatureC = nextRun.desiredTemperatureC
                return RestTickAction.KeepWaiting
            }
            waitingTemperatureC = null
            return RestTickAction.DispatchNextRun(nextRun, nextRun.parameters, allowThermalLeadStart = allowLead)
        }

        waitingTemperatureC = null
        return RestTickAction.DispatchNextRun(nextRun, nextRun.parameters)
    }

    fun markNextRunDispatched(runIndex: Int, nowMs: Long) {
        pendingRestRollback = if (phase == Phase.RESTING && runIndex >= 1) {
            RestRollbackSnapshot(
                previousRunIndex = currentRunIndex,
                previousPourStartedAtMs = currentPourStartedAtMs,
                previousPourStartElapsedMsSize = pourStartElapsedMs.size,
                previousNextRunAtMs = nextRunAtMs,
                previousActiveBrewWaitTargetC = activeBrewWaitTargetC,
                previousInterPourPreheatState = interPourPreheatState,
                previousInterPourPreheatTargetC = interPourPreheatTargetC,
                previousInterPourPreheatRunIndex = interPourPreheatRunIndex,
                previousLastInterPourWriteSentAtMs = lastInterPourWriteSentAtMs,
                previousPrePourRestoreComplete = prePourRestoreComplete,
                previousInterPourFailureCount = interPourFailureCount,
                previousInterPourRetryNotBeforeMs = interPourRetryNotBeforeMs,
            )
        } else {
            null
        }
        currentRunIndex = runIndex
        currentPourStartedAtMs = nowMs
        currentSubCurveWaterTenthsMl = 0
        currentRunObservedBrewingFrame = false
        waitingTemperatureC = null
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
        pendingRestRollback = null
        terminalReason = reason
        phase = if (unknown) Phase.OUTCOME_UNKNOWN else Phase.ENDED_OBSERVED
    }

    /**
     * Requests stopping the entire sequence.
     * Returns `true` if the underlying machine is currently pouring and must receive a `stop` command;
     * returns `false` if the machine is already idle in [Phase.RESTING] (stopped immediately!).
     */
    fun requestStop(reason: String = StopReason.MANUAL.name): Boolean {
        pendingRestRollback = null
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

    companion object {
        /** Direct steady-ish start margin below target (1.5 °C) during rhythmic auto-pour. */
        internal const val LEAD_START_DIRECT_FLOOR_HUNDREDTHS = 150
        /** Lead-compensated floor below target (2.0 °C) when Kalman zero-heat peak forecast reaches target - 0.5 °C. */
        internal const val LEAD_START_FLOOR_DELTA_HUNDREDTHS = 200
        /** Modest overshoot headroom (+1.5 °C) so +20% heater variance never triggers a 30 s cooling stall. */
        internal const val LEAD_START_OVERSHOOT_CEIL_HUNDREDTHS = 150
        /** Minimum predicted zero-heat coast-up peak relative to target (-0.5 °C) for lead-compensated dispatch. */
        internal const val LEAD_PEAK_MARGIN_HUNDREDTHS = 50
        /** Cooldown before retrying a definite unsent transient 0x11 brewWait failure. */
        internal const val INTER_POUR_RETRY_COOLDOWN_MS = 2_000L
        /** Maximum number of retries after an initial definite unsent 0x11 failure. */
        internal const val MAX_INTER_POUR_RETRIES = 2
        /** Hard ceiling for inter-pour temperature/dispatch waiting past nextRunAtMs. */
        internal const val REST_WAIT_TIMEOUT_MS = 90_000L

        internal const val REASON_COMPLETED = "编排完成"
        internal const val REASON_NEXT_RUN_NOT_STARTED = "后续段未启动"
        internal const val REASON_NEXT_RUN_CONDITIONS_NOT_MET = "后续段未达到启动条件"
        internal const val REASON_NEXT_RUN_UNKNOWN = "后续段启动结果未知"
        internal const val REASON_SUB_RUN_UNKNOWN = "子段状态未知"
        internal const val REASON_INTER_POUR_DISCONNECTED = "段间连接中断"
        internal const val REASON_CONNECTION_UNAVAILABLE = "连接不可用"
        internal const val REASON_DEVICE_STATE_CHANGED = "段间设备状态变化"
        internal const val REASON_INTER_POUR_PREHEAT_UNKNOWN = "段间预热结果未知"
        internal const val REASON_INTER_POUR_PREHEAT_NOT_SENT = "段间预热未发送"
        internal const val REASON_INTER_POUR_TEMP_TIMEOUT = "段间等待温度超时"
        internal const val REASON_INTER_POUR_HEATING_OFF = "段间锅炉未开启加热"
        internal const val REASON_INTER_POUR_FW114_CAP = "当前固件段间预热上限 96°C"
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
