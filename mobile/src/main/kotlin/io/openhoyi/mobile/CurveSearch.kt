package io.openhoyi.mobile

import java.util.Locale

/** Local library search never changes a curve's wire eligibility. */
object CurveSearch {
    internal fun filtersToReveal(item: CurveLibraryItem, category: CurveCategoryFilter, query: String):
        Pair<CurveCategoryFilter, String> {
        val items = listOf(item)
        val visibleCategory = category.takeIf { filter(items, it, "").isNotEmpty() } ?: CurveCategoryFilter.ALL
        val visibleQuery = query.takeIf { filter(items, CurveCategoryFilter.ALL, it).isNotEmpty() }.orEmpty()
        return visibleCategory to visibleQuery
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
