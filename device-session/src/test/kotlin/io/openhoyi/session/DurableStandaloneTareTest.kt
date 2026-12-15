package io.openhoyi.session

import org.junit.Assert.*
import org.junit.Test

class DurableStandaloneTareTest {
    private class Store(var pending:Boolean=false):StandaloneTare.Storage {
        var readFail=false;var failArm=false;var failClear=false;var writes=0
        override fun read():Boolean { if(readFail)error("read");return pending }
        override fun write(pending:Boolean):Boolean { writes++;if(if(pending)failArm else failClear)return false;this.pending=pending;return true }
    }
    private var now=10000L
    private fun tracker(s:Store)=StandaloneTare(s) { now }
    @Test fun persistedPendingRestoresUnknown() { val s=Store(true);assertEquals(StandaloneTare.State.UNKNOWN,tracker(s).state) }
    @Test fun unreadableRecordRestoresUnknown() { val s=Store();s.readFail=true;assertTrue(tracker(s).unresolved) }
    @Test fun beforeWriteHasDurableRecord() { val s=Store();val t=tracker(s);assertNotNull(t.begin());assertTrue(s.pending);assertEquals(StandaloneTare.State.UNKNOWN,tracker(s).state) }
    @Test fun failedArmPreventsToken() { val s=Store();s.failArm=true;val t=tracker(s);assertNull(t.begin());assertTrue(t.unresolved) }
    @Test fun waitingZeroSurvivesRestart() { val s=Store();val t=tracker(s);t.written(t.begin()!!,OperationResult.Success(),3);assertTrue(s.pending);assertTrue(tracker(s).unresolved) }
    @Test fun newZeroClearsBeforeConfirmation() { val s=Store();val t=tracker(s);t.written(t.begin()!!,OperationResult.Success(),3);t.sample(4,0);assertFalse(s.pending);assertFalse(tracker(s).unresolved);assertEquals(StandaloneTare.State.CONFIRMED,t.state) }
    @Test fun clearFailureKeepsUnknown() { val s=Store();val t=tracker(s);t.written(t.begin()!!,OperationResult.Success(),3);s.failClear=true;t.sample(4,0);assertEquals(StandaloneTare.State.UNKNOWN,t.state);assertTrue(s.pending);assertTrue(tracker(s).unresolved) }
    @Test fun clearFailureDoesNotSilentlyRetryOnAnotherZero() { val s=Store();val t=tracker(s);t.written(t.begin()!!,OperationResult.Success(),3);s.failClear=true;t.sample(4,0);val count=s.writes;s.failClear=false;t.sample(5,0);assertEquals(count,s.writes);assertTrue(s.pending) }
    @Test fun knownUnsentFirstAttemptClears() { val s=Store();val t=tracker(s);t.written(t.begin()!!,OperationResult.Failed("unsent"),3);assertFalse(s.pending);assertFalse(t.unresolved) }
    @Test fun knownUnsentClearFailureRemainsUnknown() { val s=Store();val t=tracker(s);val id=t.begin()!!;s.failClear=true;t.written(id,OperationResult.Failed("unsent"),3);assertTrue(t.unresolved);assertTrue(s.pending) }
    @Test fun unknownRetryKnownFailureKeepsRecord() { val s=Store(true);val t=tracker(s);t.written(t.begin()!!,OperationResult.Failed("unsent"),3);assertTrue(t.unresolved);assertTrue(s.pending) }
    @Test fun explicitRetryNewZeroCanRecover() { val s=Store(true);val t=tracker(s);t.written(t.begin()!!,OperationResult.Success(),3);t.sample(4,0);assertFalse(s.pending);assertFalse(t.unresolved) }
    @Test fun timeoutAndLateZeroKeepRecord() { val s=Store();val t=tracker(s);t.written(t.begin()!!,OperationResult.Success(),3);now+=5000;t.sample(4,0);assertTrue(s.pending);assertTrue(t.unresolved) }
    @Test fun disconnectedAndLateSuccessKeepRecord() { val s=Store();val t=tracker(s);val id=t.begin()!!;t.disconnected();assertFalse(t.written(id,OperationResult.Success(),3));assertTrue(s.pending);assertTrue(t.unresolved) }
    @Test fun bestEffortTimeoutAndDisconnectSettleToIdleWithoutArmingStorage() {
        val s=Store();val t=tracker(s)
        val id=requireNotNull(t.begin(bestEffort=true))
        assertFalse(s.pending);assertEquals(0,s.writes);assertTrue(t.unresolved)
        assertNull(t.begin()) // Single-flight exclusion remains active while writing.
        assertTrue(t.written(id,OperationResult.Success(),3))
        assertEquals(StandaloneTare.State.WAITING_ZERO,t.state);assertTrue(t.unresolved)
        assertNull(t.begin()) // Single-flight exclusion remains active while waiting for zero.
        now+=5000;t.tick()
        assertEquals(StandaloneTare.State.IDLE,t.state);assertFalse(t.unresolved);assertFalse(s.pending);assertEquals(0,s.writes)

        val second=requireNotNull(t.begin(bestEffort=true))
        t.disconnected()
        assertEquals(StandaloneTare.State.IDLE,t.state);assertFalse(t.unresolved);assertFalse(s.pending)
        assertFalse(t.written(second,OperationResult.Success(),4))

        val third=requireNotNull(t.begin(bestEffort=true))
        assertTrue(t.written(third,OperationResult.Unknown("lost"),4))
        assertEquals(StandaloneTare.State.IDLE,t.state);assertFalse(t.unresolved);assertFalse(s.pending)

        val fourth=requireNotNull(t.begin(bestEffort=true))
        assertTrue(t.written(fourth,OperationResult.Failed("unsent"),4))
        assertEquals(StandaloneTare.State.IDLE,t.state);assertFalse(t.unresolved);assertFalse(s.pending)
    }
    @Test fun bestEffortPreservesPriorDurableUnknownUntilConfirmedAndCleared() {
        val s=Store(true);val t=tracker(s)
        assertEquals(StandaloneTare.State.UNKNOWN,t.state)
        val first=requireNotNull(t.begin(bestEffort=true))
        assertTrue(t.written(first,OperationResult.Success(),3))
        now+=5000;t.tick()
        assertEquals(StandaloneTare.State.UNKNOWN,t.state);assertTrue(s.pending)

        val second=requireNotNull(t.begin(bestEffort=true))
        t.disconnected()
        assertEquals(StandaloneTare.State.UNKNOWN,t.state);assertTrue(s.pending)
        assertFalse(t.written(second,OperationResult.Success(),4))

        val third=requireNotNull(t.begin(bestEffort=true))
        assertTrue(t.written(third,OperationResult.Success(),4))
        s.failClear=true;now+=10;t.sample(5,0,now)
        assertEquals(StandaloneTare.State.UNKNOWN,t.state);assertTrue(s.pending)

        s.failClear=false
        val fourth=requireNotNull(t.begin(bestEffort=true))
        assertTrue(t.written(fourth,OperationResult.Success(),5))
        now+=10;t.sample(6,0,now)
        assertEquals(StandaloneTare.State.CONFIRMED,t.state);assertFalse(s.pending);assertFalse(t.unresolved)
    }
}
