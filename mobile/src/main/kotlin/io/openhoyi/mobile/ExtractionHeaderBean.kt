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
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
     * Builds the compact info rows shown when tapping the bean name in the extraction header.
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
     * Shares available horizontal title space between the curve name and inline bean label without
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
 * Single-line left segment fused onto the Start Extraction button (split primary button).
 * Surfaces one-tap same-bean refill, settled ready state, or explicit low-stock / missing cues.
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

    private val readyFill: Int
        get() = if (brightPrimarySurface) Color.parseColor("#1F6B46") else Color.parseColor("#1C2B22")
    private val readyInk: Int
        get() = if (brightPrimarySurface) Color.WHITE else Color.parseColor("#9CE0B8")

    private val warnFill: Int
        get() = if (brightPrimarySurface) Color.parseColor("#7D4E16") else Color.parseColor("#302518")
    private val warnInk: Int
        get() = if (brightPrimarySurface) Color.parseColor("#FFF3DA") else Color.parseColor("#F0CF86")

    private val refillBg: Drawable by lazy {
        segmentDrawable(refillFill, if (brightPrimarySurface) 0x1F000000 else 0x33FFFFFF)
    }
    private val readyBg: Drawable by lazy { segmentDrawable(readyFill, 0x33FFFFFF) }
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
                    seamDivider.setBackgroundColor(if (brightPrimarySurface) Color.TRANSPARENT else 0x24FFFFFF)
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

/** Shared extraction bean presentation (plain header text) + bottom-dock one-tap refill binder. */
internal class ExtractionHeaderBeanBinder(
    private val activity: ThemedActivity,
    private val beanView: TextView,
    private val plainRipple: Drawable,
    private val quickActionView: ExtractionBeanQuickActionView,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    private val isLocked: () -> Boolean,
    private val onRefresh: () -> Unit,
    private val onConfirmUnconfirmedDose: (() -> Unit)? = null,
) {
    private var headerClickable: Boolean? = null
    private var beanInfoDialog: android.app.AlertDialog? = null

    private fun dp(value: Int) = style.dp(value)

    private fun setTextIfChanged(value: String) {
        if (beanView.text.toString() != value) beanView.text = value
    }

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
        bindHeaderText(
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

    private fun bindHeaderText(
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
        // When idle and explicitly skipped or default bean has a stock/disabled fallback warning,
        // hide the header bean text so stale bean names never mislead before starting the next shot.
        if (!active && (
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot ||
                    effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient ||
                    effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted ||
                    effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultArchived ||
                    effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultMissing
                )
        ) {
            setTextIfChanged("")
            beanView.contentDescription = ""
            beanView.setOnClickListener(null)
            beanView.isClickable = false
            beanView.visibility = View.GONE
            return
        }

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
            setTextIfChanged("")
            beanView.contentDescription = ""
            beanView.setOnClickListener(null)
            beanView.isClickable = false
            beanView.visibility = View.GONE
            return
        }
        val activeBeanId = when {
            !active && nextPreparedDose != null -> nextPreparedDose.beanId
            defaultReady != null -> defaultReady.beanId
            else -> cupBeanId
        }
        val activeBeanName = when {
            showPrepared -> preparedName
            else -> cupBeanName
        }
        val activeDoseMg = when {
            showPrepared -> preparedDoseMg
            else -> cupDoseMg
        }
        val activeBatchId = when {
            !active && nextPreparedDose != null -> nextPreparedDose.batchId
            defaultReady != null -> defaultReady.batchId
            else -> preferredBatchId
        }

        setTextIfChanged(display.label)
        beanView.setTextColor(if (display.unconfirmed) visual.warningInk else style.muted)
        beanView.contentDescription = if (canOpenBeanPrep) {
            "${activity.getString(R.string.journal_bean)} ${display.summary} · ${activity.getString(R.string.dose_title)}"
        } else {
            "${activity.getString(R.string.journal_bean)} ${display.summary}"
        }
        if (headerClickable != true) {
            headerClickable = true
            beanView.minWidth = dp(48)
            beanView.minimumWidth = dp(48)
            beanView.minHeight = dp(48)
            beanView.minimumHeight = dp(48)
            beanView.background = plainRipple
            beanView.setPadding(dp(2), 0, dp(4), 0)
            beanView.isFocusable = true
        }
        beanView.setOnClickListener {
            when {
                !active && canOpenBeanPrep && defaultReady != null -> showDefaultBeanInfoDialog(
                    app = app,
                    beanId = defaultReady.beanId,
                    beanName = defaultReady.beanName,
                    doseMg = defaultReady.doseMg,
                    batchId = defaultReady.batchId,
                )
                !active && canOpenBeanPrep && explicitOverride != null && explicitOverride.overridesDifferentDefault -> showOverrideBeanInfoDialog(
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
        beanView.visibility = View.VISIBLE
    }

    private fun buildInfoRowsView(
        model: ExtractionHeaderBean.InfoDialogModel,
        topNotice: String? = null,
    ): LinearLayout {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/extraction/bean-info-dialog"
            setPadding(0, dp(4), 0, dp(4))
        }
        if (!topNotice.isNullOrBlank()) {
            val notice = style.text(topNotice, TaskProductVisualStyle.auxiliary, "product/extraction/bean-info-notice", secondary = true).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(style.page)
                    setStroke(dp(1).coerceAtLeast(1), style.border)
                    cornerRadius = dp(10).toFloat()
                }
            }
            body.addView(notice, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        model.rows.forEachIndexed { idx, rowData ->
            val tile = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(style.page)
                    setStroke(dp(1).coerceAtLeast(1), style.border)
                    cornerRadius = dp(10).toFloat()
                }
            }
            tile.addView(style.text(rowData.label, TaskProductVisualStyle.Type(11, 400, 15), secondary = true))
            tile.addView(
                style.text(rowData.value, TaskProductVisualStyle.Type(14, 500, 20)).apply {
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(2), 0, 0)
                },
            )
            body.addView(
                tile,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx > 0) topMargin = dp(8)
                },
            )
        }
        return body
    }

    private fun showStyledBeanDialog(
        title: String,
        showDefaultBadge: Boolean,
        body: View,
        horizontalActions: Pair<AppDialog.Action, AppDialog.Action>? = null,
        verticalActions: List<Pair<AppDialog.Action, Boolean>> = emptyList(),
        footerLink: Pair<String, () -> Unit>? = null,
        dialogTag: String = "product/extraction/default-bean-dialog",
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        beanInfoDialog?.dismiss()

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = dialogTag
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(dp(1).coerceAtLeast(1), style.border)
            }
        }
        val titleView = style.text(title, TaskProductVisualStyle.section, "app-dialog-title").apply {
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(dp(24), dp(20), dp(24), dp(12))
        }
        if (showDefaultBadge) {
            val row = DefaultBeanUi.createNameWithDefaultBadge(
                activity,
                style,
                titleView,
                "product/extraction/bean-info/default-badge",
            )
            header.addView(row, LinearLayout.LayoutParams(-1, -2))
        } else {
            header.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        }
        shell.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroller = android.widget.ScrollView(activity).apply {
            tag = "app-dialog-body"
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(
            scroller,
            LinearLayout.LayoutParams(-1, 0, 1f).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            },
        )

        val dialog = android.app.AlertDialog.Builder(activity).setView(shell).create()
        val actionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(if (footerLink != null) 6 else 16))
        }
        if (horizontalActions != null) {
            val (leftAction, rightAction) = horizontalActions
            val equalMinHeight = dp(56)
            val buttonGap = dp(8)
            val leftBtn = android.widget.Button(activity).apply {
                text = leftAction.label
                tag = "app-dialog-negative"
                style.button(this, primary = false, outline = true)
                minHeight = equalMinHeight
                minimumHeight = equalMinHeight
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
                setOnClickListener { dialog.dismiss(); leftAction.onClick() }
            }
            val rightBtn = android.widget.Button(activity).apply {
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
            val btn = android.widget.Button(activity).apply {
                text = act.label
                tag = if (isPrimary) "app-dialog-positive" else "app-dialog-secondary-$idx"
                style.button(this, primary = isPrimary, outline = !isPrimary)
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
        if (footerLink != null) {
            val (linkText, linkClick) = footerLink
            val linkView = style.text(linkText, TaskProductVisualStyle.auxiliary.copy(weight = 500), "product/extraction/bean-dialog-footer-link", secondary = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                minimumHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                val mask = style.shape(Color.WHITE, radius = 12)
                background = RippleDrawable(ColorStateList.valueOf(style.selected), null, mask)
                setOnClickListener { dialog.dismiss(); linkClick() }
            }
            actionsBox.addView(linkView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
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
        val model = ExtractionHeaderBean.buildInfoDialogModel(
            beanName = beanName,
            doseMg = doseMg,
            flavorNotes = flavorNotes,
            lastGrind = lastGrind,
            nextAdjustment = dialIn?.nextAdjustment,
            labels = ExtractionHeaderBean.InfoDialogLabels.from(activity),
        ) ?: return
        showStyledBeanDialog(
            title = model.title,
            showDefaultBadge = true,
            body = buildInfoRowsView(model),
            horizontalActions = AppDialog.Action(activity.getString(R.string.extraction_bean_skip_action)) {
                if (isLocked()) return@Action
                app.skipNextShotDefaultBean()
                onRefresh()
            } to AppDialog.Action(activity.getString(R.string.extraction_bean_info_change)) {
                if (isLocked()) return@Action
                openBeanPrep(batchId)
            },
            footerLink = activity.getString(R.string.extraction_bean_clear_default) to {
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
        val model = ExtractionHeaderBean.buildInfoDialogModel(
            beanName = beanName,
            doseMg = dose.amountMg,
            flavorNotes = flavorNotes,
            lastGrind = lastGrind,
            nextAdjustment = dialIn?.nextAdjustment,
            labels = ExtractionHeaderBean.InfoDialogLabels.from(activity),
        ) ?: return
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
            title = model.title,
            showDefaultBadge = false,
            body = buildInfoRowsView(model, topNotice = notice),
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
            footerLink = footerLink,
        )
    }

    private fun showDefaultFallbackDialog(
        app: MobileApplication,
        state: DefaultBeanResolver.EffectiveBeanState,
    ) {
        if (isLocked()) return
        val (title, message, useRemaining) = when (state) {
            is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient -> Triple(
                activity.getString(R.string.extraction_bean_fallback_insufficient_title),
                activity.getString(
                    R.string.extraction_bean_fallback_insufficient_body,
                    state.beanName,
                    BeanQuantity.formatGrams(state.remainingMg),
                    BeanQuantity.formatGrams(state.requestedDoseMg),
                ),
                state,
            )
            is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted -> Triple(
                activity.getString(R.string.extraction_bean_fallback_depleted_title),
                activity.getString(R.string.extraction_bean_fallback_depleted_body, state.beanName),
                null,
            )
            is DefaultBeanResolver.EffectiveBeanState.DefaultArchived -> Triple(
                activity.getString(R.string.extraction_bean_fallback_disabled_title),
                activity.getString(R.string.extraction_bean_fallback_disabled_body, state.beanName),
                null,
            )
            is DefaultBeanResolver.EffectiveBeanState.DefaultMissing -> Triple(
                activity.getString(R.string.extraction_bean_fallback_disabled_title),
                activity.getString(
                    R.string.extraction_bean_fallback_disabled_body,
                    state.beanName ?: state.beanId,
                ),
                null,
            )
            else -> return
        }
        val body = style.text(message, TaskProductVisualStyle.body, "product/extraction/fallback-message").apply {
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            setPadding(0, dp(4), 0, dp(4))
        }
        val actions = mutableListOf<Pair<AppDialog.Action, Boolean>>()
        if (useRemaining != null) {
            val remText = BeanQuantity.formatGrams(useRemaining.remainingMg)
            actions += AppDialog.Action(
                activity.getString(R.string.extraction_bean_fallback_use_remaining, remText),
            ) {
                if (isLocked()) return@Action
                performQuickRefill(
                    app,
                    ExtractionHeaderBean.RefillOutcome.Ready(
                        batchId = useRemaining.batchId,
                        beanId = useRemaining.beanId,
                        beanName = useRemaining.beanName,
                        doseMg = useRemaining.remainingMg,
                    ),
                    updateDefaultDose = false,
                )
            } to true
            actions += AppDialog.Action(
                activity.getString(R.string.extraction_bean_fallback_change_default),
            ) {
                if (isLocked()) return@Action
                openBeanPrep(null, precheckSetDefault = true)
            } to false
        } else {
            actions += AppDialog.Action(
                activity.getString(R.string.extraction_bean_fallback_change_default),
            ) {
                if (isLocked()) return@Action
                openBeanPrep(null, precheckSetDefault = true)
            } to true
        }
        showStyledBeanDialog(
            title = title,
            showDefaultBadge = false,
            body = body,
            verticalActions = actions,
            footerLink = activity.getString(R.string.extraction_bean_clear_default) to {
                if (isLocked()) return@to
                app.clearDefaultExtractionBean()
                onRefresh()
            },
            dialogTag = "product/extraction/default-bean-fallback-dialog",
        )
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
        val dialIn = app.latestDialInNoteForBean(beanId)
        val lastGrind = dialIn?.grind ?: beanId?.let { app.lastGrindForBean(it) }
        val flavorNotes = beanId?.let { app.beanFlavorFor(it) }
        val model = ExtractionHeaderBean.buildInfoDialogModel(
            beanName = beanName,
            doseMg = doseMg,
            flavorNotes = flavorNotes,
            lastGrind = lastGrind,
            nextAdjustment = dialIn?.nextAdjustment,
            labels = ExtractionHeaderBean.InfoDialogLabels.from(activity),
        ) ?: return

        beanInfoDialog?.dismiss()
        val body = buildInfoRowsView(model)

        val primaryAction = if (canChangeBean && !isLocked()) {
            AppDialog.Action(activity.getString(R.string.extraction_bean_info_change)) {
                openBeanPrep(batchId)
            }
        } else {
            AppDialog.Action(activity.getString(R.string.live_recipe_sheet_close)) {}
        }
        val secondaryAction = if (canChangeBean && !isLocked()) {
            AppDialog.Action(activity.getString(R.string.live_recipe_sheet_close)) {}
        } else {
            null
        }
        val shown = AppDialog.show(activity, model.title, body, primaryAction, secondaryAction)
        beanInfoDialog = shown
        shown.setOnDismissListener {
            if (beanInfoDialog === shown) beanInfoDialog = null
        }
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
        //    - Unconfirmed legacy pre-deducted dose -> restore amber warning split button ("! 确认 18.0g")
        //    - Ready dose -> green ready split segment; when a default bean is configured, tap opens
        //      the structured info card (with one-tap promote/revert/skip), else opens BeanPreparationActivity.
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
        val batches = inv.batches().map { b ->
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

/** Keeps the curve title and optional compact bean cue on one row with bounded truncation. */
internal class ExtractionIdentityRow(
    context: Context,
    private val identity: TextView,
    private val bean: TextView,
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
