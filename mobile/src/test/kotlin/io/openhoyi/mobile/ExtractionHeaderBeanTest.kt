package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionHeaderBeanTest {

    @Test
    fun resolvesConfirmedPreparedBeanAndDoseWhenIdle() {
        val display = ExtractionHeaderBean.resolve(
            observedCup = false,
            cupBeanName = null,
            cupDoseMg = null,
            preparedBeanName = "  耶加雪菲 水洗  ",
            preparedDoseMg = 18_500L,
            preparedConfirmed = true,
        )
        assertEquals(
            ExtractionHeaderBean.Display(
                label = "· 耶加雪菲 水洗 18.5g",
                summary = "耶加雪菲 水洗 · 18.5 g",
                unconfirmed = false,
            ),
            display,
        )
    }

    @Test
    fun marksUnconfirmedPreparedBeanWithoutAddingVerboseWords() {
        val display = ExtractionHeaderBean.resolve(
            observedCup = false,
            cupBeanName = null,
            cupDoseMg = null,
            preparedBeanName = "瑰夏日晒",
            preparedDoseMg = 18_000L,
            preparedConfirmed = false,
        )
        assertEquals("· 瑰夏日晒 18g", display?.label)
        assertTrue(display!!.unconfirmed)
    }

    @Test
    fun resolvesObservedCupBeanAndIgnoresNextPreparedDose() {
        val display = ExtractionHeaderBean.resolve(
            observedCup = true,
            cupBeanName = "SOE 埃塞",
            cupDoseMg = 19_000L,
            preparedBeanName = "其他豆子",
            preparedDoseMg = 15_000L,
            preparedConfirmed = true,
        )
        assertEquals("· SOE 埃塞 19g", display?.label)
        assertFalse(display!!.unconfirmed)
    }

    @Test
    fun omitsDoseWhenMissingOrZeroAndHidesWhenBeanBlank() {
        val noDose = ExtractionHeaderBean.resolve(
            observedCup = true,
            cupBeanName = "哥伦比亚",
            cupDoseMg = null,
            preparedBeanName = null,
            preparedDoseMg = null,
            preparedConfirmed = false,
        )
        assertEquals("· 哥伦比亚", noDose?.label)
        assertEquals("哥伦比亚", noDose?.summary)

        assertNull(
            ExtractionHeaderBean.resolve(
                observedCup = false,
                cupBeanName = null,
                cupDoseMg = null,
                preparedBeanName = "   ",
                preparedDoseMg = 18_000L,
                preparedConfirmed = true,
            ),
        )
    }

    @Test
    fun allocatesNaturalWidthsWhenBothFit() {
        val alloc = ExtractionHeaderBean.allocateWidths(
            availableWidth = 400,
            gap = 6,
            identityWidth = 140,
            beanWidth = 160,
        )
        assertEquals(140, alloc.identityWidth)
        assertEquals(160, alloc.beanWidth)
    }

    @Test
    fun keepsShortIdentityIntactWhenBeanIsLong() {
        val alloc = ExtractionHeaderBean.allocateWidths(
            availableWidth = 306,
            gap = 6,
            identityWidth = 100,
            beanWidth = 260,
        )
        assertEquals(100, alloc.identityWidth)
        assertEquals(200, alloc.beanWidth)
    }

    @Test
    fun keepsShortBeanIntactWhenIdentityIsLong() {
        val alloc = ExtractionHeaderBean.allocateWidths(
            availableWidth = 306,
            gap = 6,
            identityWidth = 240,
            beanWidth = 100,
        )
        assertEquals(200, alloc.identityWidth)
        assertEquals(100, alloc.beanWidth)
    }

    @Test
    fun splitsFairlyWhenBothIdentityAndBeanAreLong() {
        val alloc = ExtractionHeaderBean.allocateWidths(
            availableWidth = 306,
            gap = 6,
            identityWidth = 260,
            beanWidth = 240,
        )
        assertEquals(165, alloc.identityWidth)
        assertEquals(135, alloc.beanWidth)
    }

    @Test
    fun evaluateRefillPrefersLastBatchWhenStockSufficient() {
        val batches = listOf(
            ExtractionHeaderBean.BatchStock("b-old", "bean-1", 18_000L, archived = false),
            ExtractionHeaderBean.BatchStock("b-new", "bean-1", 200_000L, archived = false),
        )
        val outcome = ExtractionHeaderBean.evaluateRefill(
            cupBeanId = "bean-1",
            cupBeanName = "耶加雪菲",
            cupDoseMg = 18_000L,
            preferredBatchId = "b-old",
            batches = batches,
        )
        assertEquals(
            ExtractionHeaderBean.RefillOutcome.Ready("b-old", "bean-1", "耶加雪菲", 18_000L),
            outcome,
        )
    }

    @Test
    fun evaluateRefillFallsBackToBestActiveBatchWhenPreferredShort() {
        val batches = listOf(
            ExtractionHeaderBean.BatchStock("b-old", "bean-1", 6_000L, archived = false),
            ExtractionHeaderBean.BatchStock("b-arch", "bean-1", 250_000L, archived = true),
            ExtractionHeaderBean.BatchStock("b-new", "bean-1", 120_000L, archived = false),
        )
        val outcome = ExtractionHeaderBean.evaluateRefill(
            cupBeanId = "bean-1",
            cupBeanName = "耶加雪菲",
            cupDoseMg = 18_000L,
            preferredBatchId = "b-old",
            batches = batches,
        )
        assertEquals(
            ExtractionHeaderBean.RefillOutcome.Ready("b-new", "bean-1", "耶加雪菲", 18_000L),
            outcome,
        )
    }

    @Test
    fun evaluateRefillReportsInsufficientWhenSomeStockRemains() {
        val batches = listOf(
            ExtractionHeaderBean.BatchStock("b-1", "bean-1", 6_000L, archived = false),
            ExtractionHeaderBean.BatchStock("b-2", "bean-1", 2_000L, archived = false),
        )
        val outcome = ExtractionHeaderBean.evaluateRefill(
            cupBeanId = "bean-1",
            cupBeanName = "耶加雪菲",
            cupDoseMg = 18_000L,
            preferredBatchId = "b-2",
            batches = batches,
        )
        assertEquals(
            ExtractionHeaderBean.RefillOutcome.Insufficient("b-1", "bean-1", "耶加雪菲", 6_000L, 18_000L),
            outcome,
        )
    }

    @Test
    fun evaluateRefillReportsDepletedWhenActiveBatchesAreZero() {
        val batches = listOf(
            ExtractionHeaderBean.BatchStock("b-1", "bean-1", 0L, archived = false),
        )
        val outcome = ExtractionHeaderBean.evaluateRefill(
            cupBeanId = "bean-1",
            cupBeanName = "耶加雪菲",
            cupDoseMg = 18_000L,
            preferredBatchId = "b-1",
            batches = batches,
        )
        assertEquals(ExtractionHeaderBean.RefillOutcome.Depleted("bean-1", "耶加雪菲"), outcome)
    }

    @Test
    fun evaluateRefillReportsMissingWhenBeanArchivedOrAbsent() {
        val archivedOnly = listOf(
            ExtractionHeaderBean.BatchStock("b-1", "bean-1", 100_000L, archived = true),
        )
        assertEquals(
            ExtractionHeaderBean.RefillOutcome.Missing("耶加雪菲"),
            ExtractionHeaderBean.evaluateRefill("bean-1", "耶加雪菲", 18_000L, "b-1", archivedOnly),
        )
        assertEquals(
            ExtractionHeaderBean.RefillOutcome.Missing("手写豆"),
            ExtractionHeaderBean.evaluateRefill(null, "手写豆", 18_000L, null, archivedOnly),
        )
        assertNull(ExtractionHeaderBean.evaluateRefill("bean-1", "耶加雪菲", null, "b-1", archivedOnly))
    }

    @Test
    fun deferredPreparedDoseIsTreatedAsReadyNotUnconfirmedWarning() {
        val deferred = BeanPreparation.Dose(
            eventId = "prep-deferred",
            batchId = "b-1",
            beanId = "bean-1",
            beanName = "耶加雪菲",
            amountMg = 18_000L,
            attempted = false,
            confirmed = false,
            shotId = null,
            associated = false,
            deductOnBrew = true,
            stockDeducted = false,
        )
        assertTrue(deferred.isReadyForBrew)
        val display = ExtractionHeaderBean.resolve(
            observedCup = false,
            cupBeanName = null,
            cupDoseMg = null,
            preparedBeanName = deferred.beanName,
            preparedDoseMg = deferred.amountMg,
            preparedConfirmed = deferred.isReadyForBrew,
        )
        assertEquals("· 耶加雪菲 18g", display?.label)
        assertFalse(display!!.unconfirmed)
    }

    @Test
    fun buildInfoDialogModelIncludesLastGrindAndNextAdjustmentAndOmitsBlanks() {
        val labels = ExtractionHeaderBean.InfoDialogLabels(
            doseLabel = "粉量",
            flavorLabel = "风味",
            lastGrindLabel = "上次研磨",
            nextAdjustmentLabel = "下杯建议",
        )

        val full = ExtractionHeaderBean.buildInfoDialogModel(
            beanName = "  白花夫人  ",
            doseMg = 18_500L,
            flavorNotes = "茉莉 · 白桃",
            lastGrind = "18格",
            nextAdjustment = "调细 0.5 格",
            labels = labels,
        )
        assertEquals("白花夫人", full?.title)
        assertEquals(
            listOf(
                ExtractionHeaderBean.InfoRow("粉量", "18.5 g"),
                ExtractionHeaderBean.InfoRow("风味", "茉莉 · 白桃"),
                ExtractionHeaderBean.InfoRow("上次研磨", "18格"),
                ExtractionHeaderBean.InfoRow("下杯建议", "调细 0.5 格"),
            ),
            full?.rows,
        )

        val minimal = ExtractionHeaderBean.buildInfoDialogModel(
            beanName = "Dukes Blend",
            doseMg = 18_000L,
            flavorNotes = "   ",
            lastGrind = null,
            nextAdjustment = "",
            labels = labels,
        )
        assertEquals(
            listOf(ExtractionHeaderBean.InfoRow("粉量", "18 g")),
            minimal?.rows,
        )

        assertNull(
            ExtractionHeaderBean.buildInfoDialogModel(
                beanName = "   ",
                doseMg = 18_000L,
                flavorNotes = null,
                lastGrind = "18",
                nextAdjustment = "调细",
                labels = labels,
            ),
        )
    }
}
