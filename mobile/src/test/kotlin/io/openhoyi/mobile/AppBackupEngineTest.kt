package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class AppBackupEngineTest {
    private class FakeBackupStoreAccess : AppBackupStoreAccess {
        val coreFiles = linkedMapOf<String, ByteArray>()
        val shotSamples = linkedMapOf<String, ByteArray>()
        val wallpapers = linkedMapOf<String, ByteArray>()
        val prefs = linkedMapOf<String, MutableMap<String, Any>>()
        val untouchedSensitivePrefs = linkedMapOf(
            "coffee_credentials" to mutableMapOf<String, Any>("token" to "keep-secret"),
            "devices" to mutableMapOf<String, Any>("coffee" to "AA:BB:CC:DD:EE:FF"),
            "machine_write_safety" to mutableMapOf<String, Any>("pending" to "preserve-unknown"),
        )
        var failOnPreferenceWrite: String? = null

        override fun appInfo(): AppBackupAppInfo = AppBackupAppInfo("0.2.0-test", 254L, "mock")

        override fun readCoreFile(name: String): ByteArray? = coreFiles[name]?.copyOf()

        override fun writeCoreFile(name: String, bytes: ByteArray) {
            coreFiles[name] = bytes.copyOf()
        }

        override fun deleteCoreFile(name: String) {
            coreFiles.remove(name)
        }

        override fun readShotSamples(): Map<String, ByteArray> = shotSamples.mapValues { it.value.copyOf() }

        override fun replaceShotSamples(files: Map<String, ByteArray>) {
            shotSamples.clear()
            files.forEach { (k, v) -> shotSamples[k] = v.copyOf() }
        }

        override fun readActiveWallpaper(id: String): ByteArray? = wallpapers[id]?.copyOf()

        override fun replaceActiveWallpaper(id: String?, bytes: ByteArray?) {
            wallpapers.clear()
            if (id != null && bytes != null) wallpapers[id] = bytes.copyOf()
        }

        override fun readPreferences(name: String): Map<String, Any?> = prefs[name]?.toMap().orEmpty()

        override fun replacePreferences(name: String, entries: Map<String, Any>) {
            if (failOnPreferenceWrite == name) throw IOException("Simulated preference commit failure")
            prefs[name] = LinkedHashMap(entries)
        }
    }

    @Test
    fun backupAndRestoreRoundTripPreservesDataAndReplacesCurrentState() {
        val store = FakeBackupStoreAccess()
        val wallpaperId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

        // Populate realistic bean inventory bytes.
        var beanBytes: ByteArray? = null
        val inventory = BeanInventory(object : InventoryStorage {
            override fun read(): ByteArray? = beanBytes
            override fun write(bytes: ByteArray) { beanBytes = bytes }
        })
        inventory.addBatch("evt-1", BeanBatch("batch-1", Bean("bean-1", "Yirgacheffe"), 250_000L))
        store.coreFiles["bean_inventory_v1.bin"] = requireNotNull(beanBytes)

        // Populate realistic brew journal bytes.
        var journalText: String? = null
        val journal = BrewJournal(object : BrewJournal.Storage {
            override fun read(): String? = journalText
            override fun write(value: String) { journalText = value }
        })
        journal.observe(
            BrewJournal.Observation(
                id = "shot-1",
                curveId = "manual",
                startedAtMs = 1_733_800_000_000L,
                endedAtMs = 1_733_800_028_000L,
                elapsedMs = 28_000L,
                status = "ENDED",
                reason = "done",
                weightHundredthsGram = 3650,
            ),
        )
        store.coreFiles["brew_journal_v1.json"] = requireNotNull(journalText).toByteArray()
        store.coreFiles["bean_metadata_v1.json"] = """{"notes":"floral"}""".toByteArray()
        store.shotSamples["samples-shot-1.tsv"] = "header\n0\t90\t20\t5\t9300\t0\t0\ttrue".toByteArray()
        store.wallpapers[wallpaperId] = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22)
        store.prefs["page_background"] = mutableMapOf("applied" to "photo:$wallpaperId|22")
        store.prefs["appearance"] = mutableMapOf("dark" to true, "style" to "studio")
        store.prefs["presets"] = mutableMapOf("slot_1" to "curve-1")

        val engine = AppBackupEngine(store, now = { 1_733_800_100_000L })
        val archiveBytes = ByteArrayOutputStream()
        val manifest = engine.createBackup(archiveBytes, AppBackupKind.MANUAL)

        assertEquals(1, manifest.summary.beans)
        assertEquals(1, manifest.summary.shots)
        assertEquals(1, manifest.summary.shotSamples)
        assertTrue(manifest.summary.hasCustomWallpaper)
        assertEquals(2, manifest.summary.preferenceGroups)

        // Mutate device state completely (including extra files that should be cleared by overwrite restore).
        store.coreFiles.clear()
        store.coreFiles["legacy_curves.json"] = "stale-curve".toByteArray()
        store.shotSamples.clear()
        store.shotSamples["samples-stale.tsv"] = "stale".toByteArray()
        store.wallpapers.clear()
        store.prefs.clear()
        store.prefs["appearance"] = mutableMapOf("dark" to false)

        val verified = engine.inspectBackup(ByteArrayInputStream(archiveBytes.toByteArray()))
        engine.restoreBackup(verified)

        assertArrayEquals(beanBytes, store.coreFiles["bean_inventory_v1.bin"])
        assertEquals(journalText, store.coreFiles["brew_journal_v1.json"]?.toString(Charsets.UTF_8))
        assertNull(store.coreFiles["legacy_curves.json"])
        assertEquals(setOf("samples-shot-1.tsv"), store.shotSamples.keys)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22), store.wallpapers[wallpaperId])
        assertEquals(true, store.prefs["appearance"]?.get("dark"))
        assertEquals("curve-1", store.prefs["presets"]?.get("slot_1"))
        // Sensitive and device-safety stores remain completely untouched.
        assertEquals("keep-secret", store.untouchedSensitivePrefs["coffee_credentials"]?.get("token"))
        assertEquals("preserve-unknown", store.untouchedSensitivePrefs["machine_write_safety"]?.get("pending"))
    }

    @Test
    fun restoreRollsBackWhenWriteFailsMidway() {
        val store = FakeBackupStoreAccess()
        store.coreFiles["bean_metadata_v1.json"] = """{"state":"before"}""".toByteArray()
        store.prefs["appearance"] = mutableMapOf("dark" to false)

        // Create a different backup archive to restore.
        val sourceStore = FakeBackupStoreAccess()
        sourceStore.coreFiles["bean_metadata_v1.json"] = """{"state":"from-backup"}""".toByteArray()
        sourceStore.prefs["appearance"] = mutableMapOf("dark" to true)
        val backupBytes = ByteArrayOutputStream()
        AppBackupEngine(sourceStore, now = { 1000L }).createBackup(backupBytes, AppBackupKind.MANUAL)

        val engine = AppBackupEngine(store, now = { 2000L })
        val verified = engine.inspectBackup(ByteArrayInputStream(backupBytes.toByteArray()))
        store.failOnPreferenceWrite = "appearance"

        try {
            engine.restoreBackup(verified)
            fail("Expected restore failure")
        } catch (_: AppBackupException) {
            // expected
        } finally {
            store.failOnPreferenceWrite = null
        }

        // Core file written before failure must be rolled back to original content.
        assertEquals("""{"state":"before"}""", store.coreFiles["bean_metadata_v1.json"]?.toString(Charsets.UTF_8))
        assertFalse(store.prefs["appearance"]?.get("dark") as Boolean)
    }
}
