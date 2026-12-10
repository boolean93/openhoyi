package io.openhoyi.mobile

import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import java.io.InputStream
import java.io.OutputStream

internal interface AppBackupStoreAccess {
    fun appInfo(): AppBackupAppInfo
    fun readCoreFile(name: String): ByteArray?
    fun writeCoreFile(name: String, bytes: ByteArray)
    fun deleteCoreFile(name: String)
    fun readShotSamples(): Map<String, ByteArray>
    fun replaceShotSamples(files: Map<String, ByteArray>)
    fun readActiveWallpaper(id: String): ByteArray?
    fun replaceActiveWallpaper(id: String?, bytes: ByteArray?)
    fun readPreferences(name: String): Map<String, Any?>
    fun replacePreferences(name: String, entries: Map<String, Any>)
}

internal class AppBackupEngine(
    private val store: AppBackupStoreAccess,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Snapshot(
        val coreFiles: Map<String, ByteArray>,
        val shotSamples: Map<String, ByteArray>,
        val wallpaperId: String?,
        val wallpaperBytes: ByteArray?,
        val preferences: Map<String, Map<String, Any>>,
    )

    @Synchronized
    fun summarizeCurrent(): AppBackupSummary = summarize(captureSnapshot())

    @Synchronized
    fun createBackup(output: OutputStream, kind: AppBackupKind): AppBackupManifest {
        val snapshot = captureSnapshot()
        val payloads = linkedMapOf<String, ByteArray>()
        snapshot.coreFiles.forEach { (name, bytes) ->
            payloads["${AppBackupSpec.FILES_PREFIX}$name"] = bytes
        }
        snapshot.shotSamples.forEach { (name, bytes) ->
            payloads["${AppBackupSpec.SHOT_SAMPLES_PREFIX}$name"] = bytes
        }
        if (snapshot.wallpaperId != null && snapshot.wallpaperBytes != null) {
            payloads["${AppBackupSpec.BACKGROUNDS_PREFIX}${AppBackupSpec.wallpaperFileName(snapshot.wallpaperId)}"] =
                snapshot.wallpaperBytes
        }
        snapshot.preferences.forEach { (name, entries) ->
            if (entries.isNotEmpty()) {
                payloads["${AppBackupSpec.PREFS_PREFIX}$name.json"] = AppBackupPreferencesCodec.encode(entries)
            }
        }
        return AppBackupArchive.write(
            output = output,
            createdAtMs = now(),
            appInfo = store.appInfo(),
            kind = kind,
            summary = summarize(snapshot),
            payloads = payloads,
        )
    }

    fun inspectBackup(input: InputStream): VerifiedAppBackup = AppBackupArchive.readAndVerify(input)

    @Synchronized
    fun restoreBackup(verified: VerifiedAppBackup) {
        val target = parseTargetSnapshot(verified.payloads)
        val previous = captureSnapshot()
        try {
            applySnapshot(target)
        } catch (failure: Throwable) {
            runCatching { applySnapshot(previous) }
            throw AppBackupException("Failed to apply backup restore", failure)
        }
    }

    private fun captureSnapshot(): Snapshot {
        val coreFiles = linkedMapOf<String, ByteArray>()
        AppBackupSpec.CORE_FILES.forEach { name ->
            store.readCoreFile(name)?.let { coreFiles[name] = it }
        }
        val shotSamples = store.readShotSamples()
            .filterKeys(AppBackupSpec::isAllowedShotSampleFileName)
            .toSortedMap()
        val preferences = linkedMapOf<String, Map<String, Any>>()
        AppBackupSpec.ALL_PREFERENCES.forEach { name ->
            val cleaned = linkedMapOf<String, Any>()
            store.readPreferences(name).forEach { (key, value) ->
                if (value != null) cleaned[key] = value
            }
            preferences[name] = cleaned
        }
        val activePhoto = activePhotoId(preferences["page_background"])
        val wallpaperBytes = activePhoto?.let(store::readActiveWallpaper)
        return Snapshot(
            coreFiles = coreFiles,
            shotSamples = shotSamples,
            wallpaperId = activePhoto?.takeIf { wallpaperBytes != null },
            wallpaperBytes = wallpaperBytes,
            preferences = preferences,
        )
    }

    private fun parseTargetSnapshot(payloads: Map<String, ByteArray>): Snapshot {
        val coreFiles = linkedMapOf<String, ByteArray>()
        val shotSamples = linkedMapOf<String, ByteArray>()
        val preferences = linkedMapOf<String, Map<String, Any>>()
        var wallpaperId: String? = null
        var wallpaperBytes: ByteArray? = null

        AppBackupSpec.ALL_PREFERENCES.forEach { name -> preferences[name] = emptyMap() }

        payloads.forEach { (path, bytes) ->
            when {
                path.startsWith(AppBackupSpec.SHOT_SAMPLES_PREFIX) -> {
                    val fileName = path.removePrefix(AppBackupSpec.SHOT_SAMPLES_PREFIX)
                    shotSamples[fileName] = bytes
                }
                path.startsWith(AppBackupSpec.FILES_PREFIX) -> {
                    val fileName = path.removePrefix(AppBackupSpec.FILES_PREFIX)
                    coreFiles[fileName] = bytes
                }
                path.startsWith(AppBackupSpec.BACKGROUNDS_PREFIX) -> {
                    val fileName = path.removePrefix(AppBackupSpec.BACKGROUNDS_PREFIX)
                    val id = AppBackupSpec.extractWallpaperId(fileName)
                        ?: throw InvalidBackupArchiveException("Invalid wallpaper filename: $fileName")
                    wallpaperId = id
                    wallpaperBytes = bytes
                }
                path.startsWith(AppBackupSpec.PREFS_PREFIX) -> {
                    val prefName = path.removePrefix(AppBackupSpec.PREFS_PREFIX).removeSuffix(".json")
                    preferences[prefName] = AppBackupPreferencesCodec.decode(bytes)
                }
            }
        }
        return Snapshot(
            coreFiles = coreFiles,
            shotSamples = shotSamples,
            wallpaperId = wallpaperId,
            wallpaperBytes = wallpaperBytes,
            preferences = preferences,
        )
    }

    private fun applySnapshot(snapshot: Snapshot) {
        AppBackupSpec.CORE_FILES.forEach { name ->
            val bytes = snapshot.coreFiles[name]
            if (bytes != null) store.writeCoreFile(name, bytes)
            else store.deleteCoreFile(name)
        }
        store.replaceShotSamples(snapshot.shotSamples)
        store.replaceActiveWallpaper(snapshot.wallpaperId, snapshot.wallpaperBytes)
        AppBackupSpec.ALL_PREFERENCES.forEach { name ->
            store.replacePreferences(name, snapshot.preferences[name].orEmpty())
        }
    }

    private fun summarize(snapshot: Snapshot): AppBackupSummary {
        val customCurves = snapshot.coreFiles["custom_curves_v1.json"]?.let { bytes ->
            runCatching {
                CustomCurveStore(object : CustomCurveStore.Storage {
                    override fun read(): String = bytes.toString(Charsets.UTF_8)
                    override fun write(value: String) {}
                }).list().size
            }.getOrDefault(0)
        } ?: 0

        val curveSequences = snapshot.coreFiles["curve_sequences_v1.json"]?.let { bytes ->
            runCatching {
                CurveSequenceStore(object : CurveSequenceStore.Storage {
                    override fun read(): String = bytes.toString(Charsets.UTF_8)
                    override fun write(value: String) {}
                }).list().size
            }.getOrDefault(0)
        } ?: 0

        val beans = snapshot.coreFiles["bean_inventory_v1.bin"]?.let { bytes ->
            runCatching {
                BeanInventory(object : InventoryStorage {
                    override fun read(): ByteArray = bytes
                    override fun write(bytes: ByteArray) {}
                }).batches().size
            }.getOrDefault(0)
        } ?: 0

        val journalShotIds = snapshot.coreFiles["brew_journal_v1.json"]?.let { bytes ->
            runCatching {
                BrewJournal(object : BrewJournal.Storage {
                    override fun read(): String = bytes.toString(Charsets.UTF_8)
                    override fun write(value: String) {}
                }).entries().mapTo(linkedSetOf()) { it.observation.id }
            }.getOrDefault(linkedSetOf())
        } ?: linkedSetOf()

        val historyShotIds = (snapshot.preferences["shot_history"]?.get("entries_v1") as? String)?.let { raw ->
            runCatching {
                ShotHistory(object : ShotHistory.Storage {
                    override fun read(): String = raw
                    override fun write(value: String) {}
                }).entries.mapTo(linkedSetOf()) { it.id }
            }.getOrDefault(linkedSetOf())
        } ?: linkedSetOf()

        val shots = (journalShotIds + historyShotIds).size
        val shotSamples = snapshot.shotSamples.keys.count { it.startsWith("samples-") }
        val preferenceGroups = AppBackupSpec.APP_PREFERENCES.count { !snapshot.preferences[it].isNullOrEmpty() }

        return AppBackupSummary(
            customCurves = customCurves,
            curveSequences = curveSequences,
            beans = beans,
            shots = shots,
            shotSamples = shotSamples,
            hasCustomWallpaper = snapshot.wallpaperId != null && snapshot.wallpaperBytes != null,
            preferenceGroups = preferenceGroups,
        )
    }

    private fun activePhotoId(pageBackgroundPrefs: Map<String, Any>?): String? {
        val raw = pageBackgroundPrefs?.get(BackgroundPointer.KEY) as? String ?: return null
        return (AppBackgroundConfig.restore(raw).choice as? AppBackground.Photo)?.id
    }
}
