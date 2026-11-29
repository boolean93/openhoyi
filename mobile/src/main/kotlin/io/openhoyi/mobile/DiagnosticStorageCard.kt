package io.openhoyi.mobile

import android.app.Activity
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/** Full-width maintenance action; storage details remain separate from the button. */
internal class DiagnosticStorageCard(private val activity: Activity, parent: LinearLayout, visual: SettingsVisualStyle, private val confirmClear: Boolean = false) {
    private val controller = (activity.application as MobileApplication).diagnosticStorage.controller
    private val style = visual.palette
    private val size = style.text(activity.getString(if (confirmClear) R.string.diagnostic_storage_calculating_short
        else R.string.diagnostic_storage_calculating), TaskProductVisualStyle.body,
        "product/settings/app/diagnostic-storage/size")
    private val action = visual.maintenanceAction(Button(activity), danger = confirmClear).apply {
        text = activity.getString(R.string.diagnostic_storage_clear)
        tag = "product/settings/app/diagnostic-storage/clear"
        setOnClickListener {
            if (!confirmClear) controller.clear()
            else AppDialog.styleShown(android.app.AlertDialog.Builder(activity)
                .setTitle(R.string.diagnostic_storage_clear)
                .setMessage(R.string.diagnostic_storage_scope)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.diagnostic_storage_clear) { _, _ ->
                    if (!controller.state.busy) controller.clear()
                }.show())
        }
    }
    private val result = style.text("", TaskProductVisualStyle.auxiliary, "product/settings/app/diagnostic-storage/result", true).apply {
        visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    var storageSummaryChanged: (String) -> Unit = {}
    private var observing = false
    private val observer: (DiagnosticStorageController.State) -> Unit = { render(it) }
    init {
        style.add(parent, size, 16)
        style.add(parent, action, 8)
        style.add(parent, style.text(activity.getString(R.string.diagnostic_storage_scope), TaskProductVisualStyle.auxiliary,
            "product/settings/app/diagnostic-storage/scope", true), 8)
        style.add(parent, result, 8)
    }
    private fun render(state: DiagnosticStorageController.State) {
        action.isEnabled = !state.busy
        action.setText(if (state.clearing && state.busy) R.string.diagnostic_storage_clearing else R.string.diagnostic_storage_clear)
        val amount = state.bytes?.let { Formatter.formatFileSize(activity, it) }
        val summary = when {
            state.busy && state.clearing -> activity.getString(R.string.diagnostic_storage_clearing)
            state.busy -> activity.getString(R.string.diagnostic_storage_calculating_short)
            amount == null -> activity.getString(R.string.diagnostic_storage_unavailable_short)
            else -> amount
        }
        size.text = when {
            confirmClear || state.busy && state.clearing -> summary
            state.busy -> activity.getString(R.string.diagnostic_storage_calculating)
            amount == null -> activity.getString(R.string.diagnostic_storage_unavailable)
            else -> activity.getString(R.string.diagnostic_storage_size, amount)
        }
        storageSummaryChanged(summary)
        val text = when {
            state.outcome == DiagnosticStorageController.Outcome.FAILED -> activity.getString(R.string.diagnostic_storage_failed)
            state.readFailed && !state.busy -> activity.getString(R.string.diagnostic_storage_read_failed)
            state.outcome == DiagnosticStorageController.Outcome.CLEARED -> activity.getString(R.string.diagnostic_storage_cleared)
            else -> ""
        }
        result.text = text
        result.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        result.setTextColor(if (state.readFailed || state.outcome == DiagnosticStorageController.Outcome.FAILED) activity.getColor(R.color.mobile_danger) else style.muted)
    }
    fun resume() {
        if (!observing) { observing = true; controller.observe(observer) }
        controller.refresh()
    }
    fun pause() { if (observing) controller.unobserve(observer); observing = false }
}
