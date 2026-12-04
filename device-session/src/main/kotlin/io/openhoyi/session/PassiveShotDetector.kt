package io.openhoyi.session

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry

/**
 * Observes machine-initiated extraction without ever issuing a device command.
 *
 * [Event.Started] is emitted as soon as two consistent valve-open frames are observed, so the
 * machine-in-motion gates stay armed and a realtime chart can begin immediately. While the
 * observation is active and no App shot is in progress, every frame is also surfaced as
 * [Event.Point]; the observation only becomes a cup at
 * [Event.Committed] once the extraction lasts at least [minimumShotSeconds]. Shorter passive
 * water releases (for example flushing the brew head before an App shot) still report Started,
 * Points and Ended, yet never create history.
 */
class PassiveShotDetector(
    private val minimumShotSeconds: Int = MIN_MANUAL_CUP_SECONDS,
) {
    init {
        require(minimumShotSeconds > 0) { "minimumShotSeconds must be positive" }
    }

    enum class Kind { MANUAL, RIGHT_LEVER_AUTO }

    data class TimedFrame(val frame: ExtractionTelemetry, val atMs: Long)

    sealed interface Event {
        data class Started(val first: TimedFrame, val second: TimedFrame, val kind: Kind = Kind.MANUAL) : Event
        /**
         * At most one per active observation, emitted after the [Point] for the threshold frame.
         * The caller already recorded the realtime points, so no frames are replayed here.
         */
        data object Committed : Event
        data class Point(val value: TimedFrame) : Event
        data object Ended : Event
        data object Interrupted : Event
    }

    private var candidate: TimedFrame? = null
    private var lastActiveAtMs: Long? = null
    private var lastObservedAtMs: Long? = null
    private var firstElapsedSeconds = 0
    private var frozenZeroEligible = false
    private var continuousZeroSinceMs: Long? = null
    private var committed = false
    var active = false
        private set
    var kind: Kind? = null
        private set

    /** True once the current observation was long enough to count as a cup. */
    val isCommitted: Boolean get() = committed

    /**
     * Empty means no transition. A threshold frame returns Point then Committed; a frame that
     * yields Started in a long-running observation may append Committed as well.
     */
    fun observe(frame: HoyiMessage, atMs: Long, appShotInProgress: Boolean): List<Event> {
        if (atMs < 0 || lastObservedAtMs?.let { atMs <= it } == true) return emptyList()
        lastObservedAtMs = atMs
        if (appShotInProgress) {
            if (!active) candidate = null
            continuousZeroSinceMs = null
            return emptyList()
        }
        if (frame is ExtractionTelemetry) {
            val timed = TimedFrame(frame, atMs)
            if (active) {
                val previousActiveAtMs = lastActiveAtMs
                if (frame.valveOpen) {
                    lastActiveAtMs = atMs
                    if (kind == Kind.RIGHT_LEVER_AUTO && frame.slotOrPhase in MANUAL_LEVER_SLOTS) {
                        kind = Kind.MANUAL
                    }
                }
                val events = mutableListOf<Event>(Event.Point(timed))
                if (!committed && qualifiesForCup(timed, previousActiveAtMs)) {
                    committed = true
                    events += Event.Committed
                }
                return events
            }
            if (!frame.valveOpen || frame.brewWait) { candidate = null; return emptyList() }
            val previous = candidate
            candidate = timed
            if (previous == null || !TelemetryFreshness.isFresh(previous.atMs, atMs) ||
                frame.elapsedSeconds < previous.frame.elapsedSeconds ||
                frame.totalWaterTenthsMl < previous.frame.totalWaterTenthsMl ||
                (frame.elapsedSeconds == previous.frame.elapsedSeconds &&
                    frame.totalWaterTenthsMl == previous.frame.totalWaterTenthsMl)) return emptyList()
            val detectedKind = if (previous.frame.slotOrPhase == RIGHT_LEVER_AUTO_SLOT &&
                frame.slotOrPhase == RIGHT_LEVER_AUTO_SLOT) Kind.RIGHT_LEVER_AUTO else Kind.MANUAL
            active = true
            kind = detectedKind
            candidate = null
            lastActiveAtMs = atMs
            firstElapsedSeconds = previous.frame.elapsedSeconds
            frozenZeroEligible = firstElapsedSeconds == 0
            continuousZeroSinceMs = previous.atMs.takeIf { frozenZeroEligible }
            committed = false
            val events = mutableListOf<Event>(Event.Started(previous, timed, detectedKind))
            if (qualifiesForCup(timed, previous.atMs)) {
                committed = true
                events += Event.Committed
            }
            return events
        }
        if (frame is IdleTelemetry) {
            candidate = null
            continuousZeroSinceMs = null
            if (active && lastActiveAtMs?.let { atMs > it && atMs - it > 2800 } == true) {
                reset()
                return listOf(Event.Ended)
            }
        }
        return emptyList()
    }

    fun disconnected(): Event? {
        lastObservedAtMs = null
        candidate = null
        lastActiveAtMs = null
        if (!active) { reset(); return null }
        reset()
        return Event.Interrupted
    }

    private fun qualifiesForCup(timed: TimedFrame, previousActiveAtMs: Long?): Boolean {
        val (frame, atMs) = timed
        // Closing and preheat frames remain realtime points, but do not prove extraction.
        if (!frame.valveOpen || frame.brewWait) {
            continuousZeroSinceMs = null
            return false
        }

        // Only progress since the first frame counts; a stale tail may already report 20–30 s.
        if (frame.elapsedSeconds != 0) frozenZeroEligible = false
        if (frame.elapsedSeconds - firstElapsedSeconds >= minimumShotSeconds) return true
        if (!frozenZeroEligible) return false

        // Only a timer that has stayed at zero may use host time. A working timer must not be
        // overridden by delayed valve-open tail frames, and silence does not prove extraction.
        if (continuousZeroSinceMs == null || !TelemetryFreshness.isFresh(previousActiveAtMs, atMs)) {
            continuousZeroSinceMs = atMs
        }
        return atMs - requireNotNull(continuousZeroSinceMs) >= minimumShotSeconds * 1000L
    }

    private fun reset() {
        active = false
        kind = null
        firstElapsedSeconds = 0
        frozenZeroEligible = false
        continuousZeroSinceMs = null
        committed = false
        lastActiveAtMs = null
    }

    companion object {
        /**
         * 空放等短时被动出水不计为一杯；真机验收后可调。
         * Flushing the brew head normally releases water for less than ten seconds, so a cup is
         * only committed after twelve seconds of passive extraction.
         */
        const val MIN_MANUAL_CUP_SECONDS = 12
        /** Firmware 1.1.4/1.1.5 and official App 1.3.4: 0x80 b[2] == 9 is right-lever auto recipe. */
        const val RIGHT_LEVER_AUTO_SLOT = 9
        /** 0x80 b[2] == 6 or 7 is manual lever extraction. */
        private val MANUAL_LEVER_SLOTS = setOf(6, 7)
    }
}
