package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ScaleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import io.openhoyi.bean.BatchBalance
import java.text.NumberFormat
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * Shared Bento layout tokens and pure-JVM helper rules for bean detail screens
 * (`BeanInventoryFragment` and `BeanBatchActivity`).
 */
internal object BeanDetailBentoTokens {
    const val CARD_RADIUS_DP = 16
    const val CARD_GAP_DP = 12
    const val CARD_PAD_WIDE_DP = 20
    const val CARD_PAD_COMPACT_DP = 16
    const val PROGRESS_HEIGHT_DP = 6
    const val HEADER_ICON_VISUAL_DP = 32
    const val HEADER_ICON_RADIUS_DP = 8

    const val STUDIO_LIGHT_SURFACE = 0xFFFFFFFF.toInt()
    const val STUDIO_LIGHT_BORDER = 0xFFE9E9E4.toInt()
    const val STUDIO_LIGHT_DIVIDER = 0xFFEFEFEB.toInt()
    const val STUDIO_LIGHT_TRACK = 0xFFECECE8.toInt()

    const val STUDIO_DARK_SURFACE = 0xFF161618.toInt()
    const val STUDIO_DARK_BORDER = 0xFF26262A.toInt()
    const val STUDIO_DARK_DIVIDER = 0xFF26262B.toInt()
    const val STUDIO_DARK_TRACK = 0xFF26262A.toInt()

    const val STUDIO_LIGHT_WALLPAPER_SURFACE = 0xEBFFFFFF.toInt()
    const val STUDIO_LIGHT_WALLPAPER_BORDER = 0xCCFFFFFF.toInt()
    const val STUDIO_DARK_WALLPAPER_SURFACE = 0xEB161618.toInt()
    const val STUDIO_DARK_WALLPAPER_BORDER = 0x33FFFFFF

    const val WARM_GOLD_LIGHT = 0xFFC97A10.toInt()
    const val WARM_GOLD_DARK = 0xFFF5B23E.toInt()

    fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    fun isCompactWidth(context: Context): Boolean =
        context.resources.configuration.screenWidthDp <= 480

    fun cardPaddingDp(context: Context): Int =
        if (isCompactWidth(context)) CARD_PAD_COMPACT_DP else CARD_PAD_WIDE_DP

    fun cardFill(style: TaskProductVisualStyle, dark: Boolean): Int =
        if (style.studio) (if (dark) STUDIO_DARK_SURFACE else STUDIO_LIGHT_SURFACE) else style.surface

    fun cardBorder(style: TaskProductVisualStyle, dark: Boolean): Int =
        if (style.studio) (if (dark) STUDIO_DARK_BORDER else STUDIO_LIGHT_BORDER) else style.border

    fun innerDivider(style: TaskProductVisualStyle, dark: Boolean): Int =
        if (style.studio) (if (dark) STUDIO_DARK_DIVIDER else STUDIO_LIGHT_DIVIDER) else style.border

    fun progressTrack(style: TaskProductVisualStyle, dark: Boolean): Int =
        if (style.studio) (if (dark) STUDIO_DARK_TRACK else STUDIO_LIGHT_TRACK) else style.disabled

    fun warmGold(dark: Boolean): Int = if (dark) WARM_GOLD_DARK else WARM_GOLD_LIGHT

    fun cardDrawable(context: Context, fill: Int, border: Int, radiusDp: Int = CARD_RADIUS_DP): GradientDrawable =
        GradientDrawable().apply {
            val d = context.resources.displayMetrics.density
            setColor(fill)
            cornerRadius = radiusDp * d
            setStroke((1f * d).roundToInt().coerceAtLeast(1), border)
        }

    /**
     * Applies unified Bento card surface, 16dp radius, 20dp/16dp padding, and photo-wallpaper contrast.
     * When [useParentPhotoProtection] is true in Classic mode, the parent section owns the translucent
     * photo fill while the card keeps its crisp rounded outline.
     */
    fun applyBentoCardSurface(
        view: View,
        style: TaskProductVisualStyle,
        pageBackgrounds: AppBackgroundStore? = null,
        useParentPhotoProtection: Boolean = false,
    ) {
        val context = view.context
        val dark = isDark(context)
        val pad = style.dp(cardPaddingDp(context))
        view.setPadding(pad, pad, pad, pad)
        val fill = cardFill(style, dark)
        val border = cardBorder(style, dark)
        view.background = cardDrawable(context, fill, border)
        if (style.studio) {
            view.keepOwnBackdropTreatment()
            if (pageBackgrounds != null) {
                val photoFill = if (dark) STUDIO_DARK_WALLPAPER_SURFACE else STUDIO_LIGHT_WALLPAPER_SURFACE
                val photoBorder = if (dark) STUDIO_DARK_WALLPAPER_BORDER else STUDIO_LIGHT_WALLPAPER_BORDER
                view.tintPanelForWallpaper(pageBackgrounds, cardDrawable(context, photoFill, photoBorder))
            }
        } else if (useParentPhotoProtection) {
            if (pageBackgrounds != null) {
                view.tintPanelForWallpaper(pageBackgrounds, cardDrawable(context, Color.TRANSPARENT, border))
            }
        } else {
            view.protectPhotoSection(style)
        }
    }
}

/**
 * Pure-JVM presentation model for Card 2 (Freshness timeline + 3-column Dates grid).
 * Explicitly enforces zero duplicate phase text inside the dates grid cells.
 */
internal object BeanFreshnessDatesModel {
    data class DateCell(
        val index: Int,
        val labelRes: Int,
        val date: LocalDate?,
        val editable: Boolean,
    )

    data class Spec(
        val showTimeline: Boolean,
        val daysSinceRoastFallback: Int?,
        val dates: List<DateCell>,
    ) {
        /** Date cells never repeat phase/resting badges (those live solely in the timeline above). */
        val showPhaseBadgeInDatesGrid: Boolean get() = false
    }

    fun build(
        purchasedOn: LocalDate?,
        effectiveRoastedOn: LocalDate?,
        effectiveOpenedOn: LocalDate?,
        beanMeta: BeanMetadataStore.Metadata,
        phaseInfo: BeanMetadataStore.BeanPhaseInfo?,
        today: LocalDate = LocalDate.now(),
    ): Spec {
        val showTimeline = effectiveRoastedOn != null &&
            phaseInfo != null &&
            BeanArchiveVisibility.shouldShowTimeline(effectiveRoastedOn, beanMeta)
        val daysFallback = if (!showTimeline && effectiveRoastedOn != null) {
            val diff = ChronoUnit.DAYS.between(effectiveRoastedOn, today)
            if (diff >= 0L) diff.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else null
        } else {
            null
        }
        return Spec(
            showTimeline = showTimeline,
            daysSinceRoastFallback = daysFallback,
            dates = listOf(
                DateCell(0, R.string.beans_purchased, purchasedOn, editable = false),
                DateCell(1, R.string.beans_roasted, effectiveRoastedOn, editable = true),
                DateCell(2, R.string.beans_opened, effectiveOpenedOn, editable = true),
            ),
        )
    }
}

internal object BeanDetailBentoViews {
    /**
     * Compact 32x32dp visual rounded icon button inside a comfortable touch target, with the
     * rightmost button flush 0dp to the card edge below.
     */
    fun createHeaderIconButton(
        context: Context,
        style: TaskProductVisualStyle,
        iconKind: String,
        contentDesc: String,
        buttonTag: String,
        flushEnd: Boolean,
        onClick: () -> Unit,
    ): FrameLayout {
        val dark = BeanDetailBentoTokens.isDark(context)
        val visualPx = style.dp(BeanDetailBentoTokens.HEADER_ICON_VISUAL_DP)
        val iconPx = style.dp(16)
        val wrapper = FrameLayout(context).apply {
            tag = buttonTag
            contentDescription = contentDesc
            isClickable = true
            isFocusable = true
            minimumHeight = style.dp(48)
            minimumWidth = style.dp(40)
            setPaddingRelative(
                if (flushEnd) style.dp(8) else style.dp(4),
                style.dp(8),
                if (flushEnd) 0 else style.dp(4),
                style.dp(8),
            )
            setOnClickListener { onClick() }
        }
        val box = FrameLayout(context).apply {
            isDuplicateParentStateEnabled = true
            val fill = BeanDetailBentoTokens.cardFill(style, dark)
            val border = BeanDetailBentoTokens.cardBorder(style, dark)
            val shape = BeanDetailBentoTokens.cardDrawable(
                context,
                fill,
                border,
                radiusDp = BeanDetailBentoTokens.HEADER_ICON_RADIUS_DP,
            )
            val mask = BeanDetailBentoTokens.cardDrawable(
                context,
                Color.WHITE,
                Color.TRANSPARENT,
                radiusDp = BeanDetailBentoTokens.HEADER_ICON_RADIUS_DP,
            )
            background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, mask)
            addView(
                ImageView(context).apply {
                    setImageDrawable(HomeVisualIcon.drawable(context, iconKind, style.muted))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER),
            )
        }
        wrapper.addView(box, FrameLayout.LayoutParams(visualPx, visualPx, Gravity.END or Gravity.CENTER_VERTICAL))
        return wrapper
    }

    /**
     * Card 1: Dual-Dot-Matrix Stock & Estimated Cups hero card.
     * Both left ("Remaining") and right ("Est. cups") metrics share the exact same dot pitch /
     * font metrics and sit on a 0px-aligned baseline across Studio & Classic, Light & Dark, phone & tablet.
     */
    fun buildStockCupsCard(
        context: Context,
        style: TaskProductVisualStyle,
        pageBackgrounds: AppBackgroundStore?,
        batch: BatchBalance,
        estimate: BeanCupEstimate.Estimate?,
        tagPrefix: String,
        cardTag: String,
        useParentPhotoProtection: Boolean = false,
    ): LinearLayout {
        val dark = BeanDetailBentoTokens.isDark(context)
        val compact = BeanDetailBentoTokens.isCompactWidth(context)
        val dividerColor = BeanDetailBentoTokens.innerDivider(style, dark)
        val card = style.column(cardTag)
        BeanDetailBentoTokens.applyBentoCardSurface(card, style, pageBackgrounds, useParentPhotoProtection)

        val balanceText = BeanQuantity.formatGrams(batch.balanceMg)
        val effectiveTotalMg = estimate?.effectiveTotalMg ?: maxOf(batch.batch.initialMg, batch.balanceMg)
        val totalText = BeanQuantity.formatGrams(effectiveTotalMg)
        val initialText = BeanQuantity.formatGrams(batch.batch.initialMg)

        val leftEyebrow = eyebrowText(context, style, context.getString(R.string.bean_detail_remaining_stock))
        val leftUnitView = unitText(context, style, "g", style.ink, tag = if (style.studio) "$tagPrefix/balance-unit-visual" else "$tagPrefix/balance/unit")

        val leftDots: StudioDotMatrixView?
        val leftClassicNum: TextView?
        val leftHiddenCompat: View?
        val leftMainGroup = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            isBaselineAligned = !style.studio
            tag = "$tagPrefix/balance-main"
        }
        if (style.studio) {
            leftDots = StudioDotMatrixView(
                context,
                dotPitchSp = if (compact) 4.4f else 5.0f,
                dotColor = style.ink,
                alignStart = true,
            ).apply {
                value = balanceText
                tag = "$tagPrefix/balance-dots"
                contentDescription = context.getString(R.string.beans_balance, balanceText)
            }
            leftClassicNum = null
            // Keep hidden semantic tags for legacy test locators without affecting layout.
            leftHiddenCompat = style.quantity(balanceText, "g", TaskProductVisualStyle.largeValue, "$tagPrefix/balance").apply {
                visibility = View.GONE
            }
            leftMainGroup.addView(leftDots, LinearLayout.LayoutParams(-2, -2))
            leftMainGroup.addView(leftUnitView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(5) })
        } else {
            leftDots = null
            leftHiddenCompat = null
            leftClassicNum = classicMetricNumber(context, style, balanceText, style.ink, "$tagPrefix/balance/number").apply {
                contentDescription = context.getString(R.string.beans_balance, balanceText)
            }
            leftMainGroup.addView(leftClassicNum, LinearLayout.LayoutParams(-2, -2))
            leftMainGroup.addView(leftUnitView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(5) })
        }

        // Split "/ 250 g" with initial number/unit tags so BeanBatchActivity tests keep exact tag semantics.
        val leftTotalSuffix = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            isBaselineAligned = true
            tag = "$tagPrefix/initial"
        }
        leftTotalSuffix.addView(secondaryInlineText(context, style, "/ ", null), LinearLayout.LayoutParams(-2, -2))
        leftTotalSuffix.addView(
            secondaryInlineText(
                context,
                style,
                if (tagPrefix == "product/batch" && effectiveTotalMg == batch.batch.initialMg) initialText else totalText,
                "$tagPrefix/initial/number",
            ),
            LinearLayout.LayoutParams(-2, -2),
        )
        leftTotalSuffix.addView(
            secondaryInlineText(context, style, " g", "$tagPrefix/initial/unit"),
            LinearLayout.LayoutParams(-2, -2),
        )

        var rightDots: StudioDotMatrixView? = null
        var rightUnitView: TextView? = null
        var rightTotalFullText = ""
        var rightTotalCompactText = ""
        var rightTotalView: TextView? = null
        var rightMetricRow: DualMetricValueRow? = null
        var rightColumn: LinearLayout? = null

        val leftMetricRow = DualMetricValueRow(context, style, leftMainGroup, leftTotalSuffix)
        val leftColumn = style.column("$tagPrefix/stock-col").apply {
            addView(leftEyebrow, LinearLayout.LayoutParams(-1, -2))
            addView(leftMetricRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            leftHiddenCompat?.let { addView(it, LinearLayout.LayoutParams(0, 0)) }
        }

        if (estimate != null) {
            val cupInk = if (estimate.isLessThanOneCup) BeanDetailBentoTokens.warmGold(dark) else style.ink
            val cupUnitStr = context.getString(
                if (estimate.useSingularUnit) R.string.bean_detail_cup_unit_singular else R.string.bean_detail_cup_unit,
            )
            val rightEyebrow = eyebrowText(context, style, context.getString(R.string.bean_detail_estimated_cups))
            val rUnit = unitText(context, style, cupUnitStr, cupInk, tag = "$tagPrefix/cups/unit")
            rightUnitView = rUnit

            val rightMainGroup = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                isBaselineAligned = !style.studio
                tag = "$tagPrefix/cups-main"
            }
            val cupsCd = if (estimate.isLessThanOneCup) {
                context.getString(R.string.bean_detail_less_than_one_cup_cd)
            } else {
                context.getString(R.string.bean_detail_cups_cd, estimate.remainingCups, estimate.totalCups)
            }
            if (style.studio) {
                val rDots = StudioDotMatrixView(
                    context,
                    dotPitchSp = if (compact) 4.4f else 5.0f,
                    dotColor = cupInk,
                    alignStart = true,
                ).apply {
                    value = estimate.remainingCupsDisplay
                    tag = "$tagPrefix/cups-dots"
                    contentDescription = cupsCd
                }
                rightDots = rDots
                rightMainGroup.addView(rDots, LinearLayout.LayoutParams(-2, -2))
                rightMainGroup.addView(rUnit, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(5) })
            } else {
                val rNum = classicMetricNumber(context, style, estimate.remainingCupsDisplay, cupInk, "$tagPrefix/cups/number").apply {
                    contentDescription = cupsCd
                }
                rightMainGroup.addView(rNum, LinearLayout.LayoutParams(-2, -2))
                rightMainGroup.addView(rUnit, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(5) })
            }

            rightTotalFullText = context.getString(R.string.bean_detail_total_cups_suffix, estimate.totalCups)
            rightTotalCompactText = context.getString(R.string.bean_detail_total_cups_suffix_compact, estimate.totalCups)
            val rTotal = secondaryInlineText(context, style, rightTotalFullText, "$tagPrefix/cups-total")
            rightTotalView = rTotal
            val rRow = DualMetricValueRow(context, style, rightMainGroup, rTotal)
            rightMetricRow = rRow
            rightColumn = style.column("$tagPrefix/cups-col").apply {
                addView(rightEyebrow, LinearLayout.LayoutParams(-1, -2))
                addView(rRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
            }
        }

        val preferredPitchSp = if (compact) 4.4f else 5.0f
        val topDashboard = object : LinearLayout(context) {
            private val dividerWidthPx = style.dp(1).coerceAtLeast(1)
            private val colInnerGapPx = style.dp(if (compact) 10 else 16)
            private val unitGapPx = style.dp(5)
            private val suffixGapPx = style.dp(6)

            init {
                orientation = HORIZONTAL
                gravity = Gravity.TOP
                isBaselineAligned = false
                tag = "$tagPrefix/dual-dashboard"
                if (rightColumn != null) {
                    leftColumn.setPaddingRelative(0, 0, colInnerGapPx, 0)
                    rightColumn.setPaddingRelative(colInnerGapPx, 0, 0, 0)
                    addView(leftColumn, LayoutParams(0, -2, 1f))
                    addView(
                        View(context).apply { setBackgroundColor(dividerColor) },
                        LayoutParams(dividerWidthPx, -1).apply {
                            topMargin = style.dp(4)
                            bottomMargin = style.dp(4)
                        },
                    )
                    addView(rightColumn, LayoutParams(0, -2, 1f))
                } else {
                    addView(leftColumn, LayoutParams(-1, -2))
                }
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                val totalAvail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                if (bounded && totalAvail > 0) {
                    val colContentW = if (rightColumn != null) {
                        ((totalAvail - dividerWidthPx) / 2 - colInnerGapPx).coerceAtLeast(1)
                    } else {
                        totalAvail
                    }
                    // Synchronize dot pitch across left and right dot matrices so both always share
                    // the exact same dot size, height, and 0px baseline delta.
                    if (leftDots != null) {
                        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                        leftUnitView.measure(free, free)
                        val leftCap = (colContentW - leftUnitView.measuredWidth - unitGapPx).coerceAtLeast(1)
                        val leftScale = (leftCap / leftDots.naturalWidthPx(preferredPitchSp).coerceAtLeast(1f)).coerceAtMost(1f)
                        var sharedScale = leftScale
                        val rDots = rightDots
                        val rUnit = rightUnitView
                        if (rDots != null && rUnit != null) {
                            rUnit.measure(free, free)
                            val rightCap = (colContentW - rUnit.measuredWidth - unitGapPx).coerceAtLeast(1)
                            val rightScale = (rightCap / rDots.naturalWidthPx(preferredPitchSp).coerceAtLeast(1f)).coerceAtMost(1f)
                            sharedScale = minOf(sharedScale, rightScale)
                        }
                        val syncedPitch = (preferredPitchSp * sharedScale).coerceIn(2.6f, preferredPitchSp)
                        leftDots.setDotPitchSp(syncedPitch)
                        rDots?.setDotPitchSp(syncedPitch)
                    }
                    // Pick full "/ 共 13 杯" when it fits inline; fall back to compact "/ 13 杯" on narrow columns.
                    val rTotal = rightTotalView
                    val rRow = rightMetricRow
                    if (rTotal != null && rRow != null && rightTotalFullText != rightTotalCompactText) {
                        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                        rTotal.text = rightTotalFullText
                        rTotal.measure(free, free)
                        val mainW = rRow.measureMainWidth()
                        if (mainW + suffixGapPx + rTotal.measuredWidth > colContentW) {
                            rTotal.text = rightTotalCompactText
                        }
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        card.addView(topDashboard, LinearLayout.LayoutParams(-1, -2))

        // Middle 6dp rounded progress bar
        val ratio = estimate?.remainingRatio ?: if (effectiveTotalMg > 0L) {
            batch.balanceMg.toDouble() / effectiveTotalMg.toDouble()
        } else null
        val progressWrap = style.row("$tagPrefix/ratio").apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val trackColor = BeanDetailBentoTokens.progressTrack(style, dark)
        if (ratio != null) {
            progressWrap.addView(
                ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progress = (ratio.coerceIn(0.0, 1.0) * max).roundToInt()
                    fun barTrack(color: Int) = GradientDrawable().apply {
                        setColor(color)
                        cornerRadius = style.dp(999).toFloat()
                    }
                    progressDrawable = LayerDrawable(
                        arrayOf(
                            barTrack(trackColor),
                            ScaleDrawable(barTrack(style.primary), Gravity.START, 1f, -1f),
                        ),
                    ).apply {
                        setId(0, android.R.id.background)
                        setId(1, android.R.id.progress)
                    }
                    setPadding(0, 0, 0, 0)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(-1, style.dp(BeanDetailBentoTokens.PROGRESS_HEIGHT_DP)),
            )
            card.addView(progressWrap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(14) })
        }

        // Bottom left/right metadata footer
        val consumedMg = estimate?.consumedMg ?: (effectiveTotalMg - batch.balanceMg).coerceAtLeast(0L)
        val percentText = ratio?.let {
            NumberFormat.getPercentInstance(context.resources.configuration.locales[0]).format(it)
        } ?: "—"
        val footerLeftText = context.getString(
            R.string.bean_detail_stock_footer_left,
            percentText,
            BeanQuantity.formatGrams(consumedMg),
        )
        val footerLeft = footerMetaText(context, style, footerLeftText, "$tagPrefix/ratio-value").apply {
            contentDescription = "${context.getString(R.string.batch_remaining_ratio)} $percentText · " +
                context.getString(R.string.batch_consumed_weight, BeanQuantity.formatGrams(consumedMg))
        }
        val footerRight = estimate?.let { est ->
            footerMetaText(
                context,
                style,
                context.getString(R.string.bean_detail_stock_footer_basis, BeanQuantity.formatGrams(est.doseMg)),
                "$tagPrefix/cup-basis",
            )
        }
        val footerRow = object : LinearLayout(context) {
            private val gapPx = style.dp(12)
            init {
                tag = "$tagPrefix/stock-footer"
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(footerLeft, LayoutParams(-2, -2))
                footerRight?.let { addView(it, LayoutParams(-2, -2)) }
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val r = footerRight
                if (r == null) {
                    orientation = HORIZONTAL
                    (footerLeft.layoutParams as LayoutParams).apply { width = -1; weight = 0f }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }
                val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                val avail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                footerLeft.measure(free, free)
                r.measure(free, free)
                val inline = !bounded || footerLeft.measuredWidth + gapPx + r.measuredWidth <= avail
                orientation = if (inline) HORIZONTAL else VERTICAL
                (footerLeft.layoutParams as LayoutParams).apply {
                    width = if (inline) 0 else -1
                    weight = if (inline) 1f else 0f
                    marginEnd = if (inline) gapPx else 0
                }
                (r.layoutParams as LayoutParams).apply {
                    width = if (inline) -2 else -1
                    weight = 0f
                    topMargin = if (inline) 0 else style.dp(4)
                }
                r.gravity = if (inline) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        card.addView(footerRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) })

        return card
    }

    /**
     * Card 2: Unified Freshness Timeline + 3-equal-column Dates Card.
     * - Hides top timeline and horizontal divider when no timeline is configured.
     * - Never duplicates phase text inside the 3 date cells, keeping all 3 columns bottom-aligned.
     */
    fun buildFreshnessDatesCard(
        context: Context,
        style: TaskProductVisualStyle,
        pageBackgrounds: AppBackgroundStore?,
        purchasedOn: LocalDate?,
        effectiveRoastedOn: LocalDate?,
        effectiveOpenedOn: LocalDate?,
        beanMeta: BeanMetadataStore.Metadata,
        phaseInfo: BeanMetadataStore.BeanPhaseInfo?,
        cardTag: String,
        datesTag: String,
        dateItemTagPrefix: String,
        useParentPhotoProtection: Boolean = false,
        onEditRoastedOn: (() -> Unit)? = null,
        onEditOpenedOn: (() -> Unit)? = null,
    ): LinearLayout {
        val dark = BeanDetailBentoTokens.isDark(context)
        val dividerColor = BeanDetailBentoTokens.innerDivider(style, dark)
        val spec = BeanFreshnessDatesModel.build(
            purchasedOn = purchasedOn,
            effectiveRoastedOn = effectiveRoastedOn,
            effectiveOpenedOn = effectiveOpenedOn,
            beanMeta = beanMeta,
            phaseInfo = phaseInfo,
        )
        val card = style.column(cardTag)
        BeanDetailBentoTokens.applyBentoCardSurface(card, style, pageBackgrounds, useParentPhotoProtection)

        if (spec.showTimeline && effectiveRoastedOn != null && phaseInfo != null) {
            card.addView(
                BeanPhaseTimelineView(context, style, effectiveRoastedOn, phaseInfo),
                LinearLayout.LayoutParams(-1, -2),
            )
            card.addView(
                View(context).apply { setBackgroundColor(dividerColor) },
                LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply {
                    topMargin = style.dp(14)
                    bottomMargin = style.dp(14)
                },
            )
        } else if (spec.daysSinceRoastFallback != null) {
            val days = spec.daysSinceRoastFallback
            val roastDayLabel = if (days == 0) {
                context.getString(R.string.bean_detail_roast_day_today)
            } else {
                context.getString(R.string.bean_detail_roast_day_n, days)
            }
            card.addView(
                TextView(context).apply {
                    tag = "$cardTag/roast-days"
                    text = roastDayLabel
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = TaskTypography.face(context, 500)
                    setTextColor(style.muted)
                    includeFontPadding = false
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) },
            )
        }

        val cells = spec.dates.map { cell ->
            val valueText = cell.date?.toString() ?: context.getString(R.string.beans_not_set)
            val isUnset = cell.date == null
            val col = style.column("$dateItemTagPrefix/${cell.index}").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(48)
                val clickAction = when (cell.index) {
                    1 -> onEditRoastedOn
                    2 -> onEditOpenedOn
                    else -> null
                }
                if (clickAction != null) {
                    isClickable = true
                    isFocusable = true
                    style.clickable(this)
                    setOnClickListener { clickAction() }
                    contentDescription = if (cell.index == 2 && isUnset) {
                        "${context.getString(cell.labelRes)} ${context.getString(R.string.beans_not_set)} · ${context.getString(R.string.beans_opened_today)}"
                    } else {
                        "${context.getString(cell.labelRes)} $valueText"
                    }
                }
            }
            val labelView = TextView(context).apply {
                tag = "$dateItemTagPrefix/${cell.index}/label"
                text = context.getString(cell.labelRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = TaskTypography.face(context, 400)
                setTextColor(style.muted)
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val valueView = TextView(context).apply {
                tag = "$dateItemTagPrefix/${cell.index}/value"
                text = valueText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = TaskTypography.face(context, 500)
                setTextColor(if (isUnset) style.muted else style.ink)
                includeFontPadding = false
                fontFeatureSettings = "tnum"
                maxLines = 1
            }
            col.addView(labelView, LinearLayout.LayoutParams(-1, -2))
            col.addView(valueView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
            col
        }

        val datesGrid = object : LinearLayout(context) {
            private val colGapPx = style.dp(10)
            init {
                tag = datesTag
                orientation = HORIZONTAL
                isBaselineAligned = false
                cells.forEach { addView(it, LayoutParams(0, -2, 1f)) }
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                val avail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
                val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                val maxColW = cells.maxOf { cell ->
                    cell.measure(free, free)
                    cell.measuredWidth
                }
                val fitsThreeCols = !bounded || maxColW * 3 + colGapPx * 2 <= avail
                orientation = if (fitsThreeCols) HORIZONTAL else VERTICAL
                cells.forEachIndexed { idx, cell ->
                    val lp = cell.layoutParams as LayoutParams
                    if (fitsThreeCols) {
                        lp.width = 0
                        lp.height = -2
                        lp.weight = 1f
                        lp.marginStart = if (idx > 0) colGapPx else 0
                        lp.topMargin = 0
                    } else {
                        lp.width = -1
                        lp.height = -2
                        lp.weight = 0f
                        lp.marginStart = 0
                        lp.topMargin = if (idx > 0) style.dp(8) else 0
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        card.addView(datesGrid, LinearLayout.LayoutParams(-1, -2))
        return card
    }

    private fun eyebrowText(context: Context, style: TaskProductVisualStyle, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = TaskTypography.face(context, 500)
            setTextColor(style.muted)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = style.sp(18).roundToInt()
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun classicMetricNumber(
        context: Context,
        style: TaskProductVisualStyle,
        text: String,
        color: Int,
        tag: String,
    ): TextView = TextView(context).apply {
        this.tag = tag
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
        typeface = TaskTypography.face(context, 700)
        setTextColor(color)
        includeFontPadding = false
        fontFeatureSettings = "tnum"
        maxLines = 1
    }

    private fun unitText(
        context: Context,
        style: TaskProductVisualStyle,
        text: String,
        color: Int,
        tag: String?,
    ): TextView = TextView(context).apply {
        this.tag = tag
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        typeface = TaskTypography.face(context, 550)
        setTextColor(color)
        includeFontPadding = false
        maxLines = 1
    }

    private fun secondaryInlineText(
        context: Context,
        style: TaskProductVisualStyle,
        text: String,
        tag: String?,
    ): TextView = TextView(context).apply {
        this.tag = tag
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = TaskTypography.face(context, 400)
        setTextColor(style.muted)
        includeFontPadding = false
        fontFeatureSettings = "tnum"
        maxLines = 1
    }

    private fun footerMetaText(
        context: Context,
        style: TaskProductVisualStyle,
        text: String,
        tag: String,
    ): TextView = TextView(context).apply {
        this.tag = tag
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = TaskTypography.face(context, 400)
        setTextColor(style.muted)
        includeFontPadding = false
        fontFeatureSettings = "tnum"
    }
}

/**
 * Pure-JVM layout policy for [DualMetricValueRow].
 * Keeps outer `baselineAligned = false` in BOTH Studio and Classic modes so nested horizontal
 * `LinearLayout` children (whose `getBaseline()` defaults to `-1`) never conflict and float
 * the denominator suffix to the top of the row; uses `Gravity.BOTTOM` + optical bottom margin
 * when inline, and clean vertical stacking when narrow.
 */
internal object DualMetricRowLayoutPolicy {
    data class Spec(
        val inline: Boolean,
        val baselineAligned: Boolean,
        val gravity: Int,
        val suffixMarginStartDp: Int,
        val suffixTopMarginDp: Int,
        val suffixBottomMarginDp: Int,
    )

    fun resolve(studio: Boolean, inline: Boolean): Spec = if (inline) {
        Spec(
            inline = true,
            baselineAligned = false,
            gravity = Gravity.BOTTOM,
            suffixMarginStartDp = 6,
            suffixTopMarginDp = 0,
            suffixBottomMarginDp = if (studio) 1 else 3,
        )
    } else {
        Spec(
            inline = false,
            baselineAligned = false,
            gravity = Gravity.START,
            suffixMarginStartDp = 0,
            suffixTopMarginDp = 4,
            suffixBottomMarginDp = 0,
        )
    }
}

/**
 * Places [mainGroup] (dot-matrix/number + unit) and [totalSuffix] ("/ 250 g" or "/ 共 13 杯")
 * on the same bottom line when space permits, and stacks [totalSuffix] cleanly underneath
 * on narrow viewports so large numbers never clip or squeeze the main display.
 */
internal class DualMetricValueRow(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val mainGroup: View,
    private val totalSuffix: View,
) : LinearLayout(context) {
    private val inlineGapPx = style.dp(6)

    init {
        val initial = DualMetricRowLayoutPolicy.resolve(style.studio, inline = true)
        orientation = HORIZONTAL
        gravity = initial.gravity
        isBaselineAligned = initial.baselineAligned
        addView(mainGroup, LayoutParams(-2, -2))
        addView(totalSuffix, LayoutParams(-2, -2))
    }

    fun measureMainWidth(): Int {
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        mainGroup.measure(free, free)
        return mainGroup.measuredWidth
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        val avail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        mainGroup.measure(free, free)
        totalSuffix.measure(free, free)
        val inline = !bounded || mainGroup.measuredWidth + inlineGapPx + totalSuffix.measuredWidth <= avail
        val spec = DualMetricRowLayoutPolicy.resolve(style.studio, inline)
        orientation = if (spec.inline) HORIZONTAL else VERTICAL
        isBaselineAligned = spec.baselineAligned
        gravity = spec.gravity
        (totalSuffix.layoutParams as LayoutParams).apply {
            marginStart = style.dp(spec.suffixMarginStartDp)
            topMargin = style.dp(spec.suffixTopMarginDp)
            bottomMargin = style.dp(spec.suffixBottomMarginDp)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
