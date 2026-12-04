package io.openhoyi.session

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RightLeverAutoControllerTest {
    private val raw = ByteFrame(ByteArray(13))

    // 0x08 stored recipe: pressureLogic=false, variableFlowLogic=false (变压·恒压), temp=92°C (0x5c)
    private val pressureFixedHex = "08025c0046001e5a000000960001900000000053"
    // 0x08 stored recipe: pressureLogic=true, variableFlowLogic=true (变流·快速), temp=92°C (0x5c)
    private val flowFastHex = "08c35c0046041428160000c806019000640000c4"

    private fun frame(
        slotOrPhase: Int = PassiveShotDetector.RIGHT_LEVER_AUTO_SLOT,
        elapsedSeconds: Int = 1,
        statusBits: Int = 0x40, // valveOpen=true, brewWait=false, pressureLogic=false, flow=false
        recipeTempC: Int = 92,
    ) = ExtractionTelemetry(slotOrPhase, elapsedSeconds, 80, 120, 9200, 15, statusBits, recipeTempC, raw)

    @Test
    fun taresAt1500msConfirmsZeroAndStopsAtTargetWithCompensation() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 150)
        )
        controller.begin("shot-1", 1000L, exp)
        assertNull(controller.observeMachineFrame(frame(elapsedSeconds = 1), 1500L))
        assertTrue(controller.weightStopArmed)

        // Before 1500ms elapsed: no tare yet
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(2400L, true, true, true, WeightReading(15000, 2350L)),
        )
        // At 1500ms elapsed (2500L): triggers one-shot tare
        assertEquals(
            RightLeverAutoController.Action.TARE,
            controller.evaluate(2500L, true, true, true, WeightReading(15000, 2450L)),
        )
        assertTrue(controller.tareRequested)
        controller.onTareResult(true, 2550L)

        // Near-zero reading after tare locks baseline=10 (0.10g)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(2900L, true, true, true, WeightReading(10, 2800L)),
        )
        assertEquals(10, controller.baselineHundredthsGram)
        assertTrue(controller.tareConfirmed)

        // Before 7s minimum brew time: even reaching target does not stop
        assertNull(controller.observeMachineFrame(frame(elapsedSeconds = 6), 7000L))
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(7100L, true, true, true, WeightReading(2700, 7050L)),
        )

        // At 7s: net = 2660 - 10 + 150 = 2800 >= 2800 -> STOP_TARGET_WEIGHT once
        assertNull(controller.observeMachineFrame(frame(elapsedSeconds = 7), 8000L))
        assertEquals(
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT,
            controller.evaluate(8100L, true, true, true, WeightReading(2660, 8050L)),
        )
        assertEquals(StopReason.TARGET_WEIGHT, controller.stopReason)
        assertTrue(controller.stopIssued)
        assertFalse(controller.weightStopArmed)

        // Subsequent higher readings never re-trigger stop
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(8500L, true, true, true, WeightReading(3200, 8450L)),
        )
    }

    @Test
    fun fallbackBaselineLocksWhenTareDoesNotZeroAndRebasesOnLateZero() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 3000, 0)
        )
        controller.begin("shot-2", 1000L, exp)
        assertEquals(
            RightLeverAutoController.Action.TARE,
            controller.evaluate(2500L, true, true, true, WeightReading(12000, 2450L)),
        )
        controller.onTareResult(false, 2600L)

        // At 2500ms elapsed (3500L): locks fallback baseline=12000 (120g cup)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(3500L, true, true, true, WeightReading(12000, 3450L)),
        )
        assertEquals(12000, controller.baselineHundredthsGram)

        // Late zero arrives at 4200L (within 5000ms window): rebases baseline to 5 (0.05g)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(4200L, true, true, true, WeightReading(5, 4150L)),
        )
        assertEquals(5, controller.baselineHundredthsGram)
        assertTrue(controller.tareConfirmed)
    }

    @Test
    fun staleScaleNeverTriggersWeightStop() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2000, 0)
        )
        controller.begin("shot-3", 1000L, exp)
        controller.evaluate(2500L, true, true, true, WeightReading(0, 2400L))
        controller.onTareResult(true, 2550L)
        controller.evaluate(2900L, true, true, true, WeightReading(0, 2800L))
        controller.observeMachineFrame(frame(elapsedSeconds = 10), 11000L)

        // Reading is 2000ms old (> 1500ms max age)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(11000L, true, true, true, WeightReading(2500, 9000L)),
        )
        assertFalse(controller.stopIssued)
    }

    @Test
    fun modeOrTemperatureMismatchDisarmsAutoStopButAllowsManualStop() {
        val modeController = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 0)
        )
        modeController.begin("shot-4", 1000L, exp)
        // Machine reports flow mode (low nibble = 1) while snapshot expected pressure fixed (0)
        assertEquals(
            RightLeverAutoController.MismatchReason.CONTROL_MODE,
            modeController.observeMachineFrame(frame(statusBits = 0x41, recipeTempC = 92), 1500L),
        )
        assertFalse(modeController.weightStopArmed)
        assertEquals(0, modeController.targetHundredthsGram)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            modeController.evaluate(10000L, true, true, true, WeightReading(4000, 9950L)),
        )
        // Manual stop is still allowed for right-lever auto
        assertTrue(modeController.requestManualStop())
        assertEquals(StopReason.MANUAL, modeController.stopReason)

        val tempController = RightLeverAutoController()
        val flowExp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(flowFastHex, 3000, 0)
        )
        tempController.begin("shot-5", 1000L, flowExp)
        // Matching mode (flow + fast => 0x11 | 0x40 = 0x51), but machine reports recipe temp 95 vs expected 92
        assertEquals(
            RightLeverAutoController.MismatchReason.TEMPERATURE,
            tempController.observeMachineFrame(frame(statusBits = 0x51, recipeTempC = 95), 1500L),
        )
        assertFalse(tempController.weightStopArmed)
    }

    @Test
    fun manualLeverFrameDowngradesAndDisarmsAllControl() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 0)
        )
        controller.begin("shot-6", 1000L, exp)
        // Subsequent active frame reports slot 7 (left manual lever)
        assertNull(controller.observeMachineFrame(frame(slotOrPhase = 7, elapsedSeconds = 2), 2000L))
        assertFalse(controller.active)
        assertFalse(controller.weightStopArmed)
        assertFalse(controller.requestManualStop())
    }
}
