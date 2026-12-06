package io.openhoyi.session

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import org.junit.Assert.*
import org.junit.Test

class PassiveShotDetectorTest {
    private val raw = ByteFrame(byteArrayOf())
    private val minimumSeconds = PassiveShotDetector.MIN_MANUAL_CUP_SECONDS
    private fun extraction(seconds: Int, water: Int, valve: Boolean = true, brewWait: Boolean = false) =
        ExtractionTelemetry(6, seconds, 70, water, 9300, 20,
            (if (valve) 64 else 0) or (if (brewWait) 32 else 0), 0, raw)
    private val idle = IdleTelemetry(9300, 12000, 0, 8, 0, 0, 42, 0, raw)

    private fun events(detector: PassiveShotDetector, frame: io.openhoyi.protocol.HoyiMessage,
        atMs: Long, appShot: Boolean = false) = detector.observe(frame, atMs, appShot)

    private fun List<PassiveShotDetector.Event>.points() =
        filterIsInstance<PassiveShotDetector.Event.Point>()

    private fun List<PassiveShotDetector.Event>.commits() =
        filterIsInstance<PassiveShotDetector.Event.Committed>()

    @Test fun startsOnlyAfterTwoConsistentValveFramesAndEndsAfterFreshIdle() {
        val detector = PassiveShotDetector()
        assertTrue(events(detector, extraction(0, 1), 1000).isEmpty())
        assertFalse(detector.active)
        assertTrue(events(detector, extraction(1, 4), 1800).single() is PassiveShotDetector.Event.Started)
        assertTrue(detector.active)
        // Every active frame is a realtime point even before the cup is committed.
        val point = events(detector, extraction(2, 6), 2200).single()
        assertTrue(point is PassiveShotDetector.Event.Point)
        assertFalse(detector.isCommitted)
        assertTrue(events(detector, idle, 4900).isEmpty())
        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle, 5101).single())
        assertFalse(detector.active)
    }

    @Test fun ignoresAppShotAndNoiseAndDoesNotInferEndFromSilence() {
        val detector = PassiveShotDetector()
        assertTrue(events(detector, extraction(0, 1), 1000, appShot = true).isEmpty())
        assertTrue(events(detector, extraction(1, 2), 2000, appShot = true).isEmpty())
        assertTrue(events(detector, extraction(0, 1), 3000).isEmpty())
        assertTrue(events(detector, extraction(1, 2), 5000).isEmpty())
        assertTrue(events(detector, extraction(1, 0), 5200).isEmpty())
        assertTrue(events(detector, ExtractionTelemetry(6, 2, 70, 4, 9300, 20,
            64 or 32, 0, raw), 5300).isEmpty())
        assertFalse(detector.active)
        assertTrue(events(detector, idle, 50_000).isEmpty())
    }

    @Test fun lateValveFrameCannotMoveLastActiveTimeBackwardsOrEndEarly() {
        val detector=PassiveShotDetector()
        events(detector, extraction(0,1),1000)
        events(detector, extraction(1,2),1500)
        events(detector, extraction(2,6),4000)
        events(detector, extraction(1,2),1500)
        assertTrue(events(detector, idle,5000).isEmpty())
        assertTrue(detector.active)
        assertTrue(events(detector, idle,6800).isEmpty())
        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle,6801).single())
    }

    @Test fun outOfOrderCandidateAndDuplicatePointDoNotReplaceFreshEvidence() {
        val detector=PassiveShotDetector()
        assertTrue(events(detector, extraction(0,1),2000).isEmpty())
        assertTrue(events(detector, extraction(2,4),1000).isEmpty())
        assertTrue(events(detector, extraction(1,2),2500).single() is PassiveShotDetector.Event.Started)
        assertTrue(events(detector, extraction(1,2),2500).isEmpty())
        assertTrue(events(detector, idle,2400).isEmpty())
        assertTrue(detector.active)
        assertTrue(events(detector, extraction(2,4),3000).single() is PassiveShotDetector.Event.Point)
        assertFalse(detector.isCommitted)
    }

    @Test fun disconnectMarksObservedShotUnknownRatherThanEnded() {
        val detector = PassiveShotDetector()
        events(detector, extraction(0, 1), 1000)
        events(detector, extraction(1, 2), 1500)
        assertEquals(PassiveShotDetector.Event.Interrupted, detector.disconnected())
        assertFalse(detector.active)
        assertNull(detector.disconnected())
    }

    @Test fun shortPassiveWaterIsStartedWithRealtimePointsButNeverCommitted() {
        val detector = PassiveShotDetector()
        assertTrue(events(detector, extraction(0, 1), 1000).isEmpty())
        assertTrue(events(detector, extraction(1, 4), 1800).single() is PassiveShotDetector.Event.Started)
        for (seconds in 2..5) {
            val atMs = 1800L + (seconds - 1) * 1000
            val observed = events(detector, extraction(seconds, seconds * 2), atMs)
            assertEquals(1, observed.size)
            assertTrue(observed.single() is PassiveShotDetector.Event.Point)
            assertFalse(detector.isCommitted)
        }
        assertTrue(events(detector, idle, 7000).isEmpty())
        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle, 8700).single())
        assertFalse(detector.active)
        assertFalse(detector.isCommitted)
    }

    @Test fun delayedValveOpenFramesCannotStretchAThreeSecondRinseIntoACup() {
        val detector = PassiveShotDetector()
        events(detector, extraction(0, 1), 1000)
        assertTrue(events(detector, extraction(1, 40), 2000).single() is PassiveShotDetector.Event.Started)
        for (seconds in 2..3) {
            assertEquals(1, events(detector, extraction(seconds, seconds * 60), 1000L + seconds * 1000)
                .points().size)
        }
        for (atMs in 5000L..15_000L step 1000) {
            val tail = events(detector, extraction(3, 187), atMs)
            assertEquals(1, tail.points().size)
            assertTrue(tail.commits().isEmpty())
        }
        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle, 18_000).single())
    }

    @Test fun twoShortFrozenZeroCyclesSeparatedBySilenceDoNotCommit() {
        val detector = PassiveShotDetector()
        events(detector, extraction(0, 1), 1000)
        assertTrue(events(detector, extraction(0, 4), 2000).single() is PassiveShotDetector.Event.Started)
        assertEquals(1, events(detector, extraction(0, 10), 3000).points().size)

        // No idle notification was received; silence must not become extraction time.
        for (atMs in 15_000L..17_000L step 1000) {
            val point = events(detector, extraction(0, 4), atMs)
            assertEquals(1, point.points().size)
            assertTrue(point.commits().isEmpty())
        }
        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle, 20_000).single())
    }

    @Test fun idleClosingValveAndBrewWaitEachBreakFrozenZeroContinuity() {
        val interruptions = listOf(idle, extraction(0, 2, valve = false), extraction(0, 2, brewWait = true))
        for (interruption in interruptions) {
            val detector = PassiveShotDetector()
            events(detector, extraction(0, 1), 1000)
            assertTrue(events(detector, extraction(0, 4), 2000).single() is PassiveShotDetector.Event.Started)
            for (atMs in 3000L..7000L step 1000) events(detector, extraction(0, 4), atMs)
            assertTrue(events(detector, interruption, 8000).commits().isEmpty())
            for (atMs in 9000L..14_000L step 1000) {
                val point = events(detector, extraction(0, 4), atMs)
                assertEquals(1, point.points().size)
                assertTrue("Must not count across ${interruption.javaClass.simpleName}", point.commits().isEmpty())
            }
        }
    }

    @Test fun brewWaitFrameCannotCommitEvenWhenMachineElapsedReachesThreshold() {
        val detector = PassiveShotDetector()
        events(detector, extraction(0, 1), 1000)
        events(detector, extraction(1, 4), 1800)
        val waiting = events(detector, extraction(minimumSeconds, 40, brewWait = true), 12_800)
        assertEquals(1, waiting.points().size)
        assertTrue(waiting.commits().isEmpty())
        assertFalse(detector.isCommitted)
    }

    @Test fun longPassiveWaterCommitsExactlyOnceOnTheThresholdPoint() {
        val detector = PassiveShotDetector()
        events(detector, extraction(0, 1), 1000)
        assertTrue(events(detector, extraction(1, 4), 1800).single() is PassiveShotDetector.Event.Started)
        var commits = 0
        for (seconds in 2..minimumSeconds) {
            val atMs = 1800L + (seconds - 1) * 1000
            val observed = events(detector, extraction(seconds, seconds * 4), atMs)
            assertEquals(1, observed.points().size)
            commits += observed.commits().size
            when (seconds) {
                minimumSeconds -> assertTrue(detector.isCommitted)
                else -> assertFalse(detector.isCommitted)
            }
        }
        assertEquals(1, commits)
        assertTrue(events(detector, extraction(minimumSeconds + 1, 96), 1800L + minimumSeconds * 1000)
            .single() is PassiveShotDetector.Event.Point)
        assertEquals(PassiveShotDetector.Event.Ended,
            events(detector, idle, 1800L + minimumSeconds * 1000 + 2900).single())
        assertFalse(detector.isCommitted)
    }

    @Test fun staleValveTailFromThePreviousAppCupNeverCommitsFromAbsoluteElapsed() {
        val detector = PassiveShotDetector()
        assertTrue(events(detector, extraction(25, 300), 1000).isEmpty())
        val observed = events(detector, extraction(26, 302), 1500)
        assertEquals(1, observed.size)
        assertTrue(observed.single() is PassiveShotDetector.Event.Started)
        assertFalse(detector.isCommitted)
        assertTrue(events(detector, extraction(27, 304), 2000).single() is PassiveShotDetector.Event.Point)
        assertFalse(detector.isCommitted)
        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle, 5000).single())
        assertFalse(detector.isCommitted)
    }

    @Test fun frozenElapsedCounterFallsBackToObservedDuration() {
        val detector = PassiveShotDetector()
        assertTrue(events(detector, extraction(0, 1), 1000).isEmpty())
        assertTrue(events(detector, extraction(0, 4), 1500).single() is PassiveShotDetector.Event.Started)
        for (step in 1 until minimumSeconds) {
            val observed = events(detector, extraction(0, 0), 1000L + step * 1000)
            assertEquals(1, observed.points().size)
            assertTrue(observed.commits().isEmpty())
        }
        assertTrue(events(detector, extraction(0, 0), 1000L + minimumSeconds * 1000 - 1)
            .commits().isEmpty())
        val committed = events(detector, extraction(0, 0), 1000L + minimumSeconds * 1000)
        assertEquals(1, committed.points().size)
        assertEquals(1, committed.commits().size)
        assertTrue(detector.isCommitted)
    }

    @Test fun reorderedFrameCannotCommitAndShortDisconnectNeverCommits() {
        val detector = PassiveShotDetector()
        events(detector, extraction(0, 1), 1000)
        events(detector, extraction(1, 4), 1800)
        // Out-of-order timestamps are ignored, even when the payload already crosses the threshold.
        assertTrue(events(detector, extraction(minimumSeconds, 40), 1700).isEmpty())
        assertFalse(detector.isCommitted)
        assertEquals(PassiveShotDetector.Event.Interrupted, detector.disconnected())
        assertFalse(detector.isCommitted)
        assertFalse(detector.active)
        // A later, unrelated short observation must not inherit the discarded one.
        events(detector, extraction(0, 1), 20_000)
        assertTrue(events(detector, extraction(1, 4), 21_000).single() is PassiveShotDetector.Event.Started)
        assertTrue(events(detector, idle, 24_500).single() is PassiveShotDetector.Event.Ended)
        assertFalse(detector.isCommitted)
    }

    @Test fun closingValveFrameCannotCommitTheCupOnItsOwn() {
        val detector = PassiveShotDetector()
        assertTrue(events(detector, extraction(0, 1), 1000).isEmpty())
        assertTrue(events(detector, extraction(1, 4), 1800).single() is PassiveShotDetector.Event.Started)
        // The increment is already past the threshold, but the valve is closed: still not a cup.
        val closing = events(detector, extraction(minimumSeconds + 3, 20, valve = false), 4200)
        assertEquals(1, closing.size)
        assertTrue(closing.single() is PassiveShotDetector.Event.Point)
        assertFalse(detector.isCommitted)
        assertTrue(detector.active)
        // The next open-valve frame past the threshold commits (still a realtime point).
        val committed = events(detector, extraction(minimumSeconds + 4, 22), 5200)
        assertEquals(1, committed.points().size)
        assertEquals(1, committed.commits().size)
        assertTrue(detector.isCommitted)
    }

    @Test fun rightLeverAutoSlot9IsDistinguishedFromManualSlot7AndDowngradesConservatively() {
        val detector = PassiveShotDetector()
        fun frame(slot: Int, seconds: Int, water: Int, valve: Boolean = true) =
            ExtractionTelemetry(slot, seconds, 80, water, 9200, 15, if (valve) 64 else 0, 92, raw)

        assertTrue(events(detector, frame(9, 0, 1), 1000).isEmpty())
        val started = events(detector, frame(9, 1, 5), 1800).single() as PassiveShotDetector.Event.Started
        assertEquals(PassiveShotDetector.Kind.RIGHT_LEVER_AUTO, started.kind)
        assertEquals(PassiveShotDetector.Kind.RIGHT_LEVER_AUTO, detector.kind)

        // Closing tail frame (slot 10, valve=false) does not downgrade kind
        events(detector, frame(10, 2, 10, valve = false), 2200)
        assertEquals(PassiveShotDetector.Kind.RIGHT_LEVER_AUTO, detector.kind)

        // Active manual lever frame (slot 7, valve=true) downgrades to MANUAL
        events(detector, frame(7, 3, 15, valve = true), 2600)
        assertEquals(PassiveShotDetector.Kind.MANUAL, detector.kind)

        assertEquals(PassiveShotDetector.Event.Ended, events(detector, idle, 6000).single())
        assertNull(detector.kind)
    }
}
