package io.openhoyi.trace

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CrashReportStoreTest {
    private fun tempDir(prefix: String = "crash-store-test"): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    @Test
    fun formatReportIncludesMetadataCauseChainAndValidJson() {
        val store = CrashReportStore(tempDir(), now = { 1735000000123L })
        val root = IllegalArgumentException("bad argument value")
        val middle = IllegalStateException("middle state failed", root)
        val top = RuntimeException("top crash", middle)
        top.addSuppressed(UnsupportedOperationException("suppressed detail"))

        val context = CrashContext(
            appInfo = TraceAppInfo("0.2.0", 311L, "release"),
            sessionId = "session-abc-123",
            processName = "io.openhoyi.mobile",
            deviceInfo = CrashDeviceInfo(
                apiLevel = 35,
                release = "15",
                brand = "Xiaomi",
                manufacturer = "Xiaomi",
                model = "24091RPADG",
            ),
            isMainThread = { it.name == "main-test" },
        )
        val thread = Thread("main-test")

        val bytes = store.formatReport(thread, top, timestampMs = 1735000000123L, context = context)
        val json = JSONObject(bytes.toString(Charsets.UTF_8))

        assertEquals(CrashReportStore.SCHEMA_VERSION, json.getInt("schema"))
        assertEquals(1735000000123L, json.getLong("timestampMs"))
        assertEquals("session-abc-123", json.getString("sessionId"))
        assertEquals("io.openhoyi.mobile", json.getString("processName"))

        val app = json.getJSONObject("app")
        assertEquals("0.2.0", app.getString("versionName"))
        assertEquals(311L, app.getLong("versionCode"))
        assertEquals("release", app.getString("buildType"))

        val threadJson = json.getJSONObject("thread")
        assertEquals("main-test", threadJson.getString("name"))
        assertTrue(threadJson.getBoolean("isMain"))

        val device = json.getJSONObject("device")
        assertEquals(35, device.getInt("apiLevel"))
        assertEquals("15", device.getString("release"))
        assertEquals("24091RPADG", device.getString("model"))

        val ex = json.getJSONObject("exception")
        assertEquals("java.lang.RuntimeException", ex.getString("type"))
        assertEquals("top crash", ex.getString("message"))
        assertFalse(ex.getBoolean("truncated"))

        val causes = ex.getJSONArray("causes")
        assertEquals(2, causes.length())
        assertEquals("java.lang.IllegalStateException", causes.getJSONObject(0).getString("type"))
        assertEquals("middle state failed", causes.getJSONObject(0).getString("message"))
        assertEquals("java.lang.IllegalArgumentException", causes.getJSONObject(1).getString("type"))
        assertEquals("bad argument value", causes.getJSONObject(1).getString("message"))

        val stack = ex.getString("stackTrace")
        assertTrue(stack.contains("java.lang.RuntimeException: top crash"))
        assertTrue(stack.contains("Caused by: java.lang.IllegalStateException: middle state failed"))
        assertTrue(stack.contains("Caused by: java.lang.IllegalArgumentException: bad argument value"))
        assertTrue(stack.contains("Suppressed: java.lang.UnsupportedOperationException: suppressed detail"))
    }

    @Test
    fun formatReportHandlesCircularCausesAndDeepChainsSafely() {
        val store = CrashReportStore(tempDir(), maxCauseDepth = 3)
        // Build a synthetic chain deeper than maxCauseDepth.
        var deep: Throwable = IllegalStateException("cause-5")
        for (i in 4 downTo 0) {
            deep = RuntimeException("cause-$i", deep)
        }
        val deepJson = JSONObject(store.formatReport(Thread.currentThread(), deep).toString(Charsets.UTF_8))
        val deepEx = deepJson.getJSONObject("exception")
        assertEquals(3, deepEx.getJSONArray("causes").length())
        assertTrue(deepEx.getBoolean("truncated"))
        assertTrue(deepEx.getString("stackTrace").contains("max cause depth reached"))

        // Circular reference via overridden cause getter must terminate safely.
        val cyclic = object : RuntimeException("self-cycle") {
            override val cause: Throwable get() = this
        }
        val cyclicJson = JSONObject(store.formatReport(Thread.currentThread(), cyclic).toString(Charsets.UTF_8))
        val cyclicEx = cyclicJson.getJSONObject("exception")
        assertEquals(0, cyclicEx.getJSONArray("causes").length())
        assertTrue(cyclicEx.getString("stackTrace").contains("CIRCULAR REFERENCE"))
    }

    @Test
    fun formatReportRedactsSensitiveTokensAndTruncatesLongPayloadsToValidJson() {
        val store = CrashReportStore(
            tempDir(),
            maxReportBytes = 1024,
            maxMessageChars = 300,
            maxStackTraceChars = 2000,
        )
        val secretMsg = "Auth failed: Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.supersecret " +
            "key=sk-1234567890abcdef123456 " +
            "url=https://user:myPass99@api.example.com/v1?api_key=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz " +
            "json={\"password\":\"hunter2\",\"token\":\"tok_secret_999\"} " +
            "pad=" + "A".repeat(800)
        val error = IllegalStateException(secretMsg)
        error.stackTrace = Array(120) { idx ->
            StackTraceElement("io.openhoyi.mobile.FakeClass", "step$idx", "FakeClass.kt", idx + 1)
        }

        val bytes = store.formatReport(Thread.currentThread(), error)
        assertTrue("Report must stay within maxReportBytes, was ${bytes.size}", bytes.size <= 1024)

        val text = bytes.toString(Charsets.UTF_8)
        assertFalse(text.contains("supersecret"))
        assertFalse(text.contains("sk-1234567890abcdef123456"))
        assertFalse(text.contains("myPass99"))
        assertFalse(text.contains("AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz"))
        assertFalse(text.contains("hunter2"))
        assertFalse(text.contains("tok_secret_999"))
        assertTrue(text.contains(CrashSanitizer.REDACTED))

        val json = JSONObject(text)
        val ex = json.getJSONObject("exception")
        assertTrue(ex.getBoolean("truncated"))
        assertTrue(ex.getString("message").length <= 300)
        assertTrue(ex.getString("message").endsWith(CrashSanitizer.TRUNCATED_SUFFIX))
    }

    @Test
    fun recordCrashEnforcesMaxFilesAndMaxTotalBytesAndPreservesForeignFiles() {
        val dir = tempDir()
        val foreign = File(dir, "keep-me.txt").apply { writeText("foreign-content") }
        var clock = 1_700_000_000_000L
        val store = CrashReportStore(
            directory = dir,
            maxFiles = 3,
            maxTotalBytes = 64 * 1024L,
            now = { clock.also { clock += 1_000L } },
        )

        val recorded = (1..5).map { idx ->
            requireNotNull(store.recordCrash(Thread("t-$idx"), RuntimeException("crash-$idx")))
        }

        val remaining = store.listCrashFiles()
        assertEquals(3, remaining.size)
        assertFalse(recorded[0].exists())
        assertFalse(recorded[1].exists())
        assertTrue(recorded[2].exists())
        assertTrue(recorded[3].exists())
        assertTrue(recorded[4].exists())
        assertTrue(foreign.exists())

        val exported = store.exportEntries()
        assertEquals(3, exported.size)
        assertTrue(exported.all { it.name.startsWith("crashes/crash-") && it.name.endsWith(".json") })
        assertTrue(exported.last().content.toString(Charsets.UTF_8).contains("crash-5"))
        assertTrue(store.storageBytes() > 0L)

        // Tight total byte limit evicts older files too.
        val tightDir = tempDir("crash-tight-bytes")
        val tightStore = CrashReportStore(
            directory = tightDir,
            maxFiles = 20,
            maxTotalBytes = 2_500L,
            maxReportBytes = 1_000,
            now = { clock.also { clock += 1_000L } },
        )
        repeat(8) { idx ->
            assertNotNull(tightStore.recordCrash(Thread("tight-$idx"), RuntimeException("tight-$idx")))
        }
        assertTrue(tightStore.storageBytes() <= 2_500L)
        assertTrue(tightStore.listCrashFiles().isNotEmpty())
        assertTrue(tightStore.listCrashFiles().last().readText().contains("tight-7"))

        // clear removes owned reports while preserving foreign files.
        assertTrue(store.clear())
        assertEquals(0, store.listCrashFiles().size)
        assertEquals(0L, store.storageBytes())
        assertTrue(foreign.exists())
    }

    @Test
    fun recordCrashFailsSafeWhenDirectoryIsInvalidFile() {
        val blocker = File(tempDir(), "not-a-dir").apply { writeText("occupied") }
        val store = CrashReportStore(blocker)
        assertNull(store.recordCrash(Thread.currentThread(), RuntimeException("boom")))
        assertTrue(store.listCrashFiles().isEmpty())
        assertTrue(store.exportEntries().isEmpty())
        assertEquals(0L, store.storageBytes())
    }
}
