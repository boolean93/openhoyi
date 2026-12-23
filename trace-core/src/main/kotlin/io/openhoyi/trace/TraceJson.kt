package io.openhoyi.trace

internal object TraceJson {
    fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                else -> if (c < ' ' || c.isSurrogate()) {
                    append("\\u${c.code.toString(16).padStart(4, '0')}")
                } else {
                    append(c)
                }
            }
        }
        append('"')
    }

    fun nullableQuote(value: String?): String = if (value == null) "null" else quote(value)
}
