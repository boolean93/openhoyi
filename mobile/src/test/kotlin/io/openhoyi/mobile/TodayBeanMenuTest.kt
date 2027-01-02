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
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 0L, defaultDoseMg = null))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = -1_000L, defaultDoseMg = null))
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 1L, defaultDoseMg = null))
        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 35_999L, defaultDoseMg = null))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 36_000L, defaultDoseMg = null))

        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 29_999L, defaultDoseMg = 15_000L))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 30_000L, defaultDoseMg = 15_000L))

        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 39_999L, defaultDoseMg = 20_000L))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 40_000L, defaultDoseMg = 20_000L))

        assertTrue(TodayBeanMenuLogic.isLastCup(balanceMg = 35_000L, defaultDoseMg = 0L))
        assertFalse(TodayBeanMenuLogic.isLastCup(balanceMg = 36_000L, defaultDoseMg = 0L))
    }

    @Test
    fun coverBottomBadgePrioritizesLastCupAndFallsBackToPhaseOrOnBar() {
        val sources = listOf(
            batchSource(
                "last-cup-with-peak",
                balanceMg = 24_000L,
                roastedOn = today.minusDays(12),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "last-cup-no-roast",
                balanceMg = 20_000L,
                roastedOn = null,
            ),
            batchSource(
                "resting",
                balanceMg = 180_000L,
                roastedOn = today.minusDays(5),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "peak",
                balanceMg = 180_000L,
                roastedOn = today.minusDays(18),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "decline",
                balanceMg = 180_000L,
                roastedOn = today.minusDays(40),
                meta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 30),
            ),
            batchSource(
                "on-bar-no-date",
                balanceMg = 180_000L,
                roastedOn = null,
            ),
        )
        val byId = TodayBeanMenuLogic.buildCatalog(sources, emptySet(), today)
            .visibleItems.associateBy { it.batchId }

        assertEquals(TodayBeanMenuLogic.CoverBottomBadge.LAST_CUP, byId.getValue("last-cup-with-peak").coverBottomBadge)
        assertEquals(TodayBeanMenuLogic.CoverBottomBadge.LAST_CUP, byId.getValue("last-cup-no-roast").coverBottomBadge)
        assertEquals(TodayBeanMenuLogic.CoverBottomBadge.RESTING, byId.getValue("resting").coverBottomBadge)
        assertEquals(TodayBeanMenuLogic.CoverBottomBadge.PEAK, byId.getValue("peak").coverBottomBadge)
        assertEquals(TodayBeanMenuLogic.CoverBottomBadge.DECLINE, byId.getValue("decline").coverBottomBadge)
        assertEquals(TodayBeanMenuLogic.CoverBottomBadge.ON_BAR, byId.getValue("on-bar-no-date").coverBottomBadge)
    }

    @Test
    fun deckPaletteAssignerGuaranteesFourSlotNonCollisionAndDeterministicSixBeanSequence() {
        val six = DeckPaletteAssigner.assign(6)
        assertEquals(listOf(0, 1, 2, 3, 4, 0), six)
        assertEquals(
            listOf("sage", "dusty_rose", "warm_oat", "mist_blue", "smoke_lavender", "sage"),
            six.map { DeckPaletteAssigner.glazeAt(it, dark = false).id },
        )
        assertEquals(
            listOf("sage", "dusty_rose", "warm_oat", "mist_blue", "smoke_lavender", "sage"),
            six.map { DeckPaletteAssigner.glazeAt(it, dark = true).id },
        )

        val twenty = DeckPaletteAssigner.assign(20, windowSize = 4)
        assertEquals(20, twenty.size)
        for (start in 0..(twenty.size - 4)) {
            val window = twenty.subList(start, start + 4)
            assertEquals("Window at $start must have 4 distinct glazes", 4, window.toSet().size)
        }

        // Exact v8 spec hex checks for both light and dark glazes
        assertEquals(0xFFC7D6B6.toInt(), DeckPaletteAssigner.glazeAt(0, dark = false).linearStart)
        assertEquals(0xFFE4EAD1.toInt(), DeckPaletteAssigner.glazeAt(0, dark = false).highlightOrb)
        assertEquals(0xFF96AE84.toInt(), DeckPaletteAssigner.glazeAt(0, dark = false).deepOrb)
        assertEquals(0xFF364938.toInt(), DeckPaletteAssigner.glazeAt(0, dark = true).linearStart)
        assertEquals(0xFF4A634C.toInt(), DeckPaletteAssigner.glazeAt(0, dark = true).highlightOrb)
        assertEquals(0xFF1E2A20.toInt(), DeckPaletteAssigner.glazeAt(0, dark = true).deepOrb)
    }

    @Test
    fun beanFlavorSanitizerCoversAllFiveStepsAndSixRealBeanSamples() {
        // 1. 白花夫人 (anchor + paren expand + paren disclaimer strip + structured variety dedupe)
        assertEquals(
            listOf("白花", "茉莉", "白兰花", "荔枝", "柑橘", "茶感回甘"),
            BeanFlavorSanitizer.sanitize(
                raw = "100% 埃塞阿拉比卡 · 瑰夏 SOB · Omni 全能烘焙。参考风味：白花（茉莉、白兰花）、荔枝、柑橘、茶感回甘（具体以袋身标签为准）",
                structuredVariety = "瑰夏 (Geisha)",
            ),
        )

        // 2. Ethiopia LEO (process/roast prefix before 风味： anchor)
        assertEquals(
            listOf("红茶", "蜂蜜"),
            BeanFlavorSanitizer.sanitize(
                raw = "日晒 · 中浅烘焙（标签英文 Light）· 意式咖啡熟豆。风味：红茶、蜂蜜",
            ),
        )

        // 3. CORE V.16 (CJK whitespace auto-split)
        assertEquals(
            listOf("莓果优格", "香草冰激凌"),
            BeanFlavorSanitizer.sanitize("莓果优格 香草冰激凌"),
        )

        // 4. Sinloy 糖心菠萝 (both balanced and unclosed process/roast paren stripping)
        assertEquals(
            listOf("菠萝", "黄金百香果", "蜂蜜", "香槟"),
            BeanFlavorSanitizer.sanitize("菠萝、黄金百香果、蜂蜜、香槟（厌氧日晒、中度烘焙）"),
        )
        assertEquals(
            listOf("菠萝", "黄金百香果", "蜂蜜", "香槟"),
            BeanFlavorSanitizer.sanitize("菠萝、黄金百香果、蜂蜜、香槟（厌氧日晒、中度烘焙"),
        )

        // 5. 阿贝果娜 (CJK whitespace auto-split)
        assertEquals(
            listOf("阿华田", "舒芙蕾", "红茶牛奶"),
            BeanFlavorSanitizer.sanitize("阿华田 舒芙蕾 红茶牛奶"),
        )

        // 6. Dukes Blend (empty notes remain empty — never fabricate flavors)
        assertEquals(emptyList<String>(), BeanFlavorSanitizer.sanitize(""))

        // Step 1 edge cases: FIRST anchor wins + truncate before 推荐/建议/实测/适合/注意
        assertEquals(
            listOf("白桃", "乌龙茶"),
            BeanFlavorSanitizer.sanitize("风味：白桃、乌龙茶。推荐 92℃ 手冲，参考风味：不应覆盖"),
        )
        assertEquals(
            listOf("柑橘", "蜂蜜"),
            BeanFlavorSanitizer.sanitize("参考风味：柑橘、蜂蜜，建议养豆 7 天，注意避光保存"),
        )
        assertEquals(
            listOf("黑巧", "榛果"),
            BeanFlavorSanitizer.sanitize("风味：黑巧、榛果 实测 28s 出液 适合奶咖"),
        )

        // Step 3 edge case: preserve English multi-word notes without splitting on spaces
        assertEquals(
            listOf("Dark Chocolate", "White Peach", "Earl Grey"),
            BeanFlavorSanitizer.sanitize("Tasting Notes: Dark Chocolate, White Peach / Earl Grey"),
        )

        // Step 5 edge case: variety word kept when structured variety is blank AND < 2 non-variety flavors
        assertEquals(
            listOf("瑰夏", "白花"),
            BeanFlavorSanitizer.sanitize("瑰夏、白花", structuredVariety = ""),
        )
        // Dropped when structured variety is populated OR >= 2 non-variety flavors already exist
        assertEquals(
            listOf("白花"),
            BeanFlavorSanitizer.sanitize("瑰夏、白花", structuredVariety = "瑰夏"),
        )
        assertEquals(
            listOf("白花", "荔枝"),
            BeanFlavorSanitizer.sanitize("瑰夏、白花、荔枝", structuredVariety = ""),
        )

        // Ensure BeanArchivePresentation.splitFlavorPills in bean archive stays untouched
        assertEquals(
            listOf("莓果优格 香草冰激凌"),
            BeanArchivePresentation.splitFlavorPills("莓果优格 香草冰激凌"),
        )
    }

    @Test
    fun beanNoteFilterStripsTechAndMcpLogsPreservesAltitudeAndParsesSensoryStrip() {
        // 白花夫人 tech/curve/MCP remark must be completely filtered out
        val ladyBloomRemark = "对应今日萃取曲线: factory-v3-035 「浅烘花香SOE」（93℃，压力控制，5s 预浸泡 + 6s 一段，" +
            "3 段 2bar/16ml → 9bar/44ml → 6bar/15ml，上限 75ml）；2026-12-24 08:41 实测 29s / 40.4g" +
            "（约 10.6s 出液，峰值压力 ~7.6bar）。注：MCP 暂未开放直接写入 defaultCurveId，如需要在豆子页默认绑定「浅烘花香SOE」，可在平板详情页选择。"
        val filteredLady = BeanNoteFilter.filter(ladyBloomRemark)
        assertTrue(filteredLady.isEmpty)
        assertEquals("", filteredLady.cleanText)
        assertTrue(filteredLady.sensoryChips.isEmpty())

        // Sinloy official sensory strip parses into clean horizontal micro-chips
        val sinloyRemark = "【官方感官条】甜度 高（≈90%） · 香气 高（≈90%） · 醇厚度 中上（≈65%） · 酸度 中（≈60%）…"
        val filteredSinloy = BeanNoteFilter.filter(sinloyRemark)
        assertEquals(
            listOf(
                BeanNoteFilter.SensoryChip("甜度", "高 ≈90%"),
                BeanNoteFilter.SensoryChip("香气", "高 ≈90%"),
                BeanNoteFilter.SensoryChip("醇厚度", "中上 ≈65%"),
                BeanNoteFilter.SensoryChip("酸度", "中 ≈60%"),
            ),
            filteredSinloy.sensoryChips,
        )
        assertEquals("", filteredSinloy.cleanText)

        // Mixed note preserves altitude (2100m) and sensory % while removing machine log sentence
        val mixedNote = "产自海拔 2100m 高山微批次，甜感表现 ≈90%，入口柔和干净。实测 93℃ 9bar 29s / 40g，对应 factory-v3-035。"
        val filteredMixed = BeanNoteFilter.filter(mixedNote)
        assertEquals("产自海拔 2100m 高山微批次，甜感表现 ≈90%，入口柔和干净。", filteredMixed.cleanText)
    }

    @Test
    fun singleLineTitleCleaningEyebrowDerivationAndMetadataRescueMatchSixRealBeans() {
        assertEquals(
            "白花夫人 LADY BLOOM",
            TodayBeanMenuLogic.cleanCardTitle("lebunna 乐蓬百纳 白花夫人 LADY BLOOM", "lebunna 乐蓬百纳 × 王建宁"),
        )
        assertEquals(
            "Ethiopia LEO · 西达摩",
            TodayBeanMenuLogic.cleanCardTitle("Ethiopia LEO Sidamo 埃塞俄比亚 LEO 西达摩", ""),
        )
        assertEquals(
            "CORE 季节限定意式 V.16",
            TodayBeanMenuLogic.cleanCardTitle("CORE 季节限定意式 V.16", ""),
        )
        assertEquals(
            "糖心菠萝 Rumudamo",
            TodayBeanMenuLogic.cleanCardTitle("Sinloy 辛鹿臻选 糖心菠萝 Rumudamo", "Sinloy Reserve 辛鹿臻选"),
        )
        assertEquals(
            "阿贝果娜日晒 · 查老师定制",
            TodayBeanMenuLogic.cleanCardTitle("阿贝果娜定制日晒-查老师定制", ""),
        )
        assertEquals(
            "Dukes Blend",
            TodayBeanMenuLogic.cleanCardTitle("Dukes Blend", ""),
        )

        // Category eyebrows when roaster is empty
        assertEquals(
            TodayBeanMenuLogic.EyebrowKind.SINGLE_ORIGIN_ESP,
            TodayBeanMenuLogic.deriveEyebrowKind("Ethiopia LEO Sidamo", "ESP", "日晒", ""),
        )
        assertEquals(
            TodayBeanMenuLogic.EyebrowKind.SEASONAL_ESP,
            TodayBeanMenuLogic.deriveEyebrowKind("CORE 季节限定意式 V.16", "ESP", "", ""),
        )
        assertEquals(
            TodayBeanMenuLogic.EyebrowKind.CUSTOM_NATURAL,
            TodayBeanMenuLogic.deriveEyebrowKind("阿贝果娜定制日晒-查老师定制", "ESP", "", ""),
        )
        assertEquals(
            TodayBeanMenuLogic.EyebrowKind.ESPRESSO_BLEND,
            TodayBeanMenuLogic.deriveEyebrowKind("Dukes Blend", "ESP", "", ""),
        )
        assertEquals(
            TodayBeanMenuLogic.QuietProfileKind.CLASSIC_ESPRESSO_BLEND,
            TodayBeanMenuLogic.deriveQuietProfileKind("Dukes Blend", "ESP"),
        )

        // Metadata rescue for sparse bean Ethiopia LEO
        val rescuedLeo = TodayBeanMenuLogic.extractRescuedMetadata(
            displayName = "Ethiopia LEO Sidamo 埃塞俄比亚 LEO 西达摩",
            rawFlavorNotes = "日晒 · 中浅烘焙（标签英文 Light）· 意式咖啡熟豆。风味：红茶、蜂蜜",
            structuredCountry = "",
            structuredRegion = "",
            structuredProcess = "",
            structuredRoastLevel = "",
        )
        assertEquals("埃塞俄比亚", rescuedLeo.country)
        assertEquals("西达摩", rescuedLeo.region)
        assertEquals("日晒", rescuedLeo.process)
        assertEquals("中浅烘焙", rescuedLeo.roastLevel)
        assertEquals(
            "埃塞俄比亚 · 西达摩 · 日晒",
            TodayBeanMenuLogic.formatConciseCardTerroir(rescuedLeo.country, rescuedLeo.region, rescuedLeo.process, ""),
        )

        // Version extraction for CORE V.16
        val rescuedCore = TodayBeanMenuLogic.extractRescuedMetadata(
            displayName = "CORE 季节限定意式 V.16",
            rawFlavorNotes = "莓果优格 香草冰激凌",
            structuredCountry = "",
            structuredRegion = "",
            structuredProcess = "",
            structuredRoastLevel = "",
        )
        assertEquals("V.16", rescuedCore.batchVersionTag)
    }

    @Test
    fun roastScaleMicroViewParsesStandardTiersAndOmniBalancedMode() {
        assertEquals(RoastScaleSpec.Tier(0), RoastScaleMicroView.parseSpec("浅烘"))
        assertEquals(RoastScaleSpec.Tier(1), RoastScaleMicroView.parseSpec("中浅烘"))
        assertEquals(RoastScaleSpec.Tier(1), RoastScaleMicroView.parseSpec("中浅烘焙"))
        assertEquals(RoastScaleSpec.Tier(2), RoastScaleMicroView.parseSpec("中烘"))
        assertEquals(RoastScaleSpec.Tier(2), RoastScaleMicroView.parseSpec("中度烘焙"))
        assertEquals(RoastScaleSpec.Tier(3), RoastScaleMicroView.parseSpec("中深烘"))
        assertEquals(RoastScaleSpec.Tier(4), RoastScaleMicroView.parseSpec("深烘"))
        assertEquals(RoastScaleSpec.Tier(5), RoastScaleMicroView.parseSpec("超深烘"))

        // Omni balanced middle-4-dot mode
        assertEquals(RoastScaleSpec.Omni, RoastScaleMicroView.parseSpec("Omni全能烘焙"))
        assertEquals(RoastScaleSpec.Omni, RoastScaleMicroView.parseSpec("Omni 全能烘焙"))
        assertEquals(RoastScaleSpec.Omni, RoastScaleMicroView.parseSpec("OMNI"))
        assertEquals(1..4, RoastScaleMicroView.OMNI_LIT_RANGE)
        assertEquals(6, RoastScaleMicroView.DOT_COUNT)

        assertNull(RoastScaleMicroView.parseSpec(""))
        assertNull(RoastScaleMicroView.parseSpec("未知烘焙"))
    }

    @Test
    fun dotMatrixBadgeFormatsRoastDaysAndFallsBackToZeroPaddedIndex() {
        assertEquals("D+00", TodayBeanMenuLogic.formatDotMatrixBadge(0, 1))
        assertEquals("D+05", TodayBeanMenuLogic.formatDotMatrixBadge(5, 1))
        assertEquals("D+08", TodayBeanMenuLogic.formatDotMatrixBadge(8, 2))
        assertEquals("D+12", TodayBeanMenuLogic.formatDotMatrixBadge(12, 3))
        assertEquals("D+120", TodayBeanMenuLogic.formatDotMatrixBadge(120, 4))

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

        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_PAIR_2, TodayBeanMenuLayoutPolicy.resolve(660, 2).mode)
        assertEquals(TodayBeanMenuLayoutPolicy.Mode.TABLET_CAROUSEL, TodayBeanMenuLayoutPolicy.resolve(660, 3).mode)

        val normalPitch = TodayBeanMenuLayoutPolicy.resolve(1024, 4, fontScale = 1.0f).dotPitchSp
        val largePitch = TodayBeanMenuLayoutPolicy.resolve(1024, 4, fontScale = 1.1f).dotPitchSp
        assertEquals(normalPitch * 0.9f, largePitch, 0.001f)
    }

    @Test
    fun extractionWakeupGuardFiresOnlyOnIdleToActiveTransitionAndAvoidsDuplicates() {
        val guard = TodayMenuExtractionWakeupGuard()

        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION, guard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = true, manualGateActive = true))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = true, manualGateActive = true))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, guard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION, guard.observe(shotActive = false, manualShotActive = true, manualGateActive = false))

        val alreadyActiveGuard = TodayMenuExtractionWakeupGuard()
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, alreadyActiveGuard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, alreadyActiveGuard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.NONE, alreadyActiveGuard.observe(shotActive = false, manualShotActive = false, manualGateActive = false))
        assertEquals(TodayMenuExtractionWakeupGuard.Action.OPEN_MAIN_EXTRACTION, alreadyActiveGuard.observe(shotActive = true, manualShotActive = false, manualGateActive = false))
    }

    @Test
    fun preferencesPersistBarSignatureWithSharedStoreSignatureFallbackAndPriority() {
        var storedSignature: String? = null
        var sharedStoreSignature: String? = null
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
            override fun readSharedShopSignature(): String? = sharedStoreSignature
        })

        // 1. Default when neither custom nor shared store signature is set
        assertEquals("HOYI BAR", prefs.barSignature())
        assertTrue(prefs.hiddenBatchIds().isEmpty())

        // 2. Automatically reuses shared print/bar store signature when custom is unset
        sharedStoreSignature = "山谷咖啡 · 主理人吧台"
        assertEquals("山谷咖啡 · 主理人吧台", prefs.barSignature())
        assertNull(prefs.customBarSignature())

        // 3. Explicit custom bar signature takes precedence over shared store signature
        assertEquals("HOME COFFEE BAR", prefs.setBarSignature("  HOME\nCOFFEE\tBAR  "))
        assertEquals("HOME COFFEE BAR", prefs.barSignature())
        assertEquals("HOME COFFEE BAR", prefs.customBarSignature())

        // 4. Clearing custom signature gracefully restores shared store signature
        assertEquals("山谷咖啡 · 主理人吧台", prefs.setBarSignature("   "))
        assertEquals("山谷咖啡 · 主理人吧台", prefs.barSignature())

        // 5. Removing shared signature falls back to HOYI BAR
        sharedStoreSignature = "   "
        assertEquals("HOYI BAR", prefs.barSignature())
        assertEquals("HOYI BAR", prefs.setBarSignature("   "))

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
    fun wallpaperChromeAndThreeZoneScrimsPreserveTopBottomContrastWithoutBlur() {
        listOf(false, true).forEach { dark ->
            val colors = TodayMenuChromeScrim.colors(dark)
            assertEquals(3, colors.size)
            val topAlpha = (colors[0] ushr 24) and 0xFF
            val midAlpha = (colors[1] ushr 24) and 0xFF
            val bottomAlpha = (colors[2] ushr 24) and 0xFF
            assertTrue("Top scrim must preserve contrast", topAlpha >= 0xA0)
            assertTrue("Scrim alpha must decay monotonically", topAlpha > midAlpha && midAlpha > bottomAlpha)
            assertEquals("Bottom of scrim must fade to fully transparent to avoid hard edge", 0, bottomAlpha)

            val expectedRgb = if (dark) 0x000000 else 0xFFFFFF
            colors.forEach { argb ->
                assertEquals(expectedRgb, argb and 0x00FFFFFF)
            }

            // Full-screen 3-zone wallpaper scrim: strong top & bottom, lighter breathing center
            val full = TodayMenuWallpaperScrim.colors(dark)
            assertEquals(5, full.size)
            assertEquals(5, TodayMenuWallpaperScrim.POSITIONS.size)
            val a0 = (full[0] ushr 24) and 0xFF
            val a2 = (full[2] ushr 24) and 0xFF
            val a4 = (full[4] ushr 24) and 0xFF
            assertTrue("Top wallpaper scrim must suppress background machine chrome", a0 >= 0xC8)
            assertTrue("Bottom wallpaper scrim must anchor progress rail", a4 >= 0xC0)
            assertTrue("Middle zone must be lighter than top and bottom", a2 < a0 && a2 < a4)
        }
    }

    @Test
    fun filtersTransitAndFrozenByDefaultAndSupportsExplicitOptIn() {
        val sources = listOf(
            batchSource("stock-1", balanceMg = 150_000L),
            batchSource("chilled-2", balanceMg = 120_000L, batchMeta = BeanMetadataStore.BatchMetadata(storageStatus = BeanMetadataStore.STATUS_CHILLED)),
            batchSource("transit-3", balanceMg = 250_000L, batchMeta = BeanMetadataStore.BatchMetadata(storageStatus = BeanMetadataStore.STATUS_TRANSIT)),
            // BeanMetadataStore.setStorageStatus(FROZEN) sets archived=true; frozen positive-balance batch must still surface in holdItems
            batchSource("frozen-4", balanceMg = 200_000L, batchMeta = BeanMetadataStore.BatchMetadata(storageStatus = BeanMetadataStore.STATUS_FROZEN, archived = true)),
            batchSource("frozen-empty-5", balanceMg = 0L, batchMeta = BeanMetadataStore.BatchMetadata(storageStatus = BeanMetadataStore.STATUS_FROZEN, archived = true)),
            batchSource("done-6", balanceMg = 100_000L, batchMeta = BeanMetadataStore.BatchMetadata(storageStatus = BeanMetadataStore.STATUS_DONE, archived = true)),
        )

        val defaultCatalog = TodayBeanMenuLogic.buildCatalog(
            sources = sources,
            hiddenBatchIds = emptySet(),
            today = today,
        )
        assertEquals(listOf("stock-1", "chilled-2"), defaultCatalog.eligibleItems.map { it.batchId })
        assertEquals(listOf("transit-3", "frozen-4"), defaultCatalog.holdItems.map { it.batchId })
        assertEquals(listOf("stock-1", "chilled-2"), defaultCatalog.visibleItems.map { it.batchId })
        assertTrue(defaultCatalog.holdItems.all { it.isHoldBatch })

        val optedInCatalog = TodayBeanMenuLogic.buildCatalog(
            sources = sources,
            hiddenBatchIds = emptySet(),
            today = today,
            shownHoldBatchIds = setOf("frozen-4"),
        )
        assertEquals(listOf("stock-1", "chilled-2", "frozen-4"), optedInCatalog.visibleItems.map { it.batchId })
    }

    @Test
    fun preferencesPersistShownHoldBatchIdsIndependently() {
        var storedSignature: String? = null
        var storedHidden: Set<String> = emptySet()
        var storedShownHold: Set<String> = emptySet()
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
            override fun readShownHoldBatchIds(): Set<String> = storedShownHold
            override fun writeShownHoldBatchIds(ids: Set<String>): Boolean {
                storedShownHold = ids
                return true
            }
        })

        assertTrue(prefs.shownHoldBatchIds().isEmpty())
        assertFalse(prefs.isHoldBatchShown("frozen-1"))

        assertEquals(setOf("frozen-1"), prefs.setHoldBatchShown("frozen-1", shown = true))
        assertTrue(prefs.isHoldBatchShown("frozen-1"))
        assertEquals(setOf("frozen-1", "transit-2"), prefs.setHoldBatchShown("transit-2", shown = true))
        assertEquals(setOf("transit-2"), prefs.setHoldBatchShown("frozen-1", shown = false))
        assertFalse(prefs.isHoldBatchShown("frozen-1"))
        assertTrue(prefs.clearShownHoldBatches().isEmpty())
    }

    @Test
    fun manageBatchSubtitleDistinguishesSameNameBatchesWithoutDanglingSeparators() {
        val batchA = TodayBeanMenuLogic.formatManageBatchSubtitle(
            batchLabel = "批次 #1",
            daysSinceRoast = 18,
            statusOrPhaseLabel = "赏味期内",
            remainingGramsLabel = "180 g",
        )
        val batchB = TodayBeanMenuLogic.formatManageBatchSubtitle(
            batchLabel = "批次 #2",
            daysSinceRoast = 4,
            statusOrPhaseLabel = "养豆中",
            remainingGramsLabel = "250 g",
        )
        assertEquals("批次 #1 · D+18 · 赏味期内 · 180 g", batchA)
        assertEquals("批次 #2 · D+4 · 养豆中 · 250 g", batchB)
        assertNotEquals(batchA, batchB)

        assertEquals(
            "Batch #3 · In Transit · 200 g",
            TodayBeanMenuLogic.formatManageBatchSubtitle(
                batchLabel = "Batch #3",
                daysSinceRoast = null,
                statusOrPhaseLabel = "In Transit",
                remainingGramsLabel = "200 g",
            ),
        )
        assertEquals(
            "Batch #4",
            TodayBeanMenuLogic.formatManageBatchSubtitle(
                batchLabel = "Batch #4",
                daysSinceRoast = -2,
                statusOrPhaseLabel = "",
                remainingGramsLabel = null,
            ),
        )
    }

    @Test
    fun brewReturnActionProceedsToExtractionEvenWithoutDefaultCurve() {
        val ok = -1
        val canceled = 0

        assertEquals(
            TodayBeanMenuLogic.BrewReturnAction.OpenExtraction("curve-soe"),
            TodayBeanMenuLogic.resolveBrewReturnAction(ok, ok, "curve-soe"),
        )
        assertEquals(
            TodayBeanMenuLogic.BrewReturnAction.OpenExtraction(null),
            TodayBeanMenuLogic.resolveBrewReturnAction(ok, ok, null),
        )
        assertEquals(
            TodayBeanMenuLogic.BrewReturnAction.OpenExtraction(null),
            TodayBeanMenuLogic.resolveBrewReturnAction(ok, ok, "   "),
        )
        assertEquals(
            TodayBeanMenuLogic.BrewReturnAction.StayOnMenu,
            TodayBeanMenuLogic.resolveBrewReturnAction(canceled, ok, "curve-soe"),
        )
    }

    @Test
    fun showCardGrindPreferenceDefaultsTrueAndPersistsToggle() {
        var storedShowGrind = true
        val prefs = TodayMenuPreferences(object : TodayMenuPreferences.Storage {
            override fun readBarSignature(): String? = null
            override fun writeBarSignature(value: String): Boolean = true
            override fun readHiddenBatchIds(): Set<String> = emptySet()
            override fun writeHiddenBatchIds(ids: Set<String>): Boolean = true
            override fun readShowCardGrind(): Boolean = storedShowGrind
            override fun writeShowCardGrind(show: Boolean): Boolean {
                storedShowGrind = show
                return true
            }
        })

        assertTrue(prefs.showCardGrind())
        assertFalse(prefs.setShowCardGrind(false))
        assertFalse(prefs.showCardGrind())
        assertTrue(prefs.setShowCardGrind(true))
        assertTrue(prefs.showCardGrind())
    }

    @Test
    fun cardGrindRowVisibilityPreservesTabletBaselineAndZeroPlaceholders() {
        assertEquals(
            TodayBeanMenuLogic.CardGrindRowVisibility.VISIBLE,
            TodayBeanMenuLogic.cardGrindRowVisibility(showCardGrind = true, hasGrind = true, reserveBaselineSpace = true),
        )
        assertEquals(
            TodayBeanMenuLogic.CardGrindRowVisibility.VISIBLE,
            TodayBeanMenuLogic.cardGrindRowVisibility(showCardGrind = true, hasGrind = true, reserveBaselineSpace = false),
        )
        assertEquals(
            TodayBeanMenuLogic.CardGrindRowVisibility.INVISIBLE_PLACEHOLDER,
            TodayBeanMenuLogic.cardGrindRowVisibility(showCardGrind = true, hasGrind = false, reserveBaselineSpace = true),
        )
        assertEquals(
            TodayBeanMenuLogic.CardGrindRowVisibility.GONE,
            TodayBeanMenuLogic.cardGrindRowVisibility(showCardGrind = true, hasGrind = false, reserveBaselineSpace = false),
        )
        assertEquals(
            TodayBeanMenuLogic.CardGrindRowVisibility.GONE,
            TodayBeanMenuLogic.cardGrindRowVisibility(showCardGrind = false, hasGrind = true, reserveBaselineSpace = true),
        )
        assertEquals(
            TodayBeanMenuLogic.CardGrindRowVisibility.GONE,
            TodayBeanMenuLogic.cardGrindRowVisibility(showCardGrind = false, hasGrind = false, reserveBaselineSpace = true),
        )
    }

    @Test
    fun buildCatalogCarriesGrindRecommendationAndNextAdjustment() {
        val rec = BeanGrindRecommendation.Result("1.8", BeanGrindRecommendation.Source.Frequent(4))
        val withGrind = batchSource(id = "with-grind", beanName = "Sidamo").copy(
            grindRecommendation = rec,
            latestNextAdjustment = "微调细半格",
        )
        val withoutGrind = batchSource(id = "without-grind", beanName = "Geisha")

        val catalog = TodayBeanMenuLogic.buildCatalog(
            sources = listOf(withGrind, withoutGrind),
            hiddenBatchIds = emptySet(),
            today = today,
        )
        val byId = catalog.visibleItems.associateBy { it.batchId }
        assertEquals(rec, byId.getValue("with-grind").grindRecommendation)
        assertEquals("微调细半格", byId.getValue("with-grind").latestNextAdjustment)
        assertNull(byId.getValue("without-grind").grindRecommendation)
        assertNull(byId.getValue("without-grind").latestNextAdjustment)
    }
}
