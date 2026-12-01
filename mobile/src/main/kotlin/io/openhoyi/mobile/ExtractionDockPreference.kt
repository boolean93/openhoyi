package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences

/** Controls only whether the local between-shot recipe dock is shown. */
internal class ExtractionDockPreference(context: Context) {
    private companion object { const val ENABLED = "enabled" }

    private val preferences = context.getSharedPreferences("extraction_dock", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = preferences.getBoolean(ENABLED, true)
        set(value) {
            preferences.edit().putBoolean(ENABLED, value).apply()
        }

    fun observe(onChange: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == ENABLED) onChange()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
