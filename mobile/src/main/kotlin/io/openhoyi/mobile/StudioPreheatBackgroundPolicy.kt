package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparationWatchdog

/**
 * Pure state machine governing P0-3 background preheat 3-minute safety grace period
 * and 10-minute total watchdog boundary.
 */
internal object StudioPreheatBackgroundPolicy {
    const val BACKGROUND_GRACE_MS: Long = 180_000L
    const val MAX_PREHEAT_DURATION_MS: Long = BrewPreparationWatchdog.TIMEOUT_MS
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
            stoppedNotice = NotificationState.NONE
            return Decision(
                cancelGraceTimer = true,
                notificationState = NotificationState.NONE,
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
 * Pure delivery gate matching `MobileService.updateSafetyNotification()`:
 * detached (`!running`), pure Mock (`mock != null`), and unposted instances must
 * never look up platform `NotificationManager` just to cancel a non-existent notification.
 */
internal object StudioPreheatNotificationGate {
    enum class Action { NONE, POST, CANCEL }

    fun decide(
        running: Boolean,
        mockMode: Boolean,
        state: StudioPreheatBackgroundGuard.NotificationState,
        currentlyPosted: Boolean,
        hasActiveContent: Boolean,
    ): Action {
        if (mockMode) {
            return if (currentlyPosted) Action.CANCEL else Action.NONE
        }
        if (state == StudioPreheatBackgroundGuard.NotificationState.NONE) {
            return if (currentlyPosted) Action.CANCEL else Action.NONE
        }
        if (!running) {
            return if (currentlyPosted && state == StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS) {
                Action.CANCEL
            } else {
                Action.NONE
            }
        }
        if (state == StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS && !hasActiveContent) {
            return if (currentlyPosted) Action.CANCEL else Action.NONE
        }
        return Action.POST
    }

    fun shouldCancel(currentlyPosted: Boolean): Boolean = currentlyPosted
}
