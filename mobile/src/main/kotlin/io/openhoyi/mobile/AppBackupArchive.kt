package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal open class AppBackupException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class InvalidBackupArchiveException(message: String, cause: Throwable? = null) : AppBackupException(message, cause)

internal class UnsupportedBackupVersionException(val foundVersion: Int) :
    AppBackupException("Unsupported backup schema version: $foundVersion")

internal data class VerifiedAppBackup(
    val manifest: AppBackupManifest,
    val payloads: Map<String, ByteArray>,
)

internal object AppBackupArchive {
    fun write(
        output: OutputStream,
        createdAtMs: Long,
        appInfo: AppBackupAppInfo,
        kind: AppBackupKind,
        summary: AppBackupSummary,
        payloads: Map<String, ByteArray>,
    ): AppBackupManifest {
        val sortedPaths = payloads.keys.sorted()
        val manifestEntries = ArrayList<AppBackupManifestEntry>(sortedPaths.size)
        var totalBytes = 0L
        sortedPaths.forEach { path ->
            require(AppBackupSpec.isAllowedArchivePath(path)) { "Disallowed backup path: $path" }
            val bytes = payloads.getValue(path)
            require(bytes.size.toLong() <= AppBackupSpec.MAX_ENTRY_BYTES) { "Backup entry too large: $path" }
            totalBytes += bytes.size.toLong()
            require(totalBytes <= AppBackupSpec.MAX_ARCHIVE_UNCOMPRESSED_BYTES) { "Backup archive exceeds size limit" }
            manifestEntries += AppBackupManifestEntry(path, bytes.size.toLong(), sha256(bytes))
        }
        val manifest = AppBackupManifest(
            schemaVersion = AppBackupSpec.SCHEMA_VERSION,
            createdAtMs = createdAtMs,
            appInfo = appInfo,
            kind = kind,
            summary = summary,
            entries = manifestEntries,
        )
        val manifestBytes = encodeManifest(manifest)
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(AppBackupSpec.MANIFEST_PATH).apply { time = createdAtMs })
            zip.write(manifestBytes)
            zip.closeEntry()
            sortedPaths.forEach { path ->
                zip.putNextEntry(ZipEntry(path).apply { time = createdAtMs })
                zip.write(payloads.getValue(path))
                zip.closeEntry()
            }
            zip.finish()
        }
        return manifest
    }

    fun readAndVerify(input: InputStream): VerifiedAppBackup {
        val rawEntries = linkedMapOf<String, ByteArray>()
        var manifestBytes: ByteArray? = null
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = try {
                    zip.nextEntry
                } catch (error: Exception) {
                    throw InvalidBackupArchiveException("Corrupted ZIP stream", error)
                } ?: break
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                entryCount++
                if (entryCount > AppBackupSpec.MAX_ENTRY_COUNT) {
                    throw InvalidBackupArchiveException("Backup contains too many entries")
                }
                val name = entry.name
                if (name != AppBackupSpec.MANIFEST_PATH && !AppBackupSpec.isAllowedArchivePath(name)) {
                    throw InvalidBackupArchiveException("Unexpected backup entry path: $name")
                }
                val bytes = readBoundedEntry(zip, totalBytes)
                totalBytes += bytes.size.toLong()
                if (name == AppBackupSpec.MANIFEST_PATH) {
                    if (manifestBytes != null) throw InvalidBackupArchiveException("Duplicate manifest entry")
                    manifestBytes = bytes
                } else {
                    if (rawEntries.containsKey(name)) throw InvalidBackupArchiveException("Duplicate backup entry: $name")
                    rawEntries[name] = bytes
                }
                zip.closeEntry()
            }
        }
        val manifest = decodeManifest(manifestBytes ?: throw InvalidBackupArchiveException("Missing manifest.json"))
        if (manifest.entries.size != rawEntries.size) {
            throw InvalidBackupArchiveException("Manifest entry count mismatch")
        }
        val expectedPaths = linkedSetOf<String>()
        manifest.entries.forEach { declared ->
            if (!AppBackupSpec.isAllowedArchivePath(declared.path)) {
                throw InvalidBackupArchiveException("Manifest declares disallowed path: ${declared.path}")
            }
            if (!expectedPaths.add(declared.path)) {
                throw InvalidBackupArchiveException("Manifest contains duplicate path: ${declared.path}")
            }
            val bytes = rawEntries[declared.path]
                ?: throw InvalidBackupArchiveException("Missing archive entry declared by manifest: ${declared.path}")
            if (bytes.size.toLong() != declared.size) {
                throw InvalidBackupArchiveException("Size mismatch for ${declared.path}")
            }
            if (!sha256(bytes).equals(declared.sha256, ignoreCase = true)) {
                throw InvalidBackupArchiveException("Checksum mismatch for ${declared.path}")
            }
        }
        // Validate every preference JSON payload upfront so malformed files never reach restore.
        rawEntries.forEach { (path, bytes) ->
            if (path.startsWith(AppBackupSpec.PREFS_PREFIX)) {
                try {
                    AppBackupPreferencesCodec.decode(bytes)
                } catch (error: Exception) {
                    throw InvalidBackupArchiveException("Malformed preference payload: $path", error)
                }
            }
        }
        // At most one active wallpaper image may be present, matching page_background if referenced.
        val wallpaperPaths = rawEntries.keys.filter { it.startsWith(AppBackupSpec.BACKGROUNDS_PREFIX) }
        if (wallpaperPaths.size > 1) {
            throw InvalidBackupArchiveException("Backup contains multiple wallpaper files")
        }
        return VerifiedAppBackup(manifest, rawEntries)
    }

    private fun readBoundedEntry(input: InputStream, currentTotal: Long): ByteArray {
        val buffer = ByteArray(16 * 1024)
        val out = ByteArrayOutputStream()
        var entryBytes = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            entryBytes += count
            if (entryBytes > AppBackupSpec.MAX_ENTRY_BYTES) {
                throw InvalidBackupArchiveException("Backup entry exceeds size limit")
            }
            if (currentTotal + entryBytes > AppBackupSpec.MAX_ARCHIVE_UNCOMPRESSED_BYTES) {
                throw InvalidBackupArchiveException("Backup archive exceeds uncompressed size limit")
            }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    internal fun encodeManifest(manifest: AppBackupManifest): ByteArray {
        val entries = JSONArray()
        manifest.entries.forEach { entry ->
            entries.put(
                JSONObject()
                    .put("path", entry.path)
                    .put("size", entry.size)
                    .put("sha256", entry.sha256),
            )
        }
        val summary = JSONObject()
            .put("customCurves", manifest.summary.customCurves)
            .put("curveSequences", manifest.summary.curveSequences)
            .put("beans", manifest.summary.beans)
            .put("shots", manifest.summary.shots)
            .put("shotSamples", manifest.summary.shotSamples)
            .put("hasCustomWallpaper", manifest.summary.hasCustomWallpaper)
            .put("preferenceGroups", manifest.summary.preferenceGroups)
        return JSONObject()
            .put("format", AppBackupSpec.FORMAT)
            .put("schemaVersion", manifest.schemaVersion)
            .put("createdAtMs", manifest.createdAtMs)
            .put("appVersionName", manifest.appInfo.versionName)
            .put("appVersionCode", manifest.appInfo.versionCode)
            .put("appBuildType", manifest.appInfo.buildType)
            .put("backupKind", manifest.kind.wireValue)
            .put("summary", summary)
            .put("entries", entries)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    internal fun decodeManifest(bytes: ByteArray): AppBackupManifest {
        val root = try {
            JSONTokener(bytes.toString(Charsets.UTF_8)).nextValue() as? JSONObject
                ?: throw InvalidBackupArchiveException("Manifest root must be a JSON object")
        } catch (error: AppBackupException) {
            throw error
        } catch (error: Exception) {
            throw InvalidBackupArchiveException("Malformed manifest.json", error)
        }
        if (root.optString("format") != AppBackupSpec.FORMAT) {
            throw InvalidBackupArchiveException("Not an OpenHOYI app backup file")
        }
        val version = root.optInt("schemaVersion", -1)
        if (version <= 0) throw InvalidBackupArchiveException("Invalid schemaVersion")
        if (version > AppBackupSpec.SCHEMA_VERSION) throw UnsupportedBackupVersionException(version)
        val createdAtMs = root.optLong("createdAtMs", -1L)
        if (createdAtMs < 0L) throw InvalidBackupArchiveException("Invalid createdAtMs")
        val appInfo = AppBackupAppInfo(
            versionName = root.optString("appVersionName", ""),
            versionCode = root.optLong("appVersionCode", 0L),
            buildType = root.optString("appBuildType", ""),
        )
        val kind = AppBackupKind.fromWire(root.optString("backupKind", AppBackupKind.MANUAL.wireValue))
        val summaryObj = root.optJSONObject("summary")
            ?: throw InvalidBackupArchiveException("Missing manifest summary")
        val summary = AppBackupSummary(
            customCurves = summaryObj.optInt("customCurves", 0).coerceAtLeast(0),
            curveSequences = summaryObj.optInt("curveSequences", 0).coerceAtLeast(0),
            beans = summaryObj.optInt("beans", 0).coerceAtLeast(0),
            shots = summaryObj.optInt("shots", 0).coerceAtLeast(0),
            shotSamples = summaryObj.optInt("shotSamples", 0).coerceAtLeast(0),
            hasCustomWallpaper = summaryObj.optBoolean("hasCustomWallpaper", false),
            preferenceGroups = summaryObj.optInt("preferenceGroups", 0).coerceAtLeast(0),
        )
        val entriesArray = root.optJSONArray("entries")
            ?: throw InvalidBackupArchiveException("Missing manifest entries")
        val entries = ArrayList<AppBackupManifestEntry>(entriesArray.length())
        for (index in 0 until entriesArray.length()) {
            val row = entriesArray.optJSONObject(index)
                ?: throw InvalidBackupArchiveException("Invalid manifest entry at index $index")
            val path = row.optString("path", "")
            val size = row.optLong("size", -1L)
            val digest = row.optString("sha256", "")
            if (path.isEmpty() || size < 0L || !sha256Regex.matches(digest)) {
                throw InvalidBackupArchiveException("Malformed manifest entry at index $index")
            }
            entries += AppBackupManifestEntry(path, size, digest.lowercase())
        }
        return AppBackupManifest(version, createdAtMs, appInfo, kind, summary, entries)
    }

    internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private val sha256Regex = Regex("[0-9a-fA-F]{64}")
}
