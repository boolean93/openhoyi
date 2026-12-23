package io.openhoyi.trace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Non-identifying hardware/OS metadata attached to local crash reports. */
data class CrashDeviceInfo(
    val apiLevel: Int,
    val release: String,
    val brand: String,
    val manufacturer: String,
    val model: String,
)

/** Context captured when an uncaught exception occurs. */
data class CrashContext(
    val appInfo: TraceAppInfo? = null,
    val sessionId: String? = null,
    val processName: String? = null,
    val deviceInfo: CrashDeviceInfo? = null,
    val isMainThread: (Thread) -> Boolean = { it.name == "main" },
)

/**
 * Synchronous, bounded local crash-report persistence for uncaught exceptions.
 * Uses a dedicated directory separate from TraceStore so crash files never distort trace budgets.
 * All public I/O methods fail-safe and never throw back into a crashing process.
 */
class CrashReportStore(
    private val directory: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val maxReportBytes: Int = DEFAULT_MAX_REPORT_BYTES,
    private val maxMessageChars: Int = DEFAULT_MAX_MESSAGE_CHARS,
    private val maxStackTraceChars: Int = DEFAULT_MAX_STACK_TRACE_CHARS,
    private val maxCauseDepth: Int = DEFAULT_MAX_CAUSE_DEPTH,
    private val maxFramesPerThrowable: Int = DEFAULT_MAX_FRAMES_PER_THROWABLE,
    private val maxSuppressedPerThrowable: Int = DEFAULT_MAX_SUPPRESSED_PER_THROWABLE,
    private val now: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxFiles > 0) { "maxFiles must be positive" }
        require(maxTotalBytes > 0L) { "maxTotalBytes must be positive" }
        require(maxReportBytes >= MIN_REPORT_BYTES) { "maxReportBytes too small" }
        require(maxMessageChars > 0) { "maxMessageChars must be positive" }
        require(maxStackTraceChars > 0) { "maxStackTraceChars must be positive" }
        require(maxCauseDepth > 0) { "maxCauseDepth must be positive" }
        require(maxFramesPerThrowable > 0) { "maxFramesPerThrowable must be positive" }
        require(maxSuppressedPerThrowable >= 0) { "maxSuppressedPerThrowable must be non-negative" }
    }

    private val sequence = AtomicInteger(0)

    private data class CauseSummary(val type: String, val message: String?)

    fun formatReport(
        thread: Thread,
        throwable: Throwable,
        timestampMs: Long = now(),
        context: CrashContext = CrashContext(),
    ): ByteArray {
        val threadName = CrashSanitizer.sanitizeText(thread.name, MAX_SHORT_FIELD_CHARS).first
        val threadId = @Suppress("DEPRECATION") thread.id
        val isMain = runCatching { context.isMainThread(thread) }.getOrDefault(false)
        val rootType = sanitizeShort(throwable.javaClass.name, MAX_TYPE_CHARS)
        val (rootMessage, messageTruncated) = sanitizeNullableMessage(throwable.message)

        var truncated = messageTruncated
        val causes = mutableListOf<CauseSummary>()
        val seenCauses = IdentityHashMap<Throwable, Boolean>()
        seenCauses[throwable] = true
        var currentCause = throwable.cause
        var causeDepth = 0
        while (currentCause != null) {
            if (seenCauses.containsKey(currentCause)) break
            if (causeDepth >= maxCauseDepth) {
                truncated = true
                break
            }
            seenCauses[currentCause] = true
            val (msg, msgCut) = sanitizeNullableMessage(currentCause.message)
            if (msgCut) truncated = true
            causes += CauseSummary(sanitizeShort(currentCause.javaClass.name, MAX_TYPE_CHARS), msg)
            currentCause = currentCause.cause
            causeDepth++
        }

        val (rawStack, stackCutByStructure) = buildBoundedStackTrace(throwable)
        if (stackCutByStructure) truncated = true
        val (sanitizedStack, stackCutByChars) = CrashSanitizer.sanitizeText(rawStack, maxStackTraceChars)
        if (stackCutByChars) truncated = true

        var stackTrace = sanitizedStack
        var encoded = encodeJson(
            timestampMs = timestampMs,
            context = context,
            threadName = threadName,
            threadId = threadId,
            isMain = isMain,
            rootType = rootType,
            rootMessage = rootMessage,
            causes = causes,
            stackTrace = stackTrace,
            truncated = truncated,
        )

        if (encoded.size <= maxReportBytes) return encoded

        // Progressively shrink stackTrace until the serialized JSON fits within maxReportBytes.
        truncated = true
        var limit = stackTrace.length
        while (encoded.size > maxReportBytes && limit > 0) {
            val overshoot = encoded.size - maxReportBytes
            limit = (limit - overshoot.coerceAtLeast(limit / 4).coerceAtLeast(64)).coerceAtLeast(0)
            stackTrace = CrashSanitizer.truncate(sanitizedStack, limit).first
            encoded = encodeJson(
                timestampMs = timestampMs,
                context = context,
                threadName = threadName,
                threadId = threadId,
                isMain = isMain,
                rootType = rootType,
                rootMessage = rootMessage,
                causes = causes,
                stackTrace = stackTrace,
                truncated = true,
            )
        }

        if (encoded.size <= maxReportBytes) return encoded

        // Fallback if causes/message alone exceed a very tight custom maxReportBytes.
        return encodeJson(
            timestampMs = timestampMs,
            context = context,
            threadName = threadName,
            threadId = threadId,
            isMain = isMain,
            rootType = rootType,
            rootMessage = rootMessage?.let { CrashSanitizer.truncate(it, 128).first },
            causes = emptyList(),
            stackTrace = "",
            truncated = true,
        )
    }

    /** Synchronously persists a single crash report; never throws. */
    fun recordCrash(
        thread: Thread,
        throwable: Throwable,
        context: CrashContext = CrashContext(),
    ): File? = try {
        val timestampMs = now().coerceAtLeast(0L)
        val payload = formatReport(thread, throwable, timestampMs, context)
        if (payload.size.toLong() > maxTotalBytes) {
            null
        } else {
            ensureDirectory()
            val seq = sequence.incrementAndGet() and 0xFFFF
            val fileName = formatFileName(timestampMs, seq)
            val target = File(directory, fileName)
            val temp = File(directory, "$fileName.tmp")
            writeFileAtomically(temp, target, payload)
            prune(protectedName = target.name)
            target
        }
    } catch (_: Throwable) {
        null
    }

    fun listCrashFiles(): List<File> = try {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) {
            emptyList()
        } else {
            directory.listFiles()
                ?.filter { isOwnedReportFile(it) }
                ?.sortedBy { it.name }
                ?: emptyList()
        }
    } catch (_: Throwable) {
        emptyList()
    }

    fun exportEntries(zipPrefix: String = DEFAULT_ZIP_PREFIX): List<TraceExportEntry> {
        val normalizedPrefix = if (zipPrefix.isEmpty() || zipPrefix.endsWith("/")) zipPrefix else "$zipPrefix/"
        val result = mutableListOf<TraceExportEntry>()
        for (file in listCrashFiles()) {
            try {
                val bytes = readBounded(file, maxReportBytes)
                if (bytes.isNotEmpty()) {
                    result += TraceExportEntry("$normalizedPrefix${file.name}", bytes)
                }
            } catch (_: Throwable) {
                // Skip unreadable or corrupted crash file without blocking diagnostic export.
            }
        }
        return result
    }

    fun storageBytes(): Long = try {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) {
            0L
        } else {
            directory.listFiles()
                ?.filter { isOwnedAnyFile(it) }
                ?.sumOf { it.length().coerceAtLeast(0L) }
                ?: 0L
        }
    } catch (_: Throwable) {
        0L
    }

    fun clear(): Boolean = try {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) {
            true
        } else {
            var allDeleted = true
            directory.listFiles()?.forEach { child ->
                if (isOwnedAnyFile(child)) {
                    if (!child.delete() && child.exists()) allDeleted = false
                }
            }
            allDeleted
        }
    } catch (_: Throwable) {
        false
    }

    private fun ensureDirectory() {
        val path = directory.toPath()
        if (Files.isSymbolicLink(path)) throw IOException("Crash directory cannot be a symbolic link")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Cannot create crash directory")
        }
    }

    private fun writeFileAtomically(temp: File, target: File, payload: ByteArray) {
        try {
            FileOutputStream(temp).use { out ->
                out.write(payload)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!temp.renameTo(target)) {
                FileOutputStream(target).use { out ->
                    out.write(payload)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            }
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }

    private fun prune(protectedName: String?) {
        val files = directory.listFiles() ?: return
        files.filter { isOwnedTempFile(it) }.forEach { runCatching { it.delete() } }

        val reports = files
            .filter { isOwnedReportFile(it) }
            .sortedBy { it.name }
            .toMutableList()

        // Evict oldest reports beyond maxFiles.
        while (reports.size > maxFiles) {
            val candidate = reports.firstOrNull { it.name != protectedName } ?: break
            runCatching { candidate.delete() }
            reports.remove(candidate)
        }

        // Evict oldest reports beyond maxTotalBytes.
        var total = reports.sumOf { it.length().coerceAtLeast(0L) }
        while (total > maxTotalBytes && reports.isNotEmpty()) {
            val candidate = reports.firstOrNull { it.name != protectedName } ?: break
            val len = candidate.length().coerceAtLeast(0L)
            runCatching { candidate.delete() }
            reports.remove(candidate)
            total = (total - len).coerceAtLeast(0L)
        }
    }

    private fun buildBoundedStackTrace(root: Throwable): Pair<String, Boolean> {
        val sb = StringBuilder(2048)
        var truncated = false
        val visited = IdentityHashMap<Throwable, Boolean>()

        fun appendThrowable(t: Throwable, prefix: String, depth: Int) {
            if (sb.length >= maxStackTraceChars) {
                truncated = true
                return
            }
            if (visited.containsKey(t)) {
                sb.append(prefix).append("[CIRCULAR REFERENCE: ").append(t.javaClass.name).append("]\n")
                return
            }
            visited[t] = true
            sb.append(prefix).append(t.javaClass.name)
            val msg = t.message
            if (!msg.isNullOrEmpty()) {
                val (sanitized, cut) = CrashSanitizer.sanitizeText(msg, maxMessageChars)
                if (cut) truncated = true
                sb.append(": ").append(sanitized)
            }
            sb.append('\n')

            val frames = runCatching { t.stackTrace }.getOrDefault(emptyArray())
            val frameLimit = frames.size.coerceAtMost(maxFramesPerThrowable)
            for (i in 0 until frameLimit) {
                if (sb.length >= maxStackTraceChars) {
                    truncated = true
                    return
                }
                sb.append("\tat ").append(frames[i].toString()).append('\n')
            }
            if (frames.size > frameLimit) {
                truncated = true
                sb.append("\t... ").append(frames.size - frameLimit).append(" more frames omitted\n")
            }

            val suppressed = runCatching { t.suppressed }.getOrDefault(emptyArray())
            val suppressedLimit = suppressed.size.coerceAtMost(maxSuppressedPerThrowable)
            for (i in 0 until suppressedLimit) {
                if (depth >= maxCauseDepth) {
                    truncated = true
                    break
                }
                appendThrowable(suppressed[i], "Suppressed: ", depth + 1)
            }
            if (suppressed.size > suppressedLimit) {
                truncated = true
                sb.append("\t... ").append(suppressed.size - suppressedLimit).append(" more suppressed omitted\n")
            }

            val nextCause = t.cause
            if (nextCause != null) {
                if (depth >= maxCauseDepth) {
                    truncated = true
                    sb.append("Caused by: [max cause depth reached: ")
                        .append(nextCause.javaClass.name)
                        .append("]\n")
                } else {
                    appendThrowable(nextCause, "Caused by: ", depth + 1)
                }
            }
        }

        appendThrowable(root, "", 0)
        return sb.toString() to truncated
    }

    private fun encodeJson(
        timestampMs: Long,
        context: CrashContext,
        threadName: String,
        threadId: Long,
        isMain: Boolean,
        rootType: String,
        rootMessage: String?,
        causes: List<CauseSummary>,
        stackTrace: String,
        truncated: Boolean,
    ): ByteArray {
        val appJson = context.appInfo?.let {
            "{\"versionName\":${TraceJson.quote(it.versionName)},\"versionCode\":${it.versionCode},\"buildType\":${TraceJson.quote(it.buildType)}}"
        } ?: "null"
        val deviceJson = context.deviceInfo?.let {
            "{\"apiLevel\":${it.apiLevel}," +
                "\"release\":${TraceJson.quote(sanitizeShort(it.release, MAX_SHORT_FIELD_CHARS))}," +
                "\"brand\":${TraceJson.quote(sanitizeShort(it.brand, MAX_SHORT_FIELD_CHARS))}," +
                "\"manufacturer\":${TraceJson.quote(sanitizeShort(it.manufacturer, MAX_SHORT_FIELD_CHARS))}," +
                "\"model\":${TraceJson.quote(sanitizeShort(it.model, MAX_SHORT_FIELD_CHARS))}}"
        } ?: "null"
        val causesJson = causes.joinToString(prefix = "[", postfix = "]", separator = ",") { cause ->
            "{\"type\":${TraceJson.quote(cause.type)},\"message\":${TraceJson.nullableQuote(cause.message)}}"
        }
        val sessionJson = TraceJson.nullableQuote(context.sessionId?.let { sanitizeShort(it, MAX_SHORT_FIELD_CHARS) })
        val processJson = TraceJson.nullableQuote(context.processName?.let { sanitizeShort(it, MAX_SHORT_FIELD_CHARS) })

        val json = "{\"schema\":$SCHEMA_VERSION," +
            "\"timestampMs\":$timestampMs," +
            "\"sessionId\":$sessionJson," +
            "\"processName\":$processJson," +
            "\"app\":$appJson," +
            "\"thread\":{\"name\":${TraceJson.quote(threadName)},\"id\":$threadId,\"isMain\":$isMain}," +
            "\"device\":$deviceJson," +
            "\"exception\":{" +
            "\"type\":${TraceJson.quote(rootType)}," +
            "\"message\":${TraceJson.nullableQuote(rootMessage)}," +
            "\"causes\":$causesJson," +
            "\"stackTrace\":${TraceJson.quote(stackTrace)}," +
            "\"truncated\":$truncated" +
            "}}\n"
        return json.toByteArray(Charsets.UTF_8)
    }

    private fun sanitizeNullableMessage(message: String?): Pair<String?, Boolean> {
        if (message == null) return null to false
        return CrashSanitizer.sanitizeText(message, maxMessageChars)
    }

    private fun sanitizeShort(value: String, maxChars: Int): String =
        CrashSanitizer.sanitizeText(value, maxChars).first

    private fun readBounded(file: File, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        file.inputStream().use { input ->
            var remaining = limit
            while (remaining > 0) {
                val count = input.read(buf, 0, minOf(buf.size, remaining))
                if (count < 0) break
                out.write(buf, 0, count)
                remaining -= count
            }
        }
        return out.toByteArray()
    }

    private fun isOwnedReportFile(file: File): Boolean =
        OWNED_REPORT_PATTERN.matches(file.name) &&
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun isOwnedTempFile(file: File): Boolean =
        OWNED_TEMP_PATTERN.matches(file.name) &&
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun isOwnedAnyFile(file: File): Boolean =
        (OWNED_REPORT_PATTERN.matches(file.name) || OWNED_TEMP_PATTERN.matches(file.name)) &&
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    companion object {
        const val SCHEMA_VERSION = 1
        const val DEFAULT_ZIP_PREFIX = "crashes/"
        const val DEFAULT_MAX_FILES = 20
        const val DEFAULT_MAX_TOTAL_BYTES = 512L * 1024
        const val DEFAULT_MAX_REPORT_BYTES = 64 * 1024
        const val DEFAULT_MAX_MESSAGE_CHARS = 1024
        const val DEFAULT_MAX_STACK_TRACE_CHARS = 24 * 1024
        const val DEFAULT_MAX_CAUSE_DEPTH = 8
        const val DEFAULT_MAX_FRAMES_PER_THROWABLE = 64
        const val DEFAULT_MAX_SUPPRESSED_PER_THROWABLE = 4

        private const val MIN_REPORT_BYTES = 512
        private const val MAX_SHORT_FIELD_CHARS = 128
        private const val MAX_TYPE_CHARS = 256

        private val OWNED_REPORT_PATTERN = Regex("^crash-[0-9]{20}-[0-9]{4}\\.json$")
        private val OWNED_TEMP_PATTERN = Regex("^crash-[0-9]{20}-[0-9]{4}\\.json\\.tmp$")

        internal fun formatFileName(timestampMs: Long, seq: Int): String {
            val safeTs = timestampMs.coerceAtLeast(0L).toString().padStart(20, '0')
            val safeSeq = (seq % 10000).coerceAtLeast(0).toString().padStart(4, '0')
            return "crash-$safeTs-$safeSeq.json"
        }
    }
}
