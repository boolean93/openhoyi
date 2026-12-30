package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils

/** Studio-styled Tools dialog for both ExtractionFragment and ExtractionActivity. */
internal class ExtractionToolsDialog(
    private val activity: Activity,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    private val sources: Map<String, Button>,
    private val showStatusEntry: Boolean,
    private val onStatusClick: (() -> Unit)?,
    private val onActionClick: (String, Button) -> Unit,
    private val automaticReview: ShotReviewToolEntry,
    private val onReviewClick: (String) -> Unit,
    private val onDismissed: () -> Unit,
) {
    internal enum class NoticeTone { CRITICAL, WARNING, INFO }
    internal data class NoticeAction(val label: String, val onClick: () -> Unit)
    internal data class NoticeCard(
        val tone: NoticeTone,
        val title: String,
        val detail: String,
        val action: NoticeAction? = null,
    )

    private val dark = visual.isDark
    private fun dp(value: Int) = style.dp(value)
    private val cardFill = if (dark) Color.parseColor("#1E1E21") else Color.parseColor("#F7F7F4")
    private val iconBoxFill = if (dark) Color.parseColor("#27272B") else Color.parseColor("#EAEAE6")
    private val okGreen = if (dark) Color.parseColor("#56B881") else Color.parseColor("#2F8057")

    private val headerBadge: TextView
    private val noticesSection: LinearLayout
    private val noticesCaption: TextView
    private val noticesStack: LinearLayout
    val statusButton: Button?
    private val actionsCaption: TextView
    private val actionsCard: LinearLayout
    val actionButtons: LinkedHashMap<Button, Button> = linkedMapOf()
    private val actionEntries: MutableList<Pair<View, Button>> = mutableListOf()
    private var lastCardsKey: String? = null
    val dialog: AlertDialog

    init {
        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(dp(1).coerceAtLeast(1), style.border)
            }
        }

        // Header: title + optional status badge pill + circular close button (>= 48dp hit target)
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(dp(20), dp(12), dp(8), dp(8))
        }
        val titleWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val heading = style.text(activity.getString(R.string.task_tools), TaskProductVisualStyle.section).apply {
            tag = "app-dialog-title"
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        titleWrap.addView(heading, LinearLayout.LayoutParams(-2, -2))
        headerBadge = style.text("", TaskProductVisualStyle.Type(12, 550, 16)).apply {
            setPadding(dp(9), dp(3), dp(9), dp(3))
            visibility = View.GONE
        }
        titleWrap.addView(headerBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        header.addView(titleWrap, LinearLayout.LayoutParams(0, -2, 1f))

        val closeButton = Button(activity).apply {
            tag = "product/extraction/tools-close"
            text = ""
            contentDescription = activity.getString(R.string.live_recipe_sheet_close)
            minWidth = dp(48); minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
            setPadding(0, 0, 0, 0)
            stateListAnimator = null; elevation = 0f
            val disc = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (dark) Color.parseColor("#232327") else Color.parseColor("#ECECE8"))
                setStroke(dp(1).coerceAtLeast(1), style.border)
            }
            val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            val ripple = RippleDrawable(ColorStateList.valueOf(style.selected), disc, mask)
            background = InsetDrawable(ripple, dp(8), dp(8), dp(8), dp(8))
            foreground = CloseGlyphDrawable(activity.resources.displayMetrics.density, style.muted)
        }
        header.addView(closeButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        shell.addView(header, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(2), dp(18), dp(18))
        }

        // Section 1: Inline notice cards (only visible when notices exist)
        noticesSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        noticesCaption = style.text(
            activity.getString(R.string.extraction_tools_section_notices),
            TaskProductVisualStyle.Type(12, 500, 17),
            secondary = true,
        )
        noticesSection.addView(noticesCaption, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        noticesStack = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        noticesSection.addView(noticesStack, LinearLayout.LayoutParams(-1, -2))
        body.addView(noticesSection, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Status entry button (direct child of body, positioned before automaticReview for test contract)
        statusButton = if (showStatusEntry) {
            Button(activity).apply {
                tag = "product/extraction/tool/status"
                styleStandaloneRow(this, StatusIconDrawable(activity.resources.displayMetrics.density, okGreen, filledDot = true))
                setOnClickListener {
                    dialog.dismiss()
                    onStatusClick?.invoke()
                }
            }.also { button ->
                body.addView(button, LinearLayout.LayoutParams(-1, -2))
            }
        } else null

        // Automatic AI shot review entry (direct child of body, immediately after statusButton)
        val reviewButton = automaticReview.addMenu(body) { review ->
            onReviewClick(review)
        }
        styleStandaloneRow(reviewButton, ToolActionIconDrawable(activity.resources.displayMetrics.density, "ai", iconBoxFill, style.accent))
        (reviewButton.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = dp(10)
            bottomMargin = 0
        }

        // Section 2: Cup actions grouped card
        actionsCaption = style.text(
            activity.getString(R.string.extraction_tools_section_actions),
            TaskProductVisualStyle.Type(12, 500, 17),
            secondary = true,
        )
        body.addView(actionsCaption, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(14)
            bottomMargin = dp(8)
        })

        actionsCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardFill)
                setStroke(dp(1).coerceAtLeast(1), style.border)
                cornerRadius = dp(14).toFloat()
            }
            clipToOutline = true
        }
        sources.forEach { (key, source) ->
            val divider = View(activity).apply {
                setBackgroundColor(style.border)
                visibility = View.GONE
            }
            actionsCard.addView(divider, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply {
                marginStart = dp(52)
            })
            val rowButton = Button(activity).apply {
                tag = "product/extraction/tool/$key"
                text = source.text
                styleGroupedRow(this, key)
                setOnClickListener { onActionClick(key, source) }
            }
            actionsCard.addView(rowButton, LinearLayout.LayoutParams(-1, -2))
            actionButtons[source] = rowButton
            actionEntries += divider to rowButton
        }
        body.addView(actionsCard, LinearLayout.LayoutParams(-1, -2))

        val scroller = ScrollView(activity).apply {
            tag = "app-dialog-body"
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        closeButton.setOnClickListener { dialog.dismiss() }
        dialog.setOnShowListener { AppDialog.size(dialog, activity, style, maxWidthDp = 440) }
        dialog.setOnDismissListener { onDismissed() }
        dialog.show()
    }

    fun syncActions(isVisible: (Button) -> Boolean) {
        var anyVisible = false
        actionEntries.forEach { (divider, menuButton) ->
            val source = actionButtons.entries.first { it.value === menuButton }.key
            val visible = isVisible(source)
            menuButton.text = source.text
            menuButton.contentDescription = source.contentDescription
            menuButton.isEnabled = source.isEnabled
            menuButton.alpha = if (source.isEnabled) 1f else 0.45f
            menuButton.visibility = if (visible) View.VISIBLE else View.GONE
            divider.visibility = if (visible && anyVisible) View.VISIBLE else View.GONE
            if (visible) anyVisible = true
        }
        actionsCaption.visibility = if (anyVisible) View.VISIBLE else View.GONE
        actionsCard.visibility = if (anyVisible) View.VISIBLE else View.GONE
    }

    fun updateStatus(
        badge: ExtractionStatusPresentation.Badge,
        cards: List<NoticeCard>,
        statusTitle: String,
    ) {
        // Header badge pill
        if (cards.isEmpty()) {
            headerBadge.visibility = View.GONE
        } else {
            val (bg, stroke, ink, labelRes) = when (badge) {
                ExtractionStatusPresentation.Badge.CRITICAL -> Quad(
                    if (dark) Color.parseColor("#2C1819") else Color.parseColor("#FFF1F0"),
                    if (dark) Color.parseColor("#8A3331") else Color.parseColor("#E5A3A2"),
                    if (dark) Color.parseColor("#F08A88") else visual.stop,
                    R.string.extraction_tools_badge_critical,
                )
                ExtractionStatusPresentation.Badge.WARNING -> Quad(
                    visual.warningSurface,
                    visual.warningBorder,
                    visual.warningInk,
                    R.string.extraction_tools_badge_warning,
                )
                ExtractionStatusPresentation.Badge.NONE -> Quad(
                    style.selected,
                    style.border,
                    style.muted,
                    R.string.extraction_tools_badge_info,
                )
            }
            headerBadge.visibility = View.VISIBLE
            headerBadge.text = activity.getString(labelRes, cards.size)
            headerBadge.setTextColor(ink)
            headerBadge.background = GradientDrawable().apply {
                setColor(bg)
                setStroke(dp(1).coerceAtLeast(1), stroke)
                cornerRadius = dp(999).toFloat()
            }
        }

        // Inline notice cards (only rebuild when content changes)
        val key = cards.joinToString("|") { "${it.tone}:${it.title}:${it.detail}:${it.action?.label.orEmpty()}" }
        if (key != lastCardsKey) {
            lastCardsKey = key
            noticesStack.removeAllViews()
            if (cards.isEmpty()) {
                noticesSection.visibility = View.GONE
            } else {
                noticesSection.visibility = View.VISIBLE
                noticesCaption.text = activity.getString(
                    if (badge == ExtractionStatusPresentation.Badge.NONE) R.string.extraction_tools_section_status
                    else R.string.extraction_tools_section_notices,
                )
                cards.forEachIndexed { index, card ->
                    noticesStack.addView(
                        buildNoticeCardView(card),
                        LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(8) },
                    )
                }
            }
        }

        // Status entry row
        statusButton?.let { row ->
            val displayText = if (cards.isEmpty()) {
                activity.getString(R.string.home_live_status) + " · " + activity.getString(R.string.extraction_tools_status_all_clear)
            } else {
                statusTitle
            }
            if (row.text.toString() != displayText) row.text = displayText
            val dotColor = when (badge) {
                ExtractionStatusPresentation.Badge.CRITICAL -> if (dark) Color.parseColor("#E55A57") else visual.stop
                ExtractionStatusPresentation.Badge.WARNING -> visual.warningInk
                ExtractionStatusPresentation.Badge.NONE -> if (cards.isEmpty()) okGreen else style.muted
            }
            val lead = StatusIconDrawable(activity.resources.displayMetrics.density, dotColor, filledDot = cards.isEmpty())
            val chev = ChevronDrawable(activity.resources.displayMetrics.density, ColorUtils.setAlphaComponent(style.muted, 185))
            row.setCompoundDrawablesRelativeWithIntrinsicBounds(lead, null, chev, null)
        }
    }

    private fun buildNoticeCardView(card: NoticeCard): View {
        val (bg, stroke, badgeFill, badgeGlyph, subColor, ctaBg, ctaBorder, ctaInk) = when (card.tone) {
            NoticeTone.CRITICAL -> CardColors(
                bg = if (dark) Color.parseColor("#2C1819") else Color.parseColor("#FFF1F0"),
                stroke = if (dark) Color.parseColor("#8A3331") else Color.parseColor("#E5A3A2"),
                badgeFill = if (dark) Color.parseColor("#E55A57") else visual.stop,
                badgeGlyph = Color.WHITE,
                subColor = if (dark) Color.parseColor("#E2B8B7") else Color.parseColor("#7D2C2B"),
                ctaBg = if (dark) ColorUtils.setAlphaComponent(Color.parseColor("#E55A57"), 45) else ColorUtils.setAlphaComponent(visual.stop, 26),
                ctaBorder = if (dark) ColorUtils.setAlphaComponent(Color.parseColor("#F08A88"), 110) else ColorUtils.setAlphaComponent(visual.stop, 95),
                ctaInk = if (dark) Color.parseColor("#FFD2D0") else visual.stop,
            )
            NoticeTone.WARNING -> CardColors(
                bg = if (dark) Color.parseColor("#292218") else visual.warningSurface,
                stroke = if (dark) Color.parseColor("#6E5632") else visual.warningBorder,
                badgeFill = visual.warningInk,
                badgeGlyph = if (dark) Color.parseColor("#161618") else Color.WHITE,
                subColor = if (dark) Color.parseColor("#C5BFB4") else Color.parseColor("#6D5128"),
                ctaBg = if (dark) ColorUtils.setAlphaComponent(visual.warningInk, 40) else ColorUtils.setAlphaComponent(visual.warningInk, 24),
                ctaBorder = if (dark) ColorUtils.setAlphaComponent(visual.warningInk, 95) else ColorUtils.setAlphaComponent(visual.warningInk, 85),
                ctaInk = if (dark) Color.parseColor("#F5DDA4") else visual.warningInk,
            )
            NoticeTone.INFO -> CardColors(
                bg = cardFill,
                stroke = style.border,
                badgeFill = if (dark) Color.parseColor("#35353B") else Color.parseColor("#E0E0DA"),
                badgeGlyph = style.ink,
                subColor = style.muted,
                ctaBg = style.selected,
                ctaBorder = style.border,
                ctaInk = style.ink,
            )
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = dp(52)
            setPadding(dp(12), dp(10), dp(10), dp(10))
            val shape = GradientDrawable().apply {
                setColor(bg)
                setStroke(dp(1).coerceAtLeast(1), stroke)
                cornerRadius = dp(14).toFloat()
            }
            val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(14).toFloat() }
            background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, mask)
            setOnClickListener {
                dialog.dismiss()
                onStatusClick?.invoke()
            }
        }

        val badgeView = View(activity).apply {
            background = NoticeBadgeDrawable(
                activity.resources.displayMetrics.density,
                badgeFill,
                badgeGlyph,
                exclamation = card.tone != NoticeTone.INFO,
            )
        }
        container.addView(badgeView, LinearLayout.LayoutParams(dp(20), dp(20)).apply {
            gravity = Gravity.TOP
            topMargin = dp(2)
        })

        val textColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleView = style.text(card.title, TaskProductVisualStyle.Type(14, 550, 19)).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        textColumn.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        if (card.detail.isNotBlank() && card.detail != card.title) {
            val detailView = style.text(card.detail, TaskProductVisualStyle.Type(12, 400, 17)).apply {
                setTextColor(subColor)
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
            }
            textColumn.addView(detailView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }
        container.addView(textColumn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })

        card.action?.let { cta ->
            val pillButton = Button(activity).apply {
                text = cta.label
                isAllCaps = false
                style.apply(this, TaskProductVisualStyle.Type(12, 550, 16))
                setTextColor(ctaInk)
                minWidth = dp(48); minimumWidth = dp(48)
                minHeight = dp(48); minimumHeight = dp(48)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(4), dp(12), dp(4))
                stateListAnimator = null; elevation = 0f
                val pill = GradientDrawable().apply {
                    setColor(ctaBg)
                    setStroke(dp(1).coerceAtLeast(1), ctaBorder)
                    cornerRadius = dp(999).toFloat()
                }
                val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(999).toFloat() }
                val ripple = RippleDrawable(ColorStateList.valueOf(style.selected), pill, mask)
                background = InsetDrawable(ripple, 0, dp(8), 0, dp(8))
                setOnClickListener {
                    dialog.dismiss()
                    cta.onClick()
                }
            }
            container.addView(pillButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        return container
    }

    private fun styleStandaloneRow(button: Button, leading: Drawable) {
        button.isAllCaps = false
        style.apply(button, TaskProductVisualStyle.Type(14, 500, 20))
        button.setTextColor(style.ink)
        button.setSingleLine(false); button.maxLines = Int.MAX_VALUE; button.ellipsize = null
        button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        button.minHeight = dp(52); button.minimumHeight = dp(52)
        button.minWidth = dp(48); button.minimumWidth = dp(48)
        button.setPadding(dp(14), dp(10), dp(12), dp(10))
        button.stateListAnimator = null; button.elevation = 0f
        val shape = GradientDrawable().apply {
            setColor(cardFill)
            setStroke(dp(1).coerceAtLeast(1), style.border)
            cornerRadius = dp(14).toFloat()
        }
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(14).toFloat() }
        button.background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, mask)
        val chev = ChevronDrawable(activity.resources.displayMetrics.density, ColorUtils.setAlphaComponent(style.muted, 185))
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(leading, null, chev, null)
        button.compoundDrawablePadding = dp(10)
    }

    private fun styleGroupedRow(button: Button, key: String) {
        button.isAllCaps = false
        style.apply(button, TaskProductVisualStyle.Type(15, 500, 21))
        button.setTextColor(style.ink)
        button.setSingleLine(false); button.maxLines = Int.MAX_VALUE; button.ellipsize = null
        button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        button.minHeight = dp(52); button.minimumHeight = dp(52)
        button.minWidth = dp(48); button.minimumWidth = dp(48)
        button.setPadding(dp(12), dp(10), dp(12), dp(10))
        button.stateListAnimator = null; button.elevation = 0f
        val mask = GradientDrawable().apply { setColor(Color.WHITE) }
        button.background = RippleDrawable(ColorStateList.valueOf(style.selected), null, mask)
        val iconInk = ColorUtils.setAlphaComponent(style.ink, 224)
        val leading = ToolActionIconDrawable(activity.resources.displayMetrics.density, key, iconBoxFill, iconInk)
        val chev = ChevronDrawable(activity.resources.displayMetrics.density, ColorUtils.setAlphaComponent(style.muted, 185))
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(leading, null, chev, null)
        button.compoundDrawablePadding = dp(12)
    }

    private data class Quad(val bg: Int, val stroke: Int, val ink: Int, val labelRes: Int)
    private data class CardColors(
        val bg: Int,
        val stroke: Int,
        val badgeFill: Int,
        val badgeGlyph: Int,
        val subColor: Int,
        val ctaBg: Int,
        val ctaBorder: Int,
        val ctaInk: Int,
    )
}

private class CloseGlyphDrawable(private val d: Float, color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * d
        strokeCap = Paint.Cap.ROUND
    }
    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY(); val r = 4.5f * d
        canvas.drawLine(cx - r, cy - r, cx + r, cy + r, paint)
        canvas.drawLine(cx + r, cy - r, cx - r, cy + r, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private class ChevronDrawable(private val d: Float, color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    override fun getIntrinsicWidth() = (16 * d).toInt()
    override fun getIntrinsicHeight() = (16 * d).toInt()
    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
        path.reset()
        path.moveTo(cx - 2.2f * d, cy - 4.2f * d)
        path.lineTo(cx + 2.4f * d, cy)
        path.lineTo(cx - 2.2f * d, cy + 4.2f * d)
        canvas.drawPath(path, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private class StatusIconDrawable(private val d: Float, private val color: Int, private val filledDot: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun getIntrinsicWidth() = (18 * d).toInt()
    override fun getIntrinsicHeight() = (18 * d).toInt()
    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
        if (filledDot) {
            paint.style = Paint.Style.FILL
            paint.color = ColorUtils.setAlphaComponent(color, 44)
            canvas.drawCircle(cx, cy, 7f * d, paint)
            paint.color = color
            canvas.drawCircle(cx, cy, 3.6f * d, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * d
            paint.color = color
            canvas.drawCircle(cx, cy, 6.5f * d, paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy - 2.4f * d, 0.9f * d, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(cx, cy - 0.2f * d, cx, cy + 3.0f * d, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private class NoticeBadgeDrawable(
    private val d: Float,
    private val fillColor: Int,
    private val glyphColor: Int,
    private val exclamation: Boolean,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun getIntrinsicWidth() = (20 * d).toInt()
    override fun getIntrinsicHeight() = (20 * d).toInt()
    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
        val r = minOf(bounds.width(), bounds.height()) / 2f
        paint.style = Paint.Style.FILL
        paint.color = fillColor
        canvas.drawCircle(cx, cy, r, paint)
        paint.color = glyphColor
        paint.strokeWidth = 1.7f * d
        paint.strokeCap = Paint.Cap.ROUND
        if (exclamation) {
            paint.style = Paint.Style.STROKE
            canvas.drawLine(cx, cy - 3.6f * d, cx, cy + 0.8f * d, paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy + 3.6f * d, 1.05f * d, paint)
        } else {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy - 3.3f * d, 1.05f * d, paint)
            paint.style = Paint.Style.STROKE
            canvas.drawLine(cx, cy - 0.5f * d, cx, cy + 3.7f * d, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private class ToolActionIconDrawable(
    private val d: Float,
    private val key: String,
    private val boxFill: Int,
    private val ink: Int,
) : Drawable() {
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = boxFill; style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val path = Path()
    override fun getIntrinsicWidth() = (30 * d).toInt()
    override fun getIntrinsicHeight() = (30 * d).toInt()
    override fun draw(canvas: Canvas) {
        rect.set(bounds)
        canvas.drawRoundRect(rect, 9f * d, 9f * d, boxPaint)
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
        path.reset()
        when (key) {
            "choose-beans" -> {
                canvas.save()
                canvas.rotate(-28f, cx, cy)
                rect.set(cx - 4.2f * d, cy - 5.6f * d, cx + 4.2f * d, cy + 5.6f * d)
                canvas.drawOval(rect, stroke)
                path.moveTo(cx, cy - 5.2f * d)
                path.cubicTo(cx - 1.5f * d, cy - 1.5f * d, cx + 1.5f * d, cy + 1.5f * d, cx, cy + 5.2f * d)
                canvas.drawPath(path, stroke)
                canvas.restore()
            }
            "choose-curve", "reference-choice" -> {
                path.moveTo(cx - 6f * d, cy + 4f * d)
                path.lineTo(cx - 2.5f * d, cy - 1.5f * d)
                path.lineTo(cx + 1.2f * d, cy + 1.2f * d)
                path.lineTo(cx + 5.8f * d, cy - 4.5f * d)
                canvas.drawPath(path, stroke)
                canvas.drawLine(cx - 6f * d, cy + 6f * d, cx + 6f * d, cy + 6f * d, stroke)
            }
            "connect-devices" -> {
                path.moveTo(cx - 2.6f * d, cy - 2.6f * d)
                path.lineTo(cx + 3.2f * d, cy + 2.6f * d)
                path.lineTo(cx, cy + 5.8f * d)
                path.lineTo(cx, cy - 5.8f * d)
                path.lineTo(cx + 3.2f * d, cy - 2.6f * d)
                path.lineTo(cx - 2.6f * d, cy + 2.6f * d)
                canvas.drawPath(path, stroke)
            }
            "prepare", "cancel-prepare" -> {
                rect.set(cx - 2.2f * d, cy - 5.8f * d, cx + 2.2f * d, cy + 2.2f * d)
                canvas.drawRoundRect(rect, 2.2f * d, 2.2f * d, stroke)
                canvas.drawCircle(cx, cy + 3.4f * d, 3.0f * d, stroke)
                if (key == "cancel-prepare") {
                    canvas.drawLine(cx - 5.5f * d, cy - 5.5f * d, cx + 5.5f * d, cy + 5.5f * d, stroke)
                }
            }
            "ai" -> {
                path.moveTo(cx, cy - 5.8f * d)
                path.lineTo(cx + 1.6f * d, cy - 1.6f * d)
                path.lineTo(cx + 5.8f * d, cy)
                path.lineTo(cx + 1.6f * d, cy + 1.6f * d)
                path.lineTo(cx, cy + 5.8f * d)
                path.lineTo(cx - 1.6f * d, cy + 1.6f * d)
                path.lineTo(cx - 5.8f * d, cy)
                path.lineTo(cx - 1.6f * d, cy - 1.6f * d)
                path.close()
                canvas.drawPath(path, stroke)
            }
            "mock-manual-lever" -> {
                // Minimalist manual lever arm + pivot
                canvas.drawCircle(cx - 4.2f * d, cy + 3.8f * d, 2.0f * d, stroke)
                canvas.drawLine(cx - 2.6f * d, cy + 2.4f * d, cx + 4.4f * d, cy - 4.4f * d, stroke)
                canvas.drawCircle(cx + 5.0f * d, cy - 5.0f * d, 1.4f * d, stroke)
            }
            else -> { // overview & fallback
                rect.set(cx - 5.2f * d, cy - 5.6f * d, cx + 5.2f * d, cy + 5.6f * d)
                canvas.drawRoundRect(rect, 2f * d, 2f * d, stroke)
                canvas.drawLine(cx - 2.6f * d, cy - 2.2f * d, cx + 2.6f * d, cy - 2.2f * d, stroke)
                canvas.drawLine(cx - 2.6f * d, cy + 0.5f * d, cx + 2.6f * d, cy + 0.5f * d, stroke)
                canvas.drawLine(cx - 2.6f * d, cy + 3.2f * d, cx + 1.0f * d, cy + 3.2f * d, stroke)
            }
        }
    }
    override fun setAlpha(alpha: Int) { boxPaint.alpha = alpha; stroke.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { boxPaint.colorFilter = colorFilter; stroke.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
