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
            val isUserCustom = (item.customDocument != null && !item.isBuiltInAdvancedPreset) ||
                item.sequenceDocument?.isUserEditable == true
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
}
