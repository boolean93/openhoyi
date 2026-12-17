package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Time-proportional multi-pulse waveform preview for [CurveSequenceDocument].
 * Renders square-wave flow pours, drawdown baseline rests, temperature step markers,
 * and high-pressure (>2.0 bar) solenoid decompression warning highlights.
 */
internal class SequenceWaveformView(
    context: Context,
    private val style: TaskProductVisualStyle,
) : View(context) {
    private val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val chartTokens = ChartThemeTokens.resolve(style.studio, dark)
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        pathEffect = DashPathEffect(floatArrayOf(4f * resources.displayMetrics.density, 4f * resources.displayMetrics.density), 0f)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * resources.displayMetrics.density
        pathEffect = DashPathEffect(floatArrayOf(5f * resources.displayMetrics.density, 4f * resources.displayMetrics.density), 0f)
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TaskTypography.face(context, 550)
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TaskTypography.face(context, 400)
    }
    private val path = Path()
    private val fillPath = Path()
    private val cardRect = RectF()

    var sequence: CurveSequenceDocument? = null
        set(value) {
            field = value
            contentDescription = value?.let { CurveSequencePresentation.chartAccessibility(context, it) } ?: ""
            invalidate()
        }

    init {
        tag = "product/sequence/waveform"
        keepOwnBackdropTreatment()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val doc = sequence ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= dp(24f) || h <= dp(48f)) return

        // Solid plot card surface per UI translucency guidelines.
        cardRect.set(0f, 0f, w, h)
        val radius = dp(14f)
        framePaint.style = Paint.Style.FILL
        framePaint.color = style.surface
        canvas.drawRoundRect(cardRect, radius, radius, framePaint)
        framePaint.style = Paint.Style.STROKE
        framePaint.strokeWidth = dp(1f)
        framePaint.color = style.border
        canvas.drawRoundRect(
            cardRect.apply { inset(dp(0.5f), dp(0.5f)) },
            radius,
            radius,
            framePaint,
        )

        val headerPx = AppTextUnits.pixels(resources, 12.5f)
        val axisPx = AppTextUnits.pixels(resources, 11.5f)
        headerPaint.textSize = headerPx
        axisPaint.textSize = axisPx

        val padX = dp(14f)
        val topHeaderY = dp(12f) + headerPx
        val bottomAxisY = h - dp(10f)
        val plotTop = topHeaderY + dp(12f)
        val plotBottom = bottomAxisY - axisPx - dp(10f)
        val plotLeft = padX
        val plotRight = w - padX
        if (plotRight <= plotLeft + dp(16f) || plotBottom <= plotTop + dp(16f)) return

        val segments = doc.timelineSegments()
        if (segments.isEmpty()) return
        val totalSeconds = max(1f, segments.last().endSeconds)
        val peakTenths = max(20, segments.maxOf { it.targetTenths })
        val yCeiling = (peakTenths * 1.18f).coerceAtLeast(25f)

        // Header left: peak target; header right: rhythm summary
        val peakFlow = segments.filter { !it.isRest && it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
            .maxOfOrNull { it.targetTenths } ?: 0
        val peakPressure = segments.filter { !it.isRest && it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
            .maxOfOrNull { it.targetTenths } ?: 0
        val dominantFlow = peakFlow > 0
        val peakLabel = when {
            peakFlow > 0 && peakPressure > 0 ->
                String.format(Locale.ROOT, "%.1f mL/s · %.1f bar", peakFlow / 10.0, peakPressure / 10.0)
            peakFlow > 0 ->
                String.format(Locale.ROOT, "%.1f mL/s", peakFlow / 10.0)
            else ->
                String.format(Locale.ROOT, "%.1f bar", max(peakPressure, peakTenths) / 10.0)
        }
        val primaryInk = if (doc.hasHighPressureChannelingRisk) {
            if (dark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt()
        } else if (dominantFlow) {
            style.flowMetric
        } else {
            style.pressure
        }

        headerPaint.color = primaryInk
        headerPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(peakLabel, plotLeft, topHeaderY, headerPaint)

        val summaryLabel = CurveSequencePresentation.waveformHeadline(context, doc)
        headerPaint.color = style.muted
        headerPaint.textAlign = Paint.Align.RIGHT
        val maxSummaryWidth = (plotRight - plotLeft - headerPaint.measureText(peakLabel) - dp(12f)).coerceAtLeast(0f)
        if (maxSummaryWidth > dp(40f)) {
            val clipped = android.text.TextUtils.ellipsize(
                summaryLabel,
                android.text.TextPaint(headerPaint),
                maxSummaryWidth,
                android.text.TextUtils.TruncateAt.END,
            ).toString()
            canvas.drawText(clipped, plotRight, topHeaderY, headerPaint)
        }

        // Subtle horizontal gridlines (25%, 50%, 75%) + clear opaque baseline axis
        gridPaint.color = chartTokens.auxGridMajor
        for (fraction in listOf(0.25f, 0.5f, 0.75f)) {
            val gy = plotBottom - (plotBottom - plotTop) * fraction
            canvas.drawLine(plotLeft, gy, plotRight, gy, gridPaint)
        }
        framePaint.color = chartTokens.auxAxisStroke
        canvas.drawLine(plotLeft, plotBottom, plotRight, plotBottom, framePaint)

        fun xOf(sec: Float): Float = plotLeft + (plotRight - plotLeft) * (sec / totalSeconds).coerceIn(0f, 1f)
        fun yOf(tenths: Int): Float = plotBottom - (plotBottom - plotTop) * (tenths / yCeiling).coerceIn(0f, 1f)

        // Optional temperature change marker
        var previousTemp = segments.first().temperatureC
        for (seg in segments) {
            if (!seg.isRest && seg.temperatureC != previousTemp) {
                val mx = xOf(seg.startSeconds)
                val tempColor = if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
                markerPaint.color = ColorUtils.setAlphaComponent(tempColor, 190)
                canvas.drawLine(mx, plotTop, mx, plotBottom, markerPaint)
                axisPaint.color = tempColor
                axisPaint.textAlign = if (mx > (plotLeft + plotRight) * 0.7f) Paint.Align.RIGHT else Paint.Align.LEFT
                val offset = if (axisPaint.textAlign == Paint.Align.RIGHT) -dp(4f) else dp(4f)
                canvas.drawText("${seg.temperatureC}°C", mx + offset, plotTop + axisPx, axisPaint)
                previousTemp = seg.temperatureC
            }
        }

        // Draw filled active pours + continuous square-wave outline
        segments.filter { !it.isRest && it.targetTenths > 0 }.forEach { seg ->
            val x1 = xOf(seg.startSeconds)
            val x2 = xOf(seg.endSeconds)
            val yTop = yOf(seg.targetTenths)
            val segHighRisk = seg.unit == CurveStageParameters.Unit.PRESSURE_BAR &&
                seg.targetTenths > CurveSequenceDocument.HIGH_PRESSURE_WARNING_TENTHS_BAR
            val segColor = when {
                segHighRisk -> if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
                seg.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> style.flowMetric
                else -> style.pressure
            }
            fillPath.rewind()
            fillPath.moveTo(x1, plotBottom)
            fillPath.lineTo(x1, yTop)
            fillPath.lineTo(x2, yTop)
            fillPath.lineTo(x2, plotBottom)
            fillPath.close()
            fillPaint.color = ColorUtils.setAlphaComponent(segColor, if (dark) 52 else 36)
            canvas.drawPath(fillPath, fillPaint)
        }

        path.rewind()
        path.moveTo(xOf(0f), plotBottom)
        segments.forEach { seg ->
            val x1 = xOf(seg.startSeconds)
            val x2 = xOf(seg.endSeconds)
            val yLevel = yOf(if (seg.isRest) 0 else seg.targetTenths)
            path.lineTo(x1, yLevel)
            path.lineTo(x2, yLevel)
        }
        path.lineTo(xOf(totalSeconds), plotBottom)
        linePaint.color = primaryInk
        canvas.drawPath(path, linePaint)

        // Bottom time axis labels: 0 s, intermediate pour markers if roomy, and total duration
        axisPaint.color = style.muted
        axisPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("0 s", plotLeft, bottomAxisY, axisPaint)

        val endText = "${totalSeconds.roundToInt()} s"
        axisPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(endText, plotRight, bottomAxisY, axisPaint)

        // Draw subtle intermediate pour start ticks when space allows
        val pourStarts = segments.filter { !it.isRest && it.startSeconds > 1f }
            .map { it.startSeconds }
            .distinct()
        if (plotRight - plotLeft >= dp(220f)) {
            axisPaint.textAlign = Paint.Align.CENTER
            var lastDrawnX = plotLeft + dp(36f)
            val rightLimit = plotRight - dp(44f)
            for (sec in pourStarts) {
                val tx = xOf(sec)
                if (tx >= lastDrawnX + dp(38f) && tx <= rightLimit) {
                    canvas.drawText("${sec.roundToInt()} s", tx, bottomAxisY, axisPaint)
                    lastDrawnX = tx
                }
            }
        }
    }
}

internal object CurveSequencePresentation {
    fun modeLabel(context: Context, doc: CurveSequenceDocument): String =
        context.getString(
            if (doc.mode == CurveSequenceDocument.Mode.AUTO_POUR) R.string.sequence_mode_auto_pour
            else R.string.sequence_mode_custom_group
        )

    fun waveformHeadline(context: Context, doc: CurveSequenceDocument): String = when (doc.mode) {
        CurveSequenceDocument.Mode.AUTO_POUR -> {
            val c = requireNotNull(doc.autoPour)
            context.getString(
                R.string.sequence_waveform_auto_summary,
                c.pours,
                c.cycleEverySeconds,
                doc.totalPlannedWaterMl,
            )
        }
        CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
            context.getString(
                R.string.sequence_waveform_group_summary,
                doc.totalRunsCount,
                doc.totalPlannedWaterMl,
                doc.estimatedTotalSeconds,
            )
        }
    }

    fun ratioText(doc: CurveSequenceDocument): String? {
        val doseTenths = doc.effectiveDoseTenthsGram ?: return null
        if (doseTenths <= 0) return null
        val ratio = doc.totalPlannedWaterMl * 10.0 / doseTenths
        return String.format(Locale.ROOT, "1:%.1f", ratio)
    }

    fun howItRunsLines(context: Context, doc: CurveSequenceDocument): List<String> = buildList {
        when (doc.mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> {
                val c = requireNotNull(doc.autoPour)
                val pourSec = c.pourDurationSeconds(1.coerceAtMost(c.pours - 1))
                val firstText = if (c.firstPourMl != null && c.firstPourMl != c.waterPerPourMl) {
                    context.getString(R.string.sequence_how_first_custom, c.effectiveFirstPourMl, c.pourDurationSeconds(0))
                } else {
                    context.getString(R.string.sequence_how_first_same, c.waterPerPourMl, pourSec)
                }
                add(
                    if (c.firstCycleSeconds != null && c.firstCycleSeconds != c.cycleEverySeconds) {
                        context.getString(
                            R.string.sequence_how_auto_rhythm_bloom,
                            c.pours,
                            firstText,
                            c.firstCycleSeconds,
                            c.cycleEverySeconds,
                            doc.totalPlannedWaterMl,
                            ratioText(doc) ?: "—",
                        )
                    } else {
                        context.getString(
                            R.string.sequence_how_auto_rhythm,
                            c.pours,
                            firstText,
                            c.cycleEverySeconds,
                            doc.totalPlannedWaterMl,
                            ratioText(doc) ?: "—",
                        )
                    }
                )
                add(context.getString(R.string.sequence_how_dripper_setup))
                doc.brewNote?.takeIf { it.isNotBlank() }?.let(::add)
                    ?: CurveSequenceCatalog.preparationNoteRes(doc)?.let { add(context.getString(it)) }
                val tempSec = c.temperatureChangeSeconds
                if (c.laterTemperatureC != null && c.laterTemperatureC != c.startTemperatureC && tempSec != null) {
                    add(
                        context.getString(
                            R.string.sequence_how_temp_step,
                            c.startTemperatureC,
                            c.laterTemperatureC,
                            c.changeAtPour,
                            tempSec,
                        )
                    )
                    add(context.getString(R.string.sequence_how_temp_residual, c.laterTemperatureC))
                } else {
                    add(context.getString(R.string.sequence_how_temp_constant, c.startTemperatureC))
                }
            }
            CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
                val g = requireNotNull(doc.customGroup)
                add(
                    context.getString(
                        R.string.sequence_how_group_rhythm,
                        g.steps.size,
                        doc.totalRunsCount,
                        doc.totalPlannedWaterMl,
                        doc.estimatedTotalSeconds,
                    )
                )
                doc.effectiveDoseTenthsGram?.let { doseTenths ->
                    add(
                        context.getString(
                            R.string.sequence_how_dose_ratio,
                            String.format(Locale.ROOT, "%.1f", doseTenths / 10.0),
                            ratioText(doc) ?: "—",
                        )
                    )
                }
                add(context.getString(R.string.sequence_how_dripper_setup))
                doc.brewNote?.takeIf { it.isNotBlank() }?.let(::add)
                val minTemp = doc.minTemperatureC
                val maxTemp = doc.maxTemperatureC
                if (minTemp != maxTemp) {
                    val tempFlow = doc.buildRuns().map { "${it.desiredTemperatureC}°C" }.joinToString(" → ")
                    add(context.getString(R.string.sequence_how_group_temp_sequence, minTemp, maxTemp, tempFlow))
                    if (doc.initialTemperatureC != doc.finalTemperatureC) {
                        add(context.getString(R.string.sequence_how_temp_residual, doc.finalTemperatureC))
                    }
                } else {
                    add(context.getString(R.string.sequence_how_temp_constant, doc.initialTemperatureC))
                }
            }
        }
        if (doc.targetHundredthsGram > 0) {
            add(
                context.getString(
                    R.string.sequence_how_scale_cutoff,
                    String.format(Locale.ROOT, "%.1f", doc.targetHundredthsGram / 100.0),
                )
            )
        }
    }

    fun decompressionNotice(context: Context, doc: CurveSequenceDocument): String =
        if (doc.hasHighPressureChannelingRisk) {
            context.getString(
                R.string.sequence_warning_high_pressure_channeling,
                String.format(Locale.ROOT, "%.1f", doc.maxPressureTenthsBar / 10.0),
            )
        } else {
            context.getString(R.string.sequence_notice_low_pressure_scope)
        }

    fun chartAccessibility(context: Context, doc: CurveSequenceDocument): String =
        "${doc.name} · ${waveformHeadline(context, doc)} · ${doc.estimatedTotalSeconds} s"
}
