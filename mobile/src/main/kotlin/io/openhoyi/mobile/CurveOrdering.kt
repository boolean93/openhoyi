package io.openhoyi.mobile

import java.text.Collator
import java.util.Locale

enum class CurveSortMode {
    RECENT,
    MOST_USED,
    NAME,
    MANUAL;

    companion object {
        fun restore(value: String?): CurveSortMode = entries.firstOrNull { it.name == value } ?: RECENT
    }
}

object CurveOrdering {
    fun recentUsed(items: List<CurveLibraryItem>, ledger: CurveUsageLedger, limit: Int): List<CurveLibraryItem> {
        require(limit > 0)
        return sort(items.filter { ledger.stats(it.id).lastUsedAtMs != null }, CurveSortMode.RECENT, ledger).take(limit)
    }

    /** Legacy 3-argument overload retained for existing tests and recent-use consumers. */
    fun sort(items: List<CurveLibraryItem>, mode: CurveSortMode, ledger: CurveUsageLedger): List<CurveLibraryItem> {
        if (mode == CurveSortMode.NAME) {
            return sortByName(items)
        }
        val stats = items.associate { it.id to ledger.stats(it.id) }
        val recency = compareByDescending<CurveLibraryItem> { stats.getValue(it.id).lastUsedAtMs ?: Long.MIN_VALUE }
        val order = if (mode == CurveSortMode.MOST_USED) {
            compareByDescending<CurveLibraryItem> { stats.getValue(it.id).count }.then(recency)
        } else {
            recency
        }
        return items.sortedWith(order.thenBy { it.id })
    }

    /**
     * Symmetric newest-first recency scores across both custom stores (`custom_curves_v1` and
     * `curve_sequences_v1`), neither of which persists creation timestamps.
     * The newest item in each store gets score 0, second-newest gets -1, etc., so a newly created
     * espresso curve is never permanently buried behind older pour-over sequences; ties fall
     * through to locale-aware name ordering.
     */
    internal fun customRecencyScores(
        customCurveIds: List<String>,
        sequenceIds: List<String>,
    ): Map<String, Int> {
        val scores = HashMap<String, Int>(customCurveIds.size + sequenceIds.size)
        val customLast = customCurveIds.lastIndex
        customCurveIds.forEachIndexed { idx, id -> scores[id] = -(customLast - idx) }
        val seqLast = sequenceIds.lastIndex
        sequenceIds.forEachIndexed { idx, id -> scores[id] = -(seqLast - idx) }
        return scores
    }

    /**
     * Full library ordering supporting:
     * - [CurveSortMode.MANUAL]: exact order within a custom group (from [manualOrder]).
     * - [CurveSortMode.NAME]: locale-aware alphabetical ordering.
     * - [CurveSortMode.RECENT] / [CurveSortMode.MOST_USED]: brewed curves first by usage ledger;
     *   unbrewed curves prioritize user custom/imported curves (newest-first via [customInsertionOrder]),
     *   followed by built-in curves sorted stably by name (never random UUID).
     */
    internal fun sortLibrary(
        items: List<CurveLibraryItem>,
        mode: CurveSortMode,
        ledger: CurveUsageLedger?,
        manualOrder: List<String>? = null,
        customInsertionOrder: Map<String, Int> = emptyMap(),
        locale: Locale = Locale.getDefault(),
    ): List<CurveLibraryItem> {
        if (items.size <= 1) return items
        if (mode == CurveSortMode.MANUAL && manualOrder != null) {
            val indexMap = HashMap<String, Int>(manualOrder.size * 2)
            manualOrder.forEachIndexed { idx, id -> indexMap.putIfAbsent(id, idx) }
            val nameCmp = nameComparator(locale)
            return items.sortedWith(
                compareBy<CurveLibraryItem> { indexMap[it.id] ?: Int.MAX_VALUE }
                    .then(nameCmp)
                    .thenBy { it.id },
            )
        }
        if (mode == CurveSortMode.NAME) {
            return sortByName(items, locale)
        }
        val stats = if (ledger != null) items.associate { it.id to ledger.stats(it.id) } else emptyMap()
        val nameCmp = nameComparator(locale)
        val unbrewedTieBreak = compareByDescending<CurveLibraryItem> { CurveTaxonomy.isUserCustom(it) }
            .thenByDescending { item ->
                if (CurveTaxonomy.isUserCustom(item)) customInsertionOrder[item.id] ?: Int.MIN_VALUE else Int.MIN_VALUE
            }
            .then(nameCmp)
            .thenBy { it.id }

        val recency = compareByDescending<CurveLibraryItem> { stats[it.id]?.lastUsedAtMs ?: Long.MIN_VALUE }
        val primary = if (mode == CurveSortMode.MOST_USED) {
            compareByDescending<CurveLibraryItem> { stats[it.id]?.count ?: 0L }.then(recency)
        } else {
            recency
        }
        return items.sortedWith(primary.then(unbrewedTieBreak))
    }

    private fun sortByName(items: List<CurveLibraryItem>, locale: Locale = Locale.getDefault()): List<CurveLibraryItem> =
        items.sortedWith(nameComparator(locale).thenBy { it.id })

    private fun nameComparator(locale: Locale): Comparator<CurveLibraryItem> {
        val collator = runCatching { Collator.getInstance(locale) }.getOrNull()
        return Comparator { a, b ->
            if (collator != null) {
                val cmp = collator.compare(a.name, b.name)
                if (cmp != 0) return@Comparator cmp
            }
            a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT))
        }
    }
}
