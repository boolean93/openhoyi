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
        assertNull(controller.stopReason)
        assertTrue(controller.stopIssued)
        assertFalse(controller.weightStopArmed)
        controller.onStopResult(StopReason.TARGET_WEIGHT, RightLeverAutoController.StopOutcome.SUCCEEDED)
        assertEquals(StopReason.TARGET_WEIGHT, controller.stopReason)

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
        assertNull(modeController.stopReason)
        modeController.onStopResult(StopReason.MANUAL, RightLeverAutoController.StopOutcome.SUCCEEDED)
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
    fun manualLeverFrameDowngradesEvenDuringBrewWaitAndDisarmsAllControl() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 0)
        )
        controller.begin("shot-6", 1000L, exp)
        // Subsequent active frame reports slot 7 (left manual lever) with brewWait bit (0x20) set
        assertNull(controller.observeMachineFrame(frame(slotOrPhase = 7, elapsedSeconds = 2, statusBits = 0x60), 2000L))
        assertFalse(controller.active)
        assertFalse(controller.weightStopArmed)
        assertFalse(controller.requestManualStop())
    }

    @Test
    fun scaleDisconnectLateAttachOrEpochChangeDisarmsAutoTareAndWeightStop() {
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 0)
        )
        // Case 1: Scale disconnects mid-shot and reconnects under a new epoch with raw cup weight
        val reconnected = RightLeverAutoController()
        reconnected.begin("shot-7", 1000L, exp, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(RightLeverAutoController.Action.TARE, reconnected.evaluate(2500L, true, true, true, WeightReading(12000, 2450L), scaleEpoch = 1L))
        reconnected.onTareResult(true, 2550L)
        reconnected.evaluate(2900L, true, true, true, WeightReading(0, 2800L), scaleEpoch = 1L)
        reconnected.onScaleDisconnected()
        assertFalse(reconnected.weightStopArmed)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            reconnected.evaluate(10000L, true, true, true, WeightReading(15000, 9950L), scaleEpoch = 2L),
        )

        // Case 2: Scale not ready at start connects late at 8s -> never tares or stops mid-shot
        val lateScale = RightLeverAutoController()
        lateScale.begin("shot-8", 1000L, exp, initialElapsedSeconds = 0, scaleReadyAtStart = false, initialScaleEpoch = 1L)
        assertFalse(lateScale.weightStopArmed)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            lateScale.evaluate(9000L, true, true, true, WeightReading(3500, 8950L), scaleEpoch = 2L),
        )

        // Case 3: App attaches mid-shot when machine elapsedSeconds > 2 -> never tares or stops
        val lateAttach = RightLeverAutoController()
        lateAttach.begin("shot-9", 1000L, exp, initialElapsedSeconds = 6, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertFalse(lateAttach.weightStopArmed)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            lateAttach.evaluate(3000L, true, true, true, WeightReading(3500, 2950L), scaleEpoch = 1L),
        )
    }

    @Test
    fun failedStopNeverAutoRetriesButKeepsManualRedStopAvailable() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2000, 0)
        )
        controller.begin("shot-10", 1000L, exp)
        controller.evaluate(2500L, true, true, true, WeightReading(0, 2450L))
        controller.onTareResult(true, 2550L)
        controller.evaluate(2900L, true, true, true, WeightReading(0, 2800L))
        controller.observeMachineFrame(frame(elapsedSeconds = 8), 9000L)

        assertEquals(
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT,
            controller.evaluate(9100L, true, true, true, WeightReading(2100, 9050L)),
        )
        // Transport failed before sending
        controller.onStopResult(StopReason.TARGET_WEIGHT, RightLeverAutoController.StopOutcome.NOT_SENT)
        assertNull(controller.stopReason)
        // Auto-stop never retries automatically
        assertFalse(controller.weightStopArmed)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(9600L, true, true, true, WeightReading(2500, 9550L)),
        )
        // Explicit user tap on the red Stop button still works
        assertTrue(controller.requestManualStop())
        assertFalse(controller.requestManualStop()) // blocked while in-flight
        controller.onStopResult(StopReason.MANUAL, RightLeverAutoController.StopOutcome.SUCCEEDED)
        assertEquals(StopReason.MANUAL, controller.stopReason)
    }

    @Test
    fun externalTareDispatchCoordinatesBaselineWithoutDuplicateTare() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 100)
        )
        controller.begin("shot-11", 1000L, exp)
        controller.onExternalTareDispatched(2500L)
        assertTrue(controller.tareRequested)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(2500L, true, true, scaleCanTare = true, WeightReading(18000, 2450L)),
        )
        controller.onTareResult(true, 2550L)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(2800L, true, true, scaleCanTare = false, WeightReading(10, 2750L)),
        )
        assertEquals(10, controller.baselineHundredthsGram)
        assertTrue(controller.tareConfirmed)
        controller.observeMachineFrame(frame(elapsedSeconds = 8), 9000L)
        assertEquals(
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT,
            controller.evaluate(9100L, true, true, scaleCanTare = false, WeightReading(2710, 9050L)),
        )
    }

    @Test
    fun cupPlacementRebasePreventsFalseStopOnCupWeightAndStopsAtTrueTarget() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 100)
        )
        controller.begin("shot-12", 1000L, exp)
        controller.onExternalTareDispatched(1000L)
        controller.onTareResult(true, 1150L)
        controller.evaluate(1300L, true, true, scaleCanTare = false, WeightReading(0, 1280L))
        assertEquals(0, controller.baselineHundredthsGram)

        // At t=5.5s (past 2.5s fallback delay!), user places 150g cup onto empty scale
        controller.onCupPlacementRebaseStart(5500L)
        assertNull(controller.baselineHundredthsGram)
        // Must NOT immediately lock 150g fallback or stop while settling
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(5650L, true, true, scaleCanTare = false, WeightReading(15000, 5620L)),
        )
        assertNull(controller.baselineHundredthsGram)

        // Cup settles -> re-tare dispatched and succeeds -> zero baseline locked at 6.1s
        controller.onExternalTareDispatched(5850L, allowRetare = true)
        controller.onTareResult(true, 6000L)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(6150L, true, true, scaleCanTare = false, WeightReading(10, 6120L)),
        )
        assertEquals(10, controller.baselineHundredthsGram)
        assertTrue(controller.tareConfirmed)

        // At 8s: stops accurately when true net liquid + compensation reaches 28g
        controller.observeMachineFrame(frame(elapsedSeconds = 8), 9000L)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(9050L, true, true, scaleCanTare = false, WeightReading(2000, 9020L)),
        )
        assertEquals(
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT,
            controller.evaluate(9500L, true, true, scaleCanTare = false, WeightReading(2710, 9480L)),
        )
    }

    @Test
    fun cupPlacementCancelRestoresBaselineAndLateZeroAfterRetareStillRebases() {
        // 1. Cancel restores prior baseline without waiting for fallback
        val cancelled = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 2800, 0)
        )
        cancelled.begin("shot-13", 1000L, exp)
        cancelled.onExternalTareDispatched(1000L)
        cancelled.onTareResult(true, 1150L)
        cancelled.evaluate(1300L, true, true, scaleCanTare = false, WeightReading(10, 1280L))
        assertEquals(10, cancelled.baselineHundredthsGram)
        cancelled.onCupPlacementRebaseStart(2500L)
        assertNull(cancelled.baselineHundredthsGram)
        cancelled.onCupPlacementRebaseCancelled()
        assertEquals(10, cancelled.baselineHundredthsGram)
        assertTrue(cancelled.tareConfirmed)

        // 2. Late zero arriving 2.7s after cup re-tare (7.6s into shot) still rebases off 150g fallback
        val lateRebase = RightLeverAutoController()
        lateRebase.begin("shot-14", 1000L, exp)
        lateRebase.onExternalTareDispatched(1000L)
        lateRebase.onTareResult(true, 1150L)
        lateRebase.evaluate(1300L, true, true, scaleCanTare = false, WeightReading(0, 1280L))
        lateRebase.onCupPlacementRebaseStart(5500L)
        lateRebase.onExternalTareDispatched(5900L, allowRetare = true)
        lateRebase.onTareResult(true, 6050L)
        // Fallback locks cup mass (150g) at 5900 + 2500 = 8400ms
        lateRebase.evaluate(8400L, true, true, scaleCanTare = false, WeightReading(15000, 8380L))
        assertEquals(15000, lateRebase.baselineHundredthsGram)
        // Scale zero arrives 200ms later (8600ms, within 5s of re-tare at 5900ms) -> rebases to 0g!
        lateRebase.evaluate(8600L, true, true, scaleCanTare = false, WeightReading(15, 8580L))
        assertEquals(15, lateRebase.baselineHundredthsGram)
        assertTrue(lateRebase.tareConfirmed)
    }

    @Test
    fun softwareTareBaselineAndCupPlacementRebaseStopRightLeverAtTargetWeight() {
        val controller = RightLeverAutoController()
        val exp = requireNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(pressureFixedHex, 3600, 100)
        )
        controller.begin("shot-sw-1", 1000L, exp)
        // Initial software baseline locked at 15.00g empty tray offset.
        controller.onSoftwareBaselineLocked(1500, 1100L)
        assertEquals(1500, controller.baselineHundredthsGram)
        assertTrue(controller.tareConfirmed)

        // Cup lands at 2.5s -> suspended while settling, then re-locked at 195.00g in software.
        controller.onCupPlacementRebaseStart(3500L)
        assertNull(controller.baselineHundredthsGram)
        controller.onSoftwareBaselineLocked(19500, 3850L)
        assertEquals(19500, controller.baselineHundredthsGram)
        assertTrue(controller.tareConfirmed)

        // At 8s: 195.00 + 34.90 + 1.00 comp = 35.90g < 36.00g -> does not stop yet.
        controller.observeMachineFrame(frame(elapsedSeconds = 8), 9000L)
        assertEquals(
            RightLeverAutoController.Action.NONE,
            controller.evaluate(9050L, true, true, scaleCanTare = false, WeightReading(22990, 9020L)),
        )
        // Reaches 195.00 + 35.00 + 1.00 comp = 36.00g -> STOP_TARGET_WEIGHT!
        assertEquals(
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT,
            controller.evaluate(9300L, true, true, scaleCanTare = false, WeightReading(23000, 9280L)),
        )
    }
}
