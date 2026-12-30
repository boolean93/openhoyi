package io.openhoyi.mobile

import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryEventKind
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/**
 * Durable bean preparation intent and terminal-extraction settlement state.
 *
 * New preparations declare a deferred intent (`deductOnBrew = true`) without touching inventory.
 * Stock is deducted idempotently once a real extraction reaches `ENDED` using event ID
 * `"shot-dose:$shotId"`. Legacy pre-confirmed persisted doses (`confirmed = true && !deductOnBrew`)
 * remain readable and never deduct a second time on upgrade.
 */
internal class BeanPreparation(
    private val storage: Storage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /** Passive physical lever shots only auto-claim a prepared dose within this window. */
        const val PASSIVE_CLAIM_WINDOW_MS: Long = 2L * 60L * 60L * 1000L

        fun consumeEventId(shotId: String): String = "shot-dose:$shotId"

        fun revertEventId(shotId: String): String = "shot-revert:$shotId"
    }

    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class Dose(
        val eventId: String,
        val batchId: String,
        val beanId: String,
        val beanName: String,
        val amountMg: Long,
        val attempted: Boolean = false,
        val confirmed: Boolean = false,
        val shotId: String? = null,
        val associated: Boolean = false,
        val deductOnBrew: Boolean = false,
        val stockDeducted: Boolean = confirmed,
    ) {
        /** True when ready to be claimed by the next App or physical-lever extraction. */
        val isReadyForBrew: Boolean get() = shotId == null && (deductOnBrew || confirmed)

        /** True only for legacy upgraded preparations that already deducted stock at UI confirm time. */
        val isLegacyPreDeducted: Boolean get() = confirmed && !deductOnBrew
    }

    data class ShotEvidence(
        val status: ShotHistory.Status,
        val curveId: String,
        val slot: Int? = null,
        val observedRunning: Boolean = false,
        val observedMachineElapsedSeconds: Int? = null,
        val observedSampleCoverageMs: Long? = null,
        val machineTimingInterrupted: Boolean? = null,
        val stopReason: String? = null,
        val endedAtMs: Long? = null,
        val isLowPressureProfile: Boolean = CurveSequenceDocument.isSequenceId(curveId),
        val points: List<ShotPoint> = emptyList(),
        val completionWeight: ExtractionScaleReadout.CompletionWeight? = null,
    )

    enum class SettlementOutcome {
        NONE,
        WAITING,
        RELEASED_NON_EXTRACTION,
        SETTLED_DEDUCTED,
        SETTLED_LEGACY_PRE_DEDUCTED,
        SETTLED_INSUFFICIENT_STOCK,
    }

    data class SettlementReport(
        val outcome: SettlementOutcome,
        val shotId: String? = null,
        val beanName: String? = null,
        val amountMg: Long? = null,
        val classifierReason: RealExtractionClassifier.Reason? = null,
    ) {
        val settled: Boolean
            get() = outcome == SettlementOutcome.SETTLED_DEDUCTED ||
                outcome == SettlementOutcome.SETTLED_LEGACY_PRE_DEDUCTED ||
                outcome == SettlementOutcome.SETTLED_INSUFFICIENT_STOCK
    }

    enum class RevertOutcome {
        REVERTED,
        ALREADY_REVERTED,
        NOT_ELIGIBLE,
    }

    private data class State(
        val dose: Dose?,
        val usedIds: Set<String>,
        val confirmedAtMs: Long? = null,
        val preparedAtMs: Long? = null,
        val passiveClaimed: Boolean = false,
    )

    private var state = storage.read()?.let(::decode) ?: State(null, emptySet())

    @Synchronized fun current(): Dose? = state.dose

    @Synchronized fun confirmedAtMs(): Long? = state.confirmedAtMs.takeIf { state.dose?.confirmed == true }

    @Synchronized fun readyAtMs(): Long? = when {
        state.dose?.deductOnBrew == true -> state.preparedAtMs
        state.dose?.confirmed == true -> state.confirmedAtMs
        else -> null
    }

    @Synchronized fun isPassiveClaimed(shotId: String): Boolean =
        shotId.isNotBlank() && state.passiveClaimed && state.dose?.shotId == shotId

    /** Legacy two-step selection (no deduction, not yet ready until confirm). Retained for legacy recovery/tests. */
    @Synchronized fun select(eventId: String, batchId: String, beanId: String, beanName: String, amountMg: Long) {
        check(state.dose?.let { it.attempted && !it.associated } != true) { "Resolve existing consumption first" }
        check(state.dose?.let { it.shotId != null && !it.associated } != true) { "Journal association still pending" }
        require(eventId !in state.usedIds) { "Preparation ID already used" }
        val dose = Dose(eventId, batchId, beanId, beanName, amountMg)
        validate(dose)
        commit(State(dose, state.usedIds + eventId, confirmedAtMs = null, preparedAtMs = null, passiveClaimed = false))
    }

    /**
     * Declares a deferred bean preparation intent for the next real extraction.
     * Validates that the batch exists and has sufficient stock right now, without deducting inventory.
     */
    @Synchronized fun prepare(
        eventId: String,
        batchId: String,
        beanId: String,
        beanName: String,
        amountMg: Long,
        inventory: BeanInventory,
    ): Dose {
        val existing = state.dose
        check(existing?.let { it.shotId != null && !it.associated } != true) { "Journal association still pending" }
        check(existing?.let { !it.deductOnBrew && it.attempted && !it.associated } != true) { "Resolve existing consumption first" }
        require(eventId !in state.usedIds) { "Preparation ID already used" }
        val batch = requireNotNull(inventory.batches().firstOrNull { it.batch.id == batchId && it.batch.bean.id == beanId }) {
            "Selected bean batch unavailable"
        }
        require(amountMg > 0 && amountMg <= batch.balanceMg) { "Insufficient batch balance" }
        val dose = Dose(
            eventId = eventId,
            batchId = batchId,
            beanId = beanId,
            beanName = beanName,
            amountMg = amountMg,
            attempted = false,
            confirmed = false,
            shotId = null,
            associated = false,
            deductOnBrew = true,
            stockDeducted = false,
        )
        validate(dose)
        commit(
            State(
                dose = dose,
                usedIds = state.usedIds + eventId,
                confirmedAtMs = null,
                preparedAtMs = clock(),
                passiveClaimed = false,
            ),
        )
        return dose
    }

    /**
     * One-step bean preparation entry point: validates batch balance and records a deferred intent
     * without deducting inventory. Actual deduction occurs idempotently after a real extraction ends.
     */
    @Synchronized fun selectAndConfirm(
        eventId: String,
        batchId: String,
        beanId: String,
        beanName: String,
        amountMg: Long,
        inventory: BeanInventory,
    ): Dose = prepare(eventId, batchId, beanId, beanName, amountMg, inventory)

    @Synchronized fun cancel() {
        check(state.dose?.let { !it.deductOnBrew && it.attempted && !it.confirmed } != true) {
            "Consumption outcome needs reconciliation"
        }
        check(state.dose?.let { it.shotId != null && !it.associated } != true) { "Journal association still pending" }
        commit(state.copy(dose = null, confirmedAtMs = null, preparedAtMs = null, passiveClaimed = false))
    }

    /** Explicitly discard a legacy preparation after checking the authoritative ledger; never creates a refund. */
    @Synchronized fun discard(inventory: BeanInventory) {
        val dose = state.dose ?: return
        check(dose.shotId == null || dose.associated) { "Journal association still pending" }
        if (!dose.deductOnBrew) {
            inventory.events().firstOrNull { it.eventId == dose.eventId }?.let {
                require(
                    it.batchId == dose.batchId &&
                        it.deltaMg == -dose.amountMg &&
                        it.kind == InventoryEventKind.CONSUME,
                ) { "Conflicting consumption event" }
            }
        }
        commit(state.copy(dose = null, confirmedAtMs = null, preparedAtMs = null, passiveClaimed = false))
    }

    /** Legacy immediate confirmation path retained for recovering pre-upgrade attempted records. */
    @Synchronized fun confirm(inventory: BeanInventory): Dose {
        var dose = requireNotNull(state.dose)
        check(dose.shotId == null) { "Dose already assigned to a shot" }
        if (dose.confirmed) return verifyConfirmed(inventory)
        require(inventory.batches().any { it.batch.id == dose.batchId && it.batch.bean.id == dose.beanId }) {
            "Selected bean batch unavailable"
        }
        if (!dose.attempted) {
            dose = dose.copy(attempted = true)
            commit(state.copy(dose = dose)) // Persist stable ID before touching inventory.
        }
        val now = clock()
        val event = inventory.consume(dose.eventId, dose.batchId, dose.amountMg, occurredAtEpochMs = now)
        val confirmed = dose.copy(confirmed = true, stockDeducted = true)
        commit(state.copy(dose = confirmed, confirmedAtMs = event.occurredAtEpochMs ?: now, passiveClaimed = false))
        return confirmed
    }

    @Synchronized fun verifyConfirmed(inventory: BeanInventory): Dose {
        val dose = requireNotNull(state.dose)
        require(dose.confirmed)
        val expectedEventId = if (dose.deductOnBrew && dose.shotId != null) consumeEventId(dose.shotId) else dose.eventId
        require(
            inventory.events().any {
                it.eventId == expectedEventId &&
                    it.batchId == dose.batchId &&
                    it.deltaMg == -dose.amountMg &&
                    it.kind == InventoryEventKind.CONSUME
            },
        ) {
            "Confirmed preparation has no matching consumption"
        }
        return dose
    }

    @Synchronized fun claim(shotId: String): Dose? {
        require(shotId.isNotBlank())
        val dose = state.dose?.takeIf { it.deductOnBrew || it.confirmed } ?: return null
        if (dose.shotId != null) return dose.takeIf { it.shotId == shotId }
        val assigned = dose.copy(shotId = shotId)
        commit(state.copy(dose = assigned, passiveClaimed = false))
        return assigned
    }

    /**
     * Claims a ready, unclaimed dose for a committed physical-lever extraction only when
     * prepared/confirmed within [maxAgeMs] of [nowMs]. Legacy doses lacking a timestamp are never
     * silently claimed to avoid misattributing stale preparations.
     */
    @Synchronized fun claimPassive(
        shotId: String,
        nowMs: Long = clock(),
        maxAgeMs: Long = PASSIVE_CLAIM_WINDOW_MS,
    ): Dose? {
        require(shotId.isNotBlank())
        require(maxAgeMs > 0L)
        val dose = state.dose?.takeIf { it.deductOnBrew || it.confirmed } ?: return null
        if (dose.shotId != null) return dose.takeIf { it.shotId == shotId && state.passiveClaimed }
        val readyAt = if (dose.deductOnBrew) state.preparedAtMs else state.confirmedAtMs
        if (readyAt == null) return null
        val ageMs = nowMs - readyAt
        if (ageMs < 0L || ageMs > maxAgeMs) return null
        val assigned = dose.copy(shotId = shotId)
        commit(state.copy(dose = assigned, passiveClaimed = true))
        return assigned
    }

    @Synchronized fun withinPassiveWindow(
        atMs: Long = clock(),
        maxAgeMs: Long = PASSIVE_CLAIM_WINDOW_MS,
    ): Boolean {
        val dose = state.dose ?: return false
        val readyAt = if (dose.deductOnBrew) state.preparedAtMs else state.confirmedAtMs
        if (readyAt == null) return false
        val ageMs = atMs - readyAt
        return ageMs in 0L..maxAgeMs
    }

    /** Releases any unassociated claim so the prepared dose stays ready for the next real extraction. */
    @Synchronized fun releaseClaim(shotId: String): Boolean {
        val dose = state.dose?.takeIf { it.shotId == shotId && !it.associated } ?: return false
        commit(state.copy(dose = dose.copy(shotId = null), passiveClaimed = false))
        return true
    }

    /** The start owner must have definitive proof that this shot did not dispatch. */
    @Synchronized fun releaseUnsentClaim(shotId: String) {
        releaseClaim(shotId)
    }

    /** Releases an unassociated passive claim when the passive release is discarded as a rinse. */
    @Synchronized fun releasePassiveClaim(shotId: String): Boolean {
        val dose = state.dose?.takeIf { it.shotId == shotId && !it.associated && state.passiveClaimed } ?: return false
        commit(state.copy(dose = dose.copy(shotId = null), passiveClaimed = false))
        return true
    }

    /**
     * Reverts a legacy passive-lever bean association back to pending without altering stock ledger.
     * For deferred shots that deducted via `"shot-dose:$shotId"`, prefer [revertSettledShot].
     */
    @Synchronized fun undoPassiveAssociation(
        shotId: String,
        journal: BrewJournal,
        inventory: BeanInventory,
    ): Boolean {
        val dose = state.dose?.takeIf { it.shotId == shotId && state.passiveClaimed } ?: return false
        if (dose.isLegacyPreDeducted) verifyConfirmed(inventory)
        if (dose.associated) {
            synchronized(journal) {
                val entry = journal.find(shotId)
                if (entry != null) {
                    val notes = entry.notes
                    if (notes.beanId == dose.beanId && notes.doseMg == dose.amountMg) {
                        journal.edit(shotId, notes.copy(beanId = null, beanName = null, doseMg = null))
                    }
                }
            }
        }
        commit(state.copy(dose = dose.copy(shotId = null, associated = false), passiveClaimed = false))
        return true
    }

    @Synchronized fun hasDeductedShot(shotId: String, inventory: BeanInventory): Boolean =
        shotId.isNotBlank() && inventory.events().any {
            it.eventId == consumeEventId(shotId) && it.kind == InventoryEventKind.CONSUME && it.deltaMg < 0L
        }

    @Synchronized fun isShotReverted(shotId: String, inventory: BeanInventory): Boolean =
        shotId.isNotBlank() && inventory.events().any { it.eventId == revertEventId(shotId) }

    @Synchronized fun canRevertShot(shotId: String, inventory: BeanInventory): Boolean {
        if (shotId.isBlank()) return false
        if (isShotReverted(shotId, inventory)) return false
        if (hasDeductedShot(shotId, inventory)) return true
        val current = state.dose
        if (current != null && current.shotId == shotId && current.associated && current.deductOnBrew) return true
        return isPassiveClaimed(shotId)
    }

    /**
     * One-tap "not an extraction (return beans)" reversal.
     *
     * Idempotently writes an append-only positive `ADJUST` event with event ID `"shot-revert:$shotId"`,
     * clears bean/dose fields on the corresponding `BrewJournal` entry (preserving taste/grind notes),
     * and restores the deferred preparation intent unless a newer pending preparation already exists.
     */
    @Synchronized fun revertSettledShot(
        shotId: String,
        inventory: BeanInventory,
        journal: BrewJournal,
        reason: String,
        restorePending: Boolean = true,
    ): RevertOutcome {
        if (shotId.isBlank()) return RevertOutcome.NOT_ELIGIBLE
        if (isShotReverted(shotId, inventory)) {
            return RevertOutcome.ALREADY_REVERTED
        }
        val consumeEvent = inventory.events().firstOrNull {
            it.eventId == consumeEventId(shotId) && it.kind == InventoryEventKind.CONSUME && it.deltaMg < 0L
        }
        val current = state.dose
        if (consumeEvent == null) {
            if (current != null && current.shotId == shotId && current.associated && current.deductOnBrew) {
                clearJournalBeanFields(journal, shotId)
                val shouldRestore = restorePending && !DefaultBeanResolver.isAutoDefaultEventId(current.eventId)
                commit(
                    if (shouldRestore) {
                        state.copy(
                            dose = current.copy(
                                attempted = false,
                                confirmed = false,
                                shotId = null,
                                associated = false,
                                deductOnBrew = true,
                                stockDeducted = false,
                            ),
                            confirmedAtMs = null,
                            preparedAtMs = clock(),
                            passiveClaimed = false,
                        )
                    } else {
                        state.copy(
                            dose = null,
                            confirmedAtMs = null,
                            preparedAtMs = null,
                            passiveClaimed = false,
                        )
                    },
                )
                return RevertOutcome.REVERTED
            }
            if (current != null && current.shotId == shotId && state.passiveClaimed) {
                return if (undoPassiveAssociation(shotId, journal, inventory)) {
                    RevertOutcome.REVERTED
                } else {
                    RevertOutcome.NOT_ELIGIBLE
                }
            }
            return RevertOutcome.NOT_ELIGIBLE
        }

        val refundMg = -consumeEvent.deltaMg
        inventory.adjust(
            eventId = revertEventId(shotId),
            batchId = consumeEvent.batchId,
            deltaMg = refundMg,
            reason = reason.ifBlank { "撤销误关联萃取" },
            occurredAtEpochMs = clock(),
        )
        val (journalBeanId, journalBeanName) = clearJournalBeanFields(journal, shotId)

        val hasNewerPending = current != null && current.shotId == null
        val hasOtherInFlight = current != null && current.shotId != null && current.shotId != shotId && !current.associated
        val matchingCurrent = current?.takeIf { it.shotId == shotId }
        val shouldRestore = restorePending && !DefaultBeanResolver.isAutoDefaultEventId(matchingCurrent?.eventId)
        if (!shouldRestore) {
            if (matchingCurrent != null) {
                commit(
                    state.copy(
                        dose = null,
                        confirmedAtMs = null,
                        preparedAtMs = null,
                        passiveClaimed = false,
                    ),
                )
            }
            return RevertOutcome.REVERTED
        }
        if (!hasNewerPending && !hasOtherInFlight) {
            val restoredBatch = inventory.batches().firstOrNull { it.batch.id == consumeEvent.batchId }
            val beanId = matchingCurrent?.beanId ?: restoredBatch?.batch?.bean?.id ?: journalBeanId
            val beanName = matchingCurrent?.beanName ?: restoredBatch?.batch?.bean?.name ?: journalBeanName
            if (beanId != null && beanName != null && (restoredBatch == null || restoredBatch.balanceMg >= refundMg)) {
                val restoredEventId = matchingCurrent?.eventId ?: run {
                    val deterministic = "revert-restore:$shotId"
                    if (deterministic !in state.usedIds) deterministic else UUID.randomUUID().toString()
                }
                val restored = Dose(
                    eventId = restoredEventId,
                    batchId = consumeEvent.batchId,
                    beanId = beanId,
                    beanName = beanName,
                    amountMg = refundMg,
                    attempted = false,
                    confirmed = false,
                    shotId = null,
                    associated = false,
                    deductOnBrew = true,
                    stockDeducted = false,
                )
                commit(
                    State(
                        dose = restored,
                        usedIds = state.usedIds + restoredEventId,
                        confirmedAtMs = null,
                        preparedAtMs = clock(),
                        passiveClaimed = false,
                    ),
                )
            }
        }
        return RevertOutcome.REVERTED
    }

    private fun clearJournalBeanFields(journal: BrewJournal, shotId: String): Pair<String?, String?> {
        var beanId: String? = null
        var beanName: String? = null
        synchronized(journal) {
            val entry = journal.find(shotId)
            if (entry != null) {
                val notes = entry.notes
                beanId = notes.beanId
                beanName = notes.beanName
                if (notes.beanId != null || notes.beanName != null || notes.doseMg != null) {
                    journal.edit(shotId, notes.copy(beanId = null, beanName = null, doseMg = null))
                }
            }
        }
        return beanId to beanName
    }

    @Synchronized fun markAssociated(shotId: String) {
        val dose = requireNotNull(state.dose)
        require(dose.shotId == shotId && (dose.confirmed || dose.deductOnBrew))
        if (!dose.associated) commit(state.copy(dose = dose.copy(associated = true)))
    }

    @Synchronized fun associatePending(
        journal: BrewJournal,
        inventory: BeanInventory,
        evidenceProvider: (String) -> ShotEvidence? = { null },
    ): SettlementReport = settlePending(journal, inventory, evidenceProvider)

    /**
     * Settles the currently claimed shot once it reaches a terminal outcome.
     *
     * - Legacy pre-deducted doses (`confirmed && !deductOnBrew`): never deduct again; preserve legacy
     *   ledger verification & journal association path.
     * - Deferred doses (`deductOnBrew`): wait until `ENDED`, run [RealExtractionClassifier], release
     *   the claim if not a real extraction, or idempotently deduct with `"shot-dose:$shotId"` and
     *   annotate `BrewJournal` if qualified.
     */
    @Synchronized fun settlePending(
        journal: BrewJournal,
        inventory: BeanInventory,
        evidenceProvider: (String) -> ShotEvidence? = { null },
    ): SettlementReport {
        val dose = state.dose?.takeIf { it.shotId != null && !it.associated }
            ?: return SettlementReport(SettlementOutcome.NONE)
        val shotId = requireNotNull(dose.shotId)

        if (!dose.deductOnBrew) {
            return settleLegacyPreDeducted(dose, shotId, journal, inventory)
        }

        val evidence = evidenceProvider(shotId)
        synchronized(journal) {
            if (state.passiveClaimed && journal.isHiddenRinse(shotId)) {
                releaseClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE,
                )
            }
            val found = journal.find(shotId)
            if (found == null && state.passiveClaimed) {
                releaseClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE,
                )
            }
            val entry = requireNotNull(found) { "Cannot invent a shot through preparation" }
            val status = evidence?.status
                ?: runCatching { ShotHistory.Status.valueOf(entry.observation.status) }
                    .getOrDefault(ShotHistory.Status.UNKNOWN)

            if (status in setOf(
                    ShotHistory.Status.STARTING,
                    ShotHistory.Status.RUNNING,
                    ShotHistory.Status.STOP_REQUESTED,
                )
            ) {
                return SettlementReport(
                    outcome = SettlementOutcome.WAITING,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                )
            }

            if (status == ShotHistory.Status.NOT_STARTED || status == ShotHistory.Status.UNKNOWN) {
                releaseClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.NOT_ENDED,
                )
            }

            val curveId = evidence?.curveId ?: entry.observation.curveId
            val source = RealExtractionClassifier.inferSource(
                curveId = curveId,
                slot = evidence?.slot ?: entry.observation.slot,
                passiveClaimed = state.passiveClaimed,
            )
            val withinWindow = if (source == RealExtractionClassifier.Source.APP_CURVE) {
                true
            } else {
                withinPassiveWindow(entry.observation.startedAtMs) ||
                    withinPassiveWindow(entry.observation.endedAtMs ?: clock())
            }
            val classification = RealExtractionClassifier.classify(
                RealExtractionClassifier.Input(
                    status = status,
                    source = source,
                    curveId = curveId,
                    observedRunning = evidence?.observedRunning ?: false,
                    observedMachineElapsedSeconds = evidence?.observedMachineElapsedSeconds
                        ?: entry.observation.observedMachineElapsedSeconds,
                    observedSampleCoverageMs = evidence?.observedSampleCoverageMs
                        ?: entry.observation.observedSampleCoverageMs,
                    machineTimingInterrupted = evidence?.machineTimingInterrupted
                        ?: entry.observation.machineTimingInterrupted,
                    stopReason = evidence?.stopReason ?: entry.observation.reason,
                    isLowPressureProfile = evidence?.isLowPressureProfile
                        ?: CurveSequenceDocument.isSequenceId(curveId),
                    withinPassiveWindow = withinWindow,
                    points = evidence?.points.orEmpty(),
                    completionWeight = evidence?.completionWeight,
                ),
            )

            if (!classification.isRealExtraction) {
                releaseClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = classification.reason,
                )
            }

            val consumeId = consumeEventId(shotId)
            val occurredAt = evidence?.endedAtMs ?: entry.observation.endedAtMs ?: clock()
            var deducted = false
            var deductedAt: Long? = null

            val existingEvent = inventory.events().firstOrNull { it.eventId == consumeId }
            if (existingEvent != null) {
                if (existingEvent.batchId == dose.batchId &&
                    existingEvent.deltaMg == -dose.amountMg &&
                    existingEvent.kind == InventoryEventKind.CONSUME
                ) {
                    deducted = true
                    deductedAt = existingEvent.occurredAtEpochMs ?: occurredAt
                }
            } else {
                val batch = inventory.batches().firstOrNull {
                    it.batch.id == dose.batchId && it.batch.bean.id == dose.beanId
                }
                if (batch != null && batch.balanceMg >= dose.amountMg) {
                    val event = inventory.consume(
                        eventId = consumeId,
                        batchId = dose.batchId,
                        amountMg = dose.amountMg,
                        occurredAtEpochMs = occurredAt,
                    )
                    deducted = true
                    deductedAt = event.occurredAtEpochMs ?: occurredAt
                }
            }

            val notes = entry.notes
            journal.edit(
                shotId,
                notes.copy(
                    beanId = notes.beanId ?: dose.beanId,
                    beanName = notes.beanName ?: dose.beanName,
                    doseMg = notes.doseMg ?: dose.amountMg,
                ),
            )
            val settled = dose.copy(
                attempted = deducted,
                confirmed = deducted,
                associated = true,
                stockDeducted = deducted,
            )
            commit(state.copy(dose = settled, confirmedAtMs = deductedAt ?: state.confirmedAtMs))
            return SettlementReport(
                outcome = if (deducted) {
                    SettlementOutcome.SETTLED_DEDUCTED
                } else {
                    SettlementOutcome.SETTLED_INSUFFICIENT_STOCK
                },
                shotId = shotId,
                beanName = dose.beanName,
                amountMg = dose.amountMg,
                classifierReason = classification.reason,
            )
        }
    }

    private fun settleLegacyPreDeducted(
        dose: Dose,
        shotId: String,
        journal: BrewJournal,
        inventory: BeanInventory,
    ): SettlementReport {
        verifyConfirmed(inventory)
        synchronized(journal) {
            if (state.passiveClaimed && journal.isHiddenRinse(shotId)) {
                releasePassiveClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE,
                )
            }
            val found = journal.find(shotId)
            if (found == null && state.passiveClaimed) {
                releasePassiveClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE,
                )
            }
            val entry = requireNotNull(found) { "Cannot invent a shot through preparation" }
            if (entry.observation.status == "STARTING") {
                return SettlementReport(SettlementOutcome.WAITING, shotId, dose.beanName, dose.amountMg)
            }
            if (state.passiveClaimed && entry.observation.status == "RUNNING") {
                return SettlementReport(SettlementOutcome.WAITING, shotId, dose.beanName, dose.amountMg)
            }
            if (entry.observation.status == "NOT_STARTED") {
                releaseUnsentClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.NOT_ENDED,
                )
            }
            if (state.passiveClaimed && isShortManualRinse(
                    entry.observation.curveId,
                    ended = entry.observation.status == "ENDED",
                    seconds = entry.observation.observedMachineElapsedSeconds,
                    interrupted = entry.observation.machineTimingInterrupted,
                )
            ) {
                releasePassiveClaim(shotId)
                return SettlementReport(
                    outcome = SettlementOutcome.RELEASED_NON_EXTRACTION,
                    shotId = shotId,
                    beanName = dose.beanName,
                    amountMg = dose.amountMg,
                    classifierReason = RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE,
                )
            }
            val notes = entry.notes
            journal.edit(
                shotId,
                notes.copy(
                    beanId = notes.beanId ?: dose.beanId,
                    beanName = notes.beanName ?: dose.beanName,
                    doseMg = notes.doseMg ?: dose.amountMg,
                ),
            )
            markAssociated(shotId)
            return SettlementReport(
                outcome = SettlementOutcome.SETTLED_LEGACY_PRE_DEDUCTED,
                shotId = shotId,
                beanName = dose.beanName,
                amountMg = dose.amountMg,
                classifierReason = RealExtractionClassifier.Reason.QUALIFIED,
            )
        }
    }

    private fun validate(dose: Dose) {
        require(listOf(dose.eventId, dose.batchId, dose.beanId).all { it.isNotBlank() && it.length <= 1000 })
        require(dose.beanName.isNotBlank() && dose.beanName.length <= 4096)
        require(dose.amountMg > 0)
        require(!dose.confirmed || dose.attempted)
        require(dose.shotId == null || ((dose.confirmed || dose.deductOnBrew) && dose.shotId.isNotBlank()))
        require(!dose.associated || dose.shotId != null)
        require(!dose.stockDeducted || dose.confirmed || dose.deductOnBrew)
    }

    private fun commit(next: State) {
        val data = JSONObject().put("usedIds", JSONArray(next.usedIds.sorted()))
        val dose = next.dose
        data.put(
            "dose",
            dose?.let {
                JSONObject()
                    .put("eventId", it.eventId)
                    .put("batchId", it.batchId)
                    .put("beanId", it.beanId)
                    .put("beanName", it.beanName)
                    .put("amountMg", it.amountMg)
                    .put("attempted", it.attempted)
                    .put("confirmed", it.confirmed)
                    .put("shotId", it.shotId ?: JSONObject.NULL)
                    .put("associated", it.associated)
                    .apply {
                        if (it.deductOnBrew) put("deductOnBrew", true)
                        if (it.stockDeducted != it.confirmed) put("stockDeducted", it.stockDeducted)
                    }
            } ?: JSONObject.NULL,
        )
        if (next.confirmedAtMs != null) data.put("confirmedAtMs", next.confirmedAtMs)
        if (next.preparedAtMs != null) data.put("preparedAtMs", next.preparedAtMs)
        if (next.passiveClaimed) data.put("passiveClaimed", true)
        val payload = data.toString()
        storage.write(JSONObject().put("version", 1).put("payload", payload).put("sha256", hash(payload)).toString())
        state = next
    }

    private fun decode(value: String): State {
        try {
            val root = JSONObject(value)
            require(root.getInt("version") == 1)
            val payload = root.getString("payload")
            require(root.getString("sha256") == hash(payload))
            val data = JSONObject(payload)
            val ids = data.getJSONArray("usedIds")
            val used = (0 until ids.length()).map { ids.getString(it) }
            require(used.toSet().size == used.size && used.all { it.isNotBlank() })
            val dose = if (data.isNull("dose")) null else data.getJSONObject("dose").let {
                val confirmed = it.getBoolean("confirmed")
                val deductOnBrew = it.optBoolean("deductOnBrew", false)
                val stockDeducted = if (it.has("stockDeducted") && !it.isNull("stockDeducted")) {
                    it.getBoolean("stockDeducted")
                } else {
                    confirmed
                }
                Dose(
                    eventId = it.getString("eventId"),
                    batchId = it.getString("batchId"),
                    beanId = it.getString("beanId"),
                    beanName = it.getString("beanName"),
                    amountMg = it.getLong("amountMg"),
                    attempted = it.getBoolean("attempted"),
                    confirmed = confirmed,
                    shotId = if (it.isNull("shotId")) null else it.getString("shotId"),
                    associated = it.optBoolean("associated", false),
                    deductOnBrew = deductOnBrew,
                    stockDeducted = stockDeducted,
                )
            }
            val confirmedAtMs = if (data.has("confirmedAtMs") && !data.isNull("confirmedAtMs")) data.getLong("confirmedAtMs") else null
            val preparedAtMs = if (data.has("preparedAtMs") && !data.isNull("preparedAtMs")) data.getLong("preparedAtMs") else null
            val passiveClaimed = data.optBoolean("passiveClaimed", false)
            dose?.let {
                validate(it)
                require(it.eventId in used)
            }
            if (passiveClaimed) require(dose?.shotId != null && (dose.confirmed || dose.deductOnBrew))
            return State(
                dose = dose,
                usedIds = used.toSet(),
                confirmedAtMs = confirmedAtMs,
                preparedAtMs = preparedAtMs,
                passiveClaimed = passiveClaimed,
            )
        } catch (error: Exception) {
            throw IllegalStateException("Preparation unavailable; original data retained", error)
        }
    }

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
