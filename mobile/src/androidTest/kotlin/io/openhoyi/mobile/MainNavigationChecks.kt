package io.openhoyi.mobile

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Rect
import android.graphics.Bitmap
import java.io.File
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView

import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState

/** Exercises the rendered six-tab host, never the redirect Activities. */
internal class MainNavigationChecks(private val test: Instrumentation) {
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun checkHomeBoilerTargetSteps(host: MainPageTestHost, service: MobileService) {
        val home = host.select(TaskDestination.BREW)
        val root = checkNotNull(home.view)
        val initial = checkNotNull(service.snapshot.settings)
        fun step(key: String, delta: Int, brew: Int, steam: Int) {
            val action = if (delta < 0) "decrease" else "increase"
            val button = checkNotNull(root.findViewWithTag<Button>("product/home/$key/target-$action"))
            val deadline = SystemClock.elapsedRealtime() + 5000
            var clicked = false
            while (!clicked && SystemClock.elapsedRealtime() < deadline) {
                test.runOnMainSync {
                    if (button.isShown && button.isEnabled) clicked = button.performClick()
                }
                if (!clicked) SystemClock.sleep(50)
            }
            check(clicked) { "$key target $action never accepted a Mock input" }
            test.runOnMainSync {
                val observed = checkNotNull(service.snapshot.settings)
                check(observed.brewTemperatureC == brew && observed.steamTemperatureC == steam) {
                    "$key target $action changed the wrong Mock temperature: $observed"
                }
                check(observed.flags == initial.flags) { "Temperature changes must not toggle heating" }
                val target = checkNotNull(root.findViewWithTag<TextView>("product/home/$key/target"))
                val expected = if (key == "brew-boiler") brew else steam
                check(target.text.endsWith("$expected °C")) { "$key did not display the observed target" }
            }
        }
        val brew = initial.brewTemperatureC
        val steam = initial.steamTemperatureC
        val brewDelta = if (brew == BoilerTargetSteps.Boiler.BREW.limits.last) -1 else 1
        val steamDelta = if (steam == BoilerTargetSteps.Boiler.STEAM.limits.first) 1 else -1
        val brewAction = if (brewDelta < 0) "decrease" else "increase"
        val brewButton = checkNotNull(root.findViewWithTag<HomeBoilerTargetButton>("product/home/brew-boiler/target-$brewAction"))
        test.runOnMainSync {
            val baseline = checkNotNull(service.homeBoilerTargetInteraction(BoilerTargetSteps.Boiler.BREW, brewDelta))
            fun replaceBaseline() {
                brewButton.renderedIdentity = Any()
                brewButton.renderedIdentity = baseline
            }
            brewButton.renderedIdentity = baseline
            val now = SystemClock.uptimeMillis()
            val touch = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            try {
                brewButton.onTouchEvent(touch)
                replaceBaseline()
                check(!brewButton.performClick()) { "An old touch must not submit a target for the new baseline" }
                touch.action = android.view.MotionEvent.ACTION_CANCEL
                brewButton.onTouchEvent(touch)
            } finally { touch.recycle() }
            val confirm = android.view.KeyEvent.KEYCODE_ENTER
            brewButton.onKeyDown(confirm, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, confirm))
            replaceBaseline()
            check(!brewButton.performClick()) { "An old keyboard press must not submit a target for the new baseline" }
            brewButton.onKeyUp(confirm, android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, confirm))
            check(service.snapshot.settings?.brewTemperatureC == brew)
        }
        step("brew-boiler", brewDelta, brew + brewDelta, steam)
        step("brew-boiler", -brewDelta, brew, steam)
        step("steam-boiler", steamDelta, brew, steam + steamDelta)
        step("steam-boiler", -steamDelta, brew, steam)
    }

    private fun captureNavigationWindow(root: View, name: String): File {
        val directory = File(requireNotNull(test.targetContext.getExternalFilesDir(null)), "compact-home-navigation")
            .apply { check(mkdirs() || isDirectory) }
        val committedFrame = NativeWindowFrameEvidence(test).committedFrame(root)
        File(directory, "$name-frame.json").writeText(committedFrame.toString(2))
        val screenshot = requireNotNull(test.uiAutomation.takeScreenshot())
        try {
            File(directory, "$name.png").outputStream().use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { screenshot.recycle() }
        return directory
    }

    private fun compactHomeGeometry(host: MainPageTestHost, activeCup: Boolean, lastCurveRecorded: Boolean = false) {
        val activity = host.activity
        val real = android.graphics.Point()
        @Suppress("DEPRECATION")
        activity.windowManager.defaultDisplay.getRealSize(real)
        val density = activity.resources.displayMetrics.density
        val widthDp = real.x / density
        val heightDp = real.y / density
        val state = if (activeCup) "running" else "idle"
        val geometry = "state=$state displayPx=${real.x}x${real.y} density=$density dp=${widthDp}x${heightDp} lastCurveRecorded=$lastCurveRecorded fontScale=${activity.resources.configuration.fontScale}"
        if (kotlin.math.abs(widthDp - 720f) > 1f ||
            kotlin.math.abs(heightDp - 360f) > 1f) {
            test.sendStatus(0, Bundle().apply { putString("stream", "MAIN_HOME_720_GEOMETRY_SKIP $geometry\n") })
            return
        }
        val home = host.select(TaskDestination.BREW) as HomeFragment
        if (lastCurveRecorded) {
            val deadline = SystemClock.elapsedRealtime() + 5000
            var ready = false
            while (!ready && SystemClock.elapsedRealtime() < deadline) {
                test.runOnMainSync {
                    val root = home.view
                    ready = if (activity.isStudioStyle()) {
                        root?.findViewWithTag<View>("product/home/quick-launch")?.isShown == true &&
                            root.findViewWithTag<TextView>("product/home/quick-recipe")?.let {
                                it.isShown && it.text.isNotBlank()
                            } == true
                    } else {
                        root?.findViewWithTag<View>("product/home/last-curve/preview")?.isShown == true
                    }
                }
                if (!ready) SystemClock.sleep(50)
            }
            check(ready) { "Observed Mock use did not render the last-curve preview" }
        }
        val fixture = if (lastCurveRecorded) "idle-last-curve" else state
        val directory = captureNavigationWindow(home.requireView(), fixture)
        var geometryFailure: Throwable? = null
        test.runOnMainSync { try {
            val root = requireNotNull(home.view)
            val rootVisible = Rect()
            check(root.getGlobalVisibleRect(rootVisible) && !rootVisible.isEmpty)
            val viewport = Rect(
                rootVisible.left + root.paddingLeft,
                rootVisible.top + root.paddingTop,
                rootVisible.right - root.paddingRight,
                rootVisible.bottom - root.paddingBottom,
            )
            check(!viewport.isEmpty)
            check(root.findViewWithTag<View>("product/home/connect") == null) {
                "Home must not duplicate the shell connection/retry controls"
            }
            val duplicateStatus = requireNotNull(root.findViewWithTag<TextView>("product/home/service-status"))
            check(!duplicateStatus.isShown || duplicateStatus.text.toString() ==
                home.getString(R.string.home_manual_shot_status)) { "Home duplicated the shell machine status" }
            val tags = listOf("brew-boiler", "steam-boiler",
                "brew-boiler/toggle", "steam-boiler/toggle", "machine-mode/control", "machine-mode/logic") +
                (if (activeCup) emptyList() else (1..4).map { "direct-preset/$it" }) +
                (if (!activeCup && lastCurveRecorded) listOf("quick-launch", "quick-recipe") else emptyList())
            if (!activeCup && !lastCurveRecorded) {
                check(root.findViewWithTag<View>("product/home/quick-launch") == null) {
                    "Empty last-cup shortcut must stay hidden when no curve usage is recorded"
                }
            }
            val bounds = tags.associateWith { name ->
                val viewTag = if (name.startsWith("machine-mode/")) name else "product/home/$name"
                val view = requireNotNull(descendants(root).singleOrNull { it.tag == viewTag }) {
                    "Missing actual Home view $viewTag"
                }
                val visible = Rect()
                val shown = view.isShown
                val globalVisible = view.getGlobalVisibleRect(visible)
                check(shown && globalVisible &&
                    visible.width() == view.width && visible.height() == view.height &&
                    visible.top >= viewport.top && visible.bottom <= viewport.bottom) {
                    val ancestors = generateSequence(view as View?) { it.parent as? View }.joinToString { ancestor ->
                        val rect = Rect(); val visibleResult = ancestor.getGlobalVisibleRect(rect)
                        val location = IntArray(2); ancestor.getLocationOnScreen(location)
                        val clipping = (ancestor as? ViewGroup)?.let { "clipChildren=${it.clipChildren},clipPadding=${it.clipToPadding}" }
                        "${ancestor.javaClass.simpleName}(tag=${ancestor.tag},visibility=${ancestor.visibility},bounds=${ancestor.left}/${ancestor.top}/${ancestor.right}/${ancestor.bottom},padding=${ancestor.paddingLeft}/${ancestor.paddingTop}/${ancestor.paddingRight}/${ancestor.paddingBottom},scroll=${ancestor.scrollX}/${ancestor.scrollY},screen=${location.toList()},global=$visibleResult:$rect,$clipping)"
                    }
                    "720x360 Home $name outside page viewport: $visible viewport=$viewport view=${view.width}x${view.height} shown=$shown globalVisible=$globalVisible attached=${view.isAttachedToWindow} ancestors=$ancestors"
                }
                if (view.isClickable) check(view.width >= 48 * density && view.height >= 48 * density) {
                    "720x360 Home $name has a touch target smaller than 48dp: ${view.width}x${view.height} density=$density"
                }
                if (name.startsWith("machine-mode/")) {
                    val toggle = view as CurveEditorSegments
                    check(toggle.text.isNotBlank()) { "Machine mode label missing: $name" }
                    if (activeCup) check(!toggle.isEnabled) { "Machine mode must remain disabled during a cup: $name" }
                }
                visible
            }
            check(!Rect.intersects(bounds.getValue("machine-mode/control"), bounds.getValue("machine-mode/logic"))) {
                "Machine mode switches overlap"
            }
            check(root.findViewWithTag<View>("product/home/quick-title") == null)
            check(root.findViewWithTag<View>("product/home/preview-legend") == null)
            val modeGroup = requireNotNull(root.findViewWithTag<View>("product/home/compact-mode-group"))
            val quickRow = requireNotNull(root.findViewWithTag<View>("product/home/quick-extraction"))
            check(modeGroup.isShown && quickRow.isShown == !activeCup)
            if (!activeCup) {
                val quickBounds = Rect()
                val phoneLandscape = TaskLayoutPolicy.isPhoneLandscape(
                    portrait = false,
                    smallestScreenWidthDp = activity.resources.configuration.smallestScreenWidthDp,
                    availableHeightDp = activity.resources.configuration.screenHeightDp,
                )
                val minBottomGap = if (phoneLandscape) HoyiUi.dp(activity, 1) else 0
                val maxBottomGap = if (phoneLandscape) HoyiUi.dp(activity, 26) else HoyiUi.dp(activity, 2)
                check(quickRow.getGlobalVisibleRect(quickBounds) &&
                    viewport.bottom - quickBounds.bottom in minBottomGap..maxBottomGap) {
                    "Idle phone shortcuts bottom clearance out of range [$minBottomGap..$maxBottomGap]: $quickBounds in $viewport"
                }
                if (phoneLandscape) {
                    val boilers = root.findViewWithTag<MachineHomeView>("product/home/boilers")
                    val sparePx = viewport.height() - quickBounds.height() - (boilers?.naturalLandscapeHeight ?: 0)
                    if (sparePx >= HoyiUi.dp(activity, 12)) {
                        check(viewport.bottom - quickBounds.bottom >= HoyiUi.dp(activity, 8)) {
                            "Idle phone shortcuts with spare height ($sparePx px) were not lifted off the bottom edge: $quickBounds in $viewport"
                        }
                    }
                }
            }
            if (TaskLayoutPolicy.isPhoneLandscape(
                    portrait = false,
                    smallestScreenWidthDp = activity.resources.configuration.smallestScreenWidthDp,
                    availableHeightDp = activity.resources.configuration.screenHeightDp,
                )
            ) {
                val summary = requireNotNull(activity.window.decorView.findViewWithTag<View>("task-shell-compact-summary")) {
                    "Missing pinned compact hardware summary card on phone landscape rail"
                }
                val summaryVisible = Rect()
                check(summary.isShown && summary.getGlobalVisibleRect(summaryVisible) &&
                    summaryVisible.width() == summary.width && summaryVisible.height() == summary.height &&
                    summary.height >= 48 * density && summary.isClickable) {
                    "Pinned compact hardware summary card not fully visible or reachable: $summaryVisible size=${summary.width}x${summary.height}"
                }
            }
            val isolatedModes = MachineModeControls(activity) { error("No writes in label stability check") }
            isolatedModes.render(null)
            isolatedModes.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            isolatedModes.layout(0, 0, isolatedModes.measuredWidth, isolatedModes.measuredHeight)
            val modeLabels = descendants(isolatedModes).filterIsInstance<CurveEditorSegments>()
            check(modeLabels.map { it.text.toString() } == listOf(
                activity.getString(R.string.curve_control_pressure), activity.getString(R.string.curve_control_constant)))
            check(modeLabels.all { !it.isEnabled && it.alpha < 1f })
            check(modeLabels.all { it.contentDescription == activity.getString(R.string.machine_mode_missing) })
            if (android.os.Build.VERSION.SDK_INT >= 30) check(modeLabels.all {
                it.stateDescription == activity.getString(R.string.machine_mode_missing)
            })
            val labels = modeLabels.flatMap { descendants(it).filterIsInstance<android.widget.TextView>() }
            check(labels.size == 4 && labels.all { !it.isEnabled && !it.isClickable })
            modeLabels.forEach { it.selectFromUser(!it.checked) }
            check(modeLabels.none { it.checked }) { "Disabled mode changed selection" }
            val labelLayouts = labels.map { requireNotNull(it.layout) }
            repeat(20) { isolatedModes.render(null) }
            check(modeLabels.none { it.isLayoutRequested }) { "Unchanged machine labels requested layout" }
            check(labels.map { it.layout } == labelLayouts) { "Unchanged machine labels discarded their text layouts" }
            val owner = HomeFragment::class.java.getDeclaredField("service")
                .apply { isAccessible = true }.get(home) as? MobileService
            val original = owner?.snapshot
            if (owner != null && original != null) {
                val snapshotField = MobileService::class.java.getDeclaredField("snapshot").apply { isAccessible = true }
                try {
                    for (state in listOf(io.openhoyi.session.DeviceState.DISCONNECTED,
                        io.openhoyi.session.DeviceState.CONNECTING, io.openhoyi.session.DeviceState.SYNCHRONIZING)) {
                        snapshotField.set(owner, original.copy(coffeeState = state, settings = null))
                        isolatedModes.render(owner)
                        check(modeLabels.all { !it.isEnabled && it.text.toString() != "—" })
                        check(modeLabels.all { it.contentDescription == activity.getString(R.string.machine_mode_missing) })
                    }
                    original.settings?.let { settings ->
                        for ((bits, labels) in listOf(
                            0x00 to listOf(R.string.curve_control_pressure, R.string.curve_control_constant),
                            0x80 to listOf(R.string.curve_control_pressure, R.string.curve_control_follow),
                            0x40 to listOf(R.string.curve_control_flow, R.string.curve_control_slow),
                            0xC0 to listOf(R.string.curve_control_flow, R.string.curve_control_fast))) {
                            snapshotField.set(owner, original.copy(settings = settings.copy(flags = bits)))
                            isolatedModes.render(owner)
                            check(modeLabels.map { it.text.toString() } == labels.map(activity::getString))
                            check(modeLabels.map { it.checked } == listOf(bits and 0x40 != 0, bits and 0x80 != 0))
                            check(modeLabels.all { it.isEnabled == MachineSettingsEditGate.allowed(owner) })
                            // Switch restores its platform on/off state description when the override is cleared.
                            if (android.os.Build.VERSION.SDK_INT >= 30) check(modeLabels.all {
                                it.stateDescription != activity.getString(R.string.machine_mode_missing)
                            })
                        }
                    }
                } finally {
                    snapshotField.set(owner, original)
                    isolatedModes.render(owner)
                }
            }
            File(directory, "$fixture.txt").writeText(geometry + "\n" +
                bounds.entries.joinToString("\n") { (tag, rect) -> "$tag=$rect" } + "\n")
            if (activeCup) {
                val stop = descendants(root).singleOrNull { it.tag == "product/home/dock" && it.isShown }
                    ?: descendants(root).filterIsInstance<android.widget.Button>().singleOrNull {
                        it.text.toString() == activity.getString(R.string.home_stop) && it.isShown
                    }
                    ?: error("Active Mock cup has no fixed Home action")
                val stopBounds = Rect()
                check(stop.getGlobalVisibleRect(stopBounds) && stopBounds.height() > 0)
                check(stopBounds.width() == stop.width && stopBounds.height() == stop.height &&
                    stop.width >= 48 * density && stop.height >= 48 * density)
                check(home.view?.findViewWithTag<View>("product/home/last-curve")?.isShown == false) {
                    "Last-curve action must hide with presets during an active cup"
                }
                for (name in tags) check(!Rect.intersects(stopBounds, bounds.getValue(name))) {
                    "Active Home action overlaps $name"
                }
            }
        } catch (failure: Throwable) { geometryFailure = failure } }
        geometryFailure?.let { throw it }
        test.sendStatus(0, Bundle().apply { putString("stream", "MAIN_HOME_720_GEOMETRY_PASS $geometry\n") })
    }

    /** Read-only compact viewport check against existing user presets; never seeds or starts a cup. */
    fun runHomeOnly() {
        check(BuildConfig.MOCK_MODE && test.targetContext.packageName == "io.openhoyi.mobile.mock")
        val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
        var activity: MainActivity? = null
        try {
            test.runOnMainSync {
                test.targetContext.startActivity(android.content.Intent(test.targetContext, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.BREW.name))
            }
            activity = test.waitForMonitorWithTimeout(monitor, 10000) as? MainActivity
                ?: error("Home Activity launch timed out after 10s")
            test.waitForIdleSync()
            test.runOnMainSync {
                val page = requireNotNull(activity)
                val controls = MachineModeControls(page) { error("Disabled controls must not dispatch") }
                controls.render(null)
                val width = (page.resources.displayMetrics.density * 240).toInt()
                controls.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                controls.layout(0, 0, controls.measuredWidth, controls.measuredHeight)
                val segments = descendants(controls).filterIsInstance<CurveEditorSegments>()
                check(segments.size == 2 && segments.none { it.isEnabled })
                segments.forEach { segment ->
                    segment.selectFromUser(true)
                    check(!segment.checked)
                    val labels = descendants(segment).filterIsInstance<android.widget.TextView>()
                    check(labels.size == 2 && labels.all { !it.isEnabled && !it.isClickable && it.lineCount == 1 })
                }
                var calls = 0
                val segment = CurveEditorSegments(page, TaskProductVisualStyle(page), "压力", "流量")
                segment.onSelected = { calls++ }
                segment.selectFromUser(true); check(segment.checked && calls == 1)
                segment.select(false); check(calls == 1)
                segment.isEnabled = false; segment.selectFromUser(true); check(!segment.checked && calls == 1)
                segment.isEnabled = true; segment.selectFromUser(true); check(segment.checked && calls == 2)
            }
            compactHomeGeometry(MainPageTestHost(test, requireNotNull(activity)), activeCup = false)
        } finally {
            test.removeMonitor(monitor)
            activity?.let { page -> test.runOnMainSync { page.finish() } }
        }
    }

    private fun startupAndRestore(destination: TaskDestination) {
        val tag = "root:${destination.name}"
        var activity = MainPageTestHost.launch(test, destination).activity
        fun assertAttached(): Int {
            val pageId = MainActivity::class.java.getDeclaredField("pageId")
                .apply { isAccessible = true }.getInt(activity)
            val container = requireNotNull(activity.findViewById<FrameLayout>(pageId)) {
                "$destination page container missing from MainActivity window"
            }
            check(container.tag == "task-tab-content" && container.isAttachedToWindow)
            val fragment = MainPageTestHost(test, activity).active(tag)
            check(fragment.id == pageId && fragment.view?.parent === container) {
                "$destination Fragment is not attached to its saved page container"
            }
            return pageId
        }
        try {
            val initialPageId = assertAttached()
            val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
            try {
                test.runOnMainSync { activity.recreate() }
                activity = test.waitForMonitorWithTimeout(monitor, 10000) as? MainActivity
                    ?: error("$destination MainActivity recreation was not observed")
                test.waitForIdleSync()
            } finally { test.removeMonitor(monitor) }
            check(assertAttached() == initialPageId) {
                "$destination page container ID changed across Fragment restoration"
            }
        } finally { test.runOnMainSync { activity.finish() }; test.waitForIdleSync() }
    }

    private fun shellThemeStates(activity: MainActivity) {
        for (night in listOf(false, true)) {
            val config = android.content.res.Configuration(activity.resources.configuration).apply {
                uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (night) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
            }
            val context = android.view.ContextThemeWrapper(activity.createConfigurationContext(config), R.style.MobileTheme)
            val chrome = TaskShellVisualStyle(context)
            val action = android.widget.Button(context)
            chrome.action(action)
            action.isEnabled = true
            val enabledInk = action.currentTextColor
            action.isEnabled = false
            check(action.currentTextColor != enabledInk && action.currentTextColor != chrome.surface) {
                "Device action needs a distinct readable disabled state: night=$night"
            }
            action.isEnabled = true
            check(action.currentTextColor == enabledInk)
            val size = HoyiUi.dp(activity, 24)
            fun paintedPixels(icon: HomeVisualIcon): Int {
                icon.layout(0, 0, size, size)
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                try {
                    icon.draw(android.graphics.Canvas(bitmap))
                    return (0 until size).sumOf { x -> (0 until size).count { y -> bitmap.getPixel(x,y) ushr 24 > 0 } }
                } finally { bitmap.recycle() }
            }
            val regular = paintedPixels(HomeVisualIcon(context, "bean", chrome.ink))
            val shell = paintedPixels(HomeVisualIcon(context, "bean", chrome.ink, chrome.iconStrokeDp, chrome.solidIcons))
            check(shell > regular) { "Shell glyph should have more visual weight: night=$night" }
        }
    }

    /** Same view tree crosses rail/short-rail/phone/rail without touching device controls. */
    private fun adaptiveRailPlacement(activity: MainActivity) {
        val frame = TaskPageFrame.host(activity, TaskProductVisualStyle(activity), { TaskDestination.BREW }, {})
        val status = TaskShellStatusView(activity, { error("Unexpected sleep") }, { error("Unexpected scale") },
            { error("Unexpected reconnect") }, { error("Unexpected disconnect") })
        frame.installShellStatus(status)
        val draft = EditText(activity).apply { setText("unsent draft"); setSelection(3) }
        frame.pageContent.addView(draft)
        for ((widthDp, heightDp) in listOf(1137 to 668, 780 to 300, 1137 to 240, 360 to 640, 1137 to 668)) {
            val width = HoyiUi.dp(activity, widthDp)
            val height = HoyiUi.dp(activity, heightDp)
            frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            frame.layout(0, 0, width, height)
            check(draft.parent === frame.pageContent && draft.text.toString() == "unsent draft" && draft.selectionStart == 3)
            check(descendants(frame.navigation).count { it.tag?.toString()?.startsWith("task-nav:") == true } == 6)
            fun font(view: android.widget.TextView, sizeSp: Float) {
                val expected = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    sizeSp, activity.resources.displayMetrics)
                check(kotlin.math.abs(view.textSize - expected) < 0.5f) { "${view.tag} incorrect size after $widthDp/$heightDp" }
            }
            val rail = widthDp >= 600
            val studio = activity.isStudioStyle()
            val compactStudioRail = studio && activity.isStudioCompactLandscape()
            descendants(frame.navigation).filterIsInstance<android.widget.TextView>().forEach { label ->
                val itemTag = (label.parent as? View)?.tag?.toString()
                if (itemTag == "task-nav:${TaskDestination.BREW.name}") {
                    val expectedText = NavHomeWordmark.displayText(if (rail) TaskNavigationMode.RAIL else TaskNavigationMode.BOTTOM)
                    check(label.text.toString() == expectedText) { "Wrong brand label after $widthDp/$heightDp: ${label.text}" }
                    val expectedSp = if (rail) NavHomeWordmark.railSpec(compactStudioRail).hoyiSizeSp
                        else NavHomeWordmark.bottomSizeSp(studio)
                    font(label, expectedSp)
                } else {
                    val expectedSp = if (rail) (if (compactStudioRail) 14f else 16f)
                        else (if (studio) 11f else 14f)
                    font(label, expectedSp)
                }
            }
            for (tag in listOf("task-shell-coffee-name", "task-shell-scale-name", "task-shell-sleep",
                "task-shell-scale-reconnect", "task-shell-scale-disconnect")) {
                font(requireNotNull(status.findViewWithTag<android.widget.TextView>(tag)), if (rail) 16f else 14f)
            }
            for (tag in listOf("task-shell-coffee-status", "task-shell-scale")) {
                font(requireNotNull(status.findViewWithTag<android.widget.TextView>(tag)), if (rail) 15f else 14f)
            }
            if (widthDp >= 600) {
                check(frame.mode == TaskNavigationMode.RAIL)
                val scroll = frame.findViewWithTag<android.widget.ScrollView>("task-rail-scroll")
                val column = scroll.getChildAt(0) as android.widget.LinearLayout
                val inset = if (activity.resources.configuration.smallestScreenWidthDp >= 600) HoyiUi.dp(activity, 4) else 0
                val zh = activity.resources.configuration.locales[0].language == "zh"
                val contentWidthDp = kotlin.math.ceil(
                    maxOf(HoyiUi.dp(activity, 104), frame.navigation.requiredRailWidth(), status.requiredRailWidth()) /
                        activity.resources.displayMetrics.density
                ).toInt()
                if (!studio || compactStudioRail) {
                    check(contentWidthDp == 104) { "Classic/compact rail width must remain 104dp, got ${contentWidthDp}dp" }
                } else if (zh) {
                    val maxZhDp = if (activity.resources.configuration.fontScale > 1.01f) 116 else 112
                    check(contentWidthDp <= maxZhDp) { "Studio zh rail width bloated beyond ${maxZhDp}dp: ${contentWidthDp}dp" }
                }
                val contentWidth = HoyiUi.dp(activity, contentWidthDp)
                check(scroll.paddingLeft == inset && scroll.paddingRight == inset)
                check(scroll.width == contentWidth + 2 * inset && column.width == contentWidth)
                check(frame.navigation.width == contentWidth && status.width == contentWidth) { "Rail content width changed" }
                check(status.parent === column && frame.navigation.parent === column) { "Devices left the navigation rail" }
                check(status.top >= frame.navigation.bottom && scroll.right <= frame.pageContent.left)
                if (heightDp == 668) check(column.height <= scroll.height) { "Tablet rail should fit without scrolling" }
                else check(column.height > scroll.height) { "Short rail must scroll as a whole" }
                if (heightDp == 300) {
                    val settings = frame.navigation.findViewWithTag<View>("task-nav:SETTINGS")
                    check(frame.navigation.top + settings.bottom <= scroll.height) {
                        "Phone rail spent space on gaps before fitting the sixth 48dp destination"
                    }
                }
                val targets = descendants(column).filter {
                    it.tag?.toString()?.startsWith("task-nav:") == true ||
                        it.tag in setOf("task-shell-coffee-facts", "task-shell-scale-facts", "task-shell-sleep",
                            "task-shell-scale-reconnect", "task-shell-scale-disconnect") && it.visibility == View.VISIBLE
                }
                for (target in targets) {
                    val bounds = Rect(0, 0, target.width, target.height)
                    column.offsetDescendantRectToMyCoords(target, bounds)
                    scroll.scrollTo(0, bounds.top)
                    check(bounds.top >= scroll.scrollY && bounds.bottom <= scroll.scrollY + scroll.height) {
                        "${target.tag} is unreachable in ${widthDp}x$heightDp"
                    }
                }
                scroll.scrollTo(0, 0)
            } else {
                check(frame.mode == TaskNavigationMode.BOTTOM && status.parent === frame.pageContent)
                check(frame.navigation.parent === frame)
            }
        }
    }

    /** Small UI regression: no extraction or device action is invoked. */
    fun runInlineOnly() {
        check(BuildConfig.MOCK_MODE && test.targetContext.packageName == "io.openhoyi.mobile.mock")
        val host = MainPageTestHost.launch(test)
        val activity = host.activity
        try {
            test.runOnMainSync {
                shellThemeStates(activity)
                adaptiveRailPlacement(activity)
                val studio = activity.isStudioStyle()
                val standardRailWidthDp = if (studio) {
                    val probe = TaskNavigationView(activity, TaskProductVisualStyle(activity))
                    kotlin.math.ceil(maxOf(HoyiUi.dp(activity, 104), probe.requiredRailWidth()) /
                        activity.resources.displayMetrics.density).toInt()
                } else 80
                for ((mode, compact, widthDp) in listOf(
                    Triple(TaskNavigationMode.RAIL, false, standardRailWidthDp),
                    Triple(TaskNavigationMode.RAIL, true, if (studio) standardRailWidthDp else 104),
                    Triple(TaskNavigationMode.BOTTOM, false, 360))) {
                    var selected = TaskDestination.BREW
                    val nav = TaskNavigationView(activity, TaskProductVisualStyle(activity),
                        destinationProvider = { selected }, onDestination = { selected = it })
                    nav.render(mode, includeTools = true, compactRailGapDp = if (compact) 8 else null)
                    val width = HoyiUi.dp(activity, widthDp)
                    nav.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    nav.layout(0, 0, width, nav.measuredHeight)
                    for (item in descendants(nav).filterIsInstance<android.widget.LinearLayout>()
                        .filter { it.tag?.toString()?.startsWith("task-nav:") == true }) {
                        val glyph = item.getChildAt(0)
                        val label = item.getChildAt(1) as android.widget.TextView
                        if (mode == TaskNavigationMode.RAIL) {
                            check(item.orientation == android.widget.LinearLayout.HORIZONTAL)
                            check(glyph.right <= label.left && label.right <= item.width) { "${item.tag} overlaps or overflows" }
                            check(kotlin.math.abs((glyph.top + glyph.bottom) - (label.top + label.bottom)) <= 2)
                        } else {
                            check(item.orientation == android.widget.LinearLayout.VERTICAL) { "${item.tag} is not stacked in bottom mode" }
                            check(glyph.bottom <= label.top && label.bottom <= item.height)
                            check(kotlin.math.abs((glyph.left + glyph.right) - (label.left + label.right)) <= 2)
                        }
                        check(label.width > 0 && (0 until label.lineCount).all { label.layout.getEllipsisCount(it) == 0 })
                        check(label.layout.height <= label.height && label.layout.getLineEnd(label.lineCount - 1) == label.text.length)
                        val destination = TaskDestination.valueOf(item.tag.toString().substringAfter(':'))
                        val fullLabel = when (destination) {
                            TaskDestination.BREW -> NavHomeWordmark.CONTENT_DESCRIPTION
                            TaskDestination.SCALE -> activity.getString(R.string.scale_title)
                            else -> label.text
                        }
                        check(item.isFocusable && item.contentDescription == fullLabel)
                        if (destination == TaskDestination.BREW) {
                            check(label.text.toString() == NavHomeWordmark.displayText(mode)) {
                                "Wrong brand label in $mode: ${label.text}"
                            }
                            val expectedLines = if (mode == TaskNavigationMode.RAIL) 2 else 1
                            check(label.lineCount == expectedLines) {
                                "Wrong brand line count in $mode: ${label.lineCount}"
                            }
                        }
                        if (destination == TaskDestination.SCALE) {
                            val expected = when {
                                mode == TaskNavigationMode.BOTTOM -> activity.getString(R.string.task_scale_bottom_tab)
                                studio && mode == TaskNavigationMode.RAIL -> activity.getString(R.string.task_scale_studio_tab)
                                else -> activity.getString(R.string.scale_title)
                            }
                            check(label.text.toString() == expected) { "Wrong scale label in $mode: ${label.text}" }
                        }
                        check(item.isSelected == (destination == TaskDestination.BREW))
                        check(item.performClick() && selected == destination)
                    }
                }
            }
            for ((device, textTag) in listOf("coffee" to "name", "coffee" to "status", "scale" to "name", "scale" to "")) {
                host.select(TaskDestination.BEANS)
                test.runOnMainSync {
                    val root = activity.window.decorView
                    val suffix = if (textTag.isEmpty()) "" else "-$textTag"
                    val text = descendants(root).single { it.tag == "task-shell-$device$suffix" }
                    val facts = text.parent as android.widget.LinearLayout
                    check(facts.tag == "task-shell-$device-facts" && facts.isClickable && facts.isFocusable)
                    check(facts.orientation == android.widget.LinearLayout.VERTICAL && facts.childCount == 2)
                    check(facts.height >= HoyiUi.dp(activity, 48))
                    check(facts.performClick())
                }
                test.waitForIdleSync()
                val settings = host.active("root:SETTINGS") as AppSettingsFragment
                fun assertDevicesAnchor() {
                    test.runOnMainSync {
                        val root = requireNotNull(settings.view)
                        val heading = descendants(root).single { it.tag == "settings/heading/devices" }
                        val scroll = descendants(root).single { it.tag == "settings/document/scroll" } as android.widget.ScrollView
                        val visible = Rect()
                        check(heading.getGlobalVisibleRect(visible) && scroll.scrollY == 0) { "$device text did not target devices" }
                    }
                }
                assertDevicesAnchor()
                test.runOnMainSync { settings.openSection("machine") }
                test.waitForIdleSync()
                test.runOnMainSync {
                    val root = requireNotNull(settings.view)
                    val machine = root.findViewWithTag<View>("settings/heading/machine")
                    val devices = root.findViewWithTag<View>("settings/heading/devices")
                    check(machine.getGlobalVisibleRect(Rect()) && !devices.getGlobalVisibleRect(Rect())) {
                        "Machine deep link must switch the active category before repeated Device entry"
                    }
                }
                test.runOnMainSync {
                    check(descendants(activity.window.decorView).single { it.tag == "task-shell-$device-facts" }.performClick())
                }
                test.waitForIdleSync()
                assertDevicesAnchor()
                test.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
                test.waitForIdleSync()
                host.active("root:BEANS")
            }
            test.sendStatus(0, Bundle().apply { putString("stream", "NAV_INLINE_CHECKS_PASSED adaptiveRail=true draftRetained=true layouts=3 deviceTextEntries=4 repeatedAnchor=true backOrigin=true noExtraction=true\n") })
        } finally { test.runOnMainSync { activity.finish() }; test.waitForIdleSync() }
    }

    /** Bounded, non-extracting settings regression for a user's Mock tablet. */
    fun runSettingsOnly() {
        check(BuildConfig.MOCK_MODE && test.targetContext.packageName == "io.openhoyi.mobile.mock")
        test.sendStatus(0, Bundle().apply { putString("stream", "SETTINGS_NAVIGATION_START boundedLaunch=true noExtraction=true\n") })
        val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
        var activity: MainActivity? = null
        val prefs = test.targetContext.getSharedPreferences("scale_tool", android.content.Context.MODE_PRIVATE)
        val originalPrecision = prefs.getBoolean("one_decimal", false)
        try {
            test.runOnMainSync {
                test.targetContext.startActivity(android.content.Intent(test.targetContext, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(MainActivity.EXTRA_INITIAL_DESTINATION, TaskDestination.SETTINGS.name))
            }
            activity = test.waitForMonitorWithTimeout(monitor, 10000) as? MainActivity
                ?: error("Settings Activity launch timed out after 10s")
            val page = requireNotNull(activity)
            test.waitForIdleSync()
            test.sendStatus(0, Bundle().apply { putString("stream", "SETTINGS_NAVIGATION_LAUNCHED\n") })
            test.runOnMainSync {
                val settings = page.supportFragmentManager.primaryNavigationFragment as AppSettingsFragment
                val root = requireNotNull(settings.view)
                val machineIndex = descendants(root).single { it.tag == "settings/category/machine" }
                val scaleIndex = descendants(root).single { it.tag == "settings/category/device" }
                val summary = descendants(root).single { it.tag == "settings-machine-summary" }
                check(SettingsCategory.entries.all { root.findViewWithTag<View>("settings/category/${it.key}").isShown })
                for (boiler in listOf("brew", "steam")) {
                    val row = root.findViewWithTag<View>("product/settings/machine/$boiler/row") as SettingsBoilerTargetRow
                    val controls = descendants(row)
                    check(controls.none { it is EditText })
                    check(controls.count { it.tag == "settings/machine/target-step/-1" } == 1 &&
                        controls.count { it.tag == "settings/machine/target-step/1" } == 1)
                }
                check(root.findViewWithTag<View>("settings/devices/overview-card").isShown)
                check(root.findViewWithTag<Button>("settings/devices/hub-enter").isShown)
                val input = descendants(root).filterIsInstance<EditText>().first()
                val originalDraft = input.text.toString()
                input.setText("94")
                scaleIndex.performClick(); check(summary.isAttachedToWindow)
                machineIndex.performClick(); check(input.text.toString() == "94")
                page.openScaleFromSettings(); page.showExtraction()
                page.onBackPressedDispatcher.onBackPressed()
                check(page.supportFragmentManager.primaryNavigationFragment is ScaleFragment)
                page.onBackPressedDispatcher.onBackPressed()
                check(page.supportFragmentManager.primaryNavigationFragment is AppSettingsFragment)
                input.setText(originalDraft)
            }
            test.sendStatus(0, Bundle().apply { putString("stream", "SETTINGS_NAVIGATION_PASSED anchorDraft=true persistentStatus=true precisionSaved=true overlayFirst=true scaleOrigin=true noExtraction=true\n") })
        } finally {
            prefs.edit().putBoolean("one_decimal", originalPrecision).commit()
            test.removeMonitor(monitor)
            activity?.let { page -> test.runOnMainSync { page.finish() } }
        }
    }

    private fun checkHistoryLanding(host: MainPageTestHost, history: HistoryFragment, previousId: String? = null): String? {
        var selectedId: String? = null
        test.runOnMainSync {
            val page = requireNotNull(history.view)
            val collection = requireNotNull(page.findViewWithTag<TaskCollectionLayout>("task-collection"))
            val list = requireNotNull(page.findViewWithTag<ListView>("product/history/list"))
            val detail = host.viewField<View>(history, "detailContent")
            check(collection.browserBody.isShown && !collection.detailRequested)
            val entries = (0 until list.count).map { list.getItemAtPosition(it) as ShotHistory.Entry }
            val restored = entries.firstOrNull { it.id == previousId }
            val expected = restored ?: if (collection.detailBody.isShown) entries.firstOrNull() else null
            selectedId = expected?.id
            check(detail.tag == expected?.let { "history-selection-${it.id}" })
            for (index in 0 until list.childCount) {
                val entry = entries[list.firstVisiblePosition + index]
                val row = list.getChildAt(index)
                check(row.isActivated == (entry.id == selectedId))
                val prefix = "product/history/list/${entry.id}"
                val time = requireNotNull(row.findViewWithTag<TextView>("$prefix/time"))
                check(Regex("[0-9]{2}:[0-9]{2}:[0-9]{2}$").containsMatchIn(time.text))
                val timing = requireNotNull(row.findViewWithTag<TextView>("$prefix/metadata/timing"))
                check(timing.text.toString().replace('\u00a0', ' ') == host.activity.shotTimingSummary(entry))
                val scale = requireNotNull(row.findViewWithTag<TextView>("$prefix/metadata/scale"))
                check(scale.visibility == View.VISIBLE && (entry.weightHundredthsGram == null) == scale.text.endsWith("—"))
                val status = requireNotNull(row.findViewWithTag<TextView>("$prefix/status"))
                check((entry.status == ShotHistory.Status.ENDED) == (status.visibility == View.GONE))
            }
        }
        return selectedId
    }

    private fun checkHistoryBrowser(host: MainPageTestHost, history: HistoryFragment) {
        val page = requireNotNull(history.view)
        val activity = host.activity

        fun source(label: Int) = descendants(page).filterIsInstance<TextView>()
            .single { it.isShown && it.text.toString() == activity.getString(label) }
        fun rulesDialog() = MainActivity::class.java.getDeclaredField("transientDialogs").apply { isAccessible = true }
            .get(activity).let { it as List<*> }.filterIsInstance<android.app.AlertDialog>().last { it.isShowing }

        fun checkSource(label: Int, rules: Int) {
            test.runOnMainSync {
                val collection = requireNotNull(page.findViewWithTag<TaskCollectionLayout>("task-collection"))
                val controls = requireNotNull(collection.browserBody.findViewWithTag<ViewGroup>("product/history/sources"))
                check(page.findViewWithTag<View>("product/history/header") == null)
                check(collection.browserBody.findViewWithTag<View>("product/history/compare-entry") == null)
                check(descendants(controls).filterIsInstance<TextView>().none { it.text == activity.getString(R.string.history_legacy_tab) })
                if (collection.detailBody.isShown) {
                    val browserWidthDp = collection.browserBody.width / activity.resources.displayMetrics.density
                    check(browserWidthDp in 279f..301f) { "History list was $browserWidthDp dp wide in split view" }
                }
                check(source(label).isSelected)
                val count = requireNotNull(controls.findViewWithTag<TextView>("product/history/count"))
                val list = requireNotNull(collection.browserBody.findViewWithTag<ListView>("product/history/list"))
                check(count.text.toString() == list.count.toString() || count.text.toString() == "—")
                val visible = Rect()
                val minimum = HoyiUi.dp(activity, 48)
                check(count.isShown && count.getGlobalVisibleRect(visible) &&
                    visible.width() >= minimum && visible.height() >= minimum)
                val menu = requireNotNull(controls.findViewWithTag<View>("product/history/io-menu"))
                val sameRow = listOf(source(R.string.history_local_tab), source(R.string.journal_tab), menu).map { control ->
                    Rect().apply { check(control.getGlobalVisibleRect(this)) }
                }
                check(sameRow.maxOf { it.top } < sameRow.minOf { it.bottom })
                check(count.performClick())
                val dialog = rulesDialog()
                check(dialog.findViewById<TextView>(android.R.id.message).text.toString()
                    .contains(activity.getString(rules)))
                dialog.dismiss()
                if (list.count == 0) {
                    val empty = requireNotNull(collection.browserBody.findViewWithTag<Button>("product/history/empty-compare"))
                    check(empty.isShown)
                    check(empty.performClick())
                }
            }
            test.waitForIdleSync()
            test.runOnMainSync {
                val list = requireNotNull(page.findViewWithTag<ListView>("product/history/list"))
                if (list.count == 0) {
                    val picker = activity.supportFragmentManager.findFragmentByTag("history-cup-picker") as? androidx.fragment.app.DialogFragment
                    checkNotNull(picker) { "Empty history did not open the cup picker" }
                    picker.dismiss()
                }
            }
            test.waitForIdleSync()
        }

        checkSource(R.string.history_local_tab, R.string.history_browser_local_retention)
        test.runOnMainSync { check(source(R.string.journal_tab).performClick()) }
        test.waitForIdleSync()
        checkSource(R.string.journal_tab, R.string.history_browser_journal_retention)
        val legacyMonitor = test.addMonitor(LegacyHistoryActivity::class.java.name, null, false)
        var legacy: LegacyHistoryActivity? = null
        try {
            test.runOnMainSync {
                check(page.findViewWithTag<View>("product/history/io-menu").performClick())
                val dialog = HistoryFragment::class.java.getDeclaredField("toolsDialog").apply { isAccessible = true }
                    .get(history) as android.app.AlertDialog
                val legacyButton = requireNotNull(dialog.window?.decorView?.findViewWithTag<Button>("product/history/open-legacy"))
                check(legacyButton.text.toString() == activity.getString(R.string.history_browser_legacy_menu))
                check(legacyButton.performClick())
            }
            legacy = test.waitForMonitorWithTimeout(legacyMonitor, 10000) as? LegacyHistoryActivity
            checkNotNull(legacy) { "History tools did not open legacy read-only records" }
        } finally {
            test.removeMonitor(legacyMonitor)
            legacy?.let { test.runOnMainSync { it.finish() } }
            test.waitForIdleSync()
        }
        val resumeDeadline = SystemClock.elapsedRealtime() + 5000
        var historyResumed = false
        while (!historyResumed && SystemClock.elapsedRealtime() < resumeDeadline) {
            test.runOnMainSync {
                historyResumed = runCatching { host.active("root:HISTORY") === history }.getOrDefault(false)
            }
            if (!historyResumed) SystemClock.sleep(50)
        }
        check(host.active("root:HISTORY") === history)
        test.runOnMainSync { check(source(R.string.journal_tab).isSelected) }
        test.runOnMainSync { check(source(R.string.history_local_tab).performClick()) }
        test.waitForIdleSync()
    }

    private fun checkSettingsLabelsStayIdle(host: MainPageTestHost) {
        val root = requireNotNull(host.select(TaskDestination.SETTINGS).view)
        val watched = test.run {
            lateinit var children: List<TextView>
            runOnMainSync {
                children = listOf(
                    requireNotNull(root.findViewWithTag("settings/devices/tile/coffee/status")),
                    requireNotNull(root.findViewWithTag("settings/devices/tile/scale/status")),
                )
            }
            children
        }
        var sameValueWrites = 0
        val watchers = watched.map { view ->
            object : android.text.TextWatcher {
                private var before = ""
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {
                    before = text.toString()
                }
                override fun onTextChanged(text: CharSequence?, start: Int, beforeCount: Int, count: Int) {
                    if (text.toString() == before) sameValueWrites++
                }
                override fun afterTextChanged(text: android.text.Editable?) = Unit
            }.also { watcher -> test.runOnMainSync { view.addTextChangedListener(watcher) } }
        }
        val contentEvents = java.util.concurrent.atomic.AtomicInteger()
        var layouts = 0
        val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener { layouts++ }
        val automation = test.uiAutomation
        try {
            test.runOnMainSync { root.viewTreeObserver.addOnGlobalLayoutListener(layoutListener) }
            automation.setOnAccessibilityEventListener { event ->
                if (event.packageName?.toString() == test.targetContext.packageName &&
                    event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                    contentEvents.incrementAndGet()
                }
            }
            // The visible Settings observer polls at 500 ms. Wait through at least two callbacks.
            SystemClock.sleep(1200)
            test.runOnMainSync { check(sameValueWrites == 0) { "Idle Settings rewrote unchanged label text $sameValueWrites times" } }
        } finally {
            automation.setOnAccessibilityEventListener(null)
            test.runOnMainSync {
                root.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
                watched.zip(watchers).forEach { (view, watcher) -> view.removeTextChangedListener(watcher) }
            }
        }
        test.sendStatus(0, Bundle().apply { putString("stream", "SETTINGS_IDLE_LABELS_PASSED sameValueWrites=0 contentEvents=${contentEvents.get()} globalLayouts=$layouts windowMs=1200\n") })
    }

    private fun checkLibraryPreparationAfterCompletedCup(host: MainPageTestHost, service: MobileService) {
        val activity = host.activity
        val curves = (activity.application as MobileApplication).curves
        val preferences = activity.getSharedPreferences("curves", android.content.Context.MODE_PRIVATE)
        val previousSelection = preferences.getString("selected", null)
        val completed = host.active("extraction") as ExtractionFragment
        test.waitForIdleSync()
        val traceDeadline = SystemClock.elapsedRealtime() + 3000
        var renderedTrace = false
        while (!renderedTrace && SystemClock.elapsedRealtime() < traceDeadline) {
            renderedTrace = BoundedInstrumentationMain.run("Wait for finished Mock cup trace") {
                host.viewField<ExtractionOverlayView>(completed, "chart").points.isNotEmpty()
            }
            if (!renderedTrace) SystemClock.sleep(50)
        }
        val (completedId, completedCurve, completedPoints) = BoundedInstrumentationMain.run("Finished Mock cup") {
            check(service.shotState == ExtractionState.ENDED_OBSERVED)
            check(host.viewField<ExtractionOverlayView>(completed, "chart").points.isNotEmpty()) {
                "The finished Mock cup needs a displayed trace before changing curves"
            }
            Triple(requireNotNull(service.chartTraceIdentity), requireNotNull(service.chartCurveId),
                service.chartPoints.toList())
        }
        captureNavigationWindow(completed.requireView(), "curve-library-completed-cup")

        val library = host.select(TaskDestination.CURVES)
        val libraryRoot = library.requireView()
        val search = descendants(libraryRoot).filterIsInstance<EditText>().single()
        val results = requireNotNull(libraryRoot.findViewWithTag<ListView>("product/curve-library/results"))
        val originalQuery = search.text.toString()
        try {
            val differentCurve = "factory-v3-001"
            check(differentCurve != completedCurve)
            for (curveId in listOf(differentCurve, completedCurve)) {
                host.select(TaskDestination.CURVES)
                val chosen = requireNotNull(curves.find(curveId))
                BoundedInstrumentationMain.run("Search the real curve library") {
                    if (!results.isShown) check(host.viewField<Button>(library, "detailBack").performClick())
                    search.setText(chosen.id)
                    results.setSelection(0)
                }
                test.waitForIdleSync()
                BoundedInstrumentationMain.run("Select the rendered curve row") {
                    check(results.count == 1 && results.getItemAtPosition(0) == chosen.id)
                    val row = requireNotNull(results.getChildAt(0))
                    check(row.isShown && results.performItemClick(row, 0, results.adapter.getItemId(0)))
                }
                test.waitForIdleSync()
                BoundedInstrumentationMain.run("Use the selected curve") {
                    val use = requireNotNull(libraryRoot.findViewWithTag<Button>("product/curve-library/use"))
                    check(use.isShown && use.isEnabled && use.performClick())
                }
                test.waitForIdleSync()
                val preparation = host.active("extraction") as ExtractionFragment
                BoundedInstrumentationMain.run("Verify the new preparation") {
                    check(host.viewField<ExtractionOverlayView>(preparation, "chart").points.isEmpty()) {
                        "Using $curveId still displays completed cup $completedId instead of preparation"
                    }
                    val profile = requireNotNull(curves.resolve(curveId, service.snapshot.scaleState == DeviceState.READY, 7))
                    val name = host.viewField<TextView>(preparation, "curveSummary")
                    val temperature = requireNotNull(preparation.requireView().findViewWithTag<TextView>(
                        "recipe-value-${R.string.task_recipe_temperature}"))
                    check(name.text.toString() == activity.getString(R.string.extraction_curve_summary, profile.name, "") &&
                        temperature.contentDescription?.toString() == "${profile.temperatureC} °C") {
                        "Preparation does not show the selected recipe name and target temperature"
                    }
                    check(activity.currentService === service && service.shotState == ExtractionState.ENDED_OBSERVED &&
                        service.chartTraceIdentity == completedId && service.chartPoints == completedPoints) {
                        "Using a library curve started a shot or changed the completed trace"
                    }
                }
                if (curveId == differentCurve) {
                    captureNavigationWindow(preparation.requireView(), "curve-library-fresh-preparation")
                }
            }
        } finally {
            BoundedInstrumentationMain.run("Restore the navigation fixture's library state") {
                search.setText(originalQuery)
                if (previousSelection == null) preferences.edit().remove("selected").apply()
                else preferences.edit().putString("selected", previousSelection).apply()
            }
        }
        test.sendStatus(0, Bundle().apply {
            putString("stream", "LIBRARY_PREPARATION_AFTER_CUP_PASSED changedRecipe=true sameRecipe=true completedTracePreserved=true noStart=true\n")
        })
    }

    private fun checkBeanBrewFromResultTransition(host: MainPageTestHost) {
        val activity = host.activity
        val app = activity.application as MobileApplication
        val inventory = app.beanInventoryResult.getOrThrow()
        val preparation = app.beanPreparationResult.getOrThrow()
        val metadata = app.beanMetadataResult.getOrThrow()
        val curvePrefs = activity.getSharedPreferences("curves", android.content.Context.MODE_PRIVATE)
        val previousCurve = curvePrefs.getString("selected", null)
        val targetCurveId = "factory-v3-001"
        val testBatchId = "nav-brew-result-batch"
        val testBeanId = "nav-brew-result-bean"
        var batchId: String? = null
        try {
            BoundedInstrumentationMain.run("Prepare bean fixture for ActivityResult brew transition") {
                check(curvePrefs.edit().putString("selected", targetCurveId).commit())
                val currentDose = preparation.current()
                if (currentDose != null && currentDose.shotId == null && currentDose.deductOnBrew) {
                    preparation.cancel()
                }
                val existing = inventory.batches().firstOrNull {
                    it.balanceMg >= 18_000L && !app.isBatchArchived(it.batch.id)
                }
                if (existing != null) {
                    batchId = existing.batch.id
                    if (metadata.defaultDoseMgOf(existing.batch.bean.id) == null) {
                        metadata.setDefaultDoseMg(existing.batch.bean.id, 18_000L, updatedAtMs = System.currentTimeMillis())
                    }
                } else {
                    inventory.addBatch(
                        eventId = "nav-brew-result-add",
                        batch = io.openhoyi.bean.BeanBatch(
                            id = testBatchId,
                            bean = io.openhoyi.bean.Bean(testBeanId, "Navigation Sync Bean"),
                            initialMg = 200_000L,
                        ),
                    )
                    metadata.setDefaultDoseMg(testBeanId, 18_000L, updatedAtMs = System.currentTimeMillis())
                    batchId = testBatchId
                }
            }
            val activeBatchId = requireNotNull(batchId)

            fun launchPrepAndReturn(expectedActionText: String, ensureAmount: Boolean) {
                host.select(TaskDestination.BREW)
                val beansFragment = host.select(TaskDestination.BEANS) as BeanInventoryFragment
                test.waitForIdleSync()
                val prepMonitor = test.addMonitor(BeanPreparationActivity::class.java.name, null, false)
                var prepActivity: BeanPreparationActivity? = null
                try {
                    BoundedInstrumentationMain.run("Launch BeanPreparationActivity from BeanInventoryFragment") {
                        val root = requireNotNull(beansFragment.view)
                        var useButton = root.findViewWithTag<Button>("product/inventory/use")
                        if (useButton == null || !useButton.isShown) {
                            val row = requireNotNull(root.findViewWithTag<View>("inventory-batch-$activeBatchId")) {
                                "Missing bean inventory row for $activeBatchId"
                            }
                            check(row.performClick()) { "Bean row rejected click" }
                            useButton = root.findViewWithTag("product/inventory/use")
                        }
                        val button = requireNotNull(useButton) { "Missing brew-with-bean action button" }
                        check(button.isShown && button.isEnabled && button.performClick()) {
                            "Brew-with-bean button did not launch BeanPreparationActivity"
                        }
                    }
                    prepActivity = test.waitForMonitorWithTimeout(prepMonitor, 10000) as? BeanPreparationActivity
                    val prep = requireNotNull(prepActivity) { "BeanPreparationActivity did not launch" }
                    test.waitForIdleSync()
                    BoundedInstrumentationMain.run("Confirm bean and return RESULT_START_CURVE_ID") {
                        val decor = prep.window.decorView
                        if (ensureAmount) {
                            val amount = decor.findViewWithTag<EditText>("product/form/preparation/amount")
                            if (amount != null && amount.text.isNullOrBlank()) {
                                amount.setText("18")
                            }
                        }
                        val actions = requireNotNull(decor.findViewWithTag<ViewGroup>("product/preparation/actions")) {
                            "Missing preparation actions container"
                        }
                        val confirm = descendants(actions).filterIsInstance<Button>().firstOrNull {
                            it.isShown && it.isEnabled && it.text.toString() == expectedActionText
                        } ?: error("Missing primary preparation button '$expectedActionText'")
                        check(confirm.performClick()) { "Preparation primary button rejected click" }
                    }
                    val deadline = SystemClock.elapsedRealtime() + 10000
                    var landedOnExtraction = false
                    while (!landedOnExtraction && SystemClock.elapsedRealtime() < deadline) {
                        landedOnExtraction = BoundedInstrumentationMain.run("Verify MainActivity resumed to ExtractionFragment") {
                            !activity.isFinishing && !activity.isDestroyed &&
                                activity.supportFragmentManager.primaryNavigationFragment is ExtractionFragment &&
                                curvePrefs.getString("selected", null) == targetCurveId
                        }
                        if (!landedOnExtraction) SystemClock.sleep(50)
                    }
                    check(landedOnExtraction) {
                        "Returning from BeanPreparationActivity ($expectedActionText) did not land on ExtractionFragment"
                    }
                } finally {
                    test.removeMonitor(prepMonitor)
                    prepActivity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let {
                        test.runOnMainSync { it.finish() }
                        test.waitForIdleSync()
                    }
                }
            }

            // 1) Initial selection ("选好此豆去萃取") returns RESULT_OK + RESULT_START_CURVE_ID.
            launchPrepAndReturn(activity.getString(R.string.dose_confirm_and_brew), ensureAmount = true)
            // 2) Already-prepared deferred dose ("以此豆去萃取") returns RESULT_OK + RESULT_START_CURVE_ID.
            launchPrepAndReturn(activity.getString(R.string.beans_brew_with_bean), ensureAmount = false)
            test.sendStatus(0, Bundle().apply {
                putString("stream", "MAIN_BEAN_BREW_RESULT_PASSED firstConfirm=true alreadyPrepared=true noReentryCrash=true\n")
            })
        } finally {
            BoundedInstrumentationMain.run("Restore bean preparation and curve selection") {
                val dose = preparation.current()
                if (dose != null && dose.shotId == null && dose.deductOnBrew) {
                    preparation.cancel()
                }
                val edit = curvePrefs.edit()
                if (previousCurve == null) edit.remove("selected") else edit.putString("selected", previousCurve)
                check(edit.commit())
            }
            test.waitForIdleSync()
        }
    }

    fun run() {
        check(BuildConfig.MOCK_MODE && test.targetContext.packageName == "io.openhoyi.mobile.mock")
        startupAndRestore(TaskDestination.BREW)
        startupAndRestore(TaskDestination.SCALE)
        val host = MainPageTestHost.launch(test)
        var activity = host.activity
        try {
            compactHomeGeometry(host, activeCup = false)
            val ordered = TaskDestination.entries
            val initial = mutableMapOf<TaskDestination, androidx.fragment.app.Fragment>()
            val activityMonitor = test.addMonitor(null as String?, null, false)
            try { for (round in 0 until 20) for (destination in ordered) {
                test.runOnMainSync {
                    val tab = descendants(activity.window.decorView).single {
                        it.tag == "task-nav:${destination.name}" && it.isShown
                    }
                    check(tab.performClick()) { "$destination Tab rejected actual click" }
                }
                test.waitForIdleSync()
                val fragment = host.active("root:${destination.name}")
                initial.putIfAbsent(destination, fragment)
                check(initial[destination] === fragment) { "$destination was recreated on tab switch $round" }
                check(activity.supportFragmentManager.fragments.count { it.tag == "root:${destination.name}" } == 1)
                check(activity.supportFragmentManager.backStackEntryCount == 0)
                check(activityMonitor.hits == 0) { "Tab switch started another Activity" }
                check(!activity.isFinishing && activity.hasWindowFocus()) {
                    "Tab switch moved focus away from the single MainActivity"
                }
            } } finally { test.removeMonitor(activityMonitor) }
            checkSettingsLabelsStayIdle(host)
            val curve = host.select(TaskDestination.CURVES)
            var search: EditText? = null
            test.runOnMainSync {
                search = descendants(requireNotNull(curve.view)).filterIsInstance<EditText>().firstOrNull()
                check(search != null) { "Curve filter search is absent" }
                search!!.setText("navigation-state")
            }
            val history = host.select(TaskDestination.HISTORY) as HistoryFragment
            checkHistoryBrowser(host, history)
            val initialHistorySelection = checkHistoryLanding(host, history)
            var historyList: ListView? = null
            var historyPosition = 0
            test.runOnMainSync {
                historyList = descendants(requireNotNull(history.view)).filterIsInstance<ListView>().firstOrNull()
                historyPosition = historyList?.firstVisiblePosition ?: 0
            }
            val beans = host.select(TaskDestination.BEANS)
            val beanView = requireNotNull(beans.view)
            val deadline = SystemClock.elapsedRealtime() + 5000
            while (activity.currentService == null && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(50)
            }
            val service = requireNotNull(activity.currentService) { "Mock service was not bound by MainActivity" }
            check(service.running)
            val curvePrefs = activity.getSharedPreferences("curves", android.content.Context.MODE_PRIVATE)
            val previousCurve = curvePrefs.getString("selected", null)
            try {
                val readyDeadline = SystemClock.elapsedRealtime() + 10000
                while (!service.machineSettingsFresh && SystemClock.elapsedRealtime() < readyDeadline) SystemClock.sleep(50)
                check(service.machineSettingsFresh) { "Mock machine settings never became fresh" }
                checkHomeBoilerTargetSteps(host, service)
                check(curvePrefs.edit().putString("selected", "factory-v3-002").commit())
                DirectStartChecks(test).startOnce(host, service)
                val shotDeadline = SystemClock.elapsedRealtime() + 5000
                while ((service.shotState != ExtractionState.RUNNING || service.chartPoints.isEmpty()) &&
                    SystemClock.elapsedRealtime() < shotDeadline)
                    SystemClock.sleep(50)
                check(service.shotState == ExtractionState.RUNNING && service.chartPoints.isNotEmpty()) {
                    "Mock extraction did not produce a sample"
                }
                val trace = requireNotNull(service.chartTraceIdentity)
                val points = service.chartPoints.size
                host.extraction()
                test.runOnMainSync {
                    activity.syncExtractionNavigationLock()
                    check(activity.extractionNavigationLocked) {
                        "Navigation must remain locked while extraction is actively running"
                    }
                    for (blocked in listOf(
                        TaskDestination.BREW,
                        TaskDestination.CURVES,
                        TaskDestination.HISTORY,
                        TaskDestination.BEANS,
                    )) {
                        activity.select(blocked)
                        check(activity.supportFragmentManager.primaryNavigationFragment is ExtractionFragment) {
                            "Navigation lock failed to block tab switch to $blocked during active extraction"
                        }
                    }
                    activity.onBackPressedDispatcher.onBackPressed()
                    check(activity.supportFragmentManager.primaryNavigationFragment is ExtractionFragment) {
                        "Navigation lock failed to block Back during active extraction"
                    }
                }
                test.sendStatus(0, Bundle().apply {
                    putString("stream", "MAIN_EXTRACTION_NAV_LOCK_PASS locked=true tabsBlocked=4 backBlocked=true\n")
                })
                check(activity.currentService === service && service.running) { "Locked navigation attempt restarted the service" }
                check(service.chartTraceIdentity == trace && service.chartPoints.size >= points) {
                    "Locked navigation attempt reset the extraction series"
                }
            } finally {
                test.runOnMainSync { service.stopShot() }
                val edit = curvePrefs.edit()
                if (previousCurve == null) edit.remove("selected") else edit.putString("selected", previousCurve)
                check(edit.commit())
            }
            val idleDeadline = SystemClock.elapsedRealtime() + 5000
            while (ShotGate.active(service.shotState) && SystemClock.elapsedRealtime() < idleDeadline)
                SystemClock.sleep(50)
            check(!ShotGate.active(service.shotState)) { "Mock stop did not return to idle" }
            test.runOnMainSync {
                activity.syncExtractionNavigationLock()
                check(!activity.extractionNavigationLocked) { "Navigation must unlock immediately after stop" }
            }
            checkLibraryPreparationAfterCompletedCup(host, service)
            compactHomeGeometry(host, activeCup = false, lastCurveRecorded = true)
            host.select(TaskDestination.BEANS)
            check(beans.view === beanView) { "Bean inventory tab was rebuilt after unlocking navigation" }
            host.select(TaskDestination.CURVES)
            check(search?.text?.toString() == "navigation-state") { "Curve filter state was lost" }
            host.select(TaskDestination.HISTORY)
            checkHistoryLanding(host, history, initialHistorySelection)
            if (historyPosition > 0) check(historyList?.firstVisiblePosition == historyPosition) {
                "Nonzero History list position was lost"
            }
            ManualLiveNavigationChecks(test).run(MainPageTestHost(test, activity), service, includeDraftEditors = false)
            checkBeanBrewFromResultTransition(MainPageTestHost(test, activity))
            MainPageTestHost(test, activity).select(TaskDestination.SETTINGS)
            test.runOnMainSync {
                val settings = activity.supportFragmentManager.primaryNavigationFragment as AppSettingsFragment
                val root = requireNotNull(settings.view)
                val machineIndex = descendants(root).single { it.tag == "settings/category/machine" }
                val scaleIndex = descendants(root).single { it.tag == "settings/category/device" }
                val machineSummary = descendants(root).single { it.tag == "settings-machine-summary" }
                val inputs = descendants(root).filterIsInstance<EditText>()
                check(inputs.isNotEmpty())
                inputs.first().setText("94")
                scaleIndex.performClick()
                check(machineSummary.isAttachedToWindow) { "Document must retain connection/readback/write feedback" }
                machineIndex.performClick()
                check(inputs.first().text.toString() == "94") { "Anchor navigation discarded unsent draft" }
                activity.openScaleFromSettings()
                activity.showExtraction()
                activity.onBackPressedDispatcher.onBackPressed()
                check(activity.supportFragmentManager.primaryNavigationFragment is ScaleFragment) { "Back must dismiss overlay first" }
                activity.onBackPressedDispatcher.onBackPressed()
                check(activity.supportFragmentManager.primaryNavigationFragment is AppSettingsFragment) { "Scale tool must return to settings origin" }
            }
            val monitor = test.addMonitor(MainActivity::class.java.name, null, false)
            try {
                test.runOnMainSync { activity.recreate() }
                activity = test.waitForMonitorWithTimeout(monitor, 10000) as? MainActivity
                    ?: error("MainActivity recreation was not observed")
                test.waitForIdleSync()
                MainPageTestHost(test, activity).active("root:SETTINGS")
                val reboundDeadline = SystemClock.elapsedRealtime() + 5000
                while (activity.currentService == null && SystemClock.elapsedRealtime() < reboundDeadline)
                    SystemClock.sleep(50)
                check(activity.currentService === service) { "Configuration rebuild replaced the running service" }
            } finally { test.removeMonitor(monitor) }
            test.sendStatus(0, Bundle().apply {
                putString("stream", "MAIN_NAVIGATION_CHECKS_PASSED rounds=20 tabs=6 singleHost=true curveFilterRetained=true serviceContinuous=true manualShell=true noBle=true\n")
            })
        } finally { test.runOnMainSync { activity.finish() }; test.waitForIdleSync() }
    }
}
