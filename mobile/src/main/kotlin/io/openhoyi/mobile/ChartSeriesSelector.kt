package io.openhoyi.mobile

import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*

/** Low-frequency display controls; opening/dismissing never changes the active extraction. */
internal class ChartSeriesSelector(
    private val chart: ExtractionOverlayView,
    private val secure: Boolean = false,
    private val compactHeight: Boolean = false,
) {
    private val context = chart.context
    private val style = TaskProductVisualStyle(context)
    private val visual = ExtractionHistoryVisualStyle(context)
    private val seriesPreferences = context.getSharedPreferences(ChartSeriesSelection.PREFERENCES, Context.MODE_PRIVATE)
    private val checks = linkedMapOf<ChartMetric, CheckBox>()
    private val readings = linkedMapOf<ChartMetric, TextView>()
    private var dismiss: (() -> Unit)? = null
    val isOpen: Boolean get() = dismiss != null
    private fun dp(n: Int) = style.dp(n)
    val button = Button(context).apply {
        tag = "product/extraction/series-selector"
        style.button(this)
        setTextColor(style.ink)
        minWidth = 0; minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(4), dp(14), dp(4))
        setCompoundDrawablesRelative(CurveMark(null).apply { setBounds(0, 0, dp(18), dp(18)) }, null, null, null)
        compoundDrawablePadding = dp(6)
        setOnClickListener { show() }
    }
    private val preferenceSync = ChartSeriesPreferenceSync(
        readVisible = {
            chart.refreshSeriesPreference()
            chart.effectiveVisibleMetrics
        },
        registerListener = { onKey ->
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> onKey(key) }
            seriesPreferences.registerOnSharedPreferenceChangeListener(listener)
            val unregister = { seriesPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
            unregister
        },
        onVisibleChanged = { visible ->
            checks.forEach { (metric, check) ->
                val checked = metric in visible
                if (check.isChecked != checked) check.isChecked = checked
            }
            refresh()
        },
    )
    private fun updateButtonSurface(filtered: Boolean) {
        val chipRadius = dp(if (style.studio) 999 else 10).toFloat()
        val smallPill = compactHeight || compactButton
        val vInset = dp(if (smallPill) 8 else 6)
        val visualH = if (smallPill) 32f else 36f
        val pill = GradientDrawable().apply {
            setColor(if (filtered) androidx.core.graphics.ColorUtils.setAlphaComponent(style.accent, 22) else visual.liveHeaderChipFill)
            cornerRadius = chipRadius
            setStroke(dp(1).coerceAtLeast(1), if (filtered) androidx.core.graphics.ColorUtils.setAlphaComponent(style.accent, 110) else visual.liveHeaderChipBorder)
        }
        val mask = GradientDrawable().apply { setColor(android.graphics.Color.WHITE); cornerRadius = chipRadius }
        val ripple = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(style.selected), pill, mask)
        button.background = android.graphics.drawable.InsetDrawable(ripple, 0, vInset, 0, vInset)
        button.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (smallPill) 12f else 12.5f)
        button.typeface = TaskTypography.face(context, 500)
        button.includeFontPadding = false
        if (style.studio && !compactButton) {
            StudioCapsuleGeometry.applyTo(
                button,
                heightDp = visualH,
                verticalPaddingDp = if (smallPill) 8 else 6,
                baseTextMarginDp = 12f,
                leadingIconDp = 18f,
            )
        } else {
            button.setPadding(dp(if (compactButton) 15 else 12), vInset, dp(if (compactButton) 15 else 12), vInset)
        }
        button.setTextColor(if (filtered) style.accent else style.ink)
    }
    private var compactButton = false
    init {
        refresh()
        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { preferenceSync.attach() }
            override fun onViewDetachedFromWindow(v: View) { preferenceSync.detach() }
        })
        if (button.isAttachedToWindow) preferenceSync.attach()
    }

    fun setCompactButton(compact: Boolean) {
        if (compactButton == compact) return
        compactButton = compact
        button.gravity = if (compact) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
        button.setPadding(dp(if (compact) 15 else 14), dp(6), dp(if (compact) 15 else 14), dp(6))
        button.compoundDrawablePadding = dp(if (compact) 0 else 6)
        refresh()
    }

    private var lastAvailableCount = selectableLiveMetrics.size
    private fun refresh() {
        val available = chart.availableSelectableMetrics
        lastAvailableCount = available.size
        val visibleCount = chart.effectiveVisibleMetrics.count { it in available }
        val label = if (available.size == selectableLiveMetrics.size) {
            context.getString(R.string.chart_series_count, visibleCount)
        } else {
            context.getString(R.string.chart_series_count_dynamic, visibleCount, available.size)
        }
        button.text = if (compactButton) "" else label
        button.contentDescription = label
        updateButtonSurface(visibleCount < available.size)
    }
    fun refreshReadings() {
        val availableChanged = chart.availableSelectableMetrics.size != lastAvailableCount
        preferenceSync.sync(forceNotify = availableChanged)
        readings.forEach { (metric, view) ->
            val value = chart.metricReadout(metric)
            view.text = value
            checks[metric]?.let { it.contentDescription = "${it.text}: $value" }
        }
    }
    fun close() { dismiss?.invoke(); dismiss = null; readings.clear(); checks.clear() }
    private fun show() {
        close()
        val landscape = context.resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT
        val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        fun panelBackground() = GradientDrawable().apply {
            setColor(if (landscape && dark) android.graphics.Color.parseColor("#243233") else style.surface)
            cornerRadius = dp(if (landscape) 12 else 16).toFloat()
            if (landscape) setStroke(dp(1).coerceAtLeast(1), android.graphics.Color.parseColor(
                if (dark) "#6A8380" else "#A7B8B5"))
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = panelBackground()
        }
        val heading = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(TextView(context).apply {
            text = context.getString(R.string.chart_series_title)
            setTextColor(style.ink); textSize = 16f; typeface = TaskTypography.face(context, 500)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (!landscape || secure) heading.addView(Button(context).apply {
            text = "×"; contentDescription = context.getString(R.string.chart_series_close)
            style.button(this); minimumWidth = dp(48); minimumHeight = dp(48)
            setOnClickListener { close() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        panel.addView(heading, LinearLayout.LayoutParams(-1, if (landscape && !secure) dp(36) else -2))
        chart.availableSelectableMetrics.forEach { metric ->
            val check = CheckBox(context).apply {
                tag = "product/extraction/series-${metric.name.lowercase()}"
                val name = context.getString(when (metric) {
                    ChartMetric.PRESSURE -> R.string.task_chart_pressure
                    ChartMetric.WATER -> R.string.task_chart_water
                    ChartMetric.WATER_FLOW -> R.string.task_chart_water_flow
                    ChartMetric.FLOW -> R.string.task_chart_flow
                    ChartMetric.TEMPERATURE -> R.string.task_chart_temperature
                    ChartMetric.YIELD -> R.string.chart_series_yield
                    ChartMetric.WEIGHT -> R.string.task_chart_weight
                    ChartMetric.LEVER_OPENING -> R.string.chart_series_lever_opening
                })
                text = name
                setTextColor(style.ink); textSize = 15f
                setCompoundDrawablesRelative(CurveMark(metric).apply { setBounds(0, 0, dp(24), dp(16)) }, null, null, null)
                compoundDrawablePadding = dp(8)
                typeface = TaskTypography.face(context, 400)
                buttonTintList = ColorStateList.valueOf(style.accent)
                minHeight = dp(48)
                isChecked = metric in chart.effectiveVisibleMetrics
                setOnClickListener {
                    if (!chart.toggleMetric(metric)) announceForAccessibility(context.getString(R.string.chart_series_keep_one))
                    isChecked = metric in chart.effectiveVisibleMetrics
                    preferenceSync.sync(forceNotify = true)
                }
            }
            checks[metric] = check
            val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(check, LinearLayout.LayoutParams(0, -2, 1f))
            val reading = TextView(context).apply {
                setTextColor(style.ink); textSize = 13f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setPadding(dp(6), 0, 0, 0)
            }
            readings[metric] = reading
            row.addView(reading, LinearLayout.LayoutParams(-2, -2))
            row.setOnClickListener { check.performClick() }
            panel.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        panel.addView(View(context).apply { setBackgroundColor(style.border) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(8); bottomMargin = dp(4) })
        panel.addView(TextView(context).apply {
            text = context.getString(R.string.chart_series_hint_compact)
            contentDescription = context.getString(R.string.chart_series_hint)
            setTextColor(style.muted); textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        })
        refreshReadings()
        val scroll = ScrollView(context).apply { addView(panel) }
        // Use the actual app window, not the physical screen: freeform can be much smaller.
        val availableWidth = chart.rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val availableHeight = chart.rootView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        fun panelHeight(width: Int, budget: Int): Int {
            scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            return scroll.measuredHeight.coerceAtMost(budget.coerceAtLeast(dp(48)))
        }
        if (!landscape || secure) {
            val dialog = Dialog(context).apply { setContentView(scroll); setCanceledOnTouchOutside(true) }
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setGravity(Gravity.BOTTOM)
                if (secure) addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            }
            dialog.setOnDismissListener { readings.clear(); checks.clear(); dismiss = null }
            dialog.show()
            val width = if (landscape) minOf(availableWidth, dp(480)) else availableWidth
            dialog.window?.setLayout(if (landscape) width else -1, panelHeight(width, (availableHeight * .6f).toInt()))
            dismiss = { dialog.dismiss() }
        } else {
            val width = dp(288).coerceAtMost(availableWidth - dp(16)).coerceAtLeast(dp(48))
            val popup = PopupWindow(scroll, width, panelHeight(width, availableHeight - dp(64)), true).apply {
                setBackgroundDrawable(panelBackground())
                elevation = dp(12).toFloat(); isOutsideTouchable = true
            }
            popup.setOnDismissListener { readings.clear(); checks.clear(); dismiss = null }
            popup.showAsDropDown(button, button.width - width, dp(6))
            dismiss = { popup.dismiss() }
        }
    }
    private inner class CurveMark(private val metric: ChartMetric?) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat(); strokeCap = android.graphics.Paint.Cap.ROUND
            color = metric?.let { visual.liveMetric(it) } ?: this@ChartSeriesSelector.style.accent
        }
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            paint.pathEffect = null
            if (metric != null) {
                paint.style = android.graphics.Paint.Style.FILL
                canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), dp(4).toFloat(), paint)
                paint.style = android.graphics.Paint.Style.STROKE
            } else {
                val path = android.graphics.Path().apply {
                    moveTo(b.left.toFloat(), b.bottom - b.height() * .2f)
                    cubicTo(b.left + b.width() * .3f, b.bottom - b.height() * .2f,
                        b.left + b.width() * .28f, b.top + b.height() * .15f,
                        b.left + b.width() * .5f, b.top + b.height() * .2f)
                    cubicTo(b.left + b.width() * .7f, b.top + b.height() * .2f,
                        b.left + b.width() * .7f, b.top + b.height() * .65f,
                        b.right.toFloat(), b.top + b.height() * .65f)
                }
                canvas.drawPath(path, paint)
            }
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Drawable contract") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

}
