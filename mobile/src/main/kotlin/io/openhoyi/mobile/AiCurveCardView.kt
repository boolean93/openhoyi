package io.openhoyi.mobile

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.view.Gravity

/** No storage or controller dependencies. Callbacks are native host actions, never model links. */
internal class AiCurveCardView(
    context: Context,
    card: AiCurveCard,
    style: TaskProductVisualStyle,
    english: Boolean,
    onOpen: (() -> Unit)? = null,
    onReview: (() -> Unit)? = null,
    referenceAvailable: Boolean = true,
    onViewCurve: (() -> Unit)? = null,
    libraryReferenceAvailable: Boolean = false,
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        tag = "ai/curve-card/${card.id}"
        setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        background = style.shape(style.surface, true, 12)
        keepOwnBackdropTreatment()
        fun words(en: String, zh: String) = if (english) en else zh
        fun label(text: String, type: TaskProductVisualStyle.Type = TaskProductVisualStyle.body) =
            style.text(text, type).also { addView(it, LayoutParams(-1, -2)) }
        val item = card.item
        val advProfile = item.advancedProfile
        val isAdvanced = advProfile != null
        val isTraditionalUpgrade = card.kind == AiCurveCard.Kind.REPLACE &&
            card.before?.isAdvancedMode == false && isAdvanced
        val badge = style.text(when (card.kind) {
            AiCurveCard.Kind.RECOMMENDATION -> when {
                card.source == "factory-v3" -> words("Factory · read only", "内置 · 只读")
                card.source == "advanced-preset" -> words("Advanced · preset", "高级 · 预设")
                isAdvanced -> words("Advanced · custom", "高级 · 自定义")
                else -> words("Custom", "自定义")
            }
            AiCurveCard.Kind.CREATE -> if (isAdvanced) words("Advanced · new draft", "高级 · 新建草稿") else words("New draft", "新建草稿")
            AiCurveCard.Kind.REPLACE -> when {
                isTraditionalUpgrade -> words("Traditional → Advanced", "传统 → 高级")
                isAdvanced -> words("Advanced · edit draft", "高级 · 修改草稿")
                else -> words("Edit draft", "修改草稿")
            }
            AiCurveCard.Kind.COPY_FACTORY -> if (isAdvanced) words("Advanced · save-as draft", "高级 · 另存草稿") else words("Save-as draft", "另存草稿")
        }, TaskProductVisualStyle.auxiliary).apply {
            setTextColor(style.accent); background = style.shape(style.selected, radius = 20)
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
            gravity = Gravity.CENTER
            OpticalTextCentering.refineExistingPillPadding(this)
        }
        val identity = object : LinearLayout(context) {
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
            addView(style.text(item.name, TaskProductVisualStyle.compactMetric), LayoutParams(-2, -2))
            addView(badge, LayoutParams(-2, -2))
        }
        val header = object : LinearLayout(context) {
            init { isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                for (index in 0 until childCount) getChildAt(index).measure(free, free)
                val width = View.MeasureSpec.getSize(widthMeasureSpec)
                val inline = View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED &&
                    getChildAt(0).measuredWidth + getChildAt(1).measuredWidth + style.dp(12) <= width
                orientation = if (inline) HORIZONTAL else VERTICAL
                (getChildAt(0).layoutParams as LayoutParams).apply { this.width = if (inline) 0 else -1; weight = if (inline) 1f else 0f }
                (getChildAt(1).layoutParams as LayoutParams).apply { marginStart = if (inline) style.dp(12) else 0; topMargin = if (inline) 0 else style.dp(4) }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        header.addView(identity, LayoutParams(-1, -2))
        val diagram = AiCurveRecipeDiagram.from(item)
        val headerMetaText = if (advProfile != null) {
            val targetStr = advProfile.finalTargetWeightHundredthsGram.takeIf { it > 0 }?.let {
                "${CurveDraftNumber.format(it, 2)} g"
            } ?: "${advProfile.totalSafetyWaterBudgetMl} mL"
            (diagram.temperatureC?.let { "$it °C" } ?: "—") + " · " + advProfile.stages.size + words(" stages", " 段") + " · " + targetStr
        } else {
            val quantity = if (diagram.waterLimitFromStageSum) CurveDraftNumber.format(diagram.assignedWaterTenthsMl, 1) else diagram.waterLimitMl?.toString() ?: "—"
            (diagram.temperatureC?.let { "$it °C" } ?: "—") + " · " + diagram.stages.size + words(" stages", " 段") + " · " +
                (if (diagram.waterLimitFromStageSum) words("sum ", "合计 ") else "") + quantity + " mL"
        }
        header.addView(style.text(headerMetaText, TaskProductVisualStyle.auxiliary).apply { setTextColor(style.muted) }, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2))
        if (advProfile != null) {
            if (isTraditionalUpgrade) {
                val upgradeNotice = context.getString(
                    if (advProfile.requiresScale) R.string.ai_card_advanced_upgrade_notice_scale
                    else R.string.ai_card_advanced_upgrade_notice,
                )
                val upgradeRow = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    tag = "ai/curve-card/${card.id}/upgrade-notice"
                }
                upgradeRow.addView(
                    View(context).apply {
                        setBackgroundColor((style.ink and 0x00FFFFFF) or (140 shl 24))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LayoutParams(style.dp(2).coerceAtLeast(2), -1),
                )
                upgradeRow.addView(
                    style.text(upgradeNotice, TaskProductVisualStyle.auxiliary, secondary = true).apply {
                        setTextIsSelectable(false)
                        setSingleLine(false)
                        maxLines = Int.MAX_VALUE
                        ellipsize = null
                    },
                    LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) },
                )
                addView(upgradeRow, LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
            } else {
                val execNotice = context.getString(
                    if (advProfile.requiresScale) R.string.ai_card_advanced_exec_scale
                    else R.string.ai_card_advanced_exec_app_only,
                )
                addView(
                    style.text(execNotice, TaskProductVisualStyle.auxiliary, "ai/curve-card/${card.id}/exec-hint", secondary = true).apply {
                        setTextIsSelectable(false)
                        setSingleLine(false)
                        maxLines = Int.MAX_VALUE
                        ellipsize = null
                    },
                    LayoutParams(-1, -2).apply { topMargin = style.dp(4) },
                )
            }
            val advModel = AiAdvancedCurveDiagram.from(advProfile)
            val plot = AiAdvancedCurveDiagramView(context, advModel, style, english)
            val scroll = AiAdvancedCurveDiagramScrollView(context, plot).apply {
                contentDescription = words(
                    "Ordinal advanced recipe stages with action and exit condition. Scroll horizontally if needed.",
                    "高级曲线分段动作与切段条件，非时间轴；空间不足时可横向滚动。",
                )
            }
            addView(scroll, LayoutParams(-1, -2).apply { topMargin = style.dp(8); bottomMargin = style.dp(4) })
            val hint = label(words("Swipe for more stages →", "横滑查看其余分段 →"), TaskProductVisualStyle.auxiliary).apply { visibility = View.GONE }
            scroll.viewTreeObserver.addOnGlobalLayoutListener {
                val next = if (scroll.canScrollHorizontally(1) || scroll.canScrollHorizontally(-1)) View.VISIBLE else View.GONE
                if (hint.visibility != next) hint.visibility = next
            }
            if (advModel.hasMixedUnits) {
                label(words("bar / mL/s · independent scales", "bar / mL/s · 分别定标"), TaskProductVisualStyle.auxiliary).apply {
                    setTextColor(style.muted)
                }
            }
        } else {
            if (diagram.renderable) {
                val plot = AiCurveRecipeDiagramView(context, diagram, style)
                val scroll = AiCurveRecipeDiagramScrollView(context, plot).apply {
                    contentDescription = words("Ordinal recipe stage targets, not elapsed time. Scroll horizontally if needed.", "配方段序目标，非时间轴；空间不足时可横向滚动。")
                }
                addView(scroll, LayoutParams(-1, -2).apply { topMargin = style.dp(8); bottomMargin = style.dp(4) })
                val hint = label(words("Swipe for more stages →", "横滑查看其余分段 →"), TaskProductVisualStyle.auxiliary).apply { visibility = View.GONE }
                scroll.viewTreeObserver.addOnGlobalLayoutListener {
                    // Wait for the entire child layout: a scroll-view layout callback can run before
                    // its child acquires the final width, especially after a narrow-window resize.
                    val next = if (scroll.canScrollHorizontally(1) || scroll.canScrollHorizontally(-1)) View.VISIBLE else View.GONE
                    if (hint.visibility != next) hint.visibility = next
                }
            }
            if (diagram.stages.map { it.unit }.distinct().size > 1)
                label(words("bar / mL/s · independent scales", "bar / mL/s · 分别定标"), TaskProductVisualStyle.auxiliary).apply {
                    setTextColor(style.muted)
                }
        }
        val beforeDoc = card.before
        val afterDoc = card.document
        if ((card.kind == AiCurveCard.Kind.REPLACE || card.kind == AiCurveCard.Kind.COPY_FACTORY) &&
            beforeDoc != null && afterDoc != null) {
            val changes = AiCurveRecipeChanges.from(beforeDoc, afterDoc, english)
            if (changes.isNotEmpty()) {
                addView(
                    View(context).apply {
                        tag = "ai/curve-card/${card.id}/changes-divider"
                        setBackgroundColor(style.border)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply {
                        topMargin = style.dp(8)
                        bottomMargin = style.dp(6)
                    },
                )
                val diffContainer = LinearLayout(context).apply {
                    orientation = VERTICAL
                    tag = "ai/curve-card/${card.id}/changes"
                }
                val collapsible = changes.size >= 6
                val visibleCount = if (collapsible) 4 else changes.size
                val extraRows = mutableListOf<View>()
                changes.forEachIndexed { idx, change ->
                    val formatted = AiCurveRecipeChanges.formatChangeRow(change, english)
                    val styled = SpannableStringBuilder(formatted.text).apply {
                        if (formatted.afterStart > 0) {
                            setSpan(ForegroundColorSpan(style.muted), 0, formatted.afterStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        if (formatted.afterEnd > formatted.afterStart) {
                            setSpan(ForegroundColorSpan(style.ink), formatted.afterStart, formatted.afterEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    val row = style.text("", TaskProductVisualStyle.auxiliary, secondary = true).apply {
                        text = styled
                        setTextIsSelectable(false)
                        setSingleLine(false)
                        maxLines = Int.MAX_VALUE
                        ellipsize = null
                        if (idx >= visibleCount) visibility = View.GONE
                    }
                    if (idx >= visibleCount) extraRows += row
                    diffContainer.addView(row, LayoutParams(-1, -2).apply {
                        if (idx > 0) topMargin = style.dp(2)
                    })
                }
                if (collapsible) {
                    val hiddenCount = changes.size - visibleCount
                    var expanded = false
                    val toggle = style.text(
                        context.getString(R.string.ai_card_changes_expand, hiddenCount),
                        TaskProductVisualStyle.auxiliary,
                        "ai/curve-card/${card.id}/changes-toggle",
                    ).apply {
                        setTextColor(style.accent)
                        setTextIsSelectable(false)
                        isClickable = true
                        isFocusable = true
                        setSingleLine(false)
                        maxLines = Int.MAX_VALUE
                        ellipsize = null
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        minHeight = style.dp(48)
                        minimumHeight = style.dp(48)
                        setOnClickListener {
                            expanded = !expanded
                            val nextVis = if (expanded) View.VISIBLE else View.GONE
                            extraRows.forEach { it.visibility = nextVis }
                            text = if (expanded) {
                                context.getString(R.string.ai_card_changes_collapse)
                            } else {
                                context.getString(R.string.ai_card_changes_expand, hiddenCount)
                            }
                        }
                    }
                    diffContainer.addView(toggle, LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
                }
                addView(diffContainer, LayoutParams(-1, -2))
            }
        }
        val actions = object : LinearLayout(context) {
            private val rows = mutableListOf<List<View>>()
            private val gap = style.dp(8)
            init { isBaselineAligned = false }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = if (View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    Int.MAX_VALUE else View.MeasureSpec.getSize(widthMeasureSpec)
                rows.clear()
                var row = mutableListOf<View>()
                var rowWidth = 0
                var widest = 0
                for (index in 0 until childCount) {
                    val child = getChildAt(index)
                    // A long translated label wraps inside the viewport, never clips its hit area.
                    child.measure(View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    val needed = child.measuredWidth + if (row.isEmpty()) 0 else gap
                    if (row.isNotEmpty() && rowWidth + needed > available) {
                        rows += row; widest = maxOf(widest, rowWidth)
                        row = mutableListOf(); rowWidth = 0
                    }
                    rowWidth += child.measuredWidth + if (row.isEmpty()) 0 else gap
                    row += child
                }
                if (row.isNotEmpty()) { rows += row; widest = maxOf(widest, rowWidth) }
                setMeasuredDimension(View.resolveSize(widest, widthMeasureSpec),
                    rows.sumOf { line -> line.maxOf { it.measuredHeight } })
            }
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                var y = 0
                rows.forEach { line ->
                    val height = line.maxOf { it.measuredHeight }
                    val rowWidth = line.sumOf { it.measuredWidth } + gap * (line.size - 1)
                    var x = width - rowWidth
                    line.forEach { child ->
                        val childTop = y + (height - child.measuredHeight) / 2
                        child.layout(x, childTop, x + child.measuredWidth, childTop + child.measuredHeight)
                        x += child.measuredWidth + gap
                    }
                    y += height
                }
            }
        }
        addView(actions, LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        fun button(text: String, primary: Boolean = false, action: () -> Unit): Button =
            style.action(actions, text, "ai/curve-card/${card.id}/" + if (primary) "primary" else "view-curve", primary = primary, outline = false, top = 0, onClick = action).apply {
                val actionColors = textColors
                style.apply(this, TaskProductVisualStyle.Type(14, 500, 22))
                setTextColor(actionColors)
                gravity = Gravity.CENTER
                isAllCaps = false; setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                minHeight = style.dp(48); minimumHeight = style.dp(48)
            }
        if (onViewCurve != null) {
            // Browsing a source curve never substitutes the proposed draft.
            button(words("View curve", "查看曲线"), action = onViewCurve).apply {
                tag = "ai/curve-card/${card.id}/view-curve"
                isEnabled = libraryReferenceAvailable
            }
            if (!libraryReferenceAvailable) label(if (card.kind == AiCurveCard.Kind.CREATE)
                words("Not saved to the library yet.", "尚未保存到曲线库。") else
                words("Source curve unavailable or changed.", "来源曲线不可用或已变化。"), TaskProductVisualStyle.auxiliary)
        }
        if (card.kind == AiCurveCard.Kind.RECOMMENDATION && onOpen != null) {
            button(words("Open extraction", "进入萃取页"), primary = true, action = onOpen).apply {
                isEnabled = referenceAvailable
                contentDescription = words("Open extraction page; does not start extraction.", "进入萃取页，不会自动萃取。")
            }
            if (!referenceAvailable) label(words("Historical snapshot. The current curve is unavailable or has changed.", "历史快照，当前曲线不可用或内容已变化。"), TaskProductVisualStyle.auxiliary)
        } else if (card.kind == AiCurveCard.Kind.RECOMMENDATION) label(words("Historical snapshot. Opening is unavailable.", "历史快照，当前不可打开。"), TaskProductVisualStyle.auxiliary)
        else if (onReview != null) button(words("Confirm", "确定"), primary = true, action = onReview)
            .apply { contentDescription = words("Confirm: open prefilled editor; save there yourself.", "确定：进入预填编辑页，由你手动保存。") }
        else label(words("View only. No current editor action is available.", "仅供查看，当前没有可用的编辑操作。"), TaskProductVisualStyle.auxiliary)
    }
}
