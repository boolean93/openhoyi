package io.openhoyi.mobile

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.TextView
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.ExtractionState

/** Disposable Mock app only; never connect, select or operate an appliance. */
internal class LiveShortcutWindowChecks(private val test: Instrumentation) {
    private fun main(action: () -> Unit) = BoundedInstrumentationMain.run("live shortcuts", 5000, action)

    private fun screenshot(path: java.io.File) {
        test.waitForIdleSync()
        val image = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            path.outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    fun run() {
        val context = test.targetContext
        check(BuildConfig.MOCK_MODE && context.packageName == "io.openhoyi.mobile.mock")
        val app = context.applicationContext as MobileApplication
        val presets = context.getSharedPreferences("presets", Context.MODE_PRIVATE)
        val selection = context.getSharedPreferences("curves", Context.MODE_PRIVATE)
        val options = context.getSharedPreferences(ShortcutStartPolicy.PREFERENCES, Context.MODE_PRIVATE)
        val dockPreferences = context.getSharedPreferences("extraction_dock", Context.MODE_PRIVATE)
        val original = (1..4).associateWith { presets.getString(PresetSlots.key(it), null) }
        val oldSelection = selection.getString("selected", null)
        val oldOption = options.all[ShortcutStartPolicy.DIRECT_START] as? Boolean
        val oldDockOption = dockPreferences.all["enabled"] as? Boolean
        val oldFeedback = app.feedbackPreferences.enabled
        val existingShots = app.history.entries.map { it.id }.toSet()
        val draft = CustomCurveDocument(CustomCurveDocument.newId(),
            "超长的自定义曲线名称：浅焙豆低压浸润｜慢升压到峰值｜流量收束用于不同粉量对照与手动记录",
            93, 3600, CustomCurveDocument.ControlMode.PRESSURE,
            listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)))
        val curveFixture = CustomCurveWindowFixture(app.customCurvesResult.getOrThrow())
        var activity: MainActivity? = null
        var ownedShot: String? = null
        var service: MobileService? = null
        var mock: MockDeviceRuntime? = null
        var originalSettings: io.openhoyi.protocol.Settings? = null
        var originalTemperature: Int? = null
        var ownsPreparation = false
        val runtimeField = MobileService::class.java.getDeclaredField("mock").apply { isAccessible = true }
        val settingsField = MockDeviceRuntime::class.java.getDeclaredField("settings").apply { isAccessible = true }
        val tempField = MockDeviceRuntime::class.java.getDeclaredField("brewTemperatureHundredths").apply { isAccessible = true }
        val refreshMock = MobileService::class.java.getDeclaredMethod("refreshMock", MockDeviceRuntime::class.java,
            java.lang.Long.TYPE).apply { isAccessible = true }
        val prepDialogs = ExtractionFragment::class.java.getDeclaredField("transientDialogs").apply { isAccessible = true }
        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 12000
            while (true) {
                var passed = false
                main { passed = condition() }
                if (passed) return
                check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $label" }
                SystemClock.sleep(40)
            }
        }
        fun direct(enabled: Boolean) {
            check(options.edit().putBoolean(ShortcutStartPolicy.DIRECT_START, enabled).commit())
        }
        fun bind(slot: Int, value: String) {
            check(presets.edit().putString(PresetSlots.key(slot), value).commit())
        }
        fun noBle(owner: MobileService) = check(
            MobileService::class.java.getDeclaredField("hub").apply { isAccessible = true }.get(owner) == null)
        try {
            main {
                check(app.beanPreparationResult.getOrThrow().current() == null)
                check(selection.edit().putString("selected", "factory-v3-001").commit())
                check(dockPreferences.edit().putBoolean("enabled", true).commit())
                if (oldFeedback) check(app.feedbackPreferences.setEnabled(false))
                direct(false)
                bind(1, PresetSlots.bind(draft.id))
                bind(2, PresetSlots.EMPTY)
                bind(3, "draft-test-missing")
                bind(4, "factory-v3-002")
                curveFixture.replace(draft)
            }
            val page = MainPageTestHost.launch(test, extraction = true, timeoutMs = 15000)
            val host = page.activity
            activity = host
            await("Mock ready") { host.currentService?.running == true &&
                host.currentService?.snapshot?.coffeeState == io.openhoyi.session.DeviceState.READY &&
                host.supportFragmentManager.primaryNavigationFragment is ExtractionFragment }
            val owner = checkNotNull(host.currentService)
            service = owner
            val fragment = page.active("extraction") as ExtractionFragment
            val configuration = host.resources.configuration
            val roomForDock = configuration.screenWidthDp >= 900 && configuration.screenHeightDp >= 600
            val shortWindow = configuration.screenHeightDp <= 330
            val evidence = java.io.File(context.getExternalFilesDir(null),
                "live-shortcut-checks/${configuration.screenWidthDp}x${configuration.screenHeightDp}-font${configuration.fontScale}")
                .apply { mkdirs() }
            fun identity() = fragment.requireView().findViewWithTag<TextView>("product/extraction/identity").text.toString()
            fun startButton() = fragment.requireView().findViewWithTag<Button>("product/extraction/start")
            fun dock() = fragment.requireView().findViewWithTag<HomePresetGrid>("product/extraction/preset-dock")
            fun dockSlot(slot: Int): Button? = dock().findViewWithTag("product/extraction/dock/direct-preset/$slot")
            fun noShot() {
                check(!ShotGate.active(owner.shotState))
                check(app.history.entries.map { it.id }.toSet() == existingShots)
                noBle(owner)
            }
            main {
                // Top-right quick slots button has been replaced by the Extraction Dock.
                check(fragment.requireView().findViewWithTag<View>("product/extraction/shortcuts") == null)
                val runtime = checkNotNull(runtimeField.get(owner) as? MockDeviceRuntime)
                mock = runtime
                val settings = settingsField.get(runtime) as io.openhoyi.protocol.Settings
                originalSettings = settings
                originalTemperature = tempField.getInt(runtime)
                settingsField.set(runtime, settings.copy(flags = settings.flags and 0x04.inv()))
                tempField.setInt(runtime, 7500)
                refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
            }
            if (roomForDock) {
                await("Extraction Dock visible while idle") {
                    val slot1 = dockSlot(1) ?: return@await false
                    val bounds = android.graphics.Rect()
                    slot1.isEnabled && slot1.getGlobalVisibleRect(bounds) &&
                        bounds.width() >= slot1.width && bounds.height() >= slot1.height
                }
                screenshot(java.io.File(evidence, "idle.png"))
                main {
                    noShot()
                    check(dock().findViewWithTag<View>("product/extraction/dock/direct-preset/0") == null)
                    check(dock().findViewWithTag<View>("product/extraction/dock/last-curve") == null)
                    check(dockSlot(1)?.isEnabled == true && dockSlot(2)?.isEnabled == false &&
                        dockSlot(3)?.isEnabled == false && dockSlot(4)?.isEnabled == true)
                    val actions = fragment.requireView().findViewWithTag<View>("product/extraction/actions")
                    val dockPos = IntArray(2).also(dock()::getLocationOnScreen)
                    val actionsPos = IntArray(2).also(actions::getLocationOnScreen)
                    check(dockPos[1] - (actionsPos[1] + actions.height) >= HoyiUi.dp(host, 8))

                    // Stale session after service reconnect must not select or start.
                    val staleSession = checkNotNull(host.liveShortcutSession(fragment))
                    val oldChoice = host.liveShortcutChoices().first { it.slot == 4 }
                    val activeConnection = MainActivity::class.java.getDeclaredField("connection").apply { isAccessible = true }
                        .get(host) as android.content.ServiceConnection
                    val component = android.content.ComponentName(host, MobileService::class.java)
                    val unchanged = identity()
                    activeConnection.onServiceDisconnected(component)
                    activeConnection.onServiceConnected(component, owner.LocalBinder())
                    host.openExtractionDockSlot(fragment, staleSession, oldChoice)
                    check(identity() == unchanged)
                    noShot()

                    // Cafe mode + one-tap OFF: selects recipe without starting or preheating.
                    check(dockSlot(4)?.performClick() == true)
                    val displayed = checkNotNull(app.curves.find("factory-v3-002")).name
                    check(identity().contains(displayed))
                    check(owner.brewPreparationState == BrewPreparation.State.IDLE)
                    noShot()

                    // Re-measure at short height hides Dock cleanly.
                    val workspace = fragment.requireView().findViewWithTag<TaskExtractionWorkspace>("task-workspace")
                    val width = View.MeasureSpec.makeMeasureSpec(workspace.width, View.MeasureSpec.EXACTLY)
                    val height = View.MeasureSpec.makeMeasureSpec(workspace.height, View.MeasureSpec.EXACTLY)
                    try {
                        check(workspace.presetDockRequested && dock().isShown)
                        workspace.measure(width, View.MeasureSpec.makeMeasureSpec(HoyiUi.dp(host, 200), View.MeasureSpec.EXACTLY))
                        check(dock().visibility == View.GONE)
                    } finally {
                        workspace.measure(width, height)
                        workspace.requestLayout()
                    }
                }
                await("Dock visible after restoring layout") { dock().isShown }

                // Studio mode + one-tap OFF + cold: matches Home Dock and preheats automatically,
                // while keeping the Dock visible during WAITING_TEMP and READY.
                main {
                    val runtime = checkNotNull(mock)
                    val settings = checkNotNull(originalSettings)
                    settingsField.set(runtime, settings.copy(flags = settings.flags or 0x04))
                    tempField.setInt(runtime, 7500)
                    refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                    direct(false)
                    check(dockSlot(1)?.performClick() == true)
                    ownsPreparation = owner.brewPreparationState != BrewPreparation.State.IDLE
                    check(owner.brewPreparationState == BrewPreparation.State.WAITING_TEMP &&
                        owner.brewPreparationProfileId == draft.id) {
                        "Studio Dock tap with one-tap off did not begin preheat"
                    }
                    check((prepDialogs.get(fragment) as List<*>).filterIsInstance<AlertDialog>().none { it.isShowing })
                    noShot()
                }
                await("Dock remains visible while Studio preheats") {
                    dock().isShown && startButton().isShown && startButton().foreground != null &&
                        startButton().text.toString().contains(host.getString(R.string.task_shell_machine_preheating))
                }
                screenshot(java.io.File(evidence, "studio-preheating-dock.png"))
                main {
                    val permit = MainActivity::class.java.getDeclaredField("shortcutStart").apply { isAccessible = true }
                        .get(host) as ShortcutStartPermit
                    check(permit.allows()) { "Dock preheat permit was unexpectedly revoked" }
                    host.revokeShortcutStart()
                    check(!permit.allows())
                }
                await("Studio reaches target with Dock still visible and no deferred start") {
                    owner.brewPreparationState == BrewPreparation.State.READY &&
                        dock().isShown && startButton().text.toString() == host.getString(R.string.extraction_start)
                }
                screenshot(java.io.File(evidence, "studio-ready-dock.png"))
                main {
                    noShot()
                    // Switching to another slot while READY cancels old preheat and adapts to the new recipe.
                    direct(true)
                    check(dockSlot(1)?.performClick() == true)
                    val started = owner.chartTraceIdentity
                    check(started != null && started !in existingShots) {
                        "Tapping the ready Studio Dock slot with one-tap on did not start a Mock cup"
                    }
                    ownedShot = started
                    ownsPreparation = false
                }
                await("Started Studio cup hides Dock") { !dock().isShown && owner.chartPoints.isNotEmpty() }
                screenshot(java.io.File(evidence, "running-stop-visible.png"))
                main {
                    val stop = fragment.requireView().findViewWithTag<Button>("product/extraction/stop")
                    val bounds = android.graphics.Rect()
                    check(stop.isShown && stop.isEnabled && stop.getGlobalVisibleRect(bounds) &&
                        bounds.width() >= stop.width && bounds.height() >= stop.height && stop.performClick())
                }
                await("Mock stop restores Dock") {
                    owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot && dock().isShown
                }

                // Tapping a Dock slot after a finished cup when temperature is not ready (or without
                // starting) clears the retained curve into a fresh preparation view while keeping history.
                main {
                    val chart = page.viewField<ExtractionOverlayView>(fragment, "chart")
                    val retainedPoints = owner.chartPoints.toList()
                    check(chart.points.isNotEmpty() && chart.traceIdentity == ownedShot) {
                        "Completed cup must display its own curve before choosing another slot"
                    }
                    val runtime = checkNotNull(mock)
                    val settings = checkNotNull(originalSettings)
                    settingsField.set(runtime, settings.copy(flags = settings.flags or 0x04))
                    tempField.setInt(runtime, 7500)
                    refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                    direct(true)
                    check(dockSlot(4)?.performClick() == true)
                    ownsPreparation = owner.brewPreparationState != BrewPreparation.State.IDLE
                    val chosenName = checkNotNull(app.curves.find("factory-v3-002")).name
                    check(owner.brewPreparationState == BrewPreparation.State.WAITING_TEMP) {
                        "Cold Studio Dock tap after a cup did not begin preheat"
                    }
                    check(chart.points.isEmpty() && chart.traceIdentity == null) {
                        "Cold Dock tap left the previous cup's residual curve on screen"
                    }
                    check(identity().contains(chosenName))
                    check(!fragment.requireView().findViewWithTag<View>("product/extraction/pending-recipe").isShown)
                    check(owner.shotState == ExtractionState.ENDED_OBSERVED &&
                        owner.chartTraceIdentity == ownedShot && owner.chartPoints == retainedPoints) {
                        "Clearing the displayed residual curve mutated the completed service trace"
                    }
                    owner.leaveAutoPreheat()
                    ownsPreparation = false
                    // Re-selecting the same recipe with one-tap off also stays on the clean preparation view.
                    direct(false)
                    check(dockSlot(1)?.performClick() == true)
                    check(chart.points.isEmpty() && chart.traceIdentity == null && identity().contains(draft.name))
                }

                // Cafe mode + one-tap ON: starts immediately regardless of cold or hot temperature.
                main {
                    val runtime = checkNotNull(mock)
                    val settings = checkNotNull(originalSettings)
                    settingsField.set(runtime, settings.copy(flags = settings.flags and 0x04.inv()))
                    tempField.setInt(runtime, 9450) // Above 93C + 1C overshoot, matching real Cafe PID drift.
                    refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                    direct(true)
                    check(dockSlot(4)?.performClick() == true)
                    val started = owner.chartTraceIdentity
                    check(started != null && started != ownedShot && started !in existingShots) {
                        "Cafe Dock tap with one-tap on did not start when boiler was above recipe target"
                    }
                    ownedShot = started
                    check(owner.brewPreparationState == BrewPreparation.State.IDLE)
                }
                await("Cafe cup hides Dock") { !dock().isShown && owner.chartPoints.isNotEmpty() }
                main {
                    check(fragment.requireView().findViewWithTag<Button>("product/extraction/stop").performClick())
                }
                await("Cafe cup reaches confirmed stop") {
                    owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot &&
                        app.history.entries.any { it.id == ownedShot && it.status == ShotHistory.Status.ENDED }
                }
                main {
                    val shot = app.history.entries.single { it.id == ownedShot }
                    check(shot.curveId == "factory-v3-002" && shot.slot == 4)
                    noBle(owner)
                }
            } else if (shortWindow) {
                await("short window requests Dock when idle") {
                    fragment.requireView().findViewWithTag<TaskExtractionWorkspace>("task-workspace").presetDockRequested
                }
                test.waitForIdleSync()
                main { check(!dock().isShown) }
            }
        } finally {
            main {
                service?.let { owner ->
                    if (ownsPreparation) owner.cancelBrewPreparation()
                    mock?.let { runtime ->
                        originalSettings?.let { settingsField.set(runtime, it) }
                        originalTemperature?.let { tempField.setInt(runtime, it) }
                    }
                    if (ownedShot != null && owner.chartTraceIdentity == ownedShot && ShotGate.active(owner.shotState))
                        owner.stopShot()
                }
                activity?.finish()
                curveFixture.restore()
                check(presets.edit().also { edit -> original.forEach { (slot, value) ->
                    edit.putString(PresetSlots.key(slot), value)
                } }.commit())
                check(selection.edit().putString("selected", oldSelection).commit())
                check(options.edit().also { edit ->
                    if (oldOption == null) edit.remove(ShortcutStartPolicy.DIRECT_START)
                    else edit.putBoolean(ShortcutStartPolicy.DIRECT_START, oldOption)
                }.commit())
                check(dockPreferences.edit().also { edit ->
                    if (oldDockOption == null) edit.remove("enabled")
                    else edit.putBoolean("enabled", oldDockOption)
                }.commit())
                if (oldFeedback) check(app.feedbackPreferences.setEnabled(true))
            }
        }
    }
}
