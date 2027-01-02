package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/** A fixed-width, quiet readout, separate from the unchanged four-metric strip. */
internal class ExtractionScaleReadoutView(
    context: Context,
    private val visual: ExtractionHistoryVisualStyle,
    compact: Boolean = false,
    showDivider: Boolean = !compact,
) : LinearLayout(context) {
    private val style = visual.palette
    private val density = resources.displayMetrics.density
    private val heading = style.text(context.getString(R.string.extraction_scale_raw), TaskProductVisualStyle.Type(12, 500, 16), secondary = true)
    private val detail = style.text("", TaskProductVisualStyle.Type(11, 400, 16), secondary = true)
    private val target = style.text("", TaskProductVisualStyle.Type(11, 400, 16), secondary = true)
    private val reading = style.text("— g", TaskProductVisualStyle.Type(21, 550, 26))
    private val swatch = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = visual.liveMetric(ChartMetric.YIELD)
        }
        init { setBounds(0, 0, (8 * density).toInt(), (8 * density).toInt()) }
        override fun draw(canvas: Canvas) {
            canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), 3.2f * density, paint)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Deprecated in Android") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        tag = "product/extraction/scale-readout"
        if (showDivider) {
            addView(View(context).apply {
                setBackgroundColor(visual.liveSeparator)
            }, LayoutParams(style.dp(1), style.dp(32)).apply { marginEnd = style.dp(12) })
        }
        val stack = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        val metaRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        heading.setCompoundDrawablesRelative(swatch, null, null, null)
        heading.compoundDrawablePadding = style.dp(5)
        listOf(heading, detail, target).forEach {
            it.gravity = Gravity.CENTER_VERTICAL
            it.maxLines = 1
            it.ellipsize = android.text.TextUtils.TruncateAt.END
        }
        metaRow.addView(heading, LayoutParams(-2, -2))
        metaRow.addView(detail, LayoutParams(-2, -2).apply { marginStart = style.dp(4) })
        metaRow.addView(target, LayoutParams(-2, -2).apply { marginStart = style.dp(4) })

        reading.tag = "product/extraction/scale-readout/value"
        reading.fontFeatureSettings = "tnum"
        reading.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        reading.maxLines = 1
        reading.ellipsize = android.text.TextUtils.TruncateAt.END
        // Preserve the complete signed reading within its stable slot at larger font scales.
        reading.setAutoSizeTextTypeUniformWithConfiguration(12, 21, 1, android.util.TypedValue.COMPLEX_UNIT_SP)

        stack.addView(metaRow, LayoutParams(-1, -2))
        stack.addView(reading, LayoutParams(-1, (26 * density).toInt()).apply { topMargin = style.dp(1) })
        val fillWidth = compact || !showDivider
        addView(stack, LayoutParams(if (fillWidth) 0 else (128 * density).toInt(), -2, if (fillWidth) 1f else 0f))
    }
    private data class RenderedKey(
        val value: ExtractionScaleReadout.Value,
        val shotActive: Boolean,
        val manuallyTared: Boolean,
    )
    private var lastRendered: RenderedKey? = null
    private var lastStatusSubtitle: String = ""

    fun currentStatusSubtitle(): String = lastStatusSubtitle

    fun present(
        value: ExtractionScaleReadout.Value,
        shotActive: Boolean = false,
        manuallyTared: Boolean = false,
    ) {
        val key = RenderedKey(value, shotActive, manuallyTared)
        if (key == lastRendered) return
        lastRendered = key

        val net = value.source == ExtractionScaleReadout.Source.BEVERAGE
        val headingText = context.getString(if (net) R.string.extraction_scale_yield else R.string.extraction_scale_raw)
        if (heading.text.toString() != headingText) heading.text = headingText
        val readingText = "${value.number} g"
        if (reading.text.toString() != readingText) reading.text = readingText
        val readingColor = if (value.number == "—") style.muted else style.ink
        if (reading.currentTextColor != readingColor) reading.setTextColor(readingColor)
        val rawTarget = value.targetHundredthsGram?.let {
            context.getString(R.string.extraction_scale_target, java.lang.String.format(java.util.Locale.ROOT, "%.1f", it / 100.0))
        } ?: ""
        val untaredDuringShot = shotActive && !manuallyTared && !net && !value.ended &&
            value.reason == null && value.hundredthsGram != null &&
            value.hundredthsGram !in -50..50 &&
            rawTarget.isEmpty()
        val rawDetail = when (value.reason) {
            ExtractionScaleReadout.Reason.NO_SCALE -> context.getString(R.string.extraction_scale_no_data)
            ExtractionScaleReadout.Reason.DISCONNECTED -> context.getString(R.string.extraction_scale_disconnected)
            ExtractionScaleReadout.Reason.UNAVAILABLE -> context.getString(R.string.extraction_scale_unavailable)
            ExtractionScaleReadout.Reason.STALE -> context.getString(R.string.extraction_scale_stale)
            ExtractionScaleReadout.Reason.END_UNAVAILABLE -> context.getString(R.string.extraction_scale_end_unavailable)
            ExtractionScaleReadout.Reason.UNKNOWN -> context.getString(R.string.extraction_scale_unknown)
            null -> when {
                value.ended -> context.getString(if (net) R.string.extraction_scale_yield_ended else R.string.extraction_scale_ended)
                untaredDuringShot -> context.getString(R.string.extraction_scale_untared)
                else -> ""
            }
        }
        val detailText = if (rawDetail.isNotEmpty()) "· $rawDetail" else ""
        if (detail.text.toString() != detailText) detail.text = detailText
        val detailVis = if (rawDetail.isEmpty()) GONE else VISIBLE
        if (detail.visibility != detailVis) detail.visibility = detailVis
        val targetText = if (rawTarget.isNotEmpty()) "· $rawTarget" else ""
        if (target.text.toString() != targetText) target.text = targetText
        val targetVis = if (rawTarget.isEmpty() || rawDetail.isNotEmpty()) GONE else VISIBLE
        if (target.visibility != targetVis) target.visibility = targetVis
        lastStatusSubtitle = when {
            rawDetail.isNotEmpty() -> rawDetail
            rawTarget.isNotEmpty() -> rawTarget
            net -> headingText
            else -> ""
        }
        val nextDesc = listOf(headingText, readingText, rawDetail, rawTarget).filter { it.isNotEmpty() }.joinToString(" · ")
        if (contentDescription?.toString() != nextDesc) contentDescription = nextDesc
    }
}
