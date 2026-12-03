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
    }

    private lateinit var style: TaskProductVisualStyle
    private var editingExistingUserId: String? = null
    private var expectedOriginal: CurveSequenceDocument? = null
    private var sequenceId: String = CurveSequenceDocument.newId()
    private var mode: CurveSequenceDocument.Mode = CurveSequenceDocument.Mode.AUTO_POUR
    private var autoConfig: CurveSequenceDocument.AutoPourConfig = CurveSequenceCatalog.Preset.LIGHT_FIVE.config
    private var groupSteps: MutableList<CurveSequenceDocument.GroupStep> = mutableListOf()
    private var groupRepeatCount: Int = 1
    private var targetHundredthsGram: Int = 0

    private lateinit var titleInput: EditText
    private lateinit var waveformView: SequenceWaveformView
    private lateinit var summaryMetricsText: TextView
    private lateinit var howItRunsBody: TextView
    private lateinit var decompressionBanner: TextView
    private lateinit var autoModeTab: Button
    private lateinit var groupModeTab: Button
    private lateinit var controlsContainer: LinearLayout
    private var primaryScroll: ScrollView? = null
    private var secondaryScroll: ScrollView? = null
    private val transientDialogs = mutableListOf<AlertDialog>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        style = TaskProductVisualStyle(this)
        val app = application as MobileApplication
        val store = app.curveSequencesResult.getOrNull()
        val body = style.page(
            this,
            getString(R.string.sequence_editor_title),
            getString(R.string.sequence_editor_subtitle),
        )
        ((body.tag as BeanPageRegions).header.layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)
        (body.tag as BeanPageRegions).header.getChildAt(0).setOnClickListener { finish() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finish()
        })

        if (store == null) {
            HoyiUi.label(this, HoyiUi.card(this, body), getString(R.string.profiles_unavailable), 17, true)
            return
        }

        val sourceId = intent.getStringExtra(SEQUENCE_ID)
        if (savedInstanceState != null) {
            restoreDraftState(savedInstanceState, store)
        } else {
            initializeFromSource(sourceId, app, store)
        }

        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val workspace = TaskWorkspaceLayout(
            this,
            supportingWidthFraction = 0.48f,
            supportingMaxWidthDp = 580,
            boundedSecondaryViewport = true,
            unifiedPortrait = true,
        ).apply {
            fillSecondaryViewport = true
        }
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        val leftCard = style.column("product/sequence-editor/preview").apply {
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(12))
            protectPhotoSection(style)
        }
        val rightCard = style.column("product/sequence-editor/controls").apply {
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(12))
            protectPhotoSection(style)
        }

        titleInput = EditText(this).apply {
            tag = "product/sequence-editor/name"
            setText(savedInstanceState?.getString("rawTitle") ?: initialTitle(sourceId, app))
            hint = getString(R.string.profiles_name)
            background = null
            backgroundTintList = null
            setTextColor(style.ink)
            setHintTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = TaskTypography.face(this@CurveSequenceEditorActivity, 700)
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                setLineHeight(AppTextUnits.pixels(resources, 30f).toInt())
            }
            setSingleLine(true)
            setHorizontallyScrolling(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            inputType = InputType.TYPE_CLASS_TEXT
            minimumHeight = style.dp(48)
            minHeight = style.dp(48)
            setPaddingRelative(0, style.dp(4), style.dp(8), style.dp(4))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshPreviewOnly()
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        leftCard.addView(titleInput, LinearLayout.LayoutParams(-1, -2))

        val modeBar = style.row("product/sequence-editor/mode-tabs").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        autoModeTab = Button(this).apply {
            text = getString(R.string.sequence_mode_auto_pour)
            tag = "product/sequence-editor/tab-auto"
            minimumHeight = style.dp(48)
            setOnClickListener { switchMode(CurveSequenceDocument.Mode.AUTO_POUR) }
        }
        groupModeTab = Button(this).apply {
            text = getString(R.string.sequence_mode_custom_group)
            tag = "product/sequence-editor/tab-group"
            minimumHeight = style.dp(48)
            setOnClickListener { switchMode(CurveSequenceDocument.Mode.CUSTOM_GROUP) }
        }
        modeBar.addView(autoModeTab, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
        modeBar.addView(groupModeTab, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
        leftCard.addView(modeBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

        waveformView = SequenceWaveformView(this, style).apply {
            keepOwnBackdropTreatment()
        }
        leftCard.addView(
            waveformView,
            LinearLayout.LayoutParams(-1, style.dp(if (portrait) 164 else 172)).apply { topMargin = style.dp(8) },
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
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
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

        val footerDock = TaskActionDock(this, edgeInsetDp = 0, fullWidthContent = true).apply {
            tag = "product/sequence-editor/dock"
            setPadding(0, style.dp(8), 0, 0)
        }
        val footerRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val cancelBtn = HoyiUi.button(this, footerRow, getString(R.string.beans_cancel)) { finish() }.apply {
            style.button(this, outline = true)
            protectPhotoSection(style)
            minimumHeight = style.dp(48)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) }
        }
        val saveBtn = HoyiUi.button(this, footerRow, getString(R.string.sequence_save_action), primary = true) {
            saveSequence(store)
        }.apply {
            style.button(this, primary = true)
            keepOwnBackdropTreatment()
            tag = "product/sequence-editor/save"
            minimumHeight = style.dp(48)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1.4f)
        }
        footerDock.addView(footerRow, LinearLayout.LayoutParams(-1, -2))
        body.addView(footerDock, LinearLayout.LayoutParams(-1, -2))
        cancelBtn.contentDescription = cancelBtn.text

        renderAll()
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
        doc.autoPour?.let { autoConfig = it }
        doc.customGroup?.let { group ->
            groupRepeatCount = group.groupRepeatCount
            groupSteps = group.steps.toMutableList()
        }
        if (groupSteps.isEmpty()) {
            val converted = doc.toCustomGroupDocument(sequenceId)
            groupSteps = converted.customGroup?.steps.orEmpty().toMutableList()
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
    }

    private fun switchMode(next: CurveSequenceDocument.Mode) {
        if (mode == next) return
        if (next == CurveSequenceDocument.Mode.CUSTOM_GROUP && groupSteps.isEmpty()) {
            seedDefaultGroupSteps(application as MobileApplication)
        }
        mode = next
        renderAll()
    }

    private fun currentDraftDocument(): CurveSequenceDocument {
        val cleanName = titleInput.text.toString().trim().ifEmpty { getString(R.string.sequence_default_name) }.take(100)
        return when (mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> {
                val safeChangeAt = autoConfig.changeAtPour.coerceIn(2, autoConfig.pours)
                CurveSequenceDocument(
                    id = sequenceId,
                    name = cleanName,
                    targetHundredthsGram = targetHundredthsGram,
                    mode = CurveSequenceDocument.Mode.AUTO_POUR,
                    autoPour = autoConfig.copy(changeAtPour = safeChangeAt),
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
                )
            }
        }
    }

    private fun renderModeTabs() {
        listOf(
            autoModeTab to (mode == CurveSequenceDocument.Mode.AUTO_POUR),
            groupModeTab to (mode == CurveSequenceDocument.Mode.CUSTOM_GROUP),
        ).forEach { (btn, selected) ->
            style.button(btn, primary = selected, outline = !selected)
            btn.isSelected = selected
        }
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
        parent.addView(style.text(getString(R.string.sequence_presets_heading), TaskProductVisualStyle.section))
        val presetScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val presetRow = style.row()
        presetScroll.addView(presetRow)
        parent.addView(presetScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6); bottomMargin = style.dp(10) })

        CurveSequenceCatalog.Preset.entries.forEach { preset ->
            val chip = Button(this).apply {
                text = getString(preset.shortLabelRes)
                style.button(this, outline = true)
                minimumHeight = style.dp(48)
                minimumWidth = style.dp(48)
                setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
                setOnClickListener {
                    autoConfig = preset.config
                    if (editingExistingUserId == null) {
                        titleInput.setText(getString(preset.nameRes))
                    }
                    renderAll()
                }
            }
            presetRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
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
            val wide = resources.configuration.screenWidthDp >= 400
            val container = if (wide) style.row() else style.column()
            val c1 = stepperCell(leftTitle, leftValue, onLeftMinus, onLeftPlus)
            val c2 = stepperCell(rightTitle, rightValue, onRightMinus, onRightPlus)
            if (wide) {
                container.addView(c1, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
                container.addView(c2, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
            } else {
                container.addView(c1, LinearLayout.LayoutParams(-1, -2))
                container.addView(c2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            }
            parent.addView(container, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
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
        addStepperPair(
            leftTitle = getString(R.string.sequence_field_start_temp),
            leftValue = "${c.startTemperatureC} °C",
            onLeftMinus = {
                autoConfig = c.copy(startTemperatureC = (c.startTemperatureC - 1).coerceAtLeast(80))
                renderAll()
            },
            onLeftPlus = {
                autoConfig = c.copy(startTemperatureC = (c.startTemperatureC + 1).coerceAtMost(99))
                renderAll()
            },
            rightTitle = getString(R.string.sequence_field_later_temp),
            rightValue = laterTempDisplay,
            onRightMinus = {
                val current = c.laterTemperatureC ?: c.startTemperatureC
                val next = (current - 1).coerceAtLeast(80)
                autoConfig = c.copy(laterTemperatureC = if (next == c.startTemperatureC) null else next)
                renderAll()
            },
            onRightPlus = {
                val current = c.laterTemperatureC ?: c.startTemperatureC
                val next = (current + 1).coerceAtMost(99)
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
            parent.addView(changeCell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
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
            groupRepeatCount = 1
            mode = CurveSequenceDocument.Mode.CUSTOM_GROUP
            renderAll()
        }.apply {
            style.button(this, outline = true)
            minimumHeight = style.dp(48)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) }
        }
        expandBtn.tag = "product/sequence-editor/expand-to-group"
    }

    private fun buildCustomGroupControls(parent: LinearLayout) {
        val headerRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        headerRow.addView(
            style.text(getString(R.string.sequence_steps_heading), TaskProductVisualStyle.section),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        val addStepBtn = HoyiUi.button(this, headerRow, getString(R.string.sequence_add_step)) {
            showAddStepPicker()
        }.apply {
            style.button(this, primary = true)
            tag = "product/sequence-editor/add-step"
            minimumHeight = style.dp(48)
            isEnabled = groupSteps.size < 8 && currentTotalExpandedRuns() < 20
        }
        parent.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

        groupSteps.forEachIndexed { index, step ->
            val card = style.column("product/sequence-editor/step-$index").apply {
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                background = style.shape(style.page, true, 12)
            }
            val topLine = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
            val preview = CurveStageParameters.preview(step.curve)
            val maxPressure = preview.stages
                .filter { it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
                .maxOfOrNull { it.target } ?: 0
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
            val detail = style.text(
                "${step.curve.temperatureC} °C · $waterMl mL · ${stepStageBrief(preview)}",
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            )
            card.addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

            val stepControls = style.row().apply { topMargin(style.dp(6)) }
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
            )
            stepControls.addView(repeatCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
            stepControls.addView(restCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
            card.addView(stepControls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })

            parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }

        val globalRow = style.row()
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
        globalRow.addView(groupLoopCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
        globalRow.addView(cutoffCell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
        parent.addView(globalRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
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
    ): LinearLayout = style.column().apply {
        setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
        background = style.shape(style.surface, true, 12)
        val label = style.text(title, TaskProductVisualStyle.auxiliary, secondary = true)
        addView(label, LinearLayout.LayoutParams(-1, -2))
        val row = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val valueText = style.text(value, TaskProductVisualStyle.Type(16, 700, 22)).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(valueText, LinearLayout.LayoutParams(0, -2, 1f))
        val minus = Button(this@CurveSequenceEditorActivity).apply {
            text = "−"
            contentDescription = "$title −"
            style.button(this, outline = true)
            setPadding(0, 0, 0, 0)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minHeight = style.dp(48)
            setOnClickListener { onMinus() }
        }
        val plus = Button(this@CurveSequenceEditorActivity).apply {
            text = "+"
            contentDescription = "$title +"
            style.button(this, outline = true)
            setPadding(0, 0, 0, 0)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minHeight = style.dp(48)
            setOnClickListener { onPlus() }
        }
        row.addView(minus, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(4) })
        row.addView(plus, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(4) })
        addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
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
        // Existing single curves from CurveLibrary
        app.curves.items.filter { it.sequenceDocument == null && app.curves.canStart(it) }.forEach { item ->
            val doc = runCatching { CustomCurveDocument.fromLibraryItem(item) }.getOrNull() ?: return@forEach
            if (CustomCurveAdapter.profile(doc, false, 7) == null) return@forEach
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
            if (groupSteps.size >= 8 || currentTotalExpandedRuns() + groupRepeatCount > 20) return@choices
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

    private fun saveSequence(store: CurveSequenceStore) {
        val app = application as MobileApplication
        if (editingExistingUserId != null && app.curveDeletionGuards.values.any { it(sequenceId) }) {
            Toast.makeText(this, R.string.curve_delete_in_use, Toast.LENGTH_LONG).show()
            return
        }
        val doc = runCatching { currentDraftDocument().also { it.validate() } }.getOrElse {
            Toast.makeText(this, R.string.profiles_save_failed, Toast.LENGTH_LONG).show()
            return
        }
        val saved = runCatching {
            store.save(doc, expectedOriginal)
            doc
        }
        saved.onSuccess {
            setResult(Activity.RESULT_OK, Intent().putExtra(CurveEditorActivity.SAVED_CURVE_ID, it.id))
            finish()
        }.onFailure {
            Toast.makeText(this, R.string.profiles_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun restoreDraftState(state: Bundle, store: CurveSequenceStore) {
        editingExistingUserId = state.getString("editingExistingUserId")
        expectedOriginal = editingExistingUserId?.let(store::find)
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
        outState.putString("editingExistingUserId", editingExistingUserId)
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
}
