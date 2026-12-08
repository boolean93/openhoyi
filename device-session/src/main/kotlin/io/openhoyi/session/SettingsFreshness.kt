package io.openhoyi.session

/** Conservative age policy; one firmware 1.1.3 capture has a 132-second settings interval. */
object SettingsFreshness {
    const val MAX_AGE_MS = 180_000L
    const val PROACTIVE_REFRESH_AGE_MS = 150_000L
    fun isFresh(receivedAtMs: Long?, nowMs: Long): Boolean =
        TelemetryFreshness.isFresh(receivedAtMs, nowMs, MAX_AGE_MS)
    fun needsProactiveRefresh(receivedAtMs: Long?, nowMs: Long): Boolean {
        if (receivedAtMs == null || nowMs < receivedAtMs) return false
        val age = nowMs - receivedAtMs
        return age in PROACTIVE_REFRESH_AGE_MS..MAX_AGE_MS
    }
}
