package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unified WYSIWYG 1-bit label preview & Supvan T50 Pro print workbench.
 *
 * Follows OpenHOYI's `ThemedActivity` + `TaskWorkspaceLayout` + `TaskProductVisualStyle` paradigm:
 * - Primary stage renders the exact 1-bit `MonoBitmap` (true WYSIWYG, no color antialiasing)
 *   inside [LabelPreviewView] with `keepOwnBackdropTreatment()`.
 * - All blocking errors (extraction active, cover open, paper out, overheat, low battery, disconnect)
 *   are rendered in a persistent actionable inline banner — never a transient Toast.
 * - Exits cleanly and disconnects immediately if no print job is running.
 */
class LabelPrintActivity : ThemedActivity() {
    companion object {
        const val EXTRA_MODE = "labelMode"
        const val EXTRA_BATCH_ID = "batchId"
        const val EXTRA_SHOT_ID = "shotId"
        const val EXTRA_TEMPLATE = "templateId"

        const val MODE_BEAN = "bean"
        const val MODE_SHOT = "shot"
        const val MODE_SELF_TEST = "self_test"

        private const val REQUEST_BT_PERMISSIONS = 91
        private const val REQUEST_SAVE_PNG = 92

        internal fun intentForBean(context: Context, batchId: String): Intent =
            Intent(context, LabelPrintActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_BEAN)
                .putExtra(EXTRA_BATCH_ID, batchId)
                .putExtra(EXTRA_TEMPLATE, LabelTemplateId.BEAN_JAR.key)

        internal fun intentForShot(
            context: Context,
            shotId: String,
            template: LabelTemplateId = LabelTemplateId.SHOT_MINI_RECEIPT,
        ): Intent =
            Intent(context, LabelPrintActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_SHOT)
                .putExtra(EXTRA_SHOT_ID, shotId)
                .putExtra(EXTRA_TEMPLATE, template.key)

        internal fun intentForSelfTest(context: Context): Intent =
            Intent(context, LabelPrintActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_SELF_TEST)
                .putExtra(EXTRA_TEMPLATE, LabelTemplateId.SELF_TEST.key)
    }

    private lateinit var app: MobileApplication
    private lateinit var manager: LabelPrintManager
    private lateinit var style: TaskProductVisualStyle

    private var mode: String = MODE_SELF_TEST
    private var batchId: String? = null
    private var shotId: String? = null
    private var activeTemplate: LabelTemplateId = LabelTemplateId.SELF_TEST
    private var availableTemplates: List<LabelTemplateId> = listOf(LabelTemplateId.SELF_TEST)

    private var settings: LabelPrinterSettings = LabelPrinterSettings()
    private var activeSpec: LabelPaperSpec = SupvanMediaCatalog.SPEC_40x30
    private var copies: Int = 1
    private var shopSignature: String = ""

    // Loaded domain models
    private var beanModel: BeanJarLabelModel? = null
    private var shotEntry: ShotHistory.Entry? = null
    private var shotPoints: List<ShotPoint> = emptyList()
    private var shotStageMarkers: List<ShotStageMarker> = emptyList()
    private var shotNotes: BrewJournal.Notes? = null
    private var shotBeanFlavor: String? = null
    private var shotCurveTitle: String = ""
    private var shotRecipeHeadline: String? = null
    private var shotRecipeAdvice: String? = null
    private var shotRecipeShareUrl: String? = null
    private var shotTargetTempC: Int? = null
    private var shotPreinfusionSeconds: Int? = null
    private var shotStageCount: Int? = null
    private var shotAiReviewText: String? = null

    private var currentMono: MonoBitmap? = null
    private var latestSnapshot: LabelPrinterSnapshot = LabelPrinterSnapshot()
    private var unobserveManager: (() -> Unit)? = null
    private var pendingBtAction: (() -> Unit)? = null
    private var activeDialog: AlertDialog? = null

    // UI references
    private var statusCapsule: TextView? = null
    private var previewView: LabelPreviewView? = null
    private var lowBatteryNotice: TextView? = null
    private var wideHeadNotice: TextView? = null
    private var bannerBox: LinearLayout? = null
    private var bannerText: TextView? = null
    private var bannerAction: Button? = null
    private var printButton: Button? = null
    private var printProgressBar: ProgressBar? = null
    private var progressLabel: TextView? = null
    private var templateChipContainer: LinearLayout? = null
    private var mediaModeNotice: TextView? = null
    private var paperChipScroll: HorizontalScrollView? = null
    private var paperChipContainer: LinearLayout? = null
    private var densityChipContainer: LinearLayout? = null
    private var copiesValueText: TextView? = null
    private var qrToggleLabel: TextView? = null
    private var qrToggleSwitch: HoyiSwitch? = null
    private var qrUnavailableHint: TextView? = null
    private var updatingQrSwitchProgrammatically: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as MobileApplication
        manager = app.labelPrinters
        style = TaskProductVisualStyle(this)

        settings = manager.preferences.current()
        activeSpec = settings.lastManualSpec
        shopSignature = loadSharedShopSignature()

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_SELF_TEST
        batchId = intent.getStringExtra(EXTRA_BATCH_ID)
        shotId = intent.getStringExtra(EXTRA_SHOT_ID)
        availableTemplates = when (mode) {
            MODE_BEAN -> listOf(LabelTemplateId.BEAN_JAR)
            MODE_SHOT -> listOf(LabelTemplateId.SHOT_MINI_RECEIPT, LabelTemplateId.AI_CUP_STICKER)
            else -> listOf(LabelTemplateId.SELF_TEST)
        }
        val requestedTemplate = LabelTemplateId.fromKey(
            savedInstanceState?.getString("template") ?: intent.getStringExtra(EXTRA_TEMPLATE),
        )
        activeTemplate = requestedTemplate?.takeIf { it in availableTemplates } ?: availableTemplates.first()
        copies = (savedInstanceState?.getInt("copies") ?: 1).coerceIn(1, PrintJobConfig.MAX_COPIES)

        if (savedInstanceState != null) {
            val savedW = savedInstanceState.getInt("specW", 0)
            val savedH = savedInstanceState.getInt("specH", 0)
            val savedT = savedInstanceState.getInt("specT", LabelPaperType.DIE_CUT.wireCode)
            if (savedW in LabelPaperSpec.MIN_WIDTH_MM..LabelPaperSpec.MAX_WIDTH_MM &&
                savedH in LabelPaperSpec.MIN_HEIGHT_MM..LabelPaperSpec.MAX_HEIGHT_MM
            ) {
                activeSpec = SupvanMediaCatalog.customSpec(savedW, savedH, LabelPaperType.fromWireCode(savedT))
            }
        } else if (mode == MODE_SHOT && activeTemplate == LabelTemplateId.SHOT_MINI_RECEIPT &&
            activeSpec.heightMm < 40 && !settings.isBound
        ) {
            // Default to 40x60mm preview for tall shot curve cards when no RFID roll overrides it
            activeSpec = SupvanMediaCatalog.SPEC_40x60
        }

        val body = style.page(this, getString(R.string.label_print_title))
        val header = (body.tag as BeanPageRegions).header
        header.protectPhotoSection(style)
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(6)
        if (mode == MODE_SHOT && shotId != null) {
            style.action(
                header,
                getString(R.string.label_print_switch_to_receipt),
                "product/label-print/switch-receipt",
                top = 0,
            ) {
                startActivity(ShotShareActivity.intent(this, requireNotNull(shotId), initialStyle = "thermal"))
                finish()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(12) }
                HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true)
            }
        }

        loadDomainData()
        buildWorkspace(body)
        rebuildPreview()

        unobserveManager = manager.observe { snap ->
            latestSnapshot = snap
            applyPrinterSnapshot(snap)
        }

        // Auto-connect on demand only for keep-alive printers (Supvan T50); ephemeral printers
        // (Marklife P50S) never pre-connect on preview entry to preserve exclusive Bluetooth access.
        if (manager.shouldAutoConnectOnWorkbenchEntry() &&
            !latestSnapshot.isConnected &&
            !manager.isExtractionActive() &&
            manager.missingPermissions().isEmpty()
        ) {
            manager.connectBound()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("template", activeTemplate.key)
        outState.putInt("copies", copies)
        outState.putInt("specW", activeSpec.widthMm)
        outState.putInt("specH", activeSpec.heightMm)
        outState.putInt("specT", activeSpec.type.wireCode)
    }

    override fun onDestroy() {
        unobserveManager?.invoke()
        unobserveManager = null
        activeDialog?.dismiss()
        activeDialog = null
        manager.stopDiscovery()
        if (isFinishing && !isChangingConfigurations) {
            manager.disconnectIfIdle("label_print_exit")
        }
        super.onDestroy()
    }

    private fun loadSharedShopSignature(): String {
        val raw = getSharedPreferences("shot_print_preferences", MODE_PRIVATE)
        return raw.getString("shop_signature", null)?.trim().orEmpty()
    }

    private fun loadDomainData() {
        when (mode) {
            MODE_BEAN -> loadBeanModel()
            MODE_SHOT -> loadShotModel()
            else -> Unit
        }
    }

    private fun loadBeanModel() {
        val id = batchId ?: return
        val inv = app.beanInventoryResult.getOrNull() ?: return
        val item = inv.batches().firstOrNull { it.batch.id == id } ?: return
        val bean = item.batch.bean
        val displayName = app.beanDisplayNameFor(bean.id, bean.name)
        val roastedOn = app.beanEffectiveRoastedOn(item.batch)
        val openedOn = app.beanEffectiveOpenedOn(item.batch)
        val flavor = app.beanFlavorFor(bean.id)
        val defaultDoseMg = app.lastDoseMgForBean(bean.id)
        val lastGrind = app.lastGrindForBean(bean.id)
        val curveId = app.resolvedDefaultCurveIdForBean(bean.id)
        val curveItem = curveId?.let { runCatching { app.curves.find(it) }.getOrNull() }
        val shareUrl = curveItem?.let(::encodeCurveItemShareUrl)

        beanModel = BeanJarLabelModel(
            beanName = displayName,
            roastedOn = roastedOn,
            openedOn = openedOn,
            restingDays = BeanJarLabelModel.computeRestingDays(roastedOn),
            flavorNotes = flavor,
            balanceGrams = BeanQuantity.formatGrams(item.balanceMg) + " g",
            defaultDoseGrams = defaultDoseMg?.let { BeanQuantity.formatGrams(it) + "g" },
            lastGrind = lastGrind,
            defaultCurveName = curveItem?.name,
            recipeShareUrl = shareUrl,
        )
    }

    private fun loadShotModel() {
        val id = shotId ?: return
        val permanent = app.journalResult.getOrNull()?.find(id)
        val entry = runCatching { app.history.entries.firstOrNull { it.id == id } }.getOrNull()
            ?: permanent?.observation?.historySummary()
            ?: return
        shotEntry = entry
        shotNotes = permanent?.notes?.let { n ->
            if (n.beanId != null && n.beanName != null) {
                n.copy(beanName = app.beanDisplayNameFor(n.beanId, n.beanName))
            } else n
        }
        shotBeanFlavor = app.beanFlavorFor(shotNotes?.beanId) ?: shotNotes?.beanName?.let { name ->
            app.beanInventoryResult.getOrNull()?.batches()
                ?.firstOrNull { app.beanDisplayNameFor(it.batch.bean.id, it.batch.bean.name).equals(name, ignoreCase = true) }
                ?.let { app.beanFlavorFor(it.batch.bean.id) }
        }
        shotCurveTitle = historyShotTitle(this, app, entry)
        val libraryItem = if (ShotHistory.isPassiveCurveId(entry.curveId)) null
        else runCatching { app.curves.find(entry.curveId) }.getOrNull()
        if (libraryItem != null) {
            val presentation = HomeRecipePresentation.from(libraryItem)
            shotRecipeHeadline = presentation.compact(this)
            shotTargetTempC = presentation.temperatureC
            shotStageCount = presentation.stages
            shotPreinfusionSeconds = (
                libraryItem.customDocument?.advancedProfile?.stages
                    ?.filter { it.action.isBloom }
                    ?.sumOf { it.exitValue }
                    ?.takeIf { it > 0 }
                    ?: libraryItem.customDocument?.configuration?.preinfusionSeconds
                    ?: libraryItem.factoryCurve?.preinfusionSeconds
                    ?: libraryItem.controlProfile?.parameters?.preinfusionSeconds
                )?.takeIf { it > 0 }
            shotRecipeAdvice = runCatching { CurveRecipePlan.from(libraryItem).advice }.getOrNull()
            shotRecipeShareUrl = encodeCurveItemShareUrl(libraryItem)
        }

        // Load real-time shot samples, stage markers & cached AI review asynchronously on background thread
        Thread({
            val pts = runCatching { app.samples.load(entry.id) }.getOrDefault(emptyList())
            val markers = runCatching { app.samples.loadStageMarkers(entry.id) }.getOrDefault(emptyList())
            val aiReview = runCatching { app.shotReviews.readCachedResult(entry.id) }.getOrNull()
                ?.takeIf { it.status == ShotReviewStatus.READY }
                ?.text
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                shotPoints = pts
                shotStageMarkers = markers
                shotEntry = app.recoverViewedSampleCoverage(entry, pts)
                shotAiReviewText = aiReview
                rebuildPreview()
            }
        }, "label-print-shot-loader").start()
    }

    private fun encodeCurveItemShareUrl(item: CurveLibraryItem): String? =
        CurveShareCodec.encodeShareUrl(item)

    private fun buildWorkspace(body: LinearLayout) {
        val workspace = TaskWorkspaceLayout(
            this,
            supportingWidthFraction = 0.40f,
            supportingMaxWidthDp = 440,
            boundedSecondaryViewport = false,
            unifiedPortrait = true,
        )
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        // --- Primary Stage: Status Capsule + True 1-Bit WYSIWYG Preview + Actionable Banner ---
        val previewCol = style.column("product/label-print/preview-col")
        if (workspace.portraitScroll) {
            workspace.primaryBody.addView(previewCol, LinearLayout.LayoutParams(-1, -2))
        } else {
            workspace.primaryBody.addView(
                ScrollView(this).apply {
                    tag = "product/label-print/preview-scroll"
                    addView(previewCol, LinearLayout.LayoutParams(-1, -2))
                },
                LinearLayout.LayoutParams(-1, -1),
            )
        }

        val stageCard = style.column("product/label-print/stage-card").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            keepOwnBackdropTreatment()
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(16))
        }
        previewCol.addView(stageCard, LinearLayout.LayoutParams(-1, -2))

        val capsule = style.text("", TaskProductVisualStyle.auxiliary, "product/label-print/status-capsule").apply {
            setTextColor(style.accent)
            background = style.shape(style.selected, outline = true, radius = 999)
            keepOwnBackdropTreatment()
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { onConnectOrSwitchPrinter() }
        }
        statusCapsule = capsule
        stageCard.addView(capsule, LinearLayout.LayoutParams(-1, -2))

        val lowBatt = style.text(
            getString(R.string.label_print_battery_low_warning),
            TaskProductVisualStyle.auxiliary,
            "product/label-print/low-battery",
        ).apply {
            setTextColor(getColor(R.color.mobile_danger))
            visibility = View.GONE
        }
        lowBatteryNotice = lowBatt
        style.add(stageCard, lowBatt, 8)

        val paperWell = style.column("product/label-print/paper-well").apply {
            background = style.shape(style.page, outline = true, radius = 12)
            keepOwnBackdropTreatment()
            setPadding(style.dp(14), style.dp(14), style.dp(14), style.dp(14))
            gravity = Gravity.CENTER
        }
        val preview = LabelPreviewView(this).apply {
            contentDescription = getString(R.string.label_print_preview_desc)
        }
        previewView = preview
        paperWell.addView(preview, LinearLayout.LayoutParams(-1, -2))
        stageCard.addView(paperWell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        val wideHint = style.text(
            getString(R.string.label_print_media_wide_head_hint),
            TaskProductVisualStyle.auxiliary,
            "product/label-print/wide-head-hint",
            secondary = true,
        ).apply { visibility = View.GONE }
        wideHeadNotice = wideHint
        style.add(stageCard, wideHint, 8)

        // Persistent inline status/error banner (never uses transient Toast for blocking errors)
        val banner = style.column("product/label-print/banner").apply {
            background = style.shape(style.page, outline = true, radius = 12)
            keepOwnBackdropTreatment()
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            visibility = View.GONE
        }
        val bText = style.text("", TaskProductVisualStyle.body, "product/label-print/banner-text")
        val bBtn = style.button(Button(this), outline = true).apply {
            tag = "product/label-print/banner-action"
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            visibility = View.GONE
        }
        banner.addView(bText, LinearLayout.LayoutParams(-1, -2))
        banner.addView(bBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(8) })
        bannerBox = banner
        bannerText = bText
        bannerAction = bBtn
        stageCard.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        // --- Secondary Controls ---
        val controls = workspace.secondaryBody.apply {
            tag = "product/label-print/controls"
            if (workspace.portraitScroll) setPadding(0, style.dp(12), 0, style.dp(8))
        }

        // Card 1: Primary Print & Output Actions
        val actionCard = style.column("product/label-print/action-card").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            keepOwnBackdropTreatment()
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
        }
        controls.addView(actionCard, LinearLayout.LayoutParams(-1, -2))

        val pBtn = style.action(
            actionCard,
            getString(R.string.label_print_action_print, copies),
            "product/label-print/action-print",
            primary = true,
            top = 0,
        ) {
            if (latestSnapshot.isPrinting) {
                manager.cancelActivePrint()
            } else {
                onPrintClicked()
            }
        }.apply {
            HomeVisualIcon.buttonIcon(this, "print")
        }
        printButton = pBtn

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        printProgressBar = bar
        actionCard.addView(bar, LinearLayout.LayoutParams(-1, style.dp(6)).apply { topMargin = style.dp(8) })

        val progLbl = style.text("", TaskProductVisualStyle.auxiliary, "product/label-print/progress-label", secondary = true).apply {
            visibility = View.GONE
        }
        progressLabel = progLbl
        style.add(actionCard, progLbl, 4)

        val secondaryRow = style.row("product/label-print/secondary-actions").apply {
            addView(
                style.button(Button(this@LabelPrintActivity), outline = true).apply {
                    text = getString(R.string.label_print_action_share_png)
                    tag = "product/label-print/action-share-png"
                    minHeight = style.dp(48)
                    minimumHeight = style.dp(48)
                    HomeVisualIcon.buttonIcon(this, "share")
                    setOnClickListener { shareLabelPngViaCache() }
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
            )
            addView(
                style.button(Button(this@LabelPrintActivity), outline = true).apply {
                    text = getString(R.string.ux_label_save_gallery)
                    tag = "product/label-print/action-save-gallery"
                    minHeight = style.dp(48)
                    minimumHeight = style.dp(48)
                    HomeVisualIcon.buttonIcon(this, "image")
                    setOnClickListener { saveLabelPngToGallery() }
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        actionCard.addView(secondaryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        actionCard.addView(
            style.button(Button(this@LabelPrintActivity), outline = true).apply {
                text = getString(R.string.label_print_action_connect)
                tag = "product/label-print/action-connect"
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                HomeVisualIcon.buttonIcon(this, "bluetooth")
                setOnClickListener { onConnectOrSwitchPrinter() }
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) },
        )

        // Card 2: Template Switcher (when multiple templates apply)
        if (availableTemplates.size > 1) {
            val tplCard = style.column("product/label-print/template-card").apply {
                background = style.shape(style.surface, outline = true, radius = 16)
                keepOwnBackdropTreatment()
                setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
            }
            controls.addView(tplCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            style.add(tplCard, style.text(getString(R.string.label_print_template_heading), TaskProductVisualStyle.action))
            val chipRow = style.row("product/label-print/template-chips")
            templateChipContainer = chipRow
            tplCard.addView(
                HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(chipRow, LinearLayout.LayoutParams(-2, -2))
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) },
            )
            renderTemplateChips()
        }

        // Card 3: Paper Spec + Density + Copies + Content Toggles
        val paramsCard = style.column("product/label-print/params-card").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            keepOwnBackdropTreatment()
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(12))
        }
        controls.addView(paramsCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        style.add(paramsCard, style.text(getString(R.string.label_print_media_heading), TaskProductVisualStyle.action))

        val mediaNotice = style.text("", TaskProductVisualStyle.auxiliary, "product/label-print/media-notice", secondary = true).apply {
            visibility = View.GONE
        }
        mediaModeNotice = mediaNotice
        style.add(paramsCard, mediaNotice, 4)

        val paperRow = style.row("product/label-print/paper-chips")
        paperChipContainer = paperRow
        val paperScroll = HorizontalScrollView(this).apply {
            tag = "product/label-print/paper-chips-scroll"
            isHorizontalScrollBarEnabled = false
            addView(paperRow, LinearLayout.LayoutParams(-2, -2))
        }
        paperChipScroll = paperScroll
        paramsCard.addView(
            paperScroll,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) },
        )
        renderPaperChips()

        style.divider(paramsCard, top = 8, bottom = 6)
        style.add(paramsCard, style.text(getString(R.string.label_print_density_label), TaskProductVisualStyle.body))
        val densityRow = style.row("product/label-print/density-chips")
        densityChipContainer = densityRow
        paramsCard.addView(densityRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        renderDensityChips()

        // Copies stepper row (48dp touch targets)
        style.divider(paramsCard, top = 8, bottom = 6)
        val copiesRow = style.row("product/label-print/copies-row").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
        }
        copiesRow.addView(
            style.text(getString(R.string.label_print_copies_label), TaskProductVisualStyle.body),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        val decBtn = style.button(Button(this), outline = true).apply {
            text = "−"
            contentDescription = getString(R.string.label_print_copies_dec)
            minWidth = style.dp(48); minimumWidth = style.dp(48)
            minHeight = style.dp(48); minimumHeight = style.dp(48)
            setOnClickListener {
                if (copies > 1) {
                    copies--
                    updateCopiesDisplay()
                }
            }
        }
        val countTxt = style.text(copies.toString(), TaskProductVisualStyle.section, "product/label-print/copies-value").apply {
            gravity = Gravity.CENTER
            minWidth = style.dp(40)
        }
        copiesValueText = countTxt
        val incBtn = style.button(Button(this), outline = true).apply {
            text = "+"
            contentDescription = getString(R.string.label_print_copies_inc)
            minWidth = style.dp(48); minimumWidth = style.dp(48)
            minHeight = style.dp(48); minimumHeight = style.dp(48)
            setOnClickListener {
                if (copies < PrintJobConfig.MAX_COPIES) {
                    copies++
                    updateCopiesDisplay()
                }
            }
        }
        copiesRow.addView(decBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        copiesRow.addView(countTxt, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(6); marginEnd = style.dp(6) })
        copiesRow.addView(incBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        paramsCard.addView(copiesRow, LinearLayout.LayoutParams(-1, -2))

        // Content toggle switches
        if (mode != MODE_SELF_TEST) {
            style.divider(paramsCard, top = 6, bottom = 2)
            addOptionSwitch(paramsCard, getString(R.string.label_print_toggle_flavor), settings.includeFlavor) { checked ->
                settings = settings.copy(includeFlavor = checked)
                manager.preferences.save(settings)
                rebuildPreview()
            }
            val (qrLbl, qrSw) = addOptionSwitch(paramsCard, getString(R.string.label_print_toggle_qr), settings.includeQr) { checked ->
                if (updatingQrSwitchProgrammatically) return@addOptionSwitch
                settings = settings.copy(includeQr = checked)
                manager.preferences.save(settings)
                rebuildPreview()
            }
            qrToggleLabel = qrLbl
            qrToggleSwitch = qrSw
            val qrHint = style.text(
                getString(R.string.label_print_qr_requires_larger_paper),
                TaskProductVisualStyle.auxiliary,
                "product/label-print/qr-hint",
                secondary = true,
            ).apply {
                visibility = View.GONE
            }
            qrUnavailableHint = qrHint
            style.add(paramsCard, qrHint, 0)
            if (mode == MODE_SHOT) {
                addOptionSwitch(paramsCard, getString(R.string.label_print_toggle_ai), settings.includeAiReview) { checked ->
                    settings = settings.copy(includeAiReview = checked)
                    manager.preferences.save(settings)
                    rebuildPreview()
                }
            }
            updateQrToggleState()
        }
    }

    private fun addOptionSwitch(
        parent: LinearLayout,
        label: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit,
    ): Pair<TextView, HoyiSwitch> {
        val row = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
        }
        val textView = style.text(label, TaskProductVisualStyle.body)
        val toggle = HoyiSwitch(this).apply {
            contentDescription = label
            isChecked = initial
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        row.addView(textView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        row.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        style.add(parent, row, 2)
        return textView to toggle
    }

    private fun updateQrToggleState() {
        val sw = qrToggleSwitch ?: return
        val lbl = qrToggleLabel ?: return
        val hint = qrUnavailableHint ?: return
        val supported = LabelCapabilities.supportsRecipeQr(activeSpec, activeTemplate)
        updatingQrSwitchProgrammatically = true
        try {
            sw.isEnabled = supported
            sw.alpha = if (supported) 1f else 0.45f
            sw.isChecked = if (supported) settings.includeQr else false
        } finally {
            updatingQrSwitchProgrammatically = false
        }
        lbl.setTextColor(if (supported) style.ink else style.muted)
        hint.visibility = if (supported) View.GONE else View.VISIBLE
    }

    private fun renderTemplateChips() {
        val container = templateChipContainer ?: return
        container.removeAllViews()
        availableTemplates.forEachIndexed { idx, tpl ->
            val selected = tpl == activeTemplate
            val label = when (tpl) {
                LabelTemplateId.BEAN_JAR -> getString(R.string.label_print_template_bean_jar)
                LabelTemplateId.SHOT_MINI_RECEIPT -> getString(R.string.label_print_template_shot_receipt)
                LabelTemplateId.AI_CUP_STICKER -> getString(R.string.label_print_template_ai_cup)
                LabelTemplateId.SELF_TEST -> getString(R.string.label_print_template_self_test)
            }
            val chip = style.button(Button(this), primary = selected, outline = !selected).apply {
                text = label
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener {
                    if (activeTemplate != tpl) {
                        activeTemplate = tpl
                        renderTemplateChips()
                        rebuildPreview()
                    }
                }
            }
            container.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = style.dp(8) },
            )
        }
    }

    private fun renderPaperChips() {
        val container = paperChipContainer ?: return
        container.removeAllViews()
        val rfidSpec = (latestSnapshot.detectedMedia as? DetectedMedia.RfidDetected)?.spec
        val presets = buildList {
            if (rfidSpec != null && SupvanMediaCatalog.PRESETS.none { it.widthMm == rfidSpec.widthMm && it.heightMm == rfidSpec.heightMm && it.type == rfidSpec.type }) {
                add(rfidSpec)
            }
            addAll(SupvanMediaCatalog.PRESETS)
        }
        presets.forEachIndexed { idx, spec ->
            val selected = spec.widthMm == activeSpec.widthMm && spec.heightMm == activeSpec.heightMm && spec.type == activeSpec.type
            val chipText = if (spec.type == LabelPaperType.CONTINUOUS) {
                "${spec.displaySize} ${getString(R.string.label_print_media_continuous)}"
            } else {
                spec.displaySize
            }
            val chip = style.button(Button(this), primary = selected, outline = !selected).apply {
                text = chipText
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener {
                    selectPaperSpec(spec)
                }
            }
            container.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = style.dp(8) },
            )
        }
        // Custom size button
        val customBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.label_print_media_custom)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener { showCustomSizeDialog() }
        }
        container.addView(customBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
    }

    private fun renderDensityChips() {
        val container = densityChipContainer ?: return
        container.removeAllViews()
        for (level in 1..4) {
            val selected = settings.densityPreset == level
            val chip = style.button(Button(this), primary = selected, outline = !selected).apply {
                text = LabelPrinterPresentation.densityLabel(this@LabelPrintActivity, level)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setOnClickListener {
                    settings = settings.copy(densityPreset = level)
                    manager.preferences.save(settings)
                    renderDensityChips()
                    rebuildPreview()
                }
            }
            container.addView(
                chip,
                LinearLayout.LayoutParams(0, -2, 1f).apply { if (level > 1) marginStart = style.dp(6) },
            )
        }
    }

    private fun selectPaperSpec(spec: LabelPaperSpec) {
        activeSpec = spec
        settings = settings.copy(lastManualSpec = spec)
        manager.preferences.save(settings)
        renderPaperChips()
        rebuildPreview()
        applyPrinterSnapshot(latestSnapshot)
    }

    private fun showCustomSizeDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(24), style.dp(12), style.dp(24), style.dp(4))
        }
        val widthInput = EditText(this).apply {
            id = View.generateViewId()
            style.apply(this, TaskProductVisualStyle.body)
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.label_print_media_width_hint)
            setText(activeSpec.widthMm.toString())
            background = style.shape(style.page, outline = true, radius = 10)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            minimumHeight = style.dp(48)
        }
        val widthLabel = style.text(
            getString(R.string.label_print_media_width_label),
            TaskProductVisualStyle.auxiliary,
            "product/label-print/custom-width-label",
            secondary = true,
        ).apply {
            labelFor = widthInput.id
        }
        val heightInput = EditText(this).apply {
            id = View.generateViewId()
            style.apply(this, TaskProductVisualStyle.body)
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.label_print_media_height_hint)
            setText(activeSpec.heightMm.toString())
            background = style.shape(style.page, outline = true, radius = 10)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            minimumHeight = style.dp(48)
        }
        val heightLabel = style.text(
            getString(R.string.label_print_media_height_label),
            TaskProductVisualStyle.auxiliary,
            "product/label-print/custom-height-label",
            secondary = true,
        ).apply {
            labelFor = heightInput.id
        }
        var continuous = activeSpec.type == LabelPaperType.CONTINUOUS
        val contSwitch = HoyiSwitch(this).apply {
            text = getString(R.string.label_print_media_continuous)
            isChecked = continuous
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnCheckedChangeListener { _, checked -> continuous = checked }
        }
        container.addView(widthLabel, LinearLayout.LayoutParams(-1, -2))
        container.addView(widthInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        container.addView(heightLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        container.addView(heightInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        container.addView(contSwitch, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.label_print_media_custom_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val w = widthInput.text.toString().toIntOrNull() ?: activeSpec.widthMm
                val h = heightInput.text.toString().toIntOrNull() ?: activeSpec.heightMm
                val type = if (continuous) LabelPaperType.CONTINUOUS else LabelPaperType.DIE_CUT
                selectPaperSpec(SupvanMediaCatalog.customSpec(w, h, type))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        activeDialog = AppDialog.show(dialog)
    }

    private fun updateCopiesDisplay() {
        copiesValueText?.text = copies.toString()
        updatePrimaryButtonLabel()
    }

    private fun updatePrimaryButtonLabel() {
        val btn = printButton ?: return
        btn.text = when {
            latestSnapshot.isPrinting -> getString(R.string.label_print_action_cancel)
            latestSnapshot.pendingResumeCopies > 0 ->
                getString(R.string.label_print_action_resume, latestSnapshot.pendingResumeCopies)
            else -> getString(R.string.label_print_action_print, copies)
        }
    }

    private fun rebuildPreview() {
        updateQrToggleState()
        // Slightly adjust hard binarization threshold with density preset for faithful WYSIWYG feel
        val threshold = when (settings.densityPreset) {
            1 -> 155
            2 -> 180
            3 -> 200
            else -> 215
        }
        val qrEnabledForSpec = settings.includeQr && LabelCapabilities.supportsRecipeQr(activeSpec, activeTemplate)
        val renderOpts = LabelRenderOptions(
            includeFlavor = settings.includeFlavor,
            includeQr = qrEnabledForSpec,
            includeAiReview = settings.includeAiReview,
            shopSignature = shopSignature,
            hardThreshold = threshold,
        )
        val mono: MonoBitmap = when (activeTemplate) {
            LabelTemplateId.BEAN_JAR -> {
                val model = beanModel ?: BeanJarLabelModel(beanName = getString(R.string.beans_batch_title))
                BeanJarLabelRenderer.renderToMono(this, model, activeSpec, renderOpts)
            }
            LabelTemplateId.SHOT_MINI_RECEIPT -> {
                val model = buildShotPrintModel()
                if (model != null) {
                    ShotMiniReceiptRenderer.renderToMono(
                        this,
                        ShotMiniReceiptModel(
                            shot = model,
                            recipeShareUrl = shotRecipeShareUrl,
                            targetTempC = shotTargetTempC,
                            preinfusionSeconds = shotPreinfusionSeconds,
                            stageCount = shotStageCount,
                        ),
                        activeSpec,
                        renderOpts,
                    )
                } else {
                    SelfTestLabelRenderer.renderForModel(this, currentSelfTestModelName(), activeSpec, renderOpts)
                }
            }
            LabelTemplateId.AI_CUP_STICKER -> {
                val sticker = buildAiCupStickerModel()
                if (sticker != null) {
                    AiCupStickerRenderer.renderToMono(this, sticker, activeSpec, renderOpts)
                } else {
                    SelfTestLabelRenderer.renderForModel(this, currentSelfTestModelName(), activeSpec, renderOpts)
                }
            }
            LabelTemplateId.SELF_TEST ->
                SelfTestLabelRenderer.renderForModel(this, currentSelfTestModelName(), activeSpec, renderOpts)
        }
        currentMono = mono
        previewView?.present(mono)
        wideHeadNotice?.visibility = if (activeSpec.exceedsPrintheadWidth) View.VISIBLE else View.GONE
    }

    private fun currentSelfTestModelName(): String {
        if (!settings.isBound) return getString(R.string.label_printer_settings_section)
        return LabelPrinterPresentation.displayModelName(
            context = this,
            family = settings.resolvedFamily,
            rawModelHint = latestSnapshot.deviceInfo?.modelHint ?: settings.boundModelHint,
            rawDeviceName = settings.boundName,
        )
    }

    private fun buildShotPrintModel(): ShotPrintModel? {
        val entry = shotEntry ?: return null
        val markerTimesMs = when {
            shotStageMarkers.isNotEmpty() -> shotStageMarkers.map { it.elapsedMs }
            CurveSequenceDocument.isSequenceId(entry.curveId) -> SequenceStageMarkers.fromPoints(shotPoints)
            else -> emptyList()
        }
        return ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = shotCurveTitle,
            points = shotPoints,
            notes = shotNotes,
            recipeSummaryHeadline = shotRecipeHeadline,
            recipeAdvice = shotRecipeAdvice,
            statusBadge = null,
            options = ShotPrintOptions(
                shopSignature = shopSignature,
                includeBeanFlavor = settings.includeFlavor,
                includeNotes = true,
                includeRecipeInfo = true,
            ),
            beanFlavor = shotBeanFlavor,
            stageMarkersMs = markerTimesMs,
        )
    }

    private fun buildAiCupStickerModel(): AiCupStickerModel? {
        val entry = shotEntry ?: return null
        val brewLine = LabelCapabilities.formatCupStickerBrewSpec(
            doseMg = shotNotes?.doseMg,
            yieldHundredthsGram = entry.weightHundredthsGram,
            durationSeconds = entry.timingValue,
            doseFormatter = BeanQuantity::formatGrams,
        ).ifBlank { shotCurveTitle }
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(entry.startedAtMs))
        val title = shotNotes?.beanName?.takeIf(String::isNotBlank) ?: shotCurveTitle
        return AiCupStickerModel(
            title = title,
            brewSpecLine = brewLine,
            aiReviewText = shotAiReviewText,
            tastingNoteFallback = shotNotes?.taste?.takeIf(String::isNotBlank),
            flavorNotesFallback = shotBeanFlavor,
            dateLine = dateStr,
            recipeShareUrl = shotRecipeShareUrl,
        )
    }

    private fun applyPrinterSnapshot(snap: LabelPrinterSnapshot) {
        val prevBoundFamily = settings.resolvedFamily
        val prevBound = settings.isBound
        settings = manager.preferences.current()
        val caps = LabelPrinterRegistry.capabilitiesFor(settings.resolvedFamily)
        val isEphemeralBound = settings.isBound &&
            caps.connectionPolicy == PrinterConnectionPolicy.EPHEMERAL_PER_JOB

        if (activeTemplate == LabelTemplateId.SELF_TEST &&
            (prevBound != settings.isBound || prevBoundFamily != settings.resolvedFamily)
        ) {
            rebuildPreview()
        }

        // Auto-adopt RFID detected dimensions when connected to a genuine Supvan roll and hide manual chips
        val detectedMedia = snap.detectedMedia
        paperChipScroll?.visibility =
            if (LabelCapabilities.shouldShowManualPaperPicker(detectedMedia)) View.VISIBLE else View.GONE
        if (caps.supportsRfid && detectedMedia is DetectedMedia.RfidDetected) {
            val rfidSpec = detectedMedia.spec
            if (rfidSpec.widthMm != activeSpec.widthMm || rfidSpec.heightMm != activeSpec.heightMm || rfidSpec.type != activeSpec.type) {
                activeSpec = rfidSpec
                renderPaperChips()
                rebuildPreview()
            }
            mediaModeNotice?.apply {
                text = getString(R.string.label_print_media_rfid_locked, rfidSpec.displaySize)
                setTextColor(style.accent)
                visibility = View.VISIBLE
            }
        } else if (caps.supportsRfid && detectedMedia is DetectedMedia.NoChipFallback) {
            mediaModeNotice?.apply {
                text = getString(R.string.label_print_media_no_chip_notice)
                setTextColor(style.muted)
                visibility = View.VISIBLE
            }
        } else {
            mediaModeNotice?.visibility = View.GONE
        }

        statusCapsule?.text = LabelPrinterPresentation.statusCapsuleText(this, snap, settings, activeSpec)
        lowBatteryNotice?.visibility =
            if (caps.supportsBatteryQuery && snap.status?.hasLowBatteryWarning == true) View.VISIBLE else View.GONE

        printProgressBar?.visibility = if (snap.isPrinting || snap.connectionState == LabelPrinterConnectionState.CONNECTING) {
            View.VISIBLE
        } else View.GONE

        if (isEphemeralBound) {
            progressLabel?.text = LabelPrinterPresentation.ephemeralStatusLine(this, snap)
            progressLabel?.visibility = View.VISIBLE
        } else {
            val prog = snap.progress
            if (prog != null && (snap.isPrinting || prog.phase == PrintPhase.COMPLETED || prog.phase == PrintPhase.CANCELLED)) {
                progressLabel?.text = LabelPrinterPresentation.progressText(this, prog)
                progressLabel?.visibility = View.VISIBLE
            } else {
                progressLabel?.visibility = View.GONE
            }
        }

        val err = snap.lastError
        if (err != null) {
            showBanner(
                message = LabelPrinterPresentation.errorMessage(this, err),
                isError = err !is PrinterError.Cancelled,
                actionLabel = when (err) {
                    is PrinterError.PaperOut -> if (snap.pendingResumeCopies > 0) {
                        getString(R.string.label_print_action_resume, snap.pendingResumeCopies)
                    } else getString(R.string.label_print_action_retry)
                    PrinterError.CoverOpen, PrinterError.RollNotSeated -> getString(R.string.label_print_action_retry)
                    is PrinterError.Disconnected, is PrinterError.Timeout -> getString(R.string.label_print_action_reconnect)
                    PrinterError.DeviceNotFound -> getString(R.string.label_print_action_connect)
                    else -> null
                },
                onAction = when (err) {
                    PrinterError.DeviceNotFound -> ::onConnectOrSwitchPrinter
                    is PrinterError.Disconnected, is PrinterError.Timeout -> ({ manager.connectBound() })
                    else -> ::onPrintClicked
                },
            )
        } else if (bannerBox?.tag == "error-banner") {
            bannerBox?.visibility = View.GONE
        }

        updatePrimaryButtonLabel()
    }

    private fun showBanner(
        message: String,
        isError: Boolean,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        bannerBox?.apply {
            tag = if (isError) "error-banner" else "info-banner"
            visibility = View.VISIBLE
        }
        bannerText?.apply {
            text = message
            setTextColor(if (isError) getColor(R.color.mobile_danger) else style.ink)
        }
        bannerAction?.apply {
            if (actionLabel != null && onAction != null) {
                text = actionLabel
                visibility = View.VISIBLE
                setOnClickListener { onAction() }
            } else {
                visibility = View.GONE
            }
        }
    }

    private fun requestBluetoothPermissionsThen(action: () -> Unit) {
        val missing = manager.missingPermissions()
        if (missing.isEmpty() || MockLabelPrinterSupport.mockDiscoveredPrinters().isNotEmpty()) {
            action()
            return
        }
        pendingBtAction = action
        requestPermissions(missing.toTypedArray(), REQUEST_BT_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BT_PERMISSIONS) return
        val next = pendingBtAction
        pendingBtAction = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            next?.invoke()
        } else {
            showBanner(getString(R.string.label_print_err_permission), isError = true)
        }
    }

    private fun onConnectOrSwitchPrinter() {
        if (manager.isExtractionActive()) {
            showBanner(getString(R.string.label_print_err_extraction_active), isError = true)
            return
        }
        requestBluetoothPermissionsThen {
            activeDialog?.dismiss()
            activeDialog = LabelPrinterPickerDialog.show(this, manager, style) { picked ->
                val preferred = when {
                    MockLabelPrinterSupport.isMockAddress(picked.address) -> TransportKind.MOCK
                    picked.supportsBle -> TransportKind.BLE_GATT
                    picked.supportsClassicBonded -> TransportKind.CLASSIC_RFCOMM
                    else -> TransportKind.BLE_GATT
                }
                manager.connectDevice(
                    address = picked.address,
                    displayName = picked.name,
                    modelHint = picked.modelHint,
                    preferredKind = preferred,
                    protocolId = picked.protocolId,
                )
            }
        }
    }

    private fun onPrintClicked() {
        if (manager.isExtractionActive()) {
            showBanner(getString(R.string.label_print_err_extraction_active), isError = true)
            return
        }
        if (!settings.isBound && !latestSnapshot.isConnected) {
            onConnectOrSwitchPrinter()
            return
        }
        requestBluetoothPermissionsThen {
            val mono = currentMono ?: return@requestBluetoothPermissionsThen
            val effectiveCopies = latestSnapshot.pendingResumeCopies.takeIf { it > 0 } ?: copies
            val caps = manager.boundCapabilities()
            val noChip = caps.supportsRfid && latestSnapshot.detectedMedia !is DetectedMedia.RfidDetected
            val jobConfig = PrintJobConfig(
                paperSpec = activeSpec,
                density = settings.hardwareDensity,
                copies = effectiveCopies,
                noChipPaperMode = noChip,
                horizontalOffsetDots = if (caps.supportsHorizontalOffset) settings.horizontalOffsetDots else 0,
            )
            manager.clearError()
            manager.printBitmap(mono, jobConfig)
        }
    }

    /** Share via private cache + FileProvider without writing to system gallery. */
    private fun shareLabelPngViaCache() {
        val mono = currentMono ?: return
        val key = activeTemplate.key
        Thread({
            val res = runCatching {
                val bmp = LabelCanvasSupport.monoToPreviewBitmap(mono, scale = 3)
                try {
                    val file = ShareMediaHelper.writeCachePng(applicationContext, "openhoyi-label-$key.png", bmp)
                    ShareMediaHelper.fileUri(applicationContext, file)
                } finally {
                    bmp.recycle()
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { uri ->
                    startActivity(
                        ShareMediaHelper.shareFileIntent(
                            this,
                            uri,
                            "image/png",
                            getString(R.string.label_print_title),
                            getString(R.string.label_print_action_share_png),
                        ),
                    )
                }.onFailure {
                    showBanner(getString(R.string.ux_label_share_failed), isError = true)
                }
            }
        }, "label-png-share").start()
    }

    /** Explicit manual save to system gallery (or SAF fallback on API < 29). */
    private fun saveLabelPngToGallery() {
        val mono = currentMono ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Thread({
                val saved = LabelCanvasSupport.saveMonoLabelPngToMediaStore(this, mono, activeTemplate.key)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    saved.onSuccess {
                        showBanner(getString(R.string.label_print_saved_png), isError = false)
                    }.onFailure {
                        launchSafExportFallback()
                    }
                }
            }, "label-png-save").start()
        } else {
            launchSafExportFallback()
        }
    }

    @Suppress("DEPRECATION")
    private fun launchSafExportFallback() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/png")
            .putExtra(Intent.EXTRA_TITLE, "openhoyi-label-${activeTemplate.key}.png")
        startActivityForResult(intent, REQUEST_SAVE_PNG)
    }

    @Deprecated("Platform activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SAVE_PNG || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val mono = currentMono ?: return
        Thread({
            val res = LabelCanvasSupport.writeMonoLabelPngToUri(this, uri, mono)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showBanner(
                    getString(if (res.isSuccess) R.string.label_print_saved_png else R.string.profiles_export_failed),
                    isError = res.isFailure,
                )
            }
        }, "label-png-saf-export").start()
    }
}
