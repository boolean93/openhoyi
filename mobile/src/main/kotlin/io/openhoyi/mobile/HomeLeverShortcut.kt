package io.openhoyi.mobile

/** Pure visibility and tap decision for Home slot 0 (lever recipe). */
internal object HomeLeverShortcut {
    sealed interface TapAction {
        /** Open the existing details/acknowledgement dialog (UNKNOWN state, or fallback when recipe is unavailable). */
        data class OpenDetails(val unavailableMessageRes: Int? = null) : TapAction
        /** Blocked by an in-flight or another-device unresolved lever write. */
        data class Blocked(val messageRes: Int) : TapAction
        /** No connected lever device or no sent record to launch. */
        data object Ignore : TapAction
        /** Launch the current library curve for the last SENT lever snapshot via wire slot 7. */
        data class Launch(
            val address: String,
            val record: MachineLeverRecipeStore.Record,
            val item: CurveLibraryItem,
        ) : TapAction
    }

    fun isUnacknowledgedUnknown(attempt: MachineLeverRecipeStore.Record?): Boolean =
        attempt?.state == MachineLeverRecipeStore.State.UNKNOWN && !attempt.acknowledged

    fun isVisible(
        record: MachineLeverRecipeStore.Record?,
        attempt: MachineLeverRecipeStore.Record?,
    ): Boolean = record != null || isUnacknowledgedUnknown(attempt)

    fun decideTap(
        address: String?,
        store: MachineLeverRecipeStore,
        library: CurveLibrary,
    ): TapAction {
        if (address == null) return TapAction.Ignore
        val attempt = store.attemptFor(address)
        val record = store.recordFor(address)
        // Always keep the details dialog reachable for visible UNKNOWN attempts:
        // - Unacknowledged UNKNOWN must present the acknowledgement button to lift the safety block.
        // - Acknowledged UNKNOWN with a prior SENT still renders "待核对" on the tile rather than a curve name.
        if (attempt?.state == MachineLeverRecipeStore.State.UNKNOWN) {
            return if (record != null || !attempt.acknowledged) TapAction.OpenDetails() else TapAction.Ignore
        }
        if (store.blocked) {
            return TapAction.Blocked(if (store.active) R.string.lever_sending else R.string.lever_unresolved)
        }
        if (record == null) return TapAction.Ignore
        val item = library.find(record.snapshot.curveId)
        if (item == null || !library.canStart(item)) {
            return TapAction.OpenDetails(unavailableMessageRes = R.string.curve_slot_unavailable)
        }
        return TapAction.Launch(address = address, record = record, item = item)
    }
}
