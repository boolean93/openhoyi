package io.openhoyi.mobile

import android.graphics.Path
import android.graphics.RectF
import kotlin.math.abs

/**
 * Pure-Kotlin physics and G1-continuous teardrop geometry for the navigation tab capsule
 * ("Light Mercury Brake", 205ms: in-flight streamlined waist with zero landing plump/overshoot).
 */
internal object NavTabLiquidMotion {
    const val DURATION_MS = 205L
    const val LEAD_PHASE_END = 0.74f

    const val LEAD_X1 = 0.12f
    const val LEAD_Y1 = 0.94f
    const val LEAD_X2 = 0.18f
    const val LEAD_Y2 = 1.00f

    const val TRAIL_X1 = 0.34f
    const val TRAIL_Y1 = 0.06f
    const val TRAIL_X2 = 0.18f
    const val TRAIL_Y2 = 1.00f

    const val RAIL_MAX_STRETCH_DP = 19f
    const val BOTTOM_MAX_STRETCH_DP = 16f

    const val RAIL_HEAD_INSET_DP = 1.2f
    const val RAIL_TAIL_INSET_DP = 7.5f
    const val RAIL_NECK_INSET_DP = 5.8f

    const val BOTTOM_HEAD_INSET_DP = 0.8f
    const val BOTTOM_TAIL_INSET_DP = 4.4f
    const val BOTTOM_NECK_INSET_DP = 3.5f

    const val NECK_RATIO_FORWARD = 0.42f
    const val NECK_RATIO_BACKWARD = 0.58f

    const val MIN_WAIST_SPAN_DP = 1.5f
    const val RAIL_SMOOTH_EDGE0_DP = 2.5f
    const val RAIL_SMOOTH_EDGE1_DP = 14f
    const val BOTTOM_SMOOTH_EDGE0_DP = 3f
    const val BOTTOM_SMOOTH_EDGE1_DP = 16f

    const val FIRST_FRAME_STALL_THRESHOLD_MS = 32L
    const val FIRST_FRAME_REBASE_STEP_MS = 16L

    private const val ELONGATION_EPSILON = 1e-4f

    /**
     * Animation progress clock with single-shot first-frame stall rebasing:
     * if VSYNC #1 cold traversal blocks longer than [stallThresholdMs] (e.g. cold Fragment layout),
     * rebases the start anchor ONCE to `now - rebaseStepMs` so the 205ms motion plays smoothly
     * instead of jumping to completion. Warm 16ms frames and subsequent ticks are untouched.
     */
    class AnimationClock(
        private val durationMs: Long = DURATION_MS,
        private val stallThresholdMs: Long = FIRST_FRAME_STALL_THRESHOLD_MS,
        private val rebaseStepMs: Long = FIRST_FRAME_REBASE_STEP_MS,
    ) {
        private var started = false
        private var startTimeMs = 0L
        private var tickCount = 0

        fun reset() {
            started = false
            startTimeMs = 0L
            tickCount = 0
        }

        fun advance(nowMs: Long): Float {
            if (durationMs <= 0L) return 1f
            if (!started) {
                started = true
                startTimeMs = nowMs
                tickCount = 0
                return 0f
            }
            tickCount++
            var elapsed = (nowMs - startTimeMs).coerceAtLeast(0L)
            if (tickCount == 1 && elapsed > stallThresholdMs) {
                startTimeMs = nowMs - rebaseStepMs
                elapsed = rebaseStepMs
            }
            return (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        }
    }

    data class Bounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
        val isEmpty: Boolean get() = right <= left || bottom <= top

        fun intersects(other: Bounds): Boolean =
            !isEmpty && !other.isEmpty &&
                left < other.right && right > other.left &&
                top < other.bottom && bottom > other.top
    }

    data class FrameState(
        val bounds: Bounds,
        val elongation: Float,
        val movingForward: Boolean,
    )

    sealed interface Contour {
        data class RoundedRect(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val radius: Float,
        ) : Contour

        data class VerticalTeardrop(
            val cx: Float,
            val top: Float,
            val bottom: Float,
            val y1: Float,
            val yNeck: Float,
            val y2: Float,
            val hwTop: Float,
            val hwNeck: Float,
            val hwBot: Float,
            val rTop: Float,
            val rBot: Float,
            val smoothFactor: Float,
        ) : Contour

        data class HorizontalTeardrop(
            val cy: Float,
            val left: Float,
            val right: Float,
            val x1: Float,
            val xNeck: Float,
            val x2: Float,
            val hhLeft: Float,
            val hhNeck: Float,
            val hhRight: Float,
            val rLeft: Float,
            val rRight: Float,
            val smoothFactor: Float,
        ) : Contour
    }

    fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Evaluates CSS / Android PathInterpolator cubic-bezier(x1, y1, x2, y2) at x = t in [0, 1]. */
    fun evalCubicBezier(t: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val ax = 3f * x1 - 3f * x2 + 1f
        val bx = 3f * x2 - 6f * x1
        val cx = 3f * x1
        fun sampleX(u: Float) = ((ax * u + bx) * u + cx) * u
        fun sampleDX(u: Float) = (3f * ax * u + 2f * bx) * u + cx

        // Newton-Raphson first, falling back to bisection for guaranteed convergence.
        var u = t
        for (i in 0 until 8) {
            val err = sampleX(u) - t
            if (abs(err) < 1e-6f) break
            val d = sampleDX(u)
            if (abs(d) < 1e-6f) break
            val next = u - err / d
            if (next < 0f || next > 1f) break
            u = next
        }
        if (abs(sampleX(u) - t) > 1e-5f) {
            var lo = 0f
            var hi = 1f
            u = t
            repeat(24) {
                val x = sampleX(u)
                if (x < t) lo = u else hi = u
                u = (lo + hi) * 0.5f
            }
        }
        val ay = 3f * y1 - 3f * y2 + 1f
        val by = 3f * y2 - 6f * y1
        val cy = 3f * y1
        return ((ay * u + by) * u + cy) * u
    }

    fun evalLeadCubic(t: Float): Float = evalCubicBezier(t, LEAD_X1, LEAD_Y1, LEAD_X2, LEAD_Y2)

    fun evalTrailCubic(t: Float): Float = evalCubicBezier(t, TRAIL_X1, TRAIL_Y1, TRAIL_X2, TRAIL_Y2)

    fun leadProgress(raw: Float, leadEasing: (Float) -> Float = ::evalLeadCubic): Float {
        val tLead = (raw.coerceIn(0f, 1f) / LEAD_PHASE_END).coerceIn(0f, 1f)
        return leadEasing(tLead).coerceIn(0f, 1f)
    }

    fun trailProgress(raw: Float, trailEasing: (Float) -> Float = ::evalTrailCubic): Float =
        trailEasing(raw.coerceIn(0f, 1f)).coerceIn(0f, 1f)

    /**
     * Resolves the capsule corner radius ceiling `maxR`:
     * - Studio RAIL: `targetBounds.height / 2f` (full capsule at rest, fixed cap radius in flight so waist span stays clean).
     * - Studio BOTTOM: aligns with existing `TaskShellVisualStyle` bottom radius (`bottomRadiusDp`).
     * - Classic RAIL / BOTTOM: aligns with existing `TaskShellVisualStyle` radius (`classicRadiusDp`, 10dp).
     */
    fun resolveMaxCornerRadiusPx(
        mode: TaskNavigationMode,
        studio: Boolean,
        targetBounds: Bounds,
        bottomRadiusDp: Float,
        classicRadiusDp: Float,
        density: Float,
    ): Float {
        val safeDensity = density.coerceAtLeast(0.5f)
        return when {
            studio && mode == TaskNavigationMode.RAIL -> targetBounds.height * 0.5f
            studio -> bottomRadiusDp * safeDensity
            else -> classicRadiusDp * safeDensity
        }.coerceAtLeast(0f)
    }

    fun evaluateFrame(
        mode: TaskNavigationMode,
        from: Bounds,
        to: Bounds,
        rawProgress: Float,
        density: Float,
        leadEasing: (Float) -> Float = ::evalLeadCubic,
        trailEasing: (Float) -> Float = ::evalTrailCubic,
    ): FrameState {
        val raw = rawProgress.coerceIn(0f, 1f)
        val safeDensity = density.coerceAtLeast(0.5f)
        if (raw >= 1f) {
            val forward = when (mode) {
                TaskNavigationMode.RAIL -> to.centerY >= from.centerY
                TaskNavigationMode.BOTTOM -> to.centerX >= from.centerX
            }
            return FrameState(bounds = to, elongation = 0f, movingForward = forward)
        }
        val pLead = leadProgress(raw, leadEasing)
        val pTrail = trailProgress(raw, trailEasing)

        return when (mode) {
            TaskNavigationMode.RAIL -> {
                val targetH = to.height
                val maxStretch = RAIL_MAX_STRETCH_DP * safeDensity
                val deltaY = to.centerY - from.centerY
                val movingDown = deltaY >= 0f
                val minH = lerp(minOf(from.height, targetH), targetH, pLead)
                val maxH = maxOf(targetH + maxStretch, lerp(from.height, targetH + maxStretch, pTrail))

                val top: Float
                val bottom: Float
                if (movingDown) {
                    bottom = lerp(from.bottom, to.bottom, pLead)
                    val rawTop = lerp(from.top, to.top, pTrail)
                    val clampedH = (bottom - rawTop).coerceIn(minH, maxH)
                    top = bottom - clampedH
                } else {
                    top = lerp(from.top, to.top, pLead)
                    val rawBottom = lerp(from.bottom, to.bottom, pTrail)
                    val clampedH = (rawBottom - top).coerceIn(minH, maxH)
                    bottom = top + clampedH
                }

                val cx = lerp(from.centerX, to.centerX, pLead)
                val halfW = lerp(from.width, to.width, pLead) * 0.5f
                val bounds = Bounds(cx - halfW, top, cx + halfW, bottom)
                val elong = if (maxStretch > 0f) {
                    ((bounds.height - targetH) / maxStretch).coerceIn(0f, 1f)
                } else 0f
                FrameState(bounds = bounds, elongation = elong, movingForward = movingDown)
            }

            TaskNavigationMode.BOTTOM -> {
                val targetW = to.width
                val maxStretch = BOTTOM_MAX_STRETCH_DP * safeDensity
                val deltaX = to.centerX - from.centerX
                val movingRight = deltaX >= 0f
                val minW = lerp(minOf(from.width, targetW), targetW, pLead)
                val maxW = maxOf(targetW + maxStretch, lerp(from.width, targetW + maxStretch, pTrail))

                val left: Float
                val right: Float
                if (movingRight) {
                    right = lerp(from.right, to.right, pLead)
                    val rawLeft = lerp(from.left, to.left, pTrail)
                    val clampedW = (right - rawLeft).coerceIn(minW, maxW)
                    left = right - clampedW
                } else {
                    left = lerp(from.left, to.left, pLead)
                    val rawRight = lerp(from.right, to.right, pTrail)
                    val clampedW = (rawRight - left).coerceIn(minW, maxW)
                    right = left + clampedW
                }

                val cy = lerp(from.centerY, to.centerY, pLead)
                val halfH = lerp(from.height, to.height, pLead) * 0.5f
                val bounds = Bounds(left, cy - halfH, right, cy + halfH)
                val elong = if (maxStretch > 0f) {
                    ((bounds.width - targetW) / maxStretch).coerceIn(0f, 1f)
                } else 0f
                FrameState(bounds = bounds, elongation = elong, movingForward = movingRight)
            }
        }
    }

    fun buildContour(
        mode: TaskNavigationMode,
        frame: FrameState,
        maxCornerRadiusPx: Float,
        density: Float,
    ): Contour {
        val b = frame.bounds
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeMaxR = maxCornerRadiusPx.coerceAtLeast(0f)
        if (b.isEmpty) {
            return Contour.RoundedRect(b.left, b.top, b.right, b.bottom, 0f)
        }
        val elong = frame.elongation.coerceIn(0f, 1f)
        if (elong <= ELONGATION_EPSILON) {
            val r = minOf(safeMaxR, b.width * 0.5f, b.height * 0.5f)
            return Contour.RoundedRect(b.left, b.top, b.right, b.bottom, r)
        }

        val minSpanPx = MIN_WAIST_SPAN_DP * safeDensity
        return when (mode) {
            TaskNavigationMode.RAIL -> {
                val hw = b.width * 0.5f
                val headHW = (hw - RAIL_HEAD_INSET_DP * safeDensity * elong).coerceAtLeast(1f)
                val tailHW = (hw - RAIL_TAIL_INSET_DP * safeDensity * elong).coerceAtLeast(1f)
                val rawNeckHW = (hw - RAIL_NECK_INSET_DP * safeDensity * elong).coerceAtLeast(1f)
                val rawHwTop = if (frame.movingForward) tailHW else headHW
                val rawHwBot = if (frame.movingForward) headHW else tailHW
                val avgHW = (rawHwTop + rawHwBot) * 0.5f
                val halfH = b.height * 0.5f

                val rTop0 = minOf(safeMaxR, rawHwTop, halfH)
                val rBot0 = minOf(safeMaxR, rawHwBot, halfH)
                val span0 = b.height - rTop0 - rBot0
                if (span0 < minSpanPx) {
                    val r = minOf(safeMaxR, avgHW, halfH)
                    return Contour.RoundedRect(b.centerX - avgHW, b.top, b.centerX + avgHW, b.bottom, r)
                }

                val smoothS = smoothstep(
                    RAIL_SMOOTH_EDGE0_DP * safeDensity,
                    RAIL_SMOOTH_EDGE1_DP * safeDensity,
                    span0,
                )
                val hwTop = avgHW + (rawHwTop - avgHW) * smoothS
                val hwBot = avgHW + (rawHwBot - avgHW) * smoothS
                val hwNeck = avgHW + (rawNeckHW - avgHW) * smoothS
                val rTop = minOf(safeMaxR, hwTop, halfH)
                val rBot = minOf(safeMaxR, hwBot, halfH)
                val y1 = b.top + rTop
                val y2 = b.bottom - rBot
                val span = y2 - y1
                if (span < minSpanPx) {
                    val r = minOf(safeMaxR, avgHW, halfH)
                    return Contour.RoundedRect(b.centerX - avgHW, b.top, b.centerX + avgHW, b.bottom, r)
                }

                val neckRatio = if (frame.movingForward) NECK_RATIO_FORWARD else NECK_RATIO_BACKWARD
                val yNeck = y1 + span * neckRatio
                Contour.VerticalTeardrop(
                    cx = b.centerX,
                    top = b.top,
                    bottom = b.bottom,
                    y1 = y1,
                    yNeck = yNeck,
                    y2 = y2,
                    hwTop = hwTop,
                    hwNeck = hwNeck,
                    hwBot = hwBot,
                    rTop = rTop,
                    rBot = rBot,
                    smoothFactor = smoothS,
                )
            }

            TaskNavigationMode.BOTTOM -> {
                val hh = b.height * 0.5f
                val headHH = (hh - BOTTOM_HEAD_INSET_DP * safeDensity * elong).coerceAtLeast(1f)
                val tailHH = (hh - BOTTOM_TAIL_INSET_DP * safeDensity * elong).coerceAtLeast(1f)
                val rawNeckHH = (hh - BOTTOM_NECK_INSET_DP * safeDensity * elong).coerceAtLeast(1f)
                val rawHhLeft = if (frame.movingForward) tailHH else headHH
                val rawHhRight = if (frame.movingForward) headHH else tailHH
                val avgHH = (rawHhLeft + rawHhRight) * 0.5f
                val halfW = b.width * 0.5f

                val rLeft0 = minOf(safeMaxR, rawHhLeft, halfW)
                val rRight0 = minOf(safeMaxR, rawHhRight, halfW)
                val span0 = b.width - rLeft0 - rRight0
                if (span0 < minSpanPx) {
                    val r = minOf(safeMaxR, avgHH, halfW)
                    return Contour.RoundedRect(b.left, b.centerY - avgHH, b.right, b.centerY + avgHH, r)
                }

                val smoothS = smoothstep(
                    BOTTOM_SMOOTH_EDGE0_DP * safeDensity,
                    BOTTOM_SMOOTH_EDGE1_DP * safeDensity,
                    span0,
                )
                val hhLeft = avgHH + (rawHhLeft - avgHH) * smoothS
                val hhRight = avgHH + (rawHhRight - avgHH) * smoothS
                val hhNeck = avgHH + (rawNeckHH - avgHH) * smoothS
                val rLeft = minOf(safeMaxR, hhLeft, halfW)
                val rRight = minOf(safeMaxR, hhRight, halfW)
                val x1 = b.left + rLeft
                val x2 = b.right - rRight
                val span = x2 - x1
                if (span < minSpanPx) {
                    val r = minOf(safeMaxR, avgHH, halfW)
                    return Contour.RoundedRect(b.left, b.centerY - avgHH, b.right, b.centerY + avgHH, r)
                }

                val neckRatio = if (frame.movingForward) NECK_RATIO_FORWARD else NECK_RATIO_BACKWARD
                val xNeck = x1 + span * neckRatio
                Contour.HorizontalTeardrop(
                    cy = b.centerY,
                    left = b.left,
                    right = b.right,
                    x1 = x1,
                    xNeck = xNeck,
                    x2 = x2,
                    hhLeft = hhLeft,
                    hhNeck = hhNeck,
                    hhRight = hhRight,
                    rLeft = rLeft,
                    rRight = rRight,
                    smoothFactor = smoothS,
                )
            }
        }
    }

    /** Writes [contour] into [outPath] as a single closed G1-continuous Android Path without allocation. */
    fun writeContourToPath(contour: Contour, outPath: Path, scratchRect: RectF) {
        outPath.rewind()
        when (contour) {
            is Contour.RoundedRect -> {
                if (contour.right <= contour.left || contour.bottom <= contour.top) return
                scratchRect.set(contour.left, contour.top, contour.right, contour.bottom)
                outPath.addRoundRect(scratchRect, contour.radius, contour.radius, Path.Direction.CW)
            }

            is Contour.VerticalTeardrop -> {
                val cx = contour.cx
                val top = contour.top
                val bottom = contour.bottom
                val y1 = contour.y1
                val yNeck = contour.yNeck
                val y2 = contour.y2
                val hwTop = contour.hwTop
                val hwNeck = contour.hwNeck
                val hwBot = contour.hwBot
                val rTop = contour.rTop
                val rBot = contour.rBot
                val dy1 = yNeck - y1
                val dy2 = y2 - yNeck

                // Start at top-left side tangent point and trace clockwise.
                outPath.moveTo(cx - hwTop, y1)
                if (rTop > 0f) {
                    scratchRect.set(cx - hwTop, top, cx - hwTop + 2f * rTop, top + 2f * rTop)
                    outPath.arcTo(scratchRect, 180f, 90f, false)
                    outPath.lineTo(cx + hwTop - rTop, top)
                    scratchRect.set(cx + hwTop - 2f * rTop, top, cx + hwTop, top + 2f * rTop)
                    outPath.arcTo(scratchRect, 270f, 90f, false)
                } else {
                    outPath.lineTo(cx + hwTop, top)
                }

                // Right wall: two G1-continuous cubics with vertical tangents at y1, yNeck, y2.
                outPath.cubicTo(
                    cx + hwTop, y1 + dy1 * 0.5f,
                    cx + hwNeck, yNeck - dy1 * 0.5f,
                    cx + hwNeck, yNeck,
                )
                outPath.cubicTo(
                    cx + hwNeck, yNeck + dy2 * 0.5f,
                    cx + hwBot, y2 - dy2 * 0.5f,
                    cx + hwBot, y2,
                )

                // Bottom cap.
                if (rBot > 0f) {
                    scratchRect.set(cx + hwBot - 2f * rBot, bottom - 2f * rBot, cx + hwBot, bottom)
                    outPath.arcTo(scratchRect, 0f, 90f, false)
                    outPath.lineTo(cx - hwBot + rBot, bottom)
                    scratchRect.set(cx - hwBot, bottom - 2f * rBot, cx - hwBot + 2f * rBot, bottom)
                    outPath.arcTo(scratchRect, 90f, 90f, false)
                } else {
                    outPath.lineTo(cx - hwBot, bottom)
                }

                // Left wall: mirror of right wall returning to (cx - hwTop, y1).
                outPath.cubicTo(
                    cx - hwBot, y2 - dy2 * 0.5f,
                    cx - hwNeck, yNeck + dy2 * 0.5f,
                    cx - hwNeck, yNeck,
                )
                outPath.cubicTo(
                    cx - hwNeck, yNeck - dy1 * 0.5f,
                    cx - hwTop, y1 + dy1 * 0.5f,
                    cx - hwTop, y1,
                )
                outPath.close()
            }

            is Contour.HorizontalTeardrop -> {
                val cy = contour.cy
                val left = contour.left
                val right = contour.right
                val x1 = contour.x1
                val xNeck = contour.xNeck
                val x2 = contour.x2
                val hhLeft = contour.hhLeft
                val hhNeck = contour.hhNeck
                val hhRight = contour.hhRight
                val rLeft = contour.rLeft
                val rRight = contour.rRight
                val dx1 = xNeck - x1
                val dx2 = x2 - xNeck

                // Start at top-left side tangent point and trace clockwise.
                outPath.moveTo(x1, cy - hhLeft)

                // Top wall: two G1-continuous cubics with horizontal tangents at x1, xNeck, x2.
                outPath.cubicTo(
                    x1 + dx1 * 0.5f, cy - hhLeft,
                    xNeck - dx1 * 0.5f, cy - hhNeck,
                    xNeck, cy - hhNeck,
                )
                outPath.cubicTo(
                    xNeck + dx2 * 0.5f, cy - hhNeck,
                    x2 - dx2 * 0.5f, cy - hhRight,
                    x2, cy - hhRight,
                )

                // Right cap.
                if (rRight > 0f) {
                    scratchRect.set(right - 2f * rRight, cy - hhRight, right, cy - hhRight + 2f * rRight)
                    outPath.arcTo(scratchRect, 270f, 90f, false)
                    outPath.lineTo(right, cy + hhRight - rRight)
                    scratchRect.set(right - 2f * rRight, cy + hhRight - 2f * rRight, right, cy + hhRight)
                    outPath.arcTo(scratchRect, 0f, 90f, false)
                } else {
                    outPath.lineTo(right, cy + hhRight)
                }

                // Bottom wall: mirror of top wall returning to (x1, cy + hhLeft).
                outPath.cubicTo(
                    x2 - dx2 * 0.5f, cy + hhRight,
                    xNeck + dx2 * 0.5f, cy + hhNeck,
                    xNeck, cy + hhNeck,
                )
                outPath.cubicTo(
                    xNeck - dx1 * 0.5f, cy + hhNeck,
                    x1 + dx1 * 0.5f, cy + hhLeft,
                    x1, cy + hhLeft,
                )

                // Left cap.
                if (rLeft > 0f) {
                    scratchRect.set(left, cy + hhLeft - 2f * rLeft, left + 2f * rLeft, cy + hhLeft)
                    outPath.arcTo(scratchRect, 90f, 90f, false)
                    outPath.lineTo(left, cy - hhLeft + rLeft)
                    scratchRect.set(left, cy - hhLeft, left + 2f * rLeft, cy - hhLeft + 2f * rLeft)
                    outPath.arcTo(scratchRect, 180f, 90f, false)
                } else {
                    outPath.lineTo(left, cy - hhLeft)
                }
                outPath.close()
            }
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction
}
