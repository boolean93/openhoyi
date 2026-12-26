package io.openhoyi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrewPreparationAdoptTest {
    @Test
    fun adoptsNewProfileWithSameTargetDuringWritingWaitingAndReady() {
        val prep = BrewPreparation()
        val token = requireNotNull(prep.begin("curve-a", 93))

        // Writing state: same target adopts silently without changing requestId or state.
        assertTrue(prep.adoptProfile("curve-b", 93))
        assertEquals("curve-b", prep.profileId)
        assertEquals(93, prep.targetC)
        assertEquals(token, prep.requestId)
        assertEquals(BrewPreparation.State.WRITING, prep.state)

        // Waiting temp state: same target adopts, different target rejected.
        assertTrue(prep.written(token, OperationResult.Success(), sampleSerial = 10L))
        assertFalse(prep.adoptProfile("curve-c", 88))
        assertEquals("curve-b", prep.profileId)
        assertTrue(prep.adoptProfile("curve-c", 93))
        assertEquals("curve-c", prep.profileId)
        assertEquals(BrewPreparation.State.WAITING_TEMP, prep.state)

        // Ready state: adopting another same-target recipe matches PreheatGate immediately.
        assertTrue(prep.observe(sampleSerial = 11L, correctedHundredthsC = 9300))
        assertEquals(BrewPreparation.State.READY, prep.state)
        assertTrue(prep.matches("curve-c", 93))
        assertTrue(prep.adoptProfile("curve-d", 93))
        assertTrue(prep.matches("curve-d", 93))
        assertFalse(prep.matches("curve-c", 93))
    }

    @Test
    fun rejectsAdoptWhenIdleCancellingUnknownOrBlank() {
        val prep = BrewPreparation()
        assertFalse(prep.adoptProfile("curve-a", 93))

        val token = requireNotNull(prep.begin("curve-a", 93))
        assertFalse(prep.adoptProfile("   ", 93))
        assertTrue(prep.written(token, OperationResult.Success(), sampleSerial = 1L))

        val cancelToken = requireNotNull(prep.beginCancel())
        assertEquals(BrewPreparation.State.CANCELLING, prep.state)
        assertFalse(prep.adoptProfile("curve-b", 93))

        assertTrue(prep.cancelled(cancelToken, OperationResult.Unknown("timeout")))
        assertEquals(BrewPreparation.State.UNKNOWN, prep.state)
        assertFalse(prep.adoptProfile("curve-b", 93))
    }
}
