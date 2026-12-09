package io.openhoyi.mobile

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Compact live recipe card displayed inside an [AppDialog] when tapping the fused chart rail or curve title. */
internal class LiveRecipeSheetView(
    context: Context,
    private val visual: ExtractionHistoryVisualStyle,
) : LinearLayout(context) {
    private val style = visual.palette
    private fun dp(value: Int) = style.dp(value)
    private var lastRendered: LiveChartStageOverlay? = null

    init {
        orientation = VERTICAL
        tag = "product/extraction/live-recipe-sheet"
        setPadding(0, dp(2), 0, dp(4))
    }

    fun present(overlay: LiveChartStageOverlay) {
        if (lastRendered == overlay) return
        lastRendered = overlay
        removeAllViews()

        // Summary header pills (mode / temp / water / target / bean)
        val summaryItems = buildList {
            add(context.getString(R.string.live_recipe_sheet_mode) to overlay.modeSummary)
            overlay.temperatureSummary?.let { add(context.getString(R.string.live_recipe_sheet_temp) to it) }
            overlay.waterSummary?.let { add(context.getString(R.string.live_recipe_sheet_water) to it) }
            overlay.targetWeightSummary?.let { add(context.getString(R.string.live_recipe_sheet_target) to it) }
            overlay.beanSummary?.takeIf { it.isNotBlank() }?.let { add(context.getString(R.string.live_recipe_sheet_bean) to it) }
        }

        val grid = LinearLayout(context).apply { orientation = VERTICAL }
        summaryItems.chunked(2).forEachIndexed { rowIdx, pair ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                isBaselineAligned = false
            }
            pair.forEachIndexed { colIdx, (k, v) ->
                val tile = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        setColor(style.page)
                        setStroke(dp(1).coerceAtLeast(1), style.border)
                        cornerRadius = dp(10).toFloat()
                    }
                }
                tile.addView(style.text(k, TaskProductVisualStyle.Type(11, 400, 15), secondary = true))
                tile.addView(style.text(v, TaskProductVisualStyle.Type(14, 550, 19)).apply {
                    setPadding(0, dp(2), 0, 0)
                })
                row.addView(tile, LayoutParams(0, -2, 1f).apply {
                    if (colIdx == 0 && pair.size > 1) marginEnd = dp(6)
                })
            }
            grid.addView(row, LayoutParams(-1, -2).apply {
                if (rowIdx > 0) topMargin = dp(6)
            })
        }
        addView(grid, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Stage table with live active stage highlighting
        if (overlay.detailRows.isNotEmpty()) {
            val table = LinearLayout(context).apply { orientation = VERTICAL }
            overlay.detailRows.forEachIndexed { idx, rowData ->
                val row = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    val (bgColor, strokeColor, textAlpha) = when (rowData.state) {
                        LiveChartStageOverlay.RowState.ACTIVE ->
                            Triple(style.selected, style.primary, 1f)
                        LiveChartStageOverlay.RowState.BLOOM_ACTIVE ->
                            Triple(visual.warningSurface, visual.warningBorder, 1f)
                        LiveChartStageOverlay.RowState.DONE ->
                            Triple(style.page, style.border, 0.68f)
                        LiveChartStageOverlay.RowState.FUTURE ->
                            Triple(style.page, style.border, 0.92f)
                    }
                    alpha = textAlpha
                    background = GradientDrawable().apply {
                        setColor(bgColor)
                        setStroke(dp(1).coerceAtLeast(1), strokeColor)
                        cornerRadius = dp(9).toFloat()
                    }
                }
                val isBold = rowData.state == LiveChartStageOverlay.RowState.ACTIVE ||
                    rowData.state == LiveChartStageOverlay.RowState.BLOOM_ACTIVE
                val labelView = style.text(
                    rowData.label,
                    TaskProductVisualStyle.Type(13, if (isBold) 550 else 500, 18),
                ).apply {
                    if (rowData.state == LiveChartStageOverlay.RowState.BLOOM_ACTIVE) setTextColor(visual.warningInk)
                }
                val targetView = style.text(
                    rowData.target,
                    TaskProductVisualStyle.Type(13, if (isBold) 550 else 500, 18),
                ).apply {
                    fontFeatureSettings = "tnum"
                }
                val condView = style.text(
                    rowData.condition,
                    TaskProductVisualStyle.Type(12, 400, 17),
                    secondary = rowData.state != LiveChartStageOverlay.RowState.BLOOM_ACTIVE,
                ).apply {
                    gravity = Gravity.END
                    fontFeatureSettings = "tnum"
                    if (rowData.state == LiveChartStageOverlay.RowState.BLOOM_ACTIVE) setTextColor(visual.warningInk)
                }
                row.addView(labelView, LayoutParams(dp(58), -2))
                row.addView(targetView, LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
                row.addView(condView, LayoutParams(-2, -2).apply { marginStart = dp(8) })
                table.addView(row, LayoutParams(-1, -2).apply {
                    if (idx > 0) topMargin = dp(5)
                })
            }
            addView(table, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        // Optional recipe advice
        overlay.advice?.takeIf { it.isNotBlank() }?.let { tip ->
            val tipView = style.text(tip, TaskProductVisualStyle.Type(12, 400, 18), secondary = true).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(style.page)
                    cornerRadius = dp(8).toFloat()
                }
            }
            addView(tipView, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        // Truth boundary note
        overlay.honestyNote?.takeIf { it.isNotBlank() }?.let { note ->
            addView(View(context).apply { setBackgroundColor(style.border) },
                LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(6) })
            addView(
                style.text(note, TaskProductVisualStyle.Type(11, 400, 16), secondary = true),
                LayoutParams(-1, -2),
            )
        }
    }
}
