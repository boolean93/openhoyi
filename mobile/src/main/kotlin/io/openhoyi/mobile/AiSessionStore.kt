package io.openhoyi.mobile

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.json.*
import java.io.File
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A local record for display, never part of the conversation sent to the provider. */
internal data class AiUnfinishedTurn(val question: String, val answer: String, val truncated: Boolean,
    val attachments: List<AiAttachment> = emptyList(), val writeStarted: Boolean = true, val completionReview: Boolean = false) {
    fun preview() = AiStreamPreview.Snapshot(content = answer, contentTruncated = truncated, phase = AiStreamPreview.Phase.INTERRUPTED)
    override fun toString() = "AiUnfinishedTurn(redacted)"
}

internal data class AiSavedComposer(val text: String, val attachments: List<AiAttachment>) {
    override fun toString() = "AiSavedComposer(redacted)"
}

/** Never stringify session contents: protocol includes private tool and reasoning data. */
internal class AiSession(val epoch: String, val lines: List<AiChatLine>, val protocol: AiProtocolHistory,
    val draft: String, val usage: AiUsageSnapshot, val draftAttachments: List<AiAttachment> = emptyList(),
    val inactive: List<AiSession> = emptyList(), val ocr: List<AiOcrRecord> = emptyList(),
    val unfinished: AiUnfinishedTurn? = null, val otherDraft: AiSavedComposer? = null,
    val committedActionFingerprints: Set<String> = emptySet(),
    val undoneActionFingerprints: Set<String> = emptySet()) {
    val modelId get() = protocol.modelId
    fun withUsage(next: AiUsageSnapshot) = AiSession(epoch, lines, protocol, draft, next, draftAttachments, inactive, ocr, unfinished, otherDraft, committedActionFingerprints, undoneActionFingerprints)
    fun withWriteStarted() = AiSession(epoch, lines, protocol, draft, usage, draftAttachments, inactive, ocr,
        requireNotNull(unfinished).copy(writeStarted = true), otherDraft, committedActionFingerprints, undoneActionFingerprints)
    override fun toString() = "AiSession"
}
internal object AiSessionCodec {
    const val MAX_BYTES = 32 * 1024 * 1024
    // Replace (rather than double-count) the active working protocol; inactive model slots stay included.
    const val TURN_RESERVE_BYTES = AiProtocolHistory.MAX_BYTES + AiChatPolicy.OUTPUT_CHARS * 6 +
        AiContextPolicy.SUMMARY_CHARS * 6 + (AiCurveCard.MAX_CARDS_PER_TURN + 1) * AiCurveCard.MAX_ENCODED_BYTES +
        AiActionCard.MAX_CARDS_PER_TURN * AiActionCard.MAX_ENCODED_BYTES + 65536
    fun hasTurnHeadroomBytes(currentBytes: Int, currentProtocolBytes: Int = 0): Boolean =
        currentBytes in 0..MAX_BYTES && currentProtocolBytes in 0..minOf(currentBytes, AiProtocolHistory.MAX_BYTES) &&
            currentBytes.toLong() - currentProtocolBytes + TURN_RESERVE_BYTES <= MAX_BYTES
    fun hasTurnHeadroom(session: AiSession): Boolean = runCatching {
        val bytes = encode(session)
        val protocolBytes = JsonArray(session.protocol.messages).toString().toByteArray(Charsets.UTF_8)
        try { hasTurnHeadroomBytes(bytes.size, protocolBytes.size) }
        finally { bytes.fill(0); protocolBytes.fill(0) }
    }.getOrDefault(false)
    fun encode(s: AiSession): ByteArray {
        val raw = encodeObject(s).toString().toByteArray(Charsets.UTF_8)
        decode(raw)
        return raw
    }
    private fun encodeObject(s: AiSession): JsonObject = buildJsonObject {
            val hasActionStates = s.committedActionFingerprints.isNotEmpty() ||
                s.undoneActionFingerprints.isNotEmpty() ||
                s.inactive.any { slot -> slot.committedActionFingerprints.isNotEmpty() || slot.undoneActionFingerprints.isNotEmpty() }
            val hasActionCards = s.lines.any { it.actionCards.isNotEmpty() } ||
                s.inactive.any { slot -> slot.lines.any { it.actionCards.isNotEmpty() } }
            val hasCompletion = s.lines.any { it.completionShotId != null } ||
                s.inactive.any { slot -> slot.lines.any { it.completionShotId != null } }
            put("schema", when {
                hasActionStates -> 10
                hasActionCards -> 9
                s.unfinished != null || s.otherDraft != null -> 8
                hasCompletion -> 7
                else -> 6
            })
            put("model", s.modelId)
            require(s.inactive.size <= 1 && s.inactive.all { it.inactive.isEmpty() && it.epoch == s.epoch && it.modelId != s.modelId })
            put("inactive", JsonArray(s.inactive.map(::encodeObject))); put("ocr", AiOcrRecords.encode(s.ocr)); put("epoch", s.epoch); put("draft", s.draft)
            put("draftAttachments", AiAttachmentConversation.encode(s.draftAttachments))
            put("hoyiScreenshotSourceId", JsonNull)
            s.unfinished?.let { turn ->
                put("unfinished", buildJsonObject {
                    put("question", turn.question)
                    put("answer", turn.answer)
                    put("truncated", turn.truncated)
                    put("attachments", AiAttachmentConversation.encode(turn.attachments))
                    put("writeStarted", turn.writeStarted)
                    put("completionReview", turn.completionReview)
                })
            }
            s.otherDraft?.let { draft ->
                put("otherDraft", buildJsonObject {
                    put("text", draft.text)
                    put("attachments", AiAttachmentConversation.encode(draft.attachments))
                })
            }
            put("lines", buildJsonArray {
                s.lines.forEach { line ->
                    add(buildJsonObject {
                        put("user", line.user)
                        put("text", line.text)
                        put("attachments", AiAttachmentConversation.encode(line.attachments))
                        put("curveCards", JsonArray(line.curveCards.map { card -> Json.parseToJsonElement(card.encode().toString()) }))
                        if (line.actionCards.isNotEmpty()) {
                            put("actionCards", JsonArray(line.actionCards.map { card -> Json.parseToJsonElement(card.encode().toString()) }))
                        }
                        line.completionShotId?.let { put("completionShotId", it) }
                    })
                }
            })
            put("context", buildJsonObject {
                put("summary", s.protocol.summary?.let(::JsonPrimitive) ?: JsonNull)
                put("coveredLines", s.protocol.coveredLines)
                put("reportedInput", s.protocol.reportedInput?.let(::JsonPrimitive) ?: JsonNull)
                put("reportedOutput", s.protocol.reportedOutput)
            })
            put("protocol", JsonArray(s.protocol.messages)); put("usage", Json.parseToJsonElement(AiUsageCodec.encode(s.usage)))
            if (s.committedActionFingerprints.isNotEmpty()) {
                put("committedActions", JsonArray(s.committedActionFingerprints.sorted().map(::JsonPrimitive)))
            }
            if (s.undoneActionFingerprints.isNotEmpty()) {
                put("undoneActions", JsonArray(s.undoneActionFingerprints.sorted().map(::JsonPrimitive)))
            }
        }
    internal fun resolveHoyiScreenshotSource(id: String?, draftAttachments: List<AiAttachment>, lines: List<AiChatLine>): AiAttachment? {
        if (id == null) return null
        val matches = (draftAttachments + lines.flatMap { it.attachments }).filter { it.id == id }
        val source = matches.firstOrNull() ?: error("Missing screenshot source")
        require(source.kind == AiAttachmentKind.IMAGE)
        require(matches.all { it.kind == source.kind && it.name == source.name && it.mimeType == source.mimeType && it.size == source.size })
        return source
    }
    fun decode(raw: ByteArray): AiSession {
        require(raw.size <= MAX_BYTES)
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString()
        return decodeObject(Json.parseToJsonElement(text).jsonObject, true)
    }
    private fun decodeObject(o: JsonObject, allowInactive: Boolean): AiSession {
        val schema = o.getValue("schema").jsonPrimitive.int
        require(schema in 1..10)
        val expected = buildSet {
            addAll(setOf("schema", "epoch", "draft", "lines", "protocol", "usage"))
            if (schema >= 2) add("context")
            if (schema >= 3) add("draftAttachments")
            if (schema >= 4) addAll(setOf("model", "inactive", "ocr"))
            if (schema >= 6) add("hoyiScreenshotSourceId")
            if (schema == 8) {
                require("unfinished" in o || "otherDraft" in o)
            }
            if (schema >= 8) {
                if ("unfinished" in o) add("unfinished")
                if ("otherDraft" in o) add("otherDraft")
            }
            if (schema >= 10) {
                if ("committedActions" in o) add("committedActions")
                if ("undoneActions" in o) add("undoneActions")
            }
        }
        require(o.keys == expected)
        fun string(obj: JsonObject, name: String) = (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("Invalid session")
        val epoch = string(o, "epoch"); require(epoch.matches(Regex("[a-f0-9-]{36}")))
        val modelId = if (schema >= 4) string(o, "model") else AiModelPolicy.FLASH
        AiModelPolicy.known(modelId)
        val inactive = if (schema >= 4) o.getValue("inactive").jsonArray.let { values ->
            require(values.size <= if (allowInactive) 1 else 0)
            values.map { decodeObject(it.jsonObject, false) }.also { slots -> require(slots.all { it.epoch == epoch && it.modelId != modelId }) }
        } else emptyList()
        val draft = string(o, "draft"); require(draft.length <= AiChatPolicy.INPUT_CHARS)
        val lines = o.getValue("lines").jsonArray.map { element ->
            val line = element.jsonObject
            val fields = setOf("user", "text") + (if (schema >= 3) setOf("attachments") else emptySet()) +
                (if (schema >= 5) setOf("curveCards") else emptySet())
            val completionShotId = if (schema >= 7 && "completionShotId" in line) string(line, "completionShotId") else null
            val hasLineActions = schema >= 9 && "actionCards" in line
            val expectedFields = fields +
                (if (completionShotId != null) setOf("completionShotId") else emptySet()) +
                (if (hasLineActions) setOf("actionCards") else emptySet())
            require(line.keys == expectedFields)
            val user = (line["user"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("Invalid session")
            val cards = if (schema >= 5) line.getValue("curveCards").jsonArray.let { values ->
                require(values.size <= AiCurveCard.MAX_CARDS_PER_TURN + 1)
                values.map { AiCurveCard.decode(org.json.JSONObject(it.toString())) }
            } else emptyList()
            val actionCards = if (hasLineActions) line.getValue("actionCards").jsonArray.let { values ->
                require(values.size in 1..AiActionCard.MAX_CARDS_PER_TURN)
                values.map { AiActionCard.decode(org.json.JSONObject(it.toString())) }.also { decoded ->
                    require(decoded.map { it.fingerprint }.distinct().size == decoded.size)
                }
            } else emptyList()
            require(!user || (cards.isEmpty() && actionCards.isEmpty()))
            require(cards.count { it.kind != AiCurveCard.Kind.RECOMMENDATION } <= 1)
            val references = cards.filter { it.kind == AiCurveCard.Kind.RECOMMENDATION }
            require(references.size <= AiCurveCard.MAX_CARDS_PER_TURN && references.map { it.id }.distinct().size == references.size)
            AiChatLine(user, string(line, "text"), AiAttachmentConversation.decode(line["attachments"]).also { require(user || it.isEmpty()) }, cards, completionShotId, actionCards)
        }
        require(lines.size % 2 == 0 && lines.size <= 20000)
        require(lines.withIndex().all { (i, l) -> l.user == (i % 2 == 0) && l.text.isNotBlank() && l.text.length <= if (l.user) AiChatPolicy.INPUT_CHARS else AiChatPolicy.OUTPUT_CHARS })
        require(lines.sumOf { it.text.length.toLong() } <= AiContextPolicy.TRANSCRIPT_CHARS)
        val context = o["context"] as? JsonObject
        if (schema != 1) require(context != null && context.keys == setOf("summary", "coveredLines", "reportedInput", "reportedOutput"))
        val protocol = AiProtocolHistory.checked(o.getValue("protocol").jsonArray.map { it.jsonObject },
            summary = context?.get("summary")?.takeUnless { it == JsonNull }?.let { (it as JsonPrimitive).also { p -> require(p.isString) }.content },
            coveredLines = context?.get("coveredLines")?.jsonPrimitive?.int ?: 0,
            reportedInput = context?.get("reportedInput")?.takeUnless { it == JsonNull }?.jsonPrimitive?.long,
            reportedOutput = context?.get("reportedOutput")?.jsonPrimitive?.long ?: 0, modelId = modelId)
        require(AiContextPolicy.matches(protocol, lines))
        val usage = o.getValue("usage").jsonObject
        require(usage.keys == setOf("schema", "since", "incomplete", "searches", "searchNonempty", "searchEmpty", "searchFailed", "models"))
        require(usage.getValue("models").jsonArray.all { it.jsonObject.keys == setOf("model", "requests", "reported", "input", "output", "cacheHit", "cacheMiss", "cacheReported") })
        val draftAttachments = AiAttachmentConversation.decode(o["draftAttachments"])
        val sourceId = if (schema >= 6) o.getValue("hoyiScreenshotSourceId").let { value ->
            if (value == JsonNull) null else (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("Invalid screenshot binding")
        } else null
        // Legacy binding is validated for compatibility only, never restored as a routing mode.
        resolveHoyiScreenshotSource(sourceId, draftAttachments, lines)
        val unfinished = o["unfinished"]?.jsonObject?.let { turn ->
            require(turn.keys == setOf("question", "answer", "truncated", "attachments", "writeStarted", "completionReview"))
            val question = string(turn, "question")
            val answer = string(turn, "answer")
            require(question.isNotBlank() && question.length <= AiChatPolicy.INPUT_CHARS && answer.length <= AiStreamPreview.CONTENT_CHARS)
            fun flag(name: String) = turn.getValue(name).jsonPrimitive.let { require(!it.isString); it.boolean }
            val attachments = AiAttachmentConversation.decode(turn["attachments"])
            val writeStarted = flag("writeStarted")
            val completionReview = flag("completionReview")
            val truncated = flag("truncated")
            require(writeStarted || (answer.isEmpty() && !truncated))
            require(!completionReview || attachments.isEmpty())
            AiUnfinishedTurn(question, answer, truncated, attachments, writeStarted, completionReview)
        }
        val otherDraft = o["otherDraft"]?.jsonObject?.let { value ->
            require(value.keys == setOf("text", "attachments"))
            val text = string(value, "text"); require(text.length <= AiChatPolicy.INPUT_CHARS)
            val attachments = AiAttachmentConversation.decode(value["attachments"])
            require(text.isNotEmpty() || attachments.isNotEmpty())
            AiSavedComposer(text, attachments)
        }
        fun decodeFingerprints(field: String): Set<String> {
            val arr = o[field]?.jsonArray ?: return emptySet()
            require(arr.size <= 2000)
            return arr.map { elem ->
                val prim = elem as? JsonPrimitive ?: error("Invalid action fingerprint")
                require(prim.isString && prim.content.isNotBlank() && prim.content.length <= 256)
                prim.content
            }.toSet()
        }
        val committedActions = if (schema >= 10) decodeFingerprints("committedActions") else emptySet()
        val undoneActions = if (schema >= 10) decodeFingerprints("undoneActions") else emptySet()
        return AiSession(epoch, lines, protocol, draft, AiUsageCodec.decode(usage.toString()), draftAttachments, inactive,
            if (schema >= 4) AiOcrRecords.decode(o["ocr"]) else emptyList(), unfinished, otherDraft,
            committedActions, undoneActions)
    }
}
internal interface AiSessionStorage {
    fun read(): ByteArray?
    /** Atomically retain either the previous record or a complete replacement, never partial bytes.
     * A thrown failure means completion could not be confirmed, not necessarily rollback.
     */
    fun write(bytes: ByteArray)
    /** Preserve exact ciphertext in a separate no-backup file and verify it before allowing recovery. */
    fun preserveUnreadable(): Boolean = false
}
internal object AiSessionCipher {
    private val aad = "openhoyi:ai-session:v1".toByteArray(Charsets.UTF_8)
    fun encrypt(key: SecretKey, plain: ByteArray): ByteArray {
        require(plain.size <= AiSessionCodec.MAX_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key); cipher.updateAAD(aad)
        require(cipher.iv.size == 12)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }
    fun decrypt(key: SecretKey, bytes: ByteArray): ByteArray {
        require(bytes.size in 29..AiSessionCodec.MAX_BYTES + 29 && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(aad)
        return cipher.doFinal(bytes.copyOfRange(13, bytes.size))
    }
}
internal sealed class AiSessionLoad {
    object Empty : AiSessionLoad()
    object Unavailable : AiSessionLoad()
    class Ready(val session: AiSession) : AiSessionLoad()
}
/** A failed load fences writes. Only an explicit new conversation can replace unreadable data. */
internal class AiSessionStore(private val storage: AiSessionStorage, private val keys: AiKeySource) {
    constructor(context: Context) : this(AndroidAiSessionStorage(context), AndroidAiKeySource("io.openhoyi.mobile.ai_session.v1"))
    private var writable = false
    @Synchronized fun needsRecovery(): Boolean = !writable
    private var hasBytes = false
    @Synchronized fun load(epoch: String): AiSessionLoad = try {
        hasBytes = true // An unreadable file must never be mistaken for a first save.
        val bytes = storage.read(); hasBytes = bytes != null
        if (bytes == null) { writable = true; AiSessionLoad.Empty }
        else {
            val plain = AiSessionCipher.decrypt(keys.existing() ?: error("Missing session key"), bytes)
            val session = try { AiSessionCodec.decode(plain) } finally { plain.fill(0) }
            writable = true
            if (session.epoch == epoch) AiSessionLoad.Ready(session) else AiSessionLoad.Empty
        }
    } catch (_: Exception) { writable = false; AiSessionLoad.Unavailable }
    @Synchronized fun save(session: AiSession): Boolean {
        if (!writable) return false
        return runCatching {
            val plain = AiSessionCodec.encode(session)
            try {
                // Existing ciphertext never licenses silently creating a missing alias.
                val key = keys.existing() ?: if (!hasBytes) keys.create() else error("Missing session key")
                storage.write(AiSessionCipher.encrypt(key, plain))
            } finally { plain.fill(0) }
            hasBytes = true; writable = true
        }.isSuccess
    }
    /** Only after the owner confirms preservation and a new conversation, never an automatic retry. */
    @Synchronized fun recover(session: AiSession): Boolean {
        if (writable) return false
        return runCatching {
            val plain = AiSessionCodec.encode(session)
            try {
                // No alias creation and no active-file write before verified preservation.
                check(storage.preserveUnreadable())
                val key = keys.existing() ?: keys.create()
                storage.write(AiSessionCipher.encrypt(key, plain))
            } finally { plain.fill(0) }
            hasBytes = true; writable = true
        }.isSuccess
    }
}
internal class AndroidAiSessionStorage(private val directory: File) : AiSessionStorage {
    constructor(context: Context) : this(context.applicationContext.noBackupFilesDir)
    private val file by lazy { AtomicFile(File(directory, "ai_current_session_v1")) }
    override fun preserveUnreadable(): Boolean = runCatching {
        val bytes = read() ?: return false
        val archive = AtomicFile(File(directory, "ai_session_quarantine_" + java.util.UUID.randomUUID()))
        val stream = archive.startWrite()
        try { stream.write(bytes); stream.fd.sync(); archive.finishWrite(stream) }
        catch (e: Exception) { archive.failWrite(stream); throw e }
        archive.openRead().use { input ->
            // Only ciphertext is buffered. Bound the verification read independently too.
            val verified = ByteArray(bytes.size)
            var offset = 0
            while (offset < verified.size) {
                val count = input.read(verified, offset, verified.size - offset)
                check(count > 0); offset += count
            }
            check(input.read() == -1 && verified.contentEquals(bytes))
        }
        true
    }.getOrDefault(false)
    override fun read(): ByteArray? {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        return file.openRead().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                require(output.size() + count <= AiSessionCodec.MAX_BYTES + 29)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }
    override fun write(bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes); stream.fd.sync(); file.finishWrite(stream)
            // AtomicFile may log rather than throw on a failed rename; do not report that as saved.
            check(read()?.contentEquals(bytes) == true)
        }
        catch (e: Exception) { file.failWrite(stream); throw e }
    }
}
