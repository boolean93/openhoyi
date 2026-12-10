package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBackupScheduleTest {
    @Test
    fun dueCheckRespectsEnableFolderPermissionAndIntervals() {
        val base = AppBackupSettings(
            autoEnabled = true,
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3ABackups",
            folderLabel = "Backups",
            interval = AppBackupInterval.DAILY,
            lastAutoBackupAtMs = null,
        )
        assertTrue(AppBackupSchedulePolicy.isAutoBackupDue(base, nowMs = 1_000_000L))
        assertFalse(AppBackupSchedulePolicy.isAutoBackupDue(base.copy(autoEnabled = false), nowMs = 1_000_000L))
        assertFalse(AppBackupSchedulePolicy.isAutoBackupDue(base.copy(treeUri = null), nowMs = 1_000_000L))
        assertFalse(
            AppBackupSchedulePolicy.isAutoBackupDue(
                base.copy(lastAutoOutcome = AppBackupOutcome.PERMISSION_LOST),
                nowMs = 1_000_000L,
            ),
        )

        val last = 10_000_000L
        val daily = base.copy(lastAutoBackupAtMs = last, interval = AppBackupInterval.DAILY)
        assertFalse(AppBackupSchedulePolicy.isAutoBackupDue(daily, nowMs = last + AppBackupInterval.DAILY.millis - 1L))
        assertTrue(AppBackupSchedulePolicy.isAutoBackupDue(daily, nowMs = last + AppBackupInterval.DAILY.millis))
        assertFalse(AppBackupSchedulePolicy.isAutoBackupDue(daily, nowMs = last - 10_000L))

        val weekly = base.copy(lastAutoBackupAtMs = last, interval = AppBackupInterval.WEEKLY)
        assertFalse(AppBackupSchedulePolicy.isAutoBackupDue(weekly, nowMs = last + AppBackupInterval.EVERY_3_DAYS.millis))
        assertTrue(AppBackupSchedulePolicy.isAutoBackupDue(weekly, nowMs = last + AppBackupInterval.WEEKLY.millis))
    }

    @Test
    fun pruneOnlyRemovesOldAutoBackupsAndPreservesManualAndOtherFiles() {
        val entries = listOf(
            AutoBackupFileEntry("d1", "openhoyi-auto-backup-20261201-090000.zip", 1L),
            AutoBackupFileEntry("d2", "openhoyi-auto-backup-20261202-090000.zip", 2L),
            AutoBackupFileEntry("d3", "openhoyi-auto-backup-20261203-090000.zip", 3L),
            AutoBackupFileEntry("d4", "openhoyi-auto-backup-20261204-090000.zip", 4L),
            AutoBackupFileEntry("d5", "openhoyi-auto-backup-20261205-090000.zip", 5L),
            AutoBackupFileEntry("d6", "openhoyi-auto-backup-20261206-090000.zip", 6L),
            AutoBackupFileEntry("d7", "openhoyi-auto-backup-20261207-090000.zip", 7L),
            AutoBackupFileEntry("m1", "openhoyi-backup-20261201-080000.zip", 1L),
            AutoBackupFileEntry("other", "notes.txt", 1L),
        )
        val toPrune = AppBackupSchedulePolicy.filesToPrune(entries, keepCount = 5)
        assertEquals(listOf("d2", "d1"), toPrune.map { it.documentId })
    }
}
