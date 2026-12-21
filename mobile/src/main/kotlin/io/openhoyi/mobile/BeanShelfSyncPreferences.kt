package io.openhoyi.mobile

import android.content.Context

/**
 * Non-sensitive user preferences for the BeanShelf LAN sync server.
 * Included in AppBackupSpec.APP_PREFERENCES (contains zero tokens or pairing secrets).
 */
internal class BeanShelfSyncPreferences(private val storage: Storage) {
    interface Storage {
        fun readEnabled(): Boolean
        fun writeEnabled(enabled: Boolean): Boolean
        fun readPreferredPort(): Int
        fun writePreferredPort(port: Int): Boolean
    }

    var enabled: Boolean
        get() = storage.readEnabled()
        set(value) {
            storage.writeEnabled(value)
        }

    var preferredPort: Int
        get() = storage.readPreferredPort()
        set(value) {
            storage.writePreferredPort(value)
        }

    companion object {
        const val PREFS_NAME = "beanshelf_sync_prefs"
        private const val KEY_ENABLED = "server_enabled"
        private const val KEY_PREFERRED_PORT = "preferred_port"

        fun create(context: Context): BeanShelfSyncPreferences {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return BeanShelfSyncPreferences(
                object : Storage {
                    override fun readEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)
                    override fun writeEnabled(enabled: Boolean): Boolean =
                        prefs.edit().putBoolean(KEY_ENABLED, enabled).commit()
                    override fun readPreferredPort(): Int = prefs.getInt(KEY_PREFERRED_PORT, 0)
                    override fun writePreferredPort(port: Int): Boolean =
                        prefs.edit().putInt(KEY_PREFERRED_PORT, port).commit()
                },
            )
        }
    }
}
