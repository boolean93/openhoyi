package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.LinearLayout
import android.widget.ScrollView
import android.view.View
import android.view.Gravity
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import io.openhoyi.bean.InventoryEventKind
import java.util.UUID

/** Explicit human bean/dose intent. This screen never starts extraction or writes a device command. */
class BeanPreparationActivity : ScaleOwnerActivity() {
    companion object {
        private const val CAPTURE = 63
        const val EXTRA_BATCH_ID = "prepareBeanBatchId"
        const val EXTRA_LAUNCH_EXTRACTION = "launchExtraction"
        const val EXTRA_CURVE_ID = "prepareCurveId"
        const val EXTRA_PRECHECK_SET_DEFAULT = "precheckSetDefault"
        const val RESULT_START_CURVE_ID = "resultStartCurveId"
    }
    private var nextEventId = UUID.randomUUID().toString()
    private var draftBatchId: String? = null
    private var draftAmount = ""
    private var draftCurveId: String? = null
    private var launchExtraction = false
    private var precheckSetDefault = false
    private var setAsDefaultChecked = false
    private var setAsDefaultTouched = false
    private var showHiddenBatches = false
    private var editingDeferred = false
    private var amountAutoFilledForBatch: String? = null
    private var amount: EditText? = null
    private var capture: Button? = null
    private var studioCaptureStyle: Boolean = false
    private var scaleGuard: TextView? = null
    private var error: TextView? = null
    private var errorResource: Int? = null
    private var dialog: AlertDialog? = null
    private var preheatChip: StudioPreheatChipView? = null
    private var newSelection = false
    val productLayoutEvidence = org.json.JSONObject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nextEventId = savedInstanceState?.getString("nextEventId") ?: nextEventId
        draftBatchId = savedInstanceState?.getString("draftBatchId") ?: intent.getStringExtra(EXTRA_BATCH_ID)
        draftAmount = savedInstanceState?.getString("draftAmount").orEmpty()
        launchExtraction = savedInstanceState?.getBoolean("launchExtraction")
            ?: intent.getBooleanExtra(EXTRA_LAUNCH_EXTRACTION, false)
        precheckSetDefault = savedInstanceState?.getBoolean("precheckSetDefault")
            ?: intent.getBooleanExtra(EXTRA_PRECHECK_SET_DEFAULT, false)
        setAsDefaultChecked = savedInstanceState?.getBoolean("setAsDefaultChecked") ?: precheckSetDefault
        setAsDefaultTouched = savedInstanceState?.getBoolean("setAsDefaultTouched") ?: false
        draftCurveId = savedInstanceState?.getString("draftCurveId") ?: intent.getStringExtra(EXTRA_CURVE_ID)
        showHiddenBatches = savedInstanceState?.getBoolean("showHiddenBatches") ?: false
        editingDeferred = savedInstanceState?.getBoolean("editingDeferred") ?: false
        amountAutoFilledForBatch = savedInstanceState?.getString("amountAutoFilledForBatch")
        errorResource = savedInstanceState?.getInt("errorResource", 0)?.takeIf { it != 0 }
        renderPreparation()
    }
    override fun onStart() { super.onStart(); rememberDraft(); renderPreparation() }
    override fun onDestroy() { preheatChip?.dismissPopover(); preheatChip = null; dialog?.dismiss(); dialog = null; super.onDestroy() }
    private fun rememberDraft() { if (newSelection) draftAmount = amount?.text?.toString() ?: draftAmount }
    private fun renderPreparation() {
        capture = null; scaleGuard = null; amount = null; newSelection = false
        val style = TaskProductVisualStyle(this)
        val formStyle = TaskProductFormStyle(this)
        val body = style.page(this, getString(R.string.dose_title), getString(R.string.dose_subtitle))
        preheatChip?.dismissPopover()
        preheatChip = (body.tag as? BeanPageRegions)?.header?.let { header ->
            StudioPreheatChipView(this).also { chip ->
                val insertAt = (header.childCount - 1).coerceAtLeast(0)
                header.addView(chip, insertAt, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = style.dp(6)
                    marginEnd = style.dp(4)
                })
            }
        }
        val app = application as MobileApplication
        val preparation = app.beanPreparationResult.getOrNull()
        if (preparation == null) { style.add(body, style.text(getString(R.string.dose_start_unavailable), TaskProductVisualStyle.body)); return }
        val inventory = beanInventory(body) ?: return
        val current = preparation.current()
        error = formStyle.error(beanError(body)).also { view -> errorResource?.let(view::setText) }
        val workspace = PreparationWorkspace(this, style, productLayoutEvidence)
        body.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        workspace.primaryBody.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
        workspace.secondaryBody.setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
        workspace.primaryBody.tag = "product/preparation/choices-pane"
        workspace.secondaryBody.tag = "product/preparation/support-pane"
        if (style.studio) {
            listOf(workspace.primaryBody, workspace.secondaryBody).forEach { pane ->
                pane.background = style.shape(style.surface, outline = true, radius = 16)
                pane.keepOwnBackdropTreatment()
            }
        }
        workspace.foreground = if (style.studio) null else object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = style.border; strokeWidth = resources.displayMetrics.density }
            override fun draw(canvas: android.graphics.Canvas) {
                canvas.drawLine(0f, paint.strokeWidth / 2f, bounds.right.toFloat(), paint.strokeWidth / 2f, paint)
                if (workspace.orientation == LinearLayout.HORIZONTAL) {
                    val x = if (workspace.layoutDirection == View.LAYOUT_DIRECTION_RTL) workspace.primaryBody.left - style.dp(12) else workspace.primaryBody.right + style.dp(12)
                    canvas.drawLine(x.toFloat(), 0f, x.toFloat(), bounds.bottom.toFloat(), paint)
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "task-inline-form" }
        workspace.primaryBody.addView(ScrollView(this).apply {
            tag = "dose-content-scroll"
            addView(content)
        }, LinearLayout.LayoutParams(-1, -1))
        content.foreground = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = style.border; strokeWidth = resources.displayMetrics.density }
            override fun draw(canvas: android.graphics.Canvas) {
                for (index in 0 until content.childCount) {
                    val child = content.getChildAt(index)
                    if (child.tag?.toString()?.startsWith("dose-batch-") == true) {
                        val y = child.bottom + style.dp(4).toFloat()
                        canvas.drawLine(0f, y, bounds.right.toFloat(), y, paint)
                    }
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val support = style.column("task-inline-form")
        support.foreground = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = style.border; strokeWidth = resources.displayMetrics.density }
            override fun draw(canvas: android.graphics.Canvas) {
                for (index in 0 until support.childCount) {
                    val child = support.getChildAt(index)
                    val margin = (child.layoutParams as LinearLayout.LayoutParams).topMargin
                    if (child is DoseBalanceView && margin >= style.dp(16)) {
                        val y = child.top - style.dp(8).toFloat()
                        canvas.drawLine(0f, y, bounds.right.toFloat(), y, paint)
                    }
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        workspace.secondaryBody.addView(ScrollView(this).apply {
            tag = "product/preparation/support-scroll"; addView(support)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        val defaultOptionHost = style.column("product/preparation/default-option-host").apply {
            visibility = View.GONE
        }.also {
            workspace.defaultOptionBar = it
            workspace.supportContent = support
        }
        workspace.secondaryBody.addView(defaultOptionHost, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = style.dp(8)
            bottomMargin = style.dp(2)
        })
        val actions = style.column("product/preparation/actions").also { workspace.actions = it }
        workspace.secondaryBody.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        fun action(value: String, primary: Boolean = false, onClick: () -> Unit): Button =
            HoyiUi.button(this, actions, value, primary = primary, action = onClick).apply {
                style.button(this, primary, outline = !primary)
                if (style.studio) {
                    minHeight = style.dp(56)
                    minimumHeight = style.dp(56)
                    val hPad = style.dp(18)
                    setPadding(hPad, paddingTop, hPad, paddingBottom)
                }
                val icon = when (value) {
                    getString(R.string.dose_save_selection), getString(R.string.dose_confirm),
                    getString(R.string.dose_confirm_one_step) -> "check"
                    getString(R.string.dose_confirm_and_brew),
                    getString(R.string.beans_brew_with_bean) -> "coffee"
                    getString(R.string.dose_return) -> "back"
                    getString(R.string.dose_add_beans) -> "bean"
                    else -> null
                }
                icon?.let { HomeVisualIcon.buttonIcon(this, it) }
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { if (actions.childCount > 1) topMargin = style.dp(8) }
            }
        fun message(parent: LinearLayout, value: String, strong: Boolean = false) {
            if (strong && style.studio) {
                val box = style.column().apply {
                    background = style.shape(style.page, outline = true, radius = 14)
                    setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
                }
                box.addView(style.text(value, TaskProductVisualStyle.body), LinearLayout.LayoutParams(-1, -2))
                parent.addView(box, LinearLayout.LayoutParams(-1, -2))
            } else {
                val role = if (strong) TaskProductVisualStyle.section else if (style.studio) TaskProductVisualStyle.auxiliary else TaskProductVisualStyle.body
                style.add(parent, style.text(value, role, secondary = !strong && style.studio), if (style.studio) 10 else 8)
            }
        }
        fun heading() {
            content.addView(style.text(getString(R.string.dose_batch), TaskProductVisualStyle.section),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(16) })
        }
        fun choice(
            id: String,
            name: String,
            flavor: String?,
            identityMeta: String?,
            phaseBadge: String?,
            balance: Long,
            description: String,
            interactive: Boolean,
            defaultBadgeDoseMg: Long? = null,
        ): LinearLayout {
            val batchNo = beanBatchNumber(inventory, id)
            val row = style.row().apply {
                tag = (if (interactive) "dose-batch-" else "dose-batch-summary-") + id
                contentDescription = description; minimumHeight = style.dp(72)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(style.dp(if (style.studio) 12 else 16), style.dp(8), style.dp(if (style.studio) 12 else 16), style.dp(8))
                if (interactive) { isClickable = true; isFocusable = true }
            }
            if (style.studio) {
                row.addView(MorandiCoverBadgeView(this).apply {
                    tag = "product/preparation/choice/$id/icon"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    bindText("BEAN", batchNo, id)
                }, LinearLayout.LayoutParams(style.dp(46), style.dp(46)).apply { marginEnd = style.dp(12) })
            } else {
                row.addView(android.widget.FrameLayout(this).apply {
                    tag = "product/preparation/choice/$id/icon"
                    addView(HomeVisualIcon(this@BeanPreparationActivity, "bean", style.ink))
                }, LinearLayout.LayoutParams(style.dp(24), style.dp(24)).apply { marginEnd = style.dp(12) })
            }
            val identity = style.column()
            row.addView(identity, LinearLayout.LayoutParams(0, -2, 1f))
            val nameView = style.text(name, TaskProductVisualStyle.body, "product/preparation/choice/$id/name")
            val defaultBadgeView = defaultBadgeDoseMg?.let { doseMg ->
                DefaultBeanUi.createDefaultBadgeWithDose(
                    context = this,
                    style = style,
                    doseMg = doseMg,
                    tag = "product/preparation/choice/$id/default-badge",
                )
            }
            val batchLabelRaw = getString(R.string.beans_batch_id, batchNo)
            val batchView = style.text(
                if (style.studio && interactive) batchLabelRaw.replace(' ', '\u00A0') else batchLabelRaw,
                TaskProductVisualStyle.auxiliary,
                "product/preparation/choice/$id/batch",
                true,
            ).apply {
                setSingleLine(true)
                maxLines = 1
                ellipsize = null
                if (style.studio) {
                    background = style.shape(style.surface, outline = true, radius = 999)
                    setPadding(style.dp(8), style.dp(1), style.dp(8), style.dp(1))
                }
            }
            val titleLine = object : LinearLayout(this@BeanPreparationActivity) {
                init {
                    orientation = HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                    addView(nameView, LayoutParams(-2, -2))
                    defaultBadgeView?.let { addView(it, LayoutParams(-2, -2)) }
                    addView(batchView, LayoutParams(-2, -2))
                }
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    nameView.measure(free, free)
                    defaultBadgeView?.measure(free, free)
                    batchView.measure(free, free)
                    val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                    val defaultGap = if (defaultBadgeView != null) defaultBadgeView.measuredWidth + style.dp(6) else 0
                    val inline = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED ||
                        nameView.measuredWidth + defaultGap + style.dp(8) + batchView.measuredWidth <= available
                    orientation = if (inline) HORIZONTAL else VERTICAL
                    gravity = if (inline) android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.NO_GRAVITY
                    (nameView.layoutParams as LayoutParams).apply {
                        width = if (inline) -2 else -1
                        marginEnd = if (inline) style.dp(6) else 0
                    }
                    defaultBadgeView?.let { b ->
                        (b.layoutParams as LayoutParams).apply {
                            width = -2
                            marginEnd = if (inline) style.dp(6) else 0
                            topMargin = if (inline) 0 else style.dp(4)
                        }
                    }
                    (batchView.layoutParams as LayoutParams).apply {
                        width = -2
                        topMargin = if (inline) 0 else style.dp(4)
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
            identity.addView(titleLine, LinearLayout.LayoutParams(-1, -2))
            if (!identityMeta.isNullOrBlank() || !phaseBadge.isNullOrBlank()) {
                if (!identityMeta.isNullOrBlank() && !phaseBadge.isNullOrBlank()) {
                    val metaRow = style.row("product/preparation/choice/$id/meta-row").apply {
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val prefixView = style.text(identityMeta, TaskProductVisualStyle.auxiliary,
                        "product/preparation/choice/$id/meta", true).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    val phaseView = style.text(phaseBadge, TaskProductVisualStyle.auxiliary,
                        "product/preparation/choice/$id/phase").apply {
                        maxLines = 1
                        setTextColor(style.accent)
                        background = style.shape(style.selected, outline = true, radius = 999)
                        setPadding(style.dp(6), style.dp(1), style.dp(6), style.dp(1))
                    }
                    metaRow.addView(prefixView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
                    metaRow.addView(phaseView, LinearLayout.LayoutParams(-2, -2))
                    style.add(identity, metaRow, 2)
                } else if (!phaseBadge.isNullOrBlank()) {
                    val phaseView = style.text(phaseBadge, TaskProductVisualStyle.auxiliary,
                        "product/preparation/choice/$id/phase").apply {
                        maxLines = 1
                        setTextColor(style.accent)
                        background = style.shape(style.selected, outline = true, radius = 999)
                        setPadding(style.dp(6), style.dp(1), style.dp(6), style.dp(1))
                    }
                    identity.addView(phaseView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(2) })
                } else {
                    style.add(identity, style.text(identityMeta.orEmpty(), TaskProductVisualStyle.auxiliary,
                        "product/preparation/choice/$id/meta", true).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, 2)
                }
            }
            if (!flavor.isNullOrBlank()) {
                style.add(identity, style.text(flavor, TaskProductVisualStyle.auxiliary,
                    "product/preparation/choice/$id/flavor", true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, 2)
            }
            row.addView(style.quantity(BeanQuantity.formatGrams(balance), "g", TaskProductVisualStyle.compactMetric,
                "product/preparation/choice/$id/balance"), LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(16) })
            if (interactive) row.addView(HomeVisualIcon(this, "chevron", style.muted).apply { scaleX = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f },
                LinearLayout.LayoutParams(style.dp(24), style.dp(24)).apply { marginStart = style.dp(8) })
            content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
            return row
        }
        fun decorateChoice(row: LinearLayout, selected: Boolean) {
            row.isSelected = selected
            if (style.studio) {
                val warmSelected = if (DefaultBeanUi.isDarkTheme(this)) android.graphics.Color.parseColor("#26262A")
                    else android.graphics.Color.parseColor("#EFEFEB")
                row.background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(style.selected),
                    style.shape(
                        if (selected) warmSelected else android.graphics.Color.TRANSPARENT,
                        outline = selected,
                        radius = 14,
                    ),
                    style.shape(android.graphics.Color.WHITE, radius = 14),
                )
            } else {
                (row.getChildAt(0) as? android.widget.FrameLayout)?.apply {
                    removeAllViews(); addView(HomeVisualIcon(this@BeanPreparationActivity, "bean", if (selected) style.accent else style.ink))
                }
                val fill = if (selected) style.selected else style.page
                row.background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(style.selected),
                    style.shape(fill), style.shape(android.graphics.Color.WHITE))
            }
        }
        support.addView(style.text(getString(R.string.bean_workflow_selection), TaskProductVisualStyle.section),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(16) })
        fun showCurrentContext() {
            val selected = current ?: return
            heading()
            inventory.batches().forEach { batch ->
                val resolvedName = app.beanDisplayNameFor(batch.batch.bean.id, batch.batch.bean.name)
                val meta = app.beanMetadataFor(batch.batch.bean.id)
                val batchMeta = app.beanBatchMetadataFor(batch.batch.id)
                val phase = app.beanPhaseFor(batch.batch)
                val identityMeta = BeanArchivePresentation.compactIdentityMeta(this, meta, includeBrewStyle = true)
                val phaseBadge = BeanArchivePresentation.rowPhaseBadge(this, batchMeta, phase)
                val row = choice(batch.batch.id, resolvedName, app.beanFlavorFor(batch.batch.bean.id), identityMeta, phaseBadge, batch.balanceMg,
                    getString(R.string.dose_batch_choice, resolvedName, BeanQuantity.formatGrams(batch.balanceMg),
                        getString(R.string.beans_batch_id, beanBatchNumber(inventory, batch.batch.id))), false)
                decorateChoice(row, batch.batch.id == selected.batchId)
            }
            val selectedName = app.beanDisplayNameFor(selected.beanId, selected.beanName)
            message(support, getString(R.string.dose_summary, selectedName,
                beanBatchNumber(inventory, selected.batchId), BeanQuantity.formatGrams(selected.amountMg)), true)
            buildDialInNoteCard(style, app).let { (card, binder) ->
                binder(selected.beanId)
                support.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
            }
        }
        fun showReceipt() {
            val selected = current ?: return
            val event = inventory.events().find { it.eventId == selected.eventId && it.batchId == selected.batchId &&
                it.kind == InventoryEventKind.CONSUME && it.deltaMg == -selected.amountMg } ?: return
            val before = runCatching { Math.subtractExact(event.balanceMg, event.deltaMg) }.getOrNull() ?: return
            support.addView(DoseBalanceView(this, receipt = true, style = style).apply { update(before, event.balanceMg, event.occurredAtEpochMs) },
                LinearLayout.LayoutParams(-1, -2).apply { if (style.studio) topMargin = style.dp(12) })
        }
        if (current != null && current.shotId != null && !current.associated) {
            showCurrentContext()
            if (current.deductOnBrew) {
                message(support, getString(R.string.dose_association_deferred_pending))
                val retry = action(getString(R.string.dose_association_retry), primary = true) {}
                retry.setOnClickListener {
                    retry.isEnabled = false
                    val result = runCatching {
                        val journal = app.reconcileJournal(recoverBeans = false).getOrThrow()
                        app.settlePendingBeans(journal, recentHistory = app.history)
                    }
                    errorResource = if (result.isSuccess) null else R.string.dose_association_failed
                    renderPreparation()
                }
            } else {
                val consumed = inventory.events().any { it.eventId == current.eventId && it.kind == InventoryEventKind.CONSUME &&
                    it.batchId == current.batchId && it.deltaMg == -current.amountMg }
                showReceipt()
                message(support, getString(if (consumed) R.string.dose_association_pending else R.string.dose_ledger_conflict))
                val retry = action(getString(R.string.dose_association_retry), primary = true) {}
                retry.setOnClickListener {
                    retry.isEnabled = false
                    val result = runCatching {
                        val journal = app.reconcileJournal().getOrThrow()
                        // Same durable recovery path as process restart. Never consumes again.
                        preparation.associatePending(journal, inventory)
                    }
                    errorResource = if (result.isSuccess) null else R.string.dose_association_failed
                    renderPreparation()
                }
                retry.isEnabled = consumed
            }
            action(getString(R.string.dose_return)) { finish() }
            return
        }
        val requestedBatch = intent.getStringExtra(EXTRA_BATCH_ID)?.let { reqId ->
            inventory.batches().find { it.batch.id == reqId }
        }
        val differentBeanRequested = current != null && requestedBatch != null && requestedBatch.batch.bean.id != current.beanId
        val editDeferredInPlace = current != null && current.shotId == null && current.deductOnBrew &&
            (editingDeferred || precheckSetDefault || (differentBeanRequested && launchExtraction))
        if (current != null && current.shotId == null && !editDeferredInPlace) {
            showCurrentContext()
            if (current.deductOnBrew) {
                inventory.batches().find { it.batch.id == current.batchId }?.let { batch ->
                    if (current.amountMg <= batch.balanceMg) support.addView(DoseBalanceView(this, style = style).apply {
                        update(batch.balanceMg, batch.balanceMg - current.amountMg)
                    }, LinearLayout.LayoutParams(-1, -2))
                }
                message(support, getString(R.string.dose_deferred_ready, BeanQuantity.formatGrams(current.amountMg)))
                var primaryAssigned = false
                if (launchExtraction) {
                    val targetCurveId = (if (differentBeanRequested) null else draftCurveId)
                        ?: app.resolvedDefaultCurveIdForBean(current.beanId)
                        ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
                    primaryAssigned = true
                    action(getString(R.string.beans_brew_with_bean), primary = true) {
                        val resultIntent = Intent()
                        if (!targetCurveId.isNullOrBlank()) {
                            resultIntent.putExtra(RESULT_START_CURVE_ID, targetCurveId)
                        }
                        setResult(RESULT_OK, resultIntent)
                        finish()
                    }
                }
                action(getString(R.string.dose_change_selection), primary = !primaryAssigned) {
                    editingDeferred = true
                    draftBatchId = current.batchId
                    draftAmount = BeanQuantity.formatGrams(current.amountMg)
                    amountAutoFilledForBatch = current.batchId
                    nextEventId = UUID.randomUUID().toString()
                    errorResource = null
                    renderPreparation()
                }
                action(getString(R.string.dose_cancel_selection)) {
                    val result = runCatching {
                        synchronized(preparation) {
                            check(preparation.current() == current && current.deductOnBrew)
                            preparation.cancel()
                        }
                    }
                    if (result.isSuccess) {
                        nextEventId = UUID.randomUUID().toString()
                        draftAmount = ""
                        editingDeferred = false
                        errorResource = null
                    } else {
                        errorResource = R.string.dose_save_failed
                    }
                    renderPreparation()
                }
                action(getString(R.string.dose_return)) { finish() }
                return
            }
            if (differentBeanRequested) {
                val currentDisplay = app.beanDisplayNameFor(current.beanId, current.beanName)
                message(support, getString(R.string.dose_existing_other_bean_notice, currentDisplay))
            }
            val ledger = inventory.events().find { it.eventId == current.eventId }
            val matches = ledger?.let { it.kind == InventoryEventKind.CONSUME && it.batchId == current.batchId && it.deltaMg == -current.amountMg } == true
            showReceipt()
            if (!current.attempted) {
                inventory.batches().find { it.batch.id == current.batchId }?.let { batch ->
                    if (current.amountMg <= batch.balanceMg) support.addView(DoseBalanceView(this, style = style).apply {
                        update(batch.balanceMg, batch.balanceMg - current.amountMg)
                    }, LinearLayout.LayoutParams(-1, -2))
                }
            }
            if (current.confirmed) {
                message(support, getString(if (matches) R.string.dose_confirmed else R.string.dose_ledger_conflict,
                    BeanQuantity.formatGrams(current.amountMg)))
                if (launchExtraction && matches) {
                    val targetCurveId = (if (differentBeanRequested) null else draftCurveId)
                        ?: app.resolvedDefaultCurveIdForBean(current.beanId)
                        ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
                    action(getString(R.string.beans_brew_with_bean), primary = true) {
                        val resultIntent = Intent()
                        if (!targetCurveId.isNullOrBlank()) {
                            resultIntent.putExtra(RESULT_START_CURVE_ID, targetCurveId)
                        }
                        setResult(RESULT_OK, resultIntent)
                        finish()
                    }
                }
            } else {
                message(support, getString(if (current.attempted) R.string.dose_attempted else R.string.dose_saved))
                val confirm = action(getString(if (current.attempted) R.string.dose_retry else R.string.dose_confirm), primary = true) {}
                confirm.setOnClickListener {
                    confirm.isEnabled = false
                    val result = runCatching { synchronized(preparation) {
                        check(preparation.current()?.eventId == current.eventId && preparation.current()?.shotId == null)
                        preparation.confirm(inventory)
                    } }
                    errorResource = if (result.isSuccess) null else R.string.dose_confirm_failed
                    renderPreparation()
                }
            }
            if (!current.attempted) action(getString(R.string.dose_cancel_selection)) {
                val result = runCatching { synchronized(preparation) {
                    check(preparation.current() == current && !current.attempted)
                    preparation.cancel()
                } }
                if (result.isSuccess) { nextEventId = UUID.randomUUID().toString(); draftAmount = ""; errorResource = null }
                else errorResource = R.string.dose_save_failed
                renderPreparation()
            } else action(getString(R.string.dose_discard)) {
                dialog = AlertDialog.Builder(this).setTitle(R.string.dose_discard_title).setMessage(R.string.dose_discard_message)
                    .setNegativeButton(R.string.dose_cancel_dialog, null).setPositiveButton(R.string.dose_discard_confirm, null).create()
                dialog?.setOnShowListener {
                    val positive = dialog?.getButton(AlertDialog.BUTTON_POSITIVE)
                    positive?.setOnClickListener {
                        positive.isEnabled = false
                        val result = runCatching { synchronized(preparation) {
                            check(preparation.current() == current)
                            preparation.discard(inventory)
                        } }
                        if (result.isSuccess) { nextEventId = UUID.randomUUID().toString(); draftAmount = ""; errorResource = null }
                        else errorResource = R.string.dose_discard_failed
                        dialog?.dismiss(); dialog = null; renderPreparation()
                    }
                }
                dialog?.let(AppDialog::show)
            }
            action(getString(R.string.dose_return)) { finish() }
            return
        }
        newSelection = true
        if (current != null && nextEventId == current.eventId) {
            nextEventId = UUID.randomUUID().toString()
            if (current.shotId != null) draftAmount = ""
        }
        if (current?.shotId != null) {
            style.add(content, style.text(getString(R.string.dose_next_cup), TaskProductVisualStyle.auxiliary, secondary = true), 8)
        }
        val allBatches = inventory.batches().filterNot { app.isBatchDeleted(it.batch.id) }
        if (allBatches.isEmpty()) {
            message(content, getString(R.string.dose_empty))
            action(getString(R.string.dose_add_beans), primary = true) { startActivity(Intent(this, BeanEntryActivity::class.java)) }
            return
        }
        val activeBatches = allBatches.filter { it.balanceMg > 0L && !app.isBatchArchived(it.batch.id) }
        val hiddenBatches = allBatches.filterNot { it.balanceMg > 0L && !app.isBatchArchived(it.batch.id) }
        val explicitHidden = draftBatchId != null && hiddenBatches.any { it.batch.id == draftBatchId }
        val batches = if (showHiddenBatches || activeBatches.isEmpty() || explicitHidden) allBatches else activeBatches
        heading()
        val currentDefaultCfg = app.defaultBeanPreferences.current()
        if (batches.none { it.batch.id == draftBatchId }) {
            draftBatchId = if (precheckSetDefault && currentDefaultCfg != null) {
                batches.firstOrNull { it.batch.bean.id != currentDefaultCfg.beanId }?.batch?.id
                    ?: batches.first().batch.id
            } else {
                batches.first().batch.id
            }
        }
        val initialSelected = batches.first { it.batch.id == draftBatchId }
        if (!setAsDefaultTouched) {
            setAsDefaultChecked = precheckSetDefault || currentDefaultCfg?.beanId == initialSelected.batch.bean.id
        }
        if (draftAmount.isBlank() && amountAutoFilledForBatch != initialSelected.batch.id) {
            app.lastDoseMgForBean(initialSelected.batch.bean.id)?.let { lastMg ->
                draftAmount = BeanQuantity.formatGrams(lastMg)
                amountAutoFilledForBatch = initialSelected.batch.id
            }
        }
        if (draftCurveId.isNullOrBlank()) {
            draftCurveId = app.resolvedDefaultCurveIdForBean(initialSelected.batch.bean.id)
                ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        }
        val form = style.column("bean-full-field")
        support.addView(form, LinearLayout.LayoutParams(-1, -2))
        val selectedBean = style.text("", TaskProductVisualStyle.title, "product/preparation/selected-bean")
        form.addView(selectedBean, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
        val (dialInNoteCard, bindDialInNote) = buildDialInNoteCard(style, app)
        form.addView(dialInNoteCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })
        val preview = DoseBalanceView(this, style = style)
        val quickDoseRow = ShareChipFlowLayout(
            context = this,
            hGap = style.dp(8),
            vGap = style.dp(6),
            centerHorizontal = style.studio,
        ).apply {
            tag = "product/preparation/quick-doses"
        }
        var curveValueView: TextView? = null
        var primaryActionBtn: Button? = null
        var updateDefaultOptionBar: (String) -> Unit = {}
        fun refreshCurveUi() {
            val curveItem = draftCurveId?.let { runCatching { app.curves.find(it) }.getOrNull() }
            curveValueView?.text = curveItem?.name ?: getString(R.string.dose_curve_unselected)
            curveValueView?.setTextColor(if (curveItem != null) style.ink else style.muted)
            primaryActionBtn?.text = getString(
                if (launchExtraction) R.string.dose_confirm_and_brew
                else R.string.dose_confirm_one_step,
            )
        }
        val metadataStore = app.beanMetadataResult.getOrNull()
        val defaultBadgeTargetBatchId = DefaultBeanResolver.resolvedDefaultBadgeBatchId(
            defaultConfig = currentDefaultCfg,
            batches = DefaultBeanResolver.snapshotsFrom(inventory, metadataStore),
            lastDoseMgForBean = app::lastDoseMgForBean,
        )
        val defaultBadgeDoseMg = currentDefaultCfg?.let { app.defaultBeanDoseMgFor(it.beanId) }
        var studioPreviewLine: TextView? = null
        val quickDoseChips = linkedMapOf<Long, TextView>()
        fun highlightQuickDoseChips(currentMg: Long?) {
            if (!style.studio) return
            quickDoseChips.forEach { (mg, chip) ->
                val active = currentMg != null && currentMg == mg
                chip.setTextColor(if (active) style.onPrimary else style.ink)
                chip.background = style.shape(
                    if (active) style.primary else style.surface,
                    outline = !active,
                    radius = 999,
                )
            }
        }
        fun rebuildQuickDoses(beanId: String) {
            quickDoseRow.removeAllViews()
            quickDoseChips.clear()
            val lastMg = app.lastDoseMgForBean(beanId)
            val presets = linkedMapOf<Long, String>()
            if (lastMg != null && lastMg > 0L) {
                presets[lastMg] = getString(R.string.dose_quick_last, BeanQuantity.formatGrams(lastMg))
            }
            listOf(15_000L, 18_000L, 19_000L, 20_000L).forEach { mg ->
                presets.putIfAbsent(mg, "${BeanQuantity.formatGrams(mg)} g")
            }
            presets.forEach { (mg, label) ->
                val chip = style.text(label, TaskProductVisualStyle.Type(13, 500, 18), "product/preparation/quick-dose/$mg").apply {
                    minHeight = style.dp(36)
                    gravity = Gravity.CENTER
                    fontFeatureSettings = "tnum"
                    setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
                    background = style.shape(if (style.studio) style.surface else style.page, outline = true, radius = 999)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val formatted = BeanQuantity.formatGrams(mg)
                        draftAmount = formatted
                        amount?.setText(formatted)
                        amount?.setSelection(formatted.length)
                    }
                }
                quickDoseChips[mg] = chip
                quickDoseRow.addView(chip)
            }
            highlightQuickDoseChips(runCatching { BeanQuantity.parseGrams(amount?.text?.toString().orEmpty()) }.getOrNull())
        }
        fun updatePreview() {
            val batch = batches.find { it.batch.id == draftBatchId }
            val mg = runCatching { BeanQuantity.parseGrams(amount?.text?.toString().orEmpty()) }.getOrNull()
            if (mg != null && mg > 0 && (errorResource == R.string.dose_bad_amount || errorResource == R.string.dose_insufficient_stock)) {
                errorResource = null
                error?.text = ""
            }
            highlightQuickDoseChips(mg)
            if (batch != null && mg != null && mg > 0 && mg <= batch.balanceMg) {
                val after = batch.balanceMg - mg
                preview.update(batch.balanceMg, after)
                studioPreviewLine?.text = getString(
                    R.string.dose_studio_preview_line,
                    BeanQuantity.formatGrams(after),
                    BeanQuantity.formatGrams(batch.balanceMg),
                )
            } else {
                preview.update(null, null)
                studioPreviewLine?.text = batch?.let {
                    getString(R.string.beans_balance, BeanQuantity.formatGrams(it.balanceMg))
                }.orEmpty()
            }
        }
        val choices = linkedMapOf<String, LinearLayout>()
        fun updateChoice() {
            val selected = batches.first { it.batch.id == draftBatchId }
            val resolvedName = app.beanDisplayNameFor(selected.batch.bean.id, selected.batch.bean.name)
            selectedBean.text = resolvedName + " · " +
                getString(R.string.beans_batch_id, beanBatchNumber(inventory, selected.batch.id))
            choices.forEach { (id, row) -> decorateChoice(row, id == draftBatchId) }
            bindDialInNote(selected.batch.bean.id)
            rebuildQuickDoses(selected.batch.bean.id)
            updateDefaultOptionBar(selected.batch.bean.id)
            refreshCurveUi()
            updatePreview()
        }
        batches.forEach { batch ->
            val resolvedName = app.beanDisplayNameFor(batch.batch.bean.id, batch.batch.bean.name)
            val meta = app.beanMetadataFor(batch.batch.bean.id)
            val batchMeta = app.beanBatchMetadataFor(batch.batch.id)
            val phase = app.beanPhaseFor(batch.batch)
            val identityMeta = BeanArchivePresentation.compactIdentityMeta(this, meta, includeBrewStyle = true)
            val phaseBadge = BeanArchivePresentation.rowPhaseBadge(this, batchMeta, phase)
            val storageStatus = metadataStore?.effectiveStorageStatus(batch.batch.id).orEmpty()
            val isDisabled = app.isBatchArchived(batch.batch.id) ||
                storageStatus.equals(BeanMetadataStore.STATUS_DONE, ignoreCase = true) ||
                storageStatus.equals(BeanMetadataStore.STATUS_FROZEN, ignoreCase = true)
            val showDefaultBadge = DefaultBeanResolver.shouldShowListDefaultBadge(
                batchId = batch.batch.id,
                beanId = batch.batch.bean.id,
                isDisabled = isDisabled,
                defaultBeanId = currentDefaultCfg?.beanId,
                resolvedTargetBatchId = defaultBadgeTargetBatchId,
            )
            choices[batch.batch.id] = choice(batch.batch.id, resolvedName, app.beanFlavorFor(batch.batch.bean.id), identityMeta, phaseBadge, batch.balanceMg,
                getString(R.string.dose_batch_choice, resolvedName, BeanQuantity.formatGrams(batch.balanceMg),
                    getString(R.string.beans_batch_id, beanBatchNumber(inventory, batch.batch.id))), true,
                defaultBadgeDoseMg = if (showDefaultBadge) defaultBadgeDoseMg else null).apply {
                setOnClickListener {
                    draftBatchId = batch.batch.id
                    if (!setAsDefaultTouched) {
                        setAsDefaultChecked = precheckSetDefault ||
                            app.defaultBeanPreferences.isDefaultBean(batch.batch.bean.id)
                    }
                    app.lastDoseMgForBean(batch.batch.bean.id)?.let { lastMg ->
                        val formatted = BeanQuantity.formatGrams(lastMg)
                        draftAmount = formatted
                        amountAutoFilledForBatch = batch.batch.id
                        amount?.setText(formatted)
                    }
                    app.resolvedDefaultCurveIdForBean(batch.batch.bean.id)?.let { bound ->
                        draftCurveId = bound
                    }
                    updateChoice()
                }
            }
        }
        if (hiddenBatches.isNotEmpty() && activeBatches.isNotEmpty() && !explicitHidden) {
            style.action(
                content,
                if (showHiddenBatches) getString(R.string.dose_hidden_batches_hide)
                else getString(R.string.dose_hidden_batches_show, hiddenBatches.size),
                "product/preparation/toggle-hidden-batches",
                top = 4,
            ) {
                rememberDraft()
                showHiddenBatches = !showHiddenBatches
                renderPreparation()
            }
        }
        studioCaptureStyle = style.studio
        if (style.studio) {
            val doseCard = style.column("product/preparation/studio-dose-card").apply {
                background = DefaultBeanUi.warmSlotDrawable(this@BeanPreparationActivity, style, radiusDp = 16)
                setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
                keepOwnBackdropTreatment()
            }
            val cardTop = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
            cardTop.addView(
                style.text(getString(R.string.dose_studio_card_title), TaskProductVisualStyle.Type(14, 500, 20)),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
            )
            val scaleBtn = Button(this).apply {
                text = getString(R.string.dose_studio_scale_pill)
                isAllCaps = false
                style.apply(this, TaskProductVisualStyle.Type(12, 500, 16))
                minHeight = style.dp(36)
                minimumHeight = style.dp(36)
                minWidth = style.dp(48)
                minimumWidth = style.dp(48)
                elevation = 0f
                stateListAnimator = null
                backgroundTintList = null
                setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(style.selected),
                    style.shape(style.surface, outline = true, radius = 999),
                    style.shape(android.graphics.Color.WHITE, radius = 999),
                )
                HomeVisualIcon.buttonIcon(this, "scale", iconSizeDp = 14)
                setOnClickListener {
                    if (!captureAllowed()) {
                        val msg = if (BuildConfig.MOCK_MODE) R.string.dose_scale_mock_disabled else R.string.dose_scale_blocked
                        errorResource = msg; this@BeanPreparationActivity.error?.setText(msg); return@setOnClickListener
                    }
                    rememberDraft()
                    startActivityForResult(Intent(this@BeanPreparationActivity, ScaleActivity::class.java).putExtra(ScaleActivity.EXTRA_CAPTURE_BEAN_DOSE, true), CAPTURE)
                }
            }
            capture = scaleBtn
            cardTop.addView(scaleBtn, LinearLayout.LayoutParams(-2, -2))
            doseCard.addView(cardTop, LinearLayout.LayoutParams(-1, -2))

            fun stepDose(deltaMg: Long) {
                val cur = runCatching { BeanQuantity.parseGrams(amount?.text?.toString().orEmpty()) }.getOrNull()
                    ?: DefaultBeanPreference.FALLBACK_DOSE_MG
                val next = (cur + deltaMg).coerceIn(500L, BeanMetadataStore.MAX_DOSE_MG)
                val formatted = BeanQuantity.formatGrams(next)
                draftAmount = formatted
                amount?.setText(formatted)
                amount?.setSelection(formatted.length)
            }
            fun createStepButton(isPlus: Boolean, descRes: Int, tagName: String, deltaMg: Long): View =
                StudioStepperIconButton(
                    context = this,
                    style = style,
                    isPlus = isPlus,
                    contentDesc = getString(descRes),
                ).apply {
                    tag = tagName
                    setOnClickListener { stepDose(deltaMg) }
                }

            fun capsuleBackground(focused: Boolean) = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = style.dp(16).toFloat()
                setColor(style.surface)
                setStroke(
                    if (focused) style.dp(2).coerceAtLeast(2) else style.dp(1).coerceAtLeast(1),
                    if (focused) style.primary else style.border,
                )
            }

            val edit = EditText(this).apply {
                tag = "product/form/preparation/amount"
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(draftAmount)
                hint = "18"
                setHintTextColor(style.muted)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 26f)
                typeface = TaskTypography.face(this@BeanPreparationActivity, 700)
                includeFontPadding = false
                fontFeatureSettings = "tnum"
                setTextColor(style.ink)
                gravity = Gravity.CENTER
                setSingleLine(true)
                minHeight = style.dp(52)
                minimumHeight = style.dp(52)
                minWidth = style.dp(36)
                maxWidth = style.dp(92)
                setPadding(0, 0, 0, 0)
                background = null
                contentDescription = getString(R.string.dose_studio_card_title)
            }
            amount = edit
            workspace.editor = edit

            val compactNarrow = resources.configuration.screenWidthDp <= 380
            val stepperGap = style.dp(if (compactNarrow) 12 else 16)
            val capsuleWidth = style.dp(if (compactNarrow) 120 else 132)
            val capsuleHeight = style.dp(56)
            val stepBtnSize = style.dp(48)

            val doseCapsule = LinearLayout(this).apply {
                tag = "product/preparation/studio-dose-capsule"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = false
                background = capsuleBackground(focused = false)
                setPadding(style.dp(12), 0, style.dp(12), 0)
                isClickable = true
                isFocusable = false
                keepOwnBackdropTreatment()
                addView(edit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, style.dp(52)))
                addView(
                    TextView(this@BeanPreparationActivity).apply {
                        text = "g"
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                        typeface = TaskTypography.face(this@BeanPreparationActivity, 500)
                        includeFontPadding = false
                        setTextColor(style.muted)
                        gravity = Gravity.CENTER_VERTICAL
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) },
                )
                setOnClickListener {
                    edit.requestFocus()
                    edit.setSelection(edit.text?.length ?: 0)
                    val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.showSoftInput(edit, 0)
                }
            }
            edit.setOnFocusChangeListener { _, hasFocus ->
                doseCapsule.background = capsuleBackground(focused = hasFocus)
            }

            val stepperRow = style.row("product/preparation/studio-stepper").apply {
                gravity = Gravity.CENTER
            }
            val minusBtn = createStepButton(false, R.string.dose_studio_step_minus_desc, "product/preparation/step-minus", -500L)
            val plusBtn = createStepButton(true, R.string.dose_studio_step_plus_desc, "product/preparation/step-plus", 500L)
            stepperRow.addView(minusBtn, LinearLayout.LayoutParams(stepBtnSize, stepBtnSize))
            stepperRow.addView(doseCapsule, LinearLayout.LayoutParams(capsuleWidth, capsuleHeight).apply {
                marginStart = stepperGap
                marginEnd = stepperGap
            })
            stepperRow.addView(plusBtn, LinearLayout.LayoutParams(stepBtnSize, stepBtnSize))
            doseCard.addView(stepperRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })
            doseCard.addView(quickDoseRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })

            val previewLine = style.text("", TaskProductVisualStyle.Type(12, 400, 18), "product/preparation/studio-preview-line", secondary = true).apply {
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER_HORIZONTAL
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            studioPreviewLine = previewLine
            doseCard.addView(previewLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

            scaleGuard = style.text("", TaskProductVisualStyle.Type(11, 400, 16), "product/preparation/scale-guard", true).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.visibility = View.GONE
                doseCard.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            }
            form.addView(doseCard, LinearLayout.LayoutParams(-1, -2))
        } else {
            amount = beanInput(form, R.string.dose_amount, true).apply {
                formStyle.input(this, "preparation", "amount"); setText(draftAmount)
            }
            workspace.editor = amount
            val doseLabel = (0 until form.childCount).map(form::getChildAt).filterIsInstance<TextView>().first { it.labelFor == amount?.id }
            formStyle.label(doseLabel, belowGap = false)
            formStyle.unit(requireNotNull(amount), "g", "preparation", "amount")
            val doseInput = amount!!.parent as View
            form.removeView(doseLabel); form.removeView(doseInput)
            val doseRow = object : LinearLayout(this) {
                init { isBaselineAligned = false; gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(doseLabel); addView(doseInput) }
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    doseLabel.measure(natural, natural); doseInput.measure(natural, natural)
                    val width = View.MeasureSpec.getSize(widthMeasureSpec)
                    val inputMinimum = maxOf(style.dp(52), doseInput.measuredWidth)
                    val labelNatural = doseLabel.measuredWidth
                    val inline = labelNatural + style.dp(8) + inputMinimum <= width
                    productLayoutEvidence.put("doseRowAvailableWidthPx", width).put("doseLabelNaturalWidthPx", labelNatural)
                        .put("doseInputNaturalMinimumWidthPx", inputMinimum).put("doseRowInline", inline)
                    orientation = if (inline) HORIZONTAL else VERTICAL
                    (doseLabel.layoutParams as LayoutParams).apply { this.width = if (inline) -2 else -1; height = -2; weight = 0f }
                    val direction = this.layoutDirection
                    (doseInput.layoutParams as LayoutParams).apply {
                        this.width = if (inline) 0 else -1; height = -2; weight = if (inline) 1f else 0f
                        marginStart = if (inline) style.dp(8) else 0; marginEnd = 0
                        topMargin = if (inline) 0 else style.dp(8); resolveLayoutDirection(direction)
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
            form.addView(doseRow, LinearLayout.LayoutParams(-1, -2))
            form.addView(quickDoseRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
        }
        amount?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updatePreview() }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        if (launchExtraction) {
            val curveRow = style.row("product/preparation/curve-row").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                isClickable = true
                isFocusable = true
                setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                background = DefaultBeanUi.warmSlotDrawable(this@BeanPreparationActivity, style, radiusDp = 12)
                setOnClickListener {
                    showBeanCurvePickerDialog(draftCurveId, allowClear = false) { pickedId ->
                        if (pickedId != null) {
                            draftCurveId = pickedId
                            refreshCurveUi()
                        }
                    }
                }
            }
            val curveLabel = style.text(getString(R.string.dose_curve_label), TaskProductVisualStyle.auxiliary, secondary = true)
            val curveVal = style.text("", TaskProductVisualStyle.body, "product/preparation/curve-value").apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.END
            }
            curveValueView = curveVal
            val changeText = style.text(getString(R.string.dose_curve_change), TaskProductVisualStyle.auxiliary).apply {
                setTextColor(style.accent)
            }
            curveRow.addView(curveLabel, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
            curveRow.addView(curveVal, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            curveRow.addView(changeText, LinearLayout.LayoutParams(-2, -2))
            support.addView(curveRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }
        if (!style.studio) {
            capture = HoyiUi.button(this, support, getString(R.string.dose_scale)) {
                if (!captureAllowed()) {
                    val msg = if (BuildConfig.MOCK_MODE) R.string.dose_scale_mock_disabled else R.string.dose_scale_blocked
                    errorResource = msg; error?.setText(msg); return@button
                }
                rememberDraft()
                startActivityForResult(Intent(this, ScaleActivity::class.java).putExtra(ScaleActivity.EXTRA_CAPTURE_BEAN_DOSE, true), CAPTURE)
            }
            capture?.let { style.button(it, outline = true); HomeVisualIcon.buttonIcon(it, "scale")
                it.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) } }
            if (!BuildConfig.MOCK_MODE) {
                style.add(support, style.text(getString(R.string.dose_scale_hint), TaskProductVisualStyle.auxiliary, secondary = true), 6)
            }
            scaleGuard = style.text("", TaskProductVisualStyle.auxiliary, "product/preparation/scale-guard", true).also {
                it.visibility = View.GONE
                style.add(support, it, 6)
            }
            support.addView(preview, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(10)
                bottomMargin = style.dp(8)
            })
            style.add(support, style.text(getString(R.string.dose_confirm_deducts_hint), TaskProductVisualStyle.auxiliary, "product/preparation/deduct-hint", true), 8)
        }
        defaultOptionHost.visibility = View.VISIBLE
        defaultOptionHost.removeAllViews()
        val defaultPrimaryLabel = style.text(
            getString(R.string.default_bean_toggle_label),
            TaskProductVisualStyle.Type(14, 500, 20),
            "product/preparation/set-default-label",
        ).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val defaultReplaceHint = style.text(
            "",
            TaskProductVisualStyle.Type(12, 400, 16),
            "product/preparation/set-default-replace-hint",
            secondary = true,
        ).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        if (style.studio) {
            val defaultSwitch = HoyiSwitch(this).apply {
                tag = "product/preparation/set-default-checkbox"
                isChecked = setAsDefaultChecked
                jumpDrawablesToCurrentState()
            }
            val switchRow = style.row("product/preparation/set-default-row").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                setPadding(style.dp(4), style.dp(4), style.dp(2), style.dp(4))
                isClickable = true
                isFocusable = true
                style.clickable(this)
            }
            val labelCol = style.column()
            labelCol.addView(defaultPrimaryLabel, LinearLayout.LayoutParams(-1, -2))
            defaultReplaceHint.gravity = Gravity.START
            labelCol.addView(defaultReplaceHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(1) })
            switchRow.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
            switchRow.addView(defaultSwitch, LinearLayout.LayoutParams(-2, -2))
            defaultOptionHost.addView(switchRow, LinearLayout.LayoutParams(-1, -2))

            var syncingSwitch = false
            updateDefaultOptionBar = { selectedBeanId ->
                val existingDefault = app.defaultBeanPreferences.current()
                val alreadyDefault = existingDefault?.beanId == selectedBeanId
                syncingSwitch = true
                if (defaultSwitch.isChecked != setAsDefaultChecked) {
                    defaultSwitch.isChecked = setAsDefaultChecked
                }
                syncingSwitch = false
                defaultPrimaryLabel.text = getString(
                    if (alreadyDefault && setAsDefaultChecked) R.string.dose_set_default_already
                    else R.string.default_bean_toggle_label,
                )
                if (setAsDefaultChecked && existingDefault != null && !alreadyDefault) {
                    val oldFallback = allBatches.firstOrNull { it.batch.bean.id == existingDefault.beanId }?.batch?.bean?.name
                    val oldName = app.beanDisplayNameFor(existingDefault.beanId, oldFallback ?: existingDefault.beanId)
                    defaultReplaceHint.text = getString(R.string.dose_set_default_replace_hint, oldName)
                    defaultReplaceHint.visibility = View.VISIBLE
                } else {
                    defaultReplaceHint.text = ""
                    defaultReplaceHint.visibility = View.GONE
                }
                switchRow.contentDescription = listOfNotNull(
                    defaultPrimaryLabel.text.toString(),
                    defaultReplaceHint.text.toString().takeIf { it.isNotBlank() },
                ).joinToString(" · ")
            }
            defaultSwitch.setOnCheckedChangeListener { _, checked ->
                if (syncingSwitch) return@setOnCheckedChangeListener
                setAsDefaultTouched = true
                setAsDefaultChecked = checked
                val currentBeanId = batches.firstOrNull { it.batch.id == draftBatchId }?.batch?.bean?.id
                if (currentBeanId != null) updateDefaultOptionBar(currentBeanId)
            }
            switchRow.setOnClickListener { defaultSwitch.isChecked = !defaultSwitch.isChecked }
        } else {
            val defaultCheckBoxView = View(this).apply {
                tag = "product/preparation/set-default-checkbox"
            }
            val checkGap = style.dp(10)
            val hintGap = style.dp(8)
            val defaultOptionRow = object : LinearLayout(this) {
                init {
                    orientation = HORIZONTAL
                    tag = "product/preparation/set-default-row"
                    gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                    minimumHeight = style.dp(48)
                    setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                    isClickable = true
                    isFocusable = true
                    val shape = style.shape(style.page, outline = true, radius = 12)
                    val mask = style.shape(android.graphics.Color.WHITE, radius = 12)
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(style.selected),
                        shape,
                        mask,
                    )
                    keepOwnBackdropTreatment()
                }

                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val widthMode = MeasureSpec.getMode(widthMeasureSpec)
                    if (widthMode == MeasureSpec.UNSPECIFIED) {
                        (defaultPrimaryLabel.layoutParams as LayoutParams).apply { width = -2; weight = 0f; marginEnd = 0 }
                        (defaultReplaceHint.layoutParams as LayoutParams).apply { width = -2; weight = 0f }
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                        return
                    }
                    val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                    val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    val checkSize = style.dp(18)
                    val afterCheck = (available - checkSize - checkGap).coerceAtLeast(0)
                    defaultPrimaryLabel.measure(free, free)
                    val primaryNatural = defaultPrimaryLabel.measuredWidth
                    if (defaultReplaceHint.visibility == View.GONE) {
                        (defaultPrimaryLabel.layoutParams as LayoutParams).apply {
                            width = minOf(primaryNatural, afterCheck)
                            weight = 0f
                            marginEnd = 0
                        }
                    } else {
                        val primaryAllocated = minOf(primaryNatural, afterCheck)
                        val remainingForHint = (afterCheck - primaryAllocated - hintGap).coerceAtLeast(0)
                        (defaultPrimaryLabel.layoutParams as LayoutParams).apply {
                            width = primaryAllocated
                            weight = 0f
                            marginEnd = if (remainingForHint > 0) hintGap else 0
                        }
                        (defaultReplaceHint.layoutParams as LayoutParams).apply {
                            width = remainingForHint
                            weight = 0f
                        }
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
            defaultOptionRow.addView(
                defaultCheckBoxView,
                LinearLayout.LayoutParams(style.dp(18), style.dp(18)).apply { marginEnd = checkGap },
            )
            defaultOptionRow.addView(
                defaultPrimaryLabel,
                LinearLayout.LayoutParams(-2, -2),
            )
            defaultOptionRow.addView(
                defaultReplaceHint,
                LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_VERTICAL },
            )
            defaultOptionHost.addView(defaultOptionRow, LinearLayout.LayoutParams(-1, -2))

            fun renderDefaultCheckBoxIcon(checked: Boolean) {
                val density = resources.displayMetrics.density
                val fill = if (checked) style.accent else android.graphics.Color.TRANSPARENT
                val checkInk = style.onAccent
                val strokeColor = if (checked) fill else style.muted
                defaultCheckBoxView.background = object : android.graphics.drawable.Drawable() {
                    private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    private val checkPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = checkInk
                        this.style = android.graphics.Paint.Style.STROKE
                        strokeWidth = 1.9f * density
                        strokeCap = android.graphics.Paint.Cap.ROUND
                        strokeJoin = android.graphics.Paint.Join.ROUND
                    }
                    private val rect = android.graphics.RectF()
                    private val path = android.graphics.Path()
                    override fun draw(canvas: android.graphics.Canvas) {
                        val inset = 0.9f * density
                        rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
                        val r = 5f * density
                        if (checked) {
                            bgPaint.style = android.graphics.Paint.Style.FILL
                            bgPaint.color = fill
                            canvas.drawRoundRect(rect, r, r, bgPaint)
                            val w = bounds.width().toFloat()
                            val h = bounds.height().toFloat()
                            path.reset()
                            path.moveTo(bounds.left + w * 0.26f, bounds.top + h * 0.52f)
                            path.lineTo(bounds.left + w * 0.44f, bounds.top + h * 0.70f)
                            path.lineTo(bounds.left + w * 0.76f, bounds.top + h * 0.32f)
                            canvas.drawPath(path, checkPaint)
                        } else {
                            bgPaint.style = android.graphics.Paint.Style.STROKE
                            bgPaint.strokeWidth = 1.5f * density
                            bgPaint.color = strokeColor
                            canvas.drawRoundRect(rect, r, r, bgPaint)
                        }
                    }
                    override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha; checkPaint.alpha = alpha }
                    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
                        bgPaint.colorFilter = colorFilter
                        checkPaint.colorFilter = colorFilter
                    }
                    @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
                }
            }

            updateDefaultOptionBar = { selectedBeanId ->
                val existingDefault = app.defaultBeanPreferences.current()
                val alreadyDefault = existingDefault?.beanId == selectedBeanId
                renderDefaultCheckBoxIcon(setAsDefaultChecked)
                defaultPrimaryLabel.text = getString(
                    if (alreadyDefault && setAsDefaultChecked) R.string.dose_set_default_already
                    else R.string.dose_set_default_checkbox,
                )
                if (setAsDefaultChecked && existingDefault != null && !alreadyDefault) {
                    val oldFallback = allBatches.firstOrNull { it.batch.bean.id == existingDefault.beanId }?.batch?.bean?.name
                    val oldName = app.beanDisplayNameFor(existingDefault.beanId, oldFallback ?: existingDefault.beanId)
                    defaultReplaceHint.text = getString(R.string.dose_set_default_replace_hint, oldName)
                    defaultReplaceHint.visibility = View.VISIBLE
                } else {
                    defaultReplaceHint.text = ""
                    defaultReplaceHint.visibility = View.GONE
                }
                defaultOptionRow.contentDescription = listOfNotNull(
                    defaultPrimaryLabel.text.toString(),
                    defaultReplaceHint.text.toString().takeIf { it.isNotBlank() },
                ).joinToString(" · ")
            }
            defaultOptionRow.setOnClickListener {
                setAsDefaultTouched = true
                setAsDefaultChecked = !setAsDefaultChecked
                val currentBeanId = batches.firstOrNull { it.batch.id == draftBatchId }?.batch?.bean?.id
                if (currentBeanId != null) updateDefaultOptionBar(currentBeanId)
            }
        }
        val select = action(getString(if (launchExtraction) R.string.dose_confirm_and_brew else R.string.dose_confirm_one_step), primary = true) {}
        primaryActionBtn = select
        updateChoice()
        select.setOnClickListener {
            if (preparation.current()?.let { it.shotId == null && !it.deductOnBrew } == true) {
                renderPreparation(); return@setOnClickListener
            }
            val mg = runCatching { BeanQuantity.parseGrams(amount?.text?.toString().orEmpty()).also { require(it > 0) } }.getOrElse {
                errorResource = R.string.dose_bad_amount; error?.setText(R.string.dose_bad_amount); return@setOnClickListener
            }
            val batchBalance = batches.find { it.batch.id == draftBatchId } ?: return@setOnClickListener
            if (mg > batchBalance.balanceMg) {
                errorResource = R.string.dose_insufficient_stock; error?.setText(R.string.dose_insufficient_stock); return@setOnClickListener
            }
            val batch = batchBalance.batch
            val resolvedName = app.beanDisplayNameFor(batch.bean.id, batch.bean.name)
            rememberDraft()
            select.isEnabled = false
            val result = if (setAsDefaultChecked) {
                runCatching {
                    app.setDefaultExtractionBean(
                        beanId = batch.bean.id,
                        preferredBatchId = batch.id,
                        explicitDoseMg = mg,
                        clearDeferredPreparation = true,
                    )
                }
            } else {
                if (setAsDefaultTouched && app.defaultBeanPreferences.isDefaultBean(batch.bean.id)) {
                    app.clearDefaultExtractionBean()
                }
                runCatching { synchronized(preparation) {
                    val active = preparation.current()
                    check(active == null || active.shotId != null || active.deductOnBrew)
                    preparation.prepare(nextEventId, batch.id, batch.bean.id, resolvedName, mg, inventory)
                } }
            }
            if (result.isSuccess) {
                app.analytics.trackBeanAction(action = "quick_prep", source = "manual")
                editingDeferred = false
                errorResource = null
                runCatching {
                    val meta = app.beanMetadataResult.getOrThrow()
                    meta.setDefaultDoseMg(batch.bean.id, mg, updatedAtMs = System.currentTimeMillis())
                    if (launchExtraction && !draftCurveId.isNullOrBlank()) {
                        meta.setDefaultCurveId(batch.bean.id, draftCurveId)
                    }
                }
                val resultIntent = Intent()
                if (launchExtraction && !draftCurveId.isNullOrBlank()) {
                    resultIntent.putExtra(RESULT_START_CURVE_ID, draftCurveId)
                }
                setResult(RESULT_OK, resultIntent)
                finish()
            } else {
                errorResource = R.string.dose_save_failed
                renderPreparation()
            }
        }
        if (!style.studio) {
            val back = action(getString(R.string.dose_return)) { finish() }
            workspace.actionRowButtons = select to back
        } else {
            workspace.actionRowButtons = null
        }
        renderScale()
    }

    private fun buildDialInNoteCard(
        style: TaskProductVisualStyle,
        app: MobileApplication,
    ): Pair<LinearLayout, (String) -> Unit> {
        val expandState = BeanDialInNote.ExpandState()
        val labels = BeanDialInNote.Labels.from(this)
        val card = style.column("product/preparation/dial-in-note").apply {
            visibility = View.GONE
            background = style.shape(style.page, outline = true, radius = 12)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            keepOwnBackdropTreatment()
            isFocusableInTouchMode = false
        }
        val summaryView = style.text(
            "",
            TaskProductVisualStyle.Type(12, 500, 17),
            "product/preparation/dial-in-summary",
            secondary = true,
        ).apply {
            fontFeatureSettings = "tnum"
        }
        val nextView = style.text(
            "",
            TaskProductVisualStyle.Type(13, 400, 19),
            "product/preparation/dial-in-next",
        ).apply {
            maxLines = BeanDialInNote.COLLAPSED_MAX_LINES
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val expandHint = style.text(
            "",
            TaskProductVisualStyle.Type(11, 500, 15),
            "product/preparation/dial-in-expand",
        ).apply {
            setTextColor(style.accent)
            visibility = View.GONE
        }
        card.addView(summaryView, LinearLayout.LayoutParams(-1, -2))
        card.addView(nextView, LinearLayout.LayoutParams(-1, -2))
        card.addView(expandHint, LinearLayout.LayoutParams(-2, -2).apply { topMargin = style.dp(4) })

        var boundNextText = ""
        var pendingOverflowRunnable: Runnable? = null
        var pendingGlobalLayoutListener: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null

        fun clearPendingOverflowChecks() {
            pendingOverflowRunnable?.let(nextView::removeCallbacks)
            pendingOverflowRunnable = null
            pendingGlobalLayoutListener?.let { listener ->
                if (nextView.viewTreeObserver.isAlive) {
                    nextView.viewTreeObserver.removeOnGlobalLayoutListener(listener)
                }
            }
            pendingGlobalLayoutListener = null
        }

        fun isNextOverflowing(): Boolean {
            val l = nextView.layout ?: return false
            val lines = l.lineCount
            if (lines <= 0) return false
            return lines > BeanDialInNote.COLLAPSED_MAX_LINES ||
                (0 until lines).any { line -> l.getEllipsisCount(line) > 0 }
        }

        fun applyExpandUi() {
            val ui = expandState.uiState()
            if (nextView.maxLines != ui.maxLines) {
                nextView.maxLines = ui.maxLines
            }
            val targetEllipsize = if (ui.ellipsizeEnd) android.text.TextUtils.TruncateAt.END else null
            if (nextView.ellipsize != targetEllipsize) {
                nextView.ellipsize = targetEllipsize
            }
            val targetVisibility = if (ui.showToggle) View.VISIBLE else View.GONE
            if (ui.showToggle) {
                val targetLabel = getString(
                    if (ui.expanded) R.string.dose_dial_in_collapse
                    else R.string.dose_dial_in_expand,
                )
                if (expandHint.text.toString() != targetLabel) {
                    expandHint.text = targetLabel
                }
            }
            if (expandHint.visibility != targetVisibility) {
                expandHint.visibility = targetVisibility
            }
            if (card.isClickable != ui.showToggle) {
                card.isClickable = ui.showToggle
            }
            if (card.isFocusable != ui.showToggle) {
                card.isFocusable = ui.showToggle
            }
        }

        fun scheduleOverflowCheck(token: Int, expectedText: String) {
            clearPendingOverflowChecks()
            if (expectedText.isEmpty() || nextView.visibility != View.VISIBLE || expandState.expanded) return
            val runnable = Runnable {
                pendingOverflowRunnable = null
                if (token != expandState.generation) return@Runnable
                if (nextView.visibility != View.VISIBLE || expandState.expanded) return@Runnable
                if (nextView.text.toString() != expectedText) return@Runnable
                if (nextView.layout == null || nextView.isLayoutRequested) {
                    if (nextView.viewTreeObserver.isAlive && pendingGlobalLayoutListener == null) {
                        val listener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                            override fun onGlobalLayout() {
                                if (nextView.viewTreeObserver.isAlive) {
                                    nextView.viewTreeObserver.removeOnGlobalLayoutListener(this)
                                }
                                if (pendingGlobalLayoutListener === this) {
                                    pendingGlobalLayoutListener = null
                                }
                                scheduleOverflowCheck(token, expectedText)
                            }
                        }
                        pendingGlobalLayoutListener = listener
                        nextView.viewTreeObserver.addOnGlobalLayoutListener(listener)
                    }
                    return@Runnable
                }
                if (expandState.updateOverflow(token, expectedText, isNextOverflowing())) {
                    applyExpandUi()
                }
            }
            pendingOverflowRunnable = runnable
            nextView.post(runnable)
        }

        card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (boundNextText.isNotEmpty() && nextView.visibility == View.VISIBLE && !expandState.expanded) {
                    scheduleOverflowCheck(expandState.generation, boundNextText)
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                clearPendingOverflowChecks()
            }
        })

        card.setOnClickListener {
            if (expandState.toggle()) {
                applyExpandUi()
                if (!expandState.expanded && boundNextText.isNotEmpty()) {
                    scheduleOverflowCheck(expandState.generation, boundNextText)
                }
            }
        }
        nextView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val boundsChanged = (right - left) != (oldRight - oldLeft) ||
                (bottom - top) != (oldBottom - oldTop)
            if (boundsChanged && boundNextText.isNotEmpty() &&
                nextView.visibility == View.VISIBLE && !expandState.expanded
            ) {
                scheduleOverflowCheck(expandState.generation, boundNextText)
            }
        }

        val bind: (String) -> Unit = { beanId ->
            clearPendingOverflowChecks()
            val presentation = BeanDialInNote.format(app.latestDialInNoteForBean(beanId), labels)
            if (presentation == null) {
                boundNextText = ""
                expandState.bindContent(beanId, null)
                summaryView.text = ""
                nextView.text = ""
                summaryView.visibility = View.GONE
                nextView.visibility = View.GONE
                expandHint.visibility = View.GONE
                card.isClickable = false
                card.isFocusable = false
                card.visibility = View.GONE
            } else {
                val hasSummary = !presentation.summaryLine.isNullOrBlank()
                val nextText = presentation.nextLine.orEmpty()
                val hasNext = nextText.isNotBlank()
                boundNextText = if (hasNext) nextText else ""
                val token = expandState.bindContent(beanId, boundNextText)
                summaryView.text = presentation.summaryLine.orEmpty()
                summaryView.visibility = if (hasSummary) View.VISIBLE else View.GONE
                nextView.text = boundNextText
                nextView.visibility = if (hasNext) View.VISIBLE else View.GONE
                (nextView.layoutParams as LinearLayout.LayoutParams).topMargin =
                    if (hasSummary && hasNext) style.dp(4) else 0
                applyExpandUi()
                card.visibility = View.VISIBLE
                if (hasNext) {
                    scheduleOverflowCheck(token, boundNextText)
                }
            }
        }
        return card to bind
    }
    private fun captureAllowed(): Boolean = !BuildConfig.MOCK_MODE && changesAllowed() && owner?.machineControlSafetyMessage == null
    override fun renderScale() {
        preheatChip?.present(owner)
        val allowed = newSelection && captureAllowed()
        capture?.isEnabled = allowed
        if (studioCaptureStyle) {
            val liveWeight = owner?.let { svc ->
                ScaleBusinessReading.live(svc.snapshot.scaleObservation, svc.snapshot.scaleState, android.os.SystemClock.elapsedRealtime())
            }?.hundredthsGram?.takeIf { it > 0 }
            capture?.text = if (liveWeight != null) {
                getString(R.string.dose_studio_scale_pill_value, BeanQuantity.formatGrams(liveWeight * 10L))
            } else {
                getString(R.string.dose_studio_scale_pill)
            }
        }
        val guardText = when {
            BuildConfig.MOCK_MODE -> getString(R.string.dose_scale_mock_disabled)
            owner == null -> getString(R.string.dose_scale_wait)
            !captureAllowed() -> getString(R.string.dose_scale_blocked)
            else -> ""
        }
        scaleGuard?.apply {
            text = guardText
            visibility = if (guardText.isEmpty() || (studioCaptureStyle && BuildConfig.MOCK_MODE)) View.GONE else View.VISIBLE
        }
    }
    @Deprecated("Platform activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CAPTURE || resultCode != RESULT_OK) return
        val hundredths = data?.getIntExtra(ScaleActivity.EXTRA_BEAN_DOSE_HUNDREDTHS_GRAM, 0) ?: 0
        if (hundredths <= 0) { errorResource = R.string.dose_scale_invalid; error?.setText(R.string.dose_scale_invalid); return }
        draftAmount = BeanQuantity.formatGrams(hundredths * 10L)
        amount?.setText(draftAmount)
        errorResource = null; error?.text = ""
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        rememberDraft()
        outState.putInt("errorResource", errorResource ?: 0)
        outState.putString("nextEventId", nextEventId); outState.putString("draftBatchId", draftBatchId); outState.putString("draftAmount", draftAmount)
        outState.putBoolean("launchExtraction", launchExtraction)
        outState.putBoolean("precheckSetDefault", precheckSetDefault)
        outState.putBoolean("setAsDefaultChecked", setAsDefaultChecked)
        outState.putBoolean("setAsDefaultTouched", setAsDefaultTouched)
        outState.putString("draftCurveId", draftCurveId)
        outState.putBoolean("showHiddenBatches", showHiddenBatches)
        outState.putBoolean("editingDeferred", editingDeferred)
        outState.putString("amountAutoFilledForBatch", amountAutoFilledForBatch)
    }
}

/** Width, not IME height, decides whether this form has room for its two permanent panes. */
private class PreparationWorkspace(context: android.content.Context, private val style: TaskProductVisualStyle,
    private val evidence: org.json.JSONObject) : LinearLayout(context) {
    val primaryBody = style.column()
    val secondaryBody = style.column()
    var editor: EditText? = null
    var defaultOptionBar: View? = null
    var supportContent: LinearLayout? = null
    var actions: View? = null
    var actionRowButtons: Pair<Button, Button>? = null
    private var originalActionGravity: Int? = null
    private var originalActionBaselineAligned: Boolean? = null
    private val portrait = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    private val portraitStack = style.column("product/preparation/continuous-content")
    private val portraitScroll = ScrollView(context).apply { tag = "product/preparation/continuous-scroll"; addView(portraitStack) }
    init {
        isBaselineAligned = false; tag = "task-workspace"
        if (portrait) {
            orientation = VERTICAL
            addView(portraitScroll, LayoutParams(-1, 0, 1f))
            portraitStack.addView(primaryBody, LayoutParams(-1, -2))
            portraitStack.addView(secondaryBody, LayoutParams(-1, -2))
        } else { addView(primaryBody); addView(secondaryBody) }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (portrait) {
            // Keep the original fields and guards. Inner hosts take natural height,
            // so only this single continuous viewport scrolls in portrait.
            listOf(primaryBody, secondaryBody).forEach { pane ->
                for (i in 0 until pane.childCount) {
                    val child = pane.getChildAt(i)
                    if (child is ScrollView) {
                        val lp = child.layoutParams as LayoutParams
                        if (lp.height != -2 || lp.weight != 0f) { lp.height = -2; lp.weight = 0f; child.layoutParams = lp }
                    }
                }
            }
            defaultOptionBar?.takeIf { it.parent is android.view.ViewGroup && it.parent !== this }?.let { bar ->
                (bar.parent as android.view.ViewGroup).removeView(bar)
                addView(bar, LayoutParams(-1, -2).apply {
                    topMargin = style.dp(8)
                    bottomMargin = style.dp(2)
                })
            }
            actions?.takeIf { it.parent === secondaryBody }?.let { dock ->
                secondaryBody.removeView(dock)
                addView(dock, LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            }
            evidence.put("portraitContinuousScroll", true)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val width = (View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val height = (View.MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val split = resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_PORTRAIT && width >= style.dp(320 + 280 + 24)
        val secondaryWidth = if (split) minOf((width * .5f).toInt().coerceIn(style.dp(280), style.dp(680)), width - style.dp(320 + 24)) else width
        val innerWidth = (secondaryWidth - secondaryBody.paddingLeft - secondaryBody.paddingRight).coerceAtLeast(0)
        val exact = View.MeasureSpec.makeMeasureSpec(innerWidth, View.MeasureSpec.EXACTLY)
        val buttons = actionRowButtons
        val dock = actions as? LinearLayout
        val gap = style.dp(8)
        fun setActionRow(horizontal: Boolean) {
            if (buttons == null || dock == null) return
            if (originalActionGravity == null) originalActionGravity = dock.gravity
            if (originalActionBaselineAligned == null) originalActionBaselineAligned = dock.isBaselineAligned
            dock.orientation = if (horizontal) HORIZONTAL else VERTICAL
            dock.gravity = if (horizontal) Gravity.CENTER_VERTICAL else requireNotNull(originalActionGravity)
            dock.isBaselineAligned = if (horizontal) false else requireNotNull(originalActionBaselineAligned)
            val (save, back) = buttons
            (save.layoutParams as LayoutParams).apply {
                this.width = if (horizontal) 0 else -1; this.height = -2; weight = if (horizontal) 1f else 0f
                marginStart = 0; marginEnd = 0; topMargin = 0; bottomMargin = 0
                resolveLayoutDirection(dock.layoutDirection)
            }
            (back.layoutParams as LayoutParams).apply {
                this.width = if (horizontal) -2 else -1; this.height = -2; weight = 0f
                marginStart = if (horizontal) gap else 0; marginEnd = 0
                topMargin = if (horizontal) 0 else gap; bottomMargin = 0
                resolveLayoutDirection(dock.layoutDirection)
            }
            save.forceLayout(); back.forceLayout(); dock.forceLayout()
        }
        // Always measure the original vertical arrangement first, never the previous compact result.
        setActionRow(false)
        val imeVisible = android.os.Build.VERSION.SDK_INT >= 30 &&
            rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        // Keep the default-bean option bar pinned directly above actions in split landscape;
        // only move it inside the scrollable support column when a short IME window would otherwise
        // squeeze the focused dose editor below its required minimum budget.
        val bar = defaultOptionBar
        val scrollHost = supportContent
        var pinnedOptionHeight = 0
        if (bar != null && bar.visibility == View.VISIBLE) {
            bar.measure(exact, free)
            val measuredBarTotal = bar.measuredHeight + style.dp(10) // 8dp top + 2dp bottom
            val actMarginsOnly = ((actions?.layoutParams as? LayoutParams)?.let { it.topMargin + it.bottomMargin }) ?: 0
            val estEditorMin = editor?.let { field ->
                field.measure(exact, free)
                maxOf(style.dp(52), field.measuredHeight, field.minimumHeight, field.minHeight)
            } ?: 0
            val estPanePad = secondaryBody.paddingTop + secondaryBody.paddingBottom
            val estEditorBudget = maxOf(estEditorMin, style.dp(48))
            val compactEstH = maxOf(style.dp(56), style.dp(48))
            val shouldScrollUnderIme = imeVisible && split &&
                (height - estPanePad - actMarginsOnly - compactEstH - measuredBarTotal < estEditorBudget)
            if (shouldScrollUnderIme && scrollHost != null) {
                if (bar.parent !== scrollHost) {
                    (bar.parent as? android.view.ViewGroup)?.removeView(bar)
                    scrollHost.addView(bar, LayoutParams(-1, -2).apply { topMargin = style.dp(10) })
                }
                pinnedOptionHeight = 0
            } else {
                if (bar.parent !== secondaryBody) {
                    (bar.parent as? android.view.ViewGroup)?.removeView(bar)
                    val actionIdx = actions?.let { secondaryBody.indexOfChild(it) }?.takeIf { it >= 0 }
                        ?: secondaryBody.childCount
                    secondaryBody.addView(bar, actionIdx, LayoutParams(-1, -2).apply {
                        topMargin = style.dp(8)
                        bottomMargin = style.dp(2)
                    })
                }
                val barLp = bar.layoutParams as? LayoutParams
                pinnedOptionHeight = bar.measuredHeight + (barLp?.topMargin ?: 0) + (barLp?.bottomMargin ?: 0)
            }
        }
        actions?.measure(exact, free)
        val actionParams = actions?.layoutParams as? LayoutParams
        val verticalActionHeight = actions?.measuredHeight ?: 0
        val actionMargins = (actionParams?.topMargin ?: 0) + (actionParams?.bottomMargin ?: 0)
        val editorMinimum = editor?.let { field ->
            field.measure(exact, free)
            maxOf(style.dp(52), field.measuredHeight, field.minimumHeight, field.minHeight)
        } ?: 0
        val panePadding = secondaryBody.paddingTop + secondaryBody.paddingBottom
        val editorBudget = maxOf(editorMinimum, style.dp(48))
        val verticalRequired = panePadding + pinnedOptionHeight + verticalActionHeight + actionMargins + editorBudget
        val eligible = buttons != null && dock?.childCount == 2 && editor?.isFocused == true
        var saveNaturalWidth = 0
        var backNaturalWidth = 0
        var saveAllocatedWidth = 0
        var compactNaturalWidth = 0
        var compactNaturalHeight = 0
        var compactReason = "not_needed"
        var compact = false
        if (imeVisible && split && eligible && verticalRequired > height) {
            val (save, back) = requireNotNull(buttons)
            save.measure(free, free); back.measure(free, free)
            saveNaturalWidth = maxOf(save.measuredWidth, save.minimumWidth, save.minWidth)
            backNaturalWidth = maxOf(back.measuredWidth, back.minimumWidth, back.minWidth)
            compactNaturalWidth = saveNaturalWidth + gap + backNaturalWidth
            if (compactNaturalWidth <= innerWidth) {
                saveAllocatedWidth = innerWidth - backNaturalWidth - gap
                save.measure(View.MeasureSpec.makeMeasureSpec(saveAllocatedWidth, View.MeasureSpec.EXACTLY), free)
                back.measure(View.MeasureSpec.makeMeasureSpec(backNaturalWidth, View.MeasureSpec.EXACTLY), free)
                compactNaturalHeight = maxOf(save.measuredHeight, back.measuredHeight)
                if (height - panePadding - pinnedOptionHeight - actionMargins - compactNaturalHeight >= editorBudget) {
                    compact = true; compactReason = "enabled"
                } else compactReason = "compact_budget_insufficient"
            } else compactReason = "natural_width_insufficient"
        } else if (!imeVisible) compactReason = "ime_hidden"
        else if (!split) compactReason = "not_split"
        else if (!eligible) compactReason = "not_editing"
        if (compact) setActionRow(true) else setActionRow(false)
        actions?.measure(exact, free)
        var actionHeight = actions?.measuredHeight ?: 0
        if (compact && height - panePadding - pinnedOptionHeight - actionMargins - actionHeight < editorBudget) {
            compact = false; compactReason = "measured_compact_budget_insufficient"
            setActionRow(false); actions?.measure(exact, free)
            actionHeight = actions?.measuredHeight ?: 0
        }
        val minimumSecondary = panePadding + pinnedOptionHeight + actionHeight + actionMargins + editorBudget
        val stackedGap = if (split) 0 else style.dp(24)
        val secondaryHeight = if (split) height else minOf(minimumSecondary, (height - stackedGap).coerceAtLeast(0))
        val primaryHeight = (height - secondaryHeight - stackedGap).coerceAtLeast(0)
        orientation = if (split) HORIZONTAL else VERTICAL
        primaryBody.layoutParams = if (split) LayoutParams(0, -1, 1f) else LayoutParams(-1, primaryHeight)
        secondaryBody.layoutParams = if (split) LayoutParams(secondaryWidth, -1).apply { marginStart = style.dp(24) }
            else LayoutParams(-1, secondaryHeight).apply { topMargin = stackedGap }
        // The budget probe measured the real editor with a different width spec.
        // Invalidate every cached ancestor up to this bounded pane, including the
        // unit wrapper/dose row/local ScrollView, before the actual layout pass.
        var measured: View? = editor
        while (measured != null) {
            measured.forceLayout()
            if (measured === secondaryBody) break
            measured = measured.parent as? View
        }
        // These are direct pane children, never descendants of an UNSPEC supporting ScrollView.
        primaryBody.forceLayout(); secondaryBody.forceLayout()
        evidence.put("workspaceAvailableWidthPx", width).put("workspaceAvailableHeightPx", height)
            .put("workspaceWidthFirstSplit", split).put("secondaryWidthPx", secondaryWidth).put("secondaryHeightPx", secondaryHeight)
            .put("secondaryPaddingPx", panePadding).put("actionsNaturalHeightPx", actionHeight).put("actionsMarginsPx", actionMargins)
            .put("editorNaturalMinimumPx", editorMinimum).put("minimumSecondaryHeightPx", minimumSecondary)
            .put("secondaryBudgetSatisfiable", secondaryHeight >= minimumSecondary)
            .put("supportViewportBudgetPx", (secondaryHeight - panePadding - pinnedOptionHeight - actionHeight - actionMargins).coerceAtLeast(0))
            .put("actionRowImeVisible",imeVisible).put("actionRowEligible",eligible)
            .put("actionsVerticalRequiredPx",verticalRequired).put("actionsVerticalNaturalHeightPx",verticalActionHeight)
            .put("actionsInnerWidthPx",innerWidth).put("saveNaturalWidthPx",saveNaturalWidth)
            .put("backNaturalWidthPx",backNaturalWidth).put("saveAllocatedWidthPx",saveAllocatedWidth)
            .put("actionsCompactNaturalWidthPx",compactNaturalWidth).put("actionsCompactNaturalHeightPx",compactNaturalHeight)
            .put("actionsCompactEnabled",compact).put("actionsCompactReason",compactReason)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        actions?.let { dock ->
            val location=IntArray(2); dock.getLocationOnScreen(location)
            evidence.put("actionsFinalRectPx",org.json.JSONArray(listOf(location[0],location[1],
                location[0]+dock.width,location[1]+dock.height))).put("actionsFinalHeightPx",dock.height)
        }
    }
}

/**
 * Vector-drawn circular stepper button (`−` or `+`) with exact mathematical centering on
 * `(width / 2f, height / 2f)`, eliminating font ascent/descent vertical drift.
 */
private class StudioStepperIconButton(
    context: android.content.Context,
    private val style: TaskProductVisualStyle,
    private val isPlus: Boolean,
    contentDesc: String,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val iconPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = android.graphics.Paint.Cap.ROUND
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = contentDesc
        minimumWidth = style.dp(48)
        minimumHeight = style.dp(48)
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(style.selected),
            style.shape(style.surface, outline = true, radius = 999),
            style.shape(android.graphics.Color.WHITE, radius = 999),
        )
        keepOwnBackdropTreatment()
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Button::class.java.name
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val halfArm = 7.5f * density // 15dp crisp centered stroke length
        iconPaint.color = if (isEnabled) style.ink else style.onDisabled
        canvas.drawLine(cx - halfArm, cy, cx + halfArm, cy, iconPaint)
        if (isPlus) {
            canvas.drawLine(cx, cy - halfArm, cx, cy + halfArm, iconPaint)
        }
    }
}
