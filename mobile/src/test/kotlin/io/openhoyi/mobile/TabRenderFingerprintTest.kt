package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.session.ExtractionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class TabRenderFingerprintTest {
    private class MemoryInventoryStorage : InventoryStorage {
        private var data: ByteArray? = null
        override fun read(): ByteArray? = data
        override fun write(bytes: ByteArray) { data = bytes }
    }

    private class MemoryTextStorage(private var data: String? = null) :
        BeanMetadataStore.Storage, BrewJournal.Storage, CurveUsageLedger.Storage, ShotHistory.Storage {
        override fun read(): String = data.orEmpty()
        override fun write(value: String) { data = value }
    }

    private class NullableMemoryTextStorage(private var data: String? = null) :
        BeanMetadataStore.Storage, BrewJournal.Storage {
        override fun read(): String? = data
        override fun write(value: String) { data = value }
    }

    @Test fun beanInventoryRevisionAdvancesOnEveryMutationAndIgnoresIdempotentReplay() {
        val inventory = BeanInventory(MemoryInventoryStorage(), clock = { 1000L })
        assertEquals(0L, inventory.revision)

        val batch = BeanBatch(
            id = "batch-1",
            bean = Bean(id = "bean-1", name = "Ethiopia Yirgacheffe"),
            initialMg = 250_000L,
            purchasedOn = LocalDate.of(2026, 12, 1),
            roastedOn = LocalDate.of(2026, 12, 10),
            openedOn = null,
        )
        inventory.addBatch("ev-add-1", batch)
        assertEquals(1L, inventory.revision)

        // Idempotent replay with same eventId must not bump revision.
        inventory.addBatch("ev-add-1", batch)
        assertEquals(1L, inventory.revision)

        inventory.consume("ev-consume-1", "batch-1", 18_000L)
        assertEquals(2L, inventory.revision)

        inventory.adjust("ev-adjust-1", "batch-1", -2_000L, reason = "purge")
        assertEquals(3L, inventory.revision)
    }

    @Test fun beanMetadataStoreRevisionAdvancesOnBeanAndBatchMutations() {
        val store = BeanMetadataStore(NullableMemoryTextStorage(), clock = { 2000L })
        assertEquals(0L, store.revision)

        store.setFlavor("bean-1", "Jasmine, Bergamot")
        assertEquals(1L, store.revision)
        // No-op write with identical value does not bump revision.
        store.setFlavor("bean-1", "Jasmine, Bergamot")
        assertEquals(1L, store.revision)

        store.setDisplayName("bean-1", "Washed Yirgacheffe")
        assertEquals(2L, store.revision)

        store.setDefaultCurveId("bean-1", "factory-v3-001")
        assertEquals(3L, store.revision)

        store.setArchived("batch-1", true)
        assertEquals(4L, store.revision)

        store.setOpenedOn("batch-1", LocalDate.of(2026, 12, 20))
        assertEquals(5L, store.revision)

        store.setRemark("batch-1", "Great bloom")
        assertEquals(6L, store.revision)
    }

    @Test fun journalHistoryAndUsageLedgerRevisionsAdvanceOnRealChanges() {
        val journal = BrewJournal(NullableMemoryTextStorage())
        assertEquals(0L, journal.revision)
        val obs = BrewJournal.Observation(
            id = "shot-1",
            curveId = "factory-v3-001",
            startedAtMs = 10_000L,
            endedAtMs = 40_000L,
            elapsedMs = 30_000L,
            status = "ENDED",
            reason = null,
            weightHundredthsGram = 3600,
        )
        journal.observe(obs)
        assertEquals(1L, journal.revision)
        journal.edit("shot-1", BrewJournal.Notes(beanId = "bean-1", beanName = "Ethiopia", taste = "sweet"))
        assertEquals(2L, journal.revision)
        assertTrue(journal.delete("shot-1"))
        assertEquals(3L, journal.revision)

        val history = ShotHistory(MemoryTextStorage(), now = { 20_000L }, newId = { "hist-1" })
        val rev0 = history.revision
        history.begin("factory-v3-001", atMs = 20_000L, slot = 7)
        assertTrue(history.revision > rev0)
        val rev1 = history.revision
        history.transition(ExtractionState.ENDED_OBSERVED, null, 3600, atMs = 50_000L)
        assertTrue(history.revision > rev1)
        val rev2 = history.revision
        assertTrue(history.delete("hist-1"))
        assertTrue(history.revision > rev2)

        val usage = CurveUsageLedger(MemoryTextStorage())
        assertEquals(0L, usage.revision)
        assertTrue(usage.record("shot-1", "factory-v3-001", 10_000L))
        assertEquals(1L, usage.revision)
        assertFalse(usage.record("shot-1", "factory-v3-001", 10_000L))
        assertEquals(1L, usage.revision)
    }

    @Test fun beanTabFingerprintSkipsUnchangedWarmResumeAndInvalidatesOnAnyChange() {
        val base = TabRenderFingerprint.BeanTab(
            inventoryAvailable = true,
            inventoryRevision = 3L,
            metadataRevision = 5L,
            journalRevision = 2L,
            libraryRevision = 10L,
            showArchived = false,
            selectedBatchId = "batch-1",
            todayEpochDay = 20800L,
            studio = true,
            localeTag = "zh-CN",
            fontScale = 1.0f,
            uiMode = 16,
        )

        assertFalse(TabRenderFingerprint.shouldSkipResumeRender(hasRenderedView = false, lastRendered = base, current = base))
        assertFalse(TabRenderFingerprint.shouldSkipResumeRender(hasRenderedView = true, lastRendered = null, current = base))
        assertTrue(TabRenderFingerprint.shouldSkipResumeRender(hasRenderedView = true, lastRendered = base, current = base.copy()))

        // Every single relevant data/state/config mutation must invalidate and force refresh.
        val mutations = listOf(
            base.copy(inventoryAvailable = false),
            base.copy(inventoryRevision = 4L),
            base.copy(metadataRevision = 6L),
            base.copy(journalRevision = 3L),
            base.copy(libraryRevision = 11L),
            base.copy(showArchived = true),
            base.copy(selectedBatchId = "batch-2"),
            base.copy(todayEpochDay = 20801L),
            base.copy(studio = false),
            base.copy(localeTag = "en-US"),
            base.copy(fontScale = 1.15f),
            base.copy(uiMode = 32),
            base.copy(defaultBeanId = "bean-1"),
            base.copy(defaultBeanDoseMg = 18_500L),
        )
        mutations.forEach { changed ->
            assertFalse("Must invalidate on change: $changed",
                TabRenderFingerprint.shouldSkipResumeRender(true, base, changed))
        }
    }

    @Test fun curveAndHistoryFingerprintsSkipWarmResumeAndInvalidateOnMutations() {
        val curveBase = TabRenderFingerprint.CurveTab(
            libraryRevision = 7L,
            customCurvesAvailable = true,
            sequencesAvailable = true,
            curveUsageRevision = 4L,
            category = CurveCategoryFilter.ALL,
            sortMode = CurveSortMode.RECENT,
            customOnly = false,
            query = "",
            selectedCurveId = "factory-v3-001",
            detailVisible = true,
            detailRequested = false,
            localeTag = "zh-CN",
            fontScale = 1.0f,
            uiMode = 16,
        )
        assertTrue(TabRenderFingerprint.shouldSkipResumeRender(true, curveBase, curveBase.copy()))
        listOf(
            curveBase.copy(libraryRevision = 8L),
            curveBase.copy(curveUsageRevision = 5L),
            curveBase.copy(category = CurveCategoryFilter.LIGHT),
            curveBase.copy(sortMode = CurveSortMode.MOST_USED),
            curveBase.copy(customOnly = true),
            curveBase.copy(query = "gesha"),
            curveBase.copy(selectedCurveId = "factory-v3-002"),
            curveBase.copy(localeTag = "en-US"),
            curveBase.copy(fontScale = 1.25f),
        ).forEach { changed ->
            assertFalse("CurveTab must invalidate on change: $changed",
                TabRenderFingerprint.shouldSkipResumeRender(true, curveBase, changed))
        }

        val historyBase = TabRenderFingerprint.HistoryTab(
            showJournal = false,
            historyAvailable = true,
            historyRevision = 12L,
            journalAvailable = true,
            journalRevision = 9L,
            beanMetadataRevision = 3L,
            libraryRevision = 7L,
            searchQuery = "",
            filterBeanId = null,
            filterCurveId = null,
            filterNotesOnly = false,
            selectedId = "shot-1",
            localeTag = "zh-CN",
            fontScale = 1.0f,
            uiMode = 16,
        )
        assertTrue(TabRenderFingerprint.shouldSkipResumeRender(true, historyBase, historyBase.copy()))
        listOf(
            historyBase.copy(showJournal = true),
            historyBase.copy(historyRevision = 13L),
            historyBase.copy(journalRevision = 10L),
            historyBase.copy(beanMetadataRevision = 4L),
            historyBase.copy(libraryRevision = 8L),
            historyBase.copy(searchQuery = "washed"),
            historyBase.copy(filterBeanId = "bean-1"),
            historyBase.copy(filterCurveId = "factory-v3-001"),
            historyBase.copy(filterNotesOnly = true),
            historyBase.copy(selectedId = "shot-2"),
            historyBase.copy(uiMode = 32),
        ).forEach { changed ->
            assertFalse("HistoryTab must invalidate on change: $changed",
                TabRenderFingerprint.shouldSkipResumeRender(true, historyBase, changed))
        }
    }
}
