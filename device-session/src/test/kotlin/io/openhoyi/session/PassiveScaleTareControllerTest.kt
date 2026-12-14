package io.openhoyi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PassiveScaleTareControllerTest {
    @Test
    fun taresOnceAt1500msAndConfirmsFreshPostTareNearZeroBaseline() {
        val controller = PassiveScaleTareController()
        controller.begin("manual-1", startedAtMs = 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 3L)

        // Before 1500ms: no tare
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2499L, scaleReady = true, scaleCanTare = true, reading = WeightReading(18000, 2450L), scaleEpoch = 3L),
        )
        assertFalse(controller.tareRequested)
        assertNull(controller.confirmedBaseline)

        // At 1500ms: single-shot tare requested
        assertEquals(
            PassiveScaleTareController.Action.TARE,
            controller.evaluate(2500L, scaleReady = true, scaleCanTare = true, reading = WeightReading(18000, 2450L), scaleEpoch = 3L),
        )
        assertTrue(controller.tareRequested)

        // Never re-requests tare
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2600L, scaleReady = true, scaleCanTare = true, reading = WeightReading(18000, 2550L), scaleEpoch = 3L),
        )

        // Zero before tare callback completes is not yet confirmed
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2650L, scaleReady = true, scaleCanTare = true, reading = WeightReading(0, 2620L), scaleEpoch = 3L),
        )
        assertNull(controller.confirmedBaseline)

        // Tare callback succeeds; pre-tare zero cannot confirm, post-tare near-zero confirms
        controller.onTareResult(true, 2700L)
        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2700L, scaleReady = true, scaleCanTare = true, reading = WeightReading(0, 2450L), scaleEpoch = 3L),
        )
        assertNull(controller.confirmedBaseline)

        assertEquals(
            PassiveScaleTareController.Action.NONE,
            controller.evaluate(2800L, scaleReady = true, scaleCanTare = true, reading = WeightReading(-15, 2780L), scaleEpoch = 3L),
        )
        assertEquals(
            PassiveScaleTareController.ConfirmedBaseline("manual-1", -15, 2780L),
            controller.confirmedBaseline,
        )

        // Later samples do not overwrite the locked baseline
        controller.evaluate(3500L, scaleReady = true, scaleCanTare = true, reading = WeightReading(20, 3450L), scaleEpoch = 3L)
        assertEquals(
            PassiveScaleTareController.ConfirmedBaseline("manual-1", -15, 2780L),
            controller.confirmedBaseline,
        )
    }

    @Test
    fun failedTareNonTareScaleLateAttachAndMidShotDisconnectStaySafe() {
        // 1. Failed tare never retries and never confirms baseline
        val failed = PassiveScaleTareController()
        failed.begin("manual-2", 1000L, initialElapsedSeconds = 1, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, failed.evaluate(2500L, true, true, WeightReading(15000, 2450L), 1L))
        failed.onTareResult(false, 2550L)
        assertEquals(PassiveScaleTareController.Action.NONE, failed.evaluate(2800L, true, true, WeightReading(0, 2750L), 1L))
        assertNull(failed.confirmedBaseline)

        // 2. Non-tare scale (e.g. Acaia AP / read-only) never dispatches tare or confirms tare proof
        val readOnly = PassiveScaleTareController()
        readOnly.begin("manual-3", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(PassiveScaleTareController.Action.NONE, readOnly.evaluate(2600L, true, false, WeightReading(0, 2550L), 1L))
        assertFalse(readOnly.tareRequested)
        assertNull(readOnly.confirmedBaseline)

        // 3. Mid-shot attach (elapsedSeconds > 2) or scale not ready at start never auto-tares
        val lateAttach = PassiveScaleTareController()
        lateAttach.begin("manual-4", 1000L, initialElapsedSeconds = 5, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertTrue(lateAttach.scaleDisarmed)
        assertEquals(PassiveScaleTareController.Action.NONE, lateAttach.evaluate(3000L, true, true, WeightReading(15000, 2950L), 1L))
        assertFalse(lateAttach.tareRequested)

        val notReadyAtStart = PassiveScaleTareController()
        notReadyAtStart.begin("manual-5", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = false, initialScaleEpoch = 1L)
        assertTrue(notReadyAtStart.scaleDisarmed)
        assertEquals(PassiveScaleTareController.Action.NONE, notReadyAtStart.evaluate(3000L, true, true, WeightReading(15000, 2950L), 1L))
        assertFalse(notReadyAtStart.tareRequested)

        // 4. Disconnect or epoch change permanently revokes confirmed baseline
        val dropped = PassiveScaleTareController()
        dropped.begin("manual-6", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 2L)
        assertEquals(PassiveScaleTareController.Action.TARE, dropped.evaluate(2500L, true, true, WeightReading(15000, 2450L), 2L))
        dropped.onTareResult(true, 2550L)
        dropped.evaluate(2800L, true, true, WeightReading(10, 2750L), 2L)
        assertEquals(10, dropped.confirmedBaseline?.baselineHundredthsGram)
        dropped.onScaleDisconnected()
        assertTrue(dropped.scaleDisarmed)
        assertNull(dropped.confirmedBaseline)
        // Reconnecting under a new epoch does not restore the baseline
        dropped.evaluate(3200L, true, true, WeightReading(0, 3150L), 3L)
        assertNull(dropped.confirmedBaseline)
    }

    @Test
    fun nearZeroAfterLateZeroWindowCannotFalselyConfirmBaseline() {
        val controller = PassiveScaleTareController()
        controller.begin("manual-7", 1000L, initialElapsedSeconds = 0, scaleReadyAtStart = true, initialScaleEpoch = 1L)
        assertEquals(PassiveScaleTareController.Action.TARE, controller.evaluate(2500L, true, true, WeightReading(18000, 2450L), 1L))
        controller.onTareResult(true, 2550L)
        // Scale stays heavy through 5s window (e.g. tare ignored)
        controller.evaluate(5900L, true, true, WeightReading(18500, 5850L), 1L)
        assertNull(controller.confirmedBaseline)
        // User removes cup at 7s -> scale drops to 0g, must NOT become confirmed shot baseline
        controller.evaluate(8000L, true, true, WeightReading(0, 7950L), 1L)
        assertNull(controller.confirmedBaseline)
    }
}
