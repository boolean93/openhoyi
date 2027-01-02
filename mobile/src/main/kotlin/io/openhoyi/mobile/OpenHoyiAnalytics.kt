package io.openhoyi.mobile

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import com.tencent.tdem.TDEM
import com.tencent.tdem.TDEMConfiguration
import com.tencent.tdem.anr.AnrPluginConfig
import com.tencent.tdem.behavior.BehaviorPluginConfig
import com.tencent.tdem.common.log.LogLevel
import com.tencent.tdem.crash.CrashPluginConfig
import com.tencent.tdem.device.DevicePluginConfig
import com.tencent.tdem.http.HttpPluginConfig
import com.tencent.tdem.lag.LagPluginConfig
import com.tencent.tdem.launch.LaunchPluginConfig
import com.tencent.tdem.replay.ReplayConfig
import com.tencent.tdem.struggle.StrugglePluginConfig
import io.openhoyi.protocol.ScaleCapabilities
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Build/runtime gating for Tencent Cloud RUM (TDEM). */
internal data class AnalyticsEnvironment(
    val isDebug: Boolean,
    val isMockMode: Boolean,
    val forceEnableInDebug: Boolean,
    val projectKey: String,
    val serverUrl: String,
    val appVersion: String,
) {
    fun shouldEnable(): Boolean {
        if (projectKey.isBlank() || serverUrl.isBlank()) return false
        if (!isDebug && !isMockMode) return true
        return forceEnableInDebug
    }

    fun buildChannel(): String = when {
        !isDebug && !isMockMode -> "release"
        isMockMode && forceEnableInDebug -> "mock_forced"
        isDebug && !isMockMode && forceEnableInDebug -> "debug_forced"
        else -> "disabled"
    }

    fun tdemEnv(): String = if (!isDebug && !isMockMode) "production" else "development"

    companion object {
        fun fromBuildConfig(): AnalyticsEnvironment = AnalyticsEnvironment(
            isDebug = BuildConfig.DEBUG,
            isMockMode = BuildConfig.MOCK_MODE,
            forceEnableInDebug = BuildConfig.RUM_FORCE_ENABLE_DEBUG,
            projectKey = BuildConfig.RUM_PROJECT_KEY,
            serverUrl = BuildConfig.RUM_SERVER_URL,
            appVersion = BuildConfig.VERSION_NAME,
        )
    }
}

/** Persistent anonymous device identifier (`oh_<hex>`) for DAU/MAU deduplication. */
internal class AnonymousDeviceIdStore(
    private val storage: Storage,
    private val idGenerator: () -> String = { "oh_" + UUID.randomUUID().toString().replace("-", "") },
) {
    interface Storage {
        fun read(): String?
        fun write(value: String): Boolean
    }

    @Volatile
    private var cached: String? = null

    fun getOrCreate(): String {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val existing = runCatching { storage.read() }.getOrNull()?.trim()
            if (isValidDeviceId(existing)) {
                cached = existing
                return existing!!
            }
            val created = idGenerator()
            runCatching { storage.write(created) }
            cached = created
            return created
        }
    }

    companion object {
        const val PREFS_NAME = "openhoyi_analytics"
        const val KEY_DEVICE_ID = "device_id"
        private val VALID_REGEX = Regex("^oh_[a-zA-Z0-9_-]{8,64}$")

        fun isValidDeviceId(value: String?): Boolean =
            value != null && VALID_REGEX.matches(value)
    }
}

/** Common attributes attached to every custom analytics event. */
internal data class AnalyticsCommonContext(
    val deviceId: String,
    val appVersion: String,
    val buildChannel: String,
    val formFactor: String,
    val uiStyle: String,
    val themeMode: String,
) {
    fun toTags(): Map<String, String> = linkedMapOf(
        "device_id" to deviceId,
        "app_version" to appVersion,
        "build_channel" to buildChannel,
        "form_factor" to formFactor,
        "ui_style" to uiStyle,
        "theme_mode" to themeMode,
    )
}

/** Pure domain rules & privacy sanitization for OpenHOYI's 14 core RUM events. */
internal object OpenHoyiAnalyticsPolicy {
    const val PURGE_FLUSH_THRESHOLD_SECONDS = 12.0
    const val WARM_OPEN_MIN_BACKGROUND_MS = 30L * 60L * 1000L

    private val FORBIDDEN_EXACT_KEYS = setOf(
        "api_key",
        "apikey",
        "bean_name",
        "roaster",
        "note_text",
        "raw_text",
        "qr_text",
        "share_link",
        "file_path",
    )

    private val FORBIDDEN_KEY_TOKENS = setOf(
        "apikey",
        "secret",
        "token",
        "password",
        "prompt",
        "message",
        "reply",
        "roaster",
        "flavor",
        "ip",
        "host",
        "port",
        "url",
        "uri",
        "email",
        "phone",
    )

    private val FORBIDDEN_TOKEN_PAIRS = setOf(
        "api" to "key",
        "bean" to "name",
        "note" to "text",
        "raw" to "text",
        "qr" to "text",
        "share" to "link",
        "file" to "path",
    )

    private val CAMEL_BOUNDARY_REGEX = Regex("([a-z0-9])([A-Z])|([A-Z]+)([A-Z][a-z])")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    private val URL_OR_IP_REGEX = Regex(
        pattern = "(https?://|\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b|openhoyi://|sk-[A-Za-z0-9]{8,})",
        option = RegexOption.IGNORE_CASE,
    )

    val CORE_EVENT_NAMES: Set<String> = setOf(
        "app_open",
        "machine_connected",
        "machine_unresponsive",
        "scale_connected",
        "printer_used",
        "preheat_action",
        "brew_started",
        "brew_finished",
        "brew_note_saved",
        "bean_action",
        "recipe_imported",
        "share_exported",
        "ai_used",
        "doucang_sync",
        "backup_action",
    )

    fun resolveFormFactor(smallestScreenWidthDp: Int, isPortrait: Boolean): String = when {
        smallestScreenWidthDp >= TaskLayoutPolicy.TABLET_SMALLEST_WIDTH_DP -> "tablet"
        isPortrait -> "phone_portrait"
        else -> "phone_landscape"
    }

    fun resolveUiStyle(style: AppInterfaceStyle): String = style.key

    fun resolveThemeMode(dark: Boolean): String = if (dark) "dark" else "light"

    /**
     * Pure classifier for `brew_finished.outcome`.
     * Red line #1: any non-aborted extraction shorter than 12s is marked `purge_flush`
     * so short grouphead flushes never pollute valid cup metrics.
     */
    fun classifyBrewOutcome(
        durationSec: Double,
        manualEarlyStop: Boolean = false,
        aborted: Boolean = false,
    ): String = when {
        aborted -> "aborted"
        !durationSec.isFinite() || durationSec < PURGE_FLUSH_THRESHOLD_SECONDS -> "purge_flush"
        manualEarlyStop -> "manual_early_stop"
        else -> "valid_cup"
    }

    fun normalizeDurationSec(durationSec: Double): Double {
        if (!durationSec.isFinite() || durationSec < 0.0) return 0.0
        return (durationSec * 10.0).roundToInt() / 10.0
    }

    fun normalizeFirmwareVersion(raw: String?): String {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "unknown"
        return sanitizeEnumValue(cleaned, fallback = "unknown")
    }

    fun normalizeScaleBrandFamily(protocolId: String?): String {
        val id = protocolId?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            id.startsWith("bookoo") -> "bookoo"
            id.startsWith("felicita") -> "felicita"
            id.startsWith("difluid") -> "difluid"
            id.startsWith("timemore") -> "timemore"
            id.startsWith("acaia") -> "acaia"
            id.startsWith("lumicurve") -> "mavo"
            else -> "other"
        }
    }

    fun normalizeScaleModel(protocolId: String?): String = when (protocolId?.trim()?.lowercase(Locale.US)) {
        "bookoo" -> "bookoo"
        "bookoo-ultra-legacy" -> "bookoo_ultra"
        "felicita-ascii-legacy" -> "felicita_ascii"
        "felicita-ascii-read-only" -> "felicita_read_only"
        "difluid-ee-legacy" -> "difluid_ee"
        "difluid-dd-legacy" -> "difluid_dd"
        "timemore-dot" -> "timemore_dot"
        "timemore-basic-link" -> "timemore_basic_link"
        "timemore-esp" -> "timemore_esp"
        "timemore-legacy-read-only" -> "timemore_legacy_read_only"
        "acaia-a-legacy" -> "acaia_a"
        "acaia-ap-legacy" -> "acaia_ap"
        "lumicurve" -> "mavo_lumicurve"
        else -> "other"
    }

    fun normalizeScaleCapabilityTier(capabilities: ScaleCapabilities?): String {
        if (capabilities == null) return "read_only"
        return when {
            capabilities.supportsTargetWeight -> "stop_by_weight"
            capabilities.weight -> "read_only"
            else -> "stop_by_water"
        }
    }

    fun normalizeStopReason(rawReason: String?): String {
        val raw = rawReason?.trim().orEmpty()
        return when (raw) {
            "TARGET_WEIGHT", "目标液重停机" -> "auto_weight"
            "", "SEQUENCE_COMPLETED", "STAGE_COMPLETE", "机器待机回报", "曲线阶段完成" -> "auto_water"
            "MANUAL", "手动停止" -> "manual_or_lever"
            "SCALE_UNAVAILABLE", "连接中断", "设备服务停止",
            "INTER_POUR_DISCONNECTED", "CONNECTION_UNAVAILABLE", "DEVICE_STATE_CHANGED",
            "NEXT_RUN_UNKNOWN", "SUB_RUN_UNKNOWN", "INTER_POUR_PREHEAT_UNKNOWN",
            "INTER_POUR_TEMP_TIMEOUT", "INTER_POUR_HEATING_OFF", "INTER_POUR_FW114_CAP",
            "NEXT_RUN_NOT_STARTED", "NEXT_RUN_CONDITIONS_NOT_MET", "INTER_POUR_PREHEAT_NOT_SENT",
            -> "disconnect_fallback"
            else -> "other"
        }
    }

    fun normalizePaperOrModel(raw: String?, fallback: String = "unknown"): String {
        val cleaned = raw?.trim()?.lowercase(Locale.US)?.replace(" ", "_")?.replace("-", "_")
            ?.takeIf { it.isNotEmpty() } ?: return fallback
        return sanitizeEnumValue(cleaned, fallback = fallback)
    }

    fun sanitizeEnumValue(raw: String?, fallback: String = "unknown"): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        if (URL_OR_IP_REGEX.containsMatchIn(trimmed)) return fallback
        val singleLine = trimmed.replace('\n', '_').replace('\r', '_').take(48)
        return singleLine.ifEmpty { fallback }
    }

    private fun tokenizeKey(key: String): List<String> {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return emptyList()
        val withCamelSplits = CAMEL_BOUNDARY_REGEX.replace(trimmed) { match ->
            if (match.groupValues[1].isNotEmpty()) "${match.groupValues[1]}_${match.groupValues[2]}"
            else "${match.groupValues[3]}_${match.groupValues[4]}"
        }
        return withCamelSplits.lowercase(Locale.US)
            .split(NON_ALNUM_REGEX)
            .filter { it.isNotEmpty() }
    }

    fun isForbiddenKey(key: String): Boolean {
        val tokens = tokenizeKey(key)
        if (tokens.isEmpty()) return false
        val canonical = tokens.joinToString("_")
        if (canonical in FORBIDDEN_EXACT_KEYS) return true
        if (tokens.any { it in FORBIDDEN_KEY_TOKENS }) return true
        for (i in 0 until tokens.lastIndex) {
            if ((tokens[i] to tokens[i + 1]) in FORBIDDEN_TOKEN_PAIRS) return true
        }
        return false
    }

    fun sanitizeProperties(raw: Map<String, Any>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>(raw.size)
        for ((key, value) in raw) {
            if (key.isBlank() || isForbiddenKey(key)) continue
            when (value) {
                is Boolean -> out[key] = value
                is Int -> out[key] = value
                is Long -> out[key] = value
                is Double -> if (value.isFinite()) out[key] = value
                is Float -> if (value.isFinite()) out[key] = value.toDouble()
                is String -> out[key] = sanitizeEnumValue(value)
            }
        }
        return out
    }
}

/**
 * Tracks the single active brew analytics session so `brew_finished` is only emitted once
 * for a shot that genuinely emitted `brew_started`, and per-shot metadata never leaks into
 * subsequent idle, preheat, or uncommitted flush callbacks.
 */
internal class BrewAnalyticsSessionTracker {
    data class ActiveSession(
        val shotId: String,
        val stepCount: Int,
        val isPassive: Boolean,
        val targetHundredthsGram: Int?,
    )

    data class FinishPayload(
        val shotId: String,
        val durationSec: Double,
        val manualEarlyStop: Boolean,
        val aborted: Boolean,
        val rawStopReason: String?,
        val reachedTargetWeight: Boolean,
        val stepCount: Int,
    )

    private var activeSession: ActiveSession? = null
    private var lastStartedShotId: String? = null
    private var lastFinishedShotId: String? = null

    val currentActiveShotId: String?
        get() = activeSession?.shotId

    fun onBrewStarted(
        shotId: String,
        stepCount: Int,
        isPassive: Boolean,
        targetHundredthsGram: Int?,
    ): Boolean {
        if (shotId.isBlank()) return false
        if (lastStartedShotId == shotId) return false
        lastStartedShotId = shotId
        activeSession = ActiveSession(
            shotId = shotId,
            stepCount = stepCount.coerceAtLeast(1),
            isPassive = isPassive,
            targetHundredthsGram = targetHundredthsGram?.takeIf { it > 0 },
        )
        return true
    }

    fun cancelActive(shotId: String) {
        if (activeSession?.shotId == shotId) {
            activeSession = null
            lastFinishedShotId = shotId
        }
    }

    fun consumeFinish(
        shotId: String,
        durationSec: Double,
        entryReason: String?,
        appFallbackStopReason: String?,
        aborted: Boolean,
        finalWeightHundredthsGram: Int?,
        overrideStepCount: Int? = null,
    ): FinishPayload? {
        if (shotId.isBlank()) return null
        if (lastFinishedShotId == shotId) return null
        val session = activeSession ?: return null
        if (session.shotId != shotId) return null

        // Atomically clear active context before returning so stale fields can never be reused.
        activeSession = null
        lastFinishedShotId = shotId

        val rawStop = entryReason ?: if (!session.isPassive) appFallbackStopReason else null
        val manualEarly = rawStop == io.openhoyi.session.StopReason.MANUAL.name || rawStop == "手动停止"
        val targetG = session.targetHundredthsGram
        val reachedTarget = !aborted && (
            rawStop == io.openhoyi.session.StopReason.TARGET_WEIGHT.name ||
                rawStop == "目标液重停机" ||
                (targetG != null && finalWeightHundredthsGram != null && finalWeightHundredthsGram >= targetG)
            )
        return FinishPayload(
            shotId = shotId,
            durationSec = durationSec,
            manualEarlyStop = manualEarly,
            aborted = aborted,
            rawStopReason = rawStop,
            reachedTargetWeight = reachedTarget,
            stepCount = (overrideStepCount ?: session.stepCount).coerceAtLeast(1),
        )
    }
}

/** Sink abstraction for TDEM SDK / NoOp / JVM unit-test recording. */
internal interface AnalyticsSink {
    fun track(name: String, tags: Map<String, String>, properties: Map<String, Any>)
}

internal object NoOpAnalyticsSink : AnalyticsSink {
    override fun track(name: String, tags: Map<String, String>, properties: Map<String, Any>) = Unit
}

internal class TdemAnalyticsSink(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openhoyi-rum-track").apply { isDaemon = true }
    },
) : AnalyticsSink {
    override fun track(name: String, tags: Map<String, String>, properties: Map<String, Any>) {
        runCatching {
            executor.execute {
                runCatching {
                    TDEM.getInstance()?.track(name, tags, properties)
                }
            }
        }
    }
}

/**
 * Facade for OpenHOYI's 14 core RUM events.
 * Zero side effects: all methods swallow exceptions, enforce privacy allowlists,
 * and become a silent no-op when disabled (e.g., Debug without flag or Mock mode).
 */
internal class OpenHoyiAnalytics(
    private val environment: AnalyticsEnvironment,
    private val deviceIdStore: AnonymousDeviceIdStore,
    private val contextProvider: () -> AnalyticsCommonContext,
    private val sink: AnalyticsSink,
    private val sdkInitializer: (AnalyticsEnvironment, String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val initialized = AtomicBoolean(false)
    private val visibilityLock = Any()
    private var hasForegrounded = false
    private var inForeground = false
    private var lastBackgroundAtMs: Long? = null

    val isEnabled: Boolean
        get() = environment.shouldEnable()

    val deviceId: String
        get() = deviceIdStore.getOrCreate()

    fun initIfEnabled(): Boolean {
        if (!environment.shouldEnable()) return false
        if (!initialized.compareAndSet(false, true)) return true
        return runCatching {
            val id = deviceIdStore.getOrCreate()
            sdkInitializer(environment, id)
            true
        }.getOrElse {
            initialized.set(false)
            false
        }
    }

    internal fun trackEvent(name: String, properties: Map<String, Any>) {
        if (!environment.shouldEnable()) return
        if (name !in OpenHoyiAnalyticsPolicy.CORE_EVENT_NAMES) return
        runCatching {
            val common = contextProvider()
            val tags = common.toTags()
            val safeProps = OpenHoyiAnalyticsPolicy.sanitizeProperties(properties)
            sink.track(name, tags, safeProps)
        }
    }

    // 0. 应用活跃兜底 (1)

    fun trackAppOpen(launchType: String) {
        val normalized = if (launchType == "warm") "warm" else "cold"
        trackEvent(
            name = "app_open",
            properties = mapOf("launch_type" to normalized),
        )
    }

    fun onAppForegrounded(nowMs: Long = clock()) {
        val launchType: String? = synchronized(visibilityLock) {
            if (inForeground) return@synchronized null
            inForeground = true
            if (!hasForegrounded) {
                hasForegrounded = true
                lastBackgroundAtMs = null
                "cold"
            } else {
                val bgAt = lastBackgroundAtMs
                lastBackgroundAtMs = null
                if (bgAt != null && nowMs - bgAt >= OpenHoyiAnalyticsPolicy.WARM_OPEN_MIN_BACKGROUND_MS) {
                    "warm"
                } else {
                    null
                }
            }
        }
        if (launchType != null) {
            trackAppOpen(launchType)
        }
    }

    fun onAppBackgrounded(nowMs: Long = clock()) {
        synchronized(visibilityLock) {
            if (!hasForegrounded || !inForeground) return
            inForeground = false
            lastBackgroundAtMs = nowMs
        }
    }

    // 1. 外设生态与稳定性 (4)

    fun trackMachineConnected(firmwareVersion: String?, isFirstPair: Boolean) {
        trackEvent(
            name = "machine_connected",
            properties = mapOf(
                "firmware_version" to OpenHoyiAnalyticsPolicy.normalizeFirmwareVersion(firmwareVersion),
                "is_first_pair" to isFirstPair,
            ),
        )
    }

    fun trackMachineUnresponsive(
        firmwareVersion: String?,
        action: String,
        machinePhase: String,
    ) {
        trackEvent(
            name = "machine_unresponsive",
            properties = mapOf(
                "firmware_version" to OpenHoyiAnalyticsPolicy.normalizeFirmwareVersion(firmwareVersion),
                "action" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(action),
                "machine_phase" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(machinePhase, fallback = "idle"),
            ),
        )
    }

    fun trackScaleConnected(
        protocolId: String?,
        capabilities: ScaleCapabilities?,
        isAutoReconnect: Boolean,
    ) {
        trackEvent(
            name = "scale_connected",
            properties = mapOf(
                "brand_family" to OpenHoyiAnalyticsPolicy.normalizeScaleBrandFamily(protocolId),
                "model" to OpenHoyiAnalyticsPolicy.normalizeScaleModel(protocolId),
                "capability_tier" to OpenHoyiAnalyticsPolicy.normalizeScaleCapabilityTier(capabilities),
                "is_auto_reconnect" to isAutoReconnect,
            ),
        )
    }

    fun trackPrinterUsed(
        printerType: String,
        paperOrModel: String?,
        success: Boolean,
    ) {
        trackEvent(
            name = "printer_used",
            properties = mapOf(
                "printer_type" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(printerType),
                "paper_or_model" to OpenHoyiAnalyticsPolicy.normalizePaperOrModel(paperOrModel),
                "result" to if (success) "success" else "failure",
            ),
        )
    }

    // 2. 核心冲煮闭环与启停 (4)

    fun trackPreheatAction(
        action: String,
        entry: String,
        targetTempC: Int?,
    ) {
        val props = LinkedHashMap<String, Any>()
        props["action"] = OpenHoyiAnalyticsPolicy.sanitizeEnumValue(action)
        props["entry"] = OpenHoyiAnalyticsPolicy.sanitizeEnumValue(entry, fallback = "home")
        if (targetTempC != null && targetTempC > 0) {
            props["target_temp_c"] = targetTempC
        }
        trackEvent("preheat_action", props)
    }

    fun trackBrewStarted(
        triggerSource: String,
        uiMode: String,
        recipeType: String,
        hasBean: Boolean,
        hasScale: Boolean,
        stopStrategy: String,
    ) {
        trackEvent(
            name = "brew_started",
            properties = mapOf(
                "trigger_source" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(triggerSource),
                "ui_mode" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(uiMode),
                "recipe_type" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(recipeType),
                "has_bean" to hasBean,
                "has_scale" to hasScale,
                "stop_strategy" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(stopStrategy, fallback = "manual"),
            ),
        )
    }

    fun trackBrewFinished(
        durationSec: Double,
        manualEarlyStop: Boolean,
        aborted: Boolean,
        rawStopReason: String?,
        reachedTargetWeight: Boolean,
        stepCount: Int,
    ) {
        val normalizedDuration = OpenHoyiAnalyticsPolicy.normalizeDurationSec(durationSec)
        val outcome = OpenHoyiAnalyticsPolicy.classifyBrewOutcome(
            durationSec = normalizedDuration,
            manualEarlyStop = manualEarlyStop,
            aborted = aborted,
        )
        trackEvent(
            name = "brew_finished",
            properties = mapOf(
                "outcome" to outcome,
                "actual_stop_reason" to OpenHoyiAnalyticsPolicy.normalizeStopReason(rawStopReason),
                "duration_sec" to normalizedDuration,
                "reached_target_weight" to reachedTargetWeight,
                "step_count" to stepCount.coerceAtLeast(1),
            ),
        )
    }

    fun trackBrewNoteSaved(
        entry: String,
        hasRating: Boolean,
        hasNextTip: Boolean,
        hasBean: Boolean,
    ) {
        trackEvent(
            name = "brew_note_saved",
            properties = mapOf(
                "entry" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(entry, fallback = "history"),
                "has_rating" to hasRating,
                "has_next_tip" to hasNextTip,
                "has_bean" to hasBean,
            ),
        )
    }

    // 3. 豆库、AI 与高价值功能渗透 (6)

    fun trackBeanAction(action: String, source: String) {
        trackEvent(
            name = "bean_action",
            properties = mapOf(
                "action" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(action),
                "source" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(source, fallback = "manual"),
            ),
        )
    }

    fun trackRecipeImported(source: String, recipeKind: String, success: Boolean) {
        trackEvent(
            name = "recipe_imported",
            properties = mapOf(
                "source" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(source),
                "recipe_kind" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(recipeKind, fallback = "espresso"),
                "result" to if (success) "success" else "failure",
            ),
        )
    }

    fun trackShareExported(contentType: String, cardTheme: String?, withQrCode: Boolean) {
        trackEvent(
            name = "share_exported",
            properties = mapOf(
                "content_type" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(contentType),
                "card_theme" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(cardTheme, fallback = "none"),
                "with_qr_code" to withQrCode,
            ),
        )
    }

    fun trackAiUsed(scene: String, success: Boolean) {
        trackEvent(
            name = "ai_used",
            properties = mapOf(
                "scene" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(scene, fallback = "free_chat"),
                "result" to if (success) "success" else "failure",
            ),
        )
    }

    fun trackDoucangSync(action: String, success: Boolean) {
        trackEvent(
            name = "doucang_sync",
            properties = mapOf(
                "action" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(action),
                "result" to if (success) "success" else "failure",
            ),
        )
    }

    fun trackBackupAction(action: String, success: Boolean) {
        trackEvent(
            name = "backup_action",
            properties = mapOf(
                "action" to OpenHoyiAnalyticsPolicy.sanitizeEnumValue(action),
                "result" to if (success) "success" else "failure",
            ),
        )
    }

    companion object {
        fun createForApplication(
            app: MobileApplication,
            environment: AnalyticsEnvironment = AnalyticsEnvironment.fromBuildConfig(),
        ): OpenHoyiAnalytics {
            val deviceIdStore = AnonymousDeviceIdStore(object : AnonymousDeviceIdStore.Storage {
                override fun read(): String? = app.getSharedPreferences(
                    AnonymousDeviceIdStore.PREFS_NAME,
                    Context.MODE_PRIVATE,
                ).getString(AnonymousDeviceIdStore.KEY_DEVICE_ID, null)

                override fun write(value: String): Boolean = app.getSharedPreferences(
                    AnonymousDeviceIdStore.PREFS_NAME,
                    Context.MODE_PRIVATE,
                ).edit().putString(AnonymousDeviceIdStore.KEY_DEVICE_ID, value).commit()
            })

            val contextProvider: () -> AnalyticsCommonContext = {
                val cfg = app.resources.configuration
                val isPortrait = cfg.orientation == Configuration.ORIENTATION_PORTRAIT
                val swDp = cfg.smallestScreenWidthDp
                val appearance = runCatching { app.appearancePreferences.current }.getOrDefault(AppAppearance())
                AnalyticsCommonContext(
                    deviceId = deviceIdStore.getOrCreate(),
                    appVersion = environment.appVersion,
                    buildChannel = environment.buildChannel(),
                    formFactor = OpenHoyiAnalyticsPolicy.resolveFormFactor(swDp, isPortrait),
                    uiStyle = OpenHoyiAnalyticsPolicy.resolveUiStyle(appearance.interfaceStyle),
                    themeMode = OpenHoyiAnalyticsPolicy.resolveThemeMode(appearance.dark),
                )
            }

            val sink: AnalyticsSink = if (environment.shouldEnable()) TdemAnalyticsSink() else NoOpAnalyticsSink

            return OpenHoyiAnalytics(
                environment = environment,
                deviceIdStore = deviceIdStore,
                contextProvider = contextProvider,
                sink = sink,
                sdkInitializer = { env, devId ->
                    initTdemSdk(app, env, devId)
                },
                clock = android.os.SystemClock::elapsedRealtime,
            )
        }

        private fun initTdemSdk(app: Application, env: AnalyticsEnvironment, deviceId: String) {
            val config = TDEMConfiguration.Builder(app)
                .id(env.projectKey)
                .url(env.serverUrl)
                .deviceId(deviceId)
                .userId(deviceId)
                .version(env.appVersion)
                .env(env.tdemEnv())
                .logLevel(if (env.isDebug || env.isMockMode) LogLevel.DEBUG else LogLevel.WARN)
                .devicePluginConfig(DevicePluginConfig(enabled = true))
                .crashPluginConfig(CrashPluginConfig(enabled = true))
                .anrPluginConfig(AnrPluginConfig(enabled = true))
                .behaviorPluginConfig(BehaviorPluginConfig(enabled = false))
                .httpPluginConfig(HttpPluginConfig(enabled = false))
                .lagPluginConfig(LagPluginConfig(enabled = false))
                .launchPluginConfig(LaunchPluginConfig(enabled = false))
                .strugglePluginConfig(StrugglePluginConfig(enabled = false))
                .replayPluginConfig(ReplayConfig(enabled = false))
                .build()
            TDEM.init(config)
        }
    }
}
