package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.mcp.OpenMcpScope
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class OpenMcpPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).commit()
        }

    companion object {
        const val PREFS_NAME = "open_mcp_service"
        private const val KEY_ENABLED = "enabled"
    }
}

/**
 * Persistent store for Open MCP serverId and authorized client Bearer tokens (stored as SHA-256 hashes).
 * Intentionally excluded from AppBackupSpec so Bearer tokens never leak into exported backups.
 */
internal class OpenMcpClientStore(
    private val storage: Storage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class ClientRecord(
        val clientId: String,
        val clientName: String,
        val clientAppId: String = "",
        val source: String = SOURCE_MANUAL,
        val tokenHash: String,
        val tokenPreview: String,
        val scopes: Set<OpenMcpScope>,
        val createdAtMs: Long,
        val lastUsedAtMs: Long = 0L,
    )

    private var serverId: String = ""
    private val clients = LinkedHashMap<String, ClientRecord>()

    init {
        load()
    }

    @Synchronized
    fun serverId(): String {
        if (serverId.isBlank()) {
            serverId = "ohmcp-srv-${UUID.randomUUID().toString().replace("-", "").take(16)}"
            persistLocked()
        }
        return serverId
    }

    @Synchronized
    fun listClients(): List<ClientRecord> = clients.values.toList()

    @Synchronized
    fun findClient(clientId: String): ClientRecord? = clients[clientId]

    @Synchronized
    fun authenticate(rawToken: String): ClientRecord? {
        if (rawToken.isBlank()) return null
        val hash = OpenMcpProtocol.sha256Hex(rawToken)
        for (client in clients.values) {
            if (OpenMcpProtocol.constantTimeEquals(client.tokenHash, hash)) {
                return client
            }
        }
        return null
    }

    @Synchronized
    fun registerClient(
        clientId: String,
        clientName: String,
        clientAppId: String,
        source: String,
        rawToken: String,
        scopes: Set<OpenMcpScope>,
        createdAtMs: Long = clock(),
    ): ClientRecord {
        val cleanName = clientName.trim().ifEmpty { clientId }.take(64)
        val effectiveScopes = (scopes + OpenMcpScope.READ)
        val record = ClientRecord(
            clientId = clientId,
            clientName = cleanName,
            clientAppId = clientAppId.trim().take(80),
            source = source,
            tokenHash = OpenMcpProtocol.sha256Hex(rawToken),
            tokenPreview = OpenMcpProtocol.tokenPrefix(rawToken),
            scopes = effectiveScopes,
            createdAtMs = createdAtMs,
            lastUsedAtMs = 0L,
        )
        clients[clientId] = record
        persistLocked()
        return record
    }

    @Synchronized
    fun createManualClient(
        clientName: String,
        scopes: Set<OpenMcpScope>,
    ): Pair<ClientRecord, String> {
        val clientId = "manual-${UUID.randomUUID().toString().take(8)}"
        val rawToken = OpenMcpProtocol.generateBearerToken()
        val rec = registerClient(
            clientId = clientId,
            clientName = clientName,
            clientAppId = "manual",
            source = SOURCE_MANUAL,
            rawToken = rawToken,
            scopes = scopes,
        )
        return rec to rawToken
    }

    @Synchronized
    fun updateScopes(clientId: String, scopes: Set<OpenMcpScope>): ClientRecord? {
        val existing = clients[clientId] ?: return null
        val updated = existing.copy(scopes = scopes + OpenMcpScope.READ)
        clients[clientId] = updated
        persistLocked()
        return updated
    }

    @Synchronized
    fun recordActivity(clientId: String, atMs: Long = clock()) {
        val existing = clients[clientId] ?: return
        // Throttle persistence to avoid disk churn on rapid MCP tool bursts.
        val updated = existing.copy(lastUsedAtMs = atMs)
        clients[clientId] = updated
        if (atMs - existing.lastUsedAtMs >= 15_000L) {
            persistLocked()
        }
    }

    @Synchronized
    fun revokeClient(clientId: String): Boolean {
        val removed = clients.remove(clientId) ?: return false
        persistLocked()
        return removed.clientId.isNotEmpty()
    }

    private fun load() {
        val raw = runCatching { storage.read() }.getOrNull() ?: return
        if (raw.isBlank()) return
        runCatching {
            val root = JSONObject(raw)
            serverId = root.optString("serverId", "")
            val arr = root.optJSONArray("clients") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val cid = obj.optString("clientId", "").ifBlank { continue }
                val hash = obj.optString("tokenHash", "").ifBlank { continue }
                val scopeList = mutableListOf<String>()
                val sa = obj.optJSONArray("scopes")
                if (sa != null) {
                    for (j in 0 until sa.length()) scopeList += sa.optString(j, "")
                }
                clients[cid] = ClientRecord(
                    clientId = cid,
                    clientName = obj.optString("clientName", cid),
                    clientAppId = obj.optString("clientAppId", ""),
                    source = obj.optString("source", SOURCE_MANUAL),
                    tokenHash = hash,
                    tokenPreview = obj.optString("tokenPreview", "ohmcp_..."),
                    scopes = OpenMcpScope.parseList(scopeList),
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    lastUsedAtMs = obj.optLong("lastUsedAtMs", 0L),
                )
            }
        }
    }

    private fun persistLocked() {
        val arr = JSONArray()
        for (c in clients.values) {
            arr.put(
                JSONObject()
                    .put("clientId", c.clientId)
                    .put("clientName", c.clientName)
                    .put("clientAppId", c.clientAppId)
                    .put("source", c.source)
                    .put("tokenHash", c.tokenHash)
                    .put("tokenPreview", c.tokenPreview)
                    .put("scopes", JSONArray(c.scopes.map { it.wire }))
                    .put("createdAtMs", c.createdAtMs)
                    .put("lastUsedAtMs", c.lastUsedAtMs),
            )
        }
        val root = JSONObject()
            .put("schema", 1)
            .put("serverId", serverId)
            .put("clients", arr)
        storage.write(root.toString())
    }

    companion object {
        const val FILE_NAME = "open_mcp_clients_v1.json"
        const val SOURCE_PAIRED = "paired"
        const val SOURCE_MANUAL = "manual"
    }
}

/**
 * Bounded persistent inbox for external MCP proposals awaiting explicit user confirmation in native editors.
 */
internal class OpenMcpProposalInbox(
    private val storage: Storage,
    private val maxItems: Int = MAX_ITEMS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    enum class Domain { CURVE, BEAN, SEQUENCE, BREW_REVIEW }
    enum class Status(val wire: String) {
        PENDING("pending"),
        ACCEPTED("accepted"),
        DISMISSED("dismissed"),
        EXPIRED("expired"),
    }

    data class Entry(
        val proposalId: String,
        val domain: Domain,
        val operation: String,
        val title: String,
        val summary: String,
        val clientId: String,
        val clientName: String,
        val cardJson: String,
        val status: Status,
        val createdAtMs: Long,
        val resolvedAtMs: Long? = null,
    )

    private val entries = LinkedHashMap<String, Entry>()

    init {
        load()
    }

    @Synchronized
    fun enqueue(
        domain: Domain,
        operation: String,
        title: String,
        summary: String,
        clientId: String,
        clientName: String,
        cardJson: String,
    ): Entry {
        val now = clock()
        val id = "prop-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val entry = Entry(
            proposalId = id,
            domain = domain,
            operation = operation,
            title = title.take(120),
            summary = summary.take(300),
            clientId = clientId,
            clientName = clientName.take(64),
            cardJson = cardJson,
            status = Status.PENDING,
            createdAtMs = now,
        )
        entries[id] = entry
        trimLocked()
        persistLocked()
        return entry
    }

    @Synchronized
    fun find(proposalId: String): Entry? = entries[proposalId]

    @Synchronized
    fun pendingEntries(): List<Entry> = entries.values
        .filter { it.status == Status.PENDING }
        .sortedByDescending { it.createdAtMs }

    @Synchronized
    fun allEntries(): List<Entry> = entries.values.sortedByDescending { it.createdAtMs }

    @Synchronized
    fun markResolved(proposalId: String, status: Status): Entry? {
        require(status != Status.PENDING)
        val existing = entries[proposalId] ?: return null
        if (existing.status != Status.PENDING) return existing
        val updated = existing.copy(status = status, resolvedAtMs = clock())
        entries[proposalId] = updated
        persistLocked()
        return updated
    }

    private fun trimLocked() {
        while (entries.size > maxItems) {
            val oldestResolved = entries.values.firstOrNull { it.status != Status.PENDING }
            val victim = oldestResolved ?: entries.values.first()
            entries.remove(victim.proposalId)
        }
    }

    private fun load() {
        val raw = runCatching { storage.read() }.getOrNull() ?: return
        if (raw.isBlank()) return
        runCatching {
            val arr = JSONObject(raw).optJSONArray("entries") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("proposalId", "").ifBlank { continue }
                val domain = runCatching { Domain.valueOf(o.getString("domain")) }.getOrNull() ?: continue
                val status = runCatching { Status.valueOf(o.getString("status")) }.getOrNull() ?: Status.PENDING
                entries[id] = Entry(
                    proposalId = id,
                    domain = domain,
                    operation = o.optString("operation", ""),
                    title = o.optString("title", ""),
                    summary = o.optString("summary", ""),
                    clientId = o.optString("clientId", ""),
                    clientName = o.optString("clientName", ""),
                    cardJson = o.optString("cardJson", ""),
                    status = status,
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    resolvedAtMs = if (o.isNull("resolvedAtMs")) null else o.optLong("resolvedAtMs"),
                )
            }
            trimLocked()
        }
    }

    private fun persistLocked() {
        val arr = JSONArray()
        for (e in entries.values) {
            arr.put(
                JSONObject()
                    .put("proposalId", e.proposalId)
                    .put("domain", e.domain.name)
                    .put("operation", e.operation)
                    .put("title", e.title)
                    .put("summary", e.summary)
                    .put("clientId", e.clientId)
                    .put("clientName", e.clientName)
                    .put("cardJson", e.cardJson)
                    .put("status", e.status.name)
                    .put("createdAtMs", e.createdAtMs)
                    .put("resolvedAtMs", e.resolvedAtMs ?: JSONObject.NULL),
            )
        }
        storage.write(JSONObject().put("schema", 1).put("entries", arr).toString())
    }

    companion object {
        const val FILE_NAME = "open_mcp_proposals_v1.json"
        const val MAX_ITEMS = 20
    }
}

/**
 * Bounded local write-audit log recording every external MCP proposal and direct write operation.
 */
internal class OpenMcpAuditLog(
    private val storage: Storage,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class Entry(
        val timestampMs: Long,
        val clientId: String,
        val clientName: String,
        val scope: String,
        val toolName: String,
        val targetId: String,
        val summary: String,
        val outcome: String,
    )

    private val entries = ArrayDeque<Entry>()

    init {
        load()
    }

    @Synchronized
    fun record(
        clientId: String,
        clientName: String,
        scope: OpenMcpScope,
        toolName: String,
        targetId: String,
        summary: String,
        outcome: String,
    ): Entry {
        val entry = Entry(
            timestampMs = clock(),
            clientId = clientId,
            clientName = clientName.take(64),
            scope = scope.wire,
            toolName = toolName,
            targetId = targetId.take(80),
            summary = summary.take(200),
            outcome = outcome.take(40),
        )
        entries.addLast(entry)
        while (entries.size > maxEntries) entries.removeFirst()
        persistLocked()
        return entry
    }

    @Synchronized
    fun recent(limit: Int = 50): List<Entry> =
        entries.asReversed().take(limit.coerceIn(1, maxEntries))

    private fun load() {
        val raw = runCatching { storage.read() }.getOrNull() ?: return
        if (raw.isBlank()) return
        runCatching {
            val arr = JSONObject(raw).optJSONArray("entries") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                entries.addLast(
                    Entry(
                        timestampMs = o.optLong("timestampMs", 0L),
                        clientId = o.optString("clientId", ""),
                        clientName = o.optString("clientName", ""),
                        scope = o.optString("scope", ""),
                        toolName = o.optString("toolName", ""),
                        targetId = o.optString("targetId", ""),
                        summary = o.optString("summary", ""),
                        outcome = o.optString("outcome", ""),
                    ),
                )
            }
            while (entries.size > maxEntries) entries.removeFirst()
        }
    }

    private fun persistLocked() {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("timestampMs", e.timestampMs)
                    .put("clientId", e.clientId)
                    .put("clientName", e.clientName)
                    .put("scope", e.scope)
                    .put("toolName", e.toolName)
                    .put("targetId", e.targetId)
                    .put("summary", e.summary)
                    .put("outcome", e.outcome),
            )
        }
        storage.write(JSONObject().put("schema", 1).put("entries", arr).toString())
    }

    companion object {
        const val FILE_NAME = "open_mcp_audit_v1.json"
        const val MAX_ENTRIES = 200
    }
}
