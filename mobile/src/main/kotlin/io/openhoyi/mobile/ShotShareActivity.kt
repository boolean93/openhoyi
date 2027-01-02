package io.openhoyi.mobile

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unified WYSIWYG share workbench for an extraction record:
 * Porcelain / Obsidian full-color shot cards (with optional linked recipe QR),
 * structured tasting note copy, direct gallery save, CSV export, and thermal receipt entry.
 */
class ShotShareActivity : ThemedActivity() {
    companion object {
        const val EXTRA_SHOT_ID = "shotId"
        const val EXTRA_INITIAL_STYLE = "initialStyle"
        private const val REQUEST_SAVE_PNG_SAF = 91
        private const val REQUEST_EXPORT_CSV = 92
        private const val REQUEST_BT_PERMISSION = 93
        private const val PREFS_NAME = "shot_share_workbench"
        private const val KEY_STYLE = "style"
        private const val KEY_SHOW_BEAN_FLAVOR = "show_bean_flavor"
        private const val KEY_SHOW_NOTES = "show_notes"
        private const val KEY_SHOW_SIGNATURE = "show_signature"
        private const val KEY_INCLUDE_RECIPE_QR = "include_recipe_qr"

        internal fun intent(context: Context, shotId: String, initialStyle: String? = null): Intent =
            Intent(context, ShotShareActivity::class.java)
                .putExtra(EXTRA_SHOT_ID, shotId)
                .apply { if (!initialStyle.isNullOrBlank()) putExtra(EXTRA_INITIAL_STYLE, initialStyle) }
    }

    private enum class VisualMode(val key: String) {
        PORCELAIN("porcelain"),
        OBSIDIAN("obsidian"),
        THERMAL("thermal");

        companion object {
            fun fromKey(key: String?): VisualMode = entries.firstOrNull { it.key == key } ?: PORCELAIN
        }
    }

    private lateinit var style: TaskProductVisualStyle
    private lateinit var printPrefs: ShotPrintPreferences
    private var printOptions: ShotPrintOptions = ShotPrintOptions()

    private var shotEntry: ShotHistory.Entry? = null
    private var curveTitle: String = ""
    private var notes: BrewJournal.Notes? = null
    private var beanFlavor: String? = null
    private var recipeHeadline: String? = null
    private var recipeAdvice: String? = null
    private var statusBadge: String? = null
    private var recipeShareUrl: String? = null
    private var loadedPoints: List<ShotPoint> = emptyList()
    private var loadedStageMarkers: List<ShotStageMarker> = emptyList()
    private var currentModel: ShotPrintModel? = null

    private var visualMode: VisualMode = VisualMode.PORCELAIN
    private var showBeanFlavor: Boolean = true
    private var showNotes: Boolean = true
    private var showSignature: Boolean = true
    private var includeRecipeQr: Boolean = true
    private var showPressure: Boolean = true
    private var showWaterFlow: Boolean = true
    private var showScaleFlow: Boolean = true
    private var showTemperature: Boolean = true
    private var busyAction: Boolean = false
    private var printingInProgress: Boolean = false
    private var pendingBtActionAfterPermission: (() -> Unit)? = null

    private val renderGeneration = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var previewView: ShareCardPreviewView
    private lateinit var specLabel: TextView
    private lateinit var porcelainOpt: LinearLayout
    private lateinit var obsidianOpt: LinearLayout
    private lateinit var thermalOpt: LinearLayout
    private lateinit var flavorChip: LinearLayout
    private lateinit var notesChip: LinearLayout
    private lateinit var signatureChip: LinearLayout
    private var recipeQrChip: LinearLayout? = null
    private lateinit var signatureRow: LinearLayout
    private lateinit var signatureValue: TextView
    private lateinit var curvesSection: LinearLayout
    private lateinit var pressureChip: LinearLayout
    private lateinit var waterChip: LinearLayout
    private lateinit var flowChip: LinearLayout
    private lateinit var tempChip: LinearLayout
    private lateinit var thermalSection: LinearLayout
    private lateinit var paperChoice: SettingsBinaryChoice
    private lateinit var printerValue: TextView
    private lateinit var recipeInfoChip: LinearLayout
    private lateinit var autoCutChip: LinearLayout
    private lateinit var compactPriorityRow: LinearLayout
    private lateinit var compactPriorityValue: TextView
    private lateinit var thermalStatusView: TextView
    private lateinit var primaryActionButton: Button
    private lateinit var secondaryLeftButton: Button
    private lateinit var secondaryRightButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as MobileApplication
        style = TaskProductVisualStyle(this)

        val rawPrintPrefs = getSharedPreferences("shot_print_preferences", MODE_PRIVATE)
        printPrefs = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = rawPrintPrefs.getString(key, null)
            override fun write(values: Map<String, String?>): Boolean {
                val editor = rawPrintPrefs.edit()
                values.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putString(k, v) }
                return editor.commit()
            }
        })
        printOptions = printPrefs.current()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        visualMode = VisualMode.fromKey(
            savedInstanceState?.getString("visualMode")
                ?: intent.getStringExtra(EXTRA_INITIAL_STYLE)
                ?: prefs.getString(KEY_STYLE, null),
        )
        showBeanFlavor = savedInstanceState?.getBoolean("showBeanFlavor", printOptions.includeBeanFlavor)
            ?: printOptions.includeBeanFlavor
        showNotes = savedInstanceState?.getBoolean("showNotes", printOptions.includeNotes)
            ?: printOptions.includeNotes
        showSignature = savedInstanceState?.getBoolean("showSignature", prefs.getBoolean(KEY_SHOW_SIGNATURE, true))
            ?: prefs.getBoolean(KEY_SHOW_SIGNATURE, true)
        includeRecipeQr = savedInstanceState?.getBoolean("includeRecipeQr", prefs.getBoolean(KEY_INCLUDE_RECIPE_QR, true))
            ?: prefs.getBoolean(KEY_INCLUDE_RECIPE_QR, true)
        showPressure = savedInstanceState?.getBoolean("showPressure", true) ?: true
        showWaterFlow = savedInstanceState?.getBoolean("showWaterFlow", true) ?: true
        showScaleFlow = savedInstanceState?.getBoolean("showScaleFlow", true) ?: true
        showTemperature = savedInstanceState?.getBoolean("showTemperature", true) ?: true

        val body = style.page(this, getString(R.string.shot_share_title))
        (body.tag as BeanPageRegions).header.apply {
            protectPhotoSection(style)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)
        }

        val shotId = intent.getStringExtra(EXTRA_SHOT_ID)
        val permanent = shotId?.let { app.journalResult.getOrNull()?.find(it) }
        val entry = runCatching { app.history.entries.firstOrNull { it.id == shotId } }.getOrNull()
            ?: permanent?.observation?.historySummary()
        if (entry == null) {
            style.add(body, style.text(getString(R.string.history_missing), TaskProductVisualStyle.body).apply {
                protectPhotoSection(style)
            })
            return
        }

        shotEntry = entry
        notes = resolveNotesBeanDisplayName(app, permanent?.notes)
        beanFlavor = app.beanFlavorFor(notes?.beanId)
        curveTitle = historyShotTitle(this, app, entry)
        recipeShareUrl = resolveRecipeShareUrl(app, entry.curveId)
        val libraryItem = if (ShotHistory.isPassiveCurveId(entry.curveId)) null
        else runCatching { app.curves.find(entry.curveId) }.getOrNull()
        if (libraryItem != null) {
            recipeHeadline = HomeRecipePresentation.from(libraryItem).compact(this)
            recipeAdvice = runCatching { CurveRecipePlan.from(libraryItem).advice }.getOrNull()
        }
        statusBadge = if (entry.status != ShotHistory.Status.ENDED) statusText(entry.status) else null

        val workspace = TaskWorkspaceLayout(
            this,
            supportingWidthFraction = .40f,
            supportingMaxWidthDp = 420,
            boundedSecondaryViewport = true,
            unifiedPortrait = true,
        ).apply {
            fillSecondaryViewport = true
            listOf(primaryBody, secondaryBody).forEach { pane ->
                pane.setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12))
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
        buildControlPane(workspace)
        syncControls()
        rebuildModelAndRender()

        // Load sampled extraction points & stage markers off the main thread.
        Thread({
            val points = runCatching { app.samples.load(entry.id) }.getOrDefault(emptyList())
            val persistedMarkers = runCatching { app.samples.loadStageMarkers(entry.id) }.getOrDefault(emptyList())
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                loadedPoints = points
                loadedStageMarkers = persistedMarkers
                rebuildModelAndRender()
            }
        }, "shot-share-samples").start()
    }

    private fun buildPreviewPane(workspace: TaskWorkspaceLayout) {
        val headerRow = style.row("product/shot-share/preview-header").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val hint = style.text(getString(R.string.share_workbench_preview_label), TaskProductVisualStyle.auxiliary, secondary = true)
        specLabel = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-share/spec", secondary = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        headerRow.addView(hint, LinearLayout.LayoutParams(0, -2, 1f))
        headerRow.addView(specLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        style.add(workspace.primaryBody, headerRow)

        previewView = ShareCardPreviewView(this).apply {
            tag = "product/shot-share/card-preview"
            setPadding(style.dp(4), style.dp(10), style.dp(4), style.dp(6))
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.share_workbench_preview_label)
            setOnClickListener {
                currentBitmap()?.let { showFullCardPreviewDialog(it) }
            }
        }
        val previewLp = if (workspace.portraitScroll) {
            LinearLayout.LayoutParams(-1, style.dp(430)).apply { topMargin = style.dp(4) }
        } else {
            LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = style.dp(4) }
        }
        workspace.primaryBody.addView(previewView, previewLp)
    }

    private fun buildControlPane(workspace: TaskWorkspaceLayout) {
        val controls = style.column("product/shot-share/actions")

        // 1. Visual styles: Porcelain / Obsidian / Thermal in one balanced row
        style.add(controls, style.text(getString(R.string.share_workbench_section_style), TaskProductVisualStyle.auxiliary, secondary = true))
        val styleRow1 = style.row("product/shot-share/style-row-1")
        porcelainOpt = ShareWorkbenchControls.styleOption(
            this, style, getString(R.string.share_workbench_style_porcelain),
            Color.parseColor("#FCFBF8"), Color.parseColor("#DCE8E5"), "product/shot-share/style-porcelain",
        ) { selectVisualMode(VisualMode.PORCELAIN) }
        obsidianOpt = ShareWorkbenchControls.styleOption(
            this, style, getString(R.string.share_workbench_style_obsidian),
            Color.parseColor("#13191D"), Color.parseColor("#2A5E9E"), "product/shot-share/style-obsidian",
        ) { selectVisualMode(VisualMode.OBSIDIAN) }
        thermalOpt = ShareWorkbenchControls.styleOption(
            this, style, getString(R.string.share_workbench_style_thermal),
            Color.WHITE, Color.parseColor("#222222"), "product/shot-share/style-thermal",
        ) { selectVisualMode(VisualMode.THERMAL) }
        styleRow1.addView(porcelainOpt, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
        styleRow1.addView(obsidianOpt, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(3); marginEnd = style.dp(3) })
        styleRow1.addView(thermalOpt, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(6) })
        style.add(controls, styleRow1, top = 6)

        // 2. Content toggles
        style.add(controls, style.text(getString(R.string.share_workbench_section_content), TaskProductVisualStyle.auxiliary, secondary = true), top = 10)
        val contentChips = ShareChipFlowLayout(this, style.dp(8), style.dp(6))
        flavorChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_chip_flavor), tagName = "product/shot-share/chip-flavor",
        ) {
            showBeanFlavor = !showBeanFlavor
            persistPreferences()
            syncControls()
            rebuildModelAndRender()
        }
        notesChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_chip_review), tagName = "product/shot-share/chip-review",
        ) {
            showNotes = !showNotes
            persistPreferences()
            syncControls()
            rebuildModelAndRender()
        }
        signatureChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_chip_signature), tagName = "product/shot-share/chip-signature",
        ) {
            showSignature = !showSignature
            persistPreferences()
            syncControls()
            rebuildModelAndRender()
        }
        contentChips.addView(flavorChip)
        contentChips.addView(notesChip)
        contentChips.addView(signatureChip)

        if (!recipeShareUrl.isNullOrBlank()) {
            recipeQrChip = ShareWorkbenchControls.toggleChip(
                this, style, getString(R.string.shot_share_chip_recipe_qr), tagName = "product/shot-share/chip-recipe-qr",
            ) {
                includeRecipeQr = !includeRecipeQr
                persistPreferences()
                syncControls()
                renderPreviewAsync()
            }.also { contentChips.addView(it) }
        }
        style.add(controls, contentChips, top = 6)

        // Signature inline row (tap to edit)
        signatureRow = style.row("product/shot-share/signature-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            isClickable = true
            isFocusable = true
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            background = style.shape(style.page, outline = true, radius = 10)
            setOnClickListener { showSignatureEditorDialog() }
        }
        val sigTitle = style.text(getString(R.string.shot_share_signature_label), TaskProductVisualStyle.auxiliary, secondary = true)
        signatureValue = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-share/signature-value").apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        signatureRow.addView(sigTitle, LinearLayout.LayoutParams(0, -2, 1f))
        signatureRow.addView(signatureValue, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        style.add(controls, signatureRow, top = 6)

        // 3. Curves toggles (shown for Porcelain / Obsidian cards)
        curvesSection = style.column("product/shot-share/curves-section")
        style.add(curvesSection, style.text(getString(R.string.share_workbench_section_curves), TaskProductVisualStyle.auxiliary, secondary = true), top = 10)
        val curvesFlow = ShareChipFlowLayout(this, style.dp(8), style.dp(6))
        pressureChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_curve_pressure), Color.parseColor("#1F6FD6"), "product/shot-share/curve-pressure",
        ) { showPressure = !showPressure; syncControls(); renderPreviewAsync() }
        waterChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_curve_water), Color.parseColor("#6D5BD0"), "product/shot-share/curve-water",
        ) { showWaterFlow = !showWaterFlow; syncControls(); renderPreviewAsync() }
        flowChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_curve_flow), Color.parseColor("#0D9468"), "product/shot-share/curve-flow",
        ) { showScaleFlow = !showScaleFlow; syncControls(); renderPreviewAsync() }
        tempChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_share_curve_temp), Color.parseColor("#D97706"), "product/shot-share/curve-temp",
        ) { showTemperature = !showTemperature; syncControls(); renderPreviewAsync() }
        curvesFlow.addView(pressureChip)
        curvesFlow.addView(waterChip)
        curvesFlow.addView(flowChip)
        curvesFlow.addView(tempChip)
        style.add(curvesSection, curvesFlow, top = 6)
        style.add(controls, curvesSection)

        // 3b. Inline Thermal Print settings (shown only when VisualMode.THERMAL is active — one-step printing)
        thermalSection = style.column("product/shot-share/thermal-section")
        style.add(
            thermalSection,
            style.text(getString(R.string.shot_share_thermal_section), TaskProductVisualStyle.auxiliary, secondary = true),
            top = 10,
        )
        val paperRow = style.row("product/shot-share/paper-row").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val paperLabel = style.text(getString(R.string.shot_print_paper_width), TaskProductVisualStyle.auxiliary, secondary = true)
        paperChoice = SettingsBinaryChoice(
            this,
            style,
            getString(R.string.shot_print_paper_80),
            getString(R.string.shot_print_paper_58),
        ) { select58 ->
            val nextPaper = if (select58) ThermalPaperSpec.PAPER_58MM else ThermalPaperSpec.PAPER_80MM
            updatePrintOptions(printOptions.copy(paper = nextPaper))
        }.apply {
            tag = "product/shot-share/paper-choice"
            present(printOptions.paper == ThermalPaperSpec.PAPER_58MM)
        }
        paperRow.addView(paperLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        paperRow.addView(paperChoice, LinearLayout.LayoutParams(-2, -2))
        style.add(thermalSection, paperRow, top = 6)

        val printerRow = style.row("product/shot-share/printer-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            isClickable = true
            isFocusable = true
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            background = style.shape(style.page, outline = true, radius = 10)
            setOnClickListener { requestBluetoothThen(::showPrinterPickerDialog) }
        }
        val printerLabel = style.text(getString(R.string.shot_print_bt_device_label), TaskProductVisualStyle.auxiliary, secondary = true)
        printerValue = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-share/printer-value").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        printerRow.addView(printerLabel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
        printerRow.addView(printerValue, LinearLayout.LayoutParams(0, -2, 1f))
        style.add(thermalSection, printerRow, top = 6)

        val thermalChips = ShareChipFlowLayout(this, style.dp(8), style.dp(6))
        recipeInfoChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_print_include_recipe), tagName = "product/shot-share/chip-recipe-info",
        ) {
            updatePrintOptions(printOptions.copy(includeRecipeInfo = !printOptions.includeRecipeInfo))
        }
        autoCutChip = ShareWorkbenchControls.toggleChip(
            this, style, getString(R.string.shot_print_auto_cut), tagName = "product/shot-share/chip-auto-cut",
        ) {
            updatePrintOptions(printOptions.copy(autoCut = !printOptions.autoCut))
        }
        thermalChips.addView(recipeInfoChip)
        thermalChips.addView(autoCutChip)
        style.add(thermalSection, thermalChips, top = 8)

        compactPriorityRow = style.row("product/shot-share/compact-priority").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(44)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            background = style.shape(style.page, outline = true, radius = 10)
            setOnClickListener { showCompactPriorityDialog() }
        }
        val priorityLabel = style.text(getString(R.string.shot_print_compact_priority), TaskProductVisualStyle.auxiliary, secondary = true)
        compactPriorityValue = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-share/compact-priority-value").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        compactPriorityRow.addView(priorityLabel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
        compactPriorityRow.addView(compactPriorityValue, LinearLayout.LayoutParams(0, -2, 1f))
        style.add(thermalSection, compactPriorityRow, top = 6)

        thermalStatusView = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-share/thermal-status", secondary = true).apply {
            visibility = View.GONE
        }
        style.add(thermalSection, thermalStatusView, top = 6)
        style.add(controls, thermalSection)

        style.divider(controls, top = 10, bottom = 10)

        // 4. Primary + 2 secondary actions (adapts cleanly between Card Share and Thermal Print)
        primaryActionButton = style.action(
            controls,
            getString(R.string.shot_share_action_card),
            "product/shot-share/primary",
            primary = true,
            top = 0,
        ) {
            if (visualMode == VisualMode.THERMAL) requestBluetoothThen(::performBluetoothPrint)
            else shareShotCard()
        }

        val pairRow = ShareEqualPairRow(this, style.dp(8))
        secondaryLeftButton = style.button(Button(this), outline = true).apply {
            text = getString(R.string.share_workbench_save_gallery)
            tag = "product/shot-share/save"
            HomeVisualIcon.buttonIcon(this, "image")
            setOnClickListener {
                if (visualMode == VisualMode.THERMAL) shareShotCard() else saveShotCardToGallery()
            }
        }
        secondaryRightButton = style.button(Button(this), outline = true).apply {
            text = getString(R.string.shot_share_action_copy_note)
            tag = "product/shot-share/copy-note"
            HomeVisualIcon.buttonIcon(this, "copy")
            setOnClickListener {
                if (visualMode == VisualMode.THERMAL) saveShotCardToGallery() else copyShotNote()
            }
        }
        pairRow.addView(secondaryLeftButton)
        pairRow.addView(secondaryRightButton)
        style.add(controls, pairRow, top = 8)

        // 5. System Print / PDF & CSV Export
        style.divider(controls, top = 10, bottom = 8)
        val printSection = style.column("product/shot-share/print-section")
        style.add(
            printSection,
            style.text(getString(R.string.shot_share_print_section), TaskProductVisualStyle.auxiliary, secondary = true),
        )

        val exportPairRow = ShareEqualPairRow(this, style.dp(8))
        val pdfBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.shot_share_action_pdf)
            tag = "product/shot-share/system-print"
            HomeVisualIcon.buttonIcon(this, "print")
            setOnClickListener {
                val model = currentModel ?: return@setOnClickListener
                val started = if (visualMode == VisualMode.THERMAL) {
                    ShotPrintTransport.startSystemPrint(this@ShotShareActivity, model, printOptions.paper)
                } else {
                    ShotPrintTransport.startColorCardSystemPrint(
                        this@ShotShareActivity,
                        model,
                        currentCardOptions(),
                        recipeShareUrl,
                    )
                }
                if (started) {
                    (application as MobileApplication).analytics.trackShareExported(
                        contentType = "pdf",
                        cardTheme = visualMode.key,
                        withQrCode = visualMode != VisualMode.THERMAL && currentCardOptions().includeRecipeQr,
                    )
                } else {
                    Toast.makeText(this@ShotShareActivity, R.string.shot_print_system_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
        val csvBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.shot_share_action_csv)
            tag = "product/shot-share/export-csv"
            HomeVisualIcon.buttonIcon(this, "export")
            setOnClickListener {
                if (loadedPoints.isEmpty()) {
                    Toast.makeText(this@ShotShareActivity, R.string.shot_share_csv_empty, Toast.LENGTH_SHORT).show()
                } else {
                    val dateSlug = currentModel?.dateLine ?: "shot"
                    runCatching {
                        startActivityForResult(
                            Intent(Intent.ACTION_CREATE_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType("text/csv")
                                .putExtra(Intent.EXTRA_TITLE, "openhoyi-shot-$dateSlug.csv"),
                            REQUEST_EXPORT_CSV,
                        )
                    }.onFailure {
                        Toast.makeText(this@ShotShareActivity, R.string.profiles_export_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        exportPairRow.addView(pdfBtn)
        exportPairRow.addView(csvBtn)
        style.add(printSection, exportPairRow, top = 8)
        style.add(controls, printSection)

        controls.setPadding(0, 0, 0, style.dp(4))
        if (workspace.portraitScroll) {
            workspace.secondaryBody.addView(controls, LinearLayout.LayoutParams(-1, -2))
        } else {
            workspace.secondaryBody.addView(
                object : ScrollView(this) {
                    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                        if (canScrollVertically(-1) || canScrollVertically(1)) {
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        return super.dispatchTouchEvent(ev)
                    }
                }.apply {
                    tag = "product/shot-share/controls-scroll"
                    isFillViewport = true
                    isVerticalScrollBarEnabled = false
                    addView(controls, ViewGroup.LayoutParams(-1, -2))
                },
                LinearLayout.LayoutParams(-1, 0, 1f),
            )
        }
    }

    private fun currentCardOptions(): ShotShareCardOptions = ShotShareCardOptions(
        theme = if (visualMode == VisualMode.OBSIDIAN) ShareCardTheme.OBSIDIAN else ShareCardTheme.PORCELAIN,
        showBeanFlavor = showBeanFlavor,
        showNotes = showNotes,
        showSignature = showSignature,
        includeRecipeQr = includeRecipeQr && !recipeShareUrl.isNullOrBlank(),
        showPressure = showPressure,
        showWaterFlow = showWaterFlow,
        showScaleFlow = showScaleFlow,
        showTemperature = showTemperature,
    )

    override fun onResume() {
        super.onResume()
        val entry = shotEntry ?: return
        val app = application as MobileApplication
        val latestNotes = resolveNotesBeanDisplayName(app, app.journalResult.getOrNull()?.find(entry.id)?.notes)
        val latestFlavor = app.beanFlavorFor((latestNotes ?: notes)?.beanId)
        val latestPrintOptions = printPrefs.current()
        if (latestNotes != notes || latestFlavor != beanFlavor || latestPrintOptions != printOptions) {
            notes = latestNotes ?: notes
            beanFlavor = latestFlavor
            printOptions = latestPrintOptions
            showBeanFlavor = latestPrintOptions.includeBeanFlavor
            showNotes = latestPrintOptions.includeNotes
            syncControls()
            rebuildModelAndRender()
        }
    }

    private fun resolveNotesBeanDisplayName(app: MobileApplication, source: BrewJournal.Notes?): BrewJournal.Notes? {
        if (source == null || source.beanId == null || source.beanName == null) return source
        val display = app.beanDisplayNameFor(source.beanId, source.beanName)
        return if (display == source.beanName) source else source.copy(beanName = display)
    }

    private fun updatePrintOptions(next: ShotPrintOptions) {
        printOptions = next
        printPrefs.save(next)
        syncControls()
        rebuildModelAndRender()
    }

    private fun selectVisualMode(next: VisualMode) {
        if (visualMode == next) return
        visualMode = next
        persistPreferences()
        syncControls()
        renderPreviewAsync()
    }

    private fun persistPreferences() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_STYLE, visualMode.key)
            .putBoolean(KEY_SHOW_BEAN_FLAVOR, showBeanFlavor)
            .putBoolean(KEY_SHOW_NOTES, showNotes)
            .putBoolean(KEY_SHOW_SIGNATURE, showSignature)
            .putBoolean(KEY_INCLUDE_RECIPE_QR, includeRecipeQr)
            .apply()
        val synced = printOptions.copy(includeBeanFlavor = showBeanFlavor, includeNotes = showNotes)
        if (synced != printOptions) {
            printOptions = synced
            printPrefs.save(synced)
        }
    }

    private fun syncControls() {
        ShareWorkbenchControls.bindStyleSelected(porcelainOpt, style, visualMode == VisualMode.PORCELAIN)
        ShareWorkbenchControls.bindStyleSelected(obsidianOpt, style, visualMode == VisualMode.OBSIDIAN)
        ShareWorkbenchControls.bindStyleSelected(thermalOpt, style, visualMode == VisualMode.THERMAL)

        ShareWorkbenchControls.bindChipSelected(flavorChip, style, showBeanFlavor)
        ShareWorkbenchControls.bindChipSelected(notesChip, style, showNotes)
        ShareWorkbenchControls.bindChipSelected(signatureChip, style, showSignature)
        recipeQrChip?.let { chip ->
            chip.visibility = if (visualMode == VisualMode.THERMAL) View.GONE else View.VISIBLE
            ShareWorkbenchControls.bindChipSelected(chip, style, includeRecipeQr)
        }

        signatureRow.visibility = if (showSignature) View.VISIBLE else View.GONE
        val sigText = printOptions.shopSignature.trim()
        signatureValue.text = if (sigText.isNotEmpty()) "$sigText ›" else "${getString(R.string.shot_share_signature_empty)} ›"
        signatureValue.setTextColor(if (sigText.isNotEmpty()) style.ink else style.muted)

        val isThermal = visualMode == VisualMode.THERMAL
        curvesSection.visibility = if (isThermal) View.GONE else View.VISIBLE
        thermalSection.visibility = if (isThermal) View.VISIBLE else View.GONE
        ShareWorkbenchControls.bindChipSelected(pressureChip, style, showPressure)
        ShareWorkbenchControls.bindChipSelected(waterChip, style, showWaterFlow)
        ShareWorkbenchControls.bindChipSelected(flowChip, style, showScaleFlow)
        ShareWorkbenchControls.bindChipSelected(tempChip, style, showTemperature)

        paperChoice.present(printOptions.paper == ThermalPaperSpec.PAPER_58MM)
        val hasPrinter = !printOptions.printerName.isNullOrBlank()
        printerValue.text = "${printOptions.printerName ?: getString(R.string.shot_print_printer_none)} ›"
        printerValue.setTextColor(if (hasPrinter) style.accent else style.muted)
        ShareWorkbenchControls.bindChipSelected(recipeInfoChip, style, printOptions.includeRecipeInfo)
        ShareWorkbenchControls.bindChipSelected(autoCutChip, style, printOptions.autoCut)
        syncCompactPriorityRow()

        primaryActionButton.text = getString(
            if (isThermal) R.string.shot_print_action_bluetooth else R.string.shot_share_action_card,
        )
        HomeVisualIcon.buttonIcon(primaryActionButton, if (isThermal) "print" else "share")
        primaryActionButton.isEnabled = !busyAction && !printingInProgress

        if (isThermal) {
            secondaryLeftButton.text = getString(R.string.shot_print_action_share_image)
            HomeVisualIcon.buttonIcon(secondaryLeftButton, "share")
            secondaryRightButton.text = getString(R.string.share_workbench_save_gallery)
            HomeVisualIcon.buttonIcon(secondaryRightButton, "image")
        } else {
            secondaryLeftButton.text = getString(R.string.share_workbench_save_gallery)
            HomeVisualIcon.buttonIcon(secondaryLeftButton, "image")
            secondaryRightButton.text = getString(R.string.shot_share_action_copy_note)
            HomeVisualIcon.buttonIcon(secondaryRightButton, "copy")
        }

        specLabel.text = when (visualMode) {
            VisualMode.PORCELAIN -> "${getString(R.string.share_workbench_style_porcelain)} · PNG"
            VisualMode.OBSIDIAN -> "${getString(R.string.share_workbench_style_obsidian)} · PNG"
            VisualMode.THERMAL -> "${printOptions.paper.rollWidthMm}mm · ${getString(R.string.share_workbench_style_thermal)}"
        }
    }

    private fun syncCompactPriorityRow() {
        val model = currentModel
        val choices = if (model != null) availableCompactPriorities(model) else emptyList()
        val show = visualMode == VisualMode.THERMAL && printOptions.paper == ThermalPaperSpec.PAPER_58MM && choices.size >= 2
        compactPriorityRow.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val active = printOptions.compactPriority.takeIf { it in choices } ?: choices.first()
            compactPriorityValue.text = "${compactPriorityLabel(active)} ›"
            compactPriorityValue.setTextColor(style.ink)
        }
    }

    private fun availableCompactPriorities(model: ShotPrintModel): List<CompactTextPriority> = buildList {
        if (!model.beanFlavor.isNullOrBlank()) add(CompactTextPriority.BEAN_FLAVOR)
        if (!model.tastingNote.isNullOrBlank()) add(CompactTextPriority.TASTING_NOTE)
        if (!model.recipeAdvice.isNullOrBlank() || !model.recipeHeadline.isNullOrBlank()) {
            add(CompactTextPriority.RECIPE_INFO)
        }
    }

    private fun compactPriorityLabel(priority: CompactTextPriority): String = getString(
        when (priority) {
            CompactTextPriority.BEAN_FLAVOR -> R.string.shot_print_priority_flavor
            CompactTextPriority.TASTING_NOTE -> R.string.shot_print_priority_taste
            CompactTextPriority.RECIPE_INFO -> R.string.shot_print_priority_recipe
        },
    )

    private fun showCompactPriorityDialog() {
        val model = currentModel ?: return
        val choices = availableCompactPriorities(model)
        if (choices.size < 2) return
        val labels = choices.map(::compactPriorityLabel).toTypedArray()
        val selected = choices.indexOf(printOptions.compactPriority).coerceAtLeast(0)
        AppDialog.show(
            AlertDialog.Builder(this)
                .setTitle(R.string.shot_print_compact_priority)
                .setSingleChoiceItems(labels, selected) { dlg, which ->
                    choices.getOrNull(which)?.let { picked ->
                        updatePrintOptions(printOptions.copy(compactPriority = picked))
                    }
                    dlg.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create(),
        )
    }

    private fun requestBluetoothThen(action: () -> Unit) {
        if (ShotPrintTransport.hasBluetoothConnectPermission(this)) {
            action()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pendingBtActionAfterPermission = action
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_BT_PERMISSION)
        } else {
            action()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BT_PERMISSION) return
        val next = pendingBtActionAfterPermission
        pendingBtActionAfterPermission = null
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            next?.invoke()
        } else {
            showThermalStatus(getString(R.string.shot_print_bt_permission_needed))
        }
    }

    private fun showPrinterPickerDialog() {
        val result = ShotPrintTransport.listPairedPrinters(this)
        result.onFailure { err ->
            showThermalStatus(err.message ?: getString(R.string.shot_print_bt_unavailable))
            return
        }
        val devices = result.getOrThrow()
        if (devices.isEmpty()) {
            AppDialog.show(
                AlertDialog.Builder(this)
                    .setTitle(R.string.shot_print_select_printer)
                    .setMessage(R.string.shot_print_no_paired_printers)
                    .setPositiveButton(R.string.shot_print_open_bt_settings) { _, _ ->
                        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .create(),
            )
            return
        }
        val labels = devices.map { dev ->
            if (dev.likelyPrinter) "${dev.name} (${dev.address})" else "${dev.name} · ${dev.address}"
        }
        AppDialog.choices(this, getString(R.string.shot_print_select_printer), labels) { index ->
            val picked = devices.getOrNull(index) ?: return@choices
            updatePrintOptions(printOptions.copy(printerAddress = picked.address, printerName = picked.name))
            showThermalStatus(getString(R.string.shot_print_printer_selected, picked.name))
        }
    }

    private fun performBluetoothPrint() {
        if (printingInProgress) return
        val address = printOptions.printerAddress
        if (address.isNullOrBlank()) {
            showPrinterPickerDialog()
            return
        }
        val model = currentModel ?: return
        printingInProgress = true
        primaryActionButton.isEnabled = false
        val targetName = printOptions.printerName ?: address
        showThermalStatus(getString(R.string.shot_print_sending, targetName))
        val effectiveOptions = printOptions.copy(
            includeBeanFlavor = showBeanFlavor,
            includeNotes = showNotes,
            shopSignature = if (showSignature) printOptions.shopSignature else "",
        )
        Thread({
            val result = ShotPrintTransport.sendEscPosOverBluetooth(this, address, model, effectiveOptions)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                printingInProgress = false
                primaryActionButton.isEnabled = !busyAction
                result.onSuccess {
                    val done = getString(R.string.shot_print_sent_ok, targetName)
                    showThermalStatus(done)
                    Toast.makeText(this, done, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    val detail = err.localizedMessage?.takeIf(String::isNotBlank) ?: err.javaClass.simpleName
                    showThermalStatus(getString(R.string.shot_print_send_failed, detail))
                }
            }
        }, "shot-share-escpos").start()
    }

    private fun showThermalStatus(message: String) {
        thermalStatusView.text = message
        thermalStatusView.visibility = View.VISIBLE
    }

    private fun rebuildModelAndRender() {
        val entry = shotEntry ?: return
        val effectivePrintOptions = printOptions.copy(
            includeBeanFlavor = showBeanFlavor,
            includeNotes = showNotes,
            shopSignature = if (showSignature) printOptions.shopSignature else "",
        )
        val markerTimesMs = when {
            loadedStageMarkers.isNotEmpty() -> loadedStageMarkers.map { it.elapsedMs }
            CurveSequenceDocument.isSequenceId(entry.curveId) -> SequenceStageMarkers.fromPoints(loadedPoints)
            else -> emptyList()
        }
        currentModel = ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = curveTitle,
            points = loadedPoints,
            notes = notes,
            recipeSummaryHeadline = recipeHeadline,
            recipeAdvice = recipeAdvice,
            statusBadge = statusBadge,
            options = effectivePrintOptions,
            beanFlavor = beanFlavor,
            stageMarkersMs = markerTimesMs,
        )
        syncCompactPriorityRow()
        renderPreviewAsync()
    }

    private fun renderPreviewAsync() {
        val model = currentModel ?: return
        val mode = visualMode
        val cardOptions = currentCardOptions()
        val paper = printOptions.paper
        val recipeUrl = recipeShareUrl
        val gen = renderGeneration.incrementAndGet()
        Thread({
            val rendered = runCatching {
                if (mode == VisualMode.THERMAL) {
                    ShotReceiptRenderer.renderBitmap(applicationContext, model, paper, scaleFactor = 1.5f)
                } else {
                    ShotShareCardRenderer.render(applicationContext, model, cardOptions, recipeUrl)
                }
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
        }, "shot-card-preview").start()
    }

    private fun shareShotCard() {
        val model = currentModel ?: return
        if (busyAction) return
        busyAction = true
        primaryActionButton.isEnabled = false
        secondaryLeftButton.isEnabled = false
        val mode = visualMode
        val cardOptions = currentCardOptions()
        val paper = printOptions.paper
        val recipeUrl = recipeShareUrl
        Thread({
            val result = runCatching {
                val file = if (mode == VisualMode.THERMAL) {
                    val bitmap = ShotReceiptRenderer.renderBitmap(applicationContext, model, paper, scaleFactor = 2f)
                    try {
                        val slug = ShareMediaHelper.safeSlug("${model.dateLine}-${model.shotId.take(8)}", "shot")
                        ShareMediaHelper.writeCachePng(applicationContext, "openhoyi-shot-$slug-thermal.png", bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                } else {
                    ShotShareCardRenderer.writeSharedPng(applicationContext, model, cardOptions, recipeUrl)
                }
                ShareMediaHelper.fileUri(applicationContext, file)
            }
            runOnUiThread {
                busyAction = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                primaryActionButton.isEnabled = !printingInProgress
                secondaryLeftButton.isEnabled = true
                result.onSuccess { uri ->
                    (application as MobileApplication).analytics.trackShareExported(
                        contentType = "single_cup",
                        cardTheme = visualMode.key,
                        withQrCode = visualMode != VisualMode.THERMAL && currentCardOptions().includeRecipeQr,
                    )
                    startActivity(
                        ShareMediaHelper.shareFileIntent(
                            this,
                            uri,
                            "image/png",
                            getString(R.string.shot_share_title),
                            getString(R.string.shot_share_action_card),
                        ),
                    )
                }.onFailure {
                    Toast.makeText(this, R.string.shot_share_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "shot-card-share").start()
    }

    private fun saveShotCardToGallery() {
        val model = currentModel ?: return
        val mode = visualMode
        val cardOptions = currentCardOptions()
        val paper = printOptions.paper
        val recipeUrl = recipeShareUrl
        val fileName = "openhoyi-shot-${model.dateLine.replace("-", "")}-${System.currentTimeMillis() % 100000}.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Thread({
                val res = runCatching {
                    val bitmap = if (mode == VisualMode.THERMAL) {
                        ShotReceiptRenderer.renderBitmap(applicationContext, model, paper, scaleFactor = 2f)
                    } else {
                        ShotShareCardRenderer.render(applicationContext, model, cardOptions, recipeUrl)
                    }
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
                            contentType = "single_cup",
                            cardTheme = mode.key,
                            withQrCode = mode != VisualMode.THERMAL && cardOptions.includeRecipeQr,
                        )
                        Toast.makeText(this, R.string.share_workbench_saved_gallery, Toast.LENGTH_SHORT).show()
                    } else {
                        launchSafPngSave(fileName)
                    }
                }
            }, "shot-card-gallery").start()
        } else {
            launchSafPngSave(fileName)
        }
    }

    @Suppress("DEPRECATION")
    private fun launchSafPngSave(fileName: String) {
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/png")
                .putExtra(Intent.EXTRA_TITLE, fileName),
            REQUEST_SAVE_PNG_SAF,
        )
    }

    private fun copyShotNote() {
        val model = currentModel ?: return
        val text = ShotShareCardRenderer.formatShotNoteText(this, model, currentCardOptions())
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
            ClipData.newPlainText(getString(R.string.shot_share_title), text),
        )
        Toast.makeText(this, R.string.shot_share_note_copied, Toast.LENGTH_SHORT).show()
    }

    private fun showSignatureEditorDialog() {
        val input = EditText(this).apply {
            style.apply(this, TaskProductVisualStyle.body)
            hint = getString(R.string.shot_print_shop_signature_hint)
            setHintTextColor(style.muted)
            setText(printOptions.shopSignature)
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(ShotPrintPreferences.MAX_SIGNATURE_CHARS))
            setSelection(text.length)
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(4))
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.shot_share_signature_label)
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val updated = input.text?.toString()?.trim().orEmpty().take(ShotPrintPreferences.MAX_SIGNATURE_CHARS)
                printOptions = printOptions.copy(shopSignature = updated)
                printPrefs.save(printOptions)
                syncControls()
                rebuildModelAndRender()
            }
            .setNegativeButton(R.string.beans_cancel, null)
            .create()
        beanShowDialog(dialog)
    }

    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val model = currentModel ?: return
        when (requestCode) {
            REQUEST_SAVE_PNG_SAF -> {
                val mode = visualMode
                val cardOptions = currentCardOptions()
                val paper = printOptions.paper
                val recipeUrl = recipeShareUrl
                Thread({
                    val res = runCatching {
                        val bitmap = if (mode == VisualMode.THERMAL) {
                            ShotReceiptRenderer.renderBitmap(applicationContext, model, paper, scaleFactor = 2f)
                        } else {
                            ShotShareCardRenderer.render(applicationContext, model, cardOptions, recipeUrl)
                        }
                        try {
                            val out = contentResolver.openOutputStream(uri) ?: error("No image output")
                            out.use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (res.isSuccess) {
                            (application as MobileApplication).analytics.trackShareExported(
                                contentType = "single_cup",
                                cardTheme = mode.key,
                                withQrCode = mode != VisualMode.THERMAL && cardOptions.includeRecipeQr,
                            )
                        }
                        Toast.makeText(
                            this,
                            if (res.isSuccess) R.string.share_workbench_saved_gallery else R.string.shot_share_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }, "shot-card-saf").start()
            }
            REQUEST_EXPORT_CSV -> {
                val csv = ShotShareCardRenderer.formatShotCsv(loadedPoints, loadedStageMarkers)
                Thread({
                    val res = runCatching {
                        val out = contentResolver.openOutputStream(uri) ?: error("No document output")
                        out.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(
                            this,
                            if (res.isSuccess) R.string.shot_share_csv_saved else R.string.profiles_export_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }, "shot-csv-export").start()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("visualMode", visualMode.key)
        outState.putBoolean("showBeanFlavor", showBeanFlavor)
        outState.putBoolean("showNotes", showNotes)
        outState.putBoolean("showSignature", showSignature)
        outState.putBoolean("includeRecipeQr", includeRecipeQr)
        outState.putBoolean("showPressure", showPressure)
        outState.putBoolean("showWaterFlow", showWaterFlow)
        outState.putBoolean("showScaleFlow", showScaleFlow)
        outState.putBoolean("showTemperature", showTemperature)
    }

    private fun resolveRecipeShareUrl(app: MobileApplication, curveId: String): String? {
        if (ShotHistory.isPassiveCurveId(curveId)) return null
        if (CurveSequenceDocument.isSequenceId(curveId)) {
            val seq = runCatching { app.curves.find(curveId)?.sequenceDocument }.getOrNull() ?: return null
            return runCatching { CurveShareCodec.encodeShareUrl(seq) }.getOrNull()
        }
        val doc = runCatching {
            if (curveId.startsWith("draft-")) app.customCurvesResult.getOrNull()?.find(curveId)
            else app.curves.find(curveId)?.let { CustomCurveDocument.fromLibraryItem(it) }
        }.getOrNull() ?: return null
        return runCatching { CurveShareCodec.encodeShareUrl(doc) }.getOrNull()
    }

    private fun statusText(value: ShotHistory.Status) = when (value) {
        ShotHistory.Status.STARTING -> getString(R.string.extraction_state_starting)
        ShotHistory.Status.RUNNING -> getString(R.string.extraction_state_running)
        ShotHistory.Status.STOP_REQUESTED -> getString(R.string.history_status_stop_requested)
        ShotHistory.Status.ENDED -> getString(R.string.history_status_ended)
        ShotHistory.Status.UNKNOWN -> getString(R.string.extraction_state_unknown)
        ShotHistory.Status.NOT_STARTED -> getString(R.string.history_status_not_started)
    }
}
