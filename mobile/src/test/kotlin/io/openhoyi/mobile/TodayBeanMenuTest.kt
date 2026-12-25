package io.openhoyi.mobile

import io.openhoyi.bean.BatchBalance
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class TodayBeanMenuTest {
    private val today = LocalDate.of(2026, 12, 25)

    private fun batchSource(
        id: String,
        beanId: String = "bean-$id",
        beanName: String = "Bean $id",
        balanceMg: Long = 180_000L,
        roastedOn: LocalDate? = today.minusDays(10),
        openedOn: LocalDate? = null,
        meta: BeanMetadataStore.Metadata = BeanMetadataStore.Metadata(),
        batchMeta: BeanMetadataStore.BatchMetadata = BeanMetadataStore.BatchMetadata(),
        resolvedCurveId: String? = null,
    ): TodayBeanMenuLogic.BatchSource = TodayBeanMenuLogic.BatchSource(
        balance = BatchBalance(
            batch = BeanBatch(
                id = id,
                bean = Bean(beanId, beanName),
                initialMg = maxOf(balanceMg, 250_000L),
                roastedOn = roastedOn,
                openedOn = openedOn,
            ),
            balanceMg = balanceMg,
        ),
        beanMeta = meta,
        batchMeta = batchMeta,
        resolvedDefaultCurveId = resolvedCurveId,
    )

    @Test
    fun filteringExcludesArchivedZeroBalanceDoneAndHiddenBatchesIndependently() {
        val sources = listOf(
            batchSource("active-1", balanceMg = 120_000L),
            batchSource("archived-2", balanceMg = 120_000L, batchMeta = BeanMetadataStore.BatchMetadata(archived = true)),
            batchSource("empty-3", balanceMg = 0L),
            batchSource("done-4", balanceMg = 50_000L, batchMeta = BeanMetadataStore.BatchMetadata(storageStatus = BeanMetadataStore.STATUS_DONE)),
            batchSource("hidden-5", balanceMg = 80_000L),
        )

        val catalog = TodayBeanMenuLogic.buildCatalog(
            sources = sources,
            hiddenBatchIds = setOf("hidden-5"),
            today = today,
        )

        assertEquals(listOf("active-1", "hidden-5"), catalog.eligibleItems.map { it.batchId })
        assertEquals(listOf("active-1"), catalog.visibleItems.map { it.batchId })
    }

    @Test
    fun sortingPrioritizesPinnedThenMostRecentOpenedOrRoastDateThenInventoryOrder() {
        val sources = listOf(
            batchSource("old", roastedOn = today.minusDays(20), openedOn = null),
            batchSource("pinned-old", roastedOn = today.minusDays(30), meta = BeanMetadataStore.Metadata(pinned = true)),
            batchSource("recent-open", roastedOn = today.minusDays(18), openedOn = today.minusDays(1)),
            batchSource("no-date-a", roastedOn = null, openedOn = null),
            batchSource("no-date-b", roastedOn = null, openedOn = null),
            batchSource("recent-roast", roastedOn = today.minusDays(3), openedOn = null),
        )

        val catalog = TodayBeanMenuLogic.buildCatalog(sources, emptySet(), today)
        assertEquals(
            listOf("pinned-old", "recent-open", "recent-roast", "old", "no-date-a", "no-date-b"),
            catalog.visibleItems.map { it.batchId },
        )
    }

    @Test
    fun emptyInventoryAndAllHiddenProduceEmptyVisibleCatalog() {
        val emptyCatalog = TodayBeanMenuLogic.buildCatalog(emptyList(), emptySet(), today)
        assertTrue(emptyCatalog.eligibleItems.isEmpty())
        assertTrue(emptyCatalog.visibleItems.isEmpty())

        val allHidden = TodayBeanMenuLogic.buildCatalog(
            sources = listOf(batchSource("only-one")),
            hiddenBatchIds = setOf("only-one"),
            today = today,
        )
        assertEquals(1, allHidden.eligibleItems.size)
        assertTrue(allHidden.visibleItems.isEmpty())
    }

    @Test
    fun lastCupBadgeBoundaryMatchesDefault18gAndCustomDoseAndExcludesZero() {
        // Default 18g dose => threshold 36,000 mg
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 0L, defaultDoseMg = null))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = -1_000L, defaultDoseMg = null))
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 1L, defaultDoseMg = null))
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 35_999L, defaultDoseMg = null))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 36_000L, defaultDoseMg = null))

        // Custom 15g dose => threshold 30,000 mg
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 29_999L, defaultDoseMg = 15_000L))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 30_000L, defaultDoseMg = 15_000L))

        // Custom 20g dose => threshold 40,000 mg
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 39_999L, defaultDoseMg = 20_000L))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 40_000L, defaultDoseMg = 20_000L))

        // Non-positive custom dose safely falls back to 18g
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 35_000L, defaultDoseMg = 0L))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 36_000L, defaultDoseMg = 0L))
    }

    @Test
    fun dotMatrixBadgeFormatsRoastDaysAndFallsBackToZeroPaddedIndex() {
        assertEquals("D+00", TodayBeanMenuLogic.formatDotMatrixBadge(0, 1))
        assertEquals("D+05", TodayBeanMenuLogic.formatDotMatrixBadge(5, 1))
        assertEquals("D+08", TodayBeanMenuLogic.formatDotMatrixBadge(8, 2))
        assertEquals("D+12", TodayBeanMenuLogic.formatDotMatrixBadge(12, 3))
        assertEquals("D+120", TodayBeanMenuLogic.formatDotMatrixBadge(120, 4))

        // Missing or negative roast days gracefully fall back to sequential card number
        assertEquals("01", TodayBeanMenuLogic.formatDotMatrixBadge(null, 1))
        assertEquals("02", TodayBeanMenuLogic.formatDotMatrixBadge(null, 2))
        assertEquals("12", TodayBeanMenuLogic.formatDotMatrixBadge(null, 12))
        assertEquals("03", TodayBeanMenuLogic.formatDotMatrixBadge(-1, 3))
    }

    @Test
    fun menuPhaseShowsOnlyRestingPeakDeclineWithValidRoastDate() {
        val sources = listOf(
            batchSource(
                "resting",
                roastedOn = today.minusDays(3),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "peak",
                roastedOn = today.minusDays(12),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "decline",
                roastedOn = today.minusDays(35),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "no-roast",
                roastedOn = null,
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "no-window",
                roastedOn = today.minusDays(10),
                meta = BeanMetadataStore.Metadata(restDays = null, peakDays = null),
            ),
        )
        val byId = TodayBeanMenuLogic.buildCatalog(sources, emptySet(), today)
            .visibleItems.associateBy { it.batchId }

        assertEquals(BeanMetadataStore.BeanPhase.RESTING, byId.getValue("resting").phase)
        assertTrue(byId.getValue("resting").hasMenuPhase)
        assertEquals(3, byId.getValue("resting").daysSinceRoast)

        assertEquals(BeanMetadataStore.BeanPhase.PEAK, byId.getValue("peak").phase)
        assertTrue(byId.getValue("peak").hasMenuPhase)
        assertEquals(12, byId.getValue("peak").daysSinceRoast)

        assertEquals(BeanMetadataStore.BeanPhase.DECLINE, byId.getValue("decline").phase)
        assertTrue(byId.getValue("decline").hasMenuPhase)
        assertEquals(35, byId.getValue("decline").daysSinceRoast)

        assertFalse(byId.getValue("no-roast").hasMenuPhase)
        assertNull(byId.getValue("no-roast").daysSinceRoast)

        assertFalse(byId.getValue("no-window").hasMenuPhase)
        assertEquals(10, byId.getValue("no-window").daysSinceRoast)
    }

    @Test
    fun dotMatrixViewSupportsDAndPlus5x7Glyphs() {
        val dGlyph = StudioDotMatrixView.glyphOrNull('D')
        val plusGlyph = StudioDotMatrixView.glyphOrNull('+')
        assertNotNull(dGlyph)
        assertNotNull(plusGlyph)
        assertArrayEquals(
            arrayOf("11110", "10001", "10001", "10001", "10001", "10001", "11110"),
            dGlyph,
        )
        assertArrayEquals(
            arrayOf("00000", "00100", "00100", "11111", "00100", "00100", "00000"),
            plusGlyph,
        )
        assertEquals(7, dGlyph!!.size)
        assertEquals(7, plusGlyph!!.size)
        assertTrue(dGlyph.all { it.length == 5 })
        assertTrue(plusGlyph.all { it.length == 5 })
    }

    @Test
    fun morandiPaletteNocturnalAndLightAreDeterministicPairedAndSafeOnMinValueHash() {
        assertEquals(StudioMorandiPalette.swatches.size, StudioMorandiPalette.nocturnalSwatches.size)
        val expectedDark = setOf(
            0xFF2F3D4D.toInt(),
            0xFF4A3337.toInt(),
            0xFF473D30.toInt(),
            0xFF3A354B.toInt(),
            0xFF323F2E.toInt(),
        )
        assertEquals(expectedDark, StudioMorandiPalette.nocturnalSwatches.toSet())

        val seeds = listOf("batch-1", "batch-2", "batch-3", "polygenelubricants", "")
        seeds.forEach { seed ->
            val light1 = StudioMorandiPalette.forSeed(seed)
            val light2 = StudioMorandiPalette.forSeed(seed)
            val dark1 = StudioMorandiPalette.forSeedNocturnal(seed)
            val dark2 = StudioMorandiPalette.forSeedNocturnal(seed)
            assertEquals(light1, light2)
            assertEquals(dark1, dark2)
            assertNotEquals(light1, dark1)
            val lightIdx = StudioMorandiPalette.swatches.indexOf(light1)
            val darkIdx = StudioMorandiPalette.nocturnalSwatches.indexOf(dark1)
            assertTrue(lightIdx in 0..4)
            assertEquals("Light and nocturnal Morandi indices must stay paired for $seed", lightIdx, darkIdx)
        }
    }

    @Test
    fun layoutPolicyAdaptsAcrossViewportWidthsCountsAndLargeFontDotPitch() {
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.EMPTY, TodayBeanMenuLayoutPolicy.resolve(1024, 0).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.PHONE_VERTICAL, TodayBeanMenuLayoutPolicy.resolve(412, 4).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_CENTERED_1, TodayBeanMenuLayoutPolicy.resolve(1024, 1).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_PAIR_2, TodayBeanMenuLayoutPolicy.resolve(1024, 2).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_TRIPLE_3, TodayBeanMenuLayoutPolicy.resolve(1024, 3).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_QUAD_4, TodayBeanMenuLayoutPolicy.resolve(1024, 4).mode)

        val carousel = TodayBeanMenuLayoutPolicy.resolve(1024, 6)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_CAROUSEL, carousel.mode)
        assertTrue(carousel.showCarouselHint)
        assertEquals(3.65f, carousel.visibleCarouselCards, 0.001f)

        // Medium width (600-719dp) degrades gracefully to carousel for 3+ beans
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_PAIR_2, TodayBeanMenuLayoutPolicy.resolve(660, 2).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_CAROUSEL, TodayBeanMenuLayoutPolicy.resolve(660, 3).mode)

        // Large font reduces dot pitch by 10% to prevent D+NN clipping or wrapping
        val normalPitch = TodayBeanMenuLayoutPolicy.resolve(1024, 4, fontScale = 1.0f).dotPitchSp
        val largePitch = TodayBeanMenuLayoutPolicy.resolve(1024, 4, fontScale = 1.1f).dotPitchSp
        assertEquals(normalPitch * 0.9f, largePitch, 0.001f)
    }

    @Test
    fun extractionWakeupGuardFiresOnlyOnIdleToActiveTransitionAndAvoidsDuplicates() {
        val guard = TodayMenuExtractionWakeupGuard()

        // First observation idle -> NONE
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        // Transition idle -> controlled shot active -> fires ONCE
        assertEquals(TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION, guard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        // Repeated polling while still active -> NONE
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        // Returns to idle -> re-arms
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        // Next passive manual shot handled by ManualShotPresentationGate -> NONE (ThemedActivity opens PassiveExtractionHostActivity)
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = true, manualGateActive = true))
        // Still active -> NONE
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = true, manualGateActive = true))
        // Returns to idle -> re-arms
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        // Passive manual shot WITHOUT gate -> opens main extraction
        assertEquals(TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION, guard.observe(shotActive = false, manualShotActive = true, manualGateActive = false))

        // Entering the menu while an extraction is ALREADY running must NOT spuriously jump
        val alreadyActiveGuard = TodayMenuExtractionWakeupGuard()
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, alreadyActiveGuard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, alreadyActiveGuard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        // After it ends and a brand new shot begins, it fires cleanly
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, alreadyActiveGuard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION, alreadyActiveGuard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
    }

    @Test
    fun preferencesPersistBarSignatureAndHiddenIdsWithSanitization() {
        var storedSignature: String? = null
        var storedHidden: Set<String> = emptySet()
        val prefs = TodayMenuPreferences(object : TodayMenuPreferences.Storage {
            override fun readBarSignature(): String? = storedSignature
            override fun writeBarSignature(value: String): Boolean {
                storedSignature = value
                return true
            }
            override fun readHiddenBatchIds(): Set<String> = storedHidden
            override fun writeHiddenBatchIds(ids: Set<String>): Boolean {
                storedHidden = ids
                return true
            }
        })

        // Defaults
        assertEquals("HOYI BAR", prefs.barSignature())
        assertTrue(prefs.hiddenBatchIds().isEmpty())

        // Blank falls back to default; control chars stripped & trimmed
        assertEquals("HOYI BAR", prefs.setBarSignature("   "))
        assertEquals("HOME COFFEE BAR", prefs.setBarSignature("  HOME\nCOFFEE\tBAR  "))
        assertEquals("HOME COFFEE BAR", prefs.barSignature())

        // Independent hidden batch set toggle
        assertEquals(setOf("b1"), prefs.setBatchHidden("b1", true))
        assertTrue(prefs.isBatchHidden("b1"))
        assertEquals(setOf("b1", "b2"), prefs.setBatchHidden("b2", true))
        assertEquals(setOf("b2"), prefs.setBatchHidden("b1", false))
        assertFalse(prefs.isBatchHidden("b1"))
        assertTrue(prefs.clearHiddenBatches().isEmpty())
    }

    @Test
    fun terroirStoryFormattingAndBurnInOffsetsRespectBoundsAndEmptyHiding() {
        assertEquals("", TodayBeanMenuLogic.formatTerroirLine("", "", "", "", ""))
        assertEquals("巴拿马 · 波奎特 · 水洗 · 瑰夏", TodayBeanMenuLogic.formatTerroirLine("巴拿马", "波奎特", "", "水洗", "瑰夏"))
        assertEquals("哥伦比亚 · 考卡 1820m", TodayBeanMenuLogic.formatOriginAltitude("哥伦比亚", "考卡", "", "1820m"))
        assertEquals("", TodayBeanMenuLogic.formatOriginAltitude("", "", "", ""))

        val longStory = "香".repeat(350)
        val formatted = TodayBeanMenuLogic.formatDetailStory(longStory)
        assertEquals(301, formatted.length)
        assertTrue(formatted.endsWith("…"))

        assertEquals(5L * 60L * 1000L, TodayMenuBurnInShift.INITIAL_DELAY_MS)
        assertEquals(60L * 1000L, TodayMenuBurnInShift.STEP_INTERVAL_MS)
        for (step in 0..12) {
            val (dx, dy) = TodayMenuBurnInShift.offsetDp(step)
            assertTrue(dx in -2f..2f)
            assertTrue(dy in -2f..2f)
        }
    }

    @Test
    fun phaseRowVisibilityReservesBaselineOnCardsAndStaysCompactOnDetail() {
        assertEquals(
            TodayBeanMenuLogic.PhaseRowVisibility.VISIBLE,
            TodayBeanMenuLogic.phaseRowVisibility(hasMenuPhase = true, reserveBaselineSpace = true),
        )
        assertEquals(
            TodayBeanMenuLogic.PhaseRowVisibility.VISIBLE,
            TodayBeanMenuLogic.phaseRowVisibility(hasMenuPhase = true, reserveBaselineSpace = false),
        )
        assertEquals(
            TodayBeanMenuLogic.PhaseRowVisibility.INVISIBLE_PLACEHOLDER,
            TodayBeanMenuLogic.phaseRowVisibility(hasMenuPhase = false, reserveBaselineSpace = true),
        )
        assertEquals(
            TodayBeanMenuLogic.PhaseRowVisibility.GONE,
            TodayBeanMenuLogic.phaseRowVisibility(hasMenuPhase = false, reserveBaselineSpace = false),
        )
    }

    @Test
    fun wallpaperChromeScrimFadesSmoothlyToTransparentInLightAndDarkModes() {
        listOf(false, true).forEach { dark ->
            val colors = TodayMenuChromeScrim.colors(dark)
            assertEquals(3, colors.size)
            val topAlpha = (colors[0] ushr 24) and 0xFF
            val midAlpha = (colors[1] ushr 24) and 0xFF
            val bottomAlpha = (colors[2] ushr 24) and 0xFF
            assertTrue("Top scrim must preserve contrast", topAlpha >= 0xA0)
            assertTrue("Scrim alpha must decay monotonically", topAlpha > midAlpha && midAlpha > bottomAlpha)
            assertEquals("Bottom of scrim must fade to fully transparent to avoid hard edge", 0, bottomAlpha)

            // RGB stays pure white in light mode and pure black in dark mode
            val expectedRgb = if (dark) 0x000000 else 0xFFFFFF
            colors.forEach { argb ->
                assertEquals(expectedRgb, argb and 0x00FFFFFF)
            }
        }
    }
}
