package io.openhoyi.mobile

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** Dedicated FileProvider isolating temporary shared diagnostic ZIPs in cacheDir/diagnostic_share/. */
class DiagnosticShareFileProvider : FileProvider()

internal object DiagnosticLogShare {
    const val SUBDIR = "diagnostic_share"
    const val AUTHORITY_SUFFIX = ".diagnosticshare"
    const val MIME_TYPE = "application/zip"
    const val MAX_CACHED_FILES = 3

    private val OWNED_ZIP_NAME = Regex("^openhoyi-diagnostics-[0-9]{1,20}\\.zip$")
    private val OWNED_TMP_NAME = Regex("^openhoyi-diagnostics-[0-9]{1,20}\\.zip\\.tmp$")

    data class Prepared(val file: File, val uri: Uri, val fileName: String)

    fun authority(context: Context): String = "${context.packageName}$AUTHORITY_SUFFIX"

    fun directory(context: Context): File = File(context.cacheDir, SUBDIR)

    fun fileName(nowMillis: Long = System.currentTimeMillis()): String =
        "openhoyi-diagnostics-${nowMillis.coerceAtLeast(0L)}.zip"

    fun isOwnedZipName(name: String?): Boolean = name != null && OWNED_ZIP_NAME.matches(name)

    fun isOwnedTempName(name: String?): Boolean = name != null && OWNED_TMP_NAME.matches(name)

    fun finalizeTarget(tmpFile: File, finalFile: File, maxCachedFiles: Int = MAX_CACHED_FILES): File {
        check(isOwnedZipName(finalFile.name)) { "Invalid diagnostic share file name" }
        check(tmpFile.isFile && tmpFile.length() > 0L) { "Empty diagnostic archive" }
        if (finalFile.exists()) {
            check(finalFile.delete()) { "Cannot replace existing diagnostic archive" }
        }
        check(tmpFile.renameTo(finalFile)) { "Cannot finalize diagnostic archive" }
        finalFile.parentFile?.let { prune(it, keep = finalFile, maxFiles = maxCachedFiles) }
        return finalFile
    }

    fun prune(dir: File, keep: File? = null, maxFiles: Int = MAX_CACHED_FILES) {
        runCatching {
            if (!dir.isDirectory) return
            val canonicalDir = dir.canonicalFile
            val keepName = keep?.name
            val ownedZips = mutableListOf<File>()
            dir.listFiles()?.forEach { child ->
                if (!child.isFile) return@forEach
                val inDir = runCatching { child.canonicalFile.parentFile == canonicalDir }.getOrDefault(false)
                if (!inDir) return@forEach
                when {
                    isOwnedTempName(child.name) -> child.delete()
                    isOwnedZipName(child.name) -> if (child.name != keepName) ownedZips.add(child)
                }
            }
            val keepOthers = (maxFiles - if (keepName != null) 1 else 0).coerceAtLeast(0)
            ownedZips
                .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
                .drop(keepOthers)
                .forEach { runCatching { it.delete() } }
        }
    }

    fun clearCache(context: Context) {
        clearDirectory(directory(context))
    }

    fun clearDirectory(dir: File) {
        runCatching {
            if (!dir.isDirectory) return
            val canonicalDir = dir.canonicalFile
            dir.listFiles()?.forEach { child ->
                if (!child.isFile) return@forEach
                val inDir = runCatching { child.canonicalFile.parentFile == canonicalDir }.getOrDefault(false)
                if (inDir && (isOwnedZipName(child.name) || isOwnedTempName(child.name))) {
                    child.delete()
                }
            }
        }
    }

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, authority(context), file)

    fun shareIntent(context: Context, uri: Uri, fileName: String, chooserTitle: String): Intent {
        val send = Intent(Intent.ACTION_SEND)
            .setType(MIME_TYPE)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, fileName)
            .apply { clipData = ClipData.newUri(context.contentResolver, fileName, uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, chooserTitle)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
