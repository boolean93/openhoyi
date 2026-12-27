package io.openhoyi.mobile

import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker

/**
 * Splits downlink probe admission (requires no probe already registered/in-flight) from the
 * pre-dispatch safety recheck executed by DeviceSession.probeDownlinkReadOnly AFTER the probe
 * task has already been registered on the session.
 */
internal object CoffeeDownlinkProbeGuard {
    data class Context(
        val sameHub: Boolean,
        val sameGeneration: Boolean,
        val coffeeState: DeviceState,
        val downlinkControlUnresponsive: Boolean,
        val shotState: ExtractionState,
        val manualShotActive: Boolean,
        val brewPreparationActive: Boolean,
        val cupResetBusy: Boolean,
        val scheduleBusy: Boolean,
        val machineWriteRecoveryPending: Boolean,
        val shotRecoveryPending: Boolean,
        val sleepNowState: SleepNowTracker.State,
        val blockingSettingWriteState: SettingsWriteTracker.State,
    )

    /** Admission gate before calling probeDownlinkReadOnly (includes session idle / no active probe). */
    fun canAdmit(canProbeCoffeeDownlink: Boolean, context: Context): Boolean =
        canProbeCoffeeDownlink && canDispatch(context)

    /**
     * Pre-dispatch safety recheck evaluated right before GATT transport write.
     * Deliberately excludes "no active probe / queue idle" because this probe itself is already
     * registered on DeviceSession when GattQueue invokes beforeDispatch.
     */
    fun canDispatch(context: Context): Boolean =
        context.sameHub &&
            context.sameGeneration &&
            context.coffeeState == DeviceState.READY &&
            !context.downlinkControlUnresponsive &&
            !ShotGate.active(context.shotState) &&
            !context.manualShotActive &&
            !context.brewPreparationActive &&
            !context.cupResetBusy &&
            !context.scheduleBusy &&
            !context.machineWriteRecoveryPending &&
            !context.shotRecoveryPending &&
            context.sleepNowState !in setOf(
                SleepNowTracker.State.WRITING,
                SleepNowTracker.State.WAITING_ASLEEP,
                SleepNowTracker.State.UNKNOWN,
            ) &&
            context.blockingSettingWriteState !in setOf(
                SettingsWriteTracker.State.WRITING,
                SettingsWriteTracker.State.WAITING_READBACK,
                SettingsWriteTracker.State.UNKNOWN,
            )
}

/**
 * Display-only same-machine brew temperature compensation cache for P1 uplink-preserved mode
 * (where 0x40 telemetry continues flowing after reconnect but 0x83 settings cannot be fetched).
 * Never returns uncompensated raw temperature, never crosses device addresses, and never grants
 * control/start/preheat permits.
 */
internal class LastKnownCoffeeCompensation {
    private var address: String? = null
    private var compensationTenthsC: Int? = null

    fun record(coffeeAddress: String?, brewCompensationTenthsC: Int) {
        if (coffeeAddress.isNullOrBlank()) return
        address = coffeeAddress
        compensationTenthsC = brewCompensationTenthsC
    }

    fun forUplinkPreservedDisplay(
        coffeeAddress: String?,
        coffeeState: DeviceState,
        uplinkPreservedDownlinkFault: Boolean,
    ): Int? {
        if (!uplinkPreservedDownlinkFault || coffeeState != DeviceState.READY) return null
        val recordedAddress = address ?: return null
        if (coffeeAddress.isNullOrBlank() || !coffeeAddress.equals(recordedAddress, ignoreCase = true)) {
            return null
        }
        return compensationTenthsC
    }

    fun clear() {
        address = null
        compensationTenthsC = null
    }
}
