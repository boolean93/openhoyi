package io.openhoyi.bluetooth

import io.openhoyi.protocol.LumicurveAdvertisement
import org.junit.Assert.*
import org.junit.Test

class LumicurveScanAndReadTimeoutTest {
    private val mac = "C0:FF:EE:12:34:56"
    private val basicAdv = LumicurveAdvertisement(batteryPercent = 85, macAddress = mac, mode = 0)
    private val pourOverAdv = LumicurveAdvertisement(batteryPercent = 85, macAddress = mac, mode = 2)

    @Test fun lumicurveGateRejectsCacheMissAndExpiredEntriesNeverBlindConnects() {
        val gate = LumicurveAdvertisementGate()
        assertFalse(gate.isModeReady(mac, nowMs = 1_000L))
        assertFalse(gate.mayAutoConnect(mac, nowMs = 1_000L))

        assertTrue(gate.record(mac, basicAdv, nowMs = 1_000L))
        assertTrue(gate.isModeReady(mac, nowMs = 1_000L))
        assertTrue(gate.isModeReady(mac.lowercase(), nowMs = 16_000L)) // exact 15_000ms boundary
        assertFalse(gate.isModeReady(mac, nowMs = 16_001L)) // expired -> false, never true
        assertFalse(gate.isModeReady(mac, nowMs = 999L)) // negative age -> false
    }

    @Test fun lumicurveAutoConnectRequiresTwoConsecutiveBasicFramesSpanning500msWithin1500ms() {
        val gate = LumicurveAdvertisementGate()

        // Single basic frame allows manual connect, NOT auto-connect.
        gate.record(mac, basicAdv, nowMs = 1_000L)
        assertTrue(gate.isModeReady(mac, nowMs = 1_000L))
        assertFalse(gate.mayAutoConnect(mac, nowMs = 1_000L))

        // Second basic frame at +499ms -> span < 500ms -> still blocked.
        gate.record(mac, basicAdv, nowMs = 1_499L)
        assertFalse(gate.mayAutoConnect(mac, nowMs = 1_499L))

        // Third basic frame at +500ms from first -> >=2 frames, span 500ms, fresh -> allowed!
        gate.record(mac, basicAdv, nowMs = 1_500L)
        assertTrue(gate.mayAutoConnect(mac, nowMs = 1_500L))
        assertTrue(gate.mayAutoConnect(mac, nowMs = 3_000L)) // age == 1500ms
        assertFalse(gate.mayAutoConnect(mac, nowMs = 3_001L)) // stale > 1500ms

        // Non-basic frame immediately resets streak and blocks both manual and auto connect.
        assertFalse(gate.record(mac, pourOverAdv, nowMs = 3_100L))
        assertFalse(gate.isModeReady(mac, nowMs = 3_100L))
        assertFalse(gate.mayAutoConnect(mac, nowMs = 3_100L))

        // Recovering requires a fresh >=2 frame / >=500ms basic streak.
        gate.record(mac, basicAdv, nowMs = 4_000L)
        assertFalse(gate.mayAutoConnect(mac, nowMs = 4_000L))
        // Gap > 1500ms resets the streak back to 1 frame.
        gate.record(mac, basicAdv, nowMs = 5_600L)
        assertFalse(gate.mayAutoConnect(mac, nowMs = 5_600L))
        gate.record(mac, basicAdv, nowMs = 6_100L)
        assertTrue(gate.mayAutoConnect(mac, nowMs = 6_100L))

        // Unparseable/null advertisement also resets streak and blocks.
        assertFalse(gate.record(mac, null, nowMs = 6_200L))
        assertFalse(gate.isModeReady(mac, nowMs = 6_200L))
        assertFalse(gate.mayAutoConnect(mac, nowMs = 6_200L))
    }

    @Test fun driverReadTimeoutIsBelowQueueOptionalTimeoutAndWatchdogArmsDisarmsSafely() {
        assertTrue(GATT_READ_TIMEOUT_MS < 2_500L)
        assertTrue(GATT_MTU_TIMEOUT_MS < 2_500L)

        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val cancelled = mutableListOf<Runnable>()
        val watchdog = GattOperationWatchdog(
            schedule = { delay, task -> scheduled += delay to task },
            cancel = { task -> cancelled += task },
        )

        var fired = 0
        watchdog.arm(GATT_READ_TIMEOUT_MS) { fired++ }
        assertEquals(1, scheduled.size)
        assertEquals(GATT_READ_TIMEOUT_MS, scheduled[0].first)

        // Disarming before expiry cancels the task and prevents firing even if invoked late.
        watchdog.disarm()
        assertEquals(1, cancelled.size)
        scheduled[0].second.run()
        assertEquals(0, fired)

        // Re-arming and letting it fire delivers exactly once.
        watchdog.arm(GATT_READ_TIMEOUT_MS) { fired++ }
        scheduled[1].second.run()
        assertEquals(1, fired)
        scheduled[1].second.run()
        assertEquals(1, fired)
    }
}
