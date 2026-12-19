package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MockScaleBatteryQaTest {
    @Test fun parsesMockScaleBatteryExtrasAndRejectsInvalidValues() {
        assertEquals(MockScaleBatteryQa.Preset(connected = true, batteryPercent = null), MockScaleBatteryQa.parseExtra("none"))
        assertEquals(MockScaleBatteryQa.Preset(connected = true, batteryPercent = null), MockScaleBatteryQa.parseExtra(" NULL "))
        assertEquals(MockScaleBatteryQa.Preset(connected = false, batteryPercent = null), MockScaleBatteryQa.parseExtra("disconnected"))
        assertEquals(MockScaleBatteryQa.Preset(connected = false, batteryPercent = null), MockScaleBatteryQa.parseExtra("off"))
        assertEquals(MockScaleBatteryQa.Preset(connected = true, batteryPercent = 0), MockScaleBatteryQa.parseExtra("0"))
        assertEquals(MockScaleBatteryQa.Preset(connected = true, batteryPercent = 15), MockScaleBatteryQa.parseExtra("15"))
        assertEquals(MockScaleBatteryQa.Preset(connected = true, batteryPercent = 82), MockScaleBatteryQa.parseExtra("82"))
        assertEquals(MockScaleBatteryQa.Preset(connected = true, batteryPercent = 100), MockScaleBatteryQa.parseExtra("100"))

        for (invalid in listOf(null, "", "   ", "-1", "101", "255", "abc")) {
            assertNull(invalid, MockScaleBatteryQa.parseExtra(invalid))
        }
    }
}
