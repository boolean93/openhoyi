package io.openhoyi.mobile

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView

class CurveImportPreviewActivity : ThemedActivity() {
    companion object {
        const val DOCUMENT = "curveDocument"
        const val IMPORT_NOTICE = "importNotice"
        internal const val IMPORT_SOURCE = "io.openhoyi.mobile.import_source"
        internal const val IMPORT_STATUS = "io.openhoyi.mobile.import_status"
        internal const val STATUS_SAVED = "SAVED"
        internal const val STATUS_ALREADY_EXISTS = "ALREADY_EXISTS"
    }
    private fun analyticsImportSource(): String =
        intent.getStringExtra(IMPORT_SOURCE)?.takeIf { it.isNotBlank() } ?: "paste_link"
    private var selectedImportGroupIds: Set<String> = emptySet()

    private fun finishImported(id: String, useAfterSave: Boolean, alreadyExists: Boolean = false) {
        finishedSave = true
        if (selectedImportGroupIds.isNotEmpty()) {
            val store = (application as MobileApplication).curveGroupsResult.getOrNull()
            if (store != null) {
                selectedImportGroupIds.forEach { gid ->
                    runCatching { store.addCurvesToGroup(gid, listOf(id)) }
                }
            }
        }
        if (!alreadyExists) {
            val recipeKind = when {
                sequenceDocument != null -> "pour_over"
                document?.isAdvancedMode == true -> "custom_advanced"
                else -> "espresso"
            }
            (application as MobileApplication).analytics.trackRecipeImported(
                source = analyticsImportSource(),
                recipeKind = recipeKind,
                success = true,
            )
        }
        setResult(
            RESULT_OK,
            android.content.Intent()
                .putExtra(CurveEditorActivity.SAVED_CURVE_ID, id)
                .putExtra(CurveSequenceEditorActivity.USE_AFTER_SAVE, useAfterSave)
                .putExtra(IMPORT_STATUS, if (alreadyExists) STATUS_ALREADY_EXISTS else STATUS_SAVED),
        )
        finish()
    }
    private var document: CustomCurveDocument? = null
    private var sequenceDocument: CurveSequenceDocument? = null
    private var importNotice: String? = null
    private var finishedSave = false
    val productLayoutEvidence = org.json.JSONObject()

    /** Permanent metric children. The measured viewport alone may select label/value inline. */
    private inner class MetricCard(private val style: TaskProductVisualStyle, title: String, value: String, unit: String?, index: Int) : LinearLayout(this@CurveImportPreviewActivity) {
        private val label = style.text(title, TaskProductVisualStyle.auxiliary, "product/import-preview/metric-$index/label", true)
        private val quantity = style.quantity(value, unit, TaskProductVisualStyle.shareMetric, "product/import-preview/metric-$index")
        var inline = false
            set(value) { if (field != value) { field = value; forceLayout() } }
        init {
            isBaselineAligned = false; setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
            background = style.shape(style.page, true, if (style.studio) 14 else 12)
            keepOwnBackdropTreatment()
            addView(label, LayoutParams(-1, -2)); addView(quantity, LayoutParams(-1, -2))
        }
        fun inlineFits(): Boolean {
            val free = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
            label.measure(free, free); quantity.measure(free, free)
            return label.measuredWidth + style.dp(8) + quantity.measuredWidth <= measuredWidth - paddingLeft - paddingRight
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            orientation = if (inline) HORIZONTAL else VERTICAL; gravity = android.view.Gravity.CENTER_VERTICAL
            (label.layoutParams as LayoutParams).apply { width = if (inline) -2 else -1; weight = 0f }
            (quantity.layoutParams as LayoutParams).apply {
                width = if (inline) 0 else -1; weight = if (inline) 1f else 0f
                marginStart = if (inline) style.dp(8) else 0; marginEnd = 0
                topMargin = if (inline) 0 else style.dp(8); resolveLayoutDirection(this@MetricCard.layoutDirection)
            }
            quantity.gravity = android.view.Gravity.BOTTOM or if (inline) android.view.Gravity.END else android.view.Gravity.START
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finishedSave = savedInstanceState?.getBoolean("finishedSave") ?: false
        if (finishedSave) { finish(); return }
        val raw = intent.getStringExtra(DOCUMENT).orEmpty()
        importNotice = intent.getStringExtra(IMPORT_NOTICE)?.trim()?.takeIf { it.isNotEmpty() }
        document = runCatching { CustomCurveDocument.decode(raw) }.getOrNull()
        sequenceDocument = if (document == null) runCatching { CurveSequenceDocument.decode(raw) }.getOrNull() else null
        if (sequenceDocument != null) renderSequence() else render()
    }

    private fun renderSequence(conflicting: CurveSequenceDocument? = null) {
        val style = TaskProductVisualStyle(this)
        val body = style.page(this, getString(R.string.profiles_import_preview), getString(R.string.profiles_compatibility))
        (body.tag as BeanPageRegions).header.apply {
            protectPhotoSection(style)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)
        }
        val seq = sequenceDocument ?: return
        val store = (application as MobileApplication).curveSequencesResult.getOrNull() ?: run {
            HoyiUi.label(this, HoyiUi.card(this, body), getString(R.string.profiles_unavailable), 17, true)
            return
        }
        val existing = conflicting ?: store.find(seq.id)?.takeIf { it != seq }
        val workspace = TaskWorkspaceLayout(this, supportingWidthFraction = .35f, supportingMaxWidthDp = 400, boundedSecondaryViewport = true, unifiedPortrait = true)
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        listOf(workspace.primaryBody, workspace.secondaryBody).forEach { pane ->
            pane.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
            pane.background = style.shape(style.surface, true, 16)
            pane.keepOwnBackdropTreatment()
        }
        val preview = style.column("product/import-preview/sequence-content")
        style.add(preview, style.text(seq.name, TaskProductVisualStyle.title))
        style.add(preview, style.text(CurveSequencePresentation.waveformHeadline(this, seq), TaskProductVisualStyle.auxiliary, secondary = true), 4)
        importNotice?.let { notice ->
            style.add(preview, style.text(notice, TaskProductVisualStyle.auxiliary, "product/import-preview/source-notice").apply {
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                background = style.shape(style.selected, radius = 12)
                keepOwnBackdropTreatment()
            }, 8)
        }
        preview.addView(SequenceWaveformView(this, style).apply { sequence = seq }, LinearLayout.LayoutParams(-1, style.dp(172)).apply { topMargin = style.dp(10) })
        style.add(preview, style.text(CurveSequencePresentation.howItRunsLines(this, seq).joinToString("\n• ", prefix = "• "), TaskProductVisualStyle.body), 12)
        workspace.primaryBody.addView(ScrollView(this).apply { addView(preview) }, LinearLayout.LayoutParams(-1, -1))

        val decisions = workspace.secondaryBody
        style.add(decisions, style.text(CurveSequencePresentation.decompressionNotice(this, seq), TaskProductVisualStyle.auxiliary, secondary = !seq.hasHighPressureChannelingRisk))
        val dock = TaskActionDock(this, edgeInsetDp = 0, fullWidthContent = true).apply {
            setPadding(0, 0, 0, 0)
            keepOwnBackdropTreatment()
        }
        decisions.addView(dock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        if (existing != null) {
            val copy = HoyiUi.button(this, dock, getString(R.string.profiles_save_copy), primary = true) {}.apply {
                style.button(this, primary = true); layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            copy.setOnClickListener {
                if (finishedSave) return@setOnClickListener
                copy.isEnabled = false
                runCatching { store.saveCopy(seq) }
                    .onSuccess { saved -> finishImported(saved.id, useAfterSave = false) }
                    .onFailure {
                        (application as MobileApplication).analytics.trackRecipeImported(analyticsImportSource(), "pour_over", success = false)
                        copy.isEnabled = true
                    }
            }
        } else {
            val saveAndUse = HoyiUi.button(this, dock, getString(R.string.curve_import_save_and_use), primary = true) {}.apply {
                style.button(this, primary = true); layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            val save = HoyiUi.button(this, dock, getString(R.string.profiles_import_save), primary = false) {}.apply {
                style.button(this, outline = true); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
            }
            val groupStore = (application as MobileApplication).curveGroupsResult.getOrNull()
            if (groupStore != null) {
                lateinit var groupBtn: android.widget.Button
                fun updateGroupButton() {
                    val names = groupStore.groups().filter { it.id in selectedImportGroupIds }.map { it.name }
                    groupBtn.text = if (names.isEmpty()) {
                        "${getString(R.string.curve_group_import_select)}：${getString(R.string.curve_group_import_none)}"
                    } else {
                        getString(R.string.curve_group_import_selected_summary, names.joinToString("、"))
                    }
                }
                groupBtn = HoyiUi.button(this, dock, getString(R.string.curve_group_import_select)) {
                    val existingIds = (application as MobileApplication).curves.items.mapTo(hashSetOf()) { it.id }
                    CurveGroupDialogs.showAddToGroupsSheet(
                        activity = this,
                        subtitle = getString(R.string.curve_group_sheet_subtitle, seq.name),
                        groupStore = groupStore,
                        existingCurveIds = existingIds,
                        singleCurveId = null,
                        initialSelectedIds = selectedImportGroupIds,
                        instantCommit = false,
                        confirmLabel = getString(android.R.string.ok),
                    ) { chosen ->
                        selectedImportGroupIds = chosen
                        updateGroupButton()
                    }
                }.apply {
                    style.button(this, outline = true)
                    tag = "product/import-preview/groups"
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
                }
                updateGroupButton()
            }
            fun runImport(useAfterSave: Boolean) {
                if (finishedSave) return
                save.isEnabled = false; saveAndUse.isEnabled = false
                val result = runCatching { store.importDocument(seq) }
                result.onSuccess {
                    if (it.status == CurveSequenceStore.ImportStatus.CONFLICT) renderSequence(it.document)
                    else finishImported(
                        it.document.id,
                        useAfterSave = useAfterSave,
                        alreadyExists = it.status == CurveSequenceStore.ImportStatus.ALREADY_EXISTS,
                    )
                }.onFailure {
                    (application as MobileApplication).analytics.trackRecipeImported(analyticsImportSource(), "pour_over", success = false)
                    save.isEnabled = true; saveAndUse.isEnabled = true
                }
            }
            saveAndUse.setOnClickListener { runImport(useAfterSave = true) }
            save.setOnClickListener { runImport(useAfterSave = false) }
        }
    }
    private fun render(conflicting: CustomCurveDocument? = null) {
        val style = TaskProductVisualStyle(this)
        val body = style.page(this, getString(R.string.profiles_import_preview), getString(R.string.profiles_compatibility))
        (body.tag as BeanPageRegions).header.apply {
            tag = "product/import-preview/header"
            protectPhotoSection(style)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)
        }
        val doc = document
        if (doc == null) {
            style.add(body, style.text(getString(R.string.profiles_import_invalid), TaskProductVisualStyle.body).apply {
                setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
                background = style.shape(style.surface, true, 16)
                keepOwnBackdropTreatment()
            })
            return
        }
        val controlPreview = CurveStageParameters.preview(doc)
        val store = profileStore(body) ?: return
        val existing = conflicting ?: store.find(doc.id)?.takeIf { it != doc }
        val workspace = TaskWorkspaceLayout(this, supportingWidthFraction = .35f, supportingMaxWidthDp = 400,
            boundedSecondaryViewport = true)
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        listOf(workspace.primaryBody, workspace.secondaryBody).forEach { pane ->
            pane.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
            pane.background = style.shape(style.surface, true, 16)
            pane.keepOwnBackdropTreatment()
        }
        val preview = style.column("product/import-preview/content")
        val previewScroll = ScrollView(this).apply {
            tag = "import-preview-scroll"; isFillViewport = false
            addView(preview, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        workspace.primaryBody.addView(previewScroll, LinearLayout.LayoutParams(-1, -1))
        val decisions = workspace.secondaryBody.apply { tag = "import-preview-actions" }
        val information = style.column("product/import-preview/information")
        decisions.addView(ScrollView(this).apply { tag = "product/import-preview/information-scroll"; addView(information) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        val name = style.text(doc.name, TaskProductVisualStyle.title, "full-text-details").apply {
            maxLines = Int.MAX_VALUE; ellipsize = null
        }
        val mode = style.text(profileModeLabel(doc), TaskProductVisualStyle.auxiliary, "product/import-preview/mode").apply {
            if (style.studio) {
                setTextColor(style.ink)
                setPadding(style.dp(10), style.dp(2), style.dp(10), style.dp(2))
                background = style.shape(style.page, outline = true, radius = 999)
            } else {
                setTextColor(style.accent); setPadding(style.dp(8), 0, style.dp(8), 0)
                background = style.shape(style.selected)
            }
            contentDescription = doc.controlMode.name
        }
        val identity = object : LinearLayout(this) {
            init { isBaselineAligned = false; gravity = android.view.Gravity.CENTER_VERTICAL; addView(name); addView(mode, LayoutParams(-2, -2).apply { marginStart = style.dp(16) }) }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val natural = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
                name.measure(natural, natural); mode.measure(natural, natural)
                val fits = name.measuredWidth + mode.measuredWidth + style.dp(16) <= android.view.View.MeasureSpec.getSize(widthMeasureSpec)
                (name.layoutParams as LayoutParams).apply { width = if (fits) -2 else 0; weight = if (fits) 0f else 1f }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        style.add(preview, identity)
        val metrics = style.row("product/import-preview/metrics")
        val metricCards = listOf(
            MetricCard(style, getString(R.string.curve_preview_temperature), doc.temperatureC.toString(), "°C", 0),
            MetricCard(style, getString(R.string.curve_preview_weight), if (doc.targetHundredthsGram == 0) getString(R.string.curve_details_no_weight)
                else CurveDraftNumber.format(doc.targetHundredthsGram, 2), if (doc.targetHundredthsGram == 0) null else "g", 1)
        )
        metricCards.forEachIndexed { index, card -> metrics.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply { if (index > 0) marginStart = style.dp(16) }) }
        style.add(preview, metrics, 8)
        var stageChart: android.view.View? = null
        var pressureCaption: android.widget.TextView? = null
        val trueStageCount = doc.advancedProfile?.stages?.size ?: doc.stages.size
        if (doc.advancedProfile != null) {
            style.add(preview, style.text(getString(R.string.curve_visual_preview_parameters, trueStageCount), TaskProductVisualStyle.section,
                "product/import-preview/stage-heading"), 8)
            stageChart = AdvancedCurveCanvasView(this, style).apply {
                profile = doc.advancedProfile
                readOnlyPreview = true
                tag = "product/import-preview/chart"
            }
            preview.addView(stageChart, LinearLayout.LayoutParams(-1, style.dp(168)))
            pressureCaption = style.text(profileStageCaption(doc), TaskProductVisualStyle.auxiliary,
                "product/import-preview/stage-caption", true)
        } else if (controlPreview.renderable) {
            style.add(preview, style.text(getString(R.string.curve_visual_preview_parameters, trueStageCount), TaskProductVisualStyle.section,
                "product/import-preview/stage-heading"), 8)
            stageChart = CurveStageView(this).apply {
                this.preview = controlPreview
                targets = if (controlPreview.hasFlow) emptyList() else doc.stages.map { it.target }
                productVisualStyle = style; tag = "product/import-preview/chart"
            }
            preview.addView(stageChart, LinearLayout.LayoutParams(-1, style.dp(160)))
            // Keep the complete stage-vs-time explanation visible/reachable without duplicating a left title block.
            pressureCaption = style.text(profileStageCaption(doc), TaskProductVisualStyle.auxiliary,
                "product/import-preview/stage-caption", true)
        } else {
            style.add(preview, style.text(getString(R.string.profiles_stage_summary, trueStageCount), TaskProductVisualStyle.auxiliary,
                "product/import-preview/stage-count"), 8)
            style.add(preview, style.text(getString(R.string.flow_curve_missing_modes), TaskProductVisualStyle.body, secondary = true), 8)
        }
        val table = if (stageChart != null) stageTable(doc).also { style.add(preview, it, 8) } else null
        if (table != null) workspace.onPrimarySpaceAvailable = { width, height ->
            val contentWidth = (width - workspace.primaryBody.paddingLeft - workspace.primaryBody.paddingRight).coerceAtLeast(0)
            val available = (height - workspace.primaryBody.paddingTop - workspace.primaryBody.paddingBottom).coerceAtLeast(0)
            val exactWidth = android.view.View.MeasureSpec.makeMeasureSpec(contentWidth, android.view.View.MeasureSpec.EXACTLY)
            val unspecified = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
            fun metricsMode(inline: Boolean) { metricCards.forEach { it.inline = inline; it.forceLayout() }; metrics.forceLayout() }
            fun fixedHeight(): Int {
                var fixed = 0
                for (index in 0 until preview.childCount) {
                    val child = preview.getChildAt(index)
                    if (child !== stageChart && child !== table) {
                        child.measure(exactWidth, unspecified)
                        val params = child.layoutParams as LinearLayout.LayoutParams
                        fixed += child.measuredHeight + params.topMargin + params.bottomMargin
                    }
                }
                return fixed
            }
            metricsMode(false)
            val fixedVertical = fixedHeight()
            table.measure(exactWidth, unspecified)
            val tableParams = table.layoutParams as LinearLayout.LayoutParams
            val tableNatural = table.measuredHeight + tableParams.topMargin + tableParams.bottomMargin
            val inlineFits = metricCards.map { it.inlineFits() }.all { it }
            val useInline = fixedVertical + tableNatural + style.dp(160) > available && inlineFits
            metricsMode(useInline)
            val fixed = fixedHeight()
            val allocation = CurveImportPreviewLayoutPolicy.allocate(available, fixed, tableNatural, style.dp(160))
            val chartParams = requireNotNull(stageChart).layoutParams as LinearLayout.LayoutParams
            chartParams.height = allocation.chartHeight; chartParams.weight = 0f
            productLayoutEvidence.put("availableContentPx", available).put("contentWidthPx", contentWidth)
                .put("verticalFixedNaturalPx", fixedVertical).put("selectedFixedNaturalPx", fixed)
                .put("metricsInlineFits", inlineFits).put("metricsInlineSelected", useInline)
                .put("tableNaturalPx", tableNatural).put("chartHeightPx", allocation.chartHeight)
                .put("contentNaturalPx", allocation.contentHeight)
            allocation.contentHeight + workspace.primaryBody.paddingTop + workspace.primaryBody.paddingBottom
        }
        val dock = TaskActionDock(this, edgeInsetDp = 0, fullWidthContent = true).apply {
            tag = "product/import-preview/dock"
            setPadding(0, 0, 0, 0)
            keepOwnBackdropTreatment()
        }
        decisions.addView(dock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        val error = TaskProductFormStyle(this).error(beanError(body)).apply {
            protectPhotoSection(style)
            visibility = android.view.View.GONE
        }
        fun showSaveError() {
            error.setText(R.string.profiles_save_failed)
            error.visibility = android.view.View.VISIBLE
        }
        if (existing != null) {
            HoyiUi.label(this, information, getString(R.string.profiles_conflict), TaskVisualTokens.SECTION_SP, true).apply {
                style.apply(this, TaskProductVisualStyle.section)
                tag = "import-conflict-notice"
                val inset = HoyiUi.dp(this@CurveImportPreviewActivity, TaskVisualTokens.CARD_PADDING_DP)
                setPadding(inset, inset, inset, inset)
                background = HoyiUi.shape(this@CurveImportPreviewActivity, R.color.mobile_warning_surface,
                    12, R.color.mobile_warning_border)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = 0
                }
            }
            HoyiUi.button(this, dock, getString(R.string.profiles_existing)) { profilePreviewDialog(existing) }.apply {
                style.button(this); layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            val copy = HoyiUi.button(this, dock, getString(R.string.profiles_save_copy), primary = true) {}.apply {
                style.button(this, primary = true); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
            }
            copy.setOnClickListener {
                if (finishedSave) return@setOnClickListener
                copy.isEnabled = false
                runCatching { store.saveCopy(doc) }
                    .onSuccess { saved -> finishImported(saved.id, useAfterSave = false) }
                    .onFailure {
                        val kind = if (doc.isAdvancedMode) "custom_advanced" else "espresso"
                        (application as MobileApplication).analytics.trackRecipeImported(analyticsImportSource(), kind, success = false)
                        showSaveError(); copy.isEnabled = true
                    }
            }
            HoyiUi.button(this, dock, getString(R.string.profiles_keep_existing)) { finish() }.apply {
                style.button(this); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
            }
        } else {
            val saveAndUse = HoyiUi.button(this, dock, getString(R.string.curve_import_save_and_use), primary = true) {}.apply {
                style.button(this, primary = true); layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            val save = HoyiUi.button(this, dock, getString(R.string.profiles_import_save), primary = false) {}.apply {
                style.button(this, outline = true); layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
            }
            val groupStore = (application as MobileApplication).curveGroupsResult.getOrNull()
            if (groupStore != null) {
                lateinit var groupBtn: android.widget.Button
                fun updateGroupButton() {
                    val names = groupStore.groups().filter { it.id in selectedImportGroupIds }.map { it.name }
                    groupBtn.text = if (names.isEmpty()) {
                        "${getString(R.string.curve_group_import_select)}：${getString(R.string.curve_group_import_none)}"
                    } else {
                        getString(R.string.curve_group_import_selected_summary, names.joinToString("、"))
                    }
                }
                groupBtn = HoyiUi.button(this, dock, getString(R.string.curve_group_import_select)) {
                    val existingIds = (application as MobileApplication).curves.items.mapTo(hashSetOf()) { it.id }
                    CurveGroupDialogs.showAddToGroupsSheet(
                        activity = this,
                        subtitle = getString(R.string.curve_group_sheet_subtitle, doc.name),
                        groupStore = groupStore,
                        existingCurveIds = existingIds,
                        singleCurveId = null,
                        initialSelectedIds = selectedImportGroupIds,
                        instantCommit = false,
                        confirmLabel = getString(android.R.string.ok),
                    ) { chosen ->
                        selectedImportGroupIds = chosen
                        updateGroupButton()
                    }
                }.apply {
                    style.button(this, outline = true)
                    tag = "product/import-preview/groups"
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
                }
                updateGroupButton()
            }
            fun runImport(useAfterSave: Boolean) {
                if (finishedSave) return
                save.isEnabled = false; saveAndUse.isEnabled = false
                val result = runCatching { store.importDocument(doc) }
                result.onSuccess {
                    if (it.status == CustomCurveStore.ImportStatus.CONFLICT) render(it.document)
                    else finishImported(
                        it.document.id,
                        useAfterSave = useAfterSave,
                        alreadyExists = it.status == CustomCurveStore.ImportStatus.ALREADY_EXISTS,
                    )
                }.onFailure {
                    val kind = if (doc.isAdvancedMode) "custom_advanced" else "espresso"
                    (application as MobileApplication).analytics.trackRecipeImported(analyticsImportSource(), kind, success = false)
                    showSaveError(); save.isEnabled = true; saveAndUse.isEnabled = true
                }
            }
            saveAndUse.setOnClickListener { runImport(useAfterSave = true) }
            save.setOnClickListener { runImport(useAfterSave = false) }
        }
        pressureCaption?.let { style.add(information, it, 16) }
        profileConfigurationSummary(doc)?.let {
            style.add(information, style.text(it, TaskProductVisualStyle.auxiliary, "product/import-preview/configuration", true), 16)
        }
        style.add(information, style.text(getString(R.string.profiles_compatibility), TaskProductVisualStyle.auxiliary, "product/import-preview/compatibility", true), 16)
        importNotice?.let { notice ->
            style.add(information, style.text(notice, TaskProductVisualStyle.auxiliary, "product/import-preview/source-notice").apply {
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                background = style.shape(style.selected, radius = 12)
                keepOwnBackdropTreatment()
            }, 12)
        }
        style.add(information, style.text(profileExecutionSummary(doc), TaskProductVisualStyle.auxiliary, "product/import-preview/ability"), 16)
        HoyiUi.button(this, information, getString(R.string.ui_full_details)) {
            beanDetails(doc.name, profileSummary(doc) + "\n\n" + doc.encode())
        }.apply {
            style.button(this); tag = "product/import-preview/full-details"
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
        }
        style.add(information, style.text(getString(R.string.curve_visual_library_scope), TaskProductVisualStyle.auxiliary,
            "product/import-preview/scope", true), 16)
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) {
            // Same document, actions and validation; only a single natural document viewport.
            workspace.onPrimarySpaceAvailable = null
            val index = body.indexOfChild(workspace)
            body.removeView(workspace)
            previewScroll.removeView(preview)
            (information.parent as android.view.ViewGroup).removeView(information)
            (dock.parent as android.view.ViewGroup).removeView(dock)
            preview.apply {
                setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
                background = style.shape(style.surface, true, 16)
                keepOwnBackdropTreatment()
            }
            information.apply {
                setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
                background = style.shape(style.surface, true, 16)
                keepOwnBackdropTreatment()
                if (childCount > 0) (getChildAt(0).layoutParams as? LinearLayout.LayoutParams)?.topMargin = 0
            }
            val continuous = style.column("product/import-preview/continuous-content").apply {
                setPadding(0, style.dp(4), 0, style.dp(8))
                addView(preview, LinearLayout.LayoutParams(-1, -2))
                addView(information, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
            }
            body.addView(ScrollView(this).apply {
                tag = "product/import-preview/continuous-scroll"; addView(continuous)
            }, index, LinearLayout.LayoutParams(-1, 0, 1f))
            body.addView(dock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            productLayoutEvidence.put("portraitContinuousScroll",true)
        }
    }
    private fun stageTable(doc: CustomCurveDocument) = LinearLayout(this).apply {
        val style = TaskProductVisualStyle(this@CurveImportPreviewActivity)
        orientation = LinearLayout.VERTICAL; tag = "import-stage-table"
        keepOwnBackdropTreatment()
        fun row(values: List<String>, heading: Boolean, stageIndex: Int? = null) {
            val line = style.row(if (heading) "product/import-preview/table/header" else "product/import-preview/table/row${requireNotNull(stageIndex) + 1}")
            addView(line, LinearLayout.LayoutParams(-1, -2))
            values.forEachIndexed { column, value ->
                val portraitHeader = heading && resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
                val label = style.text(if (portraitHeader) value.replace(" · ", "\n") else value, TaskProductVisualStyle.auxiliary.copy(weight = if (heading) 500 else 400))
                val cell: android.view.View = if (column == 0 && stageIndex != null) style.row().apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(android.view.View(this@CurveImportPreviewActivity).apply {
                        tag = "product/import-preview/table/row${stageIndex + 1}/dot"
                        background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(style.stageColors[stageIndex % style.stageColors.size]) }
                    }, LinearLayout.LayoutParams(style.dp(12), style.dp(12)))
                    addView(label, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) })
                } else label
                cell.setPaddingRelative(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
                cell.minimumHeight = style.sp(22).toInt() + style.dp(8)
                cell.background = style.shape(if (heading) style.disabled else style.surface, true, 0)
                line.addView(cell, LinearLayout.LayoutParams(0, if (portraitHeader) -1 else -2, 1f))
            }
        }
        val adv = doc.advancedProfile
        if (adv != null) {
            row(listOf(getString(R.string.import_table_stage), getString(R.string.flow_curve_control_target), getString(R.string.advanced_exit_column)), true)
            adv.stages.forEachIndexed { index, stage ->
                val exitStr = when (stage.exitType) {
                    AdvancedCurveProfile.ExitConditionType.WEIGHT -> "${CurveDraftNumber.format(stage.exitValue, 2)} g"
                    AdvancedCurveProfile.ExitConditionType.TIME -> "${stage.exitValue} s"
                    AdvancedCurveProfile.ExitConditionType.WATER -> "${CurveDraftNumber.format(stage.exitValue, 1)} mL"
                }
                val targetStr = if (stage.action == AdvancedCurveProfile.StageAction.BLOOM) {
                    getString(R.string.advanced_action_bloom)
                } else profileTableTarget(doc, index)
                row(listOf(getString(R.string.profiles_stage, index + 1), targetStr, exitStr), false, index)
            }
        } else {
            row(listOf(getString(R.string.import_table_stage), profileTargetHeading(doc), getString(R.string.import_table_water)), true)
            doc.stages.forEachIndexed { index, stage ->
                row(listOf(getString(R.string.profiles_stage, index + 1), profileTableTarget(doc, index),
                    CurveDraftNumber.format(stage.waterTenthsMl, 1)), false, index)
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putBoolean("finishedSave", finishedSave) }
}
