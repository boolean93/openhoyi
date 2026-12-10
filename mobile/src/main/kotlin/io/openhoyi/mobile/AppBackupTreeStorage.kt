package io.openhoyi.mobile

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import java.io.OutputStream

internal class BackupFolderPermissionLostException(message: String) : AppBackupException(message)

internal object AppBackupTreeStorage {
    fun hasPersistedReadWritePermission(context: Context, treeUri: Uri): Boolean {
        val target = treeUri.toString()
        return context.contentResolver.persistedUriPermissions.any { permission ->
            permission.uri.toString() == target && permission.isReadPermission && permission.isWritePermission
        }
    }

    fun resolveFolderLabel(context: Context, treeUri: Uri): String {
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (documentId != null) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
            val queried = runCatching {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) return queried
            val fallback = documentId.substringAfterLast(':').substringAfterLast('/').trim()
            if (fallback.isNotEmpty()) return fallback
        }
        return treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: treeUri.toString()
    }

    fun writeAutoBackupFile(
        context: Context,
        treeUri: Uri,
        fileName: String,
        writer: (OutputStream) -> Unit,
    ) {
        if (!hasPersistedReadWritePermission(context, treeUri)) {
            throw BackupFolderPermissionLostException("Backup directory permission is no longer granted")
        }
        val resolver = context.contentResolver
        val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val createdUri = try {
            DocumentsContract.createDocument(resolver, parentDocUri, "application/zip", fileName)
        } catch (error: SecurityException) {
            throw BackupFolderPermissionLostException("Backup directory permission denied")
        } ?: throw IOException("Cannot create backup file in selected folder")

        try {
            val stream = try {
                resolver.openOutputStream(createdUri, "wt")
            } catch (error: SecurityException) {
                throw BackupFolderPermissionLostException("Backup file write permission denied")
            } ?: throw IOException("Cannot open backup output stream")
            stream.use(writer)
        } catch (failure: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw failure
        }
    }

    fun pruneOldAutoBackups(
        context: Context,
        treeUri: Uri,
        keepCount: Int = AppBackupSpec.AUTO_BACKUP_RETENTION,
    ) {
        val resolver = context.contentResolver
        val parentDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val entries = mutableListOf<AutoBackupFileEntry>()
        runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val id = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val modified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    if (!id.isNullOrBlank() && !name.isNullOrBlank()) {
                        entries += AutoBackupFileEntry(id, name, modified)
                    }
                }
            }
        }
        AppBackupSchedulePolicy.filesToPrune(entries, keepCount).forEach { target ->
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, target.documentId)
            runCatching { DocumentsContract.deleteDocument(resolver, docUri) }
        }
    }
}
