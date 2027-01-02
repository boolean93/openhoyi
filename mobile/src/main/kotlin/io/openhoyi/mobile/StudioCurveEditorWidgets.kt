package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Full-pill N-way sliding-track segmented selector matching OpenHOYI Studio's Home `[变压|变流]`
 * and History `[本机记录|冲煮笔记]` control language.
 *
 * Keeps a full `48dp` touch target while drawing a sleek `38dp` pill track via [InsetDrawable],
 * preserves `translationY == 0f`, and applies [OpticalTextCentering] to every option label.
 */
internal class StudioTrackSegmentsView<T>(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val items: List<Pair<T, String>>,
    private val tagPrefix: String? = null,
    visualTrackHeightDp: Int = 38,
    touchHeightDp: Int = 48,
    cornerRadiusDp: Int? = null,
    thumbRadiusDp: Int? = null,
) : FrameLayout(context) {
    private val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val trackRadius = cornerRadiusDp ?: if (style.studio) 999 else 10
    private val thumbRadius = thumbRadiusDp ?: if (style.studio) 999 else 8
    private val touchHeightPx = style.dp(touchHeightDp.coerceAtLeast(visualTrackHeightDp))
    private val vInset = style.dp(((touchHeightDp - visualTrackHeightDp).coerceAtLeast(0)) / 2)
    private val thumbPad = style.dp(if (visualTrackHeightDp <= 32) 2 else 3)
    private val itemHorizontalPad = style.dp(if (items.size >= 5) 2 else 6)
    private val itemVerticalPad = style.dp(if (visualTrackHeightDp <= 32) 4 else 8)
    private val itemTextSp = when {
        items.size >= 5 -> 11.5f
        visualTrackHeightDp <= 32 -> 11.5f
        cornerRadiusDp != null -> 12f
        items.size >= 4 -> 12f
        else -> 12.5f
    }

    private val trackFill = when {
        style.studio && dark -> 0xFF101012.toInt()
        style.studio -> 0xFFEBEBE7.toInt()
        else -> style.disabled
    }
    private val thumbFill = when {
        style.studio && dark -> Color.WHITE
        style.studio -> 0xFF111113.toInt()
        else -> style.primary
    }
    private val selectedInk = when {
        style.studio && dark -> 0xFF0A0A0B.toInt()
        style.studio -> Color.WHITE
        else -> {
            // Classic dark primary is deep teal: pair with highest-contrast ink (preferring white over dark).
            val whiteContrast = androidx.core.graphics.ColorUtils.calculateContrast(Color.WHITE, thumbFill)
            val darkContrast = androidx.core.graphics.ColorUtils.calculateContrast(0xFF0A0A0B.toInt(), thumbFill)
            if (whiteContrast >= darkContrast) Color.WHITE else 0xFF0A0A0B.toInt()
        }
    }
    private val unselectedInk = if (style.studio) style.muted else style.ink

    private val thumb = View(context).apply {
        background = GradientDrawable().apply {
            setColor(thumbFill)
            cornerRadius = style.dp(thumbRadius).toFloat()
        }
    }
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
    }
    private val buttons: List<TextView>
    private val disabledItems = mutableSetOf<T>()
    private var selectedIndex = 0
    private var laidOutDirection = -1

    var onSelected: (T) -> Unit = {}

    init {
        val trackShape = GradientDrawable().apply {
            setColor(trackFill)
            cornerRadius = style.dp(trackRadius).toFloat()
            setStroke(style.dp(1).coerceAtLeast(1), style.border)
        }
        background = InsetDrawable(trackShape, 0, vInset, 0, vInset)
        setPadding(0, 0, 0, 0)
        keepOwnBackdropTreatment()

        addView(thumb, LayoutParams(0, 0))
        buttons = items.mapIndexed { idx, (value, label) ->
            TextView(context).apply {
                text = label
                if (tagPrefix != null) {
                    tag = "$tagPrefix-${value.toString().lowercase(java.util.Locale.ROOT)}"
                }
                isClickable = true
                isFocusable = true
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, itemTextSp)
                typeface = TaskTypography.face(context, 500)
                minHeight = touchHeightPx
                minimumHeight = touchHeightPx
                minWidth = style.dp(if (items.size >= 5) 36 else 44)
                minimumWidth = style.dp(if (items.size >= 5) 36 else 44)
                OpticalTextCentering.centerPillButton(this, itemHorizontalPad, itemVerticalPad, itemHorizontalPad, itemVerticalPad)
                setOnClickListener {
                    if (value in disabledItems || !this@StudioTrackSegmentsView.isEnabled) return@setOnClickListener
                    if (selectedIndex != idx) {
                        select(value, animate = true)
                        onSelected(value)
                    }
                }
            }.also { tv ->
                row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        addView(row, LayoutParams(-1, -2))
        refreshVisuals(animate = false)
    }

    fun select(value: T, animate: Boolean = false) {
        val idx = items.indexOfFirst { it.first == value }
        if (idx < 0) return
        val changed = idx != selectedIndex
        selectedIndex = idx
        refreshVisuals(animate = animate && changed)
    }

    fun setOptionEnabled(value: T, enabled: Boolean) {
        val changed = if (enabled) disabledItems.remove(value) else disabledItems.add(value)
        if (changed) refreshVisuals(animate = false)
    }

    private fun refreshVisuals(animate: Boolean) {
        items.forEachIndexed { idx, (value, _) ->
            val tv = buttons[idx]
            val isSelected = idx == selectedIndex
            val isDisabled = value in disabledItems || !isEnabled
            tv.isSelected = isSelected
            tv.isEnabled = !isDisabled
            tv.isClickable = !isDisabled
            tv.typeface = TaskTypography.face(context, if (isSelected) 700 else 500)
            tv.setTextColor(if (isSelected) selectedInk else unselectedInk)
            tv.alpha = if (isDisabled) 0.34f else 1f
            OpticalTextCentering.centerPillButton(tv, itemHorizontalPad, itemVerticalPad, itemHorizontalPad, itemVerticalPad)
            tv.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: android.view.accessibility.AccessibilityNodeInfo,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.RadioButton"
                    info.isCheckable = true
                    info.isChecked = isSelected
                }
            }
        }
        positionThumb(animate)
    }

    private fun positionThumb(animate: Boolean) {
        if (items.isEmpty() || width <= 0) return
        val slotW = (width - thumbPad * 2).coerceAtLeast(1) / items.size.toFloat()
        val visualIdx = if (layoutDirection == LAYOUT_DIRECTION_RTL) (items.lastIndex - selectedIndex) else selectedIndex
        val targetX = visualIdx * slotW
        thumb.animate().cancel()
        if (animate && isLaidOut) {
            thumb.animate().translationX(targetX).setDuration(170L).setInterpolator(DecelerateInterpolator(2f)).start()
        } else {
            thumb.translationX = targetX
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (items.isEmpty()) return
        val innerW = (width - thumbPad * 2).coerceAtLeast(1)
        val thumbW = (innerW / items.size.toFloat()).roundToInt()
        val thumbTop = vInset + thumbPad
        val thumbBottom = (height - vInset - thumbPad).coerceAtLeast(thumbTop + style.dp(24))
        thumb.layout(thumbPad, thumbTop, thumbPad + thumbW, thumbBottom)
        if (changed || laidOutDirection != layoutDirection) {
            positionThumb(animate = false)
        }
        laidOutDirection = layoutDirection
    }
}

/**
 * Integrated rounded hardware stepper trough matching Home's [StudioBoilerPanel] stepper (`[ − | label value | + ]`).
 *
 * Uses geometrically centered vector `MINUS` and `PLUS` icons ([StudioOpticalIconDrawable]) inside
 * rounded square keys and an optically centered tabular center slot that opens a direct numeric dialog on tap.
 */
internal class StudioIntegratedStepperView(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val compact: Boolean = false,
    centerTag: String? = null,
    minusDesc: String,
    plusDesc: String,
    private val onMinus: () -> Unit,
    private val onPlus: () -> Unit,
    private val onCenterTap: () -> Unit,
    troughHeightDp: Int? = null,
) : LinearLayout(context) {
    private val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val resolvedTroughDp = troughHeightDp ?: if (compact) 48 else 54
    private val outerPad = style.dp(4)
    private val keyHeight = style.dp((resolvedTroughDp - 8).coerceAtLeast(36))
    private val keyWidth = style.dp(if (resolvedTroughDp <= 46) 40 else if (compact) 44 else 48)
    private val keyRadius = style.dp(if (compact || resolvedTroughDp <= 46) 9 else 10).toFloat()

    private val troughFill = when {
        style.studio && dark -> 0xFF101012.toInt()
        style.studio -> 0xFFEBEBE7.toInt()
        else -> style.page
    }
    private val keyFill = when {
        style.studio && dark -> 0xFF232327.toInt()
        style.studio -> Color.WHITE
        else -> style.surface
    }
    private val keyBorder = when {
        style.studio && dark -> 0x1FFFFFFF
        style.studio -> style.border
        else -> style.border
    }

    private val minusDrawable = StudioOpticalIconDrawable(
        kind = StudioOpticalIconDrawable.Kind.MINUS,
        color = style.ink,
        sizePx = style.dp(18),
        strokeWidthPx = style.dp(2).toFloat().coerceAtLeast(1.8f * resources.displayMetrics.density),
    )
    private val plusDrawable = StudioOpticalIconDrawable(
        kind = StudioOpticalIconDrawable.Kind.PLUS,
        color = style.ink,
        sizePx = style.dp(18),
        strokeWidthPx = style.dp(2).toFloat().coerceAtLeast(1.8f * resources.displayMetrics.density),
    )

    val minusBtn: ImageButton
    val plusBtn: ImageButton
    val centerSlot: LinearLayout
    private val centerLabelView: TextView
    private val centerValueView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        minimumHeight = style.dp(resolvedTroughDp)
        setPadding(outerPad, outerPad, outerPad, outerPad)
        background = GradientDrawable().apply {
            setColor(troughFill)
            cornerRadius = style.dp(if (compact || resolvedTroughDp <= 46) 12 else 14).toFloat()
            setStroke(style.dp(1).coerceAtLeast(1), style.border)
        }
        keepOwnBackdropTreatment()

        fun makeKey(drawable: StudioOpticalIconDrawable, desc: String, click: () -> Unit): ImageButton {
            val fill = GradientDrawable().apply {
                setColor(keyFill)
                cornerRadius = keyRadius
                setStroke(style.dp(1).coerceAtLeast(1), keyBorder)
            }
            val ripple = ColorStateList.valueOf(wallpaperTint(style.ink, 36))
            return ImageButton(context).apply {
                setImageDrawable(drawable)
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = desc
                background = RippleDrawable(ripple, fill, fill)
                minimumWidth = keyWidth
                minimumHeight = keyHeight
                setPadding(0, 0, 0, 0)
                setOnClickListener { click() }
            }
        }

        minusBtn = makeKey(minusDrawable, minusDesc, onMinus)
        plusBtn = makeKey(plusDrawable, plusDesc, onPlus)

        centerLabelView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11.5f else 12f)
            typeface = TaskTypography.face(context, 400)
            setTextColor(style.muted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
        }
        centerValueView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 13.5f else 14.5f)
            typeface = TaskTypography.face(context, 700)
            setTextColor(style.ink)
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            OpticalTextCentering.centerChildLabel(this, Gravity.CENTER)
        }
        centerSlot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isBaselineAligned = false
            tag = centerTag
            isClickable = true
            isFocusable = true
            minimumHeight = keyHeight
            setPadding(style.dp(6), 0, style.dp(6), 0)
            val rippleMask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = keyRadius
            }
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 24)), null, rippleMask)
            addView(centerLabelView, LayoutParams(-2, -2))
            addView(centerValueView, LayoutParams(-2, -2).apply { marginStart = style.dp(6) })
            setOnClickListener { onCenterTap() }
        }

        addView(minusBtn, LayoutParams(keyWidth, keyHeight))
        addView(centerSlot, LayoutParams(0, keyHeight, 1f).apply { marginStart = style.dp(4); marginEnd = style.dp(4) })
        addView(plusBtn, LayoutParams(keyWidth, keyHeight))
    }

    fun bind(label: String, value: String, enabled: Boolean = true) {
        centerLabelView.text = label
        centerLabelView.visibility = if (label.isEmpty()) View.GONE else View.VISIBLE
        centerValueView.text = value
        centerSlot.contentDescription = if (label.isEmpty()) value else "$label $value"
        minusBtn.isEnabled = enabled
        plusBtn.isEnabled = enabled
        centerSlot.isEnabled = enabled
        centerSlot.isClickable = enabled
        alpha = if (enabled) 1f else 0.45f
    }
}

/**
 * Braun/Studio-style 56dp unified hardware stepper trough with the 5x7 LED dot-matrix readout
 * embedded directly at optical center between the `−` and `+` keys, eliminating vertical
 * duplication while preserving direct numeric input on center tap.
 */
internal class StudioDotMatrixStepperView(
    context: Context,
    private val style: TaskProductVisualStyle,
    wideLandscape: Boolean,
    centerTag: String,
    dotsTag: String,
    minusDesc: String,
    plusDesc: String,
    private val onMinus: () -> Unit,
    private val onPlus: () -> Unit,
    private val onCenterTap: () -> Unit,
) : LinearLayout(context) {
    private val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val outerPad = style.dp(4)
    private val keySize = style.dp(48)
    private val keyRadius = style.dp(10).toFloat()

    private val troughFill = when {
        style.studio && dark -> 0xFF101012.toInt()
        style.studio -> 0xFFEBEBE7.toInt()
        else -> style.page
    }
    private val keyFill = when {
        style.studio && dark -> 0xFF232327.toInt()
        style.studio -> Color.WHITE
        else -> style.surface
    }
    private val keyBorder = when {
        style.studio && dark -> 0x1FFFFFFF
        else -> style.border
    }

    val minusBtn: ImageButton
    val plusBtn: ImageButton
    val centerSlot: LinearLayout
    val dotMatrix: StudioDotMatrixView
    val unitText: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        minimumHeight = style.dp(56)
        setPadding(outerPad, outerPad, outerPad, outerPad)
        background = GradientDrawable().apply {
            setColor(troughFill)
            cornerRadius = style.dp(14).toFloat()
            setStroke(style.dp(1).coerceAtLeast(1), style.border)
        }
        keepOwnBackdropTreatment()

        fun makeKey(kind: StudioOpticalIconDrawable.Kind, desc: String, click: () -> Unit): ImageButton {
            val fill = GradientDrawable().apply {
                setColor(keyFill)
                cornerRadius = keyRadius
                setStroke(style.dp(1).coerceAtLeast(1), keyBorder)
            }
            val drawable = StudioOpticalIconDrawable(
                kind = kind,
                color = style.ink,
                sizePx = style.dp(18),
                strokeWidthPx = style.dp(2).toFloat().coerceAtLeast(1.8f * resources.displayMetrics.density),
            )
            return ImageButton(context).apply {
                setImageDrawable(drawable)
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = desc
                background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 36)), fill, fill)
                minimumWidth = keySize
                minimumHeight = keySize
                setPadding(0, 0, 0, 0)
                setOnClickListener { click() }
            }
        }

        minusBtn = makeKey(StudioOpticalIconDrawable.Kind.MINUS, minusDesc, onMinus)
        plusBtn = makeKey(StudioOpticalIconDrawable.Kind.PLUS, plusDesc, onPlus)

        dotMatrix = StudioDotMatrixView(
            context = context,
            dotPitchSp = if (wideLandscape) 3.7f else 3.4f,
            dotColor = style.ink,
            alignStart = false,
        ).apply {
            tag = dotsTag
            value = "9.0"
        }
        unitText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = TaskTypography.face(context, 500)
            setTextColor(style.muted)
            includeFontPadding = false
            setSingleLine(true)
            setPadding(0, 0, 0, style.dp(1))
        }

        val readoutPair = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
            isBaselineAligned = false
            addView(dotMatrix, LayoutParams(-2, -2))
            addView(unitText, LayoutParams(-2, -2).apply { marginStart = style.dp(6) })
        }

        centerSlot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isBaselineAligned = false
            tag = centerTag
            isClickable = true
            isFocusable = true
            minimumHeight = keySize
            setPadding(style.dp(6), 0, style.dp(6), 0)
            val rippleMask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = keyRadius
            }
            background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 24)), null, rippleMask)
            addView(readoutPair, LayoutParams(-2, -2))
            setOnClickListener { onCenterTap() }
        }

        addView(minusBtn, LayoutParams(keySize, keySize))
        addView(centerSlot, LayoutParams(0, keySize, 1f).apply { marginStart = style.dp(4); marginEnd = style.dp(4) })
        addView(plusBtn, LayoutParams(keySize, keySize))
    }

    fun bind(
        numericValue: String,
        unit: String,
        contentDescriptionText: String,
        dotColor: Int = style.ink,
        unitColor: Int = style.muted,
        enabled: Boolean = true,
    ) {
        dotMatrix.setDotColor(dotColor)
        dotMatrix.value = numericValue
        unitText.text = unit
        unitText.setTextColor(unitColor)
        centerSlot.contentDescription = contentDescriptionText
        minusBtn.isEnabled = enabled
        plusBtn.isEnabled = enabled
        centerSlot.isEnabled = enabled
        centerSlot.isClickable = enabled
        alpha = if (enabled) 1f else 0.45f
    }
}

/**
 * Curve-Library-sibling 4-column unified Bento summary strip (`2x2` on phone, `4x1` on tablet landscape)
 * with strictly monochrome / warm-gray ink (zero green text) and optical vertical centering.
 */
internal class StudioBentoSummaryStrip(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val wideLandscape: Boolean,
    private val onTemperatureTap: () -> Unit,
    private val onTargetTap: () -> Unit,
) : LinearLayout(context) {
    private val tempLabel: TextView
    private val tempValue: TextView
    private val stagesLabel: TextView
    private val stagesValue: TextView
    private val cutLabel: TextView
    private val cutValue: TextView
    private val targetLabel: TextView
    private val targetValue: TextView

    init {
        orientation = VERTICAL
        tag = "product/form/curve-editor/bento-summary"
        background = style.shape(style.surface, outline = true, radius = if (style.studio) 16 else 12)
        keepOwnBackdropTreatment()

        fun makeCell(
            cellTag: String,
            clickable: Boolean,
            withChevron: Boolean = false,
            onClick: (() -> Unit)? = null,
        ): Triple<LinearLayout, TextView, TextView> {
            val labelTv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = TaskTypography.face(context, 400)
                setTextColor(style.muted)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
            }
            val valueTv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wideLandscape) 15f else 14f)
                typeface = TaskTypography.face(context, 700)
                setTextColor(style.ink)
                fontFeatureSettings = "tnum"
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                OpticalTextCentering.centerChildLabel(this, Gravity.START or Gravity.CENTER_VERTICAL)
            }
            val valueRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(valueTv, LayoutParams(-2, -2))
                if (withChevron) {
                    val chevron = ImageView(context).apply {
                        setImageDrawable(
                            StudioOpticalIconDrawable(
                                kind = StudioOpticalIconDrawable.Kind.CHEVRON_DOWN,
                                color = style.muted,
                                sizePx = style.dp(12),
                                strokeWidthPx = 1.6f * resources.displayMetrics.density,
                            ),
                        )
                        scaleType = ImageView.ScaleType.CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(chevron, LayoutParams(style.dp(14), style.dp(14)).apply { marginStart = style.dp(4) })
                }
            }
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                tag = cellTag
                setPadding(style.dp(14), style.dp(if (wideLandscape) 10 else 8), style.dp(14), style.dp(if (wideLandscape) 10 else 8))
                minimumHeight = style.dp(if (wideLandscape) 56 else 52)
                if (clickable && onClick != null) {
                    isClickable = true
                    isFocusable = true
                    val mask = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = style.dp(8).toFloat()
                    }
                    background = RippleDrawable(ColorStateList.valueOf(wallpaperTint(style.ink, 24)), null, mask)
                    setOnClickListener { onClick() }
                }
                addView(labelTv, LayoutParams(-1, -2))
                addView(valueRow, LayoutParams(-1, -2).apply { topMargin = style.dp(3) })
            }
            return Triple(cell, labelTv, valueTv)
        }

        fun vDiv() = View(context).apply {
            setBackgroundColor(style.border)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun hDiv() = View(context).apply {
            setBackgroundColor(style.border)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val (cTemp, lTemp, vTemp) = makeCell(
            cellTag = "product/form/curve-editor/advanced-temp",
            clickable = true,
            withChevron = true,
            onClick = onTemperatureTap,
        )
        val (cStages, lStages, vStages) = makeCell(
            cellTag = "product/form/curve-editor/bento-stages",
            clickable = false,
        )
        val (cCut, lCut, vCut) = makeCell(
            cellTag = "product/form/curve-editor/bento-cut",
            clickable = false,
        )
        val (cTarget, lTarget, vTarget) = makeCell(
            cellTag = "product/form/curve-editor/advanced-target-pill",
            clickable = true,
            onClick = onTargetTap,
        )

        tempLabel = lTemp; tempValue = vTemp
        stagesLabel = lStages; stagesValue = vStages
        cutLabel = lCut; cutValue = vCut
        targetLabel = lTarget; targetValue = vTarget

        val divPx = style.dp(1).coerceAtLeast(1)
        if (wideLandscape) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            // Cells MUST use WRAP_CONTENT height (not MATCH_PARENT) so LinearLayout.measureHorizontal()
            // never triggers allFillParent and stretches the Bento strip to the full AT_MOST height.
            row.addView(cTemp, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
            row.addView(vDiv(), LayoutParams(divPx, LayoutSpec.DIVIDER_HEIGHT_MODE))
            row.addView(cStages, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
            row.addView(vDiv(), LayoutParams(divPx, LayoutSpec.DIVIDER_HEIGHT_MODE))
            row.addView(cCut, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
            row.addView(vDiv(), LayoutParams(divPx, LayoutSpec.DIVIDER_HEIGHT_MODE))
            row.addView(cTarget, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
            addView(row, LayoutParams(-1, -2))
        } else {
            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(cTemp, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
                addView(vDiv(), LayoutParams(divPx, LayoutSpec.DIVIDER_HEIGHT_MODE))
                addView(cStages, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
            }
            val bottomRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                addView(cCut, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
                addView(vDiv(), LayoutParams(divPx, LayoutSpec.DIVIDER_HEIGHT_MODE))
                addView(cTarget, LayoutParams(0, LayoutSpec.CELL_HEIGHT_MODE, 1f))
            }
            addView(topRow, LayoutParams(-1, -2))
            addView(hDiv(), LayoutParams(-1, divPx))
            addView(bottomRow, LayoutParams(-1, -2))
        }
    }

    fun bind(
        tempTitle: String,
        tempText: String,
        stagesTitle: String,
        stagesText: String,
        cutTitle: String,
        cutText: String,
        targetTitle: String,
        targetText: String,
    ) {
        tempLabel.text = tempTitle
        tempValue.text = tempText
        stagesLabel.text = stagesTitle
        stagesValue.text = stagesText
        cutLabel.text = cutTitle
        cutValue.text = cutText
        targetLabel.text = targetTitle
        targetValue.text = targetText
    }

    internal object LayoutSpec {
        const val CELL_HEIGHT_MODE = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        const val DIVIDER_HEIGHT_MODE = android.view.ViewGroup.LayoutParams.MATCH_PARENT

        /** Android LinearLayout.measureHorizontal stretches to AT_MOST parent height iff all children are MATCH_PARENT. */
        fun triggersAllFillParent(childHeightModes: List<Int>): Boolean =
            childHeightModes.isNotEmpty() && childHeightModes.all { it == android.view.ViewGroup.LayoutParams.MATCH_PARENT }

        fun rowChildHeightModes(wideLandscape: Boolean): List<Int> =
            if (wideLandscape) {
                listOf(
                    CELL_HEIGHT_MODE, DIVIDER_HEIGHT_MODE,
                    CELL_HEIGHT_MODE, DIVIDER_HEIGHT_MODE,
                    CELL_HEIGHT_MODE, DIVIDER_HEIGHT_MODE,
                    CELL_HEIGHT_MODE,
                )
            } else {
                listOf(CELL_HEIGHT_MODE, DIVIDER_HEIGHT_MODE, CELL_HEIGHT_MODE)
            }
    }
}
