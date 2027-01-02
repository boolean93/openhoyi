package io.openhoyi.mobile

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Studio-styled instant live Filter & Sort sheet (20dp corner radius, 1dp border, NO confirm button).
 * Every tap updates [CurveFragment] immediately behind the sheet and updates the live hit counter.
 */
internal object CurveLibraryFilterSheet {
    /** Simple horizontal wrapping flow layout for filter chips. */
    internal class ChipFlowLayout(
        context: Context,
        private val hGapPx: Int,
        private val vGapPx: Int,
    ) : ViewGroup(context) {
        private val positions = mutableListOf<android.graphics.Rect>()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val maxLine = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else available.coerceAtLeast(0)
            positions.clear()
            var x = 0
            var y = 0
            var rowH = 0
            var usedW = 0
            val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val atMostW = if (maxLine == Int.MAX_VALUE) free else MeasureSpec.makeMeasureSpec(maxLine, MeasureSpec.AT_MOST)
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) {
                    positions += android.graphics.Rect()
                    continue
                }
                child.measure(atMostW, free)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > 0 && x + hGapPx + cw > maxLine) {
                    y += rowH + vGapPx
                    x = 0
                    rowH = 0
                }
                val startX = if (x == 0) 0 else x + hGapPx
                positions += android.graphics.Rect(paddingLeft + startX, paddingTop + y, paddingLeft + startX + cw, paddingTop + y + ch)
                x = startX + cw
                usedW = maxOf(usedW, x)
                rowH = maxOf(rowH, ch)
            }
            val totalW = resolveSize(usedW + paddingLeft + paddingRight, widthMeasureSpec)
            val totalH = resolveSize(y + rowH + paddingTop + paddingBottom, heightMeasureSpec)
            setMeasuredDimension(totalW, totalH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
            val w = r - l
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val rect = positions.getOrNull(i) ?: continue
                if (rtl) {
                    child.layout(w - rect.right, rect.top, w - rect.left, rect.bottom)
                } else {
                    child.layout(rect.left, rect.top, rect.right, rect.bottom)
                }
            }
        }
    }

    fun show(
        activity: ThemedActivity,
        initialState: CurveLibraryFilterState,
        hitCountProvider: (CurveLibraryFilterState) -> Int,
        onStateChanged: (CurveLibraryFilterState) -> Unit,
    ): AlertDialog {
        val style = TaskProductVisualStyle(activity)
        var current = initialState

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "product/curve-library/filter-sheet"
            background = GradientDrawable().apply {
                setColor(style.surface)
                cornerRadius = style.dp(if (style.studio) 20 else 16).toFloat()
                if (style.studio) setStroke(style.dp(1).coerceAtLeast(1), style.border)
            }
            setPadding(style.dp(18), style.dp(10), style.dp(18), style.dp(14))
        }

        // Top drag handle bar
        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(style.border)
                cornerRadius = style.dp(99).toFloat()
            }
        }
        shell.addView(
            handle,
            LinearLayout.LayoutParams(style.dp(36), style.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = style.dp(10)
            },
        )

        // Header row: title + live hit counter on left; Reset + Close (×) on right
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleText = style.text(
            activity.getString(R.string.curve_filter_sheet_title),
            TaskProductVisualStyle.section,
            "product/curve-library/filter-sheet/title",
        )
        val liveHitRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val liveDot = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(style.primary)
            }
        }
        val liveHitsText = style.text(
            "",
            TaskProductVisualStyle.Type(12, 500, 18),
            "product/curve-library/filter-sheet/hits",
            secondary = true,
        ).apply {
            fontFeatureSettings = "tnum"
        }
        liveHitRow.addView(liveDot, LinearLayout.LayoutParams(style.dp(6), style.dp(6)).apply { marginEnd = style.dp(6) })
        liveHitRow.addView(liveHitsText, LinearLayout.LayoutParams(-2, -2))
        titleCol.addView(titleText, LinearLayout.LayoutParams(-1, -2))
        titleCol.addView(liveHitRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        lateinit var dialog: AlertDialog

        val resetBtn = style.text(
            activity.getString(R.string.curve_filter_reset),
            TaskProductVisualStyle.Type(13, 500, 18),
            "product/curve-library/filter-sheet/reset",
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minimumWidth = style.dp(48)
            setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
            OpticalTextCentering.refineExistingPillPadding(this)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(style.selected), null, style.shape(Color.WHITE, radius = 999))
        }
        header.addView(resetBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(4) })

        val closeBtn = TextView(activity).apply {
            tag = "product/curve-library/filter-sheet/close"
            contentDescription = activity.getString(R.string.curve_filter_close_desc)
            gravity = Gravity.CENTER
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            minWidth = style.dp(48)
            minimumWidth = style.dp(48)
            isClickable = true
            isFocusable = true
            setPadding(style.dp(14), style.dp(14), style.dp(14), style.dp(14))
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                HomeVisualIcon.drawable(activity, "close", style.muted, strokeDp = 1.8f, sizeDp = 18),
                null, null, null,
            )
            background = RippleDrawable(ColorStateList.valueOf(style.selected), null, style.shape(Color.WHITE, radius = 999))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        shell.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })

        val sectionsCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        fun styleChip(chip: TextView, selected: Boolean) {
            chip.isSelected = selected
            if (style.studio) {
                chip.setTextColor(if (selected) style.onPrimary else style.ink)
                val fill = if (selected) style.primary else Color.TRANSPARENT
                val shape = GradientDrawable().apply {
                    cornerRadius = style.dp(999).toFloat()
                    setColor(fill)
                    setStroke(style.dp(1).coerceAtLeast(1), if (selected) style.primary else style.border)
                }
                chip.background = RippleDrawable(
                    ColorStateList.valueOf(style.selected),
                    shape,
                    style.shape(Color.WHITE, radius = 999),
                )
            } else {
                chip.setTextColor(if (selected) style.accent else style.ink)
                chip.background = style.shape(if (selected) style.selected else style.surface, outline = true, radius = 10)
            }
        }

        fun makeChip(label: String, tagName: String, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            tag = tagName
            style.apply(this, TaskProductVisualStyle.Type(13, 500, 18))
            gravity = Gravity.CENTER
            setSingleLine(true)
            minHeight = style.dp(38)
            minimumHeight = style.dp(38)
            minWidth = style.dp(48)
            minimumWidth = style.dp(48)
            setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
            OpticalTextCentering.refineExistingPillPadding(this)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        fun addSectionHeader(title: String, hint: String): TextView {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val left = style.text(title, TaskProductVisualStyle.Type(12, 500, 18), secondary = true)
            val right = style.text(hint, TaskProductVisualStyle.Type(11, 400, 16), secondary = true)
            row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(right, LinearLayout.LayoutParams(-2, -2))
            sectionsCol.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(10)
                bottomMargin = style.dp(6)
            })
            return right
        }

        val sourceChips = linkedMapOf<CurveSourceFilter, TextView>()
        val typeChips = linkedMapOf<CurveTypeFilter, TextView>()
        val roastChips = linkedMapOf<CurveRoastFilter, TextView>()
        val sortChips = linkedMapOf<CurveSortMode, TextView>()

        lateinit var refreshUi: () -> Unit

        fun applyNext(next: CurveLibraryFilterState) {
            if (next == current) return
            current = next
            onStateChanged(current)
            refreshUi()
        }

        // 1. Source
        addSectionHeader(
            activity.getString(R.string.curve_filter_section_source),
            activity.getString(R.string.curve_filter_hint_single),
        )
        val sourceFlow = ChipFlowLayout(activity, style.dp(8), style.dp(8))
        listOf(
            CurveSourceFilter.ALL to R.string.curve_filter_source_all,
            CurveSourceFilter.CUSTOM to R.string.curve_filter_source_custom,
            CurveSourceFilter.BUILTIN to R.string.curve_filter_source_builtin,
        ).forEach { (src, res) ->
            val chip = makeChip(activity.getString(res), "product/curve-library/filter-sheet/source/${src.name}") {
                applyNext(current.withSource(src))
            }
            sourceChips[src] = chip
            sourceFlow.addView(chip)
        }
        sectionsCol.addView(sourceFlow, LinearLayout.LayoutParams(-1, -2))

        // 2. Curve type
        addSectionHeader(
            activity.getString(R.string.curve_filter_section_type),
            activity.getString(R.string.curve_filter_hint_single),
        )
        val typeFlow = ChipFlowLayout(activity, style.dp(8), style.dp(8))
        listOf(
            CurveTypeFilter.ALL to R.string.curve_filter_type_all,
            CurveTypeFilter.CLASSIC to R.string.curve_filter_type_classic,
            CurveTypeFilter.ADVANCED to R.string.curve_filter_type_advanced,
            CurveTypeFilter.SEQUENCE to R.string.curve_filter_type_sequence,
        ).forEach { (typ, res) ->
            val chip = makeChip(activity.getString(res), "product/curve-library/filter-sheet/type/${typ.name}") {
                applyNext(current.withType(typ))
            }
            typeChips[typ] = chip
            typeFlow.addView(chip)
        }
        sectionsCol.addView(typeFlow, LinearLayout.LayoutParams(-1, -2))

        // 3. Roast style (multi-select)
        addSectionHeader(
            activity.getString(R.string.curve_filter_section_roast),
            activity.getString(R.string.curve_filter_hint_multi),
        )
        val roastFlow = ChipFlowLayout(activity, style.dp(8), style.dp(8))
        CurveRoastFilter.displayOrder.forEach { roast ->
            val chip = makeChip(roast.label(activity), "product/curve-library/filter-sheet/roast/${roast.name}") {
                applyNext(current.toggleRoast(roast))
            }
            roastChips[roast] = chip
            roastFlow.addView(chip)
        }
        sectionsCol.addView(roastFlow, LinearLayout.LayoutParams(-1, -2))

        // 4. Sort mode
        val sortHint = addSectionHeader(
            activity.getString(R.string.curve_filter_section_sort),
            activity.getString(
                if (current.inGroup) R.string.curve_filter_hint_group_manual
                else R.string.curve_filter_hint_unbrewed_custom_first,
            ),
        )
        val sortFlow = ChipFlowLayout(activity, style.dp(8), style.dp(8))
        val sortOptions = buildList {
            if (current.inGroup) add(CurveSortMode.MANUAL to R.string.curve_sort_manual)
            add(CurveSortMode.RECENT to R.string.curve_sort_recent)
            add(CurveSortMode.MOST_USED to R.string.curve_sort_most_used)
            add(CurveSortMode.NAME to R.string.curve_sort_name)
        }
        sortOptions.forEach { (mode, res) ->
            val chip = makeChip(activity.getString(res), "product/curve-library/filter-sheet/sort/${mode.name}") {
                applyNext(current.withSort(mode))
            }
            sortChips[mode] = chip
            sortFlow.addView(chip)
        }
        sectionsCol.addView(sortFlow, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(sectionsCol, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Instant footer hint (NO confirm button!)
        val footerHint = style.text(
            activity.getString(R.string.curve_filter_instant_footer),
            TaskProductVisualStyle.Type(11, 400, 16),
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, style.dp(12), 0, style.dp(2))
        }
        shell.addView(footerHint, LinearLayout.LayoutParams(-1, -2))

        refreshUi = {
            sourceChips.forEach { (src, chip) -> styleChip(chip, current.source == src) }
            typeChips.forEach { (typ, chip) -> styleChip(chip, current.type == typ) }
            roastChips.forEach { (rst, chip) -> styleChip(chip, rst in current.roasts) }
            sortChips.forEach { (srt, chip) -> styleChip(chip, current.effectiveSort == srt) }
            sortHint.setText(
                if (current.inGroup) R.string.curve_filter_hint_group_manual
                else R.string.curve_filter_hint_unbrewed_custom_first,
            )
            resetBtn.visibility = if (current.hasAnyFilter) View.VISIBLE else View.GONE
            liveHitsText.text = activity.getString(R.string.curve_filter_live_hits, hitCountProvider(current))
        }
        resetBtn.setOnClickListener { applyNext(current.resetFiltersKeepingGroup()) }
        refreshUi()

        dialog = AlertDialog.Builder(activity).setView(shell).create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnShowListener {
            AppDialog.size(dialog, activity, style, maxWidthDp = 500)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val isCompact = activity.resources.configuration.screenWidthDp < 600
                if (isCompact) {
                    setGravity(Gravity.BOTTOM)
                }
            }
        }
        dialog.show()
        if (activity is MainActivity) activity.trackDialog(dialog)
        return dialog
    }
}
