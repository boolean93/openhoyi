package io.openhoyi.mobile

/**
 * Pure-Kotlin render fingerprints used by top-level tab fragments to skip redundant view-tree
 * teardown/rebuilds on warm `onResume()` transitions while guaranteeing immediate refresh on any
 * underlying store, selection, filter, date, or configuration change.
 */
internal object TabRenderFingerprint {
    data class BeanTab(
        val inventoryAvailable: Boolean,
        val inventoryRevision: Long,
        val metadataRevision: Long,
        val journalRevision: Long,
        val libraryRevision: Long?,
        val showArchived: Boolean,
        val selectedBatchId: String?,
        val todayEpochDay: Long,
        val studio: Boolean,
        val localeTag: String,
        val fontScale: Float,
        val uiMode: Int,
        val defaultBeanId: String? = null,
        val defaultBeanDoseMg: Long? = null,
    )

    data class CurveTab(
        val libraryRevision: Long?,
        val customCurvesAvailable: Boolean,
        val sequencesAvailable: Boolean,
        val curveUsageRevision: Long?,
        val category: CurveCategoryFilter,
        val sortMode: CurveSortMode,
        val customOnly: Boolean,
        val query: String,
        val selectedCurveId: String?,
        val detailVisible: Boolean,
        val detailRequested: Boolean,
        val localeTag: String,
        val fontScale: Float,
        val uiMode: Int,
        val defaultBeanId: String? = null,
        val defaultBeanDoseMg: Long? = null,
        val activeGroupId: String? = null,
        val sourceFilter: CurveSourceFilter = CurveSourceFilter.ALL,
        val typeFilter: CurveTypeFilter = CurveTypeFilter.ALL,
        val roastFilters: Set<CurveRoastFilter> = emptySet(),
        val presetsFingerprint: String = "",
    )

    data class HistoryTab(
        val showJournal: Boolean,
        val historyAvailable: Boolean,
        val historyRevision: Long?,
        val journalAvailable: Boolean,
        val journalRevision: Long?,
        val beanMetadataRevision: Long?,
        val libraryRevision: Long?,
        val searchQuery: String,
        val filterBeanId: String?,
        val filterCurveId: String?,
        val filterNotesOnly: Boolean,
        val selectedId: String?,
        val localeTag: String,
        val fontScale: Float,
        val uiMode: Int,
        val defaultBeanId: String? = null,
        val defaultBeanDoseMg: Long? = null,
    )

    fun <T : Any> shouldSkipResumeRender(
        hasRenderedView: Boolean,
        lastRendered: T?,
        current: T,
    ): Boolean = hasRenderedView && lastRendered != null && lastRendered == current
}
