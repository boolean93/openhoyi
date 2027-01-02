package io.openhoyi.mobile

import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** Read-only recipe values, not live telemetry or a start eligibility decision. */
internal class CurvePreviewMetrics(private val activity:ThemedActivity,
    private val productVisualStyle: TaskProductVisualStyle? = null,
    private val waterSummary: Boolean = false):LinearLayout(activity) {
    private val titles=listOf(R.string.curve_preview_temperature,
        if (waterSummary) R.string.curve_plan_total_water else R.string.curve_preview_weight,
        R.string.curve_preview_stages)
    private val values:List<TextView>
    private val units = mutableListOf<TextView>()
    private var portraitMeasureKey = ""
    init {
        setWillNotDraw(false)
        orientation=HORIZONTAL
        val verticalInset = if (waterSummary) 8 else 16
        setPadding(0,HoyiUi.dp(activity,verticalInset),0,HoyiUi.dp(activity,verticalInset))
        values=titles.map { title ->
            val column=LinearLayout(activity).apply { orientation=VERTICAL }
            addView(column,LayoutParams(0,-2,1f))
            if (productVisualStyle == null) {
                HoyiUi.label(activity,column,activity.getString(title),14,muted=true).apply {
                    setPadding(0,0,HoyiUi.dp(activity,8),HoyiUi.dp(activity,4))
                }
                HoyiUi.label(activity,column,"—",TaskVisualTokens.RECIPE_VALUE_SP,true).apply {
                    typeface=TaskTypography.face(activity,700)
                    gravity=Gravity.START
                    setPadding(0,0,HoyiUi.dp(activity,8),0)
                }
            } else {
                val index = titles.indexOf(title)
                column.setPaddingRelative(if (index == 0) 0 else HoyiUi.dp(activity,16), 0,
                    if (index == 2) 0 else HoyiUi.dp(activity,16), 0)
                productVisualStyle.add(column, productVisualStyle.text(activity.getString(title),
                    TaskProductVisualStyle.auxiliary, "product/curve-library/summary/$index/label", true))
                val quantity = productVisualStyle.quantity("—", if (index == 0) "°C" else if (index == 1)
                    if (waterSummary) "mL" else "g" else null,
                    TaskProductVisualStyle.shareMetric, "product/curve-library/summary/$index")
                productVisualStyle.add(column, quantity, 8)
                if (index < 2) units += quantity.getChildAt(1) as TextView
                quantity.getChildAt(0) as TextView
            }
        }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val style = productVisualStyle
        if (style != null && waterSummary && resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) {
            val width = android.view.View.MeasureSpec.getSize(widthMeasureSpec)
            val free = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
            val columns = (0 until childCount).map { getChildAt(it) as LinearLayout }
            val cellWidth = width / columns.size.coerceAtLeast(1)
            val naturalWidths = columns.map { column ->
                column.getChildAt(1).measure(free, free)
                column.getChildAt(1).measuredWidth
            }
            val horizontal = naturalWidths.withIndex().all { (index, natural) ->
                val caption = columns[index].getChildAt(0)
                caption.measure(free, free)
                val inner = cellWidth - style.dp(if (index == 1) 32 else 16)
                natural <= inner && caption.measuredWidth <= inner
            }
            val key = "$width/${resources.configuration.fontScale}/$horizontal/" + values.joinToString { it.text }
            if (key != portraitMeasureKey) {
                portraitMeasureKey = key
                orientation = if (horizontal) HORIZONTAL else VERTICAL
                var labelBand = 0
                columns.forEachIndexed { index, column ->
                    column.orientation = if (horizontal) VERTICAL else HORIZONTAL
                    column.gravity = Gravity.CENTER_VERTICAL
                    column.setPaddingRelative(if (horizontal && index > 0) style.dp(16) else 0, 0,
                        if (horizontal && index < 2) style.dp(16) else 0, 0)
                    column.layoutParams = LayoutParams(if (horizontal) 0 else -1, -2, if (horizontal) 1f else 0f).apply {
                        topMargin = if (!horizontal && index > 0) style.dp(8) else 0
                    }
                    val caption = column.getChildAt(0) as TextView
                    caption.minHeight = style.sp(22).toInt()
                    caption.layoutParams = LayoutParams(if (horizontal) -1 else 0, -2, if (horizontal) 0f else 1f)
                    val quantity = column.getChildAt(1)
                    quantity.layoutParams = LayoutParams(if (horizontal) -1 else -2, -2).apply {
                        topMargin = if (horizontal) style.dp(8) else 0
                        marginStart = if (horizontal) 0 else style.dp(16)
                    }
                    if (horizontal) {
                        caption.measure(android.view.View.MeasureSpec.makeMeasureSpec(
                            (cellWidth - column.paddingLeft - column.paddingRight).coerceAtLeast(0), android.view.View.MeasureSpec.EXACTLY), free)
                        labelBand = maxOf(labelBand, caption.measuredHeight)
                    }
                }
                if (horizontal) columns.forEach { (it.getChildAt(0) as TextView).minHeight = labelBand }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val paint = android.graphics.Paint().apply {
            color = productVisualStyle?.border ?: activity.getColor(R.color.mobile_border)
            strokeWidth = resources.displayMetrics.density
        }
        val inset = paint.strokeWidth / 2
        canvas.drawLine(0f, inset, width.toFloat(), inset, paint)
        canvas.drawLine(0f, height - inset, width.toFloat(), height - inset, paint)
        if (productVisualStyle != null && orientation == HORIZONTAL) for (index in 1..2) {
            val column = getChildAt(index)
            val x = if (layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL) column.right.toFloat() else column.left.toFloat()
            val verticalInset = if (waterSummary) 8 else 16
            canvas.drawLine(x, HoyiUi.dp(activity,verticalInset).toFloat(),
                x, (height - HoyiUi.dp(activity,verticalInset)).toFloat(), paint)
        }
    }
    fun present(item:CurveLibraryItem) {
        val sequence=item.sequenceDocument
        val draft=item.customDocument
        val factory=item.factoryCurve
        val captured=item.controlProfile
        val waterLimit = if (waterSummary) CurveRecipePlan.from(item).totalWaterLimitMl else null
        val temperature=sequence?.initialTemperatureC ?: draft?.temperatureC ?: factory?.temperatureC ?: captured?.temperatureC
        val tempDisplay=if (sequence != null && sequence.initialTemperatureC != sequence.finalTemperatureC)
            "${sequence.initialTemperatureC}→${sequence.finalTemperatureC}" else temperature?.toString()
        val weight=sequence?.targetHundredthsGram ?: draft?.advancedProfile?.finalTargetWeightHundredthsGram ?: draft?.targetHundredthsGram ?: factory?.weightTenthsGram?.times(10) ?: captured?.targetHundredthsGram
        val stages=sequence?.totalRunsCount ?: draft?.advancedProfile?.stages?.size ?: draft?.stages?.size ?: factory?.segmentCount ?: captured?.parameters?.segmentCount
        val formatted=listOf(tempDisplay?.let { "$it °C" } ?: "—",
            if (waterSummary) waterLimit?.let { "$it mL" } ?: "—" else
                weight?.let { if(it==0) activity.getString(R.string.curve_details_no_weight)
                    else String.format(Locale.getDefault(),"%.2f g",it/100.0) } ?: "—",
            stages?.toString() ?: "—")
        values.zip(formatted).forEachIndexed { index, (view,value) ->
            val unit = when {
                index == 0 && tempDisplay != null -> "°C"
                index == 1 && waterSummary -> if (waterLimit != null) "mL" else null
                index == 1 && weight != null && weight != 0 -> "g"
                else -> null
            }
            if (productVisualStyle == null) view.text = curveMetricText(activity, value, unit)
            else {
                view.text = when (index) {
                    0 -> tempDisplay ?: "—"
                    1 -> if (waterSummary) waterLimit?.toString() ?: "—" else
                        weight?.let { if (it == 0) activity.getString(R.string.curve_details_no_weight)
                            else String.format(Locale.getDefault(), "%.2f", it / 100.0) } ?: "—"
                    else -> stages?.toString() ?: "—"
                }
                units.getOrNull(index)?.visibility = if (unit == null) android.view.View.GONE else android.view.View.VISIBLE
            }
        }
        contentDescription=titles.zip(formatted).joinToString("\n") { (title,value) -> "${activity.getString(title)}: $value" }
    }
}
