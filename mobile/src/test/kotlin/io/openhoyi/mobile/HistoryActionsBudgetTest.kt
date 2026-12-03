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
    @Test fun phoneUsesSingleRowWhenCompactActionsFit() {
        val layout = computeHistoryActionLayout(
            naturalWidths = listOf(220, 230, 170, 170),
            buttonHeight = 144,
            availableWidth = 984,
            horizontalGap = 18,
            verticalGap = 0,
            allowTwoColumnGrid = true,
        )
        assertEquals(HistoryActionLayoutMode.SINGLE_ROW, layout.mode)
        assertEquals(844, layout.totalWidth)
        assertEquals(144, layout.totalHeight)
        assertEquals(listOf(0, 238, 486, 674), layout.items.map { it.left })
    }
    @Test fun phoneWrapsIntoTwoColumnGridInsteadOfFullWidthStackWhenSingleRowOverflows() {
        val layout = computeHistoryActionLayout(
            naturalWidths = listOf(280, 300, 210, 210),
            buttonHeight = 144,
            availableWidth = 900,
            horizontalGap = 18,
            verticalGap = 0,
            allowTwoColumnGrid = true,
        )
        assertEquals(HistoryActionLayoutMode.TWO_COLUMN_GRID, layout.mode)
        assertEquals(900, layout.totalWidth)
        assertEquals(288, layout.totalHeight)
        assertEquals(listOf(441, 441, 441, 441), layout.items.map { it.width })
        assertEquals(listOf(0, 459, 0, 459), layout.items.map { it.left })
        assertEquals(listOf(0, 0, 144, 144), layout.items.map { it.top })
    }
    @Test fun phoneThreeActionsKeepConsistentTwoColumnCellWidth() {
        val layout = computeHistoryActionLayout(
            naturalWidths = listOf(320, 320, 240),
            buttonHeight = 144,
            availableWidth = 820,
            horizontalGap = 18,
            verticalGap = 0,
            allowTwoColumnGrid = true,
        )
        assertEquals(HistoryActionLayoutMode.TWO_COLUMN_GRID, layout.mode)
        assertEquals(listOf(401, 401, 401), layout.items.map { it.width })
        assertEquals(listOf(0, 419, 0), layout.items.map { it.left })
        assertEquals(listOf(0, 0, 144), layout.items.map { it.top })
    }
    @Test fun tabletKeepsOriginalVerticalFallbackWithoutGrid() {
        val layout = computeHistoryActionLayout(
            naturalWidths = listOf(280, 300, 210, 210),
            buttonHeight = 168,
            availableWidth = 900,
            horizontalGap = 24,
            verticalGap = 24,
            allowTwoColumnGrid = false,
        )
        assertEquals(HistoryActionLayoutMode.VERTICAL_STACK, layout.mode)
        assertEquals(900, layout.totalWidth)
        assertEquals(168 * 4 + 24 * 3, layout.totalHeight)
        assertEquals(listOf(0, 0, 0, 0), layout.items.map { it.left })
    }
    @Test fun extremeLongPhoneLabelsFallBackToVerticalStackWithoutClipping() {
        val layout = computeHistoryActionLayout(
            naturalWidths = listOf(520, 300, 240, 240),
            buttonHeight = 144,
            availableWidth = 900,
            horizontalGap = 18,
            verticalGap = 0,
            allowTwoColumnGrid = true,
        )
        assertEquals(HistoryActionLayoutMode.VERTICAL_STACK, layout.mode)
        assertEquals(listOf(900, 900, 900, 900), layout.items.map { it.width })
    }
}
