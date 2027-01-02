package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog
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
            "ai_credentials_v1" to mutableMapOf<String, Any>("sealed" to "ciphertext-api-key", "epoch" to "11111111-2222-3333-4444-555555555555"),
            "ai_automatic_shot_review_setting_v1" to mutableMapOf<String, Any>("authorized_deepseek_epoch" to "11111111-2222-3333-4444-555555555555"),
            "devices" to mutableMapOf<String, Any>("coffee" to "AA:BB:CC:DD:EE:FF"),
            DeviceAutoConnectSessionStore.PREFERENCES to mutableMapOf<String, Any>(
                DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID to 12L,
                DeviceAutoConnectSessionStore.KEY_USE_ELAPSED to 15_000L,
                DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED to true,
            ),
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
        store.shotSamples["compensation-samples-shot-1.tsv"] =
            "# openhoyi-shot-temp-compensation-v1\n# source=app-shot-settings-v1\n# raw-sha256=deadbeef\nbrewCompensationTenthsC=10\n".toByteArray()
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
        assertEquals(setOf("samples-shot-1.tsv", "compensation-samples-shot-1.tsv"), store.shotSamples.keys)
        assertTrue(
            store.shotSamples["compensation-samples-shot-1.tsv"]!!
                .toString(Charsets.UTF_8)
                .contains("brewCompensationTenthsC=10"),
        )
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

    @Test
    fun backupAndRestorePreservesLabelPrinterStageOverlayAiReasoningAndReviewCacheWhileIsolatingSecrets() {
        val store = FakeBackupStoreAccess()

        // 1. Label printer preferences (Supvan T50 Pro bound device, density, manual paper spec, content toggles)
        val labelPrefBacking = linkedMapOf<String, Any>()
        val labelPrefs = LabelPrinterPreferences(object : LabelPrinterPreferences.Storage {
            override fun read(key: String): String? = labelPrefBacking[key] as? String
            override fun write(values: Map<String, String?>): Boolean {
                values.forEach { (k, v) -> if (v == null) labelPrefBacking.remove(k) else labelPrefBacking[k] = v }
                return true
            }
        })
        assertTrue(
            labelPrefs.save(
                LabelPrinterSettings(
                    boundAddress = "A4:93:40:11:22:33",
                    boundName = "T50Pro-8812",
                    boundModelHint = "T50 Pro",
                    preferredTransport = TransportKind.BLE_GATT,
                    densityPreset = 3,
                    lastManualSpec = SupvanMediaCatalog.customSpec(40, 60, LabelPaperType.DIE_CUT),
                    horizontalOffsetDots = 8,
                    includeFlavor = true,
                    includeQr = true,
                    includeAiReview = false,
                ),
            ),
        )
        store.prefs[LabelPrinterPreferences.PREFS_NAME] = labelPrefBacking

        // 2. Live stage recipe overlay preference (stored inside chart_display alongside fixed axes)
        store.prefs[LiveStageRecipePreference.PREFERENCES] = mutableMapOf(
            FixedChartAxes.KEY to true,
            LiveStageRecipePreference.KEY to true,
        )

        // 3. HOYI.AI reasoning effort preference (stored in SharedPreferences "ai_reasoning", key "effort")
        store.prefs[AiReasoningPreference.FILE] = mutableMapOf(
            AiReasoningPreference.KEY to AiReasoningEffort.MAX.apiValue,
        )

        // 4. Automatic AI shot review cache ledger (used to reprint AI cup stickers after restore)
        var reviewBytes: ByteArray? = null
        val ledger = BoundedShotReviewLedger(
            readBytes = { reviewBytes },
            writeBytes = { bytes -> reviewBytes = bytes.copyOf() },
        )
        ledger.publishRetained(setOf("shot-42"))
        assertTrue(ledger.reserve("shot-42"))
        ledger.finish("shot-42", ShotReviewResult(ShotReviewStatus.READY, "甜感饱满，尾段干净。"))
        store.coreFiles[AppShotReview.ATTEMPTS_FILE] = requireNotNull(reviewBytes)

        // 5. Persistent default extraction bean preference
        store.prefs[DefaultBeanPreference.PREFS_NAME] = mutableMapOf(
            DefaultBeanPreference.KEY_BEAN_ID to "bean-daily",
            DefaultBeanPreference.KEY_PREFERRED_BATCH_ID to "batch-daily-1",
            DefaultBeanPreference.KEY_DOSE_MG to 18_500L,
        )

        // Seed sensitive credentials in prefs map too to verify backup engine never reads/exports them.
        store.prefs["ai_credentials_v1"] = mutableMapOf("sealed" to "DO-NOT-EXPORT")
        store.prefs["ai_automatic_shot_review_setting_v1"] = mutableMapOf("authorized_deepseek_epoch" to "DO-NOT-EXPORT")
        store.prefs["coffee_credentials"] = mutableMapOf("token" to "DO-NOT-EXPORT")
        store.prefs[DeviceAutoConnectSessionStore.PREFERENCES] = mutableMapOf(
            DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID to 99L,
            DeviceAutoConnectSessionStore.KEY_USE_ELAPSED to 45_000L,
            DeviceAutoConnectSessionStore.KEY_USE_WALL to 1_733_900_000_000L,
            DeviceAutoConnectSessionStore.KEY_USE_BOOT to 1,
            DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED to false,
        )

        val engine = AppBackupEngine(store, now = { 1_733_900_000_000L })
        val archiveBytes = ByteArrayOutputStream()
        val manifest = engine.createBackup(archiveBytes, AppBackupKind.MANUAL)
        val entryPaths = manifest.entries.map { it.path }.toSet()

        assertTrue("files/${AppShotReview.ATTEMPTS_FILE}" in entryPaths)
        assertTrue("prefs/${LabelPrinterPreferences.PREFS_NAME}.json" in entryPaths)
        assertTrue("prefs/${LiveStageRecipePreference.PREFERENCES}.json" in entryPaths)
        assertTrue("prefs/${AiReasoningPreference.FILE}.json" in entryPaths)
        assertTrue("prefs/${DefaultBeanPreference.PREFS_NAME}.json" in entryPaths)
        assertFalse(entryPaths.any { it.contains("ai_credentials") })
        assertFalse(entryPaths.any { it.contains("ai_automatic_shot_review_setting") })
        assertFalse(entryPaths.any { it.contains("coffee_credentials") })
        assertFalse(entryPaths.any { it.contains("devices") })
        assertFalse(entryPaths.any { it.contains(DeviceAutoConnectSessionStore.PREFERENCES) })
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/${DeviceAutoConnectSessionStore.PREFERENCES}.json"))

        // Simulate restoring onto a clean device with its own sensitive credentials.
        val targetStore = FakeBackupStoreAccess()
        val verified = engine.inspectBackup(ByteArrayInputStream(archiveBytes.toByteArray()))
        AppBackupEngine(targetStore, now = { 1_733_900_050_000L }).restoreBackup(verified)

        // Verify 1: Label printer settings restored completely
        val restoredLabelPrefs = LabelPrinterPreferences(object : LabelPrinterPreferences.Storage {
            override fun read(key: String): String? = targetStore.prefs[LabelPrinterPreferences.PREFS_NAME]?.get(key) as? String
            override fun write(values: Map<String, String?>): Boolean = false
        }).current()
        assertEquals("A4:93:40:11:22:33", restoredLabelPrefs.boundAddress)
        assertEquals("T50Pro-8812", restoredLabelPrefs.boundName)
        assertEquals("T50 Pro", restoredLabelPrefs.boundModelHint)
        assertEquals(TransportKind.BLE_GATT, restoredLabelPrefs.preferredTransport)
        assertEquals(3, restoredLabelPrefs.densityPreset)
        assertEquals(40, restoredLabelPrefs.lastManualSpec.widthMm)
        assertEquals(60, restoredLabelPrefs.lastManualSpec.heightMm)
        assertEquals(LabelPaperType.DIE_CUT, restoredLabelPrefs.lastManualSpec.type)
        assertEquals(8, restoredLabelPrefs.horizontalOffsetDots)
        assertTrue(restoredLabelPrefs.includeFlavor)
        assertTrue(restoredLabelPrefs.includeQr)
        assertFalse(restoredLabelPrefs.includeAiReview)

        // Verify 2: Live stage recipe overlay preference restored
        assertEquals(true, targetStore.prefs[LiveStageRecipePreference.PREFERENCES]?.get(LiveStageRecipePreference.KEY))
        assertEquals(true, targetStore.prefs[FixedChartAxes.PREFERENCES]?.get(FixedChartAxes.KEY))

        // Verify 3: AI reasoning effort preference restored
        assertEquals(
            AiReasoningEffort.MAX,
            AiReasoningEffort.fromStored(targetStore.prefs[AiReasoningPreference.FILE]?.get(AiReasoningPreference.KEY) as? String),
        )

        // Verify 4: Automatic AI shot review cache restored and readable by BoundedShotReviewLedger
        val restoredLedger = BoundedShotReviewLedger(
            readBytes = { targetStore.coreFiles[AppShotReview.ATTEMPTS_FILE] },
            writeBytes = {},
        )
        val restoredReview = restoredLedger.read("shot-42")
        assertEquals(ShotReviewStatus.READY, restoredReview?.status)
        assertEquals("甜感饱满，尾段干净。", restoredReview?.text)

        // Verify 5: Persistent default extraction bean preference restored
        assertEquals("bean-daily", targetStore.prefs[DefaultBeanPreference.PREFS_NAME]?.get(DefaultBeanPreference.KEY_BEAN_ID))
        assertEquals("batch-daily-1", targetStore.prefs[DefaultBeanPreference.PREFS_NAME]?.get(DefaultBeanPreference.KEY_PREFERRED_BATCH_ID))
        assertEquals(18_500L, targetStore.prefs[DefaultBeanPreference.PREFS_NAME]?.get(DefaultBeanPreference.KEY_DOSE_MG))

        // Verify sensitive stores on target device were never overwritten or exported
        assertNull(targetStore.prefs["ai_credentials_v1"])
        assertNull(targetStore.prefs["ai_automatic_shot_review_setting_v1"])
        assertNull(targetStore.prefs["coffee_credentials"])
        assertNull(targetStore.prefs[DeviceAutoConnectSessionStore.PREFERENCES])
        assertEquals("ciphertext-api-key", targetStore.untouchedSensitivePrefs["ai_credentials_v1"]?.get("sealed"))
        assertEquals(12L, targetStore.untouchedSensitivePrefs[DeviceAutoConnectSessionStore.PREFERENCES]?.get(DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID))
    }

    @Test
    fun backupAndRestorePreservesTodayBeanMenuPreferencesAndRemainsCompatibleWithLegacyArchives() {
        val sourceStore = FakeBackupStoreAccess()
        sourceStore.prefs[TodayMenuPreferences.PREFS_NAME] = mutableMapOf(
            TodayMenuPreferences.KEY_BAR_SIGNATURE to "STUDIO COFFEE BAR",
            TodayMenuPreferences.KEY_HIDDEN_BATCH_IDS to setOf("batch-hide-1", "batch-hide-2"),
            TodayMenuPreferences.KEY_SHOWN_HOLD_BATCH_IDS to setOf("batch-frozen-1"),
        )
        sourceStore.prefs["coffee_credentials"] = mutableMapOf("token" to "DO-NOT-EXPORT")

        assertTrue(AppBackupSpec.isAllowedArchivePath("prefs/${TodayMenuPreferences.PREFS_NAME}.json"))

        val engine = AppBackupEngine(sourceStore, now = { 1_733_950_000_000L })
        val archiveBytes = ByteArrayOutputStream()
        val manifest = engine.createBackup(archiveBytes, AppBackupKind.MANUAL)
        val entryPaths = manifest.entries.map { it.path }.toSet()
        assertTrue("prefs/${TodayMenuPreferences.PREFS_NAME}.json" in entryPaths)
        assertFalse(entryPaths.any { it.contains("coffee_credentials") })

        val targetStore = FakeBackupStoreAccess()
        val verified = engine.inspectBackup(ByteArrayInputStream(archiveBytes.toByteArray()))
        AppBackupEngine(targetStore, now = { 1_733_950_010_000L }).restoreBackup(verified)

        val restored = targetStore.prefs[TodayMenuPreferences.PREFS_NAME]
        assertEquals("STUDIO COFFEE BAR", restored?.get(TodayMenuPreferences.KEY_BAR_SIGNATURE))
        assertEquals(setOf("batch-hide-1", "batch-hide-2"), restored?.get(TodayMenuPreferences.KEY_HIDDEN_BATCH_IDS))
        assertEquals(setOf("batch-frozen-1"), restored?.get(TodayMenuPreferences.KEY_SHOWN_HOLD_BATCH_IDS))
        assertNull(targetStore.prefs["coffee_credentials"])

        // Legacy backup without prefs/today_bean_menu.json restores cleanly without error
        val legacySource = FakeBackupStoreAccess()
        legacySource.prefs["appearance"] = mutableMapOf("dark" to true)
        val legacyArchive = ByteArrayOutputStream()
        AppBackupEngine(legacySource, now = { 1_733_960_000_000L }).createBackup(legacyArchive, AppBackupKind.MANUAL)
        val legacyVerified = engine.inspectBackup(ByteArrayInputStream(legacyArchive.toByteArray()))
        assertFalse(legacyVerified.payloads.containsKey("prefs/${TodayMenuPreferences.PREFS_NAME}.json"))
        AppBackupEngine(targetStore, now = { 1_733_960_010_000L }).restoreBackup(legacyVerified)
        assertEquals(true, targetStore.prefs["appearance"]?.get("dark"))
        assertTrue(targetStore.prefs[TodayMenuPreferences.PREFS_NAME].orEmpty().isEmpty())
    }

    @Test
    fun backupAndRestorePreservesCurveGroupsAndRemainsCompatibleWithZeroGroupsAndLegacyArchives() {
        val sourceStore = FakeBackupStoreAccess()
        var groupRaw: String? = null
        val groupStore = CurveGroupStore(object : CurveGroupStore.Storage {
            override fun read(): String? = groupRaw
            override fun write(value: String) { groupRaw = value }
            override fun delete() { groupRaw = null }
        }, clock = { 1_733_970_000_000L })
        val g1 = groupStore.createGroup("早八奶咖", listOf("factory-v3-001", "adv-preset-classic-9to6"))
        sourceStore.coreFiles[CurveGroupStore.FILE_NAME] = requireNotNull(groupRaw).toByteArray(Charsets.UTF_8)

        assertTrue(AppBackupSpec.isAllowedArchivePath("files/${CurveGroupStore.FILE_NAME}"))

        val engine = AppBackupEngine(sourceStore, now = { 1_733_970_010_000L })
        val archiveBytes = ByteArrayOutputStream()
        val manifest = engine.createBackup(archiveBytes, AppBackupKind.MANUAL)
        assertTrue(manifest.entries.any { it.path == "files/${CurveGroupStore.FILE_NAME}" })

        val targetStore = FakeBackupStoreAccess()
        val verified = engine.inspectBackup(ByteArrayInputStream(archiveBytes.toByteArray()))
        AppBackupEngine(targetStore, now = { 1_733_970_020_000L }).restoreBackup(verified)

        val restoredBytes = targetStore.coreFiles[CurveGroupStore.FILE_NAME]
        assertTrue(restoredBytes != null)
        val reopened = CurveGroupStore(object : CurveGroupStore.Storage {
            override fun read(): String? = restoredBytes?.toString(Charsets.UTF_8)
            override fun write(value: String) = Unit
            override fun delete() = Unit
        })
        assertEquals(listOf(g1), reopened.groups())

        // Legacy / zero-group backup omits files/curve_groups_v1.json and clears local groups on restore.
        val zeroGroupSource = FakeBackupStoreAccess()
        zeroGroupSource.prefs["appearance"] = mutableMapOf("dark" to false)
        val zeroArchive = ByteArrayOutputStream()
        val zeroManifest = AppBackupEngine(zeroGroupSource, now = { 1_733_980_000_000L }).createBackup(zeroArchive, AppBackupKind.MANUAL)
        assertFalse(zeroManifest.entries.any { it.path == "files/${CurveGroupStore.FILE_NAME}" })
        val zeroVerified = engine.inspectBackup(ByteArrayInputStream(zeroArchive.toByteArray()))
        AppBackupEngine(targetStore, now = { 1_733_980_010_000L }).restoreBackup(zeroVerified)
        assertNull(targetStore.coreFiles[CurveGroupStore.FILE_NAME])
    }
}
