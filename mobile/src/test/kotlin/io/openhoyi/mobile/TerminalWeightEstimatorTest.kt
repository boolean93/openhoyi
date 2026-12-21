package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleObservationDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalWeightEstimatorTest {
    private fun samplesOf(vararg weights: Int, stepMs: Long = 200L, startMs: Long = 10_000L): List<ScaleBusinessReading.WeightSample> =
        weights.mapIndexed { idx, w -> ScaleBusinessReading.WeightSample(startMs + idx * stepMs, w) }

    private fun observation(atMs: Long, weight: Int) = ScaleObservation(
        hundredthsGram = weight,
        receivedAtMs = atMs,
        capabilities = ScaleObservationDecoder.bookooCapabilities,
        evidence = ScaleEvidence.VERIFIED_TRANSPORT,
        raw = ByteFrame(byteArrayOf()),
    )

    @Test fun diagnosticTraceWithHandPressSpikeAndEarlyCupLiftResolvesPreSpikeStableWeight() {
        // Real seq 25613~25 diagnostic trace: 36.00 -> ... -> 37.90 -> 37.90 -> 41.0 -> 47.0 -> 23.7 -> 14.3 -> 0.70 -> -31.0 -> -37.20 g
        val fullTrace = samplesOf(3600, 3680, 3750, 3790, 3790, 4100, 4700, 2370, 1430, 70, -3100, -3720)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(fullTrace))

        // Truncated right when ENDED_OBSERVED arrived mid-lift at 0.70 g.
        val truncatedAt70 = samplesOf(3600, 3680, 3750, 3790, 3790, 4100, 4700, 2370, 1430, 70)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(truncatedAt70))

        // Truncated earlier mid-lift at 23.70 g.
        val truncatedAt2370 = samplesOf(3600, 3680, 3750, 3790, 3790, 4100, 4700, 2370)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(truncatedAt2370))

        // Brief 2-frame flat crest on the hand-press spike still resolves to 37.90 g.
        val flatCrestSpike = samplesOf(3750, 3790, 3790, 4100, 4700, 4700, 2370, 70, -3720)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(flatCrestSpike))
    }

    @Test fun normalDripOutWithoutCupLiftRetainsFinalStableReading() {
        val dripStable = samplesOf(3600, 3720, 3780, 3820, 3820)
        assertEquals(3820, ScaleBusinessReading.stableTerminalWeight(dripStable))

        val dripThreeGrams = samplesOf(3560, 3630, 3710, 3790, 3850, 3860)
        assertEquals(3860, ScaleBusinessReading.stableTerminalWeight(dripThreeGrams))

        val minorJitter = samplesOf(3780, 3810, 3830, 3820, 3810, 3820)
        assertEquals(3820, ScaleBusinessReading.stableTerminalWeight(minorJitter))
    }

    @Test fun directCupLiftWithoutHandPressSpikeResolvesPreLiftPlateau() {
        val directLift = samplesOf(3790, 3790, 2000, 100, -3500)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(directLift))

        val directLiftTruncated = samplesOf(3790, 3790, 2000, 100)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(directLiftTruncated))
    }

    @Test fun monotonicDripCutShortByRapidLiftPreservesLatestDripWeight() {
        // Still dripping slowly when cup is lifted directly (no hand-press spike).
        val dripThenLift = samplesOf(3600, 3650, 3710, 3760, 3800, 2100, 200, -3400)
        assertEquals(3800, ScaleBusinessReading.stableTerminalWeight(dripThenLift))

        // Still dripping slowly, then hand-press spike, then lift.
        val dripThenSpikeLift = samplesOf(3600, 3650, 3710, 3760, 4200, 4800, 2100, 200)
        assertEquals(3760, ScaleBusinessReading.stableTerminalWeight(dripThenSpikeLift))
    }

    @Test fun midShotBumpAndCupReplacedDoNotFalseTrigger() {
        val midShotBumpThenSettle = samplesOf(2000, 5000, 2100, 3600, 3750, 3820, 3820)
        assertEquals(3820, ScaleBusinessReading.stableTerminalWeight(midShotBumpThenSettle))

        val liftThenReplace = samplesOf(3790, 4500, 100, -3500, 100, 3790, 3790)
        assertEquals(3790, ScaleBusinessReading.stableTerminalWeight(liftThenReplace))
    }

    @Test fun edgeCasesEmptySingleNegativeZeroAndDisconnectedTracker() {
        assertNull(ScaleBusinessReading.stableTerminalWeight(emptyList()))
        assertEquals(3560, ScaleBusinessReading.stableTerminalWeight(samplesOf(3560)))
        assertEquals(0, ScaleBusinessReading.stableTerminalWeight(samplesOf(0, 0)))
        // Legitimate negative scale offset without a cup-lift drop is preserved.
        assertEquals(-100, ScaleBusinessReading.stableTerminalWeight(samplesOf(-500, -300, -100, -100)))

        val tracker = ScaleBusinessReading.TerminalWeightTracker()
        val trace = listOf(3600, 3790, 3790, 4100, 4700, 2370, 1430)
        trace.forEachIndexed { idx, w -> tracker.record(observation(10_000L + idx * 200L, w)) }
        // Disconnected/stale live observation returns null instead of inventing a weight.
        assertNull(tracker.resolve(null))
        // Live observation arriving at 0.70 g mid-lift resolves cleanly to 37.90 g.
        assertEquals(3790, tracker.resolve(observation(10_000L + trace.size * 200L, 70)))

        // Reset clears previous shot state so next shot's single frame resolves to its own reading.
        tracker.reset()
        assertEquals(3560, tracker.resolve(observation(30_000L, 3560)))
    }
}
