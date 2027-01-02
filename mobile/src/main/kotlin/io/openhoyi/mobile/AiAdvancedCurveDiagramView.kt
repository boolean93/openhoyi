package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil

/** Pure Kotlin projection for advanced 1–20 stage chat cards, independently unit-testable without Android. */
internal class AiAdvancedCurveDiagram private constructor(
    val stages: List<Stage>,
    val pressureAxisMaxBar: Float,
    val flowAxisMaxMlPerSecond: Float,
    val hasMixedUnits: Boolean,
    val requiresScale: Boolean,
) {
    data class Stage(
        val ordinal: Int,
        val name: String,
        val action: AdvancedCurveProfile.StageAction,
        val targetTenths: Int,
        val exitType: AdvancedCurveProfile.ExitConditionType,
        val exitValue: Int,
        val isLast: Boolean,
        val secondaryExitCondition: AdvancedCurveProfile.ExitCondition? = null,
    )

    fun targetFraction(stage: Stage): Float? = when (stage.action) {
        AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
        AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> (stage.targetTenths / 10f / pressureAxisMaxBar).coerceIn(0f, 1f)
        AdvancedCurveProfile.StageAction.FLOW -> (stage.targetTenths / 10f / flowAxisMaxMlPerSecond).coerceIn(0f, 1f)
        AdvancedCurveProfile.StageAction.BLOOM -> null
    }

    fun targetLabel(stage: Stage, english: Boolean): String = when (stage.action) {
        AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT ->
            "${CurveDraftNumber.format(stage.targetTenths, 1)} bar"
        AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW ->
            (if (english) "Follow " else "跟随 ") + "${CurveDraftNumber.format(stage.targetTenths, 1)} bar"
        AdvancedCurveProfile.StageAction.FLOW ->
            "${CurveDraftNumber.format(stage.targetTenths, 1)} mL/s"
        AdvancedCurveProfile.StageAction.BLOOM ->
            if (english) "Bloom" else "闷蒸"
    }

    private fun formatCondition(type: AdvancedCurveProfile.ExitConditionType, value: Int, english: Boolean): String = when (type) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT ->
            (if (english) "at " else "达 ") + "${CurveDraftNumber.format(value, 2)} g"
        AdvancedCurveProfile.ExitConditionType.TIME ->
            "$value s"
        AdvancedCurveProfile.ExitConditionType.WATER ->
            "${CurveDraftNumber.format(value, 1)} mL"
        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
            "≥ ${CurveDraftNumber.format(value, 1)} bar"
        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
            "≤ ${CurveDraftNumber.format(value, 1)} bar"
        AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
            "≥ ${CurveDraftNumber.format(value, 1)} mL/s"
        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
            "≤ ${CurveDraftNumber.format(value, 1)} mL/s"
    }

    fun exitLabel(stage: Stage, english: Boolean): String {
        val primary = formatCondition(stage.exitType, stage.exitValue, english)
        val secondary = stage.secondaryExitCondition?.let { formatCondition(it.type, it.value, english) }
        return if (secondary != null) "$primary / $secondary" else primary
    }

    fun stageAccessibilityText(stage: Stage, english: Boolean): String {
        val header = if (english) "Stage ${stage.ordinal}" else "第 ${stage.ordinal} 段"
        val namePart = if (stage.name.isNotBlank()) " (${stage.name})" else ""
        return "$header$namePart: ${targetLabel(stage, english)}, ${exitLabel(stage, english)}"
    }

    companion object {
        fun from(profile: AdvancedCurveProfile): AiAdvancedCurveDiagram {
            val stages = profile.stages.mapIndexed { index, st ->
                Stage(
                    ordinal = index + 1,
                    name = st.name,
                    action = st.action,
                    targetTenths = st.targetTenths,
                    exitType = st.exitType,
                    exitValue = st.exitValue,
                    isLast = index == profile.stages.lastIndex,
                    secondaryExitCondition = st.secondaryExitCondition,
                )
            }
            val maxPressure = profile.stages
                .filter { it.action.isPressure }
                .maxOfOrNull { it.targetTenths / 10f } ?: 0f
            val maxFlow = profile.stages
                .filter { it.action.isFlow }
                .maxOfOrNull { it.targetTenths / 10f } ?: 0f
            val pressureMax = listOf(12f, 16f, 20f, 30f).first { maxPressure <= it }
            val flowMax = listOf(6f, 10f, 20f, 30f).first { maxFlow <= it }
            return AiAdvancedCurveDiagram(
                stages = stages,
                pressureAxisMaxBar = pressureMax,
                flowAxisMaxMlPerSecond = flowMax,
                hasMixedUnits = profile.isMixedMode,
                requiresScale = profile.requiresScale,
            )
        }
    }
}

/**
 * Dedicated advanced-curve chat diagram supporting 1–20 stages, 4 distinct actions
 * (constant pressure, follow ramp + terminal dot, constant flow, amber hatched bloom with dashed
 * pump-off baseline), and truthful cumulative weight / time / water exit labels.
 */
internal class AiAdvancedCurveDiagramView(
    context: Context,
    private val model: AiAdvancedCurveDiagram,
    private val style: TaskProductVisualStyle,
    private val english: Boolean,
) : LinearLayout(context) {
    private val parameterPaint = style.text("", TaskProductVisualStyle.auxiliary).paint
    private val leftInset = style.dp(4)
    private val rightInset = style.dp(4)
    private val minColumnWidth = style.dp(54)
    private val columnPad = style.dp(14)

    private val intrinsicColWidths: IntArray = IntArray(model.stages.size) { index ->
        val st = model.stages[index]
        val line1W = parameterPaint.measureText(model.targetLabel(st, english))
        val line2W = parameterPaint.measureText(model.exitLabel(st, english))
        maxOf(minColumnWidth, ceil(maxOf(line1W, line2W).toDouble()).toInt() + columnPad)
    }

    val requiredWidth: Int = leftInset + rightInset + intrinsicColWidths.sum()
    private val activeColWidths: IntArray = intrinsicColWidths.copyOf()
    private val columnViews = mutableListOf<LinearLayout>()
    private val plotView: Plot

    init {
        orientation = VERTICAL
        tag = "ai/curve-card/advanced-stage-diagram"
        minimumWidth = requiredWidth
        plotView = Plot(context)
        addView(plotView, LayoutParams(-1, -2))

        val labelRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            isBaselineAligned = false
        }
        model.stages.forEachIndexed { index, stage ->
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
                contentDescription = model.stageAccessibilityText(stage, english)
            }
            val targetView = style.text(model.targetLabel(stage, english), TaskProductVisualStyle.auxiliary).apply {
                gravity = Gravity.CENTER
                setSingleLine(false)
                maxLines = Int.MAX_VALUE
                ellipsize = null
                setTextIsSelectable(false)
            }
            val exitView = style.text(model.exitLabel(stage, english), TaskProductVisualStyle.auxiliary, secondary = true).apply {
                gravity = Gravity.CENTER
                setSingleLine(false)
                maxLines = Int.MAX_VALUE
                ellipsize = null
                setTextIsSelectable(false)
            }
            col.addView(targetView, LayoutParams(-1, -2))
            col.addView(exitView, LayoutParams(-1, -2))
            columnViews += col
            labelRow.addView(col, LayoutParams(intrinsicColWidths[index], -2))
        }
        addView(labelRow, LayoutParams(-1, -2).apply {
            marginStart = leftInset
            marginEnd = rightInset
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val offered = View.MeasureSpec.getSize(widthMeasureSpec)
        val width = if (View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED) {
            requiredWidth
        } else maxOf(offered, requiredWidth)

        val contentSpan = (width - leftInset - rightInset).coerceAtLeast(0)
        val intrinsicSum = intrinsicColWidths.sum().coerceAtLeast(1)
        var assigned = 0
        for (i in intrinsicColWidths.indices) {
            val w = if (i == intrinsicColWidths.lastIndex) {
                (contentSpan - assigned).coerceAtLeast(intrinsicColWidths[i])
            } else {
                maxOf(intrinsicColWidths[i], (contentSpan.toLong() * intrinsicColWidths[i] / intrinsicSum).toInt())
            }
            activeColWidths[i] = w
            assigned += w
            val lp = columnViews[i].layoutParams as LayoutParams
            if (lp.width != w) lp.width = w
        }
        super.onMeasure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    private inner class Plot(context: Context) : View(context) {
        private val visual = this@AiAdvancedCurveDiagramView.style
        private val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        private val totalHeightPx = visual.dp(54)
        private val ordinalBaselineY = visual.dp(13).toFloat()
        private val waveTop = visual.dp(18).toFloat()
        private val waveHeight = visual.dp(32).toFloat()
        private val waveBottom = waveTop + waveHeight
        private val strokePx = visual.dp(2).coerceAtLeast(2).toFloat() * 1.25f
        private val dotRadius = visual.dp(3).toFloat()
        private val hatchStep = visual.dp(7).toFloat().coerceAtLeast(6f)
        private val bloomColor = if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()

        private val ordinalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = visual.sp(10)
            color = withAlpha(visual.muted, if (dark) 145 else 135)
        }
        private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = visual.dp(1).coerceAtLeast(1).toFloat()
            color = withAlpha(visual.border, if (dark) 105 else 135)
            pathEffect = DashPathEffect(floatArrayOf(visual.dp(2).toFloat().coerceAtLeast(2f), visual.dp(3).toFloat().coerceAtLeast(3f)), 0f)
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = strokePx
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = visual.dp(1).coerceAtLeast(1).toFloat()
            color = withAlpha(bloomColor, if (dark) 62 else 48)
        }
        private val bloomDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = visual.dp(2).coerceAtLeast(2).toFloat()
            color = bloomColor
            pathEffect = DashPathEffect(floatArrayOf(visual.dp(3).toFloat(), visual.dp(3).toFloat()), 0f)
        }
        private val rampPath = Path()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(View.resolveSize(requiredWidth, widthMeasureSpec), totalHeightPx)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (model.stages.isEmpty()) return
            var x = leftInset.toFloat()
            var prevPressureY: Float? = null
            model.stages.forEachIndexed { index, stage ->
                val colW = activeColWidths.getOrElse(index) { minColumnWidth }.toFloat()
                val colLeft = x
                val colRight = x + colW
                val centerX = (colLeft + colRight) / 2f

                // Faint #1..#N stage ordinal in top band
                canvas.drawText("#${stage.ordinal}", centerX, ordinalBaselineY, ordinalPaint)

                // Subtle vertical stage divider
                if (index > 0) {
                    canvas.drawLine(colLeft, waveTop, colLeft, waveBottom, dividerPaint)
                }

                val sideGap = minOf(style.dp(6).toFloat(), colW * 0.16f)
                val segLeft = colLeft + sideGap
                val segRight = colRight - sideGap

                when (stage.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> {
                        // Amber 45-degree hatched column + dashed pump-off baseline
                        fillPaint.color = withAlpha(bloomColor, if (dark) 34 else 22)
                        canvas.drawRect(segLeft, waveTop, segRight, waveBottom, fillPaint)
                        canvas.save()
                        canvas.clipRect(segLeft, waveTop, segRight, waveBottom)
                        var hx = segLeft - waveHeight
                        while (hx < segRight + waveHeight) {
                            canvas.drawLine(hx, waveBottom, hx + waveHeight, waveTop, hatchPaint)
                            hx += hatchStep
                        }
                        canvas.restore()
                        canvas.drawLine(segLeft, waveBottom - style.dp(1), segRight, waveBottom - style.dp(1), bloomDashPaint)
                        prevPressureY = null
                    }
                    AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT -> {
                        val frac = model.targetFraction(stage) ?: 0f
                        val y = waveBottom - waveHeight * frac
                        val color = style.pressure
                        fillPaint.color = withAlpha(color, if (dark) 32 else 22)
                        canvas.drawRect(segLeft, y, segRight, waveBottom, fillPaint)
                        linePaint.color = color
                        canvas.drawLine(segLeft, y, segRight, y, linePaint)
                        prevPressureY = y
                    }
                    AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> {
                        val frac = model.targetFraction(stage) ?: 0f
                        val yEnd = waveBottom - waveHeight * frac
                        val yStart = prevPressureY ?: (waveBottom - waveHeight * 0.15f)
                        val color = style.pressure
                        rampPath.reset()
                        rampPath.moveTo(segLeft, waveBottom)
                        rampPath.lineTo(segLeft, yStart)
                        rampPath.lineTo(segRight, yEnd)
                        rampPath.lineTo(segRight, waveBottom)
                        rampPath.close()
                        fillPaint.color = withAlpha(color, if (dark) 32 else 22)
                        canvas.drawPath(rampPath, fillPaint)
                        linePaint.color = color
                        canvas.drawLine(segLeft, yStart, segRight, yEnd, linePaint)
                        fillPaint.color = color
                        canvas.drawCircle(segRight, yEnd, dotRadius, fillPaint)
                        prevPressureY = yEnd
                    }
                    AdvancedCurveProfile.StageAction.FLOW -> {
                        val frac = model.targetFraction(stage) ?: 0f
                        val y = waveBottom - waveHeight * frac
                        val color = style.flowMetric
                        fillPaint.color = withAlpha(color, if (dark) 32 else 22)
                        canvas.drawRect(segLeft, y, segRight, waveBottom, fillPaint)
                        linePaint.color = color
                        canvas.drawLine(segLeft, y, segRight, y, linePaint)
                        prevPressureY = null
                    }
                }
                x = colRight
            }
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
    }
}

/** Matches AiCurveRecipeDiagramScrollView measurement order so wrap-content height is always exact. */
internal class AiAdvancedCurveDiagramScrollView(
    context: Context,
    private val diagram: AiAdvancedCurveDiagramView,
) : HorizontalScrollView(context) {
    init {
        tag = "ai/curve-card/advanced-stage-scroll"
        isFillViewport = false
        isHorizontalScrollBarEnabled = true
        isScrollbarFadingEnabled = false
        scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
        addView(diagram, FrameLayout.LayoutParams(-2, -2))
    }

    override fun measureChildWithMargins(
        child: View,
        parentWidthMeasureSpec: Int,
        widthUsed: Int,
        parentHeightMeasureSpec: Int,
        heightUsed: Int,
    ) {
        val margins = child.layoutParams as ViewGroup.MarginLayoutParams
        val viewport = if (View.MeasureSpec.getMode(parentWidthMeasureSpec) == View.MeasureSpec.UNSPECIFIED) 0
        else (View.MeasureSpec.getSize(parentWidthMeasureSpec) - paddingLeft - paddingRight -
            margins.leftMargin - margins.rightMargin - widthUsed).coerceAtLeast(0)
        val contentWidth = AiCurveCardLayoutPolicy.diagramWidth(viewport, diagram.requiredWidth)
        val heightSpec = ViewGroup.getChildMeasureSpec(
            parentHeightMeasureSpec,
            paddingTop + paddingBottom + margins.topMargin + margins.bottomMargin + heightUsed,
            margins.height,
        )
        child.measure(View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY), heightSpec)
    }
}
