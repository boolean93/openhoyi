package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.Settings
import io.openhoyi.session.SettingsWriteTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineSettingsWriteQueueTest {
    private fun sampleSettings(
        flags: Int = 0x20, // brewHeating=on, steamHeating=off, light=off, studio=off, tank
        brewCompensationTenthsC: Int = 0,
        standbyMinutes: Int = 15,
        standbyTemperatureC: Int = 70,
    ) = Settings(
        firmwareMajor = 1,
        firmwareMinor = 1,
        firmwarePatch = 3,
        flags = flags,
        brewTemperatureC = 93,
        brewCompensationTenthsC = brewCompensationTenthsC,
        steamTemperatureC = 125,
        standbyMinutes = standbyMinutes,
        standbyTemperatureC = standbyTemperatureC,
        cupCount = 12,
        filterFlags = 0,
        raw = ByteFrame(byteArrayOf()),
    )

    @Test fun confirmPolicyOnlyRequiresDialogForWaterSupply() {
        assertTrue(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.WaterSupply(true)))
        assertFalse(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.Light(true)))
        assertFalse(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.RunMode(true)))
        assertFalse(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.BrewCompensation(2)))
        assertFalse(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.StandbyDelay(30, 70)))
        assertFalse(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.StandbyTemperature(75, 15)))
        assertFalse(MachineSettingsConfirmPolicy.requiresConfirmation(MachineSettingChange.SleepScheduleEnabled(true)))
        assertNull(MachineSettingsWriteQueue.Intent.fromChange(MachineSettingChange.WaterSupply(true)))
        assertNull(MachineSettingsWriteQueue.Intent.fromChange(MachineSettingChange.BrewTemperature(93)))
        assertNull(MachineSettingsWriteQueue.Intent.fromChange(MachineSettingChange.SteamTemperature(125)))
    }

    @Test fun serializesMultipleSettingsAndResolvesSharedStandbyFromFreshReadback() {
        val queue = MachineSettingsWriteQueue()
        val observed = sampleSettings(flags = 0x20, standbyMinutes = 15, standbyTemperatureC = 70)
        queue.sessionChanged("session-1")

        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.Light(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.StandbyDelay(30), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.StandbyTemperature(75), observed))
        assertEquals(3, queue.queuedCount)

        // Dispatch #1: Light
        val first = requireNotNull(queue.peekNext(observed))
        val firstChange = requireNotNull(first.resolve(observed))
        queue.markDispatched(first, firstChange, MachineSettingsWriteQueue.Channel.ORDINARY)
        assertEquals(MachineSettingsWriteQueue.Feedback.CONFIRMING, queue.feedback(MachineSettingsWriteQueue.Slot.LIGHT))
        assertEquals(MachineSettingsWriteQueue.Feedback.QUEUED, queue.feedback(MachineSettingsWriteQueue.Slot.STANDBY_DELAY))
        // Cannot re-enqueue the currently in-flight slot
        assertFalse(queue.enqueue(MachineSettingsWriteQueue.Intent.Light(false), observed))
        // Cannot cancel in-flight slot
        assertFalse(queue.cancelQueued(MachineSettingsWriteQueue.Slot.LIGHT))

        // Confirm #1
        queue.observe(MachineSettingsWriteQueue.Channel.ORDINARY, firstChange, SettingsWriteTracker.State.CONFIRMED)
        assertNull(queue.inFlight)

        // Dispatch #2: StandbyDelay(30, 70)
        val afterLight = observed.copy(flags = observed.flags or 0x08)
        val second = requireNotNull(queue.peekNext(afterLight))
        val secondChange = requireNotNull(second.resolve(afterLight))
        assertEquals(MachineSettingChange.StandbyDelay(30, 70), secondChange)
        queue.markDispatched(second, secondChange, MachineSettingsWriteQueue.Channel.TEMPERATURE)
        queue.observe(MachineSettingsWriteQueue.Channel.TEMPERATURE, secondChange, SettingsWriteTracker.State.CONFIRMED)

        // Dispatch #3: StandbyTemperature(75) must pair with freshly observed standbyMinutes=30 (not stale 15)
        val afterDelay = afterLight.copy(standbyMinutes = 30)
        val third = requireNotNull(queue.peekNext(afterDelay))
        val thirdChange = requireNotNull(third.resolve(afterDelay))
        assertEquals(MachineSettingChange.StandbyTemperature(75, 30), thirdChange)
        queue.markDispatched(third, thirdChange, MachineSettingsWriteQueue.Channel.TEMPERATURE)
        queue.observe(MachineSettingsWriteQueue.Channel.TEMPERATURE, thirdChange, SettingsWriteTracker.State.CONFIRMED)

        assertFalse(queue.active)
    }

    @Test fun unknownOrFailureHaltsQueueAndMarksRemainingUnsentWithoutReplay() {
        val queue = MachineSettingsWriteQueue()
        val observed = sampleSettings()
        queue.sessionChanged("session-1")

        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.Light(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.RunMode(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.BrewCompensation(2), observed))

        val first = requireNotNull(queue.peekNext(observed))
        val firstChange = requireNotNull(first.resolve(observed))
        queue.markDispatched(first, firstChange, MachineSettingsWriteQueue.Channel.ORDINARY)

        queue.observe(MachineSettingsWriteQueue.Channel.ORDINARY, firstChange, SettingsWriteTracker.State.UNKNOWN)

        assertFalse(queue.active)
        assertNull(queue.inFlight)
        assertEquals(0, queue.queuedCount)
        assertEquals(MachineSettingsWriteQueue.Feedback.UNKNOWN_WITH_UNSENT, queue.feedback(MachineSettingsWriteQueue.Slot.LIGHT))
        assertEquals(MachineSettingsWriteQueue.Feedback.NOT_SENT, queue.feedback(MachineSettingsWriteQueue.Slot.RUN_MODE))
        assertEquals(MachineSettingsWriteQueue.Feedback.NOT_SENT, queue.feedback(MachineSettingsWriteQueue.Slot.BREW_COMPENSATION))
    }

    @Test fun disconnectStopsQueueAndCancelRemovesOnlyUnsentItems() {
        val queue = MachineSettingsWriteQueue()
        val observed = sampleSettings()
        queue.sessionChanged("session-1")

        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.Light(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.RunMode(true), observed))
        assertTrue(queue.cancelQueued(MachineSettingsWriteQueue.Slot.RUN_MODE))
        assertNull(queue.feedback(MachineSettingsWriteQueue.Slot.RUN_MODE))

        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.BrewCompensation(3), observed))
        val first = requireNotNull(queue.peekNext(observed))
        val firstChange = requireNotNull(first.resolve(observed))
        queue.markDispatched(first, firstChange, MachineSettingsWriteQueue.Channel.ORDINARY)

        // Disconnect while in-flight
        queue.sessionChanged(null)
        assertFalse(queue.active)
        assertEquals(MachineSettingsWriteQueue.Feedback.UNKNOWN_WITH_UNSENT, queue.feedback(MachineSettingsWriteQueue.Slot.LIGHT))
        assertEquals(MachineSettingsWriteQueue.Feedback.NOT_SENT, queue.feedback(MachineSettingsWriteQueue.Slot.BREW_COMPENSATION))
        assertNotNull(queue.allFeedbacks()[MachineSettingsWriteQueue.Slot.LIGHT])
    }

    @Test fun failureHaltsCurrentBatchButAllowsLaterFreshUserSubmission() {
        val queue = MachineSettingsWriteQueue()
        val observed = sampleSettings()
        queue.sessionChanged("session-1")

        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.Light(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.BrewHeating(false), observed))

        val first = requireNotNull(queue.peekNext(observed))
        val firstChange = requireNotNull(first.resolve(observed))
        queue.markDispatched(first, firstChange, MachineSettingsWriteQueue.Channel.ORDINARY)
        queue.observe(MachineSettingsWriteQueue.Channel.ORDINARY, firstChange, SettingsWriteTracker.State.FAILED)

        assertFalse(queue.active)
        assertEquals(MachineSettingsWriteQueue.Feedback.FAILED_WITH_UNSENT, queue.feedback(MachineSettingsWriteQueue.Slot.LIGHT))
        assertEquals(MachineSettingsWriteQueue.Feedback.NOT_SENT, queue.feedback(MachineSettingsWriteQueue.Slot.BREW_HEATING))

        // A later explicit user click can enqueue and dispatch cleanly without being permanently deadlocked.
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.BrewHeating(false), observed))
        val retry = requireNotNull(queue.peekNext(observed))
        assertEquals(MachineSettingsWriteQueue.Slot.BREW_HEATING, retry.slot)
        val retryChange = requireNotNull(retry.resolve(observed))
        queue.markDispatched(retry, retryChange, MachineSettingsWriteQueue.Channel.ORDINARY)
        queue.observe(MachineSettingsWriteQueue.Channel.ORDINARY, retryChange, SettingsWriteTracker.State.CONFIRMED)
        assertFalse(queue.active)
        assertNull(queue.feedback(MachineSettingsWriteQueue.Slot.BREW_HEATING))
    }

    @Test fun cancelPendingDropsQueuedTailWhileKeepingInFlightObserved() {
        val queue = MachineSettingsWriteQueue()
        val observed = sampleSettings()
        queue.sessionChanged("session-1")

        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.Light(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.RunMode(true), observed))
        assertTrue(queue.enqueue(MachineSettingsWriteQueue.Intent.BrewHeating(false), observed))

        val first = requireNotNull(queue.peekNext(observed))
        val firstChange = requireNotNull(first.resolve(observed))
        queue.markDispatched(first, firstChange, MachineSettingsWriteQueue.Channel.ORDINARY)

        // Interruption (e.g. backgrounding or lever pull) cancels only unsent tail; in-flight stays observed.
        assertTrue(queue.cancelPending())
        assertTrue(queue.active)
        assertEquals(MachineSettingsWriteQueue.Slot.LIGHT, queue.inFlightSlot)
        assertEquals(0, queue.queuedCount)
        assertEquals(MachineSettingsWriteQueue.Feedback.CONFIRMING, queue.feedback(MachineSettingsWriteQueue.Slot.LIGHT))
        assertEquals(MachineSettingsWriteQueue.Feedback.NOT_SENT, queue.feedback(MachineSettingsWriteQueue.Slot.RUN_MODE))
        assertEquals(MachineSettingsWriteQueue.Feedback.NOT_SENT, queue.feedback(MachineSettingsWriteQueue.Slot.BREW_HEATING))

        queue.observe(MachineSettingsWriteQueue.Channel.ORDINARY, firstChange, SettingsWriteTracker.State.CONFIRMED)
        assertFalse(queue.active)
    }
}
