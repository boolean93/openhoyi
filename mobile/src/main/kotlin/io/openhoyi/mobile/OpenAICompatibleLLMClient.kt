package io.openhoyi.mobile

import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.openai.base.AbstractOpenAILLMClient
import ai.koog.prompt.executor.clients.openai.base.OpenAIBaseSettings
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import ai.koog.prompt.executor.clients.openai.base.models.Content
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIBaseLLMResponse
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIBaseLLMStreamResponse
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIChoice
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIFunction
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIMessage
import ai.koog.prompt.executor.clients.openai.base.models.OpenAITool
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIToolCall
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIToolChoice
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIUsage
import ai.koog.prompt.executor.clients.openai.base.models.PromptTokensDetails
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal class OpenAICompatibleClientSettings(
    baseUrl: String = "https://api.openai.com/v1",
    chatCompletionsPath: String = "chat/completions",
) : OpenAIBaseSettings(baseUrl, chatCompletionsPath)

internal data class OpenAICompatibleRequestOptions(
    val useMaxCompletionTokens: Boolean = false,
    val thinkingControl: AiThinkingControl = AiThinkingControl.NONE,
    val thinkingEnabled: Boolean = true,
    val reasoningEffort: AiReasoningEffort = AiReasoningEffort.LOW,
    val sendStreamOptions: Boolean = false,
    val supportsTemperature: Boolean = true,
)

internal class OpenAICompatibleChatResponse(
    override val id: String,
    override val model: String,
    override val created: Long,
    val choices: List<OpenAIChoice>,
    val usage: OpenAIUsage?,
) : OpenAIBaseLLMResponse

internal class OpenAICompatibleStreamResponse(
    override val id: String,
    override val model: String,
    override val created: Long,
) : OpenAIBaseLLMStreamResponse

/**
 * Lightweight OpenAI Chat Completions compatible Koog LLMClient built directly on
 * prompt-executor-openai-client-base:1.3.0 with zero additional Gradle dependencies.
 * Never injects DeepSeek-only fields (safety_check, DeepSeek thinking object unless configured).
 */
internal class OpenAICompatibleLLMClient(
    httpClient: KoogHttpClient,
    private val options: OpenAICompatibleRequestOptions = OpenAICompatibleRequestOptions(),
    settings: OpenAICompatibleClientSettings = OpenAICompatibleClientSettings(),
) : AbstractOpenAILLMClient<OpenAICompatibleChatResponse, OpenAICompatibleStreamResponse>(
    settings = settings,
    httpClient = httpClient,
    logger = KotlinLogging.logger("OpenAICompatibleLLMClient"),
    toolsConverter = OpenAICompatibleToolDescriptorSchemaGenerator(),
) {
    override fun llmProvider(): LLMProvider = LLMProvider.OpenAI

    override fun serializeProviderChatRequest(
        messages: List<OpenAIMessage>,
        model: LLModel,
        tools: List<OpenAITool>?,
        toolChoice: OpenAIToolChoice?,
        params: LLMParams,
        stream: Boolean,
    ): String {
        val body = buildJsonObject {
            put("model", model.id)
            put("messages", buildJsonArray {
                messages.forEach { msg -> add(json.encodeToJsonElement(OpenAIMessage.serializer(), msg)) }
            })
            params.maxTokens?.let { maxTokens ->
                if (options.useMaxCompletionTokens) put("max_completion_tokens", maxTokens)
                else put("max_tokens", maxTokens)
            }
            if (options.supportsTemperature) {
                params.temperature?.let { put("temperature", it) }
            }
            if (!tools.isNullOrEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { tool -> add(json.encodeToJsonElement(OpenAITool.serializer(), tool)) }
                })
                toolChoice?.let { choice ->
                    put("tool_choice", json.encodeToJsonElement(OpenAIToolChoice.serializer(), choice))
                }
            }
            if (stream) {
                put("stream", true)
                if (options.sendStreamOptions) {
                    put("stream_options", buildJsonObject { put("include_usage", true) })
                }
            }
            when (options.thinkingControl) {
                AiThinkingControl.NONE -> Unit
                AiThinkingControl.EFFORT_LOW_HIGH_MAX ->
                    put("reasoning_effort", options.reasoningEffort.apiValue)
                AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH -> {
                    val mapped = when (options.reasoningEffort) {
                        AiReasoningEffort.LOW -> "low"
                        AiReasoningEffort.HIGH -> "medium"
                        AiReasoningEffort.MAX -> "high"
                    }
                    put("reasoning_effort", mapped)
                }
                AiThinkingControl.TOGGLE_ENABLE_THINKING ->
                    put("enable_thinking", options.thinkingEnabled)
                AiThinkingControl.TOGGLE_THINKING_OBJECT ->
                    put("thinking", buildJsonObject {
                        put("type", if (options.thinkingEnabled) "enabled" else "disabled")
                    })
            }
            params.additionalProperties?.forEach { (k, v) ->
                if (k !in setOf("safety_check", "thinking", "enable_thinking", "reasoning_effort")) {
                    put(k, v)
                }
            }
        }
        return body.toString()
    }

    override fun decodeResponse(response: String): OpenAICompatibleChatResponse {
        val root = Json.parseToJsonElement(response).jsonObject
        val id = (root["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val model = (root["model"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val created = (root["created"] as? JsonPrimitive)?.longOrNull ?: 0L
        val choices = (root["choices"] as? JsonArray).orEmpty().mapIndexed { idx, el ->
            val obj = el.jsonObject
            val index = (obj["index"] as? JsonPrimitive)?.intOrNull ?: idx
            val finishReason = (obj["finish_reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val msgObj = obj["message"]?.jsonObject ?: JsonObject(emptyMap())
            val contentText = (msgObj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val reasoningText = (msgObj["reasoning_content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: (msgObj["reasoning"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val refusalText = (msgObj["refusal"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val toolCalls = (msgObj["tool_calls"] as? JsonArray)?.mapNotNull { tcEl ->
                val tc = tcEl as? JsonObject ?: return@mapNotNull null
                val tcId = (tc["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val fn = tc["function"] as? JsonObject ?: return@mapNotNull null
                val fnName = (fn["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val fnArgs = (fn["arguments"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "{}"
                OpenAIToolCall(id = tcId, function = OpenAIFunction(name = fnName, arguments = fnArgs))
            }?.takeIf { it.isNotEmpty() }
            val assistantMsg = OpenAIMessage.Assistant(
                content = contentText?.let { Content.Text(it) },
                reasoningContent = reasoningText,
                refusal = refusalText,
                toolCalls = toolCalls,
            )
            OpenAIChoice(finishReason = finishReason.orEmpty(), index = index, message = assistantMsg)
        }
        val usageObj = root["usage"] as? JsonObject
        val usage = usageObj?.let { u ->
            val promptTokens = (u["prompt_tokens"] as? JsonPrimitive)?.intOrNull
            val completionTokens = (u["completion_tokens"] as? JsonPrimitive)?.intOrNull
            val totalTokens = (u["total_tokens"] as? JsonPrimitive)?.intOrNull
            val cached = ((u["prompt_tokens_details"] as? JsonObject)?.get("cached_tokens") as? JsonPrimitive)?.intOrNull
                ?: (u["prompt_cache_hit_tokens"] as? JsonPrimitive)?.intOrNull
            OpenAIUsage(
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                totalTokens = totalTokens,
                promptTokensDetails = cached?.let { PromptTokensDetails(cachedTokens = it) },
            )
        }
        return OpenAICompatibleChatResponse(id, model, created, choices, usage)
    }

    override fun processProviderChatResponse(response: OpenAICompatibleChatResponse): List<Message.Assistant> {
        val meta = createMetaInfo(response.usage)
        return response.choices.map { choice ->
            choice.message.toMessageResponse(choice.finishReason.ifBlank { null }, meta)
        }
    }

    override fun decodeStreamingResponse(data: String): OpenAICompatibleStreamResponse =
        OpenAICompatibleStreamResponse("", "", 0L)

    override fun processStreamingResponse(data: Flow<OpenAICompatibleStreamResponse>): Flow<StreamFrame> =
        emptyFlow()

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
        throw UnsupportedOperationException("Moderation is not supported by OpenAICompatibleLLMClient")
}
