package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhoneExtractionDetailPolicyTest {
    private fun sample(
        elapsedMs: Long,
        pressureTenthsBar: Int = 90,
        waterTenthsMl: Int = 100,
        weightHundredthsGram: Int? = 1000,
        brewing: Boolean? = true,
        statusBits: Int? = null,
    ) = ShotPoint(
        elapsedMs = elapsedMs,
        pressureTenthsBar = pressureTenthsBar,
        machineFlowTenthsMlPerSecond = 20,
        waterTenthsMl = waterTenthsMl,
        temperatureHundredthsC = 9200,
        weightHundredthsGram = weightHundredthsGram,
        brewing = brewing,
        statusBits = statusBits,
    )

    @Test fun gapPolicyIgnoresLeadingAndTrailingLeverTransitionFrames() {
        val points = listOf(
            sample(0L, pressureTenthsBar = 0, weightHundredthsGram = null, brewing = false, statusBits = 0),
            sample(300L, pressureTenthsBar = 20, weightHundredthsGram = null, brewing = true, statusBits = 64),
            sample(1000L, pressureTenthsBar = 85, weightHundredthsGram = 120, brewing = true, statusBits = 64),
            sample(2000L, pressureTenthsBar = 90, weightHundredthsGram = 340, brewing = true, statusBits = 64),
            sample(3000L, pressureTenthsBar = 0, weightHundredthsGram = 360, brewing = false, statusBits = 0),
            sample(3400L, pressureTenthsBar = 0, weightHundredthsGram = null, brewing = false, statusBits = 0),
        )
        assertFalse(ShotSampleGapPolicy.hasGaps(points, livePauseBaseline = true))
        assertFalse(ShotSampleGapPolicy.hasGaps(points, livePauseBaseline = false))
    }

    @Test fun gapPolicyIgnoresConfirmedClosedValvePauseBaselineInLiveMode() {
        val points = listOf(
            sample(0L, pressureTenthsBar = 30, weightHundredthsGram = 0, brewing = true, statusBits = 64),
            sample(1000L, pressureTenthsBar = 0, weightHundredthsGram = 10, brewing = false, statusBits = 0),
            sample(2000L, pressureTenthsBar = 88, weightHundredthsGram = 200, brewing = true, statusBits = 64),
        )
        assertFalse(ShotSampleGapPolicy.hasGaps(points, livePauseBaseline = true))
        assertTrue(ShotSampleGapPolicy.hasGaps(points, livePauseBaseline = false))
    }

    @Test fun gapPolicyDetectsRealTimeStallMidShotWeightDropoutAndMidShotPressureDropout() {
        val timeGap = listOf(
            sample(0L, weightHundredthsGram = 0),
            sample(1000L, weightHundredthsGram = 100),
            sample(3000L, weightHundredthsGram = 300),
            sample(8000L, weightHundredthsGram = 900),
        )
        assertTrue(ShotSampleGapPolicy.hasGaps(timeGap, livePauseBaseline = true))

        val midWeightDropout = listOf(
            sample(0L, weightHundredthsGram = 50),
            sample(1000L, weightHundredthsGram = null),
            sample(2000L, weightHundredthsGram = 250),
        )
        assertTrue(ShotSampleGapPolicy.hasGaps(midWeightDropout, livePauseBaseline = true))

        val midPressureDropout = listOf(
            sample(0L, pressureTenthsBar = 85, brewing = true, statusBits = 64),
            sample(1000L, pressureTenthsBar = 0, brewing = false, statusBits = 64),
            sample(2000L, pressureTenthsBar = 85, brewing = true, statusBits = 64),
        )
        assertTrue(ShotSampleGapPolicy.hasGaps(midPressureDropout, livePauseBaseline = true))
    }

    @Test fun phoneLandscapeBudgetFitsEntireChartAndXAxisInsideShortFirstScreen() {
        // 800x360dp phone landscape: ~312dp usable viewport after status bar, gesture bar, and 2dp shell padding.
        val density = 3f
        fun dp(v: Int) = (v * density).toInt()
        val compact360 = StandaloneHistoryViewportBudget.compute(
            viewportHeightPx = dp(312),
            topChromePx = dp(48),
            footerChromePx = dp(56),
            chartMarginsPx = dp(2),
            chartMinimumPx = dp(188),
            notesHeightPx = dp(120),
            initialNotesCapPx = dp(96),
            phoneLandscape = true,
        )
        assertEquals(dp(262), compact360.chartHeightPx)
        assertEquals(dp(312), compact360.firstScreenChartBottomPx)
        assertTrue(compact360.firstScreenChartBottomPx <= dp(312))
        // Pure plot height inside 262dp chart after 48dp stacked axis/legend band and 28dp compact X-axis: 186dp.
        assertTrue(compact360.chartHeightPx - dp(48) - dp(28) >= dp(112))

        // 844x393dp phone landscape: ~345dp usable viewport.
        val compact393 = StandaloneHistoryViewportBudget.compute(
            viewportHeightPx = dp(345),
            topChromePx = dp(48),
            footerChromePx = dp(56),
            chartMarginsPx = dp(2),
            chartMinimumPx = dp(188),
            notesHeightPx = dp(120),
            initialNotesCapPx = dp(96),
            phoneLandscape = true,
        )
        assertEquals(dp(295), compact393.chartHeightPx)
        assertEquals(dp(345), compact393.firstScreenChartBottomPx)
        assertTrue(compact393.chartHeightPx - dp(48) - dp(28) >= dp(180))
    }

    @Test fun tabletBudgetRetainsExactOriginalFormulaAndMinimumPlotFloor() {
        val density = 2f
        fun dp(v: Int) = (v * density).toInt()
        val tablet = StandaloneHistoryViewportBudget.compute(
            viewportHeightPx = dp(700),
            topChromePx = dp(48),
            footerChromePx = dp(56),
            chartMarginsPx = dp(4),
            chartMinimumPx = dp(240),
            notesHeightPx = dp(180),
            initialNotesCapPx = dp(96),
            phoneLandscape = false,
        )
        // Expected legacy formula: max(240, 700 - (48 + 56) - 4 - min(180, 96)) = 496dp.
        assertEquals(dp(496), tablet.chartHeightPx)
        assertEquals(dp(48 + 4 + 496 + 56 + 180), tablet.contentHeightPx)
        assertEquals(160f, StandaloneHistoryViewportBudget.TABLET_PLOT_MINIMUM_DP, 0f)
    }

    @Test fun phoneStudioPrimaryCapsuleUsesLowGlarePaletteAndClassicKeepsBrandPrimary() {
        val studioDark = phoneHistoryPrimaryCapsulePalette(
            studio = true,
            dark = true,
            photoWallpaper = false,
            stylePrimary = 0xFFFFFFFF.toInt(),
            styleOnPrimary = 0xFF000000.toInt(),
        )
        assertEquals(0xFF172536.toInt(), studioDark.fill)
        assertEquals(0xFF3B6596.toInt(), studioDark.border)
        assertEquals(0xFF8DC3FF.toInt(), studioDark.ink)
        assertNotEquals(0xFFFFFFFF.toInt(), studioDark.fill)
        assertNotEquals(0x33FFFFFF, studioDark.ripple)

        val studioLight = phoneHistoryPrimaryCapsulePalette(
            studio = true,
            dark = false,
            photoWallpaper = false,
            stylePrimary = 0xFF111113.toInt(),
            styleOnPrimary = 0xFFFFFFFF.toInt(),
        )
        assertEquals(0xFFEAF2FC.toInt(), studioLight.fill)
        assertEquals(0xFF8CB6E8.toInt(), studioLight.border)
        assertEquals(0xFF185296.toInt(), studioLight.ink)
        assertNotNull(studioLight.border)

        val classicDark = phoneHistoryPrimaryCapsulePalette(
            studio = false,
            dark = true,
            photoWallpaper = false,
            stylePrimary = 0xFF087A78.toInt(),
            styleOnPrimary = 0xFFFFFFFF.toInt(),
        )
        assertEquals(0xFF087A78.toInt(), classicDark.fill)
        assertNull(classicDark.border)
        assertEquals(0xFFFFFFFF.toInt(), classicDark.ink)
    }

    @Test fun phoneTabletIsolationBoundaryNeverTriggersForTablets() {
        assertTrue(TaskLayoutPolicy.isPhone(360))
        assertTrue(TaskLayoutPolicy.isPhone(393))
        assertTrue(TaskLayoutPolicy.isPhone(412))
        assertTrue(TaskLayoutPolicy.isPhone(599))
        assertFalse(TaskLayoutPolicy.isPhone(600))
        assertFalse(TaskLayoutPolicy.isPhone(800))
        assertFalse(TaskLayoutPolicy.isPhone(1024))
    }

    @Test fun forceDarkDisabledInV29LightAndNightStyles() {
        for (path in listOf("src/main/res/values-v29/styles.xml", "src/main/res/values-night-v29/styles.xml")) {
            val text = File(path).readText()
            assertTrue("$path must disable system force dark", text.contains("android:forceDarkAllowed"))
            assertTrue("$path must set forceDarkAllowed=false", text.contains(">false<"))
        }
    }
}
