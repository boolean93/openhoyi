package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback

class CurveEditorActivity : ThemedActivity() {
    private class FieldFailure(val key: String, val label: Int) : IllegalArgumentException()
    companion object {
        const val CURVE_ID = "curveId"
        internal const val AI_DRAFT = "io.openhoyi.mobile.ai_curve_draft"
        internal const val SAVED_CURVE_ID = "io.openhoyi.mobile.saved_curve_id"
    }
    private var aiDraftToken: String? = null
    private var aiDraftKind: AiCurveCard.Kind? = null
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
        val localSource = !aiRequested && sourceId?.startsWith("draft-") == true
        if (localSource && sourceId != null) {
            manualEdit = if (savedInstanceState == null) store.manualEditSnapshot(sourceId)
            else if (restoredSource?.id == sourceId && savedInstanceState.containsKey("manualEditRevision")) {
                savedInstanceState.getString("manualEditEpoch")?.let {
                    CustomCurveStore.ManualEdit(restoredSource, it, savedInstanceState.getLong("manualEditRevision"))
                }
            } else null
        }
        val source = restoredSource ?: aiDraft?.seed ?: when {
            aiRequested -> null
            sourceId == null -> CustomCurveDocument(draftId, getString(R.string.profiles_default_name), 93, 3600,
                CustomCurveDocument.ControlMode.PRESSURE, listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)))
            localSource -> manualEdit?.document ?: store.find(sourceId)
            else -> (application as MobileApplication).curves.find(sourceId)?.takeIf { it.factoryCurve != null }
                ?.let { item -> runCatching { CustomCurveDocument.fromLibraryItem(item, draftId) }.getOrNull() }
        }
        if (source == null) { HoyiUi.label(this, body, getString(if (aiRequested) R.string.ai_curve_editor_expired else R.string.profiles_missing), 17); return }
        if (aiRequested && aiDraft?.available() != true) HoyiUi.label(this, body, getString(R.string.ai_curve_editor_expired), 17)
        sourceDocument = source
        draftId = source.id
        if (!source.isEditable) { profileCard(body, source); return }
        flowMode = savedInstanceState?.getBoolean("flowMode") ?: (source.controlMode == CustomCurveDocument.ControlMode.FLOW)
        firstFlow = savedInstanceState?.getBoolean("firstFlow") ?: (source.configuration?.firstSegmentFlowMode == true)
        pressureLogic = savedInstanceState?.getBoolean("pressureLogic") ?: (source.configuration?.pressureLogic == true)
        pressureBeforeFlow = savedInstanceState?.getBoolean("pressureBeforeFlow") ?: false
        modeSwitchTouched = savedInstanceState?.getBoolean("modeSwitchTouched") ?: false
        selectedCategory = if (savedInstanceState != null && savedInstanceState.containsKey("hasCategory")) {
            savedInstanceState.getString("selectedCategory")
        } else source.category
        selectedStageIndex = savedInstanceState?.getInt("selectedStageIndex") ?: 0
        stageCount = savedInstanceState?.getInt("stageCount") ?: source.stages.size
        val sections = TaskCurveEditorForm(this, body, style)
        form = sections
        val categoryChoices = listOf<String?>(null, "浅烘", "中烘", "深烘", "超萃")
        val categoryChip = style.visual.action(sections.headerCategoryHost, "", "product/form/curve-editor/category", top = 0) {}.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            minimumHeight = style.dp(36); minHeight = style.dp(36)
            minWidth = 0; minimumWidth = 0
            setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
            background = style.visual.shape(style.visual.surface, true, 999)
            setTextColor(style.visual.ink)
            keepOwnBackdropTreatment()
        }
        fun renderCategoryChip() {
            val display = selectedCategory ?: getString(R.string.curve_editor_category_uncategorized)
            categoryChip.text = getString(R.string.curve_editor_category_label, display)
            categoryChip.contentDescription = categoryChip.text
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
        fun field(parent: LinearLayout, key: String, label: Int, initial: String, numeric: Boolean = true,
            compactLabel: String? = null, tableCell: Boolean = false, inlineTitle: Boolean = false): EditText {
            val input = if (inlineTitle) EditText(this).apply {
                id = View.generateViewId()
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                parent.addView(this, LinearLayout.LayoutParams(-1, -2))
            } else if (tableCell) EditText(this).apply {
                id = View.generateViewId()
                textSize = 16f
                typeface = TaskTypography.face(this@CurveEditorActivity, 400)
                includeFontPadding = false
                setTextColor(getColor(R.color.mobile_text))
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSingleLine(true)
                minimumHeight = HoyiUi.dp(this@CurveEditorActivity, 52)
                setPadding(HoyiUi.dp(this@CurveEditorActivity, 12), HoyiUi.dp(this@CurveEditorActivity, 8),
                    HoyiUi.dp(this@CurveEditorActivity, 12), HoyiUi.dp(this@CurveEditorActivity, 8))
                background = HoyiUi.shape(this@CurveEditorActivity, R.color.mobile_surface, 10, R.color.mobile_border)
                parent.addView(this, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = HoyiUi.dp(this@CurveEditorActivity, 8) })
            } else beanInput(parent, label, numeric).also { editor ->
                if (compactLabel != null) for (index in 0 until parent.childCount) {
                    val title = parent.getChildAt(index) as? android.widget.TextView ?: continue
                    if (title.labelFor == editor.id) {
                        title.text = compactLabel
                        style.label(title)
                    }
                }
            }
            style.input(input, "curve-editor", key)
            input.minimumHeight = style.dp(48); input.minHeight = style.dp(48)
            input.contentDescription = getString(label)
            input.tooltipText = getString(label)
            fields[key] = input
            originalInput[key] = initial
            input.setText(savedInstanceState?.getString(key) ?: initial)
            return input
        }
        fun attachSteppers(
            editor: EditText,
            stepTenths: Int,
            scale: Int,
            minScaled: () -> Int,
            maxScaled: () -> Int,
            onStep: (() -> Unit)? = null,
        ) {
            val unitWrapper = editor.parent as? View ?: return
            val host = unitWrapper.parent as? LinearLayout ?: return
            val idx = host.indexOfChild(unitWrapper)
            if (idx < 0) return
            val lp = unitWrapper.layoutParams
            host.removeViewAt(idx)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                tag = "curve-editor-stepper-wrap"
            }
            fun stepButton(symbol: String, descRes: Int, delta: Int): android.widget.Button =
                android.widget.Button(this).apply {
                    text = symbol
                    isAllCaps = false
                    isFocusable = false
                    isFocusableInTouchMode = false
                    contentDescription = getString(descRes)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
                    typeface = TaskTypography.face(this@CurveEditorActivity, 500)
                    setTextColor(style.visual.ink)
                    setPadding(0, 0, 0, 0)
                    minWidth = style.dp(36); minimumWidth = style.dp(36)
                    minHeight = style.dp(44); minimumHeight = style.dp(44)
                    background = style.visual.shape(style.visual.page, true, 10)
                    keepOwnBackdropTreatment()
                    setOnClickListener {
                        val current = runCatching { CurveDraftNumber.parse(editor.text.toString(), scale) }
                            .getOrElse { minScaled() }
                        val lo = minScaled()
                        val hi = maxScaled()
                        val next = (current + delta).coerceIn(lo, hi)
                        editor.setText(CurveDraftNumber.format(next, scale))
                        editor.setSelection(editor.text.length)
                        onStep?.invoke()
                    }
                }
            val minus = stepButton("−", R.string.curve_editor_step_minus, -stepTenths)
            val plus = stepButton("+", R.string.curve_editor_step_plus, stepTenths)
            row.addView(minus, LinearLayout.LayoutParams(style.dp(36), style.dp(44)).apply { marginEnd = style.dp(4) })
            row.addView(unitWrapper, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(plus, LinearLayout.LayoutParams(style.dp(36), style.dp(44)).apply { marginStart = style.dp(4) })
            host.addView(row, idx, lp)
        }
        val name = field(sections.metadata[0], "name", R.string.profiles_name, source.name, false,
            compactLabel = getString(R.string.profiles_name), inlineTitle = true)
        // A borderless, directly editable title. Long names scroll inside the title, never over navigation.
        name.apply {
            background = null
            backgroundTintList = null
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = TaskTypography.face(this@CurveEditorActivity, 700)
            if (android.os.Build.VERSION.SDK_INT >= 28) setLineHeight(AppTextUnits.pixels(resources, 32f).toInt())
            setPaddingRelative(0, style.dp(8), style.dp(8), style.dp(8))
            minimumHeight = style.dp(48); minHeight = style.dp(48)
            setSingleLine(true)
            setHorizontallyScrolling(true)
            hint = getString(R.string.profiles_name)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setSelectAllOnFocus(true)
        }
        val temperature = field(sections.metadata[1], "temperature", R.string.profiles_temperature, source.temperatureC.toString(),
            compactLabel = getString(R.string.curve_editor_temperature_short))
        val cup = field(sections.metadata[2], "cup", R.string.profiles_cup, CurveDraftNumber.format(source.targetHundredthsGram, 2),
            compactLabel = getString(R.string.curve_preview_weight))
        temperature.inputType = android.text.InputType.TYPE_CLASS_NUMBER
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
        style.unit(temperature, "°C", "curve-editor", "temperature")
        style.unit(cup, "g", "curve-editor", "cup")
        attachSteppers(temperature, stepTenths = 1, scale = 0, minScaled = { 75 }, maxScaled = { 105 })
        attachSteppers(cup, stepTenths = 100, scale = 2, minScaled = { 0 }, maxScaled = { 20000 })
        fun numericRow(container: LinearLayout, label: Int, tag: String? = null): LinearLayout = object : LinearLayout(this@CurveEditorActivity) {
                init {
                    isBaselineAligned = false
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(style.visual.text(getString(label), TaskProductVisualStyle.auxiliary, tag, true), LayoutParams(-2, -2))
                    container.addView(this, LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
                }
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val title = getChildAt(0)
                    val inputHost = if (childCount > 1) getChildAt(1) else null
                    fun input(view: View?): EditText? = when (view) {
                        is EditText -> view
                        is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { input(view.getChildAt(it)) }
                        else -> null
                    }
                    val editor = input(inputHost)
                    val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    title.measure(free, free)
                    // Measuring the actual unit wrapper updates the real compound padding for bar/mL/s.
                    inputHost?.measure(free, free)
                    val stepperExtra = if (inputHost?.tag == "curve-editor-stepper-wrap") style.dp(84) else 0
                    val digits = (editor?.let {
                        kotlin.math.ceil(android.text.Layout.getDesiredWidth("6553.5", it.paint).toDouble()).toInt() +
                            it.compoundPaddingLeft + it.compoundPaddingRight + style.dp(4)
                    } ?: 0) + stepperExtra
                    val available = View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                    val stacked = title.measuredWidth + style.dp(8) + digits > available
                    orientation = if (stacked) VERTICAL else HORIZONTAL
                    (title.layoutParams as LayoutParams).apply {
                        width = if (stacked) -1 else -2
                        bottomMargin = if (stacked) style.dp(6) else 0
                    }
                    (inputHost?.layoutParams as? LayoutParams)?.apply {
                        width = if (stacked) -1 else 0
                        weight = if (stacked) 0f else 1f
                        marginStart = if (stacked) 0 else style.dp(8)
                        resolveLayoutDirection(this@CurveEditorActivity.resources.configuration.layoutDirection)
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
        val fieldErrors = linkedMapOf<String, android.widget.TextView>()
        fun attachError(key: String, editor: EditText, container: LinearLayout) {
            val label = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
                tag = "curve-editor-error-$key"; visibility = View.GONE
                setTextColor(getColor(R.color.mobile_danger))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            var holder: View = editor
            while (holder.parent !== container) holder = holder.parent as View
            container.addView(label, container.indexOfChild(holder) + 1, LinearLayout.LayoutParams(-1, -2))
            fieldErrors[key] = label
        }
        val preview = CurveEditorPreviewView(this, style.visual).apply { tag = "task-form-stage-preview" }
        fun selectStage(index: Int, scroll: Boolean = false) {
            val bounded = index.coerceIn(0, (stageCount - 1).coerceAtLeast(0))
            selectedStageIndex = bounded
            preview.selectedStageIndex = bounded
            sections.highlightStage(bounded)
            if (scroll) sections.scrollToStage(bounded)
        }
        (0..3).forEach { index ->
            val stage = source.allStages.getOrNull(index) ?: CustomCurveDocument.Stage(60, 100)
            val unused = index >= source.stages.size && source.configuration == null
            val row = sections.stageRows[index]
            row.setOnClickListener { selectStage(index) }
            fun quantity(label: Int, tag: String) = numericRow(row, label, tag)
            val target = field(quantity(R.string.curve_editor_target_pressure, "curve-stage-target-label-$index"), "target-$index", R.string.profiles_pressure, if (unused) "" else CurveDraftNumber.format(stage.target, 1), tableCell = true)
            val water = field(quantity(R.string.curve_editor_stage_water, "curve-stage-water-label-$index"), "water-$index", R.string.profiles_water, if (unused) "" else CurveDraftNumber.format(stage.waterTenthsMl, 1), tableCell = true)
            style.unit(target, "bar", "curve-editor", "target-$index")
            style.unit(water, "mL", "curve-editor", "water-$index")
            attachSteppers(
                target,
                stepTenths = 5,
                scale = 1,
                minScaled = {
                    val flow = flowMode && (index > 0 || firstFlow)
                    if (flow) 10 else if (index == 0) 5 else 10
                },
                maxScaled = {
                    val flow = flowMode && (index > 0 || firstFlow)
                    if (flow) 100 else 120
                },
                onStep = { selectStage(index) },
            )
            attachSteppers(
                water,
                stepTenths = 50,
                scale = 1,
                minScaled = { if (flowMode && index == 0) 0 else 50 },
                maxScaled = { 9990 },
                onStep = { selectStage(index) },
            )
            target.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) selectStage(index) }
            water.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) selectStage(index) }
            attachError("target-$index", target, row)
            attachError("water-$index", water, row)
        }
        fun settingRow(parent: LinearLayout, label: Int) = numericRow(parent, label)
        val totalLimit = field(settingRow(sections.waterLimit, R.string.profiles_total_water_limit_title), "total-water-limit", R.string.profiles_total_water_limit,
            source.totalWaterLimitMl?.toString().orEmpty(), tableCell = true).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.profiles_total_water_limit_hint)
        }
        style.unit(totalLimit, "mL", "curve-editor", "total-water-limit")
        attachError("total-water-limit", totalLimit, sections.waterLimit)
        val assignedWater = style.visual.text("", TaskProductVisualStyle.auxiliary,
            "product/form/curve-editor/assigned-water", true)
        style.visual.add(sections.waterLimit, assignedWater, 8)
        val modeHint = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
            tag = "curve-editor-mode-hint"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        sections.stageHeader.addView(modeHint, LinearLayout.LayoutParams(-1, -2))
        fun updateModeHint() {
            val tail = (stageCount..3).map { index ->
                runCatching {
                    CustomCurveDocument.Stage(CurveDraftNumber.parse(fields.getValue("target-$index").text.toString(), 1),
                        CurveDraftNumber.parse(fields.getValue("water-$index").text.toString(), 1)).also {
                        require(it.target in 0..255 && it.waterTenthsMl in 0..65535)
                    }
                }.getOrDefault(source.allStages[index])
            }
            val editedTail = tail.indices.any { tail[it] != source.allStages[stageCount + it] }
            val configured = flowMode || pressureLogic || source.configuration != null ||
                ((sourceId != null || editedTail) && tail.any { it.target != 0 || it.waterTenthsMl != 0 }) ||
                listOf("preinfusion", "first-duration", "compensation").any { key ->
                    fields[key]?.text?.toString()?.trim()?.toBigDecimalOrNull()?.signum()?.let { it != 0 } == true
                }
            modeHint.visibility = if (stageCount == 1 && configured) View.VISIBLE else View.GONE
            modeHint.setText(R.string.flow_editor_complete_stage_error)
            modeHint.setTextColor(getColor(R.color.mobile_danger))
        }
        var previewChanged: () -> Unit = {}
        lateinit var firstModePicker: CurveEditorSegments
        lateinit var controlSwitch: CurveEditorSegments
        lateinit var logicSwitch: CurveEditorSegments
        fun units() {
            (0..3).forEach { index ->
                val flow = flowMode && (index > 0 || firstFlow)
                sections.setStageType(index, flow)
                sections.stageModes[index].text = getString(when {
                    flowMode && index == 0 && !firstFlow -> R.string.curve_editor_mode_first_pressure
                    flow && pressureLogic -> R.string.curve_editor_mode_flow_fast
                    flow -> R.string.curve_editor_mode_flow_slow
                    pressureLogic -> R.string.curve_editor_mode_pressure_follow
                    else -> R.string.curve_editor_mode_pressure_constant
                })
                sections.stageRows[index].findViewWithTag<android.widget.TextView>("curve-stage-target-label-$index").setText(
                    if (flow) R.string.curve_editor_target_flow else R.string.curve_editor_target_pressure)
                val target = fields.getValue("target-$index")
                (target.parent as? android.view.ViewGroup)?.findViewWithTag<android.widget.TextView>("product/form/curve-editor/target-$index/unit")?.text = if (flow) "mL/s" else "bar"
                target.contentDescription = getString(when {
                    flow -> R.string.flow_editor_flow_target
                    flowMode -> R.string.flow_editor_first_pressure_error
                    source.configuration != null && index == 0 -> R.string.flow_editor_complete_first_pressure
                    source.configuration != null -> R.string.flow_editor_complete_next_pressure
                    else -> R.string.profiles_pressure
                })
                target.tooltipText = target.contentDescription
            }
            firstModePicker.isEnabled = flowMode
            firstModePicker.visibility = if (flowMode) View.VISIBLE else View.GONE
            sections.firstModeHost.visibility = View.VISIBLE
            sections.stageModes[0].visibility = if (flowMode) View.GONE else View.VISIBLE
            firstModePicker.contentDescription = getString(R.string.flow_editor_first) + " · " + sections.stageModes[0].text
            // First-stage type is independent; stages 2–4 share the global control and logic bits.
            firstModePicker.labels(getString(R.string.curve_editor_mode_first_pressure), getString(R.string.curve_editor_first_flow))
            firstModePicker.select(firstFlow)
            controlSwitch.colors(colors.pressureFill, colors.flowFill)
            controlSwitch.select(flowMode)
            firstModePicker.colors(colors.pressureFill, colors.flowFill)
            logicSwitch.colors(colors.fill(flowMode), colors.fill(flowMode))
            logicSwitch.labels(getString(if (flowMode) R.string.curve_control_slow else R.string.curve_control_constant),
                getString(if (flowMode) R.string.curve_control_fast else R.string.curve_control_follow))
            logicSwitch.select(pressureLogic)
            updateModeHint()
            previewChanged()
        }
        controlSwitch = CurveEditorSegments(this, style.visual,
            getString(R.string.curve_control_pressure), getString(R.string.curve_control_flow)).apply {
            tag = "product/form/curve-editor/control-mode"
            compact()
            contentDescription = getString(R.string.curve_editor_global_mode_label)
            sections.globalModeHost.addView(this, LinearLayout.LayoutParams(-1, -2))
            onSelected = { checked ->
                modeSwitchTouched = true
                val next = CurveModeSelection(flowMode, pressureLogic, pressureBeforeFlow).selectFlow(checked)
                flowMode = next.flow; pressureLogic = next.pressure; pressureBeforeFlow = next.pressureBeforeFlow
                units()
            }
        }
        firstModePicker = CurveEditorSegments(this, style.visual,
            getString(R.string.curve_editor_mode_first_pressure), getString(R.string.curve_editor_first_flow)).apply {
            tag = "product/form/curve-editor/first-mode"
            compact()
            select(firstFlow)
            sections.firstModeHost.addView(this, LinearLayout.LayoutParams(-1, -2))
            onSelected = { firstFlow = it; units() }
        }
        logicSwitch = CurveEditorSegments(this, style.visual, "", "").apply {
            tag = "product/form/curve-editor/pressure-logic"
            compact()
            contentDescription = getString(R.string.curve_editor_shared_mode)
            sections.globalLogicHost.addView(this, LinearLayout.LayoutParams(-1, -2))
            onSelected = { pressureLogic = it; units() }
        }
        val bloom = field(settingRow(sections.configurationFields, R.string.curve_editor_bloom_short), "preinfusion", R.string.flow_editor_preinfusion,
            (source.configuration?.preinfusionSeconds ?: 0).toString(), tableCell = true).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val duration = field(settingRow(sections.configurationFields, R.string.curve_editor_duration_short), "first-duration", R.string.flow_editor_first_duration,
            (source.configuration?.firstDurationSeconds ?: 0).toString(), tableCell = true).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val compensation = field(settingRow(sections.configurationFields, R.string.curve_editor_compensation_short), "compensation", R.string.flow_editor_compensation,
            CurveDraftNumber.format(source.configuration?.compensationHundredthsGram ?: 0, 2), tableCell = true).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        style.unit(bloom, "s", "curve-editor", "preinfusion")
        style.unit(duration, "s", "curve-editor", "first-duration")
        style.unit(compensation, "g", "curve-editor", "compensation")
        attachError("preinfusion", bloom, sections.configurationFields)
        attachError("first-duration", duration, sections.configurationFields)
        attachError("compensation", compensation, sections.configurationFields)
        fun visibility() {
            sections.setStageCount(stageCount)
            selectStage(selectedStageIndex.coerceAtMost(stageCount - 1))
            updateModeHint()
            previewChanged()
        }
        sections.onStageCountChanged { count ->
            val grew = count > stageCount
            stageCount = count
            if (grew) {
                val newIdx = count - 1
                if (fields.getValue("target-$newIdx").text.isNullOrBlank()) fields.getValue("target-$newIdx").setText("6")
                if (fields.getValue("water-$newIdx").text.isNullOrBlank()) fields.getValue("water-$newIdx").setText("20")
                selectedStageIndex = newIdx
            }
            visibility()
        }
        sections.onStageRemoved { removeIndex ->
            if (stageCount <= 1 || removeIndex !in 0 until stageCount) return@onStageRemoved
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
            visibility()
        }
        visibility()
        val error = style.error(beanError(body)).apply { visibility = View.GONE }
        error.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                error.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        fun parsed(): CustomCurveDocument {
            val targetTemperature = try { CurveMetadataInput.temperature(temperature.text.toString()) }
                catch (_: IllegalArgumentException) { throw FieldFailure("temperature", R.string.profiles_temperature) }
            val targetCup = try { CurveMetadataInput.targetWeight(cup.text.toString()) }
                catch (_: IllegalArgumentException) { throw FieldFailure("cup", R.string.profiles_cup) }
            val allStages = (0..3).map {
                fun stage() = CustomCurveDocument.Stage(CurveDraftNumber.parse(fields.getValue("target-$it").text.toString(), 1),
                    CurveDraftNumber.parse(fields.getValue("water-$it").text.toString(), 1)).also { value ->
                        require(value.target in 0..255 && value.waterTenthsMl in 0..65535)
                    }
                // A removed, unfinished card must not block saving the remaining active stages.
                // Valid hidden edits survive; invalid hidden input retains its original protocol slot.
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
            // Reducing an old four-stage recipe must retain its hidden slots after reopening.
            val tail = allStages.drop(stageCount)
            val editedTail = tail.indices.any { tail[it] != source.allStages[stageCount + it] }
            val complete = source.configuration != null || flowMode || pressureLogic || preinfusion != 0 || firstDuration != 0 || compensationValue != 0 ||
                ((sourceId != null || editedTail) && tail.any { it.target != 0 || it.waterTenthsMl != 0 })
            if (complete && stageCount < 2) throw FieldFailure("target-0", R.string.flow_editor_complete_stage_error)
            if (preinfusion !in 0..127) throw FieldFailure("preinfusion", R.string.flow_editor_bloom_error)
            if (firstDuration !in 0..254) throw FieldFailure("first-duration", R.string.flow_editor_time_error)
            if (compensationValue !in -10000..10000) throw FieldFailure("compensation", R.string.flow_editor_compensation_error)
            stages.forEachIndexed { index, stage ->
                val range = when { flowMode && (index > 0 || firstFlow) -> 10..100; flowMode -> 5..100
                    complete && index == 0 -> 5..120; complete -> 10..120; else -> 0..120 }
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
            val config = if (complete)
                CustomCurveDocument.Configuration(pressureLogic, flowMode, flowMode && firstFlow, preinfusion, firstDuration,
                    compensationValue, tail) else null
            return CustomCurveDocument(draftId, name.text.toString().trim(),
                targetTemperature, targetCup,
                if (flowMode) CustomCurveDocument.ControlMode.FLOW else CustomCurveDocument.ControlMode.PRESSURE,
                stages, limit, config, category = selectedCategory).also { it.validate() }
        }
        fun showError(failure: Throwable) {
            error.text = if (failure is FieldFailure) {
                fields[failure.key]?.apply { setError(getString(failure.label)); requestFocus() }
                getString(failure.label)
            } else if (failure is CurveWaterLimitException) {
                val message = getString(R.string.profiles_total_water_limit_invalid, 1, failure.maximumMl)
                totalLimit.error = message; totalLimit.requestFocus()
                fieldErrors.getValue("total-water-limit").apply { text = message; visibility = View.VISIBLE }
                message
            }
            else getString(R.string.flow_editor_invalid)
        }
        preview.onStageTapped = { index -> selectStage(index, scroll = true) }
        val previewHeader = style.visual.row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(style.visual.text(getString(R.string.profiles_preview), TaskProductVisualStyle.section),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(style.visual.text(getString(R.string.curve_editor_preview_tap_hint), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            })
        }
        sections.supportingBody.addView(previewHeader, LinearLayout.LayoutParams(-1, -2))
        val previewScroll = android.widget.HorizontalScrollView(this).apply {
            isFillViewport = true
            addView(preview, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        val previewHeightDp = if (sections.wideLandscape) 196 else 148
        sections.supportingBody.addView(previewScroll, LinearLayout.LayoutParams(-1, HoyiUi.dp(this, previewHeightDp)).apply {
            topMargin = style.dp(6)
        })
        val kpiTemp = style.visual.text("", TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiCup = style.visual.text("", TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiWater = style.visual.text("", TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiRow = style.visual.row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            fun chip(label: String, valueView: android.widget.TextView): LinearLayout = style.visual.column().apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(style.dp(6), style.dp(6), style.dp(6), style.dp(6))
                background = style.visual.shape(style.visual.page, true, 10)
                addView(style.visual.text(label, TaskProductVisualStyle.auxiliary, secondary = true).apply {
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                })
                addView(valueView.apply {
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = TaskTypography.face(this@CurveEditorActivity, 700)
                })
            }
            addView(chip(getString(R.string.curve_editor_temperature_short), kpiTemp), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
            addView(chip(getString(R.string.curve_preview_weight), kpiCup), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
            addView(chip(getString(R.string.curve_editor_kpi_water), kpiWater), LinearLayout.LayoutParams(0, -2, 1f))
        }
        sections.supportingBody.addView(kpiRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        val previewStatus = style.visual.text("", TaskProductVisualStyle.auxiliary).apply {
            style.visual.add(sections.supportingBody, this, 4)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        previewChanged = {
            updateModeHint()
            val tempText = temperature.text.toString().trim().takeIf { it.isNotEmpty() }?.let { "${it}°C" } ?: "—"
            val cupText = cup.text.toString().trim().takeIf { it.isNotEmpty() }?.let { "${it}g" } ?: "—"
            kpiTemp.text = tempText
            kpiCup.text = cupText
            val totalWaterTenths = runCatching {
                (0 until stageCount).sumOf {
                    CurveDraftNumber.parse(fields.getValue("water-$it").text.toString(), 1).also { require(it in 0..65535) }
                }
            }.getOrNull()
            assignedWater.text = totalWaterTenths?.let {
                getString(R.string.profiles_assigned_water, CurveDraftNumber.format(it, 1))
            } ?: getString(R.string.profiles_assigned_water_invalid)
            kpiWater.text = totalWaterTenths?.let { "${CurveDraftNumber.format(it, 1)}mL" } ?: "—"
            val draftPreview = CurveEditorPreview.parse((0 until stageCount).map {
                fields.getValue("target-$it").text.toString() to fields.getValue("water-$it").text.toString()
            }, flowMode, firstFlow, source.configuration != null || flowMode || pressureLogic ||
                (sourceId != null && source.allStages.drop(stageCount).any { it.target != 0 || it.waterTenthsMl != 0 }) ||
                listOf(bloom, duration, compensation).any { (it.text.toString().toBigDecimalOrNull()?.compareTo(java.math.BigDecimal.ZERO) ?: 0) != 0 })
            draftPreview.stages.forEachIndexed { index, stage ->
                listOf("target-$index" to stage.targetError, "water-$index" to stage.waterError).forEach { (key, reason) ->
                    val label = fieldErrors.getValue(key)
                    label.visibility = if (reason == null) View.GONE else View.VISIBLE
                    label.text = when (reason) {
                        CurveEditorPreview.Error.REQUIRED -> getString(R.string.curve_editor_value_required)
                        CurveEditorPreview.Error.NUMBER -> getString(R.string.curve_editor_value_number)
                        CurveEditorPreview.Error.RANGE -> if (key.startsWith("target")) getString(R.string.curve_editor_target_range,
                            CurveDraftNumber.format(stage.targetRange.first, 1), CurveDraftNumber.format(stage.targetRange.last, 1),
                            if (stage.flow) "mL/s" else "bar")
                            else getString(R.string.curve_editor_water_range, CurveDraftNumber.format(stage.waterRange.first, 1),
                                CurveDraftNumber.format(stage.waterRange.last, 1))
                        null -> ""
                    }
                }
            }
            val settingFailures = CurveEditorSettings.errors(
                bloom.text.toString(), duration.text.toString(), compensation.text.toString(), totalLimit.text.toString(),
                draftPreview.totalWater, flowMode, draftPreview.stages.firstOrNull()?.water,
                cup.text.toString())
            settingFailures.forEach { (key, reason) ->
                val message = when (reason) {
                    CurveEditorSettings.Error.BLOOM -> getString(R.string.flow_editor_bloom_error)
                    CurveEditorSettings.Error.DURATION -> getString(R.string.flow_editor_time_error)
                    CurveEditorSettings.Error.EXIT -> getString(R.string.flow_editor_exit_error)
                    CurveEditorSettings.Error.COMPENSATION -> getString(R.string.flow_editor_compensation_error)
                    CurveEditorSettings.Error.COMPENSATION_TARGET -> getString(R.string.flow_editor_compensation_target_error)
                    CurveEditorSettings.Error.TOTAL -> getString(R.string.profiles_total_water_limit_invalid, 1,
                        maxOf(((draftPreview.totalWater ?: 0) + 9) / 10, 800))
                    null -> ""
                }
                fieldErrors.getValue(key).apply { text = message; visibility = if (reason == null) View.GONE else View.VISIBLE }
            }
            fieldErrors.forEach { (key, label) -> if (label.visibility == View.GONE) fields[key]?.error = null }
            preview.model = draftPreview
            preview.selectedStageIndex = selectedStageIndex.coerceIn(0, (stageCount - 1).coerceAtLeast(0))
            previewStatus.visibility = if (draftPreview.invalid) View.VISIBLE else View.GONE
            previewStatus.setText(R.string.curve_editor_preview_incomplete)
            Unit
        }
        fields.values.forEach { field ->
            field.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    // Allow partial input while typing; clear an old error as soon as it is corrected.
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
        previewChanged()
        units()
        selectStage(selectedStageIndex)
        sections.restore(savedInstanceState, fields)
        val actionButtons = mutableListOf<android.widget.Button>()
        val actionRow = object : android.view.ViewGroup(this) {
            private val rows = mutableListOf<List<View>>()
            override fun onMeasure(w: Int, h: Int) {
                val maxW = View.MeasureSpec.getSize(w)
                val gap = style.dp(8)
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
                rows.clear()
                var current = mutableListOf<View>()
                var used = 0
                visible.forEach { child ->
                    child.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST), free)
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
        val cancelBtn = style.visual.action(LinearLayout(this), getString(R.string.beans_cancel), "product/form/curve-editor/cancel", top = 0) { requestExit() }.apply {
            (parent as android.view.ViewGroup).removeView(this)
            protectPhotoSection(style.visual)
        }
        actionRow.addView(cancelBtn)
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
                val copyDoc = doc.copy(id = CustomCurveDocument.newId())
                val saved = runCatching { available.saveCopy(copyDoc) }.getOrNull()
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
            if (saved != null) finishSaved(saved.id, useAfterSave)
            else { error.setText(if (aiRequested) R.string.ai_curve_editor_expired else R.string.profiles_save_failed); setSaveEnabled(!aiRequested) }
        }
        if (localSource && !aiRequested) {
            val saveCopyBtn = style.visual.action(LinearLayout(this), getString(R.string.curve_editor_save_as_copy),
                "product/form/curve-editor/save-copy", primary = false, top = 0) { performSave(asCopy = true, useAfterSave = false) }.apply {
                (parent as android.view.ViewGroup).removeView(this)
                protectPhotoSection(style.visual)
            }
            actionButtons += saveCopyBtn
            actionRow.addView(saveCopyBtn)
        }
        val save = style.visual.action(LinearLayout(this), getString(saveLabel),
            "product/form/curve-editor/save", primary = false, top = 0) { performSave(asCopy = false, useAfterSave = false) }.apply {
            (parent as android.view.ViewGroup).removeView(this)
            protectPhotoSection(style.visual)
        }
        actionButtons += save
        actionRow.addView(save)
        val saveAndUse = style.visual.action(LinearLayout(this), getString(R.string.curve_editor_save_and_use),
            "product/form/curve-editor/save-and-use", primary = true, top = 0) { performSave(asCopy = false, useAfterSave = true) }.apply {
            (parent as android.view.ViewGroup).removeView(this)
            keepOwnBackdropTreatment()
        }
        actionButtons += saveAndUse
        actionRow.addView(saveAndUse)
        if (aiRequested) setSaveEnabled(aiDraft?.available() == true)
        sections.actions.addView(actionRow, LinearLayout.LayoutParams(-1, -2))
        if (savedInstanceState?.getBoolean("confirmDiscard") == true) requestExit()
    }

    private fun finishSaved(id: String, useAfterSave: Boolean = false) {
        setResult(RESULT_OK, Intent()
            .putExtra(SAVED_CURVE_ID, id)
            .putExtra(CurveSequenceEditorActivity.USE_AFTER_SAVE, useAfterSave))
        finish()
    }

    private fun hasUnsavedChanges(): Boolean {
        val source = sourceDocument?.takeIf { it.isEditable } ?: return false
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
        discardDialog = AppDialog.show(AlertDialog.Builder(this)
            .setTitle(R.string.curve_editor_unsaved)
            .setNegativeButton(R.string.curve_editor_discard) { _, _ -> finish() }
            .setPositiveButton(R.string.curve_editor_continue, null)
            .create())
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
        outState.putString("draftId", draftId); outState.putInt("stageCount", stageCount)
        outState.putBoolean("hasCategory", true)
        outState.putString("selectedCategory", selectedCategory)
        outState.putInt("selectedStageIndex", selectedStageIndex)
        sourceDocument?.let { outState.putString("sourceDocument", it.encode()) }
        manualEdit?.let {
            outState.putString("manualEditEpoch", it.epoch)
            outState.putLong("manualEditRevision", it.revision)
        }
        outState.putBoolean("flowMode", flowMode); outState.putBoolean("firstFlow", firstFlow); outState.putBoolean("pressureLogic", pressureLogic)
        outState.putBoolean("pressureBeforeFlow", pressureBeforeFlow)
        outState.putBoolean("modeSwitchTouched", modeSwitchTouched)
        fields.forEach { (key, field) -> outState.putString(key, field.text.toString()) }
        form?.save(outState, fields)
    }
}
