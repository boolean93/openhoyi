package io.openhoyi.mobile

import io.openhoyi.session.CoffeeAlarmPolicy
import io.openhoyi.session.DeviceState
import io.openhoyi.session.StopReason

/** Eligibility for local encouragement only. Never a shot permission or an end detector. */
internal object BrewFeedbackCompletion {
    /** Non-blocking advisory alarms (C16 tail water) must never suppress or destroy the completion card. */
    fun allowed(observedEnd: Boolean, coffeeState: DeviceState, alarmBits: Int?, stopReason: StopReason?): Boolean =
        observedEnd && coffeeState == DeviceState.READY &&
            alarmBits != null && CoffeeAlarmPolicy.permitsNewControl(alarmBits) &&
            (stopReason == null || stopReason == StopReason.MANUAL || stopReason == StopReason.TARGET_WEIGHT || stopReason == StopReason.STAGE_COMPLETE)
}
