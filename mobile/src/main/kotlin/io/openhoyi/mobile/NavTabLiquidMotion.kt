package io.openhoyi.mobile

import kotlin.math.abs

/**
 * Pure-Kotlin physics and symmetric soft-stretch RoundRect geometry for the navigation tab capsule
 * ("Plan 2 · Symmetric Soft-Stretch", 245ms: pure RoundRect with original corner radii, symmetric
 * cross-axis breathing squeeze, zero landing plump/overshoot, and single-shot first-frame stall
 * rebasing).
 */
internal object NavTabLiquidMotion {
    const val DURATION_MS = 245L
    const val LEAD_PHASE_END = 0.84f

    const val LEAD_X1 = 0.22f
    const val LEAD_Y1 = 0.52f
    const val LEAD_X2 = 0.16f
    const val LEAD_Y2 = 1.00f

    const val TRAIL_X1 = 0.34f
    const val TRAIL_Y1 = 0.12f
    const val TRAIL_X2 = 0.18f
    const val TRAIL_Y2 = 1.00f

    const val RAIL_MAX_STRETCH_DP = 11f
    const val RAIL_CROSS_SQUEEZE_DP = 4.6f

    const val BOTTOM_MAX_STRETCH_DP = 10f
    const val BOTTOM_CROSS_SQUEEZE_DP = 3.4f

    const val FIRST_FRAME_STALL_THRESHOLD_MS = 32L
    const val FIRST_FRAME_REBASE_STEP_MS = 16L

    /**
     * Animation progress clock with single-shot first-frame stall rebasing:
     * if VSYNC #1 cold traversal blocks longer than [stallThresholdMs] (e.g. cold Fragment layout),
     * rebases the start anchor ONCE to `now - rebaseStepMs` so the 245ms motion plays smoothly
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

    /** Evaluates CSS / Android PathInterpolator cubic-bezier(x1, y1, x2, y2) at x = t in [0, 1]. */
    fun evalCubicBezier(t: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val ax = 3f * x1 - 3f * x2 + 1f
        val bx = 3f * x2 - 6f * x1
        val cx = 3f * x1
        fun sampleX(u: Float) = ((ax * u + bx) * u + cx) * u
        fun sampleDX(u: Float) = (3f * ax * u + 2f * bx) * u + cx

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
     * Resolves the real-time RoundRect corner radius `r`, strictly preserving the original system:
     * - Studio RAIL: `min(liveBounds.width, liveBounds.height) * 0.5f` (full semicircle on every frame).
     * - Studio BOTTOM: `min(14dp, min(w, h) * 0.5f)`.
     * - Classic RAIL / BOTTOM: `min(10dp, min(w, h) * 0.5f)`.
     */
    fun resolveCornerRadiusPx(
        mode: TaskNavigationMode,
        studio: Boolean,
        liveBounds: Bounds,
        bottomRadiusDp: Float,
        classicRadiusDp: Float,
        density: Float,
    ): Float {
        val safeDensity = density.coerceAtLeast(0.5f)
        val halfMin = minOf(liveBounds.width, liveBounds.height) * 0.5f
        if (halfMin <= 0f) return 0f
        return when {
            studio && mode == TaskNavigationMode.RAIL -> halfMin
            studio -> minOf(bottomRadiusDp * safeDensity, halfMin)
            else -> minOf(classicRadiusDp * safeDensity, halfMin)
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
                TaskNavigationMode.RAIL -> to.top >= from.top
                TaskNavigationMode.BOTTOM -> to.left >= from.left
            }
            return FrameState(bounds = to, elongation = 0f, movingForward = forward)
        }
        val pLead = leadProgress(raw, leadEasing)
        val pTrail = trailProgress(raw, trailEasing)

        return when (mode) {
            TaskNavigationMode.RAIL -> {
                val targetH = to.height
                val targetW = to.width
                val maxStretch = RAIL_MAX_STRETCH_DP * safeDensity
                val squeeze = RAIL_CROSS_SQUEEZE_DP * safeDensity
                val movingDown = to.top >= from.top
                val minH = lerp(minOf(from.height, targetH), targetH, pLead)
                val maxH = maxOf(targetH + maxStretch, lerp(from.height, targetH + maxStretch, pTrail))

                val top: Float
                val bottom: Float
                if (movingDown) {
                    val leadBottom = lerp(from.bottom, to.bottom, pLead)
                    val rawTop = lerp(from.top, to.top, pTrail)
                    val curH = (leadBottom - rawTop).coerceIn(minH, maxH)
                    top = leadBottom - curH
                    bottom = leadBottom
                } else {
                    val leadTop = lerp(from.top, to.top, pLead)
                    val rawBottom = lerp(from.bottom, to.bottom, pTrail)
                    val curH = (rawBottom - leadTop).coerceIn(minH, maxH)
                    top = leadTop
                    bottom = leadTop + curH
                }

                val curH = bottom - top
                val elong = if (maxStretch > 0f) ((curH - targetH) / maxStretch).coerceIn(0f, 1f) else 0f
                // Recover unsqueezed starting width so mid-flight interruptions and different-width
                // Studio rail pills (e.g. Open/HOYI <-> 曲线) stay C0-continuous with zero frame-0 pop.
                val startElong = if (maxStretch > 0f) ((from.height - targetH) / maxStretch).coerceIn(0f, 1f) else 0f
                val fromBaseW = from.width + squeeze * startElong
                val baseW = lerp(fromBaseW, targetW, pLead)
                val curW = (baseW - squeeze * elong).coerceAtLeast(1f)
                val cx = lerp(from.centerX, to.centerX, pLead)
                val bounds = Bounds(cx - curW * 0.5f, top, cx + curW * 0.5f, bottom)
                FrameState(bounds = bounds, elongation = elong, movingForward = movingDown)
            }

            TaskNavigationMode.BOTTOM -> {
                val targetW = to.width
                val targetH = to.height
                val maxStretch = BOTTOM_MAX_STRETCH_DP * safeDensity
                val squeeze = BOTTOM_CROSS_SQUEEZE_DP * safeDensity
                val movingRight = to.left >= from.left
                val minW = lerp(minOf(from.width, targetW), targetW, pLead)
                val maxW = maxOf(targetW + maxStretch, lerp(from.width, targetW + maxStretch, pTrail))

                val left: Float
                val right: Float
                if (movingRight) {
                    val leadRight = lerp(from.right, to.right, pLead)
                    val rawLeft = lerp(from.left, to.left, pTrail)
                    val curW = (leadRight - rawLeft).coerceIn(minW, maxW)
                    left = leadRight - curW
                    right = leadRight
                } else {
                    val leadLeft = lerp(from.left, to.left, pLead)
                    val rawRight = lerp(from.right, to.right, pTrail)
                    val curW = (rawRight - leadLeft).coerceIn(minW, maxW)
                    left = leadLeft
                    right = leadLeft + curW
                }

                val curW = right - left
                val elong = if (maxStretch > 0f) ((curW - targetW) / maxStretch).coerceIn(0f, 1f) else 0f
                val startElong = if (maxStretch > 0f) ((from.width - targetW) / maxStretch).coerceIn(0f, 1f) else 0f
                val fromBaseH = from.height + squeeze * startElong
                val baseH = lerp(fromBaseH, targetH, pLead)
                val curH = (baseH - squeeze * elong).coerceAtLeast(1f)
                val cy = lerp(from.centerY, to.centerY, pLead)
                val bounds = Bounds(left, cy - curH * 0.5f, right, cy + curH * 0.5f)
                FrameState(bounds = bounds, elongation = elong, movingForward = movingRight)
            }
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction
}
