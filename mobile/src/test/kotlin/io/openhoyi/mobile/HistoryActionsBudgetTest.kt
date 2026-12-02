package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class HistoryActionsBudgetTest {
    @Test fun compactInlineRowSumsEachActionNaturalWidthAndGaps() {
        val measuredLabels = listOf(226, 252, 180, 180)
        val required = historyActionsNaturalWidth(measuredLabels, 18)
        assertEquals(892, required)
        assertFalse(required <= 891)
        assertTrue(required <= 892)
        assertTrue(required <= 1384)
    }
    @Test fun longNarrowLabelsKeepVerticalFallbackAndRtlDoesNotChangeBudget() {
        val longLabels = listOf(420, 260, 640)
        assertTrue(historyActionsNaturalWidth(longLabels, 20) > 400)
        assertEquals(historyActionsNaturalWidth(longLabels, 20), historyActionsNaturalWidth(longLabels.reversed(), 20))
    }
    @Test fun singleOrAbsentActionsHaveNoPhantomGap() {
        assertEquals(0, historyActionsNaturalWidth(emptyList(), 20))
        assertEquals(180, historyActionsNaturalWidth(listOf(180), 20))
    }
}
