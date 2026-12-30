package io.openhoyi.mobile

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

/** Policy for collapsing the phone-portrait extraction action dock when pure manual lever leaves it empty. */
internal object ExtractionActionDockPolicy {
    fun shouldCollapseFooter(
        isPhone: Boolean,
        portrait: Boolean,
        pureManualLeverActive: Boolean,
        scaleReadoutVisible: Boolean,
        actionButtonsVisible: Boolean,
    ): Boolean =
        isPhone && portrait && pureManualLeverActive && !scaleReadoutVisible && !actionButtonsVisible
}

/** The fixed shot action belongs to the supporting column, not the chart's height budget. */
internal class TaskExtractionWorkspace(context: Context, private val visual: ExtractionHistoryVisualStyle? = null) : LinearLayout(context) {
    private val portraitChart=visual!=null && resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT
    private val chartScroll=ScrollView(context).apply {tag="product/extraction/page-scroll";isFillViewport=false}
    val primaryBody = LinearLayout(context).apply { orientation = VERTICAL }
    val secondaryBody = LinearLayout(context).apply { orientation = VERTICAL }
    private val tools = ScrollView(context).apply { tag = if (visual != null) "product/extraction/support-scroll" else null; addView(secondaryBody) }
    private val supporting = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(tools, LayoutParams(-1, 0, 1f))
    }
    private var footer: View? = null
    private var presetDock: View? = null
    private var minimumChartHeight: ((Int) -> Int)? = null
    var presetDockRequested: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }
    var onPrimarySpaceAvailable: ((width: Int, height: Int) -> Int)? = null

    init {
        tag = "task-workspace"
        if (visual != null) {
            primaryBody.tag = "product/extraction/main"
            secondaryBody.tag = "product/extraction/support"
            clipChildren = false
            clipToPadding = false
        }
        if(portraitChart) {
            primaryBody.setPadding(0,0,0,(8*resources.displayMetrics.density).toInt())
            chartScroll.addView(primaryBody,android.widget.FrameLayout.LayoutParams(-1,-2))
            addView(chartScroll,LayoutParams(-1,0,1f))
        } else addView(primaryBody)
        addView(supporting)
    }
    fun setFooter(view: View) {
        check(footer == null)
        footer = view
        supporting.addView(view, LayoutParams(-1, -2).apply {
            if (visual?.palette?.studio == true) topMargin = visual.palette.dp(4)
        })
    }
    fun setPresetDock(view: View, minimumChartHeight: (Int) -> Int) {
        check(visual != null && presetDock == null)
        presetDock = view
        this.minimumChartHeight = minimumChartHeight
        view.visibility = View.GONE
        val gap = ((if (portraitChart) 8 else 10) * resources.displayMetrics.density).toInt()
        addView(view, LayoutParams(-1, -2).apply { topMargin = gap })
    }

    private fun measurePresetDock(width: Int, chartBudget: Int): Int {
        val dock = presetDock ?: return 0
        if (!presetDockRequested || width <= 0) {
            dock.visibility = View.GONE
            return 0
        }
        val minimum = minimumChartHeight?.invoke(width) ?: return 0
        if (chartBudget <= minimum) {
            dock.visibility = View.GONE
            return 0
        }
        // Budget the grid and its top gap outside the original action footer.
        // If it does not fit, the page keeps the entire original height.
        dock.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val margins = dock.layoutParams as? MarginLayoutParams
        val verticalMargins = (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0)
        val totalHeight = dock.measuredHeight + verticalMargins
        val fits = dock.measuredHeight > 0 && totalHeight <= chartBudget - minimum
        dock.visibility = if (fits) View.VISIBLE else View.GONE
        return if (fits) totalHeight else 0
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val width = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val height = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        // The live four-metric chart needs the entire time-axis width. Supporting tools scroll below it.
        val wide = visual == null && TaskLayoutPolicy.decide(resources.configuration.screenWidthDp.coerceAtLeast(1),
            (height / density).toInt()).twoPaneAllowed && width >= dp(624)
        val supportWidth = if (wide) (width * .30f).toInt().coerceIn(dp(280), dp(320)) else width
        val footerVisible = footer != null && footer?.visibility != View.GONE
        val footerHeight = if (footerVisible) {
            footer!!.measure(MeasureSpec.makeMeasureSpec(supportWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val footerMargins = (footer?.layoutParams as? MarginLayoutParams)?.let { it.topMargin + it.bottomMargin } ?: 0
            footer!!.measuredHeight + footerMargins
        } else 0
        val primaryWidth = if (wide) (width - supportWidth - dp(24)).coerceAtLeast(0) else width
        val freeHeight = (height - if (wide) 0 else footerHeight).coerceAtLeast(0)
        if(portraitChart) {
            tools.visibility=View.GONE
            orientation=VERTICAL
            // Budget the actual legend and padding before sizing the plot. Otherwise the
            // portrait aspect request can push its time axis beneath the fixed action dock.
            var supportingPrimaryHeight = primaryBody.paddingTop + primaryBody.paddingBottom
            for (index in 1 until primaryBody.childCount) {
                val child = primaryBody.getChildAt(index)
                if (child.visibility == View.GONE) continue
                child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                val margins = child.layoutParams as? MarginLayoutParams
                supportingPrimaryHeight += child.measuredHeight + (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0)
            }
            val availableChartHeight = (freeHeight - supportingPrimaryHeight).coerceAtLeast(0)
            val dockHeight = measurePresetDock(width, availableChartHeight)
            val chartHeight=onPrimarySpaceAvailable?.invoke(width, availableChartHeight - dockHeight) ?: dp(320)
            primaryBody.getChildAt(0)?.let {chart ->
                val params=chart.layoutParams as LayoutParams
                if(params.height!=chartHeight || params.weight!=0f) chart.layoutParams=LayoutParams(-1,chartHeight)
            }
            // Scroll viewport excludes the CTA and parent bottom navigation; neither overlays content.
            supporting.visibility = if (footerVisible) View.VISIBLE else View.GONE
            supporting.gravity=android.view.Gravity.BOTTOM
            if(supporting.layoutParams.width!=-1 || supporting.layoutParams.height!=footerHeight || (supporting.layoutParams as LayoutParams).weight!=0f)
                supporting.layoutParams=LayoutParams(-1,footerHeight)
            super.onMeasure(widthMeasureSpec,heightMeasureSpec)
            return
        }
        supporting.visibility = View.VISIBLE
        val toolsMinimum = if (visual != null || wide) 0 else minOf(dp(48), freeHeight)
        val dockHeight = measurePresetDock(primaryWidth, freeHeight - toolsMinimum)
        val primaryRequired = onPrimarySpaceAvailable?.invoke(primaryWidth, freeHeight - toolsMinimum - dockHeight) ?: 0
        val toolsHeight = if (visual != null) 0 else
            minOf(dp(160), freeHeight / 3, (freeHeight - primaryRequired).coerceAtLeast(0)).coerceAtLeast(toolsMinimum)
        // The visual chart exposes these actions through its fixed tools button.
        // A zero-height legacy tools viewport is unused, not a visible scroll area.
        tools.visibility = if (if (wide) height > footerHeight else toolsHeight > 0) View.VISIBLE else View.GONE
        orientation = if (wide) HORIZONTAL else VERTICAL
        fun arrange(view: View, wanted: LayoutParams) {
            val current = view.layoutParams as LayoutParams
            if (current.width != wanted.width || current.height != wanted.height || current.weight != wanted.weight ||
                current.marginStart != wanted.marginStart) view.layoutParams = wanted
        }
        arrange(primaryBody, if (wide) LayoutParams(0, -1, 1f) else LayoutParams(-1, 0, 1f))
        supporting.gravity=android.view.Gravity.TOP
        arrange(supporting, if (wide) LayoutParams(supportWidth, -1).apply { marginStart = dp(24) }
            else LayoutParams(-1, toolsHeight + footerHeight))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
