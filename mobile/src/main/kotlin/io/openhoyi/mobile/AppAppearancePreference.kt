package io.openhoyi.mobile

/** Keep the original dark flag independent of palette and interface style, including on downgrade. */
internal enum class AppInterfaceStyle(val key: String, @androidx.annotation.StringRes val label: Int) {
    STUDIO("studio", R.string.ux_interface_style_monochrome),
    CLASSIC("classic", R.string.ux_interface_style_classic);

    companion object {
        fun restore(key: String?) = entries.firstOrNull { it.key == key } ?: STUDIO
    }
}

internal data class AppAppearance(
    val dark: Boolean = false,
    val palette: AppThemePalette = AppThemePalette.CLASSIC,
    val interfaceStyle: AppInterfaceStyle = AppInterfaceStyle.STUDIO,
) {
    fun resolvedNativeOverlay(): Int =
        if (interfaceStyle == AppInterfaceStyle.STUDIO) R.style.MobilePaletteMonochrome
        else palette.nativeOverlay
}

internal class AppAppearancePreference(private val storage: Storage) {
    interface Storage {
        fun read(): AppAppearance
        /** Writes the changed fields together; false leaves the old selection visible. */
        fun write(previous: AppAppearance, value: AppAppearance): Boolean
    }

    enum class Selection { UNCHANGED, APPLIED, SAVE_FAILED }

    @get:Synchronized
    val current get() = storage.read()

    fun selectDark(dark: Boolean) = select { it.copy(dark = dark) }
    fun selectPalette(palette: AppThemePalette) = select { it.copy(palette = palette) }
    fun selectInterfaceStyle(style: AppInterfaceStyle) = select { it.copy(interfaceStyle = style) }

    @Synchronized private fun select(change: (AppAppearance) -> AppAppearance): Selection {
        val previous = current
        val next = change(previous)
        return when {
            previous == next -> Selection.UNCHANGED
            runCatching { storage.write(previous, next) }.getOrDefault(false) -> Selection.APPLIED
            else -> Selection.SAVE_FAILED
        }
    }
}
