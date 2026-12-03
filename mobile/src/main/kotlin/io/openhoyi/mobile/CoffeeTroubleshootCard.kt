package io.openhoyi.mobile

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils

/** Reusable 3-point troubleshooting card shared by the connection wizard and Settings device panel. */
internal object CoffeeTroubleshootCard {
    fun build(
        style: TaskProductVisualStyle,
        tagPrefix: String,
        onHelp: () -> Unit,
    ): LinearLayout {
        val context = style.context
        val warningStyle = ExtractionHistoryVisualStyle(context)
        val wide = context.resources.configuration.screenWidthDp >= 720
        val card = LinearLayout(context).apply {
            tag = tagPrefix
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ColorUtils.blendARGB(style.surface, warningStyle.warningSurface, 0.55f))
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1), ColorUtils.setAlphaComponent(warningStyle.warningBorder, 180))
            }
            keepOwnBackdropTreatment()
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val title = style.text(context.getString(R.string.coffee_guide_troubleshoot_title),
            TaskProductVisualStyle.auxiliary, "$tagPrefix/title").apply {
            setTextColor(warningStyle.warningInk)
            typeface = TaskTypography.face(context, 500)
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        val help = Button(context).apply {
            tag = "$tagPrefix/help"
            text = context.getString(R.string.coffee_guide_view_help)
            style.button(this, primary = false, outline = false)
            minHeight = style.dp(40); minimumHeight = style.dp(40)
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
            setOnClickListener { onHelp() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(help, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
        card.addView(header, LinearLayout.LayoutParams(-1, -2))

        val itemsRow = LinearLayout(context).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            isBaselineAligned = false
        }
        val items = listOf(
            R.string.coffee_guide_troubleshoot_item1_title to R.string.coffee_guide_troubleshoot_item1_body,
            R.string.coffee_guide_troubleshoot_item2_title to R.string.coffee_guide_troubleshoot_item2_body,
            R.string.coffee_guide_troubleshoot_item3_title to R.string.coffee_guide_troubleshoot_item3_body,
        )
        items.forEachIndexed { index, (headId, bodyId) ->
            val itemBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = style.shape(ColorUtils.setAlphaComponent(style.page, 210), outline = true, radius = 10)
                setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
            }
            val head = style.text(context.getString(headId), TaskProductVisualStyle.auxiliary).apply {
                typeface = TaskTypography.face(context, 500)
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
            }
            val detail = style.text(context.getString(bodyId), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
            }
            itemBox.addView(head, LinearLayout.LayoutParams(-1, -2))
            itemBox.addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
            val lp = if (wide) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (index > 0) marginStart = style.dp(8)
                }
            } else {
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (index > 0) topMargin = style.dp(8)
                }
            }
            itemsRow.addView(itemBox, lp)
        }
        card.addView(itemsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        return card
    }

    /** Inline quick-fix bar shown when Bluetooth, Location, or permissions block scanning. */
    fun buildQuickFixes(
        style: TaskProductVisualStyle,
        tagPrefix: String,
        onEnableBluetooth: () -> Unit,
        onOpenLocation: () -> Unit,
        onOpenAppSettings: () -> Unit,
    ): LinearLayout {
        val context = style.context
        val bar = LinearLayout(context).apply {
            tag = tagPrefix
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.page, outline = true, radius = 10)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            visibility = View.GONE
        }
        val caption = style.text(context.getString(R.string.coffee_guide_quick_fix_hint),
            TaskProductVisualStyle.auxiliary, "$tagPrefix/caption", secondary = true).apply {
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }
        val actions = SettingsWrappingActions(context, style.dp(8))
        fun chip(labelId: Int, key: String, onClick: () -> Unit) = Button(context).apply {
            tag = "$tagPrefix/$key"
            text = context.getString(labelId)
            style.button(this, primary = false, outline = true)
            minHeight = style.dp(44); minimumHeight = style.dp(44)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            setOnClickListener { onClick() }
        }.also { actions.addView(it, LinearLayout.LayoutParams(-2, -2)) }

        chip(R.string.coffee_guide_action_enable_bluetooth, "bluetooth", onEnableBluetooth)
        chip(R.string.coffee_guide_action_open_location, "location", onOpenLocation)
        chip(R.string.coffee_guide_action_open_app_settings, "permissions", onOpenAppSettings)

        bar.addView(caption, LinearLayout.LayoutParams(-1, -2))
        bar.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
        return bar
    }
}
