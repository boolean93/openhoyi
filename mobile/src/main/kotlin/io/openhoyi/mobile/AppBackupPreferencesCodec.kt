package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal object AppBackupPreferencesCodec {
    private const val TYPE_STRING = "STRING"
    private const val TYPE_INT = "INT"
    private const val TYPE_LONG = "LONG"
    private const val TYPE_FLOAT = "FLOAT"
    private const val TYPE_BOOLEAN = "BOOLEAN"
    private const val TYPE_STRING_SET = "STRING_SET"

    fun encode(entries: Map<String, Any?>): ByteArray {
        val items = JSONArray()
        entries.entries.sortedBy { it.key }.forEach { (key, raw) ->
            if (raw == null) return@forEach
            val row = JSONObject().put("key", key)
            when (raw) {
                is String -> row.put("type", TYPE_STRING).put("value", raw)
                is Int -> row.put("type", TYPE_INT).put("value", raw)
                is Long -> row.put("type", TYPE_LONG).put("value", raw)
                is Float -> {
                    require(raw.isFinite()) { "Non-finite float preference value for $key" }
                    row.put("type", TYPE_FLOAT).put("value", raw.toDouble())
                }
                is Boolean -> row.put("type", TYPE_BOOLEAN).put("value", raw)
                is Set<*> -> {
                    val values = JSONArray()
                    raw.map { element ->
                        require(element is String) { "Non-string element in set preference for $key" }
                        element
                    }.sorted().forEach(values::put)
                    row.put("type", TYPE_STRING_SET).put("value", values)
                }
                else -> throw IllegalArgumentException("Unsupported preference value type for $key: ${raw.javaClass.name}")
            }
            items.put(row)
        }
        return JSONObject().put("entries", items).toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): LinkedHashMap<String, Any> {
        val text = bytes.toString(Charsets.UTF_8)
        val root = try {
            JSONTokener(text).nextValue() as? JSONObject
                ?: throw IllegalArgumentException("Preferences document must be a JSON object")
        } catch (error: Exception) {
            throw IllegalArgumentException("Malformed preferences JSON", error)
        }
        val items = root.optJSONArray("entries")
            ?: throw IllegalArgumentException("Missing preferences entries array")
        val result = linkedMapOf<String, Any>()
        for (index in 0 until items.length()) {
            val row = items.optJSONObject(index)
                ?: throw IllegalArgumentException("Malformed preference entry at index $index")
            val key = row.optString("key", "")
            require(key.isNotEmpty() && !result.containsKey(key)) { "Invalid or duplicate preference key" }
            val value: Any = when (row.optString("type", "")) {
                TYPE_STRING -> {
                    require(row.has("value") && row.get("value") is String) { "Invalid string value for $key" }
                    row.getString("value")
                }
                TYPE_INT -> {
                    val number = row.opt("value") as? Number
                        ?: throw IllegalArgumentException("Invalid int value for $key")
                    val asLong = number.toLong()
                    require(asLong in Int.MIN_VALUE..Int.MAX_VALUE && number.toDouble() == asLong.toDouble()) {
                        "Int out of range for $key"
                    }
                    asLong.toInt()
                }
                TYPE_LONG -> {
                    val number = row.opt("value") as? Number
                        ?: throw IllegalArgumentException("Invalid long value for $key")
                    when (number) {
                        is Long -> number
                        is Int -> number.toLong()
                        else -> {
                            val asLong = number.toLong()
                            require(number.toDouble() == asLong.toDouble()) { "Invalid long value for $key" }
                            asLong
                        }
                    }
                }
                TYPE_FLOAT -> {
                    val number = row.opt("value") as? Number
                        ?: throw IllegalArgumentException("Invalid float value for $key")
                    val asFloat = number.toFloat()
                    require(asFloat.isFinite()) { "Non-finite float value for $key" }
                    asFloat
                }
                TYPE_BOOLEAN -> {
                    val bool = row.opt("value") as? Boolean
                        ?: throw IllegalArgumentException("Invalid boolean value for $key")
                    bool
                }
                TYPE_STRING_SET -> {
                    val array = row.optJSONArray("value")
                        ?: throw IllegalArgumentException("Invalid string set value for $key")
                    val set = linkedSetOf<String>()
                    for (itemIndex in 0 until array.length()) {
                        val element = array.opt(itemIndex) as? String
                            ?: throw IllegalArgumentException("Invalid string set element for $key")
                        set += element
                    }
                    set
                }
                else -> throw IllegalArgumentException("Unknown preference value type for $key")
            }
            result[key] = value
        }
        return result
    }
}
