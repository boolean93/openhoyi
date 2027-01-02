package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Scheme A · Home water-tank 2-row precision card with 14-segment vertical grid gauge:
 * - Top row (tappable -> opens WaterTankDetailDialog): 15dp water drop + `水箱` label | honest readout + 12dp `›`
 * - Bottom row: 14-segment `WaterTankSegmentGaugeView` + right 30dp capsule (`加满` / `已加满` / `已加满？` / 5s `已加满 · 撤销`)
 *   with >= 48x48dp TouchDelegate.
 * - Strictly `View.GONE` (0dp) when plumbed or disabled.
 */
internal class WaterTankHomeBar(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val compactLandscape: Boolean,
    private val portrait: Boolean,
    private val onOpenDetail: () -> Unit,
    private val onRefill: () -> Unit,
    private val onUndo: () -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val palette = WaterTankPalette(context, style)
    private val studio = style.studio

    private val dropDrawable = WaterDropIconDrawable(density, style.muted, sizeDp = 15f)
    private val chevronDrawable = WaterTankChevronDrawable(density, style.muted, sizeDp = 12f)
    private val cardBg = GradientDrawable()

    private val topHeaderRow: LinearLayout
    private val dropIcon: ImageView
    private val labelView: TextView
    private val readoutView: TextView
    private val chevronIcon: ImageView
    private val bottomRow: LinearLayout
    private val gaugeView: WaterTankSegmentGaugeView
    private val actionButton: Button

    private var wallpaperPhoto = false
    private var lastDisplay: WaterTankDisplayState? = null
    private var renderedSignature: String = ""

    private val cornerRadiusDp: Int
        get() = when {
            studio && compactLandscape -> 12
            studio && !portrait -> 20
            studio && portrait -> 16
            else -> 12
        }

    init {
        tag = "product/home/water-tank-bar"
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        clipChildren = false
        clipToPadding = false
        visibility = View.GONE

        val hPad = dp(if (compactLandscape) 12 else if (studio) 16 else 14)
        val vPad = dp(if (compactLandscape) 6 else if (studio) 12 else 10)
        setPadding(hPad, vPad, hPad, vPad)

        cardBg.cornerRadius = dp(cornerRadiusDp).toFloat()
        cardBg.setStroke(dp(1).coerceAtLeast(1), style.border)
        applySurfaceColor()
        background = cardBg
        keepOwnBackdropTreatment()

        (context.applicationContext as? MobileApplication)?.pageBackgrounds?.let { backgrounds ->
            observeActiveWallpaper(backgrounds) { photo ->
                wallpaperPhoto = photo
                applySurfaceColor()
            }
        }

        // Top row: [drop icon + 水箱]  <flex>  [readout + ›] (entire row opens detail sheet)
        topHeaderRow = LinearLayout(context).apply {
            tag = "product/home/water-tank-detail-trigger"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.water_tank_cd_open_detail)
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { onOpenDetail() }
        }

        dropIcon = ImageView(context).apply {
            setImageDrawable(dropDrawable)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        topHeaderRow.addView(dropIcon, LayoutParams(dp(15), dp(15)).apply {
            marginEnd = dp(6)
        })

        labelView = style.text(
            context.getString(R.string.water_tank_label),
            if (compactLandscape) TaskProductVisualStyle.Type(12, 500, 16)
            else TaskProductVisualStyle.Type(14, 500, 20),
            "product/home/water-tank-label",
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
        }
        topHeaderRow.addView(labelView, LayoutParams(-2, -2).apply {
            marginEnd = dp(8)
        })

        readoutView = style.text(
            "",
            if (compactLandscape) TaskProductVisualStyle.Type(12, 550, 16)
            else TaskProductVisualStyle.Type(13, 550, 18),
            "product/home/water-tank-readout",
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topHeaderRow.addView(readoutView, LayoutParams(0, -2, 1f))

        chevronIcon = ImageView(context).apply {
            setImageDrawable(chevronDrawable)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        topHeaderRow.addView(chevronIcon, LayoutParams(dp(12), dp(12)).apply {
            marginStart = dp(4)
        })

        addView(topHeaderRow, LayoutParams(-1, -2))

        // Bottom row: [14-segment precision grid gauge] + [30dp capsule button]
        bottomRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            clipToPadding = false
        }

        val gaugeHeightDp = if (compactLandscape) 12f else 16f
        gaugeView = WaterTankSegmentGaugeView(context, barHeightDp = gaugeHeightDp).apply {
            tag = "product/home/water-tank-gauge"
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.water_tank_cd_open_detail)
            setOnClickListener { onOpenDetail() }
        }
        bottomRow.addView(gaugeView, LayoutParams(0, dp(gaugeHeightDp.toInt() + 4), 1f).apply {
            marginEnd = dp(if (compactLandscape) 8 else 10)
        })

        val pillH = dp(if (compactLandscape) 26 else 30)
        actionButton = Button(context).apply {
            tag = "product/home/water-tank-action"
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            style.apply(this, TaskProductVisualStyle.Type(if (compactLandscape) 12 else 13, 550, 16))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            minHeight = pillH
            minimumHeight = pillH
            setPaddingRelative(dp(if (compactLandscape) 10 else 12), 0, dp(if (compactLandscape) 10 else 12), 0)
            setOnClickListener {
                if (lastDisplay?.undoActive == true) onUndo() else onRefill()
            }
        }
        bottomRow.addView(actionButton, LayoutParams(-2, pillH))
        installExpandedTouchDelegate(bottomRow, actionButton, minTouchDp = 48)

        addView(bottomRow, LayoutParams(-1, -2).apply {
            topMargin = dp(if (compactLandscape) 6 else 10)
        })
    }

    private fun applySurfaceColor() {
        val fill = if (wallpaperPhoto) wallpaperTint(style.surface, 224) else style.surface
        cardBg.setColor(fill)
        invalidate()
    }

    private fun isNarrowWidth(): Boolean {
        val widthDp = if (width > 0) (width / density).toInt() else resources.configuration.screenWidthDp
        return widthDp < 380
    }

    fun render(display: WaterTankDisplayState?): Boolean {
        lastDisplay = display
        val visibleNow = display != null && display.visibleOnHome
        if (!visibleNow) {
            if (visibility != View.GONE) visibility = View.GONE
            renderedSignature = ""
            return false
        }
        if (visibility != View.VISIBLE) visibility = View.VISIBLE

        val d = display!!
        val narrow = isNarrowWidth()
        val rec = d.record
        val sig = listOf(
            d.visualState.name,
            rec.remainingTenthsMl,
            rec.capacityMl,
            rec.calibrated,
            rec.refillPromptPending,
            d.connected,
            d.undoActive,
            narrow,
            compactLandscape,
        ).joinToString("|")
        if (sig == renderedSignature) return true
        renderedSignature = sig

        val state = d.visualState
        val isLow = state == WaterTankVisualState.LOW || state == WaterTankVisualState.TAIL_WATER_C16
        val isEmpty = state == WaterTankVisualState.EMPTY
        val isUncalibrated = state == WaterTankVisualState.UNCALIBRATED

        val iconTint = when {
            isEmpty -> palette.emptyRed
            isLow -> palette.lowAmber
            else -> style.muted
        }
        dropDrawable.tintColor = iconTint
        chevronDrawable.tintColor = style.muted

        val litColor = when {
            isEmpty -> palette.emptyRed
            isLow -> palette.lowAmber
            else -> palette.normalFill
        }
        val unlitColor = when {
            isEmpty -> palette.emptyRedTrackTint
            else -> palette.normalTrack
        }
        val litCount = WaterTankSegmentGaugePolicy.targetLitSegments(state, rec.fillFraction)
        gaugeView.render(
            litSegments = litCount,
            litColor = litColor,
            unlitColor = unlitColor,
            dashedEmpty = isUncalibrated,
            dashedStrokeColor = palette.dashedTrackStroke,
            emptyRedSlots = isEmpty,
            emptyRedStrokeColor = palette.emptyRedSlotStroke,
            animate = true,
        )

        val baseReadout = when (state) {
            WaterTankVisualState.UNCALIBRATED -> context.getString(R.string.water_tank_state_uncalibrated)
            WaterTankVisualState.EMPTY -> context.getString(R.string.water_tank_state_empty)
            WaterTankVisualState.TAIL_WATER_C16 -> context.getString(R.string.water_tank_state_tail_water)
            WaterTankVisualState.LOW -> {
                val vol = WaterTankFormatter.formatHonestVolume(rec.remainingTenthsMl)
                if (narrow) context.getString(R.string.water_tank_state_low_narrow, vol)
                else context.getString(R.string.water_tank_state_low, vol)
            }
            WaterTankVisualState.NORMAL -> {
                val vol = WaterTankFormatter.formatHonestVolume(rec.remainingTenthsMl)
                context.getString(R.string.water_tank_state_approx, vol)
            }
            WaterTankVisualState.HIDDEN -> ""
        }
        val displayReadout = if (d.isOfflineEstimate && !isUncalibrated && !narrow) {
            context.getString(R.string.water_tank_state_offline_suffix, baseReadout)
        } else {
            baseReadout
        }
        readoutView.text = displayReadout
        readoutView.setTextColor(
            when {
                isEmpty -> palette.emptyRed
                isLow -> palette.lowAmber
                isUncalibrated -> style.muted
                else -> style.ink
            },
        )

        val contentAlpha = if (d.isOfflineEstimate) 0.56f else 1f
        topHeaderRow.alpha = contentAlpha
        gaugeView.alpha = contentAlpha

        // Right micro-capsule button (v2: unified 加满 / 已加满 / 已加满？ / 5s 已加满 · 撤销)
        val pillRadius = dp(999).toFloat()
        val (btnLabel, btnFill, btnStroke, btnInk) = when {
            d.undoActive -> Quad4(
                context.getString(R.string.water_tank_action_undo),
                palette.undoPillFill,
                palette.undoPillStroke,
                style.ink,
            )
            rec.refillPromptPending -> Quad4(
                context.getString(R.string.water_tank_action_refill_prompt),
                palette.lowAmberSoftFill,
                palette.lowAmberStroke,
                palette.lowAmber,
            )
            isUncalibrated || isEmpty -> Quad4(
                context.getString(R.string.water_tank_action_filled),
                palette.primaryPillFill,
                0,
                palette.primaryPillText,
            )
            else -> Quad4(
                context.getString(R.string.water_tank_action_refill),
                palette.secondaryPillFill,
                palette.secondaryPillStroke,
                style.ink,
            )
        }
        actionButton.text = btnLabel
        actionButton.setTextColor(btnInk)
        val pillDrawable = GradientDrawable().apply {
            cornerRadius = pillRadius
            setColor(btnFill)
            if (btnStroke != 0) setStroke(dp(1).coerceAtLeast(1), btnStroke)
        }
        actionButton.background = RippleDrawable(
            ColorStateList.valueOf(style.selected),
            pillDrawable,
            GradientDrawable().apply {
                cornerRadius = pillRadius
                setColor(Color.WHITE)
            },
        )
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw && lastDisplay != null) {
            renderedSignature = ""
            render(lastDisplay)
        }
    }

    private data class Quad4(val label: String, val fill: Int, val stroke: Int, val ink: Int)
}

/**
 * Scheme A · Studio landscape 2×2 Bento footer container:
 * - Aligns pixel-for-pixel with the two boiler cards above via [syncBoilerAlignment].
 * - When Water Tank card is visible: equal-width (`1:1`), equal-height dual Bento cards
 *   (Left = WaterTankHomeBar, Right = 2-row Machine Mode card).
 * - When Water Tank card is hidden (plumbed / disabled): seamlessly collapses to the original
 *   single-row full-width Machine Mode card aligned to the boiler outer edges (fixing protrusion).
 */
internal class HomeStudioBentoFooter(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val compactLandscape: Boolean,
    val waterTankCard: WaterTankHomeBar,
    private val machineModes: MachineModeControls,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val modeBg = GradientDrawable()
    private val modeCard: LinearLayout
    private val modeTitle: TextView
    private var wallpaperPhoto = false
    private var dualModeActive: Boolean = false
    private var seamGapPx: Int = dp(if (compactLandscape) 12 else 20)
    private var outerInsetPx: Int = dp(if (compactLandscape) 2 else 4)

    init {
        tag = "product/home/studio-bento-footer"
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        clipChildren = false
        clipToPadding = false
        setPadding(outerInsetPx, 0, outerInsetPx, 0)

        modeBg.cornerRadius = dp(if (compactLandscape) 12 else 20).toFloat()
        modeBg.setStroke(dp(1).coerceAtLeast(1), style.border)
        applyModeSurfaceColor()

        (context.applicationContext as? MobileApplication)?.pageBackgrounds?.let { backgrounds ->
            observeActiveWallpaper(backgrounds) { photo ->
                wallpaperPhoto = photo
                applyModeSurfaceColor()
            }
        }

        modeTitle = style.text(
            context.getString(R.string.machine_mode_title),
            if (compactLandscape) TaskProductVisualStyle.Type(12, 500, 16)
            else TaskProductVisualStyle.Type(14, 500, 20),
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
        }

        modeCard = LinearLayout(context).apply {
            tag = "product/home/compact-mode-group"
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            background = modeBg
            keepOwnBackdropTreatment()
            addView(modeTitle, LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(if (compactLandscape) 8 else 12)
            })
            addView(machineModes, LayoutParams(-2, -2))
        }

        addView(waterTankCard, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(modeCard, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        applyLayoutMode(dual = false)
    }

    private fun applyModeSurfaceColor() {
        val fill = if (wallpaperPhoto) wallpaperTint(style.surface, 224) else style.surface
        modeBg.setColor(fill)
        modeCard.invalidate()
    }

    /** Called by MachineHomeView.onMeasure so left/right edges and center seam match Brew | Steam boilers. */
    fun syncBoilerAlignment(outerInsetPx: Int, seamGapPx: Int) {
        if (this.outerInsetPx != outerInsetPx || this.seamGapPx != seamGapPx) {
            this.outerInsetPx = outerInsetPx
            this.seamGapPx = seamGapPx
            setPadding(outerInsetPx, 0, outerInsetPx, 0)
            updateModeCardMargin()
        }
    }

    fun renderWaterTank(display: WaterTankDisplayState?) {
        val visible = waterTankCard.render(display)
        if (dualModeActive != visible) {
            applyLayoutMode(dual = visible)
        }
    }

    private fun updateModeCardMargin() {
        val lp = modeCard.layoutParams as LayoutParams
        val nextMargin = if (dualModeActive) seamGapPx else 0
        if (lp.marginStart != nextMargin) {
            lp.marginStart = nextMargin
            modeCard.layoutParams = lp
        }
    }

    private fun applyLayoutMode(dual: Boolean) {
        dualModeActive = dual
        machineModes.bentoFillRow = dual
        val hPad = dp(if (compactLandscape) 12 else 16)
        if (dual) {
            val vPad = dp(if (compactLandscape) 6 else 12)
            modeCard.orientation = VERTICAL
            modeCard.gravity = Gravity.CENTER_VERTICAL
            modeCard.setPadding(hPad, vPad, hPad, vPad)
            modeBg.cornerRadius = dp(if (compactLandscape) 12 else 20).toFloat()
            modeTitle.layoutParams = LayoutParams(-1, -2)
            machineModes.layoutParams = LayoutParams(-1, -2).apply {
                topMargin = dp(if (compactLandscape) 6 else 10)
            }
            (modeCard.layoutParams as LayoutParams).apply {
                width = 0
                height = LayoutParams.MATCH_PARENT
                weight = 1f
                marginStart = seamGapPx
            }
        } else {
            modeCard.orientation = HORIZONTAL
            modeCard.gravity = Gravity.CENTER_VERTICAL
            if (compactLandscape) {
                modeCard.setPadding(dp(12), dp(3), dp(10), dp(3))
                modeBg.cornerRadius = dp(12).toFloat()
            } else {
                modeCard.setPadding(dp(16), dp(8), dp(14), dp(8))
                modeBg.cornerRadius = dp(14).toFloat()
            }
            modeTitle.layoutParams = LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(if (compactLandscape) 8 else 12)
            }
            machineModes.layoutParams = LayoutParams(-2, -2)
            (modeCard.layoutParams as LayoutParams).apply {
                width = 0
                height = LayoutParams.WRAP_CONTENT
                weight = 1f
                marginStart = 0
            }
        }
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (dualModeActive && waterTankCard.visibility == View.VISIBLE &&
            MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        ) {
            val innerW = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight - seamGapPx).coerceAtLeast(0)
            val colW = innerW / 2
            val wSpec = MeasureSpec.makeMeasureSpec(colW, MeasureSpec.EXACTLY)
            val freeH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            waterTankCard.measure(wSpec, freeH)
            modeCard.measure(wSpec, freeH)
            val maxH = maxOf(waterTankCard.measuredHeight, modeCard.measuredHeight)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY))
            return
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
