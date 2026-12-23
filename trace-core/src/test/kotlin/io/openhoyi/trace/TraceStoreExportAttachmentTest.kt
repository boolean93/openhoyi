package io.openhoyi.trace

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class TraceStoreExportAttachmentTest {
    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun exportZip(
        store: TraceStore,
        extraEntries: () -> List<TraceExportEntry> = { emptyList() },
    ): Map<String, String> {
        val output = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        store.export(open = { output }, extraEntries = extraEntries) {
            failure = it
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        failure?.let { throw AssertionError(it) }
        val entries = linkedMapOf<String, String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        return entries
    }

    @Test
    fun exportIncludesCrashReportsAndExitReasonsWithCompatibleMetadataSchema() {
        val traceDir = tempDir("trace-export-traces")
        val crashDir = tempDir("trace-export-crashes")
        val crashStore = CrashReportStore(crashDir, now = { 1735000001000L })
        val sessionId = "shared-session-42"
        val appInfo = TraceAppInfo("0.2.0", 312L, "mock")

        crashStore.recordCrash(
            Thread("main"),
            IllegalStateException("FragmentManager is already executing transactions"),
            CrashContext(appInfo = appInfo, sessionId = sessionId, processName = "io.openhoyi.mobile.mock"),
        )

        TraceStore(traceDir, appInfo = appInfo, sessionId = sessionId).use { traceStore ->
            traceStore.record("ui.open_bean_prep")
            val exitJson = "{\"schema\":1,\"collectedAtMs\":1735000002000,\"apiLevel\":35,\"entries\":[]}\n"
            val zip = exportZip(traceStore) {
                crashStore.exportEntries() + TraceExportEntry("exit-reasons.json", exitJson.toByteArray(Charsets.UTF_8))
            }

            assertTrue("metadata.json" in zip)
            val metadata = JSONObject(zip.getValue("metadata.json"))
            assertEquals(1, metadata.getInt("schema"))
            assertEquals(sessionId, metadata.getString("sessionId"))
            assertTrue(metadata.has("extraEntries"))

            val crashKeys = zip.keys.filter { it.startsWith("crashes/") && it.endsWith(".json") }
            assertEquals(1, crashKeys.size)
            val crashJson = JSONObject(zip.getValue(crashKeys.single()))
            assertEquals(sessionId, crashJson.getString("sessionId"))
            assertEquals(
                "FragmentManager is already executing transactions",
                crashJson.getJSONObject("exception").getString("message"),
            )

            assertEquals(exitJson, zip["exit-reasons.json"])
            assertEquals(1, zip.keys.count { it.startsWith("trace-") && it.endsWith(".jsonl") })
        }
    }

    @Test
    fun exportSucceedsWithoutCrashesOrExitReasonsAndSurvivesAttachmentErrors() {
        val traceDir = tempDir("trace-export-empty-extras")
        val crashDir = tempDir("trace-export-no-crashes")
        val crashStore = CrashReportStore(crashDir)

        TraceStore(traceDir).use { traceStore ->
            traceStore.record("ui.idle")

            val withoutExtras = exportZip(traceStore) { crashStore.exportEntries() }
            assertTrue("metadata.json" in withoutExtras)
            val meta = JSONObject(withoutExtras.getValue("metadata.json"))
            assertEquals(1, meta.getInt("schema"))
            assertFalse(meta.has("extraEntries"))
            assertTrue(withoutExtras.keys.none { it.startsWith("crashes/") || it == "exit-reasons.json" })

            // If extraEntries provider throws, main diagnostic export must still succeed.
            val afterProviderError = exportZip(traceStore) { throw IllegalStateException("exit reason API failed") }
            assertTrue("metadata.json" in afterProviderError)
            assertEquals(1, afterProviderError.keys.count { it.startsWith("trace-") && it.endsWith(".jsonl") })
        }
    }

    @Test
    fun exportFiltersUnsafeAndDuplicateExtraEntryNames() {
        val traceDir = tempDir("trace-export-unsafe-names")
        TraceStore(traceDir).use { traceStore ->
            val zip = exportZip(traceStore) {
                listOf(
                    TraceExportEntry("metadata.json", "evil".toByteArray()),
                    TraceExportEntry("../escape.json", "evil".toByteArray()),
                    TraceExportEntry("/abs.json", "evil".toByteArray()),
                    TraceExportEntry("trace-00000000000000000001.jsonl", "evil".toByteArray()),
                    TraceExportEntry("exit-reasons.json", "{\"ok\":1}".toByteArray()),
                    TraceExportEntry("exit-reasons.json", "{\"ok\":2}".toByteArray()),
                )
            }
            assertEquals(setOf("metadata.json", "exit-reasons.json"), zip.keys)
            assertEquals("{\"ok\":1}", zip["exit-reasons.json"])
            assertEquals(1, JSONObject(zip.getValue("metadata.json")).getInt("schema"))
        }
    }
}
