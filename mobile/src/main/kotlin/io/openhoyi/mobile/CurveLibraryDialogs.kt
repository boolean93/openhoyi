package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.widget.Toast

/** Records what the user was looking at, not an assignment to replay. */
internal class CurveLibraryDialogState {
    enum class Kind { PARAMETERS, SLOT_CHOOSER }

    private data class Open(
        val kind: Kind,
        val curveId: String,
        val draftRevision: String?,
        val window: AlertDialog,
    )

    private var open: Open? = null
    private var paused: Bundle? = null
    private var restoring: Bundle? = null
    val window: AlertDialog? get() = open?.window?.takeIf { it.isShowing }

    fun read(saved: Bundle?) {
        restoring = saved?.getBundle(STATE_KEY)
    }

    fun hasRestoreFor(item: CurveLibraryItem): Boolean = restoring?.getString("curveId") == item.id

    fun save(out: Bundle) {
        (snapshot() ?: paused ?: restoring)?.let { out.putBundle(STATE_KEY, it) }
    }

    fun pause() {
        // Fragment onPause may run before the platform requests saved state.
        paused = snapshot()
        dismissWindow()
    }

    fun clear() {
        paused = null
        restoring = null
        dismissWindow()
    }

    fun resume(
        context: Context,
        item: CurveLibraryItem?,
        library: CurveLibrary,
        onAssigned: (CurveLibraryItem, Int) -> Unit,
    ) {
        val saved = restoring
        restoring = null
        paused = null
        if (saved == null || item == null || saved.getString("curveId") != item.id) return
        val kind = Kind.entries.firstOrNull { it.name == saved.getString("kind") } ?: return
        if (kind == Kind.SLOT_CHOOSER && (!PresetSlots.canAssign(item, library) ||
                saved.getString("draftRevision") != draftRevision(item))) return
        show(context, kind, item, library, onAssigned = onAssigned)
        saved.getBundle("window")?.let { window?.onRestoreInstanceState(it) }
    }

    fun show(
        context: Context,
        kind: Kind,
        item: CurveLibraryItem,
        library: CurveLibrary,
        assignedSlot: Int? = null,
        onAssigned: (CurveLibraryItem, Int) -> Unit,
    ) {
        clear()
        val builder = when (kind) {
            Kind.PARAMETERS -> context.curveParametersDialog(item, library, assignedSlot)
            Kind.SLOT_CHOOSER -> context.curveSlotAssignmentDialog(item, library) { onAssigned(item, it) }
        }
        val window = AppDialog.show(builder.create())
        val revision = if (kind == Kind.SLOT_CHOOSER) draftRevision(item) else null
        open = Open(kind, item.id, revision, window)
        window.setOnDismissListener { if (open?.window === window) open = null }
    }

    private fun snapshot(): Bundle? = open?.takeIf { it.window.isShowing }?.let { current ->
        Bundle().apply {
            putString("kind", current.kind.name)
            putString("curveId", current.curveId)
            putString("draftRevision", current.draftRevision)
            putBundle("window", current.window.onSaveInstanceState())
        }
    }

    private fun dismissWindow() {
        val previous = open
        open = null
        previous?.window?.dismiss()
    }

    private fun draftRevision(item: CurveLibraryItem): String? = item.customDocument?.let {
        "${it.name}\n${CustomCurveFingerprint.of(it)}"
    } ?: item.sequenceDocument?.let {
        "${it.name}\n${CurveSequenceDocument.fingerprint(it)}"
    }

    companion object { private const val STATE_KEY = "curve_library_dialog" }
}

internal fun Context.curveUsageText(itemId: String): String =
    (applicationContext as MobileApplication).curveUsageResult.getOrNull()?.let {
        getString(R.string.curve_usage_count, it.stats(itemId).count).removePrefix(" · ")
    } ?: getString(R.string.curve_usage_unavailable)

internal fun Context.curveParameterSections(
    item: CurveLibraryItem,
    library: CurveLibrary,
    latestAssignedSlot: Int?,
): List<CurveDetailsText.Section> {
    val draft = item.customDocument
    val sequence = item.sequenceDocument
    val category = when {
        sequence != null -> CurveSequencePresentation.modeLabel(this, sequence)
        draft != null -> getString(R.string.profiles_category)
        else -> CurveCategoryFilter.display(this, item.category)
    }
    val compatibility = when {
        sequence != null -> CurveSequencePresentation.decompressionNotice(this, sequence)
        draft != null -> profileExecutionSummary(draft)
        item.factoryCurve == null && item.controlProfile == null -> getString(R.string.curve_unavailable)
        else -> null
    }
    val notes = listOfNotNull(
        compatibility,
        curveUsageText(item.id),
        latestAssignedSlot?.let { getString(R.string.curve_slot_assigned_latest, PresetSlots.label(it)) },
    )
    return CurveDetailsText(this).sections(item, library.canStart(item), category,
        draft?.let { profileConfigurationSummary(it) }, notes)
}

internal fun Context.curveParametersDialog(
    item: CurveLibraryItem,
    library: CurveLibrary,
    latestAssignedSlot: Int?,
): AlertDialog.Builder {
    val sections = curveParameterSections(item, library, latestAssignedSlot)
    val message = SpannableStringBuilder().apply {
        sections.forEachIndexed { index, section ->
            if (index > 0) append("\n\n")
            section.heading?.let {
                val start = length
                append(it)
                setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append('\n')
            }
            append(section.body)
        }
    }
    return AlertDialog.Builder(this)
        .setTitle(item.name)
        .setMessage(message)
        .setPositiveButton(android.R.string.ok, null)
}

internal fun Context.curveSlotAssignmentDialog(
    item: CurveLibraryItem,
    library: CurveLibrary,
    onAssigned: (Int) -> Unit,
): AlertDialog.Builder {
    val presets = getSharedPreferences("presets", Context.MODE_PRIVATE)
    val slots = PresetSlots.userFacing
    val choices = slots.map { slot ->
        val id = PresetSlots.curveId(slot, presets.getString(PresetSlots.key(slot), null), library)
        val bound = library.find(id)
        val name = when {
            id == PresetSlots.EMPTY -> getString(R.string.home_slot_unconfigured)
            bound == null -> getString(R.string.curve_slot_invalid)
            !library.canStart(bound) -> getString(R.string.curve_slot_named_unavailable, bound.name)
            else -> bound.name
        }
        getString(R.string.home_slot_curve, PresetSlots.label(slot), name)
    }
    return AlertDialog.Builder(this).setTitle(R.string.curve_choose_slot)
        .setNegativeButton(android.R.string.cancel, null)
        .setItems(choices.toTypedArray()) { _, index ->
            if (library.find(item.id) != item || !PresetSlots.canAssign(item, library)) {
                Toast.makeText(this, R.string.curve_slot_unavailable, Toast.LENGTH_LONG).show()
                return@setItems
            }
            val slot = slots.first + index
            presets.edit().putString(PresetSlots.key(slot), PresetSlots.bind(item.id)).apply()
            onAssigned(slot)
        }
}
