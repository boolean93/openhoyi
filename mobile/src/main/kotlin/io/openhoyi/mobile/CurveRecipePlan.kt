package io.openhoyi.mobile

/** Read-only metadata for a library preview. Water is an amount, never a flow target. */
internal data class CurveRecipePlan(
    val preview: CurveStageParameters.Preview,
    val stageWaterTenthsMl: List<Int>,
    val totalWaterLimitMl: Int?,
    val preinfusionSeconds: Int?,
    val firstStageDurationSettingSeconds: Int?,
    val endMode: String?,
    val targetWeightHundredthsGram: Int?,
    val advice: String?,
) {
    val assignedWaterTenthsMl: Int get() = stageWaterTenthsMl.sum()

    companion object {
        fun from(item: CurveLibraryItem): CurveRecipePlan {
            val preview = CurveStageParameters.preview(item)
            item.factoryCurve?.let { curve ->
                return CurveRecipePlan(preview, curve.segmentFlowMl.take(curve.segmentCount).map { it * 10 },
                    curve.flowMl, curve.preinfusionSeconds, curve.firstDurationSeconds,
                    null, curve.weightTenthsGram * 10, curve.tips)
            }
            item.controlProfile?.let { profile ->
                val p = profile.parameters
                return CurveRecipePlan(preview,
                    listOf(p.firstFlowTenths, p.secondFlowTenths, p.thirdFlowTenths, p.fourthFlowTenths)
                        .take(p.segmentCount), p.maximumWaterMl, p.preinfusionSeconds, p.firstDurationSeconds,
                    profile.endMode, profile.targetHundredthsGram, null)
            }
            item.sequenceDocument?.let { sequence ->
                val runs = sequence.buildRuns()
                return CurveRecipePlan(
                    preview = preview,
                    stageWaterTenthsMl = runs.map { it.plannedWaterMl * 10 },
                    totalWaterLimitMl = sequence.totalPlannedWaterMl,
                    preinfusionSeconds = 0,
                    firstStageDurationSettingSeconds = runs.firstOrNull()?.estimatedPourSeconds,
                    endMode = null,
                    targetWeightHundredthsGram = sequence.targetHundredthsGram,
                    advice = null,
                )
            }
            item.customDocument?.let { document ->
                document.advancedProfile?.let { advanced ->
                    return CurveRecipePlan(
                        preview = preview,
                        stageWaterTenthsMl = advanced.stages.indices.map { idx ->
                            val st = advanced.stages[idx]
                            if (st.exitType == AdvancedCurveProfile.ExitConditionType.WATER) st.exitValue
                            else advanced.effectiveSafetyWaterMl(idx) * 10
                        },
                        totalWaterLimitMl = advanced.totalSafetyWaterBudgetMl,
                        preinfusionSeconds = advanced.stages.filter { it.action.isBloom }.sumOf { it.exitValue },
                        firstStageDurationSettingSeconds = advanced.stages.firstOrNull()
                            ?.takeIf { it.exitType == AdvancedCurveProfile.ExitConditionType.TIME }?.exitValue,
                        endMode = null,
                        targetWeightHundredthsGram = advanced.finalTargetWeightHundredthsGram,
                        advice = null,
                    )
                }
                return CurveRecipePlan(preview, document.stages.map { it.waterTenthsMl }, document.totalWaterLimitMl ?:
                    document.assignedWaterTenthsMl.takeIf { document.isEditable && it % 10 == 0 }?.div(10), document.configuration?.preinfusionSeconds, document.configuration?.firstDurationSeconds,
                    null, document.targetHundredthsGram, null)
            }
            return CurveRecipePlan(preview, emptyList(), null, null, null, null, null, null)
        }
    }
}
