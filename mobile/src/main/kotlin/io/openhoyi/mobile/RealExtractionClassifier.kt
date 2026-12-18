package io.openhoyi.mobile

import io.openhoyi.session.PassiveShotDetector
import io.openhoyi.session.StopReason

/**
 * Pure-Kotlin classifier that distinguishes real coffee extractions from non-extractions
 * (head flushes, blind-basket backflushes, ultra-short accidental starts, or interrupted/unknown outcomes).
 *
 * Has no Android or BLE dependency so every boundary can be unit-tested directly on JVM.
 */
internal object RealExtractionClassifier {
    const val APP_MIN_BREWING_SECONDS: Int = 8
    const val PASSIVE_MIN_BREWING_SECONDS: Int = PassiveShotDetector.MIN_MANUAL_CUP_SECONDS
    const val MIN_BEVERAGE_HUNDREDTHS_GRAM: Int = 500 // 5.0 g
    const val RIGHT_LEVER_TARGET_STOP_MIN_BEVERAGE_HUNDREDTHS_GRAM: Int = 800 // 8.0 g
    const val MIN_NO_SCALE_PASSIVE_PRESSURE_TENTHS_BAR: Int = 15 // 1.5 bar
    const val BACKFLUSH_PEAK_PRESSURE_TENTHS_BAR: Int = 50 // 5.0 bar
    const val BACKFLUSH_HIGH_PRESSURE_TENTHS_BAR: Int = 40 // 4.0 bar
    const val BACKFLUSH_MAX_NET_WATER_TENTHS_ML: Int = 200 // 20.0 mL
    const val BACKFLUSH_MIN_POST_PRESSURE_WATER_TENTHS_ML: Int = 120 // 12.0 mL

    enum class Source {
        APP_CURVE,
        RIGHT_LEVER_AUTO,
        LEFT_LEVER_MANUAL,
    }

    enum class Reason {
        NOT_ENDED,
        NO_BREWING_OBSERVATION,
        OUTSIDE_PASSIVE_WINDOW,
        SHORT_MANUAL_RINSE,
        TOO_SHORT,
        LOW_BEVERAGE_WEIGHT,
        LOW_PRESSURE_RINSE,
        SUSPECTED_BACKFLUSH,
        QUALIFIED,
    }

    data class Input(
        val status: ShotHistory.Status,
        val source: Source,
        val curveId: String,
        val observedRunning: Boolean = false,
        val observedMachineElapsedSeconds: Int? = null,
        val observedSampleCoverageMs: Long? = null,
        val machineTimingInterrupted: Boolean? = null,
        val stopReason: String? = null,
        val isSequenceOrLowFlow: Boolean = CurveSequenceDocument.isSequenceId(curveId),
        val withinPassiveWindow: Boolean = true,
        val points: List<ShotPoint> = emptyList(),
        val completionWeight: ExtractionScaleReadout.CompletionWeight? = null,
    )

    data class Result(
        val isRealExtraction: Boolean,
        val reason: Reason,
        val activeBrewingSeconds: Int,
        val peakPressureTenthsBar: Int?,
        val netBeverageHundredthsGram: Int?,
        val hasScaleEvidence: Boolean,
    )

    fun inferSource(curveId: String, slot: Int?, passiveClaimed: Boolean): Source = when {
        curveId == ShotHistory.MANUAL_CURVE_ID || slot == 6 -> Source.LEFT_LEVER_MANUAL
        curveId == ShotHistory.LEVER_AUTO_CURVE_ID || slot == ShotHistory.RIGHT_LEVER_SLOT -> Source.RIGHT_LEVER_AUTO
        passiveClaimed -> Source.RIGHT_LEVER_AUTO
        else -> Source.APP_CURVE
    }

    fun classify(input: Input): Result {
        val brewingPoints = extractBrewingPoints(input.points)
        val hasBrewingObservation = if (input.points.isNotEmpty()) {
            brewingPoints.isNotEmpty()
        } else {
            input.observedRunning ||
                (input.observedSampleCoverageMs ?: 0L) > 0L ||
                (input.observedMachineElapsedSeconds ?: 0) > 0
        }
        val pointBrewingSeconds = (brewingDurationMs(input.points) / 1000L).toInt()
        val coverageSeconds = ((input.observedSampleCoverageMs ?: 0L) / 1000L).toInt()
        val machineSeconds = input.observedMachineElapsedSeconds?.takeIf { input.machineTimingInterrupted != true } ?: 0
        val activeBrewingSeconds = maxOf(pointBrewingSeconds, machineSeconds, coverageSeconds)
        val peakPressureTenthsBar = brewingPoints.maxOfOrNull { it.pressureTenthsBar }
        val netBeverageHundredthsGram = resolveNetBeverageHundredthsGram(input.completionWeight, input.points)
        val hasScaleEvidence = netBeverageHundredthsGram != null

        fun reject(reason: Reason) = Result(
            isRealExtraction = false,
            reason = reason,
            activeBrewingSeconds = activeBrewingSeconds,
            peakPressureTenthsBar = peakPressureTenthsBar,
            netBeverageHundredthsGram = netBeverageHundredthsGram,
            hasScaleEvidence = hasScaleEvidence,
        )

        fun qualify() = Result(
            isRealExtraction = true,
            reason = Reason.QUALIFIED,
            activeBrewingSeconds = activeBrewingSeconds,
            peakPressureTenthsBar = peakPressureTenthsBar,
            netBeverageHundredthsGram = netBeverageHundredthsGram,
            hasScaleEvidence = hasScaleEvidence,
        )

        if (input.status != ShotHistory.Status.ENDED) {
            return reject(Reason.NOT_ENDED)
        }
        if (!hasBrewingObservation) {
            return reject(Reason.NO_BREWING_OBSERVATION)
        }

        return when (input.source) {
            Source.APP_CURVE -> classifyAppCurve(
                input = input,
                brewingPoints = brewingPoints,
                activeBrewingSeconds = activeBrewingSeconds,
                netBeverageHundredthsGram = netBeverageHundredthsGram,
                hasScaleEvidence = hasScaleEvidence,
                reject = ::reject,
                qualify = ::qualify,
            )

            Source.RIGHT_LEVER_AUTO -> classifyRightLeverAuto(
                input = input,
                brewingPoints = brewingPoints,
                activeBrewingSeconds = activeBrewingSeconds,
                peakPressureTenthsBar = peakPressureTenthsBar,
                netBeverageHundredthsGram = netBeverageHundredthsGram,
                hasScaleEvidence = hasScaleEvidence,
                reject = ::reject,
                qualify = ::qualify,
            )

            Source.LEFT_LEVER_MANUAL -> classifyLeftLeverManual(
                input = input,
                brewingPoints = brewingPoints,
                activeBrewingSeconds = activeBrewingSeconds,
                peakPressureTenthsBar = peakPressureTenthsBar,
                netBeverageHundredthsGram = netBeverageHundredthsGram,
                hasScaleEvidence = hasScaleEvidence,
                reject = ::reject,
                qualify = ::qualify,
            )
        }
    }

    private fun classifyAppCurve(
        input: Input,
        brewingPoints: List<ShotPoint>,
        activeBrewingSeconds: Int,
        netBeverageHundredthsGram: Int?,
        hasScaleEvidence: Boolean,
        reject: (Reason) -> Result,
        qualify: () -> Result,
    ): Result {
        if (hasScaleEvidence) {
            val beverage = netBeverageHundredthsGram ?: 0
            if (beverage < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.LOW_BEVERAGE_WEIGHT)
            }
            if (activeBrewingSeconds < APP_MIN_BREWING_SECONDS && beverage < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.TOO_SHORT)
            }
            return qualify()
        }
        if (activeBrewingSeconds < APP_MIN_BREWING_SECONDS) {
            return reject(Reason.TOO_SHORT)
        }
        if (!input.isSequenceOrLowFlow && isSuspectedBackflush(brewingPoints, strictManual = false)) {
            return reject(Reason.SUSPECTED_BACKFLUSH)
        }
        return qualify()
    }

    private fun classifyRightLeverAuto(
        input: Input,
        brewingPoints: List<ShotPoint>,
        activeBrewingSeconds: Int,
        peakPressureTenthsBar: Int?,
        netBeverageHundredthsGram: Int?,
        hasScaleEvidence: Boolean,
        reject: (Reason) -> Result,
        qualify: () -> Result,
    ): Result {
        if (!input.withinPassiveWindow) {
            return reject(Reason.OUTSIDE_PASSIVE_WINDOW)
        }
        val targetWeightStop = isTargetWeightStopReason(input.stopReason)
        if (hasScaleEvidence) {
            val beverage = netBeverageHundredthsGram ?: 0
            if (beverage < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.LOW_BEVERAGE_WEIGHT)
            }
            val durationQualified = activeBrewingSeconds >= PASSIVE_MIN_BREWING_SECONDS ||
                (targetWeightStop && beverage >= RIGHT_LEVER_TARGET_STOP_MIN_BEVERAGE_HUNDREDTHS_GRAM)
            if (!durationQualified) {
                return reject(Reason.TOO_SHORT)
            }
            return qualify()
        }
        if (activeBrewingSeconds < PASSIVE_MIN_BREWING_SECONDS) {
            return reject(Reason.TOO_SHORT)
        }
        if (peakPressureTenthsBar != null && peakPressureTenthsBar < MIN_NO_SCALE_PASSIVE_PRESSURE_TENTHS_BAR) {
            return reject(Reason.LOW_PRESSURE_RINSE)
        }
        if (isSuspectedBackflush(brewingPoints, strictManual = false)) {
            return reject(Reason.SUSPECTED_BACKFLUSH)
        }
        return qualify()
    }

    private fun classifyLeftLeverManual(
        input: Input,
        brewingPoints: List<ShotPoint>,
        activeBrewingSeconds: Int,
        peakPressureTenthsBar: Int?,
        netBeverageHundredthsGram: Int?,
        hasScaleEvidence: Boolean,
        reject: (Reason) -> Result,
        qualify: () -> Result,
    ): Result {
        if (!input.withinPassiveWindow) {
            return reject(Reason.OUTSIDE_PASSIVE_WINDOW)
        }
        if (isShortManualRinse(
                curveId = input.curveId,
                ended = true,
                seconds = input.observedMachineElapsedSeconds,
                interrupted = input.machineTimingInterrupted,
            )
        ) {
            return reject(Reason.SHORT_MANUAL_RINSE)
        }
        if (activeBrewingSeconds < PASSIVE_MIN_BREWING_SECONDS) {
            return reject(Reason.TOO_SHORT)
        }
        if (hasScaleEvidence) {
            val beverage = netBeverageHundredthsGram ?: 0
            if (beverage < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.LOW_BEVERAGE_WEIGHT)
            }
            return qualify()
        }
        if (peakPressureTenthsBar != null && peakPressureTenthsBar < MIN_NO_SCALE_PASSIVE_PRESSURE_TENTHS_BAR) {
            return reject(Reason.LOW_PRESSURE_RINSE)
        }
        if (isSuspectedBackflush(brewingPoints, strictManual = true)) {
            return reject(Reason.SUSPECTED_BACKFLUSH)
        }
        return qualify()
    }

    private fun isTargetWeightStopReason(reason: String?): Boolean {
        if (reason.isNullOrBlank()) return false
        return reason == StopReason.TARGET_WEIGHT.name || reason == "目标液重停机"
    }

    private fun extractBrewingPoints(points: List<ShotPoint>): List<ShotPoint> {
        if (points.isEmpty()) return emptyList()
        val hasExplicitFlag = points.any { it.brewing != null }
        return if (hasExplicitFlag) {
            points.filter { it.brewing == true }
        } else {
            points.filter { it.pressureTenthsBar > 0 || it.machineFlowTenthsMlPerSecond > 0 || it.waterTenthsMl > 0 }
        }
    }

    private fun brewingDurationMs(points: List<ShotPoint>): Long {
        if (points.size < 2) return 0L
        val hasExplicitFlag = points.any { it.brewing != null }
        var totalMs = 0L
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val curr = points[i]
            val prevBrewing = if (hasExplicitFlag) prev.brewing == true else (prev.pressureTenthsBar > 0 || prev.machineFlowTenthsMlPerSecond > 0 || prev.waterTenthsMl > 0)
            val currBrewing = if (hasExplicitFlag) curr.brewing == true else (curr.pressureTenthsBar > 0 || curr.machineFlowTenthsMlPerSecond > 0 || curr.waterTenthsMl > 0)
            if (prevBrewing && currBrewing && curr.elapsedMs > prev.elapsedMs) {
                totalMs += (curr.elapsedMs - prev.elapsedMs)
            }
        }
        return totalMs
    }

    private fun resolveNetBeverageHundredthsGram(
        completionWeight: ExtractionScaleReadout.CompletionWeight?,
        points: List<ShotPoint>,
    ): Int? {
        if (completionWeight != null && completionWeight.source == ExtractionScaleReadout.Source.BEVERAGE) {
            return completionWeight.hundredthsGram.coerceAtLeast(0)
        }
        val pointBeverage = points
            .asSequence()
            .filter { it.beverageSource != null && it.beverageHundredthsGram != null }
            .mapNotNull { it.beverageHundredthsGram }
            .maxOrNull()
        return pointBeverage?.coerceAtLeast(0)
    }

    private fun isSuspectedBackflush(brewingPoints: List<ShotPoint>, strictManual: Boolean): Boolean {
        if (brewingPoints.size < 2) return false
        val peakPressure = brewingPoints.maxOf { it.pressureTenthsBar }
        if (peakPressure < BACKFLUSH_PEAK_PRESSURE_TENTHS_BAR) return false

        val netWaterTenthsMl = (brewingPoints.last().waterTenthsMl - brewingPoints.first().waterTenthsMl).coerceAtLeast(0)
        val tailPoints = brewingPoints.subList(brewingPoints.size / 2, brewingPoints.size)
        val tailNonZeroFlowRatio = tailPoints.count { it.machineFlowTenthsMlPerSecond > 0 }.toDouble() / tailPoints.size

        val firstHighPressureIdx = brewingPoints.indexOfFirst { it.pressureTenthsBar >= BACKFLUSH_HIGH_PRESSURE_TENTHS_BAR }
        val postHighPressurePoints = if (firstHighPressureIdx >= 0) {
            brewingPoints.subList(firstHighPressureIdx, brewingPoints.size)
        } else {
            tailPoints
        }
        val postHighPressureWaterTenthsMl = if (firstHighPressureIdx >= 0) {
            (brewingPoints.last().waterTenthsMl - brewingPoints[firstHighPressureIdx].waterTenthsMl).coerceAtLeast(0)
        } else {
            netWaterTenthsMl
        }
        val postHighPressureNonZeroFlowRatio =
            postHighPressurePoints.count { it.machineFlowTenthsMlPerSecond > 0 }.toDouble() / postHighPressurePoints.size

        return if (strictManual) {
            (netWaterTenthsMl < BACKFLUSH_MAX_NET_WATER_TENTHS_ML && tailNonZeroFlowRatio <= 0.15) ||
                (postHighPressureWaterTenthsMl < BACKFLUSH_MIN_POST_PRESSURE_WATER_TENTHS_ML && tailNonZeroFlowRatio < 0.25)
        } else {
            netWaterTenthsMl < BACKFLUSH_MAX_NET_WATER_TENTHS_ML &&
                (tailNonZeroFlowRatio <= 0.10 ||
                    (postHighPressureWaterTenthsMl < BACKFLUSH_MIN_POST_PRESSURE_WATER_TENTHS_ML &&
                        postHighPressureNonZeroFlowRatio <= 0.10))
        }
    }
}
