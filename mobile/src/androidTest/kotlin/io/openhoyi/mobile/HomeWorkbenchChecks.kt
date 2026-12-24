package io.openhoyi.mobile

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File

/** Actual Home action and inline device route; no connection or machine command is invoked. */
internal class HomeWorkbenchChecks(private val test: Instrumentation) {
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun main(action: () -> Unit) {
        var failure: Throwable? = null
        test.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
    private fun await(condition: () -> Boolean) {
        val deadline=SystemClock.elapsedRealtime()+10000
        while(true) {
            var ready=false; main { ready=condition() }
            if(ready)return
            check(SystemClock.elapsedRealtime()<deadline) { "Actual Home/device route did not become ready" }
            Thread.sleep(25)
        }
    }
    fun run(expectedFontScale: Float) {
        val context=test.targetContext
        check(BuildConfig.MOCK_MODE && context.packageName=="io.openhoyi.mobile.mock")
        main { HomePresetRowChecks.verify(context) }
        val app=context.applicationContext as MobileApplication
        val preferences=context.getSharedPreferences("curves",Context.MODE_PRIVATE)
        val before=preferences.all.toMap()
        val inventory=app.beanInventoryResult.getOrThrow().events()
        val preparation=app.beanPreparationResult.getOrThrow().current()
        val journal=app.journalResult.getOrThrow().exportJson()
        val usage=app.curves.items.associate {it.id to app.curveUsageResult.getOrThrow().stats(it.id)}
        val chosen=app.curves.items.first {CurveStageParameters.pressureTargets(it).isNotEmpty()}
        try {
            main {check(preferences.edit().putString("selected",chosen.id).commit())}
            val page=MainPageTestHost.launch(test);val activity=page.activity
            val home=page.active("root:BREW") as HomeFragment
            try {
                await {activity.currentService?.running==true}
                val owner=requireNotNull(activity.currentService);val message=owner.snapshot.message;val shot=owner.shotState
                val directory=File(context.getExternalFilesDir(null),"home-workbench-checks").apply {check(isDirectory || mkdirs())}
                fun invariant() {
                    check(activity.currentService===owner && owner.running && owner.snapshot.message===message && owner.shotState==shot)
                    check(app.beanInventoryResult.getOrThrow().events()==inventory && app.beanPreparationResult.getOrThrow().current()==preparation)
                    check(app.journalResult.getOrThrow().exportJson()==journal &&
                        app.curves.items.associate {it.id to app.curveUsageResult.getOrThrow().stats(it.id)}==usage)
                    check(preferences.getString("selected",null)==chosen.id)
                }
                fun capture(name:String) {
                    val bitmap=requireNotNull(test.uiAutomation.takeScreenshot())
                    try {File(directory,"$name.png").outputStream().use {check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}
                    finally {bitmap.recycle()}
                }
                fun complete(view:View):Rect {
                    val bounds=Rect();check(view.isShown && view.getGlobalVisibleRect(bounds) &&
                        bounds.width()==view.width && bounds.height()==view.height) {"Actual Home/device target clipped: ${view.tag}"}
                    if(view is TextView)LanguageUiLayoutChecks.textFits(view,"Home/device route")
                    return bounds
                }
                main {
                    val style = TaskProductVisualStyle(activity)
                    val root = home.requireView()
                    check((root.background as android.graphics.drawable.ColorDrawable).color == style.homePage)
                    val dials = descendants(root).filterIsInstance<BoilerTemperatureDial>()
                    check(dials.size == 2) { "Home lost a boiler dial" }
                    val machine = checkNotNull(root.findViewWithTag<View>("product/home/machine-hero"))
                    check(machine.isShown && machine.isClickable) { "Home lost the machine's AI entry" }
                    dials.forEach { dial ->
                        check((dial.background as android.graphics.drawable.GradientDrawable).color?.defaultColor == dial.faceFill)
                        val live = descendants(dial).filterIsInstance<TextView>().single { it.tag.toString().endsWith("/temperature") }
                        check(androidx.core.graphics.ColorUtils.calculateContrast(live.currentTextColor, dial.faceFill) >= 4.5)
                        val target = descendants(dial).single { it.tag.toString().endsWith("/target") }
                        val minus = descendants(dial).single { it.tag.toString().endsWith("/target-decrease") }
                        val plus = descendants(dial).single { it.tag.toString().endsWith("/target-increase") }
                        check(minus.left < target.left && plus.right > target.right)
                        check(minus.top == plus.top && minus.bottom == plus.bottom)
                    }
                    for (slot in 1..4) {
                        val action = checkNotNull(root.findViewWithTag<View>("product/home/direct-preset/$slot"))
                        val tile = action.parent as View
                        val surface = (tile.background ?: (tile.parent as View).background) as android.graphics.drawable.GradientDrawable
                        val fill = checkNotNull(surface.color).defaultColor
                        check(fill and 0xffffff == style.surface and 0xffffff)
                        check(android.graphics.Color.alpha(fill) in 180..225)
                    }
                    check(kotlin.math.abs(activity.resources.configuration.fontScale-expectedFontScale)<.01f)
                    val hasLastCurve = app.curveUsageResult.getOrThrow().latest() != null
                    val action = if (hasLastCurve) requireNotNull(root.findViewWithTag<View>("product/home/quick-launch")) else {
                        check(root.findViewWithTag<View>("product/home/quick-launch") == null) {
                            "Empty last-cup shortcut must stay hidden when no curve usage is recorded"
                        }
                        requireNotNull(root.findViewWithTag<View>("product/home/direct-preset/1"))
                    }
                    val bounds=complete(action);val config=activity.resources.configuration
                    File(directory,"selected-window.txt").writeText("screenDp=${config.screenWidthDp}x${config.screenHeightDp} font=${config.fontScale} curve=${chosen.id} complete=true bounds=$bounds noStart=true\n")
                    invariant()
                }
                capture("selected-window")
                main {check(page.viewField<View>(home,"machineConnect").performClick())}
                test.waitForIdleSync()
                await {
                    val settings=activity.supportFragmentManager.primaryNavigationFragment as? AppSettingsFragment
                    settings!=null && AppSettingsFragment::class.java.getDeclaredField("service").apply {isAccessible=true}.get(settings)===owner &&
                        activity.findViewById<View>(android.R.id.content).findViewWithTag<View>("settings/heading/devices")?.isLaidOut==true
                }
                main {
                    val settings=page.active("root:SETTINGS") as AppSettingsFragment
                    check(AppSettingsFragment::class.java.getDeclaredField("service").apply {isAccessible=true}.get(settings)===owner)
                    val heading=requireNotNull(activity.findViewById<View>(android.R.id.content).findViewWithTag<TextView>("settings/heading/devices"))
                    complete(heading);check(heading.text.toString()==activity.getString(R.string.device_hub_title))
                    val contentRoot=activity.findViewById<View>(android.R.id.content)
                    val overviewCard=requireNotNull(contentRoot.findViewWithTag<View>("settings/devices/overview-card"))
                    val enterButton=requireNotNull(contentRoot.findViewWithTag<View>("settings/devices/hub-enter"))
                    val summary=requireNotNull(contentRoot.findViewWithTag<TextView>("settings/devices/hub-summary"))
                    complete(overviewCard);complete(enterButton);complete(summary)
                    check(summary.text.isNotBlank())
                    listOf("coffee", "scale").forEach { key ->
                        val tile=requireNotNull(contentRoot.findViewWithTag<View>("settings/devices/tile/$key"))
                        val status=requireNotNull(contentRoot.findViewWithTag<TextView>("settings/devices/tile/$key/status"))
                        complete(tile);complete(status)
                        check(status.text.isNotBlank())
                    }
                    invariant()
                }
                capture("devices-inline")
                main {activity.onBackPressedDispatcher.onBackPressed()};test.waitForIdleSync()
                await {activity.supportFragmentManager.primaryNavigationFragment is HomeFragment && activity.hasWindowFocus()}
                main {
                    check(page.active("root:BREW")===home)
                    val restoredRoot = home.requireView()
                    val restoredTarget = if (app.curveUsageResult.getOrThrow().latest() != null)
                        requireNotNull(restoredRoot.findViewWithTag<View>("product/home/quick-launch"))
                    else {
                        check(restoredRoot.findViewWithTag<View>("product/home/quick-launch") == null)
                        requireNotNull(restoredRoot.findViewWithTag<View>("product/home/direct-preset/1"))
                    }
                    complete(restoredTarget);invariant()
                }
                capture("home-restored")
                main {ScaleTrendPanelChecks.verify(activity,directory);invariant()}
                File(directory,"route.txt").writeText("actualConnect=true devicesAnchor=true returnedHome=true sameService=true dataUnchanged=true noCommands=true\n")
            } finally {main {activity.finish()};test.waitForIdleSync()}
        } finally {main {restoreMockPreferences(preferences,before)}}
    }
}
