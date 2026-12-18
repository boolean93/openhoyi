package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.session.ExtractionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BeanCurveHistoryLoopTest {
    @get:Rule val temp = TemporaryFolder()

    private class MemInventoryStorage : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
    }

    private class MemPrepStorage : BeanPreparation.Storage {
        var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
    }

    private class MemHistoryStorage : ShotHistory.Storage {
        var raw: String = ""
        override fun read(): String = raw
        override fun write(value: String) { raw = value }
    }

    private class MemJournalStorage : BrewJournal.Storage {
        var raw: String? = null
        override fun read(): String? = raw
        override fun write(value: String) { raw = value }
    }

    @Test
    fun selectAndConfirmValidatesBalanceWithoutUpfrontDeductionAndDeductsOnlyOnEndedExtraction() {
        val inventory = BeanInventory(MemInventoryStorage())
        val bean = Bean("bean-1", "Geisha")
        inventory.addBatch("add-1", BeanBatch("batch-1", bean, 20_000L, null, null, null))

        val prepStorage = MemPrepStorage()
        val prep = BeanPreparation(prepStorage)

        assertThrows(IllegalArgumentException::class.java) {
            prep.selectAndConfirm("ev-too-big", "batch-1", "bean-1", "Geisha", 25_000L, inventory)
        }
        assertNull(prep.current())
        assertEquals(20_000L, inventory.batches().single().balanceMg)

        val prepared = prep.selectAndConfirm("ev-ok", "batch-1", "bean-1", "Geisha", 18_000L, inventory)
        assertTrue(prepared.deductOnBrew)
        assertTrue(prepared.isReadyForBrew)
        assertFalse(prepared.confirmed)
        assertFalse(prepared.stockDeducted)
        assertEquals(18_000L, prepared.amountMg)
        // Preparing does not deduct inventory upfront.
        assertEquals(20_000L, inventory.batches().single().balanceMg)

        // Stock is deducted only once a real extraction reaches ENDED.
        val journal = BrewJournal(MemJournalStorage())
        prep.claim("shot-loop-1")
        journal.observe(
            BrewJournal.Observation(
                id = "shot-loop-1",
                curveId = "factory-v3-001",
                startedAtMs = 1_700_000_000_000L,
                endedAtMs = 1_700_000_028_000L,
                elapsedMs = 28_000L,
                status = "ENDED",
                reason = null,
                weightHundredthsGram = 3600,
                observedMachineElapsedSeconds = 28,
                timingEvidenceVersion = 1,
                machineTimingInterrupted = false,
            ),
        )
        val report = prep.settlePending(journal, inventory) {
            BeanPreparation.ShotEvidence(
                status = ShotHistory.Status.ENDED,
                curveId = "factory-v3-001",
                slot = 7,
                observedRunning = true,
                observedMachineElapsedSeconds = 28,
                endedAtMs = 1_700_000_028_000L,
                points = (0..28).map { sec -> ShotPoint(sec * 1000L, 90, 20, sec * 25, 9300, null, brewing = true) },
            )
        }
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED, report.outcome)
        assertEquals(2_000L, inventory.batches().single().balanceMg)
    }

    @Test
    fun shotHistoryAndJournalDeleteCompletedShotButRefuseActiveShot() {
        val histStorage = MemHistoryStorage()
        val history = ShotHistory(histStorage, now = { 1_700_000_000_000L })
        val shotId = history.begin("factory-v3-001", atMs = 1_700_000_000_000L, slot = 7)
        assertTrue(history.isActive(shotId))
        assertFalse(history.delete(shotId))

        history.transition(ExtractionState.ENDED_OBSERVED, null, 3600, atMs = 1_700_000_030_000L)
        assertFalse(history.isActive(shotId))
        val entry = history.entries.single()

        val journalStorage = MemJournalStorage()
        val journal = BrewJournal(journalStorage)
        journal.observe(entry.journalObservation())
        assertEquals(1, journal.entries().size)

        val samplesDir = temp.newFolder("samples")
        val samples = ShotSamplesStore(samplesDir)
        samples.save(shotId, listOf(ShotPoint(1000L, 90, 20, 100, 9300, 100, 10, true, 0)))
        assertEquals(1, samples.load(shotId).size)

        assertTrue(history.delete(shotId))
        assertTrue(history.entries.isEmpty())
        assertTrue(journal.delete(shotId))
        assertTrue(journal.entries().isEmpty())
        samples.delete(shotId)
        assertTrue(samples.load(shotId).isEmpty())

        // Reopen stores to verify persistence & checksum integrity.
        assertTrue(ShotHistory(histStorage).entries.isEmpty())
        assertTrue(BrewJournal(journalStorage).entries().isEmpty())
    }

    @Test
    fun shotHistoryDeleteRefusesWhenUnrecognizedRowsExist() {
        val histStorage = MemHistoryStorage()
        val history = ShotHistory(histStorage, now = { 1_700_000_000_000L })
        val shotId = history.begin("factory-v3-001", atMs = 1_700_000_000_000L, slot = 7)
        history.transition(ExtractionState.ENDED_OBSERVED, null, 3600, atMs = 1_700_000_030_000L)
        histStorage.raw += "future-unrecognized-row\tbad\n"
        val snapshotBefore = histStorage.raw

        val reopened = ShotHistory(histStorage, now = { 1_700_000_000_000L })
        assertTrue(reopened.contains(shotId))
        assertThrows(IllegalStateException::class.java) {
            reopened.delete(shotId)
        }
        assertEquals(snapshotBefore, histStorage.raw)
    }

    @Test
    fun beanMetadataOpenedOnClearPersistsDistinctFromUnset() {
        var raw: String? = null
        val storage = object : BeanMetadataStore.Storage {
            override fun read(): String? = raw
            override fun write(value: String) { raw = value }
        }
        val store = BeanMetadataStore(storage)
        assertFalse(store.isOpenedOnCleared("batch-1"))
        assertNull(store.openedOnOf("batch-1"))

        store.setOpenedOn("batch-1", null)
        assertTrue(store.isOpenedOnCleared("batch-1"))
        assertNull(store.openedOnOf("batch-1"))

        val reloaded = BeanMetadataStore(storage)
        assertTrue(reloaded.isOpenedOnCleared("batch-1"))
        assertNull(reloaded.openedOnOf("batch-1"))

        val date = java.time.LocalDate.of(2026, 12, 15)
        reloaded.setOpenedOn("batch-1", date)
        assertFalse(reloaded.isOpenedOnCleared("batch-1"))
        assertEquals(date, reloaded.openedOnOf("batch-1"))
    }

    @Test
    fun historyRowTasteSummaryTrimsAndHandlesBlankNotes() {
        assertNull(historyRowTasteSummary(null))
        assertNull(historyRowTasteSummary(BrewJournal.Notes(taste = "")))
        assertNull(historyRowTasteSummary(BrewJournal.Notes(taste = "   \n\t ")))
        assertEquals("甜感高、花香", historyRowTasteSummary(BrewJournal.Notes(taste = "  甜感高、花香  ")))
    }
}
