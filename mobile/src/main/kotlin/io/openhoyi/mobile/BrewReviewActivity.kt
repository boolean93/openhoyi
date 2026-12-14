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
    }
    private var aiDraftToken: String? = null
    private var aiPrefilled = false
    private val fields = linkedMapOf<String, EditText>()
    private var selectedBeanId: String? = null
    private var section = 0
    private var form: TaskReviewSections? = null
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
            android.widget.Toast.makeText(this, R.string.ai_action_draft_expired, android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        aiPrefilled = savedInstanceState?.getBoolean("aiPrefilled") ?: (aiProposal != null)
        if (aiPrefilled) {
            style.visual.add(body, style.visual.text(getString(R.string.ai_prefill_notice),
                TaskProductVisualStyle.auxiliary, "product/form/review/ai-prefill", true))
        }
        val seedNotes = aiProposal?.after ?: entry.notes
        val defaultSection = if (aiProposal != null) {
            val b = aiProposal.before; val a = aiProposal.after
            when {
                a.beanId != b.beanId || a.doseMg != b.doseMg -> 0
                a.grind != b.grind -> 1
                a.curveExpectation != b.curveExpectation -> 2
                a.taste != b.taste -> 3
                a.nextAdjustment != b.nextAdjustment -> 4
                else -> 0
            }
        } else 0
        section = savedInstanceState?.getInt("section") ?: defaultSection
        val sections = TaskReviewSections(this, body, listOf(R.string.journal_bean, R.string.journal_grind, R.string.journal_expectation, R.string.journal_taste, R.string.journal_next).map(::getString), section, style) { section = it }
        form = sections
        val card = sections.panels[0]
        val previousBean = entry.notes.beanId?.let { Bean(it, requireNotNull(entry.notes.beanName)) }
        val beans = (listOfNotNull(previousBean) + app.beanInventoryResult.getOrNull()?.batches().orEmpty().map { it.batch.bean }).distinctBy { it.id }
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
            adapter = style.choiceAdapter(listOf(getString(R.string.journal_no_bean)) + beans.map { it.name })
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
        fun renderSelectedBeanFlavor() {
            val flavor = app.beanFlavorFor(selectedBeanId)
            if (flavor.isNullOrBlank()) {
                flavorSummary.text = ""
                flavorSummary.visibility = View.GONE
            } else {
                flavorSummary.text = getString(R.string.beans_date_value, getString(R.string.beans_flavor), flavor)
                flavorSummary.visibility = View.VISIBLE
            }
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
        fun field(key: String, label: Int, initial: String, numeric: Boolean = false, hintRes: Int? = null) = beanInput(sections.panels[when (key) { "grind" -> 1; "expectation" -> 2; "taste" -> 3; "next" -> 4; else -> 0 }].apply { tag = "bean-full-field" }, label, numeric, emphasizeLabel=true).also {
            fields[key] = it
            style.input(it, "review", key)
            if (style.visual.studio) {
                it.background = studioFieldBackground()
                if (!numeric) it.setPaddingRelative(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
                else it.setPaddingRelative(style.dp(14), style.dp(8), style.dp(14), style.dp(8))
                if (hintRes != null) it.setHint(hintRes)
            }
            val parent = it.parent as LinearLayout
            val labelView = (0 until parent.childCount).map { index -> parent.getChildAt(index) }
                .filterIsInstance<android.widget.TextView>().single { labelView -> labelView.labelFor == it.id }
            style.label(labelView)
            if (style.visual.studio) labelView.setPadding(0, 0, 0, style.dp(6))
            (labelView.layoutParams as LinearLayout.LayoutParams).topMargin = if (key == "dose") style.dp(if (style.visual.studio) 12 else 16) else 0
            if (!numeric) { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; it.setSingleLine(false); it.minLines = 2; it.gravity = android.view.Gravity.TOP; it.layoutParams = (it.layoutParams as LinearLayout.LayoutParams).apply { height = style.twoLineMinimum(it); weight = 0f }; it.filters = arrayOf(InputFilter.LengthFilter(16000)) }
            it.setText(savedInstanceState?.getString(key) ?: initial)
            val length = it.text.length
            it.setSelection((savedInstanceState?.getInt("selectionStart:$key", 0) ?: 0).coerceIn(0, length),
                (savedInstanceState?.getInt("selectionEnd:$key", 0) ?: 0).coerceIn(0, length))
        }
        val dose = field("dose", R.string.journal_dose, seedNotes.doseMg?.let(BeanQuantity::formatGrams).orEmpty(), true)
        style.unit(dose, "g", "review", "dose")
        val grind = field("grind", R.string.journal_grind, seedNotes.grind, hintRes = R.string.journal_grind_hint)
        HoyiUi.button(this, sections.panels[1], getString(R.string.journal_detail)) {
            beanDetails(journalCurve(entry.observation.curveId), journalObservationText(entry.observation))
        }.apply {
            if (style.visual.studio) {
                ScaleStudioChrome.styleTimerReset(this, style.visual)
                HomeVisualIcon.buttonIcon(this, "history", iconSizeDp = 18, strokeDp = 1.4f)
                (layoutParams as? LinearLayout.LayoutParams)?.topMargin = style.dp(14)
            } else {
                style.visual.button(this, outline = false)
                HomeVisualIcon.buttonIcon(this, "history")
            }
        }
        val expectation = field("expectation", R.string.journal_expectation, seedNotes.curveExpectation, hintRes = R.string.journal_expectation_hint)
        val taste = field("taste", R.string.journal_taste, seedNotes.taste, hintRes = R.string.journal_taste_hint)
        val next = field("next", R.string.journal_next, seedNotes.nextAdjustment, hintRes = R.string.journal_next_hint)
        sections.fitMultiline(listOf(grind, expectation, taste, next))
        sections.restore(savedInstanceState, fields)
        val error = style.error(beanError(body))
        val footer = beanActions(body)
        val actionRow = style.visual.row()
        style.visual.action(actionRow, getString(R.string.beans_cancel), "product/form/review/cancel", top = 0) { finish() }.apply {
            if (style.visual.studio) {
                ScaleStudioChrome.styleTimerReset(this, style.visual)
                minWidth = style.dp(88)
            }
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(if (style.visual.studio) 10 else 8) }
        }
        val save = style.visual.action(actionRow, getString(R.string.journal_save), "product/form/review/save", primary = true, top = 0) {}.apply {
            if (style.visual.studio) {
                val heightPx = style.dp(48)
                minHeight = heightPx; minimumHeight = heightPx; minWidth = style.dp(112)
                setPadding(style.dp(22), style.dp(8), style.dp(22), style.dp(8))
            }
            layoutParams = LinearLayout.LayoutParams(-2, -2)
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
        save.setOnClickListener {
            val available = app.journalResult.getOrNull()
            if (available == null) { error.setText(R.string.journal_unavailable); save.isEnabled = false; return@setOnClickListener }
            val doseMg = runCatching { dose.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                BeanQuantity.parseGrams(it).also { mg -> require(mg > 0) }
            } }.getOrElse { sections.jumpTo(0); error.setText(R.string.journal_bad_dose); return@setOnClickListener }
            val bean = beans.find { it.id == selectedBeanId }
            val notes = BrewJournal.Notes(bean?.id, bean?.name, doseMg, grind.text.toString().trim(),
                expectation.text.toString().trim(), taste.text.toString().trim(), next.text.toString().trim())
            save.isEnabled = false
            if (runCatching { available.edit(entry.observation.id, notes) }.isSuccess) {
                if (bean != null) {
                    runCatching {
                        val meta = app.beanMetadataResult.getOrThrow()
                        if (notes.grind.isNotBlank()) meta.setLastGrind(bean.id, notes.grind)
                        if (doseMg != null && doseMg > 0L) meta.setDefaultDoseMg(bean.id, doseMg)
                    }
                }
                AiActionEditorDrafts.removeReview(aiDraftToken)
                finish()
            }
            else { error.setText(R.string.journal_save_failed); save.isEnabled = true }
        }
    }
    override fun onDestroy() {
        if (isFinishing) AiActionEditorDrafts.removeReview(aiDraftToken)
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("aiPrefilled", aiPrefilled)
        outState.putString("selectedBeanId", selectedBeanId)
        outState.putInt("section", section)
        form?.save(outState, fields)
        fields.forEach { (key, field) ->
            outState.putString(key, field.text.toString())
            outState.putInt("selectionStart:$key", field.selectionStart)
            outState.putInt("selectionEnd:$key", field.selectionEnd)
        }
    }
}

internal fun ShotHistory.Entry.journalObservation() = BrewJournal.Observation(id, curveId, startedAtMs, endedAtMs, elapsedMs, status.name, reason, weightHundredthsGram, observedMachineElapsedSeconds, timingEvidenceVersion, observedSampleCoverageMs, machineTimingInterrupted)
internal fun BrewJournal.Observation.historySummary() = ShotHistory.Entry(id, curveId, startedAtMs, endedAtMs, elapsedMs, ShotHistory.Status.valueOf(status), reason, weightHundredthsGram, observedMachineElapsedSeconds = observedMachineElapsedSeconds, timingEvidenceVersion = timingEvidenceVersion, observedSampleCoverageMs = observedSampleCoverageMs, machineTimingInterrupted = machineTimingInterrupted)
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
