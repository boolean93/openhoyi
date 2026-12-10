package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences

internal enum class AppBackupInterval(val key: String, val millis: Long) {
    DAILY("daily", 24L * 60 * 60 * 1000),
    EVERY_3_DAYS("every_3_days", 3L * 24 * 60 * 60 * 1000),
    WEEKLY("weekly", 7L * 24 * 60 * 60 * 1000);

    companion object {
        fun fromKey(key: String?): AppBackupInterval =
            entries.firstOrNull { it.key == key } ?: DAILY
    }
}

internal enum class AppBackupOutcome(val key: String) {
    NONE("none"),
    SUCCESS("success"),
    FAILED("failed"),
    PERMISSION_LOST("permission_lost");

    companion object {
        fun fromKey(key: String?): AppBackupOutcome =
            entries.firstOrNull { it.key == key } ?: NONE
    }
}

internal data class AppBackupSettings(
    val autoEnabled: Boolean = false,
    val treeUri: String? = null,
    val folderLabel: String? = null,
    val interval: AppBackupInterval = AppBackupInterval.DAILY,
    val lastAutoBackupAtMs: Long? = null,
    val lastAutoOutcome: AppBackupOutcome = AppBackupOutcome.NONE,
    val lastAutoError: String? = null,
    val lastManualBackupAtMs: Long? = null,
) {
    val latestSuccessfulBackupAtMs: Long?
        get() = listOfNotNull(
            lastManualBackupAtMs,
            lastAutoBackupAtMs?.takeIf { lastAutoOutcome == AppBackupOutcome.SUCCESS || lastAutoBackupAtMs > 0L },
        ).maxOrNull()
}

internal data class AutoBackupFileEntry(
    val documentId: String,
    val name: String,
    val lastModifiedMs: Long,
)

internal object AppBackupSchedulePolicy {
    fun isAutoBackupDue(settings: AppBackupSettings, nowMs: Long): Boolean {
        if (!settings.autoEnabled) return false
        if (settings.treeUri.isNullOrBlank()) return false
        if (settings.lastAutoOutcome == AppBackupOutcome.PERMISSION_LOST) return false
        val last = settings.lastAutoBackupAtMs ?: return true
        if (last > nowMs) return false
        return nowMs - last >= settings.interval.millis
    }

    fun filesToPrune(
        entries: List<AutoBackupFileEntry>,
        keepCount: Int = AppBackupSpec.AUTO_BACKUP_RETENTION,
    ): List<AutoBackupFileEntry> {
        if (keepCount < 0) return emptyList()
        val managed = entries.filter { AppBackupSpec.isAutoBackupFileName(it.name) }
        if (managed.size <= keepCount) return emptyList()
        val sortedNewestFirst = managed.sortedWith(
            compareByDescending<AutoBackupFileEntry> { it.name }
                .thenByDescending { it.lastModifiedMs }
                .thenByDescending { it.documentId },
        )
        return sortedNewestFirst.drop(keepCount)
    }
}

internal interface AppBackupSettingsStore {
    fun read(): AppBackupSettings
    fun write(settings: AppBackupSettings): Boolean
}

internal class SharedPreferenceAppBackupSettingsStore(
    private val prefs: SharedPreferences,
) : AppBackupSettingsStore {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    )

    override fun read(): AppBackupSettings = AppBackupSettings(
        autoEnabled = prefs.getBoolean(KEY_AUTO_ENABLED, false),
        treeUri = prefs.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() },
        folderLabel = prefs.getString(KEY_FOLDER_LABEL, null)?.takeIf { it.isNotBlank() },
        interval = AppBackupInterval.fromKey(prefs.getString(KEY_INTERVAL, null)),
        lastAutoBackupAtMs = prefs.getLong(KEY_LAST_AUTO_AT, -1L).takeIf { it > 0L },
        lastAutoOutcome = AppBackupOutcome.fromKey(prefs.getString(KEY_LAST_AUTO_OUTCOME, null)),
        lastAutoError = prefs.getString(KEY_LAST_AUTO_ERROR, null)?.takeIf { it.isNotBlank() },
        lastManualBackupAtMs = prefs.getLong(KEY_LAST_MANUAL_AT, -1L).takeIf { it > 0L },
    )

    override fun write(settings: AppBackupSettings): Boolean {
        val editor = prefs.edit()
            .putBoolean(KEY_AUTO_ENABLED, settings.autoEnabled)
            .putString(KEY_INTERVAL, settings.interval.key)
            .putString(KEY_LAST_AUTO_OUTCOME, settings.lastAutoOutcome.key)
        if (settings.treeUri != null) editor.putString(KEY_TREE_URI, settings.treeUri) else editor.remove(KEY_TREE_URI)
        if (settings.folderLabel != null) editor.putString(KEY_FOLDER_LABEL, settings.folderLabel) else editor.remove(KEY_FOLDER_LABEL)
        if (settings.lastAutoBackupAtMs != null) editor.putLong(KEY_LAST_AUTO_AT, settings.lastAutoBackupAtMs) else editor.remove(KEY_LAST_AUTO_AT)
        if (settings.lastAutoError != null) editor.putString(KEY_LAST_AUTO_ERROR, settings.lastAutoError) else editor.remove(KEY_LAST_AUTO_ERROR)
        if (settings.lastManualBackupAtMs != null) editor.putLong(KEY_LAST_MANUAL_AT, settings.lastManualBackupAtMs) else editor.remove(KEY_LAST_MANUAL_AT)
        return editor.commit()
    }

    companion object {
        const val PREFERENCES_NAME = "app_backup"
        private const val KEY_AUTO_ENABLED = "auto_enabled"
        private const val KEY_TREE_URI = "tree_uri"
        private const val KEY_FOLDER_LABEL = "folder_label"
        private const val KEY_INTERVAL = "interval"
        private const val KEY_LAST_AUTO_AT = "last_auto_at_ms"
        private const val KEY_LAST_AUTO_OUTCOME = "last_auto_outcome"
        private const val KEY_LAST_AUTO_ERROR = "last_auto_error"
        private const val KEY_LAST_MANUAL_AT = "last_manual_at_ms"
    }
}
