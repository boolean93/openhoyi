package io.openhoyi.mobile

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.session.ExtractionState
import io.openhoyi.trace.TraceStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** M7 real imported-data pages. Legal owned archives only; never a machine controller. */
internal class LegacyVisualMigrationChecks(private val test: Instrumentation) {
    private val context get() = test.targetContext
    private val app get() = context.applicationContext as MobileApplication
    private val frames = NativeWindowFrameEvidence(test)
    private fun main(action: () -> Unit) {
        var failure: Throwable? = null
        test.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
    private val readerNames=setOf("legacy-curve-list","legacy-curve-import","legacy-history-list","legacy-history-detail","legacy-history-import")
    private val ownedReaders=linkedSetOf<Thread>()
    private fun observeReaders() { ownedReaders.addAll(Thread.getAllStackTraces().keys.filter { it.isAlive && it.name in readerNames }) }
    private val readerDrainProofs=JSONArray()
    private class ToastLedger(private val page:String, private val profile:String) {
        private data class Event(val name:String,val elapsedNs:Long,val mainThread:Boolean) {
            fun json()=JSONObject().put("event",name).put("elapsedNs",elapsedNs).put("mainThread",mainThread)
        }
        private data class BoundToast(val sequence:Int,val identity:Int,val source:String,val operation:Int,
            val pid:Int,val duration:Int,val events:MutableList<Event> = mutableListOf()) {
            fun json()=JSONObject().put("observerSequence",sequence).put("objectIdentity",identity)
                .put("source",source).put("operationSequence",operation).put("pid",pid)
                .put("duration",if(duration==Toast.LENGTH_LONG) "LENGTH_LONG" else "UNEXPECTED_$duration")
                .put("events",JSONArray(events.map {it.json()}))
        }
        private data class Operation(val sequence:Int,val label:String,val source:String?,val pid:Int,
            val startedNs:Long,val deadlineNs:Long,val toasts:MutableList<BoundToast> = mutableListOf(),
            val hiddenSignal:CountDownLatch=CountDownLatch(1)) {
            fun json()=JSONObject().put("sequence",sequence).put("case",label).put("source",source ?: JSONObject.NULL)
                .put("pid",pid).put("startedNs",startedNs).put("deadlineNs",deadlineNs)
                .put("toasts",JSONArray(toasts.map {it.json()}))
        }
        private val operations=mutableListOf<Operation>()
        private val unattributed=mutableListOf<String>()
        private var current:Operation?=null
        private var nextToast=1
        var scopeClosed=false
            private set
        private val pid=android.os.Process.myPid()
        private fun event(name:String)=Event(name,SystemClock.elapsedRealtimeNanos(),Looper.myLooper()===Looper.getMainLooper())
        fun begin(label:String,cancelled:Boolean):Long {
            check(Looper.myLooper()===Looper.getMainLooper() && current==null && !scopeClosed)
            val started=SystemClock.elapsedRealtimeNanos()
            current=Operation(operations.size+1,label,if(cancelled)null else if(page=="curve") "legacy-curve-import" else "legacy-history-import",
                pid,started,started+10_000_000_000L).also(operations::add)
            return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(started)+10000
        }
        val observer: (Toast,String)->Unit = { toast,source ->
            val operation=current
            if(operation==null || Looper.myLooper()!==Looper.getMainLooper() || source!=operation.source ||
                operation.toasts.isNotEmpty() || toast.duration!=Toast.LENGTH_LONG) {
                unattributed.add("unexpected-bind:${operation?.label}:$source:${System.identityHashCode(toast)}")
                operation?.hiddenSignal?.countDown()
            } else {
                val bound=BoundToast(nextToast++,System.identityHashCode(toast),source,operation.sequence,pid,toast.duration)
                operation.toasts.add(bound)
                bound.events.add(event("show-request"))
                toast.addCallback(object:Toast.Callback() {
                    override fun onToastShown() {
                        bound.events.add(event("shown"))
                        if(bound.events.map {it.name}!=listOf("show-request","shown") ||
                            !bound.events.last().mainThread ||
                            bound.events.last().elapsedNs<=bound.events.first().elapsedNs ||
                            bound.events.last().elapsedNs>operation.deadlineNs) operation.hiddenSignal.countDown()
                    }
                    override fun onToastHidden() { bound.events.add(event("hidden"));operation.hiddenSignal.countDown() }
                })
            }
        }
        fun signal():CountDownLatch? {
            check(Looper.myLooper()===Looper.getMainLooper())
            return requireNotNull(current).takeIf {it.source!=null}?.hiddenSignal
        }
        fun pendingSignal(expected:CountDownLatch?):CountDownLatch? {
            check(Looper.myLooper()===Looper.getMainLooper())
            val operation=requireNotNull(current)
            check((operation.source==null && expected==null) ||
                (operation.source!=null && operation.hiddenSignal===expected)) {"M7 Toast operation signal ownership changed"}
            check(unattributed.isEmpty()) {"M7 unowned or duplicate Toast bind: $unattributed"}
            if(operation.source==null) {
                check(operation.toasts.isEmpty()) {"M7 cancelled import emitted Toast"}
                return null
            }
            check(operation.toasts.size<=1) {"M7 duplicate owned Toast"}
            operation.toasts.singleOrNull()?.let { bound ->
                check(bound.source==operation.source && bound.operation==operation.sequence &&
                    bound.pid==pid && bound.duration==Toast.LENGTH_LONG) {"M7 Toast owner or duration changed"}
                val events=bound.events
                check(events.map {it.name} in listOf(listOf("show-request"),listOf("show-request","shown"),
                    listOf("show-request","shown","hidden")) && events.all {it.mainThread &&
                    it.elapsedNs in operation.startedNs..operation.deadlineNs} &&
                    events.zipWithNext().all {(first,second)->first.elapsedNs<second.elapsedNs}) {
                    "M7 Toast callback order/thread/deadline invalid"}
            }
            return if(closed(operation)) null else operation.hiddenSignal
        }
        private fun closed(operation:Operation):Boolean {
            if(operation.source==null)return operation.toasts.isEmpty()
            if(operation.toasts.size!=1)return false
            val toast=operation.toasts.single();val events=toast.events
            return toast.source==operation.source && toast.operation==operation.sequence &&
                toast.pid==pid && toast.duration==Toast.LENGTH_LONG &&
                events.map {it.name}==listOf("show-request","shown","hidden") &&
                events.all {it.mainThread} && operation.startedNs<=events[0].elapsedNs &&
                events[0].elapsedNs<events[1].elapsedNs && events[1].elapsedNs<events[2].elapsedNs &&
                events[2].elapsedNs<=operation.deadlineNs
        }
        fun settled():Boolean {
            val operation=requireNotNull(current)
            if(unattributed.isNotEmpty())return false
            return closed(operation)
        }
        fun finish() { current=null }
        fun beforeMainReady():Boolean=current==null && operations.isEmpty() && unattributed.isEmpty()
        fun close() {
            check(current==null && unattributed.isEmpty() && operations.all(::closed)) {
                "M7 owned import Toast lifecycle remains open or unowned" }
            scopeClosed=true
        }
        fun json():JSONObject=JSONObject().put("claim","owned_import_toasts_ended").put("page",page).put("profile",profile)
            .put("pid",pid).put("scopeClosed",scopeClosed).put("unattributedEvents",JSONArray(unattributed))
            .put("pending",operations.sumOf { operation -> operation.toasts.count { toast ->
                toast.events.map {it.name}!=listOf("show-request","shown","hidden") } })
            .put("operations",JSONArray(operations.map {it.json()}))
    }
    private var toastLedger:ToastLedger?=null
    private var axisScope:Scope?=null
    private fun drainReaders(label:String="scope-cleanup", deadlineOverrideMs:Long?=null,
        pendingSignal:(()->CountDownLatch?)?=null, settled:()->Boolean={true}) {
        val started=deadlineOverrideMs?.minus(10000) ?: SystemClock.elapsedRealtime();val deadline=deadlineOverrideMs ?: started+10000
        val rounds=JSONArray();val proof=JSONObject().put("label",label).put("timeoutMs",10000).put("rounds",rounds)
        fun snapshot(threads:Collection<Thread>)=JSONArray(threads.map { thread -> JSONObject().put("id",thread.id)
            .put("name",thread.name).put("state",thread.state.name).put("alive",thread.isAlive) })
        fun live()=Thread.getAllStackTraces().keys.filter {it.isAlive && it.name in readerNames}
        var drained=false
        try {
            while(!drained && SystemClock.elapsedRealtime()<deadline) {
                observeReaders()
                val known=ownedReaders.toList();val priorIds=known.map {it.id}.toSet()
                val round=JSONObject().put("beforeJoin",snapshot(known)).put("elapsedBeforeJoinMs",SystemClock.elapsedRealtime()-started)
                rounds.put(round)
                known.filter {it.isAlive}.forEach {thread ->
                    val remaining=deadline-SystemClock.elapsedRealtime();check(remaining>0) {"M7 reader drain total budget exhausted: $label"}
                    thread.join(remaining)
                    check(!thread.isAlive && SystemClock.elapsedRealtime()<=deadline) {"M7 owned reader did not terminate within the original total budget: ${thread.name}/${thread.id}"}
                }
                var uiSettled=false
                var signal:CountDownLatch?=null
                // An import's main callback can start refresh's successor reader. Re-observe after this barrier.
                main {uiSettled=settled();signal=pendingSignal?.invoke()}
                observeReaders()
                val after=live()
                round.put("afterMainBarrier",snapshot(after)).put("newThreadIds",JSONArray(ownedReaders.filter {it.id !in priorIds}.map {it.id}))
                    .put("uiSettled",uiSettled).put("remainingMs",deadline-SystemClock.elapsedRealtime())
                val waitSignal=signal
                if(after.isEmpty() && !uiSettled && waitSignal!=null) {
                    val remaining=deadline-SystemClock.elapsedRealtime()
                    check(remaining>0) {"M7 Toast event wait exhausted original total budget: $label"}
                    val eventWait=JSONObject().put("startedElapsedMs",SystemClock.elapsedRealtime()-started)
                        .put("remainingBeforeWaitMs",remaining)
                    round.put("eventWait",eventWait)
                    val woke=waitSignal.await(remaining,TimeUnit.MILLISECONDS)
                    eventWait.put("returned",woke).put("endedElapsedMs",SystemClock.elapsedRealtime()-started)
                        .put("remainingAfterWaitMs",deadline-SystemClock.elapsedRealtime())
                    main {uiSettled=settled();pendingSignal?.invoke()}
                    observeReaders()
                    round.put("afterEventMainBarrier",snapshot(live())).put("afterEventUiSettled",uiSettled)
                    check(woke || SystemClock.elapsedRealtime()<deadline) {"M7 Toast hidden not observed in original total budget: $label"}
                    continue
                }
                if(after.isEmpty() && uiSettled) {
                    // Drain a completion posted by a reader that exited between the first barrier and observation.
                    main {uiSettled=settled()}
                    observeReaders()
                    val confirmed=live()
                    round.put("afterConfirmationBarrier",snapshot(confirmed)).put("confirmedUiSettled",uiSettled)
                    drained=confirmed.isEmpty() && uiSettled
                }
            }
            check(drained && SystemClock.elapsedRealtime()<=deadline) {"M7 reader/main-callback lifecycle did not settle in original 10s: $label"}
            check(Thread.getAllStackTraces().keys.none { it.isAlive && it.name in readerNames })
            val completed=SystemClock.elapsedRealtime();check(completed<=deadline) {"M7 final reader guard exceeded original total budget"}
            proof.put("status","PASS_DRAIN_ONLY").put("finalNoLiveReaderGuard",true).put("completionElapsedMs",completed-started)
        } catch(error:Throwable) {
            proof.put("status","FAIL").put("failure",error.stackTraceToString()).put("readersAtFailure",snapshot(live()))
            throw error
        } finally {
            proof.put("elapsedMs",SystemClock.elapsedRealtime()-started);readerDrainProofs.put(proof)
        }
    }
    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (true) {
            observeReaders()
            var ready = false; main { ready = condition() }
            if (ready && SystemClock.elapsedRealtime() <= deadline) return
            check(SystemClock.elapsedRealtime() < deadline) { "M7 timeout: $description" }
            test.waitForIdleSync()
            // Bounded condition polling, never an acceptance delay or retry of a failed assertion.
            SystemClock.sleep(20)
        }
    }
    private fun nodes(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()
    private fun root(activity: Activity): View = activity.findViewById(android.R.id.content)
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
    private fun businessDisk(): Map<String, String> {
        val data=File(context.applicationInfo.dataDir)
        return listOf(File(data,"files"),File(data,"shared_prefs"),File(data,"databases"),context.noBackupFilesDir)
            .distinctBy { it.canonicalPath }.flatMap { folder -> folder.walkTopDown().filter { it.isFile &&
                !(folder == File(data,"files") && it.parentFile == folder && it.name == "profileInstalled") &&
                !(folder.name=="shared_prefs" && it.name in setOf("appearance.xml","appearance.xml.bak")) }
                .map { it.canonicalPath to sha(it) }.toList() }.toMap()
    }
    private fun services(): List<String> = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
        .getRunningServices(100).filter { it.service.packageName == context.packageName }.map { it.service.className }
    private fun rect(value: Rect) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
    /** Keep raw hierarchy coordinates; derive a screen rect from measured origins, not clipped edges. */
    private fun visibility(view: View): JSONObject {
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
    private fun observation(view: View): JSONObject {
        val visible=visibility(view)
        val texts = nodes(view).filterIsInstance<TextView>().map { text ->
            val textVisibility=visibility(text)
            val layout = text.layout
            JSONObject().put("semanticId", text.tag).put("text", text.text.toString()).put("fullViewVisible", textVisibility.getBoolean("complete"))
                .put("visibility",textVisibility)
                .put("layoutPresent", layout != null).put("lineCount", layout?.lineCount ?: 0)
                .put("ellipsisCount", layout?.let { (0 until it.lineCount).sumOf(it::getEllipsisCount) } ?: JSONObject.NULL)
                .put("layoutHeightPx", layout?.height ?: JSONObject.NULL)
                .put("contentHeightPx", text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                .put("contentWidthPx", text.width - text.compoundPaddingLeft - text.compoundPaddingRight)
                .put("horizontalLayoutLines",layout?.let { actual -> JSONArray((0 until actual.lineCount).map { index ->
                    JSONObject().put("line",index).put("leftPx",actual.getLineLeft(index)).put("rightPx",actual.getLineRight(index))
                }) } ?: JSONObject.NULL)
        }
        return visible.put("semanticId",view.tag).put("textLineBoxes",JSONArray(texts))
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
    private inner class Scope(private val directory: File, private val page: String) {
        private val delegateNames = listOf("feedbackPreferences", "logs", "curves", "samples", "history", "customCurvesResult",
            "curveUsageResult", "beanInventoryResult", "beanPreparationResult", "journalStoreResult")
        private val legacyNames = listOf("legacyHistory", "legacyCurves")
        private val saved = linkedMapOf<String, Lazy<*>>()
        private val originalInitialized = linkedMapOf<String, Boolean>()
        private val legacy = linkedMapOf<String, Pair<Lazy<*>, Boolean>>()
        private var oldLanguage: Any? = null
        private var oldFailure: Any? = null
        private var oldToastObserver: ((Toast,String)->Unit)? = null
        private var toastObserverInstalled=false
        private val savedPrefs = linkedMapOf<String, Map<String, *>>()
        private var diskBefore = emptyMap<String, String>()
        private var profileInstallerMarkerBefore: String? = null
        private var whitePrefFileBefore = emptyMap<String, String>()
        private fun whitePrefFiles(): Map<String,String> = listOf("appearance.xml","appearance.xml.bak").mapNotNull { name ->
            File(File(context.applicationInfo.dataDir,"shared_prefs"),name).takeIf { it.isFile }?.let { name to sha(it) }
        }.toMap()
        private var installed = false
        private val ownedDirectory = File(context.cacheDir, "legacy-visual-${UUID.randomUUID()}")
        private val tracked = linkedSetOf<Activity>()
        private val destroyed = linkedSetOf<Activity>()
        private var rootService: MobileService? = null
        fun captureRootService(activity: Activity) {
            if(activity !is MainActivity) return
            await("legacy route single Main service bound") { activity.currentService?.running==true }
            main {
                val owner=requireNotNull(activity.currentService)
                check(rootService==null || rootService===owner)
                rootService=owner
                check(readOnlyService())
            }
        }
        fun readOnlyService(): Boolean {
            val owner=rootService ?: return services().isEmpty()
            val mock=field(owner,"mock") as? MockDeviceRuntime ?: return false
            return services()==listOf(MobileService::class.java.name) && owner.running &&
                owner.shotState==ExtractionState.IDLE && field(owner,"hub")==null && !owner.snapshot.scanning &&
                mock.lastSetting==null && !mock.scheduleChanged && !mock.tareChanged &&
                !mock.cupReset && !mock.preheatActive && !mock.isSleeping
        }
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
        private val sampleFailures=java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        lateinit var fixture: JSONObject
            private set
        private val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) { tracked.add(activity) }
            override fun onActivityDestroyed(activity: Activity) { destroyed.add(activity) }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        }
        val curveFile=File(ownedDirectory,"legacy-curves.json")
        val historyFile=File(ownedDirectory,"legacy-history.json")
        val legacyCurves=LegacyCurveStore(curveFile)
        val legacyHistory=LegacyHistoryStore(historyFile)
        val mainId="m7-main-legacy-shot"
        val mainShot=LegacyShot(mainId,1790721120000L,30,0,"经典浓缩",
            JSONObject().put("source","synthetic legacy archive").put("unknownFixtureKey","preserve-me").toString(),
            (0..30).map { second -> LegacyPoint(second.toDouble(),
                if(second<5) second*1.8 else if(second>25) (30-second)*1.8 else 9.0,
                if(second<5) second*.6 else if(second>25) (30-second)*.6 else 3.0,
                second*.37, -second*.11) })
        val mainCurves: ByteArray get() = curveArchive()
        fun curveArchive(long: Boolean=false, missing: Boolean=false): ByteArray {
            val items=JSONArray((0 until 41).map { index -> JSONObject().put("name",
                if(long && index==0) "经典浓缩长名称".repeat(15) else if(index==0) "经典浓缩" else "旧版配方 %02d".format(index))
                .put("category",if(long && index==0) "长分类".repeat(20) else "espresso")
                .put("factory",index%2==0).put("unknownFixtureKey",JSONObject().put("keep",index))
                .apply { if(!missing || index!=0) put("temp",93).put("flow",60).put("weight",360).put("seg",4) } })
            return JSONObject().put("format","openhoyi-legacy-curves-v1").put("factoryVersion",3)
                .put("categoryConfig",JSONObject().put("labels",JSONObject().put("espresso","浓缩")))
                .put("unknownRoot",true).put("items",items).toString().toByteArray(Charsets.UTF_8)
        }
        val shots get() = listOf(mainShot)+(1..40).map { index -> mainShot.copy(id="m7-legacy-$index",
            createdAtMs=mainShot.createdAtMs-index*3600000L,profileName="旧版萃取 %02d".format(index)) }
        fun prepare() {
            check(!::logs.isInitialized && !::samples.isInitialized)
            check(MobileMonotonicClock.mockOwnerIdentity()==null) { "M7 must not inherit a Mock clock owner" }
            check(Thread.getAllStackTraces().keys.none { it.isAlive && it.name in readerNames })
            logs=TraceStore(File(ownedDirectory,"traces"))
            samples=ShotSamplesRepository(File(ownedDirectory,"samples")) { sampleFailures.add(it) }
            val factory=FactoryCurveCatalog.load(context.assets.open("factory_curves_v3.tsv"))
            val wire=FactoryWireProof.load(context.assets.open("factory_wire_v1.tsv"),factory,context.assets.open("factory_slot_wire_v1.tsv"))
            curves=CurveLibrary(factory,wire,{ custom.items() },true)
            history=ShotHistory(object: ShotHistory.Storage { var value=""
                override fun read()=value; override fun write(value:String) { this.value=value }
            },now={1790721120000L},newId={error("M7 read-only archive must not create a native shot")},onObservedUse={ entry ->
                usage.record(entry.id,entry.curveId,entry.startedAtMs)
            },onEntryChanged={ entry -> journal.observe(entry.journalObservation())
                if(preparation.current()?.shotId==entry.id)preparation.associatePending(journal,inventory)
            })
            legacyCurves.import(mainCurves.inputStream())
            legacyHistory.import(LegacyHistoryCodec.encode(shots).byteInputStream())
            check(legacyCurves.load()?.curves?.size==41 && legacyHistory.list()==shots)
            fixture=JSONObject().put("page",page).put("synthetic",true).put("hardwareMeasurement",false)
                .put("source","synthetic legacy archive; real LegacyCurve/History codec and owned cache stores")
                .put("mainLegacyId",mainId).put("historyArchive",JSONObject(LegacyHistoryCodec.encode(shots)))
                .put("curveArchive",JSONObject(String(mainCurves,Charsets.UTF_8)))
                .put("noServiceNoMockClock",page!="history").put("unknownFieldsAreNotNativeMetrics",true)
                .put("rootHistoryServicePolicy",if(page=="history") "single_Main_MockService_read_only" else "none")
        }
        fun install(dark: Boolean) {
            main {
                check(MobileMonotonicClock.mockOwnerIdentity()==null) { "M7 clock owner appeared before installation" }
                check(services().isEmpty() && android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()) {
                    "Fresh isolated process required: service or attached window already exists"
                }
                delegateNames.forEach { name -> val lazy = field(app, name + "\$delegate") as Lazy<*>
                    saved[name]=lazy; originalInitialized[name]=lazy.isInitialized() }
                legacyNames.forEach { name -> val lazy = field(app, name + "\$delegate") as Lazy<*>; legacy[name]=lazy to lazy.isInitialized() }
                // A fresh process must not have acquired any original store before this entire group is installed.
                check(saved.values.none { it.isInitialized() } && legacy.values.none { it.first.isInitialized() }) { "Original delegate initialized before fixture isolation" }
                oldLanguage = field(app,"languagePreferences"); oldFailure=field(app,"journalObservationFailure")
                oldToastObserver=LegacyImportToastObservation.observer
                check(oldToastObserver==null) { "M7 fresh scope inherited an import Toast observer" }
                val ledger=requireNotNull(toastLedger)
                LegacyImportToastObservation.observer=ledger.observer
                toastObserverInstalled=true
                listOf("appearance").forEach { savedPrefs[it]=context.getSharedPreferences(it,Context.MODE_PRIVATE).all.toMap() }
                diskBefore=businessDisk(); whitePrefFileBefore=whitePrefFiles()
                profileInstallerMarkerBefore=File(context.filesDir,"profileInstalled").takeIf {it.isFile}?.let(::sha)
                app.registerActivityLifecycleCallbacks(lifecycle)
                val values = mapOf("feedbackPreferences" to feedback,"logs" to logs,"curves" to curves,"samples" to samples,"history" to history,
                    "customCurvesResult" to Result.success(custom),"curveUsageResult" to Result.success(usage),"beanInventoryResult" to Result.success(inventory),
                    "beanPreparationResult" to Result.success(preparation),"journalStoreResult" to Result.success(journal),
                    "legacyCurves" to legacyCurves,"legacyHistory" to legacyHistory)
                // Set installed before mutation, so a partial install still runs the same strict finally cleanup.
                installed=true
                values.forEach { (name,value) -> write(app,name+"\$delegate",lazyOf(value)) }
                write(app,"journalObservationFailure",null)
                write(app,"languagePreferences",AppLanguagePreference(object : AppLanguagePreference.Storage {
                    override fun read() = "zh-Hans"; override fun write(tag: String) = tag == "zh-Hans" }))
                check(app.legacyCurves===legacyCurves && app.legacyHistory===legacyHistory)
                check(app.feedbackPreferences === feedback && app.logs === logs && app.curves === curves && app.samples === samples && app.history === history)
                check(app.customCurvesResult.getOrThrow() === custom && app.curveUsageResult.getOrThrow() === usage && app.beanInventoryResult.getOrThrow() === inventory &&
                    app.beanPreparationResult.getOrThrow() === preparation && app.journalResult.getOrThrow() === journal)
                check(context.getSharedPreferences("appearance",Context.MODE_PRIVATE).edit().putBoolean("dark",dark).commit())
            }
        }
        private var providerSession: String?=null
        fun provider(method: String, extras: Bundle?=null)=requireNotNull(context.contentResolver.call(
            android.net.Uri.parse("content://${CurveFixtureProvider.AUTHORITY}"),method,requireNotNull(providerSession),extras))
        fun providerUri(bytes: ByteArray): android.net.Uri {
            if(providerSession==null) {
                check(context.checkSelfPermission(CurveFixtureProvider.PERMISSION)==android.content.pm.PackageManager.PERMISSION_GRANTED)
                check(context.packageManager.checkSignatures(context.packageName,test.context.packageName)==android.content.pm.PackageManager.SIGNATURE_MATCH)
                providerSession=UUID.randomUUID().toString()
                provider("create",Bundle().apply { putString("document",JSONObject().put("kind","openhoyi.local-curve").toString()) })
            }
            val uri=CurveFixtureProvider.uri(requireNotNull(providerSession),"output.json")
            requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
            return uri
        }
        fun activeActivity(): Activity? = tracked.lastOrNull { !it.isDestroyed }
        fun cleanup() {
            val proof = JSONObject().put("scopedOwnedDirectory",ownedDirectory.absolutePath)
            var cleanupFailure:Throwable?=null
            try {
                if (installed) {
                    observeReaders()
                    main { tracked.filter { !it.isDestroyed }.forEach { it.finish() } }
                    await("all fixture Activities and dialogs destroyed") {
                        tracked.all { it.isDestroyed && it in destroyed } && android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()
                    }
                    main {
                        rootService?.let { check(readOnlyService());check(context.stopService(Intent(context,MobileService::class.java))) }
                    }
                    await("legacy scoped service removed before delegate restore") {
                        services().isEmpty() && (rootService?.let { owner ->
                            val handler=field(owner,"handler") as Handler
                            listOf("mockTick","watchShot","leaveForeground","stopAutomaticScale")
                                .none { handler.hasCallbacks(field(owner,it) as Runnable) } &&
                                field(owner,"hub")==null
                        } ?: true)
                    }
                    check(android.view.inspector.WindowInspector.getGlobalWindowViews().isEmpty()) { "M7 fixture dialog/window remains after Activity destruction" }
                    drainReaders()
                    main { requireNotNull(toastLedger).close() }
                    proof.put("ownedReaderThreads",JSONArray(ownedReaders.map { JSONObject().put("id",it.id).put("name",it.name).put("alive",it.isAlive) }))
                        .put("allOwnedReadersExitedAndMainBarrier",true)
                    proof.put("activityDestroyedCount",destroyed.size).put("allActivitiesDestroyed",true)
                        .put("noServiceBeforeOriginalDelegateRestore",true)
                        .put("singleReadOnlyServiceObserved",rootService!=null)
                        .put("mainQueueBarrierAfterDestroy",true)
                }
                proof.put("ownedSampleRepositoryCreated",::samples.isInitialized).put("ownedTraceCreated",::logs.isInitialized)
                if (::samples.isInitialized) {
                    val writer=field(samples,"writer") as ExecutorService
                    writer.shutdown(); check(writer.awaitTermination(10,TimeUnit.SECONDS)) { "Scoped sample writer did not terminate" }
                }
                if (::logs.isInitialized) {
                    logs.close(); check(logs.awaitTermination(10,TimeUnit.SECONDS)) { "Scoped trace writer did not terminate" }
                    val status=logs.status; val tokens=status.split(' ')
                    proof.put("scopedTraceStatusAfterTermination",status)
                    check(tokens.first()=="closed" && "dropped=0" in tokens && "errors=0" in tokens &&
                        tokens.none { it.startsWith("lastError=") }) { "M7 scoped trace writer reported an error or drop: $status" }
                }
                check(MobileMonotonicClock.mockOwnerIdentity()==null) { "M7 unexpected Mock clock owner at cleanup; original delegates not restored" }
                proof.put("mockClockOwnerAbsentBeforeAndAfter",true).put("scopedWritersTerminated",true)
                check(sampleFailures.isEmpty()) { "M7 sample writer failure" }
                providerSession?.let { provider("cleanup"); providerSession=null }
                proof.put("clipboard","NOT_READ_OR_WRITTEN").put("providerSessionRemoved",providerSession==null)
                if (installed) main {
                    saved.forEach { (name,lazy) -> write(app,name+"\$delegate",lazy) }
                    legacy.forEach { (name,pair) -> write(app,name+"\$delegate",pair.first) }
                    write(app,"languagePreferences",oldLanguage); write(app,"journalObservationFailure",oldFailure)
                    savedPrefs.forEach { (name,values) ->
                        val preferences = context.getSharedPreferences(name,Context.MODE_PRIVATE)
                        val keys = listOf("dark")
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
                        .put("whitePrefPhysicalBytesMayDiffer","only appearance.dark typed restoration; no file deletion or byte rollback")
                }
                proof.put("status","PASS_ISOLATION_ONLY")
            } catch (failure: Throwable) {
                cleanupFailure=failure
                proof.put("status","FAIL").put("failure",failure.stackTraceToString())
                // Do not restore original delegates while a scoped Activity/service/writer may still hold references.
            } finally {
                if(toastObserverInstalled) try {
                    main {
                        check(LegacyImportToastObservation.observer===requireNotNull(toastLedger).observer)
                        LegacyImportToastObservation.observer=oldToastObserver
                        proof.put("originalToastObserverRestored",LegacyImportToastObservation.observer===oldToastObserver)
                    }
                } catch (observerFailure:Throwable) {
                    proof.put("status","FAIL").put("observerRestoreFailure",observerFailure.stackTraceToString())
                    if(cleanupFailure==null)cleanupFailure=observerFailure else cleanupFailure!!.addSuppressed(observerFailure)
                }
                try {File(directory,"fixture-isolation.json").writeText(proof.toString(2))}
                catch (writeFailure:Throwable) {
                    if(cleanupFailure==null)cleanupFailure=writeFailure else cleanupFailure!!.addSuppressed(writeFailure)
                }
            }
            cleanupFailure?.let {throw it}
        }
    }
    private fun geometry(activity: Activity): JSONObject {
        val content=root(activity); val origin=IntArray(2); content.getLocationOnScreen(origin)
        val insets=requireNotNull(content.rootWindowInsets); val bars=insets.getInsets(WindowInsets.Type.systemBars())
        val config=activity.resources.configuration
        val result=JSONObject().put("windowMetricsBoundsPx",rect(activity.windowManager.currentWindowMetrics.bounds))
            .put("appOriginPx",JSONArray(origin.toList())).put("appSizePx",JSONArray(listOf(content.width,content.height)))
            .put("systemInsetsPx",JSONArray(listOf(bars.left,bars.top,bars.right,bars.bottom)))
            .put("imeVisible",insets.isVisible(WindowInsets.Type.ime())).put("densityDpi",config.densityDpi)
            .put("fontScale",config.fontScale).put("locale",config.locales.toLanguageTags())
            .put("uiModeNightMeaning",if(config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK==android.content.res.Configuration.UI_MODE_NIGHT_YES) "dark" else "light")
            .put("naturalBudgetEvidence","actual permanent view rects and actual Paint plotBounds; no synthetic dp viewport claim")
            .put("charts",JSONArray(nodes(content).filterIsInstance<LegacyShotChartView>().map { chart ->
                JSONObject().put("view",observation(chart)).put("actualDraw",JSONObject(chart.visualEvidence.toString())) }))
            .put("scrolls",JSONArray(nodes(content).filterIsInstance<ScrollView>().map { JSONObject().put("tag",it.tag).put("x",it.scrollX).put("y",it.scrollY) }))
            .put("nodes",JSONArray(nodes(content).filter { it.tag is String }.map { observation(it) }))
        if(activity is LegacyHistoryActivity && nodes(content).filterIsInstance<LegacyShotChartView>()
                .singleOrNull()?.let {it.points.isNotEmpty() && it.visualEvidence.has("operations")}==true)
            result.put("mainHistoryAxis",historyAxisState(activity,requireNotNull(axisScope)))
        return result
    }
    private fun historyAxisState(activity:LegacyHistoryActivity,scope:Scope):JSONObject {
        val owner=root(activity)
        val chart=nodes(owner).filterIsInstance<LegacyShotChartView>().single()
        val viewport=requireNotNull(chart.parent as? LegacyChartViewport)
        val chartVisible=visibility(chart)
        val clip=chartVisible.getJSONArray("visibleRectPx")
        val origin=IntArray(2);chart.getLocationOnScreen(origin)
        val operations=chart.visualEvidence.getJSONArray("operations")
        val ticks=JSONArray((0 until operations.length()).mapNotNull { index ->
            val operation=operations.getJSONObject(index)
            if(operation.optString("role")!="time-tick" || operation.optString("operation")!="text")null
            else {
                val box=operation.getJSONArray("glyphBoundsPx")
                val screen=JSONArray(listOf(origin[0]+box.getDouble(0),origin[1]+box.getDouble(1),
                    origin[0]+box.getDouble(2),origin[1]+box.getDouble(3)))
                JSONObject().put("index",index).put("role",operation.getString("role"))
                    .put("text",operation.getString("text")).put("glyphBoundsPx",box)
                    .put("screenBoundsPx",screen).put("wholeGlyph",chartVisible.getBoolean("screenMappingVerified") &&
                        screen.getDouble(0)>=clip.getDouble(0) && screen.getDouble(1)>=clip.getDouble(1) &&
                        screen.getDouble(2)<=clip.getDouble(2) && screen.getDouble(3)<=clip.getDouble(3))
            }
        })
        val plot=chart.visualEvidence.getJSONArray("plotBoundsPx")
        val visiblePlotHeight=(minOf(origin[1]+plot.getDouble(3),clip.getDouble(3))-
            maxOf(origin[1]+plot.getDouble(1),clip.getDouble(1))).coerceAtLeast(0.0)
        val detail=nodes(owner).single {it.tag=="legacy/history/selected/open"}
        return JSONObject().put("activityIdentity",System.identityHashCode(activity))
            .put("windowIdentity",System.identityHashCode(activity.window))
            .put("rootIdentity",System.identityHashCode(owner))
            .put("decorIdentity",System.identityHashCode(activity.window.decorView))
            .put("windowTokenIdentity",System.identityHashCode(requireNotNull(activity.window.decorView.windowToken)))
            .put("chartIdentity",System.identityHashCode(chart)).put("viewportIdentity",System.identityHashCode(viewport))
            .put("selectedId",field(activity,"selectedId")).put("listState",listState(activity))
            .put("points",JSONArray(chart.points.map {it.toString()})).put("nativeInvariant",nativeInvariant(scope))
            .put("detailAction",observation(detail)).put("detailActionHeightPx",detail.height)
            .put("actualPlotHeightDp",chart.visualEvidence.getDouble("plotHeightDp"))
            .put("visiblePlotHeightDp",visiblePlotHeight/activity.resources.displayMetrics.density)
            .put("chartMappingVerified",chartVisible.getBoolean("screenMappingVerified"))
            .put("canvasOperations",JSONArray(operations.toString()))
            .put("chartOriginScreenPx",JSONArray(origin.toList()))
            .put("chartRectPx",chartVisible.getJSONArray("rectPx")).put("chartVisibleRectPx",clip)
            .put("chartScrollPx",JSONArray(listOf(chart.scrollX,chart.scrollY)))
            .put("viewportHeightPx",viewport.height)
            .put("scrolls",JSONArray(nodes(owner).filterIsInstance<ScrollView>().map { scroll ->
                JSONObject().put("identity",System.identityHashCode(scroll)).put("tag",scroll.tag ?: JSONObject.NULL)
                    .put("x",scroll.scrollX).put("y",scroll.scrollY) }))
            .put("timeTicks",ticks)
    }
    private fun mainHistoryAxisReachability(activity:LegacyHistoryActivity,scope:Scope,directory:File,initial:JSONObject) {
        lateinit var chart:LegacyShotChartView
        lateinit var viewport:LegacyChartViewport
        lateinit var scrolls:List<Pair<ScrollView,Pair<Int,Int>>>
        var viewportWidth=0;var viewportHeight=0
        main {
            val owner=root(activity)
            chart=nodes(owner).filterIsInstance<LegacyShotChartView>().single()
            viewport=requireNotNull(chart.parent as? LegacyChartViewport)
            scrolls=nodes(owner).filterIsInstance<ScrollView>().map {it to (it.scrollX to it.scrollY)}
            viewportWidth=viewport.width;viewportHeight=viewport.height
            val live=historyAxisState(activity,scope)
            val frozen=listOf("activityIdentity","windowIdentity","rootIdentity","decorIdentity",
                "windowTokenIdentity","chartIdentity","viewportIdentity","selectedId","listState",
                "points","nativeInvariant","canvasOperations","actualPlotHeightDp","chartScrollPx",
                "viewportHeightPx","scrolls")
            check(frozen.all {live.get(it).toString()==initial.get(it).toString()} &&
                chart.parent===viewport && viewport.chart===chart &&
                System.identityHashCode(chart)==initial.getInt("chartIdentity") &&
                System.identityHashCode(viewport)==initial.getInt("viewportIdentity") &&
                chart.points==scope.mainShot.points) {"M7 captured main History axis owner or scroll changed before request"}
        }
        val ticks=initial.getJSONArray("timeTicks")
        check(ticks.length()>0 && initial.getBoolean("chartMappingVerified") &&
            initial.getDouble("actualPlotHeightDp")>=160.0)
        val boxes=(0 until ticks.length()).map {ticks.getJSONObject(it).getJSONArray("glyphBoundsPx")}
        check(boxes.all {it.length()==4 && it.getDouble(2)>it.getDouble(0) && it.getDouble(3)>it.getDouble(1)})
        val request=Rect(kotlin.math.floor(boxes.minOf {it.getDouble(0)}).toInt(),
            kotlin.math.floor(boxes.minOf {it.getDouble(1)}).toInt(),
            kotlin.math.ceil(boxes.maxOf {it.getDouble(2)}).toInt(),
            kotlin.math.ceil(boxes.maxOf {it.getDouble(3)}).toInt())
        val report=JSONObject().put("completed",false).put("initial",initial)
            .put("initialWindowSha256",sha(File(directory,"window.png")))
            .put("requestRectChartPx",rect(request)).put("requestTarget","original LegacyShotChartView")
        val output=File(directory,"history-main-axis-reachability.json")
        output.writeText(report.toString(2))
        check(request.width()>0 && request.height()>0 && request.height()<=viewportHeight &&
            request.width()<=viewportWidth) {"M7 original time-tick union cannot fit the actual viewport"}
        fun ref(file:File)=JSONObject().put("path",file.relativeTo(directory).invariantSeparatorsPath).put("sha256",sha(file))
        fun capture(phase:String):Pair<JSONObject,JSONObject> {
            stableWindow(activity,directory,phase)
            val folder=File(directory,"states/$phase").apply {check(isDirectory || mkdirs())}
            val image=File(folder,"window.png")
            val frame=frames.screenshot(activity,root(activity),image) {geometry(activity)}
            check(frame.proof.getInt("protocolVersion")==2 && frame.proof.getBoolean("accepted"))
            val geo=File(folder,"geometry.json");geo.writeText(frame.target.toString(2))
            val proof=File(folder,"window-frame-sync.json")
            return frame.target.getJSONObject("mainHistoryAxis") to JSONObject()
                .put("windowRef",ref(image)).put("geometryRef",ref(geo)).put("frameSyncRef",ref(proof))
        }
        fun verify(state:JSONObject,reached:Boolean) {
            val fixed=listOf("activityIdentity","windowIdentity","rootIdentity","decorIdentity","windowTokenIdentity",
                "chartIdentity","viewportIdentity","selectedId","listState","points","nativeInvariant",
                "canvasOperations","actualPlotHeightDp")
            check(fixed.all {state.get(it).toString()==initial.get(it).toString()} &&
                state.getDouble("actualPlotHeightDp")>=160.0 &&
                state.getDouble("visiblePlotHeightDp")>=160.0 && state.getBoolean("chartMappingVerified") &&
                state.getInt("detailActionHeightPx")>=HoyiUi.dp(activity,48) &&
                whole(state.getJSONObject("detailAction")) &&
                state.getJSONObject("detailAction").getString("semanticId")=="legacy/history/selected/open")
            val initialActionLines=initial.getJSONObject("detailAction").getJSONArray("textLineBoxes")
            val actionLines=state.getJSONObject("detailAction").getJSONArray("textLineBoxes")
            check(actionLines.length()==initialActionLines.length() && (0 until actionLines.length()).all { index ->
                actionLines.getJSONObject(index).getString("text")==initialActionLines.getJSONObject(index).getString("text") &&
                    actionLines.getJSONObject(index).getString("semanticId")==initialActionLines.getJSONObject(index).getString("semanticId") })
            val after=state.getJSONArray("timeTicks");check(after.length()==ticks.length())
            val scroll=state.getJSONArray("scrolls");val beforeScroll=initial.getJSONArray("scrolls")
            check(scroll.length()==beforeScroll.length() && (0 until scroll.length()).all { index ->
                scroll.getJSONObject(index).getInt("identity")==beforeScroll.getJSONObject(index).getInt("identity") &&
                    scroll.getJSONObject(index).optString("tag")==beforeScroll.getJSONObject(index).optString("tag") })
            val clip=state.getJSONArray("chartVisibleRectPx");val origin=state.getJSONArray("chartOriginScreenPx")
            (0 until ticks.length()).forEach { index ->
                val original=ticks.getJSONObject(index);val actual=after.getJSONObject(index)
                check(listOf("index","role","text","glyphBoundsPx").all { key ->
                    original.get(key).toString()==actual.get(key).toString() })
                val box=actual.getJSONArray("glyphBoundsPx");val screen=actual.getJSONArray("screenBoundsPx")
                check((0..3).all { side -> screen.getDouble(side)==box.getDouble(side)+origin.getDouble(if(side%2==0)0 else 1) })
                if(reached) check(actual.getBoolean("wholeGlyph") &&
                    screen.getDouble(0)>=clip.getDouble(0) && screen.getDouble(1)>=clip.getDouble(1) &&
                    screen.getDouble(2)<=clip.getDouble(2) && screen.getDouble(3)<=clip.getDouble(3))
            }
        }
        var failure:Throwable?=null
        try {
            check(initial.getJSONArray("chartRectPx").toString()==initial.getJSONArray("chartVisibleRectPx").toString()) {
                "M7 main History chart view is clipped before any scroll request" }
            verify(initial,true)
            var moved=false
            main {moved=chart.requestRectangleOnScreen(request,true)}
            report.put("requestRectangleReturned",moved)
            val (state,refs)=capture("history-main-axis-reached")
            report.put("reached",state).put("reachedRefs",refs)
            verify(state,true)
        } catch(error:Throwable) {failure=error}
        finally {
            try {
                main {scrolls.forEach { (scroll,point) -> scroll.scrollTo(point.first,point.second) }}
                val (state,refs)=capture("history-main-axis-restored")
                report.put("restored",state).put("restoredRefs",refs)
                verify(state,false)
                check(state.getJSONArray("scrolls").toString()==initial.getJSONArray("scrolls").toString() &&
                    state.getJSONArray("timeTicks").toString()==initial.getJSONArray("timeTicks").toString())
                if(failure==null)report.put("completed",true)
            } catch(restoreError:Throwable) {
                report.put("restoreFailure",restoreError.stackTraceToString())
                if(failure==null)failure=restoreError else failure.addSuppressed(restoreError)
            }
            if(failure!=null)report.put("completed",false).put("failure",failure.stackTraceToString())
            try {output.writeText(report.toString(2))}
            catch(writeError:Throwable) {if(failure==null)failure=writeError else failure.addSuppressed(writeError)}
        }
        failure?.let {throw it}
    }
    private fun diagnostic(activity: Activity, folder: File) {
        check(folder.isDirectory || folder.mkdirs())
        lateinit var before: JSONObject; main { before=geometry(activity) }
        val bitmap=requireNotNull(test.uiAutomation.takeScreenshot())
        try { File(folder,"window.png").outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) } }
        finally { bitmap.recycle() }
        lateinit var after: JSONObject; main { after=geometry(activity) }
        File(folder,"geometry.json").writeText(JSONObject().put("before",before).put("after",after)
            .put("geometryUnchanged",before.toString()==after.toString()).put("sameCompositorFrameProven",false).toString(2))
    }
    private fun stableWindow(activity: Activity, directory: File, phase: String) {
        val deadline=SystemClock.elapsedRealtime()+5000; val samples=JSONArray()
        var prior: String?=null; var consecutive=0
        try {
            while(SystemClock.elapsedRealtime()<deadline) {
                frames.committedFrame(root(activity))
                lateinit var value: JSONObject; var pending=true
                main { value=geometry(activity); pending=nodes(root(activity)).any { it.isShown && it.isLayoutRequested } }
                val signature=value.toString(); val within=SystemClock.elapsedRealtime()<=deadline
                consecutive=if(!pending && signature==prior) consecutive+1 else if(!pending) 1 else 0
                samples.put(JSONObject().put("geometry",value).put("pendingLayout",pending)
                    .put("consecutiveUnchanged",consecutive).put("withinBudget",within))
                prior=signature
                if(consecutive>=3 && within) return
            }
            error("M7 $phase geometry did not stabilize on three actual frames within 5000ms")
        } finally { File(directory,"$phase-window-stability.json").writeText(JSONObject().put("samples",samples)
            .put("acceptancePolicy","geometry_stability_only; pending_only_isShown_tree; hidden_nodes_do_not_block; not_waiting_for_visibility_or_business_assertion_success").toString(2)) }
    }

    private fun ready(activity: Activity) = activity.hasWindowFocus() && root(activity).isLaidOut && !root(activity).isLayoutRequested &&
        when(activity) {
            is LegacyCurveActivity -> (field(activity, "importButton") as View).isShown
            is LegacyHistoryActivity -> (field(activity,"list") as ListView).visibility==View.VISIBLE || (field(activity,"emptyState") as View).visibility==View.VISIBLE
            is LegacyHistoryDetailActivity -> nodes(root(activity)).any { it is LegacyShotChartView } ||
                nodes(root(activity)).filterIsInstance<TextView>().any { it.tag=="legacy/detail/status" && it.text.toString()!=activity.getString(R.string.legacy_history_detail_loading) }
            else -> true
        }
    private fun start(type: Class<out Activity>, id: String?=null): Activity {
        if(type==HistoryActivity::class.java) return MainPageTestHost.launch(test,TaskDestination.HISTORY).activity
        val intent=Intent(context,type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        id?.let { intent.putExtra("legacyId",it) }
        return test.startActivitySync(intent).also { activity -> await("${type.simpleName} loaded") { ready(activity) } }
    }
    private fun close(activity: Activity) {
        main { activity.finish() }; await("${activity.javaClass.simpleName} destroyed") { activity.isDestroyed }
    }
    private fun recreate(activity: Activity): Activity {
        val monitor=test.addMonitor(activity.javaClass.name,null,false)
        return try {
            main { activity.recreate() }
            requireNotNull(test.waitForMonitorWithTimeout(monitor,10000)).also { await("recreated archive loaded") { ready(it) } }
        } finally { test.removeMonitor(monitor) }
    }
    private fun action(activity: Activity, id: Int)=nodes(root(activity)).filterIsInstance<TextView>()
        .single { it.isClickable && it.isShown && it.text.toString()==activity.getString(id) }
    private fun click(activity: Activity, id: Int) { main { val view=action(activity,id)
        check(view.isEnabled && whole(observation(view)) && view.height>=HoyiUi.dp(activity,48)); check(view.performClick())
    } }
    private fun captureState(activity: Activity, directory: File, phase: String) {
        val folder=File(directory,"states/$phase").apply { check(isDirectory || mkdirs()) }
        stableWindow(activity,folder,"before-capture")
        frames.screenshot(activity,root(activity),File(folder,"window.png")) { geometry(activity) }
        main { File(folder,"geometry.json").writeText(geometry(activity).toString(2)); TaskTypographyEvidence.capture(activity,folder) }
    }
    private fun baselinePairs(activity: Activity): JSONArray {
        val values=nodes(root(activity)).filterIsInstance<TextView>().filter { it.tag?.toString()?.endsWith("/number")==true }
        return JSONArray(values.map { number ->
            val id=number.tag.toString().removeSuffix("/number")
            val unit=nodes(root(activity)).filterIsInstance<TextView>().singleOrNull { it.tag=="$id/unit" }
            fun baseline(view: TextView): Int { val origin=IntArray(2); view.getLocationOnScreen(origin); return origin[1]+view.baseline }
            JSONObject().put("id",id).put("number",number.text.toString()).put("unit",unit?.text?.toString() ?: JSONObject.NULL)
                .put("numberBaselinePx",baseline(number)).put("unitBaselinePx",unit?.let(::baseline) ?: JSONObject.NULL)
                .put("numberVisible",visibility(number)).put("unitVisible",unit?.let(::visibility) ?: JSONObject.NULL)
                .put("status",if(unit==null) "NO_UNIT" else if(baseline(number)==baseline(unit)) "PASS_BASELINE_ONLY" else "FAIL")
        })
    }
    private fun validateChart(activity: Activity, expected: LegacyShot) {
        val chart=nodes(root(activity)).filterIsInstance<LegacyShotChartView>().single()
        check(chart.isShown && chart.points==expected.points)
        val evidence=chart.visualEvidence
        check(evidence.getDouble("plotHeightDp")>=160.0) { "M7 actual plot, excluding axes/legend, under 160dp" }
        val operations=evidence.getJSONArray("operations")
        check(evidence.getInt("pointCount")==expected.points.size)
        val text=(0 until operations.length()).map { operations.getJSONObject(it) }.filter { it.getString("operation")=="text" }
        check(text.isNotEmpty() && text.all { it.getInt("weight")==400 && !it.getBoolean("fakeBold") &&
            it.getDouble("textSizePx").toFloat()==TaskProductVisualStyle(activity).sp(14) })
        val paths=(0 until operations.length()).map { operations.getJSONObject(it) }.filter { it.getString("operation")=="path" }
        check(paths.size==2 && paths.all { it.getJSONArray("verticesPx").length()==expected.points.size })
        // These points intentionally contain oldWFlow/oldWTrend. Only pressure and machine water are ever vertices.
        val box=evidence.getJSONArray("plotBoundsPx")
        paths.forEachIndexed { series,path ->
            val maximum=if(series==0) maxOf(12.0,expected.points.maxOf { it.pressureBar }) else maxOf(6.0,expected.points.maxOf { it.waterFlow })
            expected.points.forEachIndexed { index,point ->
                val value=if(series==0) point.pressureBar else point.waterFlow
                val predicted=box.getDouble(3).toFloat()-(box.getDouble(3).toFloat()-box.getDouble(1).toFloat())*(value/maximum).toFloat()
                check(path.getJSONArray("verticesPx").getJSONArray(index).getDouble(1).toFloat()==predicted) { "M7 wrong physical series" }
            }
        }
    }
    private fun list(activity: Activity)=field(activity,"list") as ListView
    private fun listState(activity: Activity): JSONObject {
        val list=list(activity)
        return JSONObject().put("first",list.firstVisiblePosition).put("offset",list.getChildAt(0)?.top ?: 0)
            .put("count",list.count).put("selected",if(activity is LegacyCurveActivity) field(activity,"selectedIndex") else field(activity,"selectedId"))
    }
    private fun gesture(view: View) {
        val visible=Rect()
        main { check(view.isShown && view.getGlobalVisibleRect(visible) && visible.width()>32 && visible.height()>64) }
        val x=visible.exactCenterX(); val start=visible.top+visible.height()*.82f; val end=visible.top+visible.height()*.22f
        val down=SystemClock.uptimeMillis()
        fun event(action: Int,y: Float) {
            val value=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0).apply { source=android.view.InputDevice.SOURCE_TOUCHSCREEN }
            try { check(test.uiAutomation.injectInputEvent(value,true)) { "M7 real local list gesture rejected" } } finally { value.recycle() }
        }
        event(android.view.MotionEvent.ACTION_DOWN,start)
        for(step in 1..16) { SystemClock.sleep(25); event(android.view.MotionEvent.ACTION_MOVE,start+(end-start)*step/16) }
        // Real stationary MOVE events remove fling velocity before UP; delays are gesture timing, not acceptance waits.
        repeat(4) { SystemClock.sleep(50); event(android.view.MotionEvent.ACTION_MOVE,end) }
        event(android.view.MotionEvent.ACTION_UP,end)
    }
    private fun nativeInvariant(scope: Scope)=JSONObject()
        .put("history",JSONArray(scope.history.entries.map { it.toString() }))
        .put("journal",scope.journal.exportJson()).put("inventory",JSONArray(scope.inventory.events().map { it.toString() }))
        .put("custom",JSONArray(scope.custom.list().map { it.toJson() }))
        .put("preparation",scope.preparation.current()?.toString() ?: JSONObject.NULL).toString()
    private fun stableList(activity: Activity, directory: File, phase: String): JSONObject {
        stableWindow(activity,directory,phase)
        lateinit var state: JSONObject; main { state=listState(activity) }
        File(directory,"$phase-list-state.json").writeText(state.toString(2)); return state
    }
    private fun listBusiness(initial: Activity, scope: Scope, directory: File) {
        val frozen=nativeInvariant(scope)
        var page=initial
        val before=stableList(page,directory,"list-before-gesture")
        gesture(list(page))
        val moved=stableList(page,directory,"list-after-gesture")
        check(moved.getInt("first")>before.getInt("first") && moved.getInt("count")==41)
        var selectedRowProof:JSONObject?=null
        main {
            val target=list(page).firstVisiblePosition+1
            val child=requireNotNull(list(page).getChildAt(1))
            if(page is LegacyHistoryActivity) {
                @Suppress("UNCHECKED_CAST") val rows=field(page,"rows") as List<LegacyShot>
                val day=nodes(child).filterIsInstance<TextView>().single {it.tag=="legacy/history/row/day"}
                val title=nodes(child).filterIsInstance<TextView>().single {it.tag=="legacy/history/row/title"}
                val metadata=nodes(child).filterIsInstance<TextView>().single {it.tag=="legacy/history/row/metadata"}
                check(field(requireNotNull(child.tag),"day")===day && field(requireNotNull(child.tag),"title")===title &&
                    field(requireNotNull(child.tag),"subtitle")===metadata)
                check(nodes(child).filterIsInstance<TextView>().toSet()==setOf(day,title,metadata) && day.parent===child)
                val format=java.text.SimpleDateFormat("yyyy-MM-dd",java.util.Locale.CHINA)
                val date=format.format(java.util.Date(rows[target].createdAtMs))
                val previous=rows.getOrNull(target-1)?.let {format.format(java.util.Date(it.createdAtMs))}
                val sameDay=date==previous
                check(day.text.toString()==date && day.visibility==(if(sameDay) View.GONE else View.VISIBLE))
                val card=visibility(child);val titleProof=observation(title);val metadataProof=observation(metadata)
                check(card.getBoolean("complete") && whole(titleProof) && whole(metadataProof))
                if(!sameDay)check(whole(observation(day)))
                selectedRowProof=JSONObject().put("adapterIndex",target).put("firstVisiblePosition",list(page).firstVisiblePosition)
                    .put("selectedChildIndex",1).put("expectedDay",date).put("previousDay",previous ?: JSONObject.NULL)
                    .put("sameDay",sameDay).put("actualDayVisibility",if(day.visibility==View.GONE) "GONE" else "VISIBLE")
                    .put("day",observation(day)).put("card",card).put("title",titleProof).put("metadata",metadataProof)
                    .put("onlyExpectedGoneDayExcludedFromTextWhole",true)
            } else check(whole(observation(child)))
            check(list(page).performItemClick(child,target,list(page).adapter.getItemId(target)))
        }
        selectedRowProof?.let {File(directory,"selected-history-row-visibility.json").writeText(it.toString(2))}
        stableWindow(page,directory,"selected-after-real-row-click")
        val selected=stableList(page,directory,"selected-list")
        if(page is LegacyHistoryActivity) {
            val expected=scope.legacyHistory.list().single { it.id==field(page,"selectedId") }
            main { validateChart(page,expected) }
            val monitor=test.addMonitor(LegacyHistoryDetailActivity::class.java.name,null,false)
            val detail=try {
                click(page,R.string.ui_full_details)
                requireNotNull(test.waitForMonitorWithTimeout(monitor,10000))
            } finally { test.removeMonitor(monitor) }
            await("selected legacyId detail ready") { ready(detail) }
            check(detail.intent.getStringExtra("legacyId")==expected.id)
            captureState(detail,directory,"selected-independent-detail")
            main { validateChart(detail,expected) }
            close(detail); await("real list return") { ready(page) }
        } else {
            val index=field(page,"selectedIndex") as Int
            val curve=requireNotNull(scope.legacyCurves.load()).curves[index]
            val fingerprint=MessageDigest.getInstance("SHA-256").digest(curve.rawJson.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            check(field(page,"selectedFingerprint")==fingerprint)
        }
        val returned=stableList(page,directory,"list-return")
        check(returned.toString()==selected.toString()) { "M7 selected row/list offset changed on return" }
        page=recreate(page)
        val rebuilt=stableList(page,directory,"list-recreated")
        check(rebuilt.toString()==selected.toString()) { "M7 selected id or exact first-row offset changed on recreation" }
        captureState(page,directory,"list-restored")
        check(nativeInvariant(scope)==frozen && scope.readOnlyService())
        File(directory,"continuous-list-business.json").writeText(JSONObject().put("count",41)
            .put("realTouchGesture",true).put("before",before).put("afterGesture",moved).put("selection",selected)
            .put("return",returned).put("recreated",rebuilt).put("exactOffsetAndSelectionRestored",true)
            .put("nativeModelsUnchanged",true).toString(2))
        close(page)
    }
    private fun callback(activity: Activity, request: Int, result: Int, uri: android.net.Uri?, caseLabel:String) {
        val ledger=requireNotNull(toastLedger)
        var deadline=0L
        var ownedSignal:CountDownLatch?=null
        var began=false
        var callbackFailure:Throwable?=null
        try {
            main {
                deadline=ledger.begin(caseLabel,result==Activity.RESULT_CANCELED)
                began=true
                ownedSignal=ledger.signal()
                val owner=(activity as? MainActivity)?.let { MainPageTestHost(test,it).active("root:HISTORY") } ?: activity
                val method=owner.javaClass.getDeclaredMethod("onActivityResult",Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,Intent::class.java).apply { isAccessible=true }
                method.invoke(owner,request,result,uri?.let { Intent().setData(it) })
                observeReaders()
            }
            drainReaders("activity-result-${activity.javaClass.simpleName}-$request-$result",deadline,
                pendingSignal={ledger.pendingSignal(ownedSignal)}) {
                val readerReady=if(activity is LegacyCurveActivity) {
                val status=(field(activity,"count") as TextView).text.toString()
                val pending=setOf(R.string.legacy_curve_loading_initial,R.string.legacy_curve_loading,R.string.legacy_curve_checking).map {activity.getString(it)}
                status !in pending && ((field(activity,"list") as View).visibility==View.VISIBLE ||
                    (field(activity,"emptyState") as View).visibility==View.VISIBLE)
                } else true
                readerReady && ledger.settled()
            }
            main {check(ledger.settled()) {"M7 original Toast has not completed: $caseLabel"}}
        } catch(failure:Throwable) {callbackFailure=failure}
        finally {
            if(began) {
                try {main {ledger.finish()}}
                catch(finishFailure:Throwable) {
                    if(callbackFailure==null)callbackFailure=finishFailure else callbackFailure!!.addSuppressed(finishFailure)
                }
            }
        }
        callbackFailure?.let {throw it}
    }
    private fun sourcesBusiness(scope: Scope, directory: File) {
        var legacy=start(LegacyHistoryActivity::class.java)
        val sourceRows=JSONArray()
        for((id,journal) in listOf(R.string.journal_tab to true,R.string.history_local_tab to false)) {
            val frozen=nativeInvariant(scope)
            val original=stableList(legacy,directory,"source-$journal-before")
            val monitor=test.addMonitor(MainActivity::class.java.name,null,false)
            var native=try {
                click(legacy,id)
                requireNotNull(test.waitForMonitorWithTimeout(monitor,10000))
            } finally { test.removeMonitor(monitor) }
            await("real native source ready") { ready(native) }
            scope.captureRootService(native)
            check(field(native,"showJournal")==journal)
            native=recreate(native)
            check(field(native,"showJournal")==journal)
            captureState(native,directory,"source-$journal-recreated")
            close(native); await("return from real source") { ready(legacy) }
            val returned=stableList(legacy,directory,"source-$journal-return")
            check(returned.toString()==original.toString() && nativeInvariant(scope)==frozen)
            sourceRows.put(JSONObject().put("journal",journal).put("realRouteAndRecreate",true)
                .put("exactReturnState",true).put("nativeModelsUnchanged",true))
        }
        File(directory,"sources-business.json").writeText(sourceRows.toString(2)); close(legacy)
    }
    private fun archiveImports(scope: Scope, directory: File, curve: Boolean): JSONArray {
        val cases=JSONArray(); val nativeBefore=nativeInvariant(scope)
        val page=start(if(curve) LegacyCurveActivity::class.java else HistoryActivity::class.java)
        scope.captureRootService(page)
        val request=if(curve) 43 else 42
        val target=if(curve) scope.curveFile else scope.historyFile
        fun checkImport(label: String, bytes: ByteArray, success: Boolean) {
            val before=sha(target); val uri=scope.providerUri(bytes)
            callback(page,request,Activity.RESULT_OK,uri,label)
            if(curve) await("curve import result reader completed") { ready(page) }
            val after=sha(target)
            check((after!=before)==success) { "M7 $label wrong archive mutation" }
            check(nativeInvariant(scope)==nativeBefore && scope.readOnlyService())
            cases.put(JSONObject().put("case",label).put("ownedProviderUri",uri.toString()).put("originalArchiveSha",before)
                .put("resultArchiveSha",after).put("changed",after!=before).put("nativeModelsUnchanged",true))
        }
        val valid=if(curve) scope.mainCurves else LegacyHistoryCodec.encode(scope.shots).toByteArray(Charsets.UTF_8)
        val uri=scope.providerUri(valid)
        val beforeCancel=sha(target); val reads=scope.provider("stats").getInt("read:output.json")
        callback(page,request,Activity.RESULT_CANCELED,uri,"saf-cancel")
        check(sha(target)==beforeCancel && scope.provider("stats").getInt("read:output.json")==reads)
        cases.put(JSONObject().put("case","saf-cancel").put("archiveUnchanged",true).put("providerNotRead",true))
        checkImport("duplicate-no-change",valid,false)
        checkImport("malformed-utf8",byteArrayOf(0xc3.toByte(),0x28),false)
        checkImport("wrong-format","{}".toByteArray(),false)
        checkImport("over-16MiB",ByteArray((if(curve) LegacyCurveCodec.MAX_BYTES else LegacyHistoryCodec.MAX_BYTES)+1) { 0x20 },false)
        if(curve) {
            val replacement=JSONObject(String(valid,Charsets.UTF_8)).apply {
                getJSONArray("items").getJSONObject(0).put("name","显式替换后的旧曲线")
            }.toString().toByteArray(Charsets.UTF_8)
            checkImport("curve-explicit-replacement",replacement,true)
            val loaded=requireNotNull(scope.legacyCurves.load())
            check(loaded.curves.size==41 && loaded.curves.first().name=="显式替换后的旧曲线")
            check(JSONObject(loaded.curves.first().rawJson).getJSONObject("unknownFixtureKey").getInt("keep")==0)
            check(scope.curveFile.readBytes().contentEquals(replacement)) { "M7 original curve bytes/unknown root fields lost" }
            // Explicitly return this owned fixture to its known archive, never touch original user disk.
            scope.legacyCurves.import(valid.inputStream())
        } else {
            val added=scope.mainShot.copy(id="m7-explicit-added",createdAtMs=scope.mainShot.createdAtMs+1000)
            checkImport("history-merge-new-id",LegacyHistoryCodec.encode(listOf(added)).toByteArray(),true)
            check(scope.legacyHistory.list().size==42 && scope.legacyHistory.list().first()==added)
            checkImport("history-conflicting-id",LegacyHistoryCodec.encode(listOf(scope.mainShot.copy(profileName="冲突"))).toByteArray(),false)
            val duplicate=JSONObject(LegacyHistoryCodec.encode(listOf(scope.mainShot))).apply {
                getJSONArray("items").put(getJSONArray("items").getJSONObject(0))
            }.toString().toByteArray()
            checkImport("history-duplicate-id-in-file",duplicate,false)
            check(scope.legacyHistory.list().single { it.id==scope.mainId }.snapshotJson==scope.mainShot.snapshotJson)
        }
        captureState(page,directory,if(curve) "curve-explicit-import-complete" else "history-explicit-import-complete")
        close(page)
        return cases
    }
    private fun detailReachability(activity: Activity, directory: File) {
        val report=JSONArray()
        for(id in listOf(R.string.legacy_detail_source_heading,R.string.legacy_detail_source_body,
            R.string.legacy_detail_missing_heading,R.string.legacy_detail_missing_body,
            R.string.legacy_detail_limits_heading,R.string.legacy_detail_limits_body)) {
            lateinit var target: TextView
            main {
                target=nodes(root(activity)).filterIsInstance<TextView>().single { it.text.toString()==activity.getString(id) }
                target.requestRectangleOnScreen(Rect(0,0,target.width,target.height),true)
            }
            stableWindow(activity,directory,"detail-reach-$id")
            main {
                val value=observation(target); check(whole(value))
                check(whole(observation(action(activity,R.string.ui_full_details))))
                report.put(JSONObject().put("resource",id).put("actualView",value).put("fixedActionComplete",true))
            }
        }
        captureState(activity,directory,"detail-prose-reached")
        click(activity,R.string.ui_full_details)
        await("real full explanation dialog") { !activity.hasWindowFocus() &&
            android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap(::nodes).filterIsInstance<TextView>()
                .any { it.text.toString().contains(activity.getString(R.string.legacy_history_chart_disclaimer)) } }
        diagnostic(activity,File(directory,"full-explanation-dialog-diagnostic"))
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("dialog dismissed") { ready(activity) }
        File(directory,"detail-reachability.json").writeText(JSONObject().put("prose",report)
            .put("fullOriginalDisclaimerReachable",true).put("dialogScreenshotStatus","UNSYNCHRONIZED_DIAGNOSTIC_NOT_MAIN")
            .put("stopConfirmationNotInferred",true).toString(2))
    }
    private fun curveDisclosure(activity: LegacyCurveActivity, scope: Scope, directory: File, short: Boolean): JSONObject {
        val collection=field(activity,"collection") as TaskCollectionLayout
        val content=field(activity,"detailContent") as ViewGroup
        val scroll=requireNotNull(content.parent as? ScrollView)
        check(scroll.parent===collection.detailBody && scroll.childCount==1 && scroll.getChildAt(0)===content)
        val list=list(activity)
        val selected=field(activity,"selectedIndex") as Int
        val fingerprint=field(activity,"selectedFingerprint") as String
        val archive=sha(scope.curveFile)
        val native=nativeInvariant(scope)
        val window=android.view.WindowManager.LayoutParams().apply {copyFrom(activity.window.attributes)}
        val initialRequested=collection.detailRequested
        val initialFirst=list.firstVisiblePosition
        val initialOffset=list.getChildAt(0)?.top ?: 0
        val initialScroll=JSONArray(listOf(scroll.scrollX,scroll.scrollY))
        val initialImport=if(list.isShown) observation(action(activity,R.string.curve_import_legacy)) else JSONObject.NULL
        val report=JSONObject().put("case",if(short) "short-window" else "long-name-category")
            .put("evidenceSummaryVersion",2).put("referenceBase","disclosure_root")
            .put("selectedIndex",selected).put("selectedFingerprint",fingerprint)
            .put("archiveSha256",archive).put("originalDetailRequested",initialRequested)
            .put("originalWindow",JSONObject().put("width",window.width).put("height",window.height)
                .put("x",window.x).put("y",window.y).put("gravity",window.gravity))
            .put("originalList",JSONObject().put("first",initialFirst).put("offset",initialOffset))
            .put("originalDetailScrollPx",initialScroll).put("targets",JSONArray())
        var failure:Throwable?=null
        fun textLinesVisible(text:TextView):List<Pair<Int,JSONArray>> {
            val layout=requireNotNull(text.layout)
            val origin=IntArray(2);text.getLocationOnScreen(origin)
            val clip=visibility(scroll).getJSONArray("visibleRectPx")
            val left=clip.getInt(0);val top=clip.getInt(1);val right=clip.getInt(2);val bottom=clip.getInt(3)
            val width=text.width-text.compoundPaddingLeft-text.compoundPaddingRight
            val layoutX=origin[0]+text.compoundPaddingLeft-text.scrollX
            val layoutY=origin[1]+text.baseline-layout.getLineBaseline(0)-text.scrollY
            return (0 until layout.lineCount).mapNotNull {line ->
                val lineTop=layoutY+layout.getLineTop(line)
                val lineBottom=layoutY+layout.getLineBottom(line)
                val lineLeft=layoutX+layout.getLineLeft(line)
                val lineRight=layoutX+layout.getLineRight(line)
                check(layout.getEllipsisCount(line)==0 && layout.getLineLeft(line)>=0 && layout.getLineRight(line)<=width)
                if(lineTop>=top && lineBottom<=bottom && lineLeft>=left && lineRight<=right)
                    line to JSONArray(listOf(lineLeft,lineTop,lineRight,lineBottom)) else null
            }
        }
        fun disclosureTarget(text:TextView):JSONObject {
            val lines=textLinesVisible(text)
            return JSONObject().put("viewIdentity",System.identityHashCode(text)).put("tag",text.tag ?: JSONObject.NULL)
                .put("text",text.text.toString()).put("lineCount",requireNotNull(text.layout).lineCount)
                .put("visibleLines",JSONArray(lines.map {it.first}))
                .put("lineScreenRects",JSONArray(lines.map {JSONObject().put("line",it.first).put("rectPx",it.second)}))
                .put("viewportScreenRectPx",visibility(scroll).getJSONArray("visibleRectPx"))
                .put("scrollPx",JSONArray(listOf(scroll.scrollX,scroll.scrollY)))
                .put("whole",whole(observation(text)))
        }
        fun capture(phase:String, text:TextView?=null):Pair<JSONObject,JSONObject> {
            val folder=File(directory,"states/$phase").apply {check(isDirectory || mkdirs())}
            stableWindow(activity,folder,"before-capture")
            fun observed()=geometry(activity).apply {if(text!=null)put("disclosureTarget",disclosureTarget(text))}
            val result=if(short) frames.screenshotMeasuredShortActivity(activity,root(activity),File(folder,"window.png")) {observed()}
                else frames.screenshot(activity,root(activity),File(folder,"window.png")) {observed()}
            check(result.proof.getInt("protocolVersion")==2 && result.proof.getBoolean("accepted"))
            File(folder,"geometry.json").writeText(result.target.toString(2))
            main {TaskTypographyEvidence.capture(activity,folder)}
            fun ref(name:String)=JSONObject().put("path","states/$phase/$name")
                .put("sha256",sha(File(folder,name)))
            val refs=JSONObject().put("geometryRef",ref("geometry.json"))
                .put("frameSyncRef",ref("window-frame-sync.json"))
            return refs to result.target
        }
        fun fixed():JSONObject {
            val header=(nodes(root(activity)).single {it.tag is BeanPageRegions}.tag as BeanPageRegions).header
            val pageBack=header.getChildAt(0)
            check(pageBack.isShown && pageBack.isClickable && pageBack.width>=HoyiUi.dp(activity,48) &&
                pageBack.height>=HoyiUi.dp(activity,48) && whole(observation(pageBack)))
            val value=JSONObject().put("pageBack",observation(pageBack))
            val import=nodes(root(activity)).filterIsInstance<TextView>().single {it.isClickable &&
                it.text==activity.getString(R.string.curve_import_legacy)}
            if(import.isShown) check(import.width>=HoyiUi.dp(activity,48) && import.height>=HoyiUi.dp(activity,48) &&
                whole(observation(import)))
            return value.put("import",if(import.isShown) observation(import) else JSONObject.NULL)
        }
        try {
            if(!collection.detailBody.isShown) {
                // Compact mode can only enter through the real selected list row.
                main {
                    check(list.isShown && selected in 0 until list.count)
                    list.setSelectionFromTop(selected,initialOffset)
                }
                frames.committedFrame(root(activity))
                main {
                    val child=requireNotNull(list.getChildAt(selected-list.firstVisiblePosition))
                    val visible=visibility(child)
                    val clipped=visible.getJSONArray("visibleRectPx")
                    check(visible.getBoolean("screenMappingVerified") && clipped.getInt(3)-clipped.getInt(1)>=HoyiUi.dp(activity,48))
                    if(child.height<=list.height) check(whole(observation(child)))
                    check(list.performItemClick(child,selected,list.adapter.getItemId(selected)))
                }
                frames.committedFrame(root(activity))
                check(collection.detailRequested && collection.detailBody.isShown)
            }
            check(field(activity,"selectedIndex")==selected && field(activity,"selectedFingerprint")==fingerprint)
            report.put("fixedAtDetail",fixed())
            val title=nodes(content).filterIsInstance<TextView>().single {it.tag=="legacy-curve-detail"}
            val metadata=nodes(content).filterIsInstance<TextView>().single {it.tag=="legacy/curve/metadata"}
            val notice=nodes(content).filterIsInstance<TextView>().single {it.tag=="legacy/curve/notice"}
            val targets=linkedMapOf("title" to title,"metadata" to metadata)
            for(index in 0..3) {
                val quantity=nodes(content).single {it.tag=="legacy/curve/metric/$index"} as ViewGroup
                val cell=quantity.parent as ViewGroup
                val label=nodes(cell).filterIsInstance<TextView>().single {it.tag!="legacy/curve/metric/$index/number" &&
                    it.tag!="legacy/curve/metric/$index/unit"}
                check(label.text==activity.getString(listOf(R.string.curve_preview_temperature,R.string.legacy_curve_water_label,
                    R.string.curve_preview_weight,R.string.curve_preview_stages)[index]))
                check(cell.parent is ViewGroup && (cell.parent as ViewGroup).parent===content)
                val number=nodes(quantity).filterIsInstance<TextView>().single {it.tag=="legacy/curve/metric/$index/number"}
                targets["metric-$index-label"]=label;targets["metric-$index-number"]=number
                nodes(quantity).filterIsInstance<TextView>().singleOrNull {it.tag=="legacy/curve/metric/$index/unit"}?.let {
                    targets["metric-$index-unit"]=it
                }
            }
            targets["notice"]=notice;targets["full-details"]=action(activity,R.string.ui_full_details)
            check(targets.size>=12 && title.text.isNotBlank() && metadata.text.isNotBlank() && notice.text.isNotBlank())
            val seen=report.getJSONArray("targets")
            for((key,target) in targets) {
                check(target.isDescendantOf(content) && target.isShown && target.isAttachedToWindow && target.rootView===root(activity).rootView)
                val text=target as TextView
                val layout=requireNotNull(text.layout)
                check(layout.lineCount>0)
                val covered=linkedSetOf<Int>();val stages=JSONArray()
                if(text.height<=scroll.height) {
                    main {text.requestRectangleOnScreen(Rect(0,0,text.width,text.height),true)}
                    frames.committedFrame(root(activity))
                    main {check(whole(observation(text))) {"M7 $key fits detail viewport but is not whole"}}
                }
                while(covered.size<layout.lineCount) {
                    val next=(0 until layout.lineCount).first {it !in covered}
                    main {val localY=text.baseline-layout.getLineBaseline(0)-text.scrollY
                        text.requestRectangleOnScreen(Rect(0,localY+layout.getLineTop(next),
                            text.width,localY+layout.getLineBottom(next)),true)}
                    frames.committedFrame(root(activity))
                    val phase="curve-${if(short) "short" else "long"}-$key-lines-${stages.length()}"
                    val (refs,acceptedGeometry)=capture(phase,text)
                    val accepted=acceptedGeometry.getJSONObject("disclosureTarget")
                    val indices=accepted.getJSONArray("visibleLines").let {lines -> (0 until lines.length()).map(lines::getInt)}
                    check(next in indices && indices.any {it !in covered}) {"M7 $key Layout line $next cannot enter real detail viewport"}
                    covered.addAll(indices)
                    stages.put(JSONObject().put("phase",phase).put("visibleLines",JSONArray(indices))
                        .put("lineScreenRects",accepted.getJSONArray("lineScreenRects"))
                        .put("viewportScreenRectPx",accepted.getJSONArray("viewportScreenRectPx"))
                        .put("scrollPx",accepted.getJSONArray("scrollPx"))
                        .put("whole",accepted.getBoolean("whole")).put("geometryRef",refs.getJSONObject("geometryRef"))
                        .put("frameSyncRef",refs.getJSONObject("frameSyncRef")))
                }
                val fits=text.height<=scroll.height
                if(fits) check(stages.length()>0 && (0 until stages.length()).any {stages.getJSONObject(it).getBoolean("whole")})
                if(key=="full-details") check(text.isClickable && text.isEnabled && text.height>=HoyiUi.dp(activity,48))
                seen.put(JSONObject().put("semanticKey",key).put("tag",text.tag ?: JSONObject.NULL)
                    .put("text",text.text.toString()).put("lineCount",layout.lineCount).put("coveredLines",JSONArray(covered.sorted()))
                    .put("fitsViewport",fits).put("wholeWhenFits",if(fits) true else JSONObject.NULL).put("stages",stages))
                check(field(activity,"selectedIndex")==selected && field(activity,"selectedFingerprint")==fingerprint)
            }
            val back=nodes(collection.detailBody).filterIsInstance<TextView>().singleOrNull {it.isClickable && it.text==activity.getString(R.string.curve_back)}
            if(back!=null && back.isShown) check(whole(observation(back)) && back.height>=HoyiUi.dp(activity,48))
            report.put("detailBack",back?.let(::observation) ?: JSONObject.NULL)
                .put("fullTargetSet",JSONArray(targets.keys.toList())).put("allLayoutLinesCovered",true)
        } catch(error:Throwable) {failure=error;throw error}
        finally {
            var cleanupFailure:Throwable?=null
            try {
                main {
                    scroll.scrollTo(initialScroll.getInt(0),initialScroll.getInt(1))
                    if(collection.detailRequested!=initialRequested) {
                        val back=nodes(collection.detailBody).filterIsInstance<TextView>().single {it.isClickable && it.text==activity.getString(R.string.curve_back)}
                        check(back.isShown && whole(observation(back)) && back.performClick())
                    }
                    list.setSelectionFromTop(initialFirst,initialOffset)
                }
                frames.committedFrame(root(activity))
                val restore=capture(if(short) "curve-short-detail-restored" else "curve-long-detail-restored").first
                main {
                    check(collection.detailRequested==initialRequested && scroll.scrollX==initialScroll.getInt(0) && scroll.scrollY==initialScroll.getInt(1))
                    check(list.firstVisiblePosition==initialFirst && (list.getChildAt(0)?.top ?: 0)==initialOffset)
                    check(field(activity,"selectedIndex")==selected && field(activity,"selectedFingerprint")==fingerprint)
                    check(activity.window.attributes.width==window.width && activity.window.attributes.height==window.height &&
                        activity.window.attributes.x==window.x && activity.window.attributes.y==window.y &&
                        activity.window.attributes.gravity==window.gravity)
                    if(initialImport!==JSONObject.NULL) check(observation(action(activity,R.string.curve_import_legacy)).getJSONArray("rectPx").toString()==
                        (initialImport as JSONObject).getJSONArray("rectPx").toString())
                }
                check(sha(scope.curveFile)==archive && nativeInvariant(scope)==native)
                report.put("restored",true).put("restoreRefs",restore).put("fixedAfterRestore",fixed())
                    .put("nativeInvariantUnchanged",true)
            } catch(restoreError:Throwable) {cleanupFailure=restoreError;if(failure!=null)failure.addSuppressed(restoreError)}
            try {File(directory,"curve-disclosure.json").writeText(report.toString(2))}
            catch(writeError:Throwable) {
                if(failure!=null) failure.addSuppressed(writeError)
                else if(cleanupFailure!=null) cleanupFailure.addSuppressed(writeError)
                else cleanupFailure=writeError
            }
            if(failure==null)cleanupFailure?.let {throw it}
        }
        return report
    }

    private fun View.isDescendantOf(ancestor:View):Boolean {
        var current:View?=this
        while(current!=null) {if(current===ancestor)return true;current=current.parent as? View}
        return false
    }
    private fun disclosureRef(specialRoot:File, disclosureFolder:File):JSONObject {
        val file=File(disclosureFolder,"curve-disclosure.json")
        check(file.isFile && file.length()>0)
        val path=file.relativeTo(specialRoot).invariantSeparatorsPath
        check(path.split('/').none {it.isEmpty() || it=="." || it==".."})
        return JSONObject().put("path",path).put("sha256",sha(file))
    }
    private fun shortFrameRefs(specialRoot:File, folder:File):JSONObject {
        fun ref(name:String):JSONObject {
            val file=File(folder,name);check(file.isFile && file.length()>0)
            val path=file.relativeTo(specialRoot).invariantSeparatorsPath
            check(path.split('/').none { it.isEmpty() || it=="." || it==".." })
            return JSONObject().put("path",path).put("sha256",sha(file))
        }
        return JSONObject().put("windowRef",ref("window.png")).put("geometryRef",ref("geometry.json"))
            .put("frameSyncRef",ref("window-frame-sync.json"))
    }
    private fun shortBadgeTypography(readonly:TextView):JSONObject {
        check(Looper.myLooper()===Looper.getMainLooper()) { "M7 badge typography must be captured on main" }
        val face=readonly.typeface
        val color=String.format(java.util.Locale.ROOT,"#%08X",readonly.currentTextColor)
        return JSONObject().put("source","same_original_readonly_TextView_public_getters")
            .put("objectIdentity",System.identityHashCode(readonly))
            .put("semanticId",readonly.tag).put("text",readonly.text.toString())
            .put("textSourceClass",readonly.text.javaClass.name).put("viewClass",readonly.javaClass.name)
            .put("attached",readonly.isAttachedToWindow).put("layoutRequested",readonly.isLayoutRequested)
            .put("density",readonly.resources.displayMetrics.density)
            .put("fontScale",readonly.resources.configuration.fontScale)
            .put("textSizePx",readonly.textSize).put("paintTextSizePx",readonly.paint.textSize)
            .put("typefacePresent",face!=null)
            .put("typefaceIdentity",face?.let(System::identityHashCode) ?: JSONObject.NULL)
            .put("typefaceUnknownReason",if(face==null) "TextView_getTypeface_returned_null" else JSONObject.NULL)
            .put("weight",if(Build.VERSION.SDK_INT>=28) face?.weight ?: JSONObject.NULL else JSONObject.NULL)
            .put("isItalic",face?.isItalic ?: JSONObject.NULL)
            .put("fakeBold",readonly.paint.isFakeBoldText)
            .put("letterSpacingEm",readonly.letterSpacing).put("textScaleX",readonly.textScaleX)
            .put("paintTextSkewX",readonly.paint.textSkewX)
            .put("includeFontPadding",readonly.includeFontPadding)
            .put("lineHeightPx",readonly.lineHeight)
            .put("lineSpacingExtraPx",readonly.lineSpacingExtra)
            .put("lineSpacingMultiplier",readonly.lineSpacingMultiplier)
            .put("baselinePx",readonly.baseline)
            .put("paddingPx",JSONArray(listOf(readonly.paddingLeft,readonly.paddingTop,
                readonly.paddingRight,readonly.paddingBottom)))
            .put("actualLayout",TaskTypographyEvidence.actualTextLayout(readonly))
            .put("textColors",TaskVisualColorEvidence.text(readonly))
            .put("currentTextColorArgb",color)
            .put("drawableState",TaskVisualColorEvidence.state(readonly))
            .put("background",TaskVisualColorEvidence.background(readonly.background,readonly.resources))
            .put("foreground",TaskVisualColorEvidence.background(readonly.foreground,readonly.resources))
            .put("glyphFontIdentity","UNKNOWN_PUBLIC_TEXTVIEW_API_DOES_NOT_EXPOSE_FALLBACK_GLYPH_FONT")
    }
    private fun shortDetailState(activity:Activity):JSONObject {
        val workspace=nodes(root(activity)).filterIsInstance<TaskWorkspaceLayout>().single()
        val contentScroll=nodes(root(activity)).filterIsInstance<LegacyDetailContentScroll>().single()
        val split=requireNotNull(field(workspace,"paneMode") as? Boolean) { "M7 short Detail pane not measured" }
        val support=workspace.getChildAt(1) as ScrollView
        val button=action(activity,R.string.ui_full_details)
        val chart=nodes(root(activity)).filterIsInstance<LegacyShotChartView>().single()
        val heading=nodes(contentScroll).filterIsInstance<LegacyNaturalFlow>().single()
        val readonly=nodes(heading).single {it.tag=="legacy/readonly"} as TextView
        val pageRoot=nodes(root(activity)).single {it.tag=="product/page/root"}
        val chartViewport=requireNotNull(chart.parent as? LegacyChartViewport)
        val plot=chart.visualEvidence.getJSONArray("plotBoundsPx")
        val chartOrigin=IntArray(2);chart.getLocationOnScreen(chartOrigin)
        val chartVisibility=visibility(chart)
        val visible=chartVisibility.getJSONArray("visibleRectPx")
        val operations=chart.visualEvidence.getJSONArray("operations")
        val canvasText=JSONArray((0 until operations.length()).mapNotNull { index ->
            val operation=operations.getJSONObject(index)
            if(operation.getString("operation")!="text")null else {
                val box=operation.getJSONArray("glyphBoundsPx")
                val wholeGlyph=chartVisibility.getBoolean("screenMappingVerified") &&
                    box.getDouble(0)+chartOrigin[0]>=visible.getInt(0) &&
                    box.getDouble(1)+chartOrigin[1]>=visible.getInt(1) &&
                    box.getDouble(2)+chartOrigin[0]<=visible.getInt(2) &&
                    box.getDouble(3)+chartOrigin[1]<=visible.getInt(3)
                JSONObject().put("index",index).put("semanticKey","text-$index")
                    .put("role",operation.getString("role")).put("text",operation.getString("text"))
                    .put("glyphBoundsPx",box).put("wholeGlyph",wholeGlyph)
            }
        })
        val plotTop=chartOrigin[1]+plot.getDouble(1)
        val plotBottom=chartOrigin[1]+plot.getDouble(3)
        val plotLeft=chartOrigin[0]+plot.getDouble(0)
        val plotRight=chartOrigin[0]+plot.getDouble(2)
        val visiblePlotHeight=(minOf(plotBottom,visible.getInt(3).toDouble())-
            maxOf(plotTop,visible.getInt(1).toDouble())).coerceAtLeast(0.0)
        val visiblePlotWidth=(minOf(plotRight,visible.getInt(2).toDouble())-
            maxOf(plotLeft,visible.getInt(0).toDouble())).coerceAtLeast(0.0)
        val attributes=activity.window.attributes
        return JSONObject().put("actualPaneMode",if(split) "split" else "stacked")
            .put("contentScrollIdentity",System.identityHashCode(contentScroll))
            .put("contentScrollViewportPx",contentScroll.height)
            .put("contentScrollChildHeightPx",contentScroll.getChildAt(0).height)
            .put("contentScrollCapacityPx",(contentScroll.getChildAt(0).height-contentScroll.height).coerceAtLeast(0))
            .put("contentBudget",contentScroll.budgetEvidence)
            .put("workspaceIdentity",System.identityHashCode(workspace))
            .put("workspaceHeightPx",workspace.height).put("workspaceMeasuredHeightPx",workspace.measuredHeight)
            .put("headingRect",visibility(heading)).put("headingNaturalHeightPx",heading.measuredHeight)
            .put("headingName",observation(nodes(heading).single {it.tag=="legacy/detail/name"}))
            .put("headingMetadata",observation(nodes(heading).single {it.tag=="legacy/detail/metadata"}))
            .put("headingReadonly",observation(readonly))
            .put("headingReadonlyIdentity",System.identityHashCode(readonly))
            .put("headingReadonlyTypography",shortBadgeTypography(readonly))
            .put("body",visibility(requireNotNull(contentScroll.parent as? View)))
            .put("rootPaddingPx",JSONArray(listOf(pageRoot.paddingLeft,pageRoot.paddingTop,
                pageRoot.paddingRight,pageRoot.paddingBottom)))
            .put("supportingScrollIdentity",System.identityHashCode(support))
            .put("supportingViewportHeightPx",support.height)
            .put("supportingChildHeightPx",support.getChildAt(0).height)
            .put("supportingScrollCapacityPx",(support.getChildAt(0).height-support.height).coerceAtLeast(0))
            .put("secondaryViewportBounded",workspace.secondaryViewportBounded)
            .put("scrolls",JSONArray(nodes(root(activity)).filterIsInstance<ScrollView>().map { scroll ->
                JSONObject().put("identity",System.identityHashCode(scroll)).put("tag",scroll.tag ?: JSONObject.NULL)
                    .put("x",scroll.scrollX).put("y",scroll.scrollY) }))
            .put("buttonIdentity",System.identityHashCode(button)).put("buttonHeightPx",button.height)
            .put("button",observation(button)).put("chartIdentity",System.identityHashCode(chart))
            .put("chartViewportIdentity",System.identityHashCode(chartViewport))
            .put("chartViewportHeightPx",chartViewport.height)
            .put("chartOriginScreenPx",JSONArray(chartOrigin.toList()))
            .put("chartMappingVerified",chartVisibility.getBoolean("screenMappingVerified"))
            .put("chartVisibleRectPx",visible)
            .put("canvasTextOperations",canvasText).put("plotBoundsPx",plot)
            .put("plotScreenTopPx",plotTop).put("plotScreenBottomPx",plotBottom)
            .put("visiblePlotWidthPx",visiblePlotWidth)
            .put("visiblePlotHeightDp",visiblePlotHeight/activity.resources.displayMetrics.density)
            .put("density",activity.resources.displayMetrics.density)
            .put("listIdentities",JSONArray(nodes(root(activity)).filterIsInstance<ListView>().map(System::identityHashCode)))
            .put("actualPlotHeightDp",chart.visualEvidence.getDouble("plotHeightDp"))
            .put("activityIdentity",System.identityHashCode(activity))
            .put("windowIdentity",System.identityHashCode(activity.window))
            .put("decorIdentity",System.identityHashCode(activity.window.decorView))
            .put("windowTokenIdentity",System.identityHashCode(requireNotNull(activity.window.decorView.windowToken)))
            .put("windowLayout",JSONArray(listOf(attributes.width,attributes.height,attributes.gravity,attributes.x,attributes.y)))
    }
    private fun shortDetailGeometry(activity:Activity):JSONObject=geometry(activity).put("shortDetail",shortDetailState(activity))
    private fun shortDetailBadgeReachability(activity:Activity,specialRoot:File,shortFolder:File,
        initial:JSONObject,report:JSONObject) {
        var badge:View?=null
        var scrolls:List<Pair<ScrollView,Pair<Int,Int>>> = emptyList()
        main {
            val content=nodes(root(activity)).filterIsInstance<LegacyDetailContentScroll>().single()
            val heading=nodes(content).filterIsInstance<LegacyNaturalFlow>().single()
            badge=nodes(heading).single {it.tag=="legacy/readonly"}
            scrolls=nodes(root(activity)).filterIsInstance<ScrollView>().map {it to (it.scrollX to it.scrollY)}
        }
        val target=requireNotNull(badge)
        val initialScrolls=JSONArray(scrolls.map { (scroll,point) -> JSONObject()
            .put("identity",System.identityHashCode(scroll)).put("tag",scroll.tag ?: JSONObject.NULL)
            .put("x",point.first).put("y",point.second) })
        report.put("semanticKey","legacy/readonly").put("initialScrolls",initialScrolls)
        check(initialScrolls.toString()==initial.getJSONArray("scrolls").toString() &&
            System.identityHashCode(target)==initial.getInt("headingReadonlyIdentity") &&
            initial.getJSONObject("headingReadonly").getString("semanticId")=="legacy/readonly")
        val initialBadge=initial.getJSONObject("headingReadonly")
        val initialLines=initialBadge.getJSONArray("textLineBoxes")
        check(initialLines.length()>0)
        fun capture(phase:String):Pair<JSONObject,JSONObject> {
            stableWindow(activity,shortFolder,phase)
            val folder=File(shortFolder,phase).apply {check(isDirectory || mkdirs())}
            val frame=frames.screenshotMeasuredShortActivity(activity,root(activity),File(folder,"window.png")) {
                shortDetailGeometry(activity) }
            check(frame.proof.getInt("protocolVersion")==2 && frame.proof.getBoolean("accepted"))
            File(folder,"geometry.json").writeText(frame.target.toString(2))
            return frame.target.getJSONObject("shortDetail") to shortFrameRefs(specialRoot,folder)
        }
        fun sameIdentity(state:JSONObject):Boolean {
            val keys=listOf("activityIdentity","windowIdentity","decorIdentity","windowTokenIdentity",
                "workspaceIdentity","contentScrollIdentity","supportingScrollIdentity","chartViewportIdentity",
                "buttonIdentity","chartIdentity","headingReadonlyIdentity")
            val observedScrolls=state.getJSONArray("scrolls")
            val baselineScrolls=initial.getJSONArray("scrolls")
            return keys.all {state.getInt(it)==initial.getInt(it)} &&
                observedScrolls.length()==baselineScrolls.length() &&
                (0 until observedScrolls.length()).all { index ->
                    val observed=observedScrolls.getJSONObject(index)
                    val baseline=baselineScrolls.getJSONObject(index)
                    observed.getInt("identity")==baseline.getInt("identity") &&
                        observed.optString("tag")==baseline.optString("tag")
                } &&
                state.getJSONArray("listIdentities").toString()==initial.getJSONArray("listIdentities").toString() &&
                state.getJSONArray("windowLayout").toString()==initial.getJSONArray("windowLayout").toString() &&
                state.getInt("workspaceHeightPx")==initial.getInt("workspaceHeightPx") &&
                state.getString("actualPaneMode")==initial.getString("actualPaneMode")
        }
        fun wholeBadge(state:JSONObject):Boolean {
            val value=state.getJSONObject("headingReadonly")
            val rect=value.getJSONArray("rectPx");val visible=value.getJSONArray("visibleRectPx")
            val lines=value.getJSONArray("textLineBoxes")
            return sameIdentity(state) && value.getString("semanticId")=="legacy/readonly" &&
                value.getBoolean("screenMappingVerified") && value.getBoolean("globalVisible") &&
                rect.length()==4 && visible.length()==4 && rect.toString()==visible.toString() &&
                rect.getInt(2)>rect.getInt(0) && rect.getInt(3)>rect.getInt(1) &&
                lines.length()==initialLines.length() &&
                (0 until lines.length()).all {index ->
                    val before=initialLines.getJSONObject(index);val after=lines.getJSONObject(index)
                    before.getString("semanticId")==after.getString("semanticId") &&
                        before.getString("text")==after.getString("text")
                } && whole(value)
        }
        var failure:Throwable?=null
        try {
            var requested=false
            if(!wholeBadge(initial)) {
                main {
                    requested=target.requestRectangleOnScreen(Rect(target.scrollX,target.scrollY,
                        target.scrollX+target.width,target.scrollY+target.height),true)
                }
            }
            report.put("requestRectangleReturned",requested)
            val (state,refs)=capture("badge-reachable")
            report.put("reached",JSONObject().put("capture",refs).put("state",state))
            check(wholeBadge(state)) {"M7 short Detail readonly badge not wholly reachable"}
        } catch(error:Throwable) {failure=error;throw error}
        finally {
            try {
                main {scrolls.forEach { (scroll,point) -> scroll.scrollTo(point.first,point.second) }}
                val (state,refs)=capture("badge-restored")
                report.put("restored",JSONObject().put("capture",refs).put("state",state))
                check(state.getJSONArray("scrolls").toString()==initialScrolls.toString() &&
                    sameIdentity(state) &&
                    state.getJSONObject("headingReadonly").getString("semanticId")=="legacy/readonly" &&
                    state.getJSONObject("headingReadonly").getJSONArray("textLineBoxes").toString()==initialLines.toString()) {
                    "M7 short Detail readonly badge scroll/identity not restored" }
            } catch(error:Throwable) {if(failure==null)throw error else failure.addSuppressed(error)}
        }
        report.put("completed",true)
    }
    private fun shortDetailChartReachability(activity:Activity,specialRoot:File,shortFolder:File,initial:JSONObject):JSONObject {
        val chart=nodes(root(activity)).filterIsInstance<LegacyShotChartView>().single()
        val viewport=requireNotNull(chart.parent as? LegacyChartViewport)
        val outer=nodes(root(activity)).filterIsInstance<LegacyDetailContentScroll>().single()
        val scrolls=nodes(root(activity)).filterIsInstance<ScrollView>().map {it to (it.scrollX to it.scrollY)}
        check(outer.height>0 && viewport.height>0 && initial.getInt("workspaceHeightPx")>0)
        fun capture(phase:String):Pair<JSONObject,JSONObject> {
            stableWindow(activity,shortFolder,phase)
            val target=File(shortFolder,phase).apply {check(isDirectory || mkdirs())}
            val frame=frames.screenshotMeasuredShortActivity(activity,root(activity),File(target,"window.png")) {shortDetailGeometry(activity)}
            check(frame.proof.getInt("protocolVersion")==2 && frame.proof.getBoolean("accepted"))
            File(target,"geometry.json").writeText(frame.target.toString(2))
            return frame.target.getJSONObject("shortDetail") to shortFrameRefs(specialRoot,target)
        }
        fun requestVisibleViewport() {
            val x=viewport.scrollX;val y=viewport.scrollY
            viewport.requestRectangleOnScreen(Rect(x,y,x+viewport.width,y+viewport.height),true)
        }
        val reached=JSONArray();var restored:JSONObject?=null;var failure:Throwable?=null
        try {
            val plot=initial.getJSONArray("plotBoundsPx")
            main {
                viewport.scrollTo(0,kotlin.math.ceil(chart.top+plot.getDouble(1)).toInt())
                requestVisibleViewport()
            }
            val (plotState,plotRef)=capture("chart-plot-reachable")
            check(plotState.getBoolean("chartMappingVerified") && plotState.getDouble("visiblePlotHeightDp")>=96.0 &&
                plotState.getDouble("visiblePlotWidthPx")>0.0 &&
                plotState.getInt("chartViewportHeightPx")>=HoyiUi.dp(activity,96)) {
                "M7 short Detail did not expose 96dp of actual Canvas plot" }
            reached.put(JSONObject().put("semanticKey","plot").put("capture",plotRef)
                .put("visiblePlotHeightDp",plotState.getDouble("visiblePlotHeightDp")))
            val operations=initial.getJSONArray("canvasTextOperations")
            for(position in 0 until operations.length()) {
                val operation=operations.getJSONObject(position)
                val index=operation.getInt("index")
                val box=operation.getJSONArray("glyphBoundsPx")
                val center=(box.getDouble(1)+box.getDouble(3))/2
                main {
                    viewport.scrollTo(0,(center-viewport.height/2.0).toInt())
                    requestVisibleViewport()
                }
                val (state,ref)=capture("chart-text-$index-reachable")
                val observed=state.getJSONArray("canvasTextOperations").getJSONObject(position)
                check(observed.getInt("index")==index &&
                    observed.getString("role")==operation.getString("role") &&
                    observed.getString("text")==operation.getString("text") &&
                    observed.getJSONArray("glyphBoundsPx").toString()==box.toString() &&
                    state.getBoolean("chartMappingVerified") && observed.getBoolean("wholeGlyph")) {
                    "M7 short Detail Canvas ${operation.getString("role")} glyph clipped" }
                reached.put(JSONObject().put("semanticKey","text-$index").put("operation",observed).put("capture",ref))
            }
        } catch(error:Throwable) {failure=error;throw error}
        finally {
            try {
                main {scrolls.forEach {(scroll,point)->scroll.scrollTo(point.first,point.second)}}
                val (state,ref)=capture("chart-restored")
                check(state.getJSONArray("scrolls").toString()==initial.getJSONArray("scrolls").toString() &&
                    state.getInt("chartIdentity")==initial.getInt("chartIdentity") &&
                    state.getInt("contentScrollIdentity")==initial.getInt("contentScrollIdentity"))
                restored=JSONObject().put("state",state).put("capture",ref)
            } catch(error:Throwable) {if(failure==null)throw error else failure.addSuppressed(error)}
        }
        return JSONObject().put("initialScrolls",initial.getJSONArray("scrolls"))
            .put("reached",reached).put("restored",requireNotNull(restored)).put("completed",true)
    }
    private fun shortWindow(activity: Activity, directory: File, scope: Scope): JSONObject {
        val old=android.view.WindowManager.LayoutParams().apply { copyFrom(activity.window.attributes) }
        val ids=nodes(root(activity)).filter { it is LegacyShotChartView || it is ListView }.map(System::identityHashCode)
        val curveSelected=if(activity is LegacyCurveActivity) field(activity,"selectedIndex") else null
        val curveFingerprint=if(activity is LegacyCurveActivity) field(activity,"selectedFingerprint") else null
        val curveArchive=if(activity is LegacyCurveActivity) sha(scope.curveFile) else null
        val curveNative=if(activity is LegacyCurveActivity) nativeInvariant(scope) else null
        val originalImport=if(activity is LegacyCurveActivity) observation(action(activity,R.string.curve_import_legacy)).getJSONArray("rectPx").toString() else null
        val report=JSONObject().put("case","short-window").put("realWindowResize",true)
            .put("permanentListAndChartIdentity",true).put("acceptanceStatus","PASS_PROTOCOL2_ONLY_NOT_VISUAL")
            .put("componentOnly",false).put("originalWindowLayout",JSONArray(listOf(old.width,old.height,old.gravity,old.x,old.y)))
        var originalDetail:JSONObject?=null
        var originalScrolls:List<Pair<ScrollView,Pair<Int,Int>>> = emptyList()
        val nativeBefore=if(activity is LegacyHistoryDetailActivity) nativeInvariant(scope) else null
        var failure:Throwable?=null
        try {
            if(activity is LegacyHistoryDetailActivity) {
                val originalFolder=File(directory,"states/short-window-detail-original").apply { check(isDirectory || mkdirs()) }
                val original=frames.screenshot(activity,root(activity),File(originalFolder,"window.png")) {
                    shortDetailGeometry(activity) }
                check(original.proof.getBoolean("accepted") && original.proof.getInt("protocolVersion")==2)
                File(originalFolder,"geometry.json").writeText(original.target.toString(2))
                val state=original.target.getJSONObject("shortDetail");originalDetail=state
                main { originalScrolls=nodes(root(activity)).filterIsInstance<ScrollView>()
                    .map { it to (it.scrollX to it.scrollY) } }
                check(JSONArray(originalScrolls.map { (scroll,point) -> JSONObject()
                    .put("identity",System.identityHashCode(scroll)).put("tag",scroll.tag ?: JSONObject.NULL)
                    .put("x",point.first).put("y",point.second) }).toString()==state.getJSONArray("scrolls").toString())
                report.put("originalDetail",state).put("originalCapture",shortFrameRefs(directory,originalFolder))
            }
            main { activity.window.setLayout(-1,HoyiUi.dp(activity,280)) }
            stableWindow(activity,directory,"short-window")
            val folder=File(directory,"short-window").apply {check(isDirectory || mkdirs())}
            // Explicitly declared short Activity; default captures remain strict.
            val captured=frames.screenshotMeasuredShortActivity(activity,root(activity),File(folder,"window.png")) {
                if(activity is LegacyHistoryDetailActivity) shortDetailGeometry(activity) else geometry(activity) }
            check(captured.proof.getBoolean("accepted") && captured.proof.getInt("protocolVersion")==2)
            File(folder,"geometry.json").writeText(captured.target.toString(2))
            report.put("frameSync",captured.proof)
            main {
                check(nodes(root(activity)).filter { it is LegacyShotChartView || it is ListView }.map(System::identityHashCode)==ids)
                val content=root(activity)
                check(content.height<1200) { "Short window was not actually applied" }
                if(activity is LegacyHistoryDetailActivity) {
                    check(nodes(content).filterIsInstance<LegacyShotChartView>().single().visualEvidence.getDouble("plotHeightDp")>=96.0)
                }
            }
            if(activity is LegacyHistoryDetailActivity) {
                val initial=captured.target.getJSONObject("shortDetail")
                report.put("initialDetail",initial).put("initialCapture",shortFrameRefs(directory,folder))
                val badgeReachability=JSONObject()
                report.put("badgeReachability",badgeReachability)
                shortDetailBadgeReachability(activity,directory,folder,initial,badgeReachability)
                report.put("chartReachability",shortDetailChartReachability(activity,directory,folder,initial))
                val mode=initial.getString("actualPaneMode")
                check(mode=="split" || mode=="stacked")
                if(mode=="split") {
                    check(whole(initial.getJSONObject("button")) && initial.getInt("buttonHeightPx")>=HoyiUi.dp(activity,48)) {
                        "M7 split short Detail fixed full-notice not whole initially" }
                    report.put("reachabilityMode","SPLIT_FIXED_INITIAL")
                } else {
                    check(!initial.getBoolean("secondaryViewportBounded"))
                    var requested=false
                    main { val button=action(activity,R.string.ui_full_details)
                        requested=button.requestRectangleOnScreen(Rect(0,0,button.width,button.height),true) }
                    report.put("requestRectangleReturned",requested)
                    stableWindow(activity,folder,"full-notice-reachable")
                    val reachFolder=File(folder,"reachable").apply { check(isDirectory || mkdirs()) }
                    val reached=frames.screenshotMeasuredShortActivity(activity,root(activity),File(reachFolder,"window.png")) {
                        shortDetailGeometry(activity) }
                    check(reached.proof.getBoolean("accepted") && reached.proof.getInt("protocolVersion")==2)
                    File(reachFolder,"geometry.json").writeText(reached.target.toString(2))
                    val state=reached.target.getJSONObject("shortDetail")
                    report.put("reachabilityMode","STACKED_REAL_SUPPORT_SCROLL")
                        .put("reachableCapture",shortFrameRefs(directory,reachFolder)).put("reachableDetail",state)
                    check(state.getString("actualPaneMode")=="stacked" &&
                        state.getInt("buttonIdentity")==initial.getInt("buttonIdentity") &&
                        state.getInt("chartIdentity")==initial.getInt("chartIdentity") &&
                        state.getJSONArray("listIdentities").toString()==initial.getJSONArray("listIdentities").toString() &&
                        state.getInt("supportingScrollIdentity")==initial.getInt("supportingScrollIdentity") &&
                        state.getInt("windowTokenIdentity")==initial.getInt("windowTokenIdentity") &&
                        state.getInt("buttonHeightPx")>=HoyiUi.dp(activity,48) && whole(state.getJSONObject("button"))) {
                        "M7 stacked short Detail original full-notice not actually reached" }
                }
            }
            val disclosure=if(activity is LegacyCurveActivity) {
                curveDisclosure(activity,scope,folder,true)
                disclosureRef(directory,folder)
            } else JSONObject.NULL
            report.put("curveDisclosureRef",disclosure)
        } catch(error:Throwable) {
            failure=error
            if(activity is LegacyHistoryDetailActivity) {
                try {
                    File(directory,"short-window/badge-reachability-diagnostic.json").writeText(
                        report.optJSONObject("badgeReachability")?.toString(2) ?: "{}")
                } catch(saveError:Throwable) {error.addSuppressed(saveError)}
            }
            throw error
        }
        finally {
            try {
                main { activity.window.attributes=old }
                stableWindow(activity,directory,"short-window-restored")
                main { originalScrolls.forEach { (scroll,point) -> scroll.scrollTo(point.first,point.second) } }
                if(originalScrolls.isNotEmpty()) stableWindow(activity,directory,"short-window-scroll-restored")
                if(activity is LegacyCurveActivity) {
                    captureState(activity,directory,"short-window-restored")
                    main {
                        check(field(activity,"selectedIndex")==curveSelected && field(activity,"selectedFingerprint")==curveFingerprint)
                        check(observation(action(activity,R.string.curve_import_legacy)).getJSONArray("rectPx").toString()==originalImport)
                        check(nodes(root(activity)).filter {it is ListView}.map(System::identityHashCode)==ids)
                        check(activity.window.attributes.width==old.width && activity.window.attributes.height==old.height &&
                            activity.window.attributes.gravity==old.gravity && activity.window.attributes.x==old.x && activity.window.attributes.y==old.y)
                    }
                    check(sha(scope.curveFile)==curveArchive && nativeInvariant(scope)==curveNative)
                }
                if(activity is LegacyHistoryDetailActivity && originalDetail!=null) {
                    val restoredFolder=File(directory,"states/short-window-detail-restored").apply { check(isDirectory || mkdirs()) }
                    val restored=frames.screenshot(activity,root(activity),File(restoredFolder,"window.png")) {
                        shortDetailGeometry(activity) }
                    check(restored.proof.getBoolean("accepted") && restored.proof.getInt("protocolVersion")==2)
                    File(restoredFolder,"geometry.json").writeText(restored.target.toString(2))
                    val state=restored.target.getJSONObject("shortDetail"); val original=requireNotNull(originalDetail)
                    report.put("restoredCapture",shortFrameRefs(directory,restoredFolder)).put("restoredDetail",state)
                    check(state.getJSONArray("scrolls").toString()==original.getJSONArray("scrolls").toString() &&
                        state.getString("actualPaneMode")==original.getString("actualPaneMode") &&
                        state.getInt("activityIdentity")==original.getInt("activityIdentity") &&
                        state.getInt("windowIdentity")==original.getInt("windowIdentity") &&
                        state.getInt("decorIdentity")==original.getInt("decorIdentity") &&
                        state.getInt("windowTokenIdentity")==original.getInt("windowTokenIdentity") &&
                        state.getInt("chartIdentity")==original.getInt("chartIdentity") &&
                        state.getJSONArray("listIdentities").toString()==original.getJSONArray("listIdentities").toString() &&
                        state.getJSONArray("windowLayout").toString()==JSONArray(listOf(old.width,old.height,old.gravity,old.x,old.y)).toString() &&
                        nativeInvariant(scope)==nativeBefore && scope.readOnlyService()) {
                        "M7 short Detail scroll/Window/identity/business not restored" }
                }
            } catch(restoreError:Throwable) {if(failure==null)throw restoreError else failure.addSuppressed(restoreError)}
        }
        return report
    }
    private fun specials(scope: Scope, page: String, directory: File): JSONObject {
        val cases=JSONArray(); val nativeBefore=nativeInvariant(scope)
        if(page=="curve") {
            scope.legacyCurves.import(scope.curveArchive(missing=true).inputStream())
            var activity=start(LegacyCurveActivity::class.java)
            captureState(activity,directory,"missing-parameters")
            main { val values=nodes(root(activity)).filterIsInstance<TextView>().filter { it.tag?.toString()?.endsWith("/number")==true }
                check(values.size==4 && values.all { it.text.toString()==activity.getString(R.string.settings_unknown) }) }
            cases.put(JSONObject().put("case","missing-parameters").put("noInventedZeroOrStage",true)); close(activity)
            scope.legacyCurves.import(scope.curveArchive(long=true).inputStream())
            activity=start(LegacyCurveActivity::class.java); captureState(activity,directory,"long-name-category")
            val longFolder=File(directory,"long-name-category").apply {check(isDirectory || mkdirs())}
            curveDisclosure(activity as LegacyCurveActivity,scope,longFolder,false)
            cases.put(JSONObject().put("case","long-name-category").put("actualLegalArchive",true)
                .put("curveDisclosureRef",disclosureRef(directory,longFolder)))
            cases.put(shortWindow(activity,directory,scope)); close(activity)
            check(scope.curveFile.delete())
            activity=start(LegacyCurveActivity::class.java); captureState(activity,directory,"not-imported")
            main {
                val empty = field(activity, "emptyState") as View
                val collection = field(activity, "collection") as View
                check(empty.isShown && !collection.isShown)
                check((field(activity,"adapter") as android.widget.ArrayAdapter<*>).count == 0)
                val import = action(activity, R.string.curve_import_legacy)
                check(generateSequence<View>(import) { it.parent as? View }.any { it === empty })
                LanguageUiLayoutChecks.textFits(field(activity, "emptyMessage") as TextView, "legacy curve empty-state description")
            }
            cases.put(JSONObject().put("case","not-imported").put("emptyDistinctFromReadFailure",true)); close(activity)
            scope.curveFile.writeBytes(byteArrayOf(0xc3.toByte(),0x28))
            activity=start(LegacyCurveActivity::class.java); captureState(activity,directory,"bad-file-read-failure")
            main { check((field(activity,"emptyTitle") as TextView).text.toString()==activity.getString(R.string.legacy_curve_failed)) }
            cases.put(JSONObject().put("case","bad-file-read-failure").put("notEmptySuccess",true)); close(activity)
            // Known owned cache archive, not an original data rollback.
            scope.legacyCurves.import(scope.mainCurves.inputStream())
            val imports=archiveImports(scope,directory,true)
            (0 until imports.length()).forEach { cases.put(imports.getJSONObject(it)) }
        } else {
            if(page=="history") {
                sourcesBusiness(scope,directory)
                cases.put(JSONObject().put("case","three-sources").put("journalAndLocalRealRouteRecreatedReturned",true))
                val imports=archiveImports(scope,directory,false)
                (0 until imports.length()).forEach { cases.put(imports.getJSONObject(it)) }
            }
            val long=scope.mainShot.copy(profileName="经典浓缩长名称".repeat(20))
            check(scope.historyFile.delete()); scope.legacyHistory.import(LegacyHistoryCodec.encode(listOf(long)).byteInputStream())
            var activity=start(if(page=="history") LegacyHistoryActivity::class.java else LegacyHistoryDetailActivity::class.java,
                if(page=="detail") scope.mainId else null)
            captureState(activity,directory,"long-name-source")
            cases.put(JSONObject().put("case","long-name-source").put("originalSnapshotRetained",scope.legacyHistory.list().single().snapshotJson==scope.mainShot.snapshotJson))
            cases.put(shortWindow(activity,directory,scope)); close(activity)
            check(scope.historyFile.delete()); scope.legacyHistory.import(LegacyHistoryCodec.encode(emptyList()).byteInputStream())
            activity=start(if(page=="history") LegacyHistoryActivity::class.java else LegacyHistoryDetailActivity::class.java,
                if(page=="detail") scope.mainId else null)
            captureState(activity,directory,"empty-or-unavailable")
            main { if(activity is LegacyHistoryActivity) check((field(activity,"emptyTitle") as TextView).text.toString()==activity.getString(R.string.legacy_history_empty_title))
                else check(nodes(root(activity)).none { it is LegacyShotChartView }) }
            cases.put(JSONObject().put("case","empty-or-unavailable").put("noPreviousChart",true)); close(activity)
            scope.historyFile.writeText("{}")
            activity=start(if(page=="history") LegacyHistoryActivity::class.java else LegacyHistoryDetailActivity::class.java,
                if(page=="detail") scope.mainId else null)
            captureState(activity,directory,"bad-file-read-failure")
            main { if(activity is LegacyHistoryActivity) check((field(activity,"emptyTitle") as TextView).text.toString()==activity.getString(R.string.legacy_history_failed))
                else check(nodes(root(activity)).none { it is LegacyShotChartView }) }
            cases.put(JSONObject().put("case","bad-file-read-failure").put("notEmptySuccess",true)); close(activity)
            check(scope.historyFile.delete()); scope.legacyHistory.import(LegacyHistoryCodec.encode(scope.shots).byteInputStream())
            activity=start(LegacyHistoryDetailActivity::class.java)
            captureState(activity,directory,"missing-legacy-id")
            main { check(nodes(root(activity)).none { it is LegacyShotChartView }) }
            cases.put(JSONObject().put("case","missing-legacy-id").put("noPreviousChart",true)); close(activity)
        }
        check(nativeInvariant(scope)==nativeBefore && scope.readOnlyService())
        return JSONObject().put("completed",true).put("cases",cases).put("mainConfigurationCountContribution",0)
            .put("visualAcceptance","ASTRA_PENDING").put("nativeModelsUnchanged",true)
    }
    fun run(arguments: Bundle): Int {
        check(BuildConfig.MOCK_MODE && context.packageName=="io.openhoyi.mobile.mock")
        check(arguments.getString("disposableCiEmulator")=="true" && arguments.getString("freshProcessVerified")=="true")
        check(Build.HARDWARE in setOf("ranchu","goldfish") && Build.VERSION.SDK_INT>=34)
        val page=requireNotNull(arguments.getString("legacyPage")); check(page in setOf("curve","history","detail"))
        val source=requireNotNull(arguments.getString("sourceSha")); check(source.matches(Regex("[0-9a-f]{40}")))
        val theme=requireNotNull(arguments.getString("sampleTheme")); check(theme in setOf("light","dark"))
        val scale=requireNotNull(arguments.getString("expectedFontScale")).toFloat(); check(scale==1f || scale==1.3f)
        val reference=when(page) {
            "curve" -> "5dad2df70071007507e626fec6db35ac87b590a7f79f036c44af3b7ecfbf35bf"
            "history" -> "ca299170ee2a154015ca5d7894ff73e8e49c39a2d73ea48d56800ddd1899ff5e"
            else -> "35f3c2e39575558f3e3b229858d507edb016cc9e4212384557241909d968b7bb"
        }
        check(arguments.getString("referencePngSha256")==reference)
        val profile="tablet-user-landscape-$theme-font-$scale"
        val directory=File(requireNotNull(context.getExternalFilesDir(null)),"legacy-visual-migration/$source/$profile/$page").apply { check(isDirectory || mkdirs()) }
        toastLedger=ToastLedger(page,profile)
        val manifest=JSONObject().put("sourceSha",source).put("headSha",arguments.getString("headSha"))
            .put("sourceDirty",arguments.getString("sourceDirty")).put("apkSha256",arguments.getString("apkSha"))
            .put("ciRun",arguments.getString("ciRun")).put("ciJob",arguments.getString("ciJob"))
            .put("referenceDesignPngSha256",reference).put("profile",profile).put("page",page)
            .put("realProductActivity",true).put("specimenOnly",false).put("visualAcceptance","ASTRA_PENDING")
            .put("pid",android.os.Process.myPid()).put("scopePolicy","original_12Lazy_identity_before_value; scoped_owned_legal_legacy_archives; no_Service_no_Mock_clock")
        var scope: Scope?=null; var failure: Throwable?=null
        try {
            val active=Scope(directory,page);scope=active;axisScope=active;active.prepare();active.install(theme=="dark")
            File(directory,"fixture.json").writeText(active.fixture.toString(2))
            val activity=when(page) { "curve" -> start(LegacyCurveActivity::class.java)
                "history" -> start(LegacyHistoryActivity::class.java)
                else -> start(LegacyHistoryDetailActivity::class.java,active.mainId) }
            manifest.put("ownedImportToastsBeforeMain",if(requireNotNull(toastLedger).beforeMainReady()) 0 else -1)
            check(manifest.getInt("ownedImportToastsBeforeMain")==0)
            stableWindow(activity,directory,"main-ready")
            // First retain the untouched nonempty main frame, only then run any assertions or business mutation.
            val captured=frames.screenshot(activity,root(activity),File(directory,"window.png")) { geometry(activity) }
            val png=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
            android.graphics.BitmapFactory.decodeFile(File(directory,"window.png").absolutePath,png)
            manifest.put("wholeWindowPngSizePx",JSONArray(listOf(png.outWidth,png.outHeight))).put("initialFrameSync",captured.proof).put("window",captured.target)
            check(png.outWidth==2560 && png.outHeight==1600 && captured.proof.getInt("protocolVersion")==2 && captured.proof.getBoolean("accepted"))
            val font=context.resources.openRawResource(R.font.noto_sans_sc_variable).use { input ->
                val digest=MessageDigest.getInstance("SHA-256"); val buffer=ByteArray(8192)
                while(true) { val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n) }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            check(font==TaskProductVisualStyle.FONT_SHA); manifest.put("fontSha256",font)
            main {
                val actual=captured.target
                check(actual.getDouble("fontScale").toFloat()==scale && actual.getString("uiModeNightMeaning")==theme)
                check(actual.getInt("densityDpi")==360 && actual.getString("locale").startsWith("zh") && !actual.getBoolean("imeVisible"))
                File(directory,"geometry.json").writeText(geometry(activity).toString(2)); TaskTypographyEvidence.capture(activity,directory)
                val baseline=baselinePairs(activity); File(directory,"baseline-alignment.json").writeText(baseline.toString(2))
                (0 until baseline.length()).forEach { check(baseline.getJSONObject(it).getString("status")!="FAIL") }
                if(page=="curve") {
                    check(list(activity).count==41 && field(activity,"selectedIndex")==0)
                    check(whole(observation(action(activity,R.string.curve_import_legacy))))
                } else {
                    validateChart(activity,active.mainShot)
                    val chart=nodes(root(activity)).filterIsInstance<LegacyShotChartView>().single()
                    File(directory,"canvas.json").writeText(chart.visualEvidence.toString(2))
                    if(page=="history") check(list(activity).count==41 && field(activity,"selectedId")==active.mainId)
                    check(whole(observation(action(activity,R.string.ui_full_details))))
                }
            }
            check(services().isEmpty())
            if(page=="history") mainHistoryAxisReachability(activity as LegacyHistoryActivity,active,directory,
                captured.target.getJSONObject("mainHistoryAxis"))
            if(page=="detail") { detailReachability(activity,directory); close(activity) } else listBusiness(activity,active,directory)
            val special=specials(active,page,File(directory,"special-states").apply { check(isDirectory || mkdirs()) })
            File(directory,"special-states/manifest.json").writeText(special.toString(2))
            manifest.put("layoutStatus","PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE")
        } catch(error: Throwable) {
            failure=error;manifest.put("layoutStatus","FAIL").put("failure",error.stackTraceToString())
            scope?.activeActivity()?.let { activity -> try { diagnostic(activity,File(directory,"failure-context")) }
                catch(other: Throwable) { error.addSuppressed(other) } }
        } finally {
            try { scope?.cleanup();manifest.put("isolationStatus",if(scope==null) "NOT_INSTALLED" else "PASS_ISOLATION_ONLY") }
            catch(error: Throwable) { manifest.put("isolationStatus","FAIL").put("cleanupFailure",error.stackTraceToString())
                if(failure==null) failure=error else failure!!.addSuppressed(error) }
            try {File(directory,"reader-drains.json").writeText(readerDrainProofs.toString(2))}
            catch(error:Throwable) {if(failure==null)failure=error else failure!!.addSuppressed(error)}
            try {File(directory,"toast-lifecycle.json").writeText(requireNotNull(toastLedger).json().toString(2))}
            catch(error:Throwable) {if(failure==null)failure=error else failure!!.addSuppressed(error)}
            manifest.put("overallStatus",if(failure==null) "PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE" else "FAIL")
            failure?.let { manifest.put("failure",it.stackTraceToString()) }
            manifest.put("fileSha256",JSONObject(directory.walkTopDown().filter { it.isFile && it!=File(directory,"manifest.json") }
                .associate { it.relativeTo(directory).path to sha(it) }))
            File(directory,"manifest.json").writeText(manifest.toString(2))
        }
        failure?.let { throw it };return 1
    }
}
