package io.openhoyi.mobile

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID

internal data class AiProviderModelRef(
    val providerId: String,
    val modelId: String,
)

internal data class AiCustomProviderRecord(
    val id: String,
    val name: String,
    val protocol: AiWireProtocol = AiWireProtocol.OPENAI_COMPATIBLE,
    val baseUrl: String,
    val models: List<String>,
    val images: Boolean = true,
    val contextTokens: Long = 131_072L,
    val allowInsecureLanHttp: Boolean = false,
) {
    fun toProviderConfig(): AiProviderConfig {
        val resolvedName = name.ifBlank { AiEndpointPolicy.normalizedHostKey(baseUrl).ifBlank { id } }
        return AiProviderConfig(
            id = id,
            name = resolvedName,
            nameEn = resolvedName,
            group = if (allowInsecureLanHttp) AiProviderGroup.LOCAL_SELF_HOSTED else AiProviderGroup.GLOBAL_AND_AGGREGATORS,
            protocol = protocol,
            defaultBaseUrl = baseUrl,
            baseUrl = baseUrl,
            allowBaseUrlOverride = true,
            authMode = AiAuthMode.OPTIONAL_BEARER,
            allowInsecureLanHttp = allowInsecureLanHttp,
            supportsWebSearch = false,
            supportsDocumentOcr = false,
            sendStreamOptions = false,
            models = models.map { modelId ->
                AiProviderModel(
                    id = modelId,
                    label = modelId.substringAfterLast('/').ifBlank { modelId },
                    images = images,
                    contextTokens = contextTokens,
                    thinking = AiThinkingControl.NONE,
                )
            },
            custom = true,
        )
    }
}

internal data class AiProviderRegistryState(
    val schema: Int = 1,
    val activeProviderId: String = AiProviderCatalog.DEEPSEEK_ID,
    val selectedModels: Map<String, String> = emptyMap(),
    val enabledPresetModels: Map<String, List<String>> = emptyMap(),
    val presetBaseUrlOverrides: Map<String, String> = emptyMap(),
    val presetAccountIds: Map<String, String> = emptyMap(),
    val presetVisionOverrides: Map<String, Boolean> = emptyMap(),
    val presetContextOverrides: Map<String, Long> = emptyMap(),
    val configuredPresets: Set<String> = emptySet(),
    val thinkingEnabledByProvider: Map<String, Boolean> = emptyMap(),
    val customProviders: List<AiCustomProviderRecord> = emptyList(),
    val autoShotReviewBinding: AiProviderModelRef? = null,
)

internal object AiProviderRegistryCodec {
    const val SCHEMA = 1
    const val MAX_BYTES = 256 * 1024
    const val MAX_CUSTOM_PROVIDERS = 32
    const val MAX_MODELS_PER_PROVIDER = 32

    fun encode(state: AiProviderRegistryState): String = buildJsonObject {
        put("schema", SCHEMA)
        put("activeProviderId", state.activeProviderId)
        put("selectedModels", buildJsonObject {
            state.selectedModels.forEach { (k, v) -> put(k, v) }
        })
        put("enabledPresetModels", buildJsonObject {
            state.enabledPresetModels.forEach { (k, list) ->
                put(k, buildJsonArray { list.forEach { add(it) } })
            }
        })
        put("presetBaseUrlOverrides", buildJsonObject {
            state.presetBaseUrlOverrides.filterKeys { it != AiProviderCatalog.DEEPSEEK_ID }
                .forEach { (k, v) -> put(k, v) }
        })
        put("presetAccountIds", buildJsonObject {
            state.presetAccountIds.forEach { (k, v) -> put(k, v) }
        })
        put("presetVisionOverrides", buildJsonObject {
            state.presetVisionOverrides.forEach { (k, v) -> put(k, v) }
        })
        put("presetContextOverrides", buildJsonObject {
            state.presetContextOverrides.forEach { (k, v) -> put(k, v) }
        })
        put("configuredPresets", buildJsonArray {
            state.configuredPresets.sorted().forEach { add(it) }
        })
        put("thinkingEnabledByProvider", buildJsonObject {
            state.thinkingEnabledByProvider.forEach { (k, v) -> put(k, v) }
        })
        put("customProviders", buildJsonArray {
            state.customProviders.forEach { p ->
                add(buildJsonObject {
                    put("id", p.id)
                    put("name", p.name)
                    put("protocol", p.protocol.name)
                    put("baseUrl", p.baseUrl)
                    put("models", buildJsonArray { p.models.forEach { add(it) } })
                    put("images", p.images)
                    put("contextTokens", p.contextTokens)
                    put("allowInsecureLanHttp", p.allowInsecureLanHttp)
                })
            }
        })
        state.autoShotReviewBinding?.let { ref ->
            put("autoShotReviewBinding", buildJsonObject {
                put("providerId", ref.providerId)
                put("modelId", ref.modelId)
            })
        }
    }.toString()

    fun decode(raw: String): AiProviderRegistryState {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val o = Json.parseToJsonElement(raw).jsonObject
        val schema = o["schema"]?.jsonPrimitive?.intOrNull ?: error("Invalid schema")
        require(schema == SCHEMA)
        fun str(obj: JsonObject, key: String): String? =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun strMap(key: String): Map<String, String> =
            (o[key] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                val value = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (AiProviderCatalog.validProviderId(k) && value != null) k to value else null
            }?.toMap().orEmpty()

        val activeId = str(o, "activeProviderId")?.takeIf(AiProviderCatalog::validProviderId)
            ?: AiProviderCatalog.DEEPSEEK_ID
        val selectedModels = strMap("selectedModels").filterValues(AiProviderCatalog::validModelId)
        val enabledPresetModels = (o["enabledPresetModels"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            if (!AiProviderCatalog.validProviderId(k)) return@mapNotNull null
            val list = (v as? JsonArray)?.mapNotNull { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(AiProviderCatalog::validModelId)
            }?.distinct()?.take(MAX_MODELS_PER_PROVIDER) ?: return@mapNotNull null
            k to list
        }?.toMap().orEmpty()
        val presetBaseUrlOverrides = strMap("presetBaseUrlOverrides")
            .filterKeys { it != AiProviderCatalog.DEEPSEEK_ID }
            .filterValues { it.length <= 512 }
        val presetAccountIds = strMap("presetAccountIds")
            .filterValues { AiProviderCatalog.validAccountId(it) }
        val presetVisionOverrides = (o["presetVisionOverrides"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            val flag = (v as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (AiProviderCatalog.validProviderId(k) && flag != null) k to flag else null
        }?.toMap().orEmpty()
        val presetContextOverrides = (o["presetContextOverrides"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            val value = (v as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            if (AiProviderCatalog.validProviderId(k) && value != null && value in 4_096L..2_097_152L) k to value else null
        }?.toMap().orEmpty()
        val configuredPresets = (o["configuredPresets"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(AiProviderCatalog::validProviderId)
        }?.toSet().orEmpty()
        val thinkingEnabled = (o["thinkingEnabledByProvider"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            val flag = (v as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (AiProviderCatalog.validProviderId(k) && flag != null) k to flag else null
        }?.toMap().orEmpty()
        val customProviders = (o["customProviders"] as? JsonArray).orEmpty()
            .take(MAX_CUSTOM_PROVIDERS)
            .mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = str(obj, "id")?.takeIf { it.startsWith("custom-") && AiProviderCatalog.validProviderId(it) }
                    ?: return@mapNotNull null
                val name = str(obj, "name")?.take(80).orEmpty()
                val protocol = runCatching { AiWireProtocol.valueOf(str(obj, "protocol") ?: "") }
                    .getOrDefault(AiWireProtocol.OPENAI_COMPATIBLE)
                val baseUrl = str(obj, "baseUrl")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 }
                    ?: return@mapNotNull null
                val models = (obj["models"] as? JsonArray)?.mapNotNull { m ->
                    (m as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(AiProviderCatalog::validModelId)
                }?.distinct()?.take(MAX_MODELS_PER_PROVIDER).orEmpty()
                if (models.isEmpty()) return@mapNotNull null
                val images = (obj["images"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: true
                val contextTokens = (obj["contextTokens"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                    ?.coerceIn(4_096L, 2_097_152L) ?: 131_072L
                val allowLan = (obj["allowInsecureLanHttp"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: false
                AiCustomProviderRecord(id, name, protocol, baseUrl, models, images, contextTokens, allowLan)
            }
            .distinctBy { it.id }
        val binding = (o["autoShotReviewBinding"] as? JsonObject)?.let { ref ->
            val pid = str(ref, "providerId")?.takeIf(AiProviderCatalog::validProviderId)
            val mid = str(ref, "modelId")?.takeIf(AiProviderCatalog::validModelId)
            if (pid != null && mid != null) AiProviderModelRef(pid, mid) else null
        }
        return AiProviderRegistryState(
            schema = SCHEMA,
            activeProviderId = activeId,
            selectedModels = selectedModels,
            enabledPresetModels = enabledPresetModels,
            presetBaseUrlOverrides = presetBaseUrlOverrides,
            presetAccountIds = presetAccountIds,
            presetVisionOverrides = presetVisionOverrides,
            presetContextOverrides = presetContextOverrides,
            configuredPresets = configuredPresets,
            thinkingEnabledByProvider = thinkingEnabled,
            customProviders = customProviders,
            autoShotReviewBinding = binding,
        )
    }
}

/**
 * Lightweight metadata registry stored in `noBackupFilesDir/ai_providers_v1.json`.
 * Never stores any API keys or conversation payloads.
 */
internal class AiProviderRegistry internal constructor(
    private val readBytes: () -> ByteArray?,
    private val writeBytes: (ByteArray) -> Boolean,
    private val proxyOverride: (String) -> String? = { null },
) {
    private var cached: AiProviderRegistryState? = null

    fun state(): AiProviderRegistryState = synchronized(lock) {
        cached ?: load().also { cached = it }
    }

    private fun load(): AiProviderRegistryState = runCatching {
        val bytes = readBytes() ?: return@runCatching AiProviderRegistryState()
        AiProviderRegistryCodec.decode(bytes.toString(Charsets.UTF_8))
    }.getOrDefault(AiProviderRegistryState())

    fun update(transform: (AiProviderRegistryState) -> AiProviderRegistryState): Boolean {
        val saved = synchronized(lock) {
            val current = cached ?: load()
            val next = transform(current)
            val encoded = AiProviderRegistryCodec.encode(next).toByteArray(Charsets.UTF_8)
            if (encoded.size > AiProviderRegistryCodec.MAX_BYTES) return@synchronized false
            if (!writeBytes(encoded)) return@synchronized false
            cached = next
            true
        }
        if (saved) notifyObservers()
        return saved
    }

    fun resolveProvider(providerId: String): AiProviderConfig? {
        val st = state()
        val preset = AiProviderCatalog.preset(providerId)
        if (preset != null) {
            if (providerId == AiProviderCatalog.DEEPSEEK_ID) {
                val debugOverride = proxyOverride(providerId)
                return if (debugOverride != null) {
                    preset.copy(baseUrl = debugOverride, allowInsecureLanHttp = true)
                } else preset
            }
            val accountId = st.presetAccountIds[providerId]
            val overrideUrl = st.presetBaseUrlOverrides[providerId]?.takeIf { it.isNotBlank() }
            val debugOverride = proxyOverride(providerId)
            val effectiveUrl = when {
                debugOverride != null -> debugOverride
                overrideUrl != null && preset.allowBaseUrlOverride -> overrideUrl
                providerId == AiProviderCatalog.CLOUDFLARE_ID && !accountId.isNullOrBlank() ->
                    AiProviderCatalog.cloudflareBaseUrl(accountId)
                else -> preset.defaultBaseUrl
            }
            val customVision = st.presetVisionOverrides[providerId]
            val customContext = st.presetContextOverrides[providerId]
            val enabledIds = st.enabledPresetModels[providerId]?.takeIf { it.isNotEmpty() }
            val knownById = preset.models.associateBy { it.id }
            val resolvedModels = if (enabledIds != null) {
                enabledIds.map { id ->
                    val base = knownById[id] ?: AiProviderCatalog.inferModelCapabilities(
                        providerId = providerId,
                        modelId = id,
                        images = customVision ?: preset.defaultModelImages(),
                        contextTokens = customContext ?: preset.defaultModelContextTokens(),
                    )
                    base.copy(
                        images = customVision ?: base.images,
                        contextTokens = customContext ?: base.contextTokens,
                    )
                }
            } else {
                preset.models.map { m ->
                    m.copy(
                        images = customVision ?: m.images,
                        contextTokens = customContext ?: m.contextTokens,
                    )
                }
            }
            return preset.copy(
                baseUrl = effectiveUrl,
                allowInsecureLanHttp = preset.allowInsecureLanHttp || debugOverride != null,
                models = resolvedModels,
                accountId = accountId,
            )
        }
        val custom = st.customProviders.firstOrNull { it.id == providerId } ?: return null
        val config = custom.toProviderConfig()
        val debugOverride = proxyOverride(providerId)
        return if (debugOverride != null) config.copy(baseUrl = debugOverride, allowInsecureLanHttp = true) else config
    }

    fun allProviders(): List<AiProviderConfig> {
        val st = state()
        val presetConfigs = AiProviderCatalog.presets.mapNotNull { resolveProvider(it.id) }
        val customConfigs = st.customProviders.mapNotNull { resolveProvider(it.id) }
        return presetConfigs + customConfigs
    }

    fun configuredProviders(credentials: AiProviderKeyStore): List<AiProviderConfig> {
        val st = state()
        return allProviders().filter { provider ->
            isConfigured(provider, credentials, st)
        }
    }

    fun isConfigured(provider: AiProviderConfig, credentials: AiProviderKeyStore, st: AiProviderRegistryState = state()): Boolean {
        val keyStatus = credentials.status(provider.id)
        if (keyStatus == AiKeyStatus.UNAVAILABLE) return false
        return when {
            provider.custom -> provider.baseUrl.isNotBlank() && provider.models.isNotEmpty()
            provider.id == AiProviderCatalog.OLLAMA_ID ->
                provider.baseUrl.isNotBlank() && provider.models.isNotEmpty() &&
                    (provider.id in st.configuredPresets || keyStatus == AiKeyStatus.SAVED)
            provider.id == AiProviderCatalog.CLOUDFLARE_ID ->
                keyStatus == AiKeyStatus.SAVED && provider.baseUrl.isNotBlank() && provider.models.isNotEmpty()
            else -> keyStatus == AiKeyStatus.SAVED && provider.baseUrl.isNotBlank() && provider.models.isNotEmpty()
        }
    }

    fun activeProvider(credentials: AiProviderKeyStore? = null): AiProviderConfig {
        val st = state()
        val resolved = resolveProvider(st.activeProviderId)
        if (resolved != null) {
            if (credentials == null || isConfigured(resolved, credentials, st)) return resolved
            configuredProviders(credentials).firstOrNull()?.let { return it }
            return resolved
        }
        if (credentials != null) {
            configuredProviders(credentials).firstOrNull()?.let { return it }
        }
        return resolveProvider(AiProviderCatalog.DEEPSEEK_ID) ?: AiProviderCatalog.deepSeekPreset()
    }

    fun selectedModelId(provider: AiProviderConfig): String {
        val stored = state().selectedModels[provider.id]
        if (stored != null && provider.models.any { it.id == stored }) return stored
        return provider.models.firstOrNull()?.id ?: AiModelPolicy.FLASH
    }

    fun selectedModel(provider: AiProviderConfig): AiProviderModel =
        provider.resolveModel(selectedModelId(provider))

    fun setActive(providerId: String, modelId: String? = null): Boolean = update { st ->
        val nextModels = if (modelId != null && AiProviderCatalog.validModelId(modelId)) {
            st.selectedModels + (providerId to modelId)
        } else st.selectedModels
        st.copy(activeProviderId = providerId, selectedModels = nextModels)
    }

    fun setSelectedModel(providerId: String, modelId: String): Boolean {
        if (!AiProviderCatalog.validModelId(modelId)) return false
        return update { st -> st.copy(selectedModels = st.selectedModels + (providerId to modelId)) }
    }

    fun isThinkingEnabled(providerId: String): Boolean =
        state().thinkingEnabledByProvider[providerId] ?: true

    fun setThinkingEnabled(providerId: String, enabled: Boolean): Boolean = update { st ->
        st.copy(thinkingEnabledByProvider = st.thinkingEnabledByProvider + (providerId to enabled))
    }

    fun saveCustomProvider(record: AiCustomProviderRecord): Boolean = update { st ->
        val existing = st.customProviders.filterNot { it.id == record.id }
        if (existing.size >= AiProviderRegistryCodec.MAX_CUSTOM_PROVIDERS) return@update st
        val nextSelected = st.selectedModels[record.id]?.takeIf { it in record.models } ?: record.models.first()
        st.copy(
            customProviders = existing + record,
            selectedModels = st.selectedModels + (record.id to nextSelected),
        )
    }

    fun deleteCustomProvider(providerId: String): Boolean = update { st ->
        val remaining = st.customProviders.filterNot { it.id == providerId }
        val nextActive = if (st.activeProviderId == providerId) AiProviderCatalog.DEEPSEEK_ID else st.activeProviderId
        val nextBinding = st.autoShotReviewBinding?.takeUnless { it.providerId == providerId }
        st.copy(
            activeProviderId = nextActive,
            customProviders = remaining,
            selectedModels = st.selectedModels - providerId,
            thinkingEnabledByProvider = st.thinkingEnabledByProvider - providerId,
            autoShotReviewBinding = nextBinding,
        )
    }

    fun savePresetConfig(
        providerId: String,
        baseUrlOverride: String? = null,
        accountId: String? = null,
        enabledModels: List<String>? = null,
        visionOverride: Boolean? = null,
        contextOverride: Long? = null,
        markConfigured: Boolean = true,
    ): Boolean = update { st ->
        val nextOverrides = if (providerId == AiProviderCatalog.DEEPSEEK_ID || baseUrlOverride.isNullOrBlank()) {
            st.presetBaseUrlOverrides - providerId
        } else {
            st.presetBaseUrlOverrides + (providerId to AiProviderCatalog.normalizeBaseUrl(baseUrlOverride))
        }
        val nextAccounts = if (accountId.isNullOrBlank()) st.presetAccountIds - providerId
        else st.presetAccountIds + (providerId to accountId.trim())
        val cleanedModels = enabledModels?.map { it.trim() }?.filter(AiProviderCatalog::validModelId)?.distinct()
            ?.take(AiProviderRegistryCodec.MAX_MODELS_PER_PROVIDER)
        val nextEnabled = if (cleanedModels.isNullOrEmpty()) st.enabledPresetModels - providerId
        else st.enabledPresetModels + (providerId to cleanedModels)
        val nextVision = if (visionOverride == null) st.presetVisionOverrides - providerId
        else st.presetVisionOverrides + (providerId to visionOverride)
        val nextContext = if (contextOverride == null) st.presetContextOverrides - providerId
        else st.presetContextOverrides + (providerId to contextOverride.coerceIn(4_096L, 2_097_152L))
        val nextConfigured = if (markConfigured) st.configuredPresets + providerId else st.configuredPresets - providerId
        val nextSelected = if (!cleanedModels.isNullOrEmpty() && st.selectedModels[providerId] !in cleanedModels) {
            st.selectedModels + (providerId to cleanedModels.first())
        } else st.selectedModels
        st.copy(
            presetBaseUrlOverrides = nextOverrides,
            presetAccountIds = nextAccounts,
            enabledPresetModels = nextEnabled,
            presetVisionOverrides = nextVision,
            presetContextOverrides = nextContext,
            configuredPresets = nextConfigured,
            selectedModels = nextSelected,
        )
    }

    fun clearPresetConfig(providerId: String): Boolean = update { st ->
        val nextActive = if (st.activeProviderId == providerId) AiProviderCatalog.DEEPSEEK_ID else st.activeProviderId
        val nextBinding = st.autoShotReviewBinding?.takeUnless { it.providerId == providerId }
        st.copy(
            activeProviderId = nextActive,
            presetBaseUrlOverrides = st.presetBaseUrlOverrides - providerId,
            presetAccountIds = st.presetAccountIds - providerId,
            enabledPresetModels = st.enabledPresetModels - providerId,
            presetVisionOverrides = st.presetVisionOverrides - providerId,
            presetContextOverrides = st.presetContextOverrides - providerId,
            configuredPresets = st.configuredPresets - providerId,
            selectedModels = st.selectedModels - providerId,
            autoShotReviewBinding = nextBinding,
        )
    }

    fun autoShotReviewBinding(): AiProviderModelRef =
        state().autoShotReviewBinding ?: AiProviderModelRef(AiProviderCatalog.DEEPSEEK_ID, AiModelPolicy.FLASH)

    fun setAutoShotReviewBinding(binding: AiProviderModelRef?): Boolean = update { st ->
        st.copy(autoShotReviewBinding = binding)
    }

    fun observe(observer: () -> Unit): () -> Unit {
        synchronized(observers) { observers += observer }
        return { synchronized(observers) { observers -= observer } }
    }

    fun invalidateCache() = synchronized(lock) { cached = null }

    private fun notifyObservers() {
        synchronized(observers) { observers.toList() }.forEach { runCatching(it) }
    }

    companion object {
        const val FILE_NAME = "ai_providers_v1.json"
        private val lock = Any()
        private val observers = mutableSetOf<() -> Unit>()
        @Volatile private var shared: AiProviderRegistry? = null

        fun newCustomId(): String = "custom-${UUID.randomUUID().toString().replace("-", "").take(12)}"

        fun get(context: Context): AiProviderRegistry = shared ?: synchronized(lock) {
            shared ?: create(context.applicationContext).also { shared = it }
        }

        internal fun create(context: Context): AiProviderRegistry {
            val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
            return AiProviderRegistry(
                readBytes = {
                    if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) null
                    else file.openRead().use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            require(out.size() + n <= AiProviderRegistryCodec.MAX_BYTES)
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                },
                writeBytes = { bytes ->
                    var stream: java.io.FileOutputStream? = null
                    try {
                        stream = file.startWrite()
                        stream.write(bytes)
                        stream.fd.sync()
                        file.finishWrite(stream)
                        true
                    } catch (_: Exception) {
                        file.failWrite(stream)
                        false
                    }
                },
                proxyOverride = { providerId -> AiDebugProxyOverride.resolveBaseUrl(context, providerId) },
            )
        }
    }
}
