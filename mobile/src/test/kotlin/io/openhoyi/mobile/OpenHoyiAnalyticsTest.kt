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
        assertEquals("mavo", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("lumicurve"))
        assertEquals("mavo_lumicurve", OpenHoyiAnalyticsPolicy.normalizeScaleModel("lumicurve"))
        assertEquals("other", OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily("unknown-scale"))

        val sink = RecordingSink()
        val analytics = buildAnalytics(env = enabledEnv(), sink = sink)
        analytics.trackScaleConnected(
            protocolId = io.openhoyi.session.LumicurveScaleProtocolAdapter.id,
            capabilities = io.openhoyi.session.LumicurveScaleProtocolAdapter.capabilities,
            isAutoReconnect = true,
        )
        assertEquals(
            mapOf(
                "brand_family" to "mavo",
                "model" to "mavo_lumicurve",
                "capability_tier" to "stop_by_weight",
                "is_auto_reconnect" to true,
            ),
            sink.events.single().properties,
        )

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
    fun appOpenEmitsColdOnceAndWarmOnlyAfterThirtyMinutesInBackground() {
        val sink = RecordingSink()
        val analytics = buildAnalytics(env = enabledEnv(), sink = sink)
        val thirtyMinMs = OpenHoyiAnalyticsPolicy.WARM_OPEN_MIN_BACKGROUND_MS

        // Initial background callback before any foreground must be ignored.
        analytics.onAppBackgrounded(nowMs = 1_000L)
        assertTrue(sink.events.isEmpty())

        // Cold start: first foreground emits cold once; duplicate foreground is idempotent.
        analytics.onAppForegrounded(nowMs = 2_000L)
        analytics.onAppForegrounded(nowMs = 3_000L)
        assertEquals(1, sink.events.size)
        assertEquals("app_open", sink.events[0].name)
        assertEquals(mapOf("launch_type" to "cold"), sink.events[0].properties)

        // Short background (< 30 min) -> no warm event.
        analytics.onAppBackgrounded(nowMs = 10_000L)
        analytics.onAppForegrounded(nowMs = 10_000L + thirtyMinMs - 1L)
        assertEquals(1, sink.events.size)

        // Long background (>= 30 min exact boundary) -> emits warm once.
        analytics.onAppBackgrounded(nowMs = 2_000_000L)
        analytics.onAppForegrounded(nowMs = 2_000_000L + thirtyMinMs)
        assertEquals(2, sink.events.size)
        assertEquals("app_open", sink.events[1].name)
        assertEquals(mapOf("launch_type" to "warm"), sink.events[1].properties)

        // Another short background right after warm -> no duplicate.
        analytics.onAppBackgrounded(nowMs = 4_000_000L)
        analytics.onAppForegrounded(nowMs = 4_060_000L)
        assertEquals(2, sink.events.size)
    }

    @Test
    fun appOpenIsSilentNoOpWhenAnalyticsDisabled() {
        val sink = RecordingSink()
        val analytics = buildAnalytics(env = enabledEnv(isDebug = true, forceEnableInDebug = false), sink = sink)
        analytics.onAppForegrounded(nowMs = 1_000L)
        analytics.onAppBackgrounded(nowMs = 2_000L)
        analytics.onAppForegrounded(nowMs = 2_000L + OpenHoyiAnalyticsPolicy.WARM_OPEN_MIN_BACKGROUND_MS + 1_000L)
        assertTrue(sink.events.isEmpty())
    }

    @Test
    fun allFifteenCoreEventsEmitExpectedSchemaAndCommonTags() {
        val sink = RecordingSink()
        val analytics = buildAnalytics(env = enabledEnv(), sink = sink)

        analytics.trackAppOpen("cold")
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

        assertEquals(15, sink.events.size)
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

        val byName = sink.events.associateBy { it.name }
        assertEquals(
            mapOf("launch_type" to "cold"),
            byName.getValue("app_open").properties,
        )
        assertEquals(
            mapOf("firmware_version" to "1.1.3", "is_first_pair" to true),
            byName.getValue("machine_connected").properties,
        )
        assertEquals(
            mapOf("firmware_version" to "1.1.3", "action" to "shown", "machine_phase" to "idle"),
            byName.getValue("machine_unresponsive").properties,
        )
        assertEquals(
            mapOf(
                "brand_family" to "bookoo",
                "model" to "bookoo",
                "capability_tier" to "stop_by_weight",
                "is_auto_reconnect" to false,
            ),
            byName.getValue("scale_connected").properties,
        )
        assertEquals(
            mapOf("printer_type" to "label", "paper_or_model" to "t50_pro", "result" to "success"),
            byName.getValue("printer_used").properties,
        )
        assertEquals(
            mapOf("action" to "start", "entry" to "home", "target_temp_c" to 93),
            byName.getValue("preheat_action").properties,
        )
        assertEquals(
            mapOf(
                "trigger_source" to "right_lever",
                "ui_mode" to "studio",
                "recipe_type" to "pour_over",
                "has_bean" to true,
                "has_scale" to true,
                "stop_strategy" to "by_weight",
            ),
            byName.getValue("brew_started").properties,
        )
        assertEquals(
            mapOf(
                "outcome" to "valid_cup",
                "actual_stop_reason" to "auto_weight",
                "duration_sec" to 28.4,
                "reached_target_weight" to true,
                "step_count" to 3,
            ),
            byName.getValue("brew_finished").properties,
        )
        assertEquals(
            mapOf(
                "entry" to "finish_dialog",
                "has_rating" to true,
                "has_next_tip" to true,
                "has_bean" to true,
            ),
            byName.getValue("brew_note_saved").properties,
        )
        assertEquals(
            mapOf("action" to "create", "source" to "ai_bag_scan"),
            byName.getValue("bean_action").properties,
        )
        assertEquals(
            mapOf("source" to "qr_scan", "recipe_kind" to "espresso", "result" to "success"),
            byName.getValue("recipe_imported").properties,
        )
        assertEquals(
            mapOf("content_type" to "single_cup", "card_theme" to "obsidian", "with_qr_code" to true),
            byName.getValue("share_exported").properties,
        )
        assertEquals(
            mapOf("scene" to "cup_review", "result" to "success"),
            byName.getValue("ai_used").properties,
        )
        assertEquals(
            mapOf("action" to "incremental_sync", "result" to "success"),
            byName.getValue("doucang_sync").properties,
        )
        assertEquals(
            mapOf("action" to "export", "result" to "success"),
            byName.getValue("backup_action").properties,
        )
    }

    @Test
    fun sanitizerStripsSensitiveKeysAndRedactsUrlsIpsAndApiKeysWithoutFalsePositives() {
        // Safe domain keys containing short substrings like "ip" or "port" must never be dropped.
        assertFalse(OpenHoyiAnalyticsPolicy.isForbiddenKey("recipe_type"))
        assertFalse(OpenHoyiAnalyticsPolicy.isForbiddenKey("has_next_tip"))
        assertFalse(OpenHoyiAnalyticsPolicy.isForbiddenKey("recipe_kind"))
        assertFalse(OpenHoyiAnalyticsPolicy.isForbiddenKey("share_exported"))
        assertFalse(OpenHoyiAnalyticsPolicy.isForbiddenKey("exported"))

        // Real sensitive keys (snake_case, kebab-case, camelCase) must be blocked.
        for (bad in listOf(
            "ip", "client_ip", "clientIp", "lan_ip",
            "port", "local_port", "serverPort",
            "host", "server_host",
            "url", "share_url", "uri",
            "api_key", "apiKey", "deepseek_api_key", "apikey",
            "bean_name", "beanName", "roaster", "flavor_notes",
            "prompt", "message", "reply", "secret", "auth_token", "password",
            "note_text", "raw_text", "qr_text", "share_link", "file_path",
            "email", "phone",
        )) {
            assertTrue("Expected forbidden key: $bad", OpenHoyiAnalyticsPolicy.isForbiddenKey(bad))
        }

        val sanitized = OpenHoyiAnalyticsPolicy.sanitizeProperties(
            mapOf(
                "scene" to "free_chat",
                "recipe_type" to "pour_over",
                "has_next_tip" to true,
                "recipe_kind" to "espresso",
                "api_key" to "sk-1234567890abcdef",
                "bean_name" to "Geisha Panama",
                "roaster" to "Secret Roastery",
                "flavor_notes" to "jasmine peach",
                "lan_ip" to "192.168.1.42",
                "local_port" to 8080,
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
                "recipe_type" to "pour_over",
                "has_next_tip" to true,
                "recipe_kind" to "espresso",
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

    @Test
    fun brewSessionTrackerBlocksGhostZeroSecondFinishesAndStaleFieldInheritance() {
        val sink = RecordingSink()
        val analytics = buildAnalytics(env = enabledEnv(), sink = sink)
        val tracker = BrewAnalyticsSessionTracker()

        fun finishAndTrack(
            shotId: String,
            durationSec: Double,
            entryReason: String?,
            appFallbackStopReason: String?,
            aborted: Boolean,
            finalWeightHundredthsGram: Int?,
        ) {
            val payload = tracker.consumeFinish(
                shotId = shotId,
                durationSec = durationSec,
                entryReason = entryReason,
                appFallbackStopReason = appFallbackStopReason,
                aborted = aborted,
                finalWeightHundredthsGram = finalWeightHundredthsGram,
            ) ?: return
            analytics.trackBrewFinished(
                durationSec = payload.durationSec,
                manualEarlyStop = payload.manualEarlyStop,
                aborted = payload.aborted,
                rawStopReason = payload.rawStopReason,
                reachedTargetWeight = payload.reachedTargetWeight,
                stepCount = payload.stepCount,
            )
        }

        // 1. Uncommitted short passive flush before preheat (no brew_started) -> MUST NOT emit brew_finished
        finishAndTrack(
            shotId = "provisional-before-preheat",
            durationSec = 0.0,
            entryReason = null,
            appFallbackStopReason = null,
            aborted = false,
            finalWeightHundredthsGram = null,
        )
        assertTrue(sink.events.isEmpty())

        // 2. Normal 24s App shot with TARGET_WEIGHT & 2 steps -> emits 1 valid_cup
        assertTrue(tracker.onBrewStarted("shot-cup-1", stepCount = 2, isPassive = false, targetHundredthsGram = 3600))
        // Duplicate start for same shotId is ignored
        assertFalse(tracker.onBrewStarted("shot-cup-1", stepCount = 2, isPassive = false, targetHundredthsGram = 3600))
        finishAndTrack(
            shotId = "shot-cup-1",
            durationSec = 24.0,
            entryReason = "TARGET_WEIGHT",
            appFallbackStopReason = "TARGET_WEIGHT",
            aborted = false,
            finalWeightHundredthsGram = 3620,
        )
        assertEquals(1, sink.events.size)
        assertEquals(
            mapOf(
                "outcome" to "valid_cup",
                "actual_stop_reason" to "auto_weight",
                "duration_sec" to 24.0,
                "reached_target_weight" to true,
                "step_count" to 2,
            ),
            sink.events[0].properties,
        )

        // 3. Duplicate finish callback for the same cup -> MUST NOT emit again
        finishAndTrack(
            shotId = "shot-cup-1",
            durationSec = 24.0,
            entryReason = "TARGET_WEIGHT",
            appFallbackStopReason = "TARGET_WEIGHT",
            aborted = false,
            finalWeightHundredthsGram = 3620,
        )
        assertEquals(1, sink.events.size)

        // 4. Subsequent idle/preheat/uncommitted flush with stale hub stopReason=TARGET_WEIGHT -> MUST NOT emit
        finishAndTrack(
            shotId = "provisional-after-preheat",
            durationSec = 0.0,
            entryReason = null,
            appFallbackStopReason = "TARGET_WEIGHT",
            aborted = false,
            finalWeightHundredthsGram = null,
        )
        // Even if BLE disconnects during an uncommitted flush -> MUST NOT emit 0s aborted ghost
        finishAndTrack(
            shotId = "provisional-disconnect",
            durationSec = 0.0,
            entryReason = null,
            appFallbackStopReason = "TARGET_WEIGHT",
            aborted = true,
            finalWeightHundredthsGram = null,
        )
        assertEquals(1, sink.events.size)

        // 5. Subsequent committed passive shot MUST NOT inherit stale App stopReason=TARGET_WEIGHT or stepCount=2
        assertTrue(tracker.onBrewStarted("shot-passive-2", stepCount = 1, isPassive = true, targetHundredthsGram = null))
        finishAndTrack(
            shotId = "shot-passive-2",
            durationSec = 15.0,
            entryReason = null,
            appFallbackStopReason = "TARGET_WEIGHT",
            aborted = false,
            finalWeightHundredthsGram = 4000,
        )
        assertEquals(2, sink.events.size)
        assertEquals(
            mapOf(
                "outcome" to "valid_cup",
                "actual_stop_reason" to "auto_water",
                "duration_sec" to 15.0,
                "reached_target_weight" to false,
                "step_count" to 1,
            ),
            sink.events[1].properties,
        )

        // 6. Genuine short flushes (4.0s and 6.0s) that DID start still emit purge_flush accurately
        assertTrue(tracker.onBrewStarted("shot-flush-4s", stepCount = 1, isPassive = false, targetHundredthsGram = 0))
        finishAndTrack(
            shotId = "shot-flush-4s",
            durationSec = 4.0,
            entryReason = "MANUAL",
            appFallbackStopReason = "MANUAL",
            aborted = false,
            finalWeightHundredthsGram = null,
        )
        assertTrue(tracker.onBrewStarted("shot-flush-6s", stepCount = 1, isPassive = true, targetHundredthsGram = null))
        finishAndTrack(
            shotId = "shot-flush-6s",
            durationSec = 6.0,
            entryReason = "机器待机回报",
            appFallbackStopReason = "TARGET_WEIGHT",
            aborted = false,
            finalWeightHundredthsGram = null,
        )
        assertEquals(4, sink.events.size)
        assertEquals("purge_flush", sink.events[2].properties["outcome"])
        assertEquals(4.0, sink.events[2].properties["duration_sec"])
        assertEquals("manual_or_lever", sink.events[2].properties["actual_stop_reason"])
        assertEquals(false, sink.events[2].properties["reached_target_weight"])
        assertEquals("purge_flush", sink.events[3].properties["outcome"])
        assertEquals(6.0, sink.events[3].properties["duration_sec"])
        assertEquals("auto_water", sink.events[3].properties["actual_stop_reason"])
        assertEquals(false, sink.events[3].properties["reached_target_weight"])

        // 7. Preflight-only abort clears active session so stray finish never emits
        assertTrue(tracker.onBrewStarted("shot-preflight-fail", stepCount = 3, isPassive = false, targetHundredthsGram = 3600))
        tracker.cancelActive("shot-preflight-fail")
        finishAndTrack(
            shotId = "shot-preflight-fail",
            durationSec = 0.0,
            entryReason = "TARE_UNCONFIRMED",
            appFallbackStopReason = "TARE_UNCONFIRMED",
            aborted = true,
            finalWeightHundredthsGram = null,
        )
        assertEquals(4, sink.events.size)
    }
}
