package io.openhoyi.mobile

import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.session.DeviceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoffeeConnectionGuidanceTest {
    @Test
    fun actionKindDistinguishesFirstTimeConnectAuthFailureAndRetry() {
        assertEquals(
            CoffeeConnectionGuidance.CoffeeActionKind.CONNECT,
            CoffeeConnectionGuidance.actionKind(DeviceState.DISCONNECTED, null, hasRememberedCoffee = false),
        )
        assertEquals(
            CoffeeConnectionGuidance.CoffeeActionKind.RETRY,
            CoffeeConnectionGuidance.actionKind(DeviceState.DISCONNECTED, null, hasRememberedCoffee = true),
        )
        assertEquals(
            CoffeeConnectionGuidance.CoffeeActionKind.REENTER_PASSWORD,
            CoffeeConnectionGuidance.actionKind(DeviceState.FAILED, CoffeeSessionFailure.AUTH, hasRememberedCoffee = true),
        )
        assertEquals(
            CoffeeConnectionGuidance.CoffeeActionKind.CONNECTING,
            CoffeeConnectionGuidance.actionKind(DeviceState.SYNCHRONIZING, null, hasRememberedCoffee = true),
        )
    }

    @Test
    fun prereqDetectsEachBlockingSystemConditionInOrder() {
        assertEquals(
            CoffeeConnectionGuidance.Prereq.READY,
            CoffeeConnectionGuidance.prereq(
                mockMode = true,
                bluetoothSupported = false,
                missingPermissions = true,
                requiresLocationService = true,
                locationEnabled = false,
                bluetoothEnabled = false,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.Prereq.MISSING_PERMISSIONS,
            CoffeeConnectionGuidance.prereq(
                mockMode = false,
                bluetoothSupported = true,
                missingPermissions = true,
                requiresLocationService = true,
                locationEnabled = false,
                bluetoothEnabled = false,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.Prereq.LOCATION_DISABLED,
            CoffeeConnectionGuidance.prereq(
                mockMode = false,
                bluetoothSupported = true,
                missingPermissions = false,
                requiresLocationService = true,
                locationEnabled = false,
                bluetoothEnabled = false,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.Prereq.BLUETOOTH_DISABLED,
            CoffeeConnectionGuidance.prereq(
                mockMode = false,
                bluetoothSupported = true,
                missingPermissions = false,
                requiresLocationService = false,
                locationEnabled = false,
                bluetoothEnabled = false,
            ),
        )
    }

    @Test
    fun homeBannerShowsOnlyForFirstTimeUsersWhoNeverConnectedCoffee() {
        assertTrue(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = DeviceState.DISCONNECTED,
            hasConnectedCoffeeBefore = false,
            shotActive = false,
            manualShotActive = false,
            hasRecoveryNotice = false,
        ))
        assertFalse(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = DeviceState.DISCONNECTED,
            hasConnectedCoffeeBefore = true,
            shotActive = false,
            manualShotActive = false,
            hasRecoveryNotice = false,
        ))
        assertFalse(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = DeviceState.FAILED,
            hasConnectedCoffeeBefore = true,
            shotActive = false,
            manualShotActive = false,
            hasRecoveryNotice = false,
        ))
        assertFalse(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = DeviceState.READY,
            hasConnectedCoffeeBefore = false,
            shotActive = false,
            manualShotActive = false,
            hasRecoveryNotice = false,
        ))
        assertFalse(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = DeviceState.CONNECTING,
            hasConnectedCoffeeBefore = false,
            shotActive = false,
            manualShotActive = false,
            hasRecoveryNotice = false,
        ))
        assertFalse(CoffeeConnectionGuidance.shouldShowHomeBanner(
            coffeeState = DeviceState.DISCONNECTED,
            hasConnectedCoffeeBefore = false,
            shotActive = false,
            manualShotActive = false,
            hasRecoveryNotice = true,
        ))
    }

    @Test
    fun wizardStepProgressesThroughPrepareScanPasswordAuthFailureAndConnected() {
        assertEquals(
            CoffeeConnectionGuidance.WizardStep.PREPARE,
            CoffeeConnectionGuidance.resolveWizardStep(
                prereq = CoffeeConnectionGuidance.Prereq.BLUETOOTH_DISABLED,
                coffeeState = DeviceState.DISCONNECTED,
                coffeeFailure = null,
                selectedAddress = null,
                enteringPassword = false,
                connectionAttempted = false,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.WizardStep.SCAN,
            CoffeeConnectionGuidance.resolveWizardStep(
                prereq = CoffeeConnectionGuidance.Prereq.READY,
                coffeeState = DeviceState.DISCONNECTED,
                coffeeFailure = null,
                selectedAddress = null,
                enteringPassword = false,
                connectionAttempted = false,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.WizardStep.PASSWORD,
            CoffeeConnectionGuidance.resolveWizardStep(
                prereq = CoffeeConnectionGuidance.Prereq.READY,
                coffeeState = DeviceState.DISCONNECTED,
                coffeeFailure = null,
                selectedAddress = "02:00:00:00:00:01",
                enteringPassword = true,
                connectionAttempted = false,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.WizardStep.AUTH_FAILED,
            CoffeeConnectionGuidance.resolveWizardStep(
                prereq = CoffeeConnectionGuidance.Prereq.READY,
                coffeeState = DeviceState.FAILED,
                coffeeFailure = CoffeeSessionFailure.AUTH,
                selectedAddress = "02:00:00:00:00:01",
                enteringPassword = false,
                connectionAttempted = true,
            ),
        )
        assertEquals(
            CoffeeConnectionGuidance.WizardStep.CONNECTED,
            CoffeeConnectionGuidance.resolveWizardStep(
                prereq = CoffeeConnectionGuidance.Prereq.READY,
                coffeeState = DeviceState.READY,
                coffeeFailure = null,
                selectedAddress = "02:00:00:00:00:01",
                enteringPassword = false,
                connectionAttempted = true,
            ),
        )
    }

    @Test
    fun mockRuntimeClearsLiveReadingsWhileCoffeeIsDisconnected() {
        val runtime = MockDeviceRuntime { "" }
        assertFalse(runtime.hasPairedCoffeeOnce)
        runtime.coffeeState = DeviceState.DISCONNECTED
        runtime.coffeeFailure = null
        val disconnected = runtime.sample(1_000L)
        assertEquals(DeviceState.DISCONNECTED, disconnected.coffeeState)
        assertNull(disconnected.coffee)
        assertNull(disconnected.settings)

        runtime.coffeeState = DeviceState.FAILED
        runtime.coffeeFailure = CoffeeSessionFailure.AUTH
        val authFailed = runtime.sample(2_000L)
        assertEquals(DeviceState.FAILED, authFailed.coffeeState)
        assertEquals(CoffeeSessionFailure.AUTH, authFailed.coffeeFailure)
    }
}
