package io.openhoyi.mobile

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Both choices remain readable inside one track; changing state never triggers another callback. */
internal class CurveEditorSegments(context: Context, private val style: TaskProductVisualStyle,
    first: String, second: String) : FrameLayout(context) {
    private val dark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    private var selectedColors = listOf(style.primary, style.primary)
    private var selectedInk = style.onAccent
    private var selectedStroke: Int? = null
    private val trackRadius = if (style.studio) 999 else 8
    private val thumbRadius = if (style.studio) 999 else 7
    private val vInset = style.dp(if (style.studio) 5 else 7)
    private val thumbPad = style.dp(if (style.studio) 3 else 2)
    private val thumb = View(context).apply { background = style.shape(style.primary, false, thumbRadius) }
    private val row = LinearLayout(context).apply { isBaselineAligned = false }
    private val choices = List(2) { index -> style.text(if (index == 0) first else second, TaskProductVisualStyle.action).apply {
        gravity = Gravity.CENTER; minimumHeight = style.dp(48); minimumWidth = style.dp(48)
        if (style.studio) {
            StudioCapsuleGeometry.applyTo(this, heightDp = 36f, verticalPaddingDp = 6, baseTextMarginDp = 10f)
        } else {
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
        }
        OpticalTextCentering.refineExistingPillPadding(this, Gravity.CENTER)
        isClickable = true; isFocusable = true
        setOnClickListener { if (this@CurveEditorSegments.isEnabled && selected != (index == 1)) { select(index == 1, true); onSelected(index == 1) } }
    } }
    private var selected = false
    private var laidOutDirection = -1
    var onSelected: (Boolean) -> Unit = {}
    init {
        minimumWidth = style.dp(96)
        val trackColor = when {
            style.studio && dark -> 0xFF101012.toInt()
            style.studio -> 0xFFEBEBE7.toInt()
            else -> style.disabled
        }
        background = android.graphics.drawable.InsetDrawable(
            style.shape(trackColor, outline = true, radius = trackRadius),
            0, vInset, 0, vInset,
        )
        // InsetDrawable padding is decorative; it must not add another inset to the 48dp touch row.
        setPadding(0, 0, 0, 0)
        addView(thumb, LayoutParams(0, 0))
        choices.forEach { row.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        addView(row, LayoutParams(-1, -2))
        select(false)
    }
    val checked get() = selected
    val text get() = choices[if (selected) 1 else 0].text
    fun selectFromUser(value: Boolean) { choices[if (value) 1 else 0].performClick() }
    fun setSelectionVisible(known: Boolean) {
        thumb.visibility = if (known) View.VISIBLE else View.INVISIBLE
        choices.forEachIndexed { index, choice ->
            choice.isSelected = known && selected == (index == 1)
            choice.setTextColor(if (choice.isSelected) selectedInk else if (style.studio) style.muted else style.ink)
        }
    }
    fun colors(first: Int, second: Int, ink: Int = Color.WHITE, stroke: Int? = null) {
        if (selectedColors[0] == first && selectedColors[1] == second && selectedInk == ink && selectedStroke == stroke) return
        selectedColors = listOf(first, second)
        selectedInk = ink
        selectedStroke = stroke
        paintThumb()
        choices.forEach { it.setTextColor(if (it.isSelected) selectedInk else if (style.studio) style.muted else style.ink) }
    }
    private fun paintThumb() {
        thumb.background = style.shape(selectedColors[if (selected) 1 else 0], false, thumbRadius).apply {
            selectedStroke?.let { setStroke(style.dp(1), it) }
        }
    }
    /** Compact visual type, not compact touch targets. */
    fun compact() {
        choices.forEach { label ->
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            if (android.os.Build.VERSION.SDK_INT >= 28) label.setLineHeight(AppTextUnits.pixels(resources, 17f).toInt())
            label.setSingleLine(true)
            if (style.studio) {
                StudioCapsuleGeometry.applyTo(label, heightDp = 34f, verticalPaddingDp = 2, baseTextMarginDp = 6f)
            } else {
                label.setPadding(style.dp(5), style.dp(2), style.dp(5), style.dp(2))
            }
            OpticalTextCentering.refineExistingPillPadding(label, Gravity.CENTER)
        }
    }
    fun requiredWidth(): Int = choices.maxOf { label ->
        maxOf(style.dp(48), kotlin.math.ceil(android.text.Layout.getDesiredWidth(label.text, label.paint).toDouble()).toInt() + label.compoundPaddingLeft + label.compoundPaddingRight)
    } * 2 + paddingLeft + paddingRight
    fun labels(first: String, second: String) {
        if (choices[0].text.toString() != first) choices[0].text = first
        if (choices[1].text.toString() != second) choices[1].text = second
    }
    override fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        super.setEnabled(enabled)
        choices.forEach { it.isEnabled = enabled; it.isClickable = enabled }
        alpha = if (enabled) 1f else .45f
    }
    fun select(value: Boolean, animate: Boolean = false) {
        if (selected == value && !animate && thumb.isLaidOut) return
        selected = value
        paintThumb()
        choices.forEachIndexed { index, label ->
            label.isSelected = value == (index == 1)
            label.setTextColor(if (label.isSelected) selectedInk else if (style.studio) style.muted else style.ink)
            label.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.RadioButton"; info.isCheckable = true; info.isChecked = host.isSelected
                }
            }
        }
        val thumbW = ((width - thumbPad * 2) / 2f).coerceAtLeast(0f)
        val x = if (value xor (layoutDirection == LAYOUT_DIRECTION_RTL)) thumbW else 0f
        thumb.animate().cancel()
        if (animate && isLaidOut) thumb.animate().translationX(x).setDuration(170).setInterpolator(DecelerateInterpolator(2f)).start()
        else thumb.translationX = x
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val thumbTop = vInset + thumbPad
        val thumbBottom = (height - vInset - thumbPad).coerceAtLeast(thumbTop + style.dp(24))
        val thumbW = ((width - thumbPad * 2) / 2).coerceAtLeast(1)
        thumb.layout(thumbPad, thumbTop, thumbPad + thumbW, thumbBottom)
        if (changed || laidOutDirection != layoutDirection) {
            thumb.animate().cancel()
            thumb.translationX = if (selected xor (layoutDirection == LAYOUT_DIRECTION_RTL)) thumbW.toFloat() else 0f
        }
        laidOutDirection = layoutDirection
    }
}
