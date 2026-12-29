package io.openhoyi.mobile

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Process
import android.os.Bundle
import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import java.time.LocalDate
import io.openhoyi.session.ExtractionState
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

/** Data-only fixture across an actual OS update. Never starts an Activity, Service or BLE owner. */
internal class MockUpgradeChecks(private val test: Instrumentation) {
    private val app get() = test.targetContext.applicationContext as MobileApplication
    private val address = "AA:BB:CC:DD:EE:01"
    private val preferenceNames = listOf("appearance", "app_language", "brew_feedback", "curves", "presets",
        "devices", "scale_tool", "coffee_credentials", "coffee_credential_failures", "shot_safety", "machine_write_safety", "shot_history", "safety", "scale_tare_safety")
    private val manifest get() = File(app.filesDir, "upgrade-fixture.json")
    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun preferenceDigests() = preferenceNames.associateWith { name ->
        // Compare committed disk bytes in both processes, not pre-serialization memory values.
        // Android 34's XML indentation can append spaces after a string's final newline.
        val file = File(app.applicationInfo.dataDir, "shared_prefs/$name.xml")
        check(file.isFile) { "Committed upgrade preference file is missing: $name" }
        digest(file.readBytes())
    }
    private fun fileDigests() = app.filesDir.walkTopDown().filter { it.isFile && it != manifest }
        .associate { it.relativeTo(app.filesDir).invariantSeparatorsPath to digest(it.readBytes()) }
    private fun historyShape(): String {
        val value = prefs("shot_history").getString("entries_v1", "")!!
        return "length=${value.length} tabs=${value.count { it == '\t' }} lines=${value.count { it == '\n' }} " +
            "states=" + value.lineSequence().filter { it.isNotEmpty() }.joinToString(",") { it.split('\t').getOrNull(5).orEmpty() }
    }
    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        test.runOnMainSync { try { action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }
    fun run(phase: String) {
        check(BuildConfig.MOCK_MODE && app.packageName == "io.openhoyi.mobile.mock")
        val version = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
        when (phase) {
            "seed" -> { check(version == 1L); seed() }
            "verify" -> { check(version == 2L); verify() }
            else -> error("Unknown Mock upgrade phase")
        }
    }
    private fun seed() {
        check(preferenceNames.all { prefs(it).all.isEmpty() }) { "Upgrade seed requires empty Mock preferences" }
        check(app.filesDir.listFiles().orEmpty().isEmpty()) { "Upgrade seed must not overwrite existing files" }
        check(prefs("appearance").edit().putBoolean("dark", true).commit())
        // One retired persisted language exercises the generic upgrade fallback without rewriting stored bytes.
        check(prefs("app_language").edit().putString("tag", "es").commit())
        check(app.feedbackPreferences.setEnabled(true))
        check(prefs("curves").edit().putString("selected", "factory-v3-001").commit())
        check(prefs("presets").edit().putString("slot_1", "factory-v3-002").commit())
        check(prefs("devices").edit().putString("scale", "AA:BB:CC:DD:EE:02")
            .putString("scaleProtocol", io.openhoyi.session.FelicitaReadOnlyScaleProtocolAdapter.id).commit())
        check(prefs("scale_tool").edit().putBoolean("one_decimal", true).commit())
        check(prefs("curves").edit().putString("sort", CurveSortMode.MOST_USED.name).commit())
        check(io.openhoyi.bluetooth.SharedPreferenceTareStorage(app).write(true))
        check(prefs("safety").edit().putBoolean("asked_for_notifications", true).commit())
        check(CoffeeCredentialStore(app).save(address, "123456")) { "Fixture credential could not be stored" }
        check(prefs("coffee_credentials").all.values.none { it == "123456" }) { "Credential must be encrypted" }
        SharedPreferencesCoffeeFailureStore(app).write(address, 1)
        check(RecoveryPreferenceStorage.shot(app).write(io.openhoyi.session.ShotRecoveryState.Record(true,address)))
        check(RecoveryPreferenceStorage.machine(app).write(io.openhoyi.session.MachineWriteRecoveryState.Record(io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING,address)))
        val now = System.currentTimeMillis()
        val ids = listOf("upgrade-ended", "upgrade-active").iterator()
        val history = ShotHistory(object : ShotHistory.Storage {
            override fun read() = prefs("shot_history").getString("entries_v1", "")!!
            override fun write(value: String) { check(prefs("shot_history").edit().putString("entries_v1", value).commit()) }
        }, newId = { ids.next() })
        history.begin("factory-v3-001", now - 40000, 1)
        history.transition(ExtractionState.ENDED_OBSERVED, "manual_stop", 3570, now - 20000)
        history.begin("factory-v3-002", now - 10000, 2)
        history.transition(ExtractionState.RUNNING, null, null, now - 9000)
        val points = listOf(ShotPoint(0, 10, 20, 0, 9100, 0, 0), ShotPoint(1000, 60, 30, 40, 9100, 3570, 100))
        val samples = ShotSamplesStore(File(app.filesDir, "shot_samples"))
        samples.save("upgrade-ended", points)
        samples.save("upgrade-active", points)
        File(app.filesDir, "shot_samples/samples-upgrade-orphan.tsv")
            .writeText("# openhoyi-shot-points-v1\n0\t10\t20\t0\t9100\t0\n1000\t60\t30\t40\t9100\t3570\n")
        app.legacyCurves.import(ByteArrayInputStream("""{"format":"openhoyi-legacy-curves-v1","factoryVersion":3,"items":[{"name":"Upgrade fixture","category":"mine","factory":false,"temp":93,"flow":70,"weight":360,"seg":2,"press1":9,"flow1":30,"press2":6,"flow2":40,"futureField":true}]}""".toByteArray()))
        app.legacyHistory.import(ByteArrayInputStream("""{"version":1,"items":[{"id":"upgrade-legacy","createdAt":$now,"durationSec":18,"chartSlot":6,"profileName":"Upgrade fixture","points":{"t":[0,1],"press":[0,2],"flow":[0,1],"wFlow":[0,1],"wTrend":[0,1]}}]}""".toByteArray()))
        val advancedAt = now - 40L * 24 * 60 * 60 * 1000
        seedAdvanced(advancedAt)
        check(fileDigests().keys.containsAll(advancedFiles))
        manifest.writeText(JSONObject().put("schema", 1).put("uid", Process.myUid()).put("advancedAt", advancedAt)
            .put("preferences", JSONObject(preferenceDigests())).put("files", JSONObject(fileDigests()))
            .put("historyShape", historyShape()).toString())
        android.util.Log.i("OpenHoyiUpgrade", "SEED preferences=14 encryptedCredential=true filesPreservedFixture=true pendingSafety=true")
    }
    private val advancedFiles = setOf("bean_inventory_v1.bin", "bean_preparation_v1.json",
        "brew_journal_v1.json", "custom_curves_v1.json", "curve_usage_v1.tsv")
    private val advancedBatch get() = BeanBatch("upgrade-batch", Bean("upgrade-bean", "Upgrade coffee"), 250000,
        LocalDate.of(2026, 9, 1), LocalDate.of(2026, 8, 28), LocalDate.of(2026, 9, 2))
    private val advancedNotes get() = BrewJournal.Notes("upgrade-bean", "Upgrade coffee", 18000,
        "E6 12", "Tracked as expected", "Sweet", "Slightly coarser")
    private val advancedDraft get() = CustomCurveDocument("draft-00000000-0000-4000-8000-000000000001",
        "Upgrade local recipe", 93, 3600, CustomCurveDocument.ControlMode.FLOW_RAW,
        listOf(CustomCurveDocument.Stage(30, 100), CustomCurveDocument.Stage(90, 400)))
    private fun advancedMarker(phase:String) = test.sendStatus(0, Bundle().apply {
        putString("stream", "MOCK_UPGRADE_ADVANCED_${phase}_PASSED stores=5 protocolPair=true readOnlyDraft=true doseIdempotent=true\n")
    })
    private fun seedAdvanced(at:Long) {
        val inventory=app.beanInventoryResult.getOrThrow()
        inventory.addBatch("upgrade-add",advancedBatch)
        val preparation=app.beanPreparationResult.getOrThrow()
        preparation.select("upgrade-dose",advancedBatch.id,advancedBatch.bean.id,advancedBatch.bean.name,18000)
        val confirmed=preparation.confirm(inventory)
        check(preparation.confirm(inventory)==confirmed && inventory.events().size==2)
        inventory.adjust("upgrade-adjust",advancedBatch.id,-1000,"Measured remainder")
        val journal=app.journalResult.getOrThrow()
        journal.observe(BrewJournal.Observation("upgrade-permanent","factory-v3-001",at,at+30000,
            30000,"ENDED",null,3600))
        journal.edit("upgrade-permanent",advancedNotes)
        check(preparation.claim("upgrade-permanent")!=null)
        preparation.associatePending(journal,inventory)
        check(app.curveUsageResult.getOrThrow().record("upgrade-permanent","factory-v3-001",at))
        app.customCurvesResult.getOrThrow().save(advancedDraft)
        verifyAdvanced(at, "SEED")
    }
    private fun verifyAdvanced(at:Long,phase:String="VERIFY") {
        val before=advancedFiles.associateWith {digest(File(app.filesDir,it).readBytes())}
        val inventory=app.beanInventoryResult.getOrThrow()
        check(inventory.batches().single().let {it.batch==advancedBatch && it.balanceMg==231000L})
        val events=inventory.events()
        check(events.size==3 && events.map {it.eventId}==listOf("upgrade-add","upgrade-dose","upgrade-adjust"))
        check(inventory.consume("upgrade-dose",advancedBatch.id,18000)==events[1])
        check(inventory.events()==events && inventory.batches().single().balanceMg==231000L)
        val preparation=app.beanPreparationResult.getOrThrow()
        check(preparation.verifyConfirmed(inventory)==BeanPreparation.Dose("upgrade-dose",advancedBatch.id,
            advancedBatch.bean.id,advancedBatch.bean.name,18000,true,true,"upgrade-permanent",true))
        check(runCatching {preparation.select("upgrade-dose",advancedBatch.id,advancedBatch.bean.id,advancedBatch.bean.name,18000)}.isFailure)
        val entry=requireNotNull(app.journalResult.getOrThrow().find("upgrade-permanent"))
        check(entry.notes==advancedNotes && entry.observation.startedAtMs==at && entry.observation.status=="ENDED")
        val ledger=app.curveUsageResult.getOrThrow()
        check(ledger.stats("factory-v3-001")==CurveUsageStats(1,at))
        check(!ledger.record("upgrade-permanent","factory-v3-001",at))
        val custom=app.customCurvesResult.getOrThrow()
        check(custom.find(advancedDraft.id)==advancedDraft)
        check(custom.importDocument(advancedDraft).status==CustomCurveStore.ImportStatus.ALREADY_EXISTS)
        val item=requireNotNull(app.curves.find(advancedDraft.id))
        check(!app.curves.canStart(item) && app.curves.resolve(item.id,true)==null)
        check(prefs("curves").getString("sort",null)==CurveSortMode.MOST_USED.name)
        check(prefs("scale_tool").getBoolean("one_decimal",false))
        val selected=io.openhoyi.session.ScaleSelectionPolicy.remembered(prefs("devices").getString("scale",null),
            prefs("devices").getString("scaleProtocol",null))
        check(selected==io.openhoyi.session.ScaleSelection("AA:BB:CC:DD:EE:02",io.openhoyi.session.FelicitaReadOnlyScaleProtocolAdapter.id))
        check(before==advancedFiles.associateWith {digest(File(app.filesDir,it).readBytes())}) {
            "Advanced readback or idempotent retry rewrote persisted data"
        }
        advancedMarker(phase)
    }

    private fun verify() {
        check(manifest.isFile) { "Upgrade seed manifest is missing" }
        val expected = JSONObject(manifest.readText())
        check(expected.getInt("schema") == 1 && expected.getInt("uid") == Process.myUid()) { "Upgrade UID changed" }
        fun compare(field: String, actual: Map<String, String>) {
            val prior = expected.getJSONObject(field)
            val keys = prior.keys().asSequence().toSet()
            check(keys.isNotEmpty() && actual.keys.containsAll(keys)) { "Upgrade state disappeared" }
            keys.forEach { key -> check(prior.getString(key) == actual[key]) { "Upgrade $field content changed: $key" } }
        }
        // Inspect original bytes before loading models that intentionally reconcile interrupted history.
        android.util.Log.i("OpenHoyiUpgrade", "HISTORY expected=${expected.getString("historyShape")} actual=${historyShape()}")
        compare("preferences", preferenceDigests())
        compare("files", fileDigests())
        check(CoffeeCredentialStore(app).read(address.lowercase()) == "123456") { "Encrypted fixture credential did not survive" }
        check(CoffeeCredentialRetryGate(store = SharedPreferencesCoffeeFailureStore(app)).mayUse(address))
        check(SharedPreferencesCoffeeFailureStore(app).read(address) == 1)
        check(app.languagePreferences.current == AppLanguage.CHINESE) { "Unsupported stored language must fall back to Chinese" }
        check(app.feedbackPreferences.enabled)
        val entries = app.history.entries
        check(entries.size == 2)
        check(entries.single { it.id == "upgrade-ended" }.let { it.status == ShotHistory.Status.ENDED && it.weightHundredthsGram == 3570 })
        check(entries.single { it.id == "upgrade-active" }.let { it.status == ShotHistory.Status.UNKNOWN && it.endedAtMs == null })
        check(app.samples.load("upgrade-ended").last().weightHundredthsGram == 3570)
        check(app.samples.load("upgrade-active").size == 2 && app.samples.load("upgrade-orphan").size == 2)
        check(app.legacyCurves.load()?.curves?.single()?.name == "Upgrade fixture")
        check(app.legacyHistory.list().single().id == "upgrade-legacy")
        onMain {
            val guardedContext = object : ContextWrapper(app) {
                override fun getSystemService(name: String): Any? {
                    check(name != BLUETOOTH_SERVICE) { "Upgrade check may not access Bluetooth" }
                    return super.getSystemService(name)
                }
                override fun startService(intent: Intent) = error("No Service dispatch in upgrade checks")
                override fun startForegroundService(intent: Intent) = error("No Service dispatch in upgrade checks")
                override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int) = error("No component dispatch in upgrade checks")
                override fun startActivity(intent: Intent) = error("No Activity dispatch in upgrade checks")
                override fun startActivity(intent: Intent, options: android.os.Bundle?) = error("No Activity dispatch in upgrade checks")
                override fun stopService(intent: Intent) = error("No Service dispatch in upgrade checks")
            }
            val subject = MobileService()
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }.invoke(subject, guardedContext)
            val mockField = MobileService::class.java.getDeclaredField("mock").apply { isAccessible = true }
            val originalMock = mockField.get(subject)
            check(originalMock != null)
            try {
                // A detached Mock Service constructs a runtime, but never owns a BLE/session lifecycle.
                mockField.set(subject, null)
                for (field in listOf("hub", "mock")) check(MobileService::class.java.getDeclaredField(field)
                    .apply { isAccessible = true }.get(subject) == null)
                // Shot recovery keeps machineControlSafetyMessage non-null; persisted SETTING stays quiet.
                check(subject.machineControlSafetyMessage != null && subject.machineWriteSafetyMessage == null)
            } finally { mockField.set(subject, originalMock) }
        }
        verifyAdvanced(expected.getLong("advancedAt"))
        check(prefs("shot_safety").getBoolean("unresolved_shot", false))
        check(prefs("machine_write_safety").getString("pending_kind", null) == "SETTING")
        check(File(app.noBackupFilesDir,"pending_shot.json").isFile && File(app.noBackupFilesDir,"pending_machine_write.json").isFile)
        check(RecoveryPreferenceStorage.shot(app).read()==io.openhoyi.session.ShotRecoveryState.Record(true,address))
        check(RecoveryPreferenceStorage.machine(app).read()==io.openhoyi.session.MachineWriteRecoveryState.Record(io.openhoyi.session.MachineWriteRecoveryState.Kind.SETTING,address))
        check(File(app.noBackupFilesDir,"scale_tare_pending").isFile)
        val tareStorage=io.openhoyi.bluetooth.SharedPreferenceTareStorage(app)
        check(tareStorage.read())
        check(io.openhoyi.session.StandaloneTare(tareStorage) { 0L }.state==io.openhoyi.session.StandaloneTare.State.UNKNOWN)
        android.util.Log.i("OpenHoyiUpgrade", "TARE_RECOVERY preserved=true restoredUnknown=true noOwner=true")
        android.util.Log.i("OpenHoyiUpgrade", "VERIFY uid=true encryptedCredential=true history=true samplesV1V2=true importedFiles=true pendingControlBlocked=true noOwner=true")
    }
}
