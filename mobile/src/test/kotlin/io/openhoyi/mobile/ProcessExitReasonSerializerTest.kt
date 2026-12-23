package io.openhoyi.mobile

import io.openhoyi.trace.CrashSanitizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class ProcessExitReasonSerializerTest {
    @Test
    fun serializeProducesValidJsonWithMappedReasonsRedactedDescriptionAndBoundedTrace() {
        val textTrace = buildString {
            append("----- pid 4242 at 2026-12-23 22:00:00 -----\n")
            append("Cmd line: io.openhoyi.mobile\n")
            append("Authorization: Bearer secret_token_value_12345\n")
            append("api_key=sk-1234567890abcdef123456\n")
            append("frame ".repeat(200))
        }
        val records = listOf(
            ProcessExitRecord(
                pid = 4242,
                processName = "io.openhoyi.mobile",
                reason = 6, // ANR
                status = 0,
                timestampMs = 1735000010000L,
                importance = 100, // FOREGROUND
                pssKb = 51200L,
                rssKb = 98304L,
                description = "Input dispatching timed out; token=top_secret_99",
                traceStreamProvider = { ByteArrayInputStream(textTrace.toByteArray(Charsets.UTF_8)) },
            ),
            ProcessExitRecord(
                pid = 4100,
                processName = "io.openhoyi.mobile",
                reason = 5, // CRASH_NATIVE
                status = 11,
                timestampMs = 1735000005000L,
                importance = 200, // VISIBLE
                pssKb = 40960L,
                rssKb = 81920L,
                description = "Native crash SIGSEGV",
                traceStreamProvider = { ByteArrayInputStream(byteArrayOf(0x08, 0x00, 0x12, 0x04, 0x00, 0x01)) },
            ),
            ProcessExitRecord(
                pid = 4000,
                processName = "io.openhoyi.mobile",
                reason = 4, // CRASH
                status = 0,
                timestampMs = 1735000001000L,
                importance = 100,
                pssKb = 30000L,
                rssKb = 60000L,
                description = null,
                traceStreamProvider = {
                    object : InputStream() {
                        override fun read(): Int = throw IOException("permission denied on ROM")
                    }
                },
            ),
        )

        val bytes = ProcessExitReasonSerializer.serialize(
            records = records,
            apiLevel = 35,
            collectedAtMs = 1735000020000L,
            maxTraceBytesPerEntry = 256,
        )
        val raw = bytes.toString(Charsets.UTF_8)
        assertFalse(raw.contains("secret_token_value_12345"))
        assertFalse(raw.contains("sk-1234567890abcdef123456"))
        assertFalse(raw.contains("top_secret_99"))
        assertTrue(raw.contains(CrashSanitizer.REDACTED))

        val root = JSONObject(raw)
        assertEquals(ProcessExitReasonSerializer.SCHEMA_VERSION, root.getInt("schema"))
        assertEquals(35, root.getInt("apiLevel"))
        assertEquals(1735000020000L, root.getLong("collectedAtMs"))

        val entries = root.getJSONArray("entries")
        assertEquals(3, entries.length())

        val anr = entries.getJSONObject(0)
        assertEquals("ANR", anr.getString("reasonName"))
        assertEquals("FOREGROUND", anr.getString("importanceName"))
        assertEquals(51200L, anr.getLong("pssKb"))
        assertEquals(98304L, anr.getLong("rssKb"))
        assertEquals("text", anr.getString("traceFormat"))
        assertTrue(anr.getBoolean("traceTruncated"))
        assertEquals(256, anr.getInt("traceBytesRead"))
        assertTrue(anr.getString("trace").contains("Cmd line: io.openhoyi.mobile"))

        val nativeCrash = entries.getJSONObject(1)
        assertEquals("CRASH_NATIVE", nativeCrash.getString("reasonName"))
        assertEquals("VISIBLE", nativeCrash.getString("importanceName"))
        assertEquals("binary", nativeCrash.getString("traceFormat"))
        assertEquals(6, nativeCrash.getInt("traceBytesRead"))
        assertTrue(nativeCrash.isNull("trace"))

        val failingTrace = entries.getJSONObject(2)
        assertEquals("CRASH", failingTrace.getString("reasonName"))
        assertTrue(failingTrace.isNull("description"))
        assertEquals("IOException", failingTrace.getString("traceError"))
    }

    @Test
    fun serializeRespectsEntryLimitTotalTraceBudgetAndErrorFallback() {
        val many = (1..25).map { idx ->
            ProcessExitRecord(
                pid = 1000 + idx,
                processName = "io.openhoyi.mobile",
                reason = 3,
                status = 0,
                timestampMs = 1735000000000L + idx,
                importance = 400,
                pssKb = 1000L,
                rssKb = 2000L,
                description = "lmk-$idx",
                traceStreamProvider = { ByteArrayInputStream("trace-body-$idx ".repeat(20).toByteArray()) },
            )
        }

        val json = JSONObject(
            ProcessExitReasonSerializer.serialize(
                records = many,
                apiLevel = 34,
                collectedAtMs = 1735000100000L,
                maxEntries = 10,
                maxTotalTraceChars = 200,
            ).toString(Charsets.UTF_8),
        )
        val entries = json.getJSONArray("entries")
        assertEquals(10, entries.length())
        assertTrue(entries.getJSONObject(9).optBoolean("traceOmittedByBudget", false))

        val errorJson = JSONObject(
            ProcessExitReasonSerializer.serializeError(33, 1735000200000L, SecurityException("secret path"))
                .toString(Charsets.UTF_8),
        )
        assertEquals("SecurityException", errorJson.getString("error"))
        assertFalse(errorJson.toString().contains("secret path"))
        assertEquals(0, errorJson.getJSONArray("entries").length())
    }

    @Test
    fun crashDirectoryIsExcludedFromAppBackupWhitelist() {
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/crashes/crash-00000001735000000000-0001.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/traces/trace-00000000000000000001.jsonl"))
    }
}
