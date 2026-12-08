package io.openhoyi.mobile

/** Bounded automatic settings readback for stale or soon-to-expire baselines.
 * Never replays a control command; only schedules authenticated 0x01 readbacks. */
internal class AutomaticSettingsRefresh {
    companion object {
        const val PASSIVE_GRACE_MS = 350L
        const val AUTO_RETRY_COOLDOWN_MS = 30_000L
        const val EXPLICIT_RETRY_COOLDOWN_MS = 2_000L
    }
    private var hub: Any? = null
    private var generation: Long? = null
    private var observation: Long? = null
    private var firstSafePoll: Long? = null
    private var spent = false
    private var cooldownHub: Any? = null
    private var cooldownGeneration: Long? = null
    private var lastAnyReadAt: Long? = null
    private var proactiveObservation: Long? = null
    private var proactiveGeneration: Long? = null
    private var proactiveHub: Any? = null

    fun hasSpent(owner: Any, gen: Long, observationId: Long): Boolean =
        hub === owner && generation == gen && observation == observationId && spent

    private fun withinCooldown(owner: Any, gen: Long, now: Long, cooldownMs: Long): Boolean =
        cooldownHub === owner && cooldownGeneration == gen &&
            lastAnyReadAt?.let { now - it < cooldownMs } == true

    fun claim(owner: Any, gen: Long, observationId: Long?, now: Long, safe: Boolean, explicit: Boolean = false): Boolean {
        if (cooldownHub !== owner || cooldownGeneration != gen) {
            cooldownHub = owner; cooldownGeneration = gen; lastAnyReadAt = null
        }
        if (hub !== owner || generation != gen || observation != observationId) {
            hub = owner; generation = gen; observation = observationId; firstSafePoll = null; spent = false
        }
        if (!safe) { firstSafePoll = null; return false }
        if (explicit) {
            if (withinCooldown(owner, gen, now, EXPLICIT_RETRY_COOLDOWN_MS)) return false
        } else {
            if (withinCooldown(owner, gen, now, AUTO_RETRY_COOLDOWN_MS)) {
                firstSafePoll = null
                return false
            }
            if (!spent) {
                val first = firstSafePoll
                if (first == null) { firstSafePoll = now; return false }
                if (now - first < PASSIVE_GRACE_MS) return false
            }
        }
        lastAnyReadAt = now
        spent = true
        return true
    }

    /** One proactive pre-expiry refresh per observation so foreground settings stay fresh before 180s. */
    fun claimProactive(owner: Any, gen: Long, observationId: Long?, now: Long, safe: Boolean): Boolean {
        if (!safe || observationId == null) return false
        if (cooldownHub !== owner || cooldownGeneration != gen) {
            cooldownHub = owner; cooldownGeneration = gen; lastAnyReadAt = null
        }
        if (proactiveHub === owner && proactiveGeneration == gen && proactiveObservation == observationId) return false
        if (withinCooldown(owner, gen, now, AUTO_RETRY_COOLDOWN_MS)) return false
        proactiveHub = owner
        proactiveGeneration = gen
        proactiveObservation = observationId
        lastAnyReadAt = now
        return true
    }
}

/** A temporary settings notice follows only the source that owned the refresh. */
internal class AutomaticSettingsSyncNotice(
    private val source: Any,
    private val sequenceAtStart: Long,
    private val startedAt: Long,
    private val expiresAt: Long,
) {
    enum class Status { WAITING_FOR_NEW_REPORT, OBSERVED }

    fun status(currentSource: Any?, reportSource: Any?, reportSequence: Long?, reportReceivedAt: Long?,
        reportCurrentAndFresh: Boolean, now: Long): Status? {
        if (source !== currentSource || now >= expiresAt) return null
        return if (reportSource === source && reportSequence != null && reportSequence > sequenceAtStart &&
            reportReceivedAt != null && reportReceivedAt > startedAt && reportCurrentAndFresh) Status.OBSERVED
            else Status.WAITING_FOR_NEW_REPORT
    }
}
