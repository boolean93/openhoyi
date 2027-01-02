package io.openhoyi.mobile

import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryEventKind
import java.util.UUID

/**
 * Shared pure-Kotlin transactional operations and lossless undo tokens for bean stock calibration,
 * batch lifecycle (mark done / restore / soft delete), default bean, prepared dose, and shot cleanup.
 *
 * Guarantees:
 * - Never mutates or removes historical events in the immutable [BeanInventory] ledger.
 * - Refuses destructive/zeroing changes on any batch currently claimed by an active extraction.
 * - Keeps [DefaultBeanPreference] and deferred [BeanPreparation] consistent after archive/delete/zero.
 */
internal object BeanLifecycleOps {

    data class StockAdjustSpec(
        val batchId: String,
        val targetMg: Long,
        val reason: String,
        val markDone: Boolean = false,
        val expectedBalanceMg: Long? = null,
    )

    data class StockAdjustAppliedItem(
        val batchId: String,
        val deltaMg: Long,
        val previousBatchMeta: BeanMetadataStore.BatchMetadata,
        val metaChanged: Boolean,
    )

    data class StockAdjustUndo(
        val items: List<StockAdjustAppliedItem>,
        val previousDefaultBean: DefaultBeanPreference.Config?,
        val defaultBeanChanged: Boolean,
        val cancelledPreparation: BeanPreparation.Dose?,
    )

    data class LifecycleAppliedItem(
        val batchId: String,
        val zeroedDeltaMg: Long,
        val previousBatchMeta: BeanMetadataStore.BatchMetadata,
    )

    data class LifecycleUndo(
        val action: String,
        val items: List<LifecycleAppliedItem>,
        val previousDefaultBean: DefaultBeanPreference.Config?,
        val defaultBeanChanged: Boolean,
        val cancelledPreparation: BeanPreparation.Dose?,
    )

    data class DefaultBeanUndo(
        val previousConfig: DefaultBeanPreference.Config?,
        val targetBeanId: String?,
        val previousDefaultDoseMg: Long?,
        val doseUpdated: Boolean,
    )

    data class PreparationUndo(
        val previousDose: BeanPreparation.Dose?,
    )

    data class ShotCleanupSpec(
        val shotId: String,
        val revertBeans: Boolean,
    )

    data class ShotCleanupAppliedItem(
        val shotId: String,
        val journalEntry: BrewJournal.Entry?,
        val historyEntry: ShotHistory.Entry?,
        val samplePoints: List<ShotPoint>,
        val refundedBatchId: String?,
        val refundedMg: Long,
    )

    data class ShotCleanupUndo(
        val items: List<ShotCleanupAppliedItem>,
    )

    fun isBatchInActiveExtraction(batchId: String, preparation: BeanPreparation?): Boolean {
        val cur = preparation?.current() ?: return false
        return cur.batchId == batchId && cur.shotId != null && !cur.associated
    }

    fun adjustStock(
        specs: List<StockAdjustSpec>,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        preparation: BeanPreparation? = null,
        defaultBean: DefaultBeanPreference? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): StockAdjustUndo {
        require(specs.isNotEmpty()) { "At least one stock adjustment is required" }
        require(specs.map { it.batchId }.distinct().size == specs.size) { "Duplicate batchId in stock adjustment" }
        val now = clock()
        return synchronized(inventory) {
            val currentById = inventory.batches().associateBy { it.batch.id }
            val validated = specs.map { spec ->
                val batchBalance = requireNotNull(currentById[spec.batchId]) { "Batch not found: ${spec.batchId}" }
                require(!metadata.isDeleted(spec.batchId)) { "Batch is deleted: ${spec.batchId}" }
                require(spec.targetMg >= 0L) { "Target stock must be non-negative" }
                require(spec.reason.isNotBlank() && spec.reason.length <= 4096) { "Adjustment reason required" }
                if (spec.expectedBalanceMg != null) {
                    check(batchBalance.balanceMg == spec.expectedBalanceMg) { "Batch balance changed concurrently" }
                }
                if (spec.markDone || spec.targetMg == 0L) {
                    check(!isBatchInActiveExtraction(spec.batchId, preparation)) { "Batch is in active extraction" }
                }
                val deltaMg = spec.targetMg - batchBalance.balanceMg
                val prevMeta = metadata.batchMetadataOf(spec.batchId)
                val statusChanges = spec.markDone && (
                    !prevMeta.archived ||
                        BeanMetadataStore.effectiveStorageStatus(prevMeta) != BeanMetadataStore.STATUS_DONE
                    )
                require(deltaMg != 0L || statusChanges) { "No stock or status change for ${spec.batchId}" }
                Triple(spec, deltaMg, prevMeta)
            }

            val previousDefault = defaultBean?.current()
            var cancelledPrep: BeanPreparation.Dose? = null
            val applied = mutableListOf<StockAdjustAppliedItem>()
            for ((spec, deltaMg, prevMeta) in validated) {
                if (deltaMg != 0L) {
                    inventory.adjust(
                        eventId = "ai-adj:${UUID.randomUUID()}",
                        batchId = spec.batchId,
                        deltaMg = deltaMg,
                        reason = spec.reason.trim(),
                        occurredAtEpochMs = now,
                    )
                }
                val metaChanged = spec.markDone && (
                    !prevMeta.archived ||
                        BeanMetadataStore.effectiveStorageStatus(prevMeta) != BeanMetadataStore.STATUS_DONE
                    )
                if (spec.markDone) {
                    metadata.markDoneAndArchive(spec.batchId, updatedAtMs = now)
                }
                val prep = preparation?.current()
                if (prep != null && prep.batchId == spec.batchId && prep.shotId == null && prep.deductOnBrew &&
                    (spec.markDone || spec.targetMg == 0L || prep.amountMg > spec.targetMg)
                ) {
                    if (runCatching { preparation.cancel() }.isSuccess) {
                        cancelledPrep = prep
                    }
                }
                applied += StockAdjustAppliedItem(
                    batchId = spec.batchId,
                    deltaMg = deltaMg,
                    previousBatchMeta = prevMeta,
                    metaChanged = metaChanged,
                )
            }
            val defaultChanged = reconcileDefaultBeanAfterMutation(inventory, metadata, defaultBean, preparation)
            StockAdjustUndo(
                items = applied,
                previousDefaultBean = previousDefault,
                defaultBeanChanged = defaultChanged,
                cancelledPreparation = cancelledPrep,
            )
        }
    }

    fun undoStockAdjust(
        undo: StockAdjustUndo,
        undoReason: String,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        preparation: BeanPreparation? = null,
        defaultBean: DefaultBeanPreference? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): Boolean {
        val now = clock()
        return synchronized(inventory) {
            val currentById = inventory.batches().associateBy { it.batch.id }
            // Verify every reverse delta can be applied without going negative.
            for (item in undo.items) {
                val cur = currentById[item.batchId] ?: return@synchronized false
                if (item.deltaMg != 0L && cur.balanceMg - item.deltaMg < 0L) {
                    return@synchronized false
                }
            }
            for (item in undo.items) {
                if (item.deltaMg != 0L) {
                    inventory.adjust(
                        eventId = "ai-adj-undo:${UUID.randomUUID()}",
                        batchId = item.batchId,
                        deltaMg = -item.deltaMg,
                        reason = undoReason,
                        occurredAtEpochMs = now,
                    )
                }
                if (item.metaChanged) {
                    metadata.putBatchMetadata(item.batchId, item.previousBatchMeta)
                }
            }
            if (undo.defaultBeanChanged) {
                restoreDefaultBean(defaultBean, undo.previousDefaultBean)
            }
            restorePreparationIfVacant(preparation, undo.cancelledPreparation, inventory)
            true
        }
    }

    fun markDoneBatches(
        batchIds: List<String>,
        zeroRemaining: Boolean,
        zeroReason: String,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        preparation: BeanPreparation? = null,
        defaultBean: DefaultBeanPreference? = null,
        expectedBalances: Map<String, Long>? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): LifecycleUndo {
        require(batchIds.isNotEmpty()) { "At least one batchId is required" }
        val distinctIds = batchIds.distinct()
        val now = clock()
        return synchronized(inventory) {
            val currentById = inventory.batches().associateBy { it.batch.id }
            for (id in distinctIds) {
                val bb = requireNotNull(currentById[id]) { "Batch not found: $id" }
                require(!metadata.isDeleted(id)) { "Batch is deleted: $id" }
                check(!isBatchInActiveExtraction(id, preparation)) { "Batch is in active extraction: $id" }
                expectedBalances?.get(id)?.let { expected ->
                    check(bb.balanceMg == expected) { "Batch balance changed concurrently: $id" }
                }
            }
            val previousDefault = defaultBean?.current()
            var cancelledPrep: BeanPreparation.Dose? = null
            val applied = mutableListOf<LifecycleAppliedItem>()
            for (id in distinctIds) {
                val bb = currentById.getValue(id)
                val prevMeta = metadata.batchMetadataOf(id)
                var zeroedDelta = 0L
                if (zeroRemaining && bb.balanceMg > 0L) {
                    zeroedDelta = -bb.balanceMg
                    inventory.adjust(
                        eventId = "ai-done:${UUID.randomUUID()}",
                        batchId = id,
                        deltaMg = zeroedDelta,
                        reason = zeroReason.ifBlank { "Marked finished" },
                        occurredAtEpochMs = now,
                    )
                }
                metadata.markDoneAndArchive(id, updatedAtMs = now)
                val prep = preparation?.current()
                if (prep != null && prep.batchId == id && prep.shotId == null && prep.deductOnBrew) {
                    if (runCatching { preparation.cancel() }.isSuccess) {
                        cancelledPrep = prep
                    }
                }
                applied += LifecycleAppliedItem(id, zeroedDelta, prevMeta)
            }
            val defaultChanged = reconcileDefaultBeanAfterMutation(inventory, metadata, defaultBean, preparation)
            LifecycleUndo(
                action = "mark_done",
                items = applied,
                previousDefaultBean = previousDefault,
                defaultBeanChanged = defaultChanged,
                cancelledPreparation = cancelledPrep,
            )
        }
    }

    fun restoreBatches(
        batchIds: List<String>,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        clock: () -> Long = System::currentTimeMillis,
    ): LifecycleUndo {
        require(batchIds.isNotEmpty()) { "At least one batchId is required" }
        val distinctIds = batchIds.distinct()
        val now = clock()
        return synchronized(inventory) {
            val currentById = inventory.batches().associateBy { it.batch.id }
            for (id in distinctIds) {
                require(id in currentById) { "Batch not found: $id" }
            }
            val applied = distinctIds.map { id ->
                val prevMeta = metadata.batchMetadataOf(id)
                metadata.restore(id, updatedAtMs = now)
                LifecycleAppliedItem(id, 0L, prevMeta)
            }
            LifecycleUndo(
                action = "restore",
                items = applied,
                previousDefaultBean = null,
                defaultBeanChanged = false,
                cancelledPreparation = null,
            )
        }
    }

    fun softDeleteBatches(
        batchIds: List<String>,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        preparation: BeanPreparation? = null,
        defaultBean: DefaultBeanPreference? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): LifecycleUndo {
        require(batchIds.isNotEmpty()) { "At least one batchId is required" }
        val distinctIds = batchIds.distinct()
        val now = clock()
        return synchronized(inventory) {
            val currentById = inventory.batches().associateBy { it.batch.id }
            for (id in distinctIds) {
                require(id in currentById) { "Batch not found: $id" }
                require(!metadata.isDeleted(id)) { "Batch already deleted: $id" }
                check(!isBatchInActiveExtraction(id, preparation)) { "Batch is in active extraction: $id" }
            }
            val previousDefault = defaultBean?.current()
            var cancelledPrep: BeanPreparation.Dose? = null
            val applied = mutableListOf<LifecycleAppliedItem>()
            for (id in distinctIds) {
                val prevMeta = metadata.batchMetadataOf(id)
                metadata.setDeleted(id, deleted = true, deletedAtMs = now, updatedAtMs = now)
                val prep = preparation?.current()
                if (prep != null && prep.batchId == id && prep.shotId == null && prep.deductOnBrew) {
                    if (runCatching { preparation.cancel() }.isSuccess) {
                        cancelledPrep = prep
                    }
                }
                applied += LifecycleAppliedItem(id, 0L, prevMeta)
            }
            val defaultChanged = reconcileDefaultBeanAfterMutation(inventory, metadata, defaultBean, preparation)
            LifecycleUndo(
                action = "delete",
                items = applied,
                previousDefaultBean = previousDefault,
                defaultBeanChanged = defaultChanged,
                cancelledPreparation = cancelledPrep,
            )
        }
    }

    fun undoLifecycle(
        undo: LifecycleUndo,
        undoReason: String,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        preparation: BeanPreparation? = null,
        defaultBean: DefaultBeanPreference? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): Boolean {
        val now = clock()
        return synchronized(inventory) {
            val currentById = inventory.batches().associateBy { it.batch.id }
            for (item in undo.items) {
                val cur = currentById[item.batchId] ?: return@synchronized false
                if (item.zeroedDeltaMg != 0L && cur.balanceMg - item.zeroedDeltaMg < 0L) {
                    return@synchronized false
                }
            }
            for (item in undo.items) {
                if (item.zeroedDeltaMg != 0L) {
                    inventory.adjust(
                        eventId = "ai-lc-undo:${UUID.randomUUID()}",
                        batchId = item.batchId,
                        deltaMg = -item.zeroedDeltaMg,
                        reason = undoReason,
                        occurredAtEpochMs = now,
                    )
                }
                metadata.putBatchMetadata(item.batchId, item.previousBatchMeta)
            }
            if (undo.defaultBeanChanged) {
                restoreDefaultBean(defaultBean, undo.previousDefaultBean)
            }
            restorePreparationIfVacant(preparation, undo.cancelledPreparation, inventory)
            true
        }
    }

    fun setDefaultBean(
        beanId: String,
        preferredBatchId: String?,
        explicitDoseMg: Long?,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        defaultBean: DefaultBeanPreference,
        preparation: BeanPreparation? = null,
        lastDoseMgForBean: (String) -> Long? = { metadata.defaultDoseMgOf(it) },
        clock: () -> Long = System::currentTimeMillis,
    ): DefaultBeanUndo {
        val activeBatches = inventory.batches().filter {
            it.batch.bean.id == beanId && !metadata.isDeleted(it.batch.id)
        }
        require(activeBatches.isNotEmpty()) { "Bean not found or deleted: $beanId" }
        val resolvedBatchId = preferredBatchId?.takeIf { id -> activeBatches.any { it.batch.id == id } }
            ?: activeBatches.firstOrNull { !metadata.isArchived(it.batch.id) && it.balanceMg > 0L }?.batch?.id
            ?: activeBatches.first().batch.id
        val prevConfig = defaultBean.current()
        val prevDose = metadata.defaultDoseMgOf(beanId)
        val doseMg = DefaultBeanResolver.resolveDoseMg(explicitDoseMg, lastDoseMgForBean(beanId))
        defaultBean.set(beanId = beanId, preferredBatchId = resolvedBatchId, doseMg = doseMg)
        var doseUpdated = false
        if (explicitDoseMg != null && explicitDoseMg != prevDose) {
            metadata.setDefaultDoseMg(beanId, doseMg, updatedAtMs = clock())
            doseUpdated = true
        }
        preparation?.let { prep ->
            val cur = prep.current()
            if (cur != null && cur.shotId == null && cur.deductOnBrew &&
                (cur.beanId == beanId || DefaultBeanResolver.isAutoDefaultEventId(cur.eventId))
            ) {
                runCatching { prep.cancel() }
            }
        }
        return DefaultBeanUndo(prevConfig, beanId, prevDose, doseUpdated)
    }

    fun clearDefaultBean(
        defaultBean: DefaultBeanPreference,
        preparation: BeanPreparation? = null,
    ): DefaultBeanUndo {
        val prevConfig = defaultBean.current()
        defaultBean.clear()
        preparation?.let(DefaultBeanShotBinder::cleanupReleasedDefaultDose)
        return DefaultBeanUndo(prevConfig, null, null, false)
    }

    fun undoDefaultBean(
        undo: DefaultBeanUndo,
        metadata: BeanMetadataStore,
        defaultBean: DefaultBeanPreference,
        clock: () -> Long = System::currentTimeMillis,
    ): Boolean {
        restoreDefaultBean(defaultBean, undo.previousConfig)
        if (undo.doseUpdated && undo.targetBeanId != null) {
            runCatching {
                metadata.setDefaultDoseMg(undo.targetBeanId, undo.previousDefaultDoseMg, updatedAtMs = clock())
            }
        }
        return true
    }

    fun prepareDose(
        batchId: String,
        doseMg: Long,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        preparation: BeanPreparation,
    ): PreparationUndo {
        val cur = preparation.current()
        check(cur?.let { it.shotId != null && !it.associated } != true) { "Active extraction association pending" }
        val batchBalance = requireNotNull(inventory.batches().firstOrNull { it.batch.id == batchId }) {
            "Batch not found: $batchId"
        }
        require(!metadata.isDeleted(batchId)) { "Batch is deleted: $batchId" }
        require(doseMg in 1L..batchBalance.balanceMg) { "Insufficient stock for dose" }
        val previous = cur?.takeIf { it.shotId == null && it.deductOnBrew }
        val bean = batchBalance.batch.bean
        val displayName = metadata.displayNameOf(bean.id) ?: bean.name
        preparation.prepare(
            eventId = "ai-prep-${UUID.randomUUID()}",
            batchId = batchId,
            beanId = bean.id,
            beanName = displayName,
            amountMg = doseMg,
            inventory = inventory,
        )
        return PreparationUndo(previous)
    }

    fun clearPreparation(preparation: BeanPreparation): PreparationUndo {
        val cur = preparation.current()
        check(cur?.let { it.shotId != null && !it.associated } != true) { "Active extraction association pending" }
        val previous = cur?.takeIf { it.shotId == null && it.deductOnBrew }
        preparation.cancel()
        return PreparationUndo(previous)
    }

    fun undoPreparation(
        undo: PreparationUndo,
        inventory: BeanInventory,
        preparation: BeanPreparation,
    ): Boolean {
        val cur = preparation.current()
        if (cur != null && cur.shotId != null && !cur.associated) return false
        return runCatching {
            if (undo.previousDose == null) {
                preparation.cancel()
            } else {
                val prev = undo.previousDose
                preparation.prepare(
                    eventId = "ai-prep-undo-${UUID.randomUUID()}",
                    batchId = prev.batchId,
                    beanId = prev.beanId,
                    beanName = prev.beanName,
                    amountMg = prev.amountMg,
                    inventory = inventory,
                )
            }
            true
        }.getOrDefault(false)
    }

    fun cleanupShots(
        specs: List<ShotCleanupSpec>,
        journal: BrewJournal,
        history: ShotHistory?,
        samples: ShotSamplesStore? = null,
        samplesRepository: ShotSamplesRepository? = null,
        inventory: BeanInventory?,
        preparation: BeanPreparation?,
        defaultBean: DefaultBeanPreference?,
        revertReason: String,
        onShotReverted: (String) -> Unit = {},
    ): ShotCleanupUndo {
        require(specs.isNotEmpty()) { "At least one shotId is required" }
        val distinctSpecs = specs.distinctBy { it.shotId }
        // Guard: refuse if any shot is active or has an unassociated pending preparation claim.
        for (spec in distinctSpecs) {
            check(history?.isActive(spec.shotId) != true) { "Shot is currently active: ${spec.shotId}" }
            val pendingDose = preparation?.current()
            check(pendingDose == null || pendingDose.shotId != spec.shotId || pendingDose.associated) {
                "Shot has unsettled bean association: ${spec.shotId}"
            }
            check(journal.find(spec.shotId) != null || history?.contains(spec.shotId) == true) {
                "Shot not found: ${spec.shotId}"
            }
        }
        val applied = mutableListOf<ShotCleanupAppliedItem>()
        for (spec in distinctSpecs) {
            val journalEntry = journal.find(spec.shotId)
            val historyEntry = history?.find(spec.shotId)
            val samplePoints = runCatching {
                samplesRepository?.load(spec.shotId) ?: samples?.load(spec.shotId).orEmpty()
            }.getOrDefault(emptyList())
            var refundedBatchId: String? = null
            var refundedMg = 0L

            if (spec.revertBeans && preparation != null && inventory != null &&
                preparation.canRevertShot(spec.shotId, inventory)
            ) {
                val consumeEvent = inventory.events().firstOrNull {
                    it.eventId == BeanPreparation.consumeEventId(spec.shotId) &&
                        it.kind == InventoryEventKind.CONSUME && it.deltaMg < 0L
                }
                val outcome = DefaultBeanShotBinder.revertSettledShot(
                    shotId = spec.shotId,
                    preparation = preparation,
                    inventory = inventory,
                    journal = journal,
                    preference = defaultBean,
                    reason = revertReason,
                )
                if (outcome == BeanPreparation.RevertOutcome.REVERTED && consumeEvent != null) {
                    refundedBatchId = consumeEvent.batchId
                    refundedMg = -consumeEvent.deltaMg
                }
            }

            if (history != null && history.contains(spec.shotId)) {
                history.delete(spec.shotId)
            }
            if (journal.find(spec.shotId) != null) {
                journal.delete(spec.shotId)
            }
            runCatching { samplesRepository?.delete(spec.shotId) ?: samples?.delete(spec.shotId) }
            runCatching { onShotReverted(spec.shotId) }

            applied += ShotCleanupAppliedItem(
                shotId = spec.shotId,
                journalEntry = journalEntry,
                historyEntry = historyEntry,
                samplePoints = samplePoints,
                refundedBatchId = refundedBatchId,
                refundedMg = refundedMg,
            )
        }
        return ShotCleanupUndo(applied)
    }

    fun undoShotCleanup(
        undo: ShotCleanupUndo,
        undoReason: String,
        journal: BrewJournal,
        history: ShotHistory?,
        samples: ShotSamplesStore? = null,
        samplesRepository: ShotSamplesRepository? = null,
        inventory: BeanInventory?,
        clock: () -> Long = System::currentTimeMillis,
    ): Boolean {
        val now = clock()
        // Check inventory balance first if we need to re-deduct refunded beans.
        if (inventory != null) {
            synchronized(inventory) {
                val byId = inventory.batches().associateBy { it.batch.id }
                for (item in undo.items) {
                    if (item.refundedBatchId != null && item.refundedMg > 0L) {
                        val cur = byId[item.refundedBatchId] ?: return false
                        if (cur.balanceMg < item.refundedMg) return false
                    }
                }
            }
        }
        for (item in undo.items) {
            item.journalEntry?.let { journal.restore(it) }
            item.historyEntry?.let { history?.restore(it) }
            if (item.samplePoints.isNotEmpty()) {
                runCatching {
                    samplesRepository?.save(item.shotId, item.samplePoints)
                        ?: samples?.save(item.shotId, item.samplePoints)
                }
            }
            if (item.refundedBatchId != null && item.refundedMg > 0L && inventory != null) {
                inventory.adjust(
                    eventId = "shot-cleanup-undo:${item.shotId}:${UUID.randomUUID()}",
                    batchId = item.refundedBatchId,
                    deltaMg = -item.refundedMg,
                    reason = undoReason,
                    occurredAtEpochMs = now,
                )
            }
        }
        return true
    }

    private fun reconcileDefaultBeanAfterMutation(
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        defaultBean: DefaultBeanPreference?,
        preparation: BeanPreparation?,
    ): Boolean {
        val cfg = defaultBean?.current() ?: return false
        val remainingActive = inventory.batches().filter { bb ->
            bb.batch.bean.id == cfg.beanId &&
                !metadata.isDeleted(bb.batch.id) &&
                !metadata.isArchived(bb.batch.id) &&
                BeanMetadataStore.effectiveStorageStatus(metadata.batchMetadataOf(bb.batch.id)) !in setOf(
                    BeanMetadataStore.STATUS_DONE,
                    BeanMetadataStore.STATUS_FROZEN,
                )
        }
        if (remainingActive.isEmpty()) {
            defaultBean.clear()
            preparation?.let(DefaultBeanShotBinder::cleanupReleasedDefaultDose)
            return true
        }
        if (cfg.preferredBatchId != null && remainingActive.none { it.batch.id == cfg.preferredBatchId }) {
            val replacement = remainingActive.firstOrNull { it.balanceMg > 0L }?.batch?.id
                ?: remainingActive.first().batch.id
            return defaultBean.updatePreferredBatchIfMatches(cfg.beanId, replacement)
        }
        return false
    }

    private fun restoreDefaultBean(
        defaultBean: DefaultBeanPreference?,
        previous: DefaultBeanPreference.Config?,
    ) {
        if (defaultBean == null) return
        if (previous == null) {
            defaultBean.clear()
        } else {
            defaultBean.set(
                beanId = previous.beanId,
                preferredBatchId = previous.preferredBatchId,
                doseMg = previous.doseMg,
            )
        }
    }

    private fun restorePreparationIfVacant(
        preparation: BeanPreparation?,
        previous: BeanPreparation.Dose?,
        inventory: BeanInventory,
    ) {
        if (preparation == null || previous == null) return
        if (preparation.current() != null) return
        runCatching {
            preparation.prepare(
                eventId = "ai-prep-restore-${UUID.randomUUID()}",
                batchId = previous.batchId,
                beanId = previous.beanId,
                beanName = previous.beanName,
                amountMg = previous.amountMg,
                inventory = inventory,
            )
        }
    }
}
