package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.ManualLeverOpening
import io.openhoyi.session.PassiveShotDetector.Companion.MIN_MANUAL_CUP_SECONDS

/** In-memory projection of observed notifications; timestamps are monotonic milliseconds. */
data class ShotPoint(
    val elapsedMs: Long,
    val pressureTenthsBar: Int,
    val machineFlowTenthsMlPerSecond: Int,
    val waterTenthsMl: Int,
    val temperatureHundredthsC: Int,
    val weightHundredthsGram: Int?,
    val scaleFlowHundredths: Int? = null,
    /** Null is legacy/unknown evidence; false is an observed non-brewing machine phase. */
    val brewing: Boolean? = null,
    /** Original phase bits; null for legacy records, never inferred from brewing. */
    val statusBits: Int? = null,
    /** Current-shot delta with explicit confirmed/estimated provenance; old samples remain null. */
    val beverageHundredthsGram: Int? = null,
    val beverageSource: BeverageWeightSource? = null,
    val beverageSegmentId: Int? = null,
    /** Proven 0x83 brew temperature compensation (tenths of °C) for this shot; null for legacy or unknown 0x83. */
    val brewCompensationTenthsC: Int? = null,
    /** Left-lever manual opening percentage (0..100); strictly null for auto and right-lever auto shots. */
    val leverOpeningPercent: Int? = null,
) {
    /** The 0x80 brew-wait bit marks a pump pause; the pressure field still reports a measurement. */
    internal val chartPressureBar: Float?
        get() = if (brewing == false && statusBits?.and(0x20) != 0x20) null else pressureTenthsBar / 10f

    /** Machine physical flowmeter reading (0.1 mL/s); blank during explicit non-brewing pauses, 0 during sequence drawdown. */
    internal val chartWaterFlowMlPerSecond: Float?
        get() = if (brewing == false) null else (machineFlowTenthsMlPerSecond / 10f).coerceAtLeast(0f)

    /** Left-lever manual opening (0..100%); blank during explicit non-brewing phases or outside manual lever mode. */
    internal val chartLeverOpeningPercent: Float?
        get() = if (brewing == false) null else leverOpeningPercent?.takeIf { it in 0..100 }?.toFloat()

    /** Measured brew temperature adjusted by recorded compensation; legacy/unknown keeps raw. */
    internal val displayTemperatureHundredthsC: Int
        get() = io.openhoyi.session.BrewTemperaturePolicy.correctedTemperatureOrRaw(
            temperatureHundredthsC,
            brewCompensationTenthsC,
        )

    internal val displayTemperatureC: Float
        get() = displayTemperatureHundredthsC / 100f
}

/** Same-cup timing snapshot; interrupted=true freezes the timer even when seconds is null. */
data class ShotTimingEvidence(
    val shotId: String,
    val seconds: Int?,
    val sampleCoverageMs: Long?,
    val interrupted: Boolean,
) {
    init {
        require(shotId.isNotBlank())
        require(seconds == null || seconds in 0..65535)
        require(sampleCoverageMs == null || sampleCoverageMs > 0)
    }
}

class ShotSeries {
    /** Display identity outlives active recording, so a finished graph keeps its scales. */
    var traceIdentity: String? = null
        private set
    var curveId: String? = null
        private set
    var slot: Int? = null
        private set
    var brewCompensationTenthsC: Int? = null
        private set
    var observedMachineElapsedSeconds: Int? = null
        private set
    // Presentation only: a later idle can reconcile machine safety, but it
    // cannot recover the duration of a cup that was interrupted.
    private var elapsedPassive = false
    val isPassive: Boolean get() = elapsedPassive
    private var elapsedInterrupted = false
    private var elapsedCompleted = false
    // Null until a passive observation qualifies and is rebound to its history id.
    private var committedPassiveSeconds: Int? = null
    private var firstBrewingElapsedMs: Long? = null
    val hasObservedExtractionFlow: Boolean get() = id != null && firstBrewingElapsedMs != null
    private var lastBrewingElapsedMs: Long? = null
    val observedSampleCoverageMs: Long? get() = sampleCoverage(firstBrewingElapsedMs, lastBrewingElapsedMs)
    private var id: String? = null
    internal val activeShotId: String? get() = id
    private var startedAtMs = 0L
    private var minimumGapMs = 0L
    private var lastCheckpointAtMs: Long? = null
    private var beverageEstimator = BeverageWeightEstimator()
    private val recorded = mutableListOf<ShotPoint>()
    val points: List<ShotPoint> get() = recorded.toList()

    fun begin(
        shotId: String,
        atElapsedMs: Long,
        curveId: String? = null,
        passive: Boolean = false,
        slot: Int? = null,
        brewCompensationTenthsC: Int? = null,
    ) {
        require(shotId.isNotBlank())
        require(curveId == null || curveId.isNotBlank())
        id = shotId
        traceIdentity = shotId
        this.curveId = curveId
        this.slot = slot
        this.brewCompensationTenthsC = brewCompensationTenthsC
        startedAtMs = atElapsedMs
        minimumGapMs = 0
        lastCheckpointAtMs = null
        recorded.clear()
        beverageEstimator = BeverageWeightEstimator()
        observedMachineElapsedSeconds = null
        elapsedPassive = passive || (curveId != null && ShotHistory.isPassiveCurveId(curveId))
        elapsedInterrupted = false
        elapsedCompleted = false
        committedPassiveSeconds = null
        firstBrewingElapsedMs = null
        lastBrewingElapsedMs = null
    }

    /**
     * Replaces the display identity, keeping the observed points, curve id and start time.
     * Used when a passive series starts under a provisional id and is later persisted as a
     * history entry without restarting the realtime chart.
     */
    fun rebind(shotId: String) {
        require(shotId.isNotBlank())
        if (id == null) return
        id = shotId
        traceIdentity = shotId
        if (elapsedPassive) committedPassiveSeconds = observedMachineElapsedSeconds
    }

    /** Reclassifies an active pre-commit series when runtime telemetry conflicts with or downgrades the lever recipe. */
    fun updateCurveId(curveId: String, slot: Int? = this.slot) {
        require(curveId.isNotBlank())
        if (id == null) return
        this.curveId = curveId
        this.slot = slot
    }

    /** The first observed point and then at most one snapshot per five seconds. */
    fun checkpoint(atElapsedMs: Long, force: Boolean = false): Pair<String, List<ShotPoint>>? {
        val shotId = id ?: return null
        if (recorded.isEmpty()) return null
        if (!force && lastCheckpointAtMs?.let { atElapsedMs - it < 5_000 } == true) return null
        lastCheckpointAtMs = atElapsedMs
        return shotId to recorded.toList()
    }

    fun machine(frame: ExtractionTelemetry, atElapsedMs: Long, weightHundredthsGram: Int?,
        weightAtElapsedMs: Long?, scaleFlowHundredths: Int? = null, beverageHundredthsGram: Int? = null, beverageEpoch: Long? = null) {
        if (id == null || atElapsedMs < startedAtMs) return
        val elapsed = atElapsedMs - startedAtMs
        val last = recorded.lastOrNull()
        if (last != null && elapsed <= last.elapsedMs) return
        if (frame.valveOpen && !frame.brewWait) {
            if (firstBrewingElapsedMs == null) firstBrewingElapsedMs = elapsed
            lastBrewingElapsedMs = elapsed
        }
        if (!elapsedInterrupted && frame.valveOpen && !frame.brewWait && frame.elapsedSeconds in 0..65535) {
            observedMachineElapsedSeconds = frame.elapsedSeconds
            if (committedPassiveSeconds != null && frame.elapsedSeconds >= MIN_MANUAL_CUP_SECONDS) {
                committedPassiveSeconds = frame.elapsedSeconds
            }
        }
        val freshWeight = weightHundredthsGram?.takeIf {
            weightAtElapsedMs != null && weightAtElapsedMs <= atElapsedMs && atElapsedMs - weightAtElapsedMs <= 1500
        }
        val beverage = beverageEpoch?.let { beverageEstimator.observe(elapsed, freshWeight, it, beverageHundredthsGram) }
        val leverOpening = if (elapsedPassive) ManualLeverOpening.extractPercent(frame) else null
        val point = ShotPoint(elapsed, frame.pressureTenthsBar, frame.flowTenthsMlPerSecond,
            frame.totalWaterTenthsMl, frame.brewTemperatureHundredthsC, freshWeight,
            scaleFlowHundredths.takeIf { freshWeight != null }, frame.valveOpen && !frame.brewWait, frame.statusBits,
            beverage?.hundredthsGram, beverage?.source, beverage?.segmentId, brewCompensationTenthsC, leverOpening)
        if (last != null && elapsed - last.elapsedMs < minimumGapMs) {
            recorded[recorded.lastIndex] = point
            return
        }
        if (recorded.size >= MAX_POINTS) {
            val reduced = recorded.filterIndexed { index, _ -> index % 2 == 0 }
            recorded.clear()
            recorded.addAll(reduced)
            minimumGapMs = if (minimumGapMs == 0L) 100 else minimumGapMs * 2
        }
        recorded.add(point)
    }

    internal fun interruptElapsed(endAlreadyObserved: Boolean = false) {
        if (id != null && !endAlreadyObserved) elapsedInterrupted = true
    }

    internal fun observeAppTimingUncertainty(appOutcomeWasUnknown: Boolean) {
        if (!elapsedPassive && appOutcomeWasUnknown) interruptElapsed()
    }

    internal fun timingEvidence(appOutcomeWasUnknown: Boolean): ShotTimingEvidence? {
        observeAppTimingUncertainty(appOutcomeWasUnknown)
        val shotId = id ?: return null
        val latestSeconds = observedMachineElapsedSeconds
        val qualifiedSeconds = committedPassiveSeconds?.takeIf { it >= MIN_MANUAL_CUP_SECONDS }
        if (qualifiedSeconds != null && latestSeconds != null && latestSeconds < MIN_MANUAL_CUP_SECONDS) {
            // The reset did not erase the observed cup, but its final machine duration is unknown.
            return ShotTimingEvidence(shotId, qualifiedSeconds, observedSampleCoverageMs, interrupted = true)
        }
        return ShotTimingEvidence(shotId, latestSeconds, observedSampleCoverageMs, elapsedInterrupted)
    }

    internal fun displayElapsedSeconds(
        latest: HoyiMessage?, coffeeState: DeviceState, coffeeAt: Long?, now: Long,
        state: ExtractionState, preparingNextShot: Boolean, appOutcomeWasUnknown: Boolean = false,
    ): Int? {
        if (preparingNextShot || elapsedInterrupted || state == ExtractionState.OUTCOME_UNKNOWN ||
            (id != null && !elapsedPassive && appOutcomeWasUnknown)) return null
        if (latest is ExtractionTelemetry && latest.brewWait) return null
        if (id != null) {
            // Closing and idle telemetry during confirmation do not replace the last valve-open time.
            val fresh = LiveTelemetry.machine(latest, coffeeState, coffeeAt, now)
            if (fresh !is ExtractionTelemetry && fresh !is IdleTelemetry) return null
        } else {
            // An open frame may be the first frame of a new manual shot. Do not
            // show the last cup while the detector is waiting for the second frame.
            if (!elapsedCompleted || state == ExtractionState.STARTING ||
                state == ExtractionState.RUNNING || state == ExtractionState.STOP_REQUESTED ||
                latest is ExtractionTelemetry && latest.valveOpen) return null
        }
        return observedMachineElapsedSeconds
    }

    fun finish(observedEnd: Boolean = false, appOutcomeWasUnknown: Boolean = false): Pair<String, List<ShotPoint>>? {
        val shotId = id ?: return null
        val result = shotId to recorded.toList()
        elapsedCompleted = observedEnd && !elapsedInterrupted && (elapsedPassive || !appOutcomeWasUnknown)
        id = null
        return result
    }

    companion object { const val MAX_POINTS = 2_000 }
}

/** Aligned display-only pressure values. Null marks a plot gap, not a deleted sample. */
internal object RealtimeShotProjection {
    fun values(points: List<ShotPoint>): List<Float?> = points.map { it.chartPressureBar }
}

/** Observed interval only: never infer missing head/tail or sum contiguous fragments. */
internal fun observedSampleCoverage(points: List<ShotPoint>): Long? {
    val valid = points.filter { it.elapsedMs >= 0 && it.brewing == true }
    return sampleCoverage(valid.minOfOrNull { it.elapsedMs }, valid.maxOfOrNull { it.elapsedMs })
}
private fun sampleCoverage(first: Long?, last: Long?): Long? =
    if (first != null && last != null && last > first) last - first else null
