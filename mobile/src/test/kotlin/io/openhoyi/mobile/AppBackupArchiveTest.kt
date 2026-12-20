package io.openhoyi.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AppBackupArchiveTest {
    private val sampleAppInfo = AppBackupAppInfo("0.2.0-test", 254L, "mock")
    private val sampleSummary = AppBackupSummary(
        customCurves = 2,
        curveSequences = 1,
        beans = 3,
        shots = 4,
        shotSamples = 2,
        hasCustomWallpaper = true,
        preferenceGroups = 2,
    )

    @Test
    fun preferencesCodecRoundTripsAllSupportedTypes() {
        val original = linkedMapOf<String, Any?>(
            "str" to "hello 中文",
            "int" to 42,
            "long" to 9_000_000_000L,
            "float" to 1.5f,
            "bool" to true,
            "set" to setOf("b", "a"),
            "ignoredNull" to null,
        )
        val encoded = AppBackupPreferencesCodec.encode(original)
        val decoded = AppBackupPreferencesCodec.decode(encoded)
        assertEquals("hello 中文", decoded["str"])
        assertEquals(42, decoded["int"])
        assertEquals(9_000_000_000L, decoded["long"])
        assertEquals(1.5f, decoded["float"])
        assertEquals(true, decoded["bool"])
        assertEquals(setOf("a", "b"), decoded["set"])
        assertFalse(decoded.containsKey("ignoredNull"))
    }

    @Test
    fun archiveRoundTripsAndVerifiesChecksums() {
        val wallpaperId = "12345678-1234-1234-1234-123456789abc"
        val payloads = linkedMapOf(
            "files/custom_curves_v1.json" to """{"curves":[]}""".toByteArray(),
            "files/shot_samples/samples-shot_1.tsv" to "header\nrow".toByteArray(),
            "backgrounds/image-$wallpaperId.jpg" to byteArrayOf(1, 2, 3, 4),
            "prefs/appearance.json" to AppBackupPreferencesCodec.encode(mapOf("dark" to true)),
        )
        val out = ByteArrayOutputStream()
        val written = AppBackupArchive.write(
            output = out,
            createdAtMs = 1_733_800_000_000L,
            appInfo = sampleAppInfo,
            kind = AppBackupKind.MANUAL,
            summary = sampleSummary,
            payloads = payloads,
        )
        val verified = AppBackupArchive.readAndVerify(ByteArrayInputStream(out.toByteArray()))
        assertEquals(written, verified.manifest)
        assertEquals(payloads.keys, verified.payloads.keys)
        payloads.forEach { (path, bytes) ->
            assertArrayEquals(path, bytes, verified.payloads[path])
        }
    }

    @Test
    fun archiveRejectsTamperedEntryChecksum() {
        val out = ByteArrayOutputStream()
        val originalBytes = """{"ok":true}""".toByteArray()
        val manifest = AppBackupManifest(
            schemaVersion = AppBackupSpec.SCHEMA_VERSION,
            createdAtMs = 1_733_800_000_000L,
            appInfo = sampleAppInfo,
            kind = AppBackupKind.MANUAL,
            summary = sampleSummary,
            entries = listOf(
                AppBackupManifestEntry(
                    path = "files/custom_curves_v1.json",
                    size = originalBytes.size.toLong(),
                    sha256 = AppBackupArchive.sha256(originalBytes),
                ),
            ),
        )
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(AppBackupSpec.MANIFEST_PATH))
            zip.write(AppBackupArchive.encodeManifest(manifest))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("files/custom_curves_v1.json"))
            zip.write("""{"ok":fail}""".toByteArray())
            zip.closeEntry()
        }
        try {
            AppBackupArchive.readAndVerify(ByteArrayInputStream(out.toByteArray()))
            fail("Expected tampered backup to be rejected")
        } catch (_: InvalidBackupArchiveException) {
            // expected
        }
    }

    @Test
    fun archiveRejectsZipSlipAndSensitivePaths() {
        assertFalse(AppBackupSpec.isAllowedArchivePath("../escape.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/../escape.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/coffee_credentials.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/coffee_credential_failures.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/ai_credentials_v1.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/ai_automatic_shot_review_setting_v1.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/ai_consent.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/devices.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/machine_write_safety.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/app_backup.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/pending_shot.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/ai-usage-v1.json"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/ai_sessions_v1.enc"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("backgrounds/draft-12345678-1234-1234-1234-123456789abc.jpg"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("files/${AppShotReview.ATTEMPTS_FILE}"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("files/${BeanSyncLinkStore.FILE_NAME}"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("prefs/${BeanShelfSyncPreferences.PREFS_NAME}.json"))
        // Sync secrets MUST NEVER be included in backup whitelists
        assertFalse(AppBackupSpec.isAllowedArchivePath("files/${BeanSyncSecretsStore.FILE_NAME}"))
        assertFalse(AppBackupSpec.isAllowedArchivePath("prefs/beanshelf_sync_secrets.json"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("prefs/${LabelPrinterPreferences.PREFS_NAME}.json"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("prefs/${AiReasoningPreference.FILE}.json"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("prefs/${LiveStageRecipePreference.PREFERENCES}.json"))
        assertEquals(FixedChartAxes.PREFERENCES, LiveStageRecipePreference.PREFERENCES)
        assertEquals(AppBackupSpec.CORE_FILES.size, AppBackupSpec.CORE_FILES.toSet().size)
        assertEquals(AppBackupSpec.ALL_PREFERENCES.size, AppBackupSpec.ALL_PREFERENCES.toSet().size)
        assertTrue(AppBackupSpec.isAllowedArchivePath("files/shot_samples/samples-abc_123.tsv"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("files/shot_samples/beverage-samples-abc_123.tsv"))
        assertTrue(AppBackupSpec.isAllowedArchivePath("files/shot_samples/compensation-samples-abc_123.tsv"))

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("prefs/coffee_credentials.json"))
            zip.write("secret".toByteArray())
            zip.closeEntry()
        }
        try {
            AppBackupArchive.readAndVerify(ByteArrayInputStream(out.toByteArray()))
            fail("Expected disallowed entry path to be rejected")
        } catch (_: InvalidBackupArchiveException) {
            // expected
        }
    }

    @Test
    fun archiveReportsUnsupportedFutureSchemaVersion() {
        val futureManifest = """
            {
              "format": "openhoyi-app-backup",
              "schemaVersion": 99,
              "createdAtMs": 1733800000000,
              "appVersionName": "9.0.0",
              "appVersionCode": 900,
              "appBuildType": "release",
              "backupKind": "manual",
              "summary": {"customCurves":0,"curveSequences":0,"beans":0,"shots":0,"shotSamples":0,"hasCustomWallpaper":false,"preferenceGroups":0},
              "entries": []
            }
        """.trimIndent().toByteArray()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(AppBackupSpec.MANIFEST_PATH))
            zip.write(futureManifest)
            zip.closeEntry()
        }
        try {
            AppBackupArchive.readAndVerify(ByteArrayInputStream(out.toByteArray()))
            fail("Expected UnsupportedBackupVersionException")
        } catch (error: UnsupportedBackupVersionException) {
            assertEquals(99, error.foundVersion)
        }
    }
}
