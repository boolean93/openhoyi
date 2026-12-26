package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionIslandStateTest {
    private fun baseFacts(
        extracting: Boolean = false,
        observeOnly: Boolean = false,
        running: Boolean = true,
        alarmBits: Int? = 0,
        primaryAlarmShortLabel: String? = null,
        alarmDetail: String? = null,
        preheatRecoveryUnknown: Boolean = false,
        genericWriteUnknown: Boolean = false,
        unknownDetail: String? = null,
        unconfirmedDoseBeanName: String? = null,
        unconfirmedDoseAmountMg: Long? = null,
        studio: Boolean = true,
        targetTempC: Int? = 88,
        correctedTempHundredthsC: Int? = 8800,
    ) = ExtractionIslandQueue.Facts(
        extracting = extracting,
        observeOnly = observeOnly,
        running = running,
        alarmBits = alarmBits,
        primaryAlarmShortLabel = primaryAlarmShortLabel,
        alarmDetail = alarmDetail,
        preheatRecoveryUnknown = preheatRecoveryUnknown,
        genericWriteUnknown = genericWriteUnknown,
        unknownDetail = unknownDetail,
        unconfirmedDoseBeanName = unconfirmedDoseBeanName,
        unconfirmedDoseAmountMg = unconfirmedDoseAmountMg,
        studio = studio,
        targetTempC = targetTempC,
        correctedTempHundredthsC = correctedTempHundredthsC,
    )

    @Test
    fun normalIdleProducesZeroCapsules() {
        val items = ExtractionIslandQueue.build(baseFacts())
        assertTrue(items.isEmpty())
        val controller = ExtractionIslandController()
        val state = controller.update(items)
        assertFalse(state.visible)
        assertNull(state.top)
        assertEquals(0, state.moreCount)
    }

    @Test
    fun strictPriorityOrderingP1ThroughP4AndAdvisoryC16Ignored() {
        // C16 advisory (bit 14 = 0x4000) must not trigger P1 blocking alarm.
        val advisoryOnly = ExtractionIslandQueue.build(baseFacts(alarmBits = 0x4000))
        assertTrue(advisoryOnly.isEmpty())

        // All 4 concurrent: C11 (bit 10 = 0x0400) + preheat unknown + unconfirmed dose + overheated 94.5 vs 88
        val items = ExtractionIslandQueue.build(
            baseFacts(
                alarmBits = 1 shl 10,
                primaryAlarmShortLabel = "水箱缺水",
                alarmDetail = "C11 水箱缺水",
                preheatRecoveryUnknown = true,
                unknownDetail = "预热写入状态未知",
                unconfirmedDoseBeanName = "瑰夏花魁",
                unconfirmedDoseAmountMg = 18_000L,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertEquals(4, items.size)
        assertEquals(ExtractionIslandQueue.Priority.P1_CRITICAL_ALARM, items[0].priority)
        assertEquals(ExtractionIslandQueue.Priority.P2_UNKNOWN_WRITE, items[1].priority)
        assertEquals(ExtractionIslandQueue.Priority.P3_UNCONFIRMED_DOSE, items[2].priority)
        assertEquals(ExtractionIslandQueue.Priority.P4_COOLING_GUIDE, items[3].priority)

        val alarm = items[0] as ExtractionIslandQueue.Item.CriticalAlarm
        assertEquals("C11", alarm.code)
        assertTrue(alarm.isWaterTankEmpty)
        assertFalse(alarm.dismissible)

        val controller = ExtractionIslandController()
        val state = controller.update(items)
        assertTrue(state.visible)
        assertEquals("alarm", state.top?.id)
        assertEquals(3, state.moreCount)
        assertFalse(state.showInlineConfirm)
        // Cannot collapse when multiple items or P1 top
        assertFalse(controller.collapseTop().collapsed)
    }

    @Test
    fun singleP3ShowsInlineConfirmAndSupportsCollapseRestore() {
        val items = ExtractionIslandQueue.build(
            baseFacts(
                unconfirmedDoseBeanName = "瑰夏花魁",
                unconfirmedDoseAmountMg = 18_000L,
            ),
        )
        assertEquals(1, items.size)
        assertEquals(ExtractionIslandQueue.Priority.P3_UNCONFIRMED_DOSE, items[0].priority)

        val controller = ExtractionIslandController()
        val open = controller.update(items)
        assertTrue(open.showInlineConfirm)
        assertFalse(open.collapsed)

        val collapsed = controller.collapseTop()
        assertTrue(collapsed.collapsed)
        assertFalse(collapsed.showInlineConfirm)

        val expanded = controller.expandFromMini()
        assertFalse(expanded.collapsed)
        assertTrue(expanded.showInlineConfirm)
    }

    @Test
    fun extractingAutoHidesP3AndP4WhileRetainingP1AndP2() {
        val items = ExtractionIslandQueue.build(
            baseFacts(
                extracting = true,
                alarmBits = 1 shl 10,
                preheatRecoveryUnknown = true,
                unconfirmedDoseBeanName = "花魁",
                unconfirmedDoseAmountMg = 18_000L,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertEquals(2, items.size)
        assertEquals(listOf("alarm", "unknown"), items.map { it.id })

        val onlyP3P4 = ExtractionIslandQueue.build(
            baseFacts(
                extracting = true,
                unconfirmedDoseBeanName = "花魁",
                unconfirmedDoseAmountMg = 18_000L,
                targetTempC = 88,
                correctedTempHundredthsC = 9450,
            ),
        )
        assertTrue(onlyP3P4.isEmpty())
    }

    @Test
    fun coolingGuideUsesStrictPlusOneDegreeThresholdOnCorrectedTemp() {
        // 89.01°C vs 88°C -> overheated (> +1.00°C)
        assertTrue(ExtractionIslandQueue.isOverheatedForCooling(8901, 88))
        assertEquals(1, ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 8901)).size)

        // 89.00°C vs 88°C -> within ±1.00°C, auto-fades out
        assertFalse(ExtractionIslandQueue.isOverheatedForCooling(8900, 88))
        assertTrue(ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 8900)).isEmpty())

        // 86.00°C vs 88°C -> heating, not cooling guide
        assertFalse(ExtractionIslandQueue.isOverheatedForCooling(8600, 88))
        assertTrue(ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 8600)).isEmpty())

        // Cafe mode does not show Studio cooling guide
        assertTrue(ExtractionIslandQueue.build(baseFacts(studio = false, targetTempC = 88, correctedTempHundredthsC = 9450)).isEmpty())
    }

    @Test
    fun nonDismissibleP1AndP2CannotCollapseAndAutoClearMiniStateOnArrival() {
        val controller = ExtractionIslandController()
        val p4 = ExtractionIslandQueue.build(baseFacts(targetTempC = 88, correctedTempHundredthsC = 9450))
        assertTrue(controller.collapseTop().let {
            controller.update(p4)
            controller.collapseTop().collapsed
        })

        // P2 arrives -> collapses cleared automatically
        val p2AndP4 = ExtractionIslandQueue.build(
            baseFacts(preheatRecoveryUnknown = true, targetTempC = 88, correctedTempHundredthsC = 9450),
        )
        val updated = controller.update(p2AndP4)
        assertFalse(updated.collapsed)
        assertEquals("unknown", updated.top?.id)
        assertEquals(1, updated.moreCount)
        assertFalse(controller.collapseTop().collapsed)
    }

    @Test
    fun compareShortLabelExtractsCleanConciseName() {
        assertNull(ExtractionComparePresentation.extractShortLabel(null))
        assertNull(ExtractionComparePresentation.extractShortLabel("   "))
        assertEquals("昨夜 93°", ExtractionComparePresentation.extractShortLabel("参考：昨夜 93°"))
        assertEquals("Last night", ExtractionComparePresentation.extractShortLabel("Reference: Last night"))
        val longLabel = ExtractionComparePresentation.extractShortLabel("12/26 08:30 · 浅烘瑰夏花魁 93度变压实验")
        assertTrue(longLabel != null && longLabel.endsWith("…") && longLabel.length <= 15)
    }

    @Test
    fun fourThemeIslandPalettesMaintainDistinctSemanticColors() {
        val themes = listOf(
            Triple(true, false, false), // Studio light
            Triple(true, true, false),  // Studio OLED dark
            Triple(true, true, true),   // Studio photo wallpaper
            Triple(false, false, false), // Classic light
        )
        themes.forEach { (studio, dark, photo) ->
            val crit = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.CRIT, studio, dark, photo)
            val warn = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.WARN, studio, dark, photo)
            val cool = ExtractionIslandColors.resolve(ExtractionIslandQueue.Tone.COOL, studio, dark, photo)
            assertNotEquals(crit.fill, warn.fill)
            assertNotEquals(warn.fill, cool.fill)
            assertNotEquals(crit.ink, cool.ink)
        }
    }
}
