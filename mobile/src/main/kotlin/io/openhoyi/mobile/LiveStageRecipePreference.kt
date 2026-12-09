package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences

/**
 * Controls whether the live extraction chart displays the fused stage hairline,
 * bloom/rest bands, target guide lines, idle recipe preview, and recipe detail sheet.
 * Display-only; never changes extraction control, telemetry, or saved history.
 */
internal class LiveStageRecipePreference(context: Context) {
    companion object {
        const val PREFERENCES = FixedChartAxes.PREFERENCES
        const val KEY = "stage_recipe_overlay"
        const val DEFAULT = false
    }

    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = preferences.getBoolean(KEY, DEFAULT)
        set(value) {
            preferences.edit().putBoolean(KEY, value).apply()
        }

    fun observe(onChange: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY) onChange()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
