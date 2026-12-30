package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Studio v2.1 curve picker dialog used across Bean Inventory, Bean Preparation, and Bean Entry.
 *
 * Each row pairs a [MorandiCoverBadgeView] (nocturnal-aware in OLED dark mode), curve name +
 * [CurveListRowSummary] metadata, a compact [CurveLibrarySparklineView] pressure/flow outline,
 * and a high-contrast monochrome circular check mark.
 */
internal object BeanCurvePickerDialog {
    fun show(
        activity: ThemedActivity,
        currentCurveId: String?,
        allowClear: Boolean = true,
        onSelected: (String?) -> Unit,
    ): AlertDialog {
        val app = activity.application as MobileApplication
        val style = TaskProductVisualStyle(activity)
        val dark = DefaultBeanUi.isDarkTheme(activity)
        val startable = app.curves.items.filter { app.curves.canStart(it) }
        val items = app.curveUsageResult.getOrNull()?.let { ledger ->
            CurveOrdering.sort(startable, CurveSortMode.RECENT, ledger)
        } ?: startable
        val sharedScale = CurveStageParameters.SharedScale.from(items)

        var selectedId: String? = currentCurveId?.takeIf { id -> items.any { it.id == id } }
        val rowContainers = linkedMapOf<String, Pair<LinearLayout, View>>()

        val warmRowSelected = if (style.studio) {
            if (dark) Color.parseColor("#242428") else Color.parseColor("#F6F6F3")
        } else {
            style.selected
        }
        val rowStrokeSelected = if (style.studio) style.primary else style.accent

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/bean/curve-picker-dialog"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
        }

        val titleView = style.text(
            activity.getString(R.string.beans_default_curve_picker_title),
            TaskProductVisualStyle.section,
            "app-dialog-title",
        ).apply {
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(12))
        }
        shell.addView(titleView, LinearLayout.LayoutParams(-1, -2))

        val listColumn = style.column("product/bean/curve-picker-list").apply {
            setPadding(style.dp(16), style.dp(2), style.dp(16), style.dp(8))
        }

        fun checkCircleDrawable(checked: Boolean): Drawable {
            val density = activity.resources.displayMetrics.density
            val fill = style.accent
            val checkInk = style.onAccent
            val ring = style.border
            return object : Drawable() {
                private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = checkInk
                    this.style = Paint.Style.STROKE
                    strokeWidth = 2.0f * density
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                private val path = Path()

                override fun draw(canvas: Canvas) {
                    val cx = bounds.exactCenterX()
                    val cy = bounds.exactCenterY()
                    val r = (minOf(bounds.width(), bounds.height()) / 2f) - 1f * density
                    if (checked) {
                        bgPaint.style = Paint.Style.FILL
                        bgPaint.color = fill
                        canvas.drawCircle(cx, cy, r, bgPaint)
                        val s = r
                        path.reset()
                        path.moveTo(cx - s * 0.44f, cy + s * 0.02f)
                        path.lineTo(cx - s * 0.12f, cy + s * 0.34f)
                        path.lineTo(cx + s * 0.46f, cy - s * 0.28f)
                        canvas.drawPath(path, strokePaint)
                    } else {
                        bgPaint.style = Paint.Style.STROKE
                        bgPaint.strokeWidth = 1.5f * density
                        bgPaint.color = ring
                        canvas.drawCircle(cx, cy, r, bgPaint)
                    }
                }

                override fun setAlpha(alpha: Int) {
                    bgPaint.alpha = alpha
                    strokePaint.alpha = alpha
                }

                override fun setColorFilter(colorFilter: ColorFilter?) {
                    bgPaint.colorFilter = colorFilter
                    strokePaint.colorFilter = colorFilter
                }

                @Deprecated("Drawable opacity")
                override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
            }
        }

        var confirmBtn: Button? = null
        fun refreshRowStates() {
            rowContainers.forEach { (id, pair) ->
                val (row, checkView) = pair
                val isSelected = id == selectedId
                row.isSelected = isSelected
                val shape = GradientDrawable().apply {
                    cornerRadius = style.dp(14).toFloat()
                    setColor(if (isSelected) warmRowSelected else Color.TRANSPARENT)
                    if (isSelected) {
                        setStroke(style.dp(1).coerceAtLeast(1), rowStrokeSelected)
                    } else {
                        setStroke(style.dp(1).coerceAtLeast(1), style.border)
                    }
                }
                val mask = style.shape(Color.WHITE, radius = 14)
                row.background = RippleDrawable(ColorStateList.valueOf(style.selected), shape, mask)
                checkView.background = checkCircleDrawable(isSelected)
            }
            confirmBtn?.isEnabled = selectedId != null || allowClear
        }

        items.forEachIndexed { idx, item ->
            val preview = CurveStageParameters.preview(item)
            val subtitle = CurveListRowSummary.format(activity, item, null, preview).subtitle
            val row = style.row("product/bean/curve-picker/row/${item.id}").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(64)
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                isClickable = true
                isFocusable = true
                contentDescription = listOfNotNull(item.name, subtitle.takeIf { it.isNotBlank() }).joinToString(" · ")
            }

            val badge = MorandiCoverBadgeView(activity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                bindCurveAdaptive(item, dark = dark, cornerRadiusDp = 10f)
            }
            row.addView(
                badge,
                LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply {
                    marginEnd = style.dp(12)
                },
            )

            val words = style.column()
            words.addView(
                style.text(item.name, TaskProductVisualStyle.Type(14, 500, 20)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            if (subtitle.isNotBlank()) {
                words.addView(
                    style.text(subtitle, TaskProductVisualStyle.Type(12, 400, 17), secondary = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) },
                )
            }
            row.addView(words, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(10) })

            if (preview.renderable) {
                val spark = CurveLibrarySparklineView(activity, style, compact = true, stageBars = false).apply {
                    this.preview = preview
                    this.scale = sharedScale
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(
                    spark,
                    LinearLayout.LayoutParams(style.dp(54), style.dp(26)).apply {
                        marginEnd = style.dp(10)
                    },
                )
            }

            val checkView = View(activity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(checkView, LinearLayout.LayoutParams(style.dp(22), style.dp(22)))

            row.setOnClickListener {
                selectedId = item.id
                refreshRowStates()
            }

            listColumn.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx > 0) topMargin = style.dp(8)
                },
            )
            rowContainers[item.id] = row to checkView
        }

        val scroll = ScrollView(activity).apply {
            tag = "app-dialog-body"
            isFillViewport = false
            addView(listColumn, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        shell.addView(
            View(activity).apply { setBackgroundColor(style.border) },
            LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)),
        )

        val dialog = AlertDialog.Builder(activity).setView(shell).create()

        val footer = style.row("product/bean/curve-picker/footer").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(16), style.dp(10), style.dp(16), style.dp(12))
        }
        if (allowClear) {
            val unbindLink = style.text(
                activity.getString(R.string.beans_default_curve_unbind),
                TaskProductVisualStyle.Type(13, 500, 18),
                "product/bean/curve-picker/unbind",
                secondary = true,
            ).apply {
                gravity = Gravity.CENTER
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setPadding(style.dp(8), style.dp(8), style.dp(10), style.dp(8))
                isClickable = true
                isFocusable = true
                background = RippleDrawable(
                    ColorStateList.valueOf(style.selected),
                    null,
                    style.shape(Color.WHITE, radius = 10),
                )
                setOnClickListener {
                    dialog.dismiss()
                    onSelected(null)
                }
            }
            footer.addView(unbindLink, LinearLayout.LayoutParams(-2, -2))
        }
        footer.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))

        val btnHeight = style.dp(48)
        val cancelBtn = Button(activity).apply {
            text = activity.getString(android.R.string.cancel)
            tag = "app-dialog-negative"
            style.button(this, primary = false, outline = true)
            minHeight = btnHeight
            minimumHeight = btnHeight
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
            setOnClickListener { dialog.dismiss() }
        }
        val confirm = Button(activity).apply {
            text = activity.getString(R.string.beans_default_curve_confirm)
            tag = "app-dialog-positive"
            style.button(this, primary = true, outline = false)
            minHeight = btnHeight
            minimumHeight = btnHeight
            setPadding(style.dp(18), style.dp(8), style.dp(18), style.dp(8))
            setOnClickListener {
                dialog.dismiss()
                onSelected(selectedId)
            }
        }
        confirmBtn = confirm

        footer.addView(cancelBtn, LinearLayout.LayoutParams(-2, btnHeight).apply { marginEnd = style.dp(8) })
        footer.addView(confirm, LinearLayout.LayoutParams(-2, btnHeight))
        shell.addView(footer, LinearLayout.LayoutParams(-1, -2))

        refreshRowStates()
        dialog.setOnShowListener { AppDialog.size(dialog, activity, style, maxWidthDp = 500) }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }
}
