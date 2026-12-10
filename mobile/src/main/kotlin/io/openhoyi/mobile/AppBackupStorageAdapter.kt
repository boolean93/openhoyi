package io.openhoyi.mobile

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal class AndroidAppBackupStoreAccess(context: Context) : AppBackupStoreAccess {
    private val app = context.applicationContext
    private val filesDir = app.filesDir
    private val shotSamplesDir = File(filesDir, AppBackupSpec.SHOT_SAMPLES_DIR)
    private val backgroundsDir = File(app.noBackupFilesDir, AppBackupSpec.BACKGROUNDS_DIR)

    override fun appInfo(): AppBackupAppInfo = AppBackupAppInfo(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE.toLong(),
        buildType = BuildConfig.BUILD_TYPE,
    )

    override fun readCoreFile(name: String): ByteArray? {
        require(name in AppBackupSpec.CORE_FILES) { "Disallowed core file: $name" }
        val file = File(filesDir, name)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        return AtomicDocumentStorage(file.toPath()).read()
    }

    override fun writeCoreFile(name: String, bytes: ByteArray) {
        require(name in AppBackupSpec.CORE_FILES) { "Disallowed core file: $name" }
        val file = File(filesDir, name)
        if (Files.isSymbolicLink(file.toPath())) throw IOException("Refusing to write symlink: $name")
        AtomicDocumentStorage(file.toPath()).write(bytes)
    }

    override fun deleteCoreFile(name: String) {
        require(name in AppBackupSpec.CORE_FILES) { "Disallowed core file: $name" }
        val file = File(filesDir, name)
        if (!file.exists() || Files.isSymbolicLink(file.toPath())) return
        if (!file.delete()) throw IOException("Cannot delete core file: $name")
    }

    override fun readShotSamples(): Map<String, ByteArray> {
        if (!shotSamplesDir.isDirectory || Files.isSymbolicLink(shotSamplesDir.toPath())) return emptyMap()
        val result = linkedMapOf<String, ByteArray>()
        shotSamplesDir.listFiles()?.sortedBy { it.name }?.forEach { file ->
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) return@forEach
            if (!AppBackupSpec.isAllowedShotSampleFileName(file.name)) return@forEach
            if (file.length() > AppBackupSpec.MAX_ENTRY_BYTES) return@forEach
            result[file.name] = file.readBytes()
        }
        return result
    }

    override fun replaceShotSamples(files: Map<String, ByteArray>) {
        if (files.isEmpty()) {
            if (shotSamplesDir.isDirectory && !Files.isSymbolicLink(shotSamplesDir.toPath())) {
                shotSamplesDir.listFiles()?.forEach { existing ->
                    if (existing.isFile && !Files.isSymbolicLink(existing.toPath()) &&
                        AppBackupSpec.isAllowedShotSampleFileName(existing.name)
                    ) {
                        if (!existing.delete()) throw IOException("Cannot remove old sample file: ${existing.name}")
                    }
                }
            }
            return
        }
        if (!shotSamplesDir.isDirectory && !shotSamplesDir.mkdirs()) {
            throw IOException("Cannot create shot_samples directory")
        }
        if (Files.isSymbolicLink(shotSamplesDir.toPath())) {
            throw IOException("Refusing to write into symlink shot_samples directory")
        }
        files.forEach { (name, bytes) ->
            require(AppBackupSpec.isAllowedShotSampleFileName(name)) { "Disallowed sample filename: $name" }
            val target = File(shotSamplesDir, name)
            if (Files.isSymbolicLink(target.toPath())) throw IOException("Refusing to write symlink sample: $name")
            AtomicDocumentStorage(target.toPath()).write(bytes)
        }
        shotSamplesDir.listFiles()?.forEach { existing ->
            if (existing.isFile && !Files.isSymbolicLink(existing.toPath()) &&
                AppBackupSpec.isAllowedShotSampleFileName(existing.name) &&
                existing.name !in files
            ) {
                if (!existing.delete()) throw IOException("Cannot prune replaced sample file: ${existing.name}")
            }
        }
    }

    override fun readActiveWallpaper(id: String): ByteArray? {
        if (!AppBackground.validId(id)) return null
        if (!backgroundsDir.isDirectory || Files.isSymbolicLink(backgroundsDir.toPath())) return null
        val file = File(backgroundsDir, AppBackupSpec.wallpaperFileName(id))
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        if (file.length() > AppBackupSpec.MAX_ENTRY_BYTES) return null
        return file.readBytes()
    }

    override fun replaceActiveWallpaper(id: String?, bytes: ByteArray?) {
        val targetFileName = if (id != null && bytes != null) {
            require(AppBackground.validId(id)) { "Invalid wallpaper id" }
            if (!backgroundsDir.isDirectory && !backgroundsDir.mkdirs()) {
                throw IOException("Cannot create page-backgrounds directory")
            }
            if (Files.isSymbolicLink(backgroundsDir.toPath())) {
                throw IOException("Refusing to write into symlink page-backgrounds directory")
            }
            val fileName = AppBackupSpec.wallpaperFileName(id)
            val target = File(backgroundsDir, fileName)
            if (Files.isSymbolicLink(target.toPath())) throw IOException("Refusing to write symlink wallpaper")
            AtomicDocumentStorage(target.toPath()).write(bytes)
            fileName
        } else {
            null
        }
        if (backgroundsDir.isDirectory && !Files.isSymbolicLink(backgroundsDir.toPath())) {
            backgroundsDir.listFiles()?.forEach { existing ->
                if (existing.isFile && !Files.isSymbolicLink(existing.toPath()) &&
                    AppBackupSpec.extractWallpaperId(existing.name) != null &&
                    existing.name != targetFileName
                ) {
                    if (!existing.delete()) throw IOException("Cannot prune replaced wallpaper: ${existing.name}")
                }
            }
        }
    }

    override fun readPreferences(name: String): Map<String, Any?> {
        require(name in AppBackupSpec.ALL_PREFERENCES) { "Disallowed preferences name: $name" }
        val raw = app.getSharedPreferences(name, Context.MODE_PRIVATE).all
        val copy = linkedMapOf<String, Any?>()
        raw.forEach { (key, value) ->
            copy[key] = if (value is Set<*>) value.filterIsInstance<String>().toSet() else value
        }
        return copy
    }

    override fun replacePreferences(name: String, entries: Map<String, Any>) {
        require(name in AppBackupSpec.ALL_PREFERENCES) { "Disallowed preferences name: $name" }
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val editor = prefs.edit().clear()
        entries.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> throw IOException("Unsupported preference type for $name.$key")
            }
        }
        if (!editor.commit()) throw IOException("Cannot commit preferences: $name")
    }
}
