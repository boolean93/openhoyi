package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class AutomaticSettingsRefreshTest {
    @Test fun passiveGraceThenBoundedAutomaticRetryAfterCooldown() {
        val gate=AutomaticSettingsRefresh()
        val current=Any()
        assertFalse(gate.claim(current,1,5,180_006,true))
        assertFalse(gate.claim(current,1,5,180_355,true))
        assertTrue(gate.claim(current,1,5,180_356,true))
        // No rapid retry inside the 30s automatic cooldown window.
        for(i in 1..12) {
            assertFalse(gate.claim(current,1,5,185_000L+i*1000,false))
            assertFalse(gate.claim(current,1,5,185_500L+i*1000,true))
        }
        assertFalse(gate.claim(current,1,5,210_355,true))
        // After the 30s cooldown, stale readback retries automatically rather than sticking forever.
        assertTrue(gate.claim(current,1,5,210_356,true))
        assertFalse(gate.claim(current,1,5,210_357,true))
    }
    @Test fun explicitRefreshUsesShortCooldownWithoutBypassingSafety() {
        val gate = AutomaticSettingsRefresh()
        val device = Any()
        assertFalse(gate.claim(device, 1, 5, 0, true))
        assertTrue(gate.claim(device, 1, 5, 350, true))
        assertFalse(gate.claim(device, 1, 5, 2_349, true, explicit = true))
        assertFalse(gate.claim(device, 1, 5, 2_350, false, explicit = true))
        assertTrue(gate.claim(device, 1, 5, 2_350, true, explicit = true))
        assertFalse(gate.claim(device, 1, 5, 2_351, true, explicit = true))
        assertFalse(gate.claim(device, 1, 5, 32_349, true))
        assertTrue(gate.claim(device, 1, 5, 32_350, true))
    }
    @Test fun proactiveRefreshRunsOncePerObservationAndResetsOnNewObservation() {
        val gate = AutomaticSettingsRefresh()
        val device = Any()
        assertFalse(gate.claimProactive(device, 1, 5, 150_000, false))
        assertTrue(gate.claimProactive(device, 1, 5, 150_000, true))
        assertFalse(gate.claimProactive(device, 1, 5, 155_000, true))
        assertTrue(gate.claimProactive(device, 1, 6, 300_000, true))
    }
    @Test fun observationAdvanceInsideCooldownDoesNotLoopAutomaticOrProactiveRefresh() {
        val gate = AutomaticSettingsRefresh()
        val device = Any()
        // Stale schedule triggers 0x01; 0x83 advances main observation from 5 -> 6 before 0x83 0x40/0x80 arrive.
        assertFalse(gate.claim(device, 1, 5, 180_000, true))
        assertTrue(gate.claim(device, 1, 5, 180_350, true))
        assertFalse(gate.claim(device, 1, 6, 180_450, true))
        assertFalse(gate.claim(device, 1, 6, 180_800, true))
        assertFalse(gate.claimProactive(device, 1, 6, 180_800, true))
        assertFalse(gate.claim(device, 1, 6, 210_349, true))
        // After 30s generation cooldown, a fresh grace period can proceed if still stale.
        assertFalse(gate.claim(device, 1, 6, 210_350, true))
        assertTrue(gate.claim(device, 1, 6, 210_700, true))
        // Explicit user refresh still uses the 2s cooldown.
        assertFalse(gate.claim(device, 1, 7, 212_699, true, explicit = true))
        assertTrue(gate.claim(device, 1, 7, 212_700, true, explicit = true))
    }
    @Test fun changedObservationOrConnectionStartsNewGraceButUnsafeIntervalCannotCount() {
        val gate=AutomaticSettingsRefresh()
        val current=Any()
        assertFalse(gate.claim(current,1,5,181_000,true))
        assertFalse(gate.claim(current,1,5,181_349,false))
        assertFalse(gate.claim(current,1,5,181_350,true))
        assertTrue(gate.claim(current,1,5,181_700,true))
        assertFalse(gate.claim(current,1,6,183_000,false))
        assertFalse(gate.claim(current,1,6,363_006,true))
        assertTrue(gate.claim(current,1,6,363_356,true))
        val replacement=Any()
        assertFalse(gate.claim(replacement,2,6,500_000,true))
        assertTrue(gate.claim(replacement,2,6,500_350,true))
    }
    @Test fun lateOrdinaryReportUpdatesOnlyTheSameSourceNotice() {
        val source = Any()
        val replacement = Any()
        val notice = AutomaticSettingsSyncNotice(source, 4, 1000, 7000)
        val waiting = AutomaticSettingsSyncNotice.Status.WAITING_FOR_NEW_REPORT
        assertEquals(waiting, notice.status(source, source, 4, 1001, true, 4000))
        assertEquals(waiting, notice.status(source, source, 5, 999, true, 4000))
        assertEquals(waiting, notice.status(source, replacement, 5, 3500, true, 4000))
        assertEquals(waiting, notice.status(source, source, 5, 3500, false, 4000))
        assertEquals(AutomaticSettingsSyncNotice.Status.OBSERVED,
            notice.status(source, source, 5, 4001, true, 4001))
        assertNull(notice.status(replacement, replacement, 5, 4001, true, 4001))
        assertNull(notice.status(source, source, 5, 4001, true, 7000))
    }
}
