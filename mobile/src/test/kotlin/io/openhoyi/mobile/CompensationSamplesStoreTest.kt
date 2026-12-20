package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class CompensationSamplesStoreTest {
    private val rawFrameBytes = ByteFrame(byteArrayOf())

    private fun points(comp: Int?) = listOf(
        ShotPoint(0, 90, 20, 0, 9600, 12000, brewing = true, statusBits = 65, brewCompensationTenthsC = comp),
        ShotPoint(
            500, 90, 20, 10, 9610, 12050, brewing = true, statusBits = 65,
            beverageHundredthsGram = 50, beverageSource = BeverageWeightSource.CONFIRMED, beverageSegmentId = 0,
            brewCompensationTenthsC = comp,
        ),
        ShotPoint(1000, 88, 18, 20, 9590, 12100, brewing = true, statusBits = 65, brewCompensationTenthsC = comp),
    )

    private fun withoutComp(source: List<ShotPoint>) = source.map { it.copy(brewCompensationTenthsC = null) }

    private fun inDirectory(block: (File, ShotSamplesStore) -> Unit) {
        val dir = Files.createTempDirectory("comp-samples-test").toFile()
        try {
            block(dir, ShotSamplesStore(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sidecar(dir: File, id: String = "cup") = dir.resolve("compensation-samples-$id.tsv")

    @Test
    fun roundTripsPositiveZeroAndNegativeCompensationWhileKeepingRawTsvByteIdentical() = inDirectory { dir, store ->
        for ((id, comp) in listOf("plus1" to 10, "plus5" to 50, "zero" to 0, "minus1" to -10)) {
            val saved = points(comp)
            store.save(id, saved)
            store.save("legacy-$id", withoutComp(saved))

            assertArrayEquals(
                dir.resolve("samples-legacy-$id.tsv").readBytes(),
                dir.resolve("samples-$id.tsv").readBytes(),
            )
            assertFalse(sidecar(dir, "legacy-$id").exists())
            assertTrue(sidecar(dir, id).exists())

            val loaded = store.load(id)
            assertEquals(saved, loaded)
            // Raw 0x80 reading stays untouched in temperatureHundredthsC; displayTemperatureHundredthsC subtracts comp.
            assertEquals(9600, loaded[0].temperatureHundredthsC)
            assertEquals(comp, loaded[0].brewCompensationTenthsC)
            assertEquals(9600 - comp * 10, loaded[0].displayTemperatureHundredthsC)
            // Beverage sidecar coexists cleanly.
            assertEquals(50, loaded[1].beverageHundredthsGram)

            val expectedSha = MessageDigest.getInstance("SHA-256")
                .digest(dir.resolve("samples-$id.tsv").readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(
                listOf(
                    "# openhoyi-shot-temp-compensation-v1",
                    "# source=app-shot-settings-v1",
                    "# raw-sha256=$expectedSha",
                    "brewCompensationTenthsC=$comp",
                ),
                sidecar(dir, id).readLines(),
            )
        }
    }

    @Test
    fun nullCompensationWritesNoSidecarAndLegacyLoadRemainsNullWithoutGuessingZero() = inDirectory { dir, store ->
        val legacy = points(null)
        store.save("legacy", legacy)
        assertFalse(sidecar(dir, "legacy").exists())
        val loaded = store.load("legacy")
        assertTrue(loaded.all { it.brewCompensationTenthsC == null })
        assertEquals(9600, loaded[0].displayTemperatureHundredthsC)
    }

    @Test
    fun missingCorruptUnknownOrMismatchedSidecarDropsOnlyCompensation() = inDirectory { dir, store ->
        val saved = points(10)
        store.save("cup", saved)
        val valid = sidecar(dir).readText()
        val brokenInputs = listOf(
            "garbage\n",
            valid.replace("raw-sha256=", "wrong-sha256="),
            valid.replace("app-shot-settings-v1", "future-source"),
            valid.replace("brewCompensationTenthsC=10", "brewCompensationTenthsC=not-int"),
            valid.replace("brewCompensationTenthsC=10", "brewCompensationTenthsC=501"),
            valid.replace("brewCompensationTenthsC=10", "brewCompensationTenthsC=-501"),
            valid.replace("brewCompensationTenthsC=10", "otherKey=10"),
            valid + "extra=1\n",
            "x".repeat(512 * 1024 + 1),
        )
        brokenInputs.forEach { content ->
            sidecar(dir).writeText(content)
            assertEquals(withoutComp(saved), store.load("cup"))
        }

        // Changing raw TSV invalidates raw-sha256 and drops stale compensation.
        sidecar(dir).writeText(valid)
        val raw = dir.resolve("samples-cup.tsv")
        raw.writeText(raw.readText().replace("9610", "9620"))
        val loaded = store.load("cup")
        assertEquals(9620, loaded[1].temperatureHundredthsC)
        assertTrue(loaded.all { it.brewCompensationTenthsC == null })
    }

    @Test
    fun sameRawOverwriteRevokingCompensationCannotResurrectOldSidecar() = inDirectory { dir, store ->
        val saved = points(20)
        store.save("cup", saved)
        val rawBefore = dir.resolve("samples-cup.tsv").readBytes()
        store.save("cup", withoutComp(saved))
        assertArrayEquals(rawBefore, dir.resolve("samples-cup.tsv").readBytes())
        assertFalse(sidecar(dir).exists())
        assertEquals(withoutComp(saved), ShotSamplesStore(dir).load("cup"))
    }

    @Test
    fun rejectsMixedOrOutOfRangeCompensationAndPreservesForeignSidecar() = inDirectory { dir, store ->
        val mixed = listOf(
            ShotPoint(0, 90, 20, 0, 9600, null, brewCompensationTenthsC = 10),
            ShotPoint(500, 90, 20, 10, 9600, null, brewCompensationTenthsC = 20),
        )
        assertThrows(IllegalArgumentException::class.java) { store.save("mixed", mixed) }
        assertThrows(IllegalArgumentException::class.java) {
            store.save("too-high", listOf(ShotPoint(0, 90, 20, 0, 9600, null, brewCompensationTenthsC = 501)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.save("too-low", listOf(ShotPoint(0, 90, 20, 0, 9600, null, brewCompensationTenthsC = -501)))
        }

        val initial = points(10)
        store.save("cup", initial)
        sidecar(dir).writeText("# future-comp-format\nkeep\n")
        val next = initial.map { it.copy(pressureTenthsBar = 95) }
        store.save("cup", next)
        assertEquals("# future-comp-format\nkeep\n", sidecar(dir).readText())
        assertEquals(withoutComp(next), store.load("cup"))
    }

    @Test
    fun deleteAndPruneCleanOwnedCompensationSidecarsAndKeepUnknownFormats() = inDirectory { dir, _ ->
        val now = System.currentTimeMillis()
        val old = now - 31L * 24 * 60 * 60 * 1000
        val store = ShotSamplesStore(dir) { now }
        listOf("deleted", "expired", "recent", "retained", "orphan", "future").forEach {
            store.save(it, points(10))
        }
        store.delete("deleted")
        assertFalse(dir.resolve("samples-deleted.tsv").exists())
        assertFalse(sidecar(dir, "deleted").exists())

        listOf("expired", "retained").forEach { dir.resolve("samples-$it.tsv").setLastModified(old) }
        dir.resolve("samples-orphan.tsv").delete()
        sidecar(dir, "orphan").setLastModified(old)
        dir.resolve("samples-future.tsv").delete()
        sidecar(dir, "future").apply {
            writeText("# future-format\nkeep\n")
            setLastModified(old)
        }

        store.prune(setOf("retained"))
        assertFalse(dir.resolve("samples-expired.tsv").exists())
        assertFalse(sidecar(dir, "expired").exists())
        assertFalse(sidecar(dir, "orphan").exists())
        assertEquals(points(10), store.load("recent"))
        assertEquals(points(10), store.load("retained"))
        assertTrue(sidecar(dir, "future").exists())
    }

    @Test
    fun shotSeriesLocksCapturedCompensationAtBeginAndKeepsRawTelemetryIntact() {
        val series = ShotSeries()
        series.begin("shot-with-comp", atElapsedMs = 1_000L, curveId = "curve-1", brewCompensationTenthsC = 10)
        val frame = ExtractionTelemetry(
            slotOrPhase = 1,
            elapsedSeconds = 2,
            pressureTenthsBar = 90,
            totalWaterTenthsMl = 15,
            brewTemperatureHundredthsC = 9600,
            flowTenthsMlPerSecond = 20,
            statusBits = 65,
            manualStageRaw = 0,
            raw = rawFrameBytes,
        )
        series.machine(frame, atElapsedMs = 2_000L, weightHundredthsGram = null, weightAtElapsedMs = null)
        val pt = series.points.single()
        assertEquals(9600, pt.temperatureHundredthsC)
        assertEquals(10, pt.brewCompensationTenthsC)
        assertEquals(9500, pt.displayTemperatureHundredthsC)

        val unknownSeries = ShotSeries()
        unknownSeries.begin("shot-no-0x83", atElapsedMs = 1_000L, curveId = "manual", passive = true, slot = 6, brewCompensationTenthsC = null)
        unknownSeries.machine(frame, atElapsedMs = 2_000L, weightHundredthsGram = null, weightAtElapsedMs = null)
        val unknownPt = unknownSeries.points.single()
        assertNull(unknownPt.brewCompensationTenthsC)
        assertEquals(9600, unknownPt.temperatureHundredthsC)
        assertEquals(9600, unknownPt.displayTemperatureHundredthsC)
    }
}
