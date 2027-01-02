package io.openhoyi.mobile

import android.content.ComponentName
import android.content.Intent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.Manifest
import android.content.pm.PackageManager
import android.content.ServiceConnection
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import android.content.SharedPreferences
import android.app.AlertDialog
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState

/** One window owns task navigation and the existing process-wide device service connection. */
class MainActivity : ThemedActivity() {
    private lateinit var frame: TaskPageFrame
    private lateinit var shellStatus: TaskShellStatusView
    private var destination = TaskDestination.BREW
    private var extractionVisible = false
    private var extractionSlot = 7
    private var libraryPreview: ExtractionLibraryPreview? = null
    private var pendingShow = false
    private val backPressExitPolicy = BackPressExitPolicy(windowMs = 2_000L)
    private var lastLockedBackHintAtMs = 0L
    private val pendingResultCurve = PendingResultCurveRoute()
    private val consumePendingResultCurveAction = Runnable { consumePendingResultCurve() }
    private var pendingAiCurveReference: String? = null
    private var aiCurveReturnToChat = false
    private var pageId = View.generateViewId()
    private var liveServiceRevision = 0L
    private var service: MobileService? = null
        set(value) {
            if (field !== value) liveServiceRevision++
            field = value
        }
    private val bound: Boolean get() = serviceBinding.bound
    private val serviceBinding: VisibleServiceBinding by lazy {
        VisibleServiceBinding((application as MobileApplication).serviceAvailability,
            bind = { create ->
                val accepted = bindService(Intent(this, MobileService::class.java), connection,
                    if (create) BIND_AUTO_CREATE else 0)
                // Android retains the dispatcher even when no existing service accepted the bind.
                if (!accepted) unbindService(connection)
                accepted
            },
            unbind = { unbindService(connection) },
            onReleased = { service = null; publishService() },
            onAvailable = {
                // Binding can precede onStartCommand. Re-evaluate once the owner really runs.
                if (service?.running == true) {
                    service?.ensureKnownDevices()
                    if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID) drainManualBleAction()
                    else if(reconnectCoffeeAfterBind){reconnectCoffeeAfterBind=false;reconnectCoffee()}
                    publishService()
                }
            })
    }
    private var scanAfterBind = false
    private var scanOwnerAfterBind: Any? = null
    private var reconnectScaleAfterBind: Pair<String, String>? = null
    private var reconnectCoffeeAfterBind=false
    private var manualBleDeadline=0L
    private var manualCoffeeAfterSleep=false
    private var manualCoffeeAddress:String?=null
    private var foreground = false
    private val handler = Handler(Looper.getMainLooper())
    private val shellRefresh = object : Runnable {
        override fun run() {
            shortcutStart?.allows()
            if (::shellStatus.isInitialized) shellStatus.present(service)
            coffeeWizard?.render(service)
            scheduleManualExtraction()
            syncExtractionNavigationLock()
            if (foreground) handler.postDelayed(this, 250)
        }
    }
    private var coffeeWizard: CoffeeConnectionWizardDialog? = null
    private var blePermissionRequestedOnce = false
    private val wizardPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        blePermissionRequestedOnce = true
        coffeeWizard?.resumeAfterSystemAction()
    }
    private val wizardBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        coffeeWizard?.resumeAfterSystemAction()
    }
    private var shortcutStart: ShortcutStartPermit? = null
    private val shortcutPreferences by lazy { ShortcutStartPreferences(this) }
    private var stopShortcutPreferenceObserver: (() -> Unit)? = null
    private val extractionDockPreference by lazy { ExtractionDockPreference(this) }
    private var extractionDockRevision = 0L
    private var stopExtractionDockPreferenceObserver: (() -> Unit)? = null
    private val navigationVisibilityPreference by lazy { NavigationVisibilityPreference(this) }
    private var stopNavigationVisibilityObserver: (() -> Unit)? = null
    private val shortcutPreferenceFiles by lazy {
        listOf(
            ShortcutStartPolicy.PreferenceSource.PRESETS to getSharedPreferences("presets", MODE_PRIVATE),
            ShortcutStartPolicy.PreferenceSource.CURVES to getSharedPreferences("curves", MODE_PRIVATE),
            ShortcutStartPolicy.PreferenceSource.DEVICES to getSharedPreferences("devices", MODE_PRIVATE),
        )
    }
    private var livePresetRevision = 0L
    private val livePresetKeys = LiveShortcutChoice.slots.map(PresetSlots::key).toSet()
    private val shortcutPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val source = shortcutPreferenceFiles.firstOrNull { it.second === prefs }?.first
            ?: return@OnSharedPreferenceChangeListener
        if (source == ShortcutStartPolicy.PreferenceSource.PRESETS && (key == null || key in livePresetKeys)) {
            livePresetRevision++
        }
        if (ShortcutStartPolicy.shouldRevokeForPreferenceChange(source, key)) {
            revokeShortcutStart()
        }
    }
    internal fun refreshShellStatusNow() {
        if (::shellStatus.isInitialized) shellStatus.present(service)
    }

    internal fun revokeShortcutStart() { shortcutStart?.revoke(); shortcutStart = null }
    private val subscribers = mutableSetOf<(MobileService?) -> Unit>()
    private val transientDialogs = mutableListOf<AlertDialog>()
    internal fun trackDialog(dialog: AlertDialog) { transientDialogs += dialog }
    private fun dismissTransientDialogs() { transientDialogs.forEach { it.dismiss() }; transientDialogs.clear() }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!bound) return // Ignore a delivery after the visible binding lease was released.
            service = (binder as MobileService.LocalBinder).service
            service?.ensureKnownDevices()
            MockScaleBatteryQa.applyPending(service)
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)drainManualBleAction()
            else {
                if(reconnectCoffeeAfterBind && service?.running==true){reconnectCoffeeAfterBind=false;reconnectCoffee()}
                reconnectScaleAfterBind?.let { (address, protocol) ->
                    reconnectScaleAfterBind = null
                    service?.connectScale(address, protocol)
                }
                if (scanAfterBind) {
                    val owner = scanOwnerAfterBind
                    scanAfterBind = false; scanOwnerAfterBind = null
                    service?.scan(owner)
                }
            }
            publishService()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)clearManualBleActions()
            service = null; publishService()
        }
        override fun onBindingDied(name: ComponentName) { releaseServiceBinding() }
        override fun onNullBinding(name: ComponentName) { releaseServiceBinding() }
    }

    internal fun observeService(observer: (MobileService?) -> Unit) {
        subscribers += observer
        observer(service)
    }
    internal fun removeServiceObserver(observer: (MobileService?) -> Unit) { subscribers -= observer }
    private var pendingColdPreheatCurveId: String? = null
    private fun publishService() {
        shortcutStart?.allows()
        subscribers.toList().forEach { it(service) }
        if (::shellStatus.isInitialized) shellStatus.present(service)
        coffeeWizard?.render(service)
        syncExtractionNavigationLock()
        val coldCurveId = pendingColdPreheatCurveId
        val owner = service
        if (coldCurveId != null && owner != null) {
            pendingColdPreheatCurveId = null
            if (!extractionNavigationLocked && owner.machineControlSafetyMessage == null) {
                val profile = (application as MobileApplication).curves.resolve(
                    coldCurveId,
                    owner.scaleWeightControlActive,
                    extractionSlot,
                )
                if (profile != null) {
                    owner.useCurveForPreheat(profile.id, profile.scaleMode, extractionSlot)?.let {
                        showPreheatFeedbackIfUncovered(owner, it)
                    }
                }
            }
        }
    }

    internal val extractionNavigationLocked: Boolean
        get() {
            val owner = service ?: return false
            return ExtractionNavigationLock.isLocked(
                shotState = owner.shotState,
                manualShotActive = owner.manualShotActive,
                scalePreflight = owner.scalePreflight,
            )
        }

    internal fun syncExtractionNavigationLock() {
        val locked = extractionNavigationLocked
        if (locked && !extractionVisible && foreground && !isFinishing &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !supportFragmentManager.isStateSaved &&
            service?.manualShotActive != true
        ) {
            extractionVisible = true
            libraryPreview = null
            showCurrent()
        }
        if (::frame.isInitialized) {
            frame.navigation.setNavigationLocked(locked && extractionVisible)
        }
    }

    internal override val extractionPageHost: ExtractionPageHost = object : ExtractionPageHost {
        override val observeOnly get() = isAutomaticManualExtraction &&
            (service?.manualShotActive == true || service?.manualTerminalOutcome == ManualShotPresentationGate.Outcome.UNKNOWN)
        override val allowAutomaticPermissionPrompt get() = !isAutomaticManualExtraction
        override fun hidesRetainedCup(owner: MobileService?): Boolean {
            val preview = libraryPreview ?: return false
            val liveOrUnresolved = owner != null && (ShotGate.active(owner.shotState) || owner.manualShotActive ||
                owner.manualTerminalOutcome == ManualShotPresentationGate.Outcome.UNKNOWN)
            val current = owner?.let { ExtractionLibraryPreview.Trace(it.chartTraceIdentity) }
            if (preview.hidesRetainedCup(current, liveOrUnresolved)) return true
            libraryPreview = null
            return false
        }
        override fun observeService(observer:(MobileService?)->Unit) = this@MainActivity.observeService(observer)
        override fun removeServiceObserver(observer:(MobileService?)->Unit) = this@MainActivity.removeServiceObserver(observer)
        override fun select(destination:TaskDestination) = this@MainActivity.select(destination)
        override fun revokeShortcutStart() = this@MainActivity.revokeShortcutStart()
        override fun liveShortcutChoices() = this@MainActivity.liveShortcutChoices()
        override fun liveShortcutSession(fragment:ExtractionFragment) = this@MainActivity.liveShortcutSession(fragment)
        override fun liveShortcutBlock(fragment:ExtractionFragment,session:LiveShortcutSession<MobileService>?) =
            this@MainActivity.liveShortcutBlock(fragment,session)
        override fun extractionDockAllowed(fragment: ExtractionFragment) =
            isLiveShortcutContext(fragment) && !observeOnly
        override fun openExtractionDockSlot(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>,
                                            choice: LiveShortcutChoice) =
            this@MainActivity.openExtractionDockSlot(fragment, session, choice)
        override fun openOfflineExtractionDockSlot(fragment: ExtractionFragment, choice: LiveShortcutChoice) =
            this@MainActivity.openOfflineExtractionDockSlot(fragment, choice)
        override fun reconnectCoffeeForDownlinkRecovery() =
            this@MainActivity.reconnectCoffeeForDownlinkRecovery()
    }

    private val manualGate get() = (application as MobileApplication).manualShotPresentation
    private var manualEntryId: String? = null
    internal val isAutomaticManualExtraction get() = extractionVisible && manualEntryId != null
    private var manualEntryUntouched = false
    private var topResumed = android.os.Build.VERSION.SDK_INT < 29
    private val manualRouteTick = Runnable { presentManualExtraction() }
    private val onManualGateChanged: () -> Unit = ::scheduleManualExtraction

    private fun scheduleManualExtraction() {
        handler.removeCallbacks(manualRouteTick)
        handler.post(manualRouteTick)
    }

    private fun presentManualExtraction() {
        if (!foreground || !topResumed || !hasWindowFocus() || isFinishing || redirectedRoot ||
            lifecycle.currentState != Lifecycle.State.RESUMED || supportFragmentManager.isStateSaved ||
            getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == true ||
            getSystemService(android.os.PowerManager::class.java)?.isInteractive != true ||
            service?.running != true) return
        val entry = manualEntryId
        val entryOutcome = entry?.let(manualGate::terminalFor)?.outcome
        if (manualEntryUntouched && entry != null && extractionVisible && entry != manualGate.activeId &&
            entryOutcome == null && service?.chartIsPassive == true) {
            restoreManualEntryOrigin()
            return
        }
        val shot = manualGate.activeId ?: return
        if (service?.manualChartIdentity!=shot) return
        if (!manualGate.eligible(shot, true) || manualGate.hasWindowOffer(shot)) return
        if (extractionVisible) {
            // An existing extraction is already presenting the manual sample. Never replace its selection.
            if (supportFragmentManager.primaryNavigationFragment is ExtractionFragment && manualGate.claim(shot,true) &&
                manualEntryId != null && manualEntryId != shot) {
                manualEntryId=shot
                manualEntryUntouched=false
            }
            return
        }
        revokeShortcutStart()
        extractionOrigin = destination
        extractionVisible = true
        libraryPreview = null
        manualEntryId = shot
        extractionSlot = 7
        manualEntryUntouched = true
        destination = TaskDestination.BREW
        // Reuse the retained extraction page directly; showExtraction/routeShortcut may select a recipe.
        showCurrent()
        if (supportFragmentManager.primaryNavigationFragment is ExtractionFragment) manualGate.claim(shot, true)
    }

    private fun restoreManualEntryOrigin() {
        extractionVisible = false
        destination = extractionOrigin ?: TaskDestination.BREW
        extractionOrigin = null
        manualEntryId = null
        manualEntryUntouched = false
        showCurrent()
        // A newer live cup (if already observed) can be presented independently on the next turn.
        scheduleManualExtraction()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) scheduleManualExtraction()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        topResumed = isTopResumedActivity
        if (topResumed) scheduleManualExtraction()
    }

    internal val currentService get() = service
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (manualEntryId != null) manualEntryUntouched = false
        if(foreground)service?.requestCoffeeRecoverySoon()
    }
    internal fun hasRememberedCoffee(): Boolean = !BuildConfig.MOCK_MODE &&
        getSharedPreferences("devices", MODE_PRIVATE).getString("coffee", null)
            ?.takeIf(BluetoothAdapter::checkBluetoothAddress) != null

    internal fun hasConnectedCoffeeBefore(): Boolean = if (BuildConfig.MOCK_MODE) {
        service?.mockCoffeePaired == true
    } else {
        getSharedPreferences("devices", MODE_PRIVATE).getBoolean("coffeeEverConnected", false) ||
            hasRememberedCoffee()
    }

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
            missingPermissions = missingBle().isNotEmpty(),
            requiresLocationService = requiresLocation,
            locationEnabled = locationEnabled,
            bluetoothEnabled = bluetoothEnabled,
        )
    }

    internal fun blePermissionsPermanentlyDenied(): Boolean {
        val missing = missingBle()
        if (missing.isEmpty() || !blePermissionRequestedOnce) return false
        return missing.none { shouldShowRequestPermissionRationale(it) }
    }

    internal fun requestBlePermissionsForWizard() {
        val missing = missingBle()
        if (missing.isEmpty()) { coffeeWizard?.resumeAfterSystemAction(); return }
        blePermissionRequestedOnce = true
        wizardPermissions.launch(missing.toTypedArray())
    }

    internal fun requestEnableBluetoothForWizard() {
        runCatching { wizardBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
            .onFailure {
                showActionableBlockDialog(
                    message = getString(R.string.coffee_guide_bluetooth_required),
                    actionLabel = getString(R.string.ux_action_open_bluetooth_settings),
                ) {
                    runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                }
            }
    }

    internal fun showActionableBlockDialog(
        message: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        if (isFinishing || isDestroyed) return
        val builder = AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
        if (actionLabel != null && onAction != null) {
            builder.setNeutralButton(actionLabel) { _, _ -> onAction() }
        }
        trackDialog(AppDialog.show(builder.create()))
    }

    internal fun openAppPermissionSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)))
        }
    }

    internal fun openLocationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
    }

    internal fun openCoffeeConnectionHelp() {
        trackDialog(CoffeeConnectionHelpDialog.show(this))
    }

    internal fun openCoffeeConnectionWizard(
        initialPasswordAddress: String? = null,
        initialDeviceName: String? = null,
        startInAuthFailure: Boolean = false,
    ) {
        if (isFinishing || isDestroyed || (extractionVisible && extractionNavigationLocked)) return
        coffeeWizard?.dismiss()
        coffeeWizard = CoffeeConnectionWizardDialog(
            host = this,
            initialPasswordAddress = initialPasswordAddress,
            initialDeviceName = initialDeviceName,
            startInAuthFailure = startInAuthFailure,
        ).also { it.show() }
    }

    internal fun onCoffeeWizardDismissed(instance: CoffeeConnectionWizardDialog) {
        if (coffeeWizard === instance) coffeeWizard = null
    }

    internal fun reconnectCoffee() = reconnectCoffee(afterSleep = false)
    internal fun reconnectCoffeeForDownlinkRecovery() {
        val owner = service
        if (owner == null || !owner.running) {
            reconnectCoffee(afterSleep = false)
            return
        }
        if (owner.isFirmwareVmActive || (BuildConfig.MOCK_MODE && !owner.isFirmwareVmActive)) {
            owner.reconnectCoffeeForDownlinkRecovery()
            shellStatus.present(service)
            return
        }
        val address = owner.lastAttemptedCoffeeAddress
            ?: getSharedPreferences("devices", MODE_PRIVATE).getString("coffee", null)
                ?.takeIf(BluetoothAdapter::checkBluetoothAddress)
        if (address == null || missingBle().isNotEmpty()) {
            openCoffeeConnectionWizard()
            return
        }
        val bluetoothReady = runCatching {
            getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        }.getOrDefault(false)
        if (!bluetoothReady) {
            openCoffeeConnectionWizard()
            return
        }
        when (owner.reconnectCoffeeForDownlinkRecovery(address)) {
            RememberedCoffeeConnection.PASSWORD_REQUIRED -> {
                openCoffeeConnectionWizard(initialPasswordAddress = address)
            }
            RememberedCoffeeConnection.BLOCKED,
            RememberedCoffeeConnection.STARTED -> Unit
        }
        shellStatus.present(service)
    }
    private fun reconnectAfterSleep() {
        // Recheck on click: a stale rendered button must not interrupt a newer operation.
        if (service?.canReconnectAfterSleep != true) { shellStatus.present(service); return }
        reconnectCoffee(afterSleep = true)
    }
    private fun reconnectCoffee(afterSleep: Boolean) {
        val snapshot = service?.snapshot
        if (!afterSleep && snapshot?.coffeeState == DeviceState.FAILED &&
            snapshot.coffeeFailure == CoffeeSessionFailure.AUTH) {
            val targetAddress = service?.lastAttemptedCoffeeAddress
                ?: getSharedPreferences("devices", MODE_PRIVATE).getString("coffee", null)
                    ?.takeIf(BluetoothAdapter::checkBluetoothAddress)
            openCoffeeConnectionWizard(
                initialPasswordAddress = targetAddress,
                startInAuthFailure = true,
            )
            return
        }
        val address=getSharedPreferences("devices",MODE_PRIVATE).getString("coffee",null)
            ?.takeIf(BluetoothAdapter::checkBluetoothAddress)
        if(address==null){openCoffeeConnectionWizard();return}
        if(missingBle().isNotEmpty()){
            openCoffeeConnectionWizard()
            return
        }
        val bluetoothReady=runCatching {getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled==true}.getOrDefault(false)
        if(!bluetoothReady){
            openCoffeeConnectionWizard()
            return
        }
        val owner=service
        if(owner==null || !owner.running){
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID) {
                beginManualBleAction()
                manualCoffeeAfterSleep=afterSleep
                manualCoffeeAddress=address
            }
            reconnectCoffeeAfterBind=true
            try {
                startForegroundService(Intent(this,MobileService::class.java))
                bindCreated()
                if(!bound)reconnectCoffeeAfterBind=false
            }catch(_:RuntimeException){reconnectCoffeeAfterBind=false;openSettingsSection("devices")}
            return
        }
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)clearManualBleActions()
        when(if (afterSleep) owner.reconnectAfterSleep(address) else owner.connectRememberedCoffee(address)){
            RememberedCoffeeConnection.PASSWORD_REQUIRED -> {
                openCoffeeConnectionWizard(initialPasswordAddress = address)
            }
            RememberedCoffeeConnection.BLOCKED -> {
                val reason=owner.snapshot.messageForDisplay {id,args->getString(id,*args)}
                    .ifBlank {getString(R.string.coffee_connection_blocked_hint)}
                showActionableBlockDialog(
                    message = reason,
                    actionLabel = getString(R.string.ux_action_open_device_hub),
                ) { openDeviceHub(DeviceHubSection.COFFEE, openDetailOnPhone = true) }
            }
            RememberedCoffeeConnection.STARTED -> Unit
        }
        shellStatus.present(service)
    }
    internal fun cancelBrewPreparationFromShell() {
        service?.cancelBrewPreparation(analyticsEntry = "nav_card")
        shellStatus.present(service)
    }

    private fun sleepNow() {
        val owner = service
        if (owner?.isNormalPreheatActive == true) {
            val targetC = owner.effectivePreheatTargetC ?: owner.brewPreparationTargetC
            if (targetC != null) {
                trackDialog(StudioPreheatConfirmDialogs.confirmSleep(this, targetC) {
                    service?.cancelPreheatAndEnterSleep(analyticsEntry = "nav_card")?.let { showActionableBlockDialog(it) }
                    shellStatus.present(service)
                })
                return
            }
        }
        owner?.enterSleepNow(analyticsEntry = "nav_card")?.let { showActionableBlockDialog(it) }
        shellStatus.present(service)
    }
    private fun openScale() {
        if (extractionVisible && extractionNavigationLocked) return
        if (service?.snapshot?.scaleState == DeviceState.READY) select(TaskDestination.SCALE)
        else startActivity(Intent(this, ScaleConnectionActivity::class.java))
    }
    private fun disconnectScale() {
        if (service?.disconnect(DeviceRole.BOOKOO) == true) {
            Toast.makeText(this, R.string.scale_manual_disconnect_pause_toast, Toast.LENGTH_SHORT).show()
        }
        shellStatus.present(service)
    }
    internal fun reconnectScale() {
        if (service?.snapshot?.scaleState == DeviceState.UNSUPPORTED) {
            openScale()
            return
        }
        val prefs = getSharedPreferences("devices", MODE_PRIVATE)
        val remembered = io.openhoyi.session.ScaleSelectionPolicy.remembered(
            prefs.getString("scale", null), prefs.getString("scaleProtocol", null))
            ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it.address) }
        if (remembered == null) { openScale(); return }
        if (missingBle().isNotEmpty()) { openScale(); return }
        val owner = service
        if (owner != null && (!BuildConfig.MANUAL_REAL_BLE_EXISTING_ID || owner.running)) {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)clearManualBleActions()
            owner.connectScale(remembered.address, remembered.protocolId)
        } else {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)beginManualBleAction()
            reconnectScaleAfterBind = remembered.address to remembered.protocolId
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID) {
                // This callsite is the explicit user-tapped reconnect, not Activity startup.
                try {
                    startForegroundService(Intent(this,MobileService::class.java))
                    bindCreated()
                    if(!bound)clearManualBleActions()
                } catch(_:RuntimeException) {
                    clearManualBleActions()
                    openScale()
                }
            } else if (!startRememberedScaleService()) reconnectScaleAfterBind = null
        }
    }
    private fun beginManualBleAction() {
        clearManualBleActions()
        manualBleDeadline=android.os.SystemClock.elapsedRealtime()+2500L
    }
    private fun drainManualBleAction() {
        if(!foreground || android.os.SystemClock.elapsedRealtime()>=manualBleDeadline) {
            clearManualBleActions()
            return
        }
        val owner=service?.takeIf {it.running} ?: return
        val target=reconnectScaleAfterBind
        val coffee=reconnectCoffeeAfterBind
        val afterSleep=manualCoffeeAfterSleep
        val coffeeAddress=manualCoffeeAddress
        val scan=scanAfterBind
        val scanOwner=scanOwnerAfterBind
        clearManualBleActions() // One actual dispatch, not a retained replay across binding.
        when {
            target!=null -> owner.connectScale(target.first,target.second)
            coffee -> if(coffeeAddress!=null && coffeeAddress==getSharedPreferences("devices",MODE_PRIVATE).getString("coffee",null))
                reconnectCoffee(afterSleep)
            scan -> owner.scan(scanOwner)
        }
    }
    private fun clearManualBleActions() {
        scanAfterBind=false
        scanOwnerAfterBind=null
        reconnectCoffeeAfterBind=false
        reconnectScaleAfterBind=null
        manualCoffeeAfterSleep=false
        manualCoffeeAddress=null
        manualBleDeadline=0L
    }
    internal fun releaseServiceBinding() {
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)clearManualBleActions()
        serviceBinding.release()
    }

    private fun bindExisting() { serviceBinding.bindExisting() }
    private fun bindCreated() { serviceBinding.bindCreated() }
    private fun startRememberedScaleService(): Boolean {
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)return false
        if (BuildConfig.MOCK_MODE) {
            startService(Intent(this, MobileService::class.java))
            bindCreated()
            return bound
        }
        val prefs = getSharedPreferences("devices", MODE_PRIVATE)
        val selection = io.openhoyi.session.ScaleSelectionPolicy.remembered(
            prefs.getString("scale", null), prefs.getString("scaleProtocol", null))
            ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it.address) }
        val knownCoffee = MobileService.hasRememberedCoffee(this)
        val auto=(application as MobileApplication).autoConnect
        val knownScale=selection!=null && (reconnectScaleAfterBind!=null || auto.enabled(DeviceRole.BOOKOO)&&!auto.paused(DeviceRole.BOOKOO))
        if (!knownScale && !knownCoffee) return false
        if (missingBle().isNotEmpty()) return false
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        return try {
            if (!adapter.isEnabled) false else {
                startForegroundService(Intent(this, MobileService::class.java).setAction(
                    if (knownCoffee) MobileService.AUTO_KNOWN_DEVICES else MobileService.AUTO_SCALE))
                bindCreated(); bound
            }
        } catch (_: RuntimeException) { false }
    }
    internal fun missingBle(): List<String> = (if (android.os.Build.VERSION.SDK_INT >= 31)
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    internal fun ensureServiceForScan(owner: Any? = null): Boolean {
        if (service?.running == true) {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)clearManualBleActions()
            service?.scan(owner); return true
        }
        return try {
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID) {
                if(!foreground)return false
                beginManualBleAction()
            }
            if (BuildConfig.MOCK_MODE) startService(Intent(this, MobileService::class.java))
            else startForegroundService(Intent(this, MobileService::class.java))
            scanAfterBind = true
            scanOwnerAfterBind = owner
            bindCreated()
            if (!bound) { scanAfterBind = false; scanOwnerAfterBind = null }
            bound
        } catch (_: RuntimeException) { scanAfterBind = false; scanOwnerAfterBind = null; false }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.getBooleanExtra(AppBackupOwner.EXTRA_BACKUP_RESTORED, false)) {
            intent.removeExtra(AppBackupOwner.EXTRA_BACKUP_RESTORED)
            (application as MobileApplication).analytics.trackBackupAction("restore", success = true)
            Toast.makeText(this, R.string.backup_restore_completed, Toast.LENGTH_LONG).show()
        }
        pendingAiCurveReference = savedInstanceState?.getString(AiCurveLibraryRoute.EXTRA_CARD)
        aiCurveReturnToChat = !isTaskRoot && (savedInstanceState?.getBoolean(AiCurveLibraryRoute.EXTRA_RETURN_TO_CHAT) ?: false)
        shortcutPreferenceFiles.forEach { (_, prefs) -> prefs.registerOnSharedPreferenceChangeListener(shortcutPreferenceListener) }
        stopShortcutPreferenceObserver = shortcutPreferences.observe(::revokeShortcutStart)
        stopExtractionDockPreferenceObserver = extractionDockPreference.observe { extractionDockRevision++ }
        stopNavigationVisibilityObserver = navigationVisibilityPreference.observe {
            if (::frame.isInitialized) frame.refreshNavigationVisibility()
        }
        destination = (savedInstanceState?.getString(STATE_DESTINATION)
            ?: intent.getStringExtra(EXTRA_INITIAL_DESTINATION))?.let { runCatching { TaskDestination.valueOf(it) }.getOrNull() }
            ?: TaskDestination.BREW
        pageId = savedInstanceState?.getInt(STATE_PAGE_ID) ?: pageId
        extractionVisible = savedInstanceState?.getBoolean(STATE_EXTRACTION)
            ?: intent.getBooleanExtra(EXTRA_OPEN_EXTRACTION, false)
        extractionOrigin=savedInstanceState?.getString("extractionOrigin")?.let {runCatching {TaskDestination.valueOf(it)}.getOrNull()}
        manualEntryId = savedInstanceState?.getString("manualExtractionEntry")
        manualEntryUntouched = savedInstanceState?.getBoolean("manualExtractionUntouched") == true
        // A killed process has no process-local observation ownership to restore.
        if (manualEntryId != null && manualEntryId != manualGate.activeId &&
            manualGate.terminalFor(requireNotNull(manualEntryId)) == null) {
            if (manualEntryUntouched) {
                extractionVisible = false
                destination = extractionOrigin ?: TaskDestination.BREW
                extractionOrigin = null
            }
            manualEntryId = null
            manualEntryUntouched = false
        }
        extractionSlot = savedInstanceState?.getInt(STATE_EXTRACTION_SLOT)
            ?: intent.getIntExtra(PresetSlots.EXTRA_SLOT, 7)
        libraryPreview = savedInstanceState?.getBundle(STATE_LIBRARY_PREVIEW)?.let { preview ->
            val baseline = if (preview.containsKey(STATE_LIBRARY_PREVIEW_TRACE)) {
                ExtractionLibraryPreview.Trace(preview.getString(STATE_LIBRARY_PREVIEW_TRACE))
            } else null
            ExtractionLibraryPreview(baseline)
        }
        scaleSettingsReturn = savedInstanceState?.getBoolean("settingsScaleReturn") ?: false
        settingsOrigin=savedInstanceState?.getString("settingsOrigin")?.let { runCatching {TaskDestination.valueOf(it)}.getOrNull() }
        val style = TaskProductVisualStyle(this)
        frame = TaskPageFrame.host(this, style, { destination }, ::select)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.page)
            setOnApplyWindowInsetsListener { _, insets ->
                frame.setSystemBarInsets(
                    EdgeToEdgeWindow.extractSystemBarInsets(insets),
                    EdgeToEdgeWindow.extractImeBottom(insets),
                )
                insets
            }
        }
        shellStatus = TaskShellStatusView(this, ::sleepNow, ::openScale, ::reconnectScale, ::disconnectScale, ::reconnectCoffee, ::reconnectAfterSleep)
        frame.installShellStatus(shellStatus)
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        val container = FrameLayout(this).apply { id = pageId; tag = "task-tab-content" }
        frame.pageContent.addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        check(findViewById<View>(pageId) === container) { "Task page container must be attached before Fragment restoration" }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { navigateBack() }
        })
        val coldOpenCurveId = if (savedInstanceState == null && extractionVisible) {
            intent.getStringExtra(EXTRA_OPEN_CURVE_ID)?.takeIf {
                it.isNotBlank() && !ShotHistory.isPassiveCurveId(it) &&
                    runCatching { (application as MobileApplication).curves.find(it) }.getOrNull() != null
            }
        } else null
        val coldRefShotId = if (savedInstanceState == null && extractionVisible) {
            intent.getStringExtra(EXTRA_REFERENCE_SHOT_ID)?.takeIf { it.isNotBlank() }
        } else null
        if (coldOpenCurveId != null) {
            getSharedPreferences("curves", MODE_PRIVATE).edit().putString("selected", coldOpenCurveId).apply()
            pendingColdPreheatCurveId = coldOpenCurveId
        }
        if (savedInstanceState == null && extractionVisible) {
            val routed = routeShortcut(extractionSlot)
            if (routed == null) { extractionVisible = false; destination = TaskDestination.BREW; pendingColdPreheatCurveId = null }
            else extractionSlot = routed
        }
        showCurrent()
        if (coldRefShotId != null && extractionVisible) {
            (supportFragmentManager.findFragmentByTag("extraction") as? ExtractionFragment)?.applyReferenceShot(coldRefShotId)
        }
        if (savedInstanceState == null) {
            MockScaleBatteryQa.captureLaunchIntent(intent, service)
            routeAiCurveLibrary(intent)
            routeHistorySource(intent)
            intent.getStringExtra("settingsSection")?.let(::openSettingsSection)
        }
    }

    override fun onStart() {
        super.onStart()
        serviceBinding.start()
        if (!startRememberedScaleService()) bindExisting()
    }

    override fun onStop() {
        clearPendingResultCurve()
        serviceBinding.stop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        (application as MobileApplication).autoConnect.refresh()
        if(service==null) { if(!startRememberedScaleService())bindExisting() }
        foreground = true
        handler.post(shellRefresh)
        coffeeWizard?.resumeAfterSystemAction()
    }
    override fun onPause() {
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)clearManualBleActions()
        manualGate.unobserve(onManualGateChanged)
        handler.removeCallbacks(manualRouteTick)
        revokeShortcutStart()
        foreground = false
        handler.removeCallbacks(shellRefresh)
        dismissTransientDialogs()
        super.onPause()
    }

    override fun onDestroy() {
        clearPendingResultCurve()
        coffeeWizard?.dismiss()
        coffeeWizard = null
        revokeShortcutStart()
        shortcutPreferenceFiles.forEach { (_, prefs) -> prefs.unregisterOnSharedPreferenceChangeListener(shortcutPreferenceListener) }
        stopShortcutPreferenceObserver?.invoke(); stopShortcutPreferenceObserver = null
        stopExtractionDockPreferenceObserver?.invoke(); stopExtractionDockPreferenceObserver = null
        stopNavigationVisibilityObserver?.invoke(); stopNavigationVisibilityObserver = null
        super.onDestroy()
    }

    private fun tag(destination: TaskDestination) = "root:${destination.name}"
    private fun create(destination: TaskDestination): Fragment = when (destination) {
        TaskDestination.BREW -> HomeFragment()
        TaskDestination.CURVES -> CurveFragment()
        TaskDestination.HISTORY -> HistoryFragment()
        TaskDestination.BEANS -> BeanInventoryFragment()
        TaskDestination.SCALE -> ScaleFragment()
        TaskDestination.SETTINGS -> AppSettingsFragment()
    }

    private var extractionOrigin:TaskDestination?=null
    private var settingsOrigin:TaskDestination?=null
    private var scaleSettingsReturn = false
    internal fun openDeviceHub(
        section: DeviceHubSection = DeviceHubSection.COFFEE,
        openDetailOnPhone: Boolean = false,
    ) {
        if (extractionVisible && extractionNavigationLocked) return
        startActivity(DeviceHubActivity.intent(this, section, openDetailOnPhone))
    }

    internal fun openSettingsSection(key: String) {
        if (extractionVisible && extractionNavigationLocked) return
        val hubTarget = DeviceHubRouting.hubSectionForSettingsRoute(key)
        if (hubTarget != null) {
            startActivity(DeviceHubActivity.intent(this, hubTarget, openDetailOnPhone = true))
            return
        }
        val origin=destination.takeIf {it!=TaskDestination.SETTINGS}
        select(TaskDestination.SETTINGS)
        if(origin!=null)settingsOrigin=origin
        (supportFragmentManager.primaryNavigationFragment as? AppSettingsFragment)?.openSection(key)
    }
    internal fun openScaleFromSettings() {
        if (extractionVisible && extractionNavigationLocked) return
        select(TaskDestination.SCALE)
        scaleSettingsReturn = true
    }
    internal fun select(next: TaskDestination) {
        clearPendingResultCurve()
        if (extractionVisible && extractionNavigationLocked) return
        if (aiCurveReturnToChat && next != TaskDestination.CURVES) {
            aiCurveReturnToChat = false
            // Let the origin close itself and route to the ordinary shell. CLEAR_TOP here
            // would match this temporary MainActivity instead of the shell below the chat.
            setResult(RESULT_OK, Intent().putExtra(AiCurveLibraryRoute.EXTRA_EXIT_DESTINATION, next.name))
            finish()
            return
        }
        revokeShortcutStart()
        if (next == destination && !extractionVisible) return
        manualEntryId = null
        manualEntryUntouched = false
        scaleSettingsReturn = false
        settingsOrigin = null
        extractionOrigin = null
        dismissTransientDialogs()
        destination = next
        extractionVisible = false
        showCurrent()
    }

    /** Navigation only: custom shortcuts select the saved recipe and retain wire slot 7. */
    private fun routeShortcut(slot: Int): Int? {
        if (slot !in 1..5) return 7
        val stored = getSharedPreferences("presets", MODE_PRIVATE).getString(PresetSlots.key(slot), null)
        return when (val route = PresetSlots.route(slot, stored, (application as MobileApplication).curves)) {
            is PresetSlots.Route.Ready -> {
                if (route.selectCurve) getSharedPreferences("curves", MODE_PRIVATE).edit()
                    .putString("selected", route.curveId).apply()
                route.wireSlot
            }
            PresetSlots.Route.Missing, PresetSlots.Route.Unavailable -> {
                Toast.makeText(this, getString(R.string.curve_slot_unavailable), Toast.LENGTH_LONG).show()
                null
            }
        }
    }

    /** Explicit Home shortcut taps only. All other navigation remains inert. */
    internal fun openShortcut(slot: Int) {
        PresetSlots.requireSlot(slot)
        if (!foreground || supportFragmentManager.isStateSaved || extractionVisible || destination != TaskDestination.BREW) return
        revokeShortcutStart()
        val stored = getSharedPreferences("presets", MODE_PRIVATE).getString(PresetSlots.key(slot), null)
        val library = (application as MobileApplication).curves
        if (PresetSlots.curveId(slot, stored, library) == PresetSlots.EMPTY) {
            select(TaskDestination.CURVES)
            return
        }
        val route = PresetSlots.route(slot, stored, library) as? PresetSlots.Route.Ready
            ?: run { Toast.makeText(this, R.string.curve_slot_unavailable, Toast.LENGTH_LONG).show(); return }
        launchHomeCurve(slot, route) {
            getSharedPreferences("presets", MODE_PRIVATE).getString(PresetSlots.key(slot), null) == stored &&
                PresetSlots.route(slot, stored, library) == route
        }
    }

    /** Explicit Home lever-slot tap: aligns with A–D/last-cup launch while preserving UNKNOWN recovery. */
    internal fun openLeverCurve() {
        if (!foreground || supportFragmentManager.isStateSaved || extractionVisible || destination != TaskDestination.BREW) return
        revokeShortcutStart()
        val app = application as MobileApplication
        val owner = service
        val address = owner?.leverDeviceAddress
        val store = app.leverRecipes
        val library = app.curves
        when (val action = HomeLeverShortcut.decideTap(address, store, library)) {
            HomeLeverShortcut.TapAction.Ignore -> return
            is HomeLeverShortcut.TapAction.Blocked -> {
                Toast.makeText(this, action.messageRes, Toast.LENGTH_LONG).show()
                return
            }
            is HomeLeverShortcut.TapAction.OpenDetails -> {
                action.unavailableMessageRes?.let {
                    Toast.makeText(this, it, Toast.LENGTH_LONG).show()
                }
                MachineLeverRecipeUi.details(this)
                return
            }
            is HomeLeverShortcut.TapAction.Launch -> {
                if (!getSharedPreferences("curves", MODE_PRIVATE).edit()
                        .putString("selected", action.item.id).commit()) {
                    Toast.makeText(this, R.string.curve_slot_unavailable, Toast.LENGTH_LONG).show()
                    return
                }
                launchHomeCurve(7, PresetSlots.Route.Ready(action.item.id, 7, true)) {
                    owner != null &&
                        service === owner &&
                        owner.leverDeviceAddress == action.address &&
                        !store.blocked &&
                        store.attemptFor(action.address)?.state != MachineLeverRecipeStore.State.UNKNOWN &&
                        store.recordFor(action.address) == action.record &&
                        library.find(action.item.id)?.let(library::canStart) == true
                }
            }
        }
    }

    internal fun lastCurveReference(): HomeLastCurve.Reference? {
        val app = application as MobileApplication
        // Loading history migrates positively observed uses into the permanent ledger first.
        val history = runCatching { app.history }.getOrNull() ?: return null
        val ledger = app.curveUsageResult.getOrNull() ?: return null
        val recent = history.entries.firstOrNull {
            !ShotHistory.isPassiveCurveId(it.curveId) && it.slot != ShotHistory.RIGHT_LEVER_SLOT && it.observedRunning
        }
            ?.let { CurveUsage(it.id, it.curveId, it.startedAtMs) }
        return HomeLastCurve.Reference(ledger.latest(), recent)
    }

    internal fun resolveLastCurve(reference: HomeLastCurve.Reference? = lastCurveReference()): HomeLastCurve {
        val app = application as MobileApplication
        return reference?.let { HomeLastCurve.from(it.latest, app.curves.items, it.recentObserved, app.curves::canStart) }
            ?: HomeLastCurve.DataUnavailable
    }

    internal fun openLastCurve(ready: HomeLastCurve.Ready, reference: HomeLastCurve.Reference) {
        if (!foreground || supportFragmentManager.isStateSaved || extractionVisible || destination != TaskDestination.BREW) return
        revokeShortcutStart()
        if (lastCurveReference() != reference || resolveLastCurve(reference) != ready) return
        // Slot 7 re-resolves the committed selection in the fragment and service.
        if (!getSharedPreferences("curves", MODE_PRIVATE).edit().putString("selected", ready.item.id).commit()) {
            Toast.makeText(this, R.string.task_brew_usage_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        launchHomeCurve(7, PresetSlots.Route.Ready(ready.item.id, 7, true)) {
            lastCurveReference() == reference && resolveLastCurve(reference) == ready
        }
    }

    private sealed interface ShortcutEntry {
        data class Home(val sourceSlot: Int) : ShortcutEntry
        data class Live(val fragment: ExtractionFragment) : ShortcutEntry
    }

    internal fun liveShortcutChoices(): List<LiveShortcutChoice> =
        LiveShortcutChoice.slots.map(::liveShortcutChoice)

    private fun liveShortcutChoice(slot: Int): LiveShortcutChoice {
        val library = (application as MobileApplication).curves
        val presets = getSharedPreferences("presets", MODE_PRIVATE)
        val stored = presets.getString(PresetSlots.key(slot), null)
        val id = PresetSlots.curveId(slot, stored, library)
        val item = library.find(id)
        return LiveShortcutChoice(slot, stored, id, item,
            (PresetSlots.route(slot, stored, library) as? PresetSlots.Route.Ready)
                ?.takeIf { item != null && library.canStart(item) })
    }

    internal fun liveShortcutSession(fragment: ExtractionFragment): LiveShortcutSession<MobileService>? {
        if (!isLiveShortcutContext(fragment)) return null
        val owner = service ?: return null
        val device = owner.shortcutDeviceIdentity ?: return null
        return LiveShortcutSession(owner, device, liveServiceRevision, livePresetRevision, liveShortcutLibraryRevision())
    }

    private fun liveShortcutLibraryRevision() = (application as MobileApplication).libraryRevision

    private fun matchesLiveShortcutSession(session: LiveShortcutSession<MobileService>): Boolean =
        session.matches(service, service?.shortcutDeviceIdentity, liveServiceRevision, livePresetRevision, liveShortcutLibraryRevision())

    internal fun liveShortcutBlock(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>? = null): String? {
        if (!isLiveShortcutContext(fragment)) return getString(R.string.shortcut_start_cancelled)
        val owner = service ?: return getString(R.string.service_unavailable)
        if (!owner.running || owner.snapshot.coffeeState != DeviceState.READY || owner.shortcutDeviceIdentity == null)
            return getString(R.string.service_unavailable)
        if (session != null && !matchesLiveShortcutSession(session)) return getString(R.string.shortcut_start_cancelled)
        // Only active extraction, scale preflight and recovery block Dock taps; preheat stays switchable.
        return LiveShortcutChoice.operationBlock(getString(R.string.extraction_shortcuts_busy),
            ShotGate.active(owner.shotState), owner.manualShotActive, owner.scalePreflight,
            shortcutStart?.pending() == true, owner.machineControlSafetyMessage)
    }

    private fun isLiveShortcutContext(fragment: ExtractionFragment): Boolean =
        foreground && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !supportFragmentManager.isStateSaved && extractionVisible &&
            supportFragmentManager.primaryNavigationFragment === fragment && fragment.shortcutStartVisible

    internal fun openExtractionDockSlot(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>,
                                        shown: LiveShortcutChoice) {
        if (!extractionPageHost.extractionDockAllowed(fragment) || !extractionDockPreference.enabled) return
        val dockRevision = extractionDockRevision
        val route = revalidateLiveShortcut(fragment, session, shown) ?: return
        launchShortcut(ShortcutEntry.Live(fragment), route) {
            // The Dock collapses during this request's own preflight; its visibility isn't authorization.
            !extractionPageHost.observeOnly && extractionDockPreference.enabled &&
                extractionDockRevision == dockRevision &&
                matchesLiveShortcutSession(session) && liveShortcutChoice(shown.slot) == shown
        }
    }

    internal fun openOfflineExtractionDockSlot(fragment: ExtractionFragment, shown: LiveShortcutChoice) {
        if (!extractionPageHost.extractionDockAllowed(fragment) || !extractionDockPreference.enabled) return
        if (service?.let(::liveShortcutBusy) == true) return
        if (shown.curveId == PresetSlots.EMPTY) {
            select(TaskDestination.CURVES)
            return
        }
        val route = shown.route ?: run {
            showActionableBlockDialog(
                message = getString(R.string.curve_slot_unavailable),
                actionLabel = getString(R.string.ux_action_choose_curve),
            ) { select(TaskDestination.CURVES) }
            return
        }
        selectLiveShortcutRecipe(fragment, route)
    }

    private fun canChooseLiveShortcut(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>): Boolean {
        if (!isLiveShortcutContext(fragment)) return false
        // A stale tap during an active shot is inert and must not cover the STOP action.
        if (service?.let(::liveShortcutBusy) == true) return false
        val reason = liveShortcutBlock(fragment, session) ?: return true
        showActionableBlockDialog(reason)
        return false
    }

    private fun liveShortcutBusy(owner: MobileService): Boolean =
        ShotGate.active(owner.shotState) || owner.manualShotActive || owner.scalePreflight

    private fun revalidateLiveShortcut(fragment: ExtractionFragment, session: LiveShortcutSession<MobileService>,
                                       shown: LiveShortcutChoice): PresetSlots.Route.Ready? {
        if (!canChooseLiveShortcut(fragment, session) || shown.slot !in LiveShortcutChoice.slots) return null
        return shown.route?.takeIf { liveShortcutChoice(shown.slot) == shown }
            ?: run { Toast.makeText(this, R.string.curve_slot_unavailable, Toast.LENGTH_LONG).show(); null }
    }

    /** Local selection only; the service still owns the current trace and all machine actions. */
    private fun selectLiveShortcutRecipe(fragment: ExtractionFragment, route: PresetSlots.Route.Ready): Boolean {
        revokeShortcutStart()
        if (route.selectCurve && !getSharedPreferences("curves", MODE_PRIVATE).edit()
                .putString("selected", route.curveId).commit()) {
            Toast.makeText(this, R.string.curve_slot_unavailable, Toast.LENGTH_LONG).show()
            return false
        }
        extractionSlot = route.wireSlot
        beginRecipePreparation(fragment)
        fragment.setPresetSlot(extractionSlot, refresh = true)
        return true
    }

    private fun beginRecipePreparation(
        fragment: ExtractionFragment? = supportFragmentManager.findFragmentByTag("extraction") as? ExtractionFragment,
    ) {
        val owner = service
        libraryPreview = ExtractionLibraryPreview(owner?.let { ExtractionLibraryPreview.Trace(it.chartTraceIdentity) })
        if (extractionPageHost.hidesRetainedCup(owner)) {
            fragment?.clearReference()
        }
    }

    private fun launchHomeCurve(sourceSlot: Int, route: PresetSlots.Route.Ready, sourceValid: () -> Boolean) =
        launchShortcut(ShortcutEntry.Home(sourceSlot), route, sourceValid)

    /** Only explicit entry taps reach dispatch. Restoring a selection never restores a permit. */
    private fun launchShortcut(entry: ShortcutEntry, route: PresetSlots.Route.Ready, sourceValid: () -> Boolean) {
        val requestedAt = MobileMonotonicClock.elapsedRealtime()
        val owner = service
        val library = (application as MobileApplication).curves
        val expected = owner?.let { library.resolve(route.curveId, it.scaleWeightControlActive, route.wireSlot) }
        val expectedItem = library.find(route.curveId)
        val app = application as MobileApplication
        val curveRevision = app.libraryRevision
        val configurationRevision = owner?.shortcutConfigurationRevision
        val settings = owner?.snapshot?.settings
        val device = owner?.shortcutDeviceIdentity
        val preference = shortcutPreferences.read()
        val preferenceRevision = shortcutPreferences.revision
        val alreadyPreparingThisRecipe = owner != null && expected != null &&
            owner.brewPreparationKeepsPermit &&
            owner.effectivePreheatProfileId == expected.id &&
            owner.effectivePreheatTargetC == expected.temperatureC &&
            extractionSlot == route.wireSlot &&
            (route.wireSlot != 7 || getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null) == route.curveId)
        if (entry is ShortcutEntry.Live && alreadyPreparingThisRecipe) {
            if (!extractionPageHost.hidesRetainedCup(owner)) {
                beginRecipePreparation(entry.fragment)
                entry.fragment.setPresetSlot(extractionSlot, refresh = true)
            }
            return
        }
        val hadReadyPreparation = owner != null && expected != null &&
            owner.brewPreparationState == BrewPreparation.State.READY &&
            owner.brewPreparationProfileId == expected.id &&
            owner.brewPreparationTargetC == expected.temperatureC
        val fragment = when (entry) {
            is ShortcutEntry.Home -> {
                showExtraction(entry.sourceSlot, freshPreparation = true)
                supportFragmentManager.primaryNavigationFragment as? ExtractionFragment ?: return
            }
            is ShortcutEntry.Live -> {
                // Do not re-route via Home/navigation. The displayed choice was revalidated.
                if (!selectLiveShortcutRecipe(entry.fragment, route)) return
                entry.fragment
            }
        }
        if (owner == null || expected == null) {
            if (preference.startsOnTap) {
                showActionableBlockDialog(
                    message = getString(if (owner == null) R.string.service_unavailable else R.string.extraction_choose_startable),
                    actionLabel = getString(if (owner == null) R.string.ux_action_open_device_hub else R.string.ux_action_choose_curve),
                ) {
                    if (owner == null) openDeviceHub(DeviceHubSection.COFFEE, openDetailOnPhone = true)
                    else select(TaskDestination.CURVES)
                }
            }
            return
        }
        fun preparationContextValid() =
            isLiveShortcutContext(fragment) && service === owner && owner.running &&
                device != null && owner.shortcutDeviceIdentity == device && owner.snapshot.settings == settings &&
                owner.shortcutConfigurationRevision == configurationRevision &&
                app.libraryRevision == curveRevision &&
                extractionSlot == route.wireSlot && sourceValid() &&
                (route.wireSlot != 7 || getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null) == route.curveId) &&
                library.resolve(route.curveId, owner.scaleWeightControlActive, route.wireSlot) == expected &&
                library.find(route.curveId) == expectedItem && library.validated(expected)
        fun startContextValid() =
            preparationContextValid() &&
                preference.startsOnTap && shortcutPreferences.read() == preference &&
                shortcutPreferences.revision == preferenceRevision

        // Home Dock and Extraction Dock share one heating rule:
        // Cafe mode ignores recipe temperature; Studio mode prepares temperature whenever needed.
        val preheatPermit = if (device != null) {
            ShortcutStartPermit(requestedAt, MobileMonotonicClock::elapsedRealtime, ::preparationContextValid)
        } else null
        val settlePreheatPermit: (() -> Unit)? = preheatPermit?.let { permit ->
            {
                permit.revoke()
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    if (shortcutStart === permit) shortcutStart = null
                } else {
                    handler.post { if (shortcutStart === permit) shortcutStart = null }
                }
            }
        }
        if (preheatPermit != null) shortcutStart = preheatPermit
        val preheatEntry = when (entry) {
            is ShortcutEntry.Home -> "home"
            is ShortcutEntry.Live -> "extraction_dock"
        }
        val preheatMessage = owner.useCurveForPreheat(
            expected.id,
            expected.scaleMode,
            route.wireSlot,
            preheatPermit?.let { it::allows },
            onPermitSettled = settlePreheatPermit,
            analyticsEntry = preheatEntry,
        )
        if (preheatMessage != null) {
            settlePreheatPermit?.invoke()
            showPreheatFeedbackIfUncovered(owner, preheatMessage)
            fragment.setPresetSlot(extractionSlot, refresh = true)
            return
        }
        val activeNonMatchingPrep = owner.brewPreparationState != BrewPreparation.State.IDLE && !hadReadyPreparation
        val studioBlock = owner.studioStartBlock(expected)
        if (activeNonMatchingPrep || studioBlock != null) {
            if (studioBlock != null && !owner.machineBrewSettingsAvailable) {
                owner.refreshBrewSettingsIfStale()
            }
            if (!owner.brewPreparationKeepsPermit) {
                settlePreheatPermit?.invoke()
                if (owner.brewPreparationState == BrewPreparation.State.IDLE && preference.startsOnTap && studioBlock != null) {
                    showActionableBlockDialog(studioBlock)
                }
            }
            fragment.setPresetSlot(extractionSlot, refresh = true)
            return
        }
        settlePreheatPermit?.invoke()
        if (!preference.startsOnTap) return
        val permit = ShortcutStartPermit(requestedAt, MobileMonotonicClock::elapsedRealtime) {
            startContextValid() && owner.studioStartBlock(expected) == null
        }
        shortcutStart = permit
        val shortcutTriggerSource = when (entry) {
            is ShortcutEntry.Home -> if (entry.sourceSlot in 1..5) "home_quick_slot" else "continue_cup"
            is ShortcutEntry.Live -> "extraction_dock"
        }
        fragment.tryShortcutStart(expected, permit, triggerSource = shortcutTriggerSource)
    }

    private fun extractionSwitchBlockedMessage(): String? {
        if (extractionNavigationLocked) return getString(R.string.extraction_switch_blocked_active)
        return service?.machineControlSafetyMessage?.takeIf { it.isNotBlank() }
    }

    private fun showExtractionSwitchBlockedDialog(message: String) {
        if (isFinishing || isDestroyed) return
        val dialog = AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        trackDialog(AppDialog.show(dialog))
    }

    internal fun scheduleUseCurveFromResult(profileId: String, slot: Int = 7) {
        if (!pendingResultCurve.schedule(profileId, slot)) return
        window.decorView.removeCallbacks(consumePendingResultCurveAction)
        window.decorView.post(consumePendingResultCurveAction)
    }

    internal fun scheduleOpenExtractionFromResult(slot: Int = 7) {
        window.decorView.post {
            if (!isFinishing && !isDestroyed && !supportFragmentManager.isStateSaved) {
                showExtraction(slot)
            }
        }
    }

    private fun clearPendingResultCurve() {
        pendingResultCurve.clear()
        window?.decorView?.removeCallbacks(consumePendingResultCurveAction)
    }

    private fun consumePendingResultCurve() {
        val ready = !isFinishing && !isDestroyed && !supportFragmentManager.isStateSaved
        val request = pendingResultCurve.takeReady(ready) ?: return
        window.decorView.removeCallbacks(consumePendingResultCurveAction)
        useCurve(request.profileId, request.slot)
    }

    internal fun useCurve(profileId: String, slot: Int = 7) {
        clearPendingResultCurve()
        extractionSwitchBlockedMessage()?.let { reason ->
            showExtractionSwitchBlockedDialog(reason)
            return
        }
        if (slot == 7) {
            getSharedPreferences("curves", MODE_PRIVATE).edit().putString("selected", profileId).apply()
        }
        showExtraction(slot, freshPreparation = true)
        val owner = service ?: run {
            pendingColdPreheatCurveId = profileId
            return
        }
        val profile = (application as MobileApplication).curves.resolve(profileId,
            owner.scaleWeightControlActive, extractionSlot) ?: return
        owner.useCurveForPreheat(profile.id, profile.scaleMode, extractionSlot)?.let {
            showPreheatFeedbackIfUncovered(owner, it)
        }
    }

    private fun isExtractionPreheatFeedbackCoveredByIsland(owner: MobileService?): Boolean {
        if (!extractionVisible || owner == null) return false
        val app = application as MobileApplication
        val snap = owner.snapshot
        val currentDose = app.beanPreparationResult.getOrNull()?.current()?.takeIf { it.shotId == null && !it.isReadyForBrew }
        val selectedCurveId = if (extractionSlot == 7) {
            getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        } else {
            PresetSlots.curveId(
                extractionSlot,
                getSharedPreferences("presets", MODE_PRIVATE).getString(PresetSlots.key(extractionSlot), null),
                app.curves,
            )
        }
        val selectedProfile = selectedCurveId?.let {
            app.curves.resolve(it, owner.scaleWeightControlActive, extractionSlot)
        }
        val showPreheatRecovery = owner.running &&
            owner.manualSafetyMessage == null &&
            owner.machineWriteRecoveryKind == io.openhoyi.session.MachineWriteRecoveryState.Kind.BREW_WAIT &&
            !owner.brewWaitConsumedByActiveShot &&
            owner.machineWriteAcknowledgementAvailable
        val genericUnknown = !showPreheatRecovery && (
            owner.brewPreparationState == BrewPreparation.State.UNKNOWN ||
                !owner.manualSafetyMessage.isNullOrBlank() ||
                !owner.machineControlAttentionMessage.isNullOrBlank()
            )
        val facts = ExtractionIslandQueue.Facts(
            extracting = ShotGate.active(owner.shotState) || owner.manualShotActive || owner.rightLeverAutoActive,
            observeOnly = extractionPageHost.observeOnly,
            running = owner.running,
            alarmBits = snap.alarmBits,
            primaryAlarmShortLabel = null,
            alarmDetail = null,
            preheatRecoveryUnknown = showPreheatRecovery,
            genericWriteUnknown = genericUnknown,
            unknownDetail = null,
            unconfirmedDoseBeanName = currentDose?.beanName,
            unconfirmedDoseAmountMg = currentDose?.amountMg,
            studio = snap.settings?.flags?.and(0x04) == 0x04,
            targetTempC = selectedProfile?.temperatureC,
            correctedTempHundredthsC = owner.displayCorrectedBrewTemperature() ?: owner.currentCorrectedBrewTemperature(),
        )
        return ExtractionIslandPolicy.shouldSuppressPreheatToast(facts)
    }

    private fun showPreheatFeedbackIfUncovered(owner: MobileService?, message: String) {
        if (isExtractionPreheatFeedbackCoveredByIsland(owner)) {
            PreheatToast.dismiss(this)
            return
        }
        PreheatToast.show(this, message)
    }

    internal fun openCurveWithReference(curveId: String?, referenceShotId: String) {
        clearPendingResultCurve()
        extractionSwitchBlockedMessage()?.let { reason ->
            showExtractionSwitchBlockedDialog(reason)
            return
        }
        val targetCurveId = curveId?.takeIf {
            !ShotHistory.isPassiveCurveId(it) && runCatching { (application as MobileApplication).curves.find(it) }.getOrNull() != null
        }
        if (targetCurveId != null) {
            useCurve(targetCurveId, slot = 7)
        } else {
            showExtraction(7, freshPreparation = true)
        }
        (supportFragmentManager.findFragmentByTag("extraction") as? ExtractionFragment)?.applyReferenceShot(referenceShotId)
    }

    private fun leaveCurvePreparation() {
        service?.leaveAutoPreheat()?.let { showPreheatFeedbackIfUncovered(service, it) }
    }

    fun showExtraction(slot: Int = 7) = showExtraction(slot, freshPreparation = false)

    private fun showExtraction(slot: Int, freshPreparation: Boolean) {
        clearPendingResultCurve()
        revokeShortcutStart()
        val wireSlot = routeShortcut(slot) ?: return
        manualEntryId = null
        manualEntryUntouched = false
        if(!extractionVisible)extractionOrigin=destination
        dismissTransientDialogs()
        destination = TaskDestination.BREW
        extractionSlot = wireSlot
        extractionVisible = true
        if (freshPreparation) beginRecipePreparation() else libraryPreview = null
        showCurrent()
    }

    private fun showCurrent() {
        (application as MobileApplication).releaseUpdates.interruptInstallLease()
        if (supportFragmentManager.isStateSaved) { pendingShow = true; return }
        pendingShow = false
        if (!extractionVisible) libraryPreview = null
        val chosen = if (extractionVisible) "extraction" else tag(destination)
        val transaction = supportFragmentManager.beginTransaction()
        val selected = supportFragmentManager.findFragmentByTag(chosen)
            ?: (if (extractionVisible) ExtractionFragment().apply {
                arguments = Bundle().apply { putInt(PresetSlots.EXTRA_SLOT, extractionSlot) }
            } else create(destination)).also { transaction.add(pageId, it, chosen) }
        if (extractionVisible) (selected as? ExtractionFragment)?.let {
            it.setPresetSlot(extractionSlot)
        }
        supportFragmentManager.fragments.forEach { fragment ->
            if (fragment.tag == chosen) {
                transaction.show(fragment).setMaxLifecycle(fragment, Lifecycle.State.RESUMED)
            } else {
                transaction.hide(fragment).setMaxLifecycle(fragment, Lifecycle.State.STARTED)
            }
        }
        transaction.setPrimaryNavigationFragment(selected)
        transaction.commitNow()
        frame.applyCurrentInsets()
        frame.navigation.setNavigationLocked(extractionNavigationLocked && extractionVisible)
        frame.navigation.refreshSelection()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        revokeShortcutStart()
        outState.putString("extractionOrigin",extractionOrigin?.name)
        outState.putString("settingsOrigin",settingsOrigin?.name)
        outState.putBoolean("settingsScaleReturn", scaleSettingsReturn)
        outState.putString(AiCurveLibraryRoute.EXTRA_CARD, pendingAiCurveReference)
        outState.putBoolean(AiCurveLibraryRoute.EXTRA_RETURN_TO_CHAT, aiCurveReturnToChat)
        outState.putString(STATE_DESTINATION, destination.name)
        outState.putInt(STATE_PAGE_ID, pageId)
        outState.putBoolean(STATE_EXTRACTION, extractionVisible)
        outState.putInt(STATE_EXTRACTION_SLOT, extractionSlot)
        libraryPreview?.let { preview ->
            outState.putBundle(STATE_LIBRARY_PREVIEW, Bundle().apply {
                preview.baseline?.let { putString(STATE_LIBRARY_PREVIEW_TRACE, it.id) }
            })
        }
        outState.putString("manualExtractionEntry", manualEntryId)
        outState.putBoolean("manualExtractionUntouched", manualEntryUntouched)
        super.onSaveInstanceState(outState)
    }

    override fun onPostResume() {
        super.onPostResume()
        if (pendingShow) showCurrent()
        consumePendingResultCurve()
        manualGate.observe(onManualGateChanged)
        scheduleManualExtraction()
        // ComponentActivity marks its lifecycle RESUMED after this callback returns.
        // Retry on the next main-loop turn; consume rechecks pause/state-save and reads
        // the latest pending request rather than capturing an obsolete intent.
        window.decorView.post { consumeAiCurveLibraryRoute() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        clearPendingResultCurve()
        // Ordinary navigation must also unwind the chat relationship, not merely hide its flag.
        if (aiCurveReturnToChat && !(intent.hasExtra(AiCurveLibraryRoute.EXTRA_CARD) &&
                intent.getBooleanExtra(AiCurveLibraryRoute.EXTRA_RETURN_TO_CHAT, false))) {
            aiCurveReturnToChat = false
            setResult(RESULT_OK, Intent().putExtra(AiCurveLibraryRoute.EXTRA_EXIT_INTENT, Intent(intent)))
            finish()
            return
        }
        // A newer navigation intent supersedes any deferred AI browse request.
        pendingAiCurveReference = null
        aiCurveReturnToChat = false
        setIntent(intent)
        MockScaleBatteryQa.captureLaunchIntent(intent, service)
        refreshShellStatusNow()
        if (extractionVisible && extractionNavigationLocked) return
        if (intent.getBooleanExtra(EXTRA_OPEN_EXTRACTION, false)) {
            val openCurveId = intent.getStringExtra(EXTRA_OPEN_CURVE_ID)?.takeIf { it.isNotBlank() }
            val refShotId = intent.getStringExtra(EXTRA_REFERENCE_SHOT_ID)?.takeIf { it.isNotBlank() }
            if (refShotId != null) {
                openCurveWithReference(openCurveId, refShotId)
            } else if (openCurveId != null) {
                useCurve(openCurveId, slot = 7)
            } else {
                showExtraction(intent.getIntExtra(PresetSlots.EXTRA_SLOT, 7))
            }
        }
        else if(!intent.hasExtra("settingsSection")) intent.getStringExtra(EXTRA_INITIAL_DESTINATION)?.let { name ->
            runCatching { TaskDestination.valueOf(name) }.getOrNull()?.let(::select)
        }
        routeAiCurveLibrary(intent)
        routeHistorySource(intent)
        intent.getStringExtra("settingsSection")?.let(::openSettingsSection)
    }

    private fun routeAiCurveLibrary(intent: Intent) {
        if (!intent.hasExtra(AiCurveLibraryRoute.EXTRA_CARD)) return
        // A dedicated browse Activity sits above the original live chat. Never clear/relaunch it.
        aiCurveReturnToChat = !isTaskRoot && intent.getBooleanExtra(AiCurveLibraryRoute.EXTRA_RETURN_TO_CHAT, false)
        intent.removeExtra(AiCurveLibraryRoute.EXTRA_RETURN_TO_CHAT)
        val encoded = intent.getStringExtra(AiCurveLibraryRoute.EXTRA_CARD)
        intent.removeExtra(AiCurveLibraryRoute.EXTRA_CARD)
        pendingAiCurveReference = encoded?.takeIf { it.toByteArray(Charsets.UTF_8).size <= AiCurveCard.MAX_ENCODED_BYTES } ?: ""
        consumeAiCurveLibraryRoute()
    }

    private fun consumeAiCurveLibraryRoute() {
        val encoded = pendingAiCurveReference ?: return
        // onCreate's commitNow can attach a Fragment before onCreateView has run.
        // Keep the evidence pending until onPostResume, including cold launches/recreation.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || supportFragmentManager.isStateSaved) return
        val library = (application as MobileApplication).curves
        val item = AiCurveLibraryRoute.receive(encoded, library::find)
        if (item == null) {
            pendingAiCurveReference = null
            AppDialog.show(android.app.AlertDialog.Builder(this).setMessage(if (resources.configuration.locales[0].language == "zh")
                "来源曲线不存在或已变化，请返回聊天重新获取。" else "The source curve is missing or changed. Return to chat and request it again.")
                .setPositiveButton(android.R.string.ok, null).create())
            return
        }
        select(TaskDestination.CURVES)
        if (pendingShow || supportFragmentManager.isStateSaved) return
        val fragment = supportFragmentManager.findFragmentByTag(tag(TaskDestination.CURVES)) as? CurveFragment ?: return
        if (fragment.view == null || !fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        pendingAiCurveReference = null
        fragment.openAiCurveReference(AiCurveCard.recommendation(item))
    }

    private fun routeHistorySource(intent: Intent) {
        val journal = when (intent.getStringExtra(HistoryActivity.EXTRA_HISTORY_SOURCE)) {
            HistoryActivity.SOURCE_JOURNAL -> true
            HistoryActivity.SOURCE_LOCAL -> false
            else -> return
        }
        (supportFragmentManager.findFragmentByTag(tag(TaskDestination.HISTORY)) as? HistoryFragment)?.showSource(journal)
    }

    internal fun returnToAiCurveChat(): Boolean {
        if (!aiCurveReturnToChat || extractionVisible || destination != TaskDestination.CURVES) return false
        aiCurveReturnToChat = false
        finish()
        return true
    }

    private fun navigateBack() {
        clearPendingResultCurve()
        if (extractionVisible && extractionNavigationLocked) {
            val now = MobileMonotonicClock.elapsedRealtime()
            if (now - lastLockedBackHintAtMs >= 1_500L) {
                lastLockedBackHintAtMs = now
                PreheatToast.show(this, getString(R.string.ux_extraction_back_locked))
            }
            return
        }
        revokeShortcutStart()
        if (returnToAiCurveChat()) return
        val current = supportFragmentManager.primaryNavigationFragment
        val consumed = when (current) {
            is CurveFragment -> current.consumeBack()
            is HistoryFragment -> current.consumeBack()
            is BeanInventoryFragment -> current.consumeBack()
            else -> false
        }
        if (consumed) return
        if (!extractionVisible && scaleSettingsReturn && destination == TaskDestination.SCALE) { select(TaskDestination.SETTINGS); return }
        if (extractionVisible) {
            backPressExitPolicy.reset()
            if (manualEntryId != null) restoreManualEntryOrigin()
            else { extractionVisible = false; destination=extractionOrigin ?: TaskDestination.BREW; extractionOrigin=null; showCurrent() }
        }
        else if(destination==TaskDestination.SETTINGS && settingsOrigin!=null) { backPressExitPolicy.reset(); select(requireNotNull(settingsOrigin)) }
        else if (destination != TaskDestination.BREW) { backPressExitPolicy.reset(); select(TaskDestination.BREW) }
        else if (backPressExitPolicy.onBackPressed(MobileMonotonicClock.elapsedRealtime())) finish()
        else PreheatToast.show(this, getString(R.string.ux_back_press_exit_again))
    }

    companion object {
        const val EXTRA_INITIAL_DESTINATION = "io.openhoyi.mobile.initial_destination"
        const val EXTRA_OPEN_EXTRACTION = "io.openhoyi.mobile.open_extraction"
        const val EXTRA_OPEN_CURVE_ID = "io.openhoyi.mobile.open_curve_id"
        const val EXTRA_REFERENCE_SHOT_ID = "io.openhoyi.mobile.reference_shot_id"
        private const val STATE_DESTINATION = "task.destination"
        private const val STATE_PAGE_ID = "task.page_id"
        private const val STATE_EXTRACTION = "task.extraction"
        private const val STATE_EXTRACTION_SLOT = "task.extraction_slot"
        private const val STATE_LIBRARY_PREVIEW = "task.library_preview"
        private const val STATE_LIBRARY_PREVIEW_TRACE = "traceId"
    }
}

/**
 * Holds a deferred curve-switch request produced inside a Fragment's ActivityResult callback so
 * [MainActivity] never commits a Fragment transaction synchronously inside FragmentManager's
 * ON_START dispatch (`FragmentManager.dispatchStateChange`).
 */
internal class PendingResultCurveRoute {
    data class Request(val profileId: String, val slot: Int)

    private var pending: Request? = null

    fun schedule(profileId: String, slot: Int = 7): Boolean {
        if (profileId.isBlank()) return false
        pending = Request(profileId, slot)
        return true
    }

    fun clear() {
        pending = null
    }

    fun takeReady(canDispatch: Boolean): Request? {
        if (!canDispatch) return null
        val next = pending ?: return null
        pending = null
        return next
    }
}
