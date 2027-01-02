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
        // Measure REAL toolSchemaTokens from the live 23-tool OpenAI-compatible registry (including Schema 4 curves).
        val probeSession = AiChatSession(
            data = readOnlyData,
            transport = AiSafeTransport({ "" }, { true }, AiRequestBudget(), { FakeAiConnection(url = it) }),
            budget = AiRequestBudget(),
            statusDispatcher = Dispatchers.Unconfined,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            supportsWebSearch = false,
        )
        val realSchemaTokens = probeSession.toolSchemaTokens()
        val systemNoSearch = AiChatPolicy.systemPrompt(false)

        // 8K and 16K windows cannot fit system prompt + real 23-tool schema -> human-readable CONTEXT_WINDOW_TOO_SMALL.
        val tinyBudget = AiContextBudget.forModel(8_192L, 2_048L)
        val tinyFailure = runCatching {
            AiContextPolicy.checkMinimumWindow(tinyBudget, systemNoSearch, realSchemaTokens)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.CONTEXT_WINDOW_TOO_SMALL, tinyFailure.problem)

        val small16k = AiContextBudget.forModel(16_384L, 2_048L)
        val smallFailure = runCatching {
            AiContextPolicy.checkMinimumWindow(small16k, systemNoSearch, realSchemaTokens)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.CONTEXT_WINDOW_TOO_SMALL, smallFailure.problem)

        // 32K window (Ollama / Cloudflare Qwen3 default) passes minimum window AND does NOT falsely trigger needsCompact on Turn 1!
        val budget32k = AiContextBudget.forModel(32_768L, 8_192L)
        AiContextPolicy.checkMinimumWindow(budget32k, systemNoSearch, realSchemaTokens)
        val emptyHistory = AiProtocolHistory.empty("qwen3:8b", allowCustomModel = true)
        assertFalse(
            "32K Turn 1 must not trigger needsCompact (projected=${AiContextPolicy.projected(emptyHistory, "你好，帮我看看当前机器状态", schemaTokens = realSchemaTokens, systemPrompt = systemNoSearch)}, compactAt=${budget32k.compactAt})",
            AiContextPolicy.needsCompact(emptyHistory, "你好，帮我看看当前机器状态", schemaTokens = realSchemaTokens, budget = budget32k, systemPrompt = systemNoSearch),
        )
        assertTrue(
            AiContextPolicy.withinHardLimits(emptyHistory, "你好，帮我看看当前机器状态", schemaTokens = realSchemaTokens, budget = budget32k, systemPrompt = systemNoSearch),
        )

        // After multi-turn growth past 32K compactAt, compacts cleanly via OpenAI-compatible summary (no safety_check / thinking),
        // using REAL schemaTokens, and cooldown is isolated per providerId:modelId!
        val lines = listOf(
            AiChatLine(true, "turn1 " + "中".repeat(4500)),
            AiChatLine(false, "reply1 " + "中".repeat(4500)),
            AiChatLine(true, "turn2"),
            AiChatLine(false, "reply2"),
        )
        val history = AiProtocolHistory.checked(AiContextPolicy.lines(lines), modelId = "qwen3:8b", allowCustomModel = true)
        assertTrue(AiContextPolicy.needsCompact(history, "next", schemaTokens = realSchemaTokens, budget = budget32k, systemPrompt = systemNoSearch))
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
            schemaTokens = realSchemaTokens,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            budget = budget32k,
            systemPrompt = systemNoSearch,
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

    @Test fun realJpegImageAttachmentUsesDetailAutoForOpenAiCompatAndDetailOriginalForDeepSeek() = runBlocking {
        // Valid minimal JPEG header + EOI bytes matching AiAttachmentPolicy.imageSignature.
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0xFF.toByte(), 0xD9.toByte())
        val imgAttachment = AiAttachment(
            id = "00000000-0000-0000-0000-0000000000aa",
            name = "bean.jpg",
            mimeType = "image/jpeg",
            size = jpegBytes.size,
            kind = AiAttachmentKind.IMAGE,
        )
        val capturedPayloads = CopyOnWriteArrayList<Pair<String, String>>()
        LoopbackHttpServer { req ->
            capturedPayloads += req.path to req.body
            // Strict reverse contract: OpenAI route rejects detail="original", DeepSeek route expects detail="original".
            if (req.path.contains("/openai/") && req.body.contains("\"detail\":\"original\"")) {
                LoopbackResponse(400, "application/json", """{"error":{"message":"original_forbidden"}}""".toByteArray())
            } else {
                val sse = """data: {"id":"img1","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"role":"assistant","content":"saw jpeg"},"finish_reason":"stop"}]}${"\n\n"}data: [DONE]${"\n\n"}""".toByteArray(Charsets.UTF_8)
                LoopbackResponse(200, "text/event-stream", sse)
            }
        }.use { server ->
            // 1. OpenAI-compatible path with real JPEG attachment -> must send detail="auto".
            val openai = AiProviderCatalog.preset(AiProviderCatalog.OPENAI_ID)!!
                .copy(baseUrl = "http://127.0.0.1:${server.port}/openai/v1", allowInsecureLanHttp = true)
            val oaModel = openai.resolveModel("gpt-4o")
            val oaBudget = AiRequestBudget()
            val oaTransport = AiSafeTransport(
                key = { "sk-fake-openai-key" },
                keyStillCurrent = { true },
                budget = oaBudget,
                endpointConfig = AiTransportEndpoint.fromProvider(openai),
            )
            val oaTurn = AiProtocolTurn(
                base = AiProtocolHistory.empty(oaModel.id, allowCustomModel = true),
                lines = emptyList(),
                input = "describe bean bag",
                delegate = oaTransport,
                attachments = listOf(imgAttachment),
                loadAttachment = { AiPreparedAttachment(it, jpegBytes.copyOf()) },
                systemPrompt = AiChatPolicy.systemPrompt(false),
                budget = AiContextBudget.forModel(oaModel.contextTokens, oaModel.maxOutputTokens),
                modelSpec = oaModel.toModelSpec(),
                imageDetail = "auto",
                allowCustomModel = true,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
            )
            val oaReply = AiChatSession(
                data = readOnlyData,
                transport = oaTurn,
                budget = oaBudget,
                statusDispatcher = Dispatchers.Unconfined,
                modelId = oaModel.id,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                supportsWebSearch = false,
                modelConfig = oaModel,
            ).reply(emptyList(), "describe bean bag")
            assertEquals("saw jpeg", oaReply)
            val oaBody = capturedPayloads.first { it.first.contains("/openai/") }.second
            assertTrue("Expected image_url block in OpenAI request", oaBody.contains("\"type\":\"image_url\""))
            assertTrue("Expected detail=auto in OpenAI request", oaBody.contains("\"detail\":\"auto\""))
            assertFalse("Must never send detail=original to OpenAI", oaBody.contains("\"detail\":\"original\""))

            // 2. DeepSeek path with real JPEG attachment -> preserves detail="original".
            val dsWire = AiAttachmentConversation.wire(
                messages = listOf(AiAttachmentConversation.message("describe bean bag", listOf(imgAttachment))),
                imageDetail = "original",
            ) { AiPreparedAttachment(it, jpegBytes.copyOf()) }
            val dsJson = JsonArray(dsWire).toString()
            assertTrue("Expected detail=original for DeepSeek", dsJson.contains("\"detail\":\"original\""))
        }
    }

    @Test fun sseCompatHandlesTrailingNonEmptyChoicesIntermediateUsageWhitespaceArgsAndZhipuSensitive() {
        // 1. OpenRouter delta.reasoning + trailing non-empty choices after finish_reason + intermediate partial usage overwritten by final usage!
        val openRouterStream = listOf(
            """data: {"id":"or1","created":1,"model":"openrouter/auto","choices":[{"index":0,"delta":{"role":null,"reasoning":"先看","obfuscation":"xyz","annotations":[]},"finish_reason":null}],"usage":{"prompt_tokens":100,"completion_tokens":1,"total_tokens":101}}""",
            """data: {"id":"or1","created":2,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{"role":"","content":"你好，"},"finish_reason":null}],"usage":{"prompt_tokens":100,"completion_tokens":8,"total_tokens":108}}""",
            """data: {"id":"or1","created":3,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{"content":"世界"},"finish_reason":"end_turn"}]}""",
            """data: {"id":"or1","created":4,"model":"anthropic/claude-sonnet-4","choices":[{"index":0,"delta":{},"finish_reason":null}],"usage":{"prompt_tokens":100,"completion_tokens":42,"total_tokens":150,"prompt_tokens_details":{"cached_tokens":40}}}""",
        ).joinToString("\n\n") + "\n\n"
        val deltas = mutableListOf<AiStreamDelta>()
        val ledger = AiUsageLedger()
        val reqId = "req-compat-usage"
        ledger.begin(reqId, AiUsageKind.CHAT, "openrouter/auto")
        var usageCallbacks = 0
        val assembled = AiSseCompletion.read(
            ByteArrayInputStream(openRouterStream.toByteArray(Charsets.UTF_8)),
            131072, {}, deltas::add, onUsage = {
                usageCallbacks++
                ledger.finish(reqId, it)
            }, protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        )
        val root = Json.parseToJsonElement(assembled).jsonObject
        val choice = root["choices"]!!.jsonArray.single().jsonObject
        assertEquals("stop", choice["finish_reason"]!!.jsonPrimitive.content)
        assertEquals("你好，世界", choice["message"]!!.jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("先看", choice["message"]!!.jsonObject["reasoning_content"]!!.jsonPrimitive.content)
        assertTrue(deltas.any { it is AiStreamDelta.Reasoning && it.text == "先看" })
        // Intermediate usage must NOT have prematurely finalized the ledger; final 42 output tokens + drifted model win!
        assertEquals(1, usageCallbacks)
        val modelUsage = ledger.snapshot().models.single()
        assertEquals("anthropic/claude-sonnet-4", modelUsage.model)
        assertEquals(42L, modelUsage.output)
        assertEquals(40L, modelUsage.cacheHit)
        assertEquals(60L, modelUsage.cacheMiss)

        // 2. Zhipu finish_reason: "sensitive" -> REFUSED immediately
        val zhipuSensitive = """data: {"id":"z1","model":"glm-4.5","choices":[{"index":0,"delta":{"content":""},"finish_reason":"sensitive"}]}${"\n\n"}data: [DONE]${"\n\n"}"""
        val err = runCatching {
            AiSseCompletion.read(ByteArrayInputStream(zhipuSensitive.toByteArray()), 131072, {}, {}, protocol = AiWireProtocol.OPENAI_COMPATIBLE)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.REFUSED, err.problem)

        // 3. Empty/whitespace tool arguments "   " and missing tool_calls[].index normalized to "{}"
        val emptyArgsStream = """data: {"id":"o1","model":"qwen3:8b","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"id":"tc1","type":"function","function":{"name":"current_status","arguments":"   "}}]},"finish_reason":"function_call"}]}${"\n\n"}"""
        val toolJson = Json.parseToJsonElement(
            AiSseCompletion.read(ByteArrayInputStream(emptyArgsStream.toByteArray()), 131072, {}, {}, protocol = AiWireProtocol.OPENAI_COMPATIBLE)
        ).jsonObject
        val tcChoice = toolJson["choices"]!!.jsonArray.single().jsonObject
        assertEquals("tool_calls", tcChoice["finish_reason"]!!.jsonPrimitive.content)
        assertEquals("{}", tcChoice["message"]!!.jsonObject["tool_calls"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
    }

    @Test fun automaticShotReviewHandlesThinkingModelsAndStripsMarkdownJsonFence() {
        val points = listOf(
            ShotPoint(500L, 88, 20, 150, 9300, null, brewing = true),
            ShotPoint(15000L, 86, 21, 320, 9300, null, brewing = true),
        )
        // OpenAI reasoning model -> reasoning_effort=low + expanded max_completion_tokens=1536
        val gpt5Req = Json.parseToJsonElement(
            ShotReviewWire.request(
                points, 15, AppLanguage.CHINESE,
                modelId = "gpt-5",
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                useMaxCompletionTokens = true,
                thinkingControl = AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH,
            )!!
        ).jsonObject
        assertEquals("gpt-5", gpt5Req["model"]!!.jsonPrimitive.content)
        assertEquals(1536, gpt5Req["max_completion_tokens"]!!.jsonPrimitive.int)
        assertEquals("low", gpt5Req["reasoning_effort"]!!.jsonPrimitive.content)
        assertFalse("max_tokens" in gpt5Req)
        assertFalse("thinking" in gpt5Req)

        // Bailian toggle model -> enable_thinking=false + max_tokens=350
        val bailianReq = Json.parseToJsonElement(
            ShotReviewWire.request(
                points, 15, AppLanguage.CHINESE,
                modelId = "qwen-plus",
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                thinkingControl = AiThinkingControl.TOGGLE_ENABLE_THINKING,
            )!!
        ).jsonObject
        assertEquals(JsonPrimitive(false), bailianReq["enable_thinking"])
        assertEquals(350, bailianReq["max_tokens"]!!.jsonPrimitive.int)

        // Ark/Zhipu toggle object model -> thinking.type=disabled
        val zhipuReq = Json.parseToJsonElement(
            ShotReviewWire.request(
                points, 15, AppLanguage.CHINESE,
                modelId = "glm-4.5",
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                thinkingControl = AiThinkingControl.TOGGLE_THINKING_OBJECT,
            )!!
        ).jsonObject
        assertEquals(buildJsonObject { put("type", "disabled") }, zhipuReq["thinking"])

        val fenced = "```json\n{\"good\":\"表现：3-12秒稳定\",\"deviation\":\"变化：无异常\",\"nextCup\":\"下杯：记录液重\"}\n```"
        val rawResp = """{"choices":[{"finish_reason":"stop","message":{"content":${JsonPrimitive(fenced)}}}]}"""
        assertEquals("表现：3-12秒稳定\n变化：无异常\n下杯：记录液重", ShotReviewWire.answer(rawResp))
    }

    @Test fun presetManualModelsInferSafeCapabilitiesWithoutLeakingThinkingParams() {
        val openai = AiProviderCatalog.preset(AiProviderCatalog.OPENAI_ID)!!
        val o3Mini = openai.resolveModel("o3-mini")
        assertTrue(o3Mini.useMaxCompletionTokens)
        assertEquals(AiThinkingControl.EFFORT_LOW_MEDIUM_HIGH, o3Mini.thinking)
        val gpt5Mini = openai.resolveModel("gpt-5-mini")
        assertTrue(gpt5Mini.useMaxCompletionTokens)
        val gpt4Turbo = openai.resolveModel("gpt-4-turbo")
        assertFalse(gpt4Turbo.useMaxCompletionTokens)
        assertEquals(AiThinkingControl.NONE, gpt4Turbo.thinking)

        val moonshot = AiProviderCatalog.preset(AiProviderCatalog.MOONSHOT_ID)!!
        assertFalse(moonshot.resolveModel("moonshot-v1-auto").supportsTemperature)

        // Unknown models under Bailian/Ark/Zhipu default to NONE (no thinking field) to avoid HTTP 400.
        assertEquals(AiThinkingControl.NONE, AiProviderCatalog.preset(AiProviderCatalog.BAILIAN_ID)!!.resolveModel("qwen-turbo").thinking)
        assertEquals(AiThinkingControl.NONE, AiProviderCatalog.preset(AiProviderCatalog.ZHIPU_ID)!!.resolveModel("glm-4-flash").thinking)
        assertEquals(AiThinkingControl.NONE, AiProviderCatalog.preset(AiProviderCatalog.ARK_ID)!!.resolveModel("ep-2026-custom").thinking)
        // Case-insensitive /chat/completions normalization
        assertEquals(
            "https://api.example.com/v1/Chat/Completions",
            AiProviderCatalog.normalizeChatCompletionsUrl("https://api.example.com/v1/Chat/Completions/"),
        )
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

    @Test fun connectionTesterValidates200JsonBodyReadsKeyLazilyAndNeverLeaksSecrets() = runBlocking {
        val secret = "sk-super-secret-sentinel-key"
        val endpoint = AiTransportEndpoint(
            chatEndpoint = "https://api.openai.com/v1/chat/completions",
            searchEndpoint = null,
            protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        )
        var providerInvoked = 0
        val ok = AiConnectionTester.test(endpoint, "gpt-4o", { providerInvoked++; secret }) { url ->
            FakeAiConnection(200, """{"choices":[{"message":{"content":"ok"}}]}""", url)
        }
        assertTrue(ok is AiConnectionTestResult.Success)
        assertEquals(1, providerInvoked)

        // HTTP 200 HTML landing page must NOT falsely report success!
        val htmlFail = AiConnectionTester.test(endpoint, "gpt-4o", { secret }) { url ->
            FakeAiConnection(200, "<html><body>Welcome to nginx</body></html>", url)
        } as AiConnectionTestResult.Failure
        assertEquals(AiProblem.PROTOCOL, htmlFail.problem)
        assertEquals(200, htmlFail.httpStatus)

        // HTTP 200 with {"error": {...}} must NOT falsely report success!
        val errJsonFail = AiConnectionTester.test(endpoint, "gpt-4o", { secret }) { url ->
            FakeAiConnection(200, """{"error":{"message":"bad key $secret"}}""", url)
        } as AiConnectionTestResult.Failure
        assertEquals(AiProblem.PROTOCOL, errJsonFail.problem)
        assertFalse(errJsonFail.toString().contains(secret))

        val authFail = AiConnectionTester.test(endpoint, "gpt-4o", { secret }) { url ->
            FakeAiConnection(401, "leaked $secret body", url)
        } as AiConnectionTestResult.Failure
        assertEquals(AiProblem.AUTH, authFail.problem)
        assertEquals(401, authFail.httpStatus)
        assertFalse(authFail.toString().contains(secret))

        val notFound = AiConnectionTester.test(endpoint, "missing-model", { secret }) { url ->
            FakeAiConnection(404, "model missing", url)
        } as AiConnectionTestResult.Failure
        assertEquals(AiProblem.MODEL_NOT_FOUND, notFound.problem)
        assertEquals(404, notFound.httpStatus)
    }
}
