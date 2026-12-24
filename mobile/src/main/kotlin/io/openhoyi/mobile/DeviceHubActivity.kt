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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import io.openhoyi.session.DeviceConnectionGate
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState

/**
 * Secondary Device Management Center workbench.
 *
 * Layout:
 * - Tablet landscape (`usableWidthDp >= 800`): Master-Detail split (324dp left tier list + weight=1 right detail).
 * - Phone / compact (`usableWidthDp < 800`): L1 tier list -> L2 single-device detail drill-down.
 *
 * Connection architecture boundary:
 * - Strictly preserves the 3 decoupled lifecycles:
 *   1) Core BLE (`NativeDeviceHub` + `DeviceAutoConnectOwner`)
 *   2) On-demand peripherals (`LabelPrintManager` 45s idle + `ShotPrintTransport` bonded-only SPP)
 *   3) Local LAN HTTP servers (`BeanShelfSyncOwner` + `OpenMcpOwner`)
 */
class DeviceHubActivity : ThemedActivity() {
    companion object {
        const val EXTRA_SECTION = "device_hub_section"
        const val EXTRA_OPEN_DETAIL = "device_hub_open_detail"
        private const val STATE_SECTION = "state_section"
        private const val STATE_PHONE_DETAIL = "state_phone_detail"
        private const val STATE_RAW_READBACK = "state_raw_readback"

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

    private lateinit var headerTitle: TextView
    private lateinit var headerSubtitle: TextView
    private lateinit var workspace: DeviceHubResponsiveLayout
    private lateinit var onDemandLockBanner: TextView

    private data class MasterRowViews(
        val section: DeviceHubSection,
        val container: LinearLayout,
        val badge: TextView,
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
        val initialRawReadback = savedInstanceState?.getBoolean(STATE_RAW_READBACK) ?: false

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

        val topBar = buildTopBar()
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            View(this).apply {
                setBackgroundColor(style.border)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(-1, style.dp(1)),
        )

        val masterContent = buildMasterPane()
        val detailHost = buildDetailHost(initialRawReadback)
        workspace = DeviceHubResponsiveLayout(
            context = this,
            style = style,
            masterContent = masterContent,
            detailContent = detailHost,
            onSplitChanged = { isSplit ->
                splitMode = isSplit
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
        if (::coffeePane.isInitialized) outState.putBoolean(STATE_RAW_READBACK, coffeePane.showRawReadback)
        super.onSaveInstanceState(outState)
    }

    private fun buildTopBar(): LinearLayout {
        val bar = style.column("device-hub/top-bar").apply {
            setPadding(style.dp(12), style.dp(10), style.dp(16), style.dp(10))
            protectRoundedBackdropContent(style.surface, 0, photoFill = wallpaperTint(style.surface))
        }
        val leftGroup = style.row().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = ImageView(this).apply {
            tag = "device-hub/action/back"
            setImageDrawable(HomeVisualIcon.drawable(this@DeviceHubActivity, "back", style.accent))
            contentDescription = getString(R.string.ui_back)
            scaleType = ImageView.ScaleType.CENTER
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                null,
                style.shape(Color.WHITE, radius = 12),
            )
            setOnClickListener { handleBackNavigation() }
        }
        headerTitle = style.text(getString(R.string.device_hub_title), TaskProductVisualStyle.section, "device-hub/header/title").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }
        headerSubtitle = style.text("", TaskProductVisualStyle.auxiliary, "device-hub/header/subtitle", secondary = true).apply {
            fontFeatureSettings = "tnum"
        }
        val titleStack = style.column().apply {
            addView(headerTitle, LinearLayout.LayoutParams(-1, -2))
            style.add(this, headerSubtitle, 2)
        }
        leftGroup.addView(backBtn, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(6) })
        leftGroup.addView(titleStack, LinearLayout.LayoutParams(0, -2, 1f))

        val actions = SettingsWrappingActions(this, style.dp(8))
        val scanBtn = style.button(Button(this), primary = true).apply {
            tag = "device-hub/action/scan"
            text = getString(R.string.device_hub_scan_action)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setPadding(style.dp(14), style.dp(6), style.dp(14), style.dp(6))
            HomeVisualIcon.buttonIcon(this, "bluetooth", iconSizeDp = 18, gapDp = 6)
            setOnClickListener { openBleScanDialog(null) }
        }
        val moreBtn = style.button(Button(this), outline = true).apply {
            tag = "device-hub/action/more"
            text = "···"
            contentDescription = getString(R.string.device_hub_more_desc)
            minWidth = style.dp(48)
            minimumWidth = style.dp(48)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            setOnClickListener { showServiceMenuDialog() }
        }
        actions.addView(scanBtn)
        actions.addView(moreBtn)

        bar.addView(visual.pair(leftGroup, actions, "device-hub/top-bar-pair", gapDp = 12), LinearLayout.LayoutParams(-1, -2))
        return bar
    }

    private fun buildMasterPane(): LinearLayout {
        val column = style.column("device-hub/master-list").apply {
            setPadding(style.dp(12), style.dp(12), style.dp(12), style.dp(16))
        }
        fun tierHeader(titleRes: Int, hintRes: Int, topDp: Int) {
            val head = style.column().apply {
                setPadding(style.dp(6), style.dp(topDp + 4), style.dp(6), style.dp(6))
                protectPhotoSection(style)
            }
            head.addView(
                style.text(getString(titleRes), TaskProductVisualStyle.Type(13, 700, 18), secondary = true),
                LinearLayout.LayoutParams(-1, -2),
            )
            head.addView(
                style.text(getString(hintRes), TaskProductVisualStyle.Type(12, 400, 16), secondary = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(1) },
            )
            column.addView(head, LinearLayout.LayoutParams(-1, -2))
        }

        fun addMasterRow(section: DeviceHubSection, iconKind: String, titleRes: Int) {
            val container = style.row("device-hub/master/${section.key}").apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(60)
                setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                keepOwnBackdropTreatment()
                isClickable = true
                isFocusable = true
                setOnClickListener { selectSection(section, openDetail = true) }
            }
            val iconFrame = FrameLayout(this).apply {
                background = style.shape(if (style.studio) style.page else style.selected, outline = true, radius = 10)
                addView(
                    HomeVisualIcon(this@DeviceHubActivity, iconKind, style.ink, strokeDp = 1.6f),
                    FrameLayout.LayoutParams(style.dp(20), style.dp(20), Gravity.CENTER),
                )
            }
            val body = style.column()
            val topLine = style.row().apply { gravity = Gravity.CENTER_VERTICAL }
            val nameView = style.text(getString(titleRes), TaskProductVisualStyle.Type(15, 550, 22))
            val badge = DeviceHubChrome.pill(style, "device-hub/master/${section.key}/badge")
            topLine.addView(nameView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
            topLine.addView(badge, LinearLayout.LayoutParams(-2, -2))

            val meta = style.text("", TaskProductVisualStyle.Type(12, 400, 18), "device-hub/master/${section.key}/meta", secondary = true).apply {
                fontFeatureSettings = "tnum"
            }
            body.addView(topLine, LinearLayout.LayoutParams(-1, -2))
            body.addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(2) })

            container.addView(iconFrame, LinearLayout.LayoutParams(style.dp(36), style.dp(36)).apply { marginEnd = style.dp(10) })
            container.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
            column.addView(container, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
            masterRows[section] = MasterRowViews(section, container, badge, meta)
        }

        // Tier 1: Core BLE
        tierHeader(R.string.device_hub_tier_core_ble, R.string.device_hub_tier_core_ble_hint, topDp = 0)
        addMasterRow(DeviceHubSection.COFFEE, "coffeeMachine", R.string.home_coffee)
        addMasterRow(DeviceHubSection.SCALE, "scale", R.string.scale_title)

        // Tier 2: On-Demand Peripherals
        tierHeader(R.string.device_hub_tier_on_demand, R.string.device_hub_tier_on_demand_hint, topDp = 8)
        onDemandLockBanner = DeviceHubChrome.banner(this, style, warning, "device-hub/master/on-demand-lock", isWarning = true).apply {
            text = getString(R.string.device_hub_tier_on_demand_lock_hint)
            visibility = View.GONE
        }
        column.addView(onDemandLockBanner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(8) })
        addMasterRow(DeviceHubSection.LABEL_PRINTER, "print", R.string.label_printer_settings_section)
        addMasterRow(DeviceHubSection.RECEIPT_PRINTER, "history", R.string.device_hub_receipt_short_title)

        // Tier 3: LAN Services
        tierHeader(R.string.device_hub_tier_lan, R.string.device_hub_tier_lan_hint, topDp = 8)
        addMasterRow(DeviceHubSection.BEANSHELF, "retry", R.string.beanshelf_sync_section)
        addMasterRow(DeviceHubSection.OPEN_MCP, "link", R.string.open_mcp_section)

        return column
    }

    private fun buildDetailHost(initialRawReadback: Boolean): FrameLayout {
        val host = FrameLayout(this).apply {
            tag = "device-hub/detail-host"
            setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(20))
        }
        fun detailPane(section: DeviceHubSection): LinearLayout =
            style.column("device-hub/detail/${section.key}").apply {
                visibility = View.GONE
                detailContainers[section] = this
                host.addView(this, FrameLayout.LayoutParams(-1, -2))
            }

        coffeePane = CoffeeDetailPane(this, visual, detailPane(DeviceHubSection.COFFEE), initialRawReadback)
        scalePane = ScaleDetailPane(this, visual, detailPane(DeviceHubSection.SCALE))
        labelPane = LabelPrinterDetailPane(this, visual, detailPane(DeviceHubSection.LABEL_PRINTER))
        receiptPane = ReceiptPrinterDetailPane(this, visual, detailPane(DeviceHubSection.RECEIPT_PRINTER))
        beanShelfHandle = beanShelfSyncCardBinder.attach(this, detailPane(DeviceHubSection.BEANSHELF), visual, ::trackDialog)
        openMcpHandle = openMcpCardBinder.attach(this, detailPane(DeviceHubSection.OPEN_MCP), visual, ::trackDialog)
        listOf("settings/sync/card" to DeviceHubSection.BEANSHELF, "settings/mcp/card" to DeviceHubSection.OPEN_MCP).forEach { (cardTag, section) ->
            detailContainers[section]?.findViewWithTag<View>(cardTag)?.apply {
                keepOwnBackdropTreatment()
                DeviceHubChrome.applySurface(this, style, photoMode)
            }
        }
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
            val selected = section == selectedSection
            row.container.isSelected = selected
            val fill = when {
                selected && photoMode -> wallpaperTint(style.surface, 188)
                selected -> style.selected
                photoMode -> wallpaperTint(style.surface, 108)
                else -> style.surface
            }
            val borderColor = if (selected) style.ink else style.border
            val bg = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = style.dp(14).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), borderColor)
            }
            row.container.background = RippleDrawable(
                ColorStateList.valueOf(style.selected),
                bg,
                style.shape(Color.WHITE, radius = 14),
            )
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
        if (inPhoneDetail) {
            DeviceHubChrome.updateText(headerSubtitle, getString(R.string.device_hub_back_overview))
        }
    }

    private fun applyPhotoPresentation() {
        applySelectionUi()
        if (::coffeePane.isInitialized) coffeePane.setPhotoMode(photoMode)
        if (::scalePane.isInitialized) scalePane.setPhotoMode(photoMode)
        if (::labelPane.isInitialized) labelPane.setPhotoMode(photoMode)
        if (::receiptPane.isInitialized) receiptPane.setPhotoMode(photoMode)
        listOf("settings/sync/card" to DeviceHubSection.BEANSHELF, "settings/mcp/card" to DeviceHubSection.OPEN_MCP).forEach { (cardTag, section) ->
            detailContainers[section]?.findViewWithTag<View>(cardTag)?.let { card ->
                DeviceHubChrome.applySurface(card, style, photoMode)
            }
        }
    }

    private fun sectionTitle(section: DeviceHubSection): String = getString(
        when (section) {
            DeviceHubSection.COFFEE -> R.string.home_coffee
            DeviceHubSection.SCALE -> R.string.scale_title
            DeviceHubSection.LABEL_PRINTER -> R.string.label_printer_settings_section
            DeviceHubSection.RECEIPT_PRINTER -> R.string.device_hub_receipt_title
            DeviceHubSection.BEANSHELF -> R.string.beanshelf_sync_section
            DeviceHubSection.OPEN_MCP -> R.string.open_mcp_section
        },
    )

    internal fun refreshAll() {
        if (!::headerSubtitle.isInitialized) return
        val svc = service
        val snapshot = svc?.snapshot
        val extractionActive = isExtractionActive(svc)

        val coffeeState = snapshot?.coffeeState ?: DeviceState.DISCONNECTED
        val scaleState = snapshot?.scaleState ?: DeviceState.DISCONNECTED
        val scaleBattery = if (scaleState == DeviceState.READY) {
            svc?.settingsScaleBatteryAt(MobileMonotonicClock.elapsedRealtime())
        } else null

        val labelSettings = app.labelPrinters.preferences.current()
        val labelSnap = latestLabelSnap ?: app.labelPrinters.snapshot
        val receiptRaw = getSharedPreferences("shot_print_preferences", MODE_PRIVATE)
        val receiptOptions = ShotPrintPreferences(object : ShotPrintPreferences.Storage {
            override fun read(key: String): String? = receiptRaw.getString(key, null)
            override fun write(values: Map<String, String?>): Boolean = false
        }).current()

        val bs = latestBeanShelfState
        val mcp = latestOpenMcpState
        val summary = DeviceHubSummaryCalculator.compute(
            DeviceHubSummaryInput(
                coffeeState = coffeeState,
                scaleState = scaleState,
                scaleBatteryPercent = scaleBattery,
                labelBound = labelSettings.isBound,
                labelConnected = labelSnap.isConnected,
                receiptBound = !receiptOptions.printerAddress.isNullOrBlank(),
                beanShelfRunning = bs?.running == true,
                beanShelfPendingPairCount = bs?.pendingPairRequests?.size ?: 0,
                openMcpRunning = mcp?.running == true,
                openMcpPendingPairCount = mcp?.pendingPairRequests?.size ?: 0,
                openMcpPendingProposalCount = mcp?.pendingProposals?.size ?: 0,
                extractionActive = extractionActive,
            ),
        )

        if (splitMode || !phoneShowingDetail) {
            DeviceHubChrome.updateText(
                headerSubtitle,
                getString(
                    R.string.device_hub_summary_line,
                    summary.coreBleOnlineCount,
                    summary.configuredPrinterCount,
                    summary.lanRunningCount,
                ),
            )
        }
        onDemandLockBanner.visibility = if (extractionActive) View.VISIBLE else View.GONE

        // Update master rows
        masterRows[DeviceHubSection.COFFEE]?.let { row ->
            val ready = coffeeState == DeviceState.READY
            DeviceHubChrome.updateText(row.badge, DeviceStatusText.coffeeLabel(this, coffeeState, snapshot?.coffeeFailure))
            DeviceHubChrome.stylePill(
                row.badge,
                style,
                warning,
                when {
                    ready -> DeviceHubChrome.PillTone.LIVE
                    coffeeState == DeviceState.FAILED || coffeeState == DeviceState.UNSUPPORTED -> DeviceHubChrome.PillTone.DANGER
                    TaskShellDeviceStatus.connecting(coffeeState) -> DeviceHubChrome.PillTone.WARN
                    else -> DeviceHubChrome.PillTone.NEUTRAL
                },
            )
            val fw = svc?.coffeeFirmware?.let { "v${it.major}.${it.minor}.${it.patch}" }
            val metaText = if (ready && fw != null) {
                getString(R.string.device_hub_coffee_firmware_badge, fw)
            } else {
                getString(
                    if (app.autoConnect.enabled(DeviceRole.COFFEE)) R.string.device_hub_coffee_auto_on_meta
                    else R.string.device_hub_coffee_auto_off_meta,
                )
            }
            DeviceHubChrome.updateText(row.meta, metaText)
        }

        masterRows[DeviceHubSection.SCALE]?.let { row ->
            val ready = scaleState == DeviceState.READY
            val badgeText = when {
                ready && scaleBattery != null -> "$scaleBattery%"
                else -> DeviceStatusText.scaleLabel(this, scaleState, snapshot?.scaleNonGramUnit)
            }
            DeviceHubChrome.updateText(row.badge, badgeText)
            DeviceHubChrome.stylePill(
                row.badge,
                style,
                warning,
                when {
                    ready && summary.scaleLowBattery -> DeviceHubChrome.PillTone.DANGER
                    ready -> DeviceHubChrome.PillTone.LIVE
                    TaskShellDeviceStatus.connecting(scaleState) -> DeviceHubChrome.PillTone.WARN
                    else -> DeviceHubChrome.PillTone.NEUTRAL
                },
            )
            val protoId = getSharedPreferences(DeviceAutoConnectPreferences.PREFS_NAME, MODE_PRIVATE).getString("scaleProtocol", null)
            val protoName = DeviceHubRouting.scaleProtocolDisplayName(protoId)
                ?: getString(R.string.device_hub_tile_scale_default_model)
            DeviceHubChrome.updateText(row.meta, protoName)
        }

        masterRows[DeviceHubSection.LABEL_PRINTER]?.let { row ->
            when {
                extractionActive -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_printer_locked))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.WARN)
                }
                labelSnap.isConnected -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_label_badge_connected))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.LIVE)
                }
                labelSettings.isBound -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_label_badge_standby))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
                }
                else -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_label_badge_unbound))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
                }
            }
            val metaText = if (labelSettings.isBound) {
                getString(
                    R.string.device_hub_label_meta_density,
                    labelSettings.boundModelHint ?: labelSettings.boundName ?: "T50 Pro",
                    labelSettings.densityPreset,
                )
            } else {
                getString(R.string.device_hub_label_meta_unbound)
            }
            DeviceHubChrome.updateText(row.meta, metaText)
        }

        masterRows[DeviceHubSection.RECEIPT_PRINTER]?.let { row ->
            when {
                extractionActive -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_printer_locked))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.WARN)
                }
                !receiptOptions.printerAddress.isNullOrBlank() -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_receipt_badge_spp))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
                }
                else -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_receipt_badge_unbound))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
                }
            }
            val metaText = if (!receiptOptions.printerName.isNullOrBlank()) {
                getString(R.string.device_hub_receipt_meta, receiptOptions.printerName, receiptOptions.paper.key)
            } else {
                getString(R.string.device_hub_receipt_meta_unbound)
            }
            DeviceHubChrome.updateText(row.meta, metaText)
        }

        masterRows[DeviceHubSection.BEANSHELF]?.let { row ->
            val pending = bs?.pendingPairRequests?.size ?: 0
            val port = bs?.boundPort?.takeIf { it > 0 }
                ?: beanShelfSyncDefaultPort(bs?.serverAppId ?: packageName, BuildConfig.MOCK_MODE)
            when {
                pending > 0 -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_lan_pending, pending))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.WARN)
                }
                bs?.running == true -> {
                    DeviceHubChrome.updateText(row.badge, ":$port")
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.LIVE)
                }
                else -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_lan_off))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
                }
            }
            val metaText = if (bs?.running == true) {
                getString(R.string.device_hub_beanshelf_meta_running, bs.pairedDevices.size)
            } else {
                getString(R.string.device_hub_beanshelf_meta_off)
            }
            DeviceHubChrome.updateText(row.meta, metaText)
        }

        masterRows[DeviceHubSection.OPEN_MCP]?.let { row ->
            val proposals = mcp?.pendingProposals?.size ?: 0
            val pendingPairs = mcp?.pendingPairRequests?.size ?: 0
            val port = mcp?.boundPort?.takeIf { it > 0 }
                ?: openMcpDefaultPort(mcp?.serverAppId ?: packageName, BuildConfig.MOCK_MODE)
            when {
                proposals > 0 -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_lan_proposals, proposals))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.WARN)
                }
                pendingPairs > 0 -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_lan_pending, pendingPairs))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.WARN)
                }
                mcp?.running == true -> {
                    DeviceHubChrome.updateText(row.badge, ":$port")
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.LIVE)
                }
                else -> {
                    DeviceHubChrome.updateText(row.badge, getString(R.string.device_hub_tile_lan_off))
                    DeviceHubChrome.stylePill(row.badge, style, warning, DeviceHubChrome.PillTone.NEUTRAL)
                }
            }
            val metaText = if (mcp?.running == true) {
                getString(R.string.device_hub_mcp_meta_running, mcp.activeSseCount, mcp.authorizedClients.size)
            } else {
                getString(R.string.device_hub_mcp_meta_off)
            }
            DeviceHubChrome.updateText(row.meta, metaText)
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
        val panel = DeviceHubChrome.subPanel(style, "device-hub/service-menu/panel")
        val fgPill = DeviceHubChrome.pill(style, "device-hub/service-menu/fg-pill").apply {
            text = getString(if (running) R.string.device_hub_service_fg_running else R.string.device_hub_service_fg_stopped)
            DeviceHubChrome.stylePill(
                this,
                style,
                warning,
                if (running) DeviceHubChrome.PillTone.LIVE else DeviceHubChrome.PillTone.NEUTRAL,
            )
        }
        panel.addView(
            DeviceHubChrome.kvRow(
                visual,
                getString(R.string.device_hub_service_fg_title),
                getString(R.string.device_hub_service_fg_desc),
                fgPill,
                "device-hub/service-menu/fg-row",
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        style.divider(panel, 8, 8)

        var menuDialog: AlertDialog? = null
        val exportActions = SettingsWrappingActions(this, style.dp(8))
        val shareBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.settings_hig_share_zip)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
            setOnClickListener {
                menuDialog?.dismiss()
                shareDiagnosticZip()
            }
        }
        val saveBtn = style.button(Button(this), outline = true).apply {
            text = getString(R.string.settings_hig_export_zip)
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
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
        style.divider(panel, 8, 8)

        val shutdownBtn = style.button(Button(this), outline = true).apply {
            tag = "device-hub/service-menu/shutdown"
            text = getString(R.string.home_shutdown)
            setTextColor(getColor(R.color.mobile_danger))
            minHeight = style.dp(48)
            minimumHeight = style.dp(48)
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
 * Responsive Master-Detail (`usableWidthDp >= 800`, 324dp left rail + weight=1 right detail)
 * vs. single-column L1 -> L2 drill-down (`usableWidthDp < 800`), preserving child Views across resizes.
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
        addView(masterContent, LayoutParams(-1, -2))
    }
    private val divider = View(context).apply {
        setBackgroundColor(style.border)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val detailScroll = ScrollView(context).apply {
        tag = "device-hub/detail-scroll"
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        addView(detailContent, LayoutParams(-1, -2))
    }

    private var split: Boolean? = null
    private var phoneShowingDetail = false

    init {
        orientation = HORIZONTAL
        addView(masterScroll, LayoutParams(style.dp(324), -1))
        addView(divider, LayoutParams(style.dp(1), -1))
        addView(detailScroll, LayoutParams(0, -1, 1f))
    }

    fun setPhoneShowingDetail(showDetail: Boolean) {
        phoneShowingDetail = showDetail
        applyVisibility()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthPx = MeasureSpec.getSize(widthMeasureSpec)
        val usableDp = (widthPx / resources.displayMetrics.density).toInt()
        val nextSplit = DeviceHubRouting.usesSplitPane(usableDp)
        if (split != nextSplit) {
            split = nextSplit
            applyVisibility()
            onSplitChanged(nextSplit)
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
                width = style.dp(324)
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
