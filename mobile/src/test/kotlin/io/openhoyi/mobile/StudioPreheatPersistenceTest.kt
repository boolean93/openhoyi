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
    fun minimalTwoStateNavShowsWarmingOnlyWhileNotAtTargetAndReturnsQuietlyToStandbyWhenReady() {
        // 1. Normal idle -> STANDBY, no chip, no serial cancel needed for sleep.
        val idle = StudioPreheatNavPresentation.resolve(
            running = true,
            coffeeState = DeviceState.READY,
            preparationState = BrewPreparation.State.IDLE,
            effectiveTargetC = null,
            correctedHundredthsC = 9300,
            curveName = null,
            canCancel = false,
            shotActive = false,
            sleepRaw = 0,
        )
        assertEquals(StudioPreheatNavPresentation.Mode.STANDBY, idle.mode)
        assertFalse(idle.isWarming)
        assertFalse(idle.holdingReady)
        assertFalse(idle.showsSecondaryChip)
        assertFalse(idle.requiresSerialCancelBeforeSleep)

        // 2. Actively heating (below target) -> WARMING, secondary chip visible, 1-tap cancel enabled.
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
        assertEquals(StudioPreheatNavPresentation.Mode.WARMING, heating.mode)
        assertTrue(heating.isWarming)
        assertFalse(heating.holdingReady)
        assertTrue(heating.showsSecondaryChip)
        assertTrue(heating.requiresSerialCancelBeforeSleep)
        assertEquals("84.6", heating.formattedTemp())

        // 3. Actively cooling (above target + 1C) -> WARMING, secondary chip visible.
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
        assertEquals(StudioPreheatNavPresentation.Mode.WARMING, cooling.mode)
        assertTrue(cooling.showsSecondaryChip)

        // 4. Serial different-target switch (CANCELLING with effectiveTargetC) stays WARMING smoothly.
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
        assertEquals(StudioPreheatNavPresentation.Mode.WARMING, switching.mode)
        assertEquals(88, switching.targetC)

        // 5. Reached target (READY holding) -> returns quietly to STANDBY (nav shows standby + sleep,
        //    secondary chip hides), while still requiring serial brewWait(0) cancel before sleep!
        val readyHolding = StudioPreheatNavPresentation.resolve(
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
        assertEquals(StudioPreheatNavPresentation.Mode.STANDBY, readyHolding.mode)
        assertFalse(readyHolding.isWarming)
        assertTrue(readyHolding.holdingReady)
        assertFalse(readyHolding.showsSecondaryChip)
        assertTrue(readyHolding.requiresSerialCancelBeforeSleep)

        // 6. Disconnected / sleeping / active shot -> STANDBY with no holdingReady.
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
        assertEquals(StudioPreheatNavPresentation.Mode.STANDBY, disconnected.mode)
        assertFalse(disconnected.holdingReady)
        assertFalse(disconnected.showsSecondaryChip)
    }

    @Test
    fun amberDotUsesDistinctLightAndDarkTokens() {
        val lightDot = StudioPreheatNavPresentation.amberDotColor(dark = false)
        val darkDot = StudioPreheatNavPresentation.amberDotColor(dark = true)
        assertNotEquals(lightDot, darkDot)
        assertEquals(0xFFE58517.toInt(), lightDot)
        assertEquals(0xFFF5A63A.toInt(), darkDot)
    }
}
