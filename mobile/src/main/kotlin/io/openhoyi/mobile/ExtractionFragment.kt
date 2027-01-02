package io.openhoyi.mobile

import io.openhoyi.session.MachineWriteRecoveryState

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.util.TypedValue
import android.view.WindowInsets
import android.view.View
import android.widget.*
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.DeviceState
import io.openhoyi.session.StopReason
import java.util.Locale

/** A screen never owns BLE. Explicit start or a one-shot shortcut tap can start; navigation cannot. */
class ExtractionFragment : androidx.fragment.app.Fragment() {
    private val host get() = requireActivity() as ThemedActivity
    private val taskHost get() = checkNotNull(host.extractionPageHost)
    private val application get() = host.application
    private val MODE_PRIVATE=android.content.Context.MODE_PRIVATE
    private fun getColor(id:Int)=requireContext().getColor(id)
    private fun getSharedPreferences(name:String,mode:Int)=host.getSharedPreferences(name,mode)
    private fun checkSelfPermission(permission:String)=host.checkSelfPermission(permission)
    private val serviceObserver:(MobileService?)->Unit={service=it;render()}
    private val visual by lazy { ExtractionHistoryVisualStyle(host) }
    private val style get() = visual.palette
    private val readoutGroups = mutableMapOf<TextView, HistoryQuantity>()
    internal lateinit var feedbackUi: BrewFeedbackDialog
        private set
    private val machineAlarms by lazy { MachineAlarms(host) }
    private var presetSlot = 7
    fun setPresetSlot(slot:Int, refresh: Boolean = false) {
        val next=slot.takeIf { it in 1..5 } ?: 7
        if (presetSlot != next || refresh) { presetSlot = next; if (::readiness.isInitialized) render() }
    }
    internal fun clearReference() {
        referenceId = null
        referenceAllowAnyCurve = false
        if (view != null) loadReference(null, referenceCurveId)
    }
    private var service: MobileService? = null
    private var visible = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var curveSummary: TextView
    private lateinit var overviewHeading: TextView
    private lateinit var recipeSummary: TaskRecipeSummary
    private lateinit var unconfirmedDoseBanner: TextView
    private var pendingReferenceShotId: String? = null
    private lateinit var deviceSummary: TextView
    private lateinit var shotSummary: TextView
    private lateinit var readiness: TextView
    private lateinit var automaticReview: ShotReviewToolEntry
    private var automaticReviewId: String? = null
    private var unbindAutomaticReview: (() -> Unit)? = null
    private var automaticReviewDialog: AlertDialog? = null
    private lateinit var chooseCurve: Button
    private lateinit var connectDevices: Button
    private lateinit var chooseBeans: Button
    private lateinit var detailsButton: Button
    private lateinit var live: TextView
    private lateinit var elapsedValue: TextView
    private lateinit var pressureValue: TextView
    private lateinit var scaleReadout: ExtractionScaleReadoutView
    private lateinit var scaleTareButton: Button
    private lateinit var actionBlockBanner: LinearLayout
    private lateinit var actionBlockMessage: TextView
    private lateinit var actionBlockFixButton: Button
    private var actionBlockFixHandler: (() -> Unit)? = null
    private lateinit var weightValue: TextView
    private lateinit var quantityLabel: TextView
    private lateinit var temperatureValue: TextView
    private lateinit var waterValue: TextView
    private lateinit var preparationTools: LinearLayout
    private lateinit var preparationSummary: TextView
    private lateinit var flowValue: TextView
    private lateinit var weightTarget: TextView
    private lateinit var preparationStatus: TextView
    private lateinit var notificationStatus: TextView
    private lateinit var alarmStatus: TextView
    private lateinit var rightLeverMismatchBanner: LinearLayout
    private lateinit var preheatRecoveryBanner: LinearLayout
    private lateinit var preheatRecoveryMessage: TextView
    private lateinit var missingScaleBanner: LinearLayout
    private lateinit var missingScaleMessage: TextView
    private lateinit var dynamicIsland: ExtractionDynamicIslandView
    private lateinit var compareButton: ExtractionCompareButton
    private var compactControlsActive: Boolean = false
    private lateinit var missingScaleConnectButton: Button
    private var lastPreheatRecoveryFeedback: String? = null
    private var dismissedRightLeverMismatchShotId: String? = null
    private lateinit var chart: ExtractionOverlayView
    private lateinit var extractionWorkspace: TaskExtractionWorkspace
    private lateinit var recipeDock: ExtractionRecipeDock
    private var axisSeedTrace: Pair<String, ShotRecipeSnapshot?>? = null
    private var axisSeedRanges: Map<ChartMetric, ChartRange> = emptyMap()
    internal data class StatusNotice(val signal: ExtractionStatusPresentation.Signal,val detail: String)
    private var statusNotices: List<StatusNotice> = emptyList()
    private val statusTransitions = ExtractionStatusPresentation.Transitions()
    private var statusDetailsText: TextView? = null
    private var statusDetailsDialog: AlertDialog? = null
    private var recipeSheetView: LiveRecipeSheetView? = null
    private var recipeSheetDialog: AlertDialog? = null
    private var latestStageOverlay: LiveChartStageOverlay? = null
    private val stageOverlayLabels by lazy { LiveChartStageOverlay.Labels.from(host) }
    private val stageRecipePreference by lazy { LiveStageRecipePreference(host) }
    private var stopStageRecipeObserver: (() -> Unit)? = null
    private var stopDefaultBeanObserver: (() -> Unit)? = null
    private var statusMenuButton: Button? = null
    private lateinit var chartToolsButton: Button
    private var seriesSelector: ChartSeriesSelector? = null
    private var toolsDialog: AlertDialog? = null
    private var toolsPanel: ExtractionToolsDialog? = null
    private val toolsMenuButtons = linkedMapOf<Button, Button>()
    private val transientDialogs = mutableListOf<AlertDialog>()
    private fun showTransient(builder: AlertDialog.Builder) {
        transientDialogs += AppDialog.show(builder.create())
    }
    private lateinit var referenceStatus: TextView
    private lateinit var traceCurve: TextView
    private lateinit var referenceChoice: Button
    private lateinit var stageTargets: TextView
    private var referenceId: String? = null
    private var referenceStartedAtMs: Long? = null
    private var referenceCurveId: String? = null
    private var referenceAllowAnyCurve: Boolean = false
    private var currentIslandItems: List<ExtractionIslandQueue.Item> = emptyList()
    private var lastToolBadgeDot = ExtractionIslandPolicy.ToolBadge.NONE
    private enum class StartButtonTone { READY, PREHEATING, COOLING, BLOCKED }
    private lateinit var start: Button
    private lateinit var protectedStart: Button
    private var protectedStartReason: String? = null
    private var appliedStartSurface: Triple<Button, StartButtonTone, Boolean>? = null
    private lateinit var stop: Button
    private lateinit var prepare: Button
    private lateinit var cancelPrepare: Button
    private lateinit var pageHeader: LinearLayout
    private lateinit var actionButtonsContainer: LinearLayout
    private lateinit var actionDockContainer: LinearLayout
    private var mockManualLeverButton: Button? = null
    private var portraitLiveLayout: Boolean = false
    private var phoneDeviceLayout: Boolean = false
    private var compactLandscapeLayout: Boolean = false
    private lateinit var pageBody: LinearLayout
    private lateinit var compactClock: TextView
    private lateinit var compactElapsed: TextView
    private lateinit var compactTemperature: TextView
    private lateinit var compactMode: TextView
    private lateinit var compactGuidance: TextView
    private lateinit var compactIdentity: TextView
    private lateinit var compactBean: ExtractionHeaderBeanPillView
    private lateinit var beanQuickAction: ExtractionBeanQuickActionView
    private lateinit var compactBeanBinder: ExtractionHeaderBeanBinder
    private lateinit var identityRow: ExtractionIdentityRow
    private lateinit var pendingRecipeLabel: PendingRecipeLabel
    private lateinit var headerWords: LinearLayout
    private lateinit var supportReadings: LinearLayout
    private lateinit var chartHost: FrameLayout
    private lateinit var liveHeading: TextView
    private lateinit var modeBadge: TextView
    private lateinit var advancedTargetPill: Button
    private var studioTelemetry: StudioLiveTelemetryPanel? = null
    // Chrome compaction must not depend on height that this same chrome consumes.
    // The workspace independently uses its actual remaining width and height.
    private val compactChrome get() = resources.configuration.screenHeightDp < 500 || resources.configuration.screenWidthDp < 840
    private val refresh = object : Runnable {
        override fun run() { render(); if (visible) handler.postDelayed(this, 250) }
    }
    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): View {
        setPresetSlot(savedInstanceState?.getInt(PresetSlots.EXTRA_SLOT) ?: arguments?.getInt(PresetSlots.EXTRA_SLOT) ?: 7)
        referenceId = savedInstanceState?.getString("referenceShotId")
        referenceAllowAnyCurve = savedInstanceState?.getBoolean("referenceAllowAnyCurve") ?: false
        feedbackUi = BrewFeedbackDialog(host, savedInstanceState)
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.page)
            host.installPageBackdrop(this, style.page)

        }
        val portraitLive = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        portraitLiveLayout = portraitLive
        phoneDeviceLayout = TaskLayoutPolicy.isPhone(resources.configuration.smallestScreenWidthDp)
        val compactLandscape = TaskLayoutPolicy.compactLandscapeExtraction(resources.configuration.screenHeightDp, portraitLive)
        val phoneLandscape = TaskLayoutPolicy.isPhoneLandscape(
            portrait = portraitLive,
            smallestScreenWidthDp = resources.configuration.smallestScreenWidthDp,
            availableHeightDp = resources.configuration.screenHeightDp,
        )
        compactLandscapeLayout = compactLandscape
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val verticalPad = dp(if (compactLandscape) 2 else 4)
            val bottomPad = if (phoneLandscape) dp(HomeLandscapeBudget.phoneLandscapeExtractionBottomPaddingDp(0)) else verticalPad
            setPadding(dp(if (compactLandscape) 6 else 10), verticalPad, dp(if (compactLandscape) 6 else 10), bottomPad)
            clipToPadding = false
        }
        if (phoneLandscape) {
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val insetBottomDp = (root.paddingBottom / resources.displayMetrics.density).toInt()
                val desiredBottom = dp(HomeLandscapeBudget.phoneLandscapeExtractionBottomPaddingDp(insetBottomDp))
                if (content.paddingBottom != desiredBottom) {
                    content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, desiredBottom)
                }
            }
        }
        pageBody = content
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        pageHeader = HoyiUi.header(host, content, getString(R.string.extraction_title),
            if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_subtitle) else null)
        style.styleHeader(pageHeader)
        pageHeader.removeViewAt(0)
        val identityType = when {
            compactLandscape -> TaskProductVisualStyle.Type(16, 550, 22)
            portraitLive -> TaskProductVisualStyle.Type(18, 550, 26)
            else -> TaskProductVisualStyle.Type(19, 550, 26)
        }
        val metaType = if (compactLandscape) TaskProductVisualStyle.Type(14, 400, 20) else TaskProductVisualStyle.Type(15, 400, 22)
        val tempType = if (compactLandscape) TaskProductVisualStyle.Type(15, 500, 20) else TaskProductVisualStyle.Type(16, 500, 22)
        compactIdentity = style.text("", identityType, "product/extraction/identity").apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        compactBean = ExtractionHeaderBeanPillView(
            context = host,
            style = style,
            visual = visual,
            compact = compactLandscape,
        )
        identityRow = ExtractionIdentityRow(host, compactIdentity, compactBean, dp(if (compactLandscape) 6 else 8))
        compactClock = style.text("", metaType, "product/extraction/clock").apply {
            if (compactLandscape) { setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END }
        }
        compactElapsed = style.text("", metaType, "product/extraction/elapsed").apply {
            if (compactLandscape) setSingleLine(true)
        }
        compactTemperature = style.text("— °C", tempType, "product/extraction/live-temperature").apply {
            setSingleLine(true)
            fontFeatureSettings = "tnum"
        }
        compactMode = style.text(if(BuildConfig.MOCK_MODE) "Mock" else "",
            if (compactLandscape) TaskProductVisualStyle.Type(13, 400, 18) else TaskProductVisualStyle.Type(15, 400, 22),
            "product/extraction/mode", true).apply {
            visibility = if (BuildConfig.MOCK_MODE) View.VISIBLE else View.GONE
            if (compactLandscape) setSingleLine(true)
        }
        fun headerDivider() = android.graphics.drawable.GradientDrawable().apply {
            setColor(visual.liveSeparator); setBounds(0, 0, dp(1), dp(if (compactLandscape) 14 else 18))
        }
        listOf(compactClock,compactElapsed,compactTemperature,compactMode).forEach { field ->
            field.setCompoundDrawablesRelative(headerDivider(),null,null,null);field.compoundDrawablePadding=dp(if (compactLandscape) 8 else 12)
        }
        compactGuidance = style.text("", TaskProductVisualStyle.auxiliary, "product/extraction/inline-guidance", true)
        val portraitHeader=resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT
        val portraitIdentityRow=if(portraitHeader) style.row().apply {gravity=android.view.Gravity.CENTER_VERTICAL} else null
        val portraitMetadataRow = if (portraitHeader) style.row().apply { gravity = android.view.Gravity.CENTER_VERTICAL } else null
        headerWords = if(portraitHeader) style.column().apply {
            portraitIdentityRow!!.addView(identityRow,LinearLayout.LayoutParams(0,-2,1f))
            addView(portraitIdentityRow,LinearLayout.LayoutParams(-1,-2))
            val metadataFields = listOf(compactClock, compactElapsed, compactTemperature, compactMode)
            val metadata = object : android.view.ViewGroup(host) {
                private val gapX = dp(8)
                private val gapY = dp(2)
                private val rowIndex = IntArray(metadataFields.size)
                private val rowHeight = IntArray(metadataFields.size)
                private val rowX = IntArray(metadataFields.size)
                private var rows = 0
                private fun applyDivider(field: TextView, show: Boolean) {
                    val has = field.compoundDrawablesRelative[0] != null
                    if (show && !has) {
                        field.setCompoundDrawablesRelative(headerDivider(), null, null, null)
                        field.compoundDrawablePadding = dp(12)
                    } else if (!show && has) {
                        field.setCompoundDrawablesRelative(null, null, null, null)
                    }
                }
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val maxWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
                        else MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
                    val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    val bounded = MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
                    var x = 0
                    var r = 0
                    var currentRowHeight = 0
                    var totalHeight = 0
                    var maxUsedWidth = 0
                    for (i in 0 until childCount) {
                        val child = getChildAt(i) as TextView
                        if (child.visibility == View.GONE) continue
                        val startsLine = x == 0
                        applyDivider(child, !startsLine)
                        child.measure(natural, natural)
                        var w = child.measuredWidth
                        if (!startsLine && x + gapX + w > maxWidth) {
                            rowHeight[r] = currentRowHeight
                            totalHeight += currentRowHeight + gapY
                            r++
                            x = 0
                            currentRowHeight = 0
                            applyDivider(child, false)
                            child.measure(natural, natural)
                            w = child.measuredWidth
                        }
                        if (w > maxWidth) {
                            child.measure(bounded, natural)
                            w = child.measuredWidth
                        }
                        rowIndex[i] = r
                        rowX[i] = if (x == 0) 0 else x + gapX
                        x = rowX[i] + w
                        if (x > maxUsedWidth) maxUsedWidth = x
                        if (child.measuredHeight > currentRowHeight) currentRowHeight = child.measuredHeight
                    }
                    rowHeight[r] = currentRowHeight
                    totalHeight += currentRowHeight
                    rows = r + 1
                    setMeasuredDimension(resolveSize(maxUsedWidth, widthMeasureSpec), resolveSize(totalHeight, heightMeasureSpec))
                }
                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                    val rowTop = IntArray(rows)
                    var y = 0
                    for (row in 0 until rows) {
                        rowTop[row] = y
                        y += rowHeight[row] + gapY
                    }
                    for (i in 0 until childCount) {
                        val child = getChildAt(i)
                        if (child.visibility == View.GONE) continue
                        val row = rowIndex[i]
                        val top = rowTop[row] + (rowHeight[row] - child.measuredHeight) / 2
                        val left = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) width - rowX[i] - child.measuredWidth else rowX[i]
                        child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
                    }
                }
            }
            metadataFields.forEach { metadata.addView(it) }
            portraitMetadataRow!!.addView(metadata, LinearLayout.LayoutParams(0, -2, 1f))
            addView(portraitMetadataRow,LinearLayout.LayoutParams(-1,-2))
            addView(compactGuidance,LinearLayout.LayoutParams(-1,-2))
        } else object : LinearLayout(host) {
            init {
                gravity = android.view.Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                setPaddingRelative(0, 0, dp(6), 0)
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                val items = listOf<View>(identityRow,compactClock,compactElapsed,compactTemperature,compactMode,compactGuidance)
                items.forEach { it.measure(natural,natural) }
                val available = View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                val secondaryItems = listOf(compactClock,compactElapsed,compactTemperature,compactMode,compactGuidance)
                val visibleSecondary = secondaryItems.filter { it.visibility != View.GONE }
                val itemGap = dp(if (compactLandscape) 6 else 8)
                val secondaryWidth = visibleSecondary.sumOf { it.measuredWidth } + visibleSecondary.size * itemGap
                val stacked = !compactLandscape && available < dp(112) + secondaryWidth + dp(8)
                val naturalFits = identityRow.measuredWidth + secondaryWidth + dp(8) <= available
                orientation = if (stacked) VERTICAL else HORIZONTAL
                items.forEachIndexed { index, child ->
                    val width = if (stacked) -1 else if (index == 0 && !naturalFits) 0 else -2
                    val weight = if (!stacked && index == 0 && !naturalFits) 1f else 0f
                    val gap = if (!stacked && index > 0) itemGap else 0
                    val current = child.layoutParams as LayoutParams
                    if (current.width != width || current.weight != weight || current.marginStart != gap)
                        child.layoutParams = LayoutParams(width, -2, weight).apply { marginStart = gap }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        if(!portraitHeader) listOf<View>(identityRow, compactClock, compactElapsed, compactTemperature, compactMode, compactGuidance).forEach { headerWords.addView(it) }
        pageHeader.addView(headerWords, 0, LinearLayout.LayoutParams(0, -2, 1f))
        pageHeader.minimumHeight = dp(if (compactLandscape) 44 else if (style.studio) 42 else 56)
        pageHeader.background = if (style.studio) {
            null
        } else {
            android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
                android.graphics.drawable.ColorDrawable(visual.liveSeparator),
            )).apply {
                setLayerGravity(1, android.view.Gravity.BOTTOM)
                setLayerHeight(1, dp(1).coerceAtLeast(1))
                setLayerInset(1, dp(if (portraitLive) 12 else 14), 0, dp(if (portraitLive) 12 else 14), 0)
            }
        }
        pageHeader.setPadding(
            dp(if (compactLandscape) 10 else if (portraitLive) 12 else 16),
            dp(if (compactLandscape) 2 else 4),
            dp(if (compactLandscape) 10 else if (portraitLive) 12 else 16),
            dp(if (compactLandscape) 2 else 4),
        )
        pageHeader.tag = "product/extraction/header"
        // Secondary prose remains available in a details dialog, not in the plot's height budget.
        val details = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        overviewHeading = HoyiUi.label(host, details, getString(R.string.extraction_overview), 17, true)
        modeBadge = text(details, getString(R.string.extraction_mock_subtitle), 12)
        shotSummary = text(details, getString(R.string.extraction_shot_initial), 13)
        liveHeading = text(details, getString(R.string.extraction_live_data), 15)
        live = text(details, "", 13)
        weightTarget = text(details, "", 14)
        referenceStatus = text(details, getString(R.string.reference_off), 13)
        traceCurve = text(details, "", 13)
        stageTargets = text(details, "", 13)
        readiness = text(content, getString(R.string.extraction_waiting_service), 14, true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val workspace = TaskExtractionWorkspace(host, visual).also { extractionWorkspace = it }
        if (style.studio && !compactLandscape) {
            compactElapsed.visibility = View.GONE
            compactTemperature.visibility = View.GONE
            studioTelemetry = StudioLiveTelemetryPanel(host, style).also { panel ->
                content.addView(panel, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(6)
                })
            }
        }
        content.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = 0 })
        val plotColumn = workspace.primaryBody
        val sidePanel = workspace.secondaryBody.apply {
            tag = "product/extraction/support"
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val summaryShield = Any()
        fun View.protectSummary() = protectRoundedBackdropContent(style.surface, dp(12), group = summaryShield)
        style.add(sidePanel, style.text(getString(R.string.task_extraction_supporting), TaskProductVisualStyle.auxiliary, secondary = true)
            .apply { protectSummary() })
        curveSummary = text(sidePanel, getString(R.string.extraction_curve_initial), 16, true).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "full-text-details"
            style.apply(this, TaskProductVisualStyle.title); setPadding(0, dp(16), 0, dp(16))
        }
        curveSummary.protectSummary()
        recipeSummary = TaskRecipeSummary(host, visual).apply { protectSummary() }
        sidePanel.addView(recipeSummary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
        unconfirmedDoseBanner = visual.palette.text("", TaskProductVisualStyle.auxiliary, "product/extraction/unconfirmed-dose").apply {
            visibility = View.GONE
            setTextColor(visual.warningInk)
            background = visual.palette.shape(visual.warningSurface, outline = true, radius = 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            keepOwnBackdropTreatment()
            setOnClickListener { startActivity(Intent(host, BeanPreparationActivity::class.java)) }
        }
        sidePanel.addView(unconfirmedDoseBanner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        deviceSummary = text(sidePanel, getString(R.string.extraction_devices_initial), 14).apply { protectSummary() }
        val metrics = TaskLiveReadouts(host, visual)
        // Replaced by the chart's single four-metric strip; detached legacy readouts remain details inputs.
        fun reading(label: String, quantity: Boolean = false): TextView {
            val cell = style.column("product/extraction/" + if (quantity) "quantity-cell" else "elapsed-cell").apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            }
            metrics.addView(cell)
            val heading = style.text(label, TaskProductVisualStyle.auxiliary, secondary = true)
            cell.addView(heading, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            if (quantity) quantityLabel = heading
            val group = HistoryQuantity(host, visual, if (quantity) "product/extraction/quantity" else "product/extraction/elapsed", focus = true)
            cell.addView(group, LinearLayout.LayoutParams(-2, -2))
            return group.number.also { readoutGroups[it] = group }
        }
        elapsedValue = reading(getString(R.string.task_extraction_elapsed))
        weightValue = reading(getString(R.string.task_extraction_water), quantity = true)
        val secondaryReadings = style.row("product/extraction/readouts-support")
        supportReadings = secondaryReadings
        metrics.addView(secondaryReadings)
        fun supportReading(label: Int, id: String): TextView {
            val row = style.row("$id/cell").apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            secondaryReadings.addView(row, LinearLayout.LayoutParams(-2, -2))
            row.addView(style.text(getString(label), TaskProductVisualStyle.auxiliary, "$id/label", true),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            val group = HistoryQuantity(host, visual, id, large = false)
            row.addView(group)
            return group.number.also { readoutGroups[it] = group }
        }
        pressureValue = supportReading(R.string.task_chart_pressure, "product/extraction/pressure")
        waterValue = supportReading(R.string.task_chart_water, "product/extraction/water")
        temperatureValue = supportReading(R.string.task_chart_temperature, "product/extraction/temperature")
        flowValue = text(details, "", 14)
        val cardRadius = dp(16).toFloat()
        val borderWidth = dp(1).coerceAtLeast(1)
        val chartCardSurface = android.graphics.drawable.GradientDrawable().apply {
            setColor(if (style.studio) style.page else style.surface)
            cornerRadii = if (portraitLive) floatArrayOf(cardRadius, cardRadius, cardRadius, cardRadius, cardRadius, cardRadius, cardRadius, cardRadius)
                else floatArrayOf(cardRadius, cardRadius, cardRadius, cardRadius, 0f, 0f, 0f, 0f)
            if (!style.studio) setStroke(borderWidth, style.border)
        }
        chartHost = FrameLayout(host).apply {
            tag = "product/extraction/chart-host"
            background = if (portraitLive) chartCardSurface else android.graphics.drawable.LayerDrawable(arrayOf(chartCardSurface)).apply {
                setLayerInset(0, 0, 0, 0, -borderWidth)
            }
            clipToOutline = true
            // The filling chart owns a solid plot surface, including its overlay header.
            keepOwnBackdropTreatment()
        }
        chart = ExtractionOverlayView(host, visual, compactLiveAxes = compactLandscape).apply {
            tag = "product/extraction/chart"
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            liveCompactChrome = true
            onRecipeOverlayClick = if (stageRecipePreference.enabled) ({ showRecipeSheet() }) else null
        }
        chartHost.addView(chart, FrameLayout.LayoutParams(-1, -1))
        // One natural identity row (at least 56dp); live metrics share the footer actions.
        content.removeView(pageHeader)
        chartHost.addView(pageHeader, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP).apply { marginEnd = 0 })
        dynamicIsland = ExtractionDynamicIslandView(
            context = host,
            style = style,
            compactLandscape = compactLandscape,
            portraitViewport = portraitLive,
            onInspectAlarm = { showTools() },
            onVerifyUnknownWrite = { isPreheat -> verifyUnknownWriteFromIsland(isPreheat) },
            onConfirmDose = { confirmUnconfirmedDoseInPlace() },
            onReconnectCoffee = {
                taskHost.reconnectCoffeeForDownlinkRecovery()
                render()
            },
            onDismissReconnectedNotice = {
                service?.dismissDownlinkReconnectedNotice()
                render()
            },
            onConnectScale = {
                openScaleConnection()
                render()
            },
            onDismissAdvancedScaleAlert = {
                service?.dismissAdvancedScaleDisconnectAlert()
                render()
            },
        )
        val islandTopGapDp = if (compactLandscape) 4 else if (!style.studio) 8 else 6
        chartHost.addView(
            dynamicIsland,
            FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(if (compactLandscape) 40 else if (portraitLive) 76 else 52)
            },
        )
        fun syncLiveChartTopBudget() {
            val headerH = pageHeader.height.takeIf { it > 0 } ?: dp(46)
            val islandLp = dynamicIsland.layoutParams as FrameLayout.LayoutParams
            val targetTop = headerH + dp(islandTopGapDp)
            if (islandLp.topMargin != targetTop) {
                islandLp.topMargin = targetTop
                dynamicIsland.layoutParams = islandLp
            }
            // On phone portrait, give visible Dynamic Island micro-capsules their own dedicated centered row
            // strictly above the chart's Y-axis legend row so they never overlap "注水流速 mL/s".
            val islandRowReserve = if (portraitLive && dynamicIsland.visibility == View.VISIBLE && currentIslandItems.isNotEmpty()) {
                val islandH = dynamicIsland.height.takeIf { it > 0 }
                    ?: dynamicIsland.measuredHeight.takeIf { it > 0 }
                    ?: dp(34)
                dp(islandTopGapDp) + islandH + dp(6)
            } else 0
            val desiredTop = headerH + islandRowReserve
            if (chart.liveHeaderHeightPx != desiredTop) {
                chart.liveHeaderHeightPx = desiredTop
                workspace.requestLayout()
            }
        }
        pageHeader.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncLiveChartTopBudget() }
        dynamicIsland.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncLiveChartTopBudget() }
        val compactHeaderPills = compactLandscape || portraitLive
        seriesSelector = ChartSeriesSelector(chart, compactHeight = compactHeaderPills)
        val chartControlsRow = portraitIdentityRow ?: pageHeader
        val targetPillInsetDp = if (compactHeaderPills) 8 else 6
        advancedTargetPill = Button(host).apply {
            tag = "product/extraction/advanced-target-pill"
            style.button(this)
            setTextColor(visual.liveMetric(ChartMetric.YIELD))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compactHeaderPills) 11.5f else 12f)
            typeface = TaskTypography.face(host, 550)
            includeFontPadding = false
            minWidth = 0; minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
            val chipRadius = dp(if (style.studio) 999 else 10).toFloat()
            val pill = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.liveHeaderChipFill)
                cornerRadius = chipRadius
                setStroke(borderWidth, visual.liveHeaderChipBorder)
            }
            val mask = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE); cornerRadius = chipRadius
            }
            background = android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(style.selected), pill, mask),
                0, dp(targetPillInsetDp), 0, dp(targetPillInsetDp),
            )
            OpticalTextCentering.centerPillButton(this, dp(10), dp(targetPillInsetDp), dp(10), dp(targetPillInsetDp))
            visibility = View.GONE
            setOnClickListener { openPerShotTargetDialog() }
        }
        chartControlsRow.addView(advancedTargetPill,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        chartControlsRow.addView(seriesSelector!!.button,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        compareButton = ExtractionCompareButton(
            context = host,
            style = style,
            visual = visual,
            compactHeight = compactHeaderPills,
            onChooseReference = { chooseReference() },
            onClearReference = { clearReference() },
        )
        chartControlsRow.addView(compareButton,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        val toolPillInsetDp = if (compactHeaderPills) 8 else 6
        val toolPillHeightDp = if (compactHeaderPills) 32f else 36f
        val chartTools = object : Button(host) {
            private val badge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val badgeDot = ExtractionIslandPolicy.toolsBadgeDot(
                    statusNotices.map { it.signal },
                    currentIslandItems,
                )
                if (badgeDot == ExtractionIslandPolicy.ToolBadge.NONE) return
                val d = resources.displayMetrics.density
                val smallPill = compactHeaderPills || compactControlsActive
                val cx = width - 5.5f * d
                val cy = (if (smallPill) 10.5f else 8.5f) * d
                badge.style = android.graphics.Paint.Style.FILL
                badge.color = style.surface
                canvas.drawCircle(cx, cy, 4f * d, badge)
                badge.color = visual.stop
                canvas.drawCircle(cx, cy, 3f * d, badge)
            }
        }.apply {
            text = getString(R.string.task_tools); contentDescription = text
            tag = "product/extraction/chart-tools"
            style.button(this)
            setTextColor(style.ink)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (compactHeaderPills) 12f else 12.5f)
            typeface = TaskTypography.face(host, 500)
            includeFontPadding = false
            minWidth = 0; minimumWidth = dp(48); minHeight = dp(48); minimumHeight = dp(48)
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            val chipRadius = dp(if (style.studio) 999 else 10).toFloat()
            val pill = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.liveHeaderChipFill)
                cornerRadius = chipRadius
                setStroke(borderWidth, visual.liveHeaderChipBorder)
            }
            val mask = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE); cornerRadius = chipRadius
            }
            background = android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(style.selected), pill, mask),
                0, dp(toolPillInsetDp), 0, dp(toolPillInsetDp),
            )
            if (style.studio) {
                StudioCapsuleGeometry.applyTo(
                    this,
                    heightDp = toolPillHeightDp,
                    verticalPaddingDp = toolPillInsetDp,
                    baseTextMarginDp = 12f,
                    leadingIconDp = 18f,
                )
            } else {
                setPadding(dp(12), dp(toolPillInsetDp), dp(12), dp(toolPillInsetDp))
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(ExtractionToolsDrawable(resources.displayMetrics.density, style.ink), null, null, null)
            compoundDrawablePadding = dp(6)
            setOnClickListener { showTools() }
        }
        automaticReview = ShotReviewToolEntry(host, chartTools, style)
        chartToolsButton=chartTools
        chartControlsRow.addView(chartTools, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        // On a narrow window move the display-only controls next to elapsed metadata;
        // STOP remains in its own footer.
        val seriesButton = requireNotNull(seriesSelector).button
        var controlsInMetadata = false
        var lastChartToolsKey: ExtractionToolsCapsuleKey? = null
        fun compactChartControls(width: Int) {
            val available = width / resources.configuration.fontScale.coerceAtLeast(1f)
            val compact = available < dp(if (compactLandscape) 640 else 420)
            compactControlsActive = compact
            val smallPill = compactHeaderPills || compact
            val pillInset = dp(if (smallPill) 8 else 6)
            val pillHeightDp = if (smallPill) 32f else 36f
            if (portraitMetadataRow != null && compact != controlsInMetadata) {
                controlsInMetadata = compact
                val target = if (compact) portraitMetadataRow else chartControlsRow
                listOf(seriesButton, compareButton, chartTools).forEachIndexed { index, button ->
                    (button.parent as? LinearLayout)?.removeView(button)
                    val isIconOnlyTool = compact && button === chartTools
                    val params = LinearLayout.LayoutParams(
                        if (isIconOnlyTool || (compact && button === seriesButton)) dp(48) else -2,
                        -2,
                    ).apply {
                        marginStart = dp(if (index == 0) 4 else 6)
                    }
                    target.addView(button, params)
                }
            }
            seriesSelector?.setCompactButton(compact)
            compareButton.setCompact(compact)
            val toolLabel = if (compact) "" else getString(R.string.task_tools)
            val toolsKey = ExtractionToolsCapsuleKey(
                compact = compact,
                smallPill = smallPill,
                toolLabel = toolLabel,
                studio = style.studio,
                dark = HoyiUi.dark(host),
                fillColor = visual.liveHeaderChipFill,
                borderColor = visual.liveHeaderChipBorder,
                selectedColor = style.selected,
                borderWidthPx = borderWidth,
                density = resources.displayMetrics.density,
                fontScale = resources.configuration.fontScale,
            )
            if (toolsKey == lastChartToolsKey) return
            lastChartToolsKey = toolsKey
            val chipRadius = dp(if (style.studio) 999 else 10).toFloat()
            val toolPill = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.liveHeaderChipFill)
                cornerRadius = chipRadius
                setStroke(borderWidth, visual.liveHeaderChipBorder)
            }
            val toolMask = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE); cornerRadius = chipRadius
            }
            chartTools.background = android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(style.selected), toolPill, toolMask),
                0, pillInset, 0, pillInset,
            )
            chartTools.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (smallPill) 12f else 12.5f)
            if (chartTools.text.toString() != toolLabel) {
                chartTools.text = toolLabel
                chartTools.gravity = if (compact) android.view.Gravity.CENTER else android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                chartTools.compoundDrawablePadding = dp(if (compact) 0 else 6)
            }
            if (compact) {
                chartTools.setPadding(dp(15), pillInset, dp(15), pillInset)
            } else if (style.studio) {
                StudioCapsuleGeometry.applyTo(
                    chartTools,
                    heightDp = pillHeightDp,
                    verticalPaddingDp = if (smallPill) 8 else 6,
                    baseTextMarginDp = 12f,
                    leadingIconDp = 18f,
                )
            } else {
                chartTools.setPadding(dp(12), pillInset, dp(12), pillInset)
            }
        }
        compactChartControls(resources.displayMetrics.widthPixels)
        var lastControlsRowWidth = -1
        chartControlsRow.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width > 0 && width != lastControlsRowWidth) {
                lastControlsRowWidth = width
                compactChartControls(width)
            }
        }
        plotColumn.addView(chartHost, LinearLayout.LayoutParams(-1, 0, 1f))
        workspace.onPrimarySpaceAvailable = { width, height ->
            if(resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT) {
                val minimum = chart.minimumLiveHeight(width)
                val collapsedFooter = ::actionDockContainer.isInitialized && actionDockContainer.visibility == View.GONE
                if (collapsedFooter) {
                    height.coerceAtLeast(minimum)
                } else {
                    chart.liveHeightForPlotAspect(width,if(width<dp(480)) 1.4f else 1.6f)
                        .coerceIn(minimum, height.coerceAtLeast(minimum))
                }
            } else maxOf((dp(260) * resources.configuration.fontScale).toInt(), (height * .70f).toInt())
        }
        val toolbar = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            protectRoundedBackdropContent(style.surface, dp(12))
        }
        sidePanel.addView(toolbar)
        fun compact(parent: LinearLayout, title: String, action: () -> Unit): Button =
            HoyiUi.button(host, parent, title, action = action).apply {
                style.button(this)
                minHeight = dp(48); minimumHeight = dp(48)
                layoutParams = if (parent.orientation == LinearLayout.VERTICAL)
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                else LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) }
            }
        chooseCurve = compact(toolbar, getString(R.string.extraction_choose_curve)) { taskHost.select(TaskDestination.CURVES) }
        connectDevices = compact(toolbar, getString(R.string.coffee_guide_extraction_connect_devices)) {
            val main = host as? MainActivity
            val coffeeMissing = service?.snapshot?.coffeeState != DeviceState.READY
            if (main != null && coffeeMissing) main.openCoffeeConnectionWizard()
            else if (main != null) main.reconnectScale()
            else taskHost.select(TaskDestination.SCALE)
        }
        chooseBeans = compact(toolbar, getString(R.string.dose_title)) {
            val locked = service?.let { ExtractionNavigationLock.isLocked(it.shotState, it.manualShotActive, it.scalePreflight) } == true
            if (!taskHost.observeOnly && !locked) startActivity(Intent(host, BeanPreparationActivity::class.java))
        }
        mockManualLeverButton = if (BuildConfig.MOCK_MODE) {
            compact(toolbar, getString(R.string.mock_manual_lever_start)) {
                val owner = service ?: return@compact
                if (owner.mockManualLeverActive) {
                    owner.stopMockManualLever()
                } else {
                    owner.startMockManualLever()?.let(::toast)
                }
                render()
            }.apply { visibility = View.GONE }
        } else null
        val toolsShield = Any()
        val referenceTools = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            protectRoundedBackdropContent(style.surface, dp(12), group = toolsShield)
        }
        sidePanel.addView(referenceTools, LinearLayout.LayoutParams(-1, -2))
        preparationTools = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            protectRoundedBackdropContent(style.surface, dp(12), group = toolsShield)
        }
        sidePanel.addView(preparationTools, LinearLayout.LayoutParams(-1, -2))
        referenceChoice = compact(referenceTools, getString(R.string.reference_choose)) { chooseReference() }
        detailsButton = compact(referenceTools, getString(R.string.extraction_overview)) {
            val blocker = taskHost.visibleService(service)?.machineControlAttentionMessage
            val info = (listOfNotNull(blocker) + listOf(curveSummary, deviceSummary, preparationSummary, readiness,
                shotSummary, live, flowValue, weightTarget, traceCurve, stageTargets, referenceStatus).map { it.text.toString() })
                .filter { it.isNotBlank() }.distinct().joinToString("\n\n") +
                "\n\n" + recipeSummary.text + "\n\n" + chart.overviewExplanation() +
                "\n\n" + getString(R.string.live_cup_flow_source)
            AlertDialog.Builder(host).setTitle(getString(R.string.extraction_overview)).setMessage(info)
                .setPositiveButton(android.R.string.ok, null).let(::showTransient)
        }
        style.button(detailsButton)
        curveSummary.setOnLongClickListener { detailsButton.performClick(); true }
        prepare = compact(preparationTools, getString(R.string.extraction_prepare_button)) { if (!taskHost.observeOnly) confirmPrepare() }
        cancelPrepare = compact(preparationTools, getString(R.string.extraction_cancel_prepare)) { if (!taskHost.observeOnly) { service?.cancelBrewPreparation()?.let(::toast); render() } }
        preparationSummary = text(sidePanel, "", 12).apply { visibility = View.GONE }
        // These can describe UNKNOWN writes or stale alarms. Keep them outside the
        // tools panel so longer translations cannot push a safety message offscreen.
        preparationStatus = text(content, getString(R.string.extraction_prepare_initial), 12)
        notificationStatus = text(content, "", 12)
        alarmStatus = text(content, getString(R.string.home_alarm_initial), 13).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        }
        // Safety messages remain fixed and full-width, outside the scrolling tools.
        listOf(preparationStatus, notificationStatus, alarmStatus).forEach { status ->
            content.removeView(status)
            content.addView(status, content.indexOfChild(workspace))
        }
        rightLeverMismatchBanner = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "product/extraction/right-lever-mismatch"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(6), dp(8), dp(6))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1), visual.warningBorder)
                cornerRadius = dp(10).toFloat()
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            addView(TextView(host).apply {
                text = getString(R.string.lever_auto_mismatch_banner)
                textSize = 13f
                setTextColor(visual.warningInk)
                setSingleLine(false)
                maxLines = Int.MAX_VALUE
                ellipsize = null
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(host).apply {
                text = getString(R.string.feedback_done)
                contentDescription = getString(R.string.chart_series_close)
                isAllCaps = false
                textSize = 12f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(32)
                minimumHeight = dp(32)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener {
                    dismissedRightLeverMismatchShotId = taskHost.visibleService(service)?.rightLeverAutoShotId
                    rightLeverMismatchBanner.visibility = View.GONE
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        content.addView(rightLeverMismatchBanner, content.indexOfChild(workspace),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        preheatRecoveryBanner = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "product/extraction/preheat-recovery"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1), visual.warningBorder)
                cornerRadius = dp(10).toFloat()
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            preheatRecoveryMessage = TextView(host).apply {
                text = getString(R.string.machine_recovery_brew_wait)
                textSize = 13f
                setTextColor(visual.warningInk)
            }
            addView(preheatRecoveryMessage, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(host).apply {
                text = getString(R.string.home_recovery_clear)
                contentDescription = getString(R.string.home_recovery_button)
                tag = "product/extraction/preheat-recovery-clear"
                isAllCaps = false
                textSize = 13f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(10), dp(4), dp(6), dp(4))
                setOnClickListener {
                    if (taskHost.observeOnly) return@setOnClickListener
                    AlertDialog.Builder(host)
                        .setTitle(getString(R.string.home_recovery_preheat_title))
                        .setMessage(getString(R.string.home_recovery_preheat_message))
                        .setPositiveButton(getString(R.string.home_recovery_clear)) { _, _ ->
                            val active = service
                            active?.acknowledgeManualSafety()
                            lastPreheatRecoveryFeedback = if (active?.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT) {
                                active.snapshot.messageForDisplay { id, args -> getString(id, *args) }.takeIf { it.isNotBlank() }
                            } else null
                            render()
                        }
                        .setNegativeButton(getString(R.string.machine_settings_cancel), null)
                        .let(::showTransient)
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        content.addView(preheatRecoveryBanner, content.indexOfChild(workspace),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        missingScaleBanner = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "product/extraction/missing-scale"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1), visual.warningBorder)
                cornerRadius = dp(10).toFloat()
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            missingScaleMessage = TextView(host).apply {
                textSize = 13f
                setTextColor(visual.warningInk)
            }
            addView(missingScaleMessage, LinearLayout.LayoutParams(0, -2, 1f))
            missingScaleConnectButton = Button(host).apply {
                text = getString(R.string.extraction_missing_scale_connect_action)
                tag = "product/extraction/missing-scale-connect"
                isAllCaps = false
                textSize = 13f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(10), dp(4), dp(6), dp(4))
                setOnClickListener {
                    if (taskHost.observeOnly) return@setOnClickListener
                    openScaleConnection()
                }
            }
            addView(missingScaleConnectButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        content.addView(missingScaleBanner, content.indexOfChild(workspace),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        actionBlockBanner = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = "product/extraction/action-block-banner"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(visual.warningSurface)
                setStroke(dp(1), visual.warningBorder)
                cornerRadius = dp(10).toFloat()
            }
            keepOwnBackdropTreatment()
            visibility = View.GONE
            actionBlockMessage = TextView(host).apply {
                textSize = 13f
                setTextColor(visual.warningInk)
            }
            addView(actionBlockMessage, LinearLayout.LayoutParams(0, -2, 1f))
            actionBlockFixButton = Button(host).apply {
                tag = "product/extraction/action-block-fix"
                isAllCaps = false
                textSize = 13f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(10), dp(4), dp(6), dp(4))
                visibility = View.GONE
                setOnClickListener {
                    val handler = actionBlockFixHandler
                    clearActionBlock()
                    handler?.invoke()
                }
            }
            addView(actionBlockFixButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
            addView(Button(host).apply {
                text = getString(R.string.ux_action_dismiss)
                tag = "product/extraction/action-block-dismiss"
                isAllCaps = false
                textSize = 13f
                setTextColor(visual.warningInk)
                background = null
                minHeight = dp(48)
                minimumHeight = dp(48)
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(8), dp(4), dp(6), dp(4))
                setOnClickListener { clearActionBlock() }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        }
        content.addView(actionBlockBanner, content.indexOfChild(workspace),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        val compactPortrait = portraitLive && resources.configuration.screenHeightDp <= 720
        val actionDockSurface = android.graphics.drawable.GradientDrawable().apply {
            setColor(style.surface)
            cornerRadii = if (portraitLive || style.studio) floatArrayOf(cardRadius, cardRadius, cardRadius, cardRadius, cardRadius, cardRadius, cardRadius, cardRadius)
                else floatArrayOf(0f, 0f, 0f, 0f, cardRadius, cardRadius, cardRadius, cardRadius)
            setStroke(borderWidth, style.border)
        }
        val actionDock = LinearLayout(host).apply {
            orientation = if(portraitLive) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (compactLandscape) 48 else 64)
            background = if (portraitLive || style.studio) actionDockSurface else android.graphics.drawable.LayerDrawable(arrayOf(
                actionDockSurface,
                android.graphics.drawable.ColorDrawable(visual.liveSeparator),
            )).apply {
                setLayerInset(0, 0, -borderWidth, 0, 0)
                setLayerGravity(1, android.view.Gravity.TOP)
                setLayerHeight(1, borderWidth)
                setLayerInset(1, dp(12), 0, dp(12), 0)
            }
            clipToOutline = true
            keepOwnBackdropTreatment()
        }.also { actionDockContainer = it }
        // The low-frequency panel and endpoint labels already expose these same readings.
        // Do not let the duplicate two-row strip consume short portrait or phone landscape plots.
        if (!compactPortrait && !compactLandscape) chart.attachLiveReadouts(if(portraitLive) plotColumn else actionDock)
        val controls = if (compactPortrait) LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            actionDock.addView(this, LinearLayout.LayoutParams(-1, -2))
        } else actionDock
        scaleReadout = ExtractionScaleReadoutView(
            host,
            visual,
            compact = compactPortrait || compactLandscape,
            showDivider = !portraitLive && !compactLandscape,
        )
        scaleTareButton = Button(host).apply {
            text = getString(R.string.ux_extraction_tare_button)
            contentDescription = getString(R.string.ux_extraction_tare_cd)
            tooltipText = contentDescription
            tag = "product/extraction/scale-tare"
            style.button(this, outline = true)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine(true)
            includeFontPadding = false
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
            keepOwnBackdropTreatment()
            setOnClickListener {
                service?.tareScaleForExtraction()?.let { err -> showActionBlock(err) }
                render()
            }
        }
        val scaleGroup = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(scaleReadout, LinearLayout.LayoutParams(
                if (portraitLive && !compactPortrait) 0 else -2,
                -2,
                if (portraitLive && !compactPortrait) 1f else 0f,
            ))
            addView(scaleTareButton, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(6) })
        }
        controls.addView(scaleGroup, LinearLayout.LayoutParams(
            if (compactPortrait || compactLandscape) -2 else if (portraitLive) -1 else -2, -2)
            .apply { marginStart = if (portraitLive) 0 else dp(if (compactLandscape) 4 else 8) })
        if (compactLandscape) controls.addView(View(host), LinearLayout.LayoutParams(0, 0, 1f))
        val actionButtonMinHeight = dp(if (compactLandscape) 48 else 54)
        beanQuickAction = ExtractionBeanQuickActionView(
            context = host,
            style = style,
            visual = visual,
            minHeightPx = actionButtonMinHeight,
            cornerRadiusDp = 12,
            compact = compactLandscape || portraitLive,
        )
        compactBeanBinder = ExtractionHeaderBeanBinder(
            activity = host,
            beanPillView = compactBean,
            quickActionView = beanQuickAction,
            style = style,
            visual = visual,
            isLocked = {
                taskHost.observeOnly || service?.let {
                    ExtractionNavigationLock.isLocked(it.shotState, it.manualShotActive, it.scalePreflight)
                } == true
            },
            onRefresh = { if (isAdded) render() },
            onConfirmUnconfirmedDose = { confirmUnconfirmedDoseInPlace() },
        )
        val actionButtons = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }.also {
            actionButtonsContainer = it
        }
        controls.addView(actionButtons, if (compactPortrait) LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) }
            else LinearLayout.LayoutParams(if (portraitLive) -1 else -2, -2).apply { if (portraitLive) topMargin = dp(8) else marginStart = dp(12) })
        workspace.setFooter(actionDock)
        recipeDock = ExtractionRecipeDock(this, host, style, application as MobileApplication, taskHost) { fullName ->
            AlertDialog.Builder(host).setTitle(R.string.home_preset_full_name).setMessage(fullName)
                .setPositiveButton(android.R.string.ok, null).let(::showTransient)
        }
        workspace.setPresetDock(recipeDock.grid, chart::minimumLiveHeight)
        pendingRecipeLabel = PendingRecipeLabel(style)
        actionButtons.addView(pendingRecipeLabel, LinearLayout.LayoutParams(-1, -2))
        val splitRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        splitRow.addView(beanQuickAction, LinearLayout.LayoutParams(-2, -1))
        val primaryButtonParent = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        splitRow.addView(
            primaryButtonParent,
            if (portraitLive) LinearLayout.LayoutParams(0, -2, 1f)
            else LinearLayout.LayoutParams(dp(if (compactLandscape) 180 else 190), -2),
        )
        actionButtons.addView(splitRow, LinearLayout.LayoutParams(if (portraitLive) -1 else -2, -2))
        val actionTextSize = if (compactLandscape) 17f else if (portraitLive) 18f else 21f
        val actionLineHeight = style.sp((actionTextSize + 9f).toInt()).toInt()
        fun applyActionTypography(button: Button) {
            button.textSize = actionTextSize
            if (android.os.Build.VERSION.SDK_INT >= 28) button.setLineHeight(actionLineHeight)
            else button.setLineSpacing(
                (actionLineHeight - button.paint.fontMetricsInt.descent + button.paint.fontMetricsInt.ascent)
                    .coerceAtLeast(0).toFloat(),
                1f,
            )
        }
        fun startControl(semanticTag: String, action: () -> Unit) =
            HoyiUi.button(host, primaryButtonParent, getString(R.string.extraction_start), primary = true, action = action).apply {
                style.button(this, primary = true)
                tag = semanticTag
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                minHeight = actionButtonMinHeight
                minimumHeight = actionButtonMinHeight
                applyActionTypography(this)
            }
        start = startControl("product/extraction/start", ::startSelectedCurve)
        // A tap on the grey control must never dispatch, even if readback clears the blocker before click delivery.
        protectedStart = startControl("product/extraction/start-protected") {
            protectedStartReason?.let(::toast)
        }.apply { visibility = View.GONE }
        stop = HoyiUi.button(host, primaryButtonParent, getString(R.string.extraction_stop), danger = true) {
            if (!taskHost.observeOnly || service?.rightLeverAutoActive == true) {
                taskHost.revokeShortcutStart(); service?.stopShot(); render()
            }
        }.apply {
            setTextColor(getColor(android.R.color.white))
            background = HoyiUi.shape(host, R.color.mobile_stop_button, 10)
            visibility = View.GONE
        }
        (stop.layoutParams as LinearLayout.LayoutParams).setMargins(0, 0, 0, 0)
        listOf(deviceSummary, preparationSummary, referenceStatus, shotSummary, live, traceCurve, stageTargets, weightTarget).forEach {
            style.apply(it, TaskProductVisualStyle.auxiliary, true)
        }
        listOf(readiness, preparationStatus, notificationStatus, alarmStatus).forEach {
            it.visibility=View.GONE
            style.apply(it, TaskProductVisualStyle.auxiliary)
            it.setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        stop.layoutParams = LinearLayout.LayoutParams(-1, -2)
        visual.stopButton(stop)
        if (compactLandscape) {
            stop.minHeight = actionButtonMinHeight
            stop.minimumHeight = actionButtonMinHeight
        }
        applyActionTypography(stop)
        stop.tag = "product/extraction/stop"
        actionDock.tag = "product/extraction/actions"
        actionDock.setPadding(
            dp(if (style.studio && !compactLandscape) 10 else 12),
            dp(if (compactLandscape) 4 else if (portraitLive && !compactPortrait) 10 else if (style.studio) 8 else 6),
            dp(if (style.studio && !compactLandscape) 10 else 12),
            dp(if (compactLandscape) 4 else if (portraitLive && !compactPortrait) 10 else if (style.studio) 8 else 6),
        )
        render()
        return root
    }
    override fun onResume() {
        super.onResume();feedbackUi.start();visible=true
        seriesSelector?.refreshReadings()
        recipeDock.invalidate()
        stopStageRecipeObserver = stageRecipePreference.observe { render() }
        stopDefaultBeanObserver?.invoke()
        stopDefaultBeanObserver = (application as MobileApplication).defaultBeanPreferences.observe {
            handler.post { if (isAdded) render() }
        }
        taskHost.observeService(serviceObserver);handler.post(refresh)
        if (!BuildConfig.MOCK_MODE && taskHost.allowAutomaticPermissionPrompt && service?.manualShotActive != true)
            requestSafetyNotificationsOnce()
    }
    override fun onPause() {
        automaticReviewDialog?.dismiss(); automaticReviewDialog = null
        taskHost.revokeShortcutStart()
        if (!host.isChangingConfigurations) {
            service?.dismissDownlinkReconnectedNotice()
        }
        feedbackUi.leave(host.isChangingConfigurations)
        visible=false;handler.removeCallbacks(refresh)
        statusTransitions.reset()
        recipeDock.invalidate()
        extractionWorkspace.presetDockRequested = false
        seriesSelector?.close()
        if (::dynamicIsland.isInitialized) dynamicIsland.dismissPopover()
        if (::chart.isInitialized) chart.dismissInspection()
        toolsDialog?.dismiss();toolsDialog=null;toolsPanel=null
        statusDetailsDialog?.dismiss();statusDetailsDialog=null
        recipeSheetDialog?.dismiss();recipeSheetDialog=null;recipeSheetView=null
        stopStageRecipeObserver?.invoke(); stopStageRecipeObserver = null
        stopDefaultBeanObserver?.invoke(); stopDefaultBeanObserver = null
        transientDialogs.forEach { it.dismiss() }; transientDialogs.clear()
        taskHost.removeServiceObserver(serviceObserver);service=null;super.onPause()
    }
    private fun toolVisible(source: View): Boolean {
        val body = sourceBodyForTools()
        var current: View? = source
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            if (current === body) return true
            current = current.parent as? View
        }
        return false
    }
    private fun sourceBodyForTools(): View = requireNotNull(chooseCurve.parent?.parent as? View)
    private fun syncToolsMenu() {
        toolsPanel?.syncActions(::toolVisible) ?: toolsMenuButtons.forEach { (source, menu) ->
            menu.text = source.text
            menu.contentDescription = source.contentDescription
            menu.isEnabled = source.isEnabled
            menu.visibility = if (toolVisible(source)) View.VISIBLE else View.GONE
        }
    }
    private fun openNotificationSettings() {
        val intent = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, host.packageName)
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", host.packageName, null),
                    ),
                )
            }
        }
    }
    private fun buildNoticeCards(notices: List<StatusNotice>): List<ExtractionToolsDialog.NoticeCard> {
        val snapshot = service?.snapshot
        val coffeeDisconnected = snapshot?.coffeeState != DeviceState.READY
        val scaleDisconnected = snapshot?.scaleState != DeviceState.READY
        val prepState = service?.brewPreparationState ?: BrewPreparation.State.IDLE
        val settingsMissing = snapshot?.settings == null
        val main = host as? MainActivity
        return notices.map { notice ->
            val signal = notice.signal
            val tone = when {
                signal.severity == ExtractionStatusPresentation.Severity.CRITICAL -> ExtractionToolsDialog.NoticeTone.CRITICAL
                signal.severity == ExtractionStatusPresentation.Severity.ADVICE &&
                    signal.kind != ExtractionStatusPresentation.Kind.NOTIFICATION -> ExtractionToolsDialog.NoticeTone.WARNING
                else -> ExtractionToolsDialog.NoticeTone.INFO
            }
            val title = when (signal.kind) {
                ExtractionStatusPresentation.Kind.MACHINE_DATA -> getString(
                    if (coffeeDisconnected) R.string.extraction_notice_title_machine_disconnected
                    else R.string.extraction_notice_title_machine_data_lost,
                )
                ExtractionStatusPresentation.Kind.SCALE_DATA -> getString(
                    if (scaleDisconnected) R.string.extraction_notice_title_scale_disconnected
                    else R.string.extraction_notice_title_scale_data_lost,
                )
                ExtractionStatusPresentation.Kind.PREPARATION -> getString(
                    when {
                        prepState == BrewPreparation.State.UNKNOWN -> R.string.extraction_notice_title_preheat_unknown
                        prepState == BrewPreparation.State.FAILED -> R.string.extraction_notice_title_preheat_failed
                        prepState == BrewPreparation.State.WRITING || prepState == BrewPreparation.State.WAITING_TEMP ->
                            R.string.extraction_notice_title_preheating
                        prepState == BrewPreparation.State.CANCELLING || prepState == BrewPreparation.State.CANCEL_WRITTEN ->
                            R.string.extraction_notice_title_preheat_cancelling
                        settingsMissing -> R.string.extraction_notice_title_settings_missing
                        else -> R.string.extraction_notice_title_temp_not_ready
                    },
                )
                ExtractionStatusPresentation.Kind.ALARM -> getString(
                    when {
                        signal.severity == ExtractionStatusPresentation.Severity.CRITICAL -> R.string.extraction_notice_title_alarm_critical
                        snapshot?.alarmBits != null && snapshot.alarmBits != 0 -> R.string.extraction_notice_title_alarm_advice
                        else -> R.string.extraction_notice_title_alarm_stale
                    },
                )
                ExtractionStatusPresentation.Kind.MACHINE_SAFETY -> getString(R.string.extraction_notice_title_machine_safety)
                ExtractionStatusPresentation.Kind.MANUAL_SAFETY -> getString(R.string.extraction_notice_title_manual_safety)
                ExtractionStatusPresentation.Kind.WRITE -> getString(R.string.extraction_notice_title_write_unknown)
                ExtractionStatusPresentation.Kind.NOTIFICATION -> getString(R.string.extraction_notice_title_notifications_off)
                ExtractionStatusPresentation.Kind.GUIDANCE -> getString(
                    when {
                        signal.severity == ExtractionStatusPresentation.Severity.CRITICAL -> R.string.extraction_notice_title_outcome_unknown
                        service?.rightLeverAutoMismatch != null -> R.string.extraction_notice_title_right_lever_mismatch
                        service?.manualShotActive == true -> R.string.extraction_notice_title_manual_shot
                        service?.scalePreflight == true -> R.string.extraction_notice_title_scale_preflight
                        service?.shotState in setOf(ExtractionState.STARTING, ExtractionState.STOP_REQUESTED) ->
                            R.string.extraction_notice_title_shot_transition
                        else -> R.string.extraction_notice_title_start_blocked
                    },
                )
            }
            val action = when (signal.kind) {
                ExtractionStatusPresentation.Kind.MACHINE_DATA -> if (coffeeDisconnected && !taskHost.observeOnly) {
                    ExtractionToolsDialog.NoticeAction(getString(R.string.extraction_notice_cta_connect)) {
                        if (main != null) main.openCoffeeConnectionWizard()
                        else taskHost.select(TaskDestination.SETTINGS)
                    }
                } else null
                ExtractionStatusPresentation.Kind.SCALE_DATA -> if (scaleDisconnected && !taskHost.observeOnly) {
                    ExtractionToolsDialog.NoticeAction(getString(R.string.extraction_notice_cta_connect)) {
                        if (main != null) main.openSettingsSection("devices")
                        else taskHost.select(TaskDestination.SETTINGS)
                    }
                } else null
                ExtractionStatusPresentation.Kind.PREPARATION -> when {
                    toolVisible(prepare) && prepare.isEnabled ->
                        ExtractionToolsDialog.NoticeAction(getString(R.string.extraction_notice_cta_preheat)) { prepare.performClick() }
                    toolVisible(cancelPrepare) && cancelPrepare.isEnabled ->
                        ExtractionToolsDialog.NoticeAction(getString(R.string.extraction_notice_cta_cancel_preheat)) { cancelPrepare.performClick() }
                    else -> null
                }
                ExtractionStatusPresentation.Kind.NOTIFICATION ->
                    ExtractionToolsDialog.NoticeAction(getString(R.string.extraction_notice_cta_open_notifications)) { openNotificationSettings() }
                ExtractionStatusPresentation.Kind.GUIDANCE -> if (toolVisible(chooseCurve) && chooseCurve.isEnabled) {
                    ExtractionToolsDialog.NoticeAction(getString(R.string.extraction_notice_cta_choose_curve)) { chooseCurve.performClick() }
                } else null
                else -> null
            }
            ExtractionToolsDialog.NoticeCard(tone, title, notice.detail, action)
        }
    }
    private fun showTools() {
        render()
        if (toolsDialog?.isShowing == true) return
        val sources = linkedMapOf("choose-curve" to chooseCurve, "connect-devices" to connectDevices,
            "choose-beans" to chooseBeans, "reference-choice" to referenceChoice, "overview" to detailsButton,
            "prepare" to prepare, "cancel-prepare" to cancelPrepare)
        if (BuildConfig.MOCK_MODE) {
            mockManualLeverButton?.let { sources["mock-manual-lever"] = it }
        }
        toolsMenuButtons.clear()
        lateinit var panel: ExtractionToolsDialog
        panel = ExtractionToolsDialog(
            activity = host,
            style = style,
            visual = visual,
            sources = sources,
            showStatusEntry = true,
            onStatusClick = { showStatusDetails() },
            onActionClick = { _, source ->
                render()
                if (toolVisible(source) && source.isEnabled) {
                    toolsDialog?.dismiss()
                    source.performClick()
                }
            },
            automaticReview = automaticReview,
            onReviewClick = { review ->
                val id = automaticReviewId
                if (id != null && service?.chartTraceIdentity == id) {
                    toolsDialog?.dismiss()
                    automaticReviewDialog?.dismiss()
                    automaticReviewDialog = showShotReviewDetails(host, review)
                }
            },
            onDismissed = {
                if (toolsPanel === panel) {
                    toolsPanel = null
                    toolsDialog = null
                    toolsMenuButtons.clear()
                    statusMenuButton = null
                    automaticReview.clearMenu()
                }
            },
        )
        toolsPanel = panel
        toolsDialog = panel.dialog
        statusMenuButton = panel.statusButton
        toolsMenuButtons.putAll(panel.actionButtons)
        syncToolsMenu()
        val badgeState = ExtractionStatusPresentation.badgeFor(statusNotices.map { it.signal })
        panel.updateStatus(badgeState, buildNoticeCards(statusNotices), statusMenuTitle())
    }
    private fun notificationsAllowed(): Boolean = BuildConfig.MOCK_MODE ||
        host.getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled()==true &&
        (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    private fun requestSafetyNotificationsOnce() {
        if (notificationsAllowed() || Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("safety", MODE_PRIVATE)
        if (prefs.getBoolean("asked_for_notifications", false)) return
        prefs.edit().putBoolean("asked_for_notifications", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATIONS) render()
    }
    private fun selected(): CurveLibraryItem? {
        val library = (application as MobileApplication).curves
        val id = if (presetSlot == 7) getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        else PresetSlots.curveId(presetSlot, getSharedPreferences("presets", MODE_PRIVATE)
            .getString(PresetSlots.key(presetSlot), null), library)
        return id?.let(library::find)
    }
    internal val shortcutStartVisible get() = visible && isResumed && !isHidden

    private fun openScaleConnection() {
        val main = host as? MainActivity
        if (main != null) main.reconnectScale()
        else taskHost.select(TaskDestination.SCALE)
    }

    private fun confirmStartWithoutScale(expected: CurveProfile, warning: MissingScaleFallback.Warning) {
        val owner = service ?: return
        AlertDialog.Builder(host)
            .setTitle(getString(R.string.extraction_missing_scale_dialog_title))
            .setMessage(getString(
                R.string.extraction_missing_scale_dialog_message,
                number(warning.targetHundredthsGram),
                warning.fallbackWaterMl,
            ))
            .setPositiveButton(getString(R.string.extraction_missing_scale_connect_action)) { _, _ ->
                openScaleConnection()
                render()
            }
            .setNeutralButton(getString(R.string.extraction_missing_scale_continue_action)) { _, _ ->
                if (service !== owner || !visible) {
                    showActionBlock(getString(R.string.service_unavailable))
                    return@setNeutralButton
                }
                val library = (application as MobileApplication).curves
                val current = selected()?.let {
                    library.resolve(it.id, owner.scaleWeightControlActive, presetSlot)
                }
                if (current != expected) {
                    showActionBlock(getString(R.string.extraction_choose_startable), getString(R.string.ux_action_choose_curve)) {
                        taskHost.select(TaskDestination.CURVES)
                    }
                } else {
                    owner.startShot(expected.id, expected.scaleMode, presetSlot)?.let(::showActionBlock)
                }
                render()
            }
            .setNegativeButton(getString(R.string.machine_settings_cancel), null)
            .let(::showTransient)
    }

    /** Synchronous only: this is never called from bind, resume, restore, render or temperature updates. */
    internal fun tryShortcutStart(
        expected: CurveProfile,
        permit: ShortcutStartPermit,
        triggerSource: String = "screen_button",
    ) {
        val owner = service ?: run { permit.revoke(); showActionBlock(getString(R.string.service_unavailable)); return }
        val library = (application as MobileApplication).curves
        val item = selected()
        val current = item?.let { library.resolve(it.id, owner.scaleWeightControlActive, presetSlot) }
        if (!shortcutStartVisible || current != expected) {
            permit.revoke(); showActionBlock(getString(R.string.extraction_choose_startable), getString(R.string.ux_action_choose_curve)) {
                taskHost.select(TaskDestination.CURVES)
            }; return
        }
        owner.extractionStartBlock(current)?.let {
            permit.revoke(); showActionBlock(it); render(); return
        }
        if (!owner.canDeferStartAcrossReadbackGap(expected)) {
            owner.studioStartBlock(expected)?.let {
                if (!owner.machineBrewSettingsAvailable) owner.refreshBrewSettingsIfStale()
                permit.revoke(); showActionBlock(it); render(); return
            }
        }
        val missingScale = MissingScaleFallback.warningFor(
            item, expected, owner.snapshot.scaleState,
            scaleWeightControlActive = owner.scaleWeightControlActive,
        )?.takeIf { it.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED }
        if (missingScale != null) {
            permit.revoke()
            confirmStartWithoutScale(expected, missingScale)
            render()
            return
        }
        if (!permit.claim()) { showActionBlock(getString(R.string.shortcut_start_cancelled)); render(); return }
        // Existing service gates and scale tare remain authoritative, including at final dispatch.
        owner.startShot(expected.id, expected.scaleMode, presetSlot, permit::allows, triggerSource = triggerSource)?.let {
            permit.revoke(); showActionBlock(it)
        }
        render()
    }

    private fun startSelectedCurve() {
        if (taskHost.observeOnly) return
        taskHost.revokeShortcutStart()
        val owner = service ?: run { showActionBlock(getString(R.string.service_unavailable)); return }
        owner.dismissDownlinkReconnectedNotice()
        if (owner.pendingIdleFreshStartActive) { render(); return }
        val library = (application as MobileApplication).curves
        val item = selected()
        if (item?.advancedProfile?.requiresScale == true && !owner.scaleWeightControlActive) {
            openScaleConnection()
            render()
            return
        }
        val profile = item?.let { library.resolve(it.id, owner.scaleWeightControlActive, presetSlot) }
        val blocked = owner.extractionStartBlock(profile, item != null && profile == null)
        if (!ExtractionStartAction.permit(blocked, ::showActionBlock)) { render(); return }
        requireNotNull(profile)
        if (!owner.canDeferStartAcrossReadbackGap(profile)) {
            owner.studioStartBlock(profile)?.let { block ->
                if (!owner.machineBrewSettingsAvailable) owner.refreshBrewSettingsIfStale()
                if(DirectExtractionStart.offerPreheat(owner.studioStartReason(profile),
                        owner.currentCorrectedBrewTemperature(),profile.temperatureC))confirmPrepare(profile)
                else showActionBlock(block)
                render();return
            }
        }
        val missingScale = MissingScaleFallback.warningFor(
            item, profile, owner.snapshot.scaleState,
            scaleWeightControlActive = owner.scaleWeightControlActive,
        )?.takeIf { it.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED }
        if (missingScale != null) {
            confirmStartWithoutScale(profile, missingScale)
            render()
            return
        }
        // The service resolves this exact selected identity/slot and rechecks scale mode and
        // dispatch safety. No request survives navigation, binding, resume or dialog dismissal.
        clearActionBlock()
        owner.startShot(profile.id,profile.scaleMode,presetSlot)?.let(::showActionBlock)
        render()
    }
    private fun confirmPrepare(expected:CurveProfile?=null, stillValid: () -> Boolean = { true }) {
        taskHost.revokeShortcutStart()
        val owner = service ?: return
        val profile = selected()?.let {
            (application as MobileApplication).curves.resolve(it.id,
                owner.scaleWeightControlActive, presetSlot)
        } ?: run { showActionBlock(getString(R.string.extraction_choose_startable)); return }
        if(expected!=null && expected!=profile) {showActionBlock(getString(R.string.extraction_choose_startable));return}
        val corrected = owner.currentCorrectedBrewTemperature()
        val current = corrected?.let { number(it) + " °C" } ?: getString(R.string.settings_unknown)
        AlertDialog.Builder(host).setTitle(if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_prepare_title) else getString(R.string.extraction_real_prepare_title))
            .setMessage(getString(R.string.extraction_prepare_message, current, profile.temperatureC.toString()) +
                if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_prepare_effect)
                else getString(R.string.extraction_real_prepare_effect))
            .setPositiveButton(if (BuildConfig.MOCK_MODE) getString(R.string.extraction_mock_prepare_start) else getString(R.string.extraction_real_prepare_start)) { _, _ ->
                if(service!==owner || !visible) {showActionBlock(getString(R.string.service_unavailable));return@setPositiveButton}
                if (!stillValid()) { showActionBlock(getString(R.string.shortcut_start_cancelled)); return@setPositiveButton }
                val current=selected()?.let { (application as MobileApplication).curves.resolve(it.id,
                    owner.scaleWeightControlActive,presetSlot) }
                if(current!=profile)showActionBlock(getString(R.string.extraction_choose_startable))
                else owner.prepareBrew(profile.id, profile.scaleMode, presetSlot)?.let(::showActionBlock)
                render()
            }
            .setNegativeButton(getString(R.string.machine_settings_cancel), null).let(::showTransient)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        feedbackUi.save(outState)
        outState.putString("referenceShotId",referenceId)
        outState.putBoolean("referenceAllowAnyCurve", referenceAllowAnyCurve)
        outState.putInt(PresetSlots.EXTRA_SLOT,presetSlot)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroyView() {
        statusTransitions.reset()
        if (::compactBeanBinder.isInitialized) compactBeanBinder.release()
        automaticReviewDialog?.dismiss(); automaticReviewDialog = null
        unbindAutomaticReview?.invoke()
        unbindAutomaticReview = null
        automaticReviewId = null
        super.onDestroyView()
    }

    private fun render() {
        if (!::readiness.isInitialized) return
        val owner = taskHost.visibleService(service)
        val hideRetainedCup = taskHost.hidesRetainedCup(owner)
        feedbackUi.update(service, visible && !taskHost.observeOnly && !hideRetainedCup)
        val snapshot = owner?.snapshot ?: MobileSnapshot()
        val state = owner?.shotState ?: ExtractionState.IDLE
        // A library preview changes presentation, never the service state used by controls.
        val cupOwner = owner.takeUnless { hideRetainedCup }
        val cupState = cupOwner?.shotState ?: ExtractionState.IDLE
        val rawPoints = cupOwner?.chartPoints.orEmpty()
        val startObservation = cupOwner?.shotStartObservation.takeIf {
            cupState == ExtractionState.STARTING || cupState == ExtractionState.RUNNING
        }
        val now = MobileMonotonicClock.elapsedRealtime()
        val active=owner?.manualShotActive==true || state in setOf(ExtractionState.STARTING,
            ExtractionState.RUNNING,ExtractionState.STOP_REQUESTED)
        val frame = if (active) LiveTelemetry.machine(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, now)
            else LiveTelemetry.machineDisplay(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, now)
        val displayState = ExtractionStartObservationPresentation.displayState(cupState, startObservation,
            requiresStartObservation = owner?.usesAutomaticBoilerSettingsSync == true,
            legacyFlowObserved = owner?.hasObservedExtractionFlow == true)
        val statusLabel = shotLabel(displayState)
        chart.compactRunningExplanation = active
        pageHeader.visibility = View.VISIBLE
        val edge = dp(if (compactLandscapeLayout) 2 else 4)
        if (pageBody.paddingTop != edge) pageBody.setPadding(dp(4), edge, dp(4), edge)
        supportReadings.visibility = if (active) View.GONE else View.VISIBLE
        modeBadge.visibility = if (active && compactChrome && BuildConfig.MOCK_MODE) View.VISIBLE else View.GONE
        liveHeading.visibility = if (active && compactChrome) View.GONE else View.VISIBLE
        shotSummary.visibility = if (active && compactChrome) View.GONE else View.VISIBLE
        overviewHeading.visibility=if(active) View.GONE else View.VISIBLE
        // Running cups still need an identity and live connection context in the supporting pane.
        curveSummary.visibility = View.VISIBLE
        deviceSummary.visibility = View.VISIBLE
        chooseBeans.visibility=if(active || taskHost.observeOnly) View.GONE else View.VISIBLE
        val item = selected()
        val library = (application as MobileApplication).curves
        val weightControlActive = owner?.scaleWeightControlActive == true
        val profile = item?.let { library.resolve(it.id, weightControlActive, presetSlot) }
        val blocked = if (owner == null) getString(R.string.service_unavailable)
            else owner.extractionStartBlock(profile, item != null && profile == null)
        val unknownAdvice = if (state == ExtractionState.OUTCOME_UNKNOWN && snapshot.coffeeState != io.openhoyi.session.DeviceState.READY)
            getString(R.string.extraction_disconnect_advice_suffix) else
            owner?.manualSafetyMessage?.let { "\n$it" }.orEmpty()
        val studio = snapshot.settings?.flags?.and(0x04) == 0x04
        val corrected = owner?.displayCorrectedBrewTemperature(now)
        val temperatureReady = profile != null && corrected != null &&
            BrewPreparation.isAtTarget(corrected, profile.temperatureC)
        val preparation = owner?.brewPreparationState ?: BrewPreparation.State.IDLE
        val pendingDeferredStart = owner?.pendingIdleFreshStartActive == true
        val deferringReadbackGap = owner != null && profile != null && owner.canDeferStartAcrossReadbackGap(profile, now)
        val studioBlocked = if (owner != null && profile != null && !deferringReadbackGap && !pendingDeferredStart)
            owner.studioStartBlock(profile) else null
        val quietSettingsSync = owner?.machineSettingsSyncPending == true
        val studioReadinessBlock = studioBlocked.takeUnless { quietSettingsSync && owner?.machineBrewSettingsAvailable == false }
        val attention = owner?.machineControlAttentionMessage
        val readinessBlock = if (owner == null) blocked
            else owner.extractionReadinessMessage(profile, item != null && profile == null)
        val settingBusy = owner?.blockingSettingWriteState in setOf(
            SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)
        val sleepBusy = owner?.sleepNowState in setOf(SleepNowTracker.State.WRITING,
            SleepNowTracker.State.WAITING_ASLEEP)
        val slotLabel = if (presetSlot == 7) "" else getString(R.string.extraction_slot_suffix, presetSlot.toString())
        val hasCupTrace = rawPoints.isNotEmpty() || active ||
            cupState == ExtractionState.ENDED_OBSERVED || cupState == ExtractionState.OUTCOME_UNKNOWN
        val observedCup = taskHost.observeOnly || hasCupTrace
        val displayCurve = if (observedCup) cupOwner?.chartCurveId?.let(library::find) else item
        val recipe = if (observedCup) cupOwner?.activeShotRecipe?.forTrace(cupOwner.chartTraceIdentity)
            else profile?.let { ShotRecipeSnapshot.capture("preview", it) }
        val displayCurveName = when {
            observedCup && cupOwner?.chartSlot == ShotHistory.RIGHT_LEVER_SLOT -> {
                if (cupOwner.rightLeverAutoMismatch != null || cupOwner.chartCurveId == ShotHistory.LEVER_AUTO_CURVE_ID)
                    getString(R.string.lever_auto_label)
                else (displayCurve?.name ?: cupOwner.rightLeverAutoRecipeName)
                    ?.let { getString(R.string.lever_auto_named, it) }
                    ?: getString(R.string.lever_auto_label)
            }
            else -> recipe?.name ?: displayCurve?.name ?: getString(if (observedCup) {
                when (cupOwner?.chartCurveId) {
                    ShotHistory.MANUAL_CURVE_ID -> R.string.extraction_manual_label
                    ShotHistory.LEVER_AUTO_CURVE_ID -> R.string.lever_auto_label
                    else -> R.string.profiles_missing
                }
            } else R.string.extraction_unselected)
        }
        val elapsed = cupOwner?.extractionElapsedSeconds(now)
        val elapsedText = elapsed?.let { String.format(Locale.ROOT, "%02d:%02d", it / 60, it % 60) } ?: "—"
        curveSummary.show(getString(R.string.extraction_curve_summary, displayCurveName,
            if (observedCup) "" else slotLabel))
        val app = application as MobileApplication
        val cupNotes = if (observedCup) cupOwner?.chartTraceIdentity?.let {
            app.journalResult.getOrNull()?.find(it)?.notes
        } else null
        val currentPreparation = app.beanPreparationResult.getOrNull()?.current()
        val claimedCupDose = if (observedCup) currentPreparation?.takeIf {
            it.shotId != null && it.shotId == cupOwner?.chartTraceIdentity
        } else null
        val preparedDose = if (!active) currentPreparation?.takeIf { it.shotId == null } else null
        val readyPreparedDose = preparedDose?.takeIf { it.isReadyForBrew }
        val unconfirmedPreparedDose = preparedDose?.takeIf { !it.isReadyForBrew }
        val effectiveBeanState = if (!active) app.effectiveBeanState(includeExplicitPending = true)
            else DefaultBeanResolver.EffectiveBeanState.None
        val defaultReadyBean = effectiveBeanState as? DefaultBeanResolver.EffectiveBeanState.DefaultReady
        val suppressIdleCupBean = !active && (
            effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.SkippedForNextShot ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultInsufficient ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultDepleted ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultArchived ||
                effectiveBeanState is DefaultBeanResolver.EffectiveBeanState.DefaultMissing
            )
        if (unconfirmedPreparedDose != null) {
            val unconfirmedBeanName = app.beanDisplayNameFor(unconfirmedPreparedDose.beanId, unconfirmedPreparedDose.beanName)
            unconfirmedDoseBanner.text = getString(
                R.string.extraction_unconfirmed_dose_banner,
                unconfirmedBeanName,
                BeanQuantity.formatGrams(unconfirmedPreparedDose.amountMg),
            )
            unconfirmedDoseBanner.visibility = View.VISIBLE
        } else {
            unconfirmedDoseBanner.visibility = View.GONE
        }
        val cupBeanId = cupNotes?.beanId?.takeIf { it.isNotBlank() } ?: claimedCupDose?.beanId
        val cupBeanName = cupNotes?.let { n ->
            n.beanName?.takeIf { it.isNotBlank() }?.let { app.beanDisplayNameFor(n.beanId, it) }
        } ?: claimedCupDose?.let { app.beanDisplayNameFor(it.beanId, it.beanName) }
        val cupDoseMg = cupNotes?.doseMg ?: claimedCupDose?.amountMg
        val shownBeanName = when {
            suppressIdleCupBean -> null
            !active && readyPreparedDose != null -> app.beanDisplayNameFor(readyPreparedDose.beanId, readyPreparedDose.beanName)
            !active && defaultReadyBean != null -> defaultReadyBean.beanName
            else -> cupBeanName ?: readyPreparedDose?.let { app.beanDisplayNameFor(it.beanId, it.beanName) }
        }
        val shownDoseMg = when {
            suppressIdleCupBean -> null
            !active && readyPreparedDose != null -> readyPreparedDose.amountMg
            !active && defaultReadyBean != null -> defaultReadyBean.doseMg
            else -> cupDoseMg ?: readyPreparedDose?.amountMg
        }
        val selectedSequence = (if (observedCup) displayCurve else item)?.sequenceDocument
        val selectedAdvancedItem = if (observedCup) displayCurve else item
        val selectedAdvanced = selectedAdvancedItem?.advancedProfile
        val seqLive = cupOwner?.activeSequenceStatus(now)
        val hotSwitchLive = cupOwner?.activeHotSwitchStatus(now)
        val perShotTargetOverride = if (!observedCup && item != null) owner?.perShotTargetWeight(item.id) else null
        val effectiveAdvancedTargetHg = perShotTargetOverride ?: selectedAdvanced?.finalTargetWeightHundredthsGram
        val tempText = if (selectedSequence != null && selectedSequence.initialTemperatureC != selectedSequence.finalTemperatureC) {
            "${selectedSequence.initialTemperatureC} → ${selectedSequence.finalTemperatureC} °C"
        } else recipe?.temperatureC?.let { "$it °C" }
        recipeSummary.present(linkedMapOf(
            R.string.task_recipe_temperature to tempText,
            R.string.task_recipe_target to (if (selectedSequence != null) {
                val cutoff = if (selectedSequence.targetHundredthsGram > 0) " · ${number(selectedSequence.targetHundredthsGram)} g" else ""
                "${selectedSequence.totalRunsCount}× · ${selectedSequence.totalPlannedWaterMl} mL$cutoff"
            } else if (selectedAdvanced != null) {
                val weightPart = effectiveAdvancedTargetHg?.takeIf { it > 0 }?.let { " · ${formatCompactGrams(it)}" }.orEmpty()
                "${selectedAdvanced.stages.size} ${getString(R.string.advanced_stage_unit_short)}$weightPart"
            } else recipe?.let {
                if (it.targetHundredthsGram > 0) "${number(it.targetHundredthsGram)} g" else getString(R.string.extraction_no_weight_target)
            }),
            R.string.journal_bean to shownBeanName,
            R.string.task_recipe_dose to shownDoseMg?.let { "${BeanQuantity.formatGrams(it)} g" },
        ))
        deviceSummary.show(getString(R.string.extraction_device_summary, DeviceStatusText.connectionLabel(host, snapshot.coffeeState), DeviceStatusText.scaleConnectionLabel(host, snapshot.scaleState, snapshot.scaleNonGramUnit)))
        val manualOutcome = cupOwner?.manualTerminalOutcome
        val seqClockLabel = seqLive?.let { liveStatus ->
            when (liveStatus.phase) {
                SequenceExecutionController.Phase.POURING ->
                    getString(R.string.sequence_live_pouring_short, liveStatus.currentRunIndex + 1, liveStatus.totalRuns)
                SequenceExecutionController.Phase.RESTING -> when {
                    liveStatus.waitingTemperatureC != null -> getString(
                        R.string.sequence_live_reheating_short,
                        liveStatus.currentRunIndex + 1,
                        liveStatus.totalRuns,
                        liveStatus.waitingTemperatureC,
                    )
                    (liveStatus.remainingRestSeconds ?: 0) > 0 -> getString(
                        R.string.sequence_live_resting_short,
                        liveStatus.currentRunIndex + 1,
                        liveStatus.totalRuns,
                        liveStatus.remainingRestSeconds ?: 0,
                    )
                    else -> getString(
                        R.string.sequence_live_preparing_next_short,
                        (liveStatus.currentRunIndex + 2).coerceAtMost(liveStatus.totalRuns),
                        liveStatus.totalRuns,
                    )
                }
                else -> null
            }
        }
        val shownShotLabel = when {
            owner?.rightLeverAutoActive == true -> shotLabel(ExtractionState.RUNNING)
            owner?.manualShotActive == true -> getString(R.string.extraction_manual_label)
            manualOutcome == ManualShotPresentationGate.Outcome.ENDED -> shotLabel(ExtractionState.ENDED_OBSERVED)
            manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN -> shotLabel(ExtractionState.OUTCOME_UNKNOWN)
            manualOutcome == ManualShotPresentationGate.Outcome.DISCARDED -> getString(R.string.extraction_manual_label)
            owner?.scalePreflight == true -> getString(R.string.extraction_preflight_label)
            pendingDeferredStart -> shotLabel(ExtractionState.STARTING)
            seqClockLabel != null -> seqClockLabel
            else -> statusLabel
        }
        val stopSuffix = cupOwner?.stopReason?.takeUnless { cupOwner.chartCurveId == "manual" }
            ?.let { getString(R.string.extraction_stop_reason_suffix, stopLabel(it)) }.orEmpty()
        shotSummary.show(getString(R.string.extraction_shot_summary, shownShotLabel, stopSuffix))
        val seqGuidance = seqLive?.let { liveStatus ->
            when (liveStatus.phase) {
                SequenceExecutionController.Phase.POURING -> getString(
                    R.string.sequence_live_pouring_guidance,
                    liveStatus.currentRunIndex + 1,
                    liveStatus.totalRuns,
                    liveStatus.currentRunWaterMl,
                    String.format(Locale.ROOT, "%.1f", liveStatus.currentFlowTenths / 10.0),
                )
                SequenceExecutionController.Phase.RESTING -> {
                    val base = when {
                        liveStatus.waitingTemperatureC != null -> getString(
                            R.string.sequence_live_reheating_guidance,
                            liveStatus.currentRunIndex + 1,
                            liveStatus.totalRuns,
                            liveStatus.waitingTemperatureC,
                        )
                        (liveStatus.remainingRestSeconds ?: 0) > 0 -> getString(
                            R.string.sequence_live_resting_guidance,
                            liveStatus.currentRunIndex + 1,
                            liveStatus.totalRuns,
                            liveStatus.remainingRestSeconds ?: 0,
                        )
                        else -> getString(
                            R.string.sequence_live_preparing_next_guidance,
                            (liveStatus.currentRunIndex + 2).coerceAtMost(liveStatus.totalRuns),
                            liveStatus.totalRuns,
                        )
                    }
                    val tempStep = liveStatus.steppedBoilerTargetC?.let { " · " + getString(R.string.sequence_live_boiler_stepped, it) }.orEmpty()
                    base + tempStep
                }
                else -> null
            }
        }
        val guidance = when {
            owner?.rightLeverAutoActive == true -> owner.rightLeverAutoStatusMessage ?: getString(R.string.lever_auto_label)
            owner?.manualShotActive == true -> getString(R.string.extraction_manual_guidance)
            manualOutcome == ManualShotPresentationGate.Outcome.ENDED -> getString(R.string.extraction_ended_guidance)
            manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN -> getString(R.string.extraction_unknown_guidance)
            manualOutcome == ManualShotPresentationGate.Outcome.DISCARDED -> ""
            owner?.scalePreflight == true -> getString(R.string.extraction_preflight_guidance)
            pendingDeferredStart -> getString(R.string.extraction_starting_guidance)
            seqGuidance != null -> seqGuidance
            startObservation == io.openhoyi.session.ShotStartObservation.NOT_CONFIRMED -> getString(R.string.extraction_start_no_observation_guidance)
            displayState == ExtractionState.STARTING -> getString(R.string.extraction_starting_guidance)
            displayState == ExtractionState.RUNNING -> getString(R.string.extraction_running_guidance)
            cupState == ExtractionState.STOP_REQUESTED -> getString(R.string.extraction_stopping_guidance)
            cupState == ExtractionState.OUTCOME_UNKNOWN -> getString(R.string.extraction_unknown_guidance)
            cupState == ExtractionState.ENDED_OBSERVED -> getString(R.string.extraction_ended_guidance)
            else -> attention ?: readinessBlock ?: studioReadinessBlock ?: getString(R.string.extraction_ready_guidance)
        }
        val reviewId = cupOwner?.chartTraceIdentity?.takeIf { observedCup && !active && !cupOwner.manualShotActive }
        if (reviewId != automaticReviewId) {
            automaticReviewDialog?.dismiss()
            automaticReviewDialog = null
            unbindAutomaticReview?.invoke()
            unbindAutomaticReview = reviewId?.let { id ->
                (application as MobileApplication).shotReviews.observe(chartToolsButton, id, automaticReview::present)
            }
            automaticReviewId = reviewId
        }
        readiness.show(guidance + unknownAdvice)
        // Only ordinary, complete guidance shares the compact chrome. Every warning keeps its full row.
        val inlineGuidance = owner?.manualShotActive != true && owner?.scalePreflight != true &&
            unknownAdvice.isEmpty() && attention == null &&
            preparation == BrewPreparation.State.IDLE && !sleepBusy &&
            (displayState == ExtractionState.RUNNING || cupState == ExtractionState.ENDED_OBSERVED ||
                cupState == ExtractionState.IDLE && readinessBlock == null && studioReadinessBlock == null)
        compactIdentity.show(displayCurveName)
        compactIdentity.contentDescription = displayCurveName
        val navigationLocked = service?.let {
            ExtractionNavigationLock.isLocked(it.shotState, it.manualShotActive, it.scalePreflight)
        } == true
        val canOpenBeanPrep = !active && !taskHost.observeOnly && !navigationLocked
        compactBeanBinder.bind(
            app = app,
            active = active,
            observedCup = observedCup,
            canOpenBeanPrep = canOpenBeanPrep,
            nextPreparedDose = preparedDose,
            cupBeanId = cupBeanId,
            cupBeanName = cupBeanName,
            cupDoseMg = cupDoseMg,
            preferredBatchId = claimedCupDose?.batchId,
            effectiveBeanState = effectiveBeanState,
        )
        compactClock.show(shownShotLabel)
        compactClock.setTextColor(when {
            manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN || displayState == ExtractionState.OUTCOME_UNKNOWN ->
                getColor(R.color.mobile_danger)
            owner?.rightLeverAutoMismatch != null ->
                visual.warningInk
            owner?.rightLeverAutoActive == true ->
                getColor(R.color.mobile_success)
            seqLive?.phase == SequenceExecutionController.Phase.RESTING && seqLive.waitingTemperatureC != null ->
                visual.warningInk
            seqLive?.phase == SequenceExecutionController.Phase.RESTING ->
                style.accent
            owner?.manualShotActive != true && manualOutcome == null && displayState == ExtractionState.RUNNING ->
                getColor(R.color.mobile_success)
            else -> getColor(R.color.mobile_text)
        })
        compactElapsed.show(elapsedText)
        compactElapsed.contentDescription=elapsedText + if(BuildConfig.MOCK_MODE) " · Mock · " + getString(R.string.extraction_mock_subtitle) else ""
        val liveCompensation = owner?.displayBrewCompensationTenthsC
        val headerTemp = ExtractionHeaderTemperature.format(frame, liveCompensation)
        compactTemperature.show(headerTemp.text)
        compactTemperature.setTextColor(if (headerTemp.available) style.ink else style.muted)
        compactTemperature.contentDescription = "${getString(R.string.task_chart_temperature)} ${headerTemp.text}"
        val modeBadgeText = buildList {
            if (BuildConfig.MOCK_MODE) add("Mock")
            if (selectedAdvanced != null && !compactLandscapeLayout) add(getString(R.string.advanced_app_only_badge))
        }.joinToString(" · ")
        compactMode.show(modeBadgeText)
        compactMode.visibility = if (modeBadgeText.isNotEmpty()) View.VISIBLE else View.GONE
        compactMode.contentDescription = buildList {
            if (BuildConfig.MOCK_MODE) add(getString(R.string.extraction_mock_subtitle))
            if (selectedAdvanced != null) add(getString(R.string.advanced_app_only_desc))
        }.joinToString(" · ")
        val showAdvancedTargetPill = !active && !observedCup && !taskHost.observeOnly && !compactLandscapeLayout &&
            selectedAdvanced != null && selectedAdvanced.finalTargetWeightHundredthsGram > 0 && effectiveAdvancedTargetHg != null && effectiveAdvancedTargetHg > 0
        advancedTargetPill.visibility = if (showAdvancedTargetPill) View.VISIBLE else View.GONE
        if (showAdvancedTargetPill && effectiveAdvancedTargetHg != null) {
            val formatted = formatCompactGrams(effectiveAdvancedTargetHg)
            advancedTargetPill.show(getString(R.string.advanced_live_target_pill, formatted))
            advancedTargetPill.contentDescription = getString(R.string.advanced_live_target_pill_desc, formatted)
        }
        compactGuidance.show("")
        compactGuidance.visibility = View.GONE
        val stageRecipeOverlayEnabled = stageRecipePreference.enabled
        if (stageRecipeOverlayEnabled) {
            compactIdentity.setOnClickListener { showRecipeSheet() }
        } else {
            compactIdentity.setOnClickListener(null)
            compactIdentity.isClickable = false
        }
        compactIdentity.setOnLongClickListener { detailsButton.performClick(); true }
        val outcomeUnknown = manualOutcome == ManualShotPresentationGate.Outcome.UNKNOWN ||
            displayState == ExtractionState.OUTCOME_UNKNOWN
        readiness.setTextColor(getColor(if (outcomeUnknown ||
            (cupState == ExtractionState.IDLE && (readinessBlock != null || studioReadinessBlock != null)))
            R.color.mobile_danger else R.color.mobile_text))
        chooseCurve.visibility = if (!taskHost.observeOnly && presetSlot == 7 && (item == null || profile == null || !library.canStart(item)) &&
            !ShotGate.active(state) && owner?.manualShotActive != true) View.VISIBLE else View.GONE
        chooseCurve.show(if (item == null) getString(R.string.extraction_choose_curve) else getString(R.string.home_curve_replace))
        readiness.setTextColor(if (outcomeUnknown) visual.warningInk
            else if (cupState == ExtractionState.IDLE && (readinessBlock != null || studioReadinessBlock != null)) visual.stop else style.ink)
        readiness.background = if (outcomeUnknown) android.graphics.drawable.GradientDrawable().apply {
            setColor(visual.warningSurface); setStroke(dp(1), visual.warningBorder); cornerRadius = dp(12).toFloat()
        } else null
        val coffeeMissing = snapshot.coffeeState != DeviceState.READY
        val missingScaleWarning = MissingScaleFallback.warningFor(
            item, profile, snapshot.scaleState,
            scaleWeightControlActive = weightControlActive,
        )
        val requiredScaleMissing = missingScaleWarning?.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED
        connectDevices.visibility = if (!taskHost.observeOnly && !ShotGate.active(state) && owner?.manualShotActive != true &&
            (coffeeMissing || requiredScaleMissing))
            View.VISIBLE else View.GONE
        connectDevices.show(when {
            coffeeMissing && requiredScaleMissing -> getString(R.string.coffee_guide_extraction_connect_both)
            coffeeMissing -> getString(R.string.coffee_guide_extraction_connect_coffee)
            else -> getString(R.string.coffee_guide_extraction_connect_scale)
        })
        preparationStatus.show(if (snapshot.settings == null) getString(R.string.extraction_mode_missing) else if (!studio) getString(R.string.extraction_cafe_configuration) else
            getString(R.string.extraction_studio_summary, corrected?.let(::number) ?: "—", (profile?.temperatureC ?: "—").toString()) +
                when (preparation) {
                    BrewPreparation.State.IDLE -> if (temperatureReady) getString(R.string.extraction_temperature_ready) else getString(R.string.extraction_temperature_not_ready)
                    BrewPreparation.State.WRITING -> getString(R.string.task_shell_machine_preheating)
                    BrewPreparation.State.WAITING_TEMP ->
                        getString(PreheatStatusPresentation.waitingLabel(corrected, profile?.temperatureC))
                    BrewPreparation.State.READY -> if (temperatureReady) getString(R.string.extraction_prepare_ready) else getString(R.string.extraction_prepare_off_target)
                    BrewPreparation.State.CANCELLING -> getString(R.string.extraction_prepare_cancelling)
                    BrewPreparation.State.CANCEL_WRITTEN -> getString(R.string.extraction_prepare_cancel_written)
                    BrewPreparation.State.FAILED -> getString(R.string.extraction_prepare_failed)
                    BrewPreparation.State.UNKNOWN -> getString(R.string.extraction_prepare_unknown)
                })
        // Only fresh, non-actionable idle prose may live with the supporting details.
        // Writing, temperature wait, cancellation, failures and unknown outcomes stay fixed.
        val normalPreparation = attention == null && preparation == BrewPreparation.State.IDLE &&
            (quietSettingsSync || snapshot.settings != null && owner?.machineBrewSettingsAvailable == true &&
                (!studio || temperatureReady))
        preparationSummary.show(preparationStatus.text.toString())
        preparationSummary.visibility = if (normalPreparation) View.VISIBLE else View.GONE
        notificationStatus.show(if (BuildConfig.MOCK_MODE || notificationsAllowed()) "" else
            getString(R.string.extraction_notification_warning))
        alarmStatus.show(machineAlarms.describe(snapshot.alarmBits, snapshot.alarmAt, now))
        elapsedValue.show(elapsed?.let { "$it s" } ?: "—")
        pressureValue.show(getString(R.string.task_extraction_pressure, when (frame) {
            is ExtractionTelemetry -> String.format(Locale.ROOT, "%.1f", frame.pressureTenthsBar / 10.0)
            is IdleTelemetry -> String.format(Locale.ROOT, "%.1f", frame.brewPressureTenthsBar / 10.0)
            else -> "—"
        }))
        val scaleDisplay = cupOwner?.extractionScaleValue(now)
            ?: ExtractionScaleReadout.live(owner?.displayScaleObservation(snapshot.scaleObservation) ?: snapshot.scaleObservation, snapshot.scaleState, now)
        val readoutShotActive = owner?.manualShotActive == true ||
            ShotGate.active(owner?.shotState ?: ExtractionState.IDLE)
        val readoutManuallyTared = owner?.tareState == io.openhoyi.session.StandaloneTare.State.CONFIRMED ||
            owner?.manualSoftwareTareActive == true
        scaleReadout.present(scaleDisplay, shotActive = readoutShotActive, manuallyTared = readoutManuallyTared)
        val tareBusy = owner?.tareState in setOf(
            io.openhoyi.session.StandaloneTare.State.WRITING,
            io.openhoyi.session.StandaloneTare.State.WAITING_ZERO,
        )
        val canShowTare = owner != null && ExtractionScaleTarePolicy.isAllowed(
            scaleState = snapshot.scaleState,
            capabilities = snapshot.scaleCapabilities,
            shotState = state,
            manualShotActive = owner.manualShotActive,
            scalePreflight = owner.scalePreflight,
            rightLeverAutoActive = owner.rightLeverAutoActive,
            scaleWeightControlActive = owner.scaleWeightControlActive,
            tareBusy = false,
        )
        scaleTareButton.visibility = if (canShowTare) View.VISIBLE else View.GONE
        scaleTareButton.isEnabled = canShowTare && !tareBusy
        val scale = LiveTelemetry.scale(snapshot.scaleObservation, snapshot.scaleState, now)?.hundredthsGram
        val points = ExtractionReference.align(rawPoints).points
        val plottedItem = if (hasCupTrace) displayCurve else item
        val beanSummary = listOfNotNull(
            shownBeanName?.takeIf { it.isNotBlank() },
            shownDoseMg?.let { "${BeanQuantity.formatGrams(it)} g" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        val targetForOverlay = if (observedCup) cupOwner?.activeShotTargetHundredthsGram
            else (effectiveAdvancedTargetHg ?: profile?.targetHundredthsGram)
        val isManualOverlay = owner?.manualShotActive == true || cupOwner?.chartCurveId == "manual"
        val abortedEarlyForOverlay = (cupOwner?.stopReason in setOf(
            StopReason.MANUAL.name,
            StopReason.SCALE_UNAVAILABLE.name,
            StopReason.TARE_UNCONFIRMED.name,
            StopReason.START_CONDITIONS_CHANGED.name,
        ) || hotSwitchLive?.stoppedEarly == true) && hotSwitchLive?.completedNormally != true
        val stageOverlay = LiveCurveStageProjection.build(
            item = plottedItem,
            profile = if (hasCupTrace) plottedItem?.let { library.resolve(it.id, (targetForOverlay ?: 0) > 0) } ?: profile else profile,
            points = points,
            rawPointsOffsetMs = rawPoints.firstOrNull()?.elapsedMs ?: 0L,
            sequenceStatus = seqLive,
            hotSwitchStatus = hotSwitchLive,
            extractionState = displayState,
            isManual = isManualOverlay,
            targetWeightHundredthsGram = targetForOverlay ?: effectiveAdvancedTargetHg,
            beanSummary = beanSummary,
            labels = stageOverlayLabels,
            abortedEarly = abortedEarlyForOverlay,
        )
        latestStageOverlay = stageOverlay
        if (!stageRecipeOverlayEnabled) {
            recipeSheetDialog?.dismiss(); recipeSheetDialog = null; recipeSheetView = null
        } else if (stageOverlay != null) {
            recipeSheetView?.present(stageOverlay)
        }
        val pureManualLeverActive = owner?.manualShotActive == true && owner.rightLeverAutoActive != true
        val retainedManualLeverTrace = !active && owner?.rightLeverAutoActive != true &&
            cupOwner?.chartCurveId == ShotHistory.MANUAL_CURVE_ID && points.any { it.chartLeverOpeningPercent != null }
        studioTelemetry?.let { panel ->
            val pTenths = when (frame) {
                is ExtractionTelemetry -> frame.pressureTenthsBar
                is IdleTelemetry -> frame.brewPressureTenthsBar
                else -> null
            }
            val stagesCount = stageOverlay?.totalStageCount
                ?: seqLive?.totalRuns
                ?: plottedItem?.let(StudioMorandiPalette::stagesForCurve)
                ?: 3
            val stagePhase = when (stageOverlay?.activePhase) {
                LiveChartStageOverlay.ActivePhase.RUNNING,
                LiveChartStageOverlay.ActivePhase.BLOOM,
                LiveChartStageOverlay.ActivePhase.RESTING -> StudioStagePhase.RUNNING
                LiveChartStageOverlay.ActivePhase.ABORTED -> StudioStagePhase.ABORTED
                LiveChartStageOverlay.ActivePhase.COMPLETED -> StudioStagePhase.COMPLETED
                else -> StudioStagePhase.IDLE
            }
            val activeStage = stageOverlay?.activeStageIndex ?: when (stagePhase) {
                StudioStagePhase.IDLE -> -1
                StudioStagePhase.COMPLETED -> stagesCount
                StudioStagePhase.ABORTED -> 0
                StudioStagePhase.RUNNING -> 0
            }
            val stageProgress = stageOverlay?.activeStageProgress ?: when (stagePhase) {
                StudioStagePhase.IDLE -> 0f
                StudioStagePhase.COMPLETED -> 1f
                StudioStagePhase.ABORTED -> 0.5f
                StudioStagePhase.RUNNING -> 0.1f
            }
            panel.present(
                elapsed,
                pTenths,
                scale,
                headerTemp.text,
                stagesCount,
                activeStage,
                scaleDisplay.number,
                stagePhase,
                stageProgress,
                pureManualLeverActive = pureManualLeverActive,
                stageCaptionOverride = stageOverlay?.stageCaptionOverride,
                weightSubtitle = scaleReadout.currentStatusSubtitle(),
            )
        }
        chart.unavailableLiveMetrics = buildSet {
            if (frame == null) addAll(listOf(ChartMetric.PRESSURE, ChartMetric.WATER, ChartMetric.WATER_FLOW, ChartMetric.TEMPERATURE, ChartMetric.LEVER_OPENING))
            if (scale == null) addAll(listOf(ChartMetric.FLOW, ChartMetric.YIELD))
        }
        // Connected but stale scales stay explicitly unknown; no cup/tare evidence is inferred.
        val scaleQuantity = scale != null || snapshot.scaleState == DeviceState.READY
        quantityLabel.show(getString(if (scaleQuantity) R.string.task_extraction_scale else R.string.task_extraction_water))
        val water = (frame as? ExtractionTelemetry)?.takeUnless { it.brewWait || hideRetainedCup }?.totalWaterTenthsMl
            ?: hotSwitchLive?.takeIf { !hideRetainedCup }?.stitchedWaterTenthsMl
            ?: seqLive?.takeIf { !hideRetainedCup }?.cumulativeWaterTenthsMl
        val waterText = "${water?.let { String.format(Locale.ROOT, "%.1f", it / 10.0) } ?: "—"} ml"
        weightValue.show(if (scaleQuantity) "${scale?.let(::number) ?: "—"} g" else waterText)
        waterValue.show(getString(R.string.task_extraction_water) + " " + waterText)
        (waterValue.parent.parent as View).visibility = if (scaleQuantity) View.VISIBLE else View.GONE
        val cupFlow = if (scale != null && frame is ExtractionTelemetry && !frame.brewWait)
            CurveDisplaySmoother.liveCupFlow(rawPoints).lastOrNull() else null
        flowValue.show(getString(R.string.task_extraction_flow,
            cupFlow?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"))
        val displayTemperature = BrewTemperatureDisplay.correctedOrNull(frame, liveCompensation)?.let(::number) ?: "—"
        temperatureValue.show(getString(R.string.task_extraction_temperature, displayTemperature))
        live.show(getString(R.string.extraction_live_temperature, displayTemperature))
        val target = if (observedCup) cupOwner?.activeShotTargetHundredthsGram
            else profile?.targetHundredthsGram
        // Keep detailed target/stop guidance available in Overview, not below the action.
        weightTarget.visibility = View.GONE
        weightTarget.show(if (owner?.manualShotActive != true && target != null && target > 0) {
            val progress = getString(R.string.extraction_weight_progress, scale?.let(::number) ?: "—", number(target))
            val advice = when {
                owner?.scalePreflight == true -> getString(R.string.extraction_preflight_weight_advice)
                cupOwner?.stopReason == StopReason.TARGET_WEIGHT.name -> getString(R.string.extraction_target_stop_advice)
                cupOwner?.stopReason == StopReason.STAGE_COMPLETE.name -> getString(R.string.extraction_stop_stage_complete)
                cupOwner?.stopReason == StopReason.MANUAL.name -> getString(R.string.extraction_manual_stop_advice)
                cupOwner?.stopReason == StopReason.SCALE_UNAVAILABLE.name -> getString(R.string.extraction_scale_stop_advice)
                displayState == ExtractionState.RUNNING -> getString(R.string.extraction_auto_stop_advice)
                state == ExtractionState.STOP_REQUESTED -> getString(R.string.extraction_pending_stop_advice)
                else -> getString(R.string.extraction_weight_control_advice)
            }
            "$progress\n$advice"
        } else if (target == 0 && profile != null) getString(R.string.extraction_no_weight_advice) else "")
        val traceId = cupOwner?.manualChartIdentity ?: cupOwner?.chartTraceIdentity
        chart.traceIdentity = traceId
        chart.expectedRanges = when {
            taskHost.observeOnly || cupOwner?.manualShotActive == true || cupOwner?.chartCurveId == "manual" -> emptyMap()
            traceId != null && observedCup -> observedAxisSeed(traceId, recipe, displayCurve, library,
                weightControlActive)
            (!observedCup || active) && item?.sequenceDocument != null ->
                ChartAxisSeed.fromSequence(item.sequenceDocument, weightControlActive)
            (!observedCup || active) && selectedAdvanced != null ->
                ChartAxisSeed.fromAdvanced(
                    selectedAdvanced,
                    selectedAdvancedItem?.customDocument?.temperatureC ?: 93,
                    effectiveAdvancedTargetHg,
                )
            !observedCup || active -> ChartAxisSeed.from(profile)
            else -> emptyMap()
        }
        val isSequenceChart = seqLive != null || (hasCupTrace &&
            (displayCurve?.sequenceDocument != null || cupOwner?.chartCurveId?.let(CurveSequenceDocument::isSequenceId) == true))
        val alignedStageMarkers = when {
            hotSwitchLive != null -> {
                val offset = rawPoints.firstOrNull()?.elapsedMs ?: 0L
                hotSwitchLive.stageStartElapsedMs.mapIndexed { idx, ms ->
                    if (idx == 0) 0L else (ms - offset).coerceAtLeast(0L)
                }
            }
            seqLive != null -> {
                val offset = rawPoints.firstOrNull()?.elapsedMs ?: 0L
                seqLive.stageStartElapsedMs.mapIndexed { idx, ms ->
                    if (idx == 0) 0L else (ms - offset).coerceAtLeast(0L)
                }
            }
            isSequenceChart -> SequenceStageMarkers.fromPoints(points)
            else -> emptyList()
        }
        val visibleChartStageOverlay = if (stageRecipeOverlayEnabled) stageOverlay else null
        val nextCutYieldGuide = LiveCurveStageProjection.resolveNextCutYieldGuide(stageOverlay, alignedStageMarkers)
        val recipeClickHandler: (() -> Unit)? = if (stageRecipeOverlayEnabled) ({ showRecipeSheet() }) else null
        if (chart.stageMarkersMs != alignedStageMarkers) chart.stageMarkersMs = alignedStageMarkers
        if (chart.nextCutYieldGuide != nextCutYieldGuide) chart.nextCutYieldGuide = nextCutYieldGuide
        if (chart.stageOverlay != visibleChartStageOverlay) chart.stageOverlay = visibleChartStageOverlay
        if ((chart.onRecipeOverlayClick != null) != (recipeClickHandler != null)) chart.onRecipeOverlayClick = recipeClickHandler
        chart.leverOpeningEnabled = pureManualLeverActive || retainedManualLeverTrace
        chart.forceDefaultYieldForAdvanced = selectedAdvanced?.requiresScale == true
        if (chart.points != points) chart.points = points
        seriesSelector?.refreshReadings()
        traceCurve.show(if(rawPoints.isNotEmpty()) getString(R.string.reference_trace_curve,
            plottedItem?.name ?: getString(if(cupOwner?.chartCurveId=="manual") R.string.extraction_manual_label
                else R.string.profiles_missing)) else "")
        val referenceCurve = plottedItem?.id?.takeIf { owner?.manualShotActive != true }
        referenceChoice.isEnabled = referenceCurve != null
        val pendingRef = pendingReferenceShotId
        if (pendingRef != null && referenceCurve != null) {
            pendingReferenceShotId = null
            referenceCurveId = referenceCurve
            loadReference(pendingRef, referenceCurve, allowAnyCurve = true)
        } else if (referenceCurveId != referenceCurve) {
            referenceCurveId = referenceCurve
            loadReference(referenceId, referenceCurve, allowAnyCurve = referenceAllowAnyCurve)
        }
        compareButton.present(
            enabled = referenceCurve != null,
            active = referenceId != null,
            shortReferenceName = referenceStartedAtMs?.let { ExtractionComparePresentation.formatShortReferenceTime(it) }
                ?: ExtractionComparePresentation.extractShortLabel(chart.referenceLabel),
            compact = compactControlsActive,
        )
        stageTargets.show(plottedItem?.let { source ->
            val targets=CurveStageParameters.pressureTargets(source)
            if(targets.isNotEmpty())
                targets.mapIndexed {index,target -> getString(R.string.reference_stage,(index+1).toString(),
                    String.format(Locale.ROOT,"%.1f",target/10.0))}.joinToString("\n")
            else getString(R.string.reference_raw)
        }.orEmpty())
        prepare.isEnabled = owner?.running == true && owner.machineControlSafetyMessage == null &&
            blocked == null && owner.machineBrewSettingsAvailable && studio && !temperatureReady &&
            !settingBusy && !sleepBusy &&
            preparation == BrewPreparation.State.IDLE
        val hasUnconsumedBrewWaitRecovery =
            owner?.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
                owner.brewWaitConsumedByActiveShot != true
        cancelPrepare.isEnabled = owner?.running == true && owner?.manualShotActive != true &&
            (preparation != BrewPreparation.State.IDLE ||
                hasUnconsumedBrewWaitRecovery && preparation == BrewPreparation.State.IDLE) &&
            owner?.brewWaitCancelBlock == null
        // Only remove non-actionable preparation controls during a running cup.
        // Unresolved preparation/recovery states retain their controls and fixed status.
        val hideIdlePreparation = active && normalPreparation && !prepare.isEnabled && !cancelPrepare.isEnabled &&
            !hasUnconsumedBrewWaitRecovery
        preparationTools.visibility = if (hideIdlePreparation || taskHost.observeOnly) View.GONE else View.VISIBLE
        cancelPrepare.show(if (preparation == BrewPreparation.State.CANCEL_WRITTEN)
            getString(R.string.extraction_cancel_prepare_again) else getString(R.string.extraction_cancel_prepare))
        val advancedScaleRequired = !active && !taskHost.observeOnly &&
            selectedAdvanced?.requiresScale == true && !weightControlActive
        val advancedScaleDisconnected = owner?.advancedScaleDisconnectAlert == true
        val startAction = if (attention != null) protectedStart else start
        val startProtected = attention != null || blocked != null || studioBlocked != null ||
            settingBusy || sleepBusy || advancedScaleRequired
        val showPreheatStatus = AutoPreheatPresentation.showStudioStatus(snapshot.settings?.flags,
            owner?.autoPreheatInitialTemperature != null && preparation != BrewPreparation.State.IDLE,
            owner?.autoPreheatMessage)
        val preheatModel = AutoPreheatPresentation.describe(AutoPreheatPresentation.Facts(
            showPreheatStatus, owner?.running == true && snapshot.coffeeState == DeviceState.READY,
            preparation, profile?.id, profile?.temperatureC,
            owner?.effectivePreheatProfileId, owner?.effectivePreheatTargetC,
            corrected, owner?.autoPreheatInitialTemperature))
        val controlUnresponsive = owner?.coffeeDownlinkControlUnresponsive == true
        val startUnresponsive = owner?.coffeeDownlinkStartUnresponsive == true
        val reconnectedNotice = owner?.coffeeDownlinkReconnectedNotice == true
        val hardwareAlarmBlockLabelRes = ExtractionIslandPolicy.p1BlockedStartLabelRes(
            running = owner?.running == true,
            alarmBits = snapshot.alarmBits,
            controlUnresponsive = controlUnresponsive,
        )
        val startTone = when {
            hardwareAlarmBlockLabelRes != null -> StartButtonTone.BLOCKED
            preheatModel.phase == AutoPreheatPresentation.Phase.COOLING -> StartButtonTone.COOLING
            preheatModel.phase in setOf(AutoPreheatPresentation.Phase.SENDING, AutoPreheatPresentation.Phase.WAITING) ||
                preparation in setOf(BrewPreparation.State.WRITING, BrewPreparation.State.WAITING_TEMP) -> StartButtonTone.PREHEATING
            startProtected || !startAction.isEnabled -> StartButtonTone.BLOCKED
            else -> StartButtonTone.READY
        }
        val splitAttached = beanQuickAction.visibility == View.VISIBLE
        if (appliedStartSurface != Triple(startAction, startTone, splitAttached)) {
            appliedStartSurface = Triple(startAction, startTone, splitAttached)
            val strokePx = dp(1).coerceAtLeast(1)
            val r = dp(12).toFloat()
            val startSurface = android.graphics.drawable.GradientDrawable().apply {
                if (splitAttached) cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                else cornerRadius = r
                when (startTone) {
                    StartButtonTone.READY -> setColor(visual.liveStart)
                    StartButtonTone.PREHEATING -> {
                        setColor(visual.livePreheatingFill)
                        setStroke(strokePx, visual.livePreheatingBorder)
                    }
                    StartButtonTone.COOLING -> {
                        setColor(visual.liveCoolingFill)
                        setStroke(strokePx, visual.liveCoolingBorder)
                    }
                    StartButtonTone.BLOCKED -> {
                        setColor(visual.liveProtectedFill)
                        setStroke(strokePx, visual.liveProtectedBorder)
                    }
                }
            }
            val startMask = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE)
                if (splitAttached) cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                else cornerRadius = r
            }
            val rippleColor = when (startTone) {
                StartButtonTone.READY -> 0x33FFFFFF
                else -> style.selected
            }
            startAction.backgroundTintList = null
            startAction.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(rippleColor),
                startSurface,
                startMask,
            )
            startAction.setTextColor(when (startTone) {
                StartButtonTone.READY -> if (style.studio) style.onPrimary else android.graphics.Color.WHITE
                StartButtonTone.PREHEATING -> visual.livePreheatingInk
                StartButtonTone.COOLING -> visual.liveCoolingInk
                StartButtonTone.BLOCKED -> visual.liveProtectedInk
            })
        }
        val progressBarColor = when (startTone) {
            StartButtonTone.COOLING -> visual.liveCoolingProgress
            else -> visual.livePreheatingProgress
        }
        val buttonMessage = when {
            hardwareAlarmBlockLabelRes != null -> getString(hardwareAlarmBlockLabelRes)
            advancedScaleRequired -> getString(R.string.advanced_start_connect_scale)
            pendingDeferredStart -> shotLabel(ExtractionState.STARTING)
            showPreheatStatus -> AutoPreheatPresentation.buttonMessage(preheatModel, preparation, owner?.autoPreheatMessage)
            else -> null
        }
        AutoPreheatButton.bind(startAction, preheatModel, corrected, profile?.temperatureC,
            buttonMessage, progressColor = progressBarColor)
        startAction.contentDescription = listOfNotNull(startAction.contentDescription?.toString(), readinessBlock ?: studioReadinessBlock)
            .joinToString(" · ")
        val stopAction = StopActionPresentation.describe(state, snapshot.coffeeState, owner?.running == true)
        val rightLeverStopVisible = owner?.rightLeverAutoActive == true
        val observeOnly = (owner?.manualShotActive == true && !rightLeverStopVisible) || taskHost.observeOnly
        stop.isEnabled = if (rightLeverStopVisible) {
            snapshot.coffeeState == DeviceState.READY && owner?.rightLeverAutoStopBusy != true
        } else {
            stopAction.enabled && !observeOnly
        }
        stop.visibility = if (rightLeverStopVisible || (stopAction.visible && !observeOnly)) View.VISIBLE else View.GONE
        val showStart = !rightLeverStopVisible && !stopAction.visible && !observeOnly
        if (showStart && attention != null) protectedStartReason = blocked ?: attention
        start.visibility = if (showStart && attention == null) View.VISIBLE else View.GONE
        protectedStart.visibility = if (showStart && attention != null) View.VISIBLE else View.GONE
        // Same resolved profile/slot as startSelectedCurve(); observed records never select a recipe.
        pendingRecipeLabel.bind(PendingRecipePresentation.name(observedCup, cupOwner?.chartCurveId,
            profile?.id, profile?.name, profile?.let(library::validated) == true,
            startVisible = showStart))
        actionButtonsContainer.visibility = if (start.visibility == View.VISIBLE ||
            protectedStart.visibility == View.VISIBLE ||
            stop.visibility == View.VISIBLE ||
            pendingRecipeLabel.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        val collapseActionDock = ExtractionActionDockPolicy.shouldCollapseFooter(
            isPhone = phoneDeviceLayout,
            portrait = portraitLiveLayout,
            pureManualLeverActive = pureManualLeverActive,
            scaleReadoutVisible = scaleReadout.visibility == View.VISIBLE,
            actionButtonsVisible = actionButtonsContainer.visibility == View.VISIBLE,
        )
        val desiredDockVisibility = if (collapseActionDock) View.GONE else View.VISIBLE
        if (actionDockContainer.visibility != desiredDockVisibility) {
            actionDockContainer.visibility = desiredDockVisibility
            extractionWorkspace.requestLayout()
        }
        mockManualLeverButton?.let { button ->
            val mockLeverRunning = owner?.mockManualLeverActive == true
            val canShowMockLever = BuildConfig.MOCK_MODE &&
                owner?.running == true &&
                owner.isFirmwareVmActive != true &&
                !taskHost.observeOnly &&
                (mockLeverRunning || (!active && owner.manualShotActive != true))
            button.visibility = if (canShowMockLever) View.VISIBLE else View.GONE
            button.isEnabled = canShowMockLever
            button.show(getString(if (mockLeverRunning) R.string.mock_manual_lever_stop else R.string.mock_manual_lever_start))
        }
        stop.show(when {
            rightLeverStopVisible -> getString(if (owner?.rightLeverAutoStopBusy == true) R.string.stop_processing else R.string.home_stop)
            owner?.scalePreflight == true -> getString(R.string.home_start_cancel)
            else -> getString(stopAction.labelResource)
        })
        // Project waiting/unknown evidence without altering the STOP action or controller state.
        // Non-safety writes (SETTING/CUP_RESET/SLEEP_SCHEDULE/SLEEP_NOW) stay quiet in UI & Island.
        val noticeState = if (outcomeUnknown) ExtractionState.OUTCOME_UNKNOWN else displayState
        // Café mode is configuration, never a notice saying it is safe to start.
        val preparationNeedsNotice = !normalPreparation &&
            (preparation != BrewPreparation.State.IDLE || studio || snapshot.settings == null)
        val rightLeverMismatch = owner?.rightLeverAutoMismatch != null
        val rightLeverShotId = owner?.rightLeverAutoShotId
        if (!rightLeverMismatch) dismissedRightLeverMismatchShotId = null
        rightLeverMismatchBanner.visibility =
            if (rightLeverMismatch && rightLeverShotId != null && dismissedRightLeverMismatchShotId != rightLeverShotId)
                View.VISIBLE else View.GONE
        val showPreheatRecovery = !taskHost.observeOnly && owner?.running == true &&
            owner.manualSafetyMessage == null &&
            hasUnconsumedBrewWaitRecovery &&
            owner.machineWriteAcknowledgementAvailable
        if (!showPreheatRecovery) lastPreheatRecoveryFeedback = null
        // P0-4 Scheme B: full-width preheatRecoveryBanner is replaced by Dynamic Island P2 micro-capsule.
        preheatRecoveryBanner.visibility = View.GONE
        val primaryAlarmShort = snapshot.alarmBits?.let { bits ->
            val firstBit = io.openhoyi.session.CoffeeAlarmPolicy.firstBlockingBit(bits)
            val code = firstBit?.let(io.openhoyi.session.CoffeeAlarmCatalog::codeForBit)
            machineAlarms.active(bits).firstOrNull { it.code == code }?.description ?: code
        }
        val genericWriteUnknown = !showPreheatRecovery && (
            preparation == BrewPreparation.State.UNKNOWN ||
                !owner?.manualSafetyMessage.isNullOrBlank() ||
                !attention.isNullOrBlank()
            )
        val unknownKindForIsland = when {
            showPreheatRecovery || preparation == BrewPreparation.State.UNKNOWN ||
                (hasUnconsumedBrewWaitRecovery && preparation != BrewPreparation.State.CANCELLING) ->
                ExtractionIslandQueue.UnknownWriteKind.PREHEAT
            else -> ExtractionIslandQueue.UnknownWriteKind.GENERIC
        }
        val unknownDetailText = when {
            showPreheatRecovery -> lastPreheatRecoveryFeedback ?: getString(R.string.island_unknown_pop_desc_preheat)
            !owner?.manualSafetyMessage.isNullOrBlank() -> owner?.manualSafetyMessage.orEmpty()
            unknownKindForIsland == ExtractionIslandQueue.UnknownWriteKind.PREHEAT ->
                getString(R.string.island_unknown_pop_desc_preheat)
            !attention.isNullOrBlank() -> attention.orEmpty()
            else -> ""
        }
        val unconfirmedBeanNameForIsland = unconfirmedPreparedDose?.let {
            app.beanDisplayNameFor(it.beanId, it.beanName)
        }
        val islandFacts = ExtractionIslandQueue.Facts(
            extracting = active || owner?.manualShotActive == true || owner?.rightLeverAutoActive == true,
            observeOnly = taskHost.observeOnly,
            running = owner?.running == true,
            alarmBits = snapshot.alarmBits,
            primaryAlarmShortLabel = primaryAlarmShort,
            alarmDetail = alarmStatus.text.toString(),
            preheatRecoveryUnknown = showPreheatRecovery,
            genericWriteUnknown = genericWriteUnknown,
            unknownDetail = unknownDetailText,
            unknownKind = unknownKindForIsland,
            unconfirmedDoseBeanName = unconfirmedBeanNameForIsland,
            unconfirmedDoseAmountMg = unconfirmedPreparedDose?.amountMg,
            studio = studio,
            targetTempC = profile?.temperatureC,
            correctedTempHundredthsC = corrected,
            controlUnresponsive = controlUnresponsive,
            startUnresponsive = startUnresponsive,
            reconnectedNotice = reconnectedNotice,
            advancedScaleDisconnected = advancedScaleDisconnected,
            advancedScaleRequired = advancedScaleRequired,
        )
        currentIslandItems = ExtractionIslandQueue.build(islandFacts)
        dynamicIsland.present(islandFacts)
        if (portraitLiveLayout) {
            val headerH = pageHeader.height.takeIf { it > 0 } ?: dp(46)
            val islandGap = dp(if (compactLandscapeLayout) 4 else if (!style.studio) 8 else 6)
            val islandReserve = if (currentIslandItems.isNotEmpty()) {
                val islandH = dynamicIsland.height.takeIf { it > 0 }
                    ?: dynamicIsland.measuredHeight.takeIf { it > 0 }
                    ?: dp(34)
                islandGap + islandH + dp(6)
            } else 0
            val desiredTop = headerH + islandReserve
            if (chart.liveHeaderHeightPx != desiredTop) {
                chart.liveHeaderHeightPx = desiredTop
                extractionWorkspace.requestLayout()
            }
        }
        if (currentIslandItems.isNotEmpty()) {
            PreheatToast.dismiss(host)
        }
        val softwareTareNotice = MissingScaleFallback.softwareTareNoticeFor(
            snapshot.scaleState,
            snapshot.scaleCapabilities,
            mockMode = BuildConfig.MOCK_MODE && owner?.isFirmwareVmActive != true,
        )
        // Advanced curves use the floating Dynamic Island micro-capsule for scale guidance so zero plot height is lost.
        val showMissingScaleBanner = !taskHost.observeOnly && !showPreheatRecovery && selectedAdvanced == null &&
            missingScaleWarning != null &&
            when (missingScaleWarning.reason) {
                MissingScaleFallback.Reason.SCALE_DISCONNECTED ->
                    showStart && snapshot.coffeeState == DeviceState.READY
                MissingScaleFallback.Reason.SCALE_NO_WEIGHT_CONTROL ->
                    !outcomeUnknown && (showStart || (active && owner?.manualShotActive != true && !compactLandscapeLayout))
            }
        val showSoftwareTareBanner = !showMissingScaleBanner && !showPreheatRecovery && !outcomeUnknown &&
            softwareTareNotice != null && !(active && compactLandscapeLayout)
        missingScaleBanner.visibility = if (showMissingScaleBanner || showSoftwareTareBanner) View.VISIBLE else View.GONE
        if (showMissingScaleBanner && missingScaleWarning != null) {
            val isDisconnected = missingScaleWarning.reason == MissingScaleFallback.Reason.SCALE_DISCONNECTED
            missingScaleConnectButton.visibility = if (isDisconnected) View.VISIBLE else View.GONE
            val vPad = if (isDisconnected) dp(8) else dp(if (compactLandscapeLayout) 4 else 6)
            val endPad = if (isDisconnected) dp(8) else dp(12)
            if (missingScaleBanner.paddingTop != vPad || missingScaleBanner.paddingRight != endPad) {
                missingScaleBanner.setPadding(dp(12), vPad, endPad, vPad)
            }
            missingScaleMessage.show(getString(
                if (isDisconnected) R.string.extraction_missing_scale_banner
                else R.string.extraction_non_control_scale_banner,
                number(missingScaleWarning.targetHundredthsGram),
                missingScaleWarning.fallbackWaterMl,
            ))
        } else if (showSoftwareTareBanner && softwareTareNotice != null) {
            missingScaleConnectButton.visibility = View.GONE
            val vPad = dp(if (compactLandscapeLayout) 4 else 6)
            val endPad = dp(12)
            if (missingScaleBanner.paddingTop != vPad || missingScaleBanner.paddingRight != endPad) {
                missingScaleBanner.setPadding(dp(12), vPad, endPad, vPad)
            }
            missingScaleMessage.show(getString(
                if (softwareTareNotice == MissingScaleFallback.SoftwareTareNotice.UNVERIFIED_UNIT)
                    R.string.extraction_software_tare_unverified_unit_banner
                else R.string.extraction_software_tare_banner,
            ))
        }
        val coffeeDisconnectedIdle = !active && !outcomeUnknown && snapshot.coffeeState != DeviceState.READY
        val duplicateStudioTempBlock = preparationNeedsNotice && preparation == BrewPreparation.State.IDLE &&
            readinessBlock == null && studioReadinessBlock != null
        val facts=ExtractionStatusPresentation.Facts(noticeState,active,owner?.running==true,
            !taskHost.observeOnly && (readinessBlock!=null || (studioReadinessBlock!=null && !duplicateStudioTempBlock)),
            owner?.manualShotActive==true,owner?.scalePreflight==true,preparation,preparationNeedsNotice,
            snapshot.alarmBits,snapshot.alarmAt,now,!attention.isNullOrBlank(),!owner?.manualSafetyMessage.isNullOrBlank(),
            false, false,
            notificationStatus.text.isNotBlank(),frame!=null,
            (profile?.targetHundredthsGram ?: 0)>0 || missingScaleWarning != null || rawPoints.any { it.weightHundredthsGram!=null } || snapshot.scaleState==DeviceState.READY,
            LiveTelemetry.scale(snapshot.scaleObservation,snapshot.scaleState,now)!=null,
            rightLeverMismatch, coffeeDisconnectedIdle)
        val notices=ExtractionStatusPresentation.signals(facts).map { signal ->
            val detail=when(signal.kind) {
                ExtractionStatusPresentation.Kind.GUIDANCE -> readiness.text.toString()
                ExtractionStatusPresentation.Kind.PREPARATION -> preparationStatus.text.toString()
                ExtractionStatusPresentation.Kind.ALARM -> alarmStatus.text.toString()
                ExtractionStatusPresentation.Kind.MACHINE_SAFETY -> attention.orEmpty()
                ExtractionStatusPresentation.Kind.MANUAL_SAFETY -> owner?.manualSafetyMessage.orEmpty()
                ExtractionStatusPresentation.Kind.WRITE -> ""
                ExtractionStatusPresentation.Kind.NOTIFICATION -> notificationStatus.text.toString()
                ExtractionStatusPresentation.Kind.MACHINE_DATA -> if (coffeeDisconnectedIdle) {
                    getString(R.string.extraction_notice_detail_machine_disconnected)
                } else {
                    getString(R.string.home_coffee_status,DeviceStatusText.label(host,snapshot.coffeeState),"") + " · " + getString(R.string.live_chart_no_data)
                }
                ExtractionStatusPresentation.Kind.SCALE_DATA -> if (!active && snapshot.scaleState != DeviceState.READY) {
                    getString(R.string.extraction_notice_detail_scale_disconnected)
                } else {
                    getString(R.string.extraction_stop_scale)
                }
            }
            StatusNotice(signal,detail)
        }.filter { it.detail.isNotBlank() }.distinctBy { it.detail }
        presentStatusNotices(notices)
        val dockAvailable = visible && !active && !outcomeUnknown && owner?.scalePreflight != true
        extractionWorkspace.presetDockRequested = recipeDock.present(dockAvailable, item?.id, presetSlot)
        listOf(readiness,preparationStatus,notificationStatus,alarmStatus).forEach { it.visibility=View.GONE }
        val feedback = if (visible && owner?.running == true) {
            statusTransitions.observe(cupState, notices.map { it.signal }, cupOwner?.stopReason)
        } else {
            ExtractionStatusPresentation.Transitions.Feedback(false, false)
        }
        if (visible && feedback.announceCritical) chartToolsButton.announceForAccessibility(statusSummary())
        val completionCardShowingOrPending = feedbackUi.isShowing ||
            ((application as MobileApplication).feedbackPreferences.enabled && owner?.brewFeedbackResult != null)
        if (visible && feedback.completed && !completionCardShowingOrPending) {
            toast(getString(R.string.extraction_ended_guidance))
        }
        if (visible) feedback.preflightAbortReason?.let { reason ->
            showActionBlock(getString(ExtractionStopReasonPresentation.preflightAbortMessageRes(reason)))
        }
        syncToolsMenu()
    }

    private fun showActionBlock(message: String, fixLabel: String? = null, onFix: (() -> Unit)? = null) {
        if (!::actionBlockBanner.isInitialized) return
        actionBlockMessage.text = message
        actionBlockFixHandler = onFix
        if (!fixLabel.isNullOrBlank() && onFix != null) {
            actionBlockFixButton.text = fixLabel
            actionBlockFixButton.visibility = View.VISIBLE
        } else {
            actionBlockFixButton.visibility = View.GONE
        }
        actionBlockBanner.visibility = View.VISIBLE
    }

    private fun clearActionBlock() {
        if (!::actionBlockBanner.isInitialized) return
        actionBlockFixHandler = null
        actionBlockBanner.visibility = View.GONE
    }
    private fun observedAxisSeed(
        traceId: String,
        recipe: ShotRecipeSnapshot?,
        curve: CurveLibraryItem?,
        library: CurveLibrary,
        scaleAvailable: Boolean,
    ): Map<ChartMetric, ChartRange> {
        val source = traceId to recipe
        if (source == axisSeedTrace) return axisSeedRanges
        // Only immutable factory data or the matching captured draft may seed this cup.
        // The next selection must not reproject the retained trace on different axes.
        val knownSequence = curve?.sequenceDocument?.takeIf { seq ->
            seq.isPreset || recipe?.draftFingerprint?.let { fingerprint ->
                runCatching { CurveSequenceDocument.fingerprint(seq) }.getOrNull() == fingerprint
            } == true
        }
        val knownCurve = curve?.takeIf {
            it.factoryCurve != null || it.customDocument?.let { draft ->
                recipe?.draftFingerprint?.let { fingerprint ->
                    runCatching { CustomCurveFingerprint.of(draft) }.getOrNull() == fingerprint
                }
            } == true
        }
        val usedScale = recipe?.let { it.targetHundredthsGram > 0 } ?: scaleAvailable
        val observedProfile = knownCurve?.let { library.resolve(it.id, usedScale) }
        axisSeedRanges = when {
            knownSequence != null -> ChartAxisSeed.fromSequence(knownSequence, usedScale)
            observedProfile != null -> ChartAxisSeed.from(observedProfile)
            else -> recipe?.let { ChartAxisSeed.ranges(null, it.targetHundredthsGram, it.temperatureC) }.orEmpty()
        }
        axisSeedTrace = source
        return axisSeedRanges
    }

    private fun statusMenuTitle() = getString(R.string.home_live_status) + " (" + statusNotices.size + ")"
    private fun statusSummary() = if(statusNotices.isEmpty()) getString(R.string.task_tools) else
        getString(R.string.task_tools) + " · " + statusMenuTitle() + " · " + statusNotices.first().detail.lineSequence().first()
    private fun statusDetails() = if(statusNotices.size == 1) statusNotices.single().detail
        else if(statusNotices.isEmpty()) alarmStatus.text.toString() else statusNotices.mapIndexed { i,notice -> "${i+1}. ${notice.detail}" }.joinToString("\n\n")
    private fun presentStatusNotices(notices: List<StatusNotice>) {
        val nextBadge = ExtractionStatusPresentation.badgeFor(notices.map { it.signal })
        val nextToolDot = ExtractionIslandPolicy.toolsBadgeDot(notices.map { it.signal }, currentIslandItems)
        val badgeChanged = lastToolBadgeDot != nextToolDot
        lastToolBadgeDot = nextToolDot
        statusNotices=notices
        val summary=statusSummary()
        if(chartToolsButton.contentDescription?.toString()!=summary) chartToolsButton.contentDescription=summary
        if(badgeChanged) chartToolsButton.invalidate()
        toolsPanel?.updateStatus(nextBadge, buildNoticeCards(notices), statusMenuTitle())
            ?: statusMenuButton?.let { if(it.text.toString()!=statusMenuTitle()) it.text=statusMenuTitle() }
        statusDetailsText?.let { if(it.text.toString()!=statusDetails()) it.text=statusDetails() }
    }
    private fun showStatusDetails() {
        val text=TextView(host).apply {
            tag="product/extraction/status-details"
            style.apply(this,TaskProductVisualStyle.auxiliary)
            setPadding(dp(8),dp(8),dp(8),dp(8)); this.text=statusDetails()
        }
        statusDetailsText=text
        val dialog=AppDialog.show(host,getString(R.string.home_live_status),text,AppDialog.Action(getString(android.R.string.ok)) {},null)
        statusDetailsDialog=dialog
        dialog.setOnDismissListener { if(statusDetailsText===text) statusDetailsText=null; if(statusDetailsDialog===dialog) statusDetailsDialog=null }
    }
    private fun showRecipeSheet() {
        val overlay = latestStageOverlay ?: return
        if (overlay.mode == LiveChartStageOverlay.Mode.NONE) return
        if (recipeSheetDialog?.isShowing == true) {
            recipeSheetView?.present(overlay)
            return
        }
        val body = LiveRecipeSheetView(host, visual).apply { present(overlay) }
        recipeSheetView = body
        val title = overlay.curveName.takeIf { it.isNotBlank() } ?: getString(R.string.live_recipe_sheet_title)
        val dialog = AppDialog.show(
            host,
            title,
            body,
            AppDialog.Action(getString(R.string.live_recipe_sheet_close)) {},
            null,
        )
        recipeSheetDialog = dialog
        dialog.setOnDismissListener {
            if (recipeSheetView === body) recipeSheetView = null
            if (recipeSheetDialog === dialog) recipeSheetDialog = null
        }
    }
    private fun TextView.show(value: String) {
        val group = readoutGroups[this]
        if (group != null) {
            // Source formatting and eligibility are still the original render() result.
            val match = Regex("[+-]?[0-9]+(?:\\.[0-9]+)?|—").find(value)
            val number = match?.value ?: "—"
            val suffix = when (this) {
                elapsedValue -> if (match == null || value == "—") null else "s"
                weightValue -> if (value.endsWith(" g")) "g" else if (value.endsWith(" ml")) "ml" else null
                pressureValue -> "bar"
                waterValue -> "ml"
                temperatureValue -> "°C"
                else -> null
            }
            group.present(number, suffix); contentDescription = value
        } else if (text.toString() != value) text = value
    }
    internal fun applyReferenceShot(shotId: String) {
        pendingReferenceShotId = shotId
        if (view != null) {
            val activeCurve = referenceCurveId
            if (activeCurve != null) {
                pendingReferenceShotId = null
                loadReference(shotId, activeCurve, allowAnyCurve = true)
            } else {
                render()
            }
        }
    }

    private fun referenceEntryLabel(app: MobileApplication, entry: BrewJournal.Entry, includeCurveName: Boolean): String {
        val shot = entry.observation
        val notes = entry.notes
        val header = if (includeCurveName) {
            val title = historyShotTitle(host, app, shot.historySummary())
            "$title · ${host.journalDate(shot.startedAtMs)}"
        } else {
            host.journalDate(shot.startedAtMs)
        }
        val beanPart = notes.beanName?.takeIf { it.isNotBlank() }?.let { raw ->
            val resolved = app.beanDisplayNameFor(notes.beanId, raw)
            notes.doseMg?.let { "$resolved ${BeanQuantity.formatGrams(it)}g" } ?: resolved
        }
        val tastePart = notes.taste.takeIf { it.isNotBlank() }?.take(28)
        val details = listOfNotNull(host.historyCupReadings(shot), beanPart, tastePart).joinToString(" · ")
        return "$header\n$details"
    }

    private fun chooseReference(allCurves: Boolean = false) {
        val curveId = referenceCurveId ?: return
        val app = application as MobileApplication
        val ended = app.journalResult.getOrNull()?.entries().orEmpty().filter { it.observation.status == "ENDED" }
        val records = if (allCurves) ended.take(30) else ended.filter { it.observation.curveId == curveId }.take(20)
        val hasOtherCurves = !allCurves && ended.any { it.observation.curveId != curveId }
        val labels = mutableListOf(getString(R.string.reference_off))
        labels += records.map { referenceEntryLabel(app, it, includeCurveName = allCurves) }
        if (hasOtherCurves) labels += getString(R.string.reference_show_all_curves)
        AlertDialog.Builder(host)
            .setTitle(if (allCurves) R.string.reference_all_curves_title else R.string.reference_choose)
            .setAdapter(visual.choiceAdapter(host, labels)) { _, index ->
                if (hasOtherCurves && index == labels.lastIndex) {
                    chooseReference(allCurves = true)
                    return@setAdapter
                }
                render()
                if (referenceCurveId == curveId) {
                    loadReference(
                        if (index == 0) null else records[index - 1].observation.id,
                        curveId,
                        allowAnyCurve = allCurves,
                    )
                }
            }
            .setNegativeButton(R.string.machine_settings_cancel, null).let(::showTransient)
    }
    private fun loadReference(id: String?, curveId: String?, allowAnyCurve: Boolean = false) {
        if (curveId != referenceCurveId) return
        val app = application as MobileApplication
        val record = id?.let { app.journalResult.getOrNull()?.find(it) }
            ?.takeIf { (allowAnyCurve || it.observation.curveId == curveId) && it.observation.status == "ENDED" }
        val timeline = record?.let { runCatching { ExtractionReference.align(app.samples.load(it.observation.id)) }.getOrNull() }
        val available = timeline?.points?.isNotEmpty() == true
        referenceId = if (available) id else null
        referenceStartedAtMs = if (available) requireNotNull(record).observation.startedAtMs else null
        referenceAllowAnyCurve = available && allowAnyCurve
        chart.reference = if (available) requireNotNull(timeline).points else emptyList()
        val source = if (available) {
            val rec = requireNotNull(record)
            val suffix = if (rec.observation.curveId != curveId) " · ${historyShotTitle(host, app, rec.observation.historySummary())}" else ""
            getString(R.string.reference_source, host.journalDate(rec.observation.startedAtMs), suffix).trim()
        } else null
        referenceStatus.show(if (source != null) source
            else getString(if (id == null) R.string.reference_off else R.string.reference_unavailable))
        chart.referenceLabel = source
        if (::compareButton.isInitialized) {
            compareButton.present(
                enabled = referenceCurveId != null,
                active = referenceId != null,
                shortReferenceName = referenceStartedAtMs?.let { ExtractionComparePresentation.formatShortReferenceTime(it) }
                    ?: ExtractionComparePresentation.extractShortLabel(source),
                compact = compactControlsActive,
            )
        }
    }

    private fun verifyUnknownWriteFromIsland(@Suppress("UNUSED_PARAMETER") isPreheatRecovery: Boolean) {
        if (taskHost.observeOnly) return
        val active = service
        if (active?.dismissUnconfirmedWriteReminder() == true) {
            lastPreheatRecoveryFeedback = null
            render()
            return
        }
        val main = host as? MainActivity
        if (main != null) {
            main.openDeviceHub(DeviceHubSection.COFFEE, openDetailOnPhone = true)
        } else {
            showTools()
        }
    }

    private fun confirmUnconfirmedDoseInPlace() {
        if (taskHost.observeOnly) return
        val app = application as MobileApplication
        val preparation = app.beanPreparationResult.getOrNull()
        val inventory = app.beanInventoryResult.getOrNull()
        val confirmed = if (preparation != null && inventory != null) {
            runCatching { preparation.confirm(inventory) }.isSuccess
        } else {
            false
        }
        if (confirmed) {
            render()
        } else {
            toast(getString(R.string.island_dose_confirm_failed))
            startActivity(Intent(host, BeanPreparationActivity::class.java))
        }
    }
    private fun openPerShotTargetDialog() {
        val owner = service ?: return
        val item = selected() ?: return
        val adv = item.advancedProfile ?: return
        val defaultRaw = adv.finalTargetWeightHundredthsGram
        if (defaultRaw <= 0) return
        val minWeightHg = (adv.previousWeightExitBefore(adv.stages.lastIndex) + 50).coerceAtLeast(100)
        val defaultHg = defaultRaw.coerceAtLeast(minWeightHg)
        var currentHg = (owner.perShotTargetWeight(item.id) ?: defaultHg).coerceIn(minWeightHg, AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG)

        val container = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val valueView = TextView(host).apply {
            text = formatCompactGrams(currentHg)
            textSize = 26f
            typeface = TaskTypography.face(host, 700)
            setTextColor(visual.liveMetric(ChartMetric.YIELD))
            gravity = android.view.Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        val hintView = TextView(host).apply {
            text = getString(R.string.advanced_live_target_hint, formatCompactGrams(defaultHg), formatCompactGrams(minWeightHg))
            textSize = 12f
            setTextColor(style.muted)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }
        val stepperRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        fun stepButton(label: String, deltaHg: Int) = Button(host).apply {
            text = label
            style.button(this)
            minHeight = dp(48); minimumHeight = dp(48)
            minWidth = dp(56); minimumWidth = dp(56)
            setOnClickListener {
                currentHg = (currentHg + deltaHg).coerceIn(minWeightHg, 25000)
                valueView.text = formatCompactGrams(currentHg)
            }
        }
        stepperRow.addView(stepButton("-5g", -500), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        stepperRow.addView(stepButton("-1g", -100), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        stepperRow.addView(stepButton("+1g", 100), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        stepperRow.addView(stepButton("+5g", 500), LinearLayout.LayoutParams(-2, -2))
        container.addView(valueView, LinearLayout.LayoutParams(-1, -2))
        container.addView(hintView, LinearLayout.LayoutParams(-1, -2))
        container.addView(stepperRow, LinearLayout.LayoutParams(-1, -2))

        AlertDialog.Builder(host)
            .setTitle(getString(R.string.advanced_live_target_dialog_title))
            .setView(container)
            .setPositiveButton(getString(R.string.advanced_live_target_apply)) { _, _ ->
                owner.setPerShotTargetWeight(item.id, if (currentHg == defaultHg) null else currentHg)
                render()
            }
            .setNeutralButton(getString(R.string.advanced_live_target_reset)) { _, _ ->
                owner.setPerShotTargetWeight(item.id, null)
                render()
            }
            .setNegativeButton(getString(R.string.machine_settings_cancel), null)
            .let(::showTransient)
    }

    private fun formatCompactGrams(hundredthsGram: Int): String =
        if (hundredthsGram % 100 == 0) "${hundredthsGram / 100}g"
        else String.format(Locale.ROOT, "%.1fg", hundredthsGram / 100.0)

    private fun shotLabel(state: ExtractionState) = getString(ExtractionStartObservationPresentation.stateLabel(state))
    private fun stopLabel(reason: String) = getString(ExtractionStopReasonPresentation.labelRes(reason))
    private fun number(value: Int): String = String.format(Locale.ROOT, "%.2f", value / 100.0)
    private fun toast(value: String) = Toast.makeText(host, value, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private companion object { const val NOTIFICATIONS = 31 }
    private fun text(parent: LinearLayout, value: String, size: Int, bold: Boolean = false): TextView = TextView(host).apply {
        text = value; textSize = size.toFloat(); setTextColor(getColor(R.color.mobile_text))
        setPadding(0, dp(6), 0, dp(6)); if (bold) typeface = TaskTypography.face(context, 700); parent.addView(this)
    }
    private fun card(parent: LinearLayout) = HoyiUi.card(host, parent).apply {
        if (compactChrome) {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }
    }
    private fun button(parent: LinearLayout, value: String, action: () -> Unit) =
        HoyiUi.button(host, parent, value, action = action)
}
