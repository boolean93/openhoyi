package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavHomeWordmarkTest {
    private fun settingsWithFlags(flags: Int) = Settings(
        firmwareMajor = 1,
        firmwareMinor = 1,
        firmwarePatch = 4,
        flags = flags,
        brewTemperatureC = 93,
        brewCompensationTenthsC = 0,
        steamTemperatureC = 125,
        standbyMinutes = 15,
        standbyTemperatureC = 70,
        cupCount = 0,
        filterFlags = 0,
        raw = ByteFrame(byteArrayOf()),
    )

    @Test
    fun railAndBottomDisplayTextMatchPlanASpec() {
        assertEquals("Open\nHOYI", NavHomeWordmark.displayText(TaskNavigationMode.RAIL))
        assertEquals("HOYI", NavHomeWordmark.displayText(TaskNavigationMode.BOTTOM))
        assertEquals("OpenHOYI", NavHomeWordmark.CONTENT_DESCRIPTION)
    }

    @Test
    fun railTypographySpecsKeepZeroBloatDimensions() {
        val standard = NavHomeWordmark.railSpec(compactStudioRail = false)
        assertEquals(9f, standard.openSizeSp, 0.001f)
        assertEquals(600, standard.openWeight)
        assertEquals(0.01f, standard.openLetterSpacingEm, 0.001f)
        assertEquals(13.5f, standard.hoyiSizeSp, 0.001f)
        assertEquals(800, standard.hoyiWeight)
        assertEquals(-0.02f, standard.hoyiLetterSpacingEm, 0.001f)

        val compact = NavHomeWordmark.railSpec(compactStudioRail = true)
        assertEquals(8.5f, compact.openSizeSp, 0.001f)
        assertEquals(600, compact.openWeight)
        assertEquals(0.01f, compact.openLetterSpacingEm, 0.001f)
        assertEquals(12.5f, compact.hoyiSizeSp, 0.001f)
        assertEquals(800, compact.hoyiWeight)
        assertEquals(-0.02f, compact.hoyiLetterSpacingEm, 0.001f)

        // Bottom bar tokens align cleanly with adjacent Studio (11sp/16sp) and Classic (14sp/22sp) tabs.
        assertEquals(11f, NavHomeWordmark.bottomSizeSp(studio = true), 0.001f)
        assertEquals(800, NavHomeWordmark.bottomWeight(studio = true))
        assertEquals(16, NavHomeWordmark.bottomLineHeightSp(studio = true))
        assertEquals(14f, NavHomeWordmark.bottomSizeSp(studio = false), 0.001f)
        assertEquals(700, NavHomeWordmark.bottomWeight(studio = false))
        assertEquals(22, NavHomeWordmark.bottomLineHeightSp(studio = false))
    }

    @Test
    fun openLineAlphaHierarchyMatchesSelectedAndUnselectedSpec() {
        // Selected dark capsule on Studio light: white ink -> alpha 168 (~66%)
        assertEquals(0xA8FFFFFF.toInt(), NavHomeWordmark.openLineColor(0xFFFFFFFF.toInt(), active = true))
        // Selected white capsule on Studio dark: black ink -> alpha 168 (~66%)
        assertEquals(0xA8000000.toInt(), NavHomeWordmark.openLineColor(0xFF000000.toInt(), active = true))
        // Unselected Studio light muted #66666B -> alpha 184 (~72%)
        assertEquals(0xB866666B.toInt(), NavHomeWordmark.openLineColor(0xFF66666B.toInt(), active = false))
        // Unselected Studio dark muted #9A9AA0 -> alpha 184 (~72%)
        assertEquals(0xB89A9AA0.toInt(), NavHomeWordmark.openLineColor(0xFF9A9AA0.toInt(), active = false))
    }

    @Test
    fun runModeResolvesBit0x04AndDefaultsToStudioWhenDisconnected() {
        assertTrue(NavHomeWordmark.isStudioRunMode(null))
        val studioSettings = settingsWithFlags(0x04)
        val cafeSettings = settingsWithFlags(0x00)
        assertTrue(MachineSettingChange.RunMode(studio = true).matches(studioSettings))
        assertTrue(MachineSettingChange.RunMode(studio = false).matches(cafeSettings))
        assertTrue(NavHomeWordmark.isStudioRunMode(studioSettings))
        assertFalse(NavHomeWordmark.isStudioRunMode(cafeSettings))
        // Other flag bits set while bit 0x04 is clear must still resolve to Café mode.
        assertFalse(NavHomeWordmark.isStudioRunMode(settingsWithFlags(0xFB)))
        // Bit 0x04 set alongside other flags resolves to Studio mode.
        assertTrue(NavHomeWordmark.isStudioRunMode(settingsWithFlags(0xFF)))
    }

    @Test
    fun homeBadgeDeduplicatesInRailModeAndKeepsPrefixInBottomMode() {
        assertEquals("[Studio]", NavHomeWordmark.homeBadgeText(studioRunMode = true, railNavigation = true))
        assertEquals("[Café]", NavHomeWordmark.homeBadgeText(studioRunMode = false, railNavigation = true))
        assertEquals("OpenHOYI  [Studio]", NavHomeWordmark.homeBadgeText(studioRunMode = true, railNavigation = false))
        assertEquals("OpenHOYI  [Café]", NavHomeWordmark.homeBadgeText(studioRunMode = false, railNavigation = false))
    }

    @Test
    fun railWidthBudgetNeverExceedsTwoCjkCharsAtStandardOrLargeScale() {
        // Conservative upper bound for "HOYI" advance in Roboto/Noto/Inter ExtraBold with -0.02em letterSpacing:
        // H(0.73) + O(0.75) + Y(0.65) + I(0.30) - 4*0.02 = 2.35em.
        val conservativeHoyiEm = 2.35f
        val cjkTwoCharsEm = 2.00f
        val standardSpec = NavHomeWordmark.railSpec(compactStudioRail = false)
        val compactSpec = NavHomeWordmark.railSpec(compactStudioRail = true)

        // Studio tablet standard rail extra width = 14 (iconPad) + 22 (icon) + 8 (gap) + 20 (textPad) + 16 (railPad) = 80dp.
        val studioExtraDp = StudioCapsuleGeometry.iconPaddingDp(50f, 22f) + 22 + 8 +
            StudioCapsuleGeometry.textPaddingDp(50f, 15f) + 16
        assertEquals(80, studioExtraDp)
        for (scale in listOf(0.9f, 1.0f, 1.1f)) {
            val hoyiDp = conservativeHoyiEm * standardSpec.hoyiSizeSp * scale
            val cjkDp = cjkTwoCharsEm * 16f * scale
            assertTrue("HOYI ($hoyiDp dp) must not exceed two CJK chars ($cjkDp dp) at scale=$scale", hoyiDp <= cjkDp)
        }

        // Studio phone compact rail extra width = 15 + 18 + 6 + 15 + 12 = 66dp -> total <= 104dp baseline at all scales.
        val compactExtraDp = StudioCapsuleGeometry.iconPaddingDp(48f, 18f) + 18 + 6 +
            StudioCapsuleGeometry.textPaddingDp(48f, 10f) + 12
        assertEquals(66, compactExtraDp)
        for (scale in listOf(0.9f, 1.0f, 1.1f)) {
            val totalCompactDp = kotlin.math.ceil(conservativeHoyiEm * compactSpec.hoyiSizeSp * scale + compactExtraDp).toInt()
            assertTrue("Compact rail width ($totalCompactDp dp) must stay <= 104dp at scale=$scale", totalCompactDp <= 104)
        }

        // Classic rail extra width = 24 + 8 + 16 = 48dp -> total <= 104dp baseline at all scales.
        for (scale in listOf(0.9f, 1.0f, 1.1f)) {
            val totalClassicDp = kotlin.math.ceil(conservativeHoyiEm * standardSpec.hoyiSizeSp * scale + 48f).toInt()
            assertTrue("Classic rail width ($totalClassicDp dp) must stay <= 104dp at scale=$scale", totalClassicDp <= 104)
        }
    }
}
