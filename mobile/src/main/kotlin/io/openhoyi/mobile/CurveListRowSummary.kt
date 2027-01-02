package io.openhoyi.mobile

import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import java.util.Locale

/** Display-only list row summary; never changes start eligibility or machine parameters. */
internal object CurveListRowSummary {
    data class RowText(val subtitle: String, val usageBadge: String?)

    fun format(
        context: Context,
        item: CurveLibraryItem,
        usageCount: Long?,
        preview: CurveStageParameters.Preview = CurveStageParameters.preview(item),
    ): RowText = build(
        item = item,
        usageCount = usageCount,
        preview = preview,
        rawUnitLabel = context.getString(R.string.curve_control_mode_raw),
        formatUsage = { count -> context.getString(R.string.curve_usage_count, count).removePrefix(" · ") },
        bloomLabel = context.getString(R.string.advanced_action_bloom),
        advancedMixedLabel = context.getString(R.string.advanced_summary_mixed),
        advancedFlowLabel = context.getString(R.string.advanced_summary_flow),
        advancedPressureLabel = context.getString(R.string.advanced_summary_pressure),
    )

    fun styleUsageBadge(context: Context, badge: String): CharSequence {
        val range = usageNumberRange(badge) ?: return badge
        val bold = TaskTypography.face(context, 700)
        return SpannableString(badge).apply {
            setSpan(object : MetricAffectingSpan() {
                override fun updateDrawState(paint: TextPaint) { paint.typeface = bold }
                override fun updateMeasureState(paint: TextPaint) { paint.typeface = bold }
            }, range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    internal fun usageNumberRange(badge: String): IntRange? =
        NUMBER_PATTERN.find(badge)?.range

    internal fun build(
        item: CurveLibraryItem,
        usageCount: Long?,
        preview: CurveStageParameters.Preview,
        rawUnitLabel: String,
        formatUsage: (Long) -> String,
        bloomLabel: String = "Bloom",
        advancedMixedLabel: String = "P/F",
        advancedFlowLabel: String = "Flow",
        advancedPressureLabel: String = "Pressure",
    ): RowText {
        val plan = CurveRecipePlan.from(item)
        val sequence = item.sequenceDocument
        if (sequence != null) {
            val summaryParts = buildList {
                when (sequence.mode) {
                    CurveSequenceDocument.Mode.AUTO_POUR -> {
                        val c = requireNotNull(sequence.autoPour)
                        add("${c.pours}×${formatTenths(c.flowTenthsMlPerSecond)}mL/s")
                        add("${c.cycleEverySeconds}s")
                        add("${sequence.totalPlannedWaterMl}mL")
                    }
                    CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
                        add("${sequence.totalRunsCount}×")
                        add("${sequence.totalPlannedWaterMl}mL")
                        add("${sequence.estimatedTotalSeconds}s")
                    }
                }
            }
            val usageBadge = usageCount?.takeIf { it > 0L }?.let(formatUsage)
            return RowText(summaryParts.joinToString(" · "), usageBadge)
        }
        val advanced = item.customDocument?.advancedProfile
        if (advanced != null) {
            val summaryParts = buildList {
                // Lead with target yield/water so it is never truncated into an orphan trailing line;
                // the left Morandi cover badge already displays the stage count.
                val finalWeight = advanced.finalTargetWeightHundredthsGram
                if (finalWeight > 0) add(formatWeight(finalWeight))
                else add("${advanced.totalSafetyWaterBudgetMl}mL")
                if (advanced.stages.size <= 4) {
                    add(advancedStageProfile(advanced, bloomLabel))
                } else {
                    add(when {
                        advanced.isMixedMode -> advancedMixedLabel
                        advanced.hasFlow -> advancedFlowLabel
                        else -> advancedPressureLabel
                    })
                }
            }
            val usageBadge = usageCount?.takeIf { it > 0L }?.let(formatUsage)
            return RowText(summaryParts.joinToString(" · "), usageBadge)
        }
        val hasRawUnknown = preview.stages.any { it.unit == CurveStageParameters.Unit.RAW_UNKNOWN }
        val subtitleParts = buildList {
            if (hasRawUnknown) {
                add(rawUnitLabel)
            } else {
                stageProfile(preview)?.let(::add)
                yieldOrWater(plan)?.let(::add)
            }
        }
        val usageBadge = usageCount?.takeIf { it > 0L }?.let(formatUsage)
        return RowText(subtitleParts.joinToString(" · "), usageBadge)
    }

    private fun advancedStageProfile(advanced: AdvancedCurveProfile, bloomLabel: String): String =
        advanced.stages.joinToString("→") { st ->
            when (st.action) {
                AdvancedCurveProfile.StageAction.BLOOM -> bloomLabel
                AdvancedCurveProfile.StageAction.FLOW -> "${formatTenths(st.targetTenths)}mL/s"
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> "${formatTenths(st.targetTenths)}bar"
            }
        }

    private fun stageProfile(preview: CurveStageParameters.Preview): String? {
        if (preview.stages.isEmpty()) return null
        val groups = mutableListOf<Pair<CurveStageParameters.Unit, MutableList<Int>>>()
        for (stage in preview.stages) {
            val last = groups.lastOrNull()
            if (last != null && last.first == stage.unit) {
                last.second += stage.target
            } else {
                groups += stage.unit to mutableListOf(stage.target)
            }
        }
        return groups.joinToString("→") { (unit, targets) ->
            val values = targets.joinToString("→", transform = ::formatTenths)
            val suffix = when (unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> "bar"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> "mL/s"
                CurveStageParameters.Unit.RAW_UNKNOWN -> ""
            }
            values + suffix
        }
    }

    private fun yieldOrWater(plan: CurveRecipePlan): String? {
        val weight = plan.targetWeightHundredthsGram
        if (weight != null && weight > 0) return formatWeight(weight)
        return plan.totalWaterLimitMl?.let { "${it}mL" }
    }

    private fun formatTenths(tenths: Int): String =
        if (tenths % 10 == 0) (tenths / 10).toString() else String.format(Locale.ROOT, "%.1f", tenths / 10.0)

    private fun formatWeight(hundredthsGram: Int): String = when {
        hundredthsGram % 100 == 0 -> "${hundredthsGram / 100}g"
        hundredthsGram % 10 == 0 -> String.format(Locale.ROOT, "%.1fg", hundredthsGram / 100.0)
        else -> String.format(Locale.ROOT, "%.2fg", hundredthsGram / 100.0)
    }

    private val NUMBER_PATTERN = Regex("\\d+")
}
