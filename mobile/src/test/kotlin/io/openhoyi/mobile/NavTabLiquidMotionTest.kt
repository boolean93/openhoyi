package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NavTabLiquidMotionTest {
    private val eps = 1e-3f

    private fun parametricCubic(u: Float, p1: Float, p2: Float): Float {
        val inv = 1f - u
        return 3f * inv * inv * u * p1 + 3f * inv * u * u * p2 + u * u * u
    }

    @Test fun cubicBezierEvaluatorMatchesAnalyticalPointsForLeadAndTrail() {
        assertEquals(0f, NavTabLiquidMotion.evalLeadCubic(0f), 1e-5f)
        assertEquals(1f, NavTabLiquidMotion.evalLeadCubic(1f), 1e-5f)
        assertEquals(0f, NavTabLiquidMotion.evalTrailCubic(0f), 1e-5f)
        assertEquals(1f, NavTabLiquidMotion.evalTrailCubic(1f), 1e-5f)

        for (step in 1..19) {
            val u = step / 20f
            val leadX = parametricCubic(u, NavTabLiquidMotion.LEAD_X1, NavTabLiquidMotion.LEAD_X2)
            val leadY = parametricCubic(u, NavTabLiquidMotion.LEAD_Y1, NavTabLiquidMotion.LEAD_Y2)
            assertEquals(leadY, NavTabLiquidMotion.evalLeadCubic(leadX), 1e-4f)

            val trailX = parametricCubic(u, NavTabLiquidMotion.TRAIL_X1, NavTabLiquidMotion.TRAIL_X2)
            val trailY = parametricCubic(u, NavTabLiquidMotion.TRAIL_Y1, NavTabLiquidMotion.TRAIL_Y2)
            assertEquals(trailY, NavTabLiquidMotion.evalTrailCubic(trailX), 1e-4f)
        }
    }

    @Test fun leadFinishesAt84PercentWhileTrailFinishesAt100PercentWithZeroOvershoot() {
        assertEquals(245L, NavTabLiquidMotion.DURATION_MS)
        assertEquals(0.84f, NavTabLiquidMotion.LEAD_PHASE_END, 1e-6f)
        assertEquals(1f, NavTabLiquidMotion.leadProgress(0.84f), 1e-5f)
        assertEquals(1f, NavTabLiquidMotion.leadProgress(0.92f), 1e-5f)
        assertEquals(1f, NavTabLiquidMotion.leadProgress(1f), 1e-5f)

        val trailAt84 = NavTabLiquidMotion.trailProgress(0.84f)
        assertTrue("Trail must still be catching up at 84%: $trailAt84", trailAt84 in 0.7f..0.995f)
        assertEquals(1f, NavTabLiquidMotion.trailProgress(1f), 1e-5f)

        var prevLead = 0f
        var prevTrail = 0f
        for (i in 0..100) {
            val raw = i / 100f
            val lead = NavTabLiquidMotion.leadProgress(raw)
            val trail = NavTabLiquidMotion.trailProgress(raw)
            assertTrue(lead in prevLead..1f)
            assertTrue(trail in prevTrail..1f)
            assertTrue("Lead must never lag behind trail at raw=$raw", lead + 1e-5f >= trail)
            prevLead = lead
            prevTrail = trail
        }
    }

    @Test fun railLongJumpClamps11DpStretchSqueezes4Point6DpSymmetricallyAndBrakesCleanly() {
        val density = 2f
        val h = 50f * density
        val w = 96f * density
        val maxStretch = NavTabLiquidMotion.RAIL_MAX_STRETCH_DP * density
        val maxSqueeze = NavTabLiquidMotion.RAIL_CROSS_SQUEEZE_DP * density
        val from = NavTabLiquidMotion.Bounds(8f, 12f, 8f + w, 12f + h)
        val to = NavTabLiquidMotion.Bounds(8f, 460f * density, 8f + w, 460f * density + h)

        var sawFullStretch = false
        for (i in 0..100) {
            val raw = i / 100f
            val frame = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, raw, density)
            assertTrue("Moving downward", frame.movingForward)
            assertTrue("Top >= from.top", frame.bounds.top >= from.top - eps)
            assertTrue("Bottom <= to.bottom", frame.bounds.bottom <= to.bottom + eps)
            assertTrue("Height in [H, H + 11dp]", frame.bounds.height in (h - eps)..(h + maxStretch + eps))
            // Symmetric horizontal squeeze: centered on cx, width == W - 4.6dp * elong, zero plump.
            assertEquals(from.centerX, frame.bounds.centerX, eps)
            assertEquals(w - maxSqueeze * frame.elongation, frame.bounds.width, eps)
            assertTrue("No horizontal plump", frame.bounds.width <= w + eps)
            if (frame.elongation >= 0.999f) {
                sawFullStretch = true
                assertEquals(w - maxSqueeze, frame.bounds.width, eps)
            }
        }
        assertTrue("Long rail jump should reach 11dp stretch ceiling", sawFullStretch)

        val landed = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 1f, density)
        assertEquals(to, landed.bounds)
        assertEquals(0f, landed.elongation, 1e-6f)
    }

    @Test fun railUpwardJumpIsSymmetricAndZeroOvershoot() {
        val density = 3f
        val h = 48f * density
        val w = 92f * density
        val maxStretch = NavTabLiquidMotion.RAIL_MAX_STRETCH_DP * density
        val maxSqueeze = NavTabLiquidMotion.RAIL_CROSS_SQUEEZE_DP * density
        val from = NavTabLiquidMotion.Bounds(6f, 380f * density, 6f + w, 380f * density + h)
        val to = NavTabLiquidMotion.Bounds(6f, 10f * density, 6f + w, 10f * density + h)

        for (i in 0..100) {
            val raw = i / 100f
            val frame = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, raw, density)
            assertFalse("Moving upward", frame.movingForward)
            assertTrue("Top >= to.top", frame.bounds.top >= to.top - eps)
            assertTrue("Bottom <= from.bottom", frame.bounds.bottom <= from.bottom + eps)
            assertTrue("Height in [H, H + 11dp]", frame.bounds.height in (h - eps)..(h + maxStretch + eps))
            assertEquals(w - maxSqueeze * frame.elongation, frame.bounds.width, eps)
        }
        val landed = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 1f, density)
        assertEquals(to, landed.bounds)
        assertEquals(0f, landed.elongation, 1e-6f)
    }

    @Test fun bottomBarJumpClamps10DpStretchSqueezes3Point4DpSymmetricallyBothDirections() {
        val density = 2.5f
        val w = 56f * density
        val h = 48f * density
        val maxStretch = NavTabLiquidMotion.BOTTOM_MAX_STRETCH_DP * density
        val maxSqueeze = NavTabLiquidMotion.BOTTOM_CROSS_SQUEEZE_DP * density
        val first = NavTabLiquidMotion.Bounds(6f * density, 4f * density, 6f * density + w, 4f * density + h)
        val sixth = NavTabLiquidMotion.Bounds(300f * density, 4f * density, 300f * density + w, 4f * density + h)

        for ((from, to, expectedForward) in listOf(Triple(first, sixth, true), Triple(sixth, first, false))) {
            var hitCeiling = false
            for (i in 0..100) {
                val raw = i / 100f
                val frame = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, from, to, raw, density)
                assertEquals(expectedForward, frame.movingForward)
                assertTrue(frame.bounds.width in (w - eps)..(w + maxStretch + eps))
                assertEquals(from.centerY, frame.bounds.centerY, eps)
                assertEquals(h - maxSqueeze * frame.elongation, frame.bounds.height, eps)
                val minX = minOf(from.left, to.left)
                val maxX = maxOf(from.right, to.right)
                assertTrue(frame.bounds.left >= minX - eps && frame.bounds.right <= maxX + eps)
                if (frame.elongation >= 0.999f) {
                    hitCeiling = true
                    assertEquals(h - maxSqueeze, frame.bounds.height, eps)
                }
            }
            assertTrue("6-tab bottom jump should reach 10dp maxStretch", hitCeiling)
            val end = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, from, to, 1f, density)
            assertEquals(to, end.bounds)
            assertEquals(0f, end.elongation, 1e-6f)
        }
    }

    @Test fun midFlightInterruptionIsC0ContinuousInBothRailAndBottom() {
        val density = 2f
        val railW = 96f * density
        val railH = 50f * density
        val tab0 = NavTabLiquidMotion.Bounds(0f, 0f, railW, railH)
        val tab5 = NavTabLiquidMotion.Bounds(0f, 400f * density, railW, 400f * density + railH)
        val tab1 = NavTabLiquidMotion.Bounds(0f, 56f * density, railW, 56f * density + railH)

        // Capture stretched+squeezed liveRect mid-flight.
        val midRail = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, tab0, tab5, 0.35f, density)
        assertTrue("Mid-flight rail capsule should be elongated", midRail.bounds.height > railH + 3f * density)
        assertTrue("Mid-flight rail capsule should be symmetrically squeezed", midRail.bounds.width < railW - 1f * density)

        for (newTarget in listOf(tab0, tab1)) {
            val start = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, midRail.bounds, newTarget, 0f, density)
            assertEquals("C0 continuous left", midRail.bounds.left, start.bounds.left, eps)
            assertEquals("C0 continuous top", midRail.bounds.top, start.bounds.top, eps)
            assertEquals("C0 continuous right", midRail.bounds.right, start.bounds.right, eps)
            assertEquals("C0 continuous bottom", midRail.bounds.bottom, start.bounds.bottom, eps)

            val end = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, midRail.bounds, newTarget, 1f, density)
            assertEquals(newTarget, end.bounds)
            assertEquals(0f, end.elongation, 1e-6f)
        }

        // Same C0 continuity check for BOTTOM bar rapid-tap reversal.
        val botW = 56f * density
        val botH = 48f * density
        val b0 = NavTabLiquidMotion.Bounds(0f, 4f * density, botW, 4f * density + botH)
        val b5 = NavTabLiquidMotion.Bounds(280f * density, 4f * density, 280f * density + botW, 4f * density + botH)
        val midBot = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, b0, b5, 0.35f, density)
        val botStart = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, midBot.bounds, b0, 0f, density)
        assertEquals(midBot.bounds.left, botStart.bounds.left, eps)
        assertEquals(midBot.bounds.top, botStart.bounds.top, eps)
        assertEquals(midBot.bounds.right, botStart.bounds.right, eps)
        assertEquals(midBot.bounds.bottom, botStart.bounds.bottom, eps)
        assertEquals(b0, NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, midBot.bounds, b0, 1f, density).bounds)
    }

    @Test fun cornerRadiusStrictlyFollowsOriginalSystemIncludingRealTimeHalfHeightOnStudioRail() {
        val density = 2f
        // Studio RAIL at rest (50dp tall) -> r = 25dp.
        val railRest = NavTabLiquidMotion.Bounds(0f, 0f, 96f * density, 50f * density)
        assertEquals(
            25f * density,
            NavTabLiquidMotion.resolveCornerRadiusPx(TaskNavigationMode.RAIL, studio = true, railRest, 14f, 10f, density),
            eps,
        )
        // Studio RAIL stretched in flight (61dp tall, 91.4dp wide) -> r tracks real-time half-height = 30.5dp!
        val railStretched = NavTabLiquidMotion.Bounds(0f, 0f, 91.4f * density, 61f * density)
        assertEquals(
            30.5f * density,
            NavTabLiquidMotion.resolveCornerRadiusPx(TaskNavigationMode.RAIL, studio = true, railStretched, 14f, 10f, density),
            eps,
        )
        // Studio BOTTOM -> 14dp locked.
        val bottomBox = NavTabLiquidMotion.Bounds(0f, 0f, 66f * density, 44.6f * density)
        assertEquals(
            14f * density,
            NavTabLiquidMotion.resolveCornerRadiusPx(TaskNavigationMode.BOTTOM, studio = true, bottomBox, 14f, 10f, density),
            eps,
        )
        // Classic RAIL & BOTTOM -> 10dp locked.
        assertEquals(
            10f * density,
            NavTabLiquidMotion.resolveCornerRadiusPx(TaskNavigationMode.RAIL, studio = false, railStretched, 14f, 10f, density),
            eps,
        )
        assertEquals(
            10f * density,
            NavTabLiquidMotion.resolveCornerRadiusPx(TaskNavigationMode.BOTTOM, studio = false, bottomBox, 14f, 10f, density),
            eps,
        )
    }

    @Test fun studioRailWidthTransitionBetweenDifferentPillWidthsIsC0ContinuousAndExact() {
        val density = 2f
        val from = NavTabLiquidMotion.Bounds(6f, 0f, 6f + 100f * density, 50f * density)
        val to = NavTabLiquidMotion.Bounds(12f, 200f * density, 12f + 88f * density, 250f * density)

        val start = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 0f, density)
        val mid = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 0.4f, density)
        val end = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 1f, density)

        assertEquals(from.width, start.bounds.width, eps)
        assertTrue(mid.bounds.width < from.width)
        assertEquals(to, end.bounds)
        assertTrue(abs(end.elongation) < 1e-6f)
    }

    @Test fun animationClockPlaysNormalWarmFramesWithoutRebasing() {
        val clock = NavTabLiquidMotion.AnimationClock()
        assertEquals(0f, clock.advance(1000L), 1e-6f)
        assertEquals(16f / 245f, clock.advance(1016L), 1e-5f)
        assertEquals(120f / 245f, clock.advance(1120L), 1e-5f)
        assertEquals(1f, clock.advance(1245L), 1e-6f)
    }

    @Test fun animationClockRebasesOnceAfterColdFirstFrameStallEvenPast245Ms() {
        val clock = NavTabLiquidMotion.AnimationClock()
        assertEquals(0f, clock.advance(1000L), 1e-6f)
        // Cold VSYNC #1 stall (280ms > 245ms): rebases ONCE to 16ms / 245ms.
        assertEquals(16f / 245f, clock.advance(1280L), 1e-5f)
        assertEquals(32f / 245f, clock.advance(1296L), 1e-5f)
        // Later long frame (tickCount >= 2) must NOT rebase again.
        assertEquals(132f / 245f, clock.advance(1396L), 1e-5f)
        assertEquals(1f, clock.advance(1509L), 1e-6f)

        clock.reset()
        assertEquals(0f, clock.advance(2000L), 1e-6f)
        assertEquals(16f / 245f, clock.advance(2180L), 1e-5f)
        assertEquals(1f, clock.advance(2409L), 1e-6f)
    }
}
