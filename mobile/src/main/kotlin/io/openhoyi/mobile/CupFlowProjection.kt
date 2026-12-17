package io.openhoyi.mobile

/** Display-only rolling weight derivative. Never replaces the controller's original scale samples. */
internal object CupFlowProjection {
    private const val RESET_DROP_HUNDREDTHS = 100
    private const val TARE_PREVIOUS_MIN_HUNDREDTHS = 80
    private const val TARE_ZERO_MAX_HUNDREDTHS = 50
    internal const val MIN_VALID_WEIGHT_HUNDREDTHS = -500

    private fun isWeightReset(previousWeight: Int, currentWeight: Int): Boolean =
        previousWeight - currentWeight >= RESET_DROP_HUNDREDTHS ||
            (previousWeight > TARE_PREVIOUS_MIN_HUNDREDTHS && currentWeight <= TARE_ZERO_MAX_HUNDREDTHS)

    fun values(points: List<ShotPoint>): List<Float?> {
        val window = ArrayDeque<ShotPoint>()
        var previous: ShotPoint? = null
        return points.map { point ->
            val weight = point.weightHundredthsGram
            val last = previous
            previous = point
            if (point.brewing == false || weight == null || weight < MIN_VALID_WEIGHT_HUNDREDTHS) {
                window.clear()
                return@map null
            }
            if (last == null || last.weightHundredthsGram == null || last.weightHundredthsGram < MIN_VALID_WEIGHT_HUNDREDTHS ||
                point.elapsedMs <= last.elapsedMs || point.elapsedMs - last.elapsedMs > 1500 ||
                isWeightReset(last.weightHundredthsGram, weight)) window.clear()
            // Retain only fresh history, then use the actual sample nearest one second ago.
            // Sparse (e.g. 800 ms) input must not retain a 1600 ms base and blank a valid flow.
            while (window.isNotEmpty() && point.elapsedMs - window.first().elapsedMs > 1500) window.removeFirst()
            val base = window.filter { point.elapsedMs - it.elapsedMs >= 250 }
                .minByOrNull { kotlin.math.abs(point.elapsedMs - it.elapsedMs - 1000) }
            if (base != null && isWeightReset(requireNotNull(base.weightHundredthsGram), weight)) {
                window.clear()
                window.addLast(point)
                return@map null
            }
            window.addLast(point)
            val duration = base?.let { point.elapsedMs - it.elapsedMs } ?: 0
            if (base == null || duration < 250 || duration > 1500) null
            else ((weight.toLong() - requireNotNull(base.weightHundredthsGram)) * 10.0 / duration)
                .toFloat().coerceAtLeast(0f)
        }
    }
}

internal object CurveUseEvidence {
    fun matches(frame: io.openhoyi.protocol.ExtractionTelemetry): Boolean = frame.valveOpen && !frame.brewWait
}
