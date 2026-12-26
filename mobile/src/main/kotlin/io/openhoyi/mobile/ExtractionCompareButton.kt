package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Pure presentation rules for the promoted top-right Compare Curve capsule. */
internal object ExtractionComparePresentation {
    data class State(
        val enabled: Boolean,
        val active: Boolean,
        val compact: Boolean,
        val shortReferenceName: String? = null,
    )

    private val isoDateTimePattern = Regex("""\b\d{4}-(\d{2})-(\d{2})\s+(\d{2}:\d{2})\b""")

    /**
     * Format reference shot timestamp without year or ellipsis truncation:
     * - Same calendar day -> `HH:mm` (e.g. `19:03`)
     * - Different day -> `MM/dd HH:mm` (e.g. `12/26 19:03`)
     */
    fun formatShortReferenceTime(
        startedAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val shotCal = Calendar.getInstance(timeZone).apply { timeInMillis = startedAtMs }
        val nowCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val sameDay = shotCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
            shotCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        val pattern = if (sameDay) "HH:mm" else "MM/dd HH:mm"
        return SimpleDateFormat(pattern, Locale.ROOT).apply { this.timeZone = timeZone }.format(Date(startedAtMs))
    }

    fun extractShortLabel(sourceLabel: String?): String? {
        val raw = sourceLabel?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cleaned = raw
            .removePrefix("参考：").removePrefix("参考:")
            .removePrefix("Reference:").removePrefix("Ref:")
            .trim()
        isoDateTimePattern.find(cleaned)?.let { match ->
            return "${match.groupValues[1]}/${match.groupValues[2]} ${match.groupValues[3]}"
        }
        return cleaned.substringBefore(" · ").trim().takeIf { it.isNotBlank() } ?: cleaned
    }

    data class ActivePalette(
        val fill: Int,
        val border: Int,
        val ink: Int,
    )

    /** Restrained low-glare active styling aligned with instrument metric chips (no solid black/white slab). */
    fun activePalette(
        studio: Boolean,
        dark: Boolean,
        photoWallpaper: Boolean,
        classicAccent: Int,
        classicSurfaceFill: Int,
    ): ActivePalette {
        if (studio) {
            return if (dark) {
                ActivePalette(
                    fill = (if (photoWallpaper) 0xEB172536 else 0xFF172536).toInt(),
                    border = 0xFF3B6596.toInt(),
                    ink = 0xFF8DC3FF.toInt(),
                )
            } else {
                ActivePalette(
                    fill = (if (photoWallpaper) 0xF0EAF2FC else 0xFFEAF2FC).toInt(),
                    border = 0xFF8CB6E8.toInt(),
                    ink = 0xFF185296.toInt(),
                )
            }
        }
        val blendedFill = ColorUtils.compositeColors(
            ColorUtils.setAlphaComponent(classicAccent, if (dark) 44 else 24),
            classicSurfaceFill,
        )
        return ActivePalette(
            fill = blendedFill,
            border = ColorUtils.setAlphaComponent(classicAccent, if (dark) 140 else 115),
            ink = classicAccent,
        )
    }
}

/** Crisp 16dp dual-polyline compare icon with clean vertical separation and no dashed fuzz. */
internal class ExtractionCompareDrawable(
    private val density: Float,
    color: Int,
) : Drawable() {
    private val primaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.65f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val secondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        alpha = 148
        style = Paint.Style.STROKE
        strokeWidth = 1.45f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val primaryPath = Path()
    private val secondaryPath = Path()
    private val sizePx = (16f * density).toInt()

    fun setTintColor(color: Int) {
        primaryPaint.color = color
        secondaryPaint.color = color
        secondaryPaint.alpha = 148
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val sx = b.width() / 16f
        val sy = b.height() / 16f
        val ox = b.left.toFloat()
        val oy = b.top.toFloat()

        // Upper primary polyline
        primaryPath.reset()
        primaryPath.moveTo(ox + 1.8f * sx, oy + 9.2f * sy)
        primaryPath.lineTo(ox + 5.6f * sx, oy + 4.0f * sy)
        primaryPath.lineTo(ox + 9.8f * sx, oy + 6.4f * sy)
        primaryPath.lineTo(ox + 14.2f * sx, oy + 3.2f * sy)
        canvas.drawPath(primaryPath, primaryPaint)

        // Lower secondary reference polyline with clear vertical gap
        secondaryPath.reset()
        secondaryPath.moveTo(ox + 1.8f * sx, oy + 13.0f * sy)
        secondaryPath.lineTo(ox + 5.8f * sx, oy + 9.4f * sy)
        secondaryPath.lineTo(ox + 10.0f * sx, oy + 11.4f * sy)
        secondaryPath.lineTo(ox + 14.2f * sx, oy + 8.6f * sy)
        canvas.drawPath(secondaryPath, secondaryPaint)
    }

    override fun setAlpha(alpha: Int) {
        primaryPaint.alpha = alpha
        secondaryPaint.alpha = (alpha * 0.58f).toInt()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        primaryPaint.colorFilter = colorFilter
        secondaryPaint.colorFilter = colorFilter
    }

    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Geometrically centered crisp 12dp vector `×` with no outer disk background. */
internal class ExtractionCompareCloseDrawable(
    private val density: Float,
    color: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val sizePx = (12f * density).toInt()
    private val halfArmPx = 3.6f * density

    fun setTintColor(color: Int) {
        paint.color = color
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val arm = halfArmPx.coerceAtMost(minOf(bounds.width(), bounds.height()) * 0.34f)
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, paint)
        canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Drawable opacity")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Promoted top-right "对比" (Compare Curve) capsule placed alongside `seriesSelector` and `chartTools`.
 * Matches sibling capsules: 36dp visual height on tablet / 32dp on phone portrait & 720×360 compact
 * landscape (48dp outer touch target), consistent 1dp stroke, Studio pill / Classic 10dp radius.
 * Tap body -> choose/switch reference curve; tap divider + `×` -> clear reference in one tap.
 */
internal class ExtractionCompareButton(
    context: Context,
    private val style: TaskProductVisualStyle,
    private val visual: ExtractionHistoryVisualStyle,
    private val compactHeight: Boolean = false,
    private val onChooseReference: () -> Unit,
    private val onClearReference: () -> Unit,
) : LinearLayout(context) {

    private val iconDrawable = ExtractionCompareDrawable(resources.displayMetrics.density, style.ink)
    private val closeDrawable = ExtractionCompareCloseDrawable(resources.displayMetrics.density, style.ink)
    private var state = ExtractionComparePresentation.State(enabled = true, active = false, compact = false)
    private var wallpaperPhotoActive = false

    private val iconView = ImageView(context).apply {
        setImageDrawable(iconDrawable)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val labelView = TextView(context).apply {
        tag = "product/extraction/compare-label"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compactHeight) 12f else 12.5f)
        typeface = TaskTypography.face(context, 500)
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val clearDivider = View(context).apply {
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val clearView = ImageView(context).apply {
        tag = "product/extraction/compare-clear"
        setImageDrawable(closeDrawable)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(R.string.extraction_compare_clear_desc)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setPadding(dp(4), dp(4), dp(4), dp(4))
        setOnClickListener { onClearReference() }
    }

    init {
        tag = "product/extraction/compare-button"
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        minimumWidth = dp(48)
        isClickable = true
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(R.string.extraction_compare_desc)

        addView(iconView, LayoutParams(dp(16), dp(16)))
        addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(5)
        })
        addView(clearDivider, LayoutParams(dp(1).coerceAtLeast(1), dp(14)).apply {
            marginStart = dp(7)
            marginEnd = dp(3)
        })
        addView(clearView, LayoutParams(dp(20), dp(24)))

        setOnClickListener {
            if (isEnabled) onChooseReference()
        }
        (context.applicationContext as? MobileApplication)?.pageBackgrounds?.let { bg ->
            observeActiveWallpaper(bg) { photo ->
                wallpaperPhotoActive = photo
                applyVisuals()
            }
        }
        applyVisuals()
    }

    fun present(enabled: Boolean, active: Boolean, shortReferenceName: String?, compact: Boolean) {
        val next = ExtractionComparePresentation.State(
            enabled = enabled,
            active = active,
            compact = compact,
            shortReferenceName = shortReferenceName,
        )
        if (next == state) return
        state = next
        applyVisuals()
    }

    fun setCompact(compact: Boolean) {
        if (state.compact == compact) return
        state = state.copy(compact = compact)
        applyVisuals()
    }

    private fun applyVisuals() {
        isEnabled = state.enabled
        alpha = if (state.enabled) 1f else 0.45f

        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val chipRadius = dp(if (style.studio) 999 else 10).toFloat()
        val borderWidth = dp(1).coerceAtLeast(1)
        val vInset = dp(if (compactHeight || state.compact) 8 else 6)

        val fillColor: Int
        val strokeColor: Int
        val inkColor: Int
        if (state.active) {
            val activePalette = ExtractionComparePresentation.activePalette(
                studio = style.studio,
                dark = dark,
                photoWallpaper = wallpaperPhotoActive,
                classicAccent = style.accent,
                classicSurfaceFill = visual.liveHeaderChipFill,
            )
            fillColor = activePalette.fill
            strokeColor = activePalette.border
            inkColor = activePalette.ink
        } else {
            fillColor = visual.liveHeaderChipFill
            strokeColor = visual.liveHeaderChipBorder
            inkColor = style.ink
        }

        val pill = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = chipRadius
            setStroke(borderWidth, strokeColor)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = chipRadius
        }
        background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(style.selected), pill, mask),
            0,
            vInset,
            0,
            vInset,
        )

        iconDrawable.setTintColor(inkColor)
        closeDrawable.setTintColor(inkColor)
        labelView.setTextColor(inkColor)
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compactHeight || state.compact) 12f else 12.5f)
        clearDivider.setBackgroundColor(ColorUtils.setAlphaComponent(inkColor, 68))

        val text = when {
            state.active && !state.compact && !state.shortReferenceName.isNullOrBlank() ->
                context.getString(R.string.extraction_compare_active, state.shortReferenceName)
            state.active ->
                context.getString(R.string.extraction_compare_active_compact)
            else ->
                context.getString(R.string.extraction_compare_button)
        }
        labelView.text = text
        clearDivider.visibility = if (state.active) View.VISIBLE else View.GONE
        clearView.visibility = if (state.active) View.VISIBLE else View.GONE

        val startPad = dp(if (state.compact) 9 else 12)
        val endPad = if (state.active) dp(6) else startPad
        setPadding(startPad, vInset, endPad, vInset)
        contentDescription = if (state.active) {
            "$text · ${context.getString(R.string.extraction_compare_desc)}"
        } else {
            context.getString(R.string.extraction_compare_desc)
        }
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}
