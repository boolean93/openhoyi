package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.DeviceState
import org.junit.Assert.assertEquals
import org.junit.Test

class MachineHomeReadingsTest {
    private val raw = ByteFrame(byteArrayOf())

    @Test fun freshIdleUsesBothIndependentBoilerSensorsIncludingZero() {
        val frame = IdleTelemetry(9315, 12420, 0, 17, 0, 0, 1, 0, raw)
        val result = MachineHomeReadings.from(
            LiveTelemetry.machine(frame, DeviceState.READY, 1000, 2500),
            brewCompensationTenthsC = 0,
        )
        assertEquals("93.15 °C", result.brewTemperature)
        assertEquals("0.0 bar", result.brewPressure)
        assertEquals("124.20 °C", result.steamTemperature)
        assertEquals("1.7 bar", result.steamPressure)
    }

    @Test fun extractionNeverInventsSteamValues() {
        val frame = ExtractionTelemetry(1, 8, 93, 45, 9450, 20, 0, 0, raw)
        val result = MachineHomeReadings.from(
            LiveTelemetry.machine(frame, DeviceState.READY, 1000, 1000),
            brewCompensationTenthsC = 0,
        )
        assertEquals("94.50 °C", result.brewTemperature)
        assertEquals("9.3 bar", result.brewPressure)
        assertEquals("—", result.steamTemperature)
        assertEquals("—", result.steamPressure)
    }

    @Test fun appliesBrewCompensationWithoutAlteringSteamTemperature() {
        val idle = IdleTelemetry(9600, 12420, 4, 17, 0, 0, 1, 0, raw)
        val plusOne = MachineHomeReadings.from(idle, brewCompensationTenthsC = 10)
        assertEquals("95.00 °C", plusOne.brewTemperature)
        assertEquals("124.20 °C", plusOne.steamTemperature)

        val plusFive = MachineHomeReadings.from(idle, brewCompensationTenthsC = 50)
        assertEquals("91.00 °C", plusFive.brewTemperature)
        assertEquals("124.20 °C", plusFive.steamTemperature)

        val minusOne = MachineHomeReadings.from(idle, brewCompensationTenthsC = -10)
        assertEquals("97.00 °C", minusOne.brewTemperature)
        assertEquals("124.20 °C", minusOne.steamTemperature)

        val extraction = ExtractionTelemetry(1, 8, 93, 45, 9600, 20, 0, 0, raw)
        assertEquals("95.00 °C", MachineHomeReadings.from(extraction, brewCompensationTenthsC = 10).brewTemperature)
    }

    @Test fun missingTrustedCompensationBlanksOnlyBrewTemperature() {
        val idle = IdleTelemetry(9600, 12420, 4, 17, 0, 0, 1, 0, raw)
        val result = MachineHomeReadings.from(idle, brewCompensationTenthsC = null)
        assertEquals("—", result.brewTemperature)
        assertEquals("0.4 bar", result.brewPressure)
        assertEquals("124.20 °C", result.steamTemperature)
        assertEquals("1.7 bar", result.steamPressure)

        val extraction = ExtractionTelemetry(1, 8, 93, 45, 9600, 20, 0, 0, raw)
        val extResult = MachineHomeReadings.from(extraction, brewCompensationTenthsC = null)
        assertEquals("—", extResult.brewTemperature)
        assertEquals("9.3 bar", extResult.brewPressure)
    }

    @Test fun staleOrDisconnectedFrameClearsAllFourValues() {
        val frame = IdleTelemetry(9315, 12420, 60, 17, 0, 0, 1, 0, raw)
        val empty = MachineHomeReadings("—", "—", "—", "—")
        assertEquals(empty, MachineHomeReadings.from(LiveTelemetry.machine(frame, DeviceState.READY, 1000, 2501), 0))
        assertEquals(empty, MachineHomeReadings.from(LiveTelemetry.machine(frame, DeviceState.DISCONNECTED, 2499, 2500), 0))
    }
}
