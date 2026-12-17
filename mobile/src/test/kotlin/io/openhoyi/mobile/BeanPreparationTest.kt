package io.openhoyi.mobile

import io.openhoyi.bean.*
import org.junit.Assert.*
import org.junit.Test

class BeanPreparationTest {
    private class Memory : BeanPreparation.Storage {
        var value: String? = null
        var fail = false
        var writes = 0
        var failOn = Int.MAX_VALUE
        override fun read() = value
        override fun write(value: String) { writes++; check(!fail && writes!=failOn); this.value = value }
    }
    private fun inventory(): BeanInventory = BeanInventory(object : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
    }).also { it.addBatch("purchase",BeanBatch("batch",Bean("bean","Coffee"),100_000)) }

    @Test fun failedInitialJournalObservationCannotReassignDispatchedDoseAfterRestart() {
        val memory = Memory()
        val stock = inventory()
        var prep = BeanPreparation(memory)
        prep.select("dose-1", "batch", "bean", "Coffee", 18_000)
        prep.confirm(stock)
        prep.claim("shot-1") // Required durable boundary before start dispatch.
        var journalText: String? = null
        var journalFailed = true
        val journal = BrewJournal(object : BrewJournal.Storage {
            override fun read() = journalText
            override fun write(value: String) { check(!journalFailed); journalText = value }
        })
        assertThrows(IllegalStateException::class.java) {
            journal.observe(BrewJournal.Observation("shot-1", "curve", 100, null, null, "STARTING", null, null))
        }
        prep = BeanPreparation(memory)
        assertEquals("shot-1", prep.current()!!.shotId)
        assertNull(prep.claim("shot-2"))
        journalFailed = false
        journal.observe(BrewJournal.Observation("shot-1", "curve", 100, 200, 100, "ENDED", null, 3500))
        prep.associatePending(journal, stock)
        assertEquals(18_000L, journal.find("shot-1")!!.notes.doseMg)
        assertEquals(82_000L, stock.batches().single().balanceMg)
    }

    @Test fun knownUnsentClaimCanBeReassignedWithoutConsumingAnotherDose() {
        val memory=Memory(); val stock=inventory(); var prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000)
        prep.confirm(stock)
        prep.claim("rejected")
        prep.releaseUnsentClaim("different-shot")
        assertEquals("rejected",prep.current()!!.shotId)
        memory.fail=true
        assertThrows(IllegalStateException::class.java) { prep.releaseUnsentClaim("rejected") }
        assertEquals("rejected",BeanPreparation(memory).current()!!.shotId)
        memory.fail=false
        prep.releaseUnsentClaim("rejected")
        prep=BeanPreparation(memory)
        assertNull(prep.current()!!.shotId)
        assertEquals(18_000,prep.verifyConfirmed(stock).amountMg)
        assertEquals("dose-1",prep.claim("started")!!.eventId)
        prep.markAssociated("started")
        prep.releaseUnsentClaim("started")
        assertEquals("started",prep.current()!!.shotId)
        assertEquals(82_000,stock.batches().single().balanceMg)
        assertEquals(1,stock.events().count {it.kind==InventoryEventKind.CONSUME})
    }

    @Test fun restoringAnUnsentClaimUsesHistoryWithoutAttributingOrConsumingAgain() {
        val memory = Memory()
        val stock = inventory()
        val prep = BeanPreparation(memory)
        prep.select("dose-1", "batch", "bean", "Coffee", 18_000)
        prep.confirm(stock)
        prep.claim("blocked")
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })
        journal.observe(BrewJournal.Observation("blocked", "curve", 100, null, null, "STARTING", null, null))
        prep.associatePending(journal, stock)
        assertEquals("blocked", prep.current()!!.shotId)
        assertFalse(prep.current()!!.associated)
        assertNull(journal.find("blocked")!!.notes.doseMg)
        journal.observe(BrewJournal.Observation("blocked", "curve", 100, 110, 10, "NOT_STARTED", null, null))
        memory.fail = true
        assertThrows(IllegalStateException::class.java) { prep.associatePending(journal, stock) }
        memory.fail = false
        val restored = BeanPreparation(memory)
        restored.associatePending(journal, stock)
        assertNull(restored.current()!!.shotId)
        assertNull(journal.find("blocked")!!.notes.doseMg)
        assertEquals(82_000L, stock.batches().single().balanceMg)
    }

    @Test fun selectionAndCancellationDoNotConsumeStock() {
        val memory=Memory(); val stock=inventory(); val prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000)
        assertEquals(100_000,stock.batches().single().balanceMg)
        prep.cancel()
        assertNull(prep.current())
        assertEquals(100_000,stock.batches().single().balanceMg)
    }
    @Test fun retryAfterPreparationSaveFailureCannotConsumeTwice() {
        val memory=Memory(); val stock=inventory(); var prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000)
        memory.failOn=3
        try { prep.confirm(stock); fail() } catch (_:IllegalStateException) { }
        assertEquals(82_000,stock.batches().single().balanceMg)
        memory.failOn=Int.MAX_VALUE; prep=BeanPreparation(memory)
        prep.confirm(stock); prep.confirm(stock)
        assertEquals(82_000,stock.batches().single().balanceMg)
        assertTrue(prep.current()!!.confirmed)
        val claimed=prep.claim("shot-1")!!
        assertEquals("shot-1",claimed.shotId)
        assertNull(prep.claim("shot-2"))
        assertEquals(claimed,prep.claim("shot-1"))
    }
    @Test fun failedStockCommitDoesNotConfirmPreparation() {
        val prep=BeanPreparation(Memory()); val stock=inventory()
        prep.select("dose-1","batch","bean","Coffee",101_000)
        try { prep.confirm(stock); fail() } catch (_:IllegalArgumentException) { }
        assertFalse(prep.current()!!.confirmed)
        assertEquals(100_000,stock.batches().single().balanceMg)
    }
    @Test fun cannotAbandonAnAmbiguousConsumptionOrReuseItsId() {
        val memory=Memory(); val stock=inventory(); val prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000)
        memory.failOn=3
        try { prep.confirm(stock); fail() } catch (_:IllegalStateException) { }
        memory.failOn=Int.MAX_VALUE
        try { prep.cancel(); fail() } catch (_:IllegalStateException) { }
        try { prep.select("dose-2","batch","bean","Coffee",17_000); fail() } catch (_:IllegalStateException) { }
        assertEquals(82_000,stock.batches().single().balanceMg)
    }
    @Test fun failedIntentSaveStopsBeforeInventoryAndExplicitDiscardKeepsConsumption() {
        val memory=Memory(); val stock=inventory(); val prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000)
        memory.fail=true
        try {prep.confirm(stock);fail()} catch (_:IllegalStateException) {}
        assertEquals(100_000,stock.batches().single().balanceMg)
        memory.fail=false;prep.confirm(stock);prep.discard(stock)
        assertNull(prep.current())
        assertEquals(82_000,stock.batches().single().balanceMg)
        try {prep.select("dose-1","batch","bean","Coffee",18_000);fail()} catch (_:IllegalArgumentException) {}
    }
    @Test fun corruptPreparationIsNotOverwrittenOrRebuilt() {
        val memory=Memory(); memory.value="damaged"
        try {BeanPreparation(memory);fail()} catch (_:IllegalStateException) {}
        assertEquals("damaged",memory.value)
        assertEquals(0,memory.writes)
    }
    @Test fun pendingJournalAssociationCannotBeReplacedByTheNextDose() {
        val memory=Memory();val stock=inventory();var prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000);prep.confirm(stock);prep.claim("shot-1")
        prep=BeanPreparation(memory)
        try {prep.select("dose-2","batch","bean","Coffee",17_000);fail()} catch (_:IllegalStateException) {}
        prep.markAssociated("shot-1")
        prep.select("dose-2","batch","bean","Coffee",17_000)
        assertEquals("dose-2",prep.current()!!.eventId)
        assertEquals(82_000,stock.batches().single().balanceMg)
    }
    @Test fun confirmedDoseMustMatchTheAuthoritativeInventoryLedger() {
        val prep=BeanPreparation(Memory());val stock=inventory()
        prep.select("dose-1","batch","bean","Coffee",18_000);prep.confirm(stock)
        try {prep.confirm(inventory());fail()} catch (_:IllegalArgumentException) {}
        assertTrue(prep.current()!!.confirmed)
        assertEquals(82_000,stock.batches().single().balanceMg)
    }
    @Test fun failedJournalWriteCanRecoverAfterRestartWithoutAnotherConsumption() {
        val memory=Memory();val stock=inventory();var prep=BeanPreparation(memory)
        prep.select("dose-1","batch","bean","Coffee",18_000);prep.confirm(stock);prep.claim("shot-1")
        val journalMemory=object:BrewJournal.Storage {
            var text:String?=null;var fail=false
            override fun read()=text
            override fun write(value:String) {check(!fail);text=value}
        }
        var journal=BrewJournal(journalMemory)
        journal.observe(BrewJournal.Observation("shot-1","curve",100,200,100,"ENDED",null,3500))
        journal.edit("shot-1",BrewJournal.Notes(taste="Sweet"))
        journalMemory.fail=true
        try {prep.associatePending(journal,stock);fail()} catch (_:IllegalStateException) {}
        assertFalse(prep.current()!!.associated)
        journalMemory.fail=false;prep=BeanPreparation(memory);journal=BrewJournal(journalMemory)
        prep.associatePending(journal,stock)
        assertTrue(prep.current()!!.associated)
        assertEquals("bean",journal.find("shot-1")!!.notes.beanId)
        assertEquals(18_000L,journal.find("shot-1")!!.notes.doseMg)
        assertEquals("Sweet",journal.find("shot-1")!!.notes.taste)
        assertEquals(82_000,stock.batches().single().balanceMg)
    }
    @Test fun passiveClaimRequiresConfirmedDoseWithinTwoHourWindow() {
        var now = 1_000_000L
        val memory = Memory(); val stock = inventory()
        val prep = BeanPreparation(memory) { now }
        prep.select("dose-1", "batch", "bean", "Coffee", 18_000)
        // Unconfirmed dose is never claimed by passive lever extraction.
        assertNull(prep.claimPassive("lever-0", now))
        prep.confirm(stock)
        assertEquals(now, prep.confirmedAtMs())
        // Clock rollback is rejected conservatively.
        assertNull(prep.claimPassive("lever-back", now - 1L))
        // Past 2-hour window is rejected conservatively.
        assertNull(prep.claimPassive("lever-expired", now + BeanPreparation.PASSIVE_CLAIM_WINDOW_MS + 1L))
        assertNull(prep.current()!!.shotId)
        // Exact boundary (2 hours) succeeds and survives persistence reload.
        val claimed = prep.claimPassive("lever-1", now + BeanPreparation.PASSIVE_CLAIM_WINDOW_MS)
        assertNotNull(claimed)
        assertEquals("lever-1", claimed!!.shotId)
        assertTrue(prep.isPassiveClaimed("lever-1"))
        val reloaded = BeanPreparation(memory) { now }
        assertEquals("lever-1", reloaded.current()!!.shotId)
        assertTrue(reloaded.isPassiveClaimed("lever-1"))
        assertEquals(now, reloaded.confirmedAtMs())
        // Cannot be claimed by a second cup.
        assertNull(reloaded.claimPassive("lever-2", now + 10_000L))
    }
    @Test fun passiveClaimWaitsDuringRunningAndReleasesOnShortManualRinse() {
        var now = 5_000_000L
        val memory = Memory(); val stock = inventory()
        val prep = BeanPreparation(memory) { now }
        prep.selectAndConfirm("dose-1", "batch", "bean", "Coffee", 18_000, stock)
        assertNotNull(prep.claimPassive("rinse-1", now + 30_000L))
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })
        // While still RUNNING, passive association waits in case end timing proves a short rinse.
        journal.observe(BrewJournal.Observation("rinse-1", ShotHistory.MANUAL_CURVE_ID, 100, null, null, "RUNNING", null, null))
        prep.associatePending(journal, stock)
        assertFalse(prep.current()!!.associated)
        assertNull(journal.find("rinse-1")!!.notes.beanId)
        // Corrected to an 8s manual rinse on end -> associatePending releases claim back to pending.
        journal.observe(BrewJournal.Observation(
            id = "rinse-1",
            curveId = ShotHistory.MANUAL_CURVE_ID,
            startedAtMs = 100,
            endedAtMs = 8100,
            elapsedMs = 8000,
            status = "ENDED",
            reason = "机器待机回报",
            weightHundredthsGram = null,
            observedMachineElapsedSeconds = 8,
            machineTimingInterrupted = false,
            timingEvidenceVersion = 1,
        ))
        prep.associatePending(journal, stock)
        assertNull(prep.current()!!.shotId)
        assertFalse(prep.current()!!.associated)
        assertFalse(prep.isPassiveClaimed("rinse-1"))
        assertNull(journal.find("rinse-1"))
        // Next real cup can claim the same confirmed dose without another stock deduction.
        assertNotNull(prep.claimPassive("real-cup", now + 60_000L))
        journal.observe(BrewJournal.Observation("real-cup", ShotHistory.MANUAL_CURVE_ID, 200, 30200, 30000, "ENDED", "机器待机回报", 3600,
            observedMachineElapsedSeconds = 30, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        prep.associatePending(journal, stock)
        assertTrue(prep.current()!!.associated)
        assertEquals("bean", journal.find("real-cup")!!.notes.beanId)
        assertEquals(18_000L, journal.find("real-cup")!!.notes.doseMg)
        assertEquals(82_000, stock.batches().single().balanceMg)
    }
    @Test fun undoPassiveAssociationClearsAutoBoundBeanAndRestoresPendingDose() {
        val now = 8_000_000L
        val memory = Memory(); val stock = inventory()
        val prep = BeanPreparation(memory) { now }
        prep.selectAndConfirm("dose-1", "batch", "bean", "Coffee", 18_500, stock)
        assertNotNull(prep.claimPassive("flush-15s", now + 10_000L))
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })
        journal.observe(BrewJournal.Observation("flush-15s", ShotHistory.MANUAL_CURVE_ID, 100, 15100, 15000, "ENDED", "机器待机回报", null,
            observedMachineElapsedSeconds = 15, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        journal.edit("flush-15s", BrewJournal.Notes(taste = "Keep note"))
        prep.associatePending(journal, stock)
        assertTrue(prep.current()!!.associated)
        assertEquals("bean", journal.find("flush-15s")!!.notes.beanId)
        assertEquals(18_500L, journal.find("flush-15s")!!.notes.doseMg)

        assertTrue(prep.undoPassiveAssociation("flush-15s", journal, stock))
        val restored = prep.current()!!
        assertTrue(restored.confirmed)
        assertNull(restored.shotId)
        assertFalse(restored.associated)
        assertFalse(prep.isPassiveClaimed("flush-15s"))
        val updatedNotes = journal.find("flush-15s")!!.notes
        assertNull(updatedNotes.beanId)
        assertNull(updatedNotes.beanName)
        assertNull(updatedNotes.doseMg)
        assertEquals("Keep note", updatedNotes.taste)
        // Stock ledger is untouched, and next shot can immediately claim it again.
        assertEquals(81_500, stock.batches().single().balanceMg)
        assertNotNull(prep.claimPassive("real-next", now + 20_000L))
    }
    @Test fun legacyPersistedDoseWithoutConfirmedTimestampIsNotSilentlyClaimedByPassiveLever() {
        val memory = Memory(); val stock = inventory()
        val prep = BeanPreparation(memory) { 10_000L }
        prep.selectAndConfirm("dose-1", "batch", "bean", "Coffee", 18_000, stock)
        // Simulate legacy v1 payload lacking confirmedAtMs / passiveClaimed.
        val root = org.json.JSONObject(memory.value!!)
        val payloadObj = org.json.JSONObject(root.getString("payload"))
        payloadObj.remove("confirmedAtMs")
        payloadObj.remove("passiveClaimed")
        val legacyPayload = payloadObj.toString()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(legacyPayload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        memory.value = org.json.JSONObject().put("version", 1).put("payload", legacyPayload).put("sha256", digest).toString()

        val legacy = BeanPreparation(memory) { 20_000L }
        assertEquals(BeanPreparation.Dose("dose-1", "batch", "bean", "Coffee", 18_000, true, true, null, false),
            legacy.verifyConfirmed(stock))
        assertNull(legacy.confirmedAtMs())
        assertNull(legacy.claimPassive("lever-legacy", 20_000L))
        // Active App extraction still claims legacy confirmed doses normally.
        assertNotNull(legacy.claim("app-shot-1"))
        assertFalse(legacy.isPassiveClaimed("app-shot-1"))
    }
    @Test fun confirmingBeanDoseRecordsMatchingDeductionTimestampInInventory() {
        val memory = Memory()
        var now = 1_765_950_612_000L
        val stock = inventory()
        val prep = BeanPreparation(memory) { now }
        prep.select("dose-ts", "batch", "bean", "Coffee", 18_000)
        // Simulate inventory write succeeding while preparation commit fails on the first attempt.
        memory.failOn = 3
        assertThrows(IllegalStateException::class.java) { prep.confirm(stock) }
        val recorded = stock.events().single { it.eventId == "dose-ts" }
        assertEquals(now, recorded.occurredAtEpochMs)

        // Retry later: inventory keeps the original deduction timestamp and preparation aligns confirmedAtMs to it.
        memory.failOn = Int.MAX_VALUE
        val originalDeductedAt = now
        now += 90_000L
        val confirmed = prep.confirm(stock)
        assertTrue(confirmed.confirmed)
        assertEquals(originalDeductedAt, stock.events().single { it.eventId == "dose-ts" }.occurredAtEpochMs)
        assertEquals(originalDeductedAt, prep.confirmedAtMs())
    }

    @Test fun beanEventTimeFormatRendersListDetailAndLegacyFallback() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val epochMs = 1_765_960_215_000L // 2025-12-17 08:30:15 UTC
        val sameYearNow = 1_765_963_815_000L // 2025-12-17 09:30:15 UTC
        val nextYearNow = 1_797_496_215_000L // 2026-12-17 08:30:15 UTC
        assertEquals("12-17 08:30", BeanEventTimeFormat.formatTableCell(epochMs, sameYearNow, utc))
        assertEquals("2025-12-17 08:30", BeanEventTimeFormat.formatTableCell(epochMs, nextYearNow, utc))
        assertEquals("—", BeanEventTimeFormat.formatTableCell(null, sameYearNow, utc))
        assertEquals("2025-12-17 08:30", BeanEventTimeFormat.formatList(epochMs, "Not recorded", utc))
        assertEquals("2025-12-17 08:30:15", BeanEventTimeFormat.formatDetail(epochMs, "Not recorded", utc))
        assertEquals("Not recorded", BeanEventTimeFormat.formatList(null, "Not recorded", utc))
        assertEquals("Not recorded", BeanEventTimeFormat.formatDetail(null, "Not recorded", utc))
    }
}
