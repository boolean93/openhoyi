package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/** Permanent metadata/notes, deliberately independent of the bounded history and sample cache. */
internal class BrewJournal(private val storage: Storage,
    private val timingEvidence: () -> Map<ShotTimingSidecar.Identity, ShotTimingSidecar.Evidence> = { emptyMap() },
    private val clock: () -> Long = System::currentTimeMillis,
    private val onUserNotesUpdated: (String, Notes) -> Unit = { _, _ -> },
) {
    interface Storage { fun read(): String?; fun write(value: String) }
    data class Observation(
        val id: String,
        val curveId: String,
        val startedAtMs: Long,
        val endedAtMs: Long?,
        val elapsedMs: Long?,
        val status: String,
        val reason: String?,
        val weightHundredthsGram: Int?,
        val observedMachineElapsedSeconds: Int? = null,
        val timingEvidenceVersion: Int = 0,
        val observedSampleCoverageMs: Long? = null,
        val machineTimingInterrupted: Boolean? = null,
        val slot: Int? = null,
    )
    data class Notes(
        val beanId: String? = null,
        val beanName: String? = null,
        val doseMg: Long? = null,
        val grind: String = "",
        val curveExpectation: String = "",
        val taste: String = "",
        val nextAdjustment: String = "",
        val rating: Int? = null,
        val notesUpdatedAtMs: Long? = null,
    ) {
        fun userNotesDifferFrom(other: Notes): Boolean =
            grind != other.grind ||
                curveExpectation != other.curveExpectation ||
                taste != other.taste ||
                nextAdjustment != other.nextAdjustment ||
                rating != other.rating
    }
    data class Entry(val observation: Observation, val notes: Notes)
    // A never-released transitional build may have written inline evidence. Convert
    // only once the History migration has committed matching external evidence.
    private var inlineEvidence = emptyList<Observation>()
    private val canClassifyRinses: Boolean
    private var records: LinkedHashMap<String, Entry>
    @Volatile
    var revision: Long = 0L
        private set

    init {
        val evidence = runCatching(timingEvidence)
        canClassifyRinses = evidence.isSuccess
        val known = evidence.getOrDefault(emptyMap())
        records = storage.read()?.let(::decode) ?: linkedMapOf()
        inlineEvidence = records.values.map { it.observation }.filter { it.machineTimingInterrupted != null }
        records.replaceAll { _, entry -> entry.copy(observation = overlayTiming(entry.observation, known)) }
        // A prior process's unresolved observation does not prove a current running or ended machine.
        val recovered = LinkedHashMap(records)
        records.forEach { (id, entry) ->
            if (entry.observation.status in setOf("STARTING", "RUNNING", "STOP_REQUESTED"))
                recovered[id] = entry.copy(observation = entry.observation.copy(status = "UNKNOWN"))
        }
        val recoveredStatuses = recovered != records
        val cleaned = LinkedHashMap(recovered)
        val removedRinses = cleaned.values.removeAll(::canRemoveRinse)
        if (recoveredStatuses || removedRinses) when {
            !inlineEvidenceCanMigrate() -> records = recovered // Keep the original document until inline evidence is durable.
            recoveredStatuses -> commit(cleaned)
            else -> runCatching { commit(cleaned) } // Rinse-only cleanup must not break a safe read.
        }
    }

    @Synchronized
    fun observe(value: Observation) {
        validate(value)
        val previous = records[value.id]
        previous?.let { sameIdentity(it.observation, value) }
        val entry = Entry(previous?.let { mergeInterruption(value, it.observation, value) } ?: value,
            previous?.notes ?: Notes())
        if (entry == previous || (previous == null && hideRinse(entry))) return
        val next = LinkedHashMap(records).apply { retainObservation(entry) }
        if (next != records) commit(next)
    }

    @Synchronized
    fun edit(id: String, notes: Notes) {
        validate(notes)
        val previous = requireNotNull(records[id]) { "Cannot create a shot through notes" }
        if (previous.notes == notes) return
        commit(LinkedHashMap(records).apply { retainObservation(previous.copy(notes = notes)) })
    }

    /**
     * Edits notes on behalf of a user action: refreshes [Notes.notesUpdatedAtMs] only when
     * user-authored note or rating fields actually changed (never when only bean/dose association changed).
     */
    @Synchronized
    fun editUserNotes(id: String, notes: Notes, nowMs: Long = clock()) {
        val previous = requireNotNull(records[id]) { "Cannot create a shot through notes" }
        val resolved = if (notes.userNotesDifferFrom(previous.notes)) {
            val stamped = notes.notesUpdatedAtMs?.takeIf { it != previous.notes.notesUpdatedAtMs } ?: nowMs
            notes.copy(notesUpdatedAtMs = stamped)
        } else {
            notes.copy(notesUpdatedAtMs = previous.notes.notesUpdatedAtMs)
        }
        edit(id, resolved)
        if (resolved != previous.notes) {
            runCatching { onUserNotesUpdated(id, resolved) }
        }
    }

    @Synchronized
    fun delete(id: String): Boolean {
        if (!records.containsKey(id)) return false
        commit(LinkedHashMap(records).apply { remove(id) })
        return true
    }

    /** Restores a previously deleted entry snapshot if its shot ID does not already exist. */
    @Synchronized
    fun restore(entry: Entry): Boolean {
        validate(entry.observation)
        validate(entry.notes)
        if (records.containsKey(entry.observation.id)) return false
        commit(LinkedHashMap(records).apply { put(entry.observation.id, entry) })
        return true
    }

    @Synchronized
    fun find(id: String): Entry? = records[id]?.takeUnless(::hideRinse)

    @Synchronized
    internal fun isHiddenRinse(id: String): Boolean = records[id]?.let(::hideRinse) == true

    @Synchronized
    fun entries(): List<Entry> = records.values.filterNot(::hideRinse)
        .sortedWith(compareByDescending<Entry> { it.observation.startedAtMs }.thenBy { it.observation.id })

    /** Explicit migration never overwrites a newer observation or notes already in the journal. */
    @Synchronized
    fun importRecent(values: List<Observation>): Int {
        val next = LinkedHashMap(records)
        var added = 0
        values.forEach { value ->
            validate(value)
            val previous = next[value.id]
            if (previous != null) sameIdentity(previous.observation, value)
            else {
                val entry = Entry(value, Notes())
                if (!hideRinse(entry)) {
                    next[value.id] = entry
                    added++
                }
            }
        }
        if (added > 0) commit(next)
        return added
    }

    /** Replay the persisted recent history after a missed journal write. Keep known terminal
     * observations and all user notes; never infer an end from interruption or a command callback.
     * Returns false only when a best-effort retry to compact already-known rinses fails. */
    @Synchronized
    fun reconcileRecent(values: List<Observation>): Boolean {
        val next = LinkedHashMap(records)
        values.forEach { value ->
            validate(value)
            val previous = next[value.id]
            val entry = if (previous == null) Entry(value, Notes()) else {
                val prior = previous.observation
                sameIdentity(prior, value)
                val base = when {
                    prior.status !in setOf("ENDED", "NOT_STARTED") && value.status in setOf("ENDED", "NOT_STARTED") ->
                        value.copy(slot = value.slot ?: prior.slot)
                    prior.status == value.status -> prior.copy(
                        observedMachineElapsedSeconds = prior.observedMachineElapsedSeconds ?: value.observedMachineElapsedSeconds,
                        timingEvidenceVersion = maxOf(prior.timingEvidenceVersion, value.timingEvidenceVersion),
                        observedSampleCoverageMs = prior.observedSampleCoverageMs ?: value.observedSampleCoverageMs,
                        slot = prior.slot ?: value.slot,
                    )
                    else -> prior.copy(slot = prior.slot ?: value.slot)
                }
                previous.copy(observation = mergeInterruption(base, prior, value))
            }
            if (previous != null || !hideRinse(entry)) next.retainObservation(entry)
        }
        next.values.removeAll(::canRemoveRinse)
        if (next == records) return true
        val cleanupOnly = next.all { (id, entry) -> records[id] == entry } &&
            records.all { (id, entry) -> id in next || canRemoveRinse(entry) }
        if (cleanupOnly) return runCatching { commit(next) }.isSuccess
        commit(next)
        return true
    }

    @Synchronized
    fun exportJson(): String = encode(records.filterValues { !hideRinse(it) }, includeInterruption = true)

    private fun hideRinse(entry: Entry): Boolean = canClassifyRinses && entry.isUnannotatedRinse()

    private fun canRemoveRinse(entry: Entry): Boolean =
        hideRinse(entry) && hasShortRinseCoverage(entry.observation.observedSampleCoverageMs)

    private fun MutableMap<String, Entry>.retainObservation(entry: Entry) {
        val id = entry.observation.id
        if (canRemoveRinse(entry)) remove(id)
        else put(id, entry)
    }

    private fun inlineEvidenceCanMigrate(): Boolean {
        if (inlineEvidence.isEmpty()) return true
        val external = runCatching(timingEvidence).getOrNull() ?: return false
        return inlineEvidence.all { observation ->
            val stored = external[with(ShotTimingSidecar) { observation.identity() }]
            stored != null && ((stored.interrupted && (observation.machineTimingInterrupted != true ||
                stored.seconds == observation.observedMachineElapsedSeconds)) ||
                (!stored.interrupted && observation.machineTimingInterrupted == false))
        }
    }

    private fun commit(next: LinkedHashMap<String, Entry>) {
        check(inlineEvidenceCanMigrate()) { "Cannot replace journal before preserving inline timing evidence" }
        storage.write(encode(next))
        records = next
        inlineEvidence = emptyList()
        revision++
    }
    private fun mergeInterruption(base: Observation, prior: Observation, incoming: Observation): Observation {
        val interrupted = when {
            prior.machineTimingInterrupted == true -> prior
            incoming.machineTimingInterrupted == true -> incoming
            else -> null
        }
        return if (interrupted != null) base.copy(
            machineTimingInterrupted = true,
            observedMachineElapsedSeconds = interrupted.observedMachineElapsedSeconds)
        else base.copy(machineTimingInterrupted = prior.machineTimingInterrupted ?: incoming.machineTimingInterrupted)
    }

    private fun sameIdentity(a: Observation, b: Observation) {
        require(a.curveId == b.curveId && a.startedAtMs == b.startedAtMs) { "Shot ID has different identity" }
    }
    // Retain the existing private checksum hook used by journal integrity tests.
    private fun checksum(values: JSONArray): String = Companion.checksum(values)

    companion object {
        /** Validates the persisted document without constructing a recovering/writing journal. */
        internal fun readOnlyObservations(value: String): List<Observation> =
            readOnlyObservations(value, emptyMap())

        internal fun readOnlyObservations(value: String,
            evidence: Map<ShotTimingSidecar.Identity, ShotTimingSidecar.Evidence>?,
        ): List<Observation> = readOnlyEntries(value, evidence).map { it.observation }

        internal fun readOnlyEntries(value: String,
            evidence: Map<ShotTimingSidecar.Identity, ShotTimingSidecar.Evidence>? = emptyMap(),
        ): List<Entry> = decode(value).values
            .mapNotNull { entry ->
                if (evidence == null) entry // Unreadable sidecar does not prove uninterrupted timing.
                else {
                    val overlaid = entry.copy(observation = overlayTiming(entry.observation, evidence))
                    overlaid.takeUnless { it.isUnannotatedRinse() }
                }
            }
            .sortedWith(compareByDescending<Entry> { it.observation.startedAtMs }.thenBy { it.observation.id })

    private fun Entry.isUnannotatedRinse(): Boolean = notes == Notes() && with(observation) {
        isShortManualRinse(curveId, status == "ENDED", observedMachineElapsedSeconds, machineTimingInterrupted)
    }

    private fun overlayTiming(value: Observation,
        evidence: Map<ShotTimingSidecar.Identity, ShotTimingSidecar.Evidence>,
    ): Observation {
        val known = evidence[with(ShotTimingSidecar) { value.identity() }] ?: return value
        return when {
            known.interrupted -> value.copy(machineTimingInterrupted = true, observedMachineElapsedSeconds = known.seconds)
            value.machineTimingInterrupted == true -> value
            else -> value.copy(machineTimingInterrupted = false)
        }
    }

    private fun validate(value: Observation) {
        require(value.id.isNotBlank() && value.id.length <= 256)
        require(value.curveId.isNotBlank() && value.curveId.length <= 256)
        require(value.startedAtMs >= 0)
        require(value.endedAtMs == null || value.endedAtMs >= value.startedAtMs)
        require(value.observedMachineElapsedSeconds == null || value.observedMachineElapsedSeconds in 0..65535)
        require(value.timingEvidenceVersion in 0..1)
        require(value.observedSampleCoverageMs == null || value.observedSampleCoverageMs > 0)
        require(value.elapsedMs == null || value.elapsedMs >= 0)
        require(value.status in setOf("STARTING", "RUNNING", "STOP_REQUESTED", "ENDED", "UNKNOWN", "NOT_STARTED"))
        require(value.reason == null || value.reason.length <= 16000)
        require(value.slot == null || value.slot in 1..9)
    }
    private fun validate(notes: Notes) {
        require((notes.beanId == null) == (notes.beanName == null))
        require(notes.beanId == null || notes.beanId.isNotBlank() && notes.beanId.length <= 256)
        require(notes.beanName == null || notes.beanName.isNotBlank() && notes.beanName.length <= 4096)
        require(notes.doseMg == null || notes.doseMg > 0)
        require(listOf(notes.grind, notes.curveExpectation, notes.taste, notes.nextAdjustment).all { it.length <= 16000 })
        require(notes.rating == null || notes.rating in 1..5)
        require(notes.notesUpdatedAtMs == null || notes.notesUpdatedAtMs >= 0L)
    }
    private fun encode(values: Map<String, Entry>, includeInterruption: Boolean = false): String {
        val array = JSONArray()
        val withInterruption = includeInterruption && values.values.any { it.observation.machineTimingInterrupted != null }
        val withV5Notes = values.values.any { it.notes.rating != null || it.notes.notesUpdatedAtMs != null }
        val withV6Slot = values.values.any { it.observation.slot != null }
        val schema = when {
            withV6Slot -> 6
            withV5Notes -> 5
            withInterruption -> 4
            else -> 3
        }
        values.values.forEach { entry ->
            val shot = entry.observation
            val notes = entry.notes
            array.put(JSONObject().put("shot", JSONObject()
                .put("id", shot.id).put("curveId", shot.curveId).put("startedAtMs", shot.startedAtMs)
                .put("endedAtMs", shot.endedAtMs ?: JSONObject.NULL).put("elapsedMs", shot.elapsedMs ?: JSONObject.NULL)
                .put("status", shot.status).put("reason", shot.reason ?: JSONObject.NULL)
                .put("weightHundredthsGram", shot.weightHundredthsGram ?: JSONObject.NULL)
                .put("observedMachineElapsedSeconds", shot.observedMachineElapsedSeconds
                    ?.takeIf { withInterruption || shot.machineTimingInterrupted != true } ?: JSONObject.NULL)
                .put("timingEvidenceVersion", shot.timingEvidenceVersion)
                .put("observedSampleCoverageMs", shot.observedSampleCoverageMs ?: JSONObject.NULL)
                .apply {
                    if (schema >= 4) {
                        put("machineTimingInterrupted", if (withInterruption) (shot.machineTimingInterrupted ?: JSONObject.NULL) else JSONObject.NULL)
                    }
                    if (schema >= 6) {
                        put("slot", shot.slot ?: JSONObject.NULL)
                    }
                })
                .put("notes", JSONObject().put("beanId", notes.beanId ?: JSONObject.NULL).put("beanName", notes.beanName ?: JSONObject.NULL)
                    .put("doseMg", notes.doseMg ?: JSONObject.NULL).put("grind", notes.grind)
                    .put("curveExpectation", notes.curveExpectation).put("taste", notes.taste).put("nextAdjustment", notes.nextAdjustment)
                    .apply {
                        if (schema >= 5) {
                            put("rating", notes.rating ?: JSONObject.NULL)
                            put("notesUpdatedAtMs", notes.notesUpdatedAtMs ?: JSONObject.NULL)
                        }
                    }))
        }
        return JSONObject().put("schema", schema).put("entries", array).put("checksum", checksum(array)).toString()
    }
    private fun decode(value: String): LinkedHashMap<String, Entry> {
        try {
            val tokenizer = JSONTokener(value)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000') { "Trailing or invalid journal input" }
            keys(root, setOf("schema", "entries", "checksum"))
            val schema = number(root, "schema")
            require(schema in 1L..6L) { "Unknown journal schema" }
            val array = root.getJSONArray("entries")
            require(root.get("checksum") is String && root.getString("checksum") == checksum(array)) { "Journal checksum mismatch" }
            val result = linkedMapOf<String, Entry>()
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                keys(item, setOf("shot", "notes"))
                val shot = item.getJSONObject("shot")
                val timingKeys = if (schema >= 2L) setOf("observedMachineElapsedSeconds", "timingEvidenceVersion") else emptySet()
                keys(shot, (if (schema >= 6L) setOf("slot") else emptySet()) +
                    (if (schema >= 4L) setOf("machineTimingInterrupted") else emptySet()) +
                    (if (schema >= 3L) setOf("observedSampleCoverageMs") else emptySet()) + timingKeys + setOf("id", "curveId", "startedAtMs", "endedAtMs", "elapsedMs", "status", "reason", "weightHundredthsGram"))
                val weight = nullableNumber(shot, "weightHundredthsGram")
                require(weight == null || weight in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                val observed = Observation(string(shot, "id"), string(shot, "curveId"), number(shot, "startedAtMs"),
                    nullableNumber(shot, "endedAtMs"), nullableNumber(shot, "elapsedMs"), string(shot, "status"), nullableString(shot, "reason"), weight?.toInt(),
                    if (timingKeys.isEmpty()) null else nullableNumber(shot, "observedMachineElapsedSeconds")?.also { require(it in 0L..65535L) }?.toInt(),
                    if (timingKeys.isEmpty()) 0 else number(shot, "timingEvidenceVersion").also { require(it in 0..1) }.toInt(),
                    if (schema >= 3L) nullableNumber(shot, "observedSampleCoverageMs") else null,
                    if (schema >= 4L && !shot.isNull("machineTimingInterrupted"))
                        (shot.get("machineTimingInterrupted") as? Boolean ?: error("Invalid timing interruption")) else null,
                    if (schema >= 6L) nullableNumber(shot, "slot")?.also { require(it in 1L..9L) }?.toInt() else null)
                val note = item.getJSONObject("notes")
                val noteKeys = setOf("beanId", "beanName", "doseMg", "grind", "curveExpectation", "taste", "nextAdjustment") +
                    (if (schema >= 5L) setOf("rating", "notesUpdatedAtMs") else emptySet())
                keys(note, noteKeys)
                val rating = if (schema >= 5L) nullableNumber(note, "rating")?.also { require(it in 1L..5L) }?.toInt() else null
                val notesUpdatedAtMs = if (schema >= 5L) nullableNumber(note, "notesUpdatedAtMs")?.also { require(it >= 0L) } else null
                val notes = Notes(nullableString(note, "beanId"), nullableString(note, "beanName"), nullableNumber(note, "doseMg"),
                    string(note, "grind"), string(note, "curveExpectation"), string(note, "taste"), string(note, "nextAdjustment"),
                    rating, notesUpdatedAtMs)
                validate(observed); validate(notes)
                require(!result.containsKey(observed.id)) { "Duplicate journal shot" }
                result[observed.id] = Entry(observed, notes)
            }
            return result
        } catch (e: Exception) { throw IllegalStateException("Journal is damaged or unsupported; original document retained", e) }
    }
    private fun keys(value: JSONObject, expected: Set<String>) { require(value.keys().asSequence().toSet() == expected) }
    private fun number(value: JSONObject, key: String): Long {
        val raw = value.get(key)
        require(raw is Int || raw is Long)
        return (raw as Number).toLong()
    }
    private fun nullableNumber(value: JSONObject, key: String): Long? = if (value.isNull(key)) null else number(value, key)
    private fun string(value: JSONObject, key: String): String { val raw = value.get(key); require(raw is String); return raw }
    private fun nullableString(value: JSONObject, key: String): String? = if (value.isNull(key)) null else string(value, key)
    // Semantic canonicalization is independent of JSONObject key order on Android versus JVM.
    private fun canonical(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "z"
        value is JSONObject -> "{" + value.keys().asSequence().toList().sorted().joinToString("") { canonical(it) + canonical(value.get(it)) } + "}"
        value is JSONArray -> "[" + (0 until value.length()).joinToString("") { canonical(value.get(it)) } + "]"
        value is String -> "s${value.length}:$value"
        value is Number -> "n$value;"
        value is Boolean -> if (value) "t" else "f"
        else -> error("Unsupported journal value")
    }
    private fun checksum(values: JSONArray): String = MessageDigest.getInstance("SHA-256").digest(canonical(values).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
}
