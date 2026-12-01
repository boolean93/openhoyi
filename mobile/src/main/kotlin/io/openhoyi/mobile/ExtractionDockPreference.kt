package io.openhoyi.mobile

import android.content.Context

/** Controls only whether the local between-shot recipe dock is shown. */
internal class ExtractionDockPreference(context: Context) {
    private val preferences = context.getSharedPreferences("extraction_dock", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) {
            preferences.edit().putBoolean("enabled", value).apply()
        }
}
