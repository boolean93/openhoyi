package io.openhoyi.mobile

/**
 * Recipe-derived target ranges for the realtime Y axes. Display-only: they come from the selected
 * App recipe (never a machine readback) and are used as the preferred expansion target, so the
 * first expansion usually lands on the final scale and the curve fills the plot. Missing or
 * untrusted recipe data stays empty and the projection falls back to its margin policy.
 */
internal object ChartAxisSeed {
    /** Empty for a manual/unknown selection (no trusted recipe target). */
    fun from(profile: CurveProfile?): Map<ChartMetric, ChartRange> {
        profile ?: return emptyMap()
        val parameters = profile.parameters
        // Pressure targets in tens of a bar; flow-first curves have no meaningful pressure peak.
        val stageTargets = listOf(parameters.target1, parameters.target2, parameters.target3, parameters.target4)
            .take(parameters.segmentCount.coerceIn(1, 4))
        val peakTenths = if (parameters.variableFlowLogic || parameters.firstSegmentFlowMode) null else
            stageTargets.maxOrNull()?.takeIf { it in 1..120 }
        val peakFlowTenths = stageTargets.mapIndexedNotNull { idx, target ->
            val isFlow = parameters.variableFlowLogic && (idx > 0 || parameters.firstSegmentFlowMode)
            target.takeIf { isFlow && it in 1..255 }
        }.maxOrNull()
        return ranges(
            peakPressureTenthsBar = peakTenths,
            targetWeightHundredthsGram = profile.targetHundredthsGram.takeIf { it > 0 },
            temperatureC = profile.temperatureC,
            maximumWaterMl = profile.maximumWaterMl.takeIf { it > 0 },
            flowTargetTenthsMlPerSecond = peakFlowTenths,
        )
    }

    fun fromSequence(sequence: CurveSequenceDocument, scaleConnected: Boolean): Map<ChartMetric, ChartRange> {
        val runs = sequence.buildRuns()
        val peakFlow = runs.filter { it.parameters.variableFlowLogic }.maxOfOrNull { it.parameters.target1 }
        val peakPressure = sequence.maxPressureTenthsBar.takeIf { it > 0 }
        val base = ranges(
            peakPressureTenthsBar = peakPressure,
            targetWeightHundredthsGram = sequence.targetHundredthsGram.takeIf { scaleConnected && it > 0 },
            temperatureC = sequence.initialTemperatureC,
            maximumWaterMl = sequence.totalPlannedWaterMl,
            flowTargetTenthsMlPerSecond = peakFlow,
        ).toMutableMap()
        val minTemp = minOf(sequence.initialTemperatureC, sequence.finalTemperatureC)
        val maxTemp = maxOf(sequence.initialTemperatureC, sequence.finalTemperatureC)
        base[ChartMetric.TEMPERATURE] = ChartRange((minTemp - 2).toFloat(), (maxTemp + 2).toFloat())
        return base
    }

    fun fromAdvanced(
        advanced: AdvancedCurveProfile,
        temperatureC: Int,
        targetOverrideHundredthsGram: Int? = null,
    ): Map<ChartMetric, ChartRange> {
        val peakPressure = advanced.stages
            .filter { it.action.isPressure }
            .maxOfOrNull { it.targetTenths }
        val peakFlow = advanced.stages
            .filter { it.action.isFlow }
            .maxOfOrNull { it.targetTenths }
        val effectiveTarget = (targetOverrideHundredthsGram ?: advanced.finalTargetWeightHundredthsGram)
            .takeIf { it > 0 }
        return ranges(
            peakPressureTenthsBar = peakPressure,
            targetWeightHundredthsGram = effectiveTarget,
            temperatureC = temperatureC,
            maximumWaterMl = advanced.totalSafetyWaterBudgetMl.takeIf { it > 0 },
            flowTargetTenthsMlPerSecond = peakFlow,
        )
    }

    /** Pure target rules shared with unit tests; missing inputs simply omit that metric. */
    fun ranges(
        peakPressureTenthsBar: Int?,
        targetWeightHundredthsGram: Int?,
        temperatureC: Int?,
        maximumWaterMl: Int? = null,
        flowTargetTenthsMlPerSecond: Int? = null,
    ): Map<ChartMetric, ChartRange> {
        val targets = linkedMapOf<ChartMetric, ChartRange>()
        peakPressureTenthsBar?.takeIf { it in 1..120 }?.let { peak ->
            // 9-10 bar peaks stay on the 0-10 target; only a genuinely higher recipe rounds up
            // to the next nice boundary (e.g. 10.5 -> 12), never through a 1.1 multiplier.
            ChartAxisScale.niceBoundary(maxOf(peak / 10f, 10f))?.let { boundary ->
                targets[ChartMetric.PRESSURE] = ChartRange(0f, boundary.high)
            }
        }
        val targetGrams = targetWeightHundredthsGram?.takeIf { it > 0 }?.let { it / 100f }
        targetGrams?.let { grams ->
            ChartAxisScale.niceBoundary(maxOf(grams * 1.05f, 10f))?.let { boundary ->
                targets[ChartMetric.WEIGHT] = ChartRange(0f, boundary.high)
                targets[ChartMetric.YIELD] = ChartRange(0f, boundary.high)
            }
        }
        // Prefer the machine water target (it is what the cup actually stops on); fall back to
        // the weight-derived estimate only when no machine water target is available.
        val waterTarget = maximumWaterMl?.takeIf { it > 0 }?.let { it * 1.05f }
            ?: targetGrams?.let { it * 1.1f + 10f }
        if (waterTarget != null) {
            ChartAxisScale.niceBoundary(maxOf(waterTarget, 20f))?.let { boundary ->
                targets[ChartMetric.WATER] = ChartRange(0f, boundary.high)
            }
        }
        temperatureC?.let { temperature ->
            // A tight +-2 C target keeps the actual temperature curve readable instead of flat.
            targets[ChartMetric.TEMPERATURE] = ChartRange((temperature - 2).toFloat(),
                (temperature + 2).toFloat())
        }
        // Cup flow (g/s) is usually well under 2 g/s; a broader target flattens the curve.
        ChartAxisScale.niceBoundary(2f)?.let { boundary ->
            targets[ChartMetric.FLOW] = ChartRange(0f, boundary.high)
        }
        // Machine water flow (mL/s) adopts flow-stage targets with 50% headroom above the 2 mL/s floor.
        val waterFlowTarget = flowTargetTenthsMlPerSecond?.takeIf { it > 0 }?.let { it / 10f * 1.5f } ?: 0f
        ChartAxisScale.niceBoundary(maxOf(waterFlowTarget, 2f))?.let { boundary ->
            targets[ChartMetric.WATER_FLOW] = ChartRange(0f, boundary.high)
        }
        return targets
    }
}
