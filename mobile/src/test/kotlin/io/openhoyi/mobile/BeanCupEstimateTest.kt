package io.openhoyi.mobile

import android.graphics.Color
import android.view.Gravity
import io.openhoyi.bean.BatchBalance
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.InventoryEvent
import io.openhoyi.bean.InventoryEventKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class BeanCupEstimateTest {
    private fun batch(
        batchId: String = "batch-1",
        beanId: String = "bean-1",
        name: String = "Ethiopia",
        initialMg: Long = 250_000L,
        balanceMg: Long = 52_000L,
        roastedOn: LocalDate? = LocalDate.of(2026, 11, 1),
    ): BatchBalance = BatchBalance(
        batch = BeanBatch(
            id = batchId,
            bean = Bean(beanId, name),
            initialMg = initialMg,
            purchasedOn = LocalDate.of(2026, 11, 2),
            roastedOn = roastedOn,
            openedOn = LocalDate.of(2026, 11, 10),
        ),
        balanceMg = balanceMg,
    )

    private fun journalEntry(
        id: String,
        beanId: String,
        startedAtMs: Long,
        doseMg: Long?,
    ): BrewJournal.Entry = BrewJournal.Entry(
        observation = BrewJournal.Observation(
            id = id,
            curveId = "factory-v3-001",
            startedAtMs = startedAtMs,
            endedAtMs = startedAtMs + 30_000L,
            elapsedMs = 30_000L,
            status = "ENDED",
            reason = null,
            weightHundredthsGram = 3600,
        ),
        notes = BrewJournal.Notes(
            beanId = beanId,
            beanName = "Bean",
            doseMg = doseMg,
        ),
    )

    @Test
    fun doseFallbackPriorityUsesDefaultThenJournalThenLedgerThenBrewStyle() {
        val b = batch(initialMg = 250_000L, balanceMg = 100_000L)
        val journal = listOf(
            journalEntry("shot-old", "bean-1", 1000L, 19_000L),
            journalEntry("shot-new", "bean-1", 2000L, 20_000L),
        )
        val events = listOf(
            InventoryEvent("e1", "batch-1", 250_000L, 250_000L, InventoryEventKind.ADD),
            InventoryEvent("e2", "batch-1", -17_500L, 232_500L, InventoryEventKind.CONSUME),
            InventoryEvent("e3", "batch-1", -16_000L, 216_500L, InventoryEventKind.CONSUME),
        )
        val lookup = BeanCupEstimate.DoseLookup(journal, listOf(b), events)

        // 1. Explicit defaultDoseMg wins over journal, ledger, and brewStyle
        val fromDefault = lookup.resolveDose("bean-1", BeanMetadataStore.Metadata(defaultDoseMg = 18_500L, brewStyle = "HAND"))
        assertEquals(18_500L, fromDefault.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.DEFAULT_DOSE, fromDefault.source)

        // 2. Latest journal dose wins when defaultDoseMg is null
        val fromJournal = lookup.resolveDose("bean-1", BeanMetadataStore.Metadata(brewStyle = "HAND"))
        assertEquals(20_000L, fromJournal.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.JOURNAL_LAST, fromJournal.source)

        // 3. Latest CONSUME event wins when neither defaultDoseMg nor journal dose exists
        val ledgerOnlyLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(b), events)
        val fromLedger = ledgerOnlyLookup.resolveDose("bean-1", BeanMetadataStore.Metadata(brewStyle = "HAND"))
        assertEquals(16_000L, fromLedger.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.LEDGER_LAST, fromLedger.source)

        // 4. Brew style fallback when no history exists: HAND=15g, ESP/OMNI/blank=18g
        val emptyLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(b), emptyList())
        val hand = emptyLookup.resolveDose("bean-1", BeanMetadataStore.Metadata(brewStyle = "HAND"))
        assertEquals(15_000L, hand.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.BREW_STYLE_FALLBACK, hand.source)

        assertEquals(15_000L, BeanCupEstimate.fallbackDoseMg(" hand "))
        assertEquals(18_000L, BeanCupEstimate.fallbackDoseMg("ESP"))
        assertEquals(18_000L, BeanCupEstimate.fallbackDoseMg("OMNI"))
        assertEquals(18_000L, BeanCupEstimate.fallbackDoseMg(""))
        assertEquals(18_000L, BeanCupEstimate.fallbackDoseMg(null))
    }

    @Test
    fun floorDivisionLessThanOneCupDepletedAndPositiveAdjustmentAntiInversion() {
        val dose18 = BeanCupEstimate.ResolvedDose(18_000L, BeanCupEstimate.DoseSource.DEFAULT_DOSE)

        // Standard floor division: 52g / 18g = 2 cups, 250g / 18g = 13 cups, consumed = 198g
        val normal = BeanCupEstimate.estimate(250_000L, 52_000L, dose18)!!
        assertEquals(250_000L, normal.effectiveTotalMg)
        assertEquals(198_000L, normal.consumedMg)
        assertEquals(13, normal.totalCups)
        assertEquals(2, normal.remainingCups)
        assertFalse(normal.isLessThanOneCup)
        assertEquals("2", normal.remainingCupsDisplay)
        assertFalse(normal.useSingularUnit)

        // Less than 1 full cup (balanceMg > 0 && balanceMg < doseMg)
        val low = BeanCupEstimate.estimate(250_000L, 12_000L, dose18)!!
        assertEquals(0, low.remainingCups)
        assertEquals(13, low.totalCups)
        assertTrue(low.isLessThanOneCup)
        assertEquals("<1", low.remainingCupsDisplay)
        assertTrue(low.useSingularUnit)

        // Exact 1 full cup uses singular unit and is NOT less-than-one
        val exactOne = BeanCupEstimate.estimate(250_000L, 18_000L, dose18)!!
        assertEquals(1, exactOne.remainingCups)
        assertFalse(exactOne.isLessThanOneCup)
        assertEquals("1", exactOne.remainingCupsDisplay)
        assertTrue(exactOne.useSingularUnit)

        // Depleted batch (balance == 0, initial > 0): 0 / 13 cups, NOT warm-gold <1
        val empty = BeanCupEstimate.estimate(250_000L, 0L, dose18)!!
        assertEquals(0, empty.remainingCups)
        assertEquals(13, empty.totalCups)
        assertEquals(250_000L, empty.consumedMg)
        assertFalse(empty.isLessThanOneCup)
        assertEquals("0", empty.remainingCupsDisplay)

        // Positive inventory adjustment (balance > initial): effectiveTotalMg clamps to balance so remaining never exceeds total
        val toppedUp = BeanCupEstimate.estimate(200_000L, 300_000L, dose18)!!
        assertEquals(300_000L, toppedUp.effectiveTotalMg)
        assertEquals(0L, toppedUp.consumedMg)
        assertEquals(16, toppedUp.totalCups)
        assertEquals(16, toppedUp.remainingCups)
        assertEquals(1.0, toppedUp.remainingRatio, 1e-6)

        // Zero initial & zero balance: returns null (no cup estimate displayed)
        assertNull(BeanCupEstimate.estimate(0L, 0L, dose18))
    }

    @Test
    fun aggregatesTotalRemainingCupsAcrossActiveBatchesWithDistinctReferenceDoses() {
        val espBatch = batch(batchId = "b1", beanId = "esp", initialMg = 250_000L, balanceMg = 95_000L) // 95/18 = 5
        val handBatch = batch(batchId = "b2", beanId = "hand", initialMg = 200_000L, balanceMg = 75_000L) // 75/15 = 5
        val lessThanOne = batch(batchId = "b3", beanId = "low", initialMg = 250_000L, balanceMg = 10_000L) // <1 -> 0
        val emptyBatch = batch(batchId = "b4", beanId = "done", initialMg = 250_000L, balanceMg = 0L) // 0
        val customDoseBatch = batch(batchId = "b5", beanId = "custom", initialMg = 200_000L, balanceMg = 80_000L) // 80/20 = 4

        val all = listOf(espBatch, handBatch, lessThanOne, emptyBatch, customDoseBatch)
        val metaMap = mapOf(
            "esp" to BeanMetadataStore.Metadata(brewStyle = "ESP"),
            "hand" to BeanMetadataStore.Metadata(brewStyle = "HAND"),
            "low" to BeanMetadataStore.Metadata(brewStyle = "ESP"),
            "done" to BeanMetadataStore.Metadata(brewStyle = "ESP"),
            "custom" to BeanMetadataStore.Metadata(defaultDoseMg = 20_000L),
        )
        val lookup = BeanCupEstimate.DoseLookup(emptyList(), all, emptyList())
        assertEquals(14, BeanCupEstimate.totalRemainingCups(all, { metaMap[it] }, lookup))
        assertNull(BeanCupEstimate.totalRemainingCups(emptyList(), { null }, lookup))
    }

    @Test
    fun entryPreviewRespectsDefaultDoseAndBrewStyle() {
        val defaultEsp = BeanCupEstimate.estimateForEntry(250_000L, null, "")!!
        assertEquals(18_000L, defaultEsp.doseMg)
        assertEquals(13, defaultEsp.totalCups)

        val hand = BeanCupEstimate.estimateForEntry(250_000L, null, "HAND")!!
        assertEquals(15_000L, hand.doseMg)
        assertEquals(16, hand.totalCups)

        val explicit = BeanCupEstimate.estimateForEntry(250_000L, 20_000L, "HAND")!!
        assertEquals(20_000L, explicit.doseMg)
        assertEquals(12, explicit.totalCups)

        val tiny = BeanCupEstimate.estimateForEntry(10_000L, 18_000L, "ESP")!!
        assertTrue(tiny.isLessThanOneCup)
        assertEquals(0, tiny.totalCups)

        assertNull(BeanCupEstimate.estimateForEntry(null, 18_000L, "ESP"))
        assertNull(BeanCupEstimate.estimateForEntry(0L, 18_000L, "ESP"))
    }

    @Test
    fun editBatchPreviewUsesLiveBalanceAndFullFourLevelDoseFallback() {
        val b = batch(batchId = "batch-1", beanId = "bean-1", initialMg = 250_000L, balanceMg = 52_000L)
        val journal = listOf(journalEntry("shot-1", "bean-1", 2000L, 20_000L))
        val events = listOf(
            InventoryEvent("e1", "batch-1", 250_000L, 250_000L, InventoryEventKind.ADD),
            InventoryEvent("e2", "batch-1", -16_000L, 234_000L, InventoryEventKind.CONSUME),
        )
        val journalLookup = BeanCupEstimate.DoseLookup(journal, listOf(b), events)
        val ledgerLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(b), events)
        val emptyLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(b), emptyList())

        // Blank defaultDoseMg falls back to latest BrewJournal dose (20g): 52g / 20g = 2, 250g / 20g = 12
        val fromJournal = BeanCupEstimate.estimateForEditBatch(250_000L, 52_000L, null, "HAND", "bean-1", journalLookup)!!
        assertEquals(20_000L, fromJournal.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.JOURNAL_LAST, fromJournal.doseSource)
        assertEquals(2, fromJournal.remainingCups)
        assertEquals(12, fromJournal.totalCups)
        assertTrue(fromJournal.balanceMg < fromJournal.effectiveTotalMg)

        // Explicit defaultDoseMg typed in editor immediately overrides history
        val fromInput = BeanCupEstimate.estimateForEditBatch(250_000L, 52_000L, 18_000L, "HAND", "bean-1", journalLookup)!!
        assertEquals(18_000L, fromInput.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.DEFAULT_DOSE, fromInput.doseSource)
        assertEquals(2, fromInput.remainingCups)
        assertEquals(13, fromInput.totalCups)

        // Without journal, falls back to ledger CONSUME (16g)
        val fromLedger = BeanCupEstimate.estimateForEditBatch(250_000L, 52_000L, null, "HAND", "bean-1", ledgerLookup)!!
        assertEquals(16_000L, fromLedger.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.LEDGER_LAST, fromLedger.doseSource)

        // Without history, falls back to brewStyle (HAND = 15g)
        val fromStyle = BeanCupEstimate.estimateForEditBatch(250_000L, 10_000L, null, "HAND", "bean-1", emptyLookup)!!
        assertEquals(15_000L, fromStyle.doseMg)
        assertEquals(BeanCupEstimate.DoseSource.BREW_STYLE_FALLBACK, fromStyle.doseSource)
        assertTrue(fromStyle.isLessThanOneCup)
        assertEquals("<1", fromStyle.remainingCupsDisplay)
        assertEquals(16, fromStyle.totalCups)

        // Depleted batch (balance == 0): remaining 0 / total 13
        val depleted = BeanCupEstimate.estimateForEditBatch(250_000L, 0L, 18_000L, "ESP", "bean-1", emptyLookup)!!
        assertEquals(0, depleted.remainingCups)
        assertEquals("0", depleted.remainingCupsDisplay)
        assertFalse(depleted.isLessThanOneCup)
        assertEquals(13, depleted.totalCups)
    }

    @Test
    fun inventoryCupSummaryAvoidsZeroCupsWhenStockRemainsPositive() {
        val low1 = batch(batchId = "b1", beanId = "esp1", initialMg = 250_000L, balanceMg = 10_000L)
        val low2 = batch(batchId = "b2", beanId = "esp2", initialMg = 250_000L, balanceMg = 12_000L)
        val empty = batch(batchId = "b3", beanId = "esp3", initialMg = 250_000L, balanceMg = 0L)
        val normal = batch(batchId = "b4", beanId = "esp4", initialMg = 250_000L, balanceMg = 54_000L) // 3 cups

        // Single bag with 10g (< 18g) -> isLessThanOneCup = true (renders "<1 cup", not "~0 cups")
        val singleLowLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(low1), emptyList())
        val singleLowSummary = BeanCupEstimate.summarizeInventoryCups(listOf(low1), { null }, singleLowLookup)!!
        assertEquals(0, singleLowSummary.totalRemainingCups)
        assertTrue(singleLowSummary.isLessThanOneCup)

        // Multiple bags each < 1 cup (totalBalanceMg = 22g > 0, summed whole cups = 0) -> isLessThanOneCup = true
        val multiLowLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(low1, low2), emptyList())
        val multiLowSummary = BeanCupEstimate.summarizeInventoryCups(listOf(low1, low2), { null }, multiLowLookup)!!
        assertEquals(0, multiLowSummary.totalRemainingCups)
        assertTrue(multiLowSummary.isLessThanOneCup)

        // Zero total remaining weight -> null (omit cup suffix)
        val emptyLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(empty), emptyList())
        assertNull(BeanCupEstimate.summarizeInventoryCups(listOf(empty), { null }, emptyLookup))
        assertNull(BeanCupEstimate.summarizeInventoryCups(emptyList(), { null }, emptyLookup))

        // Positive whole cups -> isLessThanOneCup = false
        val normalLookup = BeanCupEstimate.DoseLookup(emptyList(), listOf(low1, normal), emptyList())
        val normalSummary = BeanCupEstimate.summarizeInventoryCups(listOf(low1, normal), { null }, normalLookup)!!
        assertEquals(3, normalSummary.totalRemainingCups)
        assertFalse(normalSummary.isLessThanOneCup)
    }

    @Test
    fun dotMatrixSupportsLessThanGlyphAndPreservesWarmGoldColors() {
        val glyph = StudioDotMatrixView.glyphOrNull('<')
        assertNotNull(glyph)
        assertEquals(7, glyph!!.size)
        val width = glyph[0].length
        assertTrue(width >= 4)
        assertTrue(glyph.all { it.length == width })
        assertTrue(glyph.any { it.contains('1') })
        // Symmetric chevron vertically around row 3
        assertEquals(glyph[0], glyph[6])
        assertEquals(glyph[1], glyph[5])
        assertEquals(glyph[2], glyph[4])

        // Neutral dark porcelain ink upgrades to pure black; OLED white & warm gold stay verbatim
        assertEquals(Color.BLACK, StudioDotMatrixView.resolvedLitColor(0xFF0D0D0F.toInt()))
        assertEquals(Color.WHITE, StudioDotMatrixView.resolvedLitColor(Color.WHITE))
        assertEquals(BeanDetailBentoTokens.WARM_GOLD_LIGHT, StudioDotMatrixView.resolvedLitColor(BeanDetailBentoTokens.WARM_GOLD_LIGHT))
        assertEquals(BeanDetailBentoTokens.WARM_GOLD_DARK, StudioDotMatrixView.resolvedLitColor(BeanDetailBentoTokens.WARM_GOLD_DARK))
    }

    @Test
    fun freshnessDatesCardNeverRepeatsPhaseBadgeAndProvidesRoastDayFallbackWhenWindowUnset() {
        val roast = LocalDate.of(2026, 10, 1)
        val today = LocalDate.of(2026, 10, 11)
        val metaWithWindow = BeanMetadataStore.Metadata(restDays = 7, peakDays = 45)
        val phaseDecline = BeanMetadataStore.BeanPhaseInfo(
            phase = BeanMetadataStore.BeanPhase.DECLINE,
            daysSinceRoast = 94,
            daysRemainingInPhase = null,
            daysPastPeak = 49,
            restDays = 7,
            peakDays = 45,
        )
        val withTimeline = BeanFreshnessDatesModel.build(
            purchasedOn = LocalDate.of(2026, 10, 2),
            effectiveRoastedOn = roast,
            effectiveOpenedOn = LocalDate.of(2026, 10, 10),
            beanMeta = metaWithWindow,
            phaseInfo = phaseDecline,
            today = today,
        )
        assertTrue(withTimeline.showTimeline)
        assertNull(withTimeline.daysSinceRoastFallback)
        assertFalse(withTimeline.showPhaseBadgeInDatesGrid)
        assertEquals(3, withTimeline.dates.size)
        assertFalse(withTimeline.dates[0].editable)
        assertTrue(withTimeline.dates[1].editable)
        assertTrue(withTimeline.dates[2].editable)

        // Plain bean with roast date but no restDays/peakDays: hides empty timeline, shows "Day 10 post-roast" fallback
        val withoutTimeline = BeanFreshnessDatesModel.build(
            purchasedOn = LocalDate.of(2026, 10, 2),
            effectiveRoastedOn = roast,
            effectiveOpenedOn = null,
            beanMeta = BeanMetadataStore.Metadata(),
            phaseInfo = BeanMetadataStore.BeanPhaseInfo(BeanMetadataStore.BeanPhase.UNKNOWN, daysSinceRoast = 10),
            today = today,
        )
        assertFalse(withoutTimeline.showTimeline)
        assertEquals(10, withoutTimeline.daysSinceRoastFallback)
        assertFalse(withoutTimeline.showPhaseBadgeInDatesGrid)

        // Roasted today -> fallback 0
        val roastedToday = BeanFreshnessDatesModel.build(
            purchasedOn = null,
            effectiveRoastedOn = today,
            effectiveOpenedOn = null,
            beanMeta = BeanMetadataStore.Metadata(),
            phaseInfo = BeanMetadataStore.BeanPhaseInfo(BeanMetadataStore.BeanPhase.UNKNOWN, daysSinceRoast = 0),
            today = today,
        )
        assertFalse(roastedToday.showTimeline)
        assertEquals(0, roastedToday.daysSinceRoastFallback)

        // No roast date or future roast date -> no fallback
        val noRoast = BeanFreshnessDatesModel.build(
            purchasedOn = null,
            effectiveRoastedOn = null,
            effectiveOpenedOn = null,
            beanMeta = BeanMetadataStore.Metadata(),
            phaseInfo = BeanMetadataStore.BeanPhaseInfo(BeanMetadataStore.BeanPhase.UNKNOWN),
            today = today,
        )
        assertNull(noRoast.daysSinceRoastFallback)

        val futureRoast = BeanFreshnessDatesModel.build(
            purchasedOn = null,
            effectiveRoastedOn = today.plusDays(2),
            effectiveOpenedOn = null,
            beanMeta = BeanMetadataStore.Metadata(),
            phaseInfo = BeanMetadataStore.BeanPhaseInfo(BeanMetadataStore.BeanPhase.UNKNOWN),
            today = today,
        )
        assertNull(futureRoast.daysSinceRoastFallback)
    }

    @Test
    fun classicDualMetricRowBottomAlignsDenominatorWithoutNestedBaselineConflict() {
        // Classic inline: never enables conflicting nested LinearLayout baseline alignment;
        // anchors denominator to Gravity.BOTTOM with subtle optical bottom margin (3dp) so it
        // aligns with the 32sp main number baseline instead of floating at the top.
        val classicInline = DualMetricRowLayoutPolicy.resolve(studio = false, inline = true)
        assertTrue(classicInline.inline)
        assertFalse(classicInline.baselineAligned)
        assertEquals(Gravity.BOTTOM, classicInline.gravity)
        assertEquals(6, classicInline.suffixMarginStartDp)
        assertEquals(0, classicInline.suffixTopMarginDp)
        assertEquals(3, classicInline.suffixBottomMarginDp)

        // Classic stacked (narrow width): cleanly stacks denominator below main metric with zero bottom lift.
        val classicStacked = DualMetricRowLayoutPolicy.resolve(studio = false, inline = false)
        assertFalse(classicStacked.inline)
        assertFalse(classicStacked.baselineAligned)
        assertEquals(Gravity.START, classicStacked.gravity)
        assertEquals(0, classicStacked.suffixMarginStartDp)
        assertEquals(4, classicStacked.suffixTopMarginDp)
        assertEquals(0, classicStacked.suffixBottomMarginDp)

        // Studio inline & stacked remain unchanged (already verified on device).
        val studioInline = DualMetricRowLayoutPolicy.resolve(studio = true, inline = true)
        assertFalse(studioInline.baselineAligned)
        assertEquals(Gravity.BOTTOM, studioInline.gravity)
        assertEquals(1, studioInline.suffixBottomMarginDp)

        val studioStacked = DualMetricRowLayoutPolicy.resolve(studio = true, inline = false)
        assertFalse(studioStacked.baselineAligned)
        assertEquals(Gravity.START, studioStacked.gravity)
        assertEquals(4, studioStacked.suffixTopMarginDp)
        assertEquals(0, studioStacked.suffixBottomMarginDp)
    }
}
