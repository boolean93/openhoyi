package io.openhoyi.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.ColorUtils
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/** Presentation & visibility options for full-color extraction share cards. */
internal data class ShotShareCardOptions(
    val theme: ShareCardTheme = ShareCardTheme.PORCELAIN,
    val showBeanFlavor: Boolean = true,
    val showNotes: Boolean = true,
    val showSignature: Boolean = true,
    val includeRecipeQr: Boolean = true,
    val showPressure: Boolean = true,
    val showWaterFlow: Boolean = true,
    val showScaleFlow: Boolean = true,
    val showTemperature: Boolean = true,
)

/**
 * Renders a 1080px-wide social-ready full-color extraction card (Porcelain / Obsidian),
 * plus clean plain-text tasting notes and CSV export for a single shot.
 */
internal object ShotShareCardRenderer {
    private const val WIDTH = 1080
    private const val PAD_X = 56f
    private const val TOP_PAD = 56f
    private const val CARD_GAP = 28f

    private data class KpiCell(val label: String, val value: String, val unit: String)

    fun render(
        context: Context,
        model: ShotPrintModel,
        options: ShotShareCardOptions = ShotShareCardOptions(),
        recipeShareUrl: String? = null,
    ): Bitmap {
        val palette = ShareCardPalette.of(options.theme)
        val innerW = WIDTH - PAD_X * 2f
        val showQr = options.includeRecipeQr && !recipeShareUrl.isNullOrBlank()
        val qr = if (showQr) {
            runCatching {
                CurveQrMatrix.encode(requireNotNull(recipeShareUrl), io.nayuki.qrcodegen.QrCode.Ecc.LOW)
            }.getOrNull()
        } else null

        val primaryTitle = model.beanName?.takeIf(String::isNotBlank) ?: model.curveTitle
        val subParts = mutableListOf<String>()
        if (!model.beanName.isNullOrBlank()) subParts += model.curveTitle
        if (options.showSignature) model.shopSignature?.takeIf(String::isNotBlank)?.let { subParts += it }
        val subtitle = subParts.joinToString(" · ")
        val tempPillText = model.temperatureSummary?.takeIf(String::isNotBlank)

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.pillInk
            textSize = 27f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        val pillW = if (tempPillText != null) pillPaint.measureText(tempPillText) + 42f else 0f
        val pillH = 52f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 52f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleMaxW = (innerW - (if (pillW > 0f) pillW + 24f else 0f)).coerceAtLeast(360f).toInt()
        val titleLayout = StaticLayout.Builder.obtain(primaryTitle, 0, primaryTitle.length, titlePaint, titleMaxW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .setMaxLines(2)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()

        val peakBar = model.pressureSegments.flatten().maxOfOrNull { it.value }
        val metaChips = mutableListOf<String>()
        model.grindSetting?.takeIf(String::isNotBlank)?.let { metaChips += context.getString(R.string.shot_share_meta_grind, it) }
        model.waterMl?.takeIf(String::isNotBlank)?.let { metaChips += context.getString(R.string.shot_share_meta_water, it) }
        peakBar?.takeIf { it > 0.1f }?.let {
            metaChips += context.getString(R.string.shot_share_meta_peak, String.format(Locale.US, "%.1f", it))
        }
        val tastingBody = if (options.showNotes) model.tastingNote?.takeIf(String::isNotBlank) else null
        val showNoteCard = options.showNotes && (metaChips.isNotEmpty() || tastingBody != null)

        val noteBodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.subInk
            textSize = 28f
        }
        val tastingLayout = tastingBody?.let { text ->
            StaticLayout.Builder.obtain(text, 0, text.length, noteBodyPaint, (innerW - 64f).toInt())
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(8f, 1f)
                .setMaxLines(4)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
        }

        val flavorBody = if (options.showBeanFlavor) model.beanFlavor?.takeIf(String::isNotBlank) else null
        val flavorPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.subInk
            textSize = 27f
        }
        val flavorLayout = flavorBody?.let { text ->
            val labeled = "${context.getString(R.string.beans_flavor)} · $text"
            StaticLayout.Builder.obtain(labeled, 0, labeled.length, flavorPaint, innerW.toInt())
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(6f, 1f)
                .setMaxLines(2)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
        }

        val headerH = 38f + titleLayout.height +
            (if (subtitle.isNotEmpty()) 44f else 12f) +
            (if (flavorLayout != null) flavorLayout.height + 14f else 0f)
        val kpiH = 142f
        val chartCardH = 472f
        val noteCardH = if (showNoteCard) {
            var h = 28f
            if (metaChips.isNotEmpty()) h += 38f
            if (tastingLayout != null) h += (if (metaChips.isNotEmpty()) 14f else 0f) + tastingLayout.height
            h + 30f
        } else 0f
        val footerH = ShareCardCanvasKit.brandFooterHeight(qr, baseNoQrHeight = 152f, baseQrHeight = 248f)

        var cursor = TOP_PAD + headerH + CARD_GAP + kpiH + CARD_GAP + chartCardH + CARD_GAP
        if (noteCardH > 0f) cursor += noteCardH + CARD_GAP
        val totalHeight = (cursor + 12f + footerH).toInt().coerceAtLeast(1080)

        val bitmap = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val wordmark = ShareCardCanvasKit.loadWordmark(context)

        ShareCardCanvasKit.drawCardFrame(canvas, WIDTH.toFloat(), totalHeight.toFloat(), palette)

        var y = TOP_PAD
        // Header
        val eyebrow = "EXTRACTION LOG · ${model.dateLine} ${model.timeLine.take(5)}"
        val eyebrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 23f
            letterSpacing = 0.05f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        canvas.drawText(eyebrow, PAD_X, y + 22f, eyebrowPaint)

        if (tempPillText != null) {
            val pillRect = RectF(PAD_X + innerW - pillW, y + 2f, PAD_X + innerW, y + 2f + pillH)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.pillFill }
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = palette.pillBorder }
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, fill)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, stroke)
            pillPaint.textAlign = Paint.Align.CENTER
            val fm = pillPaint.fontMetrics
            canvas.drawText(tempPillText, pillRect.centerX(), pillRect.centerY() - (fm.ascent + fm.descent) / 2f, pillPaint)
            pillPaint.textAlign = Paint.Align.LEFT
        }

        canvas.save()
        canvas.translate(PAD_X, y + 38f)
        titleLayout.draw(canvas)
        canvas.restore()

        var headerCursorY = y + 38f + titleLayout.height
        if (subtitle.isNotEmpty()) {
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.muted
                textSize = 28f
            }
            canvas.drawText(
                ShareCardCanvasKit.ellipsize(subtitle, subPaint, innerW),
                PAD_X,
                headerCursorY + 34f,
                subPaint,
            )
            headerCursorY += 44f
        } else {
            headerCursorY += 12f
        }
        if (flavorLayout != null) {
            canvas.save()
            canvas.translate(PAD_X, headerCursorY + 10f)
            flavorLayout.draw(canvas)
            canvas.restore()
        }
        y += headerH + CARD_GAP

        // 4 KPI cells (smart fallback when dose is missing)
        val kpis = buildKpiCells(context, model, peakBar)
        drawKpiRow(canvas, PAD_X, y, innerW, kpiH, kpis, palette)
        y += kpiH + CARD_GAP

        // Chart surface card
        val chartCard = RectF(PAD_X, y, PAD_X + innerW, y + chartCardH)
        drawSurfaceCard(canvas, chartCard, palette)
        drawShotChart(canvas, context, chartCard, model, options, palette)
        y += chartCardH + CARD_GAP

        // Optional tasting / meta card
        if (showNoteCard) {
            val noteCard = RectF(PAD_X, y, PAD_X + innerW, y + noteCardH)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.noteFill }
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = palette.cardBorder }
            canvas.drawRoundRect(noteCard, 26f, 26f, fill)
            canvas.drawRoundRect(noteCard, 26f, 26f, stroke)

            var ny = noteCard.top + 30f
            if (metaChips.isNotEmpty()) {
                val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette.muted
                    textSize = 25f
                    fontFeatureSettings = "tnum"
                }
                val joined = metaChips.joinToString("  ·  ")
                canvas.drawText(ShareCardCanvasKit.ellipsize(joined, metaPaint, innerW - 64f), noteCard.left + 32f, ny + 22f, metaPaint)
                ny += 38f + (if (tastingLayout != null) 14f else 0f)
            }
            if (tastingLayout != null) {
                canvas.save()
                canvas.translate(noteCard.left + 32f, ny)
                tastingLayout.draw(canvas)
                canvas.restore()
            }
            y += noteCardH + CARD_GAP
        }

        // Brand footer (with optional linked recipe QR!)
        val footerRect = RectF(0f, totalHeight - footerH, WIDTH.toFloat(), totalHeight.toFloat())
        val footerTitle = if (qr != null) context.getString(R.string.shot_share_recipe_footer_title, model.curveTitle) else "OpenHOYI"
        val footerSub = if (qr != null) context.getString(R.string.shot_share_recipe_footer_desc)
        else context.getString(R.string.shot_share_brand_footer_desc)
        ShareCardCanvasKit.drawBrandFooter(
            canvas = canvas,
            rect = footerRect,
            padX = PAD_X,
            palette = palette,
            wordmark = wordmark,
            title = footerTitle,
            subtitleLine1 = footerSub,
            subtitleLine2 = null,
            qr = qr,
        )

        wordmark?.recycle()
        return bitmap
    }

    fun writeSharedPng(
        context: Context,
        model: ShotPrintModel,
        options: ShotShareCardOptions,
        recipeShareUrl: String?,
    ): File {
        val bitmap = render(context, model, options, recipeShareUrl)
        return try {
            val slug = ShareMediaHelper.safeSlug("${model.dateLine}-${model.shotId.take(8)}", "shot")
            ShareMediaHelper.writeCachePng(context, "openhoyi-shot-$slug-${options.theme.key}.png", bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /** Formats a clean, social-ready plain-text extraction note for WeChat / Xiaohongshu. */
    fun formatShotNoteText(
        context: Context,
        model: ShotPrintModel,
        options: ShotShareCardOptions,
    ): String = buildString {
        val title = model.beanName?.takeIf(String::isNotBlank) ?: model.curveTitle
        append("☕ ").append(title)
        val secondLineParts = mutableListOf<String>()
        if (!model.beanName.isNullOrBlank()) secondLineParts += model.curveTitle
        model.temperatureSummary?.takeIf(String::isNotBlank)?.let { secondLineParts += it }
        if (options.showSignature) model.shopSignature?.takeIf(String::isNotBlank)?.let { secondLineParts += it }
        if (secondLineParts.isNotEmpty()) {
            append('\n').append(secondLineParts.joinToString(" · "))
        }

        val metrics = mutableListOf<String>()
        if (model.doseGrams != null && model.yieldGrams != null) {
            val ratioSuffix = model.ratioText?.let { " ($it)" }.orEmpty()
            metrics += "${model.doseGrams.replace(" ", "")} → ${model.yieldGrams.replace(" ", "")}$ratioSuffix"
        } else {
            model.yieldGrams?.let { metrics += "${context.getString(R.string.shot_share_kpi_yield)} $it" }
            model.doseGrams?.let { metrics += "${context.getString(R.string.shot_share_kpi_dose)} $it" }
        }
        model.durationSeconds?.let { metrics += it.replace(" ", "") }
        model.grindSetting?.takeIf(String::isNotBlank)?.let {
            metrics += context.getString(R.string.shot_share_meta_grind, it)
        }
        if (metrics.isNotEmpty()) {
            append('\n').append(metrics.joinToString(" · "))
        }

        if (options.showBeanFlavor) {
            model.beanFlavor?.takeIf(String::isNotBlank)?.let { flavor ->
                append('\n').append(context.getString(R.string.beans_date_value, context.getString(R.string.beans_flavor), flavor))
            }
        }
        if (options.showNotes) {
            model.tastingNote?.takeIf(String::isNotBlank)?.let {
                append('\n').append(it)
            }
        }
    }

    /**
     * Exports raw shot samples as standard UTF-8 CSV.
     * Always preserves the canonical first 6 columns; safely appends optional beverage weight,
     * stage index, and lever opening columns when present so legacy 6-column parsers stay intact.
     */
    fun formatShotCsv(
        points: List<ShotPoint>,
        stageMarkers: List<ShotStageMarker> = emptyList(),
    ): String = buildString {
        val valid = points.filter { it.elapsedMs >= 0L }
        val includeBeverage = valid.any { it.beverageHundredthsGram != null }
        val sortedMarkers = stageMarkers.filter { it.elapsedMs >= 0L }.sortedBy { it.elapsedMs }
        val includeStage = sortedMarkers.isNotEmpty()
        val includeLever = valid.any { it.leverOpeningPercent != null }

        val header = buildList {
            add("elapsed_s")
            add("pressure_bar")
            add("water_flow_ml_s")
            add("weight_g")
            add("scale_flow_g_s")
            add("temperature_c")
            if (includeBeverage) add("beverage_weight_g")
            if (includeStage) add("stage")
            if (includeLever) add("lever_opening_pct")
        }
        appendLine(header.joinToString(","))

        valid.forEach { pt ->
            val sec = String.format(Locale.US, "%.2f", pt.elapsedMs / 1000f)
            val pressure = pt.chartPressureBar?.takeIf { it >= 0f }?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()
            val water = if (pt.brewing == false) "" else String.format(Locale.US, "%.2f", pt.machineFlowTenthsMlPerSecond / 10f)
            val weight = pt.weightHundredthsGram?.let { String.format(Locale.US, "%.2f", it / 100f) }.orEmpty()
            val scaleFlow = pt.scaleFlowHundredths?.let { String.format(Locale.US, "%.2f", it / 100f) }.orEmpty()
            val temp = pt.displayTemperatureC.takeIf { it in 40f..120f }?.let { String.format(Locale.US, "%.1f", it) }.orEmpty()
            val cols = mutableListOf(sec, pressure, water, weight, scaleFlow, temp)
            if (includeBeverage) {
                cols += pt.beverageHundredthsGram?.let { String.format(Locale.US, "%.2f", it / 100f) }.orEmpty()
            }
            if (includeStage) {
                val activeStage = sortedMarkers.lastOrNull { it.elapsedMs <= pt.elapsedMs }?.stageNumber
                cols += activeStage?.toString().orEmpty()
            }
            if (includeLever) {
                cols += pt.leverOpeningPercent?.toString().orEmpty()
            }
            appendLine(cols.joinToString(","))
        }
    }

    private fun buildKpiCells(
        context: Context,
        model: ShotPrintModel,
        peakBar: Float?,
    ): List<KpiCell> {
        fun splitValueUnit(raw: String): Pair<String, String> {
            val trimmed = raw.trim()
            val spaceIdx = trimmed.lastIndexOf(' ')
            return if (spaceIdx > 0) trimmed.substring(0, spaceIdx) to trimmed.substring(spaceIdx + 1)
            else trimmed to ""
        }

        val cells = mutableListOf<KpiCell>()
        model.doseGrams?.let {
            val (v, u) = splitValueUnit(it)
            cells += KpiCell(context.getString(R.string.shot_share_kpi_dose), v, u)
        }
        model.yieldGrams?.let {
            val (v, u) = splitValueUnit(it)
            cells += KpiCell(context.getString(R.string.shot_share_kpi_yield), v, u)
        }
        model.ratioText?.let {
            cells += KpiCell(context.getString(R.string.shot_share_kpi_ratio), it, "")
        }
        model.durationSeconds?.let {
            val (v, u) = splitValueUnit(it)
            cells += KpiCell(context.getString(R.string.shot_share_kpi_duration), v, u)
        }
        if (cells.size < 4 && model.waterMl != null) {
            val (v, u) = splitValueUnit(model.waterMl)
            cells += KpiCell(context.getString(R.string.shot_share_kpi_water), v, u)
        }
        if (cells.size < 4 && peakBar != null && peakBar > 0.1f) {
            cells += KpiCell(context.getString(R.string.shot_share_kpi_peak), String.format(Locale.US, "%.1f", peakBar), "bar")
        }
        if (cells.size < 4 && model.temperatureSummary != null) {
            cells += KpiCell(context.getString(R.string.shot_share_kpi_temp), model.temperatureSummary.replace("°C", "").trim(), "°C")
        }
        return cells.take(4).ifEmpty {
            listOf(KpiCell(context.getString(R.string.shot_share_kpi_duration), "—", ""))
        }
    }

    private fun drawSurfaceCard(canvas: Canvas, rect: RectF, palette: ShareCardPalette) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.cardFill }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = palette.cardBorder }
        canvas.drawRoundRect(rect, 28f, 28f, fill)
        canvas.drawRoundRect(rect, 28f, 28f, stroke)
    }

    private fun drawKpiRow(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        cells: List<KpiCell>,
        palette: ShareCardPalette,
    ) {
        val gap = 16f
        val count = cells.size.coerceAtLeast(1)
        val cellW = (width - gap * (count - 1)) / count
        val lblPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.muted; textSize = 23f }
        val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = if (count >= 4) 41f else 46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.muted; textSize = 23f }

        cells.forEachIndexed { idx, cell ->
            val x = left + idx * (cellW + gap)
            val rect = RectF(x, top, x + cellW, top + height)
            drawSurfaceCard(canvas, rect, palette)
            canvas.drawText(cell.label, x + 22f, top + 46f, lblPaint)
            val vy = top + 106f
            val maxValW = cellW - 44f - (if (cell.unit.isNotEmpty()) unitPaint.measureText(cell.unit) + 6f else 0f)
            val text = ShareCardCanvasKit.ellipsize(cell.value, valPaint, maxValW.coerceAtLeast(48f))
            canvas.drawText(text, x + 22f, vy, valPaint)
            if (cell.unit.isNotEmpty()) {
                canvas.drawText(cell.unit, x + 22f + valPaint.measureText(text) + 5f, vy - 2f, unitPaint)
            }
        }
    }

    private fun drawShotChart(
        canvas: Canvas,
        context: Context,
        card: RectF,
        model: ShotPrintModel,
        options: ShotShareCardOptions,
        palette: ShareCardPalette,
    ) {
        val pad = 32f
        val legendY = card.top + pad + 18f

        val legendEntries = mutableListOf<Pair<String, Int>>()
        if (options.showPressure && model.pressureSegments.isNotEmpty()) {
            legendEntries += "${context.getString(R.string.shot_share_curve_pressure)} bar" to palette.pressure
        }
        if (options.showWaterFlow && model.waterFlowSegments.isNotEmpty()) {
            legendEntries += "${context.getString(R.string.shot_share_curve_water)} mL/s" to palette.waterFlow
        }
        if (options.showScaleFlow && model.scaleSegments.isNotEmpty()) {
            val unit = if (model.scaleKind == SecondaryScaleKind.SCALE_FLOW_GPS) "g/s" else "g"
            legendEntries += "${context.getString(R.string.shot_share_curve_flow)} $unit" to palette.coffeeFlow
        }
        if (options.showTemperature && model.temperatureSegments.isNotEmpty()) {
            legendEntries += "${context.getString(R.string.shot_share_curve_temp)} °C" to palette.temperature
        }

        val legPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.muted; textSize = 23f }
        val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        var lx = card.left + pad
        legendEntries.forEach { (label, color) ->
            chipPaint.color = color
            canvas.drawRoundRect(RectF(lx, legendY - 12f, lx + 22f, legendY - 4f), 4f, 4f, chipPaint)
            lx += 30f
            canvas.drawText(label, lx, legendY, legPaint)
            lx += legPaint.measureText(label) + 28f
        }

        val plotLeft = card.left + pad + 44f
        val plotRight = card.right - pad - (if (options.showTemperature && model.temperatureSegments.isNotEmpty()) 54f else 8f)
        val plotTop = legendY + 46f
        val plotBottom = card.bottom - 52f
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        if (!model.hasChartSamples) {
            val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.muted
                textSize = 28f
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(
                context.getString(R.string.shot_share_no_samples_card),
                card.centerX(),
                (plotTop + plotBottom) / 2f,
                emptyPaint,
            )
            return
        }

        val maxTime = max(1f, model.timeAxisMaxSeconds.toFloat())
        val leftMax = max(4f, model.leftAxisMax.toFloat())
        val tempLow = model.tempAxisLow.toFloat()
        val tempSpan = max(10f, (model.tempAxisHigh - model.tempAxisLow).toFloat())

        fun xFor(sec: Float): Float = plotLeft + (sec / maxTime).coerceIn(0f, 1f) * plotW
        fun yLeft(value: Float): Float = plotBottom - (value / leftMax).coerceIn(0f, 1f) * plotH
        fun yTemp(temp: Float): Float = plotBottom - ((temp - tempLow) / tempSpan).coerceIn(0f, 1f) * plotH

        // Gridlines & left Y axis
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = palette.gridLine
            strokeWidth = 2f
        }
        val yLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.axisInk
            textSize = 21f
            textAlign = Paint.Align.RIGHT
            fontFeatureSettings = "tnum"
        }
        val leftIntMax = leftMax.roundToInt().coerceAtLeast(4)
        val tickStep = when {
            leftIntMax % 5 == 0 -> leftIntMax / 5
            leftIntMax % 4 == 0 -> leftIntMax / 4
            leftIntMax % 3 == 0 -> leftIntMax / 3
            else -> max(2, leftIntMax / 4)
        }
        var tickVal = 0
        while (tickVal <= leftIntMax) {
            val frac = tickVal / leftMax
            val gy = plotBottom - frac * plotH
            gridPaint.pathEffect = if (tickVal == 0) null else DashPathEffect(floatArrayOf(8f, 8f), 0f)
            canvas.drawLine(plotLeft, gy, plotRight, gy, gridPaint)
            canvas.drawText(tickVal.toString(), plotLeft - 12f, gy + 7f, yLabelPaint)
            tickVal += tickStep
        }

        // Bottom X axis time ticks
        val xLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.axisInk
            textSize = 21f
            fontFeatureSettings = "tnum"
        }
        val stepSec = max(5, model.timeTickStepSeconds)
        var t = 0
        while (t <= model.timeAxisMaxSeconds) {
            val tx = xFor(t.toFloat())
            xLabelPaint.textAlign = when {
                t == 0 -> Paint.Align.LEFT
                t >= model.timeAxisMaxSeconds -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            canvas.drawText("${t}s", tx, plotBottom + 32f, xLabelPaint)
            t += stepSec
        }

        fun buildCubicPath(seg: List<ReceiptTracePoint>, yMapper: (Float) -> Float): Path {
            val path = Path()
            val cubics = CurveDisplaySmoother.receiptCubics(seg)
            if (cubics.isNotEmpty()) {
                val start = cubics.first().start
                path.moveTo(xFor(start.elapsedMs / 1000f), yMapper(start.value))
                for (cubic in cubics) {
                    path.cubicTo(
                        xFor(cubic.control1.elapsedMs / 1000f), yMapper(cubic.control1.value),
                        xFor(cubic.control2.elapsedMs / 1000f), yMapper(cubic.control2.value),
                        xFor(cubic.end.elapsedMs / 1000f), yMapper(cubic.end.value),
                    )
                }
            } else if (seg.isNotEmpty()) {
                path.moveTo(xFor(seg[0].seconds), yMapper(seg[0].value))
                for (i in 1 until seg.size) {
                    path.lineTo(xFor(seg[i].seconds), yMapper(seg[i].value))
                }
            }
            return path
        }

        // Stage-cut vertical dashed markers (advanced hot-switch & sequence pours)
        if (model.stageMarkersMs.isNotEmpty()) {
            val markerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = ColorUtils.setAlphaComponent(palette.muted, if (palette.dark) 160 else 130)
                strokeWidth = 2f
                pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
            }
            val chipFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = ColorUtils.setAlphaComponent(palette.cardFill, 238)
            }
            val chipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = palette.cardBorder
                strokeWidth = 1.5f
            }
            val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.muted
                textSize = 19f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                fontFeatureSettings = "tnum"
            }
            val tagFm = tagPaint.fontMetrics
            val chipTop = plotTop + 4f
            val chipH = (tagFm.descent - tagFm.ascent) + 8f
            val tagBaseline = chipTop + chipH / 2f - (tagFm.ascent + tagFm.descent) / 2f
            var lastTagRight = Float.NEGATIVE_INFINITY
            model.stageMarkersMs.forEachIndexed { idx, ms ->
                val sec = ms / 1000f
                if (sec in 0f..maxTime) {
                    val mx = xFor(sec)
                    canvas.drawLine(mx, plotTop, mx, plotBottom, markerLinePaint)
                    val tag = "#${idx + 1}"
                    val tagW = tagPaint.measureText(tag)
                    val chipW = tagW + 14f
                    val chipLeft = (mx + 5f).coerceAtLeast(plotLeft + 4f)
                    if (chipLeft >= lastTagRight + 6f && chipLeft + chipW <= plotRight - 4f) {
                        val rect = RectF(chipLeft, chipTop, chipLeft + chipW, chipTop + chipH)
                        canvas.drawRoundRect(rect, 7f, 7f, chipFillPaint)
                        canvas.drawRoundRect(rect, 7f, 7f, chipStrokePaint)
                        canvas.drawText(tag, chipLeft + 7f, tagBaseline, tagPaint)
                        lastTagRight = chipLeft + chipW
                    }
                }
            }
        }

        // Pressure soft area gradient fill
        if (options.showPressure && model.pressureSegments.isNotEmpty()) {
            val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f, plotTop, 0f, plotBottom,
                    ColorUtils.setAlphaComponent(palette.pressure, if (palette.dark) 78 else 48),
                    ColorUtils.setAlphaComponent(palette.pressure, 0),
                    Shader.TileMode.CLAMP,
                )
            }
            model.pressureSegments.forEach { rawSeg ->
                val seg = if (rawSeg.size > 2) CurveDisplaySmoother.smoothStaticReceiptSegment(rawSeg, ChartMetric.PRESSURE) else rawSeg
                if (seg.size >= 2) {
                    val path = buildCubicPath(seg, ::yLeft)
                    path.lineTo(xFor(seg.last().seconds), plotBottom)
                    path.lineTo(xFor(seg.first().seconds), plotBottom)
                    path.close()
                    canvas.drawPath(path, areaPaint)
                }
            }
        }

        fun drawSeries(
            segments: List<List<ReceiptTracePoint>>,
            metric: ChartMetric,
            color: Int,
            strokeW: Float,
            dashed: Boolean,
            yMapper: (Float) -> Float,
        ) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                this.color = color
                strokeWidth = strokeW
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                if (dashed) pathEffect = DashPathEffect(floatArrayOf(12f, 9f), 0f)
            }
            val displaySegments = if (metric == ChartMetric.FLOW || metric == ChartMetric.WATER_FLOW) {
                CurveDisplaySmoother.bridgeShortReceiptGaps(segments, model.nonBrewingBreakSec)
            } else {
                segments
            }
            displaySegments.forEach { rawSeg ->
                val seg = if (rawSeg.size > 2) CurveDisplaySmoother.smoothStaticReceiptSegment(rawSeg, metric) else rawSeg
                if (seg.size == 1) {
                    val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color }
                    canvas.drawCircle(xFor(seg[0].seconds), yMapper(seg[0].value), strokeW, dot)
                } else if (seg.size >= 2) {
                    canvas.drawPath(buildCubicPath(seg, yMapper), p)
                }
            }
        }

        // Draw curves back-to-front
        if (options.showTemperature && model.temperatureSegments.isNotEmpty()) {
            drawSeries(model.temperatureSegments, ChartMetric.TEMPERATURE, palette.temperature, 4.2f, dashed = true, yMapper = ::yTemp)
            val lastTemp = model.temperatureSegments.lastOrNull()?.lastOrNull()
            if (lastTemp != null) {
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette.temperature
                    textSize = 21f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                }
                canvas.drawText("${lastTemp.value.roundToInt()}°", plotRight + 8f, yTemp(lastTemp.value) + 7f, tp)
            }
        }
        if (options.showWaterFlow && model.waterFlowSegments.isNotEmpty()) {
            drawSeries(model.waterFlowSegments, ChartMetric.WATER_FLOW, palette.waterFlow, 4.5f, dashed = false, yMapper = ::yLeft)
        }
        if (options.showScaleFlow && model.scaleSegments.isNotEmpty()) {
            val scaleMetric = if (model.scaleKind == SecondaryScaleKind.SCALE_FLOW_GPS) ChartMetric.FLOW else ChartMetric.WEIGHT
            drawSeries(model.scaleSegments, scaleMetric, palette.coffeeFlow, 5f, dashed = false, yMapper = ::yLeft)
        }
        if (options.showPressure && model.pressureSegments.isNotEmpty()) {
            drawSeries(model.pressureSegments, ChartMetric.PRESSURE, palette.pressure, 6.2f, dashed = false, yMapper = ::yLeft)
            // Peak pressure badge
            val peak = model.pressureSegments.flatten().maxByOrNull { it.value }
            if (peak != null && peak.value >= 0.5f) {
                val px = xFor(peak.seconds)
                val py = yLeft(peak.value)
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.cardFill }
                val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.pressure }
                canvas.drawCircle(px, py, 12f, ring)
                canvas.drawCircle(px, py, 8f, core)

                val badgeText = String.format(Locale.US, "%.1f bar", peak.value)
                val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 22f
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                }
                val bw = txtPaint.measureText(badgeText) + 28f
                val bh = 38f
                val bx = (px - bw / 2f).coerceIn(plotLeft, plotRight - bw)
                val by = (py - bh - 16f).coerceAtLeast(legendY + 12f)
                val badgeRect = RectF(bx, by, bx + bw, by + bh)
                canvas.drawRoundRect(badgeRect, bh / 2f, bh / 2f, core)
                val fm = txtPaint.fontMetrics
                canvas.drawText(badgeText, badgeRect.centerX(), badgeRect.centerY() - (fm.ascent + fm.descent) / 2f, txtPaint)
            }
        }
    }
}
