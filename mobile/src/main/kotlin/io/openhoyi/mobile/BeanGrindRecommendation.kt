package io.openhoyi.mobile

import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

/**
 * Pure-JVM recency- & rating-weighted grind recommendation engine for「今日豆单」.
 * Zero persistence schema changes: reads existing [BrewJournal.Entry] records and falls back
 * to [BeanMetadataStore.Metadata.lastGrind] only when no brew logs exist for the bean.
 */
internal object BeanGrindRecommendation {
    const val RECENT_WINDOW_DAYS = 14L
    const val RECENT_WINDOW_MS = RECENT_WINDOW_DAYS * 24L * 60L * 60L * 1000L
    const val MAX_RECENT_WINDOW_CUPS = 8
    const val MIN_RECENT_WINDOW_CUPS = 3
    const val FALLBACK_WINDOW_CUPS = 6
    const val RECENCY_DECAY_BASE = 0.82
    const val RATING_FACTOR_SATISFIED = 1.35
    const val RATING_FACTOR_NEUTRAL = 1.0
    const val RATING_FACTOR_UNSATISFIED = 0.25
    private const val SCORE_TIE_EPSILON = 1e-9

    enum class BrewDirection {
        ESPRESSO,
        FILTER,
    }

    sealed interface Source {
        data class Frequent(val count: Int) : Source
        data object Satisfied : Source
        data object Recent : Source
        data object InitialReference : Source
    }

    data class Result(
        val grindText: String,
        val source: Source,
    )

    data class Summary(
        val recommendation: Result?,
        val latestNextAdjustment: String?,
    )

    private data class Bucket(
        val normalizedKey: String,
        val displayText: String,
        val mostRecentIndex: Int,
        val latestRating: Int?,
        var count: Int = 0,
        var totalScore: Double = 0.0,
    )

    /**
     * Normalizes free-text grind settings so full-width digits/dots/letters, extra spaces,
     * and casing variants merge into one frequency group while keeping the latest raw spelling.
     */
    fun normalizeKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var lastWasSpace = false
        for (ch in trimmed) {
            val mapped = when {
                ch == '\u3000' -> ' '
                ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                ch.isWhitespace() -> ' '
                else -> ch
            }
            if (mapped == ' ') {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.append(mapped)
                lastWasSpace = false
            }
        }
        return sb.toString().trim().lowercase(Locale.ROOT)
    }

    fun ratingFactor(rating: Int?): Double = when {
        rating == null || rating == 3 -> RATING_FACTOR_NEUTRAL
        rating >= 4 -> RATING_FACTOR_SATISFIED
        else -> RATING_FACTOR_UNSATISFIED
    }

    fun recencyDecay(index: Int): Double = RECENCY_DECAY_BASE.pow(index.coerceAtLeast(0))

    fun defaultCurveDirection(
        curveId: String?,
        sequenceCurveIds: Set<String> = emptySet(),
    ): BrewDirection? {
        val id = curveId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (id in sequenceCurveIds || id.startsWith("seq-")) return BrewDirection.FILTER
        if (
            id.startsWith("factory-") ||
            id.startsWith("draft-") ||
            id == ShotHistory.MANUAL_CURVE_ID ||
            id == ShotHistory.LEVER_AUTO_CURVE_ID
        ) {
            return BrewDirection.ESPRESSO
        }
        return null
    }

    fun targetDirection(
        brewStyleCode: String,
        defaultCurveId: String?,
        curveDirectionResolver: (String?) -> BrewDirection?,
    ): BrewDirection? = when (brewStyleCode.trim().uppercase(Locale.ROOT)) {
        "ESP" -> BrewDirection.ESPRESSO
        "HAND" -> BrewDirection.FILTER
        else -> curveDirectionResolver(defaultCurveId)
    }

    fun recommend(
        beanId: String?,
        brewStyleCode: String = "",
        defaultCurveId: String? = null,
        entries: List<BrewJournal.Entry>,
        metadataLastGrind: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        curveDirectionResolver: (String?) -> BrewDirection? = { defaultCurveDirection(it) },
    ): Summary {
        val cleanBeanId = beanId?.trim()?.takeIf { it.isNotEmpty() } ?: return Summary(null, null)

        val beanEntries = entries
            .asSequence()
            .filter { it.notes.beanId == cleanBeanId && it.observation.status != "NOT_STARTED" }
            .sortedWith(
                compareByDescending<BrewJournal.Entry> { it.observation.startedAtMs }
                    .thenBy { it.observation.id },
            )
            .toList()

        val targetDir = targetDirection(brewStyleCode, defaultCurveId, curveDirectionResolver)

        val allGrindEntries = beanEntries.filter { it.notes.grind.isNotBlank() }
        val grindCandidates = if (targetDir != null) {
            allGrindEntries
                .filter { curveDirectionResolver(it.observation.curveId) == targetDir }
                .ifEmpty { allGrindEntries }
        } else {
            allGrindEntries
        }

        val recommendation = if (grindCandidates.isNotEmpty()) {
            val cutoffMs = nowMs - RECENT_WINDOW_MS
            val recent14d = grindCandidates
                .filter { it.observation.startedAtMs >= cutoffMs }
                .take(MAX_RECENT_WINDOW_CUPS)
            val window = if (recent14d.size >= MIN_RECENT_WINDOW_CUPS) {
                recent14d
            } else {
                grindCandidates.take(FALLBACK_WINDOW_CUPS)
            }

            val buckets = LinkedHashMap<String, Bucket>()
            window.forEachIndexed { index, entry ->
                val raw = entry.notes.grind.trim()
                val key = normalizeKey(raw)
                if (key.isEmpty()) return@forEachIndexed
                val weight = recencyDecay(index) * ratingFactor(entry.notes.rating)
                val bucket = buckets.getOrPut(key) {
                    Bucket(
                        normalizedKey = key,
                        displayText = raw,
                        mostRecentIndex = index,
                        latestRating = entry.notes.rating,
                    )
                }
                bucket.count += 1
                bucket.totalScore += weight
            }

            val winner = buckets.values.reduceOrNull { best, candidate ->
                val diff = candidate.totalScore - best.totalScore
                when {
                    diff > SCORE_TIE_EPSILON -> candidate
                    abs(diff) <= SCORE_TIE_EPSILON && candidate.mostRecentIndex < best.mostRecentIndex -> candidate
                    else -> best
                }
            }

            winner?.let {
                val source = when {
                    it.count >= 2 -> Source.Frequent(it.count)
                    it.latestRating != null && it.latestRating >= 4 -> Source.Satisfied
                    else -> Source.Recent
                }
                Result(grindText = it.displayText, source = source)
            }
        } else {
            metadataLastGrind?.trim()?.takeIf { it.isNotEmpty() }?.let { initial ->
                Result(grindText = initial, source = Source.InitialReference)
            }
        }

        val annotatedEntries = beanEntries.filter { entry ->
            entry.notes.grind.isNotBlank() ||
                entry.notes.nextAdjustment.isNotBlank() ||
                entry.notes.taste.isNotBlank() ||
                entry.notes.rating != null
        }
        val adjustmentPool = if (targetDir != null) {
            annotatedEntries
                .filter { curveDirectionResolver(it.observation.curveId) == targetDir }
                .ifEmpty { annotatedEntries }
        } else {
            annotatedEntries
        }
        val latestNextAdjustment = adjustmentPool
            .firstOrNull()
            ?.notes?.nextAdjustment
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return Summary(
            recommendation = recommendation,
            latestNextAdjustment = latestNextAdjustment,
        )
    }
}
