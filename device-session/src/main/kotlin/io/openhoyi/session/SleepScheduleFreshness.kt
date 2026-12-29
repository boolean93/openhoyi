package io.openhoyi.session

import io.openhoyi.protocol.SleepPart
import io.openhoyi.protocol.WeeklySleepSchedule

/** Software policy, not a firmware transaction identifier or guaranteed notification cadence. */
object SleepScheduleFreshness {
    const val MAX_PAIR_GAP_MS = 10_000L
    const val SECOND_PART_WAIT_MS = 3_000L

    fun hasFreshPair(first: SleepPart?, firstAt: Long?, second: SleepPart?, secondAt: Long?, now: Long): Boolean {
        if (first == null || second == null || first.firstDaySundayIndex != 0 ||
            first.enabledBits == null || first.days.size != 4 ||
            second.firstDaySundayIndex != 4 || second.days.size != 3) return false
        if (!SettingsFreshness.isFresh(firstAt, now) || !SettingsFreshness.isFresh(secondAt, now)) return false
        if (firstAt == null || secondAt == null || secondAt < firstAt || secondAt - firstAt > MAX_PAIR_GAP_MS) return false
        return true
    }

    /** Factory-erased flash returns 0xFF (0x7F after bit7 mask) for unset weekly sleep slots. */
    fun isUnconfigured(first: SleepPart?, second: SleepPart?): Boolean {
        if (first == null || second == null || first.firstDaySundayIndex != 0 ||
            first.enabledBits == null || first.days.size != 4 ||
            second.firstDaySundayIndex != 4 || second.days.size != 3) return false
        val days = first.days + second.days
        return WeeklySleepSchedule.fromReadback(first, second) == null &&
            days.all { day ->
                (day.sleepHour == 0x7F || day.sleepHour == 0xFF) &&
                    day.sleepMinute == 0xFF && day.wakeHour == 0xFF && day.wakeMinute == 0xFF
            }
    }

    /** After 0x83 0x40 arrives, firmware emits 0x83 0x80 on the next 1Hz tick (~1s later). */
    fun isAwaitingSecondPart(first: SleepPart?, firstAt: Long?, secondAt: Long?, now: Long): Boolean =
        first != null && first.firstDaySundayIndex == 0 && secondAt == null &&
            firstAt != null && firstAt >= 0 && now >= firstAt && now - firstAt <= SECOND_PART_WAIT_MS

    fun isFresh(first: SleepPart?, firstAt: Long?, second: SleepPart?, secondAt: Long?, now: Long): Boolean =
        hasFreshPair(first, firstAt, second, secondAt, now) && WeeklySleepSchedule.fromReadback(first, second) != null

    /**
     * True when a fresh, ordered `0x83 0x40` + `0x83 0x80` pair represents valid live machine state,
     * including a factory-blank `0xFF` unconfigured EEPROM (used for same-machine recovery auto-clear).
     */
    fun hasLiveReadbackPair(first: SleepPart?, firstAt: Long?, second: SleepPart?, secondAt: Long?, now: Long): Boolean =
        hasFreshPair(first, firstAt, second, secondAt, now) &&
            (WeeklySleepSchedule.fromReadback(first, second) != null || isUnconfigured(first, second))
}
