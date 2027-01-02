package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import java.util.Locale
import kotlin.math.max

/**
 * Unified editor for Auto Pour-Over (`AUTO_POUR`) and Multi-Curve Choreography (`CUSTOM_GROUP`).
 * Inherits [ThemedActivity] for unified language, palette, PageBackdrop, and app font scaling.
 */
class CurveSequenceEditorActivity : ThemedActivity() {
    companion object {
        const val SEQUENCE_ID = "sequenceId"
        internal const val USE_AFTER_SAVE = "io.openhoyi.mobile.use_after_save"
        internal const val AI_DRAFT = "io.openhoyi.mobile.ai_sequence_draft"
    }

    private var aiDraftToken: String? = null
    private var aiPrefilled = false
    private var aiInitialTitle: String? = null
    private lateinit var style: TaskProductVisualStyle
    private lateinit var editorColors: CurveEditorColors
    private var editingExistingUserId: String? = null
    private var expectedOriginal: CurveSequenceDocument? = null
    private var sequenceId: String = CurveSequenceDocument.newId()
    private var mode: CurveSequenceDocument.Mode = CurveSequenceDocument.Mode.AUTO_POUR
    private var autoConfig: CurveSequenceDocument.AutoPourConfig = CurveSequenceCatalog.Preset.LIGHT_FIVE.config
    private var groupSteps: MutableList<CurveSequenceDocument.GroupStep> = mutableListOf()
    private var groupRepeatCount: Int = 1
    private var targetHundredthsGram: Int = 0
    private var groupDoseTenthsGram: Int? = null
    private var brewNoteText: String = ""
    private var initialDraftSnapshot: String? = null
    private var discardDialog: AlertDialog? = null
    private var expandedStepIndex: Int? = null
    private var lastSyncedAutoConfig: CurveSequenceDocument.AutoPourConfig? = null

    private lateinit var titleInput: EditText
    private lateinit var waveformView: SequenceWaveformView
    private lateinit var summaryMetricsText: TextView
    private lateinit var howItRunsBody: TextView
    private lateinit var decompressionBanner: TextView
    private lateinit var modeSegments: CurveEditorSegments
    private lateinit var controlsContainer: LinearLayout
    private var primaryScroll: ScrollView? = null
    private var secondaryScroll: ScrollView? = null
    private val transientDialogs = mutableListOf<AlertDialog>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        style = TaskProductVisualStyle(this)
        editorColors = CurveEditorColors(this)
        val app = application as MobileApplication
        val store = app.curveSequencesResult.getOrNull()
        val body = style.page(
            this,
            getString(R.string.sequence_editor_title),
            getString(R.string.sequence_editor_subtitle),
        )
        val header = (body.tag as BeanPageRegions).header
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)
        header.protectPhotoSection(style)
        header.getChildAt(0).setOnClickListener { requestExit() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestExit()
        })

        if (store == null) {
            HoyiUi.label(this, HoyiUi.card(this, body), getString(R.string.profiles_unavailable), 17, true)
            return
        }

        val sourceId = intent.getStringExtra(SEQUENCE_ID)
        aiDraftToken = intent.getStringExtra(AI_DRAFT)
        val aiDraft = if (savedInstanceState == null && aiDraftToken != null) {
            AiActionEditorDrafts.getSequence(aiDraftToken)?.takeIf { it.available() }
        } else null
        if (savedInstanceState == null && aiDraftToken != null && aiDraft == null) {
            AiActionEditorDrafts.removeSequence(aiDraftToken)
            showExpiredDraftDialog(finishOnDismiss = true)
            return
        }
        aiPrefilled = savedInstanceState?.getBoolean("aiPrefilled") ?: (aiDraft != null)
        if (savedInstanceState != null) {
            restoreDraftState(savedInstanceState)
        } else if (aiDraft != null) {
            val proposal = aiDraft.proposal
            sequenceId = proposal.after.id
            if (proposal.operation == "replace" && proposal.before != null) {
                editingExistingUserId = proposal.before.id
                expectedOriginal = proposal.before
            }
            aiInitialTitle = proposal.after.name
            loadDocumentFields(proposal.after)
        } else {
            initializeFromSource(sourceId, app, store)
        }
        if (aiPrefilled) {
            val expiredAfterRestore = aiDraftToken != null && AiActionEditorDrafts.getSequence(aiDraftToken)?.available() != true
            style.add(body, style.text(
                getString(if (expiredAfterRestore) R.string.ai_action_draft_expired else R.string.ai_prefill_notice),
                TaskProductVisualStyle.auxiliary,
                "product/sequence-editor/ai-prefill",
                secondary = !expiredAfterRestore,
            ).apply {
                if (expiredAfterRestore) setTextColor(getColor(R.color.mobile_danger))
            })
        }

        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        // Mirror CurveEditorActivity / TaskCurveEditorForm: place the borderless 24sp bold editable title
        // directly in the top header row instead of repeating a static page title above it.
        val words = (0 until header.childCount).map(header::getChildAt).firstOrNull { it is LinearLayout }
        val titleIndex = if (words != null) header.indexOfChild(words) else header.childCount
        if (words != null) header.removeView(words)

        titleInput = EditText(this).apply {
            tag = "product/sequence-editor/name"
            setText(savedInstanceState?.getString("rawTitle") ?: aiInitialTitle ?: initialTitle(sourceId, app))
            hint = getString(R.string.profiles_name)
            background = null
            backgroundTintList = null
            setTextColor(style.ink)
            setHintTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = TaskTypography.face(this@CurveSequenceEditorActivity, 700)
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                setLineHeight(AppTextUnits.pixels(resources, 32f).toInt())
            }
            setSingleLine(true)
            setHorizontallyScrolling(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            inputType = InputType.TYPE_CLASS_TEXT
            setSelectAllOnFocus(true)
            minimumHeight = style.dp(48)
            minHeight = style.dp(48)
            setPaddingRelative(0, style.dp(8), style.dp(8), style.dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshPreviewOnly()
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        header.addView(titleInput, titleIndex, LinearLayout.LayoutParams(0, -2, 1f))
        header.contentDescription = null

        modeSegments = CurveEditorSegments(
            this,
            style,
            getString(R.string.sequence_mode_auto_pour),
            getString(R.string.sequence_mode_custom_group),
        ).apply {
            tag = "product/sequence-editor/mode-tabs"
            compact()
            if (style.studio) colors(style.accent, style.accent, style.onAccent)
            else colors(editorColors.flowFill, editorColors.pressureFill)
            select(mode == CurveSequenceDocument.Mode.CUSTOM_GROUP)
            onSelected = { isGroup ->
                switchMode(if (isGroup) CurveSequenceDocument.Mode.CUSTOM_GROUP else CurveSequenceDocument.Mode.AUTO_POUR)
            }
        }
        val wideHeader = !portrait && resources.configuration.screenWidthDp >= 640
        if (wideHeader) {
            val segWidth = max(modeSegments.requiredWidth() + style.dp(16), style.dp(220))
            header.addView(
                modeSegments,
                LinearLayout.LayoutParams(segWidth, -2).apply { marginStart = style.dp(8) },
            )
        } else {
            body.addView(
                modeSegments,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) },
            )
        }

        val workspace = TaskWorkspaceLayout(
            this,
            supportingWidthFraction = 0.50f,
            supportingMaxWidthDp = 620,
            boundedSecondaryViewport = true,
            unifiedPortrait = true,
        ).apply {
            fillSecondaryViewport = true
        }
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        // Match TaskCurveEditorForm.panel() visual language: rounded surface card on left,
        // transparent grid host on right so wallpaper/page gaps stay crisp between parameter panels.
        val leftCard = style.column("product/sequence-editor/preview").apply {
            background = style.shape(style.surface, true, if (style.studio) 16 else 12)
            setPadding(style.dp(16), style.dp(if (style.studio) 14 else 10), style.dp(16), style.dp(14))
        }
        val rightCard = style.column("product/sequence-editor/controls").apply {
            setPadding(0, 0, 0, style.dp(4))
        }

        val previewHeading = style.text(getString(R.string.profiles_preview), TaskProductVisualStyle.section)
        leftCard.addView(previewHeading, LinearLayout.LayoutParams(-1, -2))

        waveformView = SequenceWaveformView(this, style).apply {
            keepOwnBackdropTreatment()
        }
        leftCard.addView(
            waveformView,
            LinearLayout.LayoutParams(-1, style.dp(if (portrait) 156 else 164)).apply { topMargin = style.dp(6) },
        )

        summaryMetricsText = style.text("", TaskProductVisualStyle.action, "product/sequence-editor/metrics").apply {
            setTextColor(style.accent)
        }
        leftCard.addView(summaryMetricsText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })

        val howTitle = style.text(getString(R.string.sequence_how_heading), TaskProductVisualStyle.section)
        leftCard.addView(howTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })

        howItRunsBody = style.text("", TaskProductVisualStyle.auxiliary, "product/sequence-editor/how-body", true).apply {
            setLineSpacing(style.dp(2).toFloat(), 1f)
        }
        leftCard.addView(howItRunsBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })

        decompressionBanner = style.text("", TaskProductVisualStyle.auxiliary, "product/sequence-editor/decompression-warning").apply {
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            keepOwnBackdropTreatment()
        }
        leftCard.addView(decompressionBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })

        controlsContainer = style.column("product/sequence-editor/controls-inner")
        rightCard.addView(controlsContainer, LinearLayout.LayoutParams(-1, -2))

        if (portrait) {
            workspace.primaryBody.addView(leftCard, LinearLayout.LayoutParams(-1, -2))
            workspace.secondaryBody.addView(rightCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
        } else {
            primaryScroll = ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                addView(leftCard, FrameLayout.LayoutParams(-1, -2))
            }
            secondaryScroll = ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                addView(rightCard, FrameLayout.LayoutParams(-1, -2))
            }
            workspace.primaryBody.addView(primaryScroll, LinearLayout.LayoutParams(-1, -1))
            workspace.secondaryBody.addView(secondaryScroll, LinearLayout.LayoutParams(-1, -1))
        }

        // Fixed bottom action bar styled identically to CurveEditorActivity + TaskCurveEditorForm.actions.
        val actions = style.column("product/sequence-editor/dock").apply {
            setPadding(0, style.dp(8), 0, 0)
            setBackgroundColor(style.page)
            tintPanelForWallpaper(
                (application as MobileApplication).pageBackgrounds,
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
            )
        }
        val actionRow = object : LinearLayout(this) {
            init {
                isBaselineAligned = false
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            override fun onMeasure(w: Int, h: Int) {
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                for (index in 0 until childCount) getChildAt(index).measure(free, free)
                val totalWidth = (0 until childCount).sumOf { getChildAt(it).measuredWidth } + style.dp(8) * (childCount - 1).coerceAtLeast(0)
                val stacked = totalWidth > View.MeasureSpec.getSize(w)
                orientation = if (stacked) VERTICAL else HORIZONTAL
                for (index in 0 until childCount) {
                    (getChildAt(index).layoutParams as LayoutParams).apply {
                        width = if (stacked) -1 else -2
                        marginEnd = if (!stacked && index < childCount - 1) style.dp(8) else 0
                        topMargin = if (stacked && index > 0) style.dp(6) else 0
                    }
                }
                super.onMeasure(w, h)
            }
        }
        style.action(actionRow, getString(R.string.beans_cancel), "product/sequence-editor/cancel", top = 0) {
            requestExit()
        }.apply {
            protectPhotoSection(style)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) }
        }
        style.action(actionRow, getString(R.string.sequence_save_action), "product/sequence-editor/save", top = 0) {
            saveSequence(store, useAfterSave = false)
        }.apply {
            protectPhotoSection(style)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) }
        }
        style.action(
            actionRow,
            getString(R.string.sequence_save_and_use_action),
            "product/sequence-editor/save-and-use",
            primary = true,
            top = 0,
        ) {
            saveSequence(store, useAfterSave = true)
        }.apply {
            keepOwnBackdropTreatment()
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }
        actions.addView(actionRow, LinearLayout.LayoutParams(-1, -2))
        body.addView(actions, LinearLayout.LayoutParams(-1, -2))

        initialDraftSnapshot = savedInstanceState?.getString("initialDraftSnapshot")
            ?: runCatching { currentDraftDocument().encode() }.getOrNull()
        renderAll()
        if (savedInstanceState?.getBoolean("confirmDiscard") == true) requestExit()
    }

    private fun initialTitle(sourceId: String?, app: MobileApplication): String {
        if (sourceId != null) {
            val found = app.curves.find(sourceId)?.sequenceDocument
            if (found != null) {
                return if (found.isPreset) "${found.name} (${getString(R.string.sequence_copy_suffix)})" else found.name
            }
        }
        return getString(R.string.sequence_default_name)
    }

    private fun initializeFromSource(sourceId: String?, app: MobileApplication, store: CurveSequenceStore) {
        val existingUser = sourceId?.takeIf(CurveSequenceDocument::isUserId)?.let(store::find)
        if (existingUser != null) {
            editingExistingUserId = existingUser.id
            expectedOriginal = existingUser
            sequenceId = existingUser.id
            loadDocumentFields(existingUser)
            return
        }
        val presetOrShared = sourceId?.let { app.curves.find(it)?.sequenceDocument }
        if (presetOrShared != null) {
            sequenceId = CurveSequenceDocument.newId()
            loadDocumentFields(presetOrShared)
            return
        }
        sequenceId = CurveSequenceDocument.newId()
        mode = CurveSequenceDocument.Mode.AUTO_POUR
        autoConfig = CurveSequenceCatalog.Preset.LIGHT_FIVE.config
        seedDefaultGroupSteps(app)
    }

    private fun loadDocumentFields(doc: CurveSequenceDocument) {
        mode = doc.mode
        targetHundredthsGram = doc.targetHundredthsGram
        groupDoseTenthsGram = doc.effectiveDoseTenthsGram
        brewNoteText = doc.brewNote.orEmpty()
        doc.autoPour?.let { autoConfig = it }
        doc.customGroup?.let { group ->
            groupRepeatCount = group.groupRepeatCount
            groupSteps = group.steps.toMutableList()
        }
        if (groupSteps.isEmpty()) {
            val converted = doc.toCustomGroupDocument(sequenceId)
            groupSteps = converted.customGroup?.steps.orEmpty().toMutableList()
            lastSyncedAutoConfig = autoConfig
        } else if (doc.mode == CurveSequenceDocument.Mode.AUTO_POUR) {
            lastSyncedAutoConfig = autoConfig
        }
    }

    private fun seedDefaultGroupSteps(app: MobileApplication) {
        if (groupSteps.isNotEmpty()) return
        val tempDoc = CurveSequenceDocument(
            id = sequenceId,
            name = getString(R.string.sequence_default_name),
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = autoConfig,
        ).toCustomGroupDocument(sequenceId)
        val steps = tempDoc.customGroup?.steps.orEmpty()
        if (steps.size >= 2) {
            groupSteps = mutableListOf(
                steps.first().copy(stepName = getString(R.string.sequence_default_step_bloom), repeatCount = 1, restAfterSeconds = 25),
                steps[1].copy(stepName = getString(R.string.sequence_default_step_pulse), repeatCount = 4, restAfterSeconds = 18),
            )
        } else {
            val fallback = app.curves.items.firstOrNull { it.factoryCurve != null }?.let {
                runCatching { CustomCurveDocument.fromLibraryItem(it) }.getOrNull()
            }
            if (fallback != null) {
                groupSteps = mutableListOf(
                    CurveSequenceDocument.GroupStep(fallback.id, fallback.name, fallback, repeatCount = 2, restAfterSeconds = 15)
                )
            }
        }
        lastSyncedAutoConfig = autoConfig
    }

    private fun switchMode(next: CurveSequenceDocument.Mode) {
        if (mode == next) return
        if (next == CurveSequenceDocument.Mode.CUSTOM_GROUP) {
            if (groupSteps.isEmpty() || autoConfig != lastSyncedAutoConfig) {
                val converted = currentDraftDocument().toCustomGroupDocument(sequenceId)
                val convertedSteps = converted.customGroup?.steps.orEmpty()
                if (convertedSteps.isNotEmpty()) {
                    groupSteps = convertedSteps.toMutableList()
                    groupDoseTenthsGram = converted.doseTenthsGram
                    groupRepeatCount = 1
                    expandedStepIndex = null
                } else if (groupSteps.isEmpty()) {
                    seedDefaultGroupSteps(application as MobileApplication)
                }
                lastSyncedAutoConfig = autoConfig
            }
        }
        mode = next
        renderAll()
    }

    private fun currentDraftDocument(): CurveSequenceDocument {
        val cleanName = titleInput.text.toString().trim().ifEmpty { getString(R.string.sequence_default_name) }.take(100)
        val cleanNote = brewNoteText.trim().take(CurveSequenceDocument.MAX_BREW_NOTE_CHARS).ifEmpty { null }
        return when (mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> {
                val safeChangeAt = autoConfig.changeAtPour.coerceIn(2, autoConfig.pours)
                CurveSequenceDocument(
                    id = sequenceId,
                    name = cleanName,
                    targetHundredthsGram = targetHundredthsGram,
                    mode = CurveSequenceDocument.Mode.AUTO_POUR,
                    autoPour = autoConfig.copy(changeAtPour = safeChangeAt),
                    brewNote = cleanNote,
                )
            }
            CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
                if (groupSteps.isEmpty()) seedDefaultGroupSteps(application as MobileApplication)
                val singleStepNeedsLoop = groupSteps.size == 1 && groupSteps[0].repeatCount * groupRepeatCount < 2
                val normalizedSteps = if (singleStepNeedsLoop) {
                    listOf(groupSteps[0].copy(repeatCount = 2))
                } else groupSteps.toList()
                CurveSequenceDocument(
                    id = sequenceId,
                    name = cleanName,
                    targetHundredthsGram = targetHundredthsGram,
                    mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
                    customGroup = CurveSequenceDocument.CustomGroupConfig(
                        steps = normalizedSteps,
                        groupRepeatCount = groupRepeatCount,
                    ),
                    doseTenthsGram = groupDoseTenthsGram,
                    brewNote = cleanNote,
                )
            }
        }
    }

    private fun renderModeTabs() {
        modeSegments.select(mode == CurveSequenceDocument.Mode.CUSTOM_GROUP)
    }

    private fun refreshPreviewOnly() {
        val doc = runCatching { currentDraftDocument().also { it.validate() } }.getOrNull() ?: return
        waveformView.sequence = doc
        val ratioPart = CurveSequencePresentation.ratioText(doc)?.let { " · ${getString(R.string.sequence_metric_ratio, it)}" }.orEmpty()
        val weightPart = if (doc.targetHundredthsGram > 0) {
            " · ${getString(R.string.sequence_metric_cutoff, String.format(Locale.ROOT, "%.0f", doc.targetHundredthsGram / 100.0))}"
        } else ""
        summaryMetricsText.text = getString(
            R.string.sequence_editor_live_metrics,
            doc.totalRunsCount,
            doc.totalPlannedWaterMl,
            doc.estimatedTotalSeconds,
        ) + ratioPart + weightPart
        howItRunsBody.text = CurveSequencePresentation.howItRunsLines(this, doc).joinToString("\n• ", prefix = "• ")
        val risky = doc.hasHighPressureChannelingRisk
        decompressionBanner.text = CurveSequencePresentation.decompressionNotice(this, doc)
        decompressionBanner.setTextColor(
            if (risky) getColor(R.color.mobile_danger) else style.muted
        )
        decompressionBanner.background = if (risky) {
            HoyiUi.shape(this, R.color.mobile_warning_surface, 12, R.color.mobile_warning_border)
        } else {
            style.shape(style.selected, radius = 12)
        }
    }

    private fun renderAll() {
        renderModeTabs()
        controlsContainer.removeAllViews()
        if (mode == CurveSequenceDocument.Mode.AUTO_POUR) {
            buildAutoPourControls(controlsContainer)
        } else {
            buildCustomGroupControls(controlsContainer)
        }
        refreshPreviewOnly()
    }

    private fun buildAutoPourControls(parent: LinearLayout) {
        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            protectPhotoSection(style)
        }
        val presetRow = style.row()
        presetScroll.addView(presetRow)
        parent.addView(presetScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })

        CurveSequenceCatalog.Preset.entries.forEach { preset ->
            val matched = autoConfig == preset.config
            val chip = Button(this).apply {
                text = getString(preset.shortLabelRes)
                style.button(this, outline = true)
                if (style.studio) {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(if (matched) style.accent else style.surface)
                        cornerRadius = style.dp(999).toFloat()
                        if (!matched) setStroke(style.dp(1), style.border)
                    }
                    setTextColor(if (matched) style.onAccent else style.ink)
                    minimumHeight = style.dp(44)
                    minimumWidth = style.dp(48)
                    StudioCapsuleGeometry.applyTo(this, heightDp = 44f, verticalPaddingDp = 6, baseTextMarginDp = 12f)
                } else {
                    if (matched) {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(style.selected)
                            cornerRadius = style.dp(10).toFloat()
                            setStroke(style.dp(1), style.accent)
                        }
                        setTextColor(style.accent)
                    }
                    minimumHeight = style.dp(48)
                    minimumWidth = style.dp(48)
                    setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
                }
                setOnClickListener {
                    autoConfig = preset.config
                    if (editingExistingUserId == null) {
                        titleInput.setText(getString(preset.nameRes))
                    }
                    renderAll()
                }
            }
            presetRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(6) })
        }

        fun addStepperPair(
            leftTitle: String,
            leftValue: String,
            onLeftMinus: () -> Unit,
            onLeftPlus: () -> Unit,
            rightTitle: String,
            rightValue: String,
            onRightMinus: () -> Unit,
            onRightPlus: () -> Unit,
        ) {
            val wide = resources.configuration.screenWidthDp >= (if (style.studio) 520 else 400)
            val container = if (wide) style.row() else style.column()
            val c1 = stepperCell(leftTitle, leftValue, onLeftMinus, onLeftPlus)
            val c2 = stepperCell(rightTitle, rightValue, onRightMinus, onRightPlus)
            if (wide) {
                container.addView(c1, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(5) })
                container.addView(c2, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(5) })
            } else {
                container.addView(c1, LinearLayout.LayoutParams(-1, -2))
                container.addView(c2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
            }
            parent.addView(container, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        }

        val c = autoConfig
        addStepperPair(
            leftTitle = getString(R.string.sequence_field_pours),
            leftValue = "${c.pours}",
            onLeftMinus = {
                val nextPours = (c.pours - 1).coerceAtLeast(2)
                autoConfig = c.copy(pours = nextPours, changeAtPour = c.changeAtPour.coerceIn(2, nextPours))
                renderAll()
            },
            onLeftPlus = {
                autoConfig = c.copy(pours = (c.pours + 1).coerceAtMost(10))
                renderAll()
            },
            rightTitle = getString(R.string.sequence_field_water_per_pour),
            rightValue = "${c.waterPerPourMl} mL",
            onRightMinus = {
                autoConfig = c.copy(waterPerPourMl = (c.waterPerPourMl - 5).coerceAtLeast(15))
                renderAll()
            },
            onRightPlus = {
                autoConfig = c.copy(waterPerPourMl = (c.waterPerPourMl + 5).coerceAtMost(150))
                renderAll()
            },
        )

        val firstPourDisplay = c.firstPourMl?.let { "$it mL" } ?: getString(R.string.sequence_value_same)
        addStepperPair(
            leftTitle = getString(R.string.sequence_field_first_pour),
            leftValue = firstPourDisplay,
            onLeftMinus = {
                val current = c.firstPourMl ?: c.waterPerPourMl
                val next = current - 5
                autoConfig = c.copy(firstPourMl = if (next < 15 || next == c.waterPerPourMl) null else next)
                renderAll()
            },
            onLeftPlus = {
                val current = c.firstPourMl ?: c.waterPerPourMl
                val next = (current + 5).coerceAtMost(150)
                autoConfig = c.copy(firstPourMl = if (next == c.waterPerPourMl) null else next)
                renderAll()
            },
            rightTitle = getString(R.string.sequence_field_flow),
            rightValue = String.format(Locale.ROOT, "%.1f mL/s", c.flowTenthsMlPerSecond / 10.0),
            onRightMinus = {
                autoConfig = c.copy(flowTenthsMlPerSecond = (c.flowTenthsMlPerSecond - 5).coerceAtLeast(15))
                renderAll()
            },
            onRightPlus = {
                autoConfig = c.copy(flowTenthsMlPerSecond = (c.flowTenthsMlPerSecond + 5).coerceAtMost(80))
                renderAll()
            },
        )

        val firstCycleDisplay = c.firstCycleSeconds?.let { "$it s" } ?: getString(R.string.sequence_value_same)
        addStepperPair(
            leftTitle = getString(R.string.sequence_field_cycle_every),
            leftValue = "${c.cycleEverySeconds} s",
            onLeftMinus = {
                autoConfig = c.copy(cycleEverySeconds = (c.cycleEverySeconds - 5).coerceAtLeast(15))
                renderAll()
            },
            onLeftPlus = {
                autoConfig = c.copy(cycleEverySeconds = (c.cycleEverySeconds + 5).coerceAtMost(90))
                renderAll()
            },
            rightTitle = getString(R.string.sequence_field_bloom_cycle),
            rightValue = firstCycleDisplay,
            onRightMinus = {
                val current = c.firstCycleSeconds ?: c.cycleEverySeconds
                val next = current - 5
                autoConfig = c.copy(firstCycleSeconds = if (next < 15 || next == c.cycleEverySeconds) null else next)
                renderAll()
            },
            onRightPlus = {
                val current = c.firstCycleSeconds ?: c.cycleEverySeconds
                val next = (current + 5).coerceAtMost(90)
                autoConfig = c.copy(firstCycleSeconds = if (next == c.cycleEverySeconds) null else next)
                renderAll()
            },
        )

        val laterTempDisplay = c.laterTemperatureC?.let { "$it °C" } ?: getString(R.string.sequence_value_same)
        val minTempC = CurveMetadataInput.temperatureRange.first
        val maxTempC = CurveMetadataInput.temperatureRange.last
        addStepperPair(
            leftTitle = getString(R.string.sequence_field_start_temp),
            leftValue = "${c.startTemperatureC} °C",
            onLeftMinus = {
                autoConfig = c.copy(startTemperatureC = (c.startTemperatureC - 1).coerceAtLeast(minTempC))
                renderAll()
            },
            onLeftPlus = {
                autoConfig = c.copy(startTemperatureC = (c.startTemperatureC + 1).coerceAtMost(maxTempC))
                renderAll()
            },
            rightTitle = getString(R.string.sequence_field_later_temp),
            rightValue = laterTempDisplay,
            onRightMinus = {
                val current = c.laterTemperatureC ?: c.startTemperatureC
                val next = (current - 1).coerceAtLeast(minTempC)
                autoConfig = c.copy(laterTemperatureC = if (next == c.startTemperatureC) null else next)
                renderAll()
            },
            onRightPlus = {
                val current = c.laterTemperatureC ?: c.startTemperatureC
                val next = (current + 1).coerceAtMost(maxTempC)
                autoConfig = c.copy(laterTemperatureC = if (next == c.startTemperatureC) null else next)
                renderAll()
            },
        )

        if (c.laterTemperatureC != null && c.laterTemperatureC != c.startTemperatureC) {
            val changeSec = c.temperatureChangeSeconds ?: 0
            val changeCell = stepperCell(
                title = getString(R.string.sequence_field_change_at),
                value = getString(R.string.sequence_value_pour_at_sec, c.changeAtPour, changeSec),
                onMinus = {
                    autoConfig = c.copy(changeAtPour = (c.changeAtPour - 1).coerceAtLeast(2))
                    renderAll()
                },
                onPlus = {
                    autoConfig = c.copy(changeAtPour = (c.changeAtPour + 1).coerceAtMost(c.pours))
                    renderAll()
                },
            )
            parent.addView(changeCell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        }

        val cutoffDisplay = if (targetHundredthsGram == 0) {
            getString(R.string.sequence_value_by_water)
        } else {
            String.format(Locale.ROOT, "%.0f g", targetHundredthsGram / 100.0)
        }
        addStepperPair(
            leftTitle = getString(R.string.sequence_field_dose),
            leftValue = String.format(Locale.ROOT, "%.1f g", c.doseTenthsGram / 10.0),
            onLeftMinus = {
                autoConfig = c.copy(doseTenthsGram = (c.doseTenthsGram - 5).coerceAtLeast(80))
                renderAll()
            },
            onLeftPlus = {
                autoConfig = c.copy(doseTenthsGram = (c.doseTenthsGram + 5).coerceAtMost(350))
                renderAll()
            },
            rightTitle = getString(R.string.sequence_field_scale_cutoff),
            rightValue = cutoffDisplay,
            onRightMinus = {
                targetHundredthsGram = when {
                    targetHundredthsGram <= 5000 -> 0
                    else -> targetHundredthsGram - 1000
                }
                renderAll()
            },
            onRightPlus = {
                targetHundredthsGram = when {
                    targetHundredthsGram == 0 -> c.totalWaterMl * 100
                    else -> (targetHundredthsGram + 1000).coerceAtMost(50000)
                }
                renderAll()
            },
        )

        val expandBtn = HoyiUi.button(this, parent, getString(R.string.sequence_expand_to_group)) {
            val converted = currentDraftDocument().toCustomGroupDocument(sequenceId)
            groupSteps = converted.customGroup?.steps.orEmpty().toMutableList()
            groupDoseTenthsGram = converted.doseTenthsGram
            groupRepeatCount = 1
            lastSyncedAutoConfig = autoConfig
            expandedStepIndex = null
            mode = CurveSequenceDocument.Mode.CUSTOM_GROUP
            renderAll()
        }.apply {
            style.button(this, outline = true)
            setTextColor(if (style.studio) style.ink else style.accent)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 16 else 14).toFloat()
                setStroke(style.dp(1), if (style.studio) style.border else style.accent, style.dp(5).toFloat(), style.dp(4).toFloat())
            }
            minimumHeight = style.dp(48)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
        }
        expandBtn.tag = "product/sequence-editor/expand-to-group"
    }

    private fun buildCustomGroupControls(parent: LinearLayout) {
        val headerRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            protectPhotoSection(style)
        }
        headerRow.addView(
            style.text(getString(R.string.sequence_steps_heading), TaskProductVisualStyle.section),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        val addStepBtn = HoyiUi.button(this, headerRow, getString(R.string.sequence_add_step)) {
            showAddStepPicker()
        }.apply {
            style.button(this, primary = true)
            keepOwnBackdropTreatment()
            tag = "product/sequence-editor/add-step"
            minimumHeight = style.dp(48)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) }
            isEnabled = groupSteps.size < CurveSequenceDocument.MAX_GROUP_STEPS && currentTotalExpandedRuns() < 20
        }
        parent.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

        groupSteps.forEachIndexed { index, step ->
            val card = style.column("product/sequence-editor/step-$index").apply {
                setPadding(style.dp(14), style.dp(if (style.studio) 12 else 8), style.dp(14), style.dp(12))
                background = style.shape(style.surface, true, if (style.studio) 16 else 12)
            }
            val topLine = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
            val preview = CurveStageParameters.preview(step.curve)
            val maxPressure = preview.stages
                .filter { it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
                .maxOfOrNull { it.target } ?: 0
            val flowStep = preview.hasFlow && maxPressure <= CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR
            val dot = View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(
                        if (maxPressure > CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR) getColor(R.color.mobile_danger)
                        else editorColors.ink(flowStep)
                    )
                }
            }
            topLine.addView(dot, LinearLayout.LayoutParams(style.dp(6), style.dp(6)).apply { marginEnd = style.dp(8) })
            val badge = if (maxPressure > CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR) {
                " · " + getString(R.string.sequence_step_high_pressure_tag)
            } else ""
            val titleLabel = style.text(
                "#${index + 1}  ${step.stepName}$badge",
                TaskProductVisualStyle.action,
            ).apply {
                if (maxPressure > CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR) {
                    setTextColor(getColor(R.color.mobile_danger))
                }
            }
            topLine.addView(titleLabel, LinearLayout.LayoutParams(0, -2, 1f))

            if (index > 0) {
                topLine.addView(smallActionButton("↑", getString(R.string.sequence_step_move_up)) {
                    val item = groupSteps.removeAt(index)
                    groupSteps.add(index - 1, item)
                    renderAll()
                })
            }
            if (index < groupSteps.lastIndex) {
                topLine.addView(smallActionButton("↓", getString(R.string.sequence_step_move_down)) {
                    val item = groupSteps.removeAt(index)
                    groupSteps.add(index + 1, item)
                    renderAll()
                })
            }
            if (groupSteps.size > 1) {
                topLine.addView(smallActionButton("×", getString(R.string.curve_delete)) {
                    groupSteps.removeAt(index)
                    renderAll()
                })
            }
            card.addView(topLine, LinearLayout.LayoutParams(-1, -2))

            val waterMl = step.curve.totalWaterLimitMl ?: max(1, step.curve.assignedWaterTenthsMl / 10)
            val isExpanded = expandedStepIndex == index
            val detailRow = style.row("product/sequence-editor/step-$index/toggle").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    expandedStepIndex = if (isExpanded) null else index
                    renderAll()
                }
            }
            val detail = style.text(
                "${step.curve.temperatureC} °C · $waterMl mL · ${stepStageBrief(preview)}",
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            )
            val editToggleHint = style.text(
                getString(if (isExpanded) R.string.ux_sequence_step_collapse_hint else R.string.ux_sequence_step_edit_hint),
                TaskProductVisualStyle.auxiliary.copy(weight = 500),
                "product/sequence-editor/step-$index/edit-toggle",
            ).apply {
                setTextColor(style.accent)
                setPadding(style.dp(8), style.dp(4), 0, style.dp(4))
            }
            detailRow.addView(detail, LinearLayout.LayoutParams(0, -2, 1f))
            detailRow.addView(editToggleHint, LinearLayout.LayoutParams(-2, -2))
            card.addView(detailRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

            if (isExpanded) {
                val inlineEditor = style.column("task-inline-form").apply {
                    setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(10))
                    background = style.shape(style.page, true, if (style.studio) 12 else 10)
                }
                inlineEditor.addView(
                    style.text(getString(R.string.ux_sequence_step_name_label), TaskProductVisualStyle.auxiliary, secondary = true),
                    LinearLayout.LayoutParams(-1, -2),
                )
                val stepNameInput = EditText(this).apply {
                    tag = "product/sequence-editor/step-$index/name-input"
                    setText(step.stepName)
                    setTextColor(style.ink)
                    setHintTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = TaskTypography.face(this@CurveSequenceEditorActivity, 500)
                    background = style.shape(style.surface, true, 10)
                    setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                    minimumHeight = style.dp(48)
                    setSingleLine(true)
                    inputType = InputType.TYPE_CLASS_TEXT
                    filters = arrayOf(android.text.InputFilter.LengthFilter(40))
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            val nextName = s?.toString()?.trim().orEmpty()
                            if (nextName.isNotEmpty() && index in groupSteps.indices) {
                                val cur = groupSteps[index]
                                groupSteps[index] = cur.copy(
                                    stepName = nextName,
                                    curve = cur.curve.copy(name = nextName),
                                )
                                titleLabel.text = "#${index + 1}  $nextName$badge"
                                refreshPreviewOnly()
                            }
                        }
                        override fun afterTextChanged(s: Editable?) = Unit
                    })
                }
                inlineEditor.addView(stepNameInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })

                val isFlowStep = step.curve.controlMode == CustomCurveDocument.ControlMode.FLOW
                val currentTargetTenths = step.curve.stages.firstOrNull()?.target
                    ?: if (isFlowStep) 35 else 40
                val waterStepper = stepperCell(
                    title = getString(R.string.ux_sequence_step_water_label),
                    value = "$waterMl mL",
                    onMinus = {
                        val updated = SequenceStepEditorHelper.updateWaterMl(step.curve, waterMl - 5)
                        groupSteps[index] = step.copy(curve = updated)
                        renderAll()
                    },
                    onPlus = {
                        val updated = SequenceStepEditorHelper.updateWaterMl(step.curve, waterMl + 5)
                        groupSteps[index] = step.copy(curve = updated)
                        renderAll()
                    },
                    nested = true,
                )
                val targetStepper = stepperCell(
                    title = getString(if (isFlowStep) R.string.ux_sequence_step_flow_label else R.string.ux_sequence_step_pressure_label),
                    value = String.format(Locale.ROOT, "%.1f %s", currentTargetTenths / 10.0, if (isFlowStep) "mL/s" else "bar"),
                    onMinus = {
                        val updated = SequenceStepEditorHelper.updatePrimaryTargetTenths(step.curve, currentTargetTenths - 5)
                        groupSteps[index] = step.copy(curve = updated)
                        renderAll()
                    },
                    onPlus = {
                        val updated = SequenceStepEditorHelper.updatePrimaryTargetTenths(step.curve, currentTargetTenths + 5)
                        groupSteps[index] = step.copy(curve = updated)
                        renderAll()
                    },
                    nested = true,
                )
                val tempStepper = stepperCell(
                    title = getString(R.string.ux_sequence_step_temp_label),
                    value = "${step.curve.temperatureC} °C",
                    onMinus = {
                        val updated = SequenceStepEditorHelper.updateTemperatureC(step.curve, step.curve.temperatureC - 1)
                        groupSteps[index] = step.copy(curve = updated)
                        renderAll()
                    },
                    onPlus = {
                        val updated = SequenceStepEditorHelper.updateTemperatureC(step.curve, step.curve.temperatureC + 1)
                        groupSteps[index] = step.copy(curve = updated)
                        renderAll()
                    },
                    nested = true,
                )
                inlineEditor.addView(waterStepper, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
                inlineEditor.addView(targetStepper, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
                inlineEditor.addView(tempStepper, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
                card.addView(inlineEditor, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
            }

            val wideStep = !style.studio || resources.configuration.screenWidthDp >= 520
            val stepControls = if (wideStep) style.row() else style.column()
            val repeatCell = stepperCell(
                title = getString(R.string.sequence_step_repeat),
                value = "×${step.repeatCount}",
                onMinus = {
                    val next = (step.repeatCount - 1).coerceAtLeast(1)
                    if (groupSteps.size > 1 || next * groupRepeatCount >= 2) {
                        groupSteps[index] = step.copy(repeatCount = next)
                        renderAll()
                    }
                },
                onPlus = {
                    if (currentTotalExpandedRuns() + groupRepeatCount <= 20 && step.repeatCount < 10) {
                        groupSteps[index] = step.copy(repeatCount = step.repeatCount + 1)
                        renderAll()
                    }
                },
                nested = true,
            )
            val restCell = stepperCell(
                title = getString(R.string.sequence_step_rest),
                value = "${step.restAfterSeconds} s",
                onMinus = {
                    groupSteps[index] = step.copy(
                        restAfterSeconds = (step.restAfterSeconds - 5).coerceAtLeast(CurveSequenceDocument.MIN_SETTLE_SECONDS)
                    )
                    renderAll()
                },
                onPlus = {
                    groupSteps[index] = step.copy(restAfterSeconds = (step.restAfterSeconds + 5).coerceAtMost(120))
                    renderAll()
                },
                nested = true,
            )
            if (wideStep) {
                stepControls.addView(repeatCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
                stepControls.addView(restCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
            } else {
                stepControls.addView(repeatCell, LinearLayout.LayoutParams(-1, -2))
                stepControls.addView(restCell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
            }
            card.addView(stepControls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

            parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }

        val wideGlobal = !style.studio || resources.configuration.screenWidthDp >= 520
        val globalRow = if (wideGlobal) style.row() else style.column()
        val groupLoopCell = stepperCell(
            title = getString(R.string.sequence_group_repeat),
            value = "×$groupRepeatCount",
            onMinus = {
                val next = (groupRepeatCount - 1).coerceAtLeast(1)
                val baseRuns = groupSteps.sumOf { it.repeatCount }
                if (baseRuns * next >= 2) {
                    groupRepeatCount = next
                    renderAll()
                }
            },
            onPlus = {
                val baseRuns = groupSteps.sumOf { it.repeatCount }
                if (groupRepeatCount < 5 && baseRuns * (groupRepeatCount + 1) <= 20) {
                    groupRepeatCount++
                    renderAll()
                }
            },
        )
        val cutoffDisplay = if (targetHundredthsGram == 0) {
            getString(R.string.sequence_value_by_water)
        } else {
            String.format(Locale.ROOT, "%.0f g", targetHundredthsGram / 100.0)
        }
        val cutoffCell = stepperCell(
            title = getString(R.string.sequence_field_scale_cutoff),
            value = cutoffDisplay,
            onMinus = {
                targetHundredthsGram = if (targetHundredthsGram <= 5000) 0 else targetHundredthsGram - 1000
                renderAll()
            },
            onPlus = {
                targetHundredthsGram = if (targetHundredthsGram == 0) 22000 else (targetHundredthsGram + 1000).coerceAtMost(50000)
                renderAll()
            },
        )
        if (wideGlobal) {
            globalRow.addView(groupLoopCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
            globalRow.addView(cutoffCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
        } else {
            globalRow.addView(groupLoopCell, LinearLayout.LayoutParams(-1, -2))
            globalRow.addView(cutoffCell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        }
        parent.addView(globalRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        val doseDisplay = groupDoseTenthsGram?.let { String.format(Locale.ROOT, "%.1f g", it / 10.0) }
            ?: getString(R.string.sequence_value_unset)
        val doseCell = stepperCell(
            title = getString(R.string.sequence_field_dose),
            value = doseDisplay,
            onMinus = {
                groupDoseTenthsGram = when (val current = groupDoseTenthsGram) {
                    null -> null
                    in Int.MIN_VALUE..55 -> null
                    else -> (current - 5).coerceAtLeast(50)
                }
                renderAll()
            },
            onPlus = {
                groupDoseTenthsGram = when (val current = groupDoseTenthsGram) {
                    null -> 150
                    else -> (current + 5).coerceAtMost(500)
                }
                renderAll()
            },
        )
        parent.addView(doseCell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })

        val noteCard = style.column("product/sequence-editor/brew-note-card").apply {
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
            background = style.shape(style.surface, true)
        }
        noteCard.addView(
            style.text(getString(R.string.sequence_field_brew_note), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-1, -2),
        )
        val noteInput = EditText(this).apply {
            tag = "product/sequence-editor/brew-note"
            setText(brewNoteText)
            hint = getString(R.string.sequence_field_brew_note_hint)
            setTextColor(style.ink)
            setHintTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = TaskTypography.face(this@CurveSequenceEditorActivity, 400)
            background = style.shape(style.page, true, 10)
            setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(android.text.InputFilter.LengthFilter(CurveSequenceDocument.MAX_BREW_NOTE_CHARS))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    brewNoteText = s?.toString().orEmpty()
                    refreshPreviewOnly()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        noteCard.addView(noteInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        parent.addView(noteCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
    }

    private fun View.topMargin(px: Int) {
        (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px
    }

    private fun currentTotalExpandedRuns(): Int =
        groupSteps.sumOf { it.repeatCount } * groupRepeatCount

    private fun stepStageBrief(preview: CurveStageParameters.Preview): String =
        preview.stages.joinToString("→") { stage ->
            val v = String.format(Locale.ROOT, "%.1f", stage.target / 10.0)
            if (stage.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND) "${v}mL/s" else "${v}bar"
        }

    private fun smallActionButton(symbol: String, description: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = symbol
            contentDescription = description
            tooltipText = description
            style.button(this, outline = true)
            setPadding(0, 0, 0, 0)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minHeight = style.dp(48)
            layoutParams = LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(4) }
            setOnClickListener { onClick() }
        }

    private fun stepperCell(
        title: String,
        value: String,
        onMinus: () -> Unit,
        onPlus: () -> Unit,
        nested: Boolean = false,
    ): LinearLayout = style.row().apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(style.dp(12), style.dp(if (style.studio) 6 else 5), style.dp(6), style.dp(if (style.studio) 6 else 5))
        background = if (nested) style.shape(style.page, true, if (style.studio) 12 else 10)
        else style.shape(style.surface, true, if (style.studio) 16 else 12)
        val textCol = style.column()
        val label = style.text(title, TaskProductVisualStyle.auxiliary, secondary = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val valueText = style.text(value, TaskProductVisualStyle.Type(16, 700, 20)).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            if (style.studio) fontFeatureSettings = "tnum"
        }
        textCol.addView(label, LinearLayout.LayoutParams(-1, -2))
        textCol.addView(valueText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(1) })
        addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(4) })
        fun stepBtn(symbol: String, desc: String, onClick: () -> Unit) = Button(this@CurveSequenceEditorActivity).apply {
            text = symbol
            contentDescription = desc
            style.button(this, outline = true)
            if (style.studio) {
                background = style.shape(if (nested) style.surface else style.page, outline = true, radius = 10)
            }
            setPadding(0, 0, 0, 0)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minHeight = style.dp(48)
            setOnClickListener { onClick() }
        }
        val minus = stepBtn("−", "$title −", onMinus)
        val plus = stepBtn("+", "$title +", onPlus)
        addView(minus, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        addView(plus, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(4) })
    }

    private fun showAddStepPicker() {
        val app = application as MobileApplication
        data class Candidate(
            val label: String,
            val sourceId: String?,
            val stepName: String,
            val curve: CustomCurveDocument,
            val lowPressureFriendly: Boolean,
        )
        val candidates = mutableListOf<Candidate>()
        // Built-in clean single-pour flow building blocks at the top!
        listOf(
            Triple(getString(R.string.sequence_block_bloom_pour), 30, 45),
            Triple(getString(R.string.sequence_block_steady_pour), 40, 50),
            Triple(getString(R.string.sequence_block_fast_pour), 55, 60),
        ).forEachIndexed { idx, (title, flowTenths, waterMl) ->
            val half1 = (waterMl / 2) * 10
            val half2 = (waterMl - waterMl / 2) * 10
            val doc = CustomCurveDocument(
                id = "draft-${java.util.UUID.nameUUIDFromBytes("pour-block-$idx".toByteArray(Charsets.UTF_8))}",
                name = title,
                temperatureC = autoConfig.startTemperatureC,
                targetHundredthsGram = 0,
                controlMode = CustomCurveDocument.ControlMode.FLOW,
                stages = listOf(
                    CustomCurveDocument.Stage(flowTenths, half1),
                    CustomCurveDocument.Stage(flowTenths, half2),
                ),
                totalWaterLimitMl = waterMl,
                configuration = CustomCurveDocument.Configuration(
                    pressureLogic = false,
                    variableFlowLogic = true,
                    firstSegmentFlowMode = true,
                    inactiveStages = listOf(CustomCurveDocument.Stage(0, 0), CustomCurveDocument.Stage(0, 0)),
                ),
            )
            candidates += Candidate(
                label = "★ $title (${String.format(Locale.ROOT, "%.1f", flowTenths / 10.0)} mL/s · $waterMl mL)",
                sourceId = null,
                stepName = title,
                curve = doc,
                lowPressureFriendly = true,
            )
        }
        // Existing single curves from CurveLibrary (exclude advanced weight-first curves)
        app.curves.items.filter { it.sequenceDocument == null && !it.isAdvancedCurve && app.curves.canStart(it) }.forEach { item ->
            val doc = runCatching { CustomCurveDocument.fromLibraryItem(item) }.getOrNull() ?: return@forEach
            if (doc.isAdvancedMode || CustomCurveAdapter.profile(doc, false, 7) == null) return@forEach
            val preview = CurveStageParameters.preview(doc)
            val maxPressure = preview.stages
                .filter { it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
                .maxOfOrNull { it.target } ?: 0
            val friendly = maxPressure <= CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR
            val tagText = if (friendly) {
                getString(R.string.sequence_picker_low_pressure_tag)
            } else {
                getString(R.string.sequence_picker_high_pressure_tag)
            }
            candidates += Candidate(
                label = "${item.name} · $tagText",
                sourceId = item.id,
                stepName = item.name,
                curve = doc,
                lowPressureFriendly = friendly,
            )
        }
        val sorted = candidates.sortedByDescending { it.lowPressureFriendly }
        val dialog = AppDialog.choices(
            this,
            getString(R.string.sequence_add_step),
            sorted.map { it.label },
        ) { which ->
            val chosen = sorted.getOrNull(which) ?: return@choices
            if (groupSteps.size >= CurveSequenceDocument.MAX_GROUP_STEPS || currentTotalExpandedRuns() + groupRepeatCount > 20) return@choices
            groupSteps += CurveSequenceDocument.GroupStep(
                sourceCurveId = chosen.sourceId,
                stepName = chosen.stepName,
                curve = chosen.curve,
                repeatCount = 1,
                restAfterSeconds = 18,
            )
            renderAll()
        }
        transientDialogs += dialog
    }

    private fun saveSequence(store: CurveSequenceStore, useAfterSave: Boolean = false) {
        val app = application as MobileApplication
        if (editingExistingUserId != null && app.curveDeletionGuards.values.any { it(sequenceId) }) {
            transientDialogs += AppDialog.show(
                AlertDialog.Builder(this)
                    .setTitle(R.string.ux_sequence_save_conflict_title)
                    .setMessage(R.string.ux_sequence_save_conflict_message)
                    .setPositiveButton(R.string.ux_sequence_save_as_copy) { _, _ ->
                        val suffix = getString(R.string.ux_sequence_copy_suffix)
                        val curTitle = titleInput.text.toString().trim()
                        if (curTitle.isNotEmpty() && !curTitle.endsWith(suffix)) {
                            titleInput.setText("$curTitle · $suffix".take(100))
                        }
                        sequenceId = CurveSequenceDocument.newId()
                        editingExistingUserId = null
                        expectedOriginal = null
                        saveSequence(store, useAfterSave = false)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .create(),
            )
            return
        }
        val doc = runCatching { currentDraftDocument().also { it.validate() } }.getOrElse {
            Toast.makeText(this, R.string.profiles_save_failed, Toast.LENGTH_LONG).show()
            return
        }
        if (aiDraftToken != null) {
            val draft = AiActionEditorDrafts.getSequence(aiDraftToken)
            if (draft == null || !draft.available()) {
                showExpiredDraftDialog(finishOnDismiss = false)
                return
            }
            val savedResult = runCatching {
                draft.saveFromEditor(doc, store) { id -> app.curveDeletionGuards.values.none { it(id) } }
            }
            val savedDoc = savedResult.getOrNull()
            when {
                savedResult.isSuccess && savedDoc != null -> {
                    app.analytics.trackRecipeImported("create_pour_over", "pour_over", success = true)
                    AiActionEditorDrafts.removeSequence(aiDraftToken)
                    setResult(
                        Activity.RESULT_OK,
                        Intent()
                            .putExtra(CurveEditorActivity.SAVED_CURVE_ID, savedDoc.id)
                            .putExtra(USE_AFTER_SAVE, useAfterSave),
                    )
                    finish()
                }
                savedResult.isSuccess -> {
                    app.analytics.trackRecipeImported("create_pour_over", "pour_over", success = false)
                    showExpiredDraftDialog(finishOnDismiss = false)
                }
                else -> {
                    app.analytics.trackRecipeImported("create_pour_over", "pour_over", success = false)
                    Toast.makeText(this, R.string.profiles_save_failed, Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val saved = runCatching {
            store.save(doc, expectedOriginal)
            doc
        }
        val isNewOrClone = editingExistingUserId == null
        val sourceSeqId = intent.getStringExtra(SEQUENCE_ID)
        val seqSource = if (sourceSeqId != null && CurveSequenceDocument.isPresetId(sourceSeqId)) "clone_template" else "create_pour_over"
        saved.onSuccess {
            if (isNewOrClone) {
                app.analytics.trackRecipeImported(seqSource, "pour_over", success = true)
            }
            setResult(
                Activity.RESULT_OK,
                Intent()
                    .putExtra(CurveEditorActivity.SAVED_CURVE_ID, it.id)
                    .putExtra(USE_AFTER_SAVE, useAfterSave),
            )
            finish()
        }.onFailure {
            if (isNewOrClone) {
                app.analytics.trackRecipeImported(seqSource, "pour_over", success = false)
            }
            Toast.makeText(this, R.string.profiles_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private var expiredDialog: AlertDialog? = null

    private fun showExpiredDraftDialog(finishOnDismiss: Boolean) {
        expiredDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setMessage(R.string.ai_action_draft_expired)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnDismissListener {
            if (expiredDialog === dialog) expiredDialog = null
            if (finishOnDismiss && !isFinishing && !isChangingConfigurations) finish()
        }
        expiredDialog = AppDialog.show(dialog)
    }

    private fun hasUnsavedChanges(): Boolean {
        if (!::titleInput.isInitialized) return false
        val current = runCatching { currentDraftDocument().encode() }.getOrNull() ?: return true
        return initialDraftSnapshot != null && current != initialDraftSnapshot
    }

    private fun requestExit() {
        if (isFinishing || discardDialog?.isShowing == true) return
        if (!hasUnsavedChanges()) {
            finish()
            return
        }
        discardDialog = AppDialog.show(
            AlertDialog.Builder(this)
                .setTitle(R.string.curve_editor_unsaved)
                .setNegativeButton(R.string.curve_editor_discard) { _, _ -> finish() }
                .setPositiveButton(R.string.curve_editor_continue, null)
                .create()
        )
    }

    private fun restoreDraftState(state: Bundle) {
        editingExistingUserId = state.getString("editingExistingUserId")
        expectedOriginal = state.getString("expectedOriginal")?.let { encoded ->
            runCatching { CurveSequenceDocument.decode(encoded) }.getOrNull()
        }
        sequenceId = state.getString("sequenceId") ?: CurveSequenceDocument.newId()
        state.getString("draftDocument")?.let { encoded ->
            runCatching { CurveSequenceDocument.decode(encoded) }.getOrNull()?.let { doc ->
                loadDocumentFields(doc)
            }
        }
        state.getString("savedMode")?.let { m ->
            runCatching { CurveSequenceDocument.Mode.valueOf(m) }.getOrNull()?.let { mode = it }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("aiPrefilled", aiPrefilled)
        outState.putBoolean("confirmDiscard", discardDialog?.isShowing == true)
        outState.putString("initialDraftSnapshot", initialDraftSnapshot)
        outState.putString("editingExistingUserId", editingExistingUserId)
        expectedOriginal?.encode()?.let { outState.putString("expectedOriginal", it) }
        outState.putString("sequenceId", sequenceId)
        outState.putString("savedMode", mode.name)
        if (::titleInput.isInitialized) {
            outState.putString("rawTitle", titleInput.text.toString())
            runCatching { currentDraftDocument().encode() }.getOrNull()?.let {
                outState.putString("draftDocument", it)
            }
        }
    }

    override fun onPause() {
        transientDialogs.forEach { it.dismiss() }
        transientDialogs.clear()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) AiActionEditorDrafts.removeSequence(aiDraftToken)
        expiredDialog?.dismiss()
        expiredDialog = null
        discardDialog?.dismiss()
        super.onDestroy()
    }
}
