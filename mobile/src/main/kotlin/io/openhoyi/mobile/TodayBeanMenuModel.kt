package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.bean.BatchBalance
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Local showcase preferences for「今日豆单」, isolated from BeanMetadataStore so hiding a batch
 * on the bar menu never mutates its inventory archived state.
 */
internal class TodayMenuPreferences(private val storage: Storage) {
    interface Storage {
        fun readBarSignature(): String?
        fun writeBarSignature(value: String): Boolean
        fun readHiddenBatchIds(): Set<String>
        fun writeHiddenBatchIds(ids: Set<String>): Boolean
    }

    fun barSignature(): String = sanitizeSignature(runCatching { storage.readBarSignature() }.getOrNull())

    fun setBarSignature(raw: String): String {
        val cleaned = sanitizeSignature(raw)
        runCatching { storage.writeBarSignature(cleaned) }
        return cleaned
    }

    fun hiddenBatchIds(): Set<String> =
        runCatching { storage.readHiddenBatchIds() }
            .getOrDefault(emptySet())
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

    fun isBatchHidden(batchId: String): Boolean = batchId in hiddenBatchIds()

    fun setBatchHidden(batchId: String, hidden: Boolean): Set<String> {
        val key = batchId.trim()
        if (key.isEmpty()) return hiddenBatchIds()
        val next = hiddenBatchIds().toMutableSet()
        if (hidden) next.add(key) else next.remove(key)
        val immutable = next.toSet()
        runCatching { storage.writeHiddenBatchIds(immutable) }
        return immutable
    }

    fun clearHiddenBatches(): Set<String> {
        runCatching { storage.writeHiddenBatchIds(emptySet()) }
        return emptySet()
    }

    companion object {
        const val PREFS_NAME = "today_bean_menu"
        const val KEY_BAR_SIGNATURE = "bar_signature"
        const val KEY_HIDDEN_BATCH_IDS = "hidden_batch_ids"
        const val DEFAULT_BAR_SIGNATURE = "HOYI BAR"
        const val MAX_SIGNATURE_CHARS = 40

        fun sanitizeSignature(raw: String?): String {
            val cleaned = BeanMetadataStore.stripControlChars(
                raw.orEmpty().replace('\t', ' '),
                allowNewline = false,
            )
                .trim()
                .replace(Regex("\\s+"), " ")
                .take(MAX_SIGNATURE_CHARS)
            return cleaned.ifEmpty { DEFAULT_BAR_SIGNATURE }
        }

        fun create(context: Context): TodayMenuPreferences {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return TodayMenuPreferences(object : Storage {
                override fun readBarSignature(): String? = prefs.getString(KEY_BAR_SIGNATURE, null)
                override fun writeBarSignature(value: String): Boolean =
                    prefs.edit().putString(KEY_BAR_SIGNATURE, value).commit()

                override fun readHiddenBatchIds(): Set<String> =
                    prefs.getStringSet(KEY_HIDDEN_BATCH_IDS, null)?.toSet().orEmpty()

                override fun writeHiddenBatchIds(ids: Set<String>): Boolean =
                    prefs.edit().putStringSet(KEY_HIDDEN_BATCH_IDS, HashSet(ids)).commit()
            })
        }
    }
}

/**
 * Display-safe tasting model for「今日豆单」.
 * Strictly excludes inventory/back-office values (balanceMg, defaultDoseMg, lastGrind, priceCents,
 * lotCode, curve display name) from presentation. Only [defaultCurveId] is retained solely as an
 * opaque Intent extra for launching BeanPreparationActivity.
 */
internal data class TodayBeanMenuItem(
    val batchId: String,
    val beanId: String,
    val displayName: String,
    val roaster: String,
    val brewStyleCode: String,
    val daysSinceRoast: Int?,
    val phase: BeanMetadataStore.BeanPhase,
    val isLastCup: Boolean,
    val flavorPills: List<String>,
    val story: String,
    val country: String,
    val region: String,
    val farm: String,
    val altitude: String,
    val process: String,
    val variety: String,
    val roastLevel: String,
    val roastLevelIndex: Int,
    val agtron: Int?,
    val defaultCurveId: String?,
    val pinned: Boolean,
    val effectiveRoastedOn: LocalDate?,
    val effectiveOpenedOn: LocalDate?,
    val inventoryOrder: Int,
) {
    val hasMenuPhase: Boolean
        get() = daysSinceRoast != null && phase in MENU_VISIBLE_PHASES

    val originSummary: String
        get() = TodayBeanMenuLogic.formatOriginSummary(country, region, farm)

    val terroirLine: String
        get() = TodayBeanMenuLogic.formatTerroirLine(country, region, farm, process, variety)

    val originAndAltitude: String
        get() = TodayBeanMenuLogic.formatOriginAltitude(country, region, farm, altitude)

    val detailStory: String
        get() = TodayBeanMenuLogic.formatDetailStory(story)

    fun dotMatrixBadge(displayIndexOneBased: Int): String =
        TodayBeanMenuLogic.formatDotMatrixBadge(daysSinceRoast, displayIndexOneBased)

    companion object {
        val MENU_VISIBLE_PHASES = setOf(
            BeanMetadataStore.BeanPhase.RESTING,
            BeanMetadataStore.BeanPhase.PEAK,
            BeanMetadataStore.BeanPhase.DECLINE,
        )
    }
}

internal data class TodayBeanMenuCatalog(
    val eligibleItems: List<TodayBeanMenuItem>,
    val visibleItems: List<TodayBeanMenuItem>,
)

/** Pure-JVM filtering, sorting, scarcity badge, and formatting logic for「今日豆单」. */
internal object TodayBeanMenuLogic {
    const val DEFAULT_DOSE_MG = 18_000L
    const val MAX_CARD_FLAVOR_CHIPS = 5
    const val MAX_DETAIL_STORY_CHARS = 300

    enum class PhaseRowVisibility {
        VISIBLE,
        INVISIBLE_PLACEHOLDER,
        GONE,
    }

    /**
     * Keeps dot-matrix baselines horizontally aligned across neighboring cards when a bean lacks a
     * menu phase label, while keeping detail sheets compact without empty placeholder text.
     */
    fun phaseRowVisibility(hasMenuPhase: Boolean, reserveBaselineSpace: Boolean): PhaseRowVisibility = when {
        hasMenuPhase -> PhaseRowVisibility.VISIBLE
        reserveBaselineSpace -> PhaseRowVisibility.INVISIBLE_PLACEHOLDER
        else -> PhaseRowVisibility.GONE
    }

    data class BatchSource(
        val balance: BatchBalance,
        val beanMeta: BeanMetadataStore.Metadata,
        val batchMeta: BeanMetadataStore.BatchMetadata,
        val resolvedDefaultCurveId: String? = null,
    )

    fun isEligibleOnShelf(
        balanceMg: Long,
        batchMeta: BeanMetadataStore.BatchMetadata,
    ): Boolean {
        if (batchMeta.archived) return false
        if (balanceMg <= 0L) return false
        val status = BeanMetadataStore.effectiveStorageStatus(batchMeta)
        if (status == BeanMetadataStore.STATUS_DONE) return false
        return true
    }

    /**
     * Scarcity indicator: shown when balance is positive and strictly below 2x estimated dose
     * (defaults to 18g/cup => 36,000mg threshold). Never exposes remaining grams or cup counts.
     */
    fun isLastCup(balanceMg: Long, defaultDoseMg: Long?): Boolean {
        if (balanceMg <= 0L) return false
        val thresholdDoseMg = defaultDoseMg?.takeIf { it > 0L } ?: DEFAULT_DOSE_MG
        return balanceMg < thresholdDoseMg * 2L
    }

    fun formatDotMatrixBadge(daysSinceRoast: Int?, displayIndexOneBased: Int): String {
        if (daysSinceRoast != null && daysSinceRoast >= 0) {
            val capped = daysSinceRoast.coerceAtMost(999)
            return if (capped < 10) "D+0$capped" else "D+$capped"
        }
        val index = displayIndexOneBased.coerceIn(1, 99)
        return if (index < 10) "0$index" else index.toString()
    }

    fun formatOriginSummary(country: String, region: String, farm: String): String =
        listOf(country, region, farm)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .joinToString(" · ")

    fun formatTerroirLine(
        country: String,
        region: String,
        farm: String,
        process: String,
        variety: String,
    ): String {
        val origin = formatOriginSummary(country, region, farm)
        return listOf(origin, process.trim(), variety.trim())
            .filter(String::isNotEmpty)
            .distinct()
            .joinToString(" · ")
    }

    fun formatOriginAltitude(
        country: String,
        region: String,
        farm: String,
        altitude: String,
    ): String {
        val origin = formatOriginSummary(country, region, farm)
        val alt = altitude.trim()
        return listOf(origin, alt).filter(String::isNotEmpty).joinToString(" ")
    }

    fun formatDetailStory(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= MAX_DETAIL_STORY_CHARS) return trimmed
        return trimmed.take(MAX_DETAIL_STORY_CHARS).trimEnd() + "…"
    }

    fun buildCatalog(
        sources: List<BatchSource>,
        hiddenBatchIds: Set<String>,
        today: LocalDate = LocalDate.now(),
    ): TodayBeanMenuCatalog {
        val eligible = sources.mapIndexedNotNull { index, src ->
            if (!isEligibleOnShelf(src.balance.balanceMg, src.batchMeta)) return@mapIndexedNotNull null
            val batch = src.balance.batch
            val meta = src.beanMeta
            val batchMeta = src.batchMeta
            val effectiveRoastedOn = BeanMetadataStore.effectiveRoastedOn(batch, batchMeta)
            val effectiveOpenedOn = BeanMetadataStore.effectiveOpenedOn(batch, batchMeta)
            val daysSinceRoast = effectiveRoastedOn?.let { roasted ->
                val diff = ChronoUnit.DAYS.between(roasted, today)
                if (diff < 0L) null else diff.toInt()
            }
            val phaseInfo = BeanMetadataStore.beanPhase(batch, meta, batchMeta, today)
            val menuPhase = if (daysSinceRoast != null && phaseInfo.phase in TodayBeanMenuItem.MENU_VISIBLE_PHASES) {
                phaseInfo.phase
            } else {
                BeanMetadataStore.BeanPhase.UNKNOWN
            }
            val story = meta.brewNotes.trim().ifEmpty { batchMeta.remark.trim() }
            val resolvedCurveId = src.resolvedDefaultCurveId?.takeIf(String::isNotBlank)
                ?: meta.defaultCurveId.takeIf(String::isNotBlank)
            TodayBeanMenuItem(
                batchId = batch.id,
                beanId = batch.bean.id,
                displayName = meta.displayName.trim().ifEmpty { batch.bean.name.trim() },
                roaster = meta.roaster.trim(),
                brewStyleCode = meta.brewStyle.trim(),
                daysSinceRoast = daysSinceRoast,
                phase = menuPhase,
                isLastCup = isLastCup(src.balance.balanceMg, meta.defaultDoseMg),
                flavorPills = BeanArchivePresentation.splitFlavorPills(meta.flavorNotes),
                story = story,
                country = meta.country.trim(),
                region = meta.region.trim(),
                farm = meta.farm.trim(),
                altitude = meta.altitude.trim(),
                process = meta.process.trim(),
                variety = meta.variety.trim(),
                roastLevel = meta.roastLevel.trim(),
                roastLevelIndex = BeanArchivePresentation.roastLevelIndex(meta.roastLevel),
                agtron = meta.agtron,
                defaultCurveId = resolvedCurveId,
                pinned = meta.pinned,
                effectiveRoastedOn = effectiveRoastedOn,
                effectiveOpenedOn = effectiveOpenedOn,
                inventoryOrder = index,
            )
        }.sortedWith(ITEM_COMPARATOR)

        val visible = eligible.filterNot { it.batchId in hiddenBatchIds }
        return TodayBeanMenuCatalog(eligibleItems = eligible, visibleItems = visible)
    }

    private fun recencyDate(item: TodayBeanMenuItem): LocalDate? {
        val opened = item.effectiveOpenedOn
        val roasted = item.effectiveRoastedOn
        return when {
            opened != null && roasted != null -> if (opened.isAfter(roasted)) opened else roasted
            opened != null -> opened
            else -> roasted
        }
    }

    private val ITEM_COMPARATOR = Comparator<TodayBeanMenuItem> { a, b ->
        if (a.pinned != b.pinned) return@Comparator if (a.pinned) -1 else 1
        val dateA = recencyDate(a)
        val dateB = recencyDate(b)
        when {
            dateA != null && dateB != null && dateA != dateB -> return@Comparator dateB.compareTo(dateA)
            dateA != null && dateB == null -> return@Comparator -1
            dateA == null && dateB != null -> return@Comparator 1
        }
        a.inventoryOrder.compareTo(b.inventoryOrder)
    }
}

/** Adaptive multi-viewport layout rules for 0 / 1 / 2 / 3 / 4 / 5+ beans and 3-tier font scales. */
internal object TodayBeanMenuLayoutPolicy {
    enum class Mode {
        EMPTY,
        PHONE_VERTICAL,
        TABLET_CENTERED_1,
        TABLET_PAIR_2,
        TABLET_TRIPLE_3,
        TABLET_QUAD_4,
        TABLET_CAROUSEL,
    }

    data class Spec(
        val mode: Mode,
        val isPhone: Boolean,
        val gapDp: Int,
        val cardMinWidthDp: Int,
        val cardMaxWidthDp: Int,
        val maxContainerWidthFraction: Float,
        val visibleCarouselCards: Float,
        val showCarouselHint: Boolean,
        val dotPitchSp: Float,
    )

    const val PHONE_MAX_WIDTH_DP = 599
    const val TABLET_FULL_MIN_WIDTH_DP = 720
    const val LARGE_FONT_THRESHOLD = 1.05f
    const val LARGE_FONT_DOT_PITCH_SCALE = 0.9f

    fun resolvedDotPitchSp(basePitchSp: Float, fontScale: Float): Float =
        if (fontScale > LARGE_FONT_THRESHOLD) basePitchSp * LARGE_FONT_DOT_PITCH_SCALE else basePitchSp

    fun resolve(widthDp: Int, itemCount: Int, fontScale: Float = 1.0f): Spec {
        if (itemCount <= 0) {
            return Spec(
                mode = Mode.EMPTY,
                isPhone = widthDp <= PHONE_MAX_WIDTH_DP,
                gapDp = 12,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 0f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(5.2f, fontScale),
            )
        }
        if (widthDp <= PHONE_MAX_WIDTH_DP) {
            return Spec(
                mode = Mode.PHONE_VERTICAL,
                isPhone = true,
                gapDp = 12,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 0f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(2.55f, fontScale),
            )
        }
        val mediumWindow = widthDp < TABLET_FULL_MIN_WIDTH_DP
        return when {
            itemCount == 1 -> Spec(
                mode = Mode.TABLET_CENTERED_1,
                isPhone = false,
                gapDp = 0,
                cardMinWidthDp = 360,
                cardMaxWidthDp = 440,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 1f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(4.0f, fontScale),
            )
            itemCount == 2 -> Spec(
                mode = Mode.TABLET_PAIR_2,
                isPhone = false,
                gapDp = if (mediumWindow) 16 else 20,
                cardMinWidthDp = if (mediumWindow) 250 else 280,
                cardMaxWidthDp = if (mediumWindow) 310 else 340,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 2f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(4.0f, fontScale),
            )
            !mediumWindow && itemCount == 3 -> Spec(
                mode = Mode.TABLET_TRIPLE_3,
                isPhone = false,
                gapDp = 16,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 0.94f,
                visibleCarouselCards = 3f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(3.45f, fontScale),
            )
            !mediumWindow && itemCount == 4 -> Spec(
                mode = Mode.TABLET_QUAD_4,
                isPhone = false,
                gapDp = 14,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 4f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(3.45f, fontScale),
            )
            else -> Spec(
                mode = Mode.TABLET_CAROUSEL,
                isPhone = false,
                gapDp = 14,
                cardMinWidthDp = if (mediumWindow) 220 else 200,
                cardMaxWidthDp = 360,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = if (mediumWindow) 2.45f else 3.65f,
                showCarouselHint = true,
                dotPitchSp = resolvedDotPitchSp(3.45f, fontScale),
            )
        }
    }
}

/**
 * Pure-JVM state transition guard for waking into live extraction from「今日豆单」.
 * - Ignores an extraction that was already active when the menu opened (prevents spurious jump).
 * - Fires at most once on an IDLE -> ACTIVE transition per cycle, then re-arms once idle again.
 * - Defers passive manual shots to ThemedActivity's PassiveExtractionHostActivity when the
 *   manual presentation gate already owns that shot (avoiding duplicate Activity launches).
 */
internal class TodayMenuExtractionWakeupGuard {
    enum class Action {
        NONE,
        OPEN_MAIN_EXTRACTION,
    }

    private var initialized = false
    private var wasActive = false
    private var firedForCycle = false

    fun reset() {
        initialized = false
        wasActive = false
        firedForCycle = false
    }

    fun observe(
        shotActive: Boolean,
        manualShotActive: Boolean,
        manualGateActive: Boolean,
    ): Action {
        val activeNow = shotActive || manualShotActive
        if (!initialized) {
            initialized = true
            wasActive = activeNow
            firedForCycle = activeNow
            return Action.NONE
        }
        if (!activeNow) {
            wasActive = false
            firedForCycle = false
            return Action.NONE
        }
        val transitionedToActive = !wasActive
        wasActive = true
        if (!transitionedToActive || firedForCycle) {
            return Action.NONE
        }
        // Passive lever shots with an active ManualShotPresentationGate are presented seamlessly
        // above TodayBeanMenuActivity by ThemedActivity -> PassiveExtractionHostActivity.
        if (manualShotActive && !shotActive && manualGateActive) {
            firedForCycle = true
            return Action.NONE
        }
        firedForCycle = true
        return Action.OPEN_MAIN_EXTRACTION
    }
}

/** Subtle OLED burn-in pixel shift schedule: arms after 5 minutes, shifts ±1.5dp every 60s. */
internal object TodayMenuBurnInShift {
    const val INITIAL_DELAY_MS = 5L * 60L * 1000L
    const val STEP_INTERVAL_MS = 60L * 1000L
    const val ANIMATION_DURATION_MS = 1200L

    private val OFFSETS_DP = listOf(
        0f to 0f,
        1.5f to 0f,
        1.5f to 1.5f,
        -1.5f to 1.5f,
        -1.5f to -1.5f,
        0f to -1.5f,
    )

    fun offsetDp(stepIndex: Int): Pair<Float, Float> {
        val safe = Math.floorMod(stepIndex, OFFSETS_DP.size)
        return OFFSETS_DP[safe]
    }
}

/**
 * Top-to-bottom soft alpha gradient scrim for the photo-wallpaper top chrome bar.
 * Preserves crisp text legibility at the top while feathering smoothly to 0% alpha at the bottom
 * so no hard horizontal cut line appears across the wallpaper (zero RenderEffect blur).
 */
internal object TodayMenuChromeScrim {
    private val LIGHT_COLORS = intArrayOf(
        0xB8FFFFFF.toInt(),
        0x59FFFFFF,
        0x00FFFFFF,
    )
    private val DARK_COLORS = intArrayOf(
        0xC2000000.toInt(),
        0x5E000000,
        0x00000000,
    )

    fun colors(dark: Boolean): IntArray = (if (dark) DARK_COLORS else LIGHT_COLORS).copyOf()
}
