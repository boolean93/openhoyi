package io.openhoyi.session

/**
 * Connection-scoped settings validity: firmware does not broadcast periodic 0x83 reports while idle.
 * Owners must clear settings and timestamps on disconnect/replacement, and every write still requires
 * a post-write 0x83 confirmation.
 */
object SettingsFreshness {
    const val MAX_AGE_MS = 180_000L
    fun isFresh(receivedAtMs: Long?, nowMs: Long): Boolean =
        receivedAtMs != null && receivedAtMs >= 0 && nowMs >= receivedAtMs
}
