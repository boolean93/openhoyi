package io.openhoyi.mobile

import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.serialization.json.*

/** Ephemeral, untrusted plain text. Never log or persist these events. */
internal sealed class AiStreamDelta {
    class Reasoning(val text: String) : AiStreamDelta()
    class Content(val text: String) : AiStreamDelta()
    final override fun toString() = "AiStreamDelta"
}

/** Bounded SSE framing and OpenAI-compatible delta aggregation. Koog still owns the tool loop. */
internal object AiSseCompletion {
    fun request(raw: String): String = JsonObject(Json.parseToJsonElement(raw).jsonObject +
        ("stream" to JsonPrimitive(true))).toString()

    fun read(
        input: InputStream,
        maxBytes: Int,
        check: () -> Unit,
        emit: (AiStreamDelta) -> Unit,
        diagnostics: AiDiagnostics? = null,
        onUsage: (AiReportedUsage) -> Unit = {},
        protocol: AiWireProtocol = AiWireProtocol.DEEPSEEK_NATIVE,
    ): String {
        val compat = protocol == AiWireProtocol.OPENAI_COMPATIBLE
        val line = ByteArrayOutputStream()
        val data = StringBuilder()
        var bytes = 0L
        fun limited(kind: AiFailureKind = AiFailureKind.RESPONSE_SIZE_LIMIT): Nothing =
            throw AiFailure(AiProblem.RESPONSE_LIMIT, diagnostics?.failure(kind)?.copy(stage = AiStage.RESPONSE_BODY))
        var payloadBytes = 0L
        fun account(text: String) {
            payloadBytes += text.toByteArray(Charsets.UTF_8).size.toLong()
            if (payloadBytes > maxBytes) limited()
        }
        var done = false
        var terminal: JsonElement? = null
        var metadata = emptyMap<String, JsonElement>()
        var usage: JsonElement? = null
        val message = mutableMapOf<String, JsonElement>("role" to JsonPrimitive("assistant"), "content" to JsonNull)
        val texts = mutableMapOf<String, StringBuilder>()
        val tools = sortedMapOf<Int, MutableMap<String, JsonElement>>()
        fun fail(): Nothing = throw AiFailure(AiProblem.PROTOCOL, diagnostics?.failure(AiFailureKind.PROTOCOL_FORMAT)?.copy(stage = AiStage.PROTOCOL))
        fun append(target: MutableMap<String, JsonElement>, key: String, value: JsonElement) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail()
            account(text)
            val previous = target[key]?.jsonPrimitive?.content.orEmpty()
            target[key] = JsonPrimitive(previous + text)
        }
        fun normalizeFinishReason(rawReason: JsonElement): JsonElement {
            val text = (rawReason as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return rawReason
            if (text == "content_filter" || (compat && text == "sensitive")) {
                throw AiFailure(AiProblem.REFUSED, diagnostics?.failure(AiFailureKind.RESPONSE_POLICY))
            }
            if (!compat) return rawReason
            return when (text) {
                "function_call" -> JsonPrimitive("tool_calls")
                "end_turn" -> JsonPrimitive("stop")
                "max_tokens" -> JsonPrimitive("length")
                else -> rawReason
            }
        }
        fun event() {
            if (data.isEmpty()) return
            val raw = data.toString().removeSuffix("\n")
            data.setLength(0)
            if (raw == "[DONE]") { if (terminal == null) fail(); done = true; return }
            if (done) fail()
            val root = try { Json.parseToJsonElement(raw).jsonObject } catch (_: Exception) { fail() }
            val nextMetadata = root.filterKeys { it in setOf("id", "created", "model", "system_fingerprint") }
            if (!compat) {
                nextMetadata.forEach { (key, value) -> if (metadata[key] != null && metadata[key] != value) fail() }
                metadata = metadata + nextMetadata
            } else {
                // OpenAI-compatible proxies may drift model aliases, timestamps, or omit id on usage chunks.
                val merged = metadata.toMutableMap()
                nextMetadata.forEach { (key, value) ->
                    if (value != JsonNull && (value as? JsonPrimitive)?.contentOrNull?.isNotEmpty() != false) {
                        if (key !in merged || key == "model") merged[key] = value
                    }
                }
                metadata = merged
            }
            root["usage"]?.takeIf { it != JsonNull }?.let {
                usage = it
                // In compat mode, intermediate chunks may carry partial usage; defer onUsage until stream end so final usage wins.
                if (!compat) {
                    AiUsagePolicy.reported(JsonObject(metadata + ("usage" to it)).toString(), strictTotal = true)?.let(onUsage)
                }
            }
            if (root["error"] != null && root["error"] != JsonNull) fail()
            val choicesElement = root["choices"]
            if (compat && (choicesElement == null || choicesElement == JsonNull)) {
                if (root["usage"] != null && root["usage"] != JsonNull) return
                fail()
            }
            val choices = choicesElement as? JsonArray ?: fail()
            if (choices.isEmpty()) return
            if (choices.size != 1) fail()
            val choice = choices.single() as? JsonObject ?: fail()
            val choiceIndex = (choice["index"] as? JsonPrimitive)?.intOrNull
            if (choiceIndex != null && choiceIndex != 0) fail()
            if (!compat && choiceIndex == null) fail()
            val delta = choice["delta"] as? JsonObject ?: fail()
            // Refusal must win before emitting content, even if the stream later loses [DONE].
            val refusal = delta["refusal"]
            val rawFinish = choice["finish_reason"]?.takeIf { it != JsonNull }
            val finishReason = rawFinish?.let(::normalizeFinishReason)
            if (terminal != null) {
                if (compat) {
                    val hasPayload = listOf("content", "reasoning_content", "reasoning", "refusal").any { k ->
                        val v = delta[k]
                        v != null && v != JsonNull && ((v as? JsonPrimitive)?.contentOrNull?.isNotEmpty() != false)
                    } || ((delta["tool_calls"] as? JsonArray)?.isNotEmpty() == true)
                    val compatibleFinish = finishReason == null || finishReason == terminal
                    if (!hasPayload && compatibleFinish) return
                }
                fail()
            }
            if (refusal != null && refusal != JsonNull &&
                ((refusal as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() != false)) {
                throw AiFailure(AiProblem.REFUSED, diagnostics?.failure(AiFailureKind.RESPONSE_POLICY))
            }
            if (!compat && delta.keys.any { it !in setOf("role", "content", "reasoning_content", "refusal", "tool_calls") }) fail()
            delta["role"]?.let { roleVal ->
                val allowedRole = roleVal == JsonPrimitive("assistant") ||
                    (compat && (roleVal == JsonNull || roleVal == JsonPrimitive("")))
                if (!allowedRole) fail()
            }
            for (key in listOf("content", "reasoning_content", "refusal")) delta[key]?.let { value ->
                if (key == "refusal" && value != JsonNull && ((value as? JsonPrimitive)?.isString != true)) {
                    throw AiFailure(AiProblem.REFUSED, diagnostics?.failure(AiFailureKind.RESPONSE_POLICY))
                }
                if (value == JsonNull) { if (key !in message && key !in texts) message[key] = JsonNull }
                else {
                    val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: run {
                        if (key == "reasoning_content") throw AiFailure(AiProblem.PROTOCOL,
                            diagnostics?.failure(AiFailureKind.PROTOCOL_REASON)?.copy(stage = AiStage.PROTOCOL))
                        fail()
                    }
                    account(text)
                    texts.getOrPut(key) { StringBuilder() }.append(text)
                    if (text.isNotEmpty() && key != "refusal") { check(); emit(if (key == "content") AiStreamDelta.Content(text) else AiStreamDelta.Reasoning(text)) }
                }
            }
            if (compat && (delta["reasoning_content"] == null || delta["reasoning_content"] == JsonNull ||
                    (delta["reasoning_content"] as? JsonPrimitive)?.contentOrNull.isNullOrEmpty())) {
                delta["reasoning"]?.takeIf { it != JsonNull }?.let { value ->
                    val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (text != null) {
                        account(text)
                        texts.getOrPut("reasoning_content") { StringBuilder() }.append(text)
                        if (text.isNotEmpty()) { check(); emit(AiStreamDelta.Reasoning(text)) }
                    }
                }
            }
            delta["tool_calls"]?.takeIf { it != JsonNull }?.let { value ->
                (value as? JsonArray ?: fail()).forEach { item ->
                    val part = item as? JsonObject ?: fail()
                    val explicitIndex = (part["index"] as? JsonPrimitive)?.intOrNull
                    val index = explicitIndex ?: if (compat) {
                        val partId = (part["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                        if (partId != null) {
                            tools.entries.firstOrNull { (it.value["id"] as? JsonPrimitive)?.contentOrNull == partId }?.key ?: tools.size
                        } else if (tools.isNotEmpty()) tools.lastKey() else 0
                    } else fail()
                    if (index !in 0 until AiChatPolicy.TOOL_CALLS) fail()
                    val tool = tools.getOrPut(index) { mutableMapOf() }
                    for (key in listOf("id", "type")) part[key]?.takeIf { it != JsonNull }?.let { field ->
                        if ((field as? JsonPrimitive)?.isString != true) fail()
                        if (field.content.isEmpty()) {
                            if (!compat) fail()
                            return@let
                        }
                        if (key == "type" && field != JsonPrimitive("function")) fail()
                        if (key in tool && tool[key] != field) fail()
                        tool[key] = field
                    }
                    part["function"]?.takeIf { it != JsonNull }?.let { function ->
                        val fields = (function as? JsonObject) ?: fail()
                        val merged = (tool["function"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
                        fields["name"]?.takeIf { it != JsonNull }?.let { append(merged, "name", it) }
                        fields["arguments"]?.takeIf { it != JsonNull }?.let { append(merged, "arguments", it) }
                        tool["function"] = JsonObject(merged)
                    }
                    if (compat) {
                        // Preserve provider-specific tool metadata such as Gemini extra_content.google.thought_signature.
                        part["extra_content"]?.takeIf { it != JsonNull }?.let { extra ->
                            tool["extra_content"] = extra
                        }
                    }
                }
            }
            finishReason?.let { terminal = it }
        }
        fun endLine() {
            val raw = line.toByteArray(); line.reset()
            val text = try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString() }
                catch (_: Exception) { fail() }
            if (text.isEmpty()) event()
            else if (text.startsWith("data:")) {
                data.append(text.substring(5).removePrefix(" ")).append('\n')
                if (data.length > maxBytes) limited()
            }
        }
        var wasCr = false
        var compatUsageEmitted = false
        fun emitFinalCompatUsage() {
            if (!compat || compatUsageEmitted) return
            val finalUsage = usage ?: return
            compatUsageEmitted = true
            AiUsagePolicy.reported(JsonObject(metadata + ("usage" to finalUsage)).toString(), strictTotal = false)?.let(onUsage)
        }
        try {
            while (!done) {
                check()
                val byte = input.read()
                check()
                if (byte < 0) {
                    if (compat) {
                        if (line.size() > 0) endLine()
                        if (data.isNotEmpty()) event()
                        if (done || terminal != null) { done = true; break }
                    }
                    fail() // A partial frame or missing [DONE] (without terminal finish_reason in compat) is never complete.
                }
                // Per-token envelopes can dwarf the final JSON. Keep a separate finite wire budget;
                // payload and final assembled JSON retain a separate bounded memory ceiling.
                if (++bytes > minOf(AiContextPolicy.STREAM_WIRE_BYTES, maxBytes.toLong() * 128)) limited(AiFailureKind.STREAM_WIRE_LIMIT)
                if (wasCr) { wasCr = false; if (byte == 10) continue }
                when (byte) {
                    13 -> { endLine(); wasCr = true }
                    10 -> endLine()
                    else -> {
                        if (line.size() >= maxBytes || data.length >= maxBytes) limited()
                        line.write(byte)
                    }
                }
            }
        } finally {
            emitFinalCompatUsage()
        }
        check()
        texts.forEach { (key, value) -> message[key] = JsonPrimitive(value.toString()) }
        if (tools.isNotEmpty()) {
            if (tools.keys.toList() != (0 until tools.size).toList()) fail()
            val ids = mutableSetOf<String>()
            if (terminal in listOf(JsonPrimitive("stop"), JsonPrimitive("tool_calls"))) tools.values.forEach { tool ->
                if (compat && "type" !in tool) tool["type"] = JsonPrimitive("function")
                val id = (tool["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail()
                if (!ids.add(id) || tool["type"] != JsonPrimitive("function")) fail()
                val function = tool["function"] as? JsonObject ?: fail()
                val name = (function["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail()
                if (name.isEmpty()) fail()
                val rawArgs = (function["arguments"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val normalizedArgs = if (compat && rawArgs.isNullOrBlank()) "{}" else rawArgs ?: fail()
                if (normalizedArgs.isEmpty()) fail()
                val parsed = try { Json.parseToJsonElement(normalizedArgs) } catch (_: Exception) { fail() }
                if (parsed !is JsonObject) fail()
                if (compat && normalizedArgs != rawArgs) {
                    tool["function"] = JsonObject(function + ("arguments" to JsonPrimitive(normalizedArgs)))
                }
            }
            // index locates streaming fragments; complete tool calls use id/type/function (+ extra_content) only.
            message["tool_calls"] = JsonArray(tools.values.map { JsonObject(it) })
        }
        val result = JsonObject(metadata + mapOf("object" to JsonPrimitive("chat.completion"),
            "choices" to JsonArray(listOf(buildJsonObject {
                put("index", 0); put("message", JsonObject(message)); put("finish_reason", terminal!!)
            }))) + (usage?.let { mapOf("usage" to it) } ?: emptyMap())).toString()
        if (result.toByteArray(Charsets.UTF_8).size > maxBytes) limited()
        return result
    }
}
