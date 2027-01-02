package io.openhoyi.mobile

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.DeviceConnectionGate
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState

/**
 * v3 minimalist "设备与联动" (Devices & Links) workbench.
 *
 * Layout:
 * - Always single-line top bar (back + title + compact scan pill + clean vector overflow icon)
 * - Tablet landscape (`usableWidthDp >= 800`): frameless 2-group left rail (280dp) + weight=1 right detail workspace
 * - Phone portrait (`usableWidthDp < 800`): L1 frameless list -> L2 detail drill-down
 * - Continuous unified translucent backdrop for top bar, left rail, and detail pane under photo wallpaper
 *
 * Connection architecture boundary (strictly preserved):
 * - Core BLE (`NativeDeviceHub` + `DeviceAutoConnectOwner`)
 * - On-demand peripherals (`LabelPrintManager` + `ShotPrintTransport`)
 * - Local LAN HTTP servers (`BeanShelfSyncOwner` + `OpenMcpOwner`)
 */
class DeviceHubActivity : ThemedActivity() {
    companion object {
        const val EXTRA_SECTION = "device_hub_section"
        const val EXTRA_OPEN_DETAIL = "device_hub_open_detail"
        private const val STATE_SECTION = "state_section"
        private const val STATE_PHONE_DETAIL = "state_phone_detail"

        internal fun intent(
            context: Context,
            section: DeviceHubSection = DeviceHubSection.COFFEE,
            openDetailOnPhone: Boolean = false,
        ): Intent = Intent(context, DeviceHubActivity::class.java)
            .putExtra(EXTRA_SECTION, section.key)
            .putExtra(EXTRA_OPEN_DETAIL, openDetailOnPhone)
    }

    private val app: MobileApplication get() = application as MobileApplication
    private lateinit var visual: SettingsVisualStyle
    private lateinit var style: TaskProductVisualStyle
    private lateinit var warning: ExtractionHistoryVisualStyle

    private var selectedSection: DeviceHubSection = DeviceHubSection.COFFEE
    private var phoneShowingDetail: Boolean = false
    private var splitMode: Boolean = false
    private var photoMode: Boolean = false

    private val transientDialogs = mutableListOf<AlertDialog>()
    private var activeScanDialog: DeviceHubBleScanDialog? = null
    private var pendingBtConnectAction: (() -> Unit)? = null
    private var scanAfterBind = false
    private var scanOwnerAfterBind: Any? = null
    private var reconnectCoffeeAfterBind = false
    private var service: MobileService? = null
    internal val currentService: MobileService? get() = service

    private val handler = Handler(Looper.getMainLooper())
    private val refreshTick = object : Runnable {
        override fun run() {
            refreshAll()
            handler.postDelayed(this, 500L)
        }
    }

    private lateinit var topBar: LinearLayout
    private lateinit var headerTitle: TextView
    private lateinit var preheatChip: StudioPreheatChipView
    private lateinit var topScanBtn: Button
    private lateinit var workspace: DeviceHubResponsiveLayout

    private data class MasterRowViews(
        val section: DeviceHubSection,
        val container: LinearLayout,
        val iconFrame: FrameLayout,
        val iconView: ImageView,
        val status: DeviceHubChrome.StatusIndicator,
        val meta: TextView,
    )

    private val masterRows = linkedMapOf<DeviceHubSection, MasterRowViews>()
    private val detailContainers = linkedMapOf<DeviceHubSection, LinearLayout>()

    private lateinit var coffeePane: CoffeeDetailPane
    private lateinit var scalePane: ScaleDetailPane
    private lateinit var labelPane: LabelPrinterDetailPane
    private lateinit var receiptPane: ReceiptPrinterDetailPane
    private var beanShelfHandle: BeanShelfSyncSettingsHandle? = null
    private var openMcpHandle: OpenMcpSettingsHandle? = null

    private var latestLabelSnap: LabelPrinterSnapshot? = null
    private var latestBeanShelfState: BeanShelfSyncOwner.UiState? = null
    private var latestOpenMcpState: OpenMcpOwner.UiState? = null
    private var unobserveLabel: (() -> Unit)? = null
    private val beanShelfMasterKey = "device-hub-master-bs-${System.identityHashCode(this)}"
    private val openMcpMasterKey = "device-hub-master-mcp-${System.identityHashCode(this)}"

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as MobileService.LocalBinder).service
            if (scanAfterBind && service?.running == true) {
                val owner = scanOwnerAfterBind
                scanAfterBind = false
                scanOwnerAfterBind = null
                service?.scan(owner)
            }
            if (reconnectCoffeeAfterBind && service?.running == true) {
                reconnectCoffeeAfterBind = false
                reconnectRememberedCoffee()
            }
            refreshAll()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            refreshAll()
        }

        override fun onBindingDied(name: ComponentName) {
            releaseServiceBinding()
        }
    }

    private val serviceBinding: VisibleServiceBinding by lazy {
        VisibleServiceBinding(
            availability = app.serviceAvailability,
            bind = { create ->
                bindService(
                    Intent(this, MobileService::class.java),
                    serviceConnection,
                    if (create) BIND_AUTO_CREATE else 0,
                )
            },
            unbind = { runCatching { unbindService(serviceConnection) } },
            onReleased = {
                service = null
                refreshAll()
            },
            onAvailable = { refreshAll() },
        )
    }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val granted = result.isNotEmpty() && result.values.all { it }
        val btAction = pendingBtConnectAction
        pendingBtConnectAction = null
        if (granted) {
            if (btAction != null) {
                btAction()
            } else {
                activeScanDialog?.resumeAfterSystemAction()
            }
        } else {
            val msg = getString(R.string.home_permission_required)
            activeScanDialog?.reportError(msg)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            activeScanDialog?.resumeAfterSystemAction()
        } else {
            activeScanDialog?.reportError(getString(R.string.coffee_guide_bluetooth_required))
        }
    }

    private val exportZipLauncher = registerForActivityResult(
        object : ActivityResultContracts.CreateDocument("application/zip") {
            override fun createIntent(context: Context, input: String): Intent =
                super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
        },
    ) { uri ->
        if (uri != null) {
            app.export(uri) { message, _ ->
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        visual = SettingsVisualStyle(this)
        style = visual.palette
        warning = ExtractionHistoryVisualStyle(this)

        selectedSection = savedInstanceState?.getString(STATE_SECTION)?.let(DeviceHubSection::fromKey)
            ?: DeviceHubRouting.initialHubSectionForKey(intent.getStringExtra(EXTRA_SECTION))
        phoneShowingDetail = savedInstanceState?.getBoolean(STATE_PHONE_DETAIL)
            ?: intent.getBooleanExtra(EXTRA_OPEN_DETAIL, false)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })

        val root = style.column("device-hub/root").apply {
            setBackgroundColor(style.page)
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val area = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                    view.setPadding(area.left, area.top, area.right, area.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    view.setPadding(
                        insets.systemWindowInsetLeft,
                        insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight,
                        insets.systemWindowInsetBottom,
                    )
                }
                insets
            }
        }
        installPageBackdrop(root, style.page)

        topBar = buildTopBar()
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(this).apply {
                setBackgroundColor(DeviceHubChrome.hairlineColor(this@DeviceHubActivity))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(-1, DeviceHubV3Policy.STROKE_WIDTH_PX),
        )

        val masterContent = buildMasterPane()
        val detailHost = buildDetailHost()
        workspace = DeviceHubResponsiveLayout(
            context = this,
            style = style,
            masterContent = masterContent,
            detailContent = detailHost,
            onSplitChanged = { isSplit ->
                splitMode = isSplit
                applySelectionUi()
                applyNavigationPresentation()
            },
        )
        root.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)

        root.observeActiveWallpaper(app.pageBackgrounds) { showing ->
            if (photoMode == showing) return@observeActiveWallpaper
            photoMode = showing
            applyPhotoPresentation()
        }

        unobserveLabel = app.labelPrinters.observe { snap ->
            latestLabelSnap = snap
            refreshAll()
        }
        app.beanShelfSync.observe(beanShelfMasterKey) { st ->
            latestBeanShelfState = st
            refreshAll()
        }
        app.openMcp.observe(openMcpMasterKey) { st ->
            latestOpenMcpState = st
            refreshAll()
        }

        applySelectionUi()
        applyNavigationPresentation()
        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        serviceBinding.start()
        if (BuildConfig.MOCK_MODE && service == null) {
            runCatching {
                startService(Intent(this, MobileService::class.java))
                serviceBinding.bindCreated()
            }
        } else {
            serviceBinding.bindExisting()
        }
    }

    override fun onResume() {
        super.onResume()
        app.autoConnect.refresh()
        handler.post(refreshTick)
        refreshAll()
    }

    override fun onPause() {
        if (::preheatChip.isInitialized) preheatChip.dismissPopover()
        handler.removeCallbacks(refreshTick)
        super.onPause()
    }

    override fun onStop() {
        serviceBinding.stop()
        super.onStop()
    }

    override fun onDestroy() {
        dismissTrackedDialogs()
        activeScanDialog = null
        unobserveLabel?.invoke()
        unobserveLabel = null
        app.beanShelfSync.unobserve(beanShelfMasterKey)
        app.openMcp.unobserve(openMcpMasterKey)
        if (::labelPane.isInitialized) labelPane.close()
        beanShelfHandle?.close()
        beanShelfHandle = null
        openMcpHandle?.close()
        openMcpHandle = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SECTION, selectedSection.key)
        outState.putBoolean(STATE_PHONE_DETAIL, phoneShowingDetail)
        super.onSaveInstanceState(outState)
    }

    /** Always single-line top bar: back + title + always-reachable scan pill + clean vector overflow icon. */
    private fun buildTopBar(): LinearLayout {
        val bar = style.row("device-hub/top-bar").apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(56)
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
            setBackgroundColor(style.page)
            keepOwnBackdropTreatment()
        }
        val backBtn = ImageButton(this).apply {
            tag = "device-hub/action/back"
            setImageDrawable(HomeVisualIcon.drawable(this@DeviceHubActivity, "back", style.ink))
            contentDescription = getString(R.string.ui_back)
            scaleType = ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { handleBackNavigation() }
        }
        headerTitle = style.text(
            getString(R.string.device_hub_title),
            TaskProductVisualStyle.Type(18, 700, 24),
            "device-hub/header/title",
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val scanSpec = DeviceHubV3Policy.topBarScanPillPaddingDp
        topScanBtn = Button(this).apply {
            tag = "device-hub/action/scan"
            text = getString(R.string.device_hub_action_scan)
            contentDescription = getString(R.string.device_hub_scan_dialog_title)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            HomeVisualIcon.buttonIcon(
                this,
                "bluetooth",
                iconSizeDp = scanSpec.iconSizeDp,
                gapDp = scanSpec.iconGapDp,
                strokeDp = scanSpec.iconStrokeDp,
            )
            setOnClickListener {
                if (!bleActionsAllowed(service)) return@setOnClickListener
                openBleScanDialog(null)
            }
        }
        applyTopScanStyle(photoMode)

        val moreBtn = ImageButton(this).apply {
            tag = "device-hub/action/more"
            setImageResource(R.drawable.ic_more_vert)
            imageTintList = ColorStateList.valueOf(style.ink)
            contentDescription = getString(R.string.device_hub_more_desc)
            scaleType = ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            minimumWidth = style.dp(48)
            minimumHeight = style.dp(48)
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { showServiceMenuDialog() }
        }
        preheatChip = StudioPreheatChipView(this)
        bar.addView(backBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(4) })
        bar.addView(headerTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        bar.addView(preheatChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(6) })
        bar.addView(topScanBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(scanSpec.marginEndDp) })
        bar.addView(moreBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        return bar
    }

    private fun applyTopScanStyle(photo: Boolean) {
        if (!::topScanBtn.isInitialized) return
        DeviceHubChrome.applyTopBarScanButtonStyle(topScanBtn, this, style, photo)
    }

    /** Frameless 2-group left rail (`设备` + `局域网联动`), zero engineering subtitles or mint pills. */
    private fun buildMasterPane(): LinearLayout {
        val column = style.column("device-hub/master-list").apply {
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(20))
        }
        fun groupHeading(titleRes: Int, topDp: Int) {
            val heading = style.text(
                getString(titleRes),
                TaskProductVisualStyle.Type(12, 550, 16),
                secondary = true,
            ).apply {
                setPadding(style.dp(10), style.dp(topDp + 6), style.dp(10), style.dp(6))
            }
            column.addView(heading, LinearLayout.LayoutParams(-1, -2))
        }

        fun addMasterRow(section: DeviceHubSection, iconRes: Int, titleRes: Int) {
            val container = style.row("device-hub/master/${section.key}").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(56)
                setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectSection(section, openDetail = true) }
            }
            val iconView = ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(style.ink)
                scaleType = ImageView.ScaleType.FIT_CENTER
                alpha = 0.78f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val iconFrame = FrameLayout(this).apply {
                addView(
                    iconView,
                    FrameLayout.LayoutParams(style.dp(20), style.dp(20), Gravity.CENTER),
                )
            }
            val textCol = style.column()
            val nameView = style.text(getString(titleRes), TaskProductVisualStyle.Type(15, 550, 21)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val meta = style.text("", TaskProductVisualStyle.Type(12, 400, 16), "device-hub/master/${section.key}/meta", secondary = true).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(nameView, LinearLayout.LayoutParams(-1, -2))
            textCol.addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(1) })

            val status = DeviceHubChrome.statusIndicator(this, style, "device-hub/master/${section.key}/badge", textSizeSp = 12)

            container.addView(iconFrame, LinearLayout.LayoutParams(style.dp(32), style.dp(32)).apply { marginEnd = style.dp(10) })
            container.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
            container.addView(status.row, LinearLayout.LayoutParams(-2, -2))
            column.addView(container, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(2) })
            masterRows[section] = MasterRowViews(section, container, iconFrame, iconView, status, meta)
        }

        // Group 1: 设备
        groupHeading(R.string.device_hub_group_devices, topDp = 0)
        addMasterRow(DeviceHubSection.COFFEE, R.drawable.ic_device_espresso_machine, R.string.home_coffee)
        addMasterRow(DeviceHubSection.SCALE, R.drawable.ic_device_coffee_scale, R.string.scale_title)
        addMasterRow(DeviceHubSection.LABEL_PRINTER, R.drawable.ic_device_label_printer, R.string.label_printer_settings_section)
        addMasterRow(DeviceHubSection.RECEIPT_PRINTER, R.drawable.ic_device_receipt_printer, R.string.device_hub_receipt_title)

        // Group 2: 局域网联动
        groupHeading(R.string.device_hub_group_lan, topDp = 12)
        addMasterRow(DeviceHubSection.BEANSHELF, R.drawable.ic_device_bean_sync, R.string.device_hub_beanshelf_title)
        addMasterRow(DeviceHubSection.OPEN_MCP, R.drawable.ic_device_open_mcp, R.string.device_hub_mcp_title)

        return column
    }

    private fun buildDetailHost(): FrameLayout {
        val host = FrameLayout(this).apply {
            tag = "device-hub/detail-host"
            setPadding(style.dp(20), style.dp(16), style.dp(20), style.dp(24))
        }
        fun detailPane(section: DeviceHubSection): LinearLayout =
            style.column("device-hub/detail/${section.key}").apply {
                visibility = View.GONE
                detailContainers[section] = this
                host.addView(this, FrameLayout.LayoutParams(-1, -2))
            }

        coffeePane = CoffeeDetailPane(this, visual, detailPane(DeviceHubSection.COFFEE))
        scalePane = ScaleDetailPane(this, visual, detailPane(DeviceHubSection.SCALE))
        labelPane = LabelPrinterDetailPane(this, visual, detailPane(DeviceHubSection.LABEL_PRINTER))
        receiptPane = ReceiptPrinterDetailPane(this, visual, detailPane(DeviceHubSection.RECEIPT_PRINTER))
        beanShelfHandle = beanShelfSyncCardBinder.attach(this, detailPane(DeviceHubSection.BEANSHELF), visual, ::trackDialog)
        openMcpHandle = openMcpCardBinder.attach(this, detailPane(DeviceHubSection.OPEN_MCP), visual, ::trackDialog)
        return host
    }

    private fun selectSection(section: DeviceHubSection, openDetail: Boolean) {
        selectedSection = section
        if (!splitMode && openDetail) {
            phoneShowingDetail = true
        }
        applySelectionUi()
        applyNavigationPresentation()
        refreshAll()
    }

    private fun handleBackNavigation() {
        if (!splitMode && phoneShowingDetail) {
            phoneShowingDetail = false
            applyNavigationPresentation()
            refreshAll()
        } else {
            finish()
        }
    }

    private fun applySelectionUi() {
        masterRows.forEach { (section, row) ->
            val selected = splitMode && section == selectedSection
            row.container.isSelected = selected
            val contentBg = if (selected) {
                GradientDrawable().apply {
                    setColor(if (photoMode) wallpaperTint(style.surface, 208) else style.surface)
                    cornerRadius = style.dp(12).toFloat()
                    setStroke(DeviceHubV3Policy.STROKE_WIDTH_PX, DeviceHubChrome.cardStrokeColor(this@DeviceHubActivity, photoMode))
                }
            } else {
                null
            }
            row.container.background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                contentBg,
                style.shape(Color.WHITE, radius = 12),
            )
            row.iconFrame.background = if (selected) {
                style.shape(
                    if (photoMode) wallpaperTint(style.selected, 150) else style.selected,
                    outline = false,
                    radius = 9,
                )
            } else {
                null
            }
            row.iconView.alpha = if (selected) 1.0f else 0.78f
        }
        detailContainers.forEach { (section, container) ->
            container.visibility = if (section == selectedSection) View.VISIBLE else View.GONE
        }
    }

    private fun applyNavigationPresentation() {
        if (!::workspace.isInitialized) return
        workspace.setPhoneShowingDetail(phoneShowingDetail)
        val inPhoneDetail = !splitMode && phoneShowingDetail
        val titleText = if (inPhoneDetail) sectionTitle(selectedSection) else getString(R.string.device_hub_title)
        DeviceHubChrome.updateText(headerTitle, titleText)
    }

    private fun applyPhotoPresentation() {
        // Continuous unified backdrop protection: zero patchy per-group or per-row white cards
        topBar.setBackgroundColor(if (photoMode) wallpaperTint(style.surface, 198) else style.page)
        applyTopScanStyle(photoMode)
        workspace.setPhotoMode(photoMode)
        applySelectionUi()
        if (::coffeePane.isInitialized) coffeePane.setPhotoMode(photoMode)
        if (::scalePane.isInitialized) scalePane.setPhotoMode(photoMode)
        if (::labelPane.isInitialized) labelPane.setPhotoMode(photoMode)
        if (::receiptPane.isInitialized) receiptPane.setPhotoMode(photoMode)
        beanShelfHandle?.setPhotoMode(photoMode)
        openMcpHandle?.setPhotoMode(photoMode)
    }

    private fun sectionTitle(section: DeviceHubSection): String = getString(
        when (section) {
            DeviceHubSection.COFFEE -> R.string.home_coffee
            DeviceHubSection.SCALE -> R.string.scale_title
            DeviceHubSection.LABEL_PRINTER -> R.string.label_printer_settings_section
            DeviceHubSection.RECEIPT_PRINTER -> R.string.device_hub_receipt_title
            DeviceHubSection.BEANSHELF -> R.string.device_hub_beanshelf_title
            DeviceHubSection.OPEN_MCP -> R.string.device_hub_mcp_title
        },
    )

    internal fun refreshAll() {
        if (!::headerTitle.isInitialized) return
        val svc = service
        if (::preheatChip.isInitialized) preheatChip.present(svc)
        val snapshot = svc?.snapshot
        val extractionActive = isExtractionActive(svc)
        val scanAction = DeviceHubV3Policy.topBarScanAction(bleActionsAllowed(svc))
        if (::topScanBtn.isInitialized) {
            topScanBtn.visibility = if (scanAction.visible) View.VISIBLE else View.GONE
            topScanBtn.isEnabled = scanAction.enabled
        }

        val coffeeState = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        val displayCoffeeIdle = LiveTelemetry.machineDisplay(
            snapshot?.coffee,
            coffeeState,
            snapshot?.coffeeAt,
            MobileMonotonicClock.elapsedRealtime(),
        ) as? IdleTelemetry
        val coffeeDisplay = DeviceHubV3Policy.coffeeDisplayState(
            coffeeState = coffeeState,
            sleepNowState = svc?.sleepNowState,
            freshSleepRaw = displayCoffeeIdle?.sleepStateRaw,
            lastSleepRaw = (snapshot?.coffee as? IdleTelemetry)?.sleepStateRaw,
        )
        val scaleState = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val scaleBattery = if (scaleState == DeviceState.READY) {
            svc?.settingsScaleBatteryAt(MobileMonotonicClock.elapsedRealtime())
        } else null
        val scaleLowBattery = scaleBattery != null &&
            scaleBattery in 0..DeviceHubSummaryCalculator.LOW_BATTERY_THRESHOLD_PERCENT

        val labelSettings = app.labelPrinters.preferences.current()
        val labelSnap = latestLabelSnap ?: app.labelPrinters.snapshot
        val receiptRaw = getSharedPreferences("shot_print_preferences", MODE_PRIVATE)
        val receiptOptions = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = receiptRaw.getString(key, null)
            override fun write(values: Map<String, String?>): Boolean = false
        }).current()

        val bs = latestBeanShelfState
        val mcp = latestOpenMcpState

        // Left rail: Coffee
        masterRows[DeviceHubSection.COFFEE]?.let { row ->
            val label = when (coffeeDisplay) {
                DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> getString(R.string.device_hub_status_connected)
                DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> getString(R.string.task_shell_machine_asleep)
                DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> getString(R.string.sleep_entering)
                DeviceHubV3Policy.CoffeeDisplayState.NOT_READY ->
                    if (coffeeState == DeviceState.DISCONNECTED) getString(R.string.device_hub_status_disconnected)
                    else DeviceStatusText.coffeeLabel(this, coffeeState, snapshot?.coffeeFailure)
            }
            val tone = when (coffeeDisplay) {
                DeviceHubV3Policy.CoffeeDisplayState.CONNECTED -> DeviceHubChrome.StatusTone.LIVE
                DeviceHubV3Policy.CoffeeDisplayState.ASLEEP -> DeviceHubChrome.StatusTone.NEUTRAL
                DeviceHubV3Policy.CoffeeDisplayState.ENTERING_SLEEP -> DeviceHubChrome.StatusTone.WARN
                DeviceHubV3Policy.CoffeeDisplayState.NOT_READY -> when {
                    coffeeState == DeviceState.FAILED || coffeeState == DeviceState.UNSUPPORTED -> DeviceHubChrome.StatusTone.DANGER
                    TaskShellDeviceStatus.connecting(coffeeState) -> DeviceHubChrome.StatusTone.WARN
                    else -> DeviceHubChrome.StatusTone.NEUTRAL
                }
            }
            DeviceHubChrome.styleStatus(row.status, this, style, warning, label, tone, alwaysMutedText = true)
            val fw = svc?.coffeeFirmware?.let { "v${it.major}.${it.minor}.${it.patch}" }
            val metaText = fw ?: if (!app.autoConnect.enabled(DeviceRole.COFFEE)) {
                getString(R.string.device_hub_coffee_auto_off_meta)
            } else {
                ""
            }
            DeviceHubChrome.updateText(row.meta, metaText)
            row.meta.visibility = if (metaText.isEmpty()) View.GONE else View.VISIBLE
        }

        // Left rail: Scale
        masterRows[DeviceHubSection.SCALE]?.let { row ->
            val ready = scaleState == DeviceState.READY
            val label = when {
                ready && scaleLowBattery && scaleBattery != null -> "$scaleBattery%"
                ready -> getString(R.string.device_hub_status_connected)
                scaleState == DeviceState.DISCONNECTED -> getString(R.string.device_hub_status_disconnected)
                else -> DeviceStatusText.scaleConnectionLabel(this, scaleState, snapshot?.scaleNonGramUnit)
            }
            val tone = when {
                ready && scaleLowBattery -> DeviceHubChrome.StatusTone.DANGER
                ready -> DeviceHubChrome.StatusTone.LIVE
                TaskShellDeviceStatus.connecting(scaleState) -> DeviceHubChrome.StatusTone.WARN
                else -> DeviceHubChrome.StatusTone.NEUTRAL
            }
            DeviceHubChrome.styleStatus(row.status, this, style, warning, label, tone, alwaysMutedText = true)
            val protoId = getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, MODE_PRIVATE).getString("scaleProtocol", null)
            val protoName = DeviceHubRouting.scaleProtocolDisplayName(protoId).orEmpty()
            DeviceHubChrome.updateText(row.meta, protoName)
            row.meta.visibility = if (protoName.isEmpty()) View.GONE else View.VISIBLE
        }

        // Left rail: Label Printer
        masterRows[DeviceHubSection.LABEL_PRINTER]?.let { row ->
            val (label, tone) = when {
                extractionActive -> getString(R.string.device_hub_status_locked) to DeviceHubChrome.StatusTone.WARN
                labelSnap.isConnected -> getString(R.string.device_hub_status_connected) to DeviceHubChrome.StatusTone.LIVE
                labelSettings.isBound -> getString(R.string.device_hub_status_bound) to DeviceHubChrome.StatusTone.NEUTRAL
                else -> getString(R.string.device_hub_status_unbound) to DeviceHubChrome.StatusTone.NEUTRAL
            }
            DeviceHubChrome.styleStatus(row.status, this, style, warning, label, tone, alwaysMutedText = true)
            val metaText = if (labelSettings.isBound) {
                LabelPrinterPresentation.displayModelName(
                    context = this,
                    family = labelSettings.resolvedFamily,
                    rawModelHint = labelSettings.boundModelHint,
                    rawDeviceName = labelSettings.boundName,
                )
            } else {
                getString(R.string.device_hub_label_sub_unbound)
            }
            DeviceHubChrome.updateText(row.meta, metaText)
            row.meta.visibility = View.VISIBLE
        }

        // Left rail: Receipt Printer
        masterRows[DeviceHubSection.RECEIPT_PRINTER]?.let { row ->
            val hasPrinter = !receiptOptions.printerAddress.isNullOrBlank()
            val (label, tone) = when {
                extractionActive -> getString(R.string.device_hub_status_locked) to DeviceHubChrome.StatusTone.WARN
                hasPrinter -> getString(R.string.device_hub_status_bound) to DeviceHubChrome.StatusTone.NEUTRAL
                else -> getString(R.string.device_hub_status_unbound) to DeviceHubChrome.StatusTone.NEUTRAL
            }
            DeviceHubChrome.styleStatus(row.status, this, style, warning, label, tone, alwaysMutedText = true)
            val metaText = receiptOptions.printerName?.takeIf(String::isNotBlank)
                ?: getString(R.string.device_hub_receipt_sub_unbound)
            DeviceHubChrome.updateText(row.meta, metaText)
            row.meta.visibility = View.VISIBLE
        }

        // Left rail: BeanShelf Sync (never show :19732 port as status!)
        masterRows[DeviceHubSection.BEANSHELF]?.let { row ->
            val pending = bs?.pendingPairRequests?.size ?: 0
            val (label, tone) = when {
                pending > 0 -> getString(R.string.device_hub_tile_lan_pending, pending) to DeviceHubChrome.StatusTone.WARN
                bs?.running == true -> getString(R.string.device_hub_status_running) to DeviceHubChrome.StatusTone.LIVE
                else -> getString(R.string.device_hub_status_off) to DeviceHubChrome.StatusTone.NEUTRAL
            }
            DeviceHubChrome.styleStatus(row.status, this, style, warning, label, tone, alwaysMutedText = true)
            DeviceHubChrome.updateText(row.meta, getString(R.string.device_hub_beanshelf_side_sub))
            row.meta.visibility = View.VISIBLE
        }

        // Left rail: OpenMCP (never show :19734 port as status!)
        masterRows[DeviceHubSection.OPEN_MCP]?.let { row ->
            val proposals = mcp?.pendingProposals?.size ?: 0
            val pendingPairs = mcp?.pendingPairRequests?.size ?: 0
            val (label, tone) = when {
                proposals > 0 -> getString(R.string.device_hub_tile_lan_proposals, proposals) to DeviceHubChrome.StatusTone.WARN
                pendingPairs > 0 -> getString(R.string.device_hub_tile_lan_pending, pendingPairs) to DeviceHubChrome.StatusTone.WARN
                mcp?.running == true -> getString(R.string.device_hub_status_running) to DeviceHubChrome.StatusTone.LIVE
                else -> getString(R.string.device_hub_status_off) to DeviceHubChrome.StatusTone.NEUTRAL
            }
            DeviceHubChrome.styleStatus(row.status, this, style, warning, label, tone, alwaysMutedText = true)
            DeviceHubChrome.updateText(row.meta, getString(R.string.device_hub_mcp_side_sub))
            row.meta.visibility = View.VISIBLE
        }

        coffeePane.render(svc)
        scalePane.render(svc)
        labelPane.render(svc)
        receiptPane.render(svc)
        activeScanDialog?.render(svc)
    }

    private fun showServiceMenuDialog() {
        val svc = service
        val running = svc?.running == true
        val allowed = bleActionsAllowed(svc)

        val body = style.column("device-hub/service-menu/body").apply {
            setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(12))
        }
        style.add(
            body,
            style.text(
                getString(R.string.device_hub_service_menu_subtitle),
                TaskProductVisualStyle.auxiliary,
                secondary = true,
            ),
        )
        val panel = DeviceHubChrome.cleanCard(style, "device-hub/service-menu/panel", photo = false)
        val fgIndicator = DeviceHubChrome.statusIndicator(this, style, "device-hub/service-menu/fg-pill")
        DeviceHubChrome.styleStatus(
            fgIndicator,
            this,
            style,
            warning,
            getString(if (running) R.string.device_hub_service_fg_running else R.string.device_hub_service_fg_stopped),
            if (running) DeviceHubChrome.StatusTone.LIVE else DeviceHubChrome.StatusTone.NEUTRAL,
            alwaysMutedText = !running,
        )
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                getString(R.string.device_hub_service_fg_title),
                getString(R.string.device_hub_service_fg_desc),
                fgIndicator.row,
                "device-hub/service-menu/fg-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, panel)

        var menuDialog: AlertDialog? = null
        val exportActions = SettingsWrappingActions(this, style.dp(DeviceHubV3Policy.ACTION_GROUP_GAP_DP))
        val shareBtn = DeviceHubChrome.cardSecondaryButton(this, style).apply {
            text = getString(R.string.settings_hig_share_zip)
            setOnClickListener {
                menuDialog?.dismiss()
                shareDiagnosticZip()
            }
        }
        val saveBtn = DeviceHubChrome.cardSecondaryButton(this, style).apply {
            text = getString(R.string.settings_hig_export_zip)
            setOnClickListener {
                menuDialog?.dismiss()
                exportZipLauncher.launch(DiagnosticLogShare.fileName())
            }
        }
        exportActions.addView(shareBtn)
        exportActions.addView(saveBtn)
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                getString(R.string.device_hub_service_export_title),
                getString(R.string.device_hub_service_export_desc),
                exportActions,
                "device-hub/service-menu/export-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        DeviceHubChrome.hairline(style, panel)

        val shutdownBtn = DeviceHubChrome.ghostButton(this, style, "device-hub/service-menu/shutdown", danger = true).apply {
            text = getString(R.string.home_shutdown)
            isEnabled = running && allowed
            setOnClickListener {
                val current = service
                if (current == null || !bleActionsAllowed(current)) {
                    Toast.makeText(this@DeviceHubActivity, R.string.home_shutdown_busy, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                current.shutdown()
                if (current.running) {
                    Toast.makeText(this@DeviceHubActivity, R.string.home_shutdown_busy, Toast.LENGTH_SHORT).show()
                } else {
                    releaseServiceBinding()
                    menuDialog?.dismiss()
                    refreshAll()
                }
            }
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                getString(R.string.device_hub_service_shutdown_title),
                getString(R.string.device_hub_service_shutdown_desc),
                shutdownBtn,
                "device-hub/service-menu/shutdown-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.add(body, panel, 10)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.device_hub_service_menu_title)
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton(R.string.machine_settings_done, null)
            .create()
        menuDialog = dialog
        trackDialog(AppDialog.show(dialog, styleCustomBody = false, maxWidthDp = 560))
    }

    private fun shareDiagnosticZip() {
        app.exportForShare { result ->
            if (isFinishing || isDestroyed) return@exportForShare
            result.fold(
                onSuccess = { prepared ->
                    val intent = DiagnosticLogShare.shareIntent(
                        context = this,
                        uri = prepared.uri,
                        fileName = prepared.fileName,
                        chooserTitle = getString(R.string.export_trace_share_chooser_title),
                    )
                    runCatching { startActivity(intent) }.onFailure {
                        Toast.makeText(this, R.string.export_trace_share_unavailable, Toast.LENGTH_SHORT).show()
                    }
                },
                onFailure = { error ->
                    Toast.makeText(
                        this,
                        getString(R.string.export_trace_share_failed, error.javaClass.simpleName),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
    }

    internal fun openBleScanDialog(scopeRole: DeviceRole?) {
        activeScanDialog?.dismiss()
        activeScanDialog = DeviceHubBleScanDialog(this, visual, scopeRole).also { it.show() }
    }

    internal fun openBlePasswordDialog(address: String) {
        val helper = activeScanDialog ?: DeviceHubBleScanDialog(this, visual, DeviceRole.COFFEE)
        helper.showPasswordDialog(address)
    }

    internal fun onScanDialogDismissed(instance: DeviceHubBleScanDialog) {
        if (activeScanDialog === instance) activeScanDialog = null
    }

    internal fun isExtractionActive(svc: MobileService?): Boolean =
        app.activeExtractionUnsettledProvider() ||
            svc?.let { it.manualShotActive || ShotGate.active(it.shotState) } == true

    internal fun bleActionsAllowed(svc: MobileService?): Boolean =
        svc?.let { !it.manualShotActive && DeviceConnectionGate.mayChangeScale(it.shotState) }
            ?: !app.activeExtractionUnsettledProvider()

    internal fun hasRememberedCoffee(): Boolean = !BuildConfig.MOCK_MODE &&
        getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, MODE_PRIVATE)
            .getString("coffee", null)
            ?.takeIf(BluetoothAdapter::checkBluetoothAddress) != null

    internal fun missingBlePermissions(): List<String> = (
        if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    internal fun coffeeConnectionPrereq(): CoffeeConnectionGuidance.Prereq {
        val adapter = runCatching { getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        val requiresLocation = Build.VERSION.SDK_INT < 31
        val locationEnabled = if (!requiresLocation) true else runCatching {
            val manager = getSystemService(LocationManager::class.java)
            if (Build.VERSION.SDK_INT >= 28) manager.isLocationEnabled
            else manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
        val bluetoothEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        return CoffeeConnectionGuidance.prereq(
            mockMode = BuildConfig.MOCK_MODE,
            bluetoothSupported = adapter != null,
            missingPermissions = missingBlePermissions().isNotEmpty(),
            requiresLocationService = requiresLocation,
            locationEnabled = locationEnabled,
            bluetoothEnabled = bluetoothEnabled,
        )
    }

    internal fun startCoreBleScan(ownerToken: Any?, onError: (String) -> Unit) {
        if (!BuildConfig.MOCK_MODE) {
            val missing = missingBlePermissions()
            if (missing.isNotEmpty()) {
                requestBlePermissions(missing.toTypedArray())
                return
            }
            try {
                if (Build.VERSION.SDK_INT < 31) {
                    val loc = getSystemService(LocationManager::class.java)
                    val enabled = if (Build.VERSION.SDK_INT >= 28) loc.isLocationEnabled
                    else loc.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                        loc.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                    if (!enabled) {
                        onError(getString(R.string.device_scan_enable_location))
                        return
                    }
                }
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                if (adapter == null) {
                    onError(getString(R.string.home_bluetooth_unsupported))
                    return
                }
                if (!adapter.isEnabled) {
                    requestEnableBluetooth()
                    return
                }
            } catch (_: SecurityException) {
                onError(getString(R.string.home_permission_expired))
                return
            }
        }
        val svc = service
        if (svc?.running == true) {
            svc.scan(ownerToken)
            return
        }
        try {
            if (BuildConfig.MOCK_MODE) startService(Intent(this, MobileService::class.java))
            else startForegroundService(Intent(this, MobileService::class.java))
            scanAfterBind = true
            scanOwnerAfterBind = ownerToken
            if (!serviceBinding.bindCreated()) {
                scanAfterBind = false
                scanOwnerAfterBind = null
                onError(getString(R.string.home_bind_failed))
            }
        } catch (_: RuntimeException) {
            scanAfterBind = false
            scanOwnerAfterBind = null
            onError(getString(R.string.home_bind_failed))
        }
    }

    internal fun reconnectRememberedCoffee() {
        val address = getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, MODE_PRIVATE)
            .getString("coffee", null)
            ?.takeIf(BluetoothAdapter::checkBluetoothAddress)
        if (address == null) {
            openBleScanDialog(DeviceRole.COFFEE)
            return
        }
        if (!BuildConfig.MOCK_MODE) {
            val missing = missingBlePermissions()
            if (missing.isNotEmpty()) {
                requestBlePermissions(missing.toTypedArray())
                return
            }
            val adapter = runCatching { getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
            if (adapter?.isEnabled != true) {
                requestEnableBluetooth()
                return
            }
        }
        val svc = service
        if (svc == null || !svc.running) {
            reconnectCoffeeAfterBind = true
            runCatching {
                if (BuildConfig.MOCK_MODE) startService(Intent(this, MobileService::class.java))
                else startForegroundService(Intent(this, MobileService::class.java))
                if (!serviceBinding.bindCreated()) reconnectCoffeeAfterBind = false
            }.onFailure { reconnectCoffeeAfterBind = false }
            return
        }
        when (svc.connectRememberedCoffee(address)) {
            RememberedCoffeeConnection.PASSWORD_REQUIRED -> openBlePasswordDialog(address)
            RememberedCoffeeConnection.BLOCKED -> {
                val reason = svc.snapshot.messageForDisplay { id, args -> getString(id, *args) }
                    .ifBlank { getString(R.string.coffee_connection_blocked_hint) }
                Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            }
            RememberedCoffeeConnection.STARTED -> refreshAll()
        }
    }

    internal fun reconnectRememberedScale() {
        val prefs = getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, MODE_PRIVATE)
        val remembered = io.openhoyi.session.ScaleSelectionPolicy.remembered(
            prefs.getString("scale", null),
            prefs.getString("scaleProtocol", null),
        )?.takeIf { BluetoothAdapter.checkBluetoothAddress(it.address) }
        if (remembered == null) {
            openBleScanDialog(DeviceRole.BOOKOO)
            return
        }
        (application as MobileApplication).autoConnect.clearPause(DeviceRole.BOOKOO)
        if (!BuildConfig.MOCK_MODE) {
            val missing = missingBlePermissions()
            if (missing.isNotEmpty()) {
                requestBlePermissions(missing.toTypedArray())
                return
            }
            val adapter = runCatching { getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
            if (adapter?.isEnabled != true) {
                requestEnableBluetooth()
                return
            }
        }
        val svc = service
        if (svc != null && svc.running) {
            svc.connectScale(remembered.address, remembered.protocolId)
            refreshAll()
            return
        }
        runCatching {
            if (BuildConfig.MOCK_MODE) startService(Intent(this, MobileService::class.java))
            else startForegroundService(Intent(this, MobileService::class.java))
            serviceBinding.bindCreated()
        }
        refreshAll()
    }

    internal fun requestBlePermissions(perms: Array<String>) {
        blePermissionLauncher.launch(perms)
    }

    internal fun withBluetoothConnectPermission(action: () -> Unit) {
        if (ShotPrintTransport.hasBluetoothConnectPermission(this) || BuildConfig.MOCK_MODE) {
            action()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pendingBtConnectAction = action
            blePermissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
        } else {
            action()
        }
    }

    internal fun requestEnableBluetooth() {
        runCatching {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }.onFailure {
            Toast.makeText(this, R.string.coffee_guide_bluetooth_required, Toast.LENGTH_SHORT).show()
        }
    }

    internal fun openLocationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
    }

    internal fun openAppPermissionSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                ),
            )
        }
    }

    internal fun openCoffeeConnectionHelp() {
        trackDialog(CoffeeConnectionHelpDialog.show(this))
    }

    internal fun openSettingsMachineSection() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.SETTINGS.name)
                .putExtra("settingsSection", "machine"),
        )
        finish()
    }

    internal fun openScaleTool() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.SCALE.name),
        )
        finish()
    }

    internal fun releaseServiceBinding() {
        serviceBinding.release()
    }

    internal fun trackDialog(dialog: AlertDialog) {
        transientDialogs += dialog
    }

    private fun dismissTrackedDialogs() {
        transientDialogs.toList().forEach { runCatching { it.dismiss() } }
        transientDialogs.clear()
    }
}

/**
 * Responsive Master-Detail (`usableWidthDp >= 800`, 280dp frameless left rail + weight=1 right detail)
 * vs. single-column L1 -> L2 drill-down (`usableWidthDp < 800`), preserving child Views across resizes
 * and providing continuous unified translucent protection under photo wallpaper.
 */
internal class DeviceHubResponsiveLayout(
    context: Context,
    private val style: TaskProductVisualStyle,
    masterContent: View,
    detailContent: View,
    private val onSplitChanged: (Boolean) -> Unit,
) : LinearLayout(context) {
    private val masterScroll = ScrollView(context).apply {
        tag = "device-hub/master-scroll"
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        keepOwnBackdropTreatment()
        addView(masterContent, LayoutParams(-1, -2))
    }
    private val divider = View(context).apply {
        setBackgroundColor(DeviceHubChrome.hairlineColor(context))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val detailScroll = ScrollView(context).apply {
        tag = "device-hub/detail-scroll"
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        keepOwnBackdropTreatment()
        addView(detailContent, LayoutParams(-1, -2))
    }

    private var split: Boolean? = null
    private var railWidthDp: Int = DeviceHubRouting.MASTER_RAIL_WIDTH_DP
    private var phoneShowingDetail = false

    init {
        orientation = HORIZONTAL
        addView(masterScroll, LayoutParams(style.dp(railWidthDp), -1))
        addView(divider, LayoutParams(DeviceHubV3Policy.STROKE_WIDTH_PX, -1))
        addView(detailScroll, LayoutParams(0, -1, 1f))
    }

    fun setPhotoMode(photo: Boolean) {
        masterScroll.setBackgroundColor(if (photo) wallpaperTint(style.page, 188) else Color.TRANSPARENT)
        detailScroll.setBackgroundColor(if (photo) wallpaperTint(style.page, 176) else Color.TRANSPARENT)
    }

    fun setPhoneShowingDetail(showDetail: Boolean) {
        phoneShowingDetail = showDetail
        applyVisibility()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthPx = MeasureSpec.getSize(widthMeasureSpec)
        val usableDp = (widthPx / resources.displayMetrics.density).toInt()
        val nextSplit = DeviceHubRouting.usesSplitPane(usableDp)
        val nextRailWidthDp = DeviceHubRouting.masterRailWidthDp(usableDp)
        val splitChanged = split != nextSplit
        if (splitChanged || railWidthDp != nextRailWidthDp) {
            split = nextSplit
            railWidthDp = nextRailWidthDp
            applyVisibility()
            if (splitChanged) onSplitChanged(nextSplit)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun applyVisibility() {
        val isSplit = split == true
        if (isSplit) {
            masterScroll.visibility = VISIBLE
            divider.visibility = VISIBLE
            detailScroll.visibility = VISIBLE
            (masterScroll.layoutParams as LayoutParams).apply {
                width = style.dp(railWidthDp)
                weight = 0f
            }
            (detailScroll.layoutParams as LayoutParams).apply {
                width = 0
                weight = 1f
            }
        } else {
            divider.visibility = GONE
            masterScroll.visibility = if (phoneShowingDetail) GONE else VISIBLE
            detailScroll.visibility = if (phoneShowingDetail) VISIBLE else GONE
            (masterScroll.layoutParams as LayoutParams).apply {
                width = LayoutParams.MATCH_PARENT
                weight = 0f
            }
            (detailScroll.layoutParams as LayoutParams).apply {
                width = LayoutParams.MATCH_PARENT
                weight = 0f
            }
        }
    }
}
