package io.openhoyi.mobile

import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import io.openhoyi.bean.Bean
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BrewReviewActivity : ThemedActivity() {
    companion object {
        const val SHOT_ID = "shotId"
        internal const val AI_DRAFT = "io.openhoyi.mobile.ai_review_draft"
        internal const val ANALYTICS_ENTRY = "io.openhoyi.mobile.analytics_entry"
    }
    private var aiDraftToken: String? = null
    private var aiPrefilled = false
    private val fields = linkedMapOf<String, EditText>()
    private var selectedBeanId: String? = null
    private var selectedRating: Int? = null
    private var section = 0
    private var expectationExpanded = false
    private var form: TaskReviewSections? = null
    private var initialFormFingerprint: String? = null
    private var discardDialog: android.app.AlertDialog? = null
    val productHeaderLayoutEvidence = org.json.JSONObject()

    /** Permanent children: resize changes measurement/placement, never the input or header tree. */
    private inner class ReviewHeaderLayout(
        private val style: TaskProductFormStyle,
        private val back: View,
        private val words: LinearLayout,
        private val outcome: ObservationFlow,
        private val tools: List<View>
    ) : android.view.ViewGroup(this@BrewReviewActivity) {
        private var stacked = false
        private var firstRowHeight = 0
        init { addView(back); addView(words); addView(outcome); tools.forEach(::addView) }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val available = MeasureSpec.getSize(widthMeasureSpec)
            // Preserve the original explicit 48dp return control, not drawable intrinsic size.
            back.measure(MeasureSpec.makeMeasureSpec(style.dp(48), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(style.dp(48), MeasureSpec.EXACTLY))
            (listOf(words) + tools).filter { it.visibility != GONE }.forEach { it.measure(natural, natural) }
            outcome.measure(natural, natural)
            val wordsNatural = words.measuredWidth
            val outcomeNatural = outcome.measuredWidth
            val controlWidth = back.measuredWidth + style.dp(12) + tools.filter { it.visibility != GONE }.sumOf { it.measuredWidth }
            stacked = controlWidth + wordsNatural + style.dp(16) + outcomeNatural > available
            val wordsWidth = (available - controlWidth - if (stacked) 0 else outcomeNatural + style.dp(16)).coerceAtLeast(1)
            words.measure(MeasureSpec.makeMeasureSpec(wordsWidth, MeasureSpec.EXACTLY), natural)
            outcome.measure(MeasureSpec.makeMeasureSpec(if (stacked) available else outcomeNatural, MeasureSpec.EXACTLY), natural)
            firstRowHeight = (listOf(back, words) + tools).filter { it.visibility != GONE }.maxOf { it.measuredHeight }
            if (!stacked) firstRowHeight = maxOf(firstRowHeight, outcome.measuredHeight)
            val height = firstRowHeight + if (stacked) style.dp(8) + outcome.measuredHeight else 0
            setMeasuredDimension(resolveSize(available, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
            productHeaderLayoutEvidence.put("availableWidthPx", available).put("wordsNaturalWidthPx", wordsNatural)
                .put("outcomeNaturalWidthPx", outcomeNatural).put("controlsWidthPx", controlWidth)
                .put("stacked", stacked).put("firstRowHeightPx", firstRowHeight).put("headerHeightPx", height)
                .put("outcomeRows", outcome.rowCount)
        }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
            var start = 0
            fun place(view: View, y: Int) {
                if (view.visibility == GONE) return
                val x = if (rtl) width - start - view.measuredWidth else start
                view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
                start += view.measuredWidth
            }
            place(back, (firstRowHeight - back.measuredHeight) / 2); start += style.dp(12)
            place(words, (firstRowHeight - words.measuredHeight) / 2)
            if (!stacked) { start += style.dp(16); place(outcome, (firstRowHeight - outcome.measuredHeight) / 2) }
            tools.forEach { place(it, (firstRowHeight - it.measuredHeight) / 2) }
            if (stacked) { start = 0; place(outcome, firstRowHeight + style.dp(8)) }
        }
    }

    /** Whole metric/status groups flow at natural width; labels can wrap inside a group. */
    private inner class ObservationFlow(private val style: TaskProductFormStyle) : LinearLayout(this@BrewReviewActivity) {
        private val rows = mutableListOf<List<View>>()
        val rowCount get() = rows.size
        init { tag = "product/form/review/observation"; isBaselineAligned = false }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val unlimited = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
            val widthLimit = if (unlimited) Int.MAX_VALUE else MeasureSpec.getSize(widthMeasureSpec)
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
            rows.clear()
            var row = mutableListOf<View>(); var used = 0
            visible.forEach { child ->
                child.measure(if (unlimited) natural else MeasureSpec.makeMeasureSpec(widthLimit, MeasureSpec.AT_MOST), natural)
                val gap = if (row.isEmpty()) 0 else style.dp(16)
                if (row.isNotEmpty() && used + gap + child.measuredWidth > widthLimit) {
                    rows += row; row = mutableListOf(); used = 0
                }
                if (row.isNotEmpty()) used += style.dp(16)
                row += child; used += child.measuredWidth
            }
            if (row.isNotEmpty()) rows += row
            val width = rows.maxOfOrNull { group -> group.sumOf { it.measuredWidth } + style.dp(16) * (group.size - 1) } ?: 0
            val height = rows.sumOf { group -> group.maxOf { it.measuredHeight } } + style.dp(8) * (rows.size - 1).coerceAtLeast(0)
            setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
        }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            var y = 0
            rows.forEach { row ->
                val rowHeight = row.maxOf { it.measuredHeight }; var start = 0
                row.forEach { child ->
                    val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) width - start - child.measuredWidth else start
                    val childTop = y + (rowHeight - child.measuredHeight) / 2
                    child.layout(x, childTop, x + child.measuredWidth, childTop + child.measuredHeight)
                    start += child.measuredWidth + style.dp(16)
                }
                y += rowHeight + style.dp(8)
            }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val style = TaskProductFormStyle(this)
        val body = style.visual.page(this, getString(R.string.journal_title), getString(R.string.journal_subtitle))
        val app = application as MobileApplication
        val journal = journal(body) ?: return
        val id = intent.getStringExtra(SHOT_ID)
        val entry = id?.let(journal::find)
        if (entry == null) { HoyiUi.label(this, body, getString(R.string.journal_missing), 17); return }
        val observation = entry.observation
        val header = (body.tag as BeanPageRegions).header
        val words = header.getChildAt(1) as LinearLayout
        style.visual.add(words, style.visual.text(journalCurve(observation.curveId) + " · " + journalDate(observation.startedAtMs),
            if (style.visual.studio) TaskProductVisualStyle.Type(13, 400, 19) else TaskProductVisualStyle.auxiliary, "full-text-details", true),
            if (style.visual.studio) 4 else 8)
        val outcome = ObservationFlow(style)
        val metricValues = listOf(
            Triple(observation.historySummary().timingLabel, observation.historySummary().timingValue,
                getString(R.string.journal_seconds, "").trim()),
            Triple(R.string.history_end_scale, observation.weightHundredthsGram?.let { BigDecimal.valueOf(it.toLong(), 2).stripTrailingZeros().toPlainString() },
                getString(R.string.journal_grams, "").trim()),
        )
        metricValues.forEachIndexed { index, (label, value, unit) ->
            val cell = style.visual.column()
            outcome.addView(cell, LinearLayout.LayoutParams(-2, -2))
            val qty = style.visual.quantity(value ?: "—", if (value == null) null else unit,
                TaskProductVisualStyle.shareMetric, "product/form/review/observed-$index")
            if (style.visual.studio) {
                (qty.getChildAt(0) as? android.widget.TextView)?.fontFeatureSettings = "tnum"
            }
            style.visual.add(cell, qty)
            style.visual.add(cell, style.visual.text(getString(label),
                if (style.visual.studio) TaskProductVisualStyle.Type(12, 400, 17) else TaskProductVisualStyle.auxiliary, secondary = true))
        }
        outcome.addView(style.visual.text(journalStatus(observation.status),
            if (style.visual.studio) TaskProductVisualStyle.Type(13, 500, 18) else TaskProductVisualStyle.auxiliary.copy(weight = 500),
            "product/form/review/observed-status").apply {
            if (style.visual.studio) {
                val tone = when (observation.status) {
                    "ENDED" -> ScaleStatusTone.LIVE
                    "UNKNOWN" -> ScaleStatusTone.CAUTION
                    else -> ScaleStatusTone.INACTIVE
                }
                ScaleStudioChrome.applyFreshnessBadge(this, style.visual, tone)
                if (observation.status == "UNKNOWN") setTextColor(getColor(R.color.mobile_danger))
            } else {
                setTextColor(if (observation.status == "UNKNOWN") getColor(R.color.mobile_danger) else style.visual.accent)
            }
        })
        val back = header.getChildAt(0)
        val tools = (2 until header.childCount).map(header::getChildAt)
        header.removeAllViews()
        header.orientation = LinearLayout.VERTICAL
        header.addView(ReviewHeaderLayout(style, back, words, outcome, tools), LinearLayout.LayoutParams(-1, -2))
        if (style.visual.studio) {
            header.setPadding(style.dp(6), style.dp(6), style.dp(10), style.dp(6))
            (header.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = style.dp(12)
            header.background = null
            header.keepOwnBackdropTreatment()
        }
        if (observation.status == "UNKNOWN") style.visual.add(body, style.visual.text(getString(R.string.history_unknown_warning),
            TaskProductVisualStyle.auxiliary).apply {
            setTextColor(getColor(R.color.mobile_danger))
            if (style.visual.studio) {
                setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                background = ScaleStudioChrome.cardBackground(style.visual, photo = false, compact = true)
                keepOwnBackdropTreatment()
                (layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = style.dp(10)
            }
        })
        if (!style.visual.studio) style.visual.divider(body, 0, 8)
        aiDraftToken = intent.getStringExtra(AI_DRAFT)
        val aiProposal = if (savedInstanceState == null && aiDraftToken != null) {
            AiActionEditorDrafts.getReview(aiDraftToken)?.takeIf { it.available() && it.proposal.shotId == entry.observation.id }?.proposal
        } else null
        if (savedInstanceState == null && aiDraftToken != null && aiProposal == null) {
            AiActionEditorDrafts.removeReview(aiDraftToken)
            showExpiredDraftDialog(finishOnDismiss = true)
            return
        }
        aiPrefilled = savedInstanceState?.getBoolean("aiPrefilled") ?: (aiProposal != null)
        if (aiPrefilled) {
            val expiredAfterRestore = aiDraftToken != null && AiActionEditorDrafts.getReview(aiDraftToken)?.available() != true
            style.visual.add(body, style.visual.text(
                getString(if (expiredAfterRestore) R.string.ai_action_draft_expired else R.string.ai_prefill_notice),
                TaskProductVisualStyle.auxiliary,
                "product/form/review/ai-prefill",
                secondary = !expiredAfterRestore,
            ).apply {
                if (expiredAfterRestore) setTextColor(getColor(R.color.mobile_danger))
            })
        }
        val seedNotes = aiProposal?.after ?: entry.notes
        val defaultSection = if (aiProposal != null) {
            val b = aiProposal.before; val a = aiProposal.after
            when {
                a.beanId != b.beanId || a.doseMg != b.doseMg -> 0
                a.grind != b.grind -> 1
                a.curveExpectation != b.curveExpectation -> 2
                a.taste != b.taste || a.rating != b.rating -> 3
                a.nextAdjustment != b.nextAdjustment -> 4
                else -> 0
            }
        } else 0
        section = savedInstanceState?.getInt("section") ?: defaultSection
        val sections = TaskReviewSections(this, body, listOf(R.string.journal_bean, R.string.journal_grind, R.string.journal_expectation, R.string.journal_taste, R.string.journal_next).map(::getString), section, style) { section = it }
        form = sections
        // Embedded shot chart + 4 KPIs card so the user sees the curve while filling the review.
        sections.chartHost.visibility = View.VISIBLE
        val chartHeader = style.visual.row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(style.visual.text(getString(R.string.review_chart_title),
                if (style.visual.studio) TaskProductVisualStyle.Type(15, 500, 22) else TaskProductVisualStyle.section),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(android.widget.Button(this@BrewReviewActivity).apply {
                text = getString(R.string.journal_detail)
                tag = "product/review/full-data"
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                includeFontPadding = false
                gravity = android.view.Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = TaskTypography.face(this@BrewReviewActivity, 500)
                setTextColor(style.visual.ink)
                minimumHeight = style.dp(36); minHeight = style.dp(36)
                minWidth = 0; minimumWidth = 0
                setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
                background = style.visual.shape(style.visual.page, true, 12)
                keepOwnBackdropTreatment()
                setOnClickListener {
                    beanDetails(journalCurve(entry.observation.curveId), journalObservationText(entry.observation))
                }
            }, LinearLayout.LayoutParams(-2, -2))
        }
        sections.chartHost.addView(chartHeader, LinearLayout.LayoutParams(-1, -2))
        val reviewChart = ShotChartView(this, ExtractionHistoryVisualStyle(this), embeddedHistory = true).apply {
            background = style.visual.shape(if (style.visual.studio) style.visual.page else style.visual.surface, true, 12)
            clipToOutline = true
            keepOwnBackdropTreatment()
            tag = "product/review/chart"
            contentDescription = getString(R.string.extraction_chart)
        }
        val chartLp = if (sections.portrait) {
            LinearLayout.LayoutParams(-1, style.dp(248)).apply { topMargin = style.dp(8) }
        } else {
            LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = style.dp(8) }
        }
        sections.chartHost.addView(reviewChart, chartLp)
        val kpiYield = style.visual.text(
            observation.weightHundredthsGram?.let {
                "${BigDecimal.valueOf(it.toLong(), 2).stripTrailingZeros().toPlainString()}g"
            } ?: "—", TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiDuration = style.visual.text(
            observation.historySummary().timingValue?.let { "${it}s" } ?: "—",
            TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiWater = style.visual.text("—", TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiRatio = style.visual.text("—", TaskProductVisualStyle.auxiliary, secondary = false)
        val kpiStrip = style.visual.row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            fun cell(labelRes: Int, valueView: android.widget.TextView, gapEnd: Boolean): LinearLayout =
                style.visual.column().apply {
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    setPadding(style.dp(4), style.dp(6), style.dp(4), style.dp(6))
                    background = style.visual.shape(style.visual.page, true, 10)
                    addView(style.visual.text(getString(labelRes), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                    })
                    addView(valueView.apply {
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = TaskTypography.face(this@BrewReviewActivity, 700)
                        fontFeatureSettings = "tnum"
                    })
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { if (gapEnd) marginEnd = style.dp(6) }
                }
            addView(cell(R.string.review_kpi_yield, kpiYield, true))
            addView(cell(R.string.review_kpi_duration, kpiDuration, true))
            addView(cell(R.string.review_kpi_water, kpiWater, true))
            addView(cell(R.string.review_kpi_ratio, kpiRatio, false))
        }
        sections.chartHost.addView(kpiStrip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        Thread({
            val loaded = runCatching { app.samples.load(observation.id) }.getOrNull()
            val persistedMarkers = runCatching { app.samples.loadStageMarkers(observation.id) }.getOrDefault(emptyList())
            reviewChart.post {
                if (isFinishing || isDestroyed) return@post
                val points = loaded.orEmpty()
                if (points.isNotEmpty()) {
                    val recovered = app.recoverViewedSampleCoverage(observation.historySummary(), points)
                    reviewChart.stageMarkersMs = when {
                        persistedMarkers.isNotEmpty() -> persistedMarkers.map { m -> m.elapsedMs }
                        CurveSequenceDocument.isSequenceId(observation.curveId) -> SequenceStageMarkers.fromPoints(points)
                        else -> emptyList()
                    }
                    reviewChart.points = points
                    recovered.timingValue?.let { kpiDuration.text = "${it}s" }
                    points.lastOrNull()?.waterTenthsMl?.let { water ->
                        kpiWater.text = "%.1fmL".format(Locale.ROOT, water / 10.0)
                    }
                }
            }
        }, "review-chart-reader").start()
        val card = sections.panels[0]
        val previousBean = entry.notes.beanId?.let { Bean(it, requireNotNull(entry.notes.beanName)) }
        val beans = (listOfNotNull(previousBean) + app.beanInventoryResult.getOrNull()?.batches().orEmpty()
            .filterNot { app.isBatchDeleted(it.batch.id) }
            .map { it.batch.bean }).distinctBy { it.id }
        selectedBeanId = if (savedInstanceState == null) seedNotes.beanId else savedInstanceState.getString("selectedBeanId")
        val beanLabel = style.label(HoyiUi.label(this, card, getString(R.string.journal_bean), 14), belowGap = true)
        val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val studioFieldFill = android.graphics.Color.parseColor(if (dark) "#222226" else "#F5F5F2")
        val studioFieldBorder = android.graphics.Color.parseColor(if (dark) "#34343A" else "#DFDFDB")
        fun studioFieldBackground(): android.graphics.drawable.StateListDrawable {
            fun box(fill: Int, stroke: Int, strokeDp: Float = 1f) = android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                cornerRadius = style.dp(12).toFloat()
                setStroke((strokeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
            }
            return android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), box(style.visual.disabled, style.visual.border))
                addState(intArrayOf(android.R.attr.state_focused), box(style.visual.surface, style.visual.accent, 1.5f))
                addState(intArrayOf(), box(studioFieldFill, studioFieldBorder))
            }
        }
        val select = Spinner(this).apply {
            this.id=android.view.View.generateViewId()
            beanLabel.labelFor=this.id
            adapter = style.choiceAdapter(listOf(getString(R.string.journal_no_bean)) + beans.map { app.beanDisplayNameFor(it.id, it.name) })
            minimumHeight = HoyiUi.dp(this@BrewReviewActivity, 52)
            if (style.visual.studio) {
                val base = android.graphics.drawable.GradientDrawable().apply {
                    setColor(studioFieldFill)
                    cornerRadius = style.dp(12).toFloat()
                    setStroke(style.dp(1), studioFieldBorder)
                }
                background = background?.let { android.graphics.drawable.LayerDrawable(arrayOf(base, it)) } ?: base
            }
            contentDescription = getString(R.string.journal_bean)
            card.addView(this)
        }
        val flavorSummary = style.visual.text("", TaskProductVisualStyle.auxiliary, "product/review/bean-flavor", secondary = true).apply {
            visibility = View.GONE
            setPadding(0, style.dp(6), 0, 0)
            card.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        var renderLastGrindHint: () -> Unit = {}
        fun renderSelectedBeanFlavor() {
            val flavor = app.beanFlavorFor(selectedBeanId)
            if (flavor.isNullOrBlank()) {
                flavorSummary.text = ""
                flavorSummary.visibility = View.GONE
            } else {
                flavorSummary.text = getString(R.string.beans_date_value, getString(R.string.beans_flavor), flavor)
                flavorSummary.visibility = View.VISIBLE
            }
            renderLastGrindHint()
        }
        select.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedBeanId = beans.getOrNull(position - 1)?.id
                renderSelectedBeanFlavor()
            }
        }
        select.setSelection(beans.indexOfFirst { it.id == selectedBeanId }.let { if (it < 0) 0 else it + 1 })
        renderSelectedBeanFlavor()
        fun field(key: String, label: Int, initial: String, numeric: Boolean = false, hintRes: Int? = null, singleLineText: Boolean = false) = beanInput(
            when (key) {
                "dose" -> sections.doseHost
                "grind" -> sections.panels[1]
                "expectation" -> sections.panels[2]
                "taste" -> sections.panels[3]
                "next" -> sections.panels[4]
                else -> sections.panels[0]
            }.apply { tag = "bean-full-field" },
            label,
            numeric,
            emphasizeLabel = true,
        ).also {
            fields[key] = it
            style.input(it, "review", key)
            if (style.visual.studio) {
                it.background = studioFieldBackground()
                if (!numeric && !singleLineText) it.setPaddingRelative(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                else it.setPaddingRelative(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                if (hintRes != null) it.setHint(hintRes)
            }
            val parent = it.parent as LinearLayout
            val labelView = (0 until parent.childCount).map { index -> parent.getChildAt(index) }
                .filterIsInstance<android.widget.TextView>().single { labelView -> labelView.labelFor == it.id }
            style.label(labelView)
            if (style.visual.studio) labelView.setPadding(0, 0, 0, style.dp(4))
            (labelView.layoutParams as LinearLayout.LayoutParams).topMargin = 0
            if (singleLineText) {
                it.inputType = InputType.TYPE_CLASS_TEXT
                it.setSingleLine(true)
                it.minimumHeight = style.dp(48); it.minHeight = style.dp(48)
                it.filters = arrayOf(InputFilter.LengthFilter(160))
            } else if (!numeric) {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                it.setSingleLine(false); it.minLines = 2; it.gravity = android.view.Gravity.TOP
                it.layoutParams = (it.layoutParams as LinearLayout.LayoutParams).apply { height = style.twoLineMinimum(it); weight = 0f }
                it.filters = arrayOf(InputFilter.LengthFilter(16000))
            } else {
                it.minimumHeight = style.dp(48); it.minHeight = style.dp(48)
            }
            it.setText(savedInstanceState?.getString(key) ?: initial)
            val length = it.text.length
            it.setSelection((savedInstanceState?.getInt("selectionStart:$key", 0) ?: 0).coerceIn(0, length),
                (savedInstanceState?.getInt("selectionEnd:$key", 0) ?: 0).coerceIn(0, length))
        }
        val dose = field("dose", R.string.journal_dose, seedNotes.doseMg?.let(BeanQuantity::formatGrams).orEmpty(), numeric = true)
        style.unit(dose, "g", "review", "dose")
        fun updateRatioKpi() {
            val weightHundredths = observation.weightHundredthsGram
            val doseMg = runCatching {
                dose.text.toString().trim().takeIf { it.isNotEmpty() }?.let(BeanQuantity::parseGrams)
            }.getOrNull()
            kpiRatio.text = if (weightHundredths != null && weightHundredths > 0 && doseMg != null && doseMg > 0L) {
                val ratio = (weightHundredths / 100.0) / (doseMg / 1000.0)
                "1:%.1f".format(Locale.ROOT, ratio)
            } else "—"
        }
        updateRatioKpi()
        dose.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = updateRatioKpi()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        val grind = field("grind", R.string.journal_grind, seedNotes.grind, hintRes = R.string.journal_grind_hint, singleLineText = true)
        val lastGrindHint = style.visual.text("", TaskProductVisualStyle.auxiliary, "product/review/last-grind-hint", secondary = true).apply {
            visibility = View.GONE
            setPadding(0, style.dp(5), 0, 0)
            sections.lastGrindHost.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        renderLastGrindHint = {
            val lastGrind = selectedBeanId?.let { app.lastGrindForBean(it) }
            if (lastGrind.isNullOrBlank()) {
                lastGrindHint.visibility = View.GONE
                lastGrindHint.text = ""
            } else {
                lastGrindHint.text = getString(R.string.review_last_grind_hint, lastGrind)
                lastGrindHint.visibility = View.VISIBLE
            }
        }
        renderLastGrindHint()
        // Quick flavor tags right above the Taste input for one-tap review notes.
        val tastePanel = sections.panels[3]
        val tasteTagSeparator = if (resources.configuration.locales.get(0)?.language == "zh") "、" else ", "
        val quickTagValues = listOf(
            R.string.review_tag_sour, R.string.review_tag_balanced, R.string.review_tag_bitter,
            R.string.review_tag_clean, R.string.review_tag_body, R.string.review_tag_sweet, R.string.review_tag_astringent,
        ).map(::getString)
        val quickTagRow = object : android.view.ViewGroup(this) {
            private val rows = mutableListOf<List<View>>()
            override fun onMeasure(w: Int, h: Int) {
                val maxW = View.MeasureSpec.getSize(w)
                val gap = style.dp(6)
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                rows.clear()
                var current = mutableListOf<View>()
                var used = 0
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    child.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST), free)
                    val need = if (current.isEmpty()) child.measuredWidth else gap + child.measuredWidth
                    if (current.isNotEmpty() && used + need > maxW) {
                        rows += current; current = mutableListOf(); used = 0
                    }
                    if (current.isNotEmpty()) used += gap
                    current += child; used += child.measuredWidth
                }
                if (current.isNotEmpty()) rows += current
                val totalH = rows.sumOf { r -> r.maxOf { it.measuredHeight } } + gap * (rows.size - 1).coerceAtLeast(0)
                setMeasuredDimension(maxW, totalH)
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val gap = style.dp(6)
                var y = 0
                rows.forEach { row ->
                    val rowH = row.maxOf { it.measuredHeight }
                    var x = 0
                    row.forEach { child ->
                        child.layout(x, y + (rowH - child.measuredHeight) / 2, x + child.measuredWidth, y + (rowH + child.measuredHeight) / 2)
                        x += child.measuredWidth + gap
                    }
                    y += rowH + gap
                }
            }
        }
        val taste = field("taste", R.string.journal_taste, seedNotes.taste, hintRes = R.string.journal_taste_hint)
        val quickTagChips = quickTagValues.map { tagText ->
            android.widget.Button(this).apply {
                text = tagText
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                includeFontPadding = false
                gravity = android.view.Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                minimumHeight = style.dp(32); minHeight = style.dp(32)
                minimumWidth = 0; minWidth = 0
                setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
                keepOwnBackdropTreatment()
            }.also { quickTagRow.addView(it) }
        }
        fun syncQuickTagStyles() {
            val current = taste.text.toString()
            quickTagChips.forEach { chip ->
                val active = current.contains(chip.text.toString())
                chip.setTextColor(if (active) style.visual.onAccent else style.visual.ink)
                chip.background = style.visual.shape(
                    if (active) style.visual.accent else style.visual.page,
                    !active,
                    999,
                )
            }
        }
        quickTagChips.forEach { chip ->
            chip.setOnClickListener {
                val tagText = chip.text.toString()
                val raw = taste.text.toString().trim()
                val updated = if (raw.contains(tagText)) {
                    raw.split("、", ",", "，")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && it != tagText }
                        .joinToString(tasteTagSeparator)
                } else if (raw.isEmpty()) tagText else "$raw$tasteTagSeparator$tagText"
                taste.setText(updated)
                taste.setSelection(updated.length)
                syncQuickTagStyles()
            }
        }
        taste.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = syncQuickTagStyles()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        syncQuickTagStyles()
        // 3-tier lightweight cup rating selector (1 = Unsatisfied, 3 = Okay, 5 = Satisfied);
        // preserve any synced 1..5 rating until the user explicitly selects or toggles a tier.
        selectedRating = if (savedInstanceState == null) {
            seedNotes.rating?.takeIf { it in 1..5 }
        } else {
            savedInstanceState.getInt("selectedRating", 0).takeIf { it in 1..5 }
        }
        val ratingLabel = style.visual.text(
            getString(R.string.review_rating_label),
            TaskProductVisualStyle.auxiliary,
            "product/review/rating-label",
            secondary = true,
        )
        val ratingRow = style.visual.row("product/review/rating-row").apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val ratingTiers = listOf(
            1 to R.string.review_rating_bad,
            3 to R.string.review_rating_ok,
            5 to R.string.review_rating_good,
        )
        val ratingButtons = linkedMapOf<Int, Pair<android.widget.Button, ReviewMoodIconDrawable>>()
        fun syncRatingButtons() {
            ratingButtons.forEach { (tier, pair) ->
                val (btn, icon) = pair
                val active = selectedRating == tier
                val fg = if (active) style.visual.onPrimary else style.visual.ink
                btn.isSelected = active
                btn.setTextColor(fg)
                icon.setTintColor(fg)
                btn.background = style.visual.shape(
                    if (active) style.visual.primary else style.visual.page,
                    outline = !active,
                    radius = 999,
                )
            }
        }
        ratingTiers.forEachIndexed { idx, (tier, labelRes) ->
            val moodIcon = ReviewMoodIconDrawable(this, tier, style.visual.ink, sizeDp = 18)
            val btn = android.widget.Button(this).apply {
                tag = "product/review/rating/$tier"
                text = getString(labelRes)
                isAllCaps = false
                stateListAnimator = null
                elevation = 0f
                includeFontPadding = false
                gravity = android.view.Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = TaskTypography.face(this@BrewReviewActivity, 500)
                minimumHeight = style.dp(48)
                minHeight = style.dp(48)
                minimumWidth = 0
                minWidth = 0
                compoundDrawablePadding = style.dp(6)
                setCompoundDrawablesRelativeWithIntrinsicBounds(moodIcon, null, null, null)
                setPadding(style.dp(10), style.dp(6), style.dp(10), style.dp(6))
                keepOwnBackdropTreatment()
                setOnClickListener {
                    selectedRating = if (selectedRating == tier) null else tier
                    syncRatingButtons()
                }
            }
            ratingButtons[tier] = btn to moodIcon
            ratingRow.addView(
                btn,
                LinearLayout.LayoutParams(0, -2, 1f).apply { if (idx > 0) marginStart = style.dp(8) },
            )
        }
        syncRatingButtons()

        val quickTagLabel = style.visual.text(getString(R.string.review_quick_tags_label),
            TaskProductVisualStyle.auxiliary, secondary = true).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        // Insert rating selector and quick tag chips right after the taste label and before the taste EditText.
        val tasteIndex = tastePanel.indexOfChild(taste).coerceAtLeast(0)
        tastePanel.addView(ratingLabel, tasteIndex, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(4) })
        tastePanel.addView(ratingRow, tasteIndex + 1, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })
        tastePanel.addView(quickTagLabel, tasteIndex + 2, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(4) })
        tastePanel.addView(quickTagRow, tasteIndex + 3, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
        val next = field("next", R.string.journal_next, seedNotes.nextAdjustment, hintRes = R.string.journal_next_hint)
        val expectation = field("expectation", R.string.journal_expectation, seedNotes.curveExpectation, hintRes = R.string.journal_expectation_hint)
        val expectationPanel = sections.panels[2]
        val expectationChildren = (0 until expectationPanel.childCount).map { expectationPanel.getChildAt(it) }
        expectationExpanded = savedInstanceState?.getBoolean("expectationExpanded")
            ?: (seedNotes.curveExpectation.isNotBlank() || aiPrefilled)
        val expectationToggle = android.widget.Button(this).apply {
            tag = "product/review/expectation-toggle"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            includeFontPadding = false
            gravity = android.view.Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(this@BrewReviewActivity, 500)
            setTextColor(style.visual.ink)
            minimumHeight = style.dp(36); minHeight = style.dp(36)
            minWidth = 0; minimumWidth = 0
            setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
            background = style.visual.shape(style.visual.page, true, 12)
            keepOwnBackdropTreatment()
        }
        fun applyExpectationVisibility() {
            expectationToggle.text = getString(if (expectationExpanded) R.string.review_expectation_toggle_hide else R.string.review_expectation_toggle_show)
            expectationChildren.forEach { it.visibility = if (expectationExpanded) View.VISIBLE else View.GONE }
        }
        expectationToggle.setOnClickListener {
            expectationExpanded = !expectationExpanded
            applyExpectationVisibility()
        }
        expectationPanel.addView(expectationToggle, 0, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(6) })
        applyExpectationVisibility()
        sections.fitMultiline(listOf(expectation, taste, next))
        sections.restore(savedInstanceState, fields)
        fun currentFormFingerprint(): String = UnsavedFormGuard.fingerprint(
            listOf(
                selectedBeanId,
                selectedRating?.toString(),
                dose.text.toString(),
                grind.text.toString(),
                taste.text.toString(),
                next.text.toString(),
                expectation.text.toString(),
            ),
        )
        initialFormFingerprint = savedInstanceState?.getString("initialFormFingerprint") ?: currentFormFingerprint()
        fun requestExit() {
            if (isFinishing || discardDialog?.isShowing == true) return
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
        (header.getChildAt(0) as? View)?.setOnClickListener { requestExit() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestExit()
        })
        val error = style.error(beanError(body))
        val footer = beanActions(body)
        val narrowPhone = resources.configuration.screenWidthDp < 480
        val labelPrinterBound = app.labelPrinters.preferences.current().isBound
        val actionRow = style.visual.row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val cancelBtn = style.visual.action(actionRow, getString(R.string.beans_cancel), "product/form/review/cancel", top = 0) { requestExit() }.apply {
            val heightPx = style.dp(48)
            minHeight = heightPx; minimumHeight = heightPx
            if (style.visual.studio) {
                ScaleStudioChrome.styleTimerReset(this, style.visual)
                minWidth = style.dp(if (narrowPhone) 0 else 88)
            }
            setSingleLine(true)
            maxLines = 1
            layoutParams = if (narrowPhone) {
                LinearLayout.LayoutParams(0, heightPx, 1f).apply { marginEnd = style.dp(8) }
            } else {
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(if (style.visual.studio) 10 else 8) }
            }
        }
        val saveAndPrint = style.visual.action(actionRow, getString(R.string.label_print_review_save_and_print), "product/form/review/save-and-print", outline = true, top = 0) {}.apply {
            val heightPx = style.dp(48)
            minHeight = heightPx; minimumHeight = heightPx
            if (narrowPhone) {
                text = ""
                contentDescription = getString(R.string.label_print_review_save_and_print)
                tooltipText = contentDescription
                minWidth = heightPx; minimumWidth = heightPx
                setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
                compoundDrawablePadding = 0
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    HomeVisualIcon.drawable(context, "print", currentTextColor, currentTint = { currentTextColor }),
                    null, null, null,
                )
                visibility = if (labelPrinterBound) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(heightPx, heightPx).apply { marginEnd = style.dp(8) }
            } else {
                HomeVisualIcon.buttonIcon(this, "print")
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(if (style.visual.studio) 10 else 8) }
            }
        }
        val save = style.visual.action(actionRow, getString(R.string.journal_save), "product/form/review/save", primary = true, top = 0) {}.apply {
            val heightPx = style.dp(48)
            minHeight = heightPx; minimumHeight = heightPx
            setSingleLine(true)
            maxLines = 1
            if (style.visual.studio) {
                minWidth = style.dp(if (narrowPhone) 0 else 112)
                setPadding(style.dp(if (narrowPhone) 14 else 22), style.dp(8), style.dp(if (narrowPhone) 14 else 22), style.dp(8))
            }
            layoutParams = if (narrowPhone) {
                LinearLayout.LayoutParams(0, heightPx, 1f)
            } else {
                LinearLayout.LayoutParams(-2, -2)
            }
        }
        if (narrowPhone) {
            actionRow.layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val notice = style.visual.text(getString(R.string.journal_subtitle),
            if (style.visual.studio) TaskProductVisualStyle.Type(13, 400, 19) else TaskProductVisualStyle.auxiliary, "review-save-scope", true)
        val footerBar = style.footer(notice, actionRow, "review", topRule = !style.visual.studio)
        if (style.visual.studio) {
            footerBar.setPadding(style.dp(14), style.dp(10), style.dp(12), style.dp(10))
            footerBar.keepOwnBackdropTreatment()
            footer.keepOwnBackdropTreatment()
            (footer.layoutParams as? LinearLayout.LayoutParams)?.topMargin = style.dp(12)
        }
        footer.addView(footerBar, LinearLayout.LayoutParams(-1, -2))
        if (style.visual.studio) {
            var showingPhoto = false
            fun applyChrome(photo: Boolean) {
                header.background = if (photo) ScaleStudioChrome.cardBackground(style.visual, photo = true, compact = true) else null
                footerBar.background = if (photo) ScaleStudioChrome.cardBackground(style.visual, photo = true, compact = true) else null
                sections.setWallpaperActive(photo)
            }
            applyChrome(false)
            body.observeActiveWallpaper(app.pageBackgrounds) { photo ->
                if (showingPhoto == photo) return@observeActiveWallpaper
                showingPhoto = photo
                applyChrome(photo)
            }
        }
        fun performSave(openLabelSticker: Boolean) {
            val available = app.journalResult.getOrNull()
            if (available == null) { error.setText(R.string.journal_unavailable); save.isEnabled = false; saveAndPrint.isEnabled = false; return }
            val doseMg = runCatching { dose.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                BeanQuantity.parseGrams(it).also { mg -> require(mg > 0) }
            } }.getOrElse { sections.jumpTo(0); error.setText(R.string.journal_bad_dose); return }
            val bean = beans.find { it.id == selectedBeanId }
            val resolvedBeanName = bean?.let { app.beanDisplayNameFor(it.id, it.name) }
            val notes = BrewJournal.Notes(bean?.id, resolvedBeanName, doseMg, grind.text.toString().trim(),
                expectation.text.toString().trim(), taste.text.toString().trim(), next.text.toString().trim(),
                rating = selectedRating, notesUpdatedAtMs = entry.notes.notesUpdatedAtMs)
            save.isEnabled = false
            saveAndPrint.isEnabled = false
            val savedOk = if (aiDraftToken != null) {
                val draft = AiActionEditorDrafts.getReview(aiDraftToken)
                if (draft == null || !draft.available()) {
                    error.setText(R.string.ai_action_draft_expired)
                    showExpiredDraftDialog(finishOnDismiss = false)
                    return
                }
                val result = runCatching { draft.saveFromEditor(notes, available) }
                if (result.isSuccess && result.getOrNull() == false) {
                    error.setText(R.string.ai_action_draft_expired)
                    showExpiredDraftDialog(finishOnDismiss = false)
                    return
                }
                result.isSuccess
            } else {
                runCatching { available.editUserNotes(entry.observation.id, notes) }.isSuccess
            }
            if (savedOk) {
                if (notes != entry.notes) {
                    val analyticsEntry = intent.getStringExtra(ANALYTICS_ENTRY)
                        ?: if (aiDraftToken != null) "ai_chat" else "history"
                    app.analytics.trackBrewNoteSaved(
                        entry = analyticsEntry,
                        hasRating = notes.rating != null,
                        hasNextTip = notes.nextAdjustment.isNotBlank() || notes.taste.isNotBlank(),
                        hasBean = !notes.beanId.isNullOrBlank() || !notes.beanName.isNullOrBlank(),
                    )
                }
                if (bean != null) {
                    runCatching {
                        val meta = app.beanMetadataResult.getOrThrow()
                        val nowMs = System.currentTimeMillis()
                        if (notes.grind.isNotBlank()) meta.setLastGrind(bean.id, notes.grind)
                        if (doseMg != null && doseMg > 0L) meta.setDefaultDoseMg(bean.id, doseMg, updatedAtMs = nowMs)
                    }
                }
                AiActionEditorDrafts.removeReview(aiDraftToken)
                if (openLabelSticker) {
                    startActivity(LabelPrintActivity.intentForShot(this, entry.observation.id, LabelTemplateId.AI_CUP_STICKER))
                }
                finish()
            }
            else { error.setText(R.string.journal_save_failed); save.isEnabled = true; saveAndPrint.isEnabled = true }
        }
        save.setOnClickListener { performSave(openLabelSticker = false) }
        saveAndPrint.setOnClickListener { performSave(openLabelSticker = true) }
    }
    private var expiredDialog: android.app.AlertDialog? = null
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
        if (isFinishing) AiActionEditorDrafts.removeReview(aiDraftToken)
        expiredDialog?.dismiss()
        expiredDialog = null
        discardDialog?.dismiss()
        discardDialog = null
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("initialFormFingerprint", initialFormFingerprint)
        outState.putBoolean("aiPrefilled", aiPrefilled)
        outState.putString("selectedBeanId", selectedBeanId)
        outState.putInt("selectedRating", selectedRating ?: 0)
        outState.putInt("section", section)
        outState.putBoolean("expectationExpanded", expectationExpanded)
        form?.save(outState, fields)
        fields.forEach { (key, field) ->
            outState.putString(key, field.text.toString())
            outState.putInt("selectionStart:$key", field.selectionStart)
            outState.putInt("selectionEnd:$key", field.selectionEnd)
        }
    }
}

internal fun ShotHistory.Entry.journalObservation() = BrewJournal.Observation(
    id, curveId, startedAtMs, endedAtMs, elapsedMs, status.name, reason, weightHundredthsGram,
    observedMachineElapsedSeconds, timingEvidenceVersion, observedSampleCoverageMs, machineTimingInterrupted,
    slot = slot?.takeIf { it == ShotHistory.RIGHT_LEVER_SLOT && !ShotHistory.isPassiveCurveId(curveId) },
)
internal fun BrewJournal.Observation.historySummary() = ShotHistory.Entry(id, curveId, startedAtMs, endedAtMs, elapsedMs, ShotHistory.Status.valueOf(status), reason, weightHundredthsGram, slot = slot, observedMachineElapsedSeconds = observedMachineElapsedSeconds, timingEvidenceVersion = timingEvidenceVersion, observedSampleCoverageMs = observedSampleCoverageMs, machineTimingInterrupted = machineTimingInterrupted)
internal fun ThemedActivity.journal(body: LinearLayout): BrewJournal? = (application as MobileApplication).journalResult.getOrNull().also {
    if (it == null) HoyiUi.label(this, HoyiUi.card(this, body), getString(R.string.journal_unavailable), 17, true)
}
internal fun ThemedActivity.journalStatus(value: String): String = getString(when (value) {
    "STARTING" -> R.string.extraction_state_starting
    "RUNNING" -> R.string.extraction_state_running
    "STOP_REQUESTED" -> R.string.history_status_stop_requested
    "ENDED" -> R.string.history_status_ended
    "NOT_STARTED" -> R.string.history_status_not_started
    else -> R.string.extraction_state_unknown
})
internal fun ThemedActivity.journalDate(value: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(value))
internal fun ThemedActivity.journalCurve(id: String): String = when (id) {
    ShotHistory.MANUAL_CURVE_ID -> getString(R.string.extraction_manual_label)
    ShotHistory.LEVER_AUTO_CURVE_ID -> getString(R.string.lever_auto_label)
    else -> runCatching { (application as MobileApplication).historicalCurveName(id) }.getOrNull() ?: id
}
internal fun ThemedActivity.journalField(parent: LinearLayout, label: Int, value: String?) {
    HoyiUi.label(this, parent, getString(R.string.journal_field_value, getString(label), value?.takeIf { it.isNotEmpty() } ?: getString(R.string.journal_optional)), 16)
        .setPadding(0, HoyiUi.dp(this, 10), 0, 0)
}
internal fun ThemedActivity.journalSummary(parent: LinearLayout, shot: BrewJournal.Observation): LinearLayout {
    val card = HoyiUi.card(this, parent, journalCurve(shot.curveId))
    journalField(card, R.string.journal_state, journalStatus(shot.status))
    journalField(card, R.string.journal_started, journalDate(shot.startedAtMs))
    journalField(card, R.string.journal_ended, shot.endedAtMs?.let { journalDate(it) })
    journalField(card, shot.historySummary().timingLabel, shot.historySummary().timingValue?.let { "$it s" })
    if ((shot.timingEvidenceVersion > 0 || shot.observedSampleCoverageMs != null)) journalField(card, R.string.history_record_elapsed, shot.elapsedMs?.let { "%.1f s".format(Locale.ROOT, it / 1000.0) })
    journalField(card, R.string.journal_weight, shot.weightHundredthsGram?.let { getString(R.string.journal_grams, BigDecimal.valueOf(it.toLong(), 2).stripTrailingZeros().toPlainString()) })
    if (shot.status == "UNKNOWN") HoyiUi.label(this, card, getString(R.string.history_unknown_warning), 15, true)
    return card
}
internal fun ThemedActivity.journalNotes(parent: LinearLayout, notes: BrewJournal.Notes) {
    journalField(parent, R.string.journal_bean, notes.beanName)
    (application as MobileApplication).beanFlavorFor(notes.beanId)?.let { flavor ->
        journalField(parent, R.string.beans_flavor, flavor)
    }
    journalField(parent, R.string.journal_dose, notes.doseMg?.let { getString(R.string.journal_grams, BeanQuantity.formatGrams(it)) })
    journalField(parent, R.string.journal_grind, notes.grind)
    journalField(parent, R.string.journal_expectation, notes.curveExpectation)
    journalField(parent, R.string.journal_taste, notes.taste)
    journalField(parent, R.string.journal_next, notes.nextAdjustment)
}

internal fun ThemedActivity.journalObservationText(shot: BrewJournal.Observation): String = buildString {
    append(getString(R.string.journal_state)).append(": ").append(journalStatus(shot.status))
    append("\n").append(getString(R.string.journal_started)).append(": ").append(journalDate(shot.startedAtMs))
    append("\n").append(getString(R.string.journal_ended)).append(": ").append(shot.endedAtMs?.let { journalDate(it) } ?: getString(R.string.journal_optional))
    append("\n").append(shotTimingSummary(shot.historySummary()))
    if ((shot.timingEvidenceVersion > 0 || shot.observedSampleCoverageMs != null)) append("\n").append(shotRecordElapsed(shot.historySummary()))
    append("\n").append(getString(R.string.journal_weight)).append(": ").append(shot.weightHundredthsGram?.let { getString(R.string.journal_grams, BigDecimal.valueOf(it.toLong(), 2).stripTrailingZeros().toPlainString()) } ?: getString(R.string.journal_optional))
    if (shot.status == "UNKNOWN") append("\n").append(getString(R.string.history_unknown_warning))
}
