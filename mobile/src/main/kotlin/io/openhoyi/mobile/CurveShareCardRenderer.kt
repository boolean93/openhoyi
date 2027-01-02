package io.openhoyi.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.ColorUtils
import io.nayuki.qrcodegen.QrCode
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Dedicated FileProvider isolating exported share card PNGs & JSONs in cacheDir/curve_share/. */
class CurveShareFileProvider : androidx.core.content.FileProvider()

/** Pure-JVM QR matrix wrapper so unit tests can verify encoding capacity without Android Bitmap. */
internal data class CurveQrMatrix(val size: Int, val modules: BooleanArray) {
    fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        fun encode(text: String, ecc: QrCode.Ecc = QrCode.Ecc.MEDIUM): CurveQrMatrix {
            val qr = QrCode.encodeText(text, ecc)
            val n = qr.size
            val bits = BooleanArray(n * n)
            for (y in 0 until n) {
                for (x in 0 until n) bits[y * n + x] = qr.getModule(x, y)
            }
            return CurveQrMatrix(n, bits)
        }
    }
}

/** Presentation options for curve recipe cards. */
internal data class CurveShareCardOptions(
    val theme: ShareCardTheme = ShareCardTheme.PORCELAIN,
    val includeQr: Boolean = true,
    val brewNote: String = "",
)

/**
 * Renders a 1080px-wide Porcelain / Obsidian recipe share card PNG for both single curves
 * ([CustomCurveDocument]) and multi-curve sequences ([CurveSequenceDocument]).
 */
internal object CurveShareCardRenderer {
    private const val WIDTH = 1080
    private const val PAD_X = 56f
    private const val TOP_PAD = 56f
    private const val CARD_GAP = 28f

    fun render(context: Context, doc: CustomCurveDocument): Bitmap =
        render(context, doc, CurveShareCardOptions())

    fun render(
        context: Context,
        doc: CustomCurveDocument,
        options: CurveShareCardOptions,
    ): Bitmap {
        val palette = ShareCardPalette.of(options.theme)
        val qr = if (options.includeQr) {
            CurveQrMatrix.encode(CurveShareCodec.encodeShareUrl(doc), io.nayuki.qrcodegen.QrCode.Ecc.LOW)
        } else null
        val preview = CurveStageParameters.preview(doc)
        val innerW = WIDTH - PAD_X * 2f

        val modeLabel = context.profileModeLabel(doc)
        val metaLine = buildMetaLine(context, doc)
        val modePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.pillInk
            textSize = 27f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val pillW = modePaint.measureText(modeLabel) + 46f
        val pillH = 52f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 52f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleMaxW = (innerW - pillW - 24f).coerceAtLeast(360f).toInt()
        val titleLayout = StaticLayout.Builder.obtain(doc.name, 0, doc.name.length, titlePaint, titleMaxW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .setMaxLines(2)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()

        val noteText = options.brewNote.trim().take(160)
        val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.subInk
            textSize = 28f
        }
        val noteLayout = if (noteText.isNotEmpty()) {
            StaticLayout.Builder.obtain(noteText, 0, noteText.length, notePaint, (innerW - 64f).toInt())
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(8f, 1f)
                .setMaxLines(3)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
        } else null

        val advStageCount = doc.advancedProfile?.stages?.size ?: doc.stages.size
        val headerH = 38f + titleLayout.height + 16f
        val kpiH = 140f
        val chartCardH = if (preview.renderable) 388f else 0f
        val stageRowH = if (advStageCount > 8) 58f else 74f
        val stagesCardH = 44f + advStageCount * stageRowH + 20f
        val noteCardH = if (noteLayout != null) 66f + noteLayout.height + 34f else 0f
        val footerH = ShareCardCanvasKit.brandFooterHeight(qr)
        var cursor = TOP_PAD + headerH + CARD_GAP + kpiH + CARD_GAP
        if (chartCardH > 0f) cursor += chartCardH + CARD_GAP
        cursor += stagesCardH + CARD_GAP
        if (noteCardH > 0f) cursor += noteCardH + CARD_GAP
        val totalHeight = (cursor + 12f + footerH).toInt().coerceAtLeast(960)

        val bitmap = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val wordmark = ShareCardCanvasKit.loadWordmark(context)

        ShareCardCanvasKit.drawCardFrame(canvas, WIDTH.toFloat(), totalHeight.toFloat(), palette)

        var y = TOP_PAD
        // Header: eyebrow + title + mode pill
        y = drawHeader(canvas, PAD_X, y, innerW, "RECIPE PROFILE · $metaLine", titleLayout, modeLabel, modePaint, pillW, pillH, palette)
        y += CARD_GAP

        // 3 KPI boxes
        val waterVal = doc.totalWaterLimitMl?.toString() ?: CurveDraftNumber.format(doc.assignedWaterTenthsMl, 1)
        drawKpiGrid(
            canvas = canvas,
            left = PAD_X,
            top = y,
            width = innerW,
            height = kpiH,
            items = listOf(
                KpiItem(context.getString(R.string.curve_share_card_temp), doc.temperatureC.toString(), "°C"),
                KpiItem(context.getString(R.string.curve_share_card_weight), CurveDraftNumber.format(doc.targetHundredthsGram, 2), "g"),
                KpiItem(context.getString(R.string.curve_share_card_water_limit), waterVal, "ml"),
            ),
            palette = palette,
        )
        y += kpiH + CARD_GAP

        // Stage profile chart card
        if (preview.renderable) {
            val chartCard = RectF(PAD_X, y, PAD_X + innerW, y + chartCardH)
            drawSurfaceCard(canvas, chartCard, palette)
            drawSingleCurveChart(canvas, context, chartCard, preview, doc, palette)
            y += chartCardH + CARD_GAP
        }

        // Stage list card
        val stagesCard = RectF(PAD_X, y, PAD_X + innerW, y + stagesCardH)
        drawSurfaceCard(canvas, stagesCard, palette)
        drawSingleStagesList(canvas, context, stagesCard, doc, preview, stageRowH, palette)
        y += stagesCardH + CARD_GAP

        // Optional brew note card
        if (noteLayout != null) {
            val noteCard = RectF(PAD_X, y, PAD_X + innerW, y + noteCardH)
            drawNoteCard(canvas, noteCard, context.getString(R.string.curve_share_note_card_heading), noteLayout, palette)
            y += noteCardH + CARD_GAP
        }

        val footerRect = RectF(0f, totalHeight - footerH, WIDTH.toFloat(), totalHeight.toFloat())
        ShareCardCanvasKit.drawBrandFooter(
            canvas = canvas,
            rect = footerRect,
            padX = PAD_X,
            palette = palette,
            wordmark = wordmark,
            title = "OpenHOYI",
            subtitleLine1 = if (qr != null) context.getString(R.string.curve_share_card_footer_line1)
            else context.getString(R.string.curve_share_footer_no_qr),
            subtitleLine2 = if (qr != null) context.getString(R.string.curve_share_card_footer_line2) else null,
            qr = qr,
        )

        wordmark?.recycle()
        return bitmap
    }

    fun render(context: Context, seq: CurveSequenceDocument): Bitmap =
        render(context, seq, CurveShareCardOptions())

    fun render(
        context: Context,
        seq: CurveSequenceDocument,
        options: CurveShareCardOptions,
    ): Bitmap {
        val palette = ShareCardPalette.of(options.theme)
        val qr = if (options.includeQr) {
            CurveQrMatrix.encode(CurveShareCodec.encodeShareUrl(seq), io.nayuki.qrcodegen.QrCode.Ecc.LOW)
        } else null
        val innerW = WIDTH - PAD_X * 2f

        val modeLabel = context.getString(
            when (seq.mode) {
                CurveSequenceDocument.Mode.AUTO_POUR -> R.string.curve_share_card_seq_auto_pour
                CurveSequenceDocument.Mode.CUSTOM_GROUP -> R.string.curve_share_card_seq_custom_group
            },
        )
        val metaLine = buildSequenceMetaLine(context, seq)
        val modePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.pillInk
            textSize = 27f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val pillW = modePaint.measureText(modeLabel) + 46f
        val pillH = 52f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 52f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleMaxW = (innerW - pillW - 24f).coerceAtLeast(360f).toInt()
        val titleLayout = StaticLayout.Builder.obtain(seq.name, 0, seq.name.length, titlePaint, titleMaxW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .setMaxLines(2)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()

        val noteText = options.brewNote.trim().take(160)
        val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.subInk
            textSize = 28f
        }
        val noteLayout = if (noteText.isNotEmpty()) {
            StaticLayout.Builder.obtain(noteText, 0, noteText.length, notePaint, (innerW - 64f).toInt())
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(8f, 1f)
                .setMaxLines(3)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
        } else null

        val rows = buildSequenceRows(context, seq, palette)
        val headerH = 38f + titleLayout.height + 16f
        val kpiH = 140f
        val chartCardH = 368f
        val rowH = 74f
        val listCardH = 44f + rows.size * rowH + 20f
        val noteCardH = if (noteLayout != null) 66f + noteLayout.height + 34f else 0f
        val footerH = ShareCardCanvasKit.brandFooterHeight(qr)
        var cursor = TOP_PAD + headerH + CARD_GAP + kpiH + CARD_GAP + chartCardH + CARD_GAP + listCardH + CARD_GAP
        if (noteCardH > 0f) cursor += noteCardH + CARD_GAP
        val totalHeight = (cursor + 12f + footerH).toInt().coerceAtLeast(1020)

        val bitmap = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val wordmark = ShareCardCanvasKit.loadWordmark(context)

        ShareCardCanvasKit.drawCardFrame(canvas, WIDTH.toFloat(), totalHeight.toFloat(), palette)

        var y = TOP_PAD
        y = drawHeader(canvas, PAD_X, y, innerW, "SEQUENCE PROFILE · $metaLine", titleLayout, modeLabel, modePaint, pillW, pillH, palette)
        y += CARD_GAP

        val thirdKpi = if (seq.targetHundredthsGram > 0) {
            KpiItem(context.getString(R.string.curve_share_card_weight), CurveDraftNumber.format(seq.targetHundredthsGram, 1), "g")
        } else {
            KpiItem(context.getString(R.string.curve_share_card_temp), seq.initialTemperatureC.toString(), "°C")
        }
        drawKpiGrid(
            canvas = canvas,
            left = PAD_X,
            top = y,
            width = innerW,
            height = kpiH,
            items = listOf(
                KpiItem(context.getString(R.string.curve_share_card_seq_total_water), seq.totalPlannedWaterMl.toString(), "ml"),
                KpiItem(context.getString(R.string.curve_share_card_seq_duration), formatDurationCompact(seq.estimatedTotalSeconds), ""),
                thirdKpi,
            ),
            palette = palette,
        )
        y += kpiH + CARD_GAP

        val chartCard = RectF(PAD_X, y, PAD_X + innerW, y + chartCardH)
        drawSurfaceCard(canvas, chartCard, palette)
        drawSequenceChart(canvas, context, chartCard, seq, palette)
        y += chartCardH + CARD_GAP

        val listCard = RectF(PAD_X, y, PAD_X + innerW, y + listCardH)
        drawSurfaceCard(canvas, listCard, palette)
        drawSequenceRowsList(canvas, listCard, rows, rowH, palette)
        y += listCardH + CARD_GAP

        if (noteLayout != null) {
            val noteCard = RectF(PAD_X, y, PAD_X + innerW, y + noteCardH)
            drawNoteCard(canvas, noteCard, context.getString(R.string.curve_share_note_card_heading), noteLayout, palette)
            y += noteCardH + CARD_GAP
        }

        val footerRect = RectF(0f, totalHeight - footerH, WIDTH.toFloat(), totalHeight.toFloat())
        ShareCardCanvasKit.drawBrandFooter(
            canvas = canvas,
            rect = footerRect,
            padX = PAD_X,
            palette = palette,
            wordmark = wordmark,
            title = "OpenHOYI",
            subtitleLine1 = if (qr != null) context.getString(R.string.curve_share_card_footer_line1)
            else context.getString(R.string.curve_share_footer_no_qr),
            subtitleLine2 = if (qr != null) context.getString(R.string.curve_share_card_footer_line2) else null,
            qr = qr,
        )

        wordmark?.recycle()
        return bitmap
    }

    fun writeSharedPng(context: Context, doc: CustomCurveDocument, options: CurveShareCardOptions = CurveShareCardOptions()): File {
        val bitmap = render(context, doc, options)
        return try {
            val slug = ShareMediaHelper.safeSlug(doc.id, "curve")
            ShareMediaHelper.writeCachePng(context, "openhoyi-$slug-${options.theme.key}.png", bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun writeSharedPng(context: Context, seq: CurveSequenceDocument, options: CurveShareCardOptions = CurveShareCardOptions()): File {
        val bitmap = render(context, seq, options)
        return try {
            val slug = ShareMediaHelper.safeSlug(seq.id, "sequence")
            ShareMediaHelper.writeCachePng(context, "openhoyi-$slug-${options.theme.key}.png", bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private data class KpiItem(val label: String, val value: String, val unit: String)
    private data class SequenceRow(
        val accentColor: Int,
        val leftLabel: String,
        val midValue: String,
        val midUnit: String,
        val rightNote: String,
    )

    private fun drawHeader(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        eyebrow: String,
        titleLayout: StaticLayout,
        modeLabel: String,
        modePaint: Paint,
        pillW: Float,
        pillH: Float,
        palette: ShareCardPalette,
    ): Float {
        val eyebrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 23f
            letterSpacing = 0.05f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val maxEyebrowW = (width - pillW - 24f).coerceAtLeast(240f)
        canvas.drawText(ShareCardCanvasKit.ellipsize(eyebrow, eyebrowPaint, maxEyebrowW), left, top + 22f, eyebrowPaint)

        // Mode pill top-right
        val pillRect = RectF(left + width - pillW, top + 2f, left + width, top + 2f + pillH)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.pillFill }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = palette.pillBorder }
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, fill)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, stroke)
        modePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(modeLabel, pillRect.centerX(), OpticalTextCentering.canvasBaseline(modePaint, pillRect.centerY()), modePaint)
        modePaint.textAlign = Paint.Align.LEFT

        canvas.save()
        canvas.translate(left, top + 38f)
        titleLayout.draw(canvas)
        canvas.restore()
        return top + 38f + titleLayout.height + 16f
    }

    private fun drawSurfaceCard(canvas: Canvas, rect: RectF, palette: ShareCardPalette) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.cardFill }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = palette.cardBorder }
        canvas.drawRoundRect(rect, 28f, 28f, fill)
        canvas.drawRoundRect(rect, 28f, 28f, stroke)
    }

    private fun drawKpiGrid(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        items: List<KpiItem>,
        palette: ShareCardPalette,
    ) {
        val gap = 18f
        val boxW = (width - gap * (items.size - 1)) / items.size
        val lblPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.muted; textSize = 24f }
        val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.muted; textSize = 25f }

        items.forEachIndexed { idx, item ->
            val x = left + idx * (boxW + gap)
            val rect = RectF(x, top, x + boxW, top + height)
            drawSurfaceCard(canvas, rect, palette)
            canvas.drawText(item.label, x + 26f, top + 46f, lblPaint)
            val valueY = top + 106f
            canvas.drawText(item.value, x + 26f, valueY, valPaint)
            if (item.unit.isNotEmpty()) {
                val vw = valPaint.measureText(item.value)
                canvas.drawText(item.unit, x + 26f + vw + 6f, valueY - 2f, unitPaint)
            }
        }
    }

    private fun drawSingleCurveChart(
        canvas: Canvas,
        context: Context,
        card: RectF,
        preview: CurveStageParameters.Preview,
        doc: CustomCurveDocument,
        palette: ShareCardPalette,
    ) {
        val pad = 32f
        val headY = card.top + pad + 20f
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(context.getString(R.string.curve_share_card_chart_title), card.left + pad, headY, titlePaint)

        // Legend top-right
        val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.muted; textSize = 22f }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        var rx = card.right - pad
        if (preview.hasFlow) {
            val label = context.getString(R.string.curve_share_card_legend_flow)
            val w = legendPaint.measureText(label)
            canvas.drawText(label, rx - w, headY, legendPaint)
            dotPaint.color = palette.coffeeFlow
            canvas.drawRoundRect(RectF(rx - w - 26f, headY - 12f, rx - w - 8f, headY - 4f), 4f, 4f, dotPaint)
            rx -= w + 48f
        }
        if (preview.hasPressure) {
            val label = context.getString(R.string.curve_share_card_legend_pressure)
            val w = legendPaint.measureText(label)
            canvas.drawText(label, rx - w, headY, legendPaint)
            dotPaint.color = palette.pressure
            canvas.drawRoundRect(RectF(rx - w - 26f, headY - 12f, rx - w - 8f, headY - 4f), 4f, 4f, dotPaint)
        }

        val plotLeft = card.left + pad + 44f
        val plotRight = card.right - pad
        val plotTop = headY + 42f
        val plotBottom = card.bottom - 56f
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        val peakTarget = preview.stages.maxOfOrNull { it.target / 10f } ?: 0f
        val maxVal = max(
            if (preview.hasPressure) 12f else 6f,
            if (peakTarget > 0f) ceil(peakTarget / 3f) * 3f else 12f,
        )

        // Horizontal gridlines & axis labels
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = palette.gridLine
            strokeWidth = 2f
            pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
        }
        val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.axisInk
            textSize = 21f
            textAlign = Paint.Align.RIGHT
            fontFeatureSettings = "tnum"
        }
        for (i in 0..3) {
            val frac = i / 3f
            val gy = plotBottom - frac * plotH
            gridPaint.pathEffect = if (i == 0) null else DashPathEffect(floatArrayOf(8f, 8f), 0f)
            canvas.drawLine(plotLeft, gy, plotRight, gy, gridPaint)
            val tick = (maxVal * frac).toInt()
            canvas.drawText(tick.toString(), plotLeft - 12f, gy + 7f, axisPaint)
        }

        // Stage bands proportional to water volume (with safe min width)
        val adv = doc.advancedProfile
        val stages = preview.stages
        val waters = if (adv != null) {
            adv.stages.indices.map { idx -> max(10, adv.effectiveSafetyWaterMl(idx) * 10).toFloat() }
        } else {
            doc.stages.map { max(10, it.waterTenthsMl).toFloat() }
        }
        val totalWater = waters.sum().coerceAtLeast(1f)
        val stageColors = stagePalette(palette)
        val bandGap = if (stages.size > 10) 4f else 8f
        val usableW = (plotW - bandGap * (stages.size - 1)).coerceAtLeast(1f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
        }
        val valLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 23f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        val xLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.axisInk
            textSize = 21f
            textAlign = Paint.Align.CENTER
        }

        var sx = plotLeft
        val sparseMode = stages.size > 6
        val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = ColorUtils.setAlphaComponent(palette.temperature, if (palette.dark) 95 else 75)
        }
        stages.forEachIndexed { idx, stage ->
            val sw = usableW * (waters[idx] / totalWater)
            val advStage = adv?.stages?.getOrNull(idx)
            val isBloom = advStage?.action == AdvancedCurveProfile.StageAction.BLOOM
            val accent = if (isBloom) palette.temperature else stageColor(stage.unit, idx, stageColors, palette)
            val cx = sx + sw / 2f

            if (isBloom) {
                val bandRect = RectF(sx, plotTop, sx + sw, plotBottom)
                fillPaint.color = ColorUtils.setAlphaComponent(palette.temperature, if (palette.dark) 44 else 28)
                canvas.drawRoundRect(bandRect, 6f, 6f, fillPaint)
                canvas.save()
                canvas.clipRect(bandRect)
                var hx = sx - plotH
                while (hx < sx + sw + plotH) {
                    canvas.drawLine(hx, plotBottom, hx + plotH, plotTop, hatchPaint)
                    hx += 18f
                }
                canvas.restore()
                if (!sparseMode) {
                    valLabelPaint.color = palette.temperature
                    canvas.drawText(
                        context.getString(R.string.advanced_action_bloom),
                        cx,
                        OpticalTextCentering.canvasBaseline(valLabelPaint, plotTop + plotH * 0.5f),
                        valLabelPaint,
                    )
                }
            } else {
                val value = (stage.target / 10f).coerceIn(0f, maxVal)
                val sy = plotBottom - (value / maxVal) * plotH
                val bandRect = RectF(sx, sy, sx + sw, plotBottom)

                fillPaint.color = ColorUtils.setAlphaComponent(accent, if (palette.dark) 54 else 34)
                canvas.drawRoundRect(bandRect, if (sparseMode) 4f else 8f, if (sparseMode) 4f else 8f, fillPaint)

                linePaint.color = accent
                linePaint.strokeWidth = if (sparseMode) 4f else 6f
                canvas.drawLine(sx + 2f, sy, sx + sw - 2f, sy, linePaint)

                if (!sparseMode) {
                    val unitText = when (stage.unit) {
                        CurveStageParameters.Unit.PRESSURE_BAR -> "bar"
                        CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> "ml/s"
                        CurveStageParameters.Unit.RAW_UNKNOWN -> ""
                    }
                    val valStr = "${CurveDraftNumber.format(stage.target, 1)}${if (unitText.isNotEmpty()) " $unitText" else ""}"
                    valLabelPaint.color = accent
                    canvas.drawText(valStr, cx, (sy - 14f).coerceAtLeast(plotTop - 6f), valLabelPaint)
                }
            }

            if (!sparseMode) {
                val waterMl = advStage?.let { st ->
                    when (st.exitType) {
                        AdvancedCurveProfile.ExitConditionType.WEIGHT -> "${CurveDraftNumber.format(st.exitValue, 2)}g"
                        AdvancedCurveProfile.ExitConditionType.TIME -> "${st.exitValue}s"
                        AdvancedCurveProfile.ExitConditionType.WATER -> "${CurveDraftNumber.format(st.exitValue, 1)}ml"
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> "≥${CurveDraftNumber.format(st.exitValue, 1)}bar"
                        AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> "≤${CurveDraftNumber.format(st.exitValue, 1)}bar"
                        AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> "≥${CurveDraftNumber.format(st.exitValue, 1)}ml/s"
                        AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> "≤${CurveDraftNumber.format(st.exitValue, 1)}ml/s"
                    }
                } ?: "${CurveDraftNumber.format(doc.stages.getOrNull(idx)?.waterTenthsMl ?: 0, 1)}ml"
                val stageCaption = context.getString(R.string.curve_share_card_stage_label, idx + 1) + " · $waterMl"
                canvas.drawText(ShareCardCanvasKit.ellipsize(stageCaption, xLabelPaint, sw + 16f), cx, plotBottom + 34f, xLabelPaint)
            } else {
                val showTick = idx == 0 || idx == stages.lastIndex || (idx + 1) % 5 == 0
                val tooClose = idx != stages.lastIndex && (stages.lastIndex - idx) <= 1
                if (showTick && !tooClose) {
                    canvas.drawText("#${idx + 1}", cx, plotBottom + 34f, xLabelPaint)
                }
            }
            sx += sw + bandGap
        }
    }

    private fun drawSingleStagesList(
        canvas: Canvas,
        context: Context,
        card: RectF,
        doc: CustomCurveDocument,
        preview: CurveStageParameters.Preview,
        rowH: Float,
        palette: ShareCardPalette,
    ) {
        val padX = 32f
        val stageColors = stagePalette(palette)
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 29f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 27f
            textAlign = Paint.Align.RIGHT
            fontFeatureSettings = "tnum"
        }
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.rule; strokeWidth = 2f }

        var y = card.top + 22f
        val adv = doc.advancedProfile
        if (adv != null) {
            adv.stages.forEachIndexed { idx, st ->
                val unit = preview.stages.getOrNull(idx)?.unit ?: CurveStageParameters.Unit.PRESSURE_BAR
                val accent = if (st.action == AdvancedCurveProfile.StageAction.BLOOM) palette.temperature
                    else stageColor(unit, idx, stageColors, palette)
                val cy = y + rowH / 2f
                dotPaint.color = accent
                canvas.drawCircle(card.left + padX + 10f, cy, 8f, dotPaint)
                val title = context.getString(R.string.curve_share_card_stage_label, idx + 1)
                canvas.drawText(title, card.left + padX + 34f, OpticalTextCentering.canvasBaseline(leftPaint, cy), leftPaint)
                val targetStr = when (st.action) {
                    AdvancedCurveProfile.StageAction.BLOOM -> context.getString(R.string.advanced_action_bloom)
                    AdvancedCurveProfile.StageAction.FLOW -> "${CurveDraftNumber.format(st.targetTenths, 1)} ml/s"
                    AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT,
                    AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW -> "${CurveDraftNumber.format(st.targetTenths, 1)} bar"
                }
                fun formatCond(type: AdvancedCurveProfile.ExitConditionType, value: Int): String = when (type) {
                    AdvancedCurveProfile.ExitConditionType.WEIGHT -> "${CurveDraftNumber.format(value, 2)} g"
                    AdvancedCurveProfile.ExitConditionType.TIME -> "$value s"
                    AdvancedCurveProfile.ExitConditionType.WATER -> "${CurveDraftNumber.format(value, 1)} ml"
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER -> "≥ ${CurveDraftNumber.format(value, 1)} bar"
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER -> "≤ ${CurveDraftNumber.format(value, 1)} bar"
                    AdvancedCurveProfile.ExitConditionType.FLOW_OVER -> "≥ ${CurveDraftNumber.format(value, 1)} ml/s"
                    AdvancedCurveProfile.ExitConditionType.FLOW_UNDER -> "≤ ${CurveDraftNumber.format(value, 1)} ml/s"
                }
                val exitStr = buildString {
                    append(formatCond(st.exitType, st.exitValue))
                    st.secondaryExitCondition?.let { sec ->
                        append(" / ").append(formatCond(sec.type, sec.value))
                    }
                }
                canvas.drawText("$targetStr  ·  $exitStr", card.right - padX, OpticalTextCentering.canvasBaseline(rightPaint, cy), rightPaint)
                if (idx < adv.stages.lastIndex) {
                    canvas.drawLine(card.left + padX, y + rowH, card.right - padX, y + rowH, rulePaint)
                }
                y += rowH
            }
            return
        }
        doc.stages.forEachIndexed { idx, stage ->
            val unit = preview.stages.getOrNull(idx)?.unit ?: CurveStageParameters.Unit.RAW_UNKNOWN
            val accent = stageColor(unit, idx, stageColors, palette)
            val cy = y + rowH / 2f
            dotPaint.color = accent
            canvas.drawCircle(card.left + padX + 10f, cy, 9f, dotPaint)

            val title = context.getString(R.string.curve_share_card_stage_label, idx + 1)
            canvas.drawText(title, card.left + padX + 34f, OpticalTextCentering.canvasBaseline(leftPaint, cy), leftPaint)

            val targetStr = when (unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> "${CurveDraftNumber.format(stage.target, 1)} bar"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> "${CurveDraftNumber.format(stage.target, 1)} ml/s"
                CurveStageParameters.Unit.RAW_UNKNOWN -> stage.target.toString()
            }
            val waterStr = "${CurveDraftNumber.format(stage.waterTenthsMl, 1)} ml"
            canvas.drawText("$targetStr  ·  $waterStr", card.right - padX, OpticalTextCentering.canvasBaseline(rightPaint, cy), rightPaint)

            if (idx < doc.stages.lastIndex) {
                canvas.drawLine(card.left + padX, y + rowH, card.right - padX, y + rowH, rulePaint)
            }
            y += rowH
        }
    }

    private fun drawSequenceChart(
        canvas: Canvas,
        context: Context,
        card: RectF,
        seq: CurveSequenceDocument,
        palette: ShareCardPalette,
    ) {
        val pad = 32f
        val headY = card.top + pad + 20f
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(context.getString(R.string.curve_share_card_seq_timeline_title), card.left + pad, headY, titlePaint)

        val plotLeft = card.left + pad
        val plotRight = card.right - pad
        val plotTop = headY + 34f
        val plotBottom = card.bottom - 52f
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        val colors = stagePalette(palette)
        val runs = seq.buildRuns()
        val blocks: List<Triple<String, Float, Int>> = runs.mapIndexed { i, run ->
            Triple("#${i + 1}", run.plannedWaterMl.toFloat(), colors[i % colors.size])
        }
        val maxWater = blocks.maxOfOrNull { it.second }?.coerceAtLeast(10f) ?: 50f
        val gap = 12f
        val barW = ((plotW - gap * (blocks.size - 1)) / blocks.size.coerceAtLeast(1)).coerceAtLeast(12f)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val topPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND }
        val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 21f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        val lblPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.axisInk; textSize = 20f; textAlign = Paint.Align.CENTER }
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.gridLine; strokeWidth = 2f }
        canvas.drawLine(plotLeft, plotBottom, plotRight, plotBottom, basePaint)

        blocks.forEachIndexed { idx, (label, water, color) ->
            val bx = plotLeft + idx * (barW + gap)
            val bh = (water / maxWater) * (plotH - 28f)
            val by = plotBottom - bh
            fillPaint.color = ColorUtils.setAlphaComponent(color, if (palette.dark) 62 else 40)
            canvas.drawRoundRect(RectF(bx, by, bx + barW, plotBottom), 10f, 10f, fillPaint)
            topPaint.color = color
            canvas.drawLine(bx + 4f, by, bx + barW - 4f, by, topPaint)
            val cx = bx + barW / 2f
            valPaint.color = color
            canvas.drawText("${water.toInt()}ml", cx, by - 10f, valPaint)
            canvas.drawText(ShareCardCanvasKit.ellipsize(label, lblPaint, barW + 8f), cx, plotBottom + 32f, lblPaint)
        }
    }

    private fun drawSequenceRowsList(
        canvas: Canvas,
        card: RectF,
        rows: List<SequenceRow>,
        rowH: Float,
        palette: ShareCardPalette,
    ) {
        val padX = 32f
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 25f
            textAlign = Paint.Align.RIGHT
            fontFeatureSettings = "tnum"
        }
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.rule; strokeWidth = 2f }

        var y = card.top + 22f
        rows.forEachIndexed { idx, row ->
            val cy = y + rowH / 2f
            dotPaint.color = row.accentColor
            canvas.drawCircle(card.left + padX + 10f, cy, 9f, dotPaint)

            val rightText = "${row.midValue}${row.midUnit}  ·  ${row.rightNote}"
            val rightW = rightPaint.measureText(rightText)
            val maxLeftW = (card.width() - padX * 2f - 48f - rightW).coerceAtLeast(180f)
            canvas.drawText(ShareCardCanvasKit.ellipsize(row.leftLabel, leftPaint, maxLeftW), card.left + padX + 34f, cy + 9f, leftPaint)
            canvas.drawText(rightText, card.right - padX, cy + 9f, rightPaint)

            if (idx < rows.lastIndex) {
                canvas.drawLine(card.left + padX, y + rowH, card.right - padX, y + rowH, rulePaint)
            }
            y += rowH
        }
    }

    private fun drawNoteCard(
        canvas: Canvas,
        rect: RectF,
        heading: String,
        layout: StaticLayout,
        palette: ShareCardPalette,
    ) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = palette.noteFill }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = palette.cardBorder }
        canvas.drawRoundRect(rect, 24f, 24f, fill)
        canvas.drawRoundRect(rect, 24f, 24f, stroke)

        val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = 22f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(heading, rect.left + 32f, rect.top + 42f, headPaint)
        canvas.save()
        canvas.translate(rect.left + 32f, rect.top + 60f)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun stagePalette(palette: ShareCardPalette): IntArray = intArrayOf(
        palette.pressure,
        palette.coffeeFlow,
        palette.waterFlow,
        palette.temperature,
    )

    private fun stageColor(
        unit: CurveStageParameters.Unit,
        idx: Int,
        colors: IntArray,
        palette: ShareCardPalette,
    ): Int = when (unit) {
        CurveStageParameters.Unit.PRESSURE_BAR -> colors[idx % colors.size]
        CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> colors[(idx + 1) % colors.size]
        CurveStageParameters.Unit.RAW_UNKNOWN -> palette.muted
    }

    private fun buildMetaLine(context: Context, doc: CustomCurveDocument): String {
        doc.advancedProfile?.let { adv ->
            return listOf(
                context.getString(R.string.curve_share_card_meta_stages, adv.stages.size),
                context.getString(R.string.advanced_app_only_badge),
            ).joinToString(" · ")
        }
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

    private fun buildSequenceMetaLine(context: Context, seq: CurveSequenceDocument): String = when (seq.mode) {
        CurveSequenceDocument.Mode.AUTO_POUR -> {
            val c = requireNotNull(seq.autoPour)
            context.getString(
                R.string.curve_share_card_seq_meta_auto_pour,
                c.pours,
                CurveDraftNumber.format(c.doseTenthsGram, 1),
                CurveDraftNumber.format(c.flowTenthsMlPerSecond, 1),
            )
        }
        CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
            val g = requireNotNull(seq.customGroup)
            context.getString(R.string.curve_share_card_seq_meta_group, g.steps.size, seq.totalRunsCount)
        }
    }

    private fun buildSequenceRows(
        context: Context,
        seq: CurveSequenceDocument,
        palette: ShareCardPalette,
    ): List<SequenceRow> {
        val colors = stagePalette(palette)
        return when (seq.mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> {
                val c = requireNotNull(seq.autoPour)
                data class PourKey(val waterMl: Int, val tempC: Int, val cycleSec: Int, val isBloom: Boolean)
                val groups = mutableListOf<Triple<Int, Int, PourKey>>()
                for (i in 0 until c.pours) {
                    val key = PourKey(
                        waterMl = c.pourWaterMl(i),
                        tempC = c.temperatureForPour(i),
                        cycleSec = c.cyclePeriodSeconds(i),
                        isBloom = i == 0 && (c.firstPourMl != null || c.firstCycleSeconds != null),
                    )
                    val last = groups.lastOrNull()
                    if (last != null && !last.third.isBloom && !key.isBloom && last.third == key) {
                        groups[groups.lastIndex] = Triple(last.first, i, key)
                    } else {
                        groups += Triple(i, i, key)
                    }
                }
                groups.mapIndexed { idx, (start, end, key) ->
                    val count = end - start + 1
                    val leftText = if (count == 1) {
                        val base = context.getString(R.string.curve_share_card_seq_pour_row, start + 1)
                        if (key.isBloom) "$base · ${context.getString(R.string.curve_share_card_seq_bloom)}" else base
                    } else {
                        context.getString(R.string.curve_share_card_seq_pour_range, start + 1, end + 1, count)
                    }
                    val rightText = "${key.tempC}°C · ${context.getString(R.string.curve_share_card_seq_cycle, key.cycleSec)}"
                    SequenceRow(
                        accentColor = colors[idx % colors.size],
                        leftLabel = leftText,
                        midValue = key.waterMl.toString(),
                        midUnit = " ml",
                        rightNote = rightText,
                    )
                }
            }
            CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
                val g = requireNotNull(seq.customGroup)
                g.steps.mapIndexed { idx, step ->
                    val waterMl = step.curve.totalWaterLimitMl ?: max(1, step.curve.assignedWaterTenthsMl / 10)
                    val left = if (step.repeatCount > 1) "${step.stepName} ×${step.repeatCount}" else step.stepName
                    SequenceRow(
                        accentColor = colors[idx % colors.size],
                        leftLabel = left,
                        midValue = waterMl.toString(),
                        midUnit = " ml",
                        rightNote = "${step.curve.temperatureC}°C · ${context.getString(R.string.curve_share_card_seq_rest, step.restAfterSeconds)}",
                    )
                }
            }
        }
    }

    private fun formatDurationCompact(seconds: Int): String = if (seconds >= 60) {
        val m = seconds / 60
        val s = seconds % 60
        if (s == 0) "${m}m" else "${m}m${s}s"
    } else {
        "${seconds}s"
    }
}
