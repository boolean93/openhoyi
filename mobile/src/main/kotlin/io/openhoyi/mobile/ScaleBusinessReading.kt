package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.DeviceState

/** Readings for history and samples are observations, never control permits or curve estimates. */
internal object ScaleBusinessReading {
    /** Minimum drop from peak to final reading (5.00 g) to classify as an early cup lift. */
    private const val LIFT_DROP_MIN = 500
    /** If weight recovers more than 2.00 g above the trough after a drop, the cup is back on scale. */
    private const val RECOVERY_TOLERANCE = 200
    /** Single-step upward jump (1.50 g) marking a hand-press impulse right before lifting the cup. */
    private const val SPIKE_STEP_MIN = 150
    /** Minimum upward rate (4.00 g/s) when inter-sample intervals exceed [FAST_STEP_MAX_MS]. */
    private const val SPIKE_RATE_MIN_PER_SEC = 400L
    /** Continuation threshold (0.80 g) to walk back through an already-confirmed hand-press ramp. */
    private const val SPIKE_RAMP_MIN = 80
    private const val SPIKE_RAMP_RATE_MIN_PER_SEC = 250L
    private const val FAST_STEP_MAX_MS = 500L
    private const val MAX_SPIKE_WINDOW_MS = 1_500L
    private const val MAX_SPIKE_STEPS = 8
    private const val MAX_CREST_STEPS = 1
    private const val CREST_TOLERANCE = 50

    data class WeightSample(val atMs: Long, val weightHundredthsGram: Int)

    fun live(observation: ScaleObservation?, state: DeviceState, now: Long): ScaleObservation? =
        LiveTelemetry.scale(observation, state, now)

    fun terminalWeight(observation: ScaleObservation?, state: DeviceState, now: Long): Int? =
        live(observation, state, now)?.hundredthsGram

    fun terminalWeight(
        observation: ScaleObservation?,
        state: DeviceState,
        now: Long,
        tracker: TerminalWeightTracker,
    ): Int? = tracker.resolve(live(observation, state, now))

    /**
     * Resolves the final cup weight from a chronological tail sequence of fresh scale samples.
     *
     * - When the cup stays on the scale (steady or normal post-stop drip), returns the final reading.
     * - When the user lifts the cup before the machine emits its idle end frame (sharp unrecovered
     *   drop >= 5.00 g), returns the stable weight right before the lift, stripping any brief
     *   downward hand-press spike that immediately preceded the lift.
     */
    fun stableTerminalWeight(samples: List<WeightSample>): Int? {
        if (samples.isEmpty()) return null
        if (samples.size == 1) return samples[0].weightHundredthsGram
        val last = samples.last().weightHundredthsGram

        // Phase 1: Walk backwards from the end to locate the peak of the final unrecovered drop.
        var minAfter = last
        var bestIdx = samples.lastIndex
        var bestWeight = last
        var valleySinceBest = last
        for (i in samples.lastIndex - 1 downTo 0) {
            val w = samples[i].weightHundredthsGram
            val recoveredAfterI = last - minAfter > RECOVERY_TOLERANCE
            if (!recoveredAfterI && w > bestWeight) {
                bestWeight = w
                bestIdx = i
                valleySinceBest = w
            } else if (w < valleySinceBest) {
                valleySinceBest = w
            }
            if (bestWeight - last >= LIFT_DROP_MIN && bestWeight - valleySinceBest >= LIFT_DROP_MIN) {
                // We already climbed past a full >= 5 g drop peak and descended into a prior valley.
                break
            }
            if (w < minAfter) minAfter = w
        }

        // No unrecovered cup lift detected; keep the final reading verbatim.
        if (bestIdx == samples.lastIndex || bestWeight - last < LIFT_DROP_MIN) {
            return last
        }

        // Phase 2: Strip any brief hand-press upward spike immediately preceding the lift peak.
        val peakTime = samples[bestIdx].atMs
        var inSpike = false
        var spikeOrigin = bestIdx
        var cursor = bestIdx
        while (cursor > 0 &&
            bestIdx - cursor < MAX_SPIKE_STEPS &&
            peakTime - samples[cursor - 1].atMs <= MAX_SPIKE_WINDOW_MS
        ) {
            val step = samples[cursor].weightHundredthsGram - samples[cursor - 1].weightHundredthsGram
            val dtMs = (samples[cursor].atMs - samples[cursor - 1].atMs).coerceAtLeast(1L)
            val isSteepImpulse = step >= SPIKE_STEP_MIN &&
                (dtMs <= FAST_STEP_MAX_MS || step * 1000L / dtMs >= SPIKE_RATE_MIN_PER_SEC)
            val isRampContinuation = inSpike && step >= SPIKE_RAMP_MIN &&
                (dtMs <= FAST_STEP_MAX_MS || step * 1000L / dtMs >= SPIKE_RAMP_RATE_MIN_PER_SEC)
            val isFlatCrest = !inSpike &&
                bestIdx - cursor < MAX_CREST_STEPS &&
                step in -CREST_TOLERANCE..CREST_TOLERANCE &&
                samples[bestIdx].weightHundredthsGram - samples[cursor - 1].weightHundredthsGram <= CREST_TOLERANCE
            when {
                isSteepImpulse || isRampContinuation -> {
                    inSpike = true
                    spikeOrigin = cursor - 1
                    cursor--
                }
                isFlatCrest -> {
                    cursor--
                }
                else -> break
            }
        }
        val resolvedIdx = if (inSpike) spikeOrigin else bestIdx
        return samples[resolvedIdx].weightHundredthsGram
    }

    /** Bounded rolling buffer of fresh scale samples during an active shot's brewing/stopping phase. */
    internal class TerminalWeightTracker(
        private val windowMs: Long = 12_000L,
        private val maxSamples: Int = 200,
    ) {
        private val samples = ArrayDeque<WeightSample>()

        fun reset() {
            samples.clear()
        }

        fun record(observation: ScaleObservation) {
            record(observation.receivedAtMs, observation.hundredthsGram)
        }

        fun record(atMs: Long, weightHundredthsGram: Int) {
            val last = samples.lastOrNull()
            if (last != null) {
                if (atMs < last.atMs) return
                if (atMs == last.atMs && weightHundredthsGram == last.weightHundredthsGram) return
            }
            samples.addLast(WeightSample(atMs, weightHundredthsGram))
            prune(atMs)
        }

        /**
         * Resolves the terminal weight when the shot ends. If the scale is currently disconnected,
         * stale, or invalid ([live] is null), returns null rather than fabricating a stale value.
         */
        fun resolve(live: ScaleObservation?): Int? {
            if (live == null) return null
            record(live)
            return stableTerminalWeight(samples.toList())
        }

        private fun prune(latestAtMs: Long) {
            val cutoff = latestAtMs - windowMs
            while (samples.size > 1 && samples.first().atMs < cutoff) {
                samples.removeFirst()
            }
            while (samples.size > maxSamples) {
                samples.removeFirst()
            }
        }
    }

    fun recordMachine(series: ShotSeries, frame: ExtractionTelemetry, atMs: Long,
        observation: ScaleObservation?, state: DeviceState, beverageHundredthsGram: Int? = null, beverageEpoch: Long? = null) {
        val live = live(observation, state, atMs)
        series.machine(frame, atMs, live?.hundredthsGram, live?.receivedAtMs,
            live?.deviceFlowHundredths?.takeIf { live.capabilities.deviceFlow }, beverageHundredthsGram, beverageEpoch)
    }
}
