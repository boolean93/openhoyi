package io.openhoyi.mobile

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

class AiCameraFileProvider : FileProvider()

internal enum class AiAttachmentChoice { CAMERA, IMAGE, DOCUMENT }

/** Pure camera capture gate and filename validation; no disk IO or Android state. */
internal object AiAttachmentCameraPolicy {
    const val SUBDIR = "ai_camera"
    const val AUTHORITY_SUFFIX = ".aicamera"
    private val FILE_NAME = Regex("^photo-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.jpg$")

    enum class Gate { READY, IGNORE, MODEL_UNSUPPORTED, LIMIT_REACHED, SESSION_UNAVAILABLE }

    fun newFileName(): String = "photo-${UUID.randomUUID()}.jpg"

    fun isValidFileName(name: String?): Boolean = name != null && FILE_NAME.matches(name)

    fun gate(
        busy: Boolean,
        attachmentBusy: Boolean,
        dialogOpen: Boolean,
        modelId: String,
        existingCount: Int,
        hasEpoch: Boolean,
        modelSupportsImages: Boolean = AiModelPolicy.known(modelId).images,
    ): Gate = when {
        busy || attachmentBusy || dialogOpen -> Gate.IGNORE
        !modelSupportsImages -> Gate.MODEL_UNSUPPORTED
        existingCount >= AiAttachmentPolicy.MAX_COUNT -> Gate.LIMIT_REACHED
        !hasEpoch -> Gate.SESSION_UNAVAILABLE
        else -> Gate.READY
    }
}

/** Narrow private cache staging for system camera capture; files are deleted right after import or cancel. */
internal object AiAttachmentCameraCapture {
    data class Target(val file: File, val uri: Uri, val intent: Intent)

    fun authority(context: Context): String = "${context.packageName}${AiAttachmentCameraPolicy.AUTHORITY_SUFFIX}"

    fun directory(context: Context): File = File(context.cacheDir, AiAttachmentCameraPolicy.SUBDIR)

    fun prepare(context: Context, keepFileName: String? = null): Target {
        val dir = directory(context)
        check(dir.mkdirs() || dir.isDirectory)
        cleanupStale(context, keepFileName)
        val file = File(dir, AiAttachmentCameraPolicy.newFileName())
        val uri = uriFor(context, file)
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("photo", uri) }
        return Target(file, uri, intent)
    }

    fun uriFor(context: Context, file: File): Uri = FileProvider.getUriForFile(context, authority(context), file)

    fun resolve(context: Context, fileName: String?): File? {
        if (!AiAttachmentCameraPolicy.isValidFileName(fileName)) return null
        val dir = runCatching { directory(context).canonicalFile }.getOrNull() ?: return null
        val candidate = File(dir, fileName!!)
        val parent = runCatching { candidate.parentFile?.canonicalFile }.getOrNull()
        return candidate.takeIf { parent == dir }
    }

    fun revoke(context: Context, uri: Uri) {
        runCatching {
            context.revokeUriPermission(
                uri,
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }

    fun deleteSilently(file: File?) {
        runCatching {
            if (file != null && file.isFile) file.delete()
        }
    }

    fun cleanupStale(context: Context, keepFileName: String? = null) {
        runCatching {
            val dir = directory(context)
            if (!dir.isDirectory) return
            val canonicalDir = dir.canonicalFile
            dir.listFiles()?.forEach { child ->
                if (child.name != keepFileName &&
                    AiAttachmentCameraPolicy.isValidFileName(child.name) &&
                    child.isFile &&
                    runCatching { child.canonicalFile.parentFile == canonicalDir }.getOrDefault(false)
                ) {
                    child.delete()
                }
            }
        }
    }
}
