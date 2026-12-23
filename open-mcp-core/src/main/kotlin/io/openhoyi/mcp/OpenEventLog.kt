package io.openhoyi.mcp

import org.json.JSONArray
import org.json.JSONObject

data class OpenEvent(
    val seq: Long,
    val type: String,
    val occurredAtMs: Long,
    val shotId: String? = null,
    val proposalId: String? = null,
    val summary: JSONObject = JSONObject(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("seq", seq)
        .put("type", type)
        .put("occurredAtMs", occurredAtMs)
        .put("shotId", shotId ?: JSONObject.NULL)
        .put("proposalId", proposalId ?: JSONObject.NULL)
        .put("summary", JSONObject(summary.toString()))

    companion object {
        fun fromJson(obj: JSONObject): OpenEvent? = runCatching {
            val seq = obj.getLong("seq")
            val type = obj.getString("type")
            val occurredAtMs = obj.getLong("occurredAtMs")
            val shotId = if (obj.isNull("shotId")) null else obj.optString("shotId", "").ifEmpty { null }
            val proposalId = if (obj.isNull("proposalId")) null else obj.optString("proposalId", "").ifEmpty { null }
            val summary = obj.optJSONObject("summary") ?: JSONObject()
            OpenEvent(seq, type, occurredAtMs, shotId, proposalId, summary)
        }.getOrNull()
    }
}

/**
 * Bounded, monotonically sequenced event log backing both SSE Last-Event-ID replay and recent_events queries.
 */
class OpenEventLog(
    private val storage: Storage? = null,
    private val maxSize: Int = OpenMcpProtocol.MAX_EVENT_LOG_SIZE,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    private val lock = Any()
    private var nextSeq: Long = 1L
    private val events = ArrayDeque<OpenEvent>()

    init {
        loadFromStorage()
    }

    private fun loadFromStorage() {
        val raw = runCatching { storage?.read() }.getOrNull() ?: return
        if (raw.isBlank()) return
        runCatching {
            val root = JSONObject(raw)
            val storedNext = root.optLong("nextSeq", 1L)
            val arr = root.optJSONArray("events") ?: JSONArray()
            var maxSeen = 0L
            for (i in 0 until arr.length()) {
                val ev = OpenEvent.fromJson(arr.getJSONObject(i)) ?: continue
                events.addLast(ev)
                if (ev.seq > maxSeen) maxSeen = ev.seq
            }
            while (events.size > maxSize) events.removeFirst()
            nextSeq = maxOf(storedNext, maxSeen + 1L, 1L)
        }
    }

    private fun persistLocked() {
        val s = storage ?: return
        val arr = JSONArray()
        for (ev in events) arr.put(ev.toJson())
        val root = JSONObject()
            .put("schema", 1)
            .put("nextSeq", nextSeq)
            .put("events", arr)
        runCatching { s.write(root.toString()) }
    }

    fun append(
        type: String,
        shotId: String? = null,
        proposalId: String? = null,
        summary: JSONObject = JSONObject(),
        occurredAtMs: Long = clock(),
    ): OpenEvent = synchronized(lock) {
        val ev = OpenEvent(
            seq = nextSeq++,
            type = type,
            occurredAtMs = occurredAtMs,
            shotId = shotId,
            proposalId = proposalId,
            summary = JSONObject(summary.toString()),
        )
        events.addLast(ev)
        while (events.size > maxSize) events.removeFirst()
        persistLocked()
        ev
    }

    fun since(afterSeq: Long, limit: Int = 50): List<OpenEvent> = synchronized(lock) {
        val boundedLimit = limit.coerceIn(1, maxSize)
        events.asSequence()
            .filter { it.seq > afterSeq }
            .take(boundedLimit)
            .toList()
    }

    fun latest(limit: Int = 20): List<OpenEvent> = synchronized(lock) {
        val boundedLimit = limit.coerceIn(1, maxSize)
        val dropCount = (events.size - boundedLimit).coerceAtLeast(0)
        events.drop(dropCount)
    }

    fun latestSeq(): Long = synchronized(lock) { (nextSeq - 1L).coerceAtLeast(0L) }
}
