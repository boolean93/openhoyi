package io.openhoyi.mobile

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * Dual-viewport Studio editor for Weight-First Advanced Curves (1-20 stages, matching Decent).
 *
 * - Tablet Landscape (wideLandscape): Template strip + left/right split (1.38 : 1):
 *   Left = interactive canvas + smooth horizontally scrollable 1..20 stage cards (+ add button).
 *   Right = focused single-stage card (action segmented control, target stepper, exit condition pills,
 *   monotonic weight guard, collapsible silent safety limits).
 * - Phone Portrait: Compact single-line meta bar (global temp + target weight + App-only info) +
 *   template quick strip + compact canvas + scrollable stage pills + focused single-stage card.
 */
internal class AdvancedCurveEditorPane(
    private val activity: ThemedActivity,
    private val style: TaskProductVisualStyle,
    private val wideLandscape: Boolean,
    private val onProfileChanged: (AdvancedCurveProfile, Int) -> Unit,
    private val onTemplateSelected: (AdvancedCurveCatalog.TemplateSpec) -> Unit,
) : LinearLayout(activity) {
    private fun dp(v: Int) = style.dp(v)
    private val dark = HoyiUi.dark(activity)
    private val bloomColor = if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()

    var profile: AdvancedCurveProfile = AdvancedCurveCatalog.templates().first().profile
        private set
    var temperatureC: Int = 93
        private set
    var selectedStageIndex: Int = 0
        private set
    private var safetyExpanded = false

    private val canvasView = AdvancedCurveCanvasView(activity, style).apply {
        tag = "product/form/curve-editor/advanced-canvas"
    }
    val categorySlot = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    private val globalTempPill: Button
    private val globalTargetBadge: TextView
    private val templatesPill: Button
    private val appOnlyBadge: Button
    private val stageCountLabel: TextView
    private val stageStripScroll: HorizontalScrollView
    private val stageStripRow: LinearLayout

    // Focused stage editor views
    private val stageHeading: TextView
    private val stageDeleteBtn: Button
    private val actionButtons = linkedMapOf<AdvancedCurveProfile.StageAction, Button>()
    private val targetSection: LinearLayout
    private val targetLabel: TextView
    private val targetValueBtn: Button
    private val targetMinusBtn: Button
    private val targetPlusBtn: Button
    private val bloomInfoBox: TextView
    private val exitConditionHeading: TextView
    private val exitButtons = linkedMapOf<AdvancedCurveProfile.ExitConditionType, Button>()
    private val exitValueSection: LinearLayout
    private val exitValueLabel: TextView
    private val exitValueBtn: Button
    private val exitMinusBtn: Button
    private val exitPlusBtn: Button
    private val exitHintText: TextView
    private val safetyToggleBtn: Button
    private val safetyDrawer: LinearLayout
    private val safetyTimeoutValue: TextView
    private val safetyWaterValue: TextView
    private val safetyResetBtn: Button

    init {
        orientation = VERTICAL
        tag = "product/form/curve-editor/advanced-pane"

        // 1. Single Horizontally-Scrollable Unified Meta & Tools Pill Strip
        // [Category (portrait only)] [Temp 93°C ▾] [Target 36g (neutral read-only pill)] [Templates ▾] [App Only ⓘ]
        val metaScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            tag = "product/form/curve-editor/advanced-meta-strip"
        }
        val metaBar = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        globalTempPill = chipButton(
            tagName = "product/form/curve-editor/advanced-temp",
            textColor = style.ink,
            fill = style.surface,
            outlined = true,
        ) { openGlobalTemperatureDialog() }

        // Designer spec: neutral read-only capsule matching Temp & App-only material/baseline (no green text, no dropdown arrow)
        globalTargetBadge = TextView(activity).apply {
            tag = "product/form/curve-editor/advanced-target-pill"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.ink)
            fontFeatureSettings = "tnum"
            minHeight = dp(34); minimumHeight = dp(34)
            background = style.shape(style.surface, outline = true, radius = 999)
            OpticalTextCentering.centerPillButton(this, dp(12), dp(6), dp(12), dp(6))
        }

        templatesPill = chipButton(
            tagName = "product/form/curve-editor/advanced-templates",
            textColor = style.ink,
            fill = style.surface,
            outlined = true,
        ) { openTemplatePickerDialog() }
        templatesPill.text = activity.getString(R.string.advanced_templates_pill)

        appOnlyBadge = chipButton(
            tagName = "product/form/curve-editor/advanced-app-only",
            textColor = style.muted,
            fill = style.surface,
            outlined = true,
        ) { showAppOnlyExplainDialog() }
        appOnlyBadge.text = "${activity.getString(R.string.advanced_app_only_badge)} ⓘ"

        metaBar.addView(categorySlot, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        metaBar.addView(globalTempPill, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        metaBar.addView(globalTargetBadge, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        metaBar.addView(templatesPill, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        metaBar.addView(appOnlyBadge, LayoutParams(-2, -2))
        metaScroll.addView(metaBar)
        addView(metaScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // 2. Canvas card + 1..20 horizontal scrollable stage strip
        val leftCard = cardContainer()
        val canvasHeader = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stageCountLabel = style.text("", TaskProductVisualStyle.Type(12, 550, 18))
        val dragHint = style.text(
            activity.getString(R.string.advanced_canvas_drag_hint),
            TaskProductVisualStyle.Type(11, 400, 16),
            secondary = true,
        )
        canvasHeader.addView(stageCountLabel, LayoutParams(0, -2, 1f))
        canvasHeader.addView(dragHint, LayoutParams(-2, -2))
        leftCard.addView(canvasHeader, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        if (wideLandscape) {
            leftCard.addView(canvasView, LayoutParams(-1, 0, 1f))
        } else {
            leftCard.addView(canvasView, LayoutParams(-1, dp(172)))
        }

        stageStripRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "product/form/curve-editor/advanced-stage-strip"
        }
        stageStripScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(stageStripRow)
        }
        leftCard.addView(stageStripScroll, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // 3. Focused Single-Stage Editor Card
        val rightCard = cardContainer()
        val stageTitleRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stageHeading = style.text("", TaskProductVisualStyle.Type(15, 700, 22), "product/form/curve-editor/advanced-stage-heading")
        stageDeleteBtn = chipButton(
            tagName = "product/form/curve-editor/advanced-stage-delete",
            textColor = activity.getColor(R.color.mobile_danger),
            fill = Color.TRANSPARENT,
            outlined = false,
        ) { removeSelectedStage() }
        stageDeleteBtn.text = activity.getString(R.string.curve_editor_delete_stage)
        stageTitleRow.addView(stageHeading, LayoutParams(0, -2, 1f))
        stageTitleRow.addView(stageDeleteBtn, LayoutParams(-2, -2))
        rightCard.addView(stageTitleRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Action 4-way selector
        rightCard.addView(
            style.text(activity.getString(R.string.advanced_stage_action_label), TaskProductVisualStyle.Type(11, 500, 16), secondary = true),
            LayoutParams(-1, -2).apply { bottomMargin = dp(4) },
        )
        val actionRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val actionItems = listOf(
            AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT to R.string.advanced_action_pressure_const,
            AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW to R.string.advanced_action_pressure_follow,
            AdvancedCurveProfile.StageAction.FLOW to R.string.advanced_action_flow,
            AdvancedCurveProfile.StageAction.BLOOM to R.string.advanced_action_bloom,
        )
        actionItems.forEachIndexed { idx, (action, labelRes) ->
            val btn = segmentButton(
                tagName = "product/form/curve-editor/action-${action.name.lowercase(Locale.ROOT)}",
                label = activity.getString(labelRes),
            ) { changeStageAction(action) }
            actionButtons[action] = btn
            actionRow.addView(btn, LayoutParams(0, -2, 1f).apply { if (idx > 0) marginStart = dp(4) })
        }
        rightCard.addView(actionRow, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Target stepper section (hidden for BLOOM)
        targetSection = LinearLayout(activity).apply { orientation = VERTICAL }
        targetLabel = style.text("", TaskProductVisualStyle.Type(11, 500, 16), secondary = true)
        targetSection.addView(targetLabel, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        val targetRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        targetMinusBtn = circleStepButton("−", R.string.curve_editor_step_minus) { stepStageTarget(-1) }
        targetValueBtn = valueTapButton("product/form/curve-editor/advanced-target-value") { openTargetInputDialog() }
        targetPlusBtn = circleStepButton("+", R.string.curve_editor_step_plus) { stepStageTarget(1) }
        targetRow.addView(targetMinusBtn, LayoutParams(dp(48), dp(48)))
        targetRow.addView(targetValueBtn, LayoutParams(0, -2, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        targetRow.addView(targetPlusBtn, LayoutParams(dp(48), dp(48)))
        targetSection.addView(targetRow, LayoutParams(-1, -2))
        rightCard.addView(targetSection, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Bloom info box (shown only for BLOOM)
        bloomInfoBox = style.text(
            activity.getString(R.string.advanced_bloom_info),
            TaskProductVisualStyle.Type(12, 400, 18),
        ).apply {
            setTextColor(bloomColor)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(if (dark) 0x26F59E0B else 0x1AD97706)
                setStroke(dp(1), bloomColor)
                cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
        }
        rightCard.addView(bloomInfoBox, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Exit condition 3-way selector
        exitConditionHeading = style.text(
            activity.getString(R.string.advanced_exit_condition_label),
            TaskProductVisualStyle.Type(11, 500, 16),
            secondary = true,
        )
        rightCard.addView(exitConditionHeading, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        val exitRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exitItems = listOf(
            AdvancedCurveProfile.ExitConditionType.WEIGHT to R.string.advanced_exit_weight,
            AdvancedCurveProfile.ExitConditionType.TIME to R.string.advanced_exit_time,
            AdvancedCurveProfile.ExitConditionType.WATER to R.string.advanced_exit_water,
        )
        exitItems.forEachIndexed { idx, (type, labelRes) ->
            val btn = segmentButton(
                tagName = "product/form/curve-editor/exit-${type.name.lowercase(Locale.ROOT)}",
                label = activity.getString(labelRes),
            ) { changeExitType(type) }
            exitButtons[type] = btn
            exitRow.addView(btn, LayoutParams(0, -2, 1f).apply { if (idx > 0) marginStart = dp(4) })
        }
        rightCard.addView(exitRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Exit value stepper
        exitValueSection = LinearLayout(activity).apply { orientation = VERTICAL }
        exitValueLabel = style.text("", TaskProductVisualStyle.Type(11, 500, 16), secondary = true)
        exitValueSection.addView(exitValueLabel, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        val exitValRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        exitMinusBtn = circleStepButton("−", R.string.curve_editor_step_minus) { stepExitValue(-1) }
        exitValueBtn = valueTapButton("product/form/curve-editor/advanced-exit-value") { openExitValueInputDialog() }
        exitPlusBtn = circleStepButton("+", R.string.curve_editor_step_plus) { stepExitValue(1) }
        exitValRow.addView(exitMinusBtn, LayoutParams(dp(48), dp(48)))
        exitValRow.addView(exitValueBtn, LayoutParams(0, -2, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        exitValRow.addView(exitPlusBtn, LayoutParams(dp(48), dp(48)))
        exitValueSection.addView(exitValRow, LayoutParams(-1, -2))
        exitHintText = style.text("", TaskProductVisualStyle.Type(11, 400, 16), secondary = true).apply {
            setPadding(0, dp(4), 0, 0)
        }
        exitValueSection.addView(exitHintText, LayoutParams(-1, -2))
        rightCard.addView(exitValueSection, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Collapsible silent safety guard row
        safetyToggleBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-safety-toggle"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            includeFontPadding = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 400)
            setTextColor(style.muted)
            background = null
            minHeight = dp(48); minimumHeight = dp(48)
            setPadding(dp(2), dp(6), dp(2), dp(6))
            setOnClickListener {
                safetyExpanded = !safetyExpanded
                renderSafetyRow()
            }
        }
        rightCard.addView(safetyToggleBtn, LayoutParams(-1, -2))

        safetyDrawer = LinearLayout(activity).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = style.shape(style.page, outline = true, radius = 10)
        }
        safetyTimeoutValue = style.text("", TaskProductVisualStyle.Type(13, 700, 18)).apply { fontFeatureSettings = "tnum" }
        safetyWaterValue = style.text("", TaskProductVisualStyle.Type(13, 700, 18)).apply { fontFeatureSettings = "tnum" }
        safetyDrawer.addView(
            safetyStepperRow(activity.getString(R.string.advanced_safety_timeout_label), safetyTimeoutValue,
                onMinus = { stepSafetyTimeout(-5) }, onPlus = { stepSafetyTimeout(5) }),
            LayoutParams(-1, -2).apply { bottomMargin = dp(6) },
        )
        safetyDrawer.addView(
            safetyStepperRow(activity.getString(R.string.advanced_safety_water_label), safetyWaterValue,
                onMinus = { stepSafetyWater(-10) }, onPlus = { stepSafetyWater(10) }),
            LayoutParams(-1, -2).apply { bottomMargin = dp(4) },
        )
        safetyResetBtn = chipButton(
            tagName = "product/form/curve-editor/advanced-safety-reset",
            textColor = style.accent,
            fill = Color.TRANSPARENT,
            outlined = false,
        ) { resetStageSafety() }
        safetyResetBtn.text = activity.getString(R.string.advanced_safety_reset_auto)
        safetyDrawer.addView(safetyResetBtn, LayoutParams(-2, -2))
        rightCard.addView(safetyDrawer, LayoutParams(-1, -2))

        // Assemble dual-viewport workspace
        if (wideLandscape) {
            val split = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                isBaselineAligned = false
            }
            split.addView(leftCard, LayoutParams(0, -1, 1.38f).apply { marginEnd = dp(10) })
            val rightScroll = ScrollView(activity).apply {
                isFillViewport = true
                addView(rightCard, android.widget.FrameLayout.LayoutParams(-1, -2))
            }
            split.addView(rightScroll, LayoutParams(0, -1, 1.0f))
            addView(split, LayoutParams(-1, 0, 1f))
        } else {
            val portraitScroll = ScrollView(activity).apply {
                isFillViewport = false
                val col = LinearLayout(activity).apply {
                    orientation = VERTICAL
                    addView(leftCard, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
                    addView(rightCard, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
                }
                addView(col, android.widget.FrameLayout.LayoutParams(-1, -2))
            }
            addView(portraitScroll, LayoutParams(-1, 0, 1f))
        }

        // Canvas interaction callbacks
        canvasView.onStageTapped = { idx ->
            selectStage(idx, scrollStrip = true)
        }
        canvasView.onStageTargetDragged = { idx, newTargetTenths ->
            updateStage(idx) { it.copy(targetTenths = newTargetTenths) }
        }
    }

    fun bind(nextProfile: AdvancedCurveProfile, nextTemperatureC: Int, stageIndex: Int = selectedStageIndex) {
        profile = nextProfile
        temperatureC = nextTemperatureC.coerceIn(75, 105)
        selectedStageIndex = stageIndex.coerceIn(0, (nextProfile.stages.size - 1).coerceAtLeast(0))
        renderAll(scrollStrip = false)
    }

    fun selectStage(index: Int, scrollStrip: Boolean = true) {
        val bounded = index.coerceIn(0, (profile.stages.size - 1).coerceAtLeast(0))
        selectedStageIndex = bounded
        safetyExpanded = false
        renderAll(scrollStrip = scrollStrip)
    }

    private fun commitProfile(
        next: AdvancedCurveProfile,
        nextTemperatureC: Int = temperatureC,
        scrollStrip: Boolean = false,
    ) {
        profile = next
        temperatureC = nextTemperatureC.coerceIn(75, 105)
        selectedStageIndex = selectedStageIndex.coerceIn(0, (next.stages.size - 1).coerceAtLeast(0))
        renderAll(scrollStrip = scrollStrip)
        onProfileChanged(next, temperatureC)
    }

    private fun updateStage(index: Int, transform: (AdvancedCurveProfile.Stage) -> AdvancedCurveProfile.Stage) {
        if (index !in profile.stages.indices) return
        val updated = profile.stages.toMutableList()
        updated[index] = transform(updated[index])
        // Enforce monotonic increasing cumulative weights across stages whenever a weight changes
        val normalized = enforceMonotonicWeights(updated)
        commitProfile(profile.copy(stages = normalized))
    }

    private fun enforceMonotonicWeights(stages: List<AdvancedCurveProfile.Stage>): List<AdvancedCurveProfile.Stage> {
        var prevWeight = 0
        return stages.map { st ->
            if (st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT) {
                val safe = ((st.exitValue + 5) / 10 * 10)
                    .coerceAtLeast(prevWeight + 50)
                    .coerceAtMost(AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
                prevWeight = safe
                if (safe != st.exitValue) st.copy(exitValue = safe) else st
            } else st
        }
    }

    private fun minAllowedWeightFor(index: Int): Int {
        val prev = profile.stages.take(index)
            .filter { it.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT }
            .maxOfOrNull { it.exitValue } ?: 0
        return (prev + 50).coerceAtLeast(50)
    }

    private fun changeStageAction(action: AdvancedCurveProfile.StageAction) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == action) return
        updateStage(selectedStageIndex) { cur ->
            val nextTarget = when (action) {
                AdvancedCurveProfile.StageAction.BLOOM -> 0
                AdvancedCurveProfile.StageAction.FLOW -> if (cur.action.isFlow) cur.targetTenths else 22
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> if (cur.action.isPressure) cur.targetTenths else 90
            }
            val nextExitType = if (action == AdvancedCurveProfile.StageAction.BLOOM) {
                AdvancedCurveProfile.ExitConditionType.TIME
            } else cur.exitType
            val nextExitValue = if (action == AdvancedCurveProfile.StageAction.BLOOM && cur.exitType != AdvancedCurveProfile.ExitConditionType.TIME) {
                12
            } else cur.exitValue
            cur.copy(action = action, targetTenths = nextTarget, exitType = nextExitType, exitValue = nextExitValue)
        }
    }

    private fun changeExitType(type: AdvancedCurveProfile.ExitConditionType) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == AdvancedCurveProfile.StageAction.BLOOM && type != AdvancedCurveProfile.ExitConditionType.TIME) return
        if (st.exitType == type) return
        updateStage(selectedStageIndex) { cur ->
            val defaultVal = when (type) {
                AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                    val minW = minAllowedWeightFor(selectedStageIndex)
                    val isLast = selectedStageIndex == profile.stages.lastIndex
                    if (isLast) maxOf(minW, 3600) else maxOf(minW, if (selectedStageIndex == 0) 150 else minW + 600)
                }
                AdvancedCurveProfile.ExitConditionType.TIME -> if (cur.action == AdvancedCurveProfile.StageAction.BLOOM) 12 else 10
                AdvancedCurveProfile.ExitConditionType.WATER -> 250
            }
            cur.copy(exitType = type, exitValue = defaultVal)
        }
    }

    private fun stepStageTarget(direction: Int) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == AdvancedCurveProfile.StageAction.BLOOM) return
        val step = if (st.action == AdvancedCurveProfile.StageAction.FLOW) 2 else 5
        val range = if (st.action == AdvancedCurveProfile.StageAction.FLOW) 10..100 else 10..120
        val next = (st.targetTenths + direction * step).coerceIn(range.first, range.last)
        updateStage(selectedStageIndex) { it.copy(targetTenths = next) }
    }

    private fun stepExitValue(direction: Int) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val next = when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                val step = if (st.exitValue < 500) 50 else 100
                (st.exitValue + direction * step).coerceIn(minAllowedWeightFor(selectedStageIndex), AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
            }
            AdvancedCurveProfile.ExitConditionType.TIME -> {
                (st.exitValue + direction * 1).coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC)
            }
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                (st.exitValue + direction * 50).coerceIn(AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS, AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS)
            }
        }
        updateStage(selectedStageIndex) { it.copy(exitValue = next) }
    }

    private fun stepSafetyTimeout(deltaSec: Int) {
        if (selectedStageIndex !in profile.stages.indices) return
        val current = profile.effectiveSafetyTimeoutSeconds(selectedStageIndex)
        val next = (current + deltaSec).coerceIn(AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC, AdvancedCurveProfile.MAX_SAFETY_TIMEOUT_SEC)
        updateStage(selectedStageIndex) { it.copy(safetyTimeoutSeconds = next) }
    }

    private fun stepSafetyWater(deltaMl: Int) {
        if (selectedStageIndex !in profile.stages.indices) return
        val current = profile.effectiveSafetyWaterMl(selectedStageIndex)
        val next = (current + deltaMl).coerceIn(AdvancedCurveProfile.MIN_SAFETY_WATER_ML, AdvancedCurveProfile.MAX_SAFETY_WATER_ML)
        updateStage(selectedStageIndex) { it.copy(safetyWaterMl = next) }
    }

    private fun resetStageSafety() {
        updateStage(selectedStageIndex) {
            it.copy(safetyTimeoutSeconds = null, safetyWaterMl = null)
        }
    }

    private fun addStage() {
        if (profile.stages.size >= AdvancedCurveProfile.MAX_STAGES) return
        val prev = profile.stages.last()
        val prevWeight = profile.stages
            .filter { it.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT }
            .maxOfOrNull { it.exitValue } ?: 0
        val newStage = if (prevWeight > 0) {
            AdvancedCurveProfile.Stage(
                action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                targetTenths = if (prev.action.isPressure) (prev.targetTenths - 15).coerceIn(30, 90) else 60,
                exitType = AdvancedCurveProfile.ExitConditionType.WEIGHT,
                exitValue = (prevWeight + 600).coerceAtMost(AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG),
            )
        } else {
            AdvancedCurveProfile.Stage(
                action = AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                targetTenths = 60,
                exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                exitValue = 12,
            )
        }
        val nextStages = profile.stages + newStage
        selectedStageIndex = nextStages.lastIndex
        safetyExpanded = false
        commitProfile(profile.copy(stages = nextStages), scrollStrip = true)
    }

    private fun removeSelectedStage() {
        if (profile.stages.size <= 1) return
        val next = profile.stages.toMutableList().also { it.removeAt(selectedStageIndex) }
        selectedStageIndex = selectedStageIndex.coerceAtMost(next.lastIndex)
        safetyExpanded = false
        commitProfile(profile.copy(stages = next), scrollStrip = true)
    }

    private fun openGlobalTemperatureDialog() {
        var temp = temperatureC
        val box = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val valView = style.text("$temp °C", TaskProductVisualStyle.Type(28, 700, 36)).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        val note = style.text(activity.getString(R.string.advanced_global_temp_note), TaskProductVisualStyle.Type(12, 400, 18), secondary = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }
        val row = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun stepBtn(lbl: String, delta: Int) = Button(activity).apply {
            text = lbl
            style.button(this)
            minHeight = dp(48); minimumHeight = dp(48)
            minWidth = dp(56); minimumWidth = dp(56)
            setOnClickListener {
                temp = (temp + delta).coerceIn(75, 105)
                valView.text = "$temp °C"
            }
        }
        row.addView(stepBtn("-5", -5), LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        row.addView(stepBtn("-1", -1), LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        row.addView(stepBtn("+1", 1), LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        row.addView(stepBtn("+5", 5), LayoutParams(-2, -2))
        box.addView(valView, LayoutParams(-1, -2))
        box.addView(note, LayoutParams(-1, -2))
        box.addView(row, LayoutParams(-1, -2))

        AppDialog.show(
            AlertDialog.Builder(activity)
                .setTitle(R.string.advanced_global_temp_title)
                .setView(box)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    if (temp != temperatureC) {
                        commitProfile(profile, nextTemperatureC = temp)
                    }
                }
                .setNegativeButton(R.string.machine_settings_cancel, null)
                .create(),
        )
    }

    private fun openTargetInputDialog() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == AdvancedCurveProfile.StageAction.BLOOM) return
        val isFlow = st.action == AdvancedCurveProfile.StageAction.FLOW
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            setText(CurveDraftNumber.format(st.targetTenths, 1))
            setSelectAllOnFocus(true)
        }
        val wrap = LinearLayout(activity).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LayoutParams(-1, -2))
        }
        AppDialog.show(
            AlertDialog.Builder(activity)
                .setTitle(if (isFlow) R.string.curve_editor_target_flow else R.string.curve_editor_target_pressure)
                .setView(wrap)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val parsed = runCatching { CurveDraftNumber.parse(input.text.toString(), 1) }.getOrNull() ?: return@setPositiveButton
                    val range = if (isFlow) 10..100 else 10..120
                    updateStage(selectedStageIndex) { it.copy(targetTenths = parsed.coerceIn(range.first, range.last)) }
                }
                .setNegativeButton(R.string.machine_settings_cancel, null)
                .create(),
        )
    }

    private fun openExitValueInputDialog() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val scale = when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> 2
            AdvancedCurveProfile.ExitConditionType.TIME -> 0
            AdvancedCurveProfile.ExitConditionType.WATER -> 1
        }
        val input = EditText(activity).apply {
            inputType = if (scale == 0) InputType.TYPE_CLASS_NUMBER
            else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            setText(if (scale == 0) st.exitValue.toString() else CurveDraftNumber.format(st.exitValue, scale))
            setSelectAllOnFocus(true)
        }
        val wrap = LinearLayout(activity).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LayoutParams(-1, -2))
        }
        AppDialog.show(
            AlertDialog.Builder(activity)
                .setTitle(when (st.exitType) {
                    AdvancedCurveProfile.ExitConditionType.WEIGHT -> R.string.advanced_exit_weight
                    AdvancedCurveProfile.ExitConditionType.TIME -> R.string.advanced_exit_time
                    AdvancedCurveProfile.ExitConditionType.WATER -> R.string.advanced_exit_water
                })
                .setView(wrap)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val parsed = runCatching { CurveDraftNumber.parse(input.text.toString(), scale) }.getOrNull() ?: return@setPositiveButton
                    val clamped = when (st.exitType) {
                        AdvancedCurveProfile.ExitConditionType.WEIGHT -> ((parsed + 5) / 10 * 10).coerceIn(minAllowedWeightFor(selectedStageIndex), AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
                        AdvancedCurveProfile.ExitConditionType.TIME -> parsed.coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC)
                        AdvancedCurveProfile.ExitConditionType.WATER -> ((parsed + 5) / 10 * 10).coerceIn(AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS, AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS)
                    }
                    updateStage(selectedStageIndex) { it.copy(exitValue = clamped) }
                }
                .setNegativeButton(R.string.machine_settings_cancel, null)
                .create(),
        )
    }

    private fun openTemplatePickerDialog() {
        val templates = AdvancedCurveCatalog.templates()
        val labels = templates.map { spec ->
            val targetStr = if (spec.profile.finalTargetWeightHundredthsGram > 0) {
                formatGrams(spec.profile.finalTargetWeightHundredthsGram)
            } else "${spec.profile.totalSafetyWaterBudgetMl}mL"
            "${activity.getString(spec.nameRes)} · ${spec.temperatureC}°C · $targetStr"
        }
        AppDialog.choices(activity, activity.getString(R.string.advanced_templates_dialog_title), labels) { idx ->
            val spec = templates.getOrNull(idx) ?: return@choices
            if (profile.stages.isNotEmpty() && profile != spec.profile) {
                AppDialog.show(
                    AlertDialog.Builder(activity)
                        .setTitle(R.string.advanced_templates_replace_title)
                        .setMessage(activity.getString(R.string.advanced_templates_replace_message, activity.getString(spec.nameRes)))
                        .setNegativeButton(R.string.machine_settings_cancel, null)
                        .setPositiveButton(R.string.advanced_templates_replace_confirm) { _, _ ->
                            onTemplateSelected(spec)
                        }
                        .create(),
                )
            } else {
                onTemplateSelected(spec)
            }
        }
    }

    private fun showAppOnlyExplainDialog() {
        AppDialog.show(
            AlertDialog.Builder(activity)
                .setTitle(R.string.advanced_app_only_explain_title)
                .setMessage(R.string.advanced_app_only_explain_body)
                .setPositiveButton(android.R.string.ok, null)
                .create(),
        )
    }

    private fun renderAll(scrollStrip: Boolean) {
        canvasView.profile = profile
        canvasView.selectedStageIndex = selectedStageIndex

        globalTempPill.text = activity.getString(R.string.advanced_global_temp_pill, temperatureC)
        val lastStage = profile.stages.lastOrNull()
        val finalTargetText = when (lastStage?.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> formatGrams(lastStage.exitValue)
            AdvancedCurveProfile.ExitConditionType.TIME -> "${lastStage.exitValue}s"
            AdvancedCurveProfile.ExitConditionType.WATER ->
                if (lastStage.exitValue % 10 == 0) "${lastStage.exitValue / 10}mL"
                else String.format(Locale.ROOT, "%.1fmL", lastStage.exitValue / 10.0)
            null -> ""
        }
        globalTargetBadge.text = if (finalTargetText.isNotEmpty()) {
            activity.getString(R.string.advanced_global_target_badge, finalTargetText)
        } else {
            activity.getString(R.string.advanced_global_no_weight_badge)
        }
        stageCountLabel.text = activity.getString(
            R.string.advanced_stage_counter,
            profile.stages.size,
            AdvancedCurveProfile.MAX_STAGES,
        )

        renderStageStrip(scrollStrip)
        renderFocusedStageCard()
    }

    private fun renderStageStrip(scrollToSelected: Boolean) {
        stageStripRow.removeAllViews()
        var selectedView: View? = null
        profile.stages.forEachIndexed { idx, st ->
            val active = idx == selectedStageIndex
            val card = LinearLayout(activity).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                tag = "product/form/curve-editor/advanced-stage-pill-$idx"
                isClickable = true
                isFocusable = true
                minimumWidth = dp(68)
                minimumHeight = dp(48)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = if (active) style.shape(style.accent, outline = false, radius = 12)
                else style.shape(style.page, outline = true, radius = 12)
                setOnClickListener { selectStage(idx, scrollStrip = true) }
            }
            val topTxt = style.text(
                "#${idx + 1} · " + when (st.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> activity.getString(R.string.advanced_action_bloom)
                    AdvancedCurveProfile.StageAction.FLOW -> String.format(Locale.ROOT, "%.1f mL/s", st.targetTenths / 10.0)
                    AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> String.format(Locale.ROOT, "%.1f bar", st.targetTenths / 10.0)
                },
                TaskProductVisualStyle.Type(11, if (active) 700 else 550, 15),
            ).apply {
                setTextColor(if (active) style.onAccent else style.ink)
                maxLines = 1
                fontFeatureSettings = "tnum"
            }
            val bottomTxt = style.text(
                formatExitBadge(st, idx),
                TaskProductVisualStyle.Type(10, 400, 14),
            ).apply {
                setTextColor(if (active) style.onAccent else style.muted)
                maxLines = 1
                fontFeatureSettings = "tnum"
            }
            card.addView(topTxt, LayoutParams(-2, -2))
            card.addView(bottomTxt, LayoutParams(-2, -2).apply { topMargin = dp(2) })
            stageStripRow.addView(card, LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(6) })
            if (active) selectedView = card
        }

        if (profile.stages.size < AdvancedCurveProfile.MAX_STAGES) {
            val addBtn = Button(activity).apply {
                tag = "product/form/curve-editor/advanced-stage-add"
                text = activity.getString(R.string.advanced_add_stage_short)
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = TaskTypography.face(activity, 550)
                setTextColor(style.accent)
                minimumWidth = dp(62); minWidth = dp(62)
                minimumHeight = dp(48); minHeight = dp(48)
                background = GradientDrawable().apply {
                    setColor(style.surface)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), style.border, dp(4).toFloat(), dp(3).toFloat())
                }
                OpticalTextCentering.centerPillButton(this, dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { addStage() }
            }
            stageStripRow.addView(addBtn, LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }

        if (scrollToSelected && selectedView != null) {
            val target = selectedView!!
            stageStripScroll.post {
                val targetX = (target.left - dp(24)).coerceAtLeast(0)
                stageStripScroll.smoothScrollTo(targetX, 0)
            }
        }
    }

    private fun renderFocusedStageCard() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val isLast = selectedStageIndex == profile.stages.lastIndex
        stageHeading.text = activity.getString(
            R.string.advanced_stage_card_title,
            selectedStageIndex + 1,
            profile.stages.size,
        )
        stageDeleteBtn.visibility = if (profile.stages.size > 1) View.VISIBLE else View.GONE

        // Action pills
        actionButtons.forEach { (action, btn) ->
            val selected = action == st.action
            btn.setTextColor(if (selected) style.onAccent else style.ink)
            btn.background = style.shape(if (selected) style.accent else style.page, outline = !selected, radius = 10)
        }

        // Target vs Bloom info
        val isBloom = st.action == AdvancedCurveProfile.StageAction.BLOOM
        targetSection.visibility = if (isBloom) View.GONE else View.VISIBLE
        bloomInfoBox.visibility = if (isBloom) View.VISIBLE else View.GONE
        if (!isBloom) {
            val isFlow = st.action == AdvancedCurveProfile.StageAction.FLOW
            targetLabel.text = activity.getString(if (isFlow) R.string.curve_editor_target_flow else R.string.curve_editor_target_pressure)
            val unit = if (isFlow) "mL/s" else "bar"
            targetValueBtn.text = "${CurveDraftNumber.format(st.targetTenths, 1)} $unit"
        }

        // Exit condition heading & pills (PM spec: final stage says "end extraction", non-final says "advance")
        exitConditionHeading.text = activity.getString(
            if (isLast) R.string.advanced_exit_condition_final_label
            else R.string.advanced_exit_condition_label,
        )
        exitButtons.forEach { (type, btn) ->
            val enabled = !isBloom || type == AdvancedCurveProfile.ExitConditionType.TIME
            val selected = type == st.exitType
            btn.isEnabled = enabled
            btn.alpha = if (enabled) 1f else 0.35f
            btn.setTextColor(if (selected) style.onAccent else style.ink)
            btn.background = style.shape(if (selected) style.accent else style.page, outline = !selected, radius = 10)
        }

        // Exit value stepper & smart hints
        exitValueLabel.text = when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> activity.getString(
                if (isLast) R.string.advanced_exit_weight_final_label else R.string.advanced_exit_weight_cum_label,
            )
            AdvancedCurveProfile.ExitConditionType.TIME -> activity.getString(
                if (isBloom) R.string.advanced_exit_bloom_time_label else R.string.advanced_exit_time_label,
            )
            AdvancedCurveProfile.ExitConditionType.WATER -> activity.getString(R.string.advanced_exit_water_label)
        }
        exitValueBtn.text = when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> "${formatGrams(st.exitValue)}"
            AdvancedCurveProfile.ExitConditionType.TIME -> "${st.exitValue} s"
            AdvancedCurveProfile.ExitConditionType.WATER -> "${CurveDraftNumber.format(st.exitValue, 1)} mL"
        }
        exitHintText.text = when {
            st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT && isLast ->
                activity.getString(R.string.advanced_hint_final_weight_stop)
            st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT && selectedStageIndex == 0 && st.exitValue <= 200 ->
                activity.getString(R.string.advanced_hint_first_drop)
            st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT ->
                activity.getString(R.string.advanced_hint_monotonic_weight, formatGrams(minAllowedWeightFor(selectedStageIndex)))
            else -> ""
        }
        exitHintText.visibility = if (exitHintText.text.isNullOrEmpty()) View.GONE else View.VISIBLE

        renderSafetyRow()
    }

    private fun renderSafetyRow() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val effTimeout = profile.effectiveSafetyTimeoutSeconds(selectedStageIndex)
        val effWater = profile.effectiveSafetyWaterMl(selectedStageIndex)
        val hasCustomSafety = st.safetyTimeoutSeconds != null || st.safetyWaterMl != null
        val arrow = if (safetyExpanded) "▴" else "▾"
        val customSuffix = if (hasCustomSafety) activity.getString(R.string.advanced_safety_custom_tag)
        else activity.getString(R.string.advanced_safety_auto_tag)
        safetyToggleBtn.text = activity.getString(
            R.string.advanced_safety_toggle_line,
            effTimeout,
            effWater,
            customSuffix,
            arrow,
        )
        safetyDrawer.visibility = if (safetyExpanded) View.VISIBLE else View.GONE
        safetyTimeoutValue.text = "$effTimeout s"
        safetyWaterValue.text = "$effWater mL"
        safetyResetBtn.visibility = if (hasCustomSafety) View.VISIBLE else View.GONE
    }

    private fun formatGrams(hundredths: Int): String =
        if (hundredths % 100 == 0) "${hundredths / 100} g"
        else String.format(Locale.ROOT, "%.1f g", hundredths / 100.0)

    private fun formatExitBadge(st: AdvancedCurveProfile.Stage, idx: Int): String = when (st.exitType) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
            val g = if (st.exitValue % 100 == 0) "${st.exitValue / 100}g"
            else String.format(Locale.ROOT, "%.1fg", st.exitValue / 100.0)
            when {
                idx == profile.stages.lastIndex -> "$g ${activity.getString(R.string.advanced_stop_short)}"
                idx == 0 && st.exitValue <= 200 -> "$g ${activity.getString(R.string.advanced_first_drop_short)}"
                else -> g
            }
        }
        AdvancedCurveProfile.ExitConditionType.TIME -> "${st.exitValue}s"
        AdvancedCurveProfile.ExitConditionType.WATER ->
            if (st.exitValue % 10 == 0) "${st.exitValue / 10}mL"
            else String.format(Locale.ROOT, "%.1fmL", st.exitValue / 10.0)
    }

    private fun cardContainer() = LinearLayout(activity).apply {
        orientation = VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = style.shape(style.surface, outline = true, radius = if (style.studio) 16 else 12)
        keepOwnBackdropTreatment()
    }

    private fun chipButton(
        tagName: String,
        textColor: Int,
        fill: Int,
        outlined: Boolean,
        onClick: () -> Unit,
    ) = Button(activity).apply {
        tag = tagName
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(activity, 500)
        setTextColor(textColor)
        minHeight = dp(48); minimumHeight = dp(48)
        minWidth = dp(48); minimumWidth = dp(48)
        val insetV = dp(7)
        val pillBg = style.shape(fill, outline = outlined, radius = 999)
        background = android.graphics.drawable.InsetDrawable(pillBg, 0, insetV, 0, insetV)
        OpticalTextCentering.centerPillButton(this, dp(12), insetV, dp(12), insetV)
        setOnClickListener { onClick() }
    }

    private fun segmentButton(tagName: String, label: String, onClick: () -> Unit) = Button(activity).apply {
        tag = tagName
        text = label
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(activity, 550)
        minHeight = dp(48); minimumHeight = dp(48)
        minWidth = 0; minimumWidth = 0
        OpticalTextCentering.centerPillButton(this, dp(6), dp(6), dp(6), dp(6))
        setOnClickListener { onClick() }
    }

    private fun circleStepButton(symbol: String, descRes: Int, onClick: () -> Unit) = Button(activity).apply {
        text = symbol
        contentDescription = activity.getString(descRes)
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        typeface = TaskTypography.face(activity, 500)
        setTextColor(style.ink)
        minWidth = dp(48); minimumWidth = dp(48)
        minHeight = dp(48); minimumHeight = dp(48)
        val inset = dp(5)
        background = android.graphics.drawable.InsetDrawable(style.shape(style.page, outline = true, radius = 999), inset, inset, inset, inset)
        OpticalTextCentering.centerPillButton(this, inset, inset, inset, inset)
        setOnClickListener { onClick() }
    }

    private fun valueTapButton(tagName: String, onClick: () -> Unit) = Button(activity).apply {
        tag = tagName
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        typeface = TaskTypography.face(activity, 700)
        fontFeatureSettings = "tnum"
        setTextColor(style.ink)
        minHeight = dp(48); minimumHeight = dp(48)
        background = style.shape(style.page, outline = true, radius = 10)
        OpticalTextCentering.centerPillButton(this, dp(8), dp(6), dp(8), dp(6))
        setOnClickListener { onClick() }
    }

    private fun safetyStepperRow(
        labelText: String,
        valueView: TextView,
        onMinus: () -> Unit,
        onPlus: () -> Unit,
    ) = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(style.text(labelText, TaskProductVisualStyle.Type(12, 400, 18), secondary = true), LayoutParams(0, -2, 1f))
        addView(circleStepButton("−", R.string.curve_editor_step_minus, onMinus), LayoutParams(dp(48), dp(48)))
        addView(valueView.apply {
            gravity = Gravity.CENTER
            minimumWidth = dp(56)
        }, LayoutParams(-2, -2).apply { marginStart = dp(4); marginEnd = dp(4) })
        addView(circleStepButton("+", R.string.curve_editor_step_plus, onPlus), LayoutParams(dp(48), dp(48)))
    }
}
