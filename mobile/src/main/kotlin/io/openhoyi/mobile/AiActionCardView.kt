package io.openhoyi.mobile

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import java.text.DateFormat
import java.util.Date

/** Display-only native proposal card for beans, sequences and brew review drafts. */
internal class AiActionCardView(
    context: Context,
    card: AiActionCard,
    style: TaskProductVisualStyle,
    english: Boolean,
    resolveCurveName: (String) -> String = { it },
    onReview: (() -> Unit)? = null,
    committed: Boolean = false,
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        tag = "ai/action-card/${card.kind.name.lowercase()}"
        setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        background = style.shape(style.surface, true, 12)
        keepOwnBackdropTreatment()

        fun words(en: String, zh: String) = if (english) en else zh
        fun addRow(text: String, type: TaskProductVisualStyle.Type = TaskProductVisualStyle.body, secondary: Boolean = false, topDp: Int = 4) {
            addView(style.text(text, type, secondary = secondary), LayoutParams(-1, -2).apply { topMargin = style.dp(topDp) })
        }

        val badgeText = when (card.kind) {
            AiActionCard.Kind.BEAN_CREATE -> words("New bean draft", "新豆入库草稿")
            AiActionCard.Kind.BEAN_ADD_BATCH -> words("New batch draft", "新增批次草稿")
            AiActionCard.Kind.BEAN_FLAVOR -> words("Flavor note draft", "风味备注草稿")
            AiActionCard.Kind.BEAN_EDIT -> words("Edit bean draft", "编辑豆档案草稿")
            AiActionCard.Kind.SEQUENCE_CREATE -> words("New sequence draft", "新建编排草稿")
            AiActionCard.Kind.SEQUENCE_REPLACE -> words("Edit sequence draft", "修改编排草稿")
            AiActionCard.Kind.SEQUENCE_COPY_PRESET -> words("Save-as sequence draft", "另存编排草稿")
            AiActionCard.Kind.BREW_REVIEW -> words("Brew review draft", "复盘笔记草稿")
        }
        val titleText = when (card.domain) {
            AiActionCard.Domain.BEAN -> card.beanProposal()?.beanName.orEmpty()
            AiActionCard.Domain.SEQUENCE -> card.sequenceProposal()?.after?.name.orEmpty()
            AiActionCard.Domain.BREW_REVIEW -> card.reviewProposal()?.let { p ->
                val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(p.startedAtMs))
                "${resolveCurveName(p.curveId)} · $date"
            }.orEmpty()
        }

        val badge = style.text(badgeText, TaskProductVisualStyle.auxiliary).apply {
            setTextColor(style.accent)
            background = style.shape(style.selected, radius = 20)
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
        }
        val header = object : LinearLayout(context) {
            init { gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                for (index in 0 until childCount) getChildAt(index).measure(free, free)
                val inline = View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED ||
                    getChildAt(0).measuredWidth + getChildAt(1).measuredWidth + style.dp(8) <= View.MeasureSpec.getSize(widthMeasureSpec)
                orientation = if (inline) HORIZONTAL else VERTICAL
                (getChildAt(0).layoutParams as LayoutParams).width = if (inline) -2 else -1
                (getChildAt(1).layoutParams as LayoutParams).apply {
                    marginStart = if (inline) style.dp(8) else 0
                    topMargin = if (inline) 0 else style.dp(4)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(style.text(titleText, TaskProductVisualStyle.compactMetric), LayoutParams(-2, -2))
            addView(badge, LayoutParams(-2, -2))
        }
        addView(header, LayoutParams(-1, -2))

        when (card.domain) {
            AiActionCard.Domain.BEAN -> card.beanProposal()?.let { p ->
                fun statusWord(code: String?): String = when (code?.uppercase()) {
                    BeanMetadataStore.STATUS_STOCK -> words("In Stock", "在库")
                    BeanMetadataStore.STATUS_CHILLED -> words("Chilled", "冷藏")
                    BeanMetadataStore.STATUS_FROZEN -> words("Frozen", "冷冻")
                    BeanMetadataStore.STATUS_TRANSIT -> words("In Transit", "在途")
                    BeanMetadataStore.STATUS_DONE -> words("Finished", "已喝完")
                    else -> code.orEmpty()
                }
                fun styleWord(code: String?): String = when (code?.uppercase()) {
                    BeanMetadataStore.STYLE_ESP -> words("Espresso", "意式 SOE")
                    BeanMetadataStore.STYLE_HAND -> words("Filter", "手冲")
                    BeanMetadataStore.STYLE_OMNI -> words("Omni", "全能")
                    else -> code.orEmpty()
                }
                fun priceWord(cents: Long?, currency: String?): String {
                    if (cents == null || cents <= 0L) return ""
                    return BeanArchivePresentation.formatMoney(cents, currency)
                }
                fun curveWord(id: String?): String =
                    id?.takeIf(String::isNotBlank)?.let(resolveCurveName).orEmpty()
                if (card.kind == AiActionCard.Kind.BEAN_EDIT && p.editBaseline != null) {
                    val b = p.editBaseline
                    fun diffRow(en: String, zh: String, oldVal: String, newVal: String) {
                        if (oldVal == newVal) return
                        val target = newVal.ifBlank { words("(clear)", "（清空）") }
                        val summary = if (oldVal.isBlank()) target else "$oldVal → $target"
                        addRow(words("$en: ", "$zh：") + summary, TaskProductVisualStyle.auxiliary, secondary = false, topDp = 4)
                    }
                    diffRow("Name", "豆名", b.beanName, p.beanName)
                    diffRow("Roaster", "烘焙商", b.roaster, p.roaster.orEmpty())
                    diffRow("Roast", "烘焙度", b.roastLevel, p.roastLevel.orEmpty())
                    diffRow("Agtron", "色值", b.agtron?.let { "#$it" }.orEmpty(), p.agtron?.let { "#$it" }.orEmpty())
                    diffRow("Style", "冲煮定位", styleWord(b.brewStyle), styleWord(p.brewStyle))
                    diffRow("Default curve", "常用曲线", curveWord(b.defaultCurveId), curveWord(p.defaultCurveId))
                    diffRow("Default dose", "默认粉重",
                        b.defaultDoseMg?.let { "${BeanQuantity.formatGrams(it)} g" }.orEmpty(),
                        p.defaultDoseMg?.let { "${BeanQuantity.formatGrams(it)} g" }.orEmpty())
                    diffRow("Country", "产国", b.country, p.country.orEmpty())
                    diffRow("Region", "产区", b.region, p.region.orEmpty())
                    diffRow("Farm", "庄园", b.farm, p.farm.orEmpty())
                    diffRow("Altitude", "海拔", b.altitude, p.altitude.orEmpty())
                    diffRow("Process", "处理法", b.process, p.process.orEmpty())
                    diffRow("Variety", "豆种", b.variety, p.variety.orEmpty())
                    diffRow("Lot", "批次号", b.lotCode, p.lotCode.orEmpty())
                    diffRow("Roasted", "烘焙日", b.roastedOn.orEmpty(), p.roastedOn.orEmpty())
                    diffRow("Opened", "开袋日", b.openedOn.orEmpty(), p.openedOn.orEmpty())
                    diffRow("Resting", "养豆天数", b.restDays?.let { "${it}d" }.orEmpty(), p.restDays?.let { "${it}d" }.orEmpty())
                    diffRow("Peak", "赏味天数", b.peakDays?.let { "${it}d" }.orEmpty(), p.peakDays?.let { "${it}d" }.orEmpty())
                    diffRow("Price", "价格", priceWord(b.priceCents, b.currency), priceWord(p.priceCents, p.currency))
                    diffRow("Status", "状态", statusWord(b.storageStatus), statusWord(p.storageStatus))
                    diffRow("Rating", "星级", b.rating?.let { "$it/5" }.orEmpty(), p.rating?.let { "$it/5" }.orEmpty())
                    diffRow("Flavor", "风味", b.flavorNotes, p.flavorNotes.orEmpty())
                    diffRow("Brew notes", "品鉴心得", b.brewNotes.take(80), p.brewNotes.orEmpty().take(80))
                    diffRow("Remark", "备注", b.remark.take(80), p.remark.orEmpty().take(80))
                } else {
                    p.initialMg?.let { mg ->
                        addRow(words("Initial stock: ", "入库重量：") + "${BeanQuantity.formatGrams(mg)} g", topDp = 6)
                    }
                    val roastLine = listOfNotNull(
                        p.roaster,
                        p.roastLevel,
                        p.agtron?.let { "Agtron #$it" },
                        p.brewStyle?.let(::styleWord)?.takeIf(String::isNotBlank),
                        p.defaultDoseMg?.let { words("Dose ", "默认粉重 ") + "${BeanQuantity.formatGrams(it)} g" },
                    )
                    if (roastLine.isNotEmpty()) {
                        addRow(roastLine.joinToString(" · "), TaskProductVisualStyle.auxiliary, secondary = false)
                    }
                    if (p.defaultCurveId != null) {
                        val target = curveWord(p.defaultCurveId).ifBlank { words("(clear)", "（清空）") }
                        addRow(words("Default curve: ", "常用曲线：") + target, TaskProductVisualStyle.auxiliary, secondary = false)
                    }
                    val originLine = listOfNotNull(
                        p.country, p.region, p.farm, p.altitude, p.process, p.variety, p.lotCode,
                    )
                    if (originLine.isNotEmpty()) {
                        addRow(originLine.joinToString(" · "), TaskProductVisualStyle.auxiliary, secondary = true)
                    }
                    val dates = listOfNotNull(
                        p.roastedOn?.let { words("Roasted ", "烘焙 ") + it },
                        p.purchasedOn?.let { words("Purchased ", "购入 ") + it },
                        p.openedOn?.let { words("Opened ", "开袋 ") + it },
                        p.restDays?.let { words("Rest ${it}d", "养豆 ${it}天") },
                        p.peakDays?.let { words("Peak ${it}d", "赏味 ${it}天") },
                        p.priceCents?.let { priceWord(it, p.currency) }?.takeIf(String::isNotBlank),
                        p.storageStatus?.let(::statusWord)?.takeIf(String::isNotBlank),
                        p.rating?.let { "$it/5★" },
                    )
                    if (dates.isNotEmpty()) {
                        addRow(dates.joinToString(" · "), TaskProductVisualStyle.auxiliary, secondary = true)
                    }
                    if (p.flavorNotes != null) {
                        val target = p.flavorNotes.ifBlank { words("(clear)", "（清空）") }
                        val flavorText = if (!p.previousFlavor.isNullOrBlank() && p.previousFlavor != p.flavorNotes) {
                            words("Flavor: ", "风味：") + "${p.previousFlavor} → $target"
                        } else {
                            words("Flavor: ", "风味：") + target
                        }
                        addRow(flavorText, TaskProductVisualStyle.auxiliary, secondary = false)
                    }
                    p.brewNotes?.takeIf(String::isNotBlank)?.let { notes ->
                        val preview = if (notes.length > 80) notes.take(79) + "…" else notes
                        addRow(words("Notes: ", "心得：") + preview, TaskProductVisualStyle.auxiliary, secondary = true)
                    }
                    p.remark?.takeIf(String::isNotBlank)?.let { remark ->
                        val preview = if (remark.length > 80) remark.take(79) + "…" else remark
                        addRow(words("Remark: ", "备注：") + preview, TaskProductVisualStyle.auxiliary, secondary = true)
                    }
                }
            }
            AiActionCard.Domain.SEQUENCE -> card.sequenceProposal()?.let { p ->
                val doc = p.after
                val modeLabel = when (doc.mode) {
                    CurveSequenceDocument.Mode.AUTO_POUR -> words("Auto pour-over", "自动手冲")
                    CurveSequenceDocument.Mode.CUSTOM_GROUP -> words("Multi-curve", "多曲线组合")
                }
                val tempText = if (doc.minTemperatureC == doc.maxTemperatureC) "${doc.minTemperatureC} °C"
                else "${doc.initialTemperatureC}→${doc.finalTemperatureC} °C"
                val metrics = buildList {
                    add(modeLabel)
                    add(words("${doc.totalRunsCount} runs", "${doc.totalRunsCount} 段"))
                    add("${doc.totalPlannedWaterMl} mL")
                    add(tempText)
                    add("~${doc.estimatedTotalSeconds}s")
                    doc.effectiveDoseTenthsGram?.let { add("${CurveDraftNumber.format(it, 1)} g") }
                    doc.targetHundredthsGram.takeIf { it > 0 }?.let {
                        add(words("Target ", "目标 ") + "${CurveDraftNumber.format(it, 2)} g")
                    }
                }.joinToString(" · ")
                addRow(metrics, TaskProductVisualStyle.auxiliary, secondary = true, topDp = 6)
                val waveform = SequenceWaveformView(context, style).apply {
                    sequence = doc
                    keepOwnBackdropTreatment()
                }
                addView(waveform, LayoutParams(-1, style.dp(116)).apply { topMargin = style.dp(8) })
                doc.brewNote?.let { note ->
                    addRow(words("Note: ", "备注：") + note, TaskProductVisualStyle.auxiliary, secondary = true, topDp = 6)
                }
                if (doc.hasHighPressureChannelingRisk) {
                    addView(style.text(
                        words("High-pressure (>2.0 bar) step detected: 3-way decompression between runs may fracture an espresso puck.",
                            "含 >2.0 bar 压力段：子曲线间三通泄压可能冲裂粉饼造成通道风险。"),
                        TaskProductVisualStyle.auxiliary,
                    ).apply { setTextColor(context.getColor(R.color.mobile_danger)) }, LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
                }
            }
            AiActionCard.Domain.BREW_REVIEW -> card.reviewProposal()?.let { p ->
                val b = p.before
                val a = p.after
                fun ratingWord(r: Int?): String = when (r) {
                    null -> ""
                    1 -> words("Unsatisfied (1/5)", "不满意 (1/5)")
                    3 -> words("Okay (3/5)", "还可以 (3/5)")
                    5 -> words("Satisfied (5/5)", "满意 (5/5)")
                    else -> "$r/5"
                }
                fun diffRow(en: String, zh: String, oldVal: String, newVal: String) {
                    if (oldVal == newVal) return
                    val target = newVal.ifBlank { words("(clear)", "（清空）") }
                    val summary = if (oldVal.isBlank()) target else "$oldVal → $target"
                    addRow(words("$en: ", "$zh：") + summary, TaskProductVisualStyle.auxiliary, secondary = false, topDp = 4)
                }
                diffRow("Bean", "咖啡豆", b.beanName.orEmpty(), a.beanName.orEmpty())
                diffRow("Dose", "粉重", b.doseMg?.let { "${BeanQuantity.formatGrams(it)} g" }.orEmpty(),
                    a.doseMg?.let { "${BeanQuantity.formatGrams(it)} g" }.orEmpty())
                diffRow("Grind", "研磨", b.grind, a.grind)
                diffRow("Rating", "本杯评价", ratingWord(b.rating), ratingWord(a.rating))
                diffRow("Expectation", "曲线预期", b.curveExpectation, a.curveExpectation)
                diffRow("Taste", "口感评价", b.taste, a.taste)
                diffRow("Next", "下次调整", b.nextAdjustment, a.nextAdjustment)
            }
        }

        addRow(if (committed) {
            words("Saved in native form. Ask AI again if you want another draft.",
                "已在原生表单保存。如需再次添加或修改，请重新让 AI 生成草稿。")
        } else {
            words("Draft preview only. Tap below to review and Save in the native form.",
                "仅草稿预览，点击后请在原生页面核对并保存。")
        }, TaskProductVisualStyle.auxiliary, secondary = true, topDp = 8)

        val actionLabel = if (committed) {
            words("Saved", "已保存")
        } else when (card.kind) {
            AiActionCard.Kind.BEAN_CREATE -> words("Review in Bean Entry", "打开入库表单确认")
            AiActionCard.Kind.BEAN_ADD_BATCH -> words("Review New Batch", "打开新增批次确认")
            AiActionCard.Kind.BEAN_FLAVOR -> words("Review Flavor Notes", "打开风味编辑确认")
            AiActionCard.Kind.BEAN_EDIT -> words("Review Bean Profile", "打开编辑表单确认")
            AiActionCard.Kind.SEQUENCE_CREATE,
            AiActionCard.Kind.SEQUENCE_REPLACE,
            AiActionCard.Kind.SEQUENCE_COPY_PRESET -> words("Review in Sequence Editor", "打开编排编辑器确认")
            AiActionCard.Kind.BREW_REVIEW -> words("Review in Brew Notes", "打开复盘页确认")
        }
        val actionButton = style.button(Button(context), primary = !committed).apply {
            tag = "ai/action-card/review"
            text = actionLabel
            isEnabled = !committed && onReview != null
            setOnClickListener { if (!committed) onReview?.invoke() }
        }
        addView(actionButton, LayoutParams(-2, -2).apply { topMargin = style.dp(8) })
    }
}
