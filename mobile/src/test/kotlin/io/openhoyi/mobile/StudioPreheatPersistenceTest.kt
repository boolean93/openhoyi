package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioPreheatPersistenceTest {
    @Test
    fun backgroundGuardKeepsPreheatAliveForThreeMinutesAndStopsOnExpiry() {
        val guard = StudioPreheatBackgroundGuard { 180_000L }

        // In foreground (switching tabs / opening secondary activities): no timer, no notification.
        val fg = guard.onPreheatStateChanged(visible = true, preheatActive = true, nowMs = 1_000L)
        assertNull(fg.scheduleGraceMs)
        assertFalse(fg.triggerGraceTimeoutStop)
        assertEquals(StudioPreheatBackgroundGuard.NotificationState.NONE, fg.notificationState)

        // App truly backgrounded / screen locked -> 3-minute grace + persistent progress notification.
        val bg = guard.onVisibilityChanged(visible = false, preheatActive = true, nowMs = 10_000L)
        assertEquals(180_000L, bg.scheduleGraceMs)
        assertFalse(bg.triggerGraceTimeoutStop)
        assertEquals(StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS, bg.notificationState)
        assertTrue(guard.isInBackgroundGrace)

        // Return to foreground at 2 min -> grace timer cancelled, preheat NOT stopped.
        val back = guard.onVisibilityChanged(visible = true, preheatActive = true, nowMs = 130_000L)
        assertTrue(back.cancelGraceTimer)
        assertFalse(back.triggerGraceTimeoutStop)
        assertEquals(StudioPreheatBackgroundGuard.NotificationState.NONE, back.notificationState)
        assertFalse(guard.isInBackgroundGrace)

        // Backgrounded again -> full fresh 3-minute window.
        val bg2 = guard.onVisibilityChanged(visible = false, preheatActive = true, nowMs = 200_000L)
        assertEquals(180_000L, bg2.scheduleGraceMs)

        // Timer fires early -> reschedules remaining.
        val early = guard.onGraceTimerFired(visible = false, preheatActive = true, nowMs = 300_000L)
        assertEquals(80_000L, early.scheduleGraceMs)
        assertFalse(early.triggerGraceTimeoutStop)

        // Timer fires at 3 minutes -> triggers safe brewWait(0) stop + STOPPED_BY_GRACE notification.
        val expired = guard.onGraceTimerFired(visible = false, preheatActive = true, nowMs = 380_000L)
        assertTrue(expired.triggerGraceTimeoutStop)
        assertEquals(StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_GRACE, expired.notificationState)
    }

    @Test
    fun tenMinuteWatchdogNotifiesOnlyWhenBackgrounded() {
        val guard = StudioPreheatBackgroundGuard()
        val bgDecision = guard.onWatchdogExpired(visible = false)
        assertEquals(StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_WATCHDOG, bgDecision.notificationState)

        val fgDecision = guard.onWatchdogExpired(visible = true)
        assertEquals(StudioPreheatBackgroundGuard.NotificationState.NONE, fgDecision.notificationState)
    }

    @Test
    fun twoStepCancelArmsFor2500MsAndConfirmsOnSecondTap() {
        val ctrl = TwoStepCancelController(armTimeoutMs = 2_500L)
        assertFalse(ctrl.isArmed(1_000L))

        // First tap arms
        assertEquals(TwoStepCancelController.Outcome.ARMED, ctrl.tap(1_000L))
        assertTrue(ctrl.isArmed(1_000L))
        assertTrue(ctrl.isArmed(3_499L))
        assertFalse(ctrl.isArmed(3_500L)) // auto-reset at 2.5s

        // Tap after auto-reset re-arms instead of confirming
        assertEquals(TwoStepCancelController.Outcome.ARMED, ctrl.tap(4_000L))
        // Second tap within 2.5s confirms and disarms
        assertEquals(TwoStepCancelController.Outcome.CONFIRMED, ctrl.tap(5_200L))
        assertFalse(ctrl.isArmed(5_200L))
    }

    @Test
    fun navPresentationResolvesHeatingCoolingReadyAndSeamlessCancellingTakeover() {
        val heating = StudioPreheatNavPresentation.resolve(
            running = true,
            coffeeState = DeviceState.READY,
            preparationState = BrewPreparation.State.WAITING_TEMP,
            effectiveTargetC = 93,
            correctedHundredthsC = 8460,
            curveName = "浅烘花魁",
            canCancel = true,
            shotActive = false,
            sleepRaw = 0,
        )
        assertEquals(StudioPreheatNavPresentation.Phase.HEATING, heating.phase)
        assertEquals("84.6", heating.formattedTemp())

        val cooling = StudioPreheatNavPresentation.resolve(
            running = true,
            coffeeState = DeviceState.READY,
            preparationState = BrewPreparation.State.WAITING_TEMP,
            effectiveTargetC = 88,
            correctedHundredthsC = 9450,
            curveName = "浅烘花魁",
            canCancel = true,
            shotActive = false,
            sleepRaw = 0,
        )
        assertEquals(StudioPreheatNavPresentation.Phase.COOLING, cooling.phase)

        val ready = StudioPreheatNavPresentation.resolve(
            running = true,
            coffeeState = DeviceState.READY,
            preparationState = BrewPreparation.State.READY,
            effectiveTargetC = 93,
            correctedHundredthsC = 9300,
            curveName = "浅烘花魁",
            canCancel = true,
            shotActive = false,
            sleepRaw = 0,
        )
        assertEquals(StudioPreheatNavPresentation.Phase.READY, ready.phase)

        // Seamless curve switch during CANCELLING with effectiveTargetC keeps active state without flashing IDLE.
        val switching = StudioPreheatNavPresentation.resolve(
            running = true,
            coffeeState = DeviceState.READY,
            preparationState = BrewPreparation.State.CANCELLING,
            effectiveTargetC = 88,
            correctedHundredthsC = 9300,
            curveName = "深烘拼配",
            canCancel = true,
            shotActive = false,
            sleepRaw = 0,
        )
        assertEquals(StudioPreheatNavPresentation.Phase.COOLING, switching.phase)
        assertEquals(88, switching.targetC)

        // Disconnected or active shot -> IDLE
        val disconnected = StudioPreheatNavPresentation.resolve(
            running = true,
            coffeeState = DeviceState.DISCONNECTED,
            preparationState = BrewPreparation.State.UNKNOWN,
            effectiveTargetC = 93,
            correctedHundredthsC = 8460,
            curveName = null,
            canCancel = false,
            shotActive = false,
            sleepRaw = 0,
        )
        assertEquals(StudioPreheatNavPresentation.Phase.IDLE, disconnected.phase)
    }

    @Test
    fun readyHapticTriggersOnceOnlyOffExtractionScreen() {
        assertTrue(
            StudioPreheatNavPresentation.shouldTriggerReadyHaptic(
                StudioPreheatNavPresentation.Phase.HEATING,
                StudioPreheatNavPresentation.Phase.READY,
                onExtractionScreen = false,
            ),
        )
        assertTrue(
            StudioPreheatNavPresentation.shouldTriggerReadyHaptic(
                StudioPreheatNavPresentation.Phase.COOLING,
                StudioPreheatNavPresentation.Phase.READY,
                onExtractionScreen = false,
            ),
        )
        assertFalse(
            StudioPreheatNavPresentation.shouldTriggerReadyHaptic(
                StudioPreheatNavPresentation.Phase.HEATING,
                StudioPreheatNavPresentation.Phase.READY,
                onExtractionScreen = true,
            ),
        )
        assertFalse(
            StudioPreheatNavPresentation.shouldTriggerReadyHaptic(
                StudioPreheatNavPresentation.Phase.READY,
                StudioPreheatNavPresentation.Phase.READY,
                onExtractionScreen = false,
            ),
        )
    }

    @Test
    fun navSemanticColorsStayDistinctAcrossFourThemes() {
        val configs = listOf(
            Triple(true, false, false),
            Triple(true, true, false),
            Triple(true, true, true),
            Triple(false, false, false),
        )
        configs.forEach { (studio, dark, photo) ->
            val heat = StudioPreheatNavPresentation.colors(StudioPreheatNavPresentation.Phase.HEATING, studio, dark, photo)
            val cool = StudioPreheatNavPresentation.colors(StudioPreheatNavPresentation.Phase.COOLING, studio, dark, photo)
            val ready = StudioPreheatNavPresentation.colors(StudioPreheatNavPresentation.Phase.READY, studio, dark, photo)
            assertNotEquals(heat.background, cool.background)
            assertNotEquals(cool.background, ready.background)
            assertNotEquals(heat.dot, ready.dot)
        }
    }
}
