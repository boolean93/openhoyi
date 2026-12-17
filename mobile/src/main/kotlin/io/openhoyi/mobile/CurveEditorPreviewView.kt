package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Interactive profile canvas for single-curve editing.
 * - Stage widths scale proportionally to each stage's water allocation.
 * - Vertical drag on a stage top bar / handle adjusts its pressure or flow target.
 * - Horizontal drag on a divider pill redistributes water between adjacent stages.
 * - Tapping any stage selects it and syncs with the bottom inspector.
 */
internal class CurveEditorPreviewView(context: Context, private val style: TaskProductVisualStyle) : View(context) {
    private data class StageGeometry(
        val index: Int,
        val left: Float,
        val right: Float,
        val topY: Float,
        val flow: Boolean,
        val targetTenths: Int?,
        val waterTenths: Int?,
        val targetRange: IntRange,
    )

    private sealed class DragState {
        data class Vertical(val index: Int, var lastValue: Int) : DragState()
        data class Horizontal(
            val leftIndex: Int,
            val startX: Float,
            val initialLeftTenths: Int,
            val initialRightTenths: Int,
            val totalWaterTenths: Int,
            var lastLeftTenths: Int,
        ) : DragState()
    }

    var model = CurveEditorPreview.Model(emptyList())
        set(value) {
            field = value
            if (selectedStageIndex >= value.stages.size) selectedStageIndex = (value.stages.size - 1).coerceAtLeast(0)
            contentDescription = value.stages.mapIndexed { index, stage ->
                context.getString(R.string.profiles_stage, index + 1) + ": " +
                    (stage.target?.let { CurveDraftNumber.format(it, 1) + if (stage.flow) " mL/s" else " bar" } ?: "—") +
                    ", " + (stage.water?.let { CurveDraftNumber.format(it, 1) + " mL" } ?: "—")
            }.joinToString("; ")
            invalidate()
        }

    var selectedStageIndex: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var onStageTapped: ((Int) -> Unit)? = null
    var onStageTargetDragged: ((index: Int, targetTenths: Int) -> Unit)? = null
    var onStageWaterPairDragged: ((leftIndex: Int, leftWaterTenths: Int, rightWaterTenths: Int) -> Unit)? = null

    private val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val chartTokens = ChartThemeTokens.resolve(style.studio, dark)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = TaskTypography.face(context, 400) }
    private val areaPath = Path()
    private val stepLinePath = Path()
    private val geometries = mutableListOf<StageGeometry>()
    private var plotLeft = 0f
    private var plotRight = 0f
    private var plotTop = 0f
    private var plotBottom = 0f
    private var activeFlowMax = 10
    private var dragState: DragState? = null
    private var downX = 0f
    private var downY = 0f

    init {
        isClickable = true
        isFocusable = false
    }

    private fun dp(n: Float) = n * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val minH = dp(188f).toInt()
        val resolvedH = when (hMode) {
            MeasureSpec.EXACTLY -> hSize
            MeasureSpec.AT_MOST -> minOf(hSize, maxOf(minH, dp(236f).toInt()))
            else -> dp(224f).toInt()
        }
        setMeasuredDimension(maxOf(w, dp(240f).toInt()), maxOf(resolvedH, minH))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val stages = model.stages
        if (stages.isEmpty() || geometries.isEmpty()) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragState = null
                val x = event.x
                val y = event.y

                // 1. Check horizontal divider handles first (between stage i and i+1)
                val dividerHit = dp(20f)
                if (onStageWaterPairDragged != null && y in (plotTop - dp(8f))..(plotBottom + dp(8f))) {
                    for (i in 0 until geometries.size - 1) {
                        val g = geometries[i]
                        val next = geometries[i + 1]
                        if (abs(x - g.right) <= dividerHit && g.waterTenths != null && next.waterTenths != null) {
                            val totalWater = geometries.sumOf { (it.waterTenths ?: 100).coerceAtLeast(50) }.coerceAtLeast(100)
                            selectedStageIndex = i
                            onStageTapped?.invoke(i)
                            dragState = DragState.Horizontal(
                                leftIndex = i,
                                startX = x,
                                initialLeftTenths = g.waterTenths,
                                initialRightTenths = next.waterTenths,
                                totalWaterTenths = totalWater,
                                lastLeftTenths = g.waterTenths,
                            )
                            parent?.requestDisallowInterceptTouchEvent(true)
                            invalidate()
                            return true
                        }
                    }
                }

                // 2. Check vertical drag on stage top bar / handle
                val barHit = dp(26f)
                if (onStageTargetDragged != null) {
                    val hitStage = geometries.firstOrNull { g ->
                        x in g.left..g.right && abs(y - g.topY) <= barHit
                    }
                    if (hitStage != null) {
                        selectedStageIndex = hitStage.index
                        onStageTapped?.invoke(hitStage.index)
                        dragState = DragState.Vertical(
                            index = hitStage.index,
                            lastValue = hitStage.targetTenths ?: hitStage.targetRange.first,
                        )
                        parent?.requestDisallowInterceptTouchEvent(true)
                        invalidate()
                        return true
                    }
                }

                // 3. Plain stage tap selection
                val tapped = geometries.firstOrNull { x in it.left..it.right }
                if (tapped != null) {
                    selectedStageIndex = tapped.index
                    onStageTapped?.invoke(tapped.index)
                    invalidate()
                    return true
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val active = dragState ?: return true
                parent?.requestDisallowInterceptTouchEvent(true)
                when (active) {
                    is DragState.Vertical -> {
                        val g = geometries.getOrNull(active.index) ?: return true
                        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)
                        val norm = (1f - (event.y - plotTop) / plotH).coerceIn(0f, 1f)
                        val maxScale = if (g.flow) activeFlowMax * 10 else 120
                        val step = if (g.flow) 2 else 5 // 0.2 mL/s or 0.5 bar
                        val raw = (norm * maxScale).roundToInt()
                        val snapped = ((raw + step / 2) / step) * step
                        val clamped = snapped.coerceIn(g.targetRange.first, g.targetRange.last)
                        if (clamped != active.lastValue) {
                            active.lastValue = clamped
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onStageTargetDragged?.invoke(active.index, clamped)
                        }
                        return true
                    }

                    is DragState.Horizontal -> {
                        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
                        val dx = event.x - active.startX
                        val deltaTenths = ((dx / plotW) * active.totalWaterTenths).roundToInt()
                        // Snap to 1.0 mL (10 tenths) for silky smooth precision
                        val snappedDelta = ((deltaTenths + if (deltaTenths >= 0) 5 else -5) / 10) * 10
                        val pairSum = active.initialLeftTenths + active.initialRightTenths
                        val minWater = 50 // 5.0 mL minimum when dragging divider
                        if (pairSum <= minWater * 2) return true
                        val nextLeft = (active.initialLeftTenths + snappedDelta).coerceIn(minWater, pairSum - minWater)
                        if (nextLeft != active.lastLeftTenths) {
                            active.lastLeftTenths = nextLeft
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onStageWaterPairDragged?.invoke(active.leftIndex, nextLeft, pairSum - nextLeft)
                        }
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragState == null && abs(event.x - downX) < dp(10f) && abs(event.y - downY) < dp(10f)) {
                    performClick()
                }
                dragState = null
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        geometries.clear()
        val stages = model.stages
        if (stages.isEmpty()) return

        paint.textSize = AppTextUnits.pixels(resources, 11.5f)
        val labelH = paint.fontSpacing
        val hasPressure = stages.any { !it.flow }
        val hasFlow = stages.any { it.flow }
        activeFlowMax = if (stages.filter { it.flow }.any { (it.target ?: 0) > 60 }) 10 else 6

        plotLeft = dp(38f)
        plotRight = width - dp(if (hasPressure && hasFlow) 42f else 18f)
        plotTop = labelH + dp(14f)
        plotBottom = height - labelH * 2f - dp(12f)
        if (plotRight <= plotLeft + dp(40f) || plotBottom <= plotTop + dp(40f)) return

        fun drawText(
            value: String,
            x: Float,
            y: Float,
            color: Int,
            align: Paint.Align = Paint.Align.CENTER,
            weight: Int = 400,
            sizeSp: Float = 11.5f,
        ) {
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.textAlign = align
            paint.textSize = AppTextUnits.pixels(resources, sizeSp)
            paint.typeface = TaskTypography.face(context, weight)
            canvas.drawText(value, x, y, paint)
        }

        // Grid lines + left axis ticks
        val leftMax = if (hasPressure) 12 else activeFlowMax
        val leftTicks = if (hasPressure) listOf(0, 3, 6, 9, 12) else if (activeFlowMax == 10) listOf(0, 2, 4, 6, 8, 10) else listOf(0, 2, 4, 6)
        drawText(if (hasPressure) "bar" else "mL/s", plotLeft - dp(6f), labelH, style.muted, Paint.Align.RIGHT, 400, 10.5f)
        leftTicks.forEach { tick ->
            val y = plotBottom - (plotBottom - plotTop) * tick / leftMax.toFloat()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1f)
            paint.color = if (tick == 0) chartTokens.auxAxisStroke else chartTokens.auxGridMajor
            paint.pathEffect = if (tick == 0) null else DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
            canvas.drawLine(plotLeft, y, plotRight, y, paint)
            paint.pathEffect = null
            drawText(tick.toString(), plotLeft - dp(7f), y + labelH * 0.28f, style.muted, Paint.Align.RIGHT, 400, 10.5f)
        }
        if (hasPressure && hasFlow) {
            drawText("mL/s", plotRight + dp(6f), labelH, style.muted, Paint.Align.LEFT, 400, 10.5f)
            listOf(0, activeFlowMax / 2, activeFlowMax).forEach { tick ->
                val y = plotBottom - (plotBottom - plotTop) * tick / activeFlowMax.toFloat()
                drawText(tick.toString(), plotRight + dp(7f), y + labelH * 0.28f, style.muted, Paint.Align.LEFT, 400, 10.5f)
            }
        }

        // Proportional horizontal widths (with minimum visual share so tiny stages remain easily tappable)
        val rawWeights = stages.map { (it.water ?: 150).coerceAtLeast(30).toFloat() }
        val sumRaw = rawWeights.sum().coerceAtLeast(1f)
        val minShare = (0.16f).coerceAtMost(0.8f / stages.size)
        val adjustedWeights = rawWeights.map { maxOf(it / sumRaw, minShare) }
        val sumAdjusted = adjustedWeights.sum()
        val plotW = plotRight - plotLeft

        var cursorX = plotLeft
        stages.forEachIndexed { index, stage ->
            val segW = plotW * (adjustedWeights[index] / sumAdjusted)
            val x0 = cursorX
            val x1 = if (index == stages.lastIndex) plotRight else cursorX + segW
            cursorX = x1
            val maxVal = if (stage.flow) activeFlowMax * 10 else 120
            val y = if (stage.target != null) {
                (plotBottom - (plotBottom - plotTop) * (stage.target.toFloat() / maxVal)).coerceIn(plotTop, plotBottom)
            } else {
                (plotTop + plotBottom) * 0.5f
            }
            geometries += StageGeometry(
                index = index,
                left = x0,
                right = x1,
                topY = y,
                flow = stage.flow,
                targetTenths = stage.target,
                waterTenths = stage.water,
                targetRange = stage.targetRange,
            )
        }

        val colors = CurveEditorColors(context)

        // Subtle continuous stepped background silhouette
        areaPath.reset()
        stepLinePath.reset()
        areaPath.moveTo(geometries.first().left, plotBottom)
        geometries.forEachIndexed { idx, g ->
            areaPath.lineTo(g.left, g.topY)
            areaPath.lineTo(g.right, g.topY)
            if (idx == 0) stepLinePath.moveTo(g.left, g.topY) else stepLinePath.lineTo(g.left, g.topY)
            stepLinePath.lineTo(g.right, g.topY)
        }
        areaPath.lineTo(geometries.last().right, plotBottom)
        areaPath.close()

        // Draw each stage bar, active column tint, top bar, drag handle & labels
        geometries.forEachIndexed { index, g ->
            val isSelected = index == selectedStageIndex
            val center = (g.left + g.right) * 0.5f
            val stageColor = if (style.studio) {
                if (isSelected) colors.ink(g.flow) else style.muted
            } else {
                colors.ink(g.flow)
            }

            // Very subtle full-column highlight for selected stage
            if (isSelected) {
                paint.style = Paint.Style.FILL
                paint.color = (stageColor and 0x00FFFFFF) or (0x0C shl 24)
                canvas.drawRect(g.left + dp(1f), plotTop, g.right - dp(1f), plotBottom, paint)
            }

            // Filled stage bar
            val barRect = RectF(g.left + dp(1.5f), g.topY, g.right - dp(1.5f), plotBottom)
            paint.style = Paint.Style.FILL
            val fillAlpha = if (isSelected) 0x2A else 0x12
            paint.color = (stageColor and 0x00FFFFFF) or (fillAlpha shl 24)
            canvas.drawRoundRect(barRect, dp(4f), dp(4f), paint)

            // Crisp top target line
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(if (isSelected) 3.2f else 2.2f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = stageColor
            canvas.drawLine(g.left + dp(2f), g.topY, g.right - dp(2f), g.topY, paint)

            // Circular drag handle right at the center of the top line
            val handleRadius = dp(if (isSelected) 6.5f else 4.5f)
            paint.style = Paint.Style.FILL
            paint.color = style.surface
            canvas.drawCircle(center, g.topY, handleRadius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(if (isSelected) 2.5f else 1.8f)
            paint.color = stageColor
            canvas.drawCircle(center, g.topY, handleRadius, paint)

            // Target value label above handle
            val valLabel = g.targetTenths?.let {
                CurveDraftNumber.format(it, 1) + if (g.flow) " mL/s" else " bar"
            } ?: "—"
            val labelY = maxOf(plotTop + dp(2f), g.topY - dp(12f))
            drawText(
                valLabel,
                center,
                labelY,
                if (isSelected) stageColor else style.ink,
                Paint.Align.CENTER,
                if (isSelected) 700 else 500,
                if (isSelected) 12.5f else 11.5f,
            )

            // Bottom stage index + water volume
            drawText(
                context.getString(R.string.profiles_stage, index + 1),
                center,
                plotBottom + labelH + dp(1f),
                if (isSelected) style.ink else style.muted,
                Paint.Align.CENTER,
                if (isSelected) 700 else 400,
                11.5f,
            )
            drawText(
                g.waterTenths?.let { CurveDraftNumber.format(it, 1) + " mL" } ?: "— mL",
                center,
                plotBottom + labelH * 2f + dp(2f),
                if (isSelected) stageColor else style.muted,
                Paint.Align.CENTER,
                if (isSelected) 500 else 400,
                11f,
            )

            // Dashed divider + drag pill between stages
            if (index < geometries.lastIndex) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1f)
                paint.color = chartTokens.auxGridMajor
                paint.pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
                canvas.drawLine(g.right, plotTop, g.right, plotBottom, paint)
                paint.pathEffect = null

                val pillHalfW = dp(3f)
                val pillHalfH = dp(12f)
                val pillMidY = (plotTop + plotBottom) * 0.5f
                val pillRect = RectF(g.right - pillHalfW, pillMidY - pillHalfH, g.right + pillHalfW, pillMidY + pillHalfH)
                paint.style = Paint.Style.FILL
                paint.color = style.surface
                canvas.drawRoundRect(pillRect, pillHalfW, pillHalfW, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1.2f)
                paint.color = style.muted
                canvas.drawRoundRect(pillRect, pillHalfW, pillHalfW, paint)
            }
        }
    }
}
