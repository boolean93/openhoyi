package io.openhoyi.mobile

import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.ShotStartObservation
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker

/** Conservative display projection only; command gates remain with the existing owners. */
internal object TaskShellDeviceStatus {
    fun coffee(active: Boolean, sleep: SleepNowTracker.State?, setting: SettingsWriteTracker.State?,
        unavailable: Boolean, running: Boolean, connection: DeviceState, sleepRaw: Int?,
        failure: CoffeeSessionFailure? = null,lastSleepRaw:Int?=sleepRaw,
        preparation:BrewPreparation.State=BrewPreparation.State.IDLE,preparationAtTarget:Boolean=false,alarmBlocked:Boolean=false,
        shot:ExtractionState=ExtractionState.IDLE,shotObservation:ShotStartObservation?=null,
        requiresStartObservation:Boolean=false,legacyFlowObserved:Boolean=false,
        downlinkUnresponsive:Boolean=false): Int {
        val shotStatus = when (ExtractionStartObservationPresentation.displayState(
            shot, shotObservation, requiresStartObservation, legacyFlowObserved)) {
            ExtractionState.STARTING -> R.string.extraction_state_starting
            ExtractionState.RUNNING -> R.string.task_shell_machine_extraction
            ExtractionState.STOP_REQUESTED -> R.string.extraction_state_stopping
            ExtractionState.OUTCOME_UNKNOWN -> R.string.extraction_state_unknown
            else -> null
        }
        return when {
            !running -> R.string.device_state_disconnected
            downlinkUnresponsive && !connecting(connection) -> R.string.task_shell_machine_downlink_unresponsive
            connection != DeviceState.READY -> DeviceStatusText.coffeeResource(connection, failure)
            alarmBlocked -> R.string.task_shell_machine_unavailable
            active -> R.string.task_shell_machine_extraction
            shotStatus != null -> shotStatus
            sleep in setOf(SleepNowTracker.State.UNKNOWN,SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP) ->
                SleepPresentation.status(sleep,sleepRaw,lastSleepRaw)
            setting == SettingsWriteTracker.State.UNKNOWN -> R.string.task_shell_machine_unknown
            sleep == SleepNowTracker.State.CONFIRMED && sleepRaw==null && lastSleepRaw==1 -> R.string.sleep_status_last_confirmed
            unavailable || PreheatStatusPresentation.abnormal(preparation) -> R.string.task_shell_machine_unavailable
            sleepRaw!=1 && preparation in setOf(BrewPreparation.State.WRITING,BrewPreparation.State.WAITING_TEMP) ->
                R.string.auto_preheat_heating
            sleepRaw!=1 && preparation==BrewPreparation.State.READY -> if(preparationAtTarget)
                R.string.task_shell_machine_preheat_ready else R.string.home_boiler_preheat_occupied
            else -> SleepPresentation.status(sleep,sleepRaw,lastSleepRaw)
        }
    }

    fun connecting(state: DeviceState): Boolean = state in setOf(DeviceState.CONNECTING,
        DeviceState.DISCOVERING, DeviceState.SUBSCRIBING, DeviceState.INITIALIZING,
        DeviceState.SYNCHRONIZING)

    fun canReconnect(state: DeviceState, active: Boolean): Boolean = !active && !connecting(state)

    fun scale(state: DeviceState, suppressed: Boolean, nonGramUnit: String? = null): Int = when {
        state == DeviceState.READY -> R.string.task_shell_scale_connected
        state == DeviceState.UNSUPPORTED -> R.string.task_shell_scale_unsupported
        nonGramUnit != null && state in setOf(DeviceState.SYNCHRONIZING, DeviceState.FAILED) ->
            R.string.device_state_scale_non_gram
        state == DeviceState.DISCONNECTED && suppressed -> R.string.task_shell_scale_manually_disconnected
        connecting(state) -> R.string.device_state_connecting
        else -> DeviceStatusText.resource(state)
    }
}
