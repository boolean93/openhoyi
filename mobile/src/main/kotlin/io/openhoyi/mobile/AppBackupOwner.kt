package io.openhoyi.mobile

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.util.concurrent.Executors

internal class AppBackupOwner(
    private val app: MobileApplication,
    private val settingsStore: AppBackupSettingsStore = SharedPreferenceAppBackupSettingsStore(app),
    private val engine: AppBackupEngine = AppBackupEngine(AndroidAppBackupStoreAccess(app)),
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Operation { IDLE, EXPORTING, INSPECTING, RESTORING, AUTO_BACKING_UP }

    data class State(
        val operation: Operation = Operation.IDLE,
        val settings: AppBackupSettings = AppBackupSettings(),
        val summary: AppBackupSummary? = null,
        val folderPermissionValid: Boolean = true,
    ) {
        val busy: Boolean get() = operation != Operation.IDLE
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "app-backup-worker").apply { isDaemon = true }
    }
    private val observers = linkedSetOf<(State) -> Unit>()
    private var state = State(settings = settingsStore.read())
    @Volatile private var autoRunScheduled = false
    @Volatile private var service: MobileService? = null

    fun serviceCreated(instance: MobileService) { service = instance }

    fun serviceDestroyed(instance: MobileService) {
        if (service === instance) service = null
    }

    fun isDeviceOperationActive(): Boolean = service?.isBusyForBackup() == true

    fun currentState(): State = state

    fun observe(observer: (State) -> Unit) {
        observers += observer
        observer(state)
    }

    fun unobserve(observer: (State) -> Unit) {
        observers -= observer
    }

    private fun publish(next: State) {
        state = next
        observers.toList().forEach { it(next) }
    }

    fun refresh() {
        val currentSettings = settingsStore.read()
        val permissionValid = isPermissionValid(currentSettings)
        val synced = if (currentSettings.autoEnabled && !permissionValid &&
            currentSettings.lastAutoOutcome != AppBackupOutcome.PERMISSION_LOST
        ) {
            currentSettings.copy(lastAutoOutcome = AppBackupOutcome.PERMISSION_LOST).also(settingsStore::write)
        } else {
            currentSettings
        }
        publish(state.copy(settings = synced, folderPermissionValid = permissionValid))
        worker.execute {
            val summary = runCatching { engine.summarizeCurrent() }.getOrNull()
            main.post {
                publish(state.copy(summary = summary ?: state.summary))
            }
        }
    }

    fun setAutoEnabled(enabled: Boolean): Boolean {
        val current = settingsStore.read()
        if (enabled && (current.treeUri.isNullOrBlank() || !isPermissionValid(current))) {
            return false
        }
        val next = current.copy(
            autoEnabled = enabled,
            lastAutoOutcome = if (enabled && current.lastAutoOutcome == AppBackupOutcome.PERMISSION_LOST) {
                AppBackupOutcome.NONE
            } else {
                current.lastAutoOutcome
            },
            lastAutoError = if (enabled) null else current.lastAutoError,
        )
        settingsStore.write(next)
        publish(state.copy(settings = next, folderPermissionValid = isPermissionValid(next)))
        return true
    }

    fun setAutoInterval(interval: AppBackupInterval) {
        val current = settingsStore.read()
        if (current.interval == interval) return
        val next = current.copy(interval = interval)
        settingsStore.write(next)
        publish(state.copy(settings = next))
    }

    fun configureAutoFolder(treeUri: Uri, enableAuto: Boolean = true): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(treeUri, flags) }
        val granted = AppBackupTreeStorage.hasPersistedReadWritePermission(app, treeUri)
        if (!granted) return false
        val label = AppBackupTreeStorage.resolveFolderLabel(app, treeUri)
        val current = settingsStore.read()
        val next = current.copy(
            autoEnabled = enableAuto,
            treeUri = treeUri.toString(),
            folderLabel = label,
            lastAutoOutcome = if (current.lastAutoOutcome == AppBackupOutcome.PERMISSION_LOST) {
                AppBackupOutcome.NONE
            } else {
                current.lastAutoOutcome
            },
            lastAutoError = null,
        )
        settingsStore.write(next)
        publish(state.copy(settings = next, folderPermissionValid = true))
        app.logs.record("backup.auto_folder_selected")
        return true
    }

    fun exportManual(uri: Uri, onComplete: (Result<AppBackupManifest>) -> Unit) {
        if (state.busy) {
            onComplete(Result.failure(IllegalStateException("Backup operation already running")))
            return
        }
        publish(state.copy(operation = Operation.EXPORTING))
        app.logs.record("backup.manual_export_started")
        worker.execute {
            val result = runCatching {
                val stream = app.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Cannot open backup destination")
                stream.use { output ->
                    engine.createBackup(output, AppBackupKind.MANUAL)
                }
            }
            val updatedSettings = result.fold(
                onSuccess = { manifest ->
                    settingsStore.read().copy(lastManualBackupAtMs = manifest.createdAtMs).also(settingsStore::write)
                },
                onFailure = { settingsStore.read() },
            )
            val summary = result.getOrNull()?.summary ?: runCatching { engine.summarizeCurrent() }.getOrNull()
            app.logs.record(
                if (result.isSuccess) "backup.manual_export_finished" else "backup.manual_export_failed",
                mapOf("status" to result.fold({ "ok" }, { it.javaClass.simpleName })),
            )
            app.analytics.trackBackupAction("export", success = result.isSuccess)
            main.post {
                publish(state.copy(
                    operation = Operation.IDLE,
                    settings = updatedSettings,
                    summary = summary ?: state.summary,
                    folderPermissionValid = isPermissionValid(updatedSettings),
                ))
                onComplete(result)
            }
        }
    }

    fun inspectForRestore(uri: Uri, onComplete: (Result<VerifiedAppBackup>) -> Unit) {
        if (state.busy) {
            onComplete(Result.failure(IllegalStateException("Backup operation already running")))
            return
        }
        publish(state.copy(operation = Operation.INSPECTING))
        worker.execute {
            val result = runCatching {
                val stream = app.contentResolver.openInputStream(uri)
                    ?: throw IOException("Cannot open backup source")
                stream.use { input -> engine.inspectBackup(input) }
            }
            if (result.isFailure) {
                app.analytics.trackBackupAction("restore", success = false)
            }
            main.post {
                publish(state.copy(operation = Operation.IDLE))
                onComplete(result)
            }
        }
    }

    fun restore(
        verified: VerifiedAppBackup,
        onRestartRequired: () -> Unit = ::restartApplicationProcess,
        onFailure: (Throwable) -> Unit,
    ) {
        if (state.busy) {
            onFailure(IllegalStateException("Backup operation already running"))
            return
        }
        publish(state.copy(operation = Operation.RESTORING))
        app.logs.record("backup.restore_started", mapOf("schema" to verified.manifest.schemaVersion.toString()))
        worker.execute {
            val result = runCatching { engine.restoreBackup(verified) }
            app.logs.record(
                if (result.isSuccess) "backup.restore_finished" else "backup.restore_failed",
                mapOf("status" to result.fold({ "ok" }, { it.javaClass.simpleName })),
            )
            // Restore success is reported on restart in MainActivity (EXTRA_BACKUP_RESTORED)
            // because restartApplicationProcess() kills this process immediately.
            if (result.isFailure) {
                app.analytics.trackBackupAction("restore", success = false)
            }
            main.post {
                publish(state.copy(operation = Operation.IDLE))
                result.fold(
                    onSuccess = { onRestartRequired() },
                    onFailure = { onFailure(it) },
                )
            }
        }
    }

    fun maybeRunAutoBackup(isUnsafeNow: () -> Boolean = ::isDeviceOperationActive) {
        val current = settingsStore.read()
        if (!AppBackupSchedulePolicy.isAutoBackupDue(current, now())) return
        if (state.busy || autoRunScheduled || isUnsafeNow()) return
        runAutoBackupNow(isUnsafeNow = isUnsafeNow, onComplete = null)
    }

    fun runAutoBackupNow(
        isUnsafeNow: () -> Boolean = ::isDeviceOperationActive,
        onComplete: ((Result<AppBackupManifest>) -> Unit)? = null,
    ) {
        val current = settingsStore.read()
        val rawTree = current.treeUri
        if (rawTree.isNullOrBlank()) {
            onComplete?.invoke(Result.failure(BackupFolderPermissionLostException("No auto-backup folder selected")))
            return
        }
        if (state.busy || autoRunScheduled) {
            onComplete?.invoke(Result.failure(IllegalStateException("Backup operation already running")))
            return
        }
        if (isUnsafeNow()) {
            onComplete?.invoke(Result.failure(IllegalStateException("Device operation active")))
            return
        }
        val treeUri = Uri.parse(rawTree)
        if (!AppBackupTreeStorage.hasPersistedReadWritePermission(app, treeUri)) {
            val lost = current.copy(lastAutoOutcome = AppBackupOutcome.PERMISSION_LOST, lastAutoError = null)
            settingsStore.write(lost)
            publish(state.copy(settings = lost, folderPermissionValid = false))
            onComplete?.invoke(Result.failure(BackupFolderPermissionLostException("Folder permission lost")))
            return
        }

        autoRunScheduled = true
        publish(state.copy(operation = Operation.AUTO_BACKING_UP))
        app.logs.record("backup.auto_started")
        worker.execute {
            val timestamp = now()
            val fileName = AppBackupSpec.autoFileName(timestamp)
            val result = runCatching {
                var manifest: AppBackupManifest? = null
                AppBackupTreeStorage.writeAutoBackupFile(app, treeUri, fileName) { output ->
                    manifest = engine.createBackup(output, AppBackupKind.AUTO)
                }
                AppBackupTreeStorage.pruneOldAutoBackups(app, treeUri, AppBackupSpec.AUTO_BACKUP_RETENTION)
                requireNotNull(manifest)
            }
            val latest = settingsStore.read()
            val updated = result.fold(
                onSuccess = { manifest ->
                    latest.copy(
                        lastAutoBackupAtMs = manifest.createdAtMs,
                        lastAutoOutcome = AppBackupOutcome.SUCCESS,
                        lastAutoError = null,
                    )
                },
                onFailure = { error ->
                    val outcome = if (error is BackupFolderPermissionLostException) {
                        AppBackupOutcome.PERMISSION_LOST
                    } else {
                        AppBackupOutcome.FAILED
                    }
                    latest.copy(
                        lastAutoOutcome = outcome,
                        lastAutoError = error.javaClass.simpleName,
                    )
                },
            )
            settingsStore.write(updated)
            val summary = result.getOrNull()?.summary ?: runCatching { engine.summarizeCurrent() }.getOrNull()
            app.logs.record(
                if (result.isSuccess) "backup.auto_finished" else "backup.auto_failed",
                mapOf("status" to result.fold({ "ok" }, { it.javaClass.simpleName })),
            )
            app.analytics.trackBackupAction("export", success = result.isSuccess)
            main.post {
                autoRunScheduled = false
                publish(state.copy(
                    operation = Operation.IDLE,
                    settings = updated,
                    summary = summary ?: state.summary,
                    folderPermissionValid = isPermissionValid(updated),
                ))
                onComplete?.invoke(result)
            }
        }
    }

    private fun isPermissionValid(settings: AppBackupSettings): Boolean {
        val raw = settings.treeUri ?: return false
        return runCatching {
            AppBackupTreeStorage.hasPersistedReadWritePermission(app, Uri.parse(raw))
        }.getOrDefault(false)
    }

    private fun restartApplicationProcess() {
        runCatching { app.stopService(Intent(app, MobileService::class.java)) }
        AppBackupRestartActivity.trigger(app)
    }

    companion object {
        const val EXTRA_BACKUP_RESTORED = "io.openhoyi.mobile.BACKUP_RESTORED"
    }
}
