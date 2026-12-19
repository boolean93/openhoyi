package io.openhoyi.mobile

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.Button
import java.util.Locale
import kotlin.math.roundToInt

/** Draws within the existing action bounds, leaving the chart its original space. */
internal object AutoPreheatButton {
    internal fun formatTemperatureLine(currentHundredthsC: Int, targetC: Int): String =
        String.format(Locale.ROOT, "%.1f / %d °C", currentHundredthsC / 100.0, targetC)

    fun bind(button: Button, model: AutoPreheatPresentation.Model, current: Int?, targetC: Int?, message: String?, progressColor: Int? = null) {
        val context = button.context
        val density = button.resources.displayMetrics.density
        val resource = when(model.phase) {
            AutoPreheatPresentation.Phase.HIDDEN -> null
            AutoPreheatPresentation.Phase.SENDING,
            AutoPreheatPresentation.Phase.WAITING -> R.string.task_shell_machine_preheating
            AutoPreheatPresentation.Phase.COOLING -> R.string.auto_preheat_cooling
            AutoPreheatPresentation.Phase.TEMPERATURE_MISSING -> R.string.auto_preheat_temperature_missing
            AutoPreheatPresentation.Phase.FAILED -> R.string.auto_preheat_failed
            AutoPreheatPresentation.Phase.UNKNOWN -> R.string.auto_preheat_unknown
            AutoPreheatPresentation.Phase.DISCONNECTED -> R.string.auto_preheat_disconnected
            AutoPreheatPresentation.Phase.CANCELLING -> R.string.auto_preheat_cancelling
            AutoPreheatPresentation.Phase.CANCEL_WRITTEN -> R.string.auto_preheat_cancel_written
            AutoPreheatPresentation.Phase.TARGET_CHANGED -> R.string.auto_preheat_target_changed
            AutoPreheatPresentation.Phase.NOT_READY -> R.string.auto_preheat_not_ready
        }
        val title = message?.takeIf { it.isNotBlank() }
            ?: resource?.let(context::getString) ?: context.getString(R.string.extraction_start)
        val compact = model.phase in setOf(AutoPreheatPresentation.Phase.WAITING, AutoPreheatPresentation.Phase.COOLING)
        val percentage = if (compact) "" else model.progress?.let { " · ${(it * 100).toInt()}%" }.orEmpty()
        val temperature = if(message.isNullOrBlank() && resource != null && current != null && targetC != null)
            formatTemperatureLine(current, targetC) else ""
        val hasTwoLines = temperature.isNotEmpty()
        val hasProgress = model.progress != null && message.isNullOrBlank()
        val showStartIcon = XmoreStartIconLayout.showIcon(model.phase, message, hasTwoLines, hasProgress)
        val text = if (hasTwoLines) "$title$percentage\n$temperature" else title + percentage
        val ink = button.currentTextColor
        val subInk = Color.argb((Color.alpha(ink) * 0.78f).roundToInt().coerceIn(0, 255), Color.red(ink), Color.green(ink), Color.blue(ink))
        button.fontFeatureSettings = if (hasTwoLines) "tnum" else null
        button.setLineSpacing(if (hasTwoLines) 2f * density else 0f, 1f)
        val hPad = (12f * density).roundToInt()
        val topPad = ((if (hasProgress) 5f else if (hasTwoLines) 6f else 8f) * density).roundToInt()
        val bottomPad = ((if (hasProgress) 11f else if (hasTwoLines) 6f else 8f) * density).roundToInt()
        if (button.paddingLeft != hPad || button.paddingTop != topPad || button.paddingRight != hPad || button.paddingBottom != bottomPad) {
            button.setPadding(hPad, topPad, hPad, bottomPad)
        }
        val currentStartIcon = button.compoundDrawablesRelative[0]
        if (showStartIcon) {
            val iconMetrics = XmoreStartIconLayout.metrics(button.textSize)
            if (currentStartIcon is XmoreStartIconDrawable &&
                currentStartIcon.intrinsicWidth == iconMetrics.widthPx &&
                currentStartIcon.intrinsicHeight == iconMetrics.heightPx
            ) {
                currentStartIcon.updateColor(ink)
            } else {
                val icon = XmoreStartIconDrawable(button, iconMetrics.widthPx, iconMetrics.heightPx, ink)
                button.setCompoundDrawablesRelative(icon, null, null, null)
            }
            if (button.compoundDrawablePadding != iconMetrics.gapPx) {
                button.compoundDrawablePadding = iconMetrics.gapPx
            }
        } else {
            if (currentStartIcon != null) {
                button.setCompoundDrawablesRelative(null, null, null, null)
            }
            if (button.compoundDrawablePadding != 0) {
                button.compoundDrawablePadding = 0
            }
        }
        button.text = SpannableString(text).apply {
            if (hasTwoLines) {
                val nl = text.indexOf('\n')
                setSpan(RelativeSizeSpan(0.76f), 0, nl, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.58f), nl + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(subInk), nl + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        button.foreground = model.progress?.takeIf { message.isNullOrBlank() }?.let {
            Line(it, density, progressColor ?: 0xFFE58517.toInt())
        }
        button.contentDescription = listOf(text, resource?.let(context::getString), message).filterNotNull().filter(String::isNotBlank).distinct().joinToString(" · ")
    }
    private class Line(val progress: Float, val density: Float, val barColor: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = barColor; style = Paint.Style.FILL }
        private val rect = RectF()
        override fun draw(canvas: Canvas) {
            val h = 3f * density
            val r = h / 2f
            val left = bounds.left + 14f * density
            val right = (bounds.right - 14f * density).coerceAtLeast(left + h)
            val bottom = bounds.bottom - 5f * density
            val top = bottom - h
            paint.alpha = 44
            rect.set(left, top, right, bottom)
            canvas.drawRoundRect(rect, r, r, paint)
            val clamped = progress.coerceIn(0f, 1f)
            if (clamped > 0.005f) {
                paint.alpha = 235
                val fillRight = (left + (right - left) * clamped).coerceAtLeast(left + h).coerceAtMost(right)
                rect.set(left, top, fillRight, bottom)
                canvas.drawRoundRect(rect, r, r, paint)
            }
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
