package io.openhoyi.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicInteger

class CurveShareActivity : ThemedActivity() {
    companion object {
        const val CURVE_ID = "curveId"
        private const val EXPORT_JSON = 61
        private const val SAVE_CARD_SAF = 63
        private const val PREFS_NAME = "curve_share_workbench"
        private const val KEY_THEME = "theme"
        private const val KEY_INCLUDE_QR = "include_qr"
        private const val MAX_NOTE_CHARS = 120
    }

    private var document: CustomCurveDocument? = null
    private var sequenceDocument: CurveSequenceDocument? = null
    private var exportedUri: Uri? = null
    private var busyAction = false

    private var cardTheme: ShareCardTheme = ShareCardTheme.PORCELAIN
    private var includeQr: Boolean = true
    private var showNote: Boolean = false
    private var brewNote: String = ""

    private val renderGeneration = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingRenderRunnable: Runnable? = null

    private lateinit var style: TaskProductVisualStyle
    private lateinit var previewView: ShareCardPreviewView
    private lateinit var specLabel: TextView
    private lateinit var porcelainOption: LinearLayout
    private lateinit var obsidianOption: LinearLayout
    private lateinit var qrChip: LinearLayout
    private lateinit var noteChip: LinearLayout
    private lateinit var noteSection: LinearLayout
    private lateinit var noteInput: EditText
    private lateinit var shareCardButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        style = TaskProductVisualStyle(this)
        val body = style.page(this, getString(R.string.curve_share_workbench_title))
        (body.tag as BeanPageRegions).header.apply {
            protectPhotoSection(style)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)
        }

        val requestedId = intent.getStringExtra(CURVE_ID)
        val seq = runCatching {
            savedInstanceState?.getString("sequenceDocument")?.let(CurveSequenceDocument::decode)
                ?: sequenceProfileDocument(requestedId)
        }.getOrNull()
        val doc = if (seq == null) runCatching {
            savedInstanceState?.getString("document")?.let(CustomCurveDocument::decode)
                ?: profileDocument(requestedId)
        }.getOrNull() else null
        if (doc == null && seq == null) {
            HoyiUi.label(this, body, getString(R.string.profiles_missing), 17)
            return
        }
        document = doc
        sequenceDocument = seq
        exportedUri = savedInstanceState?.getString("exportedUri")?.let(Uri::parse)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        cardTheme = ShareCardTheme.fromKey(savedInstanceState?.getString("cardTheme") ?: prefs.getString(KEY_THEME, null))
        includeQr = savedInstanceState?.getBoolean("includeQr", prefs.getBoolean(KEY_INCLUDE_QR, true))
            ?: prefs.getBoolean(KEY_INCLUDE_QR, true)
        showNote = savedInstanceState?.getBoolean("showNote", false) ?: false
        brewNote = savedInstanceState?.getString("brewNote").orEmpty()

        val workspace = TaskWorkspaceLayout(
            this,
            supportingWidthFraction = .40f,
            supportingMaxWidthDp = 420,
            boundedSecondaryViewport = true,
            unifiedPortrait = true,
        ).apply {
            fillSecondaryViewport = true
            listOf(primaryBody, secondaryBody).forEach { pane ->
                pane.setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
                if (style.studio) {
                    pane.background = style.shape(style.surface, outline = true, radius = 16)
                    pane.keepOwnBackdropTreatment()
                } else {
                    pane.protectPhotoSection(style)
                }
            }
        }
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        buildPreviewPane(workspace)
        buildControlPane(workspace, doc, seq)
        syncControlStates()
        scheduleCardRender(immediate = true)
    }

    private fun buildPreviewPane(workspace: TaskWorkspaceLayout) {
        val headerRow = style.row("product/share/preview-header").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val hint = style.text(getString(R.string.share_workbench_preview_label), TaskProductVisualStyle.auxiliary, secondary = true)
        specLabel = style.text("", TaskProductVisualStyle.auxiliary, "product/share/spec", secondary = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        headerRow.addView(hint, LinearLayout.LayoutParams(0, -2, 1f))
        headerRow.addView(specLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        style.add(workspace.primaryBody, headerRow)

        previewView = ShareCardPreviewView(this).apply {
            tag = "product/share/card-preview"
            setPadding(style.dp(4), style.dp(10), style.dp(4), style.dp(6))
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.share_workbench_preview_label)
            setOnClickListener {
                currentBitmap()?.let { showFullCardPreviewDialog(it) }
            }
        }
        val previewLp = if (workspace.portraitScroll) {
            LinearLayout.LayoutParams(-1, style.dp(420)).apply { topMargin = style.dp(4) }
        } else {
            LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = style.dp(4) }
        }
        workspace.primaryBody.addView(previewView, previewLp)
    }

    private fun buildControlPane(
        workspace: TaskWorkspaceLayout,
        doc: CustomCurveDocument?,
        seq: CurveSequenceDocument?,
    ) {
        val controls = style.column("product/share/actions")
        val shareName = seq?.name ?: requireNotNull(doc).name
        val exportId = seq?.id ?: requireNotNull(doc).id
        val json = seq?.encode() ?: requireNotNull(doc).encode()
        val shareUrl = seq?.let(CurveShareCodec::encodeShareUrl) ?: CurveShareCodec.encodeShareUrl(requireNotNull(doc))

        // 1. Style selector
        style.add(controls, style.text(getString(R.string.share_workbench_section_style), TaskProductVisualStyle.auxiliary, secondary = true))
        val styleRow = style.row("product/share/style-row")
        porcelainOption = ShareWorkbenchControls.styleOption(
            this, style, getString(R.string.share_workbench_style_porcelain),
            Color.parseColor("#FCFBF8"), Color.parseColor("#DDE8E4"), "product/share/style-porcelain",
        ) { selectTheme(ShareCardTheme.PORCELAIN) }
        obsidianOption = ShareWorkbenchControls.styleOption(
            this, style, getString(R.string.share_workbench_style_obsidian),
            Color.parseColor("#13191D"), Color.parseColor("#2A5E9E"), "product/share/style-obsidian",
        ) { selectTheme(ShareCardTheme.OBSIDIAN) }
        styleRow.addView(porcelainOption, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
        styleRow.addView(obsidianOption, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
        style.add(controls, styleRow, top = 8)

        // 2. Content toggles
        style.add(controls, style.text(getString(R.string.share_workbench_section_content), TaskProductVisualStyle.auxiliary, secondary = true), top = 14)
        val chipFlow = ShareChipFlowLayout(this, style.dp(8), style.dp(8))
        qrChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.curve_share_chip_qr), tagName = "product/share/chip-qr",
        ) {
            includeQr = !includeQr
            persistPreferences()
            syncControlStates()
            scheduleCardRender(immediate = true)
        }
        noteChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.curve_share_chip_note), tagName = "product/share/chip-note",
        ) {
            showNote = !showNote
            syncControlStates()
            scheduleCardRender(immediate = true)
        }
        chipFlow.addView(qrChip)
        chipFlow.addView(noteChip)
        style.add(controls, chipFlow, top = 8)

        // Optional inline brew note editor
        noteSection = style.column("product/share/note-section")
        style.add(noteSection, style.text(getString(R.string.curve_share_note_label), TaskProductVisualStyle.auxiliary, secondary = true))
        noteInput = EditText(this).apply {
            tag = "product/share/note-input"
            style.apply(this, TaskProductVisualStyle.auxiliary)
            hint = getString(R.string.curve_share_note_hint)
            setHintTextColor(style.muted)
            background = style.shape(style.page, outline = true, radius = 10)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            minHeight = style.dp(48)
            filters = arrayOf(InputFilter.LengthFilter(MAX_NOTE_CHARS))
            setText(brewNote)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    brewNote = s?.toString().orEmpty()
                    scheduleCardRender(immediate = false)
                }
            })
        }
        style.add(noteSection, noteInput, top = 6)
        style.add(controls, noteSection, top = 10)

        style.divider(controls, top = 14, bottom = 14)

        // 3. Primary + 2 secondary actions
        shareCardButton = style.action(
            controls,
            getString(R.string.curve_share_action_card),
            "product/share/card",
            primary = true,
            top = 0,
        ) { shareRecipeCard(doc, seq, shareName) }.also {
            HomeVisualIcon.buttonIcon(it, "share")
        }

        val pairRow = ShareEqualPairRow(this, style.dp(8))
        val saveBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.share_workbench_save_gallery)
            tag = "product/share/save-card"
            HomeVisualIcon.buttonIcon(this, "image")
            setOnClickListener { saveCardToGallery(doc, seq, exportId) }
        }
        val copyBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.curve_share_action_copy_passphrase)
            tag = "product/share/link"
            HomeVisualIcon.buttonIcon(this, "link")
            setOnClickListener {
                val summaryLine = buildReadableSummaryLine(doc, seq)
                val message = CurveShareCodec.formatShareMessage(
                    headerLine = getString(R.string.curve_share_passphrase_header, shareName),
                    summaryLine = summaryLine,
                    brewNote = if (showNote) brewNote else null,
                    footerLine = getString(R.string.curve_share_passphrase_footer),
                    shareUrl = shareUrl,
                )
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
                    ClipData.newPlainText(shareName, message),
                )
                Toast.makeText(this@CurveShareActivity, R.string.curve_share_passphrase_copied, Toast.LENGTH_SHORT).show()
            }
        }
        pairRow.addView(saveBtn)
        pairRow.addView(copyBtn)
        style.add(controls, pairRow, top = 8)

        // 4. Collapsible More Formats / Pro Output
        val moreSection = ShareWorkbenchControls.collapsibleMoreSection(this, style, "product/share") { more ->
            style.action(more, getString(R.string.curve_share_action_json_direct), "product/share/file", outline = true, top = 4) {
                shareJsonDirectly(exportId, shareName, json)
            }.also { HomeVisualIcon.buttonIcon(it, "share") }

            style.action(more, getString(R.string.curve_share_action_json_save), "product/share/export", outline = true, top = 6) {
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json")
                        .putExtra(Intent.EXTRA_TITLE, "openhoyi-${ShareMediaHelper.safeSlug(exportId, "curve")}.json"),
                    EXPORT_JSON,
                )
            }.also { HomeVisualIcon.buttonIcon(it, "export") }

            style.action(more, getString(R.string.ui_full_details), "product/share/details", outline = false, top = 4) {
                val detailSummary = if (seq != null) CurveSequencePresentation.howItRunsLines(this, seq).joinToString("\n")
                else profileSummary(requireNotNull(doc))
                beanDetails(shareName, "$detailSummary\n\n$json")
            }

            val compatText = if (seq != null) CurveSequencePresentation.decompressionNotice(this, seq)
            else profileExecutionSummary(requireNotNull(doc))
            style.add(more, style.text(compatText, TaskProductVisualStyle.auxiliary, "product/share/compatibility", secondary = true), top = 6)
            style.add(more, style.text(getString(R.string.profiles_text_hint), TaskProductVisualStyle.auxiliary, "product/share/privacy", secondary = true), top = 4)
        }
        style.add(controls, moreSection, top = 12)

        if (workspace.portraitScroll) {
            workspace.secondaryBody.addView(controls, LinearLayout.LayoutParams(-1, -2))
        } else {
            workspace.secondaryBody.addView(
                ScrollView(this).apply {
                    tag = "product/share/support-scroll"
                    isFillViewport = true
                    addView(controls, ViewGroup.LayoutParams(-1, -2))
                },
                LinearLayout.LayoutParams(-1, 0, 1f),
            )
        }
    }

    private fun currentCardOptions(): CurveShareCardOptions = CurveShareCardOptions(
        theme = cardTheme,
        includeQr = includeQr,
        brewNote = if (showNote) brewNote.trim() else "",
    )

    private fun selectTheme(next: ShareCardTheme) {
        if (cardTheme == next) return
        cardTheme = next
        persistPreferences()
        syncControlStates()
        scheduleCardRender(immediate = true)
    }

    private fun persistPreferences() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_THEME, cardTheme.key)
            .putBoolean(KEY_INCLUDE_QR, includeQr)
            .apply()
    }

    private fun syncControlStates() {
        ShareWorkbenchControls.bindStyleSelected(porcelainOption, style, cardTheme == ShareCardTheme.PORCELAIN)
        ShareWorkbenchControls.bindStyleSelected(obsidianOption, style, cardTheme == ShareCardTheme.OBSIDIAN)
        ShareWorkbenchControls.bindChipSelected(qrChip, style, includeQr)
        ShareWorkbenchControls.bindChipSelected(noteChip, style, showNote)
        noteSection.visibility = if (showNote) View.VISIBLE else View.GONE
        val themeName = getString(
            if (cardTheme == ShareCardTheme.PORCELAIN) R.string.share_workbench_style_porcelain
            else R.string.share_workbench_style_obsidian,
        )
        specLabel.text = "$themeName · PNG"
    }

    private fun scheduleCardRender(immediate: Boolean) {
        pendingRenderRunnable?.let(mainHandler::removeCallbacks)
        val task = Runnable { renderPreviewAsync() }
        pendingRenderRunnable = task
        if (immediate) mainHandler.post(task) else mainHandler.postDelayed(task, 180L)
    }

    private fun renderPreviewAsync() {
        val doc = document
        val seq = sequenceDocument
        if (doc == null && seq == null) return
        val options = currentCardOptions()
        val gen = renderGeneration.incrementAndGet()
        Thread({
            val rendered = runCatching {
                if (seq != null) CurveShareCardRenderer.render(applicationContext, seq, options)
                else CurveShareCardRenderer.render(applicationContext, requireNotNull(doc), options)
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != renderGeneration.get()) {
                    rendered?.takeUnless { it.isRecycled }?.recycle()
                    return@runOnUiThread
                }
                if (rendered != null) {
                    previewView.setCardBitmap(rendered)
                }
            }
        }, "curve-card-preview").start()
    }

    private fun shareRecipeCard(doc: CustomCurveDocument?, seq: CurveSequenceDocument?, shareName: String) {
        if (busyAction) return
        busyAction = true
        shareCardButton.isEnabled = false
        val options = currentCardOptions()
        Thread({
            val result = runCatching {
                val file = if (seq != null) CurveShareCardRenderer.writeSharedPng(applicationContext, seq, options)
                else CurveShareCardRenderer.writeSharedPng(applicationContext, requireNotNull(doc), options)
                ShareMediaHelper.fileUri(applicationContext, file)
            }
            runOnUiThread {
                busyAction = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                shareCardButton.isEnabled = true
                result.onSuccess { uri ->
                    (application as MobileApplication).analytics.trackShareExported(
                        contentType = "recipe_code",
                        cardTheme = options.theme.key,
                        withQrCode = options.includeQr,
                    )
                    startActivity(
                        ShareMediaHelper.shareFileIntent(
                            this,
                            uri,
                            "image/png",
                            shareName,
                            getString(R.string.curve_share_action_card),
                        ),
                    )
                }.onFailure {
                    Toast.makeText(this, R.string.curve_share_card_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "curve-card-share").start()
    }

    private fun saveCardToGallery(doc: CustomCurveDocument?, seq: CurveSequenceDocument?, exportId: String) {
        if (doc == null && seq == null) return
        val options = currentCardOptions()
        val fileName = "openhoyi-${ShareMediaHelper.safeSlug(exportId, "curve")}-${System.currentTimeMillis() % 100000}.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Thread({
                val res = runCatching {
                    val bitmap = if (seq != null) CurveShareCardRenderer.render(applicationContext, seq, options)
                    else CurveShareCardRenderer.render(applicationContext, requireNotNull(doc), options)
                    try {
                        ShareMediaHelper.savePngToGallery(applicationContext, fileName, bitmap).getOrThrow()
                    } finally {
                        bitmap.recycle()
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (res.isSuccess) {
                        (application as MobileApplication).analytics.trackShareExported(
                            contentType = "recipe_code",
                            cardTheme = options.theme.key,
                            withQrCode = options.includeQr,
                        )
                        Toast.makeText(this, R.string.share_workbench_saved_gallery, Toast.LENGTH_SHORT).show()
                    } else {
                        launchSafCardSave(fileName)
                    }
                }
            }, "curve-card-gallery").start()
        } else {
            launchSafCardSave(fileName)
        }
    }

    @Suppress("DEPRECATION")
    private fun launchSafCardSave(fileName: String) {
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/png")
                .putExtra(Intent.EXTRA_TITLE, fileName),
            SAVE_CARD_SAF,
        )
    }

    private fun shareJsonDirectly(exportId: String, shareName: String, json: String) {
        Thread({
            val res = runCatching {
                val file = ShareMediaHelper.writeCacheTextFile(
                    applicationContext,
                    "openhoyi-${ShareMediaHelper.safeSlug(exportId, "curve")}.json",
                    json,
                )
                ShareMediaHelper.fileUri(applicationContext, file)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { uri ->
                    exportedUri = uri
                    startActivity(
                        ShareMediaHelper.shareFileIntent(
                            this,
                            uri,
                            "application/json",
                            shareName,
                            getString(R.string.curve_share_action_json_direct),
                        ),
                    )
                }.onFailure {
                    Toast.makeText(this, R.string.profiles_export_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "curve-json-share").start()
    }

    private fun buildReadableSummaryLine(doc: CustomCurveDocument?, seq: CurveSequenceDocument?): String =
        if (seq != null) {
            CurveSequencePresentation.waveformHeadline(this, seq)
        } else {
            val d = requireNotNull(doc)
            val mode = profileModeLabel(d)
            val stageCount = d.advancedProfile?.stages?.size ?: d.stages.size
            "${d.temperatureC}°C · ${CurveDraftNumber.format(d.targetHundredthsGram, 2)}g · ${stageCount}段$mode"
        }

    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            EXPORT_JSON -> {
                val json = sequenceDocument?.encode() ?: document?.encode() ?: return
                Thread({
                    val result = runCatching {
                        val output = contentResolver.openOutputStream(uri) ?: error("No document output")
                        output.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (result.isSuccess) exportedUri = uri
                        Toast.makeText(
                            this,
                            if (result.isSuccess) R.string.profiles_export_success else R.string.profiles_export_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }, "curve-document-export").start()
            }
            SAVE_CARD_SAF -> {
                val doc = document
                val seq = sequenceDocument
                if (doc == null && seq == null) return
                val options = currentCardOptions()
                Thread({
                    val result = runCatching {
                        val bitmap = if (seq != null) CurveShareCardRenderer.render(applicationContext, seq, options)
                        else CurveShareCardRenderer.render(applicationContext, requireNotNull(doc), options)
                        try {
                            val output = contentResolver.openOutputStream(uri) ?: error("No image output")
                            output.use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (result.isSuccess) {
                            (application as MobileApplication).analytics.trackShareExported(
                                contentType = "recipe_code",
                                cardTheme = options.theme.key,
                                withQrCode = options.includeQr,
                            )
                        }
                        Toast.makeText(
                            this,
                            if (result.isSuccess) R.string.curve_share_card_saved else R.string.curve_share_card_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }, "curve-card-save").start()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        document?.let { outState.putString("document", it.encode()) }
        sequenceDocument?.let { outState.putString("sequenceDocument", it.encode()) }
        outState.putString("exportedUri", exportedUri?.toString())
        outState.putString("cardTheme", cardTheme.key)
        outState.putBoolean("includeQr", includeQr)
        outState.putBoolean("showNote", showNote)
        outState.putString("brewNote", brewNote)
    }

    override fun onDestroy() {
        pendingRenderRunnable?.let(mainHandler::removeCallbacks)
        super.onDestroy()
    }
}

internal fun ThemedActivity.sequenceProfileDocument(id: String?): CurveSequenceDocument? {
    if (id == null || !CurveSequenceDocument.isSequenceId(id)) return null
    val app = application as MobileApplication
    return app.curves.find(id)?.sequenceDocument
}

internal fun ThemedActivity.profileStore(body: LinearLayout): CustomCurveStore? =
    (application as MobileApplication).customCurvesResult.getOrNull().also {
        if (it == null) HoyiUi.label(this, HoyiUi.card(this, body), getString(R.string.profiles_unavailable), 17, true)
    }

internal fun ThemedActivity.profileDocument(id: String?): CustomCurveDocument? {
    if (id == null) return null
    val app = application as MobileApplication
    if (id.startsWith("draft-")) return app.customCurvesResult.getOrThrow().find(id)
    return app.curves.find(id)?.let { CustomCurveDocument.fromLibraryItem(it) }
}

internal fun ThemedActivity.profileSummary(doc: CustomCurveDocument): String = buildString {
    val advanced = doc.advancedProfile
    if (advanced != null) {
        val targetWeight = advanced.finalTargetWeightHundredthsGram
        append(getString(R.string.profiles_summary, doc.temperatureC, CurveDraftNumber.format(targetWeight, 2), advanced.stages.size))
        append('\n').append(getString(R.string.curve_plan_total_limit, advanced.totalSafetyWaterBudgetMl))
        if (advanced.compensationHundredthsGram != 0) {
            append('\n').append(getString(R.string.advanced_details_compensation, CurveDraftNumber.format(advanced.compensationHundredthsGram, 2)))
        }
        advanced.stages.forEachIndexed { index, st ->
            val isLast = index == advanced.stages.lastIndex
            val actionStr = when (st.action) {
                AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT ->
                    "${getString(R.string.advanced_action_pressure_const)} ${CurveDraftNumber.format(st.targetTenths, 1)} bar"
                AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW ->
                    "${getString(R.string.advanced_action_pressure_follow)} ${CurveDraftNumber.format(st.targetTenths, 1)} bar"
                AdvancedCurveProfile.StageAction.FLOW ->
                    "${getString(R.string.advanced_action_flow)} ${CurveDraftNumber.format(st.targetTenths, 1)} mL/s"
                AdvancedCurveProfile.StageAction.BLOOM ->
                    getString(R.string.advanced_action_bloom)
            }
            fun formatCond(type: AdvancedCurveProfile.ExitConditionType, value: Int): String = when (type) {
                AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
                    val wText = "${CurveDraftNumber.format(value, 2)} g"
                    if (isLast) getString(R.string.advanced_exit_weight_stop, wText)
                    else getString(R.string.advanced_exit_weight_cut, wText)
                }
                AdvancedCurveProfile.ExitConditionType.TIME ->
                    getString(R.string.advanced_exit_time_cut, value)
                AdvancedCurveProfile.ExitConditionType.WATER ->
                    getString(R.string.advanced_exit_water_cut, "${CurveDraftNumber.format(value, 1)} mL")
                AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
                    getString(R.string.advanced_exit_pressure_over_cut, CurveDraftNumber.format(value, 1))
                AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                    getString(R.string.advanced_exit_pressure_under_cut, CurveDraftNumber.format(value, 1))
                AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
                    getString(R.string.advanced_exit_flow_over_cut, CurveDraftNumber.format(value, 1))
                AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                    getString(R.string.advanced_exit_flow_under_cut, CurveDraftNumber.format(value, 1))
            }
            val exitStr = buildString {
                append(formatCond(st.exitType, st.exitValue))
                st.secondaryExitCondition?.let { sec ->
                    append(" ").append(getString(R.string.advanced_or_short)).append(" ")
                    append(formatCond(sec.type, sec.value))
                }
            }
            val guardStr = if (st.safetyTimeoutSeconds != null || st.safetyWaterMl != null) {
                " · " + getString(
                    R.string.advanced_safety_summary_inline,
                    advanced.effectiveSafetyTimeoutSeconds(index),
                    advanced.effectiveSafetyWaterMl(index),
                )
            } else ""
            val titleSuffix = if (st.name.isNotBlank()) " (${st.name})" else ""
            append('\n').append(getString(R.string.advanced_details_stage_line, index + 1, titleSuffix, actionStr, exitStr, guardStr))
        }
        return@buildString
    }
    val preview = CurveStageParameters.preview(doc)
    val stageCount = doc.stages.size
    append(getString(R.string.profiles_summary, doc.temperatureC, CurveDraftNumber.format(doc.targetHundredthsGram, 2), stageCount))
    if (doc.totalWaterLimitMl != null || preview.renderable)
        append('\n').append(profileWaterLimitSummary(doc))
    doc.stages.forEachIndexed { index, stage ->
        append('\n')
        append(
            when (preview.stages[index].unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> getString(
                    R.string.profiles_stage_pressure_summary, index + 1,
                    CurveDraftNumber.format(stage.target, 1), CurveDraftNumber.format(stage.waterTenthsMl, 1),
                )
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> getString(
                    R.string.flow_curve_stage_flow_summary, index + 1,
                    CurveDraftNumber.format(stage.target, 1), CurveDraftNumber.format(stage.waterTenthsMl, 1),
                )
                CurveStageParameters.Unit.RAW_UNKNOWN -> getString(
                    R.string.profiles_stage_raw_summary, index + 1,
                    stage.target, CurveDraftNumber.format(stage.waterTenthsMl, 1),
                )
            },
        )
    }
    profileConfigurationSummary(doc)?.let { append('\n').append(it) }
}

internal fun ThemedActivity.profileWaterLimitSummary(doc: CustomCurveDocument): String = doc.totalWaterLimitMl?.let {
    getString(R.string.curve_plan_total_limit, it)
} ?: getString(R.string.profiles_total_water_limit_auto, CurveDraftNumber.format(doc.assignedWaterTenthsMl, 1))

internal fun ThemedActivity.profileCard(body: LinearLayout, doc: CustomCurveDocument) {
    val card = HoyiUi.card(this, body)
    card.setPadding(HoyiUi.dp(this, 10), HoyiUi.dp(this, 8), HoyiUi.dp(this, 10), HoyiUi.dp(this, 8))
    card.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = HoyiUi.dp(this@profileCard, 6) }
    val workspace = TaskWorkspaceLayout(this)
    card.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
    workspace.onPrimarySpaceAvailable = { _, budget -> minOf(budget, HoyiUi.dp(this, 240)) }
    val primary = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    workspace.primaryBody.addView(
        ScrollView(this).apply {
            tag = "profile-preview-scroll"
            addView(primary, android.widget.FrameLayout.LayoutParams(-1, -2))
        },
        LinearLayout.LayoutParams(-1, -1),
    )
    val support = workspace.secondaryBody
    HoyiUi.label(this, primary, doc.name, 20, true).apply {
        maxLines = Int.MAX_VALUE; ellipsize = null
        tag = "full-text-details"
    }
    HoyiUi.label(this, primary, profileExecutionSummary(doc), 14, true)
    val controlPreview = CurveStageParameters.preview(doc)
    if (doc.advancedProfile != null) {
        primary.addView(
            AdvancedCurveCanvasView(this, TaskProductVisualStyle(this)).apply {
                profile = doc.advancedProfile
                readOnlyPreview = true
            },
            LinearLayout.LayoutParams(-1, HoyiUi.dp(this, 168)),
        )
        HoyiUi.label(this, primary, profileStageCaption(doc), 14, muted = true)
    } else if (controlPreview.renderable) {
        primary.addView(
            CurveStageView(this).apply {
                preview = controlPreview
                targets = if (controlPreview.hasFlow) emptyList() else doc.stages.map { it.target }
            },
            LinearLayout.LayoutParams(-1, HoyiUi.dp(this, 160)),
        )
        HoyiUi.label(this, primary, profileStageCaption(doc), 14, muted = true)
    } else {
        HoyiUi.label(this, primary, getString(R.string.flow_curve_missing_modes), 15, muted = true)
    }
    HoyiUi.label(this, support, profileSummary(doc), 15)
    HoyiUi.button(this, support, getString(R.string.ui_full_details)) { beanDetails(doc.name, profileSummary(doc) + "\n\n" + doc.encode()) }
}

internal fun ThemedActivity.profilePreviewDialog(doc: CustomCurveDocument) {
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        minimumHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
    }
    profileCard(content, doc)
    val dialog = android.app.AlertDialog.Builder(this).setTitle(R.string.profiles_preview).setView(content)
        .setPositiveButton(android.R.string.ok, null).create()
    dialog.setOnShowListener {
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(), (resources.displayMetrics.heightPixels * 0.78f).toInt())
    }
    beanShowDialog(dialog)
}
