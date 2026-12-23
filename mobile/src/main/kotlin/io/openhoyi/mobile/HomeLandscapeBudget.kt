package io.openhoyi.mobile

/** Spend decorative space before shrinking the instrument; overflow remains scrollable. */
internal object HomeLandscapeBudget {
    private const val MAX_COMPACT_STOP_SHRINK_DP = 12

    data class Presets(val minimumHeight: Int, val textSp: Int, val previewHeight: Int)

    // Only enforce the touch floor. Preview and text determine natural card height;
    // reserving a taller minimum leaves unwanted blank space below one-line names.
    fun presets(viewportHeight: Int): Presets {
        val fraction = ((viewportHeight - 360) / 360f).coerceIn(0f, 1f)
        return Presets(48, 14 + (3 * fraction).toInt(),
            24 + (16 * fraction).toInt())
    }
    // Pixel inputs from the actual ScrollView, after shell/insets/stop-button layout.
    fun remainingHeight(viewport: Int, measuredOtherContent: Int): Int =
        (viewport - measuredOtherContent).coerceAtLeast(0)

    /**
     * Extra bottom padding for phone landscape Home shortcuts so taps clear bottom bezels,
     * swipe-up gesture areas, and phone stand hooks without forcing overflow on tight screens.
     */
    fun phoneLandscapeBottomPaddingDp(
        availableHeightDp: Int,
        naturalContentHeightDp: Int,
        systemBottomInsetDp: Int,
        shortcutsVisible: Boolean,
    ): Int {
        if (!shortcutsVisible) return 1
        val desired = (24 - systemBottomInsetDp.coerceAtLeast(0)).coerceIn(8, 24)
        val spare = (availableHeightDp - naturalContentHeightDp).coerceAtLeast(0)
        return if (spare >= desired) desired else maxOf(1, spare)
    }

    /** Comfortable bottom clearance for phone landscape Extraction actions and recipe dock. */
    fun phoneLandscapeExtractionBottomPaddingDp(systemBottomInsetDp: Int): Int =
        (16 - systemBottomInsetDp.coerceAtLeast(0)).coerceIn(4, 16)

    data class Widths(val outer: Int, val cardPadding: Int, val cardGap: Int,
        val imageGap: Int, val image: Int, val stacked: Boolean)

    fun minimumDial(fontScale: Float): Int = (180 * fontScale.coerceAtLeast(1f)).toInt()

    fun widths(contentWidth: Int, fontScale: Float, compact: Boolean = false): Widths {
        val minimumDial = minimumDial(fontScale)
        fun fit(outer: Int, padding: Int, gap: Int, imageGap: Int, minimumImage: Int): Widths {
            val available = (contentWidth - 2 * outer - imageGap).coerceAtLeast(0)
            val boilerMinimum = 2 * (minimumDial + 2 * padding + 4) + gap
            val preferredImage = (available * .39f).toInt()
            val image = minOf(preferredImage, available - boilerMinimum)
            return Widths(outer, padding, gap, imageGap, image.coerceAtLeast(0), image < minimumImage)
        }
        // The page already has an inset. Spend the rest on the illustration and
        // controls before stacking them in short and narrow landscape windows.
        if (compact) return fit(0, 8, 8, 8, minimumImage = 128)
        val roomy = fit(40, 16, 24, 16, minimumImage = 160)
        if (!roomy.stacked && roomy.image == ((contentWidth - 96) * .39f).toInt()) return roomy
        val reduced = fit(8, 8, 12, 12, minimumImage = 160)
        return reduced.copy(image = minOf(reduced.image, ((contentWidth - 96).coerceAtLeast(0) * .39f).toInt()))
    }

    fun dial(cardWidth: Int, machineHeight: Int, supportingHeight: Int, fontScale: Float,
        compactWithStop: Boolean = false): Int {
        val minimum = minimumDial(fontScale)
        val available = machineHeight - supportingHeight
        // On compact Home only, spend a little of the dial face to fit the mode row
        // above the fixed stop. If that still won't fit, keep the regular scroll size.
        val preferred = if (compactWithStop && available in (minimum - MAX_COMPACT_STOP_SHRINK_DP) until minimum) available
            else available.coerceIn(minimum, maxOf(216, minimum))
        return minOf(cardWidth.coerceAtLeast(0), preferred)
    }
}
