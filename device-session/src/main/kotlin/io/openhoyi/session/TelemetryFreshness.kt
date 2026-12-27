package io.openhoyi.session

/** Monotonic sample-age qualification, separate from elapsed transaction timers. */
object TelemetryFreshness {
    const val DEFAULT_MAX_AGE_MS: Long = 1500L

    fun isFresh(atMs: Long?, nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Boolean =
        atMs != null && atMs >= 0 && nowMs >= atMs && maxAgeMs >= 0 &&
            nowMs - atMs <= maxAgeMs
}
