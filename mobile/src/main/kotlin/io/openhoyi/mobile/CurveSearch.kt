package io.openhoyi.mobile

import java.util.Locale

/** Local library search never changes a curve's wire eligibility. */
object CurveSearch {
    internal data class RevealFilters(
        val category: CurveCategoryFilter,
        val query: String,
        val customOnly: Boolean,
    )

    internal fun filtersToReveal(item: CurveLibraryItem, category: CurveCategoryFilter, query: String):
        Pair<CurveCategoryFilter, String> {
        val revealed = filtersToReveal(item, category, query, customOnly = false)
        return revealed.category to revealed.query
    }

    internal fun filtersToReveal(
        item: CurveLibraryItem,
        category: CurveCategoryFilter,
        query: String,
        customOnly: Boolean,
    ): RevealFilters {
        val items = listOf(item)
        val visibleCustomOnly = customOnly && filter(items, CurveCategoryFilter.ALL, "", customOnly = true).isNotEmpty()
        val visibleCategory = category.takeIf { filter(items, it, "", visibleCustomOnly).isNotEmpty() }
            ?: CurveCategoryFilter.ALL
        val visibleQuery = query.takeIf { filter(items, CurveCategoryFilter.ALL, it, visibleCustomOnly).isNotEmpty() }.orEmpty()
        return RevealFilters(visibleCategory, visibleQuery, visibleCustomOnly)
    }

    fun filter(items: List<CurveLibraryItem>, category: CurveCategoryFilter, query: String, customOnly: Boolean = false): List<CurveLibraryItem> =
        filter(items, category.legacyKey, query, customOnly)

    fun filter(items: List<CurveLibraryItem>, category: String, query: String, customOnly: Boolean = false): List<CurveLibraryItem> {
        val needle = query.trim().lowercase(Locale.ROOT)
        return items.filter { item ->
            val isUserCustom = CurveTaxonomy.isUserCustom(item)
            val matchesCategory = when (category) {
                CurveCategoryFilter.ALL.legacyKey -> true
                CurveCategoryFilter.ADVANCED.legacyKey -> item.isAdvancedCurve
                else -> item.category == category
            }
            (!customOnly || isUserCustom) &&
                matchesCategory &&
                (needle.isEmpty() || item.name.lowercase(Locale.ROOT).contains(needle) ||
                    item.id.lowercase(Locale.ROOT).contains(needle))
        }
    }

    /**
     * Full orthogonal 4-dimension filter + custom group membership + expanded search
     * (name, ID, recipe notes/tips, roast label, and custom group names).
     */
    internal fun filter(
        items: List<CurveLibraryItem>,
        state: CurveLibraryFilterState,
        query: String,
        groupStore: CurveGroupStore? = null,
        extraRoastLabels: (CurveRoastFilter) -> String = { it.legacyKey },
    ): List<CurveLibraryItem> {
        val groupMemberSet: Set<String>? = state.activeGroupId?.let { gid ->
            groupStore?.findGroup(gid)?.curveIds?.toHashSet() ?: emptySet()
        }
        val needle = query.trim().lowercase(Locale.ROOT)
        return items.filter { item ->
            if (groupMemberSet != null && item.id !in groupMemberSet) return@filter false
            val userCustom = CurveTaxonomy.isUserCustom(item)
            when (state.source) {
                CurveSourceFilter.ALL -> Unit
                CurveSourceFilter.CUSTOM -> if (!userCustom) return@filter false
                CurveSourceFilter.BUILTIN -> if (userCustom) return@filter false
            }
            if (state.type != CurveTypeFilter.ALL && CurveTaxonomy.itemType(item) != state.type) {
                return@filter false
            }
            if (state.roasts.isNotEmpty() && CurveTaxonomy.effectiveRoast(item) !in state.roasts) {
                return@filter false
            }
            if (needle.isNotEmpty() && !matchesQueryNormalized(item, needle, groupStore, extraRoastLabels)) {
                return@filter false
            }
            true
        }
    }

    internal fun matchesQuery(
        item: CurveLibraryItem,
        query: String,
        groupStore: CurveGroupStore? = null,
        extraRoastLabels: (CurveRoastFilter) -> String = { it.legacyKey },
    ): Boolean {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return true
        return matchesQueryNormalized(item, needle, groupStore, extraRoastLabels)
    }

    private fun matchesQueryNormalized(
        item: CurveLibraryItem,
        needle: String,
        groupStore: CurveGroupStore?,
        extraRoastLabels: (CurveRoastFilter) -> String,
    ): Boolean {
        if (item.name.lowercase(Locale.ROOT).contains(needle)) return true
        if (item.id.lowercase(Locale.ROOT).contains(needle)) return true
        val roast = CurveTaxonomy.effectiveRoast(item)
        if (roast.legacyKey.lowercase(Locale.ROOT).contains(needle)) return true
        if (extraRoastLabels(roast).lowercase(Locale.ROOT).contains(needle)) return true
        val notes = CurveTaxonomy.searchableNotes(item)
        if (notes.isNotEmpty() && notes.lowercase(Locale.ROOT).contains(needle)) return true
        if (groupStore != null) {
            val groupNames = groupStore.groupNamesForCurve(item.id)
            if (groupNames.any { it.lowercase(Locale.ROOT).contains(needle) }) return true
        }
        return false
    }
}
