package io.openhoyi.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Interactive 1-20 stage advanced curve profile canvas with dual Y axes (bar left, mL/s right),
 * amber hatched bloom pause zones, exit-condition badges, tap-to-select, and vertical drag
 * to adjust the selected stage's pressure (0.5 bar steps) or flow (0.2 mL/s steps).
 */
internal class AdvancedCurveCanvasView(
    context: Context,
    private val style: TaskProductVisualStyle,
) : View(context) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    var profile: AdvancedCurveProfile = AdvancedCurveCatalog.templates().first().profile
        set(value) {
            if (field != value) {
                field = value
                selectedStageIndex = selectedStageIndex.coerceIn(0, (value.stages.size - 1).coerceAtLeast(0))
                invalidate()
            }
        }

    var selectedStageIndex: Int = 0
        set(value) {
            val bounded = value.coerceIn(0, (profile.stages.size - 1).coerceAtLeast(0))
            if (field != bounded) {
                field = bounded
                invalidate()
            }
        }

    var readOnlyPreview: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var actualOverlayTrace: ActualShotOverlayTrace? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var showActualOverlay: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var onStageTapped: ((Int) -> Unit)? = null
    var onStageTargetDragged: ((index: Int, targetTenths: Int) -> Unit)? = null

    private val dark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val pressureColor = style.pressure
    private val flowColor = style.flowMetric
    private val bloomColor = if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
    private val yieldColor = if (dark) 0xFF34D399.toInt() else 0xFF059669.toInt()
    private val gridColor = style.border

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.35f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(dp(4.5f), dp(3.5f)), 0f)
    }
    private val overlayPath = Path()

    private val plotRect = RectF()
    private var stageLefts = FloatArray(0)
    private var stageRights = FloatArray(0)
    private var draggingStage = -1
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragMoved = false
    private var lastDraggedTarget = -1

    private val pressureMax = 12f
    private val flowMax = 6f

    private fun stageColor(action: AdvancedCurveProfile.StageAction): Int = when (action) {
        AdvancedCurveProfile.StageAction.BLOOM -> bloomColor
        AdvancedCurveProfile.StageAction.FLOW -> flowColor
        AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
        AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> pressureColor
    }

    private fun yForStage(stage: AdvancedCurveProfile.Stage): Float {
        if (stage.action == AdvancedCurveProfile.StageAction.BLOOM) return plotRect.bottom - dp(6f)
        val frac = if (stage.action == AdvancedCurveProfile.StageAction.FLOW) {
            (stage.targetTenths / 10f / flowMax).coerceIn(0f, 1f)
        } else {
            (stage.targetTenths / 10f / pressureMax).coerceIn(0f, 1f)
        }
        return plotRect.bottom - frac * plotRect.height()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stages = profile.stages
        if (stages.isEmpty()) return

        val overlay = actualOverlayTrace?.takeIf { showActualOverlay && it.samples.size >= 2 }
        val hasFlow = stages.any { it.action == AdvancedCurveProfile.StageAction.FLOW } ||
            (overlay?.hasFlowData == true)
        val leftPad = dp(34f)
        val rightPad = if (hasFlow) dp(34f) else dp(12f)
        val topPad = dp(24f)
        val bottomPad = dp(28f)
        plotRect.set(
            leftPad,
            topPad,
            (width - rightPad).coerceAtLeast(leftPad + dp(40f)),
            (height - bottomPad).coerceAtLeast(topPad + dp(40f)),
        )

        // Horizontal grid & dual Y-axis ticks
        textPaint.textSize = AppTextUnits.pixels(resources, 10f)
        textPaint.typeface = TaskTypography.face(context, 400)
        val fm = textPaint.fontMetrics
        strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
        strokePaint.strokeWidth = dp(1f)
        strokePaint.color = gridColor
        strokePaint.alpha = if (dark) 120 else 150
        for (i in 0..3) {
            val frac = i / 3f
            val y = plotRect.bottom - frac * plotRect.height()
            strokePaint.pathEffect = if (i == 0) null else DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
            canvas.drawLine(plotRect.left, y, plotRect.right, y, strokePaint)

            textPaint.color = style.muted
            textPaint.textAlign = Paint.Align.RIGHT
            val pVal = (pressureMax * frac).toInt()
            canvas.drawText("$pVal", plotRect.left - dp(6f), OpticalTextCentering.canvasBaseline(textPaint, y), textPaint)

            if (hasFlow) {
                textPaint.color = flowColor
                textPaint.textAlign = Paint.Align.LEFT
                val fVal = (flowMax * frac).toInt()
                canvas.drawText("$fVal", plotRect.right + dp(6f), OpticalTextCentering.canvasBaseline(textPaint, y), textPaint)
            }
        }
        // Axis unit captions
        textPaint.textSize = AppTextUnits.pixels(resources, 9.5f)
        textPaint.typeface = TaskTypography.face(context, 500)
        textPaint.color = pressureColor
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("bar", dp(4f), plotRect.top - dp(8f), textPaint)
        if (hasFlow) {
            textPaint.color = flowColor
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText("mL/s", width - dp(4f), plotRect.top - dp(8f), textPaint)
        }

        // Compute horizontal segment spans
        val n = stages.size
        if (stageLefts.size != n) {
            stageLefts = FloatArray(n)
            stageRights = FloatArray(n)
        }
        val weights = FloatArray(n) { idx ->
            val st = stages[idx]
            when {
                n > 8 -> 1f
                st.action == AdvancedCurveProfile.StageAction.BLOOM -> 0.72f
                idx == 0 && st.exitType == AdvancedCurveProfile.ExitConditionType.WEIGHT && st.exitValue <= 250 -> 0.75f
                else -> 1f
            }
        }
        val totalW = weights.sum().coerceAtLeast(1f)
        var curX = plotRect.left
        for (i in 0 until n) {
            val segW = (weights[i] / totalW) * plotRect.width()
            stageLefts[i] = curX
            stageRights[i] = if (i == n - 1) plotRect.right else curX + segW
            curX = stageRights[i]
        }

        // Draw recorded shot dashed backdrop strictly behind foreground stage fills, step lines, and dividers.
        if (overlay != null) {
            drawActualOverlay(canvas, overlay)
        }

        // Draw stage bands, step lines, and labels
        val compact = n > 6
        val sparseAxis = n > 6
        val stepPath = Path()
        for (i in 0 until n) {
            val st = stages[i]
            val x0 = stageLefts[i]
            val x1 = stageRights[i]
            val cx = (x0 + x1) / 2f
            val segW = x1 - x0
            val active = !readOnlyPreview && i == selectedStageIndex
            val color = stageColor(st.action)
            val y = yForStage(st)

            // Selected stage subtle highlight column
            if (active) {
                fillPaint.color = color
                fillPaint.alpha = if (dark) 36 else 24
                canvas.drawRect(x0, plotRect.top, x1, plotRect.bottom, fillPaint)
            }

            if (st.action == AdvancedCurveProfile.StageAction.BLOOM) {
                // Amber hatched pause zone
                fillPaint.color = bloomColor
                fillPaint.alpha = if (dark) 34 else 22
                canvas.drawRect(x0, plotRect.top, x1, plotRect.bottom, fillPaint)

                canvas.save()
                canvas.clipRect(x0, plotRect.top, x1, plotRect.bottom)
                hatchPaint.color = bloomColor
                hatchPaint.alpha = if (dark) 62 else 48
                val step = dp(10f)
                var hx = x0 - plotRect.height()
                while (hx < x1 + plotRect.height()) {
                    canvas.drawLine(hx, plotRect.bottom, hx + plotRect.height(), plotRect.top, hatchPaint)
                    hx += step
                }
                canvas.restore()

                if (!compact || active) {
                    textPaint.typeface = TaskTypography.face(context, 550)
                    textPaint.textSize = AppTextUnits.pixels(resources, if (compact) 9.5f else 10.5f)
                    textPaint.color = bloomColor
                    textPaint.textAlign = Paint.Align.CENTER
                    val bloomWord = context.getString(R.string.advanced_action_bloom)
                    val label = if (!compact && textPaint.measureText(bloomWord) <= segW - dp(2f)) bloomWord else "${st.exitValue}s"
                    if (active || textPaint.measureText(label) <= segW - dp(2f)) {
                        canvas.drawText(label, cx, OpticalTextCentering.canvasBaseline(textPaint, plotRect.centerY()), textPaint)
                    }
                }
            } else {
                // Area fill under target line
                fillPaint.color = color
                fillPaint.alpha = if (active) (if (dark) 64 else 42) else (if (dark) 32 else 22)
                canvas.drawRect(x0 + dp(0.5f), y, x1 - dp(0.5f), plotRect.bottom, fillPaint)

                // Top step stroke
                strokePaint.pathEffect = null
                strokePaint.color = color
                strokePaint.alpha = if (active) 255 else 220
                strokePaint.strokeWidth = dp(if (active) 3f else 2f)
                canvas.drawLine(x0 + dp(1f), y, x1 - dp(1f), y, strokePaint)

                // Connector to previous non-bloom stage
                if (i > 0 && stages[i - 1].action != AdvancedCurveProfile.StageAction.BLOOM) {
                    val prevY = yForStage(stages[i - 1])
                    strokePaint.strokeWidth = dp(1.4f)
                    strokePaint.alpha = 140
                    canvas.drawLine(x0, prevY, x0, y, strokePaint)
                }

                // Target value label above step line (suppressed in >6 stage overview to prevent overlap)
                val valStr = String.format(Locale.ROOT, "%.1f", st.targetTenths / 10.0)
                val unitStr = if (st.action == AdvancedCurveProfile.StageAction.FLOW) "mL/s" else "bar"
                val fullVal = if (compact) valStr else "$valStr $unitStr"
                textPaint.typeface = TaskTypography.face(context, if (active) 700 else 550)
                textPaint.textSize = AppTextUnits.pixels(resources, if (compact) 9.5f else 11f)
                textPaint.color = color
                textPaint.textAlign = Paint.Align.CENTER
                if (active || (!compact && textPaint.measureText(fullVal) <= segW - dp(2f))) {
                    val labelY = (y - dp(8f)).coerceAtLeast(plotRect.top + dp(10f))
                    canvas.drawText(if (active && !compact) "$valStr $unitStr" else fullVal, cx, labelY, textPaint)
                }

                // Drag handle circle on active stage (interactive editor only)
                if (active) {
                    fillPaint.color = style.surface
                    fillPaint.alpha = 255
                    canvas.drawCircle(cx, y, dp(6.5f), fillPaint)
                    strokePaint.pathEffect = null
                    strokePaint.color = color
                    strokePaint.alpha = 255
                    strokePaint.strokeWidth = dp(2.4f)
                    canvas.drawCircle(cx, y, dp(6.5f), strokePaint)
                }
            }

            // Stage divider line
            if (i > 0) {
                strokePaint.color = style.border
                strokePaint.alpha = if (dark) 110 else 140
                strokePaint.strokeWidth = dp(1f)
                strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(2.5f), dp(3.5f)), 0f)
                canvas.drawLine(x0, plotRect.top, x0, plotRect.bottom, strokePaint)
            }

            // Bottom exit condition / sparse stage index label
            val exitStr = formatExitShort(st, i, n)
            textPaint.typeface = TaskTypography.face(context, if (active) 700 else 400)
            textPaint.textSize = AppTextUnits.pixels(resources, if (compact) 9.5f else 10.5f)
            textPaint.color = if (active) style.ink else style.muted
            textPaint.textAlign = Paint.Align.CENTER
            val footY = OpticalTextCentering.canvasBaseline(textPaint, plotRect.bottom + dp(14f))
            if (!sparseAxis) {
                val displayFoot = if (textPaint.measureText(exitStr) <= segW - dp(2f)) exitStr
                else if (textPaint.measureText("#${i + 1}") <= segW) "#${i + 1}" else ""
                if (displayFoot.isNotEmpty()) {
                    canvas.drawText(displayFoot, cx, footY, textPaint)
                }
            } else {
                val showSparse = active || i == 0 || i == n - 1 || (i + 1) % 5 == 0
                // Avoid crowding next to last stage if n-1 is within 1 step of a multiple of 5
                val tooCloseToLast = !active && i != n - 1 && (n - 1 - i) <= 1
                if (showSparse && !tooCloseToLast) {
                    canvas.drawText("#${i + 1}", cx, footY, textPaint)
                }
            }
        }
        stepPath.reset()
    }

    private fun drawActualOverlay(canvas: Canvas, trace: ActualShotOverlayTrace) {
        val samples = trace.samples
        if (samples.size < 2) return
        canvas.save()
        canvas.clipRect(plotRect)

        // Pressure dashed trace (1.35dp, ~38% alpha, zero fill)
        overlayPath.reset()
        samples.forEachIndexed { idx, s ->
            val x = ActualOverlayAxisMapper.mapSampleX(
                elapsedMs = s.elapsedMs,
                trace = trace,
                stageLefts = stageLefts,
                stageRights = stageRights,
                plotLeft = plotRect.left,
                plotRight = plotRect.right,
            )
            val y = plotRect.bottom - (s.pressureBar / pressureMax).coerceIn(0f, 1f) * plotRect.height()
            if (idx == 0) overlayPath.moveTo(x, y) else overlayPath.lineTo(x, y)
        }
        overlayPaint.color = pressureColor
        overlayPaint.alpha = if (dark) 102 else 96
        canvas.drawPath(overlayPath, overlayPaint)

        // Flow dashed trace (1.35dp, ~37% alpha, zero fill)
        if (trace.hasFlowData) {
            overlayPath.reset()
            samples.forEachIndexed { idx, s ->
                val x = ActualOverlayAxisMapper.mapSampleX(
                    elapsedMs = s.elapsedMs,
                    trace = trace,
                    stageLefts = stageLefts,
                    stageRights = stageRights,
                    plotLeft = plotRect.left,
                    plotRight = plotRect.right,
                )
                val y = plotRect.bottom - (s.flowMlPerSecond / flowMax).coerceIn(0f, 1f) * plotRect.height()
                if (idx == 0) overlayPath.moveTo(x, y) else overlayPath.lineTo(x, y)
            }
            overlayPaint.color = flowColor
            overlayPaint.alpha = if (dark) 98 else 94
            canvas.drawPath(overlayPath, overlayPaint)
        }

        overlayPath.reset()
        canvas.restore()
    }

    private fun formatExitShort(stage: AdvancedCurveProfile.Stage, index: Int, total: Int): String = when (stage.exitType) {
        AdvancedCurveProfile.ExitConditionType.WEIGHT -> {
            val g = if (stage.exitValue % 100 == 0) "${stage.exitValue / 100}g"
            else String.format(Locale.ROOT, "%.1fg", stage.exitValue / 100.0)
            when {
                index == total - 1 -> "$g ✓"
                index == 0 && stage.exitValue <= 200 -> g
                else -> g
            }
        }
        AdvancedCurveProfile.ExitConditionType.TIME -> "${stage.exitValue}s"
        AdvancedCurveProfile.ExitConditionType.WATER -> {
            if (stage.exitValue % 10 == 0) "${stage.exitValue / 10}mL"
            else String.format(Locale.ROOT, "%.1fmL", stage.exitValue / 10.0)
        }
    }

    private fun stageAtX(x: Float): Int {
        for (i in stageLefts.indices) {
            if (x >= stageLefts[i] && x <= stageRights[i]) return i
        }
        return when {
            x < plotRect.left -> 0
            else -> (stageLefts.size - 1).coerceAtLeast(0)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (readOnlyPreview) return false
        val stages = profile.stages
        if (stages.isEmpty() || plotRect.width() <= 0f || plotRect.height() <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val idx = stageAtX(event.x)
                draggingStage = idx
                dragStartX = event.x
                dragStartY = event.y
                dragMoved = false
                lastDraggedTarget = stages[idx].targetTenths
                if (idx != selectedStageIndex) {
                    selectedStageIndex = idx
                    onStageTapped?.invoke(idx)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = draggingStage
                if (idx !in stages.indices) return false
                val st = stages[idx]
                if (st.action == AdvancedCurveProfile.StageAction.BLOOM) return true
                if (!dragMoved && abs(event.y - dragStartY) > dp(6f)) {
                    dragMoved = true
                }
                if (dragMoved) {
                    val frac = ((plotRect.bottom - event.y) / plotRect.height()).coerceIn(0f, 1f)
                    val snapped = if (st.action == AdvancedCurveProfile.StageAction.FLOW) {
                        val rawTenths = (frac * flowMax * 10f).roundToInt()
                        ((rawTenths + 1) / 2 * 2).coerceIn(10, 100)
                    } else {
                        val rawTenths = (frac * pressureMax * 10f).roundToInt()
                        ((rawTenths + 2) / 5 * 5).coerceIn(10, 120)
                    }
                    if (snapped != lastDraggedTarget) {
                        lastDraggedTarget = snapped
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onStageTargetDragged?.invoke(idx, snapped)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                draggingStage = -1
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
