package io.openhoyi.mobile

import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/**
 * Durable per-bean metadata (such as flavor notes), kept separate from the immutable
 * BeanInventory binary event ledger so existing inventories stay fully compatible and
 * bean flavor descriptions can be added or edited at any time.
 */
internal class BeanMetadataStore(private val storage: Storage) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    data class Metadata(val flavorNotes: String = "")

    private var entries: LinkedHashMap<String, Metadata> = storage.read()?.let(::decode) ?: linkedMapOf()

    @Synchronized
    fun flavorOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.flavorNotes }?.takeIf(String::isNotBlank)

    @Synchronized
    fun metadataOf(beanId: String?): Metadata =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it] } ?: Metadata()

    @Synchronized
    fun setFlavor(beanId: String, rawFlavor: String) {
        require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
        val normalized = normalizeFlavor(rawFlavor)
        val current = entries[beanId]
        val next = LinkedHashMap(entries)
        if (normalized.isEmpty()) {
            if (current == null) return
            next.remove(beanId)
        } else {
            val updated = Metadata(flavorNotes = normalized)
            if (current == updated) return
            next[beanId] = updated
        }
        storage.write(encode(next))
        entries = next
    }

    @Synchronized
    fun all(): Map<String, Metadata> = LinkedHashMap(entries)

    private fun encode(records: Map<String, Metadata>): String {
        val beans = JSONObject()
        records.keys.sorted().forEach { beanId ->
            val meta = records.getValue(beanId)
            beans.put(beanId, JSONObject().put("flavorNotes", meta.flavorNotes))
        }
        return JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("beans", beans)
            .put("checksum", checksum(beans))
            .toString()
    }

    private fun decode(raw: String): LinkedHashMap<String, Metadata> {
        try {
            val tokenizer = JSONTokener(raw)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000') { "Trailing or invalid bean metadata input" }
            require(root.keys().asSequence().toSet() == setOf("schema", "beans", "checksum")) { "Unexpected root keys" }
            val schema = root.get("schema")
            require((schema is Int || schema is Long) && (schema as Number).toLong() == SCHEMA_VERSION.toLong()) {
                "Unsupported bean metadata schema"
            }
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
            return result
        } catch (e: Exception) {
            throw IllegalStateException("Bean metadata is damaged or unsupported; original document retained", e)
        }
    }

    private fun canonical(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "z"
        value is JSONObject -> "{" + value.keys().asSequence().toList().sorted()
            .joinToString("") { canonical(it) + canonical(value.get(it)) } + "}"
        value is String -> "s${value.length}:$value"
        else -> error("Unsupported bean metadata value")
    }

    private fun checksum(beans: JSONObject): String =
        MessageDigest.getInstance("SHA-256").digest(canonical(beans).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_BEAN_ID_CHARS = 256
        const val MAX_FLAVOR_CHARS = 300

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
    }
}
