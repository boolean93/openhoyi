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

    @Test fun leadFinishesAt74PercentWhileTrailFinishesAt100PercentWithZeroOvershoot() {
        assertEquals(205L, NavTabLiquidMotion.DURATION_MS)
        assertEquals(0.74f, NavTabLiquidMotion.LEAD_PHASE_END, 1e-6f)
        assertEquals(1f, NavTabLiquidMotion.leadProgress(0.74f), 1e-5f)
        assertEquals(1f, NavTabLiquidMotion.leadProgress(0.85f), 1e-5f)
        assertEquals(1f, NavTabLiquidMotion.leadProgress(1f), 1e-5f)

        val trailAt74 = NavTabLiquidMotion.trailProgress(0.74f)
        assertTrue("Trail must still be catching up at 74%: $trailAt74", trailAt74 in 0.5f..0.99f)
        assertEquals(1f, NavTabLiquidMotion.trailProgress(1f), 1e-5f)

        // Lead and trail are both strictly monotonic in [0, 1] with zero overshoot.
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

    @Test fun railLongJumpAcrossGroupsClampsMaxStretchTo19DpAndBrakesCleanly() {
        val density = 2f
        val h = 50f * density
        val w = 96f * density
        val maxStretch = NavTabLiquidMotion.RAIL_MAX_STRETCH_DP * density
        val from = NavTabLiquidMotion.Bounds(8f, 12f, 8f + w, 12f + h)
        val to = NavTabLiquidMotion.Bounds(8f, 460f * density, 8f + w, 460f * density + h)

        var sawMaxStretch = false
        for (i in 0..100) {
            val raw = i / 100f
            val frame = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, raw, density)
            assertTrue("Moving downward", frame.movingForward)
            // Zero horizontal plumpness and zero vertical overshoot.
            assertEquals(w, frame.bounds.width, eps)
            assertTrue("Top must stay >= from.top", frame.bounds.top >= from.top - eps)
            assertTrue("Bottom must stay <= to.bottom", frame.bounds.bottom <= to.bottom + eps)
            assertTrue("Height >= H", frame.bounds.height >= h - eps)
            assertTrue("Height <= H + 19dp", frame.bounds.height <= h + maxStretch + eps)
            if (frame.bounds.height >= h + maxStretch - eps) sawMaxStretch = true
        }
        assertTrue("Long jump across rail groups should hit 19dp stretch ceiling", sawMaxStretch)

        val landed = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 1f, density)
        assertEquals(to, landed.bounds)
        assertEquals(0f, landed.elongation, 1e-6f)
    }

    @Test fun railUpwardJumpIsSymmetricAndZeroOvershoot() {
        val density = 3f
        val h = 48f * density
        val w = 92f * density
        val maxStretch = NavTabLiquidMotion.RAIL_MAX_STRETCH_DP * density
        val from = NavTabLiquidMotion.Bounds(6f, 380f * density, 6f + w, 380f * density + h)
        val to = NavTabLiquidMotion.Bounds(6f, 10f * density, 6f + w, 10f * density + h)

        for (i in 0..100) {
            val raw = i / 100f
            val frame = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, raw, density)
            assertFalse("Moving upward", frame.movingForward)
            assertEquals(w, frame.bounds.width, eps)
            assertTrue("Top must stay >= to.top", frame.bounds.top >= to.top - eps)
            assertTrue("Bottom must stay <= from.bottom", frame.bounds.bottom <= from.bottom + eps)
            assertTrue("Height in [H, H + 19dp]", frame.bounds.height in (h - eps)..(h + maxStretch + eps))
        }
        val landed = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 1f, density)
        assertEquals(to, landed.bounds)
        assertEquals(0f, landed.elongation, 1e-6f)
    }

    @Test fun bottomBarHorizontalJumpClampsMaxStretchTo16DpBothDirections() {
        val density = 2.5f
        val w = 56f * density
        val h = 48f * density
        val maxStretch = NavTabLiquidMotion.BOTTOM_MAX_STRETCH_DP * density
        val first = NavTabLiquidMotion.Bounds(6f * density, 4f * density, 6f * density + w, 4f * density + h)
        val sixth = NavTabLiquidMotion.Bounds(300f * density, 4f * density, 300f * density + w, 4f * density + h)

        for ((from, to, expectedForward) in listOf(Triple(first, sixth, true), Triple(sixth, first, false))) {
            var hitCeiling = false
            for (i in 0..100) {
                val raw = i / 100f
                val frame = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, from, to, raw, density)
                assertEquals(expectedForward, frame.movingForward)
                assertEquals(h, frame.bounds.height, eps)
                assertTrue(frame.bounds.width in (w - eps)..(w + maxStretch + eps))
                val minX = minOf(from.left, to.left)
                val maxX = maxOf(from.right, to.right)
                assertTrue(frame.bounds.left >= minX - eps && frame.bounds.right <= maxX + eps)
                if (frame.bounds.width >= w + maxStretch - eps) hitCeiling = true
            }
            assertTrue("6-tab bottom jump should reach 16dp maxStretch", hitCeiling)
            val end = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.BOTTOM, from, to, 1f, density)
            assertEquals(to, end.bounds)
            assertEquals(0f, end.elongation, 1e-6f)
        }
    }

    @Test fun midFlightInterruptionStartsFromLiveRectWithoutJumpAndLandsExactly() {
        val density = 2f
        val w = 96f * density
        val h = 50f * density
        val tab0 = NavTabLiquidMotion.Bounds(0f, 0f, w, h)
        val tab5 = NavTabLiquidMotion.Bounds(0f, 400f * density, w, 400f * density + h)
        val tab1 = NavTabLiquidMotion.Bounds(0f, 56f * density, w, 56f * density + h)

        // Interrupt at 35% of downward flight where the capsule is stretched.
        val mid = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, tab0, tab5, 0.35f, density)
        assertTrue("Mid-flight capsule should be elongated", mid.bounds.height > h + 5f * density)

        // Reverse back toward tab0 AND redirect to tab1 from the exact live mid.bounds.
        for (newTarget in listOf(tab0, tab1)) {
            val start = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, mid.bounds, newTarget, 0f, density)
            assertEquals("No frame-0 jump on interruption", mid.bounds.left, start.bounds.left, eps)
            assertEquals("No frame-0 jump on interruption", mid.bounds.top, start.bounds.top, eps)
            assertEquals("No frame-0 jump on interruption", mid.bounds.right, start.bounds.right, eps)
            assertEquals("No frame-0 jump on interruption", mid.bounds.bottom, start.bounds.bottom, eps)

            val end = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, mid.bounds, newTarget, 1f, density)
            assertEquals(newTarget, end.bounds)
            assertEquals(0f, end.elongation, 1e-6f)
        }
    }

    @Test fun railTeardropContourMatchesSpecHeadTailNeckAndSmoothstepAttenuation() {
        val density = 2f
        val w = 96f * density
        val h = 50f * density
        val maxR = NavTabLiquidMotion.resolveMaxCornerRadiusPx(
            mode = TaskNavigationMode.RAIL,
            studio = true,
            targetBounds = NavTabLiquidMotion.Bounds(0f, 0f, w, h),
            bottomRadiusDp = 14f,
            classicRadiusDp = 10f,
            density = density,
        )
        assertEquals(25f * density, maxR, eps)

        // Full stretch (19dp -> span = 19dp >= 14dp -> smoothS = 1f) downward.
        val stretchedDown = NavTabLiquidMotion.FrameState(
            bounds = NavTabLiquidMotion.Bounds(0f, 100f, w, 100f + (50f + 19f) * density),
            elongation = 1f,
            movingForward = true,
        )
        val downContour = NavTabLiquidMotion.buildContour(TaskNavigationMode.RAIL, stretchedDown, maxR, density)
        assertTrue(downContour is NavTabLiquidMotion.Contour.VerticalTeardrop)
        downContour as NavTabLiquidMotion.Contour.VerticalTeardrop
        assertEquals(1f, downContour.smoothFactor, 1e-5f)
        val hw = w * 0.5f
        assertEquals(hw - 7.5f * density, downContour.hwTop, eps)
        assertEquals(hw - 1.2f * density, downContour.hwBot, eps)
        assertEquals(hw - 5.8f * density, downContour.hwNeck, eps)
        assertEquals(0.42f, (downContour.yNeck - downContour.y1) / (downContour.y2 - downContour.y1), 1e-4f)

        // Full stretch upward flips head/tail and neckRatio to 0.58f.
        val upContour = NavTabLiquidMotion.buildContour(
            TaskNavigationMode.RAIL,
            stretchedDown.copy(movingForward = false),
            maxR,
            density,
        ) as NavTabLiquidMotion.Contour.VerticalTeardrop
        assertEquals(hw - 1.2f * density, upContour.hwTop, eps)
        assertEquals(hw - 7.5f * density, upContour.hwBot, eps)
        assertEquals(hw - 5.8f * density, upContour.hwNeck, eps)
        assertEquals(0.58f, (upContour.yNeck - upContour.y1) / (upContour.y2 - upContour.y1), 1e-4f)

        // Span < 1.5dp collapses cleanly to RoundedRect.
        val tinySpan = NavTabLiquidMotion.FrameState(
            bounds = NavTabLiquidMotion.Bounds(0f, 100f, w, 100f + (50f + 1.0f) * density),
            elongation = 1.0f / 19f,
            movingForward = true,
        )
        assertTrue(
            NavTabLiquidMotion.buildContour(TaskNavigationMode.RAIL, tinySpan, maxR, density)
                is NavTabLiquidMotion.Contour.RoundedRect,
        )

        // Span between 1.5dp and 2.5dp has smoothFactor == 0 so hwTop == hwBot == hwNeck (continuous across threshold).
        val thresholdSpan = NavTabLiquidMotion.FrameState(
            bounds = NavTabLiquidMotion.Bounds(0f, 100f, w, 100f + (50f + 2.0f) * density),
            elongation = 2.0f / 19f,
            movingForward = true,
        )
        val thresholdContour = NavTabLiquidMotion.buildContour(TaskNavigationMode.RAIL, thresholdSpan, maxR, density)
            as NavTabLiquidMotion.Contour.VerticalTeardrop
        assertEquals(0f, thresholdContour.smoothFactor, 1e-5f)
        assertEquals(thresholdContour.hwTop, thresholdContour.hwBot, eps)
        assertEquals(thresholdContour.hwTop, thresholdContour.hwNeck, eps)
    }

    @Test fun bottomTeardropContourAndThemeCornerRadiiMatchSpec() {
        val density = 2f
        val w = 56f * density
        val h = 48f * density
        val studioBottomMaxR = NavTabLiquidMotion.resolveMaxCornerRadiusPx(
            mode = TaskNavigationMode.BOTTOM,
            studio = true,
            targetBounds = NavTabLiquidMotion.Bounds(0f, 0f, w, h),
            bottomRadiusDp = 14f,
            classicRadiusDp = 10f,
            density = density,
        )
        val classicMaxR = NavTabLiquidMotion.resolveMaxCornerRadiusPx(
            mode = TaskNavigationMode.BOTTOM,
            studio = false,
            targetBounds = NavTabLiquidMotion.Bounds(0f, 0f, w, h),
            bottomRadiusDp = 14f,
            classicRadiusDp = 10f,
            density = density,
        )
        assertEquals(14f * density, studioBottomMaxR, eps)
        assertEquals(10f * density, classicMaxR, eps)

        val stretchedRight = NavTabLiquidMotion.FrameState(
            bounds = NavTabLiquidMotion.Bounds(20f, 0f, 20f + (56f + 16f) * density, h),
            elongation = 1f,
            movingForward = true,
        )
        val rightContour = NavTabLiquidMotion.buildContour(
            TaskNavigationMode.BOTTOM,
            stretchedRight,
            studioBottomMaxR,
            density,
        ) as NavTabLiquidMotion.Contour.HorizontalTeardrop
        val hh = h * 0.5f
        assertEquals(1f, rightContour.smoothFactor, 1e-5f)
        assertEquals(hh - 4.4f * density, rightContour.hhLeft, eps)
        assertEquals(hh - 0.8f * density, rightContour.hhRight, eps)
        assertEquals(hh - 3.5f * density, rightContour.hhNeck, eps)
        assertEquals(0.42f, (rightContour.xNeck - rightContour.x1) / (rightContour.x2 - rightContour.x1), 1e-4f)

        val leftContour = NavTabLiquidMotion.buildContour(
            TaskNavigationMode.BOTTOM,
            stretchedRight.copy(movingForward = false),
            studioBottomMaxR,
            density,
        ) as NavTabLiquidMotion.Contour.HorizontalTeardrop
        assertEquals(hh - 0.8f * density, leftContour.hhLeft, eps)
        assertEquals(hh - 4.4f * density, leftContour.hhRight, eps)
        assertEquals(hh - 3.5f * density, leftContour.hhNeck, eps)
        assertEquals(0.58f, (leftContour.xNeck - leftContour.x1) / (leftContour.x2 - leftContour.x1), 1e-4f)
    }

    @Test fun studioRailWidthTransitionBetweenDifferentPillWidthsIsSmoothAndExact() {
        val density = 2f
        val from = NavTabLiquidMotion.Bounds(6f, 0f, 6f + 100f * density, 50f * density)
        val to = NavTabLiquidMotion.Bounds(12f, 200f * density, 12f + 88f * density, 250f * density)

        val start = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 0f, density)
        val mid = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 0.4f, density)
        val end = NavTabLiquidMotion.evaluateFrame(TaskNavigationMode.RAIL, from, to, 1f, density)

        assertEquals(from.width, start.bounds.width, eps)
        assertTrue(mid.bounds.width in to.width..from.width)
        assertEquals(to, end.bounds)
        assertTrue(abs(end.elongation) < 1e-6f)
    }

    @Test fun animationClockPlaysNormalWarmFramesWithoutRebasing() {
        val clock = NavTabLiquidMotion.AnimationClock()
        assertEquals(0f, clock.advance(1000L), 1e-6f)
        // Normal 16ms warm frame is untouched (<= 32ms threshold).
        assertEquals(16f / 205f, clock.advance(1016L), 1e-5f)
        assertEquals(100f / 205f, clock.advance(1100L), 1e-5f)
        assertEquals(1f, clock.advance(1205L), 1e-6f)
    }

    @Test fun animationClockRebasesOnceAfterColdFirstFrameStallEvenPast205Ms() {
        val clock = NavTabLiquidMotion.AnimationClock()
        // VSYNC #1 anchors at t=1000ms.
        assertEquals(0f, clock.advance(1000L), 1e-6f)
        // VSYNC #1 cold Fragment layout blocks for 250ms (> 205ms full duration!).
        // Clock must rebase ONCE to 16ms instead of jumping straight to 1.0.
        assertEquals(16f / 205f, clock.advance(1250L), 1e-5f)
        // Next frame (+16ms) advances smoothly to 32ms / 205ms.
        assertEquals(32f / 205f, clock.advance(1266L), 1e-5f)
        // Later long frame (tickCount >= 2) must NOT rebase again; animation finishes on time.
        assertEquals(132f / 205f, clock.advance(1366L), 1e-5f)
        assertEquals(1f, clock.advance(1439L), 1e-6f)

        // Resetting for rapid-tap interruption cleanly restarts the single-shot guard.
        clock.reset()
        assertEquals(0f, clock.advance(2000L), 1e-6f)
        assertEquals(16f / 205f, clock.advance(2180L), 1e-5f)
        assertEquals(1f, clock.advance(2369L), 1e-6f)
    }
}
