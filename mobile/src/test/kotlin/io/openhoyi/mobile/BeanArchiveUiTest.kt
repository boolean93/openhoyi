package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class BeanArchiveUiTest {
    @Test
    fun minimalLocalBeanHidesAllBentoModulesAndTimeline() {
        val emptyMeta = BeanMetadataStore.Metadata()
        val emptyBatch = BeanMetadataStore.BatchMetadata()
        assertEquals(emptySet<BeanBentoModule>(), BeanArchiveVisibility.visibleModules(emptyMeta, emptyBatch, null))
        assertFalse(BeanArchiveVisibility.shouldShowTimeline(null, emptyMeta))
        assertFalse(BeanArchiveVisibility.shouldShowTimeline(LocalDate.of(2026, 4, 1), emptyMeta))
    }

    @Test
    fun bentoModulesActivateOnlyWhenRespectiveFieldsPopulated() {
        val roastOnly = BeanMetadataStore.Metadata(roaster = "April")
        assertEquals(setOf(BeanBentoModule.ROAST), BeanArchiveVisibility.visibleModules(roastOnly, BeanMetadataStore.BatchMetadata()))

        val priceOnlyBatch = BeanMetadataStore.BatchMetadata(priceCents = 12800L)
        assertEquals(setOf(BeanBentoModule.ROAST), BeanArchiveVisibility.visibleModules(BeanMetadataStore.Metadata(), priceOnlyBatch))

        val originOnly = BeanMetadataStore.Metadata(country = "Ethiopia")
        assertEquals(setOf(BeanBentoModule.ORIGIN), BeanArchiveVisibility.visibleModules(originOnly, BeanMetadataStore.BatchMetadata()))

        val lotOnlyBatch = BeanMetadataStore.BatchMetadata(lotCode = "LOT-2601")
        assertEquals(setOf(BeanBentoModule.ORIGIN), BeanArchiveVisibility.visibleModules(BeanMetadataStore.Metadata(), lotOnlyBatch))

        val flavorOnly = BeanMetadataStore.Metadata(flavorNotes = "茉莉花、柑橘、白桃")
        assertEquals(setOf(BeanBentoModule.FLAVOR), BeanArchiveVisibility.visibleModules(flavorOnly, BeanMetadataStore.BatchMetadata()))

        val remarkOnlyBatch = BeanMetadataStore.BatchMetadata(remark = "双十一拼团")
        assertEquals(setOf(BeanBentoModule.FLAVOR), BeanArchiveVisibility.visibleModules(BeanMetadataStore.Metadata(), remarkOnlyBatch))

        val timedMeta = BeanMetadataStore.Metadata(restDays = 7, peakDays = 45)
        assertTrue(BeanArchiveVisibility.shouldShowTimeline(LocalDate.of(2026, 4, 1), timedMeta))
        assertFalse(BeanArchiveVisibility.shouldShowTimeline(null, timedMeta))
    }

    @Test
    fun roastIndexFlavorPillsAndMoneyFormatting() {
        assertEquals(0, BeanArchivePresentation.roastLevelIndex("浅烘"))
        assertEquals(1, BeanArchivePresentation.roastLevelIndex("中浅烘"))
        assertEquals(5, BeanArchivePresentation.roastLevelIndex("超深烘"))
        assertEquals(-1, BeanArchivePresentation.roastLevelIndex(""))

        assertEquals(
            listOf("茉莉花", "柑橘", "白桃"),
            BeanArchivePresentation.splitFlavorPills("茉莉花、柑橘 · 白桃, 柑橘"),
        )
        assertEquals("128", BeanArchivePresentation.formatMoneyYuan(12800L))
        assertEquals("128.50", BeanArchivePresentation.formatMoneyYuan(12850L))
    }

    @Test
    fun currencyPrefixAndUnitLabelCoverCommonAndFallbackCodes() {
        assertEquals("¥", BeanArchivePresentation.currencyPrefix(null))
        assertEquals("¥", BeanArchivePresentation.currencyPrefix(""))
        assertEquals("¥", BeanArchivePresentation.currencyPrefix("   "))
        assertEquals("¥", BeanArchivePresentation.currencyPrefix("CNY"))
        assertEquals("¥", BeanArchivePresentation.currencyPrefix(" cny "))
        assertEquals("$", BeanArchivePresentation.currencyPrefix("USD"))
        assertEquals("$", BeanArchivePresentation.currencyPrefix("  usd  "))
        assertEquals("€", BeanArchivePresentation.currencyPrefix("EUR"))
        assertEquals("£", BeanArchivePresentation.currencyPrefix("GBP"))
        assertEquals("JP¥", BeanArchivePresentation.currencyPrefix("JPY"))
        assertEquals("HK$", BeanArchivePresentation.currencyPrefix("HKD"))
        assertEquals("NT$", BeanArchivePresentation.currencyPrefix("TWD"))
        assertEquals("CAD ", BeanArchivePresentation.currencyPrefix("CAD"))
        assertEquals("KRW ", BeanArchivePresentation.currencyPrefix("  krw  "))

        assertEquals("¥", BeanArchivePresentation.currencyUnitLabel(null))
        assertEquals("¥", BeanArchivePresentation.currencyUnitLabel("CNY"))
        assertEquals("$", BeanArchivePresentation.currencyUnitLabel("usd"))
        assertEquals("€", BeanArchivePresentation.currencyUnitLabel("EUR"))
        assertEquals("£", BeanArchivePresentation.currencyUnitLabel("GBP"))
        assertEquals("JP¥", BeanArchivePresentation.currencyUnitLabel("jpy"))
        assertEquals("HK$", BeanArchivePresentation.currencyUnitLabel("HKD"))
        assertEquals("NT$", BeanArchivePresentation.currencyUnitLabel("TWD"))
        assertEquals("CAD", BeanArchivePresentation.currencyUnitLabel("CAD"))
        assertEquals("KRW", BeanArchivePresentation.currencyUnitLabel(" krw "))
    }

    @Test
    fun formatMoneyFormatsKnownAndUnknownCurrencies() {
        assertEquals("¥128", BeanArchivePresentation.formatMoney(12800L, null))
        assertEquals("¥128", BeanArchivePresentation.formatMoney(12800L, ""))
        assertEquals("¥128", BeanArchivePresentation.formatMoney(12800L, "CNY"))
        assertEquals("$218", BeanArchivePresentation.formatMoney(21800L, "USD"))
        assertEquals("$218.50", BeanArchivePresentation.formatMoney(21850L, " usd "))
        assertEquals("€19.50", BeanArchivePresentation.formatMoney(1950L, "EUR"))
        assertEquals("£16", BeanArchivePresentation.formatMoney(1600L, "GBP"))
        assertEquals("JP¥2500", BeanArchivePresentation.formatMoney(250000L, "JPY"))
        assertEquals("HK$185", BeanArchivePresentation.formatMoney(18500L, "HKD"))
        assertEquals("NT$450", BeanArchivePresentation.formatMoney(45000L, "TWD"))
        assertEquals("CAD 24.50", BeanArchivePresentation.formatMoney(2450L, "CAD"))
        assertEquals("KRW 18000", BeanArchivePresentation.formatMoney(1800000L, " krw "))
    }

    @Test
    fun formatPriceSummaryReflectsCurrencyAcrossTotalPerGramPerCupAndFallback() {
        val batch = BeanBatch("batch-1", Bean("bean-1", "Test Bean"), 250_000L, null, null, null)
        val meta = BeanMetadataStore.Metadata(defaultDoseMg = 18_000L)
        val zhTotalAndGram = { total: String, perGram: String -> String.format(Locale.ROOT, "%1\$s · %2\$s/g", total, perGram) }
        val zhCostPerCup = { perCup: String, dose: String -> String.format(Locale.ROOT, "单杯约 %1\$s（按 %2\$sg）", perCup, dose) }
        val enCostPerCup = { perCup: String, dose: String -> String.format(Locale.ROOT, "~%1\$s/cup (%2\$sg)", perCup, dose) }

        val usdBatchMeta = BeanMetadataStore.BatchMetadata(priceCents = 21800L, currency = "USD")
        val usdCost = BeanMetadataStore.beanCost(batch, meta, usdBatchMeta)
        assertEquals(
            "$218 · $0.87/g\n单杯约 $15.7（按 18g）",
            BeanArchivePresentation.formatPriceSummary(usdCost, usdBatchMeta, zhTotalAndGram, zhCostPerCup),
        )
        assertEquals(
            "$218 · $0.87/g\n~$15.7/cup (18g)",
            BeanArchivePresentation.formatPriceSummary(usdCost, usdBatchMeta, zhTotalAndGram, enCostPerCup),
        )

        val legacyBlankMeta = BeanMetadataStore.BatchMetadata(priceCents = 12800L, currency = "")
        val legacyCost = BeanMetadataStore.beanCost(batch, meta, legacyBlankMeta)
        assertEquals(
            "¥128 · ¥0.51/g\n单杯约 ¥9.2（按 18g）",
            BeanArchivePresentation.formatPriceSummary(legacyCost, legacyBlankMeta, zhTotalAndGram, zhCostPerCup),
        )

        val jpyBatch = BeanBatch("batch-jpy", Bean("bean-jpy", "Glitch"), 200_000L, null, null, null)
        val jpyMeta = BeanMetadataStore.Metadata(defaultDoseMg = 15_000L)
        val jpyBatchMeta = BeanMetadataStore.BatchMetadata(priceCents = 250000L, currency = " jpy ")
        val jpyCost = BeanMetadataStore.beanCost(jpyBatch, jpyMeta, jpyBatchMeta)
        assertEquals(
            "JP¥2500 · JP¥12.50/g\n单杯约 JP¥187.5（按 15g）",
            BeanArchivePresentation.formatPriceSummary(jpyCost, jpyBatchMeta, zhTotalAndGram, zhCostPerCup),
        )

        val cadBatchMeta = BeanMetadataStore.BatchMetadata(priceCents = 2450L, currency = "cad")
        val cadCostNoDose = BeanMetadataStore.beanCost(batch, BeanMetadataStore.Metadata(), cadBatchMeta)
        assertEquals(
            "CAD 24.50 · CAD 0.10/g",
            BeanArchivePresentation.formatPriceSummary(cadCostNoDose, cadBatchMeta, zhTotalAndGram, zhCostPerCup),
        )

        // Fallback when BeanCostInfo is unavailable (e.g. missing weight)
        assertEquals(
            "$218",
            BeanArchivePresentation.formatPriceSummary(null, usdBatchMeta, zhTotalAndGram, zhCostPerCup),
        )
        assertEquals(
            "¥128",
            BeanArchivePresentation.formatPriceSummary(null, legacyBlankMeta, zhTotalAndGram, zhCostPerCup),
        )
        assertEquals(
            "CAD 24.50",
            BeanArchivePresentation.formatPriceSummary(null, cadBatchMeta, zhTotalAndGram, zhCostPerCup),
        )
        assertNull(
            BeanArchivePresentation.formatPriceSummary(null, BeanMetadataStore.BatchMetadata(), zhTotalAndGram, zhCostPerCup),
        )
    }

    @Test
    fun formatLiveCostPreviewUsesCurrencyAcrossZhAndEnTemplates() {
        val zhPreview = { perGram: String, perCup: String, dose: String ->
            String.format(Locale.ROOT, "克价 %1\$s/g · 单杯约 %2\$s（按 %3\$sg）", perGram, perCup, dose)
        }
        val enPreview = { perGram: String, perCup: String, dose: String ->
            String.format(Locale.ROOT, "%1\$s/g · ~%2\$s/cup (%3\$sg)", perGram, perCup, dose)
        }

        assertEquals(
            "克价 $0.87/g · 单杯约 $15.7（按 18g）",
            BeanArchivePresentation.formatLiveCostPreview(21800L, 250_000L, 18_000L, "USD", zhPreview),
        )
        assertEquals(
            "$0.87/g · ~$15.7/cup (18g)",
            BeanArchivePresentation.formatLiveCostPreview(21800L, 250_000L, 18_000L, " usd ", enPreview),
        )
        assertEquals(
            "克价 ¥0.60/g · 单杯约 ¥10.8（按 18g）",
            BeanArchivePresentation.formatLiveCostPreview(15000L, 250_000L, 18_000L, null, zhPreview),
        )
        assertEquals(
            "€0.08/g · ~€1.4/cup (18g)",
            BeanArchivePresentation.formatLiveCostPreview(1950L, 250_000L, null, "EUR", enPreview),
        )
        assertEquals(
            "克价 KRW 100.00/g · 单杯约 KRW 2000.0（按 20g）",
            BeanArchivePresentation.formatLiveCostPreview(2500000L, 250_000L, 20_000L, "krw", zhPreview),
        )
        assertNull(BeanArchivePresentation.formatLiveCostPreview(null, 250_000L, 18_000L, "USD", zhPreview))
        assertNull(BeanArchivePresentation.formatLiveCostPreview(21800L, 0L, 18_000L, "USD", zhPreview))
    }
}
