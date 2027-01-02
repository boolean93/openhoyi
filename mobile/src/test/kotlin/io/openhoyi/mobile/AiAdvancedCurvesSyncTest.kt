package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.mcp.McpCallContext
import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class AiAdvancedCurvesSyncTest {
    private class MemoryStorage : CustomCurveStore.Storage, CurveSequenceStore.Storage,
        BrewJournal.Storage, BeanMetadataStore.Storage, BeanPreparation.Storage,
        OpenMcpProposalInbox.Storage, OpenMcpAuditLog.Storage {
        var value: String? = null
        override fun read(): String? = value
        override fun write(value: String) { this.value = value }
    }

    private class MemoryBytes : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }

    private fun sixStageAdvancedProfile(): AdvancedCurveProfile = AdvancedCurveProfile(
        stages = listOf(
            AdvancedCurveProfile.Stage(
                name = "润粉",
                action = AdvancedCurveProfile.StageAction.FLOW,
                targetTenths = 30,
                exitType = AdvancedCurveProfile.ExitConditionType.WATER,
                exitValue = 200,
                safetyTimeoutSeconds = 20,
                safetyWaterMl = 30,
            ),
            AdvancedCurveProfile.Stage(
                name = "停泵闷蒸",
                action = AdvancedCurveProfile.StageAction.BLOOM,
                targetTenths = 0,
                exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                exitValue = 18,
            ),
            AdvancedCurveProfile.Stage(
                name = "首滴建压",
                action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                targetTenths = 35,
                exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                exitValue = 150,
            ),
            AdvancedCurveProfile.Stage(
                name = "跟随主萃",
                action = AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW,
                targetTenths = 85,
                exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                exitValue = 2200,
            ),
            AdvancedCurveProfile.Stage(
                name = "恒压降压",
                action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                targetTenths = 60,
                exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                exitValue = 3200,
            ),
            AdvancedCurveProfile.Stage(
                name = "轻柔收尾",
                action = AdvancedCurveProfile.StageAction.FLOW,
                targetTenths = 14,
                exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                exitValue = 4000,
                safetyTimeoutSeconds = 45,
                safetyWaterMl = 60,
            ),
        ),
        compensationHundredthsGram = 120,
    )

    private fun advancedDoc(id: String = "draft-11111111-1111-1111-1111-111111111111", name: String = "六段闷蒸花香"): CustomCurveDocument {
        val profile = sixStageAdvancedProfile()
        return CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = 94,
            targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = profile.legacySummaryStages(),
            totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
            configuration = null,
            category = "浅烘",
            advancedProfile = profile,
        ).also { it.validate() }
    }

    private fun builtInAdvancedPresetItem(): CurveLibraryItem {
        val spec = AdvancedCurveCatalog.templates().first { it.id == AdvancedCurveCatalog.ID_BLOOMING }
        val doc = AdvancedCurveCatalog.toDocument(spec, "停泵闷蒸（浅烘）")
        return CurveLibraryItem(
            id = doc.id,
            name = doc.name,
            category = doc.category ?: "浅烘",
            details = "",
            controlProfile = null,
            customDocument = doc,
        )
    }

    @Test
    fun readOnlyQueryReturnsFullSixStageAdvancedRecipeWithoutTruncationOrFakeBloomBar() {
        val doc = advancedDoc()
        val row = AiReadOnlyQuery.fromDocument(doc)
        assertTrue(row.isAdvanced)
        assertEquals("local", row.origin)
        assertEquals(6, row.stageCount)
        assertEquals(40.0, row.targetWeightGrams!!, 1e-6)

        val json = AiReadOnlyQuery.curves(listOf(row), query = "", offset = 0, limit = 10)
        val item = json.getJSONArray("items").getJSONObject(0)
        assertTrue(item.getBoolean("isAdvanced"))
        assertEquals("advanced", item.getString("mode"))
        assertEquals(6, item.getInt("stageCount"))

        val recipe = item.getJSONObject("recipe")
        assertEquals(4, recipe.getInt("schema"))
        assertEquals("mixed", recipe.getString("controlMode"))
        assertEquals(1.2, recipe.getDouble("weightCompensationGrams"), 1e-6)
        assertTrue(recipe.getBoolean("requiresScale"))

        val stages = recipe.getJSONArray("stages")
        assertEquals(6, stages.length())

        val bloom = stages.getJSONObject(1)
        assertEquals("停泵闷蒸", bloom.getString("name"))
        assertEquals("bloom", bloom.getString("action"))
        assertFalse("Bloom must never report fake targetBar", bloom.has("targetBar"))
        assertFalse("Bloom must never report targetMlPerSecond", bloom.has("targetMlPerSecond"))
        assertEquals("time", bloom.getString("exitType"))
        assertEquals(18, bloom.getInt("exitTimeSeconds"))

        val stage6 = stages.getJSONObject(5)
        assertEquals("轻柔收尾", stage6.getString("name"))
        assertEquals("flow", stage6.getString("action"))
        assertEquals(1.4, stage6.getDouble("targetMlPerSecond"), 1e-6)
        assertEquals("weight", stage6.getString("exitType"))
        assertEquals(40.0, stage6.getDouble("exitWeightGrams"), 1e-6)
        assertEquals(45, stage6.getInt("safetyTimeoutSeconds"))
        assertEquals(60, stage6.getInt("safetyWaterMl"))
    }

    @Test
    fun builtInAdvancedPresetIsRecognizedAcrossReadOnlyDetailCardsAndProposals() {
        val presetItem = builtInAdvancedPresetItem()
        val presetDoc = requireNotNull(presetItem.customDocument)

        val row = AiReadOnlyQuery.fromDocument(presetDoc)
        assertEquals("advanced_preset", row.origin)
        assertTrue(row.isAdvanced)
        assertEquals(4, row.stageCount)

        val detail = JSONObject(AiCurveDetail.advancedPresetResult(presetItem.id, presetItem))
        assertEquals("available", detail.getString("status"))
        assertEquals("advanced_preset", detail.getString("origin"))
        assertTrue(detail.getBoolean("readOnly"))
        assertTrue(detail.getBoolean("isAdvanced"))
        val template = detail.getJSONObject("copyTemplate")
        assertEquals(4, template.getInt("schema"))
        assertFalse(template.has("id"))

        val card = AiCurveCard.recommendation(presetItem)
        assertEquals("advanced-preset", card.source)
        assertEquals(card, AiCurveCard.decode(card.encode()))
        assertTrue(card.matches(presetItem))

        val collector = AiCurveCardCollector { id -> if (id == presetItem.id) presetItem else null }
        val pageJson = AiReadOnlyQuery.curves(listOf(row), "", 0, 10).toString()
        collector.captureToolResult(pageJson)
        val selectOut = JSONObject(collector.select("""["${presetItem.id}"]"""))
        assertEquals("selected", selectOut.getString("status"))
        assertEquals(1, collector.snapshot().size)

        val epoch = AiCurveWriteCoordinator.Epoch("s", 1L)
        val actionCoord = AiActionProposalCoordinator(
            resolveBindableCurve = { id -> if (id == presetItem.id) presetItem.name else null },
            currentPresetSlotCurveId = { null },
            enforceSeenAllowlist = true,
        )
        actionCoord.recordSeenCurveIds(listOf(presetItem.id))

        val slotStatus = actionCoord.proposePresetSlot(
            JSONObject().put("slot", "A").put("curveId", presetItem.id).toString(),
            epoch,
        )
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, slotStatus)

        val beanStatus = actionCoord.proposeBean(
            JSONObject()
                .put("operation", "create_bean_batch")
                .put("beanName", "Ethiopia Geisha")
                .put("initialGrams", 200)
                .put("defaultCurveId", presetItem.id)
                .toString(),
            epoch,
        )
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, beanStatus)

        val delStatus = actionCoord.proposeCurveDelete(
            JSONObject().put("id", presetItem.id).toString(),
            epoch,
        )
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, delStatus)
        assertTrue(actionCoord.lastErrorMessage().orEmpty().contains("Built-in advanced preset"))
    }

    @Test
    fun replaceBlocksLegacyOverwriteOfSchema4AndValidatesAdvancedStagesWithoutLegacyFalseRejection() {
        val store = CustomCurveStore(MemoryStorage())
        val existing = advancedDoc()
        store.save(existing)

        val coordinator = AiCurveWriteCoordinator(store)
        val epoch = AiCurveWriteCoordinator.Epoch("session", 1L)

        // Attempt silent downgrade overwrite with legacy Schema 1 payload -> MUST reject!
        val legacyCurve = JSONObject()
            .put("schema", 1)
            .put("kind", "openhoyi.local-curve")
            .put("name", "Legacy Overwrite Attempt")
            .put("temperatureC", 93)
            .put("targetHundredthsGram", 3600)
            .put("controlMode", "pressure")
            .put("stages", org.json.JSONArray().put(JSONObject().put("target", 90).put("waterTenthsMl", 400)))
        val badReplace = JSONObject()
            .put("operation", "replace")
            .put("targetId", existing.id)
            .put("curve", legacyCurve)
            .toString()

        val failure = runCatching { coordinator.propose(badReplace, epoch) }.exceptionOrNull()
        assertNotNull("Legacy overwrite of schema 4 must be rejected", failure)
        assertTrue(failure!!.message.orEmpty().contains("schema 4"))
        assertEquals(existing, store.find(existing.id))

        // Replacing with valid Schema 4 starting with FLOW (would fail old CustomPressureStartPolicy) -> MUST succeed!
        val updatedDoc = existing.copy(name = "六段闷蒸花香 v2", temperatureC = 95)
        val validCurveJson = JSONObject(updatedDoc.encode()).also { it.remove("id") }
        val goodReplace = JSONObject()
            .put("operation", "replace")
            .put("targetId", existing.id)
            .put("curve", validCurveJson)
            .toString()
        val proposal = coordinator.propose(goodReplace, epoch)
        val saved = coordinator.confirm(proposal.token, epoch)
        assertEquals("六段闷蒸花香 v2", saved.name)
        assertEquals(6, saved.advancedProfile?.stages?.size)
        assertEquals(95, saved.temperatureC)
    }

    @Test
    fun curveMetaRenamePreservesFullAdvancedProfile() {
        val store = CustomCurveStore(MemoryStorage())
        val existing = advancedDoc()
        store.save(existing)

        val coord = AiActionProposalCoordinator(
            findCustomCurve = { id -> store.find(id) },
            enforceSeenAllowlist = true,
        )
        coord.recordSeenCurveIds(listOf(existing.id))
        val epoch = AiCurveWriteCoordinator.Epoch("s", 1L)
        val status = coord.proposeCurveMeta(
            JSONObject().put("curveId", existing.id).put("name", "轻量改名测试").toString(),
            epoch,
        )
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, status)
        val card = coord.snapshot(epoch).single()
        val meta = requireNotNull(card.curveMetaProposal())
        val expectedDoc = CustomCurveDocument.decode(meta.expectedDocumentJson)
        assertEquals(existing, expectedDoc)
        val updated = expectedDoc.copy(name = meta.afterName, category = meta.afterCategory)
        store.save(updated, expected = expectedDoc)

        val reloaded = requireNotNull(store.find(existing.id))
        assertEquals("轻量改名测试", reloaded.name)
        assertEquals(existing.advancedProfile, reloaded.advancedProfile)
    }

    @Test
    fun mcpToolRegistrySupportsAdvPresetAndBlocksLegacyOverwriteOnSaveCustomCurve() {
        val curveStore = CustomCurveStore(MemoryStorage())
        val existing = advancedDoc()
        curveStore.save(existing)
        val presetItem = builtInAdvancedPresetItem()
        val inventory = BeanInventory(MemoryBytes())
        inventory.addBatch("a1", BeanBatch("batch-1", Bean("bean-1", "Geisha"), 250_000L, roastedOn = LocalDate.of(2026, 12, 1)), 1_700_000_000_000L)
        val beanMeta = BeanMetadataStore(MemoryStorage())

        val registry = OpenHoyiToolRegistry(
            readOnlyDataProvider = {
                object : AiReadOnlyData {
                    override fun currentStatus() = """{"status":"available"}"""
                    override fun curves(query: String, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                    override fun history(curveId: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                }
            },
            journalProvider = { BrewJournal(MemoryStorage()) },
            inventoryProvider = { inventory },
            beanMetadataProvider = { beanMeta },
            beanPreparationProvider = { BeanPreparation(MemoryStorage()) },
            customCurvesProvider = { curveStore },
            curveSequencesProvider = { CurveSequenceStore(MemoryStorage()) },
            factoryCurveFinder = { id -> if (id == presetItem.id) presetItem else null },
            presetSequenceFinder = { null },
            shotReviewReader = { null },
            eventLog = OpenEventLog(),
            proposalInbox = OpenMcpProposalInbox(MemoryStorage()),
            auditLog = OpenMcpAuditLog(MemoryStorage()),
            onBusinessEvent = { _, _, _, _ -> },
        )
        val ctx = McpCallContext("c1", "TestClient", setOf(OpenMcpScope.READ, OpenMcpScope.WRITE_BEANS, OpenMcpScope.WRITE_CURVES))

        // 1. get_curve_document on adv-preset-*
        val getDoc = registry.allTools().first { it.name == "get_curve_document" }
        val presetRes = getDoc.execute(JSONObject().put("id", presetItem.id), ctx)
        assertFalse(presetRes.isError)
        val presetJson = JSONObject(presetRes.contentText)
        assertEquals("available", presetJson.getString("status"))
        assertEquals("advanced_preset", presetJson.getString("origin"))
        assertTrue(presetJson.getBoolean("isAdvanced"))

        // 2. upsert_bean_batch binds adv-preset-*
        val upsertBean = registry.allTools().first { it.name == "upsert_bean_batch" }
        val beanRes = upsertBean.execute(
            JSONObject()
                .put("operation", "create_bean_batch")
                .put("beanName", "Kenya AA")
                .put("initialGrams", 200)
                .put("defaultCurveId", presetItem.id),
            ctx,
        )
        assertFalse(beanRes.isError)
        val beanOut = JSONObject(beanRes.contentText)
        assertEquals(presetItem.id, beanOut.getString("defaultCurveId"))
        assertEquals(presetItem.name, beanOut.getString("defaultCurveName"))

        // 3. save_custom_curve blocks legacy overwrite of Schema 4
        val saveCurve = registry.allTools().first { it.name == "save_custom_curve" }
        val legacyPayload = JSONObject()
            .put("operation", "replace")
            .put("targetId", existing.id)
            .put(
                "curve",
                JSONObject()
                    .put("schema", 1)
                    .put("kind", "openhoyi.local-curve")
                    .put("name", "Downgrade")
                    .put("temperatureC", 93)
                    .put("targetHundredthsGram", 3600)
                    .put("controlMode", "pressure")
                    .put("stages", org.json.JSONArray().put(JSONObject().put("target", 90).put("waterTenthsMl", 400))),
            )
        val err = runCatching { saveCurve.execute(legacyPayload, ctx) }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err!!.message.orEmpty().contains("schema 4"))
        assertEquals(existing, curveStore.find(existing.id))
    }

    @Test
    fun writePresentationAndRecipeChangesRenderAllAdvancedStages() {
        val before = advancedDoc(name = "A")
        val after = before.copy(
            name = "B",
            advancedProfile = before.advancedProfile!!.copy(compensationHundredthsGram = 50),
        )
        val zhText = AiCurveWritePresentation.recipe(before, english = false)
        assertTrue(zhText.contains("高级模式"))
        assertTrue(zhText.contains("闷蒸（停泵）"))
        assertTrue(zhText.contains("第 6 段"))

        val enText = AiCurveWritePresentation.recipe(before, english = true)
        assertTrue(enText.contains("Advanced (weight-first)"))
        assertTrue(enText.contains("Bloom (pump off)"))
        assertTrue(enText.contains("Stage 6"))

        val changes = AiCurveRecipeChanges.from(before, after, english = true)
        assertTrue(changes.any { it.label == "Name" && it.before == "A" && it.after == "B" })
        assertTrue(changes.any { it.label == "Weight compensation" && it.before == "1.2 g" && it.after == "0.5 g" })
        assertNull(changes.firstOrNull { it.label == "Stage 1" })
    }
}
