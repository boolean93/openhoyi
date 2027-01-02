package io.openhoyi.mobile

import android.os.Build
import android.os.Handler
import android.os.Looper
import com.openhoyi.sync.discovery.NsdAdvertiser
import com.openhoyi.sync.discovery.PairingQrCodec
import com.openhoyi.sync.engine.SyncServerHost
import com.openhoyi.sync.protocol.SyncDtos
import com.openhoyi.sync.protocol.SyncMatcher
import com.openhoyi.sync.protocol.SyncProtocol
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryEvent
import io.openhoyi.bean.InventoryEventKind
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Process isolation guard: forbids starting the LAN sync server in auxiliary subprocesses
 * such as `:backup_restart` or `:ai_offline_preview` (or any unverified Mock subprocess).
 */
internal fun beanShelfSyncProcessAllowed(
    packageName: String,
    processName: String?,
    mockMode: Boolean,
): Boolean {
    if (packageName.isBlank()) return false
    if (processName?.endsWith(":backup_restart") == true) return false
    if (processName?.endsWith(":ai_offline_preview") == true) return false
    if (mockMode && !aiMockOwnerInitializationAllowed(true, packageName, processName)) return false
    if (processName != null && processName != packageName) return false
    return true
}

/**
 * Process-level lifecycle policy for BeanShelf LAN Sync:
 * - While enabled, transient MobileService destruction (e.g. MIUI SmartPower background trim)
 *   must NEVER stop the Application-owned LAN server or mDNS broadcaster.
 * - Foreground DATA_SYNC keepalive is requested whenever the server is enabled & running
 *   in an allowed main process.
 */
internal object BeanShelfSyncLifecyclePolicy {
    fun shouldStopOnServiceDestroy(enabled: Boolean): Boolean = !enabled

    fun shouldRequestKeepalive(
        enabled: Boolean,
        serverRunning: Boolean,
        processAllowed: Boolean,
    ): Boolean = enabled && serverRunning && processAllowed
}

/**
 * Package/build isolation port selector:
 * - Formal app (`io.openhoyi.mobile`, non-mock) defaults to 19731
 * - Mock app (`io.openhoyi.mobile.mock` or mock build) defaults to 19732
 */
internal fun beanShelfSyncDefaultPort(appId: String, mockMode: Boolean): Int =
    if (mockMode || appId.endsWith(".mock")) {
        SyncProtocol.DEFAULT_PORT_MOCK
    } else {
        SyncProtocol.DEFAULT_PORT_RELEASE
    }

internal data class BeanShelfCurveMeta(
    val curveName: String,
    val mode: String = SyncProtocol.BREW_MODE_ESPRESSO,
    val targetTempC: Int? = null,
    val recipeShareUrl: String = "",
)

internal data class BeanShelfSyncLogEntry(
    val timestampMs: Long,
    val level: String,
    val message: String,
)

/**
 * Pure-JVM testable server delegate implementing the complete OpenHOYI <-> BeanShelf
 * 5-step bidirectional sync contract (reconcile-links, LWW bean merge, idempotent ledger +
 * balance >= 0 floor clamp, real extraction brew push with PR #327 compensated temp,
 * shot-revert rollback, and single-cup note/rating LWW).
 */
internal class BeanShelfSyncBackend(
    private val serverAppId: String,
    private val serverBuildType: String,
    private val serverVersionName: String,
    private val deviceName: String,
    private val inventoryProvider: () -> BeanInventory,
    private val metadataProvider: () -> BeanMetadataStore,
    private val journalProvider: () -> BrewJournal,
    private val linkStoreProvider: () -> BeanSyncLinkStore,
    private val secretsStoreProvider: () -> BeanSyncSecretsStore,
    private val samplesProvider: (String) -> List<ShotPoint>,
    private val curveMetaProvider: (String) -> BeanShelfCurveMeta,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onPendingChanged: (List<SyncServerHost.PendingPairRequest>) -> Unit = {},
    private val onStateChanged: () -> Unit = {},
    private val onLog: (String, String) -> Unit = { _, _ -> },
    private val onAnalyticsSync: (String, Boolean) -> Unit = { _, _ -> },
    private val onAnalyticsBeanCreated: () -> Unit = {},
) : SyncServerHost.SyncServerDelegate {

    private data class ActiveSessionStats(
        val createdAtMs: Long = 0L,
        var reconciledCount: Int = 0,
        var beansMergedCount: Int = 0,
        var newServerBeansCount: Int = 0,
        var clientLedgerCount: Int = 0,
        var brewsPushedCount: Int = 0,
        var revertsPushedCount: Int = 0,
        var clientRevertsAppliedCount: Int = 0,
        var notesUpdatedCount: Int = 0,
        val newlyLinkedInSession: MutableSet<String> = LinkedHashSet(),
        val pendingNewBrews: LinkedHashMap<String, BeanSyncLinkStore.PeerShotState> = LinkedHashMap(),
        val pendingNoteUpdates: LinkedHashMap<String, BeanSyncLinkStore.PeerShotState> = LinkedHashMap(),
        val pendingRevertedShots: LinkedHashSet<String> = LinkedHashSet(),
    )

    private val sessionStats = ConcurrentHashMap<String, ActiveSessionStats>()

    override fun getServerId(): String = secretsStoreProvider().serverId()
    override fun getServerAppId(): String = serverAppId
    override fun getServerBuildType(): String = serverBuildType
    override fun getServerVersionName(): String = serverVersionName
    override fun getDeviceName(): String = deviceName

    override fun getAuthToken(clientId: String): String? =
        secretsStoreProvider().authTokenOf(clientId)

    override fun savePairedClient(info: SyncServerHost.PairedClientInfo) {
        secretsStoreProvider().savePairedDevice(
            BeanSyncSecretsStore.PairedDevice(
                clientId = info.clientId,
                clientAppId = info.clientAppId,
                clientVersionName = info.clientVersionName,
                clientDeviceName = info.clientDeviceName,
                authToken = info.authToken,
                pairedAtMs = info.pairedAtMs,
                lastConnectedAtMs = info.pairedAtMs,
            ),
        )
    }

    override fun onPendingPairRequestsChanged(pending: List<SyncServerHost.PendingPairRequest>) {
        onPendingChanged(pending)
        onStateChanged()
    }

    override fun onClientPaired(info: SyncServerHost.PairedClientInfo) {
        onLog("INFO", "已配对设备：${info.clientDeviceName.ifBlank { info.clientId }}")
        onAnalyticsSync("first_pair", true)
        onStateChanged()
    }

    override fun beginSession(
        clientId: String,
        request: SyncDtos.SessionBeginRequest,
    ): SyncDtos.SessionBeginResponse {
        val now = clock()
        secretsStoreProvider().touchLastConnected(clientId, now)
        val inventory = inventoryProvider()
        val metadata = metadataProvider()
        val linkStore = linkStoreProvider()

        val cursor = linkStore.peerCursor(clientId)
        sessionStats.entries.removeIf { now - it.value.createdAtMs > 600_000L }
        val sessionId = "sess-${UUID.randomUUID()}"
        sessionStats[sessionId] = ActiveSessionStats(createdAtMs = now)

        val resp = SyncDtos.SessionBeginResponse()
        resp.sessionId = sessionId
        resp.serverTimeMs = now
        resp.isInitialLink = cursor.lastSyncMs == 0L
        resp.serverEventSeq = linkStore.nextEventSeq(inventory.events().size.toLong())
        resp.serverBrewSeq = linkStore.currentBrewSeq()
        resp.linkedCount = linkStore.allLinks().size
        resp.activeUnlinkedBeans = collectUnlinkedServerSummaries(inventory, metadata, linkStore)
        return resp
    }

    override fun reconcileLinks(
        clientId: String,
        request: SyncDtos.ReconcileLinksRequest,
    ): SyncDtos.ReconcileLinksResponse {
        val now = clock()
        val inventory = inventoryProvider()
        val metadata = metadataProvider()
        val linkStore = linkStoreProvider()

        val serverSummaries = collectUnlinkedServerSummaries(inventory, metadata, linkStore)
        val pairs = SyncMatcher.matchExistingBeans(request.unlinkedCellarBeans, serverSummaries)

        val matchedIds = HashSet<String>()
        val resp = SyncDtos.ReconcileLinksResponse()
        val batchesById = inventory.batches().associateBy { it.batch.id }

        for (pair in pairs) {
            val cb = pair.cellarBean
            val sb = pair.serverBean
            val linkId = SyncProtocol.beanShelfLinkId(cb.externalBeanId)
            matchedIds.add(cb.externalBeanId)

            val link = BeanSyncLinkStore.BeanLink(
                linkId = linkId,
                localBeanId = sb.localBeanId,
                localBatchId = sb.localBatchId,
                externalBeanId = cb.externalBeanId,
                peerId = clientId,
                linkedAtMs = now,
            )
            linkStore.upsertLink(link)

            val currentBalance = batchesById[sb.localBatchId]?.balanceMg ?: sb.balanceMg
            val desiredBalance = cb.balanceMg.coerceAtLeast(0L)
            val rawDelta = desiredBalance - currentBalance
            var reconcileEventId: String? = null
            var appliedDelta = 0L
            var alignedBalance = currentBalance

            if (abs(rawDelta) > SyncProtocol.BALANCE_EPSILON_MG) {
                val safeDelta = if (currentBalance + rawDelta < 0L) -currentBalance else rawDelta
                if (safeDelta != 0L) {
                    val evId = SyncProtocol.reconcileEventId(linkId)
                    val ev = inventory.adjust(
                        eventId = evId,
                        batchId = sb.localBatchId,
                        deltaMg = safeDelta,
                        reason = "与豆仓首次关联对齐余量",
                        occurredAtEpochMs = now,
                    )
                    reconcileEventId = ev.eventId
                    appliedDelta = ev.deltaMg
                    alignedBalance = ev.balanceMg
                }
            }

            // Record baseline AFTER reconcile alignment so pre-link history is never replayed.
            ensurePeerLinkBaseline(clientId, request.sessionId, link, inventory, journalProvider(), linkStore)

            val m = SyncDtos.MatchedLink()
            m.linkId = linkId
            m.externalBeanId = cb.externalBeanId
            m.localBeanId = sb.localBeanId
            m.localBatchId = sb.localBatchId
            m.reconcileEventId = reconcileEventId
            m.reconcileDeltaMg = appliedDelta
            m.alignedBalanceMg = alignedBalance
            resp.matchedLinks.add(m)
        }

        for (cb in request.unlinkedCellarBeans) {
            if (cb.externalBeanId.isNotEmpty() && cb.externalBeanId !in matchedIds) {
                resp.unmatchedCellarBeanIds.add(cb.externalBeanId)
            }
        }
        sessionStats[request.sessionId]?.reconciledCount = resp.matchedLinks.size
        return resp
    }

    override fun syncBeans(
        clientId: String,
        request: SyncDtos.SyncBeansRequest,
    ): SyncDtos.SyncBeansResponse {
        val now = clock()
        val inventory = inventoryProvider()
        val metadata = metadataProvider()
        val journal = journalProvider()
        val linkStore = linkStoreProvider()

        val resp = SyncDtos.SyncBeansResponse()
        val stats = sessionStats[request.sessionId]
        val incomingLinkIds = HashSet<String>()

        for (incoming in request.beans) {
            val resolvedLinkId = incoming.linkId.ifEmpty {
                if (incoming.externalBeanId.isNotEmpty()) SyncProtocol.beanShelfLinkId(incoming.externalBeanId) else ""
            }
            if (resolvedLinkId.isEmpty()) continue
            incomingLinkIds.add(resolvedLinkId)

            var existingLink = linkStore.findLink(resolvedLinkId)
                ?: linkStore.findLinkByExternalBean(incoming.externalBeanId)

            if (existingLink == null) {
                // Unlinked inbound filter: only STOCK / CHILLED may create a new OpenHOYI bean.
                if (!SyncProtocol.isSyncEligibleNewCellarStatus(incoming.storageStatus)) {
                    continue
                }
                val created = createLocalBeanFromCellar(
                    clientId = clientId,
                    linkId = resolvedLinkId,
                    dto = incoming,
                    nowMs = now,
                    inventory = inventory,
                    metadata = metadata,
                    linkStore = linkStore,
                )
                ensurePeerLinkBaseline(clientId, request.sessionId, created, inventory, journal, linkStore)
                existingLink = created
                val canonical = buildLocalBeanSnapshot(created, inventory, metadata)
                if (canonical != null) {
                    resp.mergedBeans.add(canonical)
                }
                stats?.let { it.beansMergedCount++ }
            } else {
                // Backfill externalBeanId onto OpenHOYI-originated links once client assigns one.
                if (incoming.externalBeanId.isNotBlank() && existingLink.externalBeanId.isBlank()) {
                    val updatedLink = existingLink.copy(externalBeanId = incoming.externalBeanId)
                    linkStore.upsertLink(updatedLink)
                    existingLink = updatedLink
                }
                // Ensure baseline for newly paired / re-paired peers seeing an existing link for the first time.
                ensurePeerLinkBaseline(clientId, request.sessionId, existingLink, inventory, journal, linkStore)
                // Linked beans ALWAYS accept status transitions (including DONE / FROZEN <-> archived).
                val localSnap = buildLocalBeanSnapshot(existingLink, inventory, metadata) ?: continue
                val mergedResult = SyncMatcher.mergeBeanFieldsLww(localSnap, incoming)
                if (mergedResult.localChanged) {
                    persistMergedBeanToLocal(existingLink, mergedResult.merged, inventory, metadata)
                }
                if (mergedResult.remoteChanged) {
                    resp.mergedBeans.add(mergedResult.merged)
                }
                if (mergedResult.localChanged || mergedResult.remoteChanged) {
                    stats?.let { it.beansMergedCount++ }
                }
            }
        }

        // Export unlinked active OpenHOYI batches (balanceMg > 0 && !archived) to BeanShelf,
        // plus post-link newly emptied/archived batches (created after pairing or containing
        // post-link real brews) as DONE so final cups never get dropped, while keeping pre-link
        // archived/empty batches strictly frozen.
        val peerCursor = linkStore.peerCursor(clientId)
        val peerBaselines = peerCursor.linkBaselines
        val peerLinkCutoffMs = resolvePeerLinkCutoffMs(clientId, peerCursor)
        val allEvents = inventory.events()
        val batchAddTimeMs = HashMap<String, Long>()
        val revertedShotIds = HashSet<String>()
        for (ev in allEvents) {
            if (ev.kind == InventoryEventKind.ADD && !batchAddTimeMs.containsKey(ev.batchId)) {
                batchAddTimeMs[ev.batchId] = ev.occurredAtEpochMs ?: 0L
            } else if (ev.eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_REVERT)) {
                revertedShotIds.add(ev.eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_REVERT))
            }
        }
        val postLinkShotBatchIds = HashSet<String>()
        if (peerLinkCutoffMs > 0L) {
            for (ev in allEvents) {
                if (ev.eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_DOSE) &&
                    ev.kind == InventoryEventKind.CONSUME && ev.deltaMg < 0L
                ) {
                    val sid = ev.eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_DOSE)
                    if (sid !in revertedShotIds && (ev.occurredAtEpochMs ?: 0L) >= peerLinkCutoffMs) {
                        postLinkShotBatchIds.add(ev.batchId)
                    }
                }
            }
            val latestBatchByBean = LinkedHashMap<String, String>()
            for (bb in inventory.batches()) {
                val prev = latestBatchByBean[bb.batch.bean.id]
                val prevTs = prev?.let { batchAddTimeMs[it] } ?: Long.MIN_VALUE
                val curTs = batchAddTimeMs[bb.batch.id] ?: Long.MIN_VALUE
                if (prev == null || curTs >= prevTs) {
                    latestBatchByBean[bb.batch.bean.id] = bb.batch.id
                }
            }
            for (entry in journal.entries()) {
                val obs = entry.observation
                val beanId = entry.notes.beanId ?: continue
                if (obs.status != "ENDED" || obs.id in revertedShotIds) continue
                if (obs.startedAtMs < peerLinkCutoffMs) continue
                if (!isQualifiedFallbackShot(entry)) continue
                latestBatchByBean[beanId]?.let { postLinkShotBatchIds.add(it) }
            }
        }

        for (bb in inventory.batches()) {
            val batch = bb.batch
            val isDeleted = metadata.isDeleted(batch.id)
            val isArchivedOrEmpty = isDeleted || metadata.isArchived(batch.id) || bb.balanceMg <= 0L
            val createdAfterLink = peerLinkCutoffMs > 0L && (batchAddTimeMs[batch.id] ?: 0L) >= peerLinkCutoffMs
            val hasPostLinkBrew = batch.id in postLinkShotBatchIds
            val allowExport = !isDeleted && (!isArchivedOrEmpty || createdAfterLink || hasPostLinkBrew)
            val existing = linkStore.findLinkByBatch(batch.id)
            if (existing != null) {
                if (existing.linkId in incomingLinkIds || peerBaselines.containsKey(existing.linkId)) continue
                if (!allowExport) continue
                ensurePeerLinkBaseline(clientId, request.sessionId, existing, inventory, journal, linkStore)
                val snap = buildLocalBeanSnapshot(existing, inventory, metadata)
                if (snap != null) {
                    if (isArchivedOrEmpty) {
                        snap.storageStatus = SyncProtocol.STATUS_DONE
                        snap.archived = true
                    }
                    resp.newFromServer.add(snap)
                    stats?.let { it.newServerBeansCount++ }
                }
                continue
            }
            if (!allowExport) continue
            val linkId = SyncProtocol.openHoyiLinkId(batch.id)
            val link = BeanSyncLinkStore.BeanLink(
                linkId = linkId,
                localBeanId = batch.bean.id,
                localBatchId = batch.id,
                externalBeanId = "",
                peerId = clientId,
                linkedAtMs = now,
            )
            linkStore.upsertLink(link)
            // Snapshot balanceMg already includes all historical ledger events & brews up to now;
            // freeze ledger events in this peer's baseline so syncLedger never double-deducts,
            // while historical brews backfill with deductedDoseMg=0 & stockAlreadySettled=true.
            ensurePeerLinkBaseline(clientId, request.sessionId, link, inventory, journal, linkStore)
            val snap = buildLocalBeanSnapshot(link, inventory, metadata)
            if (snap != null) {
                if (isArchivedOrEmpty) {
                    snap.storageStatus = SyncProtocol.STATUS_DONE
                    snap.archived = true
                }
                resp.newFromServer.add(snap)
                stats?.let { it.newServerBeansCount++ }
            }
        }
        return resp
    }

    override fun syncLedger(
        clientId: String,
        request: SyncDtos.SyncLedgerRequest,
    ): SyncDtos.SyncLedgerResponse {
        val inventory = inventoryProvider()
        val metadata = metadataProvider()
        val linkStore = linkStoreProvider()
        val resp = SyncDtos.SyncLedgerResponse()

        val existingEventIds = inventory.events().mapTo(HashSet()) { it.eventId }
        val groupedByLink = LinkedHashMap<String, MutableList<SyncDtos.LedgerEventDto>>()
        val newlyLinkedInSession = sessionStats[request.sessionId]?.newlyLinkedInSession.orEmpty()
        val peerCursorForInbound = linkStore.peerCursor(clientId)
        val newlySubmittedEventIds = LinkedHashSet<String>()

        for (ev in request.clientEvents) {
            if (ev.eventId.isEmpty() || ev.linkId.isEmpty() || ev.deltaMg == 0L) continue
            if (ev.eventId in existingEventIds) {
                resp.appliedClientEventIds.add(ev.eventId)
                continue
            }
            val resolvedLink = resolveLinkForLedgerEvent(ev.linkId, linkStore) ?: continue
            val canonicalLinkId = resolvedLink.linkId

            // Symmetric P0 Defense 1: never apply inbound ledger events in the same session where this
            // linkId was just created/reconciled from the snapshot balanceMg (zero clock-skew dependency).
            if (canonicalLinkId in newlyLinkedInSession) {
                resp.appliedClientEventIds.add(ev.eventId)
                continue
            }
            // Symmetric P0 Defense 2: across subsequent sessions, ignore historical client events whose
            // timestamp predates link establishment beyond the protocol's 5-minute max clock skew window,
            // EXCEPT explicit positive refund/reversal events emitted when deleting a brew record.
            val isExplicitRefund = SyncProtocol.isClientRefundLedgerEvent(ev.eventId, ev.kind, ev.deltaMg)
            val inboundBaseline = peerCursorForInbound.linkBaselines[canonicalLinkId]
            if (!isExplicitRefund &&
                inboundBaseline != null &&
                inboundBaseline.linkedAtMs > 0L &&
                ev.occurredAtMs > 0L &&
                ev.occurredAtMs < inboundBaseline.linkedAtMs - SyncProtocol.CLOCK_SKEW_MAX_MS
            ) {
                resp.appliedClientEventIds.add(ev.eventId)
                continue
            }

            groupedByLink.getOrPut(canonicalLinkId) { mutableListOf() }.add(ev)
        }

        for ((linkId, eventsForLink) in groupedByLink) {
            val link = linkStore.findLink(linkId) ?: continue
            val batchBalance = inventory.batches().firstOrNull { it.batch.id == link.localBatchId } ?: continue
            val initialBalanceBeforePlan = batchBalance.balanceMg
            var lastBalanceAfterPlan = initialBalanceBeforePlan
            var appliedPositiveNonClamp = false
            val plan = SyncMatcher.planBalanceConvergence(initialBalanceBeforePlan, eventsForLink)
            for (step in plan.steps) {
                val occurredAt = step.occurredAtMs.takeIf { it >= 0L } ?: clock()
                val applied = inventory.adjust(
                    eventId = step.eventId,
                    batchId = link.localBatchId,
                    deltaMg = step.deltaMg,
                    reason = step.reason,
                    occurredAtEpochMs = occurredAt,
                )
                lastBalanceAfterPlan = applied.balanceMg
                existingEventIds.add(step.eventId)
                if (!step.isFloorClamp) {
                    resp.appliedClientEventIds.add(step.eventId)
                    newlySubmittedEventIds.add(step.eventId)
                    if (step.deltaMg > 0L) appliedPositiveNonClamp = true
                }
            }
            if (appliedPositiveNonClamp) {
                restoreDoneBatchIfRefilled(
                    batchId = link.localBatchId,
                    previousBalanceMg = initialBalanceBeforePlan,
                    newBalanceMg = lastBalanceAfterPlan,
                    metadata = metadata,
                    updatedAtMs = clock(),
                )
            }
            resp.warnings.addAll(plan.warnings)
            for (w in plan.warnings) {
                onLog("WARN", "库存并发保底对齐(${linkId}): ${w.message}")
            }
        }
        if (newlySubmittedEventIds.isNotEmpty()) {
            linkStore.recordPeerClientSubmittedEventIds(clientId, newlySubmittedEventIds)
        }

        // Export ONLY committed BeanInventory events (never bean_preparation_v1.json!).
        val allEvents = inventory.events()
        val peerCursor = linkStore.peerCursor(clientId)
        val revertedShotIds = allEvents
            .filter { it.eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_REVERT) }
            .mapTo(HashSet()) { it.eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_REVERT) }

        allEvents.forEachIndexed { index, ev ->
            val seq = index + 1L
            if (seq <= request.sinceServerEventSeq) return@forEachIndexed
            if (ev.kind == InventoryEventKind.ADD) return@forEachIndexed
            if (SyncProtocol.isInternalSyncEventId(ev.eventId) || ev.eventId in peerCursor.clientSubmittedEventIds) {
                return@forEachIndexed
            }
            val link = linkStore.findLinkByBatch(ev.batchId) ?: return@forEachIndexed

            // Never replay ledger events that existed at or before this peer's link snapshot baseline!
            val baseline = peerCursor.linkBaselines[link.linkId]
            if (baseline != null && (index < baseline.baselineEventIndex || ev.eventId in baseline.baselineEventIds)) {
                return@forEachIndexed
            }

            val shotId = extractShotId(ev.eventId)
            val wasBaselineShot = baseline != null && shotId != null && shotId in baseline.baselineShotIds
            // If shot was reverted before ever syncing to this peer (and wasn't already baked into baseline),
            // suppress both consume & revert events.
            if (shotId != null && shotId in revertedShotIds && !peerCursor.syncedShots.containsKey(shotId) && !wasBaselineShot) {
                return@forEachIndexed
            }

            val dto = SyncDtos.LedgerEventDto()
            dto.eventId = ev.eventId
            dto.linkId = link.linkId
            dto.kind = if (ev.kind == InventoryEventKind.CONSUME) SyncProtocol.LEDGER_KIND_CONSUME else SyncProtocol.LEDGER_KIND_ADJUST
            dto.deltaMg = ev.deltaMg
            dto.occurredAtMs = ev.occurredAtEpochMs ?: 0L
            dto.shotId = shotId
            dto.reason = ev.reason
            resp.serverEvents.add(dto)
        }

        resp.serverEventSeq = linkStore.nextEventSeq(allEvents.size.toLong())
        sessionStats[request.sessionId]?.clientLedgerCount = resp.appliedClientEventIds.size
        return resp
    }

    override fun syncBrews(
        clientId: String,
        request: SyncDtos.SyncBrewsRequest,
    ): SyncDtos.SyncBrewsResponse {
        val now = clock()
        val inventory = inventoryProvider()
        val metadata = metadataProvider()
        val journal = journalProvider()
        val linkStore = linkStoreProvider()

        val resp = SyncDtos.SyncBrewsResponse()
        val stats = request.sessionId.takeIf(String::isNotEmpty)?.let { sid ->
            sessionStats.computeIfAbsent(sid) { ActiveSessionStats(createdAtMs = now) }
        }
        val updatedFromClientShots = HashSet<String>()

        val allEvents = inventory.events()
        val consumeByShot = HashMap<String, InventoryEvent>()
        val revertByShot = HashMap<String, InventoryEvent>()
        for (ev in allEvents) {
            if (ev.eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_DOSE) &&
                ev.kind == InventoryEventKind.CONSUME && ev.deltaMg < 0L
            ) {
                consumeByShot[ev.eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_DOSE)] = ev
            } else if (ev.eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_REVERT)) {
                revertByShot[ev.eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_REVERT)] = ev
            }
        }

        // 0. Apply client-initiated brew reverts (deleting an OpenHOYI-synced shot in BeanShelf).
        //    Idempotently writes shot-revert:<shotId>, unbinds BrewJournal, restores DONE->STOCK if refilled
        //    (never resurrecting soft-deleted batches), ACKs the initiating peer without echoing revertedShots
        //    back to it, and leaves other paired peers eligible to receive revertedShots on their next sync.
        val clientRevertedShotIds = LinkedHashSet<String>()
        val clientRevertedShotLinks = LinkedHashMap<String, String>()
        val clientRevertLedgerEventIds = LinkedHashSet<String>()
        for (clientRev in request.clientRevertedShots) {
            val shotId = clientRev.shotId.trim()
            if (shotId.isEmpty() || !clientRevertedShotIds.add(shotId)) continue

            val consumeEv = consumeByShot[shotId]
            val existingRevertEv = revertByShot[shotId]
            var resolvedLinkId = ""

            if (consumeEv != null) {
                resolvedLinkId = linkStore.findLinkByBatch(consumeEv.batchId)?.linkId.orEmpty()
                val revertEventId = SyncProtocol.EVENT_PREFIX_SHOT_REVERT + shotId
                clientRevertLedgerEventIds.add(revertEventId)
                if (existingRevertEv == null) {
                    val previousBalanceMg = inventory.batches()
                        .firstOrNull { it.batch.id == consumeEv.batchId }
                        ?.balanceMg
                        ?: 0L
                    val refundMg = -consumeEv.deltaMg
                    val occurredAt = clientRev.revertedAtMs.takeIf { it > 0L } ?: now
                    val adjusted = inventory.adjust(
                        eventId = revertEventId,
                        batchId = consumeEv.batchId,
                        deltaMg = refundMg,
                        reason = "豆仓删除冲煮记录退豆",
                        occurredAtEpochMs = occurredAt,
                    )
                    revertByShot[shotId] = adjusted
                    restoreDoneBatchIfRefilled(
                        batchId = consumeEv.batchId,
                        previousBalanceMg = previousBalanceMg,
                        newBalanceMg = adjusted.balanceMg,
                        metadata = metadata,
                        updatedAtMs = now,
                    )
                    stats?.let { it.clientRevertsAppliedCount++ }
                }
            } else {
                journal.find(shotId)?.let { entry ->
                    resolvedLinkId = resolveFallbackShotLink(entry, inventory, linkStore)?.linkId.orEmpty()
                }
            }

            clearJournalBeanFieldsForRevert(journal, shotId)
            resp.appliedClientRevertShotIds.add(shotId)
            clientRevertedShotLinks[shotId] = resolvedLinkId
        }
        if (clientRevertedShotLinks.isNotEmpty()) {
            linkStore.markPeerClientRevertedShots(clientId, clientRevertedShotLinks, now)
        }
        if (clientRevertLedgerEventIds.isNotEmpty()) {
            linkStore.recordPeerClientSubmittedEventIds(clientId, clientRevertLedgerEventIds)
        }

        // 1. Apply client note/rating LWW updates strictly to existing OpenHOYI shots (never import manual non-HOYI brews!).
        for (update in request.clientNoteUpdates) {
            if (update.shotId.isEmpty() || update.notesUpdatedAtMs <= 0L) continue
            if (update.shotId in clientRevertedShotIds) continue
            val existing = journal.find(update.shotId) ?: continue
            val localTs = existing.notes.notesUpdatedAtMs ?: 0L
            if (update.notesUpdatedAtMs > localTs) {
                val validRating = update.rating?.takeIf { it in 1..5 }
                val nextNotes = existing.notes.copy(
                    taste = update.taste,
                    rating = validRating,
                    grind = update.grind.ifEmpty { existing.notes.grind },
                    notesUpdatedAtMs = update.notesUpdatedAtMs,
                )
                journal.edit(update.shotId, nextNotes)
                updatedFromClientShots.add(update.shotId)
                stats?.let { it.notesUpdatedCount++ }
            }
        }

        // 2. Project eligible real ENDED shots (including pre-link historical backfill with deductedDoseMg=0),
        //    shot reverts, and newer OpenHOYI-side note updates.
        //    Do NOT persist syncedShots / revertedPushed yet — defer until explicit ACK in session/commit!
        val peerCursor = linkStore.peerCursor(clientId)
        stats?.pendingNewBrews?.clear()
        stats?.pendingNoteUpdates?.clear()
        stats?.pendingRevertedShots?.clear()

        var hasPendingBrewChanges = false
        val visitedShotIds = HashSet<String>()

        for (entry in journal.entries()) {
            val obs = entry.observation
            val shotId = obs.id
            visitedShotIds.add(shotId)
            val prior = peerCursor.syncedShots[shotId]
            val revertEvent = revertByShot[shotId]

            if (revertEvent != null) {
                // Reverted shot: skip if never synced to this peer; send revert instruction if previously synced.
                if (prior != null && !prior.revertedPushed) {
                    resp.revertedShots.add(
                        SyncDtos.RevertedShotDto(
                            shotId,
                            revertEvent.eventId,
                            revertEvent.occurredAtEpochMs ?: now,
                        ),
                    )
                    stats?.pendingRevertedShots?.add(shotId)
                    hasPendingBrewChanges = true
                }
                continue
            }

            if (obs.status != "ENDED") continue

            val consumeEv = consumeByShot[shotId]
            val link = consumeEv?.let { linkStore.findLinkByBatch(it.batchId) }
                ?: resolveFallbackShotLink(entry, inventory, linkStore)
                ?: continue

            // Pre-link shots in baselineShotIds (or whose consume event was frozen in baselineEventIds)
            // are backfilled with historicalBackfill=true & stockAlreadySettled=true & deductedDoseMg=0
            // so BeanShelf displays them without ever double-deducting bean stock.
            val baseline = peerCursor.linkBaselines[link.linkId]
            val isHistoricalBackfill = baseline != null && (
                shotId in baseline.baselineShotIds ||
                    (consumeEv != null && consumeEv.eventId in baseline.baselineEventIds)
                )

            // Authoritative real extraction check: either deducted via shot-dose:<shotId> (classified by
            // RealExtractionClassifier) OR explicitly associated non-rinse shot with weight/duration evidence.
            val isRealExtraction = consumeEv != null || isQualifiedFallbackShot(entry)
            if (!isRealExtraction) continue

            if (prior == null) {
                val dto = buildBrewRecordDto(entry, link.linkId, consumeEv, isHistoricalBackfill, metadata)
                resp.brews.add(dto)
                stats?.pendingNewBrews?.put(
                    shotId,
                    BeanSyncLinkStore.PeerShotState(
                        shotId = shotId,
                        linkId = link.linkId,
                        syncedAtMs = now,
                        revertedPushed = false,
                        lastNotesUpdatedAtMs = entry.notes.notesUpdatedAtMs ?: 0L,
                    ),
                )
                hasPendingBrewChanges = true
            } else {
                val localNoteTs = entry.notes.notesUpdatedAtMs ?: 0L
                if (shotId in updatedFromClientShots) {
                    stats?.pendingNoteUpdates?.put(shotId, prior.copy(lastNotesUpdatedAtMs = localNoteTs))
                    hasPendingBrewChanges = true
                } else if (localNoteTs > prior.lastNotesUpdatedAtMs) {
                    val nu = SyncDtos.BrewNoteUpdateDto()
                    nu.shotId = shotId
                    nu.rating = entry.notes.rating
                    nu.taste = entry.notes.taste
                    nu.grind = entry.notes.grind
                    nu.curveExpectation = entry.notes.curveExpectation
                    nu.nextAdjustment = entry.notes.nextAdjustment
                    nu.notesUpdatedAtMs = localNoteTs
                    resp.noteUpdatesFromServer.add(nu)
                    stats?.pendingNoteUpdates?.put(shotId, prior.copy(lastNotesUpdatedAtMs = localNoteTs))
                    stats?.let { it.notesUpdatedCount++ }
                    hasPendingBrewChanges = true
                }
            }
        }

        // Also propagate reverts for shots that were deleted from BrewJournal after reverting.
        for ((shotId, revertEvent) in revertByShot) {
            if (shotId in visitedShotIds) continue
            val prior = peerCursor.syncedShots[shotId]
            if (prior != null && !prior.revertedPushed) {
                resp.revertedShots.add(
                    SyncDtos.RevertedShotDto(
                        shotId,
                        revertEvent.eventId,
                        revertEvent.occurredAtEpochMs ?: now,
                    ),
                )
                stats?.pendingRevertedShots?.add(shotId)
                hasPendingBrewChanges = true
            }
        }

        resp.brewSeq = if (hasPendingBrewChanges) {
            linkStore.currentBrewSeq() + 1L
        } else {
            linkStore.currentBrewSeq()
        }
        return resp
    }

    override fun commitSession(
        clientId: String,
        request: SyncDtos.SessionCommitRequest,
    ): SyncDtos.SessionCommitResponse {
        val now = clock()
        val linkStore = linkStoreProvider()
        val stats = sessionStats.remove(request.sessionId)

        val ackedShotIds = request.ackedShotIds.toSet()
        val ackedRevertIds = request.ackedRevertShotIds.toSet()
        val committedNewBrews = stats?.pendingNewBrews?.values
            ?.filter { it.shotId in ackedShotIds }
            .orEmpty()
        val committedNoteUpdates = stats?.pendingNoteUpdates?.values?.toList().orEmpty()
        val committedReverts = stats?.pendingRevertedShots
            ?.filter { it in ackedRevertIds }
            .orEmpty()

        val allShotsToPersist = committedNewBrews + committedNoteUpdates
        if (allShotsToPersist.isNotEmpty() || committedReverts.isNotEmpty()) {
            linkStore.recordPeerShotsSynced(clientId, allShotsToPersist, committedReverts)
        }
        stats?.let {
            it.brewsPushedCount = committedNewBrews.size
            it.revertsPushedCount = committedReverts.size
        }
        val committedBrewSeq = if (allShotsToPersist.isNotEmpty() || committedReverts.isNotEmpty()) {
            maxOf(linkStore.currentBrewSeq(), request.ackedServerBrewSeq)
        } else {
            linkStore.currentBrewSeq()
        }

        val summary = buildSummaryText(stats)
        linkStore.commitPeerCursor(
            peerId = clientId,
            eventSeq = request.ackedServerEventSeq,
            brewSeq = committedBrewSeq,
            syncedAtMs = now,
            summary = summary,
        )
        secretsStoreProvider().touchLastConnected(clientId, now)
        val deviceLabel = secretsStoreProvider().findDevice(clientId)?.clientDeviceName.orEmpty().ifBlank { clientId }
        onLog("INFO", "与 $deviceLabel 同步完成：$summary")
        onAnalyticsSync("incremental_sync", true)
        onStateChanged()

        val resp = SyncDtos.SessionCommitResponse()
        resp.committed = true
        resp.serverTimeMs = now
        resp.committedEventSeq = request.ackedServerEventSeq
        resp.committedBrewSeq = committedBrewSeq
        return resp
    }

    private fun resolvePeerLinkCutoffMs(clientId: String, peerCursor: BeanSyncLinkStore.PeerCursor): Long {
        val candidates = mutableListOf<Long>()
        secretsStoreProvider().findDevice(clientId)?.pairedAtMs?.takeIf { it > 0L }?.let(candidates::add)
        peerCursor.linkBaselines.values.mapNotNull { it.linkedAtMs.takeIf { ts -> ts > 0L } }.minOrNull()?.let(candidates::add)
        peerCursor.lastSyncMs.takeIf { it > 0L }?.let(candidates::add)
        return candidates.minOrNull() ?: 0L
    }

    private fun ensurePeerLinkBaseline(
        clientId: String,
        sessionId: String?,
        link: BeanSyncLinkStore.BeanLink,
        inventory: BeanInventory,
        journal: BrewJournal,
        linkStore: BeanSyncLinkStore,
    ) {
        if (linkStore.peerCursor(clientId).linkBaselines.containsKey(link.linkId)) return
        val linkedAt = clock()
        val allEvents = inventory.events()
        val batchEventIds = LinkedHashSet<String>()
        val batchShotIds = LinkedHashSet<String>()
        for (ev in allEvents) {
            if (ev.batchId != link.localBatchId) continue
            batchEventIds.add(ev.eventId)
            extractShotId(ev.eventId)?.let { batchShotIds.add(it) }
        }
        for (entry in journal.entries()) {
            if (entry.notes.beanId == link.localBeanId) {
                batchShotIds.add(entry.observation.id)
            }
        }
        linkStore.recordPeerLinkBaselineIfAbsent(
            peerId = clientId,
            baseline = BeanSyncLinkStore.PeerLinkBaseline(
                linkId = link.linkId,
                baselineEventIndex = allEvents.size,
                baselineEventIds = batchEventIds,
                baselineShotIds = batchShotIds,
                linkedAtMs = linkedAt,
            ),
        )
        if (!sessionId.isNullOrEmpty()) {
            sessionStats[sessionId]?.newlyLinkedInSession?.add(link.linkId)
        }
    }

    private fun collectUnlinkedServerSummaries(
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        linkStore: BeanSyncLinkStore,
    ): List<SyncDtos.ServerBeanSummary> {
        val out = mutableListOf<SyncDtos.ServerBeanSummary>()
        for (bb in inventory.batches()) {
            val batch = bb.batch
            if (linkStore.findLinkByBatch(batch.id) != null) continue
            val s = SyncDtos.ServerBeanSummary()
            s.linkId = ""
            s.localBeanId = batch.bean.id
            s.localBatchId = batch.id
            s.name = metadata.displayNameOf(batch.bean.id) ?: batch.bean.name
            s.roastDateIso = metadata.effectiveRoastedOn(batch)?.toString().orEmpty()
            s.initialMg = batch.initialMg
            s.balanceMg = bb.balanceMg
            s.archived = metadata.isArchived(batch.id)
            s.storageStatus = metadata.effectiveStorageStatus(batch.id)
            out.add(s)
        }
        return out
    }

    private fun createLocalBeanFromCellar(
        clientId: String,
        linkId: String,
        dto: SyncDtos.BeanSnapshotDto,
        nowMs: Long,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
        linkStore: BeanSyncLinkStore,
    ): BeanSyncLinkStore.BeanLink {
        val localBeanId = UUID.randomUUID().toString()
        val localBatchId = UUID.randomUUID().toString()
        val safeName = BeanMetadataStore.normalizeDisplayName(dto.name).ifBlank { "未命名咖啡豆" }
        val initialMg = maxOf(dto.initialMg, dto.balanceMg, 1_000L)
        val purchasedOn = parseIsoDateOrNull(dto.purchasedDateIso)
        val roastedOn = if (dto.roastDateCleared) null else parseIsoDateOrNull(dto.roastDateIso)

        val addEventId = SyncProtocol.syncAddEventId(clientId, dto.externalBeanId.ifEmpty { linkId })
        inventory.addBatch(
            eventId = addEventId,
            batch = BeanBatch(
                id = localBatchId,
                bean = Bean(localBeanId, safeName),
                initialMg = initialMg,
                purchasedOn = purchasedOn,
                roastedOn = roastedOn,
                openedOn = null,
            ),
            occurredAtEpochMs = nowMs,
        )
        onAnalyticsBeanCreated()

        val desiredBalance = dto.balanceMg.coerceIn(0L, initialMg)
        if (initialMg - desiredBalance > SyncProtocol.BALANCE_EPSILON_MG) {
            inventory.adjust(
                eventId = SyncProtocol.reconcileEventId(linkId),
                batchId = localBatchId,
                deltaMg = desiredBalance - initialMg,
                reason = "与豆仓首次关联对齐余量",
                occurredAtEpochMs = nowMs,
            )
        }

        val link = BeanSyncLinkStore.BeanLink(
            linkId = linkId,
            localBeanId = localBeanId,
            localBatchId = localBatchId,
            externalBeanId = dto.externalBeanId,
            peerId = clientId,
            linkedAtMs = nowMs,
        )
        linkStore.upsertLink(link)
        persistMergedBeanToLocal(link, dto, inventory, metadata)
        return link
    }

    private fun buildLocalBeanSnapshot(
        link: BeanSyncLinkStore.BeanLink,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
    ): SyncDtos.BeanSnapshotDto? {
        val bb = inventory.batches().firstOrNull { it.batch.id == link.localBatchId } ?: return null
        val batch = bb.batch
        val beanMeta = metadata.metadataOf(batch.bean.id)
        val batchMeta = metadata.batchMetadataOf(batch.id)

        val dto = SyncDtos.BeanSnapshotDto()
        dto.linkId = link.linkId
        dto.externalBeanId = link.externalBeanId
        dto.localBeanId = batch.bean.id
        dto.localBatchId = batch.id
        dto.name = beanMeta.displayName.ifEmpty { batch.bean.name }
        dto.roaster = beanMeta.roaster
        dto.country = beanMeta.country
        dto.region = beanMeta.region
        dto.farm = beanMeta.farm
        dto.process = beanMeta.process
        dto.variety = beanMeta.variety
        dto.altitude = beanMeta.altitude
        dto.lotCode = batchMeta.lotCode
        // Explicitly preserve "" (unset) vs "浅烘"
        dto.roastLevel = beanMeta.roastLevel
        dto.agtron = beanMeta.agtron
        dto.roastDateIso = metadata.effectiveRoastedOn(batch)?.toString().orEmpty()
        dto.roastDateCleared = batchMeta.roastedOnCleared
        dto.purchasedDateIso = batch.purchasedOn?.toString().orEmpty()
        dto.openedOnIso = metadata.effectiveOpenedOn(batch)?.toString().orEmpty()
        dto.restDays = beanMeta.restDays
        dto.peakDays = beanMeta.peakDays
        dto.initialMg = batch.initialMg
        dto.balanceMg = if (batchMeta.deleted) 0L else bb.balanceMg
        dto.defaultDoseMg = beanMeta.defaultDoseMg
        dto.priceCents = batchMeta.priceCents
        dto.currency = batchMeta.currency.ifEmpty { BeanMetadataStore.DEFAULT_CURRENCY }
        dto.storageStatus = if (batchMeta.deleted) SyncProtocol.STATUS_DONE else metadata.effectiveStorageStatus(batch.id)
        dto.archived = batchMeta.deleted || metadata.isArchived(batch.id)
        dto.brewStyle = beanMeta.brewStyle.ifEmpty { inferBrewStyleFromCurve(beanMeta.defaultCurveId) }
        dto.rating = beanMeta.rating
        dto.pinned = beanMeta.pinned
        dto.flavorNotes = SyncMatcher.splitFlavorNotes(beanMeta.flavorNotes)
        dto.brewNotes = beanMeta.brewNotes
        dto.remark = batchMeta.remark
        dto.defaultCurveName = beanMeta.defaultCurveId.takeIf(String::isNotBlank)
            ?.let { curveMetaProvider(it).curveName }
            .orEmpty()
        dto.lastGrind = beanMeta.lastGrind

        val combinedTs = LinkedHashMap<String, Long>()
        combinedTs.putAll(beanMeta.updatedAt)
        combinedTs.putAll(batchMeta.updatedAt)
        dto.fieldUpdatedAtMs = combinedTs
        return dto
    }

    private fun persistMergedBeanToLocal(
        link: BeanSyncLinkStore.BeanLink,
        merged: SyncDtos.BeanSnapshotDto,
        inventory: BeanInventory,
        metadata: BeanMetadataStore,
    ) {
        val batch = inventory.batches().firstOrNull { it.batch.id == link.localBatchId }?.batch ?: return
        val curBean = metadata.metadataOf(link.localBeanId)
        val curBatch = metadata.batchMetadataOf(link.localBatchId)

        val beanFieldKeys = setOf(
            "name", "roaster", "country", "region", "farm", "process", "variety", "altitude",
            "roastLevel", "agtron", "restDays", "peakDays", "defaultDoseMg", "brewStyle",
            "rating", "pinned", "flavorNotes", "brewNotes",
        )
        val batchFieldKeys = setOf("lotCode", "roastDateIso", "priceCents", "currency", "storageStatus", "remark")

        val beanUpdatedAt = LinkedHashMap(curBean.updatedAt)
        val batchUpdatedAt = LinkedHashMap(curBatch.updatedAt)
        merged.fieldUpdatedAtMs.forEach { (k, v) ->
            if (k in beanFieldKeys) beanUpdatedAt[k] = v
            if (k in batchFieldKeys) batchUpdatedAt[k] = v
        }

        val normalizedName = safeTrim(merged.name, BeanMetadataStore.MAX_DISPLAY_NAME_CHARS)
        val displayName = if (normalizedName.isNotEmpty() && normalizedName != batch.bean.name) {
            normalizedName
        } else if (curBean.displayName.isNotEmpty() && normalizedName == batch.bean.name) {
            ""
        } else {
            curBean.displayName
        }

        val joinedFlavor = SyncMatcher.joinFlavorForOpenHoyi(merged.flavorNotes, BeanMetadataStore.MAX_FLAVOR_CHARS)
        val nextBeanMeta = curBean.copy(
            flavorNotes = joinedFlavor,
            displayName = displayName,
            defaultDoseMg = merged.defaultDoseMg?.takeIf { it in 1L..BeanMetadataStore.MAX_DOSE_MG },
            roaster = safeTrim(merged.roaster, BeanMetadataStore.MAX_ROASTER_CHARS),
            country = safeTrim(merged.country, BeanMetadataStore.MAX_COUNTRY_CHARS),
            region = safeTrim(merged.region, BeanMetadataStore.MAX_REGION_CHARS),
            farm = safeTrim(merged.farm, BeanMetadataStore.MAX_FARM_CHARS),
            process = safeTrim(merged.process, BeanMetadataStore.MAX_PROCESS_CHARS),
            variety = safeTrim(merged.variety, BeanMetadataStore.MAX_VARIETY_CHARS),
            altitude = safeTrim(merged.altitude, BeanMetadataStore.MAX_ALTITUDE_CHARS),
            roastLevel = safeTrim(merged.roastLevel, BeanMetadataStore.MAX_ROAST_LEVEL_CHARS),
            agtron = merged.agtron?.takeIf { it in 1..BeanMetadataStore.MAX_AGTRON },
            restDays = merged.restDays?.takeIf { it in 0..BeanMetadataStore.MAX_REST_DAYS },
            peakDays = merged.peakDays?.takeIf { it in 0..BeanMetadataStore.MAX_PEAK_DAYS },
            brewStyle = runCatching { BeanMetadataStore.normalizeBrewStyle(merged.brewStyle) }.getOrDefault(""),
            rating = merged.rating?.takeIf { it in 1..5 },
            brewNotes = safeMultiLine(merged.brewNotes, BeanMetadataStore.MAX_BREW_NOTES_CHARS),
            pinned = merged.pinned,
            updatedAt = beanUpdatedAt,
        )
        metadata.putBeanMetadata(link.localBeanId, nextBeanMeta)

        val parsedRoast = parseIsoDateOrNull(merged.roastDateIso)
        val roastOverride: String
        val roastCleared: Boolean
        when {
            parsedRoast != null && parsedRoast != batch.roastedOn -> {
                roastOverride = parsedRoast.toString()
                roastCleared = false
            }
            parsedRoast == null && (merged.roastDateCleared || batch.roastedOn != null) && merged.roastDateIso.isEmpty() -> {
                roastOverride = ""
                roastCleared = batch.roastedOn != null
            }
            else -> {
                roastOverride = ""
                roastCleared = false
            }
        }

        val normalizedStatus = runCatching {
            BeanMetadataStore.normalizeStorageStatus(merged.storageStatus)
        }.getOrDefault(BeanMetadataStore.STATUS_STOCK).ifEmpty { BeanMetadataStore.STATUS_STOCK }
        val archived = SyncProtocol.isArchivedStorageStatus(normalizedStatus)
        val priceCents = merged.priceCents?.takeIf { it in 1L..BeanMetadataStore.MAX_PRICE_CENTS }
        val currency = if (priceCents != null) {
            safeTrim(merged.currency.ifBlank { BeanMetadataStore.DEFAULT_CURRENCY }, BeanMetadataStore.MAX_CURRENCY_CHARS)
        } else {
            ""
        }

        val nextBatchMeta = curBatch.copy(
            archived = curBatch.deleted || archived,
            lotCode = safeTrim(merged.lotCode, BeanMetadataStore.MAX_LOT_CODE_CHARS),
            roastedOnOverride = roastOverride,
            roastedOnCleared = roastCleared,
            priceCents = priceCents,
            currency = currency,
            storageStatus = if (curBatch.deleted) BeanMetadataStore.STATUS_DONE else normalizedStatus,
            remark = safeMultiLine(merged.remark, BeanMetadataStore.MAX_REMARK_CHARS),
            updatedAt = batchUpdatedAt,
        )
        metadata.putBatchMetadata(link.localBatchId, nextBatchMeta)
    }

    private fun buildBrewRecordDto(
        entry: BrewJournal.Entry,
        linkId: String,
        consumeEvent: InventoryEvent?,
        historicalBackfill: Boolean,
        metadata: BeanMetadataStore,
    ): SyncDtos.BrewRecordDto {
        val obs = entry.observation
        val notes = entry.notes
        val curveMeta = curveMetaProvider(obs.curveId)
        val points = runCatching { samplesProvider(obs.id) }.getOrDefault(emptyList())

        val dto = SyncDtos.BrewRecordDto()
        dto.shotId = obs.id
        dto.linkId = linkId
        dto.reverted = false
        dto.deductEventId = consumeEvent?.eventId
        dto.startedAtMs = obs.startedAtMs
        dto.endedAtMs = obs.endedAtMs ?: obs.startedAtMs
        dto.mode = curveMeta.mode
        dto.curveId = obs.curveId
        dto.curveName = curveMeta.curveName
        dto.recipeShareUrl = curveMeta.recipeShareUrl

        val defaultDoseMg = notes.beanId?.let { metadata.defaultDoseMgOf(it) }?.takeIf { it > 0L }
        val displayDoseMg = notes.doseMg?.takeIf { it > 0L }
            ?: consumeEvent?.let { (-it.deltaMg).coerceAtLeast(0L) }?.takeIf { it > 0L }
            ?: defaultDoseMg
            ?: 0L
        val actualDeductedMg = if (historicalBackfill || consumeEvent == null) {
            0L
        } else {
            (-consumeEvent.deltaMg).coerceAtLeast(0L)
        }
        dto.doseMg = displayDoseMg
        dto.deductedDoseMg = actualDeductedMg
        dto.historicalBackfill = historicalBackfill
        dto.stockAlreadySettled = historicalBackfill || consumeEvent == null || actualDeductedMg == 0L

        // Duration: prefer observedMachineElapsedSeconds, fallback to observedSampleCoverageMs, then elapsedMs
        if (obs.observedMachineElapsedSeconds != null && obs.observedMachineElapsedSeconds > 0) {
            dto.durationSeconds = obs.observedMachineElapsedSeconds
            dto.durationSource = SyncProtocol.DURATION_SOURCE_MACHINE
        } else if (obs.observedSampleCoverageMs != null && obs.observedSampleCoverageMs > 0L) {
            dto.durationSeconds = ((obs.observedSampleCoverageMs + 500L) / 1000L).toInt().coerceAtLeast(1)
            dto.durationSource = SyncProtocol.DURATION_SOURCE_SAMPLE_COVERAGE
        } else {
            dto.durationSeconds = (((obs.elapsedMs ?: 0L) + 500L) / 1000L).toInt().coerceAtLeast(0)
            dto.durationSource = SyncProtocol.DURATION_SOURCE_SAMPLE_COVERAGE
        }

        dto.targetTempC = curveMeta.targetTempC
        dto.yieldHundredthsGram = obs.weightHundredthsGram
            ?: points.lastOrNull { it.beverageHundredthsGram != null }?.beverageHundredthsGram

        // Telemetry summary using PR #327 unified compensated displayTemperatureHundredthsC
        if (points.isNotEmpty()) {
            val brewingPoints = points.filter { it.brewing != false }.ifEmpty { points }
            val tempPoints = brewingPoints.filter { it.displayTemperatureC in 40f..120f }
            if (tempPoints.isNotEmpty()) {
                val avgTempHundredths = tempPoints.map { it.displayTemperatureHundredthsC }.average().roundToInt()
                dto.measuredTempAvgHundredthsC = avgTempHundredths
                dto.measuredTempEndHundredthsC = tempPoints.last().displayTemperatureHundredthsC
                dto.tempCompensated = tempPoints.any { it.brewCompensationTenthsC != null }
            }
            dto.peakPressureTenthsBar = brewingPoints.maxOfOrNull { it.pressureTenthsBar }
            dto.avgPressureTenthsBar = brewingPoints.map { it.pressureTenthsBar }.average().roundToInt()
            dto.avgMachineFlowTenthsMlPerSec = brewingPoints.map { it.machineFlowTenthsMlPerSecond }.average().roundToInt()
            dto.totalWaterTenthsMl = points.maxOfOrNull { it.waterTenthsMl }

            val cupFlowSamples = brewingPoints.mapNotNull { it.scaleFlowHundredths }.filter { it >= 0 }
            if (cupFlowSamples.isNotEmpty()) {
                dto.avgCupFlowHundredthsGps = cupFlowSamples.average().roundToInt()
            }
            val firstDropPoint = points.firstOrNull { p ->
                val w = p.beverageHundredthsGram ?: p.weightHundredthsGram ?: 0
                w >= 10 // >= 0.1g
            }
            dto.firstDropMs = firstDropPoint?.elapsedMs
        }

        dto.grind = notes.grind
        dto.taste = notes.taste
        dto.curveExpectation = notes.curveExpectation
        dto.nextAdjustment = notes.nextAdjustment
        dto.rating = notes.rating
        dto.notesUpdatedAtMs = notes.notesUpdatedAtMs
        return dto
    }

    private fun resolveFallbackShotLink(
        entry: BrewJournal.Entry,
        inventory: BeanInventory,
        linkStore: BeanSyncLinkStore,
    ): BeanSyncLinkStore.BeanLink? {
        val beanId = entry.notes.beanId ?: return null
        val matchingBatchIds = inventory.batches()
            .filter { it.batch.bean.id == beanId }
            .map { it.batch.id }
        return matchingBatchIds.firstNotNullOfOrNull { linkStore.findLinkByBatch(it) }
    }

    private fun isQualifiedFallbackShot(entry: BrewJournal.Entry): Boolean {
        val obs = entry.observation
        if (entry.notes.beanId == null) return false
        if (isShortManualRinse(obs.curveId, ended = true, seconds = obs.observedMachineElapsedSeconds, interrupted = obs.machineTimingInterrupted)) {
            return false
        }
        val weight = obs.weightHundredthsGram ?: 0
        val dur = obs.observedMachineElapsedSeconds ?: ((obs.observedSampleCoverageMs ?: 0L) / 1000L).toInt()
        return weight >= 500 || dur >= 8
    }

    private fun inferBrewStyleFromCurve(curveId: String): String {
        if (curveId.isBlank()) return ""
        return when (curveMetaProvider(curveId).mode) {
            SyncProtocol.BREW_MODE_AUTO_POUR -> BeanMetadataStore.STYLE_HAND
            else -> BeanMetadataStore.STYLE_ESP
        }
    }

    private fun extractShotId(eventId: String): String? = when {
        eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_DOSE) ->
            eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_DOSE).takeIf(String::isNotBlank)
        eventId.startsWith(SyncProtocol.EVENT_PREFIX_SHOT_REVERT) ->
            eventId.removePrefix(SyncProtocol.EVENT_PREFIX_SHOT_REVERT).takeIf(String::isNotBlank)
        else -> null
    }

    private fun parseIsoDateOrNull(iso: String): LocalDate? =
        iso.takeIf(String::isNotBlank)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    private fun safeTrim(raw: String, maxChars: Int): String {
        val cleaned = BeanMetadataStore.stripControlChars(raw, allowNewline = false).trim().replace(Regex("\\s+"), " ")
        return if (cleaned.length <= maxChars) cleaned else cleaned.substring(0, maxChars)
    }

    private fun safeMultiLine(raw: String, maxChars: Int): String {
        val cleaned = BeanMetadataStore.stripControlChars(raw.replace("\r\n", "\n").replace('\r', '\n'), allowNewline = true).trim()
        return if (cleaned.length <= maxChars) cleaned else cleaned.substring(0, maxChars)
    }

    private fun resolveLinkForLedgerEvent(
        rawLinkId: String,
        linkStore: BeanSyncLinkStore,
    ): BeanSyncLinkStore.BeanLink? {
        linkStore.findLink(rawLinkId)?.let { return it }
        if (rawLinkId.startsWith(SyncProtocol.LINK_PREFIX_BEANSHELF)) {
            val extId = rawLinkId.removePrefix(SyncProtocol.LINK_PREFIX_BEANSHELF)
            if (extId.isNotEmpty()) {
                linkStore.findLinkByExternalBean(extId)?.let { return it }
            }
        }
        return null
    }

    private fun restoreDoneBatchIfRefilled(
        batchId: String,
        previousBalanceMg: Long,
        newBalanceMg: Long,
        metadata: BeanMetadataStore,
        updatedAtMs: Long,
    ) {
        if (previousBalanceMg > 0L || newBalanceMg <= 0L) return
        if (metadata.isDeleted(batchId)) return
        if (metadata.effectiveStorageStatus(batchId) == BeanMetadataStore.STATUS_DONE) {
            metadata.restore(batchId, updatedAtMs = updatedAtMs)
        }
    }

    private fun clearJournalBeanFieldsForRevert(journal: BrewJournal, shotId: String) {
        synchronized(journal) {
            val entry = journal.find(shotId) ?: return
            val notes = entry.notes
            if (notes.beanId != null || notes.beanName != null || notes.doseMg != null) {
                journal.edit(shotId, notes.copy(beanId = null, beanName = null, doseMg = null))
            }
        }
    }

    private fun buildSummaryText(stats: ActiveSessionStats?): String {
        if (stats == null) return "同步完成"
        val parts = mutableListOf<String>()
        val beans = stats.reconciledCount + stats.beansMergedCount + stats.newServerBeansCount
        if (beans > 0) parts.add("$beans 款豆")
        if (stats.clientLedgerCount > 0) parts.add("${stats.clientLedgerCount} 条流水")
        if (stats.brewsPushedCount > 0) parts.add("${stats.brewsPushedCount} 条出杯")
        val reverts = stats.revertsPushedCount + stats.clientRevertsAppliedCount
        if (reverts > 0) parts.add("$reverts 条退豆")
        if (stats.notesUpdatedCount > 0) parts.add("${stats.notesUpdatedCount} 条笔记")
        return if (parts.isEmpty()) "已是最新，无需更新" else "已同步 ${parts.joinToString(" · ")}"
    }
}

/**
 * Process-level Android owner hosting the BeanShelf LAN Sync Server (`SyncServerHost` + `NsdAdvertiser`),
 * exposing full observable state & actions for Phase 2 Settings UI while strictly enforcing
 * multi-process isolation and formal vs. mock package/port separation.
 */
internal class BeanShelfSyncOwner(private val app: MobileApplication) {
    data class PairedDeviceUi(
        val clientId: String,
        val deviceName: String,
        val appId: String,
        val versionName: String,
        val pairedAtMs: Long,
        val lastSyncMs: Long,
        val lastSyncSummary: String,
    )

    data class UiState(
        val enabled: Boolean = false,
        val running: Boolean = false,
        val nsdRegistered: Boolean = false,
        val nsdServiceName: String = "",
        val lanIp: String? = null,
        val boundPort: Int = -1,
        val serverId: String = "",
        val serverAppId: String = "",
        val serverBuildType: String = "",
        val activePin: String? = null,
        val activePinExpiresAtMs: Long = 0L,
        val pairingQrUri: String? = null,
        val pendingPairRequests: List<SyncServerHost.PendingPairRequest> = emptyList(),
        val pairedDevices: List<PairedDeviceUi> = emptyList(),
        val lastSyncAtMs: Long = 0L,
        val lastSyncSummary: String = "",
        val recentLogs: List<BeanShelfSyncLogEntry> = emptyList(),
        val lastError: String? = null,
    ) {
        val addressDisplay: String
            get() {
                if (boundPort <= 0) return ""
                val host = lanIp ?: "127.0.0.1"
                return "$host:$boundPort"
            }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { BeanShelfSyncPreferences.create(app) }
    private val nsdAdvertiser by lazy { NsdAdvertiser(app) }
    private val observers = LinkedHashMap<String, (UiState) -> Unit>()
    private val logBuffer = CopyOnWriteArrayList<BeanShelfSyncLogEntry>()
    private val lock = Any()

    @Volatile private var serviceActive = false
    @Volatile private var pendingRequests: List<SyncServerHost.PendingPairRequest> = emptyList()
    @Volatile private var nsdRegistered = false
    @Volatile private var nsdServiceName = ""
    @Volatile private var lastError: String? = null
    @Volatile private var cachedState: UiState = UiState(
        serverAppId = app.packageName,
        serverBuildType = BuildConfig.BUILD_TYPE,
    )

    private val backend by lazy {
        BeanShelfSyncBackend(
            serverAppId = app.packageName,
            serverBuildType = BuildConfig.BUILD_TYPE,
            serverVersionName = BuildConfig.VERSION_NAME,
            deviceName = resolveDeviceName(),
            inventoryProvider = { app.beanInventoryResult.getOrThrow() },
            metadataProvider = { app.beanMetadataResult.getOrThrow() },
            journalProvider = { app.journalResult.getOrThrow() },
            linkStoreProvider = { app.beanSyncLinksResult.getOrThrow() },
            secretsStoreProvider = { app.beanSyncSecretsResult.getOrThrow() },
            samplesProvider = { shotId -> runCatching { app.samples.load(shotId) }.getOrDefault(emptyList()) },
            curveMetaProvider = ::resolveCurveMeta,
            onPendingChanged = { list -> pendingRequests = list },
            onStateChanged = { publishState() },
            onLog = ::appendLog,
            onAnalyticsSync = { action, ok -> app.analytics.trackDoucangSync(action, ok) },
            onAnalyticsBeanCreated = { app.analytics.trackBeanAction("create", "doucang_sync") },
        )
    }

    private val serverHost by lazy { SyncServerHost(backend) }

    val state: UiState
        get() = cachedState

    fun observe(key: String, listener: (UiState) -> Unit) {
        val current = synchronized(lock) {
            observers[key] = listener
            rebuildStateLocked()
        }
        listener(current)
    }

    fun unobserve(key: String) {
        synchronized(lock) { observers.remove(key) }
    }

    fun serviceCreated(service: MobileService) {
        serviceActive = true
        if (prefs.enabled) {
            startServerInternal()
        } else {
            publishState()
        }
    }

    fun serviceDestroyed(service: MobileService) {
        serviceActive = false
        if (BeanShelfSyncLifecyclePolicy.shouldStopOnServiceDestroy(prefs.enabled)) {
            stopServerInternal()
        } else {
            publishState()
        }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.enabled = enabled
        if (enabled) {
            startServerInternal(userInitiated = true)
        } else {
            stopServerInternal()
            releaseSyncKeepaliveService()
        }
    }

    fun ensurePairingPin(): SyncServerHost.ActivePinInfo {
        val pin = serverHost.ensureActivePin()
        publishState()
        return pin
    }

    fun rotatePairingPin(): SyncServerHost.ActivePinInfo {
        val pin = serverHost.rotatePin()
        publishState()
        return pin
    }

    fun approvePairing(pairSessionId: String): Boolean {
        val approved = serverHost.approvePairing(pairSessionId) != null
        publishState()
        return approved
    }

    fun rejectPairing(pairSessionId: String): Boolean {
        val rejected = serverHost.rejectPairing(pairSessionId)
        if (rejected) app.analytics.trackDoucangSync("first_pair", success = false)
        publishState()
        return rejected
    }

    fun unpairDevice(clientId: String): Boolean {
        val removed = runCatching { app.beanSyncSecretsResult.getOrThrow().unpairDevice(clientId) }.getOrDefault(false)
        if (removed) {
            runCatching { app.beanSyncLinksResult.getOrNull()?.removeLinksForPeer(clientId) }
            appendLog("INFO", "已解除配对设备：$clientId")
        }
        publishState()
        return removed
    }

    fun refreshNetworkAndBroadcast() {
        synchronized(lock) {
            if (serverHost.isRunning) {
                val port = serverHost.boundPort
                if (port > 0) {
                    startNsdLocked(port)
                }
            } else if (prefs.enabled) {
                startServerInternal()
                return
            }
        }
        publishState()
    }

    fun startIfEnabled() {
        if (prefs.enabled) {
            startServerInternal()
        } else {
            publishState()
        }
    }

    fun shutdown() {
        stopServerInternal()
    }

    private fun startServerInternal(userInitiated: Boolean = false) {
        val procName = currentProcessName()
        if (!beanShelfSyncProcessAllowed(app.packageName, procName, BuildConfig.MOCK_MODE)) {
            appendLog("WARN", "子进程禁止启动同步服务：$procName")
            if (userInitiated) app.analytics.trackDoucangSync("enable_service", success = false)
            return
        }
        synchronized(lock) {
            if (serverHost.isRunning) {
                publishStateLocked()
                return
            }
            val preferredPort = prefs.preferredPort.takeIf { it in 1024..65535 }
                ?: beanShelfSyncDefaultPort(app.packageName, BuildConfig.MOCK_MODE)
            try {
                val bound = serverHost.start(preferredPort, true)
                lastError = null
                appendLog("INFO", "局域网同步服务已启动，监听端口 $bound")
                if (userInitiated) app.analytics.trackDoucangSync("enable_service", success = true)
                startNsdLocked(bound)
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                if (userInitiated) app.analytics.trackDoucangSync("enable_service", success = false)
                appendLog("ERROR", "启动同步服务失败：$lastError")
            }
            publishStateLocked()
        }
        if (BeanShelfSyncLifecyclePolicy.shouldRequestKeepalive(
                enabled = prefs.enabled,
                serverRunning = serverHost.isRunning,
                processAllowed = true,
            )
        ) {
            requestSyncKeepaliveService()
        }
    }

    private fun requestSyncKeepaliveService() {
        runCatching {
            val intent = android.content.Intent(app, MobileService::class.java)
                .setAction(MobileService.SYNC_KEEPALIVE)
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
        }.onFailure { err ->
            appendLog("WARN", "前台保活请求未生效(${err.javaClass.simpleName})，服务仍在进程内保持运行")
        }
    }

    private fun releaseSyncKeepaliveService() {
        runCatching {
            if (serviceActive) {
                val intent = android.content.Intent(app, MobileService::class.java)
                    .setAction(MobileService.SYNC_RELEASE)
                app.startService(intent)
            }
        }
    }

    private fun stopServerInternal() {
        synchronized(lock) {
            nsdAdvertiser.stop()
            nsdRegistered = false
            nsdServiceName = ""
            if (serverHost.isRunning) {
                serverHost.stop()
                appendLog("INFO", "局域网同步服务已停止")
            }
            pendingRequests = emptyList()
            publishStateLocked()
        }
    }

    private fun startNsdLocked(port: Int) {
        val serverId = runCatching { app.beanSyncSecretsResult.getOrThrow().serverId() }.getOrDefault("")
        if (serverId.isBlank()) return
        nsdAdvertiser.start(
            port,
            serverId,
            app.packageName,
            BuildConfig.BUILD_TYPE,
            resolveDeviceName(),
            object : NsdAdvertiser.Listener {
                override fun onRegistered(serviceName: String, registeredPort: Int) {
                    nsdRegistered = true
                    nsdServiceName = serviceName
                    appendLog("INFO", "mDNS 广播上线：$serviceName (:$registeredPort)")
                    publishState()
                }

                override fun onUnregistered(serviceName: String) {
                    nsdRegistered = false
                    nsdServiceName = ""
                    publishState()
                }

                override fun onError(stage: String, errorCode: Int) {
                    nsdRegistered = false
                    appendLog("WARN", "mDNS 广播异常($stage, code=$errorCode)，仍支持 IP:端口直连")
                    publishState()
                }
            },
        )
    }

    private fun publishState() {
        val next: UiState
        val snapshotObservers: List<(UiState) -> Unit>
        synchronized(lock) {
            next = rebuildStateLocked()
            snapshotObservers = observers.values.toList()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            snapshotObservers.forEach { it(next) }
        } else {
            mainHandler.post { snapshotObservers.forEach { it(next) } }
        }
    }

    private fun publishStateLocked() {
        val next = rebuildStateLocked()
        val snapshotObservers = observers.values.toList()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            snapshotObservers.forEach { it(next) }
        } else {
            mainHandler.post { snapshotObservers.forEach { it(next) } }
        }
    }

    private fun rebuildStateLocked(): UiState {
        val running = serverHost.isRunning
        val port = if (running) serverHost.boundPort else -1
        val lanIp = if (running) detectLanIpv4Address() else null
        val secrets = app.beanSyncSecretsResult.getOrNull()
        val links = app.beanSyncLinksResult.getOrNull()
        val serverId = secrets?.serverId().orEmpty()
        val activePin = if (running) serverHost.activePinIfValid else null

        val qrUri = if (running && port > 0 && serverId.isNotBlank()) {
            val hostForQr = lanIp ?: "127.0.0.1"
            runCatching {
                PairingQrCodec.encode(
                    PairingQrCodec.Payload(
                        SyncProtocol.PROTOCOL_VERSION,
                        hostForQr,
                        port,
                        activePin?.pin.orEmpty(),
                        serverId,
                        app.packageName,
                        BuildConfig.BUILD_TYPE,
                        resolveDeviceName(),
                    ),
                )
            }.getOrNull()
        } else null

        val devicesUi = secrets?.pairedDevices().orEmpty().map { d ->
            val cursor = links?.peerCursor(d.clientId)
            PairedDeviceUi(
                clientId = d.clientId,
                deviceName = d.clientDeviceName.ifBlank { d.clientId },
                appId = d.clientAppId,
                versionName = d.clientVersionName,
                pairedAtMs = d.pairedAtMs,
                lastSyncMs = cursor?.lastSyncMs ?: 0L,
                lastSyncSummary = cursor?.lastSyncSummary.orEmpty(),
            )
        }
        val latestCursor = links?.allPeerCursors().orEmpty().maxByOrNull { it.lastSyncMs }

        val next = UiState(
            enabled = prefs.enabled,
            running = running,
            nsdRegistered = nsdRegistered,
            nsdServiceName = nsdServiceName,
            lanIp = lanIp,
            boundPort = port,
            serverId = serverId,
            serverAppId = app.packageName,
            serverBuildType = BuildConfig.BUILD_TYPE,
            activePin = activePin?.pin,
            activePinExpiresAtMs = activePin?.expiresAtMs ?: 0L,
            pairingQrUri = qrUri,
            pendingPairRequests = pendingRequests,
            pairedDevices = devicesUi,
            lastSyncAtMs = latestCursor?.lastSyncMs ?: 0L,
            lastSyncSummary = latestCursor?.lastSyncSummary.orEmpty(),
            recentLogs = logBuffer.toList(),
            lastError = lastError,
        )
        cachedState = next
        return next
    }

    private fun resolveCurveMeta(curveId: String): BeanShelfCurveMeta {
        if (curveId == ShotHistory.MANUAL_CURVE_ID) {
            return BeanShelfCurveMeta("手动拨杆", SyncProtocol.BREW_MODE_MANUAL_LEVER)
        }
        if (curveId == ShotHistory.LEVER_AUTO_CURVE_ID) {
            return BeanShelfCurveMeta("右拨杆自动", SyncProtocol.BREW_MODE_RIGHT_LEVER)
        }
        val item = runCatching { app.curves.find(curveId) }.getOrNull()
        val name = app.historicalCurveName(curveId) ?: curveId
        if (item == null) {
            val mode = if (CurveSequenceDocument.isSequenceId(curveId)) {
                SyncProtocol.BREW_MODE_AUTO_POUR
            } else {
                SyncProtocol.BREW_MODE_ESPRESSO
            }
            return BeanShelfCurveMeta(name, mode)
        }
        val seq = item.sequenceDocument
        if (seq != null) {
            val mode = when (seq.mode) {
                CurveSequenceDocument.Mode.AUTO_POUR -> SyncProtocol.BREW_MODE_AUTO_POUR
                CurveSequenceDocument.Mode.CUSTOM_GROUP -> SyncProtocol.BREW_MODE_CUSTOM_GROUP
            }
            val url = runCatching { CurveShareCodec.encodeShareUrl(seq) }.getOrDefault("")
            return BeanShelfCurveMeta(name, mode, seq.initialTemperatureC, url)
        }
        val custom = item.customDocument
        if (custom != null) {
            val url = runCatching { CurveShareCodec.encodeShareUrl(custom) }.getOrDefault("")
            return BeanShelfCurveMeta(name, SyncProtocol.BREW_MODE_ESPRESSO, custom.temperatureC, url)
        }
        val factory = item.factoryCurve
        if (factory != null) {
            val url = runCatching { CurveShareCodec.encodeShareUrl(item) }.getOrNull().orEmpty()
            return BeanShelfCurveMeta(name, SyncProtocol.BREW_MODE_ESPRESSO, factory.temperatureC, url)
        }
        return BeanShelfCurveMeta(name, SyncProtocol.BREW_MODE_ESPRESSO)
    }

    private fun appendLog(level: String, message: String) {
        logBuffer.add(0, BeanShelfSyncLogEntry(System.currentTimeMillis(), level, message))
        while (logBuffer.size > 20) {
            runCatching { logBuffer.removeAt(logBuffer.size - 1) }
        }
    }

    private fun resolveDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val brand = Build.BRAND?.trim().orEmpty()
        return when {
            model.isEmpty() -> "OpenHOYI"
            brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true) -> "$brand $model"
            else -> model
        }.take(32)
    }

    private fun currentProcessName(): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName() else null
    }.getOrNull()

    companion object {
        fun detectLanIpv4Address(): String? = runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            var fallbackPrivate: String? = null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.orEmpty().lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet")) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                            return@runCatching ip
                        }
                        if (fallbackPrivate == null) fallbackPrivate = ip
                    }
                }
            }
            fallbackPrivate
        }.getOrNull()
    }
}
