package io.openhoyi.mobile

import io.openhoyi.protocol.SleepDay
import io.openhoyi.protocol.WeeklySleepDay
import io.openhoyi.protocol.WeeklySleepSchedule
import org.junit.Assert.*
import org.junit.Test

class SleepScheduleEditTest {
    private val baseline = WeeklySleepSchedule((0..6).map { WeeklySleepDay(it % 2 == 0, SleepDay(21, it, 7, it)) })
    private val value = WeeklySleepDay(true, SleepDay(23, 30, 6, 45))

    @Test fun allDaysSetsEveryDayWithoutMutatingBaseline() {
        val before = baseline.days.toList()
        val target = SleepScheduleEdit.target(baseline, null, value)
        assertEquals(List(7) { value }, target.days)
        assertEquals(before, baseline.days)
        assertTrue(SleepScheduleEdit.accepts(baseline, target, true))
        assertFalse(SleepScheduleEdit.accepts(baseline, target, false))
    }
    @Test fun eachDayCanOverrideUniformWeekWithoutChangingOtherDays() {
        val week = SleepScheduleEdit.target(baseline, null, value)
        for (day in 0..6) {
            val override = value.copy(enabled = false)
            val target = SleepScheduleEdit.target(week, day, override)
            assertEquals(override, target.days[day])
            assertTrue(target.days.indices.filter { it != day }.all { target.days[it] == value })
            assertTrue(SleepScheduleEdit.accepts(week, target, false))
            assertFalse(SleepScheduleEdit.accepts(week, target, true))
        }
    }
    @Test fun arbitraryMultiDayAndUnchangedWritesAreRejected() {
        val mixed = SleepScheduleEdit.target(SleepScheduleEdit.target(baseline, 1, value), 3, value)
        assertFalse(SleepScheduleEdit.accepts(baseline, mixed, true))
        assertFalse(SleepScheduleEdit.accepts(baseline, mixed, false))
        assertFalse(SleepScheduleEdit.accepts(baseline, baseline, false))
        val uniform = SleepScheduleEdit.target(baseline, null, value)
        assertFalse(SleepScheduleEdit.accepts(uniform, uniform, true))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidDayRejected() {
        SleepScheduleEdit.target(baseline, 7, value)
    }

    @Test fun prefillForAllDaysHandlesUniformAndMixedWeeks() {
        val uniformWeek = WeeklySleepSchedule(List(7) { value })
        val uniformPrefill = SleepScheduleEdit.prefillForAllDays(uniformWeek, todaySundayIndex = 3)
        assertTrue(uniformPrefill.uniform)
        assertEquals(value, uniformPrefill.day)

        // Mixed week with today enabled -> prefers today.
        val todayEnabled = SleepScheduleEdit.prefillForAllDays(baseline, todaySundayIndex = 2)
        assertFalse(todayEnabled.uniform)
        assertEquals(baseline.days[2], todayEnabled.day)

        // Mixed week with today disabled -> prefers most frequent enabled schedule.
        val workday = WeeklySleepDay(true, SleepDay(23, 0, 7, 0))
        val weekendOff = WeeklySleepDay(false, SleepDay(22, 0, 8, 0))
        val weekdayOnly = WeeklySleepSchedule(List(7) { idx -> if (idx in 1..5) workday else weekendOff })
        val sundayPrefill = SleepScheduleEdit.prefillForAllDays(weekdayOnly, todaySundayIndex = 0)
        assertFalse(sundayPrefill.uniform)
        assertEquals(workday, sundayPrefill.day)

        // Mixed week with all days disabled -> falls back to today.
        val allDisabledMixed = WeeklySleepSchedule((0..6).map { WeeklySleepDay(false, SleepDay(20, it, 6, it)) })
        val disabledPrefill = SleepScheduleEdit.prefillForAllDays(allDisabledMixed, todaySundayIndex = 4)
        assertFalse(disabledPrefill.uniform)
        assertEquals(allDisabledMixed.days[4], disabledPrefill.day)
    }
}
