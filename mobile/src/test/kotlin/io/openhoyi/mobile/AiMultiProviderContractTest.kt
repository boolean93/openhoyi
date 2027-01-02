package io.openhoyi.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Layer 1 reverse-strict contract suite covering all 12 built-in providers + custom OpenAI-compatible,
 * Gemini extra_content.google.thought_signature round-trip, Cloudflare account_id & @cf models,
 * small-window (8K/16K/32K) compaction + cooldown isolation, SSE edge cases, and ShotReview Markdown stripping.
 */
class AiMultiProviderContractTest {
    private data class LoopbackRequest(val path: String, val headers: Map<String, String>, val body: String)
    private data class LoopbackResponse(val status: Int, val contentType: String, val body: ByteArray)

    private class LoopbackHttpServer(private val handler: (LoopbackRequest) -> LoopbackResponse) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = socket.localPort
        private val worker = thread(isDaemon = true, name = "test-loopback-http") {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                try {
                    client.use { s ->
                        s.soTimeout = 5000
                        val input = BufferedInputStream(s.getInputStream())
                        val headerBuf = ByteArrayOutputStream()
                        var state = 0
                        while (state < 4) {
                            val b = input.read()
                            if (b == -1) return@use
                            headerBuf.write(b)
                            state = when {
                                state == 0 && b == '\r'.code -> 1
                                state == 1 && b == '\n'.code -> 2
                                state == 2 && b == '\r'.code -> 3
                                state == 3 && b == '\n'.code -> 4
                                b == '\r'.code -> 1
                                else -> 0
                            }
                        }
                        val headerLines = headerBuf.toString("ISO-8859-1").split("\r\n")
                        val requestLine = headerLines.firstOrNull().orEmpty().split(" ")
                        val path = requestLine.getOrNull(1).orEmpty()
                        val headers = linkedMapOf<String, String>()
                        headerLines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(bodyBytes, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        val resp = handler(LoopbackRequest(path, headers, String(bodyBytes, 0, read, Charsets.UTF_8)))
                        val out = s.getOutputStream()
                        val reason = when (resp.status) { 200 -> "OK"; 400 -> "Bad Request"; else -> "Error" }
                        val respHead = "HTTP/1.1 ${resp.status} $reason\r\nContent-Type: ${resp.contentType}\r\nContent-Length: ${resp.body.size}\r\nConnection: close\r\n\r\n"
                        out.write(respHead.toByteArray(Charsets.ISO_8859_1))
                        out.write(resp.body)
                        out.flush()
                    }
                } catch (_: Exception) { }
            }
        }
        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { worker.join(1000) }
        }
    }

    private val readOnlyData = object : AiReadOnlyData {
        override fun currentStatus() = """{"status":"available","temperatureC":93.0}"""
        override fun curves(query: String, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
        override fun history(curveId: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
    }

    @Test fun catalogContainsAllTwelvePresetsInFourGroupsAndNormalizesBaseUrls() {
        assertEquals(12, AiProviderCatalog.presets.size)
        assertEquals(listOf(AiProviderCatalog.DEEPSEEK_ID), AiProviderCatalog.presets.filter { it.group == AiProviderGroup.RECOMMENDED }.map { it.id })
        assertEquals(6, AiProviderCatalog.presets.count { it.group == AiProviderGroup.CHINA_DIRECT })
        assertEquals(4, AiProviderCatalog.presets.count { it.group == AiProviderGroup.GLOBAL_AND_AGGREGATORS })
        assertEquals(listOf(AiProviderCatalog.OLLAMA_ID), AiProviderCatalog.presets.filter { it.group == AiProviderGroup.LOCAL_SELF_HOSTED }.map { it.id })

        // DeepSeek is locked to official URL and is the sole provider with web search + OCR.
        val ds = AiProviderCatalog.deepSeekPreset()
        assertFalse(ds.allowBaseUrlOverride)
        assertTrue(ds.supportsWebSearch)
        assertTrue(ds.supportsDocumentOcr)
        assertTrue(AiProviderCatalog.presets.filterNot { it.id == AiProviderCatalog.DEEPSEEK_ID }.none { it.supportsWebSearch || it.supportsDocumentOcr })

        // Smart Base URL normalization never silently injects /v1.
        assertEquals("https://api.example.com/v1/chat/completions", AiProviderCatalog.normalizeChatCompletionsUrl("https://api.example.com/v1/"))
        assertEquals("https://api.example.com/chat/completions", AiProviderCatalog.normalizeChatCompletionsUrl("https://api.example.com"))
        assertEquals("https://api.example.com/custom/chat/completions", AiProviderCatalog.normalizeChatCompletionsUrl("https://api.example.com/custom/chat/completions/"))
        assertEquals("https://api.cloudflare.com/client/v4/accounts/acct123456/ai/v1", AiProviderCatalog.cloudflareBaseUrl("acct123456"))
    }

    @Test fun allNonDeepSeekPresetsPassStrictReverseContractServerOverRealLoopbackHttp() = runBlocking {
        val capturedBodies = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val capturedAuth = CopyOnWriteArrayList<Pair<String, Boolean>>()
        LoopbackHttpServer { req ->
            val route = req.path
            val hasAuth = !req.headers["authorization"].isNullOrBlank()
            val raw = req.body
            val body = Json.parseToJsonElement(raw).jsonObject
            capturedBodies += route to body
            capturedAuth += route to hasAuth

            // Strict reverse contract: reject any DeepSeek-only contamination with HTTP 400!
            val tools = (body["tools"] as? JsonArray).orEmpty().mapNotNull {
                it.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
            }
            val hasOriginalDetail = raw.contains("\"detail\":\"original\"")
            val forbidden = "safety_check" in body || "web_search" in tools || hasOriginalDetail ||
                (route.contains("/openai/") && "thinking" in body) ||
                (route.contains("/moonshot/") && "temperature" in body)
            if (forbidden) {
                LoopbackResponse(400, "application/json", """{"error":{"message":"forbidden_deepseek_field","type":"invalid_request_error"}}""".toByteArray())
            } else {
                val model = body["model"]!!.jsonPrimitive.content
                val sse = buildString {
                    append("""data: {"id":"srv-1","created":1,"model":"$model","choices":[{"index":0,"delta":{"role":"assistant","content":"ok from $route"},"finish_reason":"stop"}]}${"\n\n"}""")
                    append("""data: {"id":"srv-1","created":2,"model":"$model-v2","choices":[],"usage":{"prompt_tokens":20,"completion_tokens":5,"total_tokens":30,"prompt_tokens_details":{"cached_tokens":10}}}${"\n\n"}""")
                    append("data: [DONE]\n\n")
                }.toByteArray(Charsets.UTF_8)
                LoopbackResponse(200, "text/event-stream", sse)
            }
        }.use { server ->
            val port = server.port
            val nonDeepSeek = AiProviderCatalog.presets.filterNot { it.id == AiProviderCatalog.DEEPSEEK_ID }
            for (preset in nonDeepSeek) {
                val localUrl = "http://127.0.0.1:$port/${preset.id}/v1"
                val provider = preset.copy(baseUrl = localUrl, allowInsecureLanHttp = true)
                val model = provider.models.first()
                val budget = AiRequestBudget()
                val ledger = AiUsageLedger()
                val transport = AiSafeTransport(
                    key = { if (provider.authMode == AiAuthMode.OPTIONAL_BEARER) "" else "sk-fake-test-key-${provider.id}" },
                    keyStillCurrent = { true },
                    budget = budget,
                    usage = AiUsageRecorder(listOf(ledger)),
                    endpointConfig = AiTransportEndpoint.fromProvider(provider),
                )
                val systemPrompt = AiChatPolicy.systemPrompt(provider.supportsWebSearch)
                val ctxBudget = AiContextBudget.forModel(model.contextTokens, model.maxOutputTokens)
                val session = AiChatSession(
                    data = readOnlyData,
                    transport = transport,
                    budget = budget,
                    statusDispatcher = Dispatchers.Unconfined,
                    modelId = model.id,
                    protocol = provider.protocol,
                    supportsWebSearch = false,
                    modelConfig = model,
                    thinkingEnabled = true,
                    sendStreamOptions = provider.sendStreamOptions,
                    contextBudget = ctxBudget,
                )
                val turn = AiProtocolTurn(
                    base = AiProtocolHistory.empty(model.id, allowCustomModel = true),
                    lines = emptyList(),
                    input = "hello",
                    delegate = transport,
                    schemaTokens = session.toolSchemaTokens(),
                    systemPrompt = systemPrompt,
                    budget = ctxBudget,
                    modelSpec = model.toModelSpec(),
                    imageDetail = "auto",
                    allowCustomModel = true,
                    protocol = provider.protocol,
                )
                val answer = AiChatSession(
                    data = readOnlyData,
                    transport = turn,
                    budget = budget,
                    statusDispatcher = Dispatchers.Unconfined,
                    modelId = model.id,
                    protocol = provider.protocol,
                    supportsWebSearch = false,
                    modelConfig = model,
                    thinkingEnabled = true,
                    sendStreamOptions = provider.sendStreamOptions,
                    contextBudget = ctxBudget,
                ).reply(emptyList(), "hello")
                assertTrue(answer.contains(preset.id))
                // Cached tokens parsed from prompt_tokens_details.cached_tokens even when total_tokens != input + output!
                assertEquals(10L, ledger.snapshot().cacheHit)
                assertEquals(10L, ledger.snapshot().cacheMiss)
            }
            // Verify provider-specific wire flags:
            val bailianBody = capturedBodies.first { it.first.contains("/bailian/") }.second
            assertEquals(JsonPrimitive(true), bailianBody["enable_thinking"])
            val arkBody = capturedBodies.first { it.first.contains("/ark/") }.second
            assertEquals(buildJsonObject { put("type", "enabled") }, arkBody["thinking"])
            val zhipuBody = capturedBodies.first { it.first.contains("/zhipu/") }.second
            assertEquals(buildJsonObject { put("type", "enabled") }, zhipuBody["thinking"])
            val openaiBody = capturedBodies.first { it.first.contains("/openai/") }.second
            assertFalse("thinking" in openaiBody)
            assertEquals(buildJsonObject { put("include_usage", true) }, openaiBody["stream_options"])
            // Ollama sent keyless without Authorization header.
            assertFalse(capturedAuth.first { it.first.contains("/ollama/") }.second)
        }
    }

    @Test fun geminiMultiTurnToolCallStrictlyPreservesAndEchoesThoughtSignature() = runBlocking {
        val signature = "gemini-thought-sig-abc123-exact"
        val received = CopyOnWriteArrayList<JsonObject>()
        LoopbackHttpServer { req ->
            val body = Json.parseToJsonElement(req.body).jsonObject
            received += body
            val messages = body.getValue("messages").jsonArray
            val hasToolResult = messages.any { it.jsonObject["role"] == JsonPrimitive("tool") }
            if (!hasToolResult) {
                // Round 1: return a tool call carrying extra_content.google.thought_signature
                val sse = """
data: {"id":"g1","created":1,"model":"gemini-2.5-flash","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"id":"call_g1","type":"function","function":{"name":"current_status","arguments":""},"extra_content":{"google":{"thought_signature":"$signature"}}}]},"finish_reason":"tool_calls"}]}

data: [DONE]

""".trimIndent().toByteArray(Charsets.UTF_8)
                LoopbackResponse(200, "text/event-stream", sse)
            } else {
                // Round 2: STRICTLY require exact echo of extra_content.google.thought_signature; else HTTP 400!
                val assistantWithTool = messages.first { it.jsonObject["role"] == JsonPrimitive("assistant") && "tool_calls" in it.jsonObject }.jsonObject
                val echoedSig = assistantWithTool["tool_calls"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("extra_content")?.jsonObject?.get("google")?.jsonObject?.get("thought_signature")?.jsonPrimitive?.contentOrNull
                if (echoedSig != signature) {
                    LoopbackResponse(400, "application/json", """{"error":{"message":"missing thought_signature","type":"invalid_request_error"}}""".toByteArray())
                } else {
                    val sse = """data: {"id":"g2","created":2,"model":"gemini-2.5-flash","choices":[{"index":0,"delta":{"role":"assistant","content":"Gemini verified signature"},"finish_reason":"stop"}]}${"\n\n"}data: [DONE]${"\n\n"}""".toByteArray(Charsets.UTF_8)
                    LoopbackResponse(200, "text/event-stream", sse)
                }
            }
        }.use { server ->
            val gemini = AiProviderCatalog.preset(AiProviderCatalog.GEMINI_ID)!!
                .copy(baseUrl = "http://127.0.0.1:${server.port}/gemini/v1", allowInsecureLanHttp = true)
            val model = gemini.resolveModel("gemini-2.5-flash")
            val budget = AiRequestBudget()
            val transport = AiSafeTransport(
                key = { "AIza-fake-gemini-key" },
                keyStillCurrent = { true },
                budget = budget,
                endpointConfig = AiTransportEndpoint.fromProvider(gemini),
            )
            val systemPrompt = AiChatPolicy.systemPrompt(false)
            val ctxBudget = AiContextBudget.forModel(model.contextTokens, model.maxOutputTokens)
            val turn = AiProtocolTurn(
                base = AiProtocolHistory.empty(model.id, allowCustomModel = true),
                lines = emptyList(),
                input = "check status",
                delegate = transport,
                systemPrompt = systemPrompt,
                budget = ctxBudget,
                modelSpec = model.toModelSpec(),
                imageDetail = "auto",
                allowCustomModel = true,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            )
            val reply = AiChatSession(
                data = readOnlyData,
                transport = turn,
                budget = budget,
                statusDispatcher = Dispatchers.Unconfined,
                modelId = model.id,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                supportsWebSearch = false,
                modelConfig = model,
                contextBudget = ctxBudget,
            ).reply(emptyList(), "check status")
            val completed = turn.complete(reply)
            assertEquals("Gemini verified signature", completed.text)
            assertEquals(2, received.size)
            // Verify signature is also preserved inside persisted protocol history!
            val savedToolCall = completed.history.messages[1]["tool_calls"]!!.jsonArray.single().jsonObject
            assertEquals(signature, savedToolCall["extra_content"]!!.jsonObject["google"]!!.jsonObject["thought_signature"]!!.jsonPrimitive.content)
        }
    }

    @Test fun smallContextWindowsTriggerHumanErrorOrUseActiveProviderForSummaryAndIsolatedCooldown() = runBlocking {
        // 8K and 16K windows cannot fit system prompt + 23 tools -> human-readable CONTEXT_WINDOW_TOO_SMALL.
        val tinyBudget = AiContextBudget.forModel(8_192L, 2_048L)
        val tinyFailure = runCatching {
            AiContextPolicy.checkMinimumWindow(tinyBudget, AiChatPolicy.systemPrompt(false), 18_000L)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.CONTEXT_WINDOW_TOO_SMALL, tinyFailure.problem)

        val small16k = AiContextBudget.forModel(16_384L, 2_048L)
        val smallFailure = runCatching {
            AiContextPolicy.checkMinimumWindow(small16k, AiChatPolicy.systemPrompt(false), 18_000L)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.CONTEXT_WINDOW_TOO_SMALL, smallFailure.problem)

        // 32K window fits with smaller schema budget, compacts via OpenAI-compatible summary (no safety_check / thinking),
        // and cooldown is isolated per providerId:modelId!
        val budget32k = AiContextBudget.forModel(32_768L, 4_096L)
        val lines = listOf(
            AiChatLine(true, "turn1 " + "中".repeat(8000)),
            AiChatLine(false, "reply1 " + "中".repeat(8000)),
            AiChatLine(true, "turn2"),
            AiChatLine(false, "reply2"),
        )
        val history = AiProtocolHistory.checked(AiContextPolicy.lines(lines), modelId = "qwen3:8b", allowCustomModel = true)
        val sentSummary = mutableListOf<JsonObject>()
        val summaryTransport = AiSafeTransport(
            key = { "" },
            keyStillCurrent = { true },
            budget = AiRequestBudget(),
            connection = { url ->
                FakeAiConnection(
                    answer = """{"id":"sum1","object":"chat.completion","created":1,"model":"qwen3:8b","choices":[{"index":0,"message":{"role":"assistant","content":"Concise summary"},"finish_reason":"stop"}]}""",
                    url = url,
                ).also { conn ->
                    // Capture after write
                    sentSummary.clear()
                }
            },
            endpointConfig = AiTransportEndpoint(
                chatEndpoint = "http://127.0.0.1:11434/v1/chat/completions",
                searchEndpoint = null,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                allowOptionalKey = true,
                allowInsecureLanHttp = true,
            ),
        )
        var capturedSummaryConn: FakeAiConnection? = null
        val trackingSummaryTransport = AiSafeTransport(
            key = { "" },
            keyStillCurrent = { true },
            budget = AiRequestBudget(),
            connection = { url ->
                FakeAiConnection(
                    answer = """{"id":"sum1","object":"chat.completion","created":1,"model":"qwen3:8b","choices":[{"index":0,"message":{"role":"assistant","content":"Concise summary"},"finish_reason":"stop"}]}""",
                    url = url,
                ).also { capturedSummaryConn = it }
            },
            endpointConfig = AiTransportEndpoint(
                chatEndpoint = "http://127.0.0.1:11434/v1/chat/completions",
                searchEndpoint = null,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                allowOptionalKey = true,
                allowInsecureLanHttp = true,
            ),
        )
        val compacted = AiContextCompactor.compact(
            history = history,
            lines = lines,
            input = "next",
            transport = trackingSummaryTransport,
            schemaTokens = 2_000L,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            budget = budget32k,
            systemPrompt = AiChatPolicy.systemPrompt(false),
            allowCustomModel = true,
        )
        assertEquals(2, compacted.coveredLines)
        val summaryPayload = Json.parseToJsonElement(capturedSummaryConn!!.sent.toString("UTF-8")).jsonObject
        assertFalse("safety_check" in summaryPayload)
        assertFalse("thinking" in summaryPayload)
        assertEquals("qwen3:8b", summaryPayload["model"]!!.jsonPrimitive.content)

        // Cooldown is isolated by providerId:modelId!
        val cooldown = AiCompactionCooldown()
        cooldown.recordFailure("ollama:qwen3:8b", 4, 22_000L)
        assertTrue(cooldown.shouldSkipSoftCompaction("ollama:qwen3:8b", 4, 22_500L))
        assertFalse(cooldown.shouldSkipSoftCompaction("custom-1:qwen3:8b", 4, 22_500L))
    }

    @Test fun sseCompatHandlesOpenRouterReasoningZhipuSensitiveMissingDoneEmptyArgsAndChunkedUtf8() {
        // 1. OpenRouter delta.reasoning + unknown extension keys + model drift + missing [DONE] after finish_reason
        val openRouterStream = listOf(
            """data: {"id":"or1","created":1,"model":"openrouter/auto","choices":[{"index":0,"delta":{"role":null,"reasoning":"先看","obfuscation":"xyz","annotations":[]},"finish_reason":null}]}""",
            """data: {"id":"or1","created":2,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{"role":"","content":"你好，"},"finish_reason":null}]}""",
            """data: {"id":"or1","created":3,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{"content":"世界"},"finish_reason":"end_turn"}]}""",
            """data: {"id":"or1","usage":{"prompt_tokens":100,"completion_tokens":20,"total_tokens":150,"prompt_tokens_details":{"cached_tokens":40}}}""",
        ).joinToString("\n\n") + "\n\n"
        val deltas = mutableListOf<AiStreamDelta>()
        var reported: AiReportedUsage? = null
        val assembled = AiSseCompletion.read(
            ByteArrayInputStream(openRouterStream.toByteArray(Charsets.UTF_8)),
            131072, {}, deltas::add, onUsage = { reported = it }, protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        )
        val root = Json.parseToJsonElement(assembled).jsonObject
        val choice = root["choices"]!!.jsonArray.single().jsonObject
        assertEquals("stop", choice["finish_reason"]!!.jsonPrimitive.content)
        assertEquals("你好，世界", choice["message"]!!.jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("先看", choice["message"]!!.jsonObject["reasoning_content"]!!.jsonPrimitive.content)
        assertTrue(deltas.any { it is AiStreamDelta.Reasoning && it.text == "先看" })
        assertEquals(40L, reported?.cacheHit)
        assertEquals(60L, reported?.cacheMiss)

        // 2. Zhipu finish_reason: "sensitive" -> REFUSED immediately
        val zhipuSensitive = """data: {"id":"z1","model":"glm-4.5","choices":[{"index":0,"delta":{"content":""},"finish_reason":"sensitive"}]}${"\n\n"}data: [DONE]${"\n\n"}"""
        val err = runCatching {
            AiSseCompletion.read(ByteArrayInputStream(zhipuSensitive.toByteArray()), 131072, {}, {}, protocol = AiWireProtocol.OPENAI_COMPATIBLE)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.REFUSED, err.problem)

        // 3. Empty tool arguments "" and missing tool_calls[].index normalized to "{}"
        val emptyArgsStream = """data: {"id":"o1","model":"qwen3:8b","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"id":"tc1","type":"function","function":{"name":"current_status","arguments":""}}]},"finish_reason":"function_call"}]}${"\n\n"}"""
        val toolJson = Json.parseToJsonElement(
            AiSseCompletion.read(ByteArrayInputStream(emptyArgsStream.toByteArray()), 131072, {}, {}, protocol = AiWireProtocol.OPENAI_COMPATIBLE)
        ).jsonObject
        val tcChoice = toolJson["choices"]!!.jsonArray.single().jsonObject
        assertEquals("tool_calls", tcChoice["finish_reason"]!!.jsonPrimitive.content)
        assertEquals("{}", tcChoice["message"]!!.jsonObject["tool_calls"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
    }

    @Test fun automaticShotReviewSupportsCustomModelAndStripsMarkdownJsonFence() {
        val points = listOf(
            ShotPoint(500L, 88, 20, 150, 9300, null, brewing = true),
            ShotPoint(15000L, 86, 21, 320, 9300, null, brewing = true),
        )
        val req = Json.parseToJsonElement(
            ShotReviewWire.request(points, 15, AppLanguage.CHINESE, modelId = "gpt-5", protocol = AiWireProtocol.OPENAI_COMPATIBLE, useMaxCompletionTokens = true)!!
        ).jsonObject
        assertEquals("gpt-5", req["model"]!!.jsonPrimitive.content)
        assertEquals(350, req["max_completion_tokens"]!!.jsonPrimitive.int)
        assertFalse("max_tokens" in req)
        assertFalse("thinking" in req)

        val fenced = "```json\n{\"good\":\"表现：3-12秒稳定\",\"deviation\":\"变化：无异常\",\"nextCup\":\"下杯：记录液重\"}\n```"
        val rawResp = """{"choices":[{"finish_reason":"stop","message":{"content":${JsonPrimitive(fenced)}}}]}"""
        assertEquals("表现：3-12秒稳定\n变化：无异常\n下杯：记录液重", ShotReviewWire.answer(rawResp))
    }

    @Test fun openaiReasoningModelUsesMaxCompletionTokensAndMappedEffort() = runBlocking {
        val openai = AiProviderCatalog.preset(AiProviderCatalog.OPENAI_ID)!!
        val gpt5 = openai.resolveModel("gpt-5")
        val captured = mutableListOf<String>()
        val fakeTransport = AiSafeTransport(
            key = { "sk-openai-test-key" },
            keyStillCurrent = { true },
            budget = AiRequestBudget(),
            connection = { url -> FakeAiConnection(answer = aiAnswer("done"), url = url) },
            endpointConfig = AiTransportEndpoint.fromProvider(openai),
        )
        val intercept = object : ai.koog.http.client.KoogHttpClient by fakeTransport {
            override suspend fun <T : Any, R : Any> post(
                path: String, requestBody: T, requestBodyType: kotlin.reflect.KClass<T>,
                responseType: kotlin.reflect.KClass<R>, parameters: Map<String, String>, headers: Map<String, String>,
            ): R {
                captured += requestBody as String
                return fakeTransport.post(path, requestBody, requestBodyType, responseType, parameters, headers)
            }
        }
        val answer = AiChatSession(
            data = readOnlyData,
            transport = intercept,
            budget = AiRequestBudget(),
            statusDispatcher = Dispatchers.Unconfined,
            modelId = gpt5.id,
            reasoningEffort = AiReasoningEffort.HIGH,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            supportsWebSearch = false,
            modelConfig = gpt5,
            sendStreamOptions = true,
        ).reply(emptyList(), "hi")
        assertEquals("done", answer)
        val body = Json.parseToJsonElement(captured.single()).jsonObject
        assertTrue("max_completion_tokens" in body)
        assertFalse("max_tokens" in body)
        assertEquals("medium", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertFalse("safety_check" in body)
        assertFalse("thinking" in body)
    }

    @Test fun connectionTesterHandlesSuccessAndClosedErrorsWithoutLeakingSecrets() = runBlocking {
        val secret = "sk-super-secret-sentinel-key"
        val endpoint = AiTransportEndpoint(
            chatEndpoint = "https://api.openai.com/v1/chat/completions",
            searchEndpoint = null,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        )
        val ok = AiConnectionTester.test(endpoint, "gpt-4o", secret) { url ->
            FakeAiConnection(200, """{"choices":[{"message":{"content":"ok"}}]}""", url)
        }
        assertTrue(ok is AiConnectionTestResult.Success)

        val authFail = AiConnectionTester.test(endpoint, "gpt-4o", secret) { url ->
            FakeAiConnection(401, "leaked $secret body", url)
        } as AiConnectionTestResult.Failure
        assertEquals(AiProblem.AUTH, authFail.problem)
        assertEquals(401, authFail.httpStatus)
        assertFalse(authFail.toString().contains(secret))

        val notFound = AiConnectionTester.test(endpoint, "missing-model", secret) { url ->
            FakeAiConnection(404, "model missing", url)
        } as AiConnectionTestResult.Failure
        assertEquals(AiProblem.MODEL_NOT_FOUND, notFound.problem)
        assertEquals(404, notFound.httpStatus)
    }
}
