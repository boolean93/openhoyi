package io.openhoyi.mobile

import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.HoyiMessage
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.AutoConnectTiming
import io.openhoyi.session.CoffeeAlarmPolicy
import io.openhoyi.session.DeviceConnectionGate
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.StandaloneTare
import io.openhoyi.session.TelemetryFreshness

internal enum class OpenMcpDeviceKind(val wire: String) {
    COFFEE("coffee"),
    SCALE("scale"),
    LABEL_PRINTER("label_printer"),
    RECEIPT_PRINTER("receipt_printer");

    companion object {
        fun fromWire(value: String?): OpenMcpDeviceKind? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }

        val ALL_WIRES: List<String> = entries.map { it.wire }
    }
}

internal data class OpenMcpDeviceSnapshot(
    val serviceAvailable: Boolean = false,
    val mockMode: Boolean = false,
    val coffeeState: DeviceState = DeviceState.DISCONNECTED,
    val scaleState: DeviceState = DeviceState.DISCONNECTED,
    val coffeeAutoReconnectPaused: Boolean = false,
    val scaleAutoReconnectPaused: Boolean = false,
    val coffeeTelemetry: HoyiMessage? = null,
    val coffeeTelemetryAtMs: Long? = null,
    val nowMonotonicMs: Long = 0L,
    val shotState: ExtractionState = ExtractionState.IDLE,
    val manualShotActive: Boolean = false,
    val scalePreflight: Boolean = false,
    val sequenceActive: Boolean = false,
    val targetWeightActive: Boolean = false,
    val preheatActive: Boolean = false,
    val tareState: StandaloneTare.State = StandaloneTare.State.IDLE,
    val cupResetBusy: Boolean = false,
    val scheduleBusy: Boolean = false,
    val splitWriteOwned: Boolean = false,
    val settingWriteState: SettingsWriteTracker.State = SettingsWriteTracker.State.IDLE,
    val sleepNowState: SleepNowTracker.State = SleepNowTracker.State.IDLE,
    val machineControlSafetyMessage: String? = null,
    val settingWriteUnresolved: Boolean = false,
    val sleepNowUnresolved: Boolean = false,
    val sleepSupported: Boolean = true,
)

internal sealed class OpenMcpDisconnectOutcome {
    data class Disconnected(
        val device: OpenMcpDeviceKind,
        val previousState: String,
        val currentState: String,
        val autoReconnectPaused: Boolean,
        val autoReconnectPauseMs: Long?,
        val message: String,
    ) : OpenMcpDisconnectOutcome()

    data class AlreadyDisconnected(
        val device: OpenMcpDeviceKind,
        val autoReconnectPaused: Boolean,
        val message: String,
    ) : OpenMcpDisconnectOutcome()

    data class NoPersistentConnection(
        val device: OpenMcpDeviceKind,
        val message: String,
    ) : OpenMcpDisconnectOutcome()

    data class Rejected(
        val device: OpenMcpDeviceKind,
        val reason: String,
        val message: String,
        val extractionState: String? = null,
        val deviceState: String? = null,
    ) : OpenMcpDisconnectOutcome()
}

internal sealed class OpenMcpSleepOutcome {
    data class SleepRequested(
        val sleepNowState: String,
        val coffeeState: String,
        val message: String,
    ) : OpenMcpSleepOutcome()

    data class AlreadyAsleep(
        val coffeeState: String,
        val message: String,
    ) : OpenMcpSleepOutcome()

    data class Rejected(
        val reason: String,
        val message: String,
        val coffeeState: String? = null,
        val extractionState: String? = null,
        val alarmBits: Int? = null,
        val firstBlockingAlarmBit: Int? = null,
        val sleepNowState: String? = null,
    ) : OpenMcpSleepOutcome()
}

internal sealed class McpLabelDisconnectResult {
    data object Disconnected : McpLabelDisconnectResult()
    data object AlreadyDisconnected : McpLabelDisconnectResult()
    data object PrintInProgress : McpLabelDisconnectResult()
    data object ConnectingInProgress : McpLabelDisconnectResult()
    data class Failed(val message: String) : McpLabelDisconnectResult()
}

internal interface OpenMcpDeviceController {
    fun disconnectDevice(device: OpenMcpDeviceKind): OpenMcpDisconnectOutcome
    fun sleepCoffeeMachine(): OpenMcpSleepOutcome
}

internal object UnavailableOpenMcpDeviceController : OpenMcpDeviceController {
    override fun disconnectDevice(device: OpenMcpDeviceKind): OpenMcpDisconnectOutcome =
        when (device) {
            OpenMcpDeviceKind.RECEIPT_PRINTER -> OpenMcpDisconnectOutcome.NoPersistentConnection(
                device = device,
                message = "Thermal receipt printers use an ephemeral Bluetooth Classic SPP socket per print job and close immediately after printing; no persistent connection is held.",
            )
            else -> OpenMcpDisconnectOutcome.AlreadyDisconnected(
                device = device,
                autoReconnectPaused = false,
                message = "Device '${device.wire}' is already disconnected (mobile device service is not active).",
            )
        }

    override fun sleepCoffeeMachine(): OpenMcpSleepOutcome = OpenMcpSleepOutcome.Rejected(
        reason = "service_unavailable",
        message = "Mobile device service is not running; coffee machine is not connected.",
    )
}

/**
 * Pure Kotlin safety gate & orchestration layer for MCP device disconnect and coffee machine sleep.
 * Strictly reuses MobileService's existing manual-disconnect (with auto-reconnect pause) and
 * idle sleep-now pathways without introducing any new BLE opcodes or bypassing safety gates.
 */
internal class GatedOpenMcpDeviceController(
    private val snapshotProvider: () -> OpenMcpDeviceSnapshot,
    private val disconnectCoffeeAction: () -> Boolean,
    private val disconnectScaleAction: () -> Boolean,
    private val sleepCoffeeAction: () -> String?,
    private val disconnectLabelPrinterAction: () -> McpLabelDisconnectResult,
    private val postSleepStateProvider: () -> SleepNowTracker.State = { snapshotProvider().sleepNowState },
) : OpenMcpDeviceController {

    override fun disconnectDevice(device: OpenMcpDeviceKind): OpenMcpDisconnectOutcome = when (device) {
        OpenMcpDeviceKind.RECEIPT_PRINTER -> OpenMcpDisconnectOutcome.NoPersistentConnection(
            device = device,
            message = "Thermal receipt printers use an ephemeral Bluetooth Classic SPP socket per print job and close immediately after printing; no persistent connection is held.",
        )
        OpenMcpDeviceKind.LABEL_PRINTER -> disconnectLabelPrinter()
        OpenMcpDeviceKind.COFFEE -> disconnectCoffee()
        OpenMcpDeviceKind.SCALE -> disconnectScale()
    }

    private fun disconnectCoffee(): OpenMcpDisconnectOutcome {
        val snap = snapshotProvider()
        if (!snap.serviceAvailable) {
            return OpenMcpDisconnectOutcome.AlreadyDisconnected(
                device = OpenMcpDeviceKind.COFFEE,
                autoReconnectPaused = snap.coffeeAutoReconnectPaused,
                message = "Coffee machine is already disconnected (mobile device service is not active).",
            )
        }
        if (DeviceConnectionGate.unsettled(snap.shotState) || snap.scalePreflight || snap.sequenceActive) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.COFFEE,
                reason = "extraction_active",
                message = "Refused to disconnect coffee machine while an extraction is active or unsettled (${snap.shotState.name}). Stop or settle the extraction first.",
                extractionState = snap.shotState.name,
                deviceState = snap.coffeeState.name,
            )
        }
        if (snap.manualShotActive) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.COFFEE,
                reason = "manual_extraction_active",
                message = "Refused to disconnect coffee machine while a manual/lever extraction is active.",
                extractionState = snap.shotState.name,
                deviceState = snap.coffeeState.name,
            )
        }
        if (snap.preheatActive) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.COFFEE,
                reason = "preheat_active",
                message = "Refused to disconnect coffee machine while preheating is active; cancel preheating in the app first.",
                deviceState = snap.coffeeState.name,
            )
        }
        val settingBusy = snap.settingWriteState in setOf(
            SettingsWriteTracker.State.WRITING,
            SettingsWriteTracker.State.WAITING_READBACK,
        )
        val sleepBusy = snap.sleepNowState in setOf(
            SleepNowTracker.State.WRITING,
            SleepNowTracker.State.WAITING_ASLEEP,
        )
        if (snap.cupResetBusy || snap.scheduleBusy || snap.splitWriteOwned || settingBusy || sleepBusy) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.COFFEE,
                reason = "machine_write_busy",
                message = "Refused to disconnect coffee machine while a machine write transaction is still awaiting confirmation.",
                deviceState = snap.coffeeState.name,
            )
        }
        if (snap.coffeeState == DeviceState.DISCONNECTED) {
            return OpenMcpDisconnectOutcome.AlreadyDisconnected(
                device = OpenMcpDeviceKind.COFFEE,
                autoReconnectPaused = snap.coffeeAutoReconnectPaused,
                message = "Coffee machine is already disconnected.",
            )
        }
        val prevState = snap.coffeeState.name
        val disconnected = disconnectCoffeeAction()
        if (!disconnected) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.COFFEE,
                reason = "disconnect_blocked",
                message = "Coffee machine disconnect was blocked by the device service.",
                deviceState = prevState,
            )
        }
        return OpenMcpDisconnectOutcome.Disconnected(
            device = OpenMcpDeviceKind.COFFEE,
            previousState = prevState,
            currentState = DeviceState.DISCONNECTED.name,
            autoReconnectPaused = true,
            autoReconnectPauseMs = AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS,
            message = "Disconnected coffee machine BLE link and paused automatic reconnection for 5 minutes. No hardware power/stop command was sent.",
        )
    }

    private fun disconnectScale(): OpenMcpDisconnectOutcome {
        val snap = snapshotProvider()
        if (!snap.serviceAvailable) {
            return OpenMcpDisconnectOutcome.AlreadyDisconnected(
                device = OpenMcpDeviceKind.SCALE,
                autoReconnectPaused = snap.scaleAutoReconnectPaused,
                message = "Bluetooth scale is already disconnected (mobile device service is not active).",
            )
        }
        val anyExtractionActive = !DeviceConnectionGate.mayDisconnect(snap.shotState) ||
            snap.scalePreflight ||
            snap.sequenceActive ||
            snap.manualShotActive
        if (anyExtractionActive && snap.targetWeightActive) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.SCALE,
                reason = "target_weight_extraction_active",
                message = "Refused to disconnect Bluetooth scale while a target-weight extraction depends on scale readings.",
                extractionState = snap.shotState.name,
                deviceState = snap.scaleState.name,
            )
        }
        if (!DeviceConnectionGate.mayDisconnect(snap.shotState) || snap.scalePreflight || snap.sequenceActive) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.SCALE,
                reason = "extraction_active",
                message = "Refused to disconnect Bluetooth scale while an extraction is active or unsettled (${snap.shotState.name}).",
                extractionState = snap.shotState.name,
                deviceState = snap.scaleState.name,
            )
        }
        if (snap.manualShotActive) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.SCALE,
                reason = "manual_extraction_active",
                message = "Refused to disconnect Bluetooth scale while a manual/lever extraction is active.",
                extractionState = snap.shotState.name,
                deviceState = snap.scaleState.name,
            )
        }
        if (snap.tareState in setOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO)) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.SCALE,
                reason = "tare_in_progress",
                message = "Refused to disconnect Bluetooth scale while a tare operation is in flight.",
                deviceState = snap.scaleState.name,
            )
        }
        if (snap.scaleState == DeviceState.DISCONNECTED) {
            return OpenMcpDisconnectOutcome.AlreadyDisconnected(
                device = OpenMcpDeviceKind.SCALE,
                autoReconnectPaused = snap.scaleAutoReconnectPaused,
                message = "Bluetooth scale is already disconnected.",
            )
        }
        val prevState = snap.scaleState.name
        val disconnected = disconnectScaleAction()
        if (!disconnected) {
            return OpenMcpDisconnectOutcome.Rejected(
                device = OpenMcpDeviceKind.SCALE,
                reason = "disconnect_blocked",
                message = "Bluetooth scale disconnect was blocked by the device service.",
                deviceState = prevState,
            )
        }
        return OpenMcpDisconnectOutcome.Disconnected(
            device = OpenMcpDeviceKind.SCALE,
            previousState = prevState,
            currentState = DeviceState.DISCONNECTED.name,
            autoReconnectPaused = true,
            autoReconnectPauseMs = AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS,
            message = "Disconnected Bluetooth scale BLE link and paused automatic reconnection for 5 minutes.",
        )
    }

    private fun disconnectLabelPrinter(): OpenMcpDisconnectOutcome = when (val res = disconnectLabelPrinterAction()) {
        McpLabelDisconnectResult.Disconnected -> OpenMcpDisconnectOutcome.Disconnected(
            device = OpenMcpDeviceKind.LABEL_PRINTER,
            previousState = LabelPrinterConnectionState.CONNECTED.name,
            currentState = LabelPrinterConnectionState.DISCONNECTED.name,
            autoReconnectPaused = false,
            autoReconnectPauseMs = null,
            message = "Disconnected label printer session cleanly.",
        )
        McpLabelDisconnectResult.AlreadyDisconnected -> OpenMcpDisconnectOutcome.AlreadyDisconnected(
            device = OpenMcpDeviceKind.LABEL_PRINTER,
            autoReconnectPaused = false,
            message = "Label printer is already disconnected.",
        )
        McpLabelDisconnectResult.PrintInProgress -> OpenMcpDisconnectOutcome.Rejected(
            device = OpenMcpDeviceKind.LABEL_PRINTER,
            reason = "print_in_progress",
            message = "Refused to disconnect label printer while a print job is transmitting/printing; cancel the print job in the app first to avoid wasting labels.",
            deviceState = LabelPrinterConnectionState.PRINTING.name,
        )
        McpLabelDisconnectResult.ConnectingInProgress -> OpenMcpDisconnectOutcome.Rejected(
            device = OpenMcpDeviceKind.LABEL_PRINTER,
            reason = "connecting_in_progress",
            message = "Label printer is currently connecting/handshaking; wait for connection to settle before disconnecting.",
            deviceState = LabelPrinterConnectionState.CONNECTING.name,
        )
        is McpLabelDisconnectResult.Failed -> OpenMcpDisconnectOutcome.Rejected(
            device = OpenMcpDeviceKind.LABEL_PRINTER,
            reason = "disconnect_failed",
            message = res.message,
        )
    }

    override fun sleepCoffeeMachine(): OpenMcpSleepOutcome {
        val snap = snapshotProvider()
        if (!snap.serviceAvailable) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "service_unavailable",
                message = "Mobile device service is not running; coffee machine is not connected.",
            )
        }
        if (snap.coffeeState == DeviceState.UNSUPPORTED) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "firmware_unsupported",
                message = "Coffee machine firmware/protocol is unsupported for control commands.",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (snap.coffeeState != DeviceState.READY) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "not_connected",
                message = "Coffee machine is not connected and READY (current state: ${snap.coffeeState.name}).",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (!snap.sleepSupported) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "sleep_not_supported",
                message = "Immediate sleep control is not supported by the current coffee machine session.",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (DeviceConnectionGate.unsettled(snap.shotState) || snap.scalePreflight || snap.sequenceActive) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "extraction_active",
                message = "Refused to put coffee machine to sleep while an extraction is active or unsettled (${snap.shotState.name}).",
                coffeeState = snap.coffeeState.name,
                extractionState = snap.shotState.name,
            )
        }
        if (snap.manualShotActive) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "manual_extraction_active",
                message = "Refused to put coffee machine to sleep while a manual/lever extraction is active.",
                coffeeState = snap.coffeeState.name,
                extractionState = snap.shotState.name,
            )
        }
        if (snap.preheatActive) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "preheat_active",
                message = "Refused to put coffee machine to sleep while preheating is active; cancel preheating first.",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (snap.machineControlSafetyMessage != null || snap.settingWriteUnresolved || snap.sleepNowUnresolved) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "recovery_required",
                message = snap.machineControlSafetyMessage
                    ?: "Unresolved machine write or safety recovery state requires in-app confirmation before sending sleep.",
                coffeeState = snap.coffeeState.name,
                sleepNowState = snap.sleepNowState.name,
            )
        }
        val settingBusy = snap.settingWriteState in setOf(
            SettingsWriteTracker.State.WRITING,
            SettingsWriteTracker.State.WAITING_READBACK,
        )
        if (snap.cupResetBusy || snap.scheduleBusy || snap.splitWriteOwned || settingBusy) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "machine_write_busy",
                message = "Another coffee machine write transaction is in progress; retry after it settles.",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (snap.sleepNowState in setOf(SleepNowTracker.State.WRITING, SleepNowTracker.State.WAITING_ASLEEP)) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "sleep_in_progress",
                message = "A sleep command is already in flight (${snap.sleepNowState.name}).",
                coffeeState = snap.coffeeState.name,
                sleepNowState = snap.sleepNowState.name,
            )
        }
        val telemetry = snap.coffeeTelemetry
        if (telemetry is ExtractionTelemetry) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "extraction_active",
                message = "Coffee machine is reporting active extraction telemetry; sleep is only allowed from idle.",
                coffeeState = snap.coffeeState.name,
                extractionState = snap.shotState.name,
            )
        }
        val idle = telemetry as? IdleTelemetry ?: return OpenMcpSleepOutcome.Rejected(
            reason = "not_idle",
            message = "No idle telemetry has been observed from the coffee machine yet.",
            coffeeState = snap.coffeeState.name,
        )
        val observedAt = snap.coffeeTelemetryAtMs ?: return OpenMcpSleepOutcome.Rejected(
            reason = "telemetry_stale",
            message = "Coffee machine idle telemetry timestamp is unavailable.",
            coffeeState = snap.coffeeState.name,
        )
        if (!TelemetryFreshness.isFresh(observedAt, snap.nowMonotonicMs)) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "telemetry_stale",
                message = "Coffee machine idle telemetry is stale; wait for a fresh idle frame before sleeping.",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (idle.sleepStateRaw == 1) {
            return OpenMcpSleepOutcome.AlreadyAsleep(
                coffeeState = snap.coffeeState.name,
                message = "Coffee machine is already asleep. Note: sleep does not disconnect the BLE link; call disconnect_device(device='coffee') if you also want to disconnect Bluetooth.",
            )
        }
        if (idle.sleepStateRaw != 0) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "sleep_state_unknown",
                message = "Coffee machine reported an unrecognized sleep state (${idle.sleepStateRaw}).",
                coffeeState = snap.coffeeState.name,
            )
        }
        if (!CoffeeAlarmPolicy.permitsNewControl(idle.alarmBits)) {
            val bit = CoffeeAlarmPolicy.firstBlockingBit(idle.alarmBits)
            return OpenMcpSleepOutcome.Rejected(
                reason = "blocking_alarm",
                message = "Refused to put coffee machine to sleep while a blocking machine alarm is active (alarmBits=${idle.alarmBits}, firstBlockingBit=$bit).",
                coffeeState = snap.coffeeState.name,
                alarmBits = idle.alarmBits,
                firstBlockingAlarmBit = bit,
            )
        }
        val errorMessage = sleepCoffeeAction()
        if (errorMessage != null) {
            return OpenMcpSleepOutcome.Rejected(
                reason = "sleep_rejected",
                message = errorMessage,
                coffeeState = snap.coffeeState.name,
            )
        }
        val postState = postSleepStateProvider()
        return OpenMcpSleepOutcome.SleepRequested(
            sleepNowState = postState.name,
            coffeeState = snap.coffeeState.name,
            message = "Sent immediate sleep command to the coffee machine via OpenHOYI's gated idle sleep path. Note: this only requests machine sleep and does NOT disconnect the BLE link; call disconnect_device(device='coffee') if you also want to disconnect Bluetooth.",
        )
    }
}

internal fun applyMockMcpDisconnect(
    mock: MockDeviceRuntime,
    role: DeviceRole,
    setPaused: (DeviceRole, Boolean) -> Unit,
    refresh: () -> Unit,
) {
    if (role == DeviceRole.COFFEE) {
        mock.coffeeState = DeviceState.DISCONNECTED
        mock.coffeeFailure = null
    } else {
        mock.scaleConnected = false
    }
    setPaused(role, true)
    refresh()
}

internal fun applyMockScaleReconnect(
    mock: MockDeviceRuntime,
    setPaused: (Boolean) -> Unit,
    refresh: () -> Unit,
) {
    mock.scaleConnected = true
    setPaused(false)
    refresh()
}
