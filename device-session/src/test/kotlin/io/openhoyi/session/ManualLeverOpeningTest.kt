package io.openhoyi.session

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManualLeverOpeningTest {
    private val emptyRaw = ByteFrame(byteArrayOf())

    private fun frame(
        slotOrPhase: Int,
        manualStageRaw: Int,
        statusBits: Int = 0x40, // valveOpen = true, brewWait = false
    ) = ExtractionTelemetry(
        slotOrPhase = slotOrPhase,
        elapsedSeconds = 10,
        pressureTenthsBar = 85,
        totalWaterTenthsMl = 240,
        brewTemperatureHundredthsC = 9300,
        flowTenthsMlPerSecond = 20,
        statusBits = statusBits,
        manualStageRaw = manualStageRaw,
        raw = emptyRaw,
    )

    @Test
    fun extractsValidRangeForLeftLeverManualSlots6And7() {
        for (slot in listOf(6, 7)) {
            assertEquals(0, ManualLeverOpening.extractPercent(frame(slot, 0)))
            assertEquals(3, ManualLeverOpening.extractPercent(frame(slot, 3)))
            assertEquals(68, ManualLeverOpening.extractPercent(frame(slot, 68)))
            assertEquals(100, ManualLeverOpening.extractPercent(frame(slot, 100)))
        }
    }

    @Test
    fun rejectsInvalidOrOutOfRangeByte12Values() {
        for (slot in listOf(6, 7)) {
            assertNull(ManualLeverOpening.extractPercent(frame(slot, 0xFF)))
            assertNull(ManualLeverOpening.extractPercent(frame(slot, 101)))
            assertNull(ManualLeverOpening.extractPercent(frame(slot, -1)))
        }
    }

    @Test
    fun rejectsNonBrewingOrBrewWaitFramesEvenOnManualSlots() {
        for (slot in listOf(6, 7)) {
            // valveOpen = false
            assertNull(ManualLeverOpening.extractPercent(frame(slot, 50, statusBits = 0x00)))
            // valveOpen = true, brewWait = true
            assertNull(ManualLeverOpening.extractPercent(frame(slot, 50, statusBits = 0x60)))
            // valveOpen = false, brewWait = true
            assertNull(ManualLeverOpening.extractPercent(frame(slot, 50, statusBits = 0x20)))
        }
    }

    @Test
    fun neverMisreadsRecipeTargetTemperatureOnAutoOrRightLeverSlots() {
        // Auto curve slots 1..5 and temporary slot 8 reuse byte[12] for target temperature (°C).
        for (slot in listOf(0, 1, 2, 3, 4, 5, 8)) {
            assertNull("slot $slot must never expose lever opening", ManualLeverOpening.extractPercent(frame(slot, 93)))
            assertNull("slot $slot must never expose lever opening", ManualLeverOpening.extractPercent(frame(slot, 50)))
        }
        // Right-lever auto (slot 9) reports observed target temp (e.g. 92°C) in byte[12].
        assertNull("right-lever auto slot 9 must strictly return null", ManualLeverOpening.extractPercent(frame(9, 92)))
        assertNull("right-lever auto slot 9 must strictly return null", ManualLeverOpening.extractPercent(frame(9, 0)))
    }
}
