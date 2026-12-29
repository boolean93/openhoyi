package io.openhoyi.mobile

import io.openhoyi.session.SleepNowTracker.State
import org.junit.Assert.*
import org.junit.Test

class SleepRecoveryPresentationTest {
    @Test fun requestStateWinsOverOldAwakeTelemetryWhileQuietUnknownUsesLiveTelemetry(){
        assertEquals(R.string.sleep_entering,SleepPresentation.status(State.WRITING,0))
        assertEquals(R.string.sleep_entering,SleepPresentation.status(State.WAITING_ASLEEP,0))
        assertEquals(R.string.task_shell_machine_awake,SleepPresentation.status(State.UNKNOWN,0))
        assertEquals(R.string.task_shell_machine_asleep,SleepPresentation.status(State.UNKNOWN,1))
        assertEquals(R.string.task_shell_machine_unconfirmed,SleepPresentation.status(State.UNKNOWN,null))
        assertNull(SleepPresentation.hint(State.UNKNOWN,0))
    }
    @Test fun sleepNeedsFreshEvidenceOrExplicitlyQualifiedSameSessionHistory(){
        assertEquals(R.string.task_shell_machine_asleep,SleepPresentation.status(State.CONFIRMED,1))
        assertEquals(R.string.sleep_status_last_confirmed,SleepPresentation.status(State.CONFIRMED,null,1))
        assertEquals(R.string.sleep_status_last_confirmed_hint,SleepPresentation.hint(State.CONFIRMED,null,1))
        assertEquals(R.string.task_shell_machine_awake,SleepPresentation.status(State.CONFIRMED,0))
        assertEquals(R.string.task_shell_machine_unconfirmed,SleepPresentation.status(State.CONFIRMED,null,0))
        assertEquals(R.string.task_shell_machine_unconfirmed,SleepPresentation.status(State.CONFIRMED,null,null))
        assertNull(SleepPresentation.hint(State.CONFIRMED,null,0))
    }
    @Test fun compactSleepLabelsAndEverySleepActionStayWithinFourChineseCharacters(){
        val catalog=org.json.JSONObject(java.io.File("../localization/catalog/source.json").readText()).getJSONObject("strings")
        val states=listOf(R.string.sleep_entering,R.string.sleep_status_unknown,
            R.string.sleep_status_last_confirmed,R.string.sleep_status_failed,R.string.task_shell_machine_unconfirmed,
            R.string.task_shell_machine_awake,R.string.task_shell_machine_asleep)
        for(resource in states){
            val text=DefaultStringResources.template(SleepPresentation.compactStatus(resource))
            assertTrue(text,text.length<=4);assertFalse(text.contains('\n'))
        }
        for(key in listOf("home_sleep_button","home_sleep_send","task_shell_action_sleep","task_shell_machine_asleep","task_shell_action_wake_on_machine","task_shell_sleep_wake")){
            val text=catalog.getString(key);assertTrue(key,text.length<=4);assertFalse(key,text.contains('\n'))
        }
        assertEquals(R.string.task_shell_machine_asleep, SleepPresentation.compactStatus(R.string.sleep_status_last_confirmed))
        assertNull(SleepPresentation.compactHint(R.string.sleep_status_last_confirmed_hint))
        assertNull(SleepPresentation.compactHint(R.string.task_shell_sleep_wake_hint))
        assertNull(SleepPresentation.compactHint(R.string.sleep_status_unknown_hint))
    }

}
