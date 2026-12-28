package io.openhoyi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PassiveScaleTareControllerTest {
    @Test
    fun taresImmediatelyOnStartAndConfirmsFreshPostTareNearZeroBaseline() {
        val controller = PassiveScaleTareController()
        controller.begin("manual-1", startedAtMs = 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 3L)

        // Immediately at start (0 ms delay): single-shot tare requested
        assertEquals(
            PassiveScaleTareController.Action.TARE,
            controller.evaluate(1000L, scaleReady = true, scaleCanTare = true, reading = WeightReading(18000, 980L), scaleEpoch = 3L),
        )
        assertTrue(controller.tareRequested)

        // Never re-requests initial tare
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(1100L, scaleReady = true, scaleCanTare = true, reading = WeightReading(18000, 1080L), scaleEpoch = 3L),
        )

        // Zero before tare callback completes is not yet confirmed
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(1150L, scaleReady = true, scaleCanTare = true, reading = WeightReading(0, 1120L), scaleEpoch = 3L),
        )
        assertNull(controller.confirmedBaseline)

        // Tare callback succeeds; pre-tare zero cannot confirm, post-tare near-zero confirms
        controller.onTareResult(true, 1200L)
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(1200L, scaleReady = true, scaleCanTare = true, reading = WeightReading(0, 980L), scaleEpoch = 3L),
        )
        assertNull(controller.confirmedBaseline)

        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(1300L, scaleReady = true, scaleCanTare = true, reading = WeightReading(-15, 1280L), scaleEpoch = 3L),
        )
        assertEquals(
            PassiveScaleTareController.ConfirmedBaseline("manual-1", -15, 1280L, generation = 1),
            controller.confirmedBaseline,
        )

        // Smooth coffee extraction never triggers cup-placement re-tare
        for (sec in 2..15) {
            val t = 1000L + sec * 1000L
            val w = -15 + sec * 250 // 2.5 g/s smooth flow
            assertEquals(
                PassiveScaleTareController.Action.NONE,
                controller.evaluate(t, scaleReady = true, scaleCanTare = true, reading = WeightReading(w, t - 20L), scaleEpoch = 3L),
            )
        }
        assertFalse(controller.cupPlacementRetareUsed)
        assertEquals(
            PassiveScaleTareController.ConfirmedBaseline("manual-1", -15, 1280L, generation = 1),
            controller.confirmedBaseline,
        )
    }

    @Test
    fun detectsCupPlacedAfterLeverPullWaitsForSettleAndRetaresOnce() {
        val controller = PassiveScaleTareController()
        controller.begin("manual-cup", startedAtMs = 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)

        // Initial immediate tare on empty scale (0g)
        assertEquals(
            PassiveScaleTareController.Action.TARE,
            controller.evaluate(1000L, true, true, WeightReading(0, 980L), 1L),
        )
        controller.onTareResult(true, 1150L)
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(1250L, true, true, WeightReading(5, 1220L), 1L),
        )
        assertEquals(1, controller.confirmedBaseline?.generation)

        // Scale stays near zero until t=3000ms
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2900L, true, true, WeightReading(10, 2880L), 1L),
        )

        // User places 150g cup gently across two samples: 0.1g -> 22g -> 150g within 400ms
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3050L, true, true, WeightReading(2200, 3040L), 1L),
        )
        assertFalse(controller.cupPlacementPending)

        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3200L, true, true, WeightReading(15000, 3180L), 1L),
        )
        assertTrue(controller.cupPlacementPending)
        assertTrue(controller.reTaringForCupPlacement)
        assertNull(controller.confirmedBaseline) // Suspends old baseline so 150g is never shown as beverage yield

        // Still settling at +150ms (hand vibration > 1g resets settle anchor)
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3350L, true, true, WeightReading(15250, 3330L), 1L),
        )
        assertTrue(controller.cupPlacementPending)

        // Stable within ±1g for 300ms (3330 -> 3640): dispatches ONE cup-placement re-tare
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3500L, true, true, WeightReading(15220, 3480L), 1L),
        )
        // If StandaloneTare is still busy, waits cleanly without colliding
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3650L, true, true, WeightReading(15230, 3640L), 1L, tareBusy = true),
        )
        assertEquals(
            PassiveScaleTareController.Action.CUP_PLACEMENT_RETARE,
            controller.evaluate(3700L, true, true, WeightReading(15230, 3680L), 1L, tareBusy = false),
        )
        assertTrue(controller.cupPlacementRetareUsed)
        assertFalse(controller.cupPlacementPending)
        assertTrue(controller.reTaringForCupPlacement)

        // Re-tare succeeds and scale returns to 0g -> locks generation=2 baseline
        controller.onTareResult(true, 3850L)
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(4000L, true, true, WeightReading(12, 3980L), 1L),
        )
        assertEquals(
            PassiveScaleTareController.ConfirmedBaseline("manual-cup", 12, 3980L, generation = 2),
            controller.confirmedBaseline,
        )
        assertFalse(controller.reTaringForCupPlacement)

        // Even another huge jump never triggers a third tare
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(4300L, true, true, WeightReading(12000, 4280L), 1L),
        )
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(4700L, true, true, WeightReading(12000, 4680L), 1L),
        )
    }

    @Test
    fun cupPlacementGuardRejectsLateJumpsPostFlowJumpsAndCancelledLifts() {
        // 1. After >5g of coffee already flowed, a sudden jump does NOT re-tare
        val afterFlow = PassiveScaleTareController()
        afterFlow.begin("manual-flow", 1000L, 0, true, 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, afterFlow.evaluate(1000L, true, true, WeightReading(0, 980L), 1L))
        afterFlow.onTareResult(true, 1100L)
        afterFlow.evaluate(1200L, true, true, WeightReading(0, 1180L), 1L)
        afterFlow.evaluate(3000L, true, true, WeightReading(600, 2980L), 1L) // 6g liquid already accumulated
        afterFlow.evaluate(3200L, true, true, WeightReading(15000, 3180L), 1L)
        assertFalse(afterFlow.cupPlacementPending)
        assertEquals(1, afterFlow.confirmedBaseline?.generation)

        // 2. After 6s opening window, a sudden jump does NOT re-tare
        val late = PassiveScaleTareController()
        late.begin("manual-late", 1000L, 0, true, 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, late.evaluate(1000L, true, true, WeightReading(0, 980L), 1L))
        late.onTareResult(true, 1100L)
        late.evaluate(1200L, true, true, WeightReading(0, 1180L), 1L)
        late.evaluate(6800L, true, true, WeightReading(0, 6780L), 1L)
        late.evaluate(7200L, true, true, WeightReading(15000, 7180L), 1L)
        assertFalse(late.cupPlacementPending)

        // 3. Lifting cup back off before settle cancels pending re-tare and restores generation=1 baseline
        val lifted = PassiveScaleTareController()
        lifted.begin("manual-lift", 1000L, 0, true, 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, lifted.evaluate(1000L, true, true, WeightReading(0, 980L), 1L))
        lifted.onTareResult(true, 1100L)
        lifted.evaluate(1200L, true, true, WeightReading(5, 1180L), 1L)
        lifted.evaluate(2300L, true, true, WeightReading(5, 2280L), 1L)
        lifted.evaluate(2500L, true, true, WeightReading(15000, 2480L), 1L)
        assertTrue(lifted.cupPlacementPending)
        assertNull(lifted.confirmedBaseline)
        assertEquals(PassiveScaleTareController.Action.NONE, lifted.evaluate(2650L, true, true, WeightReading(5, 2630L), 1L))
        assertFalse(lifted.cupPlacementPending)
        assertFalse(lifted.cupPlacementRetareUsed)
        assertFalse(lifted.reTaringForCupPlacement)
        assertEquals(PassiveScaleTareController.ConfirmedBaseline("manual-lift", 5, 1180L, generation = 1), lifted.confirmedBaseline)

        // 4. Unstable weight past settle timeout aborts cleanly instead of force-taring
        val unstable = PassiveScaleTareController()
        unstable.begin("manual-unstable", 1000L, 0, true, 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, unstable.evaluate(1000L, true, true, WeightReading(0, 980L), 1L))
        unstable.onTareResult(true, 1100L)
        unstable.evaluate(1200L, true, true, WeightReading(0, 1180L), 1L)
        unstable.evaluate(2000L, true, true, WeightReading(0, 1980L), 1L)
        unstable.evaluate(2200L, true, true, WeightReading(15000, 2180L), 1L)
        assertTrue(unstable.cupPlacementPending)
        // Keeps bouncing >1g every 200ms until settle timeout (1500ms) -> aborts without re-taring
        assertEquals(PassiveScaleTareController.Action.NONE, unstable.evaluate(3000L, true, true, WeightReading(15300, 2980L), 1L))
        assertEquals(PassiveScaleTareController.Action.NONE, unstable.evaluate(3700L, true, true, WeightReading(15600, 3680L), 1L))
        assertFalse(unstable.cupPlacementPending)
        assertFalse(unstable.cupPlacementRetareUsed)
        assertTrue(unstable.retareFailed)
        assertFalse(unstable.reTaringForCupPlacement)
        // After abort, even returning to 0g never mints a phantom baseline
        assertEquals(PassiveScaleTareController.Action.NONE, unstable.evaluate(3900L, true, true, WeightReading(0, 3880L), 1L))
        assertNull(unstable.confirmedBaseline)

        // 5. Initial tare blocked past opening 2s window never fires mid-shot
        val busyStart = PassiveScaleTareController()
        busyStart.begin("manual-busy", 1000L, 0, true, 1L)
        assertEquals(PassiveScaleTareController.Action.NONE, busyStart.evaluate(1500L, true, true, WeightReading(0, 1480L), 1L, tareBusy = true))
        assertEquals(PassiveScaleTareController.Action.NONE, busyStart.evaluate(3500L, true, true, WeightReading(0, 3480L), 1L, tareBusy = false))
        assertFalse(busyStart.tareRequested)
    }

    @Test
    fun failedTareNonTareScaleLateAttachAndMidShotDisconnectStaySafe() {
        // 1. Failed tare never retries and never confirms baseline or cup-placement re-tare
        val failed = PassiveScaleTareController()
        failed.begin("manual-2", 1000L, initialElapsedSeconds = 1, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, failed.evaluate(1000L, true, true, WeightReading(0, 980L), 1L))
        failed.onTareResult(false, 1100L)
        assertEquals(PassiveScaleTareController.Action.NONE, failed.evaluate(1300L, true, true, WeightReading(0, 1280L), 1L))
        assertNull(failed.confirmedBaseline)
        assertEquals(PassiveScaleTareController.Action.NONE, failed.evaluate(2000L, true, true, WeightReading(15000, 1980L), 1L))
        assertFalse(failed.cupPlacementPending)

        // 2. Non-tare scale (e.g. Acaia AP / read-only) never dispatches tare or confirms tare proof
        val readOnly = PassiveScaleTareController()
        readOnly.begin("manual-3", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(PassiveScaleTareController.Action.NONE, readOnly.evaluate(1100L, true, false, WeightReading(0, 1080L), 1L))
        assertFalse(readOnly.tareRequested)
        assertNull(readOnly.confirmedBaseline)

        // 3. Mid-shot attach (elapsedSeconds > 2) or scale not ready at start never auto-tares
        val lateAttach = PassiveScaleTareController()
        lateAttach.begin("manual-4", 1000L, initialElapsedSeconds = 5, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertTrue(lateAttach.scaleDisarmed)
        assertEquals(PassiveScaleTareController.Action.NONE, lateAttach.evaluate(1000L, true, true, WeightReading(15000, 980L), 1L))
        assertFalse(lateAttach.tareRequested)

        val notReadyAtStart = PassiveScaleTareController()
        notReadyAtStart.begin("manual-5", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = false, initialScaleEpoch = 1L)
        assertTrue(notReadyAtStart.scaleDisarmed)
        assertEquals(PassiveScaleTareController.Action.NONE, notReadyAtStart.evaluate(1000L, true, true, WeightReading(15000, 980L), 1L))
        assertFalse(notReadyAtStart.tareRequested)

        // 4. Disconnect or epoch change permanently revokes confirmed baseline
        val dropped = PassiveScaleTareController()
        dropped.begin("manual-6", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 2L)
        assertEquals(PassiveScaleTareController.Action.TARE, dropped.evaluate(1000L, true, true, WeightReading(15000, 980L), 2L))
        dropped.onTareResult(true, 1100L)
        dropped.evaluate(1300L, true, true, WeightReading(10, 1280L), 2L)
        assertEquals(10, dropped.confirmedBaseline?.baselineHundredthsGram)
        dropped.onScaleDisconnected()
        assertTrue(dropped.scaleDisarmed)
        assertNull(dropped.confirmedBaseline)
        // Reconnecting under a new epoch does not restore the baseline
        dropped.evaluate(1800L, true, true, WeightReading(0, 1780L), 3L)
        assertNull(dropped.confirmedBaseline)
    }

    @Test
    fun nearZeroAfterPostTareWindowCannotFalselyConfirmBaseline() {
        val controller = PassiveScaleTareController()
        controller.begin("manual-7", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, controller.evaluate(1000L, true, true, WeightReading(18000, 980L), 1L))
        controller.onTareResult(true, 1100L)
        // Scale stays heavy through 5s post-tare window (e.g. tare ignored)
        controller.evaluate(5900L, true, true, WeightReading(18500, 5850L), 1L)
        assertNull(controller.confirmedBaseline)
        // User removes cup at 7s -> scale drops to 0g, must NOT become confirmed shot baseline
        controller.evaluate(7000L, true, true, WeightReading(0, 6950L), 1L)
        assertNull(controller.confirmedBaseline)
    }

    @Test
    fun softwareTareLocksNonZeroInitialWeightRebasesCupWithinSixSecondsAndSupportsCancel() {
        val controller = PassiveScaleTareController()
        controller.begin("sw-manual-1", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)

        // 1. Scale already has 12.50g tray offset at lever pull -> immediate software lock with ZERO BLE tare action.
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(1100L, true, scaleCanTare = false, WeightReading(1250, 1080L), 1L, scaleCanSoftwareTare = true),
        )
        assertTrue(controller.tareRequested)
        assertEquals(1250, controller.confirmedBaseline?.baselineHundredthsGram)
        assertEquals(1, controller.confirmedBaseline?.generation)
        assertEquals(true, controller.confirmedBaseline?.softwareTare)

        // 2. Steady stream refreshes rolling anchor before cup lands at +2s (12.50g -> 192.50g, jump +180g).
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2500L, true, scaleCanTare = false, WeightReading(1255, 2480L), 1L, scaleCanSoftwareTare = true),
        )
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3000L, true, scaleCanTare = false, WeightReading(19250, 2980L), 1L, scaleCanSoftwareTare = true),
        )
        assertTrue(controller.cupPlacementPending)
        assertNull(controller.confirmedBaseline)

        // 3. Cup lifted back off before settling -> cancels pending and restores gen 1 software baseline!
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(3150L, true, scaleCanTare = false, WeightReading(1260, 3120L), 1L, scaleCanSoftwareTare = true),
        )
        assertFalse(controller.cupPlacementPending)
        assertEquals(1250, controller.confirmedBaseline?.baselineHundredthsGram)
        assertEquals(1, controller.confirmedBaseline?.generation)

        // 4. Steady empty reading refreshes anchor, then cup placed at +3.5s and settles 300ms within +-1.0g -> software re-tare gen 2!
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(4000L, true, scaleCanTare = false, WeightReading(1260, 3980L), 1L, scaleCanSoftwareTare = true),
        )
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(4500L, true, scaleCanTare = false, WeightReading(19300, 4480L), 1L, scaleCanSoftwareTare = true),
        )
        assertTrue(controller.cupPlacementPending)
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(4850L, true, scaleCanTare = false, WeightReading(19340, 4800L), 1L, scaleCanSoftwareTare = true),
        )
        assertFalse(controller.cupPlacementPending)
        assertTrue(controller.cupPlacementRetareUsed)
        assertEquals(19340, controller.confirmedBaseline?.baselineHundredthsGram)
        assertEquals(2, controller.confirmedBaseline?.generation)
        assertEquals(true, controller.confirmedBaseline?.softwareTare)

        // 5. Disconnect permanently revokes software baseline.
        controller.onScaleDisconnected()
        assertTrue(controller.scaleDisarmed)
        assertNull(controller.confirmedBaseline)
    }
}
