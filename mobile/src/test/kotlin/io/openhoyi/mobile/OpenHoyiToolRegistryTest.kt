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
                historyFiltered(curveId, null, null, offset, limit, null, null, null)
            override fun historyFiltered(
                curveId: String?,
                beanId: String?,
                beanQuery: String?,
                offset: Int,
                limit: Int,
                sinceMs: Long?,
                updatedSinceMs: Long?,
                untilMs: Long?,
            ): String = AiReadOnlyQuery.historyEntries(
                rows = journal.entries(),
                curveId = curveId,
                beanId = beanId,
                beanQuery = beanQuery,
                offset = offset,
                limit = limit,
                sinceMs = sinceMs,
                untilMs = untilMs,
                updatedSinceMs = updatedSinceMs,
            ).toString()
            override fun samples(shotId: String, offset: Int, limit: Int) = """{"status":"available","shotId":"$shotId"}"""
            override fun beans(query: String, includeEmpty: Boolean, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
            override fun beanDetail(batchId: String) = """{"status":"available","batchId":"$batchId"}"""
            override fun sequences(query: String, mode: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
            override fun sequenceDocument(id: String) = """{"status":"available","id":"$id"}"""
            override fun machineContext() = """{"status":"available"}"""
        }

        val factoryCurves = listOf(
            FactoryCurve(
                id = "factory-v3-002",
                category = "light",
                name = "SOE浅烘",
                tips = "",
                iconPath = "",
                flowMl = 75,
                weightTenthsGram = 0,
                weightCompensationTenthsGram = 0,
                preinfusionSeconds = 5,
                temperatureC = 93,
                pressureLogic = false,
                variableFlowLogic = false,
                segmentCount = 3,
                targets = listOf(30, 90, 60),
                segmentFlowMl = listOf(15, 45, 15),
                firstDurationSeconds = 5,
            ),
            FactoryCurve(
                id = "factory-v3-035",
                category = "light",
                name = "浅烘花香SOE",
                tips = "",
                iconPath = "",
                flowMl = 75,
                weightTenthsGram = 0,
                weightCompensationTenthsGram = 0,
                preinfusionSeconds = 5,
                temperatureC = 93,
                pressureLogic = false,
                variableFlowLogic = false,
                segmentCount = 3,
                targets = listOf(20, 90, 60),
                segmentFlowMl = listOf(16, 44, 15),
                firstDurationSeconds = 6,
            ),
        ).associate { curve ->
            curve.id to CurveLibraryItem(
                id = curve.id,
                name = curve.name,
                category = "浅烘",
                details = "",
                controlProfile = null,
                factoryCurve = curve,
            )
        }
        val presetSeq = CurveSequenceDocument(
            id = "seq-preset-light-five-pour",
            name = "浅烘五段手冲",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceDocument.AutoPourConfig(),
        )

        val registry = OpenHoyiToolRegistry(
            readOnlyDataProvider = { fakeReadOnly },
            journalProvider = { journal },
            inventoryProvider = { inventory },
            beanMetadataProvider = { beanMeta },
            beanPreparationProvider = { beanPrep },
            customCurvesProvider = { curveStore },
            curveSequencesProvider = { seqStore },
            factoryCurveFinder = { id -> factoryCurves[id] },
            presetSequenceFinder = { id -> presetSeq.takeIf { it.id == id } },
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

    @Test
    fun beanProposalAndUpsertSchemasDeclareRestPeakDaysAndAllSupportedV3Fields() {
        val f = newFixture()
        val expectedKeys = setOf(
            "operation", "beanId", "batchId", "beanName", "initialGrams", "flavorNotes",
            "purchasedOn", "roastedOn", "openedOn",
            "roaster", "country", "region", "farm", "process", "variety", "altitude",
            "roastLevel", "agtron", "restDays", "peakDays", "brewStyle", "defaultCurveId",
            "defaultDoseGrams", "lastGrind", "rating", "brewNotes", "lotCode", "priceYuan", "priceCents",
            "currency", "storageStatus", "remark",
        )

        for (toolName in listOf("propose_bean_entry", "upsert_bean_batch")) {
            val tool = f.registry.allTools().first { it.name == toolName }
            val schema = tool.inputSchema
            assertEquals("object", schema.getString("type"))
            assertTrue("$toolName should keep additionalProperties=true", schema.getBoolean("additionalProperties"))
            val required = schema.getJSONArray("required")
            assertEquals(1, required.length())
            assertEquals("operation", required.getString(0))

            val props = schema.getJSONObject("properties")
            val actualKeys = props.keys().asSequence().toSet()
            assertEquals("$toolName schema properties mismatch", expectedKeys, actualKeys)

            // Verify restDays & peakDays types, bounds, and descriptions
            val restDays = props.getJSONObject("restDays")
            assertEquals("integer", restDays.getString("type"))
            assertEquals(0L, restDays.getLong("minimum"))
            assertEquals(BeanMetadataStore.MAX_REST_DAYS.toLong(), restDays.getLong("maximum"))
            assertTrue(restDays.getString("description").isNotBlank())

            val peakDays = props.getJSONObject("peakDays")
            assertEquals("integer", peakDays.getString("type"))
            assertEquals(0L, peakDays.getLong("minimum"))
            assertEquals(BeanMetadataStore.MAX_PEAK_DAYS.toLong(), peakDays.getLong("maximum"))
            assertTrue(peakDays.getString("description").isNotBlank())

            // Verify other aligned v3 fields
            val farm = props.getJSONObject("farm")
            assertEquals("string", farm.getString("type"))
            assertEquals(BeanMetadataStore.MAX_FARM_CHARS, farm.getInt("maxLength"))

            val altitude = props.getJSONObject("altitude")
            assertEquals("string", altitude.getString("type"))
            assertEquals(BeanMetadataStore.MAX_ALTITUDE_CHARS, altitude.getInt("maxLength"))

            val agtron = props.getJSONObject("agtron")
            assertEquals("integer", agtron.getString("type"))
            assertEquals(1L, agtron.getLong("minimum"))
            assertEquals(BeanMetadataStore.MAX_AGTRON.toLong(), agtron.getLong("maximum"))

            val lotCode = props.getJSONObject("lotCode")
            assertEquals("string", lotCode.getString("type"))
            assertEquals(BeanMetadataStore.MAX_LOT_CODE_CHARS, lotCode.getInt("maxLength"))

            val priceYuan = props.getJSONObject("priceYuan")
            assertEquals("number", priceYuan.getString("type"))
            assertEquals(0.01, priceYuan.getDouble("minimum"), 0.0001)
            assertEquals(BeanMetadataStore.MAX_PRICE_CENTS / 100.0, priceYuan.getDouble("maximum"), 0.0001)

            val priceCents = props.getJSONObject("priceCents")
            assertEquals("integer", priceCents.getString("type"))
            assertEquals(1L, priceCents.getLong("minimum"))
            assertEquals(BeanMetadataStore.MAX_PRICE_CENTS, priceCents.getLong("maximum"))

            val currency = props.getJSONObject("currency")
            assertEquals("string", currency.getString("type"))
            assertEquals(BeanMetadataStore.MAX_CURRENCY_CHARS, currency.getInt("maxLength"))

            val defaultCurveId = props.getJSONObject("defaultCurveId")
            val curveType = defaultCurveId.getJSONArray("type")
            assertEquals(listOf("string", "null"), (0 until curveType.length()).map(curveType::getString))
            assertEquals(BeanMetadataStore.MAX_CURVE_ID_CHARS, defaultCurveId.getInt("maxLength"))
            val curveDesc = defaultCurveId.getString("description")
            assertTrue(curveDesc.contains("factory-v3-"))
            assertTrue(curveDesc.contains("draft-"))
            assertTrue(curveDesc.contains("null"))
        }
    }

    @Test
    fun beanUpsertAndProposePersistAndValidateRestPeakDaysAndAlignedV3Fields() {
        val f = newFixture()

        // 1. Direct create with restDays, peakDays, and all aligned v3 fields
        val created = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "create_bean_batch")
                    .put("beanName", "Esmeralda Geisha")
                    .put("initialGrams", 150.0)
                    .put("roastedOn", "2026-12-10")
                    .put("farm", "Hacienda La Esmeralda")
                    .put("altitude", "1800m")
                    .put("agtron", 72)
                    .put("restDays", 7)
                    .put("peakDays", 30)
                    .put("lotCode", "ES-26-09")
                    .put("priceYuan", 298.5)
                    .put("currency", "usd"),
            ).contentText,
        )
        assertEquals("saved", created.getString("status"))
        val beanId = created.getString("beanId")
        val batchId = created.getString("batchId")

        val beanMeta = f.beanMeta.metadataOf(beanId)
        assertEquals("Hacienda La Esmeralda", beanMeta.farm)
        assertEquals("1800m", beanMeta.altitude)
        assertEquals(72, beanMeta.agtron)
        assertEquals(7, beanMeta.restDays)
        assertEquals(30, beanMeta.peakDays)

        val batchMeta = f.beanMeta.batchMetadataOf(batchId)
        assertEquals("ES-26-09", batchMeta.lotCode)
        assertEquals(29_850L, batchMeta.priceCents)
        assertEquals("USD", batchMeta.currency)

        // Verify phase calculation reflects restDays/peakDays (day 7 => PEAK, 23 days remaining)
        val createdBatch = f.inventory.batches().first { it.batch.id == batchId }.batch
        val phase = f.beanMeta.beanPhase(createdBatch, LocalDate.of(2026, 12, 17))
        assertEquals(BeanMetadataStore.BeanPhase.PEAK, phase.phase)
        assertEquals(7, phase.daysSinceRoast)
        assertEquals(23, phase.daysRemainingInPhase)

        // 2. Edit existing batch using priceCents and boundary restDays/peakDays values (0 / 180 / 365)
        val edited = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("restDays", 0)
                    .put("peakDays", BeanMetadataStore.MAX_PEAK_DAYS)
                    .put("agtron", BeanMetadataStore.MAX_AGTRON)
                    .put("priceCents", BeanMetadataStore.MAX_PRICE_CENTS),
            ).contentText,
        )
        assertEquals("saved", edited.getString("status"))
        assertEquals(0, f.beanMeta.metadataOf(beanId).restDays)
        assertEquals(BeanMetadataStore.MAX_PEAK_DAYS, f.beanMeta.metadataOf(beanId).peakDays)
        assertEquals(BeanMetadataStore.MAX_AGTRON, f.beanMeta.metadataOf(beanId).agtron)
        assertEquals(BeanMetadataStore.MAX_PRICE_CENTS, f.beanMeta.batchMetadataOf(batchId).priceCents)

        // 3. Reject out-of-range values matching schema bounds
        val outOfRangeCases = listOf(
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("restDays", -1),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("restDays", BeanMetadataStore.MAX_REST_DAYS + 1),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("peakDays", -1),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("peakDays", BeanMetadataStore.MAX_PEAK_DAYS + 1),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("agtron", 0),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("agtron", BeanMetadataStore.MAX_AGTRON + 1),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("priceCents", 0),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("priceCents", BeanMetadataStore.MAX_PRICE_CENTS + 1),
        )
        for (bad in outOfRangeCases) {
            assertTrue("Expected failure for $bad", runCatching { f.call("upsert_bean_batch", bad) }.isFailure)
        }

        // 4. propose_bean_entry queues proposal with restDays/peakDays without mutating store
        val proposed = JSONObject(
            f.call(
                "propose_bean_entry",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("restDays", 10)
                    .put("peakDays", 45),
            ).contentText,
        )
        assertEquals("queued_for_review", proposed.getString("status"))
        assertFalse(proposed.getBoolean("saved"))
        assertEquals(0, f.beanMeta.metadataOf(beanId).restDays) // unchanged until user confirms
        val queuedEntry = f.inbox.find(proposed.getString("proposalId"))!!
        val decodedCard = AiActionCard.decode(JSONObject(queuedEntry.cardJson))
        val queuedProposal = requireNotNull(decodedCard.beanProposal())
        assertEquals(10, queuedProposal.restDays)
        assertEquals(45, queuedProposal.peakDays)
    }

    @Test
    fun beanDefaultCurveBindingRebindingUnbindingValidationAndProposalsWork() {
        val f = newFixture()

        // Seed a local custom curve (draft-UUID) and a local user sequence (seq-UUID)
        val localCurve = CustomCurveDocument(
            id = "draft-11111111-1111-1111-1111-111111111111",
            name = "自建浅烘变压",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(
                CustomCurveDocument.Stage(30, 100),
                CustomCurveDocument.Stage(90, 400),
            ),
        )
        f.curveStore.save(localCurve)

        val localSeq = CurveSequenceDocument(
            id = CurveSequenceDocument.newId(),
            name = "自建三段手冲",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceDocument.AutoPourConfig(pours = 3, waterPerPourMl = 60),
        )
        f.seqStore.save(localSeq)

        // 1. Create bean batch bound to factory curve factory-v3-035
        val createdFactory = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "create_bean_batch")
                    .put("beanName", "埃塞 班莎 花魁")
                    .put("initialGrams", 200.0)
                    .put("defaultCurveId", "factory-v3-035"),
            ).contentText,
        )
        assertEquals("saved", createdFactory.getString("status"))
        assertEquals("factory-v3-035", createdFactory.getString("defaultCurveId"))
        assertEquals("浅烘花香SOE", createdFactory.getString("defaultCurveName"))
        val beanId = createdFactory.getString("beanId")
        val batchId = createdFactory.getString("batchId")
        assertEquals("factory-v3-035", f.beanMeta.defaultCurveIdOf(beanId))

        // 2. Edit another field while OMITTING defaultCurveId -> MUST preserve existing binding
        val editedOther = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("roaster", "治光师"),
            ).contentText,
        )
        assertEquals("saved", editedOther.getString("status"))
        assertEquals("factory-v3-035", f.beanMeta.defaultCurveIdOf(beanId))
        assertEquals("factory-v3-035", editedOther.getString("defaultCurveId"))
        assertEquals("浅烘花香SOE", editedOther.getString("defaultCurveName"))

        // 3. Rebind to local custom curve (draft-UUID) via edit_bean_batch
        val reboundLocal = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", localCurve.id),
            ).contentText,
        )
        assertEquals("saved", reboundLocal.getString("status"))
        assertEquals(localCurve.id, f.beanMeta.defaultCurveIdOf(beanId))
        assertEquals(localCurve.id, reboundLocal.getString("defaultCurveId"))
        assertEquals("自建浅烘变压", reboundLocal.getString("defaultCurveName"))

        // 4. Rebind to local sequence (seq-UUID) & preset sequence (seq-preset-*)
        val reboundSeq = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", localSeq.id),
            ).contentText,
        )
        assertEquals(localSeq.id, reboundSeq.getString("defaultCurveId"))
        assertEquals("自建三段手冲", reboundSeq.getString("defaultCurveName"))

        val reboundPreset = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", "seq-preset-light-five-pour"),
            ).contentText,
        )
        assertEquals("seq-preset-light-five-pour", reboundPreset.getString("defaultCurveId"))
        assertEquals("浅烘五段手冲", reboundPreset.getString("defaultCurveName"))

        // 5. Explicitly unbind with null via edit_bean_batch
        val unbound = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", JSONObject.NULL),
            ).contentText,
        )
        assertEquals("saved", unbound.getString("status"))
        assertNull(f.beanMeta.defaultCurveIdOf(beanId))
        assertTrue(unbound.isNull("defaultCurveId"))
        assertTrue(unbound.isNull("defaultCurveName"))

        // Unbinding again when already unbound with no other changes is rejected as no-op
        val noOpUnbind = runCatching {
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", JSONObject.NULL),
            )
        }
        assertTrue(noOpUnbind.isFailure)

        // 6. Legacy stringified `proposal` wrapper compatibility (bind & unbind)
        val wrappedBind = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject().put(
                    "proposal",
                    JSONObject()
                        .put("operation", "edit_bean_batch")
                        .put("batchId", batchId)
                        .put("defaultCurveId", "factory-v3-002")
                        .toString(),
                ),
            ).contentText,
        )
        assertEquals("factory-v3-002", wrappedBind.getString("defaultCurveId"))
        assertEquals("SOE浅烘", wrappedBind.getString("defaultCurveName"))

        // 7. add_batch_to_bean: omitting defaultCurveId preserves existing; setting updates; null clears
        val addedKeep = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "add_batch_to_bean")
                    .put("beanId", beanId)
                    .put("initialGrams", 150.0),
            ).contentText,
        )
        assertEquals("factory-v3-002", addedKeep.getString("defaultCurveId"))
        assertEquals("factory-v3-002", f.beanMeta.defaultCurveIdOf(beanId))

        val addedClear = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "add_batch_to_bean")
                    .put("beanId", beanId)
                    .put("initialGrams", 120.0)
                    .put("defaultCurveId", JSONObject.NULL),
            ).contentText,
        )
        assertTrue(addedClear.isNull("defaultCurveId"))
        assertNull(f.beanMeta.defaultCurveIdOf(beanId))

        // 8. create_bean_batch with local custom curve and with explicit null
        val createdLocal = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "create_bean_batch")
                    .put("beanName", "巴拿马 瑰夏")
                    .put("initialGrams", 100.0)
                    .put("defaultCurveId", localCurve.id),
            ).contentText,
        )
        assertEquals(localCurve.id, createdLocal.getString("defaultCurveId"))
        assertEquals("自建浅烘变压", createdLocal.getString("defaultCurveName"))

        val createdNull = JSONObject(
            f.call(
                "upsert_bean_batch",
                JSONObject()
                    .put("operation", "create_bean_batch")
                    .put("beanName", "肯尼亚 AA")
                    .put("initialGrams", 250.0)
                    .put("defaultCurveId", JSONObject.NULL),
            ).contentText,
        )
        assertTrue(createdNull.isNull("defaultCurveId"))
        assertNull(f.beanMeta.defaultCurveIdOf(createdNull.getString("beanId")))

        // 9. Reject invalid / nonexistent / empty / wrong-type defaultCurveId with clear messages
        val invalidCases = listOf(
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", ""),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "   "),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "factory-v3-099"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "factory-v3-999"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "draft-00000000-0000-0000-0000-000000000000"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "draft-not-a-uuid"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "seq-00000000-0000-0000-0000-000000000000"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "seq-preset-missing"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", "manual"),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", " factory-v3-035 "),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", 35),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", true),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", JSONArray().put("factory-v3-035")),
            JSONObject().put("operation", "edit_bean_batch").put("batchId", batchId).put("defaultCurveId", JSONObject().put("id", "factory-v3-035")),
            JSONObject().put("operation", "update_bean_flavor").put("beanId", beanId).put("flavorNotes", "花香").put("defaultCurveId", "factory-v3-035"),
        )
        for (bad in invalidCases) {
            val result = runCatching { f.call("upsert_bean_batch", bad) }
            assertTrue("Expected failure for $bad", result.isFailure)
            val err = result.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for $bad, got $err", err is IllegalArgumentException)
            assertTrue("Expected non-blank diagnostic message for $bad", !err?.message.isNullOrBlank())
        }

        // 10. propose_bean_entry queues defaultCurveId bind & unbind without mutating BeanMetadataStore
        val proposedBind = JSONObject(
            f.call(
                "propose_bean_entry",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", "factory-v3-035"),
            ).contentText,
        )
        assertEquals("queued_for_review", proposedBind.getString("status"))
        assertFalse(proposedBind.getBoolean("saved"))
        assertEquals("factory-v3-035", proposedBind.getString("defaultCurveId"))
        assertEquals("浅烘花香SOE", proposedBind.getString("defaultCurveName"))
        assertNull(f.beanMeta.defaultCurveIdOf(beanId)) // NOT mutated yet

        val queuedBindEntry = f.inbox.find(proposedBind.getString("proposalId"))!!
        assertTrue(queuedBindEntry.summary.contains("浅烘花香SOE"))
        val decodedBind = requireNotNull(AiActionCard.decode(JSONObject(queuedBindEntry.cardJson)).beanProposal())
        assertEquals("factory-v3-035", decodedBind.defaultCurveId)
        assertEquals("", decodedBind.editBaseline?.defaultCurveId)

        // Bind directly first, then propose unbind via null
        f.beanMeta.setDefaultCurveId(beanId, "factory-v3-035")
        val proposedUnbind = JSONObject(
            f.call(
                "propose_bean_entry",
                JSONObject()
                    .put("operation", "edit_bean_batch")
                    .put("batchId", batchId)
                    .put("defaultCurveId", JSONObject.NULL),
            ).contentText,
        )
        assertEquals("queued_for_review", proposedUnbind.getString("status"))
        assertTrue(proposedUnbind.isNull("defaultCurveId"))
        assertTrue(proposedUnbind.isNull("defaultCurveName"))
        assertEquals("factory-v3-035", f.beanMeta.defaultCurveIdOf(beanId)) // still bound until user confirms

        val queuedUnbindEntry = f.inbox.find(proposedUnbind.getString("proposalId"))!!
        assertTrue(queuedUnbindEntry.summary.contains("curve=unbind"))
        val decodedUnbind = requireNotNull(AiActionCard.decode(JSONObject(queuedUnbindEntry.cardJson)).beanProposal())
        assertEquals("", decodedUnbind.defaultCurveId)
        assertEquals("factory-v3-035", decodedUnbind.editBaseline?.defaultCurveId)
        assertTrue(decodedUnbind.hasV3RoastFields())

        // propose_bean_entry add_batch_to_bean omitting defaultCurveId echoes preserved binding
        val proposedAddKeep = JSONObject(
            f.call(
                "propose_bean_entry",
                JSONObject()
                    .put("operation", "add_batch_to_bean")
                    .put("beanId", beanId)
                    .put("initialGrams", 100.0),
            ).contentText,
        )
        assertEquals("factory-v3-035", proposedAddKeep.getString("defaultCurveId"))
        assertEquals("浅烘花香SOE", proposedAddKeep.getString("defaultCurveName"))
    }
}
