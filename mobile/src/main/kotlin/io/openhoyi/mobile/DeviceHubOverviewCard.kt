package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.session.DeviceState

/**
 * Compact Settings-top entry card for the Device Management Center (~175dp target height).
 *
 * Replaces the old stacked devices/scale/scan/printer/sync/mcp sections with:
 * - Header title + real-time summary + primary "Manage" CTA
 * - Extraction-active amber protection banner (only while brewing)
 * - 4 real-time quick-entry tiles (4 columns on wide rail layout, 2x2 on compact widths)
 */
internal class DeviceHubOverviewCard(
    private val activity: MainActivity,
    private val visual: SettingsVisualStyle,
    private val openHub: (DeviceHubSection, Boolean) -> Unit,
) {
    private val style = visual.palette
    private val warning = ExtractionHistoryVisualStyle(activity)
    private val app = activity.application as MobileApplication

    private var latestService: MobileService? = null
    private var latestLabel: LabelPrinterSnapshot = app.labelPrinters.snapshot
    private var latestBeanShelf: BeanShelfSyncOwner.UiState? = null
    private var latestOpenMcp: OpenMcpOwner.UiState? = null
    private var unobserveLabel: (() -> Unit)? = null
    private var photoMode = false

    private val beanShelfObserverKey = "settings-hub-overview-bs-${System.identityHashCode(this)}"
    private val openMcpObserverKey = "settings-hub-overview-mcp-${System.identityHashCode(this)}"

    private data class TileViews(
        val container: LinearLayout,
        val dot: View,
        val title: TextView,
        val status: TextView,
        val subtitle: TextView,
        var dotColor: Int = Int.MIN_VALUE,
        var statusIsAmberPill: Boolean = false,
    )

    private lateinit var summaryText: TextView
    private lateinit var extractionBanner: TextView
    private lateinit var tileGrid: DeviceOverviewTileGrid
    private lateinit var coffeeTile: TileViews
    private lateinit var scaleTile: TileViews
    private lateinit var printerTile: TileViews
    private lateinit var lanTile: TileViews
    private var currentLanTarget: DeviceHubSection = DeviceHubSection.BEANSHELF

    fun attach(parent: LinearLayout, sectionHeading: View) {
        val card = style.column("settings/devices/overview-card").apply {
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
            background = style.shape(style.surface, outline = true, radius = 16)
            markSettingsGroupMaterial(style)
        }
        style.add(parent, card)

        // Move the section heading inside the card header so there is no duplicate title
        // while preserving the existing `settings/heading/devices` tag and accessibility heading.
        (sectionHeading.parent as? ViewGroup)?.removeView(sectionHeading)
        if (sectionHeading is TextView) {
            style.apply(sectionHeading, TaskProductVisualStyle.Type(20, 700, 28))
            sectionHeading.setPadding(0, 0, 0, 0)
        }
        summaryText = style.text(
            "",
            TaskProductVisualStyle.auxiliary,
            "settings/devices/hub-summary",
            secondary = true,
        ).apply {
            fontFeatureSettings = "tnum"
        }
        val titleColumn = style.column().apply {
            addView(sectionHeading, LinearLayout.LayoutParams(-1, -2))
            style.add(this, summaryText, 2)
        }
        val enterButton = style.button(Button(activity), primary = true).apply {
            tag = "settings/devices/hub-enter"
            text = activity.getString(R.string.device_hub_enter)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setPadding(style.dp(14), style.dp(6), style.dp(12), style.dp(6))
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 16, gapDp = 4)
            setOnClickListener { openHub(DeviceHubSection.COFFEE, false) }
        }
        val headerRow = visual.pair(titleColumn, enterButton, "settings/devices/hub-header", gapDp = 12)
        card.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

        extractionBanner = style.text(
            activity.getString(R.string.device_hub_extraction_overview_lock),
            TaskProductVisualStyle.auxiliary,
            "settings/devices/extraction-banner",
        ).apply {
            setTextColor(warning.warningInk)
            background = GradientDrawable().apply {
                setColor(warning.warningSurface)
                cornerRadius = style.dp(12).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
            }
            keepOwnBackdropTreatment()
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            visibility = View.GONE
        }
        style.add(card, extractionBanner, 10)

        tileGrid = DeviceOverviewTileGrid(activity, style.dp(8), style.dp(620)).apply {
            tag = "settings/devices/hub-tiles"
        }
        coffeeTile = buildTile("coffee", activity.getString(R.string.home_coffee)) {
            openHub(DeviceHubSection.COFFEE, true)
        }
        scaleTile = buildTile("scale", activity.getString(R.string.scale_title)) {
            openHub(DeviceHubSection.SCALE, true)
        }
        printerTile = buildTile("printer", activity.getString(R.string.device_hub_tile_printer)) {
            openHub(DeviceHubSection.LABEL_PRINTER, true)
        }
        lanTile = buildTile("lan", activity.getString(R.string.device_hub_tile_lan)) {
            openHub(currentLanTarget, true)
        }
        listOf(coffeeTile, scaleTile, printerTile, lanTile).forEach { tileGrid.addView(it.container) }
        card.addView(tileGrid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(12) })

        unobserveLabel?.invoke()
        unobserveLabel = app.labelPrinters.observe { snap ->
            latestLabel = snap
            renderAll()
        }
        app.beanShelfSync.observe(beanShelfObserverKey) { st ->
            latestBeanShelf = st
            renderAll()
        }
        app.openMcp.observe(openMcpObserverKey) { st ->
            latestOpenMcp = st
            renderAll()
        }
        renderAll()
    }

    fun setPhotoMode(photo: Boolean) {
        if (photoMode == photo) return
        photoMode = photo
        applyTileSurfaces()
    }

    fun render(service: MobileService?) {
        latestService = service
        renderAll()
    }

    fun close() {
        unobserveLabel?.invoke()
        unobserveLabel = null
        app.beanShelfSync.unobserve(beanShelfObserverKey)
        app.openMcp.unobserve(openMcpObserverKey)
        latestService = null
    }

    private fun buildTile(key: String, label: String, onClick: () -> Unit): TileViews {
        val container = style.column("settings/devices/tile/$key").apply {
            minimumHeight = style.dp(56)
            setPadding(style.dp(10), style.dp(9), style.dp(10), style.dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val topRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val title = style.text(label, TaskProductVisualStyle.Type(14, 550, 20), "settings/devices/tile/$key/title")
        val status = style.text("", TaskProductVisualStyle.Type(12, 500, 18), "settings/devices/tile/$key/status", secondary = true).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        topRow.addView(dot, LinearLayout.LayoutParams(style.dp(7), style.dp(7)).apply { marginEnd = style.dp(6) })
        topRow.addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(4) })
        topRow.addView(status, LinearLayout.LayoutParams(-2, -2))
        container.addView(topRow, LinearLayout.LayoutParams(-1, -2))

        val subtitle = style.text("", TaskProductVisualStyle.Type(12, 400, 18), "settings/devices/tile/$key/sub", secondary = true)
        style.add(container, subtitle, 3)

        val views = TileViews(container, dot, title, status, subtitle)
        applyTileSurface(views)
        return views
    }

    private fun applyTileSurfaces() {
        if (!::coffeeTile.isInitialized) return
        listOf(coffeeTile, scaleTile, printerTile, lanTile).forEach(::applyTileSurface)
    }

    private fun applyTileSurface(tile: TileViews) {
        val fill = if (photoMode) Color.TRANSPARENT else if (style.studio) style.page else style.surface
        tile.container.background = RippleDrawable(
            ColorStateList.valueOf(style.selected),
            style.shape(fill, outline = true, radius = 12),
            style.shape(Color.WHITE, radius = 12),
        )
    }

    private fun setDotColor(tile: TileViews, color: Int) {
        if (tile.dotColor == color) return
        tile.dotColor = color
        tile.dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun updateText(view: TextView, next: String) {
        if (view.text.toString() != next) view.text = next
    }

    private fun setStatusStyle(tile: TileViews, textColor: Int, amberPill: Boolean) {
        if (tile.status.currentTextColor != textColor) tile.status.setTextColor(textColor)
        if (tile.statusIsAmberPill != amberPill) {
            tile.statusIsAmberPill = amberPill
            if (amberPill) {
                tile.status.background = GradientDrawable().apply {
                    setColor(warning.warningSurface)
                    cornerRadius = style.dp(999).toFloat()
                    setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
                }
                tile.status.setPadding(style.dp(6), style.dp(1), style.dp(6), style.dp(1))
            } else {
                tile.status.background = null
                tile.status.setPadding(0, 0, 0, 0)
            }
        }
    }

    private fun readShotPrintOptions(): ShotPrintOptions {
        val raw = activity.getSharedPreferences("shot_print_preferences", Context.MODE_PRIVATE)
        return ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = raw.getString(key, null)
            override fun write(values: Map<String, String?>): Boolean = false
        }).current()
    }

    private fun renderAll() {
        if (!::summaryText.isInitialized) return
        val service = latestService
        val snapshot = service?.snapshot
        val extractionActive = app.activeExtractionUnsettledProvider() ||
            service?.let { it.manualShotActive || ShotGate.active(it.shotState) } == true
        val coffeeState = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        val scaleState = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val brewTemp = snapshot?.settings?.brewTemperatureC
            ?: (snapshot?.coffee as? io.openhoyi.protocol.IdleTelemetry)?.brewTemperatureHundredthsC?.div(100)
        val steamTemp = snapshot?.settings?.steamTemperatureC
            ?: (snapshot?.coffee as? io.openhoyi.protocol.IdleTelemetry)?.steamTemperatureHundredthsC?.div(100)
        val scaleBattery = if (scaleState == DeviceState.READY) {
            service?.settingsScaleBatteryAt(MobileMonotonicClock.elapsedRealtime())
        } else null
        val scalePrefs = activity.getSharedPreferences("scale_tool", Context.MODE_PRIVATE)
        val scaleOneDecimal = scalePrefs.getBoolean("one_decimal", false)
        val devicePrefs = activity.getSharedPreferences("devices", Context.MODE_PRIVATE)
        val scaleProtoId = devicePrefs.getString("scaleProtocol", null)
        val scaleModel = DeviceHubRouting.scaleProtocolDisplayName(scaleProtoId)
            ?: activity.getString(R.string.device_hub_tile_scale_default_model)

        val labelSettings = app.labelPrinters.preferences.current()
        val receiptOptions = readShotPrintOptions()
        val bs = latestBeanShelf
        val mcp = latestOpenMcp

        val input = DeviceHubSummaryInput(
            coffeeState = coffeeState,
            coffeeBrewTempC = brewTemp,
            coffeeSteamTempC = steamTemp,
            coffeeStandbyMinutes = snapshot?.settings?.standbyMinutes,
            scaleState = scaleState,
            scaleBatteryPercent = scaleBattery,
            scaleModelLabel = scaleModel,
            scaleOneDecimal = scaleOneDecimal,
            labelBound = labelSettings.isBound,
            labelDisplayName = labelSettings.boundModelHint ?: labelSettings.boundName,
            labelConnected = latestLabel.isConnected,
            labelDensityPreset = labelSettings.densityPreset,
            receiptBound = !receiptOptions.printerAddress.isNullOrBlank(),
            receiptPrinterName = receiptOptions.printerName,
            receiptPaper = receiptOptions.paper,
            beanShelfEnabled = bs?.enabled == true,
            beanShelfRunning = bs?.running == true,
            beanShelfPendingPairCount = bs?.pendingPairRequests?.size ?: 0,
            openMcpEnabled = mcp?.enabled == true,
            openMcpRunning = mcp?.running == true,
            openMcpPendingPairCount = mcp?.pendingPairRequests?.size ?: 0,
            openMcpPendingProposalCount = mcp?.pendingProposals?.size ?: 0,
            extractionActive = extractionActive,
        )
        val summary = DeviceHubSummaryCalculator.compute(input)
        currentLanTarget = summary.lanAttentionTarget

        updateText(
            summaryText,
            activity.getString(
                R.string.device_hub_summary_line,
                summary.coreBleOnlineCount,
                summary.configuredPrinterCount,
                summary.lanRunningCount,
            ),
        )
        val bannerVis = if (extractionActive) View.VISIBLE else View.GONE
        if (extractionBanner.visibility != bannerVis) extractionBanner.visibility = bannerVis

        val okColor = activity.getColor(R.color.mobile_success)
        val warnColor = ScaleStudioChrome.toneColor(style, ScaleStatusTone.CAUTION)
        val mutedDot = style.muted
        val dangerColor = activity.getColor(R.color.mobile_danger)

        // 1. Coffee tile
        val coffeeReady = coffeeState == DeviceState.READY
        val coffeeConnecting = TaskShellDeviceStatus.connecting(coffeeState)
        setDotColor(coffeeTile, when {
            coffeeReady -> okColor
            coffeeConnecting -> warnColor
            else -> mutedDot
        })
        val coffeeStatusLabel = when {
            coffeeReady && brewTemp != null -> "${brewTemp}°C"
            coffeeReady -> activity.getString(R.string.home_connected)
            else -> activity.getString(R.string.device_hub_tile_disconnected)
        }
        updateText(coffeeTile.status, coffeeStatusLabel)
        setStatusStyle(coffeeTile, if (coffeeReady) style.ink else style.muted, amberPill = false)
        val coffeeSub = if (coffeeReady || coffeeState == DeviceState.DISCONNECTED) {
            activity.getString(R.string.device_hub_tile_coffee_sub)
        } else {
            DeviceStatusText.coffeeLabel(activity, coffeeState, snapshot?.coffeeFailure)
        }
        updateText(coffeeTile.subtitle, coffeeSub)

        // 2. Scale tile
        val scaleReady = scaleState == DeviceState.READY
        val scaleConnecting = TaskShellDeviceStatus.connecting(scaleState)
        setDotColor(scaleTile, when {
            scaleReady -> if (summary.scaleLowBattery) dangerColor else okColor
            scaleConnecting -> warnColor
            else -> mutedDot
        })
        val scaleStatusLabel = when {
            scaleReady && scaleBattery != null -> "${scaleBattery}%"
            scaleReady -> activity.getString(R.string.home_connected)
            else -> activity.getString(R.string.device_hub_tile_disconnected)
        }
        updateText(scaleTile.status, scaleStatusLabel)
        setStatusStyle(
            scaleTile,
            when {
                scaleReady && summary.scaleLowBattery -> dangerColor
                scaleReady -> style.ink
                else -> style.muted
            },
            amberPill = false,
        )
        val precisionText = activity.getString(
            if (scaleOneDecimal) R.string.device_hub_tile_scale_precision_1 else R.string.device_hub_tile_scale_precision_2,
        )
        updateText(scaleTile.subtitle, activity.getString(R.string.device_hub_tile_scale_sub, scaleModel, precisionText))

        // 3. Printer tile (never red offline!)
        setDotColor(printerTile, when {
            extractionActive -> warnColor
            latestLabel.isConnected -> okColor
            else -> mutedDot
        })
        if (extractionActive) {
            updateText(printerTile.status, activity.getString(R.string.device_hub_tile_printer_locked))
            setStatusStyle(printerTile, warning.warningInk, amberPill = true)
        } else {
            updateText(printerTile.status, activity.getString(R.string.device_hub_tile_printer_on_demand))
            setStatusStyle(printerTile, style.muted, amberPill = false)
        }
        val labelName = (labelSettings.boundModelHint ?: labelSettings.boundName)
            ?.takeIf(String::isNotBlank)
            ?: activity.getString(R.string.device_hub_tile_printer_label_unbound)
        updateText(
            printerTile.subtitle,
            activity.getString(R.string.device_hub_tile_printer_sub, labelName, receiptOptions.paper.key),
        )

        // 4. LAN services tile
        setDotColor(lanTile, when {
            summary.pendingProposalCount > 0 || summary.pendingPairCount > 0 -> warnColor
            summary.lanRunningCount > 0 -> okColor
            else -> mutedDot
        })
        when {
            summary.pendingProposalCount > 0 -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_tile_lan_proposals, summary.pendingProposalCount))
                setStatusStyle(lanTile, warning.warningInk, amberPill = true)
            }
            summary.pendingPairCount > 0 -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_tile_lan_pending, summary.pendingPairCount))
                setStatusStyle(lanTile, warning.warningInk, amberPill = true)
            }
            summary.lanRunningCount > 0 -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_tile_lan_http))
                setStatusStyle(lanTile, style.ink, amberPill = false)
            }
            else -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_tile_lan_off))
                setStatusStyle(lanTile, style.muted, amberPill = false)
            }
        }
        updateText(lanTile.subtitle, activity.getString(R.string.device_hub_tile_lan_sub))
    }
}

/** 4-column grid on wide tablet settings panes, 2x2 grid on phones/narrow widths, equalizing row heights. */
internal class DeviceOverviewTileGrid(
    context: Context,
    private val gap: Int,
    private val fourColumnMinWidthPx: Int,
) : ViewGroup(context) {
    private var columns = 2
    private val rowHeights = mutableListOf<Int>()

    override fun generateDefaultLayoutParams() = LayoutParams(-1, -2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val usable = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        columns = if (usable >= fourColumnMinWidthPx) 4 else 2
        val tileWidth = ((usable - gap * (columns - 1)).coerceAtLeast(0)) / columns
        val widthSpec = MeasureSpec.makeMeasureSpec(tileWidth, MeasureSpec.EXACTLY)
        val freeHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
        rowHeights.clear()
        var totalHeight = 0
        val rows = visible.chunked(columns)
        rows.forEachIndexed { rowIdx, row ->
            var maxH = 0
            row.forEach { child ->
                child.measure(widthSpec, freeHeight)
                maxH = maxOf(maxH, child.measuredHeight)
            }
            val exactH = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY)
            row.forEach { child -> child.measure(widthSpec, exactH) }
            rowHeights += maxH
            totalHeight += maxH
            if (rowIdx > 0) totalHeight += gap
        }
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var y = paddingTop
        visible.chunked(columns).forEachIndexed { rowIdx, row ->
            var x = 0
            row.forEach { child ->
                val left = if (rtl) width - paddingRight - x - child.measuredWidth else paddingLeft + x
                child.layout(left, y, left + child.measuredWidth, y + child.measuredHeight)
                x += child.measuredWidth + gap
            }
            y += rowHeights.getOrElse(rowIdx) { 0 } + gap
        }
    }
}
