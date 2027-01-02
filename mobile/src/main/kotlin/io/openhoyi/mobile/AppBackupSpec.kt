package io.openhoyi.mobile

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class AppBackupKind(val wireValue: String) {
    MANUAL("manual"),
    AUTO("auto");

    companion object {
        fun fromWire(value: String?): AppBackupKind = when (value) {
            AUTO.wireValue -> AUTO
            else -> MANUAL
        }
    }
}

internal data class AppBackupAppInfo(
    val versionName: String,
    val versionCode: Long,
    val buildType: String,
)

internal data class AppBackupSummary(
    val customCurves: Int,
    val curveSequences: Int,
    val beans: Int,
    val shots: Int,
    val shotSamples: Int,
    val hasCustomWallpaper: Boolean,
    val preferenceGroups: Int,
)

internal data class AppBackupManifestEntry(
    val path: String,
    val size: Long,
    val sha256: String,
)

internal data class AppBackupManifest(
    val schemaVersion: Int,
    val createdAtMs: Long,
    val appInfo: AppBackupAppInfo,
    val kind: AppBackupKind,
    val summary: AppBackupSummary,
    val entries: List<AppBackupManifestEntry>,
)

internal object AppBackupSpec {
    const val FORMAT = "openhoyi-app-backup"
    const val SCHEMA_VERSION = 1
    const val MANIFEST_PATH = "manifest.json"
    const val FILES_PREFIX = "files/"
    const val SHOT_SAMPLES_DIR = "shot_samples"
    const val SHOT_SAMPLES_PREFIX = "files/shot_samples/"
    const val BACKGROUNDS_DIR = "page-backgrounds"
    const val BACKGROUNDS_PREFIX = "backgrounds/"
    const val PREFS_PREFIX = "prefs/"
    const val AUTO_BACKUP_PREFIX = "openhoyi-auto-backup-"
    const val MANUAL_BACKUP_PREFIX = "openhoyi-backup-"
    const val BACKUP_EXTENSION = ".zip"
    const val AUTO_BACKUP_RETENTION = 5

    const val MAX_ENTRY_COUNT = 10_000
    const val MAX_ENTRY_BYTES = 32L * 1024 * 1024
    const val MAX_ARCHIVE_UNCOMPRESSED_BYTES = 256L * 1024 * 1024

    val CORE_FILES: List<String> = listOf(
        "custom_curves_v1.json",
        "curve_sequences_v1.json",
        CurveGroupStore.FILE_NAME,
        "curve_usage_v1.tsv",
        "bean_inventory_v1.bin",
        "bean_metadata_v1.json",
        "bean_preparation_v1.json",
        BeanSyncLinkStore.FILE_NAME,
        "brew_journal_v1.json",
        "legacy_history.json",
        "legacy_curves.json",
        AppShotReview.ATTEMPTS_FILE,
    )

    val CORE_PREFERENCES: List<String> = listOf(
        "presets",
        "curves",
        "shot_history",
        "machine_lever_recipes",
    )

    val APP_PREFERENCES: List<String> = listOf(
        SharedAppearanceStorage.PREFERENCES,
        "app_language",
        "app_typography",
        "navigation_visibility",
        "page_background",
        ShortcutStartPolicy.PREFERENCES,
        "extraction_dock",
        // Also stores LiveStageRecipePreference.KEY ("stage_recipe_overlay").
        FixedChartAxes.PREFERENCES,
        "chart_series",
        "brew_feedback",
        "scale_tool",
        "shot_print_preferences",
        "shot_share_workbench",
        "curve_share_workbench",
        LabelPrinterPreferences.PREFS_NAME,
        AiReasoningPreference.FILE,
        BeanShelfSyncPreferences.PREFS_NAME,
        TodayMenuPreferences.PREFS_NAME,
        DefaultBeanPreference.PREFS_NAME,
    )

    val ALL_PREFERENCES: List<String> = CORE_PREFERENCES + APP_PREFERENCES

    private val coreFileSet = CORE_FILES.toSet()
    private val preferenceSet = ALL_PREFERENCES.toSet()
    private val rawSampleFileRegex = Regex("samples-[A-Za-z0-9_-]{1,80}\\.tsv")
    private val beverageSampleFileRegex = Regex("beverage-samples-[A-Za-z0-9_-]{1,80}\\.tsv")
    private val compensationSampleFileRegex = Regex("compensation-samples-[A-Za-z0-9_-]{1,80}\\.tsv")
    private val stageMarkerFileRegex = Regex("stage-markers-[A-Za-z0-9_-]{1,80}\\.tsv")
    private val wallpaperFileRegex = Regex("image-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.jpg")
    private val fileNameFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    fun isAllowedShotSampleFileName(name: String): Boolean =
        rawSampleFileRegex.matches(name) ||
            beverageSampleFileRegex.matches(name) ||
            compensationSampleFileRegex.matches(name) ||
            stageMarkerFileRegex.matches(name)

    fun extractWallpaperId(fileName: String): String? =
        wallpaperFileRegex.matchEntire(fileName)?.groupValues?.getOrNull(1)?.takeIf(AppBackground::validId)

    fun wallpaperFileName(id: String): String {
        require(AppBackground.validId(id)) { "Invalid wallpaper id" }
        return "image-$id.jpg"
    }

    fun isAllowedArchivePath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains("..")) return false
        if (path.startsWith(SHOT_SAMPLES_PREFIX)) {
            val fileName = path.removePrefix(SHOT_SAMPLES_PREFIX)
            return '/' !in fileName && isAllowedShotSampleFileName(fileName)
        }
        if (path.startsWith(FILES_PREFIX)) {
            val fileName = path.removePrefix(FILES_PREFIX)
            return '/' !in fileName && fileName in coreFileSet
        }
        if (path.startsWith(BACKGROUNDS_PREFIX)) {
            val fileName = path.removePrefix(BACKGROUNDS_PREFIX)
            return '/' !in fileName && extractWallpaperId(fileName) != null
        }
        if (path.startsWith(PREFS_PREFIX) && path.endsWith(".json")) {
            val prefName = path.removePrefix(PREFS_PREFIX).removeSuffix(".json")
            return '/' !in prefName && prefName in preferenceSet
        }
        return false
    }

    fun manualFileName(createdAtMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        "$MANUAL_BACKUP_PREFIX${fileNameFormatter.format(Instant.ofEpochMilli(createdAtMs).atZone(zoneId))}$BACKUP_EXTENSION"

    fun autoFileName(createdAtMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        "$AUTO_BACKUP_PREFIX${fileNameFormatter.format(Instant.ofEpochMilli(createdAtMs).atZone(zoneId))}$BACKUP_EXTENSION"

    fun isAutoBackupFileName(name: String): Boolean =
        name.startsWith(AUTO_BACKUP_PREFIX) && name.endsWith(BACKUP_EXTENSION)
}
