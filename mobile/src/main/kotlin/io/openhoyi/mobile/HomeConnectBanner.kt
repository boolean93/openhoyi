package io.openhoyi.mobile

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils

/** Compact Home onboarding banner shown only for first-time users who have never connected a coffee machine. */
internal class HomeConnectBanner(
    private val style: TaskProductVisualStyle,
    onConnect: () -> Unit,
    onHelp: () -> Unit,
) : LinearLayout(style.context) {
    private val inline = resources.configuration.screenWidthDp >= 720
    private val titleView: TextView
    private val subtitleView: TextView
    val connectButton: Button
    val helpButton: Button

    init {
        tag = "product/home/connect-guide"
        orientation = if (inline) HORIZONTAL else VERTICAL
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
        background = bannerBackground()
        keepOwnBackdropTreatment()
        setPadding(style.dp(16), style.dp(10), style.dp(12), style.dp(10))
        visibility = GONE

        val textColumn = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        titleView = style.text(context.getString(R.string.coffee_guide_home_title),
            TaskProductVisualStyle.action, "product/home/connect-guide/title").apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        subtitleView = style.text(context.getString(R.string.coffee_guide_home_subtitle),
            TaskProductVisualStyle.auxiliary, "product/home/connect-guide/subtitle", secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        textColumn.addView(titleView, LayoutParams(-1, -2))
        textColumn.addView(subtitleView, LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
        addView(textColumn, if (inline) LayoutParams(0, -2, 1f) else LayoutParams(-1, -2))

        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        helpButton = Button(context).apply {
            tag = "product/home/connect-guide/help"
            text = context.getString(R.string.coffee_guide_home_help)
            style.button(this, primary = false, outline = true)
            minHeight = style.dp(44); minimumHeight = style.dp(44)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            setOnClickListener { onHelp() }
        }
        connectButton = Button(context).apply {
            tag = "product/home/connect-guide/connect"
            text = context.getString(R.string.coffee_guide_home_connect)
            style.button(this, primary = true)
            minHeight = style.dp(44); minimumHeight = style.dp(44)
            setPadding(style.dp(16), style.dp(6), style.dp(16), style.dp(6))
            setOnClickListener { onConnect() }
        }
        actions.addView(helpButton, LayoutParams(-2, -2).apply { marginEnd = style.dp(8) })
        actions.addView(connectButton, LayoutParams(-2, -2))
        addView(actions, LayoutParams(-2, -2).apply {
            if (inline) marginStart = style.dp(12) else { topMargin = style.dp(8); gravity = Gravity.END }
        })
    }

    private fun bannerBackground(): GradientDrawable {
        val fill = ColorUtils.blendARGB(style.surface, style.selected, 0.45f)
        val stroke = ColorUtils.setAlphaComponent(style.accent, 110)
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = style.dp(12).toFloat()
            setStroke(style.dp(1), stroke)
        }
    }

    fun present(visible: Boolean) {
        val next = if (visible) VISIBLE else GONE
        if (visibility != next) visibility = next
    }
}
