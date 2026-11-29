package io.openhoyi.mobile

import io.openhoyi.session.ExtractionState
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class ShortManualRinseHistoryTest {
    private class HistoryDisk(var document: String = "") : ShotHistory.AtomicTimingStorage {
        var timing: String? = null
        var fail = false
        override fun read() = document
        override fun readTiming() = timing
        override fun write(value: String) { check(!fail); document = value }
        override fun writeWithTiming(value: String, timing: String) {
            write(value)
            this.timing = timing
        }
    }

    private class JournalDisk : BrewJournal.Storage {
        var document: String? = null
        var fail = false
        override fun read() = document
        override fun write(value: String) { check(!fail); document = value }
    }

    @Test fun restoresLegacyThreeSecondRowAsRinseWithoutHidingOtherShots() {
        val raw = listOf(
            row("rinse", 3), row("eleven", 11), row("threshold", 12),
            row("frozen", 0), row("missing", null), row("automatic", 3, "capture-1"),
            row("interrupted", 3, interrupted = true), row("unknown", 3, status = "UNKNOWN"),
        ).joinToString("\n", postfix = "\n")
        val disk = HistoryDisk(raw)
        val expected = setOf("threshold", "frozen", "missing", "automatic", "interrupted", "unknown")
        repeat(2) {
            assertEquals(expected, ShotHistory(disk, now = { END_MS }).entries.map { it.id }.toSet())
        }
    }

    @Test fun failedTerminalWriteRetainsActiveHistoryUntilRinseIsDurablyRecorded() {
        val recent = HistoryDisk()
        val permanent = JournalDisk()
        val journal = BrewJournal(permanent)
        val history = ShotHistory(recent, now = { START_MS }, newId = { "rinse" },
            onEntryChanged = { journal.observe(it.journalObservation()) })
        val id = history.begin("manual", slot = 6)
        history.transition(ExtractionState.RUNNING, null, null)
        val prior = recent.document
        val timing = ShotTimingEvidence(id, 3, 3_000L, interrupted = false)
        recent.fail = true
        assertThrows(IllegalStateException::class.java) {
            history.transition(ExtractionState.ENDED_OBSERVED, null, null, END_MS, timing)
        }
        assertEquals(prior, recent.document)
        assertEquals(ShotHistory.Status.RUNNING, history.entries.single().status)
        assertEquals("RUNNING", journal.find(id)?.observation?.status)

        recent.fail = false
        history.transition(ExtractionState.ENDED_OBSERVED, null, null, END_MS, timing)
        assertTrue(history.entries.isEmpty())
        assertNull(journal.find(id))
        assertTrue(recent.document.isEmpty())
        assertTrue(ShotHistory(recent, now = { END_MS }).entries.isEmpty())
        assertTrue(BrewJournal(permanent).entries().isEmpty())
    }

    @Test fun journalRecoveryAndReadOnlyQueriesOnlySkipUnannotatedUninterruptedRinses() {
        val permanent = JournalDisk()
        val rinse = observation("rinse", 3).copy(observedSampleCoverageMs = 3_000L)
        val noted = observation("noted", 3)
        val interrupted = observation("interrupted", 3)
        val boundary = observation("threshold", 12)
        val noCoverage = observation("missing-coverage", 3)
        val longCoverage = observation("long-coverage", 3).copy(observedSampleCoverageMs = 16_000L)
        // Use the existing v3 checksum serializer to produce a valid pre-fix on-disk document.
        val legacy = legacyJournal(rinse, noted, interrupted, boundary, noCoverage, longCoverage)
        val interruptedIdentity = with(ShotTimingSidecar) { interrupted.identity() }
        val evidence = mapOf(interruptedIdentity to ShotTimingSidecar.Evidence(true, 3))
        val expected = setOf(noted.id, interrupted.id, boundary.id)

        assertEquals(expected, BrewJournal.readOnlyObservations(legacy, evidence).map { it.id }.toSet())
        permanent.document = legacy
        permanent.fail = true
        val journal = BrewJournal(permanent, timingEvidence = { evidence })
        assertEquals(legacy, permanent.document)
        assertEquals(expected, journal.entries().map { it.observation.id }.toSet())
        assertNull(journal.find(rinse.id))
        assertNull(journal.find(noCoverage.id))
        assertNull(journal.find(longCoverage.id))
        assertEquals("Keep my note", journal.find(noted.id)?.notes?.taste)
        assertEquals(expected, BrewJournal.readOnlyObservations(journal.exportJson()).map { it.id }.toSet())
        assertFalse(journal.reconcileRecent(emptyList()))
        assertEquals(legacy, permanent.document)

        permanent.fail = false
        assertTrue(journal.reconcileRecent(emptyList())) // Retry after the temporary write failure.
        assertEquals(expected + setOf(noCoverage.id, longCoverage.id), persistedJournalIds(requireNotNull(permanent.document)))
        assertEquals(expected, BrewJournal.readOnlyObservations(requireNotNull(permanent.document), evidence).map { it.id }.toSet())
        val reopened = BrewJournal(permanent, timingEvidence = { evidence })
        assertEquals(0, reopened.importRecent(listOf(rinse)))
        reopened.reconcileRecent(listOf(rinse))
        assertNull(reopened.find(rinse.id))
    }

    @Test fun historyArchiveDoesNotLoadOrExportSamplesForARinse() {
        val recent = ShotHistory(HistoryDisk(row("rinse", 3)), now = { END_MS })
        val calls = mutableListOf<String>()
        val report = ShotHistoryArchive.write(recent.entries, { calls += it; emptyList() }, ByteArrayOutputStream())
        assertEquals(0, report.records)
        assertTrue(calls.isEmpty())
    }

    @Test fun failedJournalWriteKeepsTerminalRinseEvidenceUntilReplay() {
        val recent = HistoryDisk()
        val permanent = JournalDisk()
        val journal = BrewJournal(permanent)
        val history = ShotHistory(recent, now = { START_MS }, newId = { "rinse" },
            onEntryChanged = { journal.observe(it.journalObservation()) })
        val id = history.begin("manual", slot = 6)
        history.transition(ExtractionState.RUNNING, null, null)
        permanent.fail = true
        history.transition(ExtractionState.ENDED_OBSERVED, null, null, END_MS,
            ShotTimingEvidence(id, 3, 3_000L, interrupted = false))
        assertTrue(history.entries.isEmpty())
        assertTrue(recent.document.contains("\tENDED\t"))
        assertEquals("RUNNING", journal.find(id)?.observation?.status)
        assertThrows(IllegalStateException::class.java) { history.reconcileJournal(journal) }

        permanent.fail = false
        val restored = ShotHistory(recent, now = { END_MS })
        val reopened = BrewJournal(permanent)
        recent.fail = true // A failed post-replay compaction must not undo the Journal cleanup.
        restored.reconcileJournal(reopened)
        assertNull(reopened.find(id))
        assertTrue(recent.document.contains("\tENDED\t"))
        recent.fail = false
        restored.reconcileJournal(reopened)
        assertTrue(recent.document.isEmpty())
    }

    @Test fun recentCompactionKeepsUncorroboratedRowsAndDoesNotRewriteUnknownFormats() {
        val definite = row("confirmed-rinse", 3, coverage = 3_000L)
        val ambiguous = listOf(row("timer-reset", 3, coverage = 16_000L), row("missing-coverage", 3))
        val recent = HistoryDisk((listOf(definite) + ambiguous).joinToString("\n", postfix = "\n"))
        val history = ShotHistory(recent, now = { END_MS })
        val permanent = JournalDisk()
        history.reconcileJournal(BrewJournal(permanent))
        assertEquals(ambiguous, recent.document.lineSequence().filter { it.isNotEmpty() }.toList())
        assertTrue(history.entries.isEmpty())
        assertEquals(setOf("timer-reset", "missing-coverage"), history.retainedSampleIds())
        assertNull(permanent.document) // Hidden history must not create a new permanent row.

        val raw = definite + "\nunknown\tformat\n"
        recent.document = raw
        val restored = ShotHistory(recent, now = { END_MS })
        restored.reconcileJournal(BrewJournal(JournalDisk()))
        assertEquals(raw, recent.document)
        assertTrue(restored.entries.isEmpty())
    }

    @Test fun unreadableSidecarDoesNotClassifyAManualRecord() {
        val recent = HistoryDisk(row("rinse", 3)).apply { timing = "corrupt" }
        val permanent = JournalDisk().apply { document = legacyJournal(observation("rinse", 3)) }
        val original = permanent.document
        val journal = BrewJournal(permanent, timingEvidence = { ShotTimingSidecar.decode(recent.timing) })
        val history = ShotHistory(recent, now = { END_MS })
        history.reconcileJournal(journal)
        assertEquals("rinse", history.entries.single().id)
        assertEquals("rinse", journal.entries().single().observation.id)
        assertEquals(original, permanent.document)
        assertEquals("rinse", BrewJournal.readOnlyObservations(requireNotNull(original), null).single().id)
    }

    private fun row(id: String, seconds: Int?, curveId: String = "manual", status: String = "ENDED",
        interrupted: Boolean? = null, coverage: Long? = null,
    ): String {
        fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
        val fields = listOf(encode(id), encode(curveId), START_MS, END_MS, END_MS - START_MS, status, "", "",
            if (curveId == "manual") 6 else 7, false, seconds ?: "", 1, coverage ?: "")
        return (if (interrupted == null) fields else fields + interrupted).joinToString("\t")
    }

    private fun observation(id: String, seconds: Int) = BrewJournal.Observation(id, "manual", START_MS, END_MS,
        END_MS - START_MS, "ENDED", null, null, observedMachineElapsedSeconds = seconds, timingEvidenceVersion = 1)

    private fun persistedJournalIds(document: String): Set<String> {
        val entries = org.json.JSONObject(document).getJSONArray("entries")
        return (0 until entries.length()).map { entries.getJSONObject(it).getJSONObject("shot").getString("id") }.toSet()
    }

    private fun legacyJournal(vararg values: BrewJournal.Observation): String {
        val disk = JournalDisk()
        val writer = BrewJournal(disk)
        for (value in values) writer.observe(value.copy(curveId = "legacy-fixture"))
        if (values.any { it.id == "noted" }) writer.edit("noted", BrewJournal.Notes(taste = "Keep my note"))
        val document = org.json.JSONObject(requireNotNull(disk.document))
        val entries = document.getJSONArray("entries")
        for (index in 0 until entries.length()) {
            entries.getJSONObject(index).getJSONObject("shot").put("curveId", "manual")
        }
        val checksum = BrewJournal::class.java.getDeclaredMethod("checksum", org.json.JSONArray::class.java)
        checksum.isAccessible = true
        return document.put("checksum", checksum.invoke(writer, entries)).toString()
    }

    private companion object {
        const val START_MS = 100_000L
        const val END_MS = 116_000L
    }
}
