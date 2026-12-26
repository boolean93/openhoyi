package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeanDialInNoteTest {
    private val zhLabels = BeanDialInNote.Labels(
        lastCupPrefix = "上杯",
        grindFormat = "磨 %1\$s",
        nextPrefix = "下杯：%1\$s",
        ratingGood = "满意",
        ratingOk = "一般",
        ratingBad = "不满意",
    )

    private val enLabels = BeanDialInNote.Labels(
        lastCupPrefix = "Last",
        grindFormat = "Grind %1\$s",
        nextPrefix = "Next: %1\$s",
        ratingGood = "Good",
        ratingOk = "Okay",
        ratingBad = "Poor",
    )

    private fun entry(
        id: String,
        startedAtMs: Long,
        beanId: String? = "bean-1",
        beanName: String? = "耶加雪菲",
        doseMg: Long? = 18_000L,
        weightHundredthsGram: Int? = 3620,
        observedMachineElapsedSeconds: Int? = 29,
        elapsedMs: Long? = 29_400L,
        machineTimingInterrupted: Boolean? = false,
        status: String = "ENDED",
        grind: String = "",
        nextAdjustment: String = "",
        rating: Int? = null,
        taste: String = "",
    ): BrewJournal.Entry = BrewJournal.Entry(
        observation = BrewJournal.Observation(
            id = id,
            curveId = "curve-1",
            startedAtMs = startedAtMs,
            endedAtMs = startedAtMs + (elapsedMs ?: 29_000L),
            elapsedMs = elapsedMs,
            status = status,
            reason = "done",
            weightHundredthsGram = weightHundredthsGram,
            observedMachineElapsedSeconds = observedMachineElapsedSeconds,
            timingEvidenceVersion = 1,
            machineTimingInterrupted = machineTimingInterrupted,
        ),
        notes = BrewJournal.Notes(
            beanId = beanId,
            beanName = beanName,
            doseMg = doseMg,
            grind = grind,
            taste = taste,
            nextAdjustment = nextAdjustment,
            rating = rating,
        ),
    )

    @Test
    fun hidesCompletelyWhenNoGrindOrNextAdjustmentRecorded() {
        val entriesWithoutDialIn = listOf(
            entry("s-1", 1000L, taste = "花香明显", rating = 5),
            entry("s-2", 2000L, status = "NOT_STARTED", grind = "18格", nextAdjustment = "忽略未启动"),
            entry("s-3", 3000L, beanId = "other-bean", beanName = "其他豆", grind = "15格", nextAdjustment = "其他豆建议"),
        )

        assertNull(BeanDialInNote.resolve("bean-1", entriesWithoutDialIn, metadataLastGrind = null))
        assertNull(BeanDialInNote.resolve("bean-1", entriesWithoutDialIn, metadataLastGrind = "   "))
        assertNull(BeanDialInNote.resolve("", entriesWithoutDialIn, metadataLastGrind = "18"))
        assertNull(BeanDialInNote.format(null, zhLabels))
        assertNull(
            BeanDialInNote.format(
                BeanDialInNote.Snapshot(
                    doseMg = 18_000L,
                    yieldHundredthsGram = 3600,
                    durationSeconds = 28,
                    grind = null,
                    rating = 5,
                    nextAdjustment = null,
                ),
                zhLabels,
            ),
        )
    }

    @Test
    fun resolvesLatestActionableShotAndFormatsFullZhAndEnSummary() {
        val entries = listOf(
            entry("old", 1000L, grind = "20格", nextAdjustment = "旧建议", rating = 1),
            entry(
                "latest-noted",
                2000L,
                doseMg = 18_000L,
                weightHundredthsGram = 3620,
                observedMachineElapsedSeconds = 29,
                grind = "18格",
                rating = 5,
                nextAdjustment = "调细 0.5 格，拉长前浸 2 秒提甜",
            ),
            // Newer shot with neither grind nor nextAdjustment does not erase latest recorded dial-in note
            entry("newer-unnoted", 3000L, grind = "", nextAdjustment = "", taste = "急着喝没记"),
        )

        val snapshot = BeanDialInNote.resolve("bean-1", entries, metadataLastGrind = "19格")
        assertNotNull(snapshot)
        assertEquals("18格", snapshot!!.grind)
        assertEquals("调细 0.5 格，拉长前浸 2 秒提甜", snapshot.nextAdjustment)

        val zh = BeanDialInNote.format(snapshot, zhLabels)!!
        assertEquals("上杯 18g → 36.2g (1:2.0) · 29s · 磨 18格 · 满意", zh.summaryLine)
        assertEquals("下杯：调细 0.5 格，拉长前浸 2 秒提甜", zh.nextLine)

        val en = BeanDialInNote.format(snapshot.copy(grind = "18", nextAdjustment = "Grind 0.5 finer"), enLabels)!!
        assertEquals("Last 18g → 36.2g (1:2.0) · 29s · Grind 18 · Good", en.summaryLine)
        assertEquals("Next: Grind 0.5 finer", en.nextLine)
    }

    @Test
    fun formatsPartialFieldsWithoutEmptyPlaceholdersOrDanglingSeparators() {
        // 1. Metadata fallback grind only (zero journal shots)
        val metaOnly = BeanDialInNote.resolve("bean-1", emptyList(), metadataLastGrind = "2.4")
        val metaZh = BeanDialInNote.format(metaOnly, zhLabels)!!
        assertEquals("上杯 磨 2.4", metaZh.summaryLine)
        assertNull(metaZh.nextLine)

        // 2. Next adjustment only (all cup metrics & grind absent -> summaryLine is null)
        val nextOnlyShot = entry(
            id = "s-next",
            startedAtMs = 1000L,
            doseMg = null,
            weightHundredthsGram = null,
            observedMachineElapsedSeconds = null,
            elapsedMs = null,
            grind = "",
            rating = null,
            nextAdjustment = "水温降到 91℃",
        )
        val nextOnly = BeanDialInNote.format(BeanDialInNote.resolve("bean-1", listOf(nextOnlyShot)), zhLabels)!!
        assertNull(nextOnly.summaryLine)
        assertEquals("下杯：水温降到 91℃", nextOnly.nextLine)

        // 3. Missing yield and rating, interrupted timing omitted
        val missingYieldShot = entry(
            id = "s-noyield",
            startedAtMs = 2000L,
            doseMg = 18_500L,
            weightHundredthsGram = null,
            observedMachineElapsedSeconds = 12,
            machineTimingInterrupted = true,
            grind = "17.5",
            rating = null,
            nextAdjustment = "",
        )
        val missingYield = BeanDialInNote.format(BeanDialInNote.resolve("bean-1", listOf(missingYieldShot)), zhLabels)!!
        assertEquals("上杯 18.5g · 磨 17.5", missingYield.summaryLine)
        assertNull(missingYield.nextLine)

        // 4. Whole yield strips .0, elapsedMs fallback when observedMachineElapsedSeconds is null, rating 1 & 3
        val okShot = entry(
            id = "s-ok",
            startedAtMs = 3000L,
            doseMg = 18_000L,
            weightHundredthsGram = 3600,
            observedMachineElapsedSeconds = null,
            elapsedMs = 31_200L,
            grind = "19",
            rating = 3,
        )
        val okFormatted = BeanDialInNote.format(BeanDialInNote.resolve("bean-1", listOf(okShot)), zhLabels)!!
        assertEquals("上杯 18g → 36g (1:2.0) · 31s · 磨 19 · 一般", okFormatted.summaryLine)

        val badFormatted = BeanDialInNote.format(
            BeanDialInNote.resolve("bean-1", listOf(okShot.copy(notes = okShot.notes.copy(rating = 1)))),
            enLabels,
        )!!
        assertEquals("Last 18g → 36g (1:2.0) · 31s · Grind 19 · Poor", badFormatted.summaryLine)
    }

    @Test
    fun expandStateTogglesOnlyWhenOverflowingAndResetsOnBeanSwitch() {
        val state = BeanDialInNote.ExpandState()
        state.selectKey("bean-1")
        assertFalse(state.expanded)
        assertEquals(BeanDialInNote.COLLAPSED_MAX_LINES, state.maxLines())

        // Non-overflowing note does not toggle
        assertFalse(state.toggle(canExpand = false))
        assertFalse(state.expanded)

        // Overflowing note expands then collapses
        assertTrue(state.toggle(canExpand = true))
        assertTrue(state.expanded)
        assertEquals(Int.MAX_VALUE, state.maxLines())

        assertTrue(state.toggle(canExpand = true))
        assertFalse(state.expanded)
        assertEquals(BeanDialInNote.COLLAPSED_MAX_LINES, state.maxLines())

        // Selecting a different bean resets expanded state back to collapsed
        assertTrue(state.toggle(canExpand = true))
        assertTrue(state.expanded)
        state.selectKey("bean-1")
        assertTrue(state.expanded)
        state.selectKey("bean-2")
        assertFalse(state.expanded)
        assertEquals(BeanDialInNote.COLLAPSED_MAX_LINES, state.maxLines())
    }

    @Test
    fun expandStateTracksGenerationAndRejectsStaleOverflowUpdatesDuringBeanSwitches() {
        val state = BeanDialInNote.ExpandState()
        val longText = "下杯：调细 0.5 格，前浸延长 2 秒，水温保持 92.5℃，观察 10 秒出液状态后再微调尾段降压"
        val shortText = "下杯：保持当前参数"

        // 1. First render with >2-line note: initial collapsed state hides toggle until async overflow runs
        val t1 = state.bindContent("bean-long", longText)
        assertFalse(state.uiState().showToggle)
        assertTrue(state.updateOverflow(t1, longText, overflowing = true))
        assertTrue(state.uiState().showToggle)
        assertFalse(state.uiState().expanded)
        // Duplicate overflow check with same value is a no-op (prevents redundant layout loops)
        assertFalse(state.updateOverflow(t1, longText, overflowing = true))

        // 2. Switch to short/empty bean: stale token from bean-long must be rejected
        val t2 = state.bindContent("bean-short", shortText)
        assertFalse(state.uiState().showToggle)
        assertFalse(state.updateOverflow(t1, longText, overflowing = true))
        assertFalse(state.updateOverflow(t2, longText, overflowing = true))
        assertFalse(state.uiState().showToggle)

        // 3. Switch back to long bean, expand, switch away, then switch back: resets cleanly and re-detects overflow
        val t3 = state.bindContent("bean-long", longText)
        assertTrue(state.updateOverflow(t3, longText, overflowing = true))
        assertTrue(state.toggle())
        assertTrue(state.uiState().expanded)
        assertEquals(Int.MAX_VALUE, state.uiState().maxLines)
        // While expanded, overflow updates are ignored so collapse button stays intact
        assertFalse(state.updateOverflow(t3, longText, overflowing = false))

        state.bindContent("bean-none", null)
        assertFalse(state.uiState().showToggle)
        assertFalse(state.uiState().expanded)

        val t4 = state.bindContent("bean-long", longText)
        assertFalse(state.uiState().expanded)
        assertFalse(state.uiState().showToggle)
        assertTrue(state.updateOverflow(t4, longText, overflowing = true))
        assertTrue(state.uiState().showToggle)

        // 4. Width change (e.g. tablet rotation) makes note fit in <=2 lines: hides toggle cleanly
        assertTrue(state.updateOverflow(t4, longText, overflowing = false))
        assertFalse(state.uiState().showToggle)
    }
}
