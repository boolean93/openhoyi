package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Compact landscape viewport rule for Studio mode: applies ONLY to short landscape windows
 * such as phones (e.g. 800x360dp, 844x390dp). Tablets (screenHeightDp > 520), portrait phones,
 * and Classic mode are never affected.
 */
internal object StudioViewportPolicy {
    const val COMPACT_LANDSCAPE_MAX_HEIGHT_DP = 520

    fun isCompactLandscape(portrait: Boolean, screenHeightDp: Int): Boolean =
        !portrait && screenHeightDp in 1..COMPACT_LANDSCAPE_MAX_HEIGHT_DP
}

internal fun Context.isStudioCompactLandscape(): Boolean {
    val cfg = resources.configuration
    return isStudioStyle() && StudioViewportPolicy.isCompactLandscape(
        portrait = cfg.orientation == Configuration.ORIENTATION_PORTRAIT,
        screenHeightDp = cfg.screenHeightDp,
    )
}

/**
 * Apple-grade capsule geometry rules for Studio full-pill controls:
 * 1. Icon center coincides with the semicircular cap center (r = height / 2):
 *    start/end padding = r - iconSize / 2.
 * 2. Text edges receive geometric margin compensation for arc curvature:
 *    delta = r * (1 - PI / 4) ~= 0.2146 * r.
 */
internal object StudioCapsuleGeometry {
    private const val DELTA_FACTOR = 1.0 - Math.PI / 4.0

    fun deltaDp(radiusDp: Float): Float = (radiusDp * DELTA_FACTOR).toFloat()

    fun textPaddingDp(heightDp: Float, baseMarginDp: Float = 16f): Int {
        val radius = heightDp / 2f
        return (baseMarginDp + deltaDp(radius)).roundToInt()
    }

    fun iconPaddingDp(heightDp: Float, iconDp: Float): Int {
        val radius = heightDp / 2f
        return (radius - iconDp / 2f).coerceAtLeast(6f).roundToInt()
    }

    fun applyTo(
        view: View,
        heightDp: Float,
        verticalPaddingDp: Int = 8,
        baseTextMarginDp: Float = 16f,
        leadingIconDp: Float? = null,
        trailingIconDp: Float? = null,
    ) {
        val d = view.resources.displayMetrics.density
        val startDp = leadingIconDp?.let { iconPaddingDp(heightDp, it) }
            ?: textPaddingDp(heightDp, baseTextMarginDp)
        val endDp = trailingIconDp?.let { iconPaddingDp(heightDp, it) }
            ?: textPaddingDp(heightDp, baseTextMarginDp)
        val vPx = (verticalPaddingDp * d).roundToInt()
        view.setPaddingRelative((startDp * d).roundToInt(), vPx, (endDp * d).roundToInt(), vPx)
    }
}

/** Minimalist SF-Symbol / Lucide-inspired action glyphs rendered in 24x24 space for Studio mode. */
internal object StudioActionIcons {
    fun supports(kind: String): Boolean =
        kind == "spark" || kind == "compare" || kind == "edit" || kind == "share" || kind == "todayMenu"

    fun draw(canvas: Canvas, kind: String, tint: Int): Boolean {
        if (!supports(kind)) return false
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeWidth = 1.85f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.FILL
        }
        when (kind) {
            "spark" -> {
                fun star(cx: Float, cy: Float, r: Float): android.graphics.Path {
                    val k = r * 0.22f
                    return android.graphics.Path().apply {
                        moveTo(cx, cy - r)
                        cubicTo(cx + k, cy - k, cx + k, cy - k, cx + r, cy)
                        cubicTo(cx + k, cy + k, cx + k, cy + k, cx, cy + r)
                        cubicTo(cx - k, cy + k, cx - k, cy + k, cx - r, cy)
                        cubicTo(cx - k, cy - k, cx - k, cy - k, cx, cy - r)
                        close()
                    }
                }
                canvas.drawPath(star(10.2f, 13.4f, 7.8f), fillPaint)
                canvas.drawPath(star(18.6f, 6.0f, 3.8f), fillPaint)
            }
            "compare" -> {
                val baseAlpha = Color.alpha(tint)
                val secondary = Paint(strokePaint).apply {
                    strokeWidth = 1.75f
                    alpha = (baseAlpha * 0.45f).roundToInt()
                }
                val refCurve = android.graphics.Path().apply {
                    moveTo(3.5f, 18.0f)
                    cubicTo(7.5f, 18.0f, 9.0f, 12.2f, 13.0f, 12.2f)
                    cubicTo(16.2f, 12.2f, 17.8f, 14.4f, 20.5f, 14.4f)
                }
                canvas.drawPath(refCurve, secondary)
                strokePaint.strokeWidth = 1.95f
                val mainCurve = android.graphics.Path().apply {
                    moveTo(3.5f, 18.0f)
                    cubicTo(6.2f, 18.0f, 7.6f, 6.2f, 11.4f, 6.2f)
                    cubicTo(14.8f, 6.2f, 16.5f, 9.4f, 20.5f, 9.4f)
                }
                canvas.drawPath(mainCurve, strokePaint)
            }
            "edit" -> {
                val box = android.graphics.Path().apply {
                    moveTo(12.0f, 4.5f)
                    lineTo(6.5f, 4.5f)
                    quadTo(4.5f, 4.5f, 4.5f, 6.5f)
                    lineTo(4.5f, 17.5f)
                    quadTo(4.5f, 19.5f, 6.5f, 19.5f)
                    lineTo(17.5f, 19.5f)
                    quadTo(19.5f, 19.5f, 19.5f, 17.5f)
                    lineTo(19.5f, 12.0f)
                }
                canvas.drawPath(box, strokePaint)
                val pen = android.graphics.Path().apply {
                    moveTo(17.6f, 3.9f)
                    cubicTo(18.4f, 3.1f, 19.7f, 3.1f, 20.4f, 3.8f)
                    cubicTo(21.1f, 4.5f, 21.1f, 5.8f, 20.3f, 6.6f)
                    lineTo(12.2f, 14.7f)
                    lineTo(9.0f, 15.3f)
                    lineTo(9.6f, 12.1f)
                    close()
                }
                canvas.drawPath(pen, strokePaint)
            }
            "share" -> {
                val arrow = android.graphics.Path().apply {
                    moveTo(12.0f, 14.5f)
                    lineTo(12.0f, 4.2f)
                    moveTo(8.5f, 7.7f)
                    lineTo(12.0f, 4.2f)
                    lineTo(15.5f, 7.7f)
                }
                canvas.drawPath(arrow, strokePaint)
                val tray = android.graphics.Path().apply {
                    moveTo(5.5f, 11.5f)
                    lineTo(5.5f, 17.5f)
                    quadTo(5.5f, 19.5f, 7.5f, 19.5f)
                    lineTo(16.5f, 19.5f)
                    quadTo(18.5f, 19.5f, 18.5f, 17.5f)
                    lineTo(18.5f, 11.5f)
                }
                canvas.drawPath(tray, strokePaint)
            }
            "todayMenu" -> {
                // Minimalist coffee-bean tasting display card: single rounded card frame + centered bean with S-seam
                strokePaint.strokeWidth = 1.8f
                canvas.drawRoundRect(RectF(3.5f, 2.8f, 20.5f, 21.2f), 3.0f, 3.0f, strokePaint)
                canvas.save()
                canvas.rotate(24f, 12f, 12f)
                canvas.drawOval(RectF(8.3f, 6.7f, 15.7f, 17.3f), strokePaint)
                val seamPaint = Paint(strokePaint).apply {
                    strokeWidth = 1.55f
                }
                val seam = android.graphics.Path().apply {
                    moveTo(12.2f, 7.0f)
                    cubicTo(9.8f, 10.2f, 14.2f, 13.8f, 11.8f, 17.0f)
                }
                canvas.drawPath(seam, seamPaint)
                canvas.restore()
            }
        }
        return true
    }
}

/** Minimalist stroke navigation icons replicating the Studio HTML design prototype (24x24 viewBox). */
internal class StudioNavIconView(
    context: Context,
    private val destination: TaskDestination,
    color: Int,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.9f
    }
    private val path = android.graphics.Path()
    private val rect = RectF()
    internal var drawColorOverride: Int? = null

    internal fun setTintColor(color: Int) {
        if (paint.color == color) return
        paint.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val savedColor = paint.color
        drawColorOverride?.let { paint.color = it }
        val save = canvas.save()
        try {
            canvas.scale(w / 24f, h / 24f)
            path.reset()
            when (destination) {
                TaskDestination.BREW -> {
                    // M3 10.5L12 3l9 7.5V20a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z
                    path.moveTo(3f, 10.5f)
                    path.lineTo(12f, 3f)
                    path.lineTo(21f, 10.5f)
                    path.lineTo(21f, 20f)
                    path.quadTo(21f, 21f, 20f, 21f)
                    path.lineTo(15f, 21f)
                    path.lineTo(15f, 15f)
                    path.lineTo(9f, 15f)
                    path.lineTo(9f, 21f)
                    path.lineTo(4f, 21f)
                    path.quadTo(3f, 21f, 3f, 20f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
                TaskDestination.CURVES -> {
                    // M3 17l5-6 4 3 5-8 4 5
                    path.moveTo(3f, 17f)
                    path.lineTo(8f, 11f)
                    path.lineTo(12f, 14f)
                    path.lineTo(17f, 6f)
                    path.lineTo(21f, 11f)
                    canvas.drawPath(path, paint)
                }
                TaskDestination.HISTORY -> {
                    // circle(12,12,8) + M12 8v4l3 2
                    canvas.drawCircle(12f, 12f, 8f, paint)
                    path.moveTo(12f, 8f)
                    path.lineTo(12f, 12f)
                    path.lineTo(15f, 14f)
                    canvas.drawPath(path, paint)
                }
                TaskDestination.BEANS -> {
                    // Rotated coffee bean ellipse + S-seam
                    val rotSave = canvas.save()
                    canvas.rotate(-25f, 12f, 12f)
                    rect.set(6f, 3.2f, 18f, 20.8f)
                    canvas.drawOval(rect, paint)
                    path.moveTo(12f, 3.5f)
                    path.cubicTo(10f, 8.5f, 14f, 15.5f, 12f, 20.5f)
                    canvas.drawPath(path, paint)
                    canvas.restoreToCount(rotSave)
                }
                TaskDestination.SCALE -> {
                    // rect(4,6,20,20,rx=3) + M8 10h8
                    rect.set(4f, 6f, 20f, 20f)
                    canvas.drawRoundRect(rect, 3f, 3f, paint)
                    canvas.drawLine(8f, 10.5f, 16f, 10.5f, paint)
                }
                TaskDestination.SETTINGS -> {
                    // Clean minimalist gear matching the same 1.9 stroke language
                    canvas.drawCircle(12f, 12f, 3.2f, paint)
                    for (i in 0 until 6) {
                        val deg = i * 60f
                        val s = canvas.save()
                        canvas.rotate(deg, 12f, 12f)
                        canvas.drawLine(12f, 3.6f, 12f, 6.2f, paint)
                        canvas.restoreToCount(s)
                    }
                    canvas.drawCircle(12f, 12f, 6.8f, paint)
                }
            }
        } finally {
            canvas.restoreToCount(save)
            paint.color = savedColor
        }
    }
}

/**
 * Authentic 5x7 dot-matrix hardware display for Studio mode:
 * - Dark OLED theme: backlit white LED beads with subtle unlit sockets.
 * - Light porcelain theme: Nothing/Braun-inspired pure-black plump dots with zero muddy dim-dot noise
 *   so temperatures (93.0 / 120.0) stay unmistakable at a glance while keeping Studio's dot-matrix identity.
 */
internal class StudioDotMatrixView(
    context: Context,
    private var dotPitchSp: Float = 4.5f,
    private var dotColor: Int = Color.WHITE,
    private val alignStart: Boolean = false,
    private val dimAlpha: Int? = null,
) : View(context) {
    private val isLightInk: Boolean get() = Color.luminance(dotColor) < 0.5f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolvedLitColor(dotColor)
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(dimAlpha ?: if (isLightInk) 30 else 24,
            Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor))
    }

    var value: String = "—"
        set(next) {
            if (field == next) return
            field = next
            contentDescription = next
            requestLayout()
            invalidate()
        }

    fun setDotColor(color: Int) {
        if (dotColor == color) return
        dotColor = color
        paint.color = resolvedLitColor(color)
        dimPaint.color = Color.argb(dimAlpha ?: if (isLightInk) 30 else 24,
            Color.red(color), Color.green(color), Color.blue(color))
        invalidate()
    }

    fun currentDotPitchSp(): Float = dotPitchSp

    fun naturalWidthPx(pitchSp: Float = dotPitchSp): Float {
        val pitch = AppTextUnits.pixels(resources, pitchSp)
        return measureDotsWidth(value, pitch) + paddingLeft + paddingRight + pitch * 0.4f
    }

    fun setDotPitchSp(sp: Float) {
        if (dotPitchSp == sp) return
        dotPitchSp = sp
        requestLayout()
        invalidate()
    }

    private fun pitchPx(): Float = AppTextUnits.pixels(resources, dotPitchSp)

    private fun measureDotsWidth(text: String, pitch: Float): Float {
        if (text.isEmpty()) return pitch * 5f
        val gap = pitch * 1.0f
        var x = 0f
        text.forEachIndexed { idx, ch ->
            val g = glyph(ch)
            x += g[0].length * pitch
            if (idx < text.lastIndex) x += gap
        }
        return x
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val pitch = pitchPx()
        val desiredW = (measureDotsWidth(value, pitch) + paddingLeft + paddingRight + pitch * 0.4f).roundToInt()
        val desiredH = (7f * pitch + paddingTop + paddingBottom + pitch * 0.35f).roundToInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val text = value
        if (text.isEmpty()) return
        val availW = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        val basePitch = pitchPx()
        val naturalW = measureDotsWidth(text, basePitch).coerceAtLeast(1f)
        val scale = minOf(1f, availW / naturalW, availH / (7f * basePitch))
        val pitch = basePitch * scale
        val lightMode = isLightInk
        val rLit = pitch * if (lightMode) 0.43f else 0.405f
        val rDim = pitch * if (lightMode) 0.31f else 0.33f
        val gap = pitch * 1.0f
        val totalW = measureDotsWidth(text, pitch)
        val totalH = 7f * pitch
        var x = if (alignStart) paddingLeft.toFloat() else paddingLeft + ((availW - totalW) / 2f).coerceAtLeast(0f)
        val y0 = paddingTop + ((availH - totalH) / 2f).coerceAtLeast(0f)
        for (ch in text) {
            val g = glyph(ch)
            val cols = g[0].length
            for (row in 0 until 7) {
                val bits = g[row]
                for (col in 0 until cols) {
                    val lit = bits[col] == '1'
                    val cx = x + col * pitch + pitch * 0.5f
                    val cy = y0 + row * pitch + pitch * 0.5f
                    canvas.drawCircle(cx, cy, if (lit) rLit else rDim, if (lit) paint else dimPaint)
                }
            }
            x += cols * pitch + gap
        }
    }

    companion object {
        private val GLYPHS: Map<Char, Array<String>> = mapOf(
            '0' to arrayOf("01110", "10001", "10001", "10001", "10001", "10001", "01110"),
            '1' to arrayOf("00100", "01100", "00100", "00100", "00100", "00100", "01110"),
            '2' to arrayOf("01110", "10001", "00001", "00110", "01000", "10000", "11111"),
            '3' to arrayOf("01110", "10001", "00001", "00110", "00001", "10001", "01110"),
            '4' to arrayOf("00010", "00110", "01010", "10010", "11111", "00010", "00010"),
            '5' to arrayOf("11111", "10000", "11110", "00001", "00001", "10001", "01110"),
            '6' to arrayOf("00110", "01000", "10000", "11110", "10001", "10001", "01110"),
            '7' to arrayOf("11111", "00001", "00010", "00100", "01000", "01000", "01000"),
            '8' to arrayOf("01110", "10001", "10001", "01110", "10001", "10001", "01110"),
            '9' to arrayOf("01110", "10001", "10001", "01111", "00001", "10001", "01110"),
            'D' to arrayOf("11110", "10001", "10001", "10001", "10001", "10001", "11110"),
            '+' to arrayOf("00000", "00100", "00100", "11111", "00100", "00100", "00000"),
            '<' to arrayOf("0001", "0010", "0100", "1000", "0100", "0010", "0001"),
            '.' to arrayOf("00", "00", "00", "00", "00", "11", "11"),
            ':' to arrayOf("00", "11", "11", "00", "11", "11", "00"),
            '-' to arrayOf("0000", "0000", "0000", "1111", "0000", "0000", "0000"),
            '—' to arrayOf("00000", "00000", "00000", "11111", "00000", "00000", "00000"),
            ' ' to arrayOf("00", "00", "00", "00", "00", "00", "00"),
        )
        internal fun glyphOrNull(ch: Char): Array<String>? = GLYPHS[ch]
        /**
         * Neutral dark porcelain inks (e.g. #0D0D0F) render as pure black for maximum dot crispness,
         * while chromatic accent inks (e.g. warm gold #C97A10) and bright OLED inks render verbatim.
         */
        internal fun resolvedLitColor(color: Int): Int {
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            val chroma = maxOf(r, g, b) - minOf(r, g, b)
            val isNeutralDark = chroma <= 12 && ((r * 299 + g * 587 + b * 114) / 1000) < 128
            return if (isNeutralDark) Color.BLACK else color
        }
        private fun glyph(ch: Char): Array<String> = GLYPHS[ch] ?: GLYPHS['—']!!
    }
}

/** Signature Morandi vinyl-sleeve palette for recipes, history accents, and beans in Studio mode. */
internal object StudioMorandiPalette {
    val dustyBlue = 0xFFA8BED9.toInt()
    val sageGreen = 0xFFB8C8A6.toInt()
    val warmOat = 0xFFDBC6AB.toInt()
    val softBlush = 0xFFDFB4B8.toInt()
    val mistLavender = 0xFFBEB7D8.toInt()
    val swatches = intArrayOf(dustyBlue, sageGreen, warmOat, softBlush, mistLavender)

    // Nocturnal OLED low-glare matte Morandi glazes paired 1:1 with [swatches].
    val nocturnalDustyBlue = 0xFF2F3D4D.toInt()
    val nocturnalSageGreen = 0xFF323F2E.toInt()
    val nocturnalWarmOat = 0xFF473D30.toInt()
    val nocturnalSoftBlush = 0xFF4A3337.toInt()
    val nocturnalMistLavender = 0xFF3A354B.toInt()
    val nocturnalSwatches = intArrayOf(
        nocturnalDustyBlue,
        nocturnalSageGreen,
        nocturnalWarmOat,
        nocturnalSoftBlush,
        nocturnalMistLavender,
    )

    private fun seedIndex(seed: String, size: Int): Int {
        val h = seed.hashCode()
        val positive = if (h == Int.MIN_VALUE) 0 else abs(h)
        return positive % size
    }

    fun forCurve(item: CurveLibraryItem): Int {
        if (item.sequenceDocument != null) return sageGreen
        val preview = CurveStageParameters.preview(item)
        val hasFlow = preview.stages.any { it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
        if (hasFlow) return sageGreen
        return when (item.category) {
            CurveCategoryFilter.LIGHT.legacyKey -> softBlush
            CurveCategoryFilter.DARK.legacyKey -> warmOat
            CurveCategoryFilter.MEDIUM.legacyKey -> dustyBlue
            CurveCategoryFilter.SUPER.legacyKey -> mistLavender
            else -> forSeed(item.id)
        }
    }

    fun tagForCurve(item: CurveLibraryItem): String {
        if (item.sequenceDocument != null) return "SEQ"
        if (item.customDocument?.isAdvancedMode == true) return "ADV"
        val preview = CurveStageParameters.preview(item)
        val hasFlow = preview.stages.any { it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
        if (hasFlow) return "FLOW"
        return if (item.customDocument != null) "CUSTOM" else "PRESS"
    }

    fun stagesForCurve(item: CurveLibraryItem): Int {
        item.sequenceDocument?.let { return it.buildRuns().size.coerceAtLeast(1) }
        item.customDocument?.advancedProfile?.let { return it.stages.size.coerceAtLeast(1) }
        val draft = item.customDocument
        val factory = item.factoryCurve
        val captured = item.controlProfile
        return (draft?.stages?.size ?: factory?.segmentCount ?: captured?.parameters?.segmentCount ?: 1).coerceAtLeast(1)
    }

    fun forCurveNocturnal(item: CurveLibraryItem): Int {
        if (item.sequenceDocument != null) return nocturnalSageGreen
        val preview = CurveStageParameters.preview(item)
        val hasFlow = preview.stages.any { it.unit == CurveStageParameters.Unit.FLOW_ML_PER_SECOND }
        if (hasFlow) return nocturnalSageGreen
        return when (item.category) {
            CurveCategoryFilter.LIGHT.legacyKey -> nocturnalSoftBlush
            CurveCategoryFilter.DARK.legacyKey -> nocturnalWarmOat
            CurveCategoryFilter.MEDIUM.legacyKey -> nocturnalDustyBlue
            CurveCategoryFilter.SUPER.legacyKey -> nocturnalMistLavender
            else -> forSeedNocturnal(item.id)
        }
    }

    fun forSeed(seed: String): Int = swatches[seedIndex(seed, swatches.size)]

    fun forSeedNocturnal(seed: String): Int = nocturnalSwatches[seedIndex(seed, nocturnalSwatches.size)]
}

/** Square Morandi recipe/bean cover card with top-left mode label and giant translucent stage watermark. */
internal class MorandiCoverBadgeView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB8101214.toInt()
        typeface = TaskTypography.face(context, 700)
        textSize = AppTextUnits.pixels(resources, 9.5f)
    }
    private val watermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x38101214
        typeface = TaskTypography.face(context, 700)
        textAlign = Paint.Align.RIGHT
    }
    private val rect = RectF()
    private var badgeTag = "PRESS"
    private var badgeCount = "3"
    private var cornerDp = 12f

    fun bind(
        color: Int,
        tag: String,
        count: String,
        cornerRadiusDp: Float = 12f,
        nocturnalInk: Boolean = false,
    ) {
        bgPaint.color = color
        tagPaint.color = if (nocturnalInk) 0xE6F2F2F5.toInt() else 0xB8101214.toInt()
        watermarkPaint.color = if (nocturnalInk) 0x38FFFFFF else 0x38101214
        badgeTag = tag
        badgeCount = count
        cornerDp = cornerRadiusDp
        invalidate()
    }

    fun bindCurve(item: CurveLibraryItem) {
        bind(
            StudioMorandiPalette.forCurve(item),
            StudioMorandiPalette.tagForCurve(item),
            StudioMorandiPalette.stagesForCurve(item).toString(),
        )
    }

    fun bindCurveAdaptive(item: CurveLibraryItem, dark: Boolean, cornerRadiusDp: Float = 12f) {
        bind(
            color = if (dark) StudioMorandiPalette.forCurveNocturnal(item) else StudioMorandiPalette.forCurve(item),
            tag = StudioMorandiPalette.tagForCurve(item),
            count = StudioMorandiPalette.stagesForCurve(item).toString(),
            cornerRadiusDp = cornerRadiusDp,
            nocturnalInk = dark,
        )
    }

    fun bindText(tag: String, count: String, seed: String) {
        bind(StudioMorandiPalette.forSeed(seed), tag, count)
    }

    fun bindTextAdaptive(tag: String, count: String, seed: String, dark: Boolean, cornerRadiusDp: Float = 12f) {
        bind(
            color = if (dark) StudioMorandiPalette.forSeedNocturnal(seed) else StudioMorandiPalette.forSeed(seed),
            tag = tag,
            count = count,
            cornerRadiusDp = cornerRadiusDp,
            nocturnalInk = dark,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = cornerDp * density
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, bgPaint)
        val pad = 6f * density
        val minTagPx = AppTextUnits.pixels(resources, 8.5f)
        val maxTagPx = AppTextUnits.pixels(resources, 12f)
        tagPaint.textSize = (w * 0.165f).coerceIn(minTagPx, maxTagPx)
        canvas.drawText(badgeTag, pad, pad - tagPaint.fontMetrics.ascent, tagPaint)
        val minWatermarkPx = AppTextUnits.pixels(resources, 14f)
        val baseWatermarkPx = (h * 0.66f).coerceAtLeast(minWatermarkPx)
        watermarkPaint.textSize = baseWatermarkPx
        val maxWatermarkW = (w - 10f * density).coerceAtLeast(1f)
        val measuredW = watermarkPaint.measureText(badgeCount)
        if (measuredW > maxWatermarkW) {
            watermarkPaint.textSize = (baseWatermarkPx * (maxWatermarkW / measuredW)).coerceAtLeast(minWatermarkPx)
        }
        canvas.drawText(badgeCount, w - 4f * density, h - 3f * density, watermarkPaint)
    }
}

/** Oversized Morandi recipe hero card for Curve Library detail view in Studio mode. */
internal class MorandiRecipeHeroView(context: Context, private val style: TaskProductVisualStyle) : FrameLayout(context) {
    private val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val density = resources.displayMetrics.density
    private val wmLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (dark) 0x42FFFFFF else 0x3A101214
        typeface = TaskTypography.face(context, 700)
        textAlign = Paint.Align.RIGHT
        textSize = AppTextUnits.pixels(resources, 11f)
    }
    private val wmNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (dark) 0x26FFFFFF else 0x26101214
        typeface = TaskTypography.face(context, 700)
        textAlign = Paint.Align.RIGHT
        textSize = AppTextUnits.pixels(resources, 72f)
    }
    private val bg = GradientDrawable().apply { cornerRadius = style.dp(18).toFloat() }
    private val eyebrow = style.text("", TaskProductVisualStyle.Type(12, 700, 18)).apply {
        setTextColor(if (dark) 0xCCF2F2F5.toInt() else 0xB8101214.toInt())
    }
    private val title = style.text("", TaskProductVisualStyle.title).apply {
        setTextColor(if (dark) 0xF2F6F6FA.toInt() else 0xE8101214.toInt())
        typeface = TaskTypography.face(context, 700)
    }
    private val summary = style.text("", TaskProductVisualStyle.auxiliary).apply {
        setTextColor(if (dark) 0xCCE0E0E6.toInt() else 0xC8101214.toInt())
    }
    private val groupChipsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    private var stageCountText = "3"

    init {
        setWillNotDraw(false)
        background = bg
        val col = style.column().apply {
            setPadding(style.dp(18), style.dp(14), style.dp(92), style.dp(14))
        }
        col.addView(eyebrow, LinearLayout.LayoutParams(-1, -2))
        col.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        col.addView(summary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })
        col.addView(groupChipsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) })
        addView(col, LayoutParams(-1, -2))
        keepOwnBackdropTreatment()
    }

    fun present(item: CurveLibraryItem, subtitleText: String, groupNames: List<String> = emptyList()) {
        bg.setColor(if (dark) StudioMorandiPalette.forCurveNocturnal(item) else StudioMorandiPalette.forCurve(item))
        eyebrow.text = StudioMorandiPalette.tagForCurve(item)
        title.text = item.name
        summary.text = subtitleText
        stageCountText = StudioMorandiPalette.stagesForCurve(item).toString()
        groupChipsRow.removeAllViews()
        if (groupNames.isEmpty()) {
            groupChipsRow.visibility = View.GONE
        } else {
            groupChipsRow.visibility = View.VISIBLE
            groupNames.take(4).forEachIndexed { idx, gName ->
                val chip = style.text(gName, TaskProductVisualStyle.Type(11, 500, 16)).apply {
                    setTextColor(if (dark) 0xF0F4F4F8.toInt() else 0xDE101214.toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = style.dp(999).toFloat()
                        setColor(if (dark) 0x33FFFFFF else 0x26101214)
                    }
                    setSingleLine(true)
                    setPadding(style.dp(9), style.dp(3), style.dp(9), style.dp(3))
                    OpticalTextCentering.refineExistingPillPadding(this)
                }
                groupChipsRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                    if (idx > 0) marginStart = style.dp(6)
                })
            }
            if (groupNames.size > 4) {
                val more = style.text("+${groupNames.size - 4}", TaskProductVisualStyle.Type(11, 500, 16)).apply {
                    setTextColor(if (dark) 0xCCF2F2F5.toInt() else 0xB8101214.toInt())
                    setPadding(style.dp(4), style.dp(3), style.dp(4), style.dp(3))
                }
                groupChipsRow.addView(more, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) })
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val right = width - 16f * density
        canvas.drawText("STAGES", right, 22f * density, wmLabelPaint)
        canvas.drawText(stageCountText, right, height - 6f * density, wmNumPaint)
    }
}

/** xBloom-style 4-cell (or N-cell) centered matte hardware spec strip. */
internal class StudioSpecStripView(context: Context, private val style: TaskProductVisualStyle) : LinearLayout(context) {
    private val compact = (resources.configuration.smallestScreenWidthDp < 600 &&
        resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) ||
        context.isStudioCompactLandscape()
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        val hPad = style.dp(if (compact) 8 else 12)
        val vPad = style.dp(if (context.isStudioCompactLandscape()) 8 else 12)
        setPadding(hPad, vPad, hPad, vPad)
        background = style.shape(style.surface, outline = true, radius = 14)
        keepOwnBackdropTreatment()
    }

    fun present(items: List<Pair<String, String>>) {
        removeAllViews()
        items.forEachIndexed { idx, (caption, value) ->
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            cell.addView(style.text(caption, TaskProductVisualStyle.Type(if (compact) 10 else 11, 400, 15), secondary = true).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LayoutParams(-1, -2))
            cell.addView(style.text(value, TaskProductVisualStyle.Type(if (compact) 14 else 16, 700, 20)).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                fontFeatureSettings = "tnum"
            }, LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
            addView(cell, LayoutParams(0, -2, 1f).apply {
                if (idx > 0) marginStart = style.dp(if (compact) 4 else 6)
            })
        }
    }
}

/** xBloom-style side-by-side vertical rounded bar visualizer for recipe stages and multi-stage sequences. */
internal class StudioStageBarGraphView(context: Context, private val style: TaskProductVisualStyle) : LinearLayout(context) {
    data class BarStage(
        val topLabel: String,
        val fraction: Float,
        val waterLabel: String,
        val footLabel: String,
        val isBloom: Boolean = false,
    )

    private val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val barIdle = if (dark) 0xFF35373E.toInt() else 0xFFC9C9C4.toInt()
    private val barActive = if (dark) Color.WHITE else 0xFF111113.toInt()
    private val bloomAccent = if (dark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
    private val railColor = if (dark) 0x16FFFFFF else 0x16000000
    private var highlighted = -1
    private val fills = mutableListOf<Pair<View, Boolean>>()

    private fun bloomBarDrawable(): android.graphics.drawable.Drawable = object : android.graphics.drawable.Drawable() {
        private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (dark) 0x26F59E0B else 0x1AD97706
        }
        private val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.2f
            color = bloomAccent
            alpha = if (dark) 170 else 150
        }
        private val hatchP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density
            color = bloomAccent
            alpha = if (dark) 75 else 60
        }
        private val rect = RectF()
        private val path = android.graphics.Path()
        override fun draw(canvas: Canvas) {
            val r = style.dp(9).toFloat()
            rect.set(bounds)
            canvas.drawRoundRect(rect, r, r, fillP)
            canvas.save()
            path.reset()
            path.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW)
            canvas.clipPath(path)
            val step = style.dp(8).toFloat()
            var x = rect.left - rect.height()
            while (x < rect.right + rect.height()) {
                canvas.drawLine(x, rect.bottom, x + rect.height(), rect.top, hatchP)
                x += step
            }
            canvas.restore()
            canvas.drawRoundRect(rect, r, r, strokeP)
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(cf: android.graphics.ColorFilter?) = Unit
        @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    init {
        orientation = HORIZONTAL
        isBaselineAligned = false
        keepOwnBackdropTreatment()
    }

    fun present(stages: List<BarStage>) {
        removeAllViews()
        fills.clear()
        if (stages.isEmpty()) return
        highlighted = stages.withIndex()
            .firstOrNull { (i, st) -> !st.isBloom && i > 0 }?.index
            ?: stages.indexOfFirst { !it.isBloom }.takeIf { it >= 0 }
            ?: 0
        val compact = resources.configuration.smallestScreenWidthDp < 600 ||
            resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val scrollable = stages.size > 4 && (compact || stages.size > 6)
        val barAreaHeight = style.dp(if (compact) 128 else 156)
        val container = if (scrollable) {
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                isBaselineAligned = false
            }.also { row ->
                val hsv = android.widget.HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = OVER_SCROLL_NEVER
                    addView(row, LayoutParams(-2, -2))
                }
                addView(hsv, LayoutParams(-1, -2))
            }
        } else {
            this
        }
        stages.forEachIndexed { idx, st ->
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                isClickable = true
                isFocusable = true
                setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
            }
            val topText = style.text(st.topLabel, TaskProductVisualStyle.Type(if (compact) 12 else 13, 700, 18)).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
            }
            col.addView(topText, LayoutParams(-1, -2))

            val track = FrameLayout(context).apply {
                val sidePad = style.dp(when {
                    scrollable -> 14
                    compact && stages.size <= 2 -> 32
                    compact && stages.size == 3 -> 20
                    compact -> 12
                    stages.size <= 2 -> 56
                    stages.size == 3 -> 40
                    stages.size == 4 -> 24
                    else -> 14
                })
                setPadding(sidePad, style.dp(8), sidePad, 0)
                background = object : android.graphics.drawable.Drawable() {
                    private val p = Paint().apply { color = railColor; strokeWidth = resources.displayMetrics.density }
                    override fun draw(canvas: Canvas) {
                        canvas.drawLine(0f, 0f, 0f, bounds.bottom.toFloat(), p)
                        canvas.drawLine(bounds.right - p.strokeWidth, 0f, bounds.right - p.strokeWidth, bounds.bottom.toFloat(), p)
                    }
                    override fun setAlpha(alpha: Int) { p.alpha = alpha }
                    override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
                    @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
                }
            }
            val fillHeight = (barAreaHeight * st.fraction.coerceIn(0.24f, 0.94f)).roundToInt()
            val fill = View(context).apply {
                background = if (st.isBloom) {
                    bloomBarDrawable()
                } else {
                    GradientDrawable().apply {
                        setColor(if (idx == highlighted) barActive else barIdle)
                        cornerRadius = style.dp(9).toFloat()
                    }
                }
            }
            fills += fill to st.isBloom
            track.addView(fill, FrameLayout.LayoutParams(-1, fillHeight, Gravity.BOTTOM))
            col.addView(track, LayoutParams(-1, barAreaHeight + style.dp(8)).apply { topMargin = style.dp(4) })

            val water = style.text(st.waterLabel, TaskProductVisualStyle.Type(if (compact) 12 else 13, 500, 18)).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
            }
            col.addView(water, LayoutParams(-1, -2).apply { topMargin = style.dp(6) })
            val foot = style.text(st.footLabel, TaskProductVisualStyle.Type(12, 400, 18), secondary = true).apply {
                gravity = Gravity.CENTER
                setSingleLine(true)
            }
            col.addView(foot, LayoutParams(-1, -2))

            col.setOnClickListener {
                if (st.isBloom) return@setOnClickListener
                highlighted = idx
                fills.forEachIndexed { i, (v, bloom) ->
                    if (!bloom) {
                        (v.background as? GradientDrawable)?.setColor(if (i == highlighted) barActive else barIdle)
                    }
                }
            }
            val colLp = if (scrollable) {
                LayoutParams(style.dp(68), -2).apply { if (idx > 0) marginStart = style.dp(4) }
            } else {
                LayoutParams(0, -2, 1f).apply { if (idx > 0) marginStart = style.dp(4) }
            }
            container.addView(col, colLp)
        }
    }
}

/** Syncs a StudioDotMatrixView live whenever a backing TextView updates. */
internal fun StudioDotMatrixView.mirrorText(source: TextView, transform: (String) -> String = { it }) {
    fun sync(raw: CharSequence?) {
        value = transform(raw?.toString().orEmpty()).ifEmpty { "—" }
    }
    sync(source.text)
    source.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = sync(s)
        override fun afterTextChanged(s: Editable?) = Unit
    })
}

/** Four explicit lifecycle phases for the Studio live extraction stage stepper. */
internal enum class StudioStagePhase { IDLE, RUNNING, COMPLETED, ABORTED }

/**
 * Multi-stage 7-row vertical dot-matrix bar chart for Studio live extraction.
 * Shares the exact 3.6sp dot pitch and 7-row height of StudioDotMatrixView:
 * - Pending stage: empty dim gray dot-matrix pillar (0%).
 * - Active stage: grows smoothly from bottom row (row 6) to top row (row 0) as real stage progress
 *   advances 0% -> 100%, with a subtle living particle shimmer along the rising top meniscus.
 * - Completed stage: 100% solid illuminated dot-matrix pillar.
 */
internal class StudioStageStepperView(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val maxWidthFraction: Float = 0.34f,
) : View(context) {
    private val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var stageCount = 3
    private var activeIndex = -1
    private var phase = StudioStagePhase.IDLE
    private var targetFill = 0f
    private var displayedFill = 0f
    private var shimmerPhase = 0f
    private var animator: android.animation.ValueAnimator? = null

    private fun pitchPx(): Float = AppTextUnits.pixels(resources, 3.6f)

    private fun colsPerPillar(): Int = when {
        stageCount <= 1 -> 14
        stageCount == 2 -> 9
        stageCount == 3 -> 7
        stageCount == 4 -> 6
        stageCount == 5 -> 5
        stageCount <= 7 -> 4
        stageCount <= 10 -> 3
        else -> 2
    }

    private fun gapUnits(): Float = when {
        stageCount <= 2 -> 2.4f
        stageCount == 3 -> 2.0f
        stageCount <= 5 -> 1.6f
        stageCount <= 7 -> 1.4f
        stageCount <= 10 -> 1.2f
        stageCount <= 14 -> 1.1f
        else -> 0.9f
    }

    fun present(total: Int, active: Int, nextPhase: StudioStagePhase, stageProgress: Float = 0f) {
        val clamped = total.coerceIn(1, 20)
        val clampedProgress = stageProgress.coerceIn(0f, 1f)
        val stageSwitched = active != activeIndex || nextPhase != phase
        val sizeChanged = clamped != stageCount
        val changed = sizeChanged || stageSwitched || abs(clampedProgress - targetFill) > 0.005f
        if (!changed) return
        stageCount = clamped
        activeIndex = active
        phase = nextPhase
        targetFill = when (nextPhase) {
            StudioStagePhase.IDLE -> 0f
            StudioStagePhase.COMPLETED -> 1f
            StudioStagePhase.RUNNING, StudioStagePhase.ABORTED -> clampedProgress
        }
        if (stageSwitched) {
            displayedFill = when (nextPhase) {
                StudioStagePhase.IDLE -> 0f
                StudioStagePhase.COMPLETED -> 1f
                StudioStagePhase.ABORTED -> clampedProgress
                StudioStagePhase.RUNNING -> clampedProgress.coerceAtMost(0.18f)
            }
        }
        updateAnimation()
        if (sizeChanged) requestLayout()
        invalidate()
    }

    private fun updateAnimation() {
        val shouldRun = isAttachedToWindow && phase == StudioStagePhase.RUNNING && android.animation.ValueAnimator.areAnimatorsEnabled()
        if (shouldRun) {
            if (animator?.isRunning != true) {
                animator?.cancel()
                animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1400L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                    addUpdateListener {
                        shimmerPhase = it.animatedValue as Float
                        // Smooth liquid-like growth toward real targetFill
                        displayedFill += (targetFill - displayedFill) * 0.14f
                        if (abs(targetFill - displayedFill) < 0.002f) displayedFill = targetFill
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            animator?.cancel()
            animator = null
            shimmerPhase = 0f
            displayedFill = targetFill
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val pitch = pitchPx()
        val maxW = (resources.displayMetrics.widthPixels * maxWidthFraction).roundToInt().coerceAtLeast(1)
        val h = (7f * pitch + paddingTop + paddingBottom + pitch * 0.35f).roundToInt()
        if (stageCount > 6) {
            // Compact continuous segmented bar for 7..20 stages so the top telemetry bar never overflows
            val compactW = minOf(style.dp(156), maxW)
            setMeasuredDimension(resolveSize(compactW, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
            return
        }
        val cols = colsPerPillar()
        val totalCols = stageCount * cols + (stageCount - 1) * gapUnits()
        val naturalW = (totalCols * pitch + paddingLeft + paddingRight + pitch * 0.4f).roundToInt()
        val w = naturalW.coerceAtMost(maxW)
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        val dotColor = if (dark) Color.WHITE else Color.BLACK
        val dimAlpha = 36

        if (stageCount > 6) {
            val barH = style.dp(7).toFloat().coerceAtMost(availH * 0.55f)
            val top = paddingTop + (availH - barH) / 2f
            val bottom = top + barH
            val gap = style.dp(2).toFloat()
            val segW = ((availW - gap * (stageCount - 1)) / stageCount.toFloat()).coerceAtLeast(style.dp(3).toFloat())
            val radius = barH / 2f
            val completedBefore = when (phase) {
                StudioStagePhase.IDLE -> 0
                StudioStagePhase.RUNNING, StudioStagePhase.ABORTED -> activeIndex.coerceIn(0, stageCount)
                StudioStagePhase.COMPLETED -> stageCount
            }
            fillPaint.color = dotColor
            val rect = RectF()
            for (s in 0 until stageCount) {
                val x0 = paddingLeft + s * (segW + gap)
                val x1 = (x0 + segW).coerceAtMost(paddingLeft + availW)
                if (x1 <= x0) continue
                rect.set(x0, top, x1, bottom)
                val isCompleted = phase == StudioStagePhase.COMPLETED ||
                    ((phase == StudioStagePhase.RUNNING || phase == StudioStagePhase.ABORTED) && s < completedBefore)
                val isActive = (phase == StudioStagePhase.RUNNING || phase == StudioStagePhase.ABORTED) && s == activeIndex
                when {
                    isCompleted -> {
                        fillPaint.alpha = if (dark) 236 else 228
                        canvas.drawRoundRect(rect, radius, radius, fillPaint)
                    }
                    isActive -> {
                        fillPaint.alpha = dimAlpha
                        canvas.drawRoundRect(rect, radius, radius, fillPaint)
                        val fillW = (x1 - x0) * displayedFill.coerceIn(0.25f, 1f)
                        rect.set(x0, top, x0 + fillW, bottom)
                        fillPaint.alpha = if (phase == StudioStagePhase.ABORTED) 150 else 245
                        canvas.drawRoundRect(rect, radius, radius, fillPaint)
                    }
                    else -> {
                        fillPaint.alpha = dimAlpha
                        canvas.drawRoundRect(rect, radius, radius, fillPaint)
                    }
                }
            }
            return
        }

        val pitch = pitchPx()
        val cols = colsPerPillar()
        val segW = cols * pitch
        val segGap = gapUnits() * pitch
        val totalW = stageCount * segW + (stageCount - 1) * segGap
        val totalH = 7f * pitch
        val scale = minOf(1f, availW / totalW.coerceAtLeast(1f), availH / totalH.coerceAtLeast(1f))
        val p = pitch * scale
        val sw = cols * p
        val sg = gapUnits() * p
        val xStart = paddingLeft.toFloat()
        val y0 = paddingTop + ((availH - 7f * p) / 2f).coerceAtLeast(0f)

        val dimR = p * 0.31f
        val litR = p * if (dark) 0.415f else 0.435f
        val completedBefore = when (phase) {
            StudioStagePhase.IDLE -> 0
            StudioStagePhase.RUNNING, StudioStagePhase.ABORTED -> activeIndex.coerceIn(0, stageCount)
            StudioStagePhase.COMPLETED -> stageCount
        }
        val activeFillRows = (displayedFill.coerceIn(0f, 1f) * 7f).coerceAtLeast(0.65f)

        fillPaint.color = dotColor
        for (s in 0 until stageCount) {
            val sx = xStart + s * (sw + sg)
            val isCompleted = phase == StudioStagePhase.COMPLETED ||
                ((phase == StudioStagePhase.RUNNING || phase == StudioStagePhase.ABORTED) && s < completedBefore)
            val isActive = phase == StudioStagePhase.RUNNING && s == activeIndex
            val isAbortedStage = phase == StudioStagePhase.ABORTED && s == activeIndex

            for (row in 0 until 7) {
                val cy = y0 + row * p + p * 0.5f
                val fromBottom = 6 - row
                for (col in 0 until cols) {
                    val cx = sx + col * p + p * 0.5f
                    when {
                        isCompleted -> {
                            fillPaint.alpha = if (dark) 238 else 232
                            canvas.drawCircle(cx, cy, litR, fillPaint)
                        }
                        isAbortedStage -> {
                            val rowFill = (activeFillRows - fromBottom.toFloat()).coerceIn(0f, 1f)
                            fillPaint.alpha = if (rowFill > 0f) (if (dark) 160 else 155) else dimAlpha
                            canvas.drawCircle(cx, cy, if (rowFill > 0f) litR * 0.92f else dimR, fillPaint)
                        }
                        isActive -> {
                            val rowFill = (activeFillRows - fromBottom.toFloat()).coerceIn(0f, 1f)
                            val colWave = 0.5f + 0.5f * kotlin.math.sin(
                                (shimmerPhase * 2.0 * Math.PI) - col * 0.9 + fromBottom * 0.35,
                            ).toFloat()
                            val energy = when {
                                rowFill >= 1f -> 1f
                                rowFill > 0f -> {
                                    // Growing frontier row: smooth rising shimmer across the columns
                                    (rowFill * 0.72f + colWave * 0.35f).coerceIn(0.18f, 1f)
                                }
                                fromBottom.toFloat() < activeFillRows + 1.0f -> {
                                    // Soft leading sparkle one row ahead of the rising meniscus
                                    (0.16f + colWave * 0.22f)
                                }
                                else -> 0f
                            }
                            fillPaint.alpha = (dimAlpha + (255 - dimAlpha) * energy).roundToInt().coerceIn(dimAlpha, 255)
                            val radius = dimR + (litR - dimR) * energy
                            canvas.drawCircle(cx, cy, radius, fillPaint)
                        }
                        else -> {
                            // Pending: completely empty dim gray dot-matrix pillar (0%)
                            fillPaint.alpha = dimAlpha
                            canvas.drawCircle(cx, cy, dimR, fillPaint)
                        }
                    }
                }
            }
        }
    }
}

/** Monochrome top-bar header copy when pure left-lever manual extraction replaces the 1/1 stage stepper. */
internal object StudioManualHeaderPresentation {
    data class Spec(
        val showStepper: Boolean,
        val primaryTextRes: Int?,
        val secondaryTextRes: Int?,
    )

    fun resolve(compactPhonePortrait: Boolean, pureManualLeverActive: Boolean): Spec {
        if (!pureManualLeverActive) return Spec(showStepper = true, primaryTextRes = null, secondaryTextRes = null)
        return if (compactPhonePortrait) {
            Spec(
                showStepper = false,
                primaryTextRes = R.string.studio_manual_lever_phone_title,
                secondaryTextRes = R.string.studio_manual_lever_phone_hint,
            )
        } else {
            Spec(
                showStepper = false,
                primaryTextRes = R.string.studio_manual_lever_mode_value,
                secondaryTextRes = R.string.studio_manual_lever_mode_label,
            )
        }
    }
}

/** Studio live telemetry top bar: 4 LED dot-matrix metrics + monochrome animated 3-state stage stepper. */
internal class StudioLiveTelemetryPanel(
    context: Context,
    private val style: TaskProductVisualStyle,
) : LinearLayout(context) {
    private val compact = resources.configuration.smallestScreenWidthDp < 600 &&
        resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    private val timeDots: StudioDotMatrixView
    private val pressureDots: StudioDotMatrixView
    private val weightDots: StudioDotMatrixView
    private val tempDots: StudioDotMatrixView
    private val stageCaption: TextView
    private val stageStepper: StudioStageStepperView
    private val manualModeDetail: TextView
    private var renderedStages: Triple<Int, Int, StudioStagePhase>? = null
    private var renderedStageCaptionOverride: String? = null
    private var renderedManualLeverMode: Boolean? = null

    init {
        orientation = if (compact) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        setPadding(style.dp(if (compact) 12 else 16), style.dp(if (compact) 8 else 10),
            style.dp(if (compact) 12 else 16), style.dp(if (compact) 8 else 10))
        background = style.shape(style.surface, outline = true, radius = 16)
        keepOwnBackdropTreatment()

        val metricsRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        fun metricCell(label: String, initial: String): StudioDotMatrixView {
            val col = style.column()
            col.addView(style.text(label, TaskProductVisualStyle.Type(if (compact) 10 else 11, 400, 15), secondary = true).apply {
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LayoutParams(-1, -2))
            val dots = StudioDotMatrixView(context, dotPitchSp = if (compact) 2.7f else 3.6f, dotColor = style.ink, alignStart = true).apply {
                value = initial
            }
            col.addView(dots, LayoutParams(-2, -2).apply { topMargin = style.dp(if (compact) 3 else 4) })
            metricsRow.addView(col, LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(if (compact) 6 else 8) })
            return dots
        }
        timeDots = metricCell(context.getString(R.string.task_extraction_elapsed), "00:00")
        pressureDots = metricCell("${context.getString(R.string.task_chart_pressure)} bar", "0.0")
        weightDots = metricCell("${context.getString(R.string.task_extraction_scale)} g", "—")
        tempDots = metricCell("${context.getString(R.string.task_chart_temperature)} °C", "—")

        stageCaption = style.text("", TaskProductVisualStyle.Type(11, 500, 16), secondary = true).apply {
            tag = "product/extraction/studio-stage-caption"
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.START
        }
        stageStepper = StudioStageStepperView(context, style, maxWidthFraction = if (compact) 0.56f else 0.34f).apply {
            tag = "product/extraction/studio-stage-stepper"
        }
        manualModeDetail = style.text(
            "",
            if (compact) TaskProductVisualStyle.Type(11, 400, 16) else TaskProductVisualStyle.Type(15, 550, 20),
            "product/extraction/studio-manual-detail",
            secondary = compact,
        ).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = if (compact) Gravity.END else Gravity.START
            visibility = View.GONE
        }

        if (compact) {
            addView(metricsRow, LayoutParams(-1, -2))
            addView(View(context).apply { setBackgroundColor(style.border) },
                LayoutParams(-1, style.dp(1).coerceAtLeast(1)).apply {
                    topMargin = style.dp(7); bottomMargin = style.dp(7)
                })
            val stageRow = style.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
            }
            stageRow.addView(stageCaption, LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            stageRow.addView(stageStepper, LayoutParams(-2, -2))
            stageRow.addView(manualModeDetail, LayoutParams(-2, -2))
            addView(stageRow, LayoutParams(-1, -2))
        } else {
            addView(metricsRow, LayoutParams(0, -2, 1f))
            val stageCol = style.column().apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            stageCol.addView(stageCaption, LayoutParams(-2, -2))
            stageCol.addView(stageStepper, LayoutParams(-2, -2).apply { topMargin = style.dp(4) })
            stageCol.addView(manualModeDetail, LayoutParams(-2, -2).apply { topMargin = style.dp(3) })
            addView(stageCol, LayoutParams(-2, -2).apply { marginStart = style.dp(12) })
        }
        renderStages(3, -1, StudioStagePhase.IDLE, 0f, pureManualLeverActive = false)
    }

    private fun renderStages(
        total: Int,
        activeIndex: Int,
        phase: StudioStagePhase,
        stageProgress: Float,
        pureManualLeverActive: Boolean,
        stageCaptionOverride: String? = null,
    ) {
        val spec = StudioManualHeaderPresentation.resolve(compact, pureManualLeverActive)
        if (!spec.showStepper) {
            if (renderedManualLeverMode != true) {
                renderedManualLeverMode = true
                renderedStages = null
                stageStepper.visibility = View.GONE
                manualModeDetail.visibility = View.VISIBLE
                if (compact) {
                    style.apply(stageCaption, TaskProductVisualStyle.Type(12, 550, 16))
                    stageCaption.text = context.getString(requireNotNull(spec.primaryTextRes))
                    stageCaption.setTextColor(style.ink)
                    manualModeDetail.text = context.getString(requireNotNull(spec.secondaryTextRes))
                    manualModeDetail.setTextColor(style.muted)
                } else {
                    style.apply(stageCaption, TaskProductVisualStyle.Type(11, 400, 16), secondary = true)
                    stageCaption.text = context.getString(requireNotNull(spec.secondaryTextRes))
                    stageCaption.setTextColor(style.muted)
                    manualModeDetail.text = context.getString(requireNotNull(spec.primaryTextRes))
                    manualModeDetail.setTextColor(style.ink)
                }
            }
            return
        }
        if (renderedManualLeverMode != false) {
            renderedManualLeverMode = false
            renderedStages = null
            stageStepper.visibility = View.VISIBLE
            manualModeDetail.visibility = View.GONE
            style.apply(stageCaption, TaskProductVisualStyle.Type(11, 500, 16), secondary = true)
        }
        val clamped = total.coerceIn(1, 20)
        stageStepper.present(clamped, activeIndex, phase, stageProgress)
        val key = Triple(clamped, activeIndex, phase)
        if (renderedStages == key && renderedStageCaptionOverride == stageCaptionOverride) return
        renderedStages = key
        renderedStageCaptionOverride = stageCaptionOverride
        if (!stageCaptionOverride.isNullOrBlank()) {
            stageCaption.text = stageCaptionOverride
            stageCaption.setTextColor(if (phase == StudioStagePhase.RUNNING) style.ink else style.muted)
            return
        }
        when (phase) {
            StudioStagePhase.IDLE -> {
                stageCaption.text = context.getString(R.string.studio_stage_idle, clamped)
                stageCaption.setTextColor(style.muted)
            }
            StudioStagePhase.RUNNING -> {
                val current = (activeIndex + 1).coerceIn(1, clamped)
                stageCaption.text = context.getString(R.string.studio_stage_running, current, clamped)
                stageCaption.setTextColor(style.ink)
            }
            StudioStagePhase.COMPLETED -> {
                stageCaption.text = context.getString(R.string.studio_stage_completed, clamped)
                stageCaption.setTextColor(style.muted)
            }
            StudioStagePhase.ABORTED -> {
                val current = (activeIndex + 1).coerceIn(1, clamped)
                stageCaption.text = context.getString(R.string.studio_stage_aborted, current, clamped)
                stageCaption.setTextColor(style.muted)
            }
        }
    }

    fun present(
        elapsedSeconds: Int?,
        pressureTenthsBar: Int?,
        weightHundredthsGram: Int?,
        temperatureText: String,
        stageCount: Int,
        activeStageIndex: Int,
        weightTextOverride: String? = null,
        stagePhase: StudioStagePhase = StudioStagePhase.IDLE,
        stageProgress: Float = 0f,
        pureManualLeverActive: Boolean = false,
        stageCaptionOverride: String? = null,
    ) {
        val timeText = elapsedSeconds?.let { sec ->
            String.format(Locale.ROOT, "%02d:%02d", (sec / 60).coerceAtMost(99), sec % 60)
        } ?: "00:00"
        val pressureText = pressureTenthsBar?.let {
            String.format(Locale.ROOT, "%.1f", it / 10.0)
        } ?: "0.0"
        val weightText = weightTextOverride?.takeIf { it.isNotBlank() } ?: weightHundredthsGram?.let {
            String.format(Locale.ROOT, "%.1f", it / 100.0)
        } ?: "—"
        val cleanTemp = temperatureText.replace("°C", "").replace("℃", "").trim().ifEmpty { "—" }
        timeDots.value = timeText
        pressureDots.value = pressureText
        weightDots.value = weightText
        tempDots.value = cleanTemp
        renderStages(stageCount, activeStageIndex, stagePhase, stageProgress, pureManualLeverActive, stageCaptionOverride)
    }
}

/** Studio matte hardware boiler module: hosts the real boiler views & LED dot-matrix readout. */
internal class StudioBoilerPanel(
    context: Context,
    private val style: TaskProductVisualStyle,
    heading: TextView,
    value: TextView,
    target: TextView,
    pressure: TextView,
    power: HoyiSwitch,
    decrease: View?,
    increase: View?,
    private val compactLandscape: Boolean = false,
) : LinearLayout(context) {
    private val compactPhone = resources.configuration.smallestScreenWidthDp < 600 &&
        resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    private val dotDisplay = StudioDotMatrixView(
        context,
        dotPitchSp = if (compactLandscape) 3.9f else if (compactPhone) 5.0f else 5.6f,
        dotColor = style.ink,
        alignStart = true,
    )
    private val unitView = style.text(
        "°C",
        if (compactLandscape) TaskProductVisualStyle.Type(12, 400, 16) else TaskProductVisualStyle.auxiliary,
        secondary = true,
    )

    init {
        orientation = VERTICAL
        setPadding(
            style.dp(if (compactLandscape) 12 else if (compactPhone) 14 else 18),
            style.dp(if (compactLandscape) 8 else if (compactPhone) 12 else 16),
            style.dp(if (compactLandscape) 12 else if (compactPhone) 14 else 18),
            style.dp(if (compactLandscape) 8 else if (compactPhone) 12 else 14),
        )
        val panelBg = GradientDrawable().apply {
            setColor(style.surface)
            cornerRadius = style.dp(if (compactLandscape) 14 else 18).toFloat()
            setStroke(style.dp(1).coerceAtLeast(1), style.border)
        }
        background = panelBg
        keepOwnBackdropTreatment()
        (context.applicationContext as? MobileApplication)?.pageBackgrounds?.let { backgrounds ->
            observeActiveWallpaper(backgrounds) { photo ->
                panelBg.setColor(if (photo) wallpaperTint(style.surface, 224) else style.surface)
                invalidate()
            }
        }

        val headRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        heading.setTextColor(style.muted)
        headRow.addView(heading, LayoutParams(0, -2, 1f))
        headRow.addView(power, LayoutParams(-2, -2))
        addView(headRow, LayoutParams(-1, -2))

        // Host the original value TextView invisibly so HomeFragment's text updates drive the dot matrix!
        value.visibility = View.GONE
        addView(value, LayoutParams(0, 0))
        fun syncDots(raw: CharSequence?) {
            val cleaned = raw?.toString().orEmpty().replace("°C", "").replace("℃", "").trim()
            dotDisplay.value = cleaned.ifEmpty { "—" }
            unitView.visibility = if (cleaned.isEmpty() || cleaned == "—" || cleaned == "--") View.INVISIBLE else View.VISIBLE
        }
        syncDots(value.text)
        value.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = syncDots(s)
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val readoutGap = style.dp(6)
        val readoutRow = object : LinearLayout(context) {
            init {
                orientation = HORIZONTAL
                gravity = Gravity.BOTTOM or Gravity.START
                isBaselineAligned = false
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val avail = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && avail > 0 && childCount == 2) {
                    val unit = getChildAt(1)
                    val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    unit.measure(free, free)
                    val maxDotW = (avail - unit.measuredWidth - readoutGap).coerceAtLeast(0)
                    val dot = getChildAt(0)
                    dot.measure(MeasureSpec.makeMeasureSpec(maxDotW, MeasureSpec.AT_MOST), free)
                    val h = maxOf(dot.measuredHeight, unit.measuredHeight) + paddingTop + paddingBottom
                    setMeasuredDimension(resolveSize(avail + paddingLeft + paddingRight, widthMeasureSpec),
                        resolveSize(h, heightMeasureSpec))
                } else {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
        }
        readoutRow.addView(dotDisplay, LayoutParams(-2, -2))
        readoutRow.addView(unitView, LayoutParams(-2, -2).apply { marginStart = readoutGap })
        val readoutMargin = style.dp(if (compactLandscape) 4 else 12)
        addView(readoutRow, LayoutParams(-1, -2).apply { topMargin = readoutMargin; bottomMargin = readoutMargin })

        // Host the original pressure TextView invisibly so HomeFragment updates drive the split left/right bar!
        pressure.visibility = View.GONE
        addView(pressure, LayoutParams(0, 0))
        val pressLabel = style.text("", TaskProductVisualStyle.Type(if (compactLandscape) 12 else 13, 400, if (compactLandscape) 16 else 18), secondary = true)
        val pressVal = style.text("—", TaskProductVisualStyle.Type(if (compactLandscape) 13 else 14, 700, if (compactLandscape) 18 else 20)).apply {
            gravity = Gravity.END
            fontFeatureSettings = "tnum"
        }
        fun syncPressure(raw: CharSequence?) {
            val s = raw?.toString().orEmpty().trim()
            val idx = s.indexOfFirst { it.isDigit() || it == '—' || it == '-' }
            if (idx > 0) {
                pressLabel.text = s.substring(0, idx).trim()
                pressVal.text = s.substring(idx).trim()
            } else {
                pressLabel.text = ""
                pressVal.text = s.ifEmpty { "—" }
            }
        }
        syncPressure(pressure.text)
        pressure.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = syncPressure(s)
            override fun afterTextChanged(s: Editable?) = Unit
        })
        val pressRow = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
        pressRow.addView(pressLabel, LayoutParams(0, -2, 1f))
        pressRow.addView(pressVal, LayoutParams(-2, -2))
        addView(pressRow, LayoutParams(-1, -2).apply { bottomMargin = style.dp(if (compactLandscape) 6 else 12) })

        val stepper = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            val pad = style.dp(if (compactLandscape) 3 else 4)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(style.page)
                cornerRadius = style.dp(if (compactLandscape) 10 else 12).toFloat()
            }
        }
        val stepWidth = style.dp(if (compactLandscape) 38 else 48)
        val stepHeight = style.dp(if (compactLandscape) 40 else 48)
        val stepRipple = android.content.res.ColorStateList.valueOf(wallpaperTint(style.ink, 36))
        val stepInk = android.content.res.ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(style.onDisabled, style.ink),
        )
        val lightMode = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
        fun styleStep(btn: View) {
            btn.minimumWidth = stepWidth
            btn.minimumHeight = stepHeight
            val fill = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (compactLandscape) 8 else 9).toFloat()
                if (lightMode) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            btn.background = android.graphics.drawable.RippleDrawable(stepRipple, fill, fill)
            if (btn is TextView) {
                btn.minWidth = stepWidth
                btn.minHeight = stepHeight
                btn.gravity = Gravity.CENTER
                btn.setTextColor(stepInk)
                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compactLandscape) 18f else 20f)
            }
        }
        decrease?.let {
            styleStep(it)
            stepper.addView(it, LayoutParams(stepWidth, stepHeight))
        }
        target.gravity = Gravity.CENTER
        target.setTextColor(style.ink)
        if (compactLandscape) {
            style.apply(target, TaskProductVisualStyle.Type(12, 500, 16))
            target.setSingleLine(true)
            target.ellipsize = TextUtils.TruncateAt.END
            target.setPadding(style.dp(2), 0, style.dp(2), 0)
        }
        stepper.addView(target, LayoutParams(0, -2, 1f))
        increase?.let {
            styleStep(it)
            stepper.addView(it, LayoutParams(stepWidth, stepHeight))
        }
        addView(stepper, LayoutParams(-1, -2))
    }
}
