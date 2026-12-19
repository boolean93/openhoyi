package io.openhoyi.mobile

import io.openhoyi.protocol.HoyiMessage

/** Single-value live brew temperature presentation for the extraction status header. */
internal object ExtractionHeaderTemperature {
    data class Reading(val text: String, val available: Boolean)

    fun format(frame: HoyiMessage?, compensationTenthsC: Int?): Reading {
        val hundredths = BrewTemperatureDisplay.correctedOrNull(frame, compensationTenthsC)
            ?: return Reading("— °C", available = false)
        return Reading(
            text = "${BrewTemperatureDisplay.formatOneDecimal(hundredths)} °C",
            available = true,
        )
    }
}
