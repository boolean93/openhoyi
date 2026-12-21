package io.openhoyi.mobile

import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Displays an explicit preview or a matched ledger receipt; never changes inventory. */
internal class DoseBalanceView(private val activity: ThemedActivity, private val receipt: Boolean = false,
    private val style: TaskProductVisualStyle? = null) : LinearLayout(activity) {
    private val before: TextView
    private val after: TextView
    private val beforeDots: StudioDotMatrixView?
    private val afterDots: StudioDotMatrixView?
    private val summary: TextView
    private val occurredTime: TextView
    init {
        if (style == null) {
        beforeDots = null
        afterDots = null
        orientation = VERTICAL
        visibility = View.GONE
        setPadding(0, dp(16), 0, dp(16))
        val row = LinearLayout(activity).apply {
            orientation = HORIZONTAL; isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL
            this@DoseBalanceView.addView(this, LayoutParams(-1, -2))
        }
        fun value(label: Int, accent: Boolean): TextView {
            val cell = LinearLayout(activity).apply { orientation = VERTICAL }
            row.addView(cell, LayoutParams(0, -2, 1f))
            HoyiUi.label(activity, cell, activity.getString(label), 14, muted = true)
            return HoyiUi.label(activity, cell, "", 40, true).apply {
                typeface = TaskTypography.face(activity, 700)
                fontFeatureSettings = "tnum"
                if (accent) setTextColor(if (activity.isStudioStyle()) TaskProductVisualStyle(activity).accent else activity.appColor(R.color.mobile_accent))
            }
        }
        before = value(R.string.dose_balance_before, false)
        HoyiUi.label(activity, row, if (resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) "←" else "→", 24, muted = true).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setPadding(dp(8), 0, dp(8), 0)
        }
        after = value(R.string.dose_balance_after, true)
        summary = HoyiUi.label(activity, this, "", 14, muted = true).apply {
            tag = if (receipt) "dose-balance-receipt" else "dose-balance-preview"
            setPadding(0, dp(8), 0, 0)
        }
        occurredTime = HoyiUi.label(activity, this, "", 13, muted = true).apply {
            tag = "dose-balance-receipt-time"
            setPadding(0, dp(2), 0, 0)
            visibility = View.GONE
        }
        } else {
            orientation = VERTICAL; visibility = View.GONE
            tag = if (receipt) "product/preparation/receipt" else "product/preparation/preview"
            val id = if (receipt) "receipt" else "preview"
            if (style.studio) {
                background = style.shape(style.page, outline = true, radius = 14)
                setPadding(dp(14), dp(14), dp(14), dp(18))
            }
            addView(
                style.text(
                    activity.getString(if (receipt) R.string.bean_workflow_receipt else R.string.bean_workflow_preview),
                    if (style.studio) TaskProductVisualStyle.auxiliary else TaskProductVisualStyle.section,
                    secondary = style.studio,
                ),
                LayoutParams(-1, -2).apply { bottomMargin = dp(if (style.studio) 10 else 4) },
            )
            val row = style.row().apply {
                gravity = if (style.studio) Gravity.TOP else Gravity.CENTER_VERTICAL
            }
            addView(row, LayoutParams(-1, -2))
            fun value(label: Int, key: String, accent: Boolean): Pair<TextView, StudioDotMatrixView?> {
                val cell = style.column()
                row.addView(cell, LayoutParams(0, -2, 1f))
                val quantity = style.quantity("", "g", TaskProductVisualStyle.largeValue, "product/preparation/$id/$key")
                if (accent) listOf("number", "unit").forEach { part ->
                    quantity.findViewWithTag<TextView>("product/preparation/$id/$key/$part").setTextColor(style.accent)
                }
                val dots = if (style.studio) {
                    quantity.visibility = View.GONE
                    cell.addView(quantity, LayoutParams(0, 0))
                    val dotRow = style.row().apply { gravity = Gravity.BOTTOM }
                    val dotView = StudioDotMatrixView(
                        activity,
                        dotPitchSp = 4.6f,
                        dotColor = if (accent) style.accent else style.ink,
                        alignStart = true,
                    )
                    dotRow.addView(dotView, LayoutParams(-2, -2))
                    dotRow.addView(
                        style.text("g", TaskProductVisualStyle.section, secondary = !accent).apply {
                            if (accent) setTextColor(style.accent)
                        },
                        LayoutParams(-2, -2).apply { marginStart = dp(6) },
                    )
                    cell.addView(dotRow, LayoutParams(-1, -2))
                    dotView
                } else {
                    cell.addView(quantity, LayoutParams(-1, -2))
                    null
                }
                cell.addView(
                    style.text(activity.getString(label), TaskProductVisualStyle.auxiliary, secondary = true),
                    LayoutParams(-1, -2).apply { if (style.studio) topMargin = dp(6) },
                )
                return quantity.findViewWithTag<TextView>("product/preparation/$id/$key/number") to dots
            }
            val beforePair = value(R.string.dose_balance_before, "before", false)
            before = beforePair.first
            beforeDots = beforePair.second
            row.addView(android.widget.ImageView(activity).apply {
                setImageDrawable(HomeVisualIcon.drawable(activity, "back", style.muted))
                scaleX = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) 1f else -1f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(24), dp(24)).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
                if (style.studio) topMargin = dp(6)
            })
            val afterPair = value(R.string.dose_balance_after, "after", true)
            after = afterPair.first
            afterDots = afterPair.second
            val notice = style.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = style.shape(style.selected)
            }
            addView(notice, LayoutParams(-1, -2).apply { topMargin = dp(10) })
            notice.addView(HomeVisualIcon(activity, "info", style.accent), LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
            summary = style.text("", TaskProductVisualStyle.auxiliary, if (receipt) "dose-balance-receipt" else "dose-balance-preview")
            occurredTime = style.text("", TaskProductVisualStyle.auxiliary, "dose-balance-receipt-time", secondary = true).apply {
                fontFeatureSettings = "tnum"
                visibility = View.GONE
            }
            val noticeWords = object : LinearLayout(activity) {
                init {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                    addView(summary, LayoutParams(-2, -2))
                    addView(occurredTime, LayoutParams(-2, -2))
                }
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    if (occurredTime.visibility != View.VISIBLE) {
                        orientation = HORIZONTAL
                        (summary.layoutParams as LayoutParams).apply { width = -1; weight = 0f; marginEnd = 0 }
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                        return
                    }
                    val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    summary.measure(free, free)
                    occurredTime.measure(free, free)
                    val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                    val inline = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED ||
                        summary.measuredWidth + dp(12) + occurredTime.measuredWidth <= available
                    orientation = if (inline) HORIZONTAL else VERTICAL
                    (summary.layoutParams as LayoutParams).apply {
                        width = if (inline) 0 else -1
                        weight = if (inline) 1f else 0f
                        marginEnd = if (inline) dp(12) else 0
                    }
                    (occurredTime.layoutParams as LayoutParams).apply {
                        width = if (inline) -2 else -1
                        topMargin = if (inline) 0 else dp(2)
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
            notice.addView(noticeWords, LayoutParams(0, -2, 1f))
        }
    }
    fun update(beforeMg: Long?, afterMg: Long?, occurredAtEpochMs: Long? = null) {
        if (beforeMg == null || afterMg == null) {
            visibility = View.GONE
            summary.text = ""
            occurredTime.text = ""
            occurredTime.visibility = View.GONE
            beforeDots?.value = "—"
            afterDots?.value = "—"
            return
        }
        fun quantity(mg: Long) = SpannableString(BeanQuantity.formatGrams(mg) + " g").apply {
            setSpan(RelativeSizeSpan(.55f), length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val beforeText = BeanQuantity.formatGrams(beforeMg)
        val afterText = BeanQuantity.formatGrams(afterMg)
        if (style == null) { before.text = quantity(beforeMg); after.text = quantity(afterMg) }
        else {
            before.text = beforeText; after.text = afterText
            beforeDots?.value = beforeText; afterDots?.value = afterText
        }
        summary.text = activity.getString(if (receipt) R.string.dose_balance_receipt else R.string.dose_balance_preview,
            beforeText, afterText)
        val timeText = if (receipt) BeanEventTimeFormat.deductedLabel(activity, occurredAtEpochMs) else null
        occurredTime.text = timeText.orEmpty()
        occurredTime.visibility = if (timeText != null) View.VISIBLE else View.GONE
        visibility = View.VISIBLE
    }
    private fun dp(value: Int) = HoyiUi.dp(activity, value)
}
