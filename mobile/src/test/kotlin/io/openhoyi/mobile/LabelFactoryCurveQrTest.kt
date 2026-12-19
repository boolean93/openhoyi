package io.openhoyi.mobile

import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater

class LabelFactoryCurveQrTest {
    private fun loadFactoryLibrary(): CurveLibrary {
        val curves = File("src/main/assets/factory_curves_v3.tsv")
            .inputStream()
            .use(FactoryCurveCatalog::load)
        assertEquals(100, curves.size)
        return CurveLibrary(curves)
    }

    @Test
    fun all100FactoryCurvesEncodeDecodeAndFitAllThreeT50ProTemplates() {
        val library = loadFactoryLibrary()
        val recipeTemplates = listOf(
            LabelTemplateId.BEAN_JAR,
            LabelTemplateId.SHOT_MINI_RECEIPT,
            LabelTemplateId.AI_CUP_STICKER,
        )
        val qrSpecs = listOf(
            SupvanMediaCatalog.SPEC_40x60,
            SupvanMediaCatalog.SPEC_50x80,
        )

        var maxQrModules = 0
        var maxUrlChars = 0

        for (item in library.items) {
            assertNotNull("Expected factory curve for ${item.id}", item.factoryCurve)
            assertNull("Factory item must not have customDocument", item.customDocument)
            assertNull("Factory item must not have sequenceDocument", item.sequenceDocument)

            val expectedDoc = CustomCurveDocument.fromLibraryItem(item)
            val shareUrl = CurveShareCodec.encodeShareUrl(item)
            assertNotNull("Missing share URL for factory curve ${item.id} (${item.name})", shareUrl)
            val url = requireNotNull(shareUrl)
            assertTrue("Share URL must use canonical prefix for ${item.id}", url.startsWith(CurveShareCodec.PAGES_BASE_URL))
            maxUrlChars = maxOf(maxUrlChars, url.length)

            val decoded = CurveShareCodec.decodeAnyImportInput(url)
            assertTrue("Expected SingleCurve decode for ${item.id}", decoded is DecodedCurveShare.SingleCurve)
            val restored = (decoded as DecodedCurveShare.SingleCurve).document
            assertEquals("Round-trip mismatch for ${item.id}", expectedDoc.copy(id = restored.id, category = null), restored)

            // Verify every single one of the 100 factory curves renders at >= 2 dots/module
            // on all three QR-capable T50 Pro templates at 40x60mm and 50x80mm.
            for (spec in qrSpecs) {
                for (template in recipeTemplates) {
                    val boxDots = requireNotNull(LabelCapabilities.maxQrBoxDots(spec, template))
                    val plan = LabelCapabilities.planCrispQr(url, boxDots, boxDots)
                    assertNotNull(
                        "QR plan failed for ${item.id} (${item.name}) on ${template.key} ${spec.displaySize} (box=${boxDots}px, urlLen=${url.length})",
                        plan,
                    )
                    val nonNullPlan = requireNotNull(plan)
                    assertTrue(
                        "Module size must be >= 2 dots for ${item.id} on ${template.key}",
                        nonNullPlan.modulePx >= LabelCapabilities.QR_MIN_MODULE_DOTS,
                    )
                    assertTrue(
                        "Rendered QR (${nonNullPlan.totalPx}px) must fit inside box (${boxDots}px)",
                        nonNullPlan.totalPx <= boxDots.toInt(),
                    )
                    maxQrModules = maxOf(maxQrModules, nonNullPlan.qr.size)
                }
            }
        }

        assertTrue("Expected all 100 factory URLs to stay compact (<= 140 chars), max=$maxUrlChars", maxUrlChars <= 140)
        assertTrue("Expected all 100 factory QR matrices <= 49 modules, max=$maxQrModules", maxQrModules <= 49)
    }

    @Test
    fun rasterizedFactoryQrMonoBitmapHasCleanQuietZoneAndFinderPatternsAcrossAllThreeTemplates() {
        val library = loadFactoryLibrary()
        val representatives = listOf(
            requireNotNull(library.find("factory-v3-001")), // Espresso深烘
            requireNotNull(library.find("factory-v3-002")), // SOE浅烘
            requireNotNull(library.find("factory-v3-050")), // 浅烘Slayer长预浸 (max UTF-8 name)
            requireNotNull(library.find("factory-v3-100")), // 超萃实验档A
        )
        val templates = listOf(
            LabelTemplateId.BEAN_JAR,
            LabelTemplateId.SHOT_MINI_RECEIPT,
            LabelTemplateId.AI_CUP_STICKER,
        )

        for (item in representatives) {
            val url = requireNotNull(CurveShareCodec.encodeShareUrl(item))
            for (template in templates) {
                val boxDots = requireNotNull(LabelCapabilities.maxQrBoxDots(SupvanMediaCatalog.SPEC_40x60, template))
                val plan = requireNotNull(LabelCapabilities.planCrispQr(url, boxDots, boxDots))
                val mono = plan.toMonoBitmap()
                assertEquals(plan.totalPx, mono.width)
                assertEquals(plan.totalPx, mono.height)
                verifyCrispQrBitmapIntegrity(mono, plan)
            }
        }

        // Optional offline preview PNG export for visual inspection (enabled only when env var is set).
        val previewDirPath = System.getenv("HOYI_LABEL_PREVIEW_DIR")
        if (!previewDirPath.isNullOrBlank()) {
            val dir = File(previewDirPath).apply { mkdirs() }
            exportTemplatePreviewPng(
                file = File(dir, "t50-bean-jar-40x60-factory-v3-001.png"),
                spec = SupvanMediaCatalog.SPEC_40x60,
                template = LabelTemplateId.BEAN_JAR,
                shareUrl = requireNotNull(CurveShareCodec.encodeShareUrl(requireNotNull(library.find("factory-v3-001")))),
            )
            exportTemplatePreviewPng(
                file = File(dir, "t50-shot-mini-receipt-40x60-factory-v3-050.png"),
                spec = SupvanMediaCatalog.SPEC_40x60,
                template = LabelTemplateId.SHOT_MINI_RECEIPT,
                shareUrl = requireNotNull(CurveShareCodec.encodeShareUrl(requireNotNull(library.find("factory-v3-050")))),
            )
            exportTemplatePreviewPng(
                file = File(dir, "t50-ai-cup-sticker-40x60-factory-v3-100.png"),
                spec = SupvanMediaCatalog.SPEC_40x60,
                template = LabelTemplateId.AI_CUP_STICKER,
                shareUrl = requireNotNull(CurveShareCodec.encodeShareUrl(requireNotNull(library.find("factory-v3-100")))),
            )
        }
    }

    @Test
    fun encodeShareUrlHandlesCustomDraftSequenceCapturedProfileAndEmptyItem() {
        val customDoc = CustomCurveDocument(
            id = "draft-11111111-2222-3333-4444-555555555555",
            name = "Custom Pressure",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(90, 500)),
            totalWaterLimitMl = 90,
            configuration = null,
        )
        val customItem = CurveLibraryItem(
            id = customDoc.id,
            name = customDoc.name,
            category = "中烘",
            details = "",
            controlProfile = null,
            customDocument = customDoc,
        )
        val customUrl = requireNotNull(CurveShareCodec.encodeShareUrl(customItem))
        assertEquals(customDoc.name, CurveShareCodec.decodeImportInput(customUrl).name)

        val seqDoc = CurveSequenceDocument(
            id = "seq-11111111-2222-3333-4444-555555555555",
            name = "Pour Over Sequence",
            targetHundredthsGram = 22500,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceDocument.AutoPourConfig(
                pours = 5,
                waterPerPourMl = 45,
                firstPourMl = 50,
                flowTenthsMlPerSecond = 40,
                cycleEverySeconds = 30,
                firstCycleSeconds = 40,
                startTemperatureC = 93,
                laterTemperatureC = 88,
                changeAtPour = 4,
                doseTenthsGram = 150,
            ),
        )
        val seqItem = CurveLibraryItem(
            id = seqDoc.id,
            name = seqDoc.name,
            category = "浅烘",
            details = "",
            controlProfile = null,
            sequenceDocument = seqDoc,
        )
        val seqUrl = requireNotNull(CurveShareCodec.encodeShareUrl(seqItem))
        val seqDecoded = CurveShareCodec.decodeAnyImportInput(seqUrl)
        assertTrue(seqDecoded is DecodedCurveShare.Sequence)
        assertEquals(seqDoc.name, (seqDecoded as DecodedCurveShare.Sequence).document.name)

        val captured = CurveCatalog.profiles.first()
        val capturedItem = CurveLibraryItem(
            id = captured.id,
            name = captured.name,
            category = "中烘",
            details = "",
            controlProfile = captured,
        )
        val capturedUrl = requireNotNull(CurveShareCodec.encodeShareUrl(capturedItem))
        assertEquals(captured.name, CurveShareCodec.decodeImportInput(capturedUrl).name)

        val emptyItem = CurveLibraryItem(
            id = "empty-item",
            name = "Empty",
            category = "其它",
            details = "",
            controlProfile = null,
        )
        assertNull(CurveShareCodec.encodeShareUrl(emptyItem))
    }

    private fun verifyCrispQrBitmapIntegrity(mono: MonoBitmap, plan: LabelCapabilities.CrispQrPlan) {
        val q = plan.quietModules * plan.modulePx
        val m = plan.modulePx
        val n = plan.qr.size

        // 1. Quiet zone border must be 100% white so thermal scanners reliably lock on.
        for (y in 0 until mono.height) {
            for (x in 0 until mono.width) {
                val inQuietZone = x < q || y < q || x >= mono.width - q || y >= mono.height - q
                if (inQuietZone) {
                    assertFalse("Quiet zone pixel ($x,$y) must be white", mono.get(x, y))
                }
            }
        }

        // 2. All three 7x7 finder patterns (top-left, top-right, bottom-left) must have crisp outer ring and 3x3 center.
        val finderOrigins = listOf(0 to 0, (n - 7) to 0, 0 to (n - 7))
        for ((fx, fy) in finderOrigins) {
            for (dy in 0 until 7) {
                for (dx in 0 until 7) {
                    val expectedBlack = dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx in 2..4 && dy in 2..4)
                    for (py in 0 until m) {
                        for (px in 0 until m) {
                            val actual = mono.get(q + (fx + dx) * m + px, q + (fy + dy) * m + py)
                            assertEquals("Finder pixel mismatch at ($fx+$dx,$fy+$dy)", expectedBlack, actual)
                        }
                    }
                }
            }
        }

        // 3. Verify every rendered module matches the encoded QR matrix bit-for-bit.
        var blackModules = 0
        for (my in 0 until n) {
            for (mx in 0 until n) {
                val expected = plan.qr.get(mx, my)
                if (expected) blackModules++
                assertEquals(expected, mono.get(q + mx * m, q + my * m))
            }
        }
        val ratio = blackModules.toDouble() / (n * n).toDouble()
        assertTrue("Unexpected QR black module density: $ratio", ratio in 0.25..0.75)
    }

    private fun exportTemplatePreviewPng(
        file: File,
        spec: LabelPaperSpec,
        template: LabelTemplateId,
        shareUrl: String,
    ) {
        val w = spec.widthDots
        val h = spec.heightDots
        val boxDots = requireNotNull(LabelCapabilities.maxQrBoxDots(spec, template))
        val plan = requireNotNull(LabelCapabilities.planCrispQr(shareUrl, boxDots, boxDots))
        val qrMono = plan.toMonoBitmap()

        val label = MonoBitmap(w, h)
        // Outer 2-dot thermal label border matching LabelCanvasSupport safeRect (8, 10, w-8, h-10)
        drawRectOutline(label, 8, 10, w - 8, h - 10, thickness = 2)

        val qrOriginX: Int
        val qrOriginY: Int
        when (template) {
            LabelTemplateId.BEAN_JAR -> {
                drawHLine(label, 18, w - 18, 66, 2)
                drawHLine(label, 18, w - 18, h - 58, 2)
                // Simulated resting-day inverted badge at top-right
                fillRect(label, w - 74, 20, w - 18, 48)
                // Simulated text blocks on left of QR
                fillRect(label, 18, 24, 185, 42)
                fillRect(label, 18, 92, 148, 106)
                fillRect(label, 18, 118, 134, 130)
                fillRect(label, 18, 144, 144, 156)
                fillRect(label, 18, h - 44, 250, h - 30)
                qrOriginX = w - 18 - qrMono.width
                qrOriginY = 66 + ((h - 58 - 66) - qrMono.height) / 2
            }
            LabelTemplateId.SHOT_MINI_RECEIPT -> {
                drawHLine(label, 16, w - 16, 62, 2)
                drawHLine(label, 16, w - 16, 106, 2)
                // KPI 4-cell dividers
                val cellW = (w - 32) / 4
                for (i in 1..3) drawVLine(label, 16 + i * cellW, 62, 106, 1)
                // Extraction plot frame + monochrome curve
                drawRectOutline(label, 36, 118, w - 36, 304, thickness = 2)
                drawLine(label, 40, 294, 96, 175, 2)
                drawLine(label, 96, 175, 195, 160, 2)
                drawLine(label, 195, 160, w - 42, 235, 2)
                // Footer divider + QR box at bottom-right
                val footerTop = 344
                drawHLine(label, 16, w - 16, footerTop, 2)
                fillRect(label, 16, footerTop + 12, 175, footerTop + 24)
                fillRect(label, 16, footerTop + 34, 155, footerTop + 46)
                fillRect(label, 16, footerTop + 56, 165, footerTop + 68)
                qrOriginX = w - 16 - qrMono.width
                qrOriginY = footerTop + 4
            }
            LabelTemplateId.AI_CUP_STICKER -> {
                drawHLine(label, 18, w - 18, 78, 2)
                drawHLine(label, 18, w - 18, h - 42, 2)
                fillRect(label, 18, 22, 210, 40)
                fillRect(label, 18, 50, 230, 62)
                // Inverted AI review tag pill + quote lines on left of QR
                fillRect(label, 18, 92, 92, 112)
                fillRect(label, 18, 126, 152, 138)
                fillRect(label, 18, 148, 144, 160)
                fillRect(label, 18, 170, 156, 182)
                fillRect(label, 18, h - 30, 210, h - 20)
                qrOriginX = w - 18 - qrMono.width
                qrOriginY = 78 + ((h - 42 - 78) - qrMono.height) / 2
            }
            LabelTemplateId.SELF_TEST -> return
        }

        // Blit crisp 1-bit QR MonoBitmap at 1:1 physical 203 DPI thermal dots
        for (y in 0 until qrMono.height) {
            for (x in 0 until qrMono.width) {
                label.set(qrOriginX + x, qrOriginY + y, qrMono.get(x, y))
            }
        }

        writeGrayscalePng(file, label, scale = 3)
    }

    private fun drawHLine(bmp: MonoBitmap, x0: Int, x1: Int, y: Int, thickness: Int) {
        for (dy in 0 until thickness) for (x in x0..x1) bmp.set(x, y + dy, true)
    }

    private fun drawVLine(bmp: MonoBitmap, x: Int, y0: Int, y1: Int, thickness: Int) {
        for (dx in 0 until thickness) for (y in y0..y1) bmp.set(x + dx, y, true)
    }

    private fun drawRectOutline(bmp: MonoBitmap, x0: Int, y0: Int, x1: Int, y1: Int, thickness: Int) {
        drawHLine(bmp, x0, x1, y0, thickness)
        drawHLine(bmp, x0, x1, y1 - thickness + 1, thickness)
        drawVLine(bmp, x0, y0, y1, thickness)
        drawVLine(bmp, x1 - thickness + 1, y0, y1, thickness)
    }

    private fun fillRect(bmp: MonoBitmap, x0: Int, y0: Int, x1: Int, y1: Int) {
        for (y in y0 until y1) for (x in x0 until x1) bmp.set(x, y, true)
    }

    private fun drawLine(bmp: MonoBitmap, x0: Int, y0: Int, x1: Int, y1: Int, thickness: Int) {
        val steps = maxOf(kotlin.math.abs(x1 - x0), kotlin.math.abs(y1 - y0)).coerceAtLeast(1)
        for (i in 0..steps) {
            val x = x0 + (x1 - x0) * i / steps
            val y = y0 + (y1 - y0) * i / steps
            for (dy in 0 until thickness) for (dx in 0 until thickness) bmp.set(x + dx, y + dy, true)
        }
    }

    private fun writeGrayscalePng(file: File, mono: MonoBitmap, scale: Int) {
        val outW = mono.width * scale
        val outH = mono.height * scale
        val raw = ByteArrayOutputStream(outH * (outW + 1))
        for (y in 0 until outH) {
            raw.write(0) // PNG filter type 0 (None)
            val srcY = y / scale
            for (x in 0 until outW) {
                raw.write(if (mono.get(x / scale, srcY)) 0x14 else 0xFF)
            }
        }
        val compressed = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        deflater.setInput(raw.toByteArray())
        deflater.finish()
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) compressed.write(buf, 0, n)
        }
        deflater.end()

        val png = ByteArrayOutputStream()
        png.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(outW)
                writeInt(outH)
                writeByte(8) // 8-bit grayscale
                writeByte(0) // color type 0 (grayscale)
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
        }.toByteArray()
        writeChunk(png, "IHDR", ihdr)
        writeChunk(png, "IDAT", compressed.toByteArray())
        writeChunk(png, "IEND", ByteArray(0))
        file.writeBytes(png.toByteArray())
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val dos = DataOutputStream(out)
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        dos.writeInt(crc)
    }
}
