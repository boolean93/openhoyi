package io.openhoyi.mobile

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import java.util.Locale
import kotlin.math.roundToInt

/** A decorative overlay on the unchanged renderer; the existing legend owns accessible readings. */
internal class LiveEndpointLabelLayer(context:Context,private val colorFor:(ChartMetric)->Int) {
    private val density=context.resources.displayMetrics.density
    private val isDark=(context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
    private val surfaceColor=TaskProductVisualStyle(context).surface
    private val leverPrefix=context.getString(R.string.chart_series_lever_short)+" "
    private val text=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface=TaskTypography.face(context,500);textSize=AppTextUnits.pixels(context.resources, 12.5f)
        fontFeatureSettings="tnum"
    }
    private val leverLabelPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface=TaskTypography.face(context,400);textSize=AppTextUnits.pixels(context.resources, 12.5f)
    }
    private val leverValuePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface=TaskTypography.face(context,550);textSize=AppTextUnits.pixels(context.resources, 12.5f)
        fontFeatureSettings="tnum"
    }
    private val background=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.FILL
        color=(surfaceColor and 0x00ffffff) or 0xf0000000.toInt()
    }
    private val leverBackground=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.FILL
        // Light: rgba(255,255,255,0.96); Dark: rgba(22,22,26,0.95)
        color=if(isDark) 0xF216161A.toInt() else 0xF5FFFFFF.toInt()
    }
    private val border=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeWidth=density}
    private val line=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeWidth=density}
    private val dotHalo=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.FILL;color=surfaceColor}
    private val dot=Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect=RectF()
    private class Label(val metric:ChartMetric) {
        var value=Float.NaN;var estimated=false;var caption="";var width=0f
        var leverValueText="";var leverPrefixWidth=0f
        var smoothStart=Float.NaN;var smoothTarget=Float.NaN;var smoothStartAtMs=0L
        var anchor=LiveEndpointLabelGeometry.Anchor(0f,0f)
        val sampler=LiveEndpointLabelGeometry.HeadSampler()
        var leftSide:Boolean?=null
        var offsetY:Float?=null
        fun resetPlacement() {leftSide=null;offsetY=null;smoothStart=Float.NaN;smoothTarget=Float.NaN;smoothStartAtMs=0L}
    }
    private val cache=(selectableLiveMetrics + ChartMetric.LEVER_OPENING).map {Label(it)}
    private val visible=ArrayList<Label>(7)
    private val occupied=ArrayList<LiveEndpointLabelGeometry.Box>(7)
    private var observedThrough:Long?=null
    private var lastFrameAt:Long?=null
    private var trace:String?=null
    fun draw(canvas:Canvas,bounds:RectF,data:FourMetricChartData,reveal:Long?,unavailable:Set<ChartMetric>,traceKey:String?):Boolean {
        if(traceKey!=trace) {cache.forEach {it.resetPlacement();it.sampler.clear()};trace=traceKey}
        if(bounds.isEmpty) return false
        if(data.observedThroughMs==null || observedThrough?.let {data.observedThroughMs!!<it}==true) {
            cache.forEach {it.resetPlacement();it.sampler.clear()}
        }
        observedThrough=data.observedThroughMs
        val now=android.os.SystemClock.uptimeMillis()
        val frameMs=lastFrameAt?.let {now-it} ?: 16L
        lastFrameAt=now
        val inset=2*density
        val plot=LiveEndpointLabelGeometry.Box(bounds.left+inset,bounds.top+inset,bounds.right-inset,bounds.bottom-inset)
        // Map against the renderer's original box; inset is only for annotation containment.
        val mapping=LiveEndpointLabelGeometry.Box(bounds.left,bounds.top,bounds.right,bounds.bottom)
        visible.clear();occupied.clear()
        var needsNextFrame=false
        for(label in cache) {
            val series=data.series.firstOrNull {it.metric==label.metric}
            if(series==null) {label.resetPlacement();label.sampler.clear();continue}
            val head=label.sampler.resolve(series,data,reveal,unavailable)
            if(head==null) {label.resetPlacement();continue}
            val point=head.caption
            if(label.metric==ChartMetric.LEVER_OPENING) {
                val targetVal=point.value.coerceIn(0f,100f)
                val displayVal=resolveSmoothedLeverValue(label,targetVal,now)
                if(kotlin.math.abs(displayVal-targetVal)>0.05f) needsNextFrame=true
                val smoothedPos=ChartValue(head.position.elapsedMs,displayVal)
                val anchor=LiveEndpointLabelGeometry.anchor(smoothedPos,series.range,data,mapping) ?: continue
                label.anchor=anchor
                val displayPct=displayVal.roundToInt().coerceIn(0,100)
                val pctText="$displayPct%"
                if(label.leverValueText!=pctText || label.leverPrefixWidth==0f) {
                    label.value=displayVal
                    label.leverValueText=pctText
                    label.leverPrefixWidth=leverLabelPaint.measureText(leverPrefix)
                    label.caption=leverPrefix+pctText
                    label.width=label.leverPrefixWidth+leverValuePaint.measureText(pctText)+12*density
                }
                visible.add(label)
                continue
            }
            val anchor=LiveEndpointLabelGeometry.anchor(head.position,series.range,data,mapping) ?: continue
            label.anchor=anchor
            if(label.value!=point.value || label.estimated != point.estimated) {
                label.value=point.value;label.estimated=point.estimated
                val unit=if(label.metric==ChartMetric.WATER) "mL" else label.metric.unit
                label.caption=(if(point.estimated) "≈ " else "")+String.format(Locale.ROOT,"%.1f %s",point.value,unit)
                label.width=text.measureText(label.caption)+12*density
            }
            visible.add(label)
        }
        // Stable metric priority prevents crossing curves from swapping the entire label stack.
        val fm=text.fontMetrics;val height=fm.descent-fm.ascent+6*density
        canvas.save();canvas.clipRect(bounds)
        for(label in visible) {
            val gap=6*density
            // Change sides only when the opposite side genuinely fits. In a narrow plot both
            // sides can fail; retain the previous side and clamp instead of flipping each frame.
            label.leftSide=LiveEndpointLabelGeometry.leftSide(label.anchor,label.width,plot,gap,label.leftSide)
            val target=LiveEndpointLabelGeometry.place(label.anchor,label.width,height,plot,occupied,gap,label.leftSide) ?: continue
            val offset=LiveEndpointLabelGeometry.relaxedOffset(label.offsetY,target.top-label.anchor.y,frameMs)
            val box=LiveEndpointLabelGeometry.place(label.anchor,label.width,height,plot,occupied,gap,label.leftSide,offset) ?: continue
            label.offsetY=box.top-label.anchor.y
            if(kotlin.math.abs(box.top-target.top)>.5f) needsNextFrame=true
            occupied.add(box);rect.set(box.left,box.top,box.right,box.bottom)
            val color=colorFor(label.metric)
            val radius=6*density
            if(label.metric==ChartMetric.LEVER_OPENING) {
                // Monochrome 45% opacity leader line when capsule offsets from endpoint
                line.color=color;line.alpha=115
                canvas.drawLine(label.anchor.x,label.anchor.y,label.anchor.x.coerceIn(box.left,box.right),label.anchor.y.coerceIn(box.top,box.bottom),line)
                canvas.drawRoundRect(rect,radius,radius,leverBackground)
                border.color=if(isDark) 0xFFD4D4DC.toInt() else 0xFF27272A.toInt();border.alpha=255
                canvas.drawRoundRect(rect,radius,radius,border)
                val textBase=if(isDark) 0xFFF4F4F8.toInt() else 0xFF18181B.toInt()
                val textX=box.left+6*density
                val textY=box.top+3*density-fm.ascent
                leverLabelPaint.color=textBase;leverLabelPaint.alpha=199 // ~78% opacity
                canvas.drawText(leverPrefix,textX,textY,leverLabelPaint)
                leverValuePaint.color=textBase;leverValuePaint.alpha=255
                canvas.drawText(label.leverValueText,textX+label.leverPrefixWidth,textY,leverValuePaint)
                // Right-axis monochrome endpoint dot with 18% light / 22% dark glow
                dot.color=color;dot.alpha=if(isDark) 56 else 46
                canvas.drawCircle(label.anchor.x,label.anchor.y,5.5f*density,dot)
                dot.alpha=255
                canvas.drawCircle(label.anchor.x,label.anchor.y,2.8f*density,dot)
                continue
            }
            line.color=color;line.alpha=125
            canvas.drawLine(label.anchor.x,label.anchor.y,label.anchor.x.coerceIn(box.left,box.right),label.anchor.y.coerceIn(box.top,box.bottom),line)
            canvas.drawRoundRect(rect,radius,radius,background)
            border.color=color;border.alpha=90
            canvas.drawRoundRect(rect,radius,radius,border)
            text.color=color;canvas.drawText(label.caption,box.left+6*density,box.top+3*density-fm.ascent,text)
            canvas.drawCircle(label.anchor.x,label.anchor.y,4f*density,dotHalo)
            dot.color=color;dot.alpha=255;canvas.drawCircle(label.anchor.x,label.anchor.y,2.6f*density,dot)
        }
        canvas.restore()
        return needsNextFrame
    }

    private fun resolveSmoothedLeverValue(label:Label,target:Float,nowMs:Long):Float {
        if(!label.smoothTarget.isFinite()) {
            label.smoothStart=target
            label.smoothTarget=target
            label.smoothStartAtMs=nowMs
            return target
        }
        val current=smoothedLeverValue(label.smoothStart,label.smoothTarget,nowMs-label.smoothStartAtMs)
        if(kotlin.math.abs(label.smoothTarget-target)>0.01f) {
            label.smoothStart=current
            label.smoothTarget=target
            label.smoothStartAtMs=nowMs
            return current
        }
        return current
    }

    companion object {
        const val LEVER_SMOOTH_DURATION_MS:Long=180L
        internal fun smoothedLeverValue(start:Float,target:Float,elapsedMs:Long):Float {
            if(elapsedMs<=0L) return start
            if(elapsedMs>=LEVER_SMOOTH_DURATION_MS) return target
            val t=elapsedMs.toFloat()/LEVER_SMOOTH_DURATION_MS.toFloat()
            val eased=1f-(1f-t)*(1f-t)
            return (start+(target-start)*eased).coerceIn(0f,100f)
        }
    }
}
