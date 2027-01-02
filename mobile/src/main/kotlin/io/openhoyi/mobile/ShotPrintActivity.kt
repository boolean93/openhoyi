package io.openhoyi.mobile

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Preview & output workspace for printing an espresso extraction curve receipt card (80mm / 58mm).
 */
class ShotPrintActivity : ThemedActivity() {
    companion object {
        const val EXTRA_SHOT_ID = "shotId"
        private const val REQUEST_BT_PERMISSION = 81
        private const val REQUEST_CREATE_PNG = 82

        internal fun intent(context: Context, shotId: String): Intent =
            Intent(context, ShotPrintActivity::class.java).putExtra(EXTRA_SHOT_ID, shotId)
    }

    private lateinit var preferences: ShotPrintPreferences
    private var options: ShotPrintOptions = ShotPrintOptions()
    private var shotEntry: ShotHistory.Entry? = null
    private var curveTitle: String = ""
    private var notes: BrewJournal.Notes? = null
    private var beanFlavor: String? = null
    private var recipeHeadline: String? = null
    private var recipeAdvice: String? = null
    private var statusBadge: String? = null
    private var loadedPoints: List<ShotPoint> = emptyList()
    private var samplesLoading = true
    private var sampleReadFailed = false
    private var printingInProgress = false
    private var pendingBtActionAfterPermission: (() -> Unit)? = null

    private var receiptPreview: ShotReceiptPreviewView? = null
    private var specBadgeView: TextView? = null
    private var sampleHintView: TextView? = null
    private var signatureValueView: TextView? = null
    private var compactPriorityRow: LinearLayout? = null
    private var compactPriorityValueView: TextView? = null
    private var printerValueView: TextView? = null
    private var feedbackStatusView: TextView? = null
    private var btPrintButton: Button? = null
    private var paperChoiceView: SettingsBinaryChoice? = null
    private var activeStyle: TaskProductVisualStyle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Legacy standalone thermal receipt screen is retired: redirect directly into unified ShotShareActivity workbench.
        val redirectShotId = intent.getStringExtra(EXTRA_SHOT_ID)
        if (!redirectShotId.isNullOrBlank()) {
            startActivity(ShotShareActivity.intent(this, redirectShotId, initialStyle = "thermal"))
        }
        finish()
    }

    @Suppress("unused")
    private fun legacyOnCreateUnused(savedInstanceState: Bundle?) {
        val app = application as MobileApplication
        val rawPrefs = getSharedPreferences("shot_print_preferences", MODE_PRIVATE)
        preferences = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = rawPrefs.getString(key, null)
            override fun write(values: Map<String, String?>): Boolean {
                val editor = rawPrefs.edit()
                values.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putString(k, v) }
                return editor.commit()
            }
        })
        options = preferences.current()
        savedInstanceState?.getString("paper")?.let { savedPaper ->
            options = options.copy(paper = ThermalPaperSpec.fromKey(savedPaper))
        }

        val style = TaskProductVisualStyle(this)
        activeStyle = style
        val body = style.page(this, getString(R.string.shot_print_title))
        val header = (body.tag as BeanPageRegions).header
        header.protectPhotoSection(style)
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = style.dp(8)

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
        notes = permanent?.notes?.let { n ->
            if (n.beanId != null && n.beanName != null) n.copy(beanName = app.beanDisplayNameFor(n.beanId, n.beanName)) else n
        }
        beanFlavor = app.beanFlavorFor(notes?.beanId)
        curveTitle = historyShotTitle(this, app, entry)
        val libraryItem = if (ShotHistory.isPassiveCurveId(entry.curveId)) null else runCatching { app.curves.find(entry.curveId) }.getOrNull()
        if (libraryItem != null) {
            val presentation = HomeRecipePresentation.from(libraryItem)
            recipeHeadline = presentation.compact(this)
            recipeAdvice = runCatching { CurveRecipePlan.from(libraryItem).advice }.getOrNull()
        }
        statusBadge = if (entry.status == ShotHistory.Status.ENDED) null else statusText(entry.status)

        buildWorkspace(body, style)
        refreshModel()

        Thread({
            val result = runCatching { app.samples.load(entry.id) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                samplesLoading = false
                result.onSuccess { pts ->
                    sampleReadFailed = false
                    shotEntry = app.recoverViewedSampleCoverage(entry, pts)
                    loadedPoints = pts
                    refreshModel()
                }.onFailure {
                    sampleReadFailed = true
                    refreshModel()
                }
            }
        }, "shot-print-reader").start()
    }

    override fun onResume() {
        super.onResume()
        val entry = shotEntry ?: return
        val app = application as MobileApplication
        val latestNotes = app.journalResult.getOrNull()?.find(entry.id)?.notes?.let { n ->
            if (n.beanId != null && n.beanName != null) n.copy(beanName = app.beanDisplayNameFor(n.beanId, n.beanName)) else n
        }
        val latestFlavor = app.beanFlavorFor((latestNotes ?: notes)?.beanId)
        if (latestNotes != notes || latestFlavor != beanFlavor) {
            notes = latestNotes ?: notes
            beanFlavor = latestFlavor
            refreshModel()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("paper", options.paper.key)
    }

    private fun buildWorkspace(body: LinearLayout, style: TaskProductVisualStyle) {
        val workspace = TaskWorkspaceLayout(
            this,
            supportingWidthFraction = 0.37f,
            supportingMaxWidthDp = 420,
            boundedSecondaryViewport = false,
            unifiedPortrait = true,
        )
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        // Left / Primary: Framed receipt stage card over open backdrop
        val previewColumn = style.column("product/shot-print/preview-column")
        if (workspace.portraitScroll) {
            workspace.primaryBody.addView(previewColumn, LinearLayout.LayoutParams(-1, -2))
        } else {
            workspace.primaryBody.addView(
                ScrollView(this).apply {
                    tag = "product/shot-print/preview-scroll"
                    isFillViewport = false
                    addView(previewColumn, LinearLayout.LayoutParams(-1, -2))
                },
                LinearLayout.LayoutParams(-1, -1),
            )
        }

        val stageCard = style.column("product/shot-print/preview-stage").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            keepOwnBackdropTreatment()
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(16))
        }
        previewColumn.addView(stageCard, LinearLayout.LayoutParams(-1, -2))

        val metaBar = style.row("product/shot-print/meta-bar").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val subtitle = style.text(
            curveTitle,
            TaskProductVisualStyle.section,
            "product/shot-print/curve-title",
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val specBadge = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-print/spec-badge").apply {
            setTextColor(if (style.studio) style.ink else style.accent)
            background = style.shape(if (style.studio) style.page else style.selected, outline = true, radius = if (style.studio) 999 else 10)
            keepOwnBackdropTreatment()
            setPadding(style.dp(if (style.studio) 12 else 10), style.dp(2), style.dp(if (style.studio) 12 else 10), style.dp(2))
        }
        specBadgeView = specBadge
        metaBar.addView(subtitle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        metaBar.addView(specBadge, LinearLayout.LayoutParams(-2, -2))
        style.add(stageCard, metaBar)

        val paperWell = style.column("product/shot-print/paper-well").apply {
            background = style.shape(style.page, outline = true, radius = 12)
            keepOwnBackdropTreatment()
            setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        }
        val previewCard = ShotReceiptPreviewView(this).apply {
            paper = options.paper
            contentDescription = getString(R.string.shot_print_preview_desc)
        }
        receiptPreview = previewCard
        paperWell.addView(previewCard, LinearLayout.LayoutParams(-1, -2))
        stageCard.addView(paperWell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        val sampleHint = style.text(
            "",
            TaskProductVisualStyle.auxiliary,
            "product/shot-print/hint",
            secondary = true,
        ).apply {
            visibility = View.GONE
        }
        sampleHintView = sampleHint
        style.add(stageCard, sampleHint, 8)

        // Right / Secondary: Action-first card + calm options card separated by open backdrop
        val controls = workspace.secondaryBody.apply {
            tag = "product/shot-print/controls"
            if (workspace.portraitScroll) {
                setPadding(0, style.dp(12), 0, style.dp(8))
            }
        }

        // Card 1: Print & Share (primary workflow at top)
        val outputCard = style.column("product/shot-print/output-card").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            keepOwnBackdropTreatment()
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(14))
        }
        controls.addView(outputCard, LinearLayout.LayoutParams(-1, -2))

        style.add(outputCard, style.text(getString(R.string.shot_print_output_heading), TaskProductVisualStyle.action))

        val printerVal = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-print/printer-value").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
        }
        printerValueView = printerVal
        val printerRow = buildInteractiveValueRow(
            style = style,
            label = getString(R.string.shot_print_bt_device_label),
            valueView = printerVal,
            rowTag = "product/shot-print/select-printer",
        ) {
            requestBluetoothThen(::showPrinterPickerDialog)
        }
        style.add(outputCard, printerRow, 4)

        val btBtn = style.action(
            outputCard,
            getString(R.string.shot_print_action_bluetooth),
            "product/shot-print/action-bluetooth",
            primary = true,
            top = 8,
        ) {
            requestBluetoothThen(::performBluetoothPrint)
        }.apply {
            HomeVisualIcon.buttonIcon(this, "print")
        }
        btPrintButton = btBtn

        val secondaryActions = EqualPairButtonRow(this, style.dp(8)).apply {
            tag = "product/shot-print/secondary-actions"
            addView(style.button(Button(this@ShotPrintActivity), outline = true).apply {
                text = getString(R.string.shot_print_action_share_image)
                tag = "product/shot-print/action-share"
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                HomeVisualIcon.buttonIcon(this, "share")
                setOnClickListener { shareReceiptImage() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(style.button(Button(this@ShotPrintActivity), outline = true).apply {
                text = getString(R.string.shot_print_action_system_pdf)
                tag = "product/shot-print/action-system"
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                HomeVisualIcon.buttonIcon(this, "export")
                setOnClickListener {
                    val current = receiptPreview?.model ?: return@setOnClickListener
                    if (!ShotPrintTransport.startSystemPrint(this@ShotPrintActivity, current, options.paper)) {
                        showStatus(getString(R.string.shot_print_system_unavailable))
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        outputCard.addView(secondaryActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })

        shotEntry?.let { entry ->
            style.action(
                outputCard,
                getString(R.string.label_print_switch_to_label),
                "product/shot-print/switch-label-printer",
                outline = true,
                top = 8,
            ) {
                startActivity(LabelPrintActivity.intentForShot(this, entry.id))
            }.apply {
                HomeVisualIcon.buttonIcon(this, "print")
            }
        }

        val statusLabel = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-print/status", secondary = true).apply {
            visibility = View.GONE
        }
        feedbackStatusView = statusLabel
        style.add(outputCard, statusLabel, 10)

        // Card 2: Ticket format & content preferences
        val formatCard = style.column("product/shot-print/format-card").apply {
            background = style.shape(style.surface, outline = true, radius = 16)
            keepOwnBackdropTreatment()
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12))
        }
        controls.addView(formatCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        style.add(formatCard, style.text(getString(R.string.shot_print_format_heading), TaskProductVisualStyle.action))

        val paperRow = style.row("product/shot-print/paper-row").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val paperLabel = style.text(getString(R.string.shot_print_paper_width), TaskProductVisualStyle.body)
        val paperChoice = SettingsBinaryChoice(
            this,
            style,
            getString(R.string.shot_print_paper_80),
            getString(R.string.shot_print_paper_58),
        ) { select58 ->
            val next = if (select58) ThermalPaperSpec.PAPER_58MM else ThermalPaperSpec.PAPER_80MM
            updateOptions(options.copy(paper = next))
        }.apply {
            tag = "product/shot-print/paper-choice"
            present(options.paper == ThermalPaperSpec.PAPER_58MM)
        }
        paperChoiceView = paperChoice
        paperRow.addView(paperLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        paperRow.addView(paperChoice, LinearLayout.LayoutParams(-2, -2))
        style.add(formatCard, paperRow, 6)

        style.divider(formatCard, top = 8, bottom = 2)

        val sigVal = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-print/signature-value").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
        }
        signatureValueView = sigVal
        val sigRow = buildInteractiveValueRow(
            style = style,
            label = getString(R.string.shot_print_shop_signature),
            valueView = sigVal,
            rowTag = "product/shot-print/edit-signature",
        ) {
            showSignatureDialog(style)
        }
        style.add(formatCard, sigRow, 0)

        style.divider(formatCard, top = 2, bottom = 4)
        addSwitchRow(
            parent = formatCard,
            style = style,
            label = getString(R.string.shot_print_include_bean_flavor),
            tag = "product/shot-print/toggle-bean-flavor",
            initial = options.includeBeanFlavor,
        ) { checked -> updateOptions(options.copy(includeBeanFlavor = checked)) }

        addSwitchRow(
            parent = formatCard,
            style = style,
            label = getString(R.string.shot_print_include_notes),
            tag = "product/shot-print/toggle-notes",
            initial = options.includeNotes,
        ) { checked -> updateOptions(options.copy(includeNotes = checked)) }

        addSwitchRow(
            parent = formatCard,
            style = style,
            label = getString(R.string.shot_print_include_recipe),
            tag = "product/shot-print/toggle-recipe",
            initial = options.includeRecipeInfo,
        ) { checked -> updateOptions(options.copy(includeRecipeInfo = checked)) }

        val priorityVal = style.text("", TaskProductVisualStyle.auxiliary, "product/shot-print/compact-priority-value").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
        }
        compactPriorityValueView = priorityVal
        val priorityRow = buildInteractiveValueRow(
            style = style,
            label = getString(R.string.shot_print_compact_priority),
            valueView = priorityVal,
            rowTag = "product/shot-print/compact-priority",
        ) {
            showCompactPriorityDialog()
        }.apply {
            visibility = View.GONE
        }
        compactPriorityRow = priorityRow
        style.add(formatCard, priorityRow, 0)

        addSwitchRow(
            parent = formatCard,
            style = style,
            label = getString(R.string.shot_print_auto_cut),
            tag = "product/shot-print/toggle-cut",
            initial = options.autoCut,
        ) { checked -> updateOptions(options.copy(autoCut = checked)) }
    }

    private fun buildInteractiveValueRow(
        style: TaskProductVisualStyle,
        label: String,
        valueView: TextView,
        rowTag: String,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = style.row(rowTag).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                style.shape(Color.WHITE, outline = false, radius = 10),
            )
            setPadding(style.dp(4), style.dp(6), style.dp(2), style.dp(6))
            setOnClickListener { onClick() }
        }
        val labelView = style.text(label, TaskProductVisualStyle.body)
        val chevron = ImageView(this).apply {
            setImageDrawable(HomeVisualIcon.drawable(this@ShotPrintActivity, "chevron", style.muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(labelView, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(12) })
        row.addView(valueView, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(chevron, LinearLayout.LayoutParams(style.dp(18), style.dp(18)).apply { marginStart = style.dp(4) })
        return row
    }

    private fun addSwitchRow(
        parent: LinearLayout,
        style: TaskProductVisualStyle,
        label: String,
        tag: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit,
    ) {
        val row = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(48)
        }
        val text = style.text(label, TaskProductVisualStyle.body)
        val toggle = HoyiSwitch(this).apply {
            this.tag = tag
            contentDescription = label
            isChecked = initial
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        row.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        style.add(parent, row, 2)
    }

    private fun updateOptions(next: ShotPrintOptions) {
        options = next
        preferences.save(next)
        paperChoiceView?.present(next.paper == ThermalPaperSpec.PAPER_58MM)
        refreshModel()
    }

    private fun refreshModel() {
        val entry = shotEntry ?: return
        val style = activeStyle
        val model = ShotPrintReceiptBuilder.build(
            entry = entry,
            curveTitle = curveTitle,
            points = loadedPoints,
            notes = notes,
            recipeSummaryHeadline = recipeHeadline,
            recipeAdvice = recipeAdvice,
            statusBadge = statusBadge,
            options = options,
            beanFlavor = beanFlavor,
        )
        receiptPreview?.paper = options.paper
        receiptPreview?.model = model
        val availableCompactOptions = availableCompactPriorities(model)
        val showCompactPriority = options.paper == ThermalPaperSpec.PAPER_58MM && availableCompactOptions.size >= 2
        compactPriorityRow?.visibility = if (showCompactPriority) View.VISIBLE else View.GONE
        if (showCompactPriority) {
            val activePriority = options.compactPriority.takeIf { it in availableCompactOptions }
                ?: availableCompactOptions.first()
            compactPriorityValueView?.apply {
                text = compactPriorityLabel(activePriority)
                if (style != null) setTextColor(style.ink)
            }
        }
        specBadgeView?.text = getString(
            if (options.paper == ThermalPaperSpec.PAPER_58MM) R.string.shot_print_paper_58
            else R.string.shot_print_paper_80
        )
        val hasSignature = options.shopSignature.isNotBlank()
        signatureValueView?.apply {
            text = if (hasSignature) options.shopSignature else getString(R.string.shot_print_shop_signature_empty)
            if (style != null) setTextColor(if (hasSignature) style.ink else style.muted)
        }
        val hasPrinter = !options.printerName.isNullOrBlank()
        printerValueView?.apply {
            text = options.printerName ?: getString(R.string.shot_print_printer_none)
            if (style != null) setTextColor(if (hasPrinter) style.accent else style.muted)
        }
        sampleHintView?.apply {
            when {
                sampleReadFailed -> {
                    text = getString(R.string.history_samples_failed)
                    visibility = View.VISIBLE
                }
                !samplesLoading && loadedPoints.isEmpty() -> {
                    text = getString(R.string.history_no_samples)
                    visibility = View.VISIBLE
                }
                else -> {
                    visibility = View.GONE
                }
            }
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
        val model = receiptPreview?.model ?: return
        val choices = availableCompactPriorities(model)
        if (choices.size < 2) return
        val labels = choices.map(::compactPriorityLabel).toTypedArray()
        val selected = choices.indexOf(options.compactPriority).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.shot_print_compact_priority)
            .setSingleChoiceItems(labels, selected) { dlg, which ->
                choices.getOrNull(which)?.let { picked ->
                    updateOptions(options.copy(compactPriority = picked))
                }
                dlg.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        AppDialog.show(dialog)
    }

    private fun showSignatureDialog(style: TaskProductVisualStyle) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(24), style.dp(12), style.dp(24), style.dp(4))
        }
        val input = EditText(this).apply {
            style.apply(this, TaskProductVisualStyle.body)
            setText(options.shopSignature)
            setSelection(text.length)
            hint = getString(R.string.shot_print_shop_signature_hint)
            filters = arrayOf(InputFilter.LengthFilter(ShotPrintPreferences.MAX_SIGNATURE_CHARS))
            setSingleLine(true)
            background = style.shape(style.page, outline = true, radius = 10)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        }
        container.addView(input, LinearLayout.LayoutParams(-1, -2))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.shot_print_shop_signature)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                updateOptions(options.copy(shopSignature = input.text?.toString().orEmpty()))
            }
            .setNeutralButton(R.string.shot_print_clear_signature) { _, _ ->
                updateOptions(options.copy(shopSignature = ""))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        AppDialog.show(dialog)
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
            showStatus(getString(R.string.shot_print_bt_permission_needed))
        }
    }

    private fun showPrinterPickerDialog() {
        val result = ShotPrintTransport.listPairedPrinters(this)
        result.onFailure { err ->
            showStatus(err.message ?: getString(R.string.shot_print_bt_unavailable))
            return
        }
        val devices = result.getOrThrow()
        if (devices.isEmpty()) {
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.shot_print_select_printer)
                .setMessage(R.string.shot_print_no_paired_printers)
                .setPositiveButton(R.string.shot_print_open_bt_settings) { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            AppDialog.show(dialog)
            return
        }
        val labels = devices.map { dev ->
            if (dev.likelyPrinter) "${dev.name} (${dev.address})" else "${dev.name} · ${dev.address}"
        }
        AppDialog.choices(this, getString(R.string.shot_print_select_printer), labels) { index ->
            val picked = devices.getOrNull(index) ?: return@choices
            updateOptions(options.copy(printerAddress = picked.address, printerName = picked.name))
            showStatus(getString(R.string.shot_print_printer_selected, picked.name))
        }
    }

    private fun performBluetoothPrint() {
        if (printingInProgress) return
        val address = options.printerAddress
        if (address.isNullOrBlank()) {
            showPrinterPickerDialog()
            return
        }
        val currentModel = receiptPreview?.model ?: return
        printingInProgress = true
        btPrintButton?.isEnabled = false
        val targetName = options.printerName ?: address
        showStatus(getString(R.string.shot_print_sending, targetName))

        Thread({
            val result = ShotPrintTransport.sendEscPosOverBluetooth(this, address, currentModel, options)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                printingInProgress = false
                btPrintButton?.isEnabled = true
                result.onSuccess {
                    val done = getString(R.string.shot_print_sent_ok, targetName)
                    showStatus(done)
                    Toast.makeText(this, done, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    val detail = err.localizedMessage?.takeIf(String::isNotBlank) ?: err.javaClass.simpleName
                    showStatus(getString(R.string.shot_print_send_failed, detail))
                }
            }
        }, "shot-print-escpos").start()
    }

    private fun shareReceiptImage() {
        val currentModel = receiptPreview?.model ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Thread({
                val saved = ShotPrintTransport.saveReceiptPngToMediaStore(this, currentModel, options.paper)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    saved.onSuccess { uri ->
                        showStatus(getString(R.string.shot_print_saved_gallery))
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newUri(contentResolver, getString(R.string.shot_print_title), uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(send, getString(R.string.shot_print_action_share_image)))
                    }.onFailure {
                        requestDocumentExportFallback(currentModel)
                    }
                }
            }, "shot-print-share").start()
        } else {
            requestDocumentExportFallback(currentModel)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestDocumentExportFallback(model: ShotPrintModel) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/png")
            .putExtra(Intent.EXTRA_TITLE, "openhoyi-shot-${model.dateLine}.png")
        startActivityForResult(intent, REQUEST_CREATE_PNG)
    }

    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CREATE_PNG || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val currentModel = receiptPreview?.model ?: return
        Thread({
            val res = ShotPrintTransport.writeReceiptPngToUri(this, uri, currentModel, options.paper)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (res.isSuccess) {
                    showStatus(getString(R.string.shot_print_saved_gallery))
                } else {
                    showStatus(getString(R.string.profiles_export_failed))
                }
            }
        }, "shot-print-doc-export").start()
    }

    private fun showStatus(message: String) {
        feedbackStatusView?.apply {
            text = message
            visibility = View.VISIBLE
        }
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

/** Places two secondary buttons side-by-side with equal widths when both fit, or stacks vertically on narrow screens. */
private class EqualPairButtonRow(context: Context, private val gap: Int) : LinearLayout(context) {
    init {
        isBaselineAligned = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val buttons = List(childCount, ::getChildAt).filter { it.visibility != GONE }
        val maxNatural = buttons.maxOfOrNull { btn ->
            btn.measure(free, free)
            btn.measuredWidth
        } ?: 0
        val required = maxNatural * buttons.size + gap * (buttons.size - 1).coerceAtLeast(0)
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            required
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val inline = required <= available && buttons.isNotEmpty()
        orientation = if (inline) HORIZONTAL else VERTICAL
        val eachWidth = if (inline) (available - gap * (buttons.size - 1).coerceAtLeast(0)) / buttons.size else available
        val exact = MeasureSpec.makeMeasureSpec(eachWidth.coerceAtLeast(0), MeasureSpec.EXACTLY)
        val buttonHeight = buttons.maxOfOrNull { btn ->
            btn.measure(exact, free)
            btn.measuredHeight
        } ?: 0
        buttons.forEachIndexed { index, btn ->
            (btn.layoutParams as LayoutParams).apply {
                width = eachWidth
                height = buttonHeight
                weight = 0f
                marginStart = if (inline && index > 0) gap else 0
                topMargin = if (!inline && index > 0) gap else 0
                resolveLayoutDirection(this@EqualPairButtonRow.layoutDirection)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
