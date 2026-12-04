package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry
import java.util.Locale

/** Single-value live brew temperature presentation for the extraction status header. */
internal object ExtractionHeaderTemperature {
    data class Reading(val text: String, val available: Boolean)

    fun format(frame: HoyiMessage?): Reading {
        val hundredths = when (frame) {
            is ExtractionTelemetry -> frame.brewTemperatureHundredthsC
            is IdleTelemetry -> frame.brewTemperatureHundredthsC
            else -> null
        } ?: return Reading("— °C", available = false)
        return Reading(
            text = String.format(Locale.ROOT, "%.1f °C", hundredths / 100.0),
            available = true,
        )
    }
}
