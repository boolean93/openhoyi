package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class AppAppearancePreferenceTest {
    private class Storage(var value: AppAppearance) : AppAppearancePreference.Storage {
        var reject = false
        var writes = 0
        override fun read() = value
        override fun write(previous: AppAppearance, value: AppAppearance): Boolean {
            assertEquals(this.value, previous)
            writes++
            if (reject) return false
            this.value = value
            return true
        }
    }

    @Test fun defaultsAndStableKeys() {
        assertEquals(AppThemePalette.CLASSIC, AppThemePalette.restore(null))
        assertEquals(AppThemePalette.CLASSIC, AppThemePalette.restore("unknown"))
        assertEquals(listOf("classic", "sea-salt", "coffee", "graphite"), AppThemePalette.entries.map { it.key })
        AppThemePalette.entries.forEach { assertEquals(it, AppThemePalette.restore(it.key)) }
        assertEquals(AppInterfaceStyle.STUDIO, AppInterfaceStyle.restore(null))
        assertEquals(AppInterfaceStyle.STUDIO, AppInterfaceStyle.restore("unknown"))
        assertEquals(listOf("studio", "classic"), AppInterfaceStyle.entries.map { it.key })
        AppInterfaceStyle.entries.forEach { assertEquals(it, AppInterfaceStyle.restore(it.key)) }
        assertEquals(AppAppearance(false, AppThemePalette.CLASSIC, AppInterfaceStyle.STUDIO), AppAppearance())
    }

    @Test fun paletteAndDarkAreIndependentAndSurviveNewReader() {
        val storage = Storage(AppAppearance(dark = true))
        val preferences = AppAppearancePreference(storage)
        assertEquals(AppAppearance(dark = true), preferences.current)
        assertEquals(AppAppearancePreference.Selection.APPLIED, preferences.selectPalette(AppThemePalette.COFFEE))
        assertEquals(AppAppearance(true, AppThemePalette.COFFEE), preferences.current)
        assertEquals(AppAppearancePreference.Selection.APPLIED, preferences.selectDark(false))
        assertEquals(AppAppearance(false, AppThemePalette.COFFEE), AppAppearancePreference(storage).current)
        assertEquals(AppAppearancePreference.Selection.UNCHANGED, preferences.selectPalette(AppThemePalette.COFFEE))
        assertEquals(2, storage.writes)
    }

    @Test fun writeFailureKeepsBothAppliedChoices() {
        val initial = AppAppearance(true, AppThemePalette.GRAPHITE)
        val storage = Storage(initial).apply { reject = true }
        val preferences = AppAppearancePreference(storage)
        assertEquals(AppAppearancePreference.Selection.SAVE_FAILED, preferences.selectDark(false))
        assertEquals(AppAppearancePreference.Selection.SAVE_FAILED, preferences.selectPalette(AppThemePalette.SEA_SALT))
        assertEquals(AppAppearancePreference.Selection.SAVE_FAILED, preferences.selectInterfaceStyle(AppInterfaceStyle.CLASSIC))
        assertEquals(initial, preferences.current)
    }

    @Test fun switchingInterfaceStyleKeepsDarkModeIndependent() {
        val storage = Storage(AppAppearance(dark = false))
        val preferences = AppAppearancePreference(storage)
        assertEquals(AppAppearancePreference.Selection.UNCHANGED, preferences.selectInterfaceStyle(AppInterfaceStyle.STUDIO))
        assertEquals(AppAppearancePreference.Selection.APPLIED, preferences.selectInterfaceStyle(AppInterfaceStyle.CLASSIC))
        assertEquals(AppAppearance(false, AppThemePalette.CLASSIC, AppInterfaceStyle.CLASSIC), preferences.current)
        assertEquals(AppAppearancePreference.Selection.APPLIED, preferences.selectInterfaceStyle(AppInterfaceStyle.STUDIO))
        assertEquals(AppAppearance(false, AppThemePalette.CLASSIC, AppInterfaceStyle.STUDIO), preferences.current)
        assertEquals(AppAppearancePreference.Selection.APPLIED, preferences.selectDark(true))
        assertEquals(AppAppearancePreference.Selection.APPLIED, preferences.selectInterfaceStyle(AppInterfaceStyle.CLASSIC))
        assertEquals(AppAppearance(true, AppThemePalette.CLASSIC, AppInterfaceStyle.CLASSIC), preferences.current)
    }

    @Test fun studioCapsuleGeometryComputesConcentricIconAndDeltaCompensation() {
        // r = 20dp => delta = 20 * (1 - PI/4) ~= 4.29dp => 16 + 4 = 20dp
        assertEquals(20, StudioCapsuleGeometry.textPaddingDp(heightDp = 40f, baseMarginDp = 16f))
        // r = 24dp (48dp capsule), 24dp icon => concentric start = 24 - 12 = 12dp; text end = 16 + 5 = 21dp
        assertEquals(12, StudioCapsuleGeometry.iconPaddingDp(heightDp = 48f, iconDp = 24f))
        assertEquals(21, StudioCapsuleGeometry.textPaddingDp(heightDp = 48f, baseMarginDp = 16f))
        // r = 25dp (50dp rail pill), 24dp icon => concentric start = 25 - 12 = 13dp
        assertEquals(13, StudioCapsuleGeometry.iconPaddingDp(heightDp = 50f, iconDp = 24f))
        // r = 18dp (36dp extraction header chip), 18dp icon => concentric start = 18 - 9 = 9dp
        assertEquals(9, StudioCapsuleGeometry.iconPaddingDp(heightDp = 36f, iconDp = 18f))
    }

    @Test fun studioCompactLandscapeExcludesTabletsAndPortraitPhones() {
        // Short phone landscape viewports (360dp, 390dp, 412dp, 520dp) activate compact Studio sizing.
        assertEquals(true, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 360))
        assertEquals(true, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 390))
        assertEquals(true, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 412))
        assertEquals(true, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 520))
        // Tablet landscape (e.g. 600dp, 711dp Xiaomi Pad 5 Pro, 800dp) must never be affected.
        assertEquals(false, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 521))
        assertEquals(false, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 600))
        assertEquals(false, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 711))
        assertEquals(false, StudioViewportPolicy.isCompactLandscape(portrait = false, screenHeightDp = 800))
        // Portrait phones (even short ones) must never use landscape compaction.
        assertEquals(false, StudioViewportPolicy.isCompactLandscape(portrait = true, screenHeightDp = 360))
        assertEquals(false, StudioViewportPolicy.isCompactLandscape(portrait = true, screenHeightDp = 780))
    }
}
