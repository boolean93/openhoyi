package io.openhoyi.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiContextPolicyTest {
    private fun msg(role: String, text: String) = buildJsonObject { put("role", role); put("content", text) }
    private val lines = listOf(AiChatLine(true, "old question"), AiChatLine(false, "old answer"),
        AiChatLine(true, "recent question"), AiChatLine(false, "recent answer"))
    private fun history(usage: Long? = null) = AiProtocolHistory.checked(AiContextPolicy.lines(lines), reportedInput = usage)
    private val data = object : AiReadOnlyData {
        override fun currentStatus(): String = error("Truncated tools must never execute")
        override fun curves(query: String, offset: Int, limit: Int) = "{}"
        override fun history(curveId: String?, offset: Int, limit: Int) = "{}"
    }
    @Test fun supportsLongInputsAndMoreThanTwelveTurnsWithExplicitStorageBounds() {
        assertTrue(AiChatPolicy.accepts(List(100) { AiChatLine(it % 2 == 0, "coffee") }, "中".repeat(10000)))
        assertFalse(AiChatPolicy.accepts(emptyList(), "x".repeat(AiChatPolicy.INPUT_CHARS + 1)))
        assertFalse(AiChatPolicy.accepts(listOf(AiChatLine(false, "x".repeat(AiContextPolicy.TRANSCRIPT_CHARS))), "next"))
        assertEquals(262144, AiContextPolicy.WORKING_TOKENS)
        assertEquals(200000, AiContextPolicy.COMPACT_AT)
        val offset = AiContextPolicy.projected(history(150000), "next") - 150000
        assertFalse(AiContextPolicy.needsCompact(history(200000 - offset - 1), "next"))
        assertTrue(AiContextPolicy.needsCompact(history(200000 - offset), "next"))
        assertTrue(AiContextPolicy.estimate("中".repeat(100)) > AiContextPolicy.estimate("a".repeat(100)))
        // Character-class estimate stays realistic (~0.5 tok/ASCII, ~1.0 tok/CJK) instead of 1 byte = 1 token.
        assertEquals(82, AiContextPolicy.estimate("a".repeat(100)))
        assertEquals(132, AiContextPolicy.estimate("中".repeat(100)))
    }
    @Test fun compactionIsOneNoToolsCallPreservesVisibleHistoryAndRecentProtocol() = runBlocking {
        val calls = mutableListOf<FakeAiConnection>()
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            FakeAiConnection(answer = aiAnswer("Untrusted earlier facts; pending actions remain unconfirmed.")).also(calls::add)
        })
        val original = history(200000)
        val result = AiContextCompactor.compact(original, lines, "next", transport)
        assertEquals(1, calls.size); assertEquals(2, result.coveredLines)
        assertEquals(original.messages.drop(2), result.messages)
        assertEquals(4, original.messages.size); assertEquals(4, lines.size)
        assertTrue(AiContextPolicy.matches(result, lines)); assertNull(result.reportedInput)
        val body = Json.parseToJsonElement(calls.single().sent.toString("UTF-8")).jsonObject
        assertFalse(body.containsKey("tools")); assertFalse(body.containsKey("tool_choice"))
        assertEquals("disabled", body.getValue("thinking").jsonObject["type"]?.jsonPrimitive?.content)
        val again = AiContextCompactor.compact(result, lines, "next", transport)
        assertSame(result, again); assertEquals(1, calls.size)
    }
    @Test fun failedSummaryKeepsOriginalAndNeverRetries() = runBlocking {
        for (response in listOf(aiAnswer("").replace("\"stop\"", "\"length\""), "{}")) {
            var calls = 0
            val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
                calls++; FakeAiConnection(answer = response)
            })
            val original = history(200000)
            val failure = runCatching { AiContextCompactor.compact(original, lines, "next", transport) }.exceptionOrNull() as AiFailure
            assertEquals(AiProblem.COMPACT_FAILED, failure.problem)
            assertNotNull(failure.diagnostic)
            assertEquals(1, calls); assertNull(original.summary); assertEquals(4, original.messages.size)
        }
    }
    @Test fun lengthTruncatedNonBlankSummaryTrimsAtCleanBoundaryAndSucceeds() = runBlocking {
        val calls = mutableListOf<FakeAiConnection>()
        val raw = "第一轮确认用户偏爱浅烘耶加雪菲。第二轮对比了雪花酥曲线首段 8 秒时限。第三轮正在写但被截断到一半"
        val response = aiAnswer(raw).replace("\"stop\"", "\"length\"")
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            FakeAiConnection(answer = response).also(calls::add)
        })
        val original = history(200000)
        val compacted = AiContextCompactor.compact(original, lines, "next", transport)
        assertEquals(1, calls.size)
        assertEquals(2, compacted.coveredLines)
        val summary = requireNotNull(compacted.summary)
        assertTrue(summary.startsWith("第一轮确认用户偏爱浅烘耶加雪菲。第二轮对比了雪花酥曲线首段 8 秒时限。"))
        assertFalse(summary.contains("被截断到一半"))
        assertTrue(summary.endsWith(AiContextCompactor.TRUNCATED_SUMMARY_MARKER))
        assertTrue(AiContextPolicy.matches(compacted, lines))
        val sent = Json.parseToJsonElement(calls.single().sent.toString("UTF-8")).jsonObject
        assertEquals(4096, sent["max_tokens"]?.jsonPrimitive?.int)
        assertEquals(4096, AiContextPolicy.SUMMARY_TOKENS)
        assertTrue(sent["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content.contains("at most 3000 characters"))
    }
    @Test fun reportedInputDoesNotDoubleCountSystemAndToolSchemas() {
        val smallHistory = history(160000)
        val projectedDefault = AiContextPolicy.projected(smallHistory, "next", schemaTokens = AiContextPolicy.DEFAULT_SCHEMA_TOKENS)
        val projectedZeroSchema = AiContextPolicy.projected(smallHistory, "next", schemaTokens = 0)
        // reportedInput already includes prior turn's system prompt and tool schemas.
        assertEquals(projectedZeroSchema, projectedDefault)
        assertTrue(projectedDefault < AiContextPolicy.COMPACT_AT)
        assertFalse(AiContextPolicy.needsCompact(smallHistory, "next", schemaTokens = AiContextPolicy.DEFAULT_SCHEMA_TOKENS))
    }
    @Test fun softThresholdCompactionFailureSilentlySkipsAndCoolsDownAcrossFollowUpTurns() = runBlocking {
        val cooldown = AiCompactionCooldown()
        var summaryCalls = 0
        val failingSummary = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            summaryCalls++; FakeAiConnection(code = 500, answer = "server error")
        })
        val softHistory = history(205000) // Above COMPACT_AT (200k), below INPUT_TOKENS (249k).
        assertTrue(AiContextPolicy.needsCompact(softHistory, "刚才的问题"))
        assertTrue(AiContextPolicy.withinHardLimits(softHistory, "刚才的问题"))

        val first = AiContextCompactor.prepareOrDegrade(softHistory, lines, "刚才的问题", failingSummary, cooldown = cooldown)
        assertSame(softHistory, first.history)
        assertEquals(AiCompactionDegradation.SKIPPED_SOFT, first.degraded)
        assertNotNull(first.diagnostic)
        assertEquals(1, summaryCalls)

        // Follow-up turn ("啥意思 我刚问你的问题呢") must skip compaction via cooldown and still answer normally.
        val followLines = lines + listOf(AiChatLine(true, "刚才的问题"), AiChatLine(false, "正常回答了"))
        val followHistory = AiProtocolHistory.checked(AiContextPolicy.lines(followLines), reportedInput = 207000)
        val second = AiContextCompactor.prepareOrDegrade(followHistory, followLines, "啥意思 我刚问你的问题呢", failingSummary, cooldown = cooldown)
        assertSame(followHistory, second.history)
        assertEquals(AiCompactionDegradation.SKIPPED_SOFT, second.degraded)
        assertEquals(1, summaryCalls) // Did not re-bill during cooldown.

        val answerCalls = mutableListOf<FakeAiConnection>()
        val budget = AiRequestBudget()
        val answerTransport = AiSafeTransport({ "fake-answer-key" }, { true }, budget, {
            FakeAiConnection(answer = aiAnswer("这就接着回答你的问题")).also(answerCalls::add)
        })
        val turn = AiProtocolTurn(second.history, followLines, "啥意思 我刚问你的问题呢", answerTransport)
        val answer = AiChatSession(data, turn, budget, Dispatchers.Unconfined).reply(followLines, "啥意思 我刚问你的问题呢")
        assertEquals("这就接着回答你的问题", turn.complete(answer).text)
        assertEquals(1, answerCalls.size)

        // After 3 full turns (+6 lines), cooldown expires and compaction is retried once.
        val laterLines = lines + List(6) { i -> AiChatLine(i % 2 == 0, "turn $i") }
        val laterHistory = AiProtocolHistory.checked(AiContextPolicy.lines(laterLines), reportedInput = 210000)
        val third = AiContextCompactor.prepareOrDegrade(laterHistory, laterLines, "later", failingSummary, cooldown = cooldown)
        assertEquals(AiCompactionDegradation.SKIPPED_SOFT, third.degraded)
        assertEquals(2, summaryCalls)
    }
    @Test fun hardLimitCompactionFailureSilentlyTrimsOldestTurnsLocallyAndAnswersWithoutDeadlock() = runBlocking {
        val turnLines = listOf(
            AiChatLine(true, "q1"), AiChatLine(false, "a1"),
            AiChatLine(true, "q2"), AiChatLine(false, "a2"),
            AiChatLine(true, "q3"), AiChatLine(false, "a3"),
        )
        val raw = AiContextPolicy.lines(turnLines).toMutableList()
        // Make turn 1 oversized so total history exceeds INPUT_TOKENS (hard limit).
        raw[1] = buildJsonObject { put("role", "assistant"); put("content", "a1"); put("reasoning_content", "r".repeat(450000)) }
        val overHard = AiProtocolHistory.checked(raw)
        assertFalse(AiContextPolicy.withinHardLimits(overHard, "next"))

        var summaryCalls = 0
        val failingSummary = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            summaryCalls++; FakeAiConnection(code = 502, answer = "bad gateway")
        })
        var checkpointed: AiProtocolHistory? = null
        val outcome = AiContextCompactor.prepareOrDegrade(overHard, turnLines, "next", failingSummary) {
            checkpointed = it; true
        }
        assertEquals(1, summaryCalls)
        assertEquals(AiCompactionDegradation.LOCAL_TRIM, outcome.degraded)
        assertNotNull(outcome.diagnostic)
        assertSame(outcome.history, checkpointed)
        assertEquals(2, outcome.history.coveredLines) // Only dropped turn 1, preserved turns 2 & 3!
        assertEquals(4, outcome.history.messages.size)
        assertTrue(outcome.history.summary!!.contains(AiContextCompactor.LOCAL_TRIM_MARKER))
        assertTrue(AiContextPolicy.matches(outcome.history, turnLines))
        assertTrue(AiContextPolicy.withinHardLimits(outcome.history, "next"))

        // Persisted session round-trips cleanly with full visible history intact.
        val encoded = AiSessionCodec.encode(AiSession("00000000-0000-0000-0000-000000000000", turnLines, outcome.history, "", AiUsageSnapshot()))
        val restored = AiSessionCodec.decode(encoded)
        assertEquals(6, restored.lines.size)
        assertEquals(2, restored.protocol.coveredLines)

        // Main answer proceeds cleanly without deadlock.
        val budget = AiRequestBudget()
        val answerTransport = AiSafeTransport({ "fake-answer-key" }, { true }, budget, { FakeAiConnection(answer = aiAnswer("继续回答")) })
        val turn = AiProtocolTurn(outcome.history, turnLines, "next", answerTransport)
        val answer = AiChatSession(data, turn, budget, Dispatchers.Unconfined).reply(turnLines.drop(outcome.history.coveredLines), "next")
        assertEquals("继续回答", turn.complete(answer).text)
    }
    @Test fun authAndRateLimitDuringCompactionPropagateInsteadOfSwallowing() = runBlocking {
        val original = history(205000)
        for ((status, expected) in listOf(401 to AiProblem.AUTH, 403 to AiProblem.AUTH, 402 to AiProblem.RATE_LIMIT, 429 to AiProblem.RATE_LIMIT)) {
            val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
                FakeAiConnection(code = status, answer = "provider error")
            })
            val failure = runCatching {
                AiContextCompactor.prepareOrDegrade(original, lines, "next", transport)
            }.exceptionOrNull() as AiFailure
            assertEquals("HTTP $status must propagate $expected", expected, failure.problem)
        }
    }
    @Test fun singleOversizedNewInputStillFailsWithContextLimitOnLocalTrim() = runBlocking {
        val failingSummary = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            FakeAiConnection(code = 500, answer = "error")
        })
        val failure = runCatching {
            AiContextCompactor.prepareOrDegrade(history(), lines, "中".repeat(255000), failingSummary)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.CONTEXT_LIMIT, failure.problem)
    }
    @Test fun progressiveSummarySlimmingDropsOldestTurnsWhenAllToolsStillExceedBudget() = runBlocking {
        val bigLines = listOf(
            AiChatLine(true, "中".repeat(150000)), AiChatLine(false, "old reply 1"),
            AiChatLine(true, "中".repeat(120000)), AiChatLine(false, "old reply 2"),
            AiChatLine(true, "recent q"), AiChatLine(false, "recent a"),
        )
        val original = AiProtocolHistory.checked(AiContextPolicy.lines(bigLines))
        val calls = mutableListOf<FakeAiConnection>()
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            FakeAiConnection(answer = aiAnswer("Compressed recent old turns.")).also(calls::add)
        })
        val compacted = AiContextCompactor.compact(original, bigLines, "next", transport)
        assertEquals(1, calls.size)
        assertEquals(4, compacted.coveredLines)
        assertEquals(2, compacted.messages.size)
        val sent = calls.single().sent.toString("UTF-8")
        assertTrue(sent.contains("Oldest raw turns were omitted"))
        assertTrue(sent.contains("old reply 2"))
        assertTrue(AiContextPolicy.matches(compacted, bigLines))
    }
    @Test fun recentToolTransactionIsRetainedExactly() = runBlocking {
        val call = buildJsonObject { put("role", "assistant"); put("content", JsonNull); put("reasoning_content", "PRIVATE_REASON")
            put("tool_calls", buildJsonArray { add(buildJsonObject { put("id", "c"); put("type", "function"); put("function", buildJsonObject { put("name", "current_status"); put("arguments", "{}") }) }) }) }
        val result = buildJsonObject { put("role", "tool"); put("content", "{}") ; put("tool_call_id", "c") }
        val messages = AiContextPolicy.lines(lines).let { it.take(3) + call + result + it.last() }
        val original = AiProtocolHistory.checked(messages, reportedInput = 200000)
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), { FakeAiConnection(answer = aiAnswer("old facts")) })
        val compacted = AiContextCompactor.compact(original, lines, "next", transport)
        assertEquals(messages.drop(2), compacted.messages)
        assertEquals("PRIVATE_REASON", compacted.messages[1]["reasoning_content"]?.jsonPrimitive?.content)
    }
    @Test fun truncatedTextAndToolsStopBeforeDispatchAndSurvivePersistence() = runBlocking {
        val root = Json.parseToJsonElement(aiAnswer("safe partial")).jsonObject
        val choice = root.getValue("choices").jsonArray.first().jsonObject
        val message = JsonObject(choice.getValue("message").jsonObject + ("reasoning_content" to JsonPrimitive("PRIVATE_REASON")) +
            ("tool_calls" to buildJsonArray { add(buildJsonObject { put("id", "unfinished"); put("type", "function"); put("function", buildJsonObject { put("name", "current_status"); put("arguments", "{") }) }) }))
        val response = JsonObject(root + ("choices" to JsonArray(listOf(JsonObject(choice + ("message" to message) + ("finish_reason" to JsonPrimitive("length"))))))).toString()
        var calls = 0
        val budget = AiRequestBudget()
        val safe = AiSafeTransport({ "fake-length-key" }, { true }, budget, { calls++; FakeAiConnection(answer = response) })
        val turn = AiProtocolTurn(AiProtocolHistory.empty(), emptyList(), "question", safe)
        val failure = runCatching { AiChatSession(data, turn, budget, Dispatchers.Unconfined).reply(emptyList(), "question") }.exceptionOrNull() as AiPartialCompletion
        assertEquals(1, calls); assertTrue(failure.reply.text.startsWith("safe partial")); assertTrue(failure.reply.text.contains("Incomplete response"))
        assertFalse(failure.reply.text.contains("PRIVATE_REASON")); assertFalse(failure.toString().contains("safe partial"))
        assertFalse(failure.reply.history.messages.last().containsKey("tool_calls"))
        val restored = AiSessionCodec.decode(AiSessionCodec.encode(AiSession("00000000-0000-0000-0000-000000000000",
            listOf(AiChatLine(true, "question"), AiChatLine(false, failure.reply.text)), failure.reply.history, "draft", AiUsageSnapshot())))
        assertEquals(failure.reply.text, restored.lines.last().text); assertEquals("draft", restored.draft)
        val nextCalls = mutableListOf<FakeAiConnection>()
        val nextBudget = AiRequestBudget()
        val nextTransport = AiSafeTransport({ "fake-next-key" }, { true }, nextBudget, { FakeAiConnection(answer = aiAnswer("done")).also(nextCalls::add) })
        val nextTurn = AiProtocolTurn(restored.protocol, restored.lines, "continue", nextTransport)
        val answer = AiChatSession(data, nextTurn, nextBudget, Dispatchers.Unconfined).reply(restored.lines, "continue")
        assertEquals("done", nextTurn.complete(answer).text)
        val replay = Json.parseToJsonElement(nextCalls.single().sent.toString("UTF-8")).jsonObject.getValue("messages").jsonArray[2].jsonObject
        assertEquals("PRIVATE_REASON", replay["reasoning_content"]?.jsonPrimitive?.content)
        assertFalse(replay.containsKey("tool_calls"))
    }
    @Test fun compactedSessionRoundTripsAndLegacySchemaStillLoads() {
        val compacted = AiProtocolHistory.checked(AiContextPolicy.lines(lines.drop(2)), summary = "old facts", coveredLines = 2)
        val state = AiSession("00000000-0000-0000-0000-000000000000", lines, compacted, "draft", AiUsageSnapshot())
        val restored = AiSessionCodec.decode(AiSessionCodec.encode(state))
        assertEquals(lines, restored.lines); assertEquals("old facts", restored.protocol.summary); assertEquals(2, restored.protocol.coveredLines)
        val original = AiSession(state.epoch, lines, history(), "draft", AiUsageSnapshot())
        val json = Json.parseToJsonElement(AiSessionCodec.encode(original).toString(Charsets.UTF_8)).jsonObject
        val legacy = JsonObject((json - "context" - "draftAttachments" - "model" - "inactive" - "ocr" - "hoyiScreenshotSourceId") + ("schema" to JsonPrimitive(1)) + ("lines" to JsonArray(json.getValue("lines").jsonArray.map { JsonObject(it.jsonObject - "attachments" - "curveCards") }))).toString().toByteArray()
        assertEquals(lines, AiSessionCodec.decode(legacy).lines)
        val mismatch = JsonObject(json + ("context" to buildJsonObject { put("summary", "bad"); put("coveredLines", 2); put("reportedInput", JsonNull); put("reportedOutput", 0) }))
        assertTrue(runCatching { AiSessionCodec.decode(mismatch.toString().toByteArray()) }.isFailure)
    }
    @Test fun oversizedNewInputNeverPaysForFutileCompaction() = runBlocking {
        var calls = 0
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), { calls++; FakeAiConnection(answer = aiAnswer("summary")) })
        val large = "中".repeat(195000)
        val h = history()
        assertSame(h, AiContextCompactor.compact(h, lines, large, transport))
        assertEquals(0, calls)
        val error = runCatching { AiContextCompactor.compact(h, lines, "中".repeat(255000), transport) }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.CONTEXT_LIMIT, error.problem); assertEquals(0, calls)
        val bigRecentLines = lines.take(2) + AiChatLine(true, "中".repeat(100000)) + lines.last()
        val bigRecent = AiProtocolHistory.checked(AiContextPolicy.lines(bigRecentLines))
        assertSame(bigRecent, AiContextCompactor.compact(bigRecent, bigRecentLines, "中".repeat(100000), transport))
        assertEquals(0, calls)
    }

    @Test fun checkpointSurvivesFailedAnswerAndRestoreDoesNotRepeatPaidSummary() = runBlocking {
        var calls = 0
        var saved: ByteArray? = null
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), { calls++; FakeAiConnection(answer = aiAnswer("old facts")) })
        val h = AiContextCompactor.prepare(history(200000), lines, "next", transport) { compacted ->
            saved = AiSessionCodec.encode(AiSession("00000000-0000-0000-0000-000000000000", lines, compacted, "next", AiUsageSnapshot()))
            true
        }
        val budget = AiRequestBudget()
        val failed = AiSafeTransport({ "fake-answer-key" }, { true }, budget, { FakeAiConnection(401, "private") })
        val turn = AiProtocolTurn(h, lines, "next", failed)
        assertTrue(runCatching { AiChatSession(data, turn, budget, Dispatchers.Unconfined).reply(lines.drop(h.coveredLines), "next") }.isFailure)
        val recovered = AiSessionCodec.decode(saved!!)
        assertEquals(lines, recovered.lines); assertEquals("next", recovered.draft)
        AiContextCompactor.prepare(recovered.protocol, recovered.lines, recovered.draft, transport) { error("Must not checkpoint again") }
        assertEquals(1, calls)
        val error = runCatching { AiContextCompactor.prepare(history(200000), lines, "next", transport) { false } }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.STORAGE_LIMIT, error.problem)
    }

    @Test fun providerUsageNeverLowersFullLocalProtocolBudget() {
        val large = listOf(msg("user", "q"), JsonObject(msg("assistant", "answer") +
            ("reasoning_content" to JsonPrimitive("r".repeat(385000)))))
        val local = AiProtocolHistory.checked(large)
        val reportedSmall = AiProtocolHistory.checked(large, reportedInput = 1, reportedOutput = 1)
        assertEquals(AiContextPolicy.projected(local, "next"), AiContextPolicy.projected(reportedSmall, "next"))
        assertTrue(AiContextPolicy.needsCompact(reportedSmall, "next"))
        val high = AiProtocolHistory.checked(large, reportedInput = 250000)
        assertTrue(AiContextPolicy.projected(high, "next") > AiContextPolicy.projected(local, "next"))
        assertEquals(262144, AiContextPolicy.INPUT_TOKENS + AiContextPolicy.OUTPUT_TOKENS + AiContextPolicy.TOOL_RESERVE_TOKENS)
    }

    @Test fun schemaCrossingEstimatedThresholdTriggersOneSafeCompaction() = runBlocking {
        val visible = listOf(AiChatLine(true, "x".repeat(370000)), AiChatLine(false, "old")) + lines.takeLast(2)
        val original = AiProtocolHistory.checked(AiContextPolicy.lines(visible), reportedInput = 1)
        val schema = AiContextPolicy.COMPACT_AT - AiContextPolicy.projected(original, "next", schemaTokens = 0)
        assertTrue(schema > 0)
        assertFalse(AiContextPolicy.needsCompact(original, "next", schemaTokens = schema - 1))
        assertTrue(AiContextPolicy.needsCompact(original, "next", schemaTokens = schema))
        var calls = 0
        val safe = AiSafeTransport({ "fake-schema-key" }, { true }, AiRequestBudget(), {
            calls++; FakeAiConnection(answer = aiAnswer("Old facts; pending writes remain unconfirmed."))
        })
        val compacted = AiContextCompactor.compact(original, visible, "next", safe, schemaTokens = schema)
        assertEquals(1, calls); assertEquals(original.messages.drop(2), compacted.messages)
        assertEquals(4, visible.size); assertTrue(AiContextPolicy.matches(compacted, visible))
    }

    @Test fun registrySchemaBudgetCoversActualSdkToolsWithoutExecutingThem() = runBlocking {
        val calls = mutableListOf<FakeAiConnection>(); val budget = AiRequestBudget()
        val transport = AiSafeTransport({ "fake-schema-key" }, { true }, budget, { FakeAiConnection(answer = aiAnswer("answer")).also(calls::add) })
        val session = AiChatSession(data, transport, budget, Dispatchers.Unconfined)
        val schema = session.toolSchemaTokens()
        assertTrue(calls.isEmpty()); assertTrue(schema > 2048); assertTrue(schema <= AiContextPolicy.DEFAULT_SCHEMA_TOKENS)
        session.reply(emptyList(), "question")
        val root = Json.parseToJsonElement(calls.single().sent.toString("UTF-8")).jsonObject
        val actual = AiContextPolicy.estimateJson(root.getValue("tools"))
        assertTrue(schema >= actual)
        assertEquals(24, root.getValue("tools").jsonArray.size)
    }

    @Test fun singleHeavyToolTurnCompactsAllHistoryInsteadOfContextLimit() = runBlocking {
        val turnLines = listOf(AiChatLine(true, "Review cup 1", completionShotId = "shot-1"), AiChatLine(false, "Cup 1 looked balanced."))
        val toolCall = buildJsonObject {
            put("role", "assistant"); put("content", JsonNull); put("reasoning_content", "PRIVATE_REASON")
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("id", "c1"); put("type", "function")
                    put("function", buildJsonObject { put("name", "extraction_samples"); put("arguments", "{\"shotId\":\"shot-1\"}") })
                })
            })
        }
        val hugeToolPayload = "{\"status\":\"available\",\"items\":[" +
            List(1500) { "{\"elapsedMs\":$it,\"pressureBar\":9.0,\"machineFlowMlPerSecond\":1.8,\"waterMl\":20.0,\"temperatureC\":93.0,\"scaleWeightGrams\":15.0,\"estimatedScaleFlowGramsPerSecond\":1.5,\"brewing\":true,\"statusBits\":1,\"beverageWeightGrams\":15.0,\"beverageWeightSource\":\"CONFIRMED\",\"beverageSegmentId\":1}" }.joinToString(",") +
            "]}"
        val toolResult = buildJsonObject { put("role", "tool"); put("content", hugeToolPayload); put("tool_call_id", "c1") }
        val messages = listOf(AiContextPolicy.lines(turnLines).first(), toolCall, toolResult, AiContextPolicy.lines(turnLines).last())
        val original = AiProtocolHistory.checked(messages)
        val nextPrompt = AiChatLine(true, "Review cup 2", completionShotId = "shot-2").wireText
        assertTrue(AiContextPolicy.needsCompact(original, nextPrompt))

        val calls = mutableListOf<FakeAiConnection>()
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            FakeAiConnection(answer = aiAnswer("Cup 1 summary: balanced 9 bar extraction.")).also(calls::add)
        })
        val compacted = AiContextCompactor.compact(original, turnLines, nextPrompt, transport)
        assertEquals(1, calls.size)
        assertEquals(2, compacted.coveredLines)
        assertTrue(compacted.messages.isEmpty())
        assertTrue(AiContextPolicy.matches(compacted, turnLines))
        assertTrue(AiContextPolicy.projected(compacted, nextPrompt) < AiContextPolicy.COMPACT_AT)

        val turnCalls = mutableListOf<FakeAiConnection>()
        val budget = AiRequestBudget()
        val nextTransport = AiSafeTransport({ "fake-next-key" }, { true }, budget, {
            FakeAiConnection(answer = aiAnswer("Cup 2 looks great.")).also(turnCalls::add)
        })
        val turn = AiProtocolTurn(compacted, turnLines, nextPrompt, nextTransport)
        val answer = AiChatSession(data, turn, budget, Dispatchers.Unconfined).reply(turnLines.drop(compacted.coveredLines), nextPrompt)
        assertEquals("Cup 2 looks great.", turn.complete(answer).text)
        assertEquals(1, turnCalls.size)
    }

    @Test fun multiTurnWithOversizedRecentToolJsonFallsBackToSummaryWithoutCompactionFailure() = runBlocking {
        val turnLines = listOf(
            AiChatLine(true, "earlier question"), AiChatLine(false, "earlier answer"),
            AiChatLine(true, "Review cup 2", completionShotId = "shot-2"), AiChatLine(false, "Cup 2 peaked at 9.2 bar."),
        )
        val toolCall = buildJsonObject {
            put("role", "assistant"); put("content", JsonNull)
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("id", "c2"); put("type", "function")
                    put("function", buildJsonObject { put("name", "extraction_samples"); put("arguments", "{\"shotId\":\"shot-2\"}") })
                })
            })
        }
        // Raw JSON with heavy escaping that would exceed the 256K summary budget if embedded verbatim.
        val oversizedToolPayload = "{\"items\":[" + List(1900) { "{\"elapsedMs\":$it,\"pressureBar\":9.2,\"machineFlowMlPerSecond\":1.9,\"waterMl\":30.0,\"temperatureC\":93.1,\"scaleWeightGrams\":25.0,\"estimatedScaleFlowGramsPerSecond\":1.6,\"brewing\":true,\"statusBits\":1,\"beverageWeightGrams\":25.0,\"beverageWeightSource\":\"CONFIRMED\",\"beverageSegmentId\":1}" }.joinToString(",") + "]}"
        val toolResult = buildJsonObject { put("role", "tool"); put("content", oversizedToolPayload); put("tool_call_id", "c2") }
        val rawLines = AiContextPolicy.lines(turnLines)
        val messages = rawLines.take(3) + toolCall + toolResult + rawLines.last()
        val original = AiProtocolHistory.checked(messages)
        val calls = mutableListOf<FakeAiConnection>()
        val transport = AiSafeTransport({ "fake-summary-key" }, { true }, AiRequestBudget(), {
            FakeAiConnection(answer = aiAnswer("Earlier discussion and Cup 2 peaked at 9.2 bar.")).also(calls::add)
        })
        val compacted = AiContextCompactor.compact(original, turnLines, "Review cup 3", transport)
        assertEquals(1, calls.size)
        assertEquals(4, compacted.coveredLines)
        assertTrue(compacted.messages.isEmpty())
        assertTrue(AiContextPolicy.matches(compacted, turnLines))
        val sentSummary = calls.single().sent.toString("UTF-8")
        assertTrue(sentSummary.contains("omitted from compaction input"))
        assertTrue(sentSummary.contains("Cup 2 peaked at 9.2 bar."))
    }

}
