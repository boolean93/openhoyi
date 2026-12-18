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
        prep.select("dose-1", "batch", "bean", "Coffee", 18_000)
        prep.confirm(stock)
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
        prep.select("dose-1", "batch", "bean", "Coffee", 18_500)
        prep.confirm(stock)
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
        prep.select("dose-1", "batch", "bean", "Coffee", 18_000)
        prep.confirm(stock)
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

    @Test fun deferredPrepareDoesNotDeductUpfrontAndAllowsLosslessSwitchAndCancel() {
        var now = 20_000_000L
        val memory = Memory()
        val stock = inventory().also {
            it.addBatch("purchase-2", BeanBatch("batch-2", Bean("bean-2", "Geisha"), 200_000))
        }
        val prep = BeanPreparation(memory) { now }

        // Preparing declares deferred intent without touching inventory.
        val first = prep.prepare("prep-1", "batch", "bean", "Coffee", 18_000, stock)
        assertTrue(first.deductOnBrew)
        assertTrue(first.isReadyForBrew)
        assertFalse(first.confirmed)
        assertFalse(first.stockDeducted)
        assertEquals(now, prep.readyAtMs())
        assertEquals(100_000L, stock.batches().first { it.batch.id == "batch" }.balanceMg)
        assertEquals(0, stock.events().count { it.kind == InventoryEventKind.CONSUME })

        // Switching bean or dose before extraction replaces the deferred intent with zero stock change.
        now += 5_000L
        val switched = prep.prepare("prep-2", "batch-2", "bean-2", "Geisha", 19_500, stock)
        assertEquals("batch-2", switched.batchId)
        assertEquals(19_500L, switched.amountMg)
        assertEquals(100_000L, stock.batches().first { it.batch.id == "batch" }.balanceMg)
        assertEquals(200_000L, stock.batches().first { it.batch.id == "batch-2" }.balanceMg)

        // Survives reload and cancels cleanly with zero stock change.
        val reloaded = BeanPreparation(memory) { now }
        assertTrue(reloaded.current()!!.deductOnBrew)
        assertEquals("prep-2", reloaded.current()!!.eventId)
        reloaded.cancel()
        assertNull(reloaded.current())
        assertEquals(0, stock.events().count { it.kind == InventoryEventKind.CONSUME })
    }

    @Test fun deferredSettlementDeductsIdempotentlyByShotIdAtEndedAndReleasesNonExtractions() {
        var now = 30_000_000L
        val memory = Memory()
        val stock = inventory()
        val prep = BeanPreparation(memory) { now }
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })

        prep.prepare("prep-1", "batch", "bean", "Coffee", 18_000, stock)

        // 1. Short 3s accidental App stop -> released without deduction or journal annotation.
        assertNotNull(prep.claim("short-stop"))
        journal.observe(BrewJournal.Observation("short-stop", "factory-v3-001", now, now + 3_000, 3_000, "ENDED", null, null,
            observedMachineElapsedSeconds = 3, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        val shortReport = prep.settlePending(journal, stock) {
            BeanPreparation.ShotEvidence(
                status = ShotHistory.Status.ENDED,
                curveId = "factory-v3-001",
                slot = 7,
                observedRunning = true,
                observedMachineElapsedSeconds = 3,
                endedAtMs = now + 3_000,
                points = (0..3).map { s -> ShotPoint(s * 1000L, 40, 20, s * 20, 9300, null, brewing = true) },
            )
        }
        assertEquals(BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION, shortReport.outcome)
        assertNull(prep.current()!!.shotId)
        assertNull(journal.find("short-stop")!!.notes.beanId)
        assertEquals(100_000L, stock.batches().single().balanceMg)

        // 2. OUTCOME_UNKNOWN -> released without deduction.
        assertNotNull(prep.claim("unknown-shot"))
        journal.observe(BrewJournal.Observation("unknown-shot", "factory-v3-001", now + 10_000, null, null, "UNKNOWN", "断连", null))
        val unknownReport = prep.settlePending(journal, stock)
        assertEquals(BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION, unknownReport.outcome)
        assertNull(prep.current()!!.shotId)
        assertEquals(100_000L, stock.batches().single().balanceMg)

        // 3. Real 28s extraction -> deducts ONCE using eventId "shot-dose:real-shot-1" and writes journal.
        val endedAt = now + 50_000L
        assertNotNull(prep.claim("real-shot-1"))
        journal.observe(BrewJournal.Observation("real-shot-1", "factory-v3-001", now + 22_000, endedAt, 28_000, "ENDED", null, 3600,
            observedMachineElapsedSeconds = 28, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        val realEvidence = BeanPreparation.ShotEvidence(
            status = ShotHistory.Status.ENDED,
            curveId = "factory-v3-001",
            slot = 7,
            observedRunning = true,
            observedMachineElapsedSeconds = 28,
            endedAtMs = endedAt,
            points = (0..28).map { s ->
                ShotPoint(s * 1000L, 90, 20, s * 25, 9300, s * 130, brewing = true,
                    beverageHundredthsGram = s * 130, beverageSource = BeverageWeightSource.CONFIRMED)
            },
            completionWeight = ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
        )
        // Simulate crash AFTER inventory.consume succeeded before preparation commit completed:
        // Pre-write the deterministic consume event, then run settlePending to prove idempotent recovery!
        stock.consume(BeanPreparation.consumeEventId("real-shot-1"), "batch", 18_000, occurredAtEpochMs = endedAt)
        val settledReport = prep.settlePending(journal, stock) { realEvidence }
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED, settledReport.outcome)
        assertEquals(82_000L, stock.batches().single().balanceMg)
        assertEquals(1, stock.events().count { it.eventId == "shot-dose:real-shot-1" })
        assertEquals("bean", journal.find("real-shot-1")!!.notes.beanId)
        assertEquals(18_000L, journal.find("real-shot-1")!!.notes.doseMg)
        assertTrue(prep.current()!!.associated)
        assertTrue(prep.current()!!.stockDeducted)

        // Replaying settlePending after completion is a no-op with zero extra deduction.
        assertEquals(BeanPreparation.SettlementOutcome.NONE, prep.settlePending(journal, stock) { realEvidence }.outcome)
        assertEquals(82_000L, stock.batches().single().balanceMg)
    }

    @Test fun deferredSettlementDegradesGracefullyWhenStockWasManuallyReducedBeforeBrew() {
        val now = 40_000_000L
        val memory = Memory()
        val stock = inventory()
        val prep = BeanPreparation(memory) { now }
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })

        prep.prepare("prep-low", "batch", "bean", "Coffee", 18_000, stock)
        // User manually adjusted stock down to 5 g before brewing.
        stock.adjust("manual-adj", "batch", -95_000, "Manual correction", occurredAtEpochMs = now + 1000)
        assertEquals(5_000L, stock.batches().single().balanceMg)

        assertNotNull(prep.claim("shot-low-stock"))
        journal.observe(BrewJournal.Observation("shot-low-stock", "factory-v3-001", now + 2000, now + 30_000, 28_000, "ENDED", null, null,
            observedMachineElapsedSeconds = 28, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        val report = prep.settlePending(journal, stock) {
            BeanPreparation.ShotEvidence(
                status = ShotHistory.Status.ENDED,
                curveId = "factory-v3-001",
                slot = 7,
                observedRunning = true,
                observedMachineElapsedSeconds = 28,
                endedAtMs = now + 30_000,
                points = (0..28).map { s -> ShotPoint(s * 1000L, 90, 20, s * 25, 9300, null, brewing = true) },
            )
        }
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_INSUFFICIENT_STOCK, report.outcome)
        assertEquals(5_000L, stock.batches().single().balanceMg)
        assertEquals("bean", journal.find("shot-low-stock")!!.notes.beanId)
        assertEquals(18_000L, journal.find("shot-low-stock")!!.notes.doseMg)
        assertTrue(prep.current()!!.associated)
        assertFalse(prep.current()!!.stockDeducted)
    }

    @Test fun legacyPreDeductedJsonFileNeverDoubleDeductsAfterUpgrade() {
        val memory = Memory()
        val stock = inventory()
        // Pre-upgrade stock already consumed using legacy eventId.
        stock.consume("legacy-ev-1", "batch", 18_000, occurredAtEpochMs = 100_000L)
        assertEquals(82_000L, stock.batches().single().balanceMg)

        // Construct raw v1 legacy JSON without deductOnBrew / preparedAtMs / stockDeducted keys.
        val legacyPayload = """{"usedIds":["legacy-ev-1"],"dose":{"eventId":"legacy-ev-1","batchId":"batch","beanId":"bean","beanName":"Coffee","amountMg":18000,"attempted":true,"confirmed":true,"shotId":null,"associated":false},"confirmedAtMs":100000}"""
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(legacyPayload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        memory.value = org.json.JSONObject().put("version", 1).put("payload", legacyPayload).put("sha256", sha).toString()

        val upgraded = BeanPreparation(memory) { 120_000L }
        val loaded = upgraded.current()!!
        assertTrue(loaded.isLegacyPreDeducted)
        assertTrue(loaded.isReadyForBrew)
        assertFalse(loaded.deductOnBrew)
        assertTrue(loaded.stockDeducted)

        assertNotNull(upgraded.claim("upgrade-shot-1"))
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })
        journal.observe(BrewJournal.Observation("upgrade-shot-1", "factory-v3-001", 120_000L, 148_000L, 28_000L, "ENDED", null, 3600,
            observedMachineElapsedSeconds = 28, machineTimingInterrupted = false, timingEvidenceVersion = 1))

        val report = upgraded.settlePending(journal, stock)
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_LEGACY_PRE_DEDUCTED, report.outcome)
        // Crucial: balance remains 82_000L (NO second deduction!).
        assertEquals(82_000L, stock.batches().single().balanceMg)
        assertEquals(1, stock.events().count { it.kind == InventoryEventKind.CONSUME })
        assertEquals("bean", journal.find("upgrade-shot-1")!!.notes.beanId)
        assertEquals(18_000L, journal.find("upgrade-shot-1")!!.notes.doseMg)
    }

    @Test fun revertSettledShotRefundsIdempotentlyClearsJournalAndProtectsNewerPreparation() {
        var now = 50_000_000L
        val memory = Memory()
        val stock = inventory().also {
            it.addBatch("purchase-2", BeanBatch("batch-2", Bean("bean-2", "Geisha"), 150_000))
        }
        val prep = BeanPreparation(memory) { now }
        val journal = BrewJournal(object : BrewJournal.Storage {
            var text: String? = null
            override fun read() = text
            override fun write(value: String) { text = value }
        })

        // 1. Settle shot-1
        prep.prepare("prep-1", "batch", "bean", "Coffee", 18_000, stock)
        assertNotNull(prep.claim("shot-1"))
        journal.observe(BrewJournal.Observation("shot-1", "factory-v3-001", now, now + 25_000, 25_000, "ENDED", null, 3600,
            observedMachineElapsedSeconds = 25, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        journal.edit("shot-1", BrewJournal.Notes(taste = "Keep tasting note"))
        val settled = prep.settlePending(journal, stock) {
            BeanPreparation.ShotEvidence(
                status = ShotHistory.Status.ENDED,
                curveId = "factory-v3-001",
                slot = 7,
                observedRunning = true,
                observedMachineElapsedSeconds = 25,
                endedAtMs = now + 25_000,
                points = (0..25).map { s -> ShotPoint(s * 1000L, 90, 20, s * 25, 9300, null, brewing = true) },
            )
        }
        assertEquals(BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED, settled.outcome)
        assertEquals(82_000L, stock.batches().first { it.batch.id == "batch" }.balanceMg)
        assertTrue(prep.canRevertShot("shot-1", stock))

        // 2. Revert shot-1 -> writes shot-revert:shot-1 ADJUST +18_000, clears journal bean/dose, restores pending intent.
        val firstRevert = prep.revertSettledShot("shot-1", stock, journal, "撤销误关联萃取")
        assertEquals(BeanPreparation.RevertOutcome.REVERTED, firstRevert)
        assertEquals(100_000L, stock.batches().first { it.batch.id == "batch" }.balanceMg)
        val adjustEvent = stock.events().single { it.eventId == "shot-revert:shot-1" }
        assertEquals(InventoryEventKind.ADJUST, adjustEvent.kind)
        assertEquals(18_000L, adjustEvent.deltaMg)
        val notesAfter = journal.find("shot-1")!!.notes
        assertNull(notesAfter.beanId)
        assertNull(notesAfter.beanName)
        assertNull(notesAfter.doseMg)
        assertEquals("Keep tasting note", notesAfter.taste)
        // Pending deferred intent is restored and ready for next cup!
        val restored = prep.current()!!
        assertTrue(restored.deductOnBrew)
        assertTrue(restored.isReadyForBrew)
        assertNull(restored.shotId)
        assertEquals(18_000L, restored.amountMg)

        // 3. Repeated revert click is strictly idempotent -> never double-refunds!
        assertFalse(prep.canRevertShot("shot-1", stock))
        assertEquals(
            BeanPreparation.RevertOutcome.ALREADY_REVERTED,
            prep.revertSettledShot("shot-1", stock, journal, "撤销误关联萃取"),
        )
        assertEquals(100_000L, stock.batches().first { it.batch.id == "batch" }.balanceMg)

        // 4. Reverting an earlier shot while a NEWER pending preparation exists must NOT overwrite the newer preparation!
        now += 60_000L
        assertNotNull(prep.claim("shot-2"))
        journal.observe(BrewJournal.Observation("shot-2", "factory-v3-001", now, now + 25_000, 25_000, "ENDED", null, 3600,
            observedMachineElapsedSeconds = 25, machineTimingInterrupted = false, timingEvidenceVersion = 1))
        prep.settlePending(journal, stock) {
            BeanPreparation.ShotEvidence(
                status = ShotHistory.Status.ENDED,
                curveId = "factory-v3-001",
                slot = 7,
                observedRunning = true,
                observedMachineElapsedSeconds = 25,
                endedAtMs = now + 25_000,
                points = (0..25).map { s -> ShotPoint(s * 1000L, 90, 20, s * 25, 9300, null, brewing = true) },
            )
        }
        // User prepares a brand-new bean (Geisha) before noticing shot-2 was not a real extraction.
        prep.prepare("prep-newer", "batch-2", "bean-2", "Geisha", 16_000, stock)
        assertEquals(BeanPreparation.RevertOutcome.REVERTED, prep.revertSettledShot("shot-2", stock, journal, "撤销误关联萃取"))
        assertEquals(100_000L, stock.batches().first { it.batch.id == "batch" }.balanceMg)
        assertNull(journal.find("shot-2")!!.notes.beanId)
        // Newer Geisha preparation MUST remain intact!
        val currentAfter = prep.current()!!
        assertEquals("prep-newer", currentAfter.eventId)
        assertEquals("batch-2", currentAfter.batchId)
        assertEquals(16_000L, currentAfter.amountMg)
    }
}
