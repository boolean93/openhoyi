package io.openhoyi.mobile

import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.CoffeeAlarm
import io.openhoyi.session.CoffeeAlarmCatalog
import io.openhoyi.session.CoffeeAlarmPolicy
import io.openhoyi.session.DeviceState
import io.openhoyi.session.TelemetryFreshness
import org.json.JSONArray
import org.json.JSONObject

/**
 * Denoised, user-facing connection status exposed on the Open MCP output boundary.
 * Never leaks low-level BLE handshake/retry states (CONNECTING / DISCOVERING / SUBSCRIBING /
 * INITIALIZING / SYNCHRONIZING / FAILED).
 */
internal enum class OpenMcpConnectionStatus(val wire: String, val legacyState: String) {
    READY("ready", "READY"),
    ASLEEP("asleep", "ASLEEP"),
    OFFLINE("offline", "OFFLINE"),
    DISCONNECTED("disconnected", "DISCONNECTED"),
    UNSUPPORTED("unsupported", "UNSUPPORTED");

    val isOnline: Boolean get() = this == READY || this == ASLEEP
}

/**
 * Pure-Kotlin MCP output-side normalizer for coffee machine & scale connection states,
 * sleep/staleness disambiguation, structured alarm decoding, and deduplicated business events.
 *
 * Strictly operates on the MCP output boundary without altering underlying BLE or DeviceSession
 * state machines. All time-based logic uses injectable clocks for deterministic zero-sleep tests.
 */
internal class OpenMcpDeviceStateNormalizer(
    private val offlineDebounceMs: Long = DEFAULT_OFFLINE_DEBOUNCE_MS,
    private val staleTelemetryMs: Long = DEFAULT_STALE_TELEMETRY_MS,
    private val monotonicClockMs: () -> Long = { MobileMonotonicClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    data class NormalizedCoffee(
        val status: OpenMcpConnectionStatus,
        val connectionState: String,
        val telemetryFresh: Boolean,
        val telemetryAgeMs: Long?,
        val sleepState: String,
        val asleep: Boolean?,
        val alarms: AlarmSnapshot,
    )

    data class NormalizedScale(
        val status: OpenMcpConnectionStatus,
        val connectionState: String,
        val telemetryFresh: Boolean,
        val telemetryAgeMs: Long?,
    )

    data class NormalizedView(
        val coffee: NormalizedCoffee,
        val scale: NormalizedScale,
    )

    data class AlarmSnapshot(
        val alarmBits: Int?,
        val alarmHex: String?,
        val alarmFresh: Boolean,
        val alarmAgeMs: Long?,
        val alarmBlocking: Boolean,
        val alarms: List<CoffeeAlarm>,
        val activeBlockingAlarms: List<String>,
    )

    data class EmittedEvent(
        val type: String,
        val occurredAtMs: Long,
        val summary: JSONObject,
    )

    data class ObservationResult(
        val view: NormalizedView,
        val events: List<EmittedEvent>,
        val semanticChanged: Boolean,
        val nextDeadlineMonotonicMs: Long?,
    )

    private val lock = Any()
    private var lastSnapshot: MobileSnapshot? = null
    private var lastCoffeeManualDisconnect: Boolean = false
    private var lastScaleManualDisconnect: Boolean = false

    // Coffee stateful tracking
    private var coffeeStatus: OpenMcpConnectionStatus = OpenMcpConnectionStatus.DISCONNECTED
    private var coffeeLegacyState: String = OpenMcpConnectionStatus.DISCONNECTED.legacyState
    private var coffeeOfflinePendingSinceMs: Long? = null
    private var coffeeReadyWithoutTelemetrySinceMs: Long? = null
    private var coffeeLastKnownAsleep: Boolean = false
    private var activeAlarmBits: Int = 0

    // Scale stateful tracking
    private var scaleStatus: OpenMcpConnectionStatus = OpenMcpConnectionStatus.DISCONNECTED
    private var scaleLegacyState: String = OpenMcpConnectionStatus.DISCONNECTED.legacyState
    private var scaleOfflinePendingSinceMs: Long? = null
    private var scaleReadyWithoutTelemetrySinceMs: Long? = null

    private var lastSemanticSignature: String? = null

    fun observe(
        snapshot: MobileSnapshot,
        coffeeManualDisconnect: Boolean = false,
        scaleManualDisconnect: Boolean = false,
        nowMonotonicMs: Long = monotonicClockMs(),
        nowEpochMs: Long = wallClockMs(),
    ): ObservationResult = synchronized(lock) {
        lastSnapshot = snapshot
        lastCoffeeManualDisconnect = coffeeManualDisconnect
        lastScaleManualDisconnect = scaleManualDisconnect
        evaluateLocked(snapshot, coffeeManualDisconnect, scaleManualDisconnect, nowMonotonicMs, nowEpochMs)
    }

    /** Re-evaluates the latest observed snapshot against current time (for debounce / staleness deadlines). */
    fun tick(
        nowMonotonicMs: Long = monotonicClockMs(),
        nowEpochMs: Long = wallClockMs(),
    ): ObservationResult? = synchronized(lock) {
        val snap = lastSnapshot ?: return@synchronized null
        evaluateLocked(snap, lastCoffeeManualDisconnect, lastScaleManualDisconnect, nowMonotonicMs, nowEpochMs)
    }

    fun nextDeadlineMonotonicMs(nowMonotonicMs: Long = monotonicClockMs()): Long? = synchronized(lock) {
        computeNextDeadlineLocked(lastSnapshot, nowMonotonicMs)
    }

    private fun evaluateLocked(
        snapshot: MobileSnapshot,
        coffeeManualDisconnect: Boolean,
        scaleManualDisconnect: Boolean,
        nowMono: Long,
        nowEpoch: Long,
    ): ObservationResult {
        val events = mutableListOf<EmittedEvent>()

        val coffee = evaluateCoffeeLocked(snapshot, coffeeManualDisconnect, nowMono, nowEpoch, events)
        val scale = evaluateScaleLocked(snapshot, scaleManualDisconnect, nowMono, nowEpoch, events)

        // Alarm diffing: only evaluate fresh 0x40 IdleTelemetry alarm frames while coffee is READY.
        // During extraction (0x80 frames only), alarmFresh is false -> never emit spurious alarm.cleared.
        if (coffee.alarms.alarmFresh && coffee.alarms.alarmBits != null) {
            val currentMask = coffee.alarms.alarmBits and CoffeeAlarmCatalog.WIRE_MASK
            val raisedMask = currentMask and activeAlarmBits.inv()
            val clearedMask = activeAlarmBits and currentMask.inv()
            if (raisedMask != 0) {
                for (alarm in CoffeeAlarmCatalog.decode(raisedMask, rawBitsForUnknownBit = currentMask)) {
                    events += EmittedEvent(
                        type = OpenMcpProtocol.EVENT_ALARM_RAISED,
                        occurredAtMs = nowEpoch,
                        summary = alarmEventSummary(alarm, currentMask),
                    )
                }
            }
            if (clearedMask != 0) {
                for (alarm in CoffeeAlarmCatalog.decode(clearedMask, rawBitsForUnknownBit = activeAlarmBits)) {
                    events += EmittedEvent(
                        type = OpenMcpProtocol.EVENT_ALARM_CLEARED,
                        occurredAtMs = nowEpoch,
                        summary = alarmEventSummary(alarm, currentMask),
                    )
                }
            }
            activeAlarmBits = currentMask
        }

        val view = NormalizedView(coffee = coffee, scale = scale)
        val sig = "${coffee.status}:${coffee.connectionState}:${coffee.sleepState}:${coffee.alarms.alarmBits}:${coffee.alarms.alarmFresh}|${scale.status}:${scale.connectionState}"
        val changed = lastSemanticSignature != null && lastSemanticSignature != sig
        lastSemanticSignature = sig

        val deadline = computeNextDeadlineLocked(snapshot, nowMono)
        return ObservationResult(
            view = view,
            events = events,
            semanticChanged = changed,
            nextDeadlineMonotonicMs = deadline,
        )
    }

    private fun evaluateCoffeeLocked(
        snapshot: MobileSnapshot,
        manualDisconnect: Boolean,
        nowMono: Long,
        nowEpoch: Long,
        events: MutableList<EmittedEvent>,
    ): NormalizedCoffee {
        val freshFrame = LiveTelemetry.machine(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, nowMono)
        val ageMs = monotonicAge(snapshot.coffeeAt, nowMono)
        val alarms = buildAlarmSnapshot(snapshot.coffeeState, snapshot.alarmBits, snapshot.alarmAt, nowMono)
        val prevStatus = coffeeStatus

        when (snapshot.coffeeState) {
            DeviceState.READY -> {
                coffeeOfflinePendingSinceMs = null
                when (val rawFrame = snapshot.coffee) {
                    is IdleTelemetry -> coffeeLastKnownAsleep = rawFrame.sleepStateRaw == 1
                    is ExtractionTelemetry -> coffeeLastKnownAsleep = false
                    else -> Unit
                }
                if (snapshot.coffeeAt != null) {
                    coffeeReadyWithoutTelemetrySinceMs = null
                } else if (coffeeReadyWithoutTelemetrySinceMs == null) {
                    coffeeReadyWithoutTelemetrySinceMs = nowMono
                }
                val staleBeyondCutoff = (ageMs != null && ageMs > staleTelemetryMs) ||
                    (ageMs == null && coffeeReadyWithoutTelemetrySinceMs != null &&
                        nowMono - coffeeReadyWithoutTelemetrySinceMs!! > staleTelemetryMs)

                if (coffeeLastKnownAsleep) {
                    coffeeStatus = OpenMcpConnectionStatus.ASLEEP
                    coffeeLegacyState = if (staleBeyondCutoff) {
                        OpenMcpConnectionStatus.ASLEEP.legacyState
                    } else {
                        OpenMcpConnectionStatus.READY.legacyState
                    }
                    if (!prevStatus.isOnline) {
                        events += deviceOnlineEvent(
                            device = "coffee",
                            status = coffeeStatus,
                            previousStatus = prevStatus,
                            sleepState = "asleep",
                            asleep = true,
                            occurredAtMs = nowEpoch,
                        )
                    }
                    return NormalizedCoffee(
                        status = coffeeStatus,
                        connectionState = coffeeLegacyState,
                        telemetryFresh = freshFrame != null,
                        telemetryAgeMs = ageMs,
                        sleepState = "asleep",
                        asleep = true,
                        alarms = alarms,
                    )
                }

                if (staleBeyondCutoff) {
                    coffeeStatus = OpenMcpConnectionStatus.OFFLINE
                    coffeeLegacyState = OpenMcpConnectionStatus.OFFLINE.legacyState
                    if (prevStatus.isOnline) {
                        activeAlarmBits = 0
                        events += deviceOfflineEvent(
                            device = "coffee",
                            status = coffeeStatus,
                            previousStatus = prevStatus,
                            reason = "telemetry_stale",
                            telemetryAgeMs = ageMs,
                            occurredAtMs = nowEpoch,
                        )
                    }
                    return NormalizedCoffee(
                        status = coffeeStatus,
                        connectionState = coffeeLegacyState,
                        telemetryFresh = false,
                        telemetryAgeMs = ageMs,
                        sleepState = "unknown",
                        asleep = null,
                        alarms = alarms,
                    )
                }

                val (sleepState, asleep) = freshSleepFields(freshFrame)
                coffeeStatus = OpenMcpConnectionStatus.READY
                coffeeLegacyState = OpenMcpConnectionStatus.READY.legacyState
                if (!prevStatus.isOnline) {
                    events += deviceOnlineEvent(
                        device = "coffee",
                        status = coffeeStatus,
                        previousStatus = prevStatus,
                        sleepState = sleepState,
                        asleep = asleep,
                        occurredAtMs = nowEpoch,
                    )
                }
                return NormalizedCoffee(
                    status = coffeeStatus,
                    connectionState = coffeeLegacyState,
                    telemetryFresh = freshFrame != null,
                    telemetryAgeMs = ageMs,
                    sleepState = sleepState,
                    asleep = asleep,
                    alarms = alarms,
                )
            }

            DeviceState.UNSUPPORTED -> {
                coffeeOfflinePendingSinceMs = null
                coffeeReadyWithoutTelemetrySinceMs = null
                coffeeLastKnownAsleep = false
                coffeeStatus = OpenMcpConnectionStatus.UNSUPPORTED
                coffeeLegacyState = OpenMcpConnectionStatus.UNSUPPORTED.legacyState
                if (prevStatus.isOnline) {
                    activeAlarmBits = 0
                    events += deviceOfflineEvent(
                        device = "coffee",
                        status = coffeeStatus,
                        previousStatus = prevStatus,
                        reason = "unsupported",
                        telemetryAgeMs = ageMs,
                        occurredAtMs = nowEpoch,
                    )
                }
                return NormalizedCoffee(
                    status = coffeeStatus,
                    connectionState = coffeeLegacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = ageMs,
                    sleepState = "unknown",
                    asleep = null,
                    alarms = alarms,
                )
            }

            else -> {
                coffeeReadyWithoutTelemetrySinceMs = null
                if (manualDisconnect && snapshot.coffeeState == DeviceState.DISCONNECTED) {
                    coffeeOfflinePendingSinceMs = null
                    coffeeLastKnownAsleep = false
                    coffeeStatus = OpenMcpConnectionStatus.DISCONNECTED
                    coffeeLegacyState = OpenMcpConnectionStatus.DISCONNECTED.legacyState
                    if (prevStatus.isOnline) {
                        activeAlarmBits = 0
                        events += deviceOfflineEvent(
                            device = "coffee",
                            status = coffeeStatus,
                            previousStatus = prevStatus,
                            reason = "disconnected",
                            telemetryAgeMs = ageMs,
                            occurredAtMs = nowEpoch,
                        )
                    }
                    return NormalizedCoffee(
                        status = coffeeStatus,
                        connectionState = coffeeLegacyState,
                        telemetryFresh = false,
                        telemetryAgeMs = ageMs,
                        sleepState = "unknown",
                        asleep = null,
                        alarms = alarms,
                    )
                }

                if (prevStatus.isOnline) {
                    val pendingSince = coffeeOfflinePendingSinceMs ?: nowMono.also {
                        coffeeOfflinePendingSinceMs = it
                    }
                    if (nowMono - pendingSince < offlineDebounceMs) {
                        // Hold settled online status within debounce window; never leak transitional states.
                        val holdSleepState = if (coffeeStatus == OpenMcpConnectionStatus.ASLEEP) "asleep" else "unknown"
                        val holdAsleep = if (coffeeStatus == OpenMcpConnectionStatus.ASLEEP) true else null
                        return NormalizedCoffee(
                            status = coffeeStatus,
                            connectionState = coffeeLegacyState,
                            telemetryFresh = false,
                            telemetryAgeMs = ageMs,
                            sleepState = holdSleepState,
                            asleep = holdAsleep,
                            alarms = alarms,
                        )
                    }
                    // Debounce matured: transition cleanly to settled offline.
                    coffeeOfflinePendingSinceMs = null
                    coffeeLastKnownAsleep = false
                    coffeeStatus = OpenMcpConnectionStatus.OFFLINE
                    coffeeLegacyState = OpenMcpConnectionStatus.OFFLINE.legacyState
                    activeAlarmBits = 0
                    events += deviceOfflineEvent(
                        device = "coffee",
                        status = coffeeStatus,
                        previousStatus = prevStatus,
                        reason = "connection_lost",
                        telemetryAgeMs = ageMs,
                        occurredAtMs = nowEpoch,
                    )
                    return NormalizedCoffee(
                        status = coffeeStatus,
                        connectionState = coffeeLegacyState,
                        telemetryFresh = false,
                        telemetryAgeMs = ageMs,
                        sleepState = "unknown",
                        asleep = null,
                        alarms = alarms,
                    )
                }

                // Already offline/disconnected: keep stable status without oscillating during retry storms.
                coffeeOfflinePendingSinceMs = null
                coffeeLastKnownAsleep = false
                if (coffeeStatus == OpenMcpConnectionStatus.UNSUPPORTED) {
                    coffeeStatus = OpenMcpConnectionStatus.DISCONNECTED
                    coffeeLegacyState = OpenMcpConnectionStatus.DISCONNECTED.legacyState
                }
                return NormalizedCoffee(
                    status = coffeeStatus,
                    connectionState = coffeeLegacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = ageMs,
                    sleepState = "unknown",
                    asleep = null,
                    alarms = alarms,
                )
            }
        }
    }

    private fun evaluateScaleLocked(
        snapshot: MobileSnapshot,
        manualDisconnect: Boolean,
        nowMono: Long,
        nowEpoch: Long,
        events: MutableList<EmittedEvent>,
    ): NormalizedScale {
        val freshScale = LiveTelemetry.scale(snapshot.scaleObservation, snapshot.scaleState, nowMono)
        val ageMs = monotonicAge(snapshot.scaleObservation?.receivedAtMs, nowMono)
        val prevStatus = scaleStatus

        when (snapshot.scaleState) {
            DeviceState.READY -> {
                scaleOfflinePendingSinceMs = null
                if (snapshot.scaleObservation?.receivedAtMs != null) {
                    scaleReadyWithoutTelemetrySinceMs = null
                } else if (scaleReadyWithoutTelemetrySinceMs == null) {
                    scaleReadyWithoutTelemetrySinceMs = nowMono
                }
                val staleBeyondCutoff = (ageMs != null && ageMs > staleTelemetryMs) ||
                    (ageMs == null && scaleReadyWithoutTelemetrySinceMs != null &&
                        nowMono - scaleReadyWithoutTelemetrySinceMs!! > staleTelemetryMs)

                if (staleBeyondCutoff) {
                    scaleStatus = OpenMcpConnectionStatus.OFFLINE
                    scaleLegacyState = OpenMcpConnectionStatus.OFFLINE.legacyState
                    if (prevStatus.isOnline) {
                        events += deviceOfflineEvent(
                            device = "scale",
                            status = scaleStatus,
                            previousStatus = prevStatus,
                            reason = "telemetry_stale",
                            telemetryAgeMs = ageMs,
                            occurredAtMs = nowEpoch,
                        )
                    }
                    return NormalizedScale(
                        status = scaleStatus,
                        connectionState = scaleLegacyState,
                        telemetryFresh = false,
                        telemetryAgeMs = ageMs,
                    )
                }

                scaleStatus = OpenMcpConnectionStatus.READY
                scaleLegacyState = OpenMcpConnectionStatus.READY.legacyState
                if (!prevStatus.isOnline) {
                    events += deviceOnlineEvent(
                        device = "scale",
                        status = scaleStatus,
                        previousStatus = prevStatus,
                        sleepState = null,
                        asleep = null,
                        occurredAtMs = nowEpoch,
                    )
                }
                return NormalizedScale(
                    status = scaleStatus,
                    connectionState = scaleLegacyState,
                    telemetryFresh = freshScale != null,
                    telemetryAgeMs = ageMs,
                )
            }

            DeviceState.UNSUPPORTED -> {
                scaleOfflinePendingSinceMs = null
                scaleReadyWithoutTelemetrySinceMs = null
                scaleStatus = OpenMcpConnectionStatus.UNSUPPORTED
                scaleLegacyState = OpenMcpConnectionStatus.UNSUPPORTED.legacyState
                if (prevStatus.isOnline) {
                    events += deviceOfflineEvent(
                        device = "scale",
                        status = scaleStatus,
                        previousStatus = prevStatus,
                        reason = "unsupported",
                        telemetryAgeMs = ageMs,
                        occurredAtMs = nowEpoch,
                    )
                }
                return NormalizedScale(
                    status = scaleStatus,
                    connectionState = scaleLegacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = ageMs,
                )
            }

            else -> {
                scaleReadyWithoutTelemetrySinceMs = null
                if (manualDisconnect && snapshot.scaleState == DeviceState.DISCONNECTED) {
                    scaleOfflinePendingSinceMs = null
                    scaleStatus = OpenMcpConnectionStatus.DISCONNECTED
                    scaleLegacyState = OpenMcpConnectionStatus.DISCONNECTED.legacyState
                    if (prevStatus.isOnline) {
                        events += deviceOfflineEvent(
                            device = "scale",
                            status = scaleStatus,
                            previousStatus = prevStatus,
                            reason = "disconnected",
                            telemetryAgeMs = ageMs,
                            occurredAtMs = nowEpoch,
                        )
                    }
                    return NormalizedScale(
                        status = scaleStatus,
                        connectionState = scaleLegacyState,
                        telemetryFresh = false,
                        telemetryAgeMs = ageMs,
                    )
                }

                if (prevStatus.isOnline) {
                    val pendingSince = scaleOfflinePendingSinceMs ?: nowMono.also {
                        scaleOfflinePendingSinceMs = it
                    }
                    if (nowMono - pendingSince < offlineDebounceMs) {
                        return NormalizedScale(
                            status = scaleStatus,
                            connectionState = scaleLegacyState,
                            telemetryFresh = false,
                            telemetryAgeMs = ageMs,
                        )
                    }
                    scaleOfflinePendingSinceMs = null
                    scaleStatus = OpenMcpConnectionStatus.OFFLINE
                    scaleLegacyState = OpenMcpConnectionStatus.OFFLINE.legacyState
                    events += deviceOfflineEvent(
                        device = "scale",
                        status = scaleStatus,
                        previousStatus = prevStatus,
                        reason = "connection_lost",
                        telemetryAgeMs = ageMs,
                        occurredAtMs = nowEpoch,
                    )
                    return NormalizedScale(
                        status = scaleStatus,
                        connectionState = scaleLegacyState,
                        telemetryFresh = false,
                        telemetryAgeMs = ageMs,
                    )
                }

                scaleOfflinePendingSinceMs = null
                if (scaleStatus == OpenMcpConnectionStatus.UNSUPPORTED) {
                    scaleStatus = OpenMcpConnectionStatus.DISCONNECTED
                    scaleLegacyState = OpenMcpConnectionStatus.DISCONNECTED.legacyState
                }
                return NormalizedScale(
                    status = scaleStatus,
                    connectionState = scaleLegacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = ageMs,
                )
            }
        }
    }

    private fun computeNextDeadlineLocked(snapshot: MobileSnapshot?, nowMono: Long): Long? {
        if (snapshot == null) return null
        var earliest: Long? = null
        fun consider(candidate: Long?) {
            if (candidate == null) return
            if (earliest == null || candidate < earliest!!) earliest = candidate
        }

        val coffeePending = coffeeOfflinePendingSinceMs
        if (coffeePending != null) {
            consider(coffeePending + offlineDebounceMs)
        } else if (snapshot.coffeeState == DeviceState.READY &&
            (coffeeStatus == OpenMcpConnectionStatus.READY ||
                (coffeeStatus == OpenMcpConnectionStatus.ASLEEP && coffeeLegacyState == OpenMcpConnectionStatus.READY.legacyState))
        ) {
            val base = snapshot.coffeeAt ?: coffeeReadyWithoutTelemetrySinceMs
            if (base != null) {
                val cutoff = base + staleTelemetryMs + 1L
                if (cutoff > nowMono) consider(cutoff)
            }
        }

        val scalePending = scaleOfflinePendingSinceMs
        if (scalePending != null) {
            consider(scalePending + offlineDebounceMs)
        } else if (snapshot.scaleState == DeviceState.READY && scaleStatus == OpenMcpConnectionStatus.READY) {
            val base = snapshot.scaleObservation?.receivedAtMs ?: scaleReadyWithoutTelemetrySinceMs
            if (base != null) {
                val cutoff = base + staleTelemetryMs + 1L
                if (cutoff > nowMono) consider(cutoff)
            }
        }

        return earliest
    }

    companion object {
        const val DEFAULT_OFFLINE_DEBOUNCE_MS: Long = 10_000L
        const val DEFAULT_STALE_TELEMETRY_MS: Long = 15_000L

        internal fun monotonicAge(atMs: Long?, nowMono: Long): Long? =
            if (atMs != null && atMs >= 0L && nowMono >= atMs) nowMono - atMs else null

        internal fun freshSleepFields(freshFrame: io.openhoyi.protocol.HoyiMessage?): Pair<String, Boolean?> =
            when (freshFrame) {
                is IdleTelemetry -> when (freshFrame.sleepStateRaw) {
                    0 -> "awake" to false
                    1 -> "asleep" to true
                    else -> "unknown" to null
                }
                is ExtractionTelemetry -> "awake" to false
                else -> "unknown" to null
            }

        /**
         * Stateless single-snapshot normalization used when no stateful normalizer history exists
         * (e.g. direct unit calls to [AiReadOnlyQuery.currentStatus] or [OpenHoyiToolRegistry.buildLiveTelemetryJson]).
         */
        internal fun normalizeStateless(
            snapshot: MobileSnapshot,
            nowMono: Long,
            staleTelemetryMs: Long = DEFAULT_STALE_TELEMETRY_MS,
        ): NormalizedView {
            val freshCoffee = LiveTelemetry.machine(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, nowMono)
            val coffeeAgeMs = monotonicAge(snapshot.coffeeAt, nowMono)
            val alarms = buildAlarmSnapshot(snapshot.coffeeState, snapshot.alarmBits, snapshot.alarmAt, nowMono)

            val coffee = when (snapshot.coffeeState) {
                DeviceState.READY -> {
                    val lastAsleep = (snapshot.coffee as? IdleTelemetry)?.sleepStateRaw == 1
                    val staleBeyondCutoff = coffeeAgeMs == null || coffeeAgeMs > staleTelemetryMs
                    when {
                        lastAsleep -> NormalizedCoffee(
                            status = OpenMcpConnectionStatus.ASLEEP,
                            connectionState = if (staleBeyondCutoff) {
                                OpenMcpConnectionStatus.ASLEEP.legacyState
                            } else {
                                OpenMcpConnectionStatus.READY.legacyState
                            },
                            telemetryFresh = freshCoffee != null,
                            telemetryAgeMs = coffeeAgeMs,
                            sleepState = "asleep",
                            asleep = true,
                            alarms = alarms,
                        )
                        staleBeyondCutoff -> NormalizedCoffee(
                            status = OpenMcpConnectionStatus.OFFLINE,
                            connectionState = OpenMcpConnectionStatus.OFFLINE.legacyState,
                            telemetryFresh = false,
                            telemetryAgeMs = coffeeAgeMs,
                            sleepState = "unknown",
                            asleep = null,
                            alarms = alarms,
                        )
                        else -> {
                            val (sleepState, asleep) = freshSleepFields(freshCoffee)
                            NormalizedCoffee(
                                status = OpenMcpConnectionStatus.READY,
                                connectionState = OpenMcpConnectionStatus.READY.legacyState,
                                telemetryFresh = freshCoffee != null,
                                telemetryAgeMs = coffeeAgeMs,
                                sleepState = sleepState,
                                asleep = asleep,
                                alarms = alarms,
                            )
                        }
                    }
                }
                DeviceState.DISCONNECTED -> NormalizedCoffee(
                    status = OpenMcpConnectionStatus.DISCONNECTED,
                    connectionState = OpenMcpConnectionStatus.DISCONNECTED.legacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = coffeeAgeMs,
                    sleepState = "unknown",
                    asleep = null,
                    alarms = alarms,
                )
                DeviceState.UNSUPPORTED -> NormalizedCoffee(
                    status = OpenMcpConnectionStatus.UNSUPPORTED,
                    connectionState = OpenMcpConnectionStatus.UNSUPPORTED.legacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = coffeeAgeMs,
                    sleepState = "unknown",
                    asleep = null,
                    alarms = alarms,
                )
                else -> NormalizedCoffee(
                    status = OpenMcpConnectionStatus.OFFLINE,
                    connectionState = OpenMcpConnectionStatus.OFFLINE.legacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = coffeeAgeMs,
                    sleepState = "unknown",
                    asleep = null,
                    alarms = alarms,
                )
            }

            val freshScale = LiveTelemetry.scale(snapshot.scaleObservation, snapshot.scaleState, nowMono)
            val scaleAgeMs = monotonicAge(snapshot.scaleObservation?.receivedAtMs, nowMono)
            val scale = when (snapshot.scaleState) {
                DeviceState.READY -> {
                    val staleBeyondCutoff = scaleAgeMs == null || scaleAgeMs > staleTelemetryMs
                    if (staleBeyondCutoff) {
                        NormalizedScale(
                            status = OpenMcpConnectionStatus.OFFLINE,
                            connectionState = OpenMcpConnectionStatus.OFFLINE.legacyState,
                            telemetryFresh = false,
                            telemetryAgeMs = scaleAgeMs,
                        )
                    } else {
                        NormalizedScale(
                            status = OpenMcpConnectionStatus.READY,
                            connectionState = OpenMcpConnectionStatus.READY.legacyState,
                            telemetryFresh = freshScale != null,
                            telemetryAgeMs = scaleAgeMs,
                        )
                    }
                }
                DeviceState.DISCONNECTED -> NormalizedScale(
                    status = OpenMcpConnectionStatus.DISCONNECTED,
                    connectionState = OpenMcpConnectionStatus.DISCONNECTED.legacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = scaleAgeMs,
                )
                DeviceState.UNSUPPORTED -> NormalizedScale(
                    status = OpenMcpConnectionStatus.UNSUPPORTED,
                    connectionState = OpenMcpConnectionStatus.UNSUPPORTED.legacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = scaleAgeMs,
                )
                else -> NormalizedScale(
                    status = OpenMcpConnectionStatus.OFFLINE,
                    connectionState = OpenMcpConnectionStatus.OFFLINE.legacyState,
                    telemetryFresh = false,
                    telemetryAgeMs = scaleAgeMs,
                )
            }

            return NormalizedView(coffee = coffee, scale = scale)
        }

        internal fun buildAlarmSnapshot(
            coffeeState: DeviceState,
            rawAlarmBits: Int?,
            alarmAtMs: Long?,
            nowMono: Long,
        ): AlarmSnapshot {
            val bits = rawAlarmBits?.and(CoffeeAlarmCatalog.WIRE_MASK)
            val hex = bits?.let(CoffeeAlarmCatalog::formatHex)
            val ageMs = monotonicAge(alarmAtMs, nowMono)
            val fresh = coffeeState == DeviceState.READY &&
                bits != null &&
                TelemetryFreshness.isFresh(alarmAtMs, nowMono)
            val decoded = if (bits != null) CoffeeAlarmCatalog.decode(bits) else emptyList()
            val blocking = fresh && bits != null && !CoffeeAlarmPolicy.permitsNewControl(bits)
            val activeBlockingCodes = if (fresh) decoded.filter { it.blocking }.map { it.code } else emptyList()
            return AlarmSnapshot(
                alarmBits = bits,
                alarmHex = hex,
                alarmFresh = fresh,
                alarmAgeMs = ageMs,
                alarmBlocking = blocking,
                alarms = decoded,
                activeBlockingAlarms = activeBlockingCodes,
            )
        }

        internal fun alarmToJson(alarm: CoffeeAlarm): JSONObject = JSONObject()
            .put("bit", alarm.bit)
            .put("mask", alarm.mask)
            .put("code", alarm.code)
            .put("key", alarm.key)
            .put("blocking", alarm.blocking)
            .put("severity", alarm.severity.wire)
            .put("message", alarm.message)
            .put("localizedMessage", alarm.localizedMessage)

        internal fun writeAlarmFields(target: JSONObject, alarms: AlarmSnapshot): JSONObject {
            val arr = JSONArray()
            for (item in alarms.alarms) arr.put(alarmToJson(item))
            val activeBlockingArr = JSONArray()
            for (code in alarms.activeBlockingAlarms) activeBlockingArr.put(code)
            return target
                .put("alarmBits", alarms.alarmBits ?: JSONObject.NULL)
                .put("alarmHex", alarms.alarmHex ?: JSONObject.NULL)
                .put("alarmFresh", alarms.alarmFresh)
                .put("alarmAgeMs", alarms.alarmAgeMs ?: JSONObject.NULL)
                .put("alarmBlocking", alarms.alarmBlocking)
                .put("alarms", arr)
                .put("activeBlockingAlarms", activeBlockingArr)
        }

        private fun deviceOnlineEvent(
            device: String,
            status: OpenMcpConnectionStatus,
            previousStatus: OpenMcpConnectionStatus,
            sleepState: String?,
            asleep: Boolean?,
            occurredAtMs: Long,
        ): EmittedEvent {
            val (msgEn, msgZh) = when {
                device == "coffee" && status == OpenMcpConnectionStatus.ASLEEP ->
                    "Coffee machine is online (asleep)" to "咖啡机已上线（休眠中）"
                device == "coffee" ->
                    "Coffee machine is online (ready)" to "咖啡机已上线（就绪）"
                else ->
                    "Bluetooth scale is online" to "蓝牙电子秤已上线"
            }
            val summary = JSONObject()
                .put("device", device)
                .put("status", status.wire)
                .put("previousStatus", previousStatus.wire)
                .put("message", msgEn)
                .put("localizedMessage", msgZh)
            if (device == "coffee") {
                summary
                    .put("sleepState", sleepState ?: "unknown")
                    .put("asleep", asleep ?: JSONObject.NULL)
            }
            return EmittedEvent(
                type = OpenMcpProtocol.EVENT_DEVICE_ONLINE,
                occurredAtMs = occurredAtMs,
                summary = summary,
            )
        }

        private fun deviceOfflineEvent(
            device: String,
            status: OpenMcpConnectionStatus,
            previousStatus: OpenMcpConnectionStatus,
            reason: String,
            telemetryAgeMs: Long?,
            occurredAtMs: Long,
        ): EmittedEvent {
            val subjectEn = if (device == "coffee") "Coffee machine" else "Bluetooth scale"
            val subjectZh = if (device == "coffee") "咖啡机" else "蓝牙电子秤"
            val (msgEn, msgZh) = when (reason) {
                "disconnected" -> "$subjectEn disconnected" to "${subjectZh}已断开连接"
                "telemetry_stale" -> "$subjectEn is offline (telemetry stale)" to "${subjectZh}已离线（长时间未收到遥测帧）"
                "unsupported" -> "$subjectEn firmware/protocol unsupported" to "${subjectZh}固件或协议不受支持"
                else -> "$subjectEn is offline (connection lost)" to "${subjectZh}已离线（连接中断）"
            }
            val summary = JSONObject()
                .put("device", device)
                .put("status", status.wire)
                .put("previousStatus", previousStatus.wire)
                .put("reason", reason)
                .put("telemetryAgeMs", telemetryAgeMs ?: JSONObject.NULL)
                .put("message", msgEn)
                .put("localizedMessage", msgZh)
            return EmittedEvent(
                type = OpenMcpProtocol.EVENT_DEVICE_OFFLINE,
                occurredAtMs = occurredAtMs,
                summary = summary,
            )
        }

        private fun alarmEventSummary(alarm: CoffeeAlarm, currentAlarmBits: Int): JSONObject =
            alarmToJson(alarm)
                .put("device", "coffee")
                .put("alarmBits", currentAlarmBits)
                .put("alarmHex", CoffeeAlarmCatalog.formatHex(currentAlarmBits))
    }
}
