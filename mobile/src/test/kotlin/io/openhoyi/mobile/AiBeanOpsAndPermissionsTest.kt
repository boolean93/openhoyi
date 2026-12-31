package io.openhoyi.mobile

import com.openhoyi.sync.engine.SyncClientEngine
import com.openhoyi.sync.engine.SyncServerHost
import com.openhoyi.sync.protocol.SyncDtos
import com.openhoyi.sync.protocol.SyncProtocol
import com.openhoyi.sync.transport.TinyHttpClient
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.mcp.McpCallContext
import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class AiBeanOpsAndPermissionsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class MemBinStorage : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private class MemHistoryStorage : ShotHistory.Storage {
        var raw: String = ""
        override fun read(): String = raw
        override fun write(value: String) { raw = value }
    }

    private class MemTextStorage :
        BeanMetadataStore.Storage,
        BrewJournal.Storage,
        BeanPreparation.Storage,
        BeanSyncLinkStore.Storage,
        BeanSyncSecretsStore.Storage,
        CustomCurveStore.Storage,
        CurveSequenceStore.Storage,
        OpenMcpProposalInbox.Storage,
        OpenMcpAuditLog.Storage {
        var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
    }

    private class MemDefaultBeanStorage : DefaultBeanPreference.Storage {
        var beanId: String? = null
        var preferredBatchId: String? = null
        var doseMg: Long? = null
        override fun readBeanId(): String? = beanId
        override fun readPreferredBatchId(): String? = preferredBatchId
        override fun readDoseMg(): Long? = doseMg
        override fun write(beanId: String?, preferredBatchId: String?, doseMg: Long?) {
            this.beanId = beanId
            this.preferredBatchId = preferredBatchId
            this.doseMg = doseMg
        }
    }

    private val epoch = AiCurveWriteCoordinator.Epoch("session-v2", 1L)

    private fun sampleCustomCurve(id: String = CustomCurveDocument.newId(), name: String = "My Espresso", category: String? = "中烘"): CustomCurveDocument =
        CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(90, 900)),
            totalWaterLimitMl = 90,
            category = category,
        )

    private fun sampleUserSequence(id: String = CurveSequenceDocument.newId(), name: String = "Morning V60"): CurveSequenceDocument =
        CurveSequenceDocument.decode(
            JSONObject()
                .put("schema", 1)
                .put("kind", CurveSequenceDocument.KIND)
                .put("id", id)
                .put("name", name)
                .put("mode", "auto-pour")
                .put("targetHundredthsGram", 0)
                .put("brewNote", "Medium grind")
                .put(
                    "autoPour",
                    JSONObject()
                        .put("pours", 5)
                        .put("waterPerPourMl", 45)
                        .put("firstPourMl", JSONObject.NULL)
                        .put("flowTenthsMlPerSecond", 40)
                        .put("cycleEverySeconds", 30)
                        .put("firstCycleSeconds", JSONObject.NULL)
                        .put("startTemperatureC", 93)
                        .put("laterTemperatureC", 90)
                        .put("changeAtPour", 4)
                        .put("doseTenthsGram", 150),
                )
                .toString(),
        )

    // =========================================================================
    // 1. BeanMetadataStore schema v4 soft-delete & v3 auto-downgrade
    // =========================================================================

    @Test
    fun beanMetadataStoreV4SoftDeleteRoundTripsAndDowngradesToV3WhenCleared() {
        val storage = MemTextStorage()
        val clock = AtomicLong(1_760_000_000_000L)
        val store = BeanMetadataStore(storage, clock = { clock.get() })

        store.setDisplayName("bean-1", "Ethiopia Guji", clock.get())
        assertEquals(3, JSONObject(storage.raw!!).getInt("schema"))

        store.setDeleted("batch-1", deleted = true, deletedAtMs = 1_760_000_001_000L, updatedAtMs = 1_760_000_001_000L)
        assertTrue(store.isDeleted("batch-1"))
        assertTrue(store.isArchived("batch-1"))
        assertEquals(BeanMetadataStore.STATUS_DONE, BeanMetadataStore.effectiveStorageStatus(store.batchMetadataOf("batch-1")))
        assertEquals(4, JSONObject(storage.raw!!).getInt("schema"))

        // Reload verifies v4 decode & checksum.
        val reloaded = BeanMetadataStore(storage, clock = { clock.get() })
        assertTrue(reloaded.isDeleted("batch-1"))
        assertEquals(1_760_000_001_000L, reloaded.batchMetadataOf("batch-1").deletedAtMs)

        // Tamper detection on v4 checksum.
        val tampered = JSONObject(storage.raw!!).put("checksum", "0".repeat(64)).toString()
        val tamperedStorage = MemTextStorage().apply { raw = tampered }
        assertTrue(runCatching { BeanMetadataStore(tamperedStorage) }.isFailure)

        // Restoring clears deleted flag and downgrades schema back to v3 for compatibility.
        reloaded.restore("batch-1", updatedAtMs = 1_760_000_002_000L)
        assertFalse(reloaded.isDeleted("batch-1"))
        assertFalse(reloaded.isArchived("batch-1"))
        assertEquals(BeanMetadataStore.STATUS_STOCK, BeanMetadataStore.effectiveStorageStatus(reloaded.batchMetadataOf("batch-1")))
        assertEquals(3, JSONObject(storage.raw!!).getInt("schema"))
    }

    // =========================================================================
    // 2. BeanLifecycleOps: stock adjust + CAS + undo, mark done, soft delete,
    //    active-extraction guard, default bean rollover/clear, shot cleanup + undo
    // =========================================================================

    @Test
    fun stockAdjustCasMarkDoneAndUndoPreserveAppendOnlyLedger() {
        val clock = AtomicLong(1_760_100_000_000L)
        val inv = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val meta = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val prep = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        val defaultBean = DefaultBeanPreference(MemDefaultBeanStorage())

        inv.addBatch("add-1", BeanBatch("batch-1", Bean("bean-1", "Yirgacheffe"), 250_000L, null, LocalDate.of(2026, 12, 1)), clock.get())
        defaultBean.set("bean-1", "batch-1", 18_000L)
        prep.prepare("prep-1", "batch-1", "bean-1", "Yirgacheffe", 18_000L, inv)

        // Concurrent balance mismatch must fail CAS.
        assertTrue(
            runCatching {
                BeanLifecycleOps.adjustStock(
                    specs = listOf(BeanLifecycleOps.StockAdjustSpec("batch-1", 200_000L, "Scale check", expectedBalanceMg = 240_000L)),
                    inventory = inv,
                    metadata = meta,
                    preparation = prep,
                    defaultBean = defaultBean,
                )
            }.isFailure,
        )

        // Adjust 250g -> 0g with markDone cancels deferred prep & clears default bean.
        val undo = BeanLifecycleOps.adjustStock(
            specs = listOf(BeanLifecycleOps.StockAdjustSpec("batch-1", 0L, "Forgot to log cups", markDone = true, expectedBalanceMg = 250_000L)),
            inventory = inv,
            metadata = meta,
            preparation = prep,
            defaultBean = defaultBean,
            clock = { clock.incrementAndGet() },
        )
        assertEquals(0L, inv.batches().single().balanceMg)
        assertTrue(meta.isArchived("batch-1"))
        assertNull(defaultBean.current())
        assertNull(prep.current())
        val eventCountAfterAdjust = inv.events().size

        // Undo appends reverse ADJUST event (never erases ledger) and restores metadata/default/prep.
        assertTrue(
            BeanLifecycleOps.undoStockAdjust(
                undo = undo,
                undoReason = "Undo test",
                inventory = inv,
                metadata = meta,
                preparation = prep,
                defaultBean = defaultBean,
                clock = { clock.incrementAndGet() },
            ),
        )
        assertEquals(250_000L, inv.batches().single().balanceMg)
        assertFalse(meta.isArchived("batch-1"))
        assertEquals("bean-1", defaultBean.current()?.beanId)
        assertEquals("batch-1", prep.current()?.batchId)
        assertEquals(eventCountAfterAdjust + 1, inv.events().size)
    }

    @Test
    fun softDeleteGuardsActiveExtractionRollsOverDefaultBeanAndUndoesCleanly() {
        val clock = AtomicLong(1_760_200_000_000L)
        val inv = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val meta = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val prep = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        val defaultBean = DefaultBeanPreference(MemDefaultBeanStorage())

        val bean = Bean("bean-1", "Kenya AA")
        inv.addBatch("add-1", BeanBatch("batch-1", bean, 200_000L, null, LocalDate.of(2026, 12, 1)), clock.get())
        inv.addBatch("add-2", BeanBatch("batch-2", bean, 150_000L, null, LocalDate.of(2026, 12, 5)), clock.get())
        defaultBean.set("bean-1", "batch-1", 18_000L)

        // Claim batch-1 in active extraction -> softDelete MUST fail.
        prep.prepare("prep-active", "batch-1", "bean-1", "Kenya AA", 18_000L, inv)
        prep.claim("shot-live")
        assertTrue(BeanLifecycleOps.isBatchInActiveExtraction("batch-1", prep))
        assertTrue(
            runCatching {
                BeanLifecycleOps.softDeleteBatches(listOf("batch-1"), inv, meta, prep, defaultBean)
            }.isFailure,
        )

        // Switch to unstarted deferred prep on batch-1 -> softDelete succeeds, cancels prep, rolls default bean to batch-2.
        val prepIdle = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        prepIdle.prepare("prep-idle", "batch-1", "bean-1", "Kenya AA", 18_000L, inv)
        val eventsBefore = inv.events().size
        val undo = BeanLifecycleOps.softDeleteBatches(listOf("batch-1"), inv, meta, prepIdle, defaultBean) { clock.incrementAndGet() }

        assertTrue(meta.isDeleted("batch-1"))
        assertFalse(meta.isDeleted("batch-2"))
        assertNull(prepIdle.current())
        assertEquals("batch-2", defaultBean.current()?.preferredBatchId)
        assertEquals(eventsBefore, inv.events().size) // Soft delete never mutates inventory ledger!

        // DefaultBeanResolver also filters out deleted batches.
        val snapshots = DefaultBeanResolver.snapshotsFrom(inv, meta)
        assertEquals(listOf("batch-2"), snapshots.map { it.batchId })

        // Undo restores batch-1, default bean preferredBatchId, and deferred prep.
        assertTrue(BeanLifecycleOps.undoLifecycle(undo, "Undo delete", inv, meta, prepIdle, defaultBean))
        assertFalse(meta.isDeleted("batch-1"))
        assertEquals("batch-1", defaultBean.current()?.preferredBatchId)
        assertEquals("batch-1", prepIdle.current()?.batchId)
    }

    @Test
    fun shotCleanupRevertsBeansFirstDeletesRecordsAndUndoRestoresAllLosslessly() {
        val clock = AtomicLong(1_760_300_000_000L)
        val inv = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val prep = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val history = ShotHistory(MemHistoryStorage(), now = { clock.get() })
        val samples = ShotSamplesStore(tmp.newFolder("samples"))
        val defaultBean = DefaultBeanPreference(MemDefaultBeanStorage())

        val bean = Bean("bean-1", "Colombia Pink Bourbon")
        inv.addBatch("add-1", BeanBatch("batch-1", bean, 200_000L, null, LocalDate.of(2026, 12, 1)), clock.get())
        val shotId = history.begin("factory-v3-001", atMs = clock.get(), slot = 1)
        history.transition(io.openhoyi.session.ExtractionState.ENDED_OBSERVED, null, 3600, atMs = clock.get() + 28_000L)
        journal.observe(
            BrewJournal.Observation(shotId, "factory-v3-001", clock.get(), clock.get() + 28_000L, 28_000L, "ENDED", null, 3600, 28),
        )
        prep.prepare("prep-1", "batch-1", "bean-1", "Colombia Pink Bourbon", 18_000L, inv)
        prep.claim(shotId)
        val settled = prep.settlePending(journal, inv)
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED, settled.outcome)
        assertEquals(182_000L, inv.batches().single().balanceMg)
        samples.save(shotId, listOf(ShotPoint(0L, 20, 10, 5, 9300, 0, 0, true), ShotPoint(1000L, 90, 20, 20, 9300, 500, 100, true)))
        assertTrue(prep.canRevertShot(shotId, inv))

        // Cleanup refunds 18g first, then removes shot from history, journal, and samples.
        val undo = BeanLifecycleOps.cleanupShots(
            specs = listOf(BeanLifecycleOps.ShotCleanupSpec(shotId, revertBeans = true)),
            journal = journal,
            history = history,
            samples = samples,
            inventory = inv,
            preparation = prep,
            defaultBean = defaultBean,
            revertReason = "Rinse refund",
        )
        assertEquals(200_000L, inv.batches().single().balanceMg)
        assertNull(journal.find(shotId))
        assertFalse(history.contains(shotId))
        assertTrue(samples.load(shotId).isEmpty())

        // Undo restores journal + history + samples and deducts 18g via compensating ADJUST.
        assertTrue(
            BeanLifecycleOps.undoShotCleanup(
                undo = undo,
                undoReason = "Undo cleanup",
                journal = journal,
                history = history,
                samples = samples,
                inventory = inv,
                clock = { clock.incrementAndGet() },
            ),
        )
        assertEquals(182_000L, inv.batches().single().balanceMg)
        assertNotNull(journal.find(shotId))
        assertTrue(history.contains(shotId))
        assertEquals(2, samples.load(shotId).size)
    }

    // =========================================================================
    // 3. BeanShelfSyncOwner soft-delete handling & ledger cursor invariance
    // =========================================================================

    @Test
    fun beanShelfSyncSkipsUnlinkedDeletedAndMarksLinkedDeletedAsDoneWithoutMovingCursor() {
        val clock = AtomicLong(1_766_500_000_000L)
        val inv = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val meta = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val linkStore = BeanSyncLinkStore(MemTextStorage())
        val secretsStore = BeanSyncSecretsStore(MemTextStorage()) { "hoyi-srv-del" }

        inv.addBatch("add-linked", BeanBatch("batch-linked", Bean("bean-linked", "Linked Bean"), 200_000L, null, LocalDate.of(2026, 12, 1)), clock.get())
        inv.addBatch("add-unlinked", BeanBatch("batch-unlinked", Bean("bean-unlinked", "Trash Bean"), 100_000L, null, LocalDate.of(2026, 12, 1)), clock.get())
        // Soft-delete unlinked batch BEFORE initial sync.
        meta.setDeleted("batch-unlinked", deleted = true, deletedAtMs = clock.incrementAndGet(), updatedAtMs = clock.get())

        val backend = BeanShelfSyncBackend(
            serverAppId = SyncProtocol.APP_ID_OPENHOYI_MOCK,
            serverBuildType = "mock",
            serverVersionName = "0.2.0",
            deviceName = "UnitTest",
            inventoryProvider = { inv },
            metadataProvider = { meta },
            journalProvider = { journal },
            linkStoreProvider = { linkStore },
            secretsStoreProvider = { secretsStore },
            samplesProvider = { emptyList() },
            curveMetaProvider = { BeanShelfCurveMeta("9 bar", SyncProtocol.BREW_MODE_ESPRESSO, 93, "") },
            clock = { clock.get() },
        )
        val serverHost = SyncServerHost(backend) { clock.get() }
        val port = serverHost.start(0, true)
        try {
            val client = SyncClientEngine(TinyHttpClient()) { clock.get() }
            val pin = serverHost.rotatePin().pin
            val token = client.requestPairing(
                "127.0.0.1",
                port,
                SyncDtos.PairRequest().apply {
                    clientId = "bs-del-test"
                    clientAppId = SyncProtocol.APP_ID_BEANSHELF
                    clientVersionName = "5.64.27"
                    clientDeviceName = "Test"
                    this.pin = pin
                },
            ).authToken!!

            var eventSeq = 0L
            var brewSeq = 0L
            var lastSync = 0L
            val exportedRound1 = mutableListOf<SyncDtos.BeanSnapshotDto>()
            val mergedRound2 = mutableListOf<SyncDtos.BeanSnapshotDto>()

            fun delegate(
                outgoingBeans: List<SyncDtos.BeanSnapshotDto>,
                captureNew: MutableList<SyncDtos.BeanSnapshotDto>,
                captureMerged: MutableList<SyncDtos.BeanSnapshotDto>,
            ) =
                object : SyncClientEngine.SyncClientDelegate {
                    override fun getClientAppId() = SyncProtocol.APP_ID_BEANSHELF
                    override fun getClientVersionName() = "5.64.27"
                    override fun getClientDeviceName() = "Test"
                    override fun getLastServerEventSeq(serverId: String) = eventSeq
                    override fun getLastServerBrewSeq(serverId: String) = brewSeq
                    override fun getLastSyncMs(serverId: String) = lastSync
                    override fun collectUnlinkedCellarBeans(serverId: String) = emptyList<SyncDtos.UnlinkedCellarBean>()
                    override fun applyReconciledLinks(serverId: String, matchedLinks: List<SyncDtos.MatchedLink>) {}
                    override fun collectBeansToSync(serverId: String, sinceMs: Long) = outgoingBeans
                    override fun applyBeansFromServer(
                        serverId: String,
                        mergedBeans: List<SyncDtos.BeanSnapshotDto>,
                        newFromServer: List<SyncDtos.BeanSnapshotDto>,
                        report: SyncClientEngine.SyncReport,
                    ) {
                        captureNew += newFromServer
                        captureMerged += mergedBeans
                    }
                    override fun collectOutgoingLedgerEvents(serverId: String) = emptyList<SyncDtos.LedgerEventDto>()
                    override fun applyServerLedgerEvents(
                        serverId: String,
                        appliedClientEventIds: List<String>,
                        nonShotServerEvents: List<SyncDtos.LedgerEventDto>,
                        warnings: List<SyncDtos.SyncWarningDto>,
                    ) {}
                    override fun collectClientBrewNoteUpdates(serverId: String, sinceMs: Long) = emptyList<SyncDtos.BrewNoteUpdateDto>()
                    override fun applyBrewsFromServer(
                        serverId: String,
                        brews: List<SyncDtos.BrewRecordDto>,
                        revertedShots: List<SyncDtos.RevertedShotDto>,
                        serverNoteUpdates: List<SyncDtos.BrewNoteUpdateDto>,
                        ackedShotIdsOut: MutableList<String>,
                        ackedRevertShotIdsOut: MutableList<String>,
                        report: SyncClientEngine.SyncReport,
                    ) {}
                    override fun commitSyncCursors(serverId: String, eventSeqAck: Long, brewSeqAck: Long, syncedAtMs: Long) {
                        eventSeq = eventSeqAck
                        brewSeq = brewSeqAck
                        lastSync = syncedAtMs
                    }
                }

            // Round 1: only non-deleted batch-linked is exported; unlinked soft-deleted batch is skipped.
            val linkedId = SyncProtocol.openHoyiLinkId("batch-linked")
            client.runFullSync("127.0.0.1", port, "bs-del-test", token, delegate(emptyList(), exportedRound1, mutableListOf()))
            assertEquals(listOf(linkedId), exportedRound1.map { it.linkId })
            val eventsCountBeforeSoftDelete = inv.events().size

            // Soft-delete the ALREADY-LINKED batch -> inventory.events() length stays unchanged (cursor intact)!
            meta.setDeleted("batch-linked", deleted = true, deletedAtMs = clock.addAndGet(5_000L), updatedAtMs = clock.get())
            assertEquals(eventsCountBeforeSoftDelete, inv.events().size)

            // Round 2: client pushes its older STOCK snapshot; server merges and returns DONE + archived + 0g without moving event cursor.
            val clientOlderSnap = SyncDtos.BeanSnapshotDto().apply {
                linkId = linkedId
                externalBeanId = "bs-linked-1"
                name = "Linked Bean"
                initialMg = 200_000L
                balanceMg = 200_000L
                storageStatus = SyncProtocol.STATUS_STOCK
                archived = false
            }
            client.runFullSync("127.0.0.1", port, "bs-del-test", token, delegate(listOf(clientOlderSnap), mutableListOf(), mergedRound2))
            val linkedSnap = mergedRound2.firstOrNull { it.linkId == linkedId }
            assertNotNull(linkedSnap)
            assertEquals(BeanMetadataStore.STATUS_DONE, linkedSnap!!.storageStatus)
            assertTrue(linkedSnap.archived)
            assertEquals(0L, linkedSnap.balanceMg)
            assertEquals(eventsCountBeforeSoftDelete, inv.events().size)
        } finally {
            serverHost.stop()
        }
    }

    // =========================================================================
    // 4. AiReadOnlyQuery: deleted filter, defaultBean, beanLedger, history range/limit
    // =========================================================================

    @Test
    fun readOnlyQueriesFilterDeletedExposeDefaultBeanLedgerAndHistoryRange() {
        val inv = BeanInventory(MemBinStorage())
        val meta = BeanMetadataStore(MemTextStorage())
        inv.addBatch("a1", BeanBatch("b1", Bean("bean-1", "Active Bean"), 200_000L, null, LocalDate.of(2026, 12, 1)), 1_000L)
        inv.adjust("a2", "b1", -20_000L, "Scale check", 2_000L)
        inv.addBatch("a3", BeanBatch("b2", Bean("bean-2", "Deleted Bean"), 150_000L, null, LocalDate.of(2026, 12, 1)), 1_500L)
        meta.setDeleted("b2", deleted = true, deletedAtMs = 3_000L, updatedAtMs = 3_000L)

        val defaultCfg = DefaultBeanPreference.Config("bean-1", "b1", 18_000L)
        val beansJson = AiReadOnlyQuery.beans(
            batches = inv.batches(),
            flavors = meta.all(),
            preparation = null,
            query = "",
            includeEmpty = false,
            offset = 0,
            limit = 10,
            batchMetadata = meta.allBatches(),
            defaultBean = defaultCfg,
        )
        val items = beansJson.getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals("b1", items.getJSONObject(0).getString("batchId"))
        assertTrue(items.getJSONObject(0).getBoolean("isDefaultBean"))
        assertEquals("bean-1", beansJson.getJSONObject("defaultBean").getString("beanId"))

        // Deleted batchDetail and beanLedger are not_found.
        assertEquals("not_found", AiReadOnlyQuery.beanDetail("b2", inv.batches(), meta.all(), meta.allBatches(), defaultBean = defaultCfg).getString("status"))
        assertEquals("not_found", AiReadOnlyQuery.beanLedger(inv.batches(), inv.events(), meta.all(), meta.allBatches(), batchId = "b2").getString("status"))

        // Active batch ledger returns newest first.
        val ledger = AiReadOnlyQuery.beanLedger(inv.batches(), inv.events(), meta.all(), meta.allBatches(), batchId = "b1")
        assertEquals("available", ledger.getString("status"))
        assertEquals(2, ledger.getJSONArray("items").length())
        assertEquals("ADJUST", ledger.getJSONArray("items").getJSONObject(0).getString("kind"))

        // History supports sinceMs + untilMs + limit up to 50.
        val rows = (1..35).map { i ->
            BrewJournal.Entry(
                BrewJournal.Observation("shot-$i", "factory-v3-001", i * 1_000L, i * 1_000L + 500L, 500L, "ENDED", null, 3600, 28),
                BrewJournal.Notes(),
            )
        }
        val ranged = AiReadOnlyQuery.historyEntries(
            rows = rows,
            curveId = null,
            beanId = null,
            beanQuery = null,
            offset = 0,
            limit = 50,
            sinceMs = 10_000L,
            untilMs = 30_000L,
        )
        assertEquals(21, ranged.getInt("total"))
        assertEquals(21, ranged.getJSONArray("items").length())
    }

    // =========================================================================
    // 5. AiActionProposalCoordinator: 5 anti-hallucination guardrails, same-turn
    //    multi-card coexistence (delete + create), explicit null clear, new tools
    // =========================================================================

    @Test
    fun antiHallucinationGuardrailsAndSameTurnDeletePlusCreateCoexistAndRoundTrip() {
        val inv = BeanInventory(MemBinStorage())
        val meta = BeanMetadataStore(MemTextStorage())
        inv.addBatch("a1", BeanBatch("batch-old", Bean("bean-old", "Old Bean"), 80_000L, null, LocalDate.of(2026, 11, 1)), 1_000L)
        inv.addBatch("a2", BeanBatch("batch-live", Bean("bean-live", "Live Bean"), 200_000L, null, LocalDate.of(2026, 12, 1)), 1_000L)

        val customCurve = sampleCustomCurve(name = "Old Name", category = "中烘")
        val userSeq = sampleUserSequence(name = "User Seq")

        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> inv.batches().firstOrNull { it.batch.bean.id == id }?.batch?.bean },
            findBatch = { id -> inv.batches().firstOrNull { it.batch.id == id }?.batch },
            findBatchBalance = { id -> inv.batches().firstOrNull { it.batch.id == id } },
            beanMetadata = { id -> meta.metadataOf(id) },
            batchMetadata = { id -> meta.batchMetadataOf(id) },
            isBatchInActiveExtraction = { id -> id == "batch-live" },
            findCustomCurve = { id -> customCurve.takeIf { it.id == id } },
            findUserSequence = { id -> userSeq.takeIf { it.id == id } },
            affectedPresetSlotsForCurve = { id -> if (id == customCurve.id) listOf(1, 3) else emptyList() },
            currentPresetSlotCurveId = { slot -> if (slot == 1) customCurve.id else PresetSlots.EMPTY },
            resolveBindableCurve = { id ->
                when (id) {
                    customCurve.id -> customCurve.name
                    userSeq.id -> userSeq.name
                    "factory-v3-001" -> "Factory 001"
                    else -> null
                }
            },
            enforceSeenAllowlist = true,
        )

        // Guardrail 1: Unseen ID rejected before reading.
        val delOld = JSONObject().put("operation", "delete").put("batchIds", JSONArray().put("batch-old")).toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBeanLifecycle(delOld, epoch))
        assertTrue(coordinator.lastErrorMessage().orEmpty().contains("not read in this turn"))

        // Guardrail 2: Wildcard deleteAll key rejected even after reading.
        coordinator.recordSeenBatchIds(listOf("batch-old", "batch-live"))
        coordinator.recordSeenCurveIds(listOf(customCurve.id, "factory-v3-001"))
        coordinator.recordSeenSequenceIds(listOf(userSeq.id, "seq-preset-46"))
        val wildcard = JSONObject().put("operation", "delete").put("deleteAll", true).toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBeanLifecycle(wildcard, epoch))

        // Guardrail 3: Active extraction batch rejected for delete/mark_done.
        val delLive = JSONObject().put("operation", "delete").put("batchIds", JSONArray().put("batch-live")).toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBeanLifecycle(delLive, epoch))
        assertTrue(coordinator.lastErrorMessage().orEmpty().contains("active extraction"))

        // Guardrail 4: Built-in factory curve & preset sequence rejected for meta/delete.
        val factoryMeta = JSONObject().put("curveId", "factory-v3-001").put("name", "Hacked").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeCurveMeta(factoryMeta, epoch))
        val factoryDel = JSONObject().put("id", "factory-v3-001").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeCurveDelete(factoryDel, epoch))
        val presetDel = JSONObject().put("id", "seq-preset-46").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeCurveDelete(presetDel, epoch))

        // Same-turn coexistence: delete old bean + create new bean + curve meta + delete curve + preset slot!
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBeanLifecycle(delOld, epoch))
        val createNew = JSONObject()
            .put("operation", "create_bean_batch")
            .put("beanName", "Panama Esmeralda")
            .put("initialGrams", 200)
            .put("lastGrind", "C40 18")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(createNew, epoch))
        val metaEdit = JSONObject().put("curveId", customCurve.id).put("name", "Renamed Espresso").put("category", "浅烘").toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeCurveMeta(metaEdit, epoch))
        val curveDel = JSONObject().put("id", customCurve.id).toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeCurveDelete(curveDel, epoch))
        val slotBind = JSONObject().put("slot", "B").put("curveId", "factory-v3-001").toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposePresetSlot(slotBind, epoch))

        val cards = coordinator.snapshot(epoch)
        assertEquals(5, cards.size)
        assertEquals(AiActionCard.Kind.BEAN_DELETE, cards[0].kind)
        assertEquals(AiActionCard.Kind.BEAN_CREATE, cards[1].kind)
        assertEquals("C40 18", cards[1].beanProposal()!!.lastGrind)
        assertEquals(AiActionCard.Kind.CURVE_META, cards[2].kind)
        assertEquals(AiActionCard.Kind.CURVE_DELETE, cards[3].kind)
        assertEquals(listOf(1, 3), cards[3].curveDeleteProposal()!!.affectedSlots)
        assertEquals(AiActionCard.Kind.PRESET_SLOT, cards[4].kind)
        assertEquals(2, cards[4].presetSlotProposal()!!.slot)

        // Session codec persists & restores multiple same-domain cards cleanly, and rejects tampered fingerprints.
        val lines = listOf(AiChatLine(true, "Delete old and add new"), AiChatLine(false, "Cards ready", actionCards = cards))
        val protocol = AiProtocolHistory.checked(
            listOf(
                buildJsonObject { put("role", "user"); put("content", "Delete old and add new") },
                buildJsonObject { put("role", "assistant"); put("content", "Cards ready") },
            ),
        )
        val encoded = AiSessionCodec.encode(AiSession(UUID.randomUUID().toString(), lines, protocol, "", AiUsageSnapshot()))
        val decoded = AiSessionCodec.decode(encoded)
        assertEquals(cards, decoded.lines[1].actionCards)
        assertTrue(runCatching { AiActionCard.decode(cards[0].encode().put("fingerprint", "f".repeat(64))) }.isFailure)
    }

    @Test
    fun explicitNullClearsOptionalFieldsInBeanEditAndBrewReviewAndGrindMax160Enforced() {
        val inv = BeanInventory(MemBinStorage())
        val meta = BeanMetadataStore(MemTextStorage())
        inv.addBatch("a1", BeanBatch("batch-1", Bean("bean-1", "Geisha"), 200_000L, null, LocalDate.of(2026, 12, 1)), 1_000L)
        meta.editBeanProfile("bean-1", 1_000L) {
            it.copy(roaster = "Ona", lastGrind = "EK 2.5", agtron = 65, defaultDoseMg = 18_000L)
        }
        meta.setRemark("batch-1", "Keep frozen", 1_000L)

        val shot = BrewJournal.Entry(
            BrewJournal.Observation("shot-1", "factory-v3-001", 1_000L, 30_000L, 29_000L, "ENDED", null, 3600, 29),
            BrewJournal.Notes("bean-1", "Geisha", 18_000L, "EK 2.5", "Bright", "Jasmine", "Finer"),
        )
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> inv.batches().firstOrNull { it.batch.bean.id == id }?.batch?.bean },
            findBatch = { id -> inv.batches().firstOrNull { it.batch.id == id }?.batch },
            beanMetadata = { id -> meta.metadataOf(id) },
            batchMetadata = { id -> meta.batchMetadataOf(id) },
            findShot = { id -> shot.takeIf { it.observation.id == id } },
        )

        // Bean edit: explicit null clears roaster, lastGrind, agtron, remark; omitted defaultDoseGrams stays 18g.
        val editJson = JSONObject()
            .put("operation", "edit_bean_batch")
            .put("batchId", "batch-1")
            .put("roaster", JSONObject.NULL)
            .put("lastGrind", JSONObject.NULL)
            .put("agtron", JSONObject.NULL)
            .put("remark", JSONObject.NULL)
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(editJson, epoch))
        val bp = requireNotNull(coordinator.snapshot(epoch).last().beanProposal())
        assertNull(bp.roaster)
        assertNull(bp.lastGrind)
        assertNull(bp.agtron)
        assertNull(bp.remark)
        assertEquals(18_000L, bp.defaultDoseMg)

        // Brew review: grind > 160 chars rejected; explicit null clears taste & grind while keeping nextAdjustment.
        val longGrind = JSONObject().put("shotId", "shot-1").put("grind", "x".repeat(161)).toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeReview(longGrind, epoch))

        val clearReview = JSONObject()
            .put("shotId", "shot-1")
            .put("grind", JSONObject.NULL)
            .put("taste", JSONObject.NULL)
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeReview(clearReview, epoch))
        val rp = requireNotNull(coordinator.snapshot(epoch).last().reviewProposal())
        assertEquals("", rp.after.grind)
        assertEquals("", rp.after.taste)
        assertEquals("Finer", rp.after.nextAdjustment)
    }

    @Test
    fun aiChatSessionSurfacesSanitizedValidationErrorToModel() = runBlocking {
        val data = object : AiReadOnlyData {
            override fun currentStatus() = "{}"
            override fun curves(query: String, offset: Int, limit: Int) = "{}"
            override fun history(curveId: String?, offset: Int, limit: Int) = "{}"
        }
        val toolTemplate = """{"id":"fake","system_fingerprint":"fake","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"propose_bean_stock_adjust","arguments":ARGS}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
        val args = buildJsonObject { put("proposal_json", "{}") }
        val callResp = toolTemplate.replace("ARGS", JsonPrimitive(args.toString()).toString())
        val answerResp = """{"id":"fake","system_fingerprint":"fake","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[{"index":0,"message":{"role":"assistant","content":"Need to read bean_inventory first."},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""

        val calls = CopyOnWriteArrayList<FakeAiConnection>()
        val budget = AiRequestBudget()
        val transport = AiSafeTransport({ "fake-key" }, { true }, budget, {
            FakeAiConnection(answer = if (calls.isEmpty()) callResp else answerResp).also(calls::add)
        })
        val reply = AiChatSession(
            data = data,
            transport = transport,
            budget = budget,
            statusDispatcher = Dispatchers.Unconfined,
            proposeBeanStockAdjust = { AiCurveProposalStatus.INVALID_ARGUMENTS },
            lastActionProposalError = { "Batch 'b-1' was not read in this turn." },
        ).reply(emptyList(), "Set stock to 100g")

        assertEquals("Need to read bean_inventory first.", reply)
        val secondReq = calls.last().sent.toString("UTF-8")
        assertTrue(secondReq.contains("invalid_arguments"))
        assertTrue(secondReq.contains("was not read in this turn"))
    }

    // =========================================================================
    // 6. External MCP alignment: list_beans defaultBean/deleted filter,
    //    set_default_bean, delete_bean_batch under write:beans scope
    // =========================================================================

    @Test
    fun mcpRegistrySupportsSetDefaultBeanDeleteBeanBatchAndFiltersDeletedInListBeans() {
        val clock = AtomicLong(1_766_600_000_000L)
        val inv = BeanInventory(MemBinStorage(), clock = { clock.get() })
        val meta = BeanMetadataStore(MemTextStorage(), clock = { clock.get() })
        val prep = BeanPreparation(MemTextStorage(), clock = { clock.get() })
        val defaultBean = DefaultBeanPreference(MemDefaultBeanStorage())
        val journal = BrewJournal(MemTextStorage(), clock = { clock.get() })
        val curves = CustomCurveStore(MemTextStorage())
        val seqs = CurveSequenceStore(MemTextStorage())

        inv.addBatch("a1", BeanBatch("batch-1", Bean("bean-1", "Sidamo"), 250_000L, null, LocalDate.of(2026, 12, 1)), clock.get())
        inv.addBatch("a2", BeanBatch("batch-2", Bean("bean-2", "Tarrazu"), 200_000L, null, LocalDate.of(2026, 12, 2)), clock.get())

        val readOnly = object : AiReadOnlyData {
            override fun currentStatus() = "{}"
            override fun curves(query: String, offset: Int, limit: Int) = "{}"
            override fun history(curveId: String?, offset: Int, limit: Int) = "{}"
            override fun beans(query: String, includeEmpty: Boolean, offset: Int, limit: Int): String =
                AiReadOnlyQuery.beans(inv.batches(), meta.all(), null, query, includeEmpty, offset, limit, meta.allBatches(), defaultBean = defaultBean.current()).toString()
            override fun beanDetail(batchId: String): String =
                AiReadOnlyQuery.beanDetail(batchId, inv.batches(), meta.all(), meta.allBatches(), defaultBean = defaultBean.current()).toString()
        }
        val registry = OpenHoyiToolRegistry(
            readOnlyDataProvider = { readOnly },
            journalProvider = { journal },
            inventoryProvider = { inv },
            beanMetadataProvider = { meta },
            beanPreparationProvider = { prep },
            defaultBeanProvider = { defaultBean },
            customCurvesProvider = { curves },
            curveSequencesProvider = { seqs },
            factoryCurveFinder = { null },
            presetSequenceFinder = { null },
            shotReviewReader = { null },
            eventLog = OpenEventLog(),
            proposalInbox = OpenMcpProposalInbox(MemTextStorage()),
            auditLog = OpenMcpAuditLog(MemTextStorage()),
            onBusinessEvent = { _, _, _, _ -> },
            clock = { clock.get() },
        )

        val setDefaultTool = registry.allTools().first { it.name == "set_default_bean" }
        val deleteTool = registry.allTools().first { it.name == "delete_bean_batch" }
        val listTool = registry.allTools().first { it.name == "list_beans" }
        assertEquals(OpenMcpScope.WRITE_BEANS, setDefaultTool.requiredScope)
        assertEquals(OpenMcpScope.WRITE_BEANS, deleteTool.requiredScope)

        val ctx = McpCallContext("cli-1", "Test MCP", setOf(OpenMcpScope.READ, OpenMcpScope.WRITE_BEANS))

        // Set default bean via MCP.
        val setRes = setDefaultTool.execute(JSONObject().put("beanId", "bean-1").put("batchId", "batch-1").put("doseGrams", 18.5), ctx)
        assertFalse(setRes.isError)
        assertEquals("bean-1", defaultBean.current()?.beanId)
        assertEquals(18_500L, meta.defaultDoseMgOf("bean-1"))

        // list_beans exposes isDefaultBean + top-level defaultBean.
        val listBefore = JSONObject(listTool.execute(JSONObject(), ctx).contentText)
        assertEquals("bean-1", listBefore.getJSONObject("defaultBean").getString("beanId"))
        assertEquals(2, listBefore.getJSONArray("items").length())

        // Soft-delete bean-1 batch-1 -> clears default bean and removes from list_beans.
        val delRes = deleteTool.execute(JSONObject().put("batchIds", JSONArray().put("batch-1")), ctx)
        assertFalse(delRes.isError)
        val delJson = JSONObject(delRes.contentText)
        assertEquals(1, delJson.getInt("deletedCount"))
        assertTrue(delJson.getBoolean("defaultBeanUpdated"))
        assertNull(defaultBean.current())
        assertTrue(meta.isDeleted("batch-1"))

        val listAfter = JSONObject(listTool.execute(JSONObject().put("includeEmpty", true), ctx).contentText)
        assertEquals(1, listAfter.getJSONArray("items").length())
        assertEquals("batch-2", listAfter.getJSONArray("items").getJSONObject(0).getString("batchId"))

        // Active extraction blocks delete_bean_batch.
        prep.prepare("prep-live", "batch-2", "bean-2", "Tarrazu", 18_000L, inv)
        prep.claim("shot-active")
        assertTrue(runCatching { deleteTool.execute(JSONObject().put("batchId", "batch-2"), ctx) }.isFailure)
    }
}
