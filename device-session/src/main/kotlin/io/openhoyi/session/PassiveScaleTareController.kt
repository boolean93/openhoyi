package io.openhoyi.session

/**
 * Pure policy state machine for post-start automatic scale tare and confirmed net-weight baseline
 * during passively observed machine-lever shots (both left-lever manual `6/7` and right-lever
 * automatic `9`).
 *
 * Aligns with official App 1.3.4 timing (`1500 ms` after brew start) while enforcing strict safety:
 * - Never sends any machine command (start/stop/settings); only requests at most one scale tare.
 * - Never auto-tares if the scale was not ready at shot start or the app attached mid-shot
 *   (`initialElapsedSeconds > 2`).
 * - Never retries failed or unknown tare writes.
 * - Only publishes [confirmedBaseline] after tare dispatch succeeded AND a fresh subsequent
 *   near-zero scale sample (`-50..50` hundredths gram) arrives within [lateZeroWindowMs].
 * - Immediately disarms and revokes [confirmedBaseline] on scale disconnect or epoch change.
 */
class PassiveScaleTareController(
    private val maxSampleAgeMs: Long = 1500L,
    private val tareDelayMs: Long = 1500L,
    private val lateZeroWindowMs: Long = 5000L,
) {
    enum class Action { NONE, TARE }

    /** Display/recording evidence only: never grants target-weight stop or machine write authority. */
    data class ConfirmedBaseline(
        val shotId: String,
        val baselineHundredthsGram: Int,
        val confirmedAtMs: Long,
    )

    var active: Boolean = false
        private set
    var shotId: String? = null
        private set
    var scaleDisarmed: Boolean = false
        private set
    var tareRequested: Boolean = false
        private set
    var tareDispatchSucceeded: Boolean = false
        private set
    var confirmedBaseline: ConfirmedBaseline? = null
        private set

    private var startedAtMs: Long = 0L
    private var armedScaleEpoch: Long = 0L
    private var tareRequestedAtMs: Long? = null
    private var tareRequestedSampleSerial: Long? = null

    fun begin(
        id: String,
        startedAtMs: Long,
        initialElapsedSeconds: Int = 0,
        scaleReadyAtStart: Boolean = true,
        initialScaleEpoch: Long = 0L,
    ) {
        reset()
        require(id.isNotBlank() && startedAtMs >= 0L)
        this.active = true
        this.shotId = id
        this.startedAtMs = startedAtMs
        this.armedScaleEpoch = initialScaleEpoch
        // Never auto-tare if the scale was not ready at start or the app attached mid-shot.
        this.scaleDisarmed = !scaleReadyAtStart || initialElapsedSeconds > 2
    }

    /** Immediately disarms automatic tare and revokes live display baseline if the scale drops. */
    fun onScaleDisconnected() {
        if (!active) return
        scaleDisarmed = true
        confirmedBaseline = null
    }

    fun onTareResult(succeeded: Boolean, atMs: Long) {
        if (!active || !tareRequested) return
        if (succeeded) {
            tareDispatchSucceeded = true
            if (tareRequestedAtMs == null || atMs < tareRequestedAtMs!!) tareRequestedAtMs = atMs
        }
    }

    /** Evaluates pending single-shot auto-tare and post-tare near-zero baseline confirmation. */
    fun evaluate(
        nowMs: Long,
        scaleReady: Boolean,
        scaleCanTare: Boolean,
        reading: WeightReading?,
        scaleEpoch: Long = armedScaleEpoch,
        sampleSerial: Long? = null,
    ): Action {
        if (!active || scaleDisarmed) return Action.NONE
        if (!scaleReady || scaleEpoch != armedScaleEpoch) {
            scaleDisarmed = true
            confirmedBaseline = null
            return Action.NONE
        }

        val elapsedWallMs = nowMs - startedAtMs
        if (!tareRequested && scaleCanTare && elapsedWallMs >= tareDelayMs) {
            tareRequested = true
            tareRequestedAtMs = nowMs
            tareRequestedSampleSerial = sampleSerial
            return Action.TARE
        }

        if (confirmedBaseline != null || !tareDispatchSucceeded || elapsedWallMs > lateZeroWindowMs) {
            return Action.NONE
        }

        val fresh = reading?.takeIf { ScaleReadingPolicy.isFresh(it.hundredthsGram, it.receivedAtMs, nowMs, maxSampleAgeMs) }
            ?: return Action.NONE
        val tareAt = tareRequestedAtMs ?: return Action.NONE
        val afterTare = fresh.receivedAtMs > tareAt ||
            (fresh.receivedAtMs == tareAt && sampleSerial != null && tareRequestedSampleSerial != null &&
                sampleSerial > tareRequestedSampleSerial!!)
        if (afterTare && ScaleReadingPolicy.isNearZero(fresh.hundredthsGram)) {
            val id = shotId ?: return Action.NONE
            confirmedBaseline = ConfirmedBaseline(id, fresh.hundredthsGram, fresh.receivedAtMs)
        }
        return Action.NONE
    }

    fun reset() {
        active = false
        shotId = null
        scaleDisarmed = false
        tareRequested = false
        tareDispatchSucceeded = false
        confirmedBaseline = null
        startedAtMs = 0L
        armedScaleEpoch = 0L
        tareRequestedAtMs = null
        tareRequestedSampleSerial = null
    }
}
