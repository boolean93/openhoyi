package io.openhoyi.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.DeviceState

/**
 * v3 minimalist Settings-top entry card for "设备与联动" (Devices & Links).
 *
 * Visual structure:
 * - Single-layer surface card (`surface` + `1dp border`, zero nested rounded inner boxes)
 * - Quiet header: section title + lightweight text action "管理全部 ›" (no summary sentence, no primary CTA)
 * - Optional extraction-active amber protection banner (only while brewing)
 * - 4-column hairline-divided strip (2×2 cross-hairline grid on narrow widths) showing incremental info only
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
        var dotColor: Int = Int.MIN_VALUE,
    )

    private lateinit var extractionBanner: TextView
    private lateinit var tileGrid: DeviceOverviewStripGrid
    private lateinit var coffeeTile: TileViews
    private lateinit var scaleTile: TileViews
    private lateinit var printerTile: TileViews
    private lateinit var lanTile: TileViews
    private var currentPrinterTarget: DeviceHubSection = DeviceHubSection.LABEL_PRINTER
    private var currentLanTarget: DeviceHubSection = DeviceHubSection.BEANSHELF

    fun attach(parent: LinearLayout, sectionHeading: View) {
        val card = style.column("settings/devices/overview-card").apply {
            setPadding(0, 0, 0, 0)
            background = style.shape(style.surface, outline = true, radius = 16)
            markSettingsGroupMaterial(style)
        }
        style.add(parent, card)

        // Move the section heading inside the card header so there is no duplicate title
        // while preserving the existing `settings/heading/devices` tag and accessibility heading.
        (sectionHeading.parent as? ViewGroup)?.removeView(sectionHeading)
        if (sectionHeading is TextView) {
            style.apply(sectionHeading, TaskProductVisualStyle.Type(17, 700, 24))
            sectionHeading.setPadding(0, 0, 0, 0)
        }
        val enterButton = style.button(Button(activity), outline = false).apply {
            tag = "settings/devices/hub-enter"
            text = activity.getString(R.string.device_hub_manage_all)
            asTaskTextAction()
            setTextColor(style.muted)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setPadding(style.dp(8), style.dp(4), style.dp(2), style.dp(4))
            HomeVisualIcon.buttonIcon(this, "chevron", atEnd = true, iconSizeDp = 15, gapDp = 3)
            setOnClickListener { openHub(DeviceHubSection.COFFEE, false) }
        }
        val headerRow = style.row("settings/devices/hub-header").apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(16), style.dp(4), style.dp(12), style.dp(4))
            addView(sectionHeading, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            addView(enterButton, LinearLayout.LayoutParams(-2, -2))
        }
        card.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

        extractionBanner = style.text(
            activity.getString(R.string.device_hub_extraction_overview_lock),
            TaskProductVisualStyle.auxiliary,
            "settings/devices/extraction-banner",
        ).apply {
            setTextColor(warning.warningInk)
            background = GradientDrawable().apply {
                setColor(warning.warningSurface)
                cornerRadius = style.dp(10).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), warning.warningBorder)
            }
            keepOwnBackdropTreatment()
            setPadding(style.dp(12), style.dp(7), style.dp(12), style.dp(7))
            visibility = View.GONE
        }
        card.addView(
            extractionBanner,
            LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = style.dp(14)
                marginEnd = style.dp(14)
                bottomMargin = style.dp(10)
            },
        )

        card.addView(
            View(activity).apply {
                setBackgroundColor(style.border)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(-1, style.dp(1).coerceAtLeast(1)),
        )

        tileGrid = DeviceOverviewStripGrid(
            context = activity,
            fourColumnMinWidthPx = style.dp(560),
            dividerColor = style.border,
            dividerWidthPx = style.dp(1).coerceAtLeast(1),
        ).apply {
            tag = "settings/devices/hub-tiles"
        }
        coffeeTile = buildTile("coffee", R.drawable.ic_device_espresso_machine, activity.getString(R.string.home_coffee)) {
            openHub(DeviceHubSection.COFFEE, true)
        }
        scaleTile = buildTile("scale", R.drawable.ic_device_coffee_scale, activity.getString(R.string.scale_title)) {
            openHub(DeviceHubSection.SCALE, true)
        }
        printerTile = buildTile("printer", R.drawable.ic_device_label_printer, activity.getString(R.string.device_hub_tile_printer)) {
            openHub(currentPrinterTarget, true)
        }
        lanTile = buildTile("lan", R.drawable.ic_device_bean_sync, activity.getString(R.string.device_hub_tile_lan)) {
            openHub(currentLanTarget, true)
        }
        listOf(coffeeTile, scaleTile, printerTile, lanTile).forEach { tileGrid.addView(it.container) }
        card.addView(tileGrid, LinearLayout.LayoutParams(-1, -2))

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
        if (::tileGrid.isInitialized) {
            tileGrid.setDividerColor(if (photo) wallpaperTint(style.border, 150) else style.border)
        }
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

    private fun buildTile(key: String, iconRes: Int, label: String, onClick: () -> Unit): TileViews {
        val container = style.column("settings/devices/tile/$key").apply {
            minimumHeight = style.dp(60)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(14), style.dp(11), style.dp(12), style.dp(11))
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply { setColor(Color.WHITE) },
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val labelRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = ImageView(activity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(style.ink)
            alpha = 0.85f
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val title = style.text(
            label,
            TaskProductVisualStyle.Type(13, 500, 18),
            "settings/devices/tile/$key/title",
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        labelRow.addView(icon, LinearLayout.LayoutParams(style.dp(18), style.dp(18)).apply { marginEnd = style.dp(6) })
        labelRow.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(labelRow, LinearLayout.LayoutParams(-1, -2))

        val statusRow = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val status = style.text(
            "",
            TaskProductVisualStyle.Type(13, 550, 19),
            "settings/devices/tile/$key/status",
        ).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusRow.addView(dot, LinearLayout.LayoutParams(style.dp(6), style.dp(6)).apply { marginEnd = style.dp(6) })
        statusRow.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(statusRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(4) })

        return TileViews(container, dot, title, status)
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

    private fun setStatusColor(tile: TileViews, color: Int) {
        if (tile.status.currentTextColor != color) tile.status.setTextColor(color)
    }

    private fun readShotPrintOptions(): ShotPrintOptions {
        val raw = activity.getSharedPreferences("shot_print_preferences", Context.MODE_PRIVATE)
        return ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = raw.getString(key, null)
            override fun write(values: Map<String, String?>): Boolean = false
        }).current()
    }

    private fun renderAll() {
        if (!::coffeeTile.isInitialized) return
        val service = latestService
        val snapshot = service?.snapshot
        val extractionActive = app.activeExtractionUnsettledProvider() ||
            service?.let { it.manualShotActive || ShotGate.active(it.shotState) } == true
        val coffeeState = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        val scaleState = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val scaleBattery = if (scaleState == DeviceState.READY) {
            service?.settingsScaleBatteryAt(MobileMonotonicClock.elapsedRealtime())
        } else null
        val devicePrefs = activity.getSharedPreferences("devices", Context.MODE_PRIVATE)
        val scaleProtoId = devicePrefs.getString("scaleProtocol", null)
        val scaleModel = DeviceHubRouting.scaleProtocolDisplayName(scaleProtoId)
            ?: activity.getString(R.string.device_hub_scale_default_model)

        val labelSettings = app.labelPrinters.preferences.current()
        val receiptOptions = readShotPrintOptions()
        val bs = latestBeanShelf
        val mcp = latestOpenMcp

        val summary = DeviceHubSummaryCalculator.compute(
            DeviceHubSummaryInput(
                coffeeState = coffeeState,
                scaleState = scaleState,
                scaleBatteryPercent = scaleBattery,
                scaleModelLabel = scaleModel,
                labelBound = labelSettings.isBound,
                labelDisplayName = labelSettings.boundModelHint ?: labelSettings.boundName,
                labelConnected = latestLabel.isConnected,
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
            ),
        )
        currentLanTarget = summary.lanAttentionTarget

        val bannerVis = if (extractionActive) View.VISIBLE else View.GONE
        if (extractionBanner.visibility != bannerVis) extractionBanner.visibility = bannerVis

        val okColor = activity.getColor(R.color.mobile_success)
        val warnColor = ScaleStudioChrome.toneColor(style, ScaleStatusTone.CAUTION)
        val mutedDot = wallpaperTint(style.muted, 150)
        val dangerColor = activity.getColor(R.color.mobile_danger)

        // 1. Coffee tile: connected/asleep/disconnected aligned with TaskShellDeviceStatus
        val displayCoffeeIdle = LiveTelemetry.machineDisplay(
            snapshot?.coffee,
            coffeeState,
            snapshot?.coffeeAt,
            MobileMonotonicClock.elapsedRealtime(),
        ) as? IdleTelemetry
        val coffeeDisplay = DeviceHubV3Policy.coffeeDisplayState(
            coffeeState = coffeeState,
            sleepNowState = service?.sleepNowState,
            freshSleepRaw = displayCoffeeIdle?.sleepStateRaw,
            lastSleepRaw = (snapshot?.coffee as? IdleTelemetry)?.sleepStateRaw,
        )
        val coffeeConnecting = TaskShellDeviceStatus.connecting(coffeeState)
        setDotColor(coffeeTile, when (coffeeDisplay) {
            DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> okColor
            DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> mutedDot
            DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> warnColor
            DeviceHubV3Policy.CoffeeDisplayState.NOT_READY -> when {
                coffeeState == DeviceState.FAILED || coffeeState == DeviceState.UNSUPPORTED -> dangerColor
                coffeeConnecting -> warnColor
                else -> mutedDot
            }
        })
        val coffeeLabel = when (coffeeDisplay) {
            DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> activity.getString(R.string.device_hub_status_connected)
            DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> activity.getString(R.string.task_shell_machine_asleep)
            DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> activity.getString(R.string.sleep_entering)
            DeviceHubV3Policy.CoffeeDisplayState.NOT_READY ->
                if (coffeeState == DeviceState.DISCONNECTED) activity.getString(R.string.device_hub_status_disconnected)
                else DeviceStatusText.coffeeLabel(activity, coffeeState, snapshot?.coffeeFailure)
        }
        updateText(coffeeTile.status, coffeeLabel)
        setStatusColor(coffeeTile, when (coffeeDisplay) {
            DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> style.ink
            DeviceHubV3Policy.CoffeeDisplayState.ASLEEP,
            DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> style.muted
            DeviceHubV3Policy.CoffeeDisplayState.NOT_READY -> when {
                coffeeState == DeviceState.FAILED || coffeeState == DeviceState.UNSUPPORTED -> dangerColor
                else -> style.muted
            }
        })

        // 2. Scale tile: model name (e.g. Bookoo) when connected / 未连接
        val scaleReady = scaleState == DeviceState.READY
        val scaleConnecting = TaskShellDeviceStatus.connecting(scaleState)
        setDotColor(scaleTile, when {
            scaleReady -> if (summary.scaleLowBattery) dangerColor else okColor
            scaleConnecting -> warnColor
            else -> mutedDot
        })
        val scaleLabel = when {
            scaleReady && summary.scaleLowBattery && scaleBattery != null -> "$scaleModel · $scaleBattery%"
            scaleReady -> scaleModel
            scaleState == DeviceState.DISCONNECTED -> activity.getString(R.string.device_hub_status_disconnected)
            else -> DeviceStatusText.scaleConnectionLabel(activity, scaleState, snapshot?.scaleNonGramUnit)
        }
        updateText(scaleTile.status, scaleLabel)
        setStatusColor(scaleTile, when {
            scaleReady && summary.scaleLowBattery -> dangerColor
            scaleReady -> style.ink
            else -> style.muted
        })

        // 3. Printer tile: localized model (e.g. 凝优 P50S / 硕方 T50 Pro) / 未绑定 / amber 暂锁
        currentPrinterTarget = DeviceHubPrinterTilePolicy.targetSection(
            labelBound = labelSettings.isBound,
            receiptBound = !receiptOptions.printerName.isNullOrBlank() || !receiptOptions.printerAddress.isNullOrBlank(),
        )
        val boundPrinterName = if (labelSettings.isBound) {
            LabelPrinterPresentation.displayModelName(
                context = activity,
                family = labelSettings.resolvedFamily,
                rawModelHint = labelSettings.boundModelHint,
                rawDeviceName = labelSettings.boundName,
            )
        } else null
            ?: receiptOptions.printerName?.takeIf(String::isNotBlank)
        setDotColor(printerTile, when {
            extractionActive -> warnColor
            latestLabel.isConnected -> okColor
            else -> mutedDot
        })
        if (extractionActive) {
            updateText(printerTile.status, activity.getString(R.string.device_hub_status_locked))
            setStatusColor(printerTile, warning.warningInk)
        } else if (boundPrinterName != null) {
            updateText(printerTile.status, boundPrinterName)
            setStatusColor(printerTile, style.ink)
        } else {
            updateText(printerTile.status, activity.getString(R.string.device_hub_status_unbound))
            setStatusColor(printerTile, style.muted)
        }

        // 4. LAN Links tile: 未开启 / 运行中 / amber attention count
        setDotColor(lanTile, when {
            summary.pendingProposalCount > 0 || summary.pendingPairCount > 0 -> warnColor
            summary.lanRunningCount > 0 -> okColor
            else -> mutedDot
        })
        when {
            summary.pendingProposalCount > 0 -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_tile_lan_proposals, summary.pendingProposalCount))
                setStatusColor(lanTile, warning.warningInk)
            }
            summary.pendingPairCount > 0 -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_tile_lan_pending, summary.pendingPairCount))
                setStatusColor(lanTile, warning.warningInk)
            }
            summary.lanRunningCount > 0 -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_status_running))
                setStatusColor(lanTile, style.ink)
            }
            else -> {
                updateText(lanTile.status, activity.getString(R.string.device_hub_status_off))
                setStatusColor(lanTile, style.muted)
            }
        }
    }
}

/**
 * 4-column hairline-divided strip on wide layouts (`>= 560dp`), 2×2 cross-hairline grid on narrow layouts.
 * Draws crisp `1dp` dividers directly so cells remain flush on the single-layer parent card without nested boxes.
 */
internal class DeviceOverviewStripGrid(
    context: Context,
    private val fourColumnMinWidthPx: Int,
    dividerColor: Int,
    private val dividerWidthPx: Int,
) : ViewGroup(context) {
    private var columns = 2
    private val rowHeights = mutableListOf<Int>()
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dividerColor
        style = Paint.Style.FILL
    }

    init {
        setWillNotDraw(false)
    }

    fun setDividerColor(color: Int) {
        if (dividerPaint.color == color) return
        dividerPaint.color = color
        invalidate()
    }

    override fun generateDefaultLayoutParams() = LayoutParams(-1, -2)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val usable = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        columns = if (usable >= fourColumnMinWidthPx) 4 else 2
        val totalDividersW = dividerWidthPx * (columns - 1)
        val tileWidth = ((usable - totalDividersW).coerceAtLeast(0)) / columns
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
            if (rowIdx > 0) totalHeight += dividerWidthPx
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
                x += child.measuredWidth + dividerWidthPx
            }
            y += rowHeights.getOrElse(rowIdx) { 0 } + dividerWidthPx
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val visible = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
        if (visible.isEmpty()) return
        val rows = visible.chunked(columns)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var y = paddingTop
        rows.forEachIndexed { rowIdx, row ->
            val rowH = rowHeights.getOrElse(rowIdx) { 0 }
            // Vertical hairlines between columns in this row
            var x = 0
            for (colIdx in 0 until row.size - 1) {
                x += row[colIdx].measuredWidth
                val divLeft = if (rtl) width - paddingRight - x - dividerWidthPx else paddingLeft + x
                canvas.drawRect(
                    divLeft.toFloat(),
                    y.toFloat(),
                    (divLeft + dividerWidthPx).toFloat(),
                    (y + rowH).toFloat(),
                    dividerPaint,
                )
                x += dividerWidthPx
            }
            y += rowH
            // Horizontal hairline between rows (2x2 mode)
            if (rowIdx < rows.lastIndex) {
                canvas.drawRect(
                    paddingLeft.toFloat(),
                    y.toFloat(),
                    (width - paddingRight).toFloat(),
                    (y + dividerWidthPx).toFloat(),
                    dividerPaint,
                )
                y += dividerWidthPx
            }
        }
    }
}
