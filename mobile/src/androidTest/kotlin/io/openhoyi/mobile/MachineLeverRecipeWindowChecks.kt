package io.openhoyi.mobile

import android.app.Instrumentation
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import io.openhoyi.session.ExtractionState
import java.io.File

/** Actual Mock windows only. The production journal's storage is temporarily replaced in memory;
 * neither the real journal nor user recipe files are written. No real BLE actions are used.
 */
internal class MachineLeverRecipeWindowChecks(private val test: Instrumentation) {
    private fun main(action: () -> Unit) = BoundedInstrumentationMain.run("lever recipe window", 5000, action)
    private fun await(stage: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (true) {
            var ready = false; main { ready = condition() }
            if (ready) return
            check(SystemClock.elapsedRealtime() < deadline) { "Lever window timeout: $stage" }
            SystemClock.sleep(30)
        }
    }
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun windowText(text: String, click: Boolean = false) {
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (true) {
            val root = test.uiAutomation.rootInActiveWindow
            check(root == null || root.packageName?.toString() == test.targetContext.packageName) { "Unexpected foreground window" }
            val node = root?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString() == text && it.isEnabled }
            if (node != null) {
                if (!click) return
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            }
            check(SystemClock.elapsedRealtime() < deadline) { "Missing lever window text: $text" }
            SystemClock.sleep(40)
        }
    }
    fun run() {
        val context = test.targetContext
        check(BuildConfig.MOCK_MODE && context.packageName == "io.openhoyi.mobile.mock")
        val app = context.applicationContext as MobileApplication
        val lever = app.leverRecipes
        val records = lever.javaClass.getDeclaredField("records").apply { isAccessible = true }
        val usable = lever.javaClass.getDeclaredField("usable").apply { isAccessible = true }
        val storage = lever.javaClass.getDeclaredField("storage").apply { isAccessible = true }
        val originalRecords = records.get(lever)
        val originalUsable = usable.getBoolean(lever)
        val originalStorage = storage.get(lever)
        val journalPrefs = context.getSharedPreferences("machine_lever_recipes", Context.MODE_PRIVATE)
        val originalJournal = journalPrefs.all.toMap()
        val curvePrefs = context.getSharedPreferences("curves", Context.MODE_PRIVATE)
        val slotPrefs = context.getSharedPreferences("presets", Context.MODE_PRIVATE)
        val shortcutPrefs = context.getSharedPreferences(ShortcutStartPolicy.PREFERENCES, Context.MODE_PRIVATE)
        val originalSelection = curvePrefs.getString("selected", null)
        val originalSlots = slotPrefs.all.toMap()
        val originalDirectStart = shortcutPrefs.all[ShortcutStartPolicy.DIRECT_START] as? Boolean
        val originalFeedback = app.feedbackPreferences.enabled
        val custom = app.customCurvesResult.getOrThrow()
        val curveFixture = CustomCurveWindowFixture(custom)
        val curveFile = File(context.filesDir, "custom_curves_v1.json")
        val originalCurveBytes = if (curveFile.exists()) curveFile.readBytes() else null
        val oldHistory = app.history.entries
        val existingShots = oldHistory.map { it.id }.toSet()
        val memory = object : MachineLeverRecipeStore.Storage {
            var bytes: String? = null
            var writes = 0
            override fun read() = bytes
            override fun write(value: String): Boolean { bytes = value; writes++; return true }
        }
        val document = CustomCurveDocument(CustomCurveDocument.newId(), "Lever QA", 92, 3600,
            CustomCurveDocument.ControlMode.PRESSURE,
            listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)))
        val editedDocument = document.copy(
            name = "Lever QA Edited",
            temperatureC = 93,
            stages = listOf(CustomCurveDocument.Stage(40, 180), CustomCurveDocument.Stage(85, 380)),
        )
        var activity: MainActivity? = null
        var ownedShot: String? = null
        var runningService: MobileService? = null
        var mockRuntime: MockDeviceRuntime? = null
        var originalSettings: io.openhoyi.protocol.Settings? = null
        var originalTemperature: Int? = null
        val runtimeField = MobileService::class.java.getDeclaredField("mock").apply { isAccessible = true }
        val settingsField = MockDeviceRuntime::class.java.getDeclaredField("settings").apply { isAccessible = true }
        val tempField = MockDeviceRuntime::class.java.getDeclaredField("brewTemperatureHundredths").apply { isAccessible = true }
        val refreshMock = MobileService::class.java.getDeclaredMethod("refreshMock", MockDeviceRuntime::class.java,
            java.lang.Long.TYPE).apply { isAccessible = true }
        val directory = File(context.getExternalFilesDir(null), "machine-lever-recipe-checks").apply { mkdirs() }
        fun capture(name: String) {
            SystemClock.sleep(450)
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try { File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
        }
        try {
            main {
                storage.set(lever, memory); records.set(lever, emptyList<MachineLeverRecipeStore.Record>()); usable.setBoolean(lever, true)
                // Match upgrade's detached Service boundary: attach context, never onCreate/BLE.
                val detached = MobileService()
                val wrapped = ContextWrapper(app)
                ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                    .apply { isAccessible = true }.invoke(detached, wrapped)
                check(detached.application == null)
                val journalGetter = MobileService::class.java.getDeclaredMethod("getLeverStore")
                    .apply { isAccessible = true }
                check(journalGetter.invoke(detached) === lever) { "Detached Service must use the process journal" }
                // Match lifecycle's attached owner with an isolated applicationContext wrapper.
                val attached = MobileService()
                val isolated = object : ContextWrapper(app) {
                    override fun getApplicationContext(): Context = this
                }
                ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                    .apply { isAccessible = true }.invoke(attached, isolated)
                Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }.set(attached, app)
                check(attached.applicationContext === isolated && attached.application === app)
                check(journalGetter.invoke(attached) === lever) { "Attached Service must prefer its framework owner" }
                usable.setBoolean(lever, false)
                try {
                    for (subject in listOf(detached, attached)) {
                        check(subject.machineControlSafetyMessage == subject.getString(R.string.lever_unresolved))
                        check(subject.leverRecipeWriteBlock() == subject.getString(R.string.lever_unresolved))
                    }
                } finally { usable.setBoolean(lever, true) }

                curveFixture.replace(document)
            }
            val page = MainPageTestHost.launch(test, timeoutMs = 15000)
            val host = page.activity; activity = host
            await("Mock service") { host.currentService?.running == true }
            val service = requireNotNull(host.currentService)
            runningService = service
            val address = requireNotNull(service.leverDeviceAddress)
            check(address == "00:00:00:00:00:01")
            val shotState = service.shotState
            fun noBle() {
                check(MobileService::class.java.getDeclaredField("hub").apply { isAccessible = true }.get(service) == null)
                check(journalPrefs.all == originalJournal && slotPrefs.all == originalSlots)
            }
            fun noMachineOrShot() {
                noBle()
                check(service.shotState == shotState && app.history.entries == oldHistory)
            }
            fun directStart(enabled: Boolean) {
                check(shortcutPrefs.edit().putBoolean(ShortcutStartPolicy.DIRECT_START, enabled).commit())
            }
            main {
                if (originalFeedback) check(app.feedbackPreferences.setEnabled(false))
                noMachineOrShot(); check(service.leverRecipeWriteBlock() == null)
            }
            fun select(destination: TaskDestination) {
                main { host.select(destination) }
                await("navigation $destination") { runCatching { page.active("root:${destination.name}") }.isSuccess }
            }
            select(TaskDestination.BREW)
            fun assertOnlyLocalSlots() {
                val root = page.active("root:BREW").requireView()
                check(root.findViewWithTag<View>("product/home/direct-preset/0") == null)
                check((1..4).all { root.findViewWithTag<View>("product/home/direct-preset/$it") != null })
                val container = root.findViewWithTag<ViewGroup>("product/home/direct-presets")
                val cards = views(container).filter { it.tag?.toString()?.matches(Regex("product/home/(direct-preset/[0-4]|quick-launch)")) == true }
                val expectedCards = if (host.resolveLastCurve() == HomeLastCurve.Empty) 4 else 5
                check(cards.size == expectedCards) { "Empty lever card retained layout space" }
            }
            await("empty lever hidden") {
                page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0") == null
            }
            main { assertOnlyLocalSlots() }
            capture("empty-five-shortcuts")
            // First pending/failed attempts keep slot 0 hidden; first unacknowledged UNKNOWN stays visible so user can unlock.
            val fixture = MachineLeverRecipeStore.Snapshot(address, document.id, document.name,
                "08825c0046031e5a0000009608019000000000d8", 1234L, "1.1.5")
            var failedToken = ""
            main { failedToken = requireNotNull(lever.begin(fixture)) }
            SystemClock.sleep(350)
            main { assertOnlyLocalSlots(); check(lever.complete(failedToken, MachineLeverRecipeStore.State.FAILED)) }
            SystemClock.sleep(350)
            main { assertOnlyLocalSlots() }

            var firstUnknownToken = ""
            main { firstUnknownToken = requireNotNull(lever.begin(fixture)) }
            SystemClock.sleep(350)
            main { assertOnlyLocalSlots(); check(lever.complete(firstUnknownToken, MachineLeverRecipeStore.State.UNKNOWN)) }
            fun firstTile() = page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0")
            await("first unknown lever card visible") {
                val tile = page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0")
                tile != null && views(tile.parent as View).filterIsInstance<TextView>()
                    .any { it.text.toString() == host.getString(R.string.lever_unknown_short) }
            }
            main { check(firstTile().performClick()) }
            windowText(host.getString(R.string.lever_ack_action))
            windowText(host.getString(R.string.lever_ack_action), click = true)
            await("first unknown acknowledged and hidden") {
                !lever.blocked && page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0") == null
            }
            main { assertOnlyLocalSlots(); noMachineOrShot() }
            select(TaskDestination.CURVES)
            main {
                val root = page.active("root:CURVES").requireView()
                views(root).filterIsInstance<EditText>().single().setText(document.name)
                val list = views(root).filterIsInstance<ListView>().single()
                check(list.adapter.count == 1)
                check(list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0)))
            }
            await("direct lever action") { page.active("root:CURVES").requireView().findViewWithTag<View>("curve-set-lever-recipe")?.isShown == true }
            android.os.SystemClock.sleep(3500) // Avoid residual Toasts from the preceding check.
            capture("direct-actions")
            fun openConfirmation() {
                main { check(page.active("root:CURVES").requireView().findViewWithTag<View>("curve-set-lever-recipe").performClick()) }
                windowText(host.getString(R.string.lever_confirm, document.name))
            }
            val writesBeforeCancel = memory.writes
            val attemptBeforeCancel = lever.attemptFor(address)
            openConfirmation()
            capture("confirmation")
            windowText(host.getString(android.R.string.cancel), click = true)
            main {
                check(memory.writes == writesBeforeCancel && lever.attemptFor(address) == attemptBeforeCancel)
                check(lever.recordFor(address) == null && !lever.blocked); noMachineOrShot()
            }
            openConfirmation()
            windowText(host.getString(R.string.lever_set_action), click = true)
            await("confirmed Mock send") { lever.recordFor(address)?.snapshot?.name == document.name && !lever.blocked }
            val sent = requireNotNull(lever.recordFor(address))
            check(sent.state == MachineLeverRecipeStore.State.SENT)
            select(TaskDestination.BREW)
            fun tile() = page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0")
            fun tileText(text: String): Boolean = views(tile().parent as View).filterIsInstance<TextView>().any { it.text.toString() == text }
            await("sent first card") { tileText(document.name) }
            main {
                val root = page.active("root:BREW").requireView()
                check((0..4).all { root.findViewWithTag<View>("product/home/direct-preset/$it") != null })
                check(root.findViewWithTag<View>("product/home/direct-preset/0/preview").visibility == View.VISIBLE)
                noMachineOrShot()
            }
            // Repeated telemetry renders must not replace unchanged chrome or preview objects.
            var originalBackground: android.graphics.drawable.Drawable? = null
            var originalPreview: CurveStageParameters.Preview? = null
            main {
                originalBackground = tile().background
                originalPreview = page.active("root:BREW").requireView()
                    .findViewWithTag<CurveLibrarySparklineView>("product/home/direct-preset/0/preview").preview
            }
            android.os.SystemClock.sleep(3500) // Covers many render ticks and lets the send Toast expire.
            main {
                check(tile().background === originalBackground) { "Unchanged lever card recreated its background" }
                check(page.active("root:BREW").requireView()
                    .findViewWithTag<CurveLibrarySparklineView>("product/home/direct-preset/0/preview").preview === originalPreview) {
                    "Unchanged lever card reset its preview"
                }
            }
            capture("sent-first-card")

            // Long-press on lever slot opens details dialog without leaving Home or starting a shot.
            main { check(tile().performLongClick()) }
            windowText(host.getString(R.string.lever_choose_curve))
            windowText(host.getString(android.R.string.cancel), click = true)
            await("long-press stays on home") {
                host.supportFragmentManager.primaryNavigationFragment?.tag == "root:BREW"
            }
            main { noMachineOrShot() }

            // Normal tap with one-tap brew OFF opens Extraction in ready state without starting a shot.
            main {
                directStart(false)
                check(tile().performClick())
            }
            await("lever tap opens extraction without starting") {
                val extraction = host.supportFragmentManager.primaryNavigationFragment as? ExtractionFragment
                extraction != null && curvePrefs.getString("selected", null) == document.id &&
                    service.shotState == ExtractionState.IDLE
            }
            main { noMachineOrShot() }
            select(TaskDestination.BREW)

            // Deleted source curve falls back to details dialog without starting a shot.
            main {
                curveFixture.replace(null)
                check(tile().performClick())
            }
            windowText(host.getString(R.string.lever_choose_curve))
            windowText(host.getString(android.R.string.cancel), click = true)
            await("deleted curve fallback stays on home") {
                host.supportFragmentManager.primaryNavigationFragment?.tag == "root:BREW"
            }
            main {
                curveFixture.replace(document)
                noMachineOrShot()
            }

            // Editing the custom draft after sending to lever launches the latest edited draft directly when one-tap is ON.
            main {
                curveFixture.replace(editedDocument)
                val runtime = requireNotNull(runtimeField.get(service) as? MockDeviceRuntime)
                mockRuntime = runtime
                val settings = requireNotNull(settingsField.get(runtime) as? io.openhoyi.protocol.Settings)
                originalSettings = settings
                originalTemperature = tempField.getInt(runtime)
                // Cafe mode starts directly without studio preheat wait.
                settingsField.set(runtime, settings.copy(flags = settings.flags and 0x04.inv()))
                tempField.setInt(runtime, 9300)
                refreshMock.invoke(service, runtime, MobileMonotonicClock.elapsedRealtime())
                directStart(true)
                check(tile().performClick())
            }
            await("lever tap with one-tap ON starts edited draft directly") {
                val extraction = host.supportFragmentManager.primaryNavigationFragment as? ExtractionFragment
                val started = service.chartTraceIdentity
                extraction != null &&
                    ShotGate.active(service.shotState) &&
                    started != null && started !in existingShots &&
                    service.chartCurveId == editedDocument.id
            }
            main {
                ownedShot = service.chartTraceIdentity
                val extraction = page.active("extraction") as ExtractionFragment
                check(extraction.requireView().findViewWithTag<Button>("product/extraction/stop").performClick())
            }
            await("lever mock shot reaches confirmed stop") {
                service.shotState == ExtractionState.ENDED_OBSERVED &&
                    app.history.entries.any { it.id == ownedShot && it.status == ShotHistory.Status.ENDED }
            }
            main {
                val shot = app.history.entries.single { it.id == ownedShot }
                check(shot.curveId == editedDocument.id && shot.slot == 7)
                curveFixture.replace(document)
                noBle()
            }
            select(TaskDestination.BREW)

            // Same immutable source snapshot, a new uncertain attempt. This is only a journal fixture.
            main {
                val token = requireNotNull(lever.begin(sent.snapshot.copy(name = "Uncertain attempt")))
                check(lever.complete(token, MachineLeverRecipeStore.State.UNKNOWN))
            }
            await("unknown first card") { tileText(host.getString(R.string.lever_unknown_short)) }
            main {
                check(service.machineControlSafetyMessage != null)
                check(page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0/preview").visibility != View.VISIBLE)
                check(page.active("root:BREW").requireView()
                    .findViewWithTag<CurveLibrarySparklineView>("product/home/direct-preset/0/preview").preview.stages.isEmpty())
                check(tile().performClick())
            }
            windowText(host.getString(R.string.lever_ack_action))
            capture("unknown-confirmation")
            windowText(host.getString(R.string.lever_ack_action), click = true)
            await("unknown acknowledgement") { !lever.blocked }
            main {
                check(lever.attemptFor(address)?.state == MachineLeverRecipeStore.State.UNKNOWN)
                check(lever.attemptFor(address)?.acknowledged == true)
                check(lever.recordFor(address) == sent) // acknowledgement is never verification
            }
            val writesAfterAck = memory.writes
            SystemClock.sleep(350)
            main { check(memory.writes == writesAfterAck); noBle() }

            main {
                val token = requireNotNull(lever.begin(sent.snapshot.copy(name = "Failed attempt")))
                check(lever.complete(token, MachineLeverRecipeStore.State.FAILED))
            }
            await("failed keeps last sent") { tileText(document.name) }
            main { check(lever.attemptFor(address)?.state == MachineLeverRecipeStore.State.FAILED); noBle() }
            capture("failed-last-sent")

            val otherAddress = "00:00:00:00:00:02"
            main {
                val token = requireNotNull(lever.begin(sent.snapshot.copy(address = otherAddress, name = "Other machine")))
                check(lever.complete(token, MachineLeverRecipeStore.State.SENT))
            }
            SystemClock.sleep(350)
            main {
                check(tileText(document.name) && !tileText("Other machine"))
                val token = requireNotNull(lever.begin(sent.snapshot.copy(address = otherAddress, name = "Other unknown")))
                check(lever.complete(token, MachineLeverRecipeStore.State.UNKNOWN))
                check(service.acknowledgeLeverRecipeUnknown() != null) // cannot clear another machine's unknown
                check(lever.blocked && lever.blockingAttempt?.snapshot?.address == otherAddress)
                check(tileText(document.name)); noBle()
            }
            capture("machine-isolation")
            // Simulate moving to a device without a journal in this isolated in-memory fixture.
            main { records.set(lever, emptyList<MachineLeverRecipeStore.Record>()) }
            await("sent card removed without placeholder") {
                page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/0") == null
            }
            main { assertOnlyLocalSlots(); noBle() }
            capture("removed-five-shortcuts")
        } finally {
            try {
                main {
                    try {
                        runningService?.let { owner ->
                            mockRuntime?.let { runtime ->
                                originalSettings?.let { settingsField.set(runtime, it) }
                                originalTemperature?.let { tempField.setInt(runtime, it) }
                            }
                            if (ownedShot != null && owner.chartTraceIdentity == ownedShot && ShotGate.active(owner.shotState)) {
                                owner.stopShot()
                            }
                        }
                        activity?.finish()
                    } finally {
                        curveFixture.restore()
                        records.set(lever, originalRecords); usable.setBoolean(lever, originalUsable); storage.set(lever, originalStorage)
                        if (originalFeedback) check(app.feedbackPreferences.setEnabled(true))
                    }
                }
            } finally {
                check(curvePrefs.edit().apply { if (originalSelection == null) remove("selected") else putString("selected", originalSelection) }.commit())
                check(shortcutPrefs.edit().apply {
                    if (originalDirectStart == null) remove(ShortcutStartPolicy.DIRECT_START)
                    else putBoolean(ShortcutStartPolicy.DIRECT_START, originalDirectStart)
                }.commit())
                check(journalPrefs.all == originalJournal) { "User lever journal changed" }
                check(slotPrefs.all == originalSlots) { "User shortcuts changed" }
                check(if (originalCurveBytes == null) !curveFile.exists() else curveFile.readBytes().contentEquals(originalCurveBytes))
                check(app.history.entries.filterNot { it.id == ownedShot } == oldHistory)
            }
        }
    }
}
