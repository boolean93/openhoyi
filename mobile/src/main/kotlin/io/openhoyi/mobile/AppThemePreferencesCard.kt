package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.res.Resources
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView

/** Both settings surfaces use the same storage, appearance controls and preview. */
internal class AppThemePreferencesCard(
    private val activity: ThemedActivity,
    parent: LinearLayout,
    private val visual: SettingsVisualStyle,
    private val inlineSwatches: Boolean = false,
    private val onApplied: () -> Unit,
) {
    private val preferences = (activity.application as MobileApplication).appearancePreferences
    private val style = visual.palette
    private var restoringToggle = false
    internal var writeDark: (Boolean) -> Boolean = { preferences.selectDark(it) != AppAppearancePreference.Selection.SAVE_FAILED }
    internal var writePalette: (AppThemePalette) -> AppAppearancePreference.Selection = preferences::selectPalette
    internal var writeInterfaceStyle: (AppInterfaceStyle) -> AppAppearancePreference.Selection = preferences::selectInterfaceStyle
    internal var dialog: AlertDialog? = null
        private set
    val themeCheckBox = HoyiSwitch(activity).apply {
        text = activity.getString(R.string.app_settings_dark)
        isChecked = preferences.current.dark
        tag = "product/settings/app/theme/toggle"
        visual.switch(this, 52)
    }
    val themeError = errorLabel("product/settings/app/theme/error")

    init {
        val styleChoices = style.row().apply {
            tag = "settings/appearance/interface-styles"
            val pad = style.dp(3)
            setPadding(pad, pad, pad, pad)
            background = style.shape(style.surface, outline = !style.studio, radius = 12)
        }
        AppInterfaceStyle.entries.forEachIndexed { index, choice ->
            val selected = preferences.current.interfaceStyle == choice
            styleChoices.addView(settingsPreviewButton(activity, style, activity.getString(choice.label), selected).apply {
                minimumWidth = style.dp(68)
                minWidth = minimumWidth
                tag = "settings/appearance/style/${choice.key}"
                if (selected) {
                    background = style.shape(style.accent, radius = 10)
                    setTextColor(style.onAccent)
                }
                setOnClickListener {
                    when (runCatching { writeInterfaceStyle(choice) }.getOrDefault(AppAppearancePreference.Selection.SAVE_FAILED)) {
                        AppAppearancePreference.Selection.UNCHANGED -> Unit
                        AppAppearancePreference.Selection.APPLIED -> { themeError.visibility = View.GONE; onApplied() }
                        AppAppearancePreference.Selection.SAVE_FAILED -> showError(themeError, R.string.app_settings_theme_failed)
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index < AppInterfaceStyle.entries.lastIndex) marginEnd = style.dp(4)
            })
        }
        val isMonochrome = preferences.current.interfaceStyle == AppInterfaceStyle.STUDIO
        fun buildPaletteSwatches(): SettingsPreviewOptions {
            val choices = SettingsPreviewOptions(activity, AppThemePalette.entries.size, style).apply {
                tag = "settings/appearance/palette-swatches"
            }
            for (palette in AppThemePalette.entries) {
                val selected = preferences.current.palette == palette
                val name = activity.getString(palette.label)
                choices.addView(settingsPreviewButton(activity, style, name, selected).apply {
                    minimumHeight = style.dp(48)
                    minHeight = minimumHeight
                    tag = if (selected) "product/settings/app/palette/current" else "settings/appearance/palette/${palette.key}"
                    if (selected) contentDescription = activity.getString(R.string.theme_palette_current, name)
                    setCompoundDrawablesRelative(GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(AppPalette(activity, palette).accent)
                        val side = style.dp(16)
                        setBounds(0, 0, side, side)
                    }, null, null, null)
                    compoundDrawablePadding = style.dp(6)
                    setOnClickListener { applyPaletteImmediately(palette) }
                })
            }
            return choices
        }
        if (inlineSwatches) {
            val stylePanel = SettingsAppearanceSurface(activity, style,
                activity.getString(R.string.settings_interface_style_title), styleChoices, minWideDp = 460,
                maxContentDp = 220).apply {
                tag = "settings/appearance/style-surface"
                minimumHeight = 0
            }
            style.add(parent, stylePanel)

            val modes = style.row().apply {
                tag = "settings/appearance/modes"
                val pad = style.dp(3)
                setPadding(pad, pad, pad, pad)
                background = style.shape(style.surface, outline = !style.studio, radius = 10)
            }
            for ((dark, name) in listOf(false to R.string.theme_palette_light_preview, true to R.string.theme_palette_dark_preview)) {
                val selected = preferences.current.dark == dark
                modes.addView(settingsPreviewButton(activity, style, activity.getString(name), selected).apply {
                    minimumWidth = style.dp(64)
                    minWidth = minimumWidth
                    tag = "settings/appearance/mode/" + if (dark) "dark" else "light"
                    if (selected) {
                        background = style.shape(style.accent, radius = 8)
                        setTextColor(style.onAccent)
                    }
                    setOnClickListener {
                        // Own no second preference: invoke the exact narrow switch validation/save path.
                        if (themeCheckBox.isChecked != dark) themeCheckBox.isChecked = dark
                    }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (!dark) marginEnd = style.dp(4)
                })
            }
            val modePanel = SettingsAppearanceSurface(activity, style,
                activity.getString(R.string.settings_appearance_mode), modes, minWideDp = 460,
                maxContentDp = 192).apply {
                tag = "settings/appearance/mode-surface"
                // The wrapper must remain measurable to re-enable the mode on resize.
                minimumHeight = 0
            }
            themeCheckBox.visibility = View.GONE // Original validation remains the owner of the mode change.
            style.add(parent, themeCheckBox)
            style.add(parent, modePanel, 8)

            if (isMonochrome) {
                style.add(
                    parent,
                    style.text(
                        activity.getString(R.string.ux_monochrome_palette_hint),
                        TaskProductVisualStyle.auxiliary,
                        "settings/appearance/monochrome-hint",
                        secondary = true,
                    ),
                    8,
                )
            } else {
                style.add(parent, SettingsAppearanceSurface(activity, style,
                    activity.getString(R.string.theme_palette_title), buildPaletteSwatches()), 8)
            }
        } else {
            style.add(parent, visual.pair(style.text(activity.getString(R.string.settings_interface_style_title)),
                styleChoices, "product/settings/app/style/row"))
            style.add(parent, themeCheckBox, 8)
            if (isMonochrome) {
                style.add(
                    parent,
                    style.text(
                        activity.getString(R.string.ux_monochrome_palette_hint),
                        TaskProductVisualStyle.auxiliary,
                        "settings/appearance/monochrome-hint",
                        secondary = true,
                    ),
                    8,
                )
            } else {
                style.add(parent, style.text(activity.getString(R.string.theme_palette_title),
                    TaskProductVisualStyle.body), 8)
                style.add(parent, buildPaletteSwatches(), 6)
            }
        }
        if (!inlineSwatches) style.add(parent, style.text(activity.getString(R.string.app_settings_subtitle),
            TaskProductVisualStyle.auxiliary, secondary = true), 8)
        style.add(parent, themeError, 8)
        themeCheckBox.setOnCheckedChangeListener { button, dark ->
            val previous = preferences.current.dark
            if (restoringToggle || dark == previous) return@setOnCheckedChangeListener
            if (runCatching { writeDark(dark) }.getOrDefault(false)) {
                themeError.visibility = View.GONE
                onApplied()
            } else {
                restoringToggle = true
                button.isChecked = previous
                restoringToggle = false
                showError(themeError, R.string.app_settings_theme_failed)
            }
        }
    }

    private fun errorLabel(id: String): TextView = style.text("", TaskProductVisualStyle.auxiliary, id).apply {
        setTextColor(activity.getColor(R.color.mobile_danger))
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun showError(view: TextView, message: Int) {
        view.setText(message)
        view.visibility = View.VISIBLE
        view.post { view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), false) }
    }

    private fun applyPaletteImmediately(palette: AppThemePalette) {
        when (runCatching { writePalette(palette) }.getOrDefault(AppAppearancePreference.Selection.SAVE_FAILED)) {
            AppAppearancePreference.Selection.UNCHANGED -> themeError.visibility = View.GONE
            AppAppearancePreference.Selection.APPLIED -> {
                themeError.visibility = View.GONE
                onApplied()
            }
            AppAppearancePreference.Selection.SAVE_FAILED -> showError(themeError, R.string.theme_palette_save_failed)
        }
    }

    fun close() { dialog?.dismiss(); dialog = null }
}
