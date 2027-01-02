package io.openhoyi.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders a monochrome espresso shot card onto any [Canvas] (on-screen preview, 1-bit ESC/POS bitmap,
 * high-resolution PNG share image, or vector [android.graphics.pdf.PdfDocument] page).
 *
 * Uses pure black strokes with distinct dash patterns (`——`, `— —`, `······`, `—·—`) so every curve
 * remains unambiguously distinguishable on black-and-white thermal paper.
 */
internal object ShotReceiptRenderer {
    data class Labels(
        val leftAxisTitle: String,
        val rightAxisTitle: String,
        val legendPressure: String,
        val legendWaterFlow: String,
        val legendScaleFlow: String,
        val legendScaleWeight: String,
        val legendTemp: String,
        val noSamples: String,
        val sectionDateTime: String,
        val sectionProfile: String,
        val sectionMetrics: String,
        val sectionGrindTemp: String,
        val sectionBean: String,
        val sectionBeanFlavor: String,
        val sectionRecipeInfo: String,
        val sectionTaste: String,
        val fieldDose: String,
        val fieldYield: String,
        val fieldDuration: String,
        val fieldCoverage: String,
        val fieldWater: String,
        val fieldGrind: String,
        val fieldTemp: String,
    ) {
        companion object {
            fun from(context: Context) = Labels(
                leftAxisTitle = context.getString(R.string.shot_print_axis_pressure_flow),
                rightAxisTitle = context.getString(R.string.shot_print_axis_temp),
                legendPressure = context.getString(R.string.shot_print_legend_pressure),
                legendWaterFlow = context.getString(R.string.shot_print_legend_water_flow),
                legendScaleFlow = context.getString(R.string.shot_print_legend_scale_flow),
                legendScaleWeight = context.getString(R.string.shot_print_legend_scale_weight),
                legendTemp = context.getString(R.string.shot_print_legend_temp),
                noSamples = context.getString(R.string.history_no_samples),
                sectionDateTime = context.getString(R.string.shot_print_section_datetime),
                sectionProfile = context.getString(R.string.shot_print_section_profile),
                sectionMetrics = context.getString(R.string.shot_print_section_metrics),
                sectionGrindTemp = context.getString(R.string.shot_print_section_grind_temp),
                sectionBean = context.getString(R.string.journal_bean),
                sectionBeanFlavor = context.getString(R.string.shot_print_section_bean_flavor),
                sectionRecipeInfo = context.getString(R.string.shot_print_section_recipe_info),
                sectionTaste = context.getString(R.string.shot_print_section_taste),
                fieldDose = context.getString(R.string.shot_print_field_dose),
                fieldYield = context.getString(R.string.shot_print_field_yield),
                fieldDuration = context.getString(R.string.shot_print_field_duration),
                fieldCoverage = context.getString(R.string.shot_print_field_coverage),
                fieldWater = context.getString(R.string.shot_print_field_water),
                fieldGrind = context.getString(R.string.shot_print_field_grind),
                fieldTemp = context.getString(R.string.shot_print_field_temp),
            )
        }
    }

    internal data class PlannedStageMarkerTag(
        val stageIndex: Int,
        val tag: String,
        val lineX: Float,
        val boxLeft: Float,
        val boxRight: Float,
        val textX: Float,
    )

    /**
     * Pure horizontal collision-avoidance planner for thermal receipt stage cut tags (`#1`, `#2`, ...),
     * matching [ShotShareCardRenderer]'s minimum horizontal spacing strategy so consecutive close
     * stage switches never overlap on 58mm or 80mm paper.
     */
    internal fun planStageMarkerTags(
        stageMarkersMs: List<Long>,
        plotLeft: Float,
        plotRight: Float,
        maxTimeSec: Float,
        compact: Boolean,
        measureTagWidth: (String) -> Float,
    ): List<PlannedStageMarkerTag> {
        val safeMax = maxTimeSec.coerceAtLeast(1f)
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val padH = if (compact) 3f else 4f
        val minGap = if (compact) 8f else 10f
        val edgeInset = if (compact) 3f else 4f
        val lineOffset = if (compact) 3f else 4f
        val placed = mutableListOf<PlannedStageMarkerTag>()
        var lastBoxRight = Float.NEGATIVE_INFINITY
        stageMarkersMs.forEachIndexed { idx, ms ->
            val sec = ms / 1000f
            if (sec in 0f..safeMax) {
                val mx = plotLeft + (sec / safeMax).coerceIn(0f, 1f) * plotW
                val tag = "#${idx + 1}"
                val tagW = measureTagWidth(tag)
                val boxLeft = (mx + lineOffset).coerceAtLeast(plotLeft + edgeInset)
                val boxRight = boxLeft + tagW + padH * 2f
                if (boxLeft >= lastBoxRight + minGap && boxRight <= plotRight - edgeInset) {
                    placed += PlannedStageMarkerTag(
                        stageIndex = idx,
                        tag = tag,
                        lineX = mx,
                        boxLeft = boxLeft,
                        boxRight = boxRight,
                        textX = boxLeft + padH,
                    )
                    lastBoxRight = boxRight
                }
            }
        }
        return placed
    }

    fun renderBitmap(
        context: Context,
        model: ShotPrintModel,
        paper: ThermalPaperSpec,
        scaleFactor: Float = 1f,
        forThermalThreshold: Boolean = false,
    ): Bitmap {
        val w = (paper.canvasWidthPx * scaleFactor).roundToInt().coerceAtLeast(1)
        val h = (paper.canvasHeightPx * scaleFactor).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.save()
        canvas.scale(scaleFactor, scaleFactor)
        draw(context, canvas, model, paper, Labels.from(context), thermalBinary = forThermalThreshold)
        canvas.restore()
        return bitmap
    }

    fun draw(
        context: Context,
        canvas: Canvas,
        model: ShotPrintModel,
        paper: ThermalPaperSpec,
        labels: Labels = Labels.from(context),
        thermalBinary: Boolean = false,
    ) {
        val width = paper.canvasWidthPx.toFloat()
        val height = paper.canvasHeightPx.toFloat()
        val compact = paper == ThermalPaperSpec.PAPER_58MM
        val antiAlias = !thermalBinary

        val paperPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
        canvas.drawRect(0f, 0f, width, height, paperPaint)

        val regularFace = TaskTypography.face(context, 400)
        val mediumFace = TaskTypography.face(context, 500)

        val axisPaint = Paint(if (antiAlias) Paint.ANTI_ALIAS_FLAG else 0).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = if (compact) 1.5f else 1.8f
        }
        val gridPaint = Paint(if (antiAlias) Paint.ANTI_ALIAS_FLAG else 0).apply {
            color = if (thermalBinary) Color.BLACK else Color.parseColor("#666666")
            style = Paint.Style.STROKE
            strokeWidth = 1.0f
            pathEffect = DashPathEffect(if (thermalBinary) floatArrayOf(2f, 6f) else floatArrayOf(3f, 5f), 0f)
        }
        val dividerPaint = Paint(if (antiAlias) Paint.ANTI_ALIAS_FLAG else 0).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
        }
        val subDividerPaint = Paint(if (antiAlias) Paint.ANTI_ALIAS_FLAG else 0).apply {
            color = if (thermalBinary) Color.BLACK else Color.parseColor("#555555")
            style = Paint.Style.STROKE
            strokeWidth = 1.0f
            pathEffect = DashPathEffect(floatArrayOf(3f, 5f), 0f)
        }

        val tickText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = regularFace
            textSize = if (compact) 15.5f else 17.5f
        }
        val axisLabelText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = regularFace
            textSize = if (compact) 15f else 17f
        }
        val legendText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = regularFace
            textSize = if (compact) 14.5f else 16.5f
        }
        val brandText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = mediumFace
            textSize = if (compact) 14.5f else 16.5f
            letterSpacing = 0.04f
        }

        // Geometry constants scaled per paper roll width
        val plotLeft = if (compact) 64f else 86f
        val plotTop = if (compact) 28f else 38f
        val plotRight = if (compact) 492f else 678f
        val plotBottom = if (compact) 270f else 420f
        val dividerX = if (compact) 578f else 780f
        val legendY = if (compact) 324f else 492f
        val brandY = if (compact) 362f else 544f

        val plotRect = RectF(plotLeft, plotTop, plotRight, plotBottom)

        // Horizontal grid & left/right Y ticks
        var leftTick = 0
        while (leftTick <= model.leftAxisMax) {
            val fraction = leftTick.toFloat() / model.leftAxisMax.toFloat()
            val y = plotBottom - fraction * plotRect.height()
            if (leftTick > 0 && leftTick < model.leftAxisMax) {
                canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
            }
            canvas.drawLine(plotLeft - 5f, y, plotLeft, y, axisPaint)
            val label = leftTick.toString()
            val tw = tickText.measureText(label)
            canvas.drawText(label, plotLeft - 9f - tw, y + tickText.textSize * 0.34f, tickText)
            leftTick += model.leftTickStep
        }

        var tempTick = model.tempAxisLow
        val tempSpan = (model.tempAxisHigh - model.tempAxisLow).coerceAtLeast(1).toFloat()
        while (tempTick <= model.tempAxisHigh) {
            val fraction = (tempTick - model.tempAxisLow) / tempSpan
            val y = plotBottom - fraction * plotRect.height()
            canvas.drawLine(plotRight, y, plotRight + 5f, y, axisPaint)
            val label = "$tempTick°"
            canvas.drawText(label, plotRight + 8f, y + tickText.textSize * 0.34f, tickText)
            tempTick += model.tempTickStep
        }

        // Vertical grid & bottom time X ticks
        var secTick = 0
        while (secTick <= model.timeAxisMaxSeconds) {
            val fraction = secTick.toFloat() / model.timeAxisMaxSeconds.toFloat()
            val x = plotLeft + fraction * plotRect.width()
            if (secTick > 0 && secTick < model.timeAxisMaxSeconds) {
                canvas.drawLine(x, plotTop, x, plotBottom, gridPaint)
            }
            canvas.drawLine(x, plotBottom, x, plotBottom + 5f, axisPaint)
            val label = if (secTick == model.timeAxisMaxSeconds) "${secTick}s" else secTick.toString()
            val tw = tickText.measureText(label)
            canvas.drawText(label, x - tw / 2f, plotBottom + tickText.textSize + 7f, tickText)
            secTick += model.timeTickStepSeconds
        }

        // Plot frame
        canvas.drawRect(plotRect, axisPaint)

        // Symmetrical rotated left & right Y-axis titles
        val axisCenterY = (plotTop + plotBottom) / 2f
        val leftTitleX = if (compact) 18f else 24f
        canvas.save()
        canvas.rotate(-90f, leftTitleX, axisCenterY)
        val leftTitleW = axisLabelText.measureText(labels.leftAxisTitle)
        canvas.drawText(
            labels.leftAxisTitle,
            leftTitleX - leftTitleW / 2f,
            axisCenterY + axisLabelText.textSize * 0.34f,
            axisLabelText,
        )
        canvas.restore()

        val rightTitleX = dividerX - (if (compact) 18f else 22f)
        canvas.save()
        canvas.rotate(-90f, rightTitleX, axisCenterY)
        val rightTitleW = axisLabelText.measureText(labels.rightAxisTitle)
        canvas.drawText(
            labels.rightAxisTitle,
            rightTitleX - rightTitleW / 2f,
            axisCenterY + axisLabelText.textSize * 0.34f,
            axisLabelText,
        )
        canvas.restore()

        // Four distinct monochrome curve stroke styles
        val pressurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = if (compact) 2.3f else 2.8f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val waterFlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = if (compact) 1.9f else 2.3f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.BUTT
            pathEffect = DashPathEffect(if (compact) floatArrayOf(10f, 6f) else floatArrayOf(13f, 7f), 0f)
        }
        val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = if (compact) 2.0f else 2.4f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(if (compact) floatArrayOf(2.5f, 5.5f) else floatArrayOf(3.2f, 6.4f), 0f)
        }
        val tempPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = if (compact) 1.8f else 2.1f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.BUTT
            pathEffect = DashPathEffect(
                if (compact) floatArrayOf(10f, 4.5f, 2.5f, 4.5f) else floatArrayOf(13f, 5f, 3f, 5f),
                0f,
            )
        }

        if (model.hasChartSamples) {
            canvas.save()
            canvas.clipRect(plotRect)
            if (model.stageMarkersMs.isNotEmpty()) {
                val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    style = Paint.Style.STROKE
                    strokeWidth = if (compact) 1.2f else 1.4f
                    pathEffect = DashPathEffect(if (compact) floatArrayOf(3f, 4f) else floatArrayOf(4f, 5f), 0f)
                }
                val tagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    typeface = mediumFace
                    textSize = if (compact) 11.5f else 13f
                }
                val tagFm = tagPaint.fontMetrics
                val maxTime = model.timeAxisMaxSeconds.toFloat().coerceAtLeast(1f)
                model.stageMarkersMs.forEach { ms ->
                    val sec = ms / 1000f
                    if (sec in 0f..maxTime) {
                        val mx = plotRect.left + (sec / maxTime).coerceIn(0f, 1f) * plotRect.width()
                        canvas.drawLine(mx, plotRect.top, mx, plotRect.bottom, markerPaint)
                    }
                }
                val plannedTags = planStageMarkerTags(
                    stageMarkersMs = model.stageMarkersMs,
                    plotLeft = plotRect.left,
                    plotRight = plotRect.right,
                    maxTimeSec = maxTime,
                    compact = compact,
                    measureTagWidth = tagPaint::measureText,
                )
                plannedTags.forEach { item ->
                    val tagRect = RectF(
                        item.boxLeft,
                        plotRect.top + 2f,
                        item.boxRight,
                        plotRect.top + 2f + (tagFm.descent - tagFm.ascent) + 2f,
                    )
                    canvas.drawRect(tagRect, paperPaint)
                    canvas.drawText(item.tag, item.textX, plotRect.top + 3f - tagFm.ascent, tagPaint)
                }
            }
            drawSegments(canvas, model.pressureSegments, ChartMetric.PRESSURE, plotRect, model.timeAxisMaxSeconds.toFloat(), 0f, model.leftAxisMax.toFloat(), pressurePaint, model.nonBrewingBreakSec)
            drawSegments(canvas, model.waterFlowSegments, ChartMetric.WATER_FLOW, plotRect, model.timeAxisMaxSeconds.toFloat(), 0f, model.leftAxisMax.toFloat(), waterFlowPaint, model.nonBrewingBreakSec)
            if (model.scaleKind != SecondaryScaleKind.NONE) {
                val scaleMetric = if (model.scaleKind == SecondaryScaleKind.SCALE_FLOW_GPS) ChartMetric.FLOW else ChartMetric.WEIGHT
                drawSegments(canvas, model.scaleSegments, scaleMetric, plotRect, model.timeAxisMaxSeconds.toFloat(), 0f, model.leftAxisMax.toFloat(), scalePaint, model.nonBrewingBreakSec)
            }
            drawSegments(canvas, model.temperatureSegments, ChartMetric.TEMPERATURE, plotRect, model.timeAxisMaxSeconds.toFloat(), model.tempAxisLow.toFloat(), model.tempAxisHigh.toFloat(), tempPaint, model.nonBrewingBreakSec)
            canvas.restore()
        } else {
            val emptyW = axisLabelText.measureText(labels.noSamples)
            canvas.drawText(
                labels.noSamples,
                plotRect.centerX() - emptyW / 2f,
                plotRect.centerY() + axisLabelText.textSize * 0.35f,
                axisLabelText,
            )
        }

        // Unconfirmed status badge inside top-right of plot when applicable
        model.statusBadge?.let { status ->
            val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = mediumFace
                textSize = if (compact) 14f else 16f
            }
            val bw = badgePaint.measureText(status)
            val padH = 8f
            val padV = 5f
            val box = RectF(
                plotRight - bw - padH * 2 - 8f,
                plotTop + 8f,
                plotRight - 8f,
                plotTop + 8f + badgePaint.textSize + padV * 2,
            )
            canvas.drawRect(box, paperPaint)
            canvas.drawRect(box, axisPaint)
            canvas.drawText(status, box.left + padH, box.bottom - padV - 2f, badgePaint)
        }

        // Legend row under X-axis
        val legendItems = buildList {
            add(pressurePaint to labels.legendPressure)
            add(waterFlowPaint to labels.legendWaterFlow)
            when (model.scaleKind) {
                SecondaryScaleKind.SCALE_FLOW_GPS -> add(scalePaint to labels.legendScaleFlow)
                SecondaryScaleKind.SCALE_WEIGHT_GRAMS -> add(scalePaint to labels.legendScaleWeight)
                SecondaryScaleKind.NONE -> Unit
            }
            add(tempPaint to labels.legendTemp)
        }
        val baseSampleLen = if (compact) 20f else 28f
        val sampleGap = if (compact) 5f else 6f
        val baseItemGap = if (compact) 10f else 16f
        val maxLegendSpan = (dividerX - plotLeft - 10f).coerceAtLeast(120f)
        val rawTextWidth = legendItems.sumOf { (_, text) -> legendText.measureText(text).toDouble() }.toFloat()
        val rawTotalWidth = rawTextWidth + legendItems.size * (baseSampleLen + sampleGap) +
            (legendItems.size - 1).coerceAtLeast(0) * baseItemGap
        val compactFactor = if (rawTotalWidth > maxLegendSpan) (maxLegendSpan / rawTotalWidth).coerceIn(0.75f, 1f) else 1f
        val sampleLen = baseSampleLen * compactFactor
        val itemGap = baseItemGap * compactFactor
        var legendCursorX = plotLeft
        for ((paint, text) in legendItems) {
            val path = Path().apply {
                moveTo(legendCursorX, legendY - legendText.textSize * 0.32f)
                lineTo(legendCursorX + sampleLen, legendText.textSize * -0.32f + legendY)
            }
            canvas.drawPath(path, paint)
            legendCursorX += sampleLen + sampleGap
            canvas.drawText(text, legendCursorX, legendY, legendText)
            legendCursorX += legendText.measureText(text) + itemGap
        }

        // Brand + optional store signature footer
        val footerBrand = if (model.shopSignature != null) "OPENHOYI  ·  ${model.shopSignature}" else "OPENHOYI"
        val maxBrandW = dividerX - plotLeft - 12f
        val clippedBrand = TextUtils.ellipsize(footerBrand, brandText, maxBrandW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(clippedBrand, plotLeft, brandY, brandText)

        // Vertical separator between chart & editorial metadata
        canvas.drawLine(dividerX, plotTop - 6f, dividerX, height - (if (compact) 18f else 24f), dividerPaint)

        // Right editorial metadata zone
        val metaTop = plotTop - 4f
        val metaBottom = height - (if (compact) 18f else 24f)
        if (compact) {
            drawCompactMetadata(
                canvas = canvas,
                model = model,
                labels = labels,
                left = dividerX + 16f,
                right = width - 18f,
                top = metaTop,
                bottom = metaBottom,
                regularFace = regularFace,
                mediumFace = mediumFace,
            )
        } else {
            drawWideMetadata(
                canvas = canvas,
                model = model,
                labels = labels,
                left = dividerX + 20f,
                right = width - 22f,
                top = metaTop,
                bottom = metaBottom,
                regularFace = regularFace,
                mediumFace = mediumFace,
                subDividerPaint = subDividerPaint,
            )
        }
    }

    private fun drawWideMetadata(
        canvas: Canvas,
        model: ShotPrintModel,
        labels: Labels,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        regularFace: android.graphics.Typeface,
        mediumFace: android.graphics.Typeface,
        subDividerPaint: Paint,
    ) {
        val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = mediumFace
            textSize = 19.5f
            letterSpacing = 0.02f
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = regularFace
            textSize = 17.5f
        }
        val storyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = regularFace
            textSize = 16.5f
        }

        val hasStoryColumn = model.beanName != null || model.beanFlavor != null ||
            model.recipeHeadline != null || model.recipeAdvice != null || model.tastingNote != null

        val col1Left = left
        val col1Width = if (hasStoryColumn) 196f else (right - left)
        var y1 = top

        y1 = drawSectionBlock(
            canvas, labels.sectionDateTime, "${model.dateLine}\n${model.timeLine}",
            col1Left, y1, col1Width, bottom, headingPaint, bodyPaint, maxLines = 2,
        )
        y1 = drawSectionBlock(
            canvas, labels.sectionProfile, model.curveTitle,
            col1Left, y1 + 12f, col1Width, bottom, headingPaint, bodyPaint, maxLines = 3,
        )

        val metricLines = buildList {
            model.doseGrams?.let { add("${labels.fieldDose}: $it") }
            val yieldWithRatio = when {
                model.yieldGrams != null && model.ratioText != null -> "${model.yieldGrams} (${model.ratioText})"
                model.yieldGrams != null -> model.yieldGrams
                else -> "—"
            }
            add("${labels.fieldYield}: $yieldWithRatio")
            val durLabel = if (model.durationIsCoverage) labels.fieldCoverage else labels.fieldDuration
            add("$durLabel: ${model.durationSeconds ?: "—"}")
            model.waterMl?.let { add("${labels.fieldWater}: $it") }
        }.joinToString("\n")
        y1 = drawSectionBlock(
            canvas, labels.sectionMetrics, metricLines,
            col1Left, y1 + 12f, col1Width, bottom, headingPaint, bodyPaint, maxLines = 5,
        )

        val grindTempLines = buildList {
            model.grindSetting?.let { add("${labels.fieldGrind}: $it") }
            model.temperatureSummary?.let { add("${labels.fieldTemp}: $it") }
        }
        if (grindTempLines.isNotEmpty() && y1 + 42f <= bottom) {
            drawSectionBlock(
                canvas, labels.sectionGrindTemp, grindTempLines.joinToString("\n"),
                col1Left, y1 + 12f, col1Width, bottom, headingPaint, bodyPaint, maxLines = 3,
            )
        }

        if (!hasStoryColumn) return

        val subDivX = col1Left + col1Width + 12f
        canvas.drawLine(subDivX, top + 2f, subDivX, bottom, subDividerPaint)

        val col2Left = subDivX + 14f
        val col2Width = (right - col2Left).coerceAtLeast(80f)
        var y2 = top

        if (model.beanName != null) {
            y2 = drawSectionBlock(
                canvas, labels.sectionBean, model.beanName,
                col2Left, y2, col2Width, bottom, headingPaint, bodyPaint, maxLines = 2,
            ) + 10f
        }

        val recipeText = listOfNotNull(model.recipeHeadline, model.recipeAdvice).joinToString("\n")
        val hasRecipe = recipeText.isNotBlank()
        val hasTaste = model.tastingNote != null

        if (model.beanFlavor != null && y2 + 42f <= bottom) {
            val reserveBelow = (if (hasRecipe) 92f else 0f) + (if (hasTaste) 92f else 0f)
            val flavorBottom = (bottom - reserveBelow).coerceAtLeast(y2 + 68f)
            y2 = drawSectionBlock(
                canvas, labels.sectionBeanFlavor, model.beanFlavor,
                col2Left, y2, col2Width, min(bottom, flavorBottom), headingPaint, storyPaint, maxLines = 3,
            ) + 10f
        }

        if (hasRecipe && y2 + 44f <= bottom) {
            val reserveForTaste = if (hasTaste) 108f else 0f
            val recipeBottom = (bottom - reserveForTaste).coerceAtLeast(y2 + 56f)
            y2 = drawSectionBlock(
                canvas, labels.sectionRecipeInfo, recipeText,
                col2Left, y2, col2Width, min(bottom, recipeBottom), headingPaint, storyPaint, maxLines = 8,
            ) + 10f
        }

        if (hasTaste && y2 + 42f <= bottom) {
            drawSectionBlock(
                canvas, labels.sectionTaste, model.tastingNote,
                col2Left, y2, col2Width, bottom, headingPaint, storyPaint, maxLines = 6,
            )
        }
    }

    private fun drawCompactMetadata(
        canvas: Canvas,
        model: ShotPrintModel,
        labels: Labels,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        regularFace: android.graphics.Typeface,
        mediumFace: android.graphics.Typeface,
    ) {
        val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = mediumFace
            textSize = 18.5f
            letterSpacing = 0.02f
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = regularFace
            textSize = 16.8f
        }
        val width = (right - left).coerceAtLeast(80f)
        var y = top

        y = drawSectionBlock(
            canvas, model.curveTitle, "${model.dateLine} ${model.timeLine}",
            left, y, width, bottom, headingPaint, bodyPaint, maxLines = 2, headingMaxLines = 2,
        )

        val specs = buildList {
            val dosePart = model.doseGrams?.let { "${labels.fieldDose} $it · " }.orEmpty()
            val yieldPart = model.yieldGrams ?: "—"
            val ratioPart = model.ratioText?.let { " ($it)" }.orEmpty()
            add("$dosePart${labels.fieldYield} $yieldPart$ratioPart")
            val durLabel = if (model.durationIsCoverage) labels.fieldCoverage else labels.fieldDuration
            val tempPart = model.temperatureSummary?.let { " · $it" }.orEmpty()
            add("$durLabel ${model.durationSeconds ?: "—"}$tempPart")
            val beanGrind = listOfNotNull(
                model.beanName,
                model.grindSetting?.let { "${labels.fieldGrind} $it" },
            ).joinToString(" · ")
            if (beanGrind.isNotBlank()) add(beanGrind)
        }.joinToString("\n")
        y = drawSectionBlock(
            canvas, labels.sectionMetrics, specs,
            left, y + 12f, width, bottom, headingPaint, bodyPaint, maxLines = 4,
        )

        val candidates = compactSummaryBlocks(model, labels)
        if (candidates.isNotEmpty() && y + 40f <= bottom) {
            val startY = y + 10f
            val remaining = bottom - startY
            if (candidates.size == 1 || remaining < 104f) {
                val (sectionTitle, text) = candidates.first()
                drawSectionBlock(
                    canvas, sectionTitle, text,
                    left, startY, width, bottom, headingPaint, bodyPaint, maxLines = 4,
                )
            } else {
                val firstCap = (startY + remaining * 0.54f).coerceAtLeast(startY + 48f)
                val (firstTitle, firstText) = candidates[0]
                val nextY = drawSectionBlock(
                    canvas, firstTitle, firstText,
                    left, startY, width, min(bottom, firstCap), headingPaint, bodyPaint, maxLines = 3,
                ) + 8f
                if (nextY + 38f <= bottom) {
                    val (secondTitle, secondText) = candidates[1]
                    drawSectionBlock(
                        canvas, secondTitle, secondText,
                        left, nextY, width, bottom, headingPaint, bodyPaint, maxLines = 2,
                    )
                }
            }
        }
    }

    internal fun compactSummaryBlocks(
        model: ShotPrintModel,
        labels: Labels,
    ): List<Pair<String, String>> {
        val orderedKinds = buildList {
            add(model.compactPriority)
            listOf(
                CompactTextPriority.BEAN_FLAVOR,
                CompactTextPriority.TASTING_NOTE,
                CompactTextPriority.RECIPE_INFO,
            ).forEach { kind -> if (kind != model.compactPriority) add(kind) }
        }
        return orderedKinds.mapNotNull { kind ->
            when (kind) {
                CompactTextPriority.BEAN_FLAVOR -> model.beanFlavor?.takeIf(String::isNotBlank)?.let {
                    labels.sectionBeanFlavor to it
                }
                CompactTextPriority.TASTING_NOTE -> model.tastingNote?.takeIf(String::isNotBlank)?.let {
                    labels.sectionTaste to it
                }
                CompactTextPriority.RECIPE_INFO -> (model.recipeAdvice ?: model.recipeHeadline)
                    ?.takeIf(String::isNotBlank)?.let { labels.sectionRecipeInfo to it }
            }
        }
    }

    private fun drawSectionBlock(
        canvas: Canvas,
        heading: String,
        body: String,
        x: Float,
        topY: Float,
        maxWidth: Float,
        bottomLimit: Float,
        headingPaint: TextPaint,
        bodyPaint: TextPaint,
        maxLines: Int,
        headingMaxLines: Int = 1,
    ): Float {
        if (topY >= bottomLimit - headingPaint.textSize) return topY
        val w = maxWidth.roundToInt().coerceAtLeast(40)
        val headingLayout = StaticLayout.Builder.obtain(heading, 0, heading.length, headingPaint, w)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setMaxLines(headingMaxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        canvas.save()
        canvas.translate(x, topY)
        headingLayout.draw(canvas)
        canvas.restore()

        val bodyTop = topY + headingLayout.height + 4f
        val remainingHeight = bottomLimit - bodyTop
        if (remainingHeight < bodyPaint.textSize) return bodyTop
        val lineHeightEstimate = bodyPaint.textSize * 1.32f
        val fittedMaxLines = min(maxLines, (remainingHeight / lineHeightEstimate).toInt().coerceAtLeast(1))
        val bodyLayout = StaticLayout.Builder.obtain(body, 0, body.length, bodyPaint, w)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(2f, 1.08f)
            .setMaxLines(fittedMaxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        canvas.save()
        canvas.translate(x, bodyTop)
        bodyLayout.draw(canvas)
        canvas.restore()
        return bodyTop + bodyLayout.height
    }

    private fun drawSegments(
        canvas: Canvas,
        segments: List<List<ReceiptTracePoint>>,
        metric: ChartMetric,
        plot: RectF,
        maxTimeSec: Float,
        minVal: Float,
        maxVal: Float,
        paint: Paint,
        nonBrewingBreakSec: List<Float> = emptyList(),
    ) {
        val spanVal = (maxVal - minVal).coerceAtLeast(0.001f)
        val spanTime = maxTimeSec.coerceAtLeast(1f)
        fun xFor(sec: Float) = plot.left + (sec / spanTime).coerceIn(0f, 1f) * plot.width()
        fun yFor(value: Float) = plot.bottom - ((value - minVal) / spanVal).coerceIn(0f, 1f) * plot.height()
        val displaySegments = if (metric == ChartMetric.FLOW || metric == ChartMetric.WATER_FLOW) {
            CurveDisplaySmoother.bridgeShortReceiptGaps(segments, nonBrewingBreakSec)
        } else {
            segments
        }
        for (rawSegment in displaySegments) {
            if (rawSegment.isEmpty()) continue
            val segment = if (rawSegment.size > 2) CurveDisplaySmoother.smoothStaticReceiptSegment(rawSegment, metric) else rawSegment
            if (segment.size == 1) {
                val pt = segment[0]
                canvas.drawPoint(xFor(pt.seconds), yFor(pt.value), paint)
                continue
            }
            val path = Path()
            val cubics = CurveDisplaySmoother.receiptCubics(segment)
            if (cubics.isNotEmpty()) {
                val first = cubics.first().start
                path.moveTo(xFor(first.elapsedMs / 1000f), yFor(first.value))
                for (cubic in cubics) {
                    path.cubicTo(
                        xFor(cubic.control1.elapsedMs / 1000f), yFor(cubic.control1.value),
                        xFor(cubic.control2.elapsedMs / 1000f), yFor(cubic.control2.value),
                        xFor(cubic.end.elapsedMs / 1000f), yFor(cubic.end.value),
                    )
                }
            } else {
                segment.forEachIndexed { index, pt ->
                    val x = xFor(pt.seconds)
                    val y = yFor(pt.value)
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
            }
            canvas.drawPath(path, paint)
        }
    }
}

/**
 * Aspect-ratio-preserving live thermal card preview view.
 * Always renders true white paper and jet-black ink regardless of dark/light app theme.
 */
internal class ShotReceiptPreviewView(context: Context) : View(context) {
    var model: ShotPrintModel? = null
        set(value) {
            field = value
            invalidate()
        }
    var paper: ThermalPaperSpec = ThermalPaperSpec.PAPER_80MM
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.2f
    }
    private val cardBounds = RectF()

    init {
        tag = "product/shot-print/receipt-preview"
        keepOwnBackdropTreatment()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val ratio = paper.canvasHeightPx.toFloat() / paper.canvasWidthPx.toFloat()
        val desiredH = (availW * ratio).roundToInt()
        val resolvedH = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> min(desiredH, MeasureSpec.getSize(heightMeasureSpec))
            else -> desiredH
        }
        setMeasuredDimension(availW, resolvedH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val current = model ?: return
        val cw = paper.canvasWidthPx.toFloat()
        val ch = paper.canvasHeightPx.toFloat()
        val scale = min(width / cw, height / ch)
        val drawnW = cw * scale
        val drawnH = ch * scale
        val dx = (width - drawnW) / 2f
        val dy = (height - drawnH) / 2f

        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        ShotReceiptRenderer.draw(context, canvas, current, paper)
        canvas.restore()

        cardBounds.set(dx + 0.5f, dy + 0.5f, dx + drawnW - 0.5f, dy + drawnH - 0.5f)
        canvas.drawRect(cardBounds, borderPaint)
    }
}
