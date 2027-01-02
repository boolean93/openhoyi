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

    var profile: AdvancedCurveProfile = AdvancedCurveCatalog.templates().first().profile
        private set
    var temperatureC: Int = 93
        private set
    var selectedStageIndex: Int = 0
        private set
    private var safetyExpanded = false
    private var overlayState = ManualExtractEditorOverlayState()

    var onGranularitySelected: ((ExtractionGranularity) -> Unit)? = null
    var onOverlayStateChanged: ((ManualExtractEditorOverlayState) -> Unit)? = null

    private val canvasView = AdvancedCurveCanvasView(activity, style).apply {
        tag = "product/form/curve-editor/advanced-canvas"
    }

    /** Phone-only slot where CurveEditorActivity hosts the Roast Category chip + Info button. */
    val categorySlot = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    private val noScaleNoticeBanner: LinearLayout
    private val dragHintView: TextView
    private val overlayToggleBtn: Button
    private val granularityBar: LinearLayout
    private val granularityTrack: StudioTrackSegmentsView<ExtractionGranularity>
    private val bentoStrip: StudioBentoSummaryStrip
    private val stageStripScroll: HorizontalScrollView
    private val stageStripRow: LinearLayout
    private val addStageBtn: Button

    // Focused stage instrument card views
    private val stageHeading: TextView
    private val stageDuplicateBtn: Button
    private val stageDeleteBtn: Button
    private val actionMetaText: TextView
    private val actionTrack: StudioTrackSegmentsView<AdvancedCurveProfile.StageAction>
    private val heroDotMatrix: StudioDotMatrixView
    private val heroUnitText: TextView
    private val heroRangeTag: TextView
    private val targetStepper: StudioIntegratedStepperView
    private val bloomInfoBox: TextView
    private val exitConditionHeading: TextView
    private val exitTrack: StudioTrackSegmentsView<AdvancedCurveProfile.ExitConditionType>
    private val exitStepper: StudioIntegratedStepperView
    private val exitHintText: TextView
    private val safetyToggleBtn: Button
    private val safetyDrawer: LinearLayout
    private val safetyTimeoutValue: TextView
    private val safetyWaterValue: TextView
    private val safetyResetBtn: Button

    init {
        orientation = VERTICAL
        tag = "product/form/curve-editor/advanced-pane"

        // 1. Phone / Narrow Scrollable Tool Sub-Row: [Category ▾] [Templates ▾] [App Only ⓘ] [ⓘ]
        // (On wideLandscape, Category, Templates, and App Only live in the top header bar.)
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
            toolBar.addView(templatesPill, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            toolBar.addView(appOnlyPill, LayoutParams(-2, -2))
            toolScroll.addView(toolBar)
            addView(toolScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        // 1.5 Optional scale-less manual extract single-line dismissible notice (hidden when scale present)
        noScaleNoticeBanner = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            tag = "product/form/curve-editor/manual-extract-no-scale-notice"
            visibility = View.GONE
            minimumHeight = dp(36)
            setPadding(dp(12), dp(4), dp(4), dp(4))
            background = style.shape(style.surface, outline = true, radius = if (style.studio) 12 else 10)
            keepOwnBackdropTreatment()

            val infoIcon = ImageView(activity).apply {
                setImageDrawable(
                    StudioOpticalIconDrawable(
                        kind = StudioOpticalIconDrawable.Kind.INFO_I,
                        color = style.muted,
                        sizePx = dp(14),
                        strokeWidthPx = 1.4f * density,
                    ),
                )
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val noticeText = TextView(activity).apply {
                text = activity.getString(R.string.manual_extract_no_scale_notice)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = TaskTypography.face(activity, 400)
                setTextColor(style.muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
            }
            val dismissBtn = ImageButton(activity).apply {
                tag = "product/form/curve-editor/manual-extract-no-scale-dismiss"
                contentDescription = activity.getString(R.string.manual_extract_notice_dismiss)
                setImageDrawable(
                    StudioOpticalIconDrawable(
                        kind = StudioOpticalIconDrawable.Kind.CLOSE_X,
                        color = style.muted,
                        sizePx = dp(12),
                        strokeWidthPx = 1.5f * density,
                    ),
                )
                scaleType = ImageView.ScaleType.CENTER
                background = null
                minimumWidth = dp(36)
                minimumHeight = dp(36)
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    overlayState = overlayState.onDismissNoScaleNotice()
                    renderOverlayChrome()
                    onOverlayStateChanged?.invoke(overlayState)
                }
            }
            addView(infoIcon, LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
            addView(noticeText, LayoutParams(0, -2, 1f))
            addView(dismissBtn, LayoutParams(dp(36), dp(36)))
        }
        addView(noScaleNoticeBanner, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // 2. Unified 4-Column Bento Summary Strip (2x2 on phone), monochrome warm-gray (zero green)
        bentoStrip = StudioBentoSummaryStrip(
            context = activity,
            style = style,
            wideLandscape = wideLandscape,
            onTemperatureTap = { openGlobalTemperatureDialog() },
            onTargetTap = { selectStage(profile.stages.lastIndex, scrollStrip = true) },
        )
        addView(bentoStrip, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // 3. Left Canvas Card + Horizontal Stage Strip (with top-right optical `×`) + Pinned `+ 加段`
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
            OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
        }
        val dragHint = TextView(activity).apply {
            text = activity.getString(R.string.advanced_canvas_drag_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = TaskTypography.face(activity, 400)
            setTextColor(style.muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            OpticalTextCentering.centerChildLabel(this, Gravity.END or Gravity.CENTER_VERTICAL)
        }
        dragHintView = dragHint
        overlayToggleBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-overlay-toggle"
            text = activity.getString(R.string.advanced_actual_overlay_toggle)
            contentDescription = activity.getString(R.string.advanced_actual_overlay_toggle_desc)
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = TaskTypography.face(activity, 500)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(34)
            minimumHeight = dp(34)
            visibility = View.GONE
            keepOwnBackdropTreatment()
            setOnClickListener {
                overlayState = overlayState.onToggleActualOverlay()
                canvasView.showActualOverlay = overlayState.showActualOverlay
                renderOverlayChrome()
                onOverlayStateChanged?.invoke(overlayState)
            }
        }
        canvasHeader.addView(canvasTitle, LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        canvasHeader.addView(dragHint, LayoutParams(-2, -2))
        canvasHeader.addView(overlayToggleBtn, LayoutParams(-2, -2).apply { marginStart = dp(8) })
        leftCard.addView(canvasHeader, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        if (wideLandscape) {
            leftCard.addView(canvasView, LayoutParams(-1, 0, 1f))
        } else {
            leftCard.addView(canvasView, LayoutParams(-1, dp(184)))
        }

        // Manual-extract 3-level granularity switcher at bottom edge of canvas (auto-hides on any manual edit)
        granularityTrack = StudioTrackSegmentsView(
            context = activity,
            style = style,
            items = listOf(
                ExtractionGranularity.SIMPLE to activity.getString(R.string.manual_extract_granularity_simple),
                ExtractionGranularity.STANDARD to activity.getString(R.string.manual_extract_granularity_standard),
                ExtractionGranularity.DETAILED to activity.getString(R.string.manual_extract_granularity_detailed),
            ),
            tagPrefix = "product/form/curve-editor/granularity",
        ).apply {
            onSelected = { next ->
                val updated = overlayState.onSelectGranularity(next)
                if (updated != overlayState) {
                    overlayState = updated
                    onOverlayStateChanged?.invoke(overlayState)
                    onGranularitySelected?.invoke(next)
                }
            }
        }
        granularityBar = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            tag = "product/form/curve-editor/manual-extract-granularity-bar"
            visibility = View.GONE
            if (wideLandscape) {
                val fitLabel = TextView(activity).apply {
                    text = activity.getString(R.string.manual_extract_granularity_label)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = TaskTypography.face(activity, 500)
                    setTextColor(style.muted)
                    setSingleLine(true)
                    OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
                }
                addView(fitLabel, LayoutParams(-2, -2).apply { marginEnd = dp(10) })
                addView(granularityTrack, LayoutParams(0, -2, 1f))
            } else {
                addView(granularityTrack, LayoutParams(-1, -2))
            }
        }
        leftCard.addView(granularityBar, LayoutParams(-1, -2).apply { topMargin = dp(4) })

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
        rightCard.addView(stageTitleRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Action label + live meta caption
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
        ).apply {
            onSelected = { changeStageAction(it) }
        }
        rightCard.addView(actionTrack, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Hero 5x7 LED Dot-Matrix Readout Row (matching Home StudioBoilerPanel; always visible for stable height)
        val dotRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
            isBaselineAligned = false
            setPadding(0, dp(2), 0, dp(4))
        }
        heroDotMatrix = StudioDotMatrixView(
            context = activity,
            dotPitchSp = if (wideLandscape) 5.2f else 4.6f,
            dotColor = style.ink,
            alignStart = true,
        ).apply {
            tag = "product/form/curve-editor/advanced-hero-dots"
            value = "9.0"
        }
        heroUnitText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            includeFontPadding = false
            setPadding(0, 0, 0, dp(2))
        }
        val dotLeftWrap = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.START
            isBaselineAligned = false
            addView(heroDotMatrix, LayoutParams(-2, -2))
            addView(heroUnitText, LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        heroRangeTag = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = TaskTypography.face(activity, 500)
            setTextColor(style.muted)
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            minHeight = dp(26)
            minimumHeight = dp(26)
            background = style.shape(style.page, outline = true, radius = 999)
            OpticalTextCentering.centerPillButton(this, dp(10), dp(4), dp(10), dp(4))
            keepOwnBackdropTreatment()
        }
        dotRow.addView(dotLeftWrap, LayoutParams(0, -2, 1f))
        dotRow.addView(heroRangeTag, LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginStart = dp(8)
        })
        rightCard.addView(dotRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Primary Integrated Rounded Stepper Trough (Home Boiler Sibling)
        targetStepper = StudioIntegratedStepperView(
            context = activity,
            style = style,
            compact = false,
            centerTag = "product/form/curve-editor/advanced-target-value",
            minusDesc = activity.getString(R.string.curve_editor_step_minus),
            plusDesc = activity.getString(R.string.curve_editor_step_plus),
            onMinus = { stepStageTarget(-1) },
            onPlus = { stepStageTarget(1) },
            onCenterTap = { openTargetInputDialog() },
        )
        rightCard.addView(targetStepper, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Bloom quiet amber resting box (replaces targetStepper while keeping height steady)
        bloomInfoBox = style.text(
            activity.getString(R.string.advanced_bloom_info),
            TaskProductVisualStyle.Type(12, 400, 18),
        ).apply {
            setTextColor(bloomColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = dp(54)
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(if (dark) 0x22F59E0B else 0x16D97706)
                setStroke(dp(1).coerceAtLeast(1), if (dark) 0x55F59E0B else 0x4AD97706)
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }
        rightCard.addView(bloomInfoBox, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Hairline divider between Action & Exit Condition
        rightCard.addView(
            View(activity).apply {
                setBackgroundColor(style.border)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(10) },
        )

        // Exit condition dynamic heading + Full-pill sliding-track Exit Selector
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
                AdvancedCurveProfile.ExitConditionType.WEIGHT to activity.getString(R.string.advanced_exit_weight),
                AdvancedCurveProfile.ExitConditionType.TIME to activity.getString(R.string.advanced_exit_time),
                AdvancedCurveProfile.ExitConditionType.WATER to activity.getString(R.string.advanced_exit_water),
            ),
            tagPrefix = "product/form/curve-editor/exit",
        ).apply {
            onSelected = { changeExitType(it) }
        }
        rightCard.addView(exitTrack, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        // Compact Integrated Stepper for Exit Value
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
        )
        rightCard.addView(exitStepper, LayoutParams(-1, -2))

        exitHintText = style.text("", TaskProductVisualStyle.Type(11, 400, 16), secondary = true).apply {
            setPadding(dp(2), dp(6), dp(2), 0)
        }
        rightCard.addView(exitHintText, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        // Collapsible silent safety guard row
        safetyToggleBtn = Button(activity).apply {
            tag = "product/form/curve-editor/advanced-safety-toggle"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = TaskTypography.face(activity, 400)
            setTextColor(style.muted)
            background = null
            minHeight = dp(48)
            minimumHeight = dp(48)
            OpticalTextCentering.centerPillButton(this, dp(2), dp(8), dp(2), dp(8), Gravity.START or Gravity.CENTER_VERTICAL)
            setOnClickListener {
                safetyExpanded = !safetyExpanded
                renderSafetyRow()
            }
        }
        rightCard.addView(safetyToggleBtn, LayoutParams(-1, -2))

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

    fun bindActualShotOverlay(trace: ActualShotOverlayTrace?, state: ManualExtractEditorOverlayState) {
        overlayState = state.copy(hasOverlayTrace = trace != null)
        canvasView.actualOverlayTrace = trace
        canvasView.showActualOverlay = overlayState.showActualOverlay
        renderOverlayChrome()
    }

    fun markUserManualEdit() {
        val next = overlayState.onUserManualEdit()
        if (next != overlayState) {
            overlayState = next
            renderOverlayChrome()
            onOverlayStateChanged?.invoke(overlayState)
        }
    }

    private fun renderOverlayChrome() {
        noScaleNoticeBanner.visibility = if (overlayState.showNoScaleNotice) View.VISIBLE else View.GONE
        granularityBar.visibility = if (overlayState.showGranularityBar) View.VISIBLE else View.GONE
        if (overlayState.showGranularityBar) {
            granularityTrack.select(overlayState.granularity, animate = false)
        }
        val showToggle = overlayState.showOverlayToggle
        overlayToggleBtn.visibility = if (showToggle) View.VISIBLE else View.GONE
        dragHintView.visibility = if (!wideLandscape && showToggle) View.GONE else View.VISIBLE
        if (showToggle) {
            val active = overlayState.showActualOverlay
            val vInset = dp(4) // 34dp touch height -> crisp 26dp monochrome warm-gray micro-capsule
            val fillColor = when {
                active && dark -> 0xFF2B2B30.toInt()
                active -> 0xFF18181B.toInt()
                else -> style.page
            }
            val borderColor = when {
                active && dark -> 0xFF52525B.toInt()
                active -> 0xFF18181B.toInt()
                else -> style.border
            }
            val inkColor = when {
                active -> 0xFFF4F4F5.toInt()
                else -> style.muted
            }
            val pill = GradientDrawable().apply {
                setColor(fillColor)
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1).coerceAtLeast(1), borderColor)
            }
            val insetPill = android.graphics.drawable.InsetDrawable(pill, 0, vInset, 0, vInset)
            overlayToggleBtn.background = RippleDrawable(
                ColorStateList.valueOf(wallpaperTint(if (active) Color.WHITE else style.ink, 32)),
                insetPill,
                insetPill,
            )
            overlayToggleBtn.setTextColor(inkColor)
            overlayToggleBtn.alpha = if (active) 1f else 0.82f
            overlayToggleBtn.isSelected = active
            val hPad = dp(StudioCapsuleGeometry.textPaddingDp(26f, 8f))
            OpticalTextCentering.centerPillButton(overlayToggleBtn, hPad, vInset, hPad, vInset)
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
        markUserManualEdit()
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
                .setTitle(
                    when (st.exitType) {
                        AdvancedCurveProfile.ExitConditionType.WEIGHT -> R.string.advanced_exit_weight
                        AdvancedCurveProfile.ExitConditionType.TIME -> R.string.advanced_exit_time
                        AdvancedCurveProfile.ExitConditionType.WATER -> R.string.advanced_exit_water
                    },
                )
                .setView(wrap)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val parsed = runCatching { CurveDraftNumber.parse(input.text.toString(), scale) }.getOrNull() ?: return@setPositiveButton
                    val clamped = when (st.exitType) {
                        AdvancedCurveProfile.ExitConditionType.WEIGHT ->
                            ((parsed + 5) / 10 * 10).coerceIn(minAllowedWeightFor(selectedStageIndex), AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)
                        AdvancedCurveProfile.ExitConditionType.TIME ->
                            parsed.coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC)
                        AdvancedCurveProfile.ExitConditionType.WATER ->
                            ((parsed + 5) / 10 * 10).coerceIn(AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS, AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS)
                    }
                    updateStage(selectedStageIndex) { it.copy(exitValue = clamped) }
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

        // Update 4-column Bento summary strip (strictly monochrome/warm-gray, dynamic final target label)
        val lastStage = profile.stages.lastOrNull()
        val (targetTitleRes, targetValueText) = when (lastStage?.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT ->
                R.string.advanced_bento_target_label to formatGrams(lastStage.exitValue)
            AdvancedCurveProfile.ExitConditionType.TIME ->
                R.string.advanced_bento_final_time_label to "${lastStage.exitValue} s"
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                val ml = if (lastStage.exitValue % 10 == 0) "${lastStage.exitValue / 10} mL"
                else String.format(Locale.ROOT, "%.1f mL", lastStage.exitValue / 10.0)
                R.string.advanced_bento_final_water_label to ml
            }
            null -> R.string.advanced_bento_target_label to "—"
        }
        val cutModeText = activity.getString(
            if (profile.requiresScale) R.string.advanced_cut_mode_weight else R.string.advanced_cut_mode_time_water,
        )
        bentoStrip.bind(
            tempTitle = activity.getString(R.string.advanced_bento_temp_label),
            tempText = "$temperatureC °C",
            stagesTitle = activity.getString(R.string.advanced_bento_stages_label),
            stagesText = "${profile.stages.size} / ${AdvancedCurveProfile.MAX_STAGES}",
            cutTitle = activity.getString(R.string.advanced_bento_cut_label),
            cutText = cutModeText,
            targetTitle = activity.getString(targetTitleRes),
            targetText = targetValueText,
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

        actionMetaText.text = activity.getString(
            when (st.action) {
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT -> R.string.advanced_action_meta_pressure_const
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> R.string.advanced_action_meta_pressure_follow
                AdvancedCurveProfile.StageAction.FLOW -> R.string.advanced_action_meta_flow
                AdvancedCurveProfile.StageAction.BLOOM -> R.string.advanced_action_meta_bloom
            },
        )
        actionTrack.select(st.action, animate = false)

        if (st.action == AdvancedCurveProfile.StageAction.BLOOM) {
            // Keep 5x7 dot-matrix readout alive in Bloom (displaying soak seconds) so card height never jumps!
            heroDotMatrix.setDotColor(bloomColor)
            heroDotMatrix.value = st.exitValue.toString()
            heroUnitText.text = "s"
            heroUnitText.setTextColor(bloomColor)
            heroRangeTag.text = activity.getString(R.string.advanced_bloom_range_tag)
            heroRangeTag.setTextColor(bloomColor)
            heroRangeTag.background = GradientDrawable().apply {
                setColor(if (dark) 0x24F59E0B else 0x16D97706)
                setStroke(dp(1).coerceAtLeast(1), if (dark) 0x66F59E0B else 0x55D97706)
                cornerRadius = dp(999).toFloat()
            }
            OpticalTextCentering.centerPillButton(heroRangeTag, dp(10), dp(4), dp(10), dp(4))
            targetStepper.visibility = View.GONE
            bloomInfoBox.visibility = View.VISIBLE
        } else {
            val isFlow = st.action == AdvancedCurveProfile.StageAction.FLOW
            val numStr = String.format(Locale.ROOT, "%.1f", st.targetTenths / 10.0)
            val unitStr = if (isFlow) "mL/s" else "bar"
            heroDotMatrix.setDotColor(style.ink)
            heroDotMatrix.value = numStr
            heroUnitText.text = unitStr
            heroUnitText.setTextColor(style.muted)
            heroRangeTag.text = if (isFlow) "1.0–10.0 mL/s" else "1.0–12.0 bar"
            heroRangeTag.setTextColor(style.muted)
            heroRangeTag.background = style.shape(style.page, outline = true, radius = 999)
            OpticalTextCentering.centerPillButton(heroRangeTag, dp(10), dp(4), dp(10), dp(4))

            targetStepper.visibility = View.VISIBLE
            bloomInfoBox.visibility = View.GONE
            targetStepper.bind(
                label = activity.getString(
                    if (isFlow) R.string.advanced_stepper_flow_label else R.string.advanced_stepper_pressure_label,
                ),
                value = "$numStr $unitStr",
                enabled = true,
            )
        }

        // Exit condition heading & track
        exitConditionHeading.text = activity.getString(
            if (isLast) R.string.advanced_exit_condition_final_label else R.string.advanced_exit_condition_label,
        )
        val isBloom = st.action == AdvancedCurveProfile.StageAction.BLOOM
        exitTrack.setOptionEnabled(AdvancedCurveProfile.ExitConditionType.WEIGHT, !isBloom)
        exitTrack.setOptionEnabled(AdvancedCurveProfile.ExitConditionType.WATER, !isBloom)
        exitTrack.setOptionEnabled(AdvancedCurveProfile.ExitConditionType.TIME, true)
        exitTrack.select(st.exitType, animate = false)

        // Exit stepper & contextual guidance
        when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                exitStepper.bind(
                    label = activity.getString(
                        if (isLast) R.string.advanced_stepper_final_weight_label else R.string.advanced_stepper_weight_label,
                    ),
                    value = formatGrams(st.exitValue),
                )
                val minW = minAllowedWeightFor(idx)
                exitHintText.text = when {
                    isLast -> activity.getString(R.string.advanced_hint_final_weight_stop)
                    st.isFirstDropWeight -> activity.getString(R.string.advanced_hint_first_drop)
                    else -> activity.getString(R.string.advanced_hint_monotonic_weight, formatGrams(minW))
                }
                exitHintText.visibility = View.VISIBLE
            }
            AdvancedCurveProfile.ExitConditionType.TIME -> {
                exitStepper.bind(
                    label = activity.getString(
                        if (isBloom) R.string.advanced_exit_bloom_time_label else R.string.advanced_stepper_time_label,
                    ),
                    value = "${st.exitValue} s",
                )
                exitHintText.visibility = View.GONE
            }
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                val mlStr = if (st.exitValue % 10 == 0) "${st.exitValue / 10} mL"
                else String.format(Locale.ROOT, "%.1f mL", st.exitValue / 10.0)
                exitStepper.bind(
                    label = activity.getString(R.string.advanced_stepper_water_label),
                    value = mlStr,
                )
                exitHintText.visibility = View.GONE
            }
        }

        renderSafetyRow()
    }

    private fun renderSafetyRow() {
        val idx = selectedStageIndex.coerceIn(0, profile.stages.lastIndex)
        val st = profile.stages[idx]
        val timeout = profile.effectiveSafetyTimeoutSeconds(idx)
        val water = profile.effectiveSafetyWaterMl(idx)
        val custom = st.safetyTimeoutSeconds != null || st.safetyWaterMl != null
        val tag = activity.getString(if (custom) R.string.advanced_safety_custom_tag else R.string.advanced_safety_auto_tag)
        val baseLabel = activity.getString(R.string.advanced_safety_toggle_line, timeout, water, tag, "").trimEnd()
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
            padStartPx = dp(2),
            padTopPx = dp(8),
            padEndPx = dp(2),
            padBottomPx = dp(8),
            gravity = Gravity.START or Gravity.CENTER_VERTICAL,
        )
        safetyDrawer.visibility = if (safetyExpanded) View.VISIBLE else View.GONE
        safetyTimeoutValue.text = "${timeout}s"
        safetyWaterValue.text = "${water}mL"
        safetyResetBtn.visibility = if (custom) View.VISIBLE else View.GONE
    }

    private fun formatExitBadge(st: AdvancedCurveProfile.Stage, index: Int): String {
        val isLast = index == profile.stages.lastIndex
        return when (st.exitType) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                val g = formatGrams(st.exitValue)
                if (isLast) activity.getString(R.string.advanced_exit_weight_stop, g)
                else activity.getString(R.string.advanced_exit_weight_cut, g)
            }
            AdvancedCurveProfile.ExitConditionType.TIME -> activity.getString(R.string.advanced_exit_time_cut, st.exitValue)
            AdvancedCurveProfile.ExitConditionType.WATER -> {
                val ml = if (st.exitValue % 10 == 0) "${st.exitValue / 10}mL"
                else String.format(Locale.ROOT, "%.1fmL", st.exitValue / 10.0)
                activity.getString(R.string.advanced_exit_water_cut, ml)
            }
        }
    }

    private fun formatGrams(hundredths: Int): String =
        if (hundredths % 100 == 0) "${hundredths / 100} g"
        else String.format(Locale.ROOT, "%.1f g", hundredths / 100.0)

    private fun cardContainer() = LinearLayout(activity).apply {
        orientation = VERTICAL
        background = style.shape(style.surface, outline = true, radius = if (style.studio) 18 else 12)
        setPadding(dp(14), dp(12), dp(14), dp(12))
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
}
