package io.openhoyi.session

import io.openhoyi.protocol.DecodeResult
import io.openhoyi.protocol.HoyiCodec
import io.openhoyi.protocol.SleepDay
import io.openhoyi.protocol.SleepPart
import io.openhoyi.protocol.WeeklySleepDay
import io.openhoyi.protocol.WeeklySleepSchedule
import org.junit.Assert.*
import org.junit.Test

class SleepScheduleWriteTrackerTest {
    private fun part(hex: String) = (HoyiCodec.decode(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        as DecodeResult.Valid).value as SleepPart
    private val first = part("8340FE0A00071E0A00071E0A00071E0A00071E3D")
    private val second = part("83800A00071E0A00071E0A00071E10")
    private val original = requireNotNull(WeeklySleepSchedule.fromReadback(first, second))

    @Test fun confirmsOnlyAfterBothNewFragmentsMatchEntireWeek() {
        val changed = WeeklySleepSchedule(original.days.toMutableList().apply {
            this[0] = WeeklySleepDay(false, SleepDay(10, 0, 7, 30))
        })
        val tracker = SleepScheduleWriteTracker()
        val token = requireNotNull(tracker.begin(changed, 11, 11))
        assertFalse(tracker.observe(11, 11, first, second))
        assertTrue(tracker.written(token, OperationResult.Success(), 11, 11, first, second))
        assertFalse(tracker.observe(12, 12, first, second))
        assertFalse(tracker.observe(13, 11, first, second))
        val changedFirst = part("83407E0A00071E0A00071E0A00071E0A00071E3D")
        // A changed first fragment needs a new host serial; second remains unchanged.
        assertTrue(tracker.observe(14, 12, changedFirst, second))
        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, tracker.state)
    }

    @Test fun failedPartialWriteAndDisconnectRemainUnconfirmed() {
        val tracker = SleepScheduleWriteTracker()
        val token = requireNotNull(tracker.begin(original, 0, 0))
        assertNull(tracker.begin(original, 0, 0))
        assertTrue(tracker.written(token, OperationResult.Unknown("link"), 0, 0, first, second))
        assertEquals(SleepScheduleWriteTracker.State.UNKNOWN, tracker.state)
        assertNull(tracker.begin(original, 0, 0))
        assertTrue(tracker.observe(1, 1, first, second))
        assertEquals(SleepScheduleWriteTracker.State.RECONCILED, tracker.state)
        val next = requireNotNull(tracker.begin(original, 1, 1))
        assertFalse(tracker.written(token, OperationResult.Success(), 0, 0, first, second))
        assertTrue(tracker.written(next, OperationResult.Success(), 1, 1, first, second))
        tracker.disconnected(1, 1)
        assertFalse(tracker.observe(1, 1, first, second))
        assertEquals(SleepScheduleWriteTracker.State.UNKNOWN, tracker.state)
        assertTrue(tracker.observe(2, 2, first, second))
        assertEquals(SleepScheduleWriteTracker.State.RECONCILED, tracker.state)
    }

    @Test fun fragmentsBeforeSecondWriteCallbackCannotConfirmTheNewSchedule() {
        val tracker = SleepScheduleWriteTracker()
        val token = requireNotNull(tracker.begin(original, 4, 7))
        assertFalse(tracker.observe(5, 8, first, second))
        assertEquals(SleepScheduleWriteTracker.State.WRITING, tracker.state)
        assertTrue(tracker.written(token, OperationResult.Success(), 5, 8, first, second))
        assertEquals(SleepScheduleWriteTracker.State.WAITING_READBACK, tracker.state)
        assertFalse(tracker.observe(6, 8, first, second))
        assertTrue(tracker.observe(6, 9, first, second))
        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, tracker.state)
    }

    @Test fun sameConnectionStrictMatchAutoConfirmsUnknownWhileMismatchHalfAndDisconnectStayReconciled() {
        val changed = WeeklySleepSchedule(original.days.toMutableList().apply {
            this[0] = WeeklySleepDay(false, SleepDay(10, 0, 7, 30))
        })
        val changedFirst = part("83407E0A00071E0A00071E0A00071E0A00071E3D")

        // 1) Same-connection timeout -> half-packet stays UNKNOWN -> strict matching fresh pair auto-confirms.
        val matching = SleepScheduleWriteTracker()
        val t1 = requireNotNull(matching.begin(changed, 1, 1))
        assertTrue(matching.written(t1, OperationResult.Success(), 1, 1, first, second))
        assertTrue(matching.timeout(t1, 1, 1))
        assertEquals(SleepScheduleWriteTracker.State.UNKNOWN, matching.state)
        assertFalse(matching.canConfirm(2, 1, changedFirst, second, allowSameConnectionMatch = true))
        assertFalse(matching.observe(2, 1, changedFirst, second, allowSameConnectionMatch = true))
        assertEquals(SleepScheduleWriteTracker.State.UNKNOWN, matching.state)
        assertTrue(matching.canConfirm(2, 2, changedFirst, second, allowSameConnectionMatch = true))
        assertTrue(matching.observe(2, 2, changedFirst, second, allowSameConnectionMatch = true))
        assertEquals(SleepScheduleWriteTracker.State.CONFIRMED, matching.state)

        // 2) Same-connection timeout -> mismatched pair reconciles instead of confirming.
        val mismatched = SleepScheduleWriteTracker()
        val t2 = requireNotNull(mismatched.begin(changed, 1, 1))
        assertTrue(mismatched.written(t2, OperationResult.Success(), 1, 1, first, second))
        assertTrue(mismatched.timeout(t2, 1, 1))
        assertFalse(mismatched.canConfirm(2, 2, first, second, allowSameConnectionMatch = true))
        assertTrue(mismatched.observe(2, 2, first, second, allowSameConnectionMatch = true))
        assertEquals(SleepScheduleWriteTracker.State.RECONCILED, mismatched.state)

        // 3) Disconnect (even after timeout) forbids auto-confirm even if new connection matches target.
        val disconnected = SleepScheduleWriteTracker()
        val t3 = requireNotNull(disconnected.begin(changed, 1, 1))
        assertTrue(disconnected.written(t3, OperationResult.Success(), 1, 1, first, second))
        assertTrue(disconnected.timeout(t3, 1, 1))
        disconnected.disconnected(1, 1)
        assertFalse(disconnected.canConfirm(2, 2, changedFirst, second, allowSameConnectionMatch = true))
        assertTrue(disconnected.observe(2, 2, changedFirst, second, allowSameConnectionMatch = true))
        assertEquals(SleepScheduleWriteTracker.State.RECONCILED, disconnected.state)
    }
}
