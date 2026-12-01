package io.openhoyi.mobile

import android.content.Context

/** Display-only list row summary; never changes start eligibility or machine parameters. */
internal object CurveListRowSummary {
    fun format(
        context: Context,
        item: CurveLibraryItem,
        usageCount: Long?,
        preview: CurveStageParameters.Preview = CurveStageParameters.preview(item),
    ): String = buildParts(
        item = item,
        usageCount = usageCount,
        preview = preview,
        customLabel = context.getString(R.string.profiles_category),
        rawUnitLabel = context.getString(R.string.curve_control_mode_raw),
        formatUsage = { count -> context.getString(R.string.curve_usage_count, count).removePrefix(" · ") },
    ).joinToString(" · ")

    internal fun buildParts(
        item: CurveLibraryItem,
        usageCount: Long?,
        preview: CurveStageParameters.Preview,
        customLabel: String,
        rawUnitLabel: String,
        formatUsage: (Long) -> String,
    ): List<String> {
        val plan = CurveRecipePlan.from(item)
        val temperatureC = item.customDocument?.temperatureC
            ?: item.factoryCurve?.temperatureC
            ?: item.controlProfile?.temperatureC
        val hasRawUnknown = preview.stages.any { it.unit == CurveStageParameters.Unit.RAW_UNKNOWN }
        return buildList {
            if (item.customDocument != null) add(customLabel)
            if (hasRawUnknown) {
                add(rawUnitLabel)
            } else {
                temperatureC?.let { add("$it °C") }
                plan.totalWaterLimitMl?.let { add("$it mL") }
            }
            if (usageCount != null && usageCount > 0L) {
                add(formatUsage(usageCount))
            }
        }
    }
}
