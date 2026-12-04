package io.openhoyi.mobile

import android.content.Context
import java.util.Locale
import kotlin.math.ceil

internal data class ReleaseDownloadMetrics(
    val bytesPerSecond: Double? = null,
    val remainingSeconds: Long? = null,
)

internal sealed class ReleaseDownloadEta {
    data class Seconds(val seconds: Long) : ReleaseDownloadEta()
    data class Minutes(val minutes: Long) : ReleaseDownloadEta()
    data class MinutesSeconds(val minutes: Long, val seconds: Long) : ReleaseDownloadEta()
    data class Hours(val hours: Long) : ReleaseDownloadEta()
    data class HoursMinutes(val hours: Long, val minutes: Long) : ReleaseDownloadEta()
}

/** Sliding-window throughput and ETA estimator. Resets automatically on retry or source fallback. */
internal class ReleaseDownloadSpeedTracker(
    private val windowNanos: Long = WINDOW_NANOS,
    private val minSpanNanos: Long = MIN_SPAN_NANOS,
) {
    private data class Sample(val timeNanos: Long, val bytes: Long)

    private val samples = ArrayDeque<Sample>()

    fun reset() {
        samples.clear()
    }

    fun record(received: Long, total: Long, nowNanos: Long): ReleaseDownloadMetrics {
        val safeReceived = received.coerceAtLeast(0L)
        val last = samples.lastOrNull()
        if (last == null || safeReceived < last.bytes || nowNanos < last.timeNanos) {
            samples.clear()
            samples.addLast(Sample(nowNanos, safeReceived))
            return ReleaseDownloadMetrics()
        }
        if (safeReceived > last.bytes || nowNanos > last.timeNanos) {
            samples.addLast(Sample(nowNanos, safeReceived))
        }
        while (samples.size >= 2 && nowNanos - samples[1].timeNanos >= windowNanos) {
            samples.removeFirst()
        }
        val oldest = samples.first()
        val spanNanos = nowNanos - oldest.timeNanos
        val deltaBytes = safeReceived - oldest.bytes
        if (spanNanos < minSpanNanos || deltaBytes <= 0L) {
            return ReleaseDownloadMetrics()
        }
        val bytesPerSecond = deltaBytes.toDouble() * NANOS_PER_SECOND / spanNanos.toDouble()
        val remainingBytes = (total - safeReceived).coerceAtLeast(0L)
        val remainingSeconds = if (total <= 0L || remainingBytes == 0L || bytesPerSecond < 1.0) {
            null
        } else {
            val eta = ceil(remainingBytes.toDouble() / bytesPerSecond).toLong().coerceAtLeast(1L)
            if (eta > MAX_ETA_SECONDS) null else eta
        }
        return ReleaseDownloadMetrics(bytesPerSecond = bytesPerSecond, remainingSeconds = remainingSeconds)
    }

    companion object {
        const val WINDOW_NANOS = 4_000_000_000L
        const val MIN_SPAN_NANOS = 500_000_000L
        private const val NANOS_PER_SECOND = 1_000_000_000.0
        const val MAX_ETA_SECONDS = 24L * 3600L
    }
}

private const val BYTES_PER_KB = 1024.0
private const val BYTES_PER_MB = 1024.0 * 1024.0
private const val KB_TO_MB_THRESHOLD = 1023.5 * BYTES_PER_KB

internal fun formatReleaseDownloadMegabytes(bytes: Long): String =
    String.format(Locale.ROOT, "%.1f", bytes.coerceAtLeast(0L) / BYTES_PER_MB)

internal fun formatReleaseDownloadSpeed(bytesPerSecond: Double): String? {
    if (!bytesPerSecond.isFinite() || bytesPerSecond <= 0.0) return null
    return when {
        bytesPerSecond >= KB_TO_MB_THRESHOLD -> String.format(Locale.ROOT, "%.1f MB/s", bytesPerSecond / BYTES_PER_MB)
        bytesPerSecond >= BYTES_PER_KB -> String.format(Locale.ROOT, "%.0f KB/s", bytesPerSecond / BYTES_PER_KB)
        else -> "< 1 KB/s"
    }
}

internal fun classifyReleaseDownloadEta(remainingSeconds: Long?): ReleaseDownloadEta? {
    if (remainingSeconds == null || remainingSeconds <= 0L) return null
    if (remainingSeconds < 60L) return ReleaseDownloadEta.Seconds(remainingSeconds)
    if (remainingSeconds < 3600L) {
        val minutes = remainingSeconds / 60L
        val seconds = remainingSeconds % 60L
        return if (seconds == 0L) ReleaseDownloadEta.Minutes(minutes)
        else ReleaseDownloadEta.MinutesSeconds(minutes, seconds)
    }
    val roundedMinutes = (remainingSeconds + 30L) / 60L
    val hours = roundedMinutes / 60L
    val minutes = roundedMinutes % 60L
    return if (minutes == 0L) ReleaseDownloadEta.Hours(hours)
    else ReleaseDownloadEta.HoursMinutes(hours, minutes)
}

internal fun formatReleaseDownloadEta(context: Context, eta: ReleaseDownloadEta): String = when (eta) {
    is ReleaseDownloadEta.Seconds -> context.getString(R.string.update_eta_seconds, eta.seconds)
    is ReleaseDownloadEta.Minutes -> context.getString(R.string.update_eta_minutes, eta.minutes)
    is ReleaseDownloadEta.MinutesSeconds -> context.getString(R.string.update_eta_minutes_seconds, eta.minutes, eta.seconds)
    is ReleaseDownloadEta.Hours -> context.getString(R.string.update_eta_hours, eta.hours)
    is ReleaseDownloadEta.HoursMinutes -> context.getString(R.string.update_eta_hours_minutes, eta.hours, eta.minutes)
}

internal fun formatReleaseDownloadProgressText(
    context: Context,
    state: ReleaseDownloadController.State,
): String {
    val total = state.target?.apkSize?.coerceAtLeast(0L) ?: 0L
    val received = if (total > 0L) state.received.coerceIn(0L, total) else state.received.coerceAtLeast(0L)
    val receivedMb = formatReleaseDownloadMegabytes(received)
    val totalMb = formatReleaseDownloadMegabytes(total)
    val speed = state.bytesPerSecond?.let(::formatReleaseDownloadSpeed)
    val eta = classifyReleaseDownloadEta(state.remainingSeconds)?.let { formatReleaseDownloadEta(context, it) }
    return when {
        speed != null && eta != null ->
            context.getString(R.string.update_download_progress_speed_eta, receivedMb, totalMb, speed, eta)
        speed != null ->
            context.getString(R.string.update_download_progress_speed, receivedMb, totalMb, speed)
        else ->
            context.getString(R.string.update_download_progress, receivedMb, totalMb)
    }
}
