package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration

/** Owns read-only presentation and the identities captured by the visible card actions. */
internal class ExtractionRecipeDock(
    private val fragment: ExtractionFragment,
    context: Context,
    style: TaskProductVisualStyle,
    private val app: MobileApplication,
    private val host: ExtractionPageHost,
    showFullName: (String) -> Unit,
) {
    private val preference = ExtractionDockPreference(context)
    private val presetPreferences = context.getSharedPreferences("presets", Context.MODE_PRIVATE)
    private val binding = HomePresetBinding(style)
    private val library get() = app.curves
    private data class SlotVersion(val bindings: List<String?>, val revision: Long?)
    private data class SlotCard(val choice: LiveShortcutChoice, val display: HomePresetBinding.Slot)
    private var slotVersion: SlotVersion? = null
    private var cards = emptyList<SlotCard>()
    private var activeSlot: Int? = null
    private var slotsEnabled = false
    private var session: LiveShortcutSession<MobileService>? = null
    private val portrait = context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    val grid = HomePresetGrid(context, style, portrait,
        TaskLayoutPolicy.compactHome(context.resources.configuration.screenHeightDp, portrait),
        tagPrefix = "product/extraction/dock",
        includeLever = false,
        onSlotClick = ::openSlot, onNameLongClick = showFullName,
    ).apply { tag = "product/extraction/preset-dock" }

    fun invalidate() {
        slotVersion = null
        session = null
    }

    fun present(available: Boolean, selectedId: String?, selectedSlot: Int): Boolean {
        if (!available || !preference.enabled || !host.extractionDockAllowed(fragment)) {
            session = null
            return false
        }

        val version = SlotVersion(PresetSlots.userFacing.map { presetPreferences.getString(PresetSlots.key(it), null) },
            app.customCurvesResult.getOrNull()?.revision)
        val slotsChanged = slotVersion != version
        if (slotsChanged) {
            val freshScale = CurveStageParameters.SharedScale.from(library.items)
            cards = host.liveShortcutChoices().map { choice ->
                SlotCard(choice, binding.describeSlot(choice.slot, choice.curveId, choice.item, library, freshScale))
            }
            slotVersion = version
        }

        session = host.liveShortcutSession(fragment)
        val offlinePreview = session == null
        val enabled = true
        val nextActiveSlot = selectedId?.let { id ->
            val matches = cards.filter { it.choice.item?.id == id }
            (matches.firstOrNull { it.choice.slot == selectedSlot } ?: matches.firstOrNull())?.choice?.slot
        }
        if (slotsChanged || activeSlot != nextActiveSlot || slotsEnabled != enabled) {
            activeSlot = nextActiveSlot
            slotsEnabled = enabled
            cards.forEach { card ->
                val choice = card.choice
                val slotClickable = choice.route != null || choice.curveId == PresetSlots.EMPTY
                binding.bindSlot(grid.visuals[choice.slot], card.display, activeSlot == choice.slot, slotClickable)
            }
        }
        return true
    }

    private fun openSlot(slot: Int) {
        if (!grid.isShown || slot == 0) return
        val shownCard = cards.firstOrNull { it.choice.slot == slot } ?: return
        val shownSession = session
        if (shownCard.choice.curveId == PresetSlots.EMPTY) {
            host.openOfflineExtractionDockSlot(fragment, shownCard.choice)
            return
        }
        if (shownSession == null) {
            host.openOfflineExtractionDockSlot(fragment, shownCard.choice)
            return
        }
        host.openExtractionDockSlot(fragment, shownSession, shownCard.choice)
    }
}
