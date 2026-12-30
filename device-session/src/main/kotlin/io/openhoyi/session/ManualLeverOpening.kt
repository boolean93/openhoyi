package io.openhoyi.session

import io.openhoyi.protocol.ExtractionTelemetry

/**
 * Extracts left-lever manual opening percentage (0..100%) from 0x80 telemetry byte[12].
 *
 * Strictly guarded to left-lever manual slots (6 or 7) during active brewing (valveOpen && !brewWait).
 * Automatic curve slots (1..5, 8) and right-lever auto (slot 9) reuse byte[12] as recipe target
 * temperature (°C) and must always return null here.
 */
object ManualLeverOpening {
    val MANUAL_LEVER_SLOTS: Set<Int> = setOf(6, 7)
    const val MIN_PERCENT: Int = 0
    const val MAX_PERCENT: Int = 100

    fun extractPercent(frame: ExtractionTelemetry): Int? {
        if (frame.slotOrPhase !in MANUAL_LEVER_SLOTS) return null
        if (!frame.valveOpen || frame.brewWait) return null
        return frame.manualStageRaw.takeIf { it in MIN_PERCENT..MAX_PERCENT }
    }
}
