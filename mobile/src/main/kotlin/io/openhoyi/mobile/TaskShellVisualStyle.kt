package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.Button

/** Local navigation/device chrome. Page typography and shared icon defaults stay independent. */
internal class TaskShellVisualStyle(private val context: Context) {
    private val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val studio = context.isStudioStyle()
    val surface = if (studio) (if (dark) 0xFF09090B.toInt() else 0xFFEFEFED.toInt()) else context.getColor(R.color.task_shell_surface)
    val ink = if (studio) (if (dark) 0xFFFFFFFF.toInt() else 0xFF111113.toInt()) else context.getColor(R.color.task_shell_ink)
    val accent = if (studio) ink else context.appColor(R.color.mobile_accent)
    val selected = if (studio) ink else context.appColor(R.color.mobile_accent_soft)
    val card = if (studio) (if (dark) 0xFF161618.toInt() else 0xFFFFFFFF.toInt()) else context.getColor(R.color.task_shell_card)
    val muted = if (studio) (if (dark) 0xFF9A9AA0.toInt() else 0xFF66666B.toInt()) else context.getColor(R.color.task_shell_muted)
    val border = if (studio) (if (dark) 0xFF222226.toInt() else 0xFFDEDEDB.toInt()) else context.getColor(R.color.task_shell_border)
    private val disabled = if (studio) (if (dark) 0xFF1C1C1F.toInt() else 0xFFE5E5E2.toInt()) else context.getColor(R.color.task_shell_disabled)
    private val disabledInk = if (studio) (if (dark) 0xFF5A5A60.toInt() else 0xFF9C9CA2.toInt()) else context.getColor(R.color.task_shell_disabled_ink)
    val solidIcons = dark
    val selectedInk = if (studio) (if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()) else if (solidIcons) ink else accent
    val iconStrokeDp = if (solidIcons) 2.2f else 2f

    private fun shape(fill: Int, outlined: Boolean = false, radiusDp: Int = if (studio) 14 else 10) = GradientDrawable().apply {
        setColor(fill); cornerRadius = radiusDp * context.resources.displayMetrics.density
        if (outlined) setStroke(context.resources.displayMetrics.density.toInt().coerceAtLeast(1), border)
    }
    fun navigationCornerRadiusDp(bottomBar: Boolean = false): Int =
        if (studio) (if (bottomBar) 14 else 999) else 10

    /** Keyboard/D-pad focus outline only (no pressed RippleDrawable ghost behind sliding nav pill). */
    fun navigationFocusBackground(bottomBar: Boolean = false): StateListDrawable {
        val navRadius = navigationCornerRadiusDp(bottomBar)
        val focused = shape(Color.TRANSPARENT, radiusDp = navRadius).apply {
            setStroke((2 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1), ink)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), shape(Color.TRANSPARENT, radiusDp = navRadius))
        }
    }

    fun navigationBackground(active: Boolean, bottomBar: Boolean = false): RippleDrawable {
        val navRadius = navigationCornerRadiusDp(bottomBar)
        fun content(focused: Boolean): android.graphics.drawable.Drawable {
            val fill = shape(if (active) selected else Color.TRANSPARENT, radiusDp = navRadius).apply {
                if (focused) setStroke((2 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1), ink)
            }
            return if (active && solidIcons && !studio) LayerDrawable(arrayOf(fill, shape(accent))).apply {
                setLayerWidth(1, (3 * context.resources.displayMetrics.density).toInt())
                setLayerHeight(1, -1)
                setLayerGravity(1, Gravity.START or Gravity.FILL_VERTICAL)
            } else fill
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), content(true))
            addState(intArrayOf(), content(false))
        }
        return RippleDrawable(ColorStateList.valueOf(if (studio) border else selected), states, shape(Color.WHITE, radiusDp = navRadius))
    }
    fun cardBackground(withWallpaper: Boolean = false) =
        // Use the selected Home chip's palette color to group device facts and action,
        // but retain a hint of the photo under these cards and keep the outer rail unchanged.
        if (withWallpaper) shape(wallpaperTint(if (studio) card else selected, 216), outlined = true) else shape(card)
    fun action(button: Button) {
        button.typeface = TaskTypography.face(context, 500)
        button.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(disabledInk, ink)))
        val idleFill = if (studio) (if (dark) 0xFF222226.toInt() else 0xFFEAEAE7.toInt()) else surface
        button.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(disabled, !studio))
            addState(intArrayOf(android.R.attr.state_focused), RippleDrawable(ColorStateList.valueOf(if (studio) border else selected),
                shape(if (studio) border else selected, true), shape(Color.WHITE)))
            addState(intArrayOf(), RippleDrawable(ColorStateList.valueOf(if (studio) border else selected),
                shape(idleFill, !studio), shape(Color.WHITE)))
        }
    }
}
