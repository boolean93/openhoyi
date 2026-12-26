package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class ScheduleTimeWheelTest {
    @Test fun wrapsHoursAndMinutesCircularlyAcrossZeroAndUpperBound() {
        assertEquals(0, TimeWheelMath.wrapValue(0, 0, 23))
        assertEquals(23, TimeWheelMath.wrapValue(-1, 0, 23))
        assertEquals(22, TimeWheelMath.wrapValue(-2, 0, 23))
        assertEquals(0, TimeWheelMath.wrapValue(24, 0, 23))
        assertEquals(5, TimeWheelMath.wrapValue(29, 0, 23))
        assertEquals(59, TimeWheelMath.wrapValue(-1, 0, 59))
        assertEquals(0, TimeWheelMath.wrapValue(60, 0, 59))
        assertEquals(15, TimeWheelMath.wrapValue(75, 0, 59))
    }

    @Test fun snapsScrollOffsetToNearestRowCenter() {
        assertEquals(0, TimeWheelMath.indexForOffset(20f, 100))
        assertEquals(1, TimeWheelMath.indexForOffset(51f, 100))
        assertEquals(-1, TimeWheelMath.indexForOffset(-60f, 100))
        assertEquals(200f, TimeWheelMath.snappedOffsetPx(170f, 100), 0.001f)
        assertEquals(-100f, TimeWheelMath.snappedOffsetPx(-140f, 100), 0.001f)
    }

    @Test fun tapThirdsStepBackwardStayCenteredOrStepForward() {
        assertEquals(-1, TimeWheelMath.stepForTap(10f, 300))
        assertEquals(0, TimeWheelMath.stepForTap(150f, 300))
        assertEquals(1, TimeWheelMath.stepForTap(250f, 300))
        assertEquals(0, TimeWheelMath.stepForTap(10f, 0))
    }

    @Test fun formatsTwoZeroPaddedAsciiDigits() {
        assertEquals("00", TimeWheelMath.formatTwoDigits(0))
        assertEquals("07", TimeWheelMath.formatTwoDigits(7))
        assertEquals("23", TimeWheelMath.formatTwoDigits(23))
        assertEquals("59", TimeWheelMath.formatTwoDigits(59))
    }
}
