package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryEventKind
import io.openhoyi.mcp.McpCallContext
import io.openhoyi.mcp.McpSchemaBuilder
import io.openhoyi.mcp.McpToolAnnotations
import io.openhoyi.mcp.McpToolDefinition
import io.openhoyi.mcp.McpToolResult
import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.mcp.OpenMcpScope
import io.openhoyi.protocol.CustomCurveStartPolicy
import io.openhoyi.protocol.CustomPressureStartPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

/**
 * Shared, Koog-free OpenHOYI domain tool registry.
 * Serves external MCP clients (Phase 1 read-only, Phase 2 proposals & audited writes, Phase 3 telemetry)
 * while reusing the same underlying read-only query, extraction sample, and proposal validation logic as HOYI.AI.
 */
internal class OpenHoyiToolRegistry(
    private val readOnlyDataProvider: () -> AiReadOnlyData,
    private val journalProvider: () -> BrewJournal,
    private val inventoryProvider: () -> BeanInventory,
    private val beanMetadataProvider: () -> BeanMetadataStore,
    private val beanPreparationProvider: () -> BeanPreparation,
    private val defaultBeanProvider: () -> DefaultBeanPreference? = { null },
    private val customCurvesProvider: () -> CustomCurveStore,
    private val curveSequencesProvider: () -> CurveSequenceStore,
    private val factoryCurveFinder: (String) -> CurveLibraryItem?,
    private val presetSequenceFinder: (String) -> CurveSequenceDocument?,
    private val shotReviewReader: (String) -> ShotReviewResult?,
    private val eventLog: OpenEventLog,
    private val proposalInbox: OpenMcpProposalInbox,
    private val auditLog: OpenMcpAuditLog,
    private val onBusinessEvent: (type: String, shotId: String?, proposalId: String?, summary: JSONObject) -> Unit,
    private val onInboxOrAuditChanged: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val deviceController: OpenMcpDeviceController = UnavailableOpenMcpDeviceController,
) {
    private val readAnnotations = McpToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
    private val proposeAnnotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false)
    private val writeAnnotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false)
    private val destructiveWriteAnnotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false, openWorldHint = false)
    private val disconnectAnnotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false)
    private val powerControlAnnotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false)

    fun allTools(): List<McpToolDefinition> = listOf(
        // ---- A. Device Status & Context (Read) ----
        toolCurrentStatus(),
        toolMachineContext(),
        // ---- B. Extraction History, Samples, Events & Reviews ----
        toolListExtractionHistory(),
        toolGetExtractionSamples(),
        toolGetShotAiReview(),
        toolListRecentEvents(),
        toolProposeBrewReview(),
        toolUpdateBrewReview(),
        // ---- C. Bean Inventory & Batches ----
        toolListBeans(),
        toolGetBeanDetail(),
        toolListBeanLedger(),
        toolProposeBeanEntry(),
        toolUpsertBeanBatch(),
        toolAdjustBeanStock(),
        toolSetPreparedDose(),
        toolSetDefaultBean(),
        toolDeleteBeanBatch(),
        // ---- D. Curves & Sequences ----
        toolListCurves(),
        toolGetCurveDocument(),
        toolListCurveSequences(),
        toolGetCurveSequenceDocument(),
        toolProposeCustomCurve(),
        toolProposeCurveSequence(),
        toolSaveCustomCurve(),
        toolSaveCurveSequence(),
        // ---- Proposal status ----
        toolGetProposalStatus(),
        // ---- E. Gated Device Disconnect & Coffee Sleep Control ----
        toolDisconnectDevice(),
        toolSleepCoffeeMachine(),
    )

    // =========================================================================
    // A. Device Status & Context
    // =========================================================================

    private fun toolCurrentStatus() = McpToolDefinition(
        name = "get_current_status",
        title = "Get Current Machine & Scale Status",
        description = "Read denoised connection status (connectionStatus: 'ready'/'asleep'/'offline'/'disconnected'/'unsupported'; connectionState: 'READY'/'ASLEEP'/'OFFLINE'/'DISCONNECTED'/'UNSUPPORTED'), sleepState ('awake'/'asleep'/'unknown') and asleep (true/false/null), telemetryFresh and telemetryAgeMs, observedMode ('idle'/'extraction'/'unknown'), brewing flag, brew/steam pressure (bar) and compensated temperature (°C), extraction flow (mL/s), water (mL), machineElapsedSeconds, structured machine alarms (alarmBits, alarmHex, alarmFresh, alarmAgeMs, alarmBlocking, alarms with English/Chinese messages, activeBlockingAlarms), and Bluetooth scale status, weight (g), flow (g/s), and batteryPercent. Returns unavailable if the mobile service snapshot is not active.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(),
        annotations = readAnnotations,
    ) { _, _ ->
        McpToolResult(readOnlyDataProvider().currentStatus())
    }

    private fun toolMachineContext() = McpToolDefinition(
        name = "get_machine_context",
        title = "Get Machine Target Settings & Preset Slots",
        description = "Read denoised machine connection status, target settings (brew/steam temperatures, heating, run/lever/water mode, standby, weekly sleep schedule, cup count), structured machine alarms (alarmBits, alarmHex, alarmFresh, alarmAgeMs, alarmBlocking, alarms, activeBlockingAlarms), and Home preset slots A-D. Check fresh=true before assuming settings reflect latest machine state.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(),
        annotations = readAnnotations,
    ) { _, _ ->
        McpToolResult(readOnlyDataProvider().machineContext())
    }

    // =========================================================================
    // B. Extraction History, Samples, Events & Reviews
    // =========================================================================

    private fun toolListExtractionHistory() = McpToolDefinition(
        name = "list_extraction_history",
        title = "List Extraction History",
        description = "Read bounded recent extraction summaries, review note summaries, rating, linked bean, and exact shotId selectors. Filter optionally by exact curveId, exact beanId, beanQuery substring, sinceMs (startedAt >= sinceMs), or updatedSinceMs (shot or notes updated >= updatedSinceMs). Call this first to obtain exact shotId values before calling get_extraction_samples. UNKNOWN status is not a confirmed ended extraction.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj {
            put("curveId", McpSchemaBuilder.string("Optional exact curve ID filter", maxLength = 80))
            put("beanId", McpSchemaBuilder.string("Optional exact bean ID filter from list_beans", maxLength = 80))
            put("beanQuery", McpSchemaBuilder.string("Optional case-insensitive bean name substring filter", maxLength = 100))
            put("sinceMs", McpSchemaBuilder.integer("Optional lower bound Unix epoch ms for shot start time", minimum = 0))
            put("updatedSinceMs", McpSchemaBuilder.integer("Optional lower bound Unix epoch ms for shot completion or review note update time", minimum = 0))
            put("offset", McpSchemaBuilder.integer("Page offset (0..500)", minimum = 0, maximum = 500))
            put("limit", McpSchemaBuilder.integer("Items per page (1..50, default 10)", minimum = 1, maximum = 50))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val curveId = optString(args, "curveId")
        val beanId = optString(args, "beanId")
        val beanQuery = optString(args, "beanQuery")
        val sinceMs = optLong(args, "sinceMs")
        val updatedSinceMs = optLong(args, "updatedSinceMs")
        val offset = optInt(args, "offset", 0)
        val limit = optInt(args, "limit", 10).coerceIn(1, 50)
        // AiReadOnlyQuery.page clamps limit to 10; if caller requested >10, page directly here via historyFiltered/page
        if (limit <= 10) {
            McpToolResult(
                readOnlyDataProvider().historyFiltered(
                    curveId = curveId,
                    beanId = beanId,
                    beanQuery = beanQuery,
                    offset = offset,
                    limit = limit,
                    sinceMs = sinceMs,
                    updatedSinceMs = updatedSinceMs,
                ),
            )
        } else {
            val entries = journalProvider().entries()
            val displayNames = beanMetadataProvider().all().mapValues { it.value.displayName }.filterValues { it.isNotBlank() }
            val query = beanQuery?.trim().orEmpty()
            fun resolvedName(n: BrewJournal.Notes): String? = n.beanId?.let { displayNames[it] } ?: n.beanName
            val filtered = entries.filter { e ->
                val obsTs = e.observation.endedAtMs ?: e.observation.startedAtMs
                val updTs = maxOf(obsTs, e.notes.notesUpdatedAtMs ?: 0L)
                (curveId == null || e.observation.curveId == curveId) &&
                    (beanId == null || e.notes.beanId == beanId) &&
                    (sinceMs == null || e.observation.startedAtMs >= sinceMs) &&
                    (updatedSinceMs == null || updTs >= updatedSinceMs) &&
                    (query.isEmpty() || resolvedName(e.notes)?.contains(query, true) == true || e.notes.beanName?.contains(query, true) == true)
            }
            val slice = filtered.drop(offset.coerceAtLeast(0)).take(limit)
            val rows = JSONArray()
            for (e in slice) {
                val n = e.notes
                rows.put(
                    JSONObject()
                        .put("shotId", e.observation.id)
                        .put("startedAtEpochMs", e.observation.startedAtMs)
                        .put("endedAtEpochMs", e.observation.endedAtMs ?: JSONObject.NULL)
                        .put("status", e.observation.status)
                        .put("curveId", e.observation.curveId)
                        .put("stopReason", AiReadOnlyQuery.safeStopReason(e.observation.reason) ?: JSONObject.NULL)
                        .put("observedDurationSeconds", e.observation.observedMachineElapsedSeconds?.takeUnless { e.observation.machineTimingInterrupted == true } ?: JSONObject.NULL)
                        .put("finalWeightGrams", e.observation.weightHundredthsGram?.div(100.0) ?: JSONObject.NULL)
                        .put("beanId", n.beanId ?: JSONObject.NULL)
                        .put("beanName", resolvedName(n) ?: JSONObject.NULL)
                        .put("doseGrams", n.doseMg?.div(1000.0) ?: JSONObject.NULL)
                        .put("grind", n.grind.ifBlank { null } ?: JSONObject.NULL)
                        .put("taste", n.taste.ifBlank { null } ?: JSONObject.NULL)
                        .put("nextAdjustment", n.nextAdjustment.ifBlank { null } ?: JSONObject.NULL)
                        .put("rating", n.rating ?: JSONObject.NULL)
                        .put("notesUpdatedAtMs", n.notesUpdatedAtMs ?: JSONObject.NULL),
                )
            }
            McpToolResult(
                JSONObject()
                    .put("status", "available")
                    .put("total", filtered.size)
                    .put("offset", offset)
                    .put("truncated", offset + slice.size < filtered.size)
                    .put("items", rows)
                    .toString(),
            )
        }
    }

    private fun toolGetExtractionSamples() = McpToolDefinition(
        name = "get_extraction_samples",
        title = "Get Saved Extraction Samples",
        description = "Read saved historical time-series samples for one exact shotId as columns+rows arrays, plus persisted stageMarkers ([{stageNumber, elapsedMs, summary}]) when available for advanced hot-switch shots. Includes elapsedMs, pressureBar, machineFlowMlPerSecond, waterMl, compensated temperatureC, scaleWeightGrams, estimatedScaleFlowGramsPerSecond, brewing, statusBits, beverageWeightGrams, beverageWeightSource, beverageSegmentId. Keep units/nulls/segments intact; do not connect beverageWeightGrams across beverageSegmentId.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(required = listOf("shotId")) {
            put("shotId", McpSchemaBuilder.string("Exact shotId obtained from list_extraction_history", maxLength = 64))
            put("offset", McpSchemaBuilder.integer("Sample row offset (0..2000)", minimum = 0, maximum = ShotSeries.MAX_POINTS.toLong()))
            put("limit", McpSchemaBuilder.integer("Sample rows per page (1..500)", minimum = 1, maximum = AiExtractionSamples.MAX_LIMIT.toLong()))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val shotId = reqString(args, "shotId", "Call list_extraction_history first to obtain a valid shotId.")
        val offset = optInt(args, "offset", 0)
        val limit = optInt(args, "limit", AiExtractionSamples.MAX_LIMIT)
        McpToolResult(readOnlyDataProvider().samples(shotId, offset, limit))
    }

    private fun toolGetShotAiReview() = McpToolDefinition(
        name = "get_shot_ai_review",
        title = "Get Built-in Automatic Shot AI Review",
        description = "Read the 3-line automatic AI extraction review stored locally for an exact shotId, if one was generated.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(required = listOf("shotId")) {
            put("shotId", McpSchemaBuilder.string("Exact shotId from list_extraction_history", maxLength = 64))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val shotId = reqString(args, "shotId", "Call list_extraction_history first to obtain a valid shotId.")
        if (!AiExtractionSamples.validId(shotId)) {
            return@McpToolDefinition errorResult("Invalid shotId '$shotId'. Call list_extraction_history first.")
        }
        val review = shotReviewReader(shotId)
        val json = if (review == null) {
            JSONObject().put("status", "not_found").put("shotId", shotId)
        } else {
            JSONObject()
                .put("status", review.status.name.lowercase())
                .put("shotId", shotId)
                .put("text", review.text ?: JSONObject.NULL)
        }
        McpToolResult(json.toString())
    }

    private fun toolListRecentEvents() = McpToolDefinition(
        name = "list_recent_events",
        title = "List Recent OpenHOYI Events",
        description = "Read sequenced business events (shot.completed, shot.updated, shot.reverted, proposal.resolved, device.online, device.offline, alarm.raised, alarm.cleared) after an optional sequence cursor sinceSeq. Useful alongside or as fallback to SSE openhoyi://events.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj {
            put("sinceSeq", McpSchemaBuilder.integer("Return events with seq > sinceSeq (default 0)", minimum = 0))
            put("limit", McpSchemaBuilder.integer("Maximum events to return (1..100, default 30)", minimum = 1, maximum = 100))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val sinceSeq = optLong(args, "sinceSeq") ?: 0L
        val limit = optInt(args, "limit", 30).coerceIn(1, 100)
        val events = eventLog.since(sinceSeq, limit)
        McpToolResult(
            JSONObject()
                .put("latestSeq", eventLog.latestSeq())
                .put("count", events.size)
                .put("events", JSONArray(events.map { it.toJson() }))
                .toString(),
        )
    }

    private fun toolProposeBrewReview() = McpToolDefinition(
        name = "propose_brew_review",
        title = "Propose Brew Review Draft (Requires App Confirmation)",
        description = "Queue a brew review/tasting note proposal for an exact shotId in the OpenHOYI Pending Proposals inbox. Never saves silently; user confirms in the native Brew Review editor. Rating uses 3-tier scale: 1 (unsatisfied), 3 (okay), 5 (satisfied), or null to clear.",
        requiredScope = OpenMcpScope.PROPOSE,
        inputSchema = brewReviewInputSchema(),
        annotations = proposeAnnotations,
    ) { args, ctx ->
        val card = buildValidatedReviewCard(args)
        val proposal = requireNotNull(card.reviewProposal())
        val entry = proposalInbox.enqueue(
            domain = OpenMcpProposalInbox.Domain.BREW_REVIEW,
            operation = "update_review",
            title = "Brew review: ${proposal.shotId.take(12)}",
            summary = buildReviewSummary(proposal.after),
            clientId = ctx.clientId,
            clientName = ctx.clientName,
            cardJson = card.encode().toString(),
        )
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.PROPOSE, "propose_brew_review", proposal.shotId, entry.summary, "queued")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "queued_for_review")
                .put("saved", false)
                .put("proposalId", entry.proposalId)
                .put("shotId", proposal.shotId)
                .toString(),
        )
    }

    private fun toolUpdateBrewReview() = McpToolDefinition(
        name = "update_brew_review",
        title = "Update Brew Review Notes & Rating",
        description = "Directly update an existing shot's grind, rating (1/3/5/null), curveExpectation, taste, nextAdjustment, beanId, or doseGrams in BrewJournal and refresh notesUpdatedAtMs for BeanShelf LWW sync. Requires write:notes scope.",
        requiredScope = OpenMcpScope.WRITE_NOTES,
        inputSchema = brewReviewInputSchema(),
        annotations = writeAnnotations,
    ) { args, ctx ->
        val card = buildValidatedReviewCard(args)
        val proposal = requireNotNull(card.reviewProposal())
        val now = clock()
        journalProvider().editUserNotes(proposal.shotId, proposal.after, now)
        val summaryText = buildReviewSummary(proposal.after)
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_NOTES, "update_brew_review", proposal.shotId, summaryText, "saved")
        onBusinessEvent(
            OpenMcpProtocol.EVENT_SHOT_UPDATED,
            proposal.shotId,
            null,
            JSONObject()
                .put("source", "mcp:${ctx.clientName}")
                .put("rating", proposal.after.rating ?: JSONObject.NULL)
                .put("grind", proposal.after.grind)
                .put("notesUpdatedAtMs", now),
        )
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "saved")
                .put("shotId", proposal.shotId)
                .put("notesUpdatedAtMs", now)
                .toString(),
        )
    }

    // =========================================================================
    // C. Bean Inventory & Batches
    // =========================================================================

    private fun toolListBeans() = McpToolDefinition(
        name = "list_beans",
        title = "List Bean Inventory",
        description = "Read bounded coffee bean batches (pinned first), remaining weight (g), storageStatus, effective roast/purchase/open dates, specialty v3 attributes, flavor notes, and active prepared dose. Default hides 0g, archived, TRANSIT, FROZEN, DONE batches; set includeEmpty=true or storageStatus to inspect them.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj {
            put("query", McpSchemaBuilder.string("Optional search by bean name, roaster, origin, process, variety, roastLevel, brewStyle, lotCode, flavor, notes or ID", maxLength = 100))
            put("includeEmpty", McpSchemaBuilder.boolean("False (default) shows in-hand STOCK/CHILLED batches with >0g; true includes empty/archived batches"))
            put("storageStatus", McpSchemaBuilder.string("Optional exact status filter", enum = listOf("STOCK", "CHILLED", "FROZEN", "TRANSIT", "DONE")))
            put("offset", McpSchemaBuilder.integer("Page offset (0..500)", minimum = 0, maximum = 500))
            put("limit", McpSchemaBuilder.integer("Items per page (1..10, default 10)", minimum = 1, maximum = 10))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val query = optString(args, "query").orEmpty()
        val includeEmpty = optBool(args, "includeEmpty", false)
        val storageStatus = optString(args, "storageStatus")
        val offset = optInt(args, "offset", 0)
        val limit = optInt(args, "limit", 10)
        val data = readOnlyDataProvider()
        val out = if (storageStatus == null) {
            data.beans(query, includeEmpty, offset, limit)
        } else {
            data.beansFiltered(query, includeEmpty, storageStatus, offset, limit)
        }
        McpToolResult(out)
    }

    private fun toolGetBeanDetail() = McpToolDefinition(
        name = "get_bean_detail",
        title = "Get Complete Bean Batch Archive Detail",
        description = "Read complete untruncated specialty coffee archive details (full brewNotes, remark, v3 origin/roast/phase/cost fields) for one exact batchId obtained from list_beans.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(required = listOf("batchId")) {
            put("batchId", McpSchemaBuilder.string("Exact batchId obtained from list_beans", maxLength = 80))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val batchId = optString(args, "batchId") ?: optString(args, "id")
            ?: return@McpToolDefinition errorResult("Missing batchId. Call list_beans first to get an exact batchId.")
        McpToolResult(readOnlyDataProvider().beanDetail(batchId))
    }

    private fun toolListBeanLedger() = McpToolDefinition(
        name = "list_bean_ledger",
        title = "List Bean Inventory Stock Ledger",
        description = "Read bounded coffee bean stock ledger events (ADD, CONSUME, ADJUST) in reverse chronological order, optionally filtered by batchId.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj {
            put("batchId", McpSchemaBuilder.string("Optional exact batchId filter from list_beans", maxLength = 80))
            put("offset", McpSchemaBuilder.integer("Page offset (0..500)", minimum = 0, maximum = 500))
            put("limit", McpSchemaBuilder.integer("Items per page (1..100, default 25)", minimum = 1, maximum = 100))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val batchId = optString(args, "batchId")
        val offset = optInt(args, "offset", 0).coerceAtLeast(0)
        val limit = optInt(args, "limit", 25).coerceIn(1, 100)
        val all = inventoryProvider().events().asReversed()
        val filtered = if (batchId == null) all else all.filter { it.batchId == batchId }
        val page = filtered.drop(offset).take(limit)
        val items = JSONArray()
        for (ev in page) {
            items.put(
                JSONObject()
                    .put("eventId", ev.eventId)
                    .put("batchId", ev.batchId)
                    .put("kind", ev.kind.name)
                    .put("deltaGrams", ev.deltaMg / 1000.0)
                    .put("balanceGrams", ev.balanceMg / 1000.0)
                    .put("reason", ev.reason ?: JSONObject.NULL)
                    .put("occurredAtEpochMs", ev.occurredAtEpochMs ?: JSONObject.NULL),
            )
        }
        McpToolResult(
            JSONObject()
                .put("status", "available")
                .put("total", filtered.size)
                .put("offset", offset)
                .put("truncated", offset + page.size < filtered.size)
                .put("items", items)
                .toString(),
        )
    }

    private fun toolProposeBeanEntry() = McpToolDefinition(
        name = "propose_bean_entry",
        title = "Propose Bean / Batch Entry Draft (Requires App Confirmation)",
        description = "Queue a bean creation, new batch addition, v3 batch edit, or flavor update proposal in the OpenHOYI Pending Proposals inbox. Supports all v3 specialty archive fields including degassing/peak window (restDays, peakDays), farm, altitude, agtron, lotCode, batch price/currency, and defaultCurveId binding/unbinding (factory-v3-*, local draft-*, seq-*, seq-preset-*; pass null to unbind, omit to keep existing). Never saves silently; user confirms in the native Bean Entry editor.",
        requiredScope = OpenMcpScope.PROPOSE,
        inputSchema = beanProposalInputSchema(),
        annotations = proposeAnnotations,
    ) { args, ctx ->
        val card = buildValidatedBeanCard(args)
        val proposal = requireNotNull(card.beanProposal())
        val entry = proposalInbox.enqueue(
            domain = OpenMcpProposalInbox.Domain.BEAN,
            operation = proposal.operation,
            title = "${proposal.operation}: ${proposal.beanName}",
            summary = buildBeanProposalSummary(proposal),
            clientId = ctx.clientId,
            clientName = ctx.clientName,
            cardJson = card.encode().toString(),
        )
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.PROPOSE, "propose_bean_entry", proposal.batchId ?: proposal.beanId ?: proposal.beanName, entry.summary, "queued")
        onInboxOrAuditChanged()
        val resultJson = JSONObject()
            .put("status", "queued_for_review")
            .put("saved", false)
            .put("proposalId", entry.proposalId)
            .put("operation", proposal.operation)
        if (proposal.operation != "update_bean_flavor") {
            val effectiveCurveId = when {
                proposal.defaultCurveId != null -> proposal.defaultCurveId.takeIf(String::isNotBlank)
                proposal.operation == "add_batch_to_bean" -> beanMetadataProvider().defaultCurveIdOf(proposal.beanId)
                else -> null
            }
            resultJson
                .put("defaultCurveId", effectiveCurveId ?: JSONObject.NULL)
                .put("defaultCurveName", effectiveCurveId?.let(::resolveBindableCurveName) ?: JSONObject.NULL)
        }
        McpToolResult(resultJson.toString())
    }

    private fun toolUpsertBeanBatch() = McpToolDefinition(
        name = "upsert_bean_batch",
        title = "Create or Update Coffee Bean Batch",
        description = "Directly create a new bean batch (create_bean_batch), add a new batch to an existing bean (add_batch_to_bean), edit an existing batch's v3 archive metadata (edit_bean_batch), or update flavor notes (update_bean_flavor). Supports all v3 specialty archive fields including degassing/peak window (restDays, peakDays), farm, altitude, agtron, lotCode, batch price/currency, and defaultCurveId binding/unbinding (factory-v3-*, local draft-*, seq-*, seq-preset-*; pass null to unbind, omit to keep existing). Uses BeanInventory and BeanMetadataStore domain APIs for full BeanShelf sync compatibility. Requires write:beans scope.",
        requiredScope = OpenMcpScope.WRITE_BEANS,
        inputSchema = beanProposalInputSchema(),
        annotations = writeAnnotations,
    ) { args, ctx ->
        val card = buildValidatedBeanCard(args)
        val proposal = requireNotNull(card.beanProposal())
        val inv = inventoryProvider()
        val meta = beanMetadataProvider()
        val now = clock()

        val resultJson = when (proposal.operation) {
            "create_bean_batch" -> {
                val beanId = "bean-${UUID.randomUUID()}"
                val batchId = "batch-${UUID.randomUUID()}"
                val eventId = "mcp-add-${UUID.randomUUID()}"
                val batch = BeanBatch(
                    id = batchId,
                    bean = Bean(beanId, proposal.beanName),
                    initialMg = requireNotNull(proposal.initialMg),
                    purchasedOn = proposal.purchasedOn?.let(LocalDate::parse),
                    roastedOn = proposal.roastedOn?.let(LocalDate::parse),
                    openedOn = proposal.openedOn?.let(LocalDate::parse),
                )
                inv.addBatch(eventId, batch, now)
                applyBeanProposalMetadata(meta, beanId, batchId, proposal, now)
                val savedCurveId = meta.defaultCurveIdOf(beanId)
                JSONObject()
                    .put("status", "saved")
                    .put("operation", proposal.operation)
                    .put("beanId", beanId)
                    .put("batchId", batchId)
                    .put("balanceGrams", batch.initialMg / 1000.0)
                    .put("defaultCurveId", savedCurveId ?: JSONObject.NULL)
                    .put("defaultCurveName", savedCurveId?.let(::resolveBindableCurveName) ?: JSONObject.NULL)
            }
            "add_batch_to_bean" -> {
                val beanId = requireNotNull(proposal.beanId)
                val existingBean = inv.batches()
                    .firstOrNull { it.batch.bean.id == beanId && !meta.isDeleted(it.batch.id) }
                    ?.batch?.bean
                    ?: throw IllegalArgumentException("Unknown beanId '$beanId'. Call list_beans first.")
                val batchId = "batch-${UUID.randomUUID()}"
                val eventId = "mcp-add-${UUID.randomUUID()}"
                val batch = BeanBatch(
                    id = batchId,
                    bean = existingBean,
                    initialMg = requireNotNull(proposal.initialMg),
                    purchasedOn = proposal.purchasedOn?.let(LocalDate::parse),
                    roastedOn = proposal.roastedOn?.let(LocalDate::parse),
                    openedOn = proposal.openedOn?.let(LocalDate::parse),
                )
                inv.addBatch(eventId, batch, now)
                applyBeanProposalMetadata(meta, beanId, batchId, proposal, now)
                val savedCurveId = meta.defaultCurveIdOf(beanId)
                JSONObject()
                    .put("status", "saved")
                    .put("operation", proposal.operation)
                    .put("beanId", beanId)
                    .put("batchId", batchId)
                    .put("balanceGrams", batch.initialMg / 1000.0)
                    .put("defaultCurveId", savedCurveId ?: JSONObject.NULL)
                    .put("defaultCurveName", savedCurveId?.let(::resolveBindableCurveName) ?: JSONObject.NULL)
            }
            "update_bean_flavor" -> {
                val beanId = requireNotNull(proposal.beanId)
                meta.setFlavor(beanId, proposal.flavorNotes.orEmpty(), now)
                JSONObject()
                    .put("status", "saved")
                    .put("operation", proposal.operation)
                    .put("beanId", beanId)
            }
            "edit_bean_batch" -> {
                val beanId = requireNotNull(proposal.beanId)
                val batchId = requireNotNull(proposal.batchId)
                require(!meta.isDeleted(batchId)) { "Batch '$batchId' is deleted" }
                meta.setDisplayName(beanId, proposal.beanName, now)
                applyBeanProposalMetadata(meta, beanId, batchId, proposal, now)
                meta.setRoastedOnOverride(batchId, proposal.roastedOn?.let(LocalDate::parse), now)
                meta.setOpenedOn(batchId, proposal.openedOn?.let(LocalDate::parse))
                val savedCurveId = meta.defaultCurveIdOf(beanId)
                JSONObject()
                    .put("status", "saved")
                    .put("operation", proposal.operation)
                    .put("beanId", beanId)
                    .put("batchId", batchId)
                    .put("defaultCurveId", savedCurveId ?: JSONObject.NULL)
                    .put("defaultCurveName", savedCurveId?.let(::resolveBindableCurveName) ?: JSONObject.NULL)
            }
            else -> throw IllegalArgumentException("Unsupported operation: ${proposal.operation}")
        }

        val targetId = resultJson.optString("batchId", resultJson.optString("beanId", proposal.beanName))
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_BEANS, "upsert_bean_batch", targetId, buildBeanProposalSummary(proposal), "saved")
        onInboxOrAuditChanged()
        McpToolResult(resultJson.toString())
    }

    private fun toolAdjustBeanStock() = McpToolDefinition(
        name = "adjust_bean_stock",
        title = "Adjust or Consume Bean Batch Stock",
        description = "Directly adjust (mode='adjust', positive or negative deltaGrams) or consume (mode='consume', positive amountGrams) stock on an exact batchId via BeanInventory's idempotent ledger. Rejects operations that would make balance negative. Requires write:beans scope.",
        requiredScope = OpenMcpScope.WRITE_BEANS,
        inputSchema = McpSchemaBuilder.obj(required = listOf("batchId", "mode")) {
            put("batchId", McpSchemaBuilder.string("Exact batchId from list_beans", maxLength = 80))
            put("mode", McpSchemaBuilder.string("Ledger operation kind", enum = listOf("adjust", "consume")))
            put("deltaGrams", McpSchemaBuilder.number("For mode='adjust': non-zero grams change (positive adds, negative deducts)", minimum = -100000.0, maximum = 100000.0))
            put("amountGrams", McpSchemaBuilder.number("For mode='consume': positive grams consumed", minimum = 0.01, maximum = 100000.0))
            put("reason", McpSchemaBuilder.string("Required for mode='adjust': human-readable reason (e.g. scale recalibration)", maxLength = 300))
            put("clientRequestId", McpSchemaBuilder.string("Optional idempotency key to prevent duplicate adjustments on retries", maxLength = 80))
        },
        annotations = destructiveWriteAnnotations,
    ) { args, ctx ->
        val batchId = reqString(args, "batchId", "Call list_beans first to get an exact batchId.")
        val mode = reqString(args, "mode", "mode must be 'adjust' or 'consume'.")
        val reqId = optString(args, "clientRequestId")
            ?.filter { it.isLetterOrDigit() || it in setOf('-', '_', ':') }
            ?.take(80)
            ?.ifBlank { null }
        val eventId = if (reqId != null) "mcp-$mode:$reqId" else "mcp-$mode:${UUID.randomUUID()}"
        val inv = inventoryProvider()
        val meta = beanMetadataProvider()
        require(!meta.isDeleted(batchId)) { "Batch '$batchId' is deleted" }
        val now = clock()
        val event = when (mode) {
            "consume" -> {
                if (!args.has("amountGrams") || args.isNull("amountGrams")) {
                    throw IllegalArgumentException("amountGrams is required when mode='consume'")
                }
                val mg = parseSignedGramsToMg(args.get("amountGrams"), 100_000.0)
                require(mg > 0L) { "amountGrams must be > 0" }
                inv.consume(eventId, batchId, mg, now)
            }
            "adjust" -> {
                if (!args.has("deltaGrams") || args.isNull("deltaGrams")) {
                    throw IllegalArgumentException("deltaGrams is required when mode='adjust'")
                }
                val mg = parseSignedGramsToMg(args.get("deltaGrams"), 100_000.0)
                require(mg != 0L) { "deltaGrams must be non-zero" }
                val reason = optString(args, "reason")?.trim().orEmpty().ifEmpty { "MCP adjust (${ctx.clientName})" }
                inv.adjust(eventId, batchId, mg, reason, now)
            }
            else -> throw IllegalArgumentException("mode must be 'adjust' or 'consume'")
        }
        val summary = "$mode ${event.deltaMg / 1000.0}g -> balance ${event.balanceMg / 1000.0}g"
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_BEANS, "adjust_bean_stock", batchId, summary, "saved")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "saved")
                .put("eventId", event.eventId)
                .put("batchId", event.batchId)
                .put("deltaGrams", event.deltaMg / 1000.0)
                .put("balanceGrams", event.balanceMg / 1000.0)
                .toString(),
        )
    }

    private fun toolSetPreparedDose() = McpToolDefinition(
        name = "set_prepared_dose",
        title = "Set or Clear Active Prepared Bean Dose",
        description = "Prepare a coffee bean batch and dose (grams) for the next extraction (deferred deduction on real brew completion), or clear the current preparation when clear=true. Requires write:beans scope.",
        requiredScope = OpenMcpScope.WRITE_BEANS,
        inputSchema = McpSchemaBuilder.obj {
            put("clear", McpSchemaBuilder.boolean("Set true to cancel/clear the active prepared dose"))
            put("batchId", McpSchemaBuilder.string("Exact batchId from list_beans (required when clear is false/omitted)", maxLength = 80))
            put("doseGrams", McpSchemaBuilder.number("Dose weight in grams (e.g. 18.0, required when clear is false/omitted)", minimum = 0.1, maximum = 500.0))
        },
        annotations = writeAnnotations,
    ) { args, ctx ->
        val clear = optBool(args, "clear", false)
        val prep = beanPreparationProvider()
        if (clear) {
            prep.cancel()
            auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_BEANS, "set_prepared_dose", "prepared", "cleared prepared dose", "saved")
            onInboxOrAuditChanged()
            return@McpToolDefinition McpToolResult(JSONObject().put("status", "cleared").toString())
        }
        val batchId = reqString(args, "batchId", "Call list_beans first to get an exact batchId.")
        if (!args.has("doseGrams") || args.isNull("doseGrams")) {
            throw IllegalArgumentException("doseGrams is required unless clear=true")
        }
        val mg = parseSignedGramsToMg(args.get("doseGrams"), 500.0)
        require(mg > 0L) { "doseGrams must be > 0" }
        val inv = inventoryProvider()
        val meta = beanMetadataProvider()
        val batchBalance = inv.batches().firstOrNull { it.batch.id == batchId && !meta.isDeleted(it.batch.id) }
            ?: throw IllegalArgumentException("Unknown batchId '$batchId'. Call list_beans first.")
        val bean = batchBalance.batch.bean
        val displayName = meta.metadataOf(bean.id).displayName.ifBlank { bean.name }
        val dose = prep.prepare(
            eventId = "mcp-prep-${UUID.randomUUID()}",
            batchId = batchId,
            beanId = bean.id,
            beanName = displayName,
            amountMg = mg,
            inventory = inv,
        )
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_BEANS, "set_prepared_dose", batchId, "$displayName ${mg / 1000.0}g", "saved")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "prepared")
                .put("batchId", dose.batchId)
                .put("beanId", dose.beanId)
                .put("beanName", dose.beanName)
                .put("doseGrams", dose.amountMg / 1000.0)
                .toString(),
        )
    }

    private fun toolSetDefaultBean() = McpToolDefinition(
        name = "set_default_bean",
        title = "Set or Clear Default Brew Bean",
        description = "Set the default coffee bean (and optional preferredBatchId and default doseGrams) used automatically for upcoming extractions, or clear the default bean when clear=true. Requires write:beans scope.",
        requiredScope = OpenMcpScope.WRITE_BEANS,
        inputSchema = McpSchemaBuilder.obj {
            put("clear", McpSchemaBuilder.boolean("Set true to clear the current default bean"))
            put("beanId", McpSchemaBuilder.string("Exact beanId from list_beans (required unless clear=true or batchId is provided)", maxLength = 80))
            put("batchId", McpSchemaBuilder.string("Optional exact preferred batchId from list_beans", maxLength = 80))
            put("doseGrams", McpSchemaBuilder.number("Optional default dose weight in grams (0.1..500)", minimum = 0.1, maximum = 500.0))
        },
        annotations = writeAnnotations,
    ) { args, ctx ->
        val defaultBean = defaultBeanProvider()
            ?: return@McpToolDefinition errorResult("Default bean preference is unavailable on this server.")
        val clear = optBool(args, "clear", false)
        if (clear) {
            BeanLifecycleOps.clearDefaultBean(defaultBean)
            auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_BEANS, "set_default_bean", "default", "cleared default bean", "saved")
            onInboxOrAuditChanged()
            return@McpToolDefinition McpToolResult(JSONObject().put("status", "cleared").toString())
        }
        val inv = inventoryProvider()
        val meta = beanMetadataProvider()
        val batchId = optString(args, "batchId")
        val resolvedBeanId = optString(args, "beanId") ?: batchId?.let { bid ->
            inv.batches().firstOrNull { it.batch.id == bid && !meta.isDeleted(it.batch.id) }?.batch?.bean?.id
        } ?: throw IllegalArgumentException("Provide beanId or batchId from list_beans, or set clear=true.")
        val doseMg = if (args.has("doseGrams") && !args.isNull("doseGrams")) {
            parseSignedGramsToMg(args.get("doseGrams"), 500.0).also { require(it > 0L) { "doseGrams must be > 0" } }
        } else null
        BeanLifecycleOps.setDefaultBean(
            beanId = resolvedBeanId,
            preferredBatchId = batchId,
            explicitDoseMg = doseMg,
            inventory = inv,
            metadata = meta,
            defaultBean = defaultBean,
            clock = clock,
        )
        val saved = defaultBean.current()
        auditLog.record(
            ctx.clientId,
            ctx.clientName,
            OpenMcpScope.WRITE_BEANS,
            "set_default_bean",
            resolvedBeanId,
            "beanId=$resolvedBeanId batchId=${saved?.preferredBatchId ?: "auto"}",
            "saved",
        )
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "saved")
                .put("beanId", saved?.beanId ?: resolvedBeanId)
                .put("preferredBatchId", saved?.preferredBatchId ?: JSONObject.NULL)
                .put("defaultDoseGrams", meta.metadataOf(resolvedBeanId).defaultDoseMg?.div(1000.0) ?: JSONObject.NULL)
                .toString(),
        )
    }

    private fun toolDeleteBeanBatch() = McpToolDefinition(
        name = "delete_bean_batch",
        title = "Soft-Delete Coffee Bean Batch(es)",
        description = "Soft-delete 1..20 explicit bean batches by batchId/batchIds (sets deleted=true, archived=true, storageStatus=DONE while preserving the append-only stock ledger and historical brew links). Refuses batches claimed by an active extraction, cancels deferred preparations on deleted batches, and rolls over or clears the default bean if affected. Requires write:beans scope.",
        requiredScope = OpenMcpScope.WRITE_BEANS,
        inputSchema = McpSchemaBuilder.obj {
            put("batchId", McpSchemaBuilder.string("Single exact batchId from list_beans", maxLength = 80))
            put(
                "batchIds",
                JSONObject()
                    .put("type", "array")
                    .put("description", "1..20 explicit exact batchIds from list_beans")
                    .put("minItems", 1)
                    .put("maxItems", 20)
                    .put("items", McpSchemaBuilder.string("Exact batchId from list_beans", maxLength = 80)),
            )
        },
        annotations = destructiveWriteAnnotations,
    ) { args, ctx ->
        val ids = linkedSetOf<String>()
        optString(args, "batchId")?.let(ids::add)
        if (args.has("batchIds") && !args.isNull("batchIds")) {
            val arr = args.optJSONArray("batchIds")
                ?: throw IllegalArgumentException("batchIds must be a JSON array of strings")
            for (i in 0 until arr.length()) {
                val raw = arr.get(i)
                require(raw is String && raw.isNotBlank()) { "batchIds[$i] must be a non-empty string" }
                ids += raw.trim()
            }
        }
        require(ids.size in 1..AiActionCardV2.MAX_LIFECYCLE_ITEMS) {
            "Provide 1..${AiActionCardV2.MAX_LIFECYCLE_ITEMS} explicit batchIds from list_beans"
        }
        val inv = inventoryProvider()
        val meta = beanMetadataProvider()
        val prep = beanPreparationProvider()
        val undo = BeanLifecycleOps.softDeleteBatches(
            batchIds = ids.toList(),
            inventory = inv,
            metadata = meta,
            preparation = prep,
            defaultBean = defaultBeanProvider(),
            clock = clock,
        )
        auditLog.record(
            ctx.clientId,
            ctx.clientName,
            OpenMcpScope.WRITE_BEANS,
            "delete_bean_batch",
            ids.joinToString(",").take(120),
            "soft-deleted ${ids.size} batch(es)",
            "deleted",
        )
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "deleted")
                .put("deletedCount", undo.items.size)
                .put("deletedBatchIds", JSONArray(undo.items.map { it.batchId }))
                .put("defaultBeanUpdated", undo.defaultBeanChanged)
                .put("cancelledPreparation", undo.cancelledPreparation != null)
                .toString(),
        )
    }

    // =========================================================================
    // D. Curves & Sequences
    // =========================================================================

    private fun toolListCurves() = McpToolDefinition(
        name = "list_curves",
        title = "List Espresso & Pour-Over Curves",
        description = "Read bounded factory curves (factory-v3-001..100), built-in weight-first advanced presets (adv-preset-*), and local custom curves (draft-UUID, including schema 4 advanced curves), optionally filtered by name/ID substring or mode ('traditional'/'advanced'). Advanced curves with >6 stages return compact list previews; call get_curve_document for all 1..20 stages. Setpoints are targets, not live readings.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj {
            put("query", McpSchemaBuilder.string("Optional search by curve name or ID", maxLength = 100))
            put("mode", McpSchemaBuilder.string("Optional exact curve mode filter", enum = listOf("traditional", "advanced")))
            put("offset", McpSchemaBuilder.integer("Page offset (0..500)", minimum = 0, maximum = 500))
            put("limit", McpSchemaBuilder.integer("Items per page (1..10, default 10)", minimum = 1, maximum = 10))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val query = optString(args, "query").orEmpty()
        val mode = optString(args, "mode")
        if (!AiReadOnlyQuery.validCurveMode(mode)) {
            return@McpToolDefinition errorResult("Invalid mode '$mode'. Expected 'traditional' or 'advanced'.")
        }
        val offset = optInt(args, "offset", 0)
        val limit = optInt(args, "limit", 10)
        val data = readOnlyDataProvider()
        val out = if (mode == null) data.curves(query, offset, limit)
        else data.curvesFiltered(query, mode, offset, limit)
        McpToolResult(out)
    }

    private fun toolGetCurveDocument() = McpToolDefinition(
        name = "get_curve_document",
        title = "Get Complete Curve Document or Built-in Copy Template",
        description = "Read one exact editable local curve document (draft-UUID, including schema 4 advanced curves) or a read-only built-in copy template (factory-v3-001..100 or adv-preset-*). Required before replacing or copying a curve.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(required = listOf("id")) {
            put("id", McpSchemaBuilder.string("Exact draft-UUID, factory-v3-001..100, or adv-preset-* curve ID from list_curves", maxLength = 80))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val id = reqString(args, "id", "Call list_curves first to get an exact curve ID.")
        val result = when {
            AiCurveDetail.validId(id) -> AiCurveDetail.result(id, customCurvesProvider().find(id))
            AiCurveDetail.validFactoryId(id) -> AiCurveDetail.factoryResult(id, factoryCurveFinder(id))
            AiCurveDetail.validAdvancedPresetId(id) -> AiCurveDetail.advancedPresetResult(id, factoryCurveFinder(id))
            else -> return@McpToolDefinition errorResult("Invalid curve id '$id'. Expected draft-<UUID>, factory-v3-001..100, or adv-preset-*.")
        }
        McpToolResult(result)
    }

    private fun toolListCurveSequences() = McpToolDefinition(
        name = "list_curve_sequences",
        title = "List Multi-Pour / Curve Sequences",
        description = "Read bounded multi-pour / multi-curve choreography sequences (built-in seq-preset-* templates and user seq-* sequences). Filter optionally by query or mode.",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj {
            put("query", McpSchemaBuilder.string("Optional search by sequence name, note or ID", maxLength = 100))
            put("mode", McpSchemaBuilder.string("Optional exact mode filter", enum = listOf("auto-pour", "custom-group")))
            put("offset", McpSchemaBuilder.integer("Page offset (0..500)", minimum = 0, maximum = 500))
            put("limit", McpSchemaBuilder.integer("Items per page (1..10, default 10)", minimum = 1, maximum = 10))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val query = optString(args, "query").orEmpty()
        val mode = optString(args, "mode")
        val offset = optInt(args, "offset", 0)
        val limit = optInt(args, "limit", 10)
        McpToolResult(readOnlyDataProvider().sequences(query, mode, offset, limit))
    }

    private fun toolGetCurveSequenceDocument() = McpToolDefinition(
        name = "get_curve_sequence_document",
        title = "Get Complete Curve Sequence Document",
        description = "Read one exact multi-pour / multi-curve sequence document or preset copy template by ID (seq-UUID or seq-preset-*).",
        requiredScope = OpenMcpScope.READ,
        inputSchema = McpSchemaBuilder.obj(required = listOf("id")) {
            put("id", McpSchemaBuilder.string("Exact sequence ID from list_curve_sequences", maxLength = 80))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val id = reqString(args, "id", "Call list_curve_sequences first to get an exact sequence ID.")
        McpToolResult(readOnlyDataProvider().sequenceDocument(id))
    }

    private fun toolProposeCustomCurve() = McpToolDefinition(
        name = "propose_custom_curve",
        title = "Propose Custom Curve Draft (Requires App Confirmation)",
        description = "Validate and queue a local pressure/flow/advanced custom curve proposal (create, replace draft-UUID, or copy_from_factory from factory-v3-* or adv-preset-*) in OpenHOYI's Pending Proposals inbox. Never saves silently and never sends commands to the coffee machine. curve must be an openhoyi.local-curve JSON object without id (schema 1/2/3 legacy or schema 4 advancedProfile with 1..20 stages, single fixed temperatureC 75..105, bloom action requiring targetTenths=0 and exitType='time', strictly increasing weight exits, compensation < final weight, 500 mL total safety water cap; redundant legacy fields stages/controlMode/targetHundredthsGram/totalWaterLimitMl may be omitted for schema 4 and are auto-derived). Replacing an existing schema 4 advanced curve requires preserving schema 4 advancedProfile.",
        requiredScope = OpenMcpScope.PROPOSE,
        inputSchema = curveProposalInputSchema(),
        annotations = proposeAnnotations,
    ) { args, ctx ->
        val proposal = buildValidatedCurveProposal(args)
        val card = AiCurveCard.proposal(proposal)
        val doc = proposal.after
        val summaryText = doc.advancedProfile?.let { adv ->
            "${doc.temperatureC}°C · advanced · ${adv.stages.size} stages"
        } ?: "${doc.temperatureC}°C · ${doc.controlMode.name.lowercase()} · ${doc.stages.size} stages"
        val entry = proposalInbox.enqueue(
            domain = OpenMcpProposalInbox.Domain.CURVE,
            operation = proposal.operation,
            title = "${proposal.operation}: ${doc.name}",
            summary = summaryText,
            clientId = ctx.clientId,
            clientName = ctx.clientName,
            cardJson = card.encode().toString(),
        )
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.PROPOSE, "propose_custom_curve", doc.id, "${doc.name} (${proposal.operation})", "queued")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "queued_for_review")
                .put("saved", false)
                .put("proposalId", entry.proposalId)
                .put("draftCurveId", doc.id)
                .toString(),
        )
    }

    private fun toolProposeCurveSequence() = McpToolDefinition(
        name = "propose_curve_sequence",
        title = "Propose Curve Sequence Draft (Requires App Confirmation)",
        description = "Validate and queue a multi-pour / multi-curve sequence proposal (create, replace seq-UUID, or copy_from_preset) in OpenHOYI's Pending Proposals inbox. Never saves silently. sequence must be a complete openhoyi.curve-sequence JSON object without id (schema 1, mode auto-pour or custom-group).",
        requiredScope = OpenMcpScope.PROPOSE,
        inputSchema = sequenceProposalInputSchema(),
        annotations = proposeAnnotations,
    ) { args, ctx ->
        val card = buildValidatedSequenceCard(args)
        val proposal = requireNotNull(card.sequenceProposal())
        val entry = proposalInbox.enqueue(
            domain = OpenMcpProposalInbox.Domain.SEQUENCE,
            operation = proposal.operation,
            title = "${proposal.operation}: ${proposal.after.name}",
            summary = "${proposal.after.mode.name.lowercase()} · target ${proposal.after.targetHundredthsGram / 100.0}g",
            clientId = ctx.clientId,
            clientName = ctx.clientName,
            cardJson = card.encode().toString(),
        )
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.PROPOSE, "propose_curve_sequence", proposal.after.id, "${proposal.after.name} (${proposal.operation})", "queued")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "queued_for_review")
                .put("saved", false)
                .put("proposalId", entry.proposalId)
                .put("sequenceId", proposal.after.id)
                .toString(),
        )
    }

    private fun toolSaveCustomCurve() = McpToolDefinition(
        name = "save_custom_curve",
        title = "Save Custom Curve Directly to Local Draft Library",
        description = "Validate against OpenHOYI's strict pressure/flow/advanced safety policy and save a local custom curve (draft-UUID, schema 1/2/3 or schema 4 advancedProfile) directly to CustomCurveStore. Schema 4 enforces single fixed temperatureC 75..105, 1..20 stages, bloom exiting by time only (targetTenths=0), strictly increasing weight exits, compensation < final weight, and 500 mL total safety water cap; redundant legacy fields stages/controlMode/targetHundredthsGram/totalWaterLimitMl may be omitted and are auto-derived. Refuses overwriting an existing schema 4 advanced curve with a legacy payload lacking advancedProfile. Never alters built-in curves, never changes Home preset slots, and never sends commands to the coffee machine. Requires write:curves scope.",
        requiredScope = OpenMcpScope.WRITE_CURVES,
        inputSchema = curveProposalInputSchema(),
        annotations = destructiveWriteAnnotations,
    ) { args, ctx ->
        val proposal = buildValidatedCurveProposal(args)
        val doc = proposal.after
        require(doc.isEditable && AiCurveDetail.validId(doc.id)) { "Only editable draft-* custom curves may be saved" }
        val store = customCurvesProvider()
        val expected = if (proposal.operation == "replace") proposal.before else null
        store.save(doc, expected)
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_CURVES, "save_custom_curve", doc.id, "${doc.name} (${proposal.operation})", "saved")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "saved")
                .put("operation", proposal.operation)
                .put("curveId", doc.id)
                .put("name", doc.name)
                .toString(),
        )
    }

    private fun toolSaveCurveSequence() = McpToolDefinition(
        name = "save_curve_sequence",
        title = "Save Curve Sequence Directly to Local Library",
        description = "Validate and save a local multi-pour/curve sequence (seq-UUID) directly to CurveSequenceStore. Never alters built-in presets or sends commands to the coffee machine. Requires write:curves scope.",
        requiredScope = OpenMcpScope.WRITE_CURVES,
        inputSchema = sequenceProposalInputSchema(),
        annotations = destructiveWriteAnnotations,
    ) { args, ctx ->
        val card = buildValidatedSequenceCard(args)
        val proposal = requireNotNull(card.sequenceProposal())
        require(proposal.after.isUserEditable && CurveSequenceDocument.isUserId(proposal.after.id)) {
            "Only user-editable seq-* sequences may be saved"
        }
        val store = curveSequencesProvider()
        val expected = if (proposal.operation == "replace") proposal.before else null
        store.save(proposal.after, expected)
        auditLog.record(ctx.clientId, ctx.clientName, OpenMcpScope.WRITE_CURVES, "save_curve_sequence", proposal.after.id, "${proposal.after.name} (${proposal.operation})", "saved")
        onInboxOrAuditChanged()
        McpToolResult(
            JSONObject()
                .put("status", "saved")
                .put("operation", proposal.operation)
                .put("sequenceId", proposal.after.id)
                .put("name", proposal.after.name)
                .toString(),
        )
    }

    private fun toolGetProposalStatus() = McpToolDefinition(
        name = "get_proposal_status",
        title = "Get External Proposal Confirmation Status",
        description = "Check whether a queued proposal (from propose_custom_curve, propose_bean_entry, propose_curve_sequence, or propose_brew_review) is still pending, accepted by the user, or dismissed.",
        requiredScope = OpenMcpScope.PROPOSE,
        inputSchema = McpSchemaBuilder.obj(required = listOf("proposalId")) {
            put("proposalId", McpSchemaBuilder.string("Exact proposalId returned by a propose_* tool", maxLength = 64))
        },
        annotations = readAnnotations,
    ) { args, _ ->
        val proposalId = reqString(args, "proposalId", "Provide the proposalId returned by a propose_* tool.")
        val entry = proposalInbox.find(proposalId)
            ?: return@McpToolDefinition errorResult("Proposal '$proposalId' not found (may have expired or never existed).")
        McpToolResult(
            JSONObject()
                .put("proposalId", entry.proposalId)
                .put("domain", entry.domain.name.lowercase())
                .put("operation", entry.operation)
                .put("title", entry.title)
                .put("status", entry.status.wire)
                .put("createdAtMs", entry.createdAtMs)
                .put("resolvedAtMs", entry.resolvedAtMs ?: JSONObject.NULL)
                .toString(),
        )
    }

    // =========================================================================
    // E. Gated Device Disconnect & Coffee Machine Sleep Control
    // =========================================================================

    private fun toolDisconnectDevice() = McpToolDefinition(
        name = "disconnect_device",
        title = "Disconnect Bluetooth Device",
        description = "Safely disconnect a Bluetooth device link managed by OpenHOYI. " +
            "Does NOT send hardware power, stop, heating, or setting commands. " +
            "Supported device values: 'coffee' (HOYI coffee machine BLE; pauses automatic reconnection for 5 minutes), " +
            "'scale' (Bluetooth scale BLE; pauses automatic reconnection for 5 minutes), " +
            "'label_printer' (Supvan T50 Pro / Marklife P50S on-demand BLE/RFCOMM session), " +
            "'receipt_printer' (ephemeral Bluetooth Classic SPP receipt printer; reports no persistent connection). " +
            "Refuses disconnecting coffee or scale while an extraction (including target-weight mode), preheat, tare, or machine write is active, " +
            "and refuses disconnecting the label printer while printing. Already-disconnected devices return idempotent status without error. " +
            "Requires control:device scope.",
        requiredScope = OpenMcpScope.CONTROL_DEVICE,
        inputSchema = McpSchemaBuilder.obj(required = listOf("device")) {
            put(
                "device",
                McpSchemaBuilder.string(
                    "Target Bluetooth device type to disconnect",
                    enum = OpenMcpDeviceKind.ALL_WIRES,
                ),
            )
        },
        annotations = disconnectAnnotations,
    ) { args, ctx ->
        if (OpenMcpScope.CONTROL_DEVICE !in ctx.grantedScopes) {
            return@McpToolDefinition McpToolResult(
                JSONObject()
                    .put("status", "forbidden")
                    .put("requiredScope", OpenMcpScope.CONTROL_DEVICE.wire)
                    .put("message", "Tool 'disconnect_device' requires scope '${OpenMcpScope.CONTROL_DEVICE.wire}'.")
                    .toString(),
                isError = true,
            )
        }
        val rawDevice = reqString(args, "device", "Valid values: ${OpenMcpDeviceKind.ALL_WIRES.joinToString(", ")}.")
        val device = OpenMcpDeviceKind.fromWire(rawDevice)
            ?: throw IllegalArgumentException(
                "Unsupported device '$rawDevice'. Valid values: ${OpenMcpDeviceKind.ALL_WIRES.joinToString(", ")}.",
            )
        when (val outcome = deviceController.disconnectDevice(device)) {
            is OpenMcpDisconnectOutcome.Disconnected -> {
                auditLog.record(
                    ctx.clientId,
                    ctx.clientName,
                    OpenMcpScope.CONTROL_DEVICE,
                    "disconnect_device",
                    device.wire,
                    "disconnected from ${outcome.previousState} (autoReconnectPaused=${outcome.autoReconnectPaused})",
                    "disconnected",
                )
                onInboxOrAuditChanged()
                McpToolResult(
                    JSONObject()
                        .put("status", "disconnected")
                        .put("device", device.wire)
                        .put("disconnected", true)
                        .put("alreadyDisconnected", false)
                        .put("previousState", outcome.previousState)
                        .put("currentState", outcome.currentState)
                        .put("autoReconnectPaused", outcome.autoReconnectPaused)
                        .put("autoReconnectPauseMs", outcome.autoReconnectPauseMs ?: JSONObject.NULL)
                        .put("message", outcome.message)
                        .toString(),
                )
            }
            is OpenMcpDisconnectOutcome.AlreadyDisconnected -> {
                McpToolResult(
                    JSONObject()
                        .put("status", "already_disconnected")
                        .put("device", device.wire)
                        .put("disconnected", false)
                        .put("alreadyDisconnected", true)
                        .put("currentState", "DISCONNECTED")
                        .put("autoReconnectPaused", outcome.autoReconnectPaused)
                        .put("message", outcome.message)
                        .toString(),
                )
            }
            is OpenMcpDisconnectOutcome.NoPersistentConnection -> {
                McpToolResult(
                    JSONObject()
                        .put("status", "no_persistent_connection")
                        .put("device", device.wire)
                        .put("disconnected", false)
                        .put("alreadyDisconnected", true)
                        .put("persistentConnection", false)
                        .put("message", outcome.message)
                        .toString(),
                )
            }
            is OpenMcpDisconnectOutcome.Rejected -> {
                auditLog.record(
                    ctx.clientId,
                    ctx.clientName,
                    OpenMcpScope.CONTROL_DEVICE,
                    "disconnect_device",
                    device.wire,
                    "rejected: ${outcome.reason}",
                    "rejected",
                )
                onInboxOrAuditChanged()
                val json = JSONObject()
                    .put("status", "rejected")
                    .put("device", device.wire)
                    .put("disconnected", false)
                    .put("reason", outcome.reason)
                    .put("message", outcome.message)
                outcome.extractionState?.let { json.put("extractionState", it) }
                outcome.deviceState?.let { json.put("deviceState", it) }
                McpToolResult(json.toString(), isError = true)
            }
        }
    }

    private fun toolSleepCoffeeMachine() = McpToolDefinition(
        name = "sleep_coffee_machine",
        title = "Put Coffee Machine to Sleep (Idle Only)",
        description = "Send the existing gated immediate-sleep command to the connected HOYI coffee machine. " +
            "Permitted ONLY when the machine is READY, reporting fresh awake IDLE telemetry, has no blocking alarms (alarmBits & 0xBFFF == 0), " +
            "and no extraction, preheating, or machine write/recovery transaction is active. " +
            "Returns idempotent already_asleep when the machine is already sleeping. " +
            "Important: sending sleep does NOT disconnect the BLE link; call disconnect_device(device='coffee') separately if full BLE disconnection is needed. " +
            "Never starts heating, extraction, emergency stop, or modifies schedules/settings. Requires control:power scope.",
        requiredScope = OpenMcpScope.CONTROL_POWER,
        inputSchema = McpSchemaBuilder.obj(),
        annotations = powerControlAnnotations,
    ) { _, ctx ->
        if (OpenMcpScope.CONTROL_POWER !in ctx.grantedScopes) {
            return@McpToolDefinition McpToolResult(
                JSONObject()
                    .put("status", "forbidden")
                    .put("requiredScope", OpenMcpScope.CONTROL_POWER.wire)
                    .put("message", "Tool 'sleep_coffee_machine' requires scope '${OpenMcpScope.CONTROL_POWER.wire}'.")
                    .toString(),
                isError = true,
            )
        }
        when (val outcome = deviceController.sleepCoffeeMachine()) {
            is OpenMcpSleepOutcome.SleepRequested -> {
                auditLog.record(
                    ctx.clientId,
                    ctx.clientName,
                    OpenMcpScope.CONTROL_POWER,
                    "sleep_coffee_machine",
                    "coffee",
                    "sleep requested (${outcome.sleepNowState})",
                    "sent",
                )
                onInboxOrAuditChanged()
                McpToolResult(
                    JSONObject()
                        .put("status", "sleep_requested")
                        .put("sleepSent", true)
                        .put("alreadyAsleep", false)
                        .put("coffeeState", outcome.coffeeState)
                        .put("sleepNowState", outcome.sleepNowState)
                        .put("bleRemainsConnected", true)
                        .put("message", outcome.message)
                        .toString(),
                )
            }
            is OpenMcpSleepOutcome.AlreadyAsleep -> {
                McpToolResult(
                    JSONObject()
                        .put("status", "already_asleep")
                        .put("sleepSent", false)
                        .put("alreadyAsleep", true)
                        .put("coffeeState", outcome.coffeeState)
                        .put("bleRemainsConnected", true)
                        .put("message", outcome.message)
                        .toString(),
                )
            }
            is OpenMcpSleepOutcome.Rejected -> {
                auditLog.record(
                    ctx.clientId,
                    ctx.clientName,
                    OpenMcpScope.CONTROL_POWER,
                    "sleep_coffee_machine",
                    "coffee",
                    "rejected: ${outcome.reason}",
                    "rejected",
                )
                onInboxOrAuditChanged()
                val json = JSONObject()
                    .put("status", "rejected")
                    .put("sleepSent", false)
                    .put("reason", outcome.reason)
                    .put("message", outcome.message)
                outcome.coffeeState?.let { json.put("coffeeState", it) }
                outcome.extractionState?.let { json.put("extractionState", it) }
                outcome.alarmBits?.let { json.put("alarmBits", it) }
                outcome.firstBlockingAlarmBit?.let { json.put("firstBlockingAlarmBit", it) }
                outcome.sleepNowState?.let { json.put("sleepNowState", it) }
                McpToolResult(json.toString(), isError = true)
            }
        }
    }

    // =========================================================================
    // Shared validation helpers reusing existing HOYI.AI coordinators & policies
    // =========================================================================

    private fun buildValidatedCurveProposal(args: JSONObject): AiCurveWriteCoordinator.Proposal {
        val normalizedJson = unwrapProposalArgument(args)
        val coordinator = AiCurveWriteCoordinator(
            store = customCurvesProvider(),
            resolveFactory = factoryCurveFinder,
        )
        return coordinator.propose(normalizedJson, AiCurveWriteCoordinator.Epoch("mcp", 1L))
    }

    private fun resolveBindableCurveName(id: String): String? = when {
        AiCurveDetail.validFactoryId(id) ->
            factoryCurveFinder(id)
                ?.takeIf { it.id == id && it.factoryCurve != null && it.customDocument == null && it.sequenceDocument == null }
                ?.name
        AiCurveDetail.validAdvancedPresetId(id) ->
            factoryCurveFinder(id)
                ?.takeIf { it.id == id && it.isBuiltInAdvancedPreset }
                ?.name
        AiCurveDetail.validId(id) ->
            customCurvesProvider().find(id)
                ?.takeIf { it.id == id }
                ?.name
        CurveSequenceDocument.isUserId(id) ->
            curveSequencesProvider().find(id)
                ?.takeIf { it.id == id }
                ?.name
        CurveSequenceDocument.isPresetId(id) ->
            presetSequenceFinder(id)
                ?.takeIf { it.id == id }
                ?.name
        else -> null
    }

    private fun buildValidatedBeanCard(args: JSONObject): AiActionCard {
        val normalizedJson = unwrapProposalArgument(args)
        val inv = inventoryProvider()
        val meta = beanMetadataProvider()
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> inv.batches().firstOrNull { it.batch.bean.id == id && !meta.isDeleted(it.batch.id) }?.batch?.bean },
            findBatch = { id -> inv.batches().firstOrNull { it.batch.id == id && !meta.isDeleted(it.batch.id) }?.batch },
            beanFlavor = { id -> meta.metadataOf(id).flavorNotes.ifBlank { null } },
            beanMetadata = { id -> meta.metadataOf(id) },
            batchMetadata = { id -> meta.batchMetadataOf(id) },
            findUserSequence = { null },
            findPresetSequence = { null },
            findShot = { null },
            resolveBindableCurve = ::resolveBindableCurveName,
        )
        val status = coordinator.proposeBean(normalizedJson, AiCurveWriteCoordinator.Epoch("mcp", 1L))
        if (status != AiCurveProposalStatus.AWAITING_EDITOR) {
            val detail = coordinator.lastErrorMessage()
            val message = if (detail != null) {
                "Invalid bean payload (status=${status.wire}): $detail"
            } else {
                "Invalid bean payload (status=${status.wire}). Ensure operation is create_bean_batch / add_batch_to_bean / edit_bean_batch / update_bean_flavor, required IDs come from list_beans, and at least one field changes."
            }
            throw IllegalArgumentException(message)
        }
        return requireNotNull(coordinator.snapshot(AiCurveWriteCoordinator.Epoch("mcp", 1L)).firstOrNull())
    }

    private fun buildValidatedSequenceCard(args: JSONObject): AiActionCard {
        val normalizedJson = unwrapProposalArgument(args)
        val seqStore = curveSequencesProvider()
        val coordinator = AiActionProposalCoordinator(
            findBean = { null },
            beanFlavor = { null },
            findUserSequence = { id -> seqStore.find(id) },
            findPresetSequence = presetSequenceFinder,
            findShot = { null },
        )
        val status = coordinator.proposeSequence(normalizedJson, AiCurveWriteCoordinator.Epoch("mcp", 1L))
        if (status != AiCurveProposalStatus.AWAITING_EDITOR) {
            throw IllegalArgumentException(
                "Invalid sequence payload (status=${status.wire}). Call get_curve_sequence_document first when replacing or copying a preset.",
            )
        }
        return requireNotNull(coordinator.snapshot(AiCurveWriteCoordinator.Epoch("mcp", 1L)).firstOrNull())
    }

    private fun buildValidatedReviewCard(args: JSONObject): AiActionCard {
        val normalizedJson = unwrapProposalArgument(args)
        val inv = inventoryProvider()
        val journal = journalProvider()
        val coordinator = AiActionProposalCoordinator(
            findBean = { id -> inv.batches().firstOrNull { it.batch.bean.id == id }?.batch?.bean },
            beanFlavor = { null },
            findUserSequence = { null },
            findPresetSequence = { null },
            findShot = { id -> journal.find(id) },
        )
        val status = coordinator.proposeReview(normalizedJson, AiCurveWriteCoordinator.Epoch("mcp", 1L))
        if (status != AiCurveProposalStatus.AWAITING_EDITOR) {
            throw IllegalArgumentException(
                "Invalid brew review payload (status=${status.wire}). Provide an exact shotId from list_extraction_history, rating in {1,3,5,null}, and change at least one field.",
            )
        }
        return requireNotNull(coordinator.snapshot(AiCurveWriteCoordinator.Epoch("mcp", 1L)).firstOrNull())
    }

    private fun applyBeanProposalMetadata(
        meta: BeanMetadataStore,
        beanId: String,
        batchId: String,
        p: AiActionCard.BeanProposal,
        now: Long,
    ) {
        val isFullEdit = p.operation == "edit_bean_batch"
        meta.editBeanProfile(beanId, now) { cur ->
            if (isFullEdit) {
                cur.copy(
                    flavorNotes = p.flavorNotes.orEmpty(),
                    defaultCurveId = p.defaultCurveId ?: "",
                    roaster = p.roaster.orEmpty(),
                    country = p.country.orEmpty(),
                    region = p.region.orEmpty(),
                    farm = p.farm.orEmpty(),
                    process = p.process.orEmpty(),
                    variety = p.variety.orEmpty(),
                    altitude = p.altitude.orEmpty(),
                    roastLevel = p.roastLevel.orEmpty(),
                    agtron = p.agtron,
                    restDays = p.restDays,
                    peakDays = p.peakDays,
                    brewStyle = p.brewStyle.orEmpty(),
                    defaultDoseMg = p.defaultDoseMg,
                    lastGrind = p.lastGrind.orEmpty(),
                    rating = p.rating,
                    brewNotes = p.brewNotes.orEmpty(),
                )
            } else {
                cur.copy(
                    flavorNotes = p.flavorNotes ?: cur.flavorNotes,
                    defaultCurveId = p.defaultCurveId ?: cur.defaultCurveId,
                    roaster = p.roaster ?: cur.roaster,
                    country = p.country ?: cur.country,
                    region = p.region ?: cur.region,
                    farm = p.farm ?: cur.farm,
                    process = p.process ?: cur.process,
                    variety = p.variety ?: cur.variety,
                    altitude = p.altitude ?: cur.altitude,
                    roastLevel = p.roastLevel ?: cur.roastLevel,
                    agtron = p.agtron ?: cur.agtron,
                    restDays = p.restDays ?: cur.restDays,
                    peakDays = p.peakDays ?: cur.peakDays,
                    brewStyle = p.brewStyle ?: cur.brewStyle,
                    defaultDoseMg = p.defaultDoseMg ?: cur.defaultDoseMg,
                    lastGrind = p.lastGrind ?: cur.lastGrind,
                    rating = p.rating ?: cur.rating,
                    brewNotes = p.brewNotes ?: cur.brewNotes,
                )
            }
        }
        if (isFullEdit) {
            meta.setLotCode(batchId, p.lotCode.orEmpty(), now)
            meta.setPrice(batchId, p.priceCents, p.currency ?: BeanMetadataStore.DEFAULT_CURRENCY, now)
            p.storageStatus?.let { meta.setStorageStatus(batchId, it, now) }
            meta.setRemark(batchId, p.remark.orEmpty(), now)
        } else {
            p.lotCode?.let { meta.setLotCode(batchId, it, now) }
            p.priceCents?.let { meta.setPrice(batchId, it, p.currency ?: BeanMetadataStore.DEFAULT_CURRENCY, now) }
            p.storageStatus?.let { meta.setStorageStatus(batchId, it, now) }
            p.remark?.let { meta.setRemark(batchId, it, now) }
        }
    }

    /**
     * Accepts either direct structured JSON arguments OR a legacy stringified `{ "proposal": "{...}" }` wrapper.
     */
    private fun unwrapProposalArgument(args: JSONObject): String {
        if (args.length() == 1 && args.has("proposal") && args.get("proposal") is String) {
            return args.getString("proposal")
        }
        return args.toString()
    }

    private fun buildReviewSummary(notes: BrewJournal.Notes): String {
        val parts = mutableListOf<String>()
        notes.rating?.let { parts += "rating=$it" }
        if (notes.grind.isNotBlank()) parts += "grind=${notes.grind.take(24)}"
        if (notes.taste.isNotBlank()) parts += notes.taste.take(60)
        if (notes.nextAdjustment.isNotBlank()) parts += "next=${notes.nextAdjustment.take(40)}"
        return parts.joinToString(" · ").ifEmpty { "updated brew review" }
    }

    private fun buildBeanProposalSummary(p: AiActionCard.BeanProposal): String {
        val parts = mutableListOf(p.beanName)
        p.initialMg?.let { parts += "${it / 1000.0}g" }
        p.roaster?.let { parts += it }
        p.storageStatus?.let { parts += it }
        val prevCurve = p.editBaseline?.defaultCurveId.orEmpty()
        val nextCurve = p.defaultCurveId
        if (nextCurve != null && (p.operation != "edit_bean_batch" || nextCurve != prevCurve)) {
            parts += if (nextCurve.isEmpty()) {
                "curve=unbind"
            } else {
                "curve=${resolveBindableCurveName(nextCurve) ?: nextCurve}"
            }
        }
        return parts.joinToString(" · ")
    }

    // ---- Schemas ----

    private fun brewReviewInputSchema(): JSONObject = McpSchemaBuilder.obj(required = listOf("shotId")) {
        put("shotId", McpSchemaBuilder.string("Exact shotId obtained from list_extraction_history", maxLength = 64))
        put("beanId", McpSchemaBuilder.nullableString("Optional exact beanId from list_beans (or null to unlink)", maxLength = 80))
        put("doseGrams", McpSchemaBuilder.nullableNumber("Optional dose weight in grams (or null to clear)", minimum = 0.1, maximum = 500.0))
        put("grind", McpSchemaBuilder.string("Optional grind setting text", maxLength = 4000))
        put("rating", McpSchemaBuilder.nullableInteger("Optional 3-tier rating: 1 (unsatisfied), 3 (okay), 5 (satisfied), or null", enum = listOf(1, 3, 5)))
        put("curveExpectation", McpSchemaBuilder.string("Optional curve expectation notes", maxLength = 4000))
        put("taste", McpSchemaBuilder.string("Optional tasting / flavor notes", maxLength = 4000))
        put("nextAdjustment", McpSchemaBuilder.string("Optional next-cup adjustment plan", maxLength = 4000))
    }

    // Properties align 1:1 with AiActionProposalCoordinator.proposeBean; additionalProperties=true is kept for
    // backwards compatibility with the legacy stringified `proposal` argument wrapper.
    private fun beanProposalInputSchema(): JSONObject = McpSchemaBuilder.obj(
        required = listOf("operation"),
        additionalProperties = true,
    ) {
        put("operation", McpSchemaBuilder.string("Bean operation", enum = listOf("create_bean_batch", "add_batch_to_bean", "edit_bean_batch", "update_bean_flavor")))
        put("beanId", McpSchemaBuilder.string("Required for add_batch_to_bean / update_bean_flavor", maxLength = 80))
        put("batchId", McpSchemaBuilder.string("Required for edit_bean_batch", maxLength = 80))
        put("beanName", McpSchemaBuilder.string("Bean display name (<=200 chars for create, <=120 for edit)", maxLength = 200))
        put("initialGrams", McpSchemaBuilder.number("Initial stock in grams (required for create_bean_batch & add_batch_to_bean)", minimum = 0.1, maximum = 100000.0))
        put("flavorNotes", McpSchemaBuilder.string("Flavor notes", maxLength = BeanMetadataStore.MAX_FLAVOR_CHARS))
        put("purchasedOn", McpSchemaBuilder.string("YYYY-MM-DD purchase date"))
        put("roastedOn", McpSchemaBuilder.string("YYYY-MM-DD roast date"))
        put("openedOn", McpSchemaBuilder.string("YYYY-MM-DD open date"))
        put("roaster", McpSchemaBuilder.string("Roaster name", maxLength = BeanMetadataStore.MAX_ROASTER_CHARS))
        put("country", McpSchemaBuilder.string("Origin country", maxLength = BeanMetadataStore.MAX_COUNTRY_CHARS))
        put("region", McpSchemaBuilder.string("Origin region", maxLength = BeanMetadataStore.MAX_REGION_CHARS))
        put("farm", McpSchemaBuilder.string("Origin farm, estate, or washing station", maxLength = BeanMetadataStore.MAX_FARM_CHARS))
        put("process", McpSchemaBuilder.string("Processing method", maxLength = BeanMetadataStore.MAX_PROCESS_CHARS))
        put("variety", McpSchemaBuilder.string("Coffee variety", maxLength = BeanMetadataStore.MAX_VARIETY_CHARS))
        put("altitude", McpSchemaBuilder.string("Growing altitude (e.g. 1800m or 1800-2000m)", maxLength = BeanMetadataStore.MAX_ALTITUDE_CHARS))
        put("roastLevel", McpSchemaBuilder.string("Roast level", maxLength = BeanMetadataStore.MAX_ROAST_LEVEL_CHARS))
        put("agtron", McpSchemaBuilder.integer("Agtron roast color score (1..150)", minimum = 1, maximum = BeanMetadataStore.MAX_AGTRON.toLong()))
        put("restDays", McpSchemaBuilder.integer("Degassing / resting days from roast date (0..180; daysSinceRoast < restDays => RESTING, 0 = no resting period)", minimum = 0, maximum = BeanMetadataStore.MAX_REST_DAYS.toLong()))
        put("peakDays", McpSchemaBuilder.integer("Peak flavor window end in total days from roast date, NOT restDays + peakDays (0..365; restDays..peakDays => PEAK, > peakDays => DECLINE)", minimum = 0, maximum = BeanMetadataStore.MAX_PEAK_DAYS.toLong()))
        put("brewStyle", McpSchemaBuilder.string("Preferred brew style", enum = listOf("ESP", "HAND", "OMNI")))
        put(
            "defaultCurveId",
            McpSchemaBuilder.nullableString(
                "Default brew curve or sequence ID to bind to this bean (supports factory-v3-001..100, built-in advanced preset adv-preset-*, local custom draft-<UUID>, and curve sequence seq-<UUID> / seq-preset-* from list_curves / list_curve_sequences). Pass null to unbind; omit to preserve existing binding; empty string '' is rejected. Supported on create_bean_batch, add_batch_to_bean, and edit_bean_batch.",
                maxLength = BeanMetadataStore.MAX_CURVE_ID_CHARS,
            ),
        )
        put("defaultDoseGrams", McpSchemaBuilder.number("Default dose in grams", minimum = 0.1, maximum = BeanMetadataStore.MAX_DOSE_MG / 1000.0))
        put("lastGrind", McpSchemaBuilder.nullableString("Common / last grind setting (pass null to clear on edit_bean_batch)", maxLength = BeanMetadataStore.MAX_GRIND_CHARS))
        put("rating", McpSchemaBuilder.integer("Bean rating (1..5)", minimum = 1, maximum = 5))
        put("brewNotes", McpSchemaBuilder.string("Brewing notes", maxLength = BeanMetadataStore.MAX_BREW_NOTES_CHARS))
        put("lotCode", McpSchemaBuilder.string("Batch lot / harvest code", maxLength = BeanMetadataStore.MAX_LOT_CODE_CHARS))
        put("priceYuan", McpSchemaBuilder.number("Batch purchase price in major currency units (e.g. yuan, 0.01..1000000.0); alternative to priceCents (must match if both are provided)", minimum = 0.01, maximum = BeanMetadataStore.MAX_PRICE_CENTS / 100.0))
        put("priceCents", McpSchemaBuilder.integer("Batch purchase price in minor currency units / cents (1..100000000); alternative to priceYuan (must match if both are provided)", minimum = 1, maximum = BeanMetadataStore.MAX_PRICE_CENTS))
        put("currency", McpSchemaBuilder.string("ISO currency code for batch price (e.g. CNY, USD; default CNY when price is set)", maxLength = BeanMetadataStore.MAX_CURRENCY_CHARS))
        put("storageStatus", McpSchemaBuilder.string("Storage status", enum = listOf("STOCK", "CHILLED", "FROZEN", "TRANSIT", "DONE")))
        put("remark", McpSchemaBuilder.string("Batch remark", maxLength = BeanMetadataStore.MAX_REMARK_CHARS))
    }

    private fun curveProposalInputSchema(): JSONObject = McpSchemaBuilder.obj(
        required = listOf("operation", "curve"),
        additionalProperties = false,
    ) {
        put("operation", McpSchemaBuilder.string("Curve operation", enum = listOf("create", "replace", "copy_from_factory")))
        put("targetId", McpSchemaBuilder.string("Required for replace: exact draft-UUID from list_curves", maxLength = 80))
        put("sourceId", McpSchemaBuilder.string("Required for copy_from_factory: exact factory-v3-001..100 or adv-preset-*", maxLength = 80))
        put("curve", McpSchemaBuilder.rawObject("Complete openhoyi.local-curve JSON object without id (schema 1/2/3 legacy, or schema 4 advancedProfile where legacy stages/controlMode/targetHundredthsGram/totalWaterLimitMl may be omitted and auto-derived)"))
    }

    private fun sequenceProposalInputSchema(): JSONObject = McpSchemaBuilder.obj(
        required = listOf("operation", "sequence"),
        additionalProperties = false,
    ) {
        put("operation", McpSchemaBuilder.string("Sequence operation", enum = listOf("create", "replace", "copy_from_preset")))
        put("targetId", McpSchemaBuilder.string("Required for replace: exact seq-UUID", maxLength = 80))
        put("sourceId", McpSchemaBuilder.string("Required for copy_from_preset: exact seq-preset-*", maxLength = 80))
        put("sequence", McpSchemaBuilder.rawObject("Complete openhoyi.curve-sequence JSON object without id"))
    }

    // ---- Arg helpers ----

    private fun reqString(args: JSONObject, key: String, hint: String): String {
        val v = optString(args, key)
        if (v.isNullOrBlank()) throw IllegalArgumentException("Missing required argument '$key'. $hint")
        return v
    }

    private fun optString(args: JSONObject, key: String): String? {
        if (!args.has(key) || args.isNull(key)) return null
        val raw = args.get(key)
        if (raw !is String) throw IllegalArgumentException("Argument '$key' must be a string")
        return raw.trim().ifEmpty { null }
    }

    private fun optInt(args: JSONObject, key: String, default: Int): Int {
        if (!args.has(key) || args.isNull(key)) return default
        val raw = args.get(key)
        if (raw !is Number) throw IllegalArgumentException("Argument '$key' must be an integer")
        return raw.toInt()
    }

    private fun optLong(args: JSONObject, key: String): Long? {
        if (!args.has(key) || args.isNull(key)) return null
        val raw = args.get(key)
        if (raw !is Number) throw IllegalArgumentException("Argument '$key' must be an integer")
        return raw.toLong()
    }

    private fun optBool(args: JSONObject, key: String, default: Boolean): Boolean {
        if (!args.has(key) || args.isNull(key)) return default
        val raw = args.get(key)
        if (raw !is Boolean) throw IllegalArgumentException("Argument '$key' must be a boolean")
        return raw
    }

    private fun parseSignedGramsToMg(raw: Any?, maxAbsGrams: Double): Long {
        val bd = when (raw) {
            is Int -> BigDecimal.valueOf(raw.toLong())
            is Long -> BigDecimal.valueOf(raw)
            is BigDecimal -> raw
            is Double -> {
                require(raw.isFinite()) { "grams must be finite" }
                BigDecimal.valueOf(raw)
            }
            is Float -> {
                require(raw.isFinite()) { "grams must be finite" }
                BigDecimal.valueOf(raw.toDouble())
            }
            is String -> BigDecimal(raw.trim())
            else -> throw IllegalArgumentException("Invalid grams value")
        }
        require(bd.abs() <= BigDecimal.valueOf(maxAbsGrams)) { "grams exceeds limit" }
        return bd.multiply(BigDecimal(1000)).setScale(0, RoundingMode.HALF_UP).longValueExact()
    }

    private fun errorResult(message: String): McpToolResult = McpToolResult(
        JSONObject().put("status", "invalid_arguments").put("message", message).toString(),
        isError = true,
    )

    companion object {
        /**
         * Builds the live telemetry payload pushed over SSE `openhoyi://telemetry/live` (~1Hz)
         * and returned by `resources/read` on `openhoyi://telemetry/live`.
         */
        fun buildLiveTelemetryJson(
            state: MobileSnapshot?,
            nowMonotonicMs: Long,
            nowEpochMs: Long,
            normalizedView: OpenMcpDeviceStateNormalizer.NormalizedView? = null,
        ): JSONObject {
            if (state == null) {
                return JSONObject()
                    .put("status", "unavailable")
                    .put("timestampMs", nowEpochMs)
            }
            val view = normalizedView ?: OpenMcpDeviceStateNormalizer.normalizeStateless(state, nowMonotonicMs)
            val machine = LiveTelemetry.machine(state.coffee, state.coffeeState, state.coffeeAt, nowMonotonicMs)
            val scale = LiveTelemetry.scale(state.scaleObservation, state.scaleState, nowMonotonicMs)
            val settingsAvailable = io.openhoyi.session.BrewSettingsEvidence.isAvailable(
                state.coffeeState == io.openhoyi.session.DeviceState.READY,
                state.settings != null,
                state.settingsAt,
                nowMonotonicMs,
            )
            val compTenths = state.settings?.takeIf { settingsAvailable }?.brewCompensationTenthsC
            val correctedTempC = BrewTemperatureDisplay.correctedOrNull(machine, compTenths)?.div(100.0)
            val extraction = machine as? io.openhoyi.protocol.ExtractionTelemetry
            val idle = machine as? io.openhoyi.protocol.IdleTelemetry
            val brewing = extraction != null
            val coffeeNorm = view.coffee
            val scaleNorm = view.scale
            val json = JSONObject()
                .put("status", "available")
                .put("timestampMs", nowEpochMs)
                .put("coffeeStatus", coffeeNorm.status.wire)
                .put("coffeeState", coffeeNorm.connectionState)
                .put("scaleStatus", scaleNorm.status.wire)
                .put("scaleState", scaleNorm.connectionState)
                .put("telemetryFresh", coffeeNorm.telemetryFresh)
                .put("telemetryAgeMs", coffeeNorm.telemetryAgeMs ?: JSONObject.NULL)
                .put("scaleFresh", scaleNorm.telemetryFresh)
                .put("scaleAgeMs", scaleNorm.telemetryAgeMs ?: JSONObject.NULL)
                .put("observedMode", when {
                    extraction != null -> "extraction"
                    idle != null -> "idle"
                    else -> "unknown"
                })
                .put("sleepState", coffeeNorm.sleepState)
                .put("asleep", coffeeNorm.asleep ?: JSONObject.NULL)
                .put("brewing", brewing)
                .put(
                    "pressureBar",
                    extraction?.pressureTenthsBar?.div(10.0)
                        ?: idle?.brewPressureTenthsBar?.div(10.0)
                        ?: JSONObject.NULL,
                )
                .put("machineFlowMlPerSecond", extraction?.flowTenthsMlPerSecond?.div(10.0) ?: JSONObject.NULL)
                .put("waterMl", extraction?.totalWaterTenthsMl?.div(10.0) ?: JSONObject.NULL)
                .put("temperatureC", correctedTempC ?: JSONObject.NULL)
                .put("temperatureCompensated", compTenths != null)
                .put("steamTemperatureC", idle?.steamTemperatureHundredthsC?.div(100.0) ?: JSONObject.NULL)
                .put("machineElapsedSeconds", extraction?.elapsedSeconds ?: JSONObject.NULL)
                .put("scaleWeightGrams", scale?.hundredthsGram?.div(100.0) ?: JSONObject.NULL)
                .put("scaleFlowGramsPerSecond", scale?.deviceFlowHundredths?.div(100.0) ?: JSONObject.NULL)
            return OpenMcpDeviceStateNormalizer.writeAlarmFields(json, coffeeNorm.alarms)
        }
    }
}
