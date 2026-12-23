package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.mcp.McpCallContext
import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.mcp.OpenMcpScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class OpenHoyiToolRegistryTest {

    private class MemoryStringStorage : OpenMcpClientStore.Storage, OpenMcpProposalInbox.Storage, OpenMcpAuditLog.Storage,
        BrewJournal.Storage, BeanMetadataStore.Storage, BeanPreparation.Storage, CustomCurveStore.Storage, CurveSequenceStore.Storage {
        var value: String? = null
        override fun read(): String? = value
        override fun write(value: String) { this.value = value }
    }

    private class MemoryBytesStorage : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private fun newFixture(): Fixture {
        val journal = BrewJournal(MemoryStringStorage())
        journal.observe(
            BrewJournal.Observation(
                id = "shot-001",
                curveId = "factory-v3-001",
                startedAtMs = 1_700_000_000_000L,
                endedAtMs = 1_700_000_028_000L,
                elapsedMs = 28_000L,
                status = "ENDED",
                reason = null,
                weightHundredthsGram = 3600,
                observedMachineElapsedSeconds = 28,
                timingEvidenceVersion = 1,
            ),
        )
        val inventory = BeanInventory(MemoryBytesStorage())
        val bean = Bean("bean-1", "Yirgacheffe")
        inventory.addBatch(
            "add-1",
            BeanBatch("batch-1", bean, 250_000L, roastedOn = LocalDate.of(2026, 12, 1)),
            1_700_000_000_000L,
        )
        val beanMeta = BeanMetadataStore(MemoryStringStorage())
        val beanPrep = BeanPreparation(MemoryStringStorage())
        val curveStore = CustomCurveStore(MemoryStringStorage())
        val seqStore = CurveSequenceStore(MemoryStringStorage())
        val eventLog = OpenEventLog()
        val inbox = OpenMcpProposalInbox(MemoryStringStorage())
        val audit = OpenMcpAuditLog(MemoryStringStorage())

        val fakeReadOnly = object : AiReadOnlyData {
            override fun currentStatus() = """{"status":"available","machine":{"connectionState":"READY"}}"""
            override fun curves(query: String, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
            override fun history(curveId: String?, offset: Int, limit: Int) =
                historyFiltered(curveId, null, null, offset, limit, null, null)
            override fun historyFiltered(
                curveId: String?,
                beanId: String?,
                beanQuery: String?,
                offset: Int,
                limit: Int,
                sinceMs: Long?,
                updatedSinceMs: Long?,
            ): String = AiReadOnlyQuery.historyEntries(
                rows = journal.entries(),
                curveId = curveId,
                beanId = beanId,
                beanQuery = beanQuery,
                offset = offset,
                limit = limit,
                sinceMs = sinceMs,
                updatedSinceMs = updatedSinceMs,
            ).toString()
            override fun samples(shotId: String, offset: Int, limit: Int) = """{"status":"available","shotId":"$shotId"}"""
            override fun beans(query: String, includeEmpty: Boolean, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
            override fun beanDetail(batchId: String) = """{"status":"available","batchId":"$batchId"}"""
            override fun sequences(query: String, mode: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
            override fun sequenceDocument(id: String) = """{"status":"available","id":"$id"}"""
            override fun machineContext() = """{"status":"available"}"""
        }

        val registry = OpenHoyiToolRegistry(
            readOnlyDataProvider = { fakeReadOnly },
            journalProvider = { journal },
            inventoryProvider = { inventory },
            beanMetadataProvider = { beanMeta },
            beanPreparationProvider = { beanPrep },
            customCurvesProvider = { curveStore },
            curveSequencesProvider = { seqStore },
            factoryCurveFinder = { null },
            presetSequenceFinder = { null },
            shotReviewReader = { id -> if (id == "shot-001") ShotReviewResult(ShotReviewStatus.READY, "Line1\nLine2\nLine3") else null },
            eventLog = eventLog,
            proposalInbox = inbox,
            auditLog = audit,
            onBusinessEvent = { type, shotId, proposalId, summary ->
                eventLog.append(type, shotId, proposalId, summary)
            },
        )
        return Fixture(registry, journal, inventory, beanMeta, beanPrep, curveStore, seqStore, eventLog, inbox, audit)
    }

    private data class Fixture(
        val registry: OpenHoyiToolRegistry,
        val journal: BrewJournal,
        val inventory: BeanInventory,
        val beanMeta: BeanMetadataStore,
        val beanPrep: BeanPreparation,
        val curveStore: CustomCurveStore,
        val seqStore: CurveSequenceStore,
        val eventLog: OpenEventLog,
        val inbox: OpenMcpProposalInbox,
        val audit: OpenMcpAuditLog,
    ) {
        val fullCtx = McpCallContext("muse-1", "Muse", OpenMcpScope.entries.toSet())
        fun call(name: String, args: JSONObject = JSONObject()) =
            registry.allTools().first { it.name == name }.execute(args, fullCtx)
    }

    @Test
    fun readToolsAndHistoryTimeFiltersWork() {
        val f = newFixture()
        val all = JSONObject(f.call("list_extraction_history").contentText)
        assertEquals(1, all.getInt("total"))

        val futureOnly = JSONObject(
            f.call("list_extraction_history", JSONObject().put("sinceMs", 1_800_000_000_000L)).contentText,
        )
        assertEquals(0, futureOnly.getInt("total"))

        val review = JSONObject(f.call("get_shot_ai_review", JSONObject().put("shotId", "shot-001")).contentText)
        assertEquals("ready", review.getString("status"))
        assertTrue(review.getString("text").contains("Line1"))

        val ledger = JSONObject(f.call("list_bean_ledger", JSONObject().put("batchId", "batch-1")).contentText)
        assertEquals(1, ledger.getInt("total"))
        assertEquals("ADD", ledger.getJSONArray("items").getJSONObject(0).getString("kind"))
    }

    @Test
    fun directBrewReviewWriteUpdatesJournalEmitsEventAndWritesAudit() {
        val f = newFixture()
        val res = f.call(
            "update_brew_review",
            JSONObject()
                .put("shotId", "shot-001")
                .put("rating", 5)
                .put("grind", "2.4")
                .put("taste", "Sweet jasmine and peach"),
        )
        assertFalse(res.isError)
        val updated = f.journal.find("shot-001")!!
        assertEquals(5, updated.notes.rating)
        assertEquals("2.4", updated.notes.grind)
        assertNotNull(updated.notes.notesUpdatedAtMs)
        assertEquals(1, f.eventLog.since(0).size)
        assertEquals(OpenMcpProtocol.EVENT_SHOT_UPDATED, f.eventLog.since(0).first().type)
        assertEquals(1, f.audit.recent().size)
        assertEquals("update_brew_review", f.audit.recent().first().toolName)
    }

    @Test
    fun beanDirectWritesCoverCreateEditStockAdjustAndPreparedDose() {
        val f = newFixture()
        // 1. Create new bean batch
        val created = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "create_bean_batch")
                    .put("beanName", "Geisha Natural")
                    .put("initialGrams", 200.0)
                    .put("roaster", "Demo Roaster")
                    .put("brewStyle", "HAND"),
            ).contentText,
        )
        val batchId = created.getString("batchId")
        assertEquals(200.0, created.getDouble("balanceGrams"), 0.01)

        // 2. Consume 18g with idempotency key
        val consumeArgs = JSONObject()
            .put("batchId", batchId)
            .put("mode", "consume")
            .put("amountGrams", 18.0)
            .put("clientRequestId", "req-001")
        val c1 = JSONObject(f.call("adjust_bean_stock", consumeArgs).contentText)
        val c2 = JSONObject(f.call("adjust_bean_stock", consumeArgs).contentText)
        assertEquals(182.0, c1.getDouble("balanceGrams"), 0.01)
        assertEquals(182.0, c2.getDouble("balanceGrams"), 0.01) // Idempotent!

        // 3. Adjust +8g
        val adj = JSONObject(
            f.call(
                "adjust_bean_stock",
                JSONObject()
                    .put("batchId", batchId)
                    .put("mode", "adjust")
                    .put("deltaGrams", 8.0)
                    .put("reason", "Scale calibration"),
            ).contentText,
        )
        assertEquals(190.0, adj.getDouble("balanceGrams"), 0.01)

        // 4. Reject negative balance
        val overdraw = runCatching {
            f.call(
                "adjust_bean_stock",
                JSONObject().put("batchId", batchId).put("mode", "consume").put("amountGrams", 500.0),
            )
        }
        assertTrue(overdraw.isFailure)

        // 5. Set & clear prepared dose
        val prep = JSONObject(
            f.call("set_prepared_dose", JSONObject().put("batchId", batchId).put("doseGrams", 18.5)).contentText,
        )
        assertEquals("prepared", prep.getString("status"))
        assertEquals(18_500L, f.beanPrep.current()?.amountMg)

        val cleared = JSONObject(f.call("set_prepared_dose", JSONObject().put("clear", true)).contentText)
        assertEquals("cleared", cleared.getString("status"))
        assertNull(f.beanPrep.current())
    }

    @Test
    fun curveProposeQueuesWithoutSavingAndDirectSaveEnforcesSafety() {
        val f = newFixture()
        val validCurveArgs = JSONObject()
            .put("operation", "create")
            .put(
                "curve",
                JSONObject()
                    .put("schema", 1)
                    .put("kind", "openhoyi.local-curve")
                    .put("name", "Muse Gentle 9Bar")
                    .put("temperatureC", 93)
                    .put("targetHundredthsGram", 3600)
                    .put("controlMode", "pressure")
                    .put(
                        "stages",
                        JSONArray()
                            .put(JSONObject().put("target", 30).put("waterTenthsMl", 100))
                            .put(JSONObject().put("target", 90).put("waterTenthsMl", 400)),
                    ),
            )

        // Proposal queues without writing to CustomCurveStore
        val prop = JSONObject(f.call("propose_custom_curve", validCurveArgs).contentText)
        assertEquals("queued_for_review", prop.getString("status"))
        assertFalse(prop.getBoolean("saved"))
        assertEquals(0, f.curveStore.list().size)
        val proposalId = prop.getString("proposalId")

        val status = JSONObject(f.call("get_proposal_status", JSONObject().put("proposalId", proposalId)).contentText)
        assertEquals("pending", status.getString("status"))

        // Direct save writes draft-* curve
        val saved = JSONObject(f.call("save_custom_curve", validCurveArgs).contentText)
        assertEquals("saved", saved.getString("status"))
        val savedId = saved.getString("curveId")
        assertTrue(savedId.startsWith("draft-"))
        assertNotNull(f.curveStore.find(savedId))

        // Unsafe temperature (120C) is rejected
        val unsafeArgs = JSONObject(validCurveArgs.toString()).apply {
            getJSONObject("curve").put("temperatureC", 120)
        }
        assertTrue(runCatching { f.call("save_custom_curve", unsafeArgs) }.isFailure)
    }

    @Test
    fun clientStoreHashesTokensAndEnforcesScopeUpdateAndRevocation() {
        val storage = MemoryStringStorage()
        val store = OpenMcpClientStore(storage)
        val (rec, rawToken) = store.createManualClient("Muse", setOf(OpenMcpScope.READ))
        assertFalse(storage.value!!.contains(rawToken))
        assertEquals(rec.clientId, store.authenticate(rawToken)?.clientId)
        assertEquals(setOf(OpenMcpScope.READ), store.authenticate(rawToken)?.scopes)

        store.updateScopes(rec.clientId, setOf(OpenMcpScope.READ, OpenMcpScope.PROPOSE))
        assertTrue(OpenMcpScope.PROPOSE in store.authenticate(rawToken)!!.scopes)

        assertTrue(store.revokeClient(rec.clientId))
        assertNull(store.authenticate(rawToken))
    }
}
