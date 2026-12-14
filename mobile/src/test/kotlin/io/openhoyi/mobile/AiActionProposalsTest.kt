package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class AiActionProposalsTest {
    private val epoch = AiCurveWriteCoordinator.Epoch("session-1:1", 7L)

    private fun autoPourSequenceJson(name: String = "Ethiopia Five Pour"): JSONObject = JSONObject()
        .put("schema", 1)
        .put("kind", CurveSequenceDocument.KIND)
        .put("name", name)
        .put("targetHundredthsGram", 0)
        .put("mode", "auto-pour")
        .put("brewNote", "Medium grind")
        .put("autoPour", JSONObject()
            .put("pours", 5)
            .put("waterPerPourMl", 45)
            .put("firstPourMl", JSONObject.NULL)
            .put("flowTenthsMlPerSecond", 40)
            .put("cycleEverySeconds", 30)
            .put("firstCycleSeconds", JSONObject.NULL)
            .put("startTemperatureC", 93)
            .put("laterTemperatureC", 90)
            .put("changeAtPour", 4)
            .put("doseTenthsGram", 150))

    @Test fun beanProposalsValidateInventoryOwnershipAndRejectBadInput() {
        val existing = Bean("bean-1", "Ethiopia Guji")
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> existing.takeIf { it.id == id } },
            beanFlavor = { id -> if (id == "bean-1") "Jasmine" else null },
        )

        val badDate = JSONObject()
            .put("operation", "create_bean_batch")
            .put("beanName", "Kenya AA")
            .put("initialGrams", 250)
            .put("roastedOn", "2026/11/01")
            .toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBean(badDate, epoch))

        val unknownBean = JSONObject()
            .put("operation", "add_batch_to_bean")
            .put("beanId", "invented-id")
            .put("initialGrams", 200)
            .toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBean(unknownBean, epoch))

        val noOpFlavor = JSONObject()
            .put("operation", "update_bean_flavor")
            .put("beanId", "bean-1")
            .put("flavorNotes", "Jasmine")
            .toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBean(noOpFlavor, epoch))

        val validBatch = JSONObject()
            .put("operation", "add_batch_to_bean")
            .put("beanId", "bean-1")
            .put("initialGrams", 225.5)
            .put("flavorNotes", "Jasmine · White Peach")
            .put("roastedOn", "2026-12-01")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(validBatch, epoch))
        // Duplicate domain in same turn requires cancel.
        assertEquals(AiCurveProposalStatus.REQUIRES_CANCEL, coordinator.proposeBean(validBatch, epoch))

        val card = coordinator.snapshot(epoch).single()
        assertEquals(AiActionCard.Kind.BEAN_ADD_BATCH, card.kind)
        val decoded = AiActionCard.decode(card.encode())
        assertEquals(card, decoded)
        val proposal = requireNotNull(decoded.beanProposal())
        assertEquals("Ethiopia Guji", proposal.beanName)
        assertEquals(225_500L, proposal.initialMg)
        assertEquals("Jasmine", proposal.previousFlavor)
        assertEquals("Jasmine · White Peach", proposal.flavorNotes)
    }

    @Test fun sequenceProposalsValidateStartPolicyAndPreserveBaselines() {
        val userId = CurveSequenceDocument.newId()
        val existingUser = CurveSequenceDocument.decode(autoPourSequenceJson("Old Pour").put("id", userId).toString())
        val preset = CurveSequenceDocument.decode(autoPourSequenceJson("Starter").put("id", "seq-preset-light-five-pour").toString())
        val coordinator = AiActionProposalCoordinator(
            findUserSequence = { id -> existingUser.takeIf { it.id == id } },
            findPresetSequence = { id -> preset.takeIf { it.id == id } },
        )

        val withEmbeddedId = JSONObject()
            .put("operation", "create")
            .put("sequence", autoPourSequenceJson().put("id", CurveSequenceDocument.newId()))
            .toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeSequence(withEmbeddedId, epoch))

        val validReplace = JSONObject()
            .put("operation", "replace")
            .put("targetId", userId)
            .put("sequence", autoPourSequenceJson("Adjusted Pour"))
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeSequence(validReplace, epoch))
        val replaceCard = coordinator.snapshot(epoch).single()
        assertEquals(AiActionCard.Kind.SEQUENCE_REPLACE, replaceCard.kind)
        assertEquals(existingUser, replaceCard.sequenceProposal()?.before)
        assertEquals("Adjusted Pour", replaceCard.sequenceProposal()?.after?.name)

        coordinator.cancel()
        val copyPreset = JSONObject()
            .put("operation", "copy_from_preset")
            .put("sourceId", "seq-preset-light-five-pour")
            .put("sequence", autoPourSequenceJson("My Copy"))
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeSequence(copyPreset, epoch))
        val copyCard = coordinator.snapshot(epoch).single()
        assertEquals(AiActionCard.Kind.SEQUENCE_COPY_PRESET, copyCard.kind)
        assertTrue(copyCard.sequenceProposal()!!.after.isUserEditable)
        assertEquals("seq-preset-light-five-pour", copyCard.sequenceProposal()!!.sourcePresetId)
    }

    @Test fun reviewProposalMergesNotesRespectsScopeAndCombinesWithSequenceUpToTwo() {
        val bean = Bean("bean-2", "Kenya SL28")
        val shot = BrewJournal.Entry(
            BrewJournal.Observation("shot-42", "factory-v3-001", 1_700_000_000_000L, 1_700_000_030_000L, 30_000L, "ENDED", null, 3600, 30),
            BrewJournal.Notes(beanId = "bean-1", beanName = "Old Bean", doseMg = 18_000L, grind = "C40 15", taste = "Sour"),
        )
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> bean.takeIf { it.id == id } },
            findShot = { id -> shot.takeIf { it.observation.id == id } },
            selectedHistoryId = "shot-42",
        )

        val wrongShot = JSONObject().put("shotId", "shot-99").put("taste", "Sweet").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeReview(wrongShot, epoch))

        val validReview = JSONObject()
            .put("shotId", "shot-42")
            .put("beanId", "bean-2")
            .put("taste", "Juicy blackcurrant")
            .put("nextAdjustment", "Raise temp 1C")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeReview(validReview, epoch))

        // Second distinct domain (sequence) is allowed in the same turn (cap = 2).
        val validSeq = JSONObject().put("operation", "create").put("sequence", autoPourSequenceJson("Follow-up")).toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeSequence(validSeq, epoch))

        // Third domain hits per-turn cap = 2.
        val validBean = JSONObject().put("operation", "create_bean_batch").put("beanName", "Third").put("initialGrams", 200).toString()
        assertEquals(AiCurveProposalStatus.REQUIRES_CANCEL, coordinator.proposeBean(validBean, epoch))

        val cards = coordinator.snapshot(epoch)
        assertEquals(2, cards.size)
        val review = requireNotNull(cards[0].reviewProposal())
        assertEquals("bean-2", review.after.beanId)
        assertEquals("Kenya SL28", review.after.beanName)
        assertEquals(18_000L, review.after.doseMg) // Unchanged field preserved.
        assertEquals("C40 15", review.after.grind) // Unchanged field preserved.
        assertEquals("Juicy blackcurrant", review.after.taste)
        assertEquals("Raise temp 1C", review.after.nextAdjustment)
    }

    @Test fun sessionCodecPersistsActionCardsInSchema9AndDetectsTampering() {
        val card = AiActionCard.bean(
            AiActionCard.BeanProposal("create_bean_batch", null, "Panama Geisha", 150_000L, "Bergamot", null, "2026-12-10", null),
        )
        val lines = listOf(
            AiChatLine(true, "Add this bean bag"),
            AiChatLine(false, "Ready to confirm.", actionCards = listOf(card)),
        )
        val protocol = AiProtocolHistory.checked(listOf(
            buildJsonObject { put("role", "user"); put("content", "Add this bean bag") },
            buildJsonObject { put("role", "assistant"); put("content", "Ready to confirm.") },
        ))
        val session = AiSession(UUID.randomUUID().toString(), lines, protocol, "", AiUsageSnapshot())
        val encoded = AiSessionCodec.encode(session)
        assertTrue(encoded.toString(Charsets.UTF_8).contains("\"schema\":9"))
        val decoded = AiSessionCodec.decode(encoded)
        assertEquals(listOf(card), decoded.lines[1].actionCards)

        val tampered = card.encode().put("fingerprint", "0".repeat(64))
        assertTrue(runCatching { AiActionCard.decode(tampered) }.isFailure)
    }

    @Test fun editorDraftsInvalidateWhenBaselineChanges() {
        var seqRaw: String? = null
        val store = CurveSequenceStore(object : CurveSequenceStore.Storage {
            override fun read(): String? = seqRaw
            override fun write(value: String) { seqRaw = value }
        })
        val userId = CurveSequenceDocument.newId()
        val original = CurveSequenceDocument.decode(autoPourSequenceJson("V1").put("id", userId).toString())
        store.save(original)
        val edited = CurveSequenceDocument.decode(autoPourSequenceJson("V2").put("id", userId).toString())
        val seqDraft = AiActionEditorDrafts.SequenceDraft(
            AiActionCard.SequenceProposal("replace", null, original, edited),
            store,
            store.revision,
        ) { true }
        val token = AiActionEditorDrafts.putSequence(seqDraft)
        assertTrue(AiActionEditorDrafts.getSequence(token)!!.available())
        // Mutating the store invalidates the staged draft.
        store.save(CurveSequenceDocument.decode(autoPourSequenceJson("Concurrent Edit").put("id", userId).toString()), original)
        assertFalse(AiActionEditorDrafts.getSequence(token)!!.available())
        AiActionEditorDrafts.removeSequence(token)
        assertNull(AiActionEditorDrafts.getSequence(token))
    }

    @Test fun koogSessionDispatchesNewReadAndProposalTools() = runBlocking {
        val dispatched = mutableListOf<String>()
        val data = object : AiReadOnlyData {
            override fun currentStatus() = "{}"
            override fun curves(query: String, offset: Int, limit: Int) = "{}"
            override fun history(curveId: String?, offset: Int, limit: Int) = "{}"
            override fun beans(query: String, includeEmpty: Boolean, offset: Int, limit: Int): String {
                dispatched += "beans:$query:$includeEmpty"
                return "{\"status\":\"available\",\"items\":[],\"dataOnly\":true}"
            }
            override fun machineContext(): String {
                dispatched += "machine_context"
                return "{\"status\":\"available\",\"dataOnly\":true}"
            }
        }
        val toolTemplate = """{"id":"fake","system_fingerprint":"fake","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call1","type":"function","function":{"name":"NAME","arguments":ARGS}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
        fun call(name: String, args: JsonObject, id: String) = toolTemplate
            .replace("call1", id).replace("NAME", name).replace("ARGS", JsonPrimitive(args.toString()).toString())
        val answerJson = """{"id":"fake","system_fingerprint":"fake","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[{"index":0,"message":{"role":"assistant","content":"All set."},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""

        val calls = CopyOnWriteArrayList<FakeAiConnection>()
        val budget = AiRequestBudget()
        val beanArgs = JSONObject().put("operation", "create_bean_batch").put("beanName", "Test Bean").put("initialGrams", 250).toString()
        val answers = listOf(
            call("bean_inventory", buildJsonObject { put("query", "gesha"); put("includeEmpty", true) }, "c1"),
            call("machine_context", buildJsonObject {}, "c2"),
            call("propose_bean_entry", buildJsonObject { put("proposal_json", beanArgs) }, "c3"),
            answerJson,
        )
        val transport = AiSafeTransport({ "fake-test-only-key" }, { true }, budget, {
            FakeAiConnection(answer = answers[calls.size]).also(calls::add)
        })
        val session = AiChatSession(
            data = data,
            transport = transport,
            budget = budget,
            statusDispatcher = Dispatchers.Unconfined,
            proposeBean = { dispatched += "propose_bean"; AiCurveProposalStatus.AWAITING_EDITOR },
        )
        assertEquals("All set.", session.reply(emptyList(), "Check beans and stage entry"))
        assertEquals(listOf("beans:gesha:true", "machine_context", "propose_bean"), dispatched)
    }
}
