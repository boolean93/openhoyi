package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Atomic persistence for user-created multi-curve sequences (`curve_sequences_v1.json`).
 * Keeps `custom_curves_v1.json` 100% untouched for single-curve compatibility and clean rollback.
 */
class CurveSequenceStore(private val storage: Storage) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    enum class ImportStatus { SAVED, ALREADY_EXISTS, CONFLICT }
    data class ImportResult(val status: ImportStatus, val document: CurveSequenceDocument)

    @ConsistentCopyVisibility
    data class Deletion internal constructor(
        val document: CurveSequenceDocument,
        internal val token: String,
        internal val bindings: Map<Int, String>,
    )

    private data class State(
        val documents: LinkedHashMap<String, CurveSequenceDocument> = linkedMapOf(),
        val archived: Map<String, String> = emptyMap(),
        val clearedBindings: Map<Int, String> = emptyMap(),
    )

    var revision = 0L
        private set

    private var state = storage.read()?.let(::decode) ?: State()

    @Synchronized
    fun list(): List<CurveSequenceDocument> =
        state.documents.values.filter { it.id !in state.archived }

    @Synchronized
    fun find(id: String): CurveSequenceDocument? =
        state.documents[id]?.takeUnless { id in state.archived }

    @Synchronized
    fun historicalName(id: String): String? = state.documents[id]?.name

    @Synchronized
    fun items(): List<CurveLibraryItem> = list().map { doc ->
        CurveLibraryItem(
            id = doc.id,
            name = doc.name,
            category = CurveCategoryFilter.SEQUENCE.legacyKey,
            details = "",
            controlProfile = null,
            sequenceDocument = doc,
        )
    }

    @Synchronized
    fun presetBinding(slot: Int, stored: String?): String? =
        if (stored != null && state.clearedBindings[slot] == stored) PresetSlots.EMPTY else stored

    @Synchronized
    fun save(document: CurveSequenceDocument, expected: CurveSequenceDocument? = null) {
        val safe = frozen(document)
        require(safe.isUserEditable) { "Only user sequence IDs may be saved" }
        check(safe.id !in state.archived) { "Sequence was deleted" }
        if (expected != null) check(state.documents[safe.id] == expected) { "Sequence changed; reopen editor" }
        if (state.documents[safe.id] == safe) return
        commit(state.copy(documents = LinkedHashMap(state.documents).apply { put(safe.id, safe) }))
    }

    @Synchronized
    fun saveCopy(document: CurveSequenceDocument): CurveSequenceDocument {
        var id: String
        do {
            id = CurveSequenceDocument.newId()
        } while (state.documents.containsKey(id))
        val copy = frozen(document.copy(id = id))
        save(copy)
        return requireNotNull(find(id))
    }

    @Synchronized
    fun importDocument(document: CurveSequenceDocument): ImportResult {
        val candidate = if (document.isPreset) document.copy(id = CurveSequenceDocument.newId()) else document
        val safe = frozen(candidate)
        state.documents[safe.id]?.let { existing ->
            if (existing != safe) return ImportResult(ImportStatus.CONFLICT, existing)
            if (safe.id !in state.archived) return ImportResult(ImportStatus.ALREADY_EXISTS, existing)
            commit(state.copy(archived = state.archived - safe.id))
            return ImportResult(ImportStatus.SAVED, existing)
        }
        save(safe)
        return ImportResult(ImportStatus.SAVED, requireNotNull(find(safe.id)))
    }

    @Synchronized
    fun delete(
        id: String,
        bindings: Map<Int, String>,
        expected: CurveSequenceDocument? = null,
        permitted: () -> Boolean = { true },
    ): Deletion {
        val document = requireNotNull(find(id)) { "Sequence unavailable" }
        if (expected != null) check(expected == document) { "Sequence changed" }
        check(permitted()) { "Sequence in use" }
        val affected = bindings.filter { (slot, raw) ->
            PresetSlots.curveId(slot, raw) == id && presetBinding(slot, raw) != PresetSlots.EMPTY
        }
        val deletion = Deletion(document, UUID.randomUUID().toString(), affected.toMap())
        commit(
            state.copy(
                archived = state.archived + (id to deletion.token),
                clearedBindings = state.clearedBindings + affected,
            )
        )
        return deletion
    }

    @Synchronized
    fun undo(deletion: Deletion): Boolean {
        val id = deletion.document.id
        if (state.archived[id] != deletion.token || state.documents[id] != deletion.document) return false
        val cleared = state.clearedBindings.toMutableMap()
        deletion.bindings.forEach { (slot, raw) -> if (cleared[slot] == raw) cleared.remove(slot) }
        commit(state.copy(archived = state.archived - id, clearedBindings = cleared))
        return true
    }

    private fun frozen(document: CurveSequenceDocument): CurveSequenceDocument {
        document.validate()
        return document.copy(
            customGroup = document.customGroup?.let { group ->
                group.copy(steps = java.util.Collections.unmodifiableList(group.steps.toList()))
            }
        )
    }

    private fun commit(next: State) {
        val documents = JSONArray().apply { next.documents.values.forEach { put(it.toJson()) } }
        val archived = JSONObject().apply { next.archived.forEach { (id, token) -> put(id, token) } }
        val cleared = JSONObject().apply { next.clearedBindings.forEach { (slot, raw) -> put(slot.toString(), raw) } }
        val payload = JSONArray().put(documents).put(archived).put(cleared)
        val root = JSONObject()
            .put("storeVersion", 1)
            .put("documents", documents)
            .put("archived", archived)
            .put("clearedBindings", cleared)
            .put("checksum", CurveDocumentJson.checksum(payload))
        storage.write(root.toString())
        state = next
        revision++
    }

    private fun decode(value: String): State {
        try {
            val root = CurveDocumentJson.objectFrom(value)
            require(CurveDocumentJson.number(root, "storeVersion") == 1)
            CurveDocumentJson.keys(root, setOf("storeVersion", "documents", "archived", "clearedBindings", "checksum"))
            val array = root.getJSONArray("documents")
            val archived = root.getJSONObject("archived")
            val cleared = root.getJSONObject("clearedBindings")
            val payload = JSONArray().put(array).put(archived).put(cleared)
            require(CurveDocumentJson.string(root, "checksum") == CurveDocumentJson.checksum(payload))
            val documents = linkedMapOf<String, CurveSequenceDocument>()
            for (index in 0 until array.length()) {
                val doc = frozen(CurveSequenceDocument.fromJson(array.getJSONObject(index)))
                require(doc.isUserEditable && !documents.containsKey(doc.id)) { "Invalid or duplicate stored sequence" }
                documents[doc.id] = doc
            }
            val archivedIds = archived.keys().asSequence().associateWith { id ->
                require(id in documents)
                CurveDocumentJson.string(archived, id).also { require(it.isNotBlank()) }
            }
            val clearedSlots = cleared.keys().asSequence().associate { key ->
                val slot = key.toInt().also { PresetSlots.requireSlot(it); require(it.toString() == key) }
                slot to CurveDocumentJson.string(cleared, key).also {
                    require(CurveSequenceDocument.isUserId(PresetSlots.curveId(slot, it)))
                }
            }
            return State(documents, archivedIds, clearedSlots)
        } catch (e: Exception) {
            throw IllegalStateException("Curve sequence data unavailable; original file retained", e)
        }
    }
}
