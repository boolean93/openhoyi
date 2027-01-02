package io.openhoyi.mobile

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale

internal enum class CurveSourceFilter {
    ALL,
    CUSTOM,
    BUILTIN;

    companion object {
        fun restore(raw: String?): CurveSourceFilter =
            entries.firstOrNull { it.name == raw } ?: ALL
    }
}

internal enum class CurveTypeFilter {
    ALL,
    CLASSIC,
    ADVANCED,
    SEQUENCE;

    companion object {
        fun restore(raw: String?): CurveTypeFilter =
            entries.firstOrNull { it.name == raw } ?: ALL
    }
}

internal enum class CurveRoastFilter(val legacyKey: String, private val labelRes: Int) {
    DARK("深烘", R.string.curve_category_dark),
    MEDIUM("中烘", R.string.curve_category_medium),
    LIGHT("浅烘", R.string.curve_category_light),
    SUPER("超萃", R.string.curve_category_super),
    UNCATEGORIZED("未分类", R.string.curve_filter_roast_uncategorized);

    fun label(context: Context): String = context.getString(labelRes)

    companion object {
        val displayOrder: List<CurveRoastFilter> = listOf(LIGHT, MEDIUM, DARK, SUPER, UNCATEGORIZED)

        fun fromLegacyKey(raw: String?): CurveRoastFilter? = when (raw) {
            "深烘", "dark" -> DARK
            "中烘", "medium" -> MEDIUM
            "浅烘", "light" -> LIGHT
            "超萃", "super" -> SUPER
            else -> null
        }

        fun restoreSet(raw: String?): Set<CurveRoastFilter> {
            if (raw.isNullOrBlank()) return emptySet()
            val out = linkedSetOf<CurveRoastFilter>()
            raw.split(',').forEach { token ->
                entries.firstOrNull { it.name == token.trim() }?.let { out += it }
            }
            return out
        }

        fun encodeSet(values: Set<CurveRoastFilter>): String =
            values.joinToString(",") { it.name }
    }
}

/** Two-character system shortcuts displayed on the right side of Row 2 rail. */
internal enum class CurveRailShortcut(
    val shortLabelRes: Int,
    val roast: CurveRoastFilter? = null,
    val type: CurveTypeFilter? = null,
) {
    DARK(R.string.curve_category_dark, roast = CurveRoastFilter.DARK),
    MEDIUM(R.string.curve_category_medium, roast = CurveRoastFilter.MEDIUM),
    LIGHT(R.string.curve_category_light, roast = CurveRoastFilter.LIGHT),
    SUPER(R.string.curve_category_super, roast = CurveRoastFilter.SUPER),
    ADVANCED(R.string.curve_rail_advanced_short, type = CurveTypeFilter.ADVANCED),
    SEQUENCE(R.string.curve_rail_sequence_short, type = CurveTypeFilter.SEQUENCE);

    fun label(context: Context): String = context.getString(shortLabelRes)
}

/**
 * Pure taxonomy and display-label resolver shared across Curve List, Detail Hero,
 * Search, Filter Sheet, and Bean Curve Picker.
 */
internal object CurveTaxonomy {
    private val BUILT_IN_SEQUENCE_ROAST: Map<String, CurveRoastFilter> = mapOf(
        CurveSequenceCatalog.Preset.LIGHT_FIVE.id to CurveRoastFilter.LIGHT,
        CurveSequenceCatalog.Preset.HYBRID_TEMP_DROP.id to CurveRoastFilter.MEDIUM,
        CurveSequenceCatalog.Preset.KASUYA_TEN_POUR.id to CurveRoastFilter.DARK,
        CurveSequenceCatalog.Preset.DARK_GENTLE.id to CurveRoastFilter.DARK,
        CurveSequenceCatalog.Preset.FAST_THREE.id to CurveRoastFilter.MEDIUM,
        CurveSequenceCatalog.XBloomPreset.LIGHT_ROAST.id to CurveRoastFilter.LIGHT,
        CurveSequenceCatalog.XBloomPreset.MEDIUM_ROAST.id to CurveRoastFilter.MEDIUM,
        CurveSequenceCatalog.XBloomPreset.DARK_ROAST.id to CurveRoastFilter.DARK,
        CurveSequenceCatalog.XBloomPreset.OMNI_DRIPPER.id to CurveRoastFilter.MEDIUM,
        CurveSequenceCatalog.XBloomPreset.ICED_BREW.id to CurveRoastFilter.MEDIUM,
    )

    /** True only for user-created/imported curves or sequences; excludes all 4 built-in adv-preset-* items. */
    fun isUserCustom(item: CurveLibraryItem): Boolean =
        (item.customDocument != null && !item.isBuiltInAdvancedPreset) ||
            item.sequenceDocument?.isUserEditable == true

    fun itemType(item: CurveLibraryItem): CurveTypeFilter = when {
        item.sequenceDocument != null -> CurveTypeFilter.SEQUENCE
        item.isAdvancedCurve -> CurveTypeFilter.ADVANCED
        else -> CurveTypeFilter.CLASSIC
    }

    /**
     * Resolves a curve's real roast/style bucket, including built-in pour-over / xBloom sequences
     * and uncategorized user drafts (`category == null` / `"local-draft"`).
     */
    fun effectiveRoast(item: CurveLibraryItem): CurveRoastFilter {
        item.sequenceDocument?.let { seq ->
            return BUILT_IN_SEQUENCE_ROAST[seq.id] ?: CurveRoastFilter.UNCATEGORIZED
        }
        item.customDocument?.let { doc ->
            return CurveRoastFilter.fromLegacyKey(doc.category) ?: CurveRoastFilter.UNCATEGORIZED
        }
        item.factoryCurve?.let { factory ->
            return CurveRoastFilter.fromLegacyKey(factory.category) ?: CurveRoastFilter.UNCATEGORIZED
        }
        return CurveRoastFilter.fromLegacyKey(item.category) ?: CurveRoastFilter.UNCATEGORIZED
    }

    /**
     * Human-readable category/source label replacing the legacy "本地草稿" / "Local drafts" misnomer.
     */
    fun displayLabel(context: Context, item: CurveLibraryItem): String {
        val roast = effectiveRoast(item)
        val userCustom = isUserCustom(item)
        val sequence = item.sequenceDocument
        if (sequence != null) {
            return when {
                userCustom -> context.getString(R.string.curve_label_sequence_custom)
                roast != CurveRoastFilter.UNCATEGORIZED ->
                    context.getString(R.string.curve_label_roast_sequence, roast.label(context))
                else -> context.getString(R.string.curve_rail_sequence_short)
            }
        }
        if (userCustom) {
            return if (roast != CurveRoastFilter.UNCATEGORIZED) {
                context.getString(R.string.curve_label_roast_custom, roast.label(context))
            } else {
                context.getString(R.string.curve_label_custom_only)
            }
        }
        if (roast != CurveRoastFilter.UNCATEGORIZED) {
            return roast.label(context)
        }
        return CurveCategoryFilter.display(context, item.category)
    }

    fun searchableNotes(item: CurveLibraryItem): String = buildList {
        item.factoryCurve?.tips?.takeIf { it.isNotBlank() }?.let(::add)
        item.sequenceDocument?.brewNote?.takeIf { it.isNotBlank() }?.let(::add)
        item.advancedProfile?.stages?.forEach { st ->
            if (st.name.isNotBlank()) add(st.name)
        }
    }.joinToString(" ")
}

/**
 * Orthogonal 4-dimension filter + group + sort state matching the approved Studio redesign.
 */
internal data class CurveLibraryFilterState(
    val activeGroupId: String? = null,
    val source: CurveSourceFilter = CurveSourceFilter.ALL,
    val type: CurveTypeFilter = CurveTypeFilter.ALL,
    val roasts: Set<CurveRoastFilter> = emptySet(),
    val globalSort: CurveSortMode = CurveSortMode.RECENT,
    val groupSort: CurveSortMode = CurveSortMode.MANUAL,
) {
    val inGroup: Boolean get() = activeGroupId != null

    val effectiveSort: CurveSortMode
        get() = if (inGroup) {
            groupSort
        } else {
            globalSort.takeUnless { it == CurveSortMode.MANUAL } ?: CurveSortMode.RECENT
        }

    /** Non-null only when the current filter equals a single 2-char system shortcut on the Row 2 rail. */
    val activeRailShortcut: CurveRailShortcut?
        get() {
            if (activeGroupId != null || source != CurveSourceFilter.ALL) return null
            if (type == CurveTypeFilter.ALL && roasts.size == 1) {
                val r = roasts.first()
                return CurveRailShortcut.entries.firstOrNull { it.roast == r }
            }
            if (roasts.isEmpty() && (type == CurveTypeFilter.ADVANCED || type == CurveTypeFilter.SEQUENCE)) {
                return CurveRailShortcut.entries.firstOrNull { it.type == type }
            }
            return null
        }

    /**
     * Count of active filter dimensions shown on the right-hand "Filter · N" trigger and active tag strip.
     * Single rail shortcuts highlight in place without inflating a duplicate tag strip (count = 0).
     */
    val extraFilterCount: Int
        get() {
            if (activeRailShortcut != null) return 0
            var count = 0
            if (source != CurveSourceFilter.ALL) count++
            if (type != CurveTypeFilter.ALL) count++
            count += roasts.size
            return count
        }

    val hasAnyFilter: Boolean
        get() = source != CurveSourceFilter.ALL || type != CurveTypeFilter.ALL || roasts.isNotEmpty()

    val isAllPure: Boolean
        get() = activeGroupId == null && activeRailShortcut == null && extraFilterCount == 0

    /** Maps current state to legacy CurveCategoryFilter for compatibility with existing test fields. */
    fun legacyCategory(): CurveCategoryFilter = when {
        activeGroupId != null -> CurveCategoryFilter.ALL
        type == CurveTypeFilter.ADVANCED && roasts.isEmpty() -> CurveCategoryFilter.ADVANCED
        type == CurveTypeFilter.SEQUENCE && roasts.isEmpty() -> CurveCategoryFilter.SEQUENCE
        type == CurveTypeFilter.ALL && roasts.size == 1 -> when (roasts.first()) {
            CurveRoastFilter.DARK -> CurveCategoryFilter.DARK
            CurveRoastFilter.MEDIUM -> CurveCategoryFilter.MEDIUM
            CurveRoastFilter.LIGHT -> CurveCategoryFilter.LIGHT
            CurveRoastFilter.SUPER -> CurveCategoryFilter.SUPER
            CurveRoastFilter.UNCATEGORIZED -> CurveCategoryFilter.ALL
        }
        else -> CurveCategoryFilter.ALL
    }

    fun selectAll(): CurveLibraryFilterState = copy(
        activeGroupId = null,
        source = CurveSourceFilter.ALL,
        type = CurveTypeFilter.ALL,
        roasts = emptySet(),
    )

    fun selectGroup(groupId: String): CurveLibraryFilterState = copy(
        activeGroupId = groupId,
        source = CurveSourceFilter.ALL,
        type = CurveTypeFilter.ALL,
        roasts = emptySet(),
    )

    fun toggleRailShortcut(shortcut: CurveRailShortcut): CurveLibraryFilterState {
        if (activeRailShortcut == shortcut) {
            return selectAll()
        }
        return when {
            shortcut.roast != null -> copy(
                activeGroupId = null,
                source = CurveSourceFilter.ALL,
                type = CurveTypeFilter.ALL,
                roasts = setOf(shortcut.roast),
            )
            shortcut.type != null -> copy(
                activeGroupId = null,
                source = CurveSourceFilter.ALL,
                type = shortcut.type,
                roasts = emptySet(),
            )
            else -> selectAll()
        }
    }

    fun withSource(next: CurveSourceFilter): CurveLibraryFilterState = copy(source = next)

    fun withType(next: CurveTypeFilter): CurveLibraryFilterState = copy(type = next)

    fun toggleRoast(roast: CurveRoastFilter): CurveLibraryFilterState {
        val next = LinkedHashSet(roasts)
        if (!next.add(roast)) next.remove(roast)
        return copy(roasts = next)
    }

    fun withSort(next: CurveSortMode): CurveLibraryFilterState =
        if (inGroup) copy(groupSort = next)
        else copy(globalSort = next.takeUnless { it == CurveSortMode.MANUAL } ?: CurveSortMode.RECENT)

    fun resetFiltersKeepingGroup(): CurveLibraryFilterState = copy(
        source = CurveSourceFilter.ALL,
        type = CurveTypeFilter.ALL,
        roasts = emptySet(),
    )

    fun validateGroupExists(validGroupIds: Set<String>): CurveLibraryFilterState =
        if (activeGroupId != null && activeGroupId !in validGroupIds) copy(activeGroupId = null) else this

    /**
     * Adjusts state & query minimally so [item] is guaranteed visible (used after saving/importing
     * a curve or navigating from HOYI.AI).
     */
    fun revealItem(
        item: CurveLibraryItem,
        query: String,
        groupStore: CurveGroupStore?,
    ): Pair<CurveLibraryFilterState, String> {
        var next = this
        if (next.activeGroupId != null && groupStore?.containsCurve(next.activeGroupId!!, item.id) != true) {
            next = next.copy(activeGroupId = null)
        }
        val userCustom = CurveTaxonomy.isUserCustom(item)
        if (next.source == CurveSourceFilter.CUSTOM && !userCustom) {
            next = next.copy(source = CurveSourceFilter.ALL)
        } else if (next.source == CurveSourceFilter.BUILTIN && userCustom) {
            next = next.copy(source = CurveSourceFilter.ALL)
        }
        if (next.type != CurveTypeFilter.ALL && CurveTaxonomy.itemType(item) != next.type) {
            next = next.copy(type = CurveTypeFilter.ALL)
        }
        if (next.roasts.isNotEmpty() && CurveTaxonomy.effectiveRoast(item) !in next.roasts) {
            next = next.copy(roasts = emptySet())
        }
        val nextQuery = if (query.isBlank() || CurveSearch.matchesQuery(item, query, groupStore)) {
            query
        } else {
            ""
        }
        return next to nextQuery
    }

    fun saveTo(prefs: SharedPreferences) {
        prefs.edit()
            .putString(KEY_ACTIVE_GROUP, activeGroupId)
            .putString(KEY_SOURCE, source.name)
            .putString(KEY_TYPE, type.name)
            .putString(KEY_ROASTS, CurveRoastFilter.encodeSet(roasts))
            .putString(KEY_GLOBAL_SORT, globalSort.name)
            .putString(KEY_GROUP_SORT, groupSort.name)
            // Keep legacy keys in sync for backward compatibility.
            .putString(KEY_LEGACY_SORT, effectiveSort.name)
            .putBoolean(KEY_LEGACY_CUSTOM_ONLY, source == CurveSourceFilter.CUSTOM)
            .apply()
    }

    companion object {
        const val KEY_ACTIVE_GROUP = "filter_active_group"
        const val KEY_SOURCE = "filter_source"
        const val KEY_TYPE = "filter_type"
        const val KEY_ROASTS = "filter_roasts"
        const val KEY_GLOBAL_SORT = "filter_global_sort"
        const val KEY_GROUP_SORT = "filter_group_sort"
        const val KEY_LEGACY_SORT = "sort"
        const val KEY_LEGACY_CUSTOM_ONLY = "customOnly"

        fun restoreFrom(prefs: SharedPreferences, validGroupIds: Set<String>): CurveLibraryFilterState {
            val activeGroup = prefs.getString(KEY_ACTIVE_GROUP, null)?.takeIf { it in validGroupIds }
            val source = if (prefs.contains(KEY_SOURCE)) {
                CurveSourceFilter.restore(prefs.getString(KEY_SOURCE, null))
            } else if (prefs.getBoolean(KEY_LEGACY_CUSTOM_ONLY, false)) {
                CurveSourceFilter.CUSTOM
            } else {
                CurveSourceFilter.ALL
            }
            val type = CurveTypeFilter.restore(prefs.getString(KEY_TYPE, null))
            val roasts = CurveRoastFilter.restoreSet(prefs.getString(KEY_ROASTS, null))
            val rawGlobal = prefs.getString(KEY_GLOBAL_SORT, null) ?: prefs.getString(KEY_LEGACY_SORT, null)
            val globalSort = CurveSortMode.restore(rawGlobal)
                .takeUnless { it == CurveSortMode.MANUAL } ?: CurveSortMode.RECENT
            val groupSort = prefs.getString(KEY_GROUP_SORT, null)?.let(CurveSortMode::restore)
                ?: CurveSortMode.MANUAL
            return CurveLibraryFilterState(
                activeGroupId = activeGroup,
                source = source,
                type = type,
                roasts = roasts,
                globalSort = globalSort,
                groupSort = groupSort,
            )
        }
    }
}
