package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionHeaderTemperatureTest {
    private val empty = ByteFrame(byteArrayOf())

    @Test
    fun formatsIdleTelemetryTemperature() {
        val idle = IdleTelemetry(
            brewTemperatureHundredthsC = 9320,
            steamTemperatureHundredthsC = 12400,
            brewPressureTenthsBar = 0,
            steamPressureTenthsBar = 12,
            sleepStateRaw = 0,
            alarmBits = 0,
            cupCount = 12,
            extraSensorRaw = 0,
            raw = empty,
        )
        val reading = ExtractionHeaderTemperature.format(idle)
        assertTrue(reading.available)
        assertEquals("93.2 °C", reading.text)
    }

    @Test
    fun formatsExtractionTelemetryTemperature() {
        val extraction = ExtractionTelemetry(
            slotOrPhase = 1,
            elapsedSeconds = 12,
            pressureTenthsBar = 90,
            totalWaterTenthsMl = 250,
            brewTemperatureHundredthsC = 9285,
            flowTenthsMlPerSecond = 18,
            statusBits = 64,
            manualStageRaw = 0,
            raw = empty,
        )
        val reading = ExtractionHeaderTemperature.format(extraction)
        assertTrue(reading.available)
        assertEquals("92.9 °C", reading.text)
    }

    @Test
    fun fallsBackToPlaceholderWhenFrameMissing() {
        val reading = ExtractionHeaderTemperature.format(null)
        assertFalse(reading.available)
        assertEquals("— °C", reading.text)
    }
}
