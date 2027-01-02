package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurveShareCodecTest {
    private val sampleFlow = CustomCurveDocument(
        id = "draft-11111111-2222-3333-4444-555555555555",
        name = "浅烘花香 · 变流渐降",
        temperatureC = 93,
        targetHundredthsGram = 3800,
        controlMode = CustomCurveDocument.ControlMode.FLOW,
        stages = listOf(
            CustomCurveDocument.Stage(30, 150),
            CustomCurveDocument.Stage(32, 250),
            CustomCurveDocument.Stage(24, 250),
            CustomCurveDocument.Stage(16, 200),
        ),
        totalWaterLimitMl = 100,
        configuration = CustomCurveDocument.Configuration(
            pressureLogic = false,
            variableFlowLogic = true,
            firstSegmentFlowMode = false,
            preinfusionSeconds = 4,
            firstDurationSeconds = 8,
            compensationHundredthsGram = -125,
            inactiveStages = emptyList(),
        ),
    )

    @Test fun roundTripSchema3FlowCurvePreservesEveryFieldExceptDefaultId() {
        val url = CurveShareCodec.encodeShareUrl(sampleFlow)
        assertTrue(url.startsWith(CurveShareCodec.PAGES_BASE_URL))
        assertTrue("Expected compact URL <= 160 chars, got ${url.length}: $url", url.length <= 160)

        val decoded = CurveShareCodec.decodeImportInput(url)
        assertEquals(sampleFlow.copy(id = decoded.id), decoded)
        assertEquals(decoded.id, CurveShareCodec.decodeImportInput(url).id)
    }

    @Test fun roundTripSchema3PressureWithInactiveStagesAndNullWaterLimit() {
        val doc = CustomCurveDocument(
            id = "draft-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            name = "Classic 9-bar",
            temperatureC = 92,
            targetHundredthsGram = 0,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(
                CustomCurveDocument.Stage(30, 120),
                CustomCurveDocument.Stage(90, 480),
            ),
            totalWaterLimitMl = null,
            configuration = CustomCurveDocument.Configuration(
                pressureLogic = true,
                variableFlowLogic = false,
                firstSegmentFlowMode = false,
                preinfusionSeconds = 3,
                firstDurationSeconds = 6,
                compensationHundredthsGram = 250,
                inactiveStages = listOf(
                    CustomCurveDocument.Stage(60, 0),
                    CustomCurveDocument.Stage(0, 0),
                ),
            ),
        )
        val payload = CurveShareCodec.encodePayload(doc, includeUuid = true)
        val decoded = CurveShareCodec.decodePayload(payload)
        assertEquals(doc, decoded)
    }

    @Test fun roundTripSchema1AndSchema2AndLegacyJsonFallback() {
        val schema1 = CustomCurveDocument(
            id = "draft-12345678-1234-1234-1234-1234567890ab",
            name = "Simple Pressure",
            temperatureC = 94,
            targetHundredthsGram = 3600,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(CustomCurveDocument.Stage(90, 500)),
            totalWaterLimitMl = null,
            configuration = null,
        )
        val schema2Raw = CustomCurveDocument(
            id = "draft-12345678-1234-1234-1234-1234567890ac",
            name = "Raw Flow",
            temperatureC = 90,
            targetHundredthsGram = 4000,
            controlMode = CustomCurveDocument.ControlMode.FLOW_RAW,
            stages = listOf(CustomCurveDocument.Stage(45, 300), CustomCurveDocument.Stage(35, 300)),
            totalWaterLimitMl = 90,
            configuration = null,
        )
        val decoded1 = CurveShareCodec.decodeImportInput(CurveShareCodec.encodeDeepLink(schema1))
        assertEquals(schema1.copy(id = decoded1.id), decoded1)

        val decoded2 = CurveShareCodec.decodeImportInput(CurveShareCodec.encodeShareUrl(schema2Raw))
        assertEquals(schema2Raw.copy(id = decoded2.id), decoded2)

        val legacyDecoded = CurveShareCodec.decodeImportInput(sampleFlow.encode())
        assertEquals(sampleFlow, legacyDecoded)
    }

    @Test fun rejectsCorruptedPayloadAndUnsupportedLinks() {
        val payload = CurveShareCodec.encodePayload(sampleFlow)
        val tampered = payload.dropLast(1) + if (payload.last() == 'A') 'B' else 'A'
        assertTrue(runCatching { CurveShareCodec.decodePayload(tampered) }.isFailure)
        assertNull(CurveShareCodec.extractPayloadFromLink("https://example.com/openhoyi/curve/#$payload"))
        assertNull(CurveShareCodec.extractPayloadFromLink("http://boolean93.github.io/openhoyi/curve/#$payload"))
        assertEquals(payload, CurveShareCodec.extractPayloadFromLink("openhoyi://curve?d=$payload"))
        assertEquals(payload, CurveShareCodec.extractPayloadFromLink("https://boolean93.github.io/openhoyi/curve#$payload"))
        assertNotEquals(payload, tampered)
    }

    @Test fun handlesMax100HanziNameWithinQrCapacity() {
        val longName = "花".repeat(100)
        val doc = sampleFlow.copy(name = longName)
        val url = CurveShareCodec.encodeShareUrl(doc)
        assertTrue("Expected max-name URL <= 520 chars, got ${url.length}", url.length <= 520)
        val decoded = CurveShareCodec.decodeImportInput(url)
        assertEquals(longName, decoded.name)

        val typicalQr = CurveQrMatrix.encode(CurveShareCodec.encodeShareUrl(sampleFlow))
        assertTrue("Expected compact QR <= 49 modules, got ${typicalQr.size}", typicalQr.size <= 49)

        val maxNameQr = CurveQrMatrix.encode(url)
        assertTrue("Expected max-name QR <= 93 modules, got ${maxNameQr.size}", maxNameQr.size <= 93)
    }

    @Test fun shareCardQrLayoutPreventsTinyCollapseForDenseSequenceCodes() {
        val denseUrl = "https://boolean93.github.io/openhoyi/curve/#" + "A".repeat(482)
        val mediumQr = CurveQrMatrix.encode(denseUrl)
        val lowQr = CurveQrMatrix.encode(denseUrl, io.nayuki.qrcodegen.QrCode.Ecc.LOW)
        assertTrue("Ecc.LOW (${lowQr.size}) should be <= Ecc.MEDIUM (${mediumQr.size})", lowQr.size <= mediumQr.size)

        listOf(29, 41, 49, 61, 73, 81, 89, 105, 125).forEach { size ->
            val spec = ShareCardCanvasKit.qrLayout(CurveQrMatrix(size, BooleanArray(size * size)))
            assertTrue("Expected modulePx >= 2 for size=$size, got ${spec.modulePx}", spec.modulePx >= 2f)
            assertTrue("Expected drawnSize >= 145 for size=$size, got ${spec.drawnSize}", spec.drawnSize >= 145f)
            assertTrue("Expected boxSize <= 320 for size=$size, got ${spec.boxSize}", spec.boxSize <= 320f)
            assertTrue(
                "Expected quiet zone >= 4 modules for size=$size (pad=${spec.quietPad}, mod=${spec.modulePx})",
                spec.quietPad >= spec.modulePx * 4f,
            )
            assertTrue(
                "Expected footer height to fit box with margin for size=$size",
                ShareCardCanvasKit.brandFooterHeight(CurveQrMatrix(size, BooleanArray(size * size))) >= spec.boxSize + 56f,
            )
        }
    }

    @Test fun crossPlatformGoldenVectorMatchesPagesDecoder() {
        val expectedPayload = CurveShareCodec.encodePayload(sampleFlow)
        // Verify deterministic binary encoding matches the exact vector tested by site/curve/curve.js.
        assertEquals(
            "AXddDtgAZAIECP-DHgCWIAD6GAD6EADIABzmtYXng5joirHpppkgwrcg5Y-Y5rWB5riQ6ZmNnIA",
            expectedPayload,
        )
    }

    @Test fun roundTripV2AutoPourSequenceAndQrCapacity() {
        val autoPour = CurveSequenceDocument(
            id = "seq-11111111-2222-3333-4444-555555555555",
            name = "四六法 · 浅烘手冲",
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
        val payload = CurveShareCodec.encodePayload(autoPour)
        assertEquals("AgBX5AAZ5Zub5YWt5rOVIMK3IOa1heeDmOaJi-WGsgcFLTIoHihdWAQAli0K", payload)
        val url = CurveShareCodec.encodeShareUrl(autoPour)
        assertTrue("Expected compact auto-pour URL <= 140 chars, got ${url.length}: $url", url.length <= 140)
        val decoded = CurveShareCodec.decodeAnyImportInput(url)
        assertTrue(decoded is DecodedCurveShare.Sequence)
        val seq = (decoded as DecodedCurveShare.Sequence).document
        assertEquals(autoPour.copy(id = seq.id), seq)
        assertEquals(seq.id, (CurveShareCodec.decodeAnyImportInput(CurveShareCodec.encodeDeepLink(autoPour)) as DecodedCurveShare.Sequence).document.id)
        val qr = CurveQrMatrix.encode(url)
        assertTrue("Expected compact auto-pour QR <= 45 modules, got ${qr.size}", qr.size <= 45)
    }

    @Test fun roundTripV2CustomGroupSequenceAndJsonFallback() {
        val bloomCurve = CustomCurveDocument(
            id = "draft-11111111-2222-3333-4444-555555555556",
            name = "轻柔闷蒸",
            temperatureC = 94,
            targetHundredthsGram = 0,
            controlMode = CustomCurveDocument.ControlMode.FLOW,
            stages = listOf(
                CustomCurveDocument.Stage(30, 200),
                CustomCurveDocument.Stage(30, 200),
            ),
            totalWaterLimitMl = 40,
            configuration = CustomCurveDocument.Configuration(
                pressureLogic = false,
                variableFlowLogic = true,
                firstSegmentFlowMode = true,
                preinfusionSeconds = 0,
                firstDurationSeconds = 0,
                compensationHundredthsGram = 0,
                inactiveStages = listOf(
                    CustomCurveDocument.Stage(0, 0),
                    CustomCurveDocument.Stage(0, 0),
                ),
            ),
        )
        val pourCurve = bloomCurve.copy(
            id = "draft-11111111-2222-3333-4444-555555555557",
            name = "恒流主注",
            temperatureC = 90,
            stages = listOf(
                CustomCurveDocument.Stage(45, 300),
                CustomCurveDocument.Stage(45, 300),
            ),
            totalWaterLimitMl = 60,
        )
        val group = CurveSequenceDocument(
            id = "seq-22222222-3333-4444-5555-666666666666",
            name = "两段变温编排",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
            customGroup = CurveSequenceDocument.CustomGroupConfig(
                groupRepeatCount = 1,
                steps = listOf(
                    CurveSequenceDocument.GroupStep(
                        sourceCurveId = "local-lib-id",
                        stepName = "高温闷蒸",
                        curve = bloomCurve,
                        repeatCount = 1,
                        restAfterSeconds = 25,
                    ),
                    CurveSequenceDocument.GroupStep(
                        sourceCurveId = null,
                        stepName = "低温分段",
                        curve = pourCurve,
                        repeatCount = 3,
                        restAfterSeconds = 18,
                    ),
                ),
            ),
        )
        val url = CurveShareCodec.encodeShareUrl(group)
        val share = CurveShareCodec.decodeAnyImportInput(url)
        assertTrue(share is DecodedCurveShare.Sequence)
        val decoded = (share as DecodedCurveShare.Sequence).document
        assertEquals(group.name, decoded.name)
        assertEquals(group.mode, decoded.mode)
        assertEquals(group.targetHundredthsGram, decoded.targetHundredthsGram)
        val decodedGroup = requireNotNull(decoded.customGroup)
        assertEquals(2, decodedGroup.steps.size)
        assertEquals("高温闷蒸", decodedGroup.steps[0].stepName)
        assertNull(decodedGroup.steps[0].sourceCurveId)
        assertEquals(25, decodedGroup.steps[0].restAfterSeconds)
        assertEquals(3, decodedGroup.steps[1].repeatCount)
        assertEquals(90, decodedGroup.steps[1].curve.temperatureC)
        assertEquals(60, decodedGroup.steps[1].curve.totalWaterLimitMl)

        // JSON fallback still decodes sequences directly
        val fromJson = CurveShareCodec.decodeAnyImportInput(group.encode())
        assertTrue(fromJson is DecodedCurveShare.Sequence)
        assertEquals(group, (fromJson as DecodedCurveShare.Sequence).document)

        // QR encoding stays compact
        val qr = CurveQrMatrix.encode(url)
        assertTrue("Expected custom-group QR <= 73 modules, got ${qr.size}", qr.size <= 73)
    }

    @Test fun detectsFutureProtocolVersionOnlyWhenChecksumMatches() {
        fun frame(version: Int, body: ByteArray, corruptCrc: Boolean = false): String {
            val raw = ByteArray(1 + body.size + 2)
            raw[0] = version.toByte()
            body.copyInto(raw, destinationOffset = 1)
            val crc = CurveShareCodec.crc16(raw, 1 + body.size) xor (if (corruptCrc) 0x00FF else 0)
            raw[1 + body.size] = ((crc ushr 8) and 0xFF).toByte()
            raw[2 + body.size] = (crc and 0xFF).toByte()
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        }

        val futureVersion = CurveShareCodec.MAX_SUPPORTED_VERSION + 1
        val futurePayload = frame(version = futureVersion, body = byteArrayOf(0x01, 0x02, 0x03))
        for (input in listOf(
            CurveShareCodec.PAGES_BASE_URL + futurePayload,
            CurveShareCodec.DEEP_LINK_PREFIX + futurePayload,
        )) {
            val error = runCatching { CurveShareCodec.decodeAnyImportInput(input) }.exceptionOrNull()
            assertTrue("Expected UnsupportedCurveShareVersionException for $input, got $error",
                error is UnsupportedCurveShareVersionException)
            val versionError = error as UnsupportedCurveShareVersionException
            assertEquals(futureVersion, versionError.foundVersion)
            assertEquals(CurveShareCodec.MAX_SUPPORTED_VERSION, versionError.maxSupportedVersion)
        }

        val corruptedFuture = frame(version = futureVersion, body = byteArrayOf(0x01, 0x02, 0x03), corruptCrc = true)
        val corruptedError = runCatching { CurveShareCodec.decodeSharePayload(corruptedFuture) }.exceptionOrNull()
        assertTrue(corruptedError is IllegalArgumentException && corruptedError !is UnsupportedCurveShareVersionException)

        val zeroVersion = frame(version = 0, body = byteArrayOf(0x01, 0x02, 0x03))
        val zeroError = runCatching { CurveShareCodec.decodeSharePayload(zeroVersion) }.exceptionOrNull()
        assertTrue(zeroError is IllegalArgumentException && zeroError !is UnsupportedCurveShareVersionException)
    }

    @Test
    fun sharePassphraseWithSummaryAndNoteRoundTripsCleanly() {
        val doc = CustomCurveDocument(
            id = "draft-11111111-2222-3333-4444-555555555555",
            name = "浅烘花香降压",
            temperatureC = 93,
            targetHundredthsGram = 4000,
            stages = listOf(
                CustomCurveDocument.Stage(30, 150),
                CustomCurveDocument.Stage(90, 450),
                CustomCurveDocument.Stage(60, 250),
            ),
            totalWaterLimitMl = 85,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
        )
        val url = CurveShareCodec.encodeShareUrl(doc)
        val message = CurveShareCodec.formatShareMessage(
            headerLine = "【OpenHOYI 配方】${doc.name}",
            summaryLine = "93°C · 40g · 3段压力",
            brewNote = "推荐 18g 粉 · 28s 出杯",
            footerLine = "复制整条消息打开 OpenHOYI 即可导入：",
            shareUrl = url,
        )
        val decoded = CurveShareCodec.decodeAnyImportInput(message)
        assertTrue(decoded is DecodedCurveShare.SingleCurve)
        val single = (decoded as DecodedCurveShare.SingleCurve).document
        assertEquals(doc.name, single.name)
        assertEquals(doc.temperatureC, single.temperatureC)
        assertEquals(doc.stages, single.stages)
    }

    @Test
    fun extractsShareLinksWithoutWhitespaceAndWithChineseWrappersPunctuationOrInvisibleChars() {
        val url = CurveShareCodec.encodeShareUrl(sampleFlow)
        val payload = CurveShareCodec.encodePayload(sampleFlow)
        val deepLink = CurveShareCodec.encodeDeepLink(sampleFlow)

        val wrappedInputs = listOf(
            // No whitespace between Chinese text and URL (common in WeChat / Xiaohongshu)
            "配方链接：$url",
            "分享一条浅烘曲线${url}超好喝",
            "「$url」",
            // Markdown link with no whitespace
            "[浅烘花香]($url)",
            // Trailing ASCII and Chinese punctuation
            "$url。",
            "$url!",
            "$url)",
            // Zero-width space / BOM copied from rich text
            "\uFEFF配方：\u200B$url\u200C。",
            // Query parameter format on GitHub Pages embedded inside Chinese text
            "试试这个：https://boolean93.github.io/openhoyi/curve/?d=$payload，口感干净",
            "带参数：https://boolean93.github.io/openhoyi/curve/index.html?from=wx&c=$payload！",
            // Uppercase scheme/host and #c= / #d= prefixes
            "HTTPS://BOOLEAN93.GITHUB.IO/openhoyi/curve/#c=$payload",
            "点这里导入：$deepLink。",
            // Multiple links where first is broken/non-OpenHOYI and second is valid
            "先看https://example.com/blog 再导入$url",
            // Bare share payload copied without URL prefix
            payload,
            "#$payload",
            "c=$payload",
        )

        for (raw in wrappedInputs) {
            val decoded = CurveShareCodec.decodeAnyImportInput(raw)
            assertTrue("Expected SingleCurve for input: $raw", decoded is DecodedCurveShare.SingleCurve)
            val curve = (decoded as DecodedCurveShare.SingleCurve).document
            assertEquals("Name mismatch for input: $raw", sampleFlow.name, curve.name)
            assertEquals("Stages mismatch for input: $raw", sampleFlow.stages, curve.stages)
        }
    }

    @Test
    fun decodesMarkdownFencedAndProseWrappedJsonWhileRejectingInvalidJson() {
        val json = sampleFlow.encode()
        val fenced = "这是整理好的配方：\n```json\n$json\n```\n可直接粘贴导入。"
        val bareFence = "```\n$json\n```"
        val proseWrapped = "配方数据如下：$json 以上"

        for (raw in listOf(fenced, bareFence, proseWrapped)) {
            val decoded = CurveShareCodec.decodeAnyImportInput(raw)
            assertTrue("Expected SingleCurve for: $raw", decoded is DecodedCurveShare.SingleCurve)
            assertEquals(sampleFlow, (decoded as DecodedCurveShare.SingleCurve).document)
        }

        // Invalid inputs must still fail cleanly
        for (bad in listOf("", "   \n\t ", "\u200B", "随便一段文字", "{bad", "```json\n{\"schema\":99}\n```")) {
            assertTrue("Expected failure for: $bad", runCatching { CurveShareCodec.decodeAnyImportInput(bad) }.isFailure)
        }
    }

    @Test
    fun failureTrackerSuppressesBlankAndRepeatedIdenticalClicks() {
        val tracker = CurveImportFailureTracker()
        // Blank / invisible-only inputs never count as import failures
        assertEquals(false, tracker.shouldTrackFailure("paste_link", ""))
        assertEquals(false, tracker.shouldTrackFailure("paste_link", "   \n\t "))
        assertEquals(false, tracker.shouldTrackFailure("paste_link", "\u200B\uFEFF"))

        // Rapid 7 clicks on the exact same failing input record only once
        assertTrue(tracker.shouldTrackFailure("paste_link", "https://bad.example/recipe"))
        repeat(6) {
            assertEquals(false, tracker.shouldTrackFailure("paste_link", "https://bad.example/recipe"))
            assertEquals(false, tracker.shouldTrackFailure("paste_link", "  https://bad.example/recipe  "))
        }

        // Editing input to a different failing text records again
        tracker.onInputChanged("https://another.bad/recipe")
        assertTrue(tracker.shouldTrackFailure("paste_link", "https://another.bad/recipe"))
        assertEquals(false, tracker.shouldTrackFailure("paste_link", "https://another.bad/recipe"))

        // After success, a subsequent failure is tracked fresh
        tracker.onSuccess()
        assertTrue(tracker.shouldTrackFailure("paste_link", "https://another.bad/recipe"))
    }

    @Test
    fun webLandingPageDecodesRealKotlinV1V2V3PayloadsLosslessly() {
        val repoRoot = java.io.File(System.getProperty("user.dir")).let { dir ->
            if (java.io.File(dir, "site/curve/curve.js").exists()) dir else dir.parentFile
        }
        val curveJs = java.io.File(repoRoot, "site/curve/curve.js")
        assertTrue("site/curve/curve.js must exist at ${curveJs.absolutePath}", curveJs.exists())

        val v1Payload = CurveShareCodec.encodePayload(sampleFlow)
        val v2Seq = CurveSequenceDocument(
            id = CurveSequenceDocument.newId(),
            name = "五段浅烘手冲",
            targetHundredthsGram = 22500,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceDocument.AutoPourConfig(
                pours = 5,
                waterPerPourMl = 45,
                firstPourMl = 35,
                flowTenthsMlPerSecond = 45,
                cycleEverySeconds = 30,
                firstCycleSeconds = 40,
                startTemperatureC = 93,
                laterTemperatureC = 89,
                changeAtPour = 4,
                doseTenthsGram = 150,
            ),
        )
        val v2Payload = CurveShareCodec.encodePayload(v2Seq)

        val advProfile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage("快速润粉", AdvancedCurveProfile.StageAction.FLOW, 30, AdvancedCurveProfile.ExitConditionType.WATER, 200, safetyTimeoutSeconds = 20, safetyWaterMl = 30),
                AdvancedCurveProfile.Stage("停泵闷蒸", AdvancedCurveProfile.StageAction.BLOOM, 0, AdvancedCurveProfile.ExitConditionType.TIME, 18),
                AdvancedCurveProfile.Stage("跟随主萃", AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW, 85, AdvancedCurveProfile.ExitConditionType.WEIGHT, 2200),
                AdvancedCurveProfile.Stage("恒压降压", AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT, 60, AdvancedCurveProfile.ExitConditionType.WEIGHT, 3200),
                AdvancedCurveProfile.Stage("轻柔收尾", AdvancedCurveProfile.StageAction.FLOW, 15, AdvancedCurveProfile.ExitConditionType.WEIGHT, 4000, safetyTimeoutSeconds = 45, safetyWaterMl = 60),
            ),
            compensationHundredthsGram = -120,
        )
        val v3Doc = CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = "五段液重优先花香",
            temperatureC = 94,
            targetHundredthsGram = advProfile.finalTargetWeightHundredthsGram,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = advProfile.legacySummaryStages(),
            totalWaterLimitMl = advProfile.totalSafetyWaterBudgetMl,
            configuration = null,
            category = "浅烘",
            advancedProfile = advProfile,
        )
        val v3Payload = CurveShareCodec.encodePayload(v3Doc, includeUuid = true)
        val v3NoUuidPayload = CurveShareCodec.encodePayload(v3Doc.copy(category = null), includeUuid = false)

        // Smart downgrade verification: pure weight/time/water advanced curve MUST encode as v3 (byte[0] == 0x03)
        val v3RawBytes = java.util.Base64.getUrlDecoder().decode(v3Payload)
        assertEquals(3, v3RawBytes[0].toInt() and 0xFF)

        // v4 advanced curve using pressure/flow triggers + dual OR conditions
        val advV4Profile = AdvancedCurveProfile(
            stages = listOf(
                AdvancedCurveProfile.Stage(
                    name = "建压预浸",
                    action = AdvancedCurveProfile.StageAction.FLOW,
                    targetTenths = 40,
                    exitType = AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                    exitValue = 40,
                    safetyTimeoutSeconds = 18,
                    safetyWaterMl = 45,
                    secondaryExitCondition = AdvancedCurveProfile.ExitCondition(
                        AdvancedCurveProfile.ExitConditionType.WATER,
                        300,
                    ),
                ),
                AdvancedCurveProfile.Stage(
                    name = "停泵闷蒸",
                    action = AdvancedCurveProfile.StageAction.BLOOM,
                    targetTenths = 0,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = 15,
                ),
                AdvancedCurveProfile.Stage(
                    name = "降压主萃",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 85,
                    exitType = AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                    exitValue = 25,
                    secondaryExitCondition = AdvancedCurveProfile.ExitCondition(
                        AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        2400,
                    ),
                ),
                AdvancedCurveProfile.Stage(
                    name = "收尾停机",
                    action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    targetTenths = 60,
                    exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                    exitValue = 3600,
                    secondaryExitCondition = AdvancedCurveProfile.ExitCondition(
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
                        20,
                    ),
                    safetyTimeoutSeconds = 40,
                    safetyWaterMl = 70,
                ),
            ),
            compensationHundredthsGram = -80,
        )
        val v4Doc = CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = "Decent 压流混搭 v4",
            temperatureC = 92,
            targetHundredthsGram = advV4Profile.finalTargetWeightHundredthsGram,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = advV4Profile.legacySummaryStages(),
            totalWaterLimitMl = advV4Profile.totalSafetyWaterBudgetMl,
            configuration = null,
            category = "中烘",
            advancedProfile = advV4Profile,
        )
        val v4Payload = CurveShareCodec.encodePayload(v4Doc, includeUuid = true)
        val v4RawBytes = java.util.Base64.getUrlDecoder().decode(v4Payload)
        assertEquals(4, v4RawBytes[0].toInt() and 0xFF)
        val decodedV4Kotlin = CurveShareCodec.decodePayload(v4Payload)
        assertEquals(v4Doc.name, decodedV4Kotlin.name)
        assertEquals(v4Doc.temperatureC, decodedV4Kotlin.temperatureC)
        assertEquals(v4Doc.category, decodedV4Kotlin.category)
        assertEquals(advV4Profile, decodedV4Kotlin.advancedProfile)

        val script = """
            const assert = require('assert');
            const codec = require(${org.json.JSONObject.quote(curveJs.absolutePath)});
            assert.strictEqual(codec.VERSION_V3, 3);
            assert.strictEqual(codec.VERSION_V4, 4);
            assert.strictEqual(codec.MAX_SUPPORTED_VERSION, 4);

            const d1 = codec.decodePayload(${org.json.JSONObject.quote(v1Payload)});
            assert.strictEqual(d1.kind, 'curve');
            assert.strictEqual(d1.version, 1);
            assert.strictEqual(d1.name, ${org.json.JSONObject.quote(sampleFlow.name)});
            assert.strictEqual(d1.stages.length, 4);

            const d2 = codec.decodePayload(${org.json.JSONObject.quote(v2Payload)});
            assert.strictEqual(d2.kind, 'sequence');
            assert.strictEqual(d2.version, 2);
            assert.strictEqual(d2.name, ${org.json.JSONObject.quote(v2Seq.name)});
            assert.strictEqual(d2.autoPour.pours, 5);

            const d3 = codec.decodePayload(${org.json.JSONObject.quote(v3Payload)});
            assert.strictEqual(d3.kind, 'advanced_curve');
            assert.strictEqual(d3.version, 3);
            assert.strictEqual(d3.schema, 4);
            assert.strictEqual(d3.name, ${org.json.JSONObject.quote(v3Doc.name)});
            assert.strictEqual(d3.category, '浅烘');
            assert.strictEqual(d3.temperatureC, 94);
            assert.strictEqual(d3.compensationHundredthsGram, -120);
            assert.strictEqual(d3.requiresScale, true);
            assert.strictEqual(d3.finalTargetWeightHundredthsGram, 4000);
            assert.strictEqual(d3.stages.length, 5);
            assert.strictEqual(d3.stages[0].action, 'flow');
            assert.strictEqual(d3.stages[0].safetyTimeoutSeconds, 20);
            assert.strictEqual(d3.stages[0].safetyWaterMl, 30);
            assert.strictEqual(d3.stages[1].action, 'bloom');
            assert.strictEqual(d3.stages[1].targetTenths, 0);
            assert.strictEqual(d3.stages[1].exitType, 'time');
            assert.strictEqual(d3.stages[1].exitValue, 18);
            assert.strictEqual(d3.stages[2].action, 'pressure_follow');
            assert.strictEqual(d3.stages[4].exitValue, 4000);
            // P2 bloom heading deduplication check
            assert.strictEqual(codec.formatAdvancedStageHeading(d3.stages[1], 1), '02 · 停泵闷蒸');

            const d3b = codec.decodePayload(${org.json.JSONObject.quote(v3NoUuidPayload)});
            assert.strictEqual(d3b.category, null);
            assert.strictEqual(d3b.stages.length, 5);

            const d4 = codec.decodePayload(${org.json.JSONObject.quote(v4Payload)});
            assert.strictEqual(d4.kind, 'advanced_curve');
            assert.strictEqual(d4.version, 4);
            assert.strictEqual(d4.schema, 4);
            assert.strictEqual(d4.name, ${org.json.JSONObject.quote(v4Doc.name)});
            assert.strictEqual(d4.category, '中烘');
            assert.strictEqual(d4.temperatureC, 92);
            assert.strictEqual(d4.compensationHundredthsGram, -80);
            assert.strictEqual(d4.requiresScale, true);
            assert.strictEqual(d4.finalTargetWeightHundredthsGram, 3600);
            assert.strictEqual(d4.stages.length, 4);
            assert.strictEqual(d4.stages[0].exitType, 'pressure_over');
            assert.strictEqual(d4.stages[0].exitValue, 40);
            assert.deepStrictEqual(d4.stages[0].secondaryExitCondition, { type: 'water', value: 300 });
            assert.strictEqual(d4.stages[1].action, 'bloom');
            assert.strictEqual(codec.formatAdvancedStageHeading(d4.stages[1], 1), '02 · 停泵闷蒸');
            assert.strictEqual(d4.stages[2].exitType, 'flow_over');
            assert.strictEqual(d4.stages[2].exitValue, 25);
            assert.deepStrictEqual(d4.stages[2].secondaryExitCondition, { type: 'weight', value: 2400 });
            assert.strictEqual(d4.stages[3].exitType, 'weight');
            assert.strictEqual(d4.stages[3].exitValue, 3600);
            assert.deepStrictEqual(d4.stages[3].secondaryExitCondition, { type: 'pressure_under', value: 20 });
            assert.ok(codec.formatAdvancedExit(d4.stages[0]).includes('压力 ≥ 4 bar'));
            assert.ok(codec.formatAdvancedExit(d4.stages[0]).includes('或 水量 30 ml'));
            assert.deepStrictEqual(
                codec.formatAdvancedStageSubTokens(d4.stages[0]),
                ['压力 ≥ 4 bar', '或 水量 30 ml', '超时 18s', '限水 45ml']
            );
            console.log('WEB_V1_V2_V3_V4_OK');
        """.trimIndent()

        val nodePath = listOf("/opt/homebrew/bin/node", "/usr/local/bin/node", "/usr/bin/node", "node")
            .firstOrNull { candidate ->
                candidate == "node" || java.io.File(candidate).canExecute()
            } ?: "node"
        val process = runCatching {
            ProcessBuilder(nodePath, "-e", script)
                .redirectErrorStream(true)
                .start()
        }.getOrNull() ?: return
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals("Node verification of site/curve/curve.js failed:\n$output", 0, exitCode)
        assertTrue(output.contains("WEB_V1_V2_V3_V4_OK"))
    }
}
