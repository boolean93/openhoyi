package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparationWatchdog

/**
 * Pure state machine governing P0-3 background preheat 3-minute safety grace period,
 * 10-minute total watchdog boundary, and two-step accidental-cancel guard.
 */
internal object StudioPreheatBackgroundPolicy {
    const val BACKGROUND_GRACE_MS: Long = 180_000L
    const val MAX_PREHEAT_DURATION_MS: Long = BrewPreparationWatchdog.TIMEOUT_MS
    const val TWO_STEP_ARM_TIMEOUT_MS: Long = 2_500L
}

/** Tracks process-background grace window for active Studio preheat. */
internal class StudioPreheatBackgroundGuard(
    private val graceDurationProvider: () -> Long = { StudioPreheatBackgroundPolicy.BACKGROUND_GRACE_MS },
) {
    enum class NotificationState {
        NONE,
        ACTIVE_PROGRESS,
        STOPPED_BY_GRACE,
        STOPPED_BY_WATCHDOG,
    }

    data class Decision(
        val scheduleGraceMs: Long? = null,
        val cancelGraceTimer: Boolean = false,
        val triggerGraceTimeoutStop: Boolean = false,
        val notificationState: NotificationState = NotificationState.NONE,
    )

    private var backgroundedAtMs: Long? = null
    private var stoppedNotice: NotificationState = NotificationState.NONE

    val isInBackgroundGrace: Boolean get() = backgroundedAtMs != null

    fun onVisibilityChanged(visible: Boolean, preheatActive: Boolean, nowMs: Long): Decision {
        if (visible) {
            backgroundedAtMs = null
            val notice = stoppedNotice
            stoppedNotice = NotificationState.NONE
            return Decision(
                cancelGraceTimer = true,
                notificationState = if (notice != NotificationState.NONE) NotificationState.NONE else NotificationState.NONE,
            )
        }
        if (!preheatActive) {
            backgroundedAtMs = null
            return Decision(cancelGraceTimer = true, notificationState = stoppedNotice)
        }
        stoppedNotice = NotificationState.NONE
        val started = backgroundedAtMs ?: nowMs.also { backgroundedAtMs = it }
        val graceMs = graceDurationProvider().coerceAtLeast(1L)
        val remaining = (started + graceMs - nowMs).coerceAtLeast(0L)
        return if (remaining == 0L) {
            backgroundedAtMs = null
            stoppedNotice = NotificationState.STOPPED_BY_GRACE
            Decision(
                cancelGraceTimer = true,
                triggerGraceTimeoutStop = true,
                notificationState = NotificationState.STOPPED_BY_GRACE,
            )
        } else {
            Decision(
                scheduleGraceMs = remaining,
                notificationState = NotificationState.ACTIVE_PROGRESS,
            )
        }
    }

    fun onPreheatStateChanged(visible: Boolean, preheatActive: Boolean, nowMs: Long): Decision {
        if (preheatActive) {
            stoppedNotice = NotificationState.NONE
            return if (!visible) {
                onVisibilityChanged(visible = false, preheatActive = true, nowMs = nowMs)
            } else {
                backgroundedAtMs = null
                Decision(cancelGraceTimer = true, notificationState = NotificationState.NONE)
            }
        }
        backgroundedAtMs = null
        return Decision(cancelGraceTimer = true, notificationState = stoppedNotice)
    }

    fun onGraceTimerFired(visible: Boolean, preheatActive: Boolean, nowMs: Long): Decision {
        if (visible || !preheatActive) {
            backgroundedAtMs = null
            return Decision(cancelGraceTimer = true, notificationState = NotificationState.NONE)
        }
        val started = backgroundedAtMs ?: return Decision(cancelGraceTimer = true, notificationState = NotificationState.NONE)
        val graceMs = graceDurationProvider().coerceAtLeast(1L)
        val remaining = (started + graceMs - nowMs).coerceAtLeast(0L)
        if (remaining > 0L) {
            return Decision(scheduleGraceMs = remaining, notificationState = NotificationState.ACTIVE_PROGRESS)
        }
        backgroundedAtMs = null
        stoppedNotice = NotificationState.STOPPED_BY_GRACE
        return Decision(
            cancelGraceTimer = true,
            triggerGraceTimeoutStop = true,
            notificationState = NotificationState.STOPPED_BY_GRACE,
        )
    }

    fun onWatchdogExpired(visible: Boolean): Decision {
        backgroundedAtMs = null
        stoppedNotice = if (visible) NotificationState.NONE else NotificationState.STOPPED_BY_WATCHDOG
        return Decision(
            cancelGraceTimer = true,
            notificationState = stoppedNotice,
        )
    }

    fun reset() {
        backgroundedAtMs = null
        stoppedNotice = NotificationState.NONE
    }
}

/**
 * Two-step anti-misclick cancel controller:
 * First tap arms for 2.5 seconds ("确认停止？"); second tap within the window confirms cancel.
 */
internal class TwoStepCancelController(
    private val armTimeoutMs: Long = StudioPreheatBackgroundPolicy.TWO_STEP_ARM_TIMEOUT_MS,
) {
    enum class Outcome { ARMED, CONFIRMED }

    private var armedAtMs: Long? = null

    fun isArmed(nowMs: Long): Boolean {
        val at = armedAtMs ?: return false
        if (nowMs < at || nowMs - at >= armTimeoutMs) {
            armedAtMs = null
            return false
        }
        return true
    }

    fun tap(nowMs: Long): Outcome {
        if (isArmed(nowMs)) {
            armedAtMs = null
            return Outcome.CONFIRMED
        }
        armedAtMs = nowMs
        return Outcome.ARMED
    }

    fun remainingMs(nowMs: Long): Long {
        val at = armedAtMs ?: return 0L
        if (nowMs < at) return 0L
        return (at + armTimeoutMs - nowMs).coerceAtLeast(0L)
    }

    fun reset() {
        armedAtMs = null
    }
}
