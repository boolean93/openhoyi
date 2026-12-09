package io.openhoyi.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShotPrintReceiptTest {
    @Test
    fun rotateAndPackMonochromeProducesExact576DotEscPosBands() {
        val landscapeW = 16
        val landscapeH = 8
        val pixels = IntArray(landscapeW * landscapeH) { 0xFFFFFFFF.toInt() }
        // Top-left pixel (0, 0) in landscape rotates 90° CW to (7, 0) in 8x16 portrait roll.
        pixels[0] = 0xFF000000.toInt()
        // Bottom-left pixel (0, 7) in landscape rotates 90° CW to (0, 0) -> MSB (0x80) of byte 0.
        pixels[(landscapeH - 1) * landscapeW] = 0xFF000000.toInt()

        val rotated = EscPosThermalEncoder.rotate90ClockwiseForRoll(pixels, landscapeW, landscapeH)
        assertEquals(8, rotated.widthDots)
        assertEquals(16, rotated.heightDots)

        val raster = EscPosThermalEncoder.packMonochromeRaster(rotated.argbPixels, rotated.widthDots, rotated.heightDots)
        assertEquals(16, raster.size)
        assertEquals(0x81.toByte(), raster[0])
        for (row in 1 until 16) {
            assertEquals(0.toByte(), raster[row])
        }

        val full576 = ByteArray((576 / 8) * 400)
        val packets = EscPosThermalEncoder.encodeEscPosJob(
            rasterBytes = full576,
            widthDots = 576,
            heightDots = 400,
            feedLines = 4,
            autoCut = true,
            maxBandRows = 192,
        )
        // Header + 3 bands (192 + 192 + 16 = 400 rows) + trailer
        assertEquals(5, packets.size)
        assertArrayEquals(byteArrayOf(0x1B, 0x40, 0x1B, 0x61, 0x01), packets[0])
        val band0 = packets[1]
        assertEquals(0x1D.toByte(), band0[0])
        assertEquals(0x76.toByte(), band0[1])
        assertEquals(0x30.toByte(), band0[2])
        assertEquals(72.toByte(), band0[4]) // 576 / 8 = 72 bytes per row
        assertEquals(192.toByte(), band0[6])
        val trailer = packets.last()
        // Contains GS V B 0 partial cut sequence
        assertTrue(trailer.toList().windowed(4).any { it == listOf<Byte>(0x1D, 0x56, 0x42, 0x00) })

        val noCut = EscPosThermalEncoder.encodeEscPosJob(full576, 576, 400, autoCut = false).last()
        assertFalse(noCut.toList().windowed(4).any { it == listOf<Byte>(0x1D, 0x56, 0x42, 0x00) })
    }

    @Test
    fun receiptBuilderPreservesObservedDataAndNeverFabricatesMissingScaleValues() {
        val entry = ShotHistory.Entry(
            id = "shot-cafe-01",
            curveId = "factory-v3-001",
            startedAtMs = 1764633600000L,
            endedAtMs = 1764633627000L,
            elapsedMs = 27_000L,
            status = ShotHistory.Status.ENDED,
            reason = null,
            weightHundredthsGram = 3620,
            observedMachineElapsedSeconds = 27,
            timingEvidenceVersion = 1,
        )
        val samples = listOf(
            ShotPoint(0L, 12, 24, 0, 9210, 0, 0, true, 0x01),
            ShotPoint(5_000L, 86, 18, 120, 9260, 840, 185, true, 0x01),
            ShotPoint(10_000L, 0, 0, 120, 9240, null, null, false, 0x80), // Brew-wait pause gap
            ShotPoint(26_500L, 62, 15, 684, 9280, 3620, 160, true, 0x01),
        )
        val notes = BrewJournal.Notes(
            beanName = "埃塞俄比亚 花魁 SOE",
            doseMg = 18_000L,
            grind = "1.8",
            taste = "柑橘、茉莉与焦糖甜感",
        )
        val model = ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = "经典意式变压",
            points = samples,
            notes = notes,
            recipeSummaryHeadline = "93 °C · 36.0 g · 3 段",
            recipeAdvice = "中浅烘果香浓缩方案",
            statusBadge = null,
            options = ShotPrintOptions(
                paper = ThermalPaperSpec.PAPER_80MM,
                shopSignature = "山风咖啡馆",
                includeNotes = true,
            ),
        )
        assertEquals("18 g", model.doseGrams)
        assertEquals("36.2 g", model.yieldGrams)
        assertEquals("1:2.0", model.ratioText)
        assertEquals("27 s", model.durationSeconds)
        assertEquals("68.4 ml", model.waterMl)
        assertEquals("92.8 °C", model.temperatureSummary)
        assertEquals("埃塞俄比亚 花魁 SOE", model.beanName)
        assertEquals("山风咖啡馆", model.shopSignature)
        assertEquals(SecondaryScaleKind.SCALE_FLOW_GPS, model.scaleKind)
        // Pause frame splits pressure and water flow into two disjoint observed segments.
        assertEquals(2, model.pressureSegments.size)
        assertEquals(2, model.waterFlowSegments.size)

        // Without scale readings or personal notes ON, ratio/yield are never inferred from water volume.
        val unscaledEntry = entry.copy(weightHundredthsGram = null, status = ShotHistory.Status.UNKNOWN)
        val unscaledPoints = samples.map { it.copy(weightHundredthsGram = null, scaleFlowHundredths = null) }
        val minimal = ShotPrintReceiptBuilder.build(
            entry = unscaledEntry,
            curveTitle = "手动萃取",
            points = unscaledPoints,
            notes = notes,
            recipeSummaryHeadline = null,
            recipeAdvice = null,
            statusBadge = "结果未确认",
            options = ShotPrintOptions(paper = ThermalPaperSpec.PAPER_58MM, includeNotes = false),
        )
        assertNull(minimal.yieldGrams)
        assertNull(minimal.ratioText)
        assertNull(minimal.tastingNote)
        assertEquals("结果未确认", minimal.statusBadge)
        assertEquals(SecondaryScaleKind.NONE, minimal.scaleKind)
    }

    @Test
    fun preferencesPersistPaperSignatureAndPrinterSelection() {
        val map = mutableMapOf<String, String?>()
        val prefs = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = map[key]
            override fun write(values: Map<String, String?>): Boolean {
                map.putAll(values)
                return true
            }
        })
        assertEquals(ThermalPaperSpec.PAPER_80MM, prefs.current().paper)
        assertTrue(prefs.current().includeNotes)

        prefs.save(
            ShotPrintOptions(
                paper = ThermalPaperSpec.PAPER_58MM,
                shopSignature = "  HOYI Coffee Lab  ",
                includeNotes = false,
                autoCut = false,
                printerAddress = "AA:BB:CC:DD:EE:FF",
                printerName = "Gprinter GP-80",
            ),
        )
        val restored = prefs.current()
        assertEquals(ThermalPaperSpec.PAPER_58MM, restored.paper)
        assertEquals("HOYI Coffee Lab", restored.shopSignature)
        assertFalse(restored.includeNotes)
        assertFalse(restored.autoCut)
        assertEquals("AA:BB:CC:DD:EE:FF", restored.printerAddress)
        assertEquals("Gprinter GP-80", restored.printerName)
    }

    @Test
    fun formatShotCsvAndThemeMappingWork() {
        assertEquals(ShareCardTheme.PORCELAIN, ShareCardTheme.fromKey(null))
        assertEquals(ShareCardTheme.OBSIDIAN, ShareCardTheme.fromKey("obsidian"))
        val csv = ShotShareCardRenderer.formatShotCsv(
            listOf(
                ShotPoint(
                    elapsedMs = 1500L,
                    pressureTenthsBar = 87,
                    temperatureHundredthsC = 9310,
                    waterTenthsMl = 120,
                    machineFlowTenthsMlPerSecond = 22,
                    scaleFlowHundredths = 115,
                    weightHundredthsGram = 320,
                    brewing = true,
                ),
            ),
        )
        val lines = csv.trim().lines()
        assertEquals("elapsed_s,pressure_bar,water_flow_ml_s,weight_g,scale_flow_g_s,temperature_c", lines[0])
        assertEquals("1.50,8.70,2.20,3.20,1.15,93.1", lines[1])
    }

    @Test
    fun beanFlavorToggleRecipeToggleAndCompactPriorityWork() {
        val entry = ShotHistory.Entry(
            id = "shot-flavor-01",
            curveId = "factory-v3-001",
            startedAtMs = 1764633600000L,
            endedAtMs = 1764633627000L,
            elapsedMs = 27_000L,
            status = ShotHistory.Status.ENDED,
            reason = null,
            weightHundredthsGram = 3600,
            observedMachineElapsedSeconds = 27,
            timingEvidenceVersion = 1,
        )
        val notes = BrewJournal.Notes(
            beanId = "bean-yirga",
            beanName = "耶加雪菲 水洗",
            doseMg = 18_000L,
            taste = "甜感明显，酸质柔和",
        )
        val full = ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = "经典意式",
            points = emptyList(),
            notes = notes,
            recipeSummaryHeadline = "93 °C · 36.0 g",
            recipeAdvice = "适合中浅烘",
            statusBadge = null,
            options = ShotPrintOptions(
                paper = ThermalPaperSpec.PAPER_58MM,
                includeBeanFlavor = true,
                includeNotes = true,
                includeRecipeInfo = true,
                compactPriority = CompactTextPriority.TASTING_NOTE,
            ),
            beanFlavor = "茉莉花、白桃、蜂蜜",
        )
        assertEquals("茉莉花、白桃、蜂蜜", full.beanFlavor)
        assertEquals("甜感明显，酸质柔和", full.tastingNote)
        assertEquals("适合中浅烘", full.recipeAdvice)

        val labels = ShotReceiptRenderer.Labels(
            leftAxisTitle = "", rightAxisTitle = "", legendPressure = "", legendWaterFlow = "",
            legendScaleFlow = "", legendScaleWeight = "", legendTemp = "", noSamples = "",
            sectionDateTime = "", sectionProfile = "", sectionMetrics = "", sectionGrindTemp = "",
            sectionBean = "豆款", sectionBeanFlavor = "豆子风味", sectionRecipeInfo = "配方说明",
            sectionTaste = "风味与复盘", fieldDose = "", fieldYield = "", fieldDuration = "",
            fieldCoverage = "", fieldWater = "", fieldGrind = "", fieldTemp = "",
        )
        val tasteFirst = ShotReceiptRenderer.compactSummaryBlocks(full, labels)
        assertEquals(listOf("风味与复盘", "豆子风味", "配方说明"), tasteFirst.map { it.first })

        val flavorFirst = ShotReceiptRenderer.compactSummaryBlocks(
            full.copy(compactPriority = CompactTextPriority.BEAN_FLAVOR),
            labels,
        )
        assertEquals(listOf("豆子风味", "风味与复盘", "配方说明"), flavorFirst.map { it.first })

        val hidden = ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = "经典意式",
            points = emptyList(),
            notes = notes,
            recipeSummaryHeadline = "93 °C · 36.0 g",
            recipeAdvice = "适合中浅烘",
            statusBadge = null,
            options = ShotPrintOptions(
                includeBeanFlavor = false,
                includeNotes = true,
                includeRecipeInfo = false,
            ),
            beanFlavor = "茉莉花、白桃、蜂蜜",
        )
        assertNull(hidden.beanFlavor)
        assertNull(hidden.recipeHeadline)
        assertNull(hidden.recipeAdvice)
        assertEquals("甜感明显，酸质柔和", hidden.tastingNote)

        val map = mutableMapOf<String, String?>()
        val prefs = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = map[key]
            override fun write(values: Map<String, String?>): Boolean {
                map.putAll(values)
                return true
            }
        })
        assertTrue(prefs.current().includeBeanFlavor)
        assertTrue(prefs.current().includeRecipeInfo)
        assertEquals(CompactTextPriority.BEAN_FLAVOR, prefs.current().compactPriority)
        prefs.save(
            ShotPrintOptions(
                includeBeanFlavor = false,
                includeRecipeInfo = false,
                compactPriority = CompactTextPriority.RECIPE_INFO,
            ),
        )
        val restored = prefs.current()
        assertFalse(restored.includeBeanFlavor)
        assertFalse(restored.includeRecipeInfo)
        assertEquals(CompactTextPriority.RECIPE_INFO, restored.compactPriority)
    }
}
