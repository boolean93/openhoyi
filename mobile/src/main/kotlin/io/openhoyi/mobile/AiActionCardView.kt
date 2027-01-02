package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import java.text.DateFormat
import java.util.Date

/** Display-only native proposal card for beans, sequences, curves, slots and brew review drafts. */
internal class AiActionCardView(
    context: Context,
    card: AiActionCard,
    style: TaskProductVisualStyle,
    english: Boolean,
    resolveCurveName: (String) -> String = { it },
    onReview: ((Set<String>?) -> Unit)? = null,
    onUndo: (() -> Unit)? = null,
    committed: Boolean = false,
    undone: Boolean = false,
    canUndo: Boolean = false,
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        tag = "ai/action-card/${card.kind.name.lowercase()}"
        setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        background = style.shape(style.surface, true, 12)
        keepOwnBackdropTreatment()

        fun words(en: String, zh: String) = if (english) en else zh
        fun addRow(text: String, type: TaskProductVisualStyle.Type = TaskProductVisualStyle.body, secondary: Boolean = false, topDp: Int = 4, danger: Boolean = false) {
            addView(style.text(text, type, secondary = secondary).apply {
                if (danger) setTextColor(context.getColor(R.color.mobile_danger))
            }, LayoutParams(-1, -2).apply { topMargin = style.dp(topDp) })
        }

        val isDanger = card.isDangerConfirm
        val badgeText = when (card.kind) {
            AiActionCard.Kind.BEAN_CREATE -> words("New bean draft", "新豆入库草稿")
            AiActionCard.Kind.BEAN_ADD_BATCH -> words("New batch draft", "新增批次草稿")
            AiActionCard.Kind.BEAN_FLAVOR -> words("Flavor note draft", "风味备注草稿")
            AiActionCard.Kind.BEAN_EDIT -> words("Edit bean draft", "编辑豆档案草稿")
            AiActionCard.Kind.BEAN_STOCK_ADJUST -> context.getString(R.string.ai_card_badge_stock_adjust)
            AiActionCard.Kind.BEAN_MARK_DONE -> context.getString(R.string.ai_card_badge_mark_done)
            AiActionCard.Kind.BEAN_RESTORE -> context.getString(R.string.ai_card_badge_restore)
            AiActionCard.Kind.BEAN_DELETE -> context.getString(R.string.ai_card_badge_bean_delete)
            AiActionCard.Kind.BEAN_DEFAULT -> context.getString(R.string.ai_card_badge_default_bean)
            AiActionCard.Kind.BEAN_PREPARATION -> context.getString(R.string.ai_card_badge_preparation)
            AiActionCard.Kind.SEQUENCE_CREATE -> words("New sequence draft", "新建编排草稿")
            AiActionCard.Kind.SEQUENCE_REPLACE -> words("Edit sequence draft", "修改编排草稿")
            AiActionCard.Kind.SEQUENCE_COPY_PRESET -> words("Save-as sequence draft", "另存编排草稿")
            AiActionCard.Kind.BREW_REVIEW -> words("Brew review draft", "复盘笔记草稿")
            AiActionCard.Kind.SHOT_CLEANUP -> context.getString(R.string.ai_card_badge_shot_cleanup)
            AiActionCard.Kind.CURVE_META -> context.getString(R.string.ai_card_badge_curve_meta)
            AiActionCard.Kind.CURVE_DELETE -> context.getString(R.string.ai_card_badge_curve_delete)
            AiActionCard.Kind.PRESET_SLOT -> context.getString(R.string.ai_card_badge_preset_slot)
        }
        val titleText = when (card.kind) {
            AiActionCard.Kind.BEAN_CREATE,
            AiActionCard.Kind.BEAN_ADD_BATCH,
            AiActionCard.Kind.BEAN_FLAVOR,
            AiActionCard.Kind.BEAN_EDIT -> card.beanProposal()?.beanName.orEmpty()
            AiActionCard.Kind.BEAN_STOCK_ADJUST -> card.stockAdjustProposal()?.let { p ->
                if (p.items.size == 1) p.items.first().beanName
                else words("${p.items.size} bean batches", "${p.items.size} 个咖啡豆批次")
            }.orEmpty()
            AiActionCard.Kind.BEAN_MARK_DONE,
            AiActionCard.Kind.BEAN_RESTORE,
            AiActionCard.Kind.BEAN_DELETE -> card.beanLifecycleProposal()?.let { p ->
                if (p.items.size == 1) p.items.first().beanName
                else words("${p.items.size} bean batches", "${p.items.size} 个咖啡豆批次")
            }.orEmpty()
            AiActionCard.Kind.BEAN_DEFAULT -> card.defaultBeanProposal()?.let { p ->
                if (p.clear) words("Clear default bean", "取消默认萃取豆")
                else p.beanName.orEmpty()
            }.orEmpty()
            AiActionCard.Kind.BEAN_PREPARATION -> card.beanPreparationProposal()?.let { p ->
                if (p.clear) words("Clear next-cup dose", "取消下杯备豆")
                else "${p.beanName.orEmpty()} · ${p.doseMg?.let(BeanQuantity::formatGrams).orEmpty()} g"
            }.orEmpty()
            AiActionCard.Kind.SEQUENCE_CREATE,
            AiActionCard.Kind.SEQUENCE_REPLACE,
            AiActionCard.Kind.SEQUENCE_COPY_PRESET -> card.sequenceProposal()?.after?.name.orEmpty()
            AiActionCard.Kind.BREW_REVIEW -> card.reviewProposal()?.let { p ->
                val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(p.startedAtMs))
                "${resolveCurveName(p.curveId)} · $date"
            }.orEmpty()
            AiActionCard.Kind.SHOT_CLEANUP -> card.shotCleanupProposal()?.let { p ->
                if (p.items.size == 1) p.items.first().curveName
                else words("${p.items.size} shot records", "${p.items.size} 条历史记录")
            }.orEmpty()
            AiActionCard.Kind.CURVE_META -> card.curveMetaProposal()?.afterName.orEmpty()
            AiActionCard.Kind.CURVE_DELETE -> card.curveDeleteProposal()?.name.orEmpty()
            AiActionCard.Kind.PRESET_SLOT -> card.presetSlotProposal()?.let { p ->
                words("Home slot ${PresetSlots.label(p.slot)}", "首页快捷槽 ${PresetSlots.label(p.slot)}")
            }.orEmpty()
        }

        val badge = style.text(badgeText, TaskProductVisualStyle.auxiliary).apply {
            setTextColor(if (isDanger) context.getColor(R.color.mobile_danger) else style.accent)
            background = style.shape(style.selected, radius = 20)
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
            gravity = Gravity.CENTER
            OpticalTextCentering.refineExistingPillPadding(this)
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

        // Track selectable IDs for batch bean deletion checkboxes.
        var selectedDeleteIds: MutableSet<String>? = null
        var actionButtonRef: Button? = null

        when (card.kind) {
            AiActionCard.Kind.BEAN_CREATE,
            AiActionCard.Kind.BEAN_ADD_BATCH,
            AiActionCard.Kind.BEAN_FLAVOR,
            AiActionCard.Kind.BEAN_EDIT -> card.beanProposal()?.let { p ->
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
                    diffRow("Grind", "研磨度", b.lastGrind, p.lastGrind.orEmpty())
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
                        p.lastGrind?.takeIf(String::isNotBlank)?.let { words("Grind ", "研磨 ") + it },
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
            AiActionCard.Kind.BEAN_STOCK_ADJUST -> card.stockAdjustProposal()?.let { p ->
                p.items.forEach { item ->
                    val deltaSign = if (item.deltaMg > 0L) "+" else ""
                    val deltaPart = if (item.deltaMg != 0L) " ($deltaSign${BeanQuantity.formatGrams(item.deltaMg)} g)" else ""
                    val donePart = if (item.markDone) words(" · Mark finished", " · 标记已喝完") else ""
                    val prefix = if (p.items.size > 1) "${item.beanName}: " else ""
                    addRow(
                        "$prefix${BeanQuantity.formatGrams(item.currentMg)} g → ${BeanQuantity.formatGrams(item.targetMg)} g$deltaPart$donePart",
                        TaskProductVisualStyle.body,
                        topDp = 6,
                    )
                    addRow(words("Reason: ", "原因：") + item.reason, TaskProductVisualStyle.auxiliary, secondary = true, topDp = 2)
                }
            }
            AiActionCard.Kind.BEAN_MARK_DONE -> card.beanLifecycleProposal()?.let { p ->
                p.items.forEach { item ->
                    val suffix = if (p.zeroRemaining && item.balanceMg > 0L) {
                        words(
                            " · ${BeanQuantity.formatGrams(item.balanceMg)} g → 0 g",
                            " · ${BeanQuantity.formatGrams(item.balanceMg)} g → 0 g 归零归档",
                        )
                    } else {
                        words(" · Archive as finished", " · 标记已喝完并归档")
                    }
                    val defaultTag = if (item.isDefaultBean) words(" (default)", "（默认豆）") else ""
                    addRow("${item.beanName}$defaultTag$suffix", TaskProductVisualStyle.auxiliary, topDp = 5)
                }
                p.reason?.takeIf(String::isNotBlank)?.let { r ->
                    addRow(words("Reason: ", "原因：") + r, TaskProductVisualStyle.auxiliary, secondary = true, topDp = 4)
                }
            }
            AiActionCard.Kind.BEAN_RESTORE -> card.beanLifecycleProposal()?.let { p ->
                p.items.forEach { item ->
                    addRow(
                        "${item.beanName} · ${BeanQuantity.formatGrams(item.balanceMg)} g → ${words("In Stock", "恢复在库")}",
                        TaskProductVisualStyle.auxiliary,
                        topDp = 5,
                    )
                }
            }
            AiActionCard.Kind.BEAN_DELETE -> card.beanLifecycleProposal()?.let { p ->
                val multi = p.items.size >= 2
                val selected = if (multi) p.items.mapTo(linkedSetOf()) { it.batchId } else null
                selectedDeleteIds = selected
                val totalMg = p.items.sumOf { it.balanceMg }
                addRow(
                    words(
                        "Total remaining: ${BeanQuantity.formatGrams(totalMg)} g · Extraction history preserved.",
                        "合计剩余：${BeanQuantity.formatGrams(totalMg)} g · 历史萃取记录会完整保留。",
                    ),
                    TaskProductVisualStyle.auxiliary,
                    secondary = true,
                    topDp = 6,
                )
                val emptySelectionHint = if (multi && selected != null) {
                    style.text(
                        context.getString(R.string.ai_card_select_at_least_one),
                        TaskProductVisualStyle.auxiliary,
                        "ai/action-card/delete-empty-hint",
                    ).apply {
                        setTextColor(context.getColor(R.color.mobile_danger))
                        visibility = View.GONE
                    }
                } else null
                val checkTextColors = ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(style.onDisabled, style.ink),
                )
                val checkTintColors = ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf(),
                    ),
                    intArrayOf(style.onDisabled, context.getColor(R.color.mobile_danger), style.muted),
                )
                p.items.forEach { item ->
                    val details = buildList {
                        add("${BeanQuantity.formatGrams(item.balanceMg)} g")
                        if (item.isDefaultBean) add(words("Default", "默认豆"))
                        if (item.shotCount > 0) add(words("${item.shotCount} shots", "${item.shotCount} 次萃取"))
                    }.joinToString(" · ")
                    val label = "${item.beanName} ($details)"
                    if (multi && selected != null) {
                        val cb = CheckBox(context).apply {
                            style.apply(this, TaskProductVisualStyle.body)
                            text = label
                            tag = "ai/action-card/delete-check/${item.batchId}"
                            isChecked = true
                            isEnabled = !committed && !undone && onReview != null
                            minHeight = style.dp(48)
                            minimumHeight = minHeight
                            setSingleLine(false)
                            maxLines = Int.MAX_VALUE
                            ellipsize = null
                            setTextColor(checkTextColors)
                            buttonTintList = checkTintColors
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) selected.add(item.batchId) else selected.remove(item.batchId)
                                val hasSelection = selected.isNotEmpty()
                                emptySelectionHint?.visibility = if (hasSelection) View.GONE else View.VISIBLE
                                actionButtonRef?.let { btn ->
                                    btn.text = context.getString(R.string.ai_card_action_delete_many, selected.size)
                                    btn.isEnabled = !committed && !undone && onReview != null && hasSelection
                                }
                            }
                        }
                        addView(cb, LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
                    } else {
                        addRow(label, TaskProductVisualStyle.body, topDp = 6)
                    }
                }
                emptySelectionHint?.let { hint ->
                    addView(hint, LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
                }
            }
            AiActionCard.Kind.BEAN_DEFAULT -> card.defaultBeanProposal()?.let { p ->
                val beforeDesc = p.previousBeanName?.let { name ->
                    val dose = p.previousDoseMg?.let { " · ${BeanQuantity.formatGrams(it)} g" }.orEmpty()
                    "$name$dose"
                } ?: words("(none)", "（未设置）")
                val afterDesc = if (p.clear) {
                    words("(clear)", "（取消默认豆）")
                } else {
                    val dose = p.doseMg?.let { " · ${BeanQuantity.formatGrams(it)} g" }.orEmpty()
                    "${p.beanName.orEmpty()}$dose"
                }
                addRow("$beforeDesc → $afterDesc", TaskProductVisualStyle.body, topDp = 6)
            }
            AiActionCard.Kind.BEAN_PREPARATION -> card.beanPreparationProposal()?.let { p ->
                val beforeDesc = p.previousBeanName?.let { name ->
                    val dose = p.previousDoseMg?.let { " · ${BeanQuantity.formatGrams(it)} g" }.orEmpty()
                    "$name$dose"
                } ?: words("(none)", "（无备豆）")
                val afterDesc = if (p.clear) {
                    words("(clear)", "（取消备豆）")
                } else {
                    "${p.beanName.orEmpty()} · ${p.doseMg?.let(BeanQuantity::formatGrams).orEmpty()} g"
                }
                addRow("$beforeDesc → $afterDesc", TaskProductVisualStyle.body, topDp = 6)
            }
            AiActionCard.Kind.SHOT_CLEANUP -> card.shotCleanupProposal()?.let { p ->
                val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                p.items.forEach { item ->
                    val time = fmt.format(Date(item.startedAtMs))
                    val beanPart = item.beanName?.let { " · $it" }.orEmpty()
                    val refundPart = if (item.revertBeans && item.refundableMg > 0L) {
                        words(
                            " · Refund ${BeanQuantity.formatGrams(item.refundableMg)} g",
                            " · 退回 ${BeanQuantity.formatGrams(item.refundableMg)} g 豆子",
                        )
                    } else ""
                    addRow("${item.curveName} · $time$beanPart$refundPart", TaskProductVisualStyle.auxiliary, topDp = 5)
                }
            }
            AiActionCard.Kind.CURVE_META -> card.curveMetaProposal()?.let { p ->
                val isAdvanced = runCatching {
                    CustomCurveDocument.decode(p.expectedDocumentJson).isAdvancedMode
                }.getOrDefault(false)
                if (isAdvanced) {
                    addRow(
                        context.getString(R.string.ai_card_advanced_custom_curve),
                        TaskProductVisualStyle.auxiliary,
                        secondary = true,
                        topDp = 4,
                    )
                }
                if (p.beforeName != p.afterName) {
                    addRow(words("Name: ", "名称：") + "${p.beforeName} → ${p.afterName}", TaskProductVisualStyle.body, topDp = 6)
                }
                if (p.beforeCategory != p.afterCategory) {
                    val oldCat = p.beforeCategory ?: words("(none)", "（未分类）")
                    val newCat = p.afterCategory ?: words("(clear)", "（清空）")
                    addRow(words("Category: ", "分类：") + "$oldCat → $newCat", TaskProductVisualStyle.auxiliary, topDp = 4)
                }
            }
            AiActionCard.Kind.CURVE_DELETE -> card.curveDeleteProposal()?.let { p ->
                val isAdvanced = !p.isSequence && runCatching {
                    CustomCurveDocument.decode(p.expectedDocumentJson).isAdvancedMode
                }.getOrDefault(false)
                val typeLabel = when {
                    p.isSequence -> words("User sequence", "自定义编排")
                    isAdvanced -> context.getString(R.string.ai_card_advanced_custom_curve)
                    else -> words("Custom curve", "自定义曲线")
                }
                addRow("$typeLabel · ${p.name}", TaskProductVisualStyle.body, topDp = 6)
                if (p.affectedSlots.isNotEmpty()) {
                    val slotsText = p.affectedSlots.joinToString(", ") { PresetSlots.label(it) }
                    addRow(
                        words("Linked Home slots to clear: $slotsText", "关联的首页快捷槽将清空：$slotsText"),
                        TaskProductVisualStyle.auxiliary,
                        topDp = 4,
                        danger = true,
                    )
                }
            }
            AiActionCard.Kind.PRESET_SLOT -> card.presetSlotProposal()?.let { p ->
                val beforeLabel = p.beforeCurveName ?: words("(empty)", "（未绑定）")
                val afterLabel = p.afterCurveName ?: words("(clear)", "（清空槽位）")
                addRow("$beforeLabel → $afterLabel", TaskProductVisualStyle.body, topDp = 6)
            }
            AiActionCard.Kind.SEQUENCE_CREATE,
            AiActionCard.Kind.SEQUENCE_REPLACE,
            AiActionCard.Kind.SEQUENCE_COPY_PRESET -> card.sequenceProposal()?.let { p ->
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
                    addRow(
                        words(
                            "High-pressure (>2.0 bar) step detected: 3-way decompression between runs may fracture an espresso puck.",
                            "含 >2.0 bar 压力段：子曲线间三通泄压可能冲裂粉饼造成通道风险。",
                        ),
                        TaskProductVisualStyle.auxiliary,
                        topDp = 6,
                        danger = true,
                    )
                }
            }
            AiActionCard.Kind.BREW_REVIEW -> card.reviewProposal()?.let { p ->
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

        val hintText = when {
            undone -> context.getString(R.string.ai_card_hint_undone)
            committed && card.supportsInlineUndo -> context.getString(R.string.ai_card_hint_applied_undo)
            committed -> words(
                "Saved in native form. Ask AI again if you want another draft.",
                "已在原生表单保存。如需再次添加或修改，请重新让 AI 生成草稿。",
            )
            card.isDangerConfirm -> context.getString(R.string.ai_card_hint_danger_confirm)
            card.isLightweightDirectApply -> context.getString(R.string.ai_card_hint_direct_apply)
            else -> words(
                "Draft preview only. Tap below to review and Save in the native form.",
                "仅草稿预览，点击后请在原生页面核对并保存。",
            )
        }
        addRow(hintText, TaskProductVisualStyle.auxiliary, secondary = true, topDp = 8)

        val actionLabel = when {
            undone -> context.getString(R.string.ai_card_action_undone)
            committed && card.supportsInlineUndo -> context.getString(R.string.ai_card_action_applied)
            committed -> words("Saved", "已保存")
            else -> when (card.kind) {
                AiActionCard.Kind.BEAN_CREATE -> words("Review in Bean Entry", "打开入库表单确认")
                AiActionCard.Kind.BEAN_ADD_BATCH -> words("Review New Batch", "打开新增批次确认")
                AiActionCard.Kind.BEAN_FLAVOR -> words("Review Flavor Notes", "打开风味编辑确认")
                AiActionCard.Kind.BEAN_EDIT -> words("Review Bean Profile", "打开编辑表单确认")
                AiActionCard.Kind.BEAN_STOCK_ADJUST -> context.getString(R.string.ai_card_action_apply_stock)
                AiActionCard.Kind.BEAN_MARK_DONE -> context.getString(R.string.ai_card_action_apply_done)
                AiActionCard.Kind.BEAN_RESTORE -> context.getString(R.string.ai_card_action_apply_restore)
                AiActionCard.Kind.BEAN_DELETE -> {
                    val count = selectedDeleteIds?.size ?: 1
                    if (count >= 2) context.getString(R.string.ai_card_action_delete_many, count)
                    else context.getString(R.string.ai_card_action_delete_one)
                }
                AiActionCard.Kind.BEAN_DEFAULT -> {
                    if (card.defaultBeanProposal()?.clear == true) context.getString(R.string.ai_card_action_clear_default)
                    else context.getString(R.string.ai_card_action_apply_default)
                }
                AiActionCard.Kind.BEAN_PREPARATION -> {
                    if (card.beanPreparationProposal()?.clear == true) context.getString(R.string.ai_card_action_clear_prep)
                    else context.getString(R.string.ai_card_action_apply_prep)
                }
                AiActionCard.Kind.SHOT_CLEANUP -> {
                    val count = card.shotCleanupProposal()?.items?.size ?: 1
                    context.getString(R.string.ai_card_action_cleanup_shots, count)
                }
                AiActionCard.Kind.CURVE_META -> context.getString(R.string.ai_card_action_apply_meta)
                AiActionCard.Kind.CURVE_DELETE -> context.getString(R.string.ai_card_action_delete_one)
                AiActionCard.Kind.PRESET_SLOT -> context.getString(R.string.ai_card_action_apply_slot)
                AiActionCard.Kind.SEQUENCE_CREATE,
                AiActionCard.Kind.SEQUENCE_REPLACE,
                AiActionCard.Kind.SEQUENCE_COPY_PRESET -> words("Review in Sequence Editor", "打开编排编辑器确认")
                AiActionCard.Kind.BREW_REVIEW -> words("Review in Brew Notes", "打开复盘页确认")
            }
        }

        val buttonRow = style.row("ai/action-card/buttons").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val active = !committed && !undone && onReview != null
        val actionButton = style.button(Button(context), primary = active && !isDanger, outline = isDanger && active).apply {
            tag = "ai/action-card/review"
            text = actionLabel
            if (isDanger && active) {
                setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                        intArrayOf(style.onDisabled, context.getColor(R.color.mobile_danger)),
                    ),
                )
            }
            if (card.kind == AiActionCard.Kind.CURVE_META) {
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
            }
            isEnabled = active
            setOnClickListener {
                if (!committed && !undone) {
                    val picked = selectedDeleteIds?.toSet()
                    if (selectedDeleteIds != null && picked.isNullOrEmpty()) return@setOnClickListener
                    onReview?.invoke(picked)
                }
            }
        }
        actionButtonRef = actionButton
        buttonRow.addView(actionButton, LayoutParams(-2, -2))

        if (committed && !undone && canUndo && onUndo != null) {
            val undoButton = style.button(Button(context), outline = true).apply {
                tag = "ai/action-card/undo"
                text = context.getString(R.string.ai_card_action_undo)
                setOnClickListener { onUndo.invoke() }
            }
            buttonRow.addView(undoButton, LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        }

        addView(buttonRow, LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        if ((committed && !canUndo) || undone) {
            alpha = 0.68f
        }
    }
}
