package io.openhoyi.mobile

import android.graphics.Typeface
import android.os.Build
import io.openhoyi.protocol.Settings

/**
 * Final Plan A specification for the MainActivity primary brand navigation item (task-nav:BREW)
 * and the Home machine-hero mode badge (product/home/studio-badge).
 */
internal object NavHomeWordmark {
    const val CONTENT_DESCRIPTION = "OpenHOYI"
    const val RAIL_TOP_LINE = "Open"
    const val RAIL_BOTTOM_LINE = "HOYI"
    const val RAIL_TEXT = "$RAIL_TOP_LINE\n$RAIL_BOTTOM_LINE"
    const val BOTTOM_TEXT = "HOYI"

    const val SELECTED_OPEN_ALPHA = 168
    const val UNSELECTED_OPEN_ALPHA = 184
    const val RAIL_LINE_SPACING_MULTIPLIER = 0.88f

    const val BOTTOM_STUDIO_SIZE_SP = 11f
    const val BOTTOM_STUDIO_WEIGHT = 800
    const val BOTTOM_STUDIO_LINE_SP = 16
    const val BOTTOM_CLASSIC_SIZE_SP = 14f
    const val BOTTOM_CLASSIC_WEIGHT = 700
    const val BOTTOM_CLASSIC_LINE_SP = 22
    const val BOTTOM_LETTER_SPACING_EM = -0.02f

    private const val RUN_MODE_STUDIO_BIT = 0x04

    data class RailSpec(
        val openSizeSp: Float,
        val openWeight: Int,
        val openLetterSpacingEm: Float,
        val hoyiSizeSp: Float,
        val hoyiWeight: Int,
        val hoyiLetterSpacingEm: Float,
    )

    val standardRailSpec = RailSpec(
        openSizeSp = 8.5f,
        openWeight = 600,
        openLetterSpacingEm = 0.01f,
        hoyiSizeSp = 12.0f,
        hoyiWeight = 800,
        hoyiLetterSpacingEm = -0.03f,
    )

    val compactRailSpec = RailSpec(
        openSizeSp = 8.0f,
        openWeight = 600,
        openLetterSpacingEm = 0.01f,
        hoyiSizeSp = 11.5f,
        hoyiWeight = 800,
        hoyiLetterSpacingEm = -0.03f,
    )

    fun railSpec(compactStudioRail: Boolean): RailSpec =
        if (compactStudioRail) compactRailSpec else standardRailSpec

    fun displayText(mode: TaskNavigationMode): String =
        if (mode == TaskNavigationMode.RAIL) RAIL_TEXT else BOTTOM_TEXT

    fun bottomSizeSp(studio: Boolean): Float =
        if (studio) BOTTOM_STUDIO_SIZE_SP else BOTTOM_CLASSIC_SIZE_SP

    fun bottomWeight(studio: Boolean): Int =
        if (studio) BOTTOM_STUDIO_WEIGHT else BOTTOM_CLASSIC_WEIGHT

    fun bottomLineHeightSp(studio: Boolean): Int =
        if (studio) BOTTOM_STUDIO_LINE_SP else BOTTOM_CLASSIC_LINE_SP

    fun openLineColor(baseTint: Int, active: Boolean): Int {
        val alpha = if (active) SELECTED_OPEN_ALPHA else UNSELECTED_OPEN_ALPHA
        return (baseTint and 0x00FFFFFF) or (alpha shl 24)
    }

    /**
     * Resolves whether the coffee machine is in Studio mode (flags bit 0x04 set) vs Café mode (bit 0x04 clear).
     * When disconnected without known settings, defaults to Studio mode.
     */
    fun isStudioRunMode(settings: Settings?): Boolean =
        settings == null || (settings.flags and RUN_MODE_STUDIO_BIT) != 0

    /**
     * Formats the Home machine-hero mode badge:
     * - Rail navigation (tablet landscape / phone short landscape) deduplicates the "OpenHOYI" prefix
     *   because the first rail pill already displays "Open\nHOYI".
     * - Bottom navigation (phone portrait / narrow window) keeps "OpenHOYI  [Studio]" / "OpenHOYI  [Café]"
     *   because the bottom tab abbreviates to "HOYI".
     */
    fun homeBadgeText(studioRunMode: Boolean, railNavigation: Boolean): String {
        val modeBracket = if (studioRunMode) "[Studio]" else "[Café]"
        return if (railNavigation) modeBracket else "OpenHOYI  $modeBracket"
    }

    /** Honest connection-aware badge: shows `[Offline]` / `[离线]` when disconnected instead of fake `[Studio]`. */
    fun homeBadgeText(
        online: Boolean,
        studioRunMode: Boolean,
        railNavigation: Boolean,
        offlineLabel: String,
    ): String {
        if (!online) {
            return if (railNavigation) "[$offlineLabel]" else "OpenHOYI  [$offlineLabel]"
        }
        return homeBadgeText(studioRunMode, railNavigation)
    }

    /**
     * Pure-Latin sans-serif typeface for the English brand wordmark ("Open" / "HOYI").
     * Avoids passing unsupported weights (600/800) to TaskTypography.face.
     */
    fun latinWordmarkTypeface(weight: Int): Typeface {
        if (Build.VERSION.SDK_INT >= 28) {
            return Typeface.create(Typeface.SANS_SERIF, weight, false)
        }
        return when {
            weight >= 800 -> Typeface.create("sans-serif-black", Typeface.NORMAL)
            weight >= 700 -> Typeface.create("sans-serif", Typeface.BOLD)
            weight >= 600 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.SANS_SERIF
        }
    }
}
