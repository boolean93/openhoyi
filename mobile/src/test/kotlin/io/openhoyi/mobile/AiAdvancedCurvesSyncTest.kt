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

        // Verify canonical mL / mL/s capitalization in advanced stage formatting
        val beforeProfile = requireNotNull(before.advancedProfile)
        val stage1Zh = AiCurveWritePresentation.formatAdvancedStage(beforeProfile.stages[0], english = false)
        val stage6En = AiCurveWritePresentation.formatAdvancedStage(beforeProfile.stages[5], english = true)
        assertTrue(stage1Zh.contains("mL/s") && stage1Zh.contains("20 mL") && stage1Zh.contains("限水 30mL"))
        assertFalse(stage1Zh.contains("ml"))
        assertTrue(stage6En.contains("mL/s") && stage6En.contains("max 60mL"))
        assertFalse(stage6En.contains("ml"))
    }

    private fun twentyStageChineseAdvancedDoc(
        id: String = "draft-22222222-2222-2222-2222-222222222222",
        name: String = "二十段超长中文液重优先热切配方测试名称",
    ): CustomCurveDocument {
        val stages = (1..20).map { i ->
            when {
                i == 2 -> AdvancedCurveProfile.Stage(
                    name = "第${i}段停泵闷蒸静置排气阶段名称示例二十字",
                    action = AdvancedCurveProfile.StageAction.BLOOM,
                    targetTenths = 0,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = 15,
                    safetyTimeoutSeconds = 25,
                    safetyWaterMl = 15,
                )
                i % 3 == 0 -> AdvancedCurveProfile.Stage(
                    name = "第${i}段恒流控流稳态阶段名称示例二十字",
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 18 + (i % 10),
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = i * 200,
                    safetyTimeoutSeconds = 30,
                    safetyWaterMl = 20,
                )
                i % 2 == 0 -> AdvancedCurveProfile.Stage(
                    name = "第${i}段跟随平滑降压阶段名称示例二十字",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW,
                    targetTenths = (100 - i * 2).coerceIn(20, 120),
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = i * 200,
                    safetyTimeoutSeconds = 30,
                    safetyWaterMl = 20,
                )
                else -> AdvancedCurveProfile.Stage(
                    name = "第${i}段恒压萃取阶段名称示例二十字",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = (95 - i).coerceIn(20, 120),
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = i * 200,
                    safetyTimeoutSeconds = 30,
                    safetyWaterMl = 20,
                )
            }
        }
        val profile = AdvancedCurveProfile(stages = stages, compensationHundredthsGram = 80)
        return CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = 93,
            targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = profile.legacySummaryStages(),
            totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
            configuration = null,
            category = "浅烘",
            advancedProfile = profile,
        ).also { it.validate() }
    }

    @Test
    fun twentyStageChineseAdvancedCurvesPaginateWithoutDeadlockAndSupportModeFilter() {
        val longAdv1 = twentyStageChineseAdvancedDoc(
            id = "draft-22222222-2222-2222-2222-222222222221",
            name = "二十段高级曲线一号",
        )
        val longAdv2 = twentyStageChineseAdvancedDoc(
            id = "draft-22222222-2222-2222-2222-222222222222",
            name = "二十段高级曲线二号",
        )
        val trad = CustomCurveDocument(
            id = "draft-33333333-3333-3333-3333-333333333333",
            name = "传统变压配方",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(30, 100), CustomCurveDocument.Stage(90, 400)),
        )
        val rows = listOf(
            AiReadOnlyQuery.fromDocument(longAdv1),
            AiReadOnlyQuery.fromDocument(longAdv2),
            AiReadOnlyQuery.fromDocument(trad),
        )

        // Paginate across all items: never empty, never deadlocked, always <= 6000 chars.
        val seenIds = mutableListOf<String>()
        var offset = 0
        while (true) {
            val page = AiReadOnlyQuery.curves(rows, "", offset, 10)
            assertTrue("Page must stay within 6000-char budget", page.toString().length <= 6000)
            val items = page.getJSONArray("items")
            assertTrue("Page must never stall with empty items", items.length() >= 1)
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                seenIds += item.getString("id")
                if (item.optBoolean("isAdvanced", false)) {
                    val recipe = item.getJSONObject("recipe")
                    assertTrue(recipe.getBoolean("stagesTruncated"))
                    assertEquals(20, recipe.getInt("totalStages"))
                    assertEquals(6, recipe.getJSONArray("stages").length())
                }
            }
            if (!page.getBoolean("truncated")) break
            offset = page.getInt("nextOffset")
        }
        assertEquals(listOf(longAdv1.id, longAdv2.id, trad.id), seenIds)

        // Mode filters: advanced vs traditional vs invalid
        val advOnly = AiReadOnlyQuery.curves(rows, "", 0, 10, mode = "advanced")
        assertEquals(2, advOnly.getInt("total"))
        assertEquals("advanced", advOnly.getString("modeFilter"))
        val tradOnly = AiReadOnlyQuery.curves(rows, "", 0, 10, mode = "traditional")
        assertEquals(1, tradOnly.getInt("total"))
        assertEquals(trad.id, tradOnly.getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals("invalid_arguments", AiReadOnlyQuery.curves(rows, "", 0, 10, mode = "bogus").getString("status"))

        // Full 20-stage detail fits comfortably within 24 KiB limit
        val detail = JSONObject(AiCurveDetail.result(longAdv1.id, longAdv1))
        assertEquals("available", detail.getString("status"))
        assertEquals(20, detail.getJSONObject("document").getJSONObject("advancedProfile").getJSONArray("stages").length())

        // 20-stage replace proposal and AiCurveCard round-trip (before + after) succeed within 16 KiB / 64 KiB limits
        val store = CustomCurveStore(MemoryStorage())
        store.save(longAdv1)
        val coord = AiCurveWriteCoordinator(store)
        val epoch = AiCurveWriteCoordinator.Epoch("s", 1L)
        val modified = longAdv1.copy(name = "二十段高级曲线一号 v2", temperatureC = 94)
        val curveObj = JSONObject(modified.encode()).also { it.remove("id") }
        val proposal = coord.propose(
            JSONObject().put("operation", "replace").put("targetId", longAdv1.id).put("curve", curveObj).toString(),
            epoch,
        )
        val card = AiCurveCard.proposal(proposal)
        val decoded = AiCurveCard.decode(card.encode())
        assertEquals(20, decoded.before?.advancedProfile?.stages?.size)
        assertEquals(20, decoded.document?.advancedProfile?.stages?.size)
    }

    @Test
    fun schema4AutoNormalizationRejectsInvalidParamsAndAllowsTraditionalUpgrade() {
        val store = CustomCurveStore(MemoryStorage())
        val trad = CustomCurveDocument(
            id = "draft-44444444-4444-4444-4444-444444444444",
            name = "传统 9 bar",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(30, 100), CustomCurveDocument.Stage(90, 400)),
        )
        store.save(trad)
        val coord = AiCurveWriteCoordinator(store)
        val epoch = AiCurveWriteCoordinator.Epoch("s", 1L)

        // Minimal schema 4 payload omitting stages, controlMode, targetHundredthsGram, totalWaterLimitMl, compensation, stage name
        val minimalCurve = JSONObject()
            .put("schema", 4)
            .put("kind", "openhoyi.local-curve")
            .put("name", "极简自动补全高级曲线")
            .put("temperatureC", 94)
            .put("category", "浅烘")
            .put(
                "advancedProfile",
                JSONObject().put(
                    "stages",
                    org.json.JSONArray()
                        .put(
                            JSONObject()
                                .put("action", "flow")
                                .put("targetTenths", 30)
                                .put("exitType", "water")
                                .put("exitValue", 200),
                        )
                        .put(
                            JSONObject()
                                .put("action", "bloom")
                                .put("targetTenths", 0)
                                .put("exitType", "time")
                                .put("exitValue", 15),
                        )
                        .put(
                            JSONObject()
                                .put("action", "flow")
                                .put("targetTenths", 18)
                                .put("exitType", "weight")
                                .put("exitValue", 3800),
                        ),
                ),
            )
        val createdProp = coord.propose(
            JSONObject().put("operation", "create").put("curve", minimalCurve).toString(),
            epoch,
        )
        val created = coord.confirm(createdProp.token, epoch)
        assertTrue(created.isAdvancedMode)
        assertEquals(3800, created.targetHundredthsGram)
        assertEquals(CustomCurveDocument.ControlMode.FLOW, created.controlMode)
        val createdProfile = requireNotNull(created.advancedProfile)
        assertEquals(3, createdProfile.stages.size)
        assertEquals(0, createdProfile.compensationHundredthsGram)
        assertEquals(createdProfile.totalSafetyWaterBudgetMl, created.totalWaterLimitMl)

        // Traditional -> Advanced upgrade via replace succeeds and diff reports mode transition
        val upgradeProp = coord.propose(
            JSONObject().put("operation", "replace").put("targetId", trad.id).put("curve", minimalCurve).toString(),
            epoch,
        )
        assertFalse(upgradeProp.before!!.isAdvancedMode)
        assertTrue(upgradeProp.after.isAdvancedMode)
        val upgradeChanges = AiCurveRecipeChanges.from(upgradeProp.before!!, upgradeProp.after, english = false)
        assertTrue(upgradeChanges.any { it.label == "曲线模式" && it.before == "传统模式" && it.after == "高级模式" })
        val upgradeChangesEn = AiCurveRecipeChanges.from(upgradeProp.before!!, upgradeProp.after, english = true)
        assertTrue(upgradeChangesEn.any { it.label == "Curve mode" && it.before == "Traditional" && it.after == "Advanced" })
        coord.cancel()

        // Invalid bloom with weight exit rejected
        val badBloom = JSONObject(minimalCurve.toString()).apply {
            getJSONObject("advancedProfile").getJSONArray("stages").getJSONObject(1)
                .put("exitType", "weight").put("exitValue", 500)
        }
        assertTrue(runCatching {
            coord.propose(JSONObject().put("operation", "create").put("curve", badBloom).toString(), epoch)
        }.isFailure)

        // Non-monotonic weight exits rejected
        val badWeights = JSONObject(minimalCurve.toString()).apply {
            val arr = org.json.JSONArray()
                .put(JSONObject().put("action", "pressure_constant").put("targetTenths", 90).put("exitType", "weight").put("exitValue", 3000))
                .put(JSONObject().put("action", "pressure_constant").put("targetTenths", 60).put("exitType", "weight").put("exitValue", 2500))
            getJSONObject("advancedProfile").put("stages", arr)
        }
        assertTrue(runCatching {
            coord.propose(JSONObject().put("operation", "create").put("curve", badWeights).toString(), epoch)
        }.isFailure)

        // Compensation >= final weight rejected
        val badComp = JSONObject(minimalCurve.toString()).apply {
            getJSONObject("advancedProfile").put("compensationHundredthsGram", 3800)
        }
        assertTrue(runCatching {
            coord.propose(JSONObject().put("operation", "create").put("curve", badComp).toString(), epoch)
        }.isFailure)

        // Unknown extra key rejected
        val badExtra = JSONObject(minimalCurve.toString()).put("midShotTempC", 88)
        assertTrue(runCatching {
            coord.propose(JSONObject().put("operation", "create").put("curve", badExtra).toString(), epoch)
        }.isFailure)
    }

    @Test
    fun deleteAndUndoPreservesAdvancedProfileAndStageMarkersPlusStopReasonReachAiAndMcp() {
        val store = CustomCurveStore(MemoryStorage())
        val existing = advancedDoc()
        store.save(existing)
        val deletion = store.delete(existing.id, mapOf(1 to PresetSlots.bind(existing.id)), expected = existing)
        assertNull(store.find(existing.id))
        assertTrue(store.undo(deletion))
        assertEquals(existing, store.find(existing.id))

        // Stage markers + safe stopReason in AiExtractionSamples & AiReadOnlyQuery & MCP limit>10 branch
        val tempDir = java.nio.file.Files.createTempDirectory("adv-samples-test-").toFile()
        try {
            val samplesStore = ShotSamplesStore(tempDir)
            val points = listOf(
                ShotPoint(0L, 30, 30, 50, 9400, 0, 0, true, 1, 0, BeverageWeightSource.CONFIRMED, 0),
                ShotPoint(10_000L, 0, 0, 200, 9400, 50, 0, true, 1, 50, BeverageWeightSource.CONFIRMED, 0),
                ShotPoint(28_000L, 85, 22, 500, 9400, 3600, 180, true, 1, 3600, BeverageWeightSource.CONFIRMED, 0),
            )
            val markers = listOf(
                ShotStageMarker(1, 0L, "3.0 mL/s"),
                ShotStageMarker(2, 10_000L, "Bloom"),
                ShotStageMarker(3, 28_000L, "8.5 bar"),
            )
            samplesStore.save("shot-adv-1", points, stageMarkers = markers)

            val obsOk = BrewJournal.Observation(
                id = "shot-adv-1",
                curveId = existing.id,
                startedAtMs = 1_700_000_000_000L,
                endedAtMs = 1_700_000_028_000L,
                elapsedMs = 28_000L,
                status = "ENDED",
                reason = "STAGE_COMPLETE",
                weightHundredthsGram = 3600,
                observedMachineElapsedSeconds = 28,
            )
            val obsPrivate = obsOk.copy(
                id = "shot-priv-2",
                startedAtMs = 1_700_000_100_000L,
                endedAtMs = 1_700_000_128_000L,
                status = "UNKNOWN",
                reason = "internal BLE stack trace secret",
            )

            val samplesJson = AiExtractionSamples.read(
                shotId = "shot-adv-1",
                offset = 0,
                limit = 500,
                observations = { listOf(obsOk) },
                load = samplesStore::load,
                loadStageMarkers = samplesStore::loadStageMarkers,
            )
            assertEquals("available", samplesJson.getString("status"))
            val returnedMarkers = samplesJson.getJSONArray("stageMarkers")
            assertEquals(3, returnedMarkers.length())
            assertEquals(2, returnedMarkers.getJSONObject(1).getInt("stageNumber"))
            assertEquals(10_000L, returnedMarkers.getJSONObject(1).getLong("elapsedMs"))
            assertEquals("Bloom", returnedMarkers.getJSONObject(1).getString("summary"))

            val historyJson = AiReadOnlyQuery.historyEntries(
                rows = listOf(BrewJournal.Entry(obsOk, BrewJournal.Notes()), BrewJournal.Entry(obsPrivate, BrewJournal.Notes())),
                curveId = null,
                beanId = null,
                beanQuery = null,
                offset = 0,
                limit = 10,
            )
            val hItems = historyJson.getJSONArray("items")
            assertEquals("STAGE_COMPLETE", hItems.getJSONObject(0).getString("stopReason"))
            assertTrue(hItems.getJSONObject(1).isNull("stopReason"))
            assertFalse(historyJson.toString().contains("internal BLE stack trace secret"))

            // Verify MCP limit > 10 branch also outputs safe stopReason and list_curves mode filter works
            val journal = BrewJournal(MemoryStorage())
            journal.observe(obsOk)
            journal.observe(obsPrivate)
            val registry = OpenHoyiToolRegistry(
                readOnlyDataProvider = {
                    object : AiReadOnlyData {
                        override fun currentStatus() = """{"status":"available"}"""
                        override fun curves(query: String, offset: Int, limit: Int) =
                            AiReadOnlyQuery.curves(listOf(AiReadOnlyQuery.fromDocument(existing)), query, offset, limit).toString()
                        override fun curvesFiltered(query: String, mode: String?, offset: Int, limit: Int) =
                            AiReadOnlyQuery.curves(listOf(AiReadOnlyQuery.fromDocument(existing)), query, offset, limit, mode).toString()
                        override fun history(curveId: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                    }
                },
                journalProvider = { journal },
                inventoryProvider = { BeanInventory(MemoryBytes()) },
                beanMetadataProvider = { BeanMetadataStore(MemoryStorage()) },
                beanPreparationProvider = { BeanPreparation(MemoryStorage()) },
                customCurvesProvider = { store },
                curveSequencesProvider = { CurveSequenceStore(MemoryStorage()) },
                factoryCurveFinder = { null },
                presetSequenceFinder = { null },
                shotReviewReader = { null },
                eventLog = OpenEventLog(),
                proposalInbox = OpenMcpProposalInbox(MemoryStorage()),
                auditLog = OpenMcpAuditLog(MemoryStorage()),
                onBusinessEvent = { _, _, _, _ -> },
            )
            val ctx = McpCallContext("c1", "Test", setOf(OpenMcpScope.READ))
            val mcpHistory = JSONObject(
                registry.allTools().first { it.name == "list_extraction_history" }
                    .execute(JSONObject().put("limit", 20), ctx).contentText,
            )
            val mcpItems = mcpHistory.getJSONArray("items")
            assertEquals(2, mcpItems.length())
            // Sorted descending by startedAtMs: shot-priv-2 first, shot-adv-1 second
            assertTrue(mcpItems.getJSONObject(0).isNull("stopReason"))
            assertEquals("STAGE_COMPLETE", mcpItems.getJSONObject(1).getString("stopReason"))
            assertFalse(mcpHistory.toString().contains("internal BLE stack trace secret"))

            val listCurves = registry.allTools().first { it.name == "list_curves" }
            assertEquals(1, JSONObject(listCurves.execute(JSONObject().put("mode", "advanced"), ctx).contentText).getInt("total"))
            assertEquals(0, JSONObject(listCurves.execute(JSONObject().put("mode", "traditional"), ctx).contentText).getInt("total"))
            assertTrue(listCurves.execute(JSONObject().put("mode", "invalid"), ctx).isError)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun advancedCurveDiagramModelAndLibraryRevealFiltersCoverAllActionsExitsAndFilters() {
        val doc = advancedDoc()
        val diagram = AiAdvancedCurveDiagram.from(doc.advancedProfile!!)
        assertEquals(6, diagram.stages.size)
        assertTrue(diagram.hasMixedUnits)
        assertTrue(diagram.requiresScale)

        // Stage 1: FLOW + WATER
        assertEquals("3 mL/s", diagram.targetLabel(diagram.stages[0], english = false))
        assertEquals("20 mL", diagram.exitLabel(diagram.stages[0], english = false))
        // Stage 2: BLOOM + TIME
        assertEquals("闷蒸", diagram.targetLabel(diagram.stages[1], english = false))
        assertEquals("Bloom", diagram.targetLabel(diagram.stages[1], english = true))
        assertEquals("18 s", diagram.exitLabel(diagram.stages[1], english = false))
        assertNull(diagram.targetFraction(diagram.stages[1]))
        // Stage 3: PRESSURE_CONSTANT + WEIGHT
        assertEquals("3.5 bar", diagram.targetLabel(diagram.stages[2], english = false))
        assertEquals("达 1.5 g", diagram.exitLabel(diagram.stages[2], english = false))
        assertEquals("at 1.5 g", diagram.exitLabel(diagram.stages[2], english = true))
        // Stage 4: PRESSURE_FOLLOW + WEIGHT
        assertEquals("跟随 8.5 bar", diagram.targetLabel(diagram.stages[3], english = false))
        assertEquals("Follow 8.5 bar", diagram.targetLabel(diagram.stages[3], english = true))
        assertNotNull(diagram.targetFraction(diagram.stages[3]))

        // CurveSearch.filtersToReveal clears mismatched category/customOnly/query for built-in adv-preset-*
        val preset = builtInAdvancedPresetItem()
        val revealedPreset = CurveSearch.filtersToReveal(
            item = preset,
            category = CurveCategoryFilter.DARK,
            query = "unrelated",
            customOnly = true,
        )
        assertEquals(CurveCategoryFilter.ALL, revealedPreset.category)
        assertEquals("", revealedPreset.query)
        assertFalse(revealedPreset.customOnly)

        // Custom advanced curve keeps customOnly=true when revealing from mismatched SEQUENCE filter
        val customItem = CurveLibraryItem(doc.id, doc.name, doc.category ?: "浅烘", "", null, customDocument = doc)
        val revealedCustom = CurveSearch.filtersToReveal(
            item = customItem,
            category = CurveCategoryFilter.SEQUENCE,
            query = "other",
            customOnly = true,
        )
        assertEquals(CurveCategoryFilter.ALL, revealedCustom.category)
        assertEquals("", revealedCustom.query)
        assertTrue(revealedCustom.customOnly)

        // System prompt includes core advanced-curve routing and hardware limits
        val sys = AiChatPolicy.SYSTEM
        assertTrue(sys.contains("Advanced Curves (schema 4, 1–20 stages"))
        assertTrue(sys.contains("single fixed brew temp"))
        assertTrue(sys.contains("500 mL safety water cap"))
        assertTrue(sys.contains("never silently downgrade"))
    }
}
