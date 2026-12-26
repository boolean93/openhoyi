package io.openhoyi.mobile

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import io.openhoyi.protocol.CoffeeCommands
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.DeviceState
import io.openhoyi.session.MachineWriteRecoveryState
import io.openhoyi.session.SettingsWriteTracker
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** End-to-end preheat cancel & in-place recovery verification against the real Unicorn STM32F103 firmware VM. */
internal class PreheatCancelVmChecks(private val test: Instrumentation) {
    private fun onMain(action: () -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        test.runOnMainSync {
            try {
                action()
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        failure.get()?.let { throw it }
    }

    private fun await(stage: String, timeoutMs: Long = 15_000L, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            var ok = false
            onMain { ok = predicate() }
            if (ok) return
            SystemClock.sleep(50)
        }
        error("PreheatCancelVmChecks timeout at stage: $stage")
    }

    fun run(): String {
        val context = test.targetContext
        val app = context.applicationContext as MobileApplication
        check(BuildConfig.MOCK_MODE && context.packageName == "io.openhoyi.mobile.mock")

        val vmStoreClass = Class.forName("io.openhoyi.mobile.FirmwareVmStore")
        val vmStore = vmStoreClass.getDeclaredField("INSTANCE").get(null)
        val hasFirmware = vmStoreClass.getDeclaredMethod("hasFirmware", Context::class.java)
            .invoke(vmStore, context) as Boolean
        check(hasFirmware) { "Firmware VM .bin not present in files/firmware_vm/firmware.bin" }

        val vmPrefs = context.getSharedPreferences("mock_firmware_vm", Context.MODE_PRIVATE)
        val savedVmPrefs = vmPrefs.all.toMap()
        val safetyPrefNames = listOf("machine_write_safety", "shot_safety")
        val savedSafetyPrefs = safetyPrefNames.associateWith {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap()
        }
        val eepromFile = vmStoreClass.getDeclaredMethod("eepromFile", Context::class.java)
            .invoke(vmStore, context) as File
        val savedEepromBytes = if (eepromFile.isFile) eepromFile.readBytes() else null
        val pendingMachineWriteFile = File(context.noBackupFilesDir, "pending_machine_write.json")
        val savedPendingMachineWriteBytes = if (pendingMachineWriteFile.isFile) pendingMachineWriteFile.readBytes() else null
        val pendingShotFile = File(context.noBackupFilesDir, "pending_shot.json")
        val savedPendingShotBytes = if (pendingShotFile.isFile) pendingShotFile.readBytes() else null
        val curvesPrefs = context.getSharedPreferences("curves", Context.MODE_PRIVATE)
        val hadSelectedCurve = curvesPrefs.contains("selected")
        val savedSelectedCurve = curvesPrefs.getString("selected", null)

        val vmPresetClass = Class.forName("io.openhoyi.mobile.FirmwareVmPreset")
        val normalPreset = vmPresetClass.enumConstants!!.first { (it as Enum<*>).name == "CONFIGURED_NORMAL" }
        val holderClass = Class.forName("io.openhoyi.mobile.FirmwareVmSessionHolder")
        val holder = holderClass.getDeclaredField("INSTANCE").get(null)
        val coffeeDriverMethod = holderClass.getDeclaredMethod("getCoffeeDriver")
        val driverClass = Class.forName("io.openhoyi.mobile.FirmwareVmCoffeeDriver")
        val recentWireMethod = driverClass.getDeclaredMethod("recentWireEntries")
        val setUnknownMethod = driverClass.getDeclaredMethod("setUnknownNextWrites", Boolean::class.javaPrimitiveType)
        val wireEntryClass = Class.forName("io.openhoyi.mobile.FirmwareVmWireEntry")
        val entryDir = wireEntryClass.getDeclaredMethod("getDirection")
        val entryHex = wireEntryClass.getDeclaredMethod("getHex")

        fun wireEntries(): List<Pair<String, String>> {
            val driver = coffeeDriverMethod.invoke(holder) ?: return emptyList()
            @Suppress("UNCHECKED_CAST")
            val list = recentWireMethod.invoke(driver) as List<Any>
            return list.map { (entryDir.invoke(it) as String) to (entryHex.invoke(it) as String) }
        }

        val directory = File(context.getExternalFilesDir(null), "preheat-cancel-vm").apply {
            check(mkdirs() || isDirectory)
        }
        fun capture(name: String) {
            SystemClock.sleep(300)
            val image = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                File(directory, "$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                image.recycle()
            }
        }

        var host: MainActivity? = null
        try {
            onMain { context.stopService(Intent(context, MobileService::class.java)) }
            MockFirmwareVm.releaseDrivers()
            SystemClock.sleep(300L)

            safetyPrefNames.forEach { name ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
            if (pendingMachineWriteFile.isFile) pendingMachineWriteFile.delete()
            if (pendingShotFile.isFile) pendingShotFile.delete()
            vmStoreClass.getDeclaredMethod("setPreset", Context::class.java, vmPresetClass)
                .invoke(vmStore, context, normalPreset)
            vmStoreClass.getDeclaredMethod("setEnabled", Context::class.java, Boolean::class.javaPrimitiveType)
                .invoke(vmStore, context, true)

            val page = MainPageTestHost.launch(test, timeoutMs = 15_000L)
            val activity = page.activity
            host = activity

            await("vm-service-ready", 20_000L) {
                val s = activity.currentService
                s != null && s.running && s.isFirmwareVmActive &&
                    s.snapshot.coffeeState == DeviceState.READY &&
                    s.snapshot.scaleState == DeviceState.READY &&
                    s.snapshot.settings != null &&
                    s.machineBrewSettingsAvailable &&
                    s.snapshot.coffee is IdleTelemetry &&
                    s.currentCorrectedBrewTemperature() != null
            }

            val service = checkNotNull(activity.currentService)

            // Ensure Studio mode on real STM32 1.1.4 firmware.
            var alreadyStudio = false
            onMain { alreadyStudio = (service.snapshot.settings?.flags ?: 0) and 0x04 == 0x04 }
            if (!alreadyStudio) {
                onMain {
                    val err = service.changeMachineSetting(MachineSettingChange.RunMode(studio = true))
                    check(err == null) { "Failed to switch VM to Studio mode: $err" }
                }
                await("vm-studio-mode-confirmed", 10_000L) {
                    service.settingWriteState == SettingsWriteTracker.State.CONFIRMED &&
                        (service.snapshot.settings?.flags ?: 0) and 0x04 == 0x04
                }
            }

            // Pick a validated curve whose target temperature differs from current corrected temp by >= 2 C (and <= 96 C for 1.1.4).
            var currentTempHundredths = 0
            onMain { currentTempHundredths = requireNotNull(service.currentCorrectedBrewTemperature()) }
            val scaleReady = service.snapshot.scaleState == DeviceState.READY
            val candidates = app.curves.items.asSequence()
                .mapNotNull { app.curves.resolve(it.id, scaleReady, 7) }
                .filter { app.curves.validated(it) && it.temperatureC in 75..96 }
                .toList()
            val selectedProfile = candidates.firstOrNull {
                !BrewPreparation.isAtTarget(currentTempHundredths, it.temperatureC) &&
                    abs(currentTempHundredths / 100 - it.temperatureC) >= 2
            } ?: error("No suitable curve with >= 2C difference from ${currentTempHundredths / 100.0}C among ${candidates.map { it.temperatureC }}")

            val expectedStartHex = CoffeeCommands.brewWait(selectedProfile.temperatureC).frame.toByteArray()
                .joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
            val expectedCancelHex = CoffeeCommands.brewWait(0).frame.toByteArray()
                .joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

            onMain {
                check(curvesPrefs.edit().putString("selected", selectedProfile.id).commit())
                activity.showExtraction()
            }
            SystemClock.sleep(400L)

            // 1) Normal manual preheat -> real 0x11 <target> -> cancel -> real 0x11 0x00 -> auto-cleared to IDLE.
            onMain {
                val err = service.prepareBrew(selectedProfile.id, selectedProfile.scaleMode, 7)
                check(err == null) { "VM prepareBrew rejected: $err" }
            }
            await("vm-preheat-waiting", 10_000L) {
                service.brewPreparationState == BrewPreparation.State.WAITING_TEMP &&
                    service.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT
            }
            capture("01-vm-preheating")

            val wiresBeforeCancel = wireEntries()
            check(wiresBeforeCancel.any { it.first == "RX" && it.second == expectedStartHex }) {
                "STM32 VM did not receive expected preheat frame $expectedStartHex; wires=$wiresBeforeCancel"
            }

            onMain {
                val err = service.cancelBrewPreparation()
                check(err == null) { "VM cancelBrewPreparation rejected: $err" }
            }
            await("vm-manual-cancel-auto-cleared", 10_000L) {
                service.brewPreparationState == BrewPreparation.State.IDLE &&
                    service.machineWriteRecoveryKind == null &&
                    service.machineControlSafetyMessage == null
            }
            onMain {
                val msg = service.snapshot.messageForDisplay { id, args -> context.getString(id, *args) }
                check(msg == context.getString(R.string.service_shot_cancel_done)) {
                    "Unexpected cancel message: $msg"
                }
                val banner = page.active("extraction").requireView()
                    .findViewWithTag<View>("product/extraction/preheat-recovery")
                check(banner != null && banner.visibility == View.GONE) {
                    "Preheat recovery banner should be hidden after clean cancel"
                }
            }
            val wiresAfterCancel = wireEntries()
            check(wiresAfterCancel.any { it.first == "RX" && it.second == expectedCancelHex }) {
                "STM32 VM did not receive expected cancel frame $expectedCancelHex; wires=$wiresAfterCancel"
            }
            capture("02-vm-cancelled-extraction")

            onMain { activity.select(TaskDestination.BREW) }
            SystemClock.sleep(400L)
            capture("03-vm-cancelled-home")

            // 2) Cross-page P0-3 auto-preheat via useCurve -> switching tabs keeps preheat active!
            onMain { activity.useCurve(selectedProfile.id) }
            await("vm-auto-preheat-waiting", 10_000L) {
                service.brewPreparationState == BrewPreparation.State.WAITING_TEMP &&
                    service.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT
            }
            onMain { activity.select(TaskDestination.BREW) }
            SystemClock.sleep(500L)
            onMain {
                check(service.brewPreparationState == BrewPreparation.State.WAITING_TEMP) {
                    "P0-3: switching to Home tab must NOT cancel preheat, got ${service.brewPreparationState}"
                }
                activity.select(TaskDestination.BEANS)
            }
            SystemClock.sleep(400L)
            onMain {
                check(service.brewPreparationState == BrewPreparation.State.WAITING_TEMP) {
                    "P0-3: switching to Beans tab must NOT cancel preheat, got ${service.brewPreparationState}"
                }
            }
            capture("03b-vm-cross-tab-retained")

            // 2b) Different-target curve switch: serial cancel (0x11 0x00) -> setBrewWait(newTarget) with zero race error!
            val secondProfile = candidates.firstOrNull {
                it.id != selectedProfile.id &&
                    it.temperatureC != selectedProfile.temperatureC &&
                    !BrewPreparation.isAtTarget(currentTempHundredths, it.temperatureC) &&
                    abs(currentTempHundredths / 100 - it.temperatureC) >= 2
            }
            var differentTargetSwitched = false
            var secondStartHex = ""
            if (secondProfile != null) {
                secondStartHex = CoffeeCommands.brewWait(secondProfile.temperatureC).frame.toByteArray()
                    .joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                onMain { activity.useCurve(secondProfile.id) }
                await("vm-different-target-serial-takeover", 12_000L) {
                    service.brewPreparationState == BrewPreparation.State.WAITING_TEMP &&
                        service.brewPreparationTargetC == secondProfile.temperatureC &&
                        service.brewPreparationProfileId == secondProfile.id
                }
                val wiresAfterSwitch = wireEntries()
                check(wiresAfterSwitch.any { it.first == "RX" && it.second == secondStartHex }) {
                    "STM32 VM did not receive second target preheat frame $secondStartHex; wires=$wiresAfterSwitch"
                }
                differentTargetSwitched = true
            }

            // 2c) Background 3-minute safety grace timeout -> sends 0x11 0x00 and stops heating safely.
            val savedGraceMs = service.preheatBackgroundGraceMs
            try {
                onMain {
                    service.preheatBackgroundGraceMs = 450L
                    app.visibility.interactive(false)
                }
                await("vm-background-grace-stop", 10_000L) {
                    service.brewPreparationState == BrewPreparation.State.IDLE &&
                        service.machineWriteRecoveryKind == null &&
                        service.preheatNotificationStateForTest == StudioPreheatBackgroundGuard.NotificationState.STOPPED_BY_GRACE
                }
            } finally {
                onMain {
                    service.preheatBackgroundGraceMs = savedGraceMs
                    app.visibility.interactive(true)
                }
            }
            SystemClock.sleep(400L)

            // 3) Fault injection: unknownNextWrites = true -> cancel returns Unknown -> retains BREW_WAIT + Dynamic Island P2 capsule on Extraction.
            onMain {
                check(curvesPrefs.edit().putString("selected", selectedProfile.id).commit())
                activity.showExtraction()
            }
            SystemClock.sleep(300L)
            onMain {
                val err = service.prepareBrew(selectedProfile.id, selectedProfile.scaleMode, 7)
                check(err == null) { "VM second prepareBrew rejected: $err" }
            }
            await("vm-second-preheat-waiting", 10_000L) {
                service.brewPreparationState == BrewPreparation.State.WAITING_TEMP &&
                    service.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT
            }

            val driver = requireNotNull(coffeeDriverMethod.invoke(holder))
            setUnknownMethod.invoke(driver, true)
            try {
                onMain {
                    val err = service.cancelBrewPreparation()
                    check(err == null) { "VM unknown-injected cancelBrewPreparation rejected: $err" }
                }
                await("vm-unknown-cancel-retained", 10_000L) {
                    service.brewPreparationState == BrewPreparation.State.UNKNOWN &&
                        service.machineWriteRecoveryKind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
                        service.machineControlSafetyMessage != null &&
                        service.machineWriteAcknowledgementAvailable
                }
            } finally {
                setUnknownMethod.invoke(driver, false)
            }

            await("vm-extraction-island-p2-visible", 5_000L) {
                val root = page.active("extraction").requireView()
                val oldBanner = root.findViewWithTag<View>("product/extraction/preheat-recovery")
                val island = root.findViewWithTag<View>("product/extraction/island-pill")
                oldBanner != null && oldBanner.visibility == View.GONE &&
                    island != null && island.isShown
            }
            capture("04-vm-unknown-dynamic-island-p2")

            // Wait for fresh STM32 0x40 idle report, then clear in-place via acknowledgeManualSafety.
            SystemClock.sleep(1_200L)
            onMain {
                service.acknowledgeManualSafety()
            }
            await("vm-unknown-cleared-in-place", 5_000L) {
                service.machineWriteRecoveryKind == null &&
                    service.brewPreparationState == BrewPreparation.State.IDLE &&
                    page.active("extraction").requireView()
                        .findViewWithTag<View>("product/extraction/preheat-recovery")?.visibility == View.GONE
            }
            capture("05-vm-cleared-in-place")

            // 4) Normal extraction start after preheat ready (or at target temp) on real STM32F103 1.1.4 firmware.
            val atTargetProfile = candidates.firstOrNull {
                BrewPreparation.isAtTarget(currentTempHundredths, it.temperatureC)
            }
            var extractionStartedAfterReady = false
            if (atTargetProfile != null) {
                onMain {
                    check(curvesPrefs.edit().putString("selected", atTargetProfile.id).commit())
                    activity.showExtraction()
                    val startErr = service.startShot(atTargetProfile.id, atTargetProfile.scaleMode, 7)
                    check(startErr == null) { "VM startShot after ready rejected: $startErr" }
                }
                await("vm-extraction-running", 10_000L) {
                    service.shotState == io.openhoyi.session.ExtractionState.RUNNING
                }
                onMain { service.stopShot() }
                await("vm-extraction-stopped", 12_000L) {
                    service.shotState in setOf(
                        io.openhoyi.session.ExtractionState.ENDED_OBSERVED,
                        io.openhoyi.session.ExtractionState.IDLE,
                    )
                }
                extractionStartedAfterReady = true
            }

            val summary = "PREHEAT_CANCEL_VM_CHECKS_PASSED " +
                "firmware=1.1.4 targetC=${selectedProfile.temperatureC} " +
                "startFrame=${expectedStartHex.replace(" ", "")} cancelFrame=${expectedCancelHex.replace(" ", "")} " +
                "manualCancelAutoCleared=true crossTabRetained=true " +
                "differentTargetSerialTakeover=$differentTargetSwitched secondStartFrame=${secondStartHex.replace(" ", "")} " +
                "backgroundGraceStopped=true unknownRetainedWithDynamicIslandP2=true " +
                "inPlaceClearedAfterFreshIdle=true extractionAfterReady=$extractionStartedAfterReady screenshots=6"
            test.sendStatus(0, Bundle().apply { putString("stream", "$summary\n") })
            return summary
        } finally {
            onMain { host?.finish() }
            SystemClock.sleep(300L)
            onMain {
                context.stopService(Intent(context, MobileService::class.java))
            }
            MockFirmwareVm.releaseDrivers()
            SystemClock.sleep(300L)
            vmPrefs.edit().clear().apply {
                savedVmPrefs.forEach { (k, v) ->
                    when (v) {
                        is Boolean -> putBoolean(k, v)
                        is String -> putString(k, v)
                        is Int -> putInt(k, v)
                        is Long -> putLong(k, v)
                    }
                }
            }.commit()
            savedSafetyPrefs.forEach { (name, values) ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply {
                    values.forEach { (k, v) ->
                        when (v) {
                            is Boolean -> putBoolean(k, v)
                            is String -> putString(k, v)
                            is Int -> putInt(k, v)
                            is Long -> putLong(k, v)
                        }
                    }
                }.commit()
            }
            if (savedEepromBytes != null) eepromFile.writeBytes(savedEepromBytes) else if (eepromFile.isFile) eepromFile.delete()
            if (savedPendingMachineWriteBytes != null) pendingMachineWriteFile.writeBytes(savedPendingMachineWriteBytes)
            else if (pendingMachineWriteFile.isFile) pendingMachineWriteFile.delete()
            if (savedPendingShotBytes != null) pendingShotFile.writeBytes(savedPendingShotBytes)
            else if (pendingShotFile.isFile) pendingShotFile.delete()
            curvesPrefs.edit().apply {
                if (hadSelectedCurve && savedSelectedCurve != null) putString("selected", savedSelectedCurve)
                else remove("selected")
            }.commit()
        }
    }
}
