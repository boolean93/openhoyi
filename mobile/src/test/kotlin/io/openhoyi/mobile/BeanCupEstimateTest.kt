package io.openhoyi.mobile

import android.graphics.Color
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
    fun freshnessDatesCardNeverRepeatsPhaseBadgeInsideDatesGrid() {
        val roast = LocalDate.of(2026, 10, 1)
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
        )
        assertTrue(withTimeline.showTimeline)
        assertFalse(withTimeline.showPhaseBadgeInDatesGrid)
        assertEquals(3, withTimeline.dates.size)
        assertFalse(withTimeline.dates[0].editable)
        assertTrue(withTimeline.dates[1].editable)
        assertTrue(withTimeline.dates[2].editable)

        val withoutTimeline = BeanFreshnessDatesModel.build(
            purchasedOn = LocalDate.of(2026, 10, 2),
            effectiveRoastedOn = roast,
            effectiveOpenedOn = null,
            beanMeta = BeanMetadataStore.Metadata(),
            phaseInfo = BeanMetadataStore.BeanPhaseInfo(BeanMetadataStore.BeanPhase.UNKNOWN, daysSinceRoast = 10),
        )
        assertFalse(withoutTimeline.showTimeline)
        assertFalse(withoutTimeline.showPhaseBadgeInDatesGrid)
        assertEquals(3, withoutTimeline.dates.size)
    }
}
