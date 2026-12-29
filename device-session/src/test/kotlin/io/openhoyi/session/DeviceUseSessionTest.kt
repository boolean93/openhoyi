package io.openhoyi.session

import org.junit.Assert.*
import org.junit.Test

class DeviceUseSessionTest {
    private fun stamp(t:Long,boot:Int=1,wall:Long=100_000+t)=DeviceUseSession.Stamp(t,wall,boot)
    @Test fun shortRecreationKeepsPauseButExpiresAtFiveMinutes() {
        assertEquals(5 * 60_000L, AutoConnectTiming.NEW_SESSION_MS)
        assertEquals(5 * 60_000L, AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS)
        val session=DeviceUseSession()
        assertTrue(session.visibility(true,stamp(0)))
        session.pause(DeviceRole.BOOKOO,true,stamp(100))
        session.visibility(false,stamp(200))
        val restarted=DeviceUseSession(session.saved)
        assertFalse(restarted.visibility(true,stamp(1_000)))
        assertTrue(restarted.saved!!.scalePaused)
        assertEquals(AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS - 900,
            restarted.remainingPauseMs(DeviceRole.BOOKOO, stamp(1_000)))
        restarted.visibility(false,stamp(2_000))
        assertTrue(restarted.visibility(true,stamp(2_000+AutoConnectTiming.NEW_SESSION_MS)))
        assertFalse(restarted.saved!!.scalePaused)
    }
    @Test fun manualDisconnectPauseCountsFromDisconnectEvenInContinuousForeground() {
        val session=DeviceUseSession()
        session.visibility(true,stamp(0))
        session.pause(DeviceRole.BOOKOO,true,stamp(10_000))
        // Still paused just before 5 minutes while staying continuously in foreground.
        assertFalse(session.visibility(true,stamp(10_000 + AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS - 1)))
        assertTrue(session.saved!!.scalePaused)
        assertFalse(session.expirePauses(stamp(10_000 + AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS - 1)))
        // Expires at exactly 5 minutes from disconnect without ever leaving foreground.
        assertTrue(session.expirePauses(stamp(10_000 + AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS)))
        assertFalse(session.saved!!.scalePaused)
        assertNull(session.remainingPauseMs(DeviceRole.BOOKOO, stamp(10_000 + AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS)))
    }
    @Test fun repeatedBackgroundDoesNotExtendAbsenceForNewSession() {
        val session=DeviceUseSession()
        session.visibility(true,stamp(0));session.pause(DeviceRole.COFFEE,true,stamp(0))
        session.visibility(false,stamp(100))
        session.visibility(false,stamp(100 + AutoConnectTiming.NEW_SESSION_MS / 2))
        assertTrue(session.visibility(true,stamp(100 + AutoConnectTiming.NEW_SESSION_MS)))
        assertFalse(session.saved!!.coffeePaused)
    }
    @Test fun rebootOrElapsedResetStartsFreshButWallClockRollbackDoesNotErasePause() {
        val session=DeviceUseSession()
        session.visibility(true,stamp(5_000));session.pause(DeviceRole.BOOKOO,true,stamp(5_000))
        val restored=DeviceUseSession(session.saved)
        assertFalse(restored.visibility(true,stamp(6_000,wall=0)))
        assertTrue(restored.saved!!.scalePaused)
        assertTrue(DeviceUseSession(restored.saved).visibility(true,stamp(7_000,boot=2)))
        assertTrue(DeviceUseSession(restored.saved).visibility(true,stamp(1)))
    }
    @Test fun scaleResumesFastAttemptImmediatelyWhenPauseExpires() {
        val policy=ReconnectPolicy();policy.foreground(0,true)
        assertTrue(policy.shouldAttempt(0,false));policy.attemptFinished(5_000)
        policy.manualDisconnect()
        assertFalse(policy.shouldAttempt(100_000,false))
        policy.setPaused(false,305_000)
        assertTrue(policy.shouldAttempt(305_000,false))
    }
    @Test fun normalStudioPreheatDoesNotBlockScaleAutoReconnect() {
        fun allowed(
            role: DeviceRole = DeviceRole.BOOKOO,
            recovery: MachineWriteRecoveryState.Kind? = null,
            brewState: BrewPreparation.State = BrewPreparation.State.IDLE,
            shot: ExtractionState = ExtractionState.IDLE,
        ) = AutomaticConnectionGate.allows(
            role = role,
            enabled = true,
            paused = false,
            visible = true,
            selecting = false,
            manualShot = false,
            shot = shot,
            shotRecoveryPending = false,
            machineWriteRecoveryKind = recovery,
            cupOrScheduleBusy = false,
            brewPreparationState = brewState,
        )
        for (state in listOf(BrewPreparation.State.WRITING, BrewPreparation.State.WAITING_TEMP, BrewPreparation.State.READY)) {
            assertTrue("scale should reconnect during $state", allowed(DeviceRole.BOOKOO, MachineWriteRecoveryState.Kind.BREW_WAIT, state))
            assertFalse("coffee must stay gated during $state", allowed(DeviceRole.COFFEE, MachineWriteRecoveryState.Kind.BREW_WAIT, state))
        }
        for (state in listOf(BrewPreparation.State.CANCELLING, BrewPreparation.State.CANCEL_WRITTEN, BrewPreparation.State.FAILED, BrewPreparation.State.UNKNOWN)) {
            assertFalse("scale must stay gated during $state", allowed(DeviceRole.BOOKOO, MachineWriteRecoveryState.Kind.BREW_WAIT, state))
        }
        assertFalse(allowed(DeviceRole.BOOKOO, MachineWriteRecoveryState.Kind.BREW_WAIT, BrewPreparation.State.IDLE))
        assertFalse(allowed(DeviceRole.BOOKOO, MachineWriteRecoveryState.Kind.UNKNOWN, BrewPreparation.State.IDLE))
        for (quietKind in listOf(
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
        )) {
            assertTrue("quiet residual $quietKind must not deadlock scale auto-reconnect",
                allowed(DeviceRole.BOOKOO, quietKind, BrewPreparation.State.IDLE))
            assertTrue("quiet residual $quietKind must not deadlock coffee auto-reconnect",
                allowed(DeviceRole.COFFEE, quietKind, BrewPreparation.State.IDLE))
        }
        assertFalse(allowed(DeviceRole.BOOKOO, MachineWriteRecoveryState.Kind.BREW_WAIT, BrewPreparation.State.READY, ExtractionState.RUNNING))
    }
    @Test fun scaleWaitsPastTenMinutesAndRequestsCoalesceWithoutBreakingScanThrottle() {
        val policy=ReconnectPolicy();policy.foreground(0,true)
        assertTrue(policy.shouldAttempt(0,false));policy.attemptFinished(5_000)
        policy.requestSoon(5_001)
        assertFalse(policy.shouldAttempt(9_999,false))
        assertTrue(policy.shouldAttempt(10_000,false));policy.attemptFinished(15_000)
        assertTrue(policy.shouldAttempt(700_000,false));policy.attemptFinished(705_000)
        assertFalse(policy.shouldAttempt(729_999,false))
        assertTrue(policy.shouldAttempt(730_000,false))
    }
    @Test fun automaticScaleCallbackCannotBypassManualShotOrUnknownRecovery() {
        fun allowed(role:DeviceRole=DeviceRole.BOOKOO,manual:Boolean=false,paused:Boolean=false,
            enabled:Boolean=true,selecting:Boolean=false,shot:ExtractionState=ExtractionState.IDLE,
            pending:Boolean=false,settings:Boolean=false)=AutomaticConnectionGate.allows(role,enabled,paused,true,
                selecting,manual,shot,pending,settings,false)
        assertTrue(allowed())
        assertFalse(allowed(manual=true));assertFalse(allowed(paused=true));assertFalse(allowed(enabled=false))
        assertFalse(allowed(selecting=true));assertFalse(allowed(pending=true));assertFalse(allowed(settings=true))
        assertFalse(allowed(shot=ExtractionState.RUNNING))
        assertFalse(allowed(shot=ExtractionState.OUTCOME_UNKNOWN))
        // Preserve same-machine read-only recovery; the host still checks target matching.
        assertTrue(allowed(role=DeviceRole.COFFEE,shot=ExtractionState.OUTCOME_UNKNOWN,pending=true))
        assertFalse(allowed(role=DeviceRole.COFFEE,manual=true))
    }
    @Test fun targetRemovalAndUnsupportedAreNotUserPauses() {
        val policy=ReconnectPolicy();policy.foreground(0,true)
        policy.observeScaleState(1,DeviceState.UNSUPPORTED);policy.setPaused(false)
        assertFalse(policy.shouldAttempt(20_000,false))
        policy.targetChanged(false,30_000)
        assertFalse(policy.shouldAttempt(40_000,false))
        policy.setPaused(true);policy.targetChanged(true,50_000)
        assertFalse(policy.shouldAttempt(60_000,false))
        policy.setPaused(false)
        assertTrue(policy.shouldAttempt(60_000,false))
    }
    @Test fun newSessionDoesNotBypassCoffeeCredentialBlock() {
        val policy=CoffeeReconnectPolicy();policy.foreground(0);policy.ensureKnown("AA:BB:CC:DD:EE:01",0)
        policy.disable();policy.setPaused(true);policy.background();policy.setPaused(false);policy.foreground(1_000_000)
        assertNull(policy.shouldAttempt(1_000_000))
    }
}
