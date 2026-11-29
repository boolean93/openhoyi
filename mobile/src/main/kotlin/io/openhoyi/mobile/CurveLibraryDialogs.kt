package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.widget.Toast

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
    val category = if (draft != null) getString(R.string.profiles_category)
        else CurveCategoryFilter.display(this, item.category)
    val compatibility = when {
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
