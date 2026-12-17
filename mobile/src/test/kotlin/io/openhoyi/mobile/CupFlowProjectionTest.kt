package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test
import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry

class CupFlowProjectionTest {
    private fun point(ms: Long, weight: Int?) = ShotPoint(ms, 80, 0, 0, 9300, weight)
    @Test fun derivesGramsPerSecondFromWeightNotDeviceFlowField() {
        val points = listOf(point(0, 1000), point(500, 1100), point(1000, 1200))
        val flow = CupFlowProjection.values(points)
        assertNull(flow.first())
        assertEquals(2f, flow.last()!!, .001f)
    }
    @Test fun missingNegativeResetAndLongGapsBreakTheEstimate() {
        assertNull(CupFlowProjection.values(listOf(point(0, 1000), point(500, null), point(1000, 1200))).last())
        assertNull(CupFlowProjection.values(listOf(point(0, 1000), point(500, 0))).last())
        assertNull(CupFlowProjection.values(listOf(point(0, -1000), point(500, 100))).last())
        assertNull(CupFlowProjection.values(listOf(point(0, -15000), point(500, 100))).last())
        assertNull(CupFlowProjection.values(listOf(point(0, -501), point(500, 0))).last())
        assertNull(CupFlowProjection.values(listOf(point(0, 1000), point(2000, 1200))).last())
    }
    @Test fun smallNegativeZeroDriftKeepsContinuousSmoothRampWhileLargeOffScaleNegativesBreak() {
        // Small post-tare vibration / zero-drift (-0.30 g) stays inside the rolling window.
        val driftRamp = listOf(
            point(0, 0),
            point(200, -20),
            point(400, -30),
            point(600, -30),
            point(800, -30),
            point(1000, -30),
            point(1200, -30),
            point(1400, -20),
            point(1600, 0),
            point(1800, 30),
        )
        val flow = CupFlowProjection.values(driftRamp)
        assertNull(flow[0])
        assertNull(flow[1])
        assertEquals(0f, flow[2]!!, .001f)
        assertEquals(0f, flow[6]!!, .001f)
        assertEquals(0.10f, flow[7]!!, .01f)
        assertEquals(0.30f, flow[8]!!, .01f)
        assertEquals(0.60f, flow[9]!!, .01f)

        // Exact lower boundary (-5.00 g) is still valid; -5.01 g and cup removal (-10.00 g / -150.00 g) clear the window.
        assertEquals(0.4f, CupFlowProjection.values(listOf(point(0, -500), point(500, -480))).last()!!, .001f)
        val cupLifted = CupFlowProjection.values(listOf(point(0, 100), point(400, -15000), point(800, 120)))
        assertEquals(listOf(null, null, null), cupLifted)
    }
    @Test fun realShotNegativeZeroDriftRampsSmoothlyInsteadOfJumpingToOnePointTwo() {
        // Real shot c50ea665 (2026-12-17 21:08): -0.30 g zero-drift across pre-infusion, then first drops.
        val shotC50ea665 = listOf(
            point(270, 0),
            point(286, 0),
            point(482, 0),
            point(676, 0),
            point(886, -20),
            point(1086, -30),
            point(12482, -30),
            point(12693, -30),
            point(12887, -30),
            point(13082, -30),
            point(13292, -30),
            point(13487, -20),
            point(13682, 0),
            point(13892, 30),
            point(14087, 50),
            point(14282, 80),
            point(14492, 120),
            point(14686, 150),
        )
        // Build continuous 200 ms -0.30 g plateau between 1086 ms and 12482 ms as recorded on device.
        val c50Full = buildList {
            addAll(shotC50ea665.take(6))
            var t = 1286L
            while (t < 12482L) {
                add(point(t, -30))
                t += 200L
            }
            addAll(shotC50ea665.drop(6))
        }
        val c50Flow = CupFlowProjection.values(c50Full)
        val tail = c50Flow.takeLast(8) // 13292 ms through 14686 ms
        tail.forEach { assertNotNull("Expected continuous flow across zero crossing", it) }
        assertEquals(0.00f, tail[0]!!, .01f)
        assertEquals(0.10f, tail[1]!!, .01f)
        assertEquals(0.30f, tail[2]!!, .01f)
        assertEquals(0.60f, tail[3]!!, .01f)
        assertEquals(0.80f, tail[4]!!, .01f)
        assertEquals(1.11f, tail[5]!!, .02f)
        assertEquals(1.39f, tail[6]!!, .02f)
        assertEquals(1.49f, tail[7]!!, .02f)

        // Real shot fe50ea24 (2026-12-17 08:48): -0.10 g zero-drift, then first drops.
        val shotFe50ea24 = listOf(
            point(10632, -10),
            point(10826, -10),
            point(11051, -10),
            point(11242, -10),
            point(11426, -10),
            point(11636, 20),
            point(11841, 40),
            point(12026, 70),
            point(12236, 80),
        )
        val feFlow = CupFlowProjection.values(shotFe50ea24)
        assertEquals(0.00f, feFlow[4]!!, .01f)
        assertEquals(0.30f, feFlow[5]!!, .01f)
        assertEquals(0.49f, feFlow[6]!!, .02f)
        assertEquals(0.82f, feFlow[7]!!, .02f)
        assertEquals(0.91f, feFlow[8]!!, .02f)
    }
    @Test fun continuousEightHundredMsSamplesKeepRealTwoGramPerSecondFlow() {
        val flow=CupFlowProjection.values(listOf(point(0,0),point(800,160),point(1600,320),point(2400,480)))
        assertNull(flow.first())
        flow.drop(1).forEach {assertNotNull(it);assertEquals(2f,it!!,.001f)}
    }
    @Test fun nearestOneSecondBaselineRetainsShortestAndFreshnessBoundaries() {
        assertNull(CupFlowProjection.values(listOf(point(0,0),point(249,50))).last())
        assertEquals(2f,CupFlowProjection.values(listOf(point(0,0),point(250,50))).last()!!,.001f)
        assertEquals(2f,CupFlowProjection.values(listOf(point(0,0),point(1500,300))).last()!!,.001f)
        assertNull(CupFlowProjection.values(listOf(point(0,0),point(1501,300))).last())
        assertNull(CupFlowProjection.values(listOf(point(500,100),point(500,120))).last())
        assertNull(CupFlowProjection.values(listOf(point(500,100),point(400,120))).last())
    }
    @Test fun preheatRetainsRawWeightButCannotBridgeIntoBrewingFlow() {
        val points=listOf(point(0,0).copy(brewing=false),point(800,160).copy(brewing=false),
            point(1600,320).copy(brewing=true),point(2400,480).copy(brewing=true),
            point(3200,640).copy(brewing=false),point(4000,800).copy(brewing=true))
        val flow=CupFlowProjection.values(points)
        assertEquals(listOf(null,null,null,2f,null,null),flow)
        assertEquals(6,points.size);assertEquals(800,points.last().weightHundredthsGram)
    }
    @Test fun preheatDoesNotEstablishCurveUse() {
        val frame = ExtractionTelemetry(7, 1, 80, 10, 9300, 20, 64, 0, ByteFrame(byteArrayOf()))
        assertTrue(CurveUseEvidence.matches(frame))
        assertFalse(CurveUseEvidence.matches(frame.copy(statusBits = 64 or 32)))
        assertFalse(CurveUseEvidence.matches(frame.copy(statusBits = 0)))
    }
    @Test fun smallScaleJitterDuringDrawdownStaysContinuousAtZeroInsteadOfBreaking() {
        val points = listOf(
            point(0, 4500),
            point(400, 4520),
            point(800, 4510),  // -0.10 g scale jitter
            point(1200, 4500), // -0.10 g slight drift
            point(1600, 4510), // +0.10 g rebound
            point(2000, 4500), // -0.10 g jitter
            point(2400, 4530), // slow drip resumes
        )
        val flow = CupFlowProjection.values(points)
        assertNull(flow.first())
        flow.drop(1).forEach { value ->
            assertNotNull("Expected continuous non-null flow across small scale jitter", value)
            assertTrue("Expected non-negative clamped flow, got $value", value!! >= 0f)
        }
        assertEquals(0f, flow[3]!!, .001f)
        assertTrue(flow.last()!! > 0f)
    }
    @Test fun realTareAndGradualCupLiftStillBreakFlowEstimate() {
        // Tare near zero from > 0.80 g
        assertNull(CupFlowProjection.values(listOf(point(0, 90), point(500, 0))).last())
        // Single-step >= 1.00 g drop
        assertNull(CupFlowProjection.values(listOf(point(0, 4520), point(500, 4420))).last())
        // Multi-step cumulative >= 1.00 g cup lift within the 1s window
        val lift = CupFlowProjection.values(listOf(point(0, 4520), point(400, 4460), point(800, 4400)))
        assertNull(lift.last())
    }
}
