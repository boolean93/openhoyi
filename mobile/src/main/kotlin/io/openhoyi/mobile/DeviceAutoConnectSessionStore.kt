package io.openhoyi.mobile

import android.content.SharedPreferences
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceUseSession

/**
 * Isolated persistence for runtime auto-connect session heartbeats and manual-disconnect cooldowns.
 *
 * Kept separate from `"devices"` so 15-second foreground heartbeats and pause-expiry writes never
 * rewrite device-binding preferences or wake `"devices"` preference listeners.
 */
internal object DeviceAutoConnectSessionStore {
    const val PREFERENCES = "device_use_session"

    const val KEY_USE_SESSION_ID = "useSessionId"
    const val KEY_USE_ELAPSED = "useElapsed"
    const val KEY_USE_WALL = "useWall"
    const val KEY_USE_BOOT = "useBoot"
    const val KEY_COFFEE_AUTO_SUPPRESSED = "coffeeAutoSuppressed"
    const val KEY_SCALE_AUTO_SUPPRESSED = "scaleAutoSuppressed"
    const val KEY_COFFEE_AUTO_PAUSED_AT = "coffeeAutoPausedAtElapsed"
    const val KEY_SCALE_AUTO_PAUSED_AT = "scaleAutoPausedAtElapsed"

    val ALL_KEYS: Set<String> = setOf(
        KEY_USE_SESSION_ID,
        KEY_USE_ELAPSED,
        KEY_USE_WALL,
        KEY_USE_BOOT,
        KEY_COFFEE_AUTO_SUPPRESSED,
        KEY_SCALE_AUTO_SUPPRESSED,
        KEY_COFFEE_AUTO_PAUSED_AT,
        KEY_SCALE_AUTO_PAUSED_AT,
    )

    interface KeyValueStore {
        fun contains(key: String): Boolean
        fun getLong(key: String, default: Long): Long
        fun getInt(key: String, default: Int): Int
        fun getBoolean(key: String, default: Boolean): Boolean
        fun edit(block: Editor.() -> Unit): Boolean

        interface Editor {
            fun putLong(key: String, value: Long)
            fun putInt(key: String, value: Int)
            fun putBoolean(key: String, value: Boolean)
            fun remove(key: String)
        }
    }

    fun wrap(prefs: SharedPreferences): KeyValueStore = object : KeyValueStore {
        override fun contains(key: String): Boolean = prefs.contains(key)
        override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)
        override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
        override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
        override fun edit(block: KeyValueStore.Editor.() -> Unit): Boolean {
            val editor = prefs.edit()
            block(object : KeyValueStore.Editor {
                override fun putLong(key: String, value: Long) { editor.putLong(key, value) }
                override fun putInt(key: String, value: Int) { editor.putInt(key, value) }
                override fun putBoolean(key: String, value: Boolean) { editor.putBoolean(key, value) }
                override fun remove(key: String) { editor.remove(key) }
            })
            return editor.commit()
        }
    }

    fun suppressedKey(role: DeviceRole): String =
        if (role == DeviceRole.COFFEE) KEY_COFFEE_AUTO_SUPPRESSED else KEY_SCALE_AUTO_SUPPRESSED

    fun pausedAtKey(role: DeviceRole): String =
        if (role == DeviceRole.COFFEE) KEY_COFFEE_AUTO_PAUSED_AT else KEY_SCALE_AUTO_PAUSED_AT

    fun loadOrMigrate(sessionPrefs: SharedPreferences, legacyDevicesPrefs: SharedPreferences): DeviceUseSession.Saved? =
        loadOrMigrate(wrap(sessionPrefs), wrap(legacyDevicesPrefs))

    fun loadOrMigrate(sessionStore: KeyValueStore, legacyDevicesStore: KeyValueStore): DeviceUseSession.Saved? {
        val hasSessionData = ALL_KEYS.any(sessionStore::contains)
        val hasLegacyData = ALL_KEYS.any(legacyDevicesStore::contains)
        if (!hasSessionData && hasLegacyData) {
            val migrated = sessionStore.edit {
                if (legacyDevicesStore.contains(KEY_USE_SESSION_ID)) {
                    putLong(KEY_USE_SESSION_ID, legacyDevicesStore.getLong(KEY_USE_SESSION_ID, 0L))
                }
                if (legacyDevicesStore.contains(KEY_USE_ELAPSED)) {
                    putLong(KEY_USE_ELAPSED, legacyDevicesStore.getLong(KEY_USE_ELAPSED, 0L))
                }
                if (legacyDevicesStore.contains(KEY_USE_WALL)) {
                    putLong(KEY_USE_WALL, legacyDevicesStore.getLong(KEY_USE_WALL, 0L))
                }
                if (legacyDevicesStore.contains(KEY_USE_BOOT)) {
                    putInt(KEY_USE_BOOT, legacyDevicesStore.getInt(KEY_USE_BOOT, -2))
                }
                if (legacyDevicesStore.contains(KEY_COFFEE_AUTO_SUPPRESSED)) {
                    putBoolean(KEY_COFFEE_AUTO_SUPPRESSED, legacyDevicesStore.getBoolean(KEY_COFFEE_AUTO_SUPPRESSED, false))
                }
                if (legacyDevicesStore.contains(KEY_SCALE_AUTO_SUPPRESSED)) {
                    putBoolean(KEY_SCALE_AUTO_SUPPRESSED, legacyDevicesStore.getBoolean(KEY_SCALE_AUTO_SUPPRESSED, false))
                }
                if (legacyDevicesStore.contains(KEY_COFFEE_AUTO_PAUSED_AT)) {
                    putLong(KEY_COFFEE_AUTO_PAUSED_AT, legacyDevicesStore.getLong(KEY_COFFEE_AUTO_PAUSED_AT, 0L))
                }
                if (legacyDevicesStore.contains(KEY_SCALE_AUTO_PAUSED_AT)) {
                    putLong(KEY_SCALE_AUTO_PAUSED_AT, legacyDevicesStore.getLong(KEY_SCALE_AUTO_PAUSED_AT, 0L))
                }
            }
            if (migrated) {
                legacyDevicesStore.edit { ALL_KEYS.forEach(::remove) }
            } else {
                // Keep in-memory state intact if the new store failed to commit.
                return readSaved(legacyDevicesStore)
            }
        } else if (hasSessionData && hasLegacyData) {
            legacyDevicesStore.edit { ALL_KEYS.forEach(::remove) }
        }
        return readSaved(sessionStore)
    }

    fun readSaved(store: KeyValueStore): DeviceUseSession.Saved? {
        if (!store.contains(KEY_USE_SESSION_ID)) return null
        return DeviceUseSession.Saved(
            id = store.getLong(KEY_USE_SESSION_ID, 0L),
            stamp = DeviceUseSession.Stamp(
                elapsed = store.getLong(KEY_USE_ELAPSED, 0L),
                wall = store.getLong(KEY_USE_WALL, 0L),
                boot = store.getInt(KEY_USE_BOOT, -2),
            ),
            coffeePaused = store.getBoolean(KEY_COFFEE_AUTO_SUPPRESSED, false),
            scalePaused = store.getBoolean(KEY_SCALE_AUTO_SUPPRESSED, false),
            coffeePausedAtElapsed = if (store.contains(KEY_COFFEE_AUTO_PAUSED_AT)) {
                store.getLong(KEY_COFFEE_AUTO_PAUSED_AT, 0L)
            } else null,
            scalePausedAtElapsed = if (store.contains(KEY_SCALE_AUTO_PAUSED_AT)) {
                store.getLong(KEY_SCALE_AUTO_PAUSED_AT, 0L)
            } else null,
        )
    }

    fun persistSaved(prefs: SharedPreferences, saved: DeviceUseSession.Saved): Boolean =
        persistSaved(wrap(prefs), saved)

    fun persistSaved(store: KeyValueStore, saved: DeviceUseSession.Saved): Boolean = store.edit {
        putLong(KEY_USE_SESSION_ID, saved.id)
        putLong(KEY_USE_ELAPSED, saved.stamp.elapsed)
        putLong(KEY_USE_WALL, saved.stamp.wall)
        putInt(KEY_USE_BOOT, saved.stamp.boot)
        putBoolean(KEY_COFFEE_AUTO_SUPPRESSED, saved.coffeePaused)
        putBoolean(KEY_SCALE_AUTO_SUPPRESSED, saved.scalePaused)
        val coffeePausedAt = saved.coffeePausedAtElapsed
        if (coffeePausedAt != null) putLong(KEY_COFFEE_AUTO_PAUSED_AT, coffeePausedAt)
        else remove(KEY_COFFEE_AUTO_PAUSED_AT)
        val scalePausedAt = saved.scalePausedAtElapsed
        if (scalePausedAt != null) putLong(KEY_SCALE_AUTO_PAUSED_AT, scalePausedAt)
        else remove(KEY_SCALE_AUTO_PAUSED_AT)
    }

    fun persistPause(prefs: SharedPreferences, role: DeviceRole, paused: Boolean, pausedAtElapsed: Long): Boolean =
        persistPause(wrap(prefs), role, paused, pausedAtElapsed)

    fun persistPause(store: KeyValueStore, role: DeviceRole, paused: Boolean, pausedAtElapsed: Long): Boolean = store.edit {
        putBoolean(suppressedKey(role), paused)
        if (paused) putLong(pausedAtKey(role), pausedAtElapsed)
        else remove(pausedAtKey(role))
    }

    fun isSuppressed(prefs: SharedPreferences, role: DeviceRole): Boolean =
        prefs.getBoolean(suppressedKey(role), false)
}
