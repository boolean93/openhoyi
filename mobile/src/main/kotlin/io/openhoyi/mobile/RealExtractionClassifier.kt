package io.openhoyi.mobile

import io.openhoyi.session.StopReason

/**
 * Pure-Kotlin classifier that distinguishes real coffee extractions from non-extractions
 * (head flushes, blind-basket backflushes, ultra-short accidental starts, or interrupted/unknown outcomes).
 *
 * Has no Android or BLE dependency so every boundary can be unit-tested directly on JVM.
 */
internal object RealExtractionClassifier {
    const val APP_MIN_BREWING_SECONDS: Int = 8
    const val PASSIVE_MIN_BREWING_SECONDS: Int = 15
    const val PASSIVE_LOW_PRESSURE_PROFILE_MIN_SECONDS: Int = 20
    const val PASSIVE_MANUAL_POUR_OVER_MIN_SECONDS: Int = 25
    const val MIN_BEVERAGE_HUNDREDTHS_GRAM: Int = 500 // 5.0 g
    const val RIGHT_LEVER_TARGET_STOP_MIN_BEVERAGE_HUNDREDTHS_GRAM: Int = 800 // 8.0 g
    const val LOW_PRESSURE_POUR_MIN_BEVERAGE_HUNDREDTHS_GRAM: Int = 1500 // 15.0 g
    const val LOW_PRESSURE_PROFILE_MIN_WATER_TENTHS_ML: Int = 400 // 40.0 mL
    const val PASSIVE_PEAK_PRESSURE_TENTHS_BAR: Int = 25 // 2.5 bar
    const val PASSIVE_SUSTAINED_PRESSURE_TENTHS_BAR: Int = 20 // 2.0 bar
    const val PASSIVE_SUSTAINED_PRESSURE_MIN_MS: Long = 3_000L
    const val RIGHT_LEVER_FAST_SUSTAINED_PRESSURE_MIN_MS: Long = 2_000L
    const val PASSIVE_SUSTAINED_PRESSURE_MIN_RATIO: Double = 0.25
    const val PASSIVE_SUSTAINED_PRESSURE_MIN_SAMPLES: Int = 3
    const val HIGH_FLOW_RINSE_MAX_PEAK_PRESSURE_TENTHS_BAR: Int = 30 // 3.0 bar
    const val HIGH_FLOW_RINSE_AVG_FLOW_TENTHS_ML_PER_SEC: Double = 45.0 // 4.5 mL/s
    const val HIGH_FLOW_RINSE_WATER_TENTHS_ML: Int = 450 // 45.0 mL
    const val HIGH_FLOW_RINSE_MEDIAN_PRESSURE_TENTHS_BAR: Int = 15 // 1.5 bar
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
        val isLowPressureProfile: Boolean = isSequenceOrLowFlow,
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

    private data class ScaleEvidence(
        val netHundredthsGram: Int?,
        val confirmedHundredthsGram: Int?,
    ) {
        val hasAny: Boolean get() = netHundredthsGram != null
        val hasConfirmed: Boolean get() = confirmedHundredthsGram != null
    }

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
        val scale = resolveScaleEvidence(
            source = input.source,
            completionWeight = input.completionWeight,
            points = input.points,
        )
        val netBeverageHundredthsGram = scale.netHundredthsGram
        val hasScaleEvidence = scale.hasAny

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
                scale = scale,
                reject = ::reject,
                qualify = ::qualify,
            )

            Source.RIGHT_LEVER_AUTO -> classifyRightLeverAuto(
                input = input,
                brewingPoints = brewingPoints,
                activeBrewingSeconds = activeBrewingSeconds,
                peakPressureTenthsBar = peakPressureTenthsBar,
                scale = scale,
                reject = ::reject,
                qualify = ::qualify,
            )

            Source.LEFT_LEVER_MANUAL -> classifyLeftLeverManual(
                input = input,
                brewingPoints = brewingPoints,
                activeBrewingSeconds = activeBrewingSeconds,
                peakPressureTenthsBar = peakPressureTenthsBar,
                scale = scale,
                reject = ::reject,
                qualify = ::qualify,
            )
        }
    }

    private fun classifyAppCurve(
        input: Input,
        brewingPoints: List<ShotPoint>,
        activeBrewingSeconds: Int,
        scale: ScaleEvidence,
        reject: (Reason) -> Result,
        qualify: () -> Result,
    ): Result {
        if (scale.hasAny) {
            val beverage = scale.netHundredthsGram ?: 0
            if (beverage < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.LOW_BEVERAGE_WEIGHT)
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
        scale: ScaleEvidence,
        reject: (Reason) -> Result,
        qualify: () -> Result,
    ): Result {
        if (!input.withinPassiveWindow) {
            return reject(Reason.OUTSIDE_PASSIVE_WINDOW)
        }
        val targetWeightStop = isTargetWeightStopReason(input.stopReason)
        val isLowPressureRecipe = input.isLowPressureProfile || input.isSequenceOrLowFlow

        // Fast target-weight stop (< 15s) is only qualified with real sustained pressure (>= 2.5 bar peak
        // and >= 2.0 bar for >= 2s) or a whitelisted low-pressure recipe with >= 15g confirmed beverage.
        if (activeBrewingSeconds < PASSIVE_MIN_BREWING_SECONDS) {
            if (!targetWeightStop || !scale.hasAny) {
                return reject(Reason.TOO_SHORT)
            }
            val beverage = scale.netHundredthsGram ?: 0
            if (beverage < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.LOW_BEVERAGE_WEIGHT)
            }
            if (isLowPressureRecipe) {
                val confirmed = scale.confirmedHundredthsGram ?: 0
                return if (confirmed >= LOW_PRESSURE_POUR_MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                    qualify()
                } else {
                    reject(Reason.TOO_SHORT)
                }
            }
            if (beverage < RIGHT_LEVER_TARGET_STOP_MIN_BEVERAGE_HUNDREDTHS_GRAM) {
                return reject(Reason.TOO_SHORT)
            }
            if (brewingPoints.isEmpty()) {
                return reject(Reason.LOW_PRESSURE_RINSE)
            }
            if (!hasRealPassivePressure(
                    brewingPoints = brewingPoints,
                    peakPressureTenthsBar = peakPressureTenthsBar,
                    minSustainedMs = RIGHT_LEVER_FAST_SUSTAINED_PRESSURE_MIN_MS,
                )
            ) {
                return reject(Reason.LOW_PRESSURE_RINSE)
            }
            if (isSuspectedBackflush(brewingPoints, strictManual = false) && !hasConfirmedBeverageAtLeast(scale, MIN_BEVERAGE_HUNDREDTHS_GRAM)) {
                return reject(Reason.SUSPECTED_BACKFLUSH)
            }
            return qualify()
        }

        // >= 15s: scale reading < 5.0g always rejects (head flush or dry blind basket with scale present).
        if (scale.hasAny && (scale.netHundredthsGram ?: 0) < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
            return reject(Reason.LOW_BEVERAGE_WEIGHT)
        }

        // Missing sample points on passive lever: only qualify if we have explicit CONFIRMED scale beverage >= 5g.
        if (brewingPoints.isEmpty()) {
            return if (hasConfirmedBeverageAtLeast(scale, MIN_BEVERAGE_HUNDREDTHS_GRAM)) {
                qualify()
            } else {
                reject(Reason.LOW_PRESSURE_RINSE)
            }
        }

        // Whitelisted low-pressure / flow-control / pour-over recipe bound to right lever.
        if (isLowPressureRecipe) {
            if (activeBrewingSeconds < PASSIVE_LOW_PRESSURE_PROFILE_MIN_SECONDS) {
                return reject(Reason.TOO_SHORT)
            }
            val confirmed = scale.confirmedHundredthsGram ?: 0
            val netWaterTenthsMl = netWaterTenthsMl(brewingPoints)
            return if (confirmed >= LOW_PRESSURE_POUR_MIN_BEVERAGE_HUNDREDTHS_GRAM ||
                netWaterTenthsMl >= LOW_PRESSURE_PROFILE_MIN_WATER_TENTHS_ML
            ) {
                qualify()
            } else {
                reject(Reason.LOW_PRESSURE_RINSE)
            }
        }

        // Standard espresso right-lever auto: pressure + sustained pressure + flowmeter cross-check always apply
        // regardless of whether a scale is present (prevents hot-water cup warming / head rinse on scale).
        if (!hasRealPassivePressure(
                brewingPoints = brewingPoints,
                peakPressureTenthsBar = peakPressureTenthsBar,
                minSustainedMs = PASSIVE_SUSTAINED_PRESSURE_MIN_MS,
            )
        ) {
            return reject(Reason.LOW_PRESSURE_RINSE)
        }
        if (isSuspectedBackflush(brewingPoints, strictManual = false) && !hasConfirmedBeverageAtLeast(scale, MIN_BEVERAGE_HUNDREDTHS_GRAM)) {
            return reject(Reason.SUSPECTED_BACKFLUSH)
        }
        return qualify()
    }

    private fun classifyLeftLeverManual(
        input: Input,
        brewingPoints: List<ShotPoint>,
        activeBrewingSeconds: Int,
        peakPressureTenthsBar: Int?,
        scale: ScaleEvidence,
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
        if (scale.hasAny && (scale.netHundredthsGram ?: 0) < MIN_BEVERAGE_HUNDREDTHS_GRAM) {
            return reject(Reason.LOW_BEVERAGE_WEIGHT)
        }
        if (brewingPoints.isEmpty()) {
            return if (hasConfirmedBeverageAtLeast(scale, MIN_BEVERAGE_HUNDREDTHS_GRAM)) {
                qualify()
            } else {
                reject(Reason.LOW_PRESSURE_RINSE)
            }
        }

        // Standard espresso manual lever: require real sustained pressure even when a scale is present.
        val pressureQualified = hasRealPassivePressure(
            brewingPoints = brewingPoints,
            peakPressureTenthsBar = peakPressureTenthsBar,
            minSustainedMs = PASSIVE_SUSTAINED_PRESSURE_MIN_MS,
        )
        if (!pressureQualified) {
            // Whitelisted manual slow pour-over: >= 25s, CONFIRMED net beverage >= 15g, avg machine flow <= 4.5 mL/s.
            val confirmed = scale.confirmedHundredthsGram ?: 0
            val avgFlow = averageFlowTenthsMlPerSec(brewingPoints)
            val isManualPourOver = activeBrewingSeconds >= PASSIVE_MANUAL_POUR_OVER_MIN_SECONDS &&
                confirmed >= LOW_PRESSURE_POUR_MIN_BEVERAGE_HUNDREDTHS_GRAM &&
                avgFlow <= HIGH_FLOW_RINSE_AVG_FLOW_TENTHS_ML_PER_SEC
            return if (isManualPourOver) qualify() else reject(Reason.LOW_PRESSURE_RINSE)
        }

        if (isSuspectedBackflush(brewingPoints, strictManual = true) && !hasConfirmedBeverageAtLeast(scale, MIN_BEVERAGE_HUNDREDTHS_GRAM)) {
            return reject(Reason.SUSPECTED_BACKFLUSH)
        }
        return qualify()
    }

    private fun hasConfirmedBeverageAtLeast(scale: ScaleEvidence, thresholdHundredths: Int): Boolean =
        (scale.confirmedHundredthsGram ?: 0) >= thresholdHundredths

    private fun hasRealPassivePressure(
        brewingPoints: List<ShotPoint>,
        peakPressureTenthsBar: Int?,
        minSustainedMs: Long,
    ): Boolean {
        val peak = peakPressureTenthsBar ?: return false
        if (peak < PASSIVE_PEAK_PRESSURE_TENTHS_BAR) return false

        val sustainedMs = sustainedPressureMs(brewingPoints, PASSIVE_SUSTAINED_PRESSURE_TENTHS_BAR)
        val highPressureCount = brewingPoints.count { it.pressureTenthsBar >= PASSIVE_SUSTAINED_PRESSURE_TENTHS_BAR }
        val highPressureRatio = highPressureCount.toDouble() / brewingPoints.size.coerceAtLeast(1)
        val hasSustained = sustainedMs >= minSustainedMs ||
            (highPressureCount >= PASSIVE_SUSTAINED_PRESSURE_MIN_SAMPLES &&
                highPressureRatio >= PASSIVE_SUSTAINED_PRESSURE_MIN_RATIO)
        if (!hasSustained) return false

        // Cross-check machine flowmeter to block open-group high-flow low-resistance rinses.
        val avgFlow = averageFlowTenthsMlPerSec(brewingPoints)
        val netWater = netWaterTenthsMl(brewingPoints)
        val medianPressure = medianPressureTenthsBar(brewingPoints)
        if (peak < HIGH_FLOW_RINSE_MAX_PEAK_PRESSURE_TENTHS_BAR &&
            sustainedMs < PASSIVE_SUSTAINED_PRESSURE_MIN_MS &&
            avgFlow >= HIGH_FLOW_RINSE_AVG_FLOW_TENTHS_ML_PER_SEC
        ) {
            return false
        }
        if (netWater >= HIGH_FLOW_RINSE_WATER_TENTHS_ML &&
            medianPressure < HIGH_FLOW_RINSE_MEDIAN_PRESSURE_TENTHS_BAR
        ) {
            return false
        }
        return true
    }

    private fun sustainedPressureMs(points: List<ShotPoint>, thresholdTenthsBar: Int): Long {
        if (points.size < 2) return 0L
        var totalMs = 0L
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val curr = points[i]
            if (prev.pressureTenthsBar >= thresholdTenthsBar &&
                curr.pressureTenthsBar >= thresholdTenthsBar &&
                curr.elapsedMs > prev.elapsedMs
            ) {
                totalMs += (curr.elapsedMs - prev.elapsedMs)
            }
        }
        return totalMs
    }

    private fun averageFlowTenthsMlPerSec(points: List<ShotPoint>): Double {
        if (points.isEmpty()) return 0.0
        var sum = 0.0
        for (p in points) {
            sum += p.machineFlowTenthsMlPerSecond.coerceAtLeast(0)
        }
        return sum / points.size
    }

    private fun netWaterTenthsMl(points: List<ShotPoint>): Int {
        if (points.size < 2) return points.firstOrNull()?.waterTenthsMl?.coerceAtLeast(0) ?: 0
        return (points.last().waterTenthsMl - points.first().waterTenthsMl).coerceAtLeast(0)
    }

    private fun medianPressureTenthsBar(points: List<ShotPoint>): Int {
        if (points.isEmpty()) return 0
        val sorted = points.map { it.pressureTenthsBar }.sorted()
        return sorted[sorted.size / 2]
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

    private fun resolveScaleEvidence(
        source: Source,
        completionWeight: ExtractionScaleReadout.CompletionWeight?,
        points: List<ShotPoint>,
    ): ScaleEvidence {
        val confirmedPoints = points
            .asSequence()
            .filter { it.beverageSource == BeverageWeightSource.CONFIRMED && it.beverageHundredthsGram != null }
            .mapNotNull { it.beverageHundredthsGram?.coerceAtLeast(0) }
            .toList()
        val estimatedPoints = points
            .asSequence()
            .filter { it.beverageSource == BeverageWeightSource.ESTIMATED && it.beverageHundredthsGram != null }
            .mapNotNull { it.beverageHundredthsGram?.coerceAtLeast(0) }
            .toList()

        val completionBeverage = completionWeight
            ?.takeIf { it.source == ExtractionScaleReadout.Source.BEVERAGE }
            ?.hundredthsGram
            ?.coerceAtLeast(0)

        if (source == Source.APP_CURVE) {
            val net = completionBeverage
                ?: confirmedPoints.maxOrNull()
                ?: estimatedPoints.maxOrNull()
            val confirmed = when {
                confirmedPoints.isNotEmpty() -> completionBeverage ?: confirmedPoints.maxOrNull()
                estimatedPoints.isEmpty() -> completionBeverage
                else -> null
            }
            return ScaleEvidence(netHundredthsGram = net, confirmedHundredthsGram = confirmed)
        }

        // Passive physical levers:
        // - If points contain only ESTIMATED samples (no tare proof), never treat completionWeight (raw endDelta)
        //   as confirmed beverage, and use the tail median of the last 3 samples instead of maxOrNull()
        //   so transient cup-bumps or hand presses cannot spoof >= 5g output.
        val confirmed: Int? = when {
            confirmedPoints.isNotEmpty() -> completionBeverage ?: tailMedian(confirmedPoints)
            estimatedPoints.isEmpty() -> completionBeverage
            else -> null
        }
        val estimatedStable: Int? = if (estimatedPoints.isNotEmpty()) tailMedian(estimatedPoints) else null
        val net: Int? = confirmed ?: estimatedStable
        return ScaleEvidence(netHundredthsGram = net, confirmedHundredthsGram = confirmed)
    }

    private fun tailMedian(values: List<Int>): Int {
        val tail = values.takeLast(3).sorted()
        return tail[tail.size / 2]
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
