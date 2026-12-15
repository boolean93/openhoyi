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
                p.initialMg?.let { mg ->
                    addRow(words("Initial stock: ", "入库重量：") + "${BeanQuantity.formatGrams(mg)} g", topDp = 6)
                }
                val dates = listOfNotNull(
                    p.roastedOn?.let { words("Roasted ", "烘焙 ") + it },
                    p.purchasedOn?.let { words("Purchased ", "购入 ") + it },
                    p.openedOn?.let { words("Opened ", "开袋 ") + it },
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
