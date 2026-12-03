package io.openhoyi.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import io.nayuki.qrcodegen.QrCode
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/** Dedicated FileProvider isolating exported recipe card PNGs in cacheDir/curve_share/. */
class CurveShareFileProvider : androidx.core.content.FileProvider()

/** Pure-JVM QR matrix wrapper so unit tests can verify encoding capacity without Android Bitmap. */
internal data class CurveQrMatrix(val size: Int, val modules: BooleanArray) {
    fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        fun encode(text: String): CurveQrMatrix {
            val qr = QrCode.encodeText(text, QrCode.Ecc.MEDIUM)
            val n = qr.size
            val bits = BooleanArray(n * n)
            for (y in 0 until n) {
                for (x in 0 until n) bits[y * n + x] = qr.getModule(x, y)
            }
            return CurveQrMatrix(n, bits)
        }
    }
}

/**
 * Renders a fixed light-porcelain recipe card PNG (1080px wide) with stage curve chart,
 * compact parameter table, and a crisp scannable QR code pointing to the Pages landing URL.
 */
internal object CurveShareCardRenderer {
    private const val WIDTH = 1080
    private const val PAD = 56f
    private const val CARD_RADIUS = 36f
    private const val COLOR_BG = 0xFFF6F4F0.toInt()
    private const val COLOR_SURFACE = 0xFFFFFFFF.toInt()
    private const val COLOR_INK = 0xFF1C2631.toInt()
    private const val COLOR_MUTED = 0xFF647183.toInt()
    private const val COLOR_BORDER = 0xFFE3E7EC.toInt()
    private const val COLOR_GRID = 0xFFECEEEB.toInt()
    private const val COLOR_ACCENT = 0xFF006B64.toInt()
    private const val COLOR_ACCENT_SOFT = 0xFFE6F2EF.toInt()
    private const val COLOR_PRESSURE = 0xFF3066D1.toInt()
    private const val COLOR_FLOW = 0xFF006B64.toInt()
    private const val COLOR_FOOTER = 0xFFEFECE6.toInt()
    private val STAGE_COLORS = intArrayOf(
        0xFF006B64.toInt(),
        0xFF3066D1.toInt(),
        0xFFA34B00.toInt(),
        0xFF7941A5.toInt(),
    )

    fun render(context: Context, doc: CustomCurveDocument): Bitmap {
        val shareUrl = CurveShareCodec.encodeShareUrl(doc)
        val qr = CurveQrMatrix.encode(shareUrl)
        val preview = CurveStageParameters.preview(doc)
        val contentWidth = WIDTH - PAD * 2f

        val modeLabel = profileModeText(context, doc)
        val modePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_ACCENT
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val pillWidth = modePaint.measureText(modeLabel) + 48f
        val pillHeight = 56f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 52f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleMaxWidth = (contentWidth - pillWidth - 28f).toInt().coerceAtLeast(320)
        val titleLayout = StaticLayout.Builder.obtain(doc.name, 0, doc.name.length, titlePaint, titleMaxWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .setMaxLines(3)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()

        val metaLine = buildMetaLine(context, doc)
        val headerHeight = max(titleLayout.height.toFloat() + 44f, pillHeight + 20f)
        val kpiHeight = 148f
        val chartHeight = if (preview.renderable) 336f else 0f
        val rowHeight = 76f
        val tableHeaderHeight = 62f
        val tableHeight = tableHeaderHeight + doc.stages.size * rowHeight
        val footerHeight = 286f

        val totalHeight = (
            PAD + headerHeight + 28f + kpiHeight +
                (if (chartHeight > 0f) 28f + chartHeight else 0f) +
                28f + tableHeight + 42f + footerHeight
            ).toInt()

        val bitmap = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(COLOR_BG)

        var y = PAD

        // 1. Header: curve title + mode pill + metadata line
        canvas.save()
        canvas.translate(PAD, y)
        titleLayout.draw(canvas)
        canvas.restore()

        val pillLeft = WIDTH - PAD - pillWidth
        val pillRect = RectF(pillLeft, y + 6f, WIDTH - PAD, y + 6f + pillHeight)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        fillPaint.color = COLOR_ACCENT_SOFT
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, fillPaint)
        modePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(modeLabel, pillRect.centerX(), pillRect.centerY() + 11f, modePaint)

        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 29f
        }
        canvas.drawText(metaLine, PAD, y + titleLayout.height + 34f, metaPaint)
        y += headerHeight + 28f

        // 2. KPI row (3 cards)
        val gap = 22f
        val kpiWidth = (contentWidth - gap * 2f) / 3f
        val kpis = listOf(
            Triple(context.getString(R.string.curve_share_card_temp), doc.temperatureC.toString(), "°C"),
            Triple(
                context.getString(R.string.curve_share_card_weight),
                if (doc.targetHundredthsGram == 0) context.getString(R.string.curve_details_no_weight)
                else CurveDraftNumber.format(doc.targetHundredthsGram, 2),
                if (doc.targetHundredthsGram == 0) "" else "g",
            ),
            Triple(
                context.getString(R.string.curve_share_card_water_limit),
                doc.totalWaterLimitMl?.toString()
                    ?: CurveDraftNumber.format(doc.assignedWaterTenthsMl, 1),
                if (doc.totalWaterLimitMl != null) "ml" else "ml*",
            ),
        )
        val kpiLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MUTED; textSize = 27f }
        val kpiValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val kpiUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MUTED; textSize = 28f }
        kpis.forEachIndexed { idx, (label, value, unit) ->
            val left = PAD + idx * (kpiWidth + gap)
            val rect = RectF(left, y, left + kpiWidth, y + kpiHeight)
            drawSurfaceCard(canvas, rect, 28f, fillPaint, strokePaint)
            canvas.drawText(label, left + 26f, y + 48f, kpiLabelPaint)
            val valY = y + 114f
            canvas.drawText(value, left + 26f, valY, kpiValPaint)
            if (unit.isNotEmpty()) {
                val valW = kpiValPaint.measureText(value)
                canvas.drawText(unit, left + 26f + valW + 8f, valY, kpiUnitPaint)
            }
        }
        y += kpiHeight + 28f

        // 3. Stage step chart
        if (preview.renderable) {
            val chartRect = RectF(PAD, y, WIDTH - PAD, y + chartHeight)
            drawSurfaceCard(canvas, chartRect, CARD_RADIUS, fillPaint, strokePaint)
            drawStageChart(context, canvas, chartRect, preview, fillPaint, strokePaint)
            y += chartHeight + 28f
        }

        // 4. Compact stage table
        val tableRect = RectF(PAD, y, WIDTH - PAD, y + tableHeight)
        drawSurfaceCard(canvas, tableRect, 28f, fillPaint, strokePaint)
        drawStageTable(context, canvas, tableRect, doc, preview, tableHeaderHeight, rowHeight, fillPaint, strokePaint)
        y += tableHeight + 42f

        // 5. Footer band with brand + QR
        drawFooter(context, canvas, y, footerHeight, qr, fillPaint, strokePaint)
        return bitmap
    }

    fun writeSharedPng(context: Context, doc: CustomCurveDocument): File {
        val dir = File(context.cacheDir, "curve_share").apply { mkdirs() }
        // Clean stale temporary PNGs beyond the last few shares so cache stays bounded.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { runCatching { it.delete() } }
        val file = File(dir, "openhoyi-curve-${System.currentTimeMillis()}.png")
        val bitmap = render(context, doc)
        try {
            FileOutputStream(file).use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compression failed" }
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun drawSurfaceCard(canvas: Canvas, rect: RectF, radius: Float, fill: Paint, stroke: Paint) {
        fill.color = COLOR_SURFACE
        canvas.drawRoundRect(rect, radius, radius, fill)
        stroke.color = COLOR_BORDER
        stroke.strokeWidth = 2f
        stroke.pathEffect = null
        canvas.drawRoundRect(rect, radius, radius, stroke)
    }

    private fun drawStageChart(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        preview: CurveStageParameters.Preview,
        fill: Paint,
        stroke: Paint,
    ) {
        val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 27f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(context.getString(R.string.curve_share_card_chart_title), rect.left + 30f, rect.top + 48f, headPaint)

        // Legend
        val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MUTED; textSize = 24f }
        var rx = rect.right - 30f
        if (preview.hasFlow) {
            val flowText = context.getString(R.string.curve_share_card_legend_flow)
            val tw = legendPaint.measureText(flowText)
            canvas.drawText(flowText, rx - tw, rect.top + 46f, legendPaint)
            rx -= tw + 12f
            stroke.color = COLOR_FLOW
            stroke.strokeWidth = 6f
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(rx - 28f, rect.top + 38f, rx, rect.top + 38f, stroke)
            rx -= 52f
        }
        if (preview.hasPressure) {
            val pText = context.getString(R.string.curve_share_card_legend_pressure)
            val tw = legendPaint.measureText(pText)
            canvas.drawText(pText, rx - tw, rect.top + 46f, legendPaint)
            rx -= tw + 12f
            stroke.color = COLOR_PRESSURE
            stroke.strokeWidth = 6f
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(rx - 28f, rect.top + 38f, rx, rect.top + 38f, stroke)
        }

        val left = rect.left + 32f
        val right = rect.right - 32f
        val top = rect.top + 96f
        val bottom = rect.bottom - 58f
        val stages = preview.stages
        val step = (right - left) / stages.size

        // Horizontal grid lines
        stroke.color = COLOR_GRID
        stroke.strokeWidth = 2f
        stroke.pathEffect = null
        canvas.drawLine(left, top + 16f, right, top + 16f, stroke)
        canvas.drawLine(left, (top + bottom) / 2f, right, (top + bottom) / 2f, stroke)
        stroke.color = COLOR_BORDER
        canvas.drawLine(left, bottom, right, bottom, stroke)

        // Vertical dashed dividers between stages
        stroke.color = COLOR_GRID
        stroke.pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
        for (i in 1 until stages.size) {
            val x = left + step * i
            canvas.drawLine(x, top - 6f, x, bottom, stroke)
        }
        stroke.pathEffect = null

        val pressureMax = max(12f, stages.filter { it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
            .maxOfOrNull { it.target / 10f } ?: 12f)
        val flowMax = max(6f, stages.filter { it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
            .maxOfOrNull { it.target / 10f } ?: 6f)

        fun stageY(stage: CurveStageParameters.Stage): Float {
            val limit = if (stage.unit == CurveStageParameters.Unit.PRESSURE_BAR) pressureMax else flowMax
            val ratio = (stage.target / 10f / limit).coerceIn(0f, 1f)
            return bottom - (bottom - top) * (0.08f + ratio * 0.86f)
        }

        fun unitColor(unit: CurveStageParameters.Unit): Int = when (unit) {
            CurveStageParameters.Unit.PRESSURE_BAR -> COLOR_PRESSURE
            CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> COLOR_FLOW
            CurveStageParameters.Unit.RAW_UNKNOWN -> COLOR_MUTED
        }

        val gapAtUnitChange = 12f
        val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 25f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val xLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 24f
            textAlign = Paint.Align.CENTER
        }

        stages.forEachIndexed { index, stage ->
            val rawX1 = left + step * index
            val rawX2 = rawX1 + step
            val x1 = if (index > 0 && stages[index - 1].unit != stage.unit) rawX1 + gapAtUnitChange else rawX1
            val x2 = if (index < stages.lastIndex && stages[index + 1].unit != stage.unit) rawX2 - gapAtUnitChange else rawX2
            val yVal = stageY(stage)
            val color = unitColor(stage.unit)

            // Soft area tint under the step
            fill.color = (color and 0x00FFFFFF) or 0x18000000
            canvas.drawRect(x1, yVal, x2, bottom, fill)

            // Step horizontal & vertical connector
            stroke.color = color
            stroke.strokeWidth = 7f
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(x1, yVal, x2, yVal, stroke)
            if (index > 0 && stages[index - 1].unit == stage.unit) {
                canvas.drawLine(rawX1, stageY(stages[index - 1]), rawX1, yVal, stroke)
            }

            val cx = (x1 + x2) / 2f
            // Stage ordinal dot
            fill.color = COLOR_SURFACE
            canvas.drawCircle(cx, yVal, 11f, fill)
            fill.color = STAGE_COLORS[index.coerceIn(0, STAGE_COLORS.lastIndex)]
            canvas.drawCircle(cx, yVal, 7.5f, fill)

            // Value label above segment
            val unitSuffix = when (stage.unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> " bar"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> " ml/s"
                CurveStageParameters.Unit.RAW_UNKNOWN -> ""
            }
            val labelText = CurveDraftNumber.format(stage.target, 1) + unitSuffix
            valuePaint.color = color
            canvas.drawText(labelText, cx, (yVal - 18f).coerceAtLeast(rect.top + 82f), valuePaint)

            // Bottom stage index
            canvas.drawText(context.getString(R.string.curve_share_card_stage_label, index + 1), cx, rect.bottom - 18f, xLabelPaint)
        }
    }

    private fun drawStageTable(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        doc: CustomCurveDocument,
        preview: CurveStageParameters.Preview,
        headerHeight: Float,
        rowHeight: Float,
        fill: Paint,
        stroke: Paint,
    ) {
        // Header strip
        val headClip = Path().apply {
            addRoundRect(RectF(rect.left, rect.top, rect.right, rect.top + headerHeight),
                floatArrayOf(28f, 28f, 28f, 28f, 0f, 0f, 0f, 0f), Path.Direction.CW)
        }
        fill.color = COLOR_BG
        canvas.drawPath(headClip, fill)

        val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 25f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val col1 = rect.left + 32f
        val col2Right = rect.left + rect.width() * 0.64f
        val col3Right = rect.right - 32f
        val headBaseline = rect.top + 40f
        headPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(context.getString(R.string.curve_share_card_stage_heading), col1, headBaseline, headPaint)
        headPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(context.getString(R.string.curve_share_card_target_heading), col2Right, headBaseline, headPaint)
        canvas.drawText(context.getString(R.string.curve_share_card_water_heading), col3Right, headBaseline, headPaint)

        val rowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_INK; textSize = 29f }
        val rowMutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MUTED; textSize = 27f }
        val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 29f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        doc.stages.forEachIndexed { index, stage ->
            val top = rect.top + headerHeight + index * rowHeight
            stroke.color = COLOR_BORDER
            stroke.strokeWidth = 2f
            canvas.drawLine(rect.left, top, rect.right, top, stroke)

            val cy = top + rowHeight / 2f
            val baseline = cy + 10f

            // Stage color dot + name
            fill.color = STAGE_COLORS[index.coerceIn(0, STAGE_COLORS.lastIndex)]
            canvas.drawCircle(col1 + 10f, cy, 9f, fill)
            boldPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(context.getString(R.string.curve_share_card_stage_label, index + 1), col1 + 32f, baseline, boldPaint)

            // Target value + unit
            val stageUnit = preview.stages.getOrNull(index)?.unit ?: CurveStageParameters.Unit.RAW_UNKNOWN
            val targetValue = if (stageUnit == CurveStageParameters.Unit.RAW_UNKNOWN) stage.target.toString()
            else CurveDraftNumber.format(stage.target, 1)
            val unitText = when (stageUnit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> " bar"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> " ml/s"
                CurveStageParameters.Unit.RAW_UNKNOWN -> ""
            }
            val unitW = rowMutedPaint.measureText(unitText)
            rowPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(targetValue, col2Right - unitW, baseline, rowPaint)
            if (unitText.isNotEmpty()) {
                rowMutedPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(unitText, col2Right, baseline, rowMutedPaint)
            }

            // Water (+ stage 1 duration if present)
            val waterText = buildString {
                append(CurveDraftNumber.format(stage.waterTenthsMl, 1)).append(" ml")
                val dur = doc.configuration?.firstDurationSeconds ?: 0
                if (index == 0 && dur > 0) append(" · ").append(dur).append("s")
            }
            rowPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(waterText, col3Right, baseline, rowPaint)
        }
    }

    private fun drawFooter(
        context: Context,
        canvas: Canvas,
        top: Float,
        height: Float,
        qr: CurveQrMatrix,
        fill: Paint,
        stroke: Paint,
    ) {
        fill.color = COLOR_FOOTER
        canvas.drawRect(0f, top, WIDTH.toFloat(), top + height, fill)

        stroke.color = COLOR_BORDER
        stroke.strokeWidth = 2.5f
        stroke.pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        canvas.drawLine(0f, top, WIDTH.toFloat(), top, stroke)
        stroke.pathEffect = null

        // QR container on right (crisp integer module scaling + quiet zone)
        val qrBoxSize = 216f
        val qrLeft = WIDTH - PAD - qrBoxSize
        val qrTop = top + (height - qrBoxSize) / 2f
        val qrBoxRect = RectF(qrLeft, qrTop, qrLeft + qrBoxSize, qrTop + qrBoxSize)
        fill.color = Color.WHITE
        canvas.drawRoundRect(qrBoxRect, 22f, 22f, fill)
        stroke.color = 0x1A000000
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(qrBoxRect, 22f, 22f, stroke)

        val quietPad = 14f
        val innerArea = qrBoxSize - quietPad * 2f
        val modulePx = max(1, (innerArea / qr.size).toInt()).toFloat()
        val drawnSize = modulePx * qr.size
        val startX = qrBoxRect.centerX() - drawnSize / 2f
        val startY = qrBoxRect.centerY() - drawnSize / 2f
        fill.color = COLOR_INK
        for (my in 0 until qr.size) {
            for (mx in 0 until qr.size) {
                if (qr.get(mx, my)) {
                    val left = startX + mx * modulePx
                    val t = startY + my * modulePx
                    canvas.drawRect(left, t, left + modulePx, t + modulePx, fill)
                }
            }
        }

        // Brand badge + copy on left
        val markSize = 86f
        val markTop = top + (height - markSize) / 2f
        val markRect = RectF(PAD, markTop, PAD + markSize, markTop + markSize)
        fill.color = COLOR_ACCENT
        canvas.drawRoundRect(markRect, 24f, 24f, fill)

        // Crisp step-curve emblem inside mark
        stroke.color = Color.WHITE
        stroke.strokeWidth = 6.5f
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        val emblem = Path().apply {
            val l = markRect.left
            val t = markRect.top
            moveTo(l + 18f, t + 56f)
            lineTo(l + 32f, t + 56f)
            lineTo(l + 32f, t + 31f)
            lineTo(l + 52f, t + 31f)
            lineTo(l + 52f, t + 45f)
            lineTo(l + 68f, t + 45f)
        }
        canvas.drawPath(emblem, stroke)
        fill.color = 0xFFA5E4D6.toInt()
        canvas.drawCircle(markRect.left + 32f, markRect.top + 31f, 5.5f, fill)
        canvas.drawCircle(markRect.left + 52f, markRect.top + 45f, 5.5f, fill)

        val textLeft = markRect.right + 28f
        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 38f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 27f
        }
        val centerY = top + height / 2f
        canvas.drawText("OpenHOYI", textLeft, centerY - 22f, brandPaint)
        canvas.drawText(context.getString(R.string.curve_share_card_footer_line1), textLeft, centerY + 18f, hintPaint)
        canvas.drawText(context.getString(R.string.curve_share_card_footer_line2), textLeft, centerY + 54f, hintPaint)
    }

    private fun profileModeText(context: Context, doc: CustomCurveDocument): String = when (doc.controlMode) {
        CustomCurveDocument.ControlMode.PRESSURE -> context.getString(R.string.home_visual_pressure_mode)
        CustomCurveDocument.ControlMode.FLOW -> context.getString(R.string.home_visual_flow_mode)
        CustomCurveDocument.ControlMode.FLOW_RAW -> context.getString(R.string.home_visual_unknown_mode)
    }

    private fun buildMetaLine(context: Context, doc: CustomCurveDocument): String {
        val parts = mutableListOf(context.getString(R.string.curve_share_card_meta_stages, doc.stages.size))
        val cfg = doc.configuration
        if (cfg != null) {
            if (cfg.preinfusionSeconds > 0) {
                parts += context.getString(R.string.curve_share_card_meta_preinfusion, cfg.preinfusionSeconds)
            }
            if (doc.controlMode == CustomCurveDocument.ControlMode.FLOW) {
                parts += context.getString(
                    if (cfg.firstSegmentFlowMode) R.string.curve_share_card_meta_first_flow
                    else R.string.curve_share_card_meta_first_pressure,
                )
            }
        }
        return parts.joinToString(" · ")
    }
}
