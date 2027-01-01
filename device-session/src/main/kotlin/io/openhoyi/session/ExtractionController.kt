package io.openhoyi.session

import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.StartParameters
import io.openhoyi.protocol.CoffeeCommands
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry

interface CoffeeControl {
    val ready:Boolean
    fun prepareStart(parameters:StartParameters):Boolean
    fun prepareStart(parameters:StartParameters,allowThermalLeadStart:Boolean):Boolean = prepareStart(parameters)
    fun prepareStart(parameters:StartParameters,allowThermalLeadStart:Boolean,allowTareIdleJitter:Boolean):Boolean =
        prepareStart(parameters,allowThermalLeadStart)
    fun startConditionsValid(parameters:StartParameters):Boolean
    fun start(parameters:StartParameters,done:(OperationResult)->Unit)=start(parameters,{true},done)
    /** Asynchronous implementations must evaluate this predicate at actual transport dispatch. */
    fun start(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit)
    fun hotSwitch(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        done(OperationResult.Failed("hot-switch unsupported"))
    }
    fun stop(done:(OperationResult)->Unit)
}
interface ScaleControl {
    val ready:Boolean
    val startAllowed:Boolean
    fun canRetryUnknownTare(readingAtMs:Long):Boolean=false
    // Missing evidence never grants tare, target control, or automatic tare.
    val capabilities:ScaleCapabilities get()=ScaleCapabilities(weight=false)
    fun tare(beforeDispatch:()->Boolean,done:(OperationResult)->Unit)
    fun tareBestEffort(beforeDispatch:()->Boolean,done:(OperationResult)->Unit)=tare(beforeDispatch,done)
}
class CoffeeSessionControl(private val session:DeviceSession):CoffeeControl {
    init{require(session.role==DeviceRole.COFFEE)}
    private data class StopOwner(val address:String,val slot:Int,val generation:Long)
    private var stopOwner:StopOwner?=null
    private var approvedStart:CoffeeStartContext?=null
    private var observationOwner:CoffeeStartContext?=null
    val shotStartObservation get()=observationOwner?.let(session::shotStartObservation)
    var startAddress:String?=null;private set
    override fun prepareStart(parameters:StartParameters):Boolean = prepareStart(parameters, false, false)
    override fun prepareStart(parameters:StartParameters,allowThermalLeadStart:Boolean):Boolean =
        prepareStart(parameters, allowThermalLeadStart, false)
    override fun prepareStart(parameters:StartParameters,allowThermalLeadStart:Boolean,allowTareIdleJitter:Boolean):Boolean {
        approvedStart=session.captureStartContext(parameters,allowThermalLeadStart,allowTareIdleJitter)
        approvedStart?.let { startAddress=it.address; observationOwner=null }
        return approvedStart!=null
    }
    override fun startConditionsValid(parameters:StartParameters):Boolean =
        approvedStart?.let { session.startConditionsValid(parameters,it) } == true
    override val ready get()=session.state==DeviceState.READY
    override fun start(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit){
        val context=approvedStart
        approvedStart=null
        if(context==null || !session.startConditionsValid(parameters,context) || context.address==null) {
            done(OperationResult.Failed("start context not prepared or no longer valid"));return
        }
        stopOwner=StopOwner(context.address,parameters.slot,context.generation)
        observationOwner=context
        session.startExtraction(parameters,context,beforeDispatch,done)
    }
    override fun hotSwitch(parameters:StartParameters,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        val owner=stopOwner
        if(owner==null) {done(OperationResult.Failed("no submitted start owns this hot-switch"));return}
        session.hotSwitchExtraction(parameters,owner.address,owner.generation,beforeDispatch,done)
    }
    override fun stop(done:(OperationResult)->Unit) {
        val owner=stopOwner
        if(owner==null) {done(OperationResult.Failed("no submitted start owns this stop"));return}
        session.stopExtraction(owner.slot,owner.address,done)
    }
}
class ScaleSessionControl(private val session:DeviceSession,private val tareState:StandaloneTare,
    private val sampleSerial:()->Long):ScaleControl {
    override val capabilities get()=session.scaleCapabilities
    override val startAllowed get()=!tareState.unresolved
    override fun canRetryUnknownTare(readingAtMs:Long)=tareState.canRetryUnknownTare(readingAtMs)
    init{require(session.role==DeviceRole.BOOKOO)}
    override val ready get()=session.state==DeviceState.READY && capabilities.weight
    override fun tare(beforeDispatch:()->Boolean,done:(OperationResult)->Unit) =
        dispatchTare(bestEffort=false,beforeDispatch=beforeDispatch,done=done)
    override fun tareBestEffort(beforeDispatch:()->Boolean,done:(OperationResult)->Unit) =
        dispatchTare(bestEffort=true,beforeDispatch=beforeDispatch,done=done)
    private fun dispatchTare(bestEffort:Boolean,beforeDispatch:()->Boolean,done:(OperationResult)->Unit) {
        if(!ready || !capabilities.tare){done(OperationResult.Failed("scale not ready or tare unavailable"));return}
        val token=tareState.begin(bestEffort=bestEffort)
        if(token==null){done(OperationResult.Failed("tare already pending"));return}
        session.tare(beforeDispatch) { result->
            tareState.written(token,result,sampleSerial())
            done(result)
        }
    }
}
enum class ExtractionState { IDLE, STARTING, RUNNING, STOP_REQUESTED, ENDED_OBSERVED, OUTCOME_UNKNOWN }
private const val STOP_CONFIRMATION_TIMEOUT_MS=5_000L
private const val STOP_RESEND_ACTIVE_FLOW_DELAY_MS=200L
private const val STOP_RESEND_WINDOW_MS=2_000L
private const val MAX_AUTOMATIC_STOP_RESENDS=3
/** Read-only diagnostic observation when fresh active extraction telemetry persists after a stop write. */
data class StopResendEvent(val resendNumber:Int,val reason:StopReason,val elapsedSinceWriteMs:Long)
/** Caller forwards fresh decoded weights and explicit machine-state observations; no Activity timers. */
class ExtractionController(private val coffee:CoffeeControl,private val scale:ScaleControl,private val clock:()->Long,
    private val observationSerial:()->Long?,private val onStopResend:(StopResendEvent)->Unit={}) {
    constructor(coffee:CoffeeControl,scale:ScaleControl,clock:()->Long):this(coffee,scale,clock,{null})
    var state=ExtractionState.IDLE
        private set(value) {
            if (value == ExtractionState.OUTCOME_UNKNOWN) displayOutcomeWasUnknown = true
            field = value
        }
    /** Per-shot display evidence: a later idle can settle the machine, not undo uncertainty. */
    var displayOutcomeWasUnknown = false
        private set
    var stopReason:StopReason?=null;private set
    /** True only when the most recent start attempt was definitely rejected before transport submission (never on Unknown). */
    var lastStartRejectedBeforeTransport=false;private set
    private val policy=ExtractionPolicy()
    private var serial=0L
    /** Display evidence only: never a dispatch permit, compensation, or physical cup-presence proof. */
    data class DisplayTareBaseline(
        val shotSerial:Long,
        val baselineHundredthsGram:Int,
        val confirmedAtMs:Long,
        val softwareTare:Boolean = false,
    )
    val displayShotSerial:Long get()=serial
    private var confirmedDisplayBaseline:DisplayTareBaseline?=null
    private var displayStartSucceeded=false
    val displayTareBaseline:DisplayTareBaseline? get()=confirmedDisplayBaseline?.takeIf {
        displayStartSucceeded && state in setOf(ExtractionState.RUNNING,ExtractionState.STOP_REQUESTED,ExtractionState.ENDED_OBSERVED)
    }
    private fun clearDisplayBaseline(){confirmedDisplayBaseline=null;displayStartSucceeded=false}
    private var started=0L
    /** Monotonic timestamp when 0x02 start write succeeded (strictly excluding scale tare preflight). */
    var machineStartSentAtMs:Long?=null;private set
    /** True once any post-start 0x80 ExtractionTelemetry frame has been received for the current shot. */
    var observedMachineExtractionSignal:Boolean=false;private set
    private var latest:WeightReading?=null
    private var lastActiveFrame:Long?=null
    private var startNotSubmitted=false
    private var stopWrittenAt:Long?=null
    private var firstStopWrittenAt:Long?=null
    private var stopAttempt=0L
    private var automaticStopResends=0
    private var stopIdleSince:Long?=null
    private var lastStopIdleAt:Long?=null
    private fun clearStopIdleEvidence(){stopIdleSince=null;lastStopIdleAt=null}
    private var target=0
    private var requireScaleBaseline=false
    private var postStartTareSent=false
    var hotSwitchCount:Int=0;private set
    private var stitchedElapsedOffsetSeconds:Int=0
    private var lastRawMachineElapsedSeconds:Int=-1
    private var lastStitchedElapsedSeconds:Int=0
    private var awaitingHotSwitchElapsedReset:Boolean=false
    private var hotSwitchInFlight:Boolean=false
    private data class PendingStart(val parameters:StartParameters,val target:Int,val compensation:Int,val deadline:Long,val beforeDispatch:()->Boolean)
    private var pendingStart:PendingStart?=null
    private var preflightTareWrittenAt:Long?=null
    private var preflightTareWrittenSerial:Long?=null
    private var lastObservationSerial:Long?=null
    val preparingScale:Boolean get()=pendingStart!=null
    /** Admission to a new explicit weight preflight only. The machine write still requires confirmed tare. */
    fun canRetryTareForWeightStart():Boolean {
        val sample=latest ?: return false
        return scale.canRetryUnknownTare(sample.receivedAtMs) && scale.ready && scale.capabilities.supportsTargetWeight && scale.capabilities.tare &&
            ScaleReadingPolicy.isFresh(sample.hundredthsGram,sample.receivedAtMs,clock())
    }
    fun start(parameters:StartParameters,targetHundredthsGram:Int,compensationHundredthsGram:Int):Boolean =
        start(parameters,targetHundredthsGram,compensationHundredthsGram,false,{true})
    fun start(parameters:StartParameters,targetHundredthsGram:Int,compensationHundredthsGram:Int,
              beforeDispatch:()->Boolean):Boolean =
        start(parameters,targetHundredthsGram,compensationHundredthsGram,false,beforeDispatch)
    fun start(parameters:StartParameters,targetHundredthsGram:Int,compensationHundredthsGram:Int,
              suppressAutomaticTare:Boolean,beforeDispatch:()->Boolean):Boolean =
        start(parameters,targetHundredthsGram,compensationHundredthsGram,suppressAutomaticTare,false,beforeDispatch)
    fun start(parameters:StartParameters,targetHundredthsGram:Int,compensationHundredthsGram:Int,
              suppressAutomaticTare:Boolean,allowThermalLeadStart:Boolean,beforeDispatch:()->Boolean):Boolean =
        start(parameters,targetHundredthsGram,compensationHundredthsGram,suppressAutomaticTare,allowThermalLeadStart,false,beforeDispatch)
    fun start(parameters:StartParameters,targetHundredthsGram:Int,compensationHundredthsGram:Int,
              suppressAutomaticTare:Boolean,allowThermalLeadStart:Boolean,
              requirePreflightTareBaseline:Boolean,beforeDispatch:()->Boolean):Boolean {
        if(!permitted(beforeDispatch))return false
        if(state!=ExtractionState.IDLE&&state!=ExtractionState.ENDED_OBSERVED)return false
        if(runCatching { CoffeeCommands.start(parameters) }.isFailure)return false
        if(targetHundredthsGram !in 0..600_000 || compensationHundredthsGram !in -10_000..10_000 || (targetHundredthsGram>0 && compensationHundredthsGram>=targetHundredthsGram))return false
        val needsPreflightScale=targetHundredthsGram>0 || requirePreflightTareBaseline
        val now=clock();val sample=latest
        if(!coffee.ready || (!scale.startAllowed && (!needsPreflightScale || !canRetryTareForWeightStart())))return false
        if(needsPreflightScale&&(!scale.capabilities.supportsTargetWeight || !scale.capabilities.supportsAnyTare || !scale.ready||sample==null||!ScaleReadingPolicy.isFresh(sample.hundredthsGram,sample.receivedAtMs,now)))return false
        if(!coffee.prepareStart(parameters,allowThermalLeadStart,allowTareIdleJitter=needsPreflightScale))return false
        val id=++serial
        displayOutcomeWasUnknown = false
        clearDisplayBaseline()
        clearStopIdleEvidence()
        started=now;machineStartSentAtMs=null;observedMachineExtractionSignal=false;lastActiveFrame=null;startNotSubmitted=false;lastStartRejectedBeforeTransport=false;stopWrittenAt=null;firstStopWrittenAt=null;automaticStopResends=0;target=targetHundredthsGram;requireScaleBaseline=requirePreflightTareBaseline;postStartTareSent=suppressAutomaticTare;stopReason=null
        hotSwitchCount=0;stitchedElapsedOffsetSeconds=0;lastRawMachineElapsedSeconds=-1;lastStitchedElapsedSeconds=0;awaitingHotSwitchElapsedReset=false;hotSwitchInFlight=false
        state=ExtractionState.STARTING
        if(needsPreflightScale){
            val useSoftwareTare=!scale.capabilities.tare && scale.capabilities.softwareTare
            if(useSoftwareTare) {
                beginMachineStart(id,parameters,targetHundredthsGram,compensationHundredthsGram,sample!!.receivedAtMs,sample,beforeDispatch,softwareTareBaseline=true)
            } else {
                pendingStart=PendingStart(parameters,targetHundredthsGram,compensationHundredthsGram,now+5000,beforeDispatch)
                preflightTareWrittenAt=null;preflightTareWrittenSerial=null
                scale.tare({permitted(beforeDispatch) && id==serial && state==ExtractionState.STARTING && lastActiveFrame==null &&
                    pendingStart?.let { clock()<it.deadline }==true && coffee.ready &&
                    coffee.startConditionsValid(parameters)}) { result ->
                    if(id!=serial||state!=ExtractionState.STARTING||pendingStart==null)return@tare
                    if(result is OperationResult.Success) {
                        preflightTareWrittenAt=clock()
                        preflightTareWrittenSerial=observationSerial()
                    }
                    else abortPreflight(StopReason.TARE_UNCONFIRMED)
                }
            }
        }else beginMachineStart(id,parameters,targetHundredthsGram,compensationHundredthsGram,now,null,beforeDispatch)
        return true
    }
    private fun beginMachineStart(id:Long,parameters:StartParameters,target:Int,compensation:Int,
                                  atMs:Long,baseline:WeightReading?,beforeDispatch:()->Boolean,
                                  softwareTareBaseline:Boolean=false){
        if(id!=serial||state!=ExtractionState.STARTING)return
        if(!coffee.ready){abortPreflight(StopReason.SCALE_UNAVAILABLE);return}
        if(!permitted(beforeDispatch) || !coffee.startConditionsValid(parameters)) {
            abortPreflight(StopReason.START_CONDITIONS_CHANGED);return
        }
        pendingStart=null;preflightTareWrittenAt=null;preflightTareWrittenSerial=null
        policy.begin(id,target,compensation,atMs)
        baseline?.let { policy.confirmTare(id,it.hundredthsGram,it.receivedAtMs) }
        baseline?.let { confirmedDisplayBaseline=DisplayTareBaseline(id,it.hundredthsGram,it.receivedAtMs,softwareTareBaseline) }
        started=atMs
        coffee.start(parameters,{
            val sample=latest
            val needsScale=target>0 || requireScaleBaseline
            permitted(beforeDispatch) && id==serial && state==ExtractionState.STARTING && lastActiveFrame==null && coffee.ready && scale.startAllowed &&
                (!needsScale || (scale.capabilities.supportsTargetWeight && scale.capabilities.supportsAnyTare && scale.ready && sample!=null &&
                    ScaleReadingPolicy.isFresh(sample.hundredthsGram,sample.receivedAtMs,clock())))
        }){result ->
            if(id!=serial)return@start
            if(result is OperationResult.Success)displayStartSucceeded=true else clearDisplayBaseline()
            if(state==ExtractionState.STOP_REQUESTED){
                if(result is OperationResult.Cancelled)startNotSubmitted=true
                return@start
            }
            if(state!=ExtractionState.STARTING)return@start
            state=when(result){
                is OperationResult.Success->{lastStartRejectedBeforeTransport=false;machineStartSentAtMs=clock();ExtractionState.RUNNING}
                is OperationResult.Failed,is OperationResult.Cancelled->{policy.end(id);lastStartRejectedBeforeTransport=true;ExtractionState.IDLE}
                is OperationResult.Unknown->{lastStartRejectedBeforeTransport=false;ExtractionState.OUTCOME_UNKNOWN}
            }
        }
    }
    private fun permitted(predicate:()->Boolean):Boolean=runCatching(predicate).getOrDefault(false)
    private fun abortPreflight(reason:StopReason){
        if(state!=ExtractionState.STARTING)return
        clearDisplayBaseline()
        pendingStart=null;preflightTareWrittenAt=null;preflightTareWrittenSerial=null;stopReason=reason
        lastStartRejectedBeforeTransport=(reason==StopReason.START_CONDITIONS_CHANGED)
        state=ExtractionState.IDLE
    }
    /** Generic live input; offline decode evidence is never an extraction observation. */
    fun weight(observation:ScaleObservation) {
        if(!observation.eligibleForTargetWeight)return
        weight(WeightReading(observation.hundredthsGram,observation.receivedAtMs))
    }
    fun weight(reading:WeightReading) {
        val now=clock()
        if(!scale.ready||!ScaleReadingPolicy.isFresh(reading.hundredthsGram,reading.receivedAtMs,now))return
        val sampleSerial=observationSerial()
        val previousSerial=lastObservationSerial
        // A host sequence can prove arrival after the successful tare callback even when
        // both events share a millisecond. It never makes old timestamps or old sequences fresh.
        if(sampleSerial!=null) {
            if(previousSerial!=null && sampleSerial<=previousSerial)return
            lastObservationSerial=sampleSerial
        }
        val preparing=pendingStart
        val written=preflightTareWrittenAt
        val writtenSerial=preflightTareWrittenSerial
        // Host order cannot override the durable tare check, which may still be waiting on a later timestamp.
        val orderedPreflightZero=state==ExtractionState.STARTING && preparing!=null && written!=null &&
            writtenSerial!=null && sampleSerial!=null && sampleSerial>writtenSerial &&
            (reading.receivedAtMs>written || (reading.receivedAtMs==written && scale.startAllowed)) &&
            (latest==null || reading.receivedAtMs>=latest!!.receivedAtMs) &&
            ScaleReadingPolicy.isNearZero(reading.hundredthsGram)
        if(!orderedPreflightZero && latest!=null&&reading.receivedAtMs<=latest!!.receivedAtMs)return
        latest=reading
        if(state==ExtractionState.STARTING && preparing!=null && now>=preparing.deadline) {
            abortPreflight(StopReason.TARE_UNCONFIRMED);return
        }
        if(state==ExtractionState.STARTING&&preparing!=null&&written!=null&&
            (reading.receivedAtMs>written || orderedPreflightZero)&&ScaleReadingPolicy.isNearZero(reading.hundredthsGram)){
            beginMachineStart(serial,preparing.parameters,preparing.target,preparing.compensation,reading.receivedAtMs,reading,preparing.beforeDispatch)
            return
        }
        if(state!=ExtractionState.RUNNING)return
        policy.sample(serial,reading,now)?.let{requestStop(it)}
    }
    fun tick() {
        if(!coffee.ready)clearStopIdleEvidence()
        if(state !in listOf(ExtractionState.STARTING,ExtractionState.RUNNING,ExtractionState.STOP_REQUESTED))return
        val preparing=pendingStart
        if(preparing!=null){
            if(!permitted(preparing.beforeDispatch))abortPreflight(StopReason.START_CONDITIONS_CHANGED)
            else if(!coffee.ready||!scale.ready)abortPreflight(StopReason.SCALE_UNAVAILABLE)
            else if(clock()>=preparing.deadline)abortPreflight(StopReason.TARE_UNCONFIRMED)
            return
        }
        if(!coffee.ready){clearDisplayBaseline();lastStartRejectedBeforeTransport=false;state=ExtractionState.OUTCOME_UNKNOWN;return}
        if(state==ExtractionState.STOP_REQUESTED){
            stopWrittenAt?.let { if(clock()-it>=STOP_CONFIRMATION_TIMEOUT_MS){clearDisplayBaseline();state=ExtractionState.OUTCOME_UNKNOWN} }
            return
        }
        if(state!=ExtractionState.RUNNING)return
        val now=clock()
        // Flow-only profiles retain the observed legacy tare timing; weight-target and
        // scale-baseline profiles complete tare before any machine start frame is sent.
        if(target==0&&!requireScaleBaseline&&!postStartTareSent&&scale.capabilities.tare&&scale.capabilities.automaticTare&&scale.ready&&now-started>=1500){
            postStartTareSent=true
            val tareShot=serial
            scale.tare({tareShot==serial && state==ExtractionState.RUNNING && coffee.ready}) { }
        }
        if((target>0||requireScaleBaseline)&&!scale.ready){requestStop(StopReason.SCALE_UNAVAILABLE);return}
        policy.checkHealth(serial,now)?.let{requestStop(it)}
    }
    fun manualStop(){
        hotSwitchInFlight=false
        if(pendingStart!=null){abortPreflight(StopReason.MANUAL);return}
        if(state==ExtractionState.OUTCOME_UNKNOWN&&coffee.ready)requestStop(StopReason.MANUAL,true)
        else if(state==ExtractionState.RUNNING||state==ExtractionState.STARTING)policy.manualStop(serial)?.let{requestStop(it)}
    }
    /** Explicit stop requested by an external orchestrator (e.g. advanced hot-switch engine reaching final stage). */
    fun stopWithReason(reason:StopReason) {
        hotSwitchInFlight=false
        if(pendingStart!=null){abortPreflight(reason);return}
        if(state==ExtractionState.RUNNING||state==ExtractionState.STARTING)requestStop(reason)
    }
    /**
     * Dispatches a mid-extraction 20-byte `0x02` hot-switch while [ExtractionState.RUNNING].
     * Preserves monotonic elapsed seconds across firmware timer resets and never retries on [OperationResult.Unknown].
     */
    fun hotSwitch(
        parameters:StartParameters,
        beforeDispatch:()->Boolean={true},
        done:(OperationResult)->Unit={},
    ):Boolean {
        if(state!=ExtractionState.RUNNING || !coffee.ready || hotSwitchInFlight)return false
        if(!io.openhoyi.protocol.HotSwitchFramePolicy.permits(parameters))return false
        if(!permitted(beforeDispatch))return false
        val id=serial
        hotSwitchInFlight=true
        coffee.hotSwitch(parameters,{
            id==serial && state==ExtractionState.RUNNING && coffee.ready && permitted(beforeDispatch)
        }) { result ->
            if(id!=serial) { done(result); return@hotSwitch }
            hotSwitchInFlight=false
            when(result) {
                is OperationResult.Success -> {
                    hotSwitchCount++
                    stitchedElapsedOffsetSeconds=maxOf(stitchedElapsedOffsetSeconds,lastStitchedElapsedSeconds)
                    awaitingHotSwitchElapsedReset=true
                }
                is OperationResult.Unknown -> {
                    if(state==ExtractionState.RUNNING) {
                        clearDisplayBaseline()
                        state=ExtractionState.OUTCOME_UNKNOWN
                    }
                }
                is OperationResult.Failed, is OperationResult.Cancelled -> Unit
            }
            done(result)
        }
        return true
    }
    private fun requestStop(reason:StopReason,explicitRetry:Boolean=false){
        if(state==ExtractionState.STOP_REQUESTED||(state==ExtractionState.OUTCOME_UNKNOWN&&!explicitRetry))return
        dispatchStop(reason,automaticResend=false)
    }
    private fun dispatchStop(reason:StopReason,automaticResend:Boolean){
        clearStopIdleEvidence()
        stopReason=reason;stopWrittenAt=null
        if(!automaticResend){firstStopWrittenAt=null;automaticStopResends=0}
        state=ExtractionState.STOP_REQUESTED
        val id=serial
        val attempt=++stopAttempt
        coffee.stop { result->
            if(id==serial&&attempt==stopAttempt&&state==ExtractionState.STOP_REQUESTED){
                if(result is OperationResult.Success){
                    clearStopIdleEvidence()
                    val completedAt=clock()
                    if(firstStopWrittenAt==null)firstStopWrittenAt=completedAt
                    stopWrittenAt=completedAt
                }
                else {clearDisplayBaseline();state=ExtractionState.OUTCOME_UNKNOWN}
            }
        }
    }
    private fun maybeResendStopOnActiveFlow(frame:ExtractionTelemetry,receivedAtMs:Long,previousActive:Long?){
        if(state!=ExtractionState.STOP_REQUESTED||!coffee.ready)return
        if(!frame.valveOpen)return
        if(previousActive!=null&&receivedAtMs<=previousActive)return
        val writtenAt=stopWrittenAt ?: return
        val firstWrittenAt=firstStopWrittenAt ?: return
        if(automaticStopResends>=MAX_AUTOMATIC_STOP_RESENDS)return
        val now=clock()
        if(now<writtenAt||now<firstWrittenAt||
            now-writtenAt>=STOP_CONFIRMATION_TIMEOUT_MS||now-firstWrittenAt>=STOP_RESEND_WINDOW_MS)return
        val elapsedSinceWriteMs=receivedAtMs-writtenAt
        if(elapsedSinceWriteMs<STOP_RESEND_ACTIVE_FLOW_DELAY_MS)return
        val reason=stopReason ?: return
        val resendNumber=automaticStopResends+1
        val id=serial
        val attempt=stopAttempt
        runCatching { onStopResend(StopResendEvent(resendNumber,reason,elapsedSinceWriteMs)) }
        if(id!=serial||attempt!=stopAttempt||state!=ExtractionState.STOP_REQUESTED||!coffee.ready||
            stopWrittenAt!=writtenAt||firstStopWrittenAt!=firstWrittenAt||
            automaticStopResends!=resendNumber-1||stopReason!=reason)return
        automaticStopResends=resendNumber
        dispatchStop(reason,automaticResend=true)
    }
    private fun observeManualStopIdle(receivedAtMs:Long):Boolean {
        val written=stopWrittenAt ?: return false
        if(state !in listOf(ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN) ||
            stopReason!=StopReason.MANUAL || receivedAtMs<=written) return false
        val previous=lastStopIdleAt
        if(previous!=null && receivedAtMs<=previous)return false
        if(previous==null || receivedAtMs-previous>1500)stopIdleSince=receivedAtMs
        lastStopIdleAt=receivedAtMs
        return receivedAtMs-(stopIdleSince ?: receivedAtMs)>2800
    }
    /** Timestamp qualification shared with display evidence; this cannot authorize control. */
    fun acceptsDisplayFrameTime(receivedAtMs: Long): Boolean {
        val now = clock()
        return receivedAtMs >= started && receivedAtMs <= now && now - receivedAtMs <= 1500
    }

    fun machineFrame(frame:HoyiMessage,receivedAtMs:Long) {
        if(!coffee.ready){clearStopIdleEvidence();return}
        if(!acceptsDisplayFrameTime(receivedAtMs))return
        if(frame is ExtractionTelemetry){
            observedMachineExtractionSignal=true
            clearStopIdleEvidence()
            val rawElapsed=frame.elapsedSeconds
            if(hotSwitchCount>0) {
                if(awaitingHotSwitchElapsedReset && (rawElapsed==0 || rawElapsed<lastRawMachineElapsedSeconds)) {
                    awaitingHotSwitchElapsedReset=false
                } else if(!awaitingHotSwitchElapsedReset && lastRawMachineElapsedSeconds>=0 && rawElapsed+1<lastRawMachineElapsedSeconds) {
                    stitchedElapsedOffsetSeconds=maxOf(stitchedElapsedOffsetSeconds,lastStitchedElapsedSeconds)
                }
            }
            val stitchedElapsed=if(hotSwitchCount>0 && !awaitingHotSwitchElapsedReset) {
                maxOf(lastStitchedElapsedSeconds, stitchedElapsedOffsetSeconds + rawElapsed)
            } else {
                maxOf(lastStitchedElapsedSeconds, rawElapsed)
            }
            lastRawMachineElapsedSeconds=rawElapsed
            lastStitchedElapsedSeconds=stitchedElapsed
            policy.observeMachineElapsed(serial,stitchedElapsed,receivedAtMs)
            val previousActive=lastActiveFrame
            // Freshness alone does not establish ordering: delayed activity must not
            // move the idle-completion boundary earlier than newer observed activity.
            if(frame.valveOpen)lastActiveFrame=maxOf(previousActive ?: receivedAtMs,receivedAtMs)
            maybeResendStopOnActiveFlow(frame,receivedAtMs,previousActive)
        }
        val active=lastActiveFrame
        val stoppedUnsentStart=active==null&&startNotSubmitted&&stopWrittenAt?.let{receivedAtMs>it}==true
        val recoveredManualStop=frame is IdleTelemetry && active==null && !startNotSubmitted &&
            observeManualStopIdle(receivedAtMs)
        if(frame is IdleTelemetry && ((active!=null && receivedAtMs-active>2800)||stoppedUnsentStart||recoveredManualStop))machineIdle()
    }
    /** Only for a host with independent, fresh machine-idle evidence; never silence/timeout. */
    fun machineIdle(){
        if(state in listOf(ExtractionState.RUNNING,ExtractionState.STOP_REQUESTED,ExtractionState.OUTCOME_UNKNOWN)){
            clearStopIdleEvidence()
            firstStopWrittenAt=null;automaticStopResends=0
            lastStartRejectedBeforeTransport=false
            machineStartSentAtMs=null;observedMachineExtractionSignal=false
            policy.end(serial);state=ExtractionState.ENDED_OBSERVED
        }
    }
    fun scaleDisconnected(){
        clearDisplayBaseline()
        latest=null
        if(pendingStart!=null)abortPreflight(StopReason.SCALE_UNAVAILABLE)
        else if(target>0&&state==ExtractionState.RUNNING)requestStop(StopReason.SCALE_UNAVAILABLE)
    }
}
