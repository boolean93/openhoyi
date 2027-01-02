package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurveLibraryFilterAndOrderingTest {
    private class MemoryGroupStorage(var raw: String? = null) : CurveGroupStore.Storage {
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
        override fun delete() { raw = null }
    }

    private fun factoryItem(id: String, name: String, rawCategory: String, tips: String = ""): CurveLibraryItem {
        val fc = FactoryCurve(
            id = id,
            category = rawCategory,
            name = name,
            tips = tips,
            iconPath = "",
            flowMl = 60,
            weightTenthsGram = 360,
            weightCompensationTenthsGram = 0,
            preinfusionSeconds = 0,
            temperatureC = 93,
            pressureLogic = true,
            variableFlowLogic = false,
            segmentCount = 1,
            targets = listOf(90, 0, 0, 0),
            segmentFlowMl = listOf(60, 0, 0, 0),
            firstDurationSeconds = 0,
        )
        return CurveLibraryItem(id, name, CurveLibrary.categoryName(rawCategory), "", null, factoryCurve = fc)
    }

    private fun customItem(id: String, name: String, category: String? = null, advanced: Boolean = false): CurveLibraryItem {
        val doc = if (advanced) {
            val adv = AdvancedCurveProfile(
                stages = listOf(
                    AdvancedCurveProfile.Stage(
                        name = "主萃",
                        action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                        targetTenths = 90,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 3600,
                    ),
                ),
            )
            CustomCurveDocument(
                id = id,
                name = name,
                temperatureC = 93,
                targetHundredthsGram = 3600,
                controlMode = CustomCurveDocument.ControlMode.PRESSURE,
                stages = adv.legacySummaryStages(),
                totalWaterLimitMl = adv.totalSafetyWaterBudgetMl,
                configuration = null,
                category = category,
                advancedProfile = adv,
            )
        } else {
            CustomCurveDocument(
                id = id,
                name = name,
                temperatureC = 93,
                targetHundredthsGram = 3600,
                controlMode = CustomCurveDocument.ControlMode.PRESSURE,
                stages = listOf(CustomCurveDocument.Stage(90, 600)),
                category = category,
            )
        }
        return CurveLibraryItem(id, name, category ?: "local-draft", "", null, customDocument = doc)
    }

    private fun builtInAdvancedItem(): CurveLibraryItem {
        val spec = AdvancedCurveCatalog.templates().first { it.id == AdvancedCurveCatalog.ID_BLOOMING }
        val doc = AdvancedCurveCatalog.toDocument(spec, "浅烘长闷蒸 Blooming")
        return CurveLibraryItem(doc.id, doc.name, doc.category ?: "浅烘", "", null, customDocument = doc)
    }

    private fun builtInSequenceItem(preset: CurveSequenceCatalog.Preset, name: String): CurveLibraryItem {
        val doc = CurveSequenceDocument(
            id = preset.id,
            name = name,
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = preset.config,
        )
        return CurveLibraryItem(doc.id, doc.name, CurveCategoryFilter.SEQUENCE.legacyKey, "", null, sequenceDocument = doc)
    }

    @Test
    fun orthogonalFiltersExcludeBuiltInAdvancedFromCustomAndMapBuiltInSequenceRoasts() {
        val factoryDark = factoryItem("factory-v3-001", "浓醇深烘", "dark", tips = "巧克力尾韵")
        val advBuiltInLight = builtInAdvancedItem()
        val customAdvLight = customItem(CustomCurveDocument.newId(), "瑰夏液重", category = "浅烘", advanced = true)
        val customUncat = customItem(CustomCurveDocument.newId(), "随手自建", category = null, advanced = false)
        val seqLight = builtInSequenceItem(CurveSequenceCatalog.Preset.LIGHT_FIVE, "浅烘五段手冲")
        val seqDark = builtInSequenceItem(CurveSequenceCatalog.Preset.DARK_GENTLE, "深烘四段手冲")
        val all = listOf(factoryDark, advBuiltInLight, customAdvLight, customUncat, seqLight, seqDark)

        // Custom-only MUST exclude built-in advanced preset adv-preset-*.
        assertFalse(CurveTaxonomy.isUserCustom(advBuiltInLight))
        assertTrue(CurveTaxonomy.isUserCustom(customAdvLight))
        val customOnly = CurveSearch.filter(all, CurveLibraryFilterState(source = CurveSourceFilter.CUSTOM), "")
        assertEquals(setOf(customAdvLight.id, customUncat.id), customOnly.map { it.id }.toSet())

        // Built-in only includes factory + adv-preset + built-in sequences.
        val builtInOnly = CurveSearch.filter(all, CurveLibraryFilterState(source = CurveSourceFilter.BUILTIN), "")
        assertEquals(setOf(factoryDark.id, advBuiltInLight.id, seqLight.id, seqDark.id), builtInOnly.map { it.id }.toSet())

        // Advanced type matches both built-in advanced preset and custom advanced curve.
        val advItems = CurveSearch.filter(all, CurveLibraryFilterState(type = CurveTypeFilter.ADVANCED), "")
        assertEquals(setOf(advBuiltInLight.id, customAdvLight.id), advItems.map { it.id }.toSet())

        // Roast LIGHT matches built-in pour-over sequence, built-in advanced preset, and custom light curve!
        val lightItems = CurveSearch.filter(all, CurveLibraryFilterState(roasts = setOf(CurveRoastFilter.LIGHT)), "")
        assertEquals(setOf(advBuiltInLight.id, customAdvLight.id, seqLight.id), lightItems.map { it.id }.toSet())

        // Uncategorized roast matches uncategorized user draft!
        val uncatItems = CurveSearch.filter(all, CurveLibraryFilterState(roasts = setOf(CurveRoastFilter.UNCATEGORIZED)), "")
        assertEquals(listOf(customUncat.id), uncatItems.map { it.id })

        // Orthogonal combo: Custom + Advanced + Light.
        val combo = CurveSearch.filter(
            all,
            CurveLibraryFilterState(
                source = CurveSourceFilter.CUSTOM,
                type = CurveTypeFilter.ADVANCED,
                roasts = setOf(CurveRoastFilter.LIGHT),
            ),
            "",
        )
        assertEquals(listOf(customAdvLight.id), combo.map { it.id })
    }

    @Test
    fun railShortcutsHighlightInPlaceWithoutExtraTagStripAndExpandedSearchMatchesNotesAndGroups() {
        val store = CurveGroupStore(MemoryGroupStorage())
        val factoryDark = factoryItem("factory-v3-001", "传统意式", "dark", tips = "厚重焦糖奶咖基底")
        val customLight = customItem(CustomCurveDocument.newId(), "花魁实验", category = "浅烘", advanced = true)
        val gMorning = store.createGroup("早八奶咖", listOf(factoryDark.id))
        val all = listOf(factoryDark, customLight)

        // Single rail shortcut produces activeRailShortcut != null and extraFilterCount == 0 (no duplicate tag strip!).
        val darkState = CurveLibraryFilterState().toggleRailShortcut(CurveRailShortcut.DARK)
        assertEquals(CurveRailShortcut.DARK, darkState.activeRailShortcut)
        assertEquals(0, darkState.extraFilterCount)
        // Tapping same shortcut again toggles back to All.
        val backToAll = darkState.toggleRailShortcut(CurveRailShortcut.DARK)
        assertTrue(backToAll.isAllPure)
        assertNull(backToAll.activeRailShortcut)

        // Combining group + filter produces extraFilterCount > 0.
        val comboState = CurveLibraryFilterState().selectGroup(gMorning.id).withSource(CurveSourceFilter.BUILTIN)
        assertNull(comboState.activeRailShortcut)
        assertEquals(1, comboState.extraFilterCount)

        // Expanded search matches group name and factory tips notes.
        assertEquals(listOf(factoryDark.id), CurveSearch.filter(all, CurveLibraryFilterState(), "早八", store).map { it.id })
        assertEquals(listOf(factoryDark.id), CurveSearch.filter(all, CurveLibraryFilterState(), "焦糖", store).map { it.id })
        assertEquals(listOf(customLight.id), CurveSearch.filter(all, CurveLibraryFilterState(), "浅烘", store).map { it.id })

        // revealItem clears conflicting group/source/query so AI deep links and saved curves stay visible.
        val (revealed, revealedQuery) = comboState.revealItem(customLight, "早八", store)
        assertNull(revealed.activeGroupId)
        assertEquals(CurveSourceFilter.ALL, revealed.source)
        assertEquals("", revealedQuery)
    }

    @Test
    fun sortLibraryPrioritizesUnbrewedCustomNewestFirstAndRespectsManualOrderInGroups() {
        var rawLedger = ""
        val ledger = CurveUsageLedger(object : CurveUsageLedger.Storage {
            override fun read(): String = rawLedger
            override fun write(value: String) { rawLedger = value }
        })
        val brewedFactory = factoryItem("factory-v3-010", "B 常用工厂", "medium")
        val unbrewedFactoryA = factoryItem("factory-v3-002", "A 工厂", "dark")
        val unbrewedFactoryZ = factoryItem("factory-v3-001", "Z 工厂", "dark")
        val olderCustom = customItem("draft-ffffffff-0000-4000-8000-000000000001", "老自建")
        val newerCustom = customItem("draft-00000000-0000-4000-8000-000000000002", "新自建")
        ledger.record("shot-1", brewedFactory.id, 1_000L)

        val all = listOf(unbrewedFactoryZ, olderCustom, brewedFactory, unbrewedFactoryA, newerCustom)
        val insertionOrder = mapOf(olderCustom.id to 0, newerCustom.id to 1)

        // RECENT: brewed first, then unbrewed user custom newest-first (NOT random UUID!), then built-in by name.
        val recentSorted = CurveOrdering.sortLibrary(
            items = all,
            mode = CurveSortMode.RECENT,
            ledger = ledger,
            customInsertionOrder = insertionOrder,
        )
        assertEquals(
            listOf(brewedFactory.id, newerCustom.id, olderCustom.id, unbrewedFactoryA.id, unbrewedFactoryZ.id),
            recentSorted.map { it.id },
        )

        // MANUAL inside a group obeys exact manualOrder.
        val manualOrder = listOf(unbrewedFactoryZ.id, olderCustom.id, brewedFactory.id)
        val manualSorted = CurveOrdering.sortLibrary(
            items = listOf(brewedFactory, unbrewedFactoryZ, olderCustom),
            mode = CurveSortMode.MANUAL,
            ledger = ledger,
            manualOrder = manualOrder,
        )
        assertEquals(manualOrder, manualSorted.map { it.id })
    }

    private fun customSequenceItem(id: String, name: String): CurveLibraryItem {
        val doc = CurveSequenceDocument(
            id = id,
            name = name,
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceCatalog.Preset.LIGHT_FIVE.config,
        )
        return CurveLibraryItem(doc.id, doc.name, CurveCategoryFilter.SEQUENCE.legacyKey, "", null, sequenceDocument = doc)
    }

    @Test
    fun customRecencyScoresInterleaveNewestEspressoAndPourOverSymmetrically() {
        val oldEspresso = customItem("draft-00000000-0000-4000-8000-000000000011", "A Old Espresso")
        val newEspresso = customItem("draft-00000000-0000-4000-8000-000000000012", "B New Espresso")
        val oldSeq = customSequenceItem("seq-00000000-0000-4000-8000-000000000021", "A Old Pour")
        val newSeq = customSequenceItem("seq-00000000-0000-4000-8000-000000000022", "C New Pour")

        val scores = CurveOrdering.customRecencyScores(
            customCurveIds = listOf(oldEspresso.id, newEspresso.id),
            sequenceIds = listOf(oldSeq.id, newSeq.id),
        )
        // Newest from both stores share top score (0), beating older items (-1) from the other store.
        val sorted = CurveOrdering.sortLibrary(
            items = listOf(oldSeq, oldEspresso, newSeq, newEspresso),
            mode = CurveSortMode.RECENT,
            ledger = null,
            customInsertionOrder = scores,
        )
        assertEquals(
            listOf(newEspresso.id, newSeq.id, oldEspresso.id, oldSeq.id),
            sorted.map { it.id },
        )
    }
}
