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
}
