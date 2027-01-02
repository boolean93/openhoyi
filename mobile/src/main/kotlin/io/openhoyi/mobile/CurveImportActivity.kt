package io.openhoyi.mobile

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.text.InputType
import android.widget.EditText
import android.widget.TextView
import android.widget.LinearLayout
import android.view.View
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

class CurveImportActivity : ThemedActivity() {
    companion object {
        private const val OPEN = 62
        private const val SCAN_QR = 64
        private const val PICK_IMAGE = 65
        private const val PREVIEW = 66
        private val restoreAnimationOwners = java.util.WeakHashMap<View, Any>()
    }
    private var cancelRawRestore: (() -> Unit)? = null
    private var rawRestoreCancelOwner: Any? = null
    private lateinit var text: EditText
    private lateinit var error: TextView
    private var previewButton: android.widget.Button? = null
    private var activeXBloomRequestToken: Long = 0L
    private val importFailureTracker = CurveImportFailureTracker()
    private var formScroll: android.widget.ScrollView? = null
    val productLayoutEvidence = org.json.JSONObject()
    val productRestoreEvidence = org.json.JSONObject()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val style = TaskProductFormStyle(this)
        val body = style.visual.page(this, getString(R.string.profiles_import), getString(R.string.profiles_import_hint))
        (body.tag as BeanPageRegions).header.protectPhotoSection(style.visual)
        profileStore(body) ?: return
        val host = beanWorkspace(body).apply { tag = "task-inline-form" }
        // beanInput inspects its attached ancestor chain synchronously, before
        // middle is attached to host below. Keep the inline contract here too.
        val workspace = style.visual.column("task-inline-form").apply {
            if (style.visual.studio) {
                background = style.visual.shape(style.visual.surface, outline = true, radius = 16)
                setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(16))
                keepOwnBackdropTreatment()
            }
        }
        style.visual.add(workspace, style.visual.text(getString(R.string.curve_import_input_hint), TaskProductVisualStyle.body).apply {
            protectPhotoSection(style.visual)
        })
        val qrSources = style.visual.row("product/curve-import/qr-sources").also {
            it.keepOwnBackdropTreatment()
            workspace.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        }
        val sources = style.visual.row("product/curve-import/sources").also {
            it.keepOwnBackdropTreatment()
            workspace.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }
        val editor = beanWorkspace(workspace).apply { tag = "bean-full-field" }
        text = beanInput(editor, R.string.profiles_json, editorFactory = {
            object : EditText(this) {
                override fun onKeyPreIme(keyCode: Int, event: android.view.KeyEvent): Boolean {
                    if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_DOWN)
                        cancelRawRestore?.invoke()
                    return super.onKeyPreIme(keyCode, event)
                }
            }
        }).apply {
            setHint(R.string.profiles_import_placeholder)
            style.input(this, "curve-import", "raw")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(false); minLines = 1
            gravity = android.view.Gravity.TOP
            layoutParams = android.widget.LinearLayout.LayoutParams(-1, 0, 1f)
            setText(savedInstanceState?.getString("text").orEmpty())
            keepOwnBackdropTreatment()
        }
        val dataLabel = (0 until editor.childCount).map(editor::getChildAt).filterIsInstance<TextView>().single { it.labelFor == text.id }
        style.visual.apply(dataLabel, TaskProductVisualStyle.section); dataLabel.setPadding(0, 0, 0, 0)
        editor.removeView(dataLabel)
        val format = style.visual.text(getString(R.string.profiles_compatibility), TaskProductVisualStyle.auxiliary,
            "product/curve-import/format", true)
        val dataHeader = object : LinearLayout(this) {
            init { isBaselineAligned = false; gravity = android.view.Gravity.CENTER_VERTICAL; addView(dataLabel); addView(format) }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                dataLabel.measure(natural, natural); format.measure(natural, natural)
                val inline = dataLabel.measuredWidth + format.measuredWidth + style.dp(16) <= View.MeasureSpec.getSize(widthMeasureSpec)
                orientation = if (inline) HORIZONTAL else VERTICAL
                val direction = this.layoutDirection
                (dataLabel.layoutParams as LayoutParams).apply { width = if (inline) -2 else -1; weight = 0f }
                (format.layoutParams as LayoutParams).apply {
                    width = if (inline) 0 else -1; weight = if (inline) 1f else 0f
                    marginStart = if (inline) style.dp(16) else 0; marginEnd = 0
                    topMargin = if (inline) 0 else style.dp(8); resolveLayoutDirection(direction)
                }
                format.gravity = if (inline) android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.START
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        dataHeader.protectPhotoSection(style.visual)
        editor.addView(dataHeader, 0, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(16); bottomMargin = style.dp(8) })
        error = style.error(beanError(body)).apply {
            protectPhotoSection(style.visual)
            visibility = View.GONE
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            })
        }
        HoyiUi.button(this, qrSources, getString(R.string.curve_import_scan_qr)) {
            startActivityForResult(Intent(this, CurveQrScannerActivity::class.java), SCAN_QR)
        }.apply {
            style.visual.button(this, primary = true); HomeVisualIcon.buttonIcon(this, "scan"); tag = "product/curve-import/scan-qr"
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) }
        }
        HoyiUi.button(this, qrSources, getString(R.string.curve_import_pick_image)) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK_IMAGE)
        }.apply {
            style.visual.button(this, outline = true); HomeVisualIcon.buttonIcon(this, "image"); tag = "product/curve-import/pick-image"
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) }
        }
        HoyiUi.button(this, sources, getString(R.string.curve_import_paste_short)) {
            // Clipboard is read only after this explicit user action, never on resume/start.
            val value = runCatching {
                val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                if (clip != null && clip.itemCount > 0) {
                    (0 until clip.itemCount)
                        .asSequence()
                        .mapNotNull { idx -> clip.getItemAt(idx)?.coerceToText(this)?.toString() }
                        .firstOrNull { it.isNotBlank() }
                } else null
            }.getOrNull()
            if (value == null || value.toByteArray(Charsets.UTF_8).size > CurveSequenceDocument.MAX_BYTES) error.setText(R.string.profiles_import_invalid)
            else { text.setText(value); error.text = "" }
        }.apply {
            style.visual.button(this, outline = true); HomeVisualIcon.buttonIcon(this, "copy"); tag = "product/curve-import/paste"
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) }
        }
        HoyiUi.button(this, sources, getString(R.string.curve_import_open_file_short)) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), OPEN)
        }.apply {
            style.visual.button(this, outline = true); HomeVisualIcon.buttonIcon(this, "export"); tag = "product/curve-import/open-file"
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) }
        }
        val actions = style.visual.row("product/curve-import/actions").apply { keepOwnBackdropTreatment() }
        style.visual.action(actions, getString(R.string.beans_cancel), "product/curve-import/cancel", outline = true, top = 0) { finish() }
            .layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) }
        val previewAction = style.visual.action(actions, getString(R.string.profiles_import_preview), "product/curve-import/preview",
            primary = true, top = 0) { preview(text.text.toString()) }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            isEnabled = this@CurveImportActivity.text.text.isNotEmpty()
        }
        previewButton = previewAction
        text.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) {
                activeXBloomRequestToken++
                importFailureTracker.onInputChanged(value?.toString().orEmpty())
                previewAction.setText(R.string.profiles_import_preview)
                // Only empty input is unavailable. Every nonempty value still uses the original decode on click.
                previewAction.isEnabled = !value.isNullOrEmpty()
            }
            override fun afterTextChanged(value: android.text.Editable?) = Unit
        })
        beanActions(body).addView(style.footer(style.visual.text(getString(R.string.curve_visual_import_scope),
            TaskProductVisualStyle.auxiliary, "product/curve-import/scope", true).apply {
            protectPhotoSection(style.visual)
        }, actions, "curve-import", topRule = true),
            LinearLayout.LayoutParams(-1, -2))
        // The same input and chrome stay attached in both height modes. Only this
        // middle region scrolls; the page header and confirmation footer stay fixed.
        val middle = object : android.widget.ScrollView(this) {
            private var naturalContent = false
            override fun measureChildWithMargins(child: View, parentWidthMeasureSpec: Int, widthUsed: Int,
                parentHeightMeasureSpec: Int, heightUsed: Int) {
                if (naturalContent) {
                    super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed, parentHeightMeasureSpec, heightUsed)
                    return
                }
                val params = child.layoutParams as android.view.ViewGroup.MarginLayoutParams
                val childWidth = getChildMeasureSpec(parentWidthMeasureSpec,
                    paddingLeft + paddingRight + params.leftMargin + params.rightMargin + widthUsed, params.width)
                val childHeight = (View.MeasureSpec.getSize(parentHeightMeasureSpec) - paddingTop - paddingBottom -
                    params.topMargin - params.bottomMargin - heightUsed).coerceAtLeast(0)
                child.measure(childWidth, View.MeasureSpec.makeMeasureSpec(childHeight, View.MeasureSpec.EXACTLY))
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = (View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                val available = (View.MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
                val exact = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                fun chrome(parent: LinearLayout, except: View): Int {
                    var height = parent.paddingTop + parent.paddingBottom
                    for (index in 0 until parent.childCount) {
                        val child = parent.getChildAt(index)
                        if (child !== except && child.visibility != View.GONE) {
                            child.forceLayout(); child.measure(exact, free)
                            val params = child.layoutParams as LinearLayout.LayoutParams
                            height += child.measuredHeight + params.topMargin + params.bottomMargin
                        }
                    }
                    return height
                }
                val outerChrome = chrome(workspace, editor)
                val editorChrome = chrome(editor, text)
                val fixedChrome = outerChrome + editorChrome
                val currentLayout = text.layout
                val oneLine = if (currentLayout != null && currentLayout.lineCount > 0)
                    currentLayout.getLineBottom(0) - currentLayout.getLineTop(0)
                    else text.paint.fontMetricsInt.let { it.descent - it.ascent }
                val rawMinimum = maxOf(style.dp(52), text.minimumHeight, text.minHeight,
                    oneLine + text.compoundPaddingTop + text.compoundPaddingBottom)
                val minimumContent = fixedChrome + rawMinimum
                naturalContent = minimumContent > available
                (editor.layoutParams as LinearLayout.LayoutParams).apply {
                    height = if (naturalContent) editorChrome + rawMinimum else 0
                    weight = if (naturalContent) 0f else 1f
                }
                (text.layoutParams as LinearLayout.LayoutParams).apply {
                    // Bound the editor, never UNSPEC-measure its 92-line document as the viewport.
                    height = if (naturalContent) rawMinimum else 0
                    weight = if (naturalContent) 0f else 1f
                }
                text.forceLayout(); editor.forceLayout(); workspace.forceLayout()
                productLayoutEvidence.put("availableViewportPx", available).put("fixedChromeNaturalPx", fixedChrome)
                    .put("outerChromeNaturalPx", outerChrome).put("editorChromeNaturalPx", editorChrome)
                    .put("rawMinimumPx", rawMinimum).put("minimumContentNaturalPx", minimumContent)
                    .put("naturalContentScroll", naturalContent)
                    .put("rawViewportRequestedPx", if (naturalContent) rawMinimum else (available - fixedChrome).coerceAtLeast(0))
                    .put("minimumLineSource", if (currentLayout == null) "same-Paint font metrics before first Layout" else "existing Layout first line")
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            tag = "product/curve-import/content-scroll"; isFillViewport = false
            addView(workspace, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        formScroll = middle
        host.addView(middle, LinearLayout.LayoutParams(-1, -1))
        if (savedInstanceState?.containsKey("text") == true) restoreRawState(savedInstanceState, host)
        else handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun trackImportFailureOnce(importSource: String, recipeKind: String, rawInput: String) {
        if (importFailureTracker.shouldTrackFailure(importSource, rawInput)) {
            (application as MobileApplication).analytics.trackRecipeImported(importSource, recipeKind, success = false)
        }
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        val raw = when (incoming?.action) {
            Intent.ACTION_VIEW -> incoming.dataString?.trim().orEmpty()
            Intent.ACTION_SEND -> (incoming.getStringExtra(Intent.EXTRA_TEXT)
                ?: incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())?.trim().orEmpty()
            else -> return
        }
        if (raw.isEmpty()) return
        if (raw.toByteArray(Charsets.UTF_8).size > CurveSequenceDocument.MAX_BYTES) {
            trackImportFailureOnce("paste_link", "espresso", raw)
            error.setText(R.string.profiles_import_invalid)
            return
        }
        val attempt = runCatching { CurveShareCodec.decodeAnyImportInput(raw) }
        val decoded = attempt.getOrNull()
        if (decoded != null) {
            importFailureTracker.onSuccess()
            startActivity(Intent(this, CurveImportPreviewActivity::class.java)
                .putExtra(CurveImportPreviewActivity.DOCUMENT, decoded.encodeAsJson())
                .putExtra(CurveImportPreviewActivity.IMPORT_SOURCE, "paste_link"))
            finish()
        } else {
            text.setText(raw)
            val err = attempt.exceptionOrNull()
            if (err is UnsupportedCurveShareVersionException) {
                trackImportFailureOnce("paste_link", "espresso", raw)
                showUnsupportedVersionNotice(err)
            } else if (DecentCurveImporter.looksLikeDecent(raw)) {
                importDecentDirectly(raw, finishOnSuccess = true, importSource = "paste_link")
            } else if (XBloomLinkParser.parse(raw) != null) {
                fetchAndPreviewXBloomLink(raw, finishOnSuccess = true, importSource = "paste_link")
            } else {
                trackImportFailureOnce("paste_link", "espresso", raw)
                error.setText(R.string.profiles_import_invalid)
            }
        }
    }

    private fun preview(value: String, importSource: String = "paste_link") {
        val attempt = runCatching { CurveShareCodec.decodeAnyImportInput(value) }
        val decoded = attempt.getOrNull()
        if (decoded != null) {
            importFailureTracker.onSuccess()
            error.text = ""
            startActivityForResult(
                Intent(this, CurveImportPreviewActivity::class.java)
                    .putExtra(CurveImportPreviewActivity.DOCUMENT, decoded.encodeAsJson())
                    .putExtra(CurveImportPreviewActivity.IMPORT_SOURCE, importSource),
                PREVIEW,
            )
            return
        }
        val err = attempt.exceptionOrNull()
        if (err is UnsupportedCurveShareVersionException) {
            trackImportFailureOnce(importSource, "espresso", value)
            showUnsupportedVersionNotice(err)
            return
        }
        if (DecentCurveImporter.looksLikeDecent(value)) {
            importDecentDirectly(value, finishOnSuccess = false, importSource = importSource)
            return
        }
        if (XBloomLinkParser.parse(value) != null) {
            fetchAndPreviewXBloomLink(value, importSource = importSource)
            return
        }
        trackImportFailureOnce(importSource, "espresso", value)
        error.setText(R.string.profiles_import_invalid)
    }

    private fun importDecentDirectly(
        raw: String,
        finishOnSuccess: Boolean,
        importSource: String,
    ) {
        val result = runCatching { DecentCurveImporter.import(raw) }
        result.onSuccess { imported ->
            importFailureTracker.onSuccess()
            error.text = ""
            val editorIntent = Intent(this, CurveEditorActivity::class.java)
                .putExtra(CurveEditorActivity.IMPORTED_DOCUMENT, imported.document.encode())
                .putExtra(CurveEditorActivity.DECENT_IMPORT_REPORT, imported.report.toJson().toString())
                .putExtra(CurveEditorActivity.IMPORT_SOURCE, importSource)
            if (finishOnSuccess) {
                startActivity(editorIntent)
                finish()
            } else {
                startActivityForResult(editorIntent, PREVIEW)
            }
        }.onFailure { failure ->
            trackImportFailureOnce(importSource, "espresso", raw)
            if (failure is DecentImportError) {
                error.text = DecentCurveImporter.formatErrorMessage(this, failure)
            } else {
                error.setText(R.string.decent_import_err_malformed)
            }
        }
    }

    private fun fetchAndPreviewXBloomLink(
        rawLink: String,
        finishOnSuccess: Boolean = false,
        importSource: String = "paste_link",
    ) {
        val token = ++activeXBloomRequestToken
        error.text = ""
        previewButton?.apply {
            isEnabled = false
            setText(R.string.xbloom_import_loading)
        }
        Thread({
            val result = runCatching { XBloomCurveImporter.importFromLink(rawLink) }
            runOnUiThread {
                if (isFinishing || isDestroyed || token != activeXBloomRequestToken) return@runOnUiThread
                previewButton?.apply {
                    setText(R.string.profiles_import_preview)
                    isEnabled = this@CurveImportActivity.text.text.isNotEmpty()
                }
                result.onSuccess { imported ->
                    importFailureTracker.onSuccess()
                    error.text = ""
                    val previewIntent = Intent(this, CurveImportPreviewActivity::class.java)
                        .putExtra(CurveImportPreviewActivity.DOCUMENT, imported.share.encodeAsJson())
                        .putExtra(CurveImportPreviewActivity.IMPORT_NOTICE, imported.formatImportNotice(this))
                        .putExtra(CurveImportPreviewActivity.IMPORT_SOURCE, importSource)
                    if (finishOnSuccess) {
                        startActivity(previewIntent)
                        finish()
                    } else {
                        startActivityForResult(previewIntent, PREVIEW)
                    }
                }.onFailure { failure ->
                    trackImportFailureOnce(importSource, "pour_over", rawLink)
                    if (failure is XBloomImportError) {
                        error.text = XBloomCurveImporter.formatErrorMessage(this, failure)
                    } else {
                        error.setText(R.string.xbloom_import_err_malformed)
                    }
                }
            }
        }, "xbloom-link-import").start()
    }

    override fun onDestroy() {
        activeXBloomRequestToken++
        super.onDestroy()
    }

    private fun showUnsupportedVersionNotice(err: UnsupportedCurveShareVersionException) {
        val message = getString(R.string.curve_import_version_too_new_body, err.foundVersion, err.maxSupportedVersion)
        error.text = message
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(R.string.curve_import_version_too_new_title)
            .setMessage(message)
            .setPositiveButton(R.string.curve_import_check_updates) { _, _ ->
                startActivity(Intent(this, AppSettingsActivity::class.java))
            }
            .setNegativeButton(android.R.string.ok, null)
            .create()
        beanShowDialog(dialog)
    }
    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            PREVIEW -> {
                setResult(RESULT_OK, data)
                finish()
            }
            SCAN_QR -> {
                val scanned = data?.getStringExtra(CurveQrScannerActivity.EXTRA_CURVE_TEXT)?.trim().orEmpty()
                if (scanned.isEmpty()) return
                text.setText(scanned)
                preview(scanned, importSource = "qr_scan")
            }
            PICK_IMAGE -> {
                val uri = data?.data ?: return
                error.setText(R.string.curve_import_qr_reading)
                Thread({
                    val outcome = runCatching { CurveQrDecoder.decodeUri(contentResolver, uri) }
                        .getOrDefault(QrCurveDecodeOutcome.NoQrFound)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (outcome) {
                            is QrCurveDecodeOutcome.CurveFound -> {
                                text.setText(outcome.rawLink)
                                preview(outcome.rawLink, importSource = "qr_scan")
                            }
                            is QrCurveDecodeOutcome.ExternalLinkFound -> {
                                text.setText(outcome.rawLink)
                                preview(outcome.rawLink, importSource = "qr_scan")
                            }
                            is QrCurveDecodeOutcome.UnsupportedVersion -> {
                                text.setText(outcome.rawLink)
                                (application as MobileApplication).analytics.trackRecipeImported("qr_scan", "espresso", success = false)
                                showUnsupportedVersionNotice(
                                    UnsupportedCurveShareVersionException(outcome.foundVersion, outcome.maxSupportedVersion),
                                )
                            }
                            is QrCurveDecodeOutcome.NonCurveQrFound -> {
                                (application as MobileApplication).analytics.trackRecipeImported("qr_scan", "espresso", success = false)
                                error.setText(R.string.curve_import_qr_unrecognized)
                            }
                            QrCurveDecodeOutcome.NoQrFound -> {
                                (application as MobileApplication).analytics.trackRecipeImported("qr_scan", "espresso", success = false)
                                error.setText(R.string.curve_import_qr_not_found)
                            }
                        }
                    }
                }, "curve-qr-image-import").start()
            }
            OPEN -> {
                val uri = data?.data ?: return
                Thread({
                    val result = runCatching {
                        val input = contentResolver.openInputStream(uri) ?: error("No document input")
                        val bytes = ByteArrayOutputStream()
                        input.use { stream ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                require(bytes.size() + count <= CurveSequenceDocument.MAX_BYTES)
                                bytes.write(buffer, 0, count)
                            }
                        }
                        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        result.onSuccess { text.setText(it); preview(it, importSource = "file") }.onFailure { error.setText(R.string.profiles_import_invalid) }
                    }
                }, "curve-document-import").start()
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::text.isInitialized) {
            val value = text.text.toString()
            if (value.toByteArray(Charsets.UTF_8).size <= CustomCurveDocument.MAX_BYTES) {
                if (android.os.Build.VERSION.SDK_INT >= 30) text.rootWindowInsets?.let { insets ->
                    outState.putBoolean("textImeVisible", insets.isVisible(android.view.WindowInsets.Type.ime()))
                }
                outState.putString("text", value)
                outState.putInt("textStart", text.selectionStart.coerceAtLeast(0))
                outState.putInt("textEnd", text.selectionEnd.coerceAtLeast(0))
                outState.putBoolean("textFocused", text.hasFocus())
                outState.putInt("textScrollX", text.scrollX)
                outState.putInt("textScrollY", text.scrollY)
                outState.putInt("formScrollY", formScroll?.scrollY ?: 0)
            }
        }
    }
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) cancelRawRestore?.invoke()
        return super.dispatchTouchEvent(event)
    }
    @Deprecated("Delegates unchanged Back behavior after cancelling pending restoration")
    override fun onBackPressed() {
        cancelRawRestore?.invoke()
        super.onBackPressed()
    }

    private fun restoreRawState(state: Bundle?, host: View) {
        if (state == null) return
        val field = text.takeIf { state.getBoolean("textFocused") }
        val savedIme = if (state.containsKey("textImeVisible")) state.getBoolean("textImeVisible") else null
        productRestoreEvidence.put("savedImeVisible", savedIme ?: org.json.JSONObject.NULL)
            .put("savedRawFocused", state.getBoolean("textFocused")).put("requestedIme", false)
            .put("status", "WAITING_FOR_NATIVE_WINDOW")
        val observer = host.viewTreeObserver
        val callbackRoot = window.decorView
        val callbackOwner = Any()
        restoreAnimationOwners[callbackRoot] = callbackOwner
        var pending = true
        var focusRestored = false
        var hadWindowFocus = false
        val inputMethod = this@CurveImportActivity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        var showRequested = false
        var resultCode: Int? = null
        var preDrawSequence = 0L
        var resultPreDrawSequence = -1L
        val sessionEvents = org.json.JSONArray()
        productRestoreEvidence.put("imeSessionEvents", sessionEvents)
        fun identity(value: Any?) = value?.let { System.identityHashCode(it) } ?: org.json.JSONObject.NULL
        fun tokenText(value: Any?) = value?.toString() ?: org.json.JSONObject.NULL
        fun causalIdentity(): org.json.JSONObject {
            val token = field?.windowToken
            return org.json.JSONObject().put("elapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
                .put("pid", Process.myPid()).put("tid", Process.myTid())
                .put("activityIdentity", identity(this@CurveImportActivity))
                .put("fieldIdentity", identity(field)).put("decorIdentity", identity(window.decorView))
                .put("fieldId", field?.id ?: org.json.JSONObject.NULL)
                .put("windowTokenIdentity", identity(token)).put("windowTokenText", tokenText(token))
        }
        fun sessionEvent(phase: String, active: Boolean? = null, result: Int? = null) {
            sessionEvents.put(causalIdentity().put("phase", phase).put("preDrawSequence", preDrawSequence)
                .put("callerSite", "CurveImportActivity.restoreRawState")
                .put("resultCode", result ?: org.json.JSONObject.NULL)
                .put("fieldHasFocus", field?.hasFocus() ?: false).put("windowHasFocus", this@CurveImportActivity.hasWindowFocus())
                .put("fieldAttached", field?.isAttachedToWindow ?: false)
                .put("fieldWindowTokenIdentity", field?.windowToken?.let { System.identityHashCode(it) } ?: org.json.JSONObject.NULL)
                .put("inputMethodActive", active ?: org.json.JSONObject.NULL)
                .put("imeVisible", if (android.os.Build.VERSION.SDK_INT >= 30) host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) ?: org.json.JSONObject.NULL else org.json.JSONObject.NULL)
                .put("hostHeightPx", host.height).put("hostLayoutRequested", host.isLayoutRequested))
        }
        val restoreReadiness = RawImportRestoreReadiness(savedIme == true)
        val activeImeAnimations = restoreReadiness.animations
        val animationEvents = org.json.JSONArray()
        productRestoreEvidence.put("imeAnimationEvents", animationEvents)
        lateinit var drawListener: android.view.ViewTreeObserver.OnPreDrawListener
        lateinit var committedDrawListener: android.view.ViewTreeObserver.OnDrawListener
        fun resetCandidate() = restoreReadiness.reset()
        fun nativeCandidate(): String? {
            val editor = field
            if (!restoreReadiness.ownsNativeWindow(!isDestroyed && restoreAnimationOwners[callbackRoot] === callbackOwner) ||
                !host.isAttachedToWindow || !callbackRoot.isAttachedToWindow || !hasWindowFocus() ||
                !host.isLaidOut || host.isLayoutRequested || callbackRoot.isLayoutRequested ||
                listOfNotNull(text, formScroll).any { it.isLayoutRequested } || activeImeAnimations.isNotEmpty()) return null
            val insets = callbackRoot.rootWindowInsets ?: return null
            if (editor != null && (!editor.isAttachedToWindow || !editor.hasFocus() || !editor.hasWindowFocus() ||
                    editor.windowToken == null || !restoreReadiness.connectionReady(inputMethod.isActive(editor)))) return null
            val ime = if (android.os.Build.VERSION.SDK_INT >= 30)
                insets.getInsets(android.view.WindowInsets.Type.ime()).let { listOf(it.left, it.top, it.right, it.bottom) }
                else emptyList()
            return listOf(identity(callbackRoot), identity(host.rootView), identity(editor), identity(editor?.windowToken),
                identity(callbackRoot.windowToken), callbackRoot.width, callbackRoot.height, host.width, host.height,
                text.width, text.height, text.layout?.height, formScroll?.width, formScroll?.height,
                if (android.os.Build.VERSION.SDK_INT >= 30) insets.isVisible(android.view.WindowInsets.Type.ime()) else null,
                ime).joinToString("|")
        }
        lateinit var focusListener: android.view.ViewTreeObserver.OnGlobalFocusChangeListener
        lateinit var windowListener: android.view.ViewTreeObserver.OnWindowFocusChangeListener
        lateinit var attachListener: View.OnAttachStateChangeListener
        lateinit var lifecycle: android.app.Application.ActivityLifecycleCallbacks
        lateinit var editListener: android.text.TextWatcher
        var detachCheck: Runnable? = null
        fun finish(status: String) {
            if (!pending) return
            sessionEvent(status)
            pending = false
            restoreReadiness.cancel()
            productRestoreEvidence.put("status", status).put("activeImeAnimationsAtFinish", activeImeAnimations.size)
            detachCheck?.let { window.decorView.removeCallbacks(it) }
            detachCheck = null
            if (restoreAnimationOwners[callbackRoot] === callbackOwner) {
                restoreAnimationOwners.remove(callbackRoot)
                if (android.os.Build.VERSION.SDK_INT >= 30) callbackRoot.setWindowInsetsAnimationCallback(null)
            }
            if (rawRestoreCancelOwner === callbackOwner) {
                rawRestoreCancelOwner = null
                cancelRawRestore = null
            }
            activeImeAnimations.clear()
            fun remove(from: android.view.ViewTreeObserver) {
                if (!from.isAlive) return
                from.removeOnPreDrawListener(drawListener); from.removeOnDrawListener(committedDrawListener); from.removeOnGlobalFocusChangeListener(focusListener)
                from.removeOnWindowFocusChangeListener(windowListener)
            }
            remove(observer)
            if (host.viewTreeObserver !== observer) remove(host.viewTreeObserver)
            host.removeOnAttachStateChangeListener(attachListener)
            text.removeTextChangedListener(editListener)
            this@CurveImportActivity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        }
        editListener = object : android.text.TextWatcher {
            override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) {
                if (value?.toString() != state.getString("text").orEmpty()) finish("CANCELLED_RAW_EDITED")
            }
            override fun afterTextChanged(value: android.text.Editable?) = Unit
        }
        rawRestoreCancelOwner = callbackOwner
        cancelRawRestore = { finish("CANCELLED_USER_INTERACTION") }
        committedDrawListener = android.view.ViewTreeObserver.OnDrawListener {
            if (pending) {
                val needsDraw = restoreReadiness.drawn(nativeCandidate())
                productRestoreEvidence.put("stableNativeDrawCount", restoreReadiness.drawCount)
                if (needsDraw) host.postInvalidateOnAnimation()
            }
        }
        focusListener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
            if (focusRestored && field != null && next !== field) finish("CANCELLED_FOCUS_CHANGED")
        }
        windowListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            sessionEvent(if (focused) "window_focus_gained" else "window_focus_lost")
            if (focused) { hadWindowFocus = true; host.invalidate() }
            else if (hadWindowFocus) finish("CANCELLED_WINDOW_FOCUS_LOST")
        }
        attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { sessionEvent("host_attached"); view.invalidate() }
            override fun onViewDetachedFromWindow(view: View) {
                val decor = window.decorView
                detachCheck?.let { decor.removeCallbacks(it) }
                detachCheck = Runnable {
                    detachCheck = null
                    if (!pending) return@Runnable
                    if (host.isAttachedToWindow) {
                        sessionEvent("host_reattached_after_reparent")
                        host.invalidate()
                    } else finish("CANCELLED_DETACHED")
                }
                decor.post(requireNotNull(detachCheck))
            }
        }
        lifecycle = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(owner: android.app.Activity, state: Bundle?) = Unit
            override fun onActivityStarted(owner: android.app.Activity) = Unit
            override fun onActivityResumed(owner: android.app.Activity) = Unit
            override fun onActivityPaused(owner: android.app.Activity) = Unit
            override fun onActivityStopped(owner: android.app.Activity) { if (owner === this@CurveImportActivity) finish("CANCELLED_STOPPED") }
            override fun onActivitySaveInstanceState(owner: android.app.Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(owner: android.app.Activity) { if (owner === this@CurveImportActivity) finish("CANCELLED_DESTROYED") }
        }
        drawListener = android.view.ViewTreeObserver.OnPreDrawListener {
            preDrawSequence++
            if (pending && (isDestroyed || restoreAnimationOwners[callbackRoot] !== callbackOwner))
                finish("CANCELLED_REPLACED_NATIVE_OWNER")
            val stableNativeDraws = restoreReadiness.preDraw(nativeCandidate())
            if (pending && host.isAttachedToWindow && this@CurveImportActivity.hasWindowFocus() && host.isLaidOut &&
                !host.isLayoutRequested && listOfNotNull(text, formScroll).none { it.isLayoutRequested }) {
                hadWindowFocus = true
                if (!focusRestored) {
                    if (field != null && field.isEnabled && field.isShown) {
                        focusRestored = true
                        if (!field.requestFocus()) finish("CANCELLED_FOCUS_REJECTED")
                        else {
                            field.setSelection(state.getInt("textStart").coerceIn(0, field.length()), state.getInt("textEnd").coerceIn(0, field.length()))
                        }
                    } else if (savedIme == true) finish("CANCELLED_SAVED_FOCUS_UNAVAILABLE")
                    else {
                        // Restoring a selection does not require opening or focusing the editor.
                        text.setSelection(state.getInt("textStart").coerceIn(0, text.length()), state.getInt("textEnd").coerceIn(0, text.length()))
                        focusRestored = true
                    }
                }
                if (pending && stableNativeDraws && savedIme == true && field != null && focusRestored && !showRequested) {
                    val active = inputMethod.isActive(field)
                    productRestoreEvidence.put("inputMethodActiveBeforeRequest", active)
                    if (active && field.hasFocus() && field.hasWindowFocus() && field.windowToken != null) {
                        showRequested = true
                        resetCandidate()
                        productRestoreEvidence.put("requestedIme", true).put("requestCount", 1)
                            .put("requestMethod", "InputMethodManager.showSoftInput(field,0,ResultReceiver)")
                        sessionEvent("show_request", true)
                        val receiver = object : android.os.ResultReceiver(android.os.Handler(android.os.Looper.getMainLooper())) {
                            override fun onReceiveResult(code: Int, data: android.os.Bundle?) {
                                sessionEvent("show_result_observed", result = code)
                                if (!pending) return
                                resultCode = code; resultPreDrawSequence = preDrawSequence
                                restoreReadiness.nativeResult()
                                productRestoreEvidence.put("imeResultCode", code).put("imeResultAtPreDrawSequence", resultPreDrawSequence)
                                sessionEvent("show_result", result = code)
                                if (code != android.view.inputmethod.InputMethodManager.RESULT_SHOWN &&
                                    code != android.view.inputmethod.InputMethodManager.RESULT_UNCHANGED_SHOWN) finish("IME_SHOW_RESULT_NOT_SHOWN")
                                else host.invalidate()
                            }
                        }
                        val accepted = inputMethod.showSoftInput(field, 0, receiver)
                        sessionEvent("show_returned")
                        productRestoreEvidence.put("showSoftInputReturned", accepted)
                        if (!accepted) finish("IME_SHOW_REQUEST_REJECTED")
                    }
                }
                val observedIme = if (android.os.Build.VERSION.SDK_INT >= 30)
                    host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) else null
                productRestoreEvidence.put("observedImeVisible", observedIme ?: org.json.JSONObject.NULL)
                    .put("activeImeAnimationCount", activeImeAnimations.size)
                // An inherited visible inset is not confirmation for this new editor.
                // Wait for its active native input connection, one processed show request,
                // then a later real draw after any observed animation and pending layout.
                if (pending && stableNativeDraws && activeImeAnimations.isEmpty() && (savedIme != true || (resultCode in setOf(android.view.inputmethod.InputMethodManager.RESULT_SHOWN,
                        android.view.inputmethod.InputMethodManager.RESULT_UNCHANGED_SHOWN) && preDrawSequence > resultPreDrawSequence &&
                        observedIme == true && field != null && inputMethod.isActive(field))) && !host.isLayoutRequested &&
                    listOfNotNull(text, formScroll).none { it.isLayoutRequested }) {
                    sessionEvent(if (savedIme == true) "apply_scroll_after_native_result" else "apply_scroll_without_ime_request", if (field != null) inputMethod.isActive(field) else null)
                    val layout = text.layout
                    if (layout == null) finish("UNKNOWN_RAW_LAYOUT")
                    else {
                        val contentWidth = (text.width - text.compoundPaddingLeft - text.compoundPaddingRight).coerceAtLeast(0)
                        val contentHeight = (text.height - text.compoundPaddingTop - text.compoundPaddingBottom).coerceAtLeast(0)
                        val longest = (0 until layout.lineCount).maxOfOrNull { index -> layout.getLineRight(index) - layout.getLineLeft(index) } ?: 0f
                        val maxX = (kotlin.math.ceil(longest.toDouble()).toLong() - contentWidth).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                        val maxY = (layout.height.toLong() - contentHeight).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                        text.scrollTo(state.getInt("textScrollX").coerceIn(0, maxX), state.getInt("textScrollY").coerceIn(0, maxY))
                        productRestoreEvidence.put("rawLayoutHeightPx", layout.height).put("rawContentWidthPx", contentWidth).put("rawContentHeightPx", contentHeight)
                            .put("rawRangeXPx", maxX).put("rawRangeYPx", maxY).put("rawSavedX", state.getInt("textScrollX")).put("rawSavedY", state.getInt("textScrollY"))
                            .put("rawAppliedX", text.scrollX).put("rawAppliedY", text.scrollY)
                        formScroll?.let { scroll ->
                            val viewport = (scroll.height.toLong() - scroll.paddingTop - scroll.paddingBottom).coerceAtLeast(0)
                            val range = ((scroll.getChildAt(0)?.height?.toLong() ?: 0L) - viewport).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                            scroll.scrollTo(0, state.getInt("formScrollY").coerceIn(0, range))
                            productRestoreEvidence.put("middleRangePx", range).put("middleSavedY", state.getInt("formScrollY")).put("middleAppliedY", scroll.scrollY)
                        }
                    }
                    if (pending) finish(if (savedIme == true) "RESTORED_AFTER_NATIVE_IME_RESULT_AND_LAYOUT" else "RESTORED_NATIVE_LAYOUT_WITHOUT_IME_REQUEST")
                }
            }
            true
        }
        this@CurveImportActivity.application.registerActivityLifecycleCallbacks(lifecycle)
        host.addOnAttachStateChangeListener(attachListener)
        text.addTextChangedListener(editListener)
        observer.addOnWindowFocusChangeListener(windowListener)
        observer.addOnGlobalFocusChangeListener(focusListener)
        observer.addOnPreDrawListener(drawListener)
        observer.addOnDrawListener(committedDrawListener)
        if (android.os.Build.VERSION.SDK_INT >= 30) callbackRoot.setWindowInsetsAnimationCallback(
            object : android.view.WindowInsetsAnimation.Callback(android.view.WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                private fun ime(animation: android.view.WindowInsetsAnimation) =
                    animation.typeMask and android.view.WindowInsets.Type.ime() != 0
                private fun event(phase: String) {
                    animationEvents.put(causalIdentity().put("phase", phase).put("callerSite", "CurveImportActivity.restoreRawState")
                        .put("activeImeAnimations", activeImeAnimations.size))
                }
                override fun onPrepare(animation: android.view.WindowInsetsAnimation) {
                    if (pending && restoreAnimationOwners[callbackRoot] === callbackOwner && ime(animation)) { restoreReadiness.animationPrepared(animation); event("prepare") }
                }
                override fun onStart(animation: android.view.WindowInsetsAnimation,
                    bounds: android.view.WindowInsetsAnimation.Bounds): android.view.WindowInsetsAnimation.Bounds {
                    if (pending && restoreAnimationOwners[callbackRoot] === callbackOwner && ime(animation)) { restoreReadiness.animationPrepared(animation); event("start") }
                    return bounds
                }
                override fun onProgress(insets: android.view.WindowInsets,
                    runningAnimations: MutableList<android.view.WindowInsetsAnimation>): android.view.WindowInsets {
                    if (pending && restoreAnimationOwners[callbackRoot] === callbackOwner) {
                        val running = runningAnimations.filter(::ime).toSet()
                        if (restoreReadiness.runningAnimations(running)) event("running_set_changed")
                    }
                    return insets
                }
                override fun onEnd(animation: android.view.WindowInsetsAnimation) {
                    if (pending && restoreAnimationOwners[callbackRoot] === callbackOwner && ime(animation)) {
                        restoreReadiness.animationEnded(animation); event("end")
                        // Invalidate schedules the next real draw; this callback never applies scroll.
                        host.invalidate()
                    }
                }
            })
        host.invalidate()
    }
}
