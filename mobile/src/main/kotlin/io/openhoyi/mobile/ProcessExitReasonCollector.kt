package io.openhoyi.mobile

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import io.openhoyi.trace.CrashSanitizer
import io.openhoyi.trace.TraceExportEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Pure JVM representation of a single historical process exit entry. */
internal data class ProcessExitRecord(
    val pid: Int,
    val processName: String?,
    val reason: Int,
    val status: Int,
    val timestampMs: Long,
    val importance: Int,
    val pssKb: Long,
    val rssKb: Long,
    val description: String?,
    val traceStreamProvider: () -> InputStream? = { null },
)

internal object ProcessExitReasonSerializer {
    const val SCHEMA_VERSION = 1
    const val DEFAULT_MAX_ENTRIES = 20
    const val DEFAULT_MAX_DESCRIPTION_CHARS = 1024
    const val DEFAULT_MAX_TRACE_BYTES_PER_ENTRY = 32 * 1024
    const val DEFAULT_MAX_TOTAL_TRACE_CHARS = 160 * 1024

    internal data class TraceReadResult(
        val format: String,
        val text: String?,
        val bytesRead: Int,
        val truncated: Boolean,
    )

    fun serialize(
        records: List<ProcessExitRecord>,
        apiLevel: Int,
        collectedAtMs: Long,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        maxTraceBytesPerEntry: Int = DEFAULT_MAX_TRACE_BYTES_PER_ENTRY,
        maxTotalTraceChars: Int = DEFAULT_MAX_TOTAL_TRACE_CHARS,
    ): ByteArray {
        val root = JSONObject()
        root.put("schema", SCHEMA_VERSION)
        root.put("collectedAtMs", collectedAtMs)
        root.put("apiLevel", apiLevel)

        val entries = JSONArray()
        var remainingTraceChars = maxTotalTraceChars.coerceAtLeast(0)
        for (record in records.take(maxEntries.coerceAtLeast(0))) {
            val item = JSONObject()
            item.put("pid", record.pid)
            item.put("processName", record.processName?.let { CrashSanitizer.sanitizeText(it, 128).first } ?: JSONObject.NULL)
            item.put("reason", record.reason)
            item.put("reasonName", reasonName(record.reason))
            item.put("status", record.status)
            item.put("timestampMs", record.timestampMs)
            item.put("importance", record.importance)
            item.put("importanceName", importanceName(record.importance))
            item.put("pssKb", record.pssKb)
            item.put("rssKb", record.rssKb)

            val desc = record.description?.let { CrashSanitizer.sanitizeText(it, DEFAULT_MAX_DESCRIPTION_CHARS) }
            item.put("description", desc?.first ?: JSONObject.NULL)
            if (desc?.second == true) {
                item.put("descriptionTruncated", true)
            }

            if (remainingTraceChars > 0) {
                attachTrace(item, record.traceStreamProvider, maxTraceBytesPerEntry, remainingTraceChars)?.let { consumed ->
                    remainingTraceChars = (remainingTraceChars - consumed).coerceAtLeast(0)
                }
            } else {
                item.put("traceOmittedByBudget", true)
            }
            entries.put(item)
        }
        root.put("entries", entries)
        return (root.toString() + "\n").toByteArray(Charsets.UTF_8)
    }

    fun serializeError(apiLevel: Int, collectedAtMs: Long, error: Throwable): ByteArray {
        val root = JSONObject()
        root.put("schema", SCHEMA_VERSION)
        root.put("collectedAtMs", collectedAtMs)
        root.put("apiLevel", apiLevel)
        root.put("error", error.javaClass.simpleName.ifEmpty { "Throwable" })
        root.put("entries", JSONArray())
        return (root.toString() + "\n").toByteArray(Charsets.UTF_8)
    }

    private fun attachTrace(
        item: JSONObject,
        provider: () -> InputStream?,
        maxTraceBytesPerEntry: Int,
        maxCharsBudget: Int,
    ): Int? {
        return try {
            val stream = provider() ?: return null
            val read = stream.use { readBoundedTrace(it, maxTraceBytesPerEntry, maxCharsBudget) }
            item.put("traceFormat", read.format)
            item.put("traceBytesRead", read.bytesRead)
            item.put("traceTruncated", read.truncated)
            if (read.text != null) {
                item.put("trace", read.text)
                read.text.length
            } else {
                item.put("trace", JSONObject.NULL)
                0
            }
        } catch (error: Throwable) {
            item.put("traceError", error.javaClass.simpleName.ifEmpty { "Throwable" })
            0
        }
    }

    internal fun readBoundedTrace(
        stream: InputStream,
        maxBytes: Int = DEFAULT_MAX_TRACE_BYTES_PER_ENTRY,
        maxChars: Int = maxBytes,
    ): TraceReadResult {
        val limit = maxBytes.coerceAtLeast(0)
        val out = ByteArrayOutputStream(limit.coerceAtMost(4096))
        val buffer = ByteArray(4096)
        var total = 0
        var truncatedByBytes = false

        while (true) {
            val remaining = limit - total
            if (remaining <= 0) {
                if (stream.read() >= 0) truncatedByBytes = true
                break
            }
            val count = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (count < 0) break
            out.write(buffer, 0, count)
            total += count
        }

        val bytes = out.toByteArray()
        if (bytes.isEmpty()) {
            return TraceReadResult(format = "empty", text = null, bytesRead = 0, truncated = truncatedByBytes)
        }
        if (looksBinary(bytes)) {
            return TraceReadResult(format = "binary", text = null, bytesRead = bytes.size, truncated = truncatedByBytes)
        }

        val rawText = bytes.toString(Charsets.UTF_8)
        val (sanitized, truncatedByChars) = CrashSanitizer.sanitizeText(rawText, maxChars.coerceAtLeast(0))
        return TraceReadResult(
            format = "text",
            text = sanitized,
            bytesRead = bytes.size,
            truncated = truncatedByBytes || truncatedByChars,
        )
    }

    /** Heuristic to avoid stuffing Android 12+ binary protobuf tombstones as garbled UTF-8 text. */
    internal fun looksBinary(bytes: ByteArray): Boolean {
        val sampleSize = bytes.size.coerceAtMost(1024)
        var nonTextControl = 0
        for (i in 0 until sampleSize) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return true
            if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D) {
                nonTextControl++
            }
        }
        return nonTextControl * 10 > sampleSize
    }

    fun reasonName(reason: Int): String = when (reason) {
        0 -> "UNKNOWN"
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }

    fun importanceName(importance: Int): String = when (importance) {
        100 -> "FOREGROUND"
        125 -> "FOREGROUND_SERVICE"
        200 -> "VISIBLE"
        230 -> "PERCEPTIBLE"
        300 -> "SERVICE"
        325 -> "TOP_SLEEPING"
        350 -> "CANT_SAVE_STATE"
        400 -> "CACHED"
        1000 -> "GONE"
        else -> "IMPORTANCE_$importance"
    }
}

internal object ProcessExitReasonCollector {
    const val ZIP_ENTRY_NAME = "exit-reasons.json"

    fun collectExportEntry(
        context: Context,
        now: () -> Long = System::currentTimeMillis,
    ): TraceExportEntry? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val collectedAtMs = now()
        val payload = try {
            collectApi30Payload(context, collectedAtMs)
        } catch (error: Throwable) {
            ProcessExitReasonSerializer.serializeError(Build.VERSION.SDK_INT, collectedAtMs, error)
        }
        return TraceExportEntry(ZIP_ENTRY_NAME, payload)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun collectApi30Payload(context: Context, collectedAtMs: Long): ByteArray {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return ProcessExitReasonSerializer.serialize(
                records = emptyList(),
                apiLevel = Build.VERSION.SDK_INT,
                collectedAtMs = collectedAtMs,
            )
        val reasons = manager.getHistoricalProcessExitReasons(
            context.packageName,
            0,
            ProcessExitReasonSerializer.DEFAULT_MAX_ENTRIES,
        )
        val records = reasons.mapNotNull { info ->
            runCatching {
                ProcessExitRecord(
                    pid = info.pid,
                    processName = info.processName,
                    reason = info.reason,
                    status = info.status,
                    timestampMs = info.timestamp,
                    importance = info.importance,
                    pssKb = info.pss,
                    rssKb = info.rss,
                    description = info.description,
                    traceStreamProvider = { info.traceInputStream },
                )
            }.getOrNull()
        }
        return ProcessExitReasonSerializer.serialize(
            records = records,
            apiLevel = Build.VERSION.SDK_INT,
            collectedAtMs = collectedAtMs,
        )
    }
}
