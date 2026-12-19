package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.BrewPreparation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ExtractionHeaderTemperatureTest {
    private val empty = ByteFrame(byteArrayOf())

    private fun idle(rawHundredthsC: Int) = IdleTelemetry(
        brewTemperatureHundredthsC = rawHundredthsC,
        steamTemperatureHundredthsC = 12400,
        brewPressureTenthsBar = 0,
        steamPressureTenthsBar = 12,
        sleepStateRaw = 0,
        alarmBits = 0,
        cupCount = 12,
        extraSensorRaw = 0,
        raw = empty,
    )

    private fun extraction(rawHundredthsC: Int) = ExtractionTelemetry(
        slotOrPhase = 1,
        elapsedSeconds = 12,
        pressureTenthsBar = 90,
        totalWaterTenthsMl = 250,
        brewTemperatureHundredthsC = rawHundredthsC,
        flowTenthsMlPerSecond = 18,
        statusBits = 64,
        manualStageRaw = 0,
        raw = empty,
    )

    @Test
    fun formatsIdleTelemetryTemperature() {
        val reading = ExtractionHeaderTemperature.format(idle(9320), compensationTenthsC = 0)
        assertTrue(reading.available)
        assertEquals("93.2 °C", reading.text)
    }

    @Test
    fun formatsExtractionTelemetryTemperature() {
        val reading = ExtractionHeaderTemperature.format(extraction(9285), compensationTenthsC = 0)
        assertTrue(reading.available)
        assertEquals("92.9 °C", reading.text)
    }

    @Test
    fun appliesPositiveZeroAndNegativeCompensationConsistentlyWithPreheatPolicy() {
        val frame = idle(9370)
        val plusOne = ExtractionHeaderTemperature.format(frame, compensationTenthsC = 10)
        assertTrue(plusOne.available)
        assertEquals("92.7 °C", plusOne.text)
        assertEquals(
            String.format(Locale.ROOT, "%.1f °C", BrewPreparation.correctedTemperature(9370, 10) / 100.0),
            plusOne.text,
        )

        val plusFive = ExtractionHeaderTemperature.format(extraction(9600), compensationTenthsC = 50)
        assertTrue(plusFive.available)
        assertEquals("91.0 °C", plusFive.text)

        val minusOne = ExtractionHeaderTemperature.format(idle(9370), compensationTenthsC = -10)
        assertTrue(minusOne.available)
        assertEquals("94.7 °C", minusOne.text)
    }

    @Test
    fun fallsBackToPlaceholderWhenFrameOrTrustedSettingsMissing() {
        val missingFrame = ExtractionHeaderTemperature.format(null, compensationTenthsC = 10)
        assertFalse(missingFrame.available)
        assertEquals("— °C", missingFrame.text)

        val missingSettingsIdle = ExtractionHeaderTemperature.format(idle(9370), compensationTenthsC = null)
        assertFalse(missingSettingsIdle.available)
        assertEquals("— °C", missingSettingsIdle.text)

        val missingSettingsExtraction = ExtractionHeaderTemperature.format(extraction(9370), compensationTenthsC = null)
        assertFalse(missingSettingsExtraction.available)
        assertEquals("— °C", missingSettingsExtraction.text)
    }

    @Test
    fun usesRootLocaleRegardlessOfDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val reading = ExtractionHeaderTemperature.format(idle(9370), compensationTenthsC = 10)
            assertEquals("92.7 °C", reading.text)
            assertEquals("92.7 / 95 °C", AutoPreheatButton.formatTemperatureLine(9270, 95))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
