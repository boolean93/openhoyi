package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import io.openhoyi.bean.BeanInventory
import java.util.UUID

class BeanBatchActivity : ThemedActivity() {
    private val dialogs = mutableListOf<AlertDialog>()
    val productAdjustmentLayoutEvidence = org.json.JSONObject()
    private var adjustmentOpen = false
    private var draftTarget: String? = null
    private var draftReason = ""
    private var targetField: EditText? = null
    private var reasonField: EditText? = null
    private var flavorDialogOpen = false
    private var draftFlavor: String? = null
    private var flavorField: EditText? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adjustmentOpen = savedInstanceState?.getBoolean("adjustmentOpen") ?: false
        draftTarget = savedInstanceState?.getString("draftTarget")
        draftReason = savedInstanceState?.getString("draftReason").orEmpty()
        flavorDialogOpen = savedInstanceState?.getBoolean("flavorDialogOpen") ?: false
        draftFlavor = savedInstanceState?.getString("draftFlavor")
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("adjustmentOpen", adjustmentOpen)
        outState.putString("draftTarget", targetField?.text?.toString() ?: draftTarget)
        outState.putString("draftReason", reasonField?.text?.toString() ?: draftReason)
        outState.putBoolean("flavorDialogOpen", flavorDialogOpen)
        outState.putString("draftFlavor", flavorField?.text?.toString() ?: draftFlavor)
    }
    override fun onDestroy() { dialogs.toList().forEach { it.dismiss() }; dialogs.clear(); super.onDestroy() }
    companion object { const val BATCH_ID = "beanBatchId" }
    override fun onStart() {
        super.onStart(); render()
        if (adjustmentOpen && dialogs.none { it.isShowing }) {
            val inventory = (application as MobileApplication).beanInventoryResult.getOrNull()
            val id = intent.getStringExtra(BATCH_ID)
            if (inventory != null && id != null) adjustment(inventory, id)
        } else if (flavorDialogOpen && dialogs.none { it.isShowing }) {
            val inventory = (application as MobileApplication).beanInventoryResult.getOrNull()
            val id = intent.getStringExtra(BATCH_ID)
            val bean = inventory?.batches()?.find { it.batch.id == id }?.batch?.bean
            if (bean != null) openFlavorEditor(bean.id, bean.name)
        }
    }
    private val style by lazy { TaskProductVisualStyle(this) }
    val productLayoutEvidence = org.json.JSONObject()
    private fun render() {
        val formStyle = TaskProductFormStyle(this)
        val phone = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT && resources.configuration.screenWidthDp <= 480
        val body = style.page(this, getString(R.string.beans_batch_title))
        val inventory = beanInventory(body) ?: return
        val id = intent.getStringExtra(BATCH_ID)
        val item = inventory.batches().find { it.batch.id == id }
        if (item == null) { style.add(body, style.text(getString(R.string.beans_missing))); return }
        val free = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        fun pair(first: android.view.View, second: android.view.View, key: String, expandFirst: Boolean) = object : LinearLayout(this) {
            init { tag = "product/batch/$key"; isBaselineAligned = false; gravity = android.view.Gravity.CENTER_VERTICAL
                addView(first); addView(second) }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                first.measure(free, free); second.measure(free, free)
                val naturalWidth = first.measuredWidth + second.measuredWidth + style.dp(16)
                val available = android.view.View.MeasureSpec.getSize(widthMeasureSpec)
                val inline = !(phone && key == "date-layout") && naturalWidth <= available
                orientation = if (inline) HORIZONTAL else VERTICAL
                (first.layoutParams as LayoutParams).apply {
                    width = if (!inline) -1 else if (expandFirst) 0 else -2
                    height = -2; weight = if (inline && expandFirst) 1f else 0f
                }
                val direction = this.layoutDirection
                (second.layoutParams as LayoutParams).apply {
                    width = if (!inline) -1 else if (expandFirst) -2 else 0
                    height = -2; weight = if (inline && !expandFirst) 1f else 0f
                    marginStart = if (inline) style.dp(16) else 0; marginEnd = 0
                    topMargin = if (inline) 0 else style.dp(8); resolveLayoutDirection(direction)
                }
                productLayoutEvidence.put(key, org.json.JSONObject().put("naturalWidthPx", naturalWidth).put("availableWidthPx", available).put("inline", inline))
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        fun rules(columns: Boolean = false) = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = this@BeanBatchActivity.style.border; strokeWidth = resources.displayMetrics.density }
            override fun draw(canvas: android.graphics.Canvas) {
                val y = bounds.bottom - paint.strokeWidth / 2f
                if (!columns) canvas.drawLine(0f, y, bounds.right.toFloat(), y, paint)
                else {
                    val parent = callback as? LinearLayout ?: return
                    for (index in 1 until parent.childCount) {
                        val child = parent.getChildAt(index)
                        val x = if (parent.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL) child.right else child.left
                        canvas.drawLine(x.toFloat(), 0f, x.toFloat(), bounds.bottom.toFloat(), paint)
                    }
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val header = (body.tag as BeanPageRegions).header.apply {
            isBaselineAligned = false
            protectPhotoSection(style)
        }
        val words = (0 until header.childCount).map(header::getChildAt).filterIsInstance<LinearLayout>().first()
        val pageTitle = words.getChildAt(0) as android.widget.TextView
        words.removeView(pageTitle)
        val app = application as MobileApplication
        val resolvedName = app.beanDisplayNameFor(item.batch.bean.id, item.batch.bean.name)
        val beanMeta = app.beanMetadataFor(item.batch.bean.id)
        val batchMeta = app.beanBatchMetadataFor(item.batch.id)
        val effectiveRoastedOn = app.beanEffectiveRoastedOn(item.batch)
        val effectiveOpenedOn = app.beanEffectiveOpenedOn(item.batch)
        val phaseInfo = app.beanPhaseFor(item.batch)
        val costInfo = app.beanCostFor(item.batch, app.lastDoseMgForBean(item.batch.bean.id))
        val isArchived = app.isBatchArchived(item.batch.id)
        val identity = style.text(
            resolvedName + " · " + getString(R.string.beans_batch_id, beanBatchNumber(inventory, item.batch.id)) +
                if (isArchived) " · ${getString(R.string.beans_archived_badge)}" else "",
            TaskProductVisualStyle.body, "product/batch/identity",
        ).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                showBeanRenameDialog(item.batch.bean.id, resolvedName) { render() }
            }
        }
        words.addView(pair(pageTitle, identity, "identity-layout", false), LinearLayout.LayoutParams(-1, -2))
        val beanFlavor = app.beanFlavorFor(item.batch.bean.id)
        style.action(header, getString(R.string.ui_full_details), "product/batch/details", top = 0) {
            val lines = buildList {
                add(resolvedName)
                if (!beanFlavor.isNullOrBlank()) {
                    add(getString(R.string.beans_date_value, getString(R.string.beans_flavor), beanFlavor))
                }
                listOf(
                    R.string.beans_purchased to item.batch.purchasedOn,
                    R.string.beans_roasted to effectiveRoastedOn,
                    R.string.beans_opened to effectiveOpenedOn,
                ).forEach { (label, date) ->
                    add(getString(R.string.beans_date_value, getString(label), date?.toString() ?: getString(R.string.beans_not_set)))
                }
            }
            beanDetails(getString(R.string.beans_batch_title), lines.joinToString("\n"))
        }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(16) }
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true) }
        val wide = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_PORTRAIT &&
            resources.configuration.screenWidthDp >= 720
        val summaryCard = style.column("product/batch/summary").apply {
            if (style.studio) {
                background = style.shape(style.surface, outline = true, radius = 16)
                setPadding(style.dp(20), style.dp(16), style.dp(20), style.dp(16))
                keepOwnBackdropTreatment()
            } else {
                protectPhotoSection(style)
            }
        }
        val summary = style.row("product/batch/summary-metrics").apply {
            orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (phone) android.view.Gravity.NO_GRAVITY else android.view.Gravity.CENTER_VERTICAL
            if (!phone) foreground = rules(true)
        }
        fun metricBlock(
            label: String,
            amountMg: Long,
            tagPrefix: String,
            textStyle: TaskProductVisualStyle.Type,
            dotPitchSp: Float,
            index: Int,
        ): LinearLayout {
            val cell = style.column().apply {
                setPaddingRelative(if (index == 0) 0 else style.dp(18), 0, style.dp(18), 0)
            }
            style.add(cell, style.text(label, TaskProductVisualStyle.auxiliary, secondary = true))
            val quantity = style.quantity(BeanQuantity.formatGrams(amountMg), "g", textStyle, tagPrefix)
            if (style.studio) {
                quantity.visibility = View.GONE
                cell.addView(quantity, LinearLayout.LayoutParams(0, 0))
                val dotRow = style.row().apply { gravity = android.view.Gravity.BOTTOM }
                dotRow.addView(
                    StudioDotMatrixView(this, dotPitchSp = dotPitchSp, dotColor = style.ink, alignStart = true).apply {
                        value = BeanQuantity.formatGrams(amountMg)
                        contentDescription = "$label ${BeanQuantity.formatGrams(amountMg)} g"
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
                dotRow.addView(
                    style.text("g", TaskProductVisualStyle.section, secondary = true),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(6) },
                )
                cell.addView(dotRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            } else {
                cell.addView(quantity, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
            }
            return cell
        }
        val balanceMetric = metricBlock(
            getString(R.string.beans_balance_label),
            item.balanceMg,
            "product/batch/balance",
            TaskProductVisualStyle.largeValue,
            dotPitchSp = 5.0f,
            index = 0,
        )
        val initialMetric = metricBlock(
            getString(R.string.batch_initial_weight),
            item.batch.initialMg,
            "product/batch/initial",
            TaskProductVisualStyle.title.copy(weight = 400),
            dotPitchSp = 4.2f,
            index = 1,
        )
        val ratio = if (item.batch.initialMg > 0) item.balanceMg.toDouble() / item.batch.initialMg else null
        val ratioCell = style.column("product/batch/ratio").apply {
            setPaddingRelative(if (phone) 0 else style.dp(20), 0, 0, 0)
        }
        val ratioHeader = style.row().apply { gravity = android.view.Gravity.BOTTOM }
        ratioHeader.addView(
            style.text(getString(R.string.batch_remaining_ratio), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) },
        )
        ratioHeader.addView(
            style.text(
                ratio?.let { java.text.NumberFormat.getPercentInstance(resources.configuration.locales[0]).format(it) } ?: "—",
                TaskProductVisualStyle.title,
                "product/batch/ratio/value",
            ).apply { fontFeatureSettings = "tnum" },
            LinearLayout.LayoutParams(-2, -2),
        )
        ratioCell.addView(ratioHeader, LinearLayout.LayoutParams(-1, -2))
        if (ratio != null) {
            ratioCell.addView(
                android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progress = (ratio.coerceIn(0.0, 1.0) * max).toInt()
                    fun track(color: Int) = style.shape(color, radius = 12)
                    progressDrawable = android.graphics.drawable.LayerDrawable(
                        arrayOf(
                            track(style.disabled),
                            android.graphics.drawable.ScaleDrawable(track(style.primary), android.view.Gravity.START, 1f, -1f),
                        ),
                    ).apply {
                        setId(0, android.R.id.background)
                        setId(1, android.R.id.progress)
                    }
                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setPadding(0, 0, 0, 0)
                },
                LinearLayout.LayoutParams(-1, style.dp(8)).apply { topMargin = style.dp(10) },
            )
        }
        val consumedMg = (item.batch.initialMg - item.balanceMg).takeIf { it >= 0L }
        if (consumedMg != null) {
            ratioCell.addView(
                style.text(
                    getString(R.string.batch_consumed_weight, BeanQuantity.formatGrams(consumedMg)),
                    TaskProductVisualStyle.auxiliary,
                    "product/batch/consumed",
                    secondary = true,
                ).apply { fontFeatureSettings = "tnum" },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) },
            )
        }
        if (phone) {
            val weights = style.row().apply { foreground = rules(true) }
            weights.addView(balanceMetric, LinearLayout.LayoutParams(0, -2, 1f))
            weights.addView(initialMetric, LinearLayout.LayoutParams(0, -2, 1f))
            summary.addView(weights, LinearLayout.LayoutParams(-1, -2))
            summary.addView(ratioCell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })
        } else {
            summary.addView(balanceMetric, LinearLayout.LayoutParams(0, -2, 1f))
            summary.addView(initialMetric, LinearLayout.LayoutParams(0, -2, 1f))
            summary.addView(ratioCell, LinearLayout.LayoutParams(0, -2, 1.85f))
        }
        summaryCard.addView(summary, LinearLayout.LayoutParams(-1, -2))
        if (effectiveRoastedOn != null && phaseInfo != null && BeanArchiveVisibility.shouldShowTimeline(effectiveRoastedOn, beanMeta)) {
            style.divider(summaryCard, 12, 10)
            summaryCard.addView(
                BeanPhaseTimelineView(this, style, effectiveRoastedOn, phaseInfo),
                LinearLayout.LayoutParams(-1, -2),
            )
        }

        val infoCard = style.column("product/batch/date-layout").apply {
            if (style.studio) {
                background = style.shape(style.surface, outline = true, radius = 16)
                setPadding(style.dp(18), style.dp(16), style.dp(18), style.dp(16))
                keepOwnBackdropTreatment()
            } else {
                protectPhotoSection(style)
            }
        }
        style.add(infoCard, style.text(getString(R.string.batch_information), TaskProductVisualStyle.section))
        DefaultBeanUi.addDefaultBeanRow(
            activity = this,
            app = app,
            style = style,
            parent = infoCard,
            beanId = item.batch.bean.id,
            batchId = item.batch.id,
            beanName = resolvedName,
            tagPrefix = "product/batch",
            onChanged = { render() },
        )
        style.divider(infoCard, 4, 2)
        val dates = style.column("product/batch/dates")
        listOf(
            R.string.beans_purchased to item.batch.purchasedOn,
            R.string.beans_roasted to effectiveRoastedOn,
            R.string.beans_opened to effectiveOpenedOn,
        ).forEachIndexed { index, (label, date) ->
            val dateRow = style.column().apply {
                if (index == 1) {
                    isClickable = true
                    isFocusable = true
                    style.clickable(this)
                    minimumHeight = style.dp(48)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setOnClickListener { showBeanRoastedDatePicker(item.batch.id, effectiveRoastedOn) { render() } }
                } else if (index == 2) {
                    isClickable = true
                    isFocusable = true
                    style.clickable(this)
                    minimumHeight = style.dp(48)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setOnClickListener { showBeanOpenedDatePicker(item.batch.id, effectiveOpenedOn) { render() } }
                } else {
                    setPadding(0, style.dp(6), 0, style.dp(6))
                }
            }
            val topLine = style.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            topLine.addView(
                style.text(getString(label), TaskProductVisualStyle.auxiliary, "product/batch/date/$index/label", true),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(12) },
            )
            val valueWrap = style.row().apply {
                gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            }
            val dateText = date?.toString() ?: getString(R.string.beans_not_set)
            valueWrap.addView(
                style.text(dateText, TaskProductVisualStyle.body, "product/batch/date/$index/value").apply {
                    fontFeatureSettings = "tnum"
                    gravity = android.view.Gravity.END
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            if (index == 1 || index == 2) {
                valueWrap.addView(
                    HomeVisualIcon(this, "edit", style.muted).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(style.dp(16), style.dp(16)).apply { marginStart = style.dp(6) },
                )
            }
            topLine.addView(valueWrap, LinearLayout.LayoutParams(0, -2, 1f))
            dateRow.addView(topLine, LinearLayout.LayoutParams(-1, -2))
            if (index == 1) {
                val badgeText = BeanArchivePresentation.phaseBadgeText(this, phaseInfo, compact = false)
                    ?: beanRestingDaysText(this, date)
                badgeText?.let { resting ->
                    val badgeRow = style.row().apply { gravity = android.view.Gravity.END }
                    badgeRow.addView(
                        style.text(resting, TaskProductVisualStyle.auxiliary, "product/batch/date/resting").apply {
                            setTextColor(style.ink)
                            background = style.shape(style.selected, outline = true, radius = 999)
                            setPadding(style.dp(10), style.dp(2), style.dp(10), style.dp(2))
                        },
                        LinearLayout.LayoutParams(-2, -2),
                    )
                    dateRow.addView(badgeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
                }
            } else if (index == 2 && date == null) {
                val hintRow = style.row().apply { gravity = android.view.Gravity.END }
                hintRow.addView(
                    style.text(getString(R.string.beans_opened_today), TaskProductVisualStyle.auxiliary, "product/batch/date/open-now").apply {
                        setTextColor(style.accent)
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
                dateRow.addView(hintRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
            }
            dates.addView(dateRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (index == 0) style.dp(10) else style.dp(4) })
        }
        infoCard.addView(dates, LinearLayout.LayoutParams(-1, -2))

        // Scheme B Bento archive cards: 100% hidden (not rendered at all) when a module has zero populated fields.
        val bentoCards = BeanBentoCards.buildAll(
            context = this,
            style = style,
            meta = beanMeta,
            batchMeta = batchMeta,
            cost = costInfo,
            onFlavorClick = {
                draftFlavor = null
                openFlavorEditor(item.batch.bean.id, resolvedName)
            },
        )

        val eventsCard = style.column("product/batch/events-card").apply {
            if (style.studio) {
                background = style.shape(style.surface, outline = true, radius = 16)
                setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(10))
                keepOwnBackdropTreatment()
            } else {
                protectPhotoSection(style)
            }
        }
        val ledgerButton = style.button(android.widget.Button(this)).apply {
            text = getString(R.string.beans_ledger); tag = "product/batch/ledger"
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true)
            setOnClickListener { startActivity(Intent(this@BeanBatchActivity, BeanLedgerActivity::class.java).putExtra(BATCH_ID, item.batch.id)) }
        }
        val recentHeading = pair(style.text(getString(R.string.batch_recent_events), TaskProductVisualStyle.section), ledgerButton, "recent-heading", true)
        eventsCard.addView(recentHeading, LinearLayout.LayoutParams(-1, -2))
        val eventWeights = listOf(0.9f, 1.0f, 1.35f, 1.45f)
        fun eventRow(
            values: List<String>,
            heading: Boolean,
            key: String,
            unknownTime: Boolean = false,
            bottomRule: Boolean = true,
            formattedReason: BeanLedgerReasonFormatter.Formatted? = null,
        ): LinearLayout = style.row(key).apply {
            setPadding(0, style.dp(if (heading) 8 else 10), 0, style.dp(if (heading) 8 else 10))
            if (bottomRule) foreground = rules()
            if (heading) {
                if (!style.studio) setBackgroundColor(style.disabled)
            } else {
                minimumHeight = style.dp(48)
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            values.forEachIndexed { index, value ->
                if (!heading && index == 3 && formattedReason != null) {
                    val cell = BeanLedgerReasonFormatter.createCellView(
                        context = this@BeanBatchActivity,
                        style = style,
                        formatted = formattedReason,
                        textTag = "full-text-details",
                        paddingStartPx = style.dp(6),
                        paddingEndPx = style.dp(6),
                    )
                    addView(cell, LinearLayout.LayoutParams(0, -2, eventWeights[index]))
                } else {
                    addView(
                        style.text(
                            value,
                            if (heading) TaskProductVisualStyle.auxiliary.copy(weight = 500) else TaskProductVisualStyle.body,
                            secondary = heading || (index == 2 && unknownTime),
                        ).apply {
                            setPaddingRelative(style.dp(6), 0, style.dp(6), 0)
                            if (!heading) {
                                if (index == 2) fontFeatureSettings = "tnum"
                                maxLines = 2
                                ellipsize = android.text.TextUtils.TruncateAt.END
                                tag = "full-text-details"
                            }
                        },
                        LinearLayout.LayoutParams(0, -2, eventWeights[index]),
                    )
                }
            }
        }
        val tableHeading = eventRow(
            listOf(getString(R.string.ledger_type), getString(R.string.ledger_change), getString(R.string.ledger_time), getString(R.string.beans_reason)),
            true,
            "product/batch/events/header",
        )
        eventsCard.addView(tableHeading, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        val recent = style.column("product/batch/events")
        val recentScroll = ScrollView(this).apply { tag = "product/batch/events-scroll"; addView(recent) }
        val events = inventory.events().asReversed().filter { it.batchId == item.batch.id }.take(5)
        val shotLookup = BeanLedgerReasonFormatter.buildLookup(app)
        val reasonLabels = BeanLedgerReasonFormatter.Labels.from(this)
        if (events.isEmpty()) {
            style.add(recent, style.text(getString(R.string.beans_ledger_empty), TaskProductVisualStyle.body, secondary = true), 12)
        }
        events.forEachIndexed { rowIndex, event ->
            val kind = getString(when (event.kind) {
                io.openhoyi.bean.InventoryEventKind.ADD -> R.string.beans_event_add
                io.openhoyi.bean.InventoryEventKind.CONSUME -> R.string.beans_event_consume
                io.openhoyi.bean.InventoryEventKind.ADJUST -> R.string.beans_event_adjust
            })
            val change = (if (event.deltaMg > 0) "+" else "") + BeanQuantity.formatGrams(event.deltaMg) + " g"
            val timeCell = BeanEventTimeFormat.formatTableCell(event.occurredAtEpochMs)
            val timeDetail = BeanEventTimeFormat.detailLabel(this, event.occurredAtEpochMs)
            val formattedReason = BeanLedgerReasonFormatter.formatForApp(this, app, event, shotLookup, reasonLabels)
            val reason = formattedReason.fullText
            val values = listOf(kind, change, timeCell, reason)
            recent.addView(
                eventRow(
                    values,
                    false,
                    "product/batch/events/row/${event.eventId}",
                    unknownTime = event.occurredAtEpochMs == null,
                    bottomRule = rowIndex < events.lastIndex,
                    formattedReason = formattedReason,
                ).apply {
                    isFocusable = true
                    minimumHeight = style.dp(48)
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(style.selected),
                        android.graphics.drawable.StateListDrawable().apply {
                            addState(intArrayOf(android.R.attr.state_focused), style.shape(style.surface, true, 0))
                            addState(intArrayOf(), style.shape(android.graphics.Color.TRANSPARENT, radius = 0))
                        },
                        null,
                    )
                    contentDescription = values.joinToString(" · ")
                    setOnClickListener {
                        beanDetails(
                            getString(R.string.beans_ledger_title),
                            listOf(kind, change, reason, timeDetail, getString(R.string.beans_event_balance, BeanQuantity.formatGrams(event.balanceMg))).joinToString("\n"),
                        )
                    }
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        eventsCard.addView(recentScroll, LinearLayout.LayoutParams(-1, -2))

        val lower = LinearLayout(this).apply {
            tag = "product/batch/lower"
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            isBaselineAligned = false
        }
        if (wide) {
            lower.addView(infoCard, LinearLayout.LayoutParams(0, -1, 0.92f).apply { marginEnd = style.dp(14) })
            lower.addView(eventsCard, LinearLayout.LayoutParams(0, -1, 1.28f))
        } else {
            lower.addView(infoCard, LinearLayout.LayoutParams(-1, -2))
            lower.addView(eventsCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
        }

        val content = style.column("product/batch/content").apply {
            addView(summaryCard, LinearLayout.LayoutParams(-1, -2))
            if (bentoCards.isNotEmpty()) {
                val bentoGrid = style.column("product/batch/bento-grid")
                if (wide && bentoCards.size >= 2) {
                    val topPair = style.row().apply { isBaselineAligned = false }
                    topPair.addView(bentoCards[0], LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
                    topPair.addView(bentoCards[1], LinearLayout.LayoutParams(0, -2, 1f))
                    bentoGrid.addView(topPair, LinearLayout.LayoutParams(-1, -2))
                    for (i in 2 until bentoCards.size) {
                        bentoGrid.addView(bentoCards[i], LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })
                    }
                } else {
                    bentoCards.forEachIndexed { idx, bento ->
                        bentoGrid.addView(bento, LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = style.dp(12) })
                    }
                }
                addView(bentoGrid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })
            }
            addView(lower, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })
        }
        val middle = ScrollView(this).apply {
            tag = "product/batch/content-scroll"
            isFillViewport = false
            addView(content, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        body.addView(middle, LinearLayout.LayoutParams(-1, 0, 1f))
        val actionsFlow = ShareChipFlowLayout(this, style.dp(8), style.dp(8)).apply { tag = "product/batch/actions-flow" }
        val actions = style.row("product/batch/actions").apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(actionsFlow, LinearLayout.LayoutParams(-2, -2))
        }
        fun addFooterAction(label: String, actionTag: String, primary: Boolean = false, outline: Boolean = false, icon: String? = null, onClick: () -> Unit) {
            val btn = style.button(android.widget.Button(this), primary = primary, outline = outline).apply {
                text = label
                tag = actionTag
                setOnClickListener { onClick() }
                icon?.let { HomeVisualIcon.buttonIcon(this, it) }
            }
            actionsFlow.addView(btn, android.view.ViewGroup.LayoutParams(-2, -2))
        }
        addFooterAction(getString(R.string.bean_v3_edit_profile), "product/batch/edit-profile", outline = true, icon = "edit") {
            startActivity(BeanEntryActivity.intentForEdit(this, item.batch.id))
        }
        if (item.balanceMg == 0L || isArchived) {
            addFooterAction(
                getString(if (isArchived) R.string.beans_unarchive_batch else R.string.beans_archive_batch),
                "product/batch/archive",
                outline = true,
            ) {
                val saved = runCatching {
                    app.beanMetadataResult.getOrThrow().setArchived(item.batch.id, !isArchived, updatedAtMs = System.currentTimeMillis())
                }
                if (saved.isSuccess) {
                    if (!isArchived) app.analytics.trackBeanAction(action = "archive_empty", source = "manual")
                    render()
                }
                else android.widget.Toast.makeText(this, R.string.beans_archive_save_failed, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        addFooterAction(getString(R.string.label_print_bean_entry), "product/batch/print-label", outline = true, icon = "print") {
            startActivity(LabelPrintActivity.intentForBean(this, item.batch.id))
        }
        addFooterAction(getString(R.string.beans_adjust), "product/batch/adjust", primary = true, icon = "edit") {
            draftTarget = null; draftReason = ""; adjustment(inventory, item.batch.id)
        }
        val notice = style.text(getString(R.string.batch_ledger_retained), TaskProductVisualStyle.auxiliary, "product/batch/notice", true).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(HomeVisualIcon.drawable(this@BeanBatchActivity, "info", style.muted), null, null, null)
            compoundDrawablePadding = style.dp(8)
        }
        body.addView(formStyle.footer(notice, actions, "batch", topRule = true).apply {
            protectPhotoSection(style)
        }, LinearLayout.LayoutParams(-1, -2))
        body.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            productLayoutEvidence.put("headerActualHeightPx", header.height).put("footerActualHeightPx", body.getChildAt(body.childCount - 1).height)
                .put("eventsViewportActualPx", recentScroll.height).put("eventsContentActualPx", recent.height)
        }
    }

    private fun openFlavorEditor(beanId: String, beanName: String) {
        flavorDialogOpen = true
        lateinit var dialog: AlertDialog
        dialog = showBeanFlavorEditorDialog(
            beanId = beanId,
            beanName = beanName,
            initialDraft = draftFlavor,
            onEditorCreated = { flavorField = it },
            onDismiss = {
                dialogs.remove(dialog)
                flavorField = null
                flavorDialogOpen = false
            },
            onSaved = {
                draftFlavor = null
                render()
            },
        )
        dialogs += dialog
    }

    private fun adjustment(inventory: BeanInventory, batchId: String) {
        var current = inventory.batches().find { it.batch.id == batchId } ?: return
        adjustmentOpen = true
        productLayoutEvidence.put("adjustmentDialog", productAdjustmentLayoutEvidence)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true; tag = "task-inline-form"
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(16))
        }
        style.add(form, style.text(getString(R.string.beans_adjust_hint), TaskProductVisualStyle.auxiliary, secondary = true))
        val fields = style.column("bean-full-field").also { style.add(form, it, 16) }
        val target = beanInput(fields, R.string.beans_target, true).apply { setText(draftTarget ?: BeanQuantity.formatGrams(current.balanceMg)) }
        val reason = beanInput(fields, R.string.beans_reason).apply { setText(draftReason) }
        val formStyle = TaskProductFormStyle(this)
        listOf(target to "target", reason to "reason").forEach { (field, key) ->
            formStyle.input(field, "batch", key)
            (0 until fields.childCount).map(fields::getChildAt).filterIsInstance<android.widget.TextView>().single { it.labelFor == field.id }
                .let { label -> formStyle.label(label); if (key == "reason") (label.layoutParams as LinearLayout.LayoutParams).topMargin = style.dp(16) }
        }
        formStyle.unit(target, "g", "batch", "target")
        targetField = target; reasonField = reason
        val error = formStyle.error(beanError(form))
        val viewport = AdjustmentFormViewport(this, productAdjustmentLayoutEvidence).apply { addView(form) }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.beans_adjust)
            .setView(viewport)
            .setNegativeButton(R.string.beans_cancel, null).setPositiveButton(R.string.beans_preview, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val targetMg = runCatching { BeanQuantity.parseGrams(target.text.toString()) }.getOrElse {
                    error.setText(R.string.beans_bad_quantity); return@setOnClickListener
                }
                val note = reason.text.toString().trim()
                if (note.isBlank() || note.length > 4096) { error.setText(R.string.beans_reason_required); return@setOnClickListener }
                val delta = targetMg - current.balanceMg // Both nonnegative Long values; subtraction cannot overflow.
                if (delta == 0L) { error.setText(R.string.beans_no_change); return@setOnClickListener }
                error.text = ""
                val eventId = UUID.randomUUID().toString()
                var committed = false
                val preview = AlertDialog.Builder(this).setTitle(R.string.beans_adjust)
                    .setMessage(getString(R.string.beans_adjust_preview, BeanQuantity.formatGrams(current.balanceMg),
                        BeanQuantity.formatGrams(targetMg), BeanQuantity.formatGrams(delta), note))
                    .setNegativeButton(R.string.beans_edit, null).setPositiveButton(R.string.beans_confirm_adjust, null).create()
                dialogs += preview
                preview.setOnDismissListener { dialogs.remove(preview) }
                preview.setOnShowListener {
                    preview.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener confirm@ {
                        if (committed) return@confirm
                        val confirm = preview.getButton(AlertDialog.BUTTON_POSITIVE)
                        confirm.isEnabled = false
                        // The inventory uses this same monitor; no dose can land between comparison and commit.
                        val result = synchronized(inventory) {
                            if (inventory.batches().find { it.batch.id == batchId }?.balanceMg != current.balanceMg) null
                            else runCatching { inventory.adjust(eventId, batchId, delta, note) }
                        }
                        if (result?.isSuccess == true) { committed = true; preview.dismiss(); dialog.dismiss(); render() }
                        else {
                            error.setText(if (result == null) R.string.beans_changed else R.string.beans_save_failed)
                            if (result == null) current = inventory.batches().find { it.batch.id == batchId } ?: current
                            preview.dismiss()
                        }
                    }
                }
                preview.show()
                styleDialog(preview)
            }
        }
        dialogs += dialog
        dialog.setOnDismissListener {
            viewport.unbind()
            draftTarget = target.text.toString(); draftReason = reason.text.toString()
            targetField = null; reasonField = null; adjustmentOpen = false
            dialogs.remove(dialog)
        }
        dialog.window?.let { window ->
            window.setSoftInputMode((window.attributes.softInputMode and android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        styleDialog(dialog)
        viewport.bind(dialog)
    }
    private fun styleDialog(dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawable(style.shape(style.surface))
        val titleId = resources.getIdentifier("alertTitle", "id", "android")
        dialog.findViewById<android.widget.TextView>(titleId)?.let { style.apply(it, TaskProductVisualStyle.section) }
        dialog.findViewById<android.widget.TextView>(android.R.id.message)?.let { style.apply(it, TaskProductVisualStyle.body) }
        listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE).forEach { which ->
            dialog.getButton(which)?.let { style.button(it, primary = which == AlertDialog.BUTTON_POSITIVE,
                outline = which == AlertDialog.BUTTON_NEGATIVE) }
        }
        AppDialog.styleShown(dialog)
    }
}

/** Only the adjustment form scrolls. Native dialog title/buttons keep their original ownership. */
private class AdjustmentFormViewport(context: android.content.Context, private val evidence: org.json.JSONObject) : ScrollView(context) {
    private var maximumHeightPx: Int? = null
    private var dialog: AlertDialog? = null
    private var observer: android.view.ViewTreeObserver? = null
    private var listener: android.view.ViewTreeObserver.OnPreDrawListener? = null
    init { tag = "product/batch/adjustment-scroll" }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cap = maximumHeightPx
        val suppliedMode = View.MeasureSpec.getMode(heightMeasureSpec)
        val suppliedSize = View.MeasureSpec.getSize(heightMeasureSpec)
        val bounded = if (cap == null) heightMeasureSpec else View.MeasureSpec.makeMeasureSpec(
            if (suppliedMode == View.MeasureSpec.UNSPECIFIED) cap else minOf(cap, suppliedSize), View.MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, bounded)
    }
    fun bind(owner: AlertDialog) {
        check(dialog == null)
        dialog = owner
        evidence.put("dialogShowing", true)
        val decor = requireNotNull(owner.window).decorView
        val tree = decor.viewTreeObserver
        observer = tree
        val buttonPanelId = resources.getIdentifier("buttonPanel", "id", "android")
        val buttonPanel = owner.findViewById<android.view.ViewGroup>(buttonPanelId)
        val originalPanelMinimum = buttonPanel?.minimumHeight ?: 0
        var barMeasureKey: List<Any?>? = null
        fun rect(view: View?): Any {
            if (view == null) return org.json.JSONObject.NULL
            val location = IntArray(2); view.getLocationOnScreen(location)
            return org.json.JSONArray(listOf(location[0], location[1], location[0] + view.width, location[1] + view.height))
        }
        fun padding(view: View) = org.json.JSONArray(listOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom))
        fun layoutParams(view: View): org.json.JSONObject {
            val params = view.layoutParams
            return org.json.JSONObject().put("width", params.width).put("height", params.height).apply {
                (params as? android.view.ViewGroup.MarginLayoutParams)?.let {
                    put("marginsPx", org.json.JSONArray(listOf(it.leftMargin, it.topMargin, it.rightMargin, it.bottomMargin)))
                }
            }
        }
        fun forceSubtree(view: View) {
            view.forceLayout()
            if (view is android.view.ViewGroup) (0 until view.childCount).forEach { forceSubtree(view.getChildAt(it)) }
        }
        listener = android.view.ViewTreeObserver.OnPreDrawListener {
            val window = owner.window
            if (window == null || !owner.isShowing || !decor.isAttachedToWindow) true
            else {
                val visibleFrame = android.graphics.Rect(); decor.getWindowVisibleDisplayFrame(visibleFrame)
                val actualChrome = (decor.height - height).coerceAtLeast(0)
                val available = visibleFrame.height().coerceAtLeast(0)
                val cap = (available - actualChrome).coerceAtLeast(0)
                val titleId = resources.getIdentifier("alertTitle", "id", "android")
                val title = owner.findViewById<View>(titleId)
                val negative = owner.getButton(AlertDialog.BUTTON_NEGATIVE)
                val positive = owner.getButton(AlertDialog.BUTTON_POSITIVE)
                val bar = buttonPanel?.takeIf { it.childCount == 1 }?.getChildAt(0)
                val supportedBar = bar?.javaClass?.name == "com.android.internal.widget.ButtonBarLayout" &&
                    negative?.parent === bar && positive?.parent === bar
                evidence.put("nativeButtonPanelStructureSupported", supportedBar)
                buttonPanel?.let { panel ->
                    evidence.put("nativeButtonPanel", org.json.JSONObject().put("class", panel.javaClass.name)
                        .put("originalMinimumHeightPx", originalPanelMinimum).put("minimumHeightPx", panel.minimumHeight)
                        .put("measuredHeightPx", panel.measuredHeight).put("rectScreenPx", rect(panel))
                        .put("paddingPx", padding(panel)).put("layoutParams", layoutParams(panel)))
                }
                bar?.let {
                    evidence.put("nativeButtonBar", org.json.JSONObject().put("class", it.javaClass.name)
                        .put("minimumHeightPx", it.minimumHeight).put("measuredHeightPx", it.measuredHeight)
                        .put("rectScreenPx", rect(it)).put("paddingPx", padding(it)).put("layoutParams", layoutParams(it)))
                }
                listOf("negativeButton" to negative, "positiveButton" to positive).forEach { (key, button) ->
                    button?.let { evidence.put(key, org.json.JSONObject().put("class", it.javaClass.name)
                        .put("minimumHeightPx", it.minimumHeight).put("measuredHeightPx", it.measuredHeight)
                        .put("rectScreenPx", rect(it)).put("paddingPx", padding(it)).put("layoutParams", layoutParams(it))) }
                }
                if (supportedBar && buttonPanel != null && bar != null && buttonPanel.width > 0) {
                    val key = listOf(buttonPanel.width, resources.configuration.fontScale,
                        negative?.text?.toString(), positive?.text?.toString(), negative?.textSize, positive?.textSize,
                        negative?.typeface, positive?.typeface, negative?.minimumHeight, positive?.minimumHeight)
                    if (barMeasureKey != key) {
                        val params = bar.layoutParams
                        val margins = params as? android.view.ViewGroup.MarginLayoutParams
                        val horizontal = buttonPanel.paddingLeft + buttonPanel.paddingRight +
                            (margins?.leftMargin ?: 0) + (margins?.rightMargin ?: 0)
                        val vertical = buttonPanel.paddingTop + buttonPanel.paddingBottom +
                            (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0)
                        val barWidthSpec = android.view.ViewGroup.getChildMeasureSpec(
                            View.MeasureSpec.makeMeasureSpec(buttonPanel.width, View.MeasureSpec.EXACTLY), horizontal, params.width)
                        // Probe the original native bar, never the outer panel whose minimum we set.
                        // This preserves native stacking and avoids a previous reserve feeding back into natural height.
                        forceSubtree(bar)
                        bar.measure(barWidthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        val naturalBarHeight = bar.measuredHeight
                        val reserve = maxOf(originalPanelMinimum, naturalBarHeight + vertical)
                        evidence.put("nativeButtonBarNaturalBudget", org.json.JSONObject()
                            .put("panelWidthPx", buttonPanel.width).put("barWidthSpecSizePx", View.MeasureSpec.getSize(barWidthSpec))
                            .put("barWidthSpecMode", View.MeasureSpec.getMode(barWidthSpec)).put("barNaturalHeightPx", naturalBarHeight)
                            .put("panelPaddingAndChildMarginsHeightPx", vertical).put("reservedPanelMinimumHeightPx", reserve)
                            .put("source", "native_bar_UNSPEC_height_at_actual_panel_width_plus_panel_padding_and_child_margins"))
                        buttonPanel.minimumHeight = reserve
                        barMeasureKey = key
                        // The probe changed child measurement caches. Remeasure the real constrained ancestry
                        // before deriving middle chrome or allowing this frame to be presented.
                        forceSubtree(bar)
                        var ancestor: View? = buttonPanel
                        while (ancestor != null) { ancestor.forceLayout(); ancestor = ancestor.parent as? View }
                        buttonPanel.requestLayout()
                        return@OnPreDrawListener false
                    }
                }
                val rootScreen = IntArray(2); val rootWindow = IntArray(2)
                decor.getLocationOnScreen(rootScreen); decor.getLocationInWindow(rootWindow)
                evidence.put("softInputMode", window.attributes.softInputMode)
                    .put("availableFrameScreenPx", org.json.JSONArray(listOf(visibleFrame.left, visibleFrame.top, visibleFrame.right, visibleFrame.bottom)))
                    .put("frameSemantics", "decor.getWindowVisibleDisplayFrame; screen_coordinates")
                    .put("decorRectScreenPx", rect(decor)).put("titleRectScreenPx", rect(title))
                    .put("negativeButtonRectScreenPx", rect(negative)).put("positiveButtonRectScreenPx", rect(positive))
                    .put("bodyViewportRectScreenPx", rect(this)).put("bodyViewportHeightPx", height)
                    .put("bodyNaturalHeightPx", getChildAt(0)?.measuredHeight ?: 0)
                    .put("actualNativeChromePx", actualChrome).put("availableHeightPx", available).put("bodyMaximumHeightPx", cap)
                    .put("rootScreenOriginPx", org.json.JSONArray(rootScreen.toList())).put("rootWindowOriginPx", org.json.JSONArray(rootWindow.toList()))
                    .put("rootScreenMinusWindowPx", org.json.JSONArray(listOf(rootScreen[0] - rootWindow[0], rootScreen[1] - rootWindow[1])))
                    .put("minimumEditorPx", (52 * resources.displayMetrics.density).toInt())
                    .put("minimumEditorBudgetSatisfiable", cap >= (52 * resources.displayMetrics.density).toInt())
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val insets = decor.rootWindowInsets
                    evidence.put("imeVisible", insets?.isVisible(android.view.WindowInsets.Type.ime()) ?: org.json.JSONObject.NULL)
                    insets?.getInsets(android.view.WindowInsets.Type.ime())?.let { ime ->
                        evidence.put("imeInsetsPx", org.json.JSONArray(listOf(ime.left, ime.top, ime.right, ime.bottom)))
                    }
                }
                if (available > 0 && decor.height > 0 && maximumHeightPx != cap) {
                    maximumHeightPx = cap
                    requestLayout()
                    false // Layout the bounded middle before presenting this frame.
                } else true
            }
        }
        tree.addOnPreDrawListener(requireNotNull(listener))
        decor.invalidate()
    }
    fun unbind() {
        val callback = listener
        if (callback != null) {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(callback)
            dialog?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive && it !== observer }?.removeOnPreDrawListener(callback)
        }
        evidence.put("dialogShowing", false)
        listener = null; observer = null; dialog = null
    }
    override fun onDetachedFromWindow() { unbind(); super.onDetachedFromWindow() }
}
