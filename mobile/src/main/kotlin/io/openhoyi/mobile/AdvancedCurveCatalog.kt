package io.openhoyi.mobile

import android.content.Context

/**
 * Built-in curated Advanced Mode (weight-first / 0x02 hot-switch) preset templates.
 * Read-only in library; editing creates a personal editable draft copy (`draft-*`).
 */
internal object AdvancedCurveCatalog {
    const val ID_CLASSIC_9_TO_6 = "adv-preset-classic-9to6"
    const val ID_FLOW_ADAPTIVE = "adv-preset-flow-adaptive"
    const val ID_BLOOMING = "adv-preset-blooming"
    const val ID_TURBO = "adv-preset-turbo"

    data class TemplateSpec(
        val id: String,
        val nameRes: Int,
        val shortNameRes: Int,
        val category: String,
        val temperatureC: Int,
        val profile: AdvancedCurveProfile,
        val stageNameRes: List<Int> = emptyList(),
    )

    fun templates(): List<TemplateSpec> = listOf(
        TemplateSpec(
            id = ID_CLASSIC_9_TO_6,
            nameRes = R.string.advanced_preset_classic_9to6_name,
            shortNameRes = R.string.advanced_preset_classic_9to6_short,
            category = "中烘",
            temperatureC = 93,
            stageNameRes = listOf(
                R.string.advanced_preset_stage_preinfuse,
                R.string.advanced_preset_stage_main,
                R.string.advanced_preset_stage_taper,
                R.string.advanced_preset_stage_finish,
            ),
            profile = AdvancedCurveProfile(
                stages = listOf(
                    AdvancedCurveProfile.Stage(
                        name = "预浸",
                        action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                        targetTenths = 20,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 150,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "主萃",
                        action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                        targetTenths = 90,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 2500,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "降压",
                        action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                        targetTenths = 60,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 3200,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "收尾",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 15,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 3600,
                    ),
                ),
            ),
        ),
        TemplateSpec(
            id = ID_FLOW_ADAPTIVE,
            nameRes = R.string.advanced_preset_flow_adaptive_name,
            shortNameRes = R.string.advanced_preset_flow_adaptive_short,
            category = "中烘",
            temperatureC = 93,
            stageNameRes = listOf(
                R.string.advanced_preset_stage_flow_fill,
                R.string.advanced_preset_stage_pressure_main,
                R.string.advanced_preset_stage_flow_finish,
            ),
            profile = AdvancedCurveProfile(
                stages = listOf(
                    AdvancedCurveProfile.Stage(
                        name = "定流填粉",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 25,
                        exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                        exitValue = 8,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "恒压主萃",
                        action = AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW,
                        targetTenths = 85,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 2800,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "定流收尾",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 16,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 4000,
                    ),
                ),
            ),
        ),
        TemplateSpec(
            id = ID_BLOOMING,
            nameRes = R.string.advanced_preset_blooming_name,
            shortNameRes = R.string.advanced_preset_blooming_short,
            category = "浅烘",
            temperatureC = 94,
            stageNameRes = listOf(
                R.string.advanced_preset_stage_fast_wet,
                R.string.advanced_preset_stage_bloom_soak,
                R.string.advanced_preset_stage_flow_brew,
                R.string.advanced_preset_stage_gentle_finish,
            ),
            profile = AdvancedCurveProfile(
                stages = listOf(
                    AdvancedCurveProfile.Stage(
                        name = "快速润粉",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 30,
                        exitType = AdvancedCurveProfile.ExitConditionType.WATER,
                        exitValue = 200,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "停泵闷蒸",
                        action = AdvancedCurveProfile.StageAction.BLOOM,
                        targetTenths = 0,
                        exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                        exitValue = 18,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "恒流萃取",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 22,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 3600,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "轻柔收尾",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 15,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 4500,
                    ),
                ),
            ),
        ),
        TemplateSpec(
            id = ID_TURBO,
            nameRes = R.string.advanced_preset_turbo_name,
            shortNameRes = R.string.advanced_preset_turbo_short,
            category = "超萃",
            temperatureC = 92,
            stageNameRes = listOf(
                R.string.advanced_preset_stage_fast_ramp,
                R.string.advanced_preset_stage_high_flow_main,
            ),
            profile = AdvancedCurveProfile(
                stages = listOf(
                    AdvancedCurveProfile.Stage(
                        name = "快建压",
                        action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                        targetTenths = 60,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 200,
                    ),
                    AdvancedCurveProfile.Stage(
                        name = "高流主萃",
                        action = AdvancedCurveProfile.StageAction.FLOW,
                        targetTenths = 32,
                        exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                        exitValue = 4800,
                    ),
                ),
            ),
        ),
    )

    fun localizedProfile(context: Context, spec: TemplateSpec): AdvancedCurveProfile {
        if (spec.stageNameRes.size != spec.profile.stages.size) return spec.profile
        val localizedStages = spec.profile.stages.mapIndexed { idx, stage ->
            stage.copy(name = context.getString(spec.stageNameRes[idx]))
        }
        return spec.profile.copy(stages = localizedStages)
    }

    fun toDocument(
        spec: TemplateSpec,
        name: String,
        id: String = spec.id,
        profileOverride: AdvancedCurveProfile = spec.profile,
    ): CustomCurveDocument =
        CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = spec.temperatureC,
            targetHundredthsGram = profileOverride.finalTargetWeightHundredthsGram,
            controlMode = if (profileOverride.hasFlow && !profileOverride.hasPressure) {
                CustomCurveDocument.ControlMode.FLOW
            } else CustomCurveDocument.ControlMode.PRESSURE,
            stages = profileOverride.legacySummaryStages(),
            totalWaterLimitMl = profileOverride.totalSafetyWaterBudgetMl,
            configuration = null,
            category = spec.category,
            advancedProfile = profileOverride,
        ).also { it.validate() }

    fun builtInDocuments(context: Context): List<CustomCurveDocument> =
        templates().map { spec ->
            toDocument(spec, context.getString(spec.nameRes), profileOverride = localizedProfile(context, spec))
        }

    fun builtInItems(context: Context): List<CurveLibraryItem> =
        builtInDocuments(context).map { doc ->
            CurveLibraryItem(
                id = doc.id,
                name = doc.name,
                category = doc.category ?: "中烘",
                details = "",
                controlProfile = null,
                customDocument = doc,
            )
        }
}
