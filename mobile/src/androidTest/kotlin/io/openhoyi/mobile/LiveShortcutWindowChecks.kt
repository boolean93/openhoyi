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
        val dialogField = ExtractionFragment::class.java.getDeclaredField("liveShortcutsDialog").apply { isAccessible = true }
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
                bind(1, "factory-v3-001")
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
            fun shortcutButton() = fragment.requireView().findViewWithTag<Button>("product/extraction/shortcuts")
            fun identity() = fragment.requireView().findViewWithTag<android.widget.TextView>("product/extraction/identity").text.toString()
            fun dock() = fragment.requireView().findViewWithTag<HomePresetGrid>("product/extraction/preset-dock")
            fun dockSlot(): Button? = dock().findViewWithTag("product/extraction/dock/direct-preset/1")
            fun open() = checkNotNull(dialogField.get(fragment)) as AlertDialog
            fun row(slot: Int) = checkNotNull(open().window?.decorView)
                .findViewWithTag<Button>("product/extraction/shortcut/$slot")
            fun noShot() {
                check(!ShotGate.active(owner.shotState))
                check(app.history.entries.map { it.id }.toSet() == existingShots)
                noBle(owner)
            }
            await("visible Quick slots action") {
                val bounds = android.graphics.Rect()
                val shortcut = shortcutButton()
                shortcut.isEnabled && shortcut.getGlobalVisibleRect(bounds) &&
                    bounds.width() >= shortcut.width && bounds.height() >= shortcut.height
            }
            screenshot(java.io.File(evidence, "idle.png"))
            main {
                noShot()
                check(shortcutButton().performClick())
                check(row(1).isEnabled && !row(2).isEnabled && !row(3).isEnabled && row(4).isEnabled)
                val displayed = checkNotNull(app.curves.find("factory-v3-002")).name
                check(row(4).text.toString().endsWith(displayed) && row(4).ellipsize == null)
                val initial = identity()
                // A row that was shown before the preset changed must never select the replacement.
                val stale = row(4)
                bind(4, "factory-v3-003")
                check(stale.performClick())
                check(identity() == initial)
                noShot()
                bind(4, "factory-v3-002")
                check(shortcutButton().performClick())
                open().dismiss()
                noShot()
                check(shortcutButton().performClick())
                check(row(4).performClick())
                check(identity().contains(displayed))
                noShot()
                val activeConnection = MainActivity::class.java.getDeclaredField("connection").apply { isAccessible = true }
                    .get(host) as android.content.ServiceConnection
                val component = android.content.ComponentName(host, MobileService::class.java)
                check(shortcutButton().performClick())
                val staleSession = checkNotNull(host.liveShortcutSession(fragment))
                val unchanged = identity()
                val oldChoice = host.liveShortcutChoices().first()
                activeConnection.onServiceDisconnected(component)
                check(dialogField.get(fragment) == null)
                activeConnection.onServiceConnected(component, owner.LocalBinder())
                host.openLiveShortcut(fragment, staleSession, oldChoice)
                check(identity() == unchanged)
                noShot()

                bind(1, PresetSlots.bind(draft.id))
                check(shortcutButton().performClick())
                val long = row(1)
                check(long.text.toString().endsWith(draft.name) && long.ellipsize == null)
            }
            screenshot(java.io.File(evidence, "expanded-long-name.png"))
            main {
                check(row(1).performClick())
                check(selection.getString("selected", null) == draft.id)
                check((ExtractionFragment::class.java.getDeclaredField("presetSlot").apply { isAccessible = true }
                    .get(fragment) as Int) == 7)
                noShot()

                // Synthetic manual detection on the Mock owner; no telemetry/device injected externally.
                check(shortcutButton().performClick())
                val passive = MobileService::class.java.getDeclaredField("passiveShot").apply { isAccessible = true }.get(owner)
                val manualActive = passive.javaClass.getDeclaredField("active").apply { isAccessible = true }
                val render = ExtractionFragment::class.java.getDeclaredMethod("render").apply { isAccessible = true }
                try {
                    manualActive.setBoolean(passive, true)
                    render.invoke(fragment)
                    check(dialogField.get(fragment) == null && !shortcutButton().isEnabled)
                    noShot()
                } finally {
                    manualActive.setBoolean(passive, false)
                    render.invoke(fragment)
                }

                direct(true)
                val runtime = checkNotNull(runtimeField.get(owner) as? MockDeviceRuntime)
                mock = runtime
                val settings = settingsField.get(runtime) as io.openhoyi.protocol.Settings
                originalSettings = settings
                originalTemperature = tempField.getInt(runtime)
                settingsField.set(runtime, settings.copy(flags = settings.flags or 0x04))
                tempField.setInt(runtime, 7500)
                refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                fun requestPreheat(): AlertDialog {
                    check(shortcutButton().performClick())
                    check(row(4).performClick())
                    val dialog = (prepDialogs.get(fragment) as List<*>).lastOrNull() as? AlertDialog
                    return checkNotNull(dialog).also { check(it.isShowing) }
                }
                val cancel = requestPreheat().getButton(AlertDialog.BUTTON_NEGATIVE)
                check(cancel.performClick())
                check(owner.brewPreparationState == io.openhoyi.session.BrewPreparation.State.IDLE)
                noShot()
                val prepare = requestPreheat().getButton(AlertDialog.BUTTON_POSITIVE)
                check(prepare.performClick())
                ownsPreparation = owner.brewPreparationState != io.openhoyi.session.BrewPreparation.State.IDLE
                check(ownsPreparation)
                noShot()
                check(!shortcutButton().isEnabled)
            }
            await("target reached without a deferred start") {
                owner.brewPreparationState == io.openhoyi.session.BrewPreparation.State.READY
            }
            main {
                noShot()
                check(owner.cancelBrewPreparation() == null)
                ownsPreparation = false
                val runtime = checkNotNull(mock)
                settingsField.set(runtime, checkNotNull(originalSettings))
                tempField.setInt(runtime, checkNotNull(originalTemperature))
                refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
            }
            await("explicit selection available again") { shortcutButton().isEnabled }
            main {
                check(shortcutButton().performClick())
                val alreadyDisplayed = host.liveShortcutChoices().first()
                val session = checkNotNull(host.liveShortcutSession(fragment))
                check(row(4).performClick())
                ownedShot = owner.chartTraceIdentity
                check(ownedShot != null && ownedShot !in existingShots) { "One explicit tap did not start a Mock shot" }
                host.openLiveShortcut(fragment, session, alreadyDisplayed)
                check(owner.chartTraceIdentity == ownedShot)
                check(!shortcutButton().isEnabled)
            }
            if (roomForDock) await("retained trace fixture has samples") { owner.chartPoints.isNotEmpty() }
            screenshot(java.io.File(evidence, "running-stop-visible.png"))
            main {
                val stop = fragment.requireView().findViewWithTag<Button>("product/extraction/stop")
                val bounds = android.graphics.Rect()
                check(stop.isShown && stop.isEnabled && stop.getGlobalVisibleRect(bounds) &&
                    bounds.width() >= stop.width && bounds.height() >= stop.height && stop.performClick())
            }
            await("Mock stop; no queued next cup") { owner.shotState == ExtractionState.ENDED_OBSERVED &&
                owner.chartTraceIdentity == ownedShot }
            main {
                noBle(owner)
                val shot = app.history.entries.filter { it.id !in existingShots }.single()
                check(shot.curveId == "factory-v3-002" && shot.slot == 4)
            }
            if (roomForDock) {
                main {
                    // A cold studio must not prepare while one-tap brew is off.
                    val runtime = checkNotNull(mock)
                    val settings = checkNotNull(originalSettings)
                    settingsField.set(runtime, settings.copy(flags = settings.flags or 0x04))
                    tempField.setInt(runtime, 7500)
                    refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                }
                await("ended cup exposes Draft A in Dock") {
                    val card = dockSlot() ?: return@await false
                    val bounds = android.graphics.Rect()
                    card.isEnabled && card.getGlobalVisibleRect(bounds) &&
                        bounds.width() >= card.width && bounds.height() >= card.height
                }
                main {
                    val originalView = fragment.requireView()
                    val actions = originalView.findViewWithTag<View>("product/extraction/actions")
                    val dockPos = IntArray(2).also(dock()::getLocationOnScreen)
                    val actionsPos = IntArray(2).also(actions::getLocationOnScreen)
                    check(dock().findViewWithTag<View>("product/extraction/dock/direct-preset/0") == null)
                    check(dock().findViewWithTag<View>("product/extraction/dock/last-curve") == null)
                    check(dockPos[1] - (actionsPos[1] + actions.height) >= HoyiUi.dp(host, 8))
                    val chart = page.viewField<ExtractionOverlayView>(fragment, "chart")
                    val points = chart.points.toList()
                    val ranges = chart.expectedRanges.toMap()
                    val heading = identity()
                    val endedHistory = app.history.entries
                    val preheatDialogs = (prepDialogs.get(fragment) as List<*>).size
                    check(points.isNotEmpty() && chart.traceIdentity == ownedShot)
                    direct(false)
                    check(dockSlot()?.performClick() == true)
                    val pending = originalView.findViewWithTag<TextView>("product/extraction/pending-recipe")
                    check(pending.isShown && pending.text.toString() == host.getString(R.string.extraction_pending_recipe, draft.name))
                    check(selection.getString("selected", null) == draft.id)
                    check(page.active("extraction") === fragment && fragment.requireView() === originalView)
                    check(owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot)
                    check(chart.traceIdentity == ownedShot && chart.points == points && chart.expectedRanges == ranges && identity() == heading)
                    check(app.history.entries == endedHistory && owner.brewPreparationState == BrewPreparation.State.IDLE)
                    check((prepDialogs.get(fragment) as List<*>).size == preheatDialogs)
                    noBle(owner)

                    // Re-measure the attached production layout at a short height without changing the device.
                    val workspace = originalView.findViewWithTag<TaskExtractionWorkspace>("task-workspace")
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
                await("Dock visible after restoring the layout") { dock().isShown }
                fun start() = fragment.requireView().findViewWithTag<Button>("product/extraction/start")
                main {
                    direct(true)
                    check(dockSlot()?.performClick() == true)
                    ownsPreparation = owner.brewPreparationState != BrewPreparation.State.IDLE
                    check(owner.brewPreparationState == BrewPreparation.State.WAITING_TEMP &&
                        owner.brewPreparationProfileId == draft.id) { "A cold Studio Dock tap did not begin preheat" }
                    check((prepDialogs.get(fragment) as List<*>).filterIsInstance<AlertDialog>().none { it.isShowing })
                    check(owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot)
                }
                await("Dock preheat shows progress on the existing Start action") {
                    !dock().isShown && start().isShown && start().foreground != null &&
                        start().text.toString().contains(host.getString(R.string.task_shell_machine_preheating))
                }
                main {
                    val permit = MainActivity::class.java.getDeclaredField("shortcutStart").apply { isAccessible = true }
                        .get(host) as ShortcutStartPermit
                    check(permit.allows()) { "Hiding the Dock revoked its own preheat permit" }
                    host.revokeShortcutStart()
                    check(!permit.allows())
                }
                await("Dock reaches target without starting another cup") {
                    owner.brewPreparationState == BrewPreparation.State.READY &&
                        start().text.toString() == host.getString(R.string.extraction_start)
                }
                main {
                    check(owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot)
                    owner.leaveAutoPreheat()
                    check(owner.brewPreparationState == BrewPreparation.State.IDLE)
                    ownsPreparation = false
                    val runtime = checkNotNull(mock)
                    val settings = checkNotNull(originalSettings)
                    settingsField.set(runtime, settings.copy(flags = settings.flags and 0x04.inv()))
                    tempField.setInt(runtime, 7500)
                    refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                }
                await("Cafe Dock visible after ending Studio preheat") { dock().isShown }
                main {
                    val runtime = checkNotNull(mock)
                    val settings = checkNotNull(originalSettings)
                    check(dockSlot()?.performClick() == true)
                    check(owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot) {
                        "A cold Dock tap started a cup in normal mode"
                    }
                    check(owner.brewPreparationState == BrewPreparation.State.IDLE)
                    tempField.setInt(runtime, draft.temperatureC * 100 + settings.brewCompensationTenthsC * 10)
                    refreshMock.invoke(owner, runtime, MobileMonotonicClock.elapsedRealtime())
                    check(owner.currentCorrectedBrewTemperature() == draft.temperatureC * 100)
                    check(dockSlot()?.performClick() == true)
                    val started = owner.chartTraceIdentity
                    check(started != null && started != ownedShot && started !in existingShots) {
                        "A ready Dock tap with one-tap brew enabled did not start a Mock cup"
                    }
                    ownedShot = started
                }
                await("Started Mock cup hides Dock") { !dock().isShown && owner.chartPoints.isNotEmpty() }
                main {
                    check(fragment.requireView().findViewWithTag<Button>("product/extraction/stop").performClick())
                }
                await("Dock cup reaches a confirmed stop") {
                    owner.shotState == ExtractionState.ENDED_OBSERVED && owner.chartTraceIdentity == ownedShot &&
                        app.history.entries.any { it.id == ownedShot && it.status == ShotHistory.Status.ENDED }
                }
                main {
                    val shot = app.history.entries.single { it.id == ownedShot }
                    check(shot.curveId == draft.id && shot.slot == 7)
                    noBle(owner)
                }
            } else if (shortWindow) {
                await("short window considers Dock after the cup ends") {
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
