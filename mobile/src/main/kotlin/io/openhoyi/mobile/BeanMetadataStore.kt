package io.openhoyi.mobile

import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.time.LocalDate

/**
 * Durable per-bean & per-batch metadata (flavor notes, display name override, default curve,
 * default dose, last grind, opened date override, archived flag), kept separate from the
 * immutable BeanInventory binary event ledger so existing inventories stay fully compatible.
 */
internal class BeanMetadataStore(private val storage: Storage) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class Metadata(
        val flavorNotes: String = "",
        val displayName: String = "",
        val defaultCurveId: String = "",
        val defaultDoseMg: Long? = null,
        val lastGrind: String = "",
    ) {
        fun isEmpty(): Boolean = flavorNotes.isEmpty() && displayName.isEmpty() &&
            defaultCurveId.isEmpty() && defaultDoseMg == null && lastGrind.isEmpty()

        fun isV1Only(): Boolean = displayName.isEmpty() && defaultCurveId.isEmpty() &&
            defaultDoseMg == null && lastGrind.isEmpty()
    }

    data class BatchMetadata(
        val openedOn: String = "",
        val archived: Boolean = false,
        val openedOnCleared: Boolean = false,
    ) {
        fun isEmpty(): Boolean = openedOn.isEmpty() && !archived && !openedOnCleared
    }

    private data class Snapshot(
        val beans: LinkedHashMap<String, Metadata>,
        val batches: LinkedHashMap<String, BatchMetadata>,
    )

    private var entries: LinkedHashMap<String, Metadata>
    private var batchEntries: LinkedHashMap<String, BatchMetadata>

    init {
        val loaded = storage.read()?.let(::decode) ?: Snapshot(linkedMapOf(), linkedMapOf())
        entries = loaded.beans
        batchEntries = loaded.batches
    }

    @Synchronized
    fun flavorOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.flavorNotes }?.takeIf(String::isNotBlank)

    @Synchronized
    fun displayNameOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.displayName }?.takeIf(String::isNotBlank)

    @Synchronized
    fun defaultCurveIdOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.defaultCurveId }?.takeIf(String::isNotBlank)

    @Synchronized
    fun defaultDoseMgOf(beanId: String?): Long? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.defaultDoseMg }?.takeIf { it > 0L }

    @Synchronized
    fun lastGrindOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.lastGrind }?.takeIf(String::isNotBlank)

    @Synchronized
    fun metadataOf(beanId: String?): Metadata =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it] } ?: Metadata()

    @Synchronized
    fun batchMetadataOf(batchId: String?): BatchMetadata =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it] } ?: BatchMetadata()

    @Synchronized
    fun openedOnOf(batchId: String?): LocalDate? =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.openedOn }
            ?.takeIf(String::isNotBlank)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    @Synchronized
    fun isOpenedOnCleared(batchId: String?): Boolean =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.openedOnCleared } == true

    @Synchronized
    fun isArchived(batchId: String?): Boolean =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.archived } == true

    @Synchronized
    fun setFlavor(beanId: String, rawFlavor: String) {
        updateBean(beanId) { it.copy(flavorNotes = normalizeFlavor(rawFlavor)) }
    }

    @Synchronized
    fun setDisplayName(beanId: String, rawName: String) {
        updateBean(beanId) { it.copy(displayName = normalizeDisplayName(rawName)) }
    }

    @Synchronized
    fun setDefaultCurveId(beanId: String, rawCurveId: String?) {
        val cleaned = rawCurveId?.trim().orEmpty()
        require(cleaned.length <= MAX_CURVE_ID_CHARS) { "Curve ID too long" }
        updateBean(beanId) { it.copy(defaultCurveId = cleaned) }
    }

    @Synchronized
    fun setDefaultDoseMg(beanId: String, doseMg: Long?) {
        require(doseMg == null || doseMg in 1L..MAX_DOSE_MG) { "Invalid default dose" }
        updateBean(beanId) { it.copy(defaultDoseMg = doseMg) }
    }

    @Synchronized
    fun setLastGrind(beanId: String, rawGrind: String) {
        val cleaned = rawGrind.trim()
        require(cleaned.length <= MAX_GRIND_CHARS) { "Grind setting too long" }
        updateBean(beanId) { it.copy(lastGrind = cleaned) }
    }

    @Synchronized
    fun setOpenedOn(batchId: String, date: LocalDate?) {
        updateBatch(batchId) {
            if (date == null) it.copy(openedOn = "", openedOnCleared = true)
            else it.copy(openedOn = date.toString(), openedOnCleared = false)
        }
    }

    @Synchronized
    fun setArchived(batchId: String, archived: Boolean) {
        updateBatch(batchId) { it.copy(archived = archived) }
    }

    @Synchronized
    fun all(): Map<String, Metadata> = LinkedHashMap(entries)

    @Synchronized
    fun allBatches(): Map<String, BatchMetadata> = LinkedHashMap(batchEntries)

    private fun updateBean(beanId: String, transform: (Metadata) -> Metadata) {
        require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
        val current = entries[beanId]
        val updated = transform(current ?: Metadata())
        val next = LinkedHashMap(entries)
        if (updated.isEmpty()) {
            if (current == null) return
            next.remove(beanId)
        } else {
            if (current == updated) return
            next[beanId] = updated
        }
        storage.write(encode(next, batchEntries))
        entries = next
    }

    private fun updateBatch(batchId: String, transform: (BatchMetadata) -> BatchMetadata) {
        require(batchId.isNotBlank() && batchId.length <= MAX_BEAN_ID_CHARS) { "Invalid batch ID" }
        val current = batchEntries[batchId]
        val updated = transform(current ?: BatchMetadata())
        val next = LinkedHashMap(batchEntries)
        if (updated.isEmpty()) {
            if (current == null) return
            next.remove(batchId)
        } else {
            if (current == updated) return
            next[batchId] = updated
        }
        storage.write(encode(entries, next))
        batchEntries = next
    }

    private fun encode(records: Map<String, Metadata>, batches: Map<String, BatchMetadata>): String {
        val useV1 = batches.isEmpty() && records.values.all { it.isV1Only() }
        val beansJson = JSONObject()
        records.keys.sorted().forEach { beanId ->
            val meta = records.getValue(beanId)
            val obj = JSONObject()
            if (useV1) {
                obj.put("flavorNotes", meta.flavorNotes)
            } else {
                if (meta.flavorNotes.isNotEmpty()) obj.put("flavorNotes", meta.flavorNotes)
                if (meta.displayName.isNotEmpty()) obj.put("displayName", meta.displayName)
                if (meta.defaultCurveId.isNotEmpty()) obj.put("defaultCurveId", meta.defaultCurveId)
                meta.defaultDoseMg?.let { obj.put("defaultDoseMg", it) }
                if (meta.lastGrind.isNotEmpty()) obj.put("lastGrind", meta.lastGrind)
            }
            beansJson.put(beanId, obj)
        }
        if (useV1) {
            return JSONObject()
                .put("schema", SCHEMA_VERSION_V1)
                .put("beans", beansJson)
                .put("checksum", checksum(beansJson))
                .toString()
        }
        val batchesJson = JSONObject()
        batches.keys.sorted().forEach { batchId ->
            val meta = batches.getValue(batchId)
            val obj = JSONObject()
            if (meta.openedOn.isNotEmpty()) obj.put("openedOn", meta.openedOn)
            if (meta.openedOnCleared && meta.openedOn.isEmpty()) obj.put("openedOnCleared", true)
            if (meta.archived) obj.put("archived", true)
            batchesJson.put(batchId, obj)
        }
        val payload = JSONObject().put("beans", beansJson).put("batches", batchesJson)
        return JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("beans", beansJson)
            .put("batches", batchesJson)
            .put("checksum", checksum(payload))
            .toString()
    }

    private fun decode(raw: String): Snapshot {
        try {
            val tokenizer = JSONTokener(raw)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000') { "Trailing or invalid bean metadata input" }
            val schemaAny = root.get("schema")
            require(schemaAny is Int || schemaAny is Long) { "Unsupported bean metadata schema" }
            val schema = (schemaAny as Number).toLong()
            return when (schema) {
                SCHEMA_VERSION_V1.toLong() -> decodeV1(root)
                SCHEMA_VERSION.toLong() -> decodeV2(root)
                else -> error("Unsupported bean metadata schema")
            }
        } catch (e: Exception) {
            throw IllegalStateException("Bean metadata is damaged or unsupported; original document retained", e)
        }
    }

    private fun decodeV1(root: JSONObject): Snapshot {
        require(root.keys().asSequence().toSet() == setOf("schema", "beans", "checksum")) { "Unexpected root keys" }
        val beans = root.getJSONObject("beans")
        require(root.get("checksum") is String && root.getString("checksum") == checksum(beans)) {
            "Bean metadata checksum mismatch"
        }
        val result = linkedMapOf<String, Metadata>()
        beans.keys().asSequence().sorted().forEach { beanId ->
            require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
            val item = beans.getJSONObject(beanId)
            require(item.keys().asSequence().toSet() == setOf("flavorNotes")) { "Unexpected metadata keys" }
            val rawFlavor = item.get("flavorNotes")
            require(rawFlavor is String) { "Flavor notes must be text" }
            val normalized = normalizeFlavor(rawFlavor)
            if (normalized.isNotEmpty()) {
                result[beanId] = Metadata(flavorNotes = normalized)
            }
        }
        return Snapshot(result, linkedMapOf())
    }

    private fun decodeV2(root: JSONObject): Snapshot {
        require(root.keys().asSequence().toSet() == setOf("schema", "beans", "batches", "checksum")) { "Unexpected root keys" }
        val beans = root.getJSONObject("beans")
        val batches = root.getJSONObject("batches")
        val payload = JSONObject().put("beans", beans).put("batches", batches)
        require(root.get("checksum") is String && root.getString("checksum") == checksum(payload)) {
            "Bean metadata checksum mismatch"
        }
        val beanResult = linkedMapOf<String, Metadata>()
        val allowedBeanKeys = setOf("flavorNotes", "displayName", "defaultCurveId", "defaultDoseMg", "lastGrind")
        beans.keys().asSequence().sorted().forEach { beanId ->
            require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
            val item = beans.getJSONObject(beanId)
            require(item.keys().asSequence().all { it in allowedBeanKeys }) { "Unexpected bean metadata keys" }
            val flavor = if (item.has("flavorNotes")) {
                val v = item.get("flavorNotes"); require(v is String); normalizeFlavor(v)
            } else ""
            val displayName = if (item.has("displayName")) {
                val v = item.get("displayName"); require(v is String); normalizeDisplayName(v)
            } else ""
            val defaultCurveId = if (item.has("defaultCurveId")) {
                val v = item.get("defaultCurveId"); require(v is String && v.trim().length <= MAX_CURVE_ID_CHARS); v.trim()
            } else ""
            val defaultDoseMg = if (item.has("defaultDoseMg")) {
                val v = item.get("defaultDoseMg")
                require(v is Int || v is Long)
                (v as Number).toLong().also { require(it in 1L..MAX_DOSE_MG) }
            } else null
            val lastGrind = if (item.has("lastGrind")) {
                val v = item.get("lastGrind"); require(v is String && v.trim().length <= MAX_GRIND_CHARS); v.trim()
            } else ""
            val meta = Metadata(flavor, displayName, defaultCurveId, defaultDoseMg, lastGrind)
            if (!meta.isEmpty()) beanResult[beanId] = meta
        }
        val batchResult = linkedMapOf<String, BatchMetadata>()
        val allowedBatchKeys = setOf("openedOn", "openedOnCleared", "archived")
        batches.keys().asSequence().sorted().forEach { batchId ->
            require(batchId.isNotBlank() && batchId.length <= MAX_BEAN_ID_CHARS) { "Invalid batch ID" }
            val item = batches.getJSONObject(batchId)
            require(item.keys().asSequence().all { it in allowedBatchKeys }) { "Unexpected batch metadata keys" }
            val openedOn = if (item.has("openedOn")) {
                val v = item.get("openedOn")
                require(v is String)
                if (v.isNotEmpty()) LocalDate.parse(v).toString() else ""
            } else ""
            val openedOnCleared = if (item.has("openedOnCleared")) {
                val v = item.get("openedOnCleared"); require(v is Boolean); v && openedOn.isEmpty()
            } else false
            val archived = if (item.has("archived")) {
                val v = item.get("archived"); require(v is Boolean); v
            } else false
            val meta = BatchMetadata(openedOn, archived, openedOnCleared)
            if (!meta.isEmpty()) batchResult[batchId] = meta
        }
        return Snapshot(beanResult, batchResult)
    }

    private fun canonical(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "z"
        value is JSONObject -> "{" + value.keys().asSequence().toList().sorted()
            .joinToString("") { canonical(it) + canonical(value.get(it)) } + "}"
        value is String -> "s${value.length}:$value"
        value is Number -> "n$value;"
        value is Boolean -> if (value) "t" else "f"
        else -> error("Unsupported bean metadata value")
    }

    private fun checksum(payload: JSONObject): String =
        MessageDigest.getInstance("SHA-256").digest(canonical(payload).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val SCHEMA_VERSION_V1 = 1
        const val SCHEMA_VERSION = 2
        const val MAX_BEAN_ID_CHARS = 256
        const val MAX_FLAVOR_CHARS = 300
        const val MAX_DISPLAY_NAME_CHARS = 120
        const val MAX_CURVE_ID_CHARS = 256
        const val MAX_GRIND_CHARS = 80
        const val MAX_DOSE_MG = 1_000_000L

        fun normalizeFlavor(raw: String): String {
            val cleaned = raw
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .joinToString(" · ")
            require(cleaned.length <= MAX_FLAVOR_CHARS) {
                "Flavor notes must be at most $MAX_FLAVOR_CHARS characters"
            }
            return cleaned
        }

        fun normalizeDisplayName(raw: String): String {
            val cleaned = raw.trim().replace(Regex("\\s+"), " ")
            require(cleaned.length <= MAX_DISPLAY_NAME_CHARS) {
                "Display name must be at most $MAX_DISPLAY_NAME_CHARS characters"
            }
            return cleaned
        }
    }
}
