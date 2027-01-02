package io.openhoyi.mobile

import io.openhoyi.session.ShotDispatchPermit
import io.openhoyi.session.ShotRecoveryState
import io.openhoyi.session.MachineRecoveryActivity
import io.openhoyi.session.MachineRecoveryWarningPolicy
import io.openhoyi.session.MachineWriteWatchdog
import io.openhoyi.session.MachineWriteDisconnection
import io.openhoyi.session.MachineWriteDispatchPermit
import io.openhoyi.session.MachineWriteResult
import io.openhoyi.session.MachineWriteRegistration
import io.openhoyi.session.MachineWriteAcknowledgement
import io.openhoyi.session.MachineWriteAutoClearPolicy
import io.openhoyi.session.MachineWriteRecoveryState
import io.openhoyi.session.ManualRecoverySettingsEvidence

import io.openhoyi.session.BrewWriteDispatchPermit
import io.openhoyi.session.BrewPreparationWatchdog
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.PassiveScaleTareController
import io.openhoyi.session.PassiveShotDetector
import io.openhoyi.session.RightLeverAutoController
import io.openhoyi.session.WeightReading
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.CupResetTracker
import io.openhoyi.session.OrdinaryWriteReadback
import io.openhoyi.session.CupResetReadback
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.SleepScheduleWriteTracker
import io.openhoyi.session.StandaloneTare
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import android.util.Log
import io.openhoyi.bluetooth.DiscoveredDevice
import io.openhoyi.bluetooth.NativeDeviceHub
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.Settings
import io.openhoyi.protocol.SleepPart
import io.openhoyi.protocol.WeeklySleepSchedule
import io.openhoyi.session.CoffeeFirmware
import io.openhoyi.session.CustomCurveFirmwarePolicy
import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.session.CoffeeAuthentication
import io.openhoyi.session.CoffeeDownlinkAction
import io.openhoyi.session.CoffeeDownlinkProbeOutcome
import io.openhoyi.session.CoffeeDownlinkRecovery
import io.openhoyi.session.CoffeeDownlinkSnapshot
import io.openhoyi.session.CoffeeReadbackEvidence
import io.openhoyi.session.CoffeeReadbackSource
import io.openhoyi.session.PassiveCoffeeReadback
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.session.SettingsReadbackPolicy
import io.openhoyi.session.SplitMachineWriteJournal
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.ShotStartObservation
import io.openhoyi.session.GattOperation
import io.openhoyi.session.KnownGatt
import io.openhoyi.session.CharacteristicInfo
import io.openhoyi.session.OperationResult
import io.openhoyi.session.TelemetryFreshness
import io.openhoyi.session.SettingsFreshness
import io.openhoyi.session.BrewSettingsEvidence
import io.openhoyi.session.ScaleReadingPolicy
import io.openhoyi.session.SleepScheduleFreshness
import io.openhoyi.trace.TraceStore
import java.time.LocalDateTime

enum class NearbyScanPhase { IDLE, COMPLETE, FAILED }

data class MobileSnapshot(
    val coffeeState: DeviceState = DeviceState.DISCONNECTED,
    val scaleState: DeviceState = DeviceState.DISCONNECTED,
    val coffee: HoyiMessage? = null,
    val coffeeAt: Long? = null,
    val alarmBits: Int? = null,
    val alarmAt: Long? = null,
    val settings: Settings? = null,
    val settingsAt: Long? = null,
    val sleepFirst: SleepPart? = null,
    val sleepSecond: SleepPart? = null,
    val sleepFirstAt: Long? = null,
    val sleepSecondAt: Long? = null,
    val scaleObservation: ScaleObservation? = null,
    val scaleCapabilities: ScaleCapabilities? = null,
    val candidates: List<DiscoveredDevice> = emptyList(),
    val scanning: Boolean = false,
    val nearbyScanPhase: NearbyScanPhase = NearbyScanPhase.IDLE,
    val nearbyScanGeneration: Long = 0L,
    val nearbyScanOwner: Any? = null,
    val nearbyScanFailure: SnapshotMessage? = null,
    val message: SnapshotMessage? = null,
    /** Display-only reason for the last coffee FAILED state; never a control permit. */
    val coffeeFailure: CoffeeSessionFailure? = null,
    /** Display-only non-gram unit reported by a scale (e.g. "oz"); never a control permit. */
    val scaleNonGramUnit: String? = null,
) {
    /** Null means no event yet; an explicit empty event must not be replaced. */
    fun messageForDisplay(text: (Int, Array<out Any?>) -> String): String =
        message?.render(text) ?: text(R.string.device_initial_message, emptyArray())
}

/** Product-app BLE owner. Screens observe snapshots; explicit controls remain gated in this service. */
class MobileService private constructor(detachedCore:Boolean) : Service() {
    constructor() : this(false)
    // Resource reads follow the process language authority without restarting this service or BLE.
    override fun getResources(): android.content.res.Resources =
        (application as? MobileApplication)?.resources ?: super.getResources()

    private val notificationDisplay by lazy { MobileNotificationDisplay(this) }
    private val studioStartGate by lazy { StudioStartGate(this) }
    private val brewWaitCancelGate by lazy { BrewWaitCancelGate(this) }
    private val shotRecoveryClearGate by lazy { ShotRecoveryClearGate(this) }
    private val shotGate by lazy { ShotGate(this) }
    private val settingsPresentation by lazy { MachineSettingsPresentation(this) }
    inner class LocalBinder : Binder() { val service: MobileService get() = this@MobileService }
    private val binder = LocalBinder()
    private lateinit var logs: TraceStore
    private var fixtureClock:DetachedCoreClock?=null
    private var fixtureLeverRecipes:MachineLeverRecipeStore?=null
    private var fixtureCurveLibrary:CurveLibrary?=null
    private var fixtureCurveId:String?=null
    private var fixtureShotEffects:DetachedShotEffects?=null
    private fun controlledCurveLibrary():CurveLibrary =
        fixtureCurveLibrary ?: (application as MobileApplication).curves
    private fun elapsedNow()=fixtureClock?.now ?: MobileMonotonicClock.elapsedRealtime()
    private fun scheduleDelay(delay:Long,action:()->Unit) {
        val fixture=fixtureClock
        if(fixture!=null) fixture.schedule(delay,action) else handler.postDelayed(action,delay)
    }
    private var history: ShotHistory? = null
    private val series = ShotSeries()
    private var dispatchingCurveId: String? = null
    private val brewFeedback = BrewFeedbackTracker()
    private val feedbackDelivery = BrewFeedbackDelivery()
    private var feedbackShotId: String? = null
    private var feedbackAppShot = true
    internal var brewFeedbackResult: BrewFeedbackResult? = null
        private set
    private var brewFeedbackHistoryId: String? = null
    internal var lastBeanSettlementReport: BeanPreparation.SettlementReport? = null
        private set
    internal fun brewFeedbackHistoryIdFor(result: BrewFeedbackResult): String? =
        brewFeedbackHistoryId?.takeIf { brewFeedbackResult?.shotId == result.shotId }
    private val passiveShot = PassiveShotDetector()
    private val waterTankMeter by lazy {
        WaterTankMeter((application as MobileApplication).waterTankStore) { addr, raw, prev, dt ->
            logs.record("water_tank.spike_rejected", mapOf(
                "ownerId" to ownerId,
                "address" to addr,
                "rawTenths" to raw.toString(),
                "prevTenths" to prev.toString(),
                "dtMs" to dt.toString(),
            ))
        }
    }
    internal val waterTankAddress: String?
        get() = if (mock != null) mockNearbyCoffee
        else hub?.coffeeAddress
            ?: recentReadyCoffeeAddress
            ?: (application as? MobileApplication)?.waterTankStore?.lastActiveMachineAddress()

    internal fun waterTankDisplayState(nowElapsedMs: Long = elapsedNow()): WaterTankDisplayState? {
        val app = application as? MobileApplication ?: return null
        val addr = waterTankAddress ?: return null
        val record = app.waterTankStore.recordFor(addr)
        val connected = snapshot.coffeeState == DeviceState.READY &&
            (mock != null || hub?.coffeeAddress.equals(addr, ignoreCase = true))
        val liveSettings = snapshot.settings.takeIf { connected }
        return WaterTankPolicy.projectDisplay(
            record = record,
            connected = connected,
            liveSettings = liveSettings,
            activeC11 = waterTankMeter.activeC11,
            activeC16 = waterTankMeter.activeC16,
            undo = app.waterTankStore.activeUndoFor(addr),
            nowElapsedMs = nowElapsedMs,
        )
    }

    private fun observeMockWaterTank(nowElapsedMs: Long) {
        if (fixtureShotEffects != null || mock == null) return
        val hsActive = hotSwitchController?.active == true
        snapshot.settings?.let { s ->
            waterTankMeter.observeRawFrame(
                address = mockNearbyCoffee,
                generation = 1L,
                frame = s,
                nowElapsedMs = nowElapsedMs,
                deferToHotSwitch = false,
            )
        }
        snapshot.coffee?.let { frame ->
            waterTankMeter.observeRawFrame(
                address = mockNearbyCoffee,
                generation = 1L,
                frame = frame,
                nowElapsedMs = nowElapsedMs,
                deferToHotSwitch = hsActive && frame is ExtractionTelemetry,
            )
        }
    }
    private val passiveScaleTare = PassiveScaleTareController()
    private val rightLeverAuto = RightLeverAutoController()
    private var passiveCurveId: String = ShotHistory.MANUAL_CURVE_ID
    private var passiveSlot: Int = 6
    private var rightLeverAutoSnapshot: MachineLeverRecipeStore.Snapshot? = null
    private var rightLeverAutoStopInFlight: Boolean = false
    private var rightLeverAutoStopUnknown: Boolean = false
    private var passiveOpeningWeight: ExtractionScaleReadout.OpeningWeight? = null
    private var passiveHistoryId: String? = null
    /** A started passive observation only owns history/series/navigation after it is committed. */
    private var passiveCommitted = false
    private var fixtureManualPresentation:ManualShotPresentationGate?=null
    private val manualPresentation get() = fixtureManualPresentation ?: (application as MobileApplication).manualShotPresentation
    private var recentReadyCoffeeAddress: String? = null
    private var initialKnownCoffeeChecked=false
    private var passiveMayClearRecovery = false
    private var passiveRecoveryOwner:ShotRecoveryState.Ownership?=null
    /** True when this passive round wrote the durable shot-recovery guard (not a pre-existing one). */
    private var passiveArmedRecovery = false
    /** Wall-clock start backfilled from the first passive frame, used when the cup is committed. */
    private var passiveStartedWallMs = 0L
    /** True when this passive round failed to arm its guard and therefore set its own warning. */
    private var passiveArmFailed = false
    /** Warning shown before this round armed, restored only when the uncommitted round is dropped. */
    private var passiveSafetyBeforeArm: Int? = null
    private data class AppRecoveryOwner(val hub:NativeDeviceHub,val address:String,val shot:ShotRecoveryState.Ownership,
        val machine:MachineWriteRecoveryState.Ownership?,val coffeeGeneration:Long)
    private var appRecoveryOwner:AppRecoveryOwner?=null
    val manualShotActive: Boolean get() = passiveShot.active
    val rightLeverAutoActive: Boolean get() = passiveShot.active && passiveShot.kind == PassiveShotDetector.Kind.RIGHT_LEVER_AUTO
    val rightLeverAutoStopBusy: Boolean get() = rightLeverAutoStopInFlight
    val rightLeverAutoRecipeName: String? get() = rightLeverAutoSnapshot?.name
    val rightLeverAutoTargetHundredthsGram: Int get() = rightLeverAuto.targetHundredthsGram
    val rightLeverAutoMismatch: RightLeverAutoController.MismatchReason?
        get() = if (rightLeverAutoActive) rightLeverAuto.mismatch else null
    val rightLeverAutoShotId: String?
        get() = if (rightLeverAutoActive) rightLeverAuto.shotId else null
    val rightLeverAutoStatusMessage: String? get() {
        if (!rightLeverAutoActive) return null
        val hasConfiguredTarget = (rightLeverAutoSnapshot?.targetHundredthsGram ?: 0) > 0
        return when {
            rightLeverAuto.mismatch != null -> getString(R.string.lever_auto_status_mismatch)
            !hasConfiguredTarget -> getString(R.string.lever_auto_status_no_target)
            rightLeverAuto.scaleDisarmed || snapshot.scaleState != DeviceState.READY ||
                hub?.scaleCapabilities?.supportsTargetWeight != true -> getString(R.string.lever_auto_status_no_scale)
            else -> getString(R.string.lever_auto_status_armed)
        }
    }
    /** Display-only projection for the task shell; gates remain with the connection owners. */
    val automaticScaleWaiting: Boolean get() = hub?.automaticScaleWaiting == true
    private val shotRecovery by lazy { ShotRecoveryState(RecoveryPreferenceStorage.shot(this)) }
    private val restartShotWarning: String get() = getString(R.string.machine_recovery_shot_restart)
    private var machineOperations:CanonicalMachineOperationBroker?=null
    private val machineWriterFence=MachineServiceWriterFence()
    private val machineWriteRecovery by lazy {
        MachineWriteRecoveryState(machineOperations?.legacyStorage ?: RecoveryPreferenceStorage.machine(this))
    }
    private fun holdsMachineWriter():Boolean =
        !opaqueV2RecoveryFence &&
            (if(BuildConfig.BLE_V2_DELIVERY || fixtureClock!=null) machineOperations?.legacyMayDispatch==true else true)
    private var splitAdmissionEnabled=BuildConfig.BLE_V2_SPLIT_ADMISSION
    private class SplitPending(val send:CanonicalMachineOperationBroker.Send,
        val binding:CanonicalMachineOperationBroker.Binding,val trackerToken:Long) {
        var passiveCut:PassiveCoffeeReadback?=null
        var settingCut:CoffeeReadbackEvidence.Setting?=null
        var unknownAfter:Long?=null
    }
    private var splitWeek:SplitPending?=null
    private var splitBoiler:SplitPending?=null
    private var restoredSplitAfter:Long?=null
    private var unclassifiedSplitMarkerAtStartup=false
    private fun markSplitUnknown(item:SplitPending) {
        if(machineOperations?.markUnknown(item.send)==true && item.unknownAfter==null)
            item.unknownAfter=elapsedNow()
    }
    private fun splitBinding():CanonicalMachineOperationBroker.Binding? {
        val current=hub ?: return null
        return current.coffeeReadbackCursor?.source?.let { CanonicalMachineOperationBroker.Binding(current,it) }
    }
    private val opaqueV2RecoveryFence:Boolean get()=splitAdmissionEnabled && machineOperations?.splitOwned!=true &&
        (unclassifiedSplitMarkerAtStartup || machineWriteRecovery.kind==MachineWriteRecoveryState.Kind.UNKNOWN)
    private val machineWriteSafetyResource: Int? get() =
        if(machineOperations?.splitStorageFailed==true) R.string.service_v2_split_storage_failed
        else if(machineOperations?.restoredAndResolved==true) R.string.service_v2_split_restart_required
        else if(machineOperations?.splitRecoveryBlocked==true || opaqueV2RecoveryFence) R.string.service_v2_split_recovery_blocked
        else if(machineOperations?.splitOwned==true) R.string.service_v2_split_pending
        else MachineRecoveryText.resource(
            machineWriteRecovery.kind,
            brewPreparation.state,
            brewWaitConsumedByActiveShot,
        )
    val machineWriteSafetyMessage: String? get() = machineWriteSafetyResource?.let { getString(it) }
    private val machineAttentionResource: Int? get() = SafetyNotificationPresentation.machineAttention(
        machineWriteSafetyResource, ongoingMachineWrite,
        restoredSplitAfter != null || splitWeek?.unknownAfter != null || splitBoiler?.unknownAfter != null)
    internal val machineAttentionMessage: String? get() = machineAttentionResource?.let { getString(it) }
    private val shotRecoveryAttentionResource: Int? get() {
        val appOwner = appRecoveryOwner?.takeIf {
            hub === it.hub && it.hub.coffeeGeneration == it.coffeeGeneration &&
                it.hub.coffeeAddress?.equals(it.address, ignoreCase = true) == true
        }?.shot
        return ShotSafetyAlert.recoveryResource(shotRecovery, shotState, snapshot.coffeeState,
            appOwner, passiveRecoveryOwner, newManualRecord = manualShotActive && passiveArmedRecovery)
    }
    internal val machineControlAttentionMessage: String? get() =
        SafetyNotificationPresentation.leverAttention(leverStore, leverInFlight)?.let { getString(it) }
            ?: shotRecoveryAttentionResource?.let { getString(it) } ?: machineAttentionMessage
    private val ongoingMachineWrite: Boolean get() = when (machineWriteRecovery.kind) {
        MachineWriteRecoveryState.Kind.SETTING -> ongoingSettingsWrite
        MachineWriteRecoveryState.Kind.CUP_RESET -> cupResetBusy && machineWriteRecovery.owns(cupRecoveryOwner)
        MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> scheduleBusy && machineWriteRecovery.owns(scheduleRecoveryOwner)
        MachineWriteRecoveryState.Kind.SLEEP_NOW -> MachineRecoveryActivity.isBusy(sleepNow.state) &&
            machineWriteRecovery.owns(sleepRecoveryOwner)
        MachineWriteRecoveryState.Kind.BREW_WAIT -> brewPreparation.state == BrewPreparation.State.CANCELLING
        else -> false
    }
    /**
     * True when [machineWriteRecovery] holds a safety-critical record (`BREW_WAIT`, `UNKNOWN`)
     * or an actively in-flight write (`ongoingMachineWrite`). Residual quiet non-safety records
     * (`SETTING`, `CUP_RESET`, `SLEEP_SCHEDULE`, `SLEEP_NOW`) return false so hidden reminders
     * can never silently deadlock user actions.
     */
    private val hasBlockingMachineWriteRecovery: Boolean
        get() {
            val kind = machineWriteRecovery.kind ?: return false
            if (MachineRecoveryWarningPolicy.isQuietNonSafety(kind)) return ongoingMachineWrite
            return true
        }
    /** True when any unresolved safety record (excluding a normal in-flight routine setting write or
     * quiet residual non-safety record) holds the gate. */
    internal val hasUnresolvedSafetyBlockForSettingQueue: Boolean get() {
        if (leverWriteBlock != null || shotRecovery.pending || opaqueV2RecoveryFence) return true
        if (machineOperations?.splitStorageFailed == true ||
            machineOperations?.restoredAndResolved == true ||
            machineOperations?.splitRecoveryBlocked == true ||
            splitRecoveryChoices.isNotEmpty()
        ) return true
        if (machineWriteRecovery.pending) {
            val kind = machineWriteRecovery.kind
            if (MachineRecoveryWarningPolicy.isQuietNonSafety(kind)) {
                return ongoingMachineWrite && kind != MachineWriteRecoveryState.Kind.SETTING
            }
            return true
        }
        return false
    }
    /** Display-only update gate. The service remains the sole machine-control authority. */
    internal val updateInterruptionBlocked: Boolean get() = releaseUpdateInterruptionBlocked(
        shotState, manualShotActive, scalePreflight, brewPreparation.active, tareState,
        shotRecovery.pending, hasBlockingMachineWriteRecovery, blockingSettingWriteState,
        cupResetBusy, scheduleBusy, sleepNow.state, leverInFlight != null, leverStore.blocked) ||
        machineOperations?.splitOwned == true ||
        (hub == null && io.openhoyi.bluetooth.SharedPreferenceTareStorage(this).read())
    val machineControlSafetyMessage: String? get() = leverWriteBlock ?: MachineControlGate.block(
        shotRecovery.pending, machineWriteSafetyMessage, restartShotWarning)
    val shotRecoveryClearBlock: String? get() = shotRecoveryClearResource?.let { getString(it) }
    private val shotRecoveryClearResource: Int? get() = shotRecoveryClearGate.resource(shotRecovery,
        hub?.coffeeAddress, snapshot.coffeeState, snapshot.coffee, snapshot.coffeeAt,
        elapsedNow(), shotState, manualShotActive)
    val machineWriteAcknowledgementAvailable: Boolean get() {
        if(machineOperations?.splitOwned==true || opaqueV2RecoveryFence)return false
        val kind = machineWriteRecovery.kind
        val brewWait = kind == MachineWriteRecoveryState.Kind.BREW_WAIT
        val pendingShot = brewWait && shotRecovery.pending
        return MachineRecoveryActivity.available(kind, cupReset.state, settingsWrite.state,
            scheduleWrite.state, sleepNow.state, brewPreparation.state, pendingShot,
            brewWait && !pendingShot && (ShotGate.active(shotState) || manualShotActive))
    }
    val machineWriteRecoveryKind: MachineWriteRecoveryState.Kind? get() = machineWriteRecovery.kind
    private var recoveryAfterSettingsSerial = 0L
    private var recoveryAfterIdleSerial = 0L
    private var recoveryAfterFirstSleepSerial = 0L
    private var recoveryAfterSecondSleepSerial = 0L
    private var recoveryAfterSleepSerial = 0L
    private var settingRecoveryOwner:MachineWriteRecoveryState.Ownership?=null
    private var v2SettingEvidence = BuildConfig.BLE_V2_DELIVERY
    private var ordinarySettingEvidence: CoffeeReadbackEvidence.Setting? = null
    private var ordinarySettingRequestedSource: CoffeeReadbackSource? = null
    private var temperatureSettingEvidence: CoffeeReadbackEvidence.Setting? = null
    // 0x14 carries two fields. Keep its cut even when a different, explicitly requested
    // temperature write replaces the general UI observer.
    private data class StandbyCompanionAnchor(
        val intent: MachineSettingChange,
        val source: CoffeeReadbackSource?,
        val receipt: CoffeeReadbackEvidence.Setting?,
    )
    private var standbyCompanionAnchor: StandbyCompanionAnchor? = null

    private fun observedSetting(intent:MachineSettingChange?,cut:CoffeeReadbackEvidence.Setting?,
        frame:Settings):CoffeeReadbackEvidence.Setting.Observation? {
        val native=hub?.latestOrdinaryCoffeeSettings ?: return null
        return cut?.evaluate(intent,frame,native,native.cursor,elapsedNow())
    }
    private fun acceptsSettingEvidence(intent:MachineSettingChange?,cut:CoffeeReadbackEvidence.Setting?,
        frame:Settings):Boolean = !v2SettingEvidence || observedSetting(intent,cut,frame)!=null

    private fun observeOrdinarySettings(frame:Settings):Boolean {
        val current=hub
        val intent=settingsWrite.change
        val ownsRecord=machineWriteRecovery.owns(settingRecoveryOwner) &&
            current?.coffeeAddress?.equals(machineWriteRecovery.address,ignoreCase=true)==true
        val intendedBoiler=SettingsReadbackPolicy.isBoiler(intent)
        fun publish(feedback:OrdinaryWriteReadback.Event) {
            when(feedback) {
                OrdinaryWriteReadback.Event.CONFIRMED -> event(ResourceMessage(R.string.service_event_setting_confirmed),
                    "settings.confirmed", display = !v2SettingEvidence || !intendedBoiler)
                OrdinaryWriteReadback.Event.RECONCILED -> event(ResourceMessage(R.string.service_event_setting_reconciled), "settings.reconciled")
                OrdinaryWriteReadback.Event.CLEAR_FAILED -> event(ResourceMessage(R.string.service_write_setting_clear_failed), "settings.recovery_clear_failed")
            }
        }
        val clear={ machineWriteRecovery.clear(settingRecoveryOwner) }
        if (!v2SettingEvidence) return OrdinaryWriteReadback.settings(settingsWrite,machineWriteRecovery,
            settingsSampleSerial,frame,clear,ownsRecord && current?.boilerReconciliationReady==true,::publish)
        if (!ownsRecord || current==null) return false

        val fallback=boilerFallback
        if (intendedBoiler && fallback!=null && fallback.used && current===fallback.hub &&
            current.coffeeGeneration==fallback.generation+1 &&
            current.coffeeAddress?.equals(fallback.address,ignoreCase=true)==true &&
            machineWriteRecovery.owns(fallback.owner) && boilerRecoveryProductSafe() &&
            current.qualifiesBoilerReboundSettings(ordinarySettingRequestedSource,intent,frame)) {
            return OrdinaryWriteReadback.reboundBoiler(settingsWrite,machineWriteRecovery,fallback.token,intent,
                settingsSampleSerial,clear,::publish)
        }
        val result=observedSetting(intent,ordinarySettingEvidence,frame) ?: return false
        val syncedBoiler=intendedBoiler && current.qualifiesBoilerSyncedSettings(intent,frame)
        if(intendedBoiler && result==CoffeeReadbackEvidence.Setting.Observation.DIFFERENT && !syncedBoiler) return false
        return OrdinaryWriteReadback.settings(settingsWrite,machineWriteRecovery,settingsSampleSerial,
            frame,clear,syncedBoiler,::publish)
    }
    private var cupRecoveryOwner:MachineWriteRecoveryState.Ownership?=null
    private var cupResetToken = 0L
    private var cupResetAddress: String? = null
    private var scheduleRecoveryOwner:MachineWriteRecoveryState.Ownership?=null
    private var sleepRecoveryOwner:MachineWriteRecoveryState.Ownership?=null
    private val settingsWrite = SettingsWriteTracker()
    private val temperatureWrite by lazy { io.openhoyi.session.BackgroundTemperatureWrite(
        RecoveryPreferenceStorage.machine(this, backgroundTemperature=true)) }
    private var lastSettingWasTemperature = false
    private val ongoingSettingsWrite: Boolean get() =
        MachineRecoveryActivity.isBusy(settingsWrite.state) &&
            (splitBoiler != null || machineWriteRecovery.owns(settingRecoveryOwner))
    /** Machine-level interlocks do not inherit a background temperature readback wait. */
    val machineSettingStatusState: SettingsWriteTracker.State get() =
        TemperatureWritePresentation.machineStatus(settingsWrite.state,temperatureWrite.state)
    val blockingSettingWriteState: SettingsWriteTracker.State get() =
        TemperatureWritePresentation.controlState(settingsWrite.state,temperatureWrite.state)
    private enum class PassiveKind { CUPS, WEEKLY, SLEEP, PREHEAT }
    private class PassiveRequest(
        val hub:NativeDeviceHub,
        val source:CoffeeReadbackSource?,
        val owner:MachineWriteRecoveryState.Ownership,
        val token:Long,
    ) {
        var cut:PassiveCoffeeReadback?=null
        var machineWaiting=false
        var resultAtMs:Long?=null
    }
    private val passiveRequests=mutableMapOf<PassiveKind,PassiveRequest>()
    private fun registerPassive(kind:PassiveKind,current:NativeDeviceHub,
        owner:MachineWriteRecoveryState.Ownership,token:Long):PassiveRequest? =
        if (v2SettingEvidence) PassiveRequest(current,current.coffeeReadbackCursor?.source,owner,token)
            .also { passiveRequests[kind]=it } else null

    private fun completePassive(kind:PassiveKind,request:PassiveRequest?,result:OperationResult) {
        if(request==null || passiveRequests[kind] !== request || hub!==request.hub ||
            !machineWriteRecovery.owns(request.owner)) return
        val settledAt=elapsedNow()
        request.resultAtMs=settledAt
        if (result is OperationResult.Success)
            request.cut=PassiveCoffeeReadback.after(request.source,request.hub.coffeeReadbackCursor,settledAt)
    }
    private fun expirePassive(kind:PassiveKind,request:PassiveRequest?) {
        if(request?.cut==null || livePassive(kind)!==request) return
        val now=elapsedNow()
        request.resultAtMs=now
        request.cut=PassiveCoffeeReadback.after(request.source,request.hub.coffeeReadbackCursor,now)
    }
    private fun livePassive(kind:PassiveKind):PassiveRequest? = passiveRequests[kind]?.takeIf {
        hub===it.hub && machineWriteRecovery.owns(it.owner) && it.hub.coffeeReadbackCursor?.source === it.source
    }

    private fun manualPassiveOwner(kind:PassiveKind,current:NativeDeviceHub?,
        vararg captures:Long?):MachineWriteRecoveryState.Ownership? {
        val source=current?.coffeeReadbackCursor?.source ?: return null
        if (captures.any { it==null }) return null
        val request=passiveRequests[kind]
        if (request!=null) {
            if (!machineWriteRecovery.owns(request.owner)) return null
            if (request.source === source) {
                val after=request.resultAtMs ?: return null
                if (captures.any { requireNotNull(it)<=after }) return null
            }
            return request.owner
        }
        // Lost process-local owner after restart. The caller still requires a freshly
        // authenticated machine, coherent native snapshots and exact persisted identity.
        return machineWriteRecovery.captureOwnership()
    }

    private val cupReset = CupResetTracker()
    val cupResetState: CupResetTracker.State get() = if (mock?.cupReset == true)
        CupResetTracker.State.CONFIRMED else cupReset.state
    private val cupResetBusy: Boolean get() = MachineRecoveryActivity.isBusy(cupReset.state)
    private var cupSettingsSerial = 0L
    private var cupIdleSerial = 0L
    private fun observeCupCount(frame:HoyiMessage) {
        val settingsFrame=frame is Settings
        val sample=if (frame is Settings) CupResetReadback.Sample.Settings(++cupSettingsSerial,frame.cupCount)
            else CupResetReadback.Sample.Idle(++cupIdleSerial,(frame as IdleTelemetry).cupCount)
        fun settle(value:CupResetReadback.Sample)=
            CupResetReadback.observe(cupReset,machineWriteRecovery,value) { machineWriteRecovery.clear(cupRecoveryOwner) }
        val feedback = if (!v2SettingEvidence) settle(sample) else {
            val pending=livePassive(PassiveKind.CUPS) ?: return
            val settings=pending.hub.latestOrdinaryCoffeeSettings ?: return
            val idle=pending.hub.latestNativeIdle ?: return
            if ((if(settingsFrame) settings.value else idle.value) !== frame ||
                pending.cut?.cupPair(settings,idle,elapsedNow())!=true) return
            CupResetReadback.observePair(cupReset,machineWriteRecovery,
                CupResetReadback.Sample.Settings(cupSettingsSerial,settings.value.cupCount),
                CupResetReadback.Sample.Idle(cupIdleSerial,idle.value.cupCount)) { machineWriteRecovery.clear(cupRecoveryOwner) }
        }
        refreshSafetyNotification()
        feedback.forEach { when(it) {
            CupResetReadback.Event.CONFIRMED -> event(ResourceMessage(R.string.service_event_cups_confirmed), "cups.confirmed")
            CupResetReadback.Event.RECONCILED -> event(ResourceMessage(R.string.service_event_cups_reconciled), "cups.reconciled")
            CupResetReadback.Event.CLEAR_FAILED -> event(ResourceMessage(R.string.service_event_cups_clear_failed), "cups.recovery_clear_failed")
        } }
    }
    private fun maybeRefreshCupResetSettings(frame: IdleTelemetry) {
        val current = hub ?: return
        val address = cupResetAddress ?: return
        val owner = cupRecoveryOwner ?: return
        val token = cupResetToken
        if (!current.canRefreshCupResetSettings) return
        if (v2SettingEvidence) {
            val pending = livePassive(PassiveKind.CUPS) ?: return
            if (pending.hub !== current || pending.token != token ||
                pending.cut?.idle(current.latestNativeIdle, frame, elapsedNow()) != true) return
        }
        if (!machineWriteRecovery.owns(owner) || !permitsOrdinaryWrite(current, address, token,
                MachineWriteDispatchPermit.Request.CupResetSettingsRefresh(cupReset))) return
        current.refreshCupResetSettings({
            machineWriteRecovery.owns(owner) && permitsOrdinaryWrite(current, address, token,
                MachineWriteDispatchPermit.Request.CupResetSettingsRefresh(cupReset))
        }) { result ->
            logs.record("cups.settings_refresh", mapOf("ownerId" to ownerId, "result" to result.javaClass.simpleName))
        }
    }
    private val scheduleWrite = SleepScheduleWriteTracker()
    private val sleepNow = SleepNowTracker()
    private val brewPreparation = BrewPreparation()
    private var autoPreheatIntent: io.openhoyi.session.AutoPreheatIntent? = null
    private var autoPreheatResource: ResourceMessage? = null
    val autoPreheatMessage: String? get() = autoPreheatResource?.render { id, args -> getString(id, *args) }
    var autoPreheatInitialTemperature: Int? = null; private set
    private sealed interface PendingPreheatFollowUp {
        data class SwitchTarget(
            val profileId: String,
            val expectedScaleMode: Boolean?,
            val slot: Int,
            val targetC: Int,
            val sourcePermit: (() -> Boolean)?,
            val onPermitSettled: (() -> Unit)?,
            val connectionIdentity: Any?,
            val configRevision: Long,
        ) : PendingPreheatFollowUp
        data class ApplySetting(val change: MachineSettingChange) : PendingPreheatFollowUp
        data class StepBoilerTarget(val boiler: BoilerTargetSteps.Boiler, val delta: Int) : PendingPreheatFollowUp
        data object EnterSleep : PendingPreheatFollowUp
    }
    private var pendingPreheatFollowUp: PendingPreheatFollowUp? = null
    private fun replacePendingPreheatFollowUp(next: PendingPreheatFollowUp?) {
        val previous = pendingPreheatFollowUp
        pendingPreheatFollowUp = next
        if (previous !== next) {
            (previous as? PendingPreheatFollowUp.SwitchTarget)?.onPermitSettled?.invoke()
        }
    }
    private fun takePendingPreheatFollowUp(): PendingPreheatFollowUp? {
        val current = pendingPreheatFollowUp
        pendingPreheatFollowUp = null
        return current
    }
    internal var preheatBackgroundGraceMs: Long = StudioPreheatBackgroundPolicy.BACKGROUND_GRACE_MS
    private val preheatBackgroundGuard = StudioPreheatBackgroundGuard { preheatBackgroundGraceMs }
    private var preheatBackgroundNotificationState = StudioPreheatBackgroundGuard.NotificationState.NONE
    private var preheatNotificationPosted = false
    private var lastPreheatNotificationBody: String? = null
    private val preheatBackgroundGraceTask = Runnable { onPreheatBackgroundGraceExpired() }
    internal val preheatNotificationStateForTest: StudioPreheatBackgroundGuard.NotificationState
        get() = preheatBackgroundNotificationState
    internal val hasPendingPreheatSwitch: Boolean
        get() = pendingPreheatFollowUp is PendingPreheatFollowUp.SwitchTarget
    internal val brewPreparationKeepsPermit: Boolean
        get() = PreheatPermitRetentionPolicy.shouldKeepPermit(brewPreparation.state, hasPendingPreheatSwitch)
    internal val isNormalPreheatActive: Boolean
        get() = PreheatStatusPresentation.normal(brewPreparation.state) ||
            (brewPreparation.state == BrewPreparation.State.CANCELLING && hasPendingPreheatSwitch)
    internal val effectivePreheatTargetC: Int?
        get() = (pendingPreheatFollowUp as? PendingPreheatFollowUp.SwitchTarget)?.targetC ?: brewPreparation.targetC
    internal val effectivePreheatProfileId: String?
        get() = (pendingPreheatFollowUp as? PendingPreheatFollowUp.SwitchTarget)?.profileId ?: brewPreparation.profileId
    private var idleSampleSerial = 0L
    private var recoveryAfterBrewWaitIdleSerial = 0L
    private var brewWaitShotStarted = false
    private var brewWaitPassiveShotStarted = false
    private var passiveBrewWaitOwner: MachineWriteRecoveryState.Ownership? = null
    internal val brewWaitConsumedByActiveShot: Boolean
        get() = machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT && (
            (brewWaitShotStarted && ShotGate.active(shotState) && shotState != ExtractionState.OUTCOME_UNKNOWN) ||
                (brewWaitPassiveShotStarted && manualShotActive)
            )
    internal val preheatMachineWaitingObserved: Boolean get() =
        livePassive(PassiveKind.PREHEAT)?.let { it.token==brewPreparation.requestId && it.machineWaiting }==true
    val brewPreparationState: BrewPreparation.State get() = brewPreparation.state
    val brewPreparationProfileId: String? get() = brewPreparation.profileId
    val brewPreparationTargetC: Int? get() = brewPreparation.targetC
    val brewWaitCancelBlock: String? get() = brewWaitCancelBlockMessage?.render { id, args -> getString(id, *args) }
    private val brewWaitCancelBlockMessage: ResourceMessage? get() = if (mock != null) null else
        brewWaitCancelGate.blockMessage(snapshot.coffeeState, snapshot.coffee, snapshot.coffeeAt,
            elapsedNow(), shotState, shotRecovery.pending)
    private var sleepSampleSerial = 0L
    private val sleepNowUnresolved: Boolean get() = sleepNow.state == SleepNowTracker.State.UNKNOWN
    private val sleepNowUnresolvedMessage: String get() = getString(R.string.machine_recovery_sleep_unresolved)
    val sleepNowState: SleepNowTracker.State get() = if (mock?.isSleeping == true)
        SleepNowTracker.State.CONFIRMED else sleepNow.state
    private class BoilerFallback(val hub:NativeDeviceHub,val token:Long,val address:String,val generation:Long,
        val owner:MachineWriteRecoveryState.Ownership,val startedAt:Long,val displayIdentity:Any?) { var used=false }
    private var boilerFallback:BoilerFallback?=null
    private data class BoilerDisplayRebound(val address: String, val generation: Long, val identity: Any)
    private var boilerDisplayRebound: BoilerDisplayRebound? = null
    private var settingsSampleSerial = 0L
    private val settingWriteUnresolved: Boolean get() = settingsWrite.state == SettingsWriteTracker.State.UNKNOWN
    private val settingWriteUnresolvedMessage: String get() = getString(R.string.service_setting_unresolved)
    val settingWriteState: SettingsWriteTracker.State get() = if (mock?.lastSetting != null)
        SettingsWriteTracker.State.CONFIRMED else TemperatureWritePresentation.feedbackState(settingsWrite.state,temperatureWrite.state,
            lastSettingWasTemperature,temperatureWrite.pendingAfterRestart,settingsWrite.change!=null)
    val pendingSetting: MachineSettingChange? get() = mock?.lastSetting ?:
        if(lastSettingWasTemperature) temperatureWrite.change else settingsWrite.change
    val scheduleWriteState: SleepScheduleWriteTracker.State get() = if (mock?.scheduleChanged == true)
        SleepScheduleWriteTracker.State.CONFIRMED else scheduleWrite.state
    val pendingSchedule: WeeklySleepSchedule? get() = scheduleWrite.target
    private val scheduleBusy: Boolean get() = MachineRecoveryActivity.isBusy(scheduleWrite.state)
    private var firstSleepSerial = 0L
    private var secondSleepSerial = 0L
    val tareState: StandaloneTare.State get() = if (mock?.tareChanged == true)
        StandaloneTare.State.CONFIRMED else hub?.scaleTareState ?: StandaloneTare.State.IDLE
    internal var activeShotRecipe: ShotRecipeSnapshot? = null; private set
    private val extractionScaleReadout = ExtractionScaleReadout()
    private val terminalWeightTracker = ScaleBusinessReading.TerminalWeightTracker()
    private var mockScaleShotSerial = 0L
    private var mockScaleProof: ExtractionScaleReadout.Proof? = null
    private fun scaleReadoutOwner(current:NativeDeviceHub? = hub):ExtractionScaleReadout.Owner? {
        if (current != null) {
            val address = current.scaleAddress ?: return null
            return ExtractionScaleReadout.Owner(current,current.extraction,current.extraction.displayShotSerial,scaleConnectionEpoch,address)
        }
        val runtime = mock?.takeIf { mockExtractionOwner == null && it.scaleConnected } ?: return null
        if (mockScaleShotSerial <= 0L) return null
        return ExtractionScaleReadout.Owner(runtime, runtime, mockScaleShotSerial, scaleConnectionEpoch, "MOCK-SCALE")
    }
    private fun passiveScaleReadoutOwner(shotId: String?, current: NativeDeviceHub? = hub): ExtractionScaleReadout.PassiveOwner? {
        val id = shotId ?: return null
        val activeHub = current ?: return null
        val address = activeHub.scaleAddress ?: return null
        return ExtractionScaleReadout.PassiveOwner(activeHub, id, scaleConnectionEpoch, address)
    }
    private fun observeScaleReadoutProof() {
        val controller = hub?.extraction
        val proof = if (controller != null) {
            controller.displayTareBaseline?.let {
                ExtractionScaleReadout.Proof(it.shotSerial,it.baselineHundredthsGram,it.confirmedAtMs,it.softwareTare)
            }
        } else {
            val runtime = mock?.takeIf { mockExtractionOwner == null }
            if (runtime?.scaleConnected == true) mockScaleProof else { mockScaleProof = null; null }
        }
        extractionScaleReadout.observeProof(scaleReadoutOwner(),proof,controller?.state ?: shotState)
        if (passiveScaleTare.active) {
            val passiveProof = passiveScaleTare.confirmedBaseline?.let {
                ExtractionScaleReadout.PassiveProof(it.shotId, it.baselineHundredthsGram, it.confirmedAtMs, it.generation, it.softwareTare)
            }
            extractionScaleReadout.observePassiveProof(
                passiveScaleReadoutOwner(passiveScaleTare.shotId),
                passiveProof,
                reTaring = passiveScaleTare.reTaringForCupPlacement,
            )
        } else {
            extractionScaleReadout.observePassiveProof(null, null)
        }
    }
    internal fun extractionScaleValue(now: Long): ExtractionScaleReadout.Value {
        observeScaleReadoutProof()
        val sample = if (!extractionScaleReadout.hasShot && !ShotGate.active(shotState) && !manualShotActive)
            displayScaleObservation()
        else snapshot.scaleObservation
        return extractionScaleReadout.value(sample, snapshot.scaleState, now,
            shotState == ExtractionState.OUTCOME_UNKNOWN)
    }
    private fun scaleOrigin(): ExtractionScaleReadout.ScaleOrigin? {
        if (tareState == StandaloneTare.State.WRITING || tareState == StandaloneTare.State.WAITING_ZERO) return null
        return ExtractionScaleReadout.ScaleOrigin(scaleConnectionEpoch, hub?.scaleTareGeneration ?: 0L)
    }
    private fun observeExtractionScaleEndpoint(frame: HoyiMessage, at: Long, now: Long, currentShot: Boolean) {
        observeScaleReadoutProof()
        extractionScaleReadout.observeFrame(frame, at, now, currentShot && snapshot.coffeeState == DeviceState.READY,
            snapshot.scaleObservation, snapshot.scaleState, scaleOrigin())
    }
    private val appElapsedOutcomeWasUnknown: Boolean get() =
        if (mockExtractionOwner != null) mockExtractionScenario.displayOutcomeWasUnknown
        else hub?.extraction?.displayOutcomeWasUnknown == true
    internal fun extractionElapsedSeconds(now: Long): Int? = series.displayElapsedSeconds(
        snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, now, shotState,
        preparingNextShot = brewPreparation.active, appOutcomeWasUnknown = appElapsedOutcomeWasUnknown,
    )
    val chartTraceIdentity: String? get() = series.traceIdentity
    internal val hasObservedExtractionFlow: Boolean get() = series.hasObservedExtractionFlow
    val chartPoints: List<ShotPoint> get() = series.points
    val chartCurveId: String? get() = series.curveId
    val chartSlot: Int? get() = series.slot
    val chartIsPassive: Boolean get() = series.isPassive

    private data class ManualTerminalTrace(val traceId: String, val observationId: String, val outcome: ManualShotPresentationGate.Outcome)
    private var manualTerminalTrace: ManualTerminalTrace? = null
    private val matchingManualTerminal get() =
        manualTerminalTrace?.takeIf { series.isPassive && it.traceId == series.traceIdentity }
    internal val manualTerminalOutcome: ManualShotPresentationGate.Outcome? get() = matchingManualTerminal?.outcome
    internal val manualChartIdentity: String? get() = if (!series.isPassive) null
        else manualPresentation.activeId ?: matchingManualTerminal?.observationId
    private fun markManualTerminal(outcome: ManualShotPresentationGate.Outcome) {
        val observationId = manualPresentation.activeId ?: return
        if (series.isPassive) series.traceIdentity?.let { manualTerminalTrace = ManualTerminalTrace(it, observationId, outcome) }
    }

    private fun terminalManualPoints(): List<ShotPoint> =
        if (manualPresentation.activeId != null && series.isPassive) series.points else emptyList()

    private val ownerId = java.util.UUID.randomUUID().toString()
    private val handler = Handler(Looper.getMainLooper())
    private val preheatTimeoutScheduler:(Long,()->Unit)->Unit={ delay,action->
        scheduleDelay(delay,action)
    }
    private val writeWatchdog = MachineWriteWatchdog(
        ::scheduleDelay,
        { MachineWriteWatchdog.Serials(settingsSampleSerial, cupSettingsSerial, cupIdleSerial,
            firstSleepSerial, secondSleepSerial, sleepSampleSerial) })
    private val writeDisconnection = MachineWriteDisconnection(settingsWrite,cupReset,scheduleWrite,sleepNow,brewPreparation)
    private var hub: NativeDeviceHub? = null
        set(value) {
            if (field !== value) boilerDisplayRebound = null
            field = value
        }
    private val coffeeCredentials by lazy { CoffeeCredentialStore(this) }
    private val coffeeCredentialRetries by lazy {
        CoffeeCredentialRetryGate(store = SharedPreferencesCoffeeFailureStore(this))
    }
    private var pendingCoffeeCredential: PendingCoffeeCredential? = null
    internal val isFirmwareVmActive: Boolean = BuildConfig.MOCK_MODE && !detachedCore && MockFirmwareVm.isActiveFromApp()
    private val mock = if (BuildConfig.MOCK_MODE && !detachedCore && !isFirmwareVmActive) MockDeviceRuntime { getString(it) } else null
    private val mockExtractionScenario = MockExtractionScenario(BuildConfig.MOCK_MODE,
        { Looper.myLooper() === Looper.getMainLooper() }, MobileMonotonicClock::ownsMockClock,
        { hub == null }, ::elapsedNow, ::onCoffeeFrame,
        { onDeviceState(DeviceRole.COFFEE, it) })
    private var mockExtractionOwner: Any? = null
    internal fun installMockExtractionScenario(owner: Any) {
        check(mock != null && running && snapshot.coffeeState == DeviceState.READY &&
            shotState == ExtractionState.IDLE && chartTraceIdentity == null)
        mockExtractionScenario.install(owner)
        mockExtractionOwner = owner
    }
    internal fun clearMockExtractionScenario(owner: Any) {
        check(mockExtractionOwner === owner)
        mockExtractionScenario.clear(owner)
        mockExtractionOwner = null
    }
    internal val mockExtractionOfferedFrameSerial get() = mockExtractionScenario.offeredFrameSerial
    internal val mockExtractionPendingStartId get() = mockExtractionScenario.pendingStartId
    internal val mockExtractionPendingStopId get() = mockExtractionScenario.pendingStopId
    internal fun completeMockExtractionStart(owner: Any, id: Long, result: OperationResult) =
        mockExtractionScenario.completeStart(owner, id, result)
    internal fun completeMockExtractionStop(owner: Any, id: Long, result: OperationResult) =
        mockExtractionScenario.completeStop(owner, id, result)
    internal fun offerMockExtractionCoffeeState(owner: Any, state: DeviceState) =
        mockExtractionScenario.coffeeState(owner, state)
    internal fun offerMockExtractionSettings(owner: Any, settings: Settings) =
        mockExtractionScenario.offerReadOnlySettings(owner, settings)
    internal fun offerMockExtractionFrame(owner: Any, frame: HoyiMessage) =
        mockExtractionScenario.offerCoffeeFrame(owner, frame)
    internal fun tickMockExtraction(owner: Any) = mockExtractionScenario.tick(owner)
    private val mockScaleVisualInput = MockScaleVisualInput(BuildConfig.MOCK_MODE,
        { Looper.myLooper() === Looper.getMainLooper() }, MobileMonotonicClock::ownsMockClock,
        { hub == null }, ::elapsedNow,
        { onDeviceState(DeviceRole.BOOKOO, it) }, ::onScaleObservation,
        { scaleTrend.clear(); beanDoseCapture.reset() })
    private fun requireScaleVisualAccess(owner: Any) {
        check(BuildConfig.MOCK_MODE && mock != null) { "Scale visual input is Mock-only" }
        check(Looper.myLooper() === Looper.getMainLooper()) { "Scale visual input requires main thread" }
        check(MobileMonotonicClock.ownsMockClock(owner)) { "Scale visual input clock owner mismatch" }
        check(hub == null) { "Scale visual input cannot coexist with a device hub" }
    }
    internal fun installScaleVisualInput(owner: Any) {
        requireScaleVisualAccess(owner)
        mockScaleVisualInput.install(owner)
        scaleTrend.clear()
        beanDoseCapture.reset()
        applyScaleVisualInput()
    }
    internal fun offerScaleVisualInput(owner: Any, state: DeviceState, observation: ScaleObservation?) {
        requireScaleVisualAccess(owner)
        mockScaleVisualInput.offer(owner, state, observation)
        applyScaleVisualInput()
    }
    internal fun clearScaleVisualInput(owner: Any) {
        requireScaleVisualAccess(owner)
        mockScaleVisualInput.clear(owner)
        snapshot = snapshot.copy(scaleState = DeviceState.DISCONNECTED, scaleObservation = null,
            scaleCapabilities = null)
    }
    private fun applyScaleVisualInput() {
        mockScaleVisualInput.current()?.let { input ->
            snapshot = snapshot.copy(scaleState = input.state, scaleObservation = input.observation,
                scaleCapabilities = input.observation?.capabilities)
        }
    }
    val mockManualLeverActive: Boolean
        get() = BuildConfig.MOCK_MODE && (mock?.manualLeverActive == true)

    fun startMockManualLever(): String? {
        if (!BuildConfig.MOCK_MODE) return null
        val runtime = mock ?: return getString(R.string.service_unavailable)
        if (ShotGate.active(shotState) || runtime.shotState == ExtractionState.RUNNING || passiveShot.active) {
            return getString(R.string.service_shot_mock_running)
        }
        val now = elapsedNow()
        val blocked = runtime.startManualLever(now)
        if (blocked != null) return blocked
        refreshMock(runtime, now, deferPassiveToCoffeeFrame = true)
        snapshot.coffee?.let { onCoffeeFrame(it, now) }
        handler.removeCallbacks(mockTick)
        handler.postDelayed(mockTick, 200L)
        return null
    }

    fun stopMockManualLever() {
        if (!BuildConfig.MOCK_MODE) return
        val runtime = mock ?: return
        if (!runtime.manualLeverActive) return
        runtime.stopManualLever()
        val now = elapsedNow()
        refreshMock(runtime, now, deferPassiveToCoffeeFrame = true)
        snapshot.coffee?.let { onCoffeeFrame(it, now) }
    }

    internal fun refreshMockSnapshot(now: Long = elapsedNow()) {
        if (!BuildConfig.MOCK_MODE) return
        val runtime = mock ?: return
        refreshMock(runtime, now)
    }

    private fun refreshMock(
        runtime: MockDeviceRuntime,
        now: Long = elapsedNow(),
        deferPassiveToCoffeeFrame: Boolean = false,
    ) {
        val previous = snapshot
        snapshot = runtime.sample(now).copy(candidates = previous.candidates,
            scanning = previous.scanning, nearbyScanPhase = previous.nearbyScanPhase,
            nearbyScanFailure = previous.nearbyScanFailure, nearbyScanGeneration = previous.nearbyScanGeneration,
            nearbyScanOwner = previous.nearbyScanOwner, message = previous.message)
        if (mockScaleVisualInput.isInstalled) {
            applyScaleVisualInput() // Injected visual input ticks never create observations.
        } else {
            snapshot.scaleObservation?.let(::onScaleObservation)
                ?: scaleTrend.observe(null, snapshot.scaleState, now)
        }
        if (!deferPassiveToCoffeeFrame) {
            snapshot.coffee?.let {
                if (mockExtractionOwner == null) {
                    observeExtractionScaleEndpoint(it, now, now, currentShot = true)
                    observeAppFeedbackEndCupCount(it, now, now)
                }
            }
        }
    }
    private val mockTick = object : Runnable {
        override fun run() {
            val runtime = mock ?: return
            if (!running) return
            mockExtractionOwner?.let { owner ->
                // No offered telemetry means no new sample, even while the UI and
                // original controller watchdog continue to receive clock ticks.
                mockExtractionScenario.tick(owner)
                handler.postDelayed(this, 250)
                return
            }
            val now = elapsedNow()
            val passiveMockFlow = runtime.manualLeverActive || passiveShot.active
            refreshMock(runtime, now, deferPassiveToCoffeeFrame = passiveMockFlow)
            if (passiveMockFlow) {
                snapshot.coffee?.let { frame -> onCoffeeFrame(frame, now) }
                handler.postDelayed(this, 200L)
                return
            }
            observeMockWaterTank(now)
            (snapshot.coffee as? IdleTelemetry)?.let { idle ->
                val currentSettings = snapshot.settings
                if (currentSettings != null && brewPreparation.observe(++idleSampleSerial,
                        BrewPreparation.correctedTemperature(idle.brewTemperatureHundredthsC,
                            currentSettings.brewCompensationTenthsC))) {
                    event(ResourceMessage(R.string.service_event_mock_temperature_ready), "mock.brew_wait_ready")
                    analyticsOrNull?.trackPreheatAction(
                        action = "reached_target",
                        entry = analyticsPreheatEntry,
                        targetTempC = brewPreparation.targetC,
                    )
                }
                if (preheatBackgroundNotificationState == StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS) {
                    updatePreheatProgressNotification(displayOnly = true)
                }
                clearStaleAutoPreheatResource()
            }
            (snapshot.coffee as? io.openhoyi.protocol.ExtractionTelemetry)?.let { frame ->
                // Mock samples use the same observation/history projection as real telemetry.
                // These remain synthetic and never authorize a Bluetooth write.
                recordMachinePoint(frame, now)
            }
            advanceHotSwitch(now)
            advanceSequence(now)
            handler.postDelayed(this, 250)
        }
    }
    private val appVisibility: AppVisibility get() = (application as MobileApplication).visibility
    private var hubForeground = false
    private var safetyMessage: String? = null
    private var safetyNotificationDirty = false
    private var manualSafetyResource: Int? = null
    val manualSafetyMessage: String? get() = manualSafetyResource?.let { getString(it) }
    private val autoConnect get()=(application as MobileApplication).autoConnect
    private var selectingDevice=false
    fun beginDeviceSelection(){selectingDevice=true;hub?.refreshAutomaticIntent(autoConnect.paused(DeviceRole.BOOKOO),autoConnect.paused(DeviceRole.COFFEE))}
    fun endDeviceSelection(){
        selectingDevice=false
        hub?.scanner?.cancel(io.openhoyi.bluetooth.ScanCoordinator.Owner.MANUAL)
        snapshot=snapshot.copy(scanning=false)
    }
    private fun automaticAllowed(role:DeviceRole):Boolean = !BuildConfig.MANUAL_REAL_BLE_EXISTING_ID && holdsMachineWriter() && io.openhoyi.session.AutomaticConnectionGate.allows(
        role,autoConnect.enabled(role),autoConnect.paused(role),appVisibility.visible,
        selectingDevice || snapshot.scanning,manualShotActive,shotState,shotRecovery.pending,
        machineWriteRecovery.kind,cupResetBusy || scheduleBusy || ongoingMachineWrite,brewPreparation.state)
    private fun refreshAutomaticIntent(){
        hub?.refreshAutomaticIntent(autoConnect.paused(DeviceRole.BOOKOO),autoConnect.paused(DeviceRole.COFFEE))
        initialKnownCoffeeChecked=false
        ensureKnownDevices()
    }
    private var automaticScaleOnly = false
    private val stopAutomaticScale = object : Runnable {
        override fun run() {
            if (!automaticScaleOnly || !running) return
            if(appVisibility.visible){handler.postDelayed(this,30_000);return}
            if (snapshot.coffeeState == DeviceState.READY || snapshot.scaleState == DeviceState.READY ||
                snapshot.scanning || snapshot.scaleState !in setOf(DeviceState.DISCONNECTED, DeviceState.FAILED)) {
                handler.postDelayed(this, 30_000)
            } else {
                shutdown()
                if (running) handler.postDelayed(this, 30_000)
            }
        }
    }
    private fun manualDeviceUse() {
        automaticScaleOnly = false
        handler.removeCallbacks(stopAutomaticScale)
    }
    private fun scheduleAutomaticScaleStop() {
        if (!automaticScaleOnly) return
        handler.removeCallbacks(stopAutomaticScale)
        handler.postDelayed(stopAutomaticScale, 600_000)
    }
    private val leaveForeground = object : Runnable {
        override fun run() {
            if (appVisibility.visible || !hubForeground) return
            selectingDevice=false
            cancelPendingRoutineSettings("not_visible")
            hub?.background(keepCoffeeRecovery=ShotGate.active(shotState)||manualShotActive||isNormalPreheatActive)
            hubForeground = false
            snapshot = snapshot.copy(scanning = false)
            if (automaticScaleOnly && snapshot.coffeeState != DeviceState.READY &&
                snapshot.scaleState in setOf(DeviceState.DISCONNECTED, DeviceState.FAILED)) shutdown()
        }
    }
    private var lastHistoryState = ExtractionState.IDLE
    private var lastShotState = ExtractionState.IDLE
    var running = false; private set
    private val shortcutConfiguration = ShortcutContentRevision<List<Any?>>(
        listOf(null, DeviceState.DISCONNECTED, DeviceState.DISCONNECTED, null))
    internal val shortcutConfigurationRevision get() = shortcutConfiguration.revision
    var snapshot = MobileSnapshot()
        private set(value) {
            shortcutConfiguration.observe(listOf(value.settings, value.coffeeState, value.scaleState,
                value.scaleCapabilities, value.scaleObservation?.eligibleForTargetWeight))
            if (value.coffeeState != DeviceState.READY ||
                (value.coffee is io.openhoyi.protocol.ExtractionTelemetry && !value.coffee.brewWait))
                autoPreheatIntent?.invalidate()
            if (value.coffee is io.openhoyi.protocol.ExtractionTelemetry)
                cancelPendingRoutineSettings("extraction_telemetry")
            field = value
            (application as? MobileApplication)?.openMcp?.onLiveSnapshotUpdated(value)
        }
    val coffeeFirmware: CoffeeFirmware? get() = if(mock != null)
        snapshot.settings?.let { CoffeeFirmware(it.firmwareMajor,it.firmwareMinor,it.firmwarePatch) }
        else hub?.coffeeFirmware
    val machineSettingsFresh: Boolean get() = !staleSettingsRefreshBusy &&
        snapshot.settings != null && SettingsFreshness.isFresh(snapshot.settingsAt, elapsedNow())
    internal val settingsReadbackWithinWindow: Boolean get() = snapshot.settings != null &&
        SettingsFreshness.isFresh(snapshot.settingsAt, elapsedNow())
    val machineBrewSettingsAvailable: Boolean get() = BrewSettingsEvidence.isAvailable(
        snapshot.coffeeState == DeviceState.READY, snapshot.settings != null,
        snapshot.settingsAt, elapsedNow())
    val sleepScheduleFresh: Boolean get() = SleepScheduleFreshness.isFresh(
        snapshot.sleepFirst, snapshot.sleepFirstAt, snapshot.sleepSecond, snapshot.sleepSecondAt,
        elapsedNow())
    private val sleepSchedulePairObserved: Boolean get() = SleepScheduleFreshness.hasFreshPair(
        snapshot.sleepFirst, snapshot.sleepFirstAt, snapshot.sleepSecond, snapshot.sleepSecondAt,
        elapsedNow())
    private val sleepScheduleAwaitingSecondPart: Boolean get() = SleepScheduleFreshness.isAwaitingSecondPart(
        snapshot.sleepFirst, snapshot.sleepFirstAt, snapshot.sleepSecondAt, elapsedNow())
    private var settingsReadbackGapAt: Long? = null
    private class PendingIdleFreshStart(
        val profileId: String,
        val expectedScaleMode: Boolean?,
        val slot: Int,
        val startPermit: (() -> Boolean)?,
        val hub: NativeDeviceHub,
        val generation: Long,
        val deadlineMs: Long,
    )
    private var pendingIdleFreshStart: PendingIdleFreshStart? = null
    internal val pendingIdleFreshStartActive: Boolean get() = pendingIdleFreshStart != null
    private fun clearPendingIdleFreshStart() { pendingIdleFreshStart = null }
    private fun noteSettingsReadbackGap(atMs: Long = elapsedNow()) {
        if (snapshot.coffeeState == DeviceState.READY && snapshot.coffee is IdleTelemetry) {
            settingsReadbackGapAt = atMs
        }
    }
    internal fun isWithinSettingsReadbackIdleGap(now: Long = elapsedNow()): Boolean {
        val gapAt = settingsReadbackGapAt ?: return false
        val coffeeAt = snapshot.coffeeAt ?: return false
        val idle = snapshot.coffee as? IdleTelemetry ?: return false
        return snapshot.coffeeState == DeviceState.READY &&
            idle.sleepStateRaw == 0 &&
            io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits) &&
            now >= gapAt && now - gapAt <= 4_000L &&
            now >= coffeeAt && now - coffeeAt <= 5_000L
    }
    internal fun canDeferStartAcrossReadbackGap(profile: CurveProfile?, now: Long = elapsedNow()): Boolean {
        if (mock != null || profile == null || !isWithinSettingsReadbackIdleGap(now)) return false
        val settings = snapshot.settings ?: return false
        if (!machineBrewSettingsAvailable) return false
        if (brewPreparation.state !in setOf(BrewPreparation.State.IDLE, BrewPreparation.State.READY)) return false
        val idle = snapshot.coffee as? IdleTelemetry ?: return false
        val corrected = BrewPreparation.correctedTemperature(
            idle.brewTemperatureHundredthsC, settings.brewCompensationTenthsC)
        return io.openhoyi.session.PreheatGate.startBlock(
            settings, corrected, profile.id, profile.temperatureC, brewPreparation) == null
    }
    private fun checkPendingIdleFreshStartTimeout(now: Long) {
        val pending = pendingIdleFreshStart ?: return
        val permitOk = pending.startPermit == null || runCatching { pending.startPermit.invoke() }.getOrDefault(false)
        if (hub !== pending.hub || pending.hub.coffeeGeneration != pending.generation ||
            snapshot.coffeeState != DeviceState.READY || !permitOk) {
            pendingIdleFreshStart = null
            return
        }
        if (now >= pending.deadlineMs) {
            pendingIdleFreshStart = null
            event(ResourceMessage(R.string.service_shot_start_blocked,
                ResourceMessage(R.string.start_block_idle_not_fresh)), "shot.rejected")
        }
    }
    private fun resumePendingIdleFreshStart() {
        val pending = pendingIdleFreshStart ?: return
        pendingIdleFreshStart = null
        if (hub !== pending.hub || pending.hub.coffeeGeneration != pending.generation) return
        val blocked = startShot(pending.profileId, pending.expectedScaleMode, pending.slot, pending.startPermit)
        if (blocked != null) {
            event(blocked, "shot.deferred_start_blocked")
        }
    }
    private var sequenceController: SequenceExecutionController? = null
    internal fun activeSequenceStatus(nowMs: Long = elapsedNow()): SequenceExecutionController.LiveStatus? =
        sequenceController?.takeIf { it.active }?.liveStatus(nowMs)
    private var hotSwitchController: HotSwitchExecutionController? = null
    private var hotSwitchStopReason: io.openhoyi.session.StopReason? = null
    var advancedScaleDisconnectAlert: Boolean = false
        private set
    fun dismissAdvancedScaleDisconnectAlert() {
        advancedScaleDisconnectAlert = false
    }
    private var perShotTargetOverrideCurveId: String? = null
    private var perShotTargetOverrideHg: Int? = null
    fun setPerShotTargetWeight(curveId: String, targetHundredthsGram: Int?) {
        if (targetHundredthsGram == null) {
            if (perShotTargetOverrideCurveId == curveId) {
                perShotTargetOverrideCurveId = null
                perShotTargetOverrideHg = null
            }
        } else {
            perShotTargetOverrideCurveId = curveId
            perShotTargetOverrideHg = targetHundredthsGram
        }
    }
    fun perShotTargetWeight(curveId: String?): Int? =
        if (curveId != null && curveId == perShotTargetOverrideCurveId) perShotTargetOverrideHg else null
    internal fun activeHotSwitchStatus(nowMs: Long = elapsedNow()): HotSwitchExecutionController.LiveStatus? {
        val hs = hotSwitchController ?: return null
        if (!hs.active && hs.shotId != chartTraceIdentity) return null
        val beverage = extractionScaleValue(nowMs).confirmedBeverageSample()
            ?: series.points.lastOrNull()?.beverageHundredthsGram
        return hs.liveStatus(nowMs, beverage)
    }
    private val underlyingShotState: ExtractionState get() = if (mockExtractionOwner != null) mockExtractionScenario.state
        else mock?.shotState ?: hub?.extraction?.state ?: ExtractionState.IDLE
    val shotState: ExtractionState get() {
        val seq = sequenceController
        if (seq != null) {
            val underlying = underlyingShotState
            if (seq.active && seq.currentRunIndex == 0 && underlying == ExtractionState.STARTING) {
                return ExtractionState.STARTING
            }
            return seq.effectiveExtractionState
        }
        return underlyingShotState
    }
    var activeShotTargetHundredthsGram: Int? = null; private set
    val stopReason: String? get() = sequenceController?.terminalReason
        ?: hotSwitchStopReason?.name
        ?: if (mockExtractionOwner != null) mockExtractionScenario.stopReason
        else hub?.extraction?.stopReason?.name
    val scalePreflight: Boolean get() = if (mockExtractionOwner != null) mockExtractionScenario.preparingScale
        else hub?.extraction?.preparingScale == true
    internal fun tareStartBlock(forTargetWeight: Boolean): String? = when(tareState) {
        StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO -> getString(R.string.service_tare_start_wait)
        StandaloneTare.State.UNKNOWN -> if (forTargetWeight && hub?.extraction?.canRetryTareForWeightStart() == true) null
            else getString(R.string.service_tare_start_unknown)
        else -> null
    }
    private var lastTareState = StandaloneTare.State.IDLE
    private fun observeTare() {
        val current = tareState
        if(current == lastTareState) return
        logTarePhase(current)
        lastTareState = current
        if(current == StandaloneTare.State.CONFIRMED) event(ResourceMessage(R.string.service_tare_confirmed), "scale.tare_confirmed")
        if(current == StandaloneTare.State.UNKNOWN) event(ResourceMessage(R.string.service_tare_unknown), "scale.tare_unknown")
    }
    private fun logTarePhase(current: StandaloneTare.State) {
        if (current == lastTareState) return
        logs.record("scale.tare_phase", mapOf("from" to lastTareState.name, "to" to current.name,
            "shotState" to shotState.name, "preparingScale" to scalePreflight.toString()))
    }
    private val downlinkRecovery = CoffeeDownlinkRecovery()
    private val lastKnownCoffeeCompensation = LastKnownCoffeeCompensation()
    private var downlinkExpectedReconnectDisconnect = false
    private var lastTrackedStartSentAtMs: Long? = null
    private var lastAnalyticsCoffeeGeneration: Long? = null
    private var lastKnownCoffeeFirmwareVersion: String? = null
    private var lastAnalyticsScaleTicket: Long? = null
    private var analyticsUnresponsiveShown: Boolean = false
    private var analyticsPreheatEntry: String = "home"
    private var analyticsPreheatCancelEntry: String = "extraction"
    private var analyticsSleepEntry: String = "home"
    private var analyticsPendingTriggerSource: String = "screen_button"
    private val brewAnalyticsTracker = BrewAnalyticsSessionTracker()
    private val analyticsOrNull: OpenHoyiAnalytics?
        get() = if (fixtureShotEffects == null) (application as? MobileApplication)?.analytics else null

    private fun currentAnalyticsMachinePhase(): String = when {
        manualShotActive || ShotGate.active(shotState) -> "brewing"
        isNormalPreheatActive || brewPreparation.active -> "preheating"
        else -> "idle"
    }

    private fun syncAnalyticsUnresponsiveShown() {
        val active = coffeeDownlinkControlUnresponsive || coffeeDownlinkStartUnresponsive
        if (active && !analyticsUnresponsiveShown) {
            analyticsUnresponsiveShown = true
            analyticsOrNull?.trackMachineUnresponsive(
                firmwareVersion = coffeeFirmware?.toString() ?: lastKnownCoffeeFirmwareVersion,
                action = "shown",
                machinePhase = currentAnalyticsMachinePhase(),
            )
        } else if (!active) {
            analyticsUnresponsiveShown = false
        }
    }

    private fun resolveAnalyticsRecipeType(profileId: String, slot: Int): String {
        if (slot in 1..5) return "quick_slot"
        val item = controlledCurveLibrary().find(profileId)
        return when {
            item?.sequenceDocument?.mode == CurveSequenceDocument.Mode.AUTO_POUR -> "pour_over"
            item?.sequenceDocument != null -> "custom_sequence"
            item?.customDocument?.isAdvancedMode == true -> "custom_advanced"
            item?.customDocument != null -> "custom_single"
            item?.factoryCurve != null -> "factory"
            else -> "captured"
        }
    }

    private fun resolveAnalyticsStepCount(profile: CurveProfile, item: CurveLibraryItem?): Int =
        item?.sequenceDocument?.let { sequenceController?.runs?.size ?: it.buildRuns().size }
            ?: item?.advancedProfile?.stages?.size
            ?: item?.factoryCurve?.segmentCount
            ?: profile.parameters.segmentCount

    private fun emitAnalyticsBrewFinished(
        shotId: String,
        durationSec: Double,
        entryReason: String?,
        appFallbackStopReason: String?,
        aborted: Boolean,
        finalWeightHundredthsGram: Int?,
        overrideStepCount: Int? = null,
    ) {
        val payload = brewAnalyticsTracker.consumeFinish(
            shotId = shotId,
            durationSec = durationSec,
            entryReason = entryReason,
            appFallbackStopReason = appFallbackStopReason,
            aborted = aborted,
            finalWeightHundredthsGram = finalWeightHundredthsGram,
            overrideStepCount = overrideStepCount,
        ) ?: return
        analyticsOrNull?.trackBrewFinished(
            durationSec = payload.durationSec,
            manualEarlyStop = payload.manualEarlyStop,
            aborted = payload.aborted,
            rawStopReason = payload.rawStopReason,
            reachedTargetWeight = payload.reachedTargetWeight,
            stepCount = payload.stepCount,
        )
    }

    val coffeeDownlinkSnapshot: CoffeeDownlinkSnapshot
        get() = downlinkRecovery.snapshot
    val coffeeDownlinkStartUnresponsive: Boolean
        get() = downlinkRecovery.snapshot.isStartUnresponsive
    val coffeeDownlinkControlUnresponsive: Boolean
        get() = downlinkRecovery.snapshot.isControlUnresponsive || hub?.coffeeDownlinkUnresponsive == true
    val coffeeDownlinkReconnectedNotice: Boolean
        get() = downlinkRecovery.snapshot.showReconnectedNotice
    val coffeeDownlinkCleanupReconnecting: Boolean
        get() = downlinkRecovery.snapshot.pendingReconnectAfterCleanup

    fun dismissDownlinkReconnectedNotice() {
        downlinkRecovery.dismissReconnectedNotice()
    }

    private fun isDownlinkMachineAwakeIdle(now: Long): Boolean {
        if (coffeeDownlinkControlUnresponsive) return false
        val idle = LiveTelemetry.machine(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, now) as? IdleTelemetry
            ?: return false
        return idle.sleepStateRaw == 0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)
    }

    private fun downlinkProbeGuardContext(
        expectedHub: NativeDeviceHub,
        expectedGeneration: Long,
    ): CoffeeDownlinkProbeGuard.Context = CoffeeDownlinkProbeGuard.Context(
        sameHub = hub === expectedHub,
        sameGeneration = expectedHub.coffeeGeneration == expectedGeneration,
        coffeeState = snapshot.coffeeState,
        downlinkControlUnresponsive = coffeeDownlinkControlUnresponsive,
        shotState = shotState,
        manualShotActive = manualShotActive,
        brewPreparationActive = brewPreparation.active,
        cupResetBusy = cupResetBusy,
        scheduleBusy = scheduleBusy,
        machineWriteRecoveryPending = hasBlockingMachineWriteRecovery,
        shotRecoveryPending = shotRecovery.pending,
        sleepNowState = sleepNowState,
        blockingSettingWriteState = blockingSettingWriteState,
    )

    private fun canAdmitDownlinkProbeNow(): Boolean {
        val current = hub ?: return false
        return CoffeeDownlinkProbeGuard.canAdmit(
            canProbeCoffeeDownlink = current.canProbeCoffeeDownlink,
            context = downlinkProbeGuardContext(current, current.coffeeGeneration),
        )
    }

    private fun canDispatchDownlinkProbe(expectedHub: NativeDeviceHub, expectedGeneration: Long): Boolean =
        CoffeeDownlinkProbeGuard.canDispatch(downlinkProbeGuardContext(expectedHub, expectedGeneration))

    private fun onMalformedCoffeeFrame(capturedAtMs: Long) {
        val gen = hub?.coffeeGeneration ?: return
        logs.record("coffee.downlink.malformed_frame", mapOf(
            "ownerId" to ownerId,
            "generation" to gen.toString(),
            "shotState" to shotState.name,
        ))
        downlinkRecovery.onMalformedCoffeeFrame(gen, capturedAtMs)
    }

    private fun tickDownlinkRecovery(now: Long) {
        val current = hub ?: return
        if (mock != null) return
        val sentAt = current.extraction.machineStartSentAtMs
        if (sentAt != null && sentAt != lastTrackedStartSentAtMs) {
            lastTrackedStartSentAtMs = sentAt
            downlinkRecovery.onStartCommandSent(current.coffeeGeneration, sentAt)
        } else if (sentAt == null) {
            lastTrackedStartSentAtMs = null
        }
        val actions = downlinkRecovery.tick(
            nowMs = now,
            coffeeState = snapshot.coffeeState,
            generation = current.coffeeGeneration,
            shotState = shotState,
            isMachineAwakeIdle = isDownlinkMachineAwakeIdle(now),
            isManualLeverActive = manualShotActive,
            canProbeNow = canAdmitDownlinkProbeNow(),
        )
        executeDownlinkActions(actions)
    }

    private fun onDownlinkShotSettled(now: Long) {
        val current = hub ?: return
        if (mock != null) return
        val actions = downlinkRecovery.onShotSettled(
            generation = current.coffeeGeneration,
            nowMs = now,
            coffeeState = snapshot.coffeeState,
            isMachineAwakeIdle = isDownlinkMachineAwakeIdle(now),
            isManualLeverActive = manualShotActive,
            canProbeNow = canAdmitDownlinkProbeNow(),
        )
        executeDownlinkActions(actions)
    }

    /** Explicit manual reconnect for coffee downlink recovery (Island / nav card / dialog). Never touches scale. */
    fun reconnectCoffeeForDownlinkRecovery(address: String? = null): RememberedCoffeeConnection {
        if (manualShotActive) return RememberedCoffeeConnection.BLOCKED
        analyticsOrNull?.trackMachineUnresponsive(
            firmwareVersion = coffeeFirmware?.toString() ?: lastKnownCoffeeFirmwareVersion,
            action = "retry_clicked",
            machinePhase = currentAnalyticsMachinePhase(),
        )
        if (mock != null) {
            downlinkRecovery.dismissReconnectedNotice()
            refreshMock(mock)
            return RememberedCoffeeConnection.STARTED
        }
        val actions = downlinkRecovery.onManualReconnectRequested(shotState, manualShotActive)
        val outcome = executeDownlinkActions(actions, explicitAddress = address) ?: RememberedCoffeeConnection.STARTED
        syncAnalyticsUnresponsiveShown()
        return outcome
    }

    private fun executeDownlinkActions(
        actions: List<CoffeeDownlinkAction>,
        explicitAddress: String? = null,
    ): RememberedCoffeeConnection? {
        var result: RememberedCoffeeConnection? = null
        for (action in actions) {
            when (action) {
                CoffeeDownlinkAction.StartReadOnlyProbe -> {
                    val current = hub ?: continue
                    val probeGen = current.coffeeGeneration
                    logs.record("coffee.downlink.probe.start", mapOf(
                        "ownerId" to ownerId,
                        "generation" to probeGen.toString(),
                        "trigger" to downlinkRecovery.snapshot.trigger.name,
                    ))
                    current.probeCoffeeDownlink(
                        timeoutMs = CoffeeDownlinkRecovery.PROBE_TIMEOUT_MS,
                        beforeDispatch = { canDispatchDownlinkProbe(current, probeGen) },
                    ) { opResult ->
                        val outcome = when {
                            opResult is OperationResult.Success -> CoffeeDownlinkProbeOutcome.REPLIED_OK
                            opResult is OperationResult.Unknown -> CoffeeDownlinkProbeOutcome.TIMED_OUT
                            opResult is OperationResult.Cancelled && opResult.reason == "machine active" ->
                                CoffeeDownlinkProbeOutcome.ABORTED_ACTIVE
                            else -> CoffeeDownlinkProbeOutcome.CANCELLED_OR_OTHER
                        }
                        logs.record("coffee.downlink.probe.result", mapOf(
                            "ownerId" to ownerId,
                            "generation" to probeGen.toString(),
                            "outcome" to outcome.name,
                        ))
                        executeDownlinkActions(downlinkRecovery.onProbeResult(probeGen, outcome))
                    }
                }
                CoffeeDownlinkAction.CancelReadOnlyProbe -> {
                    hub?.cancelCoffeeDownlinkProbe("machine active")
                }
                CoffeeDownlinkAction.ExecuteBoundedAutoReconnect -> {
                    val target = explicitAddress ?: resolveCoffeeAddressForDownlinkReconnect()
                    val outcome = dispatchDownlinkCoffeeReconnect(target, automatic = true)
                    logs.record("coffee.downlink.auto_reconnect", mapOf(
                        "ownerId" to ownerId,
                        "result" to outcome.name,
                    ))
                    if (outcome != RememberedCoffeeConnection.STARTED) {
                        downlinkRecovery.onAutoReconnectStartRejected()
                    }
                }
                CoffeeDownlinkAction.BeginStopCleanupThenManualReconnect -> {
                    logs.record("coffee.downlink.manual_reconnect_cleanup", mapOf(
                        "ownerId" to ownerId,
                        "shotState" to shotState.name,
                    ))
                    event(ResourceMessage(R.string.downlink_reconnecting_cleanup_notice), "coffee.downlink.cleanup")
                    stopShot()
                    result = RememberedCoffeeConnection.STARTED
                }
                CoffeeDownlinkAction.ExecuteManualReconnectNow -> {
                    val target = explicitAddress ?: resolveCoffeeAddressForDownlinkReconnect()
                    val outcome = dispatchDownlinkCoffeeReconnect(target, automatic = false)
                    logs.record("coffee.downlink.manual_reconnect", mapOf(
                        "ownerId" to ownerId,
                        "result" to outcome.name,
                    ))
                    if (outcome != RememberedCoffeeConnection.STARTED) {
                        downlinkRecovery.onManualReconnectStartRejected()
                    }
                    result = outcome
                }
            }
        }
        syncAnalyticsUnresponsiveShown()
        return result
    }

    private fun resolveCoffeeAddressForDownlinkReconnect(): String? =
        hub?.coffeeAddress
            ?: recentReadyCoffeeAddress
            ?: lastAttemptedCoffeeAddress
            ?: getSharedPreferences("devices", MODE_PRIVATE).getString("coffee", null)

    private fun dispatchDownlinkCoffeeReconnect(
        address: String?,
        automatic: Boolean,
    ): RememberedCoffeeConnection {
        if (address.isNullOrBlank()) return RememberedCoffeeConnection.PASSWORD_REQUIRED
        if (isFirmwareVmActive && address.equals(MockFirmwareVm.COFFEE_ADDRESS, ignoreCase = true)) {
            if (!coffeeConnectionAllowed(address, automatic = automatic)) return RememberedCoffeeConnection.BLOCKED
            downlinkExpectedReconnectDisconnect = true
            val started = startCoffeeConnection(
                address = address,
                password = CoffeeConnectionGuidance.FACTORY_DEFAULT_PASSWORD,
                remembered = true,
                automatic = automatic,
                preserveUplinkOnSyncTimeout = true,
            )
            if (!started) downlinkExpectedReconnectDisconnect = false
            return if (started) RememberedCoffeeConnection.STARTED else RememberedCoffeeConnection.BLOCKED
        }
        downlinkExpectedReconnectDisconnect = true
        val outcome = connectRememberedCoffee(
            address = address,
            automatic = automatic,
            preserveUplinkOnSyncTimeout = true,
        )
        if (outcome != RememberedCoffeeConnection.STARTED) {
            downlinkExpectedReconnectDisconnect = false
        }
        return outcome
    }

    private val watchShot = object : Runnable {
        override fun run() {
            observeTare()
            autoRecoverUnknownReadbacks()
            checkPendingIdleFreshStartTimeout(elapsedNow())
            if (mock == null && mockExtractionOwner == null) {
                advanceHotSwitch(elapsedNow())
                advanceSequence(elapsedNow())
                evaluatePassiveScale(elapsedNow())
            }
            val current = shotState
            if (current in setOf(ExtractionState.ENDED_OBSERVED, ExtractionState.IDLE, ExtractionState.OUTCOME_UNKNOWN)) {
                hotSwitchController?.stopOrAbort()
            }
            val historyState = if (v2SettingEvidence && mock == null)
                ExtractionStartObservationPresentation.displayState(current, shotStartObservation,
                    requiresStartObservation = true, legacyFlowObserved = false)
            else current
            if (current == ExtractionState.OUTCOME_UNKNOWN && current != lastShotState) series.interruptElapsed()
            if (historyState != lastHistoryState) {
                lastHistoryState = historyState
                val weight = when (historyState) {
                    ExtractionState.ENDED_OBSERVED -> ScaleBusinessReading.terminalWeight(
                        snapshot.scaleObservation, snapshot.scaleState, elapsedNow(), terminalWeightTracker,
                    )
                    else -> null
                }
                val timing = if (current == ExtractionState.OUTCOME_UNKNOWN ||
                    current == ExtractionState.ENDED_OBSERVED || current == ExtractionState.IDLE)
                    currentTimingEvidence() else null
                val recordedStopReason = stopReason
                runCatching { history?.transition(historyState, recordedStopReason, weight, timing = timing) }
                    .onFailure { event(ResourceMessage(R.string.service_shot_history_failed), "shot.history_error") }
                val label = if (current == ExtractionState.RUNNING || current == ExtractionState.STARTING)
                    ExtractionStartObservationPresentation.label(shotStartObservation) else null
                val stateLabel = ExtractionStartObservationPresentation.stateLabel(historyState)
                val message = if (v2SettingEvidence && !BuildConfig.BLE_SAME_ID_QA) ResourceMessage(
                    when (label) {
                        R.string.extraction_start_sent_waiting -> R.string.extraction_start_sent_guidance
                        R.string.extraction_start_not_confirmed -> R.string.extraction_start_not_confirmed
                        else -> stateLabel
                    })
                else ResourceMessage(R.string.service_event_shot_state, ResourceMessage(label ?: stateLabel))
                event(message, "shot.state")
            }
            if (current != lastShotState) {
                val previous = lastShotState
                lastShotState = current
                if (current == ExtractionState.ENDED_OBSERVED || current == ExtractionState.IDLE) {
                    finishSeries(current == ExtractionState.ENDED_OBSERVED)
                    val originalOwner=appRecoveryOwner
                    val shotRecordCleared=if(originalOwner==null) !shotRecovery.pending else
                        hub === originalOwner.hub && snapshot.coffeeState==DeviceState.READY && !manualShotActive &&
                            hub?.coffeeAddress?.equals(originalOwner.address,ignoreCase=true)==true &&
                            shotRecovery.clear(originalOwner.shot)
                    if(shotRecordCleared)appRecoveryOwner=null
                    if (!shotRecordCleared)
                        manualSafetyResource = R.string.service_event_shot_clear_failed
                    if (current == ExtractionState.ENDED_OBSERVED && shotRecordCleared && brewWaitShotStarted &&
                        machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
                        machineWriteRecovery.matchesDevice(hub?.coffeeAddress)) {
                        if (!machineWriteRecovery.clear(originalOwner?.machine))
                            event(ResourceMessage(R.string.service_event_preheat_clear_failed), "brew_wait.recovery_clear_failed")
                        brewWaitShotStarted = false
                    } else if (current == ExtractionState.IDLE && brewWaitShotStarted) {
                        brewWaitShotStarted = false
                    }
                }
                if (current == ExtractionState.OUTCOME_UNKNOWN) {
                    brewWaitShotStarted = false
                    saveSeriesCheckpoint(force = true)
                    finishBrewFeedback(false)
                    series.activeShotId?.let { unknownId ->
                        val entry = history?.entries?.firstOrNull { it.id == unknownId }
                        val dur = entry?.observedMachineElapsedSeconds?.toDouble()
                            ?: ((entry?.observedSampleCoverageMs ?: entry?.elapsedMs)?.div(1000.0))
                            ?: 0.0
                        emitAnalyticsBrewFinished(
                            shotId = unknownId,
                            durationSec = dur,
                            entryReason = entry?.reason,
                            appFallbackStopReason = stopReason,
                            aborted = true,
                            finalWeightHundredthsGram = null,
                        )
                    }
                }
                if (fixtureShotEffects==null && !appVisibility.visible && !ShotGate.active(current) && !manualShotActive) hub?.background()
                if (previous == ExtractionState.STARTING && current == ExtractionState.IDLE &&
                    stopReason == io.openhoyi.session.StopReason.TARE_UNCONFIRMED.name)
                    event(ResourceMessage(if (tareState in setOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO))
                        R.string.service_event_tare_cancelled_waiting else R.string.service_event_tare_unconfirmed), "shot.preflight_failed")
                if (previous == ExtractionState.STARTING && current == ExtractionState.IDLE &&
                    stopReason == io.openhoyi.session.StopReason.START_CONDITIONS_CHANGED.name)
                    event(ResourceMessage(R.string.service_event_conditions_changed), "shot.conditions_changed")
                if (current in setOf(ExtractionState.ENDED_OBSERVED, ExtractionState.IDLE, ExtractionState.OUTCOME_UNKNOWN)) {
                    onDownlinkShotSettled(elapsedNow())
                }
                refreshSafetyNotification()
            }
            tickDownlinkRecovery(elapsedNow())
            if(fixtureShotEffects==null)handler.postDelayed(this, 100)
        }
    }

    /** Invalidates UI stability even if a disconnect/reconnect occurs between page refreshes. */
    private val scaleTrend = ScaleTrendWindow()
    private var mockScaleVisualObservationSerial = 0L
    /** Only the selected adapter's live observation is eligible in production. */
    internal fun settingsScaleBatteryAt(now: Long): Int? {
        val current = snapshot
        val sample = current.scaleObservation
        val state = current.scaleState
        return if (BuildConfig.MOCK_MODE && mockScaleVisualInput.isInstalled) {
            // The opt-in visual fixture strips live transport/control claims before injecting.
            LiveTelemetry.observedBattery(sample, state, now, io.openhoyi.protocol.ScaleEvidence.LIVE_READ_ONLY)
        } else if (BuildConfig.MOCK_MODE && !isFirmwareVmActive && mock != null) {
            LiveTelemetry.observedBattery(sample, state, now, io.openhoyi.protocol.ScaleEvidence.OFFLINE_CANDIDATE)
        } else {
            LiveTelemetry.scaleBattery(hub?.scaleProtocolId, sample, state, now)
        }
    }
    internal fun scaleBatteryAt(now: Long): Int? = settingsScaleBatteryAt(now)
    internal fun setMockScaleBatteryState(connected: Boolean, batteryPercent: Int?) {
        if (!BuildConfig.MOCK_MODE) return
        val runtime = mock ?: return
        runtime.scaleConnected = connected
        runtime.scaleBatteryPercent = if (connected) batteryPercent?.takeIf { it in 0..100 } else null
        refreshMock(runtime)
    }
    internal fun mockScaleBatteryPercent(): Int? = if (BuildConfig.MOCK_MODE) mock?.scaleBatteryPercent else null
    internal fun isMockScaleConnected(): Boolean = if (BuildConfig.MOCK_MODE) mock?.scaleConnected == true else false
    internal fun scaleTrendAt(now: Long): List<ScaleTrendWindow.Point> = scaleTrend.points(now)
    private var scaleConnectionEpoch = 0L
    private var scaleObservationSerial = 0L
    private var manualSoftwareTareOffsetHundredthsGram: Int? = null
    private var lastSyncedPassiveSoftwareBaselineGen = 0
    val manualSoftwareTareActive: Boolean
        get() = manualSoftwareTareOffsetHundredthsGram != null &&
            snapshot.scaleState == DeviceState.READY &&
            snapshot.scaleCapabilities?.let { !it.tare && it.softwareTare } == true
    internal fun displayScaleObservation(observation: ScaleObservation? = snapshot.scaleObservation): ScaleObservation? {
        val obs = observation ?: return null
        val offset = manualSoftwareTareOffsetHundredthsGram
            ?.takeIf { !obs.capabilities.tare && obs.capabilities.softwareTare }
            ?: return obs
        return obs.copy(hundredthsGram = obs.hundredthsGram - offset)
    }
    private val beanDoseCapture = BeanDoseCapturePolicy()
    internal fun resetBeanDoseCapture() = beanDoseCapture.reset()
    internal fun beanDoseCaptureAt(now: Long): Int? {
        if (BuildConfig.MOCK_MODE || manualShotActive ||
            !io.openhoyi.session.DeviceConnectionGate.mayChangeScale(shotState) ||
            tareState in setOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO)) {
            beanDoseCapture.reset(); return null
        }
        return beanDoseCapture.update(scaleConnectionEpoch,
            LiveTelemetry.scale(snapshot.scaleObservation, snapshot.scaleState, now), now)
    }
    private fun onScaleObservation(observation: ScaleObservation) {
        scaleObservationSerial++
        if (BuildConfig.MOCK_MODE && mockScaleVisualInput.isInstalled) mockScaleVisualObservationSerial++
        scaleTrend.observe(displayScaleObservation(observation), snapshot.scaleState, elapsedNow())
        snapshot = snapshot.copy(scaleObservation = observation, scaleCapabilities = observation.capabilities)
        // Consume every notification, not just the last frame at the UI refresh.
        val now = elapsedNow()
        if (shotState in setOf(ExtractionState.RUNNING, ExtractionState.STOP_REQUESTED) || passiveShot.active) {
            ScaleBusinessReading.live(observation, snapshot.scaleState, now)
                ?.let(terminalWeightTracker::record)
        }
        val hs = hotSwitchController?.takeIf { it.active }
        if (hs != null && shotState == ExtractionState.RUNNING) {
            hs.onRunningStarted(now)
            // Real BLE and Mock share the exact same confirmed-baseline readout pipeline (no raw-frame fallback).
            if (snapshot.scaleState == DeviceState.READY &&
                io.openhoyi.session.ScaleReadingPolicy.isFresh(observation.hundredthsGram, observation.receivedAtMs, now)) {
                hs.observeScaleHeartbeat(now)
            }
            val beverage = extractionScaleValue(now).confirmedBeverageSample()
            if (beverage != null && hs.observeBeverageWeight(beverage, now)) {
                advanceHotSwitch(now)
            }
        }
        beanDoseCaptureAt(now)
        evaluatePassiveScale(now)
    }
    fun requestCoffeeRecoverySoon(){if(!BuildConfig.MANUAL_REAL_BLE_EXISTING_ID && appVisibility.visible)hub?.requestCoffeeRecoverySoon()}
    private fun onDeviceState(role: DeviceRole, state: DeviceState) {
        val prevCoffeeState = snapshot.coffeeState
        val prevScaleState = snapshot.scaleState
        val wasUnresponsiveBeforeReady = coffeeDownlinkControlUnresponsive ||
            coffeeDownlinkStartUnresponsive ||
            downlinkRecovery.snapshot.phase == io.openhoyi.session.CoffeeDownlinkPhase.AUTO_RECONNECTING
        if (role == DeviceRole.COFFEE && state != DeviceState.READY) {
            // An active planned reconnect carries its own display identity. No completed alias
            // survives a later physical disconnect, even if the address reconnects again.
            boilerDisplayRebound = null
            settleLeverWriteUnknown()
        }

        if(state==DeviceState.READY)selectingDevice=false
        if (role == DeviceRole.BOOKOO && state == DeviceState.READY) {
            advancedScaleDisconnectAlert = false
        }
        if (role == DeviceRole.BOOKOO && state != DeviceState.READY) {
            manualSoftwareTareOffsetHundredthsGram = null
            mockScaleProof = null
            scaleConnectionEpoch++; beanDoseCapture.reset()
            terminalWeightTracker.reset()
            scaleTrend.observe(null, state, elapsedNow())
            if (passiveScaleTare.active) passiveScaleTare.onScaleDisconnected()
            if (rightLeverAuto.active) {
                rightLeverAuto.onScaleDisconnected()
                activeShotTargetHundredthsGram = null
                extractionScaleReadout.clearTarget()
            }
            val hs = hotSwitchController?.takeIf { it.active }
            if (hs != null) {
                val action = hs.onScaleDisconnected()
                if (action is HotSwitchExecutionController.Action.Stop) {
                    advancedScaleDisconnectAlert = true
                    dispatchHotSwitchStop(action.stopReason)
                }
            }
        }
        snapshot = if (role == DeviceRole.COFFEE) {
            if (state != DeviceState.READY) {
                settingsReadbackGapAt = null
                clearPendingIdleFreshStart()
                splitWeek?.let(::markSplitUnknown)
                splitBoiler?.let(::markSplitUnknown)
                finishBrewFeedback(false)
                saveSeriesCheckpoint(force = true)
                writeDisconnection.apply(MachineWriteDisconnection.Samples(settingsSampleSerial,
                    cupSettingsSerial,cupIdleSerial,firstSleepSerial,secondSleepSerial,sleepSampleSerial))
                recoveryAfterBrewWaitIdleSerial = maxOf(recoveryAfterBrewWaitIdleSerial, idleSampleSerial)
                recoveryAfterSleepSerial = maxOf(recoveryAfterSleepSerial, sleepSampleSerial)
                recoveryAfterSettingsSerial = maxOf(recoveryAfterSettingsSerial, settingsSampleSerial)
                recoveryAfterIdleSerial = maxOf(recoveryAfterIdleSerial, cupIdleSerial)
                recoveryAfterFirstSleepSerial = maxOf(recoveryAfterFirstSleepSerial, firstSleepSerial)
                recoveryAfterSecondSleepSerial = maxOf(recoveryAfterSecondSleepSerial, secondSleepSerial)
            }
            if (state == DeviceState.DISCONNECTED || state == DeviceState.FAILED)
                snapshot.copy(coffeeState = state, coffee = null, coffeeAt = null,
                    alarmBits = null, alarmAt = null,
                    settings = null, settingsAt = null, sleepFirst = null, sleepSecond = null, sleepFirstAt = null, sleepSecondAt = null,
                    coffeeFailure = if (state == DeviceState.FAILED) hub?.coffeeFailure else null)
            else snapshot.copy(coffeeState = state, coffeeFailure = null)
        } else if (state != DeviceState.READY) {
            val nonGram = if (state == DeviceState.SYNCHRONIZING || state == DeviceState.FAILED) hub?.scaleNonGramUnit else null
            snapshot.copy(scaleState = state, scaleObservation = null, scaleCapabilities = null, scaleNonGramUnit = nonGram)
        }
        else snapshot.copy(
            scaleState = state,
            scaleCapabilities = hub?.scaleCapabilities ?: snapshot.scaleCapabilities,
            scaleNonGramUnit = null,
        )
        if (role == DeviceRole.BOOKOO && state == DeviceState.READY) {
            val scaleTicket = hub?.scaleConnectionTicket
            if (prevScaleState != DeviceState.READY &&
                (scaleTicket == null || scaleTicket != lastAnalyticsScaleTicket)
            ) {
                lastAnalyticsScaleTicket = scaleTicket
                analyticsOrNull?.trackScaleConnected(
                    protocolId = hub?.scaleProtocolId,
                    capabilities = hub?.scaleCapabilities ?: snapshot.scaleCapabilities,
                    isAutoReconnect = hub?.scaleLastConnectAutomatic == true,
                )
            }
        }
        if (role == DeviceRole.COFFEE) when (state) {
            DeviceState.READY -> {
                boilerDisplayRebound = boilerDisplayRebound?.takeIf { rebound ->
                    hub?.coffeeGeneration == rebound.generation && hub?.coffeeAddress.equals(rebound.address, true)
                }
                val devicePrefs = getSharedPreferences("devices", MODE_PRIVATE)
                val isFirstPair = !devicePrefs.getBoolean("coffeeEverConnected", false) &&
                    devicePrefs.getString("coffee", null).isNullOrBlank()
                hub?.coffeeAddress?.let { address ->
                    recentReadyCoffeeAddress=address
                    if(!devicePrefs.edit()
                            .putString("coffee",address)
                            .putBoolean("coffeeEverConnected",true)
                            .commit())
                        event(ResourceMessage(R.string.service_event_credential_save_failed),"coffee.address_save_failed")
                }
                coffeeFirmware?.toString()?.let { lastKnownCoffeeFirmwareVersion = it }
                val coffeeGen = hub?.coffeeGeneration
                if (prevCoffeeState != DeviceState.READY &&
                    (coffeeGen == null || coffeeGen != lastAnalyticsCoffeeGeneration)
                ) {
                    lastAnalyticsCoffeeGeneration = coffeeGen
                    analyticsOrNull?.trackMachineConnected(
                        firmwareVersion = coffeeFirmware?.toString() ?: lastKnownCoffeeFirmwareVersion,
                        isFirstPair = isFirstPair,
                    )
                }
                pendingCoffeeCredential?.let { credential ->
                    credential.passwordToSave(hub?.coffeeAddress, state)?.let { password ->
                        if (!coffeeCredentials.save(credential.address, password))
                            event(ResourceMessage(R.string.service_event_credential_save_failed), "coffee.credential_save_failed")
                    }
                    coffeeCredentialRetries.connectionState(credential.address, state, credential.remembered)
                    pendingCoffeeCredential = null
                }
                downlinkExpectedReconnectDisconnect = false
                val uplinkDegraded = hub?.coffeeDownlinkUnresponsive == true
                val freshSettingsHandshake = !uplinkDegraded && hub?.coffeeSettingsObservedAtMs != null
                downlinkRecovery.onCoffeeConnectedReady(
                    generation = hub?.coffeeGeneration ?: 0L,
                    freshSettingsHandshake = freshSettingsHandshake,
                    uplinkOnlyDegraded = uplinkDegraded,
                )
                if (wasUnresponsiveBeforeReady &&
                    !coffeeDownlinkControlUnresponsive &&
                    !coffeeDownlinkStartUnresponsive
                ) {
                    analyticsUnresponsiveShown = false
                    analyticsOrNull?.trackMachineUnresponsive(
                        firmwareVersion = coffeeFirmware?.toString() ?: lastKnownCoffeeFirmwareVersion,
                        action = "recovered",
                        machinePhase = currentAnalyticsMachinePhase(),
                    )
                } else {
                    syncAnalyticsUnresponsiveShown()
                }
                if (uplinkDegraded) {
                    logs.record("coffee.downlink.control_unresponsive", mapOf(
                        "ownerId" to ownerId,
                        "generation" to (hub?.coffeeGeneration ?: 0L).toString(),
                    ))
                }
            }
            DeviceState.FAILED, DeviceState.UNSUPPORTED -> {
                pendingCoffeeCredential?.let { credential ->
                    coffeeCredentialRetries.connectionState(credential.address, state, credential.remembered)
                    pendingCoffeeCredential = null
                }
                downlinkExpectedReconnectDisconnect = false
                if (state == DeviceState.FAILED) {
                    downlinkRecovery.onCoffeeDisconnectedOrFailed(
                        generation = hub?.coffeeGeneration ?: 0L,
                        isExpectedReconnectTransition = false,
                    )
                    syncAnalyticsUnresponsiveShown()
                    if (downlinkRecovery.snapshot.isControlUnresponsive) {
                        hub?.suppressFastCoffeeRecovery(elapsedNow())
                    }
                }
            }
            DeviceState.DISCONNECTED -> {
                val expected = downlinkExpectedReconnectDisconnect
                downlinkRecovery.onCoffeeDisconnectedOrFailed(
                    generation = hub?.coffeeGeneration ?: 0L,
                    isExpectedReconnectTransition = expected,
                )
                syncAnalyticsUnresponsiveShown()
            }
            else -> Unit
        }
        if (role == DeviceRole.COFFEE && state != DeviceState.READY) {
            if (fixtureShotEffects == null && state in setOf(DeviceState.DISCONNECTED, DeviceState.FAILED)) {
                waterTankMeter.onDisconnected(hub?.coffeeAddress ?: recentReadyCoffeeAddress, elapsedNow())
            }
            replacePendingPreheatFollowUp(null)
            syncPreheatBackgroundGuard(preheatActive = false)
            temperatureWrite.disconnected(settingsSampleSerial)
            boilerTargetSteps.sessionChanged(null)
            routineSettingQueue.sessionChanged(null)
        }
        // The controller consumes idle synchronously; a link loss between that proof and
        // watchShot finalization cannot undo it. A passive cup has its own end boundary.
        if (role == DeviceRole.COFFEE && state != DeviceState.READY)
            series.interruptElapsed(endAlreadyObserved = shotState == ExtractionState.ENDED_OBSERVED && !manualShotActive)
        if (role == DeviceRole.COFFEE && state != DeviceState.READY &&
            passiveShot.disconnected() == PassiveShotDetector.Event.Interrupted) {
            brewWaitPassiveShotStarted = false
            passiveBrewWaitOwner = null
            resetRightLeverAutoState(clearSnapshot = false)
            val committed = passiveCommitted
            passiveCommitted = false
            markManualTerminal(if (committed) ManualShotPresentationGate.Outcome.UNKNOWN
                else ManualShotPresentationGate.Outcome.DISCARDED)
            manualPresentation.disconnected(requireIdle = committed, points = terminalManualPoints())
            if (committed) {
                passiveHistoryId?.let { id ->
                    runCatching { history?.abandon(id, "连接中断", timing = currentTimingEvidence()) }
                        .onFailure { event(ResourceMessage(R.string.service_event_manual_history_failed), "shot.history_error") }
                }
                passiveHistoryId = null
                passiveArmedRecovery = false
                passiveMayClearRecovery = false
                passiveRecoveryOwner = null
                saveSeriesCheckpoint(force = true)
                finishSeries(false)
                manualSafetyResource = R.string.service_event_manual_disconnect_warning
                event(ResourceMessage(R.string.service_event_manual_unknown), "shot.passive_unknown")
            } else {
                // A short passive water release was never a cup: close its provisional series
                // without confirming an end, abandoning history or raising a recovery warning.
                discardPassiveSeries(requireDeviceMatch = false, observedEnd = false)
            }
            passiveScaleTare.reset()
        }
        event("${getString(if (role == DeviceRole.COFFEE) R.string.home_coffee else R.string.home_scale)}: ${state.name}")
        if (role == DeviceRole.COFFEE) refreshSafetyNotification()
    }

    private fun onCoffeeFrame(frame: HoyiMessage) = onCoffeeFrame(frame, elapsedNow())

    private fun onCoffeeFrame(frame: HoyiMessage, receivedAtMs: Long) {
        if (fixtureShotEffects == null) {
            val wtAddr = if (mock != null) mockNearbyCoffee else hub?.coffeeAddress ?: recentReadyCoffeeAddress
            val wtGen = if (mock != null) 1L else hub?.coffeeGeneration ?: 0L
            val hsActive = hotSwitchController?.active == true
            if (wtAddr != null) {
                waterTankMeter.observeRawFrame(
                    address = wtAddr,
                    generation = wtGen,
                    frame = frame,
                    nowElapsedMs = receivedAtMs,
                    deferToHotSwitch = hsActive && frame is ExtractionTelemetry,
                )
            }
        }
        if (frame is io.openhoyi.protocol.ExtractionTelemetry && (frame.valveOpen || frame.brewWait))
            interruptUpdateInstallation()
        snapshot = when (frame) {
            is Settings -> {
                hub?.coffeeAddress?.let { address ->
                    lastKnownCoffeeCompensation.record(address, frame.brewCompensationTenthsC)
                }
                observeCupCount(frame)
                if (acceptsSettingEvidence(temperatureWrite.change,temperatureSettingEvidence,frame)) {
                    temperatureWrite.observe(hub?.coffeeAddress,settingsSampleSerial+1,frame)?.let { result ->
                        if(result == SettingsWriteTracker.State.CONFIRMED)
                            event(ResourceMessage(R.string.service_event_setting_confirmed), "settings.temperature_observed",
                                display = !v2SettingEvidence)
                        else if(result == SettingsWriteTracker.State.RECONCILED)
                            event(ResourceMessage(R.string.service_event_setting_reconciled), "settings.temperature_different")
                    }
                }
                settingsSampleSerial++
                if(observeOrdinarySettings(frame) || observeSplitBoiler(frame)) refreshSafetyNotification()
                if(!lastSettingWasTemperature && settingsWrite.state in setOf(SettingsWriteTracker.State.CONFIRMED,SettingsWriteTracker.State.RECONCILED) &&
                    !machineWriteRecovery.pending) {
                    val current = hub
                    boilerFallback?.takeIf { it.used && current != null && current === it.hub &&
                        current.coffeeGeneration == it.generation + 1 && current.coffeeAddress.equals(it.address, true) }
                        ?.let { rebound -> rebound.displayIdentity?.let { identity ->
                            boilerDisplayRebound = BoilerDisplayRebound(rebound.address, rebound.generation + 1, identity)
                        } }
                    boilerFallback=null
                    hub?.completeBoilerReadbackRecovery()
                }
                // Authentication may adopt an earlier received frame after GATT completion.
                // Preserve its receipt time; an absent native observation is not fresh evidence.
                noteSettingsReadbackGap(receivedAtMs)
                snapshot.copy(settings = frame, settingsAt = if(mock!=null) elapsedNow()
                    else hub?.coffeeSettingsObservedAtMs)
            }
            is SleepPart -> {
                noteSettingsReadbackGap(receivedAtMs)
                if (frame.firstDaySundayIndex == 0) {
                    firstSleepSerial++
                    snapshot = snapshot.copy(sleepFirst = frame, sleepFirstAt = receivedAtMs, sleepSecondAt = null)
                } else {
                    secondSleepSerial++
                    snapshot = snapshot.copy(sleepSecond = frame, sleepSecondAt = receivedAtMs)
                }
                val qualifies=if (!v2SettingEvidence) true else livePassive(PassiveKind.WEEKLY)?.let { request ->
                    val first=request.hub.latestNativeWeeklyFirst
                    val second=request.hub.latestNativeWeeklySecond
                    first?.value === snapshot.sleepFirst && second?.value === frame &&
                        request.cut?.weeklyPair(first,second,elapsedNow()) != null
                }==true
                if (observeSplitWeek(frame)) refreshSafetyNotification()
                val sameConnectionSchedule = !v2SettingEvidence || livePassive(PassiveKind.WEEKLY)?.let {
                    it.source === it.hub.coffeeReadbackCursor?.source
                } == true
                if (qualifies && OrdinaryWriteReadback.schedule(scheduleWrite,machineWriteRecovery,sleepScheduleFresh,
                        firstSleepSerial,secondSleepSerial,snapshot.sleepFirst,snapshot.sleepSecond,
                        { machineWriteRecovery.clear(scheduleRecoveryOwner) },
                        allowSameConnectionMatch = sameConnectionSchedule) { feedback ->
                    when(feedback) {
                        OrdinaryWriteReadback.Event.CONFIRMED -> event(ResourceMessage(R.string.service_write_schedule_confirmed), "sleep_schedule.confirmed")
                        OrdinaryWriteReadback.Event.RECONCILED -> event(ResourceMessage(R.string.service_event_schedule_reconciled), "sleep_schedule.reconciled")
                        OrdinaryWriteReadback.Event.CLEAR_FAILED -> event(ResourceMessage(R.string.service_write_schedule_clear_failed), "sleep_schedule.recovery_clear_failed")
                    }
                }) refreshSafetyNotification()
                snapshot
            }
            is IdleTelemetry -> {
                settingsReadbackGapAt = null
                observeCupCount(frame)
                sleepSampleSerial++
                val now=elapsedNow()
                val sleepEvidence=livePassive(PassiveKind.SLEEP)?.let { it.cut?.idle(it.hub.latestNativeIdle,frame,now) }==true
                if ((!v2SettingEvidence || sleepEvidence) &&
                    OrdinaryWriteReadback.sleep(sleepNow,machineWriteRecovery,sleepSampleSerial,frame.sleepStateRaw,{ machineWriteRecovery.clear(sleepRecoveryOwner) }) { feedback ->
                    when(feedback) {
                        OrdinaryWriteReadback.Event.CONFIRMED -> event(ResourceMessage(R.string.service_event_sleep_confirmed), "sleep.confirmed")
                        OrdinaryWriteReadback.Event.RECONCILED -> event(ResourceMessage(R.string.service_event_sleep_reconciled), "sleep.reconciled")
                        OrdinaryWriteReadback.Event.CLEAR_FAILED -> event(ResourceMessage(R.string.service_write_sleep_clear_failed), "sleep.recovery_clear_failed")
                    }
                }) refreshSafetyNotification()
                val currentSettings = snapshot.settings
                val prep=livePassive(PassiveKind.PREHEAT)
                val calibration=prep?.hub?.preheatSettingsBaseline
                val preheatEvidence=frame.sleepStateRaw==0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(frame.alarmBits) &&
                    calibration!=null && calibration.value === currentSettings &&
                    BrewSettingsEvidence.isAvailable(true,true,calibration.capturedAtMs,now) &&
                    prep?.let { it.token==brewPreparation.requestId && it.cut?.idle(it.hub.latestNativeIdle,frame,now)==true }==true
                if (currentSettings!=null) idleSampleSerial++
                if (currentSettings != null && (!v2SettingEvidence || preheatEvidence) && brewPreparation.observe(idleSampleSerial,
                        BrewPreparation.correctedTemperature(frame.brewTemperatureHundredthsC,
                            currentSettings.brewCompensationTenthsC))) {
                    event(ResourceMessage(R.string.service_event_preheat_ready), "brew_wait.ready")
                    analyticsOrNull?.trackPreheatAction(
                        action = "reached_target",
                        entry = analyticsPreheatEntry,
                        targetTempC = brewPreparation.targetC,
                    )
                }
                if (preheatBackgroundNotificationState == StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS) {
                    updatePreheatProgressNotification(displayOnly = true)
                }
                snapshot.copy(coffee = frame, coffeeAt = receivedAtMs,
                    alarmBits = frame.alarmBits, alarmAt = receivedAtMs)
            }
            is ExtractionTelemetry -> {
                settingsReadbackGapAt = null
                clearPendingIdleFreshStart()
                val wasStartUnresponsive = coffeeDownlinkStartUnresponsive
                executeDownlinkActions(
                    downlinkRecovery.onExtractionTelemetryObserved(hub?.coffeeGeneration ?: 0L, receivedAtMs),
                )
                if (wasStartUnresponsive && !coffeeDownlinkStartUnresponsive) {
                    analyticsUnresponsiveShown = false
                    analyticsOrNull?.trackMachineUnresponsive(
                        firmwareVersion = coffeeFirmware?.toString() ?: lastKnownCoffeeFirmwareVersion,
                        action = "recovered",
                        machinePhase = "brewing",
                    )
                }
                val now=elapsedNow()
                val prep=livePassive(PassiveKind.PREHEAT)
                if (prep!=null && prep.token==brewPreparation.requestId && !prep.machineWaiting &&
                    brewPreparation.state==BrewPreparation.State.WAITING_TEMP &&
                    prep.cut?.machineWaiting(prep.hub.latestNativeExtraction,frame,now)==true) {
                    prep.machineWaiting=true
                    val message = if(BuildConfig.BLE_SAME_ID_QA) R.string.service_event_preheat_machine_waiting
                        else R.string.service_preheat_observed_waiting_temperature
                    event(ResourceMessage(message), "brew_wait.machine_waiting")
                }
                snapshot.copy(coffee = frame, coffeeAt = receivedAtMs)
            }
            else -> snapshot
        }
        if (frame is Settings || frame is IdleTelemetry) clearStaleAutoPreheatResource()
        tryAutoClearMachineWriteRecovery(frame, receivedAtMs)
        val observedAt = snapshot.coffeeAt ?: elapsedNow()
        val now = elapsedNow()
        val currentFrame = passiveShot.active || mockExtractionOwner != null ||
            hub?.extraction?.acceptsDisplayFrameTime(receivedAtMs) == true
        observeExtractionScaleEndpoint(frame, receivedAtMs, now, currentFrame)
        if (frame is IdleTelemetry) {
            observeAppFeedbackEndCupCount(frame, receivedAtMs, now)
            if (frame.cupCount == 0 && cupReset.state == CupResetTracker.State.WAITING_ZERO)
                maybeRefreshCupResetSettings(frame)
            if (pendingIdleFreshStart != null && snapshot.coffeeState == DeviceState.READY &&
                TelemetryFreshness.isFresh(receivedAtMs, now)) {
                resumePendingIdleFreshStart()
            }
        }
        val appShotInProgress = shotState !in setOf(ExtractionState.IDLE, ExtractionState.ENDED_OBSERVED) ||
            lastShotState !in setOf(ExtractionState.IDLE, ExtractionState.ENDED_OBSERVED)
        val passiveEvents = if (snapshot.coffeeState == DeviceState.READY)
            passiveShot.observe(frame, observedAt, appShotInProgress) else emptyList()
        // The passive detector recognizes a cup on the second frame. Retain the scale value
        // from its actual first frame instead of substituting the newer snapshot at Started.
        if (!passiveShot.active && !appShotInProgress && frame is ExtractionTelemetry &&
            snapshot.coffeeState == DeviceState.READY && TelemetryFreshness.isFresh(receivedAtMs, now)) {
            passiveOpeningWeight = ExtractionScaleReadout.openingWeight(frame, receivedAtMs,
                snapshot.scaleObservation, snapshot.scaleState, scaleOrigin())
        }
        // Water is flowing now, so the realtime chart and navigation start at Started under a
        // provisional identity. Only Committed creates a history entry.
        passiveEvents.forEach { passiveEvent ->
            when (passiveEvent) {
                is PassiveShotDetector.Event.Started -> {
                    val previousRecovery = shotRecovery.pending
                    if (!previousRecovery) manualSafetyResource = null
                    val safetyBeforeArm = manualSafetyResource
                    val currentAddress = hub?.coffeeAddress
                    val armed = shotRecovery.arm(currentAddress)
                    passiveArmedRecovery = armed && !previousRecovery
                    passiveMayClearRecovery = armed &&
                        shotRecovery.mayClearAfterPassiveShot(previousRecovery, currentAddress)
                    passiveRecoveryOwner=if(passiveMayClearRecovery)shotRecovery.captureOwnership() else null
                    passiveArmFailed = !armed
                    passiveSafetyBeforeArm = if (armed) null else safetyBeforeArm
                    if (!armed)
                        manualSafetyResource = R.string.service_event_shot_record_failed
                    passiveCommitted = false
                    passiveHistoryId = null
                    // The cup began at the first observed frame; keep durable history aligned.
                    passiveStartedWallMs = System.currentTimeMillis() -
                        (observedAt - passiveEvent.first.atMs)
                    val provisionalId = java.util.UUID.randomUUID().toString()
                    val isRightLever = passiveEvent.kind == PassiveShotDetector.Kind.RIGHT_LEVER_AUTO
                    val sentSnapshot = if (isRightLever) leverStore.authoritativeSentFor(currentAddress)?.snapshot else null
                    passiveCurveId = when {
                        !isRightLever -> ShotHistory.MANUAL_CURVE_ID
                        sentSnapshot != null -> sentSnapshot.curveId
                        else -> ShotHistory.LEVER_AUTO_CURVE_ID
                    }
                    passiveSlot = if (isRightLever) ShotHistory.RIGHT_LEVER_SLOT else 6
                    consumeActivePreheatForPassiveShot(currentAddress)
                    resetRightLeverAutoState(clearSnapshot = true)
                    passiveScaleTare.begin(
                        id = provisionalId,
                        startedAtMs = passiveEvent.first.atMs,
                        initialElapsedSeconds = passiveEvent.first.frame.elapsedSeconds,
                        scaleReadyAtStart = snapshot.scaleState == DeviceState.READY &&
                            hub?.scaleCapabilities?.weight == true,
                        initialScaleEpoch = scaleConnectionEpoch,
                    )
                    if (isRightLever) {
                        rightLeverAutoSnapshot = sentSnapshot
                        val expectation = sentSnapshot?.let {
                            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(
                                it.frameHex, it.targetHundredthsGram, it.compensationHundredthsGram)
                        }
                        val scaleReadyAtStart = snapshot.scaleState == DeviceState.READY &&
                            hub?.scaleCapabilities?.supportsTargetWeight == true
                        rightLeverAuto.begin(
                            id = provisionalId,
                            startedAtMs = passiveEvent.first.atMs,
                            expectation = expectation,
                            initialElapsedSeconds = passiveEvent.first.frame.elapsedSeconds,
                            scaleReadyAtStart = scaleReadyAtStart,
                            initialScaleEpoch = scaleConnectionEpoch,
                        )
                        val mismatchFirst = rightLeverAuto.observeMachineFrame(passiveEvent.first.frame, passiveEvent.first.atMs)
                        val mismatchSecond = rightLeverAuto.observeMachineFrame(passiveEvent.second.frame, passiveEvent.second.atMs)
                        if (mismatchFirst != null || mismatchSecond != null) {
                            passiveCurveId = ShotHistory.LEVER_AUTO_CURVE_ID
                            rightLeverAutoSnapshot = null
                            event(ResourceMessage(R.string.lever_auto_status_mismatch), "lever_auto.mismatch")
                        }
                        activeShotTargetHundredthsGram = rightLeverAuto.targetHundredthsGram.takeIf { it > 0 }
                    } else {
                        activeShotTargetHundredthsGram = null
                    }
                    series.begin(provisionalId, passiveEvent.first.atMs, passiveCurveId, passive = true, slot = passiveSlot,
                        brewCompensationTenthsC = displayBrewCompensationTenthsC)
                    terminalWeightTracker.reset()
                    ScaleBusinessReading.live(snapshot.scaleObservation, snapshot.scaleState, passiveEvent.first.atMs)
                        ?.let(terminalWeightTracker::record)
                    extractionScaleReadout.begin(
                        provisionalId,
                        activeShotTargetHundredthsGram,
                        openingWeight = passiveOpeningWeight?.takeIf { it.frameAt == passiveEvent.first.atMs },
                        passiveOwner = passiveScaleReadoutOwner(provisionalId),
                    )
                    passiveOpeningWeight = null
                    observeExtractionScaleEndpoint(frame, receivedAtMs, now, currentShot = true)
                    manualPresentation.started(provisionalId)
                    val feedbackSlot = passiveEvent.first.frame.slotOrPhase
                    beginBrewFeedback(provisionalId, feedbackSlot, if (feedbackSlot == 6) 0 else null,
                        appShot = false)
                    evaluatePassiveScale(now)
                    recordMachinePoint(passiveEvent.first.frame, passiveEvent.first.atMs)
                    recordMachinePoint(passiveEvent.second.frame, passiveEvent.second.atMs)
                    refreshSafetyNotification()
                }
                PassiveShotDetector.Event.Committed -> {
                    ensurePassiveHistoryCommitted()
                }
                is PassiveShotDetector.Event.Point -> {
                    if (rightLeverAuto.active) {
                        val newlyMismatched = rightLeverAuto.observeMachineFrame(
                            passiveEvent.value.frame, passiveEvent.value.atMs)
                        if (newlyMismatched != null) {
                            rightLeverAutoSnapshot = null
                            activeShotTargetHundredthsGram = null
                            extractionScaleReadout.clearTarget()
                            if (passiveHistoryId == null) {
                                passiveCurveId = ShotHistory.LEVER_AUTO_CURVE_ID
                                series.updateCurveId(ShotHistory.LEVER_AUTO_CURVE_ID)
                            }
                            event(ResourceMessage(R.string.lever_auto_status_mismatch), "lever_auto.mismatch")
                        }
                        if (!rightLeverAuto.active) {
                            rightLeverAutoSnapshot = null
                            activeShotTargetHundredthsGram = null
                            extractionScaleReadout.clearTarget()
                            if (passiveHistoryId == null) {
                                passiveCurveId = ShotHistory.MANUAL_CURVE_ID
                                passiveSlot = 6
                                series.updateCurveId(ShotHistory.MANUAL_CURVE_ID, slot = 6)
                            }
                        }
                    }
                    evaluatePassiveScale(now)
                    recordMachinePoint(passiveEvent.value.frame, passiveEvent.value.atMs)
                }
                PassiveShotDetector.Event.Ended -> {
                    val timing = currentTimingEvidence()
                    val leverStopReason = rightLeverAuto.stopReason
                    val terminalReason = when (leverStopReason) {
                        io.openhoyi.session.StopReason.TARGET_WEIGHT -> "目标液重停机"
                        io.openhoyi.session.StopReason.MANUAL -> "手动停止"
                        else -> "机器待机回报"
                    }
                    // A timer initially stuck at zero can start reporting before idle.
                    // Evaluate rinse status before transitioning history so a passive bean claim is released first.
                    val shortRinse = leverStopReason == null && isShortManualRinse(passiveCurveId, ended = true,
                        seconds = timing?.seconds, interrupted = timing?.interrupted)
                    val endedPassiveId = passiveHistoryId
                    if (shortRinse && endedPassiveId != null) {
                        releasePassiveBeanClaim(endedPassiveId)
                    }
                    endedPassiveId?.let {
                        val weight = ScaleBusinessReading.terminalWeight(
                            snapshot.scaleObservation, snapshot.scaleState, observedAt, terminalWeightTracker,
                        )
                        runCatching { history?.transition(ExtractionState.ENDED_OBSERVED,
                            terminalReason, weight, timing = timing) }
                            .onFailure { event(ResourceMessage(R.string.service_event_manual_history_failed), "shot.history_error") }
                    }
                    resetRightLeverAutoState(clearSnapshot = false)
                    if (passiveCommitted && !shortRinse) {
                        associateStartedShot()
                        passiveCommitted = false
                        markManualTerminal(ManualShotPresentationGate.Outcome.ENDED)
                        manualPresentation.ended(terminalManualPoints())
                        clearPassiveRecovery(requireDeviceMatch = true)
                        clearPassiveBrewWaitRecovery(requireDeviceMatch = true)
                        passiveHistoryId = null
                        observeFeedbackEndCupCount(frame, receivedAtMs, elapsedNow())
                        finishSeries(true, passiveConfirmed = true)
                        if(fixtureShotEffects==null && !appVisibility.visible && !ShotGate.active(shotState))hub?.background()
                        event(ResourceMessage(R.string.service_event_manual_ended), "shot.passive_ended")
                        refreshSafetyNotification()
                    } else {
                        clearPassiveBrewWaitRecovery(requireDeviceMatch = true)
                        if (shortRinse && endedPassiveId != null) {
                            emitAnalyticsBrewFinished(
                                shotId = endedPassiveId,
                                durationSec = timing?.seconds?.toDouble()
                                    ?: (timing?.sampleCoverageMs?.div(1000.0))
                                    ?: 0.0,
                                entryReason = terminalReason,
                                appFallbackStopReason = null,
                                aborted = false,
                                finalWeightHundredthsGram = null,
                                overrideStepCount = 1,
                            )
                        }
                        discardPassiveSeries(requireDeviceMatch = true, observedEnd = true)
                        refreshSafetyNotification()
                    }
                    passiveScaleTare.reset()
                }
                PassiveShotDetector.Event.Interrupted -> Unit
            }
        }
        if (passiveEvents.isEmpty() && frame is io.openhoyi.protocol.ExtractionTelemetry &&
            !passiveShot.active) recordMachinePoint(frame, observedAt)
        if(frame is io.openhoyi.protocol.IdleTelemetry && !passiveShot.active)
            manualPresentation.observedIdle()
        if(frame is IdleTelemetry)attemptBoilerFallback()
    }

    private fun consumeActivePreheatForPassiveShot(currentAddress: String?) {
        if (brewPreparation.state !in setOf(BrewPreparation.State.WAITING_TEMP, BrewPreparation.State.READY)) return
        clearAutoPreheatOnShotStart()
        brewPreparation.consumed()
        if (machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
            machineWriteRecovery.matchesDevice(currentAddress)
        ) {
            passiveBrewWaitOwner = machineWriteRecovery.captureOwnership()
            brewWaitPassiveShotStarted = true
            logs.record("brew_wait.consumed_by_passive_shot", mapOf(
                "ownerId" to ownerId,
                "slot" to passiveSlot.toString(),
            ))
        }
    }

    private fun clearPassiveBrewWaitRecovery(requireDeviceMatch: Boolean) {
        if (!brewWaitPassiveShotStarted) return
        val owner = passiveBrewWaitOwner
        brewWaitPassiveShotStarted = false
        passiveBrewWaitOwner = null
        if (machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
            (!requireDeviceMatch || machineWriteRecovery.matchesDevice(hub?.coffeeAddress))
        ) {
            if (!machineWriteRecovery.clear(owner)) {
                event(ResourceMessage(R.string.service_event_preheat_clear_failed), "brew_wait.recovery_clear_failed")
            }
            passiveRequests.remove(PassiveKind.PREHEAT)
        }
    }

    private fun resetRightLeverAutoState(clearSnapshot: Boolean) {
        rightLeverAuto.reset()
        rightLeverAutoStopInFlight = false
        rightLeverAutoStopUnknown = false
        lastSyncedPassiveSoftwareBaselineGen = 0
        if (clearSnapshot) rightLeverAutoSnapshot = null
    }

    private fun ensurePassiveHistoryCommitted() {
        if (passiveCommitted) return
        passiveCommitted = true
        val historyId = runCatching {
            history?.begin(passiveCurveId, atMs = passiveStartedWallMs, slot = passiveSlot)
        }.onFailure {
            event(ResourceMessage(R.string.service_event_manual_history_unwritable),
                "shot.history_error")
        }.getOrNull()
        if (historyId != null) {
            passiveHistoryId = historyId
            series.rebind(historyId)
            claimPassiveBeanDose(historyId)
            val isRightLever = passiveSlot == ShotHistory.RIGHT_LEVER_SLOT
            val runningReason = if (isRightLever) "右拨杆自动萃取" else "机器手动萃取"
            runCatching { history?.transition(ExtractionState.RUNNING, runningReason, null) }
                .onFailure { event(ResourceMessage(R.string.service_event_manual_history_failed), "shot.history_error") }
            event(ResourceMessage(if (isRightLever) R.string.lever_auto_started_event else R.string.service_event_manual_started),
                if (isRightLever) "shot.right_lever_started" else "shot.passive_started")
            val passiveTargetG = if (isRightLever && rightLeverAuto.active) {
                rightLeverAuto.targetHundredthsGram.takeIf { it > 0 }
            } else null
            if (brewAnalyticsTracker.onBrewStarted(
                    shotId = historyId,
                    stepCount = 1,
                    isPassive = true,
                    targetHundredthsGram = passiveTargetG,
                )
            ) {
                val app = if (fixtureShotEffects == null) application as? MobileApplication else null
                val hasBean = app?.beanPreparationResult?.getOrNull()?.isPassiveClaimed(historyId) == true
                val hasScale = snapshot.scaleState == DeviceState.READY && hub?.scaleCapabilities?.weight == true
                val uiMode = app?.appearancePreferences?.current?.interfaceStyle?.key ?: "studio"
                val stopStrategy = when {
                    isRightLever && rightLeverAuto.active && rightLeverAuto.targetHundredthsGram > 0 -> "by_weight"
                    isRightLever -> "by_water"
                    else -> "manual"
                }
                analyticsOrNull?.trackBrewStarted(
                    triggerSource = if (isRightLever) "right_lever" else "left_lever",
                    uiMode = uiMode,
                    recipeType = if (isRightLever) "right_lever_auto" else "manual_lever",
                    hasBean = hasBean,
                    hasScale = hasScale,
                    stopStrategy = stopStrategy,
                )
            }
        }
    }

    private fun claimPassiveBeanDose(shotId: String) {
        runCatching {
            val fixture = fixtureShotEffects
            val app = if (fixture == null) application as? MobileApplication else null
            val preparation = fixture?.beans ?: app?.beanPreparationResult?.getOrNull() ?: return@runCatching
            val inventory = fixture?.inventory ?: app?.beanInventoryResult?.getOrNull()
            val metadata = if (fixture == null) app?.beanMetadataResult?.getOrNull() else null
            val preference = if (fixture == null) app?.defaultBeanPreferences else null
            val claimed = DefaultBeanShotBinder.claimForPassiveShot(
                shotId = shotId,
                preparation = preparation,
                inventory = inventory,
                metadata = metadata,
                preference = preference,
                lastDoseMgForBean = { beanId -> app?.lastDoseMgForBean(beanId) },
            )
            if (claimed != null && fixture == null) {
                logs.record("bean.passive_shot_claimed", mapOf("shotId" to shotId, "beanId" to claimed.beanId))
            }
        }
    }

    private fun releasePassiveBeanClaim(shotId: String) {
        runCatching {
            val fixture = fixtureShotEffects
            val app = if (fixture == null) application as? MobileApplication else null
            val preparation = fixture?.beans ?: app?.beanPreparationResult?.getOrNull() ?: return@runCatching
            if (preparation.releasePassiveClaim(shotId)) {
                DefaultBeanShotBinder.cleanupReleasedDefaultDose(preparation)
                if (fixture == null) {
                    logs.record("bean.passive_shot_released", mapOf("shotId" to shotId))
                }
            }
        }
    }

    private fun evaluatePassiveScale(now: Long) {
        if (!passiveShot.active) return
        val current = hub ?: return
        val caps = current.scaleCapabilities
        val scaleReady = snapshot.scaleState == DeviceState.READY
        if (passiveScaleTare.active) {
            val rawReading = snapshot.scaleObservation?.takeIf { it.capabilities.weight }
                ?.let { WeightReading(it.hundredthsGram, it.receivedAtMs) }
            val wasCupPending = passiveScaleTare.cupPlacementPending
            val tareBusy = tareState in setOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO)
            val action = passiveScaleTare.evaluate(
                nowMs = now,
                scaleReady = scaleReady,
                scaleCanTare = caps.tare && caps.automaticTare,
                reading = rawReading,
                scaleEpoch = scaleConnectionEpoch,
                sampleSerial = scaleObservationSerial,
                tareBusy = tareBusy,
                scaleCanSoftwareTare = !caps.tare && caps.softwareTare,
            )
            if (!wasCupPending && passiveScaleTare.cupPlacementPending && rightLeverAuto.active) {
                rightLeverAuto.onCupPlacementRebaseStart(now)
            } else if (wasCupPending && !passiveScaleTare.cupPlacementPending &&
                action != PassiveScaleTareController.Action.CUP_PLACEMENT_RETARE &&
                !passiveScaleTare.cupPlacementRetareUsed &&
                !passiveScaleTare.retareFailed &&
                !passiveScaleTare.scaleDisarmed &&
                rightLeverAuto.active
            ) {
                rightLeverAuto.onCupPlacementRebaseCancelled()
            }
            val confirmedSoftware = passiveScaleTare.confirmedBaseline?.takeIf { it.softwareTare }
            if (confirmedSoftware != null && confirmedSoftware.generation != lastSyncedPassiveSoftwareBaselineGen) {
                lastSyncedPassiveSoftwareBaselineGen = confirmedSoftware.generation
                if (rightLeverAuto.active) {
                    rightLeverAuto.onSoftwareBaselineLocked(
                        confirmedSoftware.baselineHundredthsGram,
                        confirmedSoftware.confirmedAtMs,
                    )
                }
                val kind = if (rightLeverAutoActive) "right_lever" else "manual"
                logs.record(
                    "passive_scale.software_tare_locked",
                    mapOf("kind" to kind, "generation" to confirmedSoftware.generation.toString()),
                )
            }
            if (action == PassiveScaleTareController.Action.TARE ||
                action == PassiveScaleTareController.Action.CUP_PLACEMENT_RETARE
            ) {
                val isRetare = action == PassiveScaleTareController.Action.CUP_PLACEMENT_RETARE
                val expectedShotId = passiveScaleTare.shotId
                val expectedScaleEpoch = scaleConnectionEpoch
                val expectedCoffeeGeneration = current.coffeeGeneration
                val kind = if (rightLeverAutoActive) "right_lever" else "manual"
                val reason = if (isRetare) "cup_placement" else "start"
                if (rightLeverAuto.active) rightLeverAuto.onExternalTareDispatched(now, allowRetare = isRetare)
                logs.record(
                    "passive_scale.tare_requested",
                    mapOf("kind" to kind, "reason" to reason, "target" to rightLeverAuto.targetHundredthsGram.toString()),
                )
                current.tareScalePassive(beforeDispatch = {
                    hub === current && current.coffeeGeneration == expectedCoffeeGeneration &&
                        scaleConnectionEpoch == expectedScaleEpoch &&
                        passiveShot.active && passiveScaleTare.active &&
                        passiveScaleTare.shotId == expectedShotId &&
                        !passiveScaleTare.scaleDisarmed &&
                        !(rightLeverAuto.active && rightLeverAuto.stopIssued) &&
                        snapshot.scaleState == DeviceState.READY &&
                        current.scaleCapabilities.tare && current.scaleCapabilities.automaticTare
                }) { result ->
                    val succeeded = result is OperationResult.Success
                    val at = elapsedNow()
                    if (passiveScaleTare.active && passiveScaleTare.shotId == expectedShotId) {
                        passiveScaleTare.onTareResult(succeeded, at)
                    }
                    if (rightLeverAuto.active && rightLeverAuto.shotId == expectedShotId) {
                        rightLeverAuto.onTareResult(succeeded, at)
                    }
                    logs.record(
                        "passive_scale.tare_result",
                        mapOf("kind" to kind, "reason" to reason, "result" to result.javaClass.simpleName),
                    )
                    if (succeeded && passiveShot.active && passiveScaleTare.shotId == expectedShotId) {
                        evaluatePassiveScale(at)
                    }
                }
            }
            observeScaleReadoutProof()
        }
        evaluateRightLeverAuto(now)
    }

    private fun evaluateRightLeverAuto(now: Long) {
        if (!rightLeverAuto.active || !rightLeverAutoActive) return
        val current = hub ?: return
        val caps = current.scaleCapabilities
        val reading = snapshot.scaleObservation?.takeIf { it.eligibleForTargetWeight }
            ?.let { WeightReading(it.hundredthsGram, it.receivedAtMs) }
        when (rightLeverAuto.evaluate(
            nowMs = now,
            scaleReady = snapshot.scaleState == DeviceState.READY,
            scaleSupportsTargetWeight = caps.supportsTargetWeight,
            scaleCanTare = false,
            reading = reading,
            scaleEpoch = scaleConnectionEpoch,
        )) {
            RightLeverAutoController.Action.NONE -> {
                if (rightLeverAuto.scaleDisarmed) {
                    activeShotTargetHundredthsGram = null
                    extractionScaleReadout.clearTarget()
                }
            }
            RightLeverAutoController.Action.TARE -> Unit
            RightLeverAutoController.Action.STOP_TARGET_WEIGHT -> {
                ensurePassiveHistoryCommitted()
                dispatchRightLeverAutoStop(io.openhoyi.session.StopReason.TARGET_WEIGHT)
            }
        }
    }

    private fun dispatchRightLeverAutoStop(reason: io.openhoyi.session.StopReason) {
        val current = hub ?: run {
            rightLeverAuto.onStopResult(reason, RightLeverAutoController.StopOutcome.NOT_SENT)
            return
        }
        val address = current.coffeeAddress ?: run {
            rightLeverAuto.onStopResult(reason, RightLeverAutoController.StopOutcome.NOT_SENT)
            return
        }
        val generation = current.coffeeGeneration
        rightLeverAutoStopInFlight = true
        logs.record("lever_auto.stop_requested", mapOf("reason" to reason.name))
        current.stopRightLeverAutoShot(address, beforeDispatch = {
            hub === current && current.coffeeGeneration == generation &&
                rightLeverAutoActive && snapshot.coffeeState == DeviceState.READY
        }) { result ->
            rightLeverAutoStopInFlight = false
            logs.record("lever_auto.stop_result", mapOf("reason" to reason.name, "result" to result.javaClass.simpleName))
            when (result) {
                is OperationResult.Success -> {
                    rightLeverAutoStopUnknown = false
                    rightLeverAuto.onStopResult(reason, RightLeverAutoController.StopOutcome.SUCCEEDED)
                    event(ResourceMessage(if (reason == io.openhoyi.session.StopReason.TARGET_WEIGHT)
                        R.string.lever_auto_stop_sent else R.string.lever_auto_stop_manual_sent), "lever_auto.stop_sent")
                }
                is OperationResult.Unknown -> {
                    rightLeverAutoStopUnknown = true
                    rightLeverAuto.onStopResult(reason, RightLeverAutoController.StopOutcome.UNKNOWN)
                    event(ResourceMessage(R.string.lever_auto_stop_unknown), "lever_auto.stop_unknown")
                }
                is OperationResult.Failed, is OperationResult.Cancelled -> {
                    rightLeverAuto.onStopResult(reason, RightLeverAutoController.StopOutcome.NOT_SENT)
                    event(ResourceMessage(R.string.lever_auto_stop_failed), "lever_auto.stop_failed")
                }
            }
        }
    }

    /** Releases the guard a committed passive cup armed under the existing evidence rules. */
    private fun clearPassiveRecovery(requireDeviceMatch: Boolean) {
        val matched = !requireDeviceMatch || shotRecovery.matchesDevice(hub?.coffeeAddress)
        val cleared = passiveMayClearRecovery && matched && shotRecovery.clear(passiveRecoveryOwner)
        manualSafetyResource = PassiveRecoveryResolution.nextManualSafetyResource(
            currentResource = manualSafetyResource,
            cleared = cleared,
            shotRecoveryStillPending = shotRecovery.pending,
            clearFailedResource = R.string.service_event_shot_clear_failed,
        )
        passiveArmedRecovery = false
        passiveMayClearRecovery = false
        passiveRecoveryOwner = null
        passiveArmFailed = false
        passiveSafetyBeforeArm = null
        refreshSafetyNotification()
    }

    /**
     * Ends a passive release without counting a cup or clearing an earlier recovery guard.
     * Keep the last elapsed time on an observed end, not after a connection or service loss.
     */
    private fun discardPassiveSeries(requireDeviceMatch: Boolean, observedEnd: Boolean) {
        passiveHistoryId?.let(::releasePassiveBeanClaim)
        passiveCommitted = false
        if (observedEnd) {
            markManualTerminal(ManualShotPresentationGate.Outcome.DISCARDED)
            manualPresentation.discarded()
        }
        finishSeries(observedEnd, countsAsCup = false)
        passiveHistoryId = null
        passiveStartedWallMs = 0L
        discardPassiveRecovery(requireDeviceMatch)
    }

    /**
     * Drops only the record this round created. A record that was already pending before the
     * observation belongs to an earlier shot and stays untouched.
     */
    private fun discardPassiveRecovery(requireDeviceMatch: Boolean) {
        if (passiveArmedRecovery) {
            val matched = !requireDeviceMatch || shotRecovery.matchesDevice(hub?.coffeeAddress)
            if (!matched || !shotRecovery.clear(passiveRecoveryOwner))
                manualSafetyResource = R.string.service_event_shot_clear_failed
        }
        passiveArmedRecovery = false
        passiveMayClearRecovery = false
        passiveRecoveryOwner = null
        // A dropped short release must not leave the arm-failure warning this round raised.
        if (passiveArmFailed && manualSafetyResource == R.string.service_event_shot_record_failed) {
            manualSafetyResource = passiveSafetyBeforeArm
            refreshSafetyNotification()
        }
        passiveArmFailed = false
        passiveSafetyBeforeArm = null
    }

    private fun initializePinnedMachineOperations() {
        // Pin before the first lazy marker read or any eager app observer can grant control.
        val pin=runCatching { RecoveryPreferenceStorage.pinMachine(this) }
            .getOrElse { RecoveryPreferenceStorage.PinnedMachine(null,null) }
        machineOperations=CanonicalMachineOperationBroker(pin,machineWriterFence,::splitBinding).also { broker ->
            if(splitAdmissionEnabled) {
                if(broker.restoreSplit())restoredSplitAfter=elapsedNow()
                else unclassifiedSplitMarkerAtStartup=!broker.legacyShapeTrusted()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.BLE_V2_DELIVERY && mock==null) {
            initializePinnedMachineOperations()
        }
        val app = application as MobileApplication
        app.releaseUpdates.serviceCreated(this)
        app.appBackup.serviceCreated(this)
        app.beanShelfSync.serviceCreated(this)
        app.openMcp.serviceCreated(this)
        app.latestSnapshotProvider = { snapshot }
        app.activeExtractionUnsettledProvider = { ShotGate.active(shotState) || manualShotActive }
        app.activeSeriesShotIdProvider = { series.activeShotId }
        app.activeScanCoordinatorProvider = { hub?.scanner }
        app.curveDeletionGuards[ownerId] = { id ->
            CurveDeletionPolicy.inUse(id, dispatchingCurveId, series.curveId,
                ShotGate.active(shotState) || scalePreflight,
                brewPreparation.profileId, brewPreparation.active) ||
                sequenceController?.takeIf { it.active }?.referencedCurveIds()?.contains(id) == true ||
                hotSwitchController?.takeIf { it.active }?.document?.id == id
        }
        app.feedbackPreferences.observe(ownerId) { enabled -> if (!enabled) feedbackDelivery.clear() }
        logs = app.logs
        history = runCatching { app.history }.getOrNull()
        if (mock == null && shotRecovery.pending) manualSafetyResource = R.string.machine_recovery_shot_restart
        handler.post(watchShot)
        app.autoConnect.onChanged=::refreshAutomaticIntent
        app.visibility.observe(ownerId, ::onAppVisibilityChanged)
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == SYNC_KEEPALIVE) {
            if (!running || mock != null) {
                promoteToSyncKeepaliveForeground()
            }
            return START_NOT_STICKY
        }
        if (intent?.action == SYNC_RELEASE) {
            syncKeepaliveForeground = false
            val app = application as MobileApplication
            if ((!running || mock != null) && !app.beanShelfSync.state.enabled && !app.openMcp.state.enabled) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                if (!running) stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) { shutdown(); return START_NOT_STICKY }
        if (intent?.action == CANCEL_PREHEAT) {
            if (running) {
                replacePendingPreheatFollowUp(null)
                cancelBrewPreparation()
                syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            }
            return START_NOT_STICKY
        }
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID && (intent==null || intent.action in setOf(AUTO_SCALE,AUTO_KNOWN_DEVICES))) {
            if(!running)stopSelf(startId)
            return START_NOT_STICKY
        }
        if (BuildConfig.BLE_V2_DELIVERY && (machineOperations?.canStartHub!=true || machineOperations?.restoredAndResolved==true)) {
            event(ResourceMessage(R.string.service_unavailable), "service.machine_writer_fenced")
            if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID && !running)stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running) {
            if (intent?.action !in setOf(AUTO_SCALE,AUTO_KNOWN_DEVICES)) manualDeviceUse()
            refreshAutomaticIntent()
            return START_NOT_STICKY
        }
        if (mock != null) {
            running = true
            val mockNow = elapsedNow()
            snapshot = mock.sample(mockNow)
            observeMockWaterTank(mockNow)
            handler.post(mockTick)
            event(ResourceMessage(R.string.service_event_mock_started), "mock.started")
            val app = application as MobileApplication
            app.serviceAvailability.started(ownerId)
            if (app.beanShelfSync.state.enabled || app.openMcp.state.enabled) {
                promoteToSyncKeepaliveForeground()
            }
            return START_NOT_STICKY
        }
        automaticScaleOnly = intent?.action == AUTO_SCALE || intent?.action == AUTO_KNOWN_DEVICES
        safetyMessage = null
        try {
            val manager = getSystemService(NotificationManager::class.java)
            createNotificationChannels(manager)
            if (!isFirmwareVmActive) {
                val note = connectionNotification(null)
                if (Build.VERSION.SDK_INT >= 29) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                else startForeground(1, note)
            }
            val prefs = getSharedPreferences("devices", MODE_PRIVATE)
            recentReadyCoffeeAddress=prefs.getString("coffee",null)
            hub = NativeDeviceHub(applicationContext, prefs.getString("scale", null),
                    tareStorage = io.openhoyi.bluetooth.SharedPreferenceTareStorage(applicationContext),
                rememberedScaleProtocolId = prefs.getString("scaleProtocol", null),
                onScaleSelectionRemembered = { address, protocolId ->
                    if (!prefs.edit().putString("scale", address).putString("scaleProtocol", protocolId).commit())
                        event(ResourceMessage(R.string.scale_memory_failed), "scale.memory_failed")
                },
                onState = ::onDeviceState,
                onCoffeeTimed = ::onCoffeeFrame,
                onStopResend = { resend ->
                    logs.record("shot.stop_resend", mapOf(
                        "ownerId" to ownerId,
                        "attempt" to resend.resendNumber.toString(),
                        "reason" to resend.reason.name,
                        "elapsedSinceWriteMs" to resend.elapsedSinceWriteMs.toString(),
                    ))
                },
                onMalformedCoffeeFrame = ::onMalformedCoffeeFrame,
                onScaleObservation = ::onScaleObservation,
                diagnostic = { detail ->
                    if(detail.startsWith("coffee.auto_reconnect.trigger=") || detail.startsWith("coffee.auto_reconnect.blocked="))
                        logs.record("coffee.auto_reconnect",mapOf("signal" to detail.removePrefix("coffee.auto_reconnect.")))
                    else if (detail.startsWith("scale.auto_reconnect.")) event(detail, "scale.auto_reconnect")
                    else if (detail.startsWith("scale.scan.timemore="))
                        logs.record("scale.scan.timemore", mapOf("detail" to detail.removePrefix("scale.scan.timemore=").take(512), "ownerId" to ownerId))
                    else if(detail.startsWith("coffee.auto_reconnect."))event(detail,"coffee.auto_reconnect")
                    else if(ConnectionDiagnosticDisplay.isInformational(detail))
                        logs.record("ble.diagnostic.info",mapOf("detail" to detail,"ownerId" to ownerId))
                    else event(ResourceMessage(R.string.service_event_communication_error), "ble.diagnostic", extra = mapOf("detail" to detail.take(256)))
                },
                trace = { role, trace ->
                    logs.record("wire.${trace.kind}", buildMap {
                        put("ownerId", ownerId); put("role", role.name); put("generation", trace.generation.toString())
                        trace.token?.let { put("token", it.toString()) }
                        trace.endpoint?.let { put("endpoint", it) }
                        trace.hex?.let { put("hex", it) }
                        trace.size?.let { put("size", it.toString()) }
                        trace.detail?.let { put("detail", it) }
                    })
                },
                legacyVerifiedStartFrames = (application as MobileApplication).curves.legacyVerifiedStartFrames,
                customPressureStartPermit = { parameters ->
                    val candidateId = sequenceController?.takeIf { it.active }?.document?.id
                        ?: dispatchingCurveId
                        ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
                    (application as MobileApplication).curves.permitsCustomPressureStart(candidateId, parameters)
                },
                customCurveStartPermit = { parameters ->
                    val candidateId = sequenceController?.takeIf { it.active }?.document?.id
                        ?: dispatchingCurveId
                        ?: getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
                    CustomCurveFirmwarePolicy.permits(parameters, coffeeFirmware) &&
                        (application as MobileApplication).curves.permitsCustomStart(candidateId, parameters)
                },
                onCoffeeReconnect = { address ->
                    if(recentReadyCoffeeAddress?.equals(address,ignoreCase=true)!=true)false
                    else connectRememberedCoffee(address,automatic=true)==RememberedCoffeeConnection.STARTED
                },
                rememberedScaleSuppressed=autoConnect.paused(DeviceRole.BOOKOO),
                automaticAllowed=::automaticAllowed,
                trackCoffeeDelivery=BuildConfig.BLE_V2_DELIVERY,
                detachedDrivers=if (isFirmwareVmActive) MockFirmwareVm.createDrivers(applicationContext) else null,
            )
            running = true
            event(ResourceMessage(R.string.service_event_started))
            refreshSafetyNotification()
            refreshAutomaticIntent()
            scheduleAutomaticScaleStop()
            if (appVisibility.visible) {
                hub?.foreground()
                hubForeground = true
            }
            if (isFirmwareVmActive) {
                handler.post {
                    if (running) {
                        connectCoffee(MockFirmwareVm.COFFEE_ADDRESS, CoffeeConnectionGuidance.FACTORY_DEFAULT_PASSWORD)
                        connectScale(MockFirmwareVm.SCALE_ADDRESS, io.openhoyi.session.BookooScaleProtocolAdapter.id)
                    }
                }
            }
            (application as MobileApplication).serviceAvailability.started(ownerId)
        } catch (error: RuntimeException) {
            event(ResourceMessage(R.string.service_event_startup_failed, error.javaClass.simpleName))
            shutdown()
        }
        return START_NOT_STICKY
    }
    private fun onAppVisibilityChanged(visible: Boolean) {
        applyPreheatBackgroundDecision(
            preheatBackgroundGuard.onVisibilityChanged(visible, isNormalPreheatActive, elapsedNow()),
        )
        if (visible) {
            refreshAutomaticIntent()
            handler.removeCallbacks(leaveForeground)
            if (!hubForeground && hub != null) {
                hub?.foreground()
                hubForeground = true
                scheduleAutomaticScaleStop()
            }
        } else if (hubForeground) {
            // Normal navigation may briefly have no started screen; configuration replacement stays visible.
            handler.removeCallbacks(leaveForeground)
            handler.postDelayed(leaveForeground, 500)
        }
    }
    private val mockNearbyCoffee = "02:00:00:00:00:01"
    private val mockNearbyScale = "02:00:00:00:00:02"
    internal fun readyNearbyAddress(role: DeviceRole): String? =
        if (mock != null) when (role) {
            DeviceRole.COFFEE -> mockNearbyCoffee.takeIf { snapshot.coffeeState == DeviceState.READY }
            DeviceRole.BOOKOO -> mockNearbyScale.takeIf { snapshot.scaleState == DeviceState.READY }
        } else when (role) {
            DeviceRole.COFFEE -> hub?.coffeeAddress
            DeviceRole.BOOKOO -> hub?.scaleAddress
        }

    internal var lastAttemptedCoffeeAddress: String? = null
        private set
    internal val mockCoffeePaired: Boolean get() = mock?.hasPairedCoffeeOnce == true

    fun scan(owner: Any? = null) {
        if (mock != null || isFirmwareVmActive) {
            val coffeeAddr = if (isFirmwareVmActive) MockFirmwareVm.COFFEE_ADDRESS else mockNearbyCoffee
            val coffeeName = if (isFirmwareVmActive) "HOYI Firmware VM" else "HOYI Mock"
            val scaleAddr = if (isFirmwareVmActive) MockFirmwareVm.SCALE_ADDRESS else mockNearbyScale
            val scaleName = if (isFirmwareVmActive) "BOOKOO VM" else "BOOKOO Mock"
            snapshot = snapshot.copy(candidates = listOf(
                DiscoveredDevice(coffeeAddr, coffeeName, -42, DeviceRole.COFFEE),
                DiscoveredDevice(scaleAddr, scaleName, -45, DeviceRole.BOOKOO,
                    io.openhoyi.session.BookooScaleProtocolAdapter.id)),
                scanning = false, nearbyScanPhase = NearbyScanPhase.COMPLETE, nearbyScanFailure = null,
                nearbyScanGeneration = snapshot.nearbyScanGeneration + 1, nearbyScanOwner = owner)
            event(ResourceMessage(R.string.service_scan_mock), "mock.scan")
            return
        }
        val current = hub ?: return
        manualDeviceUse()
        beginDeviceSelection()
        if (snapshot.scanning) return
        val generation = snapshot.nearbyScanGeneration + 1
        snapshot = snapshot.copy(scanning = true, nearbyScanPhase = NearbyScanPhase.IDLE, nearbyScanFailure = null,
            nearbyScanGeneration = generation, nearbyScanOwner = owner,
            candidates = emptyList(), message = resolvedMessage(ResourceMessage(R.string.service_scanning)))
        Log.i(TAG, "scan start")
        current.scanner.start(durationMs = CoffeeConnectionGuidance.MANUAL_SCAN_DURATION_MS, onDevice = device@{ candidate ->
            if (hub !== current || snapshot.nearbyScanGeneration != generation) return@device
            snapshot = snapshot.copy(candidates = (snapshot.candidates.filterNot { it.address == candidate.address } + candidate)
                .sortedWith(compareBy({ it.candidateRole.name }, { it.advertisedName })).take(64))
        }, onFinished = finished@{ error ->
            if (hub !== current || snapshot.nearbyScanGeneration != generation) return@finished
            snapshot = snapshot.copy(scanning = false, nearbyScanPhase =
                if (error == null) NearbyScanPhase.COMPLETE else NearbyScanPhase.FAILED,
                nearbyScanFailure = error?.let(SnapshotMessage::raw))
            if (error == null) event(ResourceMessage(R.string.service_scan_finished, snapshot.candidates.size.toString()))
            else event(error)
        })
    }
    /** Explicit recovery after physical lever wake; never sends a wake/start/heating command. */
    val canReconnectAfterSleep: Boolean get() {
        val idle = LiveTelemetry.machine(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt,
            elapsedNow()) as? IdleTelemetry
        return SleepReconnectPolicy.allowed(running, snapshot.coffeeState, sleepNowState,
            idle?.sleepStateRaw, (snapshot.coffee as? IdleTelemetry)?.sleepStateRaw,
            manualShotActive || ShotGate.active(shotState), blockingSettingWriteState,
            brewPreparationState != BrewPreparation.State.IDLE,
            cupResetBusy || scheduleBusy || leverInFlight != null || leverStore.blocked || hasBlockingMachineWriteRecovery)
    }
    fun reconnectAfterSleep(address: String): RememberedCoffeeConnection {
        if (!canReconnectAfterSleep) return RememberedCoffeeConnection.BLOCKED
        // Mock can exercise the action without pretending it wakes a sleeping machine.
        mock?.let { refreshMock(it); return RememberedCoffeeConnection.STARTED }
        return connectRememberedCoffee(address, automatic = false)
    }
    fun connectRememberedCoffee(address: String): RememberedCoffeeConnection = connectRememberedCoffee(address,automatic=false)
    fun ensureKnownDevices() {
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID)return
        if(mock!=null || !running || initialKnownCoffeeChecked || machineOperations?.splitOwned==true || opaqueV2RecoveryFence)return
        initialKnownCoffeeChecked=true
        val prefs=getSharedPreferences("devices",MODE_PRIVATE)
        if(!autoConnect.enabled(DeviceRole.COFFEE)||autoConnect.paused(DeviceRole.COFFEE))return
        val address=recentReadyCoffeeAddress ?: return
        if(!shotRecovery.matchesDevice(address) || (hasBlockingMachineWriteRecovery && !machineWriteRecovery.matchesDevice(address)))return
        // Credential availability is checked by the reconnect callback, so a temporary
        // Keystore failure at startup cannot consume this one-time restore opportunity.
        hub?.ensureKnownCoffee(address)
    }
    private fun connectRememberedCoffee(
        address: String,
        automatic: Boolean,
        preserveUplinkOnSyncTimeout: Boolean = false,
    ): RememberedCoffeeConnection {
        if (mock != null) {
            lastAttemptedCoffeeAddress = address
            return if (mock.coffeeState == DeviceState.READY) RememberedCoffeeConnection.STARTED
            else RememberedCoffeeConnection.PASSWORD_REQUIRED
        }
        if(coffeeConnectionInProgress(address))return RememberedCoffeeConnection.STARTED
        val allowed = (!automatic || automaticAllowed(DeviceRole.COFFEE)) && coffeeConnectionAllowed(address, automatic)
        val result = RememberedCoffeeConnection.attempt(allowed, {
            coffeeCredentials.readState(address).also {
                if (it == CoffeeCredentialRead.Unavailable)
                    event(ResourceMessage(R.string.service_coffee_credential_unavailable), "coffee.credential_unavailable")
            }
        }) { password ->
            startCoffeeConnection(
                address,
                password,
                remembered = true,
                automatic = automatic,
                preserveUplinkOnSyncTimeout = preserveUplinkOnSyncTimeout,
            )
        }
        if (automatic && result == RememberedCoffeeConnection.PASSWORD_REQUIRED) hub?.disableCoffeeRecovery()
        return result
    }
    fun connectCoffee(address: String, password: String) {
        require(password.matches(Regex("[0-9]{6}")))
        lastAttemptedCoffeeAddress = address
        if (mock != null) {
            if (password == CoffeeConnectionGuidance.FACTORY_DEFAULT_PASSWORD) {
                val isFirstPair = !mock.hasPairedCoffeeOnce
                mock.coffeeState = DeviceState.READY
                mock.coffeeFailure = null
                mock.hasPairedCoffeeOnce = true
                autoConnect.pause(DeviceRole.COFFEE, false)
                refreshMock(mock)
                event(ResourceMessage(R.string.service_coffee_mock), "mock.connect.ready")
                analyticsOrNull?.trackMachineConnected(
                    firmwareVersion = coffeeFirmware?.toString() ?: "mock",
                    isFirstPair = isFirstPair,
                )
            } else {
                mock.coffeeState = DeviceState.FAILED
                mock.coffeeFailure = io.openhoyi.session.CoffeeSessionFailure.AUTH
                refreshMock(mock)
                event(ResourceMessage(R.string.device_state_auth_failed), "mock.connect.auth_failed")
            }
            return
        }
        if (!coffeeConnectionAllowed(address, automatic = false)) return
        startCoffeeConnection(address, password, remembered = false, automatic = false)
    }
    private fun coffeeConnectionAllowed(address: String, automatic: Boolean): Boolean {
        if (mock != null) { event(ResourceMessage(R.string.service_coffee_mock), "mock.connect"); return false }
        if (manualShotActive) { event(ResourceMessage(R.string.service_connection_manual_block)); return false }
        leverStore.blockingAttempt?.let {
            if (leverInFlight != null || !it.snapshot.address.equals(address, ignoreCase = true)) {
                event(ResourceMessage(R.string.lever_reconnect_original), "lever_recipe.device_mismatch"); return false
            }
        }
        if (!shotRecovery.matchesDevice(address)) {
            event(ResourceMessage(R.string.service_connection_shot_device_mismatch), "shot.device_mismatch"); return false
        }
        if(opaqueV2RecoveryFence) {
            event(ResourceMessage(R.string.service_v2_split_recovery_blocked),"v2.recovery.opaque_connection_denied")
            return false
        }
        if(machineOperations?.splitOwned==true) {
            if(automatic || machineOperations?.canObserveOriginal(address)!=true ||
                brewPreparation.active || !ShotGate.mayReconnectCoffee(shotState) || cupResetBusy || scheduleBusy) {
                event(ResourceMessage(splitWriteFeedback(R.string.service_v2_split_pending)),"v2.recovery.connection_denied")
                return false
            }
            if(snapshot.coffeeState==DeviceState.READY) {
                val idle=hub?.latestNativeIdle
                if(idle==null || idle.value!==snapshot.coffee ||
                    !TelemetryFreshness.isFresh(idle.capturedAtMs,MobileMonotonicClock.elapsedRealtime()) ||
                    !io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.value.alarmBits)) {
                    event(ResourceMessage(R.string.service_v2_split_recovery_wait),"v2.recovery.unsafe_ready_connection")
                    return false
                }
            }
            // A direct user request to the original device may authenticate/calibrate time.
            // The typed fence still blocks every ordinary control after READY.
            if(hub==null)return false
            manualDeviceUse()
            return true
        }
        if (!machineWriteRecovery.matchesDevice(address)) {
            if (hasBlockingMachineWriteRecovery) {
                event(ResourceMessage(R.string.service_connection_write_device_mismatch), "machine_write.device_mismatch"); return false
            }
            clearQuietNonSafetyRecoveryIfIdle("connect_other_device")
        }
        if(!automatic)manualDeviceUse()
        if (cupResetBusy) { event(ResourceMessage(R.string.service_connection_cups_busy)); return false }
        if (scheduleBusy) { event(ResourceMessage(R.string.service_connection_schedule_busy)); return false }
        if (!ShotGate.mayReconnectCoffee(shotState)) {
            event(ResourceMessage(R.string.service_connection_shot_busy)); return false
        }
        if (brewPreparation.active && snapshot.coffeeState == DeviceState.READY) {
            cancelBrewPreparation()
            event(ResourceMessage(R.string.service_connection_cancel_preheat), "brew_wait.connect_deferred")
            return false
        }
        return hub != null
    }
    private fun coffeeConnectionInProgress(address:String)=TaskShellDeviceStatus.connecting(snapshot.coffeeState) &&
        pendingCoffeeCredential?.address?.equals(address,ignoreCase=true)==true
    private fun startCoffeeConnection(
        address: String,
        password: String,
        remembered: Boolean,
        automatic: Boolean,
        preserveUplinkOnSyncTimeout: Boolean = false,
    ): Boolean {
        lastAttemptedCoffeeAddress = address
        downlinkRecovery.onTargetDevice(address)
        if(!automatic)boilerFallback=null
        if(coffeeConnectionInProgress(address))return true
        val current = hub ?: return false
        snapshot = snapshot.copy(coffee = null, coffeeAt = null, alarmBits = null, alarmAt = null,
            settings = null, settingsAt = null, sleepFirst = null, sleepSecond = null, sleepFirstAt = null, sleepSecondAt = null)
        event(ResourceMessage(if (remembered) R.string.service_coffee_connect_remembered else R.string.home_connect_coffee_title))
        pendingCoffeeCredential = PendingCoffeeCredential(address, password, remembered)
        try {
            current.connectCoffee(
                address,
                CoffeeAuthentication(LocalDateTime.now(), password),
                explicit = !automatic,
                remembered = recentReadyCoffeeAddress?.equals(address, ignoreCase = true) == true,
                preserveUplinkOnSyncTimeout = preserveUplinkOnSyncTimeout,
            )
        }
        catch (error: RuntimeException) {
            pendingCoffeeCredential = null
            event(ResourceMessage(R.string.service_coffee_connect_failed, error.javaClass.simpleName), "coffee.connect_failed")
            return false
        }
        if(!automatic)autoConnect.pause(DeviceRole.COFFEE,false)
        return true
    }
    fun connectScale(address: String, protocolId: String) {
        if (io.openhoyi.session.ScaleSelectionPolicy.adapter(protocolId) == null) {
            event(ResourceMessage(R.string.scale_protocol_unsupported)); return
        }
        if (mock != null) {
            applyMockScaleReconnect(mock, { autoConnect.pause(DeviceRole.BOOKOO, it) }) { refreshMock(mock) }
            event(ResourceMessage(R.string.service_scale_mock), "mock.connect")
            analyticsOrNull?.trackScaleConnected(
                protocolId = protocolId,
                capabilities = io.openhoyi.session.ScaleSelectionPolicy.adapter(protocolId)?.capabilities
                    ?: snapshot.scaleCapabilities,
                isAutoReconnect = false,
            )
            return
        }
        if (manualShotActive) { event(ResourceMessage(R.string.service_scale_manual_block)); return }
        manualDeviceUse()
        if (ShotGate.active(shotState)) { event(ResourceMessage(R.string.service_scale_shot_block)); return }
        val current = hub ?: return
        if (current.scaleConnectionBlocked) {
            event(ResourceMessage(R.string.scale_connection_close_uncertain), "scale.close_uncertain"); return
        }
        try {
            if (!current.connectScale(address, protocolId)) { event(ResourceMessage(R.string.service_scale_already_connected)); return }
        } catch (_: RuntimeException) {
            event(ResourceMessage(if (current.scaleConnectionBlocked) R.string.scale_connection_close_uncertain
                else R.string.service_event_communication_error), "scale.connect_failed"); return
        }
        autoConnect.pause(DeviceRole.BOOKOO,false)
        manualSoftwareTareOffsetHundredthsGram = null
        snapshot = snapshot.copy(scaleObservation = null, scaleCapabilities = null)
        scaleTrend.clear() // A selected scale starts a new display history, not a mixed-device line.
        event(ResourceMessage(R.string.service_scale_connect))
    }
    fun disconnect(role: DeviceRole): Boolean {
        if (mock != null) {
            if (role == DeviceRole.COFFEE) {
                mock.coffeeState = DeviceState.DISCONNECTED
                mock.coffeeFailure = null
                refreshMock(mock)
                event(ResourceMessage(R.string.service_disconnect, getString(R.string.home_coffee)), "mock.disconnect.coffee")
            } else {
                event(ResourceMessage(R.string.service_disconnect_mock), "mock.disconnect")
            }
            return false
        }
        if (manualShotActive) { event(ResourceMessage(R.string.service_connection_manual_block)); return false }
        if (ShotGate.active(shotState)) { event(ResourceMessage(R.string.service_disconnect_shot_block)); return false }
        if (role == DeviceRole.COFFEE && cupResetBusy) {
            event(ResourceMessage(R.string.service_disconnect_cups_busy)); return false
        }
        if (role == DeviceRole.COFFEE && (scheduleBusy || machineOperations?.splitOwned == true)) {
            event(ResourceMessage(R.string.service_disconnect_schedule_busy)); return false
        }
        if (role == DeviceRole.COFFEE && brewPreparation.active && snapshot.coffeeState == DeviceState.READY) {
            cancelBrewPreparation()
            event(ResourceMessage(R.string.service_disconnect_cancel_preheat), "brew_wait.disconnect_deferred")
            return false
        }
        event(ResourceMessage(R.string.service_disconnect,
            getString(if (role == DeviceRole.COFFEE) R.string.home_coffee else R.string.home_scale)))
        if (role == DeviceRole.COFFEE) {
            hub?.disconnectCoffee()
            autoConnect.pause(DeviceRole.COFFEE,true)
        } else {
            hub?.disconnectScale()
            autoConnect.pause(DeviceRole.BOOKOO,true)
        }
        return true
    }

    /** Main-thread snapshot for Open MCP gated disconnect/sleep evaluation. Read-only. */
    internal fun mcpDeviceSnapshot(): OpenMcpDeviceSnapshot {
        val snap = snapshot
        val targetWeightActive =
            (activeShotTargetHundredthsGram ?: 0) > 0 ||
                (rightLeverAutoActive && rightLeverAutoTargetHundredthsGram > 0) ||
                ((sequenceController?.takeIf { it.active }?.document?.targetHundredthsGram ?: 0) > 0)
        val mockRuntime = mock
        val sleepSupported = snap.coffeeState == DeviceState.READY &&
            (mockRuntime != null || coffeeFirmware != null)
        return OpenMcpDeviceSnapshot(
            serviceAvailable = running,
            mockMode = mockRuntime != null,
            coffeeState = snap.coffeeState,
            scaleState = snap.scaleState,
            coffeeAutoReconnectPaused = autoConnect.paused(DeviceRole.COFFEE),
            scaleAutoReconnectPaused = autoConnect.paused(DeviceRole.BOOKOO),
            coffeeTelemetry = snap.coffee,
            coffeeTelemetryAtMs = snap.coffeeAt,
            nowMonotonicMs = elapsedNow(),
            shotState = shotState,
            manualShotActive = manualShotActive,
            scalePreflight = scalePreflight,
            sequenceActive = sequenceController?.active == true,
            targetWeightActive = targetWeightActive,
            preheatActive = brewPreparation.active || mockRuntime?.preheatActive == true,
            tareState = tareState,
            cupResetBusy = cupResetBusy,
            scheduleBusy = scheduleBusy,
            splitWriteOwned = machineOperations?.splitOwned == true,
            settingWriteState = blockingSettingWriteState,
            sleepNowState = sleepNowState,
            machineControlSafetyMessage = machineControlSafetyMessage,
            settingWriteUnresolved = false,
            sleepNowUnresolved = false,
            sleepSupported = sleepSupported,
        )
    }

    /**
     * Main-thread disconnect invoked only after [GatedOpenMcpDeviceController] passes all safety gates.
     * Real BLE reuses [disconnect] verbatim (which disconnects the hub session and pauses auto-reconnect);
     * Mock mode updates the deterministic fixture state and pauses auto-reconnect so QA can verify E2E.
     */
    internal fun mcpDisconnectDevice(role: DeviceRole): Boolean {
        val mockRuntime = mock
        if (mockRuntime != null) {
            applyMockMcpDisconnect(mockRuntime, role, { r, paused -> autoConnect.pause(r, paused) }) {
                refreshMock(mockRuntime)
            }
            if (role == DeviceRole.COFFEE) {
                event(ResourceMessage(R.string.service_disconnect, getString(R.string.home_coffee)), "mcp.mock.disconnect.coffee")
            } else {
                event(ResourceMessage(R.string.service_disconnect, getString(R.string.home_scale)), "mcp.mock.disconnect.scale")
            }
            return true
        }
        return disconnect(role)
    }
    /** UI intent revocation only; it cannot authorize, cancel or replay a machine operation. */
    private fun interruptUpdateInstallation() {
        (application as? MobileApplication)?.let { app -> runCatching { app.releaseUpdates.interruptInstallLease() } }
    }
    fun tareScale(): String? {
        interruptUpdateInstallation()
        if (mock != null) {
            val result = mock.tare()
            if (result == null) {
                scaleConnectionEpoch++
                refreshMock(mock)
                event(ResourceMessage(R.string.service_tare_mock), "mock.tare")
            }
            return result
        }
        if (manualShotActive) return getString(R.string.service_tare_manual_block)
        val current = hub ?: return getString(R.string.service_unavailable)
        if (ShotGate.active(shotState)) return getString(R.string.service_tare_shot_block)
        if (snapshot.scaleState != DeviceState.READY) return getString(R.string.service_tare_not_ready)
        if (!current.scaleCapabilities.tare && current.scaleCapabilities.softwareTare) {
            val now = elapsedNow()
            val live = LiveTelemetry.scale(snapshot.scaleObservation, snapshot.scaleState, now)
                ?: return getString(R.string.scale_tare_stale_hint)
            manualSoftwareTareOffsetHundredthsGram = live.hundredthsGram
            scaleConnectionEpoch++
            beanDoseCapture.reset()
            scaleTrend.clear()
            scaleTrend.observe(displayScaleObservation(live), snapshot.scaleState, now)
            event(ResourceMessage(R.string.scale_software_tare_applied), "scale.software_tare_applied")
            return null
        }
        if (tareState in setOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO))
            return getString(R.string.service_tare_waiting)
        val scaleAddress=current.scaleAddress
        scaleConnectionEpoch++ // A tare attempt invalidates any bean stability window.
        beanDoseCapture.reset()
        event(ResourceMessage(R.string.service_tare_requested), "scale.tare_requested")
        current.tareScale({
            io.openhoyi.session.StandaloneTareDispatchPermit.allows(scaleAddress,current.scaleAddress,
                hub === current,snapshot.scaleState==DeviceState.READY,manualShotActive,shotState)
        }) done@{ result ->
            if(hub !== current)return@done
            logTarePhase(tareState)
            lastTareState = tareState
            when (tareState) {
                StandaloneTare.State.WAITING_ZERO -> event(ResourceMessage(R.string.service_tare_written), "scale.tare_written")
                StandaloneTare.State.UNKNOWN -> event(ResourceMessage(R.string.service_tare_unknown), "scale.tare_unknown")
                else -> if (result !is OperationResult.Success) event(ResourceMessage(R.string.service_tare_failed), "scale.tare_failed")
            }
        }
        return null
    }
    private fun permitsOrdinaryWrite(current:NativeDeviceHub,address:String,token:Long,
        request:MachineWriteDispatchPermit.Request):Boolean = holdsMachineWriter() && hub === current && snapshot.coffeeState == DeviceState.READY &&
        MachineWriteDispatchPermit.allows(token,request,MachineWriteDispatchPermit.Context(machineWriteRecovery,
            address,current.coffeeAddress,manualShotActive,shotRecovery.pending,ShotGate.active(shotState),brewPreparation.active))

    private fun boilerRecoveryProductSafe():Boolean = holdsMachineWriter() && !manualShotActive && !shotRecovery.pending &&
        !io.openhoyi.session.DeviceConnectionGate.unsettled(shotState) && !brewPreparation.active && !cupResetBusy && !scheduleBusy &&
        sleepNow.state !in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP,SleepNowTracker.State.UNKNOWN)
    private fun scheduleRecoveryProductSafe():Boolean = holdsMachineWriter() && !manualShotActive && !shotRecovery.pending &&
        !io.openhoyi.session.DeviceConnectionGate.unsettled(shotState) && !brewPreparation.active && !cupResetBusy &&
        settingsWrite.state !in setOf(SettingsWriteTracker.State.WRITING,SettingsWriteTracker.State.WAITING_READBACK,
            SettingsWriteTracker.State.UNKNOWN) &&
        sleepNow.state !in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP,SleepNowTracker.State.UNKNOWN)
    private fun attemptBoilerFallback() {
        if(BuildConfig.MANUAL_REAL_BLE_EXISTING_ID || v2SettingEvidence)return
        val pending=boilerFallback ?: return
        val current=hub ?: return
        val now=elapsedNow()
        if(pending.used || now<pending.startedAt+3000 || now>=pending.startedAt+6000 ||
            current!==pending.hub || current.coffeeGeneration!=pending.generation ||
            !machineWriteRecovery.owns(pending.owner) || !boilerRecoveryProductSafe() ||
            !permitsOrdinaryWrite(current,pending.address,pending.token,
                MachineWriteDispatchPermit.Request.BoilerSettingsRefresh(settingsWrite)) || !current.canReconnectBoilerSettings)return
        pending.used=true // connect synchronously publishes DISCONNECTED; consume before any observer.
        val started=current.reconnectBoilerSettings({hub===current && machineWriteRecovery.owns(pending.owner) &&
            boilerRecoveryProductSafe() && current.coffeeGeneration==pending.generation &&
            permitsOrdinaryWrite(current,pending.address,pending.token,
                MachineWriteDispatchPermit.Request.BoilerSettingsRefresh(settingsWrite))},
            {hub===current && machineWriteRecovery.owns(pending.owner) && boilerRecoveryProductSafe()})
        logs.record("settings.reconnect",mapOf("ownerId" to ownerId,"outcome" to if(started)"started" else "rejected"))
    }
    internal val machineModeWritePending:Boolean get()=MachineModePendingPresentation.active(
        machineWriteRecovery.owns(settingRecoveryOwner),machineWriteRecovery.kind,machineWriteRecovery.address,
        hub?.coffeeAddress,snapshot.coffeeState,settingsWrite.change,settingsWrite.state)
    // The native hub only exposes coffeeAddress when READY. Its explicit boiler reconnect
    // marker is itself tied to the replacement session generation and the very same address.
    internal val boilerDisplayAddress: String? get() = hub?.coffeeAddress ?: boilerFallback?.takeIf {
        it.used && hub === it.hub && boilerReadbackReconnecting && machineWriteRecovery.owns(it.owner)
    }?.address
    internal val boilerDialDisplayIdentity: Any? get() {
        if (!running) return null
        mock?.let { return it.takeIf { snapshot.coffeeState == DeviceState.READY } }
        val current = hub ?: return null
        val address = boilerDisplayAddress?.lowercase() ?: return null
        val generation = current.coffeeGeneration
        val reconnect = boilerFallback?.takeIf { it.used && current === it.hub &&
            address.equals(it.address, true) && machineWriteRecovery.owns(it.owner) &&
            (boilerReadbackReconnecting || generation == it.generation + 1) }
        if (snapshot.coffeeState != DeviceState.READY && reconnect == null) return null
        val rebound = boilerDisplayRebound?.takeIf { address.equals(it.address, true) && generation == it.generation }
        return reconnect?.displayIdentity ?: rebound?.identity ?: Triple(current, address, generation)
    }
    internal val boilerPresentationSession: Any? get() {
        if (!running || snapshot.coffeeState != DeviceState.READY) return null
        mock?.let { return it }
        val active = hub ?: return null
        val address = active.coffeeAddress ?: return null
        return Triple(active, address, active.coffeeGeneration)
    }
    internal val ownsBoilerDisplayWrite: Boolean get() =
        splitBoiler?.let { splitBinding()?.source === it.binding.source } == true ||
        (machineWriteRecovery.owns(settingRecoveryOwner) &&
            boilerDisplayAddress?.let(machineWriteRecovery::matchesDevice) == true)
    val boilerReadbackRecoveryActive:Boolean get()=HomeBoilerSwitchPresentation.localProgress(
        machineWriteRecovery.owns(settingRecoveryOwner),settingsWrite.change,settingsWrite.state,
        boilerReadbackReconnecting,boilerSettingsRecoveryBusy)
    val boilerReadbackReconnecting:Boolean get()=hub?.boilerReadbackReconnecting==true
    private fun recordBoilerRefresh(manual:Boolean,attempt:Int,result:OperationResult) {
        logs.record("settings.refresh",mapOf("ownerId" to ownerId,"manual" to manual.toString(),
            "attempt" to attempt.toString(),"outcome" to when(result) {
                is OperationResult.Success->"transport_success"
                is OperationResult.Failed->"failed"
                is OperationResult.Cancelled->"cancelled"
                is OperationResult.Unknown->"unknown"
            }))
    }
    val boilerSettingsRecoveryBusy:Boolean get()=hub?.boilerSettingsRecoveryBusy==true
    val canRefreshUnknownBoilerSettings:Boolean get() {
        val token=settingsWrite.boilerRecoveryToken() ?: return false
        val current=hub ?: return false
        val address=machineWriteRecovery.address ?: return false
        val owner=settingRecoveryOwner ?: return false
        return machineWriteRecovery.owns(owner) && boilerRecoveryProductSafe() && current.canRefreshUnknownBoilerSettings &&
            permitsOrdinaryWrite(current,address,token,MachineWriteDispatchPermit.Request.BoilerSettingsRecovery(settingsWrite))
    }
    fun refreshUnknownBoilerSettings():String? {
        if(!canRefreshUnknownBoilerSettings)return getString(R.string.service_setting_unresolved)
        val current=requireNotNull(hub)
        val token=requireNotNull(settingsWrite.boilerRecoveryToken())
        val address=requireNotNull(machineWriteRecovery.address)
        val owner=requireNotNull(settingRecoveryOwner)
        lastUnknownSettingRecoveryAt=elapsedNow()
        current.refreshUnknownBoilerSettings({machineWriteRecovery.owns(owner) && boilerRecoveryProductSafe() &&
            permitsOrdinaryWrite(current,address,token,MachineWriteDispatchPermit.Request.BoilerSettingsRecovery(settingsWrite))}) {attempt,result->
            recordBoilerRefresh(true,attempt,result)
        }
        return null
    }
    private fun recordScheduleRefresh(manual: Boolean, attempt: Int, result: OperationResult) {
        logs.record("sleep_schedule.refresh", mapOf(
            "ownerId" to ownerId, "manual" to manual.toString(),
            "attempt" to attempt.toString(), "outcome" to when (result) {
                is OperationResult.Success -> "transport_success"
                is OperationResult.Failed -> "failed"
                is OperationResult.Cancelled -> "cancelled"
                is OperationResult.Unknown -> "unknown"
            }))
    }
    val sleepScheduleRecoveryBusy: Boolean get() = hub?.sleepScheduleRecoveryBusy == true
    private fun unresolvedSplitScheduleChoice(current: NativeDeviceHub, split: SplitPending): CanonicalMachineOperationBroker.RecoveryChoice? {
        val broker = machineOperations ?: return null
        val binding = splitBinding() ?: return null
        if (hub !== current || split.binding.source !== binding.source) return null
        if (!splitReadbackRefreshSafe() || scheduleWrite.state != SleepScheduleWriteTracker.State.UNKNOWN) return null
        if (settingsWrite.state in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)) return null
        val choice = broker.recoveryChoices().firstOrNull {
            it.entry.kind == SplitMachineWriteJournal.Kind.SCHEDULE &&
                it.entry.address.equals(binding.source.address, ignoreCase = true)
        } ?: return null
        // Once fresh post-unknown 0x83 0x40 + 0x83 0x80 arrive, stop polling 0x01 and wait for explicit resolution.
        return choice.takeIf { splitObservation(it) == null }
    }
    val canRefreshUnknownSleepSchedule: Boolean get() {
        val current = hub ?: return false
        if (!current.canRefreshUnknownSleepSchedule) return false
        val split = splitWeek
        if (split != null) return unresolvedSplitScheduleChoice(current, split) != null
        if (!scheduleRecoveryProductSafe()) return false
        val token = scheduleWrite.readbackRecoveryToken() ?: return false
        val address = machineWriteRecovery.address ?: return false
        val owner = scheduleRecoveryOwner ?: return false
        return machineWriteRecovery.owns(owner) &&
            permitsOrdinaryWrite(current, address, token, MachineWriteDispatchPermit.Request.ScheduleReadbackRecovery(scheduleWrite))
    }
    fun refreshUnknownSleepSchedule(): String? {
        if (!canRefreshUnknownSleepSchedule) return getString(R.string.service_write_schedule_previous_unknown)
        val current = requireNotNull(hub)
        val split = splitWeek
        lastUnknownScheduleRecoveryAt = elapsedNow()
        if (split != null) {
            current.refreshUnknownSleepSchedule({
                splitWeek === split && unresolvedSplitScheduleChoice(current, split) != null
            }) { attempt, result -> recordScheduleRefresh(true, attempt, result) }
            return null
        }
        val token = requireNotNull(scheduleWrite.readbackRecoveryToken())
        val address = requireNotNull(machineWriteRecovery.address)
        val owner = requireNotNull(scheduleRecoveryOwner)
        current.refreshUnknownSleepSchedule({
            machineWriteRecovery.owns(owner) && scheduleRecoveryProductSafe() &&
                permitsOrdinaryWrite(current, address, token, MachineWriteDispatchPermit.Request.ScheduleReadbackRecovery(scheduleWrite))
        }) { attempt, result -> recordScheduleRefresh(true, attempt, result) }
        return null
    }
    private var unknownSettingTokenSeen: Long? = null
    private var unknownSettingEnteredAt = 0L
    private var lastUnknownSettingRecoveryAt: Long? = null
    private var unknownScheduleTokenSeen: Long? = null
    private var unknownScheduleEnteredAt = 0L
    private var lastUnknownScheduleRecoveryAt: Long? = null
    private var unknownTemperatureActive = false
    private var unknownTemperatureEnteredAt = 0L
    private var lastUnknownTemperatureRecoveryAt: Long? = null
    private var recoveryReadbackKeySeen: Triple<MachineWriteRecoveryState.Kind?, String?, Long>? = null
    private var recoveryReadbackObservedAt = 0L
    private var lastRecoveryReadbackRefreshAt: Long? = null

    private fun canDispatchRecoveryReadbackRefresh(
        current: NativeDeviceHub,
        expectedGeneration: Long,
        expectedKind: MachineWriteRecoveryState.Kind,
    ): Boolean {
        if (hub !== current || current.coffeeGeneration != expectedGeneration) return false
        if (!holdsMachineWriter() || snapshot.coffeeState != DeviceState.READY) return false
        if (coffeeDownlinkControlUnresponsive || opaqueV2RecoveryFence || machineOperations?.splitOwned == true) return false
        if (machineWriteRecovery.kind != expectedKind || !machineWriteRecovery.matchesDevice(current.coffeeAddress)) return false
        if (manualShotActive || ShotGate.active(shotState) || shotRecovery.pending ||
            leverInFlight != null || leverStore.active) return false
        if (brewPreparation.active || cupResetBusy || scheduleBusy ||
            MachineRecoveryActivity.isBusy(settingsWrite.state) ||
            MachineRecoveryActivity.isBusy(sleepNow.state)) return false
        val now = elapsedNow()
        val idle = snapshot.coffee as? IdleTelemetry ?: return false
        if (!TelemetryFreshness.isFresh(snapshot.coffeeAt, now) ||
            idle.sleepStateRaw != 0 ||
            !io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)) return false
        if (v2SettingEvidence) {
            val nativeIdle = current.latestNativeIdle ?: return false
            if (nativeIdle.value !== idle || !TelemetryFreshness.isFresh(nativeIdle.capturedAtMs, now)) return false
        }
        return true
    }

    private fun autoRecoverUnknownReadbacks() {
        if (fixtureClock != null || mock != null || !running || !appVisibility.visible) return
        val now = elapsedNow()
        val settingToken = settingsWrite.boilerRecoveryToken()
        if (settingToken != unknownSettingTokenSeen) {
            unknownSettingTokenSeen = settingToken
            unknownSettingEnteredAt = if (settingToken != null) now else 0L
        }
        if (settingToken != null && canRefreshUnknownBoilerSettings && !boilerSettingsRecoveryBusy) {
            val anchor = lastUnknownSettingRecoveryAt?.let { maxOf(unknownSettingEnteredAt, it) } ?: unknownSettingEnteredAt
            if (now - anchor >= 15_000L) {
                refreshUnknownBoilerSettings()
                return
            }
        }
        val scheduleToken = scheduleWrite.readbackRecoveryToken()
        if (scheduleToken != unknownScheduleTokenSeen) {
            unknownScheduleTokenSeen = scheduleToken
            unknownScheduleEnteredAt = if (scheduleToken != null) now else 0L
        }
        if (scheduleToken != null && canRefreshUnknownSleepSchedule && !sleepScheduleRecoveryBusy) {
            val anchor = lastUnknownScheduleRecoveryAt?.let { maxOf(unknownScheduleEnteredAt, it) } ?: unknownScheduleEnteredAt
            if (now - anchor >= 15_000L) {
                refreshUnknownSleepSchedule()
                return
            }
        }
        val tempNeedsRecovery = boilerTargetNeedsReadback()
        if (tempNeedsRecovery != unknownTemperatureActive) {
            unknownTemperatureActive = tempNeedsRecovery
            unknownTemperatureEnteredAt = if (tempNeedsRecovery) now else 0L
        }
        if (tempNeedsRecovery && canRefreshBoilerTarget()) {
            val anchor = lastUnknownTemperatureRecoveryAt?.let { maxOf(unknownTemperatureEnteredAt, it) } ?: unknownTemperatureEnteredAt
            if (now - anchor >= 15_000L) {
                refreshBoilerTargetBaseline()
                return
            }
        }
        val current = hub
        val recoveryKind = machineWriteRecovery.kind
        val readbackKey = if (current != null &&
            snapshot.coffeeState == DeviceState.READY &&
            recoveryKind in setOf(
                MachineWriteRecoveryState.Kind.SETTING,
                MachineWriteRecoveryState.Kind.CUP_RESET,
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            )
        ) {
            Triple(recoveryKind, current.coffeeAddress?.uppercase(), current.coffeeGeneration)
        } else null
        if (readbackKey != recoveryReadbackKeySeen) {
            recoveryReadbackKeySeen = readbackKey
            recoveryReadbackObservedAt = if (readbackKey != null) now else 0L
            lastRecoveryReadbackRefreshAt = null
        }
        if (current != null && recoveryKind != null && readbackKey != null) {
            val idle = snapshot.coffee as? IdleTelemetry
            val nativeIdle = current.latestNativeIdle?.takeIf {
                it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs, now)
            }
            val awakeClearIdleFresh = idle != null &&
                TelemetryFreshness.isFresh(snapshot.coffeeAt, now) &&
                idle.sleepStateRaw == 0 &&
                io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits) &&
                (!v2SettingEvidence || nativeIdle != null)
            val alreadyFresh = when (recoveryKind) {
                MachineWriteRecoveryState.Kind.SETTING -> hasFreshSettingsForAutoClear(current, now)
                MachineWriteRecoveryState.Kind.CUP_RESET -> hasFreshCupPairForAutoClear(current, idle, nativeIdle, now)
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> hasFreshSchedulePairForAutoClear(current, nativeIdle, now)
                else -> true
            }
            val specificEligible = when (recoveryKind) {
                MachineWriteRecoveryState.Kind.SETTING -> canRefreshUnknownBoilerSettings
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> canRefreshUnknownSleepSchedule
                else -> false
            }
            val shouldRefresh = holdsMachineWriter() && MachineWriteAutoClearPolicy.shouldRequestRecoveryReadback(
                MachineWriteAutoClearPolicy.RecoveryReadbackRefreshFacts(
                    recoveryKind = recoveryKind,
                    recoveryMatchesConnectedDevice = machineWriteRecovery.matchesDevice(current.coffeeAddress),
                    connectedReady = snapshot.coffeeState == DeviceState.READY,
                    downlinkControlUnresponsive = coffeeDownlinkControlUnresponsive,
                    opaqueV2RecoveryFence = opaqueV2RecoveryFence,
                    splitOwned = machineOperations?.splitOwned == true,
                    awakeClearIdleFresh = awakeClearIdleFresh,
                    extractionActive = manualShotActive || ShotGate.active(shotState),
                    shotRecoveryPending = shotRecovery.pending,
                    leverActive = leverInFlight != null || leverStore.active,
                    otherWriteBusy = brewPreparation.active || cupResetBusy || scheduleBusy ||
                        MachineRecoveryActivity.isBusy(settingsWrite.state) ||
                        MachineRecoveryActivity.isBusy(sleepNow.state),
                    refreshBusy = staleSettingsRefreshBusy || boilerSettingsRecoveryBusy || sleepScheduleRecoveryBusy,
                    canRefreshStaleSettings = current.canRefreshStaleSettings,
                    specificRecoveryRefreshEligible = specificEligible,
                    alreadyHasFreshEvidence = alreadyFresh,
                    settingsState = settingsWrite.state,
                    cupResetState = cupReset.state,
                    scheduleState = scheduleWrite.state,
                    elapsedSinceObservedMs = (now - recoveryReadbackObservedAt).coerceAtLeast(0L),
                    elapsedSinceLastRefreshMs = lastRecoveryReadbackRefreshAt?.let { (now - it).coerceAtLeast(0L) },
                ),
            )
            if (shouldRefresh) {
                val expectedGeneration = current.coffeeGeneration
                lastRecoveryReadbackRefreshAt = now
                staleSettingsRefreshBusy = true
                noteSettingsReadbackGap(now)
                logs.record("recovery.readback_refresh_started", mapOf(
                    "ownerId" to ownerId,
                    "kind" to recoveryKind.name,
                ))
                current.refreshStaleSettings({
                    canDispatchRecoveryReadbackRefresh(current, expectedGeneration, recoveryKind)
                }, forceFreshReadback = true) { result ->
                    staleSettingsRefreshBusy = false
                    logs.record("recovery.readback_refresh_finished", mapOf(
                        "ownerId" to ownerId,
                        "kind" to recoveryKind.name,
                        "result" to result.javaClass.simpleName,
                    ))
                }
            }
        }
    }
    /** Explicit read-only 0x01 sync when entering Machine Settings (if missing/recovering) or tapping refresh; never replays writes. */
    internal fun requestMachineSettingsReadback(includeMissingSchedule: Boolean = true, force: Boolean = false): Boolean {
        if (mock != null || snapshot.coffeeState != DeviceState.READY) return false
        val now = elapsedNow()
        if (settingsWrite.state == SettingsWriteTracker.State.UNKNOWN && canRefreshUnknownBoilerSettings) {
            if (lastUnknownSettingRecoveryAt?.let { now - it < 2_000L } == true) return false
            return refreshUnknownBoilerSettings() == null
        }
        if (scheduleWrite.state == SleepScheduleWriteTracker.State.UNKNOWN && canRefreshUnknownSleepSchedule) {
            if (lastUnknownScheduleRecoveryAt?.let { now - it < 2_000L } == true) return false
            return refreshUnknownSleepSchedule() == null
        }
        if (boilerTargetNeedsReadback() && canRefreshBoilerTarget()) {
            return refreshBoilerTargetBaseline()
        }
        val scheduleNeedsReadback = includeMissingSchedule &&
            !sleepScheduleFresh && !sleepSchedulePairObserved && !sleepScheduleAwaitingSecondPart
        if (force || !machineSettingsFresh || scheduleNeedsReadback) {
            return refreshStaleMachineSettings(explicit = true, includeMissingSchedule = includeMissingSchedule, force = force)
        }
        return false
    }

    private val boilerTargetSteps = BoilerTargetSteps()
    private val boilerTargetPump = Runnable { pumpBoilerTargets() }
    private fun boilerTargetSession(): Any? {
        if (snapshot.coffeeState != DeviceState.READY) return null
        mock?.let { return it }
        val current = hub ?: return null
        val address = current.coffeeAddress ?: return null
        return Triple(current, address, current.coffeeGeneration)
    }
    private fun measuredTarget(boiler: BoilerTargetSteps.Boiler): Int? = snapshot.settings?.let {
        if (boiler == BoilerTargetSteps.Boiler.BREW) it.brewTemperatureC else it.steamTemperatureC
    }
    internal fun boilerTargetDisplay(boiler: BoilerTargetSteps.Boiler) =
        boilerTargetSteps.target(boiler, measuredTarget(boiler))
    internal fun boilerTargetFeedback(boiler: BoilerTargetSteps.Boiler) = boilerTargetSteps.feedback(boiler)
    internal fun boilerTargetNeedsReadback(): Boolean = mock == null &&
        boilerTargetSteps.needsReadback(temperatureWrite.state)
    internal fun canRefreshBoilerTarget(): Boolean = boilerTargetNeedsReadback() &&
        !staleSettingsRefreshBusy && settingsRefreshSafe() && hub?.canRefreshStaleSettings == true
    internal fun refreshBoilerTargetBaseline(): Boolean {
        val identity = boilerTargetSession() ?: return false
        val current = hub ?: return false
        if (!canRefreshBoilerTarget()) return false
        boilerTargetSteps.sessionChanged(identity)
        val serialBefore = settingsSampleSerial
        val now = elapsedNow()
        lastUnknownTemperatureRecoveryAt = now
        staleSettingsRefreshBusy = true
        noteSettingsReadbackGap(now)
        current.refreshStaleSettings({ boilerTargetSession() == identity && settingsRefreshSafe() },
            forceFreshReadback = true) { result ->
            staleSettingsRefreshBusy = false
            if (result is OperationResult.Success && boilerTargetSession() == identity && snapshot.settings != null)
                boilerTargetSteps.proveNewBaseline(identity, serialBefore, settingsSampleSerial)
        }
        return true
    }

    internal fun mayStepBoilerTarget(): Boolean = appVisibility.visible && !routineSettingQueue.active &&
        boilerTargetSession() != null &&
        boilerTargetSteps.acceptsAlongsideTemperature(temperatureWrite.state) &&
        (MachineSettingsEditGate.allowed(this) ||
            boilerTargetSteps.active && temperatureWrite.busy && machineControlSafetyMessage == null &&
            boilerRecoveryProductSafe())

    internal fun homeBoilerTargetInteraction(boiler: BoilerTargetSteps.Boiler, delta: Int): Any? {
        if (boilerTargetSteps.active || !mayStepBoilerTarget()) return null
        val session = boilerTargetSession() ?: return null
        val observed = measuredTarget(boiler)
        if (boiler.steppedTarget(observed, delta) == null) return null
        return Triple(session, hub?.coffeeReadbackCursor?.source, observed)
    }

    internal fun stepHomeBoilerTarget(boiler: BoilerTargetSteps.Boiler, delta: Int): Boolean =
        homeBoilerTargetInteraction(boiler, delta) != null && stepBoilerTarget(boiler, delta)

    internal val boilerTargetDisplayWriteActive get() = boilerTargetSteps.active

    internal fun stepBoilerTarget(boiler: BoilerTargetSteps.Boiler, delta: Int): Boolean {
        boilerTargetSteps.sessionChanged(boilerTargetSession())
        if (!mayStepBoilerTarget() || !boilerTargetSteps.step(boiler, delta, measuredTarget(boiler))) return false
        pumpBoilerTargets()
        return true
    }
    private fun pumpBoilerTargets() {
        handler.removeCallbacks(boilerTargetPump)
        boilerTargetSteps.sessionChanged(boilerTargetSession())
        if (!boilerTargetSteps.active) return
        if (boilerTargetSteps.inFlight != null) {
            boilerTargetSteps.observe(if (mock != null) pendingSetting else temperatureWrite.change,
                if (mock != null) settingWriteState else temperatureWrite.state)
        }
        if (boilerTargetSteps.inFlight == null && boilerTargetSteps.active) {
            if (!appVisibility.visible || !MachineSettingsEditGate.allowed(this)) {
                boilerTargetSteps.stop(BoilerTargetSteps.Feedback.NOT_SENT)
                return
            }
            val next = boilerTargetSteps.next() ?: return
            val change = next.boiler.change(next.value)
            if (measuredTarget(next.boiler) == next.value) {
                boilerTargetSteps.observe(change, SettingsWriteTracker.State.CONFIRMED)
            } else if (applyMachineSetting(change) != null) {
                boilerTargetSteps.stop(BoilerTargetSteps.Feedback.NOT_SENT)
            } else if (mock != null) {
                boilerTargetSteps.observe(pendingSetting, settingWriteState)
            }
        }
        if (boilerTargetSteps.active) handler.postDelayed(boilerTargetPump, 100L)
    }

    private val routineSettingQueue = MachineSettingsWriteQueue()
    private val routineSettingPump = Runnable { pumpRoutineSettings() }
    private var routineCompanionWaitSinceMs: Long? = null

    internal val machineSettingInFlightSlot: MachineSettingsWriteQueue.Slot? get() = routineSettingQueue.inFlightSlot
    internal val machineSettingQueueActive: Boolean get() = routineSettingQueue.active
    internal val machineSettingQueueCount: Int get() = routineSettingQueue.queuedCount
    internal fun machineSettingSlotFeedback(slot: MachineSettingsWriteQueue.Slot): MachineSettingsWriteQueue.Feedback? =
        routineSettingQueue.feedback(slot)
    internal fun machineSettingQueuedIntent(slot: MachineSettingsWriteQueue.Slot): MachineSettingsWriteQueue.Intent? =
        routineSettingQueue.queuedIntent(slot)
    internal fun cancelQueuedMachineSetting(slot: MachineSettingsWriteQueue.Slot): Boolean {
        val removed = routineSettingQueue.cancelQueued(slot)
        if (removed) pumpRoutineSettings()
        return removed
    }
    internal fun clearMachineSettingQueueNotices(slots: Set<MachineSettingsWriteQueue.Slot>? = null) {
        routineSettingQueue.clearNotices(slots)
    }

    internal fun submitMachineSetting(change: MachineSettingChange): String? {
        clearPendingIdleFreshStart()
        val intent = MachineSettingsWriteQueue.Intent.fromChange(change)
        if (intent == null) {
            if (routineSettingQueue.active) return getString(R.string.service_write_setting_pending)
            return changeMachineSetting(change)
        }
        routineSettingQueue.sessionChanged(boilerTargetSession())
        if (routineSettingQueue.inFlightSlot == intent.slot) {
            return getString(R.string.service_write_setting_pending)
        }
        if (!appVisibility.visible || !MachineSettingsEditGate.canQueueSetting(this, intent.slot)) {
            if (routineSettingQueue.active || temperatureWrite.busy ||
                temperatureWrite.state == SettingsWriteTracker.State.WAITING_READBACK) {
                return getString(R.string.service_write_setting_pending)
            }
            return changeMachineSetting(change)
        }
        if (change is MachineSettingChange.SleepScheduleEnabled && change.enabled && !sleepScheduleFresh) {
            return changeMachineSetting(change)
        }
        if (change is MachineSettingChange.LeverMode &&
            !io.openhoyi.session.MachineModeFirmwarePolicy.permits(change, coffeeFirmware)) {
            return getString(R.string.slow_global_firmware_required)
        }
        if (!routineSettingQueue.active) {
            clearQuietNonSafetyRecoveryIfIdle("submit_setting")
        }
        if (!routineSettingQueue.enqueue(intent, snapshot.settings)) return null
        return pumpRoutineSettings()
    }

    private fun routineChannelState(channel: MachineSettingsWriteQueue.Channel): Pair<MachineSettingChange?, SettingsWriteTracker.State> =
        if (mock != null) {
            pendingSetting to settingWriteState
        } else when (channel) {
            MachineSettingsWriteQueue.Channel.TEMPERATURE -> temperatureWrite.change to temperatureWrite.state
            MachineSettingsWriteQueue.Channel.ORDINARY,
            MachineSettingsWriteQueue.Channel.SPLIT_BOILER -> settingsWrite.change to settingsWrite.state
        }

    private fun stopRoutineQueue(reason: String) {
        routineCompanionWaitSinceMs = null
        logs.record("settings.queue_stopped", mapOf("ownerId" to ownerId, "reason" to reason))
        routineSettingQueue.stop(MachineSettingsWriteQueue.Feedback.NOT_SENT)
    }

    private fun cancelPendingRoutineSettings(reason: String) {
        if (!routineSettingQueue.active) return
        if (routineSettingQueue.inFlight == null) {
            stopRoutineQueue(reason)
        } else if (routineSettingQueue.cancelPending()) {
            routineCompanionWaitSinceMs = null
            logs.record("settings.queue_pending_cancelled", mapOf("ownerId" to ownerId, "reason" to reason))
        }
    }

    private fun pumpRoutineSettings(): String? {
        handler.removeCallbacks(routineSettingPump)
        routineSettingQueue.sessionChanged(boilerTargetSession())
        if (!routineSettingQueue.active) {
            routineCompanionWaitSinceMs = null
            return null
        }
        routineSettingQueue.inFlight?.let { active ->
            val (observedChange, observedState) = routineChannelState(active.channel)
            routineSettingQueue.observe(active.channel, observedChange, observedState)
        }
        if (routineSettingQueue.inFlight != null && routineSettingQueue.queuedCount > 0) {
            val interruptReason = when {
                !appVisibility.visible -> "not_visible"
                manualShotActive -> "manual_shot"
                ShotGate.active(shotState) -> "shot_active"
                brewPreparation.active -> "preheat_active"
                else -> null
            }
            if (interruptReason != null) {
                cancelPendingRoutineSettings(interruptReason)
            }
        }
        var immediateBlock: String? = null
        if (routineSettingQueue.inFlight == null && routineSettingQueue.active) {
            val stopReason = when {
                !appVisibility.visible -> "not_visible"
                manualShotActive -> "manual_shot"
                ShotGate.active(shotState) -> "shot_active"
                brewPreparation.active -> "preheat_active"
                hasUnresolvedSafetyBlockForSettingQueue -> "safety_block"
                settingsWrite.state == SettingsWriteTracker.State.UNKNOWN -> "settings_UNKNOWN"
                temperatureWrite.state == SettingsWriteTracker.State.UNKNOWN -> "temp_UNKNOWN"
                sleepNowUnresolved -> "sleep_unresolved"
                cupResetBusy -> "cup_busy"
                scheduleBusy -> "schedule_busy"
                else -> null
            }
            if (stopReason != null) {
                stopRoutineQueue(stopReason)
                return null
            }
            val syncBusy = boilerTargetSteps.active ||
                blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK) ||
                temperatureWrite.busy ||
                temperatureWrite.state == SettingsWriteTracker.State.WAITING_READBACK
            if (!syncBusy) {
                if (!MachineSettingsEditGate.allowed(this)) {
                    stopRoutineQueue("edit_gate_disallowed")
                    return null
                }
                val observed = snapshot.settings
                if (observed == null) {
                    stopRoutineQueue("settings_missing")
                    return null
                }
                val nextIntent = routineSettingQueue.peekNext(observed)
                if (nextIntent != null) {
                    val resolved = nextIntent.resolve(observed)
                    if (resolved == null) {
                        stopRoutineQueue("resolve_failed")
                        return null
                    }
                    val waitingCompanion = mock == null &&
                        (resolved is MachineSettingChange.StandbyDelay || resolved is MachineSettingChange.StandbyTemperature) &&
                        !temperatureWrite.companionAvailable(resolved, settingsSampleSerial, hub?.coffeeAddress)
                    if (waitingCompanion) {
                        val now = elapsedNow()
                        val started = routineCompanionWaitSinceMs ?: now.also { routineCompanionWaitSinceMs = it }
                        if (now - started >= 6_000L) {
                            stopRoutineQueue("companion_timeout")
                            return null
                        }
                    } else {
                        routineCompanionWaitSinceMs = null
                        val channel = when {
                            SettingsReadbackPolicy.isBoiler(resolved) && allowsSplitBoiler() ->
                                MachineSettingsWriteQueue.Channel.SPLIT_BOILER
                            SettingsReadbackPolicy.isTemperature(resolved) ->
                                MachineSettingsWriteQueue.Channel.TEMPERATURE
                            else -> MachineSettingsWriteQueue.Channel.ORDINARY
                        }
                        val blocked = applyMachineSetting(resolved)
                        if (blocked != null) {
                            stopRoutineQueue("apply_blocked:$blocked")
                            immediateBlock = blocked
                            return immediateBlock
                        }
                        routineSettingQueue.markDispatched(nextIntent, resolved, channel)
                        if (mock != null) {
                            routineSettingQueue.observe(channel, pendingSetting, settingWriteState)
                        }
                    }
                } else {
                    routineCompanionWaitSinceMs = null
                }
            }
        }
        if (routineSettingQueue.active) handler.postDelayed(routineSettingPump, 100L)
        return immediateBlock
    }

    internal fun machineRecoveryGuide(): MachineRecoveryGuide? {
        val now = elapsedNow()
        val idle = snapshot.coffee as? IdleTelemetry
        val freshAwake = idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true &&
            TelemetryFreshness.isFresh(snapshot.coffeeAt, now)
        val unsentCount = routineSettingQueue.allFeedbacks().values.count {
            it == MachineSettingsWriteQueue.Feedback.NOT_SENT
        }
        val splitChoices = splitRecoveryChoices
        if (splitChoices.isNotEmpty()) {
            val firstChoice = splitChoices.first()
            val connected = snapshot.coffeeState == DeviceState.READY &&
                hub?.coffeeAddress?.equals(firstChoice.entry.address, ignoreCase = true) == true
            val obsReady = splitObservation(firstChoice) != null
            val kind = if (firstChoice.entry.kind == SplitMachineWriteJournal.Kind.SCHEDULE)
                MachineRecoveryGuide.Kind.SLEEP_SCHEDULE else MachineRecoveryGuide.Kind.SPLIT
            val canRefresh = connected && !obsReady && (canRefreshUnknownSleepSchedule ||
                canRefreshUnknownBoilerSettings || (!staleSettingsRefreshBusy && settingsRefreshSafe() && hub?.canRefreshStaleSettings == true))
            return MachineRecoveryGuide.build(
                kind = kind,
                connectedOriginal = connected,
                awakeIdle = freshAwake,
                freshEvidenceReady = obsReady,
                canAcknowledge = obsReady,
                canRefreshReadback = canRefresh,
                refreshBusy = staleSettingsRefreshBusy || boilerSettingsRecoveryBusy || sleepScheduleRecoveryBusy,
                unsentQueueCount = unsentCount,
                isSplit = true,
            )
        }
        if (manualSafetyResource != null) {
            val connected = snapshot.coffeeState == DeviceState.READY && shotRecovery.matchesDevice(hub?.coffeeAddress)
            return MachineRecoveryGuide.build(
                kind = MachineRecoveryGuide.Kind.SHOT,
                connectedOriginal = connected,
                awakeIdle = freshAwake && shotRecoveryClearBlock == null,
                freshEvidenceReady = shotRecoveryClearBlock == null,
                canAcknowledge = shotRecoveryClearBlock == null,
                canRefreshReadback = false,
                refreshBusy = false,
                unsentQueueCount = unsentCount,
            )
        }
        if (opaqueV2RecoveryFence) {
            return MachineRecoveryGuide.build(
                kind = MachineRecoveryGuide.Kind.UNKNOWN,
                connectedOriginal = false,
                awakeIdle = false,
                freshEvidenceReady = false,
                canAcknowledge = false,
                canRefreshReadback = false,
                refreshBusy = false,
            )
        }
        val writeKind = MachineRecoveryWarningPolicy.warningKind(
            machineWriteRecovery.kind,
            brewPreparation.state,
            brewWaitConsumedByActiveShot,
        ) ?: return null
        if (ongoingMachineWrite) return null
        val connected = snapshot.coffeeState == DeviceState.READY && machineWriteRecovery.matchesDevice(hub?.coffeeAddress)
        val current = hub
        val canAck = machineWriteAcknowledgementAvailable && when (writeKind) {
            MachineWriteRecoveryState.Kind.SETTING -> {
                val strict = v2SettingEvidence
                val ownFallback = boilerFallback?.takeIf {
                    strict && current === it.hub && it.owner === settingRecoveryOwner && machineWriteRecovery.owns(it.owner)
                }
                val reassessed = if (ownFallback?.used == true) current?.preheatSettingsBaseline?.takeIf {
                    current.qualifiesBoilerReboundSettings(ordinarySettingRequestedSource, settingsWrite.change, it.value)
                } else null
                val resolved = if (strict) ManualRecoverySettingsEvidence.settingSample(
                    currentSource = current?.coffeeReadbackCursor?.source,
                    originalSource = ordinarySettingRequestedSource,
                    ordinary = current?.latestOrdinaryCoffeeSettings,
                    reassessed = reassessed,
                    allowReconnectedBaseline = ownFallback?.used != true,
                    baseline = current?.preheatSettingsBaseline,
                ) else null
                val report = resolved?.value
                val source = resolved?.source
                val settingsPresent = if (!strict) snapshot.settings != null else
                    report != null && report === snapshot.settings && source != null &&
                        SettingsFreshness.isFresh(resolved.receivedAtMs, now) &&
                        (ordinarySettingRequestedSource !== source || acceptsSettingEvidence(settingsWrite.change, ordinarySettingEvidence, report))
                val nativeIdle = if (strict) current?.latestNativeIdle?.takeIf { it.value === idle } else null
                val evidence = MachineWriteRecoveryState.SettingEvidence(
                    current?.coffeeAddress, settingsPresent, settingsSampleSerial,
                    (!strict || nativeIdle != null) && idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true,
                    if (strict) nativeIdle?.capturedAtMs else snapshot.coffeeAt, now,
                    MachineRecoveryActivity.isBusy(settingsWrite.state),
                )
                connected && machineWriteRecovery.canClearSetting(evidence, recoveryAfterSettingsSerial)
            }
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> {
                val native = current?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs, now) }
                val first = current?.latestNativeWeeklyFirst?.takeIf { it.value === snapshot.sleepFirst }
                val second = current?.latestNativeWeeklySecond?.takeIf { it.value === snapshot.sleepSecond }
                val coherent = first != null && second != null && first.cursor.sequence < second.cursor.sequence &&
                    SleepScheduleFreshness.isFresh(first.value, first.receivedAtMs, second.value, second.receivedAtMs, now)
                val owner = if (v2SettingEvidence && coherent) manualPassiveOwner(PassiveKind.WEEKLY, current,
                    native?.capturedAtMs, first?.receivedAtMs, second?.receivedAtMs) else null
                val evidence = MachineWriteRecoveryState.ScheduleEvidence(
                    current?.coffeeAddress, sleepScheduleFresh && (!v2SettingEvidence || owner != null),
                    firstSleepSerial, secondSleepSerial,
                    idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true,
                    snapshot.coffeeAt, now, scheduleBusy,
                )
                connected && machineWriteRecovery.canClearSchedule(evidence, recoveryAfterFirstSleepSerial, recoveryAfterSecondSleepSerial)
            }
            MachineWriteRecoveryState.Kind.CUP_RESET -> {
                val native = current?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs, now) }
                val nativeSettingsAt = ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                    currentSource = current?.coffeeReadbackCursor?.source,
                    requestSource = passiveRequests[PassiveKind.CUPS]?.source,
                    snapshotSettings = snapshot.settings,
                    ordinary = current?.latestOrdinaryCoffeeSettings,
                    baseline = current?.preheatSettingsBaseline,
                    nowMs = now,
                )
                val owner = if (v2SettingEvidence) manualPassiveOwner(PassiveKind.CUPS, current, native?.capturedAtMs, nativeSettingsAt) else null
                val evidence = MachineWriteRecoveryState.CupResetEvidence(
                    current?.coffeeAddress, snapshot.settings?.cupCount?.takeIf { !v2SettingEvidence || owner != null },
                    cupSettingsSerial, idle?.cupCount, cupIdleSerial, snapshot.coffeeAt, now, cupResetBusy,
                )
                connected && machineWriteRecovery.canClearCupReset(evidence, recoveryAfterSettingsSerial, recoveryAfterIdleSerial)
            }
            MachineWriteRecoveryState.Kind.SLEEP_NOW -> {
                val native = current?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs, now) }
                val owner = if (v2SettingEvidence) manualPassiveOwner(PassiveKind.SLEEP, current, native?.capturedAtMs) else null
                val evidence = MachineWriteRecoveryState.SleepEvidence(
                    current?.coffeeAddress, idle?.sleepStateRaw?.takeIf { !v2SettingEvidence || owner != null },
                    sleepSampleSerial, snapshot.coffeeAt, now, MachineRecoveryActivity.isBusy(sleepNow.state),
                )
                connected && machineWriteRecovery.canClearSleep(evidence, recoveryAfterSleepSerial)
            }
            MachineWriteRecoveryState.Kind.BREW_WAIT -> {
                val native = current?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs, now) }
                val owner = if (v2SettingEvidence) manualPassiveOwner(PassiveKind.PREHEAT, current, native?.capturedAtMs) else null
                val evidence = MachineWriteRecoveryState.BrewWaitEvidence(
                    current?.coffeeAddress,
                    (!v2SettingEvidence || owner != null) && idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true,
                    idleSampleSerial, snapshot.coffeeAt, now, MachineRecoveryActivity.isBusy(brewPreparation.state),
                )
                connected && !shotRecovery.pending && !ShotGate.active(shotState) &&
                    machineWriteRecovery.canClearBrewWait(evidence, recoveryAfterBrewWaitIdleSerial)
            }
            MachineWriteRecoveryState.Kind.UNKNOWN -> false
        }
        val canRefresh = connected && !canAck && when (writeKind) {
            MachineWriteRecoveryState.Kind.SETTING ->
                canRefreshUnknownBoilerSettings || (!staleSettingsRefreshBusy && settingsRefreshSafe() && current?.canRefreshStaleSettings == true)
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE ->
                canRefreshUnknownSleepSchedule || (!staleSettingsRefreshBusy && settingsRefreshSafe() && current?.canRefreshStaleSettings == true)
            MachineWriteRecoveryState.Kind.CUP_RESET ->
                !staleSettingsRefreshBusy && settingsRefreshSafe() && current?.canRefreshStaleSettings == true
            else -> false
        }
        return MachineRecoveryGuide.build(
            kind = MachineRecoveryGuide.fromWriteKind(writeKind),
            connectedOriginal = connected,
            awakeIdle = freshAwake,
            freshEvidenceReady = canAck,
            canAcknowledge = canAck,
            canRefreshReadback = canRefresh,
            refreshBusy = staleSettingsRefreshBusy || boilerSettingsRecoveryBusy || sleepScheduleRecoveryBusy,
            pendingChange = if (writeKind == MachineWriteRecoveryState.Kind.SETTING) settingsWrite.change else null,
            unsentQueueCount = unsentCount,
            canDismiss = canDismissUnconfirmedWriteReminder,
        )
    }

    fun changeMachineSetting(change: MachineSettingChange): String? {
        clearPendingIdleFreshStart()
        if (boilerTargetSteps.active && io.openhoyi.session.SettingsReadbackPolicy.isTemperature(change))
            return getString(R.string.service_write_setting_pending)
        if (routineSettingQueue.active)
            return getString(R.string.service_write_setting_pending)
        return applyMachineSetting(change)
    }
    private fun applyMachineSetting(change: MachineSettingChange): String? {
        clearPendingIdleFreshStart()
        interruptUpdateInstallation()
        if (mock != null) {
            val result = mock.changeSetting(change)
            if (result == null) {
                val now = elapsedNow()
                refreshMock(mock, now)
                observeMockWaterTank(now)
                event(ResourceMessage(R.string.service_write_mock_setting, settingsPresentation.changeMessage(change)), "mock.setting")
            }
            return result
        }
        if (manualShotActive) return getString(R.string.service_write_setting_manual_block)
        val overlap = SettingsReadbackPolicy.isBoiler(change) && allowsSplitBoiler()
        if(!overlap) machineControlSafetyMessage?.let { return it }
        val current = hub ?: return getString(R.string.service_unavailable)
        if (temperatureWrite.busy || blockingSettingWriteState in setOf(
                SettingsWriteTracker.State.WRITING,
                SettingsWriteTracker.State.WAITING_READBACK,
            )) return getString(R.string.service_write_setting_pending)
        if (cupResetBusy) return getString(R.string.service_write_cups_waiting)
        if (scheduleBusy && !overlap) return getString(R.string.service_write_schedule_waiting)
        if(overlap && (leverWriteBlock!=null || shotRecovery.pending)) return getString(R.string.service_v2_split_pending)
        if (ShotGate.active(shotState)) return getString(R.string.service_write_setting_shot_block)
        if (sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_write_sleep_waiting)
        if (brewPreparation.active) return getString(R.string.service_write_preheat_block)
        if (snapshot.coffeeState != DeviceState.READY) return getString(R.string.start_block_coffee_not_ready)
        val now = elapsedNow()
        val idle = snapshot.coffee as? IdleTelemetry ?: return getString(R.string.service_write_idle_waiting)
        if (!TelemetryFreshness.isFresh(snapshot.coffeeAt, now))
            return getString(R.string.service_write_idle_stale)
        if (idle.sleepStateRaw != 0) return getString(R.string.service_write_setting_awake_block)
        val observed = snapshot.settings ?: return getString(R.string.settings_missing)
        if (!machineSettingsFresh) {
            refreshStaleMachineSettings(explicit = true)
            return getString(R.string.service_write_settings_stale)
        }
        if (change is MachineSettingChange.LeverMode &&
            !io.openhoyi.session.MachineModeFirmwarePolicy.permits(change, coffeeFirmware))
            return getString(R.string.slow_global_firmware_required)
        if (change is MachineSettingChange.SleepScheduleEnabled && change.enabled &&
            !sleepScheduleFresh) {
            refreshStaleMachineSettings(explicit = true, includeMissingSchedule = true)
            return getString(R.string.service_write_schedule_enable_block)
        }
        if (change is MachineSettingChange.StandbyDelay &&
            change.temperatureC != observed.standbyTemperatureC) return getString(R.string.service_write_standby_temperature_changed)
        if (change is MachineSettingChange.StandbyTemperature &&
            change.minutes != observed.standbyMinutes) return getString(R.string.service_write_standby_delay_changed)
        if (change.matches(observed) && !(io.openhoyi.session.SettingsReadbackPolicy.isTemperature(change) &&
            temperatureWrite.requiresExplicitRetry))
            return getString(R.string.service_write_setting_already_observed)
        val coffeeAddress = current.coffeeAddress ?: return getString(R.string.service_write_setting_identity_missing)
        if(overlap)return requestSplitBoiler(current,change)
        clearQuietNonSafetyRecoveryIfIdle("change_setting")
        if(io.openhoyi.session.SettingsReadbackPolicy.isTemperature(change))
            return changeTemperatureInBackground(current,coffeeAddress,change)
        lastSettingWasTemperature=false
        val token = when (val registration = MachineWriteRegistration.begin(machineWriteRecovery,
            coffeeAddress, MachineWriteRegistration.Request.Setting(settingsWrite, change, settingsSampleSerial))) {
            MachineWriteRegistration.Result.Busy -> return getString(R.string.service_write_setting_pending)
            MachineWriteRegistration.Result.RecordFailed -> return getString(R.string.service_write_setting_record_failed)
            is MachineWriteRegistration.Result.Registered -> registration.token
        }
        val recoveryOwner=requireNotNull(machineWriteRecovery.captureOwnership())
        settingRecoveryOwner=recoveryOwner
        ordinarySettingEvidence=null
        ordinarySettingRequestedSource=if(v2SettingEvidence) current.coffeeReadbackCursor?.source else null
        recoveryAfterSettingsSerial = settingsSampleSerial
        refreshSafetyNotification()
        val boilerProgressIsLocal = v2SettingEvidence && SettingsReadbackPolicy.isBoiler(change)
        event(ResourceMessage(R.string.service_write_setting_queued, settingsPresentation.changeMessage(change)),
            "settings.requested", display = !boilerProgressIsLocal)
        current.writeSettingWithEvidence(change,{ machineWriteRecovery.owns(recoveryOwner) && permitsOrdinaryWrite(current,coffeeAddress,token,MachineWriteDispatchPermit.Request.Setting(settingsWrite)) }) done@{ result, evidence ->
            val outcome = MachineWriteResult.apply(token, result, MachineWriteResult.Request.Setting(settingsWrite, settingsSampleSerial))
            if (outcome == MachineWriteResult.Outcome.IGNORED) return@done
            ordinarySettingEvidence=evidence
            when (outcome) {
                MachineWriteResult.Outcome.WAITING -> {
                    event(ResourceMessage(R.string.service_write_setting_written), "settings.written", display = !boilerProgressIsLocal)
                    writeWatchdog.await(token, MachineWriteWatchdog.Request.Setting(settingsWrite)) { serials ->
                        recoveryAfterSettingsSerial = serials.settings
                        event(ResourceMessage(R.string.service_write_setting_no_readback), "settings.unknown")
                        refreshSafetyNotification()
                    }
                    if(io.openhoyi.session.SettingsReadbackPolicy.supports(change)) {
                        // First arm WAITING/watchdog, then request bounded fresh 0x83 via authenticated
                        // time sync. Its GATT success is not evidence that the setting was applied.
                        if(io.openhoyi.session.SettingsReadbackPolicy.isBoiler(change)) {
                            val fallback=BoilerFallback(current,token,coffeeAddress,current.coffeeGeneration,recoveryOwner,
                                elapsedNow(),boilerDialDisplayIdentity)
                            boilerFallback=fallback
                            scheduleDelay(3000) { if(boilerFallback===fallback)attemptBoilerFallback() }
                        }
                        current.refreshBoilerSettings({machineWriteRecovery.owns(recoveryOwner) && boilerRecoveryProductSafe() &&
                            permitsOrdinaryWrite(current,coffeeAddress,token,
                                MachineWriteDispatchPermit.Request.BoilerSettingsRefresh(settingsWrite))},
                            singleBoiler=v2SettingEvidence) { attempt,refreshResult ->
                            recordBoilerRefresh(false,attempt,refreshResult)
                        }
                    }
                }
                MachineWriteResult.Outcome.FAILED -> {
                    if (!machineWriteRecovery.clear(recoveryOwner))
                        event(ResourceMessage(R.string.service_write_setting_clear_failed), "settings.recovery_clear_failed")
                    refreshSafetyNotification()
                    event(ResourceMessage(R.string.service_write_setting_not_written), "settings.failed")
                }
                MachineWriteResult.Outcome.UNKNOWN -> {
                    recoveryAfterSettingsSerial = settingsSampleSerial
                    event(ResourceMessage(R.string.service_write_setting_unknown), "settings.unknown")
                    refreshSafetyNotification()
                }
                else -> Unit
            }
        }
        return null
    }
    private fun hasNewTemperatureCompanion(current:NativeDeviceHub,prior:StandbyCompanionAnchor):Boolean {
        val observed=snapshot.settings ?: return false
        if (acceptsSettingEvidence(prior.intent,prior.receipt,observed)) return true

        // A genuinely new authenticated connection may establish its own baseline for a *new*
        // explicit write. It cannot advance the old operation, even if the value happens to match.
        return hasNewStandbyCompanionBaseline(
            priorSource = prior.source,
            observed = observed,
            baseline = current.preheatSettingsBaseline,
            nowMs = elapsedNow(),
        )
    }
    private fun changeTemperatureInBackground(current:NativeDeviceHub,address:String,change:MachineSettingChange):String? {
        fun paired(intent:MachineSettingChange?) = intent is MachineSettingChange.StandbyDelay ||
            intent is MachineSettingChange.StandbyTemperature
        val pairedRequest = v2SettingEvidence && paired(change)
        val priorAnchor = standbyCompanionAnchor
        if (pairedRequest && priorAnchor!=null && !hasNewTemperatureCompanion(current,priorAnchor))
            return getString(R.string.service_write_settings_stale)
        if(!temperatureWrite.companionAvailable(change,settingsSampleSerial,address))
            return getString(R.string.service_write_settings_stale)
        val replacingObserver=temperatureWrite.requiresExplicitRetry
        val token=temperatureWrite.begin(change,address,settingsSampleSerial)
            ?: return getString(R.string.service_write_setting_record_failed)
        boilerTargetSteps.invalidateProof()
        temperatureSettingEvidence=null
        val pairedAnchor = if (pairedRequest)
            StandbyCompanionAnchor(change,current.coffeeReadbackCursor?.source,null) else null
        if (pairedAnchor!=null) standbyCompanionAnchor=pairedAnchor
        lastSettingWasTemperature=true
        if(replacingObserver) logs.record("settings.temperature_observer_replaced",mapOf("ownerId" to ownerId,
            "previousOutcome" to "unconfirmed","automaticReplay" to "false"))
        event(ResourceMessage(R.string.service_write_setting_queued,settingsPresentation.changeMessage(change)),
            "settings.requested", display = !v2SettingEvidence)
        fun safe()=hub===current && current.coffeeAddress?.equals(address,ignoreCase=true)==true &&
            snapshot.coffeeState==DeviceState.READY && machineControlSafetyMessage==null && boilerRecoveryProductSafe()
        current.writeSettingWithEvidence(change,{safe() && temperatureWrite.permitsWrite(token,current.coffeeAddress)}) done@{ result,evidence ->
            if(!temperatureWrite.written(token,result,settingsSampleSerial))return@done
            temperatureSettingEvidence=evidence
            if (pairedAnchor!=null && standbyCompanionAnchor === pairedAnchor) {
                standbyCompanionAnchor=when(result) {
                    is OperationResult.Failed,is OperationResult.Cancelled -> priorAnchor
                    else -> pairedAnchor.copy(receipt=evidence)
                }
            }
            when(result) {
                is OperationResult.Success -> {
                    event(ResourceMessage(R.string.service_write_setting_written),"settings.written", display = !v2SettingEvidence)
                    writeWatchdog.await(token,MachineWriteWatchdog.Request.Setting(temperatureWrite.tracker)) {
                        event(ResourceMessage(R.string.service_write_setting_no_readback),"settings.unknown")
                    }
                    current.refreshBoilerSettings({safe() && temperatureWrite.permitsRefresh(token,current.coffeeAddress)}) {attempt,refreshResult->
                        recordBoilerRefresh(false,attempt,refreshResult)
                    }
                }
                is OperationResult.Failed,is OperationResult.Cancelled ->
                    event(ResourceMessage(R.string.service_write_setting_not_written),"settings.failed")
                is OperationResult.Unknown ->
                    event(ResourceMessage(R.string.service_write_setting_unknown),"settings.unknown")
            }
        }
        return null
    }
    private val settingsRefreshBudget = SettingsRefreshBudget()
    private var lastLegacyAutoSettingsRefresh: Pair<Long, Long>? = null
    private var staleSettingsRefreshBusy = false
    private val automaticSettingsSync=AutomaticSettingsRefresh()
    private var automaticSettingsSyncResult: AutomaticSettingsSyncNotice? = null
    internal val machineSettingsSyncStatus: Int? get() {
        if (machineSettingsSyncPending) return R.string.machine_settings_sync_pending
        val current = hub ?: return null
        val report = current.latestOrdinaryCoffeeSettings
        val status = automaticSettingsSyncResult?.status(
            current.coffeeReadbackCursor?.source, report?.cursor?.source, report?.cursor?.sequence,
            report?.receivedAtMs, report != null && report.value === snapshot.settings && machineSettingsFresh,
            elapsedNow())
        return when (status) {
            AutomaticSettingsSyncNotice.Status.OBSERVED -> R.string.machine_settings_sync_observed
            AutomaticSettingsSyncNotice.Status.WAITING_FOR_NEW_REPORT -> R.string.machine_settings_sync_unconfirmed
            null -> null
        }
    }
    internal val machineSettingsSyncPending get() = staleSettingsRefreshBusy
    internal val usesAutomaticBoilerSettingsSync get()=v2SettingEvidence
    private var nextSettingsTapRetryAt=0L
    internal val canRetryStaleMachineSettings:Boolean get() {
        val current=hub ?: return false
        val source=current.coffeeReadbackCursor?.source ?: return false
        val observed=current.preheatSettingsBaseline?.takeIf {it.cursor.source===source}?.cursor?.sequence ?: return false
        val scheduleObserved = snapshot.sleepFirst != null || snapshot.sleepSecond != null
        val scheduleIncomplete = scheduleObserved && !sleepScheduleFresh && !sleepSchedulePairObserved && !sleepScheduleAwaitingSecondPart
        val needsRefresh = !machineSettingsFresh || scheduleIncomplete
        return v2SettingEvidence && !staleSettingsRefreshBusy && needsRefresh &&
            elapsedNow()>=nextSettingsTapRetryAt && settingsRefreshSafe() && current.canRefreshStaleSettings &&
            automaticSettingsSync.hasSpent(source,current.coffeeGeneration,observed)
    }
    internal fun retryStaleMachineSettings():Boolean =
        if(canRetryStaleMachineSettings)refreshStaleMachineSettings(switchRetry=true) else false
    internal fun captureBoilerReadbackRetry(recovery:Boolean,brew:Boolean):(() -> Unit)? {
        if(!v2SettingEvidence)return null
        val current=hub ?: return null
        val source=current.coffeeReadbackCursor?.source ?: return null
        val observationId=current.preheatSettingsBaseline?.takeIf {it.cursor.source===source}?.cursor?.sequence
        val pending=settingsWrite.change
        val trackerToken=settingsWrite.boilerRecoveryToken()
        val splitOwner=splitBoiler
        if(recovery && !canRefreshUnknownBoilerSettings || !recovery && !canRetryStaleMachineSettings)return null
        return action@{
            if(hub!==current || current.coffeeReadbackCursor?.source!==source)return@action
            if(recovery) {
                val stillSame=settingsWrite.change==pending && settingsWrite.state==SettingsWriteTracker.State.UNKNOWN &&
                    settingsWrite.boilerRecoveryToken()==trackerToken && splitBoiler===splitOwner &&
                    (if(brew) pending is MachineSettingChange.BrewHeating else pending is MachineSettingChange.SteamHeating)
                if(stillSame)refreshUnknownBoilerSettings()
            } else if(current.preheatSettingsBaseline?.cursor?.sequence==observationId)retryStaleMachineSettings()
        }
    }
    internal fun captureSettingReadbackRetry(recovery: Boolean, matches: (MachineSettingChange?) -> Boolean): (() -> Unit)? {
        if (!v2SettingEvidence) return null
        val current = hub ?: return null
        val source = current.coffeeReadbackCursor?.source ?: return null
        val observationId = current.preheatSettingsBaseline?.takeIf { it.cursor.source === source }?.cursor?.sequence
        val pending = settingsWrite.change
        val trackerToken = settingsWrite.boilerRecoveryToken()
        if (recovery && (!canRefreshUnknownBoilerSettings || !matches(pending))) return null
        if (!recovery && !canRetryStaleMachineSettings) return null
        return action@{
            if (hub !== current || current.coffeeReadbackCursor?.source !== source) return@action
            if (recovery) {
                val stillSame = settingsWrite.change == pending && settingsWrite.state == SettingsWriteTracker.State.UNKNOWN &&
                    settingsWrite.boilerRecoveryToken() == trackerToken && matches(pending)
                if (stillSame) refreshUnknownBoilerSettings()
            } else if (current.preheatSettingsBaseline?.cursor?.sequence == observationId) retryStaleMachineSettings()
        }
    }
    internal fun freshBoilerInteraction(brew:Boolean):Any? {
        if(!v2SettingEvidence || !BoilerHeatingAdmission.evaluate(this,now=elapsedNow()).canSubmit)return null
        val current=hub ?: return null
        val source=current.coffeeReadbackCursor?.source ?: return null
        val native=current.preheatSettingsBaseline ?: return null
        if(native.cursor.source!==source || native.value!==snapshot.settings)return null
        return Triple(current,source,if(brew)native.value.brewHeating else native.value.steamHeating)
    }
    internal fun freshSettingsBoilerInteraction(brew:Boolean):Any? {
        val slot=if(brew) MachineSettingsWriteQueue.Slot.BREW_HEATING else MachineSettingsWriteQueue.Slot.STEAM_HEATING
        val allowed=BoilerHeatingAdmission.evaluate(this,now=elapsedNow()).canSubmit ||
            MachineSettingsEditGate.canQueueSetting(this,slot)
        if(!v2SettingEvidence || !allowed)return null
        val current=hub ?: return null
        val source=current.coffeeReadbackCursor?.source ?: return null
        val native=current.preheatSettingsBaseline ?: return null
        if(native.cursor.source!==source || native.value!==snapshot.settings)return null
        return Triple(current,source,if(brew)native.value.brewHeating else native.value.steamHeating)
    }
    private fun settingsRefreshSafe(): Boolean {
        if(!holdsMachineWriter())return false
        val idle = snapshot.coffee as? IdleTelemetry ?: return false
        if(v2SettingEvidence) {
            val native=hub?.latestNativeIdle ?: return false
            if(native.value!==idle || !TelemetryFreshness.isFresh(native.capturedAtMs,elapsedNow()))return false
        }
        return SettingsRefreshEligibility.allowed(
            foreground = fixtureClock!=null || (running && mock == null && appVisibility.visible),
            readyIdle = snapshot.coffeeState == DeviceState.READY &&
                TelemetryFreshness.isFresh(snapshot.coffeeAt, elapsedNow()) &&
                idle.sleepStateRaw == 0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits),
            controlRecoveryBlocked = MachineControlGate.block(shotRecovery.pending, machineWriteSafetyMessage, restartShotWarning) != null,
            leverActive = leverInFlight != null || leverStore.active,
            operationActive = manualShotActive || ShotGate.active(shotState) || brewPreparation.active || cupResetBusy || scheduleBusy ||
                blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK) ||
                sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
    }
    /** A bounded settings synchronization, not a retry of the user's machine command. */
    private fun refreshStaleMachineSettings(explicit:Boolean=false,switchRetry:Boolean=false,includeMissingSchedule:Boolean=false,force:Boolean=false):Boolean {
        val current=hub ?: return false
        val generation=current.coffeeGeneration
        val now=elapsedNow()
        val scheduleObserved = snapshot.sleepFirst != null || snapshot.sleepSecond != null
        val scheduleNeedsReadback = !sleepScheduleFresh && !sleepSchedulePairObserved && !sleepScheduleAwaitingSecondPart
        val scheduleStale = scheduleObserved && scheduleNeedsReadback
        val missingSchedule = includeMissingSchedule && scheduleNeedsReadback
        val staleOrMissing = force || !machineSettingsFresh || scheduleStale || missingSchedule
        if (!staleOrMissing) return false
        val eligible=!staleSettingsRefreshBusy && settingsRefreshSafe() && current.canRefreshStaleSettings
        val proactive=v2SettingEvidence
        val cursorAtStart = if (proactive) current.coffeeReadbackCursor ?: return false else null
        if(cursorAtStart != null) {
            val owner=cursorAtStart.source
            val observation=current.preheatSettingsBaseline?.takeIf {it.cursor.source===owner}?.cursor?.sequence ?: return false
            if(switchRetry) {
                if(!eligible || !canRetryStaleMachineSettings)return false
                nextSettingsTapRetryAt=now+2_000L
            } else if(!automaticSettingsSync.claim(owner,generation,observation,now,eligible,explicit))return false
        } else {
            val scheduleObservationAt = listOfNotNull(snapshot.sleepFirstAt, snapshot.sleepSecondAt).minOrNull()
            val legacyObservationAt = if (!machineSettingsFresh) snapshot.settingsAt else scheduleObservationAt
            if (!explicit && lastLegacyAutoSettingsRefresh?.let { it.first == generation && now - it.second < 30_000L } == true)
                return false
            if (!eligible || !settingsRefreshBudget.claim(generation, legacyObservationAt, now, explicit)) return false
            if (!explicit) lastLegacyAutoSettingsRefresh = generation to now
        }
        if (proactive) automaticSettingsSyncResult = null
        staleSettingsRefreshBusy = true
        noteSettingsReadbackGap(now)
        logMachineStateGate("settings.refresh_started")
        val forceFresh = force || proactive || scheduleStale || missingSchedule
        current.refreshStaleSettings({hub===current && current.coffeeGeneration==generation && settingsRefreshSafe()},
            forceFreshReadback=forceFresh) {result ->
            staleSettingsRefreshBusy = false
            logs.record("settings.refresh_finished",mapOf("result" to result.javaClass.simpleName,
                "version" to BuildConfig.VERSION_NAME))
            if (cursorAtStart != null && hub === current && current.coffeeGeneration == generation &&
                current.coffeeReadbackCursor?.source === cursorAtStart.source) {
                val finished = elapsedNow()
                if(result !is OperationResult.Success)nextSettingsTapRetryAt=finished+2_000L
                automaticSettingsSyncResult = AutomaticSettingsSyncNotice(
                    cursorAtStart.source, cursorAtStart.sequence, now, finished + 6_000L)
            }
        }
        return true
    }
    private fun logMachineStateGate(event: String) {
        val now = elapsedNow()
        val idle = snapshot.coffee as? IdleTelemetry
        logs.record(event, mapOf("version" to BuildConfig.VERSION_NAME,
            "firmware" to coffeeFirmware.toString(), "state" to snapshot.coffeeState.name,
            "idleAgeMs" to (snapshot.coffeeAt?.let { now-it }?.toString() ?: "missing"),
            "settingsAgeMs" to (snapshot.settingsAt?.let { now-it }?.toString() ?: "missing"),
            "sleep" to idle?.sleepStateRaw.toString(), "alarms" to idle?.alarmBits.toString()))
    }

    // The framework-attached Application owns the journal even when the base context is isolated.
    // Detached upgrade checks have only a base context. Never substitute an empty journal.
    private val leverStore get() = fixtureLeverRecipes ?: ((application as? MobileApplication)
        ?: (applicationContext as MobileApplication)).leverRecipes
    private var leverInFlight: String? = null
    internal val leverDeviceAddress: String? get() = if (mock != null) "00:00:00:00:00:01" else hub?.coffeeAddress
    internal fun leverRecipeScaleMode(): Boolean = MachineLeverRecipeResolver.scaleMode(
        snapshot.scaleState,
        hub?.scaleCapabilities ?: snapshot.scaleCapabilities,
        mockMode = mock != null,
    )
    private val leverWriteBlock: String? get() = if (leverStore.blocked)
        getString(if (leverStore.active) R.string.lever_sending else R.string.lever_unresolved) else null

    /** No complete recipe readback exists. This API reports transport only, never durable save. */
    internal fun leverRecipeWriteBlock(): String? {
        leverWriteBlock?.let { return it }
        val blocked = leverRecipeConditions()
        if (blocked != null) {
            logMachineStateGate("lever_recipe.blocked")
            refreshStaleMachineSettings(explicit = true)
        }
        return blocked
    }
    private fun leverRecipeConditions(): String? {
        if(!holdsMachineWriter())return getString(R.string.service_unavailable)
        MachineControlGate.block(shotRecovery.pending, machineWriteSafetyMessage, restartShotWarning)?.let { return it }
        if (manualShotActive || ShotGate.active(shotState) || brewPreparation.active || cupResetBusy || scheduleBusy ||
            blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK) ||
            sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_write_operation_pending)
        if (mock != null) return null
        if (snapshot.coffeeState != DeviceState.READY) return getString(R.string.start_block_coffee_not_ready)
        val idle = snapshot.coffee as? IdleTelemetry ?: return getString(R.string.service_write_idle_waiting)
        if (!TelemetryFreshness.isFresh(snapshot.coffeeAt, elapsedNow()))
            return getString(R.string.lever_gate_sync)
        if (idle.sleepStateRaw != 0) return getString(R.string.lever_gate_asleep)
        if (!io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)) return getString(R.string.lever_gate_alarm)
        if (!machineSettingsFresh) return getString(R.string.lever_gate_sync)
        if (coffeeFirmware !in listOf(CoffeeFirmware(1, 1, 3), CoffeeFirmware(1, 1, 4), CoffeeFirmware(1, 1, 5), CoffeeFirmware(1, 1, 6)))
            return getString(R.string.lever_firmware_unsupported)
        return null
    }
    internal fun sendLeverRecipe(profile: CurveProfile, expectedAddress: String, expectedFirmware: String,
        outcome: (String) -> Unit): String? {
        interruptUpdateInstallation()
        leverRecipeWriteBlock()?.let { return it }
        if (!CustomCurveFirmwarePolicy.permitsStoredRecipe(profile.parameters, coffeeFirmware))
            return getString(R.string.lever_firmware_unsupported)
        val library = controlledCurveLibrary()
        val expectedScaleMode = profile.scaleMode ?: return getString(R.string.lever_changed)
        val resolved = MachineLeverRecipeResolver.resolve(library, profile.id, expectedScaleMode)
        if (leverDeviceAddress != expectedAddress || coffeeFirmware.toString() != expectedFirmware ||
            expectedScaleMode != leverRecipeScaleMode() || resolved == null || resolved.wireProfile != profile)
            return getString(R.string.lever_changed)
        val frame = runCatching { io.openhoyi.protocol.StoredLeverRecipeFormat.candidate(profile.parameters).hex() }
            .getOrNull() ?: return getString(R.string.lever_changed)
        val current = hub
        val generation = current?.coffeeGeneration
        clearQuietNonSafetyRecoveryIfIdle("send_lever_recipe")
        val token = leverStore.begin(MachineLeverRecipeStore.Snapshot(expectedAddress, profile.id, profile.name,
            frame, System.currentTimeMillis(), expectedFirmware,
            targetHundredthsGram = resolved.targetHundredthsGram,
            compensationHundredthsGram = resolved.compensationHundredthsGram)) ?: return getString(R.string.lever_record_failed)
        leverInFlight = token
        event(ResourceMessage(R.string.lever_sending), "lever_recipe.requested")
        fun complete(result: OperationResult) {
            if (leverInFlight != token) return
            leverInFlight = null
            val sameOwner = mock != null || (hub === current && current?.coffeeGeneration == generation &&
                leverDeviceAddress == expectedAddress)
            val state = when {
                !sameOwner -> MachineLeverRecipeStore.State.UNKNOWN
                result is OperationResult.Success -> MachineLeverRecipeStore.State.SENT
                result is OperationResult.Failed || result is OperationResult.Cancelled -> MachineLeverRecipeStore.State.FAILED
                else -> MachineLeverRecipeStore.State.UNKNOWN
            }
            val persisted = leverStore.complete(token, state)
            val resource = when {
                !persisted -> R.string.lever_record_failed
                state == MachineLeverRecipeStore.State.SENT -> R.string.lever_sent
                state == MachineLeverRecipeStore.State.FAILED -> R.string.lever_not_sent
                else -> R.string.lever_result_unknown
            }
            event(ResourceMessage(resource), "lever_recipe.result")
            if (persisted && state == MachineLeverRecipeStore.State.SENT && mock == null && current != null) {
                // Bounded post-0x08 settings sync (+350ms, up to 2 attempts until 0x83 arrives).
                // 0x83 refreshes SETTINGS only; it is never stored-recipe verification.
                current.refreshStoredRecipeSettings({
                    holdsMachineWriter() && hub === current && current.coffeeGeneration == generation && leverDeviceAddress == expectedAddress &&
                        snapshot.coffeeState == DeviceState.READY && !leverStore.blocked &&
                        !manualShotActive && !ShotGate.active(shotState) && !brewPreparation.active &&
                        !hasBlockingMachineWriteRecovery && !cupResetBusy && !scheduleBusy &&
                        blockingSettingWriteState !in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)
                }) { refresh ->
                    if (refresh !is OperationResult.Success)
                        logs.record("lever_recipe.settings_refresh_unconfirmed", mapOf("result" to refresh.javaClass.simpleName))
                }
            }
            outcome(getString(resource))
        }
        if (mock != null) { complete(OperationResult.Success()); return null }
        if (current == null) { complete(OperationResult.Failed("no owner")); return null }
        try { current.writeStoredLeverRecipe(profile.parameters, {
            leverInFlight == token && leverStore.pending(token) && hub === current &&
                current.coffeeGeneration == generation && leverDeviceAddress == expectedAddress &&
                coffeeFirmware.toString() == expectedFirmware && leverRecipeConditions() == null &&
                expectedScaleMode == leverRecipeScaleMode() &&
                MachineLeverRecipeResolver.resolve(library, profile.id, expectedScaleMode)?.wireProfile == profile
        }, { snapshot = snapshot.copy(settingsAt = null) }, ::complete)
        } catch (_: Exception) { complete(OperationResult.Unknown("recipe submission interrupted")) }
        return null
    }
    private fun settleLeverWriteUnknown() {
        leverInFlight?.let { token ->
            leverInFlight = null
            leverStore.complete(token, MachineLeverRecipeStore.State.UNKNOWN)
        }
    }
    internal fun acknowledgeLeverRecipeUnknown(): String? {
        if (leverInFlight != null) return getString(R.string.lever_sending)
        val record = leverStore.blockingAttempt ?: return getString(R.string.lever_record_failed)
        if (!record.snapshot.address.equals(leverDeviceAddress, ignoreCase = true))
            return getString(R.string.lever_reconnect_original)
        leverRecipeConditions()?.let { reason ->
            if (!machineSettingsFresh) refreshStaleMachineSettings(explicit = true)
            return reason
        }
        if (!leverStore.acknowledge(record.token)) return getString(R.string.lever_record_failed)
        event(ResourceMessage(R.string.lever_result_unknown), "lever_recipe.acknowledged")
        return null
    }

    fun resetCupCount(expectedCount: Int): String? {
        clearPendingIdleFreshStart()
        interruptUpdateInstallation()
        if (mock != null) {
            val result = mock.resetCupCount(expectedCount)
            if (result == null) {
                refreshMock(mock)
                event(ResourceMessage(R.string.service_write_cups_mock), "mock.cups")
            }
            return result
        }
        if (manualShotActive) return getString(R.string.service_write_cups_manual_block)
        machineControlSafetyMessage?.let { return it }
        val current = hub ?: return getString(R.string.service_unavailable)
        if (cupResetBusy) return getString(R.string.service_write_cups_pending)
        if (scheduleBusy || blockingSettingWriteState in
            setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK) ||
            sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_write_operation_pending)
        if (brewPreparation.active || ShotGate.active(shotState)) return getString(R.string.service_write_preheat_or_shot_block)
        if (snapshot.coffeeState != DeviceState.READY) return getString(R.string.start_block_coffee_not_ready)
        val idle = snapshot.coffee as? IdleTelemetry ?: return getString(R.string.service_write_idle_waiting)
        val now = elapsedNow()
        if (!TelemetryFreshness.isFresh(snapshot.coffeeAt, now) || idle.sleepStateRaw != 0)
            return getString(R.string.service_write_awake_idle_needed)
        val settingsCount = snapshot.settings?.cupCount ?: return getString(R.string.service_write_cups_missing)
        if (!machineSettingsFresh) {
            refreshStaleMachineSettings(explicit = true)
            return getString(R.string.service_write_cups_settings_stale)
        }
        if (expectedCount !in 1..65535 || settingsCount != expectedCount || idle.cupCount != expectedCount)
            return getString(R.string.service_write_cups_changed)
        val coffeeAddress = current.coffeeAddress ?: return getString(R.string.service_write_cups_identity_missing)
        clearQuietNonSafetyRecoveryIfIdle("reset_cup_count")
        val token = when (val registration = MachineWriteRegistration.begin(machineWriteRecovery,
            coffeeAddress, MachineWriteRegistration.Request.CupReset(cupReset, expectedCount, cupSettingsSerial, cupIdleSerial))) {
            MachineWriteRegistration.Result.Busy -> return getString(R.string.service_write_cups_pending)
            MachineWriteRegistration.Result.RecordFailed -> return getString(R.string.service_write_cups_record_failed)
            is MachineWriteRegistration.Result.Registered -> registration.token
        }
        val recoveryOwner=requireNotNull(machineWriteRecovery.captureOwnership())
        cupRecoveryOwner=recoveryOwner
        cupResetToken=token
        cupResetAddress=coffeeAddress
        val passiveRequest=registerPassive(PassiveKind.CUPS,current,recoveryOwner,token)
        recoveryAfterSettingsSerial = cupSettingsSerial
        recoveryAfterIdleSerial = cupIdleSerial
        refreshSafetyNotification()
        event(ResourceMessage(R.string.service_write_cups_queued), "cups.requested")
        current.resetCupCount(expectedCount,{ machineWriteRecovery.owns(recoveryOwner) && permitsOrdinaryWrite(current,coffeeAddress,token,MachineWriteDispatchPermit.Request.CupReset(cupReset)) }) done@{ result ->
            val outcome = MachineWriteResult.apply(token, result, MachineWriteResult.Request.CupReset(cupReset, cupSettingsSerial, cupIdleSerial))
            if (outcome == MachineWriteResult.Outcome.IGNORED) return@done
            completePassive(PassiveKind.CUPS,passiveRequest,result)
            when (outcome) {
                MachineWriteResult.Outcome.WAITING -> {
                    event(ResourceMessage(R.string.service_write_cups_written), "cups.written")
                    writeWatchdog.await(token, MachineWriteWatchdog.Request.CupReset(cupReset)) { serials ->
                        expirePassive(PassiveKind.CUPS,passiveRequest)
                        recoveryAfterSettingsSerial = serials.cupSettings
                        recoveryAfterIdleSerial = serials.cupIdle
                        event(ResourceMessage(R.string.service_write_cups_no_readback), "cups.unknown")
                        refreshSafetyNotification()
                    }
                }
                MachineWriteResult.Outcome.FAILED -> {
                    if (!machineWriteRecovery.clear(recoveryOwner))
                        event(ResourceMessage(R.string.service_write_cups_clear_failed), "cups.recovery_clear_failed")
                    refreshSafetyNotification()
                    event(ResourceMessage(R.string.service_write_cups_not_written), "cups.failed")
                }
                MachineWriteResult.Outcome.UNKNOWN -> {
                    recoveryAfterSettingsSerial = cupSettingsSerial
                    recoveryAfterIdleSerial = cupIdleSerial
                    event(ResourceMessage(R.string.service_write_cups_unknown), "cups.unknown")
                    refreshSafetyNotification()
                }
                else -> Unit
            }
        }
        return null
    }
    fun changeSleepSchedule(expected: WeeklySleepSchedule, target: WeeklySleepSchedule, allDays: Boolean = false): String? {
        clearPendingIdleFreshStart()
        interruptUpdateInstallation()
        if (mock != null) {
            val result = mock.changeSchedule(expected, target, allDays)
            if (result == null) {
                refreshMock(mock)
                event(ResourceMessage(R.string.service_write_schedule_mock), "mock.sleep_schedule")
            }
            return result
        }
        if (manualShotActive) return getString(R.string.service_write_schedule_manual_block)
        machineControlSafetyMessage?.let { return it }
        val current = hub ?: return getString(R.string.service_unavailable)
        if (cupResetBusy) return getString(R.string.service_write_cups_waiting)
        if (ShotGate.active(shotState)) return getString(R.string.service_write_schedule_shot_block)
        if (scheduleBusy || blockingSettingWriteState in
            setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK))
            return getString(R.string.service_write_setting_previous_pending)
        if (sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_write_sleep_waiting)
        if (brewPreparation.active) return getString(R.string.service_write_preheat_block)
        if (snapshot.coffeeState != DeviceState.READY) return getString(R.string.start_block_coffee_not_ready)
        val now = elapsedNow()
        val idle = snapshot.coffee as? IdleTelemetry ?: return getString(R.string.service_write_idle_waiting)
        if (!TelemetryFreshness.isFresh(snapshot.coffeeAt, now) || idle.sleepStateRaw != 0)
            return getString(R.string.service_write_awake_idle_needed)
        if (!sleepScheduleFresh) {
            refreshStaleMachineSettings(explicit = true, includeMissingSchedule = true)
            return getString(R.string.service_write_schedule_stale)
        }
        val observed = WeeklySleepSchedule.fromReadback(snapshot.sleepFirst, snapshot.sleepSecond)
            ?: return getString(R.string.service_write_schedule_missing)
        if (observed.days != expected.days) return getString(R.string.service_write_schedule_changed)
        val changedDays = expected.days.indices.count { expected.days[it] != target.days[it] }
        if (changedDays == 0) return getString(R.string.service_write_schedule_already_observed)
        if (!SleepScheduleEdit.accepts(expected, target, allDays)) return getString(R.string.service_write_schedule_one_day_only)
        val coffeeAddress = current.coffeeAddress ?: return getString(R.string.service_write_schedule_identity_missing)
        clearQuietNonSafetyRecoveryIfIdle("change_sleep_schedule")
        if(splitAdmissionEnabled)return requestSplitWeek(current,expected,target)
        val token = when (val registration = MachineWriteRegistration.begin(machineWriteRecovery,
            coffeeAddress, MachineWriteRegistration.Request.Schedule(scheduleWrite, target, firstSleepSerial, secondSleepSerial, snapshot.sleepFirst, snapshot.sleepSecond))) {
            MachineWriteRegistration.Result.Busy -> return getString(R.string.service_write_schedule_pending)
            MachineWriteRegistration.Result.RecordFailed -> return getString(R.string.service_write_schedule_record_failed)
            is MachineWriteRegistration.Result.Registered -> registration.token
        }
        val recoveryOwner=requireNotNull(machineWriteRecovery.captureOwnership())
        scheduleRecoveryOwner=recoveryOwner
        val passiveRequest=registerPassive(PassiveKind.WEEKLY,current,recoveryOwner,token)
        recoveryAfterFirstSleepSerial = firstSleepSerial
        recoveryAfterSecondSleepSerial = secondSleepSerial
        refreshSafetyNotification()
        event(ResourceMessage(R.string.service_write_schedule_queued), "sleep_schedule.requested")
        current.writeSleepSchedule(target,expected,{ machineWriteRecovery.owns(recoveryOwner) && permitsOrdinaryWrite(current,coffeeAddress,token,MachineWriteDispatchPermit.Request.Schedule(scheduleWrite)) }) done@{ result ->
            val outcome = MachineWriteResult.apply(token, result, MachineWriteResult.Request.Schedule(scheduleWrite, firstSleepSerial, secondSleepSerial, snapshot.sleepFirst, snapshot.sleepSecond))
            if (outcome == MachineWriteResult.Outcome.IGNORED) return@done
            completePassive(PassiveKind.WEEKLY,passiveRequest,result)
            when (outcome) {
                MachineWriteResult.Outcome.CONFIRMED -> {
                    if (!machineWriteRecovery.clear(recoveryOwner))
                        event(ResourceMessage(R.string.service_write_schedule_clear_failed), "sleep_schedule.recovery_clear_failed")
                    refreshSafetyNotification()
                    event(ResourceMessage(R.string.service_write_schedule_confirmed), "sleep_schedule.confirmed")
                }
                MachineWriteResult.Outcome.WAITING -> {
                    event(ResourceMessage(R.string.service_write_schedule_written), "sleep_schedule.written")
                    writeWatchdog.await(token, MachineWriteWatchdog.Request.Schedule(scheduleWrite)) { serials ->
                        expirePassive(PassiveKind.WEEKLY,passiveRequest)
                        recoveryAfterFirstSleepSerial = serials.sleepFirst
                        recoveryAfterSecondSleepSerial = serials.sleepSecond
                        event(ResourceMessage(R.string.service_write_schedule_no_readback), "sleep_schedule.unknown")
                        refreshSafetyNotification()
                    }
                    current.refreshSleepScheduleReadback({
                        machineWriteRecovery.owns(recoveryOwner) && scheduleRecoveryProductSafe() &&
                            permitsOrdinaryWrite(current, coffeeAddress, token,
                                MachineWriteDispatchPermit.Request.ScheduleReadbackRefresh(scheduleWrite))
                    }) { attempt, refreshResult -> recordScheduleRefresh(false, attempt, refreshResult) }
                }
                MachineWriteResult.Outcome.FAILED -> {
                    if (!machineWriteRecovery.clear(recoveryOwner))
                        event(ResourceMessage(R.string.service_write_schedule_clear_failed), "sleep_schedule.recovery_clear_failed")
                    refreshSafetyNotification()
                    event(ResourceMessage(R.string.service_write_schedule_first_not_written), "sleep_schedule.failed")
                }
                MachineWriteResult.Outcome.UNKNOWN -> {
                    recoveryAfterFirstSleepSerial = firstSleepSerial
                    recoveryAfterSecondSleepSerial = secondSleepSerial
                    event(ResourceMessage(R.string.service_write_schedule_partial_unknown), "sleep_schedule.unknown")
                    refreshSafetyNotification()
                }
                else -> Unit
            }
        }
        return null
    }
    /** This exception is intentionally specific to the two physical boiler switches. */
    internal fun allowsSplitBoiler():Boolean {
        val binding=splitBinding() ?: return false
        return splitAdmissionEnabled && splitWriteSafe() && splitBoilerSettingsFresh() && !manualShotActive && leverWriteBlock==null && !shotRecovery.pending &&
            !ShotGate.active(shotState) && !brewPreparation.active &&
            scheduleWrite.state==SleepScheduleWriteTracker.State.WAITING_READBACK &&
            !temperatureWrite.busy && splitBoiler==null &&
            settingsWrite.state !in setOf(SettingsWriteTracker.State.WRITING,SettingsWriteTracker.State.WAITING_READBACK,
                SettingsWriteTracker.State.UNKNOWN) && machineOperations?.acceptsBoilerAfterWeek(binding)==true
    }

    private fun splitBoilerSettingsFresh():Boolean {
        val native=hub?.latestOrdinaryCoffeeSettings ?: return false
        return machineSettingsFresh && snapshot.settings === native.value &&
            SettingsFreshness.isFresh(native.receivedAtMs,elapsedNow())
    }

    /** Structural safety for read-only 0x01 schedule refresh without treating firmware's ~2s 0x83 0x40/0x80 idle gap as fatal cancellation. */
    private fun splitReadbackRefreshSafe():Boolean {
        val current=hub ?: return false
        val idle=current.latestNativeIdle
        val idlePermits=idle == null || (idle.value.sleepStateRaw==0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.value.alarmBits))
        return snapshot.coffeeState==DeviceState.READY && idlePermits &&
            !manualShotActive && !shotRecovery.pending && !ShotGate.active(shotState) && !brewPreparation.active &&
            !cupResetBusy && !temperatureWrite.busy &&
            sleepNow.state !in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP) &&
            leverWriteBlock==null
    }

    private fun splitWriteSafe():Boolean {
        val current=hub ?: return false
        val idle=current.latestNativeIdle ?: return false
        return snapshot.coffeeState==DeviceState.READY && snapshot.coffee === idle.value &&
            TelemetryFreshness.isFresh(idle.capturedAtMs,elapsedNow()) &&
            idle.value.sleepStateRaw==0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.value.alarmBits) &&
            !manualShotActive && !shotRecovery.pending && !ShotGate.active(shotState) && !brewPreparation.active &&
            !cupResetBusy && !temperatureWrite.busy &&
            sleepNow.state !in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP) &&
            leverWriteBlock==null
    }

    private fun requestSplitWeek(current:NativeDeviceHub,expected:WeeklySleepSchedule,target:WeeklySleepSchedule):String? {
        val broker=machineOperations ?: return getString(R.string.service_unavailable)
        val binding=splitBinding() ?: return getString(R.string.service_unavailable)
        // Temperature confirmation has its own journal. Do not overlap another command with
        // a weekly write admitted while that confirmation is still open.
        if (!splitWriteSafe() || !broker.openSplit({
                splitWriteSafe() && !machineWriteRecovery.pending && !scheduleBusy &&
                    settingRecoveryOwner?.let(machineWriteRecovery::owns)!=true
            },allowBoilerOverlap=!temperatureWrite.requiresExplicitRetry))
            return getString(R.string.service_write_schedule_record_failed)
        val entry=SplitMachineWriteJournal.Entry(SplitMachineWriteJournal.Kind.SCHEDULE,
            binding.source.address.uppercase(java.util.Locale.ROOT),SplitMachineWriteJournal.Target.Weekly(target.days))
        val send=broker.reserve(entry,binding)
        if(send==null) {
            broker.returnToLegacy()
            refreshSafetyNotification()
            return getString(splitWriteFeedback(R.string.service_write_schedule_record_failed))
        }
        val token=scheduleWrite.begin(target,firstSleepSerial,secondSleepSerial)
        if(token==null) {
            broker.abortUnsent(send,binding,OperationResult.Cancelled("tracker refused before queue"))
            broker.returnToLegacy()
            refreshSafetyNotification()
            return getString(splitWriteFeedback(R.string.service_write_schedule_pending))
        }
        val item=SplitPending(send,binding,token)
        splitWeek=item
        event(ResourceMessage(R.string.service_write_schedule_queued),"v2.week.queued", display = false)
        refreshSafetyNotification()
        current.writeSleepSchedule(target,expected,{
            splitWeek===item && splitWriteSafe() && broker.mayDispatch(send,binding)
        }) done@{ result ->
            if(splitWeek!==item)return@done
            val outcome=MachineWriteResult.apply(token,result,MachineWriteResult.Request.Schedule(
                scheduleWrite,firstSleepSerial,secondSleepSerial,snapshot.sleepFirst,snapshot.sleepSecond))
            if(outcome==MachineWriteResult.Outcome.WAITING && broker.enteredReadback(send,binding,result)) {
                item.passiveCut=PassiveCoffeeReadback.after(binding.source,current.coffeeReadbackCursor,elapsedNow())
                event(ResourceMessage(R.string.service_write_schedule_written),"v2.week.written", display = false)
                writeWatchdog.await(token,MachineWriteWatchdog.Request.Schedule(scheduleWrite)) {
                    markSplitUnknown(item)
                    publishSplitWriteFeedback(R.string.service_write_schedule_no_readback,"v2.week.unknown")
                    refreshSafetyNotification()
                }
                current.refreshSleepScheduleReadback({
                    splitWeek === item && hub === current &&
                        scheduleWrite.state == SleepScheduleWriteTracker.State.WAITING_READBACK &&
                        broker.waitsForObservation(item.send, item.binding) && splitReadbackRefreshSafe()
                }) { attempt, refreshResult -> recordScheduleRefresh(false, attempt, refreshResult) }
            } else if(outcome==MachineWriteResult.Outcome.FAILED && broker.abortUnsent(send,binding,result)) {
                splitWeek=null;broker.returnToLegacy()
                publishSplitWriteFeedback(R.string.service_write_schedule_first_not_written,"v2.week.not_sent")
            } else {
                if (item.passiveCut == null) {
                    item.passiveCut = PassiveCoffeeReadback.after(binding.source, current.coffeeReadbackCursor, elapsedNow())
                }
                markSplitUnknown(item)
                publishSplitWriteFeedback(R.string.service_write_schedule_partial_unknown,"v2.week.unknown")
            }
            refreshSafetyNotification()
        }
        return null
    }

    private fun requestSplitBoiler(current:NativeDeviceHub,intent:MachineSettingChange):String? {
        val broker=machineOperations ?: return getString(R.string.service_unavailable)
        val binding=splitBinding() ?: return getString(R.string.service_unavailable)
        if(!allowsSplitBoiler() || !splitWriteSafe())return getString(R.string.service_v2_split_pending)
        val target=when(intent) {
            is MachineSettingChange.BrewHeating -> SplitMachineWriteJournal.Target.Boiler(
                SplitMachineWriteJournal.Target.BoilerId.BREW,intent.enabled)
            is MachineSettingChange.SteamHeating -> SplitMachineWriteJournal.Target.Boiler(
                SplitMachineWriteJournal.Target.BoilerId.STEAM,intent.enabled)
            else -> return getString(R.string.service_v2_split_pending)
        }
        val entry=SplitMachineWriteJournal.Entry(SplitMachineWriteJournal.Kind.BOILER,
            binding.source.address.uppercase(java.util.Locale.ROOT),target)
        val send=broker.reserve(entry,binding) ?: run {
            refreshSafetyNotification()
            return getString(splitWriteFeedback(R.string.service_write_setting_record_failed))
        }
        val token=settingsWrite.begin(intent)
        if(token==null) {
            broker.abortUnsent(send,binding,OperationResult.Cancelled("tracker refused before queue"))
            refreshSafetyNotification()
            return getString(splitWriteFeedback(R.string.service_write_setting_pending))
        }
        val item=SplitPending(send,binding,token)
        splitBoiler=item
        lastSettingWasTemperature=false
        event(ResourceMessage(R.string.service_write_setting_queued,settingsPresentation.changeMessage(intent)),"v2.boiler.queued", display = false)
        current.writeSettingWithEvidence(intent,{
            splitBoiler===item && splitWriteSafe() && splitBoilerSettingsFresh() && broker.mayDispatch(send,binding)
        }) done@{ result,evidence ->
            if(splitBoiler!==item)return@done
            val outcome=MachineWriteResult.apply(token,result,MachineWriteResult.Request.Setting(settingsWrite,settingsSampleSerial))
            if(outcome==MachineWriteResult.Outcome.WAITING && broker.enteredReadback(send,binding,result)) {
                item.settingCut=evidence
                event(ResourceMessage(R.string.service_write_setting_written),"v2.boiler.written", display = false)
                maybeRefreshSplitBoiler()
                writeWatchdog.await(token,MachineWriteWatchdog.Request.Setting(settingsWrite)) {
                    markSplitUnknown(item)
                    publishSplitWriteFeedback(R.string.service_write_setting_no_readback,"v2.boiler.unknown")
                    refreshSafetyNotification()
                }
            } else if(outcome==MachineWriteResult.Outcome.FAILED && broker.abortUnsent(send,binding,result)) {
                splitBoiler=null;broker.returnToLegacy()
                publishSplitWriteFeedback(R.string.service_write_setting_not_written,"v2.boiler.not_sent")
            } else {
                markSplitUnknown(item)
                publishSplitWriteFeedback(R.string.service_write_setting_unknown,"v2.boiler.unknown")
            }
            refreshSafetyNotification()
        }
        return null
    }

    private fun maybeRefreshSplitBoiler() {
        val item=splitBoiler ?: return
        val broker=machineOperations ?: return
        val current=hub ?: return
        fun eligible()=splitWeek==null && !scheduleBusy && splitBoiler===item && hub===current &&
            settingsWrite.state==SettingsWriteTracker.State.WAITING_READBACK &&
            broker.waitsForObservation(item.send,item.binding) && splitWriteSafe()
        if(!eligible())return
        current.refreshBoilerSettings(::eligible,singleBoiler=true) {attempt,result ->
            recordBoilerRefresh(false,attempt,result)
        }
    }

    private fun observeSplitWeek(frame:SleepPart):Boolean {
        val item=splitWeek ?: return false
        val fromUnknown = scheduleWrite.state == SleepScheduleWriteTracker.State.UNKNOWN
        if(scheduleWrite.state!=SleepScheduleWriteTracker.State.WAITING_READBACK && !fromUnknown)return false
        val broker=machineOperations ?: return false
        val current=hub ?: return false
        val binding=splitBinding() ?: return false
        // Strict same-connection guard: cross-connection readback never auto-confirms an UNKNOWN schedule write.
        if(item.binding.source!==binding.source)return false
        val first=current.latestNativeWeeklyFirst ?: return false
        val second=current.latestNativeWeeklySecond ?: return false
        if(first.value!==snapshot.sleepFirst || second.value!==frame)return false
        val plan=item.passiveCut?.weeklyPair(first,second,elapsedNow()) ?: return false
        if(fromUnknown) {
            val afterUnknown=item.unknownAfter ?: return false
            if(first.receivedAtMs<=afterUnknown || second.receivedAtMs<=afterUnknown)return false
        }
        val target=item.send.entry.target as? SplitMachineWriteJournal.Target.Weekly ?: return false
        if(plan.days!=target.days)return false
        if(!scheduleWrite.canConfirm(firstSleepSerial,secondSleepSerial,first.value,second.value,
                allowSameConnectionMatch=fromUnknown))return false
        if(!settleSplitVerified(broker,item))return false
        scheduleWrite.observe(firstSleepSerial,secondSleepSerial,first.value,second.value,
            allowSameConnectionMatch=fromUnknown)
        splitWeek=null
        maybeRefreshSplitBoiler()
        broker.returnToLegacy()
        publishSplitWriteFeedback(R.string.service_write_schedule_confirmed,"v2.week.confirmed", display = false)
        return true
    }

    private fun observeSplitBoiler(frame:Settings):Boolean {
        val item=splitBoiler ?: return false
        if(settingsWrite.state!=SettingsWriteTracker.State.WAITING_READBACK)return false
        val broker=machineOperations ?: return false
        val change=settingsWrite.change
        if(observedSetting(change,item.settingCut,frame)!=CoffeeReadbackEvidence.Setting.Observation.MATCH ||
            !settleSplitVerified(broker,item))return false
        settingsWrite.observe(settingsSampleSerial,frame)
        splitBoiler=null
        broker.returnToLegacy()
        publishSplitWriteFeedback(R.string.service_event_setting_confirmed,"v2.boiler.confirmed", display = false)
        return true
    }

    private fun splitWriteFeedback(resource:Int):Int =
        if(machineOperations?.splitStorageFailed==true) R.string.service_v2_split_storage_failed else resource

    private fun publishSplitWriteFeedback(resource:Int,kind:String,display:Boolean=true) {
        val message=splitWriteFeedback(resource)
        val storageFailed=message!=resource
        event(ResourceMessage(message),if(storageFailed) "v2.recovery.storage_failed" else kind,
            display=display || storageFailed)
    }

    private fun settleSplitVerified(broker:CanonicalMachineOperationBroker,item:SplitPending):Boolean {
        if(broker.splitStorageFailed)return false
        if(broker.settleVerified(item.send,item.binding))return true
        if(broker.splitStorageFailed) {
            event(ResourceMessage(R.string.service_v2_split_storage_failed),"v2.recovery.storage_failed")
            refreshSafetyNotification()
        }
        return false
    }

    internal data class SplitObservation(val choice:CanonicalMachineOperationBroker.RecoveryChoice,
        val observed:SplitMachineWriteJournal.Target,val source:CoffeeReadbackSource)

    internal val splitRecoveryChoices get()=machineOperations?.recoveryChoices().orEmpty()

    internal fun splitRecoveryMessage(choice:CanonicalMachineOperationBroker.RecoveryChoice):Int {
        if(machineOperations?.splitRecoveryBlocked==true || opaqueV2RecoveryFence)
            return splitWriteFeedback(R.string.service_v2_split_recovery_blocked)
        var resource=R.string.service_v2_split_recovery_wait
        splitObservation(choice) {resource=it}
        return resource
    }

    internal fun splitObservation(choice:CanonicalMachineOperationBroker.RecoveryChoice):SplitObservation? =
        splitObservation(choice) {}

    private fun splitObservation(choice:CanonicalMachineOperationBroker.RecoveryChoice,
        needsReport:(Int)->Unit):SplitObservation? {
        if(choice !in splitRecoveryChoices)return null
        val current=hub ?: return null
        val binding=splitBinding() ?: return null
        if(!choice.entry.address.equals(binding.source.address,ignoreCase=true) || manualSafetyResource!=null ||
            !splitWriteSafe())return null
        val after=restoredSplitAfter ?: when(choice.entry.kind) {
            SplitMachineWriteJournal.Kind.SCHEDULE -> splitWeek?.unknownAfter
            SplitMachineWriteJournal.Kind.BOILER -> splitBoiler?.unknownAfter
        } ?: return null
        val now=elapsedNow()
        val idle=current.latestNativeIdle ?: return null
        if(idle.cursor.source!==binding.source || idle.capturedAtMs<=after)return null
        val observed=when(val target=choice.entry.target) {
            is SplitMachineWriteJournal.Target.Boiler -> {
                val settings=current.latestOrdinaryCoffeeSettings ?: return null
                if(settings.cursor.source!==binding.source || settings.value!==snapshot.settings ||
                    settings.receivedAtMs<=after || !SettingsFreshness.isFresh(settings.receivedAtMs,now))return null
                val enabled=when(target.boiler) {
                    SplitMachineWriteJournal.Target.BoilerId.BREW -> MachineSettingChange.BrewHeating(true).matches(settings.value)
                    SplitMachineWriteJournal.Target.BoilerId.STEAM -> MachineSettingChange.SteamHeating(true).matches(settings.value)
                }
                SplitMachineWriteJournal.Target.Boiler(target.boiler,enabled)
            }
            is SplitMachineWriteJournal.Target.Weekly -> {
                val first=current.latestNativeWeeklyFirst?.takeIf {
                    it.cursor.source===binding.source && it.value===snapshot.sleepFirst &&
                        it.receivedAtMs>after && SettingsFreshness.isFresh(it.receivedAtMs,now)
                }
                if(first==null) {
                    needsReport(R.string.service_v2_split_week_first_missing)
                    return null
                }
                val second=current.latestNativeWeeklySecond?.takeIf {
                    it.cursor.source===binding.source && it.value===snapshot.sleepSecond &&
                        it.receivedAtMs>after && it.cursor.sequence>first.cursor.sequence &&
                        SleepScheduleFreshness.isFresh(first.value,first.receivedAtMs,it.value,it.receivedAtMs,now)
                }
                if(second==null) {
                    needsReport(R.string.service_v2_split_week_second_missing)
                    return null
                }
                val plan=WeeklySleepSchedule.fromReadback(first.value,second.value) ?: return null
                SplitMachineWriteJournal.Target.Weekly(plan.days)
            }
            null -> return null
        }
        return SplitObservation(choice,observed,binding.source)
    }

    internal fun resolveSplitObservation(observation:SplitObservation):Boolean {
        val broker=machineOperations ?: return false
        val binding=splitBinding() ?: return false
        if(splitObservation(observation.choice)!=observation)return false
        // Revalidate before accepting. The broker invokes this inline on the same pinned owner.
        if(!broker.resolveObserved(observation.choice,binding) {
                splitBinding()?.source===observation.source && snapshot.coffeeState==DeviceState.READY
            }) {
            if(broker.splitStorageFailed)refreshSafetyNotification()
            return false
        }
        when(observation.choice.entry.kind) {
            SplitMachineWriteJournal.Kind.SCHEDULE -> {
                splitWeek?.let {scheduleWrite.acknowledgeUnknown(it.trackerToken)}
                splitWeek=null
            }
            SplitMachineWriteJournal.Kind.BOILER -> {
                splitBoiler?.let {settingsWrite.acknowledgeUnknown(it.trackerToken)}
                splitBoiler=null
            }
        }
        if(!broker.restoredAndResolved)broker.returnToLegacy()
        routineSettingQueue.clearNotices()
        refreshSafetyNotification()
        if(broker.splitStorageFailed)return false
        event(ResourceMessage(if(broker.restoredAndResolved) R.string.service_v2_split_restart_required
            else R.string.service_v2_split_reconciled),"v2.recovery.observed_not_command_confirmation")
        return true
    }

    fun enterSleepNow(analyticsEntry: String = "home"): String? {
        analyticsSleepEntry = analyticsEntry
        clearPendingIdleFreshStart()
        interruptUpdateInstallation()
        if (mock != null) {
            val result = mock.sleepNow()
            if (result == null) {
                refreshMock(mock)
                event(ResourceMessage(R.string.service_write_sleep_mock), "mock.sleep")
                analyticsOrNull?.trackPreheatAction(
                    action = "sleep",
                    entry = analyticsSleepEntry,
                    targetTempC = snapshot.settings?.brewTemperatureC,
                )
            }
            return result
        }
        if (manualShotActive) return getString(R.string.service_write_sleep_manual_block)
        machineControlSafetyMessage?.let { return it }
        val current = hub ?: return getString(R.string.service_unavailable)
        if (cupResetBusy) return getString(R.string.service_write_cups_waiting)
        if (scheduleBusy) return getString(R.string.service_write_schedule_waiting)
        if (sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_write_sleep_pending)
        if (ShotGate.active(shotState)) return getString(R.string.service_write_sleep_shot_block)
        if (blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK))
            return getString(R.string.service_write_setting_waiting)
        if (brewPreparation.active) return getString(R.string.service_write_preheat_block)
        if (snapshot.coffeeState != DeviceState.READY) return getString(R.string.start_block_coffee_not_ready)
        val now = elapsedNow()
        val idle = snapshot.coffee as? IdleTelemetry ?: return getString(R.string.service_write_idle_waiting)
        val observedAt = snapshot.coffeeAt ?: return getString(R.string.service_write_idle_waiting)
        if (!TelemetryFreshness.isFresh(observedAt, now)) return getString(R.string.service_write_idle_stale)
        if (idle.sleepStateRaw == 1) return getString(R.string.service_write_sleep_already_asleep)
        if (idle.sleepStateRaw != 0) return getString(R.string.service_write_sleep_state_unknown)
        val coffeeAddress = current.coffeeAddress ?: return getString(R.string.service_write_sleep_identity_missing)
        clearQuietNonSafetyRecoveryIfIdle("enter_sleep_now")
        val token = when (val registration = MachineWriteRegistration.begin(machineWriteRecovery,
            coffeeAddress, MachineWriteRegistration.Request.Sleep(sleepNow, sleepSampleSerial))) {
            MachineWriteRegistration.Result.Busy -> return getString(R.string.service_write_sleep_pending)
            MachineWriteRegistration.Result.RecordFailed -> return getString(R.string.service_write_sleep_record_failed)
            is MachineWriteRegistration.Result.Registered -> registration.token
        }
        val recoveryOwner=requireNotNull(machineWriteRecovery.captureOwnership())
        sleepRecoveryOwner=recoveryOwner
        val passiveRequest=registerPassive(PassiveKind.SLEEP,current,recoveryOwner,token)
        recoveryAfterSleepSerial = sleepSampleSerial
        refreshSafetyNotification()
        event(ResourceMessage(R.string.service_write_sleep_queued), "sleep.requested")
        current.enterSleep({ machineWriteRecovery.owns(recoveryOwner) && permitsOrdinaryWrite(current,coffeeAddress,token,MachineWriteDispatchPermit.Request.Sleep(sleepNow)) }) done@{ result ->
            val outcome = MachineWriteResult.apply(token, result, MachineWriteResult.Request.Sleep(sleepNow, sleepSampleSerial))
            if (outcome == MachineWriteResult.Outcome.IGNORED) return@done
            completePassive(PassiveKind.SLEEP,passiveRequest,result)
            when (outcome) {
                MachineWriteResult.Outcome.WAITING -> {
                    event(ResourceMessage(R.string.service_write_sleep_written), "sleep.written")
                    analyticsOrNull?.trackPreheatAction(
                        action = "sleep",
                        entry = analyticsSleepEntry,
                        targetTempC = snapshot.settings?.brewTemperatureC,
                    )
                    writeWatchdog.await(token, MachineWriteWatchdog.Request.Sleep(sleepNow)) { serials ->
                        expirePassive(PassiveKind.SLEEP,passiveRequest)
                        recoveryAfterSleepSerial = serials.sleep
                        event(ResourceMessage(R.string.service_write_sleep_no_readback), "sleep.unknown")
                        refreshSafetyNotification()
                    }
                }
                MachineWriteResult.Outcome.FAILED -> {
                    if (!machineWriteRecovery.clear(recoveryOwner))
                        event(ResourceMessage(R.string.service_write_sleep_clear_failed), "sleep.recovery_clear_failed")
                    refreshSafetyNotification()
                    event(ResourceMessage(R.string.service_write_sleep_not_written), "sleep.failed")
                }
                MachineWriteResult.Outcome.UNKNOWN -> {
                    recoveryAfterSleepSerial = sleepSampleSerial
                    event(ResourceMessage(R.string.service_write_sleep_unknown), "sleep.unknown")
                    refreshSafetyNotification()
                }
                else -> Unit
            }
        }
        return null
    }
    internal val scaleWeightControlActive: Boolean
        get() = MissingScaleFallback.weightControlActive(
            scaleState = snapshot.scaleState,
            scaleObservation = snapshot.scaleObservation,
            mockMode = mock != null,
        )

    private fun selectedCurve(profileId: String, slot: Int): CurveProfile? {
        fixtureCurveLibrary?.let {
            return profileId.takeIf { id -> id == fixtureCurveId && slot == 7 }
                ?.let { id -> it.resolve(id,false,slot) }
        }
        val selectedId = if (slot == 7)
            getSharedPreferences("curves", MODE_PRIVATE).getString("selected", null)
        else if (slot in 1..5)
            PresetSlots.curveId(slot, getSharedPreferences("presets", MODE_PRIVATE)
                .getString(PresetSlots.key(slot), null), (application as MobileApplication).curves)
        else null
        return profileId.takeIf { it == selectedId }?.let { id ->
            val library = (application as MobileApplication).curves
            val item = library.find(id)
            val overrideTarget = perShotTargetWeight(id)
            if (item?.customDocument?.isAdvancedMode == true && overrideTarget != null && slot == 7) {
                CustomCurveAdapter.profile(item.customDocument, scaleWeightControlActive, slot, overrideTarget)
            } else {
                library.resolve(id, scaleWeightControlActive, slot)
            }
        }
    }
    /** Trusted 0x83 brew temperature compensation (tenths of °C) for the active connection, or null when unavailable. */
    internal val trustedBrewCompensationTenthsC: Int?
        get() = snapshot.settings?.takeIf { machineBrewSettingsAvailable }?.brewCompensationTenthsC

    /**
     * Display-only brew temperature compensation: uses active 0x83 settings when present, or the
     * same machine's last known 0x83 compensation exclusively in P1 uplink-preserved read-only mode.
     * Never falls back to 0 / uncompensated raw temperature.
     */
    internal val displayBrewCompensationTenthsC: Int?
        get() = trustedBrewCompensationTenthsC ?: lastKnownCoffeeCompensation.forUplinkPreservedDisplay(
            coffeeAddress = hub?.coffeeAddress,
            coffeeState = snapshot.coffeeState,
            uplinkPreservedDownlinkFault = hub?.coffeeDownlinkUnresponsive == true,
        )

    fun currentCorrectedBrewTemperature(): Int? {
        val frame = snapshot.coffee as? IdleTelemetry ?: return null
        val comp = trustedBrewCompensationTenthsC ?: return null
        val now = elapsedNow()
        if (snapshot.coffeeState != DeviceState.READY || !TelemetryFreshness.isFresh(snapshot.coffeeAt, now)) return null
        return BrewPreparation.correctedTemperature(frame.brewTemperatureHundredthsC, comp)
    }
    /** Display-only corrected brew temperature using the 10s Home/Extraction display staleness window. */
    internal fun displayCorrectedBrewTemperature(now: Long = elapsedNow()): Int? {
        val frame = LiveTelemetry.machineDisplay(snapshot.coffee, snapshot.coffeeState, snapshot.coffeeAt, now)
            as? IdleTelemetry ?: return null
        val comp = displayBrewCompensationTenthsC ?: return null
        return BrewPreparation.correctedTemperature(frame.brewTemperatureHundredthsC, comp)
    }
    /** One read-only reason for the grey start action in both extraction screens. No writes. */
    private fun customCurveFirmwareBlock(profile: CurveProfile?): String? {
        val sequence = profile?.let { controlledCurveLibrary().find(it.id)?.sequenceDocument }
        if (sequence != null) {
            val unsupported = sequence.buildRuns().firstOrNull {
                !CustomCurveFirmwarePolicy.permits(it.parameters, coffeeFirmware)
            } ?: return null
            return getString(if (CustomCurveFirmwarePolicy.isPressureFollow(unsupported.parameters))
                R.string.follow_firmware_required else R.string.flow_editor_firmware_required)
        }
        val customDoc = profile?.let { controlledCurveLibrary().find(it.id)?.customDocument }
        customDoc?.advancedProfile?.let { advanced ->
            val unsupported = advanced.stages.indices.firstOrNull { idx ->
                val p = advanced.buildStageParameters(idx, customDoc.temperatureC, advanced.totalSafetyWaterBudgetMl)
                !CustomCurveFirmwarePolicy.permits(p, coffeeFirmware)
            } ?: return null
            val p = advanced.buildStageParameters(unsupported, customDoc.temperatureC, advanced.totalSafetyWaterBudgetMl)
            return getString(if (CustomCurveFirmwarePolicy.isPressureFollow(p))
                R.string.follow_firmware_required else R.string.flow_editor_firmware_required)
        }
        val configured = customDoc?.configuration != null
        return if (configured && !CustomCurveFirmwarePolicy.permits(requireNotNull(profile).parameters, coffeeFirmware))
            getString(if (CustomCurveFirmwarePolicy.isPressureFollow(profile.parameters))
                R.string.follow_firmware_required else R.string.flow_editor_firmware_required) else null
    }
    fun extractionStartBlock(profile: CurveProfile?, invalidCurve: Boolean = false): String? =
        extractionStartBlock(profile, invalidCurve, readiness = false)

    internal fun extractionReadinessMessage(profile: CurveProfile?, invalidCurve: Boolean = false): String? =
        extractionStartBlock(profile, invalidCurve, readiness = true)

    private fun extractionStartBlock(profile: CurveProfile?, invalidCurve: Boolean, readiness: Boolean): String? {
        if (!running) return getString(R.string.service_unavailable)
        val quietReadback = readiness && v2SettingEvidence && !BuildConfig.BLE_SAME_ID_QA
        (if(readiness) machineControlAttentionMessage else machineControlSafetyMessage)?.let { return it }
        if (manualShotActive) return getString(R.string.extraction_manual_block)
        if (invalidCurve) return getString(R.string.extraction_invalid_curve_block)
        if (!quietReadback && hub?.settingsSyncBlocksStart == true) return getString(R.string.ble_settings_sync_before_start)
        customCurveFirmwareBlock(profile)?.let { return it }
        val advancedRequiresScale = profile?.let {
            controlledCurveLibrary().find(it.id)?.customDocument?.advancedProfile?.requiresScale == true
        } == true
        if (advancedRequiresScale && !scaleWeightControlActive) {
            return getString(R.string.advanced_scale_required_block)
        }
        tareStartBlock(forTargetWeight = (profile?.targetHundredthsGram ?: 0) > 0)?.let { return it }
        val now = elapsedNow()
        val validated = profile?.let((application as MobileApplication).curves::validated) == true
        val gateBlock = shotGate.startBlock(profile, snapshot.coffeeState, snapshot.coffee, snapshot.coffeeAt,
            snapshot.scaleState, snapshot.scaleObservation, now, shotState, validated = validated,
            downlinkUnresponsive = coffeeDownlinkControlUnresponsive)
        if (gateBlock != null) {
            val deferrable = gateBlock == getString(R.string.start_block_idle_not_fresh) &&
                canDeferStartAcrossReadbackGap(profile, now) &&
                shotGate.startBlock(profile, snapshot.coffeeState, snapshot.coffee, now,
                    snapshot.scaleState, snapshot.scaleObservation, now, shotState, validated = validated,
                    downlinkUnresponsive = coffeeDownlinkControlUnresponsive) == null
            if (!deferrable) return gateBlock
        }
        if ((!quietReadback || !ongoingSettingsWrite) &&
            blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK))
            return getString(R.string.service_shot_settings_start_block)
        if (MachineRecoveryActivity.isBusy(sleepNowState))
            return getString(if(readiness) R.string.sleep_entering else R.string.service_shot_sleep_start_block)
        // Temperature preparation is start-only: callers must still be able to preheat.
        return null
    }
    fun studioStartReason(profile:CurveProfile):io.openhoyi.session.PreheatGate.StartBlock? =
        if(!machineBrewSettingsAvailable)io.openhoyi.session.PreheatGate.StartBlock.SETTINGS_MISSING
        else io.openhoyi.session.PreheatGate.startBlock(snapshot.settings,currentCorrectedBrewTemperature(),
            profile.id,profile.temperatureC,brewPreparation)
    fun studioStartBlock(profile: CurveProfile): String? = if (!machineBrewSettingsAvailable)
        getString(R.string.studio_settings_stale) else studioStartGate.block(
        snapshot.settings, currentCorrectedBrewTemperature(), profile, brewPreparation)
    /** Explicit user-action recovery when brew/preheat hits stale settings; never called from render(). */
    internal fun refreshBrewSettingsIfStale(): Boolean =
        mock == null && snapshot.coffeeState == DeviceState.READY && !machineBrewSettingsAvailable &&
            refreshStaleMachineSettings(explicit = true)
    /** Explicit use only. A caller permit gates the positive write, never its cancellation. */
    fun useCurveForPreheat(profileId: String, expectedScaleMode: Boolean?, slot: Int,
        sourcePermit: (() -> Boolean)? = null,
        onPermitSettled: (() -> Unit)? = null,
        analyticsEntry: String = "home"): String? {
        analyticsPreheatEntry = analyticsEntry
        fun sourceValid() = sourcePermit == null || runCatching(sourcePermit).getOrDefault(false)
        if (!sourceValid()) return getString(R.string.shortcut_start_cancelled)
        val settings = snapshot.settings ?: return autoPreheatRejected(ResourceMessage(R.string.settings_missing))
        if (settings.flags and 0x04 == 0) return null
        val profile = selectedCurve(profileId, slot)
            ?: return autoPreheatRejected(ResourceMessage(R.string.start_block_curve_missing))
        if (!machineBrewSettingsAvailable) {
            refreshBrewSettingsIfStale()
            return autoPreheatRejected(ResourceMessage(R.string.studio_settings_stale))
        }
        // Same target temperature while preheating/ready: silently adopt the new recipe without interrupting brewWait.
        if (PreheatStatusPresentation.normal(brewPreparation.state) &&
            brewPreparation.targetC == profile.temperatureC) {
            replacePendingPreheatFollowUp(null)
            brewPreparation.adoptProfile(profile.id, profile.temperatureC)
            val identity = shortcutDeviceIdentity
            if (identity != null && autoPreheatIntent != null) {
                autoPreheatIntent = io.openhoyi.session.AutoPreheatIntent(
                    profile.id,
                    profile.temperatureC,
                    slot,
                    identity,
                    shortcutConfigurationRevision,
                ).also { it.requestId = brewPreparation.requestId }
            }
            autoPreheatResource = null
            syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            return null
        }
        val actual = currentCorrectedBrewTemperature()
            ?: return autoPreheatRejected(ResourceMessage(R.string.service_auto_temperature_waiting))
        // Different target temperature (or pending cancel) while preheat is active:
        // serialize cancel (brewWait(0)) -> setBrewWait(newTarget) so real BLE never races on brewPreparation.active.
        if (brewPreparation.active) {
            if (!PreheatStatusPresentation.normal(brewPreparation.state) &&
                brewPreparation.state != BrewPreparation.State.CANCELLING) {
                return autoPreheatRejected(ResourceMessage(R.string.service_shot_preheat_pending))
            }
            if (BrewPreparation.isAtTarget(actual, profile.temperatureC)) {
                replacePendingPreheatFollowUp(null)
                autoPreheatResource = null
                if (brewPreparation.state != BrewPreparation.State.CANCELLING) {
                    cancelBrewPreparationMessage()
                }
                return null
            }
            if (mock == null && settings.firmwareInteger == 0x114 && profile.temperatureC > 96) {
                return autoPreheatRejected(ResourceMessage(R.string.service_auto_target_unsupported))
            }
            if (!settings.brewHeating) return autoPreheatRejected(ResourceMessage(R.string.service_auto_boiler_off))
            val identity = shortcutDeviceIdentity
                ?: return autoPreheatRejected(ResourceMessage(R.string.service_unavailable))
            replacePendingPreheatFollowUp(
                PendingPreheatFollowUp.SwitchTarget(
                    profileId = profile.id,
                    expectedScaleMode = expectedScaleMode,
                    slot = slot,
                    targetC = profile.temperatureC,
                    sourcePermit = sourcePermit,
                    onPermitSettled = onPermitSettled,
                    connectionIdentity = identity,
                    configRevision = shortcutConfigurationRevision,
                ),
            )
            autoPreheatResource = null
            autoPreheatInitialTemperature = actual
            if (brewPreparation.state != BrewPreparation.State.CANCELLING) {
                val blocked = cancelBrewPreparationMessage()
                if (blocked != null) {
                    replacePendingPreheatFollowUp(null)
                    return autoPreheatRejected(ResourceMessage(R.string.service_auto_request_blocked, blocked))
                }
            }
            return null
        }
        autoPreheatResource = null
        autoPreheatInitialTemperature = null
        if (BrewPreparation.isAtTarget(actual, profile.temperatureC)) return null
        // 1.1.4 clips positive 0x11 targets to 96 C. Do not wait forever for an unreachable request.
        if (mock == null && settings.firmwareInteger == 0x114 && profile.temperatureC > 96)
            return autoPreheatRejected(ResourceMessage(R.string.service_auto_target_unsupported))
        if (!settings.brewHeating) return autoPreheatRejected(ResourceMessage(R.string.service_auto_boiler_off))
        return startAutoPreheatNow(
            profile.id,
            expectedScaleMode,
            slot,
            profile.temperatureC,
            actual,
            sourcePermit,
            onPermitSettled,
        )
    }

    private fun startAutoPreheatNow(
        profileId: String,
        expectedScaleMode: Boolean?,
        slot: Int,
        targetC: Int,
        actualTempHundredths: Int,
        sourcePermit: (() -> Boolean)?,
        onPermitSettled: (() -> Unit)? = null,
    ): String? {
        fun sourceValid() = sourcePermit == null || runCatching(sourcePermit).getOrDefault(false)
        if (!sourceValid()) {
            onPermitSettled?.invoke()
            return getString(R.string.shortcut_start_cancelled)
        }
        val identity = shortcutDeviceIdentity ?: run {
            onPermitSettled?.invoke()
            return autoPreheatRejected(ResourceMessage(R.string.service_unavailable))
        }
        val intent = io.openhoyi.session.AutoPreheatIntent(
            profileId,
            targetC,
            slot,
            identity,
            shortcutConfigurationRevision,
        )
        autoPreheatIntent = intent
        autoPreheatInitialTemperature = actualTempHundredths
        val blocked = prepareBrewRequest(profileId, expectedScaleMode, slot, {
            autoPreheatIntent === intent && intent.permitsStart(shortcutDeviceIdentity, shortcutConfigurationRevision) &&
                sourceValid()
        }, onPermitSettled)
        if (blocked != null) {
            intent.invalidate()
            onPermitSettled?.invoke()
            autoPreheatResource = ResourceMessage(R.string.service_auto_request_blocked, blocked)
            return blocked
        }
        intent.requestId = brewPreparation.requestId
        syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
        return null
    }

    internal fun cancelPreheatAndApplySetting(change: MachineSettingChange): String? {
        if (!isNormalPreheatActive) return submitMachineSetting(change)
        replacePendingPreheatFollowUp(PendingPreheatFollowUp.ApplySetting(change))
        if (brewPreparation.state != BrewPreparation.State.CANCELLING) {
            val blocked = cancelBrewPreparationMessage()
            if (blocked != null) {
                replacePendingPreheatFollowUp(null)
                return blocked.render { id, args -> getString(id, *args) }
            }
        }
        return null
    }

    internal fun cancelPreheatAndStepBoilerTarget(boiler: BoilerTargetSteps.Boiler, delta: Int): Boolean {
        if (!isNormalPreheatActive) return stepHomeBoilerTarget(boiler, delta)
        replacePendingPreheatFollowUp(PendingPreheatFollowUp.StepBoilerTarget(boiler, delta))
        if (brewPreparation.state != BrewPreparation.State.CANCELLING) {
            val blocked = cancelBrewPreparationMessage()
            if (blocked != null) {
                replacePendingPreheatFollowUp(null)
                return false
            }
        }
        return true
    }

    internal fun cancelPreheatAndEnterSleep(analyticsEntry: String = "nav_card"): String? {
        analyticsSleepEntry = analyticsEntry
        if (!isNormalPreheatActive) return enterSleepNow(analyticsEntry)
        replacePendingPreheatFollowUp(PendingPreheatFollowUp.EnterSleep)
        if (brewPreparation.state != BrewPreparation.State.CANCELLING) {
            val blocked = cancelBrewPreparationMessage()
            if (blocked != null) {
                replacePendingPreheatFollowUp(null)
                return blocked.render { id, args -> getString(id, *args) }
            }
        }
        return null
    }

    private fun dispatchPreheatFollowUp(followUp: PendingPreheatFollowUp?) {
        if (followUp == null) return
        if (!running || snapshot.coffeeState != DeviceState.READY) {
            (followUp as? PendingPreheatFollowUp.SwitchTarget)?.onPermitSettled?.invoke()
            syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            return
        }
        when (followUp) {
            is PendingPreheatFollowUp.SwitchTarget -> {
                if (shortcutDeviceIdentity != followUp.connectionIdentity ||
                    shortcutConfigurationRevision != followUp.configRevision) {
                    followUp.onPermitSettled?.invoke()
                    syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
                    return
                }
                val actual = currentCorrectedBrewTemperature() ?: run {
                    followUp.onPermitSettled?.invoke()
                    syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
                    return
                }
                if (BrewPreparation.isAtTarget(actual, followUp.targetC)) {
                    followUp.onPermitSettled?.invoke()
                    syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
                    return
                }
                val blocked = startAutoPreheatNow(
                    profileId = followUp.profileId,
                    expectedScaleMode = followUp.expectedScaleMode,
                    slot = followUp.slot,
                    targetC = followUp.targetC,
                    actualTempHundredths = actual,
                    sourcePermit = followUp.sourcePermit,
                    onPermitSettled = followUp.onPermitSettled,
                )
                if (blocked != null) {
                    syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
                }
            }
            is PendingPreheatFollowUp.ApplySetting -> {
                submitMachineSetting(followUp.change)
                syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            }
            is PendingPreheatFollowUp.StepBoilerTarget -> {
                stepHomeBoilerTarget(followUp.boiler, followUp.delta)
                syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            }
            PendingPreheatFollowUp.EnterSleep -> {
                enterSleepNow()
                syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            }
        }
    }

    private fun autoPreheatRejected(message: ResourceMessage): String? {
        autoPreheatResource = message
        return autoPreheatMessage
    }

    private fun clearStaleAutoPreheatResource() {
        if (brewPreparation.active) return
        val resource = autoPreheatResource ?: return
        val stale = when (resource.resourceId) {
            R.string.service_auto_temperature_waiting -> currentCorrectedBrewTemperature() != null
            R.string.studio_settings_stale -> machineBrewSettingsAvailable
            R.string.settings_missing -> snapshot.settings != null
            R.string.service_auto_boiler_off -> snapshot.settings?.brewHeating == true
            R.string.service_unavailable -> shortcutDeviceIdentity != null
            R.string.service_shot_preheat_pending,
            R.string.service_shot_cancel_done -> true
            else -> false
        }
        val cafeMode = snapshot.settings?.let { it.flags and 0x04 == 0 } == true
        if (stale || cafeMode) autoPreheatResource = null
    }

    private fun clearAutoPreheatOnShotStart() {
        replacePendingPreheatFollowUp(null)
        autoPreheatResource = null
        autoPreheatInitialTemperature = null
        autoPreheatIntent?.invalidate()
        autoPreheatIntent = null
        syncPreheatBackgroundGuard(preheatActive = false)
    }

    /** One best-effort cancellation on leaving. An abnormal connection never queues recovery work. */
    fun leaveAutoPreheat(): String? {
        val intent = autoPreheatIntent ?: return null
        val now = elapsedNow()
        if (!intent.leave(now)) return null
        if (intent.requestId == null || !brewPreparation.active) return null
        if (intent.requestId != brewPreparation.requestId) {
            if (brewPreparation.state == BrewPreparation.State.UNKNOWN) {
                autoPreheatResource = ResourceMessage(R.string.service_auto_cancel_not_sent)
                return autoPreheatMessage
            }
            return null
        }
        fun permit(): Boolean = autoPreheatIntent === intent && intent.permitsCancel(shortcutDeviceIdentity, shortcutConfigurationRevision,
            elapsedNow()) && snapshot.coffeeState == DeviceState.READY &&
            !manualShotActive && !ShotGate.active(shotState)
        autoPreheatResource = ResourceMessage(R.string.service_auto_cancel_requested)
        val blocked = if (!permit()) ResourceMessage(R.string.service_auto_cancel_not_sent)
            else cancelBrewPreparationMessage(::permit)
        if (blocked != null) {
            intent.invalidate()
            // Invalidate the positive write and its watchdog. Never retry it after reconnect.
            if (brewPreparation.active) brewPreparation.disconnected()
            autoPreheatResource = ResourceMessage(R.string.service_auto_cancel_blocked, blocked)
            event(requireNotNull(autoPreheatResource), "brew_wait.auto_cancel_skipped")
            refreshSafetyNotification()
        } else if (mock != null) {
            autoPreheatResource = ResourceMessage(R.string.service_shot_cancel_mock_done)
        }
        return autoPreheatMessage
    }

    fun prepareBrew(profileId: String, expectedScaleMode: Boolean?, slot: Int,
        analyticsEntry: String = "extraction_dialog"): String? {
        analyticsPreheatEntry = analyticsEntry
        clearPendingIdleFreshStart()
        replacePendingPreheatFollowUp(null)
        val blocked = prepareBrewRequest(profileId, expectedScaleMode, slot, null)
        if (blocked == null) {
            autoPreheatResource = null
            autoPreheatInitialTemperature = null
            syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
        }
        return blocked
    }

    private fun prepareBrewRequest(profileId: String, expectedScaleMode: Boolean?, slot: Int,
        automaticPermit: (() -> Boolean)?,
        onPermitSettled: (() -> Unit)? = null): String? {
        interruptUpdateInstallation()
        if (mock != null) {
            if (brewPreparation.active) return getString(R.string.service_shot_preheat_mock_pending)
            val profile = selectedCurve(profileId, slot) ?: return getString(R.string.start_block_curve_missing)
            if (profile.scaleMode != expectedScaleMode) return getString(R.string.service_shot_mock_scale_changed)
            val library = controlledCurveLibrary()
            shotGate.startBlock(profile, snapshot.coffeeState, snapshot.coffee, snapshot.coffeeAt,
                snapshot.scaleState, snapshot.scaleObservation, elapsedNow(), shotState,
                validated = library.validated(profile))?.let { return it }
            val now = elapsedNow()
            val result = mock.beginPreheat(profile.temperatureC, now)
            if (result != null) return result
            val token = brewPreparation.begin(profile.id, profile.temperatureC)
                ?: run { mock?.cancelPreheat(now); return getString(R.string.service_shot_preheat_mock_failed) }
            brewPreparation.written(token, OperationResult.Success(), idleSampleSerial)
            refreshMock(mock, now)
            onPermitSettled?.invoke()
            event(ResourceMessage(R.string.service_shot_preheat_mock_target, profile.temperatureC.toString()), "mock.brew_wait")
            analyticsOrNull?.trackPreheatAction(
                action = "start",
                entry = analyticsPreheatEntry,
                targetTempC = profile.temperatureC,
            )
            return null
        }
        if (manualShotActive) return getString(R.string.service_shot_preheat_manual_block)
        machineControlSafetyMessage?.let { return it }
        val current = hub ?: return getString(R.string.service_unavailable)
        if (cupResetBusy) return getString(R.string.service_write_cups_waiting)
        if (scheduleBusy) return getString(R.string.service_write_schedule_waiting)
        if (brewPreparation.active) return getString(R.string.service_shot_preheat_pending)
        if (sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_write_sleep_waiting)
        if (blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK))
            return getString(R.string.service_write_setting_waiting)
        val settings = snapshot.settings ?: return getString(R.string.settings_missing)
        if (!machineBrewSettingsAvailable) {
            refreshBrewSettingsIfStale()
            return getString(R.string.service_shot_preheat_settings_stale)
        }
        if (settings.flags and 0x04 == 0) return getString(R.string.service_shot_preheat_cafe_mode)
        val profile = selectedCurve(profileId, slot)
        if (profile != null && profile.scaleMode != expectedScaleMode) return getString(R.string.service_shot_scale_changed)
        val library = controlledCurveLibrary()
        val blocked = shotGate.startBlock(profile, snapshot.coffeeState, snapshot.coffee, snapshot.coffeeAt,
            snapshot.scaleState, snapshot.scaleObservation, elapsedNow(), current.extraction.state,
            validated = profile?.let(library::validated) == true)
        if (blocked != null) return blocked
        requireNotNull(profile)
        val actual = currentCorrectedBrewTemperature() ?: return getString(R.string.service_shot_temperature_waiting)
        if (BrewPreparation.isAtTarget(actual, profile.temperatureC)) return getString(R.string.service_shot_preheat_already_ready)
        val coffeeAddress = current.coffeeAddress ?: return getString(R.string.service_shot_preheat_identity_missing)
        clearQuietNonSafetyRecoveryIfIdle("prepare_brew")
        val token = when (val registration = MachineWriteRegistration.begin(machineWriteRecovery,
            coffeeAddress, MachineWriteRegistration.Request.BrewWait(brewPreparation, profile.id, profile.temperatureC))) {
            MachineWriteRegistration.Result.Busy -> return getString(R.string.service_shot_preheat_failed)
            MachineWriteRegistration.Result.RecordFailed -> return getString(R.string.service_shot_preheat_record_failed)
            is MachineWriteRegistration.Result.Registered -> registration.token
        }
        val recoveryOwner=requireNotNull(machineWriteRecovery.captureOwnership())
        val passiveRequest=registerPassive(PassiveKind.PREHEAT,current,recoveryOwner,token)
        recoveryAfterBrewWaitIdleSerial = idleSampleSerial
        refreshSafetyNotification()
        event(ResourceMessage(R.string.service_shot_preheat_queued, profile.temperatureC.toString()), "brew_wait.requested",
            display = !v2SettingEvidence || BuildConfig.BLE_SAME_ID_QA)
        val automatic = automaticPermit != null
        current.setBrewWait(profile.temperatureC, {
            holdsMachineWriter() && (automaticPermit?.invoke() != false) && BrewWriteDispatchPermit.allows(token,brewPreparation,profile.temperatureC,
                BrewWriteDispatchPermit.Context(machineWriteRecovery,recoveryOwner,coffeeAddress,current.coffeeAddress,
                    hub === current,snapshot.coffeeState==DeviceState.READY,manualShotActive,shotRecovery.pending,
                    ShotGate.active(current.extraction.state),selectedCurve(profileId,slot)==profile && library.validated(profile)))
        }) done@{ result ->
            onPermitSettled?.invoke()
            val outcome = MachineWriteResult.apply(token, result, MachineWriteResult.Request.BrewWait(brewPreparation, idleSampleSerial))
            if (outcome == MachineWriteResult.Outcome.IGNORED) return@done
            completePassive(PassiveKind.PREHEAT,passiveRequest,result)
            when (outcome) {
                MachineWriteResult.Outcome.WAITING -> {
                    event(ResourceMessage(R.string.service_shot_preheat_written), "brew_wait.written",
                        display = !v2SettingEvidence || BuildConfig.BLE_SAME_ID_QA)
                    if (manualShotActive) {
                        consumeActivePreheatForPassiveShot(current.coffeeAddress)
                        refreshSafetyNotification()
                        return@done
                    }
                    analyticsOrNull?.trackPreheatAction(
                        action = "start",
                        entry = analyticsPreheatEntry,
                        targetTempC = profile.temperatureC,
                    )
                    preheatTimeoutScheduler(BrewPreparationWatchdog.TIMEOUT_MS) timeout@{
                        if (brewPreparation.isActive(token)) {
                            replacePendingPreheatFollowUp(null)
                        }
                        if (automatic) {
                            if (brewPreparation.isActive(token)) {
                                leaveAutoPreheat()
                                if (brewPreparation.timedOut(token)) {
                                    recoveryAfterBrewWaitIdleSerial = maxOf(recoveryAfterBrewWaitIdleSerial, idleSampleSerial)
                                    autoPreheatResource = ResourceMessage(R.string.service_auto_cancel_not_sent)
                                    refreshSafetyNotification()
                                }
                                applyPreheatBackgroundDecision(preheatBackgroundGuard.onWatchdogExpired(appVisibility.visible))
                            }
                            return@timeout
                        }
                        val expiry = BrewPreparationWatchdog.expire(brewPreparation,token,{
                            hub === current && machineWriteRecovery.owns(recoveryOwner) &&
                                current.coffeeAddress?.equals(coffeeAddress,ignoreCase=true)==true
                        },ResourceMessage(R.string.service_shot_cancel_original_device),::cancelBrewPreparationMessage)
                        when(expiry?.outcome) {
                            BrewPreparationWatchdog.Outcome.CANCEL_REQUESTED -> {
                                event(ResourceMessage(R.string.service_shot_preheat_timeout_cancel), "brew_wait.timeout_cancel_requested")
                                applyPreheatBackgroundDecision(preheatBackgroundGuard.onWatchdogExpired(appVisibility.visible))
                            }
                            BrewPreparationWatchdog.Outcome.CANCEL_BLOCKED -> {
                                recoveryAfterBrewWaitIdleSerial = maxOf(recoveryAfterBrewWaitIdleSerial, idleSampleSerial)
                                event(ResourceMessage(R.string.service_shot_preheat_timeout_blocked, expiry.blocked ?: "null"), "brew_wait.timeout_cancel_blocked")
                                refreshSafetyNotification()
                                applyPreheatBackgroundDecision(preheatBackgroundGuard.onWatchdogExpired(appVisibility.visible))
                            }
                            null -> Unit
                        }
                    }
                }
                MachineWriteResult.Outcome.FAILED -> event(ResourceMessage(R.string.service_shot_preheat_not_written), "brew_wait.failed")
                MachineWriteResult.Outcome.UNKNOWN -> {
                    recoveryAfterBrewWaitIdleSerial = maxOf(recoveryAfterBrewWaitIdleSerial, idleSampleSerial)
                    event(ResourceMessage(R.string.service_shot_preheat_unknown), "brew_wait.unknown")
                }
                else -> Unit
            }
            refreshSafetyNotification()
        }
        return null
    }
    fun cancelBrewPreparation(analyticsEntry: String = "extraction"): String? {
        analyticsPreheatCancelEntry = analyticsEntry
        replacePendingPreheatFollowUp(null)
        autoPreheatResource = null
        return cancelBrewPreparationMessage()?.render { id, args -> getString(id, *args) }
    }

    private fun cancelBrewPreparationMessage(): ResourceMessage? = cancelBrewPreparationMessage(null)

    private fun cancelBrewPreparationMessage(automaticPermit: (() -> Boolean)?): ResourceMessage? {
        if (mock != null) {
            if (!brewPreparation.active) return ResourceMessage(R.string.service_shot_cancel_mock_none)
            val now = elapsedNow()
            val result = mock.cancelPreheatMessage(now)
            if (result != null) return result
            val token = brewPreparation.beginCancel() ?: return ResourceMessage(R.string.service_shot_cancel_mock_pending)
            val cancelledTargetC = brewPreparation.targetC
            val followUpBeforeConsume = pendingPreheatFollowUp
            brewPreparation.cancelled(token, OperationResult.Success())
            brewPreparation.consumed()
            autoPreheatInitialTemperature = null
            autoPreheatIntent?.invalidate()
            autoPreheatIntent = null
            refreshMock(mock, now)
            event(ResourceMessage(R.string.service_shot_cancel_mock_done), "mock.brew_wait_cancelled")
            if (followUpBeforeConsume == null) {
                analyticsOrNull?.trackPreheatAction(
                    action = "cancel",
                    entry = if (automaticPermit != null) "auto_leave" else analyticsPreheatCancelEntry,
                    targetTempC = cancelledTargetC,
                )
            }
            val followUp = takePendingPreheatFollowUp()
            if (followUp != null) {
                dispatchPreheatFollowUp(followUp)
            } else {
                syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
            }
            return null
        }
        if (manualShotActive) return ResourceMessage(R.string.service_shot_cancel_manual_block)
        val recovering = machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT
        if (!brewPreparation.active && !recovering) return ResourceMessage(R.string.service_shot_cancel_none)
        val current = hub ?: return ResourceMessage(R.string.service_shot_cancel_unavailable)
        if (!machineWriteRecovery.matchesDevice(current.coffeeAddress)) return ResourceMessage(R.string.service_shot_cancel_original_device)
        brewWaitCancelBlockMessage?.let { return it }
        if (!brewPreparation.active && recovering) {
            if (!brewPreparation.restoreUnknown()) return ResourceMessage(R.string.service_shot_cancel_restore_failed)
        }
        val coffeeAddress=current.coffeeAddress ?: return ResourceMessage(R.string.service_shot_cancel_original_device)
        val recoveryOwner=machineWriteRecovery.captureOwnership() ?: return ResourceMessage(R.string.service_shot_cancel_none)
        val token = brewPreparation.beginCancel() ?: return ResourceMessage(R.string.service_shot_cancel_pending)
        val passiveRequest=registerPassive(PassiveKind.PREHEAT,current,recoveryOwner,token)
        recoveryAfterBrewWaitIdleSerial = idleSampleSerial
        event(ResourceMessage(R.string.service_shot_cancel_queued), "brew_wait.cancel_requested")
        current.setBrewWait(0, {
            (automaticPermit?.invoke() != false) && BrewWriteDispatchPermit.allows(token,brewPreparation,0,
                BrewWriteDispatchPermit.Context(machineWriteRecovery,recoveryOwner,coffeeAddress,current.coffeeAddress,
                    hub === current,snapshot.coffeeState==DeviceState.READY,manualShotActive,shotRecovery.pending,
                    ShotGate.active(current.extraction.state),true)) && brewWaitCancelBlockMessage == null
        }) done@{ result ->
            if (!brewPreparation.cancelled(token, result)) return@done
            completePassive(PassiveKind.PREHEAT,passiveRequest,result)
            val cleared = brewPreparation.state == BrewPreparation.State.CANCEL_WRITTEN &&
                hub === current &&
                current.coffeeAddress?.equals(coffeeAddress, ignoreCase = true) == true &&
                machineWriteRecovery.clear(recoveryOwner)
            if (cleared) {
                val cancelledTargetC = brewPreparation.targetC
                val followUpBeforeConsume = pendingPreheatFollowUp
                brewPreparation.consumed()
                autoPreheatInitialTemperature = null
                autoPreheatIntent?.invalidate()
                autoPreheatIntent = null
                autoPreheatResource = if (automaticPermit != null) ResourceMessage(R.string.service_shot_cancel_done) else null
                event(ResourceMessage(R.string.service_shot_cancel_done), "brew_wait.cancelled")
                if (followUpBeforeConsume == null) {
                    analyticsOrNull?.trackPreheatAction(
                        action = "cancel",
                        entry = if (automaticPermit != null) "auto_leave" else analyticsPreheatCancelEntry,
                        targetTempC = cancelledTargetC,
                    )
                }
                val followUp = takePendingPreheatFollowUp()
                if (followUp != null) {
                    dispatchPreheatFollowUp(followUp)
                } else {
                    syncPreheatBackgroundGuard(preheatActive = isNormalPreheatActive)
                }
            } else {
                replacePendingPreheatFollowUp(null)
                if (automaticPermit != null) autoPreheatResource = ResourceMessage(
                    if (brewPreparation.state == BrewPreparation.State.CANCEL_WRITTEN)
                        R.string.service_shot_cancel_written else R.string.service_shot_cancel_unknown)
                when (brewPreparation.state) {
                    BrewPreparation.State.CANCEL_WRITTEN -> event(ResourceMessage(R.string.service_shot_cancel_written), "brew_wait.cancel_written")
                    BrewPreparation.State.UNKNOWN -> {
                        recoveryAfterBrewWaitIdleSerial = maxOf(recoveryAfterBrewWaitIdleSerial, idleSampleSerial)
                        event(ResourceMessage(R.string.service_shot_cancel_unknown), "brew_wait.cancel_unknown")
                    }
                    else -> Unit
                }
                syncPreheatBackgroundGuard(preheatActive = false)
            }
            refreshSafetyNotification()
        }
        return null
    }
    /** Connection identity is read-only; a shortcut cannot migrate to a replacement session. */
    internal val shortcutDeviceIdentity: Any?
        get() {
            if (mock != null) return mockExtractionOwner ?: mock
            val current = hub ?: return null
            val address = current.coffeeAddress ?: return null
            return Triple(current, address, current.coffeeGeneration)
        }

    fun startShot(profileId: String, expectedScaleMode: Boolean? = null, slot: Int = 7,
        startPermit: (() -> Boolean)? = null,
        triggerSource: String = "screen_button"): String? {
        interruptUpdateInstallation()
        analyticsPendingTriggerSource = triggerSource
        dispatchingCurveId = profileId
        return try { startShotChecked(profileId, expectedScaleMode, slot, startPermit) }
        finally { dispatchingCurveId = null }
    }
    private fun startShotChecked(profileId: String, expectedScaleMode: Boolean?, slot: Int,
                                 startPermit: (() -> Boolean)?): String? {
        fun callerPermits() = startPermit == null || runCatching { startPermit() }.getOrDefault(false)
        if (!callerPermits()) return getString(R.string.shortcut_start_cancelled)
        val app = if(fixtureShotEffects==null) application as MobileApplication else null
        val preparation = fixtureShotEffects?.beans ?: requireNotNull(app).beanPreparationResult
            .getOrElse { return getString(R.string.dose_start_unavailable) }
        if (preparation.current()?.let { it.shotId != null && !it.associated } == true)
            return getString(R.string.dose_start_unavailable)
        preparation.current()?.takeIf { it.shotId == null }?.let { dose ->
            if (!dose.deductOnBrew && dose.attempted && !dose.confirmed) return getString(R.string.dose_start_unavailable)
            if (dose.isLegacyPreDeducted && runCatching {
                    preparation.verifyConfirmed(fixtureShotEffects?.inventory ?: requireNotNull(app).beanInventoryResult.getOrThrow())
                }.isFailure)
                return getString(R.string.dose_start_unavailable)
        }
        if (mock != null) {
            if (mock.isSleeping) return getString(R.string.service_shot_mock_sleeping)
            val profile = selectedCurve(profileId, slot) ?: return getString(R.string.start_block_curve_missing)
            val mockLibItem = controlledCurveLibrary().find(profile.id)
            if (mockLibItem?.customDocument?.advancedProfile?.requiresScale == true && !mock.scaleConnected) {
                return getString(R.string.advanced_scale_required_block)
            }
            if (profile.scaleMode != expectedScaleMode) return getString(R.string.service_shot_mock_scale_changed)
            if (ShotGate.active(shotState)) return getString(R.string.service_shot_mock_running)
            customCurveFirmwareBlock(profile)?.let { return it }
            studioStartBlock(profile)?.let { return it }
            val now = elapsedNow()
            advancedScaleDisconnectAlert = false
            hotSwitchController = null
            hotSwitchStopReason = null
            if (sequenceController?.active != true) {
                sequenceController = null
                mock.endSequenceMode()
            }
            if (brewPreparation.active) {
                mock.cancelPreheat(now)
                brewPreparation.consumed()
            }
            if (!callerPermits()) return getString(R.string.shortcut_start_cancelled)
            val shotId = beginPreparedShot(profile.id, slot, preparation) ?: return getString(R.string.dose_start_unavailable)
            val sequence = mockLibItem?.sequenceDocument
            val advancedDoc = mockLibItem?.customDocument?.takeIf { it.isAdvancedMode }
            val targetOverride = perShotTargetWeight(profile.id)
            val scenarioOwner = mockExtractionOwner
            if (scenarioOwner == null) {
                if (sequence != null) {
                    val runs = sequence.buildRuns()
                    sequenceController = SequenceExecutionController(
                        document = sequence,
                        runs = runs,
                        shotId = shotId,
                        scaleMode = profile.scaleMode == true,
                        totalTargetHundredthsGram = profile.targetHundredthsGram,
                        startedAtMs = now,
                    )
                    mock.startSequencePour(now, runs.first().parameters, firstPour = true)
                } else {
                    if (advancedDoc?.advancedProfile != null) {
                        hotSwitchController = HotSwitchExecutionController(
                            document = advancedDoc,
                            profile = advancedDoc.advancedProfile,
                            shotId = shotId,
                            scaleMode = profile.scaleMode == true,
                            targetOverrideHundredthsGram = targetOverride,
                            startedAtMs = now,
                        )
                        setPerShotTargetWeight(profile.id, null)
                    }
                    mock.start(now, slot, profile.parameters)
                }
            }
            else if (!mockExtractionScenario.start(scenarioOwner, profile.parameters,
                    profile.targetHundredthsGram, profile.compensationHundredthsGram) {
                    callerPermits() && selectedCurve(profileId, slot) == profile && snapshot.coffeeState == DeviceState.READY &&
                        customCurveFirmwareBlock(profile) == null &&
                        mockExtractionOwner === scenarioOwner
                }) {
                rejectPreparedShot(shotId, preparation)
                return getString(R.string.ble_start_conditions_changed)
            }
            associateStartedShot()
            clearAutoPreheatOnShotStart()
            activeShotTargetHundredthsGram = profile.targetHundredthsGram
            val mockAdvancedRequiresScale = advancedDoc?.advancedProfile?.requiresScale == true
            if (scenarioOwner == null && mock.scaleConnected && ((activeShotTargetHundredthsGram ?: 0) > 0 || mockAdvancedRequiresScale)) {
                mockScaleShotSerial++
                mockScaleProof = ExtractionScaleReadout.Proof(mockScaleShotSerial, baselineHundredthsGram = 0, confirmedAtMs = now)
            } else {
                mockScaleProof = null
            }
            series.begin(shotId, elapsedNow(), profile.id, brewCompensationTenthsC = trustedBrewCompensationTenthsC)
            terminalWeightTracker.reset()
            extractionScaleReadout.begin(
                id = shotId,
                targetHundredthsGram = activeShotTargetHundredthsGram,
                appOwner = scaleReadoutOwner(),
                requireBaseline = mockAdvancedRequiresScale,
            )
            val libraryItem = controlledCurveLibrary().find(profile.id)
            activeShotRecipe = ShotRecipeSnapshot.capture(shotId, profile,
                libraryItem?.customDocument, libraryItem?.sequenceDocument)
            beginBrewFeedback(shotId, if (slot == 7) 8 else slot, profile.parameters.preinfusionSeconds)
            if (scenarioOwner == null) event(ResourceMessage(R.string.service_shot_mock_started, profile.name), "mock.shot_started")
            else event(ResourceMessage(R.string.service_shot_requested, profile.name), "mock.synthetic_shot_requested")
            if (brewAnalyticsTracker.onBrewStarted(
                    shotId = shotId,
                    stepCount = resolveAnalyticsStepCount(profile, libraryItem),
                    isPassive = false,
                    targetHundredthsGram = profile.targetHundredthsGram,
                )
            ) {
                val uiMode = app?.appearancePreferences?.current?.interfaceStyle?.key ?: "studio"
                val hasBean = preparation.current()?.shotId == shotId
                val hasScale = scaleWeightControlActive || snapshot.scaleState == DeviceState.READY
                val stopStrategy = when {
                    profile.targetHundredthsGram > 0 && profile.scaleMode == true -> "by_weight"
                    profile.maximumWaterMl > 0 -> "by_water"
                    else -> "manual"
                }
                analyticsOrNull?.trackBrewStarted(
                    triggerSource = analyticsPendingTriggerSource,
                    uiMode = uiMode,
                    recipeType = resolveAnalyticsRecipeType(profile.id, slot),
                    hasBean = hasBean,
                    hasScale = hasScale,
                    stopStrategy = stopStrategy,
                )
            }
            return null
        }
        leverWriteBlock?.let { return it }
        if (manualShotActive) return getString(R.string.service_shot_manual_block)
        if (machineWriteRecovery.kind != MachineWriteRecoveryState.Kind.BREW_WAIT ||
            !machineWriteRecovery.matchesDevice(hub?.coffeeAddress) ||
            !brewPreparation.matches(profileId, selectedCurve(profileId, slot)?.temperatureC ?: -1))
            machineWriteSafetyMessage?.let { return it }
        if (shotRecovery.pending) return restartShotWarning
        val current = hub ?: return getString(R.string.service_unavailable)
        val profile = selectedCurve(profileId, slot)
        tareStartBlock(forTargetWeight = (profile?.targetHundredthsGram ?: 0) > 0)?.let { return it }
        if (cupResetBusy) return getString(R.string.service_shot_cups_start_block)
        if (scheduleBusy) return getString(R.string.service_shot_schedule_start_block)
        if (sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP))
            return getString(R.string.service_shot_sleep_start_block)
        if (blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK))
            return getString(R.string.service_shot_settings_start_block)
        val library = controlledCurveLibrary()
        if (profile != null && profile.scaleMode != expectedScaleMode) {
            event(ResourceMessage(R.string.service_shot_scale_connection_changed), "shot.rejected")
            return getString(R.string.service_shot_scale_connection_changed)
        }
        clearPendingIdleFreshStart()
        downlinkRecovery.dismissReconnectedNotice()
        val now = elapsedNow()
        val validated = profile?.let(library::validated) == true
        val blocked = shotGate.startBlockMessage(profile, snapshot.coffeeState, snapshot.coffee, snapshot.coffeeAt, snapshot.scaleState,
            snapshot.scaleObservation, now, current.extraction.state, validated = validated,
            downlinkUnresponsive = coffeeDownlinkControlUnresponsive)
        if (blocked != null) {
            if (blocked.resourceId == R.string.start_block_idle_not_fresh &&
                canDeferStartAcrossReadbackGap(profile, now) &&
                shotGate.startBlockMessage(profile, snapshot.coffeeState, snapshot.coffee, now, snapshot.scaleState,
                    snapshot.scaleObservation, now, current.extraction.state, validated = validated,
                    downlinkUnresponsive = coffeeDownlinkControlUnresponsive) == null &&
                customCurveFirmwareBlock(requireNotNull(profile)) == null &&
                current.yieldSettingsReadbackForStart()) {
                pendingIdleFreshStart = PendingIdleFreshStart(
                    profileId = profileId,
                    expectedScaleMode = expectedScaleMode,
                    slot = slot,
                    startPermit = startPermit,
                    hub = current,
                    generation = current.coffeeGeneration,
                    deadlineMs = now + 3_500L,
                )
                logs.record("shot.start.deferred_readback_gap", mapOf(
                    "ownerId" to ownerId, "curveId" to profile.id,
                    "idleAgeMs" to (snapshot.coffeeAt?.let { now - it }?.toString() ?: "missing"),
                ))
                return null
            }
            event(ResourceMessage(R.string.service_shot_start_blocked, blocked), "shot.rejected")
            return blocked.render { id, args -> getString(id, *args) }
        }
        requireNotNull(profile)
        val realLibItem = controlledCurveLibrary().find(profile.id)
        if (realLibItem?.customDocument?.advancedProfile?.requiresScale == true && !scaleWeightControlActive) {
            return getString(R.string.advanced_scale_required_block)
        }
        customCurveFirmwareBlock(profile)?.let { return it }
        studioStartBlock(profile)?.let { return it }
        if (!current.yieldSettingsReadbackForStart()) return getString(R.string.ble_settings_sync_before_start)
        if (sequenceController?.active != true) sequenceController = null
        if (current.extraction.state == ExtractionState.ENDED_OBSERVED) {
            runCatching { history?.transition(ExtractionState.ENDED_OBSERVED, stopReason, null, timing = currentTimingEvidence()) }
                .onFailure { event(ResourceMessage(R.string.service_shot_history_failed), "shot.history_error") }
            finishSeries(true)
        }
        advancedScaleDisconnectAlert = false
        hotSwitchController = null
        hotSwitchStopReason = null
        logs.record("shot.start.attempt", mapOf("ownerId" to ownerId, "curveId" to profile.id,
            "targetHundredthsGram" to profile.targetHundredthsGram.toString(),
            "scaleMode" to (profile.scaleMode?.toString() ?: "captured"), "slot" to slot.toString()))
        val coffeeAddress=current.coffeeAddress ?: return getString(R.string.service_shot_identity_missing)
        clearQuietNonSafetyRecoveryIfIdle("shot_start")
        val shotId = beginPreparedShot(profile.id, slot, preparation) ?: return getString(R.string.dose_start_unavailable)
        val originalMachineIntent=MachineWriteRecoveryState.Record(machineWriteRecovery.kind,machineWriteRecovery.address)
        if (!shotRecovery.arm(coffeeAddress)) {
            rejectPreparedShot(shotId, preparation)
            return getString(R.string.service_shot_record_failed)
        }
        val shotOwner=requireNotNull(shotRecovery.captureOwnership())
        val machineOwner=machineWriteRecovery.captureOwnership()
        appRecoveryOwner=AppRecoveryOwner(current,coffeeAddress,shotOwner,machineOwner,current.coffeeGeneration)
        val realAdvancedRequiresScale = realLibItem?.customDocument?.advancedProfile?.requiresScale == true
        if (!current.extraction.start(
                parameters = profile.parameters,
                targetHundredthsGram = profile.targetHundredthsGram,
                compensationHundredthsGram = profile.compensationHundredthsGram,
                suppressAutomaticTare = false,
                allowThermalLeadStart = false,
                requirePreflightTareBaseline = realAdvancedRequiresScale,
            ) {
                val selected=selectedCurve(profileId,slot)
                val busy=cupResetBusy || scheduleBusy ||
                    sleepNow.state in setOf(SleepNowTracker.State.WRITING,SleepNowTracker.State.WAITING_ASLEEP) ||
                    blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING,SettingsWriteTracker.State.WAITING_READBACK)
                callerPermits() && shotRecovery.owns(shotOwner) && (machineOwner==null || machineWriteRecovery.owns(machineOwner)) &&
                holdsMachineWriter() && ShotDispatchPermit.allows(ShotDispatchPermit.Context(coffeeAddress,current.coffeeAddress,
                    hub === current,snapshot.coffeeState==DeviceState.READY,
                    selected==profile && library.validated(profile),manualShotActive,busy,
                    shotRecovery.pending,shotRecovery.address,originalMachineIntent,
                    MachineWriteRecoveryState.Record(machineWriteRecovery.kind,machineWriteRecovery.address))) &&
                    studioStartBlock(profile)==null && customCurveFirmwareBlock(profile)==null
            } ||
            current.extraction.state == ExtractionState.IDLE) {
            if (!shotRecovery.clear(shotOwner)) manualSafetyResource = R.string.machine_recovery_shot_restart
            else appRecoveryOwner=null
            rejectPreparedShot(shotId, preparation)
            event(ResourceMessage(R.string.ble_start_conditions_changed), "shot.rejected")
            return getString(R.string.ble_start_conditions_changed)
        }
        if (current.extraction.state == ExtractionState.STARTING) lastShotState = ExtractionState.STARTING
        associateStartedShot()
        clearAutoPreheatOnShotStart()
        activeShotTargetHundredthsGram = profile.targetHundredthsGram
        if (brewPreparation.active) brewPreparation.consumed()
        if (machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT)
            brewWaitShotStarted = true
        val libraryItem = realLibItem
        val sequence = libraryItem?.sequenceDocument
        val advancedDoc = libraryItem?.customDocument?.takeIf { it.isAdvancedMode }
        val targetOverride = perShotTargetWeight(profile.id)
        if (sequence != null) {
            sequenceController = SequenceExecutionController(
                document = sequence,
                runs = sequence.buildRuns(),
                shotId = shotId,
                scaleMode = profile.scaleMode == true,
                totalTargetHundredthsGram = profile.targetHundredthsGram,
                startedAtMs = elapsedNow(),
            )
        } else if (advancedDoc?.advancedProfile != null) {
            hotSwitchController = HotSwitchExecutionController(
                document = advancedDoc,
                profile = advancedDoc.advancedProfile,
                shotId = shotId,
                scaleMode = profile.scaleMode == true,
                targetOverrideHundredthsGram = targetOverride,
                startedAtMs = elapsedNow(),
                initiallyRunning = current.extraction.state == ExtractionState.RUNNING,
            )
            setPerShotTargetWeight(profile.id, null)
        }
        series.begin(shotId, elapsedNow(), profile.id, brewCompensationTenthsC = trustedBrewCompensationTenthsC)
        terminalWeightTracker.reset()
        extractionScaleReadout.begin(
            id = shotId,
            targetHundredthsGram = activeShotTargetHundredthsGram,
            appOwner = scaleReadoutOwner(current),
            requireBaseline = realAdvancedRequiresScale,
        )
        activeShotRecipe = ShotRecipeSnapshot.capture(shotId, profile,
            libraryItem?.customDocument, sequence)
        beginBrewFeedback(shotId, if (slot == 7) 8 else slot, profile.parameters.preinfusionSeconds)
        if (current.extraction.state == ExtractionState.OUTCOME_UNKNOWN) {
            finishBrewFeedback(false)
            event(ResourceMessage(R.string.service_shot_start_unknown), "shot.unknown")
            return getString(R.string.service_shot_start_unknown)
        }
        event(ResourceMessage(if (current.extraction.preparingScale) R.string.service_shot_waiting_tare
            else R.string.service_shot_requested, profile.name), "shot.requested")
        if (brewAnalyticsTracker.onBrewStarted(
                shotId = shotId,
                stepCount = resolveAnalyticsStepCount(profile, libraryItem),
                isPassive = false,
                targetHundredthsGram = profile.targetHundredthsGram,
            )
        ) {
            val uiMode = app?.appearancePreferences?.current?.interfaceStyle?.key ?: "studio"
            val hasBean = preparation.current()?.shotId == shotId
            val hasScale = scaleWeightControlActive ||
                (snapshot.scaleState == DeviceState.READY && hub?.scaleCapabilities?.weight == true)
            val stopStrategy = when {
                profile.targetHundredthsGram > 0 && profile.scaleMode == true -> "by_weight"
                profile.maximumWaterMl > 0 -> "by_water"
                else -> "manual"
            }
            analyticsOrNull?.trackBrewStarted(
                triggerSource = analyticsPendingTriggerSource,
                uiMode = uiMode,
                recipeType = resolveAnalyticsRecipeType(profile.id, slot),
                hasBean = hasBean,
                hasScale = hasScale,
                stopStrategy = stopStrategy,
            )
        }
        return null
    }
    /** Persist shot identity and consumed-dose ownership before any start dispatch. */
    private fun beginPreparedShot(curveId: String, slot: Int, preparation: BeanPreparation): String? {
        val id = runCatching { requireNotNull(history).begin(curveId, slot = slot) }
            .onFailure { event(ResourceMessage(R.string.service_shot_history_failed), "shot.history_error") }
            .getOrNull() ?: return null
        lastHistoryState = ExtractionState.STARTING
        val fixture = fixtureShotEffects
        val app = if (fixture == null) application as? MobileApplication else null
        return runCatching {
            if (fixture != null) {
                preparation.claim(id)
            } else {
                DefaultBeanShotBinder.claimForAppShot(
                    shotId = id,
                    preparation = preparation,
                    inventory = app?.beanInventoryResult?.getOrNull(),
                    metadata = app?.beanMetadataResult?.getOrNull(),
                    preference = app?.defaultBeanPreferences,
                    lastDoseMgForBean = { beanId -> app?.lastDoseMgForBean(beanId) },
                )
            }
            id
        }.onFailure {
            runCatching { history?.transition(ExtractionState.IDLE, null, null) }
            event(ResourceMessage(R.string.dose_start_unavailable), "bean.shot_claim_failed")
        }.getOrNull()
    }
    private fun rejectPreparedShot(shotId: String, preparation: BeanPreparation) {
        // Persist the definitive outcome so a failed dose release can be recovered on restart.
        runCatching { history?.transition(ExtractionState.IDLE, null, null) }
            .onFailure { event(ResourceMessage(R.string.service_shot_history_failed), "shot.history_error") }
        runCatching {
            preparation.releaseUnsentClaim(shotId)
            DefaultBeanShotBinder.cleanupReleasedDefaultDose(preparation)
        }
            .onFailure { event(ResourceMessage(R.string.dose_start_unavailable), "bean.shot_release_failed") }
    }

    private fun associateStartedShot() {
        // The durable claim survives a failed association and remains bound to this shot.
        runCatching {
            val fixture=fixtureShotEffects
            if(fixture!=null) fixture.reconcileBeans()
            else (application as MobileApplication).reconcileJournal()
        }.onFailure { event(ResourceMessage(R.string.dose_start_unavailable), "bean.journal_association_pending") }
    }
    internal val shotStartObservation get() = hub?.shotStartObservation
    internal val coffeeDeliveries get() = hub?.coffeeDeliveries.orEmpty()

    fun stopShot() {
        clearPendingIdleFreshStart()
        interruptUpdateInstallation()
        hotSwitchController?.stopOrAbort()
        hotSwitchStopReason = null
        val seq = sequenceController?.takeIf { it.active }
        if (seq != null) {
            val needsUnderlyingStop = seq.requestStop(io.openhoyi.session.StopReason.MANUAL.name)
            if (!needsUnderlyingStop) {
                if (mock != null) {
                    mock.endSequenceMode()
                    refreshMock(mock, elapsedNow())
                } else {
                    cancelSequenceInterPourPreheat(seq)
                }
                event(ResourceMessage(if (mock != null) R.string.service_shot_mock_stopped
                    else R.string.service_shot_stop_requested), "sequence.stopped_in_rest")
                return
            }
        }
        if (mock != null) {
            if (ShotGate.active(shotState) || mock.shotState == ExtractionState.RUNNING) {
                val scenarioOwner = mockExtractionOwner
                if (scenarioOwner == null) {
                    mock.stop()
                    mock.endSequenceMode()
                    // Ordinary Mock has no BLE idle callback. Publish its explicit stopped sample
                    // before watchShot can finalize the readout; synthetic inputs remain notification-only.
                    refreshMock(mock, elapsedNow())
                } else mockExtractionScenario.stop(scenarioOwner)
                if (scenarioOwner == null) event(ResourceMessage(R.string.service_shot_mock_stopped), "mock.shot_stopped")
                else event(ResourceMessage(R.string.service_shot_stop_requested), "mock.synthetic_stop_requested")
            }
            return
        }
        if (rightLeverAutoActive) {
            if (rightLeverAutoStopInFlight) return
            if (snapshot.coffeeState != DeviceState.READY) {
                event(ResourceMessage(R.string.service_shot_stop_unavailable), "lever_auto.stop_unavailable")
                return
            }
            if (rightLeverAuto.requestManualStop()) {
                ensurePassiveHistoryCommitted()
                dispatchRightLeverAutoStop(io.openhoyi.session.StopReason.MANUAL)
            }
            return
        }
        if (manualShotActive) { event(ResourceMessage(R.string.service_shot_manual_stop_block)); return }
        if (!ShotGate.active(shotState)) return
        if (shotState == ExtractionState.OUTCOME_UNKNOWN && snapshot.coffeeState != DeviceState.READY) {
            event(ResourceMessage(R.string.service_shot_stop_unavailable), "shot.stop_unavailable")
            return
        }
        downlinkRecovery.onManualStopRequested(hub?.coffeeGeneration ?: 0L, elapsedNow())
        StopRequestDelivery.request(
            { hub?.extraction?.manualStop() },
            { event(ResourceMessage(R.string.service_shot_stop_requested), "shot.manual_stop") })
    }

    private fun advanceHotSwitch(now: Long) {
        val hs = hotSwitchController?.takeIf { it.active } ?: return
        if (shotState != ExtractionState.RUNNING) return
        hs.onRunningStarted(now)
        val scaleReady = if (mock != null) mock.scaleConnected else scaleWeightControlActive
        when (val action = hs.evaluate(now, scaleReady)) {
            HotSwitchExecutionController.Action.None -> Unit
            is HotSwitchExecutionController.Action.HotSwitch -> {
                if (mock != null) {
                    mock.hotSwitch(now, action.parameters)
                    hs.onHotSwitchResult(action.nextStageIndex, OperationResult.Success(), now)
                    logs.record("hotswitch.mock.dispatched", mapOf(
                        "curveId" to hs.document.id,
                        "stage" to (action.nextStageIndex + 1).toString(),
                        "trigger" to action.trigger.name,
                        "maxWaterMl" to action.parameters.maximumWaterMl.toString(),
                    ))
                } else {
                    val current = hub ?: run {
                        hs.onHotSwitchResult(action.nextStageIndex, OperationResult.Failed("hub unavailable"), now)
                        return
                    }
                    val library = controlledCurveLibrary()
                    val dispatched = current.extraction.hotSwitch(
                        parameters = action.parameters,
                        beforeDispatch = {
                            hotSwitchController === hs && hs.active &&
                                hub === current && snapshot.coffeeState == DeviceState.READY &&
                                library.permitsCustomStart(hs.document.id, action.parameters)
                        },
                    ) { result ->
                        hs.onHotSwitchResult(action.nextStageIndex, result, elapsedNow())
                        logs.record("hotswitch.ble.result", mapOf(
                            "curveId" to hs.document.id,
                            "stage" to (action.nextStageIndex + 1).toString(),
                            "trigger" to action.trigger.name,
                            "outcome" to result.javaClass.simpleName,
                            "maxWaterMl" to action.parameters.maximumWaterMl.toString(),
                        ))
                    }
                    if (!dispatched) {
                        hs.onHotSwitchResult(action.nextStageIndex, OperationResult.Failed("hot-switch rejected"), now)
                    }
                }
            }
            is HotSwitchExecutionController.Action.Stop -> {
                if (action.trigger == HotSwitchExecutionController.TriggerReason.SCALE_DISCONNECTED) {
                    advancedScaleDisconnectAlert = true
                }
                dispatchHotSwitchStop(action.stopReason)
            }
        }
    }

    private fun dispatchHotSwitchStop(reason: io.openhoyi.session.StopReason) {
        hotSwitchStopReason = reason
        val msgRes = ExtractionStopReasonPresentation.labelRes(reason.name)
        if (mock != null) {
            mock.stop()
            refreshMock(mock, elapsedNow())
            event(ResourceMessage(msgRes), "hotswitch.mock_stopped", extra = mapOf("reason" to reason.name))
        } else {
            hub?.extraction?.stopWithReason(reason)
            event(ResourceMessage(msgRes), "hotswitch.stop_requested", extra = mapOf("reason" to reason.name))
        }
    }

    private fun advanceSequence(now: Long) {
        val seq = sequenceController?.takeIf { it.active } ?: return
        if (seq.scaleMode && seq.totalTargetHundredthsGram > 0) {
            // Only use tared/baseline-adjusted beverage weight — never raw untared server+dripper mass.
            val weight = extractionScaleValue(now).confirmedBeverageSample()
                ?: series.points.lastOrNull()?.takeIf { it.elapsedMs > 0 }?.beverageHundredthsGram
            if (seq.checkTotalWeightReached(weight)) {
                val needsStop = seq.requestStop(io.openhoyi.session.StopReason.TARGET_WEIGHT.name)
                if (needsStop) {
                    if (mock != null) {
                        mock.stop()
                        mock.endSequenceMode()
                        refreshMock(mock, now)
                    } else {
                        hub?.extraction?.manualStop()
                    }
                } else if (mock != null) {
                    mock.endSequenceMode()
                    refreshMock(mock, now)
                } else {
                    cancelSequenceInterPourPreheat(seq)
                }
                return
            }
        }
        val underlying = underlyingShotState
        if (seq.phase == SequenceExecutionController.Phase.POURING ||
            seq.phase == SequenceExecutionController.Phase.STOPPING) {
            val wasPouring = seq.phase == SequenceExecutionController.Phase.POURING
            val rejectedBeforeTransport = mock == null && hub?.extraction?.lastStartRejectedBeforeTransport == true
            val canRetryInRest = mock == null && canRetrySequenceSubPourInRest()
            seq.onUnderlyingState(
                underlying = underlying,
                nowMs = now,
                startRejectedBeforeTransport = rejectedBeforeTransport,
                canRetryInRest = canRetryInRest,
            )
            if (wasPouring && seq.phase == SequenceExecutionController.Phase.RESTING && underlying == ExtractionState.IDLE) {
                logs.record("sequence.sub_pour.async_rejected_rest", mapOf(
                    "ownerId" to ownerId,
                    "runIndex" to (seq.currentRunIndex + 1).toString(),
                ))
            }
            if (!seq.active) {
                if (mock != null) mock.endSequenceMode() else cancelSequenceInterPourPreheat(seq)
            }
        }
        if (seq.active) {
            val freshIdle = (snapshot.coffee as? IdleTelemetry)?.takeIf {
                mock != null || io.openhoyi.session.TelemetryFreshness.isFresh(snapshot.coffeeAt, now)
            }
            if (freshIdle != null) {
                seq.projectRestFrame(freshIdle, now)?.let { restFrame ->
                    if (seq.phase == SequenceExecutionController.Phase.POURING) {
                        seq.observeTelemetry(
                            correctedHundredthsC = currentCorrectedBrewTemperature(),
                            flowMlPerSec = 0.0,
                            isBrewing = false,
                            boilerSetpointC = snapshot.settings?.brewTemperatureC,
                            nowMs = now,
                        )
                    }
                    recordProjectedSequencePoint(restFrame, now)
                }
            }
        }
        if (seq.phase == SequenceExecutionController.Phase.RESTING) {
            val settings = snapshot.settings
            val studio = settings?.let { it.flags and 0x04 != 0 } == true
            val effectiveStudio = if (mock != null) false else studio
            val correctedTemp = currentCorrectedBrewTemperature()
            seq.observeRestTemperature(correctedTemp, now, boilerSetpointC = settings?.brewTemperatureC)
            if (effectiveStudio) {
                seq.pendingInterPourPreheatTarget(
                    studioMode = true,
                    boilerSetpointC = settings?.brewTemperatureC,
                    correctedHundredthsC = correctedTemp,
                    boilerHeatingEnabled = settings?.brewHeating,
                    firmwareInteger = settings?.firmwareInteger,
                    nowMs = now,
                )?.let { targetC ->
                    dispatchSequenceInterPourPreheat(seq, seq.currentRunIndex + 1, targetC, now)
                }
            }
            when (val action = seq.evaluateRestTick(
                nowMs = now,
                coffeeReady = snapshot.coffeeState == DeviceState.READY,
                studioMode = effectiveStudio,
                correctedHundredthsC = correctedTemp,
                boilerHeatingEnabled = settings?.brewHeating,
                firmwareInteger = settings?.firmwareInteger,
            )) {
                SequenceExecutionController.RestTickAction.KeepWaiting -> Unit
                is SequenceExecutionController.RestTickAction.AbortFailed -> {
                    cancelSequenceInterPourPreheat(seq)
                    mock?.endSequenceMode()
                }
                is SequenceExecutionController.RestTickAction.DispatchNextRun -> {
                    if (mock != null) {
                        mock.startSequencePour(now, action.effectiveParameters, firstPour = false)
                        seq.markNextRunDispatched(action.run.index, now)
                        refreshMock(mock, now)
                    } else {
                        dispatchRealSequenceSubPour(
                            seq,
                            action.run,
                            action.effectiveParameters,
                            action.allowThermalLeadStart,
                            now,
                        )
                    }
                }
            }
        }
    }

    /**
     * Issues an at-most-once temporary `0x11 brewWait(targetC)` during [SequenceExecutionController.Phase.RESTING]
     * in Studio Mode so the machine actively reheats/holds [targetC] without modifying its global boiler setpoint.
     */
    private fun dispatchSequenceInterPourPreheat(
        seq: SequenceExecutionController,
        nextRunIndex: Int,
        targetC: Int,
        now: Long,
    ) {
        if (targetC != 0 && targetC !in 75..105) return
        val current = hub ?: return
        val owner = appRecoveryOwner ?: return
        val coffeeAddress = current.coffeeAddress ?: return
        if (hub !== owner.hub || !coffeeAddress.equals(owner.address, ignoreCase = true)) return
        if (snapshot.coffeeState != DeviceState.READY || manualShotActive) return
        if (ShotGate.active(current.extraction.state)) return
        if (!holdsMachineWriter() || !shotRecovery.owns(owner.shot)) return
        if (cupResetBusy || scheduleBusy ||
            temperatureWrite.busy || brewPreparation.active) return
        if (blockingSettingWriteState in setOf(SettingsWriteTracker.State.WRITING, SettingsWriteTracker.State.WAITING_READBACK)) return
        if (sleepNow.state in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP)) return
        val idle = snapshot.coffee as? IdleTelemetry ?: return
        if (idle.sleepStateRaw != 0 || !TelemetryFreshness.isFresh(snapshot.coffeeAt, now) ||
            !io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)) return
        val settings = snapshot.settings ?: return
        if (!machineBrewSettingsAvailable || settings.flags and 0x04 == 0 || !settings.brewHeating) return
        if (settings.firmwareInteger == 0x114 && targetC > 96) return
        if (!seq.markInterPourPreheatRequesting(nextRunIndex, targetC, now)) return

        logs.record("sequence.inter_pour_preheat.request", mapOf(
            "ownerId" to ownerId,
            "runIndex" to nextRunIndex.toString(),
            "targetC" to targetC.toString(),
            "estCoreC" to (seq.estimatedCoreC?.let { "%.2f".format(it) } ?: "uninit"),
        ))
        current.setBrewWait(targetC, {
            sequenceController === seq &&
                seq.phase == SequenceExecutionController.Phase.RESTING &&
                seq.currentRunIndex == nextRunIndex - 1 &&
                seq.currentInterPourPreheatState == SequenceExecutionController.InterPourPreheatState.REQUESTING &&
                holdsMachineWriter() && shotRecovery.owns(owner.shot) &&
                hub === current && coffeeAddress.equals(current.coffeeAddress, ignoreCase = true) &&
                snapshot.coffeeState == DeviceState.READY && !manualShotActive &&
                !ShotGate.active(current.extraction.state)
        }) done@{ result ->
            when (result) {
                is OperationResult.Success -> {
                    if (seq.phase != SequenceExecutionController.Phase.RESTING) {
                        if (seq.consumeInterPourPreheatForCancel()) {
                            sendSequenceInterPourPreheatCancel(current, coffeeAddress)
                        }
                        return@done
                    }
                    seq.markInterPourPreheatResult(nextRunIndex, targetC, succeeded = true, unknown = false, nowMs = elapsedNow())
                    event(ResourceMessage(R.string.service_shot_preheat_written), "sequence.inter_pour_preheat.written",
                        display = false)
                }
                is OperationResult.Unknown -> {
                    seq.markInterPourPreheatResult(nextRunIndex, targetC, succeeded = false, unknown = true, nowMs = elapsedNow())
                    event(ResourceMessage(R.string.service_shot_preheat_unknown), "sequence.inter_pour_preheat.unknown")
                    refreshSafetyNotification()
                }
                is OperationResult.Failed, is OperationResult.Cancelled -> {
                    seq.markInterPourPreheatResult(nextRunIndex, targetC, succeeded = false, unknown = false, nowMs = elapsedNow())
                    event(ResourceMessage(R.string.service_shot_preheat_not_written), "sequence.inter_pour_preheat.failed",
                        display = false)
                }
            }
        }
    }

    private fun cancelSequenceInterPourPreheat(seq: SequenceExecutionController) {
        if (!seq.consumeInterPourPreheatForCancel()) return
        val current = hub ?: return
        val coffeeAddress = current.coffeeAddress ?: return
        sendSequenceInterPourPreheatCancel(current, coffeeAddress)
    }

    private fun sendSequenceInterPourPreheatCancel(current: NativeDeviceHub, coffeeAddress: String) {
        if (hub !== current || !coffeeAddress.equals(current.coffeeAddress, ignoreCase = true)) return
        if (snapshot.coffeeState != DeviceState.READY || manualShotActive) return
        if (ShotGate.active(current.extraction.state)) return
        logs.record("sequence.inter_pour_preheat.cancel_request", mapOf("ownerId" to ownerId))
        current.setBrewWait(0, {
            hub === current && coffeeAddress.equals(current.coffeeAddress, ignoreCase = true) &&
                snapshot.coffeeState == DeviceState.READY && !manualShotActive &&
                !ShotGate.active(current.extraction.state)
        }) done@{ result ->
            when (result) {
                is OperationResult.Success ->
                    event(ResourceMessage(R.string.service_shot_cancel_written), "sequence.inter_pour_preheat.cancelled",
                        display = false)
                is OperationResult.Unknown -> {
                    event(ResourceMessage(R.string.service_shot_cancel_unknown), "sequence.inter_pour_preheat.cancel_unknown")
                    refreshSafetyNotification()
                }
                is OperationResult.Failed, is OperationResult.Cancelled ->
                    logs.record("sequence.inter_pour_preheat.cancel_failed", mapOf("ownerId" to ownerId))
            }
        }
    }

    private fun canRetrySequenceSubPourInRest(): Boolean {
        if (snapshot.coffeeState != DeviceState.READY || manualShotActive) return false
        val idle = snapshot.coffee as? IdleTelemetry ?: return false
        if (idle.sleepStateRaw != 0 || !io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)) return false
        val settings = snapshot.settings ?: return false
        return settings.brewHeating
    }

    private fun dispatchRealSequenceSubPour(
        seq: SequenceExecutionController,
        run: CurveSequenceDocument.PlannedRun,
        parameters: io.openhoyi.protocol.StartParameters,
        allowThermalLeadStart: Boolean,
        now: Long,
    ) {
        val current = hub ?: run {
            seq.markDispatchFailed(SequenceExecutionController.REASON_CONNECTION_UNAVAILABLE, unknown = true)
            return
        }
        val owner = appRecoveryOwner
        val coffeeAddress = current.coffeeAddress
        if (owner == null || coffeeAddress == null || hub !== owner.hub ||
            !coffeeAddress.equals(owner.address, ignoreCase = true) ||
            snapshot.coffeeState != DeviceState.READY || manualShotActive) {
            seq.markDispatchFailed(SequenceExecutionController.REASON_DEVICE_STATE_CHANGED, unknown = true)
            return
        }
        if (!current.yieldSettingsReadbackForStart()) return // Try again on the next 100ms watch tick.
        val library = controlledCurveLibrary()
        val started = current.extraction.start(
            parameters,
            0,
            0,
            suppressAutomaticTare = true,
            allowThermalLeadStart = allowThermalLeadStart,
        ) {
            sequenceController === seq &&
                ((seq.phase == SequenceExecutionController.Phase.RESTING && seq.currentRunIndex == run.index - 1) ||
                    (seq.phase == SequenceExecutionController.Phase.POURING && seq.currentRunIndex == run.index)) &&
                shotRecovery.owns(owner.shot) && holdsMachineWriter() &&
                hub === current && snapshot.coffeeState == DeviceState.READY && !manualShotActive &&
                library.permitsCustomStart(seq.document.id, parameters) &&
                CustomCurveFirmwarePolicy.permits(parameters, coffeeFirmware)
        }
        if (current.extraction.state == ExtractionState.OUTCOME_UNKNOWN) {
            seq.markDispatchFailed(SequenceExecutionController.REASON_NEXT_RUN_UNKNOWN, unknown = true)
            return
        }
        if (!started || current.extraction.state == ExtractionState.IDLE) {
            val definitePreTransportReject = current.extraction.state in setOf(
                ExtractionState.IDLE,
                ExtractionState.ENDED_OBSERVED,
            ) && (!started || current.extraction.lastStartRejectedBeforeTransport)
            val canRetryInRest = definitePreTransportReject && canRetrySequenceSubPourInRest()
            if (seq.onSyncDispatchRejected(now, canRetryInRest = canRetryInRest)) {
                logs.record("sequence.sub_pour.sync_rejected_rest", mapOf(
                    "ownerId" to ownerId,
                    "runIndex" to run.index.toString(),
                    "started" to started.toString(),
                ))
                return
            }
            cancelSequenceInterPourPreheat(seq)
            return
        }
        seq.markNextRunDispatched(run.index, now)
    }

    private fun recordProjectedSequencePoint(frame: io.openhoyi.protocol.ExtractionTelemetry, atMs: Long) {
        val beverage = extractionScaleValue(atMs).confirmedBeverageSample()
        ScaleBusinessReading.recordMachine(series, frame, atMs, snapshot.scaleObservation, snapshot.scaleState, beverage, scaleConnectionEpoch)
        saveSeriesCheckpoint(atMs)
    }
    // Local projection only. Failures cannot escape into history, recovery or device callbacks.
    private fun beginBrewFeedback(shotId: String, slot: Int, preinfusionSeconds: Int?, appShot: Boolean = true) {
        finishBrewFeedback(false)
        feedbackAppShot = appShot
        if (preinfusionSeconds != null &&
            runCatching { brewFeedback.begin(shotId, slot, preinfusionSeconds) }.isSuccess)
            feedbackShotId = shotId
    }
    private fun observeBrewFeedback(frame: io.openhoyi.protocol.ExtractionTelemetry, atMs: Long) {
        val id = feedbackShotId ?: return
        if (runCatching { brewFeedback.observe(id, frame, atMs) }.isFailure) finishBrewFeedback(false)
    }
    private fun observeAppFeedbackEndCupCount(frame: HoyiMessage, receivedAtMs: Long, now: Long) {
        // The controller handles the idle telemetry before this callback; capture it before
        // the watcher publishes feedback, not from a later idle/settings snapshot.
        if (feedbackAppShot && shotState == ExtractionState.ENDED_OBSERVED &&
            snapshot.coffeeState == DeviceState.READY) {
            observeFeedbackEndCupCount(frame, receivedAtMs, now)
        }
    }

    private fun observeFeedbackEndCupCount(frame: HoyiMessage, receivedAtMs: Long, now: Long) {
        if (frame is IdleTelemetry)
            feedbackShotId?.let { brewFeedback.observeEndCupCount(it, frame.cupCount, receivedAtMs, now) }
    }

    private fun finishBrewFeedback(
        observedEnd: Boolean,
        historyId: String? = null,
        beanSettled: Boolean = false,
        finishedPoints: List<ShotPoint> = emptyList(),
        entry: ShotHistory.Entry? = null,
    ) {
        val id = feedbackShotId
        feedbackShotId = null
        if (!observedEnd) {
            if (fixtureShotEffects == null) (application as? MobileApplication)?.completionShotReview?.invalidate()
            brewFeedbackResult = null
            brewFeedbackHistoryId = null
            feedbackDelivery.clear()
        }
        val eligible = BrewFeedbackCompletion.allowed(
            observedEnd,
            snapshot.coffeeState,
            snapshot.alarmBits,
            if (feedbackAppShot) hub?.extraction?.stopReason else null,
        )
        if (id != null) {
            val weight = extractionScaleReadout.completionWeight(id)
            brewFeedbackResult = runCatching {
                brewFeedback.finish(id, eligible, weight, allowShortBeanSettled = beanSettled)
            }.getOrNull()
        }
        if (brewFeedbackResult == null && observedEnd && beanSettled && eligible && historyId != null) {
            val weight = extractionScaleReadout.completionWeight(historyId)
            val machineSeconds = entry?.observedMachineElapsedSeconds
                ?: ((entry?.observedSampleCoverageMs ?: 0L) / 1000L).toInt().coerceAtLeast(1)
            val finalWater = finishedPoints.lastOrNull()?.waterTenthsMl ?: 0
            val rate = (finalWater / 10.0) / maxOf(1, machineSeconds)
            val level = when {
                rate > 2.2 -> BrewFeedbackClips.Level.HIGH_FLOW
                rate <= 1.5 -> BrewFeedbackClips.Level.LOW_FLOW
                else -> BrewFeedbackClips.Level.BRAVO
            }
            val endCups = (snapshot.coffee as? IdleTelemetry)?.cupCount
            brewFeedbackResult = BrewFeedbackResult(
                shotId = historyId,
                machineSeconds = machineSeconds,
                preinfusionSeconds = 0,
                earlyWaterTenthsMl = 0,
                finalWaterTenthsMl = finalWater,
                flowHeuristic = if (rate.isFinite()) rate else 1.8,
                level = level,
                completionWeight = weight,
                endCupCount = endCups,
            )
        }
        if (id != null || (observedEnd && beanSettled && brewFeedbackResult != null)) {
            brewFeedbackHistoryId = if (brewFeedbackResult != null) historyId else null
            runCatching {
                feedbackDelivery.publish(
                    brewFeedbackResult,
                    fixtureShotEffects == null && (application as MobileApplication).feedbackPreferences.enabled,
                )
            }.onFailure { feedbackDelivery.clear() }
        }
    }
    internal fun claimBrewFeedback(): BrewFeedbackResult? = feedbackDelivery.claim(
        (application as MobileApplication).feedbackPreferences.enabled)
    internal fun discardBrewFeedback() {
        brewFeedbackHistoryId = null
        feedbackDelivery.clear()
    }
    private fun currentTimingEvidence() = series.timingEvidence(appElapsedOutcomeWasUnknown)

    private fun settleFinishedShotBeans(
        app: MobileApplication,
        shotId: String,
        completedCup: Boolean,
        entry: ShotHistory.Entry?,
        points: List<ShotPoint>,
        completionWeight: ExtractionScaleReadout.CompletionWeight?,
    ): BeanPreparation.SettlementReport? = runCatching {
        val preparation = app.beanPreparationResult.getOrNull() ?: return@runCatching null
        val current = preparation.current() ?: return@runCatching null
        if (current.shotId != shotId || current.associated) return@runCatching null
        val wasPassiveClaimed = preparation.isPassiveClaimed(shotId)
        val wasAutoDefault = DefaultBeanResolver.isAutoDefaultEventId(current.eventId)
        if (!completedCup && current.deductOnBrew) {
            preparation.releaseClaim(shotId)
            return@runCatching BeanPreparation.SettlementReport(
                outcome = BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION,
                shotId = shotId,
                beanName = current.beanName,
                amountMg = current.amountMg,
                classifierReason = RealExtractionClassifier.Reason.NOT_ENDED,
            )
        }
        val journal = app.reconcileJournal(recoverBeans = false).getOrNull() ?: return@runCatching null
        val report = app.settlePendingBeans(
            journal = journal,
            liveEntry = entry,
            livePoints = points,
            completionWeight = completionWeight,
            recentHistory = history,
        )
        when (report.outcome) {
            BeanPreparation.SettlementOutcome.SETTLED_DEDUCTED -> {
                logs.record(
                    "bean.shot_deducted",
                    mapOf("shotId" to shotId, "amountMg" to (report.amountMg?.toString() ?: "")),
                )
            }
            BeanPreparation.SettlementOutcome.SETTLED_INSUFFICIENT_STOCK -> {
                logs.record(
                    "bean.shot_deduct_insufficient",
                    mapOf("shotId" to shotId, "amountMg" to (report.amountMg?.toString() ?: "")),
                )
                val name = report.beanName ?: current.beanName
                event(ResourceMessage(R.string.dose_settled_insufficient_event, name), "bean.shot_deduct_insufficient")
            }
            BeanPreparation.SettlementOutcome.RELEASED_NON_EXTRACTION -> {
                logs.record(
                    "bean.shot_not_deducted",
                    mapOf("shotId" to shotId, "reason" to (report.classifierReason?.name ?: "UNKNOWN")),
                )
                val silentFlush = wasAutoDefault || wasPassiveClaimed
                if (!silentFlush && completedCup && report.classifierReason in setOf(
                        RealExtractionClassifier.Reason.TOO_SHORT,
                        RealExtractionClassifier.Reason.LOW_BEVERAGE_WEIGHT,
                        RealExtractionClassifier.Reason.LOW_PRESSURE_RINSE,
                        RealExtractionClassifier.Reason.SUSPECTED_BACKFLUSH,
                        RealExtractionClassifier.Reason.SHORT_MANUAL_RINSE,
                    )
                ) {
                    event(ResourceMessage(R.string.dose_non_extraction_not_deducted_event), "bean.shot_not_deducted")
                }
            }
            else -> Unit
        }
        report
    }.getOrNull()

    private fun finishSeries(observedEnd: Boolean, countsAsCup: Boolean = true, passiveConfirmed: Boolean = false) {
        val completedCup = observedEnd && countsAsCup
        terminalWeightTracker.reset()
        if (completedCup) observeScaleReadoutProof()
        extractionScaleReadout.finish(observedEnd)
        val finished = series.finish(observedEnd, appOutcomeWasUnknown = appElapsedOutcomeWasUnknown)
        val app = if (fixtureShotEffects == null) application as MobileApplication else null
        val historyEntries = history?.entries
        val entry = finished?.first?.let { id -> historyEntries?.firstOrNull { it.id == id } }
        val completionWeight = finished?.first?.let { extractionScaleReadout.completionWeight(it) }
        val settlement = if (app != null && finished != null) {
            settleFinishedShotBeans(app, finished.first, completedCup, entry, finished.second, completionWeight)
        } else null
        if (app != null && finished != null) {
            runCatching {
                val evidence = entry?.let { app.buildShotEvidence(it, finished.second, completionWeight) }
                DefaultBeanShotBinder.onShotFinished(
                    completedCup = completedCup,
                    evidence = evidence,
                    passiveConfirmed = passiveConfirmed,
                    settlement = settlement,
                    preparation = app.beanPreparationResult.getOrNull(),
                    inventory = app.beanInventoryResult.getOrNull(),
                    metadata = app.beanMetadataResult.getOrNull(),
                    preference = app.defaultBeanPreferences,
                )
            }
        }
        if (settlement != null) lastBeanSettlementReport = settlement
        finishBrewFeedback(
            observedEnd = completedCup,
            historyId = if (completedCup) finished?.first else null,
            beanSettled = settlement?.settled == true,
            finishedPoints = finished?.second.orEmpty(),
            entry = entry,
        )
        if (finished == null) return
        val finishedShotId = finished.first
        val rawStop = entry?.reason ?: stopReason
        val isPreflightOnlyAbort = !observedEnd &&
            entry?.observedRunning != true &&
            (rawStop == io.openhoyi.session.StopReason.TARE_UNCONFIRMED.name ||
                rawStop == io.openhoyi.session.StopReason.START_CONDITIONS_CHANGED.name)
        if (isPreflightOnlyAbort) {
            brewAnalyticsTracker.cancelActive(finishedShotId)
        } else {
            val durSec = entry?.observedMachineElapsedSeconds?.toDouble()
                ?: ((entry?.observedSampleCoverageMs ?: entry?.elapsedMs)?.div(1000.0))
                ?: (observedSampleCoverage(finished.second)?.div(1000.0))
                ?: 0.0
            val finalG = completionWeight?.hundredthsGram ?: entry?.weightHundredthsGram
            emitAnalyticsBrewFinished(
                shotId = finishedShotId,
                durationSec = durSec,
                entryReason = entry?.reason,
                appFallbackStopReason = stopReason,
                aborted = !observedEnd,
                finalWeightHundredthsGram = finalG,
            )
        }
        fixtureShotEffects?.let { if(completedCup)it.recordSamples(finished.first,finished.second.size);return }
        requireNotNull(app)
        val retainedIds = historyEntries?.map(ShotHistory.Entry::id)?.toSet()
        retainedIds?.let(app::updateShotReviewRetention)
        if (completedCup && finished.second.isNotEmpty() && entry != null) {
            val eligible = ShotReviewWire.eligible(entry, passiveConfirmed, appElapsedOutcomeWasUnknown)
            val reviewConfig = if (eligible) app.shotReviewConfig() else null
            val capture = if (eligible) brewFeedbackResult?.let {
                app.completionShotReview.begin(it, entry.id)
            } else null
            val stageMarkers = hotSwitchController?.takeIf { it.shotId == finished.first }
                ?.buildPersistedStageMarkers(finished.second)
                .orEmpty()
            app.samples.save(
                id = finished.first,
                points = finished.second,
                stageMarkers = stageMarkers,
                onPersisted = if (capture == null && reviewConfig == null) null else { points ->
                    if (capture != null) app.completionShotReview.persisted(capture, hasSamples = points.isNotEmpty())
                    if (reviewConfig != null) app.shotReviews.afterPersisted(entry, points, reviewConfig)
                },
            )
        }
        history?.retainedSampleIds()?.let(app.samples::prune)
    }
    private fun recordMachinePoint(frame: io.openhoyi.protocol.ExtractionTelemetry, atMs: Long) {
        // The controller handles the frame before this callback. Freeze before accepting
        // a first post-UNKNOWN time, even if poll-based history never saw that state.
        series.observeAppTimingUncertainty(appElapsedOutcomeWasUnknown)
        val seq = sequenceController?.takeIf { it.active }
        if (seq != null) {
            val compTenths = trustedBrewCompensationTenthsC ?: series.brewCompensationTenthsC
            val correctedHundredths = compTenths?.let { BrewPreparation.correctedTemperature(frame.brewTemperatureHundredthsC, it) }
            val isBrewing = (seq.phase == SequenceExecutionController.Phase.POURING ||
                seq.phase == SequenceExecutionController.Phase.STOPPING) && frame.valveOpen && !frame.brewWait
            seq.observeTelemetry(
                correctedHundredthsC = correctedHundredths,
                flowMlPerSec = if (isBrewing) frame.flowTenthsMlPerSecond / 10.0 else 0.0,
                isBrewing = isBrewing,
                boilerSetpointC = snapshot.settings?.brewTemperatureC,
                nowMs = atMs,
            )
        }
        val hs = hotSwitchController?.takeIf { it.active }
        if (hs != null && shotState == ExtractionState.RUNNING) {
            hs.onRunningStarted(atMs)
        }
        val effectiveFrame = when {
            seq != null -> seq.projectExtractionFrame(frame, atMs)
            hs != null -> hs.projectExtractionFrame(frame, atMs)
            else -> frame
        }
        if (fixtureShotEffects == null && hs != null && hs.active) {
            val wtAddr = if (mock != null) mockNearbyCoffee else hub?.coffeeAddress ?: recentReadyCoffeeAddress
            val wtGen = if (mock != null) 1L else hub?.coffeeGeneration ?: 0L
            if (wtAddr != null) {
                waterTankMeter.observeHotSwitchStitchedWater(
                    address = wtAddr,
                    generation = wtGen,
                    stitchedWaterTenthsMl = hs.lastStitchedWaterTenths,
                    brewWait = frame.brewWait,
                    nowElapsedMs = atMs,
                )
            }
        }
        if (hs != null && effectiveFrame != frame) {
            snapshot = snapshot.copy(coffee = effectiveFrame)
        }
        if (CurveUseEvidence.matches(effectiveFrame)) runCatching {
            val observedId = history?.observeRunning()
            val recipe = activeShotRecipe?.takeIf { it.traceId == observedId }
            val fingerprint = recipe?.draftFingerprint
            if (fixtureShotEffects==null && recipe != null && fingerprint != null)
                (application as MobileApplication).curveUsageResult.getOrThrow()
                    .attachFingerprint(recipe.traceId, fingerprint)
        }
            .onFailure { event(ResourceMessage(R.string.service_shot_history_failed), "curve.usage_observation_failed") }
        observeBrewFeedback(effectiveFrame, atMs)
        // Reuse confirmed per-shot proof when present; ShotSeries separately labels a fresh
        // fallback baseline as estimated. Neither path changes tare/start commands.
        val beverage = extractionScaleValue(atMs).confirmedBeverageSample()
        ScaleBusinessReading.recordMachine(series, effectiveFrame, atMs, snapshot.scaleObservation, snapshot.scaleState, beverage, scaleConnectionEpoch)
        saveSeriesCheckpoint(atMs)
    }
    private fun saveSeriesCheckpoint(atElapsedMs: Long = elapsedNow(), force: Boolean = false) {
        series.checkpoint(atElapsedMs, force)?.let { (id, points) ->
            runCatching {
                val stageMarkers = hotSwitchController?.takeIf { it.shotId == id }
                    ?.buildPersistedStageMarkers(points)
                    .orEmpty()
                fixtureShotEffects?.recordSamples(id,points.size)
                    ?: (application as MobileApplication).samples.save(id, points, stageMarkers = stageMarkers)
            }
                .onFailure { event(ResourceMessage(R.string.service_event_sample_save_failed), "shot.samples_error") }
        }
    }
    private fun resolvedMessage(resource: ResourceMessage): SnapshotMessage =
        SnapshotMessage.resource(resource) { id, args -> getString(id, *args) }
    private fun event(resource: ResourceMessage, kind: String = "mobile.event", display: Boolean = true, extra: Map<String, String> = emptyMap()) =
        recordMessage(resolvedMessage(resource), kind, display, extra)
    private fun event(message: String, kind: String = "mobile.event") =
        recordMessage(SnapshotMessage.raw(message), kind)
    private fun recordMessage(message: SnapshotMessage, kind: String, display: Boolean = true, extra: Map<String, String> = emptyMap()) {
        (application as? MobileApplication)?.let { app -> runCatching { app.releaseUpdates.interruptionStateChanged() } }
        if(display)snapshot = snapshot.copy(message = message)
        logs.record(kind, extra + mapOf("message" to message.initialText, "ownerId" to ownerId))
        Log.i(TAG, message.initialText)
    }
    private var syncKeepaliveForeground = false

    private fun promoteToSyncKeepaliveForeground() {
        val app = application as MobileApplication
        if (!app.beanShelfSync.state.enabled && !app.openMcp.state.enabled) return
        val port = when {
            app.beanShelfSync.state.enabled -> app.beanShelfSync.state.boundPort.takeIf { it > 0 }
                ?: beanShelfSyncDefaultPort(packageName, BuildConfig.MOCK_MODE)
            else -> app.openMcp.state.boundPort.takeIf { it > 0 }
                ?: openMcpDefaultPort(packageName, BuildConfig.MOCK_MODE)
        }
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            notificationDisplay.createSyncChannel(manager, SYNC_CHANNEL)
            val note = notificationDisplay.syncKeepalive(port, SYNC_CHANNEL)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(1, note)
            }
            syncKeepaliveForeground = true
        }.onFailure { error ->
            Log.w(TAG, "sync keepalive foreground failed: ${error.javaClass.simpleName}")
        }
    }

    private fun connectionNotification(warning: String?): Notification = notificationDisplay.connection(warning, CHANNEL)
    private fun createNotificationChannels(manager: NotificationManager) {
        notificationDisplay.createChannels(manager, CHANNEL, SAFETY_CHANNEL)
        notificationDisplay.createPreheatChannel(manager, PREHEAT_CHANNEL)
    }

    private fun syncPreheatBackgroundGuard(preheatActive: Boolean) {
        applyPreheatBackgroundDecision(
            preheatBackgroundGuard.onPreheatStateChanged(appVisibility.visible, preheatActive, elapsedNow()),
        )
    }

    private fun onPreheatBackgroundGraceExpired() {
        val decision = preheatBackgroundGuard.onGraceTimerFired(appVisibility.visible, isNormalPreheatActive, elapsedNow())
        applyPreheatBackgroundDecision(decision)
    }

    private fun applyPreheatBackgroundDecision(decision: StudioPreheatBackgroundGuard.Decision) {
        if (decision.cancelGraceTimer) {
            handler.removeCallbacks(preheatBackgroundGraceTask)
        }
        decision.scheduleGraceMs?.let { delayMs ->
            handler.removeCallbacks(preheatBackgroundGraceTask)
            handler.postDelayed(preheatBackgroundGraceTask, delayMs)
        }
        if (decision.triggerGraceTimeoutStop) {
            replacePendingPreheatFollowUp(null)
            val blocked = cancelBrewPreparationMessage()
            if (blocked != null && brewPreparation.active) {
                brewPreparation.disconnected()
                refreshSafetyNotification()
            }
            if (!appVisibility.visible && !ShotGate.active(shotState) && !manualShotActive) {
                hub?.background(keepCoffeeRecovery = false)
            }
        }
        preheatBackgroundNotificationState = decision.notificationState
        updatePreheatProgressNotification(displayOnly = false)
    }

    private fun updatePreheatProgressNotification(displayOnly: Boolean) {
        val state = preheatBackgroundNotificationState
        val targetC = effectivePreheatTargetC
        val hasActiveContent = targetC != null && isNormalPreheatActive
        when (
            StudioPreheatNotificationGate.decide(
                running = running,
                mockMode = mock != null,
                state = state,
                currentlyPosted = preheatNotificationPosted,
                hasActiveContent = hasActiveContent,
            )
        ) {
            StudioPreheatNotificationGate.Action.NONE -> {
                if (state == StudioPreheatBackgroundGuard.NotificationState.NONE || !running) {
                    lastPreheatNotificationBody = null
                }
                return
            }
            StudioPreheatNotificationGate.Action.CANCEL -> {
                cancelPreheatNotification()
                return
            }
            StudioPreheatNotificationGate.Action.POST -> Unit
        }
        val corrected = displayCorrectedBrewTemperature() ?: currentCorrectedBrewTemperature()
        val tempText = corrected?.let { String.format(java.util.Locale.ROOT, "%.1f", it / 100.0) } ?: "—"
        val (title, body, ongoing, showCancel) = when (state) {
            StudioPreheatBackgroundGuard.NotificationState.ACTIVE_PROGRESS -> {
                val activeTargetC = requireNotNull(targetC)
                val isReady = corrected != null && BrewPreparation.isAtTarget(corrected, activeTargetC) ||
                    (brewPreparation.state == BrewPreparation.State.READY && corrected == null)
                val isCooling = corrected != null && corrected > activeTargetC * 100 + 100
                when {
                    isReady -> Quad(
                        getString(R.string.preheat_notification_ready_title),
                        getString(R.string.preheat_notification_ready_body, corrected?.let { tempText } ?: String.format(java.util.Locale.ROOT, "%.1f", activeTargetC.toDouble())),
                        true,
                        true,
                    )
                    isCooling -> Quad(
                        getString(R.string.preheat_notification_title),
                        getString(R.string.preheat_notification_cooling_body, activeTargetC, tempText),
                        true,
                        true,
                    )
                    else -> Quad(
                        getString(R.string.preheat_notification_title),
                        getString(R.string.preheat_notification_heating_body, activeTargetC, tempText),
                        true,
                        true,
                    )
                }
            }
            StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_GRACE -> Quad(
                getString(R.string.preheat_notification_stopped_title),
                getString(R.string.preheat_notification_stopped_grace_body),
                false,
                false,
            )
            StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_WATCHDOG -> Quad(
                getString(R.string.preheat_notification_stopped_title),
                getString(R.string.preheat_notification_stopped_timeout_body),
                false,
                false,
            )
            StudioPreheatBackgroundGuard.NotificationState.NONE -> return
        }
        val signature = "$state|$title|$body|$ongoing"
        if (displayOnly && signature == lastPreheatNotificationBody) return
        runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return@runCatching
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return@runCatching
            }
            if (!manager.areNotificationsEnabled()) return@runCatching
            notificationDisplay.createPreheatChannel(manager, PREHEAT_CHANNEL)
            manager.notify(
                PREHEAT_NOTIFICATION,
                notificationDisplay.preheatProgress(title, body, PREHEAT_CHANNEL, ongoing, showCancel),
            )
            preheatNotificationPosted = true
            lastPreheatNotificationBody = signature
        }.onFailure { error ->
            Log.w(TAG, "preheat notification display failed: ${error.javaClass.simpleName}")
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun cancelPreheatNotification() {
        lastPreheatNotificationBody = null
        if (!StudioPreheatNotificationGate.shouldCancel(preheatNotificationPosted)) return
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(PREHEAT_NOTIFICATION) }
            .onSuccess { preheatNotificationPosted = false }
            .onFailure { Log.w(TAG, "preheat notification cancel failed: ${it.javaClass.simpleName}") }
    }
    /** Called on the main thread after the Service's language context has been updated.
     * Only notification display is refreshed; no event, command or recovery action is replayed. */
    fun refreshNotificationDisplay() {
        if (!running || mock != null) return
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { createNotificationChannels(manager) }
                .onFailure { Log.w(TAG, "notification channel display failed: ${it.javaClass.simpleName}") }
            refreshSafetyNotification(displayOnly = true)
            if (preheatBackgroundNotificationState != StudioPreheatBackgroundGuard.NotificationState.NONE) {
                updatePreheatProgressNotification(displayOnly = false)
            }
        }.onFailure { Log.w(TAG, "notification display failed: ${it.javaClass.simpleName}") }
    }
    private fun notificationFailure(displayOnly: Boolean, resource: Int, kind: String, error: Throwable) {
        if (displayOnly) Log.w(TAG, "notification display failed: ${error.javaClass.simpleName}")
        else try { event(ResourceMessage(resource), kind) }
        catch (displayError: RuntimeException) {
            Log.w(TAG, "notification error display failed: ${error.javaClass.simpleName}/${displayError.javaClass.simpleName}")
        }
    }
    private fun refreshSafetyNotification(displayOnly: Boolean = false) {
        try { updateSafetyNotification(displayOnly) }
        catch (error: RuntimeException) {
            // Notification presentation must never interrupt the caller's state-watch scheduling.
            Log.w(TAG, "notification display failed: ${error.javaClass.simpleName}")
        }
    }
    private fun updateSafetyNotification(displayOnly: Boolean) {
        if (mock != null) return
        val presentation = SafetyNotificationPresentation.from(
            ShotSafetyAlert.resource(shotState, snapshot.coffeeState), manualSafetyResource ?: shotRecoveryAttentionResource,
            machineAttentionResource)
        val warning = presentation.warning { id, args -> getString(id, *args) }
        if (!displayOnly && !safetyNotificationDirty && warning == safetyMessage) return
        if (!running) {
            safetyMessage = warning
            safetyNotificationDirty = false
            return
        }
        // A partial update may have changed either platform notification, even if the warning
        // later returns to the previous value. Do not deduplicate until both operations succeed.
        safetyNotificationDirty = true
        val manager = try { getSystemService(NotificationManager::class.java) }
        catch (error: RuntimeException) {
            notificationFailure(displayOnly, R.string.notification_update_error, "shot.safety_notify_error", error)
            return
        }
        val connectionDelivered = runCatching { manager.notify(1, connectionNotification(warning)) }
            .onFailure { notificationFailure(displayOnly, R.string.notification_update_error, "shot.safety_notify_error", it) }
            .isSuccess
        val safetyDelivered = if (warning == null) runCatching { manager.cancel(SAFETY_NOTIFICATION) }
            .onFailure { notificationFailure(displayOnly, R.string.notification_unavailable, "shot.safety_notify_error", it) }
        else runCatching {
            manager.notify(SAFETY_NOTIFICATION,
                notificationDisplay.safety(warning, MainActivity::class.java, SAFETY_CHANNEL, displayOnly,
                    openExtraction=presentation.destination==SafetyNotificationPresentation.Destination.EXTRACTION))
        }.onFailure { notificationFailure(displayOnly, R.string.notification_unavailable, "shot.safety_notify_error", it) }
        // Keep the last fully delivered warning so an ordinary later refresh can retry failures.
        if (connectionDelivered && safetyDelivered.isSuccess) {
            safetyMessage = warning
            safetyNotificationDirty = false
        }
    }
    /** A display failure must not interrupt Handler and BLE owner cleanup. */
    private fun cancelSafetyNotification() {
        try { getSystemService(NotificationManager::class.java).cancel(SAFETY_NOTIFICATION) }
        catch (error: RuntimeException) {
            Log.w(TAG, "notification cleanup failed: ${error.javaClass.simpleName}")
        }
    }
    fun acknowledgeManualSafety() {
        if((machineOperations?.splitOwned==true || opaqueV2RecoveryFence) && manualSafetyResource==null) return
        if (manualSafetyResource == null && machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT) {
            if (shotRecovery.pending || ShotGate.active(shotState)) {
                event(ResourceMessage(R.string.recovery_event_brew_wait_recovery_shot_active), "brew_wait.recovery_shot_active")
                return
            }
            val now = elapsedNow()
            val idle = snapshot.coffee as? IdleTelemetry
            val state = brewPreparation.state
            val native=hub?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs,now) }
            val owner=if(v2SettingEvidence) manualPassiveOwner(PassiveKind.PREHEAT,hub,native?.capturedAtMs) else null
            val evidence = MachineWriteRecoveryState.BrewWaitEvidence(hub?.coffeeAddress,
                (!v2SettingEvidence || owner!=null) && idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true,
                idleSampleSerial, snapshot.coffeeAt, now,
                MachineRecoveryActivity.isBusy(state))
            acknowledgeMachineWrite(MachineWriteAcknowledgement.Request.BrewWait(evidence, recoveryAfterBrewWaitIdleSerial),
                R.string.recovery_event_brew_wait_recovery_waiting,
                R.string.recovery_event_brew_wait_recovery_clear_failed,
                R.string.recovery_event_brew_wait_recovery_acknowledged, "brew_wait",
                expectedOwner=owner,onAcknowledged = {
                    brewPreparation.consumed()
                    autoPreheatResource = null
                    autoPreheatInitialTemperature = null
                    autoPreheatIntent = null
                })
            return
        }
        if (manualSafetyResource == null && machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.CUP_RESET) {
            val now = elapsedNow()
            val idle = snapshot.coffee as? IdleTelemetry
            val current = hub
            val native=current?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs,now) }
            val nativeSettingsAt=ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
                currentSource = current?.coffeeReadbackCursor?.source,
                requestSource = passiveRequests[PassiveKind.CUPS]?.source,
                snapshotSettings = snapshot.settings,
                ordinary = current?.latestOrdinaryCoffeeSettings,
                baseline = current?.preheatSettingsBaseline,
                nowMs = now,
            )
            val owner=if(v2SettingEvidence) manualPassiveOwner(PassiveKind.CUPS,current,native?.capturedAtMs,nativeSettingsAt) else null
            val token=if(v2SettingEvidence) cupReset.unknownAcknowledgementToken() else null
            val evidence = MachineWriteRecoveryState.CupResetEvidence(current?.coffeeAddress,
                snapshot.settings?.cupCount?.takeIf { !v2SettingEvidence || owner!=null }, cupSettingsSerial, idle?.cupCount, cupIdleSerial,
                snapshot.coffeeAt, now, cupResetBusy)
            acknowledgeMachineWrite(MachineWriteAcknowledgement.Request.CupReset(evidence, recoveryAfterSettingsSerial, recoveryAfterIdleSerial),
                R.string.recovery_event_cups_recovery_waiting,
                R.string.recovery_event_cups_recovery_clear_failed,
                R.string.recovery_event_cups_recovery_acknowledged, "cups",expectedOwner=owner,onAcknowledged={
                    if(token!=null && cupReset.acknowledgeUnknown(token)) passiveRequests.remove(PassiveKind.CUPS)
                })
            return
        }
        if (manualSafetyResource == null && machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.SETTING) {
            val now = elapsedNow()
            val idle = snapshot.coffee as? IdleTelemetry
            val strict = v2SettingEvidence
            val expectedOwner=if(strict) machineWriteRecovery.captureOwnership() else null
            val unknownToken=if(strict) settingsWrite.unknownAcknowledgementToken() else null
            val current=hub
            val originalSource=ordinarySettingRequestedSource
            val ownFallback=boilerFallback?.takeIf {
                strict && current===it.hub && it.owner===settingRecoveryOwner && machineWriteRecovery.owns(it.owner)
            }
            val ordinary=if(strict) current?.latestOrdinaryCoffeeSettings else null
            val reassessed=if (ownFallback?.used==true) current?.preheatSettingsBaseline?.takeIf {
                current.qualifiesBoilerReboundSettings(originalSource,settingsWrite.change,it.value)
            } else null
            val resolved=if(strict) ManualRecoverySettingsEvidence.settingSample(
                currentSource = current?.coffeeReadbackCursor?.source,
                originalSource = originalSource,
                ordinary = ordinary,
                reassessed = reassessed,
                allowReconnectedBaseline = ownFallback?.used != true,
                baseline = current?.preheatSettingsBaseline,
            ) else null
            val report=resolved?.value
            val source=resolved?.source
            val captured=resolved?.receivedAtMs
            val settingsPresent = if (!strict) snapshot.settings != null else
                expectedOwner!=null && (unknownToken==null || machineWriteRecovery.owns(settingRecoveryOwner)) &&
                    report!=null && report === snapshot.settings && source!=null &&
                    SettingsFreshness.isFresh(captured,now) &&
                    (originalSource !== source || acceptsSettingEvidence(settingsWrite.change,ordinarySettingEvidence,report))
            val nativeIdle=if(strict) current?.latestNativeIdle?.takeIf { it.value === idle } else null
            val evidence = MachineWriteRecoveryState.SettingEvidence(current?.coffeeAddress,
                settingsPresent, settingsSampleSerial,
                (!strict || nativeIdle!=null) &&
                    idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true,
                if(strict) nativeIdle?.capturedAtMs else snapshot.coffeeAt, now,
                MachineRecoveryActivity.isBusy(settingsWrite.state))
            acknowledgeMachineWrite(MachineWriteAcknowledgement.Request.Setting(evidence, recoveryAfterSettingsSerial),
                R.string.recovery_event_settings_recovery_waiting,
                R.string.recovery_event_settings_recovery_clear_failed,
                R.string.recovery_event_settings_recovery_acknowledged, "settings",
                expectedOwner=expectedOwner,onAcknowledged={
                    if (ownFallback!=null && boilerFallback===ownFallback && hub===ownFallback.hub) {
                        boilerFallback=null
                        ownFallback.hub.completeBoilerReadbackRecovery()
                    }
                    if (unknownToken!=null && settingsWrite.acknowledgeUnknown(unknownToken)) {
                        routineSettingQueue.clearNotices()
                        settingRecoveryOwner=null
                        ordinarySettingEvidence=null
                        ordinarySettingRequestedSource=null
                    }
                })
            return
        }
        if (manualSafetyResource == null &&
            machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE) {
            val now = elapsedNow()
            val idle = snapshot.coffee as? IdleTelemetry
            val native=hub?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs,now) }
            val first=hub?.latestNativeWeeklyFirst?.takeIf { it.value === snapshot.sleepFirst }
            val second=hub?.latestNativeWeeklySecond?.takeIf { it.value === snapshot.sleepSecond }
            val coherent=first!=null && second!=null && first.cursor.sequence<second.cursor.sequence &&
                SleepScheduleFreshness.isFresh(first.value,first.receivedAtMs,second.value,second.receivedAtMs,now)
            val owner=if(v2SettingEvidence && coherent) manualPassiveOwner(PassiveKind.WEEKLY,hub,
                native?.capturedAtMs,first?.receivedAtMs,second?.receivedAtMs) else null
            val token=if(v2SettingEvidence) scheduleWrite.unknownAcknowledgementToken() else null
            val evidence = MachineWriteRecoveryState.ScheduleEvidence(hub?.coffeeAddress,
                sleepScheduleFresh && (!v2SettingEvidence || owner!=null),
                firstSleepSerial, secondSleepSerial,
                idle?.let { it.sleepStateRaw == 0 && it.alarmBits and 0xBFFF == 0 } == true,
                snapshot.coffeeAt, now, scheduleBusy)
            acknowledgeMachineWrite(MachineWriteAcknowledgement.Request.Schedule(evidence, recoveryAfterFirstSleepSerial, recoveryAfterSecondSleepSerial),
                R.string.recovery_event_sleep_schedule_recovery_waiting,
                R.string.recovery_event_sleep_schedule_recovery_clear_failed,
                R.string.recovery_event_sleep_schedule_recovery_acknowledged, "sleep_schedule",expectedOwner=owner,onAcknowledged={
                    if(token!=null && scheduleWrite.acknowledgeUnknown(token)) passiveRequests.remove(PassiveKind.WEEKLY)
                })
            return
        }
        if (manualSafetyResource == null && machineWriteRecovery.kind == MachineWriteRecoveryState.Kind.SLEEP_NOW) {
            val now = elapsedNow()
            val idle = snapshot.coffee as? IdleTelemetry
            val native=hub?.latestNativeIdle?.takeIf { it.value === idle && TelemetryFreshness.isFresh(it.capturedAtMs,now) }
            val owner=if(v2SettingEvidence) manualPassiveOwner(PassiveKind.SLEEP,hub,native?.capturedAtMs) else null
            val token=if(v2SettingEvidence) sleepNow.unknownAcknowledgementToken() else null
            val evidence = MachineWriteRecoveryState.SleepEvidence(hub?.coffeeAddress,
                idle?.sleepStateRaw?.takeIf { !v2SettingEvidence || owner!=null }, sleepSampleSerial, snapshot.coffeeAt, now,
                MachineRecoveryActivity.isBusy(sleepNow.state))
            acknowledgeMachineWrite(MachineWriteAcknowledgement.Request.Sleep(evidence, recoveryAfterSleepSerial),
                R.string.recovery_event_sleep_recovery_waiting,
                R.string.recovery_event_sleep_recovery_clear_failed,
                R.string.recovery_event_sleep_recovery_acknowledged, "sleep",expectedOwner=owner,onAcknowledged={
                    if(token!=null && sleepNow.acknowledgeUnknown(token)) passiveRequests.remove(PassiveKind.SLEEP)
                })
            return
        }
        if (manualSafetyResource == null) return
        shotRecoveryClearResource?.let {
            event(ResourceMessage(it), "shot.recovery_waiting")
            return
        }
        if (shotRecovery.pending) {
            if (!shotRecovery.clear()) {
                event(ResourceMessage(R.string.recovery_event_shot_recovery_clear_failed), "shot.recovery_clear_failed")
                return
            }
        }
        manualSafetyResource = null
        event(ResourceMessage(R.string.recovery_event_shot_passive_acknowledged), "shot.passive_acknowledged")
        refreshSafetyNotification()
    }
    private fun acknowledgeMachineWrite(
        request: MachineWriteAcknowledgement.Request,
        waitingResource: Int,
        failedResource: Int,
        acknowledgedResource: Int,
        eventPrefix: String,
        expectedOwner:MachineWriteRecoveryState.Ownership?=null,
        onAcknowledged: () -> Unit = {}
    ) {
        val result = MachineWriteAcknowledgement.acknowledge(machineWriteRecovery,
            snapshot.coffeeState == DeviceState.READY, request,expectedOwner)
        if (result == MachineWriteAcknowledgement.Result.ACKNOWLEDGED) {
            routineSettingQueue.clearNotices()
            onAcknowledged()
        }
        val (resource, suffix) = when (result) {
            MachineWriteAcknowledgement.Result.WAITING -> waitingResource to "waiting"
            MachineWriteAcknowledgement.Result.CLEAR_FAILED -> failedResource to "clear_failed"
            MachineWriteAcknowledgement.Result.ACKNOWLEDGED -> acknowledgedResource to "acknowledged"
        }
        event(ResourceMessage(resource), "${eventPrefix}.recovery_$suffix")
        if (result == MachineWriteAcknowledgement.Result.ACKNOWLEDGED) refreshSafetyNotification()
    }

    private fun hasFreshSettingsForAutoClear(current: NativeDeviceHub, now: Long): Boolean =
        if (!v2SettingEvidence) {
            snapshot.settings != null &&
                settingsSampleSerial > recoveryAfterSettingsSerial &&
                SettingsFreshness.isFresh(snapshot.settingsAt, now)
        } else {
            val originalSource = ordinarySettingRequestedSource
            val ownFallback = boilerFallback?.takeIf {
                current === it.hub && current.coffeeGeneration <= it.generation + 1 &&
                    it.owner === settingRecoveryOwner && machineWriteRecovery.owns(it.owner)
            }
            val reassessed = if (ownFallback?.used == true) current.preheatSettingsBaseline?.takeIf {
                current.qualifiesBoilerReboundSettings(originalSource, settingsWrite.change, it.value)
            } else null
            val resolved = ManualRecoverySettingsEvidence.settingSample(
                currentSource = current.coffeeReadbackCursor?.source,
                originalSource = originalSource,
                ordinary = current.latestOrdinaryCoffeeSettings,
                reassessed = reassessed,
                allowReconnectedBaseline = ownFallback?.used != true,
                baseline = current.preheatSettingsBaseline,
            )
            val report = resolved?.value
            val source = resolved?.source
            val captured = resolved?.receivedAtMs
            report != null && report === snapshot.settings && source != null &&
                settingsSampleSerial > recoveryAfterSettingsSerial &&
                SettingsFreshness.isFresh(captured, now) &&
                (originalSource !== source || acceptsSettingEvidence(settingsWrite.change, ordinarySettingEvidence, report))
        }

    private fun hasFreshCupPairForAutoClear(
        current: NativeDeviceHub,
        currentIdle: IdleTelemetry?,
        nativeIdle: io.openhoyi.session.NativeCoffeeSample<IdleTelemetry>?,
        now: Long,
    ): Boolean {
        val settingsCount = snapshot.settings?.cupCount
        val idleCount = currentIdle?.cupCount
        if (settingsCount == null || idleCount == null || settingsCount != idleCount ||
            cupSettingsSerial <= recoveryAfterSettingsSerial || cupIdleSerial <= recoveryAfterIdleSerial
        ) {
            return false
        }
        if (!v2SettingEvidence) return true
        val nativeSettingsAt = ManualRecoverySettingsEvidence.cupResetSettingsAtMs(
            currentSource = current.coffeeReadbackCursor?.source,
            requestSource = passiveRequests[PassiveKind.CUPS]?.source,
            snapshotSettings = snapshot.settings,
            ordinary = current.latestOrdinaryCoffeeSettings,
            baseline = current.preheatSettingsBaseline,
            nowMs = now,
        )
        return manualPassiveOwner(PassiveKind.CUPS, current, nativeIdle?.capturedAtMs, nativeSettingsAt) != null
    }

    private fun hasFreshSchedulePairForAutoClear(
        current: NativeDeviceHub,
        nativeIdle: io.openhoyi.session.NativeCoffeeSample<IdleTelemetry>?,
        now: Long,
    ): Boolean {
        val livePair = SleepScheduleFreshness.hasLiveReadbackPair(
            snapshot.sleepFirst,
            snapshot.sleepFirstAt,
            snapshot.sleepSecond,
            snapshot.sleepSecondAt,
            now,
        )
        if (!livePair ||
            firstSleepSerial <= recoveryAfterFirstSleepSerial ||
            secondSleepSerial <= recoveryAfterSecondSleepSerial
        ) {
            return false
        }
        if (!v2SettingEvidence) return true
        val first = current.latestNativeWeeklyFirst?.takeIf { it.value === snapshot.sleepFirst }
        val second = current.latestNativeWeeklySecond?.takeIf { it.value === snapshot.sleepSecond }
        val coherent = first != null && second != null && first.cursor.sequence < second.cursor.sequence &&
            SleepScheduleFreshness.hasLiveReadbackPair(
                first.value,
                first.receivedAtMs,
                second.value,
                second.receivedAtMs,
                now,
            )
        return coherent && manualPassiveOwner(
            PassiveKind.WEEKLY,
            current,
            nativeIdle?.capturedAtMs,
            first?.receivedAtMs,
            second?.receivedAtMs,
        ) != null
    }

    private fun tryAutoClearMachineWriteRecovery(frame: HoyiMessage, receivedAtMs: Long) {
        if (mock != null) return
        val liveFrame = when (frame) {
            is IdleTelemetry -> when {
                frame.sleepStateRaw == 0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(frame.alarmBits) ->
                    MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_AWAKE_CLEAR
                frame.sleepStateRaw == 1 ->
                    MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_ASLEEP
                else -> MachineWriteAutoClearPolicy.LiveStatusFrame.IDLE_OTHER
            }
            is ExtractionTelemetry ->
                MachineWriteAutoClearPolicy.classifyExtractionFrame(frame.valveOpen, frame.brewWait) ?: return
            is Settings -> MachineWriteAutoClearPolicy.LiveStatusFrame.SETTINGS
            is SleepPart -> MachineWriteAutoClearPolicy.LiveStatusFrame.SLEEP_PART
            else -> return
        }
        val current = hub ?: return
        val now = elapsedNow()
        val connectedAddress = current.coffeeAddress
        val currentIdle = snapshot.coffee as? IdleTelemetry
        val nativeIdle = current.latestNativeIdle?.takeIf {
            it.value === currentIdle && TelemetryFreshness.isFresh(it.capturedAtMs, now)
        }
        val hasFreshAwakeOrAsleepIdle = currentIdle != null &&
            TelemetryFreshness.isFresh(snapshot.coffeeAt, now) &&
            (currentIdle.sleepStateRaw == 1 ||
                (currentIdle.sleepStateRaw == 0 && io.openhoyi.session.CoffeeAlarmPolicy.permitsNewControl(currentIdle.alarmBits))) &&
            (!v2SettingEvidence || nativeIdle != null)

        val preheatOwnerOk = if (!v2SettingEvidence) true else when (frame) {
            is IdleTelemetry -> manualPassiveOwner(PassiveKind.PREHEAT, current, nativeIdle?.capturedAtMs) != null
            is ExtractionTelemetry -> manualPassiveOwner(
                PassiveKind.PREHEAT,
                current,
                current.latestNativeExtraction?.capturedAtMs ?: receivedAtMs,
            ) != null
            else -> false
        }
        val sleepOwnerOk = if (!v2SettingEvidence) true else when (frame) {
            is IdleTelemetry -> manualPassiveOwner(PassiveKind.SLEEP, current, nativeIdle?.capturedAtMs) != null
            is ExtractionTelemetry -> manualPassiveOwner(
                PassiveKind.SLEEP,
                current,
                current.latestNativeExtraction?.capturedAtMs ?: receivedAtMs,
            ) != null
            else -> false
        }
        val settingsFreshAfterBoundary = hasFreshSettingsForAutoClear(current, now)
        val cupPairMatchedAfterBoundary = hasFreshCupPairForAutoClear(current, currentIdle, nativeIdle, now)
        val schedulePairFreshAfterBoundary = hasFreshSchedulePairForAutoClear(current, nativeIdle, now)

        val target = MachineWriteAutoClearPolicy.evaluateAutoClear(
            MachineWriteAutoClearPolicy.AutoClearFacts(
                recoveryKind = machineWriteRecovery.kind,
                recoveryMatchesConnectedDevice = machineWriteRecovery.matchesDevice(connectedAddress),
                connectedReady = snapshot.coffeeState == DeviceState.READY,
                connectedAddressPresent = connectedAddress != null,
                downlinkControlUnresponsive = coffeeDownlinkControlUnresponsive,
                opaqueV2RecoveryFence = opaqueV2RecoveryFence,
                splitOwned = machineOperations?.splitOwned == true,
                frame = liveFrame,
                frameFresh = TelemetryFreshness.isFresh(receivedAtMs, now),
                brewState = brewPreparation.state,
                brewWaitConsumedByActiveShot = brewWaitConsumedByActiveShot,
                settingsState = settingsWrite.state,
                cupResetState = cupReset.state,
                scheduleState = scheduleWrite.state,
                sleepNowState = sleepNow.state,
                idleSerialAfterBoundary = idleSampleSerial > recoveryAfterBrewWaitIdleSerial && preheatOwnerOk,
                sleepSerialAfterBoundary = sleepSampleSerial > recoveryAfterSleepSerial && sleepOwnerOk,
                settingsFreshAfterBoundary = settingsFreshAfterBoundary,
                cupPairMatchedAfterBoundary = cupPairMatchedAfterBoundary,
                schedulePairFreshAfterBoundary = schedulePairFreshAfterBoundary,
                hasFreshAwakeOrAsleepIdle = hasFreshAwakeOrAsleepIdle,
            ),
        )
        if (target != MachineWriteAutoClearPolicy.Target.NONE) {
            applyMachineWriteClearTarget(target, logTagSuffix = "auto_cleared")
        }
    }

    private fun userDismissTarget(): MachineWriteAutoClearPolicy.Target =
        MachineWriteAutoClearPolicy.evaluateUserDismiss(
            MachineWriteAutoClearPolicy.UserDismissFacts(
                recoveryKind = machineWriteRecovery.kind,
                manualSafetyPending = manualSafetyResource != null,
                opaqueV2RecoveryFence = opaqueV2RecoveryFence,
                splitOwned = machineOperations?.splitOwned == true,
                shotActive = ShotGate.active(shotState) || shotRecovery.pending || manualShotActive,
                brewWaitConsumedByActiveShot = brewWaitConsumedByActiveShot,
                brewState = brewPreparation.state,
                settingsState = settingsWrite.state,
                cupResetState = cupReset.state,
                scheduleState = scheduleWrite.state,
                sleepNowState = sleepNow.state,
            ),
        )

    val canDismissUnconfirmedWriteReminder: Boolean
        get() = userDismissTarget() != MachineWriteAutoClearPolicy.Target.NONE

    /**
     * Explicit user dismissal from the Dynamic Island popover, Home recovery banner, or Device Hub
     * (works both online and offline / after switching to another coffee machine). Never dispatches
     * any outbound BLE control write.
     */
    fun dismissUnconfirmedWriteReminder(): Boolean {
        val target = userDismissTarget()
        if (target == MachineWriteAutoClearPolicy.Target.NONE) return false
        return applyMachineWriteClearTarget(target, logTagSuffix = "user_cleared")
    }

    private fun applyMachineWriteClearTarget(
        target: MachineWriteAutoClearPolicy.Target,
        logTagSuffix: String,
    ): Boolean {
        val needsDurableClear = target in setOf(
            MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD,
            MachineWriteAutoClearPolicy.Target.SLEEP_NOW_RECORD,
            MachineWriteAutoClearPolicy.Target.SETTING_RECORD,
            MachineWriteAutoClearPolicy.Target.CUP_RESET_RECORD,
            MachineWriteAutoClearPolicy.Target.SLEEP_SCHEDULE_RECORD,
        )
        if (needsDurableClear && !machineWriteRecovery.clear()) {
            return false
        }
        val eventPrefix = when (target) {
            MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD,
            MachineWriteAutoClearPolicy.Target.BREW_PREPARATION_MEMORY_ONLY -> {
                if (brewPreparation.active) brewPreparation.consumed()
                autoPreheatResource = null
                autoPreheatInitialTemperature = null
                autoPreheatIntent = null
                passiveRequests.remove(PassiveKind.PREHEAT)
                "brew_wait"
            }
            MachineWriteAutoClearPolicy.Target.SLEEP_NOW_RECORD,
            MachineWriteAutoClearPolicy.Target.SLEEP_NOW_MEMORY_ONLY -> {
                sleepNow.unknownAcknowledgementToken()?.let(sleepNow::acknowledgeUnknown)
                passiveRequests.remove(PassiveKind.SLEEP)
                "sleep"
            }
            MachineWriteAutoClearPolicy.Target.SETTING_RECORD,
            MachineWriteAutoClearPolicy.Target.SETTING_MEMORY_ONLY -> {
                val ownFallback = boilerFallback
                if (ownFallback != null && hub === ownFallback.hub) {
                    boilerFallback = null
                    ownFallback.hub.completeBoilerReadbackRecovery()
                }
                settingsWrite.unknownAcknowledgementToken()?.let(settingsWrite::acknowledgeUnknown)
                routineSettingQueue.clearNotices()
                settingRecoveryOwner = null
                ordinarySettingEvidence = null
                ordinarySettingRequestedSource = null
                "settings"
            }
            MachineWriteAutoClearPolicy.Target.CUP_RESET_RECORD -> {
                cupReset.unknownAcknowledgementToken()?.let(cupReset::acknowledgeUnknown)
                passiveRequests.remove(PassiveKind.CUPS)
                "cups"
            }
            MachineWriteAutoClearPolicy.Target.SLEEP_SCHEDULE_RECORD -> {
                scheduleWrite.unknownAcknowledgementToken()?.let(scheduleWrite::acknowledgeUnknown)
                passiveRequests.remove(PassiveKind.WEEKLY)
                "sleep_schedule"
            }
            MachineWriteAutoClearPolicy.Target.NONE -> return false
        }
        logs.record("${eventPrefix}.recovery_${logTagSuffix}", mapOf(
            "ownerId" to ownerId,
            "coffeeState" to snapshot.coffeeState.name,
        ))
        refreshSafetyNotification()
        return true
    }

    /**
     * Silently supersedes a residual (non-in-flight) quiet non-safety recovery record or `UNKNOWN`
     * in-memory tracker (`SETTING`, `CUP_RESET`, `SLEEP_SCHEDULE`, `SLEEP_NOW`) when the user
     * starts a new action or switches coffee machines. Never clears safety-critical records
     * (`SHOT`, `BREW_WAIT`, `Kind.UNKNOWN`, `SPLIT`, `opaqueV2RecoveryFence`, `leverStore`),
     * never disturbs an active in-flight write, and never replays any BLE write command.
     */
    private fun clearQuietNonSafetyRecoveryIfIdle(reason: String) {
        if (machineOperations?.splitOwned == true || opaqueV2RecoveryFence) return
        val kind = machineWriteRecovery.kind
        if (kind != null && !MachineRecoveryWarningPolicy.isQuietNonSafety(kind)) return
        if (ongoingMachineWrite ||
            MachineRecoveryActivity.isBusy(settingsWrite.state) ||
            cupResetBusy ||
            scheduleBusy ||
            MachineRecoveryActivity.isBusy(sleepNow.state)
        ) return
        var clearedSomething = false
        var prefix = "machine_write"
        if (kind != null && MachineRecoveryWarningPolicy.isQuietNonSafety(kind)) {
            if (!machineWriteRecovery.clear()) return
            clearedSomething = true
            prefix = when (kind) {
                MachineWriteRecoveryState.Kind.SETTING -> "settings"
                MachineWriteRecoveryState.Kind.CUP_RESET -> "cups"
                MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE -> "sleep_schedule"
                MachineWriteRecoveryState.Kind.SLEEP_NOW -> "sleep"
                else -> "machine_write"
            }
        }
        if (settingsWrite.state == SettingsWriteTracker.State.UNKNOWN) {
            val ownFallback = boilerFallback
            if (ownFallback != null && hub === ownFallback.hub) {
                boilerFallback = null
                ownFallback.hub.completeBoilerReadbackRecovery()
            }
            settingsWrite.unknownAcknowledgementToken()?.let {
                if (settingsWrite.acknowledgeUnknown(it)) {
                    clearedSomething = true
                    if (prefix == "machine_write") prefix = "settings"
                }
            }
            routineSettingQueue.clearNotices()
            settingRecoveryOwner = null
            ordinarySettingEvidence = null
            ordinarySettingRequestedSource = null
        }
        if (cupReset.state == CupResetTracker.State.UNKNOWN) {
            cupReset.unknownAcknowledgementToken()?.let {
                if (cupReset.acknowledgeUnknown(it)) {
                    clearedSomething = true
                    if (prefix == "machine_write") prefix = "cups"
                }
            }
            passiveRequests.remove(PassiveKind.CUPS)
        }
        if (scheduleWrite.state == SleepScheduleWriteTracker.State.UNKNOWN) {
            scheduleWrite.unknownAcknowledgementToken()?.let {
                if (scheduleWrite.acknowledgeUnknown(it)) {
                    clearedSomething = true
                    if (prefix == "machine_write") prefix = "sleep_schedule"
                }
            }
            passiveRequests.remove(PassiveKind.WEEKLY)
        }
        if (sleepNow.state == SleepNowTracker.State.UNKNOWN) {
            sleepNow.unknownAcknowledgementToken()?.let {
                if (sleepNow.acknowledgeUnknown(it)) {
                    clearedSomething = true
                    if (prefix == "machine_write") prefix = "sleep"
                }
            }
            passiveRequests.remove(PassiveKind.SLEEP)
        }
        if (clearedSomething) {
            logs.record("${prefix}.recovery_quiet_superseded", mapOf(
                "ownerId" to ownerId,
                "reason" to reason,
                "coffeeState" to snapshot.coffeeState.name,
            ))
            refreshSafetyNotification()
        }
    }
    private fun closeDeviceOwner() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Device owner close must use main looper" }
        machineWriterFence.beginDrain()
        var closedSafely=false
        try { hub?.close();closedSafely=true }
        catch (error: Exception) {
            Log.w(TAG, "device owner close failed: ${error.javaClass.simpleName}; suppressed=${error.suppressed.size}")
        }
        finally {
            hub = null; hubForeground = false; manualSoftwareTareOffsetHundredthsGram = null; scaleTrend.clear()
            lastKnownCoffeeCompensation.clear()
            downlinkRecovery.reset()
            machineWriterFence.finishDrain(closedSafely)
        }
    }
    fun shutdown() {
        if (mock != null) {
            manualPresentation.disconnected(requireIdle = false, points = terminalManualPoints())
            finishBrewFeedback(false)
            if (mock.manualLeverActive) {
                mock.stopManualLever()
                passiveShot.disconnected()
            }
            if (ShotGate.active(shotState)) {
                series.interruptElapsed()
                mock.stop()
            }
            running = false
            handler.removeCallbacks(mockTick)
            snapshot = MobileSnapshot(message = resolvedMessage(ResourceMessage(R.string.service_event_mock_stopped)))
            (application as MobileApplication).serviceAvailability.stopped(ownerId)
            stopSelf()
            return
        }
        if (manualShotActive) { event(ResourceMessage(R.string.service_connection_manual_block), "service.stop_deferred"); return }
        if (cupResetBusy) {
            event(ResourceMessage(R.string.service_event_cups_shutdown_block), "service.stop_deferred")
            return
        }
        // A failed split store has fenced every pending dispatch. Drain without clearing it.
        if (scheduleBusy && machineOperations?.splitStorageFailed!=true) {
            event(ResourceMessage(R.string.service_event_schedule_shutdown_block), "service.stop_deferred")
            return
        }
        if (ShotGate.active(shotState)) {
            stopShot()
            event(ResourceMessage(R.string.service_event_shot_shutdown_block), "service.stop_deferred")
            return
        }
        if (shotRecovery.pending) {
            event(ResourceMessage(R.string.service_event_shot_recovery_shutdown_block), "service.stop_deferred")
            return
        }
        val mayStopWithoutClearing = opaqueV2RecoveryFence || machineOperations?.splitRecoveryBlocked==true ||
            machineOperations?.restoredAndResolved==true
        if (!mayStopWithoutClearing && (hasBlockingMachineWriteRecovery || machineOperations?.splitOwned == true)) {
            event(ResourceMessage(R.string.service_event_write_shutdown_block), "service.stop_deferred")
            return
        }
        if (brewPreparation.active && snapshot.coffeeState == DeviceState.READY) {
            cancelBrewPreparation()
            event(ResourceMessage(R.string.service_event_preheat_shutdown_block), "service.stop_deferred")
            return
        }
        manualPresentation.disconnected(requireIdle = false, points = terminalManualPoints())
        closeDeviceOwner(); running = false
        safetyMessage = null
        replacePendingPreheatFollowUp(null)
        preheatBackgroundGuard.reset()
        preheatBackgroundNotificationState = StudioPreheatBackgroundGuard.NotificationState.NONE
        handler.removeCallbacks(preheatBackgroundGraceTask)
        cancelPreheatNotification()
        cancelSafetyNotification()
        handler.removeCallbacks(leaveForeground)
        handler.removeCallbacks(stopAutomaticScale)
        hubForeground = false
        snapshot = snapshot.copy(coffeeState = DeviceState.DISCONNECTED, scaleState = DeviceState.DISCONNECTED,
            coffee = null, coffeeAt = null, alarmBits = null, alarmAt = null, scanning = false,
            scaleObservation = null, scaleCapabilities = null, scaleNonGramUnit = null)
        val app = application as MobileApplication
        app.serviceAvailability.stopped(ownerId)
        if ((app.beanShelfSync.state.enabled && app.beanShelfSync.state.running) ||
            (app.openMcp.state.enabled && app.openMcp.state.running)) {
            promoteToSyncKeepaliveForeground()
        } else {
            syncKeepaliveForeground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
    internal fun isBusyForBackup(): Boolean =
        manualShotActive || ShotGate.active(shotState) || brewPreparation.active ||
            cupResetBusy || scheduleBusy ||
            MachineRecoveryActivity.isBusy(settingsWrite.state) ||
            MachineRecoveryActivity.isBusy(sleepNow.state) ||
            shotRecovery.pending

    override fun onDestroy() {
        machineWriterFence.beginDrain(retire=true)
        handler.removeCallbacks(boilerTargetPump)
        handler.removeCallbacks(routineSettingPump)
        handler.removeCallbacks(preheatBackgroundGraceTask)
        replacePendingPreheatFollowUp(null)
        preheatBackgroundGuard.reset()
        cancelPreheatNotification()
        manualPresentation.disconnected(requireIdle = passiveCommitted, points = terminalManualPoints())
        settleLeverWriteUnknown()
        (application as MobileApplication).releaseUpdates.serviceDestroyed(this)
        (application as MobileApplication).appBackup.serviceDestroyed(this)
        (application as MobileApplication).beanShelfSync.serviceDestroyed(this)
        (application as MobileApplication).openMcp.serviceDestroyed(this)
        (application as MobileApplication).latestSnapshotProvider = { null }
        (application as MobileApplication).activeExtractionUnsettledProvider = { false }
        (application as MobileApplication).activeSeriesShotIdProvider = { null }
        (application as MobileApplication).activeScanCoordinatorProvider = { null }

        (application as MobileApplication).curveDeletionGuards.remove(ownerId)
        running = false
        (application as MobileApplication).serviceAvailability.stopped(ownerId)
        (application as MobileApplication).feedbackPreferences.unobserve(ownerId)
        appVisibility.unobserve(ownerId)
        finishBrewFeedback(false)
        if (isFirmwareVmActive) MockFirmwareVm.releaseDrivers()
        if (fixtureShotEffects == null) {
            waterTankMeter.onDisconnected(waterTankAddress, elapsedNow())
        }
        if (passiveShot.disconnected() == PassiveShotDetector.Event.Interrupted) {
            brewWaitPassiveShotStarted = false
            passiveBrewWaitOwner = null
            resetRightLeverAutoState(clearSnapshot = true)
            passiveScaleTare.reset()
            val committed = passiveCommitted
            passiveCommitted = false
            if (committed) {
                series.interruptElapsed()
                passiveHistoryId?.let { id ->
                    runCatching { history?.abandon(id, "设备服务停止", timing = currentTimingEvidence()) }
                        .onFailure { event(ResourceMessage(R.string.service_event_manual_history_failed), "shot.history_error") }
                }
                saveSeriesCheckpoint(force = true)
                finishSeries(false)
            } else discardPassiveSeries(requireDeviceMatch = false, observedEnd = false)
            passiveHistoryId = null
            passiveStartedWallMs = 0L
            passiveArmedRecovery = false
            passiveMayClearRecovery = false
            passiveRecoveryOwner = null
        }
        // An active App series may outlive the service before the 100ms watcher
        // sees its final state. Preserve the same-cup evidence before closing the hub.
        val endingState = shotState
        if (endingState != ExtractionState.ENDED_OBSERVED && endingState != ExtractionState.IDLE)
            series.interruptElapsed()
        currentTimingEvidence()?.let { timing ->
            runCatching {
                when (endingState) {
                    ExtractionState.ENDED_OBSERVED, ExtractionState.IDLE ->
                        history?.transition(endingState, stopReason, null, timing = timing)
                    else -> history?.abandon(timing.shotId, "设备服务停止", timing = timing)
                }
            }.onFailure { event(ResourceMessage(R.string.service_shot_history_failed), "shot.history_error") }
        }
        handler.removeCallbacks(mockTick)
        cancelSafetyNotification()
        handler.removeCallbacks(watchShot)
        handler.removeCallbacks(leaveForeground)
        handler.removeCallbacks(stopAutomaticScale)
        closeDeviceOwner()
        // All transport callbacks settle while the old writer remains exclusive. Do not wake
        // another writer in this process when driver teardown itself was uncertain.
        machineOperations?.close()
        autoConnect.onChanged=null
        super.onDestroy()
    }
    /** Narrow detached core only: no extraction/recipe API, no custom Application/Android Service lifecycle. */
    internal class DetachedCorePort internal constructor(private val service:MobileService,
        private val hub:NativeDeviceHub,private val clock:DetachedCoreClock,private val driver:DetachedCoreDriver,
        private val progress:(String)->Unit) {
        private var active=true
        private var bootstrapped=false
        private fun caseStage(label:String){if(bootstrapped)progress(label)}
        internal fun invalidate(){active=false}
        private fun valid(){ check(active && Looper.myLooper()===Looper.getMainLooper()) }
        val calls:List<DetachedCoreDriver.Call> get(){valid();return driver.calls}
        val generation:Long get(){valid();return hub.coffeeGeneration}
        val now:Long get(){valid();return clock.now}
        val settingState:SettingsWriteTracker.State get(){valid();return service.settingWriteState}
        val scheduleState:SleepScheduleWriteTracker.State get(){valid();return service.scheduleWriteState}
        val cupState:CupResetTracker.State get(){valid();return service.cupResetState}
        val sleepState:SleepNowTracker.State get(){valid();return service.sleepNowState}
        val recoveryKind:MachineWriteRecoveryState.Kind? get(){valid();return service.machineWriteRecoveryKind}
        val preparationState:BrewPreparation.State get(){valid();return service.brewPreparationState}
        val leverState:MachineLeverRecipeStore.State? get(){valid()
            return service.leverStore.attemptFor(hub.coffeeAddress)?.state
        }
        fun selectImmutableCurve(predicate:(CurveProfile)->Boolean):CurveProfile {
            valid()
            val library=requireNotNull(service.fixtureCurveLibrary)
            val profile=library.items.asSequence().mapNotNull { library.resolve(it.id,false,7) }
                .firstOrNull(predicate) ?: error("No matching immutable QA curve")
            service.fixtureCurveId=profile.id
            return profile
        }
        fun prepare(profile:CurveProfile):String? {valid()
            return service.prepareBrew(profile.id,profile.scaleMode,7)
        }
        fun cancelPreparation():String? {valid();return service.cancelBrewPreparation()}
        fun sendLever(profile:CurveProfile):String? {valid()
            return service.sendLeverRecipe(profile,requireNotNull(hub.coffeeAddress),
                requireNotNull(service.coffeeFirmware).toString()) {}
        }
        fun apply(change:MachineSettingChange):String? {valid();caseStage("request-setting");return service.changeMachineSetting(change)}
        fun resetCups(expected:Int):String? {valid();caseStage("request-cups");return service.resetCupCount(expected)}
        fun changeSchedule(expected:WeeklySleepSchedule,target:WeeklySleepSchedule):String? {
            valid();caseStage("request-week");return service.changeSleepSchedule(expected,target)
        }
        fun sleep():String? {valid();caseStage("request-sleep");return service.enterSleepNow()}
        fun recoveryChoices():List<CanonicalMachineOperationBroker.RecoveryChoice>{valid();return service.splitRecoveryChoices}
        fun recoveryMessage(choice: CanonicalMachineOperationBroker.RecoveryChoice): Int {
            valid(); return service.splitRecoveryMessage(choice)
        }
        fun observation(choice:CanonicalMachineOperationBroker.RecoveryChoice):SplitObservation? {
            valid();return service.splitObservation(choice)
        }
        fun resolve(observed:SplitObservation):Boolean {valid();caseStage("resolve-device-report");return service.resolveSplitObservation(observed)}
        val splitActive:Boolean get(){valid();return service.machineOperations?.splitOwned==true}
        fun acknowledge(){valid();service.acknowledgeManualSafety()}
        fun observe(bytes:ByteArray,capturedAt:Long=clock.now,generation:Long=this.generation) {
            valid();caseStage("case-observe");require(bytes.size in 1..64 && capturedAt in 0..clock.now)
            val opcode=bytes[0].toInt() and 255
            require(opcode in setOf(0x40,0x83) || opcode==0x80 && service.fixtureShotEffects!=null && bytes.size==13)
            hub.observeDetachedCoffee(generation,KnownGatt.coffeeNotify,bytes,capturedAt)
            watchShotIfIsolated()
        }
        fun complete(call:DetachedCoreDriver.Call=calls.last(),result:OperationResult=OperationResult.Success()) {
            valid();caseStage("case-transport-complete");require(call in calls);hub.completeDetachedCoffee(call.generation,call.token,result);watchShotIfIsolated()
        }
        fun advance(deltaMs:Long) {valid();caseStage("case-advance");clock.advance(deltaMs,hub::tickDetached);watchShotIfIsolated()}
        private fun watchShotIfIsolated(){if(service.fixtureShotEffects!=null)service.watchShot.run()}
        val liveFrame:HoyiMessage? get(){valid()
            val current=service.snapshot
            return LiveTelemetry.machine(current.coffee,current.coffeeState,current.coffeeAt,clock.now)
        }
        fun renderSettingsSync(status:android.widget.TextView) {
            valid()
            MachineSettingsSyncView.render(status,service)
        }
        fun pollAutomaticStaleSettings() {valid();service.refreshStaleMachineSettings()}
        val settingsSyncPending:Boolean get(){valid();return service.machineSettingsSyncPending}
        fun retrySettingsFromSwitch():Boolean {valid();return service.retryStaleMachineSettings()}
        val canRetrySettingsFromSwitch:Boolean get(){valid();return service.canRetryStaleMachineSettings}
        val heatingAdmission:BoilerHeatingAdmission get(){valid()
            return BoilerHeatingAdmission.evaluate(service,service.snapshot,clock.now)
        }
        val stopPresentation:StopActionPresentation.State get(){valid()
            // The fake port is the active execution owner while open; no Android Service start is permitted.
            return StopActionPresentation.describe(service.shotState,service.snapshot.coffeeState,serviceRunning=true)
        }
        val shotState:ExtractionState get(){valid();return service.shotState}
        val needsControlAttention:Boolean get(){valid();return service.machineControlAttentionMessage!=null}
        val startEvidence:ShotStartObservation? get(){valid();return service.shotStartObservation}
        val terminalHistory:ShotHistory.Status? get(){valid();return service.fixtureShotEffects?.history?.entries?.singleOrNull()?.status}
        val syntheticSamples:Int get(){valid();return requireNotNull(service.fixtureShotEffects).persistedSampleCount}
        val historyCount:Int get(){valid();return requireNotNull(service.fixtureShotEffects).history.entries.size}
        val preparedDose:BeanPreparation.Dose? get(){valid();return requireNotNull(service.fixtureShotEffects).beans.current()}
        val associatedDoseMg:Long? get(){valid()
            val fixture=requireNotNull(service.fixtureShotEffects)
            return fixture.history.entries.lastOrNull()?.id?.let { fixture.journal.find(it)?.notes?.doseMg }
        }
        val beanBalanceMg:Long get(){valid();return requireNotNull(service.fixtureShotEffects).inventory.batches().single().balanceMg}
        fun prepareDose() {valid();requireNotNull(service.fixtureShotEffects).prepareDose()}
        fun start(profile:CurveProfile,startPermit:(()->Boolean)?=null):String? {
            valid();check(service.fixtureShotEffects!=null)
            caseStage("request-start")
            return service.startShot(profile.id,profile.scaleMode,7,startPermit).also {watchShotIfIsolated()}
        }
        fun stop(){valid();check(service.fixtureShotEffects!=null);caseStage("request-stop");service.stopShot();watchShotIfIsolated()}
        fun completeFakeHandshakeTransport() {
            valid()
            check(calls.last().operation is GattOperation.Connect)
            complete()
            progress("discover")
            check(calls.last().operation == GattOperation.Discover)
            complete(result=OperationResult.Success(listOf(
                CharacteristicInfo(KnownGatt.coffeeWrite,true,false,false,false),
                CharacteristicInfo(KnownGatt.coffeeNotify,false,false,true,false))))
            progress("subscribe")
            complete()
            progress("auth-enqueued")
            val auth=calls.last().operation as? GattOperation.Write ?: error("Expected fake authentication")
            check(auth.endpoint==KnownGatt.coffeeWrite && auth.bytes.first().toInt() and 255 == 1)
            complete()
            progress("auth-completed")
            check(service.snapshot.coffeeState!=DeviceState.READY)
        }
        fun bootstrap() {
            valid();require(calls.isEmpty())
            hub.connectCoffee("AA:BB:CC:DD:EE:01",CoffeeAuthentication(LocalDateTime.of(2026,1,1,0,0),"123456"))
            completeFakeHandshakeTransport()
            progress("fresh-83")
            observe(byteArrayOf(0x83.toByte(),1,0x13,0xfd.toByte(),92,0,125,15,53,0,25,0,0x6e))
            progress("native-idle")
            observe(byteArrayOf(0x40,0,0x24,0xbf.toByte(),0x2f,0x1c,0x77,0x0b,0,0,0,0,0,0,0,25,3,0x21,0xaf.toByte()))
            progress("ready-verified")
            check(service.snapshot.coffeeState==DeviceState.READY && service.snapshot.settings!=null)
            bootstrapped=true
            progress("case-body")
        }
    }

    companion object {
        internal class DetachedRoot private constructor(internal val path:java.io.File) {
            internal var ownerClosedSafely:Boolean=true
            companion object {
                internal fun create(cache:java.io.File)=DetachedRoot(
                    java.nio.file.Files.createTempDirectory(cache.toPath(),"openhoyi-v2-qa-").toFile())
            }
        }
        internal fun <T> withDetachedRoot(context:Context,run:(DetachedRoot)->T):T {
            check(BuildConfig.MOCK_MODE && BuildConfig.BLE_SAME_ID_QA &&
                Looper.myLooper()===Looper.getMainLooper() && context.packageName=="io.openhoyi.mobile.mock")
            val app=context.applicationContext as? MobileApplication ?: error("Fixture requires ordinary Mock resources")
            val root=DetachedRoot.create(app.cacheDir.canonicalFile)
            return try {run(root)} finally {
                if(root.ownerClosedSafely)deleteDetachedCoreRoot(root.path)
            }
        }
        internal fun <T> withDetachedCore(context:Context,allowImmutableCurves:Boolean=false,
            allowSyntheticShot:Boolean=false,ownerRoot:DetachedRoot?=null,
            progress:(String)->Unit={},run:(DetachedCorePort)->T):T {
            openDetachedCore(context,allowImmutableCurves,allowSyntheticShot,ownerRoot,progress).use { scope ->
                return run(scope.port).also { progress("cleanup") }
            }
        }
        internal class DetachedCoreScope internal constructor(val port:DetachedCorePort,
            private val retire:()->Unit):AutoCloseable {
            private var closed=false
            override fun close() {
                check(Looper.myLooper()===Looper.getMainLooper())
                if(!closed){closed=true;retire()}
            }
        }
        internal fun openDetachedCore(context:Context,allowImmutableCurves:Boolean=false,
            allowSyntheticShot:Boolean=false,ownerRoot:DetachedRoot?=null,
            progress:(String)->Unit={}):DetachedCoreScope {
            check(BuildConfig.MOCK_MODE && BuildConfig.BLE_SAME_ID_QA &&
                Looper.myLooper()===Looper.getMainLooper() && context.packageName=="io.openhoyi.mobile.mock")
            require(!allowSyntheticShot || allowImmutableCurves)
            val app=context.applicationContext as? MobileApplication ?: error("Fixture requires ordinary Mock resources")
            val cache=app.cacheDir.canonicalFile
            val fixtureRoot=ownerRoot ?: DetachedRoot.create(cache)
            check(fixtureRoot.ownerClosedSafely)
            val root=fixtureRoot.path
            check(root.canonicalFile.parentFile==cache && root.canonicalFile.name==root.name &&
                root.name.startsWith("openhoyi-v2-qa-") && root.isDirectory)
            val noBackup=java.io.File(root,"noBackup")
            check(noBackup.canonicalFile.parentFile==root.canonicalFile)
            check(noBackup.isDirectory || noBackup.mkdir())
            fixtureRoot.ownerClosedSafely=false
            val clock=DetachedCoreClock()
            var service:MobileService?=null
            var trace:TraceStore?=null
            var hub:NativeDeviceHub?=null
            var port:DetachedCorePort?=null
            fun retire() {
                port?.invalidate()
                service?.machineWriterFence?.beginDrain(retire=true)
                var safelyClosed=false
                try {
                    hub?.close()
                    safelyClosed=true
                } finally {
                    service?.hub=null
                    service?.machineWriterFence?.finishDrain(safelyClosed)
                    var leaseReleased=false
                    try {
                        service?.machineOperations?.close()
                        leaseReleased=safelyClosed
                    } finally {
                        clock.close()
                        service?.handler?.removeCallbacksAndMessages(null)
                        trace?.close()
                        val settled=trace?.awaitTermination(1,java.util.concurrent.TimeUnit.SECONDS) != false
                        // No deletion or reuse when a previous owner, pin or trace could still be active.
                        fixtureRoot.ownerClosedSafely=leaseReleased && settled
                        check(fixtureRoot.ownerClosedSafely)
                        if(ownerRoot==null)deleteDetachedCoreRoot(root)
                    }
                }
            }
            try {
                val ownerTrace=TraceStore(java.io.File(root,"trace"))
                trace=ownerTrace
                val ownerService=MobileService(detachedCore=true).also { service=it }.apply {
                    attachBaseContext(DetachedCoreContext(app.resources,root))
                    fixtureClock=clock
                    fixtureManualPresentation=ManualShotPresentationGate()
                    fixtureLeverRecipes=MachineLeverRecipeStore(object:MachineLeverRecipeStore.Storage {
                        private var synthetic:String?=null
                        override fun read():String?=synthetic
                        override fun write(value:String):Boolean {
                            check(allowImmutableCurves)
                            synthetic=value
                            return true
                        }
                    })
                    if(allowImmutableCurves) {
                        val factory=app.assets.open("factory_curves_v3.tsv").use(FactoryCurveCatalog::load)
                        val proof=app.assets.open("factory_wire_v1.tsv").use { base ->
                            app.assets.open("factory_slot_wire_v1.tsv").use { slot ->
                                FactoryWireProof.load(base,factory,slot)
                            }
                        }
                        fixtureCurveLibrary=CurveLibrary(factory,proof)
                    }
                    if(allowSyntheticShot) {
                        val effects=DetachedShotEffects(clock)
                        fixtureShotEffects=effects
                        history=effects.history
                    }
                    v2SettingEvidence=true
                    splitAdmissionEnabled=true
                    initializePinnedMachineOperations()
                    check(machineOperations?.canStartHub==true)
                    logs=ownerTrace
                }
                val driver=DetachedCoreDriver()
                val owner=NativeDeviceHub(ownerService.applicationContext,automaticAllowed={false},
                    onState=ownerService::onDeviceState,onCoffeeTimed=ownerService::onCoffeeFrame,
                    legacyVerifiedStartFrames=ownerService.fixtureCurveLibrary?.legacyVerifiedStartFrames.orEmpty(),
                    trackCoffeeDelivery=true,detachedDrivers=detachedDrivers(driver,clock))
                hub=owner
                ownerService.hub=owner
                val bound=DetachedCorePort(ownerService,owner,clock,driver,progress)
                port=bound
                return DetachedCoreScope(bound,::retire)
            } catch(failure:Throwable) {
                try {retire()} catch(cleanup:Throwable) {
                    if(failure!==cleanup)failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
        const val STOP = "io.openhoyi.mobile.STOP"
        const val CANCEL_PREHEAT = "io.openhoyi.mobile.CANCEL_PREHEAT"
        const val AUTO_SCALE = "io.openhoyi.mobile.AUTO_SCALE"
        const val AUTO_KNOWN_DEVICES = "io.openhoyi.mobile.AUTO_KNOWN_DEVICES"
        const val SYNC_KEEPALIVE = "io.openhoyi.mobile.SYNC_KEEPALIVE"
        const val SYNC_RELEASE = "io.openhoyi.mobile.SYNC_RELEASE"
        const val TAG = "OpenHoyiMobile"
        private const val CHANNEL = "connections"
        private const val SYNC_CHANNEL = "beanshelf_sync_keepalive"
        private const val SAFETY_CHANNEL = "shot_safety"
        private const val PREHEAT_CHANNEL = "studio_preheat"
        private const val SAFETY_NOTIFICATION = 2
        private const val PREHEAT_NOTIFICATION = 3
        fun hasRememberedCoffee(context:Context):Boolean {
            val prefs = context.getSharedPreferences("devices", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("coffeeAutoEnabled", true) || prefs.getString("coffee", null).isNullOrBlank()) return false
            val app = context.applicationContext as? MobileApplication
            val suppressed = app?.autoConnectOrNull?.paused(DeviceRole.COFFEE) ?: run {
                val sessionPrefs = context.getSharedPreferences(DeviceAutoConnectSessionStore.PREFERENCES, Context.MODE_PRIVATE)
                if (sessionPrefs.contains(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED)) {
                    sessionPrefs.getBoolean(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED, false)
                } else {
                    prefs.getBoolean(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED, false)
                }
            }
            return !suppressed
        }
    }
}

internal fun hasNewStandbyCompanionBaseline(
    priorSource: CoffeeReadbackSource?,
    observed: Settings,
    baseline: io.openhoyi.session.NativeCoffeeSample<Settings>?,
    nowMs: Long,
): Boolean = priorSource != null && baseline != null &&
    priorSource !== baseline.cursor.source &&
    baseline.value === observed &&
    SettingsFreshness.isFresh(baseline.capturedAtMs, nowMs)
