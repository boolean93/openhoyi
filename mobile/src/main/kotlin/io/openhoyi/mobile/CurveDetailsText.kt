package io.openhoyi.mobile

import android.content.Context
import java.util.Locale

/** Displays immutable metadata; it does not decide eligibility or construct machine commands. */
internal class CurveDetailsText(private val resolve: (Int, Array<out Any>) -> String) {
    constructor(context: Context) : this({ id, args -> context.getString(id, *args) })

    data class Section(val heading: String?, val body: String) {
        override fun toString(): String = if (heading == null) body else "$heading\n$body"
    }

    fun render(item: CurveLibraryItem, factoryProofAvailable: Boolean): String =
        sections(item, factoryProofAvailable).joinToString("\n\n")

    fun sections(
        item: CurveLibraryItem,
        factoryProofAvailable: Boolean,
        category: String = item.category,
        draftConfiguration: String? = null,
        notes: List<String> = emptyList(),
    ): List<Section> = buildList {
        val sequence = item.sequenceDocument
        if (sequence != null) {
            val runs = sequence.buildRuns()
            add(Section(text(R.string.curve_parameters_basics),
                text(R.string.curve_parameters_category, category) + "\n" +
                    "${sequence.initialTemperatureC}→${sequence.finalTemperatureC} °C · ${sequence.totalPlannedWaterMl} mL · ${sequence.estimatedTotalSeconds} s"))
            add(Section(text(R.string.curve_parameters_stages),
                runs.joinToString("\n") { run ->
                    val target = if (run.parameters.variableFlowLogic) {
                        String.format(Locale.ROOT, "%.1f mL/s", run.parameters.target1 / 10.0)
                    } else {
                        String.format(Locale.ROOT, "%.1f bar", run.parameters.target1 / 10.0)
                    }
                    "#${run.index + 1}: $target · ${run.plannedWaterMl} mL · ${run.desiredTemperatureC} °C" +
                        if (run.minRestAfterSeconds > 0) " (+${run.minRestAfterSeconds}s)" else ""
                }))
            val status = notes.filter(String::isNotBlank).distinct()
            if (status.isNotEmpty()) add(Section(null, status.joinToString("\n")))
            return@buildList
        }
        val factory = item.factoryCurve
        val captured = item.controlProfile
        val draft = item.customDocument
        val temperatureC = draft?.temperatureC ?: factory?.temperatureC ?: captured?.temperatureC
        if (temperatureC == null) {
            val fallback = (listOf(item.details) + notes).filter(String::isNotBlank).distinct()
            if (fallback.isNotEmpty()) add(Section(null, fallback.joinToString("\n")))
            return@buildList
        }

        val plan = CurveRecipePlan.from(item)
        val source = if (factory == null) category
            else "$category · ${text(R.string.curve_parameters_factory_source)}"
        val facts = listOfNotNull(
            text(R.string.curve_parameters_temperature, temperatureC),
            when {
                plan.totalWaterLimitMl != null -> text(R.string.curve_plan_total_limit, plan.totalWaterLimitMl)
                draft != null && plan.preview.renderable -> text(R.string.profiles_total_water_limit_auto,
                    CurveDraftNumber.format(draft.assignedWaterTenthsMl, 1))
                else -> null
            },
            plan.targetWeightHundredthsGram?.let {
                text(R.string.curve_parameters_weight, weight(it, isDraft = draft != null))
            },
        )
        add(Section(text(R.string.curve_parameters_basics),
            text(R.string.curve_parameters_category, source) + "\n" + facts.joinToString(" · ")))

        val stages = plan.preview.stages.mapIndexed { index, stage ->
            val target = when (stage.unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> String.format(Locale.ROOT, "%.1f bar", stage.target / 10.0)
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> String.format(Locale.ROOT, "%.1f mL/s", stage.target / 10.0)
                CurveStageParameters.Unit.RAW_UNKNOWN -> text(R.string.curve_parameters_raw_target, stage.target)
            }
            val water = plan.stageWaterTenthsMl.getOrNull(index)?.let { CurveDraftNumber.format(it, 1) }
            text(R.string.curve_parameters_stage, index + 1, target, water ?: "—")
        }
        if (stages.isNotEmpty()) add(Section(text(R.string.curve_parameters_stages), stages.joinToString("\n")))

        val advanced = draftConfiguration ?: legacySettings(item, plan)
        if (!advanced.isNullOrBlank()) add(Section(text(R.string.curve_parameters_advanced), advanced))

        val proof = when {
            factory != null -> text(if (factoryProofAvailable) R.string.curve_details_proof_available
                else R.string.curve_details_proof_missing)
            captured != null -> text(R.string.curve_parameters_sample_proof)
            else -> null
        }
        val status = (listOfNotNull(proof) + notes).filter(String::isNotBlank).distinct()
        if (status.isNotEmpty()) add(Section(null, status.joinToString("\n")))
        plan.advice?.takeIf(String::isNotBlank)?.let {
            add(Section(text(R.string.curve_plan_advice), it.trim()))
        }
    }

    private fun legacySettings(item: CurveLibraryItem, plan: CurveRecipePlan): String? {
        val factory = item.factoryCurve
        val captured = item.controlProfile
        if (factory == null && captured == null) return null

        val preinfusion = plan.preinfusionSeconds
        val firstDuration = plan.firstStageDurationSettingSeconds
        val timing = if (preinfusion != null && firstDuration != null)
            text(R.string.curve_parameters_timing, preinfusion, firstDuration) else null
        // Factory metadata explicitly carries compensation; capture profiles default to zero
        // without a compensation field in the observed start packet.
        val compensation = factory?.weightCompensationTenthsGram?.let { CurveDraftNumber.format(it, 1) }
            ?: captured?.compensationHundredthsGram?.takeIf { it != 0 }?.let { CurveDraftNumber.format(it, 2) }
        val settings = listOfNotNull(timing, compensation?.let { text(R.string.curve_parameters_compensation, it) })
            .joinToString(" · ")
        val end = plan.endMode ?: factory?.let {
            text(if (it.weightTenthsGram == 0) R.string.curve_plan_end_water else R.string.curve_plan_end_weight_conditional)
        }
        return listOfNotNull(settings.takeIf(String::isNotBlank),
            end?.let { text(R.string.curve_parameters_end, it) }).joinToString("\n")
    }

    private fun weight(raw: Int, isDraft: Boolean): String = when {
        raw == 0 -> text(R.string.curve_details_no_weight)
        isDraft -> "${CurveDraftNumber.format(raw, 2)} g"
        else -> String.format(Locale.ROOT, "%.1f g", raw / 100.0)
    }

    private fun text(id: Int, vararg args: Any): String = resolve(id, args)
}
