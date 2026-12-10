package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class AppBackupCard(
    private val activity: Activity,
    parent: LinearLayout,
    visual: SettingsVisualStyle,
    private val launchExportPicker: (String) -> Unit,
    private val launchImportPicker: () -> Unit,
    private val launchFolderPicker: () -> Unit,
    private val isRestoreBlocked: () -> Boolean,
) {
    private val app = activity.application as MobileApplication
    private val owner = app.appBackup
    private val style = visual.palette
    private var observing = false
    private var updatingAutoSwitch = false
    private var pendingEnableAfterFolder = false
    private var activeDialog: AlertDialog? = null

    private val card = style.column("settings/maintenance/backup-card").apply {
        background = style.shape(style.surface, radius = 12)
        markSettingsGroupMaterial(style)
        setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(12))
    }

    private val summaryText = style.text(
        "",
        TaskProductVisualStyle.auxiliary,
        "product/settings/app/backup/summary",
        secondary = true,
    ).apply { visibility = View.GONE }

    private val lastBackupText = style.text(
        activity.getString(R.string.backup_last_time_never),
        TaskProductVisualStyle.auxiliary,
        "product/settings/app/backup/last-time",
        secondary = true,
    )

    private val exportButton = visual.action(Button(activity).apply {
        text = activity.getString(R.string.backup_export_action)
        tag = "product/settings/app/backup/export"
        setOnClickListener {
            clearFeedback()
            try {
                launchExportPicker(AppBackupSpec.manualFileName(System.currentTimeMillis()))
            } catch (_: android.content.ActivityNotFoundException) {
                showFeedback(activity.getString(R.string.backup_picker_unavailable), error = true)
            }
        }
    }, outline = true)

    private val restoreButton = visual.action(Button(activity).apply {
        text = activity.getString(R.string.backup_restore_action)
        tag = "product/settings/app/backup/restore"
        setOnClickListener {
            clearFeedback()
            if (isRestoreBlocked()) {
                showFeedback(activity.getString(R.string.backup_restore_blocked_busy), error = true)
                return@setOnClickListener
            }
            try {
                launchImportPicker()
            } catch (_: android.content.ActivityNotFoundException) {
                showFeedback(activity.getString(R.string.backup_picker_unavailable), error = true)
            }
        }
    }, outline = true)

    private val feedbackText = style.text(
        "",
        TaskProductVisualStyle.auxiliary,
        "product/settings/app/backup/result",
    ).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private val autoSwitch = HoyiSwitch(activity).apply {
        tag = "product/settings/app/backup/auto-switch"
        visual.switch(this, 52)
        setOnCheckedChangeListener { _, checked ->
            if (updatingAutoSwitch) return@setOnCheckedChangeListener
            clearFeedback()
            if (checked) {
                val enabled = owner.setAutoEnabled(true)
                if (!enabled) {
                    // Guide user to select a backup folder first; revert switch until permission succeeds.
                    updatingAutoSwitch = true
                    isChecked = false
                    updatingAutoSwitch = false
                    pendingEnableAfterFolder = true
                    openFolderPicker()
                }
            } else {
                pendingEnableAfterFolder = false
                owner.setAutoEnabled(false)
            }
        }
    }

    private val folderValueText = style.text(
        activity.getString(R.string.backup_auto_folder_unset),
        TaskProductVisualStyle.auxiliary,
        "product/settings/app/backup/folder-value",
        secondary = true,
    )

    private val chooseFolderButton = visual.action(Button(activity).apply {
        text = activity.getString(R.string.backup_auto_folder_choose)
        tag = "product/settings/app/backup/folder-action"
        setOnClickListener {
            clearFeedback()
            pendingEnableAfterFolder = owner.currentState().settings.autoEnabled ||
                owner.currentState().settings.treeUri.isNullOrBlank()
            openFolderPicker()
        }
    }, outline = true)

    private val intervalButton = visual.action(Button(activity).apply {
        text = intervalLabel(AppBackupInterval.DAILY)
        tag = "product/settings/app/backup/interval-action"
        setOnClickListener { showIntervalDialog() }
    }, outline = true)

    private val autoStatusText = style.text(
        "",
        TaskProductVisualStyle.auxiliary,
        "product/settings/app/backup/auto-status",
        secondary = true,
    ).apply { visibility = View.GONE }

    private val runAutoNowButton = visual.action(Button(activity).apply {
        text = activity.getString(R.string.backup_auto_run_now)
        tag = "product/settings/app/backup/auto-run-now"
        setOnClickListener {
            clearFeedback()
            if (isRestoreBlocked()) {
                showFeedback(activity.getString(R.string.backup_restore_blocked_busy), error = true)
                return@setOnClickListener
            }
            owner.runAutoBackupNow(isUnsafeNow = isRestoreBlocked) { result ->
                if (activity.isFinishing || activity.isDestroyed) return@runAutoBackupNow
                result.fold(
                    onSuccess = {
                        showFeedback(activity.getString(R.string.backup_auto_run_success), error = false)
                    },
                    onFailure = { error ->
                        val message = if (error is BackupFolderPermissionLostException) {
                            activity.getString(R.string.backup_auto_folder_permission_lost)
                        } else {
                            activity.getString(R.string.backup_export_failed, error.javaClass.simpleName)
                        }
                        showFeedback(message, error = true)
                    },
                )
            }
        }
    }, outline = true)

    private val autoRunRow = visual.pair(autoStatusText, runAutoNowButton, "settings/maintenance/backup-auto-run-row")

    private val observer: (AppBackupOwner.State) -> Unit = ::render

    init {
        style.add(parent, card, 0)
        style.add(card, style.text(activity.getString(R.string.backup_card_title), TaskProductVisualStyle.action), 0)
        style.add(
            card,
            style.text(
                activity.getString(R.string.backup_card_scope),
                TaskProductVisualStyle.auxiliary,
                "product/settings/app/backup/scope",
                secondary = true,
            ),
            4,
        )
        style.add(card, summaryText, 6)
        style.add(card, lastBackupText, 2)
        val actionsGrid = SettingsColumns(
            activity,
            style,
            exportButton,
            restoreButton,
            JSONObject(),
            firstFraction = 0.5f,
            minimumFirstWidth = { style.dp(150) },
            minimumSecondWidth = { style.dp(150) },
            stackGapDp = 8,
        ).apply { tag = "settings/maintenance/backup-actions" }
        style.add(card, actionsGrid, 10)
        style.add(card, feedbackText, 6)

        style.divider(card, 10, 6)
        style.add(
            card,
            visual.pair(
                style.text(activity.getString(R.string.backup_auto_title)),
                autoSwitch,
                "settings/maintenance/backup-auto-toggle-row",
            ),
            0,
        )
        val folderInfo = style.column().apply {
            addView(style.text(activity.getString(R.string.backup_auto_folder_label)))
            style.add(this, folderValueText, 2)
        }
        style.add(
            card,
            visual.pair(folderInfo, chooseFolderButton, "settings/maintenance/backup-auto-folder-row"),
            6,
        )
        style.add(
            card,
            visual.pair(
                style.text(activity.getString(R.string.backup_auto_interval_label)),
                intervalButton,
                "settings/maintenance/backup-auto-interval-row",
            ),
            6,
        )
        style.add(
            card,
            style.text(
                activity.getString(R.string.backup_auto_retention_hint, AppBackupSpec.AUTO_BACKUP_RETENTION),
                TaskProductVisualStyle.auxiliary,
                "product/settings/app/backup/retention-hint",
                secondary = true,
            ),
            4,
        )
        style.add(card, autoRunRow, 6)
    }

    fun resume() {
        if (!observing) {
            observing = true
            owner.observe(observer)
        }
        owner.refresh()
    }

    fun pause() {
        if (observing) {
            owner.unobserve(observer)
            observing = false
        }
        activeDialog?.dismiss()
        activeDialog = null
    }

    fun onExportDestinationSelected(uri: Uri?) {
        if (uri == null) return
        clearFeedback()
        owner.exportManual(uri) { result ->
            if (activity.isFinishing || activity.isDestroyed) return@exportManual
            result.fold(
                onSuccess = { manifest ->
                    showFeedback(
                        activity.getString(
                            R.string.backup_export_success,
                            manifest.summary.customCurves + manifest.summary.curveSequences,
                            manifest.summary.beans,
                            manifest.summary.shots,
                        ),
                        error = false,
                    )
                },
                onFailure = { error ->
                    showFeedback(
                        activity.getString(R.string.backup_export_failed, error.javaClass.simpleName),
                        error = true,
                    )
                },
            )
        }
    }

    fun onImportSourceSelected(uri: Uri?) {
        if (uri == null) return
        clearFeedback()
        owner.inspectForRestore(uri) { result ->
            if (activity.isFinishing || activity.isDestroyed) return@inspectForRestore
            result.fold(
                onSuccess = ::showRestoreConfirmDialog,
                onFailure = { error ->
                    val message = when (error) {
                        is UnsupportedBackupVersionException ->
                            activity.getString(R.string.backup_inspect_unsupported_version, error.foundVersion)
                        is InvalidBackupArchiveException ->
                            activity.getString(R.string.backup_inspect_invalid)
                        else ->
                            activity.getString(R.string.backup_inspect_failed, error.javaClass.simpleName)
                    }
                    showFeedback(message, error = true)
                },
            )
        }
    }

    fun onAutoFolderSelected(treeUri: Uri?) {
        val shouldEnable = pendingEnableAfterFolder
        pendingEnableAfterFolder = false
        if (treeUri == null) return
        val configured = owner.configureAutoFolder(treeUri, enableAuto = shouldEnable)
        if (!configured) {
            showFeedback(activity.getString(R.string.backup_auto_folder_denied), error = true)
            return
        }
        val label = owner.currentState().settings.folderLabel ?: treeUri.toString()
        showFeedback(activity.getString(R.string.backup_auto_folder_selected, label), error = false)
        if (shouldEnable && !isRestoreBlocked()) {
            owner.maybeRunAutoBackup(isUnsafeNow = isRestoreBlocked)
        }
    }

    private fun openFolderPicker() {
        try {
            launchFolderPicker()
        } catch (_: android.content.ActivityNotFoundException) {
            pendingEnableAfterFolder = false
            showFeedback(activity.getString(R.string.backup_picker_unavailable), error = true)
        }
    }

    private fun showIntervalDialog() {
        val options = AppBackupInterval.entries
        val labels = options.map(::intervalLabel)
        activeDialog?.dismiss()
        activeDialog = AppDialog.choices(
            activity,
            activity.getString(R.string.backup_auto_interval_title),
            labels,
        ) { index ->
            options.getOrNull(index)?.let(owner::setAutoInterval)
        }
    }

    private fun showRestoreConfirmDialog(verified: VerifiedAppBackup) {
        val manifest = verified.manifest
        val versionLabel = buildString {
            append(manifest.appInfo.versionName.ifBlank { "?" })
            if (manifest.appInfo.versionCode > 0L) append(" (${manifest.appInfo.versionCode})")
        }
        val wallpaperLabel = activity.getString(
            if (manifest.summary.hasCustomWallpaper) R.string.backup_restore_confirm_wallpaper_yes
            else R.string.backup_restore_confirm_wallpaper_no,
        )
        val body = activity.getString(
            R.string.backup_restore_confirm_body,
            formatTimestamp(manifest.createdAtMs),
            versionLabel,
            manifest.summary.customCurves,
            manifest.summary.curveSequences,
            manifest.summary.beans,
            manifest.summary.shots,
            manifest.summary.shotSamples,
            wallpaperLabel,
            manifest.summary.preferenceGroups,
        )
        activeDialog?.dismiss()
        activeDialog = AppDialog.confirm(
            context = activity,
            title = activity.getString(R.string.backup_restore_confirm_title),
            message = body,
            action = AppDialog.Action(
                label = activity.getString(R.string.backup_restore_confirm_action),
                danger = true,
            ) {
                if (isRestoreBlocked()) {
                    showFeedback(activity.getString(R.string.backup_restore_blocked_busy), error = true)
                    return@Action
                }
                owner.restore(
                    verified = verified,
                    onFailure = { error ->
                        if (activity.isFinishing || activity.isDestroyed) return@restore
                        showFeedback(
                            activity.getString(R.string.backup_restore_failed, error.javaClass.simpleName),
                            error = true,
                        )
                    },
                )
            },
        )
    }

    private fun render(state: AppBackupOwner.State) {
        val busy = state.busy
        val settings = state.settings
        val hasFolder = !settings.treeUri.isNullOrBlank()
        val permissionLost = hasFolder && (!state.folderPermissionValid || settings.lastAutoOutcome == AppBackupOutcome.PERMISSION_LOST)

        exportButton.isEnabled = !busy
        exportButton.setText(
            if (state.operation == AppBackupOwner.Operation.EXPORTING) R.string.backup_exporting
            else R.string.backup_export_action,
        )
        restoreButton.isEnabled = !busy
        restoreButton.setText(
            when (state.operation) {
                AppBackupOwner.Operation.INSPECTING -> R.string.backup_inspecting
                AppBackupOwner.Operation.RESTORING -> R.string.backup_restoring
                else -> R.string.backup_restore_action
            },
        )

        val summary = state.summary
        if (summary != null) {
            val totalCurves = summary.customCurves + summary.curveSequences
            summaryText.text = activity.getString(
                if (summary.hasCustomWallpaper) R.string.backup_current_data_summary_wallpaper
                else R.string.backup_current_data_summary,
                totalCurves,
                summary.beans,
                summary.shots,
            )
            summaryText.visibility = View.VISIBLE
        } else {
            summaryText.visibility = View.GONE
        }

        val lastAt = settings.latestSuccessfulBackupAtMs
        lastBackupText.text = if (lastAt != null) {
            activity.getString(R.string.backup_last_time, formatTimestamp(lastAt))
        } else {
            activity.getString(R.string.backup_last_time_never)
        }

        updatingAutoSwitch = true
        autoSwitch.isEnabled = !busy
        autoSwitch.isChecked = settings.autoEnabled && !permissionLost
        updatingAutoSwitch = false

        chooseFolderButton.isEnabled = !busy
        chooseFolderButton.setText(if (hasFolder) R.string.backup_auto_folder_change else R.string.backup_auto_folder_choose)
        folderValueText.text = when {
            !hasFolder -> activity.getString(R.string.backup_auto_folder_unset)
            permissionLost -> activity.getString(R.string.backup_auto_folder_permission_lost)
            else -> settings.folderLabel ?: settings.treeUri.orEmpty()
        }
        folderValueText.setTextColor(
            if (permissionLost) activity.getColor(R.color.mobile_danger) else style.muted,
        )

        intervalButton.isEnabled = !busy
        intervalButton.text = intervalLabel(settings.interval)

        val showAutoRunRow = hasFolder && !permissionLost
        autoRunRow.visibility = if (showAutoRunRow) View.VISIBLE else View.GONE
        if (showAutoRunRow) {
            autoStatusText.visibility = View.VISIBLE
            autoStatusText.text = when {
                settings.lastAutoOutcome == AppBackupOutcome.FAILED ->
                    activity.getString(R.string.backup_auto_status_failed, settings.lastAutoError ?: "IO")
                settings.lastAutoBackupAtMs != null ->
                    activity.getString(R.string.backup_auto_status_success, formatTimestamp(settings.lastAutoBackupAtMs))
                else -> activity.getString(R.string.backup_auto_status_pending)
            }
            autoStatusText.setTextColor(
                if (settings.lastAutoOutcome == AppBackupOutcome.FAILED) activity.getColor(R.color.mobile_danger)
                else style.muted,
            )
            runAutoNowButton.isEnabled = !busy
            runAutoNowButton.setText(
                if (state.operation == AppBackupOwner.Operation.AUTO_BACKING_UP) R.string.backup_auto_running
                else R.string.backup_auto_run_now,
            )
        }
    }

    private fun intervalLabel(interval: AppBackupInterval): String = when (interval) {
        AppBackupInterval.DAILY -> activity.getString(R.string.backup_auto_interval_daily)
        AppBackupInterval.EVERY_3_DAYS -> activity.getString(R.string.backup_auto_interval_every_3_days)
        AppBackupInterval.WEEKLY -> activity.getString(R.string.backup_auto_interval_weekly)
    }

    private fun formatTimestamp(epochMs: Long): String =
        timestampFormatter.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

    private fun showFeedback(message: String, error: Boolean) {
        feedbackText.text = message
        feedbackText.setTextColor(if (error) activity.getColor(R.color.mobile_danger) else style.ink)
        feedbackText.visibility = View.VISIBLE
    }

    private fun clearFeedback() {
        feedbackText.text = ""
        feedbackText.visibility = View.GONE
    }

    companion object {
        private val timestampFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
    }
}
