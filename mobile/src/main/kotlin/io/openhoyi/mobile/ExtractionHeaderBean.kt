package io.openhoyi.mobile

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import java.util.UUID

/** Compact inline bean and dose presentation beside the curve title in the extraction header. */
internal object ExtractionHeaderBean {
    data class Display(
        val label: String,
        val summary: String,
        val unconfirmed: Boolean,
    )

    data class WidthAllocation(
        val identityWidth: Int,
        val beanWidth: Int,
    )

    data class InfoRow(
        val label: String,
        val value: String,
    )

    data class InfoDialogModel(
        val title: String,
        val rows: List<InfoRow>,
    )

    data class InfoDialogLabels(
        val doseLabel: String,
        val flavorLabel: String,
        val lastGrindLabel: String,
        val nextAdjustmentLabel: String,
    ) {
        companion object {
            fun from(context: Context): InfoDialogLabels = InfoDialogLabels(
                doseLabel = context.getString(R.string.task_recipe_dose),
                flavorLabel = context.getString(R.string.beans_flavor),
                lastGrindLabel = context.getString(R.string.extraction_bean_info_last_grind),
                nextAdjustmentLabel = context.getString(R.string.extraction_bean_info_next_adjustment),
            )
        }
    }

    /**
     * Builds the compact info rows shown when tapping the bean pill in the extraction header.
     * Omits every blank field so no empty rows or placeholders are rendered.
     */
    fun buildInfoDialogModel(
        beanName: String?,
        doseMg: Long?,
        flavorNotes: String?,
        lastGrind: String?,
        nextAdjustment: String?,
        labels: InfoDialogLabels,
    ): InfoDialogModel? {
        val cleanName = beanName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val rows = buildList {
            doseMg?.takeIf { it > 0L }?.let {
                add(InfoRow(labels.doseLabel, "${BeanQuantity.formatGrams(it)} g"))
            }
            flavorNotes?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add(InfoRow(labels.flavorLabel, it))
            }
            lastGrind?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add(InfoRow(labels.lastGrindLabel, it))
            }
            nextAdjustment?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add(InfoRow(labels.nextAdjustmentLabel, it))
            }
        }
        return InfoDialogModel(title = cleanName, rows = rows)
    }

    data class BatchStock(
        val batchId: String,
        val beanId: String,
        val balanceMg: Long,
        val archived: Boolean,
    )

    sealed interface RefillOutcome {
        data class Ready(
            val batchId: String,
            val beanId: String,
            val beanName: String,
            val doseMg: Long,
        ) : RefillOutcome

        data class Insufficient(
            val batchId: String,
            val beanId: String,
            val beanName: String,
            val remainingMg: Long,
            val requestedDoseMg: Long,
        ) : RefillOutcome

        data class Depleted(
            val beanId: String,
            val beanName: String,
        ) : RefillOutcome

        data class Missing(
            val beanName: String,
        ) : RefillOutcome
    }

    fun resolve(
        observedCup: Boolean,
        cupBeanName: String?,
        cupDoseMg: Long?,
        preparedBeanName: String?,
        preparedDoseMg: Long?,
        preparedConfirmed: Boolean,
    ): Display? {
        val rawName = if (observedCup) cupBeanName else preparedBeanName
        val name = rawName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val doseMg = (if (observedCup) cupDoseMg else preparedDoseMg)?.takeIf { it > 0L }
        val compactDose = doseMg?.let { "${BeanQuantity.formatGrams(it)}g" }
        val summaryDose = doseMg?.let { "${BeanQuantity.formatGrams(it)} g" }
        val label = if (compactDose != null) "· $name $compactDose" else "· $name"
        val summary = if (summaryDose != null) "$name · $summaryDose" else name
        return Display(
            label = label,
            summary = summary,
            unconfirmed = !observedCup && !preparedConfirmed,
        )
    }

    /**
     * Evaluates whether a completed cup's bean can be refilled in place for the next shot, or
     * surfaces an explicit shortage / depleted / missing-from-inventory reason.
     */
    fun evaluateRefill(
        cupBeanId: String?,
        cupBeanName: String?,
        cupDoseMg: Long?,
        preferredBatchId: String?,
        batches: List<BatchStock>,
    ): RefillOutcome? {
        val cleanName = cupBeanName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val doseMg = cupDoseMg?.takeIf { it > 0L } ?: return null
        val beanId = cupBeanId?.trim()?.takeIf { it.isNotEmpty() } ?: return RefillOutcome.Missing(cleanName)
        val activeBatches = batches.filter { it.beanId == beanId && !it.archived }
        if (activeBatches.isEmpty()) return RefillOutcome.Missing(cleanName)

        val preferred = preferredBatchId?.let { id -> activeBatches.firstOrNull { it.batchId == id } }
        if (preferred != null && preferred.balanceMg >= doseMg) {
            return RefillOutcome.Ready(preferred.batchId, beanId, cleanName, doseMg)
        }
        val bestFit = activeBatches
            .filter { it.balanceMg >= doseMg }
            .maxByOrNull { it.balanceMg }
        if (bestFit != null) {
            return RefillOutcome.Ready(bestFit.batchId, beanId, cleanName, doseMg)
        }
        val highestRemaining = activeBatches.maxByOrNull { it.balanceMg }
        if (highestRemaining != null && highestRemaining.balanceMg > 0L) {
            return RefillOutcome.Insufficient(
                batchId = highestRemaining.batchId,
                beanId = beanId,
                beanName = cleanName,
                remainingMg = highestRemaining.balanceMg,
                requestedDoseMg = doseMg,
            )
        }
        return RefillOutcome.Depleted(beanId, cleanName)
    }

    /**
     * Shares available horizontal title space between the curve name and inline bean pill without
     * letting either starve the other when both are long.
     */
    fun allocateWidths(
        availableWidth: Int,
        gap: Int,
        identityWidth: Int,
        beanWidth: Int,
    ): WidthAllocation {
        val safeAvailable = availableWidth.coerceAtLeast(0)
        val safeGap = gap.coerceAtLeast(0)
        val safeIdentity = identityWidth.coerceAtLeast(0)
        val safeBean = beanWidth.coerceAtLeast(0)
        if (safeBean == 0) {
            return WidthAllocation(identityWidth = minOf(safeIdentity, safeAvailable), beanWidth = 0)
        }
        if (safeIdentity + safeGap + safeBean <= safeAvailable) {
            return WidthAllocation(identityWidth = safeIdentity, beanWidth = safeBean)
        }
        val usable = (safeAvailable - safeGap).coerceAtLeast(0)
        val minIdentity = minOf(safeIdentity, (usable * 55) / 100)
        val maxBeanForMinIdentity = (usable - minIdentity).coerceAtLeast(0)
        val allocatedIdentity = if (safeBean <= maxBeanForMinIdentity) {
            minOf(safeIdentity, (usable - safeBean).coerceAtLeast(0))
        } else {
            minIdentity
        }
        val allocatedBean = minOf(safeBean, (usable - allocatedIdentity).coerceAtLeast(0))
        return WidthAllocation(identityWidth = allocatedIdentity, beanWidth = allocatedBean)
    }
}

/**
 * Studio v2.1 header bean capsule (34dp visible pill inside 48dp touch height, 999dp radius).
 * Truncates only the bean name on narrow widths while strictly preserving the default micro-badge,
 * dose/status tail, and dropdown caret.
 */
internal class ExtractionHeaderBeanPillView(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    compact: Boolean = false,
) : FrameLayout(context) {
    enum class Kind { HIDDEN, DEFAULT_READY, OVERRIDE_OR_PLAIN, SKIPPED, WARNING, EMPTY_SELECT }

    private fun dp(value: Int) = style.dp(value)

    private val dark = DefaultBeanUi.isDarkTheme(context)
    private val pillHeightPx = dp(if (compact) 30 else 34)
    private val touchHeightPx = dp(48)
    private val insetV = ((touchHeightPx - pillHeightPx) / 2).coerceAtLeast(0)

    private val badgeView = DefaultBeanUi.createDefaultBadge(
        context = context,
        style = style,
        tag = "product/extraction/bean/default-badge",
    ).apply {
        visibility = View.GONE
    }
    private val warnPrefixView = TextView(context).apply {
        text = "!"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11f else 12f)
        typeface = TaskTypography.face(context, 700)
        includeFontPadding = false
        setTextColor(visual.warningInk)
        visibility = View.GONE
    }
    private val nameView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 12f else 13f)
        typeface = TaskTypography.face(context, 500)
        includeFontPadding = false
        setSingleLine(true)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
    }
    private val dividerView = View(context).apply {
        visibility = View.GONE
    }
    private val tailView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 12f else 13f)
        typeface = TaskTypography.face(context, 500)
        includeFontPadding = false
        setSingleLine(true)
        maxLines = 1
        ellipsize = null
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    private val caretView = TextView(context).apply {
        text = "▾"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11f else 12f)
        typeface = TaskTypography.face(context, 500)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }

    private val gapSmall = dp(5)
    private val gapDivider = dp(6)
    private val innerRow = object : LinearLayout(context) {
        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(dp(if (compact) 8 else 10), 0, dp(if (compact) 8 else 10), 0)
            addView(badgeView, LayoutParams(-2, -2))
            addView(warnPrefixView, LayoutParams(-2, -2))
            addView(nameView, LayoutParams(-2, -2))
            addView(dividerView, LayoutParams(dp(1).coerceAtLeast(1), dp(12)))
            addView(tailView, LayoutParams(-2, -2))
            addView(caretView, LayoutParams(-2, -2))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val fixedViews = listOf(badgeView, warnPrefixView, dividerView, tailView, caretView)
            var fixedWidth = 0
            fixedViews.forEach { v ->
                if (v.visibility != View.GONE) {
                    v.measure(free, free)
                    val lp = v.layoutParams as LayoutParams
                    fixedWidth += v.measuredWidth + lp.marginStart + lp.marginEnd
                }
            }
            if (nameView.visibility != View.GONE) {
                val nameLp = nameView.layoutParams as LayoutParams
                if (mode == MeasureSpec.UNSPECIFIED) {
                    nameLp.width = LayoutParams.WRAP_CONTENT
                } else {
                    val avail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight - fixedWidth - nameLp.marginStart - nameLp.marginEnd).coerceAtLeast(0)
                    nameView.measure(free, free)
                    nameLp.width = if (nameView.measuredWidth <= avail) LayoutParams.WRAP_CONTENT else avail
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private var appliedStyleKey: Triple<Kind, Boolean, Boolean>? = null

    init {
        tag = "product/extraction/bean"
        minimumHeight = touchHeightPx
        minimumWidth = dp(48)
        setPadding(0, insetV, 0, insetV)
        addView(innerRow, LayoutParams(LayoutParams.WRAP_CONTENT, pillHeightPx, Gravity.CENTER_VERTICAL))
        keepOwnBackdropTreatment()
        visibility = View.GONE
    }

    private fun solidPillDrawable(fill: Int, strokeColor: Int): Drawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(fill)
            setStroke(dp(1).coerceAtLeast(1), strokeColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(style.selected), bg, mask)
    }

    private fun dashedPillDrawable(fill: Int, strokeColor: Int): Drawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(fill)
            setStroke(dp(1).coerceAtLeast(1), strokeColor, dp(4).toFloat(), dp(3).toFloat())
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(style.selected), bg, mask)
    }

    fun render(
        kind: Kind,
        primaryText: String,
        tailText: String? = null,
        showDefaultBadge: Boolean = false,
        showCaret: Boolean = false,
        clickable: Boolean = true,
        description: String = "",
    ) {
        if (kind == Kind.HIDDEN) {
            hide()
            return
        }
        val styleKey = Triple(kind, showDefaultBadge, clickable)
        if (appliedStyleKey != styleKey) {
            appliedStyleKey = styleKey
            val surfaceFill = if (style.studio) {
                if (dark) Color.parseColor("#1E1E21") else Color.parseColor("#FFFFFF")
            } else {
                style.surface
            }
            val borderStroke = if (style.studio) {
                if (dark) Color.parseColor("#2E2E34") else Color.parseColor("#E4E4E0")
            } else {
                style.border
            }
            when (kind) {
                Kind.DEFAULT_READY, Kind.OVERRIDE_OR_PLAIN -> {
                    innerRow.background = solidPillDrawable(surfaceFill, borderStroke)
                    nameView.setTextColor(style.ink)
                    tailView.setTextColor(style.muted)
                    caretView.setTextColor(style.muted)
                    dividerView.setBackgroundColor(borderStroke)
                }
                Kind.SKIPPED, Kind.EMPTY_SELECT -> {
                    val subtleFill = if (dark) Color.parseColor("#141416") else Color.parseColor("#FAFAF8")
                    innerRow.background = dashedPillDrawable(subtleFill, borderStroke)
                    nameView.setTextColor(style.muted)
                    tailView.setTextColor(style.muted)
                    caretView.setTextColor(style.muted)
                    dividerView.setBackgroundColor(borderStroke)
                }
                Kind.WARNING -> {
                    innerRow.background = solidPillDrawable(visual.warningSurface, visual.warningBorder)
                    nameView.setTextColor(visual.warningInk)
                    tailView.setTextColor(visual.warningInk)
                    caretView.setTextColor(visual.warningInk)
                    dividerView.setBackgroundColor(visual.warningBorder)
                }
                Kind.HIDDEN -> Unit
            }
            isClickable = clickable
            isFocusable = clickable
        }

        badgeView.visibility = if (showDefaultBadge) View.VISIBLE else View.GONE
        warnPrefixView.visibility = if (kind == Kind.WARNING) View.VISIBLE else View.GONE
        (nameView.layoutParams as LinearLayout.LayoutParams).marginStart =
            if (showDefaultBadge || kind == Kind.WARNING) gapSmall else 0

        if (nameView.text.toString() != primaryText) nameView.text = primaryText
        nameView.visibility = if (primaryText.isNotBlank()) View.VISIBLE else View.GONE

        val hasTail = !tailText.isNullOrBlank()
        dividerView.visibility = if (hasTail && primaryText.isNotBlank()) View.VISIBLE else View.GONE
        (dividerView.layoutParams as LinearLayout.LayoutParams).apply {
            marginStart = if (dividerView.visibility == View.VISIBLE) gapDivider else 0
            marginEnd = if (dividerView.visibility == View.VISIBLE) gapDivider else 0
        }
        if (hasTail) {
            if (tailView.text.toString() != tailText) tailView.text = tailText
            tailView.visibility = View.VISIBLE
        } else {
            tailView.visibility = View.GONE
        }

        caretView.visibility = if (showCaret) View.VISIBLE else View.GONE
        (caretView.layoutParams as LinearLayout.LayoutParams).marginStart =
            if (showCaret) gapSmall else 0

        if (contentDescription?.toString() != description) contentDescription = description
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
    }

    fun hide() {
        appliedStyleKey = null
        setOnClickListener(null)
        isClickable = false
        isFocusable = false
        contentDescription = ""
        if (visibility != View.GONE) visibility = View.GONE
    }
}

/**
 * Single-line left segment fused onto the Start Extraction button (split primary button).
 * Pure monochrome Studio v2.1 styling (zero green!) with amber reserved strictly for warnings.
 */
internal class ExtractionBeanQuickActionView(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    minHeightPx: Int,
    cornerRadiusDp: Int = 12,
    compact: Boolean = false,
) : LinearLayout(context) {
    enum class Tone { NONE, REFILL, READY, WARNING }

    private fun dp(value: Int) = style.dp(value)

    private val brightPrimarySurface = style.studio && visual.isDark
    private val leftRadii = dp(cornerRadiusDp).toFloat().let { r ->
        floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
    }

    private val refillFill: Int
        get() = when {
            brightPrimarySurface -> Color.parseColor("#DCDCD7")
            style.studio -> Color.parseColor("#242428")
            else -> ColorUtils.blendARGB(visual.liveStart, Color.BLACK, 0.16f)
        }
    private val refillInk: Int
        get() = if (brightPrimarySurface) Color.parseColor("#222226") else Color.parseColor("#E8E8EC")
    private val refillIconInk: Int
        get() = if (brightPrimarySurface) Color.parseColor("#52525A") else Color.parseColor("#B8B8C0")

    // Pure Studio v2.1 high-contrast monochrome (no green!)
    private val readyFill: Int
        get() = when {
            brightPrimarySurface -> Color.parseColor("#E6E6E2")
            style.studio -> Color.parseColor("#242428")
            else -> ColorUtils.blendARGB(visual.liveStart, Color.BLACK, 0.14f)
        }
    private val readyInk: Int
        get() = if (brightPrimarySurface) Color.parseColor("#111113") else Color.WHITE

    private val warnFill: Int
        get() = if (brightPrimarySurface) Color.parseColor("#7D4E16") else Color.parseColor("#302518")
    private val warnInk: Int
        get() = if (brightPrimarySurface) Color.parseColor("#FFF3DA") else Color.parseColor("#F0CF86")

    private val refillBg: Drawable by lazy {
        segmentDrawable(refillFill, if (brightPrimarySurface) 0x1F000000 else 0x33FFFFFF)
    }
    private val readyBg: Drawable by lazy {
        segmentDrawable(readyFill, if (brightPrimarySurface) 0x1F000000 else 0x33FFFFFF)
    }
    private val warnBg: Drawable by lazy { segmentDrawable(warnFill, 0x33FFFFFF) }

    private val refillRingIcon: Drawable by lazy {
        val sizePx = dp(15)
        val density = context.resources.displayMetrics.density
        object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.85f * density
                color = refillIconInk
            }
            override fun draw(canvas: Canvas) {
                val r = (minOf(bounds.width(), bounds.height()) - paint.strokeWidth) / 2f - 0.5f * density
                canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), r.coerceAtLeast(1f), paint)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
            override fun getIntrinsicWidth(): Int = sizePx
            override fun getIntrinsicHeight(): Int = sizePx
        }.apply { setBounds(0, 0, sizePx, sizePx) }
    }

    private val readyBeanIcon: Drawable? by lazy {
        val sizePx = dp(16)
        ContextCompat.getDrawable(context, R.drawable.nav_beans)?.mutate()?.let { raw ->
            val wrapped = DrawableCompat.wrap(raw)
            DrawableCompat.setTint(wrapped, readyInk)
            wrapped.setBounds(0, 0, sizePx, sizePx)
            wrapped
        }
    }

    private val warnAlertIcon: Drawable by lazy {
        val sizePx = dp(15)
        val density = context.resources.displayMetrics.density
        object : Drawable() {
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.65f * density
                strokeCap = Paint.Cap.ROUND
                color = warnInk
            }
            private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = warnInk
            }
            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                val s = minOf(bounds.width(), bounds.height()) / 24f
                canvas.drawCircle(cx, cy, 9.2f * s, strokePaint)
                canvas.drawLine(cx, cy - 4.2f * s, cx, cy + 0.6f * s, strokePaint)
                canvas.drawCircle(cx, cy + 4.1f * s, 1.25f * s, dotPaint)
            }
            override fun setAlpha(alpha: Int) {
                strokePaint.alpha = alpha
                dotPaint.alpha = alpha
            }
            override fun setColorFilter(colorFilter: ColorFilter?) {
                strokePaint.colorFilter = colorFilter
                dotPaint.colorFilter = colorFilter
            }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
            override fun getIntrinsicWidth(): Int = sizePx
            override fun getIntrinsicHeight(): Int = sizePx
        }.apply { setBounds(0, 0, sizePx, sizePx) }
    }

    private fun segmentDrawable(fill: Int, ripple: Int): Drawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = leftRadii
            setColor(fill)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = leftRadii
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(ripple), bg, mask)
    }

    private val label = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 13f else 14f)
        typeface = TaskTypography.face(context, 500)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        fontFeatureSettings = "tnum"
        setPadding(dp(if (compact) 11 else 14), 0, dp(if (compact) 11 else 14), 0)
    }
    private val seamDivider = View(context).apply {
        setBackgroundColor(if (brightPrimarySurface) 0x24000000 else 0x24FFFFFF)
    }

    private var appliedTone = Tone.NONE
    private var appliedLeadingIcon = true

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        tag = "product/extraction/bean-quick-action"
        minimumHeight = minHeightPx
        minimumWidth = dp(if (compact) 64 else 72)
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(seamDivider, LayoutParams(dp(1).coerceAtLeast(1), LayoutParams.MATCH_PARENT))
        keepOwnBackdropTreatment()
        isClickable = true
        isFocusable = true
        visibility = View.GONE
    }

    fun render(tone: Tone, text: String, description: String, showLeadingIcon: Boolean = true) {
        if (appliedTone != tone || appliedLeadingIcon != showLeadingIcon) {
            appliedTone = tone
            appliedLeadingIcon = showLeadingIcon
            when (tone) {
                Tone.REFILL -> {
                    background = refillBg
                    label.setTextColor(refillInk)
                    label.setCompoundDrawablesRelative(if (showLeadingIcon) refillRingIcon else null, null, null, null)
                    label.compoundDrawablePadding = if (showLeadingIcon) dp(6) else 0
                    seamDivider.setBackgroundColor(if (brightPrimarySurface) 0x24000000 else 0x24FFFFFF)
                }
                Tone.READY -> {
                    background = readyBg
                    label.setTextColor(readyInk)
                    label.setCompoundDrawablesRelative(if (showLeadingIcon) readyBeanIcon else null, null, null, null)
                    label.compoundDrawablePadding = if (showLeadingIcon) dp(6) else 0
                    seamDivider.setBackgroundColor(if (brightPrimarySurface) 0x22000000 else 0x28FFFFFF)
                }
                Tone.WARNING -> {
                    background = warnBg
                    label.setTextColor(warnInk)
                    label.setCompoundDrawablesRelative(if (showLeadingIcon) warnAlertIcon else null, null, null, null)
                    label.compoundDrawablePadding = if (showLeadingIcon) dp(6) else 0
                    seamDivider.setBackgroundColor(if (brightPrimarySurface) Color.TRANSPARENT else 0x24FFFFFF)
                }
                Tone.NONE -> Unit
            }
        }
        if (label.text.toString() != text) label.text = text
        if (contentDescription?.toString() != description) contentDescription = description
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
    }

    fun hide() {
        appliedTone = Tone.NONE
        appliedLeadingIcon = true
        setOnClickListener(null)
        setOnLongClickListener(null)
        isLongClickable = false
        if (visibility != View.GONE) visibility = View.GONE
    }
}

/** Shared extraction bean presentation (Studio v2.1 header pill + info/fallback dialogs + bottom dock split action). */
internal class ExtractionHeaderBeanBinder(
    private val activity: ThemedActivity,
    private val beanPillView: ExtractionHeaderBeanPillView,
    private val quickActionView: ExtractionBeanQuickActionView,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    private val isLocked: () -> Boolean,
    private val onRefresh: () -> Unit,
    private val onConfirmUnconfirmedDose: (() -> Unit)? = null,
) {
    private var beanInfoDialog: android.app.AlertDialog? = null

    private fun dp(value: Int) = style.dp(value)

    fun release() {
        beanInfoDialog?.dismiss()
        beanInfoDialog = null
    }

    fun bind(
        app: MobileApplication,
        active: Boolean,
        observedCup: Boolean,
        canOpenBeanPrep: Boolean,
        nextPreparedDose: BeanPreparation.Dose?,
        cupBeanId: String?,
        cupBeanName: String?,
        cupDoseMg: Long?,
        preferredBatchId: String?,
        effectiveBeanState: DefaultBeanResolver.EffectiveBeanState = DefaultBeanResolver.EffectiveBeanState.None,
    ) {
        bindHeaderPill(
            app = app,
            active = active,
            observedCup = observedCup,
            canOpenBeanPrep = canOpenBeanPrep,
            nextPreparedDose = nextPreparedDose,
            cupBeanId = cupBeanId,
            cupBeanName = cupBeanName,
            cupDoseMg = cupDoseMg,
            preferredBatchId = preferredBatchId,
            effectiveBeanState = effectiveBeanState,
        )
        bindQuickAction(
            app = app,
            active = active,
            observedCup = observedCup,
            canOpenBeanPrep = canOpenBeanPrep,
            nextPreparedDose = nextPreparedDose,
            cupBeanId = cupBeanId,
            cupBeanName = cupBeanName,
            cupDoseMg = cupDoseMg,
            preferredBatchId = preferredBatchId,
            effectiveBeanState = effectiveBeanState,
        )
    }

    private fun bindHeaderPill(
        app: MobileApplication,
        active: Boolean,
        observedCup: Boolean,
        canOpenBeanPrep: Boolean,
        nextPreparedDose: BeanPreparation.Dose?,
        cupBeanId: String?,
        cupBeanName: String?,
        cupDoseMg: Long?,
        preferredBatchId: String?,
        effectiveBeanState: DefaultBeanResolver.EffectiveBeanState,
    ) {
        // 1. Idle special default-bean states: Skipped or Stock/Disabled Warning.
        if (!active) {
            when (effectiveBeanState) {
                is DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot -> {
                    val text = activity.getString(R.string.extraction_bean_pill_skipped)
                    beanPillView.render(
                        kind = ExtractionHeaderBeanPillView.Kind.SKIPPED,
                        primaryText = text,
                        clickable = canOpenBeanPrep,
                        description = activity.getString(
                            R.string.extraction_bean_restore_desc,
                            effectiveBeanState.defaultBeanName,
                            BeanQuantity.formatGrams(effectiveBeanState.defaultDoseMg),
                        ),
                    )
                    beanPillView.setOnClickListener {
                        if (!canOpenBeanPrep || isLocked()) return@setOnClickListener
                        app.defaultBeanPreferences.restoreAfterSkip()
                        onRefresh()
                    }
                    return
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient -> {
                    val rem = BeanQuantity.formatGrams(effectiveBeanState.remainingMg)
                    val warnTail = activity.getString(R.string.extraction_bean_warn_insufficient_short, rem)
                    beanPillView.render(
                        kind = ExtractionHeaderBeanPillView.Kind.WARNING,
                        primaryText = effectiveBeanState.beanName,
                        tailText = warnTail,
                        showCaret = canOpenBeanPrep,
                        clickable = canOpenBeanPrep,
                        description = "${effectiveBeanState.beanName} · $warnTail",
                    )
                    beanPillView.setOnClickListener {
                        if (canOpenBeanPrep) showDefaultFallbackDialog(app, effectiveBeanState)
                    }
                    return
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted -> {
                    val warnTail = activity.getString(R.string.extraction_bean_warn_depleted_short)
                    beanPillView.render(
                        kind = ExtractionHeaderBeanPillView.Kind.WARNING,
                        primaryText = effectiveBeanState.beanName,
                        tailText = warnTail,
                        showCaret = canOpenBeanPrep,
                        clickable = canOpenBeanPrep,
                        description = "${effectiveBeanState.beanName} · $warnTail",
                    )
                    beanPillView.setOnClickListener {
                        if (canOpenBeanPrep) showDefaultFallbackDialog(app, effectiveBeanState)
                    }
                    return
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultArchived -> {
                    val warnTail = activity.getString(R.string.extraction_bean_warn_disabled_short)
                    beanPillView.render(
                        kind = ExtractionHeaderBeanPillView.Kind.WARNING,
                        primaryText = effectiveBeanState.beanName,
                        tailText = warnTail,
                        showCaret = canOpenBeanPrep,
                        clickable = canOpenBeanPrep,
                        description = "${effectiveBeanState.beanName} · $warnTail",
                    )
                    beanPillView.setOnClickListener {
                        if (canOpenBeanPrep) showDefaultFallbackDialog(app, effectiveBeanState)
                    }
                    return
                }
                is DefaultBeanResolver.EffectiveBeanState.DefaultMissing -> {
                    val name = effectiveBeanState.beanName ?: effectiveBeanState.beanId
                    val warnTail = activity.getString(R.string.extraction_bean_warn_disabled_short)
                    beanPillView.render(
                        kind = ExtractionHeaderBeanPillView.Kind.WARNING,
                        primaryText = name,
                        tailText = warnTail,
                        showCaret = canOpenBeanPrep,
                        clickable = canOpenBeanPrep,
                        description = "$name · $warnTail",
                    )
                    beanPillView.setOnClickListener {
                        if (canOpenBeanPrep) showDefaultFallbackDialog(app, effectiveBeanState)
                    }
                    return
                }
                else -> Unit
            }
        }

        // 2. Idle default ready or explicit prepared override or active/observed cup bean.
        val defaultReady = if (!active) effectiveBeanState as? DefaultBeanResolver.EffectiveBeanState.DefaultReady else null
        val explicitOverride = if (!active) effectiveBeanState as? DefaultBeanResolver.EffectiveBeanState.ExplicitOverride else null
        val showPrepared = !active && (nextPreparedDose != null || defaultReady != null)
        val preparedName = when {
            nextPreparedDose != null -> app.beanDisplayNameFor(nextPreparedDose.beanId, nextPreparedDose.beanName)
            defaultReady != null -> defaultReady.beanName
            else -> null
        }
        val preparedDoseMg = when {
            nextPreparedDose != null -> nextPreparedDose.amountMg
            defaultReady != null -> defaultReady.doseMg
            else -> null
        }
        val preparedConfirmed = when {
            nextPreparedDose != null -> nextPreparedDose.isReadyForBrew
            defaultReady != null -> true
            else -> false
        }
        val display = ExtractionHeaderBean.resolve(
            observedCup = !showPrepared && observedCup,
            cupBeanName = cupBeanName,
            cupDoseMg = cupDoseMg,
            preparedBeanName = if (showPrepared) preparedName else null,
            preparedDoseMg = if (showPrepared) preparedDoseMg else null,
            preparedConfirmed = preparedConfirmed,
        )
        if (display == null) {
            if (!active && canOpenBeanPrep) {
                beanPillView.render(
                    kind = ExtractionHeaderBeanPillView.Kind.EMPTY_SELECT,
                    primaryText = activity.getString(R.string.extraction_bean_pill_select),
                    clickable = true,
                    description = activity.getString(R.string.extraction_bean_pill_select_desc),
                )
                beanPillView.setOnClickListener { openBeanPrep(null) }
            } else {
                beanPillView.hide()
            }
            return
        }

        val activeBeanId = when {
            !active && nextPreparedDose != null -> nextPreparedDose.beanId
            defaultReady != null -> defaultReady.beanId
            else -> cupBeanId
        }
        val activeBeanName = (if (showPrepared) preparedName else cupBeanName)?.trim().orEmpty()
        val activeDoseMg = (if (showPrepared) preparedDoseMg else cupDoseMg)?.takeIf { it > 0L }
        val activeBatchId = when {
            !active && nextPreparedDose != null -> nextPreparedDose.batchId
            defaultReady != null -> defaultReady.batchId
            else -> preferredBatchId
        }

        val isDefaultMatched = !active && (
            defaultReady != null ||
                (explicitOverride != null && !explicitOverride.defaultBeanId.isNullOrBlank() &&
                    explicitOverride.defaultBeanId == explicitOverride.dose.beanId)
            )
        val isTempOverride = !active && explicitOverride != null && explicitOverride.overridesDifferentDefault
        val compactDose = activeDoseMg?.let { "${BeanQuantity.formatGrams(it)}g" }
        val tail = when {
            isTempOverride && compactDose != null ->
                "$compactDose · ${activity.getString(R.string.extraction_bean_pill_this_cup_only)}"
            isTempOverride -> activity.getString(R.string.extraction_bean_pill_this_cup_only)
            else -> compactDose
        }
        val pillKind = when {
            display.unconfirmed -> ExtractionHeaderBeanPillView.Kind.WARNING
            isDefaultMatched -> ExtractionHeaderBeanPillView.Kind.DEFAULT_READY
            else -> ExtractionHeaderBeanPillView.Kind.OVERRIDE_OR_PLAIN
        }
        val desc = if (canOpenBeanPrep) {
            "${activity.getString(R.string.journal_bean)} ${display.summary} · ${activity.getString(R.string.dose_title)}"
        } else {
            "${activity.getString(R.string.journal_bean)} ${display.summary}"
        }
        beanPillView.render(
            kind = pillKind,
            primaryText = activeBeanName,
            tailText = tail,
            showDefaultBadge = isDefaultMatched && !display.unconfirmed,
            showCaret = canOpenBeanPrep,
            clickable = true,
            description = desc,
        )
        beanPillView.setOnClickListener {
            when {
                !active && canOpenBeanPrep && defaultReady != null -> showDefaultBeanInfoDialog(
                    app = app,
                    beanId = defaultReady.beanId,
                    beanName = defaultReady.beanName,
                    doseMg = defaultReady.doseMg,
                    batchId = defaultReady.batchId,
                )
                !active && canOpenBeanPrep && isTempOverride && explicitOverride != null -> showOverrideBeanInfoDialog(
                    app = app,
                    override = explicitOverride,
                )
                !active && canOpenBeanPrep && explicitOverride != null &&
                    !explicitOverride.defaultBeanId.isNullOrBlank() &&
                    explicitOverride.defaultBeanId == explicitOverride.dose.beanId -> showDefaultBeanInfoDialog(
                    app = app,
                    beanId = explicitOverride.dose.beanId,
                    beanName = app.beanDisplayNameFor(explicitOverride.dose.beanId, explicitOverride.dose.beanName),
                    doseMg = explicitOverride.dose.amountMg,
                    batchId = explicitOverride.dose.batchId,
                )
                else -> showBeanInfoDialog(
                    app = app,
                    beanId = activeBeanId,
                    beanName = activeBeanName,
                    doseMg = activeDoseMg,
                    batchId = activeBatchId,
                    canChangeBean = canOpenBeanPrep,
                )
            }
        }
    }

    private fun resolveBatchBadgeNumber(app: MobileApplication, batchId: String?): String {
        val inventory = app.beanInventoryResult.getOrNull() ?: return "1"
        if (batchId.isNullOrBlank()) return "1"
        return activity.beanBatchNumber(inventory, batchId)
    }

    private enum class HeaderBadgeKind { NONE, DEFAULT, THIS_CUP, WARNING }

    private fun buildStudioInfoBody(
        doseMg: Long?,
        lastGrind: String?,
        flavorNotes: String?,
        nextAdjustment: String?,
        labels: ExtractionHeaderBean.InfoDialogLabels,
        captionNotice: String? = null,
    ): LinearLayout {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/extraction/bean-info-dialog"
            setPadding(0, dp(2), 0, dp(4))
        }
        val metricRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        fun metricCell(label: String, value: String): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DefaultBeanUi.warmSlotDrawable(activity, style, radiusDp = 12)
            keepOwnBackdropTreatment()
            addView(style.text(label, TaskProductVisualStyle.Type(11, 400, 15), secondary = true))
            addView(
                style.text(value, TaskProductVisualStyle.Type(17, 700, 22)).apply {
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) },
            )
        }
        val doseText = doseMg?.takeIf { it > 0L }?.let { "${BeanQuantity.formatGrams(it)} g" } ?: "—"
        val grindText = lastGrind?.trim()?.takeIf { it.isNotEmpty() } ?: "—"
        metricRow.addView(metricCell(labels.doseLabel, doseText), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        metricRow.addView(metricCell(labels.lastGrindLabel, grindText), LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(metricRow, LinearLayout.LayoutParams(-1, -2))

        val cleanFlavor = flavorNotes?.trim()?.takeIf { it.isNotEmpty() }
        val cleanNext = nextAdjustment?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanFlavor != null || cleanNext != null) {
            val notesCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = DefaultBeanUi.warmSlotDrawable(activity, style, radiusDp = 12)
                keepOwnBackdropTreatment()
            }
            if (cleanFlavor != null) {
                notesCard.addView(style.text(labels.flavorLabel, TaskProductVisualStyle.Type(11, 400, 15), secondary = true))
                notesCard.addView(
                    style.text(cleanFlavor, TaskProductVisualStyle.Type(13, 500, 19)).apply {
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) },
                )
            }
            if (cleanNext != null) {
                if (cleanFlavor != null) {
                    notesCard.addView(
                        View(activity).apply { setBackgroundColor(style.border) },
                        LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply {
                            topMargin = dp(8); bottomMargin = dp(8)
                        },
                    )
                }
                notesCard.addView(style.text(labels.nextAdjustmentLabel, TaskProductVisualStyle.Type(11, 400, 15), secondary = true))
                notesCard.addView(
                    style.text(cleanNext, TaskProductVisualStyle.Type(13, 400, 19)).apply {
                        maxLines = 3
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) },
                )
            }
            body.addView(notesCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        if (!captionNotice.isNullOrBlank()) {
            body.addView(
                style.text(captionNotice, TaskProductVisualStyle.Type(12, 400, 17), "product/extraction/bean-info-notice", secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) },
            )
        }
        return body
    }

    private fun buildInsufficientStockBody(
        remainingMg: Long,
        requestedDoseMg: Long,
        conciseBody: String,
    ): LinearLayout {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/extraction/fallback-message"
            setPadding(0, dp(2), 0, dp(4))
        }
        val barBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1).coerceAtLeast(1), visual.warningBorder)
                cornerRadius = dp(12).toFloat()
            }
            keepOwnBackdropTreatment()
        }
        val labelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val leftText = activity.getString(R.string.extraction_bean_fallback_stock_left, BeanQuantity.formatGrams(remainingMg))
        val rightText = activity.getString(R.string.extraction_bean_fallback_stock_needed, BeanQuantity.formatGrams(requestedDoseMg))
        labelRow.addView(
            style.text(leftText, TaskProductVisualStyle.Type(13, 700, 18)).apply {
                setTextColor(visual.warningInk)
                fontFeatureSettings = "tnum"
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        labelRow.addView(
            style.text(rightText, TaskProductVisualStyle.Type(12, 500, 18), secondary = true).apply {
                fontFeatureSettings = "tnum"
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        barBox.addView(labelRow, LinearLayout.LayoutParams(-1, -2))

        val fraction = if (requestedDoseMg > 0L) {
            (remainingMg.toFloat() / requestedDoseMg.toFloat()).coerceIn(0.06f, 1f)
        } else 0f
        val barTrack = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(ColorUtils.setAlphaComponent(visual.warningBorder, 120))
            }
        }
        val barFill = View(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(visual.warningInk)
            }
        }
        barTrack.addView(barFill, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))
        barTrack.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val targetW = (v.width * fraction).toInt().coerceAtLeast(dp(6))
            if (barFill.layoutParams.width != targetW) {
                barFill.layoutParams.width = targetW
                barFill.requestLayout()
            }
        }
        barBox.addView(barTrack, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })
        body.addView(barBox, LinearLayout.LayoutParams(-1, -2))

        body.addView(
            style.text(conciseBody, TaskProductVisualStyle.Type(13, 400, 19), secondary = true).apply {
                setSingleLine(false)
                maxLines = Int.MAX_VALUE
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) },
        )
        return body
    }

    private fun showStyledBeanDialog(
        app: MobileApplication,
        title: String,
        seedId: String,
        batchId: String?,
        badgeKind: HeaderBadgeKind,
        badgeWarningLabel: String? = null,
        body: View,
        horizontalActions: Pair<AppDialog.Action, AppDialog.Action>? = null,
        verticalActions: List<Pair<AppDialog.Action, Boolean>> = emptyList(),
        leftFooterLink: Pair<String, () -> Unit>? = null,
        showRightCloseLink: Boolean = true,
        dialogTag: String = "product/extraction/default-bean-dialog",
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        beanInfoDialog?.dismiss()
        val dark = DefaultBeanUi.isDarkTheme(activity)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = dialogTag
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(dp(1).coerceAtLeast(1), style.border)
            }
        }

        // Studio v2.1 archive header: Morandi bean cover + Bean name + status badge
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        val cover = MorandiCoverBadgeView(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            bindTextAdaptive(
                tag = "BEAN",
                count = resolveBatchBadgeNumber(app, batchId),
                seed = batchId ?: seedId,
                dark = dark,
                cornerRadiusDp = 10f,
            )
        }
        header.addView(cover, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })

        val titleView = style.text(title, TaskProductVisualStyle.Type(17, 550, 23), "app-dialog-title").apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val headerCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusBadge: View? = when (badgeKind) {
            HeaderBadgeKind.DEFAULT -> DefaultBeanUi.createDefaultBadge(
                activity,
                style,
                "product/extraction/bean-info/default-badge",
            )
            HeaderBadgeKind.THIS_CUP -> TextView(activity).apply {
                text = activity.getString(R.string.extraction_bean_dialog_this_cup_badge)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = TaskTypography.face(activity, 500)
                includeFontPadding = false
                maxLines = 1
                gravity = Gravity.CENTER
                minHeight = dp(18)
                setPadding(dp(6), dp(1), dp(6), dp(1))
                setTextColor(style.ink)
                background = style.shape(style.surface, outline = true, radius = 999)
            }
            HeaderBadgeKind.WARNING -> badgeWarningLabel?.let { warnText ->
                TextView(activity).apply {
                    text = warnText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = TaskTypography.face(activity, 500)
                    includeFontPadding = false
                    maxLines = 1
                    gravity = Gravity.CENTER
                    minHeight = dp(18)
                    setPadding(dp(7), dp(1), dp(7), dp(1))
                    setTextColor(visual.warningInk)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(999).toFloat()
                        setColor(visual.warningSurface)
                        setStroke(dp(1).coerceAtLeast(1), visual.warningBorder)
                    }
                }
            }
            HeaderBadgeKind.NONE -> null
        }
        if (statusBadge != null) {
            val titleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            titleRow.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            titleRow.addView(statusBadge, LinearLayout.LayoutParams(-2, -2))
            headerCol.addView(titleRow, LinearLayout.LayoutParams(-1, -2))
        } else {
            headerCol.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        }
        header.addView(headerCol, LinearLayout.LayoutParams(0, -2, 1f))
        shell.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroller = android.widget.ScrollView(activity).apply {
            tag = "app-dialog-body"
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(
            scroller,
            LinearLayout.LayoutParams(-1, 0, 1f).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
            },
        )

        val dialog = android.app.AlertDialog.Builder(activity).setView(shell).create()
        val hasFooterRow = leftFooterLink != null || showRightCloseLink
        val actionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(if (hasFooterRow) 6 else 16))
        }
        if (horizontalActions != null) {
            val (leftAction, rightAction) = horizontalActions
            val equalMinHeight = dp(52)
            val buttonGap = dp(8)
            val leftBtn = Button(activity).apply {
                text = leftAction.label
                tag = "app-dialog-negative"
                style.button(this, primary = false, outline = true)
                minHeight = equalMinHeight
                minimumHeight = equalMinHeight
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                setOnClickListener { dialog.dismiss(); leftAction.onClick() }
            }
            val rightBtn = Button(activity).apply {
                text = rightAction.label
                tag = "app-dialog-positive"
                style.button(this, primary = true, outline = false)
                minHeight = equalMinHeight
                minimumHeight = equalMinHeight
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                setOnClickListener { dialog.dismiss(); rightAction.onClick() }
            }
            val row = object : LinearLayout(activity) {
                init {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                    tag = "app-dialog-actions"
                    addView(leftBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = buttonGap })
                    addView(rightBtn, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                }

                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val widthMode = MeasureSpec.getMode(widthMeasureSpec)
                    if (widthMode == MeasureSpec.UNSPECIFIED) {
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                        return
                    }
                    val totalWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                    val eachWidth = ((totalWidth - buttonGap) / 2).coerceAtLeast(0)
                    val wSpec = MeasureSpec.makeMeasureSpec(eachWidth, MeasureSpec.EXACTLY)
                    val freeH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    leftBtn.measure(wSpec, freeH)
                    rightBtn.measure(wSpec, freeH)
                    val matchedHeight = maxOf(equalMinHeight, leftBtn.measuredHeight, rightBtn.measuredHeight)
                    val exactH = MeasureSpec.makeMeasureSpec(matchedHeight, MeasureSpec.EXACTLY)
                    leftBtn.measure(wSpec, exactH)
                    rightBtn.measure(wSpec, exactH)
                    setMeasuredDimension(
                        MeasureSpec.getSize(widthMeasureSpec),
                        matchedHeight + paddingTop + paddingBottom,
                    )
                }
            }
            actionsBox.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        verticalActions.forEachIndexed { idx, (act, isPrimary) ->
            val btn = Button(activity).apply {
                text = act.label
                tag = if (isPrimary) "app-dialog-positive" else "app-dialog-secondary-$idx"
                style.button(this, primary = isPrimary, outline = !isPrimary)
                minHeight = dp(52)
                minimumHeight = dp(52)
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                setOnClickListener { dialog.dismiss(); act.onClick() }
            }
            actionsBox.addView(
                btn,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx > 0 || horizontalActions != null) topMargin = dp(8)
                },
            )
        }
        if (hasFooterRow) {
            val footerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            fun lowWeightLink(text: String, tag: String, onClick: () -> Unit): TextView =
                style.text(text, TaskProductVisualStyle.Type(13, 500, 18), tag, secondary = true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    minimumHeight = dp(48)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    isClickable = true
                    isFocusable = true
                    background = RippleDrawable(
                        ColorStateList.valueOf(style.selected),
                        null,
                        style.shape(Color.WHITE, radius = 10),
                    )
                    setOnClickListener { dialog.dismiss(); onClick() }
                }
            if (leftFooterLink != null) {
                footerRow.addView(
                    lowWeightLink(leftFooterLink.first, "product/extraction/bean-dialog-footer-link", leftFooterLink.second),
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            footerRow.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))
            if (showRightCloseLink) {
                footerRow.addView(
                    lowWeightLink(activity.getString(R.string.extraction_bean_dialog_close), "product/extraction/bean-dialog-close") {},
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            actionsBox.addView(footerRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }
        shell.addView(actionsBox, LinearLayout.LayoutParams(-1, -2))

        dialog.setOnShowListener { AppDialog.size(dialog, activity, style, maxWidthDp = 440) }
        dialog.setOnDismissListener {
            if (beanInfoDialog === dialog) beanInfoDialog = null
        }
        beanInfoDialog = dialog
        dialog.show()
    }

    private fun showDefaultBeanInfoDialog(
        app: MobileApplication,
        beanId: String,
        beanName: String,
        doseMg: Long,
        batchId: String?,
    ) {
        if (isLocked()) return
        val dialIn = app.latestDialInNoteForBean(beanId)
        val lastGrind = dialIn?.grind ?: app.lastGrindForBean(beanId)
        val flavorNotes = app.beanFlavorFor(beanId)
        val labels = ExtractionHeaderBean.InfoDialogLabels.from(activity)
        val body = buildStudioInfoBody(
            doseMg = doseMg,
            lastGrind = lastGrind,
            flavorNotes = flavorNotes,
            nextAdjustment = dialIn?.nextAdjustment,
            labels = labels,
        )
        showStyledBeanDialog(
            app = app,
            title = beanName,
            seedId = beanId,
            batchId = batchId,
            badgeKind = HeaderBadgeKind.DEFAULT,
            body = body,
            horizontalActions = AppDialog.Action(activity.getString(R.string.extraction_bean_skip_action)) {
                if (isLocked()) return@Action
                app.skipNextShotDefaultBean()
                onRefresh()
            } to AppDialog.Action(activity.getString(R.string.extraction_bean_info_change)) {
                if (isLocked()) return@Action
                openBeanPrep(batchId)
            },
            leftFooterLink = activity.getString(R.string.extraction_bean_clear_default) to {
                if (isLocked()) return@to
                app.clearDefaultExtractionBean()
                onRefresh()
            },
        )
    }

    private fun showOverrideBeanInfoDialog(
        app: MobileApplication,
        override: DefaultBeanResolver.EffectiveBeanState.ExplicitOverride,
    ) {
        if (isLocked()) return
        val dose = override.dose
        val beanName = app.beanDisplayNameFor(dose.beanId, dose.beanName)
        val dialIn = app.latestDialInNoteForBean(dose.beanId)
        val lastGrind = dialIn?.grind ?: app.lastGrindForBean(dose.beanId)
        val flavorNotes = app.beanFlavorFor(dose.beanId)
        val labels = ExtractionHeaderBean.InfoDialogLabels.from(activity)
        val notice = override.defaultBeanName?.takeIf { it.isNotBlank() }?.let {
            activity.getString(R.string.extraction_bean_override_notice, it)
        }
        val footerLink: Pair<String, () -> Unit>? = if (dose.deductOnBrew) {
            activity.getString(R.string.extraction_bean_cancel_override) to {
                if (isLocked()) return@to
                app.cancelDeferredPreparation()
                onRefresh()
            }
        } else {
            null
        }
        showStyledBeanDialog(
            app = app,
            title = beanName,
            seedId = dose.beanId,
            batchId = dose.batchId,
            badgeKind = HeaderBadgeKind.THIS_CUP,
            body = buildStudioInfoBody(
                doseMg = dose.amountMg,
                lastGrind = lastGrind,
                flavorNotes = flavorNotes,
                nextAdjustment = dialIn?.nextAdjustment,
                labels = labels,
                captionNotice = notice,
            ),
            horizontalActions = AppDialog.Action(activity.getString(R.string.extraction_bean_set_as_default)) {
                if (isLocked()) return@Action
                app.setDefaultExtractionBean(
                    beanId = dose.beanId,
                    preferredBatchId = dose.batchId,
                    explicitDoseMg = dose.amountMg,
                    clearDeferredPreparation = true,
                )
                onRefresh()
            } to AppDialog.Action(activity.getString(R.string.extraction_bean_info_change)) {
                if (isLocked()) return@Action
                openBeanPrep(dose.batchId)
            },
            leftFooterLink = footerLink,
        )
    }

    private fun showDefaultFallbackDialog(
        app: MobileApplication,
        state: DefaultBeanResolver.EffectiveBeanState,
    ) {
        if (isLocked()) return
        when (state) {
            is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient -> {
                val remText = BeanQuantity.formatGrams(state.remainingMg)
                val body = buildInsufficientStockBody(
                    remainingMg = state.remainingMg,
                    requestedDoseMg = state.requestedDoseMg,
                    conciseBody = activity.getString(
                        R.string.extraction_bean_fallback_insufficient_body,
                        state.beanName,
                        remText,
                        BeanQuantity.formatGrams(state.requestedDoseMg),
                    ),
                )
                showStyledBeanDialog(
                    app = app,
                    title = state.beanName,
                    seedId = state.beanId,
                    batchId = state.batchId,
                    badgeKind = HeaderBadgeKind.WARNING,
                    badgeWarningLabel = activity.getString(R.string.extraction_bean_warn_insufficient_short, remText),
                    body = body,
                    horizontalActions = AppDialog.Action(
                        activity.getString(R.string.extraction_bean_fallback_change_default),
                    ) {
                        if (isLocked()) return@Action
                        openBeanPrep(null, precheckSetDefault = true)
                    } to AppDialog.Action(
                        activity.getString(R.string.extraction_bean_fallback_use_remaining, remText),
                    ) {
                        if (isLocked()) return@Action
                        performQuickRefill(
                            app,
                            ExtractionHeaderBean.RefillOutcome.Ready(
                                batchId = state.batchId,
                                beanId = state.beanId,
                                beanName = state.beanName,
                                doseMg = state.remainingMg,
                            ),
                            updateDefaultDose = false,
                        )
                    },
                    leftFooterLink = activity.getString(R.string.extraction_bean_clear_default) to {
                        if (isLocked()) return@to
                        app.clearDefaultExtractionBean()
                        onRefresh()
                    },
                    dialogTag = "product/extraction/default-bean-fallback-dialog",
                )
            }
            is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted -> {
                val body = style.text(
                    activity.getString(R.string.extraction_bean_fallback_depleted_body, state.beanName),
                    TaskProductVisualStyle.Type(13, 400, 19),
                    "product/extraction/fallback-message",
                    secondary = true,
                ).apply { setPadding(0, dp(2), 0, dp(4)) }
                showStyledBeanDialog(
                    app = app,
                    title = state.beanName,
                    seedId = state.beanId,
                    batchId = null,
                    badgeKind = HeaderBadgeKind.WARNING,
                    badgeWarningLabel = activity.getString(R.string.extraction_bean_warn_depleted_short),
                    body = body,
                    verticalActions = listOf(
                        AppDialog.Action(activity.getString(R.string.extraction_bean_fallback_change_default)) {
                            if (isLocked()) return@Action
                            openBeanPrep(null, precheckSetDefault = true)
                        } to true,
                    ),
                    leftFooterLink = activity.getString(R.string.extraction_bean_clear_default) to {
                        if (isLocked()) return@to
                        app.clearDefaultExtractionBean()
                        onRefresh()
                    },
                    dialogTag = "product/extraction/default-bean-fallback-dialog",
                )
            }
            is DefaultBeanResolver.EffectiveBeanState.DefaultArchived,
            is DefaultBeanResolver.EffectiveBeanState.DefaultMissing,
            -> {
                val beanId = when (state) {
                    is DefaultBeanResolver.EffectiveBeanState.DefaultArchived -> state.beanId
                    is DefaultBeanResolver.EffectiveBeanState.DefaultMissing -> state.beanId
                    else -> ""
                }
                val beanName = when (state) {
                    is DefaultBeanResolver.EffectiveBeanState.DefaultArchived -> state.beanName
                    is DefaultBeanResolver.EffectiveBeanState.DefaultMissing -> state.beanName ?: state.beanId
                    else -> ""
                }
                val body = style.text(
                    activity.getString(R.string.extraction_bean_fallback_disabled_body, beanName),
                    TaskProductVisualStyle.Type(13, 400, 19),
                    "product/extraction/fallback-message",
                    secondary = true,
                ).apply { setPadding(0, dp(2), 0, dp(4)) }
                showStyledBeanDialog(
                    app = app,
                    title = beanName,
                    seedId = beanId,
                    batchId = null,
                    badgeKind = HeaderBadgeKind.WARNING,
                    badgeWarningLabel = activity.getString(R.string.extraction_bean_warn_disabled_short),
                    body = body,
                    verticalActions = listOf(
                        AppDialog.Action(activity.getString(R.string.extraction_bean_fallback_change_default)) {
                            if (isLocked()) return@Action
                            openBeanPrep(null, precheckSetDefault = true)
                        } to true,
                    ),
                    leftFooterLink = activity.getString(R.string.extraction_bean_clear_default) to {
                        if (isLocked()) return@to
                        app.clearDefaultExtractionBean()
                        onRefresh()
                    },
                    dialogTag = "product/extraction/default-bean-fallback-dialog",
                )
            }
            else -> Unit
        }
    }

    private fun showBeanInfoDialog(
        app: MobileApplication,
        beanId: String?,
        beanName: String?,
        doseMg: Long?,
        batchId: String?,
        canChangeBean: Boolean,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val cleanName = beanName?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val dialIn = app.latestDialInNoteForBean(beanId)
        val lastGrind = dialIn?.grind ?: beanId?.let { app.lastGrindForBean(it) }
        val flavorNotes = beanId?.let { app.beanFlavorFor(it) }
        val labels = ExtractionHeaderBean.InfoDialogLabels.from(activity)
        val body = buildStudioInfoBody(
            doseMg = doseMg,
            lastGrind = lastGrind,
            flavorNotes = flavorNotes,
            nextAdjustment = dialIn?.nextAdjustment,
            labels = labels,
        )
        val actions = if (canChangeBean && !isLocked()) {
            listOf(
                AppDialog.Action(activity.getString(R.string.extraction_bean_info_change)) {
                    openBeanPrep(batchId)
                } to true,
            )
        } else {
            emptyList()
        }
        showStyledBeanDialog(
            app = app,
            title = cleanName,
            seedId = beanId ?: cleanName,
            batchId = batchId,
            badgeKind = HeaderBadgeKind.NONE,
            body = body,
            verticalActions = actions,
            showRightCloseLink = true,
            dialogTag = "product/extraction/bean-info-dialog-shell",
        )
    }

    private fun bindQuickAction(
        app: MobileApplication,
        active: Boolean,
        observedCup: Boolean,
        canOpenBeanPrep: Boolean,
        nextPreparedDose: BeanPreparation.Dose?,
        cupBeanId: String?,
        cupBeanName: String?,
        cupDoseMg: Long?,
        preferredBatchId: String?,
        effectiveBeanState: DefaultBeanResolver.EffectiveBeanState,
    ) {
        if (active || !canOpenBeanPrep) {
            quickActionView.hide()
            return
        }

        // 1. Explicit next-cup dose prepared (highest priority):
        if (nextPreparedDose != null) {
            val grams = BeanQuantity.formatGrams(nextPreparedDose.amountMg)
            val resolvedName = app.beanDisplayNameFor(nextPreparedDose.beanId, nextPreparedDose.beanName)
            if (!nextPreparedDose.isReadyForBrew) {
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = activity.getString(R.string.island_dose_quick_action, grams),
                    description = activity.getString(R.string.island_dose_quick_action_desc, resolvedName, grams),
                )
                quickActionView.setOnClickListener {
                    onConfirmUnconfirmedDose?.invoke() ?: openBeanPrep(null)
                }
                quickActionView.setOnLongClickListener { openBeanPrep(null); true }
                return
            }
            quickActionView.render(
                tone = ExtractionBeanQuickActionView.Tone.READY,
                text = activity.getString(R.string.extraction_bean_quick_ready, grams),
                description = activity.getString(R.string.extraction_bean_quick_ready_desc, resolvedName, grams),
            )
            val explicitOverride = effectiveBeanState as? DefaultBeanResolver.EffectiveBeanState.ExplicitOverride
            when {
                explicitOverride != null && explicitOverride.overridesDifferentDefault -> {
                    quickActionView.setOnClickListener { showOverrideBeanInfoDialog(app, explicitOverride) }
                    quickActionView.setOnLongClickListener { openBeanPrep(nextPreparedDose.batchId); true }
                }
                explicitOverride != null && !explicitOverride.defaultBeanId.isNullOrBlank() &&
                    explicitOverride.defaultBeanId == nextPreparedDose.beanId -> {
                    quickActionView.setOnClickListener {
                        showDefaultBeanInfoDialog(app, nextPreparedDose.beanId, resolvedName, nextPreparedDose.amountMg, nextPreparedDose.batchId)
                    }
                    quickActionView.setOnLongClickListener { openBeanPrep(nextPreparedDose.batchId); true }
                }
                else -> {
                    quickActionView.setOnClickListener { openBeanPrep(null) }
                    quickActionView.setOnLongClickListener(null)
                    quickActionView.isLongClickable = false
                }
            }
            return
        }

        // 2. Persistent default bean states (single-shot skip, ready, or stock/disabled fallback).
        when (effectiveBeanState) {
            is DefaultBeanResolver.EffectiveBeanState.DefaultReady -> {
                val grams = BeanQuantity.formatGrams(effectiveBeanState.doseMg)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.READY,
                    text = activity.getString(R.string.extraction_bean_quick_ready, grams),
                    description = activity.getString(R.string.extraction_bean_default_ready_desc, effectiveBeanState.beanName, grams),
                )
                quickActionView.setOnClickListener {
                    showDefaultBeanInfoDialog(
                        app = app,
                        beanId = effectiveBeanState.beanId,
                        beanName = effectiveBeanState.beanName,
                        doseMg = effectiveBeanState.doseMg,
                        batchId = effectiveBeanState.batchId,
                    )
                }
                quickActionView.setOnLongClickListener { openBeanPrep(effectiveBeanState.batchId); true }
                return
            }
            is DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot -> {
                val grams = BeanQuantity.formatGrams(effectiveBeanState.defaultDoseMg)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.REFILL,
                    text = activity.getString(R.string.extraction_bean_restore_short, grams),
                    description = activity.getString(
                        R.string.extraction_bean_restore_desc,
                        effectiveBeanState.defaultBeanName,
                        grams,
                    ),
                    showLeadingIcon = false,
                )
                quickActionView.setOnClickListener {
                    if (isLocked()) return@setOnClickListener
                    app.defaultBeanPreferences.restoreAfterSkip()
                    onRefresh()
                }
                quickActionView.setOnLongClickListener { openBeanPrep(effectiveBeanState.readyBatchId); true }
                return
            }
            is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient -> {
                val rem = BeanQuantity.formatGrams(effectiveBeanState.remainingMg)
                val label = activity.getString(R.string.extraction_bean_warn_insufficient_short, rem)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${effectiveBeanState.beanName} · $label",
                )
                quickActionView.setOnClickListener { showDefaultFallbackDialog(app, effectiveBeanState) }
                quickActionView.setOnLongClickListener { openBeanPrep(effectiveBeanState.batchId, precheckSetDefault = true); true }
                return
            }
            is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted -> {
                val label = activity.getString(R.string.extraction_bean_warn_depleted_short)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${effectiveBeanState.beanName} · $label",
                )
                quickActionView.setOnClickListener { showDefaultFallbackDialog(app, effectiveBeanState) }
                quickActionView.setOnLongClickListener { openBeanPrep(null, precheckSetDefault = true); true }
                return
            }
            is DefaultBeanResolver.EffectiveBeanState.DefaultArchived -> {
                val label = activity.getString(R.string.extraction_bean_warn_disabled_short)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${effectiveBeanState.beanName} · $label",
                )
                quickActionView.setOnClickListener { showDefaultFallbackDialog(app, effectiveBeanState) }
                quickActionView.setOnLongClickListener { openBeanPrep(null, precheckSetDefault = true); true }
                return
            }
            is DefaultBeanResolver.EffectiveBeanState.DefaultMissing -> {
                val label = activity.getString(R.string.extraction_bean_warn_disabled_short)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${effectiveBeanState.beanName ?: effectiveBeanState.beanId} · $label",
                )
                quickActionView.setOnClickListener { showDefaultFallbackDialog(app, effectiveBeanState) }
                quickActionView.setOnLongClickListener { openBeanPrep(null, precheckSetDefault = true); true }
                return
            }
            is DefaultBeanResolver.EffectiveBeanState.ExplicitOverride,
            DefaultBeanResolver.EffectiveBeanState.None,
            -> Unit
        }

        // 3. No default bean configured: preserve original completed-cup one-tap refill or shortage cue.
        if (!observedCup) {
            quickActionView.hide()
            return
        }
        val inv = app.beanInventoryResult.getOrNull() ?: run {
            quickActionView.hide()
            return
        }
        val batches = inv.batches()
            .filterNot { app.isBatchDeleted(it.batch.id) }
            .map { b ->
            ExtractionHeaderBean.BatchStock(
                batchId = b.batch.id,
                beanId = b.batch.bean.id,
                balanceMg = b.balanceMg,
                archived = app.isBatchArchived(b.batch.id),
            )
        }
        val refill = ExtractionHeaderBean.evaluateRefill(
            cupBeanId = cupBeanId,
            cupBeanName = cupBeanName,
            cupDoseMg = cupDoseMg,
            preferredBatchId = preferredBatchId,
            batches = batches,
        )
        when (refill) {
            is ExtractionHeaderBean.RefillOutcome.Ready -> {
                val grams = BeanQuantity.formatGrams(refill.doseMg)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.REFILL,
                    text = activity.getString(R.string.extraction_bean_quick_refill, grams),
                    description = activity.getString(R.string.extraction_bean_quick_refill_desc, refill.beanName, grams),
                )
                quickActionView.setOnClickListener { performQuickRefill(app, refill) }
                quickActionView.setOnLongClickListener { openBeanPrep(refill.batchId); true }
            }
            is ExtractionHeaderBean.RefillOutcome.Insufficient -> {
                val rem = BeanQuantity.formatGrams(refill.remainingMg)
                val label = activity.getString(R.string.extraction_bean_quick_insufficient, rem)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${refill.beanName} · $label",
                )
                quickActionView.setOnClickListener { openBeanPrep(refill.batchId) }
                quickActionView.setOnLongClickListener(null)
                quickActionView.isLongClickable = false
            }
            is ExtractionHeaderBean.RefillOutcome.Depleted -> {
                val label = activity.getString(R.string.extraction_bean_quick_depleted)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${refill.beanName} · $label",
                )
                quickActionView.setOnClickListener { openBeanPrep(null) }
                quickActionView.setOnLongClickListener(null)
                quickActionView.isLongClickable = false
            }
            is ExtractionHeaderBean.RefillOutcome.Missing -> {
                val label = activity.getString(R.string.extraction_bean_quick_missing)
                quickActionView.render(
                    tone = ExtractionBeanQuickActionView.Tone.WARNING,
                    text = label,
                    description = "${refill.beanName} · $label",
                )
                quickActionView.setOnClickListener { openBeanPrep(null) }
                quickActionView.setOnLongClickListener(null)
                quickActionView.isLongClickable = false
            }
            null -> quickActionView.hide()
        }
    }

    private fun performQuickRefill(
        app: MobileApplication,
        target: ExtractionHeaderBean.RefillOutcome.Ready,
        updateDefaultDose: Boolean = true,
    ) {
        if (isLocked()) return
        quickActionView.isEnabled = false
        val eventId = UUID.randomUUID().toString()
        val confirmed = runCatching {
            val preparation = app.beanPreparationResult.getOrThrow()
            val inventory = app.beanInventoryResult.getOrThrow()
            synchronized(preparation) {
                val activeDose = preparation.current()
                check(activeDose == null || activeDose.shotId != null || activeDose.deductOnBrew)
                preparation.prepare(
                    eventId = eventId,
                    batchId = target.batchId,
                    beanId = target.beanId,
                    beanName = target.beanName,
                    amountMg = target.doseMg,
                    inventory = inventory,
                )
            }
        }
        quickActionView.isEnabled = true
        if (confirmed.isSuccess) {
            app.analytics.trackBeanAction(action = "quick_prep", source = "manual")
            if (updateDefaultDose) {
                runCatching {
                    app.beanMetadataResult.getOrThrow().setDefaultDoseMg(target.beanId, target.doseMg, updatedAtMs = System.currentTimeMillis())
                }
            }
            onRefresh()
        } else {
            openBeanPrep(target.batchId)
        }
    }

    private fun openBeanPrep(batchId: String?, precheckSetDefault: Boolean = false) {
        if (isLocked()) return
        val intent = Intent(activity, BeanPreparationActivity::class.java)
        if (!batchId.isNullOrBlank()) {
            intent.putExtra(BeanPreparationActivity.EXTRA_BATCH_ID, batchId)
        }
        if (precheckSetDefault) {
            intent.putExtra(BeanPreparationActivity.EXTRA_PRECHECK_SET_DEFAULT, true)
        }
        activity.startActivity(intent)
    }
}

/** Keeps the curve title and optional compact bean pill on one row with bounded truncation. */
internal class ExtractionIdentityRow(
    context: Context,
    private val identity: TextView,
    private val bean: View,
    private val gapPx: Int,
) : ViewGroup(context) {
    init {
        addView(identity)
        addView(bean)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val padH = paddingLeft + paddingRight
        val padV = paddingTop + paddingBottom
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val maxWidth = (MeasureSpec.getSize(widthMeasureSpec) - padH).coerceAtLeast(0)
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        if (bean.visibility == View.GONE) {
            val idSpec = if (widthMode == MeasureSpec.UNSPECIFIED) natural
            else MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
            identity.measure(idSpec, natural)
            setMeasuredDimension(
                resolveSize(identity.measuredWidth + padH, widthMeasureSpec),
                resolveSize(identity.measuredHeight + padV, heightMeasureSpec),
            )
            return
        }
        identity.measure(natural, natural)
        bean.measure(natural, natural)
        if (widthMode == MeasureSpec.UNSPECIFIED) {
            val w = identity.measuredWidth + gapPx + bean.measuredWidth + padH
            val h = maxOf(identity.measuredHeight, bean.measuredHeight) + padV
            setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
            return
        }
        val alloc = ExtractionHeaderBean.allocateWidths(
            availableWidth = maxWidth,
            gap = gapPx,
            identityWidth = identity.measuredWidth,
            beanWidth = bean.measuredWidth,
        )
        if (identity.measuredWidth != alloc.identityWidth) {
            identity.measure(MeasureSpec.makeMeasureSpec(alloc.identityWidth, MeasureSpec.EXACTLY), natural)
        }
        if (bean.measuredWidth != alloc.beanWidth) {
            bean.measure(MeasureSpec.makeMeasureSpec(alloc.beanWidth, MeasureSpec.EXACTLY), natural)
        }
        val usedWidth = identity.measuredWidth + (if (bean.measuredWidth > 0) gapPx + bean.measuredWidth else 0) + padH
        val usedHeight = maxOf(identity.measuredHeight, bean.measuredHeight) + padV
        setMeasuredDimension(resolveSize(usedWidth, widthMeasureSpec), resolveSize(usedHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val innerHeight = (b - t - paddingTop - paddingBottom).coerceAtLeast(0)
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val idTop = paddingTop + (innerHeight - identity.measuredHeight) / 2
        if (!rtl) {
            val idLeft = paddingLeft
            identity.layout(idLeft, idTop, idLeft + identity.measuredWidth, idTop + identity.measuredHeight)
            if (bean.visibility != View.GONE && bean.measuredWidth > 0) {
                val beanLeft = idLeft + identity.measuredWidth + gapPx
                val beanTop = paddingTop + (innerHeight - bean.measuredHeight) / 2
                bean.layout(beanLeft, beanTop, beanLeft + bean.measuredWidth, beanTop + bean.measuredHeight)
            }
        } else {
            val idRight = (r - l) - paddingRight
            identity.layout(idRight - identity.measuredWidth, idTop, idRight, idTop + identity.measuredHeight)
            if (bean.visibility != View.GONE && bean.measuredWidth > 0) {
                val beanRight = idRight - identity.measuredWidth - gapPx
                val beanTop = paddingTop + (innerHeight - bean.measuredHeight) / 2
                bean.layout(beanRight - bean.measuredWidth, beanTop, beanRight, beanTop + bean.measuredHeight)
            }
        }
    }
}
