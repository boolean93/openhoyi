package io.openhoyi.mobile

import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.marklife.MarklifeP50Protocol
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import io.openhoyi.printer.supvan.SupvanT50Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class LabelPrinterPreferencesTest {
    private class MemoryStorage : LabelPrinterPreferences.Storage {
        private val map = mutableMapOf<String, String>()
        override fun read(key: String): String? = map[key]
        override fun write(values: Map<String, String?>): Boolean {
            values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            return true
        }
    }

    @Test
    fun defaultsAndBindUnbindRoundtrip() {
        val prefs = LabelPrinterPreferences(MemoryStorage())
        val initial = prefs.current()
        assertFalse(initial.isBound)
        assertEquals(2, initial.densityPreset)
        assertEquals(8, initial.hardwareDensity)
        assertEquals(40, initial.lastManualSpec.widthMm)
        assertEquals(30, initial.lastManualSpec.heightMm)

        assertTrue(prefs.bindDevice("A4:93:40:11:22:33", "T0145B251201", "T50 Pro", TransportKind.BLE_GATT))
        val bound = prefs.current()
        assertTrue(bound.isBound)
        assertEquals("A4:93:40:11:22:33", bound.boundAddress)
        assertEquals("T0145B251201", bound.boundName)
        assertEquals("T50 Pro", bound.boundModelHint)
        assertEquals(TransportKind.BLE_GATT, bound.preferredTransport)

        assertTrue(
            prefs.save(
                bound.copy(
                    densityPreset = 4,
                    lastManualSpec = SupvanMediaCatalog.customSpec(50, 80, LabelPaperType.CONTINUOUS),
                    includeQr = false,
                ),
            ),
        )
        val updated = prefs.current()
        assertEquals(4, updated.densityPreset)
        assertEquals(14, updated.hardwareDensity)
        assertEquals(50, updated.lastManualSpec.widthMm)
        assertEquals(80, updated.lastManualSpec.heightMm)
        assertEquals(LabelPaperType.CONTINUOUS, updated.lastManualSpec.type)
        assertFalse(updated.includeQr)

        assertTrue(prefs.unbindDevice())
        val unbound = prefs.current()
        assertFalse(unbound.isBound)
        assertNull(unbound.boundAddress)
        assertNull(unbound.preferredTransport)
        // User's manual paper size & density survive unbind
        assertEquals(50, unbound.lastManualSpec.widthMm)
        assertEquals(4, unbound.densityPreset)
    }

    @Test
    fun beanRestingDaysHandlesPastPresentAndFutureRoastDates() {
        val today = LocalDate.of(2026, 12, 16)
        assertEquals(14L, BeanJarLabelModel.computeRestingDays(LocalDate.of(2026, 12, 2), today))
        assertEquals(0L, BeanJarLabelModel.computeRestingDays(today, today))
        assertNull(BeanJarLabelModel.computeRestingDays(LocalDate.of(2026, 12, 20), today))
        assertNull(BeanJarLabelModel.computeRestingDays(null, today))
    }

    @Test
    fun hardwareDensityPresetMappingRoundtrips() {
        for (preset in 1..4) {
            val hw = PrintJobConfig.hardwareDensityForPreset(preset)
            assertEquals(preset, PrintJobConfig.presetForHardwareDensity(hw))
        }
    }

    @Test
    fun shotSummaryFormatsActualAndTargetTempAndOmitsUnusedPreinfusion() {
        val zhNoPreinfusion = LabelCapabilities.formatShotSummary(
            grindText = null,
            actualTempRaw = "92.9 °C",
            targetTempC = 93,
            preinfusionSeconds = 0,
            stageCount = 3,
            flavorNotes = null,
            includeFlavor = true,
            actualTempFormatter = { "实测 $it" },
            targetTempFormatter = { "目标 ${it}°C" },
            preinfusionFormatter = { "预浸泡 ${it}s" },
            stagesFormatter = { "${it} 段" },
            fallback = "OpenHOYI",
        )
        assertEquals("实测 92.9°C · 目标 93°C · 3 段", zhNoPreinfusion)
        assertFalse(zhNoPreinfusion.contains("不使用"))

        val enWithPreinfusion = LabelCapabilities.formatShotSummary(
            grindText = "Grind 1.8",
            actualTempRaw = "92.9 °C",
            targetTempC = 93,
            preinfusionSeconds = 8,
            stageCount = 3,
            flavorNotes = "Jasmine, Peach",
            includeFlavor = true,
            actualTempFormatter = { "Actual $it" },
            targetTempFormatter = { "Target ${it}°C" },
            preinfusionFormatter = { "Pre-infuse ${it}s" },
            stagesFormatter = { "$it stages" },
            fallback = "OpenHOYI",
        )
        assertEquals("Grind 1.8 · Actual 92.9°C · Target 93°C · Pre-infuse 8s · 3 stages · Jasmine, Peach", enWithPreinfusion)
    }

    @Test
    fun rfidHidesManualPaperPickerWhileNoChipAndDisconnectedShowIt() {
        assertFalse(
            LabelCapabilities.shouldShowManualPaperPicker(
                DetectedMedia.RfidDetected(
                    spec = SupvanMediaCatalog.SPEC_40x30,
                    remainingCount = 120,
                    uuidHex = "01020304",
                    codeHex = "5001",
                    serialNumber = 1,
                ),
            ),
        )
        assertTrue(
            LabelCapabilities.shouldShowManualPaperPicker(
                DetectedMedia.NoChipFallback(SupvanMediaCatalog.SPEC_40x60),
            ),
        )
        assertTrue(LabelCapabilities.shouldShowManualPaperPicker(null))
    }

    @Test
    fun recipeQrSwitchRequiresAtLeast40x60mm() {
        assertFalse(LabelCapabilities.supportsRecipeQr(SupvanMediaCatalog.SPEC_40x30, LabelTemplateId.BEAN_JAR))
        assertFalse(LabelCapabilities.supportsRecipeQr(SupvanMediaCatalog.SPEC_50x30, LabelTemplateId.SHOT_MINI_RECEIPT))
        assertFalse(LabelCapabilities.supportsRecipeQr(SupvanMediaCatalog.SPEC_40x60, LabelTemplateId.SELF_TEST))
        assertTrue(LabelCapabilities.supportsRecipeQr(SupvanMediaCatalog.SPEC_40x60, LabelTemplateId.BEAN_JAR))
        assertTrue(LabelCapabilities.supportsRecipeQr(SupvanMediaCatalog.SPEC_40x60, LabelTemplateId.SHOT_MINI_RECEIPT))
        assertTrue(LabelCapabilities.supportsRecipeQr(SupvanMediaCatalog.SPEC_50x80, LabelTemplateId.AI_CUP_STICKER))
    }

    @Test
    fun cupStickerBrewSpecAndFlavorFallbackWorkCleanly() {
        val specLine = LabelCapabilities.formatCupStickerBrewSpec(
            doseMg = 18_000L,
            yieldHundredthsGram = 573,
            durationSeconds = "15",
            doseFormatter = { "18" },
        )
        assertEquals("18g → 5.7g · 1:0.3 · 15s", specLine)
        assertFalse(specLine.contains("BREWED BY"))

        val aiCopy = LabelCapabilities.resolveCupStickerCopy(
            aiReviewText = "甜感突出\n酸质明亮",
            includeAiReview = true,
            tastingNoteFallback = "白桃",
            flavorNotesFallback = "茉莉花",
            includeFlavor = true,
            fallbackQuote = "一杯认真萃取的好咖啡",
        )
        assertEquals("甜感突出 · 酸质明亮", aiCopy.text)
        assertTrue(aiCopy.isAiReview)
        assertFalse(aiCopy.isFallback)

        val flavorFallback = LabelCapabilities.resolveCupStickerCopy(
            aiReviewText = null,
            includeAiReview = true,
            tastingNoteFallback = null,
            flavorNotesFallback = "茉莉花、白桃、柑橘酸质",
            includeFlavor = true,
            fallbackQuote = "一杯认真萃取的好咖啡",
        )
        assertEquals("茉莉花、白桃、柑橘酸质", flavorFallback.text)
        assertFalse(flavorFallback.isAiReview)
        assertFalse(flavorFallback.isFallback)

        val defaultFallback = LabelCapabilities.resolveCupStickerCopy(
            aiReviewText = null,
            includeAiReview = true,
            tastingNoteFallback = null,
            flavorNotesFallback = null,
            includeFlavor = true,
            fallbackQuote = "一杯认真萃取的好咖啡",
        )
        assertEquals("一杯认真萃取的好咖啡", defaultFallback.text)
        assertTrue(defaultFallback.isFallback)
    }

    @Test
    fun beanJarFooterUsesPureWhiteBackgroundWithoutDitherShading() {
        assertFalse(BeanJarLabelRenderer.USES_FOOTER_DITHER_SHADING)
    }

    @Test
    fun marklifeP50sPreferencesPersistProtocolAndHorizontalOffsetAcrossUnbind() {
        val prefs = LabelPrinterPreferences(MemoryStorage())
        assertTrue(
            prefs.bindDevice(
                address = "B0:50:50:00:00:01",
                name = "P50S-MOCK-BLE",
                modelHint = MarklifeP50Protocol.DEFAULT_MODEL_HINT,
                transport = TransportKind.BLE_GATT,
                protocolId = MarklifeP50Protocol.PROTOCOL_ID,
            ),
        )
        val bound = prefs.current()
        assertEquals(MarklifeP50Protocol.PROTOCOL_ID, bound.boundProtocolId)
        assertEquals(LabelPrinterFamily.MARKLIFE_P50S, bound.resolvedFamily)
        assertEquals(0, bound.horizontalOffsetDots)

        // Save offset and verify clamping to [-32, +32]
        assertTrue(prefs.save(bound.copy(horizontalOffsetDots = 12)))
        assertEquals(12, prefs.current().horizontalOffsetDots)
        assertEquals(1.5f, prefs.current().horizontalOffsetMm, 0.001f)

        assertTrue(prefs.save(bound.copy(horizontalOffsetDots = 99)))
        assertEquals(PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS, prefs.current().horizontalOffsetDots)

        assertTrue(prefs.save(bound.copy(horizontalOffsetDots = -99)))
        assertEquals(-PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS, prefs.current().horizontalOffsetDots)

        // Unbind clears bound protocol while preserving horizontal offset preference
        assertTrue(prefs.unbindDevice())
        val unbound = prefs.current()
        assertFalse(unbound.isBound)
        assertNull(unbound.boundProtocolId)
        assertEquals(-PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS, unbound.horizontalOffsetDots)
    }

    @Test
    fun legacySupvanBindingWithoutProtocolIdResolvesToSupvanAndUnsupportedMediaKeepsManualPicker() {
        val storage = MemoryStorage()
        storage.write(
            mapOf(
                "bound_address" to "A4:93:40:11:22:33",
                "bound_name" to "T0145B251201",
                "bound_model" to "T50 Pro",
                "preferred_transport" to "ble_gatt",
            ),
        )
        val legacy = LabelPrinterPreferences(storage).current()
        assertNull(legacy.boundProtocolId)
        assertEquals(LabelPrinterFamily.SUPVAN_T50, legacy.resolvedFamily)
        assertEquals(SupvanT50Protocol.PROTOCOL_ID, legacy.resolvedFamily.protocolId)

        assertTrue(
            LabelCapabilities.shouldShowManualPaperPicker(
                DetectedMedia.UnsupportedByPrinter(SupvanMediaCatalog.SPEC_40x30),
            ),
        )
        assertEquals("0.0 mm", LabelPrinterPresentation.formatHorizontalOffsetMm(0))
        assertEquals("+0.5 mm", LabelPrinterPresentation.formatHorizontalOffsetMm(4))
        assertEquals("-1.0 mm", LabelPrinterPresentation.formatHorizontalOffsetMm(-8))
        assertEquals("+4.0 mm", LabelPrinterPresentation.formatHorizontalOffsetMm(32))
        assertEquals("-4.0 mm", LabelPrinterPresentation.formatHorizontalOffsetMm(-32))

        val p50Caps = LabelPrinterRegistry.capabilitiesFor(LabelPrinterFamily.MARKLIFE_P50S)
        assertEquals(PrinterConnectionPolicy.EPHEMERAL_PER_JOB, p50Caps.connectionPolicy)
        assertFalse(p50Caps.supportsRfid)
        assertFalse(p50Caps.supportsBatteryQuery)
        assertFalse(p50Caps.supportsClassicRfcomm)
        assertTrue(p50Caps.supportsHorizontalOffset)

        val supvanCaps = LabelPrinterRegistry.capabilitiesFor(LabelPrinterFamily.SUPVAN_T50)
        assertEquals(PrinterConnectionPolicy.ON_DEMAND_KEEP_ALIVE_45S, supvanCaps.connectionPolicy)
        assertTrue(supvanCaps.supportsRfid)
        assertTrue(supvanCaps.supportsBatteryQuery)
        assertTrue(supvanCaps.supportsClassicRfcomm)
        assertFalse(supvanCaps.supportsHorizontalOffset)
    }
}
