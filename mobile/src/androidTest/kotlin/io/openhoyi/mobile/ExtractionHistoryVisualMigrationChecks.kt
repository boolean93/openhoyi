package io.openhoyi.mobile

import android.app.AlertDialog
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import io.openhoyi.session.ShotRecoveryState
import io.openhoyi.session.MachineWriteRecoveryState
import io.openhoyi.session.DeviceState
import io.openhoyi.session.OperationResult
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ScrollView
import android.widget.EditText
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.session.ExtractionState
import io.openhoyi.trace.TraceStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import java.util.IdentityHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** M5 four real Activities, with scoped stores and a single real Mock owner. Never hardware evidence. */
internal class ExtractionHistoryVisualMigrationChecks(private val test: Instrumentation) {
    private val context get() = test.targetContext
    private val app get() = context.applicationContext as MobileApplication
    private val frames = NativeWindowFrameEvidence(test)
    private val extractionPendingSpecialCases=listOf("STARTING","STOP_REQUESTED","UNKNOWN_live","no_scale",
        "stale_scale","no_service_ready","manual","historical_reference_toggle","missing_samples",
        "water_reset","sample_gap","journal_unavailable")
    private val extractionScenarioShotIds=linkedMapOf(
        "STARTING" to "m5-extraction-starting", "STOP_REQUESTED" to "m5-extraction-stop-requested",
        "UNKNOWN_live" to "m5-extraction-unknown-live", "no_scale" to "m5-extraction-no-scale",
        "stale_scale" to "m5-extraction-stale-scale", "no_service_ready" to "m5-extraction-no-service-ready",
        "manual" to "m5-extraction-manual", "historical_reference_toggle" to "m5-extraction-historical-reference-toggle",
        "missing_samples" to "m5-extraction-missing-samples", "water_reset" to "m5-extraction-water-reset",
        "sample_gap" to "m5-extraction-sample-gap", "journal_unavailable" to "m5-extraction-journal-unavailable")
    private val historyPendingSpecialCases=listOf("STARTING","STOP_REQUESTED","UNKNOWN_live","no_scale",
        "stale_scale","no_service_ready","manual","historical_reference_toggle","journal_unavailable")
    private fun main(action: () -> Unit) {
        var failure: Throwable? = null
        test.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (true) {
            var ready = false; main { ready = condition() }
            if (ready && SystemClock.elapsedRealtime() <= deadline) return
            check(SystemClock.elapsedRealtime() < deadline) { "M5 timeout: $description" }
            test.waitForIdleSync()
            // Bounded condition polling, never an acceptance delay or retry of a failed assertion.
            SystemClock.sleep(20)
        }
    }
    private fun nodes(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()
    private fun root(activity: Activity): View = activity.findViewById(android.R.id.content)
    private fun mainServiceBound(activity: MainActivity): Boolean {
        val lease = field(activity, "serviceBinding\$delegate") as Lazy<*>
        return (lease.value as VisibleServiceBinding).bound
    }
    private fun field(owner: Any, name: String): Any? {
        val page = (owner as? MainActivity)?.supportFragmentManager?.primaryNavigationFragment
        val target = page?.takeIf { runCatching { it.javaClass.getDeclaredField(name) }.isSuccess } ?: owner
        return target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
    }
    private fun write(owner: Any, name: String, value: Any?) {
        val page = (owner as? MainActivity)?.supportFragmentManager?.primaryNavigationFragment
        val target = page?.takeIf { runCatching { it.javaClass.getDeclaredField(name) }.isSuccess } ?: owner
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
    private fun sha(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(8192)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun businessDisk(): Map<String,String> {
        val data=File(context.applicationInfo.dataDir)
        val roots=listOf(File(data,"files"),File(data,"shared_prefs"),File(data,"databases"),context.noBackupFilesDir).distinctBy { it.canonicalPath }
        return roots.flatMap { directory -> directory.walkTopDown().filter { it.isFile &&
            !(directory == File(data,"files") && it.parentFile == directory && it.name == "profileInstalled") &&
            !(directory.name=="shared_prefs" && it.name in setOf("appearance.xml","appearance.xml.bak","curves.xml","curves.xml.bak")) }
            .map { it.canonicalPath to sha(it) }.toList() }.toMap()
    }
    private fun services(): List<String> = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
        .getRunningServices(100).filter { it.service.packageName == context.packageName }.map { it.service.className }
    private fun rect(value: Rect) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
    private fun pointRecords(points: List<ShotPoint>)=JSONArray(points.map { point ->
        JSONObject().put("elapsedMs",point.elapsedMs).put("pressureTenthsBar",point.pressureTenthsBar)
            .put("machineFlowTenthsMlPerSecond",point.machineFlowTenthsMlPerSecond).put("waterTenthsMl",point.waterTenthsMl)
            .put("temperatureHundredthsC",point.temperatureHundredthsC).put("weightHundredthsGram",point.weightHundredthsGram ?: JSONObject.NULL)
            .put("scaleFlowHundredths",point.scaleFlowHundredths ?: JSONObject.NULL).put("brewing",point.brewing ?: JSONObject.NULL).put("statusBits",point.statusBits ?: JSONObject.NULL)
    })
    private fun textLineBox(text: TextView): JSONObject {
        val box = Rect(); val point = IntArray(2); text.getLocationOnScreen(point)
        val whole = text.getGlobalVisibleRect(box) && box == Rect(point[0], point[1], point[0] + text.width, point[1] + text.height)
        val layout = text.layout
        return JSONObject().put("semanticId", text.tag).put("text", text.text.toString()).put("fullViewVisible", whole)
            .put("layoutPresent", layout != null).put("lineCount", layout?.lineCount ?: 0)
            .put("ellipsisCount", layout?.let { (0 until it.lineCount).sumOf(it::getEllipsisCount) } ?: JSONObject.NULL)
            .put("layoutHeightPx", layout?.height ?: JSONObject.NULL)
            .put("contentHeightPx", text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            .put("contentWidthPx", text.width - text.compoundPaddingLeft - text.compoundPaddingRight)
            .put("horizontalLayoutLines",layout?.let { actual -> JSONArray((0 until actual.lineCount).map { index ->
                JSONObject().put("line",index).put("leftPx",actual.getLineLeft(index)).put("rightPx",actual.getLineRight(index))
            }) } ?: JSONObject.NULL)
    }
    private fun visibleTextViews(view: View): List<TextView> = nodes(view).filterIsInstance<TextView>().filter { text ->
        generateSequence<View>(text) { it.parent as? View }.all { it.visibility == View.VISIBLE }
    }
    private fun observation(view: View, textCache: IdentityHashMap<TextView,JSONObject>? = null): JSONObject {
        val origin = IntArray(2); view.getLocationOnScreen(origin)
        val full = Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
        val visible = Rect(); val shown = view.getGlobalVisibleRect(visible)
        val texts = visibleTextViews(view).map { text ->
            if(textCache==null) textLineBox(text)
            else textCache[text] ?: textLineBox(text).also { textCache[text]=it }
        }
        return JSONObject().put("semanticId", view.tag).put("rectPx", rect(full)).put("visibleRectPx", rect(visible))
            .put("complete", shown && view.width > 0 && view.height > 0 && visible == full)
            .put("textLineBoxes", JSONArray(texts))
    }
    private fun whole(value: JSONObject): Boolean = value.getBoolean("complete") && value.getJSONArray("textLineBoxes").let { lines ->
        (0 until lines.length()).all { index -> val line = lines.getJSONObject(index)
            line.getBoolean("fullViewVisible") && line.getBoolean("layoutPresent") && line.getInt("lineCount") > 0 &&
                line.getInt("ellipsisCount") == 0 && line.getInt("layoutHeightPx") <= line.getInt("contentHeightPx") &&
                line.getJSONArray("horizontalLayoutLines").let { horizontal ->
                    (0 until horizontal.length()).all { row -> val bounds=horizontal.getJSONObject(row)
                        bounds.getDouble("leftPx")>=0 && bounds.getDouble("rightPx")<=line.getInt("contentWidthPx") &&
                            bounds.getDouble("rightPx")-bounds.getDouble("leftPx")<=line.getInt("contentWidthPx") }
                } }
    }
    private fun localLineBoxReuseContract() {
        check(Looper.myLooper()===Looper.getMainLooper())
        val outer=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL; tag="synthetic/m5/outer" }
        val inner=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL; tag="synthetic/m5/inner" }
        val first=TextView(context).apply { tag="synthetic/m5/same"; text="第一行\n第二行" }
        val second=TextView(context).apply { tag="synthetic/m5/same"; text="第一行\n第二行" }
        val unlaid=TextView(context).apply { tag="synthetic/m5/same"; text="第一行\n第二行" }
        inner.addView(first,LinearLayout.LayoutParams(180,-2))
        inner.addView(second,LinearLayout.LayoutParams(180,-2))
        outer.addView(inner,LinearLayout.LayoutParams(220,-2))
        fun layout() {
            outer.measure(View.MeasureSpec.makeMeasureSpec(300,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(500,View.MeasureSpec.AT_MOST))
            outer.layout(0,0,outer.measuredWidth,outer.measuredHeight)
        }
        layout()
        check((first.layout?.lineCount ?: 0)>=2)
        val views=listOf(outer,inner,first,second,unlaid)
        val original=JSONArray(views.map { observation(it) })
        val cache=IdentityHashMap<TextView,JSONObject>()
        val reused=JSONArray(views.map { observation(it,cache) })
        val originalBytes=original.toString(2).toByteArray(Charsets.UTF_8)
        check(originalBytes.contentEquals(reused.toString(2).toByteArray(Charsets.UTF_8)))
        val oldConstructions=views.sumOf { nodes(it).filterIsInstance<TextView>().size }
        check(oldConstructions==7 && cache.size==3 && oldConstructions>cache.size &&
            reused.getJSONObject(0).getJSONArray("textLineBoxes").getJSONObject(0)===
                reused.getJSONObject(1).getJSONArray("textLineBoxes").getJSONObject(0) &&
            reused.getJSONObject(0).getJSONArray("textLineBoxes").getJSONObject(0)===cache[first] &&
            cache[first]!==cache[second] && cache[first]!==cache[unlaid] &&
            cache[first]?.getInt("ellipsisCount")==0 &&
            cache[unlaid]?.getBoolean("layoutPresent")==false && cache[unlaid]?.isNull("ellipsisCount")==true)
        val originalText=original.getJSONObject(0).getJSONArray("textLineBoxes").getJSONObject(0).getString("text")
        first.text="更新\n下一行"; outer.scrollTo(0,1); layout()
        val changedOriginal=JSONArray(views.map { observation(it) })
        val changedCache=IdentityHashMap<TextView,JSONObject>()
        val changedReused=JSONArray(views.map { observation(it,changedCache) })
        check(changedOriginal.toString(2).toByteArray(Charsets.UTF_8)
            .contentEquals(changedReused.toString(2).toByteArray(Charsets.UTF_8)) &&
            !originalBytes.contentEquals(changedReused.toString(2).toByteArray(Charsets.UTF_8)) &&
            originalText=="第一行\n第二行" && cache[first]?.getString("text")==originalText &&
            changedCache[first]?.getString("text")=="更新\n下一行" && changedCache.size==3)
        val phase=TextView(context).apply { text=""; visibility=View.GONE }
        inner.addView(phase)
        check(phase !in visibleTextViews(outer))
        phase.visibility=View.VISIBLE; layout()
        check(phase in visibleTextViews(outer) && visibleTextViews(outer).size==3)
        check(observation(outer).getJSONArray("textLineBoxes").length()==3)
        check(screenObservation(outer).getJSONArray("textLineBoxes").length()==3)
    }
    private inner class Scope(private val directory: File, private val page: String) {
        private val delegateNames = listOf("feedbackPreferences", "logs", "curves", "samples", "history", "customCurvesResult",
            "curveUsageResult", "beanInventoryResult", "beanPreparationResult", "journalStoreResult")
        private val legacyNames = listOf("legacyHistory", "legacyCurves")
        private val saved = linkedMapOf<String, Lazy<*>>()
        private val originalInitialized = linkedMapOf<String, Boolean>()
        private val legacy = linkedMapOf<String, Pair<Lazy<*>, Boolean>>()
        private var oldLanguage: Any? = null
        private var oldFailure: Any? = null
        private val savedPrefs = linkedMapOf<String, Map<String, *>>()
        private var diskBefore = emptyMap<String, String>()
        private var profileInstallerMarkerBefore: String? = null
        private var whitePrefFileBefore = emptyMap<String, String>()
        private fun whitePrefFiles(): Map<String,String> = listOf("appearance.xml","appearance.xml.bak","curves.xml","curves.xml.bak").mapNotNull { name ->
            File(File(context.applicationInfo.dataDir,"shared_prefs"),name).takeIf { it.isFile }?.let { name to sha(it) }
        }.toMap()
        private var installed = false
        private val clockOwner=Any()
        private val initialMonotonicMs=1000000L
        private var clockInstalled=false
        private var service: MobileService?=null
        private var historyRootService: MobileService?=null
        private var serviceBound=false
        private var serviceStarted=false
        private var scenarioInstalled=false
        private var scaleInputInstalled=false
        private var serviceCallbackFailure: Throwable?=null
        private val recoveryNames=listOf("shotRecovery","machineWriteRecovery","coffeeCredentials","coffeeCredentialRetries")
        private val serviceOriginalLazy=linkedMapOf<String,Lazy<*>>()
        private val serviceOriginalInitialized=linkedMapOf<String,Boolean>()
        private val scopedServiceLazy=linkedMapOf<String,Lazy<*>>()
        private var originalVisibilityObservers=emptyMap<Any?,Any?>()
        private var serviceOwnerId: Any?=null
        private val logicalInputTimes=mutableListOf<Long>()
        private val shotRecovery=ShotRecoveryState(object: ShotRecoveryState.Storage {
            private var value=ShotRecoveryState.Record(false,null)
            override fun read()=value
            override fun write(record: ShotRecoveryState.Record): Boolean { value=record; return true }
        })
        private val machineWriteRecovery=MachineWriteRecoveryState(object: MachineWriteRecoveryState.Storage {
            private var value=MachineWriteRecoveryState.Record(null,null)
            override fun read()=value
            override fun write(record: MachineWriteRecoveryState.Record): Boolean { value=record; return true }
        })
        private val serviceConnection=object: ServiceConnection {
            override fun onServiceConnected(name: ComponentName,binder: IBinder) {
                try {
                    check(service==null) { "M5 unexpected second service callback/owner" }
                    val owner=(binder as MobileService.LocalBinder).service
                    // Retain identity before any assertion so strict cleanup can still destroy a partial scope.
                    service=owner
                    check(field(owner,"mock")!=null && field(owner,"hub")==null && !owner.running)
                    check(field(owner,"logs")===logs && field(owner,"history")===history)
                    check(MobileMonotonicClock.ownsMockClock(clockOwner) && MobileMonotonicClock.elapsedRealtime()==initialMonotonicMs)
                    recoveryNames.forEach { key ->
                        val lazy=field(owner,key+"\$delegate") as Lazy<*>
                        serviceOriginalLazy[key]=lazy; serviceOriginalInitialized[key]=lazy.isInitialized()
                    }
                    check(serviceOriginalInitialized.values.none { it }) { "M5 original service recovery/credential Lazy already initialized; original state not read or cleared" }
                    serviceOwnerId=field(owner,"ownerId")
                    check(serviceOwnerId!=null && (field(app.visibility,"observers") as Map<*,*>).containsKey(serviceOwnerId))
                    check((field(feedback,"observers") as Map<*,*>).containsKey(serviceOwnerId))
                    // Only legal in-memory recovery stores replace the two original unopened delegates.
                    // Credentials and credential retries are not replaced, evaluated, or accessed.
                    mapOf("shotRecovery" to shotRecovery,"machineWriteRecovery" to machineWriteRecovery).forEach { (key,value) ->
                        val scoped=lazyOf(value); scopedServiceLazy[key]=scoped; write(owner,key+"\$delegate",scoped)
                    }
                } catch(error: Throwable) { serviceCallbackFailure=error }
            }
            override fun onServiceDisconnected(name: ComponentName) { serviceCallbackFailure=IllegalStateException("M5 scoped service disconnected unexpectedly") }
            override fun onBindingDied(name: ComponentName) { serviceCallbackFailure=IllegalStateException("M5 scoped service binding died") }
            override fun onNullBinding(name: ComponentName) { serviceCallbackFailure=IllegalStateException("M5 scoped service returned null binding") }
        }
        private val ownedDirectory = File(context.cacheDir, "extraction-history-visual-${UUID.randomUUID()}")
        private val tracked = linkedSetOf<Activity>()
        private val destroyed = linkedSetOf<Activity>()
        val inventory = BeanInventory(object : InventoryStorage { var value: ByteArray? = null
            override fun read() = value?.clone()
            override fun write(bytes: ByteArray) { value=bytes.clone() } })
        val preparation = BeanPreparation(object : BeanPreparation.Storage { var value: String? = null
            override fun read() = value
            override fun write(value: String) {
                this.value=value
            } })
        val custom = CustomCurveStore(object : CustomCurveStore.Storage { var value: String?=null
            override fun read()=value; override fun write(value: String) { this.value=value } })
        val usage = CurveUsageLedger(object : CurveUsageLedger.Storage { var value = ""
            override fun read() = value; override fun write(value: String) { this.value = value } })
        val journal = BrewJournal(object : BrewJournal.Storage { var value: String? = null
            override fun read() = value; override fun write(value: String) { this.value = value } })
        val feedback = BrewFeedbackPreference(object : BrewFeedbackPreference.Storage {
            override fun read() = false; override fun write(enabled: Boolean) = !enabled })
        private lateinit var logs: TraceStore
        private lateinit var samples: ShotSamplesRepository
        lateinit var curves: CurveLibrary
            private set
        lateinit var history: ShotHistory
            private set
        val firstId="m5-history-a"
        val secondId="m5-history-b"
        val curveId="factory-v3-002"
        private var nextId="m5-unassigned"
        val historySpecialIds=linkedMapOf("missing-samples" to "m5-history-extra-38","no-notes" to "m5-history-extra-6",
            "unknown-observation" to "m5-history-extra-7","sample-gap" to "m5-history-extra-8","water-reset" to "m5-history-extra-9")
        private val sampleInputs=linkedMapOf<String,List<ShotPoint>>()
        fun expectedSamples(id: String)=requireNotNull(sampleInputs[id]) { "M5 no declared sample input: $id" }.toList()
        private val sampleFailures=java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        private val comparisonReaders=linkedMapOf<Activity,ExecutorService>()
        private val readerNames=setOf("history-detail-reader")
        private fun detailReaders()=Thread.getAllStackTraces().keys.filter { it.isAlive && it.name in readerNames }
        fun readOnlyHistoryRootService(): Boolean {
            if(page!="history") return services().isEmpty()
            val owner=historyRootService ?: return false
            val mock=field(owner,"mock") as? MockDeviceRuntime ?: return false
            return services()==listOf(MobileService::class.java.name) && owner.running &&
                owner.shotState==ExtractionState.IDLE && field(owner,"hub")==null && !owner.snapshot.scanning &&
                field(owner,"logs")===logs && field(owner,"history")===history &&
                mock.lastSetting==null && !mock.scheduleChanged && !mock.tareChanged &&
                !mock.cupReset && !mock.preheatActive && !mock.isSleeping
        }
        fun captureHistoryRootService(activity: Activity) {
            if(page!="history") return
            check(activity is MainActivity)
            await("history Main single Mock service bound") { activity.currentService?.running==true }
            main {
                val owner=requireNotNull(activity.currentService)
                check(historyRootService==null || historyRootService===owner)
                historyRootService=owner
                check(readOnlyHistoryRootService()) { "M5 History root service performed a business command or opened BLE" }
            }
        }
        private fun points(elapsed: Long, water: Int, weight: Int): List<ShotPoint> =
            ((0L..elapsed step 1000).toList()+elapsed).distinct().map { time ->
                ShotPoint(time,90,100,(water*time/elapsed).toInt(),9300,(weight*time/elapsed).toInt(),null,true)
            }
        lateinit var fixture: JSONObject
            private set
        private val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                tracked.add(activity)
                if(activity is BrewComparisonActivity) comparisonReaders[activity]=field(activity,"readers") as ExecutorService
            }
            override fun onActivityDestroyed(activity: Activity) { destroyed.add(activity) }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        }
        fun prepare(includeHistoryYield: Boolean = false, shortUnknownSamples: Boolean = false) {
            check(!::logs.isInitialized && !::samples.isInitialized)
            logs=TraceStore(File(ownedDirectory,"traces"))
            samples=ShotSamplesRepository(File(ownedDirectory,"samples")) { sampleFailures.add(it); logs.record("fixture.samples_error",mapOf("type" to it.javaClass.simpleName)) }
            val factory=FactoryCurveCatalog.load(context.assets.open("factory_curves_v3.tsv"))
            val proof=FactoryWireProof.load(context.assets.open("factory_wire_v1.tsv"),factory,context.assets.open("factory_slot_wire_v1.tsv"))
            curves=CurveLibrary(factory,proof,{ custom.items() },true)
            history=ShotHistory(object: ShotHistory.Storage { var value=""
                override fun read()=value; override fun write(value: String) { this.value=value }
            },now={1700100000000L},newId={nextId},onObservedUse={ entry ->
                usage.record(entry.id,entry.curveId,entry.startedAtMs)
            },onEntryChanged={ entry ->
                journal.observe(entry.journalObservation())
                if(preparation.current()?.shotId==entry.id) preparation.associatePending(journal,inventory)
            })
            fun observed(id: String, start: Long, elapsed: Long, weight: Int, unknown: Boolean=false) {
                nextId=id
                check(history.begin(curveId,start)==id)
                history.transition(ExtractionState.RUNNING,null,null,start)
                history.observeRunning()
                if(unknown) history.abandon(id,"合成隔离夹具：连接中断",start+elapsed)
                else history.transition(ExtractionState.ENDED_OBSERVED,null,weight,start+elapsed)
            }
            observed(firstId,1700000000000L,27400,3620)
            observed(secondId,1700086400000L,31000,3950)
            // Enough genuine continuous rows for nonzero viewport restoration in both sources.
            (1..38).forEach { index -> observed("m5-history-extra-$index",1700000000000L-index*60000L,30000,3600,index%7==0) }
            val notes=BrewJournal.Notes("m5-bean","晨间拼配",18000L,"2.3圈 / 中细磨",
                "后段流速略快，希望更平稳。","柑橘酸质，焦糖甜感，尾段略干。","研磨调细一点，其他条件不变。")
            journal.edit(firstId,notes)
            journal.edit(secondId,notes.copy(taste="焦糖甜感更明显。",nextAdjustment="保持当前参数。"))
            if (page == "history") {
                journal.edit(historySpecialIds.getValue("sample-gap"), BrewJournal.Notes(nextAdjustment = "下次只调细研磨。"))
            }
            val first=points(27400,604,3620).let { points ->
                if (includeHistoryYield) points.map { point ->
                    point.copy(beverageHundredthsGram = requireNotNull(point.weightHundredthsGram) * 9 / 10,
                        beverageSource = BeverageWeightSource.CONFIRMED, beverageSegmentId = 0)
                } else points
            }
            val second=points(31000,650,3950).let { points ->
                // Legacy cup A has no beverage samples; only cup B supplies a real yield curve.
                if (page == "comparison") points.map { point ->
                    point.copy(beverageHundredthsGram = requireNotNull(point.weightHundredthsGram) * 9 / 10,
                        beverageSource = BeverageWeightSource.CONFIRMED, beverageSegmentId = 0)
                } else points
            }
            sampleInputs[firstId]=first; sampleInputs[secondId]=second
            (1..37).forEach { index ->
                val ordinary=points(30000,620,3600)
                sampleInputs["m5-history-extra-$index"]=when(index) {
                    7 -> if (shortUnknownSamples) points(1500, 35, 160) else ordinary
                    8 -> ordinary.filter { it.elapsedMs !in 4000L..7000L } // Real missing observations, not a fabricated connecting path.
                    9 -> ordinary.map { point -> if(point.elapsedMs>=15000L) point.copy(waterTenthsMl=point.waterTenthsMl-300) else point }
                    else -> ordinary
                }
            }
            sampleInputs.forEach { (id,input) -> samples.save(id,input) }
            sampleInputs["m5-history-extra-38"]=emptyList() // Deliberate missing file, never replaced by a fake load result.
            // Other extra rows retain legitimate blank BrewJournal.Notes().
            // A legal queued writer barrier; do not substitute the repository load result.
            (field(samples,"writer") as ExecutorService).submit {}.get(10,TimeUnit.SECONDS)
            check(sampleFailures.isEmpty() && samples.load(firstId)==first && samples.load(secondId)==second)
            historySpecialIds.values.forEach { id -> check(samples.load(id)==expectedSamples(id)) }
            check(!File(ownedDirectory,"samples/samples-m5-history-extra-38.tsv").exists())
            fixture=JSONObject().put("page",page).put("firstId",firstId).put("secondId",secondId).put("curveId",curveId)
                .put("history",JSONArray(history.entries.map { it.toString() })).put("journal",JSONObject(journal.exportJson()))
                .put("firstSamples",pointRecords(first)).put("secondSamples",pointRecords(second))
                .put("historyReferenceSamples",pointRecords(emptyList()))
                .put("historySpecialInputs",JSONArray(historySpecialIds.map { (name,id) ->
                    JSONObject().put("case",name).put("shotId",id).put("journal",requireNotNull(journal.find(id)).toString())
                        .put("sampleFileExists",File(ownedDirectory,"samples/samples-$id.tsv").isFile).put("samples",pointRecords(expectedSamples(id)))
                }))
                .put("sampleUnits","elapsedMs; pressureTenthsBar; machineFlowTenthsMlPerSecond=100 independent; waterTenthsMl; temperatureHundredthsC; weightHundredthsGram")
                .put("source","legal_memory_Storage; actual_ShotHistory_begin_observeRunning_transition_and_BrewJournal_edit; repository_save_then_writer_barrier")
                .put("synthetic",true).put("hardwareMeasurement",false).put("servicePolicy",if(page=="history")
                    "single_History_Main_MockService_IDLE_no_BLE_or_machine_commands" else "secondary_history_no_service")
                .put("clipboardSAFSlots","not_touched")
        }
        fun install(dark: Boolean) {
            main {
                check(MobileMonotonicClock.mockOwnerIdentity()==null && detailReaders().isEmpty() && services().isEmpty() && android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()) {
                    "Fresh isolated process required: service or attached window already exists"
                }
                delegateNames.forEach { name -> val lazy = field(app, name + "\$delegate") as Lazy<*>
                    saved[name]=lazy; originalInitialized[name]=lazy.isInitialized() }
                legacyNames.forEach { name -> val lazy = field(app, name + "\$delegate") as Lazy<*>; legacy[name]=lazy to lazy.isInitialized() }
                // A fresh process must not have acquired any original store before this entire group is installed.
                check(saved.values.none { it.isInitialized() }) { "Original delegate initialized before fixture isolation" }
                oldLanguage = field(app,"languagePreferences"); oldFailure=field(app,"journalObservationFailure")
                listOf("appearance","curves").forEach { savedPrefs[it]=context.getSharedPreferences(it,Context.MODE_PRIVATE).all.toMap() }
                diskBefore=businessDisk(); whitePrefFileBefore=whitePrefFiles()
                profileInstallerMarkerBefore=File(context.filesDir,"profileInstalled").takeIf {it.isFile}?.let(::sha)
                originalVisibilityObservers=(field(app.visibility,"observers") as Map<*,*>).entries.associate { it.key to it.value }
                app.registerActivityLifecycleCallbacks(lifecycle)
                val values = mapOf("feedbackPreferences" to feedback,"logs" to logs,"curves" to curves,"samples" to samples,"history" to history,
                    "customCurvesResult" to Result.success(custom),"curveUsageResult" to Result.success(usage),"beanInventoryResult" to Result.success(inventory),
                    "beanPreparationResult" to Result.success(preparation),"journalStoreResult" to Result.success(journal))
                // Set installed before mutation, so a partial install still runs the same strict finally cleanup.
                installed=true
                values.forEach { (name,value) -> write(app,name+"\$delegate",lazyOf(value)) }
                write(app,"journalObservationFailure",null)
                write(app,"languagePreferences",AppLanguagePreference(object : AppLanguagePreference.Storage {
                    override fun read() = "zh-Hans"; override fun write(tag: String) = tag == "zh-Hans" }))
                check(app.feedbackPreferences === feedback && app.logs === logs && app.curves === curves && app.samples === samples && app.history === history)
                check(app.customCurvesResult.getOrThrow() === custom && app.curveUsageResult.getOrThrow() === usage && app.beanInventoryResult.getOrThrow() === inventory &&
                    app.beanPreparationResult.getOrThrow() === preparation && app.journalResult.getOrThrow() === journal)
                check(context.getSharedPreferences("appearance",Context.MODE_PRIVATE).edit().putBoolean("dark",dark).commit())
                check(context.getSharedPreferences("curves",Context.MODE_PRIVATE).edit().putString("selected",curveId).commit())
                if(page=="extraction") {
                    MobileMonotonicClock.installForMock(clockOwner,initialMonotonicMs)
                    clockInstalled=true
                    check(MobileMonotonicClock.ownsMockClock(clockOwner))
                }
            }
        }
        private fun verifyServiceLazyIsolation(owner: MobileService) {
            check(serviceOriginalLazy.size==4 && serviceOriginalInitialized.values.none { it })
            serviceOriginalLazy.forEach { (key,lazy) ->
                check(!lazy.isInitialized()) { "M5 original service Lazy was evaluated: $key" }
                check(field(owner,key+"\$delegate") === (scopedServiceLazy[key] ?: lazy))
            }
            check(field(owner,"logs")===logs && field(owner,"history")===history && field(owner,"hub")==null && field(owner,"mock")!=null)
        }
        private fun beginService() {
            check(page=="extraction" && installed && clockInstalled)
            main {
                serviceBound=context.bindService(Intent(context,MobileService::class.java),serviceConnection,Context.BIND_AUTO_CREATE)
                check(serviceBound) { "M5 scoped service bind rejected" }
            }
            await("first scoped service callback with unopened recovery stores") {
                serviceCallbackFailure?.let { throw it }
                service!=null && scopedServiceLazy.size==2
            }
            val owner=requireNotNull(service)
            main {
                verifyServiceLazyIsolation(owner)
                check(context.startService(Intent(context,MobileService::class.java))!=null)
                serviceStarted=true
            }
            await("real Mock started with current machine and scale observation") {
                owner.running && owner.snapshot.coffeeAt==initialMonotonicMs && owner.snapshot.scaleObservation?.receivedAtMs==initialMonotonicMs &&
                    owner.snapshot.coffeeState==DeviceState.READY && owner.snapshot.scaleState==DeviceState.READY
            }
            main { verifyServiceLazyIsolation(owner) }
        }
        fun beginExtraction() {
            beginService()
            val owner=requireNotNull(service)
            main {
                verifyServiceLazyIsolation(owner)
                val profile=requireNotNull(curves.resolve(curveId,true,7))
                check(curves.validated(profile))
                nextId="m5-live-shot"
                check(owner.startShot(curveId,profile.scaleMode,7)==null) { "M5 real Mock start rejected" }
                check(owner.shotState==ExtractionState.RUNNING && owner.chartTraceIdentity==nextId && owner.chartCurveId==curveId)
                journal.edit(nextId,requireNotNull(journal.find(firstId)).notes)
            }
            val elapsedInputs=(0L..24000L step 1000).toList()+24600L
            for(elapsed in elapsedInputs) {
                val now=initialMonotonicMs+elapsed
                main { MobileMonotonicClock.advanceForMock(clockOwner,now); logicalInputTimes.add(now) }
                await("legal Mock tick/ShotSeries sample at elapsed=$elapsed") {
                    val frame=owner.snapshot.coffee as? ExtractionTelemetry
                    owner.snapshot.coffeeAt==now && owner.snapshot.scaleObservation?.receivedAtMs==now && frame!=null &&
                        owner.shotState==ExtractionState.RUNNING && owner.chartPoints.lastOrNull()?.elapsedMs==elapsed
                }
            }
            main {
                verifyServiceLazyIsolation(owner)
                check(owner.chartPoints.map { it.elapsedMs }==elapsedInputs)
                check(owner.chartPoints.last().elapsedMs==24600L && owner.chartPoints.last().weightHundredthsGram!=null)
                check(!shotRecovery.pending && machineWriteRecovery.kind==null)
                fixture.put("servicePolicy","unique_real_Mock_service_created_after_10Lazy_and_clock; guarded_2_recovery_Lazy_only; no_Home_no_BLE")
                    .put("liveShotId",owner.chartTraceIdentity).put("clockInputMonotonicMs",JSONArray(logicalInputTimes))
                    .put("clockInitialMs",initialMonotonicMs).put("clockFrozenForFrameOnly",true)
                    .put("liveSamples",pointRecords(owner.chartPoints)).put("machineObservation",owner.snapshot.coffee.toString())
                    .put("scaleObservation",owner.snapshot.scaleObservation.toString()).put("scaleSemantics","scale_reading_no_tare_context_no_effective_cup_claim")
                    .put("serviceOwnerId",serviceOwnerId).put("recoveryOriginalUninitialized",true)
            }
        }
        fun beginScenarioService(case: String): MobileService {
            check(case in extractionPendingSpecialCases && case!="no_service_ready")
            beginService()
            val owner=requireNotNull(service)
            if(case=="no_scale") {
                main { (field(owner,"mock") as MockDeviceRuntime).scaleConnected=false }
                await("original Mock scale-disconnected observation") { owner.snapshot.scaleState==DeviceState.DISCONNECTED }
            }
            main {
                owner.installMockExtractionScenario(clockOwner)
                scenarioInstalled=true
                nextId=extractionScenarioShotIds.getValue(case)
                check(owner.shotState==ExtractionState.IDLE && owner.mockExtractionOfferedFrameSerial==0L)
            }
            return owner
        }
        fun beginUnreadyService(): MobileService {
            check(page=="extraction" && installed && clockInstalled)
            main { serviceBound=context.bindService(Intent(context,MobileService::class.java),serviceConnection,Context.BIND_AUTO_CREATE);check(serviceBound) }
            await("unstarted unique Mock Service callback") { serviceCallbackFailure?.let {throw it};service!=null }
            return requireNotNull(service).also { owner -> main {
                check(!owner.running && owner.shotState==ExtractionState.IDLE && owner.snapshot.coffeeState==DeviceState.DISCONNECTED)
            } }
        }
        fun scenarioOwner()=clockOwner
        fun now()=MobileMonotonicClock.elapsedRealtime()
        fun installStaleScaleInput(owner: MobileService) {
            main {
                check(scenarioInstalled && !scaleInputInstalled && owner===service)
                owner.installScaleVisualInput(clockOwner)
                scaleInputInstalled=true
                val sample=ScaleObservation(1800,initialMonotonicMs,
                    ScaleCapabilities(tare=false,validatedWeightControl=false),ScaleEvidence.LIVE_READ_ONLY,
                    raw=ByteFrame(byteArrayOf()))
                owner.offerScaleVisualInput(clockOwner,DeviceState.READY,sample)
                check(owner.snapshot.scaleObservation?.receivedAtMs==initialMonotonicMs)
            }
        }
        fun advanceTo(elapsed: Long) {
            main {
                val target=initialMonotonicMs+elapsed
                check(target>MobileMonotonicClock.elapsedRealtime())
                MobileMonotonicClock.advanceForMock(clockOwner,target)
                logicalInputTimes.add(target)
            }
        }
        fun startScenarioShot(owner: MobileService, case: String): String {
            var id=""
            main {
                check(scenarioInstalled && owner===service && owner.shotState==ExtractionState.IDLE)
                val profile=requireNotNull(curves.resolve(curveId,owner.snapshot.scaleState==DeviceState.READY,7))
                check(curves.validated(profile) && profile.targetHundredthsGram==0)
                check(owner.startShot(curveId,profile.scaleMode,7)==null)
                id=requireNotNull(owner.chartTraceIdentity)
                check(id==extractionScenarioShotIds.getValue(case) && owner.shotState==ExtractionState.STARTING)
                check(owner.chartPoints.isEmpty() && owner.mockExtractionPendingStartId!=null)
            }
            return id
        }
        fun completeScenarioStart(owner: MobileService) {
            main {
                val request=requireNotNull(owner.mockExtractionPendingStartId)
                owner.completeMockExtractionStart(clockOwner,request,OperationResult.Success())
                check(owner.shotState==ExtractionState.RUNNING && owner.mockExtractionPendingStartId==null)
            }
        }
        fun offerScenarioFrame(owner: MobileService, elapsed: Long, water: Int, slot: Int=8): JSONObject {
            lateinit var record: JSONObject
            main {
                val before=owner.chartPoints.size;val serial=owner.mockExtractionOfferedFrameSerial
                val target=initialMonotonicMs+elapsed
                check(target>MobileMonotonicClock.elapsedRealtime())
                MobileMonotonicClock.advanceForMock(clockOwner,target)
                logicalInputTimes.add(target)
                val frame=ExtractionTelemetry(slot,(elapsed/1000).toInt(),90,water,9300,100,64,0,ByteFrame(byteArrayOf()))
                owner.offerMockExtractionFrame(clockOwner,frame)
                check(owner.mockExtractionOfferedFrameSerial==serial+1)
                val appended = owner.chartPoints.drop(before)
                check(appended.all { it.statusBits == 64 }) {
                    "Actual offerMockExtractionFrame points must preserve the raw status byte, not infer it from brewing"
                }
                record=JSONObject().put("serial",serial+1).put("ownedMonotonicMs",MobileMonotonicClock.elapsedRealtime())
                    .put("offeredStatusBits",64).put("appendedStatusBits",JSONArray(appended.map { it.statusBits }))
                    .put("elapsedMs",elapsed).put("waterTenthsMl",water).put("pointsBefore",before)
                    .put("pointsAfter",owner.chartPoints.size).put("actualNewPoints",owner.chartPoints.size-before)
            }
            return record
        }
        fun verifyExtraction(activity: Activity, captureStartedAtRealMs: Long,captureFinishedAtRealMs: Long) {
            main {
                val owner=requireNotNull(service)
                verifyServiceLazyIsolation(owner)
                check(field(activity,"service")===owner && field(activity,"bound")==true && field(activity,"visible")==true)
                check(owner.shotState==ExtractionState.RUNNING && owner.chartTraceIdentity=="m5-live-shot")
                check(MobileMonotonicClock.elapsedRealtime()==initialMonotonicMs+24600 && owner.snapshot.coffeeAt==MobileMonotonicClock.elapsedRealtime())
                val chart=field(activity,"chart") as ExtractionOverlayView
                check(chart.traceIdentity==owner.chartTraceIdentity && chart.points==ExtractionReference.align(owner.chartPoints).points && chart.reference.isEmpty())
                check(chart.visualEvidence.length()>0) { "M5 live main chart must have actual Canvas evidence" }
                val header = requireNotNull(root(activity).findViewWithTag<View>("product/extraction/header"))
                val identity = requireNotNull(root(activity).findViewWithTag<TextView>("product/extraction/identity"))
                val clock = requireNotNull(root(activity).findViewWithTag<TextView>("product/extraction/clock"))
                val inlineGuidance = requireNotNull(root(activity).findViewWithTag<TextView>("product/extraction/inline-guidance"))
                check(header.parent === chart.parent && header.height >= HoyiUi.dp(activity, 48) && observation(header).getBoolean("complete")) {
                    "Live header must share the chart chrome budget, not consume another page row" }
                check(identity.text.isNotBlank() && clock.text.contains("00:24") && whole(observation(clock)))
                check(inlineGuidance.text.toString() == activity.getString(R.string.extraction_running_guidance) &&
                    whole(observation(inlineGuidance)) && (field(activity, "readiness") as View).visibility == View.GONE) {
                    "Normal running guidance must remain complete in compact chrome without a duplicate full-width row" }
                val stop=root(activity).findViewWithTag<View>("product/extraction/stop")
                check(stop.isEnabled && stop.isShown && stop.height>=HoyiUi.dp(activity,56) && whole(observation(stop))) { "M5 actual running stop action not complete/fixed" }
                liveMetrics.map { "product/extraction/metric/$it/number" }.forEach { tag ->
                    val value=requireNotNull(root(activity).findViewWithTag<TextView>(tag)); check(value.text.toString()!="—" && whole(observation(value)))
                }
                val gauge = requireNotNull(root(activity).findViewWithTag<View>("product/extraction/pressure-gauge"))
                val pressureNumber = requireNotNull(root(activity).findViewWithTag<TextView>("product/extraction/metric/PRESSURE/number"))
                check(gauge is ViewGroup && gauge.findViewWithTag<TextView>("product/extraction/metric/PRESSURE/number") === pressureNumber &&
                    whole(observation(gauge))) { "Actual live pressure belongs to the compact dial, with one canonical number" }
                val liveGauge = gauge as LivePressureGauge
                val phase = field(liveGauge,"phaseLabel") as TextView
                check(phase.visibility == View.GONE && phase.text.isEmpty()) { "Running gauge must not show a pause phase" }
                val pressure = field(liveGauge,"pressure") as Float?
                val maximum = field(liveGauge,"maximum") as Float
                fun layoutGauge() {
                    liveGauge.measure(View.MeasureSpec.makeMeasureSpec(liveGauge.width,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(liveGauge.height,View.MeasureSpec.EXACTLY))
                    liveGauge.layout(liveGauge.left,liveGauge.top,liveGauge.right,liveGauge.bottom)
                }
                // Synchronous display-only transition; no service/session mutation or
                // substitute for the separately captured real running window.
                var phaseFailure: Throwable? = null
                try {
                    liveGauge.present(pressure,maximum,true); layoutGauge()
                    check(phase.isShown && phase.text.toString()==activity.getString(R.string.live_pressure_pause) &&
                        liveGauge.contentDescription.contains(activity.getString(R.string.live_pressure_pause_explanation)) &&
                        whole(observation(phase)) && whole(observation(liveGauge))) {
                        "Visible pause phase must keep its full text and explanatory accessibility label"
                    }
                } catch (error: Throwable) { phaseFailure=error; throw error }
                finally {
                    try { liveGauge.present(pressure,maximum,false); layoutGauge() }
                    catch (restore: Throwable) { if (phaseFailure!=null) phaseFailure.addSuppressed(restore) else throw restore }
                }
                val expectedUnits = listOf("bar", "mL", "g/s", "°C")
                liveMetrics.forEachIndexed { index, metric ->
                    val prefix = "product/extraction/metric/$metric"
                    val number = requireNotNull(root(activity).findViewWithTag<TextView>("$prefix/number"))
                    val unit = requireNotNull(root(activity).findViewWithTag<TextView>("$prefix/unit"))
                    check(unit.text.toString() == expectedUnits[index] && number.parent === unit.parent)
                    // Android 14 scales SP nonlinearly: validate the same native conversion used by TextView.
                    val metrics = activity.resources.displayMetrics
                    val numberSp = if (metric == ChartMetric.PRESSURE) 20f else 24f
                    val unitSp = if (metric == ChartMetric.PRESSURE) 12f else 14f
                    val numberPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, numberSp, metrics)
                    val unitPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, unitSp, metrics)
                    check(kotlin.math.abs(number.textSize - numberPx) < .1f) {
                        "$metric number must use native ${numberSp}sp: actual=${number.textSize}px expected=${numberPx}px" }
                    check(kotlin.math.abs(unit.textSize - unitPx) < .1f) {
                        "$metric unit must use native ${unitSp}sp: actual=${unit.textSize}px expected=${unitPx}px" }
                    val numberOrigin = IntArray(2); val unitOrigin = IntArray(2)
                    number.getLocationOnScreen(numberOrigin); unit.getLocationOnScreen(unitOrigin)
                    check(numberOrigin[1] + number.baseline == unitOrigin[1] + unit.baseline)
                }
                check(root(activity).findViewWithTag<View>("product/extraction/elapsed/number") == null &&
                    root(activity).findViewWithTag<View>("product/extraction/quantity/number") == null)
                val currentPaths = (0 until chart.visualEvidence.length()).map { chart.visualEvidence.getJSONObject(it) }
                    .filter { it.optString("operation") == "path" && !it.optBoolean("reference") }
                check(currentPaths.map { it.getString("metric") }.toSet() == liveMetrics.map { it.name }.toSet())
                currentPaths.forEach { path ->
                    check(path.getString("interpolation") == "monotone-hermite")
                    check(path.getJSONArray("cubicControlsPx").length() == path.getJSONArray("verticesPx").length() - 1)
                }
                File(directory,"extraction-business.json").writeText(JSONObject().put("actualMockStart",true).put("running",true)
                    .put("lastSampleElapsedMs",owner.chartPoints.last().elapsedMs).put("samples",pointRecords(owner.chartPoints))
                    .put("sameMonotonicDomain",true).put("clockMonotonicMs",MobileMonotonicClock.elapsedRealtime())
                    .put("realSystemClockEvidenceDeadline",true).put("captureStartedAtSystemElapsedMs",captureStartedAtRealMs)
                    .put("captureFinishedAtSystemElapsedMs",captureFinishedAtRealMs).put("frameProtocol","NativeWindowFrameEvidence_protocol2_unmodified_real_SystemClock_5000ms_zero_difference")
                    .put("originalRecoveryAndCredentialsUntouched",true).put("activeTraceIdentity",owner.chartTraceIdentity)
                    .put("scaleMeaning","scale_reading_not_tared_cup_mass").put("completed",true).toString(2))
            }
        }
        fun closeActivities() {
            main { check(readOnlyHistoryRootService()) { "M5 historical page changed its single read-only service" } }
            main { tracked.filter { !it.isDestroyed }.forEach { it.finish() } }
            await("all current scoped pages/dialogs closed before next saved-record case") {
                tracked.all { it.isDestroyed && it in destroyed } && android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()
            }
            main { check(readOnlyHistoryRootService()) { "M5 historical page service state changed after close" } }
        }
        fun activeActivity(): Activity? = tracked.lastOrNull { !it.isDestroyed }
        fun cleanup() {
            val proof = JSONObject().put("scopedOwnedDirectory",ownedDirectory.absolutePath)
                .put("noBackupFilesDir",context.noBackupFilesDir.canonicalPath)
                .put("businessDiskRoots",JSONArray(listOf("files","shared_prefs","databases",context.noBackupFilesDir.canonicalPath)))
            var cleanupFailure: Throwable? = null
            try {
                if (installed) {
                    main { tracked.filter { !it.isDestroyed }.forEach { it.finish() } }
                    await("all fixture Activities and dialogs destroyed") {
                        tracked.all { it.isDestroyed && it in destroyed } && android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()
                    }
                    if(page=="extraction") {
                        main {
                            tracked.filterIsInstance<MainActivity>().forEach { activity ->
                                val extraction=activity.supportFragmentManager.findFragmentByTag("extraction") as? ExtractionFragment
                                    ?: return@forEach
                                val handler=field(extraction,"handler") as Handler
                                check(field(extraction,"service")==null && !mainServiceBound(activity) && field(extraction,"visible")==false &&
                                    !handler.hasCallbacks(field(extraction,"refresh") as Runnable)) { "M5 destroyed Extraction still holds a service or refresh" }
                            }
                            if(serviceBound) { context.unbindService(serviceConnection); serviceBound=false }
                            val stopped=context.stopService(Intent(context,MobileService::class.java))
                            if(serviceStarted) check(stopped) { "M5 started scoped service stop rejected" }
                        }
                        await("scoped service actually destroyed and owner callbacks removed") {
                            val owner=service
                            services().isEmpty() && (owner==null || run {
                                val handler=field(owner,"handler") as Handler
                                val callbacks=listOf("mockTick","watchShot","leaveForeground","stopAutomaticScale")
                                callbacks.none { handler.hasCallbacks(field(owner,it) as Runnable) } && field(owner,"hub")==null &&
                                    !(field(feedback,"observers") as Map<*,*>).containsKey(serviceOwnerId) &&
                                    !(field(app.visibility,"observers") as Map<*,*>).containsKey(serviceOwnerId)
                            })
                        }
                        main {
                            check(!serviceBound && services().isEmpty())
                            check((field(app.visibility,"observers") as Map<*,*>)==originalVisibilityObservers) { "M5 original visibility observers changed" }
                            service?.let { owner ->
                                verifyServiceLazyIsolation(owner)
                                if(scenarioInstalled) {
                                    owner.clearMockExtractionScenario(clockOwner)
                                    scenarioInstalled=false
                                }
                                if(scaleInputInstalled) {
                                    owner.clearScaleVisualInput(clockOwner)
                                    scaleInputInstalled=false
                                }
                                proof.put("serviceOwnerId",serviceOwnerId).put("serviceOwnerCallbacksRemoved",true)
                                    .put("serviceHubClosed",field(owner,"hub")==null).put("serviceHandlersDrained",true)
                            }
                        }
                        proof.put("scopedServiceDestroyed",true).put("extractionActivityUnboundAndRefreshRemoved",true)
                            .put("originalVisibilityObserversPreserved",true)
                    } else {
                        main {
                            check(readOnlyHistoryRootService()) { "M5 History root changed its single read-only service" }
                            tracked.filterIsInstance<MainActivity>().forEach { activity ->
                                check(activity.currentService==null && !mainServiceBound(activity)) {
                                    "M5 destroyed History Main retained a service binding" }
                            }
                            if(page=="history") check(context.stopService(Intent(context,MobileService::class.java))) {
                                "M5 History root service stop rejected" }
                        }
                        await("History root service destroyed before original delegates restored") {
                            services().isEmpty() && (historyRootService?.let { owner ->
                                val handler=field(owner,"handler") as Handler
                                listOf("mockTick","watchShot","leaveForeground","stopAutomaticScale")
                                    .none { handler.hasCallbacks(field(owner,it) as Runnable) } &&
                                    field(owner,"hub")==null &&
                                    !(field(feedback,"observers") as Map<*,*>).containsKey(field(owner,"ownerId")) &&
                                    !(field(app.visibility,"observers") as Map<*,*>).containsKey(field(owner,"ownerId"))
                            } ?: true)
                        }
                        main { check((field(app.visibility,"observers") as Map<*,*>)==originalVisibilityObservers) }
                        proof.put("historyRootSingleReadOnlyServiceObserved",historyRootService!=null)
                            .put("historyRootServiceDestroyed",page=="history")
                    }
                    check(android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()) { "M5 fixture dialog/window remains after Activity destruction" }
                    // Activities close before any original Lazy is restored. Raw detail readers belong to
                    // this fresh scope (none existed before install); comparison pools are per actual instance.
                    val readerDeadline=SystemClock.elapsedRealtime()+10000
                    while(true) {
                        val active=detailReaders(); if(active.isEmpty()) break
                        active.forEach { reader -> reader.join((readerDeadline-SystemClock.elapsedRealtime()).coerceAtLeast(1)) }
                        check(SystemClock.elapsedRealtime()<readerDeadline) { "M5 detail reader did not terminate; original delegates retained" }
                    }
                    comparisonReaders.forEach { (activity,reader) ->
                        check(activity.isDestroyed && reader.isShutdown && reader.awaitTermination(10,TimeUnit.SECONDS)) {
                            "M5 comparison reader pool not terminated; original delegates retained" }
                    }
                    main { check(detailReaders().isEmpty() && services().isEmpty()) }
                    proof.put("activityDestroyedCount",destroyed.size).put("allActivitiesDestroyed",true)
                        .put("historyDetailReadersTerminated",true).put("comparisonReaderPoolsTerminated",true)
                        .put("noServiceBeforeOriginalDelegateRestore",true).put("mainQueueBarrierAfterReaders",true)
                }
                proof.put("ownedSampleRepositoryCreated",::samples.isInitialized).put("ownedTraceCreated",::logs.isInitialized)
                if (::samples.isInitialized) {
                    val writer=field(samples,"writer") as ExecutorService
                    writer.shutdown(); check(writer.awaitTermination(10,TimeUnit.SECONDS)) { "Scoped sample writer did not terminate" }
                }
                if (::logs.isInitialized) { logs.close(); check(logs.awaitTermination(10,TimeUnit.SECONDS)) { "Scoped trace writer did not terminate" } }
                check(sampleFailures.isEmpty()) { "Scoped sample writer failed" }
                proof.put("scopedWritersTerminated",true)
                proof.put("clipboardSAFSlots","NOT_TOUCHED")
                if(installed && page=="extraction") main {
                    // Only after all pages, service callbacks, readers and writers have drained.
                    service?.let { owner ->
                        verifyServiceLazyIsolation(owner)
                        serviceOriginalLazy.forEach { (key,lazy) -> write(owner,key+"\$delegate",lazy) }
                        serviceOriginalLazy.forEach { (key,lazy) ->
                            check(field(owner,key+"\$delegate")===lazy && lazy.isInitialized()==serviceOriginalInitialized.getValue(key))
                        }
                    }
                    if(clockInstalled) {
                        check(MobileMonotonicClock.ownsMockClock(clockOwner))
                        MobileMonotonicClock.uninstallForMock(clockOwner); clockInstalled=false
                        check(MobileMonotonicClock.mockOwnerIdentity()==null)
                    }
                    proof.put("serviceOriginalLazyIdentityAndInitializedRestored",true).put("mockClockRemovedAfterAllOwnersDrained",true)
                }
                if (installed) main {
                    saved.forEach { (name,lazy) -> write(app,name+"\$delegate",lazy) }
                    write(app,"languagePreferences",oldLanguage); write(app,"journalObservationFailure",oldFailure)
                    savedPrefs.forEach { (name,values) ->
                        val preferences = context.getSharedPreferences(name,Context.MODE_PRIVATE)
                        val keys = if (name == "appearance") listOf("dark") else listOf("selected")
                        val edit = preferences.edit()
                        keys.forEach { key ->
                            if (key !in values) edit.remove(key)
                            else when (val value = values[key]) {
                                is Boolean -> edit.putBoolean(key,value)
                                is String -> edit.putString(key,value)
                                is Int -> edit.putInt(key,value)
                                is Long -> edit.putLong(key,value)
                                is Float -> edit.putFloat(key,value)
                                is Set<*> -> {
                                    check(value.all { it is String }) { "Invalid string-set preference type" }
                                    @Suppress("UNCHECKED_CAST")
                                    edit.putStringSet(key,value as Set<String>)
                                }
                                else -> error("Unsupported original whitelist preference type: $name/$key")
                            }
                        }
                        check(edit.commit()) { "Cannot restore whitelist preference keys: $name/$keys" }
                    }
                    app.unregisterActivityLifecycleCallbacks(lifecycle)
                    saved.forEach { (name,lazy) -> check(field(app,name+"\$delegate") === lazy && lazy.isInitialized()==originalInitialized.getValue(name)) }
                    legacy.forEach { (name,pair) -> check(field(app,name+"\$delegate") === pair.first && pair.first.isInitialized()==pair.second) }
                    check(field(app,"languagePreferences") === oldLanguage && field(app,"journalObservationFailure") === oldFailure)
                    savedPrefs.forEach { (name,values) -> check(context.getSharedPreferences(name,Context.MODE_PRIVATE).all==values) }
                    val after = businessDisk()
                    proof.put("businessDiskBefore",JSONObject(diskBefore)).put("businessDiskAfter",JSONObject(after))
                        .put("androidxProfileInstallerMarkerBeforeSha256",profileInstallerMarkerBefore ?: JSONObject.NULL)
                        .put("androidxProfileInstallerMarkerAfterSha256",
                            File(context.filesDir,"profileInstalled").takeIf {it.isFile}?.let(::sha) ?: JSONObject.NULL)
                    check(after==diskBefore) { "Original business disk changed; no rollback attempted" }
                    proof.put("originalLazyIdentityAndInitializedRestored",true).put("legacyUnchanged",true)
                        .put("typedPreferencesRestored",true).put("businessDiskByteUnchanged",true)
                        .put("whitePrefFilesBefore",JSONObject(whitePrefFileBefore)).put("whitePrefFilesAfter",JSONObject(whitePrefFiles()))
                        .put("whitePrefPhysicalBytesMayDiffer","only appearance.dark/curves.selected typed restoration; no file deletion or byte rollback")
                }
                proof.put("status","PASS_ISOLATION_ONLY")
            } catch (failure: Throwable) {
                cleanupFailure=failure
                try {
                    proof.put("status","FAIL").put("failure",failure.stackTraceToString())
                } catch (reportFailure: Throwable) {
                    failure.addSuppressed(reportFailure)
                }
                // Do not restore original delegates while a scoped Activity/service/writer may still hold references.
                throw failure
            } finally {
                try {
                    proof.put("sampleFailureScopeCase",directory.name).put("sampleFailureOwnedScope",ownedDirectory.absolutePath)
                    proof.put("sampleFailures",JSONArray(sampleFailures.map { error -> JSONObject()
                        .put("exceptionClass",error.javaClass.name).put("message",error.message ?: JSONObject.NULL)
                        .put("stackTrace",error.stackTraceToString())
                        .put("causeClass",error.cause?.javaClass?.name ?: JSONObject.NULL)
                        .put("causeMessage",error.cause?.message ?: JSONObject.NULL)
                        .put("suppressed",JSONArray(error.suppressed.map {it.stackTraceToString()})) }))
                    File(directory,"fixture-isolation.json").writeText(proof.toString(2))
                } catch (reportFailure: Throwable) {
                    val original=cleanupFailure
                    if(original==null) throw reportFailure else original.addSuppressed(reportFailure)
                }
            }
        }
    }
    /** Keep raw hierarchy coordinates; derive a screen rect from measured origins, not clipped edges. */
    private fun historyVisibility(view: View): JSONObject {
        val ownerRoot=view.rootView
        val origin=IntArray(2);view.getLocationOnScreen(origin)
        val rootScreen=IntArray(2);ownerRoot.getLocationOnScreen(rootScreen)
        val rootWindow=IntArray(2);ownerRoot.getLocationInWindow(rootWindow)
        val raw=Rect();val targetGlobalOffset=android.graphics.Point()
        val shown=view.getGlobalVisibleRect(raw,targetGlobalOffset)
        val rootRaw=Rect();val rootGlobalOffset=android.graphics.Point()
        val rootShown=ownerRoot.getGlobalVisibleRect(rootRaw,rootGlobalOffset)
        // getGlobalVisibleRect's Point includes the view's own scroll; undo it to obtain its origin.
        val dx=rootScreen[0]-rootGlobalOffset.x-ownerRoot.scrollX
        val dy=rootScreen[1]-rootGlobalOffset.y-ownerRoot.scrollY
        val derived=Rect(raw).apply {if(shown && rootShown)offset(dx,dy)}
        val full=Rect(origin[0],origin[1],origin[0]+view.width,origin[1]+view.height)
        val mappedOrigin=intArrayOf(targetGlobalOffset.x+view.scrollX+dx,targetGlobalOffset.y+view.scrollY+dy)
        var identity=true;var current:View?=view
        while(current!=null) {
            val target=current
            identity=identity && target.matrix.isIdentity && target.scaleX==1f && target.scaleY==1f &&
                target.rotation==0f && target.rotationX==0f && target.rotationY==0f &&
                target.translationX==0f && target.translationY==0f && target.translationZ==0f
            if(target===ownerRoot)break
            current=target.parent as? View
        }
        val sameRoot=current===ownerRoot && view.isAttachedToWindow && ownerRoot.isAttachedToWindow &&
            view.windowToken!=null && view.windowToken===ownerRoot.windowToken && view.display!=null &&
            view.display?.displayId==ownerRoot.display?.displayId
        val mapping=shown && rootShown && sameRoot && identity && mappedOrigin.contentEquals(origin)
        return JSONObject().put("rectPx",rect(full)).put("visibleRectPx",rect(derived)).put("rectCoordinateSpace","screen")
            .put("rawGlobalVisibleRectRootPx",rect(raw)).put("rawRootGlobalVisibleRect",rect(rootRaw))
            .put("rawGlobalVisibleRectDefined",shown).put("rootGlobalVisibleRectDefined",rootShown)
            .put("targetGlobalOffsetPointPx",JSONArray(listOf(targetGlobalOffset.x,targetGlobalOffset.y)))
            .put("rootGlobalOffsetPointPx",JSONArray(listOf(rootGlobalOffset.x,rootGlobalOffset.y)))
            .put("rootOriginOnScreenPx",JSONArray(rootScreen.toList())).put("rootOriginInWindowPx",JSONArray(rootWindow.toList()))
            .put("rootScrollPx",JSONArray(listOf(ownerRoot.scrollX,ownerRoot.scrollY)))
            .put("targetScrollPx",JSONArray(listOf(view.scrollX,view.scrollY)))
            .put("derivedScreenOffsetPx",JSONArray(listOf(dx,dy))).put("mappedScreenOriginPx",JSONArray(mappedOrigin.toList()))
            .put("rootIdentity",System.identityHashCode(ownerRoot)).put("attachedToSameRootWindow",sameRoot)
            .put("rootAttached",ownerRoot.isAttachedToWindow).put("targetAttached",view.isAttachedToWindow)
            .put("rootDisplayId",ownerRoot.display?.displayId ?: JSONObject.NULL).put("targetDisplayId",view.display?.displayId ?: JSONObject.NULL)
            .put("identityTransformChain",identity).put("screenMappingVerified",mapping)
            .put("visibleRectConversion","raw_global_rect_plus_measured_root_screen_minus_root_global_Point_origin; own_scroll_explicitly_removed")
            .put("visibilitySemantics","exact_hierarchy_clip_only; not_system_window_or_IME_occlusion_proof")
            .put("globalVisible",shown).put("complete",mapping && view.width>0 && view.height>0 && derived==full)
    }
    /** Embedded History only: copy the existing producer budget and actual Canvas geometry, not estimates. */
    private fun embeddedHistoryEvidence(activity: Activity): JSONObject? {
        val preview=root(activity).findViewWithTag<View>("product/history/preview") ?: return null
        val chart=requireNotNull(root(activity).findViewWithTag<ShotChartView>("product/history/chart"))
        val plot=requireNotNull(chart.findViewWithTag<View>("chart-plot"))
        val explanation=requireNotNull(chart.embeddedExplanationView)
        val producer=chart.getChildAt(0) as ExtractionOverlayView
        val content=chart.parent as ViewGroup
        val budget=JSONObject((field(preview,"productLayoutEvidence") as JSONObject).toString())
        val plotOrigin=IntArray(2);plot.getLocationOnScreen(plotOrigin)
        val visible=historyVisibility(plot).getJSONArray("visibleRectPx")
        val viewport=android.graphics.RectF(visible.getDouble(0).toFloat(),visible.getDouble(1).toFloat(),visible.getDouble(2).toFloat(),visible.getDouble(3).toFloat())
        val operations=(0 until chart.visualEvidence.length()).map {chart.visualEvidence.getJSONObject(it)}
        val drawing=operations.singleOrNull {it.optString("operation")=="plot"}
        val plotBox=drawing?.getJSONArray("boundsPx")?.let {box -> android.graphics.RectF(
            box.getDouble(0).toFloat()+plotOrigin[0],box.getDouble(1).toFloat()+plotOrigin[1],
            box.getDouble(2).toFloat()+plotOrigin[0],box.getDouble(3).toFloat()+plotOrigin[1])}
        val visiblePlot=plotBox?.let {box -> android.graphics.RectF(box).apply {if(!intersect(viewport))setEmpty()} }
        val inks=operations.filter {it.optString("operation")=="text" &&
            it.optString("role") in setOf("axis-unit","axis-tick","time-tick","time-unit")}.map {operation ->
            val raw=operation.getJSONArray("glyphBoundsPx")
            val ink=android.graphics.RectF(raw.getDouble(0).toFloat()+plotOrigin[0],raw.getDouble(1).toFloat()+plotOrigin[1],
                raw.getDouble(2).toFloat()+plotOrigin[0],raw.getDouble(3).toFloat()+plotOrigin[1])
            JSONObject().put("role",operation.getString("role")).put("text",operation.getString("text"))
                .put("glyphScreenBoundsPx",JSONArray(listOf(ink.left,ink.top,ink.right,ink.bottom)))
                .put("completeInVisiblePlotView",ink.left>=viewport.left && ink.top>=viewport.top && ink.right<=viewport.right && ink.bottom<=viewport.bottom)
        }
        val projected=field(producer,"data") as FourMetricChartData
        val sampling=projected.observedThroughMs?.let {activity.getString(R.string.task_chart_summary_observed,
            String.format(java.util.Locale.ROOT,"%.1f",it/1000.0))} ?: activity.getString(R.string.task_chart_summary_waiting)
        val legend=requireNotNull(chart.findViewWithTag<View>("product/history/chart-legend"))
        val warning=root(activity).findViewWithTag<TextView>("product/history/warning")
        return JSONObject().put("budget",budget).put("budgetSource","deep_copy_existing_EmbeddedHistoryPreview.productLayoutEvidence")
            .put("chart",historyVisibility(chart)).put("plotView",historyVisibility(plot)).put("explanation",observation(explanation))
            .put("explanationScreenVisibility",historyVisibility(explanation)).put("explanationText",explanation.text.toString())
            .put("samePermanentProducerView",producer.embeddedExplanationView===explanation)
            .put("externalSiblingAfterChart",explanation.parent===content && content.indexOfChild(explanation)==content.indexOfChild(chart)+1)
            .put("sameProjectionSamplingDescription",explanation.text.toString().contains(sampling))
            .put("warning",warning?.let { observation(it) } ?: JSONObject.NULL)
            .put("warningScreenVisibility",warning?.let { historyVisibility(it) } ?: JSONObject.NULL)
            .put("warningText",warning?.text?.toString() ?: JSONObject.NULL)
            .put("legend",historyVisibility(legend)).put("legendActions",JSONArray(nodes(legend).filterIsInstance<Button>().filter {it.isShown}.map {
                JSONObject().put("observation",observation(it)).put("screenVisibility",historyVisibility(it)).put("heightPx",it.height)
            })).put("axisInk",JSONArray(inks)).put("actualCanvas",JSONArray(chart.visualEvidence.toString())).put("actualSampleCount",chart.points.size)
            .put("actualPlotHeightDp",plotBox?.let {it.height()/activity.resources.displayMetrics.density} ?: JSONObject.NULL)
            .put("initialVisiblePlotHeightDp",visiblePlot?.let {it.height()/activity.resources.displayMetrics.density} ?: JSONObject.NULL)
    }
    private fun requireEmbeddedHistoryInitial(activity: Activity, folder: File, evidence:JSONObject,
        declaredCurrent:List<ShotPoint>,declaredReference:List<ShotPoint>,emptyExpected:Boolean=false) {
        val density=activity.resources.displayMetrics.density
        File(folder,"history-initial-chart.json").writeText(evidence.toString(2))
        val chart=nodes(root(activity)).filterIsInstance<ShotChartView>().single()
        val overlay=nodes(chart).filterIsInstance<ExtractionOverlayView>().single()
        check(chart.points==declaredCurrent && overlay.reference==declaredReference)
        check(evidence.getBoolean("samePermanentProducerView") && evidence.getBoolean("externalSiblingAfterChart") &&
            evidence.getBoolean("sameProjectionSamplingDescription"))
        if(evidence.isNull("actualPlotHeightDp")) {
            check(emptyExpected && evidence.getInt("actualSampleCount")==0) {"M5 nonempty History has no Canvas plot"}
            check((0 until evidence.getJSONArray("actualCanvas").length()).none {evidence.getJSONArray("actualCanvas").getJSONObject(it).optString("operation")=="path"})
        }
        else check(evidence.getDouble("actualPlotHeightDp")>=96.0 && evidence.getDouble("initialVisiblePlotHeightDp")>=96.0)
        val budget=evidence.getJSONObject("budget")
        check(budget.getInt("chartLegendNaturalPx")>0 && budget.getInt("externalExplanationNaturalPx")>0 &&
            budget.getString("explanationPlacement")=="same_permanent_producer_view_after_complete_chart_before_notes")
        val widthFits=!evidence.isNull("warning") && budget.getInt("titleNaturalWidthPx")+
            budget.getInt("titleWarningGapPx")+budget.getInt("warningNaturalWidthPx")<=budget.getInt("titleWarningRowAvailableWidthPx")
        val shouldInline=widthFits && budget.getInt("firstScreenMinimumBeforePx")>budget.getInt("contentViewportPx")
        check(budget.getBoolean("titleWarningWidthFits")==widthFits &&
            budget.getBoolean("titleWarningInlineCondition")==shouldInline &&
            budget.getBoolean("titleWarningInlineResolved")==shouldInline &&
            budget.getBoolean("firstScreenBudgetSatisfiable")==
                (budget.getInt("firstScreenMinimumResolvedPx")<=budget.getInt("contentViewportPx")))
        if(!evidence.isNull("warning")) check(evidence.getString("warningText")==activity.getString(R.string.history_unknown_warning) &&
            evidence.getJSONObject("warningScreenVisibility").getBoolean("complete") && whole(evidence.getJSONObject("warning")))
        val hasWeight=(declaredCurrent+declaredReference).any {it.weightHundredthsGram!=null}
        val expectedLegend=listOf("chart-metric:PRESSURE","chart-metric:WATER")+
            (if(hasWeight)listOf("chart-metric:WEIGHT") else emptyList())+"chart-metric:TEMPERATURE"
        val actions=evidence.getJSONArray("legendActions")
        check((0 until actions.length()).map {actions.getJSONObject(it).getJSONObject("observation").getString("semanticId")}==expectedLegend)
        for(index in 0 until actions.length()) {
            val value=actions.getJSONObject(index)
            check(value.getInt("heightPx")>=(48*density).toInt())
            check(value.getJSONObject("screenVisibility").getBoolean("complete") && whole(value.getJSONObject("observation")))
        }
        if(activity.resources.configuration.fontScale==1f && !evidence.isNull("actualPlotHeightDp")) {
            check(evidence.getJSONObject("chart").getBoolean("complete")) {"M5 standard History initial chart/time axis is not wholly visible; no pre-scroll accepted"}
            val inks=evidence.getJSONArray("axisInk");check(inks.length()>0)
            for(index in 0 until inks.length())check(inks.getJSONObject(index).getBoolean("completeInVisiblePlotView")) {
                "M5 standard History initial actual axis glyph is clipped"}
        }
    }
    private fun historyPreviewReachability(activity: Activity, scope:Scope, folder:File,
        sourceNotes: BrewJournal.Notes, emptyExpected:Boolean=false) {
        val scroll=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/history/preview-scroll"))
        val chart=requireNotNull(root(activity).findViewWithTag<ShotChartView>("product/history/chart"))
        val explanation=requireNotNull(chart.embeddedExplanationView)
        val saved=scroll.scrollY;check(saved==0) {"M5 fresh initial History preview must not start pre-scrolled"}
        val nativeBefore=scope.journal.exportJson();val reached=JSONArray()
        val review = requireNotNull(scroll.findViewWithTag<View>("product/history/personal-review"))
        val reviewAction = historyMainValue {
            requireHistoryShotActionGroup(activity, scroll)
            requireNotNull(scroll.findViewWithTag<Button>("product/history/review"))
        }
        val expectedFields = listOfNotNull(
            sourceNotes.taste.takeIf(String::isNotBlank)?.let { "taste" to (R.string.journal_taste to it) },
            sourceNotes.nextAdjustment.takeIf(String::isNotBlank)?.let { "next" to (R.string.journal_next to it) },
        )
        val expectedSummaries = expectedFields.map { (_, field) ->
            activity.getString(R.string.journal_field_value, activity.getString(field.first), field.second)
        }
        val hasNotes = expectedSummaries.isNotEmpty()
        val expectedAction = activity.getString(R.string.history_preview_edit_review)
        val notes = historyMainValue {
            val summary = visibleTextViews(review)
            check(summary.none { it is Button } && reviewAction.text.toString() == expectedAction)
            val expectedTexts = if (hasNotes) listOf(activity.getString(R.string.history_preview_personal_review)) + expectedSummaries
                else emptyList()
            check(summary.map { it.text.toString() } == expectedTexts) {
                "History preview must only show the expected saved fields, without empty title or placeholders"
            }
            if (hasNotes) summary.drop(1) else summary
        }
        fun reach(view:View, name:String) {
            main {view.requestRectangleOnScreen(Rect(0,0,view.width,view.height),true)}
            frames.committedFrame(root(activity))
            if (view !is Button) capture(activity,File(folder,"states/history-preview-$name-reachable"))
            main {
                check(historyVisibility(view).getBoolean("complete"))
                if(view is Button) check(view.width>=HoyiUi.dp(activity,48) && view.height>=HoyiUi.dp(activity,48))
                if(view is TextView)check(whole(observation(view))) {"M5 full explanation/note text cannot be reached"}
                if(view===chart) {
                    val evidence=requireNotNull(embeddedHistoryEvidence(activity));val inks=evidence.getJSONArray("axisInk")
                    if(evidence.isNull("actualPlotHeightDp"))check(emptyExpected && chart.points.isEmpty())
                    else {
                        check(evidence.getDouble("actualPlotHeightDp")>=96.0 && inks.length()>0)
                        for(index in 0 until inks.length())check(inks.getJSONObject(index).getBoolean("completeInVisiblePlotView"))
                    }
                }
                reached.put(JSONObject().put("target",name).put("visibility",historyVisibility(view)).put("scrollY",scroll.scrollY))
            }
        }
        try {
            for (action in listOf("ai-review", "compare", "full-page", "review")) {
                val button=requireNotNull(scroll.findViewWithTag<Button>("product/history/$action"))
                reach(button,action)
            }
            reach(chart,"chart")
            reach(explanation,"explanation")
            notes.zip(expectedFields).forEach { (note, field) -> reach(note, "note-${field.first}") }
        } finally {
            main {scroll.scrollTo(0,saved)};frames.committedFrame(root(activity))
            main {check(scroll.scrollY==saved);check(chart.embeddedExplanationView===explanation)}
        }
        check(scope.journal.exportJson()==nativeBefore)
        capture(activity,File(folder,"states/history-preview-restored"))
        File(folder,"history-preview-reachability.json").writeText(JSONObject().put("targets",reached).put("initialScrollY",saved)
            .put("restoredScrollY",scroll.scrollY).put("exactScrollRestored",true).put("permanentExplanationIdentityPreserved",true)
            .put("reviewActionText",expectedAction).put("reviewSummaryCount",notes.size)
            .put("readOnlyJournalUnchanged",true).put("completed",true).toString(2))
    }
    private fun screenObservation(view:View):JSONObject {
        val result=observation(view).put("complete",historyVisibility(view).getBoolean("complete"))
        val texts=visibleTextViews(view)
        val lines=result.getJSONArray("textLineBoxes")
        check(texts.size==lines.length())
        texts.forEachIndexed {index,text -> lines.getJSONObject(index).put("fullViewVisible",historyVisibility(text).getBoolean("complete")) }
        return result
    }
    private fun standaloneHistoryEvidence(activity:Activity):JSONObject? {
        val budgetView=root(activity).findViewWithTag<View>("product/history/standalone-plot-budget") ?: return null
        val chart=requireNotNull(root(activity).findViewWithTag<ShotChartView>("product/history/chart"))
        val plot=requireNotNull(chart.findViewWithTag<View>("chart-plot"))
        val visibility=historyVisibility(plot)
        val clipped=visibility.getJSONArray("visibleRectPx")
        val clip=android.graphics.RectF(clipped.getDouble(0).toFloat(),clipped.getDouble(1).toFloat(),clipped.getDouble(2).toFloat(),clipped.getDouble(3).toFloat())
        val origin=IntArray(2);plot.getLocationOnScreen(origin)
        val operations=(0 until chart.visualEvidence.length()).map {chart.visualEvidence.getJSONObject(it)}
        val drawing=operations.singleOrNull {it.optString("operation")=="plot"}
        val bounds=drawing?.getJSONArray("boundsPx")?.let {b -> android.graphics.RectF(
            b.getDouble(0).toFloat()+origin[0],b.getDouble(1).toFloat()+origin[1],
            b.getDouble(2).toFloat()+origin[0],b.getDouble(3).toFloat()+origin[1]) }
        val visible=bounds?.let {android.graphics.RectF(it).apply {if(!intersect(clip))setEmpty()} }
        return JSONObject().put("budget",JSONObject((field(budgetView,"productLayoutEvidence") as JSONObject).toString()))
            .put("budgetSource","deep_copy_existing_StandaloneHistoryPlot.productLayoutEvidence")
            .put("plotView",visibility).put("actualCanvas",JSONArray(chart.visualEvidence.toString()))
            .put("emptySamples",chart.points.isEmpty()).put("actualSampleCount",chart.points.size)
            .put("plotPresent",bounds!=null).put("actualPlotHeightDp",bounds?.height()?.div(activity.resources.displayMetrics.density) ?: JSONObject.NULL)
            .put("visiblePlotHeightDp",visible?.height()?.div(activity.resources.displayMetrics.density) ?: JSONObject.NULL)
            .put("plotBoundsScreenPx",bounds?.let {JSONArray(listOf(it.left,it.top,it.right,it.bottom))} ?: JSONObject.NULL)
            .put("visiblePlotBoundsScreenPx",visible?.let {JSONArray(listOf(it.left,it.top,it.right,it.bottom))} ?: JSONObject.NULL)
    }
    private fun requireStandaloneHistoryPlot(activity:Activity,folder:File,evidence:JSONObject,emptyExpected:Boolean) {
        File(folder,"standalone-history-plot.json").writeText(evidence.toString(2))
        check(evidence.getBoolean("emptySamples")==emptyExpected)
        check(evidence.getJSONObject("budget").getInt("minimumPlotDp")==160)
        if(!evidence.getBoolean("plotPresent")) {
            check(emptyExpected && evidence.getInt("actualSampleCount")==0) {"M5 nonempty Detail has no actual Canvas plot"}
            check((0 until evidence.getJSONArray("actualCanvas").length()).none {
                evidence.getJSONArray("actualCanvas").getJSONObject(it).optString("operation")=="path" })
        } else {
            check(evidence.getJSONObject("plotView").getBoolean("screenMappingVerified"))
            check(evidence.getDouble("actualPlotHeightDp")>=160.0 && evidence.getDouble("visiblePlotHeightDp")>=160.0) {
                "C Detail real Canvas plot / visible intersection <160dp: $evidence"}
        }
    }
    private fun geometry(activity: Activity): JSONObject {
        check(Looper.myLooper()===Looper.getMainLooper()) { "M5 geometry must observe text on the main thread" }
        val textCache=IdentityHashMap<TextView,JSONObject>()
        val content=root(activity); val origin=IntArray(2); content.getLocationOnScreen(origin)
        val insets=requireNotNull(content.rootWindowInsets); val bars=insets.getInsets(WindowInsets.Type.systemBars())
        val config=activity.resources.configuration
        val charts=nodes(content).filter { it is ShotChartView || it is TwoCupChartView || it is ExtractionOverlayView }
        return JSONObject().apply { if(activity is MainActivity &&
            activity.supportFragmentManager.primaryNavigationFragment is HistoryFragment) {
            put("embeddedHistoryPreview",embeddedHistoryEvidence(activity) ?: JSONObject.NULL)
        }
            if(activity is HistoryDetailActivity)put("standaloneHistoryPlot",standaloneHistoryEvidence(activity) ?: JSONObject.NULL)
        }.put("windowMetricsBoundsPx",rect(activity.windowManager.currentWindowMetrics.bounds))
            .put("appOriginPx",JSONArray(origin.toList())).put("appSizePx",JSONArray(listOf(content.width,content.height)))
            .put("systemInsetsPx",JSONArray(listOf(bars.left,bars.top,bars.right,bars.bottom)))
            .put("imeVisible",insets.isVisible(WindowInsets.Type.ime())).put("densityDpi",config.densityDpi)
            .put("fontScale",config.fontScale).put("locale",config.locales.toLanguageTags())
            .put("uiModeNightMeaning",when(config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) {
                android.content.res.Configuration.UI_MODE_NIGHT_YES -> "dark"
                android.content.res.Configuration.UI_MODE_NIGHT_NO -> "light"; else -> "undefined"
            }).put("nodes",JSONArray(nodes(content).filter { it.tag is String || it is TextView }.map { observation(it,textCache) }))
            .put("charts",JSONArray(charts.map { chart ->
                val evidence=when(chart) { is ShotChartView->chart.visualEvidence; is TwoCupChartView->chart.visualEvidence
                    is ExtractionOverlayView->chart.visualEvidence; else->error("Unrecognized chart") }
                JSONObject().put("class",chart.javaClass.simpleName).put("rect",observation(chart,textCache)).put("canvasEvidence",evidence)
                    .apply { if (chart is TwoCupChartView) put("metric",chart.metric.name) }
            }))
    }
    private fun start(type: Class<out Activity>, extras: (Intent)->Unit = {}): Activity {
        if(type==ExtractionActivity::class.java) return MainPageTestHost.launch(test,extraction=true).activity
        if(type==HistoryActivity::class.java) return MainPageTestHost.launch(test,TaskDestination.HISTORY).activity
        val intent=Intent(context,type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); extras(intent)
        return test.startActivitySync(intent).also { activity -> await("${type.simpleName} ready") {
            activity.hasWindowFocus() && root(activity).isLaidOut && !root(activity).isLayoutRequested } }
    }
    private fun recreate(activity: Activity): Activity {
        val monitor=test.addMonitor(activity.javaClass.name,null,false)
        try {
            main { activity.recreate() }
            return (test.waitForMonitorWithTimeout(monitor,10000) ?: error("M5 real recreation missing")).also { replacement ->
                await("recreated page ready") { replacement.hasWindowFocus() && root(replacement).isLaidOut && !root(replacement).isLayoutRequested }
            }
        } finally { test.removeMonitor(monitor) }
    }
    private fun chartReady(activity: Activity) {
        await("actual asynchronous saved samples displayed") {
            val chart=nodes(root(activity)).filterIsInstance<ShotChartView>().firstOrNull()
            val comparison=nodes(root(activity)).filterIsInstance<TwoCupChartView>().firstOrNull()
            (chart!=null && chart.points.isNotEmpty() || comparison!=null && comparison.firstPoints.isNotEmpty() && comparison.secondPoints.isNotEmpty()) &&
                !root(activity).isLayoutRequested
        }
    }
    private fun diagnostic(activity: Activity, folder: File) {
        check(folder.isDirectory || folder.mkdirs())
        val bitmap=requireNotNull(test.uiAutomation.takeScreenshot())
        try { File(folder,"window.png").outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) } }
        finally { bitmap.recycle() }
        main { WindowProofStreamingWriter.writeStrict(geometry(activity).put("sameCompositorFrameProven",false)
            .put("protocol","unsynchronized_failure_diagnostic_not_protocol2_acceptance"),File(folder,"geometry.json")) }
    }
    private fun baselineView(view: TextView?): JSONObject {
        if (view == null) return JSONObject().put("present", false).put("valid", false)
            .put("invalidReason", "missing_unit_view")
        val attached=view.isAttachedToWindow; val shown=view.isShown; val requested=view.isLayoutRequested
        val layoutPresent=view.layout!=null; val local=view.baseline
        val origin=IntArray(2); if(attached) view.getLocationOnScreen(origin)
        val valid=attached && shown && layoutPresent && !requested && local>=0
        val reason=when {
            !attached -> "detached_view"
            !shown -> "not_shown"
            !layoutPresent -> "text_layout_not_built"
            requested -> "view_layout_requested"
            local<0 -> "negative_local_baseline"
            else -> null
        }
        return JSONObject().put("present",true).put("identity",System.identityHashCode(view))
            .put("text",view.text.toString()).put("attached",attached).put("isShown",shown)
            .put("layoutPresent",layoutPresent).put("viewLayoutRequested",requested)
            .put("originOnScreenPx",if(attached) JSONArray(origin.toList()) else JSONObject.NULL)
            .put("localBaselinePx",local)
            .put("screenBaselinePx",if(valid) origin[1]+local else JSONObject.NULL)
            .put("valid",valid).put("invalidReason",reason ?: JSONObject.NULL)
    }
    private fun baselinePairs(activity: Activity): JSONArray {
        val content=root(activity); val pairs=JSONArray()
        nodes(content).filterIsInstance<TextView>().filter { (it.tag as? String)?.endsWith("/number")==true && it.isShown }
            .forEach { number ->
                val prefix=(number.tag as String).removeSuffix("/number")
                val unit=content.findViewWithTag<TextView>("$prefix/unit")
                if(unit==null || !unit.isShown) return@forEach
                val numberEvidence=baselineView(number); val unitEvidence=baselineView(unit)
                val valid=numberEvidence.getBoolean("valid") && unitEvidence.getBoolean("valid")
                val exact=valid && numberEvidence.getInt("screenBaselinePx")==unitEvidence.getInt("screenBaselinePx")
                pairs.put(JSONObject().put("semanticId",prefix)
                    .put("number",numberEvidence).put("unit",unitEvidence)
                    .put("numberBaselineOnScreenPx",if(valid) numberEvidence.getInt("screenBaselinePx") else JSONObject.NULL)
                    .put("unitBaselineOnScreenPx",if(valid) unitEvidence.getInt("screenBaselinePx") else JSONObject.NULL)
                    .put("status",when { !valid -> "FAIL_INVALID_BASELINE"; exact -> "PASS_EXACT_BASELINE_ONLY"; else -> "FAIL_EXACT_BASELINE_MISMATCH" }))
            }
        return pairs
    }
    private fun captureTarget(activity: Activity): JSONObject {
        val pairs=baselinePairs(activity)
        return geometry(activity).apply {if(activity is HistoryDetailActivity)put("standaloneHeader",standaloneHeaderSnapshot(activity))}
            .put("typographyEvidence",TaskTypographyEvidence.snapshot(activity))
            .put("baselinePairs",pairs).put("baselinePairCount",pairs.length())
            .put("baselinePairIds",JSONArray((0 until pairs.length()).map {pairs.getJSONObject(it).getString("semanticId")}))
    }
    private fun capture(activity: Activity, folder: File): NativeWindowFrameEvidence.CapturedFrame {
        check(folder.isDirectory || folder.mkdirs())
        main { TaskTypographyEvidence.verify(activity) }
        val result=frames.screenshot(activity,root(activity),File(folder,"window.png")) { captureTarget(activity) }
        val target=result.target; val pairs=target.getJSONArray("baselinePairs")
        WindowProofStreamingWriter.writeStrict(target,File(folder,"geometry.json"))
        WindowProofStreamingWriter.writeStrict(target.getJSONObject("typographyEvidence"),
            File(folder,"${activity.javaClass.simpleName}-typography.json"))
        File(folder,"baseline-alignment.json").writeText(pairs.toString(2))
        check(target.getInt("baselinePairCount")==pairs.length() &&
            target.getJSONArray("baselinePairIds").length()==pairs.length()) {"M5 baseline pair count/ID mismatch"}
        for(index in 0 until pairs.length()) {
            val pair=pairs.getJSONObject(index); val id=pair.getString("semanticId")
            check(target.getJSONArray("baselinePairIds").getString(index)==id) {"M5 baseline pair ID mismatch: $id"}
            check(pair.getJSONObject("number").getBoolean("valid") && pair.getJSONObject("unit").getBoolean("valid")) {
                "M5 actual number/unit baseline invalid: $id ${pair.getJSONObject("number").optString("invalidReason")} / ${pair.getJSONObject("unit").optString("invalidReason")}" }
            check(pair.getInt("numberBaselineOnScreenPx")==pair.getInt("unitBaselineOnScreenPx") &&
                pair.getString("status")=="PASS_EXACT_BASELINE_ONLY") {"M5 actual number/unit baseline mismatch: $id"}
        }
        check(result.proof.getInt("protocolVersion")==2 && result.proof.getBoolean("accepted"))
        return result
    }
    private fun requireExtractionPlot(activity: Activity, folder: File, frame: NativeWindowFrameEvidence.CapturedFrame): JSONObject {
        val chart=requireNotNull(root(activity).findViewWithTag<ExtractionOverlayView>("product/extraction/chart"))
        val plot=requireNotNull(chart.findViewWithTag<View>("chart-plot"))
        val visibility=historyVisibility(plot)
        check(visibility.getBoolean("screenMappingVerified")) {"M5 Extraction plot screen mapping failed"}
        val rect=visibility.getJSONArray("visibleRectPx")
        val viewport=android.graphics.RectF(rect.getDouble(0).toFloat(),rect.getDouble(1).toFloat(),
            rect.getDouble(2).toFloat(),rect.getDouble(3).toFloat())
        val origin=IntArray(2);plot.getLocationOnScreen(origin)
        val charts=frame.target.getJSONArray("charts")
        val canvas=(0 until charts.length()).map {charts.getJSONObject(it)}
            .single {it.getString("class")=="ExtractionOverlayView"}.getJSONArray("canvasEvidence")
        val operations=(0 until canvas.length()).map {canvas.getJSONObject(it)}
        val drawing=operations.single {it.optString("operation")=="plot"}.getJSONArray("boundsPx")
        val bounds=android.graphics.RectF(drawing.getDouble(0).toFloat()+origin[0],drawing.getDouble(1).toFloat()+origin[1],
            drawing.getDouble(2).toFloat()+origin[0],drawing.getDouble(3).toFloat()+origin[1])
        val visible=android.graphics.RectF(bounds).apply {if(!intersect(viewport))setEmpty()}
        val inks=operations.filter {it.optString("operation")=="text" &&
            it.optString("role") in setOf("axis-unit","axis-tick","time-tick","time-unit")}.map {operation ->
            val raw=operation.getJSONArray("glyphBoundsPx")
            val ink=android.graphics.RectF(raw.getDouble(0).toFloat()+origin[0],raw.getDouble(1).toFloat()+origin[1],
                raw.getDouble(2).toFloat()+origin[0],raw.getDouble(3).toFloat()+origin[1])
            JSONObject().put("role",operation.getString("role")).put("text",operation.getString("text"))
                .put("glyphScreenBoundsPx",JSONArray(listOf(ink.left,ink.top,ink.right,ink.bottom)))
                .put("completeInVisiblePlotView",ink.left>=viewport.left && ink.top>=viewport.top &&
                    ink.right<=viewport.right && ink.bottom<=viewport.bottom)
        }
        val density=activity.resources.displayMetrics.density
        val evidence=JSONObject().put("frameSync",frame.proof).put("plotView",visibility)
            .put("canvasPlotBoundsScreenPx",JSONArray(listOf(bounds.left,bounds.top,bounds.right,bounds.bottom)))
            .put("visibleCanvasPlotBoundsScreenPx",JSONArray(listOf(visible.left,visible.top,visible.right,visible.bottom)))
            .put("actualPlotHeightDp",bounds.height()/density).put("visiblePlotHeightDp",visible.height()/density)
            .put("axisInk",JSONArray(inks)).put("actualSampleCount",chart.points.size)
        WindowProofStreamingWriter.writeStrict(evidence,File(folder,"extraction-plot-budget.json"))
        val normalChinese = activity.resources.configuration.fontScale == 1f &&
            activity.resources.configuration.locales[0].language == "zh"
        val minimumPlot = if (normalChinese) 260f else 96f
        check(bounds.height()/density>=minimumPlot && visible.height()/density>=minimumPlot &&
            (!normalChinese || bounds.width() >= (field(activity, "pageBody") as View).width * .70f)) {
            "M5 Extraction real plot misses height/width budget ($minimumPlot dp): $evidence" }
        check(inks.isNotEmpty() && inks.all {it.getBoolean("completeInVisiblePlotView")}) {
            "M5 Extraction axis glyph clipped: $evidence" }
        return evidence
    }
    private fun extractionChartHeaderReachability(activity: Activity, scope: Scope, folder: File,
        initial: NativeWindowFrameEvidence.CapturedFrame): JSONObject {
        val chart=requireNotNull(root(activity).findViewWithTag<ExtractionOverlayView>("product/extraction/chart"))
        val header=requireNotNull(chart.findViewWithTag<ScrollView>("product/extraction/chart-header"))
        val legend=field(chart,"legend") as View
        val explanation=field(chart,"explanation") as TextView
        val caption=field(chart,"referenceCaption") as TextView
        val targets=nodes(legend).filterIsInstance<Button>().filter {it.visibility==View.VISIBLE}.map {button ->
            val metric=(button.tag as String).removePrefix("chart-metric:").lowercase(java.util.Locale.ROOT)
            "legend-$metric" to (button as View)
        } + (if(explanation.visibility==View.VISIBLE) listOf("explanation" to (explanation as View)) else emptyList()) +
            (if(caption.visibility==View.VISIBLE && caption.text.isNotEmpty())
                listOf("reference-caption" to (caption as View)) else emptyList())
        check(targets.size in 3..6 && targets.map {it.first}.distinct().size==targets.size)
        val savedX=header.scrollX;val savedY=header.scrollY
        val owner=requireNotNull(field(activity,"service") as? MobileService)
        val support=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/extraction/support-scroll"))
        val start=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/start"))
        val stop=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/stop"))
        val density=activity.resources.displayMetrics.density
        fun fixedAction(): JSONObject {
            check(root(activity).findViewWithTag<Button>("product/extraction/start")===start &&
                root(activity).findViewWithTag<Button>("product/extraction/stop")===stop)
            val expected=StopActionPresentation.describe(owner.shotState,owner.snapshot.coffeeState,owner.running)
            check(stop.isEnabled==expected.enabled &&
                (stop.visibility==View.VISIBLE)==expected.visible &&
                (start.visibility==View.VISIBLE)==!expected.visible)
            val visible=if(expected.visible)stop else start
            check(whole(screenObservation(visible))) {"M5 Extraction visible fixed action clipped: ${visible.tag}"}
            return JSONObject().put("semanticId",visible.tag).put("rectPx",observation(visible).getJSONArray("rectPx"))
                .put("enabled",visible.isEnabled).put("text",visible.text.toString())
                .put("startVisibility",start.visibility).put("startEnabled",start.isEnabled).put("startText",start.text.toString())
                .put("stopVisibility",stop.visibility).put("stopEnabled",stop.isEnabled).put("stopText",stop.text.toString())
                .put("startIdentity",System.identityHashCode(start)).put("stopIdentity",System.identityHashCode(stop))
        }
        fun unchangedState(): JSONObject {
            check(field(activity,"service")===owner && field(activity,"chart")===chart &&
                root(activity).findViewWithTag<ScrollView>("product/extraction/support-scroll")===support)
            return JSONObject().put("serviceIdentity",System.identityHashCode(owner))
                .put("chartIdentity",System.identityHashCode(chart)).put("headerIdentity",System.identityHashCode(header))
                .put("supportScrollIdentity",System.identityHashCode(support))
                .put("supportScrollPx",JSONArray(listOf(support.scrollX,support.scrollY)))
                .put("shotState",owner.shotState.name).put("manualShotActive",owner.manualShotActive)
                .put("traceIdentity",owner.chartTraceIdentity ?: JSONObject.NULL)
                .put("curveId",owner.chartCurveId ?: JSONObject.NULL)
                .put("ownerPoints",pointRecords(owner.chartPoints))
                .put("chartTraceIdentity",chart.traceIdentity ?: JSONObject.NULL)
                .put("chartPoints",pointRecords(chart.points)).put("chartReference",pointRecords(chart.reference))
                .put("referenceId",field(activity,"referenceId") ?: JSONObject.NULL)
                .put("referenceCurveId",field(activity,"referenceCurveId") ?: JSONObject.NULL)
                .put("journalExport",scope.journal.exportJson())
                .put("journalResultFailed",app.journalResult.isFailure)
                .put("fixedAction",fixedAction())
        }
        fun targetRecord(key:String,view:View):JSONObject {
            val result=JSONObject().put("semanticKey",key).put("layout",screenObservation(view))
                .put("identity",System.identityHashCode(view))
            if(key.startsWith("legend-")) {
                check(view is Button && view.width/density>=48f && view.height/density>=48f) {
                    "M5 Extraction legend actual touch target <48dp: $key ${view.width}x${view.height} density=$density" }
                result.put("touchWidthPx",view.width).put("touchHeightPx",view.height).put("density",density)
                    .put("minimumTouchDp",48)
            }
            return result
        }
        val initialState=unchangedState()
        val initialTargets=JSONArray(targets.map {(key,view)->targetRecord(key,view)})
        val initialPlot=requireExtractionPlot(activity,folder,initial)
        val plotRect=initialPlot.getJSONArray("canvasPlotBoundsScreenPx").toString()
        val reached=JSONArray();var restored: NativeWindowFrameEvidence.CapturedFrame?=null
        try {
            targets.forEach { (key,view) ->
                main {view.requestRectangleOnScreen(Rect(0,0,view.width,view.height),true)}
                frames.committedFrame(root(activity))
                val targetFolder=File(folder,"states/chart-header-$key-reachable")
                val frame=capture(activity,targetFolder)
                main {
                    val target=targetRecord(key,view)
                    val layout=target.getJSONObject("layout")
                    check(whole(layout)) {"M5 Extraction chart header target not wholly reachable: $key $layout"}
                    check(view.parent!=null && nodes(header).any {it===view})
                    val current=unchangedState()
                    check(current.toString()==initialState.toString()) {"M5 Extraction header reach changed business state: $key"}
                    val plot=requireExtractionPlot(activity,targetFolder,frame)
                    check(plot.getJSONArray("canvasPlotBoundsScreenPx").toString()==plotRect)
                    reached.put(target.put("state",current).put("scrollPx",JSONArray(listOf(header.scrollX,header.scrollY)))
                        .put("frameSync",frame.proof))
                }
            }
        } finally {
            main {header.scrollTo(savedX,savedY)}
            frames.committedFrame(root(activity))
            restored=capture(activity,File(folder,"states/chart-header-restored"))
        }
        var restoredState: JSONObject?=null
        main {
            check(root(activity).findViewWithTag<ExtractionOverlayView>("product/extraction/chart")===chart &&
                chart.findViewWithTag<ScrollView>("product/extraction/chart-header")===header &&
                header.scrollX==savedX && header.scrollY==savedY &&
                targets.all {(_,view)->nodes(header).any {it===view}})
            restoredState=unchangedState()
            check(restoredState.toString()==initialState.toString()) {"M5 Extraction header restore changed business state"}
            val plot=requireExtractionPlot(activity,File(folder,"states/chart-header-restored"),requireNotNull(restored))
            check(plot.getJSONArray("canvasPlotBoundsScreenPx").toString()==plotRect)
        }
        val relocatedOverview = if(explanation.visibility!=View.VISIBLE)
            extractionOverviewReachability(activity,folder,chart,listOf(explanation.text.toString())) {
                unchangedState().also {check(it.toString()==initialState.toString())}
            } else null
        return JSONObject().put("targetKeys",JSONArray(targets.map {it.first})).put("initialTargets",initialTargets)
            .put("explanationLocation",if(relocatedOverview==null)"header" else "overview")
            .put("explanationVisibility",explanation.visibility).put("explanationText",explanation.text.toString())
            .put("overview",relocatedOverview ?: JSONObject.NULL)
            .put("reached",reached).put("initialState",initialState).put("restoredState",requireNotNull(restoredState))
            .put("initialScrollPx",JSONArray(listOf(savedX,savedY)))
            .put("restoredScrollPx",JSONArray(listOf(header.scrollX,header.scrollY)))
            .put("exactScrollRestored",true).put("completed",true).also {
                WindowProofStreamingWriter.writeStrict(it,File(folder,"chart-header-reachability.json"))
            }
    }
    private fun action(activity: Activity, label: Int): TextView=nodes(root(activity)).filterIsInstance<TextView>()
        .single { it.isClickable && it.text.toString()==activity.getString(label) }
    private fun list(activity: Activity)=field(activity,"historyList") as ListView
    private fun selectHistory(activity: Activity, id: String, requireNonemptySamples: Boolean=true) {
        var index=-1
        main { val actual=list(activity); index=(0 until actual.count).single { (actual.getItemAtPosition(it) as ShotHistory.Entry).id==id }
            actual.setSelection(index) }
        await("selected real history row visible") { list(activity).firstVisiblePosition<=index && list(activity).lastVisiblePosition>=index }
        main { val actual=list(activity); check(actual.performItemClick(actual.getChildAt(index-actual.firstVisiblePosition),index,actual.adapter.getItemId(index))) }
        if(requireNonemptySamples) chartReady(activity)
    }
    private fun assertInitialHistoryPreview(activity: Activity, journalSource: Boolean) {
        await("fresh two-pane history previews the current source's newest row") {
            val list = list(activity)
            val first = list.getItemAtPosition(0) as? ShotHistory.Entry
            val selection = (field(activity, "selectedIds") as Map<*, *>)[journalSource]
            val collection = field(activity, "collection") as TaskCollectionLayout
            val detail = field(activity, "detailContent") as View
            first != null && list.firstVisiblePosition == 0 && list.getChildAt(0)?.isActivated == true &&
                selection == first.id && detail.tag == "history-selection-${first.id}" &&
                collection.browserBody.isShown && collection.detailBody.isShown && !collection.detailRequested
        }
    }

    private data class Anchor(val position: Int,val top: Int,val id: String)
    private fun anchor(activity: Activity): Anchor {
        val actual=list(activity); return Anchor(actual.firstVisiblePosition,actual.getChildAt(0).top,
            (actual.getItemAtPosition(actual.firstVisiblePosition) as ShotHistory.Entry).id)
    }
    private fun savedHistoryBusiness(initial: Activity, scope: Scope, folder: File) {
        var activity=initial; val cases=JSONArray()
        for(journalSource in listOf(false,true)) {
            if(journalSource) {
                main { check(action(activity,R.string.journal_tab).performClick()) }
                await("journal actual list populated") { field(activity,"showJournal")==true && list(activity).count==40 }
                assertInitialHistoryPreview(activity, journalSource = true)
            }
            main { val view=list(activity); check(view.canScrollVertically(1)); view.setSelectionFromTop(12,-HoyiUi.dp(activity,8)) }
            await("nonzero actual continuous list viewport") { list(activity).firstVisiblePosition>0 && list(activity).childCount>0 && !list(activity).isLayoutRequested }
            lateinit var before: Anchor
            main { before=anchor(activity) }
            main { val actual=list(activity); val position=actual.firstVisiblePosition
                check(actual.performItemClick(actual.getChildAt(0),position,actual.adapter.getItemId(position))) }
            chartReady(activity)
            capture(activity,File(folder,"states/${if(journalSource) "journal" else "local"}-nonzero-selected"))
            activity=recreate(activity)
            await("same source, selection and nonzero viewport restored") {
                field(activity,"showJournal")==journalSource && list(activity).childCount>0 && !list(activity).isLayoutRequested && anchor(activity)==before &&
                    (field(activity,"selectedIds") as Map<*,*>)[journalSource]==before.id
            }
            chartReady(activity)
            capture(activity,File(folder,"states/${if(journalSource) "journal" else "local"}-recreated"))
            cases.put(JSONObject().put("source",if(journalSource) "journal" else "local").put("anchor",before.toString())
                .put("selectedId",before.id).put("recreateRestored",true).put("nonzeroViewport",true))
        }
        File(folder,"history-business.json").writeText(JSONObject().put("cases",cases).put("completed",true)
            .put("scopeHistoryCount",scope.history.entries.size).put("ioExportsImports","PENDING_NOT_INVOKED_no_legacy_or_SAF_scope").toString(2))
    }
    private fun comparisonBusiness(initial: Activity, scope: Scope, folder: File) {
        var activity=initial; val original=scope.journal.exportJson(); val cases=JSONArray()
        val first=scope.firstId; val second=scope.secondId
        for(metric in TwoCupComparisonPageChecks.metrics) {
            revealComparisonSection(activity,metric)
            capture(activity,File(folder,"states/metric-${metric.name.lowercase()}"))
            main {
                val chart=TwoCupComparisonPageChecks.chart(root(activity),metric)
                check(chart.isShown && chart.metric==metric && historyVisibility(chart).getBoolean("complete"))
                val series=requireNotNull(chart.focusedSeries)
                val missingA=metric==ChartMetric.YIELD
                check(series.metric==metric && series.current.isEmpty()==missingA && series.reference.isNotEmpty())
                val paths=(0 until chart.visualEvidence.length()).map(chart.visualEvidence::getJSONObject)
                    .filter { it.optString("operation")=="path" }
                val cups=paths.map { if(it.getBoolean("reference")) "B" else "A" }.distinct().sorted()
                val expectedCups=if(missingA) listOf("B") else listOf("A","B")
                check(paths.all { it.getString("metric")==metric.name } && cups==expectedCups)
                if(missingA) {
                    val notice=root(activity).findViewWithTag<TextView>("comparison-chart-notice-YIELD")
                    check(whole(screenObservation(notice)) && notice.text.toString()==activity.getString(R.string.task_comparison_no_yield,"A"))
                }
                cases.put(JSONObject().put("metric",metric.name).put("canvasCupPaths",JSONArray(cups)))
            }
        }
        main {
            root(activity).findViewWithTag<ScrollView>("comparison-scroll").scrollTo(0,0)
            check(root(activity).findViewWithTag<View>("comparison-swap").performClick())
        }
        await("swap actual identities") { field(activity,"firstId")==second && field(activity,"secondId")==first }
        revealComparisonSection(activity,ChartMetric.TEMPERATURE)
        val scrollY=historyMainValue { root(activity).findViewWithTag<ScrollView>("comparison-scroll").scrollY }
        check(scrollY>0) { "Temperature fixture did not move the chart viewport" }
        activity=recreate(activity); chartReady(activity)
        await("comparison restores the actual chart viewport") {
            root(activity).findViewWithTag<ScrollView>("comparison-scroll").scrollY==scrollY
        }
        main {
            check(field(activity,"firstId")==second && field(activity,"secondId")==first)
            check(TwoCupComparisonPageChecks.metrics.all { metric ->
                val chart=TwoCupComparisonPageChecks.chart(root(activity),metric)
                chart.firstPoints==scope.expectedSamples(second) && chart.secondPoints==scope.expectedSamples(first)
            })
        }
        capture(activity,File(folder,"states/swapped-recreated"))
        // Select the real placeholder; do not reflectively overwrite either identity.
        main {
            root(activity).findViewWithTag<ScrollView>("comparison-scroll").scrollTo(0,0)
            root(activity).findViewWithTag<Spinner>("comparison-first").setSelection(0)
        }
        await("placeholder clears cup and all plots") {
            field(activity,"firstId")==null && root(activity).findViewWithTag<View>("comparison-chart-message").isShown &&
                TwoCupComparisonPageChecks.metrics.none { TwoCupComparisonPageChecks.section(root(activity),it).isShown }
        }
        capture(activity,File(folder,"states/placeholder-clears"))
        check(scope.journal.exportJson()==original)
        File(folder,"comparison-business.json").writeText(JSONObject().put("cases",cases).put("swapRecreateIdsAndCharts",true)
            .put("recreatedScrollY",scrollY)
            .put("placeholderClearsIdentityAndProjection",true).put("journalUnchanged",true).put("completed",true).toString(2))
    }
    private fun <T> historyMainValue(block:()->T):T {
        var value:Any?=null
        main {value=block()}
        @Suppress("UNCHECKED_CAST") return value as T
    }
    private fun standaloneHeaderSnapshot(activity: Activity): JSONObject {
        val chart=requireNotNull(root(activity).findViewWithTag<ShotChartView>("product/history/chart"))
        val header=requireNotNull(chart.findViewWithTag<ScrollView>("product/extraction/chart-header"))
        val headerVisibility=historyVisibility(header)
        val viewport=headerVisibility.getJSONArray("visibleRectPx")
        val texts=visibleTextViews(header).filter {it.text.isNotEmpty()}
        return JSONObject().put("headerIdentity",System.identityHashCode(header)).put("viewport",viewport)
            .put("headerVisibility",headerVisibility).put("scrollPx",JSONArray(listOf(header.scrollX,header.scrollY)))
            .put("texts",JSONArray(texts.map { text ->
                val layout=requireNotNull(text.layout);val location=IntArray(2);text.getLocationOnScreen(location)
                val visibility=historyVisibility(text);val clip=visibility.getJSONArray("visibleRectPx")
                JSONObject().put("identity",System.identityHashCode(text)).put("semanticId",text.tag ?: JSONObject.NULL)
                    .put("text",text.text.toString()).put("lineCount",layout.lineCount).put("visibility",visibility)
                    .put("lineCoordinateSource","TextView.getLineBounds + native_Layout_horizontal_advance + actual_ancestor_clip")
                    .put("rows",JSONArray((0 until layout.lineCount).map { line ->
                        val left=location[0]+text.compoundPaddingLeft+layout.getLineLeft(line)-text.scrollX
                        val right=location[0]+text.compoundPaddingLeft+layout.getLineRight(line)-text.scrollX
                        val native=Rect();text.getLineBounds(line,native)
                        val top=location[1]+native.top-text.scrollY
                        val bottom=location[1]+native.bottom-text.scrollY
                        JSONObject().put("line",line).put("start",layout.getLineStart(line)).put("end",layout.getLineEnd(line))
                            .put("ellipsisCount",layout.getEllipsisCount(line)).put("rectPx",JSONArray(listOf(left,top,right,bottom)))
                            .put("complete",visibility.getBoolean("screenMappingVerified") && layout.getEllipsisCount(line)==0 &&
                                left>=maxOf(viewport.getInt(0),clip.getInt(0)) && right<=minOf(viewport.getInt(2),clip.getInt(2)) &&
                                top>=maxOf(viewport.getInt(1),clip.getInt(1)) && bottom<=minOf(viewport.getInt(3),clip.getInt(3)))
                    }))
            })).put("controls",JSONArray(liveMetrics.map { metric ->
                val button=requireNotNull(chart.findViewWithTag<Button>("chart-metric:$metric"))
                JSONObject().put("identity",System.identityHashCode(button)).put("semanticId",button.tag)
                    .put("contentDescription",button.contentDescription.toString())
                    .put("widthDp",button.width/activity.resources.displayMetrics.density)
                    .put("heightDp",button.height/activity.resources.displayMetrics.density).put("visibility",historyVisibility(button))
                    .put("layout",screenObservation(button))
            }))
    }
    private fun standaloneHeaderReachability(activity: Activity, scope:Scope, folder:File, coordinateTap:Boolean = false) {
        val chart=requireNotNull(root(activity).findViewWithTag<ShotChartView>("product/history/chart"))
        val overlay=chart.getChildAt(0) as ExtractionOverlayView
        val header=requireNotNull(chart.findViewWithTag<ScrollView>("product/extraction/chart-header"))
        val outer=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/history/detail-scroll"))
        val outerX=outer.scrollX;val outerY=outer.scrollY
        val savedX=header.scrollX;val savedY=header.scrollY;val focus=activity.currentFocus
        fun state()=JSONObject().put("shotId",activity.intent.getStringExtra("shotId"))
            .put("points",pointRecords(chart.points)).put("reference",pointRecords(overlay.reference))
            .put("selected",field(overlay,"selected") ?: JSONObject.NULL).put("trace",overlay.traceIdentity)
            .put("journal",scope.journal.exportJson()).put("focusIdentity",activity.currentFocus?.let {System.identityHashCode(it)} ?: JSONObject.NULL)
        val initial=capture(activity,File(folder,"states/detail-header-initial")).target.getJSONObject("standaloneHeader")
        val before=historyMainValue {state()};val pages=JSONArray();var failure:Throwable?=null
        fun page() {
            val relative="states/detail-header-${pages.length()}"
            val frame=capture(activity,File(folder,relative))
            main {check(state().toString()==before.toString() && activity.currentFocus===focus)}
            pages.put(JSONObject().put("snapshot",frame.target.getJSONObject("standaloneHeader"))
                .put("proof","$relative/window-frame-sync.json"))
        }
        try {
            main {header.requestRectangleOnScreen(Rect(0,0,header.width,header.height),true)}
            frames.committedFrame(root(activity))
            var y=0
            while(true) {
                main {header.scrollTo(savedX,y)};frames.committedFrame(root(activity))
                page()
                val maximum=(header.getChildAt(0).height-header.height+header.paddingTop+header.paddingBottom).coerceAtLeast(0)
                if(y>=maximum)break
                y=minOf(maximum,y+maxOf(1,header.height/2))
            }
            // Exact native reveals cover atomic controls/lines that straddle the sweep steps.
            liveMetrics.forEachIndexed { index,metric ->
                val covered=(0 until pages.length()).any { pages.getJSONObject(it).getJSONObject("snapshot")
                    .getJSONArray("controls").getJSONObject(index).getJSONObject("layout").getBoolean("complete") }
                if(!covered) {
                    val button=requireNotNull(chart.findViewWithTag<Button>("chart-metric:$metric"))
                    main {button.requestRectangleOnScreen(Rect(0,0,button.width,button.height),true)}
                    frames.committedFrame(root(activity));page()
                }
            }
            val originalTexts=visibleTextViews(header).filter {it.text.isNotEmpty()}
            originalTexts.forEachIndexed { index,text ->
                val count=initial.getJSONArray("texts").getJSONObject(index).getInt("lineCount")
                for(line in 0 until count) {
                    val covered=(0 until pages.length()).any { pages.getJSONObject(it).getJSONObject("snapshot")
                        .getJSONArray("texts").getJSONObject(index).getJSONArray("rows").getJSONObject(line).getBoolean("complete") }
                    if(!covered) {
                        main {val bounds=Rect();text.getLineBounds(line,bounds)
                            text.requestRectangleOnScreen(Rect(0,bounds.top,text.width,bounds.bottom),true)}
                        frames.committedFrame(root(activity));page()
                    }
                }
            }
        } catch(error:Throwable) {failure=error;throw error}
        finally {
            try {main {header.scrollTo(savedX,savedY);outer.scrollTo(outerX,outerY)};frames.committedFrame(root(activity))
                main {check(header.scrollX==savedX && header.scrollY==savedY && outer.scrollX==outerX && outer.scrollY==outerY && activity.currentFocus===focus)
                    check(state().toString()==before.toString())}}
            catch(restore:Throwable) {if(failure!=null)failure.addSuppressed(restore) else throw restore}
        }
        val restored=capture(activity,File(folder,"states/detail-header-restored"))
        val texts=initial.getJSONArray("texts")
        for(index in 0 until texts.length()) {
            val original=texts.getJSONObject(index);val covered=mutableSetOf<Int>()
            for(page in 0 until pages.length()) {
                val current=pages.getJSONObject(page).getJSONObject("snapshot").getJSONArray("texts").getJSONObject(index)
                check(current.getInt("identity")==original.getInt("identity") && current.getString("text")==original.getString("text") &&
                    current.getInt("lineCount")==original.getInt("lineCount"))
                val rows=current.getJSONArray("rows")
                for(row in 0 until rows.length())if(rows.getJSONObject(row).getBoolean("complete"))covered.add(row)
            }
            check(covered==(0 until original.getInt("lineCount")).toSet()) {"M5 Detail original header text not fully reachable: $original"}
        }
        for(index in 0 until initial.getJSONArray("controls").length()) {
            check((0 until pages.length()).any { page ->
                val control=pages.getJSONObject(page).getJSONObject("snapshot").getJSONArray("controls").getJSONObject(index)
                control.getDouble("widthDp")>=48 && control.getDouble("heightDp")>=48 && control.getJSONObject("layout").getBoolean("complete")
            }) {"M5 Detail original 48dp metric control not fully reachable"}
        }
        val metricRanges=JSONArray()
        val originalSelection=historyMainValue {field(overlay,"selected")}
        try {
            for(metric in liveMetrics) {
                val button=requireNotNull(chart.findViewWithTag<Button>("chart-metric:$metric"))
                val expected=button.contentDescription.toString().substringAfter("; ").substringBefore(";")
                main {button.requestRectangleOnScreen(Rect(0,0,button.width,button.height),true)}
                frames.committedFrame(root(activity))
                val input=JSONObject().put("method","performClick")
                val inject=coordinateTap && metric==liveMetrics.first()
                val immutableBefore=historyMainValue {state().apply {remove("selected");remove("focusIdentity")}.toString()}
                if(inject) {
                    val beforeRelative="states/detail-coordinate-pressure-before"
                    val native=capture(activity,File(folder,beforeRelative))
                    val controls=native.target.getJSONObject("standaloneHeader").getJSONArray("controls")
                    val hit=(0 until controls.length()).map {controls.getJSONObject(it)}.single {it.getString("semanticId")==button.tag}
                    check(hit.getDouble("widthDp")>=48 && hit.getDouble("heightDp")>=48 && hit.getJSONObject("visibility").getBoolean("complete"))
                    val rect=hit.getJSONObject("visibility").getJSONArray("rectPx")
                    val x=(rect.getDouble(0)+rect.getDouble(2)).toFloat()/2
                    val y=(rect.getDouble(1)+rect.getDouble(3)).toFloat()/2
                    main {check(button.isEnabled && button.isShown && button.display.displayId==android.view.Display.DEFAULT_DISPLAY)
                        check(historyVisibility(button).getJSONArray("rectPx").toString()==rect.toString())}
                    val downTime=SystemClock.uptimeMillis()
                    fun event(action:Int):Boolean {
                        val event=android.view.MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,x,y,0)
                        event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                        return try {test.uiAutomation.injectInputEvent(event,true)} finally {event.recycle()}
                    }
                    input.put("method","coordinate").put("metric",metric.name).put("preTapProof","$beforeRelative/window-frame-sync.json")
                        .put("rectPx",rect).put("xPx",x).put("yPx",y).put("downTimeUptimeMs",downTime)
                        .put("source",android.view.InputDevice.SOURCE_TOUCHSCREEN)
                    val downAccepted=event(android.view.MotionEvent.ACTION_DOWN)
                    val upAccepted=event(android.view.MotionEvent.ACTION_UP)
                    input.put("downAccepted",downAccepted).put("upAccepted",upAccepted)
                    check(downAccepted && upAccepted)
                } else main {check(button.performClick())}
                var dialog:AlertDialog?=null
                await("actual metric range dialog") {dialog=focusedJournalDialog(activity);dialog!=null}
                val actual=requireNotNull(dialog);val window=requireNotNull(actual.window);val decor=window.decorView
                try {
                    val range=requireNotNull(decor.findViewWithTag<TextView>("chart-range:$metric"))
                    if(inject) check(requireNotNull(decor.findViewWithTag<TextView>("app-dialog-title")).text.toString()==activity.getString(R.string.task_chart_pressure))
                    main {range.requestRectangleOnScreen(Rect(0,0,range.width,range.height),true)}
                    frames.committedFrame(decor)
                    val relative="states/detail-range-${metric.name.lowercase()}"
                    val phase=File(folder,relative).apply {check(isDirectory || mkdirs())}
                    val frame=frames.screenshotMeasuredWindowBufferTranslation(window,decor,File(phase,"window.png")) {
                        JSONObject().put("metric",metric.name).put("range",screenObservation(range)).put("rangeText",range.text.toString())
                            .put("input",JSONObject(input.toString())).put("expectedRange",expected).put("explanation",requireNotNull(decor.findViewWithTag<TextView>("product/history/metric-explanation")).text.toString())
                    }
                    check(range.text.toString()==expected && whole(screenObservation(range)))
                    WindowProofStreamingWriter.writeStrict(frame.target,File(phase,"geometry.json"))
                    metricRanges.put(JSONObject().put("metric",metric.name).put("proof","$relative/window-frame-sync.json").put("target",frame.target).put("input",input))
                } finally {main {actual.dismiss()};frames.committedFrame(root(activity))}
                if(inject) main {
                    check(!actual.isShowing && field(overlay,"selected")==metric)
                    check(state().apply {remove("selected");remove("focusIdentity")}.toString()==immutableBefore)
                    input.put("dialogClosed",true).put("dataUnchangedAfterClose",true).put("selectionPreservedAfterClose",true)
                }
            }
        } finally {
            main {
                write(overlay,"selected",originalSelection)
                if(focus!=null) check(focus.requestFocus()) else activity.currentFocus?.clearFocus()
                for(name in listOf("updateSelection","updateDescription")) overlay.javaClass.getDeclaredMethod(name).apply {isAccessible=true}.invoke(overlay)
                header.scrollTo(savedX,savedY);outer.scrollTo(outerX,outerY)
                requireNotNull(chart.findViewWithTag<View>("chart-plot")).invalidate()
            }
            frames.committedFrame(root(activity))
        }
        File(folder,"standalone-metric-ranges.json").writeText(JSONObject().put("ranges",metricRanges).put("completed",true).toString(2))
        WindowProofStreamingWriter.writeStrict(JSONObject().put("schema","STANDALONE_NATIVE_HEADER_REACH_V1")
            .put("initial",initial).put("pages",pages).put("restored",restored.target.getJSONObject("standaloneHeader"))
            .put("beforeState",before).put("afterState",historyMainValue {state()})
            .put("restoredProof","states/detail-header-restored/window-frame-sync.json").put("completed",true),File(folder,"standalone-header-reachability.json"))
    }
    private fun detailReachability(activity: Activity, scope:Scope, folder: File, coordinateTap:Boolean = false) {
        standaloneHeaderReachability(activity,scope,folder,coordinateTap)
        val scroll=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/history/detail-scroll"))
        val savedX=scroll.scrollX;val savedY=scroll.scrollY
        val id=activity.intent.getStringExtra("shotId");val journal=scope.journal.exportJson()
        val record=requireNotNull(scope.journal.find(requireNotNull(id)))
        val n=record.notes
        val fields=listOf(R.string.journal_bean to n.beanName,
            R.string.journal_dose to n.doseMg?.let { activity.getString(R.string.journal_grams,BeanQuantity.formatGrams(it)) },
            R.string.journal_grind to n.grind,R.string.journal_expectation to n.curveExpectation,
            R.string.journal_taste to n.taste,R.string.journal_next to n.nextAdjustment)
        val records=JSONArray();var dialog:AlertDialog?=null
        val controls=JSONArray()
        try {
            main {
                requireHistoryShotActionGroup(activity, root(activity))
                val action = requireNotNull(root(activity).findViewWithTag<Button>("product/history/review"))
                check(action.text.toString() == activity.getString(R.string.history_preview_edit_review))
            }
            check(root(activity).findViewWithTag<Button>("product/history/details") != null)
            val actionButtons=listOf("review","details","compare","ai-review").map { action ->
                val tag="product/history/$action"
                tag to requireNotNull(root(activity).findViewWithTag<Button>(tag))
            }
            for((index,pair) in actionButtons.withIndex()) {
                val (tag,button)=pair
                main {button.requestRectangleOnScreen(Rect(0,0,button.width,button.height),true)}
                frames.committedFrame(root(activity))
                val relative="states/detail-action-$index-reachable"
                val phase=File(folder,relative).apply {check(isDirectory || mkdirs())}
                val captured=frames.screenshot(activity,root(activity),File(phase,"window.png")) {
                    captureTarget(activity).put("action",screenObservation(button))
                        .put("actionWidthDp",button.width/activity.resources.displayMetrics.density)
                        .put("actionHeightDp",button.height/activity.resources.displayMetrics.density)
                }
                WindowProofStreamingWriter.writeStrict(captured.target,File(phase,"geometry.json"))
                main {check(historyVisibility(button).getBoolean("complete") && whole(screenObservation(button)))
                    check(button.width>=HoyiUi.dp(activity,48) && button.height>=HoyiUi.dp(activity,48))
                    controls.put(JSONObject().put("tag",tag).put("layout",captured.target.getJSONObject("action"))
                        .put("proof","$relative/window-frame-sync.json"))}
            }
            val details=requireNotNull(root(activity).findViewWithTag<Button>("product/history/details"))
            main {details.requestRectangleOnScreen(Rect(0,0,details.width,details.height),true)}
            frames.committedFrame(root(activity));main {check(details.performClick())}
            await("actual history details dialog focused") {dialog=focusedJournalDialog(activity);dialog!=null}
            val window=requireNotNull(requireNotNull(dialog).window);val decor=window.decorView
            val targets=fields.map { (label,value) ->
                val expected=activity.getString(R.string.journal_field_value,activity.getString(label),
                    value?.takeIf {it.isNotEmpty()} ?: activity.getString(R.string.journal_optional))
                nodes(decor).filterIsInstance<TextView>().single {it.text.toString()==expected}
            }
            check(targets.size==6)
            targets.forEachIndexed {index,view ->
                main {view.requestRectangleOnScreen(Rect(0,0,view.width,view.height),true)}
                frames.committedFrame(decor)
                val phase=File(folder,"states/detail-note-$index-reachable").apply {check(isDirectory || mkdirs())}
                val captured=frames.screenshotMeasuredWindowBufferTranslation(window,decor,File(phase,"window.png")) {
                    JSONObject().put("ownerActivityIdentity",System.identityHashCode(activity))
                        .put("nodes",JSONArray(nodes(decor).filterIsInstance<TextView>().map(::screenObservation)))
                        .put("note",screenObservation(view)).put("journal",scope.journal.exportJson())
                }
                WindowProofStreamingWriter.writeStrict(captured.target,File(phase,"geometry.json"))
                main {check(whole(screenObservation(view)))
                    records.put(JSONObject().put("target",fields[index].first).put("visibility",historyVisibility(view))
                        .put("layout",screenObservation(view)).put("proof","states/detail-note-$index-reachable/window-frame-sync.json"))}
            }
        } finally {
            main {dialog?.dismiss();scroll.scrollTo(savedX,savedY)};frames.committedFrame(root(activity))
            main {check(scroll.scrollX==savedX && scroll.scrollY==savedY);check(activity.intent.getStringExtra("shotId")==id)}
        }
        capture(activity,File(folder,"states/detail-notes-restored"))
        check(scope.journal.exportJson()==journal)
        File(folder,"detail-business.json").writeText(JSONObject().put("targets",records).put("savedNotesReachable",true)
            .put("initialScrollPx",JSONArray(listOf(savedX,savedY))).put("restoredScrollPx",JSONArray(listOf(scroll.scrollX,scroll.scrollY)))
            .put("shotId",id).put("exactScrollRestored",true).put("shotIdUnchanged",true).put("journalUnchanged",true)
            .put("actionsReachable",controls).put("notesSource","actual_BrewJournal_Notes_in_actual_details_dialog")
            .put("noEditOrSaveInvoked",true).put("completed",true).toString(2))
    }
    private fun extractionReachability(activity: Activity, folder: File) {
        val report=extractionToolsReachability(activity,folder,"RUNNING",listOf("reference-choice","overview"))
        WindowProofStreamingWriter.writeStrict(report,File(folder,"extraction-reachability.json"))
    }
    private fun extractionSpecialSupportReachability(activity: Activity, scope: Scope, folder: File, case: String): JSONObject {
        val expected=when(case) {
            "UNKNOWN_live"->listOf("choose-beans","reference-choice","overview","prepare","cancel-prepare")
            "manual"->listOf("reference-choice","overview","prepare","cancel-prepare")
            "no_service_ready"->listOf("connect-devices","choose-beans","reference-choice","overview","prepare","cancel-prepare")
            else->listOf("reference-choice","overview")
        }
        val journal=scope.journal.exportJson()
        return extractionToolsReachability(activity,folder,case,expected).also {
            check(scope.journal.exportJson()==journal)
            WindowProofStreamingWriter.writeStrict(it,File(folder,"extraction-support-reachability.json"))
        }
    }
    private fun extractionToolsReachability(activity: Activity, folder: File, case: String, expected: List<String>): JSONObject {
        val owner=requireNotNull(field(activity,"service") as? MobileService)
        val chart=field(activity,"chart") as ExtractionOverlayView
        val sourceBody= requireNotNull((field(activity,"chooseCurve") as Button).parent?.parent as? View)
        val sourceScroll=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/extraction/support-scroll"))
        val chartHeader=requireNotNull(chart.findViewWithTag<ScrollView>("product/extraction/chart-header"))
        val plot=requireNotNull(chart.findViewWithTag<View>("chart-plot"))
        val sources=linkedMapOf("choose-curve" to field(activity,"chooseCurve") as Button,
            "connect-devices" to field(activity,"connectDevices") as Button,"choose-beans" to field(activity,"chooseBeans") as Button,
            "reference-choice" to field(activity,"referenceChoice") as Button,"overview" to field(activity,"detailsButton") as Button,
            "prepare" to field(activity,"prepare") as Button,"cancel-prepare" to field(activity,"cancelPrepare") as Button)
        fun semanticVisible(view:View):Boolean {
            var current:View?=view
            while(current!=null) {
                if(current.visibility!=View.VISIBLE)return false
                if(current===sourceBody)return true
                current=current.parent as? View
            }
            return false
        }
        val start=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/start"))
        val stop=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/stop"))
        val action=if(stop.isShown)stop else start
        val clock=requireNotNull(root(activity).findViewWithTag<TextView>("product/extraction/clock"))
        val scrollSaved=JSONArray(listOf(sourceScroll.scrollX,sourceScroll.scrollY))
        fun state():JSONObject {
            check(field(activity,"service")===owner && field(activity,"chart")===chart)
            val stopPolicy=StopActionPresentation.describe(owner.shotState,owner.snapshot.coffeeState,owner.running)
            check(stop.isEnabled==stopPolicy.enabled && (stop.visibility==View.VISIBLE)==stopPolicy.visible &&
                (start.visibility==View.VISIBLE)==!stopPolicy.visible && whole(screenObservation(action)))
            if(case=="RUNNING")check(stop.isShown && stop.isEnabled)
            check(clock !in nodes(sourceScroll) && whole(screenObservation(clock)))
            check(chart.traceIdentity==owner.chartTraceIdentity && chart.findViewWithTag<ScrollView>("product/extraction/chart-header")===chartHeader)
            return JSONObject().put("serviceIdentity",System.identityHashCode(owner)).put("shotState",owner.shotState.name)
                .put("manualShotActive",owner.manualShotActive).put("traceIdentity",owner.chartTraceIdentity ?: JSONObject.NULL)
                .put("curveId",owner.chartCurveId ?: JSONObject.NULL).put("ownerPoints",pointRecords(owner.chartPoints))
                .put("pendingStartId",owner.mockExtractionPendingStartId ?: JSONObject.NULL)
                .put("pendingStopId",owner.mockExtractionPendingStopId ?: JSONObject.NULL)
                .put("chartPoints",pointRecords(chart.points)).put("chartReference",pointRecords(chart.reference))
                .put("referenceId",field(activity,"referenceId") ?: JSONObject.NULL)
                .put("referenceCurveId",field(activity,"referenceCurveId") ?: JSONObject.NULL)
                .put("journalExport",app.journalResult.getOrNull()?.exportJson() ?: JSONObject.NULL)
                .put("journalResultFailed",app.journalResult.isFailure)
                .put("fixedAction",screenObservation(action).put("enabled",action.isEnabled).put("text",action.text.toString())
                    .put("startVisibility",start.visibility).put("startEnabled",start.isEnabled)
                    .put("stopVisibility",stop.visibility).put("stopEnabled",stop.isEnabled))
                .put("headerIdentity",System.identityHashCode(chartHeader)).put("headerScrollPx",JSONArray(listOf(chartHeader.scrollX,chartHeader.scrollY)))
                .put("plotRectPx",observation(plot).getJSONArray("rectPx")).put("chartTraceIdentity",chart.traceIdentity ?: JSONObject.NULL)
                .put("preparationToolsVisibility",(field(activity,"preparationTools") as View).visibility)
                .put("preparationToolsSemanticVisible",semanticVisible(field(activity,"preparationTools") as View))
                .put("clock",screenObservation(clock)).put("clockLocation","header_outside_support_scroll")
                .put("sourceTools",JSONArray(sources.map {(key,view)->JSONObject().put("semanticKey",key)
                    .put("identity",System.identityHashCode(view)).put("semanticVisible",semanticVisible(view))
                    .put("enabled",view.isEnabled).put("text",view.text.toString())}))
        }
        lateinit var baseline:JSONObject
        val summarySources=listOf("device-summary" to field(activity,"deviceSummary") as TextView,
            "preparation-summary" to field(activity,"preparationSummary") as TextView).filter {it.second.text.isNotBlank()}
        main {
            check(sourceScroll.visibility==View.GONE && sources.keys.filter {semanticVisible(sources.getValue(it))}==expected)
            check(sources.all {(key,view)-> key=="choose-curve" || view.isEnabled==(key!="prepare" && key!="cancel-prepare" &&
                !(case=="manual" && key=="reference-choice"))})
            baseline=state()
            check(clock.contentDescription==clock.text.toString()+" · "+activity.getString(R.string.extraction_mock_subtitle))
        }
        val report=JSONObject().put("schema","ACTUAL_CHART_TOOLS_DIALOG_V1").put("case",case)
            .put("targetKeys",JSONArray(expected)).put("initialState",baseline).put("initialScrollPx",scrollSaved)
            .put("sourceSummaries",JSONArray(summarySources.map {(key,view)->JSONObject().put("semanticKey",key)
                .put("sourceIdentity",System.identityHashCode(view)).put("text",view.text.toString())}))
            .put("sourceToolCount",sources.size).put("noMachineToolClicks",true)
        var tools:AlertDialog?=null;var overview:AlertDialog?=null;var failure:Throwable?=null
        fun unchanged() {check(state().toString()==baseline.toString()) {"Chart tools changed service/chart/journal/fixed actions"}}
        fun captureDialog(dialog:AlertDialog,phase:File, extra:(()->JSONObject)?=null):NativeWindowFrameEvidence.CapturedFrame {
            check(phase.isDirectory || phase.mkdirs())
            val window=requireNotNull(dialog.window);val decor=window.decorView
            val frame=frames.screenshotMeasuredWindowBufferTranslation(window,decor,File(phase,"window.png")) {
                unchanged()
                JSONObject().put("windowIdentity",System.identityHashCode(window)).put("decorIdentity",System.identityHashCode(decor))
                    .put("ownerActivityIdentity",System.identityHashCode(activity)).put("ownerState",state())
                    .put("nodes",JSONArray(nodes(decor).filter {it.tag is String || it is TextView}.map(::screenObservation)))
                    .apply { extra?.let { put("overview",it()) } }
            }
            WindowProofStreamingWriter.writeStrict(frame.target,File(phase,"geometry.json"))
            check(frame.proof.getBoolean("accepted") && frame.proof.getInt("protocolVersion")==2)
            return frame
        }
        try {
            main {check(requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/chart-tools")).performClick())}
            await("actual chart tools dialog focused") {tools=field(activity,"toolsDialog") as? AlertDialog
                tools?.isShowing==true && tools?.window?.decorView?.hasWindowFocus()==true && !requireNotNull(tools?.window).decorView.isLayoutRequested}
            val dialog=requireNotNull(tools);val decor=requireNotNull(dialog.window).decorView
            val menu=sources.mapValues {(key,_) -> requireNotNull(decor.findViewWithTag<Button>("product/extraction/tool/$key"))}
            main {
                check(menu.keys.filter {menu.getValue(it).isShown}==expected)
                sources.forEach {(key,source)->val copy=menu.getValue(key)
                    check(copy.text.toString()==source.text.toString() && copy.isEnabled==source.isEnabled && copy.isShown==semanticVisible(source))}
                report.put("menuStates",JSONArray(sources.map {(key,source)->val copy=menu.getValue(key)
                    JSONObject().put("semanticKey",key).put("sourceIdentity",System.identityHashCode(source))
                        .put("menuIdentity",System.identityHashCode(copy)).put("text",copy.text.toString())
                        .put("enabled",copy.isEnabled).put("shown",copy.isShown)}))
                unchanged()
            }
            val reached=arrayOfNulls<JSONObject>(expected.size)
            for((index,key) in expected.withIndex()) {
                if(reached[index]!=null)continue
                val view=menu.getValue(key)
                main {view.requestRectangleOnScreen(Rect(0,0,view.width,view.height),true)}
                frames.committedFrame(decor)
                val phase=File(folder,"states/extraction-tool-$key-reachable")
                val frame=captureDialog(dialog,phase)
                main {
                    for((candidateIndex,candidateKey) in expected.withIndex()) {
                        if(reached[candidateIndex]!=null)continue
                        val candidate=menu.getValue(candidateKey)
                        val observed=frame.target.getJSONArray("nodes").let { all->(0 until all.length()).map {all.getJSONObject(it)} }
                            .single {it.optString("semanticId")=="product/extraction/tool/$candidateKey"}
                        if(!whole(observed))continue
                        val density=activity.resources.displayMetrics.density
                        check(candidate.width>=48*density && candidate.height>=48*density)
                        reached[candidateIndex]=JSONObject().put("semanticKey",candidateKey).put("identity",System.identityHashCode(candidate))
                            .put("enabled",candidate.isEnabled).put("text",candidate.text.toString()).put("layout",observed)
                            .put("widthPx",candidate.width).put("heightPx",candidate.height).put("density",density)
                            .put("proof",phase.relativeTo(folder).path+"/window-frame-sync.json")
                    }
                    check(reached[index]!=null);unchanged()
                }
            }
            report.put("reached",JSONArray(reached.map {requireNotNull(it)}))
            report.put("overview",extractionOverviewReachability(activity,folder,chart,
                summarySources.map {it.second.text.toString()}) {unchanged();state()})
        } catch(error:Throwable) {failure=error;throw error}
        finally {
            try {main {overview?.dismiss();tools?.dismiss()};frames.committedFrame(root(activity));main {unchanged()}}
            catch(restore:Throwable) {if(failure!=null)failure.addSuppressed(restore) else throw restore}
        }
        val restored=capture(activity,File(folder,"states/extraction-tools-restored"))
        main {unchanged();check(sourceScroll.scrollX==scrollSaved.getInt(0) && sourceScroll.scrollY==scrollSaved.getInt(1))}
        return report.put("restoredState",state()).put("restoredScrollPx",JSONArray(listOf(sourceScroll.scrollX,sourceScroll.scrollY)))
            .put("restoredProof","states/extraction-tools-restored/window-frame-sync.json").put("restoredFrameSync",restored.proof)
            .put("exactScrollRestored",true).put("completed",true)
    }
    private val overviewProofCache=java.util.WeakHashMap<Activity,MutableMap<String,Pair<String,File>>>()
    private fun extractionOverviewReachability(activity:Activity,folder:File,chart:ExtractionOverlayView,
        summaryTexts:List<String>,ownerState:()->JSONObject):JSONObject {
        lateinit var baseline:String;lateinit var key:String
        main {
            baseline=ownerState().toString()
            val config=activity.resources.configuration
            key=baseline+"|"+System.identityHashCode(chart)+"|"+root(activity).width+"x"+root(activity).height+
                "|"+config.locales.toLanguageTags()+"|"+config.fontScale+"|"+config.densityDpi+"|"+config.orientation+
                "|"+config.screenWidthDp+"x"+config.screenHeightDp+"|"+root(activity).layoutDirection+"|"+HoyiUi.dark(activity)+"|"+
                chart.overviewExplanation()+"|"+summaryTexts.toString()
        }
        val proofPrefix="extraction-overview-"+MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        fun checkedState():JSONObject {
            check(Looper.myLooper()===Looper.getMainLooper())
            return ownerState().also {check(it.toString()==baseline) {"Read-only overview changed owner state"}}
        }
        overviewProofCache[activity]?.get(key)?.let {(text,source)->
            val cached=JSONObject(text)
            val pages=cached.getJSONArray("pages")
            for(index in 0 until pages.length()) {
                val relative=pages.getJSONObject(index).getString("proof").substringBeforeLast('/')
                val from=File(source,relative);val to=File(folder,relative)
                if(from.canonicalPath!=to.canonicalPath) {check(from.isDirectory);check(from.copyRecursively(to,overwrite=false))}
            }
            main {checkedState()}
            return cached.put("reusedExactOwnerAndChartState",true)
        }
        var tools:AlertDialog?=null;var overview:AlertDialog?=null;var failure:Throwable?=null
        var completed:JSONObject?=null
        fun captureOverviewDialog(dialog:AlertDialog,phase:File,extra:()->JSONObject):NativeWindowFrameEvidence.CapturedFrame {
            check(phase.isDirectory || phase.mkdirs())
            val window=requireNotNull(dialog.window);val decor=window.decorView
            val frame=frames.screenshotMeasuredWindowBufferTranslation(window,decor,File(phase,"window.png")) {
                JSONObject().put("windowIdentity",System.identityHashCode(window)).put("decorIdentity",System.identityHashCode(decor))
                    .put("ownerActivityIdentity",System.identityHashCode(activity)).put("ownerState",checkedState())
                    .put("nodes",JSONArray(nodes(decor).filter {it.tag is String || it is TextView}.map(::screenObservation)))
                    .put("overview",extra())
            }
            WindowProofStreamingWriter.writeStrict(frame.target,File(phase,"geometry.json"))
            check(frame.proof.getBoolean("accepted") && frame.proof.getInt("protocolVersion")==2)
            return frame
        }
        try {
            main {if((field(activity,"toolsDialog") as? AlertDialog)?.isShowing!=true)
                check(requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/chart-tools")).performClick())}
            await("actual overview tools entry focused") {tools=field(activity,"toolsDialog") as? AlertDialog
                tools?.isShowing==true && tools?.window?.decorView?.hasWindowFocus()==true &&
                    !requireNotNull(tools?.window).decorView.isLayoutRequested}
            val entry=requireNotNull(requireNotNull(tools?.window).decorView.findViewWithTag<Button>("product/extraction/tool/overview"))
            main {entry.requestRectangleOnScreen(Rect(0,0,entry.width,entry.height),true)}
            frames.committedFrame(requireNotNull(tools?.window).decorView)
            main {check(whole(screenObservation(entry)) && entry.isEnabled && entry.performClick())}
            await("real read-only overview focused") {overview=focusedJournalDialog(activity);overview!=null && overview!==tools}
            val details=requireNotNull(overview);val message=requireNotNull(details.findViewById<TextView>(android.R.id.message))
            val scroll=nodes(requireNotNull(details.window).decorView).filterIsInstance<ScrollView>().single {message in nodes(it)}
            val saved=scroll.scrollY;val text=message.text.toString();val lineCount=requireNotNull(message.layout).lineCount
            check(summaryTexts.all { it in text } && chart.overviewExplanation() in text)
            val covered=linkedSetOf<Int>();val pages=JSONArray()
            fun overviewState():JSONObject {
                check(message.text.toString()==text && message.layout.lineCount==lineCount)
                val viewport=historyVisibility(scroll).getJSONArray("visibleRectPx")
                val loc=IntArray(2);message.getLocationOnScreen(loc);val layout=message.layout
                val rows=JSONArray()
                for(line in 0 until lineCount) {
                    val left=loc[0]+message.compoundPaddingLeft+layout.getLineLeft(line)-message.scrollX
                    val right=loc[0]+message.compoundPaddingLeft+layout.getLineRight(line)-message.scrollX
                    val top=loc[1]+message.compoundPaddingTop+layout.getLineTop(line)-message.scrollY
                    val bottom=loc[1]+message.compoundPaddingTop+layout.getLineBottom(line)-message.scrollY
                    val complete=layout.getEllipsisCount(line)==0 && left>=viewport.getInt(0) && right<=viewport.getInt(2) &&
                        top>=viewport.getInt(1) && bottom<=viewport.getInt(3)
                    rows.put(JSONObject().put("line",line).put("complete",complete).put("rectPx",JSONArray(listOf(left,top,right,bottom)))
                        .put("start",layout.getLineStart(line)).put("end",layout.getLineEnd(line)).put("ellipsisCount",layout.getEllipsisCount(line)))
                }
                return JSONObject().put("text",text).put("chartExplanation",chart.overviewExplanation()).put("lineCount",lineCount).put("rows",rows)
                    .put("viewport",viewport).put("scrollY",scroll.scrollY)
            }
            var y=0
            while(true) {
                main {scroll.scrollTo(0,y)};frames.committedFrame(requireNotNull(details.window).decorView)
                val phase=File(folder,"states/$proofPrefix-lines-${pages.length()}")
                val frame=captureOverviewDialog(details,phase) { overviewState() }
                val observed=frame.target.getJSONObject("overview")
                val rows=observed.getJSONArray("rows")
                for(index in 0 until rows.length()) rows.getJSONObject(index).let { if(it.getBoolean("complete"))covered.add(it.getInt("line")) }
                pages.put(JSONObject(observed.toString()).put("proof",phase.relativeTo(folder).path+"/window-frame-sync.json"))
                main { checkedState() }
                val maximum=(scroll.getChildAt(0).height-scroll.height+scroll.paddingTop+scroll.paddingBottom).coerceAtLeast(0)
                if(y>=maximum)break
                y=minOf(maximum,y+maxOf(1,scroll.height/2))
            }
            check(covered.size==lineCount && covered== (0 until lineCount).toSet()) {"Overview text lines not fully reachable"}
            main {scroll.scrollTo(0,saved)};frames.committedFrame(requireNotNull(details.window).decorView)
            main {check(scroll.scrollY==saved);details.dismiss()};frames.committedFrame(root(activity))
            completed=JSONObject().put("text",text).put("lineCount",lineCount).put("pages",pages)
                .put("coveredLines",JSONArray(covered.sorted())).put("sourceSummariesPresent",true).put("scrollRestored",true)
                .put("chartExplanation",chart.overviewExplanation())

        } catch(error:Throwable) {failure=error;throw error}
        finally {
            try {main {overview?.dismiss();tools?.dismiss()};frames.committedFrame(root(activity));main {checkedState()}}
            catch(restore:Throwable) {if(failure!=null)failure.addSuppressed(restore) else throw restore}
        }
        val result=requireNotNull(completed)
        overviewProofCache.getOrPut(activity) { linkedMapOf() }[key]=result.toString() to folder
        return result
    }
    private fun extractionSpecialStates(folder: File, theme: String, source: String, profile: String): JSONObject {
        check(extractionScenarioShotIds.keys.toList()==extractionPendingSpecialCases &&
            extractionScenarioShotIds.values.toSet().size==extractionPendingSpecialCases.size &&
            extractionScenarioShotIds.values.all {it.matches(Regex("[A-Za-z0-9-]{1,64}"))}) {
            "M5 explicit scenario IDs must be unique legal ShotSamplesStore IDs"
        }
        val base=File(folder,"special-states").apply {check(isDirectory || mkdirs())}
        val idContractFolder=File(base,"id-contract")
        val idContractStore=ShotSamplesStore(idContractFolder)
        val idContractPoint=listOf(ShotPoint(0L,90,100,6,9300,null,null,true))
        val idContract=JSONObject()
        extractionScenarioShotIds.forEach { (case,id) ->
            idContractStore.save(id,idContractPoint)
            check(idContractStore.load(id)==idContractPoint) {"M5 actual ShotSamplesStore rejected declared ID: $case"}
            idContract.put(case,JSONObject().put("shotId",id).put("sha256",sha(File(idContractFolder,"samples-$id.tsv"))))
        }
        File(base,"id-contract.json").writeText(JSONObject().put("cases",idContract)
            .put("realShotSamplesStoreSaveAndLoad",true).toString(2))
        val cases=JSONArray()
        val summary=JSONObject().put("sourceSha",source).put("profile",profile).put("page","extraction")
            .put("caseStorageSchema","M5_EXTRACTION_CASE_REFS_V1").put("completed",false)
            .put("synthetic",true).put("hardwareMeasurement",false).put("realProductActivity",true)
            .put("visualAcceptance","ASTRA_PENDING")
            .put("expectedCases",JSONArray(extractionPendingSpecialCases))
            .put("scenarioShotIds",JSONObject(extractionScenarioShotIds)).put("cases",cases)
            .put("mainConfigurationCountContribution",0)
        fun persist() { WindowProofStreamingWriter.writeStrict(summary,File(base,"manifest.json")) }
        var primaryFailure: Throwable?=null
        try {
            extractionPendingSpecialCases.forEach { case ->
                val caseFolder=File(base,case).apply {check(isDirectory || mkdirs())}
                val scope=Scope(caseFolder,"extraction")
                val proof=JSONObject().put("case",case).put("sourceSha",source).put("profile",profile)
                    .put("declaredShotId",extractionScenarioShotIds.getValue(case))
                    .put("synthetic",true).put("hardwareMeasurement",false).put("realProductActivity",true)
                    .put("visualAcceptance","ASTRA_PENDING")
                var failure: Throwable?=null
                try {
                    scope.prepare();scope.install(theme=="dark")
                    val inputs=JSONArray()
                    val operationInputs=JSONArray()
                    val owner=if(case=="no_service_ready") scope.beginUnreadyService() else scope.beginScenarioService(case)
                    val requested=case in setOf("STARTING","STOP_REQUESTED","UNKNOWN_live","no_scale","stale_scale",
                        "historical_reference_toggle","missing_samples","water_reset","sample_gap","journal_unavailable")
                    val shotId=if(requested) scope.startScenarioShot(owner,case) else null
                    if(requested) operationInputs.put(JSONObject().put("ordinal",operationInputs.length()+1)
                        .put("kind","start_requested").put("requestId",requireNotNull(owner.mockExtractionPendingStartId))
                        .put("synthetic",true))
                    if(requested && case!="STARTING") {
                        val request=requireNotNull(owner.mockExtractionPendingStartId)
                        scope.completeScenarioStart(owner)
                        operationInputs.put(JSONObject().put("ordinal",operationInputs.length()+1)
                            .put("kind","start_completed").put("requestId",request)
                            .put("result","synthetic_Success").put("synthetic",true))
                    }
                    when(case) {
                        "STOP_REQUESTED"->{
                            inputs.put(scope.offerScenarioFrame(owner,1000,6))
                            main {owner.stopShot();check(owner.shotState==ExtractionState.STOP_REQUESTED && owner.mockExtractionPendingStopId!=null)}
                            operationInputs.put(JSONObject().put("ordinal",operationInputs.length()+1)
                                .put("kind","manual_stop_requested").put("requestId",requireNotNull(owner.mockExtractionPendingStopId))
                                .put("completion","not_offered").put("synthetic",true))
                        }
                        "UNKNOWN_live"->{
                            inputs.put(scope.offerScenarioFrame(owner,1000,6))
                            main {owner.offerMockExtractionCoffeeState(scope.scenarioOwner(),DeviceState.DISCONNECTED)
                                check(owner.shotState==ExtractionState.OUTCOME_UNKNOWN && owner.snapshot.coffeeState==DeviceState.DISCONNECTED)}
                            operationInputs.put(JSONObject().put("ordinal",operationInputs.length()+1)
                                .put("kind","coffee_ready_changed").put("state","DISCONNECTED").put("synthetic",true))
                        }
                        "no_scale"->{
                            inputs.put(scope.offerScenarioFrame(owner,1000,6))
                            check(owner.snapshot.scaleState==DeviceState.DISCONNECTED && owner.chartPoints.all {it.weightHundredthsGram==null})
                        }
                        "stale_scale"->{
                            scope.installStaleScaleInput(owner)
                            inputs.put(scope.offerScenarioFrame(owner,6000,36))
                            check(owner.snapshot.scaleObservation?.receivedAtMs==1000000L &&
                                owner.chartPoints.lastOrNull()?.weightHundredthsGram==null)
                        }
                        "manual"->{
                            inputs.put(scope.offerScenarioFrame(owner,1000,6,6))
                            inputs.put(scope.offerScenarioFrame(owner,2000,12,6))
                            check(owner.manualShotActive && owner.shotState==ExtractionState.IDLE &&
                                owner.chartCurveId=="manual" && owner.chartPoints.size==2)
                        }
                        "historical_reference_toggle"->{inputs.put(scope.offerScenarioFrame(owner,1000,6))}
                        "water_reset"->{
                            inputs.put(scope.offerScenarioFrame(owner,1000,10))
                            inputs.put(scope.offerScenarioFrame(owner,2000,20))
                            inputs.put(scope.offerScenarioFrame(owner,3000,5))
                            val projected=FourMetricChartProjection.build(owner.chartPoints,emptyList())
                            check(projected.waterResetsMs==listOf(3000L))
                            check(projected.series.single {it.metric==ChartMetric.WATER}.current.size==2)
                        }
                        "sample_gap"->{
                            listOf(1000L,2000L,3000L,8000L).forEach {elapsed ->
                                inputs.put(scope.offerScenarioFrame(owner,elapsed,(elapsed/1000*6).toInt()))
                            }
                            val projected=FourMetricChartProjection.build(owner.chartPoints,emptyList())
                            check(projected.series.single {it.metric==ChartMetric.WATER}.current.size==2)
                        }
                        "journal_unavailable"->{
                            main {write(app,"journalObservationFailure",IllegalStateException("isolated synthetic journal observation unavailable"))
                                check(app.journalResult.isFailure)}
                            inputs.put(scope.offerScenarioFrame(owner,1000,6))
                        }
                        "missing_samples"->{check(owner.chartPoints.isEmpty() && owner.shotState==ExtractionState.RUNNING)}
                        "STARTING","no_service_ready"->Unit
                    }
                    File(caseFolder,"fixture.json").writeText(scope.fixture.put("case",case)
                        .put("declaredShotId",extractionScenarioShotIds.getValue(case))
                        .put("synthetic",true).put("hardwareMeasurement",false)
                        .put("offeredMachineFrames",inputs).put("operationInputs",operationInputs).toString(2))
                    val activity=start(ExtractionActivity::class.java)
                    await("actual Extraction special state $case bound and rendered") {
                        field(activity,"service")===owner && field(activity,"bound")==true &&
                            (field(activity,"chart") as ExtractionOverlayView).traceIdentity==owner.chartTraceIdentity
                    }
                    if(case=="no_service_ready") {
                        // The real Main host starts Mock onStart. Stop that existing idle owner
                        // after the host is bound, using the production shutdown path.
                        main {
                            check(owner.running && owner.shotState==ExtractionState.IDLE && owner.chartPoints.isEmpty())
                            owner.shutdown()
                        }
                        await("actual bound Mock owner stopped and disconnected") {
                            field(activity,"service")===owner && field(activity,"bound")==true && !owner.running &&
                                owner.shotState==ExtractionState.IDLE && owner.snapshot.coffeeState==DeviceState.DISCONNECTED &&
                                owner.chartPoints.isEmpty() &&
                                (field(activity,"connectDevices") as View).visibility==View.VISIBLE
                        }
                        val setup=JSONObject().put("kind","fixture_idle_owner_shutdown_after_actual_host_bound")
                            .put("synthetic",true).put("idleBeforeShutdown",true).put("sameBoundOwner",true)
                        proof.put("serviceSetup",setup)
                        File(caseFolder,"fixture.json").writeText(scope.fixture.put("serviceSetup",setup).toString(2))
                    }
                    val frame=capture(activity,caseFolder)
                    proof.put("chartHeaderReachability",extractionChartHeaderReachability(activity,scope,caseFolder,frame))
                    proof.put("supportReachability",extractionSpecialSupportReachability(activity,scope,caseFolder,case))
                    main {
                        val chart=field(activity,"chart") as ExtractionOverlayView
                        check(field(activity,"service")===owner && chart.traceIdentity==owner.chartTraceIdentity)
                        check(chart.points==ExtractionReference.align(owner.chartPoints).points)
                        val expected=when(case) {
                            "STARTING"->ExtractionState.STARTING
                            "STOP_REQUESTED"->ExtractionState.STOP_REQUESTED
                            "UNKNOWN_live"->ExtractionState.OUTCOME_UNKNOWN
                            "no_service_ready","manual"->ExtractionState.IDLE
                            else->ExtractionState.RUNNING
                        }
                        check(owner.shotState==expected) {"M5 actual model state mismatch: $case"}
                        if(case=="no_service_ready") check(!owner.running && owner.snapshot.coffeeState!=DeviceState.READY)
                        if(case=="manual")check(owner.manualShotActive && shotId==null)
                        if(case=="missing_samples")check(chart.points.isEmpty() &&
                            (0 until chart.visualEvidence.length()).none { chart.visualEvidence.getJSONObject(it).optString("operation")=="path" })
                        if(case=="journal_unavailable")check(app.journalResult.isFailure && chart.reference.isEmpty())
                        val projected=FourMetricChartProjection.build(owner.chartPoints,chart.reference)
                        val water=projected.series.singleOrNull {it.metric==ChartMetric.WATER}
                        val stop=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/stop"))
                        if(stop.isShown)check(whole(screenObservation(stop)))
                        proof.put("actualState",owner.shotState.name).put("actualRunningService",owner.running)
                            .put("actualManualShotActive",owner.manualShotActive).put("actualTraceIdentity",owner.chartTraceIdentity ?: JSONObject.NULL)
                            .put("actualCurveId",owner.chartCurveId ?: JSONObject.NULL).put("actualSampleCount",owner.chartPoints.size)
                            .put("actualOfferedFrameSerial",owner.mockExtractionOfferedFrameSerial)
                            .put("actualWaterResetsMs",JSONArray(projected.waterResetsMs))
                            .put("actualWaterSegments",JSONArray(water?.current?.map {segment ->
                                JSONArray(segment.map {it.elapsedMs}) } ?: emptyList<JSONArray>()))
                            .put("actualScaleState",owner.snapshot.scaleState.name).put("actualCoffeeState",owner.snapshot.coffeeState.name)
                            .put("stop",screenObservation(stop)).put("frameSync",frame.proof)
                    }
                    if(case=="historical_reference_toggle")extractionReferenceToggle(activity,scope,caseFolder,proof)
                    if(case=="journal_unavailable")extractionJournalUnavailable(activity,scope,caseFolder,proof)
                    proof.put("offeredMachineFrames",inputs).put("operationInputs",operationInputs)
                        .put("shotId",shotId ?: JSONObject.NULL)
                        .put("status","PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE")
                } catch(error: Throwable) {
                    failure=error;proof.put("status","FAIL").put("failure",error.stackTraceToString())
                } finally {
                    try { scope.cleanup() } catch(error: Throwable) {
                        if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)
                        proof.put("status","FAIL").put("cleanupFailure",error.stackTraceToString())
                    }
                    try {
                        val original=File(caseFolder,"case.json")
                        WindowProofStreamingWriter.writeStrict(proof,original)
                        check(original.isFile && original.length()>0)
                        // Only small immutable metadata survives this iteration. The complete
                        // original proof remains atomically published for all host assertions.
                        cases.put(JSONObject().put("ordinal",cases.length()+1).put("case",case)
                            .put("path","$case/case.json").put("sizeBytes",original.length()).put("sha256",sha(original))
                            .put("status",proof.getString("status")).put("sourceSha",source).put("profile",profile)
                            .put("declaredShotId",extractionScenarioShotIds.getValue(case)))
                        persist()
                    }
                    catch(error: Throwable) {
                        if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)
                    }
                }
                failure?.let {throw it}
            }
            check(cases.length()==extractionPendingSpecialCases.size &&
                (0 until cases.length()).all {cases.getJSONObject(it).getString("status")=="PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE"})
            summary.put("completed",true).put("actualAdditionalActivityCaptures",cases.length())
            return summary
        } catch(error: Throwable) { primaryFailure=error;throw error }
        finally {
            try {persist()} catch(error: Throwable) {
                if(primaryFailure==null)throw error
                if(primaryFailure!==error)primaryFailure!!.addSuppressed(error)
            }
        }
    }
    private fun referenceChooserFromTools(activity:Activity, folder:File, owned:MutableSet<AlertDialog>,
        unchanged:()->Unit):Pair<AlertDialog,JSONObject> {
        val source=field(activity,"referenceChoice") as Button
        val launcher=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/chart-tools"))
        var menu:AlertDialog?=null
        main {
            check(activity.hasWindowFocus() && whole(screenObservation(launcher)) && launcher.isEnabled)
            check((field(activity,"toolsDialog") as? AlertDialog)?.isShowing!=true)
            unchanged();check(launcher.performClick())
            menu=requireNotNull(field(activity,"toolsDialog") as? AlertDialog)
            owned+=requireNotNull(menu)
        }
        val tools=requireNotNull(menu)
        await("actual reference tools menu owned and focused") {
            field(activity,"toolsDialog")===tools && tools.isShowing && focusedJournalDialog(activity)===tools
        }
        val window=requireNotNull(tools.window);val decor=window.decorView
        val entry=nodes(decor).filter {it.tag=="product/extraction/tool/reference-choice"}.single() as Button
        fun menuState():JSONObject {
            check(focusedJournalDialog(activity)===tools && entry.windowToken===decor.windowToken)
            check(source.isEnabled && entry.isEnabled==source.isEnabled && entry.text.toString()==source.text.toString())
            val density=activity.resources.displayMetrics.density
            check(entry.isShown && whole(screenObservation(entry)) && entry.width>=48*density && entry.height>=48*density)
            unchanged()
            return JSONObject().put("schema","ACTUAL_REFERENCE_TOOLS_ROUTE_V1")
                .put("windowIdentity",System.identityHashCode(window)).put("decorIdentity",System.identityHashCode(decor))
                .put("tokenIdentity",System.identityHashCode(decor.windowToken)).put("ownerActivityIdentity",System.identityHashCode(activity))
                .put("sourceIdentity",System.identityHashCode(source)).put("sourceText",source.text.toString())
                .put("sourceEnabled",source.isEnabled).put("entry",screenObservation(entry)).put("entryEnabled",entry.isEnabled)
                .put("entryText",entry.text.toString()).put("entryWidthPx",entry.width).put("entryHeightPx",entry.height)
                .put("density",density).put("noHiddenSourceClick",true)
        }
        main {entry.requestRectangleOnScreen(Rect(0,0,entry.width,entry.height),true)}
        frames.committedFrame(decor)
        check(folder.isDirectory || folder.mkdirs())
        val frame=frames.screenshotMeasuredWindowBufferTranslation(window,decor,File(folder,"window.png")) {menuState()}
        WindowProofStreamingWriter.writeStrict(frame.target,File(folder,"geometry.json"))
        check(frame.proof.getInt("protocolVersion")==2 && frame.proof.getBoolean("accepted"))
        main {menuState();check(entry.performClick())}
        var chooser:AlertDialog?=null
        await("actual reference chooser owned and focused after tools action") {
            chooser=focusedJournalDialog(activity,tools)
            chooser?.let {owned+=it}
            chooser!=null && chooser!==tools && !tools.isShowing
        }
        val actual=requireNotNull(chooser);main {owned+=actual;unchanged()}
        return actual to JSONObject().put("menu",frame.target).put("menuFrameSync",frame.proof)
            .put("chooserWindowIdentity",System.identityHashCode(requireNotNull(actual.window)))
            .put("chooserDecorIdentity",System.identityHashCode(requireNotNull(actual.window).decorView))
            .put("chooserTokenIdentity",System.identityHashCode(requireNotNull(actual.window).decorView.windowToken))
            .put("ownerActivityIdentity",System.identityHashCode(activity)).put("toolsDismissedByProduct",!tools.isShowing)
    }
    private fun extractionReferenceToggle(activity: Activity, scope: Scope, folder: File, proof: JSONObject) {
        val owner=requireNotNull(field(activity,"service") as? MobileService)
        val scroll=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/extraction/support-scroll"))
        val beforeScroll=scroll.scrollX to scroll.scrollY
        val beforeJournal=scope.journal.exportJson()
        val trace=owner.chartTraceIdentity;val points=owner.chartPoints.toList()
        val stop=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/stop"))
        val stopRect=observation(stop).getJSONArray("rectPx").toString()
        val eligible=scope.journal.entries().filter {it.observation.curveId==scope.curveId && it.observation.status=="ENDED"}.take(20)
        val chosenIndex=eligible.indexOfFirst {scope.expectedSamples(it.observation.id).isNotEmpty()}
        check(chosenIndex>=0)
        val selected=eligible[chosenIndex].observation.id
        val ownedDialogs=linkedSetOf<AlertDialog>()
        val selections=JSONArray()
        proof.put("referenceChooserSelections",selections).put("eligibleReferenceIds",JSONArray(eligible.map {it.observation.id}))
        fun unchangedCup() {
            check(field(activity,"service")===owner && owner.chartTraceIdentity==trace && owner.chartPoints==points)
            check(scope.journal.exportJson()==beforeJournal && stop.isShown &&
                observation(stop).getJSONArray("rectPx").toString()==stopRect)
        }
        fun select(index: Int) {
            val (dialog,route)=referenceChooserFromTools(activity,File(folder,"states/reference-menu-for-index-$index"),ownedDialogs) {unchangedCup()}
            val window=requireNotNull(dialog.window);val decor=window.decorView
            val token=requireNotNull(decor.windowToken);val chooserOwner=dialog.ownerActivity
            fun chooserIdentity() {
                check(dialog.isShowing && dialog.window===window && window.decorView===decor &&
                    window.callback===dialog && decor.isAttachedToWindow && decor.windowToken===token &&
                    dialog.ownerActivity===chooserOwner) {"M5 reference chooser Window identity changed"}
            }
            lateinit var list:ListView
            main {
                chooserIdentity();check(focusedJournalDialog(activity)===dialog)
                list=nodes(decor).filterIsInstance<ListView>().single()
                check(list.count==eligible.size+1 && index in 0 until list.count)
                val host = activity as ThemedActivity
                val labels = listOf(host.getString(R.string.reference_off)) + eligible.map { entry ->
                    val shot = entry.observation
                    host.journalDate(shot.startedAtMs) + "\n" + host.historyCupReadings(shot)
                }
                check(labels.drop(1).all { it.contains(host.getString(R.string.history_end_scale)) })
                check((0 until list.count).map {list.adapter.getItem(it).toString()}==labels)
                route.put("itemLabels",JSONArray(labels)).put("offLabel",labels.first())
                check(list.adapter.isEnabled(index));list.setSelection(index)
            }
            await("actual saved reference row complete and reachable") {
                chooserIdentity()
                val focused=focusedJournalDialog(activity)
                check(focused==null || focused===dialog) {"M5 reference chooser focus moved to another owned Dialog"}
                // setSelection requests a layout. A not-yet-settled Window is readiness,
                // while a different focused owner remains an invariant failure above.
                if(focused!==dialog)return@await false
                val row=list.getChildAt(index-list.firstVisiblePosition)
                row?.let {it.isShown && !it.isLayoutRequested && whole(screenObservation(it))}==true
            }
            main {
                chooserIdentity();check(focusedJournalDialog(activity)===dialog)
                val actual=requireNotNull(list.getChildAt(index-list.firstVisiblePosition))
                val density=activity.resources.displayMetrics.density
                check(actual.isShown && !actual.isLayoutRequested && whole(screenObservation(actual)))
                check(actual.windowToken===token && list.adapter.isEnabled(index) && actual.isEnabled &&
                    actual.width>=48*density && actual.height>=48*density)
                unchangedCup()
                val label=list.adapter.getItem(index).toString()
                check(nodes(actual).filterIsInstance<TextView>().any {it.text.toString()==label})
                route.put("menuProofPath","states/reference-menu-for-index-$index/window-frame-sync.json")
                    .put("index",index).put("listCount",list.count).put("expectedEligibleCount",eligible.size)
                    .put("selectedRow",screenObservation(actual)).put("selectedRowWidthPx",actual.width)
                    .put("selectedRowHeightPx",actual.height).put("density",density)
                selections.put(route)
                check(list.performItemClick(actual,index,list.adapter.getItemId(index)))
            }
            await("actual reference chooser closed and host focused") { !dialog.isShowing && activity.hasWindowFocus() }
            test.waitForIdleSync()
        }
        var failure:Throwable?=null
        try {
            select(chosenIndex+1)
            await("real saved historical reference selected") {
                field(activity,"referenceId")==selected && (field(activity,"chart") as ExtractionOverlayView).reference.isNotEmpty()
            }
            val on=capture(activity,File(folder,"states/extraction-reference-on"))
            proof.put("referenceOnChartHeaderReachability",extractionChartHeaderReachability(activity,scope,
                File(folder,"states/extraction-reference-on"),on))
            main {
                val chart=field(activity,"chart") as ExtractionOverlayView
                check(chart.reference==ExtractionReference.align(scope.expectedSamples(selected)).points &&
                    owner.chartTraceIdentity==trace && owner.chartPoints==points)
                proof.put("selectedReferenceId",selected).put("referenceOnCount",chart.reference.size)
                    .put("referenceOnFrameSync",on.proof)
            }
            select(0)
            await("real saved historical reference switched off") {
                field(activity,"referenceId")==null && (field(activity,"chart") as ExtractionOverlayView).reference.isEmpty()
            }
            val off=capture(activity,File(folder,"states/extraction-reference-off"))
            proof.put("referenceOffChartHeaderReachability",extractionChartHeaderReachability(activity,scope,
                File(folder,"states/extraction-reference-off"),off))
            proof.put("referenceOffFrameSync",off.proof)
        } catch(error:Throwable) {failure=error;throw error}
        finally {
            try {
                main {ownedDialogs.forEach {if(it.isShowing)it.dismiss()};scroll.scrollTo(beforeScroll.first,beforeScroll.second)}
                frames.committedFrame(root(activity))
            } catch(error:Throwable) {if(failure==null)throw error else if(failure!==error)failure!!.addSuppressed(error)}
        }
        val restored=capture(activity,File(folder,"states/extraction-reference-restored"))
        proof.put("referenceRestoredChartHeaderReachability",extractionChartHeaderReachability(activity,scope,
            File(folder,"states/extraction-reference-restored"),restored))
        main {
            check(scroll.scrollX==beforeScroll.first && scroll.scrollY==beforeScroll.second &&
                activity.hasWindowFocus() && ownedDialogs.none {it.isShowing})
            check(owner.chartTraceIdentity==trace && owner.chartPoints==points && field(activity,"referenceId")==null)
            check((field(activity,"chart") as ExtractionOverlayView).reference.isEmpty())
            check(stop.isShown && observation(stop).getJSONArray("rectPx").toString()==stopRect)
        }
        check(scope.journal.exportJson()==beforeJournal)
        proof.put("referenceToggleActualSavedJournal",true).put("selectionAndScrollRestored",true)
            .put("currentCupAndJournalUnchanged",true)
    }
    private fun focusedJournalDialog(activity: Activity, excluded:AlertDialog?=null): AlertDialog? {
        val focused=android.view.inspector.WindowInspector.getGlobalWindowViews().filter {
            it!==activity.window.decorView && it.isAttachedToWindow && it.isLaidOut && it.hasWindowFocus() && !it.isLayoutRequested
        }
        val owned=focused.mapNotNull {decor ->
            val window=decor.javaClass.getDeclaredField("mWindow").apply {isAccessible=true}.get(decor) as android.view.Window
            check(window.decorView===decor)
            val dialog=window.callback as? AlertDialog ?: error("M5 focused chooser Window callback is not a Dialog")
            var owner:Context=dialog.context
            while(owner is ContextWrapper && owner!==activity) owner=owner.baseContext
            check(dialog.window===window && dialog.isShowing &&
                (dialog.ownerActivity===activity || owner===activity) && decor.windowToken!=null) {
                "M5 journal chooser Window is not owned by current Activity" }
            dialog.takeUnless {it===excluded}
        }
        check(owned.size<=1) {"M5 ambiguous focused owned journal chooser Window"}
        return owned.singleOrNull()
    }
    private fun extractionJournalUnavailable(activity: Activity, scope: Scope, folder: File, proof: JSONObject) {
        val support=requireNotNull(root(activity).findViewWithTag<ScrollView>("product/extraction/support-scroll"))
        val chart=field(activity,"chart") as ExtractionOverlayView
        val header=requireNotNull(chart.findViewWithTag<ScrollView>("product/extraction/chart-header"))
        val owner=requireNotNull(field(activity,"service") as? MobileService)
        val supportX=support.scrollX;val supportY=support.scrollY
        val headerX=header.scrollX;val headerY=header.scrollY
        val trace=owner.chartTraceIdentity;val shot=owner.shotState;val points=owner.chartPoints.toList()
        val referenceCurve=field(activity,"referenceCurveId")
        val journal=scope.journal.exportJson()
        val start=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/start"))
        val stop=requireNotNull(root(activity).findViewWithTag<Button>("product/extraction/stop"))
        val fixedAction=if(stop.visibility==View.VISIBLE)stop else start
        check(app.journalResult.isFailure && chart.reference.isEmpty() && field(activity,"referenceId")==null)
        fun activityState(requireActionWhole:Boolean):JSONObject {
            check(field(activity,"service")===owner && field(activity,"chart")===chart &&
                root(activity).findViewWithTag<ScrollView>("product/extraction/support-scroll")===support &&
                chart.findViewWithTag<ScrollView>("product/extraction/chart-header")===header)
            check(owner.chartTraceIdentity==trace && owner.shotState==shot && owner.chartPoints==points &&
                chart.traceIdentity==trace && chart.reference.isEmpty() && field(activity,"referenceId")==null &&
                field(activity,"referenceCurveId")==referenceCurve && app.journalResult.isFailure &&
                scope.journal.exportJson()==journal && header.scrollX==headerX && header.scrollY==headerY)
            val actionLayout=observation(fixedAction)
            if(requireActionWhole)check(whole(screenObservation(fixedAction)))
            return JSONObject().put("serviceIdentity",System.identityHashCode(owner))
                .put("chartIdentity",System.identityHashCode(chart))
                .put("supportIdentity",System.identityHashCode(support))
                .put("headerIdentity",System.identityHashCode(header))
                .put("headerScrollPx",JSONArray(listOf(header.scrollX,header.scrollY)))
                .put("shotState",owner.shotState.name).put("manualShotActive",owner.manualShotActive)
                .put("traceIdentity",owner.chartTraceIdentity ?: JSONObject.NULL)
                .put("curveId",owner.chartCurveId ?: JSONObject.NULL)
                .put("ownerPoints",pointRecords(owner.chartPoints))
                .put("chartTraceIdentity",chart.traceIdentity ?: JSONObject.NULL)
                .put("chartPoints",pointRecords(chart.points)).put("chartReference",pointRecords(chart.reference))
                .put("pendingStartId",owner.mockExtractionPendingStartId ?: JSONObject.NULL)
                .put("pendingStopId",owner.mockExtractionPendingStopId ?: JSONObject.NULL)
                .put("referenceId",field(activity,"referenceId") ?: JSONObject.NULL)
                .put("referenceCurveId",field(activity,"referenceCurveId") ?: JSONObject.NULL)
                .put("journalExport",scope.journal.exportJson()).put("journalResultFailed",app.journalResult.isFailure)
                .put("fixedAction",JSONObject().put("identity",System.identityHashCode(fixedAction))
                    .put("semanticId",fixedAction.tag).put("rectPx",actionLayout.getJSONArray("rectPx"))
                    .put("text",fixedAction.text.toString()).put("enabled",fixedAction.isEnabled)
                    .put("visibility",fixedAction.visibility).put("startVisibility",start.visibility)
                    .put("startEnabled",start.isEnabled).put("stopVisibility",stop.visibility)
                    .put("stopEnabled",stop.isEnabled))
        }
        val initialState=activityState(true)
        fun unchanged(requireActionWhole:Boolean):JSONObject=activityState(requireActionWhole).also {
            check(it.toString()==initialState.toString()) {"M5 journal chooser changed Activity model or fixed action"}
        }
        val ownedDialogs=linkedSetOf<AlertDialog>()
        var dialog:AlertDialog?=null;var failure:Throwable?=null
        try {
            main {proof.put("journalUnavailableBeforeDialogState",unchanged(true))}
            val opened=referenceChooserFromTools(activity,File(folder,"states/journal-unavailable-reference-menu"),ownedDialogs) {unchanged(false)}
            dialog=opened.first;proof.put("journalUnavailableReferenceTools",opened.second.put("menuProofPath","states/journal-unavailable-reference-menu/window-frame-sync.json"))
            val actual=requireNotNull(dialog);val window=requireNotNull(actual.window);val decor=window.decorView
            val list=nodes(decor).filterIsInstance<ListView>().single()
            val title=nodes(decor).filterIsInstance<TextView>().single {it.text.toString()==activity.getString(R.string.reference_choose)}
            val cancel=requireNotNull(actual.getButton(AlertDialog.BUTTON_NEGATIVE))
            check(cancel.id==android.R.id.button2 && cancel.text.toString()==activity.getString(R.string.machine_settings_cancel))
            check(list.count==1 && list.adapter.getItem(0).toString()==activity.getString(R.string.reference_off))
            val off=requireNotNull(list.getChildAt(0)) as TextView
            check(off.text.toString()==activity.getString(R.string.reference_off))
            fun typography(view:TextView):JSONObject=JSONObject().put("identity",System.identityHashCode(view))
                .put("text",view.text.toString()).put("textSizePx",view.textSize).put("textColor",view.currentTextColor)
                .put("typefaceWeight",if(Build.VERSION.SDK_INT>=28) view.typeface?.weight ?: JSONObject.NULL else JSONObject.NULL)
                .put("fakeBold",view.paint.isFakeBoldText).put("letterSpacing",view.letterSpacing)
                .put("includeFontPadding",view.includeFontPadding).put("baseline",view.baseline)
                .put("layout",screenObservation(view))
            fun dialogState():JSONObject {
                check(focusedJournalDialog(activity)===actual && window.decorView===decor &&
                    decor.windowToken===list.windowToken && decor.windowToken===cancel.windowToken)
                val observedActivity=unchanged(false)
                val density=activity.resources.displayMetrics.density
                check(whole(screenObservation(title)) && whole(screenObservation(off)) && whole(screenObservation(cancel)))
                check(off.width/density>=48f && off.height/density>=48f &&
                    cancel.width/density>=48f && cancel.height/density>=48f)
                val position=IntArray(2);decor.getLocationOnScreen(position)
                val safe=Rect();decor.getWindowVisibleDisplayFrame(safe)
                return JSONObject().put("windowIdentity",System.identityHashCode(window))
                    .put("decorIdentity",System.identityHashCode(decor)).put("tokenIdentity",System.identityHashCode(decor.windowToken))
                    .put("ownerActivityIdentity",System.identityHashCode(activity))
                    .put("decorOriginScreenPx",JSONArray(position.toList())).put("decorSizePx",JSONArray(listOf(decor.width,decor.height)))
                    .put("safeRectScreenPx",rect(safe)).put("title",typography(title))
                    .put("off",typography(off)).put("cancel",typography(cancel))
                    .put("allNativeText",JSONArray(nodes(decor).filterIsInstance<TextView>().map(::typography)))
                    .put("listCount",list.count).put("offItemId",list.adapter.getItemId(0))
                    .put("offTouchPx",JSONArray(listOf(off.width,off.height)))
                    .put("cancelTouchPx",JSONArray(listOf(cancel.width,cancel.height)))
                    .put("density",density).put("journalResultFailed",app.journalResult.isFailure)
                    .put("referenceId",field(activity,"referenceId") ?: JSONObject.NULL)
                    .put("chartReferenceCount",chart.reference.size)
                    .put("traceIdentity",trace ?: JSONObject.NULL).put("shotState",shot.name)
                    .put("sampleCount",points.size)
                    .put("activityState",observedActivity)
            }
            val dialogFolder=File(folder,"states/extraction-journal-unavailable-dialog").apply {check(isDirectory || mkdirs())}
            val dialogFrame=frames.screenshotMeasuredWindowBufferTranslation(window,decor,File(dialogFolder,"window.png")) {dialogState()}
            WindowProofStreamingWriter.writeStrict(dialogFrame.target,File(dialogFolder,"geometry.json"))
            File(dialogFolder,"typography.json").writeText(dialogFrame.target.getJSONArray("allNativeText").toString(2))
            check(dialogFrame.proof.getInt("protocolVersion")==2 && dialogFrame.proof.getBoolean("accepted"))
            proof.put("journalUnavailableDialog",dialogFrame.target).put("journalUnavailableDialogFrameSync",dialogFrame.proof)
            main {check(focusedJournalDialog(activity)===actual &&
                list.performItemClick(off,0,list.adapter.getItemId(0)))}
            await("journal chooser closed after original off item") {
                ownedDialogs.none {it.isShowing} && activity.hasWindowFocus()
            }
            val frame=capture(activity,File(folder,"states/extraction-journal-unavailable-choice"))
            main {proof.put("journalUnavailableChoiceState",unchanged(true))}
            proof.put("journalUnavailableChoiceFrameSync",frame.proof)
        } catch(error:Throwable) {failure=error}
        finally {
            try {
                main {ownedDialogs.forEach {if(it.isShowing)it.dismiss()}
                    support.scrollTo(supportX,supportY);header.scrollTo(headerX,headerY)}
                frames.committedFrame(root(activity))
                val restored=capture(activity,File(folder,"states/extraction-journal-unavailable-restored"))
                main {check(activity.hasWindowFocus() && ownedDialogs.none {it.isShowing} &&
                    support.scrollX==supportX && support.scrollY==supportY)
                    proof.put("journalUnavailableRestoredState",unchanged(true))}
                proof.put("journalUnavailableRestoredFrameSync",restored.proof)
                    .put("journalUnavailableInitialState",initialState)
                    .put("journalUnavailableInitialScrollPx",JSONArray(listOf(supportX,supportY,headerX,headerY)))
                    .put("journalUnavailableRestoredScrollPx",JSONArray(listOf(support.scrollX,support.scrollY,header.scrollX,header.scrollY)))
            } catch(error:Throwable) {if(failure==null)failure=error else failure!!.addSuppressed(error)}
        }
        failure?.let {throw it}
        proof.put("actualJournalResultFailed",true).put("chooserOnlyOffNoFakeRecord",true)
    }
    private fun comparisonReachability(activity:Activity,scope:Scope,folder:File): JSONObject? {
        val scroll=requireNotNull(root(activity).findViewWithTag<ScrollView>("comparison-scroll"))
        val saved=scroll.scrollX to scroll.scrollY
        val first=field(activity,"firstId");val second=field(activity,"secondId")
        val journal=scope.journal.exportJson();val records=JSONArray()
        var warningObservation: JSONObject? = null
        fun tagged(owner:View,tag:String):View = nodes(owner).filter {it.tag==tag}.single().also {
            check(it.isShown && it.isAttachedToWindow) {"M5 required comparison target missing/hidden: $tag"}
        }
        val targets=linkedMapOf<String,View>()
        val controlTags=listOf("comparison-first","comparison-second","comparison-swap")
        controlTags.forEach {targets[it]=tagged(scroll,it)}
        targets["comparison-source-legend"]=tagged(scroll,"comparison-source-legend-PRESSURE")
        val sections=TwoCupComparisonPageChecks.metrics.map { metric ->
            TwoCupComparisonPageChecks.section(scroll,metric).also {
                check(it.isShown && it.isAttachedToWindow)
                targets[it.tag as String]=it
            }
        }
        main {
            check(root(activity).findViewWithTag<View>("comparison-metric")==null)
            sections.zipWithNext().forEach { (above,below) ->
                val upper=IntArray(2);val lower=IntArray(2)
                above.getLocationInWindow(upper);below.getLocationInWindow(lower)
                check(upper[1]+above.height<=lower[1]) { "M5 comparison sections are not stacked in order" }
            }
        }
        val selectedStatuses=listOf(first,second).filterIsInstance<String>().map {requireNotNull(scope.journal.find(it)).observation.status}
        val expectedWarning=selectedStatuses.any {it=="UNKNOWN"}
        val warning=nodes(scroll).filter {it.tag=="product/comparison/warning"}.single()
        check(warning.isShown==expectedWarning && warning.visibility==if(expectedWarning)View.VISIBLE else View.GONE)
        if(expectedWarning)targets["comparison-unknown-warning"]=warning
        val sourceViews=listOf("comparison-source-1","comparison-source-2").map {tag ->tagged(scroll,tag).also {targets[tag]=it}}
        val summary=tagged(scroll,"comparison-summary-table") as ViewGroup
        val rows=(0 until summary.childCount).map(summary::getChildAt).filterIsInstance<LinearLayout>()
        check(rows.size==4 && rows.all {it.childCount==3})
        check((rows[0].getChildAt(0) as TextView).text.isEmpty())
        targets["summary-header"]=rows[0]
        listOf("duration" to R.string.history_duration,"end-scale" to R.string.history_end_scale,"taste" to R.string.journal_taste)
            .forEachIndexed {index,(key,label) ->
                val row=rows[index+1]
                check(row.tag=="comparison-summary-row-$index" && (row.getChildAt(0) as TextView).text.toString()==activity.getString(label))
                targets["summary-$key"]=row
            }
        val tastes=listOf(rows[3].getChildAt(1),rows[3].getChildAt(2))
        check(tastes.all {it is TextView && it.tag=="full-text-details"})
        targets["taste-A"]=tastes[0];targets["taste-B"]=tastes[1]
        val detailButtons=mutableListOf<Button>()
        val noteButtons=mutableListOf<Button>()
        listOf("A" to R.string.journal_first,"B" to R.string.journal_second).forEachIndexed {index,(key,label) ->
            fun originalButton(action:Int):Button=nodes(scroll).filterIsInstance<Button>().single {
                it.text.toString()==activity.getString(label)+" · "+activity.getString(action)
            }.also {check(it.isShown && it.isAttachedToWindow && it.isClickable)}
            val detail=originalButton(R.string.journal_detail)
            val notes=originalButton(R.string.journal_notes_title)
            check(notes.parent===sourceViews[index].parent) {"M5 notes action lost its original source card ownership"}
            detailButtons+=detail;noteButtons+=notes
            targets["detail-$key"]=detail;targets["notes-$key"]=notes
        }
        check(detailButtons[0].parent===detailButtons[1].parent)
        check(targets.values.distinct().size==targets.size && targets.size==if(expectedWarning)22 else 21)
        try {
            targets.entries.forEachIndexed {index,(semanticKey,view) ->
                main {view.requestRectangleOnScreen(Rect(0,0,view.width,view.height),true)}
                frames.committedFrame(root(activity))
                capture(activity,File(folder,"states/comparison-target-$index-reachable"))
                main {
                    val observed=screenObservation(view)
                    // Taste cells intentionally ellipsize and retain their original full-text dialog/tooltip semantics.
                    val isTaste=view.tag=="full-text-details"
                    check(historyVisibility(view).getBoolean("complete")) {"M5 comparison target clipped: ${view.tag}"}
                    if(!isTaste) {
                        val textTargets=nodes(view).filterIsInstance<TextView>().filter {it.isShown && it.tag!="full-text-details"}
                        textTargets.forEach {check(whole(screenObservation(it))) {"M5 comparison target text clipped: ${it.tag}"}}
                    }
                    if(view is TextView && isTaste)check(view.tooltipText?.toString()==view.text.toString())
                    if(view===warning) warningObservation=observed
                    records.put(JSONObject().put("index",index).put("semanticKey",semanticKey).put("target",view.tag ?: view.javaClass.simpleName)
                        .put("tasteEllipsisRetainsFullDialogSemantics",isTaste).put("visibility",historyVisibility(view)).put("layout",observed))
                }
            }
        } finally {
            main {scroll.scrollTo(saved.first,saved.second)}
            frames.committedFrame(root(activity))
            main {
                check((scroll.scrollX to scroll.scrollY)==saved)
                check(field(activity,"firstId")==first && field(activity,"secondId")==second)
            }
        }
        capture(activity,File(folder,"states/comparison-scrolls-restored"))
        check(scope.journal.exportJson()==journal)
        File(folder,"comparison-reachability.json").writeText(JSONObject().put("targets",records).put("expectedTargetCount",targets.size)
            .put("initialScrollPx",JSONArray(listOf(saved.first,saved.second)))
            .put("restoredScrollPx",JSONArray(listOf(scroll.scrollX,scroll.scrollY)))
            .put("exactScrollRestored",true).put("cupIdsUnchanged",true).put("journalUnchanged",true)
            .put("summaryRowCount",rows.size).put("tasteTargetCount",tastes.size).put("toolbarControlCount",controlTags.size)
            .put("selectedSourceStatuses",JSONArray(selectedStatuses)).put("expectedUnknownWarning",expectedWarning).put("requiredSemanticKeys",JSONArray(targets.keys.toList()))
            .put("originalFourActionIdentitiesAndOwnershipVerified",detailButtons.size==2 && noteButtons.size==2)
            .put("tasteBusinessDialogNotInvoked",true).put("completed",true).toString(2))
        return warningObservation
    }
    private fun revealComparisonSection(activity: Activity, metric: ChartMetric) {
        main {
            val section=TwoCupComparisonPageChecks.section(root(activity),metric)
            section.requestRectangleOnScreen(Rect(0,0,section.width,section.height),true)
        }
        frames.committedFrame(root(activity))
    }
    /** Additional real page states, never another contribution to the four-page/16-profile main matrix. */
    private fun historySpecialStates(scope: Scope, page: String, folder: File, parent: JSONObject): JSONObject {
        check(page in setOf("history","history-detail","comparison"))
        scope.closeActivities()
        val directory=File(folder,"special-states").apply { check(isDirectory || mkdirs()) }
        val entries=JSONArray()
        val summary=JSONObject().put("sourceSha",parent.getString("sourceSha")).put("profile",parent.getString("profile"))
            .put("page",page).put("visualAcceptance","ASTRA_PENDING").put("realProductActivity",true).put("synthetic",true)
            .put("mainConfigurationCountContribution",0).put("expectedCases",JSONArray(scope.historySpecialIds.keys.toList()))
            .put("cases",entries).put("completed",false)
        val journalBefore=scope.journal.exportJson(); val historyBefore=scope.history.entries
        fun persist() { WindowProofStreamingWriter.writeStrict(summary,File(directory,"manifest.json")) }
        persist()
        var primaryFailure: Throwable?=null
        try {
            for((case,id) in scope.historySpecialIds) {
                val expected=scope.expectedSamples(id)
                val source=requireNotNull(scope.journal.find(id))
                val caseDirectory=File(directory,case).apply { check(isDirectory || mkdirs()) }
                val proof=JSONObject().put("case",case).put("shotId",id).put("page",page)
                    .put("observation",JSONObject().put("id",source.observation.id).put("curveId",source.observation.curveId)
                        .put("status",source.observation.status).put("elapsedMs",source.observation.elapsedMs ?: JSONObject.NULL)
                        .put("endedAtMs",source.observation.endedAtMs ?: JSONObject.NULL)
                        .put("weightHundredthsGram",source.observation.weightHundredthsGram ?: JSONObject.NULL))
                    .put("notes",source.notes.toString()).put("declaredSamples",pointRecords(expected))
                    .put("declaredReferenceSamples",pointRecords(emptyList()))
                    .put("status","RUNNING").put("visualAcceptance","ASTRA_PENDING")
                entries.put(proof); persist()
                var caseFailure: Throwable?=null
                try {
                    val activity=when(page) {
                        "history"->start(HistoryActivity::class.java).also { selectHistory(it,id,requireNonemptySamples=false) }
                        "history-detail"->start(HistoryDetailActivity::class.java) { it.putExtra("shotId",id) }
                        else->start(BrewComparisonActivity::class.java) {
                            it.putExtra(BrewComparisonActivity.FIRST_SHOT_ID,id).putExtra(BrewComparisonActivity.SECOND_SHOT_ID,scope.firstId)
                        }
                    }
                    scope.captureHistoryRootService(activity)
                    await("saved special-state asynchronous reader finished: $page/$case") {
                        if(page=="comparison") {
                            listOf("comparison-source-1","comparison-source-2").all { tag ->
                                val text=root(activity).findViewWithTag<TextView>(tag)?.text?.toString().orEmpty()
                                text.isNotEmpty() && !text.contains(activity.getString(R.string.history_loading_samples))
                            }
                        } else {
                            val status=root(activity).findViewWithTag<TextView>("product/history/chart-status")
                            status!=null && status.text.toString()!=activity.getString(R.string.history_loading_samples)
                        }
                    }
                    val metric=if(case=="water-reset") ChartMetric.WATER else ChartMetric.PRESSURE
                    if(page=="comparison") revealComparisonSection(activity,metric)
                    // Take original full-window protocol2 evidence before mechanical assertions.
                    val captured=capture(activity,caseDirectory)
                    proof.put("frameSync",captured.proof)
                    main {
                        if(page=="history")requireEmbeddedHistoryInitial(activity,caseDirectory,captured.target.getJSONObject("embeddedHistoryPreview"),expected,emptyList(),expected.isEmpty())
                        if(page=="history-detail")requireStandaloneHistoryPlot(activity,caseDirectory,captured.target.getJSONObject("standaloneHistoryPlot"),expected.isEmpty())
                    }
                    main {
                        check(scope.readOnlyHistoryRootService() && MobileMonotonicClock.mockOwnerIdentity()==null)
                        val data: FourMetricChartData
                        val canvas: JSONArray
                        val raw: List<ShotPoint>
                        if(page=="comparison") {
                            val chart=TwoCupComparisonPageChecks.chart(root(activity),metric)
                            check(field(activity,"firstId")==id && field(activity,"secondId")==scope.firstId && chart.metric==metric)
                            check(chart.secondPoints==scope.expectedSamples(scope.firstId))
                            data=chart.projection; canvas=chart.visualEvidence; raw=chart.firstPoints
                            val sourceText=root(activity).findViewWithTag<TextView>("comparison-source-1").text.toString()
                            val status=activity.getString(if(expected.isEmpty()) R.string.history_no_samples else if(source.observation.status=="ENDED")
                                R.string.history_samples_complete else R.string.history_samples_partial,expected.size.toString())
                            check(sourceText.contains(status)) { "M5 comparison must disclose the actual saved sample state: $case" }
                            if(case=="sample-gap") check(sourceText.contains(activity.getString(R.string.task_chart_gap)))
                            if(case=="water-reset") check(sourceText.contains(activity.getString(R.string.task_chart_water_reset)))
                            if(case=="missing-samples") {
                                val yieldChart=TwoCupComparisonPageChecks.chart(root(activity),ChartMetric.YIELD)
                                val notice=root(activity).findViewWithTag<TextView>("comparison-chart-notice-YIELD")
                                check(!yieldChart.isShown && yieldChart.focusedSeries==null && notice.isShown &&
                                    notice.text.toString()==activity.getString(R.string.task_comparison_no_yield_both))
                                proof.put("bothCupsMissingYieldNoPlot",true)
                            }
                            proof.put("firstSourceDisclosure",sourceText).put("secondShotId",scope.firstId)
                        } else {
                            val chart=nodes(root(activity)).filterIsInstance<ShotChartView>().single()
                            val overlay=nodes(chart).filterIsInstance<ExtractionOverlayView>().single()
                            data=field(overlay,"data") as FourMetricChartData; canvas=chart.visualEvidence; raw=chart.points
                            val status=root(activity).findViewWithTag<TextView>("product/history/chart-status")
                            if (page=="history-detail" && expected.isNotEmpty() && source.observation.status=="ENDED") {
                                check(status.visibility==View.GONE && status.text.isEmpty())
                                val params=status.layoutParams as android.widget.LinearLayout.LayoutParams
                                check(params.topMargin==0 && params.bottomMargin==0)
                            } else {
                                val expectedStatus=if(expected.isEmpty()) activity.getString(R.string.history_no_samples) else activity.getString(
                                    if(source.observation.status=="ENDED") R.string.history_samples_complete else R.string.history_samples_partial,expected.size.toString())
                                check(status.visibility==View.VISIBLE && status.text.toString()==expectedStatus)
                            }
                            if(page=="history") check((field(activity,"selectedIds") as Map<*,*>)[false]==id)
                            else check(activity.intent.getStringExtra("shotId")==id)
                            fun displayed(role: String)=root(activity).findViewWithTag<TextView>("product/history/$role/number").text.toString()
                            if(case=="unknown-observation") {
                                check(displayed("elapsed")=="—" && displayed("weight")=="—") { "M5 unknown record facts may not be replaced with chart-end facts" }
                            }
                            if(case=="missing-samples") {
                                check(displayed("elapsed")=="30.0" && displayed("weight")=="36.00" && displayed("sampled-water")=="—")
                            }
                            proof.put("sampleStateDisclosure",status.text.toString()).put("sampleStateVisibility",status.visibility).put("displayedElapsed",displayed("elapsed"))
                                .put("displayedWeight",displayed("weight")).put("displayedLastSampleWater",displayed("sampled-water"))
                        }
                        check(raw==expected) { "M5 late reader or substituted samples for $page/$case" }
                        if(case=="no-notes") {
                            check(source.notes==BrewJournal.Notes())
                            if(page=="comparison") {
                                val row=root(activity).findViewWithTag<ViewGroup>("comparison-summary-row-2")
                                val taste=row.getChildAt(1) as TextView
                                check(taste.text.toString()=="—" && !taste.isClickable) { "M5 comparison blank first-cup taste must not carry second-cup notes" }
                                proof.put("blankNotesPlaceholder",taste.text.toString()).put("blankTasteDisclosureDisabled",true)
                            } else if (page == "history-detail") {
                                val placeholders=nodes(root(activity)).filterIsInstance<TextView>().count { it.text.toString()==activity.getString(R.string.journal_optional) }
                                check(placeholders>0) { "M5 blank legal notes must not display prior cup notes" }
                                proof.put("blankNotesPlaceholderCount",placeholders)
                            }
                        }
                        if(case=="unknown-observation") {
                            check(source.observation.status=="UNKNOWN" && source.observation.elapsedMs==null && source.observation.endedAtMs==null && source.observation.weightHundredthsGram==null)
                            val warning=requireNotNull(root(activity).findViewWithTag<TextView>(if(page=="comparison") "product/comparison/warning" else "product/history/warning"))
                            check(warning.text.toString()==activity.getString(R.string.history_unknown_warning) && warning.isShown &&
                                warning.isAttachedToWindow && warning.rootView===root(activity).rootView &&
                                (page=="comparison" || whole(observation(warning))))
                            if(page!="comparison") proof.put("unknownWarning",observation(warning))
                            proof.put("unknownIsNotEnded",true)
                        }
                        val series=requireNotNull(data.series.firstOrNull { it.metric==metric })
                        when(case) {
                            "missing-samples"->check(raw.isEmpty() && series.current.isEmpty() && data.observedThroughMs==null)
                            "sample-gap"->{
                                check(series.current.size==2 && series.current[0].last().elapsedMs==3000L && series.current[1].first().elapsedMs==8000L)
                                check(data.waterResetsMs.isEmpty())
                            }
                            "water-reset"->{
                                check(data.waterResetsMs==listOf(15000L) && series.current.size==2 && series.current[0].last().elapsedMs==14000L && series.current[1].first().elapsedMs==15000L)
                            }
                        }
                        val paths=(0 until canvas.length()).map(canvas::getJSONObject).filter {
                            it.optString("operation")=="path" && it.optString("metric")==metric.name && !it.optBoolean("reference") }
                        check(paths.size==series.current.size) { "M5 actual Canvas paths must preserve missing/reset/gap segments: $page/$case" }
                        paths.zip(series.current).forEach { (path,segment) -> check(path.getJSONArray("verticesPx").length()==segment.size) }
                        proof.put("actualRawSamples",pointRecords(raw)).put("metric",metric.name)
                            .put("actualProjectedSegments",JSONArray(series.current.map { segment -> JSONArray(segment.map { it.elapsedMs }) }))
                            .put("actualWaterResetTimesMs",JSONArray(data.waterResetsMs)).put("actualCanvasCurrentMetricPathCount",paths.size)
                            .put("actualCanvasCurrentMetricVertexCounts",JSONArray(paths.map { it.getJSONArray("verticesPx").length() }))
                            .put("noServiceOrClockOverride",services().isEmpty() && MobileMonotonicClock.mockOwnerIdentity()==null)
                            .put("singleReadOnlyHistoryRootService",page=="history" && scope.readOnlyHistoryRootService())
                    }
                    when(page) {
                        "history"->historyPreviewReachability(activity,scope,caseDirectory,source.notes,expected.isEmpty())
                        "history-detail"->detailReachability(activity,scope,caseDirectory)
                        else->{
                            val warning=comparisonReachability(activity,scope,caseDirectory)
                            if(case=="unknown-observation") proof.put("unknownWarning",requireNotNull(warning))
                        }
                    }
                    scope.closeActivities()
                    check(scope.journal.exportJson()==journalBefore && scope.history.entries==historyBefore)
                    proof.put("readOnlyModelsUnchanged",true).put("status","PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE")
                } catch(error: Throwable) {
                    caseFailure=error;proof.put("status","FAIL").put("failure",error.stackTraceToString()); throw error
                } finally {
                    try { WindowProofStreamingWriter.writeStrict(proof,File(caseDirectory,"case.json")); persist() }
                    catch(error: Throwable) {
                        if(caseFailure==null)throw error
                        if(caseFailure!==error)caseFailure!!.addSuppressed(error)
                    }
                }
            }
            summary.put("completed",true).put("actualAdditionalActivityCaptures",entries.length()).put("mainConfigurationCountContribution",0)
            return summary
        } catch(error: Throwable) { primaryFailure=error;throw error }
        finally {
            try {persist()} catch(error: Throwable) {
                if(primaryFailure==null)throw error
                if(primaryFailure!==error)primaryFailure!!.addSuppressed(error)
            }
        }
    }
    /** Dedicated real HistoryDetail route; does not reinterpret the fixed M5 matrix. */
    fun runHistoryC(arguments: Bundle) {
        check(BuildConfig.MOCK_MODE && context.packageName=="io.openhoyi.mobile.mock")
        check(arguments.getString("disposableCiEmulator")=="true" && arguments.getString("freshProcessVerified")=="true")
        check(Build.HARDWARE in setOf("ranchu","goldfish") && Build.VERSION.SDK_INT>=34)
        val source=requireNotNull(arguments.getString("sourceSha"));check(source.matches(Regex("[0-9a-f]{40}")))
        val case=requireNotNull(arguments.getString("historyCase"));check(case.matches(Regex("[a-z0-9-]+")))
        val font=AppFontSize.restore(arguments.getString("appFontSize"))
        check(font.key==arguments.getString("appFontSize"))
        val theme=requireNotNull(arguments.getString("sampleTheme"));check(theme in setOf("light","dark"))
        val evidenceRun=requireNotNull(arguments.getString("evidenceRun"));check(evidenceRun.matches(Regex("[0-9]+-[0-9]+")))
        val directory=File(context.getExternalFilesDir(null),"history-detail-c/$source/$evidenceRun/$case").apply {check(isDirectory || mkdirs())}
        val typography=context.getSharedPreferences("app_typography",Context.MODE_PRIVATE)
        val oldTypography=typography.all.toMap();val oldSize=app.fontSizePreferences.current
        val report=JSONObject().put("sourceSha",source).put("apkSha256",arguments.getString("apkSha"))
            .put("case",case).put("evidenceRun",evidenceRun).put("actualApkSha256",sha(File(context.applicationInfo.sourceDir)))
            .put("actualTestApkSha256",sha(File(test.context.applicationInfo.sourceDir))).put("syntheticFixtures",true).put("hardwareAcceptance",false)
            .put("visualAcceptance","ASTRA_PENDING").put("requestedAppFont",font.key)
        var scope:Scope?=null;var failure:Throwable?=null
        try {
            main {check(app.fontSizePreferences.select(font)!=AppFontSizePreference.Selection.SAVE_FAILED)}
            val active=Scope(directory,"history-detail");scope=active
            active.prepare(shortUnknownSamples=arguments.getString("checkSpecial")=="true")
            active.install(theme=="dark")
            File(directory,"fixture.json").writeText(active.fixture.toString(2))
            fun verify(id:String,label:String) {
                val expected=active.expectedSamples(id)
                fun checkLayout(page:Activity,folder:File, expectedSamples:List<ShotPoint> = expected) {
                val chart=requireNotNull(root(page).findViewWithTag<ShotChartView>("product/history/chart"))
                val plot=requireNotNull(chart.findViewWithTag<View>("chart-plot"))
                val operations=(0 until chart.visualEvidence.length()).map {chart.visualEvidence.getJSONObject(it)}
                val axis=operations.filter {it.optString("operation")=="text" && it.optString("role")=="axis-unit"}
                val names=mapOf(ChartMetric.TEMPERATURE to R.string.task_chart_temperature, ChartMetric.PRESSURE to R.string.task_chart_pressure,
                    ChartMetric.FLOW to R.string.task_chart_flow,ChartMetric.WATER to R.string.task_chart_water)
                if(expectedSamples.isNotEmpty()) for((metric,name) in names) {
                    val expectedTitle=page.getString(name)+" · "+if(metric==ChartMetric.WATER) "mL" else metric.unit
                    check(axis.filter {it.optString("metric")==metric.name}.joinToString("") {it.getString("text")}==expectedTitle)
                }
                for(text in operations.filter {it.optString("operation")=="text"}) {
                    val box=text.getJSONArray("glyphBoundsPx")
                    check(box.getDouble(0)>=0 && box.getDouble(1)>=0 && box.getDouble(2)<=plot.width && box.getDouble(3)<=plot.height)
                }
                if(expectedSamples.isNotEmpty()) {
                    val timeTicks=operations.filter {it.optString("operation")=="text" && it.optString("role")=="time-tick"}
                    val projection=requireNotNull(operations.firstOrNull {it.optString("operation")=="plot"})
                    val timeEnd=projection.getLong("projectionTimeEndMs")
                    val observedThrough=expectedSamples.last().elapsedMs
                    val overlay=chart.getChildAt(0) as ExtractionOverlayView
                    val initialTime=if(field(overlay,"fixedAxes")==true)
                        (field(overlay,"fixedInitialTimeSeconds") as Int)*1_000L else 10_000L
                    check(timeEnd==maxOf(initialTime,observedThrough)) {
                        "Standalone history must retain its original timeline, including the 10 s adaptive minimum"
                    }
                    check(projection.getLong("observedThroughMs")==observedThrough)
                    val endLabel=String.format(java.util.Locale.ROOT,"%.1f s",ChartAxisScale.timeAxis(timeEnd,roundUp=false).endMs/1000.0)
                    check(timeTicks.size>=2 && timeTicks.any {it.getString("text")=="0"} &&
                        timeTicks.any {it.getString("text")==endLabel}) { "History C requires real start/end time labels with seconds unit" }
                }
                val canvas=operations.firstOrNull {it.optString("operation")=="plot"}
                if(canvas!=null) main {
                    val origin=IntArray(2);plot.getLocationOnScreen(origin)
                    val plotTop=origin[1]+canvas.getJSONArray("boundsPx").getDouble(1)
                    for(metric in liveMetrics) {
                        val button=requireNotNull(chart.findViewWithTag<Button>("chart-metric:$metric"))
                        val position=IntArray(2);button.getLocationOnScreen(position)
                        check(position[1]+button.height<=plotTop+1) { "Legend must remain above the real plot" }
                        val touch=android.graphics.RectF(position[0].toFloat(),position[1].toFloat(),(position[0]+button.width).toFloat(),(position[1]+button.height).toFloat())
                        for(caption in axis) {
                            val glyph=caption.getJSONArray("glyphBoundsPx")
                            val ink=android.graphics.RectF(origin[0]+glyph.getDouble(0).toFloat(),origin[1]+glyph.getDouble(1).toFloat(),origin[0]+glyph.getDouble(2).toFloat(),origin[1]+glyph.getDouble(3).toFloat())
                            check(!android.graphics.RectF.intersects(touch,ink)) { "Native legend touch area overlaps an axis title" }
                        }
                    }
                }
                if(canvas!=null) {
                    val box=canvas.getJSONArray("boundsPx")
                    check(box.getDouble(3)-box.getDouble(1)>=160*page.resources.displayMetrics.density)
                    main {plot.requestRectangleOnScreen(Rect(0,box.getDouble(1).toInt(),plot.width,
                        kotlin.math.ceil(box.getDouble(1)+160*page.resources.displayMetrics.density).toInt()),true)}
                    frames.committedFrame(root(page))
                    val focused=capture(page,File(folder,"plot-reachable"))
                    main {requireStandaloneHistoryPlot(page,File(folder,"plot-reachable"),focused.target.getJSONObject("standaloneHistoryPlot"),expectedSamples.isEmpty())}
                } else check(expectedSamples.isEmpty())
                val controls=liveMetrics.map {requireNotNull(chart.findViewWithTag<Button>("chart-metric:$it"))}+
                    listOfNotNull(root(page).findViewWithTag<Button>("product/history/review"),root(page).findViewWithTag<Button>("product/history/details"),root(page).findViewWithTag<Button>("product/history/compare"))
                controls.forEachIndexed {index,button ->
                    main {button.requestRectangleOnScreen(Rect(0,0,button.width,button.height),true)}
                    frames.committedFrame(root(page))
                    main {check(historyVisibility(button).getBoolean("complete"));check(button.width>=HoyiUi.dp(page,48) && button.height>=HoyiUi.dp(page,48))
                        LanguageUiLayoutChecks.textFits(button,"History C $case/$label")
                        if(button.tag.toString().startsWith("chart-metric:")) {
                            val body=(button.parent as android.widget.FrameLayout).getChildAt(0)
                            visibleTextViews(body).filter {it.text.isNotEmpty()}.forEach { text ->
                                check(historyVisibility(text).getBoolean("complete"));LanguageUiLayoutChecks.textFits(text,"History C actual readout $case/$label")
                            }
                        }}
                    capture(page,File(folder,"control-$index"))
                }
                }
                val page=start(HistoryDetailActivity::class.java) {it.putExtra("shotId",id)}
                active.captureHistoryRootService(page)
                await("History C asynchronous reader") {
                    val chart=root(page).findViewWithTag<ShotChartView>("product/history/chart")
                    chart!=null && chart.points==expected && root(page).findViewWithTag<TextView>("product/history/chart-status")
                        ?.text?.toString()!=page.getString(R.string.history_loading_samples)
                }
                check(app.fontSizePreferences.current==font)
                val config=page.resources.configuration
                check((config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==
                    if(theme=="dark") android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO)
                check(config.fontScale==font.scale && config.densityDpi==requireNotNull(arguments.getString("expectedDensity")).toInt())
                val bounds=page.windowManager.currentWindowMetrics.bounds
                check(bounds.width()==requireNotNull(arguments.getString("expectedWidth")).toInt() &&
                    bounds.height()==requireNotNull(arguments.getString("expectedHeight")).toInt())
                val folder=File(directory,label).apply {mkdirs()}
                if (label=="main") main {
                    val review=requireNotNull(root(page).findViewWithTag<Button>("product/history/ai-review"))
                    check(review.isEnabled && historyVisibility(review).getBoolean("complete"))
                    LanguageUiLayoutChecks.textFits(review,"full-screen history AI review")
                }
                val initial=capture(page,folder)
                report.put(label,JSONObject().put("actualAppFont",app.fontSizePreferences.current.key).put("actualAppFontScale",config.fontScale)
                    .put("densityDpi",config.densityDpi).put("windowBoundsPx",rect(bounds)).put("multiWindow",page.isInMultiWindowMode)
                    .put("window",initial.target).put("initialProof",initial.proof))
                checkLayout(page,folder)
                fun requireNotice(tag:String, expectedText:String, evidence:String) {
                    val notice=requireNotNull(root(page).findViewWithTag<TextView>(tag))
                    main { check(notice.visibility==View.VISIBLE && notice.text.toString().contains(expectedText))
                        notice.requestRectangleOnScreen(Rect(0,0,notice.width,notice.height),true) }
                    frames.committedFrame(root(page))
                    main { check(historyVisibility(notice).getBoolean("complete")); LanguageUiLayoutChecks.textFits(notice,"History C warning $label") }
                    capture(page,File(folder,evidence))
                }
                if(label=="unknown") requireNotice("product/history/chart-status",page.getString(R.string.history_samples_partial,expected.size.toString()),"partial-visible")
                if(label=="gap" || label=="reset") requireNotice("product/history/chart-explanation",
                    page.getString(if(label=="gap") R.string.task_chart_gap else R.string.task_chart_water_reset),"anomaly-visible")
                if(label=="journal-failure") requireNotice("product/history/journal-status",page.getString(R.string.journal_unavailable),"journal-failure-visible")
                if(label=="main" && arguments.getString("checkSpecial")=="true") {
                    val chart=requireNotNull(root(page).findViewWithTag<ShotChartView>("product/history/chart"))
                    val overlay=chart.getChildAt(0) as ExtractionOverlayView
                    val oldFixed=field(overlay,"fixedAxes") as Boolean
                    val overflowSamples=expected+expected.last().copy(elapsedMs=expected.last().elapsedMs+1000,
                        pressureTenthsBar=160, brewing=true)
                    try {
                        main {write(overlay,"fixedAxes",true);chart.points=overflowSamples}
                        frames.committedFrame(root(page))
                        requireNotice("product/extraction/fixed-axis-notice",page.getString(R.string.task_chart_pressure),"fixed-overflow-visible")
                        checkLayout(page,File(folder,"fixed-overflow-visible"),overflowSamples)
                    } finally { main {write(overlay,"fixedAxes",oldFixed);chart.points=expected}; frames.committedFrame(root(page)) }
                }
                if(label=="main" && arguments.getString("checkDetails")=="true") detailReachability(page,active,File(folder,"details").apply {mkdirs()},coordinateTap=true)
                if(label=="unknown") main {check(requireNotNull(root(page).findViewWithTag<TextView>("product/history/warning")).text==page.getString(R.string.history_unknown_warning))}
                if(label=="empty") main {check(root(page).findViewWithTag<TextView>("product/history/chart-status").text==page.getString(R.string.history_no_samples))}
                if(label=="main" && arguments.getString("taskResize")=="true") {
                    fun shell(command:String)=android.os.ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command)).bufferedReader().use {it.readText()}
                    val resize=JSONObject().put("status","BLOCKED_REAL_TASK_RESIZE_UNSUPPORTED")
                    report.put("taskResize",resize)
                    // AOSP API34 PRIVATE options key, instrumentation only: bounds alone do not request freeform.
                    check(Build.VERSION.SDK_INT==34) { "Private windowing-mode option is verified only for API34" }
                    val requestedBounds=Rect(60,60,860,840)
                    val launchOptions=android.app.ActivityOptions.makeBasic().setLaunchBounds(requestedBounds).toBundle()
                    launchOptions.putInt("android.activity.windowingMode",5)
                    resize.put("requestedWindowingMode",launchOptions.getInt("android.activity.windowingMode"))
                        .put("requestedBounds",rect(requestedBounds)).put("sdkInt",Build.VERSION.SDK_INT)
                        .put("featureFreeform",context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT))
                        .put("featurePip",context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE))
                    val launch=Intent(context,HistoryDetailActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK).putExtra("shotId",id)
                    val floating=test.startActivitySync(launch,launchOptions)
                    main {resize.put("launchTaskId",floating.taskId).put("actualBounds",rect(floating.windowManager.currentWindowMetrics.bounds))
                        .put("actualMultiWindow",floating.isInMultiWindowMode).put("actualPip",floating.isInPictureInPictureMode)}
                    await("freeform Activity laid out") {floating.hasWindowFocus() && root(floating).isLaidOut && !root(floating).isLayoutRequested}
                    chartReady(floating)
                    main {resize.put("actualBounds",rect(floating.windowManager.currentWindowMetrics.bounds))
                        .put("actualMultiWindow",floating.isInMultiWindowMode).put("actualPip",floating.isInPictureInPictureMode)}
                    check(floating.isInMultiWindowMode) { "BLOCKED: requested freeform not observed; platform support is not determined" }
                    val task=floating.taskId
                    fun current()=requireNotNull(active.activeActivity()).also {check(it.taskId==task && it is HistoryDetailActivity)}
                    val original=Rect(floating.windowManager.currentWindowMetrics.bounds);val originalMode=floating.isInMultiWindowMode
                    resize.put("taskId",task).put("beforeBounds",rect(original)).put("beforeMultiWindow",originalMode)
                    try {
                        resize.put("commandOutput",shell("am task resize $task 80 80 780 700"))
                        await("actual task resize and current Activity") {
                            val actual=active.activeActivity()
                            actual!=null && actual.taskId==task && actual.isInMultiWindowMode && actual.windowManager.currentWindowMetrics.bounds!=original &&
                                root(actual).isLaidOut && !root(actual).isLayoutRequested && actual.hasWindowFocus()
                        }
                        val actual=current();chartReady(actual)
                        resize.put("afterBounds",rect(actual.windowManager.currentWindowMetrics.bounds)).put("afterMultiWindow",actual.isInMultiWindowMode)
                        capture(actual,File(folder,"real-task-resized"));checkLayout(actual,File(folder,"real-task-resized"))
                    } finally {
                        resize.put("restoreOutput",shell("am task resize $task ${original.left} ${original.top} ${original.right} ${original.bottom}"))
                        await("real task bounds and mode restored") {val actual=active.activeActivity();actual!=null && actual.taskId==task &&
                            actual.windowManager.currentWindowMetrics.bounds==original && actual.isInMultiWindowMode==originalMode && !root(actual).isLayoutRequested}
                        val restored=current();chartReady(restored)
                        resize.put("restoredBounds",rect(restored.windowManager.currentWindowMetrics.bounds)).put("restoredMultiWindow",restored.isInMultiWindowMode)
                        capture(restored,File(folder,"real-task-restored"));checkLayout(restored,File(folder,"real-task-restored"))
                    }
                    resize.put("status","PASS_REAL_TASK_RESIZE")
                }
                active.closeActivities()
            }
            verify(active.firstId,"main")
            if(arguments.getString("checkSpecial")=="true") {
                verify(active.historySpecialIds.getValue("unknown-observation"),"unknown")
                verify(active.historySpecialIds.getValue("missing-samples"),"empty")
                verify(active.historySpecialIds.getValue("sample-gap"),"gap")
                verify(active.historySpecialIds.getValue("water-reset"),"reset")
                main {write(app,"journalObservationFailure",IllegalStateException("History C synthetic journal failure"))}
                try {verify(active.firstId,"journal-failure")}
                finally {main {write(app,"journalObservationFailure",null)}}
            }
            check(active.readOnlyHistoryRootService())
            if(case=="tablet-dark-medium") {
                scope=null
                active.cleanup()
                val collectionDirectory=File(directory,"collection").apply {check(mkdirs())}
                val collectionScope=Scope(collectionDirectory,"history")
                scope=collectionScope
                collectionScope.prepare(includeHistoryYield = true)
                collectionScope.install(dark=true)
                captureHistoryAiReview(collectionScope,collectionDirectory)
            }
            report.put("mechanicalStatus","PASS_NOT_VISUAL_ACCEPTANCE")
        } catch(error:Throwable) {failure=error;report.put("mechanicalStatus","FAIL").put("failure",error.stackTraceToString())}
        finally {
            try {scope?.cleanup()} catch(error:Throwable) {if(failure==null)failure=error else failure!!.addSuppressed(error)}
            try {main {check(app.fontSizePreferences.select(oldSize)!=AppFontSizePreference.Selection.SAVE_FAILED)
                restoreMockPreferences(typography,oldTypography);check(typography.all==oldTypography && app.fontSizePreferences.current==oldSize)}}
            catch(error:Throwable) {if(failure==null)failure=error else failure!!.addSuppressed(error)}
            report.put("overallStatus",if(failure==null) "PASS_MECHANICAL_ONLY" else "FAIL")
            report.put("fileSha256",JSONObject(directory.walkTopDown().filter {it.isFile && it.name!="manifest.json"}.associate {it.relativeTo(directory).path to sha(it)}))
            WindowProofStreamingWriter.writeStrict(report,File(directory,"manifest.json"))
        }
        failure?.let {throw it}
    }

    private fun captureHistoryAiReview(scope: Scope, directory: File) {
        val activity=MainPageTestHost.launch(test,TaskDestination.HISTORY).activity
        scope.captureHistoryRootService(activity)
        assertInitialHistoryPreview(activity,journalSource=false)
        main {check((list(activity).getItemAtPosition(0) as ShotHistory.Entry).id!=scope.firstId)}
        selectHistory(activity,scope.firstId)
        val content=root(activity)
        val header=content.findViewWithTag<View>("product/history/sources")
        check(header.findViewWithTag<View>("product/history/ai-review")==null)
        val previewHeader=content.findViewWithTag<View>("product/history/preview-header")
        val review=requireNotNull(previewHeader.findViewWithTag<Button>("product/history/ai-review"))
        val compare=requireNotNull(previewHeader.findViewWithTag<Button>("product/history/compare"))
        val more=requireNotNull(previewHeader.findViewWithTag<View>("product/history/more"))
        val chart=content.findViewWithTag<ShotChartView>("product/history/chart")
        val samples=scope.expectedSamples(scope.firstId)
        check(samples.isNotEmpty())
        await("selected non-latest curve loaded") {chart.points==samples}
        val capture=frames.screenshot(activity,content,File(directory,"window.png")) {
            val actions = requireHistoryShotActionGroup(activity, previewHeader)
            val personalReviewBounds = historyVisibility(requireNotNull(previewHeader.findViewWithTag<Button>("product/history/review")))
            val reviewBounds=historyVisibility(review)
            val compareBounds=historyVisibility(compare)
            val moreBounds=historyVisibility(more)
            check(review.isEnabled && review.text==activity.getString(R.string.completion_card_review))
            val colors=TaskProductVisualStyle(activity)
            check(review.currentTextColor==colors.onPrimary && compare.currentTextColor==colors.accent)
            check(actions.all { it.background.current is android.graphics.drawable.RippleDrawable })
            check(listOf(reviewBounds, compareBounds, personalReviewBounds, moreBounds).all { it.getBoolean("complete") })
            val legend=requireNotNull(chart.findViewWithTag<View>("product/history/chart-legend"))
            val legendButtons=nodes(legend).filterIsInstance<Button>()
            check(legendButtons.map {it.tag}==listOf("chart-metric:PRESSURE","chart-metric:WATER",
                "chart-metric:WEIGHT","chart-metric:TEMPERATURE","chart-metric:YIELD"))
            check(legendButtons.map {it.top}.distinct().size==1 && legendButtons.all {it.lineCount==1 && it.height>=HoyiUi.dp(activity,48)})
            check(chart.points==samples)
            val visiblePlotDp=requireNotNull(embeddedHistoryEvidence(activity)).getDouble("initialVisiblePlotHeightDp")
            check(visiblePlotDp>=160.0)
            JSONObject().put("selectedShot",scope.firstId).put("samples",chart.points.size)
                .put("review",reviewBounds).put("compare",compareBounds).put("personalReview",personalReviewBounds).put("more",moreBounds)
                .put("legend",JSONArray(legendButtons.map(::historyVisibility))).put("visiblePlotDp",visiblePlotDp)
        }
        WindowProofStreamingWriter.writeStrict(capture.target,File(directory,"geometry.json"))
        val position=capture.target.getJSONObject("review").getJSONArray("rectPx")
        val x=(position.getInt(0)+position.getInt(2))/2f
        val y=(position.getInt(1)+position.getInt(3))/2f
        check(AiKeyStore(context).status()==AiKeyStatus.MISSING) { "History review fixture requires empty credentials" }
        val down=SystemClock.uptimeMillis()
        listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP).forEach { action ->
            val event=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0)
            event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
            try {check(test.uiAutomation.injectInputEvent(event,true))} finally {event.recycle()}
        }
        await("history review opens the missing-key prompt") {
            focusedJournalDialog(activity)?.findViewById<TextView>(android.R.id.message)
                ?.text==activity.getString(R.string.ai_key_missing)
        }
        main {requireNotNull(focusedJournalDialog(activity)).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()}
        await("history selection and focus survive cancellation") {
            activity.hasWindowFocus() && content.findViewWithTag<ShotChartView>("product/history/chart")===chart && chart.points==samples
        }
        val detailLink=requireNotNull(content.findViewWithTag<Button>("product/history/full-page"))
        val viewport=requireNotNull(content.findViewWithTag<ScrollView>("product/history/preview-scroll"))
        main { detailLink.requestRectangleOnScreen(Rect(0,0,detailLink.width,detailLink.height),true) }
        val previewScroll=historyMainValue { viewport.scrollY }
        main {
            check(historyVisibility(detailLink).getBoolean("complete"))
            check(detailLink.performClick())
        }
        var detail:HistoryDetailActivity?=null
        await("full detail opens the selected shot") {
            (scope.activeActivity() as? HistoryDetailActivity)?.let { page ->
                detail=page
                page.hasWindowFocus() && page.intent.getStringExtra("shotId")==scope.firstId &&
                    root(page).findViewWithTag<ShotChartView>("product/history/chart")?.points==samples
            } ?: false
        }
        main { requireNotNull(detail).onBackPressedDispatcher.onBackPressed() }
        await("native Back returns to the selected shot") {
            activity.hasWindowFocus() && activity.findViewById<View>(android.R.id.content)
                .findViewWithTag<View>("history-selection-${scope.firstId}") != null &&
                root(activity).findViewWithTag<ScrollView>("product/history/preview-scroll")?.scrollY==previewScroll
        }
        scope.closeActivities()
    }

    /** Finished-shot geometry proof: inject presentation changes only, never call a provider. */
    fun runShotReviewLayout(arguments: Bundle) {
        check(BuildConfig.MOCK_MODE && context.packageName == "io.openhoyi.mobile.mock")
        check(arguments.getString("disposableCiEmulator") == "true" &&
            Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= 34)
        val sha = requireNotNull(arguments.getString("sourceSha"))
        check(sha.matches(Regex("[0-9a-f]{40}")))
        val directory = File(requireNotNull(context.getExternalFilesDir(null)),
            "shot-review-layout/$sha").apply { check(isDirectory || mkdirs()) }
        val scope = Scope(directory, "extraction")
        try {
            scope.prepare()
            scope.install(arguments.getString("sampleTheme") == "dark")
            val owner = scope.beginScenarioService("STARTING")
            val activity = start(ExtractionActivity::class.java) as MainActivity
            scope.startScenarioShot(owner, "STARTING")
            scope.completeScenarioStart(owner)
            await("observed running before finished geometry") { field(owner, "lastShotState") == ExtractionState.RUNNING }
            scope.offerScenarioFrame(owner, 1000, 10)
            scope.offerScenarioFrame(owner, 2000, 20)
            scope.advanceTo(5500)
            main {
                owner.offerMockExtractionFrame(scope.scenarioOwner(),
                    io.openhoyi.protocol.IdleTelemetry(9300, 13000, 0, 0, 0, 0, 8, 0, ByteFrame(byteArrayOf())))
            }
            val fragment = activity.supportFragmentManager.findFragmentByTag("extraction") as ExtractionFragment
            val liveTags = listOf("product/extraction/header", "product/extraction/chart-host",
                "product/extraction/chart", "product/extraction/scale-readout",
                "product/extraction/start", "product/extraction/chart-tools", "product/extraction/shortcuts")
            await("same real shown ended Mock shot") {
                owner.shotState == ExtractionState.ENDED_OBSERVED &&
                    field(owner, "lastShotState") == ExtractionState.ENDED_OBSERVED &&
                    root(activity).findViewWithTag<View>("product/extraction/start")?.isShown == true &&
                    !root(activity).isLayoutRequested
            }
            val control = field(fragment, "automaticReview") as ShotReviewToolEntry
            val shot = requireNotNull(owner.chartTraceIdentity)
            fun geometry(): Map<String, List<Int>> = liveTags.associateWith { tag ->
                val view = requireNotNull(root(activity).findViewWithTag<View>(tag)) { tag }
                val origin = IntArray(2)
                view.getLocationOnScreen(origin)
                check(view.isShown && view.width > 0 && view.height > 0) { tag }
                listOf(origin[0], origin[1], view.width, view.height)
            }
            lateinit var baseline: Map<String, List<Int>>
            main { baseline = geometry() }
            val sample = listOf("Stable phase: " + "pressure tracking was steady. ".repeat(4),
                "Trend: " + "only localized deviations can be inferred. ".repeat(4),
                "Next cup: measure beverage weight once, keeping all other inputs unchanged.").joinToString("\n")
            val states = listOf(null, ShotReviewResult(ShotReviewStatus.PENDING),
                ShotReviewResult(ShotReviewStatus.READY, sample), ShotReviewResult(ShotReviewStatus.FAILED),
                ShotReviewResult(ShotReviewStatus.UNKNOWN), null)
            fun screenshot(name: String) {
                val bitmap = requireNotNull(test.uiAutomation.takeScreenshot())
                try {
                    File(directory, "$name.png").outputStream().use {
                        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
            }
            val frames = NativeWindowFrameEvidence(test)
            states.forEachIndexed { index, state ->
                main { control.present(state) }
                frames.committedFrame(root(activity))
                when (index) {
                    0 -> screenshot("none")
                    1 -> screenshot("pending")
                    2 -> screenshot("ready")
                }
                main {
                    check(owner.chartTraceIdentity == shot && owner.shotState == ExtractionState.ENDED_OBSERVED)
                    check(geometry() == baseline) { "Review ${state?.status} shifted the same finished shot" }
                    val tool = root(activity).findViewWithTag<View>("product/extraction/chart-tools")
                    check(androidx.core.view.ViewCompat.getStateDescription(tool)?.toString() ==
                        state?.let { activity.getString(it.status.message()) })
                    check(field(fragment, "automaticReviewDialog") == null)
                }
            }
            val alarmText = field(fragment, "alarmStatus") as TextView
            // A render commit uses real time; the frozen Mock clock needs a new telemetry timestamp.
            scope.advanceTo(5600)
            main {
                control.present(ShotReviewResult(ShotReviewStatus.READY, sample))
                owner.offerMockExtractionFrame(scope.scenarioOwner(),
                    io.openhoyi.protocol.IdleTelemetry(9300, 13000, 0, 0, 0, 1, 8, 0, ByteFrame(byteArrayOf())))
            }
            await("blocking alarm retains its existing priority beside the ready review") {
                val tool = root(activity).findViewWithTag<View>("product/extraction/chart-tools")
                val alarm = alarmText.text.toString().lineSequence().first()
                owner.chartTraceIdentity == shot && alarm.isNotBlank() &&
                    tool.contentDescription?.toString()?.endsWith(alarm) == true &&
                    androidx.core.view.ViewCompat.getStateDescription(tool)?.toString() == activity.getString(R.string.shot_review_open)
            }
            frames.committedFrame(root(activity))
            screenshot("ready-with-critical-alarm")
            main {
                check(root(activity).findViewWithTag<View>("product/extraction/chart-tools").performClick())
            }
            await("review action reachable through unchanged Tools") {
                val tools = field(fragment, "toolsDialog") as? AlertDialog
                tools?.window?.decorView?.findViewWithTag<TextView>("product/extraction/automatic-shot-review")
                    ?.let { it.isShown && it.isEnabled && it.text == activity.getString(R.string.shot_review_open) } == true
            }
            main {
                val tools = requireNotNull(field(fragment, "toolsDialog") as? AlertDialog)
                val content = requireNotNull(tools.window).decorView
                val menuReview = requireNotNull(content.findViewWithTag<View>("product/extraction/automatic-shot-review"))
                val status = requireNotNull(content.findViewWithTag<View>("product/extraction/tool/status"))
                val body = menuReview.parent as ViewGroup
                check(status.parent === body && body.indexOfChild(status) < body.indexOfChild(menuReview))
                check(menuReview.performClick())
            }
            await("explicitly opened all review text") {
                val dialog = field(fragment, "automaticReviewDialog") as? AlertDialog
                dialog?.window?.decorView?.findViewWithTag<TextView>("product/extraction/ai-feedback-details")
                    ?.text?.toString() == sample
            }
            screenshot("details")
            File(directory, "proof.json").writeText(JSONObject().put("sourceSha",sha)
                .put("widthDp",activity.resources.configuration.screenWidthDp)
                .put("heightDp",activity.resources.configuration.screenHeightDp)
                .put("fontScale",activity.resources.configuration.fontScale)
                .put("stateVariants",5).put("sameFinishedShot",true).put("identicalScreenBounds", JSONObject(baseline))
                .put("reviewExplicitlyOpened",true).put("statusBeforeReview",true).put("realProviderCalls",0).toString(2))
        } finally { scope.cleanup() }
    }

    fun run(arguments: Bundle): Int {
        check(BuildConfig.MOCK_MODE && context.packageName=="io.openhoyi.mobile.mock")
        check(arguments.getString("disposableCiEmulator")=="true" && arguments.getString("freshProcessVerified")=="true")
        check(Build.HARDWARE in setOf("ranchu","goldfish") && Build.VERSION.SDK_INT>=34)
        val page=requireNotNull(arguments.getString("extractionHistoryPage")); check(page in setOf("extraction","history","history-detail","comparison"))
        val source=requireNotNull(arguments.getString("sourceSha")); check(source.matches(Regex("[0-9a-f]{40}")))
        val theme=requireNotNull(arguments.getString("sampleTheme")); check(theme in setOf("light","dark"))
        val scale=requireNotNull(arguments.getString("expectedFontScale")).toFloat(); check(scale in setOf(1f,1.3f))
        val profile="tablet-user-landscape-$theme-font-$scale"
        val directory=File(requireNotNull(context.getExternalFilesDir(null)),"extraction-history-visual-migration/$source/$profile/$page").apply { check(isDirectory || mkdirs()) }
        val reference=when(page) {
            "extraction"->"dab980016ff32a5134e1d6ac767c0afad7b2edc1aed741dbac8e5c7e5f9741f2"
            "history"->"f3b9d375ed73a445f9a00752c7a213ca79b1f8c69b7ac327af03062881384283"
            "history-detail"->"7eaaee545d1cf6b13402d210e49b71453d26f6aef47c6a4a876e9875574f5a6d"
            else->"7c7f43ebf4ce7508ab302c2aef75753e930dbde196c33b799e2d95c1d6832269" }
        check(arguments.getString("referencePngSha256")==reference)
        val manifest=JSONObject().put("sourceSha",source).put("sourceDirty",arguments.getString("sourceDirty"))
            .put("headSha",arguments.getString("headSha")).put("apkSha256",arguments.getString("apkSha"))
            .put("ciRun",arguments.getString("ciRun")).put("ciJob",arguments.getString("ciJob"))
            .put("referenceDesignPngSha256",reference).put("referenceIdentitySource","host_hash_of_committed_original_design_not_APK_asset")
            .put("profile",profile).put("page",page).put("realProductActivity",true).put("specimenOnly",false).put("visualAcceptance","ASTRA_PENDING")
            .put("pid",android.os.Process.myPid()).put("scopePolicy","M5_10Lazy_owned_samples_and_readers; no_Home_no_legacy_IO")
            .put("pendingSpecialCases",JSONArray(extractionPendingSpecialCases))
        var scope: Scope?=null; var failure: Throwable?=null
        try {
            main { localLineBoxReuseContract() }
            val active=Scope(directory,page); scope=active; active.prepare(); active.install(theme=="dark")
            if(page=="extraction") active.beginExtraction()
            File(directory,"fixture.json").writeText(active.fixture.toString(2))
            val activity=when(page) {
                "extraction"->start(ExtractionActivity::class.java)
                "history"->start(HistoryActivity::class.java).also {
                    assertInitialHistoryPreview(it, journalSource = false)
                    selectHistory(it,active.firstId)
                }
                "history-detail"->start(HistoryDetailActivity::class.java) { it.putExtra("shotId",active.firstId) }
                else->start(BrewComparisonActivity::class.java) { it.putExtra(BrewComparisonActivity.FIRST_SHOT_ID,active.firstId).putExtra(BrewComparisonActivity.SECOND_SHOT_ID,active.secondId) }
            }
            active.captureHistoryRootService(activity)
            if(page=="extraction") await("actual Extraction bound to the real running Mock owner") {
                val owner=field(activity,"service") as? MobileService
                owner!=null && owner.shotState==ExtractionState.RUNNING &&
                    (field(activity,"chart") as ExtractionOverlayView).points.lastOrNull()?.elapsedMs==24600L
            } else chartReady(activity)
            val captureStartedAtRealMs=SystemClock.elapsedRealtime()
            val captured=capture(activity,directory)
            val captureFinishedAtRealMs=SystemClock.elapsedRealtime()
            val image=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
            android.graphics.BitmapFactory.decodeFile(File(directory,"window.png").absolutePath,image)
            manifest.put("wholeWindowPngSizePx",JSONArray(listOf(image.outWidth,image.outHeight))).put("initialFrameSync",captured.proof)
            check(image.outWidth==2560 && image.outHeight==1600)
            val font=context.resources.openRawResource(R.font.noto_sans_sc_variable).use { input ->
                val digest=MessageDigest.getInstance("SHA-256"); val buffer=ByteArray(8192)
                while(true) { val count=input.read(buffer); if(count<0) break; digest.update(buffer,0,count) }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            check(font==TaskProductVisualStyle.FONT_SHA); manifest.put("fontSha256",font)
            main {
                val window=captured.target; manifest.put("window",window)
                if(page=="history")requireEmbeddedHistoryInitial(activity,directory,window.getJSONObject("embeddedHistoryPreview"),active.expectedSamples(active.firstId),emptyList())
                if(page=="history-detail")requireStandaloneHistoryPlot(activity,directory,window.getJSONObject("standaloneHistoryPlot"),false)
                val charts=window.getJSONArray("charts")
                val initialCharts=(0 until charts.length()).map(charts::getJSONObject).filter {
                    page!="comparison" || it.optString("metric")==ChartMetric.PRESSURE.name
                }
                check(initialCharts.isNotEmpty() && initialCharts.all { it.getJSONArray("canvasEvidence").length()>0 }) {
                    "M5 main page must retain a real readable actual-draw chart, not a short-height placeholder"
                }
                check(window.getDouble("fontScale").toFloat()==scale && window.getString("uiModeNightMeaning")==theme &&
                    window.getInt("densityDpi")==360 && window.getString("locale").startsWith("zh") && !window.getBoolean("imeVisible"))
            }
            when(page) {
                "extraction"->{active.verifyExtraction(activity,captureStartedAtRealMs,captureFinishedAtRealMs)
                    manifest.put("chartHeaderReachability",extractionChartHeaderReachability(activity,active,directory,captured))
                    extractionReachability(activity,directory)}
                "history"->{
                    historyPreviewReachability(activity, active, directory, requireNotNull(active.journal.find(active.firstId)).notes)
                    savedHistoryBusiness(activity,active,directory)
                }
                "history-detail"->detailReachability(activity,active,directory)
                else->{comparisonReachability(activity,active,directory);comparisonBusiness(activity,active,directory)}
            }
            manifest.put("layoutStatus","PASS_LAYOUT_ONLY_NOT_VISUAL_ACCEPTANCE")
            if(page=="extraction") {
                // Each special state owns a fresh scoped Service and Activity. The
                // reviewed RUNNING main case is fully cleaned before the first one.
                active.cleanup();scope=null
                manifest.put("isolationStatus","PASS_ISOLATION_ONLY")
                manifest.put("extractionSpecialStates",extractionSpecialStates(directory,theme,source,profile))
                    .put("completedSpecialCases",JSONArray(extractionPendingSpecialCases))
                    .put("pendingSpecialCases",JSONArray())
            } else {
                manifest.put("historySpecialStates",historySpecialStates(active,page,directory,manifest))
                    .put("pendingSpecialCases",JSONArray(historyPendingSpecialCases))
            }
        } catch(error: Throwable) {
            failure=error; manifest.put("layoutStatus","FAIL").put("failure",error.stackTraceToString())
            scope?.activeActivity()?.let { activity -> try { diagnostic(activity,File(directory,"failure-context")) } catch(secondary: Throwable) { error.addSuppressed(secondary) } }
        } finally {
            try { if(scope!=null) {scope.cleanup();manifest.put("isolationStatus","PASS_ISOLATION_ONLY")}
                else if(!manifest.has("isolationStatus"))manifest.put("isolationStatus","NOT_INSTALLED") }
            catch(error: Throwable) { manifest.put("isolationStatus","FAIL").put("cleanupFailure",error.stackTraceToString())
                if(failure==null) failure=error else failure!!.addSuppressed(error) }
            manifest.put("overallStatus",if(failure==null) "PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE" else "FAIL")
            failure?.let { manifest.put("failure",it.stackTraceToString()) }
            manifest.put("fileSha256",JSONObject(directory.walkTopDown().filter { it.isFile && it!=File(directory,"manifest.json") }.associate { it.relativeTo(directory).path to sha(it) }))
            try { WindowProofStreamingWriter.writeStrict(manifest,File(directory,"manifest.json")) }
            catch(error:Throwable) { if(failure==null) failure=error else failure!!.addSuppressed(error) }
        }
        failure?.let { throw it }; return 1
    }
}
