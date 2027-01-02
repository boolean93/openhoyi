package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/**
 * Durable cross-app sync link & watermark store (`files/bean_sync_links_v1.json`).
 * Included in AppBackupSpec.CORE_FILES so restoring a backup onto a new tablet preserves
 * linkId <-> (localBeanId, localBatchId) mappings and prevents duplicate beans or double deductions.
 * Contains NO auth tokens or pairing secrets (those live in BeanSyncSecretsStore, excluded from backup).
 */
internal class BeanSyncLinkStore(private val storage: Storage) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class BeanLink(
        val linkId: String,
        val localBeanId: String,
        val localBatchId: String,
        val externalBeanId: String = "",
        val peerId: String = "",
        val linkedAtMs: Long = 0L,
    )

    data class PeerShotState(
        val shotId: String,
        val linkId: String,
        val syncedAtMs: Long,
        val revertedPushed: Boolean = false,
        val lastNotesUpdatedAtMs: Long = 0L,
    )

    data class PeerLinkBaseline(
        val linkId: String,
        val baselineEventIndex: Int,
        val baselineEventIds: Set<String> = emptySet(),
        val baselineShotIds: Set<String> = emptySet(),
        val linkedAtMs: Long = 0L,
    )

    data class PeerCursor(
        val peerId: String,
        val lastEventSeq: Long = 0L,
        val lastBrewSeq: Long = 0L,
        val lastSyncMs: Long = 0L,
        val lastSyncSummary: String = "",
        val syncedShots: Map<String, PeerShotState> = emptyMap(),
        val linkBaselines: Map<String, PeerLinkBaseline> = emptyMap(),
        val clientSubmittedEventIds: Set<String> = emptySet(),
    )

    private data class State(
        val links: LinkedHashMap<String, BeanLink>,
        val peers: LinkedHashMap<String, PeerCursor>,
        val serverEventSeq: Long,
        val serverBrewSeq: Long,
    )

    private var state: State = storage.read()?.let(::decode)
        ?: State(linkedMapOf(), linkedMapOf(), 0L, 0L)

    @Synchronized
    fun allLinks(): List<BeanLink> = state.links.values.toList()

    @Synchronized
    fun findLink(linkId: String): BeanLink? = state.links[linkId]

    @Synchronized
    fun findLinkByBatch(localBatchId: String): BeanLink? =
        state.links.values.firstOrNull { it.localBatchId == localBatchId }

    @Synchronized
    fun findLinkByExternalBean(externalBeanId: String): BeanLink? =
        externalBeanId.takeIf(String::isNotBlank)?.let { id ->
            state.links.values.firstOrNull { it.externalBeanId == id }
        }

    @Synchronized
    fun upsertLink(link: BeanLink) {
        require(link.linkId.isNotBlank() && link.localBeanId.isNotBlank() && link.localBatchId.isNotBlank()) {
            "Invalid bean sync link"
        }
        val nextLinks = LinkedHashMap(state.links)
        nextLinks[link.linkId] = link
        commit(state.copy(links = nextLinks))
    }

    @Synchronized
    fun removeLinksForPeer(peerId: String) {
        val nextPeers = LinkedHashMap(state.peers)
        if (nextPeers.remove(peerId) != null) {
            commit(state.copy(peers = nextPeers))
        }
    }

    @Synchronized
    fun peerCursor(peerId: String): PeerCursor = state.peers[peerId] ?: PeerCursor(peerId)

    @Synchronized
    fun allPeerCursors(): List<PeerCursor> = state.peers.values.toList()

    @Synchronized
    fun currentEventSeq(): Long = state.serverEventSeq

    @Synchronized
    fun currentBrewSeq(): Long = state.serverBrewSeq

    @Synchronized
    fun nextEventSeq(minValue: Long): Long {
        val next = maxOf(state.serverEventSeq, minValue)
        if (next != state.serverEventSeq) {
            commit(state.copy(serverEventSeq = next))
        }
        return next
    }

    @Synchronized
    fun bumpBrewSeq(): Long {
        val next = state.serverBrewSeq + 1L
        commit(state.copy(serverBrewSeq = next))
        return next
    }

    @Synchronized
    fun recordPeerLinkBaselineIfAbsent(peerId: String, baseline: PeerLinkBaseline) {
        if (peerId.isBlank() || baseline.linkId.isBlank()) return
        val cur = state.peers[peerId] ?: PeerCursor(peerId)
        if (cur.linkBaselines.containsKey(baseline.linkId)) return
        val nextBaselines = LinkedHashMap(cur.linkBaselines)
        nextBaselines[baseline.linkId] = baseline
        val nextPeers = LinkedHashMap(state.peers)
        nextPeers[peerId] = cur.copy(linkBaselines = nextBaselines)
        commit(state.copy(peers = nextPeers))
    }

    @Synchronized
    fun recordPeerShotsSynced(
        peerId: String,
        synced: List<PeerShotState>,
        revertedShotIds: List<String>,
    ) {
        if (synced.isEmpty() && revertedShotIds.isEmpty()) return
        val cur = state.peers[peerId] ?: PeerCursor(peerId)
        val shots = LinkedHashMap(cur.syncedShots)
        synced.forEach { shots[it.shotId] = it }
        revertedShotIds.forEach { sid ->
            val existing = shots[sid]
            if (existing != null && !existing.revertedPushed) {
                shots[sid] = existing.copy(revertedPushed = true)
            }
        }
        val nextPeers = LinkedHashMap(state.peers)
        nextPeers[peerId] = cur.copy(syncedShots = shots)
        commit(state.copy(peers = nextPeers))
    }

    @Synchronized
    fun markPeerClientRevertedShots(
        peerId: String,
        shotIdToLinkId: Map<String, String>,
        syncedAtMs: Long,
    ) {
        if (peerId.isBlank() || shotIdToLinkId.isEmpty()) return
        val cur = state.peers[peerId] ?: PeerCursor(peerId)
        val shots = LinkedHashMap(cur.syncedShots)
        var changed = false
        for ((sid, lid) in shotIdToLinkId) {
            if (sid.isBlank()) continue
            val existing = shots[sid]
            if (existing == null) {
                shots[sid] = PeerShotState(
                    shotId = sid,
                    linkId = lid,
                    syncedAtMs = syncedAtMs,
                    revertedPushed = true,
                    lastNotesUpdatedAtMs = 0L,
                )
                changed = true
            } else if (!existing.revertedPushed) {
                shots[sid] = existing.copy(revertedPushed = true)
                changed = true
            }
        }
        if (!changed) return
        val nextPeers = LinkedHashMap(state.peers)
        nextPeers[peerId] = cur.copy(syncedShots = shots)
        commit(state.copy(peers = nextPeers))
    }

    @Synchronized
    fun recordPeerClientSubmittedEventIds(peerId: String, eventIds: Collection<String>) {
        if (peerId.isBlank() || eventIds.isEmpty()) return
        val cur = state.peers[peerId] ?: PeerCursor(peerId)
        val nextIds = LinkedHashSet(cur.clientSubmittedEventIds)
        var changed = false
        for (id in eventIds) {
            if (id.isNotBlank() && nextIds.add(id)) changed = true
        }
        if (!changed) return
        val nextPeers = LinkedHashMap(state.peers)
        nextPeers[peerId] = cur.copy(clientSubmittedEventIds = nextIds)
        commit(state.copy(peers = nextPeers))
    }

    @Synchronized
    fun commitPeerCursor(
        peerId: String,
        eventSeq: Long,
        brewSeq: Long,
        syncedAtMs: Long,
        summary: String = "",
    ) {
        val cur = state.peers[peerId] ?: PeerCursor(peerId)
        val nextPeers = LinkedHashMap(state.peers)
        nextPeers[peerId] = cur.copy(
            lastEventSeq = maxOf(cur.lastEventSeq, eventSeq),
            lastBrewSeq = maxOf(cur.lastBrewSeq, brewSeq),
            lastSyncMs = syncedAtMs,
            lastSyncSummary = summary.ifEmpty { cur.lastSyncSummary },
        )
        commit(
            state.copy(
                peers = nextPeers,
                serverEventSeq = maxOf(state.serverEventSeq, eventSeq),
                serverBrewSeq = maxOf(state.serverBrewSeq, brewSeq),
            ),
        )
    }

    private fun commit(next: State) {
        if (next == state) return
        storage.write(encode(next))
        state = next
    }

    private fun encode(s: State): String {
        val linksObj = JSONObject()
        s.links.keys.sorted().forEach { id ->
            val l = s.links.getValue(id)
            linksObj.put(
                id,
                JSONObject()
                    .put("localBeanId", l.localBeanId)
                    .put("localBatchId", l.localBatchId)
                    .put("externalBeanId", l.externalBeanId)
                    .put("peerId", l.peerId)
                    .put("linkedAtMs", l.linkedAtMs),
            )
        }
        val peersObj = JSONObject()
        s.peers.keys.sorted().forEach { pid ->
            val p = s.peers.getValue(pid)
            val shotsObj = JSONObject()
            p.syncedShots.keys.sorted().forEach { sid ->
                val st = p.syncedShots.getValue(sid)
                shotsObj.put(
                    sid,
                    JSONObject()
                        .put("linkId", st.linkId)
                        .put("syncedAtMs", st.syncedAtMs)
                        .put("revertedPushed", st.revertedPushed)
                        .put("lastNotesUpdatedAtMs", st.lastNotesUpdatedAtMs),
                )
            }
            val baselinesObj = JSONObject()
            p.linkBaselines.keys.sorted().forEach { lid ->
                val bl = p.linkBaselines.getValue(lid)
                val evArr = JSONArray()
                bl.baselineEventIds.sorted().forEach { evArr.put(it) }
                val shotArr = JSONArray()
                bl.baselineShotIds.sorted().forEach { shotArr.put(it) }
                baselinesObj.put(
                    lid,
                    JSONObject()
                        .put("baselineEventIndex", bl.baselineEventIndex)
                        .put("baselineEventIds", evArr)
                        .put("baselineShotIds", shotArr)
                        .put("linkedAtMs", bl.linkedAtMs),
                )
            }
            val peerJson = JSONObject()
                .put("lastEventSeq", p.lastEventSeq)
                .put("lastBrewSeq", p.lastBrewSeq)
                .put("lastSyncMs", p.lastSyncMs)
                .put("lastSyncSummary", p.lastSyncSummary)
                .put("syncedShots", shotsObj)
            if (baselinesObj.length() > 0) {
                peerJson.put("linkBaselines", baselinesObj)
            }
            if (p.clientSubmittedEventIds.isNotEmpty()) {
                val subArr = JSONArray()
                p.clientSubmittedEventIds.sorted().forEach { subArr.put(it) }
                peerJson.put("clientSubmittedEventIds", subArr)
            }
            peersObj.put(pid, peerJson)
        }
        val payload = JSONObject()
            .put("links", linksObj)
            .put("peers", peersObj)
            .put("serverEventSeq", s.serverEventSeq)
            .put("serverBrewSeq", s.serverBrewSeq)
        return JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("payload", payload)
            .put("checksum", checksum(payload))
            .toString()
    }

    private fun decode(raw: String): State {
        try {
            val tok = JSONTokener(raw)
            val root = tok.nextValue()
            require(root is JSONObject && tok.nextClean() == '\u0000') { "Invalid sync links JSON" }
            require(root.keys().asSequence().toSet() == setOf("schema", "payload", "checksum")) { "Unexpected root keys" }
            require((root.get("schema") as Number).toInt() == SCHEMA_VERSION) { "Unsupported sync links schema" }
            val payload = root.getJSONObject("payload")
            require(root.get("checksum") is String && root.getString("checksum") == checksum(payload)) {
                "Sync links checksum mismatch"
            }

            val links = linkedMapOf<String, BeanLink>()
            val linksObj = payload.getJSONObject("links")
            linksObj.keys().asSequence().sorted().forEach { linkId ->
                val o = linksObj.getJSONObject(linkId)
                links[linkId] = BeanLink(
                    linkId = linkId,
                    localBeanId = o.getString("localBeanId"),
                    localBatchId = o.getString("localBatchId"),
                    externalBeanId = o.optString("externalBeanId", ""),
                    peerId = o.optString("peerId", ""),
                    linkedAtMs = o.optLong("linkedAtMs", 0L),
                )
            }

            val peers = linkedMapOf<String, PeerCursor>()
            val peersObj = payload.getJSONObject("peers")
            peersObj.keys().asSequence().sorted().forEach { peerId ->
                val o = peersObj.getJSONObject(peerId)
                val shots = linkedMapOf<String, PeerShotState>()
                val shotsObj = o.optJSONObject("syncedShots")
                shotsObj?.keys()?.asSequence()?.sorted()?.forEach { sid ->
                    val so = shotsObj.getJSONObject(sid)
                    shots[sid] = PeerShotState(
                        shotId = sid,
                        linkId = so.optString("linkId", ""),
                        syncedAtMs = so.optLong("syncedAtMs", 0L),
                        revertedPushed = so.optBoolean("revertedPushed", false),
                        lastNotesUpdatedAtMs = so.optLong("lastNotesUpdatedAtMs", 0L),
                    )
                }
                val baselines = linkedMapOf<String, PeerLinkBaseline>()
                val baselinesObj = o.optJSONObject("linkBaselines")
                baselinesObj?.keys()?.asSequence()?.sorted()?.forEach { lid ->
                    val bo = baselinesObj.getJSONObject(lid)
                    val evIds = linkedSetOf<String>()
                    bo.optJSONArray("baselineEventIds")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            arr.optString(i, "").takeIf(String::isNotEmpty)?.let(evIds::add)
                        }
                    }
                    val shotIds = linkedSetOf<String>()
                    bo.optJSONArray("baselineShotIds")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            arr.optString(i, "").takeIf(String::isNotEmpty)?.let(shotIds::add)
                        }
                    }
                    baselines[lid] = PeerLinkBaseline(
                        linkId = lid,
                        baselineEventIndex = bo.optInt("baselineEventIndex", 0),
                        baselineEventIds = evIds,
                        baselineShotIds = shotIds,
                        linkedAtMs = bo.optLong("linkedAtMs", 0L),
                    )
                }
                val submittedIds = linkedSetOf<String>()
                o.optJSONArray("clientSubmittedEventIds")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i, "").takeIf(String::isNotEmpty)?.let(submittedIds::add)
                    }
                }
                peers[peerId] = PeerCursor(
                    peerId = peerId,
                    lastEventSeq = o.optLong("lastEventSeq", 0L),
                    lastBrewSeq = o.optLong("lastBrewSeq", 0L),
                    lastSyncMs = o.optLong("lastSyncMs", 0L),
                    lastSyncSummary = o.optString("lastSyncSummary", ""),
                    syncedShots = shots,
                    linkBaselines = baselines,
                    clientSubmittedEventIds = submittedIds,
                )
            }

            return State(
                links = links,
                peers = peers,
                serverEventSeq = payload.optLong("serverEventSeq", 0L),
                serverBrewSeq = payload.optLong("serverBrewSeq", 0L),
            )
        } catch (e: Exception) {
            throw IllegalStateException("Bean sync links document is damaged or unsupported", e)
        }
    }

    private fun canonical(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "z"
        value is JSONObject -> "{" + value.keys().asSequence().toList().sorted()
            .joinToString("") { canonical(it) + canonical(value.get(it)) } + "}"
        value is JSONArray -> "[" + (0 until value.length()).joinToString("") { canonical(value.get(it)) } + "]"
        value is String -> "s${value.length}:$value"
        value is Number -> "n$value;"
        value is Boolean -> if (value) "t" else "f"
        else -> error("Unsupported sync links value")
    }

    private fun checksum(payload: JSONObject): String =
        MessageDigest.getInstance("SHA-256").digest(canonical(payload).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val SCHEMA_VERSION = 1
        const val FILE_NAME = "bean_sync_links_v1.json"
    }
}
