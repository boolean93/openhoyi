package io.openhoyi.mobile

/** Wire protocol family. Phase 1 activates DEEPSEEK_NATIVE and OPENAI_COMPATIBLE; ANTHROPIC_MESSAGES is reserved. */
internal enum class AiWireProtocol {
    DEEPSEEK_NATIVE,
    OPENAI_COMPATIBLE,
    ANTHROPIC_MESSAGES,
}

internal enum class AiProviderGroup {
    RECOMMENDED,
    CHINA_DIRECT,
    GLOBAL_AND_AGGREGATORS,
    LOCAL_SELF_HOSTED,
}

internal enum class AiThinkingControl {
    NONE,
    EFFORT_LOW_HIGH_MAX,
    EFFORT_LOW_MEDIUM_HIGH,
    TOGGLE_ENABLE_THINKING,
    TOGGLE_THINKING_OBJECT,
}

internal enum class AiAuthMode {
    REQUIRED_BEARER,
    OPTIONAL_BEARER,
}

internal data class AiProviderModel(
    val id: String,
    val label: String,
    val images: Boolean = true,
    val contextTokens: Long = 131_072L,
    val maxOutputTokens: Long = 8192L,
    val thinking: AiThinkingControl = AiThinkingControl.NONE,
    val useMaxCompletionTokens: Boolean = false,
    val supportsTemperature: Boolean = true,
) {
    fun toModelSpec(): AiModelSpec = AiModelSpec(
        id = id,
        label = label,
        images = images,
        contextTokens = contextTokens,
        maxOutputTokens = maxOutputTokens,
    )
}

internal data class AiProviderConfig(
    val id: String,
    val name: String,
    val nameEn: String,
    val group: AiProviderGroup,
    val protocol: AiWireProtocol,
    val defaultBaseUrl: String,
    val baseUrl: String = defaultBaseUrl,
    val allowBaseUrlOverride: Boolean = true,
    val authMode: AiAuthMode = AiAuthMode.REQUIRED_BEARER,
    val allowInsecureLanHttp: Boolean = false,
    val supportsWebSearch: Boolean = false,
    val supportsDocumentOcr: Boolean = false,
    val sendStreamOptions: Boolean = false,
    val extraHeaders: Map<String, String> = emptyMap(),
    val models: List<AiProviderModel>,
    val custom: Boolean = false,
    val accountId: String? = null,
) {
    fun displayName(english: Boolean): String = if (english) nameEn else name

    fun resolveModel(modelId: String): AiProviderModel =
        models.firstOrNull { it.id == modelId } ?: AiProviderCatalog.inferModelCapabilities(
            providerId = id,
            modelId = modelId,
            images = defaultModelImages(),
            contextTokens = defaultModelContextTokens(),
        )

    fun defaultModelImages(): Boolean = when {
        id == AiProviderCatalog.OLLAMA_ID -> false
        id == AiProviderCatalog.DEEPSEEK_ID -> true
        else -> true
    }

    fun defaultModelContextTokens(): Long = when (id) {
        AiProviderCatalog.OLLAMA_ID -> 32_768L
        AiProviderCatalog.DEEPSEEK_ID -> 1_048_576L
        else -> 131_072L
    }

    fun chatCompletionsUrl(): String = AiProviderCatalog.normalizeChatCompletionsUrl(baseUrl)
}

/** Built-in catalog of 12 mainstream providers in 4 groups + validation helpers. */
internal object AiProviderCatalog {
    const val DEEPSEEK_ID = "deepseek"
    const val BAILIAN_ID = "bailian"
    const val ARK_ID = "ark"
    const val ZHIPU_ID = "zhipu"
    const val SILICONFLOW_ID = "siliconflow"
    const val MOONSHOT_ID = "moonshot"
    const val MINIMAX_ID = "minimax"
    const val OPENAI_ID = "openai"
    const val GEMINI_ID = "gemini"
    const val OPENROUTER_ID = "openrouter"
    const val CLOUDFLARE_ID = "cloudflare"
    const val OLLAMA_ID = "ollama"

    const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"
    const val OLLAMA_PLACEHOLDER_URL = "http://192.168.1.100:11434/v1"
    const val CLOUDFLARE_URL_TEMPLATE = "https://api.cloudflare.com/client/v4/accounts/%s/ai/v1"

    private val PROVIDER_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    private val MODEL_ID_REGEX = Regex("^[A-Za-z0-9._:/@-]{1,128}$")
    private val ACCOUNT_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")

    fun validProviderId(id: String?): Boolean = id != null && PROVIDER_ID_REGEX.matches(id)
    fun validModelId(id: String?): Boolean = id != null && MODEL_ID_REGEX.matches(id)
    fun validAccountId(id: String?): Boolean = id != null && ACCOUNT_ID_REGEX.matches(id)

    fun cloudflareBaseUrl(accountId: String): String =
        "https://api.cloudflare.com/client/v4/accounts/${accountId.trim()}/ai/v1"

    /**
     * Normalize user-supplied Base URL into a concrete chat/completions URL:
     * trim whitespace, strip trailing slashes; if already ending with /chat/completions, keep as-is;
     * otherwise append /chat/completions without ever silently injecting /v1.
     */
    fun normalizeBaseUrl(raw: String): String = raw.trim().trimEnd('/')

    fun normalizeChatCompletionsUrl(rawBaseUrl: String): String {
        val base = normalizeBaseUrl(rawBaseUrl)
        if (base.isEmpty()) return ""
        return if (base.endsWith("/chat/completions", ignoreCase = true)) base
        else "$base/chat/completions"
    }

    private val OPENAI_REASONING_REGEX = Regex("^(o1|o3|o4|gpt-5)($|[-.])", RegexOption.IGNORE_CASE)

    /**
     * Infers conservative wire capabilities for user-entered models under a built-in preset
     * (or generic custom provider). Unknown models never send provider-specific thinking params
     * by default to avoid HTTP 400 on non-thinking models.
     */
    fun inferModelCapabilities(
        providerId: String,
        modelId: String,
        images: Boolean,
        contextTokens: Long,
    ): AiProviderModel {
        val label = modelId.substringAfterLast('/').ifBlank { modelId }
        val lower = modelId.lowercase()
        return when (providerId) {
            OPENAI_ID -> {
                val reasoning = OPENAI_REASONING_REGEX.containsMatchIn(lower)
                AiProviderModel(
                    id = modelId,
                    label = label,
                    images = images,
                    contextTokens = contextTokens,
                    thinking = if (reasoning) AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH else AiThinkingControl.NONE,
                    useMaxCompletionTokens = reasoning,
                    supportsTemperature = true,
                )
            }
            MOONSHOT_ID -> AiProviderModel(
                id = modelId,
                label = label,
                images = images,
                contextTokens = contextTokens,
                thinking = AiThinkingControl.NONE,
                useMaxCompletionTokens = false,
                supportsTemperature = false,
            )
            GEMINI_ID -> {
                val thinking = if (lower.contains("2.5") || lower.contains("thinking")) {
                    AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH
                } else AiThinkingControl.NONE
                AiProviderModel(
                    id = modelId,
                    label = label,
                    images = images,
                    contextTokens = contextTokens,
                    thinking = thinking,
                )
            }
            else -> AiProviderModel(
                id = modelId,
                label = label,
                images = images,
                contextTokens = contextTokens,
                thinking = AiThinkingControl.NONE,
            )
        }
    }

    fun sanitizeProviderIdForFile(providerId: String): String {
        require(validProviderId(providerId)) { "Invalid providerId" }
        return providerId
    }

    val cloudflareRecommendedModels: List<AiProviderModel> = listOf(
        AiProviderModel("@cf/qwen/qwen3-30b-a3b-fp8", "Qwen3 30B A3B (FP8)", images = false, contextTokens = 32_768L),
        AiProviderModel("@cf/zai-org/glm-4.7-flash", "GLM 4.7 Flash", images = false, contextTokens = 131_072L),
        AiProviderModel("@cf/meta/llama-4-scout-17b-16e-instruct", "Llama 4 Scout 17B", images = true, contextTokens = 131_072L),
        AiProviderModel("@cf/mistralai/mistral-small-3.1-24b-instruct", "Mistral Small 3.1 24B", images = true, contextTokens = 128_000L),
    )

    val presets: List<AiProviderConfig> = listOf(
        // Group 1: Default Recommended (Pinned top)
        AiProviderConfig(
            id = DEEPSEEK_ID,
            name = "DeepSeek（官方）",
            nameEn = "DeepSeek (Official)",
            group = AiProviderGroup.RECOMMENDED,
            protocol = AiWireProtocol.DEEPSEEK_NATIVE,
            defaultBaseUrl = DEEPSEEK_BASE_URL,
            allowBaseUrlOverride = false,
            authMode = AiAuthMode.REQUIRED_BEARER,
            allowInsecureLanHttp = false,
            supportsWebSearch = true,
            supportsDocumentOcr = true,
            sendStreamOptions = false,
            models = listOf(
                AiProviderModel(
                    id = AiModelPolicy.FLASH,
                    label = "DeepSeek Flash",
                    images = true,
                    contextTokens = 1_048_576L,
                    maxOutputTokens = 393_216L,
                    thinking = AiThinkingControl.EFFORT_LOW_HIGH_MAX,
                ),
                AiProviderModel(
                    id = AiModelPolicy.PRO,
                    label = "DeepSeek V4 Pro",
                    images = false,
                    contextTokens = 1_048_576L,
                    maxOutputTokens = 393_216L,
                    thinking = AiThinkingControl.EFFORT_LOW_HIGH_MAX,
                ),
            ),
        ),
        // Group 2: China Direct
        AiProviderConfig(
            id = BAILIAN_ID,
            name = "阿里百炼（通义千问）",
            nameEn = "Alibaba Bailian (Qwen)",
            group = AiProviderGroup.CHINA_DIRECT,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            sendStreamOptions = true,
            models = listOf(
                AiProviderModel("qwen-plus", "Qwen Plus", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_ENABLE_THINKING),
                AiProviderModel("qwen3-max", "Qwen3 Max", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_ENABLE_THINKING),
                AiProviderModel("qwen-vl-max", "Qwen VL Max", images = true, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_ENABLE_THINKING),
                AiProviderModel("qwen3.5-plus", "Qwen3.5 Plus", images = true, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_ENABLE_THINKING),
            ),
        ),
        AiProviderConfig(
            id = ARK_ID,
            name = "火山方舟（豆包）",
            nameEn = "Volcengine Ark (Doubao)",
            group = AiProviderGroup.CHINA_DIRECT,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            sendStreamOptions = true,
            models = listOf(
                AiProviderModel("doubao-seed-1-6-250615", "Doubao Seed 1.6", images = true, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_THINKING_OBJECT),
                AiProviderModel("doubao-seed-1-6-flash-250615", "Doubao Seed 1.6 Flash", images = true, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_THINKING_OBJECT),
            ),
        ),
        AiProviderConfig(
            id = ZHIPU_ID,
            name = "智谱 GLM",
            nameEn = "Zhipu GLM",
            group = AiProviderGroup.CHINA_DIRECT,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://open.bigmodel.cn/api/paas/v4",
            sendStreamOptions = false,
            models = listOf(
                AiProviderModel("glm-4.5", "GLM-4.5", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_THINKING_OBJECT),
                AiProviderModel("glm-4.5-air", "GLM-4.5 Air", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_THINKING_OBJECT),
                AiProviderModel("glm-4.5v", "GLM-4.5V", images = true, contextTokens = 65_536L, thinking = AiThinkingControl.TOGGLE_THINKING_OBJECT),
            ),
        ),
        AiProviderConfig(
            id = SILICONFLOW_ID,
            name = "硅基流动（SiliconFlow）",
            nameEn = "SiliconFlow",
            group = AiProviderGroup.CHINA_DIRECT,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.siliconflow.cn/v1",
            sendStreamOptions = true,
            models = listOf(
                AiProviderModel("deepseek-ai/DeepSeek-V3.1", "DeepSeek-V3.1", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_ENABLE_THINKING),
                AiProviderModel("Qwen/Qwen3-32B", "Qwen3-32B", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.TOGGLE_ENABLE_THINKING),
                AiProviderModel("Qwen/Qwen2.5-VL-72B-Instruct", "Qwen2.5-VL-72B", images = true, contextTokens = 131_072L, thinking = AiThinkingControl.NONE),
            ),
        ),
        AiProviderConfig(
            id = MOONSHOT_ID,
            name = "Kimi / Moonshot",
            nameEn = "Kimi / Moonshot",
            group = AiProviderGroup.CHINA_DIRECT,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.moonshot.cn/v1",
            sendStreamOptions = true,
            models = listOf(
                AiProviderModel("kimi-k2.5", "Kimi K2.5", images = true, contextTokens = 262_144L, thinking = AiThinkingControl.NONE, supportsTemperature = false),
                AiProviderModel("kimi-k2-0905-preview", "Kimi K2", images = false, contextTokens = 262_144L, thinking = AiThinkingControl.NONE, supportsTemperature = false),
            ),
        ),
        AiProviderConfig(
            id = MINIMAX_ID,
            name = "MiniMax",
            nameEn = "MiniMax",
            group = AiProviderGroup.CHINA_DIRECT,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.minimaxi.com/v1",
            sendStreamOptions = false,
            models = listOf(
                AiProviderModel("MiniMax-M2.5", "MiniMax M2.5", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.NONE),
                AiProviderModel("MiniMax-M1", "MiniMax M1", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.NONE),
            ),
        ),
        // Group 3: Global & Free Compute Aggregators
        AiProviderConfig(
            id = OPENAI_ID,
            name = "OpenAI",
            nameEn = "OpenAI",
            group = AiProviderGroup.GLOBAL_AND_AGGREGATORS,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.openai.com/v1",
            sendStreamOptions = true,
            models = listOf(
                AiProviderModel("gpt-4o", "GPT-4o", images = true, contextTokens = 128_000L, thinking = AiThinkingControl.NONE),
                AiProviderModel("gpt-4.1", "GPT-4.1", images = true, contextTokens = 1_047_576L, thinking = AiThinkingControl.NONE),
                AiProviderModel("gpt-5", "GPT-5", images = true, contextTokens = 400_000L, thinking = AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH, useMaxCompletionTokens = true),
                AiProviderModel("o4-mini", "o4-mini", images = true, contextTokens = 200_000L, thinking = AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH, useMaxCompletionTokens = true),
            ),
        ),
        AiProviderConfig(
            id = GEMINI_ID,
            name = "Google Gemini（OpenAI 兼容）",
            nameEn = "Google Gemini (OpenAI Compat)",
            group = AiProviderGroup.GLOBAL_AND_AGGREGATORS,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            sendStreamOptions = true,
            models = listOf(
                AiProviderModel("gemini-2.5-flash", "Gemini 2.5 Flash", images = true, contextTokens = 1_048_576L, thinking = AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH),
                AiProviderModel("gemini-2.5-pro", "Gemini 2.5 Pro", images = true, contextTokens = 1_048_576L, thinking = AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH),
            ),
        ),
        AiProviderConfig(
            id = OPENROUTER_ID,
            name = "OpenRouter",
            nameEn = "OpenRouter",
            group = AiProviderGroup.GLOBAL_AND_AGGREGATORS,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://openrouter.ai/api/v1",
            sendStreamOptions = true,
            extraHeaders = mapOf(
                "X-Title" to "OpenHOYI",
                "HTTP-Referer" to "https://openhoyi.io",
            ),
            models = listOf(
                AiProviderModel("anthropic/claude-sonnet-4", "Claude Sonnet 4", images = true, contextTokens = 200_000L, thinking = AiThinkingControl.NONE),
                AiProviderModel("openai/gpt-4o", "GPT-4o", images = true, contextTokens = 128_000L, thinking = AiThinkingControl.NONE),
                AiProviderModel("google/gemini-2.5-flash", "Gemini 2.5 Flash", images = true, contextTokens = 1_048_576L, thinking = AiThinkingControl.NONE),
                AiProviderModel("deepseek/deepseek-chat-v3-0324", "DeepSeek V3", images = false, contextTokens = 131_072L, thinking = AiThinkingControl.NONE),
            ),
        ),
        AiProviderConfig(
            id = CLOUDFLARE_ID,
            name = "Cloudflare Workers AI",
            nameEn = "Cloudflare Workers AI",
            group = AiProviderGroup.GLOBAL_AND_AGGREGATORS,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "",
            sendStreamOptions = false,
            models = cloudflareRecommendedModels,
        ),
        // Group 4: Local Self-Hosted
        AiProviderConfig(
            id = OLLAMA_ID,
            name = "本地 / 局域网 Ollama",
            nameEn = "Local / LAN Ollama",
            group = AiProviderGroup.LOCAL_SELF_HOSTED,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "",
            authMode = AiAuthMode.OPTIONAL_BEARER,
            allowInsecureLanHttp = true,
            sendStreamOptions = false,
            models = listOf(
                AiProviderModel("qwen3:8b", "qwen3:8b", images = false, contextTokens = 32_768L, thinking = AiThinkingControl.NONE),
                AiProviderModel("qwen2.5:7b", "qwen2.5:7b", images = false, contextTokens = 32_768L, thinking = AiThinkingControl.NONE),
            ),
        ),
    )

    val presetsById: Map<String, AiProviderConfig> = presets.associateBy { it.id }

    fun preset(id: String): AiProviderConfig? = presetsById[id]

    fun deepSeekPreset(): AiProviderConfig = presetsById.getValue(DEEPSEEK_ID)

    fun shortModelLabel(provider: AiProviderConfig, modelId: String): String {
        val known = provider.models.firstOrNull { it.id == modelId }
        if (known != null) {
            return when {
                provider.id == DEEPSEEK_ID && modelId == AiModelPolicy.FLASH -> "Flash"
                provider.id == DEEPSEEK_ID && modelId == AiModelPolicy.PRO -> "V4 Pro"
                else -> known.label
            }
        }
        return modelId.substringAfterLast('/').ifBlank { modelId }
    }

    fun shortProviderLabel(provider: AiProviderConfig, english: Boolean): String = when (provider.id) {
        DEEPSEEK_ID -> "DeepSeek"
        BAILIAN_ID -> if (english) "Bailian" else "百炼"
        ARK_ID -> if (english) "Ark" else "方舟"
        ZHIPU_ID -> if (english) "GLM" else "智谱"
        SILICONFLOW_ID -> if (english) "SiliconFlow" else "硅基流动"
        MOONSHOT_ID -> "Kimi"
        MINIMAX_ID -> "MiniMax"
        OPENAI_ID -> "OpenAI"
        GEMINI_ID -> "Gemini"
        OPENROUTER_ID -> "OpenRouter"
        CLOUDFLARE_ID -> "Cloudflare"
        OLLAMA_ID -> "Ollama"
        else -> provider.displayName(english)
    }
}
