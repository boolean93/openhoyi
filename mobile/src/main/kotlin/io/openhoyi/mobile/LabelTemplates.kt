package io.openhoyi.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.MonoBitmap
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.min

/** Data model for Template A: Bean Jar Flavor & Resting Card. */
internal data class BeanJarLabelModel(
    val beanName: String,
    val roastedOn: LocalDate? = null,
    val openedOn: LocalDate? = null,
    val restingDays: Long? = null,
    val flavorNotes: String? = null,
    val balanceGrams: String? = null,
    val defaultDoseGrams: String? = null,
    val lastGrind: String? = null,
    val defaultCurveName: String? = null,
    val recipeShareUrl: String? = null,
) {
    companion object {
        fun computeRestingDays(roastedOn: LocalDate?, today: LocalDate = LocalDate.now()): Long? {
            if (roastedOn == null) return null
            val days = ChronoUnit.DAYS.between(roastedOn, today)
            return days.takeIf { it >= 0L }
        }
    }
}

/**
 * Template A: Bean Jar Flavor / Resting Card (optimized for 40×30mm, 50×30mm, 40×60mm, 50×80mm).
 */
internal object BeanJarLabelRenderer : LabelRenderer<BeanJarLabelModel> {
    override val templateId: LabelTemplateId = LabelTemplateId.BEAN_JAR

    override fun renderToMono(
        context: Context,
        model: BeanJarLabelModel,
        spec: LabelPaperSpec,
        options: LabelRenderOptions,
    ): MonoBitmap = LabelCanvasSupport.renderHybridCanvas(
        spec = spec,
        options = options,
        drawDitherLayer = { canvas, safe ->
            // Subtle light-gray header accent strip processed via serpentine Floyd-Steinberg
            val shadePaint = Paint().apply {
                color = Color.rgb(232, 232, 232)
                style = Paint.Style.FILL
            }
            val footerH = if (safe.height() >= 360f) 44f else 34f
            canvas.drawRect(safe.left, safe.bottom - footerH, safe.right, safe.bottom, shadePaint)
        },
        drawHardLayer = { canvas, safe, protectRect ->
            val regular = TaskTypography.face(context, 400)
            val medium = TaskTypography.face(context, 500)
            val bold = TaskTypography.face(context, 700)
            val tall = safe.height() >= 340f
            val wide = safe.width() >= 340f

            val borderPaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
            val rulePaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeWidth = 1.6f
            }
            val doubleRulePaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeWidth = 1.4f
            }

            // Outer frame
            canvas.drawRoundRect(safe, 8f, 8f, borderPaint)
            val inner = RectF(safe.left + 10f, safe.top + 8f, safe.right - 10f, safe.bottom - 8f)

            val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = bold
                textSize = when {
                    tall && wide -> 26f
                    wide -> 22f
                    else -> 19f
                }
            }
            val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = bold
                textSize = if (wide) 16f else 14f
            }
            val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = medium
                textSize = when {
                    tall -> 19f
                    wide -> 16.5f
                    else -> 15f
                }
            }
            val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = regular
                textSize = if (tall) 16f else 14f
            }
            val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = bold
                textSize = if (tall) 16f else 14f
            }

            // Top row: bean display name + inverted resting-day badge (D+N)
            val badgeText = model.restingDays?.let { "D+$it" }
                ?: model.roastedOn?.let { "%02d/%02d".format(it.monthValue, it.dayOfMonth) }
            val titleRightLimit = if (badgeText != null) {
                val pill = LabelCanvasSupport.drawInvertedPill(
                    canvas = canvas,
                    text = badgeText,
                    rightX = inner.right,
                    topY = inner.top,
                    textPaint = badgePaint,
                    padH = 7f,
                    padV = 3f,
                )
                pill.left - 8f
            } else inner.right

            val titleEndY = LabelCanvasSupport.drawWrappedText(
                canvas = canvas,
                text = model.beanName,
                x = inner.left,
                topY = inner.top,
                maxWidth = (titleRightLimit - inner.left).coerceAtLeast(60f),
                paint = titlePaint,
                maxLines = if (tall) 2 else 1,
            )

            val headerDividerY = maxOf(titleEndY, inner.top + badgePaint.textSize + 8f) + 6f
            canvas.drawLine(inner.left, headerDividerY, inner.right, headerDividerY, rulePaint)

            // Reserve bottom dial-in strip
            val footerHeight = if (tall) 36f else 28f
            val footerTopY = inner.bottom - footerHeight
            canvas.drawLine(inner.left, footerTopY - 5f, inner.right, footerTopY - 5f, doubleRulePaint)
            canvas.drawLine(inner.left, footerTopY - 2f, inner.right, footerTopY - 2f, doubleRulePaint)

            val midTopY = headerDividerY + 8f
            val midBottomY = footerTopY - 10f
            val midHeight = (midBottomY - midTopY).coerceAtLeast(36f)

            // Optional crisp QR on right side when space permits (width >= 300 dots & height >= 200 dots)
            val showQr = options.includeQr && !model.recipeShareUrl.isNullOrBlank() &&
                spec.widthDots >= 300 && midHeight >= 76f
            var contentRight = inner.right
            if (showQr) {
                val qrSize = min(midHeight, if (tall) 128f else 94f)
                val qrBox = RectF(
                    inner.right - qrSize,
                    midTopY + (midHeight - qrSize) / 2f,
                    inner.right,
                    midTopY + (midHeight + qrSize) / 2f,
                )
                val drawn = LabelCanvasSupport.drawCrispQr(canvas, requireNotNull(model.recipeShareUrl), qrBox)
                if (drawn != null) {
                    protectRect(drawn)
                    contentRight = drawn.left - 8f
                }
            }

            // Middle content: flavor notes + roast/open dates + balance
            val textWidth = (contentRight - inner.left).coerceAtLeast(60f)
            var cursorY = midTopY
            if (options.includeFlavor && !model.flavorNotes.isNullOrBlank()) {
                cursorY = LabelCanvasSupport.drawWrappedText(
                    canvas = canvas,
                    text = model.flavorNotes,
                    x = inner.left,
                    topY = cursorY,
                    maxWidth = textWidth,
                    paint = bodyPaint,
                    maxLines = if (tall) 3 else 2,
                ) + 6f
            }

            val roastPrefix = context.getString(R.string.label_tpl_roast_prefix)
            val openPrefix = context.getString(R.string.label_tpl_open_prefix)
            val dateParts = buildList {
                model.roastedOn?.let { add("$roastPrefix ${formatShortDate(it)}") }
                model.openedOn?.let { add("$openPrefix ${formatShortDate(it)}") }
            }
            if (dateParts.isNotEmpty() && cursorY + metaPaint.textSize <= midBottomY) {
                cursorY = LabelCanvasSupport.drawWrappedText(
                    canvas = canvas,
                    text = dateParts.joinToString("  "),
                    x = inner.left,
                    topY = cursorY,
                    maxWidth = textWidth,
                    paint = metaPaint,
                    maxLines = 2,
                ) + 4f
            }

            if (tall && !model.balanceGrams.isNullOrBlank() && cursorY + metaPaint.textSize <= midBottomY) {
                val balLabel = "${context.getString(R.string.label_tpl_balance_prefix)} ${model.balanceGrams}"
                LabelCanvasSupport.drawWrappedText(
                    canvas = canvas,
                    text = balLabel,
                    x = inner.left,
                    topY = cursorY,
                    maxWidth = textWidth,
                    paint = metaPaint,
                    maxLines = 1,
                )
            }

            // Bottom dial-in parameter bar (dose · grind · curve or balance)
            val dosePrefix = context.getString(R.string.label_tpl_dose_prefix)
            val grindPrefix = context.getString(R.string.label_tpl_grind_prefix)
            val balPrefix = context.getString(R.string.label_tpl_balance_prefix)
            val dialParts = buildList {
                model.defaultDoseGrams?.let { add("$dosePrefix $it") }
                model.lastGrind?.takeIf(String::isNotBlank)?.let { add("$grindPrefix $it") }
                model.defaultCurveName?.takeIf(String::isNotBlank)?.let { add(it) }
                if (isEmpty() && !model.balanceGrams.isNullOrBlank()) {
                    add("$balPrefix ${model.balanceGrams}")
                }
            }
            val footerLine = dialParts.joinToString(" · ").ifBlank {
                options.shopSignature.ifBlank { "OpenHOYI" }
            }
            val clippedFooter = TextUtils.ellipsize(footerLine, footerPaint, inner.width(), TextUtils.TruncateAt.END).toString()
            val fm = footerPaint.fontMetrics
            val footerBaseline = footerTopY + (footerHeight - (fm.descent - fm.ascent)) / 2f - fm.ascent
            canvas.drawText(clippedFooter, inner.left, footerBaseline, footerPaint)
            // Keep footer text area free of dither noise
            protectRect(RectF(inner.left, footerTopY, inner.right, inner.bottom))
        },
    )

    private fun formatShortDate(date: LocalDate): String =
        "%02d/%02d".format(date.monthValue, date.dayOfMonth)
}

/** Data model for Template B: Extraction Curve Mini Receipt. */
internal data class ShotMiniReceiptModel(
    val shot: ShotPrintModel,
    val recipeShareUrl: String? = null,
)

/**
 * Template B: Extraction Curve Mini Receipt (optimized for 40×60mm & 50×80mm, adapts cleanly to 40×30 / 50×30).
 * Reuses OpenHOYI's 4-line-style monochrome curve encoding from `ShotReceiptRenderer`.
 */
internal object ShotMiniReceiptRenderer : LabelRenderer<ShotMiniReceiptModel> {
    override val templateId: LabelTemplateId = LabelTemplateId.SHOT_MINI_RECEIPT

    override fun renderToMono(
        context: Context,
        model: ShotMiniReceiptModel,
        spec: LabelPaperSpec,
        options: LabelRenderOptions,
    ): MonoBitmap = LabelCanvasSupport.renderHybridCanvas(
        spec = spec,
        options = options,
        drawDitherLayer = null,
        drawHardLayer = { canvas, safe, protectRect ->
            val shot = model.shot
            val regular = TaskTypography.face(context, 400)
            val medium = TaskTypography.face(context, 500)
            val bold = TaskTypography.face(context, 700)
            val tall = safe.height() >= 360f
            val compact = !tall

            val borderPaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.8f
            }
            val rulePaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.4f
            }
            val gridPaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1f
                pathEffect = DashPathEffect(floatArrayOf(2f, 5f), 0f)
            }

            canvas.drawRect(safe, borderPaint)
            val inner = RectF(safe.left + 8f, safe.top + 6f, safe.right - 8f, safe.bottom - 6f)

            val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = bold; textSize = if (tall) 20f else 16.5f
            }
            val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = regular; textSize = if (tall) 13.5f else 12f
            }
            val kpiLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = regular; textSize = if (tall) 12.5f else 11f
            }
            val kpiValPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = bold; textSize = if (tall) 16f else 13.5f
            }

            // Header: bean or curve title + timestamp + optional signature
            val heading = shot.beanName?.takeIf(String::isNotBlank) ?: shot.curveTitle
            var y = LabelCanvasSupport.drawWrappedText(
                canvas, heading, inner.left, inner.top, inner.width(), titlePaint, maxLines = 1,
            ) + 2f

            val subLine = listOfNotNull(
                if (shot.beanName != null) shot.curveTitle else null,
                "${shot.dateLine.takeLast(5)} ${shot.timeLine.take(5)}",
                options.shopSignature.takeIf(String::isNotBlank),
            ).joinToString(" · ")
            y = LabelCanvasSupport.drawWrappedText(
                canvas, subLine, inner.left, y, inner.width(), subPaint, maxLines = 1,
            ) + 5f
            canvas.drawLine(inner.left, y, inner.right, y, rulePaint)
            y += 5f

            // 4-cell KPI strip: Dose / Yield / Ratio / Duration
            val kpis = listOf(
                context.getString(R.string.shot_print_field_dose) to (shot.doseGrams ?: "—"),
                context.getString(R.string.shot_print_field_yield) to (shot.yieldGrams ?: "—"),
                context.getString(R.string.shot_share_kpi_ratio) to (shot.ratioText ?: "—"),
                context.getString(R.string.shot_print_field_duration) to (shot.durationSeconds ?: "—"),
            )
            val kpiH = if (tall) 38f else 30f
            val cellW = inner.width() / 4f
            for (i in kpis.indices) {
                val cx = inner.left + i * cellW
                if (i > 0) canvas.drawLine(cx, y, cx, y + kpiH, rulePaint)
                val (lbl, value) = kpis[i]
                canvas.drawText(
                    TextUtils.ellipsize(lbl, kpiLabelPaint, cellW - 6f, TextUtils.TruncateAt.END).toString(),
                    cx + 3f, y + kpiLabelPaint.textSize, kpiLabelPaint,
                )
                canvas.drawText(
                    TextUtils.ellipsize(value, kpiValPaint, cellW - 6f, TextUtils.TruncateAt.END).toString(),
                    cx + 3f, y + kpiH - 3f, kpiValPaint,
                )
            }
            y += kpiH + 4f
            canvas.drawLine(inner.left, y, inner.right, y, rulePaint)
            y += 6f

            // Bottom footer reservation (grind + recipe + optional QR on tall labels)
            val showQr = tall && options.includeQr && !model.recipeShareUrl.isNullOrBlank() && inner.width() >= 260f
            val footerH = when {
                showQr -> 86f
                tall -> 56f
                else -> 22f
            }
            val plotBottom = (inner.bottom - footerH - 8f).coerceAtLeast(y + 44f)
            val plotRect = RectF(inner.left + 22f, y + 2f, inner.right - 22f, plotBottom - 14f)

            // Plot axes & grid
            canvas.drawRect(plotRect, borderPaint)
            val midY = plotRect.centerY()
            canvas.drawLine(plotRect.left, midY, plotRect.right, midY, gridPaint)
            val midX = plotRect.centerX()
            canvas.drawLine(midX, plotRect.top, midX, plotRect.bottom, gridPaint)

            val tickPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = regular; textSize = 11f
            }
            canvas.drawText("${shot.leftAxisMax}", inner.left, plotRect.top + 10f, tickPaint)
            canvas.drawText("0", inner.left + 6f, plotRect.bottom, tickPaint)
            canvas.drawText("${shot.tempAxisHigh}°", plotRect.right + 2f, plotRect.top + 10f, tickPaint)
            canvas.drawText("${shot.tempAxisLow}°", plotRect.right + 2f, plotRect.bottom, tickPaint)
            canvas.drawText("${shot.timeAxisMaxSeconds}s", plotRect.right - 20f, plotRect.bottom + 12f, tickPaint)

            // 4 monochrome curve styles matching ShotReceiptRenderer
            val pressurePaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.5f
            }
            val waterFlowPaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.0f
                pathEffect = DashPathEffect(floatArrayOf(8f, 4f), 0f)
            }
            val scalePaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.0f
                pathEffect = DashPathEffect(floatArrayOf(2f, 4f), 0f)
            }
            val tempPaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.5f
                pathEffect = DashPathEffect(floatArrayOf(8f, 3f, 2f, 3f), 0f)
            }

            if (shot.hasChartSamples) {
                canvas.save()
                canvas.clipRect(plotRect)
                drawTrace(canvas, shot.pressureSegments, plotRect, shot.timeAxisMaxSeconds.toFloat(), 0f, shot.leftAxisMax.toFloat(), pressurePaint)
                drawTrace(canvas, shot.waterFlowSegments, plotRect, shot.timeAxisMaxSeconds.toFloat(), 0f, shot.leftAxisMax.toFloat(), waterFlowPaint)
                if (shot.scaleKind != SecondaryScaleKind.NONE) {
                    drawTrace(canvas, shot.scaleSegments, plotRect, shot.timeAxisMaxSeconds.toFloat(), 0f, shot.leftAxisMax.toFloat(), scalePaint)
                }
                drawTrace(canvas, shot.temperatureSegments, plotRect, shot.timeAxisMaxSeconds.toFloat(), shot.tempAxisLow.toFloat(), shot.tempAxisHigh.toFloat(), tempPaint)
                canvas.restore()
            } else {
                val empty = context.getString(R.string.history_no_samples)
                val tw = subPaint.measureText(empty)
                canvas.drawText(empty, plotRect.centerX() - tw / 2f, plotRect.centerY() + 4f, subPaint)
            }

            // Footer: legend/params + optional QR
            val footerTop = plotBottom + 4f
            canvas.drawLine(inner.left, footerTop - 3f, inner.right, footerTop - 3f, rulePaint)
            var textRight = inner.right
            if (showQr) {
                val qrSide = min(inner.bottom - footerTop, 80f)
                val qrBox = RectF(inner.right - qrSide, footerTop, inner.right, footerTop + qrSide)
                LabelCanvasSupport.drawCrispQr(canvas, requireNotNull(model.recipeShareUrl), qrBox)?.let {
                    protectRect(it)
                    textRight = it.left - 8f
                }
            }

            val footPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = medium; textSize = if (compact) 12f else 14f
            }
            val params = buildList {
                shot.grindSetting?.let { add("${context.getString(R.string.label_tpl_grind_prefix)} $it") }
                shot.temperatureSummary?.let { add(it) }
                if (options.includeFlavor && !shot.beanFlavor.isNullOrBlank()) add(shot.beanFlavor)
                shot.recipeHeadline?.let { add(it) }
            }.joinToString(" · ").ifBlank { "OPENHOYI · ${shot.curveTitle}" }

            LabelCanvasSupport.drawWrappedText(
                canvas = canvas,
                text = params,
                x = inner.left,
                topY = footerTop + 2f,
                maxWidth = (textRight - inner.left).coerceAtLeast(60f),
                paint = footPaint,
                maxLines = if (tall) 4 else 1,
            )
        },
    )

    private fun drawTrace(
        canvas: Canvas,
        segments: List<List<ReceiptTracePoint>>,
        plot: RectF,
        maxSec: Float,
        minVal: Float,
        maxVal: Float,
        paint: Paint,
    ) {
        val spanT = maxSec.coerceAtLeast(1f)
        val spanV = (maxVal - minVal).coerceAtLeast(0.01f)
        for (segment in segments) {
            if (segment.isEmpty()) continue
            val path = Path()
            segment.forEachIndexed { idx, pt ->
                val x = plot.left + (pt.seconds / spanT).coerceIn(0f, 1f) * plot.width()
                val y = plot.bottom - ((pt.value - minVal) / spanV).coerceIn(0f, 1f) * plot.height()
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            if (segment.size == 1) {
                val pt = segment[0]
                val x = plot.left + (pt.seconds / spanT).coerceIn(0f, 1f) * plot.width()
                val y = plot.bottom - ((pt.value - minVal) / spanV).coerceIn(0f, 1f) * plot.height()
                canvas.drawPoint(x, y, paint)
            } else {
                canvas.drawPath(path, paint)
            }
        }
    }
}

/** Data model for Template C: AI Cup Review / Friend Cup Sticker. */
internal data class AiCupStickerModel(
    val title: String,
    val brewSpecLine: String,
    val aiReviewText: String? = null,
    val tastingNoteFallback: String? = null,
    val flavorNotesFallback: String? = null,
    val dateLine: String,
    val recipeShareUrl: String? = null,
)

/**
 * Template C: AI Cup Review / Friend Cup Sticker (optimized for 50×30mm & 40×60mm).
 * Prioritizes `BoundedShotReviewLedger` (`AutomaticShotReview`) text; gracefully falls back to
 * `BrewJournal.Notes.taste` or `BeanMetadataStore` flavor notes when AI review is absent.
 */
internal object AiCupStickerRenderer : LabelRenderer<AiCupStickerModel> {
    override val templateId: LabelTemplateId = LabelTemplateId.AI_CUP_STICKER

    override fun renderToMono(
        context: Context,
        model: AiCupStickerModel,
        spec: LabelPaperSpec,
        options: LabelRenderOptions,
    ): MonoBitmap = LabelCanvasSupport.renderHybridCanvas(
        spec = spec,
        options = options,
        drawDitherLayer = { canvas, safe ->
            val shade = Paint().apply {
                color = Color.rgb(235, 235, 235)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(
                RectF(safe.left + 8f, safe.top + 8f, safe.right - 8f, safe.top + 48f),
                6f, 6f, shade,
            )
        },
        drawHardLayer = { canvas, safe, protectRect ->
            val regular = TaskTypography.face(context, 400)
            val medium = TaskTypography.face(context, 500)
            val bold = TaskTypography.face(context, 700)
            val tall = safe.height() >= 340f

            val framePaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.2f
            }
            val rulePaint = Paint().apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.4f
            }
            canvas.drawRoundRect(safe, 10f, 10f, framePaint)
            val inner = RectF(safe.left + 10f, safe.top + 8f, safe.right - 10f, safe.bottom - 8f)

            val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = bold; textSize = if (tall) 24f else 20f
            }
            val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = medium; textSize = if (tall) 15f else 13.5f
            }
            val quotePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = regular; textSize = if (tall) 17.5f else 14.5f
            }
            val tagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; typeface = bold; textSize = 13f
            }
            val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; typeface = medium; textSize = if (tall) 14f else 12.5f
            }

            // Header: title + brew spec line
            var y = LabelCanvasSupport.drawWrappedText(
                canvas, model.title, inner.left, inner.top, inner.width(), titlePaint, maxLines = if (tall) 2 else 1,
            ) + 3f
            y = LabelCanvasSupport.drawWrappedText(
                canvas, model.brewSpecLine, inner.left, y, inner.width(), subPaint, maxLines = 1,
            ) + 5f
            protectRect(RectF(inner.left, inner.top, inner.right, y))

            canvas.drawLine(inner.left, y, inner.right, y, rulePaint)
            y += 7f

            // Reserve footer
            val footerH = 22f
            val footerY = inner.bottom - footerH
            val midBottom = footerY - 6f
            val midH = (midBottom - y).coerceAtLeast(40f)

            val showQr = options.includeQr && !model.recipeShareUrl.isNullOrBlank() &&
                spec.widthDots >= 300 && midH >= 74f
            var contentRight = inner.right
            if (showQr) {
                val qrSide = min(midH, if (tall) 124f else 88f)
                val qrBox = RectF(
                    inner.right - qrSide,
                    y + (midH - qrSide) / 2f,
                    inner.right,
                    y + (midH + qrSide) / 2f,
                )
                LabelCanvasSupport.drawCrispQr(canvas, requireNotNull(model.recipeShareUrl), qrBox)?.let {
                    protectRect(it)
                    contentRight = it.left - 8f
                }
            }

            // Resolve quote text priority: AI review -> tasting notes -> bean flavor -> graceful fallback
            val hasAi = options.includeAiReview && !model.aiReviewText.isNullOrBlank()
            val quoteTag = if (hasAi) {
                context.getString(R.string.label_tpl_ai_review_tag)
            } else {
                context.getString(R.string.label_tpl_tasting_tag)
            }
            val quoteBody = when {
                hasAi -> model.aiReviewText!!.replace("\n", " · ").trim()
                !model.tastingNoteFallback.isNullOrBlank() -> model.tastingNoteFallback.trim()
                options.includeFlavor && !model.flavorNotesFallback.isNullOrBlank() -> model.flavorNotesFallback.trim()
                else -> context.getString(R.string.label_tpl_no_review_fallback)
            }

            // Tag pill left-aligned
            val tw = tagPaint.measureText(quoteTag) + 12f
            val pill = LabelCanvasSupport.drawInvertedPill(
                canvas, quoteTag, inner.left + tw, y, tagPaint, padH = 6f, padV = 2.5f,
            )
            val quoteTop = pill.bottom + 5f
            val maxQuoteLines = (((midBottom - quoteTop) / (quotePaint.textSize * 1.18f)).toInt()).coerceIn(2, if (tall) 8 else 3)
            LabelCanvasSupport.drawWrappedText(
                canvas = canvas,
                text = quoteBody,
                x = inner.left,
                topY = quoteTop,
                maxWidth = (contentRight - inner.left).coerceAtLeast(60f),
                paint = quotePaint,
                maxLines = maxQuoteLines,
            )

            // Footer
            canvas.drawLine(inner.left, footerY - 3f, inner.right, footerY - 3f, rulePaint)
            val sig = options.shopSignature.takeIf(String::isNotBlank)
                ?: context.getString(R.string.label_tpl_brewed_by)
            val footText = "$sig · ${model.dateLine}"
            canvas.drawText(
                TextUtils.ellipsize(footText, footerPaint, inner.width(), TextUtils.TruncateAt.END).toString(),
                inner.left,
                inner.bottom - 2f,
                footerPaint,
            )
        },
    )
}

/** 203 DPI alignment & orientation self-test label for first-run calibration on physical T50 Pro. */
internal object SelfTestLabelRenderer : LabelRenderer<Unit> {
    override val templateId: LabelTemplateId = LabelTemplateId.SELF_TEST

    override fun renderToMono(
        context: Context,
        model: Unit,
        spec: LabelPaperSpec,
        options: LabelRenderOptions,
    ): MonoBitmap {
        val base = MonoBitmap.createSelfTestPattern(spec)
        val textOverlay = LabelCanvasSupport.renderHybridCanvas(
            spec = spec,
            options = options.copy(ditherEnabled = false),
            drawDitherLayer = null,
            drawHardLayer = { canvas, safe, _ ->
                val bold = TaskTypography.face(context, 700)
                val regular = TaskTypography.face(context, 400)
                val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK; typeface = bold; textSize = 18f
                }
                val infoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK; typeface = regular; textSize = 14f
                }
                val textX = safe.left + 48f
                val maxW = (safe.right - textX - 8f).coerceAtLeast(80f)
                val y1 = LabelCanvasSupport.drawWrappedText(
                    canvas, "OpenHOYI · T50 Pro", textX, safe.top + 14f, maxW, titlePaint, maxLines = 1,
                )
                LabelCanvasSupport.drawWrappedText(
                    canvas,
                    "203 DPI · ${spec.displaySize} (${spec.widthDots}×${spec.heightDots})",
                    textX,
                    y1 + 4f,
                    maxW,
                    infoPaint,
                    maxLines = 2,
                )
            },
        )
        val merged = BooleanArray(base.pixels.size) { i -> base.pixels[i] || textOverlay.pixels[i] }
        return MonoBitmap(base.width, base.height, merged)
    }
}
