package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingResultCurveRouteTest {
    @Test
    fun scheduleAndConsumeOnceWhenReady() {
        val route = PendingResultCurveRoute()

        assertTrue(route.schedule("factory-v3-001", slot = 7))
        assertNull(route.takeReady(canDispatch = false))

        assertEquals(
            PendingResultCurveRoute.Request("factory-v3-001", 7),
            route.takeReady(canDispatch = true),
        )
        assertNull(route.takeReady(canDispatch = true))
    }

    @Test
    fun blankProfileIsIgnoredAndDoesNotOverwriteExistingPendingRequest() {
        val route = PendingResultCurveRoute()

        assertFalse(route.schedule("", slot = 7))
        assertFalse(route.schedule("   ", slot = 7))
        assertTrue(route.schedule("factory-v3-002", slot = 7))
        assertFalse(route.schedule("  ", slot = 7))

        assertEquals(
            PendingResultCurveRoute.Request("factory-v3-002", 7),
            route.takeReady(canDispatch = true),
        )
    }

    @Test
    fun newerScheduleSupersedesOlderAndClearPreventsStaleReplay() {
        val route = PendingResultCurveRoute()

        assertTrue(route.schedule("factory-v3-001", slot = 7))
        assertTrue(route.schedule("factory-v3-002", slot = 7))
        route.clear()

        assertNull(route.takeReady(canDispatch = true))
    }
}
