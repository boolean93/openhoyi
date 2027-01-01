package io.openhoyi.mobile

/** Local shortcuts, not writes to the machine's stored recipes. */
object PresetSlots {
    /** Slots offered by the UI; the fifth persisted/wire slot remains compatible. */
    internal val userFacing = 1..4
    internal fun label(slot: Int): String {
        require(slot in userFacing)
        return ('A' + slot - 1).toString()
    }
    const val EMPTY = "empty"
    fun bind(id: String): String = if (id.startsWith("draft-") || CurveSequenceDocument.isUserId(id))
        id + "#" + java.util.UUID.randomUUID().toString() else id
    const val EXTRA_SLOT = "io.openhoyi.mobile.PRESET_SLOT"
    fun requireSlot(slot: Int) { require(slot in 1..5) }
    fun key(slot: Int): String { requireSlot(slot); return "slot_$slot" }
    fun curveId(slot: Int, stored: String?, library: CurveLibrary? = null): String {
        requireSlot(slot)
        val binding = library?.presetBinding(slot, stored) ?: stored
        val value = binding?.substringBefore("#")
        if (value == EMPTY) return EMPTY
        // Preserve even a missing draft reference. It must never become another recipe.
        return value?.takeIf {
            it.startsWith("draft-") || AdvancedCurveProfile.isPresetId(it) ||
                CurveSequenceDocument.isSequenceId(it) ||
                it.matches(Regex("factory-v3-(00[1-9]|0[1-9][0-9]|100)"))
        } ?: "factory-v3-00$slot"
    }
    sealed class Route {
        data class Ready(val curveId: String, val wireSlot: Int, val selectCurve: Boolean) : Route()
        object Missing : Route()
        object Unavailable : Route()
    }
    fun route(slot: Int, stored: String?, library: CurveLibrary): Route {
        val id = curveId(slot, stored, library)
        if (id == EMPTY) return Route.Missing
        if (CurveSequenceDocument.isSequenceId(id)) {
            val item = library.find(id) ?: return Route.Missing
            if (item.sequenceDocument == null || !library.canStart(item)) return Route.Unavailable
            return Route.Ready(id, 7, true)
        }
        // Keep the original factory route, including its existing start-time guards.
        if (!id.startsWith("draft-") && !AdvancedCurveProfile.isPresetId(id)) return Route.Ready(id, slot, false)
        val item = library.find(id) ?: return Route.Missing
        if (item.customDocument == null || !library.canStart(item)) return Route.Unavailable
        return Route.Ready(id, 7, true)
    }
    fun canAssign(item: CurveLibraryItem, library: CurveLibrary): Boolean =
        (item.factoryCurve != null || item.customDocument != null || item.sequenceDocument != null) && library.canStart(item)
}
