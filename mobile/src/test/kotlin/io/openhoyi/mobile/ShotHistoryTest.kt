package io.openhoyi.mobile

import io.openhoyi.session.ExtractionState
import org.junit.Assert.*
import org.junit.Test

class ShotHistoryTest {
    @Test fun observedUseReturnsOnlyTheActiveNonManualShotIdentity() {
        val disk = Memory()
        var next = 0
        val history = ShotHistory(disk, now = { 1_000_000L }, newId = { "shot-${++next}" })
        assertNull(history.observeRunning())
        history.begin("capture-1")
        assertEquals("shot-1", history.observeRunning())
        history.transition(ExtractionState.IDLE, null, null)
        assertNull(history.observeRunning())
        history.begin("manual", slot = 6)
        assertNull(history.observeRunning())
    }
    @Test fun customRecipeHistoryUsesBoundedUuidIdentityAndTemporarySlot() {
        val disk=Memory()
        val history=ShotHistory(disk,now={1_000_000L},newId={"custom-shot"})
        val id="draft-00000000-0000-4000-8000-000000000001"
        assertThrows(IllegalArgumentException::class.java) {history.begin(id,slot=1)}
        for(invalid in listOf("draft-bogus", "draft-", id+"-extra"))
            assertThrows(IllegalArgumentException::class.java) {history.begin(invalid)}
        history.begin(id)
        history.observeRunning()
        history.transition(ExtractionState.RUNNING,null,null)
        history.transition(ExtractionState.ENDED_OBSERVED,null,3600,1_030_000L)
        val restored=ShotHistory(disk,now={1_031_000L}).entries.single()
        assertEquals(id,restored.curveId);assertEquals(7,restored.slot)
        assertEquals(ShotHistory.Status.ENDED,restored.status)
        assertTrue(restored.observedRunning)
    }

    @Test fun failedBeginDoesNotReserveTheActiveSlotOrNotifyObservers() {
        var failWrite = true
        var observed = 0
        var disk = ""
        val history = ShotHistory(object : ShotHistory.Storage {
            override fun read() = disk
            override fun write(value: String) { check(!failWrite); disk = value }
        }, now = { 1_000_000L }, newId = { "retry-shot" }, onEntryChanged = { observed++ })
        assertThrows(IllegalStateException::class.java) { history.begin("capture-2") }
        assertTrue(history.entries.isEmpty())
        assertEquals(0, observed)
        failWrite = false
        assertEquals("retry-shot", history.begin("capture-2"))
        assertEquals(1, observed)
        assertEquals("retry-shot", ShotHistory(object : ShotHistory.Storage {
            override fun read() = disk
            override fun write(value: String) { disk = value }
        }, now = { 1_000_000L }).entries.single().id)
    }
    private class Memory : ShotHistory.AtomicTimingStorage {
        var value: String = ""
        private var timing: String? = null
        override fun read() = value
        override fun readTiming() = timing
        override fun write(value: String) { this.value = value }
        override fun writeWithTiming(value: String, timing: String) {
            this.value = value
            this.timing = timing
        }
    }

    @Test fun unknownOutcomeCanLaterBecomeObservedEnd() {
        val disk = Memory()
        val history = ShotHistory(disk, now = { 1_000_000L }, newId = { "shot-1" })
        history.begin("capture-1", 1_000_000L)
        history.transition(ExtractionState.RUNNING, null, null, 1_002_000L)
        history.transition(ExtractionState.OUTCOME_UNKNOWN, null, null, 1_004_000L)
        assertEquals(ShotHistory.Status.UNKNOWN, history.entries.single().status)
        history.transition(ExtractionState.ENDED_OBSERVED, "MANUAL", 2780, 1_007_000L)
        val entry = history.entries.single()
        assertEquals(ShotHistory.Status.ENDED, entry.status)
        assertEquals(7_000L, entry.elapsedMs)
        assertEquals("MANUAL", entry.reason)
        assertEquals(2780, entry.weightHundredthsGram)
        assertEquals(entry, ShotHistory(disk, now = { 1_010_000L }).entries.single())
    }

    @Test fun processRestartMarksUnfinishedShotUnknownWithoutClaimingEnd() {
        val disk = Memory()
        ShotHistory(disk, now = { 1_000_000L }, newId = { "shot-2" }).begin("capture-2", 1_000_000L)
        val restarted = ShotHistory(disk, now = { 1_005_000L })
        assertEquals(ShotHistory.Status.UNKNOWN, restarted.entries.single().status)
        assertEquals("进程中断", restarted.entries.single().reason)
        assertNull(restarted.entries.single().endedAtMs)
    }

    @Test fun malformedRowsAreIgnoredAndHistoryIsBounded() {
        val disk = Memory()
        disk.value = "garbage\n"
        val history = ShotHistory(disk, now = { 10_000_000L }, newId = { "fixed" })
        assertTrue(history.entries.isEmpty())
        history.begin("capture-3", 10_000_000L)
        history.transition(ExtractionState.ENDED_OBSERVED, null, null, 10_001_000L)
        assertEquals(1, history.entries.size)
    }

    @Test fun capturedAndFactoryCurvesCanEnterHistoryButUnknownIdsCannot() {
        val history = ShotHistory(Memory(), now = { 1_000_000L })
        history.begin("factory-v3-001")
        assertEquals("factory-v3-001", history.entries.single().curveId)
        history.transition(ExtractionState.ENDED_OBSERVED, null, null)
        assertThrows(IllegalArgumentException::class.java) { history.begin("factory-v3-101") }
    }

    @Test fun slotIsPersistedAndOldEightFieldRowsRemainReadable() {
        val disk = Memory()
        val history = ShotHistory(disk, now = { 1_000_000L }, newId = { "preset-shot" })
        history.begin("factory-v3-001", slot = 3)
        history.transition(ExtractionState.ENDED_OBSERVED, null, null)
        assertEquals(3, ShotHistory(disk, now = { 1_000_000L }).entries.single().slot)
        disk.value = disk.value.trimEnd().split('\t').take(8).joinToString("\t") + "\n"
        assertNull(ShotHistory(disk, now = { 1_000_000L }).entries.single().slot)
    }

    @Test fun retainsAtMostFiveHundredRecentEntries() {
        val disk = Memory()
        var time = 100_000_000L
        var next = 0
        val history = ShotHistory(disk, now = { time }, newId = { "shot-${++next}" })
        repeat(501) {
            history.begin("capture-1")
            time += 1000
            history.transition(ExtractionState.ENDED_OBSERVED, null, null)
        }
        assertEquals(500, history.entries.size)
        assertNull(history.entries.find { it.id == "shot-1" })
        assertNotNull(history.entries.find { it.id == "shot-501" })
    }

    @Test fun passiveManualShotCanBecomeUnknownThenAllowAnotherShot() {
        val disk = Memory()
        var serial = 0
        val history = ShotHistory(disk, now = { 1_000_000L }, newId = { "shot-${++serial}" })
        val id = history.begin("manual", slot = 6)
        history.transition(ExtractionState.RUNNING, "机器手动萃取", null)
        history.abandon(id, "连接中断")
        assertEquals(ShotHistory.Status.UNKNOWN, history.entries.single().status)
        assertEquals("连接中断", history.entries.single().reason)
        assertNull(history.entries.single().endedAtMs)
        assertEquals(6, ShotHistory(disk, now = { 1_000_000L }).entries.single().slot)
        history.begin("factory-v3-001")
        assertEquals(2, history.entries.size)
    }

    @Test fun rightLeverSlot9PersistsNamedAndUnnamedShotsWithoutRecordingAppCurveUsage() {
        val disk = Memory()
        val observed = mutableListOf<String>()
        var serial = 0
        val history = ShotHistory(disk, now = { 2_000_000L }, newId = { "shot-${++serial}" },
            onObservedUse = { observed += it.curveId })

        val unnamedId = history.begin(ShotHistory.LEVER_AUTO_CURVE_ID, slot = ShotHistory.RIGHT_LEVER_SLOT)
        history.transition(ExtractionState.RUNNING, "右拨杆自动萃取", null)
        assertNull(history.observeRunning())
        history.transition(ExtractionState.ENDED_OBSERVED, "机器待机回报", 3000)

        val namedId = history.begin("factory-v3-001", slot = ShotHistory.RIGHT_LEVER_SLOT)
        history.transition(ExtractionState.RUNNING, "右拨杆自动萃取", null)
        assertNull(history.observeRunning())
        history.transition(ExtractionState.ENDED_OBSERVED, "目标液重停机", 2820)

        val reloaded = ShotHistory(disk, now = { 2_000_000L })
        assertEquals(2, reloaded.entries.size)
        assertEquals(ShotHistory.RIGHT_LEVER_SLOT, reloaded.entries.first { it.id == unnamedId }.slot)
        assertEquals(ShotHistory.LEVER_AUTO_CURVE_ID, reloaded.entries.first { it.id == unnamedId }.curveId)
        assertEquals(ShotHistory.RIGHT_LEVER_SLOT, reloaded.entries.first { it.id == namedId }.slot)
        assertEquals("factory-v3-001", reloaded.entries.first { it.id == namedId }.curveId)
        assertTrue(observed.isEmpty())
    }

    @Test fun reclassifyRightLeverToGenericOnlyAffectsSlot9Entries() {
        val disk = Memory()
        var serial = 0
        val history = ShotHistory(disk, now = { 3_000_000L }, newId = { "shot-${++serial}" })

        val appId = history.begin("factory-v3-001", slot = 7)
        history.transition(ExtractionState.ENDED_OBSERVED, "完成", 3000)

        val leverId = history.begin("factory-v3-001", slot = ShotHistory.RIGHT_LEVER_SLOT)
        history.transition(ExtractionState.RUNNING, "右拨杆自动萃取", null)
        history.reclassifyRightLeverToGeneric(leverId)
        history.reclassifyRightLeverToGeneric(appId)
        history.transition(ExtractionState.ENDED_OBSERVED, "机器待机回报", 3100)

        val reloaded = ShotHistory(disk, now = { 3_000_000L })
        assertEquals("factory-v3-001", reloaded.entries.first { it.id == appId }.curveId)
        assertEquals(ShotHistory.LEVER_AUTO_CURVE_ID, reloaded.entries.first { it.id == leverId }.curveId)
    }
}
