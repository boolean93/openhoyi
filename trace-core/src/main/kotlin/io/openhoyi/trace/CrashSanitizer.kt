package io.openhoyi.trace

/**
 * Redacts common credentials/tokens and bounds diagnostic text before persisting or exporting.
 * Pure JVM utility with no external dependencies so crash handlers stay allocation-light and safe.
 */
object CrashSanitizer {
    const val REDACTED = "[REDACTED]"
    const val TRUNCATED_SUFFIX = "...[truncated]"

    private val AUTH_HEADER_PATTERN = Regex(
        """(?i)(\b(?:proxy-)?authorization\s*[:=]\s*)(?:(?:bearer|basic|token|digest)\s+)?[^\s,;'"\r\n]+""",
    )
    private val BEARER_OR_BASIC_PATTERN = Regex(
        """(?i)(\b(?:bearer|basic)\s+)[A-Za-z0-9._~+/=-]{8,}""",
    )
    private val URL_BASIC_AUTH_PATTERN = Regex(
        """(https?://)([^/\s:@]{1,128}:[^/\s@]{1,256})@""",
    )
    private val KNOWN_SECRET_TOKEN_PATTERN = Regex(
        """\b(?:sk-(?:ant-|proj-)?[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9]{16,}|xox[baprs]-[A-Za-z0-9-]{12,})\b""",
    )
    private val JSON_SECRET_FIELD_PATTERN = Regex(
        """(?i)("(?:api[_-]?key|x-api-key|access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|token|client[_-]?secret|secret|password|passwd|pwd|passphrase|cookie|set-cookie)"\s*:\s*")([^"]*)(")""",
    )
    private val KV_SECRET_FIELD_PATTERN = Regex(
        """(?i)(\b(?:api[_-]?key|x-api-key|access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|token|client[_-]?secret|secret|password|passwd|pwd|passphrase|cookie|set-cookie)\s*[:=]\s*)(['"]?)([^\s&;,)"'}\]\r\n]+)(\2)""",
    )

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var result = text
        result = AUTH_HEADER_PATTERN.replace(result) { match -> "${match.groupValues[1]}$REDACTED" }
        result = BEARER_OR_BASIC_PATTERN.replace(result) { match -> "${match.groupValues[1]}$REDACTED" }
        result = URL_BASIC_AUTH_PATTERN.replace(result) { match -> "${match.groupValues[1]}$REDACTED@" }
        result = KNOWN_SECRET_TOKEN_PATTERN.replace(result, REDACTED)
        result = JSON_SECRET_FIELD_PATTERN.replace(result) { match ->
            "${match.groupValues[1]}$REDACTED${match.groupValues[3]}"
        }
        result = KV_SECRET_FIELD_PATTERN.replace(result) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$REDACTED${match.groupValues[4]}"
        }
        return result
    }

    fun truncate(text: String, maxChars: Int, suffix: String = TRUNCATED_SUFFIX): Pair<String, Boolean> {
        require(maxChars >= 0) { "maxChars must be non-negative" }
        if (text.length <= maxChars) return text to false
        if (maxChars == 0) return "" to true
        if (maxChars <= suffix.length) return safeSlice(suffix, maxChars) to true
        val keep = maxChars - suffix.length
        return (safeSlice(text, keep) + suffix) to true
    }

    fun sanitizeText(text: String, maxChars: Int): Pair<String, Boolean> {
        val redacted = redact(text)
        return truncate(redacted, maxChars)
    }

    private fun safeSlice(text: String, length: Int): String {
        if (length <= 0) return ""
        if (length >= text.length) return text
        val end = if (Character.isHighSurrogate(text[length - 1])) length - 1 else length
        return text.substring(0, end.coerceAtLeast(0))
    }
}
