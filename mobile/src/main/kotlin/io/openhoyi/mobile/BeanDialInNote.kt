package io.openhoyi.mobile

import android.content.Context
import java.util.Locale

/**
 * Pure-JVM resolver and formatter for the "brew notes -> next cup dial-in" loop.
 * Visibility iron rule: returns null whenever a bean has neither a recorded grind setting
 * nor a recorded next-cup adjustment, ensuring zero placeholder UI.
 */
internal object BeanDialInNote {
    const val COLLAPSED_MAX_LINES = 2

    data class Snapshot(
        val doseMg: Long?,
        val yieldHundredthsGram: Int?,
        val durationSeconds: Int?,
        val grind: String?,
        val rating: Int?,
        val nextAdjustment: String?,
    ) {
        val hasActionableNote: Boolean
            get() = !grind.isNullOrBlank() || !nextAdjustment.isNullOrBlank()
    }

    data class Labels(
        val lastCupPrefix: String,
        val grindFormat: String,
        val nextPrefix: String,
        val ratingGood: String,
        val ratingOk: String,
        val ratingBad: String,
    ) {
        companion object {
            fun from(context: Context): Labels = Labels(
                lastCupPrefix = context.getString(R.string.dose_dial_in_last_prefix),
                grindFormat = context.getString(R.string.dose_dial_in_grind),
                nextPrefix = context.getString(R.string.dose_dial_in_next),
                ratingGood = context.getString(R.string.review_rating_good),
                ratingOk = context.getString(R.string.review_rating_ok),
                ratingBad = context.getString(R.string.review_rating_bad),
            )
        }
    }

    data class Presentation(
        val summaryLine: String?,
        val nextLine: String?,
    )

    /** Pure-JVM state holder for in-place expansion of long next-cup suggestions (> 2 lines). */
    class ExpandState {
        private var currentKey: String? = null
        var expanded: Boolean = false
            private set

        fun selectKey(key: String?) {
            if (currentKey != key) {
                currentKey = key
                expanded = false
            }
        }

        fun toggle(canExpand: Boolean): Boolean {
            if (expanded) {
                expanded = false
                return true
            }
            if (canExpand) {
                expanded = true
                return true
            }
            return false
        }

        fun maxLines(): Int = if (expanded) Int.MAX_VALUE else COLLAPSED_MAX_LINES
    }

    fun resolve(
        beanId: String?,
        entries: List<BrewJournal.Entry>,
        metadataLastGrind: String? = null,
    ): Snapshot? {
        val cleanBeanId = beanId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val matched = entries
            .asSequence()
            .filter { it.notes.beanId == cleanBeanId && it.observation.status != "NOT_STARTED" }
            .sortedWith(
                compareByDescending<BrewJournal.Entry> { it.observation.startedAtMs }
                    .thenBy { it.observation.id },
            )
            .firstOrNull { entry ->
                entry.notes.grind.isNotBlank() || entry.notes.nextAdjustment.isNotBlank()
            }

        if (matched != null) {
            val obs = matched.observation
            val notes = matched.notes
            val durationSeconds = if (obs.machineTimingInterrupted == true) {
                null
            } else {
                obs.observedMachineElapsedSeconds?.takeIf { it > 0 }
                    ?: obs.elapsedMs?.takeIf { it > 0L }?.let { (it / 1000L).toInt() }?.takeIf { it > 0 }
            }
            return Snapshot(
                doseMg = notes.doseMg?.takeIf { it > 0L },
                yieldHundredthsGram = obs.weightHundredthsGram?.takeIf { it > 0 },
                durationSeconds = durationSeconds,
                grind = notes.grind.trim().takeIf { it.isNotEmpty() },
                rating = notes.rating?.takeIf { it in setOf(1, 3, 5) },
                nextAdjustment = notes.nextAdjustment.trim().takeIf { it.isNotEmpty() },
            )
        }

        val fallbackGrind = metadataLastGrind?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Snapshot(
            doseMg = null,
            yieldHundredthsGram = null,
            durationSeconds = null,
            grind = fallbackGrind,
            rating = null,
            nextAdjustment = null,
        )
    }

    fun format(snapshot: Snapshot?, labels: Labels): Presentation? {
        if (snapshot == null || !snapshot.hasActionableNote) return null

        val doseText = snapshot.doseMg?.takeIf { it > 0L }?.let { "${BeanQuantity.formatGrams(it)}g" }
        val yieldText = snapshot.yieldHundredthsGram?.takeIf { it > 0 }?.let(::formatYieldGrams)
        val ratioText = if (snapshot.doseMg != null && snapshot.doseMg > 0L &&
            snapshot.yieldHundredthsGram != null && snapshot.yieldHundredthsGram > 0
        ) {
            val doseG = snapshot.doseMg / 1000.0
            val yieldG = snapshot.yieldHundredthsGram / 100.0
            if (doseG > 0.1) String.format(Locale.ROOT, "1:%.1f", yieldG / doseG) else null
        } else {
            null
        }

        val weightSegment = when {
            doseText != null && yieldText != null -> {
                if (ratioText != null) "$doseText → $yieldText ($ratioText)" else "$doseText → $yieldText"
            }
            doseText != null -> doseText
            yieldText != null -> yieldText
            else -> null
        }
        val durationSegment = snapshot.durationSeconds?.takeIf { it > 0 }?.let { "${it}s" }
        val grindSegment = snapshot.grind?.trim()?.takeIf { it.isNotEmpty() }?.let {
            String.format(Locale.ROOT, labels.grindFormat, it)
        }
        val ratingSegment = when (snapshot.rating) {
            5 -> labels.ratingGood
            3 -> labels.ratingOk
            1 -> labels.ratingBad
            else -> null
        }

        val summaryParts = listOfNotNull(weightSegment, durationSegment, grindSegment, ratingSegment)
        val summaryLine = if (summaryParts.isNotEmpty()) {
            "${labels.lastCupPrefix} ${summaryParts.joinToString(" · ")}"
        } else {
            null
        }
        val nextLine = snapshot.nextAdjustment?.trim()?.takeIf { it.isNotEmpty() }?.let {
            String.format(Locale.ROOT, labels.nextPrefix, it)
        }
        if (summaryLine == null && nextLine == null) return null
        return Presentation(summaryLine = summaryLine, nextLine = nextLine)
    }

    private fun formatYieldGrams(hundredths: Int): String {
        val raw = String.format(Locale.ROOT, "%.1f", hundredths / 100.0)
        return raw.removeSuffix(".0") + "g"
    }
}
