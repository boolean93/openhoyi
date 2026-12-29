package io.openhoyi.mobile

import io.openhoyi.protocol.CustomCurveStartPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XBloomCurveImportTest {
    private val sampleLightRoastResponse = """
        {
          "info": "Operation Successful",
          "result": "success",
          "recipeVo": {
            "tableId": 39703,
            "theName": "Light Roast",
            "cupType": 1,
            "cupTypeName": "XPOD",
            "dose": 15.0,
            "grandWater": 16.0,
            "grinderSize": 63.0,
            "isSetGrinderSize": 1,
            "rpm": 120,
            "isEnableBypassWater": 2,
            "bypassVolume": 5.0,
            "bypassTemp": 40.0,
            "pourCount": 4,
            "pourList": [
              {"theName": "Bloom", "volume": 50.0, "temperature": 93.0, "flowRate": 3.0, "pausing": 11, "pattern": 3, "isEnableVibrationBefore": 2, "isEnableVibrationAfter": 1},
              {"theName": "Pour1", "volume": 65.0, "temperature": 95.0, "flowRate": 3.5, "pausing": 10, "pattern": 2, "isEnableVibrationBefore": 2, "isEnableVibrationAfter": 2},
              {"theName": "Pour2", "volume": 65.0, "temperature": 94.0, "flowRate": 3.5, "pausing": 8, "pattern": 2, "isEnableVibrationBefore": 2, "isEnableVibrationAfter": 2},
              {"theName": "Pour3", "volume": 60.0, "temperature": 93.0, "flowRate": 3.5, "pausing": 5, "pattern": 3, "isEnableVibrationBefore": 2, "isEnableVibrationAfter": 2}
            ]
          }
        }
    """.trimIndent()

    @Test
    fun builtInXBloomPresetsSatisfyTemperatureRulesAndSlot7StartPolicy() {
        assertEquals(5, CurveSequenceCatalog.XBloomPreset.entries.size)
        CurveSequenceCatalog.XBloomPreset.entries.forEach { preset ->
            val doc = preset.buildDocument(name = preset.name, brewNote = "Reference note for ${preset.name}")
            doc.validate()
            assertTrue(doc.isPreset)
            assertEquals(CurveSequenceDocument.Mode.CUSTOM_GROUP, doc.mode)
            assertEquals(150, doc.effectiveDoseTenthsGram)
            assertNotNull(doc.brewNote)
            assertTrue("${preset.name} min temp < 80", doc.minTemperatureC >= XBloomCurveImporter.MIN_ALLOWED_TEMPERATURE_C)
            assertTrue(
                "${preset.name} temp span > 5",
                doc.maxTemperatureC - doc.minTemperatureC <= XBloomCurveImporter.MAX_TEMPERATURE_SPAN_C,
            )
            val runs = doc.buildRuns()
            assertEquals(4, runs.size)
            runs.forEach { run ->
                assertTrue("${preset.name} step ${run.index} rejected by policy", CustomCurveStartPolicy.permits(run.parameters))
            }
            val roundTripped = CurveSequenceDocument.decode(doc.encode())
            assertEquals(doc, roundTripped)
            assertNotNull(CurveSequencePresentation.ratioText(roundTripped))
        }
    }

    @Test
    fun sequenceMetadataPersistsInJsonAndKeepsLegacyDocumentsCompatible() {
        val doc = CurveSequenceCatalog.XBloomPreset.LIGHT_ROAST.buildDocument(
            name = "xBloom Light Roast",
            brewNote = "xBloom (XPOD) · 15.0g (1:16.0) · Grind #63 / 120 RPM",
        ).copy(id = CurveSequenceDocument.newId())
        val encoded = doc.encode()
        assertTrue(encoded.contains("\"doseTenthsGram\":150"))
        assertTrue(encoded.contains("\"brewNote\""))
        assertEquals(doc, CurveSequenceDocument.decode(encoded))

        val noMeta = doc.copy(doseTenthsGram = null, brewNote = null)
        val noMetaJson = noMeta.encode()
        assertFalse(noMetaJson.contains("\"doseTenthsGram\""))
        assertFalse(noMetaJson.contains("\"brewNote\""))
        assertEquals(noMeta, CurveSequenceDocument.decode(noMetaJson))
    }

    @Test
    fun linkParserExtractsShareAndCollectiveLinksFromRawOrChatMessages() {
        val direct = XBloomLinkParser.parse("https://share-h5.xbloom.com/?id=yt6qpBQfZwsB0100lMbbkQ%3D%3D")
        assertEquals(XBloomLinkTarget.ShareId("yt6qpBQfZwsB0100lMbbkQ==", XBloomRegion.GLOBAL), direct)

        val chat = XBloomLinkParser.parse("试试这个浅烘配方：https://share-h5.xbloom.com/?id=M5x%2FPZSbVGeaA2ho9fXXpg%3D%3D，味道不错！")
        assertEquals(XBloomLinkTarget.ShareId("M5x/PZSbVGeaA2ho9fXXpg==", XBloomRegion.GLOBAL), chat)

        val cnDirect = XBloomLinkParser.parse("https://share-h5.xbloomcoffee.cn/?id=abc123%2B%2F%3D%3D")
        assertEquals(XBloomLinkTarget.ShareId("abc123+/==", XBloomRegion.CHINA), cnDirect)

        val cnChat = XBloomLinkParser.parse("国行配方分享：https://share-h5.xbloomcoffee.cn/?id=cnToken%3D%3D，推荐试冲")
        assertEquals(XBloomLinkTarget.ShareId("cnToken==", XBloomRegion.CHINA), cnChat)

        val collective = XBloomLinkParser.parse("https://collective.xbloom.com/recipe/780826")
        assertEquals(XBloomLinkTarget.CollectiveRecipeId(780826L), collective)

        // Literal '+' inside Base64 RSA ID must not be corrupted into space by URLDecoder
        val rawPlus = XBloomLinkParser.parse("https://share-h5.xbloom.com/?id=abc+def/123==")
        assertEquals(XBloomLinkTarget.ShareId("abc+def/123==", XBloomRegion.GLOBAL), rawPlus)

        // Hash-router style xBloom link, Markdown wrapper, zero-width chars, uppercase ID, quotes
        val hashRouter = XBloomLinkParser.parse("配方：https://share-h5.xbloomcoffee.cn/#/?ID=hash%2BToken%3D%3D！")
        assertEquals(XBloomLinkTarget.ShareId("hash+Token==", XBloomRegion.CHINA), hashRouter)

        val markdownWrapped = XBloomLinkParser.parse("[手冲配方](\u200Bhttps://share-h5.xbloom.com/?id=mdToken%3D%3D)")
        assertEquals(XBloomLinkTarget.ShareId("mdToken==", XBloomRegion.GLOBAL), markdownWrapped)

        val quoted = XBloomLinkParser.parse("'https://share-h5.xbloom.com/?id=quotedToken=='")
        assertEquals(XBloomLinkTarget.ShareId("quotedToken==", XBloomRegion.GLOBAL), quoted)

        val localizedCollective = XBloomLinkParser.parse("https://www.collective.xbloom.com/zh/recipe/780826?from=share")
        assertEquals(XBloomLinkTarget.CollectiveRecipeId(780826L), localizedCollective)

        assertNull(XBloomLinkParser.parse("https://example.com/?id=abc"))
        assertNull(XBloomLinkParser.parse("openhoyi://curve#abc"))
        assertNull(XBloomLinkParser.parse("{\"schema\":1}"))
    }

    @Test
    fun importerRoutesChinaLinksToChinaApiAndReferer() {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val poster = XBloomCurveImporter.HttpPoster { url, headers, _ ->
            requests += url to headers
            when {
                url.contains("collective-api.xbloom.com") -> """
                    {"code":200,"msg":"Operation Successful","data":{"communityRecipeId":999,"shareRecipeLink":"https://share-h5.xbloomcoffee.cn/?id=cnToken%3D%3D"}}
                """.trimIndent()
                else -> sampleLightRoastResponse
            }
        }
        val direct = XBloomCurveImporter.importFromLink("https://share-h5.xbloomcoffee.cn/?id=cnToken%3D%3D", poster)
        assertEquals("xBloom · Light Roast", direct.recipeName)
        assertEquals(XBloomRegion.CHINA.recipeDetailEndpoint, requests[0].first)
        assertEquals(XBloomRegion.CHINA.shareReferer, requests[0].second["Referer"])

        requests.clear()
        val viaCollective = XBloomCurveImporter.importFromLink("https://collective.xbloom.com/recipe/999", poster)
        assertEquals("xBloom · Light Roast", viaCollective.recipeName)
        assertEquals(2, requests.size)
        assertEquals(XBloomRegion.CHINA.recipeDetailEndpoint, requests[1].first)
        assertEquals(XBloomRegion.CHINA.shareReferer, requests[1].second["Referer"])
    }

    @Test
    fun importerMapsLightRoastRecipeWithPersistedMetadataAndExecutableRuns() {
        val imported = XBloomCurveImporter.mapRecipeDetailJson(sampleLightRoastResponse)
        val share = imported.share as DecodedCurveShare.Sequence
        val doc = share.document
        assertEquals("xBloom · Light Roast", doc.name)
        assertEquals(150, doc.doseTenthsGram)
        assertEquals(240, doc.totalPlannedWaterMl)
        assertEquals(93, doc.minTemperatureC)
        assertEquals(95, doc.maxTemperatureC)
        assertEquals(63, imported.grinderSize)
        assertEquals(120, imported.grinderRpm)
        assertEquals(0, imported.clampedPauseCount)
        assertTrue(imported.hasPatternOrAgitation)
        assertNull(imported.bypassVolumeMl)
        assertTrue(doc.brewNote.orEmpty().contains("15.0g (1:16.0)"))
        assertTrue(doc.brewNote.orEmpty().contains("Grind #63 / 120 RPM"))

        val runs = doc.buildRuns()
        assertEquals(listOf(93, 95, 94, 93), runs.map { it.desiredTemperatureC })
        assertEquals(listOf(50, 65, 65, 60), runs.map { it.plannedWaterMl })
        assertEquals(listOf(30, 35, 35, 35), runs.map { it.parameters.target1 })
        assertEquals(listOf(11, 10, 8, 0), runs.map { it.minRestAfterSeconds })
        assertEquals(listOf(null, 95, 94, 93), runs.map { it.stepBoilerTemperatureTo })
        runs.forEach { assertTrue(CustomCurveStartPolicy.permits(it.parameters)) }
    }

    @Test
    fun importerResolvesCollectiveLinkThroughTwoStepFetch() {
        val calls = mutableListOf<String>()
        val poster = XBloomCurveImporter.HttpPoster { url, _, _ ->
            calls += url
            when {
                url.contains("collective-api.xbloom.com") -> """
                    {"code":200,"msg":"Operation Successful","data":{"communityRecipeId":780826,"shareRecipeLink":"https://share-h5.xbloom.com/?id=yt6qpBQfZwsB0100lMbbkQ%3D%3D"}}
                """.trimIndent()
                url.contains("client-api.xbloom.com/RecipeDetail.html") -> sampleLightRoastResponse
                else -> error("Unexpected URL: $url")
            }
        }
        val imported = XBloomCurveImporter.importFromLink("https://collective.xbloom.com/recipe/780826", poster)
        assertEquals(2, calls.size)
        assertEquals("xBloom · Light Roast", imported.recipeName)
    }

    @Test
    fun importerRejectsLowTemperatureWideSpanAndTeaRecipes() {
        val lowTempJson = sampleLightRoastResponse.replace("\"temperature\": 93.0", "\"temperature\": 79.0")
        val lowErr = runCatching { XBloomCurveImporter.mapRecipeDetailJson(lowTempJson) }.exceptionOrNull()
        assertTrue(lowErr is XBloomImportError.TemperatureTooLow)
        assertEquals(79, (lowErr as XBloomImportError.TemperatureTooLow).minTempC)

        val rtJson = sampleLightRoastResponse.replace("\"temperature\": 93.0", "\"temperature\": 39.0")
        assertTrue(runCatching { XBloomCurveImporter.mapRecipeDetailJson(rtJson) }.exceptionOrNull() is XBloomImportError.TemperatureTooLow)

        // 88..94 = 6°C span -> must reject!
        val wideSpanJson = """
            {
              "result": "success",
              "recipeVo": {
                "tableId": 1001,
                "theName": "Wide Temp Drop",
                "cupType": 2,
                "dose": 15.0,
                "pourCount": 2,
                "pourList": [
                  {"theName": "Bloom", "volume": 50.0, "temperature": 94.0, "flowRate": 3.0, "pausing": 15, "pattern": 2},
                  {"theName": "Pour1", "volume": 150.0, "temperature": 88.0, "flowRate": 3.5, "pausing": 5, "pattern": 2}
                ]
              }
            }
        """.trimIndent()
        val spanErr = runCatching { XBloomCurveImporter.mapRecipeDetailJson(wideSpanJson) }.exceptionOrNull()
        assertTrue(spanErr is XBloomImportError.TemperatureSpanTooWide)
        assertEquals(88, (spanErr as XBloomImportError.TemperatureSpanTooWide).minTempC)
        assertEquals(94, spanErr.maxTempC)

        // Exact 5°C span (88..93) must succeed!
        val exactFiveJson = wideSpanJson.replace("\"temperature\": 94.0", "\"temperature\": 93.0")
        val exactImported = XBloomCurveImporter.mapRecipeDetailJson(exactFiveJson)
        val exactDoc = (exactImported.share as DecodedCurveShare.Sequence).document
        assertEquals(88, exactDoc.minTemperatureC)
        assertEquals(93, exactDoc.maxTemperatureC)

        val teaJson = sampleLightRoastResponse.replace("\"cupType\": 1", "\"cupType\": 4")
        assertTrue(runCatching { XBloomCurveImporter.mapRecipeDetailJson(teaJson) }.exceptionOrNull() is XBloomImportError.TeaRecipeUnsupported)
    }

    @Test
    fun importerClampsShortPausePreservesBypassReminderAndSupportsSinglePour() {
        val bypassAndShortPauseJson = """
            {
              "result": "success",
              "recipeVo": {
                "tableId": 2002,
                "theName": "Bypass Test",
                "cupType": 2,
                "cupTypeName": "OMNI",
                "dose": 16.0,
                "isEnableBypassWater": 1,
                "bypassVolume": 35.0,
                "bypassTemp": 85.0,
                "pourCount": 2,
                "pourList": [
                  {"theName": "Bloom", "volume": 50.0, "temperature": 92.0, "flowRate": 3.0, "pausing": 1, "pattern": 2},
                  {"theName": "Pour1", "volume": 150.0, "temperature": 90.0, "flowRate": 3.5, "pausing": 0, "pattern": 1}
                ]
              }
            }
        """.trimIndent()
        val imported = XBloomCurveImporter.mapRecipeDetailJson(bypassAndShortPauseJson)
        val seq = (imported.share as DecodedCurveShare.Sequence).document
        assertEquals(200, seq.totalPlannedWaterMl)
        assertEquals(35, imported.bypassVolumeMl)
        assertEquals(85, imported.bypassTempC)
        assertEquals(1, imported.clampedPauseCount)
        assertEquals(CurveSequenceDocument.MIN_SETTLE_SECONDS, seq.buildRuns()[0].minRestAfterSeconds)
        assertTrue(seq.brewNote.orEmpty().contains("Bypass +35mL@85°C"))

        val singlePourJson = """
            {
              "result": "success",
              "recipeVo": {
                "tableId": 3003,
                "theName": "Single Pour",
                "cupType": 2,
                "dose": 15.0,
                "pourCount": 1,
                "pourList": [
                  {"theName": "Main", "volume": 200.0, "temperature": 92.0, "flowRate": 3.2, "pausing": 0, "pattern": 2}
                ]
              }
            }
        """.trimIndent()
        val single = XBloomCurveImporter.mapRecipeDetailJson(singlePourJson)
        val curve = (single.share as DecodedCurveShare.SingleCurve).document
        assertEquals(92, curve.temperatureC)
        assertEquals(200, curve.totalWaterLimitMl)
        assertNotNull(CustomCurveAdapter.profile(curve, scaleConnected = false, slot = 7))
    }
}
