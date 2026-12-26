package io.openhoyi.mobile

import android.app.AlertDialog

/** Shared soft confirmation dialogs for P0-3 cross-page preheat conflict resolution. */
internal object StudioPreheatConfirmDialogs {
    fun confirmBoilerChange(
        activity: ThemedActivity,
        targetC: Int,
        curveName: String?,
        onKeep: () -> Unit = {},
        onStopAndChange: () -> Unit,
    ): AlertDialog {
        val message = if (!curveName.isNullOrBlank()) {
            activity.getString(R.string.preheat_confirm_boiler_named, curveName, targetC)
        } else {
            activity.getString(R.string.preheat_confirm_boiler_unnamed, targetC)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.preheat_confirm_boiler_title)
            .setMessage(message)
            .setNegativeButton(R.string.preheat_confirm_keep) { _, _ -> onKeep() }
            .setPositiveButton(R.string.preheat_confirm_stop_and_change) { _, _ -> onStopAndChange() }
            .setOnCancelListener { onKeep() }
            .create()
        return AppDialog.show(dialog)
    }

    fun confirmSleep(
        activity: ThemedActivity,
        targetC: Int,
        onStopAndSleep: () -> Unit,
    ): AlertDialog {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.preheat_confirm_sleep_title)
            .setMessage(activity.getString(R.string.preheat_confirm_sleep_message, targetC))
            .setNegativeButton(R.string.preheat_confirm_keep, null)
            .setPositiveButton(R.string.preheat_confirm_stop_and_sleep) { _, _ -> onStopAndSleep() }
            .create()
        return AppDialog.show(dialog)
    }
}
