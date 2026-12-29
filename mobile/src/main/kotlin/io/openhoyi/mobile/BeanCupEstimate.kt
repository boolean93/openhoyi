package io.openhoyi.mobile

import io.openhoyi.bean.BatchBalance
import io.openhoyi.bean.InventoryEvent
import io.openhoyi.bean.InventoryEventKind
import java.util.Locale

/**
 * Pure-JVM derived cup count estimator for bean inventory batches.
 * Never mutates persisted inventory, metadata, sync payloads, or backups.
 *
 * Single-cup reference dose priority:
 *   1. BeanMetadataStore.defaultDoseMg (> 0)
 *   2. Latest BrewJournal entry for the same beanId with doseMg > 0
 *   3. Latest BeanInventory CONSUME event for any batch of the same beanId (-deltaMg > 0)
 *   4. Brew style fallback: HAND -> 15g; ESP / OMNI / unset -> 18g
 */
internal object BeanCupEstimate {
    const val DEFAULT_DOSE_HAND_MG: Long = 15_000L
    const val DEFAULT_DOSE_ESP_MG: Long = 18_000L
    const val DEFAULT_DOSE_OMNI_MG: Long = 18_000L

    enum class DoseSource {
        DEFAULT_DOSE,
        JOURNAL_LAST,
        LEDGER_LAST,
        BREW_STYLE_FALLBACK,
    }

    data class ResolvedDose(
        val doseMg: Long,
        val source: DoseSource,
    )

    data class Estimate(
        val effectiveTotalMg: Long,
        val balanceMg: Long,
        val consumedMg: Long,
        val doseMg: Long,
        val doseSource: DoseSource,
        val totalCups: Int,
        val remainingCups: Int,
        val isLessThanOneCup: Boolean,
    ) {
        val remainingRatio: Double
            get() = if (effectiveTotalMg > 0L) balanceMg.toDouble() / effectiveTotalMg.toDouble() else 0.0

        val remainingCupsDisplay: String
            get() = if (isLessThanOneCup) "<1" else remainingCups.toString()

        val useSingularUnit: Boolean
            get() = isLessThanOneCup || remainingCups == 1
    }

    /** Pre-indexed latest-dose lookup to keep multi-batch list & header calculations O(N). */
    class DoseLookup(
        journalEntries: List<BrewJournal.Entry>,
        inventoryBatches: List<BatchBalance>,
        inventoryEvents: List<InventoryEvent>,
    ) {
        private val latestJournalDoseByBeanId: Map<String, Long>
        private val latestLedgerDoseByBeanId: Map<String, Long>

        init {
            val journalMap = HashMap<String, Long>()
            journalEntries
                .asSequence()
                .sortedWith(
                    compareByDescending<BrewJournal.Entry> { it.observation.startedAtMs }
                        .thenBy { it.observation.id },
                )
                .forEach { entry ->
                    val beanId = entry.notes.beanId?.trim()?.takeIf(String::isNotEmpty) ?: return@forEach
                    val dose = entry.notes.doseMg?.takeIf { it > 0L } ?: return@forEach
                    journalMap.putIfAbsent(beanId, dose)
                }
            latestJournalDoseByBeanId = journalMap

            val beanIdByBatchId = HashMap<String, String>(inventoryBatches.size * 2)
            inventoryBatches.forEach { bb -> beanIdByBatchId[bb.batch.id] = bb.batch.bean.id }
            val ledgerMap = HashMap<String, Long>()
            for (index in inventoryEvents.lastIndex downTo 0) {
                val event = inventoryEvents[index]
                if (event.kind != InventoryEventKind.CONSUME || event.deltaMg >= 0L) continue
                val beanId = beanIdByBatchId[event.batchId] ?: continue
                if (event.deltaMg == Long.MIN_VALUE) continue
                val dose = -event.deltaMg
                if (dose > 0L) ledgerMap.putIfAbsent(beanId, dose)
            }
            latestLedgerDoseByBeanId = ledgerMap
        }

        fun resolveDose(
            beanId: String,
            beanMeta: BeanMetadataStore.Metadata?,
        ): ResolvedDose = resolveDose(
            defaultDoseMg = beanMeta?.defaultDoseMg,
            latestJournalDoseMg = latestJournalDoseByBeanId[beanId],
            latestLedgerConsumeMg = latestLedgerDoseByBeanId[beanId],
            brewStyle = beanMeta?.brewStyle,
        )
    }

    fun fallbackDoseMg(brewStyle: String?): Long =
        when (brewStyle?.trim()?.uppercase(Locale.ROOT)) {
            BeanMetadataStore.STYLE_HAND -> DEFAULT_DOSE_HAND_MG
            BeanMetadataStore.STYLE_ESP -> DEFAULT_DOSE_ESP_MG
            BeanMetadataStore.STYLE_OMNI -> DEFAULT_DOSE_OMNI_MG
            else -> DEFAULT_DOSE_ESP_MG
        }

    fun resolveDose(
        defaultDoseMg: Long?,
        latestJournalDoseMg: Long?,
        latestLedgerConsumeMg: Long?,
        brewStyle: String?,
    ): ResolvedDose {
        defaultDoseMg?.takeIf { it > 0L }?.let { return ResolvedDose(it, DoseSource.DEFAULT_DOSE) }
        latestJournalDoseMg?.takeIf { it > 0L }?.let { return ResolvedDose(it, DoseSource.JOURNAL_LAST) }
        latestLedgerConsumeMg?.takeIf { it > 0L }?.let { return ResolvedDose(it, DoseSource.LEDGER_LAST) }
        return ResolvedDose(fallbackDoseMg(brewStyle), DoseSource.BREW_STYLE_FALLBACK)
    }

    fun estimate(
        initialMg: Long,
        balanceMg: Long,
        dose: ResolvedDose,
    ): Estimate? {
        if (dose.doseMg <= 0L) return null
        val safeBalance = balanceMg.coerceAtLeast(0L)
        val effectiveTotalMg = maxOf(initialMg.coerceAtLeast(0L), safeBalance)
        if (effectiveTotalMg <= 0L) return null
        val consumedMg = (effectiveTotalMg - safeBalance).coerceAtLeast(0L)
        val totalCups = (effectiveTotalMg / dose.doseMg).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val remainingCups = (safeBalance / dose.doseMg).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val isLessThanOneCup = safeBalance > 0L && safeBalance < dose.doseMg
        return Estimate(
            effectiveTotalMg = effectiveTotalMg,
            balanceMg = safeBalance,
            consumedMg = consumedMg,
            doseMg = dose.doseMg,
            doseSource = dose.source,
            totalCups = totalCups,
            remainingCups = remainingCups,
            isLessThanOneCup = isLessThanOneCup,
        )
    }

    fun estimateForBatch(
        batch: BatchBalance,
        beanMeta: BeanMetadataStore.Metadata?,
        lookup: DoseLookup,
    ): Estimate? = estimate(
        initialMg = batch.batch.initialMg,
        balanceMg = batch.balanceMg,
        dose = lookup.resolveDose(batch.batch.bean.id, beanMeta),
    )

    data class InventoryCupSummary(
        val totalRemainingCups: Int,
        val isLessThanOneCup: Boolean,
    )

    fun estimateForEntry(
        initialMg: Long?,
        defaultDoseMg: Long?,
        brewStyle: String?,
    ): Estimate? {
        val total = initialMg?.takeIf { it > 0L } ?: return null
        val dose = resolveDose(
            defaultDoseMg = defaultDoseMg,
            latestJournalDoseMg = null,
            latestLedgerConsumeMg = null,
            brewStyle = brewStyle,
        )
        return estimate(initialMg = total, balanceMg = total, dose = dose)
    }

    /**
     * Edit-mode preview for an existing batch: keeps live [balanceMg] and reuses the full 4-level
     * reference dose fallback (input defaultDoseMg > BrewJournal > Inventory CONSUME > brewStyle)
     * so the edit screen stays consistent with the detail screen.
     */
    fun estimateForEditBatch(
        initialMg: Long?,
        balanceMg: Long,
        defaultDoseMg: Long?,
        brewStyle: String?,
        beanId: String,
        lookup: DoseLookup,
    ): Estimate? {
        val baseInitial = initialMg?.takeIf { it > 0L } ?: return null
        val dose = lookup.resolveDose(
            beanId = beanId,
            beanMeta = BeanMetadataStore.Metadata(
                defaultDoseMg = defaultDoseMg?.takeIf { it > 0L },
                brewStyle = brewStyle.orEmpty(),
            ),
        )
        return estimate(initialMg = baseInitial, balanceMg = balanceMg, dose = dose)
    }

    /**
     * Aggregates total remaining whole cups across [batches], computing each batch against its own
     * reference dose (floor-divided, so batches with < 1 cup contribute 0 to whole-cup total).
     * Returns null when no batch has a valid cup estimate.
     */
    fun totalRemainingCups(
        batches: List<BatchBalance>,
        metadataForBean: (String) -> BeanMetadataStore.Metadata?,
        lookup: DoseLookup,
    ): Int? {
        var total = 0
        var hasValid = false
        for (batch in batches) {
            val est = estimateForBatch(batch, metadataForBean(batch.batch.bean.id), lookup) ?: continue
            hasValid = true
            total += est.remainingCups
        }
        return if (hasValid) total else null
    }

    /**
     * Inventory header summary:
     * - Returns null when total remaining weight <= 0 (omit cup suffix cleanly).
     * - Returns `isLessThanOneCup = true` when total remaining weight > 0 but every batch is < 1 cup
     *   (total whole cups == 0), avoiding awkward "10 g left · ~0 cups".
     * - Otherwise returns the summed whole cups across active batches.
     */
    fun summarizeInventoryCups(
        batches: List<BatchBalance>,
        metadataForBean: (String) -> BeanMetadataStore.Metadata?,
        lookup: DoseLookup,
    ): InventoryCupSummary? {
        val totalBalanceMg = batches.sumOf { it.balanceMg.coerceAtLeast(0L) }
        if (totalBalanceMg <= 0L) return null
        val totalCups = totalRemainingCups(batches, metadataForBean, lookup) ?: return null
        return InventoryCupSummary(
            totalRemainingCups = totalCups,
            isLessThanOneCup = totalCups == 0,
        )
    }
}
