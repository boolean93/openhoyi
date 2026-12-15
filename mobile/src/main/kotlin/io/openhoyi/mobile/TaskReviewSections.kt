package io.openhoyi.mobile

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * Balanced two-pane review workspace:
 * - Wide landscape: Left 58% dedicated full-height extraction chart + 4 KPIs; Right 42% unified scrollable review form.
 * - Portrait: Single continuous scroll with chart card on top and unified review form below.
 */
internal class TaskReviewSections(
    private val activity: ThemedActivity,
    body: LinearLayout,
    labels: List<String>,
    selected: Int,
    private val style: TaskProductFormStyle,
    private val changed: (Int) -> Unit,
) {
    val portrait = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    private val pageScroll = ScrollView(activity).apply { tag = "product/form/review/page-scroll" }
    private var selectedIndex = selected.coerceIn(labels.indices)

    val chartHost = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        tag = "product/form/review/chart-host"
        if (style.visual.studio) {
            background = ScaleStudioChrome.cardBackground(style.visual, photo = false, compact = false)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            keepOwnBackdropTreatment()
        } else {
            background = style.visual.shape(style.visual.surface, true, 12)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            keepOwnBackdropTreatment()
        }
    }

    private val unifiedForm = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        if (style.visual.studio) {
            background = ScaleStudioChrome.cardBackground(style.visual, photo = false, compact = false)
            setPadding(dp(18), dp(14), dp(18), dp(16))
            keepOwnBackdropTreatment()
        } else {
            background = style.visual.shape(style.visual.surface, true, 12)
            setPadding(dp(16), dp(12), dp(16), dp(14))
            keepOwnBackdropTreatment()
        }
    }

    val doseHost = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        tag = "bean-full-field"
    }

    val lastGrindHost = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private var multilineFields = emptyList<EditText>()
    private val parameterScroll = ScrollView(activity).apply {
        tag = "product/form/review/parameter-scroll"
        isFillViewport = true
    }
    private val noteScroll = object : ScrollView(activity) {
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            post { fitEditors() }
        }
    }.apply {
        tag = "product/form/review/notes-scroll"
        addView(unifiedForm, ViewGroup.LayoutParams(-1, -2))
    }

    private val regions = object : LinearLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val density = resources.displayMetrics.density
            val split = TaskLayoutPolicy.decide(
                resources.configuration.screenWidthDp.coerceAtLeast(1),
                (height / density).toInt(),
                twoPaneMinimumHeightDp = 0,
            ).twoPaneAllowed && width >= dp(624)
            val nextOrientation = if (split) HORIZONTAL else VERTICAL
            if (orientation != nextOrientation || (split && (chartHost.layoutParams as LayoutParams).weight != 0.58f)) {
                orientation = nextOrientation
                if (split) {
                    chartHost.layoutParams = LayoutParams(0, -1, 0.58f)
                    noteScroll.layoutParams = LayoutParams(0, -1, 0.42f).apply {
                        marginStart = dp(if (style.visual.studio) 14 else 18)
                    }
                } else {
                    chartHost.layoutParams = LayoutParams(-1, dp(310))
                    noteScroll.layoutParams = LayoutParams(-1, 0, 1f).apply {
                        topMargin = dp(12)
                    }
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        addView(chartHost, LinearLayout.LayoutParams(0, -1, 0.58f))
        addView(noteScroll, LinearLayout.LayoutParams(0, -1, 0.42f).apply {
            marginStart = dp(if (style.visual.studio) 14 else 18)
        })
    }

    private val host = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        tag = "task-inline-form"
        body.addView(this, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    val panels = labels.indices.map {
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "bean-full-field"
            setPadding(0, 0, 0, 0)
        }
    }

    init {
        // Unified right-column form order:
        // 1. Bean selector + flavor (panels[0])
        // 2. Side-by-side Dose (doseHost) + Grind (panels[1]) + Last grind hint (lastGrindHost)
        // 3. Subtle hairline divider
        // 4. Quick flavor chips + Taste (panels[3])
        // 5. Next adjustment (panels[4])
        // 6. Collapsible Curve expectation (panels[2])
        unifiedForm.addView(panels[0], LinearLayout.LayoutParams(-1, -2))
        val doseGrindRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            addView(doseHost, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            addView(panels[1], LinearLayout.LayoutParams(0, -2, 1f))
        }
        unifiedForm.addView(doseGrindRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        unifiedForm.addView(lastGrindHost, LinearLayout.LayoutParams(-1, -2))
        val divider = View(activity).apply {
            setBackgroundColor(style.visual.border)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        unifiedForm.addView(divider, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(10); bottomMargin = dp(10)
        })
        unifiedForm.addView(panels[3], LinearLayout.LayoutParams(-1, -2))
        unifiedForm.addView(panels[4], LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        unifiedForm.addView(panels[2], LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        if (portrait) {
            regions.removeView(chartHost)
            regions.removeView(noteScroll)
            noteScroll.removeView(unifiedForm)
            val stack = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(chartHost, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
                addView(unifiedForm, LinearLayout.LayoutParams(-1, -2))
            }
            pageScroll.addView(stack, ViewGroup.LayoutParams(-1, -2))
            host.addView(pageScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            host.addView(regions, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }

    fun setWallpaperActive(photo: Boolean) {
        if (!style.visual.studio) return
        chartHost.background = ScaleStudioChrome.cardBackground(style.visual, photo = photo, compact = false)
        unifiedForm.background = ScaleStudioChrome.cardBackground(style.visual, photo = photo, compact = false)
    }

    private fun dp(value: Int) = HoyiUi.dp(activity, value)

    fun jumpTo(index: Int) {
        selectedIndex = index.coerceIn(panels.indices)
        changed(selectedIndex)
        val target = panels[selectedIndex]
        target.post {
            if (portrait) target.requestRectangleOnScreen(android.graphics.Rect(0, 0, target.width, target.height), false)
            else noteScroll.smoothScrollTo(0, target.top)
        }
    }

    fun fitMultiline(fields: List<EditText>) {
        multilineFields = fields
        (if (portrait) pageScroll else noteScroll).post { fitEditors() }
    }

    private fun fitEditors() {
        fun minimum(field: EditText) = style.twoLineMinimum(field)
        multilineFields.forEach { field ->
            val singleLineGrind = field.parent === panels[1]
            val targetH = if (singleLineGrind) dp(48) else maxOf(minimum(field), dp(if (portrait) 88 else 72))
            if (field.layoutParams.height != targetH) {
                field.layoutParams = (field.layoutParams as LinearLayout.LayoutParams).apply {
                    height = targetH
                    weight = 0f
                }
            }
        }
    }

    fun restore(state: Bundle?, fields: Map<String, EditText>) {
        if (state == null) return
        host.post {
            fields[state.getString("review-focus")]?.let { field ->
                field.requestFocus()
                field.setSelection(
                    state.getInt("review-start").coerceIn(0, field.length()),
                    state.getInt("review-end").coerceIn(0, field.length()),
                )
            }
            pageScroll.scrollTo(0, state.getInt("review-page-scroll", state.getInt("review-parameters-scroll")))
            parameterScroll.scrollTo(0, state.getInt("review-parameters-scroll"))
            noteScroll.scrollTo(0, state.getInt("review-notes-scroll"))
        }
    }

    fun save(state: Bundle, fields: Map<String, EditText>) {
        state.putInt("review-page-scroll", pageScroll.scrollY)
        state.putInt("review-parameters-scroll", parameterScroll.scrollY)
        state.putInt("review-notes-scroll", noteScroll.scrollY)
        fields.entries.firstOrNull { it.value.hasFocus() }?.let { (key, field) ->
            state.putString("review-focus", key)
            state.putInt("review-start", field.selectionStart)
            state.putInt("review-end", field.selectionEnd)
        }
    }
}
