package io.openhoyi.session

import io.openhoyi.protocol.*
import java.time.LocalDateTime

private const val PROTOCOL_TIMEOUT_REASON = "protocol initialization timeout"
private const val EXTRACTION_SYNC_UPLINK_GRACE_MS = 1_500L
private const val EXTRACTION_SYNC_MIN_FRAMES = 2
enum class DeviceRole { COFFEE, BOOKOO }
enum class DeviceState { DISCONNECTED, CONNECTING, DISCOVERING, SUBSCRIBING, INITIALIZING, SYNCHRONIZING, READY, UNSUPPORTED, FAILED }
class CoffeeAuthentication(val time:LocalDateTime,private val password:String) {
    fun encode()=encodeAt(time)
    internal fun encodeAt(currentTime:LocalDateTime)=CoffeeCommands.authenticate(currentTime,password)
    internal fun atTime(currentTime:LocalDateTime)=CoffeeAuthentication(currentTime,password)
    override fun toString()="CoffeeAuthentication([REDACTED])"
}
object KnownGatt {
    val coffeeWrite=Endpoint("55535343-fe7d-4ae5-8fa9-9fafd205e455","49535343-8841-43f4-a8d4-ecbe34729bb3")
    val coffeeNotify=Endpoint(coffeeWrite.service,"49535343-1e4d-4bd9-ba61-23c647249616")
    val bookooWrite=Endpoint("00000ffe-0000-1000-8000-00805f9b34fb","0000ff12-0000-1000-8000-00805f9b34fb")
    val bookooNotify=Endpoint(bookooWrite.service,"0000ff11-0000-1000-8000-00805f9b34fb")
}
/** All methods run on one owner thread. Host ticks with a monotonic clock, not Activity lifecycle. */
class DeviceSession(val role:DeviceRole,driver:GattDriver,private val clock:()->Long,
    private val stateChanged:(DeviceState)->Unit={}, private val coffeeFrame:(HoyiMessage,Long)->Unit={_,_->},
    private val diagnostic:(String)->Unit={},
    legacyVerifiedStartFrames:Set<String> = emptySet(),
    val scaleAdapter:ScaleProtocolAdapter = BookooScaleProtocolAdapter,
    private val scaleObservation:(ScaleObservation)->Unit = {},
    private val customPressureStartPermit:(StartParameters)->Boolean = {false},
    private val customCurveStartPermit:(StartParameters)->Boolean = {false},
    private val wallClock:()->LocalDateTime = LocalDateTime::now,
    private val synchronizationRefreshPermit:()->Boolean = {false},
    private val trackCoffeeDelivery:Boolean = false,
    private val onMalformedCoffeeFrame:(Long)->Unit = {}) {
    init {
        if(role!=DeviceRole.COFFEE) {
            if(scaleAdapter.readOnlyTransport) require(!scaleAdapter.transportVerified && !scaleAdapter.documentedTransport &&
                scaleAdapter.notifyEndpoint!=null && scaleAdapter.writeEndpoint==null &&
                scaleAdapter.initializationCommands.isEmpty() && scaleAdapter.tareCommand==null && scaleAdapter.heartbeat==null &&
                !scaleAdapter.capabilities.tare && !scaleAdapter.capabilities.automaticTare &&
                !scaleAdapter.capabilities.validatedWeightControl &&
                !scaleAdapter.capabilities.protocolSupportedWeightControl) {
                "Read-only scale adapter cannot expose control or characteristic writes"
            } else {
                require(!scaleAdapter.capabilities.softwareTare) {
                    "Writable scale adapter must use hardware tare, not software tare"
                }
                require(!scaleAdapter.capabilities.automaticTare ||
                    (scaleAdapter.capabilities.tare && scaleAdapter.tareCommand!=null)) {
                    "Automatic tare requires writable tare transport"
                }
                require(!scaleAdapter.capabilities.protocolSupportedWeightControl ||
                    (scaleAdapter.documentedTransport && scaleAdapter.capabilities.tare && scaleAdapter.tareCommand!=null)) {
                    "Protocol-supported target control requires documented writable tare transport"
                }
                require(!scaleAdapter.documentedTransport || (!scaleAdapter.transportVerified &&
                    !scaleAdapter.capabilities.validatedWeightControl)) {
                    "Documented scale transport is not hardware validated"
                }
                require((scaleAdapter.transportVerified || scaleAdapter.documentedTransport) && scaleAdapter.writeEndpoint!=null &&
                    scaleAdapter.notifyEndpoint!=null) { "Offline scale candidates cannot connect" }
                require((scaleAdapter.initializationCommands.firstOrNull()?.delayMs ?: 0)>=0 &&
                    scaleAdapter.initializationCommands.zipWithNext().all {(a,b)->b.delayMs>a.delayMs}) { "Invalid scale initialization timing" }
                require(scaleAdapter.heartbeat?.intervalMs?.let {it in 1000..30_000} != false) { "Invalid scale heartbeat interval" }
            }
            require(!(scaleAdapter.requiresWriteWithoutResponse && scaleAdapter.requiresWriteWithResponse)) {
                "Scale adapter cannot require both write-with-response and write-without-response"
            }
            require(scaleAdapter.subscribeTimeoutMs in 5000..45_000) { "Invalid scale subscribe timeout" }
        }
    }
    val scaleCapabilities:ScaleCapabilities get()=boundScaleAdapter.capabilities
    private val additionalStartFrames = legacyVerifiedStartFrames.toSet().also { frames ->
        require(frames.size <= 1200 && frames.all { hex ->
            hex.matches(Regex("02[0-9A-F]{38}")) &&
                hex.chunked(2).map { it.toInt(16) }.reduce(Int::xor) == 0 &&
                (hex.substring(2, 4).toInt(16) and 7).let { it in 1..5 || it == 7 }
        }) { "Invalid legacy start-frame permit" }
    }
    private var boundScaleAdapter:ScaleProtocolAdapter=scaleAdapter
    private val queue=GattQueue(GuardedGattDriver(role,driver,scaleAdapter){boundScaleAdapter},clock){fail(it)}
    init { if (trackCoffeeDelivery && role == DeviceRole.COFFEE) queue.enableCoffeeDelivery() }
    val coffeeDeliveries: List<CoffeeDelivery> get() = queue.coffeeDeliveries()
    // Request order also detects cancellation before a new GATT generation exists.
    private var connectionRequest=0L
    val generation:Long get()=queue.generation
    val transportCloseFailure: Exception? get()=queue.transportCloseFailure
    var state=DeviceState.DISCONNECTED;private set
    /** True when a recovery reconnect received live uplink telemetry without 0x83 handshake.
     * Blocks all downlink control writes while keeping uplink open for physical manual-lever recording. */
    var downlinkUnresponsive=false;private set
    /** Classification of the most recent FAILED; display-only, never a control permit. */
    var lastFailure:CoffeeSessionFailure?=null;private set
    /** Display-only non-gram unit reported by a scale (e.g. "oz"); never a control permit. */
    var scaleNonGramUnit:String?=null;private set
    private var activeAddress:String?=null
    private var coffeeAuthentication:CoffeeAuthentication?=null
    private class StoredRecipeRefresh(val generation:Long,val address:String,val authentication:CoffeeAuthentication,
        val startedAt:Long,val deadline:Long)
    private class StoredRecipeRefreshTask(val refresh:StoredRecipeRefresh,val due:List<Long>,
        val beforeDispatch:()->Boolean,val done:(OperationResult)->Unit) {
        var next=0
        var inFlight=false
        var dispatched=false
        var written=false
        var received=false
        var lastDispatchAt:Long?=null
        var waitAfterIdle:Long?=null
        var cutSource:CoffeeReadbackSource?=null
        var cutSequence=0L
        var handoffAt:Long?=null
    }
    private var storedRecipeRefresh:StoredRecipeRefresh?=null
    private var storedRecipeRefreshTask:StoredRecipeRefreshTask?=null
    private class CupResetRefresh(val generation:Long,val address:String,val authentication:CoffeeAuthentication,val deadline:Long)
    private var cupResetRefresh:CupResetRefresh?=null
    private fun ownsCupResetRefresh(refresh:CupResetRefresh):Boolean =
        generation==refresh.generation && address==refresh.address &&
            coffeeAuthentication===refresh.authentication && clock()<refresh.deadline && canControlFromIdle() &&
            sleepWrite==null && storedRecipeWrite==null && storedRecipeRefreshTask==null &&
            boilerRefreshTask==null && sleepScheduleRefreshTask==null && boilerReconnectLimit==null
    val canRefreshCupResetSettings:Boolean get()=stopAdmissionGeneration!=generation && !staleSettingsRefreshBusy && !downlinkProbeBusy &&
        !queue.inFlight && cupResetRefresh?.let(::ownsCupResetRefresh)==true
    private class DownlinkProbe(val generation:Long,val address:String,val authentication:CoffeeAuthentication,
        val timeoutMs:Long,var deadline:Long,val permitted:()->Boolean,val done:(OperationResult)->Unit) {
        var dispatched=false
        var written=false
        var received=false
        var cutSource:CoffeeReadbackSource?=null
        var cutSequence=0L
        var handoffAt:Long?=null
    }
    private var downlinkProbe:DownlinkProbe?=null
    val downlinkProbeBusy:Boolean get()=downlinkProbe!=null
    val canProbeDownlink:Boolean get()=role==DeviceRole.COFFEE && !downlinkUnresponsive &&
        stopAdmissionGeneration!=generation && downlinkProbe==null && !staleSettingsRefreshBusy && !queue.inFlight &&
        coffeeAuthentication!=null && address!=null && canControlFromIdle() && sleepWrite==null &&
        storedRecipeWrite==null && storedRecipeRefreshTask==null && boilerRefreshTask==null &&
        sleepScheduleRefreshTask==null && boilerReconnectLimit==null
    private fun finishDownlinkProbe(task:DownlinkProbe,result:OperationResult) {
        if(downlinkProbe!==task)return
        downlinkProbe=null
        task.done(result)
    }
    private fun ownsEligibleDownlinkProbe(task:DownlinkProbe):Boolean =
        stopAdmissionGeneration!=generation && downlinkProbe===task && generation==task.generation &&
            address==task.address && coffeeAuthentication===task.authentication && state==DeviceState.READY &&
            !downlinkUnresponsive && sleepWrite==null && storedRecipeWrite==null &&
            storedRecipeRefreshTask==null && boilerRefreshTask==null &&
            sleepScheduleRefreshTask==null && boilerReconnectLimit==null
    private fun settleDownlinkProbe() {
        val task=downlinkProbe ?: return
        if(!ownsEligibleDownlinkProbe(task)) {
            finishDownlinkProbe(task,OperationResult.Failed("downlink probe owner changed"));return
        }
        if(task.written && task.received) {
            finishDownlinkProbe(task,OperationResult.Success());return
        }
        if(clock()>=task.deadline) {
            finishDownlinkProbe(task,
                if(task.dispatched) OperationResult.Unknown("downlink probe timeout")
                else OperationResult.Failed("downlink probe deadline"))
        }
    }
    /** Step 1 bounded read-only 0x01 probe. Never touches pump, heater, or scale. */
    fun probeDownlinkReadOnly(
        timeoutMs:Long = CoffeeDownlinkRecovery.PROBE_TIMEOUT_MS,
        beforeDispatch:()->Boolean = {true},
        done:(OperationResult)->Unit,
    ) {
        val authentication=coffeeAuthentication
        val target=address
        val expected=generation
        if(!canProbeDownlink || authentication==null || target==null || !beforeDispatch()) {
            done(OperationResult.Failed("downlink probe not eligible"));return
        }
        if(stopAdmissionGeneration==generation || generation!=expected || address!=target ||
            coffeeAuthentication!==authentication || !canControlFromIdle()) {
            done(OperationResult.Failed("downlink probe owner changed"));return
        }
        val task=DownlinkProbe(generation,target,authentication,timeoutMs,clock()+timeoutMs,beforeDispatch,done)
        downlinkProbe=task
        queue.enqueueTagged(
            GattOperation.Write(requireNotNull(writeEndpoint),authentication.encodeAt(wallClock()).frame.toByteArray(),withResponse),
            timeoutMs,urgent=false,kind=CoffeeDeliveryKind.SETTINGS_REFRESH,
            beforeDispatch={
                ownsEligibleDownlinkProbe(task) && canControlFromIdle() && clock()<task.deadline &&
                    task.permitted() && ownsEligibleDownlinkProbe(task) && canControlFromIdle()
            },
            onHandoff={
                task.dispatched=true
                val now=clock()
                task.handoffAt=now
                task.deadline=now+task.timeoutMs
                if(trackCoffeeDelivery) {
                    val cursor=coffeeReadbackCursor
                    task.cutSource=cursor?.source
                    task.cutSequence=cursor?.sequence ?: 0
                }
            },
        ) { result ->
            if(downlinkProbe===task) {
                if(result !is OperationResult.Success) finishDownlinkProbe(task,result)
                else { task.written=true; settleDownlinkProbe() }
            }
        }
    }
    fun cancelDownlinkProbe(reason:String = "probe cancelled") {
        downlinkProbe?.let { finishDownlinkProbe(it,OperationResult.Cancelled(reason)) }
    }
    private class StaleSettingsRefresh(val generation:Long,val address:String,val authentication:CoffeeAuthentication,
        val deadline:Long,val permitted:()->Boolean,val done:(OperationResult)->Unit) {
        var dispatched=false
        var written=false
        var received=false
        var cutSource:CoffeeReadbackSource?=null
        var cutSequence=0L
        var handoffAt:Long?=null
    }
    private var staleSettingsRefresh:StaleSettingsRefresh?=null
    val staleSettingsRefreshBusy:Boolean get()=staleSettingsRefresh!=null
    val settingsSyncBlocksStart: Boolean get() = queue.settingsRefreshInFlight ||
        staleSettingsRefresh?.let { !trackCoffeeDelivery || !it.written } == true ||
        downlinkProbe?.let { !it.written } == true

    /** Only the observation can yield. A write still awaiting its ATT result keeps the queue. */
    fun yieldSettingsReadbackForStart(): Boolean {
        if (settingsSyncBlocksStart) return false
        downlinkProbe?.let { finishDownlinkProbe(it, OperationResult.Cancelled("superseded by explicit extraction")) }
        val task = staleSettingsRefresh ?: return downlinkProbe == null
        finishStaleSettingsRefresh(task, OperationResult.Cancelled("superseded by explicit extraction"))
        return staleSettingsRefresh == null && downlinkProbe == null
    }

    /** Availability only; the caller still supplies its app-level control/recovery guard. */
    val canRefreshStaleSettings:Boolean get()=stopAdmissionGeneration!=generation && !staleSettingsRefreshBusy && !downlinkProbeBusy && !queue.inFlight &&
        coffeeAuthentication!=null && address!=null && canControlFromIdle() && sleepWrite==null &&
        storedRecipeWrite==null && storedRecipeRefreshTask==null && boilerRefreshTask==null &&
        sleepScheduleRefreshTask==null && boilerReconnectLimit==null
    private fun finishStaleSettingsRefresh(task:StaleSettingsRefresh,result:OperationResult) {
        if(staleSettingsRefresh!==task)return
        staleSettingsRefresh=null
        task.done(result)
    }
    private fun ownsEligibleStaleRefresh(task:StaleSettingsRefresh):Boolean =
        stopAdmissionGeneration!=generation && staleSettingsRefresh===task && generation==task.generation && address==task.address &&
        coffeeAuthentication===task.authentication && clock()<task.deadline && canControlFromIdle() &&
        sleepWrite==null && storedRecipeWrite==null && storedRecipeRefreshTask==null &&
        boilerRefreshTask==null && sleepScheduleRefreshTask==null && boilerReconnectLimit==null
    private fun staleRefreshEligible(task:StaleSettingsRefresh):Boolean =
        ownsEligibleStaleRefresh(task) && task.permitted() && ownsEligibleStaleRefresh(task)
    private fun settleStaleSettingsRefresh() {
        val task=staleSettingsRefresh ?: return
        if(!staleRefreshEligible(task))finishStaleSettingsRefresh(task,OperationResult.Failed("settings refresh eligibility expired"))
        else if(task.written && task.received)finishStaleSettingsRefresh(task,OperationResult.Success())
    }
    /** One authenticated time synchronization, not a control retry or pure read. Success
     * requires both transport completion and a post-dispatch authenticated SETTINGS report.
     * The host predicate rejects unsafe app operations and preheating; this readback
     * never clears an app write journal or grants a control permit. */
    fun refreshStaleSettings(beforeDispatch:()->Boolean,forceFreshReadback:Boolean=false,done:(OperationResult)->Unit) {
        val authentication=coffeeAuthentication
        val target=address
        val expected=generation
        if(!canRefreshStaleSettings || authentication==null || target==null || !beforeDispatch()) {
            done(OperationResult.Failed("settings refresh not eligible"));return
        }
        if(stopAdmissionGeneration==generation || generation!=expected || address!=target || coffeeAuthentication!==authentication || !canControlFromIdle()) {
            done(OperationResult.Failed("settings refresh owner changed"));return
        }
        if(!forceFreshReadback && SettingsFreshness.isFresh(lastSettingsAtMs,clock())) {done(OperationResult.Success());return}
        val task=StaleSettingsRefresh(generation,target,authentication,clock()+5000,beforeDispatch,done)
        staleSettingsRefresh=task
        queue.enqueueTagged(GattOperation.Write(requireNotNull(writeEndpoint),authentication.encodeAt(wallClock()).frame.toByteArray(),withResponse),
            5000,urgent=false,kind=CoffeeDeliveryKind.SETTINGS_REFRESH,beforeDispatch={
                staleRefreshEligible(task)
            },onHandoff={
                task.dispatched=true
                if(trackCoffeeDelivery) {
                    val cursor=coffeeReadbackCursor
                    task.cutSource=cursor?.source
                    task.cutSequence=cursor?.sequence ?: 0
                    task.handoffAt=clock()
                }
            }) {result->
            if(staleSettingsRefresh===task) {
                if(result !is OperationResult.Success)finishStaleSettingsRefresh(task,result)
                else {task.written=true;settleStaleSettingsRefresh()}
            }
        }
    }
    private class BoilerReadback(val generation:Long,val address:String,val authentication:CoffeeAuthentication,
        val startedAt:Long,val allowReconnect:Boolean,val intent:MachineSettingChange) {
        var automaticStarted=false
        var syncAttempts=0
        var deliveredAutomaticSyncs=0
        var syncDispatched=false
        var syncEvidence:CoffeeReadbackEvidence.Setting?=null
        var syncEvidenceDeadline:Long?=null
        var automaticCancelled=false
        var reconnectUsed=false
        val deadline get()=startedAt+6000
    }
    private class BoilerRefreshTask(val manual:Boolean,val deadline:Long,val due:List<Long>,
        val beforeDispatch:()->Boolean,val outcome:(Int,OperationResult)->Unit) {
        var next=0
        var inFlight=false
        var waitAfterIdle:Long?=null
        var lastDispatchAt:Long?=null
    }
    private var boilerReadback:BoilerReadback?=null
    private var boilerRefreshTask:BoilerRefreshTask?=null
    private class SleepScheduleReadback(val generation:Long,val address:String,val authentication:CoffeeAuthentication,
        val startedAt:Long) {
        var automaticStarted=false
        var automaticCancelled=false
        val deadline get()=startedAt+10_000
    }
    private class SleepScheduleRefreshTask(val manual:Boolean,val deadline:Long,val due:List<Long>,
        val beforeDispatch:()->Boolean,val outcome:(Int,OperationResult)->Unit) {
        var next=0
        var inFlight=false
        var waitAfterIdle:Long?=null
        var lastDispatchAt:Long?=null
    }
    private var sleepScheduleReadback:SleepScheduleReadback?=null
    private var sleepScheduleRefreshTask:SleepScheduleRefreshTask?=null
    private var idleSerial=0L
    private class BoilerReconnectLimit(val generation:Long,val address:String,val deadline:Long,val mayExpire:()->Boolean)
    private var boilerReconnectLimit:BoilerReconnectLimit?=null
    private class BoilerRebind(val original:CoffeeReadbackSource,val intent:MachineSettingChange,
        val address:String,val startedAt:Long,val deadline:Long) {
        var request:Long?=null
        var generation:Long?=null
    }
    private var boilerRebind:BoilerRebind?=null

    /** Same-connection mismatch is a configured value only after an actual authenticated sync. */
    fun qualifiesBoilerSyncedSettings(intent:MachineSettingChange?,frame:Settings):Boolean {
        val readback=boilerReadback ?: return false
        val current=latestOrdinaryCoffeeSettings ?: return false
        val now=clock()
        return readback.intent==intent && ownsBoilerReadback(readback) &&
            readback.syncEvidenceDeadline?.let { now<it }==true &&
            readback.syncEvidence?.evaluate(intent,frame,current,current.cursor,now)!=null
    }

    /** An authorized new connection may report current config, never prove execution of the old write. */
    fun qualifiesBoilerReboundSettings(original:CoffeeReadbackSource?,intent:MachineSettingChange?,frame:Settings):Boolean {
        val rebound=boilerRebind ?: return false
        val now=clock()
        if (rebound.original !== original || rebound.intent!=intent ||
            rebound.request!=connectionRequest || rebound.generation!=generation ||
            rebound.address!=address || state!=DeviceState.READY || now !in rebound.startedAt until rebound.deadline) return false
        val baseline=preheatSettingsBaseline ?: return false
        return baseline.value === frame && baseline.cursor.source !== original &&
            baseline.cursor.source.generation==generation && baseline.cursor.source.address==rebound.address &&
            baseline.capturedAtMs>=rebound.startedAt && SettingsFreshness.isFresh(baseline.capturedAtMs,now)
    }
    val boilerReadbackReconnecting:Boolean get()=boilerReconnectLimit?.let {
        generation==it.generation && address==it.address && state!=DeviceState.READY && clock()<it.deadline
    }==true
    val address:String? get()=activeAddress
    val observedFirmware:CoffeeFirmware? get()=lastSettings?.let {
        CoffeeFirmware(it.firmwareMajor,it.firmwareMinor,it.firmwarePatch)
    }
    private var lastIdle:IdleTelemetry?=null
    private var lastIdleAtMs:Long?=null
    private var lastSettingsAtMs:Long?=null
    private var lastSettings:Settings?=null
    /** Original monotonic receive time of authenticated Settings, never its replay time. */
    val settingsObservedAtMs:Long? get()=lastSettingsAtMs
    private var sleepFirst:SleepPart?=null
    private var sleepSecond:SleepPart?=null
    private var sleepFirstAtMs:Long?=null
    private var sleepSecondAtMs:Long?=null
    private fun clearSleepReadback() {
        sleepFirst=null;sleepSecond=null;sleepFirstAtMs=null;sleepSecondAtMs=null
    }
    private var notifyEndpoint=if(role==DeviceRole.COFFEE)KnownGatt.coffeeNotify else scaleAdapter.notifyEndpoint!!
    private var writeEndpoint=if(role==DeviceRole.COFFEE)KnownGatt.coffeeWrite else scaleAdapter.writeEndpoint
    private var withResponse=true
    private class InitialAuthentication(val generation:Long,val stageDeadline:Long) {
        var dispatchDeadline:Long?=null
        var settings:Pair<Settings,Long>?=null
    }
    private var initialAuthentication:InitialAuthentication?=null
    private var coffeeAuthenticationHandoffAt:Long?=null
    private var lastTelemetryCapturedAt:Long?=null
    private var lastScalePacketCapturedAt:Long?=null
    private class InitialSynchronization(val generation:Long,val address:String,val authentication:CoffeeAuthentication,
        val startedAt:Long,val preserveUplinkOnTimeout:Boolean=false) {
        var idleAt:Long?=null
        var cancelled=false
        var used=false
        var inFlight=false
        var dispatchAt:Long?=null
        var dispatchDeadline:Long?=null
        var settings:Pair<Settings,Long>?=null
        var observedUplinkTelemetry=false
        var lastTelemetry:Pair<HoyiMessage,Long>?=null
        var extractionObservedAt:Long?=null
        var extractionFrames=0
    }
    private var initialSynchronization:InitialSynchronization?=null
    private var pendingPreserveUplinkOnSyncTimeout=false
    private var stageDeadline=0L
    private var initNext=0
    private var initDue=0L
    private var initBusy=false
    private var heartbeatDue:Long?=null
    private var heartbeatBusy=false
    private var statusQueryDue:Long?=null
    private var statusQuerySent=false
    private var lastScaleObservationAt:Long?=null
    private var scaleDecoder=scaleAdapter.newDecoder() ?: scaleAdapter::decode
    private var scaleBatteryPercent:Int?=null
    /** Bounded, non-MAC scale transport failure reason for targeted host guidance. */
    var scaleFailureReason:String?=null;private set
    private class ScaleTare(val callback:(OperationResult)->Unit) {
        var dispatched=false
        var written:OperationResult?=null
        var acknowledgement:Boolean?=null
        var deadline=Long.MAX_VALUE
    }
    private var scaleTare:ScaleTare?=null
    private fun finishScaleTare(request:ScaleTare,result:OperationResult) {
        if(scaleTare!==request)return
        scaleTare=null
        request.callback(result)
    }
    private fun completeScaleTare(request:ScaleTare) {
        // Notifications and GATT callbacks can arrive before a delayed tick. Never extend an
        // expired acknowledgement window just because the timeout task has not run yet.
        if(request.dispatched && clock()>=request.deadline) {
            finishScaleTare(request,OperationResult.Unknown("scale tare acknowledgement timeout"))
            return
        }
        val written=request.written ?: return
        if(written !is OperationResult.Success)finishScaleTare(request,written)
        else request.acknowledgement?.let { success ->
            finishScaleTare(request,if(success)written else OperationResult.Failed("scale rejected tare"))
        }
    }
    private fun scaleEvent(expected:Long,event:ScaleProtocolEvent) {
        if(!ownsInitialization(expected))return
        when(event) {
            ScaleProtocolEvent.FrameBoundaryResynchronized->diagnostic("scale frame boundary resynchronized")
            ScaleProtocolEvent.UnitConfirmed->scaleNonGramUnit=null
            ScaleProtocolEvent.ReadingInvalidated->if(state==DeviceState.READY)
                initializationState(expected,DeviceState.SYNCHRONIZING,5000)
            is ScaleProtocolEvent.NonGramUnit->{
                scaleNonGramUnit=event.unitLabel
                diagnostic("scale unit is non-gram (${event.unitLabel})")
                if(state==DeviceState.READY)initializationState(expected,DeviceState.SYNCHRONIZING,5000)
            }
            is ScaleProtocolEvent.TareAcknowledgement->scaleTare?.takeIf {it.dispatched}?.let {
                // A negative acknowledgement wins over duplicates until this request completes.
                if(it.acknowledgement!=false)it.acknowledgement=event.success
                completeScaleTare(it)
            }
            is ScaleProtocolEvent.SessionRejected->fail(event.reason)
        }
    }
    private class SleepWrite(val frames: List<EncodedCommand>, val generation: Long,
        val expected:WeeklySleepSchedule, val target:WeeklySleepSchedule, val baselineAt:Long,
        val beforeDispatch:()->Boolean,
        val callback: (OperationResult)->Unit) {
        var secondDue: Long? = null
    }
    private var sleepWrite: SleepWrite? = null
    private var storedRecipeWrite: Any? = null
    private fun finishSleepWrite(write: SleepWrite, result: OperationResult) {
        if (sleepWrite !== write) return
        sleepWrite = null
        notifySleepResult(write,result)
    }
    private fun notifySleepResult(write:SleepWrite,result:OperationResult) {
        try { write.callback(result) } catch (_: Exception) {
            runCatching { diagnostic("weekly sleep callback failure") }
        }
    }
    private fun cancelSleepWrite(reason: String) {
        sleepWrite?.let { finishSleepWrite(it, OperationResult.Unknown(reason)) }
    }
    private fun setState(value:DeviceState){state=value;stateChanged(value)}
    fun connect(address:String,authentication:CoffeeAuthentication?=null) =
        connectInternal(address,authentication,null,preserveUplinkOnSyncTimeout=false)

    fun connect(address:String,authentication:CoffeeAuthentication?,preserveUplinkOnSyncTimeout:Boolean) =
        connectInternal(address,authentication,null,preserveUplinkOnSyncTimeout=preserveUplinkOnSyncTimeout)

    private fun connectInternal(address:String,authentication:CoffeeAuthentication?,rebind:BoilerRebind?,
        preserveUplinkOnSyncTimeout:Boolean=false) {
        require(address.isNotBlank())
        require(role!=DeviceRole.COFFEE||authentication!=null){"coffee authentication required"}
        if(role==DeviceRole.BOOKOO && activeAddress==address && state !in listOf(
                DeviceState.DISCONNECTED,DeviceState.FAILED,DeviceState.UNSUPPORTED)) return
        // Validate credentials before disturbing an existing connection.
        val auth=authentication?.encode()
        val request=++connectionRequest
        boilerRebind=null
        endConnection(DeviceState.DISCONNECTED,"user disconnect","coffee disconnected")
        if(connectionRequest!=request)return
        lastIdle=null;lastIdleAtMs=null;lastSettingsAtMs=null;lastSettings=null;clearSleepReadback();lastFailure=null;scaleNonGramUnit=null;activeAddress=address
        pendingPreserveUplinkOnSyncTimeout=role==DeviceRole.COFFEE && preserveUplinkOnSyncTimeout
        val expected=try { queue.open() } catch (_: TransportCloseUncertainException) {
            fail("transport close uncertain")
            return
        }
        coffeeAuthentication=authentication
        if(rebind!=null && expected==rebind.original.generation+1 && address==rebind.address) {
            rebind.generation=expected
            rebind.request=request
            boilerRebind=rebind
        }
        scaleDecoder=scaleAdapter.newDecoder {event->scaleEvent(expected,event)} ?: scaleAdapter::decode
        scaleBatteryPercent=null
        if(!initializationState(expected,DeviceState.CONNECTING,22_000))return
        step(expected,GattOperation.Connect(address),22_000) {
            if(!initializationState(expected,DeviceState.DISCOVERING))return@step
            step(expected,GattOperation.Discover,10_000){ result ->
                if(role==DeviceRole.BOOKOO && scaleAdapter is DiFluidProtocolAdapter) {
                    val binding=DiFluidGattBinding.resolve(scaleAdapter,result.characteristics)
                    if(binding==null){
                        diagnostic("scale.gatt.bind_failed requested=${scaleAdapter.id} chars=${result.characteristics.size}")
                        fail("required GATT characteristics missing or ambiguous");return@step
                    }
                    diagnostic("scale.gatt.bound requested=${scaleAdapter.id} bound=${binding.id} write=${binding.writeEndpoint?.characteristic?.take(8) ?: "none"} notify=${binding.notifyEndpoint?.characteristic?.take(8) ?: "none"}")
                    boundScaleAdapter=binding
                    writeEndpoint=binding.writeEndpoint
                    notifyEndpoint=requireNotNull(binding.notifyEndpoint)
                } else if(role==DeviceRole.BOOKOO && scaleAdapter is AcaiaScaleProtocolAdapter) {
                    val binding=AcaiaGattBinding.resolve(result.characteristics)
                    if(binding==null){
                        diagnostic("scale.gatt.bind_failed requested=${scaleAdapter.id} chars=${result.characteristics.size}")
                        fail("required GATT characteristics missing or ambiguous");return@step
                    }
                    diagnostic("scale.gatt.bound requested=${scaleAdapter.id} bound=${binding.id} write=${binding.writeEndpoint.characteristic.take(8)} notify=${binding.notifyEndpoint.characteristic.take(8)}")
                    boundScaleAdapter=binding
                    writeEndpoint=binding.writeEndpoint
                    notifyEndpoint=requireNotNull(binding.notifyEndpoint)
                    scaleDecoder=binding.newDecoder {event->scaleEvent(expected,event)} ?: binding::decode
                }
                val strictTimemore=role!=DeviceRole.COFFEE && boundScaleAdapter.requiresWriteWithoutResponse
                val strictWithResponse=role!=DeviceRole.COFFEE && boundScaleAdapter.requiresWriteWithResponse
                // Android resolves by UUID, so require the raw endpoint itself to be unique before property checks.
                val write=result.characteristics.singleOrNull{it.endpoint==writeEndpoint}?.takeIf {
                    when {
                        strictTimemore -> it.writeWithoutResponse
                        strictWithResponse -> it.write
                        else -> it.write||it.writeWithoutResponse
                    }
                }
                val notify=result.characteristics.singleOrNull{it.endpoint==notifyEndpoint}?.takeIf {
                    if(strictTimemore)it.notify else it.notify||it.indicate}
                val subscriptionOnly=role!=DeviceRole.COFFEE && boundScaleAdapter.readOnlyTransport
                if((!subscriptionOnly && write==null)||notify==null){fail("required GATT characteristics missing or ambiguous");return@step}
                withResponse=when {
                    strictTimemore -> false
                    strictWithResponse -> true
                    role!=DeviceRole.COFFEE && boundScaleAdapter.preferWriteWithoutResponse && write?.writeWithoutResponse==true -> false
                    else -> write?.write ?: true
                }
                fun beginSubscribe() {
                    if(!initializationState(expected,DeviceState.SUBSCRIBING))return
                    val subscribeTimeout=if(role==DeviceRole.COFFEE)5000L else boundScaleAdapter.subscribeTimeoutMs
                    step(expected,GattOperation.Subscribe(notifyEndpoint,!notify.notify),subscribeTimeout){
                        if(subscriptionOnly || (role==DeviceRole.BOOKOO && boundScaleAdapter.initializationCommands.isEmpty())) {
                            scaleInitialized(expected)
                            return@step
                        }
                        if(!initializationState(expected,DeviceState.INITIALIZING,10_000))return@step
                        if(role==DeviceRole.COFFEE){
                            authenticateCoffee(expected,auth!!)
                        }else{initNext=0;initBusy=false;initDue=clock()+boundScaleAdapter.initializationCommands.first().delayMs}
                    }
                }
                fun beginOptionalBatteryThenSubscribe() {
                    val batteryEp=if(role==DeviceRole.BOOKOO) boundScaleAdapter.batteryReadEndpoint else null
                    if(batteryEp==null || result.characteristics.singleOrNull { it.endpoint==batteryEp }?.read!=true) {
                        beginSubscribe();return
                    }
                    // Optional one-shot battery read is best-effort: failure never blocks connection.
                    queue.enqueue(GattOperation.Read(batteryEp),2500) { r ->
                        if(!ownsInitialization(expected)||state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED,DeviceState.UNSUPPORTED))return@enqueue
                        val raw=(r as? OperationResult.Success)?.readBytes
                        scaleBatteryPercent=raw?.takeIf { it.size==1 }?.get(0)?.toInt()?.and(0xFF)?.takeIf { it in 0..100 }
                        beginSubscribe()
                    }
                }
                fun beginIdentityThenSubscribe() {
                    val identityEndpoints=if(role==DeviceRole.BOOKOO) boundScaleAdapter.preSubscribeReadEndpoints else emptyList()
                    if(identityEndpoints.isEmpty()){beginOptionalBatteryThenSubscribe();return}
                    if(identityEndpoints.any { ep->result.characteristics.singleOrNull { it.endpoint==ep }?.read!=true }) {
                        fail("scale identity characteristic missing or unreadable");return
                    }
                    val values=LinkedHashMap<Endpoint,ByteArray>()
                    val remaining=identityEndpoints.toMutableList()
                    fun readNext() {
                        if(!ownsInitialization(expected)||state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED,DeviceState.UNSUPPORTED))return
                        val next=remaining.removeFirstOrNull()
                        if(next!=null) {
                            step(expected,GattOperation.Read(next),5000) { r ->
                                values[next]=r.readBytes ?: byteArrayOf()
                                readNext()
                            }
                            return
                        }
                        when(val verdict=boundScaleAdapter.verifyIdentity(values,result.characteristics)) {
                            ScaleIdentityResult.Supported -> beginOptionalBatteryThenSubscribe()
                            is ScaleIdentityResult.TransientFailure -> fail(verdict.reason)
                            is ScaleIdentityResult.Unsupported -> rejectUnsupported(verdict.reason)
                        }
                    }
                    readNext()
                }
                val mtu=if(role!=DeviceRole.COFFEE) boundScaleAdapter.preferredMtu else null
                if(mtu!=null) {
                    queue.enqueue(GattOperation.RequestMtu(mtu),2500) {
                        if(!ownsInitialization(expected)||state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED,DeviceState.UNSUPPORTED))return@enqueue
                        beginIdentityThenSubscribe()
                    }
                } else {
                    beginIdentityThenSubscribe()
                }
            }
        }
    }
    private fun authenticateCoffee(expected:Long,auth:EncodedCommand) {
        val attempt=InitialAuthentication(expected,stageDeadline)
        initialAuthentication=attempt
        queue.enqueueTagged(GattOperation.Write(requireNotNull(writeEndpoint),auth.frame.toByteArray(),withResponse),5000,
            urgent=false,kind=CoffeeDeliveryKind.AUTHENTICATE,beforeDispatch={
                if(initialAuthentication!==attempt || !ownsInitialization(expected) || state!=DeviceState.INITIALIZING)false
                else if(clock()>=attempt.stageDeadline){fail(PROTOCOL_TIMEOUT_REASON);false}
                else {
                    val now=clock()
                    coffeeAuthenticationHandoffAt=now
                    attempt.dispatchDeadline=now+5000
                    true
                }
            }) { result ->
            if(initialAuthentication!==attempt || !ownsInitialization(expected) || state!=DeviceState.INITIALIZING)return@enqueueTagged
            val cached=attempt.settings
            initialAuthentication=null
            if(result !is OperationResult.Success){fail("authentication: $result");return@enqueueTagged}
            if(clock()>=attempt.stageDeadline || attempt.dispatchDeadline?.let {clock()>=it}!=false) {
                fail(PROTOCOL_TIMEOUT_REASON);return@enqueueTagged
            }
            // Publish SYNCHRONIZING first. Its observer may replace this owner or supply a
            // newer Settings; neither continuation may be overwritten by this early frame.
            val preserveUplink=pendingPreserveUplinkOnSyncTimeout
            val syncTimeoutMs=if(preserveUplink) CoffeeDownlinkRecovery.RECOVERY_SYNC_TIMEOUT_MS else 10_000L
            initialSynchronization=InitialSynchronization(expected,requireNotNull(address),requireNotNull(coffeeAuthentication),clock(),preserveUplink)
            if(!initializationState(expected,DeviceState.SYNCHRONIZING,syncTimeoutMs))return@enqueueTagged
            if(clock()>=stageDeadline){fail(PROTOCOL_TIMEOUT_REASON);return@enqueueTagged}
            if(cached!=null && SettingsFreshness.isFresh(cached.second,clock()))
                processCoffeeFrame(expected,cached.first,cached.second)
        }
    }
    private fun ownsInitialization(expected:Long)=generation==expected && queue.active
    /** Publish deadlines before observers; a reentrant reconnect owns all further work. */
    private fun initializationState(expected:Long,value:DeviceState,timeout:Long?=null):Boolean {
        if(!ownsInitialization(expected))return false
        if(timeout!=null)stageDeadline=clock()+timeout
        setState(value)
        return ownsInitialization(expected) && state==value
    }
    private fun step(expected:Long,operation:GattOperation,timeout:Long,success:(OperationResult.Success)->Unit) {
        if(!ownsInitialization(expected))return
        queue.enqueue(operation,timeout){ result ->
            if(!ownsInitialization(expected)||state in listOf(DeviceState.DISCONNECTED,DeviceState.FAILED,DeviceState.UNSUPPORTED))return@enqueue
            if(result is OperationResult.Success)success(result) else fail("$operation: $result")
        }
    }
    fun onComplete(generation:Long,token:Long,result:OperationResult)=queue.complete(generation,token,result)
    fun onDisconnected(generation:Long,reason:String){if(this.generation==generation&&queue.active)fail(reason)}
    private var readbackSource: CoffeeReadbackSource? = null
    private var readbackSequence = 0L
    private var lastReadback: CoffeeReadbackFrame? = null
    private var lastOrdinarySettings: CoffeeReadbackFrame.OrdinarySettings? = null
    private var initialSettingsBaseline:NativeCoffeeSample<Settings>?=null
    /** Bootstrap may calibrate displayed temperature but cannot settle a write receipt. */
    val preheatSettingsBaseline:NativeCoffeeSample<Settings>? get() =
        latestOrdinaryCoffeeSettings?.let { NativeCoffeeSample(it.cursor,it.receivedAtMs,it.value) }
            ?: initialSettingsBaseline?.takeIf { it.cursor.source === currentReadbackSource() }
    private var nativeWeeklyFirst: CoffeeReadbackFrame.WeeklyPart? = null
    private var nativeWeeklySecond: CoffeeReadbackFrame.WeeklyPart? = null
    private var nativeIdle:NativeCoffeeSample<IdleTelemetry>?=null
    private var nativeExtraction:NativeCoffeeSample<ExtractionTelemetry>?=null
    val latestNativeIdle get()=nativeIdle?.takeIf { it.cursor.source === currentReadbackSource() }
    val latestNativeExtraction get()=nativeExtraction?.takeIf { it.cursor.source === currentReadbackSource() }
    val latestNativeWeeklyFirst get()=nativeWeeklyFirst?.takeIf { it.cursor.source === currentReadbackSource() }
    val latestNativeWeeklySecond get()=nativeWeeklySecond?.takeIf { it.cursor.source === currentReadbackSource() }

    private fun recordNativeTelemetry(frame:HoyiMessage,at:Long) {
        if (!trackCoffeeDelivery || (frame !is IdleTelemetry && frame !is ExtractionTelemetry)) return
        val source=currentReadbackSource() ?: return
        val lastAt=latestNativeIdle?.capturedAtMs ?: latestNativeExtraction?.capturedAtMs
        if (lastAt!=null && at<lastAt) return
        when (frame) {
            is IdleTelemetry -> {
                nativeIdle=NativeCoffeeSample(CoffeeReadbackCursor(source,++readbackSequence),at,frame)
                nativeExtraction=null
            }
            is ExtractionTelemetry -> {
                nativeExtraction=NativeCoffeeSample(CoffeeReadbackCursor(source,++readbackSequence),at,frame)
                nativeIdle=null
            }
            else -> Unit
        }
    }
    private var shotStartEvidence: ShotStartEvidence? = null
    internal fun shotStartObservation(owner:CoffeeStartContext): ShotStartObservation? =
        shotStartEvidence?.takeIf { it.owner === owner }?.status(currentReadbackSource(),clock())

    private fun currentReadbackSource(): CoffeeReadbackSource? {
        if (role != DeviceRole.COFFEE || state != DeviceState.READY || !queue.active || coffeeAuthentication == null) return null
        val currentAddress = address ?: return null
        return readbackSource?.takeIf { it.generation == generation && it.address == currentAddress }
            ?: CoffeeReadbackSource(currentAddress, generation).also { readbackSource = it }
    }

    val coffeeReadbackCursor: CoffeeReadbackCursor? get() =
        currentReadbackSource()?.let { CoffeeReadbackCursor(it, readbackSequence) }
    val latestCoffeeReadbackFrame: CoffeeReadbackFrame? get() =
        lastReadback?.takeIf { it.cursor.source === currentReadbackSource() }
    val latestOrdinaryCoffeeSettings: CoffeeReadbackFrame.OrdinarySettings? get() =
        lastOrdinarySettings?.takeIf { it.cursor.source === currentReadbackSource() }

    private fun recordLiveReadback(frame: HoyiMessage, now: Long): Boolean {
        // Called at ingress only, never on buffered initialization/replayed packets.
        if (frame !is Settings && frame !is SleepPart) return false
        val source = currentReadbackSource() ?: return false
        if (frame is Settings && lastSettingsAtMs?.let { now < it } == true) return false
        if (lastReadback?.let { it.cursor.source === source && now < it.receivedAtMs } == true) return false
        val cursor = CoffeeReadbackCursor(source, ++readbackSequence)
        lastReadback = when (frame) {
            is Settings -> CoffeeReadbackFrame.OrdinarySettings(cursor, now, frame).also { lastOrdinarySettings=it }
            is SleepPart -> CoffeeReadbackFrame.WeeklyPart(cursor, now, frame).also {
                if (frame.firstDaySundayIndex == 0) {
                    nativeWeeklyFirst=it
                    nativeWeeklySecond=null
                } else if (frame.firstDaySundayIndex == 4) {
                    nativeWeeklySecond=it
                }
            }
        }
        return true
    }

    fun onNotification(generation:Long,endpoint:Endpoint,bytes:ByteArray,capturedAtMs:Long=clock()) {
        if(this.generation!=generation||!queue.active||endpoint!=notifyEndpoint)return
        val now=clock()
        if(role==DeviceRole.BOOKOO) {
            // No pre-subscription unit/status packet may seed the new decoder's trusted state.
            if(state !in listOf(DeviceState.INITIALIZING,DeviceState.SYNCHRONIZING,DeviceState.READY))return
            if(state!=DeviceState.READY && now>=stageDeadline){fail(PROTOCOL_TIMEOUT_REASON);return}
            if(!TelemetryFreshness.isFresh(capturedAtMs,now) ||
                lastScalePacketCapturedAt?.let {capturedAtMs<it}==true)return
            lastScalePacketCapturedAt=capturedAtMs
            when(val decoded=scaleDecoder(bytes,capturedAtMs)) {
                is DecodeResult.Valid -> {
                    if(!ownsInitialization(generation))return
                    val expectedEvidence=boundScaleAdapter.observationEvidence
                    if(decoded.value.evidence!=expectedEvidence) {diagnostic("scale evidence rejected");return}
                    scaleNonGramUnit=null
                    lastScaleObservationAt=now
                    if(state==DeviceState.SYNCHRONIZING)setState(DeviceState.READY)
                    if(!ownsInitialization(generation) || lastScalePacketCapturedAt!=capturedAtMs)return
                    val sample=if(boundScaleAdapter.batteryReadEndpoint!=null)
                        decoded.value.copy(batteryPercent=scaleBatteryPercent) else decoded.value
                    if(state==DeviceState.READY)scaleObservation(sample)
                }
                is DecodeResult.Unknown -> diagnostic("scale decode: Unknown")
                is DecodeResult.Invalid -> diagnostic("scale decode: Invalid (${decoded.reason})")
            }
            return
        }
        val decodedOutcome = if(trackCoffeeDelivery) HoyiCodec.decodeLiveResynchronized(bytes)
            else LiveDecodeOutcome(HoyiCodec.decode(bytes))
        if (decodedOutcome.resynchronized) diagnostic("coffee frame boundary resynchronized")
        when(val decoded=decodedOutcome.result) {
            is DecodeResult.Valid -> {
                val frame=decoded.value
                val handoff=coffeeAuthenticationHandoffAt ?: return
                if(capturedAtMs<handoff)return
                val telemetry=frame is IdleTelemetry || frame is ExtractionTelemetry
                if(telemetry) {
                    if(!TelemetryFreshness.isFresh(capturedAtMs,now) ||
                        lastTelemetryCapturedAt?.let {capturedAtMs<it}==true)return
                } else if(!SettingsFreshness.isFresh(capturedAtMs,now))return

                if(state==DeviceState.INITIALIZING && frame is Settings) {
                    initialAuthentication?.takeIf {it.generation==generation && it.dispatchDeadline!=null}?.let {
                        if(now>=it.stageDeadline || now>=it.dispatchDeadline!!)fail(PROTOCOL_TIMEOUT_REASON)
                        else if(it.settings?.let { sample -> capturedAtMs<sample.second }!=true)
                            it.settings=frame to capturedAtMs
                    }
                    return
                }
                if(state==DeviceState.SYNCHRONIZING && now>=stageDeadline){fail(PROTOCOL_TIMEOUT_REASON);return}
                if(state==DeviceState.SYNCHRONIZING && frame is Settings) {
                    initialSynchronization?.takeIf {it.inFlight}?.let { sync ->
                        val dispatchedAt=sync.dispatchAt ?: return
                        if(capturedAtMs>=dispatchedAt && sync.settings?.let {capturedAtMs<it.second}!=true)
                            sync.settings=frame to capturedAtMs
                        return
                    }
                }
                if(state!=DeviceState.SYNCHRONIZING && state!=DeviceState.READY)return
                if(telemetry) {
                    lastTelemetryCapturedAt=capturedAtMs
                    recordNativeTelemetry(frame,capturedAtMs)
                    shotStartEvidence?.let { evidence ->
                        currentReadbackSource()?.let { source ->
                            if(evidence.status(source,now)==ShotStartObservation.WAITING_FOR_MACHINE) {
                                if(frame is ExtractionTelemetry)evidence.observe(source,capturedAtMs,frame)
                                else if(frame is IdleTelemetry)evidence.observeIdle(source,capturedAtMs)
                            }
                        }
                    }
                } else if(state==DeviceState.READY && !recordLiveReadback(frame,capturedAtMs))return
                processCoffeeFrame(generation,frame,capturedAtMs)
            }
            is DecodeResult.Unknown -> {
                diagnostic("coffee decode: Unknown")
                if(state==DeviceState.READY) onMalformedCoffeeFrame(capturedAtMs)
            }
            is DecodeResult.Invalid -> {
                diagnostic("coffee decode: Invalid (${decoded.reason})")
                if(state==DeviceState.READY) onMalformedCoffeeFrame(capturedAtMs)
            }
        }
    }
    /** Shared live/replayed path; timestamps always describe reception, never replay. */
    private fun processCoffeeFrame(expected:Long,frame:HoyiMessage,now:Long) {
        if(!ownsInitialization(expected))return
        if(state==DeviceState.SYNCHRONIZING)initialSynchronization?.let { sync ->
            when(frame) {
                is IdleTelemetry -> {
                    sync.observedUplinkTelemetry=true
                    sync.lastTelemetry=frame to now
                    sync.idleAt=now.takeIf {frame.sleepStateRaw==0 && CoffeeAlarmPolicy.permitsNewControl(frame.alarmBits)}
                }
                is ExtractionTelemetry -> {
                    sync.observedUplinkTelemetry=true
                    sync.lastTelemetry=frame to now
                    if(sync.extractionObservedAt==null) sync.extractionObservedAt=now
                    sync.extractionFrames++
                    sync.cancelled=true;sync.idleAt=null
                }
                is Settings -> {initialSynchronization=null;diagnostic("coffee.initial_sync.settings=received")}
                else -> Unit
            }
        }
        val bootstrapping=state==DeviceState.SYNCHRONIZING
        val authenticated=state==DeviceState.SYNCHRONIZING||state==DeviceState.READY
        if(frame is Settings && authenticated){lastSettingsAtMs=now;lastSettings=frame;acceptSettings(frame)}
        // READY observers may synchronously replace this connection or publish a newer frame.
        if(!ownsInitialization(expected) || (frame is Settings && lastSettings !== frame))return
        if(state==DeviceState.READY){
            if (trackCoffeeDelivery && bootstrapping && frame is Settings && lastSettings === frame &&
                latestOrdinaryCoffeeSettings==null) currentReadbackSource()?.let { source ->
                initialSettingsBaseline=NativeCoffeeSample(CoffeeReadbackCursor(source,readbackSequence),now,frame)
            }
            when(frame){
                is IdleTelemetry -> {lastIdle=frame;lastIdleAtMs=now;idleSerial++}
                is ExtractionTelemetry -> {lastIdle=null;lastIdleAtMs=null;boilerReadback?.automaticCancelled=true;sleepScheduleReadback?.automaticCancelled=true}
                is SleepPart -> if(frame.firstDaySundayIndex==0) {
                    sleepFirst=frame;sleepFirstAtMs=now;sleepSecondAtMs=null
                } else {sleepSecond=frame;sleepSecondAtMs=now}
                else -> Unit
            }
            coffeeFrame(frame,now)
            downlinkProbe?.let { task ->
                when(frame) {
                    is ExtractionTelemetry -> finishDownlinkProbe(task,OperationResult.Cancelled("machine active"))
                    is Settings -> if(task.dispatched) {
                        val sample=latestOrdinaryCoffeeSettings
                        if(!trackCoffeeDelivery || sample?.let {
                                it.value===frame && it.cursor.source===task.cutSource &&
                                    it.cursor.sequence>task.cutSequence && task.handoffAt?.let { cut -> it.receivedAtMs>=cut }==true
                            }==true) task.received=true
                    }
                    else -> Unit
                }
            }
            settleDownlinkProbe()
            staleSettingsRefresh?.let { task->
                if(frame is Settings && task.dispatched) {
                    val sample=latestOrdinaryCoffeeSettings
                    if(!trackCoffeeDelivery || sample?.let {
                            it.value===frame && it.cursor.source===task.cutSource &&
                                it.cursor.sequence>task.cutSequence && task.handoffAt?.let { cut -> it.receivedAtMs>cut }==true
                        }==true)task.received=true
                }
            }
            settleStaleSettingsRefresh()
            storedRecipeRefreshTask?.let { task ->
                when(frame) {
                    is ExtractionTelemetry -> finishStoredRecipeSettingsRefresh(task,OperationResult.Failed("extraction started"))
                    is Settings -> {
                        val sample=latestOrdinaryCoffeeSettings
                        val postDispatch = !task.dispatched || !trackCoffeeDelivery || sample?.let {
                            it.value===frame && it.cursor.source===task.cutSource &&
                                it.cursor.sequence>task.cutSequence && task.handoffAt?.let { cut -> it.receivedAtMs>cut }==true
                        }==true
                        if(postDispatch) task.received=true
                    }
                    else -> Unit
                }
            }
            settleStoredRecipeSettingsRefresh()
        }
    }
    private fun acceptSettings(frame:Settings){
        // Only profiles with protocol evidence may control; every other firmware stays read-only.
        val permitted=CoffeeFirmwareProfiles.permitsControl(frame.firmwareInteger)
        // UNSUPPORTED bypasses endConnection; clear any stale display classification defensively.
        if(!permitted)lastFailure=null
        downlinkUnresponsive=false
        setState(if(permitted)DeviceState.READY else DeviceState.UNSUPPORTED)
    }
    private fun preserveUplinkReady(sync:InitialSynchronization) {
        initialSynchronization=null
        pendingPreserveUplinkOnSyncTimeout=false
        downlinkUnresponsive=true
        diagnostic("coffee.downlink_unresponsive.uplink_preserved")
        setState(DeviceState.READY)
        if(ownsInitialization(sync.generation) && state==DeviceState.READY) {
            sync.lastTelemetry?.let { (telemetry, at) ->
                if(TelemetryFreshness.isFresh(at,clock())) {
                    when(telemetry) {
                        is IdleTelemetry -> { lastIdle=telemetry; lastIdleAtMs=at; idleSerial++ }
                        is ExtractionTelemetry -> { lastIdle=null; lastIdleAtMs=null }
                        else -> Unit
                    }
                    coffeeFrame(telemetry,at)
                }
            }
        }
    }
    fun tick() {
        queue.tick()
        settleDownlinkProbe()
        settleStaleSettingsRefresh()
        if(!queue.active)return
        boilerReconnectLimit?.let { limit->
            if(generation!=limit.generation || address!=limit.address || state==DeviceState.READY)boilerReconnectLimit=null
            else if(clock()>=limit.deadline) {
                boilerReconnectLimit=null
                if(limit.mayExpire()){fail(PROTOCOL_TIMEOUT_REASON);return}
            }
        }
        scaleTare?.let {if(clock()>=it.deadline)finishScaleTare(it,OperationResult.Unknown("scale tare acknowledgement timeout"))}
        sleepWrite?.let { write ->
            if(write.secondDue?.let { clock() >= it } == true && write.generation == generation) {
                write.secondDue = null
                send(write.frames[1],DeviceRole.COFFEE,kind=CoffeeDeliveryKind.SCHEDULE_SECOND,beforeDispatch={write.beforeDispatch() && canContinueSleepWrite(write)}) { result ->
                    if (ownsInitialization(write.generation) && state == DeviceState.READY) {
                        val target = address
                        val authentication = coffeeAuthentication
                        if (target != null && authentication != null)
                            sleepScheduleReadback = SleepScheduleReadback(write.generation, target, authentication, clock())
                    }
                    finishSleepWrite(write, if (result is OperationResult.Success) result
                        else OperationResult.Unknown("weekly sleep schedule may be partially applied"))
                }
            }
        }
        if(role==DeviceRole.COFFEE && state==DeviceState.SYNCHRONIZING) {
            val sync=initialSynchronization
            val now=clock()
            val extractionGraceExpired = sync?.extractionObservedAt?.let { firstAt ->
                sync.extractionFrames>=EXTRACTION_SYNC_MIN_FRAMES && now>=firstAt+EXTRACTION_SYNC_UPLINK_GRACE_MS
            } == true
            if(sync!=null && extractionGraceExpired) {
                preserveUplinkReady(sync)
                return
            }
        }
        if(state in listOf(DeviceState.INITIALIZING,DeviceState.SYNCHRONIZING)&&clock()>=stageDeadline){
            val sync=initialSynchronization
            if(role==DeviceRole.COFFEE && state==DeviceState.SYNCHRONIZING &&
                sync!=null && sync.preserveUplinkOnTimeout && sync.observedUplinkTelemetry) {
                preserveUplinkReady(sync)
                return
            }
            fail(PROTOCOL_TIMEOUT_REASON);return
        }
        if(role==DeviceRole.BOOKOO&&state==DeviceState.INITIALIZING&&!initBusy&&clock()>=initDue){
            val commands=boundScaleAdapter.initializationCommands;val cmd=commands[initNext]
            initBusy=true
            val expected=generation
            step(expected,GattOperation.Write(requireNotNull(writeEndpoint),cmd.frame.toByteArray(),withResponse),5000){
                initBusy=false;initNext++
                if(initNext==commands.size)scaleInitialized(expected)
                else initDue=clock()+(commands[initNext].delayMs-commands[initNext-1].delayMs)
            }
        }
        tickInitialSynchronization()
        tickStoredRecipeSettingsRefresh()
        tickBoilerSettingsRefresh()
        tickSleepScheduleRefresh()
        tickScaleStatusQuery()
        tickScaleHeartbeat()
    }
    /** One bounded time synchronization, not a pure read and never a control retry. */
    private fun tickInitialSynchronization() {
        val sync=initialSynchronization ?: return
        if(sync.preserveUplinkOnTimeout)return
        fun eligible()=initialSynchronization===sync && ownsInitialization(sync.generation) &&
            address==sync.address && coffeeAuthentication===sync.authentication && state==DeviceState.SYNCHRONIZING &&
            !sync.cancelled && clock()<stageDeadline && TelemetryFreshness.isFresh(sync.idleAt,clock())
        if(sync.used || queue.inFlight || !eligible() || !synchronizationRefreshPermit() || !eligible())return
        sync.used=true;sync.inFlight=true // Consume before enqueue: synchronous callbacks must not re-arm this budget.
        val hardDeadline=sync.startedAt+15_000
        val command=sync.authentication.encodeAt(wallClock())
        queue.enqueueTagged(GattOperation.Write(requireNotNull(writeEndpoint),command.frame.toByteArray(),withResponse),
            minOf(5000,hardDeadline-clock()).coerceAtLeast(1),urgent=false,kind=CoffeeDeliveryKind.INITIAL_SETTINGS_SYNC,beforeDispatch={
                if(!eligible() || !synchronizationRefreshPermit() || !eligible())false
                else {
                    val now=clock()
                    sync.dispatchAt=now
                    sync.dispatchDeadline=minOf(now+5000,hardDeadline)
                    stageDeadline=hardDeadline
                    diagnostic("coffee.initial_sync.refresh=dispatched")
                    true
                }
            }) { result ->
            if(initialSynchronization!==sync || !ownsInitialization(sync.generation) || state!=DeviceState.SYNCHRONIZING)return@enqueueTagged
            if(clock()>=stageDeadline || sync.dispatchDeadline?.let {clock()>=it}!=false)fail(PROTOCOL_TIMEOUT_REASON)
            else if(result !is OperationResult.Success)fail("synchronization refresh: $result")
            else {
                sync.inFlight=false
                sync.settings?.takeIf {SettingsFreshness.isFresh(it.second,clock())}?.let {
                    processCoffeeFrame(sync.generation,it.first,it.second)
                }
            }
        }
    }
    private fun scaleInitialized(expected:Long) {
        if(!ownsInitialization(expected))return
        // Publish before observers: a synchronous valid reading may already advance to READY.
        // A reentrant disconnect/replacement detaches this due time in endConnection.
        heartbeatDue=boundScaleAdapter.heartbeat?.let {clock()+it.intervalMs}
        statusQuerySent=false
        statusQueryDue=boundScaleAdapter.statusQueryCommand?.let {clock()+2000L}
        initializationState(expected,DeviceState.SYNCHRONIZING,5000)
    }
    private fun tickScaleStatusQuery() {
        val cmd=boundScaleAdapter.statusQueryCommand ?: return
        val due=statusQueryDue ?: return
        if(role!=DeviceRole.BOOKOO || state!=DeviceState.SYNCHRONIZING || statusQuerySent ||
            scaleNonGramUnit!=null || clock()<due || queue.inFlight)return
        val endpoint=writeEndpoint ?: return
        val expected=generation
        statusQuerySent=true;statusQueryDue=null
        queue.enqueue(GattOperation.Write(endpoint,cmd.frame.toByteArray(),withResponse),2500,
            beforeDispatch={ownsInitialization(expected) && state==DeviceState.SYNCHRONIZING && scaleNonGramUnit==null}) { result ->
            if(!ownsInitialization(expected))return@enqueue
            if(result !is OperationResult.Success)diagnostic("scale status query: $result")
        }
    }
    private fun tickScaleHeartbeat() {
        val heartbeat=boundScaleAdapter.heartbeat ?: return
        val due=heartbeatDue ?: return
        if(role!=DeviceRole.BOOKOO || heartbeatBusy || clock()<due ||
            state !in listOf(DeviceState.SYNCHRONIZING,DeviceState.READY))return
        val expected=generation
        heartbeatBusy=true;heartbeatDue=null
        val stalled=state==DeviceState.READY &&
            lastScaleObservationAt?.let {clock()-it>=heartbeat.intervalMs*2}==true &&
            boundScaleAdapter.streamRevivalCommands.isNotEmpty()
        val sequence=if(stalled) {
            diagnostic("scale stream stalled; reviving")
            boundScaleAdapter.streamRevivalCommands + heartbeat.command
        } else listOf(heartbeat.command)
        dispatchScaleKeepalive(expected,sequence,0,heartbeat.intervalMs)
    }
    private fun dispatchScaleKeepalive(expected:Long,commands:List<EncodedCommand>,index:Int,intervalMs:Long) {
        queue.enqueue(GattOperation.Write(requireNotNull(writeEndpoint),commands[index].frame.toByteArray(),withResponse),5000,
            beforeDispatch={ownsInitialization(expected) && state in listOf(DeviceState.SYNCHRONIZING,DeviceState.READY)}) {result->
            // Never let a detached heartbeat re-arm or clear the replacement owner's pending work.
            if(!ownsInitialization(expected))return@enqueue
            if(result is OperationResult.Success) {
                if(index+1<commands.size && state in listOf(DeviceState.SYNCHRONIZING,DeviceState.READY)) {
                    dispatchScaleKeepalive(expected,commands,index+1,intervalMs)
                } else {
                    heartbeatBusy=false
                    heartbeatDue=clock()+intervalMs
                }
            } else {
                heartbeatBusy=false
                fail("scale heartbeat failed: $result")
            }
        }
    }
    private var stopAdmissionGeneration: Long? = null
    private fun send(command:EncodedCommand,expectedRole:DeviceRole,urgent:Boolean=false,
        beforeDispatch:()->Boolean={true},storedRecipeOwner:Any?=null,kind:CoffeeDeliveryKind?=null,onHandoff:(()->Unit)?=null,callback:(OperationResult)->Unit) {
        fun ownsWritePermit() = urgent || (stopAdmissionGeneration != generation && staleSettingsRefresh==null && downlinkProbe==null && (storedRecipeWrite == null || storedRecipeWrite === storedRecipeOwner))
        if (!ownsWritePermit()) { callback(OperationResult.Failed("machine synchronization or stored recipe write active")); return }
        if(role!=expectedRole||state!=DeviceState.READY){callback(OperationResult.Failed("device not ready or wrong role"));return}
        val endpoint=writeEndpoint ?: run {callback(OperationResult.Failed("scale transport is read-only"));return}
        queue.enqueueTagged(GattOperation.Write(endpoint,command.frame.toByteArray(),withResponse),5000,urgent,
            beforeDispatch={state==DeviceState.READY && ownsWritePermit() && beforeDispatch()},kind=kind,onHandoff=onHandoff,callback=callback)
    }
    private fun canControlFromIdle(idleMaxAgeMs:Long = TelemetryFreshness.DEFAULT_MAX_AGE_MS):Boolean {
        val idle=lastIdle ?: return false
        val observedAt=lastIdleAtMs ?: return false
        val now=clock()
        return role==DeviceRole.COFFEE && state==DeviceState.READY && !downlinkUnresponsive &&
            TelemetryFreshness.isFresh(observedAt,now,idleMaxAgeMs) && idle.sleepStateRaw==0 && CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)
    }
    private fun canControlWithFreshSettings():Boolean =
        canControlFromIdle() && SettingsFreshness.isFresh(lastSettingsAtMs,clock())
    private fun canControlWithBrewSettings(idleMaxAgeMs:Long = TelemetryFreshness.DEFAULT_MAX_AGE_MS):Boolean = canControlFromIdle(idleMaxAgeMs) &&
        BrewSettingsEvidence.isAvailable(state==DeviceState.READY,lastSettings!=null,lastSettingsAtMs,clock())
    private fun canCancelBrewWait():Boolean {
        val idle=lastIdle ?: return false
        val observedAt=lastIdleAtMs ?: return false
        val now=clock()
        // Cancellation is allowed during an alarm, but never from stale or extraction telemetry.
        return role==DeviceRole.COFFEE && state==DeviceState.READY && !downlinkUnresponsive &&
            TelemetryFreshness.isFresh(observedAt,now) && idle.sleepStateRaw==0
    }
    private fun permittedStart(parameters:StartParameters):EncodedCommand? {
        // Follow is limited to temporary complete recipes and the exact compatibility profiles.
        // This must precede captured/additional frame fast paths as well as host permits.
        if (CustomCurveFirmwarePolicy.isPressureFollow(parameters) &&
            (!CustomCurveStartPolicy.permits(parameters) || !CustomCurveFirmwarePolicy.permits(parameters, observedFirmware))) return null
        val command=runCatching { CoffeeCommands.start(parameters) }.getOrNull() ?: return null
        val captured=setOf("02175B006C005A410000015E1600AA00000000DA","02DF5C0046001426140000A0050190008C000059","02DF5C00880014231200009605019000820000AC")
        return command.takeIf { it.frame.hex() in captured || it.frame.hex() in additionalStartFrames ||
            (CustomPressureStartPolicy.permits(parameters) &&
                runCatching {customPressureStartPermit(parameters)}.getOrDefault(false)) ||
            (CustomCurveStartPolicy.permits(parameters) && CustomCurveFirmwarePolicy.permits(parameters, observedFirmware) &&
                runCatching {customCurveStartPermit(parameters)}.getOrDefault(false)) }
    }
    private fun canStartExtraction(parameters:StartParameters,allowThermalLeadStart:Boolean=false,
        idleMaxAgeMs:Long = TelemetryFreshness.DEFAULT_MAX_AGE_MS):Boolean {
        if(!canControlWithBrewSettings(idleMaxAgeMs)) return false
        val settings=lastSettings ?: return false
        if(settings.flags and 0x04 == 0) return true
        val idle=lastIdle ?: return false
        val corrected=BrewTemperaturePolicy.correctedTemperature(
            idle.brewTemperatureHundredthsC,settings.brewCompensationTenthsC)
        if(BrewTemperaturePolicy.isAtTarget(corrected,parameters.temperatureC)) return true
        if(!allowThermalLeadStart) return false
        val targetHundredths=parameters.temperatureC.toLong() * 100
        return corrected.toLong() in (targetHundredths - 250)..(targetHundredths + 150)
    }
    fun captureStartContext(
        parameters:StartParameters,
        allowThermalLeadStart:Boolean=false,
        allowTareIdleJitter:Boolean=false,
    ):CoffeeStartContext? {
        if(!canStartExtraction(parameters,allowThermalLeadStart,TelemetryFreshness.DEFAULT_MAX_AGE_MS) || sleepWrite!=null || storedRecipeWrite!=null || permittedStart(parameters)==null) return null
        val settings=lastSettings ?: return null
        return CoffeeStartContext(generation,address,parameters,settings.flags and 0x26,settings.firmwareInteger,
            settings.brewTemperatureC,settings.brewCompensationTenthsC,clock(),allowThermalLeadStart,allowTareIdleJitter)
    }
    fun startConditionsValid(parameters:StartParameters,context:CoffeeStartContext):Boolean {
        val settings=lastSettings ?: return false
        val now=clock()
        val idleMaxAgeMs = if (context.allowTareIdleJitter) {
            CoffeeDownlinkRecovery.TARE_PREFLIGHT_IDLE_MAX_AGE_MS
        } else {
            TelemetryFreshness.DEFAULT_MAX_AGE_MS
        }
        return context.generation==generation && context.address==address && context.parameters==parameters &&
            context.capturedAt<=now && now-context.capturedAt<5000 &&
            settings.flags and 0x26 == context.settingsFlags &&
            settings.firmwareInteger==context.firmwareInteger &&
            settings.brewTemperatureC==context.brewTemperatureC &&
            settings.brewCompensationTenthsC==context.compensationTenthsC &&
            permittedStart(parameters)!=null &&
            canStartExtraction(parameters,context.allowThermalLeadStart,idleMaxAgeMs)
    }
    fun startExtraction(parameters:StartParameters,callback:(OperationResult)->Unit) {
        val context=captureStartContext(parameters)
        if(context==null) {callback(OperationResult.Failed("start conditions not ready"));return}
        startExtraction(parameters,context,callback)
    }
    fun startExtraction(parameters:StartParameters,context:CoffeeStartContext,callback:(OperationResult)->Unit)=
        startExtraction(parameters,context,{true},callback)
    fun startExtraction(parameters:StartParameters,context:CoffeeStartContext,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        if (sleepWrite != null) { callback(OperationResult.Failed("weekly sleep write active")); return }
        if (!startConditionsValid(parameters,context)) {
            callback(OperationResult.Failed("original start context no longer valid")); return
        }
        // Product host supplies only frames checked against the extracted legacy encoder.
        val command=permittedStart(parameters)
        if(command==null){callback(OperationResult.Failed("curve outside validated profile set"));return}
        if (!yieldSettingsReadbackForStart()) {
            callback(OperationResult.Failed("settings sync write still pending"))
            return
        }
        var evidence: ShotStartEvidence? = null
        send(command,DeviceRole.COFFEE,kind=CoffeeDeliveryKind.START,
            beforeDispatch={beforeDispatch() && startConditionsValid(parameters,context)}, onHandoff={
                if (trackCoffeeDelivery) {
                    evidence = currentReadbackSource()?.let { ShotStartEvidence(context,it,clock()) }
                    shotStartEvidence = evidence
                }
            }) { result ->
            if ((result is OperationResult.Failed || result is OperationResult.Cancelled) &&
                shotStartEvidence === evidence) shotStartEvidence = null
            callback(result)
        }
    }
    /**
     * Dispatches a mid-extraction 20-byte `0x02` hot-switch frame without requiring idle `0x40`.
     * Enforces exact connection generation/address, [HotSwitchFramePolicy], firmware compatibility,
     * and never retries an `Unknown` write.
     */
    fun hotSwitchExtraction(
        parameters: StartParameters,
        expectedAddress: String?,
        expectedGeneration: Long,
        beforeDispatch: () -> Boolean = { true },
        callback: (OperationResult) -> Unit,
    ) {
        fun sameActiveSession(): Boolean = role == DeviceRole.COFFEE && state == DeviceState.READY &&
            !downlinkUnresponsive && generation == expectedGeneration &&
            !expectedAddress.isNullOrBlank() && address?.equals(expectedAddress, ignoreCase = true) == true &&
            sleepWrite == null && storedRecipeWrite == null && stopAdmissionGeneration != generation &&
            (lastIdle?.alarmBits?.let(CoffeeAlarmPolicy::permitsNewControl) ?: true)
        if (!sameActiveSession()) {
            callback(OperationResult.Failed("hot-switch session not ready or changed")); return
        }
        if (!HotSwitchFramePolicy.permits(parameters) ||
            !CustomCurveFirmwarePolicy.permits(parameters, observedFirmware)) {
            callback(OperationResult.Failed("hot-switch parameters outside policy")); return
        }
        val command = permittedStart(parameters)
        if (command == null) {
            callback(OperationResult.Failed("hot-switch frame not permitted by host")); return
        }
        send(
            command,
            DeviceRole.COFFEE,
            kind = CoffeeDeliveryKind.HOT_SWITCH,
            beforeDispatch = { sameActiveSession() && beforeDispatch() && permittedStart(parameters) != null },
            callback = callback,
        )
    }
    fun stopExtraction(slot:Int,callback:(OperationResult)->Unit)=stopExtraction(slot,address,{true},callback)
    fun stopExtraction(slot:Int,expectedAddress:String?,callback:(OperationResult)->Unit)=
        stopExtraction(slot,expectedAddress,{true},callback)
    fun stopExtraction(slot:Int,expectedAddress:String?,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        require(slot in 1..5 || slot == 7)
        val stopGeneration=generation
        fun sameTarget():Boolean = role==DeviceRole.COFFEE && state==DeviceState.READY &&
            generation==stopGeneration && !expectedAddress.isNullOrBlank() &&
            address?.equals(expectedAddress,ignoreCase=true)==true
        fun mayDispatch():Boolean = sameTarget() && beforeDispatch()
        if (!sameTarget()) {
            callback(OperationResult.Failed("stop requires the expected ready coffee device"));return
        }
        if (!beforeDispatch()) {
            callback(OperationResult.Cancelled("stop guard rejected"));return
        }
        if(stopAdmissionGeneration == stopGeneration) {
            callback(OperationResult.Cancelled("stop admission already active"));return
        }
        // Cancellation delivers callbacks synchronously. Do not let their reentrant ordinary
        // control requests use an otherwise-empty queue ahead of this stop.
        val previousBarrier = stopAdmissionGeneration
        stopAdmissionGeneration = stopGeneration
        try {
            cancelSleepWrite("stop requested during weekly sleep write")
            if(!sameTarget()){callback(OperationResult.Failed("stop connection changed during sleep cancellation"));return}
            if(!beforeDispatch()){callback(OperationResult.Cancelled("stop guard rejected during sleep cancellation"));return}
            // An emergency stop must not be followed by older, still-queued control writes.
            queue.cancelPending { it is GattOperation.Write }
            if(!sameTarget()){callback(OperationResult.Failed("stop connection changed during queue cancellation"));return}
            if(!beforeDispatch()){callback(OperationResult.Cancelled("stop guard rejected during queue cancellation"));return}
            send(CoffeeCommands.stop(slot),DeviceRole.COFFEE,urgent=true,kind=CoffeeDeliveryKind.STOP,
                beforeDispatch=::mayDispatch,callback=callback)
        } finally { stopAdmissionGeneration = previousBarrier }
    }
    fun tare(beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        val command=boundScaleAdapter.tareCommand
        if(!boundScaleAdapter.capabilities.tare || command==null) {
            callback(OperationResult.Failed("scale tare not supported by verified adapter"));return
        }
        if(!boundScaleAdapter.requiresTareAcknowledgement) {
            send(command,DeviceRole.BOOKOO,beforeDispatch=beforeDispatch,callback=callback)
            return
        }
        if(scaleTare!=null){callback(OperationResult.Failed("scale tare pending"));return}
        val pending=ScaleTare(callback)
        val expected=generation
        scaleTare=pending
        send(command,DeviceRole.BOOKOO,beforeDispatch={
            val allowed=ownsInitialization(expected) && scaleTare===pending && beforeDispatch()
            if(allowed){pending.dispatched=true;pending.deadline=clock()+5000}
            allowed
        }) {result->
            if(scaleTare===pending) {
                pending.written=result
                completeScaleTare(pending)
            }
        }
    }
    private fun sendFromIdle(command:EncodedCommand,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        if (!canControlFromIdle()) {
            callback(OperationResult.Failed("fresh awake idle telemetry without blocking alarms required"))
            return
        }
        send(command,DeviceRole.COFFEE,kind=CoffeeDeliveryKind.SLEEP,beforeDispatch={beforeDispatch() && canControlFromIdle()},callback=callback)
    }
    private fun canStartPreheat():Boolean =
        canControlWithBrewSettings() && lastSettings?.flags?.and(0x04) == 0x04
    private fun currentWeeklyActivationBaseline(): List<WeeklySleepDay>? {
        val source=currentReadbackSource() ?: return null
        val first=nativeWeeklyFirst ?: return null
        val second=nativeWeeklySecond ?: return null
        if (first.cursor.source !== source || second.cursor.source !== source ||
            first.cursor.sequence >= second.cursor.sequence ||
            !SleepScheduleFreshness.isFresh(first.value,first.receivedAtMs,second.value,second.receivedAtMs,clock()))
            return null
        return WeeklySleepSchedule.fromReadback(first.value,second.value)?.days
    }
    private fun standbyCompanionBaseline():Settings? =
        if (!trackCoffeeDelivery) lastSettings
        else preheatSettingsBaseline?.takeIf {
            it.value === lastSettings && SettingsFreshness.isFresh(it.capturedAtMs,clock())
        }?.value
    private fun canWriteSetting(change: MachineSettingChange): Boolean =
        canControlWithFreshSettings() && when(change) {
            // New slow-flow global writes require the exact reviewed firmware at dispatch too.
            is MachineSettingChange.LeverMode -> MachineModeFirmwarePolicy.permits(change, observedFirmware)
            is MachineSettingChange.StandbyDelay -> standbyCompanionBaseline()?.standbyTemperatureC == change.temperatureC
            is MachineSettingChange.StandbyTemperature -> standbyCompanionBaseline()?.standbyMinutes == change.minutes
            is MachineSettingChange.SleepScheduleEnabled -> !change.enabled ||
                if (trackCoffeeDelivery) currentWeeklyActivationBaseline()!=null
                else SleepScheduleFreshness.isFresh(sleepFirst,sleepFirstAtMs,sleepSecond,sleepSecondAtMs,clock())
            else -> true
        }
    /** Persistent single-recipe overwrite. Success means GATT completion only, never verified storage.
     * No automatic retry, refresh, reconnect, or extraction is performed by this operation.
     */
    fun writeStoredLeverRecipe(parameters:StartParameters,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) =
        writeStoredLeverRecipe(parameters,beforeDispatch,{},callback)
    fun writeStoredLeverRecipe(parameters:StartParameters,beforeDispatch:()->Boolean,onDispatch:()->Unit,callback:(OperationResult)->Unit) {
        // Stored recipe need not be the current extraction selection. The caller must validate
        // the captured library item at dispatch; this layer still enforces known wire subsets.
        fun knownRecipe():Boolean = CustomCurveFirmwarePolicy.permitsStoredRecipe(parameters,observedFirmware) && (permittedStart(parameters)!=null ||
            CustomPressureStartPolicy.permits(parameters) ||
            (CustomCurveStartPolicy.permits(parameters) && CustomCurveFirmwarePolicy.permits(parameters,observedFirmware)))
        val expectedGeneration=generation
        val expectedAddress=address
        fun conditions():Boolean = generation==expectedGeneration && address==expectedAddress &&
            !expectedAddress.isNullOrBlank() && canControlWithFreshSettings() &&
            lastSettings?.firmwareInteger in setOf(CoffeeFirmwareProfiles.FW_1_1_3,CoffeeFirmwareProfiles.FW_1_1_4,CoffeeFirmwareProfiles.FW_1_1_5,CoffeeFirmwareProfiles.FW_1_1_6) &&
            sleepWrite==null && boilerRefreshTask?.let { clock()<it.deadline }!=true &&
            sleepScheduleRefreshTask?.let { clock()<it.deadline }!=true &&
            boilerReconnectLimit==null && knownRecipe()
        val command=runCatching { CoffeeCommands.storedLeverRecipe(parameters) }.getOrNull()
        if(command==null || storedRecipeWrite!=null || queue.inFlight || !conditions()) {
            callback(OperationResult.Failed("stored recipe requires supported firmware, validated curve and fresh idle settings"));return
        }
        // Reserve the session before the application's persistence callback can re-enter it.
        val owner=Any();storedRecipeWrite=owner;storedRecipeRefresh=null
        storedRecipeRefreshTask?.let { finishStoredRecipeSettingsRefresh(it,OperationResult.Failed("superseded by new stored recipe write")) }
        val authentication=coffeeAuthentication
        var dispatched=false
        send(command,DeviceRole.COFFEE,storedRecipeOwner=owner,kind=CoffeeDeliveryKind.STORED_RECIPE,beforeDispatch={
            // The host callback may mutate state/connection, so re-check after it returns too.
            val allowed=storedRecipeWrite===owner && conditions() && beforeDispatch() &&
                storedRecipeWrite===owner && conditions()
            if(allowed) {
                dispatched=true
                lastSettingsAtMs=null
                onDispatch()
            }
            allowed && storedRecipeWrite===owner && generation==expectedGeneration && address==expectedAddress
        }) { result ->
            if(storedRecipeWrite===owner)storedRecipeWrite=null
            if(dispatched && result is OperationResult.Success && generation==expectedGeneration &&
                address==expectedAddress && state==DeviceState.READY && authentication!=null &&
                coffeeAuthentication===authentication) {
                val completedAt=clock()
                storedRecipeRefresh=StoredRecipeRefresh(expectedGeneration,requireNotNull(expectedAddress),authentication,completedAt,completedAt+6000)
            }
            // Once dispatch begins, a transport failure cannot prove that the machine did not save.
            callback(if(dispatched && result !is OperationResult.Success && result !is OperationResult.Unknown)
                OperationResult.Unknown("stored recipe submission outcome unknown") else result)
        }
    }

    private fun ownsStoredRecipeRefresh(refresh:StoredRecipeRefresh):Boolean =
        stopAdmissionGeneration!=generation && generation==refresh.generation && address==refresh.address &&
            coffeeAuthentication===refresh.authentication && state==DeviceState.READY &&
            sleepWrite==null && storedRecipeWrite==null && boilerRefreshTask==null &&
            sleepScheduleRefreshTask==null && boilerReconnectLimit==null

    private fun finishStoredRecipeSettingsRefresh(task:StoredRecipeRefreshTask,result:OperationResult) {
        if(storedRecipeRefreshTask!==task)return
        storedRecipeRefreshTask=null
        task.done(result)
    }

    private fun settleStoredRecipeSettingsRefresh() {
        val task=storedRecipeRefreshTask ?: return
        if(!ownsStoredRecipeRefresh(task.refresh)) {
            finishStoredRecipeSettingsRefresh(task,OperationResult.Failed("stored recipe settings refresh owner changed"));return
        }
        if(task.received && (!task.inFlight || task.written)) {
            finishStoredRecipeSettingsRefresh(task,OperationResult.Success());return
        }
        if(!task.dispatched && !task.inFlight && SettingsFreshness.isFresh(lastSettingsAtMs,clock())) {
            finishStoredRecipeSettingsRefresh(task,OperationResult.Success());return
        }
    }

    /** Bounded authenticated time synchronization after successful 0x08 transport only.
     * Delays +350ms for STM32 EEPROM persistence before the first 0x01 and allows at most one
     * bounded retry (+1850ms) until a fresh 0x83 SETTINGS frame arrives.
     * Its 0x83 notification refreshes SETTINGS, never verifies recipe persistence. */
    fun refreshStoredRecipeSettings(beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        val refresh=storedRecipeRefresh
        storedRecipeRefresh=null // consumed even when conditions fail; never retry 0x08 / reconnect
        if(refresh==null || storedRecipeRefreshTask!=null || queue.inFlight ||
            !ownsStoredRecipeRefresh(refresh) || clock()>=refresh.deadline ||
            !beforeDispatch() || !ownsStoredRecipeRefresh(refresh)) {
            done(OperationResult.Failed("no eligible stored recipe settings refresh"));return
        }
        val due=listOf(refresh.startedAt+350,refresh.startedAt+1850)
        storedRecipeRefreshTask=StoredRecipeRefreshTask(refresh,due,beforeDispatch,done)
        tickStoredRecipeSettingsRefresh()
    }

    private fun tickStoredRecipeSettingsRefresh() {
        val task=storedRecipeRefreshTask ?: return
        val refresh=task.refresh
        if(!ownsStoredRecipeRefresh(refresh) || !task.beforeDispatch() || !ownsStoredRecipeRefresh(refresh)) {
            finishStoredRecipeSettingsRefresh(task,OperationResult.Failed("stored recipe settings refresh cancelled"));return
        }
        if(task.received && (!task.inFlight || task.written)) {
            finishStoredRecipeSettingsRefresh(task,OperationResult.Success());return
        }
        if(!task.dispatched && !task.inFlight && SettingsFreshness.isFresh(lastSettingsAtMs,clock())) {
            finishStoredRecipeSettingsRefresh(task,OperationResult.Success());return
        }
        val now=clock()
        if(now>=refresh.deadline) {
            finishStoredRecipeSettingsRefresh(task,
                if(task.dispatched) OperationResult.Unknown("stored recipe settings refresh timeout")
                else OperationResult.Failed("stored recipe settings refresh deadline"))
            return
        }
        if(task.inFlight || task.next>=task.due.size || queue.inFlight ||
            now<maxOf(task.due[task.next],task.lastDispatchAt?.plus(350) ?: 0) ||
            task.waitAfterIdle?.let { idleSerial<=it }==true) return
        if(!canControlFromIdle()) {
            task.waitAfterIdle=idleSerial;return
        }
        task.waitAfterIdle=null
        task.inFlight=true
        task.written=false
        var sentThisAttempt=false
        queue.enqueueTagged(GattOperation.Write(requireNotNull(writeEndpoint),
            refresh.authentication.encodeAt(wallClock()).frame.toByteArray(),withResponse),
            5000,urgent=false,kind=CoffeeDeliveryKind.SETTINGS_REFRESH,beforeDispatch={
                val allowed=storedRecipeRefreshTask===task && !task.received &&
                    (task.dispatched || !SettingsFreshness.isFresh(lastSettingsAtMs,clock())) &&
                    ownsStoredRecipeRefresh(refresh) && clock()<refresh.deadline &&
                    canControlFromIdle() && task.beforeDispatch() &&
                    ownsStoredRecipeRefresh(refresh) && canControlFromIdle()
                if(allowed) {
                    sentThisAttempt=true
                    task.next++
                    task.lastDispatchAt=clock()
                }
                allowed
            },onHandoff={
                task.dispatched=true
                if(trackCoffeeDelivery) {
                    val cursor=coffeeReadbackCursor
                    task.cutSource=cursor?.source
                    task.cutSequence=cursor?.sequence ?: 0
                    task.handoffAt=clock()
                }
            }) { result ->
            task.inFlight=false
            if(storedRecipeRefreshTask!==task)return@enqueueTagged
            if(sentThisAttempt) {
                if(result !is OperationResult.Success) {
                    finishStoredRecipeSettingsRefresh(task,result)
                } else {
                    task.written=true
                    settleStoredRecipeSettingsRefresh()
                }
            } else if(task.received || (!task.dispatched && SettingsFreshness.isFresh(lastSettingsAtMs,clock()))) {
                finishStoredRecipeSettingsRefresh(task,OperationResult.Success())
            } else if(!ownsStoredRecipeRefresh(refresh) || !task.beforeDispatch() || clock()>=refresh.deadline) {
                finishStoredRecipeSettingsRefresh(task,OperationResult.Failed("stored recipe settings refresh cancelled"))
            } else {
                task.waitAfterIdle=idleSerial
            }
        }
    }

    fun writeSetting(change:MachineSettingChange,callback:(OperationResult)->Unit)=writeSetting(change,{true},callback)
    fun writeSetting(change:MachineSettingChange,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) =
        writeSettingWithEvidence(change,beforeDispatch) { result, _ -> callback(result) }

    fun writeSettingWithEvidence(change:MachineSettingChange,beforeDispatch:()->Boolean,
        callback:(OperationResult,CoffeeReadbackEvidence.Setting?)->Unit) {
        boilerReadback=null;boilerRefreshTask=null
        if (sleepWrite != null) callback(OperationResult.Failed("weekly sleep write active"),null)
        else if (!canWriteSetting(change)) callback(OperationResult.Failed("fresh settings with unchanged companion value required"),null)
        else {
            fun enablingPlanBaseline() = if (trackCoffeeDelivery) currentWeeklyActivationBaseline()
                else WeeklySleepSchedule.fromReadback(sleepFirst,sleepSecond)?.days
            val enablingPlan = if(change is MachineSettingChange.SleepScheduleEnabled && change.enabled)
                enablingPlanBaseline() else null
            val expected=generation
            val expectedFirmware=observedFirmware
            var dispatchSource:CoffeeReadbackSource? = null
            send(CoffeeCommands.setting(change),DeviceRole.COFFEE,kind=when(change) {
                is MachineSettingChange.BrewHeating, is MachineSettingChange.SteamHeating -> CoffeeDeliveryKind.BOILER
                else -> CoffeeDeliveryKind.SETTING
            },
                beforeDispatch={beforeDispatch() && canWriteSetting(change) &&
                    (change !is MachineSettingChange.LeverMode || observedFirmware==expectedFirmware) &&
                    (enablingPlan == null || enablingPlanBaseline() == enablingPlan)},
                onHandoff={ if (trackCoffeeDelivery) dispatchSource=currentReadbackSource() }) {result->
                // Arm before the host callback: it must enter WAITING_READBACK before requesting refresh.
                if(result is OperationResult.Success && ownsInitialization(expected) && state==DeviceState.READY &&
                    SettingsReadbackPolicy.supports(change))
                    coffeeAuthentication?.let { authentication->address?.let { target->
                        boilerReadback=BoilerReadback(expected,target,authentication,clock(),SettingsReadbackPolicy.isBoiler(change),change)
                    } }
                val evidence = if (result is OperationResult.Success || result is OperationResult.Unknown)
                    coffeeReadbackCursor?.takeIf { it.source === dispatchSource }?.let {
                        CoffeeReadbackEvidence.Setting(change,it,clock())
                    } else null
                callback(result,evidence)
            }
        }
    }
    private fun ownsBoilerReadback(readback:BoilerReadback):Boolean = boilerReadback===readback &&
        ownsInitialization(readback.generation) && address==readback.address &&
        coffeeAuthentication===readback.authentication && state==DeviceState.READY
    private fun boilerRecoveryIdleEligible():Boolean =
        canControlFromIdle() && (!trackCoffeeDelivery || latestNativeIdle?.let {
            it.value === lastIdle && TelemetryFreshness.isFresh(it.capturedAtMs,clock())
        }==true)

    /** Bounded authenticated time-sync requests, NOT pure reads or boiler-control retries.
     * GATT success never confirms application. The host owns the original six-second watchdog. */
    fun refreshBoilerSettings(beforeDispatch:()->Boolean,singleBoiler:Boolean=false,outcome:(Int,OperationResult)->Unit) {
        val readback=boilerReadback
        if(readback==null || !ownsBoilerReadback(readback) || readback.automaticStarted || clock()>=readback.deadline) {
            outcome(0,OperationResult.Failed("no eligible boiler settings refresh"));return
        }
        readback.automaticStarted=true
        val one=singleBoiler && readback.allowReconnect
        val due=if(one)listOf(readback.startedAt+350) else listOf(readback.startedAt+250,readback.startedAt+1250)
        boilerRefreshTask=BoilerRefreshTask(false,readback.deadline,due,beforeDispatch,outcome)
    }
    val boilerSettingsRecoveryBusy:Boolean get()=boilerRefreshTask?.let {it.manual && clock()<it.deadline}==true
    val canRefreshUnknownBoilerSettings:Boolean get()=boilerReadback?.let {
        ownsBoilerReadback(it) && !boilerSettingsRecoveryBusy &&
            (if(it.allowReconnect) boilerRecoveryIdleEligible() else canControlFromIdle()) && sleepWrite==null
    }==true
    /** Explicit user recovery is one synchronization attempt and does not require fresh settings.
     * Only the live original successful boiler write can supply credentials/provenance. */
    fun refreshUnknownBoilerSettings(beforeDispatch:()->Boolean,outcome:(Int,OperationResult)->Unit) {
        if(!canRefreshUnknownBoilerSettings || !beforeDispatch()) {
            outcome(0,OperationResult.Failed("no eligible boiler settings recovery"));return
        }
        val now=clock()
        boilerRefreshTask=BoilerRefreshTask(true,now+6000,listOf(now+250),beforeDispatch,outcome)
    }
    private fun tickBoilerSettingsRefresh() {
        val task=boilerRefreshTask ?: return
        val readback=boilerReadback ?: run {boilerRefreshTask=null;return}
        if(!ownsBoilerReadback(readback) || !task.beforeDispatch() || !task.manual && readback.automaticCancelled) {
            if(!task.manual)readback.automaticCancelled=true
            boilerRefreshTask=null;return
        }
        if(clock()>=task.deadline) {
            boilerRefreshTask=null
            task.outcome(0,OperationResult.Unknown("boiler settings refresh deadline"));return
        }
        if(task.inFlight || task.next>=task.due.size || clock()<maxOf(task.due[task.next],task.lastDispatchAt?.plus(250) ?: 0) ||
            task.waitAfterIdle?.let {idleSerial<=it}==true)return
        fun eligibleIdle()=if(readback.allowReconnect) boilerRecoveryIdleEligible() else canControlFromIdle()
        // Missing/stale idle waits for a genuinely newer report, not repeated failed writes.
        // An accepted setting write already passed freshness admission; do not abort its readback
        // if the pre-write 0x83 baseline crosses 180s during the short post-write grace window.
        if(!eligibleIdle() || sleepWrite!=null) {
            task.waitAfterIdle=idleSerial;return
        }
        task.waitAfterIdle=null;task.inFlight=true
        var dispatched=false
        var attempt=0
        send(readback.authentication.encodeAt(wallClock()),DeviceRole.COFFEE,kind=CoffeeDeliveryKind.SETTINGS_REFRESH,beforeDispatch={
            val allowed=boilerRefreshTask===task && ownsBoilerReadback(readback) && clock()<task.deadline &&
                task.beforeDispatch() && sleepWrite==null && eligibleIdle()
            if(allowed) {
                dispatched=true;attempt=++task.next;readback.syncDispatched=true;task.lastDispatchAt=clock()
                if(!task.manual)readback.syncAttempts++
            }
            allowed
        }) {result->
            task.inFlight=false
            if (trackCoffeeDelivery && dispatched && result is OperationResult.Success &&
                readback.allowReconnect && ownsBoilerReadback(readback)) coffeeReadbackCursor?.let {
                if (!task.manual) readback.deliveredAutomaticSyncs++
                readback.syncEvidence=CoffeeReadbackEvidence.Setting(readback.intent,it,clock())
                readback.syncEvidenceDeadline=task.deadline
            }
            task.outcome(attempt,result)
            if(boilerRefreshTask===task && !dispatched)task.waitAfterIdle=idleSerial
        }
    }
    /** Typed mismatch reconciliation starts only after this transaction actually sends sync. */
    val boilerReconciliationReady:Boolean get()=boilerReadback?.let {it.allowReconnect && ownsBoilerReadback(it) && it.syncDispatched}==true ||
        boilerReconnectLimit?.let {generation==it.generation && address==it.address && state==DeviceState.READY}==true
    val canReconnectBoilerSettings:Boolean get()=boilerReadback?.let {
        it.allowReconnect && ownsBoilerReadback(it) && it.automaticStarted && !it.automaticCancelled && it.syncAttempts==2 && !it.reconnectUsed &&
            (!trackCoffeeDelivery || it.deliveredAutomaticSyncs==2) && clock()>=it.startedAt+3000 && clock()<it.deadline && boilerRefreshTask?.inFlight!=true &&
            boilerRecoveryIdleEligible() && sleepWrite==null
    }==true
    /** Consume the one reconnect fallback before synchronous disconnect callbacks run. */
    fun reconnectBoilerSettings(beforeDispatch:()->Boolean,mayExpire:()->Boolean):Boolean {
        val readback=boilerReadback ?: return false
        if(!canReconnectBoilerSettings || !beforeDispatch() ||
            boilerReadback!==readback || !canReconnectBoilerSettings) return false
        val now=clock()
        val rebind=if (trackCoffeeDelivery) currentReadbackSource()?.let {
            BoilerRebind(it,readback.intent,readback.address,now,readback.startedAt+18000)
        } ?: return false else null
        readback.reconnectUsed=true;boilerRefreshTask=null
        connectInternal(readback.address,readback.authentication.atTime(wallClock()),rebind)
        if(generation==readback.generation+1 && address==readback.address && state!=DeviceState.READY &&
            (!trackCoffeeDelivery || boilerRebind===rebind))
            boilerReconnectLimit=BoilerReconnectLimit(generation,readback.address,readback.startedAt+18000,mayExpire)
        return true
    }
    private fun canBeginSleepWrite(expected:WeeklySleepSchedule):Boolean = canControlFromIdle() &&
        (!trackCoffeeDelivery || currentWeeklyActivationBaseline()==expected.days) &&
        SleepScheduleFreshness.isFresh(sleepFirst,sleepFirstAtMs,sleepSecond,sleepSecondAtMs,clock()) &&
        WeeklySleepSchedule.fromReadback(sleepFirst,sleepSecond)?.days == expected.days
    private fun firstSleepMatches(plan:WeeklySleepSchedule):Boolean {
        val first=sleepFirst ?: return false
        val bits=first.enabledBits ?: return false
        return first.firstDaySundayIndex==0 && first.days == plan.days.take(4).map(WeeklySleepDay::time) &&
            plan.days.indices.all { ((bits and (0x80 shr it)) != 0) == plan.days[it].enabled }
    }
    private fun afterFirstSleepPacket(write:SleepWrite):WeeklySleepSchedule = WeeklySleepSchedule(
        listOf(write.expected.days[0]) + write.target.days.subList(1,5) + write.expected.days.subList(5,7)
    )
    private fun canContinueSleepWrite(write:SleepWrite):Boolean {
        if(!canControlFromIdle() || !SettingsFreshness.isFresh(write.baselineAt,clock()))return false
        val second=sleepSecond?.takeIf { it.firstDaySundayIndex==4 } ?: return false
        val afterFirst=afterFirstSleepPacket(write)
        val secondIsExpected=second.days == write.expected.days.drop(4).map(WeeklySleepDay::time)
        val secondIsAfterFirst=second.days == afterFirst.days.drop(4).map(WeeklySleepDay::time)
        return (firstSleepMatches(write.expected) && secondIsExpected) ||
            (firstSleepMatches(afterFirst) && (secondIsExpected || secondIsAfterFirst)) ||
            (firstSleepMatches(write.target) && secondIsExpected)
    }
    fun writeSleepSchedule(schedule:WeeklySleepSchedule,expected:WeeklySleepSchedule,callback:(OperationResult)->Unit)=
        writeSleepSchedule(schedule,expected,{true},callback)
    fun writeSleepSchedule(schedule:WeeklySleepSchedule,expected:WeeklySleepSchedule,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        if (sleepWrite!=null || !canBeginSleepWrite(expected)) {
            callback(OperationResult.Failed("fresh unchanged full sleep readback and awake idle required"));return
        }
        sleepScheduleReadback=null;sleepScheduleRefreshTask=null
        val write=SleepWrite(CoffeeCommands.sleepSchedule(schedule),generation,expected,schedule,
            minOf(sleepFirstAtMs!!,sleepSecondAtMs!!),beforeDispatch,callback)
        sleepWrite=write
        send(write.frames[0],DeviceRole.COFFEE,kind=CoffeeDeliveryKind.SCHEDULE_FIRST,beforeDispatch={beforeDispatch() && canBeginSleepWrite(expected)}) { result ->
            if (result is OperationResult.Success) {
                if (sleepWrite === write) {
                    write.secondDue=clock()+500
                }
            } else finishSleepWrite(write,result)
        }
    }
    private fun ownsSleepScheduleReadback(readback:SleepScheduleReadback):Boolean =
        sleepScheduleReadback===readback && ownsInitialization(readback.generation) &&
            address==readback.address && coffeeAuthentication===readback.authentication && state==DeviceState.READY
    /** Bounded authenticated 0x01 sync after both 0x09 packets succeed so firmware emits 0x83 0x40/0x80.
     * Never replays 0x09; waits a passive grace window first so natural readback sends no extra 0x01. */
    fun refreshSleepScheduleReadback(beforeDispatch:()->Boolean,outcome:(Int,OperationResult)->Unit) {
        val readback=sleepScheduleReadback
        if(readback==null || !ownsSleepScheduleReadback(readback) || readback.automaticStarted || clock()>=readback.deadline) {
            outcome(0,OperationResult.Failed("no eligible weekly sleep readback refresh"));return
        }
        readback.automaticStarted=true
        // Firmware 0x09 packet 2 writes 35 bytes to EEPROM (35 * 10ms = 350ms blocking delay before clearing RX).
        // Start attempt 1 at +700ms so 0x01 never collides with EEPROM write, and space attempt 2 at +4200ms (+3500ms)
        // so it never resets S+0x2AE before firmware emits both 0x83 0x40 and 0x83 0x80 on two 1Hz ticks.
        sleepScheduleRefreshTask=SleepScheduleRefreshTask(
            manual=false, deadline=readback.deadline,
            due=listOf(readback.startedAt+700, readback.startedAt+4200),
            beforeDispatch=beforeDispatch, outcome=outcome)
    }
    val sleepScheduleRecoveryBusy:Boolean get()=sleepScheduleRefreshTask?.let {it.manual && clock()<it.deadline}==true
    val canRefreshUnknownSleepSchedule:Boolean get()=sleepScheduleReadback?.let {
        ownsSleepScheduleReadback(it) && !sleepScheduleRecoveryBusy && canControlFromIdle() && sleepWrite==null
    }==true
    /** One bounded authenticated 0x01 sync to check machine sleep schedule after UNKNOWN; never replays 0x09. */
    fun refreshUnknownSleepSchedule(beforeDispatch:()->Boolean,outcome:(Int,OperationResult)->Unit) {
        if(!canRefreshUnknownSleepSchedule || !beforeDispatch()) {
            outcome(0,OperationResult.Failed("no eligible weekly sleep readback recovery"));return
        }
        val now=clock()
        sleepScheduleRefreshTask=SleepScheduleRefreshTask(
            manual=true, deadline=now+10_000, due=listOf(now+250),
            beforeDispatch=beforeDispatch, outcome=outcome)
    }
    private fun tickSleepScheduleRefresh() {
        val task=sleepScheduleRefreshTask ?: return
        val readback=sleepScheduleReadback ?: run {sleepScheduleRefreshTask=null;return}
        if(!ownsSleepScheduleReadback(readback) || !task.beforeDispatch() || (!task.manual && readback.automaticCancelled)) {
            if(!task.manual)readback.automaticCancelled=true
            sleepScheduleRefreshTask=null;return
        }
        if(clock()>=task.deadline) {
            sleepScheduleRefreshTask=null
            task.outcome(0,OperationResult.Unknown("weekly sleep readback refresh deadline"));return
        }
        if(task.inFlight || task.next>=task.due.size || clock()<maxOf(task.due[task.next],task.lastDispatchAt?.plus(3500) ?: 0) ||
            task.waitAfterIdle?.let {idleSerial<=it}==true)return
        if(!canControlFromIdle() || sleepWrite!=null) {
            task.waitAfterIdle=idleSerial;return
        }
        task.waitAfterIdle=null;task.inFlight=true
        var dispatched=false
        var attempt=0
        send(readback.authentication.encodeAt(wallClock()),DeviceRole.COFFEE,kind=CoffeeDeliveryKind.SETTINGS_REFRESH,beforeDispatch={
            val allowed=sleepScheduleRefreshTask===task && ownsSleepScheduleReadback(readback) && clock()<task.deadline &&
                task.beforeDispatch() && sleepWrite==null && canControlFromIdle()
            if(allowed) {
                dispatched=true;attempt=++task.next;task.lastDispatchAt=clock()
            }
            allowed
        }) {result->
            task.inFlight=false
            task.outcome(attempt,result)
            if(sleepScheduleRefreshTask===task && !dispatched)task.waitAfterIdle=idleSerial
        }
    }
    fun enterSleep(callback:(OperationResult)->Unit)=enterSleep({true},callback)
    fun enterSleep(beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        if (sleepWrite != null) callback(OperationResult.Failed("weekly sleep write active"))
        else sendFromIdle(CoffeeCommands.sleepNow(),beforeDispatch,callback)
    }
    private fun canResetCupCount(expectedCount:Int):Boolean =
        expectedCount in 1..65535 && canControlWithFreshSettings() &&
            lastSettings?.cupCount == expectedCount && lastIdle?.cupCount == expectedCount
    fun resetCupCount(expectedCount:Int,callback:(OperationResult)->Unit)=resetCupCount(expectedCount,{true},callback)
    fun resetCupCount(expectedCount:Int,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        cupResetRefresh=null
        if (sleepWrite != null) callback(OperationResult.Failed("weekly sleep write active"))
        else if (!canResetCupCount(expectedCount))
            callback(OperationResult.Failed("fresh matching settings and idle cup count required"))
        else {
            val expectedGeneration=generation
            val expectedAddress=address
            val authentication=coffeeAuthentication
            send(CoffeeCommands.resetCupCount(),DeviceRole.COFFEE,kind=CoffeeDeliveryKind.CUP_RESET,
                beforeDispatch={beforeDispatch() && canResetCupCount(expectedCount)}) { result ->
                if (result is OperationResult.Success && ownsInitialization(expectedGeneration) &&
                    address == expectedAddress && expectedAddress != null && state == DeviceState.READY &&
                    authentication != null && coffeeAuthentication === authentication) {
                    cupResetRefresh = CupResetRefresh(expectedGeneration, expectedAddress, authentication, clock() + 12000)
                }
                callback(result)
            }
        }
    }

    /** One authenticated time synchronization after successful 0x0A transport only.
     * Its 0x83 notification refreshes SETTINGS so firmwares that do not push 0x83 after 0x0A
     * can satisfy paired readback confirmation without retrying 0x0A. */
    fun refreshCupResetSettings(beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        val refresh=cupResetRefresh
        fun eligible():Boolean = refresh!=null && stopAdmissionGeneration!=generation &&
            !staleSettingsRefreshBusy && ownsCupResetRefresh(refresh)
        if(refresh==null || !eligible()) {
            cupResetRefresh=null
            done(OperationResult.Failed("no eligible cup reset settings refresh"));return
        }
        if(queue.inFlight) {
            done(OperationResult.Failed("cup reset settings refresh deferred while queue busy"));return
        }
        cupResetRefresh=null // consumed once submitted; never retry/reconnect
        send(refresh.authentication.encodeAt(wallClock()),DeviceRole.COFFEE,kind=CoffeeDeliveryKind.SETTINGS_REFRESH,beforeDispatch={
            eligible() && beforeDispatch() && eligible()
        },callback=done)
    }
    fun setBrewWait(targetC:Int,beforeDispatch:()->Boolean,callback:(OperationResult)->Unit) {
        if (sleepWrite != null) callback(OperationResult.Failed("weekly sleep write active"))
        else if (targetC==0) {
            if (!canCancelBrewWait()) callback(OperationResult.Failed("fresh awake idle telemetry required for preheat cancel"))
            else send(CoffeeCommands.brewWait(0),DeviceRole.COFFEE,kind=CoffeeDeliveryKind.PREHEAT_CANCEL,
                beforeDispatch={beforeDispatch() && canCancelBrewWait()},callback=callback)
        }
        else if (!canStartPreheat())
            callback(OperationResult.Failed("fresh awake idle and studio settings required for preheat"))
        else send(CoffeeCommands.brewWait(targetC),DeviceRole.COFFEE,kind=CoffeeDeliveryKind.PREHEAT,
            beforeDispatch={beforeDispatch() && canStartPreheat()},callback=callback)
    }
    fun disconnect() {
        connectionRequest++
        boilerRebind=null
        endConnection(DeviceState.DISCONNECTED,"user disconnect","coffee disconnected")
    }
    private fun endConnection(terminal:DeviceState,reason:String,sleepReason:String=reason) {
        val expected=generation
        // Display-only classification must be visible to observers of the new state and must not
        // survive into READY/DISCONNECTED. Permanent UNSUPPORTED retains scaleFailureReason for UI guidance.
        if(terminal!=DeviceState.FAILED) {
            lastFailure=null
            scaleNonGramUnit=null
        }
        if(terminal!=DeviceState.FAILED && terminal!=DeviceState.UNSUPPORTED) {
            scaleFailureReason=null
        }
        // Detach old session work before invoking any observer that may reconnect.
        boundScaleAdapter=scaleAdapter
        writeEndpoint=if(role==DeviceRole.COFFEE)KnownGatt.coffeeWrite else scaleAdapter.writeEndpoint
        notifyEndpoint=if(role==DeviceRole.COFFEE)KnownGatt.coffeeNotify else scaleAdapter.notifyEndpoint!!
        val detachedProbe=downlinkProbe;downlinkProbe=null
        val detachedRefresh=staleSettingsRefresh;staleSettingsRefresh=null
        val detachedStoredRefresh=storedRecipeRefreshTask;storedRecipeRefreshTask=null;storedRecipeRefresh=null
        val detachedSleep=sleepWrite;sleepWrite=null;initBusy=false
        heartbeatDue=null;heartbeatBusy=false
        statusQueryDue=null;statusQuerySent=false;lastScaleObservationAt=null
        val detachedTare=scaleTare;scaleTare=null
        initialAuthentication=null
        initialSynchronization=null
        pendingPreserveUplinkOnSyncTimeout=false
        downlinkUnresponsive=false
        coffeeAuthenticationHandoffAt=null
        lastTelemetryCapturedAt=null
        lastScalePacketCapturedAt=null
        coffeeAuthentication=null;boilerReadback=null;boilerRefreshTask=null;boilerReconnectLimit=null;sleepScheduleReadback=null;sleepScheduleRefreshTask=null;cupResetRefresh=null
        activeAddress=null;lastIdle=null;lastIdleAtMs=null;lastSettingsAtMs=null;lastSettings=null;clearSleepReadback()
        try { setState(terminal) }
        finally {
            try { detachedSleep?.let { notifySleepResult(it,OperationResult.Unknown(sleepReason)) } }
            finally {
                try {detachedTare?.callback?.invoke(OperationResult.Unknown("scale disconnected before tare acknowledgement"))}
                finally {
                    try {detachedProbe?.done?.invoke(OperationResult.Failed("downlink probe connection changed"))}
                    finally {
                        try {detachedRefresh?.done?.invoke(OperationResult.Failed("settings refresh connection changed"))}
                        finally {
                            try {detachedStoredRefresh?.done?.invoke(OperationResult.Failed("stored recipe settings refresh connection changed"))}
                            finally { if(generation==expected)queue.disconnect(reason) }
                        }
                    }
                }
            }
        }
    }
    private fun classifyFailure(reason:String):CoffeeSessionFailure = when {
        reason==PROTOCOL_TIMEOUT_REASON -> CoffeeSessionFailure.PROTOCOL_TIMEOUT
        role==DeviceRole.COFFEE && state==DeviceState.CONNECTING -> CoffeeSessionFailure.CONNECT
        role==DeviceRole.COFFEE && state==DeviceState.INITIALIZING -> CoffeeSessionFailure.AUTH
        else -> CoffeeSessionFailure.OTHER   // service discovery/subscribe/queue timeout; scale sessions are unread
    }
    private fun rejectUnsupported(reason:String){
        connectionRequest++
        lastFailure=null
        if(role==DeviceRole.BOOKOO)scaleFailureReason=reason
        endConnection(DeviceState.UNSUPPORTED,reason)
        diagnostic(reason)
    }
    private fun fail(reason:String){
        connectionRequest++
        lastFailure=classifyFailure(reason)
        if(role==DeviceRole.BOOKOO)scaleFailureReason=reason
        endConnection(DeviceState.FAILED,reason)
        diagnostic(reason)
    }
}
