package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLayoutPolicyTest {
    @Test
    fun userTabletLandscapeUsesRailAndTwoPanes() {
        val decision = TaskLayoutPolicy.decide(windowWidthDp = 1138, availableHeightDp = 711)

        assertEquals(TaskNavigationMode.RAIL, decision.navigation)
        assertTrue(decision.twoPaneAllowed)
        assertFalse(decision.toolsInTopBar)
    }

    @Test
    fun userTabletPortraitUsesBottomAndNotTwoPanes() {
        val decision = TaskLayoutPolicy.decide(windowWidthDp = 711, availableHeightDp = 1138, portrait = true)

        assertEquals(TaskNavigationMode.BOTTOM, decision.navigation)
        assertFalse(decision.twoPaneAllowed)
    }

    @Test
    fun navigationChangesAt600NotAtOrientation() {
        val narrow = TaskLayoutPolicy.decide(windowWidthDp = 599, availableHeightDp = 800)
        val threshold = TaskLayoutPolicy.decide(windowWidthDp = 600, availableHeightDp = 800)

        assertEquals(TaskNavigationMode.BOTTOM, narrow.navigation)
        assertTrue(narrow.toolsInTopBar)
        assertEquals(TaskNavigationMode.RAIL, threshold.navigation)
    }

    @Test
    fun expandedWidthStillNeedsMeasuredContentSpace() {
        assertFalse(TaskLayoutPolicy.decide(839, 700).twoPaneAllowed)
        assertTrue(TaskLayoutPolicy.decide(840, 700).twoPaneAllowed)
        assertFalse(TaskLayoutPolicy.decide(900, 700, primaryMinimumWidthDp = 500, secondaryMinimumWidthDp = 400).twoPaneAllowed)
    }

    @Test
    fun keyboardHeightMovesToolsInsteadOfClippingThem() {
        val keyboard = TaskLayoutPolicy.decide(windowWidthDp = 1138, availableHeightDp = 320)
        val enoughHeight = TaskLayoutPolicy.decide(windowWidthDp = 1138, availableHeightDp = 360)

        assertEquals(TaskNavigationMode.RAIL, keyboard.navigation)
        assertTrue(keyboard.toolsInTopBar)
        assertFalse(keyboard.twoPaneAllowed)
        assertFalse(enoughHeight.toolsInTopBar)
    }

    @Test
    fun measuredAxesLeave320DpOrUseFocusedMode() {
        assertEquals(TaskChartAxisMode.ALL_SCALES, TaskLayoutPolicy.chartAxes(528, 208))
        assertEquals(TaskChartAxisMode.FOCUSED_SCALE, TaskLayoutPolicy.chartAxes(527, 208))
        assertEquals(TaskChartAxisMode.FOCUSED_SCALE, TaskLayoutPolicy.chartAxes(240, 208))
    }

    @Test
    fun portraitStaysBottomWhenKeyboardReducesHeight() {
        val keyboard=TaskLayoutPolicy.decide(711,240,portrait=true)
        assertEquals(TaskNavigationMode.BOTTOM,keyboard.navigation)
        assertFalse(keyboard.twoPaneAllowed)
        assertFalse(TaskLayoutPolicy.decide(1000,600,portrait=true).twoPaneAllowed)
        assertEquals(TaskNavigationMode.BOTTOM,TaskLayoutPolicy.decide(599,320).navigation)
    }

    @Test
    fun compactHomeUsesOnlyShortLandscapeWindows() {
        assertTrue(TaskLayoutPolicy.compactHome(284, portrait = false))
        assertTrue(TaskLayoutPolicy.compactHome(420, portrait = false))
        assertTrue(TaskLayoutPolicy.compactHome(480, portrait = false))
        assertTrue(TaskLayoutPolicy.compactHome(520, portrait = false))
        assertFalse(TaskLayoutPolicy.compactHome(521, portrait = false))
        assertFalse(TaskLayoutPolicy.compactHome(600, portrait = false))
        assertFalse(TaskLayoutPolicy.compactHome(240, portrait = true))
        assertFalse(TaskLayoutPolicy.compactHome(1138, portrait = true))
    }

    @Test
    fun compactLandscapeExtractionAppliesOnlyToShortLandscapeWindows() {
        assertTrue(TaskLayoutPolicy.compactLandscapeExtraction(320, portrait = false))
        assertTrue(TaskLayoutPolicy.compactLandscapeExtraction(360, portrait = false))
        assertTrue(TaskLayoutPolicy.compactLandscapeExtraction(412, portrait = false))
        assertTrue(TaskLayoutPolicy.compactLandscapeExtraction(500, portrait = false))
        assertFalse(TaskLayoutPolicy.compactLandscapeExtraction(501, portrait = false))
        assertFalse(TaskLayoutPolicy.compactLandscapeExtraction(711, portrait = false))
        assertFalse(TaskLayoutPolicy.compactLandscapeExtraction(360, portrait = true))
        assertFalse(TaskLayoutPolicy.compactLandscapeExtraction(800, portrait = true))
    }

    @Test
    fun phoneOnlyCurveAndHistoryDetailRulesLeaveTabletsUnchanged() {
        assertTrue(TaskLayoutPolicy.isPhone(360))
        assertTrue(TaskLayoutPolicy.isPhone(412))
        assertFalse(TaskLayoutPolicy.isPhone(0))
        assertFalse(TaskLayoutPolicy.isPhone(600))
        assertFalse(TaskLayoutPolicy.isPhone(800))

        // Tablet landscape keeps existing split/fixed layout; phone landscape switches to continuous scroll and inline back.
        assertFalse(TaskLayoutPolicy.continuousCurveDetail(portrait = false, smallestScreenWidthDp = 800))
        assertFalse(TaskLayoutPolicy.continuousCurveDetail(portrait = false, smallestScreenWidthDp = 600))
        assertTrue(TaskLayoutPolicy.continuousCurveDetail(portrait = true, smallestScreenWidthDp = 800))
        assertTrue(TaskLayoutPolicy.continuousCurveDetail(portrait = false, smallestScreenWidthDp = 392))
        assertTrue(TaskLayoutPolicy.continuousCurveDetail(portrait = true, smallestScreenWidthDp = 392))

        assertFalse(TaskLayoutPolicy.inlineHistoryDetailBack(portrait = false, smallestScreenWidthDp = 800))
        assertTrue(TaskLayoutPolicy.inlineHistoryDetailBack(portrait = true, smallestScreenWidthDp = 800))
        assertTrue(TaskLayoutPolicy.inlineHistoryDetailBack(portrait = false, smallestScreenWidthDp = 392))
        assertTrue(TaskLayoutPolicy.inlineHistoryDetailBack(portrait = true, smallestScreenWidthDp = 392))
    }

    @Test
    fun phoneLandscapePolicyStrictlyExcludesTabletsAndPortraitPhones() {
        // Real phone landscape windows (360dp, 390dp, 414dp, 520dp).
        assertTrue(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 360, availableHeightDp = 336))
        assertTrue(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 414, availableHeightDp = 382))
        assertTrue(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 412, availableHeightDp = 520))
        // Portrait phones are never phone-landscape.
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = true, smallestScreenWidthDp = 360, availableHeightDp = 360))
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = true, smallestScreenWidthDp = 414, availableHeightDp = 896))
        // Tablets (including Xiaomi Pad 5 Pro 711dp and 600dp tablets, even in short split-screen) are never affected.
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 600, availableHeightDp = 360))
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 711, availableHeightDp = 711))
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 711, availableHeightDp = 300))
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 800, availableHeightDp = 480))
        // Non-positive or tall heights are excluded.
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 414, availableHeightDp = 0))
        assertFalse(TaskLayoutPolicy.isPhoneLandscape(portrait = false, smallestScreenWidthDp = 414, availableHeightDp = 521))
    }

    @Test
    fun phoneLandscapeRailNavGapFitsSixItemsAndCompactStatusOn400DpPhones() {
        // 400dp phone landscape with 27dp status bar => 373dp rail height, 73dp compact card => 300dp nav budget.
        assertEquals(1, TaskLayoutPolicy.phoneLandscapeRailNavGapDp(availableRailHeightDp = 373, statusHeightDp = 73, visibleItemCount = 6))
        // 360dp tight phone => 336dp rail height, 73dp compact card => 0dp gap so nav scrolls cleanly.
        assertEquals(0, TaskLayoutPolicy.phoneLandscapeRailNavGapDp(availableRailHeightDp = 336, statusHeightDp = 73, visibleItemCount = 6))
        // Fewer visible tabs recover comfortable gutters up to 8dp max.
        assertEquals(8, TaskLayoutPolicy.phoneLandscapeRailNavGapDp(availableRailHeightDp = 373, statusHeightDp = 73, visibleItemCount = 5))
        assertEquals(0, TaskLayoutPolicy.phoneLandscapeRailNavGapDp(availableRailHeightDp = 373, statusHeightDp = 73, visibleItemCount = 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeDimensionsAreNotValidLayoutEvidence() {
        TaskLayoutPolicy.decide(-1, 600)
    }
}
