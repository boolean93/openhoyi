package io.openhoyi.mobile

import io.openhoyi.session.AutoPreheatIntent
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.BrewWriteDispatchPermit
import io.openhoyi.session.DeviceState
import io.openhoyi.session.MachineRecoveryWarningPolicy
import io.openhoyi.session.MachineWriteAutoClearPolicy
import io.openhoyi.session.MachineWriteRecoveryState
import io.openhoyi.session.MachineWriteRegistration
import io.openhoyi.session.MachineWriteResult
import io.openhoyi.session.OperationResult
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

    @Test
    fun preheatPermitRetentionPolicyKeepsPermitOnlyDuringWritingWaitingOrCancellingSwitch() {
        assertTrue(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.WRITING, hasPendingSwitchTarget = false))
        assertTrue(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.WAITING_TEMP, hasPendingSwitchTarget = false))
        assertTrue(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.CANCELLING, hasPendingSwitchTarget = true))

        assertFalse(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.CANCELLING, hasPendingSwitchTarget = false))
        assertFalse(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.IDLE, hasPendingSwitchTarget = false))
        assertFalse(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.READY, hasPendingSwitchTarget = false))
        assertFalse(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.CANCEL_WRITTEN, hasPendingSwitchTarget = true))
        assertFalse(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.FAILED, hasPendingSwitchTarget = true))
        assertFalse(PreheatPermitRetentionPolicy.shouldKeepPermit(BrewPreparation.State.UNKNOWN, hasPendingSwitchTarget = true))
    }

    private class AsyncPreheatSwitchHarness {
        val address = "AA:BB:CC:DD:EE:FF"
        val deviceIdentity = Any()
        var configRevision = 1L
        var nowMs = 1_000L
        var idleSerial = 10L
        var contextValid = true
        var actualTempHundredths = 9150 // 91.5 °C (at 92 °C target, below 93 °C target)
        val sentTargets = mutableListOf<Int>()
        val brewPreparation = BrewPreparation()
        val recovery = MachineWriteRecoveryState(object : MachineWriteRecoveryState.Storage {
            private var record = MachineWriteRecoveryState.Record(null, null)
            override fun read(): MachineWriteRecoveryState.Record = record
            override fun write(record: MachineWriteRecoveryState.Record): Boolean {
                this.record = record
                return true
            }
        })

        data class PendingSwitch(
            val profileId: String,
            val targetC: Int,
            val sourcePermit: () -> Boolean,
            val onPermitSettled: () -> Unit,
            val identity: Any,
            val configRev: Long,
        )

        var pendingSwitch: PendingSwitch? = null
        var pendingCancelDone: ((OperationResult) -> Unit)? = null
        var pendingWriteBeforeDispatch: (() -> Boolean)? = null
        var pendingWriteDone: ((OperationResult) -> Unit)? = null
        var pendingWriteTarget: Int? = null
        var activePermit: ShortcutStartPermit? = null

        fun establishReadyPreheat(profileId: String, targetC: Int) {
            val reg = MachineWriteRegistration.begin(
                recovery,
                address,
                MachineWriteRegistration.Request.BrewWait(brewPreparation, profileId, targetC),
            ) as MachineWriteRegistration.Result.Registered
            assertEquals(
                MachineWriteResult.Outcome.WAITING,
                MachineWriteResult.apply(
                    reg.token,
                    OperationResult.Success(),
                    MachineWriteResult.Request.BrewWait(brewPreparation, idleSerial),
                ),
            )
            idleSerial++
            assertTrue(brewPreparation.observe(idleSerial, actualTempHundredths))
            assertEquals(BrewPreparation.State.READY, brewPreparation.state)
        }

        fun switchCurveAsync(newProfileId: String, newTargetC: Int): ShortcutStartPermit {
            val permit = ShortcutStartPermit(nowMs, { nowMs }, { contextValid })
            activePermit = permit
            val settle = {
                permit.revoke()
                if (activePermit === permit) activePermit = null
            }
            if (BrewPreparation.isAtTarget(actualTempHundredths, newTargetC)) {
                pendingSwitch?.onPermitSettled?.invoke()
                pendingSwitch = null
                queueAsyncCancel()
            } else {
                pendingSwitch?.onPermitSettled?.invoke()
                pendingSwitch = PendingSwitch(
                    profileId = newProfileId,
                    targetC = newTargetC,
                    sourcePermit = permit::allows,
                    onPermitSettled = settle,
                    identity = deviceIdentity,
                    configRev = configRevision,
                )
                queueAsyncCancel()
            }
            // Mirrors MainActivity.launchShortcut synchronous return-point retention check.
            if (!PreheatPermitRetentionPolicy.shouldKeepPermit(brewPreparation.state, pendingSwitch != null)) {
                settle()
            }
            return permit
        }

        private fun queueAsyncCancel() {
            val owner = requireNotNull(recovery.captureOwnership())
            val cancelToken = requireNotNull(brewPreparation.beginCancel())
            sentTargets += 0
            pendingCancelDone = { result ->
                if (brewPreparation.cancelled(cancelToken, result)) {
                    val cleared = brewPreparation.state == BrewPreparation.State.CANCEL_WRITTEN && recovery.clear(owner)
                    if (cleared) {
                        brewPreparation.consumed()
                        val followUp = pendingSwitch
                        pendingSwitch = null
                        if (followUp != null) dispatchSwitch(followUp)
                    } else {
                        pendingSwitch?.onPermitSettled?.invoke()
                        pendingSwitch = null
                    }
                }
            }
        }

        private fun dispatchSwitch(followUp: PendingSwitch) {
            if (deviceIdentity != followUp.identity || configRevision != followUp.configRev ||
                BrewPreparation.isAtTarget(actualTempHundredths, followUp.targetC) || !followUp.sourcePermit()
            ) {
                followUp.onPermitSettled()
                return
            }
            val intent = AutoPreheatIntent(followUp.profileId, followUp.targetC, 7, deviceIdentity, configRevision)
            val reg = MachineWriteRegistration.begin(
                recovery,
                address,
                MachineWriteRegistration.Request.BrewWait(brewPreparation, followUp.profileId, followUp.targetC),
            ) as MachineWriteRegistration.Result.Registered
            val owner = requireNotNull(recovery.captureOwnership())
            pendingWriteTarget = followUp.targetC
            pendingWriteBeforeDispatch = {
                intent.permitsStart(deviceIdentity, configRevision) &&
                    followUp.sourcePermit() &&
                    BrewWriteDispatchPermit.allows(
                        reg.token,
                        brewPreparation,
                        followUp.targetC,
                        BrewWriteDispatchPermit.Context(
                            recovery = recovery,
                            owner = owner,
                            originalAddress = address,
                            currentAddress = address,
                            sameHub = true,
                            ready = true,
                            manualShot = false,
                            shotPending = false,
                            shotActive = false,
                            sameValidatedProfile = true,
                        ),
                    )
            }
            pendingWriteDone = { result ->
                followUp.onPermitSettled()
                MachineWriteResult.apply(
                    reg.token,
                    result,
                    MachineWriteResult.Request.BrewWait(brewPreparation, idleSerial),
                )
            }
        }

        fun flushQueuedNewTargetWrite(result: OperationResult = OperationResult.Success()): Boolean {
            val before = pendingWriteBeforeDispatch ?: return false
            val target = pendingWriteTarget ?: return false
            val done = pendingWriteDone ?: return false
            pendingWriteBeforeDispatch = null
            pendingWriteTarget = null
            pendingWriteDone = null
            return if (before()) {
                sentTargets += target
                done(result)
                true
            } else {
                done(OperationResult.Cancelled("revoked"))
                false
            }
        }

        fun manualCancel() {
            pendingSwitch?.onPermitSettled?.invoke()
            pendingSwitch = null
        }
    }

    @Test
    fun asyncCancelCallbackSwitchTargetKeepsPermitAndDispatchesNewBrewWaitFrame() {
        val h = AsyncPreheatSwitchHarness()
        h.establishReadyPreheat(profileId = "blend-92", targetC = 92)

        // User switches from 92°C READY holding (actual 91.5°C) to 93°C "SOE浅烘" under async BLE/VM.
        val permit = h.switchCurveAsync(newProfileId = "soe-93", newTargetC = 93)

        // Immediately after synchronous return: still CANCELLING, cancel frame 0 queued, permit NOT revoked.
        assertEquals(BrewPreparation.State.CANCELLING, h.brewPreparation.state)
        assertEquals(listOf(0), h.sentTargets)
        assertTrue("preheatPermit must remain alive while CANCELLING with pending SwitchTarget", permit.allows())
        assertEquals(permit, h.activePermit)

        // 40ms later, async BLE/VM delivers brew_wait.cancelled -> serial SwitchTarget dispatches 93°C frame.
        h.nowMs += 40L
        h.pendingCancelDone!!.invoke(OperationResult.Success())
        assertEquals(BrewPreparation.State.WRITING, h.brewPreparation.state)
        assertEquals(93, h.brewPreparation.targetC)
        assertTrue("New target brewWait(93) write must pass dispatch permit", h.flushQueuedNewTargetWrite())

        // Both frames sent in order (0 -> 93), state enters WAITING_TEMP, and permit settles cleanly.
        assertEquals(listOf(0, 93), h.sentTargets)
        assertEquals(BrewPreparation.State.WAITING_TEMP, h.brewPreparation.state)
        assertEquals("soe-93", h.brewPreparation.profileId)
        assertEquals(93, h.brewPreparation.targetC)
        assertFalse("preheatPermit must be revoked once follow-up write settles", permit.allows())
        assertNull(h.activePermit)
    }

    @Test
    fun asyncCancelFailureManualCancelAndAlreadyAtTargetRevokePermitWithoutSendingNewTarget() {
        // Case A: Async cancel fails / returns Unknown -> permit revoked, no 93°C write.
        val failed = AsyncPreheatSwitchHarness()
        failed.establishReadyPreheat(profileId = "blend-92", targetC = 92)
        val failedPermit = failed.switchCurveAsync(newProfileId = "soe-93", newTargetC = 93)
        assertTrue(failedPermit.allows())
        failed.nowMs += 40L
        failed.pendingCancelDone!!.invoke(OperationResult.Unknown("ble timeout"))
        assertEquals(BrewPreparation.State.UNKNOWN, failed.brewPreparation.state)
        assertEquals(listOf(0), failed.sentTargets)
        assertFalse(failedPermit.allows())
        assertNull(failed.activePermit)

        // Case B: User manually cancels during async CANCELLING -> permit revoked, cancel callback does not send 93°C.
        val manual = AsyncPreheatSwitchHarness()
        manual.establishReadyPreheat(profileId = "blend-92", targetC = 92)
        val manualPermit = manual.switchCurveAsync(newProfileId = "soe-93", newTargetC = 93)
        assertTrue(manualPermit.allows())
        manual.manualCancel()
        assertFalse(manualPermit.allows())
        manual.nowMs += 40L
        manual.pendingCancelDone!!.invoke(OperationResult.Success())
        assertEquals(BrewPreparation.State.IDLE, manual.brewPreparation.state)
        assertEquals(listOf(0), manual.sentTargets)
        assertNull(manual.pendingWriteBeforeDispatch)

        // Case C: Actual temp already at target (91.5°C within ±1°C of 91°C) -> no SwitchTarget queued, permit revoked synchronously.
        val atTarget = AsyncPreheatSwitchHarness()
        atTarget.establishReadyPreheat(profileId = "blend-92", targetC = 92)
        val atTargetPermit = atTarget.switchCurveAsync(newProfileId = "dark-91", newTargetC = 91)
        assertEquals(BrewPreparation.State.CANCELLING, atTarget.brewPreparation.state)
        assertFalse("No SwitchTarget follow-up means permit must revoke synchronously", atTargetPermit.allows())
        assertNull(atTarget.activePermit)
    }

    @Test
    fun homeBoilerPreheatLabelPolicyHidesOccupiedBadgeWhenReadyOrSoftInterceptable() {
        // Reached target (READY holding) quietly returns to standby: NEVER show grey "Preheat busy" badge.
        assertFalse(
            HomeBoilerPreheatLabelPolicy.showOccupiedLabel(
                preparationState = BrewPreparation.State.READY,
                preheatOccupied = true,
                softInterceptAvailable = false,
            ),
        )
        assertFalse(
            HomeBoilerPreheatLabelPolicy.showOccupiedLabel(
                preparationState = BrewPreparation.State.READY,
                preheatOccupied = true,
                softInterceptAvailable = true,
            ),
        )
        // Actively warming with soft intercept enabled -> stays normal clickable via soft confirm (no grey badge).
        assertFalse(
            HomeBoilerPreheatLabelPolicy.showOccupiedLabel(
                preparationState = BrewPreparation.State.WAITING_TEMP,
                preheatOccupied = true,
                softInterceptAvailable = true,
            ),
        )
        // Actively warming without soft intercept -> retains occupied label.
        assertTrue(
            HomeBoilerPreheatLabelPolicy.showOccupiedLabel(
                preparationState = BrewPreparation.State.WAITING_TEMP,
                preheatOccupied = true,
                softInterceptAvailable = false,
            ),
        )
        // Idle -> never occupied.
        assertFalse(
            HomeBoilerPreheatLabelPolicy.showOccupiedLabel(
                preparationState = BrewPreparation.State.IDLE,
                preheatOccupied = false,
                softInterceptAvailable = false,
            ),
        )
    }

    @Test
    fun preheatNotificationGateNeverTouchesPlatformManagerWhenDetachedMockOrUnposted() {
        // Detached / stopped service without posted notification must never touch NotificationManager.
        for (state in StudioPreheatBackgroundGuard.NotificationState.entries) {
            assertEquals(
                StudioPreheatNotificationGate.Action.NONE,
                StudioPreheatNotificationGate.decide(
                    running = false,
                    mockMode = false,
                    state = state,
                    currentlyPosted = false,
                    hasActiveContent = true,
                ),
            )
        }
        // Pure Mock mode never posts and never cancels when unposted.
        for (state in StudioPreheatBackgroundGuard.NotificationState.entries) {
            assertEquals(
                StudioPreheatNotificationGate.Action.NONE,
                StudioPreheatNotificationGate.decide(
                    running = true,
                    mockMode = true,
                    state = state,
                    currentlyPosted = false,
                    hasActiveContent = true,
                ),
            )
        }
        // Running service in NONE state with no posted notification -> no cancel lookup.
        assertEquals(
            StudioPreheatNotificationGate.Action.NONE,
            StudioPreheatNotificationGate.decide(
                running = true,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.NONE,
                currentlyPosted = false,
                hasActiveContent = false,
            ),
        )
        assertFalse(StudioPreheatNotificationGate.shouldCancel(currentlyPosted = false))
        assertTrue(StudioPreheatNotificationGate.shouldCancel(currentlyPosted = true))

        // Running real BLE / VM service posts active progress and stopped notices, then cancels when returning to NONE.
        assertEquals(
            StudioPreheatNotificationGate.Action.POST,
            StudioPreheatNotificationGate.decide(
                running = true,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS,
                currentlyPosted = false,
                hasActiveContent = true,
            ),
        )
        assertEquals(
            StudioPreheatNotificationGate.Action.CANCEL,
            StudioPreheatNotificationGate.decide(
                running = true,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS,
                currentlyPosted = true,
                hasActiveContent = false,
            ),
        )
        assertEquals(
            StudioPreheatNotificationGate.Action.CANCEL,
            StudioPreheatNotificationGate.decide(
                running = true,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.NONE,
                currentlyPosted = true,
                hasActiveContent = false,
            ),
        )
        assertEquals(
            StudioPreheatNotificationGate.Action.CANCEL,
            StudioPreheatNotificationGate.decide(
                running = false,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS,
                currentlyPosted = true,
                hasActiveContent = true,
            ),
        )
        assertEquals(
            StudioPreheatNotificationGate.Action.POST,
            StudioPreheatNotificationGate.decide(
                running = true,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_GRACE,
                currentlyPosted = true,
                hasActiveContent = false,
            ),
        )
        assertEquals(
            StudioPreheatNotificationGate.Action.POST,
            StudioPreheatNotificationGate.decide(
                running = true,
                mockMode = false,
                state = StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_WATCHDOG,
                currentlyPosted = false,
                hasActiveContent = false,
            ),
        )
    }

    @Test
    fun preheatConsumedByActiveExtractionEmitsZeroUnknownWriteWarningThroughoutBrew() {
        val h = AsyncPreheatSwitchHarness()
        h.establishReadyPreheat(profileId = "pourover-seq", targetC = 92)
        assertNull(
            MachineRecoveryText.resource(
                h.recovery.kind,
                h.brewPreparation.state,
                consumedByActiveShot = false,
            ),
        )

        // Mirrors MobileService.startShotChecked(): consumes brewPreparation (state -> IDLE)
        // while keeping durable BREW_WAIT armed (brewWaitShotStarted = true) until shot finishes.
        h.brewPreparation.consumed()
        assertEquals(BrewPreparation.State.IDLE, h.brewPreparation.state)
        assertEquals(MachineWriteRecoveryState.Kind.BREW_WAIT, h.recovery.kind)

        // During the entire active shot (single-stage OR multi-stage pour-over), warning must be null!
        assertNull(
            MachineRecoveryWarningPolicy.warningKind(
                h.recovery.kind,
                h.brewPreparation.state,
                consumedByActiveShot = true,
            ),
        )
        assertNull(
            MachineRecoveryText.resource(
                h.recovery.kind,
                h.brewPreparation.state,
                consumedByActiveShot = true,
            ),
        )

        // Dynamic Island Facts with null machineWriteSafetyMessage produces ZERO P2 capsules.
        val islandItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = true,
                observeOnly = false,
                running = true,
                alarmBits = 0,
                primaryAlarmShortLabel = null,
                alarmDetail = null,
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = null,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 92,
                correctedTempHundredthsC = 9150,
            ),
        )
        assertTrue(islandItems.isEmpty())
    }

    @Test
    fun disconnectedPreheatAutoClearsOnSameMachineTelemetryWithoutResendingCommands() {
        val h = AsyncPreheatSwitchHarness()
        h.establishReadyPreheat(profileId = "pourover-seq", targetC = 92)
        val writesBeforeDisconnect = h.sentTargets.size

        // Disconnect puts BrewPreparation into UNKNOWN while durable BREW_WAIT remains bound to machine A.
        h.brewPreparation.disconnected()
        assertEquals(BrewPreparation.State.UNKNOWN, h.brewPreparation.state)
        assertEquals(MachineWriteRecoveryState.Kind.BREW_WAIT, h.recovery.kind)
        assertEquals(
            R.string.machine_recovery_brew_wait,
            MachineRecoveryText.resource(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = false),
        )

        // Machine B telemetry must NOT clear Machine A's pending BREW_WAIT.
        val otherMachine = MachineWriteAutoClearPolicy.evaluateAutoClear(
            MachineWriteAutoClearPolicy.AutoClearFacts(
                recoveryKind = h.recovery.kind,
                recoveryMatchesConnectedDevice = h.recovery.matchesDevice("11:22:33:44:55:66"),
                connectedReady = true,
                connectedAddressPresent = true,
                downlinkControlUnresponsive = false,
                opaqueV2RecoveryFence = false,
                splitOwned = false,
                frame = MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_AWAKE_CLEAR,
                frameFresh = true,
                brewState = h.brewPreparation.state,
                brewWaitConsumedByActiveShot = false,
                settingsState = io.openhoyi.session.SettingsWriteTracker.State.IDLE,
                cupResetState = io.openhoyi.session.CupResetTracker.State.IDLE,
                scheduleState = io.openhoyi.session.SleepScheduleWriteTracker.State.IDLE,
                sleepNowState = io.openhoyi.session.SleepNowTracker.State.IDLE,
                idleSerialAfterBoundary = true,
                sleepSerialAfterBoundary = true,
                settingsFreshAfterBoundary = true,
                cupPairMatchedAfterBoundary = true,
                schedulePairFreshAfterBoundary = true,
                hasFreshAwakeOrAsleepIdle = true,
            ),
        )
        assertEquals(MachineWriteAutoClearPolicy.Target.NONE, otherMachine)
        assertTrue(h.recovery.pending)

        // Same Machine A reconnects and reports fresh normal idle -> auto-clears with ZERO extra writes!
        val sameMachine = MachineWriteAutoClearPolicy.evaluateAutoClear(
            MachineWriteAutoClearPolicy.AutoClearFacts(
                recoveryKind = h.recovery.kind,
                recoveryMatchesConnectedDevice = h.recovery.matchesDevice(h.address),
                connectedReady = true,
                connectedAddressPresent = true,
                downlinkControlUnresponsive = false,
                opaqueV2RecoveryFence = false,
                splitOwned = false,
                frame = MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_AWAKE_CLEAR,
                frameFresh = true,
                brewState = h.brewPreparation.state,
                brewWaitConsumedByActiveShot = false,
                settingsState = io.openhoyi.session.SettingsWriteTracker.State.IDLE,
                cupResetState = io.openhoyi.session.CupResetTracker.State.IDLE,
                scheduleState = io.openhoyi.session.SleepScheduleWriteTracker.State.IDLE,
                sleepNowState = io.openhoyi.session.SleepNowTracker.State.IDLE,
                idleSerialAfterBoundary = true,
                sleepSerialAfterBoundary = true,
                settingsFreshAfterBoundary = true,
                cupPairMatchedAfterBoundary = true,
                schedulePairFreshAfterBoundary = true,
                hasFreshAwakeOrAsleepIdle = true,
            ),
        )
        assertEquals(MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD, sameMachine)
        assertTrue(h.recovery.clear())
        h.brewPreparation.consumed()
        assertFalse(h.recovery.pending)
        assertEquals(BrewPreparation.State.IDLE, h.brewPreparation.state)
        assertEquals(writesBeforeDisconnect, h.sentTargets.size)
    }

    @Test
    fun physicalLeverPassiveShotDuringPreheatConsumesBrewWaitWithoutFalseWarningAndClearsOnEnd() {
        val h = AsyncPreheatSwitchHarness()
        h.establishReadyPreheat(profileId = "espresso-92", targetC = 92)
        val detector = io.openhoyi.session.PassiveShotDetector()
        val passiveFrame1 = io.openhoyi.protocol.ExtractionTelemetry(
            slotOrPhase = 6,
            elapsedSeconds = 1,
            pressureTenthsBar = 40,
            totalWaterTenthsMl = 20,
            brewTemperatureHundredthsC = 9300,
            flowTenthsMlPerSecond = 20,
            statusBits = 64, // valveOpen = true, brewWait = false
            manualStageRaw = 0,
            raw = io.openhoyi.protocol.ByteFrame(byteArrayOf(0x80.toByte())),
        )
        val passiveFrame2 = passiveFrame1.copy(elapsedSeconds = 2, totalWaterTenthsMl = 45)

        // Frame 1 registers candidate; preheat is still READY so no recovery warning.
        assertTrue(detector.observe(passiveFrame1, atMs = 1_000L, appShotInProgress = false).isEmpty())
        assertNull(MachineRecoveryText.resource(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = false))

        // Frame 2 emits PassiveShotDetector.Event.Started -> mirrors MobileService.consumeActivePreheatForPassiveShot().
        val startEvents = detector.observe(passiveFrame2, atMs = 1_500L, appShotInProgress = false)
        assertTrue(startEvents.any { it is io.openhoyi.session.PassiveShotDetector.Event.Started })
        assertTrue(detector.active)

        val owner = h.recovery.captureOwnership()
        h.brewPreparation.consumed()
        var brewWaitPassiveShotStarted = true
        assertEquals(BrewPreparation.State.IDLE, h.brewPreparation.state)
        assertEquals(MachineWriteRecoveryState.Kind.BREW_WAIT, h.recovery.kind)

        // Throughout the physical lever shot:
        // 1. Warning policy suppresses BREW_WAIT (zero orange capsule / Home banner).
        // 2. Auto-clear and user-dismiss both defer until the passive shot settles.
        val consumedNow = brewWaitPassiveShotStarted && detector.active
        assertTrue(consumedNow)
        assertNull(MachineRecoveryWarningPolicy.warningKind(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = consumedNow))
        assertNull(MachineRecoveryText.resource(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = consumedNow))
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateUserDismiss(
                MachineWriteAutoClearPolicy.UserDismissFacts(
                    recoveryKind = h.recovery.kind,
                    manualSafetyPending = false,
                    opaqueV2RecoveryFence = false,
                    splitOwned = false,
                    shotActive = true,
                    brewWaitConsumedByActiveShot = consumedNow,
                    brewState = h.brewPreparation.state,
                    settingsState = io.openhoyi.session.SettingsWriteTracker.State.IDLE,
                    cupResetState = io.openhoyi.session.CupResetTracker.State.IDLE,
                    scheduleState = io.openhoyi.session.SleepScheduleWriteTracker.State.IDLE,
                    sleepNowState = io.openhoyi.session.SleepNowTracker.State.IDLE,
                ),
            ),
        )

        // Lever closed -> machine returns to idle for > 2.8s -> Event.Ended cleanly clears durable BREW_WAIT.
        val idle = io.openhoyi.protocol.IdleTelemetry(
            brewTemperatureHundredthsC = 9280,
            steamTemperatureHundredthsC = 12800,
            brewPressureTenthsBar = 0,
            steamPressureTenthsBar = 15,
            sleepStateRaw = 0,
            alarmBits = 0,
            cupCount = 10,
            extraSensorRaw = 0,
            raw = io.openhoyi.protocol.ByteFrame(byteArrayOf(0x40)),
        )
        val endEvents = detector.observe(idle, atMs = 4_600L, appShotInProgress = false)
        assertEquals(listOf(io.openhoyi.session.PassiveShotDetector.Event.Ended), endEvents)
        assertFalse(detector.active)
        assertTrue(h.recovery.clear(owner))
        brewWaitPassiveShotStarted = false
        assertFalse(h.recovery.pending)
        assertNull(MachineRecoveryText.resource(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = false))
    }

    @Test
    fun serialPreheatCancellingTransitionKeepsAttentionQuietWithoutFlicker() {
        val h = AsyncPreheatSwitchHarness()
        h.establishReadyPreheat(profileId = "curve-a", targetC = 92)

        // Entering CANCELLING during SwitchTarget / StepBoilerTarget / ApplySetting / EnterSleep / CancelPreheat:
        // MachineRecoveryWarningPolicy keeps the write gate armed (BREW_WAIT), while
        // SafetyNotificationPresentation.machineAttention(..., writeProgress = true) suppresses UI flicker!
        val cancelToken = requireNotNull(h.brewPreparation.beginCancel())
        assertEquals(BrewPreparation.State.CANCELLING, h.brewPreparation.state)
        val safetyRes = MachineRecoveryText.resource(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = false)
        assertEquals(R.string.machine_recovery_brew_wait, safetyRes)
        assertNull(
            SafetyNotificationPresentation.machineAttention(
                resource = safetyRes,
                writeProgress = true,
                splitRecovery = false,
            ),
        )

        // Once CANCELLING completes and record clears, attention remains null even with writeProgress = false.
        assertTrue(h.brewPreparation.cancelled(cancelToken, OperationResult.Success()))
        assertTrue(h.recovery.clear())
        h.brewPreparation.consumed()
        assertNull(MachineRecoveryText.resource(h.recovery.kind, h.brewPreparation.state, consumedByActiveShot = false))
    }
}
