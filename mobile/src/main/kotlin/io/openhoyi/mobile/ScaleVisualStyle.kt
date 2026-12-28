package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.openhoyi.session.DeviceState
import io.openhoyi.session.StandaloneTare
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Explicit M6 input. Public type only so ScaleOwner's protected optional argument stays source-compatible. */
class ScaleVisualStyle internal constructor(context: Context) {
    internal val palette = TaskProductVisualStyle(context)
    internal val largeReading = TaskProductVisualStyle.Type(64, 700, 96)
    internal val narrowReading = TaskProductVisualStyle.Type(48, 700, 72)
    internal val unit = TaskProductVisualStyle.Type(22, 400, 34)
    internal val studioLargeUnit = TaskProductVisualStyle.Type(26, 500, 36)
    internal val studioNarrowUnit = TaskProductVisualStyle.Type(22, 500, 32)
    internal val studioCardTitle = TaskProductVisualStyle.Type(16, 500, 24)
    internal val studioCaption = TaskProductVisualStyle.Type(13, 400, 19)
    internal val warning = ExtractionHistoryVisualStyle(context)
    internal fun page(activity: ThemedActivity, title: Int, subtitle: Int): LinearLayout =
        palette.page(activity, activity.getString(title), activity.getString(subtitle))
    internal fun fragmentPage(activity: ThemedActivity, title: Int, subtitle: Int): Pair<LinearLayout, LinearLayout> =
        palette.fragmentPage(activity, activity.getString(title), activity.getString(subtitle))
}

internal enum class ScaleStatusTone { LIVE, CAUTION, INACTIVE }

internal object ScaleStudioChrome {
    private fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    fun toneColor(style: TaskProductVisualStyle, tone: ScaleStatusTone): Int {
        val dark = isDark(style.context)
        return when (tone) {
            ScaleStatusTone.LIVE -> if (dark) 0xFF8CC2A0.toInt() else 0xFF2F8057.toInt()
            ScaleStatusTone.CAUTION -> if (dark) 0xFFE6B566.toInt() else 0xFFB86B14.toInt()
            ScaleStatusTone.INACTIVE -> style.muted
        }
    }

    fun cardBackground(
        style: TaskProductVisualStyle,
        photo: Boolean,
        compact: Boolean,
        stableSurface: Boolean = false,
    ): GradientDrawable {
        val dark = isDark(style.context)
        val radius = if (compact) 14 else 18
        if (!photo) return style.shape(style.surface, outline = true, radius = radius)
        val fillAlpha = when {
            stableSurface -> if (dark) 240 else 244
            else -> if (dark) 226 else 232
        }
        val strokeAlpha = if (dark) 188 else 204
        return GradientDrawable().apply {
            cornerRadius = style.dp(radius).toFloat()
            setColor(wallpaperTint(style.surface, fillAlpha))
            setStroke(style.dp(1), wallpaperTint(style.border, strokeAlpha))
        }
    }

    fun statusDotDrawable(style: TaskProductVisualStyle, tone: ScaleStatusTone, sizeDp: Int = 7): GradientDrawable {
        val px = style.dp(sizeDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(px, px)
            setBounds(0, 0, px, px)
            setColor(toneColor(style, tone))
        }
    }

    fun applyFreshnessBadge(view: TextView, style: TaskProductVisualStyle, tone: ScaleStatusTone) {
        val dark = isDark(style.context)
        val tint = toneColor(style, tone)
        val fill = when (tone) {
            ScaleStatusTone.LIVE -> wallpaperTint(tint, if (dark) 44 else 24)
            ScaleStatusTone.CAUTION -> wallpaperTint(tint, if (dark) 46 else 26)
            ScaleStatusTone.INACTIVE -> style.selected
        }
        val textColor = when (tone) {
            ScaleStatusTone.LIVE -> tint
            ScaleStatusTone.CAUTION -> tint
            ScaleStatusTone.INACTIVE -> style.muted
        }
        view.setTextColor(textColor)
        view.compoundDrawablePadding = style.dp(6)
        view.setCompoundDrawablesRelative(statusDotDrawable(style, tone, 6), null, null, null)
        view.setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
        view.background = GradientDrawable().apply {
            cornerRadius = style.dp(13).toFloat()
            setColor(fill)
        }
    }

    fun styleTareButton(button: Button, style: TaskProductVisualStyle, primary: Boolean, compact: Boolean) {
        style.apply(button, TaskProductVisualStyle.action)
        button.isAllCaps = false
        button.gravity = Gravity.CENTER
        val heightPx = style.dp(if (compact) 48 else 52)
        button.minHeight = heightPx
        button.minimumHeight = heightPx
        button.minimumWidth = style.dp(48)
        button.setPadding(style.dp(24), style.dp(8), style.dp(24), style.dp(8))
        button.elevation = 0f
        button.stateListAnimator = null
        button.backgroundTintList = null
        val radius = 26
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(style.onDisabled, if (primary) style.onPrimary else style.ink),
        ))
        fun enabledBackground(fill: Int, outline: Boolean) = RippleDrawable(
            ColorStateList.valueOf(if (primary) 0x33888888 else style.selected),
            style.shape(fill, outline = outline, radius = radius),
            style.shape(Color.WHITE, radius = radius),
        )
        val idleFill = if (primary) style.primary else style.selected
        button.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), style.shape(style.disabled, outline = true, radius = radius))
            addState(intArrayOf(android.R.attr.state_focused), enabledBackground(if (primary) style.primary else style.selected, true))
            addState(intArrayOf(), enabledBackground(idleFill, !primary))
        }
    }

    fun styleTimerToggle(button: Button, style: TaskProductVisualStyle, running: Boolean) {
        style.apply(button, TaskProductVisualStyle.action)
        button.isAllCaps = false
        button.gravity = Gravity.CENTER
        val heightPx = style.dp(48)
        button.minHeight = heightPx
        button.minimumHeight = heightPx
        button.minimumWidth = style.dp(48)
        button.setPadding(style.dp(14), style.dp(8), style.dp(14), style.dp(8))
        button.elevation = 0f
        button.stateListAnimator = null
        button.backgroundTintList = null
        val radius = 14
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(style.onDisabled, if (running) style.onPrimary else style.ink),
        ))
        val fill = if (running) style.primary else style.selected
        fun enabledBackground(color: Int, outline: Boolean) = RippleDrawable(
            ColorStateList.valueOf(if (running) 0x33888888 else style.border),
            style.shape(color, outline = outline, radius = radius),
            style.shape(Color.WHITE, radius = radius),
        )
        button.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), style.shape(style.disabled, radius = radius))
            addState(intArrayOf(android.R.attr.state_focused), enabledBackground(fill, true))
            addState(intArrayOf(), enabledBackground(fill, !running))
        }
    }

    fun styleTimerReset(button: Button, style: TaskProductVisualStyle) {
        style.apply(button, TaskProductVisualStyle.action)
        button.isAllCaps = false
        button.gravity = Gravity.CENTER
        val heightPx = style.dp(48)
        button.minHeight = heightPx
        button.minimumHeight = heightPx
        button.minimumWidth = style.dp(48)
        button.setPadding(style.dp(14), style.dp(8), style.dp(14), style.dp(8))
        button.elevation = 0f
        button.stateListAnimator = null
        button.backgroundTintList = null
        val radius = 14
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(style.onDisabled, style.ink),
        ))
        fun enabledBackground(fill: Int) = RippleDrawable(
            ColorStateList.valueOf(style.selected),
            style.shape(fill, outline = true, radius = radius),
            style.shape(Color.WHITE, radius = radius),
        )
        button.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), style.shape(style.disabled, radius = radius))
            addState(intArrayOf(android.R.attr.state_focused), enabledBackground(style.selected))
            addState(intArrayOf(), enabledBackground(Color.TRANSPARENT))
        }
    }

    fun styleDeviceActionRow(button: Button, style: TaskProductVisualStyle) {
        style.apply(button, TaskProductVisualStyle.action)
        button.isAllCaps = false
        button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        val heightPx = style.dp(48)
        button.minHeight = heightPx
        button.minimumHeight = heightPx
        button.minimumWidth = style.dp(48)
        button.setPaddingRelative(style.dp(2), style.dp(8), style.dp(2), style.dp(8))
        button.elevation = 0f
        button.stateListAnimator = null
        button.backgroundTintList = null
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(style.onDisabled, style.ink),
        ))
        val chevron = HomeVisualIcon.drawable(
            button.context,
            "chevron",
            style.muted,
            sizeDp = 18,
            currentTint = { if (button.isEnabled) style.muted else style.onDisabled },
        )
        button.compoundDrawablePadding = style.dp(8)
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, chevron, null)
        val radius = 10
        val ripple = RippleDrawable(
            ColorStateList.valueOf(style.selected),
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), style.shape(style.selected, outline = true, radius = radius))
                addState(intArrayOf(), style.shape(Color.TRANSPARENT, radius = radius))
            },
            style.shape(Color.WHITE, radius = radius),
        )
        button.background = ripple
    }
}

/** Connection and readout freshness are separate: a connected scale can have stale weight. */
internal fun presentScaleConnection(
    status: TextView,
    action: Button,
    state: DeviceState,
    secondaryHundredthsGram: Int?,
    indicatorDot: View? = null,
    style: TaskProductVisualStyle? = null,
    nonGramUnit: String? = null,
) {
    val connected = state == DeviceState.READY
    val context = status.context
    val connection = context.getString(if (connected) R.string.home_connected else DeviceStatusText.scaleResource(state, nonGramUnit))
    val detail = secondaryHundredthsGram?.let {
        context.getString(R.string.scale_secondary_value, String.format(Locale.getDefault(), "%.2f", it / 100.0))
    }
    val value = if (detail == null) connection else "$connection\n$detail"
    if (status.text.toString() != value) status.text = value
    val label = context.getString(if (connected || TaskShellDeviceStatus.connecting(state))
        R.string.scale_connection_manager else R.string.scale_connect)
    if (action.text.toString() != label) action.text = label
    if (indicatorDot != null && style != null) {
        val tone = when {
            connected -> ScaleStatusTone.LIVE
            TaskShellDeviceStatus.connecting(state) -> ScaleStatusTone.CAUTION
            else -> ScaleStatusTone.INACTIVE
        }
        if (indicatorDot.tag != tone) {
            indicatorDot.tag = tone
            indicatorDot.background = ScaleStudioChrome.statusDotDrawable(style, tone, 7)
        }
    }
}

private val renderedScaleTareBannerStyle = java.util.WeakHashMap<TextView, Int>()

internal fun TextView.presentScaleTareStatus(
    state: StandaloneTare.State?,
    unsupported: Boolean,
    disconnected: Boolean = false,
    stale: Boolean = false,
    style: TaskProductVisualStyle? = null,
    softwareTareMode: Boolean = false,
    softwareTareActive: Boolean = false,
    softwareTareUnverifiedUnit: Boolean = false,
) {
    val (resource, tone) = when (state) {
        StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO -> R.string.scale_tare_waiting to ScaleStatusTone.INACTIVE
        StandaloneTare.State.CONFIRMED -> R.string.scale_tare_confirmed to ScaleStatusTone.LIVE
        StandaloneTare.State.FAILED -> R.string.scale_tare_failed to ScaleStatusTone.CAUTION
        StandaloneTare.State.UNKNOWN -> R.string.scale_tare_unknown to ScaleStatusTone.CAUTION
        else -> when {
            disconnected -> R.string.scale_tare_disconnected_hint to ScaleStatusTone.INACTIVE
            stale -> R.string.scale_tare_stale_hint to ScaleStatusTone.CAUTION
            softwareTareMode && softwareTareActive -> R.string.scale_tare_software_active to ScaleStatusTone.LIVE
            softwareTareMode && softwareTareUnverifiedUnit -> R.string.scale_tare_software_unverified_hint to ScaleStatusTone.CAUTION
            softwareTareMode -> R.string.scale_tare_software_hint to ScaleStatusTone.INACTIVE
            unsupported -> R.string.scale_tare_unsupported to ScaleStatusTone.CAUTION
            else -> null to ScaleStatusTone.INACTIVE
        }
    }
    val value = resource?.let(context::getString).orEmpty()
    if (text.toString() != value) text = value
    val nextVisibility = if (resource == null) View.GONE else View.VISIBLE
    if (visibility != nextVisibility) visibility = nextVisibility
    if (style != null) {
        val textColor = when (tone) {
            ScaleStatusTone.LIVE -> ScaleStudioChrome.toneColor(style, ScaleStatusTone.LIVE)
            ScaleStatusTone.CAUTION -> ScaleStudioChrome.toneColor(style, ScaleStatusTone.CAUTION)
            ScaleStatusTone.INACTIVE -> style.muted
        }
        if (currentTextColor != textColor) setTextColor(textColor)
        if (style.studio) {
            val isBanner = resource != null && tone == ScaleStatusTone.CAUTION
            val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val styleKey = (if (isBanner) 1 else 0) or (if (dark) 2 else 0) or (tone.ordinal shl 2)
            if (renderedScaleTareBannerStyle[this] != styleKey) {
                renderedScaleTareBannerStyle[this] = styleKey
                if (isBanner) {
                    setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
                    background = GradientDrawable().apply {
                        cornerRadius = style.dp(10).toFloat()
                        setColor(wallpaperTint(textColor, if (dark) 44 else 24))
                        setStroke(style.dp(1), wallpaperTint(textColor, if (dark) 110 else 90))
                    }
                } else {
                    setPadding(0, 0, 0, 0)
                    background = null
                }
            }
        }
    }
}

/** The same two groups wrap under the plot: a row on wide portrait tablets, a stack otherwise. */
internal class ScaleSupportGroups(context: Context, private val style: TaskProductVisualStyle) : LinearLayout(context) {
    init { isBaselineAligned = false }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val gap = style.dp(if (style.studio) 14 else 24)
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd
        val twoColumns = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
            available >= 2 * style.dp(300) + gap
        orientation = if (twoColumns) HORIZONTAL else VERTICAL
        for (index in 0 until childCount) {
            val params = getChildAt(index).layoutParams as LayoutParams
            params.width = if (twoColumns) 0 else LayoutParams.MATCH_PARENT
            params.weight = if (twoColumns) 1f else 0f
            params.marginStart = if (twoColumns && index > 0) gap else 0
            params.topMargin = if (!twoColumns && index > 0) gap else 0
            params.resolveLayoutDirection(layoutDirection)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Same reading objects and baseline group; only an overflowing natural budget requests inline. */
internal class ScaleReadingLayout(context:Context,private val style:TaskProductVisualStyle,
    private val label:View,private val quantity:View,private val freshness:View):ViewGroup(context) {
    val productLayoutEvidence=JSONObject()
    private var requested=false
    private var inline=false
    private var studioHeaderRow=false
    private var contentHeight=0
    init {tag="product/scale/reading";addView(label);addView(quantity);addView(freshness)}
    override fun generateDefaultLayoutParams()=LayoutParams(-2,-2)
    private fun force(view:View) {
        view.forceLayout();if(view is ViewGroup)(0 until view.childCount).forEach {force(view.getChildAt(it))}
    }
    fun requestInline(value:Boolean) {if(requested!=value) {requested=value;force(this)}}
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
        val width=MeasureSpec.getSize(widthMeasureSpec)
        val available=(width-paddingLeft-paddingRight).coerceAtLeast(0)
        val free=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
        force(label);force(quantity);force(freshness)
        label.measure(free,free);quantity.measure(free,free);freshness.measure(free,free)
        val labelWidth=label.measuredWidth;val quantityWidth=quantity.measuredWidth;val freshnessWidth=freshness.measuredWidth
        val gap=style.dp(8)
        val fits=labelWidth.toLong()+gap+quantityWidth<=available.toLong()
        inline=requested && fits
        studioHeaderRow=style.studio && !inline && labelWidth.toLong()+style.dp(12)+freshnessWidth<=available.toLong()
        force(label);force(quantity);force(freshness)
        if (studioHeaderRow) {
            label.measure(MeasureSpec.makeMeasureSpec(labelWidth,MeasureSpec.EXACTLY),free)
            freshness.measure(MeasureSpec.makeMeasureSpec(freshnessWidth,MeasureSpec.EXACTLY),free)
            quantity.measure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),free)
            val headerHeight=maxOf(label.measuredHeight,freshness.measuredHeight)
            val stageGap=style.dp(12)
            contentHeight=headerHeight+stageGap+quantity.measuredHeight+style.dp(4)
        } else if (style.studio && !inline) {
            label.measure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),free)
            quantity.measure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),free)
            freshness.measure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),free)
            contentHeight=label.measuredHeight+style.dp(10)+quantity.measuredHeight+style.dp(10)+freshness.measuredHeight
        } else {
            label.measure(MeasureSpec.makeMeasureSpec(if(inline)labelWidth else available,MeasureSpec.EXACTLY),free)
            quantity.measure(MeasureSpec.makeMeasureSpec(if(inline)quantityWidth else available,MeasureSpec.EXACTLY),free)
            freshness.measure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),free)
            val rowHeight=if(inline)maxOf(label.measuredHeight,quantity.measuredHeight) else label.measuredHeight+gap+quantity.measuredHeight
            contentHeight=rowHeight+gap+freshness.measuredHeight
        }
        productLayoutEvidence.put("availableWidthPx",available).put("labelNaturalWidthPx",labelWidth)
            .put("quantityNaturalWidthPx",quantityWidth).put("inlineRequested",requested).put("inlineWidthFits",fits)
            .put("inlineSelected",inline).put("freshnessNaturalHeightPx",freshness.measuredHeight)
            .put("naturalHeightPx",contentHeight+paddingTop+paddingBottom)
        setMeasuredDimension(resolveSize(width,widthMeasureSpec),resolveSize(contentHeight+paddingTop+paddingBottom,heightMeasureSpec))
    }
    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
        val gap=style.dp(8)
        val innerWidth=(width-paddingLeft-paddingRight).coerceAtLeast(0)
        val innerHeight=(height-paddingTop-paddingBottom).coerceAtLeast(0)
        fun place(view:View,start:Int,y:Int) {
            val x=if(layoutDirection==LAYOUT_DIRECTION_RTL)width-paddingRight-start-view.measuredWidth else paddingLeft+start
            view.layout(x,y,x+view.measuredWidth,y+view.measuredHeight)
        }
        if (studioHeaderRow) {
            val headerHeight=maxOf(label.measuredHeight,freshness.measuredHeight)
            place(label,0,paddingTop+(headerHeight-label.measuredHeight)/2)
            place(freshness,(innerWidth-freshness.measuredWidth).coerceAtLeast(0),paddingTop+(headerHeight-freshness.measuredHeight)/2)
            val stageTop=paddingTop+headerHeight+style.dp(8)
            val stageHeight=(height-paddingBottom-stageTop).coerceAtLeast(quantity.measuredHeight)
            val quantityY=stageTop+((stageHeight-quantity.measuredHeight)/2).coerceAtLeast(0)
            place(quantity,0,quantityY)
        } else if (style.studio && !inline) {
            val topGap=style.dp(10)
            place(label,0,paddingTop)
            val remainingTop=paddingTop+label.measuredHeight+topGap
            val remainingBottom=height-paddingBottom-freshness.measuredHeight-topGap
            val stageHeight=(remainingBottom-remainingTop).coerceAtLeast(quantity.measuredHeight)
            place(quantity,0,remainingTop+((stageHeight-quantity.measuredHeight)/2).coerceAtLeast(0))
            place(freshness,0,(height-paddingBottom-freshness.measuredHeight).coerceAtLeast(remainingTop+quantity.measuredHeight+topGap))
        } else {
            val top=paddingTop+((innerHeight-contentHeight)/2).coerceAtLeast(0)
            val rowHeight=if(inline)maxOf(label.measuredHeight,quantity.measuredHeight) else label.measuredHeight+gap+quantity.measuredHeight
            val groupWidth=label.measuredWidth+gap+quantity.measuredWidth
            val start=if(inline)((innerWidth-groupWidth)/2).coerceAtLeast(0) else 0
            place(label,start,top+if(inline)(rowHeight-label.measuredHeight)/2 else 0)
            place(quantity,if(inline)start+label.measuredWidth+gap else 0,
                top+if(inline)(rowHeight-quantity.measuredHeight)/2 else label.measuredHeight+gap)
            place(freshness,0,top+rowHeight+gap)
        }
        productLayoutEvidence.put("actualHeightPx",height).put("contentHeightPx",contentHeight)
            .put("heightSatisfiable",contentHeight<=innerHeight)
    }
}

/** Width-first permanent panes. Only the support content scrolls; the scale's controls do not. */
internal class ScaleVisualWorkspace(context: Context, private val style: ScaleVisualStyle) : ViewGroup(context) {
    val primary = style.palette.column("product/scale/primary")
    val secondary = style.palette.column("product/scale/support-body")
    val supportScroll = ScrollView(context).apply { tag = "product/scale/support-scroll"; addView(secondary) }
    val productLayoutEvidence = JSONObject()
    var onPrimarySpaceAvailable: ((Int, Int) -> Int)? = null
    private var split = false
    private var primaryWidth = 0
    private var primaryHeight = 0
    private val rule = Paint().apply { color = this@ScaleVisualWorkspace.style.palette.border; strokeWidth = this@ScaleVisualWorkspace.style.palette.dp(1).toFloat() }
    init { tag = "product/scale/workspace"; addView(primary); addView(supportScroll); setWillNotDraw(false) }
    override fun generateDefaultLayoutParams() = LayoutParams(-1, -1)
    private fun paneGap() = style.palette.dp(if (style.palette.studio) 16 else 24)
    private fun invalidateMeasured(view: View) {
        view.forceLayout()
        if (view is ViewGroup) (0 until view.childCount).forEach { invalidateMeasured(view.getChildAt(it)) }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val gap = paneGap()
        split = resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_PORTRAIT && width >= style.palette.dp(240 + 280 + 24)
        val secondaryWidth = if (split) {
            if (style.palette.studio) (width * .34f).toInt().coerceIn(style.palette.dp(292), style.palette.dp(344))
            else (width * .3f).toInt().coerceIn(style.palette.dp(280), style.palette.dp(320))
        } else width
        primaryWidth = if (split) width - gap - secondaryWidth else width
        val secondaryWidthSpec = MeasureSpec.makeMeasureSpec(secondaryWidth, MeasureSpec.EXACTLY)
        val unboundedHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        secondary.measure(secondaryWidthSpec, unboundedHeight)
        var secondaryNatural = secondary.measuredHeight
        val minimumSources = JSONArray()
        var supportControlMinimum = style.palette.dp(48)
        fun collectMinimum(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view.isClickable) {
                supportControlMinimum = maxOf(supportControlMinimum, view.measuredHeight)
                minimumSources.put(JSONObject().put("tag", view.tag?.toString() ?: JSONObject.NULL)
                    .put("class", view.javaClass.name).put("naturalHeightPx", view.measuredHeight)
                    .put("text", (view as? TextView)?.text?.toString()?.take(96) ?: JSONObject.NULL))
            }
            if (view is ViewGroup) (0 until view.childCount).forEach { collectMinimum(view.getChildAt(it)) }
        }
        collectMinimum(secondary)
        val minimumSupport = supportControlMinimum + supportScroll.paddingTop + supportScroll.paddingBottom
        var supportHeight = if (split) height else minOf(secondaryNatural, maxOf(style.palette.dp(180), height / 3))
        primaryHeight = if (split) height else (height - gap - supportHeight).coerceAtLeast(0)
        val required = onPrimarySpaceAvailable?.invoke(primaryWidth, primaryHeight) ?: 0
        if (!split && required > primaryHeight) {
            primaryHeight = minOf(required, (height - gap - minimumSupport).coerceAtLeast(0))
            supportHeight = (height - primaryHeight - gap).coerceAtLeast(0)
        } else if (!split && secondaryNatural > supportHeight) {
            // On tall windows, do not put tools below a fold when the readout and plot still fit.
            secondary.measure(secondaryWidthSpec, unboundedHeight)
            secondaryNatural = secondary.measuredHeight
            if (secondaryNatural <= height - gap - required) {
                supportHeight = secondaryNatural
                primaryHeight = height - gap - supportHeight
            }
        }
        invalidateMeasured(primary); invalidateMeasured(supportScroll)
        primary.measure(MeasureSpec.makeMeasureSpec(primaryWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(primaryHeight, MeasureSpec.EXACTLY))
        supportScroll.measure(MeasureSpec.makeMeasureSpec(secondaryWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(supportHeight, MeasureSpec.EXACTLY))
        productLayoutEvidence.put("availableWidthPx", width).put("availableHeightPx", height).put("widthFirstSplit", split)
            .put("primaryWidthPx", primaryWidth).put("primaryHeightPx", primaryHeight).put("primaryMinimumPx", required)
            .put("primaryBudgetSatisfiable", required <= primaryHeight).put("supportNaturalPx", secondaryNatural)
            .put("supportViewportPx", supportHeight).put("supportWidthPx", secondaryWidth)
            .put("supportMinimumPx", minimumSupport).put("supportMinimumSources", minimumSources)
            .put("supportBudgetSatisfiable", supportHeight >= minimumSupport)
            .put("combinedMinimumSatisfiable", if (split) required <= height && minimumSupport <= height
                else required + gap + minimumSupport <= height)
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val gap = paneGap()
        if (split) {
            val primaryLeft = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - primaryWidth else 0
            val supportLeft = if (layoutDirection == LAYOUT_DIRECTION_RTL) 0 else primaryWidth + gap
            primary.layout(primaryLeft, 0, primaryLeft + primaryWidth, primaryHeight)
            supportScroll.layout(supportLeft, 0, supportLeft + supportScroll.measuredWidth, supportScroll.measuredHeight)
        } else {
            primary.layout(0, 0, width, primaryHeight)
            supportScroll.layout(0, primaryHeight + gap, width, primaryHeight + gap + supportScroll.measuredHeight)
        }
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (split && !style.palette.studio) {
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - primaryWidth - style.palette.dp(12) else primaryWidth + style.palette.dp(12)
            canvas.drawLine(x.toFloat(), 0f, x.toFloat(), height.toFloat(), rule)
        }
    }
}

/** The status text and complete native action group wrap only when their natural widths do not fit. */
internal class ScaleVisualTwoGroups(context:Context,private val style:TaskProductVisualStyle,
    private val words:View,private val actions:ViewGroup):ViewGroup(context) {
    val productLayoutEvidence=JSONObject()
    private var inline=false
    init {addView(words);addView(actions)}
    override fun generateDefaultLayoutParams()=LayoutParams(-2,-2)
    private fun invalidateMeasured(view:View) {
        view.forceLayout();if(view is ViewGroup)(0 until view.childCount).forEach {invalidateMeasured(view.getChildAt(it))}
    }
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
        val available=(MeasureSpec.getSize(widthMeasureSpec)-paddingLeft-paddingRight).coerceAtLeast(0)
        val free=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
        invalidateMeasured(words);words.measure(free,free)
        val wordsNatural=words.measuredWidth
        var actionsNatural=0
        for(index in 0 until actions.childCount) {
            val child=actions.getChildAt(index);invalidateMeasured(child);child.measure(free,free)
            actionsNatural+=child.measuredWidth+if(index>0)style.dp(16) else 0
        }
        inline=wordsNatural+style.dp(16)+actionsNatural<=available
        invalidateMeasured(words);invalidateMeasured(actions)
        actions.measure(MeasureSpec.makeMeasureSpec(if(inline)actionsNatural else available,MeasureSpec.EXACTLY),free)
        words.measure(MeasureSpec.makeMeasureSpec(if(inline)(available-style.dp(16)-actionsNatural).coerceAtLeast(0) else available,MeasureSpec.EXACTLY),free)
        val required=if(inline)maxOf(words.measuredHeight,actions.measuredHeight) else words.measuredHeight+style.dp(8)+actions.measuredHeight
        productLayoutEvidence.put("availableWidthPx",available).put("wordsNaturalWidthPx",wordsNatural)
            .put("actionsNaturalWidthPx",actionsNatural).put("inline",inline).put("naturalHeightPx",required+paddingTop+paddingBottom)
        setMeasuredDimension(resolveSize(available+paddingLeft+paddingRight,widthMeasureSpec),resolveSize(required+paddingTop+paddingBottom,heightMeasureSpec))
    }
    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
        fun place(view:View,x:Int,y:Int) {
            val left=if(layoutDirection==LAYOUT_DIRECTION_RTL)width-paddingRight-x-view.measuredWidth else paddingLeft+x
            view.layout(left,paddingTop+y,left+view.measuredWidth,paddingTop+y+view.measuredHeight)
        }
        place(words,0,if(inline)(height-paddingTop-paddingBottom-words.measuredHeight)/2 else 0)
        place(actions,if(inline)words.measuredWidth+style.dp(16) else 0,
            if(inline)(height-paddingTop-paddingBottom-actions.measuredHeight)/2 else words.measuredHeight+style.dp(8))
    }
}
