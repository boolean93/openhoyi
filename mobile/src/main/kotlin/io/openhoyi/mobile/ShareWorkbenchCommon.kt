package io.openhoyi.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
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
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Shared visual themes for exported OpenHOYI recipe and extraction cards. */
internal enum class ShareCardTheme(val key: String) {
    PORCELAIN("porcelain"),
    OBSIDIAN("obsidian");

    companion object {
        fun fromKey(key: String?): ShareCardTheme =
            entries.firstOrNull { it.key == key } ?: PORCELAIN
    }
}

/** Shared color tokens for Porcelain (light studio) and Obsidian (dark lab) share cards. */
internal data class ShareCardPalette(
    val dark: Boolean,
    val bgTop: Int,
    val bgBottom: Int,
    val cardFill: Int,
    val cardBorder: Int,
    val noteFill: Int,
    val footerFill: Int,
    val perfDash: Int,
    val rule: Int,
    val ink: Int,
    val subInk: Int,
    val muted: Int,
    val pillFill: Int,
    val pillBorder: Int,
    val pillInk: Int,
    val pressure: Int,
    val waterFlow: Int,
    val coffeeFlow: Int,
    val yieldMetric: Int,
    val temperature: Int,
    val gridLine: Int,
    val axisInk: Int,
    val qrBorder: Int,
) {
    companion object {
        fun of(theme: ShareCardTheme): ShareCardPalette = when (theme) {
            ShareCardTheme.PORCELAIN -> ShareCardPalette(
                dark = false,
                bgTop = Color.parseColor("#FCFBF8"),
                bgBottom = Color.parseColor("#F3F5F2"),
                cardFill = Color.parseColor("#FFFFFF"),
                cardBorder = Color.parseColor("#E4E9E6"),
                noteFill = Color.parseColor("#F7F9F6"),
                footerFill = Color.parseColor("#EEF1ED"),
                perfDash = Color.parseColor("#CFD7D2"),
                rule = Color.parseColor("#E8EDE9"),
                ink = Color.parseColor("#13181C"),
                subInk = Color.parseColor("#354047"),
                muted = Color.parseColor("#65727B"),
                pillFill = Color.parseColor("#E7F3F0"),
                pillBorder = Color.parseColor("#C7E1DC"),
                pillInk = Color.parseColor("#0B6A61"),
                pressure = Color.parseColor("#1F6FD6"),
                waterFlow = Color.parseColor("#6D5BD0"),
                coffeeFlow = Color.parseColor("#0D9468"),
                yieldMetric = Color.parseColor("#B83B6E"),
                temperature = Color.parseColor("#D97706"),
                gridLine = Color.parseColor("#E8EEF2"),
                axisInk = Color.parseColor("#77848F"),
                qrBorder = Color.parseColor("#D7DFE4"),
            )
            ShareCardTheme.OBSIDIAN -> ShareCardPalette(
                dark = true,
                bgTop = Color.parseColor("#13191D"),
                bgBottom = Color.parseColor("#0B0F12"),
                cardFill = Color.parseColor("#182026"),
                cardBorder = Color.parseColor("#26323B"),
                noteFill = Color.parseColor("#161E24"),
                footerFill = Color.parseColor("#0E1418"),
                perfDash = Color.parseColor("#2C3943"),
                rule = Color.parseColor("#222D35"),
                ink = Color.parseColor("#F2F6F8"),
                subInk = Color.parseColor("#CBD6DD"),
                muted = Color.parseColor("#8A9AA6"),
                pillFill = Color.parseColor("#16302B"),
                pillBorder = Color.parseColor("#26594E"),
                pillInk = Color.parseColor("#6EE7BE"),
                pressure = Color.parseColor("#6EA8FF"),
                waterFlow = Color.parseColor("#A89BFF"),
                coffeeFlow = Color.parseColor("#4CD8A7"),
                yieldMetric = Color.parseColor("#F485B1"),
                temperature = Color.parseColor("#F6B655"),
                gridLine = Color.parseColor("#23303A"),
                axisInk = Color.parseColor("#7D8E9B"),
                qrBorder = Color.parseColor("#32414D"),
            )
        }
    }
}

/** Shared brand mark + QR footer painter so recipe cards and shot cards share one design language. */
internal object ShareCardCanvasKit {
    private const val LOGO_CROP_LEFT = 0.238f
    private const val LOGO_CROP_TOP = 0.347f
    private const val LOGO_CROP_RIGHT = 0.762f
    private const val LOGO_CROP_BOTTOM = 0.630f
    private const val LOGO_ASPECT = 226f / 122f

    fun loadWordmark(context: Context): Bitmap? =
        runCatching { BitmapFactory.decodeResource(context.resources, R.mipmap.ic_mobile_foreground) }.getOrNull()

    fun wordmarkSrcRect(bitmap: Bitmap): Rect = Rect(
        (bitmap.width * LOGO_CROP_LEFT).toInt(),
        (bitmap.height * LOGO_CROP_TOP).toInt(),
        (bitmap.width * LOGO_CROP_RIGHT).toInt(),
        (bitmap.height * LOGO_CROP_BOTTOM).toInt(),
    )

    fun drawCardFrame(
        canvas: Canvas,
        width: Float,
        height: Float,
        palette: ShareCardPalette,
    ) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, height, palette.bgTop, palette.bgBottom, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, width, height, bgPaint)
    }

    internal data class QrLayout(
        val boxSize: Float,
        val modulePx: Float,
        val drawnSize: Float,
        val quietPad: Float,
    )

    internal fun qrLayout(qr: CurveQrMatrix): QrLayout {
        val targetDrawn = 196f
        val maxBox = 320f
        val minBox = 192f
        // Prefer an integer module size >= 2 so dense multi-curve codes never collapse to 1 px/module.
        var modulePx = max(2, ceil(targetDrawn / qr.size.toFloat()).toInt()).coerceAtMost(5)
        while (modulePx > 1) {
            val drawn = qr.size * modulePx
            val quietPad = max(14f, modulePx * 4f)
            val box = drawn + quietPad * 2f
            if (box <= maxBox) {
                val finalBox = box.coerceAtLeast(minBox)
                return QrLayout(
                    boxSize = finalBox,
                    modulePx = modulePx.toFloat(),
                    drawnSize = drawn.toFloat(),
                    quietPad = (finalBox - drawn) / 2f,
                )
            }
            modulePx--
        }
        val quietPad = 14f
        val fallbackBox = min(maxBox, qr.size * 1f + quietPad * 2f).coerceAtLeast(minBox)
        return QrLayout(
            boxSize = fallbackBox,
            modulePx = 1f,
            drawnSize = qr.size.toFloat(),
            quietPad = (fallbackBox - qr.size) / 2f,
        )
    }

    fun brandFooterHeight(qr: CurveQrMatrix?, baseNoQrHeight: Float = 156f, baseQrHeight: Float = 252f): Float =
        if (qr == null) baseNoQrHeight else max(baseQrHeight, qrLayout(qr).boxSize + 56f)

    fun drawBrandFooter(
        canvas: Canvas,
        rect: RectF,
        padX: Float,
        palette: ShareCardPalette,
        wordmark: Bitmap?,
        title: String,
        subtitleLine1: String,
        subtitleLine2: String?,
        qr: CurveQrMatrix?,
    ) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        // Footer fill
        fill.color = palette.footerFill
        canvas.drawRect(rect, fill)

        // Dashed top separator
        stroke.color = palette.perfDash
        stroke.strokeWidth = 2.5f
        stroke.pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        canvas.drawLine(rect.left + padX, rect.top, rect.right - padX, rect.top, stroke)
        stroke.pathEffect = null

        // Subtle brand ghost watermark on bottom-left
        if (wordmark != null) {
            canvas.save()
            canvas.clipRect(rect)
            val src = wordmarkSrcRect(wordmark)
            val ghostW = 280f
            val ghostH = ghostW / LOGO_ASPECT
            val dst = RectF(rect.left - 14f, rect.bottom - ghostH * 0.68f, rect.left - 14f + ghostW, rect.bottom + ghostH * 0.32f)
            val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = if (palette.dark) 12 else 8
                colorFilter = PorterDuffColorFilter(palette.ink, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(wordmark, src, dst, ghostPaint)
            canvas.restore()
        }

        // Optional isolated white QR code box on right
        val rightLimit = if (qr != null) {
            val qrSpec = qrLayout(qr)
            val qrBoxSize = min(qrSpec.boxSize, rect.height() - 32f)
            val qrLeft = rect.right - padX - qrBoxSize
            val qrTop = rect.top + (rect.height() - qrBoxSize) / 2f
            val qrRect = RectF(qrLeft, qrTop, qrLeft + qrBoxSize, qrTop + qrBoxSize)
            fill.color = Color.WHITE
            canvas.drawRoundRect(qrRect, 22f, 22f, fill)
            stroke.color = palette.qrBorder
            stroke.strokeWidth = 2f
            canvas.drawRoundRect(qrRect, 22f, 22f, stroke)

            val innerLimit = qrBoxSize - 24f
            val modulePx = min(qrSpec.modulePx, max(1, (innerLimit / qr.size).toInt()).toFloat())
            val drawn = modulePx * qr.size
            val sx = qrRect.centerX() - drawn / 2f
            val sy = qrRect.centerY() - drawn / 2f
            fill.color = Color.parseColor("#0E1115")
            for (my in 0 until qr.size) {
                for (mx in 0 until qr.size) {
                    if (qr.get(mx, my)) {
                        val l = sx + mx * modulePx
                        val t = sy + my * modulePx
                        canvas.drawRect(l, t, l + modulePx, t + modulePx, fill)
                    }
                }
            }
            qrLeft - 28f
        } else {
            rect.right - padX
        }

        // Brand icon badge on left
        val iconSize = if (qr != null) 96f else 76f
        val iconLeft = rect.left + padX
        val iconTop = rect.top + (rect.height() - iconSize) / 2f
        val iconRect = RectF(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
        fill.color = Color.parseColor("#111519")
        canvas.drawRoundRect(iconRect, iconSize * 0.25f, iconSize * 0.25f, fill)
        if (palette.dark) {
            stroke.color = palette.cardBorder
            stroke.strokeWidth = 2f
            canvas.drawRoundRect(iconRect, iconSize * 0.25f, iconSize * 0.25f, stroke)
        }
        if (wordmark != null) {
            val src = wordmarkSrcRect(wordmark)
            val lw = iconSize * 0.76f
            val lh = lw / LOGO_ASPECT
            val dst = RectF(iconRect.centerX() - lw / 2f, iconRect.centerY() - lh / 2f, iconRect.centerX() + lw / 2f, iconRect.centerY() + lh / 2f)
            canvas.drawBitmap(wordmark, src, dst, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        } else {
            val fb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = iconSize * 0.26f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText("HOYI", iconRect.centerX(), iconRect.centerY() + fb.textSize * 0.35f, fb)
        }

        val textLeft = iconRect.right + 24f
        val maxTextW = (rightLimit - textLeft).coerceAtLeast(160f)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = if (qr != null) 34f else 31f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.muted
            textSize = if (qr != null) 24f else 22f
        }
        val safeTitle = ellipsize(title, titlePaint, maxTextW)
        val safeSub1 = ellipsize(subtitleLine1, subPaint, maxTextW)
        val safeSub2 = subtitleLine2?.let { ellipsize(it, subPaint, maxTextW) }
        val cy = rect.centerY()
        if (safeSub2 != null) {
            canvas.drawText(safeTitle, textLeft, cy - 22f, titlePaint)
            canvas.drawText(safeSub1, textLeft, cy + 16f, subPaint)
            canvas.drawText(safeSub2, textLeft, cy + 48f, subPaint)
        } else {
            canvas.drawText(safeTitle, textLeft, cy - 6f, titlePaint)
            canvas.drawText(safeSub1, textLeft, cy + 30f, subPaint)
        }
    }

    fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + ellipsis) > maxWidth) end--
        return text.substring(0, end).trimEnd() + ellipsis
    }
}

/** Unified, cache-isolated share & MediaStore gallery save helper (never pollutes gallery on share). */
internal object ShareMediaHelper {
    private const val CACHE_DIR_NAME = "curve_share"
    private const val MAX_CACHE_FILES = 16

    private fun shareCacheDir(context: Context): File =
        File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

    private fun pruneCache(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > MAX_CACHE_FILES) {
            files.drop(MAX_CACHE_FILES).forEach { runCatching { it.delete() } }
        }
    }

    fun safeSlug(raw: String, fallback: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(48).ifBlank { fallback }

    fun writeCachePng(context: Context, fileName: String, bitmap: Bitmap): File {
        val dir = shareCacheDir(context)
        val target = File(dir, fileName)
        FileOutputStream(target).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compression failed" }
        }
        pruneCache(dir)
        return target
    }

    fun writeCacheTextFile(context: Context, fileName: String, content: String): File {
        val dir = shareCacheDir(context)
        val target = File(dir, fileName)
        target.writeText(content, Charsets.UTF_8)
        pruneCache(dir)
        return target
    }

    fun fileUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.curveshare", file)

    fun shareFileIntent(
        context: Context,
        uri: Uri,
        mimeType: String,
        label: String,
        chooserTitle: String,
    ): Intent {
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeType)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .apply { clipData = ClipData.newUri(context.contentResolver, label, uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, chooserTitle)
    }

    fun savePngToGallery(context: Context, fileName: String, bitmap: Bitmap): Result<Uri> = runCatching {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "Scoped MediaStore requires API 29+" }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OpenHOYI")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Unable to create MediaStore entry")
        try {
            val out = resolver.openOutputStream(uri) ?: error("Unable to open image stream")
            out.use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG compression failed" } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }
}

/** Crisp WYSIWYG preview view for a rendered share card bitmap with rounded corners and soft shadow. */
internal class ShareCardPreviewView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x22000000
    }
    private val clipPath = Path()
    private val drawRect = RectF()
    private val shadowRect = RectF()
    private var bitmap: Bitmap? = null
    private var aspectRatio: Float = 0.75f

    fun setCardBitmap(next: Bitmap?) {
        val prev = bitmap
        bitmap = next
        if (next != null && next.width > 0 && next.height > 0) {
            aspectRatio = next.width.toFloat() / next.height.toFloat()
        }
        if (prev != null && prev !== next && !prev.isRecycled) {
            prev.recycle()
        }
        requestLayout()
        invalidate()
    }

    fun currentBitmap(): Bitmap? = bitmap?.takeUnless { it.isRecycled }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        bitmap?.takeUnless { it.isRecycled }?.recycle()
        bitmap = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val padX = paddingLeft + paddingRight
        val padY = paddingTop + paddingBottom

        val targetW = if (wMode == MeasureSpec.UNSPECIFIED) (320 * density).toInt() else wSize
        val innerW = (targetW - padX).coerceAtLeast(1)
        val naturalH = (innerW / aspectRatio).toInt() + padY
        val targetH = when (hMode) {
            MeasureSpec.EXACTLY -> hSize
            MeasureSpec.AT_MOST -> min(naturalH, hSize)
            else -> min(naturalH, (520 * density).toInt())
        }
        setMeasuredDimension(targetW, targetH.coerceAtLeast((180 * density).toInt()))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap?.takeUnless { it.isRecycled } ?: return
        val availW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val availH = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(1f)
        val scale = min(availW / bmp.width.toFloat(), availH / bmp.height.toFloat())
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = paddingLeft + (availW - drawW) / 2f
        val top = paddingTop + (availH - drawH) / 2f
        drawRect.set(left, top, left + drawW, top + drawH)

        val radius = (18f * density).coerceAtMost(min(drawW, drawH) * 0.08f)
        shadowPaint.color = 0x1F000000
        shadowRect.set(drawRect.left, drawRect.top + 3f * density, drawRect.right, drawRect.bottom + 6f * density)
        canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)

        clipPath.reset()
        clipPath.addRoundRect(drawRect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawBitmap(bmp, null, drawRect, bitmapPaint)
        canvas.restore()
        canvas.drawRoundRect(drawRect, radius, radius, borderPaint)
    }
}

/** Shows a full-size scrollable preview dialog of the currently rendered share card. */
internal fun ThemedActivity.showFullCardPreviewDialog(bitmap: Bitmap) {
    if (bitmap.isRecycled) return
    val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
    val style = TaskProductVisualStyle(this)
    val image = ImageView(this).apply {
        setImageBitmap(copy)
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
    }
    val scroll = ScrollView(this).apply {
        addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.share_workbench_full_preview_title)
        .setView(scroll)
        .setPositiveButton(R.string.share_workbench_close, null)
        .create()
    dialog.setOnDismissListener {
        if (!copy.isRecycled) copy.recycle()
    }
    beanShowDialog(dialog)
}

/** Shared accessible controls for the Curve & Shot share workbenches. */
internal object ShareWorkbenchControls {
    /** Builds a selectable style tile with color swatch, 48dp minimum touch height, and photo-safe contrast. */
    fun styleOption(
        context: Context,
        style: TaskProductVisualStyle,
        label: String,
        swatchFill: Int,
        swatchAccent: Int,
        tagName: String,
        onClick: () -> Unit,
    ): LinearLayout {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            tag = tagName
            setOnClickListener { onClick() }
        }
        val swatch = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(swatchFill, swatchAccent),
            ).apply {
                cornerRadius = style.dp(5).toFloat()
                setStroke(style.dp(1), style.border)
            }
        }
        val text = style.text(label, TaskProductVisualStyle.auxiliary).apply {
            setSingleLine(false)
            maxLines = 2
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(swatch, LinearLayout.LayoutParams(style.dp(18), style.dp(18)).apply { marginEnd = style.dp(8) })
        container.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return container
    }

    fun bindStyleSelected(view: LinearLayout, style: TaskProductVisualStyle, selected: Boolean) {
        if (style.studio) {
            val border = if (selected) style.accent else style.border
            val bg = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(14).toFloat()
                setStroke(style.dp(if (selected) 2 else 1).coerceAtLeast(1), border)
            }
            view.background = RippleDrawable(ColorStateList.valueOf(style.selected), bg, style.shape(Color.WHITE, radius = 14))
            val text = view.getChildAt(1) as? TextView
            text?.setTextColor(if (selected) style.ink else style.muted)
            text?.typeface = TaskTypography.face(view.context, if (selected) 700 else 500)
            view.isSelected = selected
            return
        }
        val fill = if (selected) style.selected else Color.TRANSPARENT
        val border = if (selected) style.primary else style.border
        val bg = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = style.dp(12).toFloat()
            setStroke(style.dp(if (selected) 2 else 1), border)
        }
        view.background = RippleDrawable(ColorStateList.valueOf(style.selected), bg, style.shape(Color.WHITE, radius = 12))
        val text = view.getChildAt(1) as? TextView
        text?.setTextColor(if (selected) style.accent else style.ink)
        view.isSelected = selected
    }

    /** Builds a toggleable pill chip with >=48dp touch height and optional colored metric dot. */
    fun toggleChip(
        context: Context,
        style: TaskProductVisualStyle,
        label: String,
        dotColor: Int? = null,
        tagName: String,
        onClick: () -> Unit,
    ): LinearLayout {
        val chip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(6), style.dp(14), style.dp(6))
            tag = tagName
            setOnClickListener { onClick() }
        }
        if (dotColor != null) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
            }
            chip.addView(dot, LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(6) })
        }
        val text = style.text(label, TaskProductVisualStyle.auxiliary).apply {
            setSingleLine(false)
            maxLines = 2
        }
        chip.addView(text, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return chip
    }

    fun bindChipSelected(chip: LinearLayout, style: TaskProductVisualStyle, selected: Boolean) {
        if (style.studio) {
            val hasDot = chip.childCount > 1
            val fill = when {
                selected && !hasDot -> style.accent
                else -> style.surface
            }
            val border = if (selected) style.accent else style.border
            val strokePx = style.dp(if (selected && hasDot) 2 else 1).coerceAtLeast(1)
            val bg = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = style.dp(999).toFloat()
                if (!selected || hasDot) setStroke(strokePx, border)
            }
            chip.background = RippleDrawable(ColorStateList.valueOf(style.selected), bg, style.shape(Color.WHITE, radius = 999))
            val label = chip.getChildAt(chip.childCount - 1) as? TextView
            label?.setTextColor(when {
                selected && !hasDot -> style.onAccent
                selected -> style.ink
                else -> style.muted
            })
            label?.typeface = TaskTypography.face(chip.context, if (selected) 700 else 500)
            chip.isSelected = selected
            return
        }
        val fill = if (selected) style.selected else Color.TRANSPARENT
        val border = if (selected) style.primary else style.border
        val bg = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = style.dp(24).toFloat()
            setStroke(style.dp(1), border)
        }
        chip.background = RippleDrawable(ColorStateList.valueOf(style.selected), bg, style.shape(Color.WHITE, radius = 24))
        val label = chip.getChildAt(chip.childCount - 1) as? TextView
        label?.setTextColor(if (selected) style.accent else style.muted)
        chip.isSelected = selected
    }

    /** Creates a collapsible "More formats / pro output" section, collapsed by default. */
    fun collapsibleMoreSection(
        context: Context,
        style: TaskProductVisualStyle,
        tagPrefix: String,
        buildChildren: (LinearLayout) -> Unit,
    ): LinearLayout {
        val wrapper = style.column("$tagPrefix/more-wrapper")
        val content = style.column("$tagPrefix/more-content").apply {
            visibility = View.GONE
        }
        buildChildren(content)
        val toggle = style.button(Button(context), primary = false, outline = style.studio).apply {
            tag = "$tagPrefix/more-toggle"
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            if (style.studio) {
                setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
                background = style.shape(style.surface, outline = true, radius = 14)
                setTextColor(style.ink)
            } else {
                setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(8))
                setTextColor(style.muted)
            }
            val collapsedLabel = "${context.getString(R.string.share_workbench_more_toggle)} ▾"
            val expandedLabel = "${context.getString(R.string.share_workbench_more_toggle)} ▴"
            text = collapsedLabel
            setOnClickListener {
                val expand = content.visibility != View.VISIBLE
                content.visibility = if (expand) View.VISIBLE else View.GONE
                text = if (expand) expandedLabel else collapsedLabel
            }
        }
        style.add(wrapper, toggle)
        style.add(wrapper, content, top = 4)
        return wrapper
    }
}

/** Places two secondary buttons side-by-side with equal widths when both fit, or stacks vertically on narrow screens. */
internal class ShareEqualPairRow(context: Context, private val gap: Int) : LinearLayout(context) {
    init {
        isBaselineAligned = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val buttons = List(childCount, ::getChildAt).filter { it.visibility != GONE }
        val maxNatural = buttons.maxOfOrNull { btn ->
            btn.measure(free, free)
            btn.measuredWidth
        } ?: 0
        val required = maxNatural * buttons.size + gap * (buttons.size - 1).coerceAtLeast(0)
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            required
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val inline = required <= available && buttons.isNotEmpty()
        orientation = if (inline) HORIZONTAL else VERTICAL
        val eachWidth = if (inline) (available - gap * (buttons.size - 1).coerceAtLeast(0)) / buttons.size else available
        val exact = MeasureSpec.makeMeasureSpec(eachWidth.coerceAtLeast(0), MeasureSpec.EXACTLY)
        val buttonHeight = buttons.maxOfOrNull { btn ->
            btn.measure(exact, free)
            btn.measuredHeight
        } ?: 0
        buttons.forEachIndexed { index, btn ->
            (btn.layoutParams as LayoutParams).apply {
                width = eachWidth
                height = buttonHeight
                weight = 0f
                marginStart = if (inline && index > 0) gap else 0
                topMargin = if (!inline && index > 0) gap else 0
                resolveLayoutDirection(this@ShareEqualPairRow.layoutDirection)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Natural wrapping flow layout for toggle chips. */
internal class ShareChipFlowLayout(
    context: Context,
    private val hGap: Int,
    private val vGap: Int,
    private val maxRows: Int = Int.MAX_VALUE,
    private val centerHorizontal: Boolean = false,
) : ViewGroup(context) {
    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val specWidth = MeasureSpec.getSize(widthMeasureSpec)
        val unbounded = widthMode == MeasureSpec.UNSPECIFIED
        val maxWidth = if (unbounded) Int.MAX_VALUE else specWidth.coerceAtLeast(1)
        val childMax = if (unbounded) {
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        } else {
            MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
        }
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var x = 0
        var y = 0
        var rowH = 0
        var widestRow = 0
        var rowCount = 1
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(childMax, free)
            val cw = child.measuredWidth
            if (x > 0 && x + cw > maxWidth) {
                widestRow = max(widestRow, (x - hGap).coerceAtLeast(0))
                if (rowCount >= maxRows) break
                rowCount++
                y += rowH + vGap
                x = 0
                rowH = 0
            }
            x += cw + hGap
            rowH = max(rowH, child.measuredHeight)
        }
        if (x > 0) {
            widestRow = max(widestRow, (x - hGap).coerceAtLeast(0))
        }
        val totalH = y + rowH
        val desiredW = if (widthMode == MeasureSpec.EXACTLY) specWidth else widestRow
        setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec), resolveSize(totalH, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = width
        if (!centerHorizontal) {
            var x = 0
            var y = 0
            var rowH = 0
            var rowCount = 1
            var overflow = false
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                if (overflow) {
                    child.layout(0, 0, 0, 0)
                    continue
                }
                if (x > 0 && x + child.measuredWidth > available) {
                    if (rowCount >= maxRows) {
                        overflow = true
                        child.layout(0, 0, 0, 0)
                        continue
                    }
                    rowCount++
                    y += rowH + vGap
                    x = 0
                    rowH = 0
                }
                val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) available - x - child.measuredWidth else x
                child.layout(left, y, left + child.measuredWidth, y + child.measuredHeight)
                x += child.measuredWidth + hGap
                rowH = max(rowH, child.measuredHeight)
            }
            return
        }
        val rows = mutableListOf<MutableList<View>>()
        var currentRow = mutableListOf<View>()
        var currentRowW = 0
        var overflow = false
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            if (overflow) {
                child.layout(0, 0, 0, 0)
                continue
            }
            val needed = if (currentRow.isEmpty()) child.measuredWidth else hGap + child.measuredWidth
            if (currentRow.isNotEmpty() && currentRowW + needed > available) {
                if (rows.size + 1 >= maxRows) {
                    overflow = true
                    child.layout(0, 0, 0, 0)
                    continue
                }
                rows += currentRow
                currentRow = mutableListOf(child)
                currentRowW = child.measuredWidth
            } else {
                currentRow += child
                currentRowW += needed
            }
        }
        if (currentRow.isNotEmpty()) rows += currentRow
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var y = 0
        rows.forEach { row ->
            val rowH = row.maxOf { it.measuredHeight }
            val rowW = row.sumOf { it.measuredWidth } + hGap * (row.size - 1).coerceAtLeast(0)
            var x = ((available - rowW) / 2).coerceAtLeast(0)
            row.forEach { child ->
                val top = y + (rowH - child.measuredHeight) / 2
                val left = if (rtl) available - x - child.measuredWidth else x
                child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
                x += child.measuredWidth + hGap
            }
            y += rowH + vGap
        }
    }
}
