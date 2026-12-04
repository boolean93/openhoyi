package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast

internal class PendingCurveDeletionState(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 6_000L
    }

    var curve: CustomCurveStore.Deletion? = null
        private set
    var sequence: CurveSequenceStore.Deletion? = null
        private set
    private var expiresAtMs: Long = 0L

    fun recordCurve(deletion: CustomCurveStore.Deletion) {
        sequence = null
        curve = deletion
        expiresAtMs = clock() + timeoutMs
    }

    fun recordSequence(deletion: CurveSequenceStore.Deletion) {
        curve = null
        sequence = deletion
        expiresAtMs = clock() + timeoutMs
    }

    fun clear() {
        curve = null
        sequence = null
        expiresAtMs = 0L
    }

    /** Clears expired state and returns remaining milliseconds, or null when nothing is pending. */
    fun remainingMs(): Long? {
        if (curve == null && sequence == null) return null
        val remaining = expiresAtMs - clock()
        if (remaining <= 0L) {
            clear()
            return null
        }
        return remaining
    }
}

/** A local timed undo row survives brief navigation/rotation through the process owner, without a recycle-bin UI. */
internal class CurveDeletionUi(private val activity: Activity, parent: LinearLayout, private val changed: () -> Unit) {
    private val app get() = activity.application as MobileApplication
    private var dialog: AlertDialog? = null
    private val style = TaskProductVisualStyle(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { refresh() }
    private val row = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        tag = "curve-delete-undo"
        visibility = View.GONE
        background = style.shape(style.surface, outline = true, radius = 12)
        keepOwnBackdropTreatment()
        setPaddingRelative(style.dp(12), style.dp(4), style.dp(4), style.dp(4))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    init {
        parent.addView(row, 0, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
        row.addView(style.text(activity.getString(R.string.curve_deleted), TaskProductVisualStyle.auxiliary).apply {
            maxLines = 2
            setPaddingRelative(0, style.dp(8), style.dp(8), style.dp(8))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Button(activity).apply {
            text = activity.getString(R.string.curve_delete_undo)
            tag = "curve-delete-undo-action"
            style.button(this)
            setOnClickListener {
                val seqDeletion = app.pendingCurveDeletionState.sequence
                if (seqDeletion != null) {
                    val result = runCatching { app.curveSequencesResult.getOrThrow().undo(seqDeletion) }
                    if (result.getOrNull() == true) {
                        app.clearPendingDeletion()
                        changed()
                    } else {
                        if (result.getOrNull() == false) app.clearPendingDeletion()
                        toast(R.string.curve_delete_undo_failed)
                    }
                    refresh()
                    return@setOnClickListener
                }
                val deletion = app.pendingCurveDeletionState.curve ?: return@setOnClickListener
                val result = runCatching { app.customCurvesResult.getOrThrow().undo(deletion) }
                if (result.getOrNull() == true) {
                    app.clearPendingDeletion()
                    changed()
                } else {
                    if (result.getOrNull() == false) app.clearPendingDeletion()
                    toast(R.string.curve_delete_undo_failed)
                }
                refresh()
            }
        }, LinearLayout.LayoutParams(-2, -2))
        row.addView(Button(activity).apply {
            text = "×"
            tag = "curve-delete-undo-dismiss"
            style.button(this)
            setTextColor(style.muted)
            contentDescription = activity.getString(R.string.auto_preheat_dismiss)
            tooltipText = activity.getString(R.string.auto_preheat_dismiss)
            setOnClickListener {
                app.clearPendingDeletion()
                refresh()
            }
        }, LinearLayout.LayoutParams(-2, -2))
        row.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = refresh()
            override fun onViewDetachedFromWindow(v: View) = handler.removeCallbacks(expire)
        })
        refresh()
    }
    fun refresh() {
        handler.removeCallbacks(expire)
        val remaining = app.pendingDeletionRemainingMs()
        if (remaining == null) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        if (row.isAttachedToWindow) handler.postDelayed(expire, remaining)
    }
    fun pause() {
        handler.removeCallbacks(expire)
        dialog?.dismiss()
        dialog = null
    }
    fun confirm(item: CurveLibraryItem) {
        val isCustomCurve = item.customDocument != null
        val isUserSequence = item.sequenceDocument?.isUserEditable == true
        if ((!isCustomCurve && !isUserSequence) || app.curves.find(item.id) != item) return
        if (app.curveDeletionGuards.values.any { it(item.id) }) { toast(R.string.curve_delete_in_use); return }
        val prefs = activity.getSharedPreferences("presets", Activity.MODE_PRIVATE)
        val hasSlots = (1..5).any { slot -> PresetSlots.curveId(slot,
            prefs.getString(PresetSlots.key(slot), null), app.curves) == item.id }
        val message = activity.getString(R.string.curve_delete_confirm, item.name) +
            if (hasSlots) "\n" + activity.getString(R.string.curve_delete_slots) else ""
        dialog?.dismiss()
        dialog = null
        dialog = AppDialog.confirm(activity, activity.getString(R.string.curve_delete), message,
            AppDialog.Action(activity.getString(R.string.curve_delete), danger = true) {
                // Recheck at commit time: a confirmation dialog grants no stale execution permission.
                if (app.curveDeletionGuards.values.any { it(item.id) }) toast(R.string.curve_delete_in_use)
                else if (runCatching {
                        if (isUserSequence) app.deleteSequence(item) else app.deleteCurve(item)
                    }.isSuccess) {
                    changed()
                    refresh()
                } else toast(R.string.curve_delete_failed)
            })
    }
    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
