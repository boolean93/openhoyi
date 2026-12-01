package io.openhoyi.mobile

/** The same ExtractionFragment can be owned by the shell or a passive task-stack host. */
internal interface ExtractionPageHost {
    val observeOnly: Boolean
    val allowAutomaticPermissionPrompt: Boolean get() = !observeOnly
    fun visibleService(candidate: MobileService?): MobileService? = candidate
    fun hidesRetainedCup(owner: MobileService?): Boolean = false
    fun observeService(observer: (MobileService?) -> Unit)
    fun removeServiceObserver(observer: (MobileService?) -> Unit)
    fun select(destination: TaskDestination) {}
    fun revokeShortcutStart() {}
    fun liveShortcutChoices(): List<LiveShortcutChoice> = emptyList()
    fun liveShortcutSession(fragment: ExtractionFragment): LiveShortcutSession<MobileService>? = null
    fun liveShortcutBlock(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>? = null): String? = null
    fun openLiveShortcut(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>, choice: LiveShortcutChoice) {}
    fun extractionDockAllowed(fragment: ExtractionFragment): Boolean = false
    fun extractionDockLast(): ExtractionDockLast = ExtractionDockLast(HomeLastCurve.DataUnavailable, null)
    fun extractionDockLever(): ExtractionDockLever? = null
    fun selectExtractionDockSlot(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>, choice: LiveShortcutChoice) {}
    fun selectExtractionDockLast(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>, shown: ExtractionDockLast) {}
    fun openExtractionDockLever(fragment: ExtractionFragment, shown: ExtractionDockLever) {}
}

/** Displayed history state and the exact ledger/history identities used to resolve it. */
internal data class ExtractionDockLast(val state: HomeLastCurve, val reference: HomeLastCurve.Reference?)

/** Read-only local transmission record, scoped to the device session that supplied it. */
internal data class ExtractionDockLever(
    val address: String,
    val record: MachineLeverRecipeStore.Record,
    val attempt: MachineLeverRecipeStore.Record?,
    private val deviceIdentity: Any?,
    private val serviceRevision: Long,
)
