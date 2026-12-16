package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiagnosticLogShareTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun fileNameAndOwnershipValidationRejectTraversalAndForeignNames() {
        val generated = DiagnosticLogShare.fileName(1734336000000L)
        assertEquals("openhoyi-diagnostics-1734336000000.zip", generated)
        assertTrue(DiagnosticLogShare.isOwnedZipName(generated))
        assertTrue(DiagnosticLogShare.isOwnedTempName("$generated.tmp"))
        assertFalse(DiagnosticLogShare.isOwnedZipName("../openhoyi-diagnostics-1.zip"))
        assertFalse(DiagnosticLogShare.isOwnedZipName("backup.zip"))
        assertFalse(DiagnosticLogShare.isOwnedTempName("backup.zip.tmp"))
        assertEquals("openhoyi-diagnostics-0.zip", DiagnosticLogShare.fileName(-42L))
    }

    @Test
    fun finalizeTargetMovesTempFilePrunesOlderOwnedZipsAndPreservesForeignFiles() {
        val dir = tempFolder.newFolder("diagnostic_share")
        val foreign = File(dir, "keep-me.txt").apply { writeText("foreign") }
        val staleTmp = File(dir, "openhoyi-diagnostics-100.zip.tmp").apply { writeBytes(byteArrayOf(1)) }
        val old1 = File(dir, "openhoyi-diagnostics-1000.zip").apply {
            writeBytes(byteArrayOf(1)); setLastModified(1000L)
        }
        val old2 = File(dir, "openhoyi-diagnostics-2000.zip").apply {
            writeBytes(byteArrayOf(2)); setLastModified(2000L)
        }
        val old3 = File(dir, "openhoyi-diagnostics-3000.zip").apply {
            writeBytes(byteArrayOf(3)); setLastModified(3000L)
        }

        val tmp = File(dir, "openhoyi-diagnostics-4000.zip.tmp").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val target = File(dir, "openhoyi-diagnostics-4000.zip")

        val finalized = DiagnosticLogShare.finalizeTarget(tmp, target, maxCachedFiles = 3)

        assertEquals(target, finalized)
        assertTrue(target.isFile)
        assertEquals(3L, target.length())
        assertFalse(tmp.exists())
        assertFalse(staleTmp.exists())
        assertFalse(old1.exists())
        assertTrue(old2.exists())
        assertTrue(old3.exists())
        assertTrue(foreign.exists())
    }

    @Test(expected = IllegalStateException::class)
    fun finalizeTargetRejectsEmptyTempArchive() {
        val dir = tempFolder.newFolder("diagnostic_share_empty")
        val tmp = File(dir, "openhoyi-diagnostics-5000.zip.tmp").apply { createNewFile() }
        val target = File(dir, "openhoyi-diagnostics-5000.zip")
        DiagnosticLogShare.finalizeTarget(tmp, target)
    }

    @Test
    fun clearDirectoryRemovesOnlyOwnedDiagnosticFiles() {
        val dir = tempFolder.newFolder("diagnostic_share_clear")
        val foreign = File(dir, "notes.zip").apply { writeText("keep") }
        val ownedZip = File(dir, "openhoyi-diagnostics-12345.zip").apply { writeBytes(byteArrayOf(1, 2)) }
        val ownedTmp = File(dir, "openhoyi-diagnostics-12346.zip.tmp").apply { writeBytes(byteArrayOf(3)) }

        DiagnosticLogShare.clearDirectory(dir)

        assertFalse(ownedZip.exists())
        assertFalse(ownedTmp.exists())
        assertTrue(foreign.exists())
    }
}
