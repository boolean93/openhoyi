package io.openhoyi.mobile

import android.app.Instrumentation
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import io.openhoyi.bluetooth.NativeDeviceHub
import io.openhoyi.protocol.*
import io.openhoyi.session.*
import io.openhoyi.trace.TraceStore
import java.io.File
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end verification for:
 * 1) Detached real MobileService + NativeDeviceHub + DeviceSession + HoyiCodec (fake GATT, deterministic clock):
 *    - Post-0x08 delayed (+350ms) settings refresh & bounded retry (+1850ms) when first 0x01 is dropped
 *    - Dock / Start / Preheat explicit fallback refresh when both post-0x08 syncs fail
 *    - PR #264 regressions: no unsolicited 0x01 polling on 7f ff unset schedule, deferred start across readback gap
 * 2) Real Unicorn STM32F103 firmware VM running factory firmware.bin through real MobileService:
 *    - PR #264 no unsolicited 0x01 on factory 7f ff schedule
 *    - Cafe mode 0x08 lever recipe -> delayed 0x01 -> real STM32 0x83 0x01 -> immediate brew start & stop
 *    - PR #261 weekly sleep 0x09 write + 0x83 0x40/0x80 readback confirmation
 *    - PR #264 brew temperature 0x04 write + 0x83 0x01 confirmation
 */
internal class LeverRecipeRefreshAndVmChecks(private val test: Instrumentation) {
    private fun field(subject: Any, name: String) =
        subject.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun withChecksum(bytes: ByteArray): ByteArray {
        val copy = bytes.copyOf()
        var x = 0
        for (i in 0 until copy.lastIndex) x = x xor (copy[i].toInt() and 0xFF)
        copy[copy.lastIndex] = x.toByte()
        return copy
    }

    private fun settingsBytes(firmware: Int = 0x16, flags: Int = 0x38, brewC: Int = 92, steamC: Int = 125, cups: Int = 27): ByteArray =
        withChecksum(
            byteArrayOf(
                0x83.toByte(), 0x01, firmware.toByte(), flags.toByte(),
                brewC.toByte(), 0x00, steamC.toByte(), 0x3C, 0x00,
                (cups shr 8).toByte(), (cups and 0xFF).toByte(), 0x00, 0x00,
            ),
        )

    private fun idleBytes(brewTempHundredths: Int = 9200, cups: Int = 27): ByteArray =
        withChecksum(
            byteArrayOf(
                0x40, 0x00,
                (brewTempHundredths shr 8).toByte(), (brewTempHundredths and 0xFF).toByte(),
                0x30, 0xBD.toByte(), 0x69, 0x0D, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                (cups shr 8).toByte(), (cups and 0xFF).toByte(), 0x03, 0x7B, 0x00,
            ),
        )

    private inner class DetachedHarness(
        val initialFlags: Int = 0x38,
        val initialBrewTempHundredths: Int = 9200,
        val enableV2Split: Boolean = false,
    ) : AutoCloseable {
        val app = test.targetContext.applicationContext as MobileApplication
        val id = UUID.randomUUID().toString()
        val address = "AA:BB:CC:DD:EE:16"
        val names = listOf("shot_safety", "machine_write_safety", "temperature_confirmation", "curves", "machine_lever_recipes")
        val fixtures = names.associateWith { "lever_refresh_${id}_$it" }
        val folder = File(app.cacheDir, "lever-refresh-$id").apply { mkdirs() }
        val journal = TraceStore(folder)
        val calls = mutableListOf<Triple<Long, Long, GattOperation>>()
        val clock = DetachedCoreClock()
        var now: Long
            get() = clock.now
            set(value) {
                val delta = value - clock.now
                if (delta > 0) clock.advance(delta) {}
            }
        lateinit var instance: MobileService
        lateinit var hub: NativeDeviceHub
        lateinit var session: DeviceSession
        lateinit var watchShot: Runnable

        private val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = File(folder, "no-backup").apply { mkdirs() }
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = error("No system service: $name")
            override fun checkSelfPermission(permission: String): Int = error("No BLE permission access")
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences(fixtures[name] ?: "lever_refresh_${id}_$name", mode)
            override fun startService(intent: Intent): ComponentName? = error("No component dispatch")
            override fun startForegroundService(intent: Intent): ComponentName? = error("No component dispatch")
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean = error("No component dispatch")
            override fun startActivity(intent: Intent) = error("No component dispatch")
            override fun startActivity(intent: Intent, options: Bundle?) = error("No component dispatch")
            override fun stopService(intent: Intent): Boolean = error("No component dispatch")
        }

        val profile: CurveProfile = requireNotNull(
            app.curves.resolve("factory-v3-001", scaleConnected = false, slot = 7),
        )
        val leverProfile: CurveProfile = requireNotNull(
            MachineLeverRecipeResolver.resolve(app.curves, profile.id, scaleMode = false)?.wireProfile,
        )

        init {
            check(BuildConfig.MOCK_MODE && app.packageName == "io.openhoyi.mobile.mock")
            check(app.getSharedPreferences(fixtures.getValue("curves"), Context.MODE_PRIVATE).edit()
                .putString("selected", profile.id).commit())
            check(app.getSharedPreferences(fixtures.getValue("shot_safety"), Context.MODE_PRIVATE).edit()
                .putBoolean("unresolved_shot", false).commit())
            instance = MobileService()
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }.invoke(instance, context)
            Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }.set(instance, app)
            field(instance, "logs").set(instance, journal)
            field(instance, "mock").set(instance, null)
            field(instance, "fixtureClock").set(instance, clock)
            val effects = DetachedShotEffects(clock)
            field(instance, "fixtureShotEffects").set(instance, effects)
            field(instance, "history").set(instance, effects.history)
            MobileService::class.java.getDeclaredMethod("initializePinnedMachineOperations")
                .apply { isAccessible = true }.invoke(instance)
            field(instance, "fixtureLeverRecipes").set(
                instance,
                MachineLeverRecipeStore(object : MachineLeverRecipeStore.Storage {
                    var raw: String? = null
                    override fun read(): String? = raw
                    override fun write(value: String): Boolean { raw = value; return true }
                }),
            )
            val onCoffee = MobileService::class.java.getDeclaredMethod("onCoffeeFrame", HoyiMessage::class.java, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val onState = MobileService::class.java.getDeclaredMethod("onDeviceState", DeviceRole::class.java, DeviceState::class.java)
                .apply { isAccessible = true }
            if (enableV2Split) {
                field(instance, "v2SettingEvidence").setBoolean(instance, true)
                field(instance, "splitAdmissionEnabled").setBoolean(instance, true)
            }
            hub = NativeDeviceHub(
                context,
                legacyVerifiedStartFrames = app.curves.legacyVerifiedStartFrames,
                onState = { role, state -> onState.invoke(instance, role, state) },
                onCoffeeTimed = { frame, atMs -> onCoffee.invoke(instance, frame, atMs) },
                trackCoffeeDelivery = enableV2Split,
            )
            field(instance, "hub").set(instance, hub)
            field(instance, "running").setBoolean(instance, true)
            watchShot = field(instance, "watchShot").get(instance) as Runnable
            val coffeeDev = hubDevice(hub, "coffee")
            session = coffeeDev.session
            val coffeeQueue = field(session, "queue").get(session) as GattQueue
            val driver = object : GattDriver {
                override fun execute(generation: Long, token: Long, operation: GattOperation): Boolean {
                    calls += Triple(generation, token, operation)
                    return true
                }
                override fun close(generation: Long) = Unit
            }
            field(coffeeQueue, "driver").set(coffeeQueue, GuardedGattDriver(DeviceRole.COFFEE, driver))
            field(session, "clock").set(session, { clock.now })
            field(hub.extraction, "clock").set(hub.extraction, { clock.now })

            // Perform real handshake through DeviceSession so READY + settingsAt + coffeeAuthentication are live.
            hub.connectCoffee(address, CoffeeAuthentication(LocalDateTime.of(2026, 12, 9, 19, 35), "123456"))
            complete() // connect
            complete(
                OperationResult.Success(
                    listOf(
                        CharacteristicInfo(KnownGatt.coffeeWrite, true, false, false, false),
                        CharacteristicInfo(KnownGatt.coffeeNotify, false, false, true, false),
                    ),
                ),
            ) // discover
            complete() // subscribe
            complete() // auth 0x01
            receive(settingsBytes(firmware = 0x16, flags = initialFlags))
            receive(idleBytes(brewTempHundredths = initialBrewTempHundredths))
            check(instance.snapshot.coffeeState == DeviceState.READY)
            check(instance.machineBrewSettingsAvailable)
            check(instance.studioStartBlock(profile) == null || (initialFlags and 0x04 != 0))
        }

        fun complete(result: OperationResult = OperationResult.Success()) {
            val (g, t, _) = calls.last()
            session.onComplete(g, t, result)
        }

        fun receive(frame: ByteArray) {
            session.onNotification(session.generation, KnownGatt.coffeeNotify, frame, now)
        }

        fun writesByOpcode(opcode: Int): List<GattOperation.Write> =
            calls.mapNotNull { it.third as? GattOperation.Write }
                .filter { (it.bytes.firstOrNull()?.toInt() ?: -1) and 0xFF == opcode }

        override fun close() {
            runCatching { field(instance, "handler").get(instance)?.let { (it as android.os.Handler).removeCallbacksAndMessages(null) } }
            runCatching { hub.close() }
            runCatching { (field(instance, "machineOperations").get(instance) as? CanonicalMachineOperationBroker)?.close() }
            runCatching { clock.close() }
            runCatching { journal.close(); journal.awaitTermination(1, TimeUnit.SECONDS) }
            fixtures.values.forEach { app.deleteSharedPreferences(it) }
            folder.deleteRecursively()
        }
    }

    fun runServiceChecks(): String {
        var summary = ""
        test.runOnMainSync {
            // 1) Cafe mode 0x08 -> delayed +350ms 0x01 dropped -> +1850ms retry recovers -> startShot succeeds
            DetachedHarness(initialFlags = 0x38).use { h ->
                val syncBefore = h.writesByOpcode(0x01).size
                var outcomeMsg: String? = null
                val submitErr = h.instance.sendLeverRecipe(h.leverProfile, h.address, "1.1.6") { outcomeMsg = it }
                check(submitErr == null) { "Lever recipe submit rejected: $submitErr" }
                check(h.writesByOpcode(0x08).size == 1)
                check(h.instance.snapshot.settingsAt == null)
                check(!h.instance.machineBrewSettingsAvailable)
                check(h.instance.studioStartBlock(h.profile) == h.app.getString(R.string.studio_settings_stale))

                h.complete() // 0x08 ATT status=0
                check(outcomeMsg == h.app.getString(R.string.lever_sent))
                // No immediate 0x01 (gives STM32 EEPROM write time).
                check(h.writesByOpcode(0x01).size == syncBefore) { "Unexpected immediate 0x01 after 0x08" }
                h.now += 349; h.session.tick()
                check(h.writesByOpcode(0x01).size == syncBefore)

                // +350ms: attempt 1 sent, ATT ACKed, machine drops it (no 0x83).
                h.now += 1; h.session.tick()
                check(h.writesByOpcode(0x01).size == syncBefore + 1)
                h.complete()
                check(!h.instance.machineBrewSettingsAvailable)

                // Keep idle fresh until +1850ms bounded retry.
                h.now += 900; h.receive(idleBytes()); h.session.tick()
                check(h.writesByOpcode(0x01).size == syncBefore + 1)
                h.now += 600; h.session.tick() // total +1850ms
                check(h.writesByOpcode(0x01).size == syncBefore + 2)
                check(h.writesByOpcode(0x08).size == 1) { "0x08 must never be replayed" }
                h.complete()
                h.now += 30; h.receive(settingsBytes(firmware = 0x16, flags = 0x38))
                check(h.instance.machineBrewSettingsAvailable)
                check(h.instance.studioStartBlock(h.profile) == null)

                // Start extraction succeeds immediately with fresh idle.
                h.receive(idleBytes())
                val startErr = h.instance.startShot(h.profile.id, h.profile.scaleMode, 7)
                check(startErr == null) { "Start after lever recovery failed: $startErr" }
                check(h.writesByOpcode(0x02).size == 1)
            }

            // 2) Both post-0x08 0x01s dropped -> expires at 6s -> Dock/Start fallback refreshBrewSettingsIfStale recovers
            DetachedHarness(initialFlags = 0x38).use { h ->
                val syncBefore = h.writesByOpcode(0x01).size
                check(h.instance.sendLeverRecipe(h.leverProfile, h.address, "1.1.6") {} == null)
                h.complete() // 0x08 done
                h.now += 350; h.session.tick(); h.complete() // attempt 1 dropped
                h.now += 1000; h.receive(idleBytes())
                h.now += 500; h.session.tick(); h.complete() // attempt 2 dropped
                check(h.writesByOpcode(0x01).size == syncBefore + 2)

                // Advance to 6000ms deadline so storedRecipeRefreshTask finishes as Unknown.
                h.now += 1500; h.receive(idleBytes()); h.session.tick()
                h.now += 1500; h.receive(idleBytes()); h.session.tick()
                h.now += 1200; h.receive(idleBytes()); h.session.tick()
                check(!h.instance.machineBrewSettingsAvailable)
                check(h.instance.studioStartBlock(h.profile) == h.app.getString(R.string.studio_settings_stale))

                // User taps Dock / Start -> fallback triggers explicit 0x01.
                check(h.instance.refreshBrewSettingsIfStale()) { "Expected fallback refreshBrewSettingsIfStale to send 0x01" }
                check(h.writesByOpcode(0x01).size == syncBefore + 3)
                h.complete()
                h.now += 30; h.receive(settingsBytes(firmware = 0x16, flags = 0x38))
                check(h.instance.machineBrewSettingsAvailable)
                check(h.instance.studioStartBlock(h.profile) == null)
                h.receive(idleBytes())
                check(h.instance.startShot(h.profile.id, h.profile.scaleMode, 7) == null)
                check(h.writesByOpcode(0x02).size == 1)
            }

            // 3) Studio mode useCurveForPreheat & prepareBrew trigger fallback when settingsAt is stale
            DetachedHarness(initialFlags = 0x3C, initialBrewTempHundredths = 8500).use { h ->
                val syncBefore = h.writesByOpcode(0x01).size
                check(h.instance.sendLeverRecipe(h.leverProfile, h.address, "1.1.6") {} == null)
                h.complete()
                h.now += 350; h.session.tick(); h.complete()
                h.now += 1000; h.receive(idleBytes(8500))
                h.now += 500; h.session.tick(); h.complete()
                h.now += 1500; h.receive(idleBytes(8500)); h.session.tick()
                h.now += 1500; h.receive(idleBytes(8500)); h.session.tick()
                h.now += 1200; h.receive(idleBytes(8500)); h.session.tick()
                check(!h.instance.machineBrewSettingsAvailable)

                val preheatMsg = h.instance.useCurveForPreheat(h.profile.id, h.profile.scaleMode, 7)
                check(preheatMsg == h.app.getString(R.string.studio_settings_stale))
                check(h.writesByOpcode(0x01).size == syncBefore + 1 + 2) { "Expected explicit 0x01 from useCurveForPreheat" }
                h.complete()
                h.now += 30; h.receive(settingsBytes(firmware = 0x16, flags = 0x3C))
                check(h.instance.machineBrewSettingsAvailable)
                h.receive(idleBytes(8500))
                val prepErr = h.instance.prepareBrew(h.profile.id, h.profile.scaleMode, 7)
                check(prepErr == null) { "Expected prepareBrew to succeed after settings recovered: $prepErr" }
                check(h.writesByOpcode(0x11).size == 1)
            }

            // 4) PR #264 regression: 7f ff unset schedule + >200s idle sends ZERO unsolicited 0x01,
            //    and deferred start across readback idle gap starts on next 0x40.
            DetachedHarness(initialFlags = 0x38).use { h ->
                h.receive(hex("8340fe7fffffff1632ffff7fffffff7fffffff99"))
                h.receive(hex("83807fffffff7fffffff7fffffff83"))
                val syncBefore = h.writesByOpcode(0x01).size
                repeat(210) {
                    h.now += 1000
                    h.receive(idleBytes())
                    h.session.tick()
                    h.watchShot.run()
                }
                check(h.writesByOpcode(0x01).size == syncBefore) {
                    "PR #264 regression: unsolicited 0x01 sent during 210s idle on 7f ff schedule"
                }
                check(h.instance.machineSettingsFresh)
                check(h.instance.machineBrewSettingsAvailable)

                // Post-0x83 readback idle gap (1800ms since last 0x40, within 4s gap): start defers & resumes on next 0x40.
                h.now += 100
                h.receive(settingsBytes(firmware = 0x16, flags = 0x38))
                h.now += 1700 // coffeeAt age = 1800ms > 1500ms, gapAt age = 1700ms <= 4000ms
                check(h.instance.canDeferStartAcrossReadbackGap(h.profile, h.now))
                check(h.instance.startShot(h.profile.id, h.profile.scaleMode, 7) == null)
                check(h.instance.pendingIdleFreshStartActive)
                check(h.writesByOpcode(0x02).isEmpty())
                h.now += 200
                h.receive(idleBytes())
                check(!h.instance.pendingIdleFreshStartActive)
                check(h.writesByOpcode(0x02).size == 1) { "Deferred start did not resume on fresh 0x40" }
            }

            // 5) BLE V2 split-admission weekly schedule regressions:
            //    (a) Connection > 180s still dispatches both 0x09 packets & confirms via +700ms 0x01
            //    (b) Transient >1.5s 0x40 idle gap during 0x83 0x40/0x80 burst does NOT kill Attempt 2 (+4200ms)
            //    (c) Same-connection UNKNOWN timeout + strict matching fresh pair auto-unlocks, while mismatch stays in recovery
            DetachedHarness(initialFlags = 0x38, enableV2Split = true).use { h ->
                fun encodeSleepParts(plan: WeeklySleepSchedule): Pair<ByteArray, ByteArray> {
                    var bits = 0
                    for (d in plan.days) bits = (bits or (if (d.enabled) 1 else 0)) shl 1
                    val first = withChecksum(ByteArray(20).apply {
                        this[0] = 0x83.toByte(); this[1] = 0x40; this[2] = (bits and 0xFF).toByte()
                        for (i in 0 until 4) {
                            val t = plan.days[i].time
                            this[3 + i * 4] = t.sleepHour.toByte(); this[4 + i * 4] = t.sleepMinute.toByte()
                            this[5 + i * 4] = t.wakeHour.toByte(); this[6 + i * 4] = t.wakeMinute.toByte()
                        }
                    })
                    val second = withChecksum(ByteArray(15).apply {
                        this[0] = 0x83.toByte(); this[1] = 0x80.toByte()
                        for (i in 0 until 3) {
                            val t = plan.days[i + 4].time
                            this[2 + i * 4] = t.sleepHour.toByte(); this[3 + i * 4] = t.sleepMinute.toByte()
                            this[4 + i * 4] = t.wakeHour.toByte(); this[5 + i * 4] = t.wakeMinute.toByte()
                        }
                    })
                    return first to second
                }

                val baselinePlan = WeeklySleepSchedule(List(7) { WeeklySleepDay(true, SleepDay(22, 0, 7, 0)) })
                val (baseFirst, baseSecond) = encodeSleepParts(baselinePlan)
                h.now += 1_000; h.receive(baseFirst)
                h.now += 1_000; h.receive(baseSecond)
                // Advance past 180s without any new 0x83 0x40/0x80 readback.
                h.now += 185_000; h.receive(idleBytes())
                check(h.instance.sleepScheduleFresh)

                // (a) >180s all-days update sends both 0x09 packets and confirms after +700ms 0x01.
                val targetPlan1 = WeeklySleepSchedule(List(7) { WeeklySleepDay(true, SleepDay(23, 0, 8, 0)) })
                val writes09Before = h.writesByOpcode(0x09).size
                val writes01Before = h.writesByOpcode(0x01).size
                check(h.instance.changeSleepSchedule(baselinePlan, targetPlan1, allDays = true) == null)
                check(h.writesByOpcode(0x09).size == writes09Before + 1)
                h.complete() // Packet 1 OK
                h.now += 500; h.receive(idleBytes()); h.session.tick()
                check(h.writesByOpcode(0x09).size == writes09Before + 2) {
                    "Expected Packet 2 to dispatch past 180s"
                }
                h.complete() // Packet 2 OK -> WAITING_READBACK
                check(h.instance.scheduleWriteState == SleepScheduleWriteTracker.State.WAITING_READBACK)
                h.now += 699; h.session.tick()
                check(h.writesByOpcode(0x01).size == writes01Before)
                h.now += 1; h.receive(idleBytes()); h.session.tick() // +700ms Attempt 1 (0x01)
                check(h.writesByOpcode(0x01).size == writes01Before + 1)
                h.complete()

                // (b) Simulate 1.6s 0x40 gap (firmware emitting 0x83 burst) -> must NOT cancel Attempt 2 at +4200ms!
                h.now += 1_600; h.session.tick()
                h.now += 1_900; h.receive(idleBytes()); h.session.tick() // +4200ms from Packet 2
                check(h.writesByOpcode(0x01).size == writes01Before + 2) {
                    "Transient idle gap killed Attempt 2 0x01"
                }
                h.complete()

                val (t1First, t1Second) = encodeSleepParts(targetPlan1)
                h.now += 900; h.receive(t1First)
                h.now += 1_000; h.receive(t1Second)
                check(h.instance.scheduleWriteState == SleepScheduleWriteTracker.State.CONFIRMED)
                check(h.instance.splitRecoveryChoices.isEmpty())

                // (c) Timeout into UNKNOWN -> same-connection mismatch stays locked, strict match auto-unlocks!
                val targetPlan2 = WeeklySleepSchedule(List(7) { WeeklySleepDay(true, SleepDay(23, 30, 6, 45)) })
                h.now += 500; h.receive(idleBytes())
                check(h.instance.changeSleepSchedule(targetPlan1, targetPlan2, allDays = true) == null)
                h.complete()
                h.now += 500; h.receive(idleBytes()); h.session.tick(); h.complete()
                h.now += 700; h.receive(idleBytes()); h.session.tick(); h.complete()
                h.now += 3_500; h.receive(idleBytes()); h.session.tick(); h.complete()
                // Expire 10s watchdog into UNKNOWN.
                h.now += 6_000; h.receive(idleBytes()); h.session.tick()
                check(h.instance.scheduleWriteState == SleepScheduleWriteTracker.State.UNKNOWN)
                check(h.instance.splitRecoveryChoices.isNotEmpty())
                // Same-connection non-matching readback must NOT auto-unlock.
                h.now += 500; h.receive(t1First)
                h.now += 900; h.receive(t1Second)
                check(h.instance.splitRecoveryChoices.isNotEmpty())
                // Same-connection strict matching fresh pair auto-unlocks cleanly!
                val (t2First, t2Second) = encodeSleepParts(targetPlan2)
                h.now += 500; h.receive(t2First)
                h.now += 900; h.receive(t2Second)
                check(h.instance.scheduleWriteState == SleepScheduleWriteTracker.State.CONFIRMED)
                check(h.instance.splitRecoveryChoices.isEmpty())
            }

            summary = "LEVER_REFRESH_SERVICE_CHECKS_PASSED cafeRetry=true fallbackDock=true studioFallback=true pr264NoPolling=true pr264DeferredGap=true v2WeeklyPast180sAndAutoUnlock=true"
        }
        return summary
    }

    /** Runs end-to-end protocol checks against the real Unicorn STM32F103 firmware VM on this device. */
    fun runFirmwareVmChecks(): String {
        val context = test.targetContext
        val app = context.applicationContext as MobileApplication
        check(BuildConfig.MOCK_MODE && context.packageName == "io.openhoyi.mobile.mock")

        val vmStoreClass = Class.forName("io.openhoyi.mobile.FirmwareVmStore")
        val vmStore = vmStoreClass.getDeclaredField("INSTANCE").get(null)
        val hasFirmware = vmStoreClass.getDeclaredMethod("hasFirmware", Context::class.java).invoke(vmStore, context) as Boolean
        check(hasFirmware) { "Firmware VM .bin not present in files/firmware_vm/firmware.bin" }

        val vmPrefs = context.getSharedPreferences("mock_firmware_vm", Context.MODE_PRIVATE)
        val savedVmPrefs = vmPrefs.all.toMap()
        val safetyPrefNames = listOf("machine_write_safety", "shot_safety", "machine_lever_recipes")
        val savedSafetyPrefs = safetyPrefNames.associateWith {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap()
        }
        val eepromFile = vmStoreClass.getDeclaredMethod("eepromFile", Context::class.java).invoke(vmStore, context) as File
        val savedEepromBytes = if (eepromFile.isFile) eepromFile.readBytes() else null
        val pendingMachineWriteFile = File(context.noBackupFilesDir, "pending_machine_write.json")
        val savedPendingMachineWriteBytes = if (pendingMachineWriteFile.isFile) pendingMachineWriteFile.readBytes() else null
        val pendingShotFile = File(context.noBackupFilesDir, "pending_shot.json")
        val savedPendingShotBytes = if (pendingShotFile.isFile) pendingShotFile.readBytes() else null
        val curvesPrefs = context.getSharedPreferences("curves", Context.MODE_PRIVATE)
        val hadSelectedCurve = curvesPrefs.contains("selected")
        val savedSelectedCurve = curvesPrefs.getString("selected", null)

        val vmPresetClass = Class.forName("io.openhoyi.mobile.FirmwareVmPreset")
        val factoryPreset = vmPresetClass.enumConstants!!.first { (it as Enum<*>).name == "FACTORY_UNCONFIGURED_SCHEDULE" }
        val holderClass = Class.forName("io.openhoyi.mobile.FirmwareVmSessionHolder")
        val holder = holderClass.getDeclaredField("INSTANCE").get(null)
        val coffeeDriverMethod = holderClass.getDeclaredMethod("getCoffeeDriver")
        val recentWireMethod = Class.forName("io.openhoyi.mobile.FirmwareVmCoffeeDriver").getDeclaredMethod("recentWireEntries")
        val wireEntryClass = Class.forName("io.openhoyi.mobile.FirmwareVmWireEntry")
        val entryDir = wireEntryClass.getDeclaredMethod("getDirection")
        val entryHex = wireEntryClass.getDeclaredMethod("getHex")
        val entryTs = wireEntryClass.getDeclaredMethod("getTimestampMs")

        fun wireEntries(): List<Triple<Long, String, String>> {
            val driver = coffeeDriverMethod.invoke(holder) ?: return emptyList()
            @Suppress("UNCHECKED_CAST")
            val list = recentWireMethod.invoke(driver) as List<Any>
            return list.map { Triple(entryTs.invoke(it) as Long, entryDir.invoke(it) as String, entryHex.invoke(it) as String) }
        }

        val serviceRef = AtomicReference<MobileService?>(null)
        val connected = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                serviceRef.set((binder as MobileService.LocalBinder).service)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) { serviceRef.set(null) }
        }
        var bound = false

        fun onMain(block: () -> Unit) {
            val failure = AtomicReference<Throwable?>(null)
            test.runOnMainSync {
                try {
                    block()
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
            failure.get()?.let { throw it }
        }

        fun await(stage: String, timeoutMs: Long = 15_000L, predicate: (MobileService) -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                var ok = false
                onMain {
                    val s = serviceRef.get()
                    if (s != null) ok = predicate(s)
                }
                if (ok) return
                SystemClock.sleep(50)
            }
            error("Firmware VM timeout at stage: $stage")
        }

        try {
            // Allow any startup foreground-service intent (e.g., BeanShelf Sync / Open MCP keepalive)
            // to complete startForeground() before stopping MobileService.
            SystemClock.sleep(1_000L)
            // Stop any existing MobileService, clear transient mock recovery prefs (restored in finally),
            // configure clean FACTORY_UNCONFIGURED_SCHEDULE preset & enable firmware VM.
            test.runOnMainSync { context.stopService(Intent(context, MobileService::class.java)) }
            MockFirmwareVm.releaseDrivers()
            SystemClock.sleep(300L)

            safetyPrefNames.forEach { name ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
            curvesPrefs.edit().putString("selected", "factory-v3-001").commit()
            if (pendingMachineWriteFile.isFile) pendingMachineWriteFile.delete()
            if (pendingShotFile.isFile) pendingShotFile.delete()
            vmStoreClass.getDeclaredMethod("setPreset", Context::class.java, vmPresetClass).invoke(vmStore, context, factoryPreset)
            vmStoreClass.getDeclaredMethod("setEnabled", Context::class.java, Boolean::class.javaPrimitiveType).invoke(vmStore, context, true)

            test.runOnMainSync {
                app.visibility.started("firmware-vm-check")
                val intent = Intent(context, MobileService::class.java)
                context.startService(intent)
                bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            }
            check(bound && connected.await(10, TimeUnit.SECONDS))
            onMain {
                val s = requireNotNull(serviceRef.get())
                check(s.isFirmwareVmActive) { "Bound MobileService is not running in firmware VM mode" }
            }

            // 1) Real STM32 handshake -> READY + 0x83 0x01 + 0x83 0x40/0x80 (7f ff) + 0x40 idle.
            await("vm-handshake-ready", 15_000L) { s ->
                s.snapshot.coffeeState == DeviceState.READY &&
                    s.snapshot.settings != null &&
                    s.machineBrewSettingsAvailable &&
                    s.snapshot.coffee is IdleTelemetry &&
                    s.snapshot.sleepFirst != null &&
                    s.snapshot.sleepSecond != null
            }

            // 2) PR #264 regression on real STM32: 5s idle on factory 7f ff unset schedule sends ZERO unsolicited 0x01.
            val authRxBeforeIdle = wireEntries().count { it.second == "RX" && it.third.startsWith("01 ") }
            SystemClock.sleep(5_000L)
            val authRxAfterIdle = wireEntries().count { it.second == "RX" && it.third.startsWith("01 ") }
            check(authRxAfterIdle == authRxBeforeIdle) {
                "PR #264 VM regression: unsolicited 0x01 during idle on 7f ff schedule ($authRxBeforeIdle -> $authRxAfterIdle)"
            }

            // 3) Switch real STM32 to Cafe mode (matching user's 0x38 machine) and confirm via real 0x83.
            onMain {
                val s = requireNotNull(serviceRef.get())
                val err = s.changeMachineSetting(MachineSettingChange.RunMode(studio = false))
                check(err == null) { "Failed to switch VM to Cafe mode: $err" }
            }
            await("vm-cafe-mode-confirmed", 10_000L) { s ->
                s.settingWriteState == SettingsWriteTracker.State.CONFIRMED &&
                    (s.snapshot.settings?.flags ?: 0x04) and 0x04 == 0
            }
            // Wait for fresh 0x40 idle after 0x83 burst.
            await("vm-cafe-fresh-idle", 6_000L) { s ->
                s.snapshot.coffee is IdleTelemetry && s.machineSettingsFresh
            }

            // 4) Send real 0x08 lever recipe -> verify delayed 0x01 (>=300ms) -> real STM32 0x83 0x01 -> immediate brew start & stop!
            val leverDone = CountDownLatch(1)
            val leverMsg = AtomicReference<String?>(null)
            val brewProfileRef = AtomicReference<CurveProfile?>(null)
            onMain {
                val s = requireNotNull(serviceRef.get())
                val addr = requireNotNull(s.leverDeviceAddress)
                val fw = requireNotNull(s.coffeeFirmware).toString()
                val leverProfile = requireNotNull(
                    MachineLeverRecipeResolver.resolve(app.curves, "factory-v3-001", s.leverRecipeScaleMode())?.wireProfile,
                )
                brewProfileRef.set(
                    requireNotNull(app.curves.resolve("factory-v3-001", s.snapshot.scaleState == DeviceState.READY, 7)),
                )
                val err = s.sendLeverRecipe(leverProfile, addr, fw) { msg ->
                    leverMsg.set(msg)
                    leverDone.countDown()
                }
                check(err == null) { "VM sendLeverRecipe rejected: $err" }
                check(s.snapshot.settingsAt == null) { "Expected settingsAt invalidated on 0x08 dispatch" }
            }
            check(leverDone.await(5, TimeUnit.SECONDS)) { "VM sendLeverRecipe callback timeout" }
            check(leverMsg.get() == context.getString(R.string.lever_sent)) { "Unexpected lever result: ${leverMsg.get()}" }

            // Wait for delayed +350ms 0x01 and real STM32 0x83 0x01 readback.
            val brewProfile = requireNotNull(brewProfileRef.get())
            await("vm-lever-settings-restored", 8_000L) { s ->
                s.machineBrewSettingsAvailable && s.studioStartBlock(brewProfile) == null
            }

            // Verify actual wire timing between 0x08 RX and subsequent 0x01 RX on real STM32!
            val entriesAfterLever = wireEntries()
            val last08 = entriesAfterLever.lastOrNull { it.second == "RX" && it.third.startsWith("08 ") }
                ?: error("Missing 0x08 RX in VM wire log")
            val syncAfter08 = entriesAfterLever.firstOrNull { it.second == "RX" && it.third.startsWith("01 ") && it.first >= last08.first }
                ?: error("Missing post-0x08 0x01 RX in VM wire log")
            val spacingMs = syncAfter08.first - last08.first
            check(spacingMs >= 280L) { "Post-0x08 0x01 fired too early: ${spacingMs}ms" }
            val reply83 = entriesAfterLever.firstOrNull { it.second == "TX" && it.third.startsWith("83 01 ") && it.first >= syncAfter08.first }
                ?: error("Missing real STM32 0x83 0x01 reply after post-0x08 0x01")

            // Immediately start a real extraction on the real STM32 (works even if within readback gap via PR #264 deferral!).
            onMain {
                val s = requireNotNull(serviceRef.get())
                val startProfile = requireNotNull(
                    app.curves.resolve("factory-v3-001", s.snapshot.scaleState == DeviceState.READY, 7),
                )
                val startErr = s.startShot(startProfile.id, startProfile.scaleMode, 7)
                check(startErr == null) { "VM startShot after lever recipe failed: $startErr" }
            }
            await("vm-extraction-running", 10_000L) { s ->
                s.shotState == ExtractionState.RUNNING && s.snapshot.coffee is ExtractionTelemetry
            }
            SystemClock.sleep(800L)
            onMain { requireNotNull(serviceRef.get()).stopShot() }
            await("vm-extraction-stopped", 10_000L) { s ->
                s.shotState == ExtractionState.ENDED_OBSERVED &&
                    s.snapshot.coffee is IdleTelemetry &&
                    s.machineControlSafetyMessage == null
            }

            // 5) PR #264 real-VM regression: brew temperature write (0x04) + 0x83 confirmation.
            var targetBrewC = 94
            onMain {
                val s = requireNotNull(serviceRef.get())
                targetBrewC = if ((s.snapshot.settings?.brewTemperatureC ?: 93) == 94) 92 else 94
                val err = s.changeMachineSetting(MachineSettingChange.BrewTemperature(targetBrewC))
                check(err == null) { "VM brew temp write rejected: $err" }
            }
            await("vm-brew-temp-confirmed", 10_000L) { s ->
                s.settingWriteState == SettingsWriteTracker.State.CONFIRMED &&
                    s.snapshot.settings?.brewTemperatureC == targetBrewC
            }

            // 6) PR #261 real-VM regression: explicit settings readback refreshes 0x83 0x01 + 0x83 0x40/0x80 on real STM32,
            //    while factory 7f ff schedule remains recognized as unconfigured (no unsolicited loop).
            await("vm-before-explicit-readback", 6_000L) { s ->
                s.snapshot.coffee is IdleTelemetry && s.machineSettingsFresh
            }
            var prevSettingsAt = 0L
            var prevSleepSecondAt = 0L
            onMain {
                val s = requireNotNull(serviceRef.get())
                check(SleepScheduleFreshness.isUnconfigured(s.snapshot.sleepFirst, s.snapshot.sleepSecond)) {
                    "Expected factory 7f ff schedule to be recognized as unconfigured"
                }
                prevSettingsAt = s.snapshot.settingsAt ?: 0L
                prevSleepSecondAt = s.snapshot.sleepSecondAt ?: 0L
                check(s.requestMachineSettingsReadback(includeMissingSchedule = true, force = true)) {
                    "Expected PR #261 explicit readback to dispatch 0x01"
                }
            }
            await("vm-explicit-readback-completed", 8_000L) { s ->
                (s.snapshot.settingsAt ?: 0L) > prevSettingsAt &&
                    (s.snapshot.sleepSecondAt ?: 0L) > prevSleepSecondAt &&
                    s.snapshot.coffee is IdleTelemetry
            }

            // 7) BLE v2 (trackCoffeeDelivery = true) standby delay & temperature end-to-end on real STM32F103 VM:
            //    Fresh connection receives only bootstrap 0x83 0x01 during SYNCHRONIZING (latestOrdinaryCoffeeSettings == null).
            //    Verify initial StandbyDelay & StandbyTemperature write -> post-write 0x01 refresh -> confirmed via post-READY 0x83,
            //    plus cross-reconnection bootstrap baseline on a fresh generation.
            test.runOnMainSync {
                if (bound) {
                    context.unbindService(conn)
                    bound = false
                }
                context.stopService(Intent(context, MobileService::class.java))
            }
            MockFirmwareVm.releaseDrivers()
            SystemClock.sleep(300L)
            vmStoreClass.getDeclaredMethod("setPreset", Context::class.java, vmPresetClass).invoke(vmStore, context, factoryPreset)
            vmStoreClass.getDeclaredMethod("setEnabled", Context::class.java, Boolean::class.javaPrimitiveType).invoke(vmStore, context, true)

            val v2State = AtomicReference(DeviceState.DISCONNECTED)
            val v2HubRef = AtomicReference<NativeDeviceHub?>(null)
            fun awaitV2(stage: String, timeoutMs: Long = 15_000L, predicate: (NativeDeviceHub) -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (SystemClock.elapsedRealtime() < deadline) {
                    var ok = false
                    onMain {
                        val h = v2HubRef.get()
                        if (h != null) ok = predicate(h)
                    }
                    if (ok) return
                    SystemClock.sleep(50)
                }
                error("Firmware VM BLE v2 timeout at stage: $stage (state=${v2State.get()})")
            }
            fun runV2StandbyWrite(stage: String, change: MachineSettingChange) {
                val writeDone = CountDownLatch(1)
                val writeRes = AtomicReference<OperationResult?>(null)
                val writeCut = AtomicReference<CoffeeReadbackEvidence.Setting?>(null)
                onMain {
                    val h = requireNotNull(v2HubRef.get())
                    h.writeSettingWithEvidence(change, { true }) { res, ev ->
                        writeRes.set(res)
                        writeCut.set(ev)
                        if (res is OperationResult.Success) {
                            h.refreshBoilerSettings({ true }) { _, _ -> }
                        }
                        writeDone.countDown()
                    }
                }
                check(writeDone.await(5, TimeUnit.SECONDS)) { "VM BLE v2 $stage write callback timeout" }
                check(writeRes.get() is OperationResult.Success) { "VM BLE v2 $stage write failed: ${writeRes.get()}" }
                val cut = requireNotNull(writeCut.get()) { "VM BLE v2 $stage missing readback cut" }
                awaitV2("$stage-confirmed", 10_000L) { h ->
                    val ordinary = h.latestOrdinaryCoffeeSettings ?: return@awaitV2 false
                    val cursor = h.coffeeReadbackCursor ?: return@awaitV2 false
                    cut.evaluate(change, ordinary.value, ordinary, cursor, SystemClock.elapsedRealtime()) ==
                        CoffeeReadbackEvidence.Setting.Observation.MATCH
                }
            }
            var v2InitialDelay = 0
            var v2TargetDelay = 0
            var v2TargetTemp = 0
            var v2ReconnectDelay = 0
            try {
                onMain {
                    val drivers = requireNotNull(MockFirmwareVm.createDrivers(context)) { "Failed to create VM drivers for BLE v2" }
                    val h = NativeDeviceHub(
                        context = context,
                        onState = { role, state -> if (role == DeviceRole.COFFEE) v2State.set(state) },
                        trackCoffeeDelivery = true,
                        detachedDrivers = drivers,
                    )
                    v2HubRef.set(h)
                    h.connectCoffee(
                        MockFirmwareVm.COFFEE_ADDRESS,
                        CoffeeAuthentication(LocalDateTime.now(), CoffeeConnectionGuidance.FACTORY_DEFAULT_PASSWORD),
                    )
                }
                awaitV2("v2-bootstrap-ready", 15_000L) { h ->
                    v2State.get() == DeviceState.READY &&
                        h.preheatSettingsBaseline != null &&
                        h.latestNativeIdle != null
                }
                var initialTemp = 0
                onMain {
                    val h = requireNotNull(v2HubRef.get())
                    check(h.latestOrdinaryCoffeeSettings == null) {
                        "Expected BLE v2 bootstrap 0x83 to leave latestOrdinaryCoffeeSettings null before any post-READY 0x83"
                    }
                    val baseline = requireNotNull(h.preheatSettingsBaseline).value
                    v2InitialDelay = baseline.standbyMinutes
                    initialTemp = baseline.standbyTemperatureC
                    v2TargetDelay = if (v2InitialDelay == 30) 60 else 30
                    v2TargetTemp = if (initialTemp == 65) 70 else 65
                }
                // Initial StandbyDelay on bootstrap-only connection (repro of user bug).
                runV2StandbyWrite("standby-delay-bootstrap", MachineSettingChange.StandbyDelay(v2TargetDelay, initialTemp))
                // Wait for fresh idle, then StandbyTemperature.
                awaitV2("v2-idle-after-delay", 6_000L) { h -> h.latestNativeIdle != null }
                runV2StandbyWrite("standby-temp-after-delay", MachineSettingChange.StandbyTemperature(v2TargetTemp, v2TargetDelay))

                // Disconnect & reconnect: verify new generation bootstrap 0x83 satisfies both hasNewStandbyCompanionBaseline and StandbyDelay write.
                val priorSource = AtomicReference<CoffeeReadbackSource?>(null)
                onMain {
                    val h = requireNotNull(v2HubRef.get())
                    priorSource.set(requireNotNull(h.coffeeReadbackCursor).source)
                    h.disconnectCoffee()
                }
                awaitV2("v2-disconnected", 5_000L) { v2State.get() == DeviceState.DISCONNECTED }
                onMain {
                    val h = requireNotNull(v2HubRef.get())
                    h.connectCoffee(
                        MockFirmwareVm.COFFEE_ADDRESS,
                        CoffeeAuthentication(LocalDateTime.now(), CoffeeConnectionGuidance.FACTORY_DEFAULT_PASSWORD),
                    )
                }
                awaitV2("v2-reconnected-bootstrap-ready", 15_000L) { h ->
                    v2State.get() == DeviceState.READY &&
                        h.preheatSettingsBaseline != null &&
                        h.preheatSettingsBaseline?.cursor?.source !== priorSource.get() &&
                        h.latestNativeIdle != null
                }
                onMain {
                    val h = requireNotNull(v2HubRef.get())
                    check(h.latestOrdinaryCoffeeSettings == null) {
                        "Expected reconnected BLE v2 bootstrap 0x83 to leave latestOrdinaryCoffeeSettings null"
                    }
                    val baseline = requireNotNull(h.preheatSettingsBaseline)
                    check(baseline.value.standbyMinutes == v2TargetDelay && baseline.value.standbyTemperatureC == v2TargetTemp) {
                        "Expected VM EEPROM to persist standby=${v2TargetDelay}m/${v2TargetTemp}C, got ${baseline.value.standbyMinutes}m/${baseline.value.standbyTemperatureC}C"
                    }
                    check(hasNewStandbyCompanionBaseline(priorSource.get(), baseline.value, baseline, SystemClock.elapsedRealtime())) {
                        "Expected cross-connection bootstrap 0x83 to satisfy hasNewStandbyCompanionBaseline"
                    }
                    v2ReconnectDelay = if (v2TargetDelay == 15) 120 else 15
                }
                runV2StandbyWrite("standby-delay-reconnected", MachineSettingChange.StandbyDelay(v2ReconnectDelay, v2TargetTemp))

                // 8) Real STM32F103 VM BLE v2 weekly sleep 0x09 two-packet write -> +700ms 0x01 -> 0x83 0x40/0x80 confirmation:
                //    Switch VM preset to CONFIGURED_NORMAL so a full baseline weekly schedule is present, then update all 7 days!
                onMain { v2HubRef.getAndSet(null)?.close() }
                MockFirmwareVm.releaseDrivers()
                SystemClock.sleep(200L)
                val configuredPreset = vmPresetClass.enumConstants!!.first { (it as Enum<*>).name == "CONFIGURED_NORMAL" }
                vmStoreClass.getDeclaredMethod("setPreset", Context::class.java, vmPresetClass).invoke(vmStore, context, configuredPreset)
                onMain {
                    val drivers = requireNotNull(MockFirmwareVm.createDrivers(context)) { "Failed to create VM drivers for BLE v2 weekly" }
                    val h = NativeDeviceHub(
                        context = context,
                        onState = { role, state -> if (role == DeviceRole.COFFEE) v2State.set(state) },
                        trackCoffeeDelivery = true,
                        detachedDrivers = drivers,
                    )
                    v2HubRef.set(h)
                    h.connectCoffee(
                        MockFirmwareVm.COFFEE_ADDRESS,
                        CoffeeAuthentication(LocalDateTime.now(), CoffeeConnectionGuidance.FACTORY_DEFAULT_PASSWORD),
                    )
                }
                awaitV2("v2-weekly-baseline-ready", 15_000L) { h ->
                    v2State.get() == DeviceState.READY &&
                        h.latestNativeIdle != null &&
                        WeeklySleepSchedule.fromReadback(h.latestNativeWeeklyFirst?.value, h.latestNativeWeeklySecond?.value) != null
                }
                val weeklyTarget = WeeklySleepSchedule(List(7) { WeeklySleepDay(true, SleepDay(22, 45, 7, 15)) })
                val weeklyWriteDone = CountDownLatch(1)
                val weeklyWriteRes = AtomicReference<OperationResult?>(null)
                onMain {
                    val h = requireNotNull(v2HubRef.get())
                    val expected = requireNotNull(
                        WeeklySleepSchedule.fromReadback(h.latestNativeWeeklyFirst?.value, h.latestNativeWeeklySecond?.value),
                    )
                    h.writeSleepSchedule(weeklyTarget, expected, { true }) { res ->
                        weeklyWriteRes.set(res)
                        if (res is OperationResult.Success) {
                            h.refreshSleepScheduleReadback({ true }) { _, _ -> }
                        }
                        weeklyWriteDone.countDown()
                    }
                }
                check(weeklyWriteDone.await(5, TimeUnit.SECONDS)) { "VM BLE v2 weekly 0x09 callback timeout" }
                check(weeklyWriteRes.get() is OperationResult.Success) { "VM BLE v2 weekly 0x09 failed: ${weeklyWriteRes.get()}" }
                awaitV2("v2-weekly-confirmed", 10_000L) { h ->
                    WeeklySleepSchedule.fromReadback(h.latestNativeWeeklyFirst?.value, h.latestNativeWeeklySecond?.value)?.days == weeklyTarget.days
                }
            } finally {
                onMain { v2HubRef.getAndSet(null)?.close() }
                MockFirmwareVm.releaseDrivers()
            }

            return "FIRMWARE_VM_CHECKS_PASSED spacingMs=$spacingMs reply83=${reply83.third.take(11)} pr264IdleSyncs=0 leverThenBrew=true pr264Temp=$targetBrewC pr261ExplicitReadback=true v2Standby=${v2InitialDelay}->${v2TargetDelay}m/${v2TargetTemp}C->${v2ReconnectDelay}m v2Weekly=22:45-07:15"
        } finally {
            test.runOnMainSync {
                app.visibility.stopped("firmware-vm-check", changingConfiguration = false)
                serviceRef.get()?.stopShot()
                if (bound) context.unbindService(conn)
                context.stopService(Intent(context, MobileService::class.java))
            }
            MockFirmwareVm.releaseDrivers()
            curvesPrefs.edit().apply {
                if (hadSelectedCurve) putString("selected", savedSelectedCurve) else remove("selected")
            }.commit()
            // Restore original VM prefs, safety prefs & EEPROM so tablet user state is untouched.
            savedSafetyPrefs.forEach { (name, values) ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply {
                    values.forEach { (k, v) ->
                        when (v) {
                            is Boolean -> putBoolean(k, v)
                            is String -> putString(k, v)
                            is Int -> putInt(k, v)
                            is Long -> putLong(k, v)
                        }
                    }
                }.commit()
            }
            vmPrefs.edit().clear().apply {
                savedVmPrefs.forEach { (k, v) ->
                    when (v) {
                        is Boolean -> putBoolean(k, v)
                        is String -> putString(k, v)
                        is Int -> putInt(k, v)
                        is Long -> putLong(k, v)
                    }
                }
            }.commit()
            if (savedEepromBytes != null) {
                eepromFile.writeBytes(savedEepromBytes)
            } else {
                eepromFile.delete()
            }
            if (savedPendingMachineWriteBytes != null) {
                pendingMachineWriteFile.writeBytes(savedPendingMachineWriteBytes)
            } else {
                pendingMachineWriteFile.delete()
            }
            if (savedPendingShotBytes != null) {
                pendingShotFile.writeBytes(savedPendingShotBytes)
            } else {
                pendingShotFile.delete()
            }
        }
    }
}
