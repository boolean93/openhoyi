package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * Unified Studio dual-viewport editor for Weight-First Advanced Curves (1–20 stages, matching Decent).
 *
 * Aligns 1:1 with OpenHOYI Studio's native component language:
 * - 4-column unified Bento summary strip (2x2 on phone), monochrome warm-gray (zero green).
 * - Left interactive canvas + auto-centering horizontal stage strip with top-right optical `×` delete
 *   badges on every pill (when stages > 1) + pinned `+ 加段` pill button (auto-hides at 20 stages).
 * - Right Home-boiler-sibling instrument card: full-pill sliding-track action & exit selectors,
 *   5x7 LED dot-matrix hero readout (stable height across Bloom), integrated rounded stepper troughs
 *   with geometrically centered vector `−`/`+` keys, and collapsible silent safety guardrails.
 */
internal class AdvancedCurveEditorPane(
    private val activity: ThemedActivity,
    private val style: TaskProductVisualStyle,
    private val wideLandscape: Boolean,
    private val onProfileChanged: (AdvancedCurveProfile, Int) -> Unit,
    private val onTemplateSelected: (AdvancedCurveCatalog.TemplateSpec) -> Unit,
) : LinearLayout(activity) {
    private fun dp(v: Int) = style.dp(v)
    private val density = resources.displayMetrics.density
    private val dark = HoyiUi.dark(activity)
    private val bloomColor = if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
    private val activePillFill = when {
        style.studio && dark -> Color.WHITE
        style.studio -> 0xFF111113.toInt()
        else -> style.accent
    }
    private val activePillInk = when {
        style.studio && dark -> 0xFF0A0A0B.toInt()
        style.studio -> Color.WHITE
        else -> style.onAccent
    }
    private val activePillSubInk = when {
        style.studio && dark -> 0x9E0A0A0B.toInt()
        style.studio -> 0xB8FFFFFF.toInt()
        else -> style.onAccent
    }

    enum class ExitAxis { WEIGHT, TIME, WATER, PRESSURE, FLOW }

    private fun exitAxisOf(type: AdvancedCurveProfile.ExitConditionType): ExitAxis = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> ExitAxis.WEIGHT
        AdvancedCurveProfile.ExitConditionType.TIME -> ExitAxis.TIME
        AdvancedCurveProfile.ExitConditionType.WATER -> ExitAxis.WATER
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> ExitAxis.PRESSURE
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> ExitAxis.FLOW
    }

    var profile: AdvancedCurveProfile = AdvancedCurveCatalog.templates().first().profile
        private set
    var temperatureC: Int = 93
        private set
    var selectedStageIndex: Int = 0
        private set
    private var safetyExpanded = false
    private var decentReport: DecentTranslationReport? = null
    private var decentReportExpanded = false
    private var onDecentReportDismiss: (() -> Unit)? = null
    private var wallpaperPhotoActive = false

    private val canvasView = AdvancedCurveCanvasView(activity, style).apply {
        tag = "product/form/curve-editor/advanced-canvas"
    }

    /** Phone-only slot where CurveEditorActivity hosts the Roast Category chip + Info button. */
    val categorySlot = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    // Decent translation health-check amber banner (shown above split workspace ONLY when degraded/approximated)
    private val decentBannerCard: LinearLayout
    private val decentBannerHeader: LinearLayout
    private val decentBannerDot: View
    private val decentBannerTitle: TextView
    private val decentBannerChevron: ImageView
    private val decentBannerClose: ImageButton
    private val decentBannerDetails: LinearLayout

    // Phone-only temperature pill in 2nd-row toolbar (on tablet wideLandscape it lives in the top header bar)
    private var phoneTempPill: Button? = null
    private val canvasSummaryPill: TextView
    private val stageStripScroll: HorizontalScrollView
    private val stageStripRow: LinearLayout
    private val addStageBtn: Button

    // Focused stage instrument card views
    private val stageHeading: TextView
    private val stageDuplicateBtn: Button
    private val stageDeleteBtn: Button
    private val actionMetaText: TextView
    private val actionTrack: StudioTrackSegmentsView<AdvancedCurveProfile.StageAction>
    private val targetDotStepper: StudioDotMatrixStepperView
    private val bloomInfoBox: TextView
    private val exitConditionHeading: TextView
    private val exitTrack: StudioTrackSegmentsView<ExitAxis>
    private val polarityRow: LinearLayout?
    private val polarityTrack: StudioTrackSegmentsView<Boolean>
    private val exitStepper: StudioIntegratedStepperView
    private val exitHintText: TextView
    private val addSecondaryBtn: Button
    private val orDividerRow: LinearLayout
    private val secondaryCard: LinearLayout
    private val secondaryTypeChip: Button
    private val secondaryPolarityBtn: Button
    private val secondaryValueBtn: TextView
    private val secondaryRemoveBtn: ImageButton
    private val safetyToggleBtn: Button
    private val safetyDrawer: LinearLayout
    private val safetyTimeoutValue: TextView
    private val safetyWaterValue: TextView
    private val safetyResetBtn: Button

    init {
        orientation = VERTICAL
        tag = "product/form/curve-editor/advanced-pane"

        // 1. Phone / Narrow Scrollable Tool Sub-Row: [Category ▾] [Temp 91 °C ▾] [Templates ▾] [App Only ⓘ]
        // (On wideLandscape, Category, Temp, Templates, and App Only live in the top header bar.)
        if (!wideLandscape) {
            val toolScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                tag = "product/form/curve-editor/advanced-meta-strip"
            }
            val toolBar = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            val tempPill = createToolChip(
                tagName = "product/form/curve-editor/advanced-temp",
                label = activity.getString(R.string.advanced_header_temp_pill, temperatureC),
                textColor = style.ink,
                endIconKind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
            ) { openGlobalTemperatureDialog() }.apply {
                fontFeatureSettings = "tnum"
            }
            phoneTempPill = tempPill
            val templatesPill = createToolChip(
                tagName = "product/form/curve-editor/advanced-templates",
                label = activity.getString(R.string.advanced_templates_label_short),
                textColor = style.ink,
                endIconKind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
            ) { openTemplatePickerDialog() }
            val appOnlyPill = createToolChip(
                tagName = "product/form/curve-editor/advanced-app-only",
                label = activity.getString(R.string.advanced_app_only_badge),
                textColor = style.muted,
                endIconKind = StudioOpticalIconDrawable.Kind.INFO_I,
            ) { showAppOnlyExplainDialog() }

            toolBar.addView(categorySlot, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            toolBar.addView(tempPill, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            toolBar.addView(templatesPill, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            toolBar.addView(appOnlyPill, LayoutParams(-2, -2))
            toolScroll.addView(toolBar)
            addView(toolScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        // 1.5 Decent Translation Health-Check Strip (40dp warm amber, hidden silently when lossless)
        decentBannerDot = View(activity)
        decentBannerTitle = TextView(activity).apply {
            tag = "product/form/curve-editor/decent-banner-title"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = TaskTypography.face(activity, 500)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        decentBannerChevron = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        decentBannerClose = ImageButton(activity).apply {
            tag = "product/form/curve-editor/decent-banner-close"
            contentDescription = activity.getString(R.string.decent_banner_dismiss_desc)
            scaleType = ImageView.ScaleType.CENTER
            background = null
            setPadding(0, 0, 0, 0)
            minimumWidth = dp(36)
            minimumHeight = dp(36)
            setOnClickListener {
                decentReport = null
                decentReportExpanded = false
                renderDecentBanner()
                onDecentReportDismiss?.invoke()
            }
        }
        decentBannerHeader = LinearLayout(activity).apply {
            tag = "product/form/curve-editor/decent-banner-header"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = dp(40)
            setPadding(dp(12), dp(4), dp(4), dp(4))
            isClickable = true
            isFocusable = true
            addView(decentBannerDot, LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) })
            addView(decentBannerTitle, LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
            addView(decentBannerChevron, LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(2) })
            addView(decentBannerClose, LayoutParams(dp(36), dp(36)))
            setOnClickListener {
                decentReportExpanded = !decentReportExpanded
                renderDecentBanner()
            }
        }
        decentBannerDetails = LinearLayout(activity).apply {
            tag = "product/form/curve-editor/decent-banner-details"
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(12), 0, dp(12), dp(10))
        }
        decentBannerCard = LinearLayout(activity).apply {
            tag = "product/form/curve-editor/decent-banner"
            orientation = VERTICAL
            visibility = View.GONE
            keepOwnBackdropTreatment()
            addView(decentBannerHeader, LayoutParams(-1, -2))
            addView(decentBannerDetails, LayoutParams(-1, -2))
        }
        addView(decentBannerCard, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        (activity.applicationContext as? MobileApplication)?.pageBackgrounds?.let { bg ->
            observeActiveWallpaper(bg) { photo ->
                if (wallpaperPhotoActive != photo) {
                    wallpaperPhotoActive = photo
                    renderDecentBanner()
                }
            }
        }

        // 2. Left Canvas Card + Concise Read-Only Summary Micro-Pill + Horizontal Stage Strip + Pinned `+ 加段`
        val leftCard = cardContainer()
        val canvasHeader = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val canvasTitle = TextView(activity).apply {
            text = activity.getString(R.string.advanced_canvas_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(activity, 550)
            setTextColor(style.ink)
            setSingleLine(true)
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        canvasSummaryPill = TextView(activity).apply {
            tag = "product/form/curve-editor/advanced-summary-pill"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(26)
            minimumHeight = dp(26)
            val pillFill = style.shape(style.page, outline = true, radius = 999)
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 20)), pillFill, pillFill)
            OpticalTextCentering.centerPillButton(this, dp(10), dp(4), dp(10), dp(4))
            keepOwnBackdropTreatment()
            isClickable = true
            isFocusable = true
            setOnClickListener { selectStage(profile.stages.lastIndex, scrollStrip = true) }
        }
        val summaryWrap = FrameLayout(activity).apply {
            addView(canvasSummaryPill, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        canvasHeader.addView(canvasTitle, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        canvasHeader.addView(summaryWrap, LayoutParams(0, -2, 1f))
        leftCard.addView(canvasHeader, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        if (wideLandscape) {
            leftCard.addView(canvasView, LayoutParams(-1, 0, 1f))
        } else {
            leftCard.addView(canvasView, LayoutParams(-1, dp(184)))
        }

        // Hairline divider separating canvas & stage strip
        leftCard.addView(
            View(activity).apply {
                setBackgroundColor(style.border)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(8); bottomMargin = dp(8) },
        )

        val stageStripContainer = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        stageStripRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            clipToPadding = false
            tag = "product/form/curve-editor/advanced-stage-strip"
            setPadding(0, dp(StageStripLayoutSpec.TOP_PADDING_DP), dp(4), 0)
        }
        stageStripScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(18))
            clipChildren = StageStripLayoutSpec.SCROLL_CLIP_CHILDREN
            clipToPadding = StageStripLayoutSpec.SCROLL_CLIP_TO_PADDING
            addView(stageStripRow)
        }
        addStageBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-stage-add"
            text = activity.getString(R.string.advanced_add_stage_label)
            contentDescription = activity.getString(R.string.curve_editor_add_stage)
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(activity, 550)
            setTextColor(style.ink)
            minWidth = dp(68)
            minimumWidth = dp(68)
            minHeight = dp(48)
            minimumHeight = dp(48)
            val fill = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1).coerceAtLeast(1), style.border, dp(4).toFloat(), dp(3).toFloat())
            }
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 28)), fill, fill)
            val plusIcon = StudioOpticalIconDrawable(
                kind = StudioOpticalIconDrawable.Kind.PLUS,
                color = style.ink,
                sizePx = dp(13),
                strokeWidthPx = 1.7f * density,
            )
            OpticalTextCentering.centerPillButtonWithIcons(
                view = this,
                padStartPx = dp(10),
                padTopPx = dp(8),
                padEndPx = dp(12),
                padBottomPx = dp(8),
                startIcon = plusIcon,
                iconGapPx = dp(5),
                gravity = Gravity.CENTER,
            )
            keepOwnBackdropTreatment()
            setOnClickListener { addStage() }
        }
        stageStripContainer.addView(stageStripScroll, LayoutParams(0, -2, 1f))
        stageStripContainer.addView(addStageBtn, LayoutParams(-2, -2).apply {
            marginStart = dp(8)
            topMargin = dp(StageStripLayoutSpec.TOP_PADDING_DP)
        })
        leftCard.addView(stageStripContainer, LayoutParams(-1, -2))

        // 4. Right Precision Instrument Card (Home Boiler Card Visual Sibling)
        val rightCard = cardContainer()

        // Stage header row: [第 03 / 05 段]   [复制本段] [删除]
        val stageTitleRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        stageHeading = TextView(activity).apply {
            tag = "product/form/curve-editor/advanced-stage-heading"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = TaskTypography.face(activity, 700)
            setTextColor(style.ink)
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        stageDuplicateBtn = createInlineActionPill(
            tagName = "product/form/curve-editor/advanced-stage-duplicate",
            label = activity.getString(R.string.advanced_duplicate_stage),
            textColor = style.muted,
            outlined = false,
        ) { duplicateSelectedStage() }
        stageDeleteBtn = createInlineActionPill(
            tagName = "product/form/curve-editor/advanced-stage-delete",
            label = activity.getString(R.string.curve_editor_delete_stage),
            textColor = activity.getColor(R.color.mobile_danger),
            outlined = false,
        ) { removeStageAtIndex(selectedStageIndex) }

        stageTitleRow.addView(stageHeading, LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        stageTitleRow.addView(stageDuplicateBtn, LayoutParams(-2, -2).apply { marginEnd = dp(4) })
        stageTitleRow.addView(stageDeleteBtn, LayoutParams(-2, -2))
        rightCard.addView(stageTitleRow, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        // Action label + live meta caption (includes valid numeric range for Braun/instrument compactness)
        val actionLabelRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val actionLabelTv = TextView(activity).apply {
            text = activity.getString(R.string.advanced_stage_action_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        actionMetaText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = TaskTypography.face(activity, 400)
            setTextColor(style.muted)
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            OpticalTextCentering.centerChildLabel(this, Gravity.END or Gravity.CENTER_VERTICAL)
        }
        actionLabelRow.addView(actionLabelTv, LayoutParams(-2, -2))
        actionLabelRow.addView(actionMetaText, LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        rightCard.addView(actionLabelRow, LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

        // Full-pill sliding-track Action Selector (恒压 | 跟随 | 恒流 | 闷蒸)
        actionTrack = StudioTrackSegmentsView(
            context = activity,
            style = style,
            items = listOf(
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT to activity.getString(R.string.advanced_action_pressure_const),
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW to activity.getString(R.string.advanced_action_pressure_follow),
                AdvancedCurveProfile.StageAction.FLOW to activity.getString(R.string.advanced_action_flow),
                AdvancedCurveProfile.StageAction.BLOOM to activity.getString(R.string.advanced_action_bloom),
            ),
            tagPrefix = "product/form/curve-editor/action",
            visualTrackHeightDp = 36,
            touchHeightDp = 46,
        ).apply {
            onSelected = { changeStageAction(it) }
        }
        rightCard.addView(actionTrack, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        // Unified 56dp 5x7 LED Dot-Matrix Stepper Trough (replaces separate dotRow + targetStepper)
        targetDotStepper = StudioDotMatrixStepperView(
            context = activity,
            style = style,
            wideLandscape = wideLandscape,
            centerTag = "product/form/curve-editor/advanced-target-value",
            dotsTag = "product/form/curve-editor/advanced-hero-dots",
            minusDesc = activity.getString(R.string.curve_editor_step_minus),
            plusDesc = activity.getString(R.string.curve_editor_step_plus),
            onMinus = { stepStageTarget(-1) },
            onPlus = { stepStageTarget(1) },
            onCenterTap = { openTargetInputDialog() },
        )
        rightCard.addView(targetDotStepper, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Bloom quiet amber resting box (exact 56dp height matching targetDotStepper so height never jumps)
        bloomInfoBox = style.text(
            activity.getString(R.string.advanced_bloom_info),
            TaskProductVisualStyle.Type(12, 400, 17),
        ).apply {
            setTextColor(bloomColor)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minimumHeight = dp(56)
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(if (dark) 0x22F59E0B else 0x16D97706)
                setStroke(dp(1).coerceAtLeast(1), if (dark) 0x55F59E0B else 0x4AD97706)
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }
        rightCard.addView(bloomInfoBox, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Hairline divider between Action & Exit Condition
        rightCard.addView(
            View(activity).apply {
                setBackgroundColor(style.border)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(8) },
        )

        // Exit condition dynamic heading + 5-way Full-pill sliding-track Exit Selector (液重|时长|水量|压力|流速)
        exitConditionHeading = TextView(activity).apply {
            text = activity.getString(R.string.advanced_exit_condition_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        rightCard.addView(exitConditionHeading, LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

        exitTrack = StudioTrackSegmentsView(
            context = activity,
            style = style,
            items = listOf(
                ExitAxis.WEIGHT to activity.getString(R.string.advanced_exit_tab_weight),
                ExitAxis.TIME to activity.getString(R.string.advanced_exit_tab_time),
                ExitAxis.WATER to activity.getString(R.string.advanced_exit_tab_water),
                ExitAxis.PRESSURE to activity.getString(R.string.advanced_exit_tab_pressure),
                ExitAxis.FLOW to activity.getString(R.string.advanced_exit_tab_flow),
            ),
            tagPrefix = "product/form/curve-editor/exit",
            visualTrackHeightDp = 36,
            touchHeightDp = 46,
        ).apply {
            onSelected = { changeExitAxis(it) }
        }
        rightCard.addView(exitTrack, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        // Polarity selector + Exit threshold stepper:
        // - Tablet wideLandscape: merged into ONE 46dp horizontal instrument row ([≥ 达到 | ≤ 低于] + [− value +]).
        // - Phone narrow: compact 2-row fallback ([触发方向 | ≥ 达到 / ≤ 低于] above [− value +]) to prevent crowding.
        exitStepper = StudioIntegratedStepperView(
            context = activity,
            style = style,
            compact = true,
            centerTag = "product/form/curve-editor/advanced-exit-value",
            minusDesc = activity.getString(R.string.curve_editor_step_minus),
            plusDesc = activity.getString(R.string.curve_editor_step_plus),
            onMinus = { stepExitValue(-1) },
            onPlus = { stepExitValue(1) },
            onCenterTap = { openExitValueInputDialog() },
            troughHeightDp = 46,
        )
        if (wideLandscape) {
            polarityTrack = StudioTrackSegmentsView(
                context = activity,
                style = style,
                items = listOf(
                    true to activity.getString(R.string.advanced_polarity_over),
                    false to activity.getString(R.string.advanced_polarity_under),
                ),
                tagPrefix = "product/form/curve-editor/polarity",
                visualTrackHeightDp = 46,
                touchHeightDp = 46,
                cornerRadiusDp = 12,
                thumbRadiusDp = 9,
            ).apply {
                visibility = View.GONE
                onSelected = { isOver -> changeSensorPolarity(isOver) }
            }
            polarityRow = null
            val exitControlRow = LinearLayout(activity).apply {
                tag = "product/form/curve-editor/exit-control-row"
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(polarityTrack, LayoutParams(dp(142), dp(46)).apply { marginEnd = dp(8) })
                addView(exitStepper, LayoutParams(0, dp(46), 1f))
            }
            rightCard.addView(exitControlRow, LayoutParams(-1, -2))
        } else {
            polarityTrack = StudioTrackSegmentsView(
                context = activity,
                style = style,
                items = listOf(
                    true to activity.getString(R.string.advanced_polarity_over),
                    false to activity.getString(R.string.advanced_polarity_under),
                ),
                tagPrefix = "product/form/curve-editor/polarity",
                visualTrackHeightDp = 32,
                touchHeightDp = 40,
            ).apply {
                onSelected = { isOver -> changeSensorPolarity(isOver) }
            }
            val polarityLabel = TextView(activity).apply {
                tag = "product/form/curve-editor/polarity-label"
                text = activity.getString(R.string.advanced_polarity_direction_label)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = TaskTypography.face(activity, 500)
                setTextColor(style.muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
            }
            polarityRow = LinearLayout(activity).apply {
                tag = "product/form/curve-editor/polarity-row"
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                visibility = View.GONE
                addView(polarityLabel, LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
                addView(polarityTrack, LayoutParams(dp(156), -2))
            }
            rightCard.addView(polarityRow, LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(4) })
            rightCard.addView(exitStepper, LayoutParams(-1, -2))
        }

        exitHintText = style.text("", TaskProductVisualStyle.Type(11, 400, 15), secondary = true).apply {
            setPadding(dp(2), dp(4), dp(2), 0)
        }
        rightCard.addView(exitHintText, LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

        // Minimal "+ Add OR condition" entry (visible when secondary condition is absent and stage != BLOOM)
        addSecondaryBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-add-secondary"
            text = activity.getString(R.string.advanced_add_or_condition)
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            background = null
            minHeight = dp(34)
            minimumHeight = dp(34)
            minWidth = 0
            minimumWidth = 0
            val plusIcon = StudioOpticalIconDrawable(
                kind = StudioOpticalIconDrawable.Kind.PLUS,
                color = style.muted,
                sizePx = dp(11),
                strokeWidthPx = 1.5f * density,
            )
            OpticalTextCentering.centerPillButtonWithIcons(
                view = this,
                padStartPx = dp(2),
                padTopPx = dp(4),
                padEndPx = dp(8),
                padBottomPx = dp(4),
                startIcon = plusIcon,
                iconGapPx = dp(4),
                gravity = Gravity.START or Gravity.CENTER_VERTICAL,
            )
            setOnClickListener { openAddOrChangeSecondaryDialog() }
        }
        rightCard.addView(addSecondaryBtn, LayoutParams(-2, -2))

        // Restrained "先到先切 · 或" light divider + single-row 46dp secondary condition card
        orDividerRow = LinearLayout(activity).apply {
            tag = "product/form/curve-editor/advanced-or-divider"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val leftLine = View(activity).apply { setBackgroundColor(style.border) }
            val rightLine = View(activity).apply { setBackgroundColor(style.border) }
            val orLabel = TextView(activity).apply {
                text = activity.getString(R.string.advanced_or_condition_divider)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = TaskTypography.face(activity, 500)
                setTextColor(style.muted)
                setSingleLine(true)
                OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
            }
            addView(leftLine, LayoutParams(0, dp(1).coerceAtLeast(1), 1f))
            addView(orLabel, LayoutParams(-2, -2).apply { marginStart = dp(8); marginEnd = dp(8) })
            addView(rightLine, LayoutParams(0, dp(1).coerceAtLeast(1), 1f))
        }
        rightCard.addView(orDividerRow, LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })

        val secKeyFill = when {
            style.studio && dark -> 0xFF232327.toInt()
            style.studio -> Color.WHITE
            else -> style.surface
        }
        val secKeyBorder = when {
            style.studio && dark -> 0x1FFFFFFF
            else -> style.border
        }
        val secTroughFill = when {
            style.studio && dark -> 0xFF101012.toInt()
            style.studio -> 0xFFEBEBE7.toInt()
            else -> style.page
        }
        val secKeyW = dp(if (wideLandscape) 36 else 32)
        val secKeyH = dp(36)

        fun makeSecondaryStepKey(kind: StudioOpticalIconDrawable.Kind, descRes: Int, click: () -> Unit): ImageButton {
            val fill = GradientDrawable().apply {
                setColor(secKeyFill)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1).coerceAtLeast(1), secKeyBorder)
            }
            return ImageButton(activity).apply {
                setImageDrawable(
                    StudioOpticalIconDrawable(
                        kind = kind,
                        color = style.ink,
                        sizePx = dp(15),
                        strokeWidthPx = 1.8f * density,
                    ),
                )
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = activity.getString(descRes)
                background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 32)), fill, fill)
                minimumWidth = secKeyW
                minimumHeight = secKeyH
                setPadding(0, 0, 0, 0)
                setOnClickListener { click() }
            }
        }

        secondaryTypeChip = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-secondary-type"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.ink)
            minHeight = secKeyH
            minimumHeight = secKeyH
            minWidth = 0
            minimumWidth = 0
            val fill = GradientDrawable().apply {
                setColor(secKeyFill)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1).coerceAtLeast(1), secKeyBorder)
            }
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 24)), fill, fill)
            keepOwnBackdropTreatment()
            setOnClickListener { openAddOrChangeSecondaryDialog() }
        }
        secondaryPolarityBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-secondary-polarity"
            contentDescription = activity.getString(R.string.advanced_secondary_polarity_toggle_desc)
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = TaskTypography.face(activity, 700)
            setTextColor(style.ink)
            minWidth = dp(32)
            minimumWidth = dp(32)
            minHeight = secKeyH
            minimumHeight = secKeyH
            val fill = GradientDrawable().apply {
                setColor(secKeyFill)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1).coerceAtLeast(1), secKeyBorder)
            }
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 28)), fill, fill)
            OpticalTextCentering.centerPillButton(this, dp(4), dp(4), dp(4), dp(4))
            keepOwnBackdropTreatment()
            visibility = View.GONE
            setOnClickListener { toggleSecondaryPolarity() }
        }
        val secondaryMinusBtn = makeSecondaryStepKey(
            StudioOpticalIconDrawable.Kind.MINUS,
            R.string.curve_editor_step_minus,
        ) { stepSecondaryValue(-1) }
        val secondaryPlusBtn = makeSecondaryStepKey(
            StudioOpticalIconDrawable.Kind.PLUS,
            R.string.curve_editor_step_plus,
        ) { stepSecondaryValue(1) }
        secondaryValueBtn = TextView(activity).apply {
            tag = "product/form/curve-editor/advanced-secondary-value"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = TaskTypography.face(activity, 700)
            setTextColor(style.ink)
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            isFocusable = true
            minimumHeight = secKeyH
            val mask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(8).toFloat()
            }
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 24)), null, mask)
            OpticalTextCentering.centerPillButton(this, dp(4), dp(4), dp(4), dp(4))
            setOnClickListener { openSecondaryValueInputDialog() }
        }
        secondaryRemoveBtn = ImageButton(activity).apply {
            tag = "product/form/curve-editor/advanced-secondary-remove"
            contentDescription = activity.getString(R.string.advanced_remove_or_condition_desc)
            setImageDrawable(
                StudioOpticalIconDrawable(
                    kind = StudioOpticalIconDrawable.Kind.CLOSE_X,
                    color = style.muted,
                    sizePx = dp(14),
                    strokeWidthPx = 1.5f * density,
                ),
            )
            scaleType = ImageView.ScaleType.CENTER
            background = null
            setPadding(0, 0, 0, 0)
            minimumWidth = dp(32)
            minimumHeight = secKeyH
            setOnClickListener { removeSecondaryCondition() }
        }
        secondaryCard = LinearLayout(activity).apply {
            tag = "product/form/curve-editor/advanced-secondary-card"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            visibility = View.GONE
            minimumHeight = dp(46)
            setPadding(dp(5), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(secTroughFill)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
            keepOwnBackdropTreatment()
            addView(secondaryTypeChip, LayoutParams(-2, secKeyH))
            addView(secondaryPolarityBtn, LayoutParams(dp(32), secKeyH).apply { marginStart = dp(4) })
            addView(secondaryMinusBtn, LayoutParams(secKeyW, secKeyH).apply { marginStart = dp(6) })
            addView(secondaryValueBtn, LayoutParams(0, secKeyH, 1f).apply { marginStart = dp(2); marginEnd = dp(2) })
            addView(secondaryPlusBtn, LayoutParams(secKeyW, secKeyH))
            addView(secondaryRemoveBtn, LayoutParams(dp(32), secKeyH).apply { marginStart = dp(2) })
        }
        rightCard.addView(secondaryCard, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        // Compact 40dp safety guard row (shown for WEIGHT / PRESSURE_* / FLOW_*, hidden for TIME / WATER)
        safetyToggleBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-safety-toggle"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            background = style.shape(style.page, outline = true, radius = 10)
            minHeight = dp(40)
            minimumHeight = dp(40)
            keepOwnBackdropTreatment()
            OpticalTextCentering.centerPillButton(this, dp(10), dp(6), dp(10), dp(6), Gravity.START or Gravity.CENTER_VERTICAL)
            setOnClickListener {
                safetyExpanded = !safetyExpanded
                renderSafetyRow()
            }
        }
        rightCard.addView(safetyToggleBtn, LayoutParams(-1, -2).apply { topMargin = dp(4) })

        safetyDrawer = LinearLayout(activity).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = style.shape(style.page, outline = true, radius = 12)
        }
        safetyTimeoutValue = style.text("", TaskProductVisualStyle.Type(13, 700, 18)).apply {
            fontFeatureSettings = "tnum"
            OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
        }
        safetyWaterValue = style.text("", TaskProductVisualStyle.Type(13, 700, 18)).apply {
            fontFeatureSettings = "tnum"
            OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
        }
        safetyDrawer.addView(
            safetyStepperRow(
                activity.getString(R.string.advanced_safety_timeout_label),
                safetyTimeoutValue,
                onMinus = { stepSafetyTimeout(-5) },
                onPlus = { stepSafetyTimeout(5) },
            ),
            LayoutParams(-1, -2).apply { bottomMargin = dp(6) },
        )
        safetyDrawer.addView(
            safetyStepperRow(
                activity.getString(R.string.advanced_safety_water_label),
                safetyWaterValue,
                onMinus = { stepSafetyWater(-10) },
                onPlus = { stepSafetyWater(10) },
            ),
            LayoutParams(-1, -2).apply { bottomMargin = dp(6) },
        )
        safetyResetBtn = createInlineActionPill(
            tagName = "product/form/curve-editor/advanced-safety-reset",
            label = activity.getString(R.string.advanced_safety_reset_auto),
            textColor = style.accent,
            outlined = false,
        ) { resetStageSafety() }
        safetyDrawer.addView(safetyResetBtn, LayoutParams(-2, -2))
        rightCard.addView(safetyDrawer, LayoutParams(-1, -2))

        // 5. Assemble Dual-Viewport Split Workspace
        if (wideLandscape) {
            val split = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                isBaselineAligned = false
            }
            split.addView(leftCard, LayoutParams(0, -1, 1.38f).apply { marginEnd = dp(12) })
            val rightScroll = ScrollView(activity).apply {
                isFillViewport = true
                addView(rightCard, FrameLayout.LayoutParams(-1, -2))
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
                addView(col, FrameLayout.LayoutParams(-1, -2))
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

    fun bindDecentReport(report: DecentTranslationReport?, onDismiss: () -> Unit = {}) {
        decentReport = report?.takeUnless { it.isLossless }
        onDecentReportDismiss = onDismiss
        decentReportExpanded = false
        renderDecentBanner()
    }

    private fun renderDecentBanner() {
        val report = decentReport
        if (report == null || report.isLossless) {
            decentBannerCard.visibility = View.GONE
            return
        }
        val palette = ExtractionIslandColors.resolve(
            tone = ExtractionIslandQueue.Tone.WARN,
            studio = style.studio,
            dark = dark,
            photoWallpaper = wallpaperPhotoActive,
        )
        decentBannerCard.visibility = View.VISIBLE
        decentBannerCard.background = GradientDrawable().apply {
            setColor(palette.fill)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1).coerceAtLeast(1), palette.border)
        }
        decentBannerDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.dot)
        }
        decentBannerTitle.setTextColor(palette.ink)
        decentBannerTitle.text = activity.getString(R.string.decent_banner_summary, report.issues.size)
        decentBannerChevron.setImageDrawable(
            StudioOpticalIconDrawable(
                kind = if (decentReportExpanded) StudioOpticalIconDrawable.Kind.CHEVRON_UP else StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
                color = palette.ink,
                sizePx = dp(13),
                strokeWidthPx = 1.6f * density,
            ),
        )
        decentBannerClose.setImageDrawable(
            StudioOpticalIconDrawable(
                kind = StudioOpticalIconDrawable.Kind.CLOSE_X,
                color = palette.ink,
                sizePx = dp(13),
                strokeWidthPx = 1.5f * density,
            ),
        )
        decentBannerDetails.removeAllViews()
        if (decentReportExpanded) {
            decentBannerDetails.visibility = View.VISIBLE
            decentBannerDetails.addView(
                View(activity).apply { setBackgroundColor(palette.border) },
                LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(8) },
            )
            report.issues.forEachIndexed { i, issue ->
                val lineTv = TextView(activity).apply {
                    text = "• ${issue.formatHumanLine(activity)}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = TaskTypography.face(activity, 400)
                    setTextColor(palette.ink)
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                decentBannerDetails.addView(
                    lineTv,
                    LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(4) },
                )
            }
            val metaNote = listOfNotNull(
                report.author.takeIf { it.isNotBlank() }?.let { activity.getString(R.string.decent_banner_author, it) },
                report.notes.takeIf { it.isNotBlank() }?.take(140),
            ).joinToString(" · ")
            if (metaNote.isNotBlank()) {
                val noteTv = TextView(activity).apply {
                    text = metaNote
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = TaskTypography.face(activity, 400)
                    setTextColor(style.muted)
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                decentBannerDetails.addView(noteTv, LayoutParams(-1, -2).apply { topMargin = dp(6) })
            }
        } else {
            decentBannerDetails.visibility = View.GONE
        }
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
        commitProfile(profile.copy(stages = updated).withMonotonicWeights())
    }

    private fun minAllowedWeightFor(index: Int): Int {
        val prev = profile.previousWeightExitBefore(index)
        return (prev + AdvancedCurveProfile.MIN_WEIGHT_EXIT_HG).coerceAtLeast(AdvancedCurveProfile.MIN_WEIGHT_EXIT_HG)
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
            val nextSecondary = if (action == AdvancedCurveProfile.StageAction.BLOOM) null else cur.secondaryExitCondition
            cur.copy(
                action = action,
                targetTenths = nextTarget,
                exitType = nextExitType,
                exitValue = nextExitValue,
                secondaryExitCondition = nextSecondary,
            )
        }
    }

    private fun defaultExitValueFor(type: AdvancedCurveProfile.ExitConditionType, stageIdx: Int, cur: AdvancedCurveProfile.Stage): Int =
        when (type) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                val minW = minAllowedWeightFor(stageIdx)
                val isLast = stageIdx == profile.stages.lastIndex
                if (isLast) maxOf(minW, 3600) else maxOf(minW, if (stageIdx == 0) 150 else minW + 600)
            }
            AdvancedCurveProfile.ExitConditionType.TIME -> if (cur.action == AdvancedCurveProfile.StageAction.BLOOM) 12 else 10
            AdvancedCurveProfile.ExitConditionType.WATER -> 250
            AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> 40
            AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> 20
            AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> 20
            AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> 15
        }

    private fun changeExitAxis(axis: ExitAxis) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == AdvancedCurveProfile.StageAction.BLOOM && axis != ExitAxis.TIME) return
        if (exitAxisOf(st.exitType) == axis) return
        val nextType = when (axis) {
            ExitAxis.WEIGHT -> AdvancedCurveProfile.ExitConditionType.WEIGHT
            ExitAxis.TIME -> AdvancedCurveProfile.ExitConditionType.TIME
            ExitAxis.WATER -> AdvancedCurveProfile.ExitConditionType.WATER
            ExitAxis.PRESSURE -> AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER
            ExitAxis.FLOW -> AdvancedCurveProfile.ExitConditionType.FLOW_OVER
        }
        changeExitType(nextType)
    }

    private fun changeSensorPolarity(over: Boolean) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val nextType = when {
            st.exitType.isPressureTrigger ->
                if (over) AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER else AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER
            st.exitType.isFlowTrigger ->
                if (over) AdvancedCurveProfile.ExitConditionType.FLOW_OVER else AdvancedCurveProfile.ExitConditionType.FLOW_UNDER
            else -> return
        }
        if (st.exitType == nextType) return
        updateStage(selectedStageIndex) { cur ->
            val clearDup = cur.secondaryExitCondition?.takeUnless { it.type == nextType }
            cur.copy(exitType = nextType, secondaryExitCondition = clearDup)
        }
    }

    private fun changeExitType(type: AdvancedCurveProfile.ExitConditionType) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == AdvancedCurveProfile.StageAction.BLOOM && type != AdvancedCurveProfile.ExitConditionType.TIME) return
        if (st.exitType == type) return
        updateStage(selectedStageIndex) { cur ->
            val defaultVal = defaultExitValueFor(type, selectedStageIndex, cur)
            val cleanedSecondary = cur.secondaryExitCondition?.takeUnless { it.type == type }
            cur.copy(exitType = type, exitValue = defaultVal, secondaryExitCondition = cleanedSecondary)
        }
    }

    private fun stepConditionValue(
        type: AdvancedCurveProfile.ExitConditionType,
        currentValue: Int,
        direction: Int,
    ): Int = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
            val step = if (currentValue < 500) 50 else 100
            (currentValue + direction * step).coerceIn(minAllowedWeightFor(selectedStageIndex), AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
        }
        AdvancedCurveProfile.ExitConditionType.TIME ->
            (currentValue + direction * 1).coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC)
        AdvancedCurveProfile.ExitConditionType.WATER ->
            (currentValue + direction * 50).coerceIn(AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS, AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
            (currentValue + direction * 5).coerceIn(AdvancedCurveProfile.MIN_PRESSURE_EXIT_TENTHS, AdvancedCurveProfile.MAX_PRESSURE_EXIT_TENTHS)
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
            (currentValue + direction * 2).coerceIn(AdvancedCurveProfile.MIN_FLOW_EXIT_TENTHS, AdvancedCurveProfile.MAX_FLOW_EXIT_TENTHS)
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
        val next = stepConditionValue(st.exitType, st.exitValue, direction)
        updateStage(selectedStageIndex) { it.copy(exitValue = next) }
    }

    private fun stepSecondaryValue(direction: Int) {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val sec = st.secondaryExitCondition ?: return
        val next = stepConditionValue(sec.type, sec.value, direction)
        updateStage(selectedStageIndex) { it.copy(secondaryExitCondition = sec.copy(value = next)) }
    }

    private fun removeSecondaryCondition() {
        updateStage(selectedStageIndex) { it.copy(secondaryExitCondition = null) }
    }

    private fun toggleSecondaryPolarity() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val sec = st.secondaryExitCondition ?: return
        val toggled = when (sec.type) {
            AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER
            AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER
            AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> AdvancedCurveProfile.ExitConditionType.FLOW_UNDER
            AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> AdvancedCurveProfile.ExitConditionType.FLOW_OVER
            else -> return
        }
        if (toggled == st.exitType) return
        updateStage(selectedStageIndex) { it.copy(secondaryExitCondition = sec.copy(type = toggled)) }
    }

    private fun openAddOrChangeSecondaryDialog() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        if (st.action == AdvancedCurveProfile.StageAction.BLOOM) return
        val candidates = AdvancedCurveProfile.ExitConditionType.entries.filter { it != st.exitType }
        val labels = candidates.map { formatConditionTypeTitle(it) }
        AppDialog.choices(activity, activity.getString(R.string.advanced_choose_or_condition_title), labels) { idx ->
            val picked = candidates.getOrNull(idx) ?: return@choices
            val defaultVal = defaultExitValueFor(picked, selectedStageIndex, st)
            updateStage(selectedStageIndex) {
                it.copy(secondaryExitCondition = AdvancedCurveProfile.ExitCondition(picked, defaultVal))
            }
        }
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
        commitProfile(profile.copy(stages = nextStages).withMonotonicWeights(), scrollStrip = true)
    }

    private fun duplicateSelectedStage() {
        if (profile.stages.size >= AdvancedCurveProfile.MAX_STAGES) return
        val (nextProfile, nextIdx) = profile.duplicateStageAt(selectedStageIndex)
        selectedStageIndex = nextIdx
        safetyExpanded = false
        commitProfile(nextProfile, scrollStrip = true)
    }

    private fun removeStageAtIndex(index: Int) {
        if (profile.stages.size <= 1 || index !in profile.stages.indices) return
        val (nextProfile, nextIdx) = profile.removeStageAt(index, selectedStageIndex)
        selectedStageIndex = nextIdx
        safetyExpanded = false
        commitProfile(nextProfile, scrollStrip = true)
    }

    internal fun openGlobalTemperatureDialog() {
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
            OpticalTextCentering.refineExistingPillPadding(this)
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
        openConditionInputDialog(st.exitType, st.exitValue) { clamped ->
            updateStage(selectedStageIndex) { it.copy(exitValue = clamped) }
        }
    }

    private fun openSecondaryValueInputDialog() {
        val st = profile.stages.getOrNull(selectedStageIndex) ?: return
        val sec = st.secondaryExitCondition ?: return
        openConditionInputDialog(sec.type, sec.value) { clamped ->
            updateStage(selectedStageIndex) { it.copy(secondaryExitCondition = sec.copy(value = clamped)) }
        }
    }

    private fun openConditionInputDialog(
        type: AdvancedCurveProfile.ExitConditionType,
        currentValue: Int,
        onCommit: (Int) -> Unit,
    ) {
        val scale = when (type) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> 2
            AdvancedCurveProfile.ExitConditionType.TIME -> 0
            AdvancedCurveProfile.ExitConditionType.WATER,
            AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
            AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
            AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
            AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> 1
        }
        val input = EditText(activity).apply {
            inputType = if (scale == 0) InputType.TYPE_CLASS_NUMBER
            else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            setText(if (scale == 0) currentValue.toString() else CurveDraftNumber.format(currentValue, scale))
            setSelectAllOnFocus(true)
        }
        val wrap = LinearLayout(activity).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LayoutParams(-1, -2))
        }
        AppDialog.show(
            AlertDialog.Builder(activity)
                .setTitle(formatConditionTypeTitle(type))
                .setView(wrap)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val parsed = runCatching { CurveDraftNumber.parse(input.text.toString(), scale) }.getOrNull() ?: return@setPositiveButton
                    val clamped = when (type) {
                        AdvancedCurveProfile.ExitConditionType.WEIGHT ->
                            ((parsed + 5) / 10 * 10).coerceIn(minAllowedWeightFor(selectedStageIndex), AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
                        AdvancedCurveProfile.ExitConditionType.TIME ->
                            parsed.coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC)
                        AdvancedCurveProfile.ExitConditionType.WATER ->
                            ((parsed + 5) / 10 * 10).coerceIn(AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS, AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS)
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                            parsed.coerceIn(AdvancedCurveProfile.MIN_PRESSURE_EXIT_TENTHS, AdvancedCurveProfile.MAX_PRESSURE_EXIT_TENTHS)
                        AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                            parsed.coerceIn(AdvancedCurveProfile.MIN_FLOW_EXIT_TENTHS, AdvancedCurveProfile.MAX_FLOW_EXIT_TENTHS)
                    }
                    onCommit(clamped)
                }
                .setNegativeButton(R.string.machine_settings_cancel, null)
                .create(),
        )
    }

    internal fun openTemplatePickerDialog() {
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

    internal fun showAppOnlyExplainDialog() {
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

        // Update phone-only temperature pill (tablet temperature pill lives in CurveEditorActivity top bar)
        phoneTempPill?.let { pill ->
            pill.text = activity.getString(R.string.advanced_header_temp_pill, temperatureC)
            val chevron = StudioOpticalIconDrawable(
                kind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
                color = style.ink,
                sizePx = dp(13),
                strokeWidthPx = 1.5f * density,
            )
            OpticalTextCentering.centerPillButtonWithIcons(
                view = pill,
                padStartPx = dp(12),
                padTopPx = dp(6),
                padEndPx = dp(10),
                padBottomPx = dp(6),
                endIcon = chevron,
                iconGapPx = dp(5),
                gravity = Gravity.CENTER,
            )
        }

        // Update concise read-only summary micro-pill in Curve Preview header row
        val lastStage = profile.stages.lastOrNull()
        val lastWeight = lastStage?.weightExitValue
        val targetSegment = when {
            lastWeight != null ->
                activity.getString(R.string.advanced_global_target_badge, formatGrams(lastWeight).replace(" ", ""))
            lastStage?.exitType == AdvancedCurveProfile.ExitConditionType.TIME ->
                "${lastStage.exitValue}s"
            lastStage?.exitType == AdvancedCurveProfile.ExitConditionType.WATER ->
                if (lastStage.exitValue % 10 == 0) "${lastStage.exitValue / 10}mL"
                else String.format(Locale.ROOT, "%.1fmL", lastStage.exitValue / 10.0)
            lastStage?.exitType?.isSensorTrigger == true ->
                formatCompactCondition(lastStage.exitType, lastStage.exitValue)
            else -> "—"
        }
        val cutModeText = activity.getString(
            when {
                profile.requiresScale -> R.string.advanced_cut_mode_weight
                profile.hasSensorTriggers -> R.string.advanced_cut_mode_sensor
                else -> R.string.advanced_cut_mode_time_water
            },
        )
        canvasSummaryPill.text = activity.getString(
            R.string.advanced_canvas_summary_pill,
            cutModeText,
            targetSegment,
            profile.stages.size,
            AdvancedCurveProfile.MAX_STAGES,
        )

        renderStageStrip(scrollStrip)
        renderFocusedStageCard()
    }

    private fun renderStageStrip(scrollToSelected: Boolean) {
        stageStripRow.removeAllViews()
        var selectedView: View? = null
        val canQuickDelete = profile.stages.size > 1
        val badgeSize = dp(18)
        val badgeHit = dp(32)
        val overhang = dp(6)

        profile.stages.forEachIndexed { idx, st ->
            val active = idx == selectedStageIndex
            val wrapper = FrameLayout(activity).apply {
                clipChildren = false
                clipToPadding = false
            }
            val card = LinearLayout(activity).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                tag = "product/form/curve-editor/advanced-stage-pill-$idx"
                isClickable = true
                isFocusable = true
                minimumWidth = dp(76)
                minimumHeight = dp(48)
                setPadding(dp(12), dp(6), dp(if (canQuickDelete) 14 else 12), dp(6))
                val fill = GradientDrawable().apply {
                    setColor(if (active) activePillFill else style.page)
                    cornerRadius = dp(12).toFloat()
                    if (!active) setStroke(dp(1).coerceAtLeast(1), style.border)
                }
                background = RippleDrawable(
                    ColorStateList.valueOf(wallpaperTint(if (active) activePillInk else style.ink, 28)),
                    fill,
                    fill,
                )
                keepOwnBackdropTreatment()
                setOnClickListener { selectStage(idx, scrollStrip = true) }
            }
            val topTxt = TextView(activity).apply {
                text = String.format(Locale.ROOT, "#%02d · ", idx + 1) + when (st.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> activity.getString(R.string.advanced_action_bloom)
                    AdvancedCurveProfile.StageAction.FLOW -> String.format(Locale.ROOT, "%.1f mL/s", st.targetTenths / 10.0)
                    AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> String.format(Locale.ROOT, "%.1f bar", st.targetTenths / 10.0)
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = TaskTypography.face(activity, if (active) 700 else 550)
                setTextColor(if (active) activePillInk else style.ink)
                setSingleLine(true)
                fontFeatureSettings = "tnum"
                OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
            }
            val bottomTxt = TextView(activity).apply {
                text = formatExitBadge(st, idx)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = TaskTypography.face(activity, 400)
                setTextColor(if (active) activePillSubInk else style.muted)
                setSingleLine(true)
                fontFeatureSettings = "tnum"
                OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
            }
            card.addView(topTxt, LayoutParams(-2, -2))
            card.addView(bottomTxt, LayoutParams(-2, -2).apply { topMargin = dp(2) })

            val cardLp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                topMargin = if (canQuickDelete) overhang else 0
                marginEnd = if (canQuickDelete) overhang else 0
            }
            wrapper.addView(card, cardLp)

            // Owner's explicit addition: restrained, optically centered vector `×` quick-delete badge
            // at the top-right corner of each stage pill whenever stages.size > 1.
            if (canQuickDelete) {
                val closeHit = FrameLayout(activity).apply {
                    tag = "product/form/curve-editor/advanced-stage-remove-$idx"
                    contentDescription = activity.getString(R.string.advanced_delete_stage_desc, idx + 1)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { removeStageAtIndex(idx) }
                }
                val badgeBg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (active) (if (dark) 0xFF2B2B30.toInt() else 0xFF3A3A40.toInt()) else style.surface)
                    setStroke(dp(1).coerceAtLeast(1), if (active) activePillFill else style.border)
                }
                val closeIcon = ImageView(activity).apply {
                    setImageDrawable(
                        StudioOpticalIconDrawable(
                            kind = StudioOpticalIconDrawable.Kind.CLOSE_X,
                            color = if (active) Color.WHITE else style.muted,
                            sizePx = badgeSize,
                            strokeWidthPx = 1.5f * density,
                        ),
                    )
                    scaleType = ImageView.ScaleType.CENTER
                    background = badgeBg
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                closeHit.addView(closeIcon, FrameLayout.LayoutParams(badgeSize, badgeSize, Gravity.TOP or Gravity.END))
                wrapper.addView(closeHit, FrameLayout.LayoutParams(badgeHit, badgeHit, Gravity.TOP or Gravity.END))
            }

            stageStripRow.addView(wrapper, LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(4) })
            if (active) selectedView = wrapper
        }

        // Pinned `+ 加段` button auto-hides at 20 stages
        addStageBtn.visibility = if (profile.stages.size < AdvancedCurveProfile.MAX_STAGES) View.VISIBLE else View.GONE

        val target = selectedView
        if (scrollToSelected && target != null) {
            stageStripScroll.post {
                val centerX = target.left + target.width / 2 - stageStripScroll.width / 2
                stageStripScroll.smoothScrollTo(centerX.coerceAtLeast(0), 0)
            }
        }
    }

    private fun renderFocusedStageCard() {
        val idx = selectedStageIndex.coerceIn(0, profile.stages.lastIndex)
        val st = profile.stages[idx]
        val isLast = idx == profile.stages.lastIndex

        stageHeading.text = activity.getString(R.string.advanced_stage_card_title, idx + 1, profile.stages.size)
        stageDuplicateBtn.visibility = if (profile.stages.size < AdvancedCurveProfile.MAX_STAGES) View.VISIBLE else View.GONE
        stageDeleteBtn.isEnabled = profile.stages.size > 1
        stageDeleteBtn.alpha = if (profile.stages.size > 1) 1f else 0.35f

        val baseActionMeta = activity.getString(
            when (st.action) {
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT -> R.string.advanced_action_meta_pressure_const
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> R.string.advanced_action_meta_pressure_follow
                AdvancedCurveProfile.StageAction.FLOW -> R.string.advanced_action_meta_flow
                AdvancedCurveProfile.StageAction.BLOOM -> R.string.advanced_action_meta_bloom
            },
        )
        val rangeSuffix = when (st.action) {
            AdvancedCurveProfile.StageAction.BLOOM -> activity.getString(R.string.advanced_bloom_range_tag)
            AdvancedCurveProfile.StageAction.FLOW -> "1.0–10.0 mL/s"
            AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
            AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> "1.0–12.0 bar"
        }
        actionMetaText.text = "$baseActionMeta · $rangeSuffix"
        actionTrack.select(st.action, animate = false)

        if (st.action == AdvancedCurveProfile.StageAction.BLOOM) {
            targetDotStepper.visibility = View.GONE
            bloomInfoBox.visibility = View.VISIBLE
        } else {
            val isFlow = st.action == AdvancedCurveProfile.StageAction.FLOW
            val numStr = String.format(Locale.ROOT, "%.1f", st.targetTenths / 10.0)
            val unitStr = if (isFlow) "mL/s" else "bar"
            val labelDesc = activity.getString(
                if (isFlow) R.string.advanced_stepper_flow_label else R.string.advanced_stepper_pressure_label,
            )
            targetDotStepper.visibility = View.VISIBLE
            bloomInfoBox.visibility = View.GONE
            targetDotStepper.bind(
                numericValue = numStr,
                unit = unitStr,
                contentDescriptionText = "$labelDesc $numStr $unitStr",
                dotColor = style.ink,
                unitColor = style.muted,
                enabled = true,
            )
        }

        // Exit condition heading & 5-way track
        exitConditionHeading.text = activity.getString(
            if (isLast) R.string.advanced_exit_condition_final_label else R.string.advanced_exit_condition_label,
        )
        val isBloom = st.action == AdvancedCurveProfile.StageAction.BLOOM
        exitTrack.setOptionEnabled(ExitAxis.WEIGHT, !isBloom)
        exitTrack.setOptionEnabled(ExitAxis.WATER, !isBloom)
        exitTrack.setOptionEnabled(ExitAxis.PRESSURE, !isBloom)
        exitTrack.setOptionEnabled(ExitAxis.FLOW, !isBloom)
        exitTrack.setOptionEnabled(ExitAxis.TIME, true)
        exitTrack.select(exitAxisOf(st.exitType), animate = false)

        // Polarity selector: side-by-side in 46dp instrument row on tablet; compact 2-row on phone narrow
        val showPolarity = st.exitType.isSensorTrigger
        if (wideLandscape) {
            polarityTrack.visibility = if (showPolarity) View.VISIBLE else View.GONE
        } else {
            polarityRow?.visibility = if (showPolarity) View.VISIBLE else View.GONE
        }
        if (showPolarity) {
            polarityTrack.select(st.exitType.isOverPolarity, animate = false)
        }

        // Primary exit stepper & contextual guidance
        val primaryLabel = if (wideLandscape && showPolarity) {
            activity.getString(
                if (st.exitType.isPressureTrigger) R.string.advanced_stepper_live_pressure_label
                else R.string.advanced_stepper_live_flow_label,
            )
        } else {
            formatStepperLabel(st.exitType, isLast = isLast, isBloom = isBloom)
        }
        val primaryValStr = formatConditionValue(st.exitType, st.exitValue)
        exitStepper.bind(label = primaryLabel, value = primaryValStr)

        when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                val minW = minAllowedWeightFor(idx)
                exitHintText.text = when {
                    isLast -> activity.getString(R.string.advanced_hint_final_weight_stop)
                    st.isFirstDropWeight -> activity.getString(R.string.advanced_hint_first_drop)
                    else -> activity.getString(R.string.advanced_hint_monotonic_weight, formatGrams(minW))
                }
                exitHintText.visibility = View.VISIBLE
            }
            AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
            AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
            AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
            AdvancedCurveProfile.ExitConditionType.FLOW_UNDER,
            AdvancedCurveProfile.ExitConditionType.TIME,
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                // Debounce details live in the top-bar "App Only ⓘ" dialog to keep the main card height clean.
                exitHintText.visibility = View.GONE
            }
        }

        // Secondary OR exit condition: compressed into a single 46dp horizontal row
        val secondary = st.secondaryExitCondition
        if (isBloom) {
            addSecondaryBtn.visibility = View.GONE
            orDividerRow.visibility = View.GONE
            secondaryCard.visibility = View.GONE
        } else if (secondary == null) {
            addSecondaryBtn.visibility = View.VISIBLE
            orDividerRow.visibility = View.GONE
            secondaryCard.visibility = View.GONE
        } else {
            addSecondaryBtn.visibility = View.GONE
            orDividerRow.visibility = View.VISIBLE
            secondaryCard.visibility = View.VISIBLE
            secondaryTypeChip.text = formatCompactConditionAxisTitle(secondary.type)
            val chevronDown = StudioOpticalIconDrawable(
                kind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
                color = style.muted,
                sizePx = dp(11),
                strokeWidthPx = 1.5f * density,
            )
            OpticalTextCentering.centerPillButtonWithIcons(
                view = secondaryTypeChip,
                padStartPx = dp(8),
                padTopPx = dp(4),
                padEndPx = dp(6),
                padBottomPx = dp(4),
                endIcon = chevronDown,
                iconGapPx = dp(3),
                gravity = Gravity.CENTER,
            )
            val secIsSensor = secondary.type.isSensorTrigger
            secondaryPolarityBtn.visibility = if (secIsSensor) View.VISIBLE else View.GONE
            if (secIsSensor) {
                secondaryPolarityBtn.text = if (secondary.type.isOverPolarity) "≥" else "≤"
                val oppType = when (secondary.type) {
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER
                    AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> AdvancedCurveProfile.ExitConditionType.FLOW_UNDER
                    AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> AdvancedCurveProfile.ExitConditionType.FLOW_OVER
                    else -> null
                }
                val canToggle = oppType != null && oppType != st.exitType
                secondaryPolarityBtn.isEnabled = canToggle
                secondaryPolarityBtn.alpha = if (canToggle) 1f else 0.4f
                OpticalTextCentering.centerPillButton(secondaryPolarityBtn, dp(4), dp(4), dp(4), dp(4))
            }
            val secValueStr = formatConditionValueWithoutPolarity(secondary.type, secondary.value)
            secondaryValueBtn.text = secValueStr
            secondaryValueBtn.contentDescription = "${formatConditionTypeTitle(secondary.type)} $secValueStr"
        }

        renderSafetyRow()
    }

    private fun renderSafetyRow() {
        val idx = selectedStageIndex.coerceIn(0, profile.stages.lastIndex)
        val st = profile.stages[idx]
        // Two-line rhythm: show compact 40dp safety guard for WEIGHT / PRESSURE / FLOW; hide for TIME / WATER.
        val showSafety = st.exitType.needsSafetyGuard
        if (!showSafety) {
            safetyToggleBtn.visibility = View.GONE
            safetyDrawer.visibility = View.GONE
            return
        }
        safetyToggleBtn.visibility = View.VISIBLE
        val timeout = profile.effectiveSafetyTimeoutSeconds(idx)
        val water = profile.effectiveSafetyWaterMl(idx)
        val custom = st.safetyTimeoutSeconds != null || st.safetyWaterMl != null
        val baseLabel = activity.getString(R.string.advanced_safety_compact_line, timeout, water)
        val chevron = StudioOpticalIconDrawable(
            kind = if (safetyExpanded) StudioOpticalIconDrawable.Kind.CHEVRON_UP else StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
            color = style.muted,
            sizePx = dp(12),
            strokeWidthPx = 1.5f * density,
        )
        OpticalTextCentering.setCenteredInlineTrailingIcon(
            view = safetyToggleBtn,
            label = baseLabel,
            icon = chevron,
            gapPx = dp(4),
            padStartPx = dp(10),
            padTopPx = dp(6),
            padEndPx = dp(10),
            padBottomPx = dp(6),
            gravity = Gravity.START or Gravity.CENTER_VERTICAL,
        )
        safetyDrawer.visibility = if (safetyExpanded) View.VISIBLE else View.GONE
        safetyTimeoutValue.text = "${timeout}s"
        safetyWaterValue.text = "${water}mL"
        safetyResetBtn.visibility = if (custom) View.VISIBLE else View.GONE
    }

    private fun formatCompactConditionAxisTitle(type: AdvancedCurveProfile.ExitConditionType): String = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> activity.getString(R.string.advanced_exit_tab_weight)
        AdvancedCurveProfile.ExitConditionType.TIME -> activity.getString(R.string.advanced_exit_tab_time)
        AdvancedCurveProfile.ExitConditionType.WATER -> activity.getString(R.string.advanced_exit_tab_water)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> activity.getString(R.string.advanced_exit_tab_pressure)
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> activity.getString(R.string.advanced_exit_tab_flow)
    }

    private fun formatConditionValueWithoutPolarity(type: AdvancedCurveProfile.ExitConditionType, value: Int): String = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> formatGrams(value)
        AdvancedCurveProfile.ExitConditionType.TIME -> "$value s"
        AdvancedCurveProfile.ExitConditionType.WATER ->
            if (value % 10 == 0) "${value / 10} mL" else String.format(Locale.ROOT, "%.1f mL", value / 10.0)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
            String.format(Locale.ROOT, "%.1f bar", value / 10.0)
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
            String.format(Locale.ROOT, "%.1f mL/s", value / 10.0)
    }

    private fun formatConditionTypeTitle(type: AdvancedCurveProfile.ExitConditionType): String = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> activity.getString(R.string.advanced_exit_weight)
        AdvancedCurveProfile.ExitConditionType.TIME -> activity.getString(R.string.advanced_exit_time)
        AdvancedCurveProfile.ExitConditionType.WATER -> activity.getString(R.string.advanced_exit_water)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> activity.getString(R.string.advanced_exit_pressure_over_title)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> activity.getString(R.string.advanced_exit_pressure_under_title)
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> activity.getString(R.string.advanced_exit_flow_over_title)
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> activity.getString(R.string.advanced_exit_flow_under_title)
    }

    private fun formatStepperLabel(
        type: AdvancedCurveProfile.ExitConditionType,
        isLast: Boolean,
        isBloom: Boolean,
    ): String = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> activity.getString(
            if (isLast) R.string.advanced_stepper_final_weight_label else R.string.advanced_stepper_weight_label,
        )
        AdvancedCurveProfile.ExitConditionType.TIME -> activity.getString(
            if (isBloom) R.string.advanced_exit_bloom_time_label else R.string.advanced_stepper_time_label,
        )
        AdvancedCurveProfile.ExitConditionType.WATER -> activity.getString(R.string.advanced_stepper_water_label)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> activity.getString(R.string.advanced_stepper_pressure_over_label)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> activity.getString(R.string.advanced_stepper_pressure_under_label)
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> activity.getString(R.string.advanced_stepper_flow_over_label)
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> activity.getString(R.string.advanced_stepper_flow_under_label)
    }

    private fun formatConditionValue(type: AdvancedCurveProfile.ExitConditionType, value: Int): String = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> formatGrams(value)
        AdvancedCurveProfile.ExitConditionType.TIME -> "$value s"
        AdvancedCurveProfile.ExitConditionType.WATER ->
            if (value % 10 == 0) "${value / 10} mL" else String.format(Locale.ROOT, "%.1f mL", value / 10.0)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
            String.format(Locale.ROOT, "≥ %.1f bar", value / 10.0)
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
            String.format(Locale.ROOT, "≤ %.1f bar", value / 10.0)
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
            String.format(Locale.ROOT, "≥ %.1f mL/s", value / 10.0)
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
            String.format(Locale.ROOT, "≤ %.1f mL/s", value / 10.0)
    }

    private fun formatExitBadge(st: AdvancedCurveProfile.Stage, index: Int): String {
        val isLast = index == profile.stages.lastIndex
        return formatStagePillExitBadge(
            stage = st,
            isLast = isLast,
            singleWeightLabel = { g, finalStage ->
                if (finalStage) activity.getString(R.string.advanced_exit_weight_stop, g)
                else activity.getString(R.string.advanced_exit_weight_cut, g)
            },
            singleTimeLabel = { sec -> activity.getString(R.string.advanced_exit_time_cut, sec) },
            singleWaterLabel = { ml -> activity.getString(R.string.advanced_exit_water_cut, ml) },
        )
    }

    private fun formatGrams(hundredths: Int): String =
        if (hundredths % 100 == 0) "${hundredths / 100} g"
        else String.format(Locale.ROOT, "%.1f g", hundredths / 100.0)

    private fun cardContainer() = LinearLayout(activity).apply {
        orientation = VERTICAL
        background = style.shape(style.surface, outline = true, radius = if (style.studio) 18 else 12)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        keepOwnBackdropTreatment()
    }

    private fun createToolChip(
        tagName: String,
        label: String,
        textColor: Int,
        endIconKind: StudioOpticalIconDrawable.Kind?,
        onClick: () -> Unit,
    ) = Button(activity).apply {
        tag = tagName
        text = label
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        setSingleLine(true)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = TaskTypography.face(activity, 500)
        setTextColor(textColor)
        minHeight = dp(36)
        minimumHeight = dp(36)
        minWidth = 0
        minimumWidth = 0
        val fill = style.shape(style.surface, outline = true, radius = 999)
        background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 24)), fill, fill)
        val endDrawable = endIconKind?.let {
            StudioOpticalIconDrawable(
                kind = it,
                color = textColor,
                sizePx = dp(13),
                strokeWidthPx = 1.5f * density,
            )
        }
        OpticalTextCentering.centerPillButtonWithIcons(
            view = this,
            padStartPx = dp(12),
            padTopPx = dp(6),
            padEndPx = dp(10),
            padBottomPx = dp(6),
            endIcon = endDrawable,
            iconGapPx = dp(5),
            gravity = Gravity.CENTER,
        )
        keepOwnBackdropTreatment()
        setOnClickListener { onClick() }
    }

    private fun createInlineActionPill(
        tagName: String,
        label: String,
        textColor: Int,
        outlined: Boolean,
        onClick: () -> Unit,
    ) = Button(activity).apply {
        tag = tagName
        text = label
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        setSingleLine(true)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(activity, 500)
        setTextColor(textColor)
        minHeight = dp(40)
        minimumHeight = dp(40)
        minWidth = 0
        minimumWidth = 0
        val fill = if (outlined) style.shape(style.page, outline = true, radius = 999)
        else GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(999).toFloat()
        }
        background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(textColor, 28)), fill, fill)
        OpticalTextCentering.centerPillButton(this, dp(10), dp(6), dp(10), dp(6))
        keepOwnBackdropTreatment()
        setOnClickListener { onClick() }
    }

    private fun safetyStepperRow(
        label: String,
        valueView: TextView,
        onMinus: () -> Unit,
        onPlus: () -> Unit,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        val lbl = style.text(label, TaskProductVisualStyle.Type(12, 400, 18), secondary = true).apply {
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        fun miniKey(kind: StudioOpticalIconDrawable.Kind, descRes: Int, click: () -> Unit) = ImageButton(activity).apply {
            setImageDrawable(
                StudioOpticalIconDrawable(
                    kind = kind,
                    color = style.ink,
                    sizePx = dp(16),
                    strokeWidthPx = 1.7f * density,
                ),
            )
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = activity.getString(descRes)
            minimumWidth = dp(44)
            minimumHeight = dp(40)
            setPadding(0, 0, 0, 0)
            val fill = style.shape(style.surface, outline = true, radius = 10)
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 28)), fill, fill)
            setOnClickListener { click() }
        }
        addView(lbl, LayoutParams(0, -2, 1f))
        addView(miniKey(StudioOpticalIconDrawable.Kind.MINUS, R.string.curve_editor_step_minus, onMinus), LayoutParams(dp(44), dp(40)))
        addView(valueView, LayoutParams(dp(60), -2).apply { marginStart = dp(4); marginEnd = dp(4) })
        addView(miniKey(StudioOpticalIconDrawable.Kind.PLUS, R.string.curve_editor_step_plus, onPlus), LayoutParams(dp(44), dp(40)))
    }

    internal object StageStripLayoutSpec {
        const val SCROLL_CLIP_CHILDREN = true
        const val SCROLL_CLIP_TO_PADDING = true
        const val TOP_PADDING_DP = 6
    }

    companion object {
        private const val MAX_DUAL_PILL_CHARS = 16

        private fun formatTenthsCompact(tenths: Int): String =
            if (tenths % 10 == 0) "${tenths / 10}"
            else String.format(Locale.ROOT, "%.1f", tenths / 10.0)

        internal fun formatCompactCondition(type: AdvancedCurveProfile.ExitConditionType, value: Int): String =
            when (type) {
                AdvancedCurveProfile.ExitConditionType.WEIGHT ->
                    if (value % 100 == 0) "${value / 100}g"
                    else String.format(Locale.ROOT, "%.1fg", value / 100.0)
                AdvancedCurveProfile.ExitConditionType.TIME -> "${value}s"
                AdvancedCurveProfile.ExitConditionType.WATER ->
                    if (value % 10 == 0) "${value / 10}mL"
                    else String.format(Locale.ROOT, "%.1fmL", value / 10.0)
                AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
                    "≥${formatTenthsCompact(value)}bar"
                AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                    "≤${formatTenthsCompact(value)}bar"
                AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
                    "≥${formatTenthsCompact(value)}mL/s"
                AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                    "≤${formatTenthsCompact(value)}mL/s"
            }

        /**
         * Formats the second line of a stage pill cleanly with zero dangling "· 或" / "· or".
         * Dual conditions render side-by-side (`≥2bar / 25mL`, `38g / 45s`) and fall back to
         * `$primary +1` only when the pair would exceed the pill's compact width budget.
         */
        internal fun formatStagePillExitBadge(
            stage: AdvancedCurveProfile.Stage,
            isLast: Boolean,
            singleWeightLabel: (formattedGrams: String, isLast: Boolean) -> String,
            singleTimeLabel: (seconds: Int) -> String,
            singleWaterLabel: (formattedMl: String) -> String,
        ): String {
            val sec = stage.secondaryExitCondition
            if (sec != null) {
                val left = formatCompactCondition(stage.exitType, stage.exitValue)
                val right = formatCompactCondition(sec.type, sec.value)
                val combined = "$left / $right"
                return if (combined.length <= MAX_DUAL_PILL_CHARS) combined else "$left +1"
            }
            return when (stage.exitType) {
                AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                    val g = if (stage.exitValue % 100 == 0) "${stage.exitValue / 100} g"
                    else String.format(Locale.ROOT, "%.1f g", stage.exitValue / 100.0)
                    singleWeightLabel(g, isLast)
                }
                AdvancedCurveProfile.ExitConditionType.TIME -> singleTimeLabel(stage.exitValue)
                AdvancedCurveProfile.ExitConditionType.WATER -> {
                    val ml = if (stage.exitValue % 10 == 0) "${stage.exitValue / 10}mL"
                    else String.format(Locale.ROOT, "%.1fmL", stage.exitValue / 10.0)
                    singleWaterLabel(ml)
                }
                AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
                AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                    formatCompactCondition(stage.exitType, stage.exitValue)
            }
        }
    }
}
