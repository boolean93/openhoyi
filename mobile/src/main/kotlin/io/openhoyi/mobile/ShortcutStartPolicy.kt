package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation

/** Local shortcut behavior only. No stored permission can bypass the service's start gates. */
internal object ShortcutStartPolicy {
    const val PREFERENCES = "shortcut_start"
    const val DIRECT_START = "direct_start"
    const val REQUEST_LIFETIME_MS = 5_000L

    enum class PreferenceSource { PRESETS, CURVES, DEVICES }

    /** Only device binding / auto-connect target keys may invalidate an active shortcut start or preheat. */
    val DEVICE_START_TARGET_KEYS: Set<String> = setOf(
        "coffee",
        "scale",
        "scaleProtocol",
        "coffeeAutoEnabled",
        "scaleAutoEnabled",
    )

    fun shouldRevokeForPreferenceChange(source: PreferenceSource, key: String?): Boolean = when (source) {
        PreferenceSource.PRESETS, PreferenceSource.CURVES -> true
        PreferenceSource.DEVICES -> key == null || key in DEVICE_START_TARGET_KEYS
    }

    data class Preference(val directStart: Boolean = true) {
        val startsOnTap get() = directStart
        fun choose(directStart: Boolean) = Preference(directStart)
    }
}

/** One tap may submit once. Repeated dequeue checks are allowed, but revocation never reverses. */
internal class ShortcutStartPermit(
    private val createdAt: Long,
    private val clock: () -> Long,
    private val stillValid: () -> Boolean,
) {
    @Volatile private var revoked = false
    private var claimed = false

    fun revoke() { revoked = true }
    fun pending(): Boolean {
        val age = clock() - createdAt
        return claimed && !revoked && age in 0L until ShortcutStartPolicy.REQUEST_LIFETIME_MS
    }
    fun allows(): Boolean {
        if (revoked) return false
        val now = clock()
        if (now < createdAt || now - createdAt >= ShortcutStartPolicy.REQUEST_LIFETIME_MS ||
            !runCatching(stillValid).getOrDefault(false)) revoke()
        return !revoked
    }
    fun claim(): Boolean {
        if (claimed || !allows()) return false
        claimed = true
        return true
    }
}

/**
 * Decides whether a shortcut preheat permit must stay alive after `useCurveForPreheat()` returns.
 *
 * Under async BLE / firmware VM transport, switching from active/ready preheat to a different
 * target temperature enters `CANCELLING` while queuing `SwitchTarget` in `pendingPreheatFollowUp`.
 * Revoking the permit synchronously before the async cancel completes aborts the follow-up
 * `setBrewWait(newTarget)` write.
 */
internal object PreheatPermitRetentionPolicy {
    fun shouldKeepPermit(
        preparationState: BrewPreparation.State,
        hasPendingSwitchTarget: Boolean,
    ): Boolean = when (preparationState) {
        BrewPreparation.State.WRITING,
        BrewPreparation.State.WAITING_TEMP -> true
        BrewPreparation.State.CANCELLING -> hasPendingSwitchTarget
        else -> false
    }
}

/** Tracks value transitions, not sample timestamps; A -> B -> A is still a changed context. */
internal class ShortcutContentRevision<T>(initial: T) {
    private var value = initial
    var revision = 0L
        private set
    fun observe(next: T) {
        if (next != value) { value = next; revision++ }
    }
}

/** Disk failure must not leave a previous direct-start choice active in another screen. */
internal class ShortcutPreferenceSafety {
    @Volatile var suppressed = false
        private set
    var revision = 0L
        private set
    private val observers = mutableSetOf<() -> Unit>()
    fun observe(observer: () -> Unit): () -> Unit {
        observers += observer
        return { observers -= observer }
    }
    private fun publish() { observers.toList().forEach { runCatching(it) } }
    /** Announce every explicit choice before persistence, including off -> on in one loop. */
    fun changing() { revision++; publish() }
    fun failed() { if (!suppressed) revision++; suppressed = true; publish() }
    fun saved() { if (suppressed) revision++; suppressed = false; publish() }
}
