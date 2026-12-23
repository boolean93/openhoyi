package io.openhoyi.mobile

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment

/** The app settings tab owns its controls and listeners while the host owns its service binding. */
class AppSettingsFragment : Fragment() {
    companion object {
        internal const val CURVE_IMPORT_GUIDE_URL = "https://boolean93.github.io/openhoyi/import-official-curves.html"
    }
    internal var appearanceCard: AppThemePreferencesCard? = null
        private set
    internal val themeCheckBox get() = checkNotNull(appearanceCard).themeCheckBox
    internal val themeError get() = checkNotNull(appearanceCard).themeError
    internal var appearanceWrite: (Boolean) -> Boolean
        get() = checkNotNull(appearanceCard).writeDark
        set(value) { checkNotNull(appearanceCard).writeDark = value }
    private var shortcutToggle: Switch? = null
    private var updatingShortcut = false
    private var stopShortcutPreferenceObserver: (() -> Unit)? = null
    private var shortcutError: TextView? = null
    private var shortcutRetry: android.widget.Button? = null
    private fun refreshShortcutChoice() {
        val prefs = ShortcutStartPreferences(requireContext())
        updatingShortcut = true
        val checked = prefs.read().startsOnTap
        if (shortcutToggle?.isChecked != checked) shortcutToggle?.isChecked = checked
        updatingShortcut = false
        shortcutError?.visibility = if (prefs.suppressed) View.VISIBLE else View.GONE
        shortcutRetry?.visibility = if (prefs.suppressed) View.VISIBLE else View.GONE
    }
    private var machineControls: MachineSettingsControls? = null
    private var document: SettingsDocumentLayout? = null
    private var documentState: Bundle? = null
    private var pendingSection: String? = null
    private var machineState: Bundle? = null
    private var deviceControls: SettingsDeviceControls? = null
    private var unobserveLabelPrinter: (() -> Unit)? = null
    private var beanShelfSyncCard: BeanShelfSyncSettingsHandle? = null
    private var openMcpCard: OpenMcpSettingsHandle? = null
    private var diagnosticState: TextView? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isNotEmpty() && result.values.all { it }) {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)manualBleScanAgain() else deviceControls?.resumeScan()
        }
        else deviceControls?.error(getString(R.string.home_permission_required))
    }
    private val bluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)manualBleScanAgain() else deviceControls?.resumeScan()
        }
        else deviceControls?.error(getString(R.string.coffee_guide_bluetooth_required))
    }
    private fun manualBleScanAgain() {
        context?.let { android.widget.Toast.makeText(it,R.string.manual_real_ble_scan_again,android.widget.Toast.LENGTH_SHORT).show() }
    }
    fun openSection(key: String) { val current=document;if(current==null)pendingSection=key else current.navigate(key) }
    override fun onSaveInstanceState(outState: Bundle) {
        document?.save(outState)
        communitySponsorCard?.save(outState)
        machineControls?.let { controls -> machineState = Bundle().also { controls.save(it) } }
        outState.putBundle("machineControls", machineState)
        super.onSaveInstanceState(outState)
    }
    private var updateCard: ReleaseUpdateCard? = null
    private var communitySponsorCard: AboutCommunitySponsorCard? = null
    private var backupCard: AppBackupCard? = null
    private var diagnosticStorageCard: DiagnosticStorageCard? = null
    private var feedbackCard: BrewFeedbackPreferencesCard? = null
    private var fontSizeCard: AppFontSizePreferencesCard? = null
    private var languageCard: AppLanguagePreferencesCard? = null
    private var navigationVisibilityCard: NavigationVisibilityPreferencesCard? = null
    private var exportStatus: TextView? = null
    private var shareExportAction: Button? = null
    private var shareExportBusy = false
    private var exportGeneration = 0L
    private fun showExportStatus(message: String, failed: Boolean) {
        exportStatus?.apply {
            text = message
            setTextColor(requireContext().getColor(if (failed) R.color.mobile_danger else R.color.mobile_text))
            visibility = View.VISIBLE
        }
    }
    private var service: MobileService? = null
    private val refreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshCapabilities = object : Runnable {
        override fun run() { serviceObserver(service); refreshHandler.postDelayed(this, 500) }
    }
    private var scaleCapabilities: TextView? = null
    private val serviceObserver: (MobileService?) -> Unit = {
        service = it
        deviceControls?.render(it)
        fun badge(state: String?): String? = SettingsOperationFeedback.badge(state)?.let(::getString)
        document?.setStatus("machine",badge(it?.machineSettingStatusState?.name))
        document?.setStatus("schedule",badge(it?.scheduleWriteState?.name))
        document?.setStatus("maintenance",badge(it?.cupResetState?.name))
        val current = it?.snapshot
        val diagnosticText = listOf(
            FirmwarePresentation(requireContext()).describe(it?.coffeeFirmware, current?.coffeeState ?: io.openhoyi.session.DeviceState.DISCONNECTED, BuildConfig.MOCK_MODE, current?.coffeeFailure),
            MachineAlarms(requireContext()).describe(current?.alarmBits, current?.alarmAt, android.os.SystemClock.elapsedRealtime())
        ).joinToString("\n")
        diagnosticState?.let { view -> if(view.text.toString()!=diagnosticText)view.text=diagnosticText }
        val snapshot = it?.snapshot
        val realScale = !BuildConfig.MOCK_MODE || it?.isFirmwareVmActive == true
        val actual = snapshot?.scaleCapabilities?.takeIf { snapshot.scaleState == io.openhoyi.session.DeviceState.READY && realScale }
        val capabilitiesText = ScaleCapabilityPresentation.detailLines(
            context = requireContext(),
            capabilities = actual,
            evidence = snapshot?.scaleObservation?.evidence,
            disconnectedAsNoDevice = false,
            nonGramUnit = snapshot?.scaleNonGramUnit?.takeIf { realScale },
        )
        scaleCapabilities?.let {view->if(view.text.toString()!=capabilitiesText)view.text=capabilitiesText}
    }
    private val export = registerForActivityResult(object : ActivityResultContracts.CreateDocument("application/zip") {
        override fun createIntent(context: android.content.Context, input: String): Intent =
            super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
    }) { uri ->
        if (uri != null) {
            val generation = ++exportGeneration
            shareExportBusy = false
            shareExportAction?.isEnabled = true
            (requireActivity().application as MobileApplication).export(uri) { message, failed ->
                if (generation == exportGeneration && isAdded) {
                    showExportStatus(message, failed)
                }
            }
        }
    }
    private val backupExport = registerForActivityResult(object : ActivityResultContracts.CreateDocument("application/zip") {
        override fun createIntent(context: android.content.Context, input: String): Intent =
            super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
    }) { uri -> backupCard?.onExportDestinationSelected(uri) }
    private val backupImport = registerForActivityResult(object : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: android.content.Context, input: Array<String>): Intent =
            super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
    }) { uri -> backupCard?.onImportSourceSelected(uri) }
    private val backupAutoFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        backupCard?.onAutoFolderSelected(uri)
    }

    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val activity = requireActivity() as MainActivity
        val visual = SettingsVisualStyle(activity)
        val style = visual.palette
        val root = SettingsDocumentLayout(activity, state ?: documentState).also { document=it }
        val ai = root.section("ai", getString(R.string.ai_title))
        style.add(ai, AiSettingsCard.create(activity, style).also { it.markSettingsGroupMaterial(style, raiseOnWide = false) })
        val sections = linkedMapOf(
            "devices" to root.section("devices", getString(R.string.home_device_connection)),
            "machine" to root.section("machine", getString(R.string.settings_section_machine)),
            "schedule" to root.section("schedule", getString(R.string.settings_section_schedule)),
            "scale" to root.section("scale", getString(R.string.scale_title)),
            "printer" to root.section("printer", getString(R.string.label_printer_settings_section)),
            "sync" to root.section("sync", getString(R.string.beanshelf_sync_section)),
            "mcp" to root.section("mcp", getString(R.string.open_mcp_section)),
            "shortcuts" to root.section("shortcuts", getString(R.string.shortcut_start_settings_title)),
            "recipe-dock" to root.section("recipe-dock", getString(R.string.settings_category_extraction_dock)),
            "chart" to root.section("chart", getString(R.string.fixed_chart_section)),
            "stage-overlay" to root.section("stage-overlay", getString(R.string.settings_live_stage_recipe_title)),
            "appearance" to root.section("appearance", getString(R.string.settings_appearance_language)),
            "feedback" to root.section("feedback", getString(R.string.settings_section_feedback)),
            "maintenance" to root.section("maintenance", getString(R.string.settings_section_maintenance)),
            "about" to root.section("about", getString(R.string.settings_section_about)))
        val scanSection = root.arrangeDeviceOverview()
        val diagnostics = sections.getValue("maintenance")
        val cupGroup = style.column()
        val serviceGroup = style.column()
        val cupDetails = root.disclosure(cupGroup, "cups", getString(R.string.machine_settings_cups_title), flat = true)
        val maintenanceDetails = root.disclosure(serviceGroup, "maintenance",
            getString(R.string.settings_hig_diagnostic_storage), flat = true)

        val connectionControls = SettingsDeviceControls(activity, visual, { permissions.launch(it) }, {
            bluetooth.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }).also { controls ->
            controls.errorChanged={ failed->document?.setStatus("devices",if(failed)getString(R.string.settings_state_unknown) else null) }
        }
        deviceControls = connectionControls
        val scale = connectionControls.create(sections.getValue("devices"), scanSection, sections.getValue("scale"))
        unobserveLabelPrinter?.invoke()
        unobserveLabelPrinter = LabelPrinterSettingsCard.attach(activity, sections.getValue("printer"), style) {
            permissions.launch(it)
        }
        beanShelfSyncCard?.close()
        beanShelfSyncCard = beanShelfSyncCardBinder.attach(activity, sections.getValue("sync"), visual)
        openMcpCard?.close()
        openMcpCard = openMcpCardBinder.attach(activity, sections.getValue("mcp"), visual)
        visual.divider(scale)
        scale.getChildAt(scale.childCount - 1).tag = "settings/devices/scale-separator"
        machineState = state?.getBundle("machineControls") ?: machineState
        val machine = sections.getValue("machine")
        val machineSummary = style.text("", TaskProductVisualStyle.auxiliary, "settings-machine-summary").apply {
            setPadding(style.dp(10), style.dp(4), style.dp(10), style.dp(4))
            setTextColor(style.accent)
            background = style.shape(style.selected, radius = 9)
            isFocusable = true
            setOnClickListener { machineControls?.refreshReadback() }
        }
        val machineHeaderActions = root.machineStatus(machineSummary)
        machineControls=MachineSettingsControls(activity).also {
            it.openSection = { key -> root.navigate(key) }
            it.statusChanged = { value ->
                if (machineSummary.text.toString() != value) machineSummary.text = value
                machineSummary.visibility = if (value.isBlank()) View.GONE else View.VISIBLE
            }
            it.cupCountChanged = { value -> root.setDisclosureValue("cups", value) }
            it.create(machine,machineState,embedded=true,documentSections=sections + ("maintenance" to cupDetails))
            it.attachReadbackAction(machineHeaderActions)
        }
        scaleCapabilities=style.text(getString(R.string.scale_capability_no_device),
            TaskProductVisualStyle.auxiliary, "settings/devices/scale-capabilities", secondary = true)
        val prefs = activity.getSharedPreferences("scale_tool", android.content.Context.MODE_PRIVATE)
        val scalePrecision = HoyiSwitch(activity).apply {
            text = getString(R.string.scale_precision_short)
            isChecked = prefs.getBoolean("one_decimal", false)
            visual.switch(this, 48)
            tag = "product/settings/scale/precision"
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("one_decimal", checked).apply() }
        }.also(scale::addView)
        val scaleDetails = root.disclosure(scale, "scale", getString(R.string.settings_category_scale_capabilities))
        scaleCapabilities?.let { style.add(scaleDetails, it) }
        style.add(scaleDetails, style.text(getString(R.string.scale_precision_off_hint), TaskProductVisualStyle.auxiliary, secondary = true))
        val scaleTool = HoyiUi.button(activity, scale, getString(R.string.settings_category_scale_tool)) { activity.openScaleFromSettings() }
        val scaleGuide = scale.findViewWithTag<android.widget.Button>("settings/details/scale/action")
        root.presentDeviceMaterial = connectionControls::presentCardMaterial
        root.presentDeviceWidth = { wide, heading ->
            connectionControls.presentTablet(wide, heading, scalePrecision, scaleGuide, scaleTool)
        }
        listOf(R.string.scale_timer_title to R.string.scale_timer_help, R.string.scale_operation_limits to R.string.scale_active_guard,
            R.string.scale_protocol_support to R.string.scale_offline_evidence).forEach { (title, detail) ->
            style.add(scaleDetails,style.text(getString(title),TaskProductVisualStyle.action),16)
            style.add(scaleDetails,style.text(getString(detail),TaskProductVisualStyle.auxiliary,secondary=true),8)
        }
        val shortcutSection = sections.getValue("shortcuts")
        val shortcutPreferences = ShortcutStartPreferences(activity)
        shortcutToggle = HoyiSwitch(activity).apply {
            text = getString(R.string.shortcut_start_setting)
            isChecked = shortcutPreferences.read().startsOnTap
            tag = "product/settings/shortcuts/direct-start"
            visual.switch(this, 52)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingShortcut) {
                    activity.revokeShortcutStart()
                    if (!shortcutPreferences.choose(checked)) {
                        android.widget.Toast.makeText(activity, R.string.shortcut_start_save_failed, android.widget.Toast.LENGTH_LONG).show()
                    }
                    refreshShortcutChoice()
                }
            }
        }.also { shortcutSection.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        shortcutError = style.text(getString(R.string.shortcut_start_save_failed_detail),
            TaskProductVisualStyle.auxiliary, "product/settings/shortcuts/error").apply {
            setTextColor(activity.getColor(R.color.mobile_danger)); visibility = View.GONE
        }.also { style.add(shortcutSection, it, 8) }
        shortcutRetry = HoyiUi.button(activity, shortcutSection, getString(R.string.shortcut_start_retry_off)) {
            activity.revokeShortcutStart()
            if (!shortcutPreferences.choose(false)) {
                android.widget.Toast.makeText(activity, R.string.shortcut_start_save_failed, android.widget.Toast.LENGTH_LONG).show()
            }
            refreshShortcutChoice()
        }.apply { tag = "product/settings/shortcuts/retry"; visibility = View.GONE }
        root.brewingRow("shortcuts", R.string.shortcut_start_setting, R.string.settings_category_shortcut_hint, requireNotNull(shortcutToggle))
        val dockPreference = ExtractionDockPreference(activity)
        val dockToggle = HoyiSwitch(activity).apply {
            isChecked = dockPreference.enabled
            tag = "product/settings/recipe-dock/enabled"
            visual.switch(this, 52)
            setOnCheckedChangeListener { _, checked -> dockPreference.enabled = checked }
        }.also { sections.getValue("recipe-dock").addView(it, LinearLayout.LayoutParams(-1, -2)) }
        root.brewingRow("recipe-dock", R.string.settings_category_extraction_dock,
            R.string.settings_category_extraction_dock_hint, dockToggle)
        val chartSection = sections.getValue("chart")
        val chartPreferences = activity.getSharedPreferences(FixedChartAxes.PREFERENCES, android.content.Context.MODE_PRIVATE)
        val chartTime = visual.action(Button(activity), icon = "chevron", atEnd = true).apply {
            tag = "product/settings/chart/initial-time"
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener {
                if (childFragmentManager.findFragmentByTag(FixedChartInitialTimeDialog.TAG) == null) {
                    FixedChartInitialTimeDialog().showNow(childFragmentManager, FixedChartInitialTimeDialog.TAG)
                }
            }
        }
        fun refreshChartTime() {
            chartTime.text = getString(R.string.fixed_chart_initial_time_value,
                getString(R.string.fixed_chart_initial_time), FixedChartAxes.readInitialTimeSeconds(chartPreferences))
        }
        refreshChartTime()
        childFragmentManager.setFragmentResultListener(FixedChartInitialTimeDialog.TAG, viewLifecycleOwner) { _, _ ->
            refreshChartTime()
        }
        val chartToggle = HoyiSwitch(activity).apply {
            text = getString(R.string.fixed_chart_axes)
            isChecked = chartPreferences.getBoolean(FixedChartAxes.KEY, FixedChartAxes.DEFAULT)
            tag = "product/settings/chart/fixed-axes"
            visual.switch(this, 52)
            chartTime.isEnabled = isChecked
            setOnCheckedChangeListener { _, checked ->
                chartPreferences.edit().putBoolean(FixedChartAxes.KEY, checked).apply()
                chartTime.isEnabled = checked
            }
        }.also { chartSection.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        root.brewingRow("chart", R.string.fixed_chart_axes, R.string.settings_category_axes_hint, chartToggle)
        style.add(chartSection, chartTime)
        val stageRecipePreference = LiveStageRecipePreference(activity)
        val stageRecipeToggle = HoyiSwitch(activity).apply {
            isChecked = stageRecipePreference.enabled
            tag = "product/settings/chart/stage-recipe-overlay"
            visual.switch(this, 52)
            setOnCheckedChangeListener { _, checked -> stageRecipePreference.enabled = checked }
        }.also { sections.getValue("stage-overlay").addView(it, LinearLayout.LayoutParams(-1, -2)) }
        root.brewingRow("stage-overlay", R.string.settings_live_stage_recipe_title,
            R.string.settings_live_stage_recipe_hint, stageRecipeToggle)
        val theme = sections.getValue("appearance")
        appearanceCard = AppThemePreferencesCard(activity, theme, visual, inlineSwatches = true) { activity.recreate() }
        addBackgroundSettingsRow(activity, theme, visual, inlinePresets = true)
        settingsDivider(activity, theme, visual)
        val language = settingsAppearanceSurface(style)
        val type = settingsAppearanceSurface(style)
        style.add(theme, SettingsColumns(activity, style, language, type, org.json.JSONObject(), firstFraction = .5f,
            minimumFirstWidth = { style.dp(235) }, minimumSecondWidth = { style.dp(235) }))
        languageCard = AppLanguagePreferencesCard(activity, language, embedded = true, visual = visual, noteBelowRow = false) {
            service?.refreshNotificationDisplay(); activity.recreate()
        }
        fontSizeCard = AppFontSizePreferencesCard(activity, type, visual) { activity.recreate() }
        navigationVisibilityCard = NavigationVisibilityPreferencesCard(activity, theme, visual, embedded = true)
        feedbackCard = BrewFeedbackPreferencesCard(activity, sections.getValue("feedback"), visual, grouped = true).also {
            root.brewingRow("feedback", R.string.settings_hig_feedback_complete, null, it.enabledSwitch)
        }
        val info = sections.getValue("about")
        // Update controls remain immediately reachable from the existing about deep link.
        val aboutCard = style.column("product/settings/app/about/card").apply {
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12))
            background = style.shape(style.surface, true, 16)
            markSettingsGroupMaterial(style)
        }
        style.add(info, aboutCard, 4)
        style.add(aboutCard, style.text(getString(R.string.settings_category_update), TaskProductVisualStyle.action))
        updateCard = ReleaseUpdateCard(activity, aboutCard, visual)
        communitySponsorCard = AboutCommunitySponsorCard(activity, info, visual, savedState = state)
        val aboutDetails = style.column()
        val website = style.button(Button(activity)).apply {
            text = getString(R.string.settings_project_home)
            tag = "product/settings/app/project-home"
            asTaskTextAction()
            minimumHeight = style.dp(48)
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://boolean93.github.io/openhoyi/")))
                } catch (_: android.content.ActivityNotFoundException) {
                    android.widget.Toast.makeText(activity, R.string.settings_project_open_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        val guide = style.action(aboutDetails, getString(R.string.settings_curve_import_guide),
            "product/settings/app/curve-import-guide", top = 0) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(CURVE_IMPORT_GUIDE_URL)))
            } catch (_: android.content.ActivityNotFoundException) {
                android.widget.Toast.makeText(activity, R.string.settings_project_open_failed, android.widget.Toast.LENGTH_LONG).show()
            }
        }.apply { asTaskTextAction(); gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        aboutDetails.removeView(guide)
        val projectLinks = SettingsColumns(activity, style, website, guide, org.json.JSONObject(),
            firstFraction = .5f, minimumFirstWidth = { style.dp(160) }, minimumSecondWidth = { style.dp(160) },
            stackGapDp = 0).apply { tag = "settings/about/project-links" }
        style.add(info, projectLinks, 6)
        backupCard = AppBackupCard(
            activity = activity,
            parent = diagnostics,
            visual = visual,
            launchExportPicker = { suggestedName -> backupExport.launch(suggestedName) },
            launchImportPicker = { backupImport.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
            launchFolderPicker = { backupAutoFolder.launch(null) },
            isRestoreBlocked = { service?.isBusyForBackup() == true },
        )
        val diagnosticsCard = style.column("settings/maintenance/diagnostics-card").apply {
            background = style.shape(style.surface, radius = 12)
            markSettingsGroupMaterial(style)
            setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(10))
        }
        style.add(diagnostics, diagnosticsCard, 10)
        MockBleSameIdQaRow.attach(activity, diagnosticsCard, style)
        MockFirmwareVm.attachSettingsRow(activity, diagnosticsCard, style)
        MockScaleBatteryQa.attachSettingsRow(activity, diagnosticsCard, style)
        diagnosticState = style.text("", TaskProductVisualStyle.auxiliary,
            "product/settings/app/diagnostic-state", secondary = true)
        style.add(maintenanceDetails, requireNotNull(diagnosticState), 4)
        style.add(maintenanceDetails, style.text(getString(R.string.app_settings_export_hint),
            TaskProductVisualStyle.auxiliary, secondary = true), 4)
        val shareAction = visual.action(Button(activity).apply {
            text = getString(R.string.settings_hig_share_zip)
            tag = "product/settings/app/export/share"
            setOnClickListener {
                val generation = ++exportGeneration
                shareExportBusy = true
                isEnabled = false
                showExportStatus(getString(R.string.export_trace_share_preparing), failed = false)
                (requireActivity().application as MobileApplication).exportForShare { result ->
                    if (generation != exportGeneration || !isAdded) return@exportForShare
                    shareExportBusy = false
                    shareExportAction?.isEnabled = true
                    result.fold(
                        onSuccess = { prepared ->
                            val intent = DiagnosticLogShare.shareIntent(
                                context = requireContext(),
                                uri = prepared.uri,
                                fileName = prepared.fileName,
                                chooserTitle = getString(R.string.export_trace_share_chooser_title),
                            )
                            try {
                                startActivity(intent)
                                showExportStatus(getString(R.string.export_trace_share_opened), failed = false)
                            } catch (_: android.content.ActivityNotFoundException) {
                                showExportStatus(getString(R.string.export_trace_share_unavailable), failed = true)
                            }
                        },
                        onFailure = { error ->
                            showExportStatus(
                                getString(R.string.export_trace_share_failed, error.javaClass.simpleName),
                                failed = true,
                            )
                        },
                    )
                }
            }
        }, outline = true).also { shareExportAction = it }
        val exportAction = visual.action(Button(activity).apply {
            text = getString(R.string.settings_hig_export_zip)
            tag = "product/settings/app/export/action"
            setOnClickListener {
                exportGeneration++
                shareExportBusy = false
                shareExportAction?.isEnabled = true
                exportStatus?.visibility = View.GONE
                export.launch(DiagnosticLogShare.fileName())
            }
        }, outline = true)
        val exportActions = SettingsWrappingActions(activity, style.dp(8)).apply {
            tag = "settings/maintenance/export-actions"
            addView(shareAction)
            addView(exportAction)
        }
        style.add(diagnosticsCard, visual.pair(style.text(getString(R.string.settings_category_diagnostics_label)),
            exportActions, "settings/maintenance/export-row"))
        exportStatus = style.text("", TaskProductVisualStyle.auxiliary, "product/settings/app/export/result").apply {
            visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also { style.add(diagnosticsCard, it, 6) }
        val detailsGrid = SettingsWideGrid(activity, style, 2, 220, 570, 10).apply {
            addView(cupGroup)
            addView(serviceGroup)
        }
        style.divider(diagnosticsCard, 8, 0)
        style.add(diagnosticsCard, detailsGrid)
        diagnosticStorageCard = DiagnosticStorageCard(activity, maintenanceDetails, visual, confirmClear = true).apply {
            storageSummaryChanged = { value -> root.setDisclosureValue("maintenance", value) }
        }
        deviceControls?.addShutdown(maintenanceDetails)
        root.finishSections()
        pendingSection?.let { root.navigate(it); pendingSection=null }
        return root
    }

    override fun onResume() {
        super.onResume()
        stopShortcutPreferenceObserver?.invoke()
        stopShortcutPreferenceObserver = ShortcutStartPreferences(requireContext()).observe(::refreshShortcutChoice)
        refreshShortcutChoice()
        (requireActivity() as MainActivity).observeService(serviceObserver)
        refreshHandler.post(refreshCapabilities)
        machineControls?.start()
        feedbackCard?.start(); feedbackCard?.refresh()
        navigationVisibilityCard?.refresh()
        updateCard?.resume(); communitySponsorCard?.resume(); backupCard?.resume(); diagnosticStorageCard?.resume()
    }
    override fun onPause() {
        stopShortcutPreferenceObserver?.invoke(); stopShortcutPreferenceObserver = null
        refreshHandler.removeCallbacks(refreshCapabilities)
        deviceControls?.close()
        machineControls?.stop()
        feedbackCard?.pausePreview(); feedbackCard?.stop(); languageCard?.close(); fontSizeCard?.close(); appearanceCard?.close()
        updateCard?.pause(); communitySponsorCard?.pause(); backupCard?.pause(); diagnosticStorageCard?.pause()
        (requireActivity() as MainActivity).removeServiceObserver(serviceObserver)
        service = null
        exportGeneration++
        if (shareExportBusy) {
            shareExportBusy = false
            shareExportAction?.isEnabled = true
            exportStatus?.apply { text = ""; visibility = View.GONE }
        }
        super.onPause()
    }
    override fun onStop() {
        super.onStop()
    }
    override fun onDestroyView() {
        stopShortcutPreferenceObserver?.invoke(); stopShortcutPreferenceObserver = null
        feedbackCard?.stop(); languageCard?.close(); fontSizeCard?.close(); appearanceCard?.close(); navigationVisibilityCard?.close()
        machineControls?.let { controls -> machineState = Bundle().also { controls.save(it) } }
        documentState=Bundle().also { document?.save(it) }
        shortcutToggle = null; shortcutError = null; shortcutRetry = null
        document=null; deviceControls?.close(); deviceControls=null
        unobserveLabelPrinter?.invoke(); unobserveLabelPrinter = null
        beanShelfSyncCard?.close(); beanShelfSyncCard = null
        openMcpCard?.close(); openMcpCard = null
        machineControls = null
        feedbackCard = null; languageCard = null; fontSizeCard = null; appearanceCard = null; navigationVisibilityCard = null; exportStatus = null; shareExportAction = null; shareExportBusy = false
        updateCard?.close(); updateCard = null
        communitySponsorCard?.close(); communitySponsorCard = null
        diagnosticStorageCard?.pause(); diagnosticStorageCard = null
        super.onDestroyView()
    }
}
