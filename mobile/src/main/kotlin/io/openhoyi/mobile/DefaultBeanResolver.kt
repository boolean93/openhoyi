package io.openhoyi.mobile

import io.openhoyi.bean.BeanInventory

/**
 * Pure-Kotlin resolver and shot binder for the persistent default extraction coffee bean.
 *
 * Strict 3-tier precedence:
 * 1. Explicit single-cup preparation (`BeanPreparation.current()` with `shotId == null`)
 * 2. In-memory single-shot skip (`skipNextShot == true`, when default bean is otherwise ready)
 * 3. Persistent default bean (`DefaultBeanPreference`), auto-rolling over to another active
 *    batch of the same bean when the preferred batch is depleted or archived.
 */
internal object DefaultBeanResolver {
    const val FALLBACK_DOSE_MG: Long = DefaultBeanPreference.FALLBACK_DOSE_MG
    const val DEFAULT_BEAN_EVENT_PREFIX: String = "default-bean:"

    data class BatchSnapshot(
        val batchId: String,
        val beanId: String,
        val beanName: String,
        val balanceMg: Long,
        val archived: Boolean,
        val storageStatus: String = "",
        val openedOnEpochDay: Long? = null,
        val roastedOnEpochDay: Long? = null,
        val purchasedOnEpochDay: Long? = null,
    ) {
        val isDisabled: Boolean
            get() = archived ||
                storageStatus.equals(BeanMetadataStore.STATUS_DONE, ignoreCase = true) ||
                storageStatus.equals(BeanMetadataStore.STATUS_FROZEN, ignoreCase = true)
    }

    private val earliestOpenedComparator = Comparator<BatchSnapshot> { a, b ->
        compareNullableEpochDay(a.openedOnEpochDay, b.openedOnEpochDay)
            .takeIf { it != 0 }
            ?: compareNullableEpochDay(a.roastedOnEpochDay, b.roastedOnEpochDay)
                .takeIf { it != 0 }
            ?: compareNullableEpochDay(a.purchasedOnEpochDay, b.purchasedOnEpochDay)
    }

    private fun compareNullableEpochDay(a: Long?, b: Long?): Int = when {
        a != null && b != null -> a.compareTo(b)
        a != null -> -1
        b != null -> 1
        else -> 0
    }

    sealed interface EffectiveBeanState {
        /** Highest priority: explicit single-cup BeanPreparation override. */
        data class ExplicitOverride(
            val dose: BeanPreparation.Dose,
            val defaultBeanId: String? = null,
            val defaultBeanName: String? = null,
        ) : EffectiveBeanState {
            val overridesDifferentDefault: Boolean
                get() = !defaultBeanId.isNullOrBlank() && defaultBeanId != dose.beanId
        }

        /** Second priority: user skipped the default bean for the next real shot only. */
        data class SkippedForNextShot(
            val defaultBeanId: String,
            val defaultBeanName: String,
            val defaultDoseMg: Long,
            val readyBatchId: String,
        ) : EffectiveBeanState

        /** Third priority: default bean is stocked and ready for automatic claim on brew start. */
        data class DefaultReady(
            val batchId: String,
            val beanId: String,
            val beanName: String,
            val doseMg: Long,
        ) : EffectiveBeanState

        /** Fallback warning: active batch exists but has less than requested dose remaining (> 0). */
        data class DefaultInsufficient(
            val batchId: String,
            val beanId: String,
            val beanName: String,
            val remainingMg: Long,
            val requestedDoseMg: Long,
        ) : EffectiveBeanState

        /** Fallback warning: active batch exists but all active batches are at 0g. */
        data class DefaultDepleted(
            val beanId: String,
            val beanName: String,
        ) : EffectiveBeanState

        /** Fallback warning: all batches for this bean are archived/frozen/done. */
        data class DefaultArchived(
            val beanId: String,
            val beanName: String,
        ) : EffectiveBeanState

        /** Fallback warning: configured bean ID no longer exists in inventory. */
        data class DefaultMissing(
            val beanId: String,
            val beanName: String? = null,
        ) : EffectiveBeanState

        /** No default bean and no explicit next-cup preparation. */
        data object None : EffectiveBeanState
    }

    fun isAutoDefaultEventId(eventId: String?): Boolean =
        eventId != null && eventId.startsWith(DEFAULT_BEAN_EVENT_PREFIX)

    fun resolveDoseMg(
        configuredDoseMg: Long?,
        lastDoseMg: Long?,
    ): Long = configuredDoseMg?.takeIf { it > 0L }
        ?: lastDoseMg?.takeIf { it > 0L }
        ?: FALLBACK_DOSE_MG

    fun resolve(
        defaultConfig: DefaultBeanPreference.Config?,
        skipNextShot: Boolean,
        explicitPendingDose: BeanPreparation.Dose?,
        batches: List<BatchSnapshot>,
        lastDoseMgForBean: (String) -> Long? = { null },
        beanDisplayNameFor: (beanId: String, fallback: String?) -> String? = { _, fallback -> fallback },
    ): EffectiveBeanState {
        val defaultDisplayName = defaultConfig?.let { cfg ->
            val fallbackName = batches.firstOrNull { it.beanId == cfg.beanId }?.beanName
            beanDisplayNameFor(cfg.beanId, fallbackName)?.takeIf { it.isNotBlank() } ?: fallbackName
        }

        if (explicitPendingDose != null && explicitPendingDose.shotId == null) {
            return EffectiveBeanState.ExplicitOverride(
                dose = explicitPendingDose,
                defaultBeanId = defaultConfig?.beanId,
                defaultBeanName = defaultDisplayName,
            )
        }

        if (defaultConfig == null) {
            return EffectiveBeanState.None
        }

        val defaultState = evaluateDefaultBean(
            config = defaultConfig,
            batches = batches,
            lastDoseMg = lastDoseMgForBean(defaultConfig.beanId),
            displayName = defaultDisplayName,
        )

        if (skipNextShot && defaultState is EffectiveBeanState.DefaultReady) {
            return EffectiveBeanState.SkippedForNextShot(
                defaultBeanId = defaultState.beanId,
                defaultBeanName = defaultState.beanName,
                defaultDoseMg = defaultState.doseMg,
                readyBatchId = defaultState.batchId,
            )
        }

        return defaultState
    }

    private fun evaluateDefaultBean(
        config: DefaultBeanPreference.Config,
        batches: List<BatchSnapshot>,
        lastDoseMg: Long?,
        displayName: String?,
    ): EffectiveBeanState {
        val beanId = config.beanId
        val doseMg = resolveDoseMg(config.doseMg, lastDoseMg)
        val beanBatches = batches.filter { it.beanId == beanId }
        if (beanBatches.isEmpty()) {
            return EffectiveBeanState.DefaultMissing(
                beanId = beanId,
                beanName = displayName?.takeIf { it.isNotBlank() },
            )
        }
        val resolvedName = displayName?.takeIf { it.isNotBlank() } ?: beanBatches.first().beanName
        val activeBatches = beanBatches.filter { !it.isDisabled }
        if (activeBatches.isEmpty()) {
            return EffectiveBeanState.DefaultArchived(
                beanId = beanId,
                beanName = resolvedName,
            )
        }

        val preferred = config.preferredBatchId?.let { id -> activeBatches.firstOrNull { it.batchId == id } }
        if (preferred != null && preferred.balanceMg >= doseMg) {
            return EffectiveBeanState.DefaultReady(
                batchId = preferred.batchId,
                beanId = beanId,
                beanName = resolvedName,
                doseMg = doseMg,
            )
        }

        val earliestEligible = activeBatches
            .filter { it.balanceMg >= doseMg }
            .minWithOrNull(earliestOpenedComparator)
        if (earliestEligible != null) {
            return EffectiveBeanState.DefaultReady(
                batchId = earliestEligible.batchId,
                beanId = beanId,
                beanName = resolvedName,
                doseMg = doseMg,
            )
        }

        val highestRemaining = activeBatches.maxByOrNull { it.balanceMg }
        if (highestRemaining != null && highestRemaining.balanceMg > 0L) {
            return EffectiveBeanState.DefaultInsufficient(
                batchId = highestRemaining.batchId,
                beanId = beanId,
                beanName = resolvedName,
                remainingMg = highestRemaining.balanceMg,
                requestedDoseMg = doseMg,
            )
        }
        return EffectiveBeanState.DefaultDepleted(
            beanId = beanId,
            beanName = resolvedName,
        )
    }

    /**
     * Determines whether a bean inventory list row should show the solid "默认" badge.
     * Archived/disabled old batches never show the badge; when an active batch is resolved as the
     * current target (ready or highest-remaining insufficient batch), only that active batch row is badged.
     */
    fun shouldShowListDefaultBadge(
        batchId: String,
        beanId: String,
        isDisabled: Boolean,
        defaultBeanId: String?,
        resolvedTargetBatchId: String?,
    ): Boolean {
        if (isDisabled || defaultBeanId.isNullOrBlank() || beanId != defaultBeanId) return false
        return resolvedTargetBatchId == null || batchId == resolvedTargetBatchId
    }

    fun resolvedDefaultBadgeBatchId(
        defaultConfig: DefaultBeanPreference.Config?,
        batches: List<BatchSnapshot>,
        lastDoseMgForBean: (String) -> Long? = { null },
    ): String? {
        if (defaultConfig == null) return null
        return when (
            val state = evaluateDefaultBean(
                config = defaultConfig,
                batches = batches,
                lastDoseMg = lastDoseMgForBean(defaultConfig.beanId),
                displayName = null,
            )
        ) {
            is EffectiveBeanState.DefaultReady -> state.batchId
            is EffectiveBeanState.DefaultInsufficient -> state.batchId
            else -> null
        }
    }

    fun snapshotsFrom(
        inventory: BeanInventory,
        metadata: BeanMetadataStore?,
    ): List<BatchSnapshot> = inventory.batches()
        .filterNot { metadata?.isDeleted(it.batch.id) == true }
        .map { item ->
        val beanId = item.batch.bean.id
        BatchSnapshot(
            batchId = item.batch.id,
            beanId = beanId,
            beanName = metadata?.displayNameOf(beanId) ?: item.batch.bean.name,
            balanceMg = item.balanceMg,
            archived = metadata?.isArchived(item.batch.id) == true,
            storageStatus = metadata?.effectiveStorageStatus(item.batch.id).orEmpty(),
            openedOnEpochDay = (metadata?.effectiveOpenedOn(item.batch) ?: item.batch.openedOn)?.toEpochDay(),
            roastedOnEpochDay = (metadata?.effectiveRoastedOn(item.batch) ?: item.batch.roastedOn)?.toEpochDay(),
            purchasedOnEpochDay = item.batch.purchasedOn?.toEpochDay(),
        )
    }
}

/**
 * Coordinates automatic claiming, cleanup, dose memory, and skip reset between
 * [DefaultBeanPreference], [BeanPreparation], [BeanInventory], and [BeanMetadataStore].
 */
internal object DefaultBeanShotBinder {
    /**
     * Claims either an explicit ready preparation or materializes and claims the persistent default bean
     * for an App-initiated shot. Never throws on default-bean shortage/errors so extraction is never blocked.
     */
    fun claimForAppShot(
        shotId: String,
        preparation: BeanPreparation,
        inventory: BeanInventory?,
        metadata: BeanMetadataStore?,
        preference: DefaultBeanPreference?,
        lastDoseMgForBean: (String) -> Long? = { metadata?.defaultDoseMgOf(it) },
    ): BeanPreparation.Dose? {
        val explicit = synchronized(preparation) {
            val existing = preparation.current()
            if (existing != null && existing.shotId == null && existing.isReadyForBrew) {
                return@synchronized preparation.claim(shotId)
            }
            if (existing != null && existing.shotId != null && !existing.associated) {
                return null
            }
            null
        }
        if (explicit != null) return explicit

        if (inventory == null || preference == null) return null
        val state = DefaultBeanResolver.resolve(
            defaultConfig = preference.current(),
            skipNextShot = preference.skipNextShot,
            explicitPendingDose = null,
            batches = DefaultBeanResolver.snapshotsFrom(inventory, metadata),
            lastDoseMgForBean = lastDoseMgForBean,
            beanDisplayNameFor = { id, fallback -> metadata?.displayNameOf(id) ?: fallback },
        )
        val ready = state as? DefaultBeanResolver.EffectiveBeanState.DefaultReady ?: return null
        return runCatching {
            synchronized(preparation) {
                val cur = preparation.current()
                if (cur != null && cur.shotId != null && !cur.associated) return@synchronized null
                if (cur != null && cur.shotId == null && cur.isReadyForBrew) {
                    return@synchronized preparation.claim(shotId)
                }
                preparation.prepare(
                    eventId = "${DefaultBeanResolver.DEFAULT_BEAN_EVENT_PREFIX}app:$shotId",
                    batchId = ready.batchId,
                    beanId = ready.beanId,
                    beanName = ready.beanName,
                    amountMg = ready.doseMg,
                    inventory = inventory,
                )
                preparation.claim(shotId)
            }
        }.getOrNull()
    }

    /**
     * Claims either an explicit preparation (preserving the 2-hour passive window) or materializes and
     * immediately claims the persistent default bean (exempt from the 2-hour passive window).
     */
    fun claimForPassiveShot(
        shotId: String,
        preparation: BeanPreparation,
        inventory: BeanInventory?,
        metadata: BeanMetadataStore?,
        preference: DefaultBeanPreference?,
        lastDoseMgForBean: (String) -> Long? = { metadata?.defaultDoseMgOf(it) },
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = BeanPreparation.PASSIVE_CLAIM_WINDOW_MS,
    ): BeanPreparation.Dose? {
        synchronized(preparation) {
            val pending = preparation.current()
            if (pending != null && pending.shotId == null && pending.isReadyForBrew) {
                if (pending.isLegacyPreDeducted && inventory != null) {
                    preparation.verifyConfirmed(inventory)
                }
                return preparation.claimPassive(shotId, nowMs = nowMs, maxAgeMs = maxAgeMs)
            }
            if (pending != null && pending.shotId != null && !pending.associated) {
                return null
            }
        }

        if (inventory == null || preference == null) return null
        val state = DefaultBeanResolver.resolve(
            defaultConfig = preference.current(),
            skipNextShot = preference.skipNextShot,
            explicitPendingDose = null,
            batches = DefaultBeanResolver.snapshotsFrom(inventory, metadata),
            lastDoseMgForBean = lastDoseMgForBean,
            beanDisplayNameFor = { id, fallback -> metadata?.displayNameOf(id) ?: fallback },
        )
        val ready = state as? DefaultBeanResolver.EffectiveBeanState.DefaultReady ?: return null
        return runCatching {
            synchronized(preparation) {
                val cur = preparation.current()
                if (cur != null && cur.shotId != null && !cur.associated) return@synchronized null
                if (cur != null && cur.shotId == null && cur.isReadyForBrew) {
                    return@synchronized preparation.claimPassive(shotId, nowMs = nowMs, maxAgeMs = maxAgeMs)
                }
                preparation.prepare(
                    eventId = "${DefaultBeanResolver.DEFAULT_BEAN_EVENT_PREFIX}passive:$shotId",
                    batchId = ready.batchId,
                    beanId = ready.beanId,
                    beanName = ready.beanName,
                    amountMg = ready.doseMg,
                    inventory = inventory,
                )
                // Freshly materialized for this passive lever shot; always within window while keeping passiveClaimed=true.
                preparation.claimPassive(shotId, nowMs = preparation.readyAtMs() ?: nowMs, maxAgeMs = maxAgeMs)
            }
        }.getOrNull()
    }

    /**
     * Removes any unclaimed preparation that was auto-materialized from the default bean
     * (e.g., after an unsent start rejection or a short-rinse non-extraction release) so it never
     * lingers as a stale explicit single-cup override.
     */
    fun cleanupReleasedDefaultDose(preparation: BeanPreparation): Boolean = runCatching {
        synchronized(preparation) {
            val current = preparation.current() ?: return@synchronized false
            if (current.shotId == null && current.deductOnBrew &&
                DefaultBeanResolver.isAutoDefaultEventId(current.eventId)
            ) {
                preparation.cancel()
                true
            } else {
                false
            }
        }
    }.getOrDefault(false)

    /**
     * Reverts a settled shot while preventing auto-default shots (or historical shots when a default
     * bean is active) from writing back a stale `shotId = null` explicit pending preparation.
     */
    fun revertSettledShot(
        shotId: String,
        preparation: BeanPreparation,
        inventory: BeanInventory,
        journal: BrewJournal,
        preference: DefaultBeanPreference?,
        reason: String,
    ): BeanPreparation.RevertOutcome {
        val current = preparation.current()
        val isMatchingCurrent = current != null && current.shotId == shotId
        val isAutoDefaultShot = isMatchingCurrent && DefaultBeanResolver.isAutoDefaultEventId(current?.eventId)
        val hasActiveDefault = preference?.current() != null
        val restorePending = when {
            isAutoDefaultShot -> false
            isMatchingCurrent -> true
            hasActiveDefault -> false
            else -> true
        }
        val outcome = preparation.revertSettledShot(
            shotId = shotId,
            inventory = inventory,
            journal = journal,
            reason = reason,
            restorePending = restorePending,
        )
        cleanupReleasedDefaultDose(preparation)
        return outcome
    }

    /**
     * Handles post-shot settlement side effects:
     * - Cleans up released auto-default doses on non-extractions (rinse/backflush/aborted).
     * - Remembers updated dose when the default bean completes a normal (non-clearance) extraction.
     * - Resets single-shot skip (`skipNextShot = false`) after a real completed extraction.
     */
    fun onShotFinished(
        completedCup: Boolean,
        evidence: BeanPreparation.ShotEvidence?,
        passiveConfirmed: Boolean,
        settlement: BeanPreparation.SettlementReport?,
        preparation: BeanPreparation?,
        inventory: BeanInventory?,
        metadata: BeanMetadataStore?,
        preference: DefaultBeanPreference?,
        clock: () -> Long = System::currentTimeMillis,
    ) {
        if (settlement?.outcome == BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION && preparation != null) {
            cleanupReleasedDefaultDose(preparation)
        }

        if (preference == null) return

        // Update remembered dose for the default bean on settled deduction, unless it was a final
        // remainder-clearance shot that emptied the batch with a smaller-than-default dose.
        if (settlement?.outcome == BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED &&
            preparation != null && inventory != null
        ) {
            val settledDose = preparation.current()?.takeIf {
                it.shotId == settlement.shotId && it.associated && it.amountMg > 0L
            }
            val cfg = preference.current()
            if (settledDose != null && cfg != null && settledDose.beanId == cfg.beanId) {
                val remainingAfter = inventory.batches()
                    .firstOrNull { it.batch.id == settledDose.batchId }?.balanceMg
                val priorDose = cfg.doseMg ?: metadata?.defaultDoseMgOf(cfg.beanId)
                val isTailClearance = remainingAfter == 0L && priorDose != null && settledDose.amountMg < priorDose
                if (!isTailClearance) {
                    preference.updateDoseIfMatches(cfg.beanId, settledDose.amountMg)
                    runCatching {
                        metadata?.setDefaultDoseMg(cfg.beanId, settledDose.amountMg, updatedAtMs = clock())
                    }
                }
                if (remainingAfter != null && remainingAfter > 0L) {
                    preference.updatePreferredBatchIfMatches(cfg.beanId, settledDose.batchId)
                }
            }
        }

        // Reset single-shot skip only when a real coffee extraction actually completed.
        if (preference.skipNextShot && completedCup && evidence != null) {
            val source = RealExtractionClassifier.inferSource(
                curveId = evidence.curveId,
                slot = evidence.slot,
                passiveClaimed = passiveConfirmed,
            )
            val classification = RealExtractionClassifier.classify(
                RealExtractionClassifier.Input(
                    status = evidence.status,
                    source = source,
                    curveId = evidence.curveId,
                    observedRunning = evidence.observedRunning,
                    observedMachineElapsedSeconds = evidence.observedMachineElapsedSeconds,
                    observedSampleCoverageMs = evidence.observedSampleCoverageMs,
                    machineTimingInterrupted = evidence.machineTimingInterrupted,
                    stopReason = evidence.stopReason,
                    isLowPressureProfile = evidence.isLowPressureProfile,
                    withinPassiveWindow = true,
                    points = evidence.points,
                    completionWeight = evidence.completionWeight,
                ),
            )
            if (classification.isRealExtraction) {
                preference.restoreAfterSkip()
            }
        }
    }
}
