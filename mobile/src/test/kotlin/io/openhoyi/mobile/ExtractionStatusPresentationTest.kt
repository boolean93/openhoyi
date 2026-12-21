package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.StopReason
import org.junit.Assert.*
import org.junit.Test

class ExtractionStatusPresentationTest {
    private val normal=ExtractionStatusPresentation.Facts()
    @Test fun freshAllClearNeverReservesAStatusForIdleRunningOrEnded() {
        for(state in listOf(ExtractionState.IDLE,ExtractionState.RUNNING,ExtractionState.ENDED_OBSERVED))
            assertTrue(ExtractionStatusPresentation.signals(normal.copy(state=state,active=state==ExtractionState.RUNNING)).isEmpty())
    }
    @Test fun simultaneousSafetyConditionsAllRemainReviewableWithCriticalFirst() {
        val signals=ExtractionStatusPresentation.signals(normal.copy(state=ExtractionState.OUTCOME_UNKNOWN,active=true,
            alarmBits=1,machineSafety=true,manualSafety=true,writePending=true,writeUnknown=true,
            notificationsBlocked=true,machineFresh=false,scaleExpected=true,scaleFresh=false))
        assertEquals(8,signals.size)
        assertEquals(ExtractionStatusPresentation.Severity.ADVICE,signals.last().severity)
        assertTrue(signals.take(7).all { it.severity==ExtractionStatusPresentation.Severity.CRITICAL })
    }
    @Test fun c16AdviceAndMissingOrStaleAlarmRemainUntilRealClear() {
        assertEquals(ExtractionStatusPresentation.Severity.ADVICE,ExtractionStatusPresentation.signals(normal.copy(alarmBits=1 shl 14)).single().severity)
        for(input in listOf(normal.copy(alarmBits=null),normal.copy(alarmAt=null),normal.copy(now=1501),normal.copy(alarmAt=1)))
            assertTrue(ExtractionStatusPresentation.signals(input).any { it.kind==ExtractionStatusPresentation.Kind.ALARM })
        assertTrue(ExtractionStatusPresentation.signals(normal.copy(now=1500)).isEmpty())
    }
    @Test fun progressAndUnknownPreparationArePersistentNotOrdinarySuccess() {
        for(state in listOf(ExtractionState.STARTING,ExtractionState.STOP_REQUESTED))
            assertEquals(ExtractionStatusPresentation.Severity.PROGRESS,ExtractionStatusPresentation.signals(normal.copy(state=state)).single().severity)
        assertEquals(ExtractionStatusPresentation.Severity.CRITICAL,ExtractionStatusPresentation.signals(normal.copy(preparationNeeded=true,preparation=BrewPreparation.State.UNKNOWN)).single().severity)
        assertTrue(ExtractionStatusPresentation.signals(normal.copy(active=true,scaleExpected=false,scaleFresh=false)).isEmpty())
    }
    @Test fun disconnectsAndStaleReadingsStayReviewableAfterEndingDespiteFreshAllClear() {
        for(state in listOf(ExtractionState.IDLE,ExtractionState.ENDED_OBSERVED)) {
            val signals=ExtractionStatusPresentation.signals(normal.copy(state=state,machineFresh=false,scaleExpected=true,scaleFresh=false))
            assertEquals(setOf(ExtractionStatusPresentation.Kind.MACHINE_DATA,ExtractionStatusPresentation.Kind.SCALE_DATA),signals.map { it.kind }.toSet())
            assertTrue(signals.all { it.severity==ExtractionStatusPresentation.Severity.ADVICE })
        }
    }
    @Test fun pollTicksDoNotRepeatCriticalAnnouncementOrCompletionToast() {
        val t=ExtractionStatusPresentation.Transitions()
        val fault=ExtractionStatusPresentation.signals(normal.copy(alarmBits=1))
        assertTrue(t.observe(ExtractionState.RUNNING,fault).announceCritical)
        repeat(20) { val next=t.observe(ExtractionState.RUNNING,fault);assertFalse(next.announceCritical);assertFalse(next.completed) }
        assertTrue(t.observe(ExtractionState.ENDED_OBSERVED,emptyList()).completed)
        repeat(20) { assertFalse(t.observe(ExtractionState.ENDED_OBSERVED,emptyList()).completed) }
        assertTrue(t.observe(ExtractionState.IDLE,fault).announceCritical)
        assertFalse(ExtractionStatusPresentation.Transitions().observe(ExtractionState.ENDED_OBSERVED,emptyList()).completed)
    }
    @Test fun rightLeverMismatchElevatesPassiveGuidanceToAdviceWithoutCriticalInterruption() {
        val ordinary = ExtractionStatusPresentation.signals(normal.copy(manualShot = true)).single()
        assertEquals(ExtractionStatusPresentation.Kind.GUIDANCE, ordinary.kind)
        assertEquals(ExtractionStatusPresentation.Severity.PROGRESS, ordinary.severity)

        val mismatched = ExtractionStatusPresentation.signals(
            normal.copy(manualShot = true, rightLeverMismatch = true)
        ).single()
        assertEquals(ExtractionStatusPresentation.Kind.GUIDANCE, mismatched.kind)
        assertEquals(ExtractionStatusPresentation.Severity.ADVICE, mismatched.severity)
        assertNotEquals(ordinary.identity, mismatched.identity)
    }
    @Test fun badgeSuppressesProgressAndNotificationOnlyNoiseWhilePreservingWarningsAndCritical() {
        assertEquals(ExtractionStatusPresentation.Badge.NONE, ExtractionStatusPresentation.badgeFor(emptyList()))
        assertEquals(
            ExtractionStatusPresentation.Badge.NONE,
            ExtractionStatusPresentation.badgeFor(ExtractionStatusPresentation.signals(normal.copy(notificationsBlocked = true))),
        )
        assertEquals(
            ExtractionStatusPresentation.Badge.NONE,
            ExtractionStatusPresentation.badgeFor(ExtractionStatusPresentation.signals(normal.copy(manualShot = true))),
        )
        assertEquals(
            ExtractionStatusPresentation.Badge.NONE,
            ExtractionStatusPresentation.badgeFor(
                ExtractionStatusPresentation.signals(
                    normal.copy(preparationNeeded = true, preparation = BrewPreparation.State.WAITING_TEMP),
                ),
            ),
        )
        assertEquals(
            ExtractionStatusPresentation.Badge.WARNING,
            ExtractionStatusPresentation.badgeFor(
                ExtractionStatusPresentation.signals(normal.copy(scaleExpected = true, scaleFresh = false)),
            ),
        )
        assertEquals(
            ExtractionStatusPresentation.Badge.CRITICAL,
            ExtractionStatusPresentation.badgeFor(
                ExtractionStatusPresentation.signals(normal.copy(alarmBits = 1, notificationsBlocked = true)),
            ),
        )
    }
    @Test fun disconnectedIdleCollapsesRedundantMachineEchoesWithoutHidingSafetyBlockers() {
        val collapsed = ExtractionStatusPresentation.signals(
            normal.copy(
                coffeeDisconnectedIdle = true,
                startBlocked = true,
                preparationNeeded = true,
                preparation = BrewPreparation.State.IDLE,
                alarmBits = null,
                alarmAt = null,
                machineFresh = false,
            ),
        )
        assertEquals(listOf(ExtractionStatusPresentation.Kind.MACHINE_DATA), collapsed.map { it.kind })
        assertEquals(ExtractionStatusPresentation.Badge.WARNING, ExtractionStatusPresentation.badgeFor(collapsed))

        val withSafety = ExtractionStatusPresentation.signals(
            normal.copy(
                coffeeDisconnectedIdle = true,
                startBlocked = true,
                preparationNeeded = true,
                preparation = BrewPreparation.State.UNKNOWN,
                alarmBits = 1,
                alarmAt = null,
                machineFresh = false,
                machineSafety = true,
                writePending = true,
                writeUnknown = true,
            ),
        )
        assertEquals(
            setOf(
                ExtractionStatusPresentation.Kind.PREPARATION,
                ExtractionStatusPresentation.Kind.ALARM,
                ExtractionStatusPresentation.Kind.MACHINE_SAFETY,
                ExtractionStatusPresentation.Kind.WRITE,
                ExtractionStatusPresentation.Kind.MACHINE_DATA,
            ),
            withSafety.map { it.kind }.toSet(),
        )
        assertEquals(ExtractionStatusPresentation.Badge.CRITICAL, ExtractionStatusPresentation.badgeFor(withSafety))
    }

    @Test fun preflightAbortEdgeTriggersOncePerTransitionAndNeverReplaysAfterResetOrPoll() {
        val reasons = listOf(
            StopReason.START_CONDITIONS_CHANGED,
            StopReason.TARE_UNCONFIRMED,
            StopReason.SCALE_UNAVAILABLE,
        )
        for (reason in reasons) {
            val transitions = ExtractionStatusPresentation.Transitions()
            // Initial IDLE observation (e.g. entering page or recreating view) never replays an old abort.
            assertNull(transitions.observe(ExtractionState.IDLE, emptyList(), reason.name).preflightAbortReason)

            // Entering STARTING does not trigger abort feedback.
            assertNull(transitions.observe(ExtractionState.STARTING, emptyList(), null).preflightAbortReason)

            // Falling back STARTING -> IDLE with preflight abort reason triggers exactly once.
            assertEquals(reason, transitions.observe(ExtractionState.IDLE, emptyList(), reason.name).preflightAbortReason)

            // Repeated render() polling ticks while IDLE never repeat the prompt.
            repeat(15) {
                assertNull(transitions.observe(ExtractionState.IDLE, emptyList(), reason.name).preflightAbortReason)
            }

            // Leaving the page (reset) while STARTING and returning when IDLE never replays an old abort.
            assertNull(transitions.observe(ExtractionState.STARTING, emptyList(), null).preflightAbortReason)
            transitions.reset()
            assertNull(transitions.observe(ExtractionState.IDLE, emptyList(), reason.name).preflightAbortReason)
        }

        // Manual cancel, null reason, or normal RUNNING -> ENDED -> IDLE transitions never trigger preflight abort.
        val transitions = ExtractionStatusPresentation.Transitions()
        assertNull(transitions.observe(ExtractionState.STARTING, emptyList(), null).preflightAbortReason)
        assertNull(transitions.observe(ExtractionState.IDLE, emptyList(), StopReason.MANUAL.name).preflightAbortReason)
        assertNull(transitions.observe(ExtractionState.STARTING, emptyList(), null).preflightAbortReason)
        assertNull(transitions.observe(ExtractionState.IDLE, emptyList(), null).preflightAbortReason)
        assertNull(transitions.observe(ExtractionState.STARTING, emptyList(), null).preflightAbortReason)
        assertNull(transitions.observe(ExtractionState.RUNNING, emptyList(), null).preflightAbortReason)
        assertNull(transitions.observe(ExtractionState.IDLE, emptyList(), StopReason.SCALE_UNAVAILABLE.name).preflightAbortReason)

        assertEquals(R.string.service_event_conditions_changed, ExtractionStopReasonPresentation.preflightAbortMessageRes(StopReason.START_CONDITIONS_CHANGED))
        assertEquals(R.string.service_event_tare_unconfirmed, ExtractionStopReasonPresentation.preflightAbortMessageRes(StopReason.TARE_UNCONFIRMED))
        assertEquals(R.string.extraction_stop_scale, ExtractionStopReasonPresentation.preflightAbortMessageRes(StopReason.SCALE_UNAVAILABLE))
    }
}
