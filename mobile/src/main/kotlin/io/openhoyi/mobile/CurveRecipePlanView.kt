package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** Visible stage cards and water allocation; all values come from immutable recipe metadata. */
internal class CurveRecipePlanView(context: Context, private val style: TaskProductVisualStyle) : LinearLayout(context) {
    private fun dp(value: Int) = style.dp(value)
    private val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    init { orientation = VERTICAL; tag = "product/curve-library/recipe-plan" }

    private fun label(text: String, size: TaskProductVisualStyle.Type = TaskProductVisualStyle.auxiliary,
        color: Int? = null): TextView = style.text(text, size).apply { if (color != null) setTextColor(color) }
    private fun amount(tenths: Int): String = if (tenths % 10 == 0) "${tenths / 10} mL"
        else String.format(Locale.ROOT, "%.1f mL", tenths / 10.0)
    private fun target(stage: CurveStageParameters.Stage): Pair<String, String> = when (stage.unit) {
        CurveStageParameters.Unit.PRESSURE_BAR -> String.format(Locale.ROOT, "%.1f", stage.target / 10.0) to "bar"
        CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> String.format(Locale.ROOT, "%.1f", stage.target / 10.0) to "mL/s"
        CurveStageParameters.Unit.RAW_UNKNOWN -> stage.target.toString() to context.getString(R.string.curve_control_mode_raw)
    }

    fun present(item: CurveLibraryItem) {
        removeAllViews()
        item.sequenceDocument?.let { sequence ->
            presentSequence(item, sequence)
            return
        }
        item.advancedProfile?.let { advanced ->
            presentAdvanced(item, advanced)
            return
        }
        val plan = CurveRecipePlan.from(item)
        val stages = plan.preview.stages
        if (style.studio) {
            val subtitleParts = buildList {
                add(if (item.customDocument != null) context.getString(R.string.profiles_category)
                    else CurveCategoryFilter.display(context, item.category))
                if (plan.assignedWaterTenthsMl > 0) add(amount(plan.assignedWaterTenthsMl))
                plan.targetWeightHundredthsGram?.takeIf { it > 0 }?.let {
                    add(String.format(Locale.ROOT, "%.1f g", it / 100.0))
                }
            }
            addView(MorandiRecipeHeroView(context, style).apply {
                present(item, subtitleParts.joinToString(" · "))
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            val tempText = (item.customDocument?.temperatureC
                ?: item.factoryCurve?.temperatureC
                ?: item.controlProfile?.temperatureC)?.let { "$it °C" } ?: "—"
            val waterText = if (plan.assignedWaterTenthsMl > 0) amount(plan.assignedWaterTenthsMl)
                else plan.totalWaterLimitMl?.let { "$it mL" } ?: "—"
            val weightText = plan.targetWeightHundredthsGram?.let {
                if (it == 0) context.getString(R.string.curve_details_no_weight)
                else String.format(Locale.ROOT, "%.1f g", it / 100.0)
            } ?: "—"
            addView(StudioSpecStripView(context, style).apply {
                present(listOf(
                    context.getString(R.string.curve_preview_temperature) to tempText,
                    context.getString(R.string.curve_plan_total_water) to waterText,
                    context.getString(R.string.curve_preview_stages) to stages.size.toString(),
                    context.getString(R.string.curve_plan_weight) to weightText,
                ))
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

            if (stages.isNotEmpty()) {
                val maxTarget = stages.maxOf { it.target }.coerceAtLeast(1).toFloat()
                val bars = stages.mapIndexed { idx, st ->
                    val (num, unit) = target(st)
                    val water = plan.stageWaterTenthsMl.getOrNull(idx)
                    StudioStageBarGraphView.BarStage(
                        topLabel = "$num $unit",
                        fraction = st.target / maxTarget,
                        waterLabel = water?.let(::amount) ?: "—",
                        footLabel = String.format(Locale.ROOT, "#%02d", idx + 1),
                    )
                }
                addView(StudioStageBarGraphView(context, style).apply { present(bars) },
                    LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
            }
        }
        val detailHost: LinearLayout = if (style.studio) {
            createStudioCollapsibleSection(context.getString(R.string.curve_plan_title))
        } else {
            addView(label(context.getString(R.string.curve_plan_title), TaskProductVisualStyle.section), LayoutParams(-1, -2))
            this
        }
        stages.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = false }
            detailHost.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(8) })
            pair.forEachIndexed { columnIndex, stage ->
                val index = rowIndex * 2 + columnIndex
                val flow = stage.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND
                val color = if (flow) style.flowMetric else if (stage.unit == CurveStageParameters.Unit.PRESSURE_BAR)
                    style.pressure else style.muted
                val card = LinearLayout(context).apply {
                    orientation = VERTICAL; tag = "product/curve-library/stage/${index + 1}"
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = if (style.studio) style.shape(style.surface, outline = true, radius = 14)
                    else style.shape(if (dark) if (flow) 0xFF193431.toInt() else 0xFF1D2D40.toInt()
                        else if (flow) 0xFFEAF8F5.toInt() else 0xFFEAF2FE.toInt())
                }
                row.addView(card, LayoutParams(0, -2, 1f).apply { if (columnIndex > 0) marginStart = dp(12) })
                card.addView(label(String.format(Locale.ROOT, "%02d", index + 1) + "  " +
                    context.getString(when (stage.unit) {
                        CurveStageParameters.Unit.PRESSURE_BAR -> R.string.curve_plan_pressure_control
                        CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> R.string.curve_plan_flow_control
                        CurveStageParameters.Unit.RAW_UNKNOWN -> R.string.curve_control_mode_raw
                    }), TaskProductVisualStyle.action, color))
                val (number, unit) = target(stage)
                val valueRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.BOTTOM }
                card.addView(valueRow, LayoutParams(-1, -2).apply { topMargin = dp(8) })
                valueRow.addView(label(number, TaskProductVisualStyle.Type(32, 700, 42), style.ink))
                valueRow.addView(label(unit, TaskProductVisualStyle.auxiliary, color), LayoutParams(-2, -2).apply {
                    marginStart = dp(6)
                })
                val water = plan.stageWaterTenthsMl.getOrNull(index)
                if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
                    card.addView(label(context.getString(R.string.curve_plan_stage_water), TaskProductVisualStyle.auxiliary, color),
                        LayoutParams(-1, -2).apply { topMargin = dp(8) })
                    card.addView(label((water?.let(::amount) ?: "—").replace(' ', '\u00a0'), TaskProductVisualStyle.auxiliary, color).apply {
                        setSingleLine(true)
                    }, LayoutParams(-1, -2))
                } else {
                    card.addView(label(context.getString(R.string.curve_plan_stage_water) + "  " +
                        (water?.let(::amount) ?: "—"), TaskProductVisualStyle.auxiliary, color),
                        LayoutParams(-1, -2).apply { topMargin = dp(8) })
                }
            }
        }
        val assigned = plan.assignedWaterTenthsMl
        detailHost.addView(label(context.getString(R.string.curve_plan_water_allocation), TaskProductVisualStyle.section),
            LayoutParams(-1, -2).apply { topMargin = dp(16) })
        val limit = plan.totalWaterLimitMl?.let { context.getString(R.string.curve_plan_total_limit, it) } ?: "—"
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val allocation = context.getString(R.string.curve_plan_assigned_total,
            if (portrait) amount(assigned).replace(' ', '\u00a0') else amount(assigned),
            if (portrait) limit.replace(" mL", "\u00a0mL").replace(" ml", "\u00a0ml") else limit)
        detailHost.addView(label(if (portrait) allocation.replace(" · ", "\n") else allocation), LayoutParams(-1, -2))
        if (assigned > 0 && plan.stageWaterTenthsMl.size == stages.size) {
            plan.stageWaterTenthsMl.chunked(2).forEachIndexed { rowIndex, pair ->
                val labels = LinearLayout(context).apply { orientation = HORIZONTAL }
                detailHost.addView(labels, LayoutParams(-1, -2).apply { topMargin = dp(4) })
                pair.forEachIndexed { columnIndex, water ->
                    val index = rowIndex * 2 + columnIndex
                    val color = when (stages[index].unit) {
                        CurveStageParameters.Unit.PRESSURE_BAR -> style.pressure
                        CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> style.flowMetric
                        CurveStageParameters.Unit.RAW_UNKNOWN -> style.muted
                    }
                    labels.addView(label(context.getString(R.string.curve_plan_stage_water_label,
                        index + 1, if (portrait) amount(water).replace(' ', '\u00a0') else amount(water), String.format(Locale.ROOT, "%.1f", water * 100.0 / assigned)), color = color),
                        LayoutParams(0, -2, 1f))
                }
            }
            val bar = LinearLayout(context).apply { orientation = HORIZONTAL; tag = "product/curve-library/water-allocation" }
            detailHost.addView(bar, LayoutParams(-1, dp(10)).apply { topMargin = dp(8) })
            plan.stageWaterTenthsMl.forEachIndexed { index, water ->
                if (water > 0) bar.addView(View(context).apply {
                    setBackgroundColor(when (stages[index].unit) {
                        CurveStageParameters.Unit.PRESSURE_BAR -> style.pressure
                        CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> style.flowMetric
                        CurveStageParameters.Unit.RAW_UNKNOWN -> style.muted
                    })
                }, LayoutParams(0, -1, water.toFloat()).apply { if (bar.childCount > 0) marginStart = dp(1) })
            }
        } else {
            detailHost.addView(label(context.getString(R.string.curve_plan_allocation_unavailable), color = style.muted),
                LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        style.divider(detailHost, 16, 8)
        val info = style.column("product/curve-library/settings")
        detailHost.addView(info, LayoutParams(-1, -2))
        val shortFacts = style.row()
        info.addView(shortFacts, LayoutParams(-1, -2))
        fun fact(parent: LinearLayout, title: Int, value: String, params: LayoutParams) {
            val cell = style.column()
            parent.addView(cell, params)
            cell.addView(label(context.getString(title), color = style.muted))
            cell.addView(label(value), LayoutParams(-1, -2))
        }
        fact(shortFacts, R.string.curve_plan_preinfusion, plan.preinfusionSeconds?.let {
            context.getString(R.string.curve_plan_seconds_setting, it) } ?: "—", LayoutParams(0, -2, 1f))
        fact(shortFacts, R.string.curve_plan_weight, plan.targetWeightHundredthsGram?.let {
            if (it == 0) context.getString(R.string.curve_details_no_weight)
            else String.format(Locale.ROOT, "%.2f g", it / 100.0)
        } ?: "—", LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        fact(info, R.string.curve_plan_end_condition, plan.endMode ?: when {
            item.factoryCurve?.weightTenthsGram == 0 -> context.getString(R.string.curve_plan_end_water)
            item.factoryCurve != null -> context.getString(R.string.curve_plan_end_weight_conditional)
            else -> context.getString(R.string.curve_plan_end_unknown)
        }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        info.addView(label(context.getString(R.string.curve_plan_first_stage_setting) + "  " +
            (plan.firstStageDurationSettingSeconds?.let { context.getString(R.string.curve_plan_seconds_setting, it) } ?: "—")),
            LayoutParams(-1, -2).apply { topMargin = dp(8) })
        plan.advice?.takeIf { it.isNotBlank() }?.let { advice ->
            detailHost.addView(label(context.getString(R.string.curve_plan_advice), TaskProductVisualStyle.action),
                LayoutParams(-1, -2).apply { topMargin = dp(12) })
            detailHost.addView(label(advice, TaskProductVisualStyle.body), LayoutParams(-1, -2))
        }
    }

    private fun createStudioCollapsibleSection(title: String): LinearLayout {
        val header = LinearLayout(context).apply {
            tag = "product/curve-library/recipe-plan-toggle"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = style.shape(style.surface, outline = true, radius = 14)
            isClickable = true
            isFocusable = true
            keepOwnBackdropTreatment()
        }
        val titleView = label(title, TaskProductVisualStyle.action, style.ink)
        val toggleHint = label("${context.getString(R.string.studio_expand_plan)}  ▾", TaskProductVisualStyle.auxiliary, style.muted)
        header.addView(titleView, LayoutParams(0, -2, 1f))
        header.addView(toggleHint, LayoutParams(-2, -2).apply { marginStart = dp(8) })
        addView(header, LayoutParams(-1, -2))

        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
        }
        addView(body, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        header.setOnClickListener {
            val nextVisible = body.visibility != View.VISIBLE
            body.visibility = if (nextVisible) View.VISIBLE else View.GONE
            toggleHint.text = if (nextVisible) "${context.getString(R.string.studio_collapse_plan)}  ▴"
            else "${context.getString(R.string.studio_expand_plan)}  ▾"
        }
        return body
    }

    private fun presentSequence(item: CurveLibraryItem, sequence: CurveSequenceDocument) {
        val runs = sequence.buildRuns()
        if (style.studio) {
            val totalWater = runs.sumOf { it.plannedWaterMl }
            val temps = runs.map { it.desiredTemperatureC }
            val tempLabel = if (temps.isEmpty()) "—"
                else if (temps.min() == temps.max()) "${temps.first()} °C"
                else "${temps.min()}–${temps.max()} °C"
            addView(MorandiRecipeHeroView(context, style).apply {
                present(item, "${CurveSequencePresentation.modeLabel(context, sequence)} · ${runs.size} · ${totalWater} mL")
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            addView(StudioSpecStripView(context, style).apply {
                present(listOf(
                    context.getString(R.string.curve_preview_temperature) to tempLabel,
                    context.getString(R.string.curve_plan_total_water) to "$totalWater mL",
                    context.getString(R.string.curve_preview_stages) to runs.size.toString(),
                    context.getString(R.string.curve_plan_title) to CurveSequencePresentation.modeLabel(context, sequence),
                ))
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
            if (runs.isNotEmpty()) {
                val maxWater = runs.maxOf { it.plannedWaterMl }.coerceAtLeast(1).toFloat()
                val minWater = runs.minOf { it.plannedWaterMl }.toFloat()
                val maxTemp = runs.maxOf { it.desiredTemperatureC }.toFloat()
                val minTemp = runs.minOf { it.desiredTemperatureC }.toFloat()
                val bars = runs.map { run ->
                    val frac = when {
                        maxWater > minWater -> 0.34f + 0.58f * ((run.plannedWaterMl - minWater) / (maxWater - minWater))
                        maxTemp > minTemp -> 0.44f + 0.44f * ((run.desiredTemperatureC - minTemp) / (maxTemp - minTemp))
                        else -> 0.68f
                    }
                    StudioStageBarGraphView.BarStage(
                        topLabel = "${run.desiredTemperatureC}°C",
                        fraction = frac,
                        waterLabel = "${run.plannedWaterMl} mL",
                        footLabel = "#${run.index + 1}",
                    )
                }
                addView(StudioStageBarGraphView(context, style).apply { present(bars) },
                    LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
            }
        }
        val seqDetailHost: LinearLayout = if (style.studio) {
            createStudioCollapsibleSection(CurveSequencePresentation.modeLabel(context, sequence))
        } else {
            addView(label(CurveSequencePresentation.modeLabel(context, sequence), TaskProductVisualStyle.section), LayoutParams(-1, -2))
            this
        }
        seqDetailHost.addView(SequenceWaveformView(context, style).apply {
            this.sequence = sequence
        }, LayoutParams(-1, dp(164)).apply { topMargin = dp(8) })

        seqDetailHost.addView(label(context.getString(R.string.sequence_plan_runs_heading, runs.size), TaskProductVisualStyle.section),
            LayoutParams(-1, -2).apply { topMargin = dp(14) })
        runs.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = false }
            seqDetailHost.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(8) })
            pair.forEachIndexed { colIndex, run ->
                val flow = run.parameters.variableFlowLogic
                val color = if (run.maxPressureTenthsBar > CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR) {
                    if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
                } else if (flow) style.flowMetric else style.pressure
                val card = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = if (style.studio) style.shape(style.surface, outline = true, radius = 14)
                    else style.shape(if (dark) if (flow) 0xFF193431.toInt() else 0xFF1D2D40.toInt()
                        else if (flow) 0xFFEAF8F5.toInt() else 0xFFEAF2FE.toInt())
                }
                row.addView(card, LayoutParams(0, -2, 1f).apply { if (colIndex > 0) marginStart = dp(10) })
                card.addView(label(String.format(Locale.ROOT, "#%d  %d °C", run.index + 1, run.desiredTemperatureC),
                    TaskProductVisualStyle.action, color))
                val mainTarget = if (flow) {
                    String.format(Locale.ROOT, "%.1f mL/s", run.parameters.target1 / 10.0)
                } else {
                    String.format(Locale.ROOT, "%.1f bar", run.parameters.target1 / 10.0)
                }
                val restSuffix = if (run.minRestAfterSeconds > 0) " · +${run.minRestAfterSeconds}s" else ""
                card.addView(label("${run.plannedWaterMl} mL · $mainTarget$restSuffix", TaskProductVisualStyle.auxiliary, style.ink),
                    LayoutParams(-1, -2).apply { topMargin = dp(4) })
            }
        }

        style.divider(seqDetailHost, 14, 8)
        seqDetailHost.addView(label(context.getString(R.string.sequence_how_heading), TaskProductVisualStyle.section), LayoutParams(-1, -2))
        seqDetailHost.addView(
            label(CurveSequencePresentation.howItRunsLines(context, sequence).joinToString("\n• ", prefix = "• "), TaskProductVisualStyle.body),
            LayoutParams(-1, -2).apply { topMargin = dp(4) },
        )
        val risky = sequence.hasHighPressureChannelingRisk
        val noticeHost = if (risky) this else seqDetailHost
        noticeHost.addView(label(CurveSequencePresentation.decompressionNotice(context, sequence), TaskProductVisualStyle.auxiliary,
            if (risky) context.getColor(R.color.mobile_danger) else style.muted).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = if (risky) android.graphics.drawable.GradientDrawable().apply {
                setColor(context.getColor(R.color.mobile_warning_surface))
                setStroke(dp(1), context.getColor(R.color.mobile_warning_border))
                cornerRadius = dp(12).toFloat()
            } else style.shape(style.selected, radius = 12)
        }, LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }

    private fun presentAdvanced(item: CurveLibraryItem, advanced: AdvancedCurveProfile) {
        val tempC = item.customDocument?.temperatureC ?: 93
        val finalWeightHg = advanced.finalTargetWeightHundredthsGram
        val targetWeightText = if (finalWeightHg > 0) {
            if (finalWeightHg % 100 == 0) "${finalWeightHg / 100} g"
            else String.format(Locale.ROOT, "%.1f g", finalWeightHg / 100.0)
        } else context.getString(R.string.curve_details_no_weight)
        val cutModeText = when {
            advanced.requiresScale -> context.getString(R.string.advanced_cut_mode_weight)
            advanced.hasSensorTriggers -> context.getString(R.string.advanced_cut_mode_sensor)
            else -> context.getString(R.string.advanced_cut_mode_time_water)
        }
        if (style.studio) {
            val subtitleParts = buildList {
                add(context.getString(R.string.advanced_mode_label))
                add(context.getString(R.string.advanced_app_only_badge))
                if (finalWeightHg > 0) add(targetWeightText)
            }
            addView(MorandiRecipeHeroView(context, style).apply {
                present(item, subtitleParts.joinToString(" · "))
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            addView(StudioSpecStripView(context, style).apply {
                present(listOf(
                    context.getString(R.string.curve_preview_temperature) to "$tempC °C",
                    context.getString(R.string.curve_preview_stages) to "${advanced.stages.size}",
                    context.getString(R.string.advanced_exit_column) to cutModeText,
                    context.getString(R.string.curve_plan_weight) to targetWeightText,
                ))
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
            if (advanced.stages.size > 6) {
                val previewCard = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(8))
                    background = style.shape(style.surface, outline = true, radius = 16)
                    keepOwnBackdropTreatment()
                }
                val canvasPreview = AdvancedCurveCanvasView(context, style).apply {
                    profile = advanced
                    readOnlyPreview = true
                }
                previewCard.addView(canvasPreview, LayoutParams(-1, dp(172)))
                addView(previewCard, LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
            } else {
                val maxTarget = advanced.stages.maxOfOrNull {
                    if (it.action == AdvancedCurveProfile.StageAction.BLOOM) 10 else it.targetTenths
                }?.coerceAtLeast(10)?.toFloat() ?: 90f
                val bars = advanced.stages.mapIndexed { idx, st ->
                    val topLbl = when (st.action) {
                        AdvancedCurveProfile.StageAction.BLOOM -> context.getString(R.string.advanced_action_bloom)
                        AdvancedCurveProfile.StageAction.FLOW -> String.format(Locale.ROOT, "%.1f mL/s", st.targetTenths / 10.0)
                        AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                        AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> String.format(Locale.ROOT, "%.1f bar", st.targetTenths / 10.0)
                    }
                    val exitLbl = when (st.exitType) {
                        AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                            val g = if (st.exitValue % 100 == 0) "${st.exitValue / 100}g"
                            else String.format(Locale.ROOT, "%.1fg", st.exitValue / 100.0)
                            if (idx == advanced.stages.lastIndex) "$g ${context.getString(R.string.advanced_stop_short)}" else g
                        }
                        AdvancedCurveProfile.ExitConditionType.TIME -> "${st.exitValue}s"
                        AdvancedCurveProfile.ExitConditionType.WATER -> amount(st.exitValue)
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
                            "≥${if (st.exitValue % 10 == 0) "${st.exitValue / 10}" else String.format(Locale.ROOT, "%.1f", st.exitValue / 10.0)}bar"
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                            "≤${if (st.exitValue % 10 == 0) "${st.exitValue / 10}" else String.format(Locale.ROOT, "%.1f", st.exitValue / 10.0)}bar"
                        AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
                            "≥${if (st.exitValue % 10 == 0) "${st.exitValue / 10}" else String.format(Locale.ROOT, "%.1f", st.exitValue / 10.0)}mL/s"
                        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                            "≤${if (st.exitValue % 10 == 0) "${st.exitValue / 10}" else String.format(Locale.ROOT, "%.1f", st.exitValue / 10.0)}mL/s"
                    }
                    val frac = if (st.action == AdvancedCurveProfile.StageAction.BLOOM) 0.28f
                    else (st.targetTenths / maxTarget).coerceIn(0.22f, 1f)
                    StudioStageBarGraphView.BarStage(
                        topLabel = topLbl,
                        fraction = frac,
                        waterLabel = exitLbl,
                        footLabel = String.format(Locale.ROOT, "#%02d", idx + 1),
                        isBloom = st.action == AdvancedCurveProfile.StageAction.BLOOM,
                    )
                }
                addView(StudioStageBarGraphView(context, style).apply { present(bars) },
                    LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
            }
        }
        val detailHost: LinearLayout = if (style.studio) {
            createStudioCollapsibleSection(context.getString(R.string.curve_plan_title))
        } else {
            addView(label(context.getString(R.string.curve_plan_title), TaskProductVisualStyle.section), LayoutParams(-1, -2))
            this
        }
        advanced.stages.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; isBaselineAligned = false }
            detailHost.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(8) })
            pair.forEachIndexed { colIndex, st ->
                val index = rowIndex * 2 + colIndex
                val color = when (st.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
                    AdvancedCurveProfile.StageAction.FLOW -> style.flowMetric
                    AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> style.pressure
                }
                val actionText = context.getString(when (st.action) {
                    AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT -> R.string.advanced_action_pressure_const
                    AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> R.string.advanced_action_pressure_follow
                    AdvancedCurveProfile.StageAction.FLOW -> R.string.advanced_action_flow
                    AdvancedCurveProfile.StageAction.BLOOM -> R.string.advanced_action_bloom
                })
                val card = LinearLayout(context).apply {
                    orientation = VERTICAL; tag = "product/curve-library/stage/${index + 1}"
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = if (style.studio) style.shape(style.surface, outline = true, radius = 14)
                    else style.shape(style.selected, radius = 12)
                }
                row.addView(card, LayoutParams(0, -2, 1f).apply { if (colIndex > 0) marginStart = dp(10) })
                card.addView(label(String.format(Locale.ROOT, "%02d  %s", index + 1, actionText),
                    TaskProductVisualStyle.action, color))
                // Align Classic & Studio Bloom stage cards: display soak duration prominently instead of fake 0.0 bar.
                val valueStr = when (st.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> st.exitValue.toString()
                    else -> String.format(Locale.ROOT, "%.1f", st.targetTenths / 10.0)
                }
                val unitStr = when (st.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> "s"
                    AdvancedCurveProfile.StageAction.FLOW -> "mL/s"
                    else -> "bar"
                }
                val valueRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.BOTTOM }
                card.addView(valueRow, LayoutParams(-1, -2).apply { topMargin = dp(6) })
                valueRow.addView(label(valueStr, TaskProductVisualStyle.Type(28, 700, 36), style.ink))
                valueRow.addView(label(unitStr, TaskProductVisualStyle.auxiliary, color),
                    LayoutParams(-2, -2).apply { marginStart = dp(6) })
                fun formatCond(type: AdvancedCurveProfile.ExitConditionType, value: Int): String = when (type) {
                    AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                        val g = if (value % 100 == 0) "${value / 100} g"
                        else String.format(Locale.ROOT, "%.1f g", value / 100.0)
                        if (index == advanced.stages.lastIndex) context.getString(R.string.advanced_exit_weight_stop, g)
                        else context.getString(R.string.advanced_exit_weight_cut, g)
                    }
                    AdvancedCurveProfile.ExitConditionType.TIME -> context.getString(R.string.advanced_exit_time_cut, value)
                    AdvancedCurveProfile.ExitConditionType.WATER -> context.getString(R.string.advanced_exit_water_cut, amount(value))
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
                        context.getString(R.string.advanced_exit_pressure_over_cut, CurveDraftNumber.format(value, 1))
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                        context.getString(R.string.advanced_exit_pressure_under_cut, CurveDraftNumber.format(value, 1))
                    AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
                        context.getString(R.string.advanced_exit_flow_over_cut, CurveDraftNumber.format(value, 1))
                    AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                        context.getString(R.string.advanced_exit_flow_under_cut, CurveDraftNumber.format(value, 1))
                }
                val exitDesc = if (st.action == AdvancedCurveProfile.StageAction.BLOOM) {
                    context.getString(R.string.advanced_bloom_range_tag)
                } else {
                    buildString {
                        append(formatCond(st.exitType, st.exitValue))
                        st.secondaryExitCondition?.let { sec ->
                            append(" ").append(context.getString(R.string.advanced_or_short)).append(" ")
                            append(formatCond(sec.type, sec.value))
                        }
                    }
                }
                card.addView(label(exitDesc, TaskProductVisualStyle.auxiliary, style.ink),
                    LayoutParams(-1, -2).apply { topMargin = dp(6) })
                if (st.exitType.needsSafetyGuard) {
                    card.addView(
                        label(
                            context.getString(
                                R.string.advanced_safety_summary_inline,
                                advanced.effectiveSafetyTimeoutSeconds(index),
                                advanced.effectiveSafetyWaterMl(index),
                            ),
                            TaskProductVisualStyle.Type(11, 400, 16),
                            style.muted,
                        ),
                        LayoutParams(-1, -2).apply { topMargin = dp(2) },
                    )
                }
            }
        }
    }
}
