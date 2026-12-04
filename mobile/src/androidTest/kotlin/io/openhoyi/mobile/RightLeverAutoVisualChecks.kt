package io.openhoyi.mobile

import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.session.PassiveShotDetector
import io.openhoyi.session.RightLeverAutoController
import java.io.File

/** Mock-only visual probe for right-lever auto extraction and mismatch notice UI; restores all in-memory state. */
internal class RightLeverAutoVisualChecks(private val test: Instrumentation) {
    fun run(prefix: String = "tablet") {
        check(BuildConfig.MOCK_MODE && test.targetContext.packageName == "io.openhoyi.mobile.mock")
        val host = MainPageTestHost.launch(test, extraction = true, timeoutMs = 10_000)
        val fragment = host.active("extraction") as ExtractionFragment
        fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun main(action: () -> Unit) = BoundedInstrumentationMain.run("right-lever visual check", 5_000, action)

        val deadline = SystemClock.elapsedRealtime() + 5_000
        var service: MobileService? = null
        while (service == null && SystemClock.elapsedRealtime() < deadline) {
            main { service = field(fragment, "service").get(fragment) as? MobileService }
            if (service == null) SystemClock.sleep(30)
        }
        val owner = checkNotNull(service)
        val seriesField = field(owner, "series")
        val passiveField = field(owner, "passiveShot")
        val rightLeverField = field(owner, "rightLeverAuto")
        val rightLeverSnapshotField = field(owner, "rightLeverAutoSnapshot")
        val targetField = field(owner, "activeShotTargetHundredthsGram")
        val previousSeries = seriesField.get(owner)
        val previousPassive = passiveField.get(owner)
        val previousRightLever = rightLeverField.get(owner)
        val previousRightLeverSnapshot = rightLeverSnapshotField.get(owner)
        val previousTarget = targetField.get(owner)

        val handler = field(fragment, "handler").get(fragment) as Handler
        val refresh = field(fragment, "refresh").get(fragment) as Runnable
        val render = fragment.javaClass.getDeclaredMethod("render").apply { isAccessible = true }
        val folder = File(test.targetContext.getExternalFilesDir(null), "right-lever-visual").apply { mkdirs() }

        fun capture(name: String) {
            val frames = NativeWindowFrameEvidence(test)
            frames.committedFrame(host.activity.window.decorView)
            frames.committedFrame(host.activity.window.decorView)
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                File(folder, "${prefix}-${name}.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally {
                bitmap.recycle()
            }
        }

        fun buildSeries(shotId: String, curveId: String): ShotSeries {
            val fixture = ShotSeries().apply {
                begin(shotId, 1_000L, curveId, passive = true, slot = ShotHistory.RIGHT_LEVER_SLOT)
            }
            @Suppress("UNCHECKED_CAST")
            val points = field(fixture, "recorded").get(fixture) as MutableList<ShotPoint>
            val samplePressures = listOf(18, 32, 54, 76, 88, 90, 89, 88, 86, 84, 82, 80, 78, 76)
            val sampleFlows = listOf(4, 8, 12, 16, 18, 19, 20, 21, 21, 22, 22, 23, 23, 24)
            var water = 0
            var weight = 0
            samplePressures.forEachIndexed { idx, p ->
                val sec = idx + 1
                water += sampleFlows[idx]
                if (sec >= 4) weight += 165
                points.add(
                    ShotPoint(
                        elapsedMs = sec * 1_000L,
                        pressureTenthsBar = p,
                        machineFlowTenthsMlPerSecond = sampleFlows[idx],
                        waterTenthsMl = water,
                        temperatureHundredthsC = 9300 - (idx % 3) * 10,
                        weightHundredthsGram = weight,
                        scaleFlowHundredths = if (sec >= 4) 165 else 0,
                        brewing = true,
                        statusBits = 0x50,
                    )
                )
            }
            field(fixture, "observedMachineElapsedSeconds").set(fixture, 14)
            return fixture
        }

        fun frame(seconds: Int, statusBits: Int, tempByte: Int) = ExtractionTelemetry(
            slotOrPhase = ShotHistory.RIGHT_LEVER_SLOT,
            elapsedSeconds = seconds,
            pressureTenthsBar = 88,
            totalWaterTenthsMl = seconds * 25,
            brewTemperatureHundredthsC = 9300,
            flowTenthsMlPerSecond = 21,
            statusBits = statusBits,
            manualStageRaw = tempByte,
            raw = ByteFrame(byteArrayOf()),
        )

        val expectedHex = "08805d" + "00".repeat(17) // pressureLogic=true (0x80), variableFlow=false, temp=93 (0x5d)
        val snapshot = MachineLeverRecipeStore.Snapshot(
            address = "00:11:22:33:44:55",
            curveId = "factory-v3-001",
            name = "Espresso深烘",
            frameHex = expectedHex,
            createdAtMs = 1_000L,
            firmware = "1.1.4",
            targetHundredthsGram = 3600,
            compensationHundredthsGram = 100,
        )
        val expectation = checkNotNull(
            RightLeverAutoController.SnapshotExpectation.fromStoredFrameHex(expectedHex, 3600, 100)
        )

        try {
            // Scene 1: Right-lever auto extraction — matched with OpenHOYI saved recipe
            main {
                handler.removeCallbacks(refresh)
                val detector = PassiveShotDetector().apply {
                    observe(frame(1, 0x50, 93), 1_000L, appShotInProgress = false)
                    observe(frame(2, 0x50, 93), 1_500L, appShotInProgress = false)
                }
                val controller = RightLeverAutoController().apply {
                    begin("visual-lever-matched", 1_000L, expectation)
                    observeMachineFrame(frame(1, 0x50, 93), 1_000L)
                    observeMachineFrame(frame(2, 0x50, 93), 1_500L)
                }
                passiveField.set(owner, detector)
                rightLeverField.set(owner, controller)
                rightLeverSnapshotField.set(owner, snapshot)
                targetField.set(owner, 3600)
                seriesField.set(owner, buildSeries("visual-lever-matched", snapshot.curveId))
                render.invoke(fragment)

                val identity = field(fragment, "compactIdentity").get(fragment) as TextView
                val clock = field(fragment, "compactClock").get(fragment) as TextView
                val banner = field(fragment, "rightLeverMismatchBanner").get(fragment) as LinearLayout
                val stop = field(fragment, "stop").get(fragment) as Button
                check(identity.text.toString() == host.activity.getString(R.string.lever_auto_named, snapshot.name)) {
                    "Unexpected matched title: ${identity.text}"
                }
                check(clock.text.toString() == host.activity.getString(
                    ExtractionStartObservationPresentation.stateLabel(io.openhoyi.session.ExtractionState.RUNNING)
                )) {
                    "Unexpected right-lever clock label: ${clock.text}"
                }
                check(banner.visibility == View.GONE) { "Banner must be hidden when recipe matches" }
                check(stop.visibility == View.VISIBLE) { "Red stop button must be visible for right-lever shot" }
            }
            capture("extraction-matched")

            // Scene 2: Right-lever auto extraction — mismatched (live 88C vs saved 93C)
            main {
                val detector = PassiveShotDetector().apply {
                    observe(frame(1, 0x50, 88), 1_000L, appShotInProgress = false)
                    observe(frame(2, 0x50, 88), 1_500L, appShotInProgress = false)
                }
                val controller = RightLeverAutoController().apply {
                    begin("visual-lever-mismatch", 1_000L, expectation)
                    observeMachineFrame(frame(1, 0x50, 88), 1_000L)
                    observeMachineFrame(frame(2, 0x50, 88), 1_500L)
                }
                check(controller.mismatch == RightLeverAutoController.MismatchReason.TEMPERATURE)
                passiveField.set(owner, detector)
                rightLeverField.set(owner, controller)
                rightLeverSnapshotField.set(owner, null)
                targetField.set(owner, null)
                seriesField.set(owner, buildSeries("visual-lever-mismatch", ShotHistory.LEVER_AUTO_CURVE_ID))
                render.invoke(fragment)

                val identity = field(fragment, "compactIdentity").get(fragment) as TextView
                val banner = field(fragment, "rightLeverMismatchBanner").get(fragment) as LinearLayout
                val stop = field(fragment, "stop").get(fragment) as Button
                check(identity.text.toString() == host.activity.getString(R.string.lever_auto_label)) {
                    "Expected generic fallback title, got: ${identity.text}"
                }
                check(banner.visibility == View.VISIBLE) { "Persistent mismatch banner must be visible" }
                check(stop.visibility == View.VISIBLE) { "Red stop button must remain visible on mismatch" }
            }
            capture("extraction-mismatch")

            // Scene 3: After clicking "知道了" on the banner for this shot
            main {
                val banner = field(fragment, "rightLeverMismatchBanner").get(fragment) as LinearLayout
                val dismiss = banner.getChildAt(1) as Button
                dismiss.performClick()
                render.invoke(fragment)
                check(banner.visibility == View.GONE) { "Banner must stay dismissed for the same shot" }
                val stop = field(fragment, "stop").get(fragment) as Button
                check(stop.visibility == View.VISIBLE)
            }
            capture("extraction-mismatch-dismissed")

            // Scene 4: Verify navigation is locked during active extraction and unlocks immediately after end
            main {
                host.activity.syncExtractionNavigationLock()
                check(host.activity.extractionNavigationLocked) { "Navigation must lock during active extraction" }
                host.activity.select(TaskDestination.BREW)
                host.activity.onBackPressedDispatcher.onBackPressed()
                check(host.activity.supportFragmentManager.primaryNavigationFragment === fragment) {
                    "Must remain anchored on ExtractionFragment while extraction is active"
                }
            }
            capture("extraction-nav-locked")
            main {
                passiveField.set(owner, previousPassive)
                rightLeverField.set(owner, previousRightLever)
                host.activity.syncExtractionNavigationLock()
                check(!host.activity.extractionNavigationLocked) { "Navigation must unlock immediately once extraction ends" }
                host.activity.select(TaskDestination.BREW)
            }
            SystemClock.sleep(200)
            main {
                check(host.activity.supportFragmentManager.primaryNavigationFragment is HomeFragment) {
                    "Unlocked navigation must switch back to HomeFragment"
                }
            }
        } finally {
            main {
                seriesField.set(owner, previousSeries)
                passiveField.set(owner, previousPassive)
                rightLeverField.set(owner, previousRightLever)
                rightLeverSnapshotField.set(owner, previousRightLeverSnapshot)
                targetField.set(owner, previousTarget)
                handler.removeCallbacks(refresh)
                handler.post(refresh)
                host.activity.finish()
            }
        }
    }
}
