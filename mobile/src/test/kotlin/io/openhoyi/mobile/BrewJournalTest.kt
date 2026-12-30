package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class BrewJournalTest {
    private class Store : BrewJournal.Storage {
        var document: String? = null
        var fail = false
        override fun read() = document
        override fun write(value: String) { if (fail) error("disk full"); document = value }
    }
    private fun shot(id: String = "shot") = BrewJournal.Observation(id, "curve", 100, null, null, "UNKNOWN", "Disconnected", null)
    private fun rejects(block: () -> Unit) = assertTrue(runCatching(block).isFailure)
    @Test fun legacySchemaOneObservationRemainsReadableAndExportsAsSchemaThree() {
        val store = Store()
        val original = BrewJournal(store)
        original.observe(shot().copy(status="ENDED", endedAtMs=31200, elapsedMs=31100))
        val root = org.json.JSONObject(original.exportJson())
        val entries = root.getJSONArray("entries")
        entries.getJSONObject(0).getJSONObject("shot").apply {
            remove("observedMachineElapsedSeconds"); remove("timingEvidenceVersion"); remove("observedSampleCoverageMs")
        }
        val checksum = BrewJournal::class.java.getDeclaredMethod("checksum", org.json.JSONArray::class.java)
            .apply { isAccessible = true }.invoke(original, entries)
        store.document = root.put("schema", 1).put("checksum", checksum).toString()
        val journal = BrewJournal(store)
        assertNull(journal.entries().single().observation.observedMachineElapsedSeconds)
        assertEquals(0, journal.entries().single().observation.timingEvidenceVersion)
        assertEquals(31100L, journal.entries().single().observation.elapsedMs)
        assertEquals(3, org.json.JSONObject(journal.exportJson()).getInt("schema"))
    }
    @Test fun schemaTwoMachineEvidenceRemainsReadableWithoutCoverage() {
        val store = Store()
        val original = BrewJournal(store)
        original.observe(shot().copy(observedMachineElapsedSeconds=27, timingEvidenceVersion=1))
        val root = org.json.JSONObject(original.exportJson())
        val entries = root.getJSONArray("entries")
        entries.getJSONObject(0).getJSONObject("shot").remove("observedSampleCoverageMs")
        val checksum = BrewJournal::class.java.getDeclaredMethod("checksum", org.json.JSONArray::class.java)
            .apply { isAccessible = true }.invoke(original, entries)
        store.document = root.put("schema", 2).put("checksum", checksum).toString()
        val observation = BrewJournal(store).entries().single().observation
        assertEquals(27, observation.observedMachineElapsedSeconds)
        assertNull(observation.observedSampleCoverageMs)
        assertEquals(1, observation.timingEvidenceVersion)
    }
    @Test fun terminalTimingReplayRepairsMissedWriteWithoutOverwritingNotes() {
        val store = Store()
        var journal = BrewJournal(store)
        val ended = shot().copy(status="ENDED", endedAtMs=31200, elapsedMs=31100, timingEvidenceVersion=1)
        journal.observe(ended)
        journal.edit("shot", BrewJournal.Notes(taste="Keep"))
        val evidence = ended.copy(observedMachineElapsedSeconds=27, observedSampleCoverageMs=20000)
        store.fail=true; rejects { journal.observe(evidence) }; store.fail=false
        journal=BrewJournal(store)
        journal.reconcileRecent(listOf(evidence))
        assertEquals(evidence, journal.find("shot")!!.observation)
        assertEquals("Keep", journal.find("shot")!!.notes.taste)
        journal.reconcileRecent(listOf(ended))
        assertEquals(27, journal.find("shot")!!.observation.observedMachineElapsedSeconds)
    }
    @Test fun replayRepairsMissedTerminalWriteWithoutLosingNotesOrDowngradingKnownEnd() {
        val store=Store();var journal=BrewJournal(store)
        journal.observe(shot().copy(status="RUNNING",reason=null))
        journal.edit("shot",BrewJournal.Notes(taste="Sweet"))
        val terminal=shot().copy(status="ENDED",endedAtMs=200,elapsedMs=100,weightHundredthsGram=3500)
        store.fail=true;rejects {journal.observe(terminal)};store.fail=false
        journal=BrewJournal(store)
        assertEquals("UNKNOWN",journal.find("shot")!!.observation.status)
        journal.reconcileRecent(listOf(terminal))
        assertEquals(terminal,journal.find("shot")!!.observation)
        assertEquals("Sweet",journal.find("shot")!!.notes.taste)
        journal.reconcileRecent(listOf(shot()))
        assertEquals(terminal,journal.find("shot")!!.observation)
    }
    @Test fun restartKeepsUnknownAndNotesIndependentlyOfSampleCache() {
        val store = Store()
        val journal = BrewJournal(store)
        journal.observe(shot())
        val notes = BrewJournal.Notes("bean", "Ethiopia", 18_000, "Fine", "Matched", "Sweet", "Coarser")
        journal.edit("shot", notes)
        val restarted = BrewJournal(store)
        assertEquals(notes, restarted.find("shot")!!.notes)
        assertEquals("UNKNOWN", restarted.find("shot")!!.observation.status)
        assertNull(restarted.find("shot")!!.observation.weightHundredthsGram)
        // No dependency on history/sample storage; deleting its separate cache cannot remove this record.
        assertEquals(1, restarted.entries().size)
        assertTrue(restarted.exportJson().contains("Coarser"))
    }
    @Test fun repeatedObservationPreservesEditsAndCannotChangeShotIdentity() {
        val store = Store()
        val journal = BrewJournal(store)
        journal.observe(shot())
        journal.edit("shot", BrewJournal.Notes(taste = "Bright"))
        val before = store.document
        journal.observe(shot())
        assertEquals(before, store.document)
        journal.observe(shot().copy(status = "ENDED", endedAtMs = 200, elapsedMs = 100, weightHundredthsGram = 3500))
        assertEquals("Bright", journal.find("shot")!!.notes.taste)
        assertEquals(3500, journal.find("shot")!!.observation.weightHundredthsGram)
        rejects { journal.observe(shot().copy(curveId = "other")) }
        rejects { journal.edit("missing", BrewJournal.Notes()) }
        assertEquals(1, journal.entries().size)
    }
    @Test fun failedObservationOrEditDoesNotChangeMemoryOrDocument() {
        val store = Store()
        val journal = BrewJournal(store)
        journal.observe(shot())
        val before = store.document
        store.fail = true
        rejects { journal.edit("shot", BrewJournal.Notes(taste = "Lost")) }
        rejects { journal.observe(shot().copy(status = "RUNNING")) }
        rejects { journal.observe(shot("second")) }
        assertEquals(before, store.document)
        assertEquals("", journal.find("shot")!!.notes.taste)
        assertEquals("UNKNOWN", journal.find("shot")!!.observation.status)
        assertEquals(1, journal.entries().size)
    }
    @Test fun explicitMigrationAddsOnlyMissingShotsWithoutRewritingNewerObservations() {
        val journal = BrewJournal(Store())
        journal.observe(shot().copy(status = "ENDED", endedAtMs = 200))
        journal.edit("shot", BrewJournal.Notes(taste = "Keep"))
        assertEquals(1, journal.importRecent(listOf(shot(), shot("old"))))
        assertEquals("ENDED", journal.find("shot")!!.observation.status)
        assertEquals("Keep", journal.find("shot")!!.notes.taste)
        assertEquals(0, journal.importRecent(listOf(shot(), shot("old"))))
    }
    @Test fun restartWithEvictedRecentHistoryMarksUnresolvedObservationUnknown() {
        val store = Store()
        val original = BrewJournal(store)
        original.observe(shot().copy(status = "RUNNING"))
        original.edit("shot", BrewJournal.Notes(taste = "Keep"))
        val restored = BrewJournal(store)
        assertEquals("UNKNOWN", restored.find("shot")!!.observation.status)
        assertNull(restored.find("shot")!!.observation.endedAtMs)
        assertEquals("Keep", restored.find("shot")!!.notes.taste)
    }
    @Test fun restartPersistenceFailureDoesNotEraseOriginalDocument() {
        val store = Store()
        BrewJournal(store).observe(shot().copy(status = "RUNNING"))
        val originalDocument = store.document
        store.fail = true
        rejects { BrewJournal(store) }
        assertEquals(originalDocument, store.document)
    }
    @Test fun trailingInputIsRejectedEvenWhenParsedPayloadChecksumIsValid() {
        val store = Store()
        BrewJournal(store).observe(shot())
        store.document += " extra"
        rejects { BrewJournal(store) }
    }
    @Test fun damagedAndUnsupportedDocumentsRejectWithoutClearing() {
        listOf("", "not-json", "{}", "{\"schema\":9,\"entries\":[]}", "{\"schema\":1,\"entries\":[{}]}").forEach {
            val store = Store().apply { document = it }
            rejects { BrewJournal(store) }
            assertEquals(it, store.document)
        }
        val store = Store()
        val journal = BrewJournal(store)
        rejects { journal.observe(shot().copy(status = "ASSUMED_SUCCESS")) }
        journal.observe(shot())
        rejects { journal.edit("shot", BrewJournal.Notes(doseMg = -1)) }
    }

    @Test fun schemaFiveRatingAndUserNotesTimestampRoundTripAndDowngradeCleanly() {
        val store = Store()
        var now = 1_766_217_000_000L
        val journal = BrewJournal(store, clock = { now })
        journal.observe(shot().copy(status = "ENDED", endedAtMs = 200, elapsedMs = 100, weightHundredthsGram = 3600))

        // Without rating or notesUpdatedAtMs, journal stays schema 3 for backward compatibility
        journal.edit("shot", BrewJournal.Notes(beanId = "b1", beanName = "Guji", doseMg = 18_000L))
        assertEquals(3, org.json.JSONObject(store.document!!).getInt("schema"))

        // User edits taste + rating -> upgrades to schema 5 and stamps notesUpdatedAtMs
        journal.editUserNotes(
            "shot",
            journal.find("shot")!!.notes.copy(taste = "柑橘甜感", rating = 5),
        )
        assertEquals(5, org.json.JSONObject(store.document!!).getInt("schema"))
        val reopened = BrewJournal(store)
        val loadedNotes = reopened.find("shot")!!.notes
        assertEquals(5, loadedNotes.rating)
        assertEquals(now, loadedNotes.notesUpdatedAtMs)
        assertEquals("柑橘甜感", loadedNotes.taste)

        // System-only bean clear (revert) via editUserNotes does NOT refresh notesUpdatedAtMs
        now += 60_000L
        reopened.editUserNotes("shot", loadedNotes.copy(beanId = null, beanName = null, doseMg = null), nowMs = now)
        assertEquals(1_766_217_000_000L, reopened.find("shot")!!.notes.notesUpdatedAtMs)
        assertEquals(5, reopened.find("shot")!!.notes.rating)

        // Invalid ratings are rejected
        rejects { reopened.edit("shot", loadedNotes.copy(rating = 0)) }
        rejects { reopened.edit("shot", loadedNotes.copy(rating = 6)) }
    }

    @Test fun schemaSixSlotRoundTripsAndReadsLegacySchemaFiveCleanly() {
        val store = Store()
        val journal = BrewJournal(store)
        val legacyObs = shot("legacy-shot").copy(status = "ENDED", endedAtMs = 200, elapsedMs = 100)
        journal.observe(legacyObs)
        assertEquals(3, org.json.JSONObject(store.document!!).getInt("schema"))
        assertNull(BrewJournal(store).find("legacy-shot")?.observation?.slot)

        // Adding an entry with slot = 9 upgrades to schema 6 and preserves slot across reload & historySummary()
        val leverObs = shot("right-lever-shot").copy(
            curveId = "factory-v3-001",
            status = "ENDED",
            endedAtMs = 30_000,
            elapsedMs = 29_900,
            reason = "目标液重停机",
            slot = ShotHistory.RIGHT_LEVER_SLOT,
        )
        journal.observe(leverObs)
        assertEquals(6, org.json.JSONObject(store.document!!).getInt("schema"))

        val reopened = BrewJournal(store)
        val loaded = reopened.find("right-lever-shot")!!.observation
        assertEquals(ShotHistory.RIGHT_LEVER_SLOT, loaded.slot)
        assertEquals(ShotHistory.RIGHT_LEVER_SLOT, loaded.historySummary().slot)
        assertNull(reopened.find("legacy-shot")!!.observation.slot)

        // Invalid slot values outside 1..9 are rejected
        rejects { reopened.observe(shot("bad-slot").copy(slot = 0)) }
        rejects { reopened.observe(shot("bad-slot-2").copy(slot = 10)) }
    }
}
