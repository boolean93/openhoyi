package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.Settings
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure JVM policy, telemetry meter, and formatting contract for water-tank level prediction.
 *
 * Key invariants:
 * - Consumes raw unprojected `0x80` (`ExtractionTelemetry`) frames so short `< 12s` flushes,
 *   left-lever manual shots, right-lever auto shots (`slot 9`), and multi-pour sequences are all
 *   counted accurately at 0.1 mL resolution.
 * - During active `0x02` hot-switch curves, consumes `HotSwitchExecutionController.lastStitchedWaterTenths`
 *   to guarantee zero double-counting across firmware counter resets.
 * - Guards against corrupted checksum-less `0x80` spikes (`<= 25 mL/s` and `<= 80 mL` single step).
 * - Clamps displayed remaining volume at `0 mL` while keeping `cycleDispensedTenthsMl` honest.
 * - Anchors `C11` (empty -> 0 mL) and `C16` (tail water -> <= 150 mL) and raises
 *   `refillPromptPending` when hardware water alarms clear instead of silently resetting to 100%.
 */
internal enum class WaterSupplyMode {
    UNKNOWN,
    TANK,
    PLUMBED,
}

internal data class WaterTankRecord(
    val address: String,
    val enabled: Boolean = true,
    val capacityMl: Int = WaterTankPolicy.DEFAULT_CAPACITY_ML,
    val lowThresholdPercent: Int = WaterTankPolicy.DEFAULT_LOW_THRESHOLD_PERCENT,
    val calibrated: Boolean = false,
    val remainingTenthsMl: Int = 0,
    val cycleDispensedTenthsMl: Int = 0,
    val lastRefillAtMs: Long? = null,
    val lastWaterSupply: WaterSupplyMode = WaterSupplyMode.UNKNOWN,
    val lastFilterInstalled: Boolean? = null,
    val lastKnownCupCount: Int? = null,
    val offlineDriftCups: Int = 0,
    val refillPromptPending: Boolean = false,
) {
    val capacityTenthsMl: Int get() = capacityMl * 10

    val fillFraction: Float
        get() = if (!calibrated || capacityTenthsMl <= 0) 0f
        else (remainingTenthsMl.toFloat() / capacityTenthsMl.toFloat()).coerceIn(0f, 1f)

    val percentInt: Int
        get() = (fillFraction * 100f).roundToInt().coerceIn(0, 100)

    val lowThresholdTenthsMl: Int
        get() = if (lowThresholdPercent <= 0) 0 else (capacityMl * lowThresholdPercent) / 10

    val isLowByPrediction: Boolean
        get() = calibrated && lowThresholdPercent > 0 && remainingTenthsMl > 0 &&
            remainingTenthsMl <= lowThresholdTenthsMl

    val isEmptyByPrediction: Boolean
        get() = calibrated && remainingTenthsMl <= 0
}

internal data class WaterTankUndoSnapshot(
    val address: String,
    val previous: WaterTankRecord,
    val refilledCapacityMl: Int,
    val createdAtElapsedMs: Long,
    val expiresAtElapsedMs: Long,
) {
    fun isActive(nowElapsedMs: Long): Boolean = nowElapsedMs in createdAtElapsedMs until expiresAtElapsedMs
}

internal enum class WaterTankVisualState {
    HIDDEN,
    UNCALIBRATED,
    NORMAL,
    LOW,
    TAIL_WATER_C16,
    EMPTY,
}

internal data class WaterTankDisplayState(
    val record: WaterTankRecord,
    val visualState: WaterTankVisualState,
    val connected: Boolean,
    val activeC11: Boolean,
    val activeC16: Boolean,
    val undoActive: Boolean,
    val undoSnapshot: WaterTankUndoSnapshot?,
) {
    val visibleOnHome: Boolean get() = visualState != WaterTankVisualState.HIDDEN
    val effectiveSupplyMode: WaterSupplyMode get() = record.lastWaterSupply
    val isOfflineEstimate: Boolean get() = !connected && visibleOnHome
}

internal object WaterTankPolicy {
    const val DEFAULT_CAPACITY_ML = 1800
    const val MIN_CAPACITY_ML = 500
    const val MAX_CAPACITY_ML = 5000
    const val CAPACITY_STEP_ML = 50
    val CAPACITY_PRESETS_ML = listOf(1500, 1800, 2000)

    const val DEFAULT_LOW_THRESHOLD_PERCENT = 20
    val LOW_THRESHOLD_PRESETS = listOf(15, 20, 25, 0)

    const val C16_ANCHOR_REMAINING_TENTHS_ML = 1500 // 150.0 mL
    const val UNDO_WINDOW_MS = 5_000L
    const val PERSIST_DELTA_TENTHS_ML = 100 // 10.0 mL
    const val RECONNECT_CONTINUATION_WINDOW_MS = 60_000L

    // Guard against corrupted checksum-less 0x80 frames.
    const val MAX_SINGLE_STEP_DELTA_TENTHS_ML = 800 // 80.0 mL hard single-frame jump cap
    const val MAX_EQUIVALENT_FLOW_TENTHS_PER_SEC = 250 // 25.0 mL/s max plausible flow

    const val C11_MASK = 1 shl 10 // 0x0400 Water tank empty (blocking)
    const val C16_MASK = 1 shl 14 // 0x4000 Water tank level warning / tail water (advisory)

    fun clampCapacityMl(value: Int): Int {
        val clamped = value.coerceIn(MIN_CAPACITY_ML, MAX_CAPACITY_ML)
        val steps = ((clamped - MIN_CAPACITY_ML + CAPACITY_STEP_ML / 2) / CAPACITY_STEP_ML)
        return (MIN_CAPACITY_ML + steps * CAPACITY_STEP_ML).coerceIn(MIN_CAPACITY_ML, MAX_CAPACITY_ML)
    }

    fun normalizeThresholdPercent(value: Int): Int =
        if (value in LOW_THRESHOLD_PRESETS) value else DEFAULT_LOW_THRESHOLD_PERCENT

    fun projectDisplay(
        record: WaterTankRecord,
        connected: Boolean,
        liveSettings: Settings?,
        activeC11: Boolean,
        activeC16: Boolean,
        undo: WaterTankUndoSnapshot?,
        nowElapsedMs: Long,
    ): WaterTankDisplayState {
        val liveSupply = when {
            liveSettings != null -> if (liveSettings.flags and 0x02 != 0) WaterSupplyMode.PLUMBED else WaterSupplyMode.TANK
            else -> record.lastWaterSupply
        }
        val effectiveRecord = if (liveSupply != record.lastWaterSupply) {
            record.copy(lastWaterSupply = liveSupply)
        } else record

        val undoActive = undo != null && undo.address == effectiveRecord.address && undo.isActive(nowElapsedMs)
        val hidden = !effectiveRecord.enabled ||
            liveSupply == WaterSupplyMode.PLUMBED ||
            liveSupply == WaterSupplyMode.UNKNOWN

        val visualState = when {
            hidden -> WaterTankVisualState.HIDDEN
            connected && activeC11 -> WaterTankVisualState.EMPTY
            !effectiveRecord.calibrated -> WaterTankVisualState.UNCALIBRATED
            effectiveRecord.remainingTenthsMl <= 0 -> WaterTankVisualState.EMPTY
            connected && activeC16 -> WaterTankVisualState.TAIL_WATER_C16
            effectiveRecord.isLowByPrediction -> WaterTankVisualState.LOW
            else -> WaterTankVisualState.NORMAL
        }
        return WaterTankDisplayState(
            record = effectiveRecord,
            visualState = visualState,
            connected = connected,
            activeC11 = connected && activeC11,
            activeC16 = connected && activeC16,
            undoActive = undoActive,
            undoSnapshot = undo.takeIf { undoActive },
        )
    }
}

internal object WaterTankFormatter {
    /** Honest rounded volume for Home bar: >= 1000 mL -> 1 decimal L; < 1000 mL -> nearest 10 mL (min 10 mL if > 0). */
    fun formatHonestVolume(remainingTenthsMl: Int): String {
        val safeTenths = remainingTenthsMl.coerceAtLeast(0)
        if (safeTenths == 0) return "0 mL"
        val ml = (safeTenths + 5) / 10
        return if (ml >= 1000) {
            val tenthsLiter = ((ml + 50) / 100)
            String.format(Locale.US, "%.1f L", tenthsLiter / 10.0)
        } else {
            val rounded10 = (((ml + 5) / 10) * 10).coerceAtLeast(10)
            "$rounded10 mL"
        }
    }

    /** Detail sheet hero remaining volume: rounded to nearest 10 mL with comma grouping (e.g. `1,260 mL`). */
    fun formatDetailRemainingMl(remainingTenthsMl: Int): String {
        val safeTenths = remainingTenthsMl.coerceAtLeast(0)
        if (safeTenths == 0) return "0 mL"
        val ml = (safeTenths + 5) / 10
        val rounded10 = (((ml + 5) / 10) * 10).coerceAtLeast(10)
        return String.format(Locale.US, "%,d mL", rounded10)
    }

    /** Exact comma-grouped mL for capacity CTA (e.g. `1,800 mL`). */
    fun formatExactCapacityMl(capacityMl: Int): String =
        String.format(Locale.US, "%,d mL", capacityMl.coerceAtLeast(0))

    /** Honest dispensed volume (0.1 mL internal -> integer mL or L). */
    fun formatDispensedVolume(dispensedTenthsMl: Int): String {
        val ml = ((dispensedTenthsMl.coerceAtLeast(0) + 5) / 10)
        return if (ml >= 1000) {
            String.format(Locale.US, "%.2f L", ml / 1000.0)
        } else {
            "$ml mL"
        }
    }

    /** Threshold volume preview in Settings (e.g. `360 mL` or `1.0 L`). */
    fun formatThresholdMl(capacityMl: Int, thresholdPercent: Int): String {
        val ml = ((capacityMl * thresholdPercent) / 100.0).roundToInt()
        val rounded10 = (((ml + 5) / 10) * 10).coerceAtLeast(10)
        return if (rounded10 >= 1000) {
            String.format(Locale.US, "%.1f L", rounded10 / 1000.0)
        } else {
            "$rounded10 mL"
        }
    }
}

/**
 * Stateful telemetry consumer that converts raw `0x83`/`0x40`/`0x80` notifications and
 * `HotSwitchExecutionController` stitched water totals into durable [WaterTankRecord] updates.
 */
internal class WaterTankMeter(
    private val store: WaterTankStoreContract,
    private val onSpikeRejected: (address: String, rawTenths: Int, prevTenths: Int, dtMs: Long) -> Unit = { _, _, _, _ -> },
) {
    private data class DisconnectContext(
        val address: String,
        val lastHighWaterTenths: Int,
        val lastElapsedSec: Int,
        val disconnectedAtMs: Long,
    )

    private var activeAddress: String? = null
    private var activeGeneration: Long = -1L
    private var baselineCupSyncedGeneration: Long = -1L
    private var segmentHighTenths: Int = 0
    private var lastExtractionAtMs: Long? = null
    private var lastExtractionElapsedSec: Int = 0
    private var hotSwitchLastStitchedTenths: Int? = null
    private var unflushedDeltaTenths: Int = 0
    private var disconnectContext: DisconnectContext? = null
    private var activeC11Flag: Boolean = false
    private var activeC16Flag: Boolean = false
    private var wasWaterAlarmActive: Boolean = false

    val activeC11: Boolean get() = activeC11Flag
    val activeC16: Boolean get() = activeC16Flag

    fun resetSessionState() {
        activeAddress = null
        activeGeneration = -1L
        baselineCupSyncedGeneration = -1L
        segmentHighTenths = 0
        lastExtractionAtMs = null
        lastExtractionElapsedSec = 0
        hotSwitchLastStitchedTenths = null
        unflushedDeltaTenths = 0
        disconnectContext = null
        activeC11Flag = false
        activeC16Flag = false
        wasWaterAlarmActive = false
    }

    /** Called on coffee disconnect or service shutdown: flushes buffered delta and saves reconnect context. */
    fun onDisconnected(address: String?, nowElapsedMs: Long) {
        val normalized = normalizeAddressOrNull(address) ?: activeAddress
        if (normalized != null) {
            flushPending(normalized)
            if (segmentHighTenths > 0 && lastExtractionAtMs != null) {
                disconnectContext = DisconnectContext(
                    address = normalized,
                    lastHighWaterTenths = segmentHighTenths,
                    lastElapsedSec = lastExtractionElapsedSec,
                    disconnectedAtMs = nowElapsedMs,
                )
            }
        }
        segmentHighTenths = 0
        lastExtractionAtMs = null
        lastExtractionElapsedSec = 0
        hotSwitchLastStitchedTenths = null
        activeC11Flag = false
        activeC16Flag = false
        wasWaterAlarmActive = false
    }

    /**
     * Observes raw unprojected coffee notifications (`Settings`, `IdleTelemetry`, `ExtractionTelemetry`).
     * For active `0x02` hot-switch curves, callers should pass `deferToHotSwitch = true` for `0x80`
     * frames and then invoke [observeHotSwitchStitchedWater] with the controller's stitched total.
     */
    fun observeRawFrame(
        address: String?,
        generation: Long,
        frame: HoyiMessage,
        nowElapsedMs: Long,
        deferToHotSwitch: Boolean = false,
    ) {
        val normalized = normalizeAddressOrNull(address) ?: return
        ensureSession(normalized, generation)
        store.touchActiveMachine(normalized)

        when (frame) {
            is Settings -> observeSettings(normalized, generation, frame)
            is IdleTelemetry -> observeIdle(normalized, generation, frame)
            is ExtractionTelemetry -> {
                if (!deferToHotSwitch) {
                    hotSwitchLastStitchedTenths = null
                    observeRawExtraction(normalized, frame, nowElapsedMs)
                }
            }
            else -> Unit
        }
    }

    /** Consumes stitched monotonic water from an active [HotSwitchExecutionController]. */
    fun observeHotSwitchStitchedWater(
        address: String?,
        generation: Long,
        stitchedWaterTenthsMl: Int,
        brewWait: Boolean,
        nowElapsedMs: Long,
    ) {
        val normalized = normalizeAddressOrNull(address) ?: return
        ensureSession(normalized, generation)
        if (brewWait) return
        val record = store.recordFor(normalized)
        if (!record.enabled || record.lastWaterSupply == WaterSupplyMode.PLUMBED) return
        val safeStitched = stitchedWaterTenthsMl.coerceAtLeast(0)
        val prev = hotSwitchLastStitchedTenths
        val dtMs = lastExtractionAtMs?.let { (nowElapsedMs - it).coerceAtLeast(0L) } ?: 1000L
        if (prev == null) {
            if (safeStitched > 0 && isPlausibleDelta(safeStitched, dtMs)) {
                applyConsumptionDelta(normalized, safeStitched)
            } else if (safeStitched > 0) {
                onSpikeRejected(normalized, safeStitched, 0, dtMs)
                return
            }
            hotSwitchLastStitchedTenths = safeStitched
            lastExtractionAtMs = nowElapsedMs
            return
        }
        if (safeStitched > prev) {
            val delta = safeStitched - prev
            if (!isPlausibleDelta(delta, dtMs)) {
                onSpikeRejected(normalized, safeStitched, prev, dtMs)
                return
            }
            applyConsumptionDelta(normalized, delta)
            hotSwitchLastStitchedTenths = safeStitched
            lastExtractionAtMs = nowElapsedMs
        } else if (safeStitched < prev) {
            // New hot-switch shot started without intervening idle frame
            if (safeStitched <= 5) {
                if (safeStitched > 0) applyConsumptionDelta(normalized, safeStitched)
                hotSwitchLastStitchedTenths = safeStitched
                lastExtractionAtMs = nowElapsedMs
            }
        }
    }

    private fun ensureSession(normalized: String, generation: Long) {
        if (activeAddress != normalized || activeGeneration != generation) {
            activeAddress?.let { prev -> flushPending(prev) }
            activeAddress = normalized
            activeGeneration = generation
            segmentHighTenths = 0
            lastExtractionAtMs = null
            lastExtractionElapsedSec = 0
            hotSwitchLastStitchedTenths = null
            activeC11Flag = false
            activeC16Flag = false
            wasWaterAlarmActive = false
        }
    }

    private fun observeSettings(address: String, generation: Long, frame: Settings) {
        val supply = if (frame.flags and 0x02 != 0) WaterSupplyMode.PLUMBED else WaterSupplyMode.TANK
        val filter = frame.filterInstalled
        val cupCount = frame.cupCount
        val record = store.recordFor(address)
        val driftUpdate = computeCupDriftUpdate(record, generation, cupCount)
        if (record.lastWaterSupply != supply ||
            record.lastFilterInstalled != filter ||
            driftUpdate != null
        ) {
            val next = record.copy(
                lastWaterSupply = supply,
                lastFilterInstalled = filter,
                lastKnownCupCount = driftUpdate?.first ?: record.lastKnownCupCount,
                offlineDriftCups = driftUpdate?.second ?: record.offlineDriftCups,
            )
            store.saveRecord(next, persistNow = true)
        }
    }

    private fun observeIdle(address: String, generation: Long, frame: IdleTelemetry) {
        // Returning to idle finishes any active extraction segment and flushes buffered consumption.
        if (segmentHighTenths > 0 || hotSwitchLastStitchedTenths != null) {
            segmentHighTenths = 0
            lastExtractionAtMs = null
            lastExtractionElapsedSec = 0
            hotSwitchLastStitchedTenths = null
            disconnectContext = null
            flushPending(address)
        }

        val c11 = (frame.alarmBits and WaterTankPolicy.C11_MASK) != 0
        val c16 = (frame.alarmBits and WaterTankPolicy.C16_MASK) != 0
        activeC11Flag = c11
        activeC16Flag = c16

        val record = store.recordFor(address)
        val driftUpdate = computeCupDriftUpdate(record, generation, frame.cupCount)
        var next = record
        if (driftUpdate != null) {
            next = next.copy(
                lastKnownCupCount = driftUpdate.first,
                offlineDriftCups = driftUpdate.second,
            )
        }

        val tankActive = next.enabled && next.lastWaterSupply != WaterSupplyMode.PLUMBED
        if (tankActive) {
            if (c11) {
                wasWaterAlarmActive = true
                if (next.remainingTenthsMl != 0 || next.refillPromptPending) {
                    next = next.copy(
                        remainingTenthsMl = 0,
                        refillPromptPending = false,
                    )
                }
            } else if (c16) {
                wasWaterAlarmActive = true
                if (next.calibrated && next.remainingTenthsMl > WaterTankPolicy.C16_ANCHOR_REMAINING_TENTHS_ML) {
                    next = next.copy(
                        remainingTenthsMl = WaterTankPolicy.C16_ANCHOR_REMAINING_TENTHS_ML,
                        refillPromptPending = false,
                    )
                }
            } else if (wasWaterAlarmActive) {
                wasWaterAlarmActive = false
                if (!next.refillPromptPending) {
                    next = next.copy(refillPromptPending = true)
                }
            }
        } else if (!c11 && !c16) {
            wasWaterAlarmActive = false
        }

        if (next != record) {
            store.saveRecord(next, persistNow = true)
        }
    }

    private fun observeRawExtraction(address: String, frame: ExtractionTelemetry, nowElapsedMs: Long) {
        if (frame.brewWait) return
        val record = store.recordFor(address)
        if (!record.enabled || record.lastWaterSupply == WaterSupplyMode.PLUMBED) return

        val rawWater = frame.totalWaterTenthsMl.coerceAtLeast(0)
        val rawElapsed = frame.elapsedSeconds.coerceAtLeast(0)
        val prevAtMs = lastExtractionAtMs

        // First extraction frame of a new segment
        if (segmentHighTenths == 0 && prevAtMs == null) {
            val ctx = disconnectContext
            disconnectContext = null
            if (ctx != null &&
                ctx.address == address &&
                nowElapsedMs >= ctx.disconnectedAtMs &&
                nowElapsedMs - ctx.disconnectedAtMs <= WaterTankPolicy.RECONNECT_CONTINUATION_WINDOW_MS &&
                rawElapsed >= ctx.lastElapsedSec &&
                rawWater >= ctx.lastHighWaterTenths
            ) {
                val gapMs = (nowElapsedMs - ctx.disconnectedAtMs).coerceAtLeast(1000L)
                val delta = rawWater - ctx.lastHighWaterTenths
                if (delta > 0 && isPlausibleDelta(delta, gapMs, allowReconnectGap = true)) {
                    applyConsumptionDelta(address, delta)
                } else if (delta > 0) {
                    onSpikeRejected(address, rawWater, ctx.lastHighWaterTenths, gapMs)
                    return
                }
                segmentHighTenths = rawWater
                lastExtractionAtMs = nowElapsedMs
                lastExtractionElapsedSec = rawElapsed
                return
            }

            // Attached mid-shot without disconnect history: anchor to current reading to avoid unknown bulk deduction.
            if (rawElapsed > 2 && rawWater > 20) {
                segmentHighTenths = rawWater
                lastExtractionAtMs = nowElapsedMs
                lastExtractionElapsedSec = rawElapsed
                return
            }

            if (rawWater > 0) {
                val initialWindowMs = maxOf(rawElapsed.toLong() * 1000L, 1000L)
                if (!isPlausibleDelta(rawWater, initialWindowMs)) {
                    onSpikeRejected(address, rawWater, 0, initialWindowMs)
                    return
                }
                applyConsumptionDelta(address, rawWater)
            }
            segmentHighTenths = rawWater
            lastExtractionAtMs = nowElapsedMs
            lastExtractionElapsedSec = rawElapsed
            return
        }

        // Ongoing segment
        val dtMs = prevAtMs?.let { (nowElapsedMs - it).coerceAtLeast(0L) } ?: 1000L
        if (rawWater > segmentHighTenths) {
            val delta = rawWater - segmentHighTenths
            if (!isPlausibleDelta(delta, dtMs)) {
                onSpikeRejected(address, rawWater, segmentHighTenths, dtMs)
                return
            }
            applyConsumptionDelta(address, delta)
            segmentHighTenths = rawWater
            lastExtractionAtMs = nowElapsedMs
            lastExtractionElapsedSec = rawElapsed
        } else if (rawWater < segmentHighTenths) {
            // Back-to-back segment reset without an intervening IdleTelemetry frame.
            val clearReset = (rawElapsed <= 1 && rawElapsed < lastExtractionElapsedSec) ||
                (rawWater <= 5 && segmentHighTenths >= 20)
            if (clearReset) {
                flushPending(address)
                if (rawWater > 0 && isPlausibleDelta(rawWater, 1000L)) {
                    applyConsumptionDelta(address, rawWater)
                }
                segmentHighTenths = rawWater
                lastExtractionAtMs = nowElapsedMs
                lastExtractionElapsedSec = rawElapsed
            } else {
                lastExtractionAtMs = nowElapsedMs
            }
        } else {
            lastExtractionAtMs = nowElapsedMs
            lastExtractionElapsedSec = maxOf(lastExtractionElapsedSec, rawElapsed)
        }
    }

    private fun computeCupDriftUpdate(
        record: WaterTankRecord,
        generation: Long,
        reportedCupCount: Int,
    ): Pair<Int, Int>? {
        if (reportedCupCount < 0) return null
        val prev = record.lastKnownCupCount
        if (baselineCupSyncedGeneration != generation) {
            baselineCupSyncedGeneration = generation
            if (prev == null) {
                return reportedCupCount to record.offlineDriftCups
            }
            if (reportedCupCount > prev) {
                val delta = reportedCupCount - prev
                val nextDrift = if (record.enabled && record.calibrated && record.lastWaterSupply != WaterSupplyMode.PLUMBED) {
                    record.offlineDriftCups + delta
                } else {
                    record.offlineDriftCups
                }
                return reportedCupCount to nextDrift
            }
            if (reportedCupCount < prev) {
                // User reset machine cup count; never count downward jump as drift.
                return reportedCupCount to record.offlineDriftCups
            }
            return null
        }
        // Same connected session: keep lastKnownCupCount synced without adding offline drift.
        return if (prev != reportedCupCount) reportedCupCount to record.offlineDriftCups else null
    }

    private fun applyConsumptionDelta(address: String, deltaTenthsMl: Int) {
        if (deltaTenthsMl <= 0) return
        val record = store.recordFor(address)
        if (!record.enabled || record.lastWaterSupply == WaterSupplyMode.PLUMBED) return
        val nextRemaining = if (record.calibrated) {
            (record.remainingTenthsMl - deltaTenthsMl).coerceAtLeast(0)
        } else {
            record.remainingTenthsMl
        }
        val nextDispensed = if (record.calibrated) {
            record.cycleDispensedTenthsMl + deltaTenthsMl
        } else {
            record.cycleDispensedTenthsMl
        }
        val updated = record.copy(
            remainingTenthsMl = nextRemaining,
            cycleDispensedTenthsMl = nextDispensed,
        )
        unflushedDeltaTenths += deltaTenthsMl
        val shouldPersist = unflushedDeltaTenths >= WaterTankPolicy.PERSIST_DELTA_TENTHS_ML
        if (shouldPersist) {
            unflushedDeltaTenths = 0
        }
        store.saveRecord(updated, persistNow = shouldPersist)
    }

    private fun flushPending(address: String) {
        if (unflushedDeltaTenths > 0) {
            unflushedDeltaTenths = 0
            store.flush(address)
        }
    }

    private fun isPlausibleDelta(
        deltaTenthsMl: Int,
        dtMs: Long,
        allowReconnectGap: Boolean = false,
    ): Boolean {
        if (deltaTenthsMl <= 0) return false
        val effectiveWindowSec = maxOf(dtMs / 1000.0, 1.0)
        val equivalentFlowTenthsPerSec = deltaTenthsMl / effectiveWindowSec
        if (equivalentFlowTenthsPerSec > WaterTankPolicy.MAX_EQUIVALENT_FLOW_TENTHS_PER_SEC) return false
        if (!allowReconnectGap && deltaTenthsMl > WaterTankPolicy.MAX_SINGLE_STEP_DELTA_TENTHS_ML) return false
        if (allowReconnectGap && deltaTenthsMl > WaterTankPolicy.MAX_CAPACITY_ML * 10) return false
        return true
    }

    companion object {
        fun normalizeAddressOrNull(address: String?): String? =
            runCatching { address?.let(MachineLeverRecipeStore::normalizeAddress) }.getOrNull()
    }
}

internal interface WaterTankStoreContract {
    fun recordFor(address: String): WaterTankRecord
    fun saveRecord(record: WaterTankRecord, persistNow: Boolean = true)
    fun flush(address: String)
    fun touchActiveMachine(address: String)
}
