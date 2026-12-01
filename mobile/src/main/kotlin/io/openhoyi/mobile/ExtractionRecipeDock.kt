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
    private var scale: CurveStageParameters.SharedScale? = null
    private var lastTrace: String? = null
    private var activeSlot: Int? = null
    private var slotsEnabled = false
    private var last: ExtractionDockLast? = null
    private var lever: ExtractionDockLever? = null
    private var session: LiveShortcutSession<MobileService>? = null
    private val portrait = context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    val grid = HomePresetGrid(context, style, portrait,
        TaskLayoutPolicy.compactHome(context.resources.configuration.screenHeightDp, portrait),
        tagPrefix = "product/extraction/dock",
        onSlotClick = ::selectSlot, onNameLongClick = showFullName, onLastClick = ::selectLast,
    ).apply { tag = "product/extraction/preset-dock" }

    fun invalidate() {
        slotVersion = null
        last = null
        session = null
    }

    fun present(available: Boolean, selectedId: String?, selectedSlot: Int, traceId: String?): Boolean {
        if (!available || !preference.enabled || !host.extractionDockAllowed(fragment)) {
            session = null
            last = null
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
            scale = freshScale
            last = null
        }

        if (last == null || lastTrace != traceId) {
            val shown = host.extractionDockLast()
            binding.bindPrevious(grid.last, shown.state, requireNotNull(scale))
            last = shown
            lastTrace = traceId
        }

        val currentLever = host.extractionDockLever()
        if (currentLever != lever) {
            grid.showSlots(currentLever != null)
            binding.bindLever(grid.visuals.first(), currentLever?.record, currentLever?.attempt)
            lever = currentLever
        }

        session = host.liveShortcutSession(fragment)
        val enabled = session != null
        val nextActiveSlot = selectedId?.let { id ->
            val matches = cards.filter { it.choice.item?.id == id }
            (matches.firstOrNull { it.choice.slot == selectedSlot } ?: matches.firstOrNull())?.choice?.slot
        }
        if (slotsChanged || activeSlot != nextActiveSlot || slotsEnabled != enabled) {
            activeSlot = nextActiveSlot
            slotsEnabled = enabled
            cards.forEach { card ->
                val choice = card.choice
                binding.bindSlot(grid.visuals[choice.slot], card.display, activeSlot == choice.slot, enabled && choice.route != null)
            }
        }
        grid.last.button.isEnabled = enabled && last?.state is HomeLastCurve.Ready
        return true
    }

    private fun selectSlot(slot: Int) {
        if (!grid.isShown) return
        if (slot == 0) {
            lever?.let { host.openExtractionDockLever(fragment, it) }
            return
        }
        val shownSession = session ?: return
        val shownCard = cards.firstOrNull { it.choice.slot == slot } ?: return
        host.selectExtractionDockSlot(fragment, shownSession, shownCard.choice)
    }

    private fun selectLast() {
        if (!grid.isShown) return
        val shownSession = session ?: return
        val shown = last ?: return
        host.selectExtractionDockLast(fragment, shownSession, shown)
    }
}
