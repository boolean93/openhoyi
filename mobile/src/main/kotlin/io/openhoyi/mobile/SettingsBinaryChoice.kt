package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout

/** A small exclusive choice. Only observed state is painted as selected. */
internal class SettingsBinaryChoice(
    context: Context, private val style: TaskProductVisualStyle,
    first: CharSequence, second: CharSequence, private val request: (Boolean) -> Unit,
) : LinearLayout(context) {
    private var observed: Boolean? = null
    init {
        orientation = HORIZONTAL
        isBaselineAligned = false
        background = style.shape(style.page, radius = if (style.studio) 12 else 10)
        val pad = style.dp(if (style.studio) 3 else 2)
        setPadding(pad, pad, pad, pad)
        listOf(first, second).forEachIndexed { index, caption ->
            val choice = style.button(Button(context)).apply {
                gravity = Gravity.CENTER
                text = caption
                style.apply(this, TaskProductVisualStyle.auxiliary)
                gravity = Gravity.CENTER
                minHeight = style.dp(if (style.studio) 42 else 48); minimumHeight = minHeight
                minWidth = style.dp(if (style.studio) 72 else 64); minimumWidth = minWidth
                setPaddingRelative(style.dp(if (style.studio) 12 else 6), style.dp(4), style.dp(if (style.studio) 12 else 6), style.dp(4))
                setOnClickListener {
                    if (this@SettingsBinaryChoice.isEnabled && observed != null && observed != (index == 1))
                        request(index == 1)
                }
            }
            addView(choice, LayoutParams(-2, -2))
        }
        render()
    }
    fun present(value: Boolean?) {
        if (observed == value) return
        observed = value
        render()
    }
    override fun setEnabled(enabled: Boolean) {
        if (enabled == isEnabled) return
        super.setEnabled(enabled)
        render()
    }
    private fun render() {
        for (index in 0 until childCount) {
            (getChildAt(index) as Button).apply {
                val active = observed == (index == 1)
                isSelected = active
                isEnabled = this@SettingsBinaryChoice.isEnabled && observed != null
                if (style.studio) {
                    setTextColor(when {
                        active && isEnabled -> style.onAccent
                        active -> style.muted
                        isEnabled -> style.ink
                        else -> style.muted
                    })
                    val fill = if (active) (if (isEnabled) style.accent else style.selected) else Color.TRANSPARENT
                    background = RippleDrawable(ColorStateList.valueOf(style.selected),
                        style.shape(fill, radius = 9),
                        style.shape(Color.WHITE, radius = 9))
                } else {
                    setTextColor(if (active) style.accent else if (isEnabled) style.ink else style.muted)
                    background = RippleDrawable(ColorStateList.valueOf(style.selected),
                        style.shape(if (active) style.selected else Color.TRANSPARENT, radius = 8),
                        style.shape(Color.WHITE, radius = 8))
                }
            }
        }
    }
}
