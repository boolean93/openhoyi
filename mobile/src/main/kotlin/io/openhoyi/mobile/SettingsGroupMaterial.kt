package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

/** Local, wide Settings material; no view elevation or out-of-bounds painting. */
internal fun settingsRaisedGroup(context: Context, style: TaskProductVisualStyle, horizontalInsetDp: Int = 4,
    topInsetDp: Int = 2, emphasizedShadow: Boolean = false): Drawable = when {
    emphasizedShadow -> SettingsRaisedGroup(
        context = context,
        fill = style.surface,
        horizontalInsetDp = horizontalInsetDp,
        topInsetDp = topInsetDp,
        emphasized = true,
        hairlineBorder = if (style.studio) style.border else null,
    )
    style.studio -> android.graphics.drawable.GradientDrawable().apply {
        setColor(style.surface)
        cornerRadius = style.dp(16).toFloat()
        setStroke(style.dp(1).coerceAtLeast(1), style.border)
    }
    else -> SettingsRaisedGroup(context, style.surface, horizontalInsetDp, topInsetDp)
}

internal fun View.markSettingsGroupMaterial(
    style: TaskProductVisualStyle,
    raiseOnWide: Boolean = true,
    emphasizedShadow: Boolean = false,
) {
    val outline = style.shape(Color.TRANSPARENT, outline = true, radius = 14)
    val original = if (emphasizedShadow) settingsRaisedGroup(
        context,
        style,
        horizontalInsetDp = 3,
        topInsetDp = 2,
        emphasizedShadow = true,
    ).also { background = it } else background
    setTag(R.id.settings_group_material, GroupMaterial(original, outline) {
        when {
            emphasizedShadow -> settingsRaisedGroup(
                context,
                style,
                horizontalInsetDp = if (style.studio) 3 else 4,
                topInsetDp = 2,
                emphasizedShadow = true,
            )
            raiseOnWide -> settingsRaisedGroup(context, style)
            else -> original
        }
    })
}

internal fun View.applySettingsGroupMaterials(wide: Boolean, photo: Boolean) {
    (getTag(R.id.settings_group_material) as? GroupMaterial)?.let { binding ->
        if (binding.wide != wide || binding.photo != photo) {
            binding.wide = wide
            binding.photo = photo
            background = when {
                photo -> binding.outline
                wide -> binding.raised()
                else -> binding.narrow
            }
        }
    }
    if (this is SettingsAppearanceSurface) showParentPhotoSurface(photo)
    if (this is ViewGroup) {
        for (index in 0 until childCount) getChildAt(index).applySettingsGroupMaterials(wide, photo)
    }
}

private class GroupMaterial(val narrow: Drawable?, val outline: Drawable, val raised: () -> Drawable?) {
    var wide = false
    var photo = false
}

/** Stretch the middle of a small software-rasterized alpha mask, leaving blurred corners intact. */
private class SettingsRaisedGroup(
    context: Context,
    fill: Int,
    private val horizontalInsetDp: Int,
    private val topInsetDp: Int,
    private val emphasized: Boolean = false,
    hairlineBorder: Int? = null,
) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private val surface = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (emphasized && dark) ColorUtils.blendARGB(fill, Color.WHITE, 0.04f) else fill
    }
    private val strokeWidthPx = (1f * density).coerceAtLeast(1f)
    private val stroke = hairlineBorder?.let { color ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        color = if (emphasized) 0xff16212c.toInt() else 0xff202d3b.toInt()
    }
    private val parts = IntArray(4)
    private val rows = IntArray(4)
    private val source = Rect()
    private val target = Rect()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        if (!dark) {
            val sample = masks.get(density, horizontalInsetDp, topInsetDp, emphasized)
            val sliceX = minOf(sample.edge, bounds.width() / 2)
            val sliceY = minOf(sample.edge, bounds.height() / 2)
            parts[0] = bounds.left; parts[1] = bounds.left + sliceX
            parts[2] = bounds.right - sliceX; parts[3] = bounds.right
            rows[0] = bounds.top; rows[1] = bounds.top + sliceY
            rows[2] = bounds.bottom - sliceY; rows[3] = bounds.bottom
            for (y in 0..2) for (x in 0..2) {
                source.set(sample.edges[x], sample.edges[y], sample.edges[x + 1], sample.edges[y + 1])
                target.set(parts[x], rows[y], parts[x + 1], rows[y + 1])
                if (!target.isEmpty) canvas.drawBitmap(sample.bitmap, source, target, shadow)
            }
        }
        val x = horizontalInsetDp * density
        val top = topInsetDp * density
        val bottom = ((if (dark) 3 else if (emphasized) 9 else 6) + 2 - topInsetDp) * density
        val radius = 16 * density
        val left = bounds.left + x
        val topY = bounds.top + top
        val right = bounds.right - x
        val bottomY = bounds.bottom - bottom
        canvas.drawRoundRect(left, topY, right, bottomY, radius, radius, surface)
        stroke?.let { paint ->
            val half = strokeWidthPx / 2f
            val strokeRadius = (radius - half).coerceAtLeast(0f)
            canvas.drawRoundRect(left + half, topY + half, right - half, bottomY - half,
                strokeRadius, strokeRadius, paint)
        }
    }

    override fun setAlpha(alpha: Int) { surface.alpha = alpha; shadow.alpha = alpha; stroke?.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { surface.colorFilter = colorFilter; stroke?.colorFilter = colorFilter }
    @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT

    private data class ShadowMask(val bitmap: Bitmap, val edge: Int, val edges: IntArray)
    private object masks {
        private val cache = android.util.LruCache<Int, ShadowMask>(8)
        fun get(density: Float, insetDp: Int, topInsetDp: Int, emphasized: Boolean): ShadowMask = synchronized(cache) {
            val key = ((31 * (density * 160).roundToInt() + 5 * insetDp + topInsetDp) * 2) + if (emphasized) 1 else 0
            cache.get(key) ?: run {
                val edge = ((if (emphasized) 28f else 22f) * density).roundToInt().coerceAtLeast(1)
                val size = edge * 2 + 2
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8).apply { this.density = Bitmap.DENSITY_NONE }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(if (emphasized) 64 else 36, 255, 255, 255)
                    maskFilter = BlurMaskFilter((if (emphasized) 6f else 3f) * density, BlurMaskFilter.Blur.NORMAL)
                }
                val radius = 16 * density
                val drop = (if (emphasized) 3.5f else 2f) * density
                val bottomReserve = if (emphasized) 11 else 8
                Canvas(bitmap).drawRoundRect(insetDp * density, topInsetDp * density + drop, size - insetDp * density,
                    size - (bottomReserve - topInsetDp) * density + drop, radius, radius, paint)
                ShadowMask(bitmap, edge, intArrayOf(0, edge, size - edge, size)).also { cache.put(key, it) }
            }
        }
    }
}
