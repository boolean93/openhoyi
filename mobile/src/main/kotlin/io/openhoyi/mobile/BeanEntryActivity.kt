package io.openhoyi.mobile

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

class BeanEntryActivity : ThemedActivity() {
    companion object {
        internal const val AI_DRAFT = "io.openhoyi.mobile.ai_bean_draft"
        const val EXTRA_EDIT_BATCH_ID = "editBeanBatchId"

        fun intentForEdit(context: Context, batchId: String): Intent =
            Intent(context, BeanEntryActivity::class.java).putExtra(EXTRA_EDIT_BATCH_ID, batchId)
    }

    private var editBatchId: String? = null
    private var aiDraftToken: String? = null
    private var aiPrefilled = false
    private var eventId = UUID.randomUUID().toString()
    private var batchId = UUID.randomUUID().toString()
    private var newBeanId = UUID.randomUUID().toString()
    private var dateDialog: DatePickerDialog? = null
    private var curveDialog: android.app.AlertDialog? = null
    private var expiredDialog: android.app.AlertDialog? = null
    private var discardDialog: android.app.AlertDialog? = null
    private var initialFormFingerprint: String? = null
    private var saved = false
    private var section = 0
    private var selectedBeanId: String? = null
    private var rememberedBeanId: String? = null
    private var existingMode = false
    private var newNameDraft = ""
    private var newFlavorDraft = ""
    private val existingFlavorDrafts = linkedMapOf<String, String>()
    private var activeFlavorBeanId: String? = null
    private var form: TaskFormSections? = null
    private val fields = linkedMapOf<String, EditText>()

    // v3 accordion & selection state
    private var selectedRoastLevel: String = ""
    private var selectedBrewStyle: String = ""
    private var selectedDefaultCurveId: String = ""
    private var defaultCurveExplicitlySet: Boolean = false
    private var selectedStorageStatus: String = ""
    private var draftCurrency: String = ""
    private var selectedRating: Int? = null
    private val accordionExpanded = booleanArrayOf(false, false, false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editBatchId = savedInstanceState?.getString("editBatchId")
            ?: intent.getStringExtra(EXTRA_EDIT_BATCH_ID)?.takeIf { it.isNotBlank() }
        eventId = savedInstanceState?.getString("eventId") ?: eventId
        batchId = savedInstanceState?.getString("batchId") ?: batchId
        newBeanId = savedInstanceState?.getString("newBeanId") ?: newBeanId
        selectedBeanId = savedInstanceState?.getString("selectedBeanId")
        existingMode = savedInstanceState?.getBoolean("existingMode") ?: (selectedBeanId != null)
        rememberedBeanId = savedInstanceState?.getString("rememberedBeanId") ?: selectedBeanId
        newNameDraft = savedInstanceState?.getString("newNameDraft") ?: savedInstanceState?.getString("name").orEmpty()
        newFlavorDraft = savedInstanceState?.getString("newFlavorDraft") ?: savedInstanceState?.getString("flavor").orEmpty()
        savedInstanceState?.getBundle("existingFlavorDrafts")?.let { bundle ->
            bundle.keySet().forEach { key -> bundle.getString(key)?.let { existingFlavorDrafts[key] = it } }
        }
        selectedRoastLevel = savedInstanceState?.getString("selectedRoastLevel").orEmpty()
        selectedBrewStyle = savedInstanceState?.getString("selectedBrewStyle").orEmpty()
        selectedDefaultCurveId = savedInstanceState?.getString("selectedDefaultCurveId").orEmpty()
        defaultCurveExplicitlySet = savedInstanceState?.getBoolean("defaultCurveExplicitlySet") ?: false
        selectedStorageStatus = savedInstanceState?.getString("selectedStorageStatus").orEmpty()
        draftCurrency = savedInstanceState?.getString("draftCurrency").orEmpty()
        selectedRating = savedInstanceState?.getInt("selectedRating", 0)?.takeIf { it in 1..5 }
        savedInstanceState?.getBooleanArray("accordionExpanded")?.let { restored ->
            for (i in accordionExpanded.indices) {
                if (i < restored.size) accordionExpanded[i] = restored[i]
            }
        }
        saved = savedInstanceState?.getBoolean("saved") ?: false
        if (saved) { finish(); return }

        val app = application as MobileApplication
        val style = TaskProductFormStyle(this)
        val isEditMode = editBatchId != null
        val body = style.visual.page(
            this,
            getString(if (isEditMode) R.string.bean_v3_edit_title else R.string.beans_entry_title),
        )
        val inventory = beanInventory(body) ?: return
        val editingBatch = editBatchId?.let { targetId ->
            inventory.batches().find { it.batch.id == targetId }
        }
        if (isEditMode && editingBatch == null) {
            style.visual.add(body, style.visual.text(getString(R.string.beans_missing)))
            return
        }

        val editingMeta = editingBatch?.let { app.beanMetadataFor(it.batch.bean.id) }
        val editingBatchMeta = editingBatch?.let { app.beanBatchMetadataFor(it.batch.id) }
        if (savedInstanceState == null && editingBatch != null && editingMeta != null && editingBatchMeta != null) {
            selectedRoastLevel = editingMeta.roastLevel
            selectedBrewStyle = editingMeta.brewStyle
            selectedDefaultCurveId = editingMeta.defaultCurveId
            selectedStorageStatus = BeanMetadataStore.effectiveStorageStatus(editingBatchMeta)
            draftCurrency = editingBatchMeta.currency
            selectedRating = editingMeta.rating
            newNameDraft = app.beanDisplayNameFor(editingBatch.batch.bean.id, editingBatch.batch.bean.name)
            newFlavorDraft = editingMeta.flavorNotes
            accordionExpanded[0] = BeanArchiveVisibility.hasRoastCardData(editingMeta, editingBatchMeta) ||
                editingMeta.defaultCurveId.isNotBlank()
            accordionExpanded[1] = BeanArchiveVisibility.hasOriginCardData(editingMeta, editingBatchMeta)
            accordionExpanded[2] = editingMeta.restDays != null || editingMeta.peakDays != null ||
                editingBatchMeta.priceCents != null || editingMeta.rating != null ||
                editingMeta.brewNotes.isNotBlank() || editingBatchMeta.remark.isNotBlank() ||
                editingBatchMeta.storageStatus.isNotBlank()
        }

        aiDraftToken = intent.getStringExtra(AI_DRAFT)
        val aiProposal = if (savedInstanceState == null && aiDraftToken != null) {
            AiActionEditorDrafts.getBean(aiDraftToken)
                ?.takeIf { it.available() }
                ?.proposal
                ?.takeIf { p ->
                    if (isEditMode) p.operation == "edit_bean_batch" && p.batchId == editBatchId
                    else p.operation != "edit_bean_batch"
                }
        } else null
        if (savedInstanceState == null && aiDraftToken != null && aiProposal == null) {
            AiActionEditorDrafts.removeBean(aiDraftToken)
            showExpiredDraftDialog(finishOnDismiss = true)
            return
        }
        aiPrefilled = savedInstanceState?.getBoolean("aiPrefilled") ?: (aiProposal != null)
        if (aiProposal != null) {
            if (isEditMode) {
                newNameDraft = aiProposal.beanName
                newFlavorDraft = aiProposal.flavorNotes.orEmpty()
                selectedRoastLevel = aiProposal.roastLevel.orEmpty()
                selectedBrewStyle = aiProposal.brewStyle.orEmpty()
                aiProposal.defaultCurveId?.let { selectedDefaultCurveId = it }
                selectedStorageStatus = aiProposal.storageStatus ?: selectedStorageStatus
                draftCurrency = aiProposal.currency.orEmpty()
                selectedRating = aiProposal.rating
                if (aiProposal.hasV3RoastFields()) accordionExpanded[0] = true
                if (aiProposal.hasV3OriginFields()) accordionExpanded[1] = true
                if (aiProposal.hasV3TastingFields()) accordionExpanded[2] = true
            } else {
                if (aiProposal.beanId != null) {
                    existingMode = true
                    selectedBeanId = aiProposal.beanId
                    rememberedBeanId = aiProposal.beanId
                    aiProposal.flavorNotes?.let { existingFlavorDrafts[aiProposal.beanId] = it }
                } else {
                    existingMode = false
                    selectedBeanId = null
                    newNameDraft = aiProposal.beanName
                    newFlavorDraft = aiProposal.flavorNotes.orEmpty()
                }
                aiProposal.roastLevel?.let { selectedRoastLevel = it }
                aiProposal.brewStyle?.let { selectedBrewStyle = it }
                aiProposal.defaultCurveId?.let {
                    selectedDefaultCurveId = it
                    defaultCurveExplicitlySet = true
                }
                aiProposal.storageStatus?.let { selectedStorageStatus = it }
                aiProposal.currency?.let { draftCurrency = it }
                aiProposal.rating?.let { selectedRating = it }
                if (aiProposal.hasV3RoastFields()) accordionExpanded[0] = true
                if (aiProposal.hasV3OriginFields()) accordionExpanded[1] = true
                if (aiProposal.hasV3TastingFields()) accordionExpanded[2] = true
            }
        }
        if (aiPrefilled) {
            val expiredAfterRestore = aiDraftToken != null && AiActionEditorDrafts.getBean(aiDraftToken)?.available() != true
            style.visual.add(body, style.visual.text(
                getString(if (expiredAfterRestore) R.string.ai_action_draft_expired else R.string.ai_prefill_notice),
                TaskProductVisualStyle.auxiliary,
                "product/form/bean-entry/ai-prefill",
                secondary = !expiredAfterRestore,
            ).apply {
                if (expiredAfterRestore) setTextColor(getColor(R.color.mobile_danger))
            })
        }

        section = savedInstanceState?.getInt("section") ?: 0
        val sections = TaskFormSections(
            this,
            body,
            listOf(
                getString(R.string.task_form_bean_identity),
                getString(R.string.task_form_stock),
                getString(R.string.task_form_dates),
            ),
            section,
            style,
        ) { section = it }
        form = sections
        val card = sections.panels[0].apply { tag = "bean-full-field" }
        val beans = inventory.batches()
            .filterNot { app.isBatchDeleted(it.batch.id) }
            .map { it.batch.bean }.distinctBy { it.id }
        if (beans.isEmpty() || isEditMode) existingMode = false

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            if (style.visual.studio) {
                val pad = style.dp(3)
                setPadding(pad, pad, pad, pad)
                background = style.visual.shape(style.visual.page, true, 999)
            } else {
                background = style.visual.shape(style.visual.surface, true, 8)
            }
            visibility = if (isEditMode) View.GONE else View.VISIBLE
            sections.modeHost.addView(this, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = HoyiUi.dp(this@BeanEntryActivity, if (style.visual.studio) 12 else 8)
            })
        }
        val selector = Spinner(this).apply {
            tag = "bean-existing-choice"
            adapter = style.choiceAdapter(beans.map { app.beanDisplayNameFor(it.id, it.name) })
            minimumHeight = HoyiUi.dp(this@BeanEntryActivity, 52)
            contentDescription = getString(R.string.beans_identity)
            card.addView(this)
        }

        fun input(
            parent: LinearLayout,
            key: String,
            label: Int,
            numeric: Boolean = false,
            initial: String = "",
            hintRes: Int? = null,
        ): EditText = beanInput(parent, label, numeric).also { field ->
            fields[key] = field
            style.input(field, "bean-entry", key)
            if (hintRes != null) field.hint = getString(hintRes)
            field.setText(savedInstanceState?.getString(key) ?: initial)
        }

        val name = input(card, "name", R.string.beans_name, initial = newNameDraft)
        val flavor = input(sections.flavorHost, "flavor", R.string.beans_flavor, initial = newFlavorDraft).apply {
            hint = getString(R.string.beans_flavor_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_FLAVOR_CHARS))
            val minHeightPx = style.twoLineMinimum(this)
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { height = minHeightPx }
        }
        val quantity = input(
            sections.panels[1],
            "quantity",
            R.string.beans_initial_input,
            numeric = true,
            initial = editingBatch?.let { BeanQuantity.formatGrams(it.batch.initialMg) }.orEmpty(),
        ).apply {
            if (isEditMode) isEnabled = false
        }
        listOf(name, flavor, quantity).forEach { field ->
            val parent = field.parent as LinearLayout
            (0 until parent.childCount).map { parent.getChildAt(it) }
                .filterIsInstance<TextView>().single { it.labelFor == field.id }.apply {
                    style.label(this)
                }
        }
        style.unit(quantity, "g", "bean-entry", "quantity")
        val cupsPreview = style.visual.text("", TaskProductVisualStyle.auxiliary, "product/form/bean-entry/cups-preview", secondary = true).apply {
            fontFeatureSettings = "tnum"
            visibility = View.GONE
            setPadding(style.dp(2), style.dp(6), style.dp(2), 0)
        }
        sections.panels[1].addView(cupsPreview, LinearLayout.LayoutParams(-1, -2))

        val roastedInitial = editingBatch?.let { app.beanEffectiveRoastedOn(it.batch)?.toString() }.orEmpty()
        val purchasedInitial = editingBatch?.batch?.purchasedOn?.toString().orEmpty()
        val openedInitial = editingBatch?.let { app.beanEffectiveOpenedOn(it.batch)?.toString() }.orEmpty()

        val roasted = input(sections.panels[2], "roasted", R.string.beans_roasted, initial = roastedInitial)
        val purchased = input(sections.panels[2], "purchased", R.string.beans_purchased, initial = purchasedInitial).apply {
            if (isEditMode) isEnabled = false
        }
        val opened = input(sections.panels[2], "opened", R.string.beans_opened, initial = openedInitial)
        listOf(roasted, purchased, opened).forEach { field ->
            field.hint = "YYYY-MM-DD"
            field.tooltipText = getString(R.string.task_form_optional_iso_dates)
            val parent = field.parent as LinearLayout
            val label = (0 until parent.childCount).map { parent.getChildAt(it) }
                .filterIsInstance<TextView>().single { it.labelFor == field.id }
            parent.removeView(label); parent.removeView(field)
            val dateRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = HoyiUi.dp(this@BeanEntryActivity, 8) })
            }
            style.label(label, belowGap = false)
            label.setPadding(0, 0, HoyiUi.dp(this, 16), 0)
            dateRow.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            val dateInput = android.widget.FrameLayout(this)
            dateRow.addView(dateInput, LinearLayout.LayoutParams(0, -2, 2f))
            field.setPaddingRelative(field.paddingStart, field.paddingTop, HoyiUi.dp(this, 56), field.paddingBottom)
            dateInput.addView(field, android.widget.FrameLayout.LayoutParams(-1, -2))
            val fieldKey = fields.entries.single { it.value === field }.key
            val calendar = android.widget.ImageButton(this).apply {
                tag = "bean-date-picker-$fieldKey"
                contentDescription = label.text
                tooltipText = label.text
                isEnabled = field.isEnabled
                alpha = if (field.isEnabled) 1f else 0.4f
                setImageResource(R.drawable.form_calendar)
                imageTintList = android.content.res.ColorStateList.valueOf(style.visual.muted)
                setPadding(HoyiUi.dp(this@BeanEntryActivity, 12), HoyiUi.dp(this@BeanEntryActivity, 12),
                    HoyiUi.dp(this@BeanEntryActivity, 12), HoyiUi.dp(this@BeanEntryActivity, 12))
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(style.visual.selected),
                    android.graphics.drawable.StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_focused), style.visual.shape(android.graphics.Color.TRANSPARENT, true, 8))
                        addState(intArrayOf(), style.visual.shape(android.graphics.Color.TRANSPARENT, false, 8))
                    }, style.visual.shape(android.graphics.Color.WHITE, radius = 8))
                setOnClickListener {
                    val initial = runCatching { LocalDate.parse(field.text.toString().trim()) }.getOrNull() ?: LocalDate.now()
                    dateDialog?.dismiss()
                    dateDialog = DatePickerDialog(this@BeanEntryActivity, { _, year, month, day ->
                        field.setText(LocalDate.of(year, month + 1, day).toString())
                    }, initial.year, initial.monthValue - 1, initial.dayOfMonth).apply { AppDialog.show(this) }
                }
            }
            dateInput.addView(calendar, android.widget.FrameLayout.LayoutParams(HoyiUi.dp(this, 48), HoyiUi.dp(this, 48),
                Gravity.END or Gravity.CENTER_VERTICAL))
        }

        // === 3 Progressive Specialty Archive Accordions (all collapsed by default in create mode) ===
        val accordionSummaries = arrayOfNulls<TextView>(3)
        fun createAccordion(index: Int, titleRes: Int, tagKey: String): LinearLayout {
            val container = style.visual.column("product/form/bean-entry/accordion/$tagKey").apply {
                background = style.visual.shape(style.visual.page, outline = true, radius = 14)
                setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(8))
                keepOwnBackdropTreatment()
            }
            val headerRow = style.visual.row("product/form/bean-entry/accordion/$tagKey/header").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                isClickable = true
                isFocusable = true
                style.visual.clickable(this)
            }
            val titleCol = style.visual.column()
            style.visual.add(titleCol, style.visual.text(getString(titleRes), TaskProductVisualStyle.action))
            val summaryText = style.visual.text(
                getString(R.string.bean_v3_accordion_optional),
                TaskProductVisualStyle.auxiliary,
                "product/form/bean-entry/accordion/$tagKey/summary",
                secondary = true,
            )
            accordionSummaries[index] = summaryText
            style.visual.add(titleCol, summaryText, 2)
            headerRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            val chevron = HomeVisualIcon(this, "chevron", style.visual.muted).apply {
                rotation = if (accordionExpanded[index]) 90f else 0f
            }
            headerRow.addView(chevron, LinearLayout.LayoutParams(style.dp(20), style.dp(20)))
            container.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

            val bodyCol = style.visual.column("product/form/bean-entry/accordion/$tagKey/body").apply {
                visibility = if (accordionExpanded[index]) View.VISIBLE else View.GONE
                setPadding(0, style.dp(6), 0, style.dp(6))
            }
            container.addView(bodyCol, LinearLayout.LayoutParams(-1, -2))
            headerRow.setOnClickListener {
                accordionExpanded[index] = !accordionExpanded[index]
                bodyCol.visibility = if (accordionExpanded[index]) View.VISIBLE else View.GONE
                chevron.rotation = if (accordionExpanded[index]) 90f else 0f
            }
            sections.extraHost.addView(
                container,
                LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = style.dp(10) },
            )
            return bodyCol
        }

        fun styleFieldLabel(field: EditText) {
            val parent = field.parent as LinearLayout
            (0 until parent.childCount).map { parent.getChildAt(it) }
                .filterIsInstance<TextView>().singleOrNull { it.labelFor == field.id }?.let { style.label(it) }
        }

        fun createSelectableChipGroup(
            parent: LinearLayout,
            labelRes: Int,
            keys: List<String>,
            labelForKey: (String) -> String,
            currentKey: () -> String,
            onPicked: (String) -> Unit,
            tagPrefix: String,
        ): () -> Unit {
            style.visual.add(
                parent,
                style.visual.text(getString(labelRes), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                    setPadding(0, style.dp(8), 0, style.dp(6))
                },
            )
            val flow = ShareChipFlowLayout(this, style.dp(8), style.dp(8))
            val buttons = linkedMapOf<String, Button>()
            fun sync() {
                val active = currentKey()
                buttons.forEach { (key, btn) ->
                    val on = key == active
                    btn.isSelected = on
                    btn.setTextColor(if (on) style.visual.onPrimary else style.visual.ink)
                    btn.background = style.visual.shape(
                        if (on) style.visual.primary else style.visual.surface,
                        outline = !on,
                        radius = 999,
                    )
                }
            }
            keys.forEach { key ->
                val chip = Button(this).apply {
                    tag = "$tagPrefix/$key"
                    text = labelForKey(key)
                    isAllCaps = false
                    stateListAnimator = null
                    elevation = 0f
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = TaskTypography.face(this@BeanEntryActivity, 500)
                    minimumHeight = style.dp(48)
                    minHeight = style.dp(48)
                    minimumWidth = style.dp(48)
                    minWidth = 0
                    setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
                    keepOwnBackdropTreatment()
                    setOnClickListener {
                        onPicked(if (currentKey() == key) "" else key)
                        sync()
                    }
                }
                buttons[key] = chip
                flow.addView(chip)
            }
            parent.addView(flow, LinearLayout.LayoutParams(-1, -2))
            sync()
            return ::sync
        }

        // Accordion 1: Roaster, Roast Level (6-tier), Agtron, Brew Style, Default Dose
        val accRoast = createAccordion(0, R.string.bean_v3_accordion_roast, "roast")
        val roasterField = input(
            accRoast, "roaster", R.string.bean_v3_roaster,
            initial = editingMeta?.roaster.orEmpty(), hintRes = R.string.bean_v3_roaster_hint,
        ).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_ROASTER_CHARS))
            styleFieldLabel(this)
        }

        var refreshAccordionSummaries: () -> Unit = {}
        var updateCupsPreview: () -> Unit = {}
        val syncRoastChips = createSelectableChipGroup(
            parent = accRoast,
            labelRes = R.string.bean_v3_roast_level,
            keys = BeanArchivePresentation.ROAST_LEVEL_KEYS,
            labelForKey = { BeanArchivePresentation.roastLevelLabel(this, it) ?: it },
            currentKey = { selectedRoastLevel },
            onPicked = { selectedRoastLevel = it; refreshAccordionSummaries() },
            tagPrefix = "product/form/bean-entry/roast-chip",
        )
        val agtronField = input(
            accRoast, "agtron", R.string.bean_v3_agtron, numeric = true,
            initial = editingMeta?.agtron?.toString().orEmpty(), hintRes = R.string.bean_v3_agtron_hint,
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            styleFieldLabel(this)
        }
        val syncBrewStyleChips = createSelectableChipGroup(
            parent = accRoast,
            labelRes = R.string.bean_v3_brew_style,
            keys = BeanArchivePresentation.BREW_STYLE_KEYS,
            labelForKey = { BeanArchivePresentation.brewStyleLabel(this, it) ?: it },
            currentKey = { selectedBrewStyle },
            onPicked = { selectedBrewStyle = it; updateCupsPreview(); refreshAccordionSummaries() },
            tagPrefix = "product/form/bean-entry/style-chip",
        )
        val defaultDoseField = input(
            accRoast, "defaultDose", R.string.bean_v3_default_dose, numeric = true,
            initial = editingMeta?.defaultDoseMg?.let(BeanQuantity::formatGrams).orEmpty(),
            hintRes = R.string.bean_v3_default_dose_hint,
        ).also {
            styleFieldLabel(it)
            style.unit(it, "g", "bean-entry", "defaultDose")
        }
        val lastGrindField = input(
            accRoast, "lastGrind", R.string.bean_v3_initial_grind,
            initial = editingMeta?.lastGrind.orEmpty(),
            hintRes = R.string.bean_v3_initial_grind_hint,
        ).apply {
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_GRIND_CHARS))
            styleFieldLabel(this)
        }
        accRoast.addView(
            style.visual.text(
                getString(R.string.bean_v3_initial_grind_helper),
                TaskProductVisualStyle.auxiliary,
                "product/form/bean-entry/initial-grind-helper",
                secondary = true,
            ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2); bottomMargin = style.dp(4) },
        )
        val defaultCurveValueText = style.visual.text(
            "",
            TaskProductVisualStyle.body,
            "product/form/bean-entry/default-curve/value",
        )
        fun refreshDefaultCurveRow() {
            val curveId = selectedDefaultCurveId.takeIf(String::isNotBlank)
            val curveName = curveId?.let { id ->
                runCatching { app.curves.find(id)?.name }.getOrNull()
                    ?: app.historicalCurveName(id)
                    ?: id
            }
            defaultCurveValueText.text = curveName ?: getString(R.string.beans_default_curve_unset)
            defaultCurveValueText.setTextColor(if (curveName != null) style.visual.ink else style.visual.muted)
        }
        val defaultCurveRow = style.visual.row("product/form/bean-entry/default-curve").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            isClickable = true
            isFocusable = true
            style.visual.clickable(this)
            setPadding(style.dp(2), style.dp(8), style.dp(2), style.dp(8))
            setOnClickListener {
                curveDialog?.dismiss()
                curveDialog = showBeanCurvePickerDialog(selectedDefaultCurveId.ifBlank { null }, allowClear = true) { pickedId ->
                    selectedDefaultCurveId = pickedId.orEmpty()
                    defaultCurveExplicitlySet = true
                    refreshDefaultCurveRow()
                    refreshAccordionSummaries()
                }
            }
        }
        val defaultCurveCol = style.visual.column()
        style.visual.add(
            defaultCurveCol,
            style.visual.text(getString(R.string.beans_default_curve_label), TaskProductVisualStyle.auxiliary, secondary = true),
        )
        style.visual.add(defaultCurveCol, defaultCurveValueText, 2)
        defaultCurveRow.addView(defaultCurveCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        defaultCurveRow.addView(HomeVisualIcon(this, "chevron", style.visual.muted), LinearLayout.LayoutParams(style.dp(18), style.dp(18)))
        accRoast.addView(defaultCurveRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        refreshDefaultCurveRow()

        // Accordion 2: Origin & Terroir
        val accOrigin = createAccordion(1, R.string.bean_v3_accordion_origin, "origin")
        val countryField = input(accOrigin, "country", R.string.bean_v3_country, initial = editingMeta?.country.orEmpty(), hintRes = R.string.bean_v3_country_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_COUNTRY_CHARS))
            styleFieldLabel(this)
        }
        val regionField = input(accOrigin, "region", R.string.bean_v3_region, initial = editingMeta?.region.orEmpty(), hintRes = R.string.bean_v3_region_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_REGION_CHARS))
            styleFieldLabel(this)
        }
        val farmField = input(accOrigin, "farm", R.string.bean_v3_farm, initial = editingMeta?.farm.orEmpty(), hintRes = R.string.bean_v3_farm_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_FARM_CHARS))
            styleFieldLabel(this)
        }
        val altitudeField = input(accOrigin, "altitude", R.string.bean_v3_altitude, initial = editingMeta?.altitude.orEmpty(), hintRes = R.string.bean_v3_altitude_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_ALTITUDE_CHARS))
            styleFieldLabel(this)
        }
        val processField = input(accOrigin, "process", R.string.bean_v3_process, initial = editingMeta?.process.orEmpty(), hintRes = R.string.bean_v3_process_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_PROCESS_CHARS))
            styleFieldLabel(this)
        }
        val varietyField = input(accOrigin, "variety", R.string.bean_v3_variety, initial = editingMeta?.variety.orEmpty(), hintRes = R.string.bean_v3_variety_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_VARIETY_CHARS))
            styleFieldLabel(this)
        }
        val lotCodeField = input(accOrigin, "lotCode", R.string.bean_v3_lot_code, initial = editingBatchMeta?.lotCode.orEmpty(), hintRes = R.string.bean_v3_lot_code_hint).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_LOT_CODE_CHARS))
            styleFieldLabel(this)
        }

        // Accordion 3: Resting/Peak Days, Price + Live Cost Calculator, Rating, Brew Notes, Remark
        val accTasting = createAccordion(2, R.string.bean_v3_accordion_tasting, "tasting")
        val restDaysField = input(
            accTasting, "restDays", R.string.bean_v3_rest_days, numeric = true,
            initial = editingMeta?.restDays?.toString().orEmpty(), hintRes = R.string.bean_v3_rest_days_hint,
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            styleFieldLabel(this)
        }
        val peakDaysField = input(
            accTasting, "peakDays", R.string.bean_v3_peak_days, numeric = true,
            initial = editingMeta?.peakDays?.toString().orEmpty(), hintRes = R.string.bean_v3_peak_days_hint,
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            styleFieldLabel(this)
        }
        val priceInitial = editingBatchMeta?.priceCents?.takeIf { it > 0L }?.let(BeanArchivePresentation::formatMoneyYuan).orEmpty()
        val priceField = input(
            accTasting, "price", R.string.bean_v3_price, numeric = true,
            initial = priceInitial, hintRes = R.string.bean_v3_price_hint,
        ).also {
            styleFieldLabel(it)
            style.unit(it, BeanArchivePresentation.currencyUnitLabel(draftCurrency), "bean-entry", "price")
        }
        val costPreview = style.visual.text("", TaskProductVisualStyle.auxiliary, "product/form/bean-entry/cost-preview").apply {
            setTextColor(style.visual.accent)
            fontFeatureSettings = "tnum"
            visibility = View.GONE
            setPadding(style.dp(2), style.dp(6), style.dp(2), style.dp(2))
        }
        accTasting.addView(costPreview, LinearLayout.LayoutParams(-1, -2))

        fun parsePriceCents(raw: String): Long? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return null
            val bd = runCatching { BigDecimal(cleaned) }.getOrNull() ?: return -1L
            if (bd.signum() < 0) return -1L
            return runCatching { bd.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).longValueExact() }.getOrElse { -1L }
        }

        fun updateCostPreview() {
            val priceCents = parsePriceCents(priceField.text.toString())?.takeIf { it > 0L }
            val weightMg = runCatching { BeanQuantity.parseGrams(quantity.text.toString()) }.getOrNull()?.takeIf { it > 0L }
            val doseMg = runCatching {
                defaultDoseField.text.toString().trim().takeIf { it.isNotEmpty() }?.let(BeanQuantity::parseGrams)
            }.getOrNull()?.takeIf { it > 0L }
            val previewText = BeanArchivePresentation.formatLiveCostPreview(this, priceCents, weightMg, doseMg, draftCurrency)
            if (previewText != null) {
                costPreview.text = previewText
                costPreview.visibility = View.VISIBLE
            } else {
                costPreview.text = ""
                costPreview.visibility = View.GONE
            }
        }

        val editDoseLookup = if (isEditMode && editingBatch != null) {
            app.beanCupDoseLookup(inventory = inventory)
        } else {
            null
        }
        updateCupsPreview = {
            val weightMg = runCatching { BeanQuantity.parseGrams(quantity.text.toString()) }.getOrNull()?.takeIf { it > 0L }
            val doseMg = runCatching {
                defaultDoseField.text.toString().trim().takeIf { it.isNotEmpty() }?.let(BeanQuantity::parseGrams)
            }.getOrNull()?.takeIf { it > 0L }
            val est = if (isEditMode && editingBatch != null && editDoseLookup != null) {
                BeanCupEstimate.estimateForEditBatch(
                    initialMg = weightMg,
                    balanceMg = editingBatch.balanceMg,
                    defaultDoseMg = doseMg,
                    brewStyle = selectedBrewStyle,
                    beanId = editingBatch.batch.bean.id,
                    lookup = editDoseLookup,
                )
            } else {
                BeanCupEstimate.estimateForEntry(
                    initialMg = weightMg,
                    defaultDoseMg = doseMg,
                    brewStyle = selectedBrewStyle,
                )
            }
            if (est != null) {
                val doseStr = BeanQuantity.formatGrams(est.doseMg)
                val showRemaining = isEditMode && editingBatch != null && est.balanceMg < est.effectiveTotalMg
                cupsPreview.text = when {
                    showRemaining -> {
                        val res = if (est.totalCups == 1) {
                            R.string.bean_entry_cups_preview_remaining_one
                        } else {
                            R.string.bean_entry_cups_preview_remaining
                        }
                        getString(res, est.remainingCupsDisplay, est.totalCups, doseStr)
                    }
                    est.isLessThanOneCup -> getString(R.string.bean_entry_cups_preview_less_than_one, doseStr)
                    est.totalCups == 1 -> getString(R.string.bean_entry_cups_preview_one, est.totalCups, doseStr)
                    else -> getString(R.string.bean_entry_cups_preview, est.totalCups, doseStr)
                }
                cupsPreview.visibility = View.VISIBLE
            } else {
                cupsPreview.text = ""
                cupsPreview.visibility = View.GONE
            }
        }

        val syncStorageStatusChips = createSelectableChipGroup(
            parent = accTasting,
            labelRes = R.string.bean_v3_storage_status,
            keys = BeanArchivePresentation.STORAGE_STATUS_KEYS,
            labelForKey = { BeanArchivePresentation.storageStatusLabel(this, it) ?: it },
            currentKey = { selectedStorageStatus },
            onPicked = { selectedStorageStatus = it; refreshAccordionSummaries() },
            tagPrefix = "product/form/bean-entry/status-chip",
        )

        style.visual.add(
            accTasting,
            style.visual.text(getString(R.string.bean_v3_rating), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                setPadding(0, style.dp(10), 0, style.dp(4))
            },
        )
        val ratingBar = StarRatingBarView(
            context = this,
            style = style.visual,
            initialRating = selectedRating,
            interactive = true,
            onRatingChanged = {
                selectedRating = it
                refreshAccordionSummaries()
            },
        ).apply { tag = "product/form/bean-entry/rating" }
        accTasting.addView(ratingBar, LinearLayout.LayoutParams(-2, -2))

        val brewNotesField = input(
            accTasting, "brewNotes", R.string.bean_v3_brew_notes,
            initial = editingMeta?.brewNotes.orEmpty(), hintRes = R.string.bean_v3_brew_notes_hint,
        ).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setSingleLine(false)
            minLines = 2
            maxLines = 5
            gravity = Gravity.TOP
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_BREW_NOTES_CHARS))
            val minH = style.twoLineMinimum(this)
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { height = minH }
            styleFieldLabel(this)
        }
        val remarkField = input(
            accTasting, "remark", R.string.bean_v3_remark,
            initial = editingBatchMeta?.remark.orEmpty(), hintRes = R.string.bean_v3_remark_hint,
        ).apply {
            filters = arrayOf(InputFilter.LengthFilter(BeanMetadataStore.MAX_REMARK_CHARS))
            styleFieldLabel(this)
        }

        refreshAccordionSummaries = {
            val c0 = listOf(
                roasterField.text.toString().isNotBlank(),
                selectedRoastLevel.isNotBlank(),
                agtronField.text.toString().isNotBlank(),
                selectedBrewStyle.isNotBlank(),
                defaultDoseField.text.toString().isNotBlank(),
                lastGrindField.text.toString().isNotBlank(),
                selectedDefaultCurveId.isNotBlank(),
            ).count { it }
            val c1 = listOf(
                countryField.text.toString().isNotBlank(),
                regionField.text.toString().isNotBlank(),
                farmField.text.toString().isNotBlank(),
                altitudeField.text.toString().isNotBlank(),
                processField.text.toString().isNotBlank(),
                varietyField.text.toString().isNotBlank(),
                lotCodeField.text.toString().isNotBlank(),
            ).count { it }
            val c2 = listOf(
                restDaysField.text.toString().isNotBlank(),
                peakDaysField.text.toString().isNotBlank(),
                priceField.text.toString().isNotBlank(),
                selectedStorageStatus.isNotBlank(),
                selectedRating != null,
                brewNotesField.text.toString().isNotBlank(),
                remarkField.text.toString().isNotBlank(),
            ).count { it }
            listOf(c0, c1, c2).forEachIndexed { i, count ->
                accordionSummaries[i]?.text = if (count > 0) {
                    getString(R.string.bean_v3_accordion_filled_count, count)
                } else {
                    getString(R.string.bean_v3_accordion_optional)
                }
            }
        }
        val liveWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateCostPreview()
                updateCupsPreview()
                refreshAccordionSummaries()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        }
        listOf(
            quantity, priceField, defaultDoseField, lastGrindField, roasterField, agtronField,
            countryField, regionField, farmField, altitudeField, processField, varietyField, lotCodeField,
            restDaysField, peakDaysField, brewNotesField, remarkField,
        ).forEach { it.addTextChangedListener(liveWatcher) }
        updateCostPreview()
        updateCupsPreview()
        refreshAccordionSummaries()

        val modeButtons = linkedMapOf<Boolean, Button>()
        fun stashCurrentFlavor() {
            val current = flavor.text.toString()
            val prevBeanId = activeFlavorBeanId
            if (prevBeanId != null) existingFlavorDrafts[prevBeanId] = current
            else if (!existingMode) newFlavorDraft = current
        }
        fun renderIdentity(preserveFlavor: Boolean = false) {
            if (isEditMode) {
                selector.visibility = View.GONE
                name.isEnabled = true
                name.visibility = View.VISIBLE
                return
            }
            val bean = beans.find { it.id == rememberedBeanId } ?: beans.firstOrNull()
            rememberedBeanId = bean?.id
            selectedBeanId = if (existingMode) bean?.id else null
            selector.visibility = if (existingMode) View.VISIBLE else View.GONE
            name.isEnabled = !existingMode
            name.visibility = if (existingMode) View.GONE else View.VISIBLE
            val nameParent = name.parent as LinearLayout
            (0 until nameParent.childCount).map { nameParent.getChildAt(it) }
                .filterIsInstance<TextView>().single { it.labelFor == name.id }.visibility = name.visibility
            name.setText(if (existingMode) bean?.name.orEmpty() else newNameDraft)
            activeFlavorBeanId = if (existingMode) bean?.id else null
            if (!preserveFlavor) {
                val targetFlavor = if (existingMode && bean != null) {
                    existingFlavorDrafts[bean.id] ?: app.beanFlavorFor(bean.id).orEmpty()
                } else {
                    newFlavorDraft
                }
                flavor.setText(targetFlavor)
            }
            modeButtons.forEach { (existing, button) ->
                button.isSelected = existing == existingMode
                style.selected(button, button.isSelected)
            }
        }
        listOf(false to R.string.beans_new_identity, true to R.string.beans_existing_identity).forEach { (existing, label) ->
            modeButtons[existing] = HoyiUi.button(this, modeRow, getString(label)) {
                if (existing != existingMode) {
                    if (!existingMode) newNameDraft = name.text.toString()
                    stashCurrentFlavor()
                    existingMode = existing
                    renderIdentity()
                }
            }.apply {
                tag = if (existing) "bean-mode-existing" else "bean-mode-new"
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                style.visual.button(this)
                setPadding(HoyiUi.dp(this@BeanEntryActivity, 8), HoyiUi.dp(this@BeanEntryActivity, 8),
                    HoyiUi.dp(this@BeanEntryActivity, 8), HoyiUi.dp(this@BeanEntryActivity, 8))
                isEnabled = !existing || beans.isNotEmpty()
            }
        }
        val initialChoice = beans.indexOfFirst { it.id == rememberedBeanId }.coerceAtLeast(0)
        if (beans.isNotEmpty()) selector.setSelection(initialChoice)
        selector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!existingMode) return
                val nextId = beans.getOrNull(position)?.id
                if (nextId == activeFlavorBeanId) return
                stashCurrentFlavor()
                rememberedBeanId = nextId
                renderIdentity()
            }
        }
        renderIdentity(preserveFlavor = savedInstanceState != null || isEditMode)
        if (aiProposal != null) {
            if (isEditMode) {
                name.setText(aiProposal.beanName)
                flavor.setText(aiProposal.flavorNotes.orEmpty())
                roasted.setText(aiProposal.roastedOn.orEmpty())
                opened.setText(aiProposal.openedOn.orEmpty())
                roasterField.setText(aiProposal.roaster.orEmpty())
                agtronField.setText(aiProposal.agtron?.toString().orEmpty())
                defaultDoseField.setText(aiProposal.defaultDoseMg?.let(BeanQuantity::formatGrams).orEmpty())
                lastGrindField.setText(aiProposal.lastGrind.orEmpty())
                countryField.setText(aiProposal.country.orEmpty())
                regionField.setText(aiProposal.region.orEmpty())
                farmField.setText(aiProposal.farm.orEmpty())
                altitudeField.setText(aiProposal.altitude.orEmpty())
                processField.setText(aiProposal.process.orEmpty())
                varietyField.setText(aiProposal.variety.orEmpty())
                lotCodeField.setText(aiProposal.lotCode.orEmpty())
                restDaysField.setText(aiProposal.restDays?.toString().orEmpty())
                peakDaysField.setText(aiProposal.peakDays?.toString().orEmpty())
                priceField.setText(aiProposal.priceCents?.takeIf { it > 0L }?.let(BeanArchivePresentation::formatMoneyYuan).orEmpty())
                brewNotesField.setText(aiProposal.brewNotes.orEmpty())
                remarkField.setText(aiProposal.remark.orEmpty())
            } else {
                aiProposal.initialMg?.let { quantity.setText(BeanQuantity.formatGrams(it)) }
                aiProposal.purchasedOn?.let { purchased.setText(it) }
                aiProposal.roastedOn?.let { roasted.setText(it) }
                aiProposal.openedOn?.let { opened.setText(it) }
                aiProposal.roaster?.let { roasterField.setText(it) }
                aiProposal.agtron?.let { agtronField.setText(it.toString()) }
                aiProposal.defaultDoseMg?.let { defaultDoseField.setText(BeanQuantity.formatGrams(it)) }
                aiProposal.lastGrind?.let { lastGrindField.setText(it) }
                aiProposal.country?.let { countryField.setText(it) }
                aiProposal.region?.let { regionField.setText(it) }
                aiProposal.farm?.let { farmField.setText(it) }
                aiProposal.altitude?.let { altitudeField.setText(it) }
                aiProposal.process?.let { processField.setText(it) }
                aiProposal.variety?.let { varietyField.setText(it) }
                aiProposal.lotCode?.let { lotCodeField.setText(it) }
                aiProposal.restDays?.let { restDaysField.setText(it.toString()) }
                aiProposal.peakDays?.let { peakDaysField.setText(it.toString()) }
                aiProposal.priceCents?.takeIf { it > 0L }?.let { priceField.setText(BeanArchivePresentation.formatMoneyYuan(it)) }
                aiProposal.brewNotes?.let { brewNotesField.setText(it) }
                aiProposal.remark?.let { remarkField.setText(it) }
            }
            ratingBar.rating = selectedRating
        }
        syncRoastChips()
        syncBrewStyleChips()
        syncStorageStatusChips()
        updateCostPreview()
        updateCupsPreview()
        refreshAccordionSummaries()
        sections.restore(savedInstanceState, fields)

        fun currentFormFingerprint(): String = UnsavedFormGuard.fingerprint(
            listOf(
                existingMode.toString(),
                selectedBeanId,
                selectedRoastLevel,
                selectedBrewStyle,
                selectedDefaultCurveId,
                selectedStorageStatus,
                draftCurrency,
                selectedRating?.toString(),
            ) + fields.entries.sortedBy { it.key }.map { it.value.text.toString() },
        )
        initialFormFingerprint = savedInstanceState?.getString("initialFormFingerprint") ?: currentFormFingerprint()
        fun requestExit() {
            if (isFinishing || saved || discardDialog?.isShowing == true) return
            if (!UnsavedFormGuard.isDirty(initialFormFingerprint, currentFormFingerprint())) {
                finish()
                return
            }
            discardDialog = AppDialog.show(
                android.app.AlertDialog.Builder(this)
                    .setTitle(R.string.ux_unsaved_changes_title)
                    .setMessage(R.string.ux_unsaved_changes_message)
                    .setNegativeButton(R.string.ux_unsaved_discard) { _, _ -> finish() }
                    .setPositiveButton(R.string.ux_unsaved_continue_editing, null)
                    .create(),
            )
        }
        ((body.tag as? BeanPageRegions)?.header?.getChildAt(0) as? View)?.setOnClickListener { requestExit() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestExit()
        })

        val error = beanError(body)
        style.error(error)
        val actionRow = style.visual.row()
        style.visual.action(actionRow, getString(R.string.beans_cancel), "product/form/bean-entry/cancel", top = 0) { requestExit() }
            .layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) }
        val save = style.visual.action(actionRow, getString(R.string.beans_save), "product/form/bean-entry/save", primary = true, top = 0) {}
        save.layoutParams = LinearLayout.LayoutParams(-2, -2)
        val notice = style.visual.text(
            getString(if (isEditMode) R.string.bean_v3_edit_scope else R.string.task_form_new_batch_notice),
            TaskProductVisualStyle.auxiliary,
            "product/form/bean-entry/scope",
            true,
        )
        sections.actions.addView(style.footer(notice, actionRow, "bean-entry"), LinearLayout.LayoutParams(-1, -2))

        save.setOnClickListener {
            if (saved) return@setOnClickListener
            error.text = ""

            val normalizedFlavor = runCatching { BeanMetadataStore.normalizeFlavor(flavor.text.toString()) }.getOrElse {
                sections.jumpTo(0); error.setText(R.string.beans_flavor_too_long); return@setOnClickListener
            }
            val parsedDates = runCatching {
                listOf(purchased, roasted, opened).map { field ->
                    field.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                        require(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(it))
                        LocalDate.parse(it)
                    }
                }
            }.getOrElse { sections.jumpTo(2); error.setText(R.string.beans_bad_date); return@setOnClickListener }

            // Validate v3 numeric fields strictly matching BeanMetadataStore bounds
            val agtronVal = agtronField.text.toString().trim().takeIf { it.isNotEmpty() }?.let { raw ->
                val n = raw.toIntOrNull()
                if (n == null || n !in 1..BeanMetadataStore.MAX_AGTRON) {
                    error.setText(R.string.bean_v3_bad_agtron); return@setOnClickListener
                }
                n
            }
            val restDaysVal = restDaysField.text.toString().trim().takeIf { it.isNotEmpty() }?.let { raw ->
                val n = raw.toIntOrNull()
                if (n == null || n !in 0..BeanMetadataStore.MAX_REST_DAYS) {
                    error.setText(R.string.bean_v3_bad_days); return@setOnClickListener
                }
                n
            }
            val peakDaysVal = peakDaysField.text.toString().trim().takeIf { it.isNotEmpty() }?.let { raw ->
                val n = raw.toIntOrNull()
                if (n == null || n !in 0..BeanMetadataStore.MAX_PEAK_DAYS) {
                    error.setText(R.string.bean_v3_bad_days); return@setOnClickListener
                }
                n
            }
            val priceCentsVal = parsePriceCents(priceField.text.toString()).also { cents ->
                if (cents != null && (cents < 0L || cents > BeanMetadataStore.MAX_PRICE_CENTS)) {
                    error.setText(R.string.bean_v3_bad_price); return@setOnClickListener
                }
            }?.takeIf { it > 0L }
            val defaultDoseVal = defaultDoseField.text.toString().trim().takeIf { it.isNotEmpty() }?.let { raw ->
                val parsed = runCatching { BeanQuantity.parseGrams(raw) }.getOrNull()
                if (parsed == null || parsed !in 1L..BeanMetadataStore.MAX_DOSE_MG) {
                    error.setText(R.string.bean_v3_bad_dose); return@setOnClickListener
                }
                parsed
            }

            val roasterVal = roasterField.text.toString().trim()
            val lastGrindVal = lastGrindField.text.toString().trim()
            val countryVal = countryField.text.toString().trim()
            val regionVal = regionField.text.toString().trim()
            val farmVal = farmField.text.toString().trim()
            val altitudeVal = altitudeField.text.toString().trim()
            val processVal = processField.text.toString().trim()
            val varietyVal = varietyField.text.toString().trim()
            val lotCodeVal = lotCodeField.text.toString().trim()
            val brewNotesVal = brewNotesField.text.toString().trim()
            val remarkVal = remarkField.text.toString().trim()

            fun persistV3Metadata(targetBeanId: String, targetBatchId: String, updateDisplayName: String?): Boolean {
                val metaStore = app.beanMetadataResult.getOrNull() ?: return false
                val preserveExistingBlank = !isEditMode && existingMode
                return runCatching {
                    metaStore.editBeanProfile(targetBeanId) { prev ->
                        prev.copy(
                            displayName = updateDisplayName ?: prev.displayName,
                            flavorNotes = normalizedFlavor,
                            roaster = if (preserveExistingBlank && roasterVal.isEmpty()) prev.roaster else roasterVal,
                            roastLevel = if (preserveExistingBlank && selectedRoastLevel.isEmpty()) prev.roastLevel else selectedRoastLevel,
                            agtron = agtronVal ?: if (isEditMode) null else prev.agtron,
                            brewStyle = if (preserveExistingBlank && selectedBrewStyle.isEmpty()) prev.brewStyle else selectedBrewStyle,
                            defaultCurveId = when {
                                isEditMode -> selectedDefaultCurveId
                                preserveExistingBlank && !defaultCurveExplicitlySet && selectedDefaultCurveId.isEmpty() -> prev.defaultCurveId
                                else -> selectedDefaultCurveId
                            },
                            defaultDoseMg = defaultDoseVal ?: if (isEditMode) null else prev.defaultDoseMg,
                            lastGrind = if (preserveExistingBlank && lastGrindVal.isEmpty()) prev.lastGrind else lastGrindVal,
                            country = if (preserveExistingBlank && countryVal.isEmpty()) prev.country else countryVal,
                            region = if (preserveExistingBlank && regionVal.isEmpty()) prev.region else regionVal,
                            farm = if (preserveExistingBlank && farmVal.isEmpty()) prev.farm else farmVal,
                            altitude = if (preserveExistingBlank && altitudeVal.isEmpty()) prev.altitude else altitudeVal,
                            process = if (preserveExistingBlank && processVal.isEmpty()) prev.process else processVal,
                            variety = if (preserveExistingBlank && varietyVal.isEmpty()) prev.variety else varietyVal,
                            restDays = restDaysVal ?: if (isEditMode) null else prev.restDays,
                            peakDays = peakDaysVal ?: if (isEditMode) null else prev.peakDays,
                            rating = selectedRating ?: if (isEditMode) null else prev.rating,
                            brewNotes = if (preserveExistingBlank && brewNotesVal.isEmpty()) prev.brewNotes else brewNotesVal,
                        )
                    }
                    metaStore.editBatchProfile(targetBatchId) { prev ->
                        val normalizedStatus = selectedStorageStatus.takeIf { it.isNotEmpty() }
                        val nextStatus = normalizedStatus ?: if (isEditMode) "" else prev.storageStatus
                        val nextArchived = when {
                            normalizedStatus != null -> normalizedStatus == BeanMetadataStore.STATUS_DONE ||
                                normalizedStatus == BeanMetadataStore.STATUS_FROZEN
                            isEditMode -> false
                            else -> prev.archived
                        }
                        prev.copy(
                            lotCode = lotCodeVal,
                            priceCents = priceCentsVal,
                            currency = if (priceCentsVal != null) draftCurrency.ifBlank { BeanMetadataStore.DEFAULT_CURRENCY } else "",
                            storageStatus = nextStatus,
                            archived = nextArchived,
                            remark = remarkVal,
                        )
                    }
                    if (isEditMode) {
                        metaStore.setRoastedOnOverride(targetBatchId, parsedDates[1])
                        metaStore.setOpenedOn(targetBatchId, parsedDates[2])
                    }
                }.isSuccess
            }

            if (isEditMode && editingBatch != null) {
                val editedName = runCatching { BeanMetadataStore.normalizeDisplayName(name.text.toString()) }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                if (editedName == null) {
                    sections.jumpTo(0); error.setText(R.string.beans_name_required); return@setOnClickListener
                }
                if (app.beanMetadataResult.isFailure) {
                    error.setText(R.string.bean_v3_profile_save_failed); return@setOnClickListener
                }
                save.isEnabled = false
                if (aiDraftToken != null) {
                    val draft = AiActionEditorDrafts.getBean(aiDraftToken)
                    if (draft == null || !draft.available()) {
                        error.setText(R.string.ai_action_draft_expired)
                        showExpiredDraftDialog(finishOnDismiss = false)
                        return@setOnClickListener
                    }
                    var committed = false
                    val res = runCatching {
                        committed = draft.commit {
                            check(persistV3Metadata(editingBatch.batch.bean.id, editingBatch.batch.id, editedName)) {
                                "Bean profile save failed"
                            }
                        }
                    }
                    if (res.isSuccess && !committed) {
                        error.setText(R.string.ai_action_draft_expired)
                        showExpiredDraftDialog(finishOnDismiss = false)
                        return@setOnClickListener
                    }
                    if (res.isFailure) {
                        error.setText(R.string.bean_v3_profile_save_failed)
                        save.isEnabled = true
                        return@setOnClickListener
                    }
                    saved = true
                    AiActionEditorDrafts.removeBean(aiDraftToken)
                    finish()
                    return@setOnClickListener
                }
                if (!persistV3Metadata(editingBatch.batch.bean.id, editingBatch.batch.id, editedName)) {
                    error.setText(R.string.bean_v3_profile_save_failed)
                    save.isEnabled = true
                    return@setOnClickListener
                }
                saved = true
                finish()
                return@setOnClickListener
            }

            // Create mode
            val mg = runCatching { BeanQuantity.parseGrams(quantity.text.toString()) }.getOrElse {
                sections.jumpTo(1); error.setText(R.string.beans_bad_quantity); return@setOnClickListener
            }
            if (mg <= 0) { sections.jumpTo(1); error.setText(R.string.beans_positive_quantity); return@setOnClickListener }
            val bean = beans.find { it.id == selectedBeanId } ?: Bean(newBeanId, name.text.toString().trim())
            if (bean.name.isBlank() || bean.name.length > 4096) {
                sections.jumpTo(0); error.setText(R.string.beans_name_required); return@setOnClickListener
            }

            val hasV3Input = normalizedFlavor.isNotEmpty() ||
                roasterVal.isNotEmpty() || selectedRoastLevel.isNotEmpty() || agtronVal != null ||
                selectedBrewStyle.isNotEmpty() || defaultDoseVal != null || lastGrindVal.isNotEmpty() ||
                selectedDefaultCurveId.isNotEmpty() || defaultCurveExplicitlySet ||
                countryVal.isNotEmpty() || regionVal.isNotEmpty() || farmVal.isNotEmpty() ||
                altitudeVal.isNotEmpty() || processVal.isNotEmpty() || varietyVal.isNotEmpty() ||
                lotCodeVal.isNotEmpty() || restDaysVal != null || peakDaysVal != null ||
                priceCentsVal != null || selectedStorageStatus.isNotEmpty() || selectedRating != null ||
                brewNotesVal.isNotEmpty() || remarkVal.isNotEmpty()
            val previousFlavor = app.beanFlavorFor(bean.id).orEmpty()
            val flavorChanged = normalizedFlavor != previousFlavor
            if ((hasV3Input || flavorChanged) && app.beanMetadataResult.isFailure) {
                sections.jumpTo(0); error.setText(R.string.beans_flavor_save_failed); return@setOnClickListener
            }
            save.isEnabled = false
            val batchResult = if (aiDraftToken != null) {
                val draft = AiActionEditorDrafts.getBean(aiDraftToken)
                if (draft == null || !draft.available()) {
                    error.setText(R.string.ai_action_draft_expired)
                    save.isEnabled = false
                    showExpiredDraftDialog(finishOnDismiss = false)
                    return@setOnClickListener
                }
                var committed = false
                val res = runCatching {
                    committed = draft.commit {
                        inventory.addBatch(eventId, BeanBatch(batchId, bean, mg, parsedDates[0], parsedDates[1], parsedDates[2]))
                    }
                }
                if (res.isSuccess && !committed) {
                    error.setText(R.string.ai_action_draft_expired)
                    save.isEnabled = false
                    showExpiredDraftDialog(finishOnDismiss = false)
                    return@setOnClickListener
                }
                res
            } else {
                runCatching { inventory.addBatch(eventId, BeanBatch(batchId, bean, mg, parsedDates[0], parsedDates[1], parsedDates[2])) }
            }
            if (batchResult.isFailure) {
                error.setText(R.string.beans_save_failed)
                save.isEnabled = true
                return@setOnClickListener
            }
            if (hasV3Input || flavorChanged) {
                val metaOk = persistV3Metadata(bean.id, batchId, updateDisplayName = null)
                if (!metaOk) {
                    error.setText(R.string.beans_flavor_save_failed)
                    save.isEnabled = true
                    return@setOnClickListener
                }
            }
            saved = true
            app.analytics.trackBeanAction(
                action = "create",
                source = if (aiDraftToken != null) "ai_bag_scan" else "manual",
            )
            AiActionEditorDrafts.removeBean(aiDraftToken)
            finish()
        }
    }

    private fun showExpiredDraftDialog(finishOnDismiss: Boolean) {
        expiredDialog?.dismiss()
        val dialog = android.app.AlertDialog.Builder(this)
            .setMessage(R.string.ai_action_draft_expired)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnDismissListener {
            if (expiredDialog === dialog) expiredDialog = null
            if (finishOnDismiss && !isFinishing && !isChangingConfigurations) finish()
        }
        expiredDialog = AppDialog.show(dialog)
    }

    override fun onDestroy() {
        if (isFinishing) AiActionEditorDrafts.removeBean(aiDraftToken)
        expiredDialog?.dismiss()
        expiredDialog = null
        discardDialog?.dismiss()
        discardDialog = null
        dateDialog?.dismiss()
        dateDialog = null
        curveDialog?.dismiss()
        curveDialog = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("initialFormFingerprint", initialFormFingerprint)
        outState.putString("editBatchId", editBatchId)
        outState.putBoolean("aiPrefilled", aiPrefilled)
        val currentFlavor = fields["flavor"]?.text?.toString()
        if (currentFlavor != null) {
            val activeId = activeFlavorBeanId
            if (activeId != null) existingFlavorDrafts[activeId] = currentFlavor
            else if (!existingMode) newFlavorDraft = currentFlavor
        }
        outState.putString("eventId", eventId)
        outState.putString("batchId", batchId)
        outState.putString("newBeanId", newBeanId)
        outState.putString("selectedBeanId", selectedBeanId)
        outState.putString("rememberedBeanId", rememberedBeanId)
        outState.putBoolean("existingMode", existingMode)
        outState.putString("newNameDraft", if (existingMode) newNameDraft else fields["name"]?.text?.toString().orEmpty())
        outState.putString("newFlavorDraft", newFlavorDraft)
        outState.putBundle("existingFlavorDrafts", Bundle().apply {
            existingFlavorDrafts.forEach { (k, v) -> putString(k, v) }
        })
        outState.putString("selectedRoastLevel", selectedRoastLevel)
        outState.putString("selectedBrewStyle", selectedBrewStyle)
        outState.putString("selectedDefaultCurveId", selectedDefaultCurveId)
        outState.putBoolean("defaultCurveExplicitlySet", defaultCurveExplicitlySet)
        outState.putString("selectedStorageStatus", selectedStorageStatus)
        outState.putString("draftCurrency", draftCurrency)
        outState.putInt("selectedRating", selectedRating ?: 0)
        outState.putBooleanArray("accordionExpanded", accordionExpanded)
        outState.putBoolean("saved", saved)
        outState.putInt("section", section)
        fields.forEach { (key, field) -> outState.putString(key, field.text.toString()) }
        form?.save(outState, fields)
    }
}
