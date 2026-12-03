package io.openhoyi.mobile

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseDownloadProgressTest {
    private val oneMb = 1024L * 1024L
    private val oneSec = 1_000_000_000L

    @Test fun megabytesAndSpeedFormattingCoverSlowAndFastTransfers() {
        assertEquals("0.0", formatReleaseDownloadMegabytes(0))
        assertEquals("0.0", formatReleaseDownloadMegabytes(-512))
        assertEquals("1.0", formatReleaseDownloadMegabytes(oneMb))
        assertEquals("22.0", formatReleaseDownloadMegabytes(23_103_502))

        assertNull(formatReleaseDownloadSpeed(0.0))
        assertNull(formatReleaseDownloadSpeed(-100.0))
        assertNull(formatReleaseDownloadSpeed(Double.NaN))
        assertNull(formatReleaseDownloadSpeed(Double.POSITIVE_INFINITY))
        assertEquals("< 1 KB/s", formatReleaseDownloadSpeed(512.0))
        assertEquals("512 KB/s", formatReleaseDownloadSpeed(512.0 * 1024.0))
        assertEquals("1023 KB/s", formatReleaseDownloadSpeed(1023.4 * 1024.0))
        assertEquals("1.0 MB/s", formatReleaseDownloadSpeed(1023.5 * 1024.0))
        assertEquals("2.4 MB/s", formatReleaseDownloadSpeed(2.4 * oneMb))
    }

    @Test fun etaClassificationFormatsSecondsMinutesAndHoursCleanly() {
        assertNull(classifyReleaseDownloadEta(null))
        assertNull(classifyReleaseDownloadEta(0))
        assertNull(classifyReleaseDownloadEta(-5))
        assertEquals(ReleaseDownloadEta.Seconds(1), classifyReleaseDownloadEta(1))
        assertEquals(ReleaseDownloadEta.Seconds(59), classifyReleaseDownloadEta(59))
        assertEquals(ReleaseDownloadEta.Minutes(1), classifyReleaseDownloadEta(60))
        assertEquals(ReleaseDownloadEta.MinutesSeconds(1, 25), classifyReleaseDownloadEta(85))
        assertEquals(ReleaseDownloadEta.MinutesSeconds(59, 59), classifyReleaseDownloadEta(3599))
        assertEquals(ReleaseDownloadEta.Hours(1), classifyReleaseDownloadEta(3600))
        assertEquals(ReleaseDownloadEta.Hours(1), classifyReleaseDownloadEta(3610))
        assertEquals(ReleaseDownloadEta.HoursMinutes(1, 1), classifyReleaseDownloadEta(3645))
        assertEquals(ReleaseDownloadEta.Hours(2), classifyReleaseDownloadEta(7190))
    }

    @Test fun speedTrackerWarmsUpAdaptsWindowAndResetsOnRetry() {
        val tracker = ReleaseDownloadSpeedTracker()
        val total = 20L * oneMb

        // Initial sample and <0.5s sample do not emit noisy estimates.
        assertEquals(ReleaseDownloadMetrics(), tracker.record(0, total, 0))
        assertEquals(ReleaseDownloadMetrics(), tracker.record(512 * 1024L, total, 250_000_000L))

        // At 1.0s with 2 MB downloaded -> 2.0 MB/s, 18 MB left -> 9s ETA.
        val steady = tracker.record(2L * oneMb, total, oneSec)
        assertEquals(2.0 * oneMb, steady.bytesPerSecond!!, 1.0)
        assertEquals(9L, steady.remainingSeconds)

        // Speed drops to 1 MB/s over the next 4 seconds; sliding window reflects the newer rate.
        for (sec in 2L..5L) {
            tracker.record((2L + (sec - 1L)) * oneMb, total, sec * oneSec)
        }
        val slowed = tracker.record(7L * oneMb, total, 6L * oneSec)
        assertEquals(1.0 * oneMb, slowed.bytesPerSecond!!, 1.0)
        assertEquals(13L, slowed.remainingSeconds)

        // Retry or mirror fallback restarts received at 0 -> clears prior speed/ETA until warm-up completes.
        assertEquals(ReleaseDownloadMetrics(), tracker.record(0, total, 7L * oneSec))
        assertEquals(ReleaseDownloadMetrics(), tracker.record(oneMb, total, 7L * oneSec + 250_000_000L))
        val resumed = tracker.record(4L * oneMb, total, 8L * oneSec)
        assertEquals(4.0 * oneMb, resumed.bytesPerSecond!!, 1.0)
        assertEquals(4L, resumed.remainingSeconds)

        // Completion omits ETA.
        val done = tracker.record(total, total, 12L * oneSec)
        assertEquals(4.0 * oneMb, done.bytesPerSecond!!, 1.0)
        assertNull(done.remainingSeconds)
    }

    @Test fun controllerPublishesSpeedAndEtaDuringDownloadAndClearsAfterward() {
        val target = ReleaseUpdate(94, "0.2.0-dev.94", "a".repeat(64), "b".repeat(64), "https://fixture", "", apkSize = 10L * oneMb)
        var now = 0L
        lateinit var progress: (Long, Boolean) -> Unit
        lateinit var finish: (Result<File>) -> Unit
        val files = kotlin.io.path.createTempDirectory().toFile()
        val controller = ReleaseDownloadController(
            save = { true },
            download = { _, onProgress, onDone ->
                progress = onProgress
                finish = onDone
                {}
            },
            verify = { _, _ -> {} },
            newFile = { File(files, "update.apk") },
            clockNanos = { now },
        )
        try {
            assertTrue(controller.start(target))
            assertNull(controller.state.bytesPerSecond)
            assertNull(controller.state.remainingSeconds)

            progress(0, false)
            now = oneSec
            progress(2L * oneMb, false)
            assertEquals(2.0 * oneMb, controller.state.bytesPerSecond!!, 1.0)
            assertEquals(4L, controller.state.remainingSeconds)

            // Retry callback resets metrics.
            now = 2L * oneSec
            progress(0, false)
            assertNull(controller.state.bytesPerSecond)
            assertNull(controller.state.remainingSeconds)

            now = 3L * oneSec
            progress(5L * oneMb, false)
            assertEquals(5.0 * oneMb, controller.state.bytesPerSecond!!, 1.0)
            assertEquals(1L, controller.state.remainingSeconds)

            // Entering verifying clears speed and ETA.
            now = 4L * oneSec
            progress(10L * oneMb, true)
            assertEquals(ReleaseDownloadController.Phase.VERIFYING, controller.state.phase)
            assertNull(controller.state.bytesPerSecond)
            assertNull(controller.state.remainingSeconds)

            finish(Result.failure(IOException("failed")))
            assertEquals(ReleaseDownloadController.Phase.FAILED, controller.state.phase)
            assertNull(controller.state.bytesPerSecond)
            assertNull(controller.state.remainingSeconds)
        } finally {
            files.deleteRecursively()
        }
    }
}
