package io.openhoyi.mobile

import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.session.DeviceState

/** Pure guidance rules for first-time coffee machine pairing, scan troubleshooting, and auth recovery. */
internal object CoffeeConnectionGuidance {
    /** Factory default 6-digit password documented for user guidance and Mock simulation only. */
    const val FACTORY_DEFAULT_PASSWORD = "123456"

    /** Longer manual scan window gives freshly powered machines more time to advertise. */
    const val MANUAL_SCAN_DURATION_MS = 10_000L

    enum class CoffeeActionKind { CONNECT, RETRY, CONNECTING, REENTER_PASSWORD }

    enum class Prereq {
        READY,
        BLUETOOTH_UNSUPPORTED,
        MISSING_PERMISSIONS,
        LOCATION_DISABLED,
        BLUETOOTH_DISABLED,
    }

    enum class WizardStep {
        PREPARE,
        SCAN,
        PASSWORD,
        CONNECTING,
        AUTH_FAILED,
        CONNECT_FAILED,
        CONNECTED,
    }

    fun actionKind(
        state: DeviceState,
        failure: CoffeeSessionFailure?,
        hasRememberedCoffee: Boolean,
    ): CoffeeActionKind = when {
        TaskShellDeviceStatus.connecting(state) -> CoffeeActionKind.CONNECTING
        state == DeviceState.FAILED && failure == CoffeeSessionFailure.AUTH -> CoffeeActionKind.REENTER_PASSWORD
        hasRememberedCoffee -> CoffeeActionKind.RETRY
        else -> CoffeeActionKind.CONNECT
    }

    fun prereq(
        mockMode: Boolean,
        bluetoothSupported: Boolean,
        missingPermissions: Boolean,
        requiresLocationService: Boolean,
        locationEnabled: Boolean,
        bluetoothEnabled: Boolean,
    ): Prereq = when {
        mockMode -> Prereq.READY
        !bluetoothSupported -> Prereq.BLUETOOTH_UNSUPPORTED
        missingPermissions -> Prereq.MISSING_PERMISSIONS
        requiresLocationService && !locationEnabled -> Prereq.LOCATION_DISABLED
        !bluetoothEnabled -> Prereq.BLUETOOTH_DISABLED
        else -> Prereq.READY
    }

    fun shouldShowHomeBanner(
        coffeeState: DeviceState,
        hasConnectedCoffeeBefore: Boolean,
        shotActive: Boolean,
        manualShotActive: Boolean,
        hasRecoveryNotice: Boolean,
    ): Boolean = !hasConnectedCoffeeBefore &&
        coffeeState != DeviceState.READY &&
        !TaskShellDeviceStatus.connecting(coffeeState) &&
        !shotActive &&
        !manualShotActive &&
        !hasRecoveryNotice

    fun resolveWizardStep(
        prereq: Prereq,
        coffeeState: DeviceState,
        coffeeFailure: CoffeeSessionFailure?,
        selectedAddress: String?,
        enteringPassword: Boolean,
        connectionAttempted: Boolean,
    ): WizardStep = when {
        coffeeState == DeviceState.READY -> WizardStep.CONNECTED
        prereq != Prereq.READY -> WizardStep.PREPARE
        TaskShellDeviceStatus.connecting(coffeeState) -> WizardStep.CONNECTING
        enteringPassword && selectedAddress != null -> WizardStep.PASSWORD
        connectionAttempted && coffeeState == DeviceState.FAILED && coffeeFailure == CoffeeSessionFailure.AUTH ->
            WizardStep.AUTH_FAILED
        connectionAttempted && coffeeState == DeviceState.FAILED -> WizardStep.CONNECT_FAILED
        else -> WizardStep.SCAN
    }
}
