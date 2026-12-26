package io.openhoyi.mobile

import io.openhoyi.protocol.WeeklySleepDay
import io.openhoyi.protocol.WeeklySleepSchedule

/** Explicit all-days intent only permits a uniform week, never arbitrary multi-day writes. */
internal object SleepScheduleEdit {
    data class AllDaysPrefill(val day: WeeklySleepDay, val uniform: Boolean)

    fun prefillForAllDays(baseline: WeeklySleepSchedule, todaySundayIndex: Int): AllDaysPrefill {
        require(todaySundayIndex in 0..6)
        if (baseline.days.distinct().size == 1) {
            return AllDaysPrefill(baseline.days[0], uniform = true)
        }
        val today = baseline.days[todaySundayIndex]
        if (today.enabled) {
            return AllDaysPrefill(today, uniform = false)
        }
        val enabledCounts = linkedMapOf<WeeklySleepDay, Int>()
        baseline.days.filter { it.enabled }.forEach { day ->
            enabledCounts[day] = (enabledCounts[day] ?: 0) + 1
        }
        val preferred = enabledCounts.maxByOrNull { it.value }?.key ?: today
        return AllDaysPrefill(preferred, uniform = false)
    }

    fun target(baseline: WeeklySleepSchedule, day: Int?, value: WeeklySleepDay): WeeklySleepSchedule {
        require(day == null || day in 0..6)
        return WeeklySleepSchedule(baseline.days.mapIndexed { index, previous ->
            if (day == null || index == day) value else previous
        })
    }

    fun accepts(baseline: WeeklySleepSchedule, target: WeeklySleepSchedule, allDays: Boolean): Boolean {
        val changed = baseline.days.indices.count { baseline.days[it] != target.days[it] }
        return changed > 0 && if (allDays) target.days.distinct().size == 1 else changed == 1
    }
}
