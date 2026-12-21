package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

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
}
