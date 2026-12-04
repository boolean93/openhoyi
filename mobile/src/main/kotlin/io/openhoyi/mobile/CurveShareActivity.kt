package io.openhoyi.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.FileProvider

class CurveShareActivity : ThemedActivity() {
    companion object {
        const val CURVE_ID = "curveId"
        private const val EXPORT = 61
        private const val SAVE_CARD = 63
    }
    private var document: CustomCurveDocument? = null
    private var sequenceDocument: CurveSequenceDocument? = null
    private var exportedUri: Uri? = null
    private var sharingCard = false
    private lateinit var shareCardButton: Button
    private lateinit var shareFile: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val style = TaskProductVisualStyle(this)
        val body = style.page(this, getString(R.string.profiles_share_title), getString(R.string.profiles_text_hint))
        // One page-level 8dp gap, not the legacy header's 12dp plus another 8dp.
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
        if (doc == null && seq == null) { HoyiUi.label(this, body, getString(R.string.profiles_missing), 17); return }
        document = doc
        sequenceDocument = seq
        exportedUri = savedInstanceState?.getString("exportedUri")?.let(Uri::parse)
        val workspace = TaskWorkspaceLayout(this, supportingWidthFraction = .38f, supportingMaxWidthDp = 440, boundedSecondaryViewport = true, unifiedPortrait = true).apply {
            fillSecondaryViewport = true
            listOf(primaryBody, secondaryBody).forEach { pane ->
                pane.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
                pane.background = style.shape(style.surface, true, 16)
                pane.keepOwnBackdropTreatment()
            }
        }
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        if (seq != null) sequenceSharePreview(workspace, seq, style) else sharePreview(workspace, requireNotNull(doc))
        val actions = workspace.secondaryBody.apply { tag = "product/share/actions" }
        style.add(actions, style.text(getString(R.string.profiles_share_methods), TaskProductVisualStyle.section))
        val json = seq?.encode() ?: requireNotNull(doc).encode()
        val exportId = seq?.id ?: requireNotNull(doc).id
        val shareName = seq?.name ?: requireNotNull(doc).name

        val shareUrl = seq?.let(CurveShareCodec::encodeShareUrl)
            ?: CurveShareCodec.encodeShareUrl(requireNotNull(doc))
        shareCardButton = style.action(actions, getString(R.string.curve_share_card_action), "product/share/card", primary = true, top = 12) {
            shareRecipeCard(doc, seq, shareName)
        }
        style.action(actions, getString(R.string.curve_share_link_copy), "product/share/link", outline = true, top = 8) {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
                ClipData.newPlainText(shareName, shareUrl),
            )
            Toast.makeText(this, R.string.curve_share_link_copied, Toast.LENGTH_SHORT).show()
        }
        style.action(actions, getString(R.string.curve_share_card_save), "product/share/save-card", outline = true, top = 8) {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("image/png")
                    .putExtra(Intent.EXTRA_TITLE, "openhoyi-$exportId.png"),
                SAVE_CARD,
            )
        }
        style.divider(actions)

        val support = style.column("product/share/support")
        style.add(support, style.text(getString(R.string.curve_share_more_formats), TaskProductVisualStyle.auxiliary, secondary = true))
        style.action(support, getString(R.string.profiles_export_file), "product/share/export", top = 6) {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                .putExtra(Intent.EXTRA_TITLE, "openhoyi-$exportId.json"), EXPORT)
        }
        shareFile = style.action(support, getString(R.string.profiles_share_file), "product/share/file", outline = true, top = 6) {
            exportedUri?.let { uri ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri)
                    .apply { clipData = ClipData.newUri(contentResolver, getString(R.string.profiles_json), uri) }
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), getString(R.string.profiles_share_title)))
            }
        }.apply { isEnabled = exportedUri != null }

        listOf(
            "card" to "qr",
            "link" to "link",
            "save-card" to "image",
            "text" to "share",
            "export" to "export",
            "file" to "share",
        ).forEach { (id, glyph) ->
            val target = actions.findViewWithTag<Button>("product/share/$id")
                ?: support.findViewWithTag<Button>("product/share/$id")
            target?.let { HomeVisualIcon.buttonIcon(it, glyph) }
        }
        style.add(support, style.text(getString(R.string.profiles_export_first), TaskProductVisualStyle.auxiliary, secondary = true), 6)
        val compatText = if (seq != null) CurveSequencePresentation.decompressionNotice(this, seq) else profileExecutionSummary(requireNotNull(doc))
        style.add(support, style.text(compatText, TaskProductVisualStyle.auxiliary,
            "product/share/compatibility", true), 8)
        style.action(support, getString(R.string.ui_full_details), "product/share/details", top = 6) {
            val detailSummary = if (seq != null) CurveSequencePresentation.howItRunsLines(this, seq).joinToString("\n") else profileSummary(requireNotNull(doc))
            beanDetails(shareName, detailSummary + "\n\n" + json)
        }
        if (!workspace.portraitScroll) support.addView(android.view.View(this), LinearLayout.LayoutParams(1, 0, 1f))
        style.add(support, style.text(getString(R.string.profiles_text_hint), TaskProductVisualStyle.auxiliary,
            "product/share/privacy", true), 8)
        if (workspace.portraitScroll) actions.addView(support, LinearLayout.LayoutParams(-1, -2))
        else actions.addView(android.widget.ScrollView(this).apply {
            tag = "product/share/support-scroll"; isFillViewport = true; addView(support)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun shareRecipeCard(doc: CustomCurveDocument?, seq: CurveSequenceDocument?, shareName: String) {
        if (sharingCard) return
        sharingCard = true
        shareCardButton.isEnabled = false
        Thread({
            val result = runCatching {
                val file = if (seq != null) CurveShareCardRenderer.writeSharedPng(applicationContext, seq)
                else CurveShareCardRenderer.writeSharedPng(applicationContext, requireNotNull(doc))
                FileProvider.getUriForFile(applicationContext, "${applicationContext.packageName}.curveshare", file)
            }
            runOnUiThread {
                sharingCard = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                shareCardButton.isEnabled = true
                result.onSuccess { uri ->
                    val intent = Intent(Intent.ACTION_SEND)
                        .setType("image/png")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .apply { clipData = ClipData.newUri(contentResolver, shareName, uri) }
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(intent, getString(R.string.curve_share_card_action)))
                }.onFailure {
                    Toast.makeText(this, R.string.curve_share_card_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "curve-card-share").start()
    }

    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            EXPORT -> {
                val json = sequenceDocument?.encode() ?: document?.encode() ?: return
                Thread({
                    val result = runCatching {
                        val output = contentResolver.openOutputStream(uri) ?: error("No document output")
                        output.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (result.isSuccess) { exportedUri = uri; shareFile.isEnabled = true }
                        Toast.makeText(this, if (result.isSuccess) R.string.profiles_export_success else R.string.profiles_export_failed, Toast.LENGTH_LONG).show()
                    }
                }, "curve-document-export").start()
            }
            SAVE_CARD -> {
                val doc = document
                val seq = sequenceDocument
                if (doc == null && seq == null) return
                Thread({
                    val result = runCatching {
                        val bitmap = if (seq != null) CurveShareCardRenderer.render(applicationContext, seq)
                        else CurveShareCardRenderer.render(applicationContext, requireNotNull(doc))
                        try {
                            val output = contentResolver.openOutputStream(uri) ?: error("No image output")
                            output.use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, if (result.isSuccess) R.string.curve_share_card_saved else R.string.curve_share_card_failed, Toast.LENGTH_LONG).show()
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
    }
}

internal fun ThemedActivity.sequenceProfileDocument(id: String?): CurveSequenceDocument? {
    if (id == null || !CurveSequenceDocument.isSequenceId(id)) return null
    val app = application as MobileApplication
    return app.curves.find(id)?.sequenceDocument
}

private fun ThemedActivity.sequenceSharePreview(
    workspace: TaskWorkspaceLayout,
    seq: CurveSequenceDocument,
    style: TaskProductVisualStyle,
) {
    val content = style.column("product/share/sequence-preview")
    style.add(content, style.text(seq.name, TaskProductVisualStyle.title))
    style.add(content, style.text(CurveSequencePresentation.waveformHeadline(this, seq), TaskProductVisualStyle.auxiliary, secondary = true), 4)
    content.addView(SequenceWaveformView(this, style).apply { sequence = seq }, LinearLayout.LayoutParams(-1, style.dp(176)).apply { topMargin = style.dp(12) })
    style.add(content, style.text(CurveSequencePresentation.howItRunsLines(this, seq).joinToString("\n• ", prefix = "• "), TaskProductVisualStyle.body), 12)
    workspace.primaryBody.addView(android.widget.ScrollView(this).apply {
        isFillViewport = false
        addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
    }, LinearLayout.LayoutParams(-1, -1))
}

internal fun ThemedActivity.profileStore(body: LinearLayout): CustomCurveStore? = (application as MobileApplication).customCurvesResult.getOrNull().also {
    if (it == null) HoyiUi.label(this, HoyiUi.card(this, body), getString(R.string.profiles_unavailable), 17, true)
}
internal fun ThemedActivity.profileDocument(id: String?): CustomCurveDocument? {
    if (id == null) return null
    val app = application as MobileApplication
    if (id.startsWith("draft-")) return app.customCurvesResult.getOrThrow().find(id)
    return app.curves.find(id)?.let { CustomCurveDocument.fromLibraryItem(it) }
}
internal fun ThemedActivity.profileSummary(doc: CustomCurveDocument): String = buildString {
    val preview = CurveStageParameters.preview(doc)
    append(getString(R.string.profiles_summary, doc.temperatureC, CurveDraftNumber.format(doc.targetHundredthsGram, 2), doc.stages.size))
    if (doc.totalWaterLimitMl != null || preview.renderable)
        append('\n').append(profileWaterLimitSummary(doc))
    doc.stages.forEachIndexed { index, stage ->
        append('\n')
        append(when (preview.stages[index].unit) {
            CurveStageParameters.Unit.PRESSURE_BAR -> getString(R.string.profiles_stage_pressure_summary, index + 1,
                CurveDraftNumber.format(stage.target, 1), CurveDraftNumber.format(stage.waterTenthsMl, 1))
            CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> getString(R.string.flow_curve_stage_flow_summary, index + 1,
                CurveDraftNumber.format(stage.target, 1), CurveDraftNumber.format(stage.waterTenthsMl, 1))
            CurveStageParameters.Unit.RAW_UNKNOWN -> getString(R.string.profiles_stage_raw_summary, index + 1,
                stage.target, CurveDraftNumber.format(stage.waterTenthsMl, 1))
        })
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
    workspace.primaryBody.addView(android.widget.ScrollView(this).apply {
        tag = "profile-preview-scroll"
        addView(primary, android.widget.FrameLayout.LayoutParams(-1, -2))
    }, LinearLayout.LayoutParams(-1, -1))
    val support = workspace.secondaryBody
    HoyiUi.label(this, primary, doc.name, 20, true).apply {
        maxLines = Int.MAX_VALUE; ellipsize = null
        tag = "full-text-details"
    }
    HoyiUi.label(this, primary, profileExecutionSummary(doc), 14, true)
    val controlPreview = CurveStageParameters.preview(doc)
    if (controlPreview.renderable) {
        primary.addView(CurveStageView(this).apply {
            preview = controlPreview
            targets = if (controlPreview.hasFlow) emptyList() else doc.stages.map { it.target }
        }, LinearLayout.LayoutParams(-1, HoyiUi.dp(this, 160)))
        HoyiUi.label(this, primary, profileStageCaption(doc), 14, muted = true)
    } else {
        HoyiUi.label(this, primary, getString(R.string.flow_curve_missing_modes), 15, muted = true)
    }
    HoyiUi.label(this, support, profileSummary(doc), 15)
    HoyiUi.button(this, support, getString(R.string.ui_full_details)) { beanDetails(doc.name, profileSummary(doc) + "\n\n" + doc.encode()) }
}

internal fun ThemedActivity.profilePreviewDialog(doc: CustomCurveDocument) {
    val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; minimumHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt() }
    profileCard(content, doc)
    val dialog = android.app.AlertDialog.Builder(this).setTitle(R.string.profiles_preview).setView(content)
        .setPositiveButton(android.R.string.ok, null).create()
    dialog.setOnShowListener {
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(), (resources.displayMetrics.heightPixels * 0.78f).toInt())
    }
    beanShowDialog(dialog)
}
