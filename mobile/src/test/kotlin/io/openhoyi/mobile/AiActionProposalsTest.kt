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

        // Second distinct domain (sequence) is allowed in the same turn.
        val validSeq = JSONObject().put("operation", "create").put("sequence", autoPourSequenceJson("Follow-up")).toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeSequence(validSeq, epoch))

        // Additional distinct proposal cards in the same turn are allowed up to MAX_CARDS_PER_TURN (6).
        for (i in 3..AiActionCard.MAX_CARDS_PER_TURN) {
            val extraBean = JSONObject().put("operation", "create_bean_batch").put("beanName", "Extra $i").put("initialGrams", 200).toString()
            assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(extraBean, epoch))
        }
        val overflowBean = JSONObject().put("operation", "create_bean_batch").put("beanName", "Overflow").put("initialGrams", 200).toString()
        assertEquals(AiCurveProposalStatus.REQUIRES_CANCEL, coordinator.proposeBean(overflowBean, epoch))

        val cards = coordinator.snapshot(epoch)
        assertEquals(AiActionCard.MAX_CARDS_PER_TURN, cards.size)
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
            originCurrent = { true },
        )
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

    @Test fun reviewProposalTreatsBlankStringsAsOmittedToPreserveNotes() {
        val shot = BrewJournal.Entry(
            BrewJournal.Observation("shot-7", "factory-v3-001", 1_700_000_000_000L, 1_700_000_030_000L, 30_000L, "ENDED", null, 3600, 30),
            BrewJournal.Notes(beanId = "bean-1", beanName = "Guji", doseMg = 18_000L, grind = "C40 16", taste = "Sweet peach", nextAdjustment = "Keep"),
        )
        val coordinator = AiActionProposalCoordinator(findShot = { id -> shot.takeIf { it.observation.id == id } })

        // Passing only blank strings makes no change -> rejected instead of wiping notes.
        val onlyBlanks = JSONObject().put("shotId", "shot-7").put("grind", "").put("taste", "   ").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeReview(onlyBlanks, epoch))

        // Blank fields alongside a real change preserve the original notes.
        val partialWithBlanks = JSONObject()
            .put("shotId", "shot-7")
            .put("grind", "")
            .put("taste", "   ")
            .put("nextAdjustment", "Grind 1 click finer")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeReview(partialWithBlanks, epoch))
        val proposal = requireNotNull(coordinator.snapshot(epoch).single().reviewProposal())
        assertEquals("C40 16", proposal.after.grind)
        assertEquals("Sweet peach", proposal.after.taste)
        assertEquals("Grind 1 click finer", proposal.after.nextAdjustment)
    }

    @Test fun saveTimeDraftGuardsBlockStaleEditsAndDuplicateCommits() {
        // 1. SequenceDraft saveFromEditor blocks concurrent drift & replay.
        var seqRaw: String? = null
        val store = CurveSequenceStore(object : CurveSequenceStore.Storage {
            override fun read(): String? = seqRaw
            override fun write(value: String) { seqRaw = value }
        })
        val seqId = CurveSequenceDocument.newId()
        val v1 = CurveSequenceDocument.decode(autoPourSequenceJson("V1").put("id", seqId).toString())
        val v2 = CurveSequenceDocument.decode(autoPourSequenceJson("V2").put("id", seqId).toString())
        store.save(v1)
        var seqCommitted = 0
        val seqDraft = AiActionEditorDrafts.SequenceDraft(
            AiActionCard.SequenceProposal("replace", null, v1, v2),
            store,
            store.revision,
            originCurrent = { true },
            onCommitted = { seqCommitted++ },
        )
        assertNotNull(seqDraft.saveFromEditor(v2, store))
        assertEquals(1, seqCommitted)
        assertFalse(seqDraft.available())
        assertNull(seqDraft.saveFromEditor(v2, store)) // Replay blocked.

        // Concurrent external edit before Save -> saveFromEditor returns null without overwriting.
        val v3 = CurveSequenceDocument.decode(autoPourSequenceJson("V3").put("id", seqId).toString())
        val external = CurveSequenceDocument.decode(autoPourSequenceJson("External").put("id", seqId).toString())
        val staleSeqDraft = AiActionEditorDrafts.SequenceDraft(
            AiActionCard.SequenceProposal("replace", null, v2, v3),
            store,
            store.revision,
            originCurrent = { true },
        )
        store.save(external, v2)
        assertNull(staleSeqDraft.saveFromEditor(v3, store))
        assertEquals("External", store.find(seqId)?.name)

        // 2. ReviewDraft saveFromEditor blocks concurrent note drift & replay.
        var journalRaw: String? = null
        val journal = BrewJournal(object : BrewJournal.Storage {
            override fun read(): String? = journalRaw
            override fun write(value: String) { journalRaw = value }
        })
        val obs = BrewJournal.Observation("shot-1", "factory-v3-001", 1000L, 2000L, 1000L, "ENDED", null, 3600, 28)
        journal.observe(obs)
        val initialNotes = journal.find("shot-1")!!.notes
        val proposedNotes = initialNotes.copy(taste = "Sweet")
        var reviewCommitted = 0
        val reviewDraft = AiActionEditorDrafts.ReviewDraft(
            AiActionCard.BrewReviewProposal("shot-1", "factory-v3-001", 1000L, initialNotes, proposedNotes),
            journal,
            originCurrent = { true },
            onCommitted = { reviewCommitted++ },
        )
        // Simulate external manual note edit before Save.
        journal.edit("shot-1", initialNotes.copy(taste = "Manual edit"))
        assertFalse(reviewDraft.saveFromEditor(proposedNotes, journal))
        assertEquals(0, reviewCommitted)
        assertEquals("Manual edit", journal.find("shot-1")!!.notes.taste)

        // Fresh draft commits once and blocks replay.
        val freshBefore = journal.find("shot-1")!!.notes
        val freshAfter = freshBefore.copy(nextAdjustment = "Finer")
        val freshReviewDraft = AiActionEditorDrafts.ReviewDraft(
            AiActionCard.BrewReviewProposal("shot-1", "factory-v3-001", 1000L, freshBefore, freshAfter),
            journal,
            originCurrent = { true },
            onCommitted = { reviewCommitted++ },
        )
        assertTrue(freshReviewDraft.saveFromEditor(freshAfter, journal))
        assertEquals(1, reviewCommitted)
        assertFalse(freshReviewDraft.saveFromEditor(freshAfter, journal))

        // 3. BeanDraft enforces flavor baseline and single-use commit.
        var currentFlavor = "Jasmine"
        var beanCommitted = 0
        val beanDraft = AiActionEditorDrafts.BeanDraft(
            AiActionCard.BeanProposal("add_batch_to_bean", "bean-1", "Guji", 250_000L, "Jasmine · Peach", null, null, null, previousFlavor = "Jasmine"),
            beanExists = { it == "bean-1" },
            originCurrent = { true },
            currentFlavor = { currentFlavor },
            onCommitted = { beanCommitted++ },
        )
        assertTrue(beanDraft.available())
        currentFlavor = "User manual flavor"
        assertFalse(beanDraft.available())
        assertFalse(beanDraft.commit { })
        assertEquals(0, beanCommitted)

        currentFlavor = "Jasmine"
        var writes = 0
        assertTrue(beanDraft.commit { writes++ })
        assertEquals(1, writes)
        assertEquals(1, beanCommitted)
        assertFalse(beanDraft.commit { writes++ })
        assertEquals(1, writes)
    }

    @Test fun largeMultiStepCustomGroupReplaceFitsWithinActionCardBudget() {
        fun stepJson(index: Int): JSONObject {
            val curve = CustomCurveDocument(
                id = "draft-${UUID.randomUUID()}",
                name = "Step $index Pour",
                temperatureC = 92,
                targetHundredthsGram = 0,
                controlMode = CustomCurveDocument.ControlMode.FLOW,
                stages = listOf(CustomCurveDocument.Stage(30, 300), CustomCurveDocument.Stage(25, 250)),
                totalWaterLimitMl = 55,
                configuration = CustomCurveDocument.Configuration(
                    pressureLogic = false,
                    variableFlowLogic = true,
                    firstSegmentFlowMode = true,
                    preinfusionSeconds = 0,
                    firstDurationSeconds = 5,
                    compensationHundredthsGram = 0,
                    inactiveStages = listOf(CustomCurveDocument.Stage(0, 0), CustomCurveDocument.Stage(0, 0)),
                ),
            )
            return JSONObject()
                .put("sourceCurveId", JSONObject.NULL)
                .put("stepName", "Step $index Pour")
                .put("curve", JSONObject(curve.encode()))
                .put("repeatCount", 1)
                .put("restAfterSeconds", 20)
        }
        val steps = org.json.JSONArray((1..10).map { stepJson(it) })
        val seqObj = JSONObject()
            .put("schema", 1)
            .put("kind", CurveSequenceDocument.KIND)
            .put("name", "Ten Step Custom Group")
            .put("targetHundredthsGram", 0)
            .put("mode", "custom-group")
            .put("brewNote", "Multi-stage low pressure experiment")
            .put("customGroup", JSONObject().put("groupRepeatCount", 1).put("steps", steps))
        val seqId = CurveSequenceDocument.newId()
        val beforeDoc = CurveSequenceDocument.decode(JSONObject(seqObj.toString()).put("id", seqId).toString())
        val coordinator = AiActionProposalCoordinator(findUserSequence = { id -> beforeDoc.takeIf { it.id == id } })
        val replaceArgs = JSONObject()
            .put("operation", "replace")
            .put("targetId", seqId)
            .put("sequence", JSONObject(seqObj.toString()).put("name", "Ten Step Custom Group V2"))
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeSequence(replaceArgs, epoch))
        val card = coordinator.snapshot(epoch).single()
        val roundTripped = AiActionCard.decode(card.encode())
        assertEquals(card, roundTripped)
        assertEquals(10, roundTripped.sequenceProposal()!!.after.customGroup!!.steps.size)
    }

    @Test fun brewReviewPreservesRatingAndTimestampRoundTripsAndStampsNotesUpdatedAtMsOnSave() {
        var journalRaw: String? = null
        var nowMs = 1_766_500_000_000L
        val journal = BrewJournal(
            storage = object : BrewJournal.Storage {
                override fun read(): String? = journalRaw
                override fun write(value: String) { journalRaw = value }
            },
            clock = { nowMs },
        )
        val obs = BrewJournal.Observation("shot-v5", "factory-v3-001", 1_766_400_000_000L, 1_766_400_028_000L, 28_000L, "ENDED", null, 3600, 28)
        journal.observe(obs)
        journal.editUserNotes("shot-v5", BrewJournal.Notes(taste = "花香", rating = 5), nowMs = 1_766_450_000_000L)
        val beforeEntry = requireNotNull(journal.find("shot-v5"))
        assertEquals(5, beforeEntry.notes.rating)
        assertEquals(1_766_450_000_000L, beforeEntry.notes.notesUpdatedAtMs)

        val coordinator = AiActionProposalCoordinator(findShot = { id -> journal.find(id) })

        // Reject out-of-tier / out-of-range ratings
        for (bad in listOf(0, 2, 4, 6)) {
            val badJson = JSONObject().put("shotId", "shot-v5").put("rating", bad).toString()
            assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeReview(badJson, epoch))
        }

        // Omitting rating preserves before.rating and before.notesUpdatedAtMs
        val keepRatingJson = JSONObject().put("shotId", "shot-v5").put("nextAdjustment", "细 1 格").toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeReview(keepRatingJson, epoch))
        val keepCard = AiActionCard.decode(coordinator.snapshot(epoch).single().encode())
        val keepProposal = requireNotNull(keepCard.reviewProposal())
        assertEquals(beforeEntry.notes, keepProposal.before)
        assertEquals(5, keepProposal.after.rating)
        assertEquals(1_766_450_000_000L, keepProposal.after.notesUpdatedAtMs)

        // Draft must be available (P0 regression: before must match current journal notes with rating + notesUpdatedAtMs)
        val draftKeep = AiActionEditorDrafts.ReviewDraft(keepProposal, journal, originCurrent = { true })
        assertTrue("ReviewDraft with rating+notesUpdatedAtMs must be available", draftKeep.available())
        nowMs = 1_766_550_000_000L
        assertTrue(draftKeep.saveFromEditor(keepProposal.after, journal))
        val afterKeep = requireNotNull(journal.find("shot-v5")).notes
        assertEquals(5, afterKeep.rating)
        assertEquals("细 1 格", afterKeep.nextAdjustment)
        assertEquals(1_766_550_000_000L, afterKeep.notesUpdatedAtMs)

        // Updating rating explicitly (5 -> 3) works and stamps new notesUpdatedAtMs
        coordinator.cancel()
        val updateRatingJson = JSONObject().put("shotId", "shot-v5").put("rating", 3).toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeReview(updateRatingJson, epoch))
        val ratingCard = AiActionCard.decode(coordinator.snapshot(epoch).single().encode())
        val ratingProposal = requireNotNull(ratingCard.reviewProposal())
        assertEquals(3, ratingProposal.after.rating)
        val draftRating = AiActionEditorDrafts.ReviewDraft(ratingProposal, journal, originCurrent = { true })
        assertTrue(draftRating.available())
        nowMs = 1_766_600_000_000L
        assertTrue(draftRating.saveFromEditor(ratingProposal.after, journal))
        val afterRating = requireNotNull(journal.find("shot-v5")).notes
        assertEquals(3, afterRating.rating)
        assertEquals(1_766_600_000_000L, afterRating.notesUpdatedAtMs)
    }

    @Test fun beanV3CreateAddBatchAndEditProfileValidateBoundsAndConcurrencyBaseline() {
        val bean = Bean("bean-v3", "Ethiopia Worka")
        val batch = io.openhoyi.bean.BeanBatch("batch-v3", bean, 250_000L, roastedOn = java.time.LocalDate.of(2026, 12, 1))
        var currentBeanMeta = BeanMetadataStore.Metadata(
            displayName = "沃卡水洗",
            flavorNotes = "茉莉 · 白桃",
            roaster = "治光师",
            country = "埃塞俄比亚",
            roastLevel = "浅烘",
            restDays = 7,
            peakDays = 30,
        )
        var currentBatchMeta = BeanMetadataStore.BatchMetadata(
            lotCode = "LOT-01",
            priceCents = 12_800L,
            currency = "CNY",
            storageStatus = BeanMetadataStore.STATUS_STOCK,
        )
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> bean.takeIf { it.id == id } },
            beanFlavor = { id -> if (id == bean.id) currentBeanMeta.flavorNotes else null },
            findBatch = { id -> batch.takeIf { it.id == id } },
            beanMetadata = { id -> if (id == bean.id) currentBeanMeta else BeanMetadataStore.Metadata() },
            batchMetadata = { id -> if (id == batch.id) currentBatchMeta else BeanMetadataStore.BatchMetadata() },
        )

        // 1. Create bean with rich v3 fields + priceYuan
        val v3Create = JSONObject()
            .put("operation", "create_bean_batch")
            .put("beanName", "巴拿马 翡翠庄园 红标瑰夏")
            .put("initialGrams", 100)
            .put("roastedOn", "2026-12-10")
            .put("flavorNotes", "佛手柑 · 茉莉花 · 蜂蜜")
            .put("roaster", "April")
            .put("country", "Panama")
            .put("region", "Boquete")
            .put("farm", "Hacienda La Esmeralda")
            .put("process", "Washed")
            .put("variety", "Gesha")
            .put("altitude", "1800m")
            .put("roastLevel", "浅烘")
            .put("agtron", 75)
            .put("restDays", 10)
            .put("peakDays", 45)
            .put("brewStyle", "hand")
            .put("defaultDoseGrams", 15.0)
            .put("rating", 5)
            .put("brewNotes", "92°C 三段注水\n甜感突出")
            .put("lotCode", "ES-26-09")
            .put("priceYuan", 298.5)
            .put("storageStatus", "transit")
            .put("remark", "双十二预售")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(v3Create, epoch))
        val createCard = AiActionCard.decode(coordinator.snapshot(epoch).single().encode())
        val cp = requireNotNull(createCard.beanProposal())
        assertEquals(AiActionCard.Kind.BEAN_CREATE, createCard.kind)
        assertEquals("April", cp.roaster)
        assertEquals("HAND", cp.brewStyle)
        assertEquals("TRANSIT", cp.storageStatus)
        assertEquals(29_850L, cp.priceCents)
        assertEquals("CNY", cp.currency)
        assertEquals(15_000L, cp.defaultDoseMg)
        assertEquals(75, cp.agtron)
        assertTrue(cp.hasV3RoastFields())
        assertTrue(cp.hasV3OriginFields())
        assertTrue(cp.hasV3TastingFields())

        // 2. Reject invalid v3 boundaries
        coordinator.cancel()
        val invalidPayloads = listOf(
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("agtron", 0),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("agtron", 151),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("restDays", 181),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("peakDays", 366),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("rating", 6),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("brewStyle", "MOKA"),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("storageStatus", "BROKEN"),
            JSONObject().put("operation", "create_bean_batch").put("beanName", "X").put("initialGrams", 100).put("priceYuan", 100).put("priceCents", 9900),
        )
        invalidPayloads.forEach { bad ->
            assertEquals("Expected reject for $bad", AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBean(bad.toString(), epoch))
        }

        // 3. edit_bean_batch rejects no-op and unknown batchId
        val noOpEdit = JSONObject().put("operation", "edit_bean_batch").put("batchId", "batch-v3").put("roaster", "治光师").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBean(noOpEdit, epoch))
        val unknownEdit = JSONObject().put("operation", "edit_bean_batch").put("batchId", "missing").put("roaster", "Sey").toString()
        assertEquals(AiCurveProposalStatus.INVALID_ARGUMENTS, coordinator.proposeBean(unknownEdit, epoch))

        // 4. Valid edit_bean_batch preserves omitted fields and enforces baseline concurrency guard
        val validEdit = JSONObject()
            .put("operation", "edit_bean_batch")
            .put("batchId", "batch-v3")
            .put("agtron", 72)
            .put("storageStatus", "CHILLED")
            .put("roastedOn", "2026-12-03")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(validEdit, epoch))
        val editCard = AiActionCard.decode(coordinator.snapshot(epoch).single().encode())
        assertEquals(AiActionCard.Kind.BEAN_EDIT, editCard.kind)
        val ep = requireNotNull(editCard.beanProposal())
        assertEquals("batch-v3", ep.batchId)
        assertEquals("沃卡水洗", ep.beanName) // preserved
        assertEquals("治光师", ep.roaster) // preserved
        assertEquals(72, ep.agtron) // updated
        assertEquals("CHILLED", ep.storageStatus) // updated
        assertEquals("2026-12-03", ep.roastedOn) // updated

        val editDraft = AiActionEditorDrafts.BeanDraft(
            proposal = ep,
            beanExists = { it == bean.id },
            originCurrent = { true },
            currentEditSnapshot = { id ->
                batch.takeIf { it.id == id }?.let { AiActionCard.BeanEditSnapshot.from(it, currentBeanMeta, currentBatchMeta) }
            },
        )
        assertTrue(editDraft.available())
        // Concurrent mutation invalidates draft
        currentBeanMeta = currentBeanMeta.copy(roaster = "Manual Change")
        assertFalse(editDraft.available())
        assertFalse(editDraft.commit { })
    }

    @Test fun beanDefaultCurveProposalSupportsBindUnbindBaselineConcurrencyAndLegacyDecode() {
        val bean = Bean("bean-curve", "Ethiopia Guji")
        val batch = io.openhoyi.bean.BeanBatch("batch-curve", bean, 200_000L, roastedOn = java.time.LocalDate.of(2026, 12, 5))
        var currentBeanMeta = BeanMetadataStore.Metadata(
            displayName = "古吉 水洗",
            defaultCurveId = "factory-v3-035",
        )
        val currentBatchMeta = BeanMetadataStore.BatchMetadata()
        val localCurveId = "draft-22222222-2222-2222-2222-222222222222"
        val curves = mapOf(
            "factory-v3-035" to "浅烘花香SOE",
            localCurveId to "自建浅烘",
        )
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> bean.takeIf { it.id == id } },
            findBatch = { id -> batch.takeIf { it.id == id } },
            beanMetadata = { id -> if (id == bean.id) currentBeanMeta else BeanMetadataStore.Metadata() },
            batchMetadata = { id -> if (id == batch.id) currentBatchMeta else BeanMetadataStore.BatchMetadata() },
            resolveBindableCurve = { id -> curves[id] },
        )

        // 1. Propose rebinding to local custom curve
        val rebindJson = JSONObject()
            .put("operation", "edit_bean_batch")
            .put("batchId", batch.id)
            .put("defaultCurveId", localCurveId)
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(rebindJson, epoch))
        val rebindCard = AiActionCard.decode(coordinator.snapshot(epoch).single().encode())
        val rebindProposal = requireNotNull(rebindCard.beanProposal())
        assertEquals("factory-v3-035", rebindProposal.editBaseline?.defaultCurveId)
        assertEquals(localCurveId, rebindProposal.defaultCurveId)

        val draft = AiActionEditorDrafts.BeanDraft(
            proposal = rebindProposal,
            beanExists = { it == bean.id },
            originCurrent = { true },
            currentEditSnapshot = { id ->
                batch.takeIf { it.id == id }?.let { AiActionCard.BeanEditSnapshot.from(it, currentBeanMeta, currentBatchMeta) }
            },
        )
        assertTrue(draft.available())
        // Concurrent defaultCurveId change invalidates the staged edit draft
        currentBeanMeta = currentBeanMeta.copy(defaultCurveId = "")
        assertFalse(draft.available())

        // 2. Editing another field while bean has a stale/deleted curve ID preserves it without failing validation
        coordinator.cancel()
        currentBeanMeta = currentBeanMeta.copy(defaultCurveId = "draft-99999999-9999-9999-9999-999999999999")
        val editOtherJson = JSONObject()
            .put("operation", "edit_bean_batch")
            .put("batchId", batch.id)
            .put("roaster", "Sey")
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(editOtherJson, epoch))
        val preserved = requireNotNull(AiActionCard.decode(coordinator.snapshot(epoch).single().encode()).beanProposal())
        assertEquals("draft-99999999-9999-9999-9999-999999999999", preserved.defaultCurveId)
        assertEquals("Sey", preserved.roaster)

        // 3. Unbinding a stale/deleted curve ID via null succeeds
        coordinator.cancel()
        val clearStaleJson = JSONObject()
            .put("operation", "edit_bean_batch")
            .put("batchId", batch.id)
            .put("defaultCurveId", JSONObject.NULL)
            .toString()
        assertEquals(AiCurveProposalStatus.AWAITING_EDITOR, coordinator.proposeBean(clearStaleJson, epoch))
        val cleared = requireNotNull(AiActionCard.decode(coordinator.snapshot(epoch).single().encode()).beanProposal())
        assertEquals("", cleared.defaultCurveId)
        assertEquals("draft-99999999-9999-9999-9999-999999999999", cleared.editBaseline?.defaultCurveId)

        // 4. Backward compatibility: legacy card without defaultCurveId key still decodes cleanly
        val legacyCard = AiActionCard.bean(
            AiActionCard.BeanProposal(
                operation = "edit_bean_batch",
                beanId = bean.id,
                beanName = "古吉 水洗",
                initialMg = null,
                flavorNotes = null,
                purchasedOn = null,
                roastedOn = "2026-12-05",
                openedOn = null,
                batchId = batch.id,
                roaster = "April",
                editBaseline = AiActionCard.BeanEditSnapshot(beanName = "古吉 水洗", roastedOn = "2026-12-05"),
            ),
        )
        val encodedLegacy = legacyCard.encode()
        assertFalse(encodedLegacy.getString("payload").contains("defaultCurveId"))
        assertFalse(encodedLegacy.getString("baseline").contains("defaultCurveId"))
        val decodedLegacy = AiActionCard.decode(encodedLegacy)
        assertEquals(legacyCard, decodedLegacy)
        assertNull(decodedLegacy.beanProposal()?.defaultCurveId)
        assertEquals("", decodedLegacy.beanProposal()?.editBaseline?.defaultCurveId)
    }

    @Test fun koogSessionDispatchesBeanInventoryStorageStatusAndBeanDetail() = runBlocking {
        val dispatched = mutableListOf<String>()
        val data = object : AiReadOnlyData {
            override fun currentStatus() = "{}"
            override fun curves(query: String, offset: Int, limit: Int) = "{}"
            override fun history(curveId: String?, offset: Int, limit: Int) = "{}"
            override fun beansFiltered(query: String, includeEmpty: Boolean, storageStatus: String?, offset: Int, limit: Int): String {
                dispatched += "beansFiltered:$query:$storageStatus"
                return "{\"status\":\"available\",\"items\":[],\"dataOnly\":true}"
            }
            override fun beanDetail(batchId: String): String {
                dispatched += "beanDetail:$batchId"
                return "{\"status\":\"available\",\"bean\":{\"batchId\":\"$batchId\"},\"dataOnly\":true}"
            }
        }
        val toolTemplate = """{"id":"fake","system_fingerprint":"fake","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call1","type":"function","function":{"name":"NAME","arguments":ARGS}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
        fun call(name: String, args: JsonObject, id: String) = toolTemplate
            .replace("call1", id).replace("NAME", name).replace("ARGS", JsonPrimitive(args.toString()).toString())
        val answerJson = """{"id":"fake","system_fingerprint":"fake","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[{"index":0,"message":{"role":"assistant","content":"Checked."},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""

        val calls = CopyOnWriteArrayList<FakeAiConnection>()
        val budget = AiRequestBudget()
        val answers = listOf(
            call("bean_inventory", buildJsonObject { put("storageStatus", "FROZEN") }, "c1"),
            call("bean_detail", buildJsonObject { put("id", "batch-42") }, "c2"),
            answerJson,
        )
        val transport = AiSafeTransport({ "fake-test-only-key" }, { true }, budget, {
            FakeAiConnection(answer = answers[calls.size]).also(calls::add)
        })
        val session = AiChatSession(data = data, transport = transport, budget = budget, statusDispatcher = Dispatchers.Unconfined)
        assertEquals("Checked.", session.reply(emptyList(), "Check frozen beans and detail"))
        assertEquals(listOf("beansFiltered::FROZEN", "beanDetail:batch-42"), dispatched)
    }
}
