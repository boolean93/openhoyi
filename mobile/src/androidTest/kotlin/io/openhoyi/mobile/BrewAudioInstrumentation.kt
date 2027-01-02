package io.openhoyi.mobile

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.Context
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.session.ExtractionState
import android.os.Bundle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Built-in Android instrumentation, no external test framework. Mock only, no BLE. */
class BrewAudioInstrumentation : Instrumentation() {
    private var aiSafetyArguments: Bundle? = null
    private var downloadRoutingChecks = false
    private var autoPreheatChecks = false
    private var unifiedSwitchChecks = false
    private var homeBoilerVisualChecks = false
    private var homeBoilerWarmupChecks = false
    private var fontSizeChecks = false
    private var themePaletteChecks = false
    private var quickCurveVisualTheme: String? = null
    private var quickCurveVisualBackground = "wallpaper"
    private var quickCurveShortPortrait = false
    private var quickCurveEmptyRecent = false
    private var quickCurveNoLever = false
    private var pageBackgroundChecks = false
    private var liveScaleReadoutChecks = false
    private var shortcutDirectStartChecks = false
    private var liveShortcutChecks = false
    private var shortcutTheme: Boolean? = null
    private var machineLeverRecipeChecks = false
    private var rightLeverAutoVisualPrefix: String? = null
    private var customShortcutChecks = false
    private var customShortcutPickerOnly = false
    private var customShortcutLegacyRoute = false
    private var darkThemeWindow: Boolean? = null
    private var connectionSleepChecks=false
    private var settingsVisualArguments: Bundle? = null
    private var legacyVisualArguments: Bundle? = null
    private var scaleVisualArguments: Bundle? = null
    private var historyCArguments: Bundle? = null
    private var shotReviewLayoutArguments: Bundle? = null
    private var extractionHistoryVisualArguments: Bundle? = null
    private var beanWorkflowVisualArguments: Bundle? = null
    private var curveVisualArguments: Bundle? = null
    private var formVisualArguments: Bundle? = null
    private var productVisualArguments: Bundle? = null
    private var strictVisualSampleArguments: Bundle? = null
    private var activeCupVisual = false
    private var curveLibraryChecks = false
    private var twoCupChartChecks = false
    private var expectedHomeFontScale = 1f
    private var homeWorkbenchChecks = false
    private var fourMetricChartChecks = false
    private var chartSeriesSelectorChecks = false
    private var liveStatusChromeChecks = false
    private var taskFrameChecks = false
    private var manualLiveNavigationOnly = false
    private var homeNavigationOnly = false
    private var mainNavigationChecks = false
    private var homeModeVisualArguments: Bundle? = null
    private var settingsNavigationOnly = false
    private var inlineNavigationOnly = false
    private var singleScreenChecks = false
    private var historyFooterArguments: Bundle? = null
    private var customExecution = false
    private var customFlowEditorChecks = false
    private var editorBArguments: Bundle? = null
    private var aiPreviewArguments: Bundle? = null
    private var editorBLayoutArguments: Bundle? = null
    private var systemDocuments = false
    private var disposableCiEmulator = false
    private var documentContracts = false
    private var idleEvents = false
    private var advancedFlows = false
    private var advancedPageProfile: String? = null
    private var pageProfile: String? = null
    private var languageChecks = false
    private var upgradeChecks: String? = null
    private var splitMachineWriteFileChecks = false
    private var bleV2DetachedBootstrap = false
    private var leverRecipeRefreshChecks = false
    private var firmwareVmChecks = false
    private var preheatCancelVmChecks = false
    override fun onCreate(arguments: Bundle?) {
        splitMachineWriteFileChecks = arguments?.getString("splitMachineWriteFileChecks") == "true"
        leverRecipeRefreshChecks = arguments?.getString("leverRecipeRefreshChecks") == "true"
        firmwareVmChecks = arguments?.getString("firmwareVmChecks") == "true"
        preheatCancelVmChecks = arguments?.getString("preheatCancelVmChecks") == "true"
        aiSafetyArguments = arguments?.takeIf { it.getString("aiSafetyChecks") == "true" }?.let(::Bundle)
        aiPreviewArguments = arguments?.takeIf { it.getString("aiPreviewOnly") == "true" }?.let(::Bundle)
        downloadRoutingChecks = arguments?.getString("downloadRoutingChecks") == "true"
        autoPreheatChecks = arguments?.getString("autoPreheatChecks") in setOf("true", "only")
        unifiedSwitchChecks = arguments?.getString("unifiedSwitchChecks") == "true"
        homeBoilerWarmupChecks = arguments?.getString("homeBoilerWarmupChecks") == "true"
        homeBoilerVisualChecks = arguments?.getString("homeBoilerVisualChecks") == "true"
        fontSizeChecks = arguments?.getString("fontSizeChecks") == "true"
        themePaletteChecks = arguments?.getString("themePaletteChecks") == "true"
        pageBackgroundChecks = arguments?.getString("pageBackgroundChecks") == "true"
        darkThemeWindow = arguments?.getString("darkThemeWindow")?.let { check(it in setOf("light", "dark")); it == "dark" }
        connectionSleepChecks=arguments?.getString("connectionSleepChecks")=="true"
        settingsVisualArguments = arguments?.takeIf { it.getString("settingsVisualMigration") == "true" }?.let { Bundle(it) }
        legacyVisualArguments = arguments?.takeIf { it.getString("legacyVisualMigration") == "true" }?.let { Bundle(it) }
        scaleVisualArguments = arguments?.takeIf { it.getString("scaleVisualMigration") == "true" }?.let { Bundle(it) }
        historyCArguments = arguments?.takeIf { it.getString("historyDetailC") == "true" }?.let { Bundle(it) }
        shotReviewLayoutArguments = arguments?.takeIf { it.getString("shotReviewLayout") == "true" }?.let(::Bundle)
        extractionHistoryVisualArguments = arguments?.takeIf { it.getString("extractionHistoryVisualMigration") == "true" }?.let { Bundle(it) }
        beanWorkflowVisualArguments = arguments?.takeIf { it.getString("beanWorkflowVisualMigration") == "true" }?.let { Bundle(it) }
        curveVisualArguments = arguments?.takeIf { it.getString("curveVisualMigration") == "true" }?.let { Bundle(it) }
        formVisualArguments = arguments?.takeIf { it.getString("formVisualMigration") == "true" }?.let { Bundle(it) }
        productVisualArguments = arguments?.takeIf { it.getString("productVisualMigration") == "true" }?.let { Bundle(it) }
        strictVisualSampleArguments = arguments?.takeIf { it.getString("strictVisualSamples") == "true" }?.let { Bundle(it) }
        activeCupVisual = arguments?.getString("activeCupVisual") == "true"
        curveLibraryChecks = arguments?.getString("curveLibraryChecks") == "true"
        twoCupChartChecks = arguments?.getString("twoCupChartChecks") == "true"
        expectedHomeFontScale = arguments?.getString("expectedFontScale")?.toFloatOrNull() ?: 1f
        homeWorkbenchChecks = arguments?.getString("homeWorkbenchChecks") == "true"
        chartSeriesSelectorChecks = arguments?.getString("chartSeriesSelectorChecks") == "true"
        fourMetricChartChecks = arguments?.getString("fourMetricChartChecks") == "true"
        liveStatusChromeChecks = arguments?.getString("liveStatusChromeChecks") == "true"
        taskFrameChecks = arguments?.getString("taskFrameChecks") == "true"
        homeModeVisualArguments = arguments?.takeIf { it.getString("homeModeVisual") == "true" }?.let(::Bundle)
        mainNavigationChecks = arguments?.getString("mainNavigationChecks") in setOf("true", "settings", "inline", "home", "manual-live")
        manualLiveNavigationOnly = arguments?.getString("mainNavigationChecks") == "manual-live"
        homeNavigationOnly = arguments?.getString("mainNavigationChecks") == "home"
        settingsNavigationOnly = arguments?.getString("mainNavigationChecks") == "settings"
        inlineNavigationOnly = arguments?.getString("mainNavigationChecks") == "inline"
        singleScreenChecks = arguments?.getString("singleScreenChecks") == "true"
        historyFooterArguments = arguments?.takeIf {it.getString("historyFooterChecks")=="true"}?.let(::Bundle)
        customExecution = arguments?.getString("customExecution") == "true"
        customFlowEditorChecks = arguments?.getString("customFlowEditorChecks") == "true"
        editorBLayoutArguments = arguments?.takeIf { it.getString("editorBLayoutChecks") == "true" }?.let(::Bundle)
        editorBArguments = arguments?.takeIf { it.getString("editorBChecks") == "true" }?.let(::Bundle)
        systemDocuments = arguments?.getString("systemDocuments") == "true"
        disposableCiEmulator = arguments?.getString("disposableCiEmulator") == "true"
        bleV2DetachedBootstrap = arguments?.getString("bleV2DetachedBootstrap") == "true"
        quickCurveVisualTheme = arguments?.getString("quickCurveVisualTheme")
        quickCurveVisualBackground = arguments?.getString("quickCurveVisualBackground") ?: "wallpaper"
        quickCurveShortPortrait = arguments?.getString("quickCurveShortPortrait") == "true"
        quickCurveEmptyRecent = arguments?.getString("quickCurveEmptyRecent") == "true"
        quickCurveNoLever = quickCurveEmptyRecent || arguments?.getString("quickCurveNoLever") == "true"
        documentContracts = arguments?.getString("documentContracts") == "true"
        idleEvents = arguments?.getString("idleEvents") == "true"
        advancedFlows = arguments?.getString("advancedFlows") == "true"
        advancedPageProfile = arguments?.getString("advancedPageChecks")
        pageProfile = arguments?.getString("pageChecks")
        languageChecks = arguments?.getString("languageChecks") == "true"
        upgradeChecks = arguments?.getString("upgradeChecks")
        customShortcutChecks = arguments?.getString("customShortcutChecks") == "true"
        customShortcutPickerOnly = arguments?.getString("customShortcutPickerOnly") == "true"
        customShortcutLegacyRoute = arguments?.getString("customShortcutLegacyRoute") == "true"
        machineLeverRecipeChecks = arguments?.getString("machineLeverRecipeChecks") == "true"
        rightLeverAutoVisualPrefix = arguments?.getString("rightLeverAutoVisualPrefix")
        liveScaleReadoutChecks = arguments?.getString("liveScaleReadoutChecks") == "true"
        shortcutDirectStartChecks = arguments?.getString("shortcutDirectStartChecks") == "true"
        liveShortcutChecks = arguments?.getString("liveShortcutChecks") == "true"
        shortcutTheme = arguments?.getString("shortcutTheme")?.let {
            require(it in setOf("light", "dark")); it == "dark"
        }
        super.onCreate(arguments); start()
    }
    override fun onStart() {
        if (aiPreviewArguments?.keySet()?.any { it !in setOf("aiPreviewOnly", "aiCardConstructionOnly", "aiMessageCopyOnly", "previewLanguage", "previewFont", "previewDark", "previewId") } == true) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "AI_PREVIEW_ARGUMENTS_CONFLICT\n") })
            return
        }
        aiSafetyArguments?.let { AiAndroidAcceptance(this).run(it); return }
        val report = Bundle()
        try {
            check(BuildConfig.MOCK_MODE && targetContext.packageName == "io.openhoyi.mobile.mock")
            if (leverRecipeRefreshChecks) {
                val summary = LeverRecipeRefreshAndVmChecks(this).runServiceChecks()
                report.putString("stream", "$summary\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (firmwareVmChecks) {
                val summary = LeverRecipeRefreshAndVmChecks(this).runFirmwareVmChecks()
                report.putString("stream", "$summary\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (preheatCancelVmChecks) {
                val summary = PreheatCancelVmChecks(this).run()
                report.putString("stream", "$summary\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (bleV2DetachedBootstrap) {
                check(disposableCiEmulator && BuildConfig.BLE_SAME_ID_QA &&
                    android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
                var outcome: Result<Unit>? = null
                runOnMainSync {
                    outcome = runCatching {
                        val stages = mutableListOf<String>()
                        MobileService.withDetachedCore(targetContext, progress = { stages.add(it) }) { port ->
                            port.bootstrap() // Includes application-free native idle projection.
                            check(port.calls.count { it.operation is io.openhoyi.session.GattOperation.Write } == 1)
                        }
                        check(stages.takeLast(4) == listOf("native-idle", "ready-verified", "case-body", "cleanup"))
                    }
                }
                requireNotNull(outcome).getOrThrow()
                report.putString("stream", "BLE_V2_DETACHED_BOOTSTRAP_PASSED fakeAuth=1 freshSettings=true idle=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            aiPreviewArguments?.let { args ->
                AiChatPreviewChecks(this).run(args)
                report.putString("stream", "AI_CHAT_PREVIEW_BASIC_CHECK_PASSED mockOnly=true noChatRequest=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            editorBLayoutArguments?.let { args ->
                CurveEditorBLayoutChecks(this).run(args)
                report.putString("stream", "EDITOR_B_LAYOUT_CHECKS_PASSED fixedActions=true ime=true touch48=true colors=true noCurveSaved=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            editorBArguments?.let { args ->
                CurveEditorBChecks(this).run(args)
                report.putString("stream", "EDITOR_B_CHECKS_PASSED inPlace=true builtinCopy=true staleRejected=true referencesUnchanged=true livePreview=true invalidRecovery=true repeatedSave=true cancel=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (downloadRoutingChecks) {
                ReleaseDownloadRoutingChecks(this).run()
                report.putString("stream", "DOWNLOAD_ROUTING_PASSED settingsInline=true otherPagePopup=true navigation=true recreation=true transferPreserved=true noInstaller=true noNetwork=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            quickCurveVisualTheme?.let { theme ->
                check(disposableCiEmulator && theme in setOf("light", "dark") &&
                    android.os.Build.HARDWARE in setOf("ranchu", "goldfish")) {
                    "Quick curves require a dedicated disposable Android emulator and explicit theme"
                }
                check(quickCurveVisualBackground in setOf("wallpaper", "solid"))
                QuickCurveVisualChecks(this).run(dark = theme == "dark",
                    wallpaperEnabled = quickCurveVisualBackground == "wallpaper", shortPortrait = quickCurveShortPortrait,
                    emptyRecent = quickCurveEmptyRecent, noLever = quickCurveNoLever)
                report.putString("stream", "QUICK_CURVE_VISUAL_PASSED androidHome=true tap48=true noBle=true noShot=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (pageBackgroundChecks) {
                check(disposableCiEmulator && !themePaletteChecks) { "Background checks require the dedicated disposable run" }
                PageBackgroundRuntimeChecks(this).run()
                report.putString("stream", "PAGE_BACKGROUND_CHECKS_PASSED protectedInk=true noActivityRecreateOnApply=true cancelFailureStale=true privateFiles=true aiHeaderFade=true aiComposer=true aiAttachmentMenu=true dashboardCoverage=true screenshots=33 noModelRequest=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (themePaletteChecks) {
                check(disposableCiEmulator) { "Palette checks require a disposable CI emulator" }
                ThemePaletteRuntimeChecks(this).run()
                report.putString("stream", "THEME_PALETTE_CHECKS_PASSED previewCancelApply=true twoModes=true fixedMetricColors=true switchInkStates=true screenshots=24 sameService=true retainedDrafts=true noModelRequest=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (fontSizeChecks) {
                FontSizeRuntimeChecks(this).run()
                report.putString("stream", "FONT_SIZE_CHECKS_PASSED independentSystemScale=true previewCancelApply=true preheatRequestPreserved=true crossPagePreheat=true explicitCancel=true sameCup=true sameService=true retainedDraft=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (autoPreheatChecks) {
                ServicePreheatCancellationChecks(this).runAuto()
                sendStatus(0, Bundle().apply { putString("stream", "SERVICE_AUTO_PREHEAT_CHECKS_PASSED fixtures=10 guardedFakeGatt=true noBle=true\n") })
                AutoPreheatUiChecks(this).run()
                report.putString("stream", "SERVICE_AUTO_PREHEAT_CHECKS_PASSED fixtures=10 guardedFakeGatt=true noBle=true\nAUTO_PREHEAT_UI_CHECKS_PASSED screenshots=3 noBle=true noShot=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (liveScaleReadoutChecks) {
                ExtractionScaleWindowChecks(this).run()
                report.putString("stream", "LIVE_SCALE_WINDOW_PASSED realMockService=true actualStopButton=true retainedTestShot=true portraitDark=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (homeBoilerWarmupChecks) {
                check(disposableCiEmulator && BuildConfig.MOCK_MODE &&
                    android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
                UnifiedSwitchChecks(this).run()
                HomeBoilerWarmupChecks(this).run()
                report.putString("stream", "HOME_BOILER_WARMUP_PASSED realHome=true pairedAnimation=true noBle=true noShot=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (homeBoilerVisualChecks) {
                check(disposableCiEmulator && BuildConfig.MOCK_MODE &&
                    android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
                UnifiedSwitchChecks(this).run()
                ServiceWriteReadbackChecks(this).run()
                ServiceWriteReadbackChecks(this).runClearFailure(false)
                ServiceWriteDisconnectionChecks(this).run()
                report.putString("stream", "HOME_BOILER_LAYER_PROOF_PASSED detachedView=true detachedFakeGatt=true noBle=true notEndToEnd=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (unifiedSwitchChecks) {
                UnifiedSwitchChecks(this).run()
                report.putString("stream", "UNIFIED_SWITCH_PASSED lightDark=true states=true rtl=true rejectedSave=true restoration=true repeated=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (liveShortcutChecks) {
                LiveShortcutWindowChecks(this).run()
                report.putString("stream", "LIVE_SHORTCUT_WINDOW_PASSED exactSlot=true staleSelectionDenied=true disabledRows=true preferenceOff=true explicitPreheatNoReplay=true stopPreserved=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (shortcutDirectStartChecks) {
                ShortcutDirectStartWindowChecks(this).run(shortcutTheme)
                report.putString("stream", "SHORTCUT_DIRECT_WINDOW_PASSED defaultOn=true homeToggle=false settingsSync=true coldNoStart=true recreateNoReplay=true noBle=true noShot=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (machineLeverRecipeChecks) {
                MachineLeverRecipeWindowChecks(this).run()
                report.putString("stream", "MACHINE_LEVER_RECIPE_WINDOW_PASSED cancel=true confirm=true firstCard=true unknown=true failed=true deviceIsolation=true noBle=true noShot=true journalPreserved=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            rightLeverAutoVisualPrefix?.let { prefix ->
                RightLeverAutoVisualChecks(this).run(prefix)
                report.putString("stream", "RIGHT_LEVER_AUTO_VISUAL_PASSED prefix=$prefix noBle=true restored=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if (customShortcutChecks) {
                if (customShortcutPickerOnly) check(
                    Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 34
                )
                CustomShortcutWindowChecks(this).run(pickerOnly = customShortcutPickerOnly, legacyRoute = customShortcutLegacyRoute)
                report.putString("stream", if (customShortcutPickerOnly)
                    "CURVE_SHORTCUT_PICKER_PASSED surface=${if (customShortcutLegacyRoute) "legacy-redirect" else "main"} labels=AD assigned=D fifthPreserved=true noBle=true noShot=true\n"
                    else "CUSTOM_SHORTCUT_WINDOW_PASSED assignment=true navigation=true recreate=true edited=true missing=true noBle=true noShot=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            darkThemeWindow?.let { dark ->
                DarkThemeWindowChecks(this).run(dark)
                report.putString("stream", "DARK_THEME_WINDOW_PASSED actualWindows=true viewOnlyChartFixture=true noBle=true\n")
                finish(Activity.RESULT_OK, report); return
            }
            if(connectionSleepChecks){
                ServiceSleepReconnectChecks(this).run()
                val count=ConnectionSleepPresentationChecks(this).run()
                report.putString("stream","CONNECTION_SLEEP_PRESENTATION_PASSED fixtures=$count languages=2 nativeComponents=true actualShellTree=true serviceNativeDoubleClick=true noBle=true noMachineCommands=true\n")
                finish(Activity.RESULT_OK,report);return
            }
            settingsVisualArguments?.let { arguments ->
                val count=SettingsVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "SETTINGS_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            legacyVisualArguments?.let { arguments ->
                val count=LegacyVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "LEGACY_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            scaleVisualArguments?.let { arguments ->
                val count=ScaleVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "SCALE_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            historyCArguments?.let { arguments ->
                ExtractionHistoryVisualMigrationChecks(this).runHistoryC(arguments)
                report.putString("stream", "HISTORY_DETAIL_C_CAPTURED mechanicalOnly=true visualAcceptance=ASTRA_PENDING noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            shotReviewLayoutArguments?.let { arguments ->
                ExtractionHistoryVisualMigrationChecks(this).runShotReviewLayout(arguments)
                report.putString("stream", "SHOT_REVIEW_LAYOUT_SUCCESS noProvider=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            extractionHistoryVisualArguments?.let { arguments ->
                val count=ExtractionHistoryVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "EXTRACTION_HISTORY_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            beanWorkflowVisualArguments?.let { arguments ->
                val count=BeanWorkflowVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "BEAN_WORKFLOW_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            curveVisualArguments?.let { arguments ->
                val count=CurveVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "CURVE_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            formVisualArguments?.let { arguments ->
                val count=FormVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "FORM_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            productVisualArguments?.let { arguments ->
                val count = ProductVisualMigrationChecks(this).run(arguments)
                report.putString("stream", "PRODUCT_VISUAL_MIGRATION_CAPTURED fixtures=$count realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            strictVisualSampleArguments?.let { arguments ->
                val count = StrictVisualSampleChecks(this).run(arguments)
                report.putString("stream", "STRICT_VISUAL_SAMPLES_CAPTURED fixtures=$count specimenOnly=true productAcceptance=false noBle=true storageUnchanged=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (activeCupVisual) {
                check(disposableCiEmulator) { "Active cup captures require a disposable CI emulator" }
                LanguageActiveCupChecks(this).run(visualEvidence = true)
                report.putString("stream", "ACTIVE_CUP_VISUAL_PASSED states=2 actualMockStartStop=true noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (curveLibraryChecks) {
                CurveLibraryViewportChecks(this).run(expectedHomeFontScale)
                report.putString("stream", "CURVE_LIBRARY_VIEWPORT_CHECKS_PASSED fixtures=5 shortHeight=true recovery=true readOnly=true noBle=true fontScale=$expectedHomeFontScale\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (twoCupChartChecks) {
                TwoCupChartChecks(this).run(expectedHomeFontScale)
                report.putString("stream", "TWO_CUP_CHART_CHECKS_PASSED fixtures=10 sharedScale=true recovery=true noBle=true fontScale=$expectedHomeFontScale\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (homeWorkbenchChecks) {
                HomeWorkbenchChecks(this).run(expectedHomeFontScale)
                report.putString("stream", "HOME_WORKBENCH_CHECKS_PASSED selectedAction=true devicesAnchor=true returnedHome=true sameService=true dataUnchanged=true noBle=true fontScale=$expectedHomeFontScale\n" +
                    "SCALE_TREND_PANEL_CHECKS_PASSED fixtures=4 shortEntry=true recovery=true empty=true dialogStatus=true dialogDismiss=true componentOnly=true fontScale=$expectedHomeFontScale\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (liveStatusChromeChecks) {
                LiveStatusChromeChecks(this).run()
                report.putString("stream","LIVE_STATUS_CHROME_CHECKS_PASSED normal=true syntheticCritical=true reopened=2 noBle=true noBusinessWrites=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            if (chartSeriesSelectorChecks) {
                ChartSeriesSelectorChecks(this).run()
                FixedChartAxesChecks(this).run()
                report.putString("stream", "CHART_SERIES_SELECTOR_CHECKS_PASSED noBle=true drawing=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (fourMetricChartChecks) {
                FourMetricChartChecks(this).run()
                report.putString("stream", "FOUR_METRIC_CHART_CHECKS_PASSED fixtures=4 nativeComponent=true shortHeight=true noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (taskFrameChecks) {
                TaskFrameChecks(this).run()
                report.putString("stream", "TASK_FRAME_CHECKS_PASSED pages=24 noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            homeModeVisualArguments?.let {
                HomeModeVisualChecks(this).run(it)
                report.putString("stream", "HOME_MODE_VISUAL_PASSED mockOnly=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (mainNavigationChecks) {
                when {
                    manualLiveNavigationOnly -> {
                        check(disposableCiEmulator) { "Manual live fixtures require a disposable CI emulator" }
                        ManualLiveNavigationChecks(this).run()
                        report.putString("manualLive", "MANUAL_LIVE_NAVIGATION_PASSED")
                    }
                    homeNavigationOnly -> MainNavigationChecks(this).runHomeOnly()
                    inlineNavigationOnly -> MainNavigationChecks(this).runInlineOnly()
                    settingsNavigationOnly -> MainNavigationChecks(this).runSettingsOnly()
                    else -> MainNavigationChecks(this).run()
                }
                report.putString("stream", "MAIN_NAVIGATION_CHECKS_COMPLETED\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            historyFooterArguments?.let { args ->
                check(disposableCiEmulator) { "History footer fixtures require a disposable emulator" }
                HistoryFooterChecks(this).run(args)
                report.putString("stream", "HISTORY_FOOTER_FOCUSED_COMPLETED noBle=true\n")
                finish(Activity.RESULT_OK,report)
                return
            }
            if (singleScreenChecks) {
                SingleScreenWindowRun(this).run()
                report.putString("stream", "SINGLE_SCREEN_WINDOW_CHECKS_PASSED noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (customFlowEditorChecks) {
                CustomFlowCurveEditorChecks(this).run(disposableCiEmulator)
                report.putString("stream", "CUSTOM_FLOW_EDITOR_CHECKS_PASSED factoryCopies=2 recreate=true saveReopen=true shareImport=true invalidNoExitBlocked=true rawReadOnly=true reachableFields=true externalSend=false noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (customExecution) {
                CustomCurveExecutionChecks(this).run(disposableCiEmulator)
                report.putString("stream", "CUSTOM_CURVE_EXECUTION_CHECKS_PASSED import=true select=true confirm=true running=true ended=true history=true usage=true journal=true noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (systemDocuments) {
                val result = CurveSystemDocumentChecks(this).run(disposableCiEmulator)
                report.putString("stream", "CURVE_SYSTEM_DOCUMENT_CHECKS_PASSED paths=${result.paths.size} newDrafts=${result.newDrafts} systemPicker=${result.systemPicker} externalSend=${result.externalSend} noBle=${result.noBle}\n" +
                    "CURVE_SYSTEM_DOCUMENT_PATHS ${result.paths.joinToString(",")}\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (documentContracts) {
                val result = CurveDocumentContractChecks(this).run()
                report.putString("stream", "CURVE_DOCUMENT_CONTRACT_CHECKS_PASSED paths=${result.paths.size} pickerContracts=${result.pickerContracts} shareContracts=${result.shareContracts} fileFixtures=${result.fileFixtures} newDrafts=${result.newDrafts} realResolver=true signaturePermission=true systemPicker=false externalSend=false noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (idleEvents) {
                IdleAccessibilityDiagnostics(this).run()
                report.putString("stream", "IDLE_ACCESSIBILITY_DIAGNOSTIC_DONE\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (upgradeChecks != null) {
                val phase = requireNotNull(upgradeChecks)
                MockUpgradeChecks(this).run(phase)
                report.putString("stream", "MOCK_UPGRADE_${phase.uppercase(java.util.Locale.ROOT)}_PASSED\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (advancedFlows) {
                val result = AdvancedBusinessUiChecks(this).run()
                report.putString("stream", "ADVANCED_BUSINESS_UI_CHECKS_PASSED paths=${result.paths.size} inventoryEvents=${result.inventoryEvents} newDrafts=${result.newDrafts} language=zh-Hans theme=light sameService=true preservedMachinePrefs=true noBle=true\n" +
                    "ADVANCED_BUSINESS_UI_PATHS ${result.paths.joinToString(",")}\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (advancedPageProfile != null) {
                val profile = requireNotNull(advancedPageProfile)
                val result = AdvancedPageChecks(this).run(profile)
                report.putString("stream", "ADVANCED_PAGE_LAYOUT_CHECKS_PASSED profile=$profile languages=2 themes=2 pages=15 fixtures=${result.fixtures} preservedState=true noBle=true\n" +
                    "ADVANCED_PAGE_SCREENSHOTS profile=$profile count=${result.screenshots} directory=${result.directory.absolutePath}\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (pageProfile != null) {
                val profile = requireNotNull(pageProfile)
                LanguagePageChecks(this).run(profile)
                report.putString("stream", "LANGUAGE_PAGE_LAYOUT_CHECKS_PASSED profile=$profile languages=2 themes=2 pages=6 fixtures=24 settingsSections=5 scroll=true fixedStart=true preservedState=true\n" +
                    "LANGUAGE_DETAIL_DIALOG_CHECKS_PASSED profile=$profile languages=2 themes=2 curveKinds=5 manualWarnings=3 cancelledLowTemperaturePreparation=true\n" +
                    "LANGUAGE_SELECTOR_UI_CHECKS_PASSED profile=$profile languages=2 themes=2 choices=2 switched=true restored=true unchanged=true saveFailure=true sameService=true\n" +
                    "TREND_CHART_TEXT_CHECKS_PASSED profile=$profile languages=2 themes=2 metrics=4 cases=3 fontScale=true viewport=true noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (splitMachineWriteFileChecks) {
                SplitMachineWriteFileChecks(this).run(disposableCiEmulator)
                report.putString("stream", "SPLIT_MACHINE_WRITE_FILE_CHECKS_PASSED androidAtomic=true noBle=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (languageChecks) {
                NotificationFailureChecks(this).run()
                HubCleanupChecks(this).run()
                ServiceOwnerCleanupChecks(this).run()
                ServiceShutdownChecks(this).run()
                ServiceRecoveryGateChecks(this).run()
                ServiceRecoveryPersistenceChecks(this).run()
                ServiceRecoveryCacheFailureChecks(this).run()
                RecoveryMarkerReadChecks(this).run()
                ServiceStopFeedbackChecks(this).run()
                ServiceWriteRegistrationChecks(this).run()
                ServiceTransportUnknownChecks(this).run()
                ServiceWriteWatchdogChecks(this).run()
                ServiceOrdinaryDispatchChecks(this).run()
                ServiceOrdinaryDispatchChecks(this).runOwnership()
                ServiceOrdinaryDispatchChecks(this).runV2Settings()
                ServiceOrdinaryDispatchChecks(this).runV2Passive()
                ServiceOrdinaryDispatchChecks(this).runV2Boiler()
                ServiceOrdinaryDispatchChecks(this).runV2Split()
                ServiceOrdinaryDispatchChecks(this).runV2SplitRecovery()
                ServiceStandaloneTareDispatchChecks(this).run()
                ServiceStandaloneTareDispatchChecks(this).runPersistence()
                ServiceShotDispatchChecks(this).run()
                ServiceShotDispatchChecks(this).runCompletion()
                ServiceWriteDisconnectionChecks(this).run()
                ServiceWriteDisconnectionChecks(this).runReplacement()
                ServicePreheatCancellationChecks(this).run()
                ServicePreheatCancellationChecks(this).runBlocked()
                ServicePreheatCancellationChecks(this).runQueuedManual()
                ServicePreheatCancellationChecks(this).runQueuedOwner()
                ServicePreheatCancellationChecks(this).runQueuedPrepare()
                ServicePreheatCancellationChecks(this).runTimeoutOwner()
                ServiceWriteReadbackChecks(this).run()
                ServiceWriteReadbackChecks(this).runClearFailure(false)
                ServiceWriteReadbackChecks(this).runClearFailure(true)
                fun <T> stage(name: String, checkStage: () -> T): T {
                    android.util.Log.i("OpenHoyiLanguage", "START $name")
                    sendStatus(0, Bundle().apply { putString("stream", "LANGUAGE_STAGE_START $name\n") })
                    val result = checkStage()
                    android.util.Log.i("OpenHoyiLanguage", "PASS $name")
                    sendStatus(0, Bundle().apply { putString("stream", "LANGUAGE_STAGE_PASS $name\n") })
                    return result
                }
                stage("context") { LanguageContextChecks(this).run() }
                stage("activeCup") { LanguageActiveCupChecks(this).run() }
                stage("charts") { LanguageChartChecks(this).run() }
                stage("chart-legends") { ChartLegendChecks(this).run() }
                // The active-cup fixture used CLEAR_TASK and finished its own MainActivity.
                // Notifications need a fresh real host, owned and closed by this stage.
                val notificationHome = MainPageTestHost.launch(this).activity
                var stageFailure: Throwable? = null
                try {
                    stage("notificationFactory") { LanguageNotificationChecks(this, notificationHome).run() }
                    stage("notificationPosting") { LanguageNotificationPostingChecks(this, notificationHome).run() }
                    stage("serviceNotificationRefresh") { LanguageServiceNotificationChecks(this, notificationHome).run() }
                } catch (error: Throwable) {
                    stageFailure = error
                    throw error
                } finally {
                    val cleanupFailures = mutableListOf<Throwable>()
                    fun attempt(action: () -> Unit) {
                        try { action() } catch (error: Throwable) { cleanupFailures += error }
                    }
                    fun onMain(action: () -> Unit) {
                        var failure: Throwable? = null
                        runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
                        failure?.let { throw it }
                    }
                    attempt { onMain {
                        val owner = notificationHome.currentService
                        if (owner != null) owner.shutdown()
                        else targetContext.stopService(Intent(targetContext, MobileService::class.java))
                    } }
                    attempt { onMain { notificationHome.finish() } }
                    attempt { waitForIdleSync() }
                    val originalFailure = stageFailure
                    if (originalFailure != null) cleanupFailures.forEach(originalFailure::addSuppressed)
                    else cleanupFailures.firstOrNull()?.let { first ->
                        cleanupFailures.drop(1).forEach(first::addSuppressed)
                        throw first
                    }
                }
                report.putString("stream", "SERVICE_PREHEAT_TIMEOUT_OWNER_CHECKS_PASSED fixtures=6 fakeWrites=8 delayMs=600000 phases=2 allowedCancels=2 blockedCancels=4 clearedCancels=2 retainedRecords=4 actualScheduledCallback=true simulatedExpiry=true lateCallbackIgnored=true noBle=true detached=true\n" +
                    "SERVICE_STOP_FEEDBACK_CHECKS_PASSED fixtures=2 fakeWrites=4 retainedRecords=2 missingJournal=true exactStopWire=true repeatedStopIgnored=true noBle=true detached=true\n" +
                    "RECOVERY_MARKER_READ_CHECKS_PASSED recordFixtures=20 blockedEntries=102 absentClear=2 tareFixtures=4 realDisk=true noBle=true detached=true\n" +
                    "SERVICE_RECOVERY_CACHE_FAILURE_CHECKS_PASSED fixtures=12 cacheCleared=12 fullRecordsRetained=12 blockedEntries=24 serviceRebuilt=true successfulClears=12 throwsAndFalse=true noBle=true detached=true\n" +
                    "SERVICE_DURABLE_TARE_CHECKS_PASSED fixtures=4 fakeWrites=4 fakeBarriers=4 restoredUnknown=4 explicitRetryConfirmed=1 pendingRetained=3 lateCallbackIgnored=true noBle=true detached=true\n" +
                    "SERVICE_STANDALONE_TARE_DISPATCH_CHECKS_PASSED fixtures=10 fakeWrites=2 fakeBarriers=10 blocked=8 newDecodedZero=2 coffeeOfflineAllowed=true lateCallbackIgnored=true noBle=true detached=true\n" +
                    "SERVICE_QUEUED_PREHEAT_OWNER_CHECKS_PASSED fixtures=2 fakeWrites=0 fakeBarriers=2 sameAddressRearm=true curveChanged=true retainedPending=true noBle=true detached=true\n" +
                    "SERVICE_QUEUED_CANCEL_OWNER_CHECKS_PASSED phases=2 fakePreheatWrites=2 fakeBarriers=2 sameAddressRearm=true noCancelDispatch=true unknownRetained=true blockedEntries=24 reloadedRecords=2 lateSuccessIgnored=true noBle=true detached=true\n" +
                    "SERVICE_ORDINARY_OWNER_CHECKS_PASSED fixtures=12 fakeWrites=9 fakeBarriers=12 retainedReloads=12 phases=queued,failed,readback sameAddressRearm=true lateSuccessIgnored=true noBle=true detached=true\n" +
                    "SERVICE_SHOT_COMPLETION_OWNER_CHECKS_PASSED fixtures=21 fakeWrites=35 fakeBarriers=21 clearedShots=9 retainedShots=12 clearedPreheat=3 retainedPreheat=3 reloadedRecords=21 actualTicker=true syntheticCompletion=true noBle=true detached=true\n" +
                    "SERVICE_SHOT_DISPATCH_CHECKS_PASSED fixtures=39 fakeWrites=21 fakeBarriers=39 blocked=33 reloadedRecords=39 exactWire=true durableBeforeWrite=true lateSuccessIgnored=true syntheticReady=true noBle=true detached=true\n" +
                    "SERVICE_SCALE_TREND_RECEIPT_CHECKS_PASSED fakeGatt=true decodedTime=true weight=true evidence=true noDuplicate=true noBle=true\n" +
                    "SERVICE_ORDINARY_DISPATCH_CHECKS_PASSED fixtures=39 fakeWrites=12 fakeBarriers=39 firstFrameBlocks=28 partialUnknown=7 clearedReloads=28 retainedReloads=11 durableBeforeWrite=true lateSuccessIgnored=true noBle=true detached=true\n" +
                    "SERVICE_QUEUED_CANCEL_MANUAL_CHECKS_PASSED phases=2 fakePreheatWrites=2 fakeBarriers=2 noCancelDispatch=true unknownRetained=true blockedEntries=24 reloadedRecords=2 lateSuccessIgnored=true noBle=true detached=true\n" +
                    "SERVICE_PREHEAT_CANCEL_BLOCKS_CHECKS_PASSED phases=2 blocks=20 fakePreheatWrites=2 noCancelDispatch=true exactResources=true preservedToken=true preservedBaseline=true retainedPending=true noBle=true detached=true\n" +
                    "SERVICE_PREHEAT_CANCELLATION_CHECKS_PASSED fixtures=10 phases=2 fakeWrites=20 autoClearedSuccess=2 blockedEntries=96 recoveredAcknowledgements=6 retainedDisconnected=2 durableBeforeCancel=true lateSuccessIgnored=true sameMachineIdleAutoCleared=true noBle=true detached=true\n" +
                    "SERVICE_WRITE_REPLACEMENT_CHECKS_PASSED fixtures=8 fakeWrites=9 fakeConnects=4 wrongDeviceBlocks=8 busyReconnectBlocks=4 blockedEntries=0 reloadedRecords=8 oldGenerationIgnored=true newOwnerPreserved=true noBle=true detached=true\n" +
                    "SERVICE_READBACK_CLEAR_FAILURE_CHECKS_PASSED fixtures=8 storageModes=2 fakeDispatches=10 failedClears=8 blockedEntries=0 retainedReloads=8 recoveredClears=8 failureLast=true exactFailureTrace=true noWireRetry=true noBle=true detached=true\n" +
                    "SERVICE_WRITE_READBACK_CHECKS_PASSED fixtures=4 fakeDispatches=5 confirmations=4 clearedReloads=4 preWriteIgnored=true staleOwnerIgnored=true incompleteReadbackBlocked=true oldWatchdogIgnored=true exactConfirmation=true noBle=true detached=true\n" +
                    "SERVICE_WRITE_DISCONNECTION_CHECKS_PASSED fixtures=8 fakeDispatches=9 phases=2 blockedEntries=0 reloadedRecords=8 realStateCallback=true lateSuccessIgnored=true oldWatchdogIgnored=true retainedPending=true noBle=true detached=true\n" +
                    "SERVICE_WRITE_WATCHDOG_CHECKS_PASSED fixtures=4 fakeDispatches=5 blockedEntries=0 reloadedRecords=4 exactScheduledDelay=true liveBaselines=true repeatedExpiryIgnored=true retainedPending=true noBle=true detached=true\n" +
                    "SERVICE_TRANSPORT_UNKNOWN_CHECKS_PASSED fixtures=5 fakeDispatches=5 blockedEntries=12 reloadedRecords=5 exactUnknownEvent=true durableBeforeDispatch=true retainedPending=true guardedFakeTransport=true noBle=true detached=true\n" +
                    "SERVICE_WRITE_REGISTRATION_CHECKS_PASSED fixtures=10 failedRegistrations=20 storageModes=2 exactFailureResource=true retainedState=true noTransport=true syntheticReady=true\n" +
                    "SERVICE_RECOVERY_PERSISTENCE_CHECKS_PASSED fixtures=5 wrongIdentityAcknowledgements=5 disconnectedAcknowledgements=5 missingTimestampAcknowledgements=5 unchangedReadbackAcknowledgements=5 incompleteEvidenceAcknowledgements=5 busyStages=2 preheatReady=true preheatCancelling=true blockedAcknowledgements=12 blockedEntries=69 failedWrites=5 retries=5 retainedGate=true exactFailureEvent=true noTransport=true syntheticReady=true\n" +
                    "SERVICE_RECOVERY_GATE_CHECKS_PASSED fixtures=18 entries=108 acknowledgementAttempts=18 availabilityChecks=18 lazyShotRead=true preservedPending=true detached=true noBle=true\n" +
                    "SERVICE_SHUTDOWN_CHECKS_PASSED fixtures=4 allowed=1 blocked=3 pendingPreserved=true localManager=true noBle=true\n" +
                    "SERVICE_OWNER_CLEANUP_CHECKS_PASSED detached=true fakeTransports=true callbacksRemoved=true pendingPreserved=true noBle=true ownerThread=true\n" +
                    "HUB_CLEANUP_CHECKS_PASSED fixtures=4 detached=true fakeTransports=true bothOwnersClosed=true tickersRemoved=true noBle=true\n" +
                    "NOTIFICATION_FAILURE_CHECKS_PASSED lookup=true detachedCleanup=true preservedControl=true noOwner=true rendering=true errorReporting=true failedDeliveryRetried=true\n" +
                    "LANGUAGE_CONTEXT_CHECKS_PASSED languages=2 themes=2 sameService=true preservedState=true\n" +
                    "LANGUAGE_ACTIVE_CUP_CHECKS_PASSED languages=2 sameCup=true retainedSamples=true translatedStop=true\n" +
                    "LANGUAGE_CHART_CHECKS_PASSED languages=2 themes=2 charts=3 scientificOrdering=true\n" +
                    "SCALE_TREND_CHART_CHECKS_PASSED languages=2 themes=2 nativeSegments=true gaps=true empty=true\n" +
                    "CHART_LEGEND_CHECKS_PASSED languages=2 themes=2 widths=4 fixtures=16 fullLabels=true withinBounds=true noOverlap=true plotPreserved=true nativeCanvas=true noBle=true\n" +
                    "LANGUAGE_NOTIFICATION_FACTORY_CHECKS_PASSED languages=2 stableChannels=true translatedActions=true\n" +
                    "LANGUAGE_UI_COMPONENT_LAYOUT_CHECKS_PASSED languages=2 themes=2 compactWidths=320,360,600 destinations=4 tools=2 fixedStop=true\n" +
                    "LANGUAGE_UI_WIDE_FONT_LAYOUT_CHECKS_PASSED languages=2 themes=2 widths=320,360,600,700,1000 fontScales=1.0,1.3 destinations=4 tools=2 actualHomeSelected=true\n" +
                    "LANGUAGE_SERVICE_NOTIFICATION_CHECKS_PASSED languages=2 detached=true eligibility=true dedup=true forcedRefresh=true contextFailure=true retryPublished=true partialRepairSynthetic=true\n" +
                    "LANGUAGE_NOTIFICATION_POSTING_CHECKS_PASSED languages=2 stableKeys=true translatedUpdates=true removed=true\n")
                finish(Activity.RESULT_OK, report)
                return
            }
            val home = MainPageTestHost.launch(this).activity
            waitForIdleSync()
            var driver: AndroidBrewFeedbackAudio? = null
            runOnMainSync { driver = AndroidBrewFeedbackAudio(targetContext) }
            val cancelledCallbacks = AtomicInteger()
            runOnMainSync {
                driver!!.start("brew-feedback/1.mp3") { cancelledCallbacks.incrementAndGet() }.cancel()
            }
            Thread.sleep(300)
            check(cancelledCallbacks.get() == 0) { "Cancelled prepare delivered a callback" }
            val clips = BrewFeedbackClips.Level.entries.flatMap { level ->
                (0..3).flatMap { BrewFeedbackClips.sequence(level, it) }
            }.toSet()
            for(path in clips) {
                val latch = CountDownLatch(1)
                val result = AtomicReference<BrewFeedbackAudio.Result>()
                val callbacks = AtomicInteger()
                var cancel: BrewFeedbackAudio.Cancel? = null
                runOnMainSync {
                    cancel = driver!!.start(path) { result.set(it); callbacks.incrementAndGet(); latch.countDown() }
                }
                val completed = latch.await(20, TimeUnit.SECONDS)
                runOnMainSync { cancel?.cancel() }
                check(completed && callbacks.get() == 1 && result.get() == BrewFeedbackAudio.Result.COMPLETED) {
                    "$path decode/playback: completed=$completed callbacks=${callbacks.get()} result=${result.get()}"
                }
            }
            val latch = CountDownLatch(1)
            val results = mutableListOf<BrewFeedbackAudio.Result>()
            var audio: BrewFeedbackAudio? = null
            runOnMainSync {
                audio = BrewFeedbackAudio(object : BrewFeedbackAudio.Driver {
                    override fun start(path: String, done: (BrewFeedbackAudio.Result) -> Unit) =
                        driver!!.start(path) { result ->
                            results.add(result); done(result)
                            if (audio?.playing == false) latch.countDown()
                        }
                })
                audio!!.play(BrewFeedbackClips.Level.BRAVO, 0)
            }
            val finished = latch.await(30, TimeUnit.SECONDS)
            runOnMainSync { audio?.stop() }
            check(finished && results == listOf(BrewFeedbackAudio.Result.COMPLETED, BrewFeedbackAudio.Result.COMPLETED))
            verifyFocusInterruption()
            verifyFeedbackService(home)
            report.putString("stream", "LOCAL_AUDIO_CHECKS_PASSED clips=${clips.size} cancelledPrepare=true sequence=true\n" +
                "LOCAL_FEEDBACK_SERVICE_CHECKS_PASSED observedEnd=true telemetryPhase=8 clearedOnNextCup=true earlyStopSuppressed=true\n" +
                "LOCAL_FEEDBACK_UI_CHECKS_PASSED switchPersisted=true recreatedWithoutReplay=true newCupDismissed=true\n" +
                "LOCAL_AUDIO_FOCUS_CHECKS_PASSED interrupted=true sequenceSuppressed=true\n" +
                "LOCAL_FEEDBACK_EXIT_CHECKS_PASSED previewDisabled=true previewPageExit=true extractionPageExit=true noBackfill=true\n")
            finish(Activity.RESULT_OK, report)
        } catch (error: Throwable) {
            report.putString("stream", "${if (fontSizeChecks) "FONT_SIZE_CHECKS_FAILED" else if (formVisualArguments != null) "FORM_VISUAL_MIGRATION_FAILED" else if (productVisualArguments != null) "PRODUCT_VISUAL_MIGRATION_FAILED" else if (curveLibraryChecks) "CURVE_LIBRARY_VIEWPORT_CHECKS_FAILED" else if (twoCupChartChecks) "TWO_CUP_CHART_CHECKS_FAILED" else if (homeWorkbenchChecks) "HOME_WORKBENCH_CHECKS_FAILED" else if (fourMetricChartChecks) "FOUR_METRIC_CHART_CHECKS_FAILED" else if (taskFrameChecks) "TASK_FRAME_CHECKS_FAILED" else if (mainNavigationChecks) "MAIN_NAVIGATION_CHECKS_FAILED" else if (singleScreenChecks) "SINGLE_SCREEN_WINDOW_CHECKS_FAILED" else if (historyFooterArguments != null) "HISTORY_FOOTER_FOCUSED_FAILED" else if (customExecution) "CUSTOM_CURVE_EXECUTION_CHECKS_FAILED" else if (documentContracts) "CURVE_DOCUMENT_CONTRACT_CHECKS_FAILED" else if (idleEvents) "IDLE_ACCESSIBILITY_DIAGNOSTIC_FAILED" else if (upgradeChecks != null) "MOCK_UPGRADE_CHECKS_FAILED" else if (advancedFlows) "ADVANCED_BUSINESS_UI_CHECKS_FAILED" else if (advancedPageProfile != null) "ADVANCED_PAGE_CHECKS_FAILED" else if (pageProfile != null) "LANGUAGE_PAGE_CHECKS_FAILED" else if (languageChecks) "LANGUAGE_CHECKS_FAILED" else "LOCAL_AUDIO_CHECKS_FAILED"} ${error.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, report)
        }
    }
    /** The isolated emulator has no other media owner; require a stable native audio state. */
    private fun awaitMusic(active: Boolean, timeoutMs: Long = 5000) {
        val manager = targetContext.getSystemService(android.media.AudioManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var stableSince: Long? = null
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (manager.isMusicActive == active) {
                if (stableSince == null) stableSince = now
                if (now - stableSince >= 100) return
            } else stableSince = null
            check(now < deadline) { "Native audio did not stabilize active=$active" }
            Thread.sleep(20)
        }
    }
    /** Real Android focus loss must cancel the local sequence, including its pending voice. */
    private fun verifyFocusInterruption() {
        val manager = targetContext.getSystemService(android.media.AudioManager::class.java)
        val lost = CountDownLatch(1)
        val starts = mutableListOf<String>()
        val results = mutableListOf<BrewFeedbackAudio.Result>()
        var audio: BrewFeedbackAudio? = null
        var competitor: android.media.AudioFocusRequest? = null
        try {
            awaitMusic(false)
            runOnMainSync {
                val driver = AndroidBrewFeedbackAudio(targetContext)
                audio = BrewFeedbackAudio(object : BrewFeedbackAudio.Driver {
                    override fun start(path: String, done: (BrewFeedbackAudio.Result) -> Unit): BrewFeedbackAudio.Cancel {
                        starts.add(path)
                        return driver.start(path) { result ->
                            results.add(result); done(result); lost.countDown()
                        }
                    }
                })
                audio!!.play(BrewFeedbackClips.Level.BRAVO, 0)
            }
            awaitMusic(true)
            runOnMainSync {
                competitor = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
                    .setOnAudioFocusChangeListener { }.build()
                check(manager.requestAudioFocus(competitor!!) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            }
            check(lost.await(5, TimeUnit.SECONDS)) { "Focus loss was not delivered" }
            awaitMusic(false)
            runOnMainSync {
                check(!audio!!.playing && starts == listOf("brew-feedback/1.mp3") &&
                    results == listOf(BrewFeedbackAudio.Result.INTERRUPTED)) { "Focus loss advanced local voice: $starts $results" }
            }
        } finally {
            runOnMainSync { audio?.stop(); competitor?.let { manager.abandonAudioFocusRequest(it) } }
        }
    }
    /** Inspect the existing local request state without adding a production test API. Main thread only. */
    private fun playback(owner: Any): BrewFeedbackAudio? {
        val field = owner.javaClass.getDeclaredField("audioOwner").apply { isAccessible = true }
        val lazy = field.get(owner) as Lazy<*>
        return if (lazy.isInitialized()) lazy.value as BrewFeedbackAudio else null
    }
    /** Calls only the guarded Mock service's real product start/stop APIs. */
    private fun verifyFeedbackService(initialHome: MainActivity) {
        var home = initialHome
        fun homePage() = MainPageTestHost(this, home).active("root:BREW") as HomeFragment
        fun extractionPage() = MainPageTestHost(this, home).active("extraction") as ExtractionFragment
        fun settingsCard(page: AppSettingsFragment): BrewFeedbackPreferencesCard =
            requireNotNull(AppSettingsFragment::class.java.getDeclaredField("feedbackCard")
                .apply { isAccessible = true }.get(page) as? BrewFeedbackPreferencesCard)
        check(BuildConfig.MOCK_MODE && targetContext.packageName == "io.openhoyi.mobile.mock")
        val connected = CountDownLatch(1)
        val owner = AtomicReference<MobileService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                owner.set((binder as MobileService.LocalBinder).service); connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) { owner.set(null) }
        }
        var bound = false
        val prefs = targetContext.getSharedPreferences("curves", Context.MODE_PRIVATE)
        val previous = prefs.getString("selected", null)
        val feedbackPrefs = (targetContext.applicationContext as MobileApplication).feedbackPreferences
        val previouslyEnabled = feedbackPrefs.enabled
        val previouslyAudioEnabled = feedbackPrefs.audioEnabled
        fun autoplayCount(): Int = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            uiAutomation.executeShellCommand("logcat -d -v brief -s OpenHoyiFeedback:I '*:S'"))
            .bufferedReader().use { it.readLines().count { line -> line.contains("dialog.autoplay:") } }
        fun awaitMain(timeoutMs: Long, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                var success = false
                runOnMainSync { success = condition() }
                if (success) return
                check(SystemClock.elapsedRealtime() < deadline) { "Mock feedback condition timed out" }
                Thread.sleep(100)
            }
        }
        try {
            runOnMainSync {
                check(feedbackPrefs.setEnabled(false))
                check(feedbackPrefs.setAudioEnabled(false))
            }
            val settings = MainPageTestHost(this, home).select(TaskDestination.SETTINGS) as AppSettingsFragment
            waitForIdleSync()
            runOnMainSync {
                val category = requireNotNull(settings.requireView().findViewWithTag<android.widget.Button>(
                    "settings/category/brewing"))
                check(category.isShown && category.isEnabled && category.performClick())
            }
            fun audition() {
                val preview = requireNotNull(settings.requireView().findViewWithTag<android.widget.Button>(
                    "product/settings/app/feedback/preview"))
                check(preview.text.toString() == settings.getString(R.string.settings_category_preview))
                preview.requestRectangleOnScreen(android.graphics.Rect(0, 0, preview.width, preview.height), true)
                check(preview.isShown && preview.isEnabled && preview.getGlobalVisibleRect(android.graphics.Rect()))
                check(preview.performClick())
            }
            waitForIdleSync()
            runOnMainSync {
                check(!settingsCard(settings).enabledSwitch.isChecked)
                check(!settingsCard(settings).audioSwitch.isChecked)
                settingsCard(settings).enabledSwitch.performClick()
                check(feedbackPrefs.enabled)
                check(targetContext.getSharedPreferences("brew_feedback", Context.MODE_PRIVATE).getBoolean("enabled", false))
                settingsCard(settings).audioSwitch.performClick()
                check(feedbackPrefs.audioEnabled)
                check(targetContext.getSharedPreferences("brew_feedback", Context.MODE_PRIVATE).getBoolean("audio_enabled", false))
                audition()
                check(playback(settingsCard(settings))?.playing == true)
            }
            awaitMusic(true)
            runOnMainSync {
                settingsCard(settings).enabledSwitch.performClick()
                check(!feedbackPrefs.enabled && playback(settingsCard(settings))?.playing == false)
            }
            awaitMusic(false, 1000)
            runOnMainSync {
                settingsCard(settings).enabledSwitch.performClick()
                audition()
                check(playback(settingsCard(settings))?.playing == true)
            }
            awaitMusic(true)
            MainPageTestHost(this, home).extraction()
            awaitMusic(false, 1000)
            waitForIdleSync()
            runOnMainSync {
                check(playback(settingsCard(settings))?.playing == false) { "App settings exit left preview active" }
            }
            MainPageTestHost(this, home).select(TaskDestination.BREW)
            waitForIdleSync()
            runOnMainSync {
                bound = targetContext.bindService(Intent(targetContext, MobileService::class.java),
                    connection, Context.BIND_AUTO_CREATE)
            }
            check(bound && connected.await(10, TimeUnit.SECONDS))
            check(prefs.edit().putString("selected", "factory-v3-002").commit())
            awaitMain(5000) { owner.get()?.machineSettingsFresh == true }
            runOnMainSync { check(owner.get()!!.startShot("factory-v3-002", owner.get()!!.snapshot.scaleState == io.openhoyi.session.DeviceState.READY, 7) == null) }
            awaitMain(5000) { (owner.get()?.snapshot?.coffee as? ExtractionTelemetry)?.slotOrPhase == 8 }
            awaitMain(55000) {
                owner.get()?.shotState == ExtractionState.ENDED_OBSERVED && owner.get()?.brewFeedbackResult != null
            }
            awaitMain(5000) { extractionPage().feedbackUi.isShowing }
            val beforeRecreation = autoplayCount()
            check(beforeRecreation > 0)
            val monitor = addMonitor(MainActivity::class.java.name, null, false)
            runOnMainSync { home.recreate() }
            home = waitForMonitorWithTimeout(monitor, 10000) as? MainActivity
                ?: error("Home recreation not observed")
            removeMonitor(monitor)
            waitForIdleSync()
            awaitMain(5000) { extractionPage().feedbackUi.isShowing }
            check(autoplayCount() == beforeRecreation) { "Recreation replayed feedback" }
            runOnMainSync {
                val result = requireNotNull(owner.get()!!.brewFeedbackResult)
                check(result.machineSeconds > 14) { "Mock feedback ended before the existing duration gate: ${result.machineSeconds}" }
                check(result.earlyWaterTenthsMl in 1..result.finalWaterTenthsMl) {
                    "Mock feedback water bounds invalid: early=${result.earlyWaterTenthsMl}, final=${result.finalWaterTenthsMl}"
                }
                val denominator = maxOf(1, result.machineSeconds - result.preinfusionSeconds - 10)
                val expectedRate = (result.finalWaterTenthsMl / 10.0 - result.earlyWaterTenthsMl / 10.0) / denominator
                val expectedLevel = when {
                    expectedRate > 2.2 -> BrewFeedbackClips.Level.HIGH_FLOW
                    expectedRate <= 1.5 -> BrewFeedbackClips.Level.LOW_FLOW
                    else -> BrewFeedbackClips.Level.BRAVO
                }
                check(result.level == expectedLevel) {
                    "Mock feedback level mismatch: actual=${result.level}, expected=$expectedLevel (rate=$expectedRate, early=${result.earlyWaterTenthsMl}, final=${result.finalWaterTenthsMl}, sec=${result.machineSeconds}, pre=${result.preinfusionSeconds})"
                }
                check(owner.get()!!.startShot("factory-v3-002", owner.get()!!.snapshot.scaleState == io.openhoyi.session.DeviceState.READY, 7) == null)
                check(owner.get()!!.brewFeedbackResult == null)
            }
            awaitMain(5000) { owner.get()?.snapshot?.coffee is ExtractionTelemetry && !extractionPage().feedbackUi.isShowing }
            Thread.sleep(250)
            val lastShotStateField = MobileService::class.java.getDeclaredField("lastShotState").apply { isAccessible = true }
            val lastHistoryStateField = MobileService::class.java.getDeclaredField("lastHistoryState").apply { isAccessible = true }
            val feedbackShotIdField = MobileService::class.java.getDeclaredField("feedbackShotId").apply { isAccessible = true }
            runOnMainSync { owner.get()!!.stopShot() }
            awaitMain(5000) {
                val service = owner.get()
                service != null &&
                    service.shotState == ExtractionState.ENDED_OBSERVED &&
                    service.snapshot.coffee !is ExtractionTelemetry &&
                    lastShotStateField.get(service) == ExtractionState.ENDED_OBSERVED &&
                    lastHistoryStateField.get(service) == ExtractionState.ENDED_OBSERVED &&
                    feedbackShotIdField.get(service) == null
            }
            runOnMainSync { check(owner.get()!!.brewFeedbackResult == null) }
            val extraction = MainPageTestHost(this, home).extraction()
            waitForIdleSync()
            runOnMainSync { check(owner.get()!!.startShot("factory-v3-002", owner.get()!!.snapshot.scaleState == io.openhoyi.session.DeviceState.READY, 7) == null) }
            awaitMain(55000) { extraction.feedbackUi.isShowing }
            awaitMusic(true)
            runOnMainSync {
                check(playback(extraction.feedbackUi)?.playing == true)
                home.select(TaskDestination.BREW)
            }
            awaitMusic(false, 1000)
            waitForIdleSync()
            runOnMainSync {
                check(!extraction.feedbackUi.isShowing && playback(extraction.feedbackUi)?.playing == false)
                homePage().feedbackUi.update(owner.get(), true)
                check(!homePage().feedbackUi.isShowing) { "Completed cup was delivered twice across pages" }
                check(feedbackPrefs.setEnabled(false))
                check(feedbackPrefs.setEnabled(true))
                homePage().feedbackUi.update(owner.get(), true)
                check(!homePage().feedbackUi.isShowing) { "Re-enabling feedback resurrected an old cup" }
            }
        } finally {
            runOnMainSync {
                owner.get()?.stopShot()
                check(feedbackPrefs.setEnabled(previouslyEnabled))
                check(feedbackPrefs.setAudioEnabled(previouslyAudioEnabled))
                if (bound) targetContext.unbindService(connection)
            }
            val edit = prefs.edit()
            if (previous == null) edit.remove("selected") else edit.putString("selected", previous)
            check(edit.commit())
        }
    }

}
