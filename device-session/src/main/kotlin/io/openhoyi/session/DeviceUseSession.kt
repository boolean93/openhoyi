package io.openhoyi.session

/** Timing defaults require real tablet tuning; never a connection/command authorization. */
object AutoConnectTiming {
    const val NEW_SESSION_MS = 5 * 60_000L
    const val MANUAL_DISCONNECT_PAUSE_MS = 5 * 60_000L
    const val SCAN_MS = 5_000L
    const val FAST_PHASE_MS = 60_000L
    const val FAST_INTERVAL_MS = 10_000L
    const val WAIT_INTERVAL_MS = 30_000L
}

/** Persist the last interactive heartbeat and disconnect timestamps: process death must not erase
 * a recent pause, and a manual-disconnect pause expires after MANUAL_DISCONNECT_PAUSE_MS from
 * disconnect regardless of foreground/background transitions. Same-boot elapsed time is
 * authoritative. Reboot or invalid clocks clears pauses / starts a new session, retaining
 * permanent preferences and credential blocks outside this object. */
class DeviceUseSession(var saved: Saved? = null) {
    data class Stamp(val elapsed: Long, val wall: Long, val boot: Int)
    data class Saved(
        val id: Long,
        val stamp: Stamp,
        val coffeePaused: Boolean,
        val scalePaused: Boolean,
        val coffeePausedAtElapsed: Long? = null,
        val scalePausedAtElapsed: Long? = null,
    )
    private var interactive = false

    private fun pauseExpired(paused: Boolean, pausedAtElapsed: Long?, current: Saved, now: Stamp): Boolean {
        if (!paused) return false
        if (current.stamp.boot != now.boot) return true
        val started = pausedAtElapsed ?: current.stamp.elapsed
        return now.elapsed < started || now.elapsed - started >= AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS
    }

    /** Clears any manual-disconnect pause that has reached MANUAL_DISCONNECT_PAUSE_MS since disconnect. */
    fun expirePauses(now: Stamp): Boolean {
        val current = saved ?: return false
        val clearCoffee = pauseExpired(current.coffeePaused, current.coffeePausedAtElapsed, current, now)
        val clearScale = pauseExpired(current.scalePaused, current.scalePausedAtElapsed, current, now)
        if (!clearCoffee && !clearScale) return false
        saved = current.copy(
            coffeePaused = if (clearCoffee) false else current.coffeePaused,
            scalePaused = if (clearScale) false else current.scalePaused,
            coffeePausedAtElapsed = if (clearCoffee) null else current.coffeePausedAtElapsed,
            scalePausedAtElapsed = if (clearScale) null else current.scalePausedAtElapsed,
        )
        return true
    }

    /** Remaining milliseconds until the role's manual-disconnect pause expires, or null if not paused. */
    fun remainingPauseMs(role: DeviceRole, now: Stamp): Long? {
        val current = saved ?: return null
        val paused = if (role == DeviceRole.COFFEE) current.coffeePaused else current.scalePaused
        if (!paused) return null
        if (current.stamp.boot != now.boot) return 0L
        val started = (if (role == DeviceRole.COFFEE) current.coffeePausedAtElapsed else current.scalePausedAtElapsed)
            ?: current.stamp.elapsed
        if (now.elapsed < started) return 0L
        return (AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS - (now.elapsed - started)).coerceAtLeast(0L)
    }

    fun visibility(visible: Boolean, now: Stamp): Boolean {
        val old = saved
        val gap = old?.let {
            if (it.stamp.boot == now.boot && now.elapsed >= it.stamp.elapsed)
                now.elapsed - it.stamp.elapsed else null
        }
        val fresh = visible && !interactive && (old == null || gap == null || gap >= AutoConnectTiming.NEW_SESSION_MS)
        saved = if (fresh) Saved((old?.id ?: 0) + 1, now, false, false, null, null)
            else old?.let {
                val clearCoffee = pauseExpired(it.coffeePaused, it.coffeePausedAtElapsed, it, now)
                val clearScale = pauseExpired(it.scalePaused, it.scalePausedAtElapsed, it, now)
                it.copy(
                    stamp = if (interactive || visible) now else it.stamp,
                    coffeePaused = if (clearCoffee) false else it.coffeePaused,
                    scalePaused = if (clearScale) false else it.scalePaused,
                    coffeePausedAtElapsed = if (clearCoffee) null else it.coffeePausedAtElapsed,
                    scalePausedAtElapsed = if (clearScale) null else it.scalePausedAtElapsed,
                )
            }
        interactive = visible
        return fresh
    }

    fun pause(role: DeviceRole, paused: Boolean, now: Stamp? = null) {
        val current = saved
        if (current == null) {
            if (paused && now != null) {
                saved = Saved(
                    id = 1,
                    stamp = now,
                    coffeePaused = role == DeviceRole.COFFEE,
                    scalePaused = role == DeviceRole.BOOKOO,
                    coffeePausedAtElapsed = if (role == DeviceRole.COFFEE) now.elapsed else null,
                    scalePausedAtElapsed = if (role == DeviceRole.BOOKOO) now.elapsed else null,
                )
            }
            return
        }
        val started = if (paused) (now?.elapsed ?: current.stamp.elapsed) else null
        saved = if (role == DeviceRole.COFFEE) {
            current.copy(stamp = now ?: current.stamp, coffeePaused = paused, coffeePausedAtElapsed = started)
        } else {
            current.copy(stamp = now ?: current.stamp, scalePaused = paused, scalePausedAtElapsed = started)
        }
    }
}
