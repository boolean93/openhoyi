package io.openhoyi.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import io.nayuki.qrcodegen.QrCode
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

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
 * Renders a monochrome ticket-style recipe card PNG (1080px wide) with precision dot-grid frame,
 * dark A1 hero carrying the Open/HOYI geometric wordmark ghost, borderless stage profile chart,
 * clean stage list, perforated divider, and solid-white scannable QR code.
 */
internal object CurveShareCardRenderer {
    private const val WIDTH = 1080
    private const val OUTER_PAD = 44f
    private const val INNER_PAD = 52f
    private const val TICKET_RADIUS = 44f
    private const val PERF_HEIGHT = 48f
    private const val NOTCH_RADIUS = 22f

    private const val COLOR_CANVAS = 0xFFEAECEF.toInt()
    private const val COLOR_SURFACE = 0xFFFFFFFF.toInt()
    private const val COLOR_FOOTER = 0xFFF5F6F8.toInt()
    private const val COLOR_HERO_TOP = 0xFF13151A.toInt()
    private const val COLOR_HERO_BOTTOM = 0xFF08090B.toInt()
    private const val COLOR_INK = 0xFF0B0C0E.toInt()
    private const val COLOR_INK_SOFT = 0xFF1C1F24.toInt()
    private const val COLOR_SUBTLE = 0xFF525862.toInt()
    private const val COLOR_MUTED = 0xFF757B85.toInt()
    private const val COLOR_LIGHT_MUTED = 0xFF8E949E.toInt()
    private const val COLOR_HERO_META = 0xFF9BA1AA.toInt()
    private const val COLOR_HERO_UNIT = 0xFFA6ACB5.toInt()
    private const val COLOR_RULE = 0xFFF0F1F4.toInt()
    private const val COLOR_RULE_STRONG = 0xFFE2E5EA.toInt()
    private const val COLOR_PERF_DASH = 0xFFD2D6DE.toInt()
    private const val COLOR_PRESSURE = 0xFF2563EB.toInt()
    private const val COLOR_FLOW = 0xFF111315.toInt()

    private val FLOW_STAGE_SHADES = intArrayOf(
        0xFF111315.toInt(),
        0xFF3E444D.toInt(),
        0xFF6B7280.toInt(),
        0xFF9CA3AF.toInt(),
    )

    // Normalized wordmark crop inside mipmap/ic_mobile_foreground.png (432x432 alpha bbox 103,150..329,272).
    private const val LOGO_CROP_LEFT = 0.238f
    private const val LOGO_CROP_TOP = 0.347f
    private const val LOGO_CROP_RIGHT = 0.762f
    private const val LOGO_CROP_BOTTOM = 0.630f
    private const val LOGO_ASPECT = 226f / 122f

    fun render(context: Context, doc: CustomCurveDocument): Bitmap {
        val shareUrl = CurveShareCodec.encodeShareUrl(doc)
        val qr = CurveQrMatrix.encode(shareUrl)
        val preview = CurveStageParameters.preview(doc)
        val ticketLeft = OUTER_PAD
        val ticketRight = WIDTH - OUTER_PAD
        val ticketWidth = ticketRight - ticketLeft
        val innerWidth = ticketWidth - INNER_PAD * 2f

        val modeLabel = context.profileModeLabel(doc)
        val modePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val pillWidth = modePaint.measureText(modeLabel) + 46f
        val pillHeight = 52f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 54f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleLayout = StaticLayout.Builder.obtain(doc.name, 0, doc.name.length, titlePaint, innerWidth.toInt().coerceAtLeast(320))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .setMaxLines(3)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()

        val metaLine = buildMetaLine(context, doc)
        val heroTopPad = 48f
        val eyebrowRowHeight = 56f
        val heroKpiTopGap = 36f
        val heroKpiHeight = 114f
        val heroBottomPad = 42f
        val heroHeight = heroTopPad + eyebrowRowHeight + 22f + titleLayout.height + 42f + heroKpiTopGap + heroKpiHeight + heroBottomPad

        val bodyTopPad = 44f
        val secHeaderHeight = 42f
        val chartHeight = if (preview.renderable) 276f else 0f
        val stageRowHeight = 76f
        val stagesHeight = doc.stages.size * stageRowHeight
        val bodyBottomPad = 24f
        val bodyHeight = bodyTopPad + secHeaderHeight + (if (chartHeight > 0f) 14f + chartHeight + 18f else 18f) + stagesHeight + bodyBottomPad

        val footerHeight = 276f
        val ticketHeight = heroHeight + bodyHeight + PERF_HEIGHT + footerHeight
        val totalHeight = (OUTER_PAD * 2f + ticketHeight).roundToInt()

        val bitmap = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        // 0. Clean solid matte outer canvas
        canvas.drawColor(COLOR_CANVAS)

        // Subtle soft layered drop shadow under the ticket
        val ticketRect = RectF(ticketLeft, OUTER_PAD, ticketRight, OUTER_PAD + ticketHeight)
        fillPaint.color = 0x0A000000
        canvas.drawRoundRect(
            RectF(ticketRect.left - 4f, ticketRect.top + 10f, ticketRect.right + 4f, ticketRect.bottom + 18f),
            TICKET_RADIUS + 4f,
            TICKET_RADIUS + 4f,
            fillPaint,
        )
        fillPaint.color = 0x10000000
        canvas.drawRoundRect(
            RectF(ticketRect.left, ticketRect.top + 5f, ticketRect.right, ticketRect.bottom + 9f),
            TICKET_RADIUS,
            TICKET_RADIUS,
            fillPaint,
        )

        val wordmarkBitmap = loadWordmarkBitmap(context)
        try {
            val clipPath = Path().apply { addRoundRect(ticketRect, TICKET_RADIUS, TICKET_RADIUS, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)

            var y = OUTER_PAD

            // 1. Dark A1 Hero with official Open/HOYI geometric wordmark ghost
            val heroRect = RectF(ticketLeft, y, ticketRight, y + heroHeight)
            drawHero(
                context = context,
                canvas = canvas,
                rect = heroRect,
                doc = doc,
                titleLayout = titleLayout,
                metaLine = metaLine,
                modeLabel = modeLabel,
                modePaint = modePaint,
                pillWidth = pillWidth,
                pillHeight = pillHeight,
                wordmark = wordmarkBitmap,
                fill = fillPaint,
                stroke = strokePaint,
            )
            y += heroHeight

            // 2. White body: borderless step profile chart + clean thin-divider stage rows
            val bodyRect = RectF(ticketLeft, y, ticketRight, y + bodyHeight)
            fillPaint.color = COLOR_SURFACE
            canvas.drawRect(bodyRect, fillPaint)
            drawBody(
                context = context,
                canvas = canvas,
                rect = bodyRect,
                doc = doc,
                preview = preview,
                chartHeight = chartHeight,
                stageRowHeight = stageRowHeight,
                fill = fillPaint,
                stroke = strokePaint,
            )
            y += bodyHeight

            // 3. Ticket perforation strip (split white / footer tone + dashed line)
            val perfMid = y + PERF_HEIGHT / 2f
            fillPaint.color = COLOR_SURFACE
            canvas.drawRect(ticketLeft, y, ticketRight, perfMid, fillPaint)
            fillPaint.color = COLOR_FOOTER
            canvas.drawRect(ticketLeft, perfMid, ticketRight, y + PERF_HEIGHT, fillPaint)
            strokePaint.color = COLOR_PERF_DASH
            strokePaint.strokeWidth = 3f
            strokePaint.pathEffect = DashPathEffect(floatArrayOf(14f, 12f), 0f)
            canvas.drawLine(ticketLeft + 36f, perfMid, ticketRight - 36f, perfMid, strokePaint)
            strokePaint.pathEffect = null
            y += PERF_HEIGHT

            // 4. Ticket footer: real OpenHOYI icon + brand copy + solid-white QR box
            val footerRect = RectF(ticketLeft, y, ticketRight, y + footerHeight)
            drawFooter(context, canvas, footerRect, qr, wordmarkBitmap, fillPaint, strokePaint)

            canvas.restore()

            // Perforation side notches punched into the outer canvas tone
            fillPaint.color = COLOR_CANVAS
            canvas.drawCircle(ticketLeft, perfMid, NOTCH_RADIUS, fillPaint)
            canvas.drawCircle(ticketRight, perfMid, NOTCH_RADIUS, fillPaint)
        } finally {
            wordmarkBitmap?.recycle()
        }

        return bitmap
    }

    fun writeSharedPng(context: Context, doc: CustomCurveDocument): File =
        writeBitmapPng(context, "openhoyi-curve-${System.currentTimeMillis()}.png", render(context, doc))

    fun writeSharedPng(context: Context, seq: CurveSequenceDocument): File =
        writeBitmapPng(context, "openhoyi-sequence-${System.currentTimeMillis()}.png", render(context, seq))

    private fun writeBitmapPng(context: Context, fileName: String, bitmap: Bitmap): File {
        val dir = File(context.cacheDir, "curve_share").apply { mkdirs() }
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { runCatching { it.delete() } }
        val file = File(dir, fileName)
        try {
            FileOutputStream(file).use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compression failed" }
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private data class SequenceRow(
        val accentColor: Int,
        val leftLabel: String,
        val midValue: String,
        val midUnit: String,
        val rightNote: String,
    )

    fun render(context: Context, seq: CurveSequenceDocument): Bitmap {
        val shareUrl = CurveShareCodec.encodeShareUrl(seq)
        val qr = CurveQrMatrix.encode(shareUrl)
        val segments = seq.timelineSegments()
        val rows = buildSequenceRows(context, seq)

        val ticketLeft = OUTER_PAD
        val ticketRight = WIDTH - OUTER_PAD
        val ticketWidth = ticketRight - ticketLeft
        val innerWidth = ticketWidth - INNER_PAD * 2f

        val modeLabel = context.getString(
            if (seq.mode == CurveSequenceDocument.Mode.AUTO_POUR) R.string.curve_share_card_seq_auto_pour
            else R.string.curve_share_card_seq_custom_group,
        )
        val modePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val pillWidth = modePaint.measureText(modeLabel) + 46f
        val pillHeight = 52f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 54f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val titleLayout = StaticLayout.Builder.obtain(seq.name, 0, seq.name.length, titlePaint, innerWidth.toInt().coerceAtLeast(320))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .setMaxLines(3)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()

        val metaLine = buildSequenceMetaLine(context, seq)
        val heroHeight = 48f + 56f + 22f + titleLayout.height + 42f + 36f + 114f + 42f

        val chartHeight = if (segments.isNotEmpty()) 252f else 0f
        val rowHeight = 76f
        val bodyHeight = 44f + 42f + (if (chartHeight > 0f) 14f + chartHeight + 18f else 18f) + rows.size * rowHeight + 24f

        val footerHeight = 276f
        val ticketHeight = heroHeight + bodyHeight + PERF_HEIGHT + footerHeight
        val totalHeight = (OUTER_PAD * 2f + ticketHeight).roundToInt()

        val bitmap = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        canvas.drawColor(COLOR_CANVAS)

        val ticketRect = RectF(ticketLeft, OUTER_PAD, ticketRight, OUTER_PAD + ticketHeight)
        fillPaint.color = 0x0A000000
        canvas.drawRoundRect(
            RectF(ticketRect.left - 4f, ticketRect.top + 10f, ticketRect.right + 4f, ticketRect.bottom + 18f),
            TICKET_RADIUS + 4f,
            TICKET_RADIUS + 4f,
            fillPaint,
        )
        fillPaint.color = 0x10000000
        canvas.drawRoundRect(
            RectF(ticketRect.left, ticketRect.top + 5f, ticketRect.right, ticketRect.bottom + 9f),
            TICKET_RADIUS,
            TICKET_RADIUS,
            fillPaint,
        )

        val wordmarkBitmap = loadWordmarkBitmap(context)
        try {
            val clipPath = Path().apply { addRoundRect(ticketRect, TICKET_RADIUS, TICKET_RADIUS, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)

            var y = OUTER_PAD
            val heroRect = RectF(ticketLeft, y, ticketRight, y + heroHeight)
            drawSequenceHero(
                context = context,
                canvas = canvas,
                rect = heroRect,
                seq = seq,
                titleLayout = titleLayout,
                metaLine = metaLine,
                modeLabel = modeLabel,
                modePaint = modePaint,
                pillWidth = pillWidth,
                pillHeight = pillHeight,
                wordmark = wordmarkBitmap,
                fill = fillPaint,
                stroke = strokePaint,
            )
            y += heroHeight

            val bodyRect = RectF(ticketLeft, y, ticketRight, y + bodyHeight)
            fillPaint.color = COLOR_SURFACE
            canvas.drawRect(bodyRect, fillPaint)
            drawSequenceBody(
                context = context,
                canvas = canvas,
                rect = bodyRect,
                segments = segments,
                rows = rows,
                chartHeight = chartHeight,
                rowHeight = rowHeight,
                fill = fillPaint,
                stroke = strokePaint,
            )
            y += bodyHeight

            val perfMid = y + PERF_HEIGHT / 2f
            fillPaint.color = COLOR_SURFACE
            canvas.drawRect(ticketLeft, y, ticketRight, perfMid, fillPaint)
            fillPaint.color = COLOR_FOOTER
            canvas.drawRect(ticketLeft, perfMid, ticketRight, y + PERF_HEIGHT, fillPaint)
            strokePaint.color = COLOR_PERF_DASH
            strokePaint.strokeWidth = 3f
            strokePaint.pathEffect = DashPathEffect(floatArrayOf(14f, 12f), 0f)
            canvas.drawLine(ticketLeft + 36f, perfMid, ticketRight - 36f, perfMid, strokePaint)
            strokePaint.pathEffect = null
            y += PERF_HEIGHT

            val footerRect = RectF(ticketLeft, y, ticketRight, y + footerHeight)
            drawFooter(context, canvas, footerRect, qr, wordmarkBitmap, fillPaint, strokePaint)

            canvas.restore()

            fillPaint.color = COLOR_CANVAS
            canvas.drawCircle(ticketLeft, perfMid, NOTCH_RADIUS, fillPaint)
            canvas.drawCircle(ticketRight, perfMid, NOTCH_RADIUS, fillPaint)
        } finally {
            wordmarkBitmap?.recycle()
        }
        return bitmap
    }

    private fun drawSequenceHero(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        seq: CurveSequenceDocument,
        titleLayout: StaticLayout,
        metaLine: String,
        modeLabel: String,
        modePaint: Paint,
        pillWidth: Float,
        pillHeight: Float,
        wordmark: Bitmap?,
        fill: Paint,
        stroke: Paint,
    ) {
        canvas.save()
        canvas.clipRect(rect)

        fill.color = Color.WHITE
        fill.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            COLOR_HERO_TOP, COLOR_HERO_BOTTOM, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(rect, fill)

        fill.color = Color.WHITE
        fill.shader = RadialGradient(
            rect.right - rect.width() * 0.12f,
            rect.top + rect.height() * 0.12f,
            rect.width() * 0.56f,
            0x18FFFFFF,
            0x00FFFFFF,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(rect, fill)
        fill.shader = null

        if (wordmark != null) {
            val src = wordmarkSrcRect(wordmark)
            val ghostWidth = rect.width() * 0.62f
            val ghostHeight = ghostWidth / LOGO_ASPECT
            val ghostRight = rect.right + 44f
            val ghostTop = rect.top + (rect.height() - ghostHeight) * 0.50f
            val dst = RectF(ghostRight - ghostWidth, ghostTop, ghostRight, ghostTop + ghostHeight)
            val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = 34
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(wordmark, src, dst, ghostPaint)

            fill.color = Color.WHITE
            fill.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.top,
                intArrayOf(0xD8090A0C.toInt(), 0x38090A0C, 0x00090A0C),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(rect, fill)
            fill.shader = null
        }

        val left = rect.left + INNER_PAD
        val right = rect.right - INNER_PAD
        var y = rect.top + 48f

        val eyebrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_LIGHT_MUTED
            textSize = 25f
            letterSpacing = 0.15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("OPENHOYI SEQUENCE", left, y + 34f, eyebrowPaint)

        val pillRect = RectF(right - pillWidth, y, right, y + pillHeight)
        fill.color = 0x22FFFFFF
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, fill)
        stroke.color = 0x3AFFFFFF
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, stroke)
        modePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(modeLabel, pillRect.centerX(), pillRect.centerY() + 10f, modePaint)
        y += 56f + 22f

        canvas.save()
        canvas.translate(left, y)
        titleLayout.draw(canvas)
        canvas.restore()
        y += titleLayout.height

        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_HERO_META
            textSize = 28f
        }
        canvas.drawText(metaLine, left, y + 36f, metaPaint)
        y += 42f + 36f

        stroke.color = 0x24FFFFFF
        stroke.strokeWidth = 2f
        canvas.drawLine(left, y, right, y, stroke)

        val tempVal = if (seq.initialTemperatureC == seq.finalTemperatureC) {
            seq.initialTemperatureC.toString()
        } else {
            "${seq.initialTemperatureC}→${seq.finalTemperatureC}"
        }
        val thirdKpi = if (seq.targetHundredthsGram > 0) {
            Triple(
                context.getString(R.string.curve_share_card_weight),
                CurveDraftNumber.format(seq.targetHundredthsGram, 2),
                "g",
            )
        } else {
            Triple(
                context.getString(R.string.curve_share_card_seq_duration),
                formatDurationCompact(seq.estimatedTotalSeconds),
                "",
            )
        }
        val kpis = listOf(
            Triple(context.getString(R.string.curve_share_card_temp), tempVal, "°C"),
            Triple(context.getString(R.string.curve_share_card_seq_total_water), seq.totalPlannedWaterMl.toString(), "ml"),
            thirdKpi,
        )
        val colWidth = (right - left) / 3f
        val kpiLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_LIGHT_MUTED; textSize = 24f }
        val kpiValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 44f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val kpiUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_HERO_UNIT; textSize = 26f }

        kpis.forEachIndexed { idx, (label, value, unit) ->
            val colLeft = left + idx * colWidth
            val textX = if (idx == 0) colLeft else colLeft + 24f
            if (idx > 0) {
                stroke.color = 0x24FFFFFF
                stroke.strokeWidth = 2f
                canvas.drawLine(colLeft, y + 28f, colLeft, y + 104f, stroke)
            }
            canvas.drawText(label, textX, y + 48f, kpiLabelPaint)
            val valY = y + 106f
            canvas.drawText(value, textX, valY, kpiValPaint)
            if (unit.isNotEmpty()) {
                val valW = kpiValPaint.measureText(value)
                canvas.drawText(unit, textX + valW + 8f, valY, kpiUnitPaint)
            }
        }

        canvas.restore()
    }

    private fun drawSequenceBody(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        segments: List<CurveSequenceDocument.TimelineSegment>,
        rows: List<SequenceRow>,
        chartHeight: Float,
        rowHeight: Float,
        fill: Paint,
        stroke: Paint,
    ) {
        val left = rect.left + INNER_PAD
        val right = rect.right - INNER_PAD
        var y = rect.top + 44f

        val secPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 26f
            letterSpacing = 0.05f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(context.getString(R.string.curve_share_card_seq_timeline_title), left, y + 28f, secPaint)

        val hasFlow = segments.any { !it.isRest && it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
        val hasPressure = segments.any { !it.isRest && it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
        val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MUTED; textSize = 24f }
        var rx = right
        if (hasFlow) {
            val flowText = context.getString(R.string.curve_share_card_legend_flow)
            val tw = legendPaint.measureText(flowText)
            canvas.drawText(flowText, rx - tw, y + 27f, legendPaint)
            rx -= tw + 12f
            fill.color = COLOR_FLOW
            canvas.drawRoundRect(RectF(rx - 26f, y + 15f, rx, y + 22f), 3.5f, 3.5f, fill)
            rx -= 48f
        }
        if (hasPressure) {
            val pText = context.getString(R.string.curve_share_card_legend_pressure)
            val tw = legendPaint.measureText(pText)
            canvas.drawText(pText, rx - tw, y + 27f, legendPaint)
            rx -= tw + 12f
            fill.color = COLOR_PRESSURE
            canvas.drawRoundRect(RectF(rx - 26f, y + 15f, rx, y + 22f), 3.5f, 3.5f, fill)
        }
        y += 42f

        if (chartHeight > 0f) {
            y += 14f
            drawSequenceChart(canvas, RectF(left, y, right, y + chartHeight), segments, fill, stroke)
            y += chartHeight + 18f
        } else {
            y += 18f
        }

        val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_SOFT
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val midValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 31f
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val midUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 25f
            textAlign = Paint.Align.RIGHT
        }
        val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_SUBTLE
            textSize = 28f
            textAlign = Paint.Align.RIGHT
        }
        val col2Right = left + (right - left) * 0.68f
        val maxLeftWidth = (right - left) * 0.44f

        rows.forEachIndexed { index, row ->
            val rowTop = y + index * rowHeight
            stroke.color = if (index == 0) COLOR_RULE_STRONG else COLOR_RULE
            stroke.strokeWidth = 2f
            canvas.drawLine(left, rowTop, right, rowTop, stroke)

            val cy = rowTop + rowHeight / 2f
            val baseline = cy + 10f

            fill.color = row.accentColor
            canvas.drawRoundRect(RectF(left, cy - 17f, left + 9f, cy + 17f), 4.5f, 4.5f, fill)
            val clippedLeft = ellipsizeText(row.leftLabel, leftPaint, maxLeftWidth)
            canvas.drawText(clippedLeft, left + 26f, baseline, leftPaint)

            val unitW = if (row.midUnit.isNotEmpty()) midUnitPaint.measureText(row.midUnit) else 0f
            canvas.drawText(row.midValue, col2Right - unitW, baseline, midValPaint)
            if (row.midUnit.isNotEmpty()) {
                canvas.drawText(row.midUnit, col2Right, baseline, midUnitPaint)
            }
            canvas.drawText(row.rightNote, right, baseline, rightPaint)
        }
    }

    private fun drawSequenceChart(
        canvas: Canvas,
        rect: RectF,
        segments: List<CurveSequenceDocument.TimelineSegment>,
        fill: Paint,
        stroke: Paint,
    ) {
        val left = rect.left + 8f
        val right = rect.right - 8f
        val top = rect.top + 38f
        val bottom = rect.bottom - 44f
        val totalSec = segments.maxOfOrNull { it.endSeconds }?.coerceAtLeast(1f) ?: 1f

        stroke.color = COLOR_RULE
        stroke.strokeWidth = 2f
        stroke.pathEffect = null
        canvas.drawLine(left, top + 8f, right, top + 8f, stroke)
        canvas.drawLine(left, (top + bottom) / 2f, right, (top + bottom) / 2f, stroke)
        stroke.color = COLOR_RULE_STRONG
        canvas.drawLine(left, bottom, right, bottom, stroke)

        val pressureMax = max(12f, segments.filter { !it.isRest && it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
            .maxOfOrNull { it.targetTenths / 10f } ?: 12f)
        val flowMax = max(6f, segments.filter { !it.isRest && it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
            .maxOfOrNull { it.targetTenths / 10f } ?: 6f)

        val tempTagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_SUBTLE
            textSize = 22f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        var lastTemp = segments.firstOrNull { !it.isRest }?.temperatureC

        segments.forEach { seg ->
            val x1 = left + (seg.startSeconds / totalSec) * (right - left)
            val x2 = left + (seg.endSeconds / totalSec) * (right - left)
            if (x2 <= x1) return@forEach
            if (seg.isRest) {
                stroke.color = COLOR_PERF_DASH
                stroke.strokeWidth = 3f
                stroke.pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
                canvas.drawLine(x1, bottom - 4f, x2, bottom - 4f, stroke)
                stroke.pathEffect = null
            } else {
                val color = if (seg.unit == CurveStageParameters.Unit.PRESSURE_BAR) COLOR_PRESSURE else COLOR_FLOW
                val limit = if (seg.unit == CurveStageParameters.Unit.PRESSURE_BAR) pressureMax else flowMax
                val ratio = (seg.targetTenths / 10f / limit).coerceIn(0f, 1f)
                val yVal = bottom - (bottom - top) * (0.14f + ratio * 0.80f)

                fill.color = Color.WHITE
                fill.shader = LinearGradient(
                    0f, yVal, 0f, bottom,
                    (color and 0x00FFFFFF) or 0x30000000,
                    (color and 0x00FFFFFF) or 0x05000000,
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(x1, yVal, x2, bottom, fill)
                fill.shader = null

                stroke.color = color
                stroke.strokeWidth = 6f
                stroke.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(x1, yVal, x2, yVal, stroke)
                stroke.strokeWidth = 3f
                canvas.drawLine(x1, yVal, x1, bottom, stroke)
                canvas.drawLine(x2, yVal, x2, bottom, stroke)

                if (lastTemp != null && seg.temperatureC != lastTemp) {
                    val tx = ((x1 + x2) / 2f).coerceIn(left + 36f, right - 36f)
                    canvas.drawText("${seg.temperatureC}°C", tx, (yVal - 14f).coerceAtLeast(rect.top + 24f), tempTagPaint)
                    lastTemp = seg.temperatureC
                }
            }
        }

        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_LIGHT_MUTED
            textSize = 22f
        }
        tickPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("0s", left, rect.bottom - 8f, tickPaint)
        tickPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(formatDurationCompact((totalSec / 2f).roundToInt()), (left + right) / 2f, rect.bottom - 8f, tickPaint)
        tickPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(formatDurationCompact(totalSec.roundToInt()), right, rect.bottom - 8f, tickPaint)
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

    private fun buildSequenceRows(context: Context, seq: CurveSequenceDocument): List<SequenceRow> = when (seq.mode) {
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
                    accentColor = FLOW_STAGE_SHADES[idx.coerceIn(0, FLOW_STAGE_SHADES.lastIndex)],
                    leftLabel = leftText,
                    midValue = key.waterMl.toString(),
                    midUnit = " ml",
                    rightNote = rightText,
                )
            }
        }
        CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
            val g = requireNotNull(seq.customGroup)
            var flowIdx = 0
            g.steps.map { step ->
                val preview = CurveStageParameters.preview(step.curve)
                val isPressure = preview.hasPressure && !preview.hasFlow
                val accent = if (isPressure) COLOR_PRESSURE
                else FLOW_STAGE_SHADES[(flowIdx++).coerceIn(0, FLOW_STAGE_SHADES.lastIndex)]
                val waterMl = step.curve.totalWaterLimitMl ?: max(1, step.curve.assignedWaterTenthsMl / 10)
                val left = if (step.repeatCount > 1) "${step.stepName} ×${step.repeatCount}" else step.stepName
                SequenceRow(
                    accentColor = accent,
                    leftLabel = left,
                    midValue = waterMl.toString(),
                    midUnit = " ml",
                    rightNote = "${step.curve.temperatureC}°C · ${context.getString(R.string.curve_share_card_seq_rest, step.restAfterSeconds)}",
                )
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

    private fun ellipsizeText(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    private fun loadWordmarkBitmap(context: Context): Bitmap? = runCatching {
        BitmapFactory.decodeResource(context.resources, R.mipmap.ic_mobile_foreground)
    }.getOrNull()

    private fun wordmarkSrcRect(bitmap: Bitmap): Rect = Rect(
        (bitmap.width * LOGO_CROP_LEFT).roundToInt(),
        (bitmap.height * LOGO_CROP_TOP).roundToInt(),
        (bitmap.width * LOGO_CROP_RIGHT).roundToInt(),
        (bitmap.height * LOGO_CROP_BOTTOM).roundToInt(),
    )

    private fun drawHero(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        doc: CustomCurveDocument,
        titleLayout: StaticLayout,
        metaLine: String,
        modeLabel: String,
        modePaint: Paint,
        pillWidth: Float,
        pillHeight: Float,
        wordmark: Bitmap?,
        fill: Paint,
        stroke: Paint,
    ) {
        canvas.save()
        canvas.clipRect(rect)

        // Base matte black gradient (reset alpha to 255 so prior translucent shadow fills don't attenuate shaders)
        fill.color = Color.WHITE
        fill.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            COLOR_HERO_TOP, COLOR_HERO_BOTTOM, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(rect, fill)

        // Soft top-right radial sheen
        fill.color = Color.WHITE
        fill.shader = RadialGradient(
            rect.right - rect.width() * 0.12f,
            rect.top + rect.height() * 0.12f,
            rect.width() * 0.56f,
            0x18FFFFFF,
            0x00FFFFFF,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(rect, fill)
        fill.shader = null

        // A1 Brand Ghost: official Open/HOYI geometric wordmark scaled & cropped on the right
        if (wordmark != null) {
            val src = wordmarkSrcRect(wordmark)
            val ghostWidth = rect.width() * 0.62f
            val ghostHeight = ghostWidth / LOGO_ASPECT
            val ghostRight = rect.right + 44f
            val ghostTop = rect.top + (rect.height() - ghostHeight) * 0.50f
            val dst = RectF(ghostRight - ghostWidth, ghostTop, ghostRight, ghostTop + ghostHeight)
            val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = 34
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(wordmark, src, dst, ghostPaint)

            // Smooth horizontal fade so left-hand title & KPIs keep maximum contrast
            fill.color = Color.WHITE
            fill.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.top,
                intArrayOf(0xD8090A0C.toInt(), 0x38090A0C, 0x00090A0C),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(rect, fill)
            fill.shader = null
        }

        val left = rect.left + INNER_PAD
        val right = rect.right - INNER_PAD
        var y = rect.top + 48f

        // Eyebrow + mode pill
        val eyebrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_LIGHT_MUTED
            textSize = 25f
            letterSpacing = 0.15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("OPENHOYI RECIPE", left, y + 34f, eyebrowPaint)

        val pillRect = RectF(right - pillWidth, y, right, y + pillHeight)
        fill.color = 0x22FFFFFF
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, fill)
        stroke.color = 0x3AFFFFFF
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(pillRect, pillHeight / 2f, pillHeight / 2f, stroke)
        modePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(modeLabel, pillRect.centerX(), pillRect.centerY() + 10f, modePaint)
        y += 56f + 22f

        // Title
        canvas.save()
        canvas.translate(left, y)
        titleLayout.draw(canvas)
        canvas.restore()
        y += titleLayout.height

        // Meta line
        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_HERO_META
            textSize = 28f
        }
        canvas.drawText(metaLine, left, y + 36f, metaPaint)
        y += 42f + 36f

        // Hairline divider above KPI bar
        stroke.color = 0x24FFFFFF
        stroke.strokeWidth = 2f
        canvas.drawLine(left, y, right, y, stroke)

        // 3-column inline KPI bar
        val colWidth = (right - left) / 3f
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
        val kpiLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_LIGHT_MUTED; textSize = 24f }
        val kpiValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 48f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val kpiUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_HERO_UNIT; textSize = 27f }

        kpis.forEachIndexed { idx, (label, value, unit) ->
            val colLeft = left + idx * colWidth
            val textX = if (idx == 0) colLeft else colLeft + 24f
            if (idx > 0) {
                stroke.color = 0x24FFFFFF
                stroke.strokeWidth = 2f
                canvas.drawLine(colLeft, y + 28f, colLeft, y + 104f, stroke)
            }
            canvas.drawText(label, textX, y + 48f, kpiLabelPaint)
            val valY = y + 106f
            canvas.drawText(value, textX, valY, kpiValPaint)
            if (unit.isNotEmpty()) {
                val valW = kpiValPaint.measureText(value)
                canvas.drawText(unit, textX + valW + 8f, valY, kpiUnitPaint)
            }
        }

        canvas.restore()
    }

    private fun drawBody(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        doc: CustomCurveDocument,
        preview: CurveStageParameters.Preview,
        chartHeight: Float,
        stageRowHeight: Float,
        fill: Paint,
        stroke: Paint,
    ) {
        val left = rect.left + INNER_PAD
        val right = rect.right - INNER_PAD
        var y = rect.top + 44f

        // Section header + compact legend
        val secPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 26f
            letterSpacing = 0.05f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(context.getString(R.string.curve_share_card_chart_title), left, y + 28f, secPaint)

        val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MUTED; textSize = 24f }
        var rx = right
        if (preview.hasFlow) {
            val flowText = context.getString(R.string.curve_share_card_legend_flow)
            val tw = legendPaint.measureText(flowText)
            canvas.drawText(flowText, rx - tw, y + 27f, legendPaint)
            rx -= tw + 12f
            fill.color = COLOR_FLOW
            canvas.drawRoundRect(RectF(rx - 26f, y + 15f, rx, y + 22f), 3.5f, 3.5f, fill)
            rx -= 48f
        }
        if (preview.hasPressure) {
            val pText = context.getString(R.string.curve_share_card_legend_pressure)
            val tw = legendPaint.measureText(pText)
            canvas.drawText(pText, rx - tw, y + 27f, legendPaint)
            rx -= tw + 12f
            fill.color = COLOR_PRESSURE
            canvas.drawRoundRect(RectF(rx - 26f, y + 15f, rx, y + 22f), 3.5f, 3.5f, fill)
        }
        y += 42f

        // Borderless step profile chart
        if (chartHeight > 0f) {
            y += 14f
            drawStageChart(canvas, RectF(left, y, right, y + chartHeight), preview, fill, stroke)
            y += chartHeight + 18f
        } else {
            y += 18f
        }

        // Clean thin-divider stage list
        val stageNamePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_SOFT
            textSize = 31f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val targetValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 33f
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val targetUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 26f
            textAlign = Paint.Align.RIGHT
        }
        val waterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_SUBTLE
            textSize = 29f
            textAlign = Paint.Align.RIGHT
        }
        val col2Right = left + (right - left) * 0.65f

        var flowOrdinal = 0
        doc.stages.forEachIndexed { index, stage ->
            val rowTop = y + index * stageRowHeight
            stroke.color = if (index == 0) COLOR_RULE_STRONG else COLOR_RULE
            stroke.strokeWidth = 2f
            canvas.drawLine(left, rowTop, right, rowTop, stroke)

            val stageUnit = preview.stages.getOrNull(index)?.unit ?: CurveStageParameters.Unit.RAW_UNKNOWN
            val accent = stageAccentColor(stageUnit, flowOrdinal)
            if (stageUnit != CurveStageParameters.Unit.PRESSURE_BAR) flowOrdinal++

            val cy = rowTop + stageRowHeight / 2f
            val baseline = cy + 11f

            // Vertical accent bar + stage name
            fill.color = accent
            canvas.drawRoundRect(RectF(left, cy - 17f, left + 9f, cy + 17f), 4.5f, 4.5f, fill)
            canvas.drawText(context.getString(R.string.curve_share_card_stage_label, index + 1), left + 26f, baseline, stageNamePaint)

            // Target value + unit
            val targetValue = if (stageUnit == CurveStageParameters.Unit.RAW_UNKNOWN) stage.target.toString()
            else CurveDraftNumber.format(stage.target, 1)
            val unitText = when (stageUnit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> " bar"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> " ml/s"
                CurveStageParameters.Unit.RAW_UNKNOWN -> ""
            }
            val unitW = targetUnitPaint.measureText(unitText)
            canvas.drawText(targetValue, col2Right - unitW, baseline, targetValPaint)
            if (unitText.isNotEmpty()) {
                canvas.drawText(unitText, col2Right, baseline, targetUnitPaint)
            }

            // Water (+ stage 1 duration if present)
            val waterText = buildString {
                append(CurveDraftNumber.format(stage.waterTenthsMl, 1)).append(" ml")
                val dur = doc.configuration?.firstDurationSeconds ?: 0
                if (index == 0 && dur > 0) append(" · ").append(dur).append("s")
            }
            canvas.drawText(waterText, right, baseline, waterPaint)
        }
    }

    private fun stageAccentColor(unit: CurveStageParameters.Unit, flowOrdinal: Int): Int = when (unit) {
        CurveStageParameters.Unit.PRESSURE_BAR -> COLOR_PRESSURE
        CurveStageParameters.Unit.FLOW_ML_PER_SECOND,
        CurveStageParameters.Unit.RAW_UNKNOWN,
        -> FLOW_STAGE_SHADES[flowOrdinal.coerceIn(0, FLOW_STAGE_SHADES.lastIndex)]
    }

    private fun drawStageChart(
        canvas: Canvas,
        rect: RectF,
        preview: CurveStageParameters.Preview,
        fill: Paint,
        stroke: Paint,
    ) {
        val left = rect.left + 8f
        val right = rect.right - 8f
        val top = rect.top + 48f
        val bottom = rect.bottom - 48f
        val stages = preview.stages
        val step = (right - left) / stages.size

        // Clean horizontal guide lines
        stroke.color = COLOR_RULE
        stroke.strokeWidth = 2f
        stroke.pathEffect = null
        canvas.drawLine(left, top + 10f, right, top + 10f, stroke)
        canvas.drawLine(left, (top + bottom) / 2f, right, (top + bottom) / 2f, stroke)
        stroke.color = COLOR_RULE_STRONG
        canvas.drawLine(left, bottom, right, bottom, stroke)

        val pressureMax = max(12f, stages.filter { it.unit == CurveStageParameters.Unit.PRESSURE_BAR }
            .maxOfOrNull { it.target / 10f } ?: 12f)
        val flowMax = max(6f, stages.filter { it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
            .maxOfOrNull { it.target / 10f } ?: 6f)

        fun stageY(stage: CurveStageParameters.Stage): Float {
            val limit = if (stage.unit == CurveStageParameters.Unit.PRESSURE_BAR) pressureMax else flowMax
            val ratio = (stage.target / 10f / limit).coerceIn(0f, 1f)
            return bottom - (bottom - top) * (0.10f + ratio * 0.84f)
        }

        fun lineColor(unit: CurveStageParameters.Unit): Int = when (unit) {
            CurveStageParameters.Unit.PRESSURE_BAR -> COLOR_PRESSURE
            CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> COLOR_FLOW
            CurveStageParameters.Unit.RAW_UNKNOWN -> COLOR_MUTED
        }

        val gapAtUnitChange = 14f
        val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 26f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val xLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_LIGHT_MUTED
            textSize = 23f
            textAlign = Paint.Align.CENTER
        }

        var flowOrdinal = 0
        stages.forEachIndexed { index, stage ->
            val rawX1 = left + step * index
            val rawX2 = rawX1 + step
            val x1 = if (index > 0 && stages[index - 1].unit != stage.unit) rawX1 + gapAtUnitChange else rawX1
            val x2 = if (index < stages.lastIndex && stages[index + 1].unit != stage.unit) rawX2 - gapAtUnitChange else rawX2
            val yVal = stageY(stage)
            val color = lineColor(stage.unit)
            val dotColor = stageAccentColor(stage.unit, flowOrdinal)
            if (stage.unit != CurveStageParameters.Unit.PRESSURE_BAR) flowOrdinal++

            // Vertical soft gradient wash beneath the step
            fill.color = Color.WHITE
            fill.shader = LinearGradient(
                0f, yVal, 0f, bottom,
                (color and 0x00FFFFFF) or 0x2C000000,
                (color and 0x00FFFFFF) or 0x03000000,
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(x1, yVal, x2, bottom, fill)
            fill.shader = null

            // Step line + connector
            stroke.color = color
            stroke.strokeWidth = 7.5f
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(x1, yVal, x2, yVal, stroke)
            if (index > 0 && stages[index - 1].unit == stage.unit) {
                canvas.drawLine(rawX1, stageY(stages[index - 1]), rawX1, yVal, stroke)
            }

            val cx = (x1 + x2) / 2f
            fill.color = COLOR_SURFACE
            canvas.drawCircle(cx, yVal, 11.5f, fill)
            fill.color = dotColor
            canvas.drawCircle(cx, yVal, 7.5f, fill)

            val unitSuffix = when (stage.unit) {
                CurveStageParameters.Unit.PRESSURE_BAR -> " bar"
                CurveStageParameters.Unit.FLOW_ML_PER_SECOND -> " ml/s"
                CurveStageParameters.Unit.RAW_UNKNOWN -> ""
            }
            valuePaint.color = color
            canvas.drawText(
                CurveDraftNumber.format(stage.target, 1) + unitSuffix,
                cx,
                (yVal - 20f).coerceAtLeast(rect.top + 28f),
                valuePaint,
            )
            canvas.drawText(String.format(java.util.Locale.US, "%02d", index + 1), cx, rect.bottom - 10f, xLabelPaint)
        }
    }

    private fun drawFooter(
        context: Context,
        canvas: Canvas,
        rect: RectF,
        qr: CurveQrMatrix,
        wordmark: Bitmap?,
        fill: Paint,
        stroke: Paint,
    ) {
        canvas.save()
        canvas.clipRect(rect)

        fill.color = COLOR_FOOTER
        canvas.drawRect(rect, fill)

        // Ultra-subtle cropped Open/HOYI brand mark hugging bottom-left of ticket stub
        if (wordmark != null) {
            val src = wordmarkSrcRect(wordmark)
            val ghostW = rect.width() * 0.56f
            val ghostH = ghostW / LOGO_ASPECT
            val dst = RectF(rect.left - 12f, rect.bottom - ghostH * 0.72f, rect.left - 12f + ghostW, rect.bottom + ghostH * 0.28f)
            val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = 8
                colorFilter = PorterDuffColorFilter(COLOR_INK, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(wordmark, src, dst, ghostPaint)
        }

        // Solid-white QR code box on right (100% isolated quiet zone)
        val qrBoxSize = 208f
        val qrLeft = rect.right - INNER_PAD - qrBoxSize
        val qrTop = rect.top + (rect.height() - qrBoxSize) / 2f
        val qrBoxRect = RectF(qrLeft, qrTop, qrLeft + qrBoxSize, qrTop + qrBoxSize)
        fill.color = Color.WHITE
        canvas.drawRoundRect(qrBoxRect, 24f, 24f, fill)
        stroke.color = COLOR_RULE_STRONG
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(qrBoxRect, 24f, 24f, stroke)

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

        // Real OpenHOYI app icon on left
        val iconSize = 112f
        val iconLeft = rect.left + INNER_PAD
        val iconTop = rect.top + (rect.height() - iconSize) / 2f
        val iconRect = RectF(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
        fill.color = 0x1E000000
        canvas.drawRoundRect(
            RectF(iconRect.left, iconRect.top + 5f, iconRect.right, iconRect.bottom + 7f),
            28f,
            28f,
            fill,
        )
        fill.color = COLOR_INK
        canvas.drawRoundRect(iconRect, 28f, 28f, fill)

        if (wordmark != null) {
            val src = wordmarkSrcRect(wordmark)
            val logoW = iconSize * 0.78f
            val logoH = logoW / LOGO_ASPECT
            val dst = RectF(
                iconRect.centerX() - logoW / 2f,
                iconRect.centerY() - logoH / 2f,
                iconRect.centerX() + logoW / 2f,
                iconRect.centerY() + logoH / 2f,
            )
            val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(wordmark, src, dst, logoPaint)
        } else {
            val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 26f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText("HOYI", iconRect.centerX(), iconRect.centerY() + 10f, fallbackPaint)
        }

        // Brand title & scan prompt
        val textLeft = iconRect.right + 28f
        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK
            textSize = 38f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_MUTED
            textSize = 26f
        }
        val centerY = rect.centerY()
        canvas.drawText("OpenHOYI", textLeft, centerY - 22f, brandPaint)
        canvas.drawText(context.getString(R.string.curve_share_card_footer_line1), textLeft, centerY + 18f, hintPaint)
        canvas.drawText(context.getString(R.string.curve_share_card_footer_line2), textLeft, centerY + 54f, hintPaint)

        canvas.restore()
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
