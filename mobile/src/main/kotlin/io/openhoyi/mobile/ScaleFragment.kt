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
    private var deviceCapabilitiesRow:View?=null
    private var deviceCapabilitiesDivider:View?=null
    private var deviceCapabilities:TextView?=null
    private var deviceStatusDot:View?=null
    private lateinit var guard:TextView
    private lateinit var tareStatus:TextView
    private lateinit var tare:Button
    private lateinit var timerValue:TextView
    private lateinit var timerToggle:Button
    private var renderedTimerRunning:Boolean?=null
    private var renderedFreshnessTone:ScaleStatusTone?=null
    private var studioPalette:TaskProductVisualStyle?=null
    private lateinit var connectionButton:Button
    private lateinit var scanChangeButton:Button
    private lateinit var cooldownBar:LinearLayout
    private lateinit var cooldownText:TextView
    private var quickConnectDialog: ScaleQuickConnectDialog? = null
    private var capture:Button?=null
    private var timer=LocalScaleTimer()
    private lateinit var trend: ScaleTrendPanel
    val productLayoutEvidence = org.json.JSONObject()
    private fun stableDose(now:Long):Int? {
        return owner?.beanDoseCaptureAt(now)
    }

    override fun onDestroyView() {
        quickConnectDialog?.dismiss()
        quickConnectDialog = null
        super.onDestroyView()
    }

    private fun hasRememberedScale(): Boolean {
        val prefs = getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, MODE_PRIVATE)
        val remembered = io.openhoyi.session.ScaleSelectionPolicy.remembered(
            prefs.getString("scale", null),
            prefs.getString("scaleProtocol", null),
        )
        return remembered != null && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(remembered.address)
    }

    private fun openQuickConnectDialog() {
        val host = activity as? MainActivity ?: return
        quickConnectDialog?.dismiss()
        quickConnectDialog = ScaleQuickConnectDialog(host) {
            quickConnectDialog = null
            if (isAdded) renderScale()
        }.also { it.show() }
    }

    private fun triggerReconnectNow() {
        val host = activity as? MainActivity ?: return
        val app = host.application as MobileApplication
        app.autoConnect.clearPause(io.openhoyi.session.DeviceRole.BOOKOO)
        host.reconnectScale()
        renderScale()
    }

    override fun onCreateView(inflater:android.view.LayoutInflater,container:android.view.ViewGroup?,savedInstanceState:Bundle?):android.view.View {
        val host=requireActivity() as MainActivity
        timer=LocalScaleTimer(LocalScaleTimer.State(savedInstanceState?.getLong("scale.timer.accumulated") ?: 0,
            savedInstanceState?.takeIf {it.containsKey("scale.timer.origin")}?.getLong("scale.timer.origin")))
        val visual = ScaleVisualStyle(host)
        val style = visual.palette
        studioPalette = style
        val compactStudioLandscape = host.isStudioCompactLandscape()
        val photoTint = wallpaperTint(style.surface)
        val (root,body)=visual.fragmentPage(host,R.string.scale_title,R.string.scale_subtitle)
        val header = (body.tag as BeanPageRegions).header
        val headerWords = header.getChildAt(0) as? LinearLayout
        header.protectRoundedBackdropContent(style.surface, style.dp(12), photoFill = photoTint)
        (header.layoutParams as LinearLayout.LayoutParams).bottomMargin = if (style.studio) style.dp(if (compactStudioLandscape) 4 else 8) else 0
        guard=style.text("",TaskProductVisualStyle.auxiliary,"product/scale/guard",true).also {
            it.protectRoundedBackdropContent(style.surface, style.dp(10)); style.add(body,it)
        }
        val warningVisual = ExtractionHistoryVisualStyle(host)
        cooldownBar = style.row("product/scale/cooldown-bar").apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(style.dp(12), style.dp(8), style.dp(8), style.dp(8))
            background = style.shape(warningVisual.warningSurface, radius = 12).apply {
                setStroke(style.dp(1), warningVisual.warningBorder)
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            cooldownText = style.text("", TaskProductVisualStyle.auxiliary, "product/scale/cooldown-text").apply {
                setTextColor(warningVisual.warningInk)
            }
            addView(cooldownText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(Button(host).apply {
                tag = "product/scale/cooldown-reconnect"
                text = getString(R.string.ux_scale_reconnect_now)
                style.button(this, primary = true)
                minHeight = style.dp(48)
                minimumHeight = style.dp(48)
                setPadding(style.dp(12), style.dp(4), style.dp(12), style.dp(4))
                setOnClickListener { triggerReconnectNow() }
            }, LinearLayout.LayoutParams(-2, -2))
        }
        style.add(body, cooldownBar, 4)
        val workspace=ScaleVisualWorkspace(host,visual)
        productLayoutEvidence.put("workspace",workspace.productLayoutEvidence)
        body.addView(workspace,LinearLayout.LayoutParams(-1,0,1f))
        val primary=workspace.primary
        val secondary=workspace.secondary
        val heroCard = if (style.studio) {
            style.column("product/scale/hero").apply {
                val hPad = style.dp(if (compactStudioLandscape) 14 else 20)
                val vPad = style.dp(if (compactStudioLandscape) 10 else 18)
                setPadding(hPad, vPad, hPad, vPad)
                background = ScaleStudioChrome.cardBackground(style, photo = false, compact = compactStudioLandscape)
                keepOwnBackdropTreatment()
            }.also { primary.addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }
        } else null
        val readingHost = heroCard ?: primary
        val readingLabel=style.text(getString(R.string.scale_current_weight),
            if (style.studio) visual.studioCaption else TaskProductVisualStyle.auxiliary, secondary=true).apply {
            gravity = if (style.studio) android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                else android.view.Gravity.CENTER
        }
        val quantity=style.row("product/scale/quantity").apply {
            isBaselineAligned = !style.studio
            gravity = if (style.studio) android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM
                else android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.TOP
        }
        weight=style.text(getString(R.string.scale_unavailable),if(resources.configuration.screenWidthDp>=840)visual.largeReading else visual.narrowReading,
            "product/scale/weight/number")
        if (style.studio) {
            weight.visibility = View.GONE
            quantity.addView(weight, LinearLayout.LayoutParams(0, 0))
            val weightPitch = when {
                compactStudioLandscape -> 5.0f
                resources.configuration.screenWidthDp >= 840 -> 10.2f
                resources.configuration.screenWidthDp >= 600 -> 8.2f
                else -> 6.8f
            }
            val weightDots = StudioDotMatrixView(host, dotPitchSp = weightPitch, dotColor = style.ink).apply {
                mirrorText(weight)
            }
            quantity.addView(weightDots, LinearLayout.LayoutParams(-2, -2))
        } else {
            quantity.addView(weight,LinearLayout.LayoutParams(-2,-2))
        }
        val unitType = if (style.studio) {
            if (resources.configuration.screenWidthDp >= 840 && !compactStudioLandscape) visual.studioLargeUnit else visual.studioNarrowUnit
        } else visual.unit
        weightUnit=style.text("",unitType,"product/scale/weight/unit",true)
        quantity.addView(weightUnit,LinearLayout.LayoutParams(-2,-2).apply {
            marginStart = style.dp(if (style.studio) 10 else 8)
            if (style.studio) bottomMargin = style.dp(2)
        })
        freshness=style.text("",if (style.studio) visual.studioCaption else TaskProductVisualStyle.auxiliary,
            "product/scale/freshness",true).apply {
            gravity = if (style.studio) android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.CENTER
        }
        val readingGroup = Any()
        if (!style.studio) {
            listOf(readingLabel, quantity, freshness).forEach {
                it.protectRoundedBackdropContent(style.surface, style.dp(12), group = readingGroup)
            }
        }
        val reading=ScaleReadingLayout(host,style,readingLabel,quantity,freshness)
        readingHost.addView(reading,LinearLayout.LayoutParams(-1,0,1f))
        val heroDivider = if (style.studio) {
            View(host).apply { setBackgroundColor(style.border) }.also {
                readingHost.addView(it, LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                    topMargin = style.dp(if (compactStudioLandscape) 8 else 14)
                    bottomMargin = style.dp(if (compactStudioLandscape) 8 else 14)
                })
            }
        } else null
        tare=HoyiUi.button(host,readingHost,getString(R.string.scale_tare),
            primary=true) {
            val service=owner ?: return@button
            if(BuildConfig.MOCK_MODE || !changesAllowed()) {message(getString(R.string.scale_active_guard));return@button}
            service.resetBeanDoseCapture()
            val softwareOnly = service.snapshot.scaleCapabilities?.let { !it.tare && it.softwareTare } == true
            val error = service.tareScale()
            message(error ?: getString(if (softwareOnly) R.string.scale_software_tare_applied else R.string.scale_tare_requested));renderScale()
        }.apply {
            if (style.studio) ScaleStudioChrome.styleTareButton(this, style, primary = true, compact = compactStudioLandscape)
            else style.button(this, primary = true)
            tag="product/scale/tare"
            layoutParams=LinearLayout.LayoutParams(-2,-2).apply {
                gravity=android.view.Gravity.CENTER_HORIZONTAL
                topMargin=if (style.studio) 0 else style.dp(8)
            }
        }
        tareStatus=style.text("",if (style.studio) visual.studioCaption else TaskProductVisualStyle.auxiliary,
            "product/scale/tare-status",true).apply {gravity=android.view.Gravity.CENTER}
        val tareGroup = Any()
        if (!style.studio) {
            listOf(tare, tareStatus).forEach {
                it.protectRoundedBackdropContent(style.surface, style.dp(12), group = tareGroup)
            }
        }
        style.add(readingHost,tareStatus,if (style.studio) 6 else 8)
        trend=ScaleTrendPanel(host,primary,secondary,visual)
        workspace.onPrimarySpaceAvailable={width,height->
            val innerWidth = if (heroCard != null) (width - heroCard.paddingLeft - heroCard.paddingRight).coerceAtLeast(0) else width
            fun natural(view:android.view.View):Int {
                if (view.visibility == View.GONE) return 0
                view.measure(android.view.View.MeasureSpec.makeMeasureSpec(innerWidth,android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(0,android.view.View.MeasureSpec.UNSPECIFIED))
                val params=view.layoutParams as LinearLayout.LayoutParams
                return view.measuredHeight+params.topMargin+params.bottomMargin
            }
            val heroChromeHeight = if (heroCard != null) {
                val divHeight = heroDivider?.let {
                    val p = it.layoutParams as LinearLayout.LayoutParams
                    p.height + p.topMargin + p.bottomMargin
                } ?: 0
                heroCard.paddingTop + heroCard.paddingBottom + divHeight
            } else 0
            val buttonWidth=minOf(innerWidth,style.dp(if (style.studio) 220 else 240)).coerceAtLeast(0)
            (tare.layoutParams as LinearLayout.LayoutParams).width=buttonWidth
            tare.measure(android.view.View.MeasureSpec.makeMeasureSpec(buttonWidth,android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(0,android.view.View.MeasureSpec.UNSPECIFIED))
            val params=tare.layoutParams as LinearLayout.LayoutParams
            reading.requestInline(false)
            val verticalReadingHeight=natural(reading)
            val tareHeight=tare.measuredHeight+params.topMargin+params.bottomMargin
            val explanationHeight=natural(tareStatus)
            val trendRequired=trend.requiredHeight(width)
            reading.requestInline(heroChromeHeight+verticalReadingHeight+tareHeight+explanationHeight+trendRequired>height)
            val readingHeight=natural(reading)
            val required=heroChromeHeight+readingHeight+tareHeight+explanationHeight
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
                val pad = style.dp(if (compactStudioLandscape) 12 else 18)
                setPadding(pad, pad, pad, pad)
                background = ScaleStudioChrome.cardBackground(style, photo = false, compact = compactStudioLandscape)
                keepOwnBackdropTreatment()
            }
        }
        style.add(supportGroups,timerCard)
        val timerReadout = style.column().apply {
            if (!style.studio) protectRoundedBackdropContent(style.surface, style.dp(12))
        }
        style.add(timerCard,timerReadout)
        style.add(timerReadout,style.text(getString(R.string.scale_timer_title),
            if (style.studio) visual.studioCardTitle else TaskProductVisualStyle.section))
        timerValue=style.text("",TaskProductVisualStyle.largeValue,"product/scale/timer/value")
        if (style.studio) {
            timerValue.visibility = View.GONE
            timerReadout.addView(timerValue, LinearLayout.LayoutParams(0, 0))
            val timerDots = StudioDotMatrixView(host, dotPitchSp = if (compactStudioLandscape) 3.4f else 4.2f, dotColor = style.ink, alignStart = true).apply {
                mirrorText(timerValue)
            }
            style.add(timerReadout, timerDots, if (compactStudioLandscape) 8 else 14)
        } else {
            style.add(timerReadout,timerValue,16)
        }
        style.add(timerReadout,style.text(getString(R.string.scale_timer_help),
            if (style.studio) visual.studioCaption else TaskProductVisualStyle.auxiliary,secondary=true),
            if (compactStudioLandscape) 6 else 10)
        // Keep the existing 16dp gap visible between the readout and these controls.
        val timerActions=style.row("product/scale/timer/actions").apply {
            if (!style.studio) protectRoundedBackdropContent(style.surface, style.dp(12))
        }
        style.add(timerCard,timerActions, if (compactStudioLandscape) 10 else 16)
        timerToggle=HoyiUi.button(host,timerActions,getString(R.string.scale_timer_start)) {
            if(timer.running)timer.pause(MobileMonotonicClock.elapsedRealtime())else timer.start(MobileMonotonicClock.elapsedRealtime());renderScale()
        }.apply {
            if (style.studio) ScaleStudioChrome.styleTimerToggle(this, style, running = false)
            else style.button(this, primary = false, outline = true)
            tag="product/scale/timer/toggle"
            layoutParams=LinearLayout.LayoutParams(0,-2,1f).apply {marginEnd=style.dp(if (style.studio) 10 else 16)}
        }
        val timerReset = toolLink(timerActions,getString(R.string.scale_timer_reset),centered=true) {timer.reset();renderScale()}.apply {
            if (style.studio) ScaleStudioChrome.styleTimerReset(this, style)
            else style.button(this, outline = false)
            tag="product/scale/timer/reset"
            layoutParams=LinearLayout.LayoutParams(0,-2,1f)
        }
        val device=style.column("product/scale/device").apply {
            if (style.studio) {
                val hPad = style.dp(if (compactStudioLandscape) 12 else 18)
                val tPad = style.dp(if (compactStudioLandscape) 12 else 16)
                val bPad = style.dp(if (compactStudioLandscape) 8 else 10)
                setPadding(hPad, tPad, hPad, bPad)
                background = ScaleStudioChrome.cardBackground(style, photo = false, compact = compactStudioLandscape)
                keepOwnBackdropTreatment()
            } else {
                protectRoundedBackdropContent(style.surface, style.dp(12), photoFill = photoTint)
            }
        }
        style.add(supportGroups,device)
        style.add(device,style.text(getString(R.string.scale_device_section),
            if (style.studio) visual.studioCardTitle else TaskProductVisualStyle.section))
        var firstDeviceRow=true
        fun deviceRow(label:Int,id:String,withStatusDot:Boolean=false):TextView {
            device.addView(android.view.View(host).apply {setBackgroundColor(style.border)},
                LinearLayout.LayoutParams(-1,style.dp(1)).apply {
                    topMargin=if(firstDeviceRow)style.dp(if (style.studio) 12 else 16) else 0
                })
            firstDeviceRow=false
            val row=style.row().apply {
                gravity=android.view.Gravity.CENTER_VERTICAL
                setPadding(0,style.dp(if (style.studio) 6 else 8),0,style.dp(if (style.studio) 6 else 8))
                minimumHeight=style.dp(if (style.studio) 44 else 48)
            }
            style.add(device,row)
            row.addView(style.text(getString(label),TaskProductVisualStyle.auxiliary,secondary=true),
                LinearLayout.LayoutParams(0,-2,.38f).apply {marginEnd=style.dp(8)})
            if (withStatusDot && style.studio) {
                val valueGroup = style.row().apply {
                    gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                }
                val dot = View(host).apply {
                    background = ScaleStudioChrome.statusDotDrawable(style, ScaleStatusTone.INACTIVE, 7)
                }
                deviceStatusDot = dot
                valueGroup.addView(dot, LinearLayout.LayoutParams(style.dp(7), style.dp(7)).apply {
                    marginEnd = style.dp(6)
                })
                val valueView = style.text("", TaskProductVisualStyle.body, id).apply {
                    gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                    valueGroup.addView(this, LinearLayout.LayoutParams(-2, -2))
                }
                row.addView(valueGroup, LinearLayout.LayoutParams(0, -2, .62f))
                return valueView
            }
            return style.text("",TaskProductVisualStyle.body,id).apply {
                gravity=android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                fontFeatureSettings = "tnum"
                row.addView(this,LinearLayout.LayoutParams(0,-2,.62f))
            }
        }
        deviceStatus=deviceRow(R.string.scale_device_status_label,"product/scale/device-status",withStatusDot=true)
        battery=deviceRow(R.string.scale_device_battery_label,"product/scale/battery")
        val capDivider = View(host).apply {
            setBackgroundColor(style.border)
            visibility = View.GONE
        }
        device.addView(capDivider, LinearLayout.LayoutParams(-1, style.dp(1)))
        deviceCapabilitiesDivider = capDivider
        val capRow = style.column("product/scale/device-capabilities").apply {
            setPadding(0, style.dp(if (style.studio) 8 else 10), 0, style.dp(if (style.studio) 8 else 10))
            visibility = View.GONE
        }
        style.add(capRow, style.text(getString(R.string.scale_capabilities_title), TaskProductVisualStyle.auxiliary, secondary = true))
        deviceCapabilities = style.text("", TaskProductVisualStyle.auxiliary, "product/scale/device-capabilities-text", secondary = false).apply {
            style.add(capRow, this, 4)
        }
        style.add(device, capRow)
        deviceCapabilitiesRow = capRow
        if (style.studio) {
            device.addView(View(host).apply { setBackgroundColor(style.border) },
                LinearLayout.LayoutParams(-1, style.dp(1)))
            connectionButton = HoyiUi.button(host, device, getString(R.string.scale_connect)) {
                val state = owner?.snapshot?.scaleState ?: DeviceState.DISCONNECTED
                if (ScaleCooldownPresentation.shouldShowReconnectPrimary(state, hasRememberedScale())) {
                    triggerReconnectNow()
                } else {
                    openQuickConnectDialog()
                }
            }.apply {
                ScaleStudioChrome.styleDeviceActionRow(this, style)
                tag = "product/scale/connect"
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            device.addView(View(host).apply { setBackgroundColor(style.border) },
                LinearLayout.LayoutParams(-1, style.dp(1)))
            scanChangeButton = HoyiUi.button(host, device, getString(R.string.ux_scale_secondary_scan_change)) {
                openQuickConnectDialog()
            }.apply {
                ScaleStudioChrome.styleDeviceActionRow(this, style)
                tag = "product/scale/scan-change"
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            device.addView(View(host).apply { setBackgroundColor(style.border) },
                LinearLayout.LayoutParams(-1, style.dp(1)))
            HoyiUi.button(host, device, getString(R.string.scale_settings)) { host.openSettingsSection("scale") }.apply {
                ScaleStudioChrome.styleDeviceActionRow(this, style)
                tag = "product/scale/settings"
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
        } else {
            connectionButton=toolLink(device,getString(R.string.scale_connect)) {
                val state = owner?.snapshot?.scaleState ?: DeviceState.DISCONNECTED
                if (ScaleCooldownPresentation.shouldShowReconnectPrimary(state, hasRememberedScale())) {
                    triggerReconnectNow()
                } else {
                    openQuickConnectDialog()
                }
            }.apply {
                style.button(this);HomeVisualIcon.buttonIcon(this,"chevron",atEnd=true);tag="product/scale/connect"
                layoutParams=LinearLayout.LayoutParams(-1,-2).apply {topMargin=style.dp(16)}
            }
            scanChangeButton = toolLink(device, getString(R.string.ux_scale_secondary_scan_change)) {
                openQuickConnectDialog()
            }.apply {
                style.button(this); HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true); tag = "product/scale/scan-change"
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(8) }
            }
            toolLink(device,getString(R.string.scale_settings)) {host.openSettingsSection("scale")}.apply {
                style.button(this);HomeVisualIcon.buttonIcon(this,"chevron",atEnd=true);tag="product/scale/settings"
                layoutParams=LinearLayout.LayoutParams(-1,-2).apply {topMargin=style.dp(8)}
            }
        }
        if (!style.studio) {
            listOf(timerToggle, timerReset).forEach {
                it.protectRoundedBackdropContent(style.surface, style.dp(12), photoOnly = true)
            }
        }
        var showingPhoto = false
        root.observeActiveWallpaper((host.application as MobileApplication).pageBackgrounds) { photo ->
            if (showingPhoto == photo) return@observeActiveWallpaper
            showingPhoto = photo
            val inset = if (photo) style.dp(8) else 0
            val compactInset = if (photo) style.dp(4) else 0
            headerWords?.setPaddingRelative(inset, 0, inset, 0)
            if (style.studio) {
                heroCard?.background = ScaleStudioChrome.cardBackground(style, photo = photo, compact = compactStudioLandscape)
                timerCard.background = ScaleStudioChrome.cardBackground(style, photo = photo, compact = compactStudioLandscape)
                device.background = ScaleStudioChrome.cardBackground(style, photo = photo, compact = compactStudioLandscape)
                trend.setWallpaperActive(photo)
            } else {
                timerReadout.setPaddingRelative(inset, compactInset, inset, compactInset)
                device.setPaddingRelative(inset, inset, inset, inset)
                tareStatus.setPaddingRelative(inset, compactInset, inset, compactInset)
                (tareStatus.layoutParams as LinearLayout.LayoutParams).apply {
                    width = if (photo) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT
                    gravity = if (photo) android.view.Gravity.CENTER_HORIZONTAL else -1
                }
                if (photo) {
                    // The button already paints its own enabled, disabled and focused states.
                    tare.keepOwnBackdropTreatment()
                    tareStatus.protectRoundedBackdropContent(style.surface, style.dp(12))
                    timerActions.setTag(R.id.page_backdrop_content, null)
                } else {
                    listOf(tare, tareStatus).forEach {
                        it.protectRoundedBackdropContent(style.surface, style.dp(12), group = tareGroup)
                    }
                    timerActions.protectRoundedBackdropContent(style.surface, style.dp(12))
                }
            }
            root.requestLayout()
        }
        // Construction only: keep the timer first; short-height trend details follow the routine tools.
        secondary.findViewWithTag<android.view.View>("scale-trend-fallback")?.let { fallback ->
            secondary.removeView(fallback)
            secondary.addView(fallback,LinearLayout.LayoutParams(-1,-2).apply {topMargin=style.dp(if (style.studio) 14 else 16)})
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
        val live=snapshot?.let {LiveTelemetry.scale(service.displayScaleObservation(it.scaleObservation),it.scaleState,now)}
        val digits=if(getSharedPreferences("scale_tool",MODE_PRIVATE).getBoolean("one_decimal",false))1 else 2
        setWeightReading(live?.let {getString(R.string.scale_weight_format,String.format(Locale.getDefault(),"%.${digits}f",it.hundredthsGram/100.0))}
            ?: getString(R.string.scale_unavailable))
        val freshnessTone = when {
            snapshot?.scaleState != DeviceState.READY -> ScaleStatusTone.INACTIVE
            live == null || BuildConfig.MOCK_MODE -> ScaleStatusTone.CAUTION
            live.evidence == ScaleEvidence.OFFLINE_CANDIDATE -> ScaleStatusTone.CAUTION
            live.evidence == ScaleEvidence.LIVE_READ_ONLY && (!live.capabilities.softwareTare || !live.capabilities.unitVerified) -> ScaleStatusTone.CAUTION
            else -> ScaleStatusTone.LIVE
        }
        freshness.setIfChanged(getString(when {
            snapshot?.scaleState!=DeviceState.READY->R.string.scale_disconnected
            live==null->R.string.scale_stale
            BuildConfig.MOCK_MODE->R.string.scale_mock_notice
            live.evidence==ScaleEvidence.OFFLINE_CANDIDATE->R.string.scale_offline_evidence
            live.evidence==ScaleEvidence.LIVE_READ_ONLY && live.capabilities.softwareTare->R.string.scale_read_only_software_live
            live.evidence==ScaleEvidence.LIVE_READ_ONLY->R.string.scale_read_only_live
            live.evidence==ScaleEvidence.DOCUMENTED_TRANSPORT && live.eligibleForTargetWeight->R.string.scale_documented_target_live
            live.evidence==ScaleEvidence.DOCUMENTED_TRANSPORT->R.string.scale_documented_live
            else->R.string.scale_live
        }))
        studioPalette?.takeIf { it.studio }?.let { style ->
            if (renderedFreshnessTone != freshnessTone) {
                renderedFreshnessTone = freshnessTone
                ScaleStudioChrome.applyFreshnessBadge(freshness, style, freshnessTone)
            }
        }
        presentScaleConnection(deviceStatus, connectionButton, snapshot?.scaleState ?: DeviceState.DISCONNECTED,
            live?.secondaryHundredthsGram, indicatorDot = deviceStatusDot, style = studioPalette,
            nonGramUnit = snapshot?.scaleNonGramUnit)
        val scaleStateNow = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val rememberedNow = hasRememberedScale()
        val reconnectPrimary = ScaleCooldownPresentation.shouldShowReconnectPrimary(scaleStateNow, rememberedNow)
        if (reconnectPrimary) {
            connectionButton.setIfChanged(getString(R.string.ux_scale_primary_reconnect))
            scanChangeButton.visibility = View.VISIBLE
        } else {
            scanChangeButton.visibility = View.GONE
        }
        val app = requireActivity().application as MobileApplication
        val scalePaused = scaleStateNow != DeviceState.READY && app.autoConnect.paused(io.openhoyi.session.DeviceRole.BOOKOO)
        cooldownBar.visibility = if (scalePaused) View.VISIBLE else View.GONE
        if (scalePaused) {
            val rem = app.autoConnect.remainingPauseMs(io.openhoyi.session.DeviceRole.BOOKOO)
            cooldownText.setIfChanged(
                rem?.let { getString(R.string.ux_scale_cooldown_countdown, ScaleCooldownPresentation.formatRemaining(it)) }
                    ?: getString(R.string.ux_scale_cooldown_paused),
            )
        }
        if (::trend.isInitialized) trend.present(service?.scaleTrendAt(now).orEmpty(), now, freshness.text.toString())
        val hasBattery = live?.batteryPercent?.takeIf { live.capabilities.battery && it in 0..100 } != null
        battery.setIfChanged(live?.batteryPercent?.takeIf {live.capabilities.battery && it in 0..100}
            ?.let {getString(R.string.scale_battery_value,it)} ?: getString(R.string.scale_battery_unavailable))
        studioPalette?.takeIf { it.studio }?.let { style ->
            val targetColor = if (hasBattery) style.ink else style.muted
            if (battery.currentTextColor != targetColor) battery.setTextColor(targetColor)
        }
        val connected = snapshot?.scaleState == DeviceState.READY
        val realScale = !BuildConfig.MOCK_MODE || service?.isFirmwareVmActive == true
        val capTags = snapshot?.scaleCapabilities?.takeIf { connected && realScale }?.let {
            ScaleCapabilityPresentation.tagsFor(it, snapshot.scaleObservation?.evidence)
        }.orEmpty()
        val capSummary = if (capTags.isEmpty()) "" else ScaleCapabilityPresentation.summaryLine(requireContext(), capTags)
        deviceCapabilities?.setIfChanged(capSummary)
        val showCaps = capSummary.isNotEmpty()
        val capVisibility = if (showCaps) View.VISIBLE else View.GONE
        deviceCapabilitiesRow?.let { if (it.visibility != capVisibility) it.visibility = capVisibility }
        deviceCapabilitiesDivider?.let { if (it.visibility != capVisibility) it.visibility = capVisibility }
        val allowed=changesAllowed()
        guard.setIfChanged(if(service!=null && !allowed)getString(R.string.scale_active_guard)else "")
        guard.visibility=if(guard.text.isEmpty())android.view.View.GONE else android.view.View.VISIBLE
        tare.setIfChanged(getString(if (service?.tareState in setOf(StandaloneTare.State.UNKNOWN, StandaloneTare.State.FAILED))
            R.string.scale_tare_retry else R.string.scale_tare))
        val softwareTareMode = connected && realScale && snapshot?.scaleCapabilities?.let { !it.tare && it.softwareTare } == true
        tare.isEnabled=realScale && allowed && connected && snapshot?.scaleCapabilities?.supportsAnyTare==true &&
            (!softwareTareMode || live != null) &&
            service?.tareState !in setOf(StandaloneTare.State.WRITING,StandaloneTare.State.WAITING_ZERO)
        tareStatus.presentScaleTareStatus(
            state = service?.tareState,
            unsupported = connected && realScale && snapshot?.scaleCapabilities?.supportsAnyTare == false,
            disconnected = !connected,
            stale = connected && live == null,
            style = studioPalette,
            softwareTareMode = softwareTareMode,
            softwareTareActive = service?.manualSoftwareTareActive == true,
            softwareTareUnverifiedUnit = snapshot?.scaleCapabilities?.unitVerified == false,
        )
        val tenths=timer.elapsedMs(now)/100
        timerValue.setIfChanged(getString(R.string.scale_timer_format,tenths/600,(tenths/10)%60,tenths%10))
        timerToggle.setIfChanged(getString(if(timer.running)R.string.scale_timer_pause else R.string.scale_timer_start))
        studioPalette?.takeIf { it.studio }?.let { style ->
            if (renderedTimerRunning != timer.running) {
                renderedTimerRunning = timer.running
                ScaleStudioChrome.styleTimerToggle(timerToggle, style, running = timer.running)
            }
        }
        capture?.isEnabled=stableDose(now)!=null
        connectionButton.isEnabled=service==null || allowed
        scanChangeButton.isEnabled=service==null || allowed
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
