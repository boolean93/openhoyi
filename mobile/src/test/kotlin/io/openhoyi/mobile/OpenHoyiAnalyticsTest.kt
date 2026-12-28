package io.openhoyi.mobile

import io.openhoyi.protocol.ScaleCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenHoyiAnalyticsTest {

    private class MemoryDeviceIdStorage(var value: String? = null) : AnonymousDeviceIdStore.Storage {
        var writes = 0
        override fun read(): String? = value
        override fun write(value: String): Boolean {
            this.value = value
            writes++
            return true
        }
    }

    private data class RecordedEvent(
        val name: String,
        val tags: Map<String, String>,
        val properties: Map<String, Any>,
    )

    private class RecordingSink : AnalyticsSink {
        val events = mutableListOf<RecordedEvent>()
        override fun track(name: String, tags: Map<String, String>, properties: Map<String, Any>) {
            events += RecordedEvent(name, tags, properties)
        }
    }

    private fun enabledEnv(
        isDebug: Boolean = false,
        isMockMode: Boolean = false,
        forceEnableInDebug: Boolean = false,
    ) = AnalyticsEnvironment(
        isDebug = isDebug,
        isMockMode = isMockMode,
        forceEnableInDebug = forceEnableInDebug,
        projectKey = "efcNGgRhLVyv",
        serverUrl = "https://dem.rumt-zh.com",
        appVersion = "0.2.0",
    )

    private fun buildAnalytics(
        env: AnalyticsEnvironment,
        sink: AnalyticsSink = RecordingSink(),
        storage: MemoryDeviceIdStorage = MemoryDeviceIdStorage("oh_testdevice123456"),
        onInit: (AnalyticsEnvironment, String) -> Unit = { _, _ -> },
    ): OpenHoyiAnalytics {
        val store = AnonymousDeviceIdStore(storage)
        return OpenHoyiAnalytics(
            environment = env,
            deviceIdStore = store,
            contextProvider = {
                AnalyticsCommonContext(
                    deviceId = store.getOrCreate(),
                    appVersion = env.appVersion,
                    buildChannel = env.buildChannel(),
                    formFactor = OpenHoyiAnalyticsPolicy.resolveFormFactor(smallestScreenWidthDp = 720, isPortrait = false),
                    uiStyle = OpenHoyiAnalyticsPolicy.resolveUiStyle(AppInterfaceStyle.STUDIO),
                    themeMode = OpenHoyiAnalyticsPolicy.resolveThemeMode(dark = true),
                )
            },
            sink = sink,
            sdkInitializer = onInit,
        )
    }

    @Test
    fun anonymousDeviceIdGeneratedOnceAndReusedAcrossInstances() {
        val storage = MemoryDeviceIdStorage()
        val first = AnonymousDeviceIdStore(storage).getOrCreate()
        assertTrue(AnonymousDeviceIdStore.isValidDeviceId(first))
        assertTrue(first.startsWith("oh_"))
        assertEquals(1, storage.writes)

        val second = AnonymousDeviceIdStore(storage).getOrCreate()
        assertEquals(first, second)
        assertEquals(1, storage.writes)
    }

    @Test
    fun invalidStoredDeviceIdIsRegenerated() {
        val storage = MemoryDeviceIdStorage("corrupted-id")
        val regenerated = AnonymousDeviceIdStore(storage).getOrCreate()
        assertTrue(AnonymousDeviceIdStore.isValidDeviceId(regenerated))
        assertEquals(1, storage.writes)
    }

    @Test
    fun environmentGatingBlocksDebugAndMockByDefaultAndAllowsExplicitForceFlag() {
        val debugDefault = enabledEnv(isDebug = true, isMockMode = false, forceEnableInDebug = false)
        assertFalse(debugDefault.shouldEnable())
        assertEquals("disabled", debugDefault.buildChannel())

        val debugForced = enabledEnv(isDebug = true, isMockMode = false, forceEnableInDebug = true)
        assertTrue(debugForced.shouldEnable())
        assertEquals("debug_forced", debugForced.buildChannel())
        assertEquals("development", debugForced.tdemEnv())

        val release = enabledEnv(isDebug = false, isMockMode = false, forceEnableInDebug = false)
        assertTrue(release.shouldEnable())
        assertEquals("release", release.buildChannel())
        assertEquals("production", release.tdemEnv())

        val mockDefault = enabledEnv(isDebug = true, isMockMode = true, forceEnableInDebug = false)
        assertFalse(mockDefault.shouldEnable())
        assertEquals("disabled", mockDefault.buildChannel())

        val mockOptimizedDefault = enabledEnv(isDebug = false, isMockMode = true, forceEnableInDebug = false)
        assertFalse(mockOptimizedDefault.shouldEnable())
        assertEquals("disabled", mockOptimizedDefault.buildChannel())

        val mockForced = enabledEnv(isDebug = true, isMockMode = true, forceEnableInDebug = true)
        assertTrue(mockForced.shouldEnable())
        assertEquals("mock_forced", mockForced.buildChannel())
        assertEquals("development", mockForced.tdemEnv())

        val mockOptimizedForced = enabledEnv(isDebug = false, isMockMode = true, forceEnableInDebug = true)
        assertTrue(mockOptimizedForced.shouldEnable())
        assertEquals("mock_forced", mockOptimizedForced.buildChannel())
        assertEquals("development", mockOptimizedForced.tdemEnv())
    }

    @Test
    fun mockForcedAllowsInitAndTracksWithMockForcedChannel() {
        val sink = RecordingSink()
        var initCalls = 0
        val analytics = buildAnalytics(
            env = enabledEnv(isDebug = true, isMockMode = true, forceEnableInDebug = true),
            sink = sink,
            onInit = { _, _ -> initCalls++ },
        )
        assertTrue(analytics.initIfEnabled())
        assertEquals(1, initCalls)

        analytics.trackMachineConnected("mock", isFirstPair = true)
        assertEquals(1, sink.events.size)
        assertEquals("mock_forced", sink.events.single().tags["build_channel"])
    }

    @Test
    fun debugDisabledBlocksInitAndAllEvents() {
        val sink = RecordingSink()
        var initCalls = 0
        val analytics = buildAnalytics(
            env = enabledEnv(isDebug = true, forceEnableInDebug = false),
            sink = sink,
            onInit = { _, _ -> initCalls++ },
        )
        assertFalse(analytics.initIfEnabled())
        assertEquals(0, initCalls)
        analytics.trackMachineConnected("1.1.3", isFirstPair = true)
        assertTrue(sink.events.isEmpty())
    }

    @Test
    fun debugForcedAllowsInitOnceAndTracksWithDebugForcedChannel() {
        val sink = RecordingSink()
        var initCalls = 0
        val analytics = buildAnalytics(
            env = enabledEnv(isDebug = true, forceEnableInDebug = true),
            sink = sink,
            onInit = { _, _ -> initCalls++ },
        )
        assertTrue(analytics.initIfEnabled())
        assertTrue(analytics.initIfEnabled())
        assertEquals(1, initCalls)

        analytics.trackMachineConnected("1.1.3", isFirstPair = false)
        assertEquals(1, sink.events.size)
        assertEquals("debug_forced", sink.events.single().tags["build_channel"])
    }

    @Test
    fun purgeFlushBoundaryAtTwelveSeconds() {
        assertEquals("purge_flush", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(0.0))
        assertEquals("purge_flush", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(5.5))
        assertEquals("purge_flush", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(11.9))
        assertEquals("purge_flush", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(11.9, manualEarlyStop = true))
        assertEquals("purge_flush", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(Double.NaN))

        assertEquals("valid_cup", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(12.0))
        assertEquals("valid_cup", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(28.4))
        assertEquals("manual_early_stop", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(12.0, manualEarlyStop = true))
        assertEquals("aborted", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(5.0, aborted = true))
        assertEquals("aborted", OpenHoyiAnalyticsPolicy.classifyBrewOutcome(25.0, aborted = true))
    }

    @Test
    fun formFactorResolutionMatchesTabletPhonePortraitAndLandscape() {
        assertEquals("tablet", OpenHoyiAnalyticsPolicy.resolveFormFactor(600, isPortrait = true))
        assertEquals("tablet", OpenHoyiAnalyticsPolicy.resolveFormFactor(800, isPortrait = false))
        assertEquals("phone_portrait", OpenHoyiAnalyticsPolicy.resolveFormFactor(393, isPortrait = true))
        assertEquals("phone_landscape", OpenHoyiAnalyticsPolicy.resolveFormFactor(393, isPortrait = false))
    }

    @Test
    fun scaleNormalizationCoversSupportedFamiliesAndTiers() {
        assertEquals("bookoo", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("bookoo"))
        assertEquals("bookoo", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("bookoo-ultra-legacy"))
        assertEquals("felicita", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("felicita-ascii-read-only"))
        assertEquals("difluid", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("difluid-ee-legacy"))
        assertEquals("timemore", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("timemore-esp"))
        assertEquals("acaia", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("acaia-ap-legacy"))
        assertEquals("other", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("unknown-scale"))

        assertEquals(
            "stop_by_weight",
            OpenHoyiAnalyticsPolicy.normalizeScaleCapabilityTier(
                ScaleCapabilities(weight = true, tare = true, validatedWeightControl = true),
            ),
        )
        assertEquals(
            "stop_by_weight",
            OpenHoyiAnalyticsPolicy.normalizeScaleCapabilityTier(
                ScaleCapabilities(weight = true, tare = false, softwareTare = true),
            ),
        )
        assertEquals(
            "read_only",
            OpenHoyiAnalyticsPolicy.normalizeScaleCapabilityTier(
                ScaleCapabilities(weight = true, tare = false, softwareTare = false),
            ),
        )
        assertEquals(
            "stop_by_water",
            OpenHoyiAnalyticsPolicy.normalizeScaleCapabilityTier(
                ScaleCapabilities(weight = false),
            ),
        )
    }

    @Test
    fun allFourteenCoreEventsEmitExpectedSchemaAndCommonTags() {
        val sink = RecordingSink()
        val analytics = buildAnalytics(env = enabledEnv(), sink = sink)

        analytics.trackMachineConnected("1.1.3", isFirstPair = true)
        analytics.trackMachineUnresponsive("1.1.3", action = "shown", machinePhase = "idle")
        analytics.trackScaleConnected(
            protocolId = "bookoo",
            capabilities = ScaleCapabilities(weight = true, tare = true, validatedWeightControl = true),
            isAutoReconnect = false,
        )
        analytics.trackPrinterUsed(printerType = "label", paperOrModel = "t50_pro", success = true)
        analytics.trackPreheatAction(action = "start", entry = "home", targetTempC = 93)
        analytics.trackBrewStarted(
            triggerSource = "right_lever",
            uiMode = "studio",
            recipeType = "pour_over",
            hasBean = true,
            hasScale = true,
            stopStrategy = "by_weight",
        )
        analytics.trackBrewFinished(
            durationSec = 28.44,
            manualEarlyStop = false,
            aborted = false,
            rawStopReason = "TARGET_WEIGHT",
            reachedTargetWeight = true,
            stepCount = 3,
        )
        analytics.trackBrewNoteSaved(entry = "finish_dialog", hasRating = true, hasNextTip = true, hasBean = true)
        analytics.trackBeanAction(action = "create", source = "ai_bag_scan")
        analytics.trackRecipeImported(source = "qr_scan", recipeKind = "espresso", success = true)
        analytics.trackShareExported(contentType = "single_cup", cardTheme = "obsidian", withQrCode = true)
        analytics.trackAiUsed(scene = "cup_review", success = true)
        analytics.trackDoucangSync(action = "incremental_sync", success = true)
        analytics.trackBackupAction(action = "export", success = true)

        assertEquals(14, sink.events.size)
        assertEquals(OpenHoyiAnalyticsPolicy.CORE_EVENT_NAMES, sink.events.map { it.name }.toSet())

        val expectedTags = mapOf(
            "device_id" to "oh_testdevice123456",
            "app_version" to "0.2.0",
            "build_channel" to "release",
            "form_factor" to "tablet",
            "ui_style" to "studio",
            "theme_mode" to "dark",
        )
        for (ev in sink.events) {
            assertEquals("Common tags mismatch on ${ev.name}", expectedTags, ev.tags)
        }

        val brewFinished = sink.events.first { it.name == "brew_finished" }
        assertEquals("valid_cup", brewFinished.properties["outcome"])
        assertEquals("auto_weight", brewFinished.properties["actual_stop_reason"])
        assertEquals(28.4, brewFinished.properties["duration_sec"])
        assertEquals(true, brewFinished.properties["reached_target_weight"])
        assertEquals(3, brewFinished.properties["step_count"])
    }

    @Test
    fun sanitizerStripsSensitiveKeysAndRedactsUrlsIpsAndApiKeys() {
        val sanitized = OpenHoyiAnalyticsPolicy.sanitizeProperties(
            mapOf(
                "scene" to "free_chat",
                "api_key" to "sk-1234567890abcdef",
                "bean_name" to "Geisha Panama",
                "roaster" to "Secret Roastery",
                "flavor_notes" to "jasmine peach",
                "lan_ip" to "192.168.1.42",
                "share_link" to "https://share-h5.xbloom.com/abc",
                "prompt" to "tell me how to dial in",
                "model" to "https://evil.example/leak",
                "paper_or_model" to "192.168.1.5:8080",
                "firmware_version" to "sk-abcdef1234567890",
            ),
        )
        assertEquals(
            mapOf(
                "scene" to "free_chat",
                "model" to "unknown",
                "paper_or_model" to "unknown",
                "firmware_version" to "unknown",
            ),
            sanitized,
        )
    }

    @Test
    fun sinkExceptionsAreSwallowedAndNeverCrashCaller() {
        val explodingSink = object : AnalyticsSink {
            override fun track(name: String, tags: Map<String, String>, properties: Map<String, Any>) {
                throw RuntimeException("SDK exploded")
            }
        }
        val analytics = buildAnalytics(env = enabledEnv(), sink = explodingSink)
        analytics.trackAiUsed("free_chat", success = true)
    }
}
