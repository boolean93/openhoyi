package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback

class CurveEditorActivity : ThemedActivity() {
    private class FieldFailure(val key: String, val label: Int) : IllegalArgumentException()
    companion object {
        const val CURVE_ID = "curveId"
        internal const val AI_DRAFT = "io.openhoyi.mobile.ai_curve_draft"
        internal const val SAVED_CURVE_ID = "io.openhoyi.mobile.saved_curve_id"
        internal const val IMPORTED_DOCUMENT = "io.openhoyi.mobile.imported_curve_document"
        internal const val DECENT_IMPORT_REPORT = "io.openhoyi.mobile.decent_import_report"
        internal const val IMPORT_SOURCE = "io.openhoyi.mobile.import_source"
    }

    private var aiDraftToken: String? = null
    private var aiDraftKind: AiCurveCard.Kind? = null
    private var decentImportReport: DecentTranslationReport? = null
    private var decentImportSource: String? = null
    private var decentBannerDismissed: Boolean = false
    private var form: TaskCurveEditorForm? = null
    private val fields = linkedMapOf<String, EditText>()
    private val originalInput = mutableMapOf<String, String>()
    private var discardDialog: AlertDialog? = null
    private var draftId = CustomCurveDocument.newId()
    private var stageCount = 2
    private var flowMode = false
    private var firstFlow = false
    private var pressureLogic = false
    private var pressureBeforeFlow = false
    private var modeSwitchTouched = false
    private var selectedCategory: String? = null
    private var selectedStageIndex = 0
    private var advancedExpanded = false
    private var advancedMode = false
    private var advancedProfile = AdvancedCurveCatalog.templates().first().profile
    private var advancedTempC = 93
    private var advancedStageIndex = 0
    private var manualEdit: CustomCurveStore.ManualEdit? = null
    private var sourceDocument: CustomCurveDocument? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val style = TaskProductFormStyle(this)
        val colors = CurveEditorColors(this)
        val body = style.visual.page(this, getString(R.string.curve_editor_title), getString(R.string.flow_editor_subtitle))
        (body.tag as BeanPageRegions).header.getChildAt(0).setOnClickListener { requestExit() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestExit()
        })
        val store = profileStore(body) ?: return
        val aiRequested = intent.hasExtra(AI_DRAFT)
        aiDraftToken = intent.getStringExtra(AI_DRAFT)
        val aiDraft = AiCurveEditorDrafts.get(aiDraftToken)
        aiDraftKind = aiDraft?.card?.kind ?: savedInstanceState?.getString("aiDraftKind")?.let { runCatching { AiCurveCard.Kind.valueOf(it) }.getOrNull() }
        val sourceId = if (aiRequested) aiDraft?.card?.before?.id else intent.getStringExtra(CURVE_ID)
        draftId = savedInstanceState?.getString("draftId") ?: draftId
        val restoredSource = savedInstanceState?.getString("sourceDocument")?.let {
            runCatching { CustomCurveDocument.decode(it) }.getOrNull()
        }
        val importedDoc = intent.getStringExtra(IMPORTED_DOCUMENT)?.let {
            runCatching { CustomCurveDocument.decode(it) }.getOrNull()
        }
        decentImportReport = (savedInstanceState?.getString("decentImportReport")
            ?: intent.getStringExtra(DECENT_IMPORT_REPORT))
            ?.let(DecentTranslationReport::fromJson)
        decentImportSource = savedInstanceState?.getString("decentImportSource")
            ?: intent.getStringExtra(IMPORT_SOURCE)
        decentBannerDismissed = savedInstanceState?.getBoolean("decentBannerDismissed") ?: false
        val localSource = !aiRequested && importedDoc == null && sourceId?.startsWith("draft-") == true
        if (localSource && sourceId != null) {
            manualEdit = if (savedInstanceState == null) store.manualEditSnapshot(sourceId)
            else if (restoredSource?.id == sourceId && savedInstanceState.containsKey("manualEditRevision")) {
                savedInstanceState.getString("manualEditEpoch")?.let {
                    CustomCurveStore.ManualEdit(restoredSource, it, savedInstanceState.getLong("manualEditRevision"))
                }
            } else null
        }
        val source = restoredSource ?: aiDraft?.seed ?: importedDoc ?: when {
            aiRequested -> null
            sourceId == null -> CustomCurveDocument(
                draftId,
                getString(R.string.profiles_default_name),
                93,
                3600,
                CustomCurveDocument.ControlMode.PRESSURE,
                listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)),
            )
            localSource -> manualEdit?.document ?: store.find(sourceId)
            else -> (application as MobileApplication).curves.find(sourceId)?.let { item ->
                when {
                    item.customDocument?.isBuiltInPreset == true -> item.customDocument.copy(id = draftId)
                    item.factoryCurve != null -> runCatching { CustomCurveDocument.fromLibraryItem(item, draftId) }.getOrNull()
                    else -> null
                }
            }
        }
        if (source == null) {
            HoyiUi.label(this, body, getString(if (aiRequested) R.string.ai_curve_editor_expired else R.string.profiles_missing), 17)
            return
        }
        if (aiRequested && aiDraft?.available() != true) {
            HoyiUi.label(this, body, getString(R.string.ai_curve_editor_expired), 17)
        }
        sourceDocument = source
        draftId = source.id
        if (!source.isEditable) {
            profileCard(body, source)
            return
        }

        flowMode = savedInstanceState?.getBoolean("flowMode") ?: (source.controlMode == CustomCurveDocument.ControlMode.FLOW)
        firstFlow = savedInstanceState?.getBoolean("firstFlow") ?: (source.configuration?.firstSegmentFlowMode == true)
        pressureLogic = savedInstanceState?.getBoolean("pressureLogic") ?: (source.configuration?.pressureLogic == true)
        pressureBeforeFlow = savedInstanceState?.getBoolean("pressureBeforeFlow") ?: false
        modeSwitchTouched = savedInstanceState?.getBoolean("modeSwitchTouched") ?: false
        selectedCategory = if (savedInstanceState != null && savedInstanceState.containsKey("hasCategory")) {
            savedInstanceState.getString("selectedCategory")
        } else source.category
        selectedStageIndex = savedInstanceState?.getInt("selectedStageIndex") ?: 0
        advancedExpanded = savedInstanceState?.getBoolean("advancedExpanded") ?: false
        stageCount = savedInstanceState?.getInt("stageCount") ?: source.stages.size
        advancedMode = savedInstanceState?.getBoolean("advancedMode") ?: source.isAdvancedMode
        advancedProfile = savedInstanceState?.getString("advancedProfileJson")?.let { raw ->
            runCatching { AdvancedCurveProfile.fromJson(org.json.JSONObject(raw)) }.getOrNull()
        } ?: source.advancedProfile ?: AdvancedCurveMapper.fromTraditional(source)
        advancedTempC = savedInstanceState?.getInt("advancedTempC") ?: source.temperatureC
        advancedStageIndex = savedInstanceState?.getInt("advancedStageIndex") ?: 0

        val sections = TaskCurveEditorForm(this, body, style)
        form = sections

        // 1. Header editable title + subtle edit pen + inline App-only/Lever badge (wide) + Category pill
        val density = resources.displayMetrics.density
        val name = EditText(this).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT
            style.input(this, "curve-editor", "name")
            background = null
            backgroundTintList = null
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (sections.wideLandscape) 22f else 19f)
            typeface = TaskTypography.face(this@CurveEditorActivity, 700)
            if (android.os.Build.VERSION.SDK_INT >= 28) setLineHeight(AppTextUnits.pixels(resources, 28f).toInt())
            setPaddingRelative(0, style.dp(6), style.dp(4), style.dp(6))
            minimumHeight = style.dp(48); minHeight = style.dp(48)
            setSingleLine(true)
            maxLines = 1
            hint = getString(R.string.profiles_name)
            contentDescription = getString(R.string.profiles_name)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setSelectAllOnFocus(true)
        }
        val editableNameKeyListener = name.keyListener
        fun syncNameEllipsize(focused: Boolean) {
            if (focused) {
                if (name.keyListener == null) name.keyListener = editableNameKeyListener
                name.ellipsize = null
                name.setHorizontallyScrolling(true)
                name.maxLines = 1
            } else {
                // Android EditText suppresses TruncateAt.END whenever horizontallyScrolling or a KeyListener is active.
                // Switch to display ellipsis when unfocused so long titles fade to "…" instead of hard-clipping.
                name.maxLines = 1
                name.setHorizontallyScrolling(false)
                name.ellipsize = android.text.TextUtils.TruncateAt.END
                name.keyListener = null
                name.isFocusable = true
                name.isFocusableInTouchMode = true
                name.isClickable = true
                name.scrollTo(0, 0)
            }
        }
        fun beginEditingName() {
            syncNameEllipsize(focused = true)
            name.requestFocus()
            name.setSelection(name.text?.length ?: 0)
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(name, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        name.setOnFocusChangeListener { _, hasFocus -> syncNameEllipsize(hasFocus) }
        name.setOnClickListener {
            if (name.keyListener == null) beginEditingName()
        }
        name.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                name.clearFocus()
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(name.windowToken, 0)
                true
            } else false
        }
        syncNameEllipsize(focused = false)
        val editPenView = android.widget.ImageView(this).apply {
            setImageDrawable(
                StudioOpticalIconDrawable(
                    kind = StudioOpticalIconDrawable.Kind.EDIT_PEN,
                    color = style.visual.muted,
                    sizePx = style.dp(14),
                    strokeWidthPx = 1.5f * density,
                ),
            )
            scaleType = android.widget.ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { beginEditingName() }
        }
        // Keep rename pencil snug 6dp after the curve title (wrap_content when short, ellipsize name when long),
        // while the container fills remaining width so the App-only badge stays grouped on the right.
        val titleWithPen = object : LinearLayout(this) {
            init {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && availW > 0 && childCount == 2) {
                    val pen = getChildAt(1)
                    val penLp = pen.layoutParams as MarginLayoutParams
                    pen.measure(
                        MeasureSpec.makeMeasureSpec(penLp.width.coerceAtLeast(0), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(penLp.height.coerceAtLeast(0), MeasureSpec.EXACTLY),
                    )
                    val maxNameW = (availW - pen.measuredWidth - penLp.marginStart - penLp.marginEnd).coerceAtLeast(0)
                    val nameChild = getChildAt(0)
                    nameChild.measure(
                        MeasureSpec.makeMeasureSpec(maxNameW, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    )
                    val h = maxOf(nameChild.measuredHeight, pen.measuredHeight) + paddingTop + paddingBottom
                    setMeasuredDimension(
                        resolveSize(availW + paddingLeft + paddingRight, widthMeasureSpec),
                        resolveSize(h, heightMeasureSpec),
                    )
                } else {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
        }
        titleWithPen.addView(name, LinearLayout.LayoutParams(-2, -2))
        titleWithPen.addView(editPenView, LinearLayout.LayoutParams(style.dp(24), style.dp(36)).apply {
            marginStart = style.dp(6)
            marginEnd = style.dp(4)
        })
        sections.metadata[0].addView(titleWithPen, LinearLayout.LayoutParams(0, -2, 1f))
        val headerExecutionTag = if (sections.wideLandscape) {
            Button(this).apply {
                tag = "product/form/curve-editor/advanced-app-only"
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                setSingleLine(true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = TaskTypography.face(this@CurveEditorActivity, 500)
                setTextColor(style.visual.muted)
                minHeight = style.dp(30); minimumHeight = style.dp(30)
                minWidth = 0; minimumWidth = 0
                background = style.visual.shape(style.visual.surface, true, 999)
                keepOwnBackdropTreatment()
            }.also {
                sections.metadata[0].addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) })
            }
        } else null
        fields["name"] = name
        originalInput["name"] = source.name
        name.setText(savedInstanceState?.getString("name") ?: source.name)

        val categoryChoices = listOf<String?>(null, "浅烘", "中烘", "深烘", "超萃")
        val categoryChevron = StudioOpticalIconDrawable(
            kind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
            color = style.visual.muted,
            sizePx = style.dp(12),
            strokeWidthPx = 1.5f * density,
        )
        val categoryChip = Button(this).apply {
            tag = "product/form/curve-editor/category"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(this@CurveEditorActivity, 500)
            setTextColor(style.visual.ink)
            minimumHeight = style.dp(36); minHeight = style.dp(36)
            minWidth = 0; minimumWidth = 0
            background = style.visual.shape(style.visual.surface, true, 999)
            OpticalTextCentering.centerPillButtonWithIcons(
                view = this,
                padStartPx = style.dp(12),
                padTopPx = style.dp(5),
                padEndPx = style.dp(10),
                padBottomPx = style.dp(5),
                endIcon = categoryChevron,
                iconGapPx = style.dp(5),
                gravity = Gravity.CENTER,
            )
            keepOwnBackdropTreatment()
        }
        sections.headerCategoryHost.addView(categoryChip, LinearLayout.LayoutParams(-2, -2))
        fun renderCategoryChip() {
            val display = selectedCategory ?: getString(R.string.curve_editor_category_uncategorized)
            categoryChip.text = display
            categoryChip.contentDescription = getString(R.string.curve_editor_category_label, display)
        }
        renderCategoryChip()
        categoryChip.setOnClickListener {
            val labels = categoryChoices.map { choice ->
                val text = choice ?: getString(R.string.curve_editor_category_uncategorized)
                if (choice == selectedCategory) "✓ $text" else text
            }
            AppDialog.choices(this, getString(R.string.curve_editor_category_picker_title), labels) { idx ->
                selectedCategory = categoryChoices.getOrNull(idx)
                renderCategoryChip()
            }
        }

        // Helper: clean borderless inline stepper (zero box-inside-box clutter)
        val fieldErrors = linkedMapOf<String, TextView>()
        val targetLabels = mutableListOf<TextView>()
        val targetUnits = mutableListOf<TextView>()

        fun isCompleteConfig(): Boolean {
            if (source.configuration != null || flowMode || pressureLogic) return true
            if (listOf("preinfusion", "first-duration", "compensation").any { key ->
                    (fields[key]?.text?.toString()?.trim()?.toBigDecimalOrNull()?.signum() ?: 0) != 0
                }) return true
            val tail = (stageCount..3).map { index ->
                val t = fields["target-$index"]?.text?.toString() ?: return@map source.allStages[index]
                val w = fields["water-$index"]?.text?.toString() ?: return@map source.allStages[index]
                runCatching {
                    CustomCurveDocument.Stage(
                        CurveDraftNumber.parse(t, 1),
                        CurveDraftNumber.parse(w, 1),
                    ).also { require(it.target in 0..255 && it.waterTenthsMl in 0..65535) }
                }.getOrDefault(source.allStages[index])
            }
            val editedTail = tail.indices.any { tail[it] != source.allStages[stageCount + it] }
            return (sourceId != null || editedTail) && tail.any { it.target != 0 || it.waterTenthsMl != 0 }
        }

        fun minStageCount(): Int = if (isCompleteConfig()) 2 else 1

        fun targetRangeFor(index: Int): IntRange {
            val flow = flowMode && (index > 0 || firstFlow)
            val complete = isCompleteConfig()
            return when {
                flow -> 10..100
                flowMode -> 5..100
                complete && index == 0 -> 5..120
                complete -> 10..120
                else -> 0..120
            }
        }

        fun ensureMinStagesForCompleteMode() {
            if (isCompleteConfig() && stageCount < 2) {
                stageCount = 2
                if (fields["target-1"]?.text.isNullOrBlank()) {
                    fields["target-1"]?.setText(if (flowMode) "3" else "6")
                }
                if (fields["water-1"]?.text.isNullOrBlank()) {
                    fields["water-1"]?.setText("20")
                }
                sections.setStageCount(stageCount)
            }
        }

        fun inlineStepper(
            parent: LinearLayout,
            key: String,
            labelRes: Int,
            initial: String,
            unitText: String,
            stepScaled: Int,
            scale: Int,
            minScaled: () -> Int,
            maxScaled: () -> Int,
            primaryMetric: Boolean = true,
            integerOnly: Boolean = false,
            onStep: (() -> Unit)? = null,
            dynamicStepScaled: (() -> Int)? = null,
        ): Triple<EditText, TextView, TextView> {
            val col = style.visual.column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val labelView = style.visual.text(getString(labelRes), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            col.addView(labelView, LinearLayout.LayoutParams(-2, -2))

            val ctrlRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = false
            }
            val editor = EditText(this).apply {
                id = View.generateViewId()
                style.input(this, "curve-editor", key)
                background = null
                backgroundTintList = null
                gravity = Gravity.CENTER
                setSingleLine(true)
                inputType = if (integerOnly) InputType.TYPE_CLASS_NUMBER
                else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (primaryMetric) 20f else 17f)
                typeface = TaskTypography.face(this@CurveEditorActivity, 700)
                if (style.visual.studio) fontFeatureSettings = "tnum"
                setTextColor(style.visual.ink)
                setPadding(style.dp(2), style.dp(4), style.dp(2), style.dp(4))
                minimumHeight = style.dp(42); minHeight = style.dp(42)
                minWidth = style.dp(if (primaryMetric) 46 else 40)
                contentDescription = getString(labelRes)
                tooltipText = getString(labelRes)
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            }
            fields[key] = editor
            originalInput[key] = initial
            editor.setText(savedInstanceState?.getString(key) ?: initial)

            val unitView = style.visual.text(unitText, TaskProductVisualStyle.auxiliary, "product/form/curve-editor/$key/unit", true).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(style.dp(1), 0, style.dp(2), 0)
            }

            val btnSize = style.dp(if (primaryMetric) 36 else 32)
            fun circleBtn(kind: StudioOpticalIconDrawable.Kind, descRes: Int, sign: Int) = android.widget.ImageButton(this).apply {
                setImageDrawable(
                    StudioOpticalIconDrawable(
                        kind = kind,
                        color = style.visual.ink,
                        sizePx = style.dp(if (primaryMetric) 16 else 14),
                        strokeWidthPx = 1.7f * density,
                    ),
                )
                scaleType = android.widget.ImageView.ScaleType.CENTER
                isFocusable = false
                isFocusableInTouchMode = false
                contentDescription = getString(descRes)
                setPadding(0, 0, 0, 0)
                minimumWidth = btnSize
                minimumHeight = btnSize
                val fill = style.visual.shape(style.visual.page, true, 999)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(wallpaperTint(style.visual.ink, 28)),
                    fill,
                    fill,
                )
                keepOwnBackdropTreatment()
                setOnClickListener {
                    val delta = sign * (dynamicStepScaled?.invoke() ?: stepScaled)
                    val current = runCatching { CurveDraftNumber.parse(editor.text.toString(), scale) }
                        .getOrElse { minScaled() }
                    val next = (current + delta).coerceIn(minScaled(), maxScaled())
                    editor.setText(CurveDraftNumber.format(next, scale))
                    editor.setSelection(editor.text.length)
                    onStep?.invoke()
                }
            }
            val valueWrap = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = true
                minimumWidth = style.dp(if (primaryMetric) 86 else 70)
                addView(editor, LinearLayout.LayoutParams(-2, -2))
                addView(unitView, LinearLayout.LayoutParams(-2, -2))
            }
            ctrlRow.addView(circleBtn(StudioOpticalIconDrawable.Kind.MINUS, R.string.curve_editor_step_minus, -1), LinearLayout.LayoutParams(btnSize, btnSize))
            ctrlRow.addView(valueWrap, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = style.dp(8); marginEnd = style.dp(8)
            })
            ctrlRow.addView(circleBtn(StudioOpticalIconDrawable.Kind.PLUS, R.string.curve_editor_step_plus, 1), LinearLayout.LayoutParams(btnSize, btnSize))
            col.addView(ctrlRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

            val errView = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
                tag = "curve-editor-error-$key"
                visibility = View.GONE
                gravity = Gravity.CENTER_HORIZONTAL
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(getColor(R.color.mobile_danger))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            col.addView(errView, LinearLayout.LayoutParams(-1, -2))
            fieldErrors[key] = errView
            parent.addView(col, LinearLayout.LayoutParams(-1, -2))
            return Triple(editor, labelView, unitView)
        }

        // 2. Global Temperature & Target Weight steppers (always visible in inspector; ensures FontSizeRuntimeChecks focus target)
        val (temperature, _, _) = inlineStepper(
            parent = sections.metadata[1],
            key = "temperature",
            labelRes = R.string.curve_editor_temperature_short,
            initial = source.temperatureC.toString(),
            unitText = "°C",
            stepScaled = 1,
            scale = 0,
            minScaled = { 75 },
            maxScaled = { 105 },
            primaryMetric = false,
            integerOnly = true,
        )
        val (cup, _, _) = inlineStepper(
            parent = sections.metadata[2],
            key = "cup",
            labelRes = R.string.curve_preview_weight,
            initial = CurveDraftNumber.format(source.targetHundredthsGram, 2),
            unitText = "g",
            stepScaled = 100,
            scale = 2,
            minScaled = { 0 },
            maxScaled = { 20000 },
            primaryMetric = false,
        )
        fun validateMetadata(input: EditText, label: Int, parse: (String) -> Int): Boolean {
            val valid = runCatching { parse(input.text.toString()) }.isSuccess
            input.error = if (valid) null else getString(label)
            return valid
        }
        temperature.setOnFocusChangeListener { _, focused ->
            if (!focused) validateMetadata(temperature, R.string.profiles_temperature, CurveMetadataInput::temperature)
        }
        cup.setOnFocusChangeListener { _, focused ->
            if (!focused) validateMetadata(cup, R.string.profiles_cup, CurveMetadataInput::targetWeight)
        }

        // 3. Hero Interactive Profile Canvas inside sections.supportingBody
        val canvasTopBar = style.visual.row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val summaryText = style.visual.text("", TaskProductVisualStyle.auxiliary, "product/form/curve-editor/summary").apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(this@CurveEditorActivity, 500)
        }
        val dragHintText = style.visual.text(getString(R.string.curve_editor_drag_hint), TaskProductVisualStyle.auxiliary, secondary = true).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
        }
        canvasTopBar.addView(summaryText, LinearLayout.LayoutParams(0, -2, 1f))
        canvasTopBar.addView(dragHintText, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        sections.supportingBody.addView(canvasTopBar, LinearLayout.LayoutParams(-1, -2))

        val preview = CurveEditorPreviewView(this, style.visual).apply {
            tag = "task-form-stage-preview"
        }
        if (sections.wideLandscape) {
            sections.supportingBody.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = style.dp(4) })
        } else {
            sections.supportingBody.addView(preview, LinearLayout.LayoutParams(-1, style.dp(232)).apply { topMargin = style.dp(4) })
        }
        val previewStatus = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
            visibility = View.GONE
            setTextColor(getColor(R.color.mobile_danger))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        sections.supportingBody.addView(previewStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

        // 4. Stage Selector Pills (1 2 3 +) with corner × badge on active stage inside sections.stageSelectorHost
        sections.stageSelectorHost.clipChildren = false
        sections.stageSelectorHost.clipToPadding = false
        val selectorTitle = style.visual.text(getString(R.string.curve_editor_stage_select), TaskProductVisualStyle.auxiliary, secondary = true).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        sections.stageSelectorHost.addView(selectorTitle, LinearLayout.LayoutParams(-1, -2))

        val pillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            clipChildren = false
            clipToPadding = false
        }
        sections.stageSelectorHost.addView(pillsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

        // 5. Per-stage fine-tune steppers inside sections.stageRows[0..3]
        var previewChanged: () -> Unit = {}
        var renderStagePills: () -> Unit = {}
        fun selectStage(index: Int) {
            val bounded = index.coerceIn(0, (stageCount - 1).coerceAtLeast(0))
            selectedStageIndex = bounded
            sections.selectStage(bounded)
            preview.selectedStageIndex = bounded
            renderStagePills()
        }

        (0..3).forEach { index ->
            val stage = source.allStages.getOrNull(index) ?: CustomCurveDocument.Stage(60, 100)
            val unused = index >= source.stages.size && source.configuration == null
            val stageHost = sections.stageRows[index]
            if (index == 0) {
                stageHost.addView(sections.firstModeHost, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
            }
            val pairRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            val leftSlot = style.visual.column()
            val rightSlot = style.visual.column()
            pairRow.addView(leftSlot, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(18) })
            pairRow.addView(rightSlot, LinearLayout.LayoutParams(0, -2, 1f))
            stageHost.addView(pairRow, LinearLayout.LayoutParams(-1, -2))

            val (target, tLabel, tUnit) = inlineStepper(
                parent = leftSlot,
                key = "target-$index",
                labelRes = R.string.curve_editor_target_pressure,
                initial = if (unused) "" else CurveDraftNumber.format(stage.target, 1),
                unitText = "bar",
                stepScaled = 5,
                scale = 1,
                minScaled = { targetRangeFor(index).first },
                maxScaled = { targetRangeFor(index).last },
                primaryMetric = true,
                onStep = { selectStage(index) },
                dynamicStepScaled = { if (flowMode && (index > 0 || firstFlow)) 2 else 5 },
            )
            val (water, _, _) = inlineStepper(
                parent = rightSlot,
                key = "water-$index",
                labelRes = R.string.curve_editor_stage_water,
                initial = if (unused) "" else CurveDraftNumber.format(stage.waterTenthsMl, 1),
                unitText = "mL",
                stepScaled = 50,
                scale = 1,
                minScaled = { if (flowMode && index == 0) 0 else 50 },
                maxScaled = { 9990 },
                primaryMetric = true,
                onStep = { selectStage(index) },
            )
            targetLabels += tLabel
            targetUnits += tUnit
            target.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) selectStage(index) }
            water.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) selectStage(index) }
        }

        // Wire direct canvas drag callbacks directly into backing EditTexts!
        preview.onStageTapped = { idx -> selectStage(idx) }
        preview.onStageTargetDragged = { idx, targetTenths ->
            val field = fields["target-$idx"]
            if (field != null) {
                val formatted = CurveDraftNumber.format(targetTenths, 1)
                if (field.text.toString() != formatted) {
                    field.setText(formatted)
                    field.setSelection(formatted.length)
                }
            }
        }
        preview.onStageWaterPairDragged = { leftIdx, leftWaterTenths, rightWaterTenths ->
            fields["water-$leftIdx"]?.let { f ->
                val text = CurveDraftNumber.format(leftWaterTenths, 1)
                if (f.text.toString() != text) {
                    f.setText(text); f.setSelection(text.length)
                }
            }
            fields["water-${leftIdx + 1}"]?.let { f ->
                val text = CurveDraftNumber.format(rightWaterTenths, 1)
                if (f.text.toString() != text) {
                    f.setText(text); f.setSelection(text.length)
                }
            }
        }

        // 6. Collapsible Advanced Settings fields (sleek 4-column single row on wide landscape)
        fun advancedField(
            parent: LinearLayout,
            key: String,
            labelRes: Int,
            initial: String,
            unitText: String,
            hintRes: Int? = null,
            signedDecimal: Boolean = false,
            horizontalCell: Boolean = false,
            gapEnd: Boolean = false,
        ): EditText {
            val label = style.visual.text(getString(labelRes), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            }
            val editor = EditText(this).apply {
                id = View.generateViewId()
                style.input(this, "curve-editor", key)
                setSingleLine(true)
                minimumHeight = style.dp(42); minHeight = style.dp(42)
                setPadding(style.dp(10), style.dp(6), style.dp(10), style.dp(6))
                inputType = if (signedDecimal) {
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                } else InputType.TYPE_CLASS_NUMBER
                if (hintRes != null) setHint(hintRes)
                contentDescription = getString(labelRes)
            }
            fields[key] = editor
            originalInput[key] = initial
            editor.setText(savedInstanceState?.getString(key) ?: initial)
            val err = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
                tag = "curve-editor-error-$key"
                visibility = View.GONE
                setTextColor(getColor(R.color.mobile_danger))
            }
            fieldErrors[key] = err
            if (horizontalCell) {
                val cell = style.visual.column()
                cell.addView(label, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(4) })
                cell.addView(editor, LinearLayout.LayoutParams(-1, -2))
                style.unit(editor, unitText, "curve-editor", key)
                cell.addView(err, LinearLayout.LayoutParams(-1, -2))
                parent.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (gapEnd) marginEnd = style.dp(12)
                })
            } else if (sections.wideLandscape) {
                parent.addView(label, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(4) })
                parent.addView(editor, LinearLayout.LayoutParams(-1, -2))
                style.unit(editor, unitText, "curve-editor", key)
                parent.addView(err, LinearLayout.LayoutParams(-1, -2))
            } else {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                }
                row.addView(label, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
                row.addView(editor, LinearLayout.LayoutParams(style.dp(124), -2))
                style.unit(editor, unitText, "curve-editor", key)
                parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
                parent.addView(err, LinearLayout.LayoutParams(-1, -2))
            }
            return editor
        }

        val totalLimit = advancedField(
            sections.waterLimit,
            "total-water-limit",
            R.string.profiles_total_water_limit_title,
            source.totalWaterLimitMl?.toString().orEmpty(),
            "mL",
            hintRes = R.string.profiles_total_water_limit_hint,
        )
        val assignedWater = style.visual.text("", TaskProductVisualStyle.auxiliary, "product/form/curve-editor/assigned-water", true).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, style.dp(3), 0, 0)
        }
        sections.waterLimit.addView(assignedWater, LinearLayout.LayoutParams(-1, -2))

        val bloom = advancedField(
            sections.configurationFields,
            "preinfusion",
            R.string.curve_editor_bloom_short,
            (source.configuration?.preinfusionSeconds ?: 0).toString(),
            "s",
            horizontalCell = sections.wideLandscape,
            gapEnd = true,
        )
        val duration = advancedField(
            sections.configurationFields,
            "first-duration",
            R.string.curve_editor_duration_short,
            (source.configuration?.firstDurationSeconds ?: 0).toString(),
            "s",
            horizontalCell = sections.wideLandscape,
            gapEnd = true,
        )
        val compensation = advancedField(
            sections.configurationFields,
            "compensation",
            R.string.curve_editor_compensation_short,
            CurveDraftNumber.format(source.configuration?.compensationHundredthsGram ?: 0, 2),
            "g",
            signedDecimal = true,
            horizontalCell = sections.wideLandscape,
            gapEnd = false,
        )

        val modeHint = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
            tag = "curve-editor-mode-hint"
            visibility = View.GONE
            setTextColor(getColor(R.color.mobile_danger))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        sections.stageHeader.addView(modeHint, LinearLayout.LayoutParams(-1, -2))

        fun updateModeHint() {
            val configured = isCompleteConfig()
            modeHint.visibility = if (stageCount == 1 && configured) View.VISIBLE else View.GONE
            modeHint.setText(R.string.flow_editor_complete_stage_error)
        }

        // 7. Global Studio-monochrome Mode & Logic segments + Stage 1 independent flow/pressure switch
        lateinit var firstModePicker: CurveEditorSegments
        lateinit var controlSwitch: CurveEditorSegments
        lateinit var logicSwitch: CurveEditorSegments

        fun applySegmentPalette(picker: CurveEditorSegments, flowAccent: Boolean = false) {
            if (style.visual.studio) {
                picker.colors(style.visual.accent, style.visual.accent, ink = style.visual.onAccent)
            } else {
                val c = if (flowAccent) colors.flowFill else colors.pressureFill
                picker.colors(colors.pressureFill, c, ink = Color.WHITE)
            }
        }

        fun units() {
            (0..3).forEach { index ->
                val flow = flowMode && (index > 0 || firstFlow)
                targetLabels[index].text = getString(R.string.profiles_stage, index + 1) + " · " +
                    getString(if (flow) R.string.curve_editor_target_flow else R.string.curve_editor_target_pressure)
                targetUnits[index].text = if (flow) "mL/s" else "bar"
                val target = fields.getValue("target-$index")
                target.contentDescription = getString(when {
                    flow -> R.string.flow_editor_flow_target
                    flowMode -> R.string.flow_editor_first_pressure_error
                    source.configuration != null && index == 0 -> R.string.flow_editor_complete_first_pressure
                    source.configuration != null -> R.string.flow_editor_complete_next_pressure
                    else -> R.string.profiles_pressure
                })
                target.tooltipText = target.contentDescription
            }
            dragHintText.setText(if (flowMode) R.string.curve_editor_drag_hint_flow else R.string.curve_editor_drag_hint)
            firstModePicker.isEnabled = flowMode
            sections.firstModeHost.visibility = if (flowMode) View.VISIBLE else View.GONE
            firstModePicker.labels(getString(R.string.curve_editor_mode_first_pressure), getString(R.string.curve_editor_first_flow))
            firstModePicker.select(firstFlow)
            applySegmentPalette(firstModePicker, flowAccent = true)

            applySegmentPalette(controlSwitch, flowAccent = true)
            controlSwitch.select(flowMode)

            applySegmentPalette(logicSwitch, flowAccent = flowMode)
            logicSwitch.labels(
                getString(if (flowMode) R.string.curve_control_slow else R.string.curve_control_constant),
                getString(if (flowMode) R.string.curve_control_fast else R.string.curve_control_follow),
            )
            logicSwitch.select(pressureLogic)
            ensureMinStagesForCompleteMode()
            renderStagePills()
            updateModeHint()
            previewChanged()
        }

        controlSwitch = CurveEditorSegments(
            this,
            style.visual,
            getString(R.string.curve_control_pressure),
            getString(R.string.curve_control_flow),
        ).apply {
            tag = "product/form/curve-editor/control-mode"
            compact()
            contentDescription = getString(R.string.curve_editor_global_mode_label)
            sections.globalModeHost.addView(this, LinearLayout.LayoutParams(-2, -2))
            onSelected = { checked ->
                modeSwitchTouched = true
                val next = CurveModeSelection(flowMode, pressureLogic, pressureBeforeFlow).selectFlow(checked)
                flowMode = next.flow; pressureLogic = next.pressure; pressureBeforeFlow = next.pressureBeforeFlow
                units()
            }
        }
        logicSwitch = CurveEditorSegments(this, style.visual, "", "").apply {
            tag = "product/form/curve-editor/pressure-logic"
            compact()
            contentDescription = getString(R.string.curve_editor_shared_mode)
            sections.globalLogicHost.addView(this, LinearLayout.LayoutParams(-2, -2))
            onSelected = { pressureLogic = it; units() }
        }
        val firstModeLabel = style.visual.text(getString(R.string.curve_editor_first_stage_mode), TaskProductVisualStyle.auxiliary, secondary = true).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        sections.firstModeHost.addView(firstModeLabel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
        firstModePicker = CurveEditorSegments(
            this,
            style.visual,
            getString(R.string.curve_editor_mode_first_pressure),
            getString(R.string.curve_editor_first_flow),
        ).apply {
            tag = "product/form/curve-editor/first-mode"
            compact()
            select(firstFlow)
            sections.firstModeHost.addView(this, LinearLayout.LayoutParams(-2, -2))
            onSelected = { firstFlow = it; units() }
        }

        // Stage pills rendering & add/remove handlers
        fun refreshStageVisibility() {
            sections.setStageCount(stageCount)
            selectStage(selectedStageIndex.coerceAtMost(stageCount - 1))
            updateModeHint()
            previewChanged()
        }

        fun removeStageAt(removeIndex: Int) {
            if (stageCount <= minStageCount() || removeIndex !in 0 until stageCount) return
            val shiftingFlowIntoFirstPressure = flowMode && !firstFlow && removeIndex == 0
            for (i in removeIndex until stageCount - 1) {
                fields.getValue("target-$i").setText(fields.getValue("target-${i + 1}").text.toString())
                fields.getValue("water-$i").setText(fields.getValue("water-${i + 1}").text.toString())
            }
            val vacated = stageCount - 1
            val fallback = source.allStages.getOrNull(vacated) ?: CustomCurveDocument.Stage(0, 0)
            fields.getValue("target-$vacated").setText(if (source.configuration == null) "" else CurveDraftNumber.format(fallback.target, 1))
            fields.getValue("water-$vacated").setText(if (source.configuration == null) "" else CurveDraftNumber.format(fallback.waterTenthsMl, 1))
            stageCount -= 1
            selectedStageIndex = removeIndex.coerceAtMost(stageCount - 1)
            if (shiftingFlowIntoFirstPressure) {
                // Stage 2 was a flow stage (mL/s); keep its unit as flow instead of mixing into pressure (bar).
                firstFlow = true
                units()
            } else {
                refreshStageVisibility()
            }
        }

        var lastPillState: Triple<Int, Int, Int>? = null
        renderStagePills = {
            val minStages = minStageCount()
            val stateKey = Triple(stageCount, selectedStageIndex, minStages)
            if (stateKey != lastPillState) {
                lastPillState = stateKey
                pillsRow.removeAllViews()
                val pillSize = style.dp(34)
                val overhang = style.dp(5)
                val slotHeight = pillSize + overhang
                val badgeSize = style.dp(17)
                val badgeHit = style.dp(24)
                for (i in 0 until stageCount) {
                    val active = i == selectedStageIndex
                    val slot = android.widget.FrameLayout(this).apply {
                        clipChildren = false
                        clipToPadding = false
                    }
                    val btn = Button(this).apply {
                        text = "${i + 1}"
                        tag = "curve-stage-pill-$i"
                        isAllCaps = false
                        stateListAnimator = null
                        elevation = 0f
                        includeFontPadding = false
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = TaskTypography.face(this@CurveEditorActivity, if (active) 700 else 500)
                        setTextColor(if (active) style.visual.onAccent else style.visual.ink)
                        setPadding(0, 0, 0, 0)
                        minWidth = pillSize; minimumWidth = pillSize
                        minHeight = pillSize; minimumHeight = pillSize
                        background = style.visual.shape(
                            if (active) style.visual.accent else style.visual.page,
                            !active,
                            999,
                        )
                        keepOwnBackdropTreatment()
                        setOnClickListener { selectStage(i) }
                    }
                    slot.addView(btn, android.widget.FrameLayout.LayoutParams(pillSize, pillSize, Gravity.BOTTOM or Gravity.START))
                    if (active && stageCount > minStages) {
                        val badgeWrap = android.widget.FrameLayout(this).apply {
                            tag = "curve-stage-remove-active"
                            contentDescription = getString(R.string.curve_editor_delete_stage)
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { removeStageAt(i) }
                        }
                        val badgeDot = android.widget.ImageView(this).apply {
                            setImageDrawable(
                                StudioOpticalIconDrawable(
                                    kind = StudioOpticalIconDrawable.Kind.CLOSE_X,
                                    color = Color.WHITE,
                                    sizePx = badgeSize,
                                    strokeWidthPx = 1.5f * density,
                                ),
                            )
                            scaleType = android.widget.ImageView.ScaleType.CENTER
                            background = android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.OVAL
                                setColor(getColor(R.color.mobile_danger))
                                setStroke(style.dp(1) + 1, style.visual.surface)
                            }
                            keepOwnBackdropTreatment()
                        }
                        badgeWrap.addView(badgeDot, android.widget.FrameLayout.LayoutParams(badgeSize, badgeSize, Gravity.TOP or Gravity.END))
                        slot.addView(badgeWrap, android.widget.FrameLayout.LayoutParams(badgeHit, badgeHit, Gravity.TOP or Gravity.END))
                    }
                    pillsRow.addView(slot, LinearLayout.LayoutParams(pillSize + overhang, slotHeight).apply {
                        if (i > 0) marginStart = style.dp(4)
                    })
                }
                if (stageCount < 4) {
                    val addSlot = android.widget.FrameLayout(this)
                    val addBtn = Button(this).apply {
                        text = "+"
                        tag = "curve-stage-add"
                        contentDescription = getString(R.string.curve_editor_add_stage)
                        isAllCaps = false
                        stateListAnimator = null
                        elevation = 0f
                        includeFontPadding = false
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        typeface = TaskTypography.face(this@CurveEditorActivity, 500)
                        setTextColor(style.visual.muted)
                        setPadding(0, 0, 0, 0)
                        minWidth = pillSize; minimumWidth = pillSize
                        minHeight = pillSize; minimumHeight = pillSize
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(style.visual.surface)
                            cornerRadius = style.dp(999).toFloat()
                            setStroke(style.dp(1), style.visual.border, style.dp(3).toFloat(), style.dp(2).toFloat())
                        }
                        keepOwnBackdropTreatment()
                        setOnClickListener {
                            if (stageCount < 4) {
                                val newIdx = stageCount
                                stageCount += 1
                                if (fields.getValue("target-$newIdx").text.isNullOrBlank()) {
                                    fields.getValue("target-$newIdx").setText(if (flowMode) "3" else "6")
                                }
                                if (fields.getValue("water-$newIdx").text.isNullOrBlank()) {
                                    fields.getValue("water-$newIdx").setText("20")
                                }
                                selectedStageIndex = newIdx
                                refreshStageVisibility()
                            }
                        }
                    }
                    addSlot.addView(addBtn, android.widget.FrameLayout.LayoutParams(pillSize, pillSize, Gravity.BOTTOM or Gravity.START))
                    pillsRow.addView(addSlot, LinearLayout.LayoutParams(pillSize, slotHeight).apply { marginStart = style.dp(4) })
                }
            }
        }

        // Error banner
        val error = style.error(beanError(body)).apply { visibility = View.GONE }
        error.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                error.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        // Advanced trigger button (placed on bottom-left of fixed action bar)
        val advTrigger = Button(this).apply {
            tag = "product/form/curve-editor/advanced-toggle"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(this@CurveEditorActivity, 500)
            setTextColor(style.visual.ink)
            minimumHeight = style.dp(48); minHeight = style.dp(48)
            minWidth = 0; minimumWidth = 0
            background = style.visual.shape(style.visual.surface, true, 999)
            OpticalTextCentering.centerPillButton(this, style.dp(14), style.dp(8), style.dp(14), style.dp(8))
            keepOwnBackdropTreatment()
        }
        fun renderAdvancedTrigger() {
            val hasCustomAdv = totalLimit.text.toString().isNotBlank() ||
                listOf(bloom, duration, compensation).any {
                    (it.text.toString().trim().toBigDecimalOrNull()?.signum() ?: 0) != 0
                }
            val statusLabel = getString(if (hasCustomAdv) R.string.curve_editor_advanced_custom else R.string.curve_editor_advanced_default)
            val arrow = if (advancedExpanded) "▴" else "▾"
            advTrigger.text = "${getString(R.string.curve_editor_advanced_btn)} · $statusLabel $arrow"
        }
        advTrigger.setOnClickListener {
            advancedExpanded = !advancedExpanded
            sections.setAdvancedExpanded(advancedExpanded)
            renderAdvancedTrigger()
        }
        sections.setAdvancedExpanded(advancedExpanded)

        fun parsedTraditional(): CustomCurveDocument {
            val targetTemperature = try { CurveMetadataInput.temperature(temperature.text.toString()) }
                catch (_: IllegalArgumentException) { throw FieldFailure("temperature", R.string.profiles_temperature) }
            val targetCup = try { CurveMetadataInput.targetWeight(cup.text.toString()) }
                catch (_: IllegalArgumentException) { throw FieldFailure("cup", R.string.profiles_cup) }
            val allStages = (0..3).map {
                fun stage() = CustomCurveDocument.Stage(
                    CurveDraftNumber.parse(fields.getValue("target-$it").text.toString(), 1),
                    CurveDraftNumber.parse(fields.getValue("water-$it").text.toString(), 1),
                ).also { value ->
                    require(value.target in 0..255 && value.waterTenthsMl in 0..65535)
                }
                if (it < stageCount) stage() else runCatching { stage() }.getOrDefault(source.allStages[it])
            }
            val stages = allStages.take(stageCount)
            val maximum = maxOf(((stages.sumOf { it.waterTenthsMl.toLong() } + 9) / 10).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), 800)
            val limit = totalLimit.text.toString().trim().takeIf { it.isNotEmpty() }?.let { text ->
                try { CurveDraftNumber.parse(text, 0) }
                catch (_: IllegalArgumentException) { throw CurveWaterLimitException(maximum) }
            }
            val preinfusion = try { CurveDraftNumber.parse(bloom.text.toString(), 0) }
                catch (_: IllegalArgumentException) { throw FieldFailure("preinfusion", R.string.flow_editor_bloom_error) }
            val firstDuration = try { CurveDraftNumber.parse(duration.text.toString(), 0) }
                catch (_: IllegalArgumentException) { throw FieldFailure("first-duration", R.string.flow_editor_time_error) }
            val compensationValue = try { CurveEditorSettings.compensation(compensation.text.toString()) }
                catch (_: IllegalArgumentException) { throw FieldFailure("compensation", R.string.flow_editor_compensation_error) }
            val tail = allStages.drop(stageCount)
            val editedTail = tail.indices.any { tail[it] != source.allStages[stageCount + it] }
            val complete = source.configuration != null || flowMode || pressureLogic || preinfusion != 0 || firstDuration != 0 || compensationValue != 0 ||
                ((sourceId != null || editedTail) && tail.any { it.target != 0 || it.waterTenthsMl != 0 })
            if (complete && stageCount < 2) throw FieldFailure("target-0", R.string.flow_editor_complete_stage_error)
            if (preinfusion !in 0..127) throw FieldFailure("preinfusion", R.string.flow_editor_bloom_error)
            if (firstDuration !in 0..254) throw FieldFailure("first-duration", R.string.flow_editor_time_error)
            if (compensationValue !in -10000..10000) throw FieldFailure("compensation", R.string.flow_editor_compensation_error)
            stages.forEachIndexed { index, stage ->
                val range = when {
                    flowMode && (index > 0 || firstFlow) -> 10..100
                    flowMode -> 5..100
                    complete && index == 0 -> 5..120
                    complete -> 10..120
                    else -> 0..120
                }
                if (stage.target !in range) throw FieldFailure("target-$index", when {
                    flowMode && (index > 0 || firstFlow) -> R.string.flow_editor_flow_error
                    flowMode -> R.string.flow_editor_first_pressure_error
                    complete && index == 0 -> R.string.flow_editor_complete_first_pressure
                    complete -> R.string.flow_editor_complete_next_pressure
                    else -> R.string.flow_editor_pressure_error
                })
                if (complete && stage.waterTenthsMl > 9990) throw FieldFailure("water-$index", R.string.flow_editor_complete_water_error)
                if (stage.waterTenthsMl == 0 && (!flowMode || index > 0)) throw FieldFailure("water-$index", R.string.flow_editor_water_positive_error)
            }
            if (flowMode && firstDuration == 0 && stages.first().waterTenthsMl == 0) throw FieldFailure("first-duration", R.string.flow_editor_exit_error)
            if (complete && targetCup > 0 && compensationValue >= targetCup) throw FieldFailure("compensation", R.string.flow_editor_compensation_target_error)
            val config = if (complete) CustomCurveDocument.Configuration(
                pressureLogic, flowMode, flowMode && firstFlow, preinfusion, firstDuration, compensationValue, tail,
            ) else null
            return CustomCurveDocument(
                draftId,
                name.text.toString().trim(),
                targetTemperature,
                targetCup,
                if (flowMode) CustomCurveDocument.ControlMode.FLOW else CustomCurveDocument.ControlMode.PRESSURE,
                stages,
                limit,
                config,
                category = selectedCategory,
            ).also { it.validate() }
        }

        fun parsed(): CustomCurveDocument {
            if (advancedMode) {
                val cleanName = name.text.toString().trim()
                if (cleanName.isEmpty()) throw FieldFailure("name", R.string.profiles_name)
                return CustomCurveDocument(
                    id = draftId,
                    name = cleanName,
                    temperatureC = advancedTempC.coerceIn(CurveMetadataInput.temperatureRange),
                    targetHundredthsGram = advancedProfile.finalTargetWeightHundredthsGram,
                    controlMode = if (advancedProfile.hasFlow && !advancedProfile.hasPressure) {
                        CustomCurveDocument.ControlMode.FLOW
                    } else CustomCurveDocument.ControlMode.PRESSURE,
                    stages = advancedProfile.legacySummaryStages(),
                    totalWaterLimitMl = advancedProfile.totalSafetyWaterBudgetMl,
                    configuration = null,
                    category = selectedCategory,
                    advancedProfile = advancedProfile,
                ).also { it.validate() }
            }
            return parsedTraditional()
        }

        fun showError(failure: Throwable) {
            error.text = if (failure is FieldFailure) {
                if (failure.key in setOf("preinfusion", "first-duration", "compensation", "total-water-limit")) {
                    advancedExpanded = true
                    sections.setAdvancedExpanded(true)
                    renderAdvancedTrigger()
                }
                if (failure.key.startsWith("target-") || failure.key.startsWith("water-")) {
                    failure.key.substringAfter('-').toIntOrNull()?.let { selectStage(it) }
                }
                fields[failure.key]?.apply { setError(getString(failure.label)); requestFocus() }
                getString(failure.label)
            } else if (failure is CurveWaterLimitException) {
                advancedExpanded = true
                sections.setAdvancedExpanded(true)
                renderAdvancedTrigger()
                val message = getString(R.string.profiles_total_water_limit_invalid, 1, failure.maximumMl)
                totalLimit.error = message; totalLimit.requestFocus()
                fieldErrors.getValue("total-water-limit").apply { text = message; visibility = View.VISIBLE }
                message
            } else getString(R.string.flow_editor_invalid)
        }

        previewChanged = {
            updateModeHint()
            renderAdvancedTrigger()
            val totalWaterTenths = runCatching {
                (0 until stageCount).sumOf {
                    CurveDraftNumber.parse(fields.getValue("water-$it").text.toString(), 1).also { require(it in 0..65535) }
                }
            }.getOrNull()
            assignedWater.text = totalWaterTenths?.let {
                getString(R.string.profiles_assigned_water, CurveDraftNumber.format(it, 1))
            } ?: getString(R.string.profiles_assigned_water_invalid)

            val modeLabel = getString(when {
                flowMode && pressureLogic -> R.string.curve_editor_mode_flow_fast
                flowMode -> R.string.curve_editor_mode_flow_slow
                pressureLogic -> R.string.curve_editor_mode_pressure_follow
                else -> R.string.curve_editor_mode_pressure_constant
            })
            val waterSummary = totalWaterTenths?.let { CurveDraftNumber.format(it, 1) } ?: "—"
            summaryText.text = "${getString(R.string.curve_editor_summary_stages, stageCount)}  ·  ${getString(R.string.curve_editor_summary_water, waterSummary)}  ·  $modeLabel"

            val draftPreview = CurveEditorPreview.parse(
                (0 until stageCount).map {
                    fields.getValue("target-$it").text.toString() to fields.getValue("water-$it").text.toString()
                },
                flowMode,
                firstFlow,
                source.configuration != null || flowMode || pressureLogic ||
                    (sourceId != null && source.allStages.drop(stageCount).any { it.target != 0 || it.waterTenthsMl != 0 }) ||
                    listOf(bloom, duration, compensation).any { (it.text.toString().toBigDecimalOrNull()?.compareTo(java.math.BigDecimal.ZERO) ?: 0) != 0 },
            )
            draftPreview.stages.forEachIndexed { index, stage ->
                listOf("target-$index" to stage.targetError, "water-$index" to stage.waterError).forEach { (key, reason) ->
                    val label = fieldErrors.getValue(key)
                    label.visibility = if (reason == null) View.GONE else View.VISIBLE
                    label.text = when (reason) {
                        CurveEditorPreview.Error.REQUIRED -> getString(R.string.curve_editor_value_required)
                        CurveEditorPreview.Error.NUMBER -> getString(R.string.curve_editor_value_number)
                        CurveEditorPreview.Error.RANGE -> if (key.startsWith("target")) getString(
                            R.string.curve_editor_target_range,
                            CurveDraftNumber.format(stage.targetRange.first, 1),
                            CurveDraftNumber.format(stage.targetRange.last, 1),
                            if (stage.flow) "mL/s" else "bar",
                        ) else getString(
                            R.string.curve_editor_water_range,
                            CurveDraftNumber.format(stage.waterRange.first, 1),
                            CurveDraftNumber.format(stage.waterRange.last, 1),
                        )
                        null -> ""
                    }
                }
            }
            val settingFailures = CurveEditorSettings.errors(
                bloom.text.toString(), duration.text.toString(), compensation.text.toString(), totalLimit.text.toString(),
                draftPreview.totalWater, flowMode, draftPreview.stages.firstOrNull()?.water, cup.text.toString(),
            )
            settingFailures.forEach { (key, reason) ->
                val message = when (reason) {
                    CurveEditorSettings.Error.BLOOM -> getString(R.string.flow_editor_bloom_error)
                    CurveEditorSettings.Error.DURATION -> getString(R.string.flow_editor_time_error)
                    CurveEditorSettings.Error.EXIT -> getString(R.string.flow_editor_exit_error)
                    CurveEditorSettings.Error.COMPENSATION -> getString(R.string.flow_editor_compensation_error)
                    CurveEditorSettings.Error.COMPENSATION_TARGET -> getString(R.string.flow_editor_compensation_target_error)
                    CurveEditorSettings.Error.TOTAL -> getString(
                        R.string.profiles_total_water_limit_invalid,
                        1,
                        maxOf(((draftPreview.totalWater ?: 0) + 9) / 10, 800),
                    )
                    null -> ""
                }
                fieldErrors.getValue(key).apply { text = message; visibility = if (reason == null) View.GONE else View.VISIBLE }
            }
            fieldErrors.forEach { (key, label) -> if (label.visibility == View.GONE) fields[key]?.error = null }
            preview.model = draftPreview
            preview.selectedStageIndex = selectedStageIndex.coerceIn(0, (stageCount - 1).coerceAtLeast(0))
            previewStatus.visibility = if (draftPreview.invalid) View.VISIBLE else View.GONE
            previewStatus.setText(R.string.curve_editor_preview_incomplete)
            renderStagePills()
        }

        fields.values.forEach { field ->
            field.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (field.error != null) when (field) {
                        temperature -> validateMetadata(field, R.string.profiles_temperature, CurveMetadataInput::temperature)
                        cup -> validateMetadata(field, R.string.profiles_cup, CurveMetadataInput::targetWeight)
                    }
                    error.text = ""
                    previewChanged()
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
        }

        refreshStageVisibility()
        units()
        sections.restore(savedInstanceState, fields)

        var headerTempBtn: Button? = null
        fun syncHeaderTempButton() {
            headerTempBtn?.let { btn ->
                btn.text = getString(R.string.advanced_header_temp_pill, advancedTempC)
                val tempChevron = StudioOpticalIconDrawable(
                    kind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
                    color = style.visual.muted,
                    sizePx = style.dp(12),
                    strokeWidthPx = 1.5f * density,
                )
                OpticalTextCentering.centerPillButtonWithIcons(
                    view = btn,
                    padStartPx = style.dp(12),
                    padTopPx = style.dp(5),
                    padEndPx = style.dp(10),
                    padBottomPx = style.dp(5),
                    endIcon = tempChevron,
                    iconGapPx = style.dp(5),
                    gravity = Gravity.CENTER,
                )
            }
        }

        // Traditional <-> Advanced Mode Switch + Dual-Viewport Advanced Curve Pane
        val presetNames = AdvancedCurveCatalog.templates().map { getString(it.nameRes) }.toSet()
        lateinit var editorModeSwitch: CurveEditorSegments
        lateinit var advancedPane: AdvancedCurveEditorPane
        advancedPane = AdvancedCurveEditorPane(
            activity = this,
            style = style.visual,
            wideLandscape = sections.wideLandscape,
            onProfileChanged = { next, nextTempC ->
                advancedProfile = next
                advancedTempC = nextTempC
                advancedStageIndex = advancedPane.selectedStageIndex
                syncHeaderTempButton()
                error.text = ""
            },
            onTemplateSelected = { preset ->
                advancedProfile = AdvancedCurveCatalog.localizedProfile(this, preset)
                advancedTempC = preset.temperatureC
                advancedStageIndex = 0
                advancedPane.bind(advancedProfile, advancedTempC, 0)
                syncHeaderTempButton()
                val curName = name.text.toString().trim()
                if (curName.isEmpty() || curName == getString(R.string.profiles_default_name) || curName in presetNames) {
                    name.setText(getString(preset.nameRes))
                }
                error.text = ""
            },
        )
        sections.advancedBodyHost.addView(advancedPane, LinearLayout.LayoutParams(-1, -1))
        advancedPane.bindDecentReport(
            report = if (decentBannerDismissed) null else decentImportReport,
            onDismiss = { decentBannerDismissed = true },
        )

        if (sections.wideLandscape) {
            headerTempBtn = Button(this).apply {
                tag = "product/form/curve-editor/advanced-temp"
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                setSingleLine(true)
                fontFeatureSettings = "tnum"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = TaskTypography.face(this@CurveEditorActivity, 500)
                setTextColor(style.visual.ink)
                minHeight = style.dp(36); minimumHeight = style.dp(36)
                minWidth = 0; minimumWidth = 0
                background = style.visual.shape(style.visual.surface, true, 999)
                keepOwnBackdropTreatment()
                setOnClickListener { advancedPane.openGlobalTemperatureDialog() }
            }.also { btn ->
                sections.headerTemplateHost.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
            }
            syncHeaderTempButton()

            val templateChevron = StudioOpticalIconDrawable(
                kind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
                color = style.visual.muted,
                sizePx = style.dp(12),
                strokeWidthPx = 1.5f * density,
            )
            val headerTemplateBtn = Button(this).apply {
                tag = "product/form/curve-editor/advanced-templates"
                text = getString(R.string.advanced_templates_label_short)
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                setSingleLine(true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = TaskTypography.face(this@CurveEditorActivity, 500)
                setTextColor(style.visual.ink)
                minHeight = style.dp(36); minimumHeight = style.dp(36)
                minWidth = 0; minimumWidth = 0
                background = style.visual.shape(style.visual.surface, true, 999)
                OpticalTextCentering.centerPillButtonWithIcons(
                    view = this,
                    padStartPx = style.dp(12),
                    padTopPx = style.dp(5),
                    padEndPx = style.dp(10),
                    padBottomPx = style.dp(5),
                    endIcon = templateChevron,
                    iconGapPx = style.dp(5),
                    gravity = Gravity.CENTER,
                )
                keepOwnBackdropTreatment()
                setOnClickListener { advancedPane.openTemplatePickerDialog() }
            }
            sections.headerTemplateHost.addView(headerTemplateBtn, LinearLayout.LayoutParams(-2, -2))
        }

        var footerCancelRef: Button? = null
        fun syncEditorModeUi() {
            sections.setAdvancedMode(advancedMode)
            advTrigger.visibility = if (advancedMode) View.GONE else View.VISIBLE
            footerCancelRef?.visibility = if (sections.wideLandscape && !advancedMode) View.VISIBLE else View.GONE
            editorModeSwitch.select(advancedMode)
            headerExecutionTag?.let { badge ->
                badge.text = getString(if (advancedMode) R.string.advanced_app_only_badge else R.string.advanced_lever_writable_badge)
                val infoIcon = if (advancedMode) {
                    StudioOpticalIconDrawable(
                        kind = StudioOpticalIconDrawable.Kind.INFO_I,
                        color = style.visual.muted,
                        sizePx = style.dp(12),
                        strokeWidthPx = 1.4f * density,
                    )
                } else null
                OpticalTextCentering.centerPillButtonWithIcons(
                    view = badge,
                    padStartPx = style.dp(10),
                    padTopPx = style.dp(4),
                    padEndPx = style.dp(if (advancedMode) 8 else 10),
                    padBottomPx = style.dp(4),
                    endIcon = infoIcon,
                    iconGapPx = style.dp(4),
                    gravity = Gravity.CENTER,
                )
                badge.isClickable = advancedMode
                badge.setOnClickListener(if (advancedMode) View.OnClickListener { advancedPane.showAppOnlyExplainDialog() } else null)
            }
            // On portrait/narrow viewports, host the category chip cleanly inside the advanced
            // second-row scrollable meta strip so top header stays [Back] [Title] [Traditional|Advanced].
            // Avoid placing a second standalone ⓘ next to the existing [仅 App ⓘ] pill in Advanced mode.
            if (!sections.wideLandscape) {
                val infoBtn = sections.headerInfoButton
                (categoryChip.parent as? ViewGroup)?.removeView(categoryChip)
                (infoBtn?.parent as? ViewGroup)?.removeView(infoBtn)
                if (advancedMode) {
                    advancedPane.categorySlot.visibility = View.VISIBLE
                    advancedPane.categorySlot.addView(categoryChip, LinearLayout.LayoutParams(-2, -2))
                } else {
                    advancedPane.categorySlot.visibility = View.GONE
                    sections.headerCategoryHost.addView(categoryChip, LinearLayout.LayoutParams(-2, -2))
                    if (infoBtn != null) {
                        sections.headerCategoryHost.addView(infoBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply {
                            marginStart = style.dp(4)
                        })
                    }
                }
            }
            if (advancedMode) {
                advancedPane.bind(advancedProfile, advancedTempC, advancedStageIndex)
                syncHeaderTempButton()
            }
        }

        fun snapshotTraditionalForUpgrade(): CustomCurveDocument {
            return runCatching { parsedTraditional() }.getOrElse {
                val safeTemp = runCatching { CurveMetadataInput.temperature(temperature.text.toString()) }
                    .getOrDefault(source.temperatureC)
                val safeCup = runCatching { CurveMetadataInput.targetWeight(cup.text.toString()) }
                    .getOrDefault(source.targetHundredthsGram)
                val liveStages = (0 until stageCount).map { idx ->
                    val t = runCatching { CurveDraftNumber.parse(fields.getValue("target-$idx").text.toString(), 1) }
                        .getOrDefault(if (flowMode) 25 else 90).coerceIn(10, if (flowMode) 100 else 120)
                    val w = runCatching { CurveDraftNumber.parse(fields.getValue("water-$idx").text.toString(), 1) }
                        .getOrDefault(200).coerceIn(50, 9990)
                    CustomCurveDocument.Stage(t, w)
                }
                val pre = runCatching { CurveDraftNumber.parse(bloom.text.toString(), 0) }.getOrDefault(0).coerceIn(0, 127)
                val dur = runCatching { CurveDraftNumber.parse(duration.text.toString(), 0) }.getOrDefault(0).coerceIn(0, 254)
                val cfg = CustomCurveDocument.Configuration(
                    pressureLogic = pressureLogic,
                    variableFlowLogic = flowMode,
                    firstSegmentFlowMode = flowMode && firstFlow,
                    preinfusionSeconds = pre,
                    firstDurationSeconds = dur,
                    compensationHundredthsGram = 0,
                    inactiveStages = List((4 - liveStages.size).coerceAtLeast(0)) { CustomCurveDocument.Stage(0, 0) },
                )
                CustomCurveDocument(
                    id = draftId,
                    name = name.text.toString().trim().ifEmpty { source.name },
                    temperatureC = safeTemp,
                    targetHundredthsGram = safeCup,
                    controlMode = if (flowMode) CustomCurveDocument.ControlMode.FLOW else CustomCurveDocument.ControlMode.PRESSURE,
                    stages = liveStages,
                    configuration = cfg,
                    category = selectedCategory,
                )
            }
        }

        fun applyDowngradeToTraditional(profile: AdvancedCurveProfile) {
            val trad = AdvancedCurveMapper.toTraditionalDocument(
                id = draftId,
                name = name.text.toString().trim().ifEmpty { source.name },
                temperatureC = advancedTempC,
                category = selectedCategory,
                profile = profile,
            )
            temperature.setText(trad.temperatureC.toString())
            cup.setText(CurveDraftNumber.format(trad.targetHundredthsGram, 2))
            flowMode = trad.controlMode == CustomCurveDocument.ControlMode.FLOW
            firstFlow = trad.configuration?.firstSegmentFlowMode == true
            pressureLogic = trad.configuration?.pressureLogic == true
            stageCount = trad.stages.size.coerceIn(1, 4)
            for (i in 0..3) {
                val st = trad.stages.getOrNull(i)
                fields.getValue("target-$i").setText(st?.let { CurveDraftNumber.format(it.target, 1) }.orEmpty())
                fields.getValue("water-$i").setText(st?.let { CurveDraftNumber.format(it.waterTenthsMl, 1) }.orEmpty())
            }
            bloom.setText((trad.configuration?.preinfusionSeconds ?: 0).toString())
            duration.setText((trad.configuration?.firstDurationSeconds ?: 0).toString())
            selectedStageIndex = 0
            advancedMode = false
            refreshStageVisibility()
            units()
            syncEditorModeUi()
        }

        editorModeSwitch = CurveEditorSegments(
            this,
            style.visual,
            getString(R.string.curve_editor_mode_traditional),
            getString(R.string.curve_editor_mode_advanced),
        ).apply {
            tag = "product/form/curve-editor/editor-mode"
            compact()
            applySegmentPalette(this, flowAccent = false)
            select(advancedMode)
            sections.editorModeHost.addView(this, LinearLayout.LayoutParams(-2, -2))
            onSelected = { wantAdvanced ->
                if (wantAdvanced && !advancedMode) {
                    val liveTrad = snapshotTraditionalForUpgrade()
                    advancedProfile = AdvancedCurveMapper.fromTraditional(liveTrad)
                    advancedTempC = liveTrad.temperatureC
                    advancedStageIndex = 0
                    advancedMode = true
                    syncEditorModeUi()
                } else if (!wantAdvanced && advancedMode) {
                    val check = AdvancedCurveMapper.checkDowngrade(advancedProfile)
                    if (check.lossless) {
                        applyDowngradeToTraditional(advancedProfile)
                    } else {
                        select(true)
                        val bullets = check.reasons.map { reason ->
                            when (reason) {
                                AdvancedCurveMapper.DowngradeReason.TOO_MANY_STAGES ->
                                    getString(R.string.advanced_downgrade_reason_stages, advancedProfile.stages.size)
                                AdvancedCurveMapper.DowngradeReason.MIXED_PRESSURE_FLOW ->
                                    getString(R.string.advanced_downgrade_reason_mixed)
                                AdvancedCurveMapper.DowngradeReason.WEIGHT_STAGE_CUTS,
                                AdvancedCurveMapper.DowngradeReason.MID_TIME_STAGE_CUTS ->
                                    getString(R.string.advanced_downgrade_reason_weight)
                                AdvancedCurveMapper.DowngradeReason.SENSOR_OR_DUAL_EXITS ->
                                    getString(R.string.advanced_downgrade_reason_sensor_or_dual)
                                AdvancedCurveMapper.DowngradeReason.UNSUPPORTED_BLOOM_POSITION ->
                                    getString(R.string.advanced_downgrade_reason_bloom)
                                AdvancedCurveMapper.DowngradeReason.SAFETY_GUARD_OVERRIDES ->
                                    getString(R.string.advanced_downgrade_reason_safety)
                            }
                        }.distinct().joinToString("\n• ", prefix = "• ")
                        AppDialog.show(
                            AlertDialog.Builder(this@CurveEditorActivity)
                                .setTitle(R.string.advanced_downgrade_title)
                                .setMessage(getString(R.string.advanced_downgrade_message, bullets))
                                .setNegativeButton(R.string.advanced_downgrade_stay, null)
                                .setPositiveButton(R.string.advanced_downgrade_confirm) { _, _ ->
                                    applyDowngradeToTraditional(advancedProfile)
                                }
                                .create(),
                        )
                    }
                }
            }
        }
        syncEditorModeUi()

        // 8. Fixed Bottom Footer: [Advanced Trigger]  ...  [Cancel] [Save Copy?] [Save] [Save & Use]
        val actionButtons = mutableListOf<View>()
        val rightActions = object : ViewGroup(this) {
            private val rows = mutableListOf<List<View>>()
            override fun onMeasure(w: Int, h: Int) {
                val maxW = MeasureSpec.getSize(w)
                val gap = style.dp(8)
                val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
                rows.clear()
                var current = mutableListOf<View>()
                var used = 0
                visible.forEach { child ->
                    child.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), free)
                    val need = if (current.isEmpty()) child.measuredWidth else gap + child.measuredWidth
                    if (current.isNotEmpty() && used + need > maxW) {
                        rows += current; current = mutableListOf(); used = 0
                    }
                    if (current.isNotEmpty()) used += gap
                    current += child; used += child.measuredWidth
                }
                if (current.isNotEmpty()) rows += current
                val totalH = rows.sumOf { r -> r.maxOf { it.measuredHeight } } + gap * (rows.size - 1).coerceAtLeast(0)
                setMeasuredDimension(maxW, totalH)
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val gap = style.dp(8)
                var y = 0
                rows.forEach { row ->
                    val rowH = row.maxOf { it.measuredHeight }
                    val rowW = row.sumOf { it.measuredWidth } + gap * (row.size - 1).coerceAtLeast(0)
                    var x = (width - rowW).coerceAtLeast(0)
                    row.forEach { child ->
                        val top = y + (rowH - child.measuredHeight) / 2
                        child.layout(x, top, x + child.measuredWidth, top + child.measuredHeight)
                        x += child.measuredWidth + gap
                    }
                    y += rowH + gap
                }
            }
        }
        val studioFooter = style.visual.studio
        fun styleFooterPill(btn: Button, primary: Boolean, withTrailingArrow: Boolean = false) {
            btn.setSingleLine(true)
            btn.minHeight = style.dp(48)
            btn.minimumHeight = style.dp(48)
            if (studioFooter) {
                val fill = if (primary) style.visual.shape(style.visual.primary, outline = false, radius = 999)
                else style.visual.shape(style.visual.surface, outline = true, radius = 999)
                val ripple = android.content.res.ColorStateList.valueOf(
                    wallpaperTint(if (primary) style.visual.onAccent else style.visual.ink, 32),
                )
                btn.background = android.graphics.drawable.RippleDrawable(ripple, fill, fill)
                btn.setTextColor(if (primary) style.visual.onAccent else style.visual.ink)
            }
            if (withTrailingArrow) {
                val arrow = StudioOpticalIconDrawable(
                    kind = StudioOpticalIconDrawable.Kind.ARROW_RIGHT,
                    color = if (primary) style.visual.onAccent else style.visual.ink,
                    sizePx = style.dp(15),
                    strokeWidthPx = 1.8f * density,
                )
                OpticalTextCentering.setCenteredInlineTrailingIcon(
                    view = btn,
                    label = btn.text.toString(),
                    icon = arrow,
                    gapPx = style.dp(6),
                    padStartPx = style.dp(if (primary) 20 else 16),
                    padTopPx = style.dp(10),
                    padEndPx = style.dp(if (primary) 20 else 16),
                    padBottomPx = style.dp(10),
                    gravity = Gravity.CENTER,
                )
            } else {
                OpticalTextCentering.centerPillButton(
                    view = btn,
                    padStartPx = style.dp(if (primary) 20 else 16),
                    padTopPx = style.dp(10),
                    padEndPx = style.dp(16),
                    padBottomPx = style.dp(10),
                    gravity = Gravity.CENTER,
                )
            }
        }

        val cancelBtn = style.visual.action(LinearLayout(this), getString(R.string.beans_cancel), "product/form/curve-editor/cancel", top = 0) { requestExit() }.apply {
            (parent as ViewGroup).removeView(this)
            styleFooterPill(this, primary = false)
            protectPhotoSection(style.visual)
        }
        footerCancelRef = cancelBtn
        cancelBtn.visibility = if (sections.wideLandscape && !advancedMode) View.VISIBLE else View.GONE
        rightActions.addView(cancelBtn)

        val saveLabel = if (aiRequested) when (aiDraftKind) {
            AiCurveCard.Kind.REPLACE -> R.string.ai_curve_editor_save_changes
            AiCurveCard.Kind.COPY_FACTORY -> R.string.curve_editor_save_copy
            else -> R.string.curve_editor_create
        } else when {
            localSource -> R.string.manual_curve_save_changes
            sourceId == null -> R.string.curve_editor_create
            else -> R.string.manual_curve_save_copy
        }
        fun setSaveEnabled(enabled: Boolean) {
            actionButtons.forEach { it.isEnabled = enabled }
        }
        fun performSave(asCopy: Boolean, useAfterSave: Boolean) {
            if (isFinishing) return
            val doc = runCatching { parsed() }.getOrElse { showError(it); return }
            val available = (application as MobileApplication).customCurvesResult.getOrNull()
            if (available == null) { error.setText(R.string.profiles_unavailable); setSaveEnabled(false); return }
            setSaveEnabled(false)
            if (asCopy) {
                val suffix = " " + getString(R.string.curve_editor_copy_suffix)
                val copyName = if (doc.name.endsWith(suffix)) doc.name else (doc.name + suffix).take(40)
                val copyDoc = doc.copy(id = CustomCurveDocument.newId(), name = copyName)
                val saved = runCatching { available.saveCopy(copyDoc) }.getOrNull()
                val kind = if (copyDoc.isAdvancedMode) "custom_advanced" else "espresso"
                (application as MobileApplication).analytics.trackRecipeImported("clone_template", kind, success = saved != null)
                if (saved != null) finishSaved(saved.id, useAfterSave)
                else { error.setText(R.string.profiles_save_failed); setSaveEnabled(true) }
                return
            }
            if (localSource) {
                val baseline = manualEdit
                val result = runCatching {
                    if (baseline == null) CustomCurveStore.ManualSave.STALE
                    else available.saveManualEdit(doc, baseline) {
                        (application as MobileApplication).curveDeletionGuards.values.none { it(doc.id) }
                    }
                }.getOrNull()
                if (result == CustomCurveStore.ManualSave.SAVED) finishSaved(doc.id, useAfterSave)
                else {
                    error.setText(when (result) {
                        CustomCurveStore.ManualSave.STALE -> R.string.manual_curve_stale
                        CustomCurveStore.ManualSave.IN_USE -> R.string.manual_curve_in_use
                        else -> R.string.profiles_save_failed
                    })
                    setSaveEnabled(result != CustomCurveStore.ManualSave.STALE)
                }
                return
            }
            val saved = runCatching {
                if (aiRequested) requireNotNull(aiDraft).saveFromEditor(doc, available) { id ->
                    (application as MobileApplication).curveDeletionGuards.values.none { it(id) }
                } else if (sourceId == null) doc.also { available.save(it) } else available.saveCopy(doc)
            }.getOrNull()
            val recipeSource = when {
                sourceId != null -> "clone_template"
                else -> "create_custom"
            }
            val recipeKind = if (doc.isAdvancedMode) "custom_advanced" else "espresso"
            (application as MobileApplication).analytics.trackRecipeImported(recipeSource, recipeKind, success = saved != null)
            if (saved != null) finishSaved(saved.id, useAfterSave)
            else { error.setText(if (aiRequested) R.string.ai_curve_editor_expired else R.string.profiles_save_failed); setSaveEnabled(!aiRequested) }
        }
        val save = style.visual.action(LinearLayout(this), getString(saveLabel),
            "product/form/curve-editor/save", primary = false, top = 0) { performSave(asCopy = false, useAfterSave = false) }.apply {
            (parent as ViewGroup).removeView(this)
            styleFooterPill(this, primary = false)
            protectPhotoSection(style.visual)
        }
        actionButtons += save
        val saveAndUse = style.visual.action(LinearLayout(this), getString(R.string.curve_editor_save_and_use),
            "product/form/curve-editor/save-and-use", primary = true, top = 0) { performSave(asCopy = false, useAfterSave = true) }.apply {
            (parent as ViewGroup).removeView(this)
            styleFooterPill(this, primary = true, withTrailingArrow = true)
            keepOwnBackdropTreatment()
        }
        actionButtons += saveAndUse

        val footerRow = if (sections.wideLandscape) {
            val leftFooter = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(advTrigger, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
            }
            if (localSource && !aiRequested) {
                val saveCopyBtn = style.visual.action(LinearLayout(this), getString(R.string.curve_editor_save_as_copy),
                    "product/form/curve-editor/save-copy", primary = false, top = 0) { performSave(asCopy = true, useAfterSave = false) }.apply {
                    (parent as ViewGroup).removeView(this)
                    styleFooterPill(this, primary = false)
                    protectPhotoSection(style.visual)
                }
                actionButtons += saveCopyBtn
                leftFooter.addView(saveCopyBtn, LinearLayout.LayoutParams(-2, -2))
            }
            rightActions.addView(save)
            rightActions.addView(saveAndUse)
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(leftFooter, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(12) })
                addView(rightActions, LinearLayout.LayoutParams(0, -2, 1f))
            }
        } else {
            // Designer + PM spec: clean single-row full-pill footer on phone portrait/narrow.
            // Top-left back arrow handles cancel; "Save as Copy" folds into a circular "···" menu button.
            cancelBtn.visibility = View.GONE
            val singleActionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            if (localSource && !aiRequested) {
                val moreBtn = android.widget.ImageButton(this).apply {
                    tag = "product/form/curve-editor/more-actions"
                    contentDescription = getString(R.string.curve_editor_more_actions)
                    setImageDrawable(
                        StudioOpticalIconDrawable(
                            kind = StudioOpticalIconDrawable.Kind.MORE_DOTS,
                            color = style.visual.ink,
                            sizePx = style.dp(20),
                            strokeWidthPx = 1.6f * density,
                        ),
                    )
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                    setPadding(0, 0, 0, 0)
                    minimumWidth = style.dp(48)
                    minimumHeight = style.dp(48)
                    val fill = style.visual.shape(style.visual.surface, true, if (studioFooter) 999 else 12)
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(wallpaperTint(style.visual.ink, 28)),
                        fill,
                        fill,
                    )
                    keepOwnBackdropTreatment()
                    setOnClickListener {
                        AppDialog.choices(
                            this@CurveEditorActivity,
                            getString(R.string.curve_editor_more_actions),
                            listOf(getString(R.string.curve_editor_save_as_copy)),
                        ) { idx ->
                            if (idx == 0) performSave(asCopy = true, useAfterSave = false)
                        }
                    }
                }
                actionButtons += moreBtn
                singleActionRow.addView(moreBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(8) })
            }
            singleActionRow.addView(save, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            singleActionRow.addView(saveAndUse, LinearLayout.LayoutParams(0, -2, 1.2f))
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(advTrigger, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(6) })
                addView(singleActionRow, LinearLayout.LayoutParams(-1, -2))
            }
        }
        if (aiRequested) setSaveEnabled(aiDraft?.available() == true)
        sections.actions.addView(footerRow, LinearLayout.LayoutParams(-1, -2))
        if (savedInstanceState?.getBoolean("confirmDiscard") == true) requestExit()
    }

    private fun finishSaved(id: String, useAfterSave: Boolean = false) {
        if (decentImportReport != null) {
            (application as MobileApplication).analytics.trackRecipeImported(
                decentImportSource ?: "paste_link",
                "espresso",
                success = true,
            )
        }
        if (useAfterSave && callingActivity == null) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true)
                    .putExtra(MainActivity.EXTRA_OPEN_CURVE_ID, id),
            )
            finish()
            return
        }
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(SAVED_CURVE_ID, id)
                .putExtra(CurveSequenceEditorActivity.USE_AFTER_SAVE, useAfterSave)
                .apply {
                    if (decentImportReport != null) {
                        putExtra(CurveImportPreviewActivity.IMPORT_STATUS, CurveImportPreviewActivity.STATUS_SAVED)
                    }
                },
        )
        finish()
    }

    private fun hasUnsavedChanges(): Boolean {
        val source = sourceDocument?.takeIf { it.isEditable } ?: return false
        if (advancedMode != source.isAdvancedMode) return true
        if (advancedMode) {
            return advancedProfile != source.advancedProfile ||
                advancedTempC != source.temperatureC ||
                selectedCategory != source.category ||
                fields["name"]?.text?.toString() != originalInput["name"]
        }
        return stageCount != source.stages.size ||
            selectedCategory != source.category ||
            flowMode != (source.controlMode == CustomCurveDocument.ControlMode.FLOW) ||
            (flowMode && firstFlow) != (source.configuration?.firstSegmentFlowMode == true) ||
            pressureLogic != (source.configuration?.pressureLogic == true) ||
            fields.any { (key, field) -> field.text.toString() != originalInput.getValue(key) }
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
                .create(),
        )
    }

    override fun onDestroy() {
        discardDialog?.dismiss()
        if (isFinishing && !isChangingConfigurations) AiCurveEditorDrafts.remove(aiDraftToken)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("confirmDiscard", discardDialog?.isShowing == true)
        aiDraftKind?.let { outState.putString("aiDraftKind", it.name) }
        outState.putString("draftId", draftId)
        outState.putInt("stageCount", stageCount)
        outState.putBoolean("hasCategory", true)
        outState.putString("selectedCategory", selectedCategory)
        outState.putInt("selectedStageIndex", selectedStageIndex)
        outState.putBoolean("advancedExpanded", advancedExpanded)
        outState.putBoolean("advancedMode", advancedMode)
        outState.putString("advancedProfileJson", advancedProfile.toJson().toString())
        decentImportReport?.let { outState.putString("decentImportReport", it.toJson().toString()) }
        decentImportSource?.let { outState.putString("decentImportSource", it) }
        outState.putBoolean("decentBannerDismissed", decentBannerDismissed)
        outState.putInt("advancedTempC", advancedTempC)
        outState.putInt("advancedStageIndex", advancedStageIndex)
        sourceDocument?.let { outState.putString("sourceDocument", it.encode()) }
        manualEdit?.let {
            outState.putString("manualEditEpoch", it.epoch)
            outState.putLong("manualEditRevision", it.revision)
        }
        outState.putBoolean("flowMode", flowMode)
        outState.putBoolean("firstFlow", firstFlow)
        outState.putBoolean("pressureLogic", pressureLogic)
        outState.putBoolean("pressureBeforeFlow", pressureBeforeFlow)
        outState.putBoolean("modeSwitchTouched", modeSwitchTouched)
        fields.forEach { (key, field) -> outState.putString(key, field.text.toString()) }
        form?.save(outState, fields)
    }
}
