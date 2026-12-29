package io.openhoyi.mobile

import io.openhoyi.session.DeviceState
import io.openhoyi.session.SettingsWriteTracker.State
import io.openhoyi.session.SleepNowTracker
import org.junit.Assert.*
import org.junit.Test

class TemperatureWritePresentationTest {
    @Test fun temperatureFeedbackNeverReplacesCoffeeStatus() {
        for(temperature in State.entries) {
            val status=TemperatureWritePresentation.machineStatus(State.IDLE,temperature)
            assertEquals(R.string.task_shell_machine_awake,TaskShellDeviceStatus.coffee(
                false,null,status,false,true,DeviceState.READY,0))
            assertEquals(R.string.device_state_disconnected,TaskShellDeviceStatus.coffee(
                false,null,status,false,true,DeviceState.DISCONNECTED,null))
            assertEquals(R.string.task_shell_machine_unavailable,TaskShellDeviceStatus.coffee(
                false,null,status,true,true,DeviceState.READY,0))
            assertEquals(R.string.task_shell_machine_extraction,TaskShellDeviceStatus.coffee(
                true,null,status,false,true,DeviceState.READY,0))
            assertEquals(R.string.sleep_entering,TaskShellDeviceStatus.coffee(
                false,SleepNowTracker.State.WRITING,status,false,true,DeviceState.READY,0))
            assertEquals(R.string.task_shell_machine_awake,TaskShellDeviceStatus.coffee(
                false,SleepNowTracker.State.UNKNOWN,status,false,true,DeviceState.READY,0))
        }
    }
    @Test fun readbackTimeoutDoesNotDisableControlsButWireWriteRemainsSingleFlight() {
        for(temperature in listOf(State.WAITING_READBACK,State.UNKNOWN,State.FAILED,State.RECONCILED))
            assertEquals(State.IDLE,TemperatureWritePresentation.controlState(State.IDLE,temperature))
        assertEquals(State.WRITING,TemperatureWritePresentation.controlState(State.IDLE,State.WRITING))
        assertEquals(State.UNKNOWN,TemperatureWritePresentation.controlState(State.UNKNOWN,State.UNKNOWN))
        assertEquals(State.WAITING_READBACK,TemperatureWritePresentation.machineStatus(State.WAITING_READBACK,State.UNKNOWN))
    }
    @Test fun dispatchRechecksLiveWritingRatherThanEarlierNonBlockingReadback() {
        var temperature=State.WAITING_READBACK
        val dispatchAllowed={ TemperatureWritePresentation.controlState(State.IDLE,temperature) !in
            setOf(State.WRITING,State.WAITING_READBACK,State.UNKNOWN) }
        assertTrue(dispatchAllowed())
        temperature=State.WRITING // An explicit new write starts after the original UI check.
        assertFalse(dispatchAllowed())
        temperature=State.UNKNOWN
        assertTrue(dispatchAllowed()) // Unknown temperature feedback is not a machine fault.
    }

    @Test fun explicitOrdinarySettingAfterRestartTakesFeedbackPriorityThroughConfirmation() {
        assertEquals(State.UNKNOWN,TemperatureWritePresentation.feedbackState(State.IDLE,State.UNKNOWN,
            false,true,false))
        for(machine in listOf(State.WRITING,State.WAITING_READBACK,State.CONFIRMED,State.FAILED,State.RECONCILED)) {
            assertEquals(machine,TemperatureWritePresentation.feedbackState(machine,State.UNKNOWN,false,true,true))
        }
        assertEquals(State.WAITING_READBACK,TemperatureWritePresentation.feedbackState(State.CONFIRMED,
            State.WAITING_READBACK,true,false,true))
    }

    @Test fun inFlightOrdinarySettingStaysBlockingForTemperatureWriteEvenWhenQuietWarningIsNull() {
        val blocking = setOf(State.WRITING, State.WAITING_READBACK)
        for (machine in blocking) {
            for (temperature in State.entries) {
                assertTrue(
                    "machine=$machine temperature=$temperature must block concurrent setting/temperature writes",
                    TemperatureWritePresentation.controlState(machine, temperature) in blocking,
                )
            }
        }
        // Residual quiet UNKNOWN ordinary setting or non-writing temperature readback must not block.
        for (machine in listOf(State.IDLE, State.CONFIRMED, State.FAILED, State.RECONCILED, State.UNKNOWN)) {
            for (temperature in listOf(State.IDLE, State.WAITING_READBACK, State.CONFIRMED, State.FAILED, State.RECONCILED, State.UNKNOWN)) {
                assertFalse(
                    "machine=$machine temperature=$temperature must remain non-blocking",
                    TemperatureWritePresentation.controlState(machine, temperature) in blocking,
                )
            }
            assertEquals(State.WRITING, TemperatureWritePresentation.controlState(machine, State.WRITING))
        }
    }

}
