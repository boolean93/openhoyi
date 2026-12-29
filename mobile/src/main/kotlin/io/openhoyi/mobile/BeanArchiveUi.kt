package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import io.openhoyi.bean.BeanBatch
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

internal enum class BeanBentoModule {
    ROAST,
    ORIGIN,
    FLAVOR,
}

/**
 * Pure-JVM visibility contract for Scheme B Bento cards:
 * a module is visible if and only if at least one of its fields has non-empty user data.
 */
internal object BeanArchiveVisibility {
    fun visibleModules(
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        cost: BeanMetadataStore.BeanCostInfo? = null,
    ): Set<BeanBentoModule> = buildSet {
        if (hasRoastCardData(meta, batchMeta, cost)) add(BeanBentoModule.ROAST)
        if (hasOriginCardData(meta, batchMeta)) add(BeanBentoModule.ORIGIN)
        if (hasFlavorCardData(meta, batchMeta)) add(BeanBentoModule.FLAVOR)
    }

    fun hasRoastCardData(
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        cost: BeanMetadataStore.BeanCostInfo? = null,
    ): Boolean = meta.roaster.isNotBlank() ||
        meta.roastLevel.isNotBlank() ||
        meta.agtron != null ||
        meta.brewStyle.isNotBlank() ||
        batchMeta.priceCents != null ||
        cost != null ||
        (meta.defaultDoseMg != null && meta.defaultDoseMg > 0L) ||
        meta.lastGrind.isNotBlank()

    fun hasOriginCardData(
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
    ): Boolean = meta.country.isNotBlank() ||
        meta.region.isNotBlank() ||
        meta.farm.isNotBlank() ||
        meta.altitude.isNotBlank() ||
        meta.process.isNotBlank() ||
        meta.variety.isNotBlank() ||
        batchMeta.lotCode.isNotBlank()

    fun hasFlavorCardData(
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
    ): Boolean = meta.flavorNotes.isNotBlank() ||
        meta.rating != null ||
        meta.brewNotes.isNotBlank() ||
        batchMeta.remark.isNotBlank()

    fun shouldShowTimeline(
        effectiveRoastedOn: LocalDate?,
        meta: BeanMetadataStore.Metadata,
    ): Boolean = effectiveRoastedOn != null && ((meta.restDays ?: 0) > 0 || (meta.peakDays ?: 0) > 0)
}

internal object BeanArchivePresentation {
    val ROAST_LEVEL_KEYS = listOf("浅烘", "中浅烘", "中烘", "中深烘", "深烘", "超深烘")
    val BREW_STYLE_KEYS = listOf("ESP", "HAND", "OMNI")
    val STORAGE_STATUS_KEYS = listOf(
        BeanMetadataStore.STATUS_STOCK,
        BeanMetadataStore.STATUS_CHILLED,
        BeanMetadataStore.STATUS_FROZEN,
        BeanMetadataStore.STATUS_TRANSIT,
        BeanMetadataStore.STATUS_DONE,
    )

    fun storageStatusLabel(context: Context, raw: String?): String? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        BeanMetadataStore.STATUS_STOCK -> context.getString(R.string.bean_v3_status_stock)
        BeanMetadataStore.STATUS_CHILLED -> context.getString(R.string.bean_v3_status_chilled)
        BeanMetadataStore.STATUS_FROZEN -> context.getString(R.string.bean_v3_status_frozen)
        BeanMetadataStore.STATUS_TRANSIT -> context.getString(R.string.bean_v3_status_transit)
        BeanMetadataStore.STATUS_DONE -> context.getString(R.string.bean_v3_status_done)
        else -> null
    }

    fun roastLevelIndex(raw: String?): Int {
        val key = raw?.trim().orEmpty()
        return ROAST_LEVEL_KEYS.indexOf(key)
    }

    fun roastLevelLabel(context: Context, raw: String?): String? {
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return null
        return when (key) {
            "浅烘" -> context.getString(R.string.bean_v3_roast_light)
            "中浅烘" -> context.getString(R.string.bean_v3_roast_medium_light)
            "中烘" -> context.getString(R.string.bean_v3_roast_medium)
            "中深烘" -> context.getString(R.string.bean_v3_roast_medium_dark)
            "深烘" -> context.getString(R.string.bean_v3_roast_dark)
            "超深烘" -> context.getString(R.string.bean_v3_roast_extra_dark)
            else -> key
        }
    }

    fun brewStyleLabel(context: Context, raw: String?): String? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        "ESP" -> context.getString(R.string.bean_v3_brew_style_esp)
        "HAND" -> context.getString(R.string.bean_v3_brew_style_hand)
        "OMNI" -> context.getString(R.string.bean_v3_brew_style_omni)
        else -> null
    }

    fun phaseBadgeText(context: Context, phase: BeanMetadataStore.BeanPhaseInfo?, compact: Boolean = false): String? {
        if (phase == null) return null
        return when (phase.phase) {
            BeanMetadataStore.BeanPhase.RESTING -> {
                val remain = phase.daysRemainingInPhase
                val elapsed = phase.daysSinceRoast
                when {
                    !compact && remain != null && remain > 0 -> context.getString(R.string.bean_v3_phase_resting, remain)
                    elapsed != null -> context.getString(R.string.bean_v3_phase_resting_short, elapsed.coerceAtLeast(1))
                    else -> null
                }
            }
            BeanMetadataStore.BeanPhase.PEAK -> {
                val remain = phase.daysRemainingInPhase
                if (!compact && remain != null && remain >= 0) {
                    context.getString(R.string.bean_v3_phase_peak, remain)
                } else {
                    context.getString(R.string.bean_v3_phase_peak_short)
                }
            }
            BeanMetadataStore.BeanPhase.DECLINE -> {
                val past = phase.daysPastPeak
                if (!compact && past != null && past > 0) {
                    context.getString(R.string.bean_v3_phase_decline, past)
                } else {
                    context.getString(R.string.bean_v3_phase_decline_short)
                }
            }
            BeanMetadataStore.BeanPhase.CHILLED -> context.getString(R.string.bean_v3_phase_chilled)
            BeanMetadataStore.BeanPhase.FROZEN -> context.getString(R.string.bean_v3_phase_frozen)
            BeanMetadataStore.BeanPhase.DONE -> context.getString(R.string.bean_v3_phase_done)
            BeanMetadataStore.BeanPhase.TRANSIT -> null
            BeanMetadataStore.BeanPhase.UNKNOWN -> null
        }
    }

    /**
     * Left pill label for [BeanPhaseTimelineView]: shows "In Transit" for TRANSIT beans so the left
     * pill never duplicates the right-hand "Day N" roast-age caption.
     */
    fun timelineBadgeText(context: Context, phase: BeanMetadataStore.BeanPhaseInfo, days: Int): String =
        when (phase.phase) {
            BeanMetadataStore.BeanPhase.TRANSIT -> context.getString(R.string.bean_v3_status_transit)
            else -> phaseBadgeText(context, phase, compact = false)
                ?: context.getString(R.string.bean_v3_timeline_today, days)
        }

    /** Prefix metadata (roaster · roastLevel [· brewStyle]) without phase badge, for ellipsizable row subtitles. */
    fun compactIdentityMeta(
        context: Context,
        meta: BeanMetadataStore.Metadata,
        includeBrewStyle: Boolean = false,
    ): String? {
        val parts = mutableListOf<String>()
        if (meta.roaster.isNotBlank()) parts += meta.roaster
        roastLevelLabel(context, meta.roastLevel)?.let { parts += it }
        if (includeBrewStyle) {
            brewStyleLabel(context, meta.brewStyle)?.let { parts += it }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** Standalone phase/storage badge (e.g. "养豆第 1 天", "赏味期", "冷藏") kept untruncated on list rows. */
    fun rowPhaseBadge(
        context: Context,
        batchMeta: BeanMetadataStore.BatchMetadata,
        phase: BeanMetadataStore.BeanPhaseInfo?,
    ): String? = phaseBadgeText(context, phase, compact = true)
        ?: if (batchMeta.storageStatus.equals("CHILLED", ignoreCase = true)) {
            context.getString(R.string.bean_v3_phase_chilled)
        } else {
            null
        }

    /** Compact subtitle for bean list and preparation rows; returns null when nothing is filled. */
    fun compactMetaLine(
        context: Context,
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        phase: BeanMetadataStore.BeanPhaseInfo?,
        includeBrewStyle: Boolean = false,
    ): String? {
        val parts = mutableListOf<String>()
        compactIdentityMeta(context, meta, includeBrewStyle)?.let { parts += it }
        rowPhaseBadge(context, batchMeta, phase)?.let { parts += it }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun splitFlavorPills(raw: String?): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        return text.split("·", "、", ",", "，", "/")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun currencyPrefix(currency: String?): String {
        val code = currency?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return when (code) {
            "", BeanMetadataStore.DEFAULT_CURRENCY -> "¥"
            "USD" -> "$"
            "EUR" -> "€"
            "GBP" -> "£"
            "JPY" -> "JP¥"
            "HKD" -> "HK$"
            "TWD" -> "NT$"
            else -> "$code "
        }
    }

    fun currencyUnitLabel(currency: String?): String = currencyPrefix(currency).trim()

    fun formatMoneyYuan(cents: Long): String {
        val whole = cents / 100L
        val rem = kotlin.math.abs(cents % 100L)
        return if (rem == 0L) whole.toString() else String.format(Locale.ROOT, "%.2f", cents / 100.0)
    }

    fun formatMoney(cents: Long, currency: String?): String =
        "${currencyPrefix(currency)}${formatMoneyYuan(cents)}"

    fun formatMoneyDecimal(amount: Double, decimals: Int, currency: String?): String =
        "${currencyPrefix(currency)}${String.format(Locale.ROOT, "%.${decimals}f", amount)}"

    fun formatPriceSummary(
        cost: BeanMetadataStore.BeanCostInfo?,
        batchMeta: BeanMetadataStore.BatchMetadata,
        formatTotalAndGram: (total: String, perGram: String) -> String,
        formatCostPerCup: (perCup: String, doseGrams: String) -> String,
    ): String? = when {
        cost != null -> {
            val totalStr = formatMoney(cost.priceCents, cost.currency)
            val gramStr = formatMoneyDecimal(cost.pricePerGramYuan, 2, cost.currency)
            val base = formatTotalAndGram(totalStr, gramStr)
            val cupYuan = cost.costPerCupYuan
            val doseMg = cost.doseMg
            if (cupYuan != null && doseMg != null && doseMg > 0L) {
                val cupStr = formatMoneyDecimal(cupYuan, 1, cost.currency)
                "$base\n${formatCostPerCup(cupStr, BeanQuantity.formatGrams(doseMg))}"
            } else {
                base
            }
        }
        batchMeta.priceCents != null && batchMeta.priceCents > 0L -> {
            formatMoney(batchMeta.priceCents, batchMeta.currency)
        }
        else -> null
    }

    fun formatPriceSummary(
        context: Context,
        cost: BeanMetadataStore.BeanCostInfo?,
        batchMeta: BeanMetadataStore.BatchMetadata,
    ): String? = formatPriceSummary(
        cost = cost,
        batchMeta = batchMeta,
        formatTotalAndGram = { total, perGram ->
            context.getString(R.string.bean_v3_cost_total_and_gram, total, perGram)
        },
        formatCostPerCup = { perCup, doseGrams ->
            context.getString(R.string.bean_v3_cost_per_cup, perCup, doseGrams)
        },
    )

    fun formatLiveCostPreview(
        priceCents: Long?,
        weightMg: Long?,
        doseMg: Long?,
        currency: String? = null,
        formatPreviewFull: (perGram: String, perCup: String, doseGrams: String) -> String,
    ): String? {
        if (priceCents == null || priceCents <= 0L || weightMg == null || weightMg <= 0L) return null
        val grams = weightMg / 1000.0
        if (grams <= 0.0) return null
        val perGramYuan = (priceCents / 100.0) / grams
        val perGramText = formatMoneyDecimal(perGramYuan, 2, currency)
        val effectiveDose = doseMg?.takeIf { it > 0L } ?: 18_000L
        val perCupYuan = perGramYuan * (effectiveDose / 1000.0)
        val perCupText = formatMoneyDecimal(perCupYuan, 1, currency)
        val doseText = BeanQuantity.formatGrams(effectiveDose)
        return formatPreviewFull(perGramText, perCupText, doseText)
    }

    fun formatLiveCostPreview(
        context: Context,
        priceCents: Long?,
        weightMg: Long?,
        doseMg: Long?,
        currency: String? = null,
    ): String? = formatLiveCostPreview(
        priceCents = priceCents,
        weightMg = weightMg,
        doseMg = doseMg,
        currency = currency,
    ) { perGram, perCup, dose ->
        context.getString(R.string.bean_v3_cost_preview_full, perGram, perCup, dose)
    }

    fun reviewRatingLabel(context: Context, rating: Int?): String? = when (rating) {
        1 -> context.getString(R.string.review_rating_bad)
        3 -> context.getString(R.string.review_rating_ok)
        5 -> context.getString(R.string.review_rating_good)
        else -> null
    }
}

/**
 * Monochrome 6-dot micro roast scale.
 * - Standard tier (0..5): passed dots medium opacity, active tier rendered as a horizontal pill.
 * - Omni balanced mode: middle 4 dots lit (○ ● ● ● ● ○) to represent omni-roast versatility.
 */
internal sealed class RoastScaleSpec {
    data class Tier(val index: Int) : RoastScaleSpec()
    data object Omni : RoastScaleSpec()
}

internal class RoastScaleMicroView(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val activeIndex: Int,
    private val omni: Boolean = false,
) : View(context) {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    constructor(
        context: Context,
        style: TaskProductVisualStyle,
        spec: RoastScaleSpec,
    ) : this(
        context = context,
        style = style,
        activeIndex = (spec as? RoastScaleSpec.Tier)?.index ?: -1,
        omni = spec is RoastScaleSpec.Omni,
    )

    private fun dotSizePx(): Float = 4.5f * density
    private fun activeWidthPx(): Float = 9.5f * density
    private fun gapPx(): Float = 3.5f * density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val count = DOT_COUNT
        val dot = dotSizePx()
        val gap = gapPx()
        val hasCapsule = !omni && activeIndex in 0 until count
        val totalW = (count * dot + (count - 1) * gap + if (hasCapsule) (activeWidthPx() - dot) else 0f)
            .roundToInt()
            .coerceAtLeast(1)
        val totalH = (10f * density).roundToInt().coerceAtLeast(dot.roundToInt())
        setMeasuredDimension(resolveSize(totalW, widthMeasureSpec), resolveSize(totalH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = DOT_COUNT
        val dot = dotSizePx()
        val activeW = activeWidthPx()
        val gap = gapPx()
        val radius = dot / 2f
        val top = ((height - dot) / 2f).coerceAtLeast(0f)
        val bottom = top + dot
        val inactiveColor = ColorUtils.setAlphaComponent(style.ink, 38)
        val passedColor = ColorUtils.setAlphaComponent(style.ink, 115)
        val omniColor = ColorUtils.setAlphaComponent(style.ink, 194)
        var x = 0f
        for (i in 0 until count) {
            val isActiveTier = !omni && i == activeIndex
            val segW = if (isActiveTier) activeW else dot
            fillPaint.color = when {
                omni -> if (i in OMNI_LIT_RANGE) omniColor else inactiveColor
                isActiveTier -> style.accent
                activeIndex >= 0 && i < activeIndex -> passedColor
                else -> inactiveColor
            }
            rect.set(x, top, x + segW, bottom)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            x += segW + gap
        }
    }

    companion object {
        const val DOT_COUNT = 6
        val OMNI_LIT_RANGE = 1..4

        /**
         * Parses roast level strings into a 6-dot [RoastScaleSpec].
         * Supports canonical keys (浅烘..超深烘), Omni/全能 balanced roasts, and common aliases.
         */
        fun parseSpec(raw: String?): RoastScaleSpec? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val canonical = BeanArchivePresentation.roastLevelIndex(text)
            if (canonical >= 0) return RoastScaleSpec.Tier(canonical)
            val lower = text.lowercase(Locale.ROOT)
            if (lower.contains("omni") || text.contains("全能")) {
                return RoastScaleSpec.Omni
            }
            return when {
                text.contains("超深") || lower.contains("extra dark") || lower.contains("french") || lower.contains("italian") -> RoastScaleSpec.Tier(5)
                text.contains("中深") || lower.contains("medium-dark") || lower.contains("medium dark") || lower.contains("full city") -> RoastScaleSpec.Tier(3)
                text.contains("中浅") || lower.contains("light-medium") || lower.contains("light medium") || lower.contains("medium-light") || lower.contains("medium light") -> RoastScaleSpec.Tier(1)
                text.contains("浅烘") || text.contains("浅度") || Regex("\\blight\\b").containsMatchIn(lower) -> RoastScaleSpec.Tier(0)
                text.contains("深烘") || text.contains("深度") || Regex("\\bdark\\b").containsMatchIn(lower) -> RoastScaleSpec.Tier(4)
                text.contains("中烘") || text.contains("中度") || Regex("\\bmedium\\b").containsMatchIn(lower) -> RoastScaleSpec.Tier(2)
                else -> null
            }
        }
    }
}

/**
 * Hero timeline bar showing Roast -> Resting -> Peak window with a live cursor.
 * Only mounted when [BeanArchiveVisibility.shouldShowTimeline] is true.
 */
internal class BeanPhaseTimelineView(
    context: Context,
    private val style: TaskProductVisualStyle,
    roastedOn: LocalDate,
    phase: BeanMetadataStore.BeanPhaseInfo,
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        tag = "product/batch/phase-timeline"
        val restDays = (phase.restDays ?: 0).coerceAtLeast(0)
        val peakDays = (phase.peakDays ?: maxOf(restDays + 14, 30)).coerceAtLeast(restDays + 1)
        val days = (phase.daysSinceRoast ?: 0).coerceAtLeast(0)
        val totalSpan = maxOf(peakDays.toFloat(), days.toFloat(), 1f)
        val restFrac = (restDays / totalSpan).coerceIn(0f, 0.85f)
        val peakFrac = (peakDays / totalSpan).coerceIn(restFrac + 0.05f, 1f)
        val cursorFrac = (days / totalSpan).coerceIn(0f, 1f)

        val header = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val badgeText = BeanArchivePresentation.timelineBadgeText(context, phase, days)
        val badge = style.text(badgeText, TaskProductVisualStyle.auxiliary, "product/batch/phase-badge").apply {
            typeface = TaskTypography.face(context, 500)
            val accentBg = when (phase.phase) {
                BeanMetadataStore.BeanPhase.PEAK -> style.selected
                BeanMetadataStore.BeanPhase.RESTING,
                BeanMetadataStore.BeanPhase.CHILLED,
                BeanMetadataStore.BeanPhase.FROZEN,
                -> ColorUtils.setAlphaComponent(style.ink, 22)
                else -> ColorUtils.setAlphaComponent(style.muted, 28)
            }
            setTextColor(if (phase.phase == BeanMetadataStore.BeanPhase.PEAK) style.accent else style.ink)
            background = style.shape(accentBg, outline = true, radius = 999)
            setPadding(style.dp(10), style.dp(2), style.dp(10), style.dp(2))
        }
        header.addView(badge, LayoutParams(-2, -2))
        header.addView(View(context), LayoutParams(0, 1, 1f))
        header.addView(
            style.text(
                context.getString(R.string.bean_v3_timeline_today, days),
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            ).apply { fontFeatureSettings = "tnum" },
            LayoutParams(-2, -2),
        )
        addView(header, LayoutParams(-1, -2))

        val bar = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val rect = RectF()
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(resolveSize(style.dp(200), widthMeasureSpec), style.dp(18))
            }
            override fun onDraw(canvas: Canvas) {
                val trackH = style.dp(6).toFloat()
                val cy = height / 2f
                val top = cy - trackH / 2f
                val bottom = cy + trackH / 2f
                val r = trackH / 2f
                val w = width.toFloat().coerceAtLeast(1f)
                // Base track (decline / overflow)
                paint.color = ColorUtils.setAlphaComponent(style.ink, 30)
                rect.set(0f, top, w, bottom)
                canvas.drawRoundRect(rect, r, r, paint)
                // Resting zone
                if (restFrac > 0f) {
                    paint.color = ColorUtils.setAlphaComponent(style.muted, 96)
                    rect.set(0f, top, w * restFrac, bottom)
                    canvas.drawRoundRect(rect, r, r, paint)
                }
                // Peak zone
                paint.color = ColorUtils.setAlphaComponent(style.accent, 145)
                rect.set(w * restFrac, top, w * peakFrac, bottom)
                canvas.drawRoundRect(rect, r, r, paint)
                // Live cursor dot
                val cx = (w * cursorFrac).coerceIn(style.dp(6).toFloat(), (w - style.dp(6)).coerceAtLeast(style.dp(6).toFloat()))
                paint.color = style.surface
                canvas.drawCircle(cx, cy, style.dp(6).toFloat(), paint)
                paint.color = style.ink
                canvas.drawCircle(cx, cy, style.dp(4).toFloat(), paint)
            }
        }
        addView(bar, LayoutParams(-1, style.dp(18)).apply { topMargin = style.dp(6) })

        val footer = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        footer.addView(
            style.text(
                context.getString(R.string.bean_v3_timeline_roast, roastedOn.toString()),
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            ).apply { fontFeatureSettings = "tnum" },
            LayoutParams(-2, -2),
        )
        footer.addView(View(context), LayoutParams(0, 1, 1f))
        if (restDays > 0) {
            footer.addView(
                style.text(
                    context.getString(R.string.bean_v3_timeline_rest_end, restDays),
                    TaskProductVisualStyle.auxiliary,
                    secondary = true,
                ).apply { fontFeatureSettings = "tnum" },
                LayoutParams(-2, -2).apply { marginEnd = style.dp(10) },
            )
        }
        if ((phase.peakDays ?: 0) > 0) {
            footer.addView(
                style.text(
                    context.getString(R.string.bean_v3_timeline_peak_end, phase.peakDays ?: peakDays),
                    TaskProductVisualStyle.auxiliary,
                    secondary = true,
                ).apply { fontFeatureSettings = "tnum" },
                LayoutParams(-2, -2),
            )
        }
        addView(footer, LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
    }
}

/** Custom Canvas 5-star view (display-only or interactive 1..5 selector; zero text symbols). */
internal class StarRatingBarView(
    context: Context,
    private val style: TaskProductVisualStyle,
    initialRating: Int? = null,
    private val interactive: Boolean = false,
    private val onRatingChanged: ((Int?) -> Unit)? = null,
) : LinearLayout(context) {
    var rating: Int? = initialRating
        set(value) {
            field = value?.takeIf { it in 1..5 }
            refreshStars()
        }

    private val starViews = mutableListOf<View>()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val sizePx = if (interactive) style.dp(48) else style.dp(18)
        val iconPx = if (interactive) style.dp(22) else style.dp(16)
        for (index in 1..5) {
            val star = object : View(context) {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                private val path = Path()
                override fun onDraw(canvas: Canvas) {
                    val filled = (rating ?: 0) >= index
                    val cx = width / 2f
                    val cy = height / 2f
                    val outer = iconPx / 2f
                    val inner = outer * 0.44f
                    path.reset()
                    for (i in 0 until 10) {
                        val angle = Math.toRadians(-90.0 + i * 36.0)
                        val r = if (i % 2 == 0) outer else inner
                        val x = cx + (r * kotlin.math.cos(angle)).toFloat()
                        val y = cy + (r * kotlin.math.sin(angle)).toFloat()
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    path.close()
                    if (filled) {
                        paint.style = Paint.Style.FILL
                        paint.color = style.accent
                        canvas.drawPath(path, paint)
                    } else {
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = (1.4f * resources.displayMetrics.density).coerceAtLeast(1f)
                        paint.color = ColorUtils.setAlphaComponent(style.muted, 160)
                        canvas.drawPath(path, paint)
                    }
                }
            }.apply {
                contentDescription = context.getString(R.string.bean_v3_rating_value, index)
                if (interactive) {
                    isClickable = true
                    isFocusable = true
                    background = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(style.selected),
                        null,
                        style.shape(Color.WHITE, radius = 999),
                    )
                    setOnClickListener {
                        val next = if (rating == index) null else index
                        rating = next
                        onRatingChanged?.invoke(next)
                    }
                } else {
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            }
            starViews += star
            addView(
                star,
                LayoutParams(sizePx, sizePx).apply {
                    if (!interactive && index > 1) marginStart = style.dp(2)
                },
            )
        }
        if (!interactive) {
            contentDescription = rating?.let { context.getString(R.string.bean_v3_rating_value, it) }
        }
    }

    private fun refreshStars() {
        starViews.forEach { it.invalidate() }
    }
}

/**
 * Vector face drawable for 3-tier BrewReview & History cup rating (1 = bad, 3 = ok, 5 = good).
 * Drawn purely with Canvas strokes (zero raw text symbols).
 */
internal class ReviewMoodIconDrawable(
    private val context: Context,
    private val tier: Int,
    private var tintColor: Int,
    sizeDp: Int = 20,
) : Drawable() {
    private val sizePx = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun setTintColor(color: Int) {
        if (tintColor != color) {
            tintColor = color
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat().coerceAtLeast(1f)
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val scale = minOf(w, h) / 24f
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(scale, scale)
        paint.color = tintColor
        paint.strokeWidth = 1.8f
        dotPaint.color = tintColor

        // Face outline
        canvas.drawCircle(12f, 12f, 9f, paint)
        // Eyes
        canvas.drawCircle(9f, 10f, 1.15f, dotPaint)
        canvas.drawCircle(15f, 10f, 1.15f, dotPaint)
        // Mouth expression
        when (tier) {
            1 -> {
                val path = Path().apply {
                    moveTo(8.5f, 16.5f)
                    quadTo(12f, 13.5f, 15.5f, 16.5f)
                }
                canvas.drawPath(path, paint)
            }
            5 -> {
                val path = Path().apply {
                    moveTo(8f, 14f)
                    quadTo(12f, 18.2f, 16f, 14f)
                }
                canvas.drawPath(path, paint)
            }
            else -> {
                canvas.drawLine(8.5f, 15.2f, 15.5f, 15.2f, paint)
            }
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        dotPaint.alpha = alpha
    }

    override fun setColorFilter(filter: android.graphics.ColorFilter?) {
        paint.colorFilter = filter
        dotPaint.colorFilter = filter
    }

    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Scheme B Bento Archive Card builder.
 * Strict redline: any empty field is skipped; any module with zero populated fields returns null
 * (100% hidden, zero placeholders, zero blank cards).
 */
internal object BeanBentoCards {
    fun buildAll(
        context: Context,
        style: TaskProductVisualStyle,
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        cost: BeanMetadataStore.BeanCostInfo?,
        pageBackgrounds: AppBackgroundStore? = null,
        useParentPhotoProtection: Boolean = false,
        onFlavorClick: (() -> Unit)? = null,
    ): List<LinearLayout> = buildList {
        buildRoastCard(context, style, meta, batchMeta, cost, pageBackgrounds, useParentPhotoProtection)?.let(::add)
        buildOriginCard(context, style, meta, batchMeta, pageBackgrounds, useParentPhotoProtection)?.let(::add)
        buildFlavorCard(context, style, meta, batchMeta, pageBackgrounds, useParentPhotoProtection, onFlavorClick)?.let(::add)
    }

    private fun createBentoCard(
        context: Context,
        style: TaskProductVisualStyle,
        cardTag: String,
        titleRes: Int,
        pageBackgrounds: AppBackgroundStore? = null,
        useParentPhotoProtection: Boolean = false,
    ): LinearLayout = style.column(cardTag).apply {
        BeanDetailBentoTokens.applyBentoCardSurface(this, style, pageBackgrounds, useParentPhotoProtection)
        style.add(
            this,
            style.text(
                context.getString(titleRes),
                TaskProductVisualStyle.section,
                "$cardTag/title",
            ),
        )
    }

    private fun addKvRow(
        context: Context,
        style: TaskProductVisualStyle,
        card: LinearLayout,
        labelRes: Int,
        value: String,
        trailing: View? = null,
        numericValue: Boolean = false,
    ) {
        val row = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(6), 0, style.dp(6))
        }
        row.addView(
            style.text(context.getString(labelRes), TaskProductVisualStyle.auxiliary, secondary = true),
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(12) },
        )
        val rightWrap = style.row().apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        rightWrap.addView(
            style.text(value, TaskProductVisualStyle.body).apply {
                gravity = Gravity.END
                if (numericValue) fontFeatureSettings = "tnum"
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        if (trailing != null) {
            rightWrap.addView(
                trailing,
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) },
            )
        }
        row.addView(rightWrap, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    fun buildRoastCard(
        context: Context,
        style: TaskProductVisualStyle,
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        cost: BeanMetadataStore.BeanCostInfo?,
        pageBackgrounds: AppBackgroundStore? = null,
        useParentPhotoProtection: Boolean = false,
    ): LinearLayout? {
        if (!BeanArchiveVisibility.hasRoastCardData(meta, batchMeta, cost)) return null
        val card = createBentoCard(context, style, "product/batch/bento/roast", R.string.bean_v3_card_roast, pageBackgrounds, useParentPhotoProtection)
        if (meta.roaster.isNotBlank()) {
            addKvRow(context, style, card, R.string.bean_v3_roaster, meta.roaster)
        }
        val roastLabel = BeanArchivePresentation.roastLevelLabel(context, meta.roastLevel)
        val agtronText = meta.agtron?.let { context.getString(R.string.bean_v3_agtron_value, it) }
        if (roastLabel != null || agtronText != null) {
            val combined = listOfNotNull(roastLabel, agtronText).joinToString(" · ")
            val roastSpec = RoastScaleMicroView.parseSpec(meta.roastLevel)
            val micro = roastSpec?.let { RoastScaleMicroView(context, style, it) }
            addKvRow(context, style, card, R.string.bean_v3_roast_level, combined, trailing = micro, numericValue = agtronText != null)
        }
        BeanArchivePresentation.brewStyleLabel(context, meta.brewStyle)?.let { styleLabel ->
            addKvRow(context, style, card, R.string.bean_v3_brew_style, styleLabel)
        }
        val priceSummary = BeanArchivePresentation.formatPriceSummary(context, cost, batchMeta)
        if (priceSummary != null) {
            addKvRow(context, style, card, R.string.bean_v3_price_label, priceSummary, numericValue = true)
        }
        meta.defaultDoseMg?.takeIf { it > 0L }?.let { dose ->
            addKvRow(context, style, card, R.string.bean_v3_default_dose, "${BeanQuantity.formatGrams(dose)} g", numericValue = true)
        }
        if (meta.lastGrind.isNotBlank()) {
            addKvRow(context, style, card, R.string.bean_v3_last_grind, meta.lastGrind)
        }
        return card
    }

    fun buildOriginCard(
        context: Context,
        style: TaskProductVisualStyle,
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        pageBackgrounds: AppBackgroundStore? = null,
        useParentPhotoProtection: Boolean = false,
    ): LinearLayout? {
        if (!BeanArchiveVisibility.hasOriginCardData(meta, batchMeta)) return null
        val card = createBentoCard(context, style, "product/batch/bento/origin", R.string.bean_v3_card_origin, pageBackgrounds, useParentPhotoProtection)
        if (meta.country.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_country, meta.country)
        if (meta.region.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_region, meta.region)
        if (meta.farm.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_farm, meta.farm)
        if (meta.altitude.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_altitude, meta.altitude, numericValue = true)
        if (meta.process.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_process, meta.process)
        if (meta.variety.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_variety, meta.variety)
        if (batchMeta.lotCode.isNotBlank()) addKvRow(context, style, card, R.string.bean_v3_lot_code, batchMeta.lotCode, numericValue = true)
        return card
    }

    fun buildFlavorCard(
        context: Context,
        style: TaskProductVisualStyle,
        meta: BeanMetadataStore.Metadata,
        batchMeta: BeanMetadataStore.BatchMetadata,
        pageBackgrounds: AppBackgroundStore? = null,
        useParentPhotoProtection: Boolean = false,
        onFlavorClick: (() -> Unit)? = null,
    ): LinearLayout? {
        if (!BeanArchiveVisibility.hasFlavorCardData(meta, batchMeta)) return null
        val card = createBentoCard(context, style, "product/batch/bento/flavor", R.string.bean_v3_card_flavor, pageBackgrounds, useParentPhotoProtection)
        val pills = BeanArchivePresentation.splitFlavorPills(meta.flavorNotes)
        if (pills.isNotEmpty()) {
            val flow = ShareChipFlowLayout(context, style.dp(6), style.dp(6)).apply {
                tag = "product/batch/bento/flavor-pills"
                if (onFlavorClick != null) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onFlavorClick() }
                }
            }
            pills.forEach { note ->
                val chip = style.text(note, TaskProductVisualStyle.auxiliary).apply {
                    setTextColor(style.ink)
                    background = style.shape(style.selected, outline = true, radius = 999)
                    setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                flow.addView(chip)
            }
            card.addView(flow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        }
        meta.rating?.takeIf { it in 1..5 }?.let { score ->
            val ratingRow = style.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(8), 0, style.dp(4))
            }
            ratingRow.addView(
                style.text(context.getString(R.string.bean_v3_rating), TaskProductVisualStyle.auxiliary, secondary = true),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(12) },
            )
            ratingRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            ratingRow.addView(StarRatingBarView(context, style, initialRating = score, interactive = false), LinearLayout.LayoutParams(-2, -2))
            card.addView(ratingRow, LinearLayout.LayoutParams(-1, -2))
        }
        if (meta.brewNotes.isNotBlank()) {
            style.add(card, style.text(context.getString(R.string.bean_v3_brew_notes), TaskProductVisualStyle.auxiliary, secondary = true), 8)
            style.add(card, style.text(meta.brewNotes, TaskProductVisualStyle.body), 4)
        }
        if (batchMeta.remark.isNotBlank()) {
            style.add(card, style.text(context.getString(R.string.bean_v3_remark), TaskProductVisualStyle.auxiliary, secondary = true), 8)
            style.add(card, style.text(batchMeta.remark, TaskProductVisualStyle.body, secondary = true), 4)
        }
        return card
    }
}

internal fun ThemedActivity.showBeanRoastedDatePicker(
    batchId: String,
    currentRoastedOn: LocalDate?,
    onSaved: () -> Unit,
) {
    val app = application as MobileApplication
    fun saveDate(date: LocalDate?) {
        val saved = runCatching { app.beanMetadataResult.getOrThrow().setRoastedOnOverride(batchId, date) }
        if (saved.isSuccess) onSaved()
        else android.widget.Toast.makeText(this, R.string.bean_v3_roast_date_save_failed, android.widget.Toast.LENGTH_SHORT).show()
    }
    fun openCalendar() {
        val base = currentRoastedOn ?: LocalDate.now()
        android.app.DatePickerDialog(this, { _, y, m, d ->
            saveDate(LocalDate.of(y, m + 1, d))
        }, base.year, base.monthValue - 1, base.dayOfMonth).show()
    }
    val options = mutableListOf(
        getString(R.string.bean_v3_roast_date_today),
        getString(R.string.bean_v3_roast_date_pick),
    )
    if (currentRoastedOn != null) options += getString(R.string.bean_v3_roast_date_clear)
    val dialog = AppDialog.choices(this, getString(R.string.bean_v3_roast_date_edit), options) { index ->
        when (index) {
            0 -> saveDate(LocalDate.now())
            1 -> openCalendar()
            2 -> saveDate(null)
        }
    }
    if (this is MainActivity) trackDialog(dialog)
}

internal data class BeanRowMetaParts(
    val identityMeta: String?,
    val phaseBadge: String?,
)

internal interface BeanInventoryV3Support {
    fun compactRowMeta(context: Context, app: MobileApplication, batch: BeanBatch): String?
    fun rowMetaParts(context: Context, app: MobileApplication, batch: BeanBatch): BeanRowMetaParts
    fun effectiveRoastedOn(app: MobileApplication, batch: BeanBatch): LocalDate?
    fun phaseOrRestingBadge(context: Context, app: MobileApplication, batch: BeanBatch, date: LocalDate?): String?
    fun addTimelineIfNeeded(
        host: ThemedActivity,
        app: MobileApplication,
        style: TaskProductVisualStyle,
        parent: LinearLayout,
        batch: BeanBatch,
    )
    fun addBentoCards(
        host: ThemedActivity,
        app: MobileApplication,
        style: TaskProductVisualStyle,
        parent: LinearLayout,
        batch: BeanBatch,
        resolvedName: String,
        onChanged: () -> Unit,
    )
    fun openEditProfile(host: ThemedActivity, batchId: String)
    fun openRoastedDatePicker(host: ThemedActivity, batchId: String, current: LocalDate?, onSaved: () -> Unit)
}

internal val beanInventoryV3Support: BeanInventoryV3Support = object : BeanInventoryV3Support {
    override fun compactRowMeta(context: Context, app: MobileApplication, batch: BeanBatch): String? =
        BeanArchivePresentation.compactMetaLine(
            context = context,
            meta = app.beanMetadataFor(batch.bean.id),
            batchMeta = app.beanBatchMetadataFor(batch.id),
            phase = app.beanPhaseFor(batch),
            includeBrewStyle = false,
        )

    override fun rowMetaParts(context: Context, app: MobileApplication, batch: BeanBatch): BeanRowMetaParts {
        val meta = app.beanMetadataFor(batch.bean.id)
        val batchMeta = app.beanBatchMetadataFor(batch.id)
        val phase = app.beanPhaseFor(batch)
        return BeanRowMetaParts(
            identityMeta = BeanArchivePresentation.compactIdentityMeta(context, meta, includeBrewStyle = false),
            phaseBadge = BeanArchivePresentation.rowPhaseBadge(context, batchMeta, phase),
        )
    }

    override fun effectiveRoastedOn(app: MobileApplication, batch: BeanBatch): LocalDate? =
        app.beanEffectiveRoastedOn(batch)

    override fun phaseOrRestingBadge(
        context: Context,
        app: MobileApplication,
        batch: BeanBatch,
        date: LocalDate?,
    ): String? = BeanArchivePresentation.phaseBadgeText(context, app.beanPhaseFor(batch), compact = false)
        ?: beanRestingDaysText(context, date)

    override fun addTimelineIfNeeded(
        host: ThemedActivity,
        app: MobileApplication,
        style: TaskProductVisualStyle,
        parent: LinearLayout,
        batch: BeanBatch,
    ) {
        val meta = app.beanMetadataFor(batch.bean.id)
        val roasted = app.beanEffectiveRoastedOn(batch) ?: return
        val phase = app.beanPhaseFor(batch) ?: return
        if (BeanArchiveVisibility.shouldShowTimeline(roasted, meta)) {
            style.add(parent, BeanPhaseTimelineView(host, style, roasted, phase), 10)
        }
    }

    override fun addBentoCards(
        host: ThemedActivity,
        app: MobileApplication,
        style: TaskProductVisualStyle,
        parent: LinearLayout,
        batch: BeanBatch,
        resolvedName: String,
        onChanged: () -> Unit,
    ) {
        val meta = app.beanMetadataFor(batch.bean.id)
        val batchMeta = app.beanBatchMetadataFor(batch.id)
        val cost = app.beanCostFor(batch, app.lastDoseMgForBean(batch.bean.id))
        BeanBentoCards.buildAll(
            context = host,
            style = style,
            meta = meta,
            batchMeta = batchMeta,
            cost = cost,
            pageBackgrounds = app.pageBackgrounds,
            useParentPhotoProtection = !style.studio,
            onFlavorClick = { host.showBeanFlavorEditorDialog(batch.bean.id, resolvedName) { onChanged() } },
        ).forEach { bentoCard ->
            style.add(parent, bentoCard, BeanDetailBentoTokens.CARD_GAP_DP)
        }
    }

    override fun openEditProfile(host: ThemedActivity, batchId: String) {
        host.startActivity(BeanEntryActivity.intentForEdit(host, batchId))
    }

    override fun openRoastedDatePicker(
        host: ThemedActivity,
        batchId: String,
        current: LocalDate?,
        onSaved: () -> Unit,
    ) {
        host.showBeanRoastedDatePicker(batchId, current, onSaved)
    }
}
