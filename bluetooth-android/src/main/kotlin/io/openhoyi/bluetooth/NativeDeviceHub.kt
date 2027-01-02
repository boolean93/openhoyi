package io.openhoyi.bluetooth

import android.content.Context
import android.bluetooth.BluetoothManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.openhoyi.protocol.*
import io.openhoyi.session.*

/** Callback sink for in-process virtual GATT drivers (e.g., Mock firmware VM). */
interface VirtualGattEvents {
    fun onComplete(generation: Long, token: Long, result: OperationResult)
    fun onDisconnected(generation: Long, reason: String)
    fun onNotification(generation: Long, endpoint: Endpoint, bytes: ByteArray, capturedAtMs: Long)
}

/** In-process GattDriver that pushes asynchronous completions and notifications into DeviceSession. */
interface VirtualGattDriver : GattDriver {
    fun attach(events: VirtualGattEvents, trace: (WireTrace) -> Unit)
}

/** Explicit pair: a detached hub may not fall back to Android transport for either role. */
class DetachedNativeDrivers(
    val coffee: GattDriver,
    val scale: GattDriver,
    val clock: () -> Long,
    val runTicker: Boolean = false,
)

/** Service/application-owned integration. The host persists only addresses reported as successfully ready. */
class NativeDeviceHub(private val context:Context,rememberedScaleAddress:String?=null,
    private val onScaleRemembered:(String)->Unit={},
    private val onState:(DeviceRole,DeviceState)->Unit={_,_->},
    private val onCoffee:(HoyiMessage)->Unit={},
    private val diagnostic:(String)->Unit={},
    private val trace:(DeviceRole,WireTrace)->Unit={_,_->},
    legacyVerifiedStartFrames:Set<String> = emptySet(),
    tareStorage:StandaloneTare.Storage? = null,
    private val onScaleObservation:(ScaleObservation)->Unit = {},
    rememberedScaleProtocolId:String?=null,
    private val onScaleSelectionRemembered:(address:String,protocolId:String)->Unit={_,_->},
    customPressureStartPermit:(StartParameters)->Boolean={false},
    customCurveStartPermit:(StartParameters)->Boolean={false},
    private val onCoffeeReconnect:(String)->Boolean={false},
    rememberedScaleSuppressed:Boolean=false,
    private val automaticAllowed:(DeviceRole)->Boolean={true},
    trackCoffeeDelivery:Boolean=false,
    private val detachedDrivers:DetachedNativeDrivers?=null,
    private val onCoffeeTimed:((HoyiMessage,Long)->Unit)?=null,
    private val onStopResend:(StopResendEvent)->Unit={},
    private val onMalformedCoffeeFrame:(Long)->Unit={}) : AutoCloseable {
    init {check(Looper.myLooper()==Looper.getMainLooper())}
    private val handler=Handler(Looper.getMainLooper())
    private var remembered=ScaleSelectionPolicy.remembered(rememberedScaleAddress,rememberedScaleProtocolId)
    private var candidate:ScaleSelection?=null
    private var scaleRequest=0L
    private class ScaleOwner(val device:AndroidDevice,val control:ScaleSessionControl):AutoCloseable {
        override fun close()=device.close()
    }
    private val scaleSlot=SingleScaleConnectionSlot<ScaleOwner>()
    private var automaticScaleAttempts=0
    private var closed=false
    private var automaticScaleConnecting=false
    private var lastScaleConnectAutomatic=false
    private var automaticCoffeeConnecting=false
    private var foreground=false
    private var coffeeWasReady=false
    private var scaleWasReady=false
    private var coffeeRecoveryAttempts=0
    private var coffeeRecoveryBlocked=false
    private val boilerReadbackReconnectLease=BoilerReconnectLease()
    private val standaloneTare=if(tareStorage==null)StandaloneTare { SystemClock.elapsedRealtime() }
        else StandaloneTare(tareStorage) { SystemClock.elapsedRealtime() }
    private var scaleSampleSerial=0L
    val scaleTareGeneration get()=standaloneTare.generation
    val scaleTareState get()=standaloneTare.state
    private val reconnect=ReconnectPolicy().apply { if(rememberedScaleSuppressed)manualDisconnect() }
    private val coffeeReconnect=CoffeeReconnectPolicy()
    val scanner=ScanCoordinator(context,disabled=detachedDrivers!=null,diagnostic=diagnostic)
    private val coffee:AndroidDevice by lazy { AndroidDevice(context,DeviceRole.COFFEE,
        stateChanged={state->
            val now=SystemClock.elapsedRealtime()
            if(state==DeviceState.READY && !coffeeWasReady)reconnect.requestSoon(now)
            coffeeWasReady=state==DeviceState.READY
            if(state in listOf(DeviceState.READY,DeviceState.FAILED,DeviceState.UNSUPPORTED))automaticCoffeeConnecting=false
            when(state){
                DeviceState.READY->coffee.session.address?.let { coffeeReconnect.rememberReady(it,now) }
                DeviceState.FAILED->coffeeReconnect.connectionFailed(now)
                DeviceState.UNSUPPORTED->coffeeReconnect.disable()
                else->Unit
            }
            onState(DeviceRole.COFFEE,state)
        },
        coffeeFrame={frame,time->
            extraction.machineFrame(frame,time)
            if(onCoffeeTimed==null)onCoffee(frame) else onCoffeeTimed.invoke(frame,time)
        },diagnostic=diagnostic,
        trace={trace(DeviceRole.COFFEE,it)},legacyVerifiedStartFrames=legacyVerifiedStartFrames,
        customPressureStartPermit=customPressureStartPermit,customCurveStartPermit=customCurveStartPermit,
        synchronizationRefreshPermit={foreground && automaticAllowed(DeviceRole.COFFEE) && !DeviceConnectionGate.unsettled(extraction.state)},
        trackCoffeeDelivery=trackCoffeeDelivery,
        fixtureDriver=detachedDrivers?.coffee,fixtureClock=detachedDrivers?.clock,
        runFixtureTicker=detachedDrivers?.runTicker==true,
        onMalformedCoffeeFrame=onMalformedCoffeeFrame) }
    val shotStartObservation get() = if (closed) null else coffeeControl.shotStartObservation
    val coffeeDeliveries: List<CoffeeDelivery> get() = if (closed) emptyList() else coffee.session.coffeeDeliveries
    // Compatibility-preserving sidecar. No existing callback or control permit consumes it.
    val coffeeReadbackCursor get() = if (closed) null else coffee.session.coffeeReadbackCursor
    val latestCoffeeReadbackFrame get() = if (closed) null else coffee.session.latestCoffeeReadbackFrame
    val latestOrdinaryCoffeeSettings get() = if (closed) null else coffee.session.latestOrdinaryCoffeeSettings
    val preheatSettingsBaseline get()=if(closed) null else coffee.session.preheatSettingsBaseline
    val latestNativeIdle get()=if(closed) null else coffee.session.latestNativeIdle
    val latestNativeExtraction get()=if(closed) null else coffee.session.latestNativeExtraction
    val latestNativeWeeklyFirst get()=if(closed) null else coffee.session.latestNativeWeeklyFirst
    val latestNativeWeeklySecond get()=if(closed) null else coffee.session.latestNativeWeeklySecond
    private val coffeeControl=CoffeeSessionControl(coffee.session)
    private val scaleControl=DynamicScaleControl({scaleSlot.current?.owner?.control},{standaloneTare.unresolved})
    val extraction:ExtractionController=ExtractionController(coffeeControl,scaleControl,
        detachedDrivers?.clock ?: {SystemClock.elapsedRealtime()},{scaleSampleSerial},onStopResend)
    // Retain the current-device reflection contract used by lifecycle diagnostics.
    private var scale:AndroidDevice=scaleSlot.replace(ScaleSelection("",BookooScaleProtocolAdapter.id)) {
        createScaleOwner(it,BookooScaleProtocolAdapter)
    }.owner.device
    private fun ownsScale(ticket:Long,request:Long=scaleRequest)=!closed && request==scaleRequest && scaleSlot.owns(ticket)
    private fun createScaleOwner(ticket:Long,adapter:ScaleProtocolAdapter):ScaleOwner {
        val device=AndroidDevice(context,DeviceRole.BOOKOO,
            stateChanged={state->
                val request=scaleRequest
                if(ownsScale(ticket,request)) {
                    if(foreground && state==DeviceState.READY && !scaleWasReady && coffeeReconnect.requestSoon(SystemClock.elapsedRealtime()))
                        diagnostic("coffee.auto_reconnect.trigger=scale_ready")
                    scaleWasReady=state==DeviceState.READY
                    if(state in listOf(DeviceState.READY,DeviceState.FAILED,DeviceState.UNSUPPORTED))automaticScaleConnecting=false
                    if(state==DeviceState.UNSUPPORTED)reconnect.disable()
                    if(state!=DeviceState.READY)standaloneTare.disconnected()
                    if(ownsScale(ticket,request) && state!=DeviceState.READY)
                        extraction.scaleDisconnected()
                    if(ownsScale(ticket,request) && state==DeviceState.READY) {
                        val selected=scaleSlot.current?.selection
                        if(selected!=null && selected==candidate && selected.address==scaleSlot.current?.owner?.device?.session?.address) {
                            remembered=selected
                            onScaleSelectionRemembered(selected.address,selected.protocolId)
                            if(ownsScale(ticket,request) && scaleSlot.current?.owner?.device?.session?.state==DeviceState.READY && adapter.id==BookooScaleProtocolAdapter.id)
                                onScaleRemembered(selected.address)
                        }
                    }
                    if(ownsScale(ticket,request))onState(DeviceRole.BOOKOO,state)
                }
            },scaleObservation={sample->
                val request=scaleRequest
                if(ownsScale(ticket,request)) {
                    if(sample.evidence in setOf(ScaleEvidence.VERIFIED_TRANSPORT,ScaleEvidence.DOCUMENTED_TRANSPORT) &&
                        sample.capabilities.weight && sample.capabilities.tare)
                        standaloneTare.sample(++scaleSampleSerial,sample.hundredthsGram,sample.receivedAtMs)
                    if(ownsScale(ticket,request))extraction.weight(sample)
                    if(ownsScale(ticket,request))onScaleObservation(sample)
                }
            },diagnostic={if(ownsScale(ticket))diagnostic(it)},trace={if(ownsScale(ticket))trace(DeviceRole.BOOKOO,it)},scaleAdapter=adapter,fixtureDriver=detachedDrivers?.scale,fixtureClock=detachedDrivers?.clock,runFixtureTicker=detachedDrivers?.runTicker==true)
        return ScaleOwner(device,ScaleSessionControl(device.session,standaloneTare,{scaleSampleSerial}))
    }
    val scaleCapabilities:ScaleCapabilities get()=scaleControl.capabilities
    val scaleConnectionBlocked:Boolean get()=scaleSlot.blocked
    val scaleProtocolId:String? get()=scaleSlot.current?.selection?.protocolId
    val scaleConnectionTicket:Long? get()=scaleSlot.current?.ticket
    val scaleLastConnectAutomatic:Boolean get()=lastScaleConnectAutomatic
    val scaleAddress:String? get()=scaleSlot.current?.owner?.device?.session?.let { it.address.takeIf { _->it.state==DeviceState.READY } }
    /** Display-only non-gram unit reported by the active scale (e.g. "oz"); never a control permit. */
    val scaleNonGramUnit:String? get()=scaleSlot.current?.owner?.device?.session?.scaleNonGramUnit
    /** Bounded scale failure reason from the active/failed owner session, for localized host hints. */
    val scaleFailureReason:String? get()=scaleSlot.current?.owner?.device?.session?.scaleFailureReason
    fun scaleModeReady(address:String):Boolean=scanner.scaleModeReady(address,LumicurveScaleProtocolAdapter.id)
    val coffeeGeneration:Long get()=coffee.session.generation
    val coffeeFirmware:CoffeeFirmware? get()=coffee.session.observedFirmware
    val coffeeSettingsObservedAtMs:Long? get()=coffee.session.settingsObservedAtMs
    /** Display-only classification of the last FAILED coffee session; never a control permit. */
    val coffeeFailure:CoffeeSessionFailure? get()=coffee.session.lastFailure
    val coffeeDownlinkUnresponsive:Boolean get()=!closed && coffee.session.downlinkUnresponsive
    val canProbeCoffeeDownlink:Boolean get()=!closed && coffee.session.canProbeDownlink &&
        !DeviceConnectionGate.unsettled(extraction.state)
    val coffeeDownlinkProbeBusy:Boolean get()=!closed && coffee.session.downlinkProbeBusy
    fun probeCoffeeDownlink(
        timeoutMs:Long = CoffeeDownlinkRecovery.PROBE_TIMEOUT_MS,
        beforeDispatch:()->Boolean = {true},
        done:(OperationResult)->Unit,
    ) {
        usable()
        coffee.session.probeDownlinkReadOnly(
            timeoutMs=timeoutMs,
            beforeDispatch={ beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state) },
            done=done,
        )
    }
    fun cancelCoffeeDownlinkProbe(reason:String = "probe cancelled") {
        usable()
        coffee.session.cancelDownlinkProbe(reason)
    }
    fun suppressFastCoffeeRecovery(now:Long = SystemClock.elapsedRealtime()) {
        usable()
        coffeeReconnect.suppressFastRecovery(now)
    }
    val coffeeAddress:String? get()=coffee.session.address.takeIf { coffee.session.state==DeviceState.READY }
    private fun bluetoothReady():Boolean=scanner.environmentReady()
    val environmentReady:Boolean get()=bluetoothReady()
    val automaticScanning:Boolean get()=scanner.automaticScanning
    /** Display-only: automatic reconnect is armed and still looking for the remembered scale. */
    val automaticScaleWaiting:Boolean get(){
        val state=scaleSlot.current?.owner?.device?.session?.state?:DeviceState.DISCONNECTED
        return foreground && environmentReady && remembered!=null && reconnect.recoveryEnabled && !scaleSlot.blocked &&
            state!=DeviceState.READY && state!=DeviceState.CONNECTING && state!=DeviceState.UNSUPPORTED
    }
    private val ticker=object:Runnable {
        override fun run(){
            if(closed)return
            extraction.tick()
            val now=SystemClock.elapsedRealtime()
            standaloneTare.tick()
            // Poll the terminal state after connectScale returns: DeviceSession.connect emits a
            // synchronous DISCONNECTED reset before CONNECTING, which is not a failed attempt.
            val state=scaleSlot.current?.owner?.device?.session?.state ?: DeviceState.DISCONNECTED
            reconnect.observeScaleState(now,state)
            val coffeeAddress=coffeeReconnect.desiredAddress
            if(coffeeAddress!=null && coffee.session.state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED)) {
                val permitted=!boilerReadbackReconnectLease.held && automaticAllowed(DeviceRole.COFFEE) && DeviceConnectionGate.mayConnectCoffee(extraction.state,coffeeControl.startAddress,coffeeAddress)
                if(foreground && !permitted && !coffeeRecoveryBlocked)diagnostic("coffee.auto_reconnect.blocked=intent_or_safety")
                coffeeRecoveryBlocked=!permitted
                val result=coffeeReconnect.dispatch(now,
                    permitted,
                    bluetoothReady(),onCoffeeReconnect)
                when(result){
                    CoffeeReconnectPolicy.Dispatch.STARTED->diagnostic("coffee.auto_reconnect.attempt=${++coffeeRecoveryAttempts}")
                    CoffeeReconnectPolicy.Dispatch.UNAVAILABLE->diagnostic("coffee.auto_reconnect.unavailable")
                    CoffeeReconnectPolicy.Dispatch.REJECTED->diagnostic("coffee.auto_reconnect.deferred")
                    CoffeeReconnectPolicy.Dispatch.NONE->Unit
                }
            }
            val idleScale=state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED)
            if(!scaleSlot.blocked&&idleScale&&reconnect.recoveryEnabled&&automaticAllowed(DeviceRole.BOOKOO)&&!scanner.manualScanning&&DeviceConnectionGate.mayChangeScale(extraction.state)) {
                val selection=remembered
                if(selection==null) reconnect.manualDisconnect()
                else {
                    if(!bluetoothReady()) {
                        if(reconnect.environmentUnavailable())diagnostic("scale.auto_reconnect.unavailable")
                    } else {
                        reconnect.environmentAvailable()
                    }
                    if(reconnect.shouldAttempt(now,false))try {
                        val request=scaleRequest
                        reconnect.scanStarted()
                        diagnostic("scale.auto_reconnect.attempt=${++automaticScaleAttempts}")
                        scanner.start(AutoConnectTiming.SCAN_MS,ScanCoordinator.Owner.AUTOMATIC,selection,
                            onDevice={ found ->
                                if(found.address.equals(selection.address,true) && found.scaleProtocolId==selection.protocolId &&
                                    found.scaleModeReady && scanner.scaleAutoConnectReady(found.address,selection.protocolId) &&
                                    !closed && foreground && request==scaleRequest && remembered==selection &&
                                    automaticAllowed(DeviceRole.BOOKOO) && DeviceConnectionGate.mayChangeScale(extraction.state) &&
                                    scaleSlot.current?.owner?.device?.session?.state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED)) {
                                    diagnostic("scale.auto_reconnect.matched=remembered_target")
                                    reconnect.discovered(SystemClock.elapsedRealtime())
                                    scanner.cancel(ScanCoordinator.Owner.AUTOMATIC)
                                    connectScale(selection.address,selection.protocolId,explicit=false)
                                }
                            },onFinished={reconnect.scanFinished(SystemClock.elapsedRealtime())})
                    }catch(error:RuntimeException) {
                        reconnect.attemptFinished(SystemClock.elapsedRealtime())
                        diagnostic("remembered scale reconnect failed: ${error.javaClass.simpleName}")
                    }
                }
            }
            if(!closed)handler.postDelayed(this,50)
        }
    }
    init {if(detachedDrivers==null)handler.post(ticker)}
    // Explicit synthetic ingress; detached transports have no AndroidGattDriver to deliver them.
    fun completeDetachedCoffee(generation:Long,token:Long,result:OperationResult) {
        usable(); check(detachedDrivers!=null)
        coffee.session.onComplete(generation,token,result)
    }
    fun observeDetachedCoffee(generation:Long,endpoint:Endpoint,bytes:ByteArray,capturedAtMs:Long) {
        usable(); check(detachedDrivers!=null)
        coffee.session.onNotification(generation,endpoint,bytes,capturedAtMs)
    }
    fun tickDetached() {
        usable(); check(detachedDrivers!=null)
        coffee.session.tick(); extraction.tick()
    }
    private fun usable(){check(Looper.myLooper()==Looper.getMainLooper());check(!closed){"Hub closed"}}
    fun connectCoffee(address:String,authentication:CoffeeAuthentication,explicit:Boolean=true,remembered:Boolean=false,
        preserveUplinkOnSyncTimeout:Boolean=false){
        usable()
        check(DeviceConnectionGate.mayConnectCoffee(extraction.state,coffeeControl.startAddress,address)) {
            "unsettled extraction: coffee connection change blocked"
        }
        automaticCoffeeConnecting=!explicit
        if(explicit)boilerReadbackReconnectLease.release()
        if(explicit)coffeeReconnect.explicitConnect(address,SystemClock.elapsedRealtime(),remembered)
        coffee.session.connect(address,authentication,preserveUplinkOnSyncTimeout=preserveUplinkOnSyncTimeout)
    }
    fun connectScale(address:String,protocolId:String,explicit:Boolean=true):Boolean {
        usable()
        check(DeviceConnectionGate.mayChangeScale(extraction.state)){"unsettled extraction: scale connection change blocked"}
        require(android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address)){"Invalid Bluetooth address"}
        val adapter=ScaleSelectionPolicy.adapter(protocolId) ?: throw IllegalArgumentException("Unknown scale protocol")
        if(!explicit && protocolId==LumicurveScaleProtocolAdapter.id && !scanner.scaleAutoConnectReady(address,protocolId))return false
        val selection=ScaleSelection(address,protocolId)
        if(candidate==selection && scaleSlot.current?.owner?.device?.session?.state !in listOf(
                null,DeviceState.DISCONNECTED,DeviceState.FAILED,DeviceState.UNSUPPORTED))return false
        if(explicit){scanner.cancel(ScanCoordinator.Owner.AUTOMATIC);reconnect.explicitConnect(SystemClock.elapsedRealtime())}
        val request=++scaleRequest
        automaticScaleConnecting=!explicit
        lastScaleConnectAutomatic=!explicit
        candidate=selection
        standaloneTare.disconnected()
        extraction.scaleDisconnected()
        val lease=try {scaleSlot.replace(selection) {createScaleOwner(it,adapter)}} catch(error:Exception) {
            candidate=null
            if(scaleSlot.blocked)reconnect.manualDisconnect()
            if(!closed && scaleRequest==request)onState(DeviceRole.BOOKOO,DeviceState.FAILED)
            throw error
        }
        scale=lease.owner.device
        if(!ownsScale(lease.ticket,request))return false
        scale.session.connect(address)
        return ownsScale(lease.ticket,request)
    }
    /** Caller owns durable preference removal; transport callbacks cannot revive an old scan. */
    fun setRememberedScale(selection:ScaleSelection?){
        usable()
        check(DeviceConnectionGate.mayChangeScale(extraction.state))
        if(selection==remembered)return
        require(selection==null || ScaleSelectionPolicy.remembered(selection.address,selection.protocolId)==selection)
        scanner.cancel(ScanCoordinator.Owner.AUTOMATIC)
        if(automaticScaleConnecting){
            automaticScaleConnecting=false;++scaleRequest;candidate=null
            scaleSlot.current?.owner?.device?.session?.disconnect()
        }
        remembered=selection
        reconnect.targetChanged(selection!=null,SystemClock.elapsedRealtime())
    }
    fun foreground(){
        usable();foreground=true;automaticScaleAttempts=0
        val now=SystemClock.elapsedRealtime()
        reconnect.foreground(now,remembered!=null)
        coffeeReconnect.foreground(now)
        diagnostic("coffee.auto_reconnect.trigger=foreground")
        if(remembered!=null)diagnostic("scale.auto_reconnect.waiting")
    }
    fun background(keepCoffeeRecovery:Boolean=false){usable();foreground=false;cancelAutomaticConnections();reconnect.background();if(!keepCoffeeRecovery)coffeeReconnect.background();scanner.close();diagnostic("scale.auto_reconnect.window_closed")}
    private fun cancelAutomaticConnections(){
        if(automaticScaleConnecting && !automaticAllowed(DeviceRole.BOOKOO)){
            automaticScaleConnecting=false;++scaleRequest;candidate=null
            scaleSlot.current?.owner?.device?.session?.disconnect()
            reconnect.attemptFinished(SystemClock.elapsedRealtime())
        }
        if(automaticCoffeeConnecting && !automaticAllowed(DeviceRole.COFFEE)){
            automaticCoffeeConnecting=false;coffee.session.disconnect()
            coffeeReconnect.connectionFailed(SystemClock.elapsedRealtime())
        }
    }
    fun refreshAutomaticIntent(scalePaused:Boolean,coffeePaused:Boolean){
        usable()
        cancelAutomaticConnections()
        reconnect.setPaused(scalePaused,SystemClock.elapsedRealtime())
        coffeeReconnect.setPaused(coffeePaused)
        if(!automaticAllowed(DeviceRole.BOOKOO)||!bluetoothReady())scanner.cancel(ScanCoordinator.Owner.AUTOMATIC)
    }
    fun requestCoffeeRecoverySoon(){usable();if(foreground && coffeeReconnect.requestSoon(SystemClock.elapsedRealtime()))diagnostic("coffee.auto_reconnect.trigger=interaction")}
    fun disableCoffeeRecovery(){usable();coffeeReconnect.disable()}
    fun ensureKnownCoffee(address:String){
        usable();require(android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address))
        if(coffee.session.state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED))
            coffeeReconnect.ensureKnown(address,SystemClock.elapsedRealtime())
    }
    fun disconnectScale(){
        usable();check(DeviceConnectionGate.mayDisconnect(extraction.state)){"unsettled extraction: disconnect blocked"}
        ++scaleRequest;scanner.cancel(ScanCoordinator.Owner.AUTOMATIC);candidate=null;reconnect.manualDisconnect();scaleSlot.current?.owner?.device?.session?.disconnect()
    }
    fun tareScale(done:(OperationResult)->Unit)=tareScale({true},done)
    fun tareScale(beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(!DeviceConnectionGate.mayChangeScale(extraction.state)){
            done(OperationResult.Failed("unsettled extraction: manual tare blocked"));return
        }
        scaleControl.tare({beforeDispatch() && DeviceConnectionGate.mayChangeScale(extraction.state)},done)
    }
    /** Best-effort automatic tare for passive lever/flush shots: preserves single-flight exclusion without arming durable UNKNOWN. */
    fun tareScalePassive(beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(!DeviceConnectionGate.mayChangeScale(extraction.state)){
            done(OperationResult.Failed("unsettled extraction: passive tare blocked"));return
        }
        scaleControl.tareBestEffort({beforeDispatch() && DeviceConnectionGate.mayChangeScale(extraction.state)},done)
    }
    /** Urgent stop for a right-lever automatic recipe shot (`0x80` `slotOrPhase == 9`). */
    fun stopRightLeverAutoShot(expectedAddress:String?,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        usable()
        if(DeviceConnectionGate.unsettled(extraction.state)) {
            done(OperationResult.Failed("app extraction active"));return
        }
        coffee.session.stopExtraction(
            7,
            expectedAddress,
            { beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state) },
            done,
        )
    }
    /** GATT completion is not confirmation that the persisted recipe matches. */
    fun writeStoredLeverRecipe(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) =
        writeStoredLeverRecipe(parameters,beforeDispatch,{},done)
    fun writeStoredLeverRecipe(parameters:StartParameters,beforeDispatch:()->Boolean,onDispatch:()->Unit,done:(OperationResult)->Unit) {
        usable()
        if(DeviceConnectionGate.unsettled(extraction.state)) {
            done(OperationResult.Failed("extraction active"));return
        }
        coffee.session.writeStoredLeverRecipe(parameters,
            { beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state) },onDispatch,done)
    }
    fun refreshStoredRecipeSettings(beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        usable()
        coffee.session.refreshStoredRecipeSettings(
            { beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state) },done)
    }
    fun writeSetting(change:MachineSettingChange,done:(OperationResult)->Unit)=writeSetting(change,{true},done)
    fun writeSetting(change:MachineSettingChange,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) =
        writeSettingWithEvidence(change,beforeDispatch) { result, _ -> done(result) }

    fun writeSettingWithEvidence(change:MachineSettingChange,beforeDispatch:()->Boolean,
        done:(OperationResult,CoffeeReadbackEvidence.Setting?)->Unit) {
        usable()
        if(extraction.state in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            done(OperationResult.Failed("extraction active"),null);return
        }
        coffee.session.writeSettingWithEvidence(change,beforeDispatch,done)
    }
    val settingsSyncBlocksStart get() = coffee.session.settingsSyncBlocksStart
    fun yieldSettingsReadbackForStart(): Boolean {
        usable()
        return coffee.session.yieldSettingsReadbackForStart()
    }
    val canRefreshStaleSettings get() = coffee.session.canRefreshStaleSettings &&
        !DeviceConnectionGate.unsettled(extraction.state)
    /** Refresh authenticated settings only; never retries a machine control command. */
    fun refreshStaleSettings(beforeDispatch:()->Boolean,forceFreshReadback:Boolean=false,done:(OperationResult)->Unit) {
        usable()
        coffee.session.refreshStaleSettings({ beforeDispatch() &&
            !DeviceConnectionGate.unsettled(extraction.state) },forceFreshReadback,done)
    }

    /** Authenticated time-sync/settings requests, never boiler-control retries. */
    fun refreshBoilerSettings(beforeDispatch:()->Boolean,singleBoiler:Boolean=false,outcome:(Int,OperationResult)->Unit){
        usable()
        coffee.session.refreshBoilerSettings({beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state)},singleBoiler,outcome)
    }
    val boilerReconciliationReady get()=coffee.session.boilerReconciliationReady
    fun qualifiesBoilerSyncedSettings(intent:MachineSettingChange?,frame:Settings):Boolean =
        !closed && coffee.session.qualifiesBoilerSyncedSettings(intent,frame)
    fun qualifiesBoilerReboundSettings(original:CoffeeReadbackSource?,intent:MachineSettingChange?,frame:Settings):Boolean =
        !closed && boilerReadbackReconnectLease.held && coffee.session.qualifiesBoilerReboundSettings(original,intent,frame)
    val boilerReadbackReconnecting get()=coffee.session.boilerReadbackReconnecting
    val canReconnectBoilerSettings get()=!boilerReadbackReconnectLease.held && coffee.session.canReconnectBoilerSettings &&
        !DeviceConnectionGate.unsettled(extraction.state)
    fun reconnectBoilerSettings(beforeDispatch:()->Boolean,mayExpire:()->Boolean):Boolean {
        usable()
        if(!canReconnectBoilerSettings || !beforeDispatch())return false
        // Scoped suppression survives FAILED/UNKNOWN, and never changes the user's preferences.
        check(boilerReadbackReconnectLease.claim())
        val started=coffee.session.reconnectBoilerSettings({beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state)},
            {mayExpire() && !DeviceConnectionGate.unsettled(extraction.state)})
        if(!started)boilerReadbackReconnectLease.release()
        return started
    }
    fun completeBoilerReadbackRecovery(){usable();boilerReadbackReconnectLease.release()}
    val boilerSettingsRecoveryBusy get()=coffee.session.boilerSettingsRecoveryBusy
    val canRefreshUnknownBoilerSettings get()=coffee.session.canRefreshUnknownBoilerSettings &&
        !DeviceConnectionGate.unsettled(extraction.state)
    fun refreshUnknownBoilerSettings(beforeDispatch:()->Boolean,outcome:(Int,OperationResult)->Unit){
        usable()
        coffee.session.refreshUnknownBoilerSettings({beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state)},outcome)
    }
    fun writeSleepSchedule(schedule:WeeklySleepSchedule,expected:WeeklySleepSchedule,done:(OperationResult)->Unit)=writeSleepSchedule(schedule,expected,{true},done)
    fun writeSleepSchedule(schedule:WeeklySleepSchedule,expected:WeeklySleepSchedule,beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(extraction.state in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            done(OperationResult.Failed("extraction active"));return
        }
        coffee.session.writeSleepSchedule(schedule,expected,beforeDispatch,done)
    }
    /** Bounded authenticated 0x01 refresh for weekly sleep 0x83 0x40/0x80 readback; never replays 0x09. */
    fun refreshSleepScheduleReadback(beforeDispatch:()->Boolean,outcome:(Int,OperationResult)->Unit) {
        usable()
        coffee.session.refreshSleepScheduleReadback({beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state)},outcome)
    }
    val sleepScheduleRecoveryBusy get()=coffee.session.sleepScheduleRecoveryBusy
    val canRefreshUnknownSleepSchedule get()=coffee.session.canRefreshUnknownSleepSchedule &&
        !DeviceConnectionGate.unsettled(extraction.state)
    fun refreshUnknownSleepSchedule(beforeDispatch:()->Boolean,outcome:(Int,OperationResult)->Unit) {
        usable()
        coffee.session.refreshUnknownSleepSchedule({beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state)},outcome)
    }
    fun enterSleep(done:(OperationResult)->Unit)=enterSleep({true},done)
    fun enterSleep(beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(extraction.state in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            done(OperationResult.Failed("extraction active"));return
        }
        coffee.session.enterSleep(beforeDispatch,done)
    }
    fun resetCupCount(expectedCount:Int,done:(OperationResult)->Unit)=resetCupCount(expectedCount,{true},done)
    fun resetCupCount(expectedCount:Int,beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(extraction.state in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            done(OperationResult.Failed("extraction active"));return
        }
        coffee.session.resetCupCount(expectedCount,beforeDispatch,done)
    }
    val canRefreshCupResetSettings get() = !closed && coffee.session.canRefreshCupResetSettings &&
        !DeviceConnectionGate.unsettled(extraction.state)
    /** Authenticated time-sync after successful 0x0A transport; never retries 0x0A. */
    fun refreshCupResetSettings(beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(extraction.state in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            done(OperationResult.Failed("extraction active"));return
        }
        coffee.session.refreshCupResetSettings({ beforeDispatch() &&
            !DeviceConnectionGate.unsettled(extraction.state) },done)
    }
    fun setBrewWait(targetC:Int,beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        usable()
        if(extraction.state in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,
                ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            done(OperationResult.Failed("extraction active"));return
        }
        coffee.session.setBrewWait(targetC,{beforeDispatch() && !DeviceConnectionGate.unsettled(extraction.state)},done)
    }
    fun disconnectCoffee(){
        usable();check(DeviceConnectionGate.mayDisconnect(extraction.state)){"unsettled extraction: disconnect blocked"}
        coffeeReconnect.manualDisconnect()
        coffee.session.disconnect()
    }
    override fun close(){
        usable();closed=true;++scaleRequest
        var failure: Exception? = null
        fun cleanup(action: () -> Unit) {
            try { action() } catch (error: Exception) {
                val first = failure
                if (first == null) failure = error
                else if (first !== error) first.addSuppressed(error)
            }
        }
        // One failing observer must not retain the other device or any owner timer.
        cleanup { handler.removeCallbacks(ticker) }
        cleanup { reconnect.background() }
        cleanup { scanner.close() }
        cleanup { coffee.close() }
        cleanup { standaloneTare.disconnected() }
        cleanup { extraction.scaleDisconnected() }
        cleanup { scaleSlot.close() }
        cleanup { onState(DeviceRole.BOOKOO,DeviceState.DISCONNECTED) }
        failure?.let { throw it }
    }
}
