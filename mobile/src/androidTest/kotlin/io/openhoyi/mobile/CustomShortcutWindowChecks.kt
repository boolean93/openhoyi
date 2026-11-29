package io.openhoyi.mobile

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import java.io.File

/** Mock-only navigation; temporary in-memory recipes never overwrite the user's stored documents. */
internal class CustomShortcutWindowChecks(private val test: Instrumentation) {
    private fun main(action: () -> Unit) = BoundedInstrumentationMain.run("custom shortcut", 5000, action)
    private fun await(stage: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 10000
        while (true) {
            var ready = false; main { ready = condition() }
            if (ready) return
            check(SystemClock.elapsedRealtime() < until) { "Shortcut timeout: $stage" }
            SystemClock.sleep(30)
        }
    }
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun clickWindowText(text: String) {
        val until = SystemClock.elapsedRealtime() + 10000
        while (true) {
            val window = test.uiAutomation.rootInActiveWindow
            check(window == null || window.packageName?.toString() == test.targetContext.packageName) { "Unexpected foreground window" }
            val nodes = window?.findAccessibilityNodeInfosByText(text).orEmpty()
            val node = nodes.firstOrNull { it.text?.toString() == text && it.isEnabled }
            if (node != null) {
                var click: AccessibilityNodeInfo? = node
                while (click != null && !click.isClickable) click = click.parent
                if (click?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            }
            check(SystemClock.elapsedRealtime() < until) { "Missing window action: $text" }
            SystemClock.sleep(40)
        }
    }
    fun run(pickerOnly: Boolean = false, legacyRoute: Boolean = false) {
        check(!legacyRoute || pickerOnly)
        val context = test.targetContext
        check(BuildConfig.MOCK_MODE && context.packageName == "io.openhoyi.mobile.mock")
        val app = context.applicationContext as MobileApplication
        val store = app.customCurvesResult.getOrThrow()
        val curveFixture = CustomCurveWindowFixture(store)
        val curvePrefs = context.getSharedPreferences("curves", Context.MODE_PRIVATE)
        val slotPrefs = context.getSharedPreferences("presets", Context.MODE_PRIVATE)
        val shortcutPrefs = context.getSharedPreferences("shortcut_start", Context.MODE_PRIVATE)
        val shortcutDirect = shortcutPrefs.all["direct_start"] as? Boolean
        val selected = curvePrefs.getString("selected", null)
        val beforeBindings = (1..5).map(PresetSlots::key).associateWith { slotPrefs.getString(it, null) }
        val fifthKey = PresetSlots.key(5)
        val fifthBinding = "factory-v3-005"
        val oldHistory = app.history.entries
        val file = File(context.filesDir, "custom_curves_v1.json")
        val originalBytes = if (file.exists()) file.readBytes() else null
        var activity: Activity? = null
        val name = if (pickerOnly) "Shortcut QA long title for a washed coffee with a lighter roast for Saturday mornings"
            else "Shortcut QA"
        val document = CustomCurveDocument(CustomCurveDocument.newId(), name, 92, 3600,
            CustomCurveDocument.ControlMode.PRESSURE,
            listOf(CustomCurveDocument.Stage(30, 150), CustomCurveDocument.Stage(90, 400)))
        val missingId = CustomCurveDocument.newId()
        val factoryId = "factory-v3-004"
        fun put(doc: CustomCurveDocument?) {
            curveFixture.replace(doc)
        }
        val directory = File(context.getExternalFilesDir(null), "custom-shortcut-checks").apply { mkdirs() }
        fun capture(name: String, waitForTransition: Boolean = true) {
            if (waitForTransition) SystemClock.sleep(400)
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try { File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
        }
        fun verifyPicker(owner: Activity) {
            val names = listOf(document.name, owner.getString(R.string.home_slot_unconfigured),
                owner.getString(R.string.curve_slot_invalid), requireNotNull(app.curves.find(factoryId)).name)
            val choices = names.mapIndexed { index, recipe ->
                owner.getString(R.string.home_slot_curve, PresetSlots.label(index + 1), recipe)
            }
            val until = SystemClock.elapsedRealtime() + 10000
            while (true) {
                val window = test.uiAutomation.rootInActiveWindow
                if (window?.packageName?.toString() == context.packageName && choices.all { label ->
                    window.findAccessibilityNodeInfosByText(label).any { it.text?.toString() == label && it.isVisibleToUser }
                }) {
                    break
                }
                check(SystemClock.elapsedRealtime() < until) { "Curve picker did not show A–D" }
                SystemClock.sleep(40)
            }
            fun focusedDialog(): View? = android.view.inspector.WindowInspector.getGlobalWindowViews()
                .singleOrNull { it !== owner.window.decorView && it.hasWindowFocus() &&
                    views(it).filterIsInstance<ListView>().singleOrNull()?.let { list ->
                        (0 until list.adapter.count).map { index -> list.adapter.getItem(index).toString() } == choices
                    } == true }
            lateinit var capturedDialog: View
            main {
                capturedDialog = checkNotNull(focusedDialog()) { "Focused picker must contain exactly A–D in order" }
                val first = views(capturedDialog).filterIsInstance<TextView>().single { it.text.toString() == choices.first() }
                val layout = requireNotNull(first.layout)
                check((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
            }
            capture(if (legacyRoute) "legacy-route-assignment-ad" else "assignment-ad", waitForTransition = false)
            lateinit var target: android.graphics.Point
            await("focused, fully visible D row after capture") {
                if (focusedDialog() !== capturedDialog) return@await false
                val list = views(capturedDialog).filterIsInstance<ListView>().single()
                val row = list.getChildAt(choices.lastIndex - list.firstVisiblePosition) ?: return@await false
                val visible = android.graphics.Rect()
                if (!row.isShown || !row.isEnabled || !row.getLocalVisibleRect(visible) ||
                    visible.width() != row.width || visible.height() != row.height ||
                    views(row).filterIsInstance<TextView>().none { it.text.toString() == choices.last() }) return@await false
                val location = IntArray(2).also(row::getLocationOnScreen)
                target = android.graphics.Point(location[0] + visible.centerX(), location[1] + visible.centerY())
                true
            }
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    target.x.toFloat(), target.y.toFloat(), 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { check(test.uiAutomation.injectInputEvent(event, true)) { "Could not touch measured D row" } }
                finally { event.recycle() }
            }
            await("assignment") { slotPrefs.getString(PresetSlots.key(4), null)?.substringBefore("#") == document.id }
            check(slotPrefs.getString(fifthKey, null) == fifthBinding)
            val file = File(context.applicationInfo.dataDir, "shared_prefs/presets.xml")
            fun diskBindings(): Map<String, String> {
                val parser = android.util.Xml.newPullParser()
                return buildMap {
                    file.inputStream().use {
                        parser.setInput(it, "UTF-8")
                        while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "string") {
                                val key = parser.getAttributeValue(null, "name")
                                if (key == PresetSlots.key(4) || key == fifthKey) put(key, parser.nextText())
                            }
                            parser.next()
                        }
                    }
                }
            }
            await("persisted D and unchanged fifth") {
                val bindings = runCatching { diskBindings() }.getOrDefault(emptyMap())
                bindings[PresetSlots.key(4)]?.substringBefore("#") == document.id && bindings[fifthKey] == fifthBinding
            }
        }
        try {
            check(shortcutPrefs.edit().putBoolean("direct_start", false).commit())
            check(slotPrefs.edit()
                .putString(PresetSlots.key(1), PresetSlots.bind(document.id))
                .putString(PresetSlots.key(2), PresetSlots.EMPTY)
                .putString(PresetSlots.key(3), PresetSlots.bind(missingId))
                .putString(PresetSlots.key(4), factoryId)
                .putString(fifthKey, fifthBinding)
                .commit())
            main { put(document) }
            val page = if (legacyRoute) {
                val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
                try {
                    val legacy = test.startActivitySync(Intent(context, CurveActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    val target = checkNotNull(monitor.waitForActivityWithTimeout(10000) as? MainActivity) {
                        "Legacy curve route did not launch MainActivity"
                    }
                    activity = target
                    val redirected = MainPageTestHost(test, target)
                    await("legacy route uses the actual main curve renderer") {
                        (legacy.isFinishing || legacy.isDestroyed) && target.hasWindowFocus() &&
                            runCatching { redirected.active("root:CURVES") is CurveFragment }.getOrDefault(false)
                    }
                    redirected
                } finally { test.removeMonitor(monitor) }
            } else MainPageTestHost.launch(test, timeoutMs = 15000)
            val host = page.activity; activity = host
            await("service") { host.currentService?.running == true }
            val service = requireNotNull(host.currentService)
            val oldShotState = service.shotState
            fun noShot() {
                check(service.shotState == oldShotState && app.history.entries == oldHistory)
                check(MobileService::class.java.getDeclaredField("hub").apply { isAccessible = true }.get(service) == null)
            }
            if (!legacyRoute) page.select(TaskDestination.CURVES)
            main {
                val root = page.active("root:CURVES").requireView()
                views(root).filterIsInstance<EditText>().single().setText(document.name)
                val list = views(root).filterIsInstance<ListView>().single()
                check(list.adapter.count == 1)
                check(list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0)))
            }
            var pickerHost = host
            fun curvePage(owner: MainActivity) =
                owner.supportFragmentManager.primaryNavigationFragment as? CurveFragment
            fun selectedCurveVisible(owner: MainActivity): Boolean {
                val fragment = curvePage(owner)
                val title = fragment?.view?.findViewWithTag<TextView>("full-text-details")
                return fragment?.isResumed == true && title?.isShown == true && title.text.toString() == document.name
            }
            fun recreateCurvePage(owner: MainActivity): MainActivity {
                val beforeRecreate = slotPrefs.all.toMap()
                val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
                try {
                    main { owner.recreate() }
                    val recreated = checkNotNull(monitor.waitForActivityWithTimeout(10000) as? MainActivity)
                    check(recreated !== owner)
                    activity = recreated
                    await("selected curve after recreation") { selectedCurveVisible(recreated) }
                    check(slotPrefs.all == beforeRecreate)
                    check(curvePrefs.getString("selected", null) == selected)
                    return recreated
                } finally { test.removeMonitor(monitor) }
            }
            if (pickerOnly && !legacyRoute) {
                val actionTag = "product/curve-library/full-parameters"
                await("full parameters action") {
                    curvePage(pickerHost)?.view?.findViewWithTag<View>(actionTag)?.isShown == true
                }
                main { check(requireNotNull(curvePage(pickerHost)?.view?.findViewWithTag<View>(actionTag)).performClick()) }
                pickerHost = recreateCurvePage(pickerHost)
                lateinit var dialog: android.app.AlertDialog
                await("restored parameters window") {
                    val fragment = curvePage(pickerHost) ?: return@await false
                    val state = CurveFragment::class.java.getDeclaredField("libraryDialogs").apply { isAccessible = true }
                        .get(fragment) as CurveLibraryDialogState
                    val window = state.window ?: return@await false
                    val message = window.findViewById<TextView>(android.R.id.message)
                    if (window.window?.decorView?.hasWindowFocus() != true || message?.isShown != true) return@await false
                    check(message.text.contains(pickerHost.getString(R.string.curve_parameters_stages)))
                    dialog = window
                    true
                }
                main { check(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()) }
                await("parameters close returns to the same detail") {
                    pickerHost.hasWindowFocus() && selectedCurveVisible(pickerHost)
                }
            }
            val slotTag = "curve-assign-slot"
            await("direct slot action") { curvePage(pickerHost)?.view?.findViewWithTag<View>(slotTag)?.isShown == true }
            main { check(requireNotNull(curvePage(pickerHost)?.view?.findViewWithTag<View>(slotTag)).performClick()) }
            if (pickerOnly) pickerHost = recreateCurvePage(pickerHost)
            verifyPicker(pickerHost)
            check(curvePrefs.getString("selected", null) == selected)
            noShot()
            if (pickerOnly) return
            page.select(TaskDestination.BREW)
            fun tile() = page.active("root:BREW").requireView().findViewWithTag<View>("product/home/direct-preset/4")
            await("home label") { views(tile().parent as View).filterIsInstance<TextView>().any { it.text.toString() == document.name } }
            capture("assigned-home")
            main { check(tile().performClick()) }
            await("navigation") { runCatching { page.active("extraction") }.isSuccess }
            check(curvePrefs.getString("selected", null) == document.id)
            main {
                val fragment = page.active("extraction")
                check(fragment.javaClass.getDeclaredField("presetSlot").apply { isAccessible = true }.getInt(fragment) == 7)
                noShot()
            }
            capture("custom-extraction")
            val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
            try {
                main { host.recreate() }
                val recreated = checkNotNull(monitor.waitForActivityWithTimeout(10000) as? MainActivity)
                activity = recreated
                await("recreation") { recreated.supportFragmentManager.findFragmentByTag("extraction")?.isVisible == true }
                check(curvePrefs.getString("selected", null) == document.id)
                main {
                    val fragment = checkNotNull(recreated.supportFragmentManager.findFragmentByTag("extraction"))
                    check(fragment.javaClass.getDeclaredField("presetSlot").apply { isAccessible = true }.getInt(fragment) == 7)
                    put(document.copy(name = "Shortcut edited", temperatureC = 93))
                    recreated.select(TaskDestination.BREW)
                }
                await("edited label") { views(recreated.findViewById(android.R.id.content)).filterIsInstance<TextView>().any { it.text.toString() == "Shortcut edited" } }
                capture("edited-home")
                main { put(null); recreated.select(TaskDestination.CURVES); recreated.select(TaskDestination.BREW) }
                await("missing label") { views(recreated.findViewById(android.R.id.content)).filterIsInstance<TextView>().any { it.text.toString() == recreated.getString(R.string.curve_slot_invalid) } }
                main {
                    check(recreated.findViewById<View>(android.R.id.content).findViewWithTag<View>("product/home/direct-preset/4").performClick())
                    check(curvePrefs.getString("selected", null) == document.id)
                    check(recreated.supportFragmentManager.primaryNavigationFragment is HomeFragment)
                    noShot()
                }
                capture("missing-shortcut")
            } finally { test.removeMonitor(monitor) }
        } finally {
            try { main { curveFixture.restore(); activity?.finish() } }
            finally {
                check(shortcutPrefs.edit().apply {
                    if (shortcutDirect == null) remove("direct_start") else putBoolean("direct_start", shortcutDirect)
                }.commit())
                check(curvePrefs.edit().apply { if (selected == null) remove("selected") else putString("selected", selected) }.commit())
                check(slotPrefs.edit().apply {
                    beforeBindings.forEach { (key, binding) ->
                        if (binding == null) remove(key) else putString(key, binding)
                    }
                }.commit())
                check(beforeBindings.all { (key, binding) -> slotPrefs.getString(key, null) == binding })
                check(curvePrefs.getString("selected", null) == selected)
                check(if (originalBytes == null) !file.exists() else file.readBytes().contentEquals(originalBytes))
                check(app.history.entries == oldHistory)
            }
        }
    }
}
