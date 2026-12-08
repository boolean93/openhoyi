package io.openhoyi.mobile

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.session.DeviceConnectionGate
import io.openhoyi.session.DeviceState
import io.openhoyi.session.StandaloneTare
import java.util.Locale

/** Live scale tab. Its view and timer belong to this Fragment; MainActivity owns the service binding. */
class ScaleFragment : Fragment() {
    private var owner: MobileService? = null
    private val serviceObserver:(MobileService?)->Unit={owner=it;renderScale()}
    private val handler=Handler(Looper.getMainLooper())
    private val refresh=object:Runnable {override fun run(){renderScale();handler.postDelayed(this,250)}}
    private fun changesAllowed():Boolean = owner?.let { !it.manualShotActive && DeviceConnectionGate.mayChangeScale(it.shotState) } == true
    private fun message(value:String) {Toast.makeText(requireContext(),value,Toast.LENGTH_SHORT).show()}
    private fun appColor(id:Int)=requireContext().appColor(id)
    private fun getColor(id:Int)=requireContext().getColor(id)
    private fun getSharedPreferences(name:String,mode:Int)=requireActivity().getSharedPreferences(name,mode)
    private val MODE_PRIVATE=android.content.Context.MODE_PRIVATE
    override fun onResume(){super.onResume();(requireActivity() as MainActivity).observeService(serviceObserver);handler.post(refresh)}
    override fun onPause(){handler.removeCallbacks(refresh);if(::trend.isInitialized)trend.dismiss();owner?.resetBeanDoseCapture();(requireActivity() as MainActivity).removeServiceObserver(serviceObserver);owner=null;super.onPause()}
    private lateinit var weight:TextView
    private lateinit var weightUnit:TextView
    private lateinit var freshness:TextView
    private lateinit var battery:TextView
    private lateinit var deviceStatus:TextView
    private lateinit var guard:TextView
    private lateinit var tareStatus:TextView
    private lateinit var tare:Button
    private lateinit var timerValue:TextView
    private lateinit var timerToggle:Button
    private lateinit var connectionButton:Button
    private var capture:Button?=null
    private var timer=LocalScaleTimer()
    private lateinit var trend: ScaleTrendPanel
    val productLayoutEvidence = org.json.JSONObject()
    private fun stableDose(now:Long):Int? {
        return owner?.beanDoseCaptureAt(now)
    }

    override fun onCreateView(inflater:android.view.LayoutInflater,container:android.view.ViewGroup?,savedInstanceState:Bundle?):android.view.View {
        val host=requireActivity() as MainActivity
        timer=LocalScaleTimer(LocalScaleTimer.State(savedInstanceState?.getLong("scale.timer.accumulated") ?: 0,
            savedInstanceState?.takeIf {it.containsKey("scale.timer.origin")}?.getLong("scale.timer.origin")))
        val visual = ScaleVisualStyle(host)
        val style = visual.palette
        val photoTint = wallpaperTint(style.surface)
        val (root,body)=visual.fragmentPage(host,R.string.scale_title,R.string.scale_subtitle)
        val header = (body.tag as BeanPageRegions).header
        val headerWords = header.getChildAt(0) as? LinearLayout
        header.protectRoundedBackdropContent(style.surface, style.dp(12), photoFill = photoTint)
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
        guard=style.text("",TaskProductVisualStyle.auxiliary,"product/scale/guard",true).also {
            it.protectRoundedBackdropContent(style.surface, style.dp(10)); style.add(body,it)
        }
        val workspace=ScaleVisualWorkspace(host,visual)
        productLayoutEvidence.put("workspace",workspace.productLayoutEvidence)
        body.addView(workspace,LinearLayout.LayoutParams(-1,0,1f))
        val primary=workspace.primary
        val secondary=workspace.secondary
        val readingLabel=style.text(getString(R.string.scale_current_weight),TaskProductVisualStyle.auxiliary,secondary=true).apply {
            gravity=android.view.Gravity.CENTER
        }
        val quantity=style.row("product/scale/quantity").apply {
            isBaselineAligned = !style.studio
            gravity = if (style.studio) android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM
                else android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.TOP
        }
        val compactStudioLandscape = host.isStudioCompactLandscape()
        weight=style.text(getString(R.string.scale_unavailable),if(resources.configuration.screenWidthDp>=840)visual.largeReading else visual.narrowReading,
            "product/scale/weight/number")
        if (style.studio) {
            weight.visibility = View.GONE
            quantity.addView(weight, LinearLayout.LayoutParams(0, 0))
            val weightPitch = when {
                compactStudioLandscape -> 4.6f
                resources.configuration.screenWidthDp >= 840 -> 7.4f
                else -> 5.6f
            }
            val weightDots = StudioDotMatrixView(host, dotPitchSp = weightPitch, dotColor = style.ink).apply {
                mirrorText(weight)
            }
            quantity.addView(weightDots, LinearLayout.LayoutParams(-2, -2))
        } else {
            quantity.addView(weight,LinearLayout.LayoutParams(-2,-2))
        }
        weightUnit=style.text("",visual.unit,"product/scale/weight/unit",true)
        quantity.addView(weightUnit,LinearLayout.LayoutParams(-2,-2).apply {marginStart=style.dp(8)})
        freshness=style.text("",TaskProductVisualStyle.auxiliary,"product/scale/freshness",true).apply {gravity=android.view.Gravity.CENTER}
        val readingGroup = Any()
        listOf(readingLabel, quantity, freshness).forEach {
            it.protectRoundedBackdropContent(style.surface, style.dp(12), group = readingGroup)
        }
        val reading=ScaleReadingLayout(host,style,readingLabel,quantity,freshness)
        primary.addView(reading,LinearLayout.LayoutParams(-1,0,1f))
        tare=HoyiUi.button(host,primary,getString(R.string.scale_tare),
            primary=true) {
            val service=owner ?: return@button
            if(BuildConfig.MOCK_MODE || !changesAllowed()) {message(getString(R.string.scale_active_guard));return@button}
            service.resetBeanDoseCapture()
            message(service.tareScale() ?: getString(R.string.scale_tare_requested));renderScale()
        }.apply {
            style.button(this,primary=true)
            tag="product/scale/tare"
            layoutParams=LinearLayout.LayoutParams(-2,-2).apply {gravity=android.view.Gravity.CENTER_HORIZONTAL;topMargin=style.dp(8)}
        }
        tareStatus=style.text("",TaskProductVisualStyle.auxiliary,"product/scale/tare-status",true).apply {gravity=android.view.Gravity.CENTER}
        val tareGroup = Any()
        listOf(tare, tareStatus).forEach {
            it.protectRoundedBackdropContent(style.surface, style.dp(12), group = tareGroup)
        }
        style.add(primary,tareStatus,8)
        trend=ScaleTrendPanel(host,primary,secondary,visual)
        workspace.onPrimarySpaceAvailable={width,height->
            fun natural(view:android.view.View):Int {
                if (view.visibility == View.GONE) return 0
                view.measure(android.view.View.MeasureSpec.makeMeasureSpec(width,android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(0,android.view.View.MeasureSpec.UNSPECIFIED))
                val params=view.layoutParams as LinearLayout.LayoutParams
                return view.measuredHeight+params.topMargin+params.bottomMargin
            }
            val buttonWidth=minOf(width,style.dp(240)).coerceAtLeast(0)
            (tare.layoutParams as LinearLayout.LayoutParams).width=buttonWidth
            tare.measure(android.view.View.MeasureSpec.makeMeasureSpec(buttonWidth,android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(0,android.view.View.MeasureSpec.UNSPECIFIED))
            val params=tare.layoutParams as LinearLayout.LayoutParams
            reading.requestInline(false)
            val verticalReadingHeight=natural(reading)
            val tareHeight=tare.measuredHeight+params.topMargin+params.bottomMargin
            val explanationHeight=natural(tareStatus)
            val trendRequired=trend.requiredHeight(width)
            reading.requestInline(verticalReadingHeight+tareHeight+explanationHeight+trendRequired>height)
            val readingHeight=natural(reading)
            val required=readingHeight+tareHeight+explanationHeight
            val trendHeight=trend.fit(width,height-required)
            productLayoutEvidence.put("readingNaturalPx",readingHeight).put("tareNaturalPx",tareHeight)
                .put("readingVerticalNaturalPx",verticalReadingHeight).put("readingLayout",reading.productLayoutEvidence)
                .put("readingAndControlsBudgetSatisfiable",required<=height)
                .put("tareExplanationNaturalPx",explanationHeight).put("trendRequiredNaturalPx",trendRequired).put("trendNaturalPx",trendHeight)
                .put("trendInline",trendHeight>0).put("trendBudget",trend.productLayoutEvidence)
            required+trendHeight
        }
        val supportGroups = ScaleSupportGroups(host, style)
        style.add(secondary, supportGroups)
        val timerCard=style.column("product/scale/timer").apply {
            if (style.studio) {
                val pad = style.dp(if (compactStudioLandscape) 10 else 16)
                setPadding(pad, pad, pad, pad)
                background = style.shape(style.surface, radius = if (compactStudioLandscape) 14 else 18)
                keepOwnBackdropTreatment()
            }
        }
        style.add(supportGroups,timerCard)
        val timerReadout = style.column().apply {
            if (!style.studio) protectRoundedBackdropContent(style.surface, style.dp(12))
        }
        style.add(timerCard,timerReadout)
        style.add(timerReadout,style.text(getString(R.string.scale_timer_title),TaskProductVisualStyle.section))
        timerValue=style.text("",TaskProductVisualStyle.largeValue,"product/scale/timer/value")
        if (style.studio) {
            timerValue.visibility = View.GONE
            timerReadout.addView(timerValue, LinearLayout.LayoutParams(0, 0))
            val timerDots = StudioDotMatrixView(host, dotPitchSp = if (compactStudioLandscape) 3.6f else 4.6f, dotColor = style.ink, alignStart = true).apply {
                mirrorText(timerValue)
            }
            style.add(timerReadout, timerDots, if (compactStudioLandscape) 8 else 14)
        } else {
            style.add(timerReadout,timerValue,16)
        }
        style.add(timerReadout,style.text(getString(R.string.scale_timer_help),TaskProductVisualStyle.auxiliary,secondary=true), if (compactStudioLandscape) 4 else 8)
        // Keep the existing 16dp gap visible between the readout and these controls.
        val timerActions=style.row("product/scale/timer/actions").apply {
            if (!style.studio) protectRoundedBackdropContent(style.surface, style.dp(12))
        }
        style.add(timerCard,timerActions, if (compactStudioLandscape) 8 else 16)
        timerToggle=HoyiUi.button(host,timerActions,getString(R.string.scale_timer_start)) {
            if(timer.running)timer.pause(MobileMonotonicClock.elapsedRealtime())else timer.start(MobileMonotonicClock.elapsedRealtime());renderScale()
        }.apply {
            style.button(this, primary = style.studio, outline = !style.studio)
            tag="product/scale/timer/toggle"
            layoutParams=LinearLayout.LayoutParams(0,-2,1f).apply {marginEnd=style.dp(if (style.studio) 10 else 16)}
        }
        val timerReset = toolLink(timerActions,getString(R.string.scale_timer_reset),centered=true) {timer.reset();renderScale()}.apply {
            style.button(this, outline = style.studio)
            tag="product/scale/timer/reset"
            layoutParams=LinearLayout.LayoutParams(0,-2,1f)
        }
        val device=style.column("product/scale/device").apply {
            if (style.studio) {
                val pad = style.dp(if (compactStudioLandscape) 10 else 16)
                setPadding(pad, pad, pad, pad)
                background = style.shape(style.surface, radius = if (compactStudioLandscape) 14 else 18)
                keepOwnBackdropTreatment()
            } else {
                protectRoundedBackdropContent(style.surface, style.dp(12), photoFill = photoTint)
            }
        }
        style.add(supportGroups,device)
        style.add(device,style.text(getString(R.string.scale_device_section),TaskProductVisualStyle.section))
        var firstDeviceRow=true
        fun deviceRow(label:Int,id:String):TextView {
            device.addView(android.view.View(host).apply {setBackgroundColor(style.border)},
                LinearLayout.LayoutParams(-1,style.dp(1)).apply {topMargin=if(firstDeviceRow)style.dp(16) else 0})
            firstDeviceRow=false
            val row=style.row().apply {gravity=android.view.Gravity.CENTER_VERTICAL;setPadding(0,style.dp(8),0,style.dp(8));minimumHeight=style.dp(48)}
            style.add(device,row)
            row.addView(style.text(getString(label),TaskProductVisualStyle.auxiliary,secondary=true),LinearLayout.LayoutParams(0,-2,.35f).apply {marginEnd=style.dp(8)})
            return style.text("",TaskProductVisualStyle.body,id).apply {
                gravity=android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                row.addView(this,LinearLayout.LayoutParams(0,-2,.65f))
            }
        }
        deviceStatus=deviceRow(R.string.scale_device_status_label,"product/scale/device-status")
        battery=deviceRow(R.string.scale_device_battery_label,"product/scale/battery")
        connectionButton=toolLink(device,getString(R.string.scale_connect)) {host.openSettingsSection("devices")}.apply {
            style.button(this);HomeVisualIcon.buttonIcon(this,"chevron",atEnd=true);tag="product/scale/connect"
            layoutParams=LinearLayout.LayoutParams(-1,-2).apply {topMargin=style.dp(16)}
        }
        toolLink(device,getString(R.string.scale_settings)) {host.openSettingsSection("scale")}.apply {
            style.button(this);HomeVisualIcon.buttonIcon(this,"chevron",atEnd=true);tag="product/scale/settings"
            layoutParams=LinearLayout.LayoutParams(-1,-2).apply {topMargin=style.dp(8)}
        }
        listOf(timerToggle, timerReset).forEach {
            it.protectRoundedBackdropContent(style.surface, style.dp(12), photoOnly = true)
        }
        var showingPhoto = false
        root.observeActiveWallpaper((host.application as MobileApplication).pageBackgrounds) { photo ->
            if (showingPhoto == photo) return@observeActiveWallpaper
            showingPhoto = photo
            val inset = if (photo) style.dp(8) else 0
            val compactInset = if (photo) style.dp(4) else 0
            headerWords?.setPaddingRelative(inset, 0, inset, 0)
            if (!style.studio) {
                timerReadout.setPaddingRelative(inset, compactInset, inset, compactInset)
                device.setPaddingRelative(inset, inset, inset, inset)
            }
            tareStatus.setPaddingRelative(inset, compactInset, inset, compactInset)
            (tareStatus.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (photo) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT
                gravity = if (photo) android.view.Gravity.CENTER_HORIZONTAL else -1
            }
            if (photo) {
                // The button already paints its own enabled, disabled and focused states.
                tare.keepOwnBackdropTreatment()
                tareStatus.protectRoundedBackdropContent(style.surface, style.dp(12))
                if (!style.studio) timerActions.setTag(R.id.page_backdrop_content, null)
            } else {
                listOf(tare, tareStatus).forEach {
                    it.protectRoundedBackdropContent(style.surface, style.dp(12), group = tareGroup)
                }
                if (!style.studio) timerActions.protectRoundedBackdropContent(style.surface, style.dp(12))
            }
            root.requestLayout()
        }
        // Construction only: keep the timer first; short-height trend details follow the routine tools.
        secondary.findViewWithTag<android.view.View>("scale-trend-fallback")?.let { fallback ->
            secondary.removeView(fallback)
            secondary.addView(fallback,LinearLayout.LayoutParams(-1,-2).apply {topMargin=style.dp(16)})
        }

        renderScale()
        return root
    }
    override fun onSaveInstanceState(outState:Bundle) {
        val state=timer.snapshot();outState.putLong("scale.timer.accumulated",state.accumulatedMs)
        state.startedAtMs?.let {outState.putLong("scale.timer.origin",it)}
        super.onSaveInstanceState(outState)
    }
    private fun renderScale() {
        if(!::weight.isInitialized)return
        val service=owner;val snapshot=service?.snapshot;val now=MobileMonotonicClock.elapsedRealtime()
        val live=snapshot?.let {LiveTelemetry.scale(it.scaleObservation,it.scaleState,now)}
        val digits=if(getSharedPreferences("scale_tool",MODE_PRIVATE).getBoolean("one_decimal",false))1 else 2
        setWeightReading(live?.let {getString(R.string.scale_weight_format,String.format(Locale.getDefault(),"%.${digits}f",it.hundredthsGram/100.0))}
            ?: getString(R.string.scale_unavailable))
        freshness.setIfChanged(getString(when {
            snapshot?.scaleState!=DeviceState.READY->R.string.scale_disconnected
            live==null->R.string.scale_stale
            BuildConfig.MOCK_MODE->R.string.scale_mock_notice
            live.evidence==ScaleEvidence.OFFLINE_CANDIDATE->R.string.scale_offline_evidence
            live.evidence==ScaleEvidence.LIVE_READ_ONLY->R.string.scale_read_only_live
            live.evidence==ScaleEvidence.DOCUMENTED_TRANSPORT && live.eligibleForTargetWeight->R.string.scale_documented_target_live
            live.evidence==ScaleEvidence.DOCUMENTED_TRANSPORT->R.string.scale_documented_live
            else->R.string.scale_live
        }))
        presentScaleConnection(deviceStatus, connectionButton, snapshot?.scaleState ?: DeviceState.DISCONNECTED,
            live?.secondaryHundredthsGram)
        if (::trend.isInitialized) trend.present(service?.scaleTrendAt(now).orEmpty(), now, freshness.text.toString())
        battery.setIfChanged(live?.batteryPercent?.takeIf {live.capabilities.battery && it in 0..100}
            ?.let {getString(R.string.scale_battery_value,it)} ?: getString(R.string.scale_battery_unavailable))
        val allowed=changesAllowed()
        guard.setIfChanged(if(service!=null && !allowed)getString(R.string.scale_active_guard)else "")
        guard.visibility=if(guard.text.isEmpty())android.view.View.GONE else android.view.View.VISIBLE
        tare.setIfChanged(getString(if (service?.tareState in setOf(StandaloneTare.State.UNKNOWN, StandaloneTare.State.FAILED))
            R.string.scale_tare_retry else R.string.scale_tare))
        tare.isEnabled=!BuildConfig.MOCK_MODE && allowed && snapshot?.scaleState==DeviceState.READY && snapshot.scaleCapabilities?.tare==true &&
            service?.tareState !in setOf(StandaloneTare.State.WRITING,StandaloneTare.State.WAITING_ZERO)
        tareStatus.presentScaleTareStatus(service?.tareState,
            unsupported = snapshot?.scaleState == DeviceState.READY && snapshot.scaleCapabilities?.tare == false)
        val tenths=timer.elapsedMs(now)/100
        timerValue.setIfChanged(getString(R.string.scale_timer_format,tenths/600,(tenths/10)%60,tenths%10))
        timerToggle.setIfChanged(getString(if(timer.running)R.string.scale_timer_pause else R.string.scale_timer_start))
        capture?.isEnabled=stableDose(now)!=null
        connectionButton.isEnabled=service==null || allowed
    }
    private fun toolLink(parent:LinearLayout, value:String, centered:Boolean=false, action:()->Unit):Button =
        HoyiUi.button(requireActivity() as MainActivity,parent,value,action=action).apply {
            gravity=if(centered)android.view.Gravity.CENTER else android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            if ((requireActivity() as MainActivity).isStudioStyle()) {
                asTaskTextAction()
                return@apply
            }
            setTextColor(android.content.res.ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled),intArrayOf()),
                intArrayOf(getColor(R.color.mobile_muted),appColor(R.color.mobile_accent))))
            val states=android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused),
                    HoyiUi.shape(requireActivity() as MainActivity,android.R.color.transparent,8,R.color.mobile_accent))
                addState(intArrayOf(),HoyiUi.shape(requireActivity() as MainActivity,android.R.color.transparent,8))
            }
            background=android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled),intArrayOf()),
                    intArrayOf(android.graphics.Color.TRANSPARENT,appColor(R.color.mobile_accent_soft))),
                states,HoyiUi.shape(requireActivity() as MainActivity,android.R.color.white,8))
        }
    private fun setWeightReading(value: String) {
        val unit=getString(R.string.scale_weight_format,"").trim()
        val hasUnit=unit.isNotEmpty() && value.endsWith(unit)
        weight.setIfChanged(if(hasUnit)value.removeSuffix(unit).trimEnd() else value)
        weightUnit.setIfChanged(if(hasUnit)unit else "")
        weightUnit.visibility=if(hasUnit)android.view.View.VISIBLE else android.view.View.GONE
    }
    private fun TextView.setIfChanged(value:String) { if(text.toString()!=value) text=value }
}
