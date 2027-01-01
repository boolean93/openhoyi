package io.openhoyi.mobile

import android.view.View
import android.widget.TextView

/** Recipe presentation shared by the Home row and the between-cup extraction dock. */
internal class HomePresetBinding(private val style: TaskProductVisualStyle) {
    private val context get() = style.context

    data class Slot(
        val name: String,
        val listLabel: String,
        val unavailable: Boolean,
        val homeEnabled: Boolean,
        val thumbnail: HomePresetPreview?,
    )

    fun describeSlot(
        slot: Int,
        id: String,
        item: CurveLibraryItem?,
        library: CurveLibrary,
        scale: CurveStageParameters.SharedScale,
    ): Slot {
        val empty = id == PresetSlots.EMPTY
        val canStart = item?.let(library::canStart) == true
        val unavailable = (id.startsWith("draft-") || AdvancedCurveProfile.isPresetId(id) || CurveSequenceDocument.isSequenceId(id)) && !canStart
        val fallback = when {
            empty -> context.getString(R.string.curve_slot_choose)
            unavailable -> context.getString(R.string.curve_slot_invalid)
            else -> null
        }
        val name = fallback ?: HomePresetName.resolve(
            item?.customDocument?.name ?: item?.sequenceDocument?.name, item?.name, context.getString(R.string.home_slot_unconfigured))
        val listLabel = context.getString(R.string.home_slot_curve, PresetSlots.label(slot),
            fallback ?: item?.name ?: id)
        return Slot(name, listLabel, unavailable, empty || unavailable || canStart, HomePresetPreview.from(item, scale))
    }

    fun bindSlot(tile: HomePresetGrid.Visual, slot: Slot, selected: Boolean, enabled: Boolean) {
        tile.button.describe("${tile.label.text} · ${slot.name}")
        tile.button.isSelected = selected
        tile.button.isEnabled = enabled
        tile.name.show(slot.name)
        tile.name.setTextColor(if (!slot.unavailable && enabled) style.ink else style.muted)
        tile.sparkline.showPreview(slot.thumbnail?.preview, slot.thumbnail?.scale)
    }

    fun bindLever(
        tile: HomePresetGrid.Visual,
        record: MachineLeverRecipeStore.Record?,
        attempt: MachineLeverRecipeStore.Record?,
    ) {
        val unknown = attempt?.state == MachineLeverRecipeStore.State.UNKNOWN
        val name = when {
            unknown -> context.getString(R.string.lever_unknown_short)
            record != null -> record.snapshot.name
            else -> context.getString(R.string.lever_empty)
        }
        tile.name.show(name)
        tile.button.describe("${context.getString(R.string.lever_title)} · ${context.getString(R.string.lever_recent)} · $name")
        val preview = if (unknown) null else record?.snapshot?.frameHex?.let(MachineLeverRecipePreview::from)
        tile.sparkline.showPreview(preview)
        // Uncertain or old-device frames must not leave a hidden, reusable preview.
        if (preview == null) {
            val empty = CurveStageParameters.Preview(emptyList())
            if (tile.sparkline.preview != empty) tile.sparkline.preview = empty
        }
    }

    fun bindPrevious(tile: HomePresetGrid.Visual, state: HomeLastCurve, scale: CurveStageParameters.SharedScale?) {
        val ready = state as? HomeLastCurve.Ready
        val name = when (state) {
            HomeLastCurve.Empty -> context.getString(R.string.task_brew_usage_empty)
            HomeLastCurve.DataUnavailable -> context.getString(R.string.task_brew_usage_unavailable)
            is HomeLastCurve.Unavailable -> context.getString(if (state.reason == HomeLastCurve.Reason.MUTABLE_DRAFT)
                R.string.home_last_draft_changed else R.string.home_last_unavailable)
            is HomeLastCurve.Ready -> state.item.name
        }
        tile.label.show(context.getString(if (ready == null) R.string.home_shortcut_last else R.string.home_shortcut_previous))
        tile.name.show(name)
        tile.name.setTextColor(if (ready == null) style.muted else style.ink)
        tile.sparkline.showPreview(ready?.preview, scale)
        val action = context.getString(if (ready == null) R.string.home_curve_select else R.string.home_last_reuse)
        tile.button.describe("${tile.label.text} · $name · $action")
    }

    private fun View.describe(value: String) {
        if (contentDescription?.toString() != value) contentDescription = value
    }

    private fun TextView.show(value: String) {
        if (text.toString() != value) text = value
    }

    private fun CurveLibrarySparklineView.showPreview(
        value: CurveStageParameters.Preview?,
        sharedScale: CurveStageParameters.SharedScale? = null,
    ) {
        val wantedVisibility = if (value == null) View.GONE else View.VISIBLE
        if (visibility != wantedVisibility) visibility = wantedVisibility
        if (value != null && preview != value) preview = value
        if (value != null && sharedScale != null && scale != sharedScale) scale = sharedScale
    }
}
