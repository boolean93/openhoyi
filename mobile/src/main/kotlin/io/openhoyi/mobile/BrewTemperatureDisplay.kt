package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.BrewTemperaturePolicy
import java.util.Locale

/** Shared measured brew temperature conversion and formatting for live UI and read-only consumers. */
internal object BrewTemperatureDisplay {
    fun rawHundredthsC(frame: HoyiMessage?): Int? = when (frame) {
        is ExtractionTelemetry -> frame.brewTemperatureHundredthsC
        is IdleTelemetry -> frame.brewTemperatureHundredthsC
        else -> null
    }

    /**
     * Live brew temperature requires a trusted 0x83 compensation from the active connection.
     * Never guess 0 when settings are unavailable.
     */
    fun correctedOrNull(frame: HoyiMessage?, compensationTenthsC: Int?): Int? {
        val raw = rawHundredthsC(frame) ?: return null
        val comp = compensationTenthsC ?: return null
        return BrewTemperaturePolicy.correctedTemperature(raw, comp)
    }

    fun formatOneDecimal(hundredthsC: Int): String =
        String.format(Locale.ROOT, "%.1f", hundredthsC / 100.0)

    fun formatTwoDecimals(hundredthsC: Int): String =
        String.format(Locale.ROOT, "%.2f", hundredthsC / 100.0)
}
