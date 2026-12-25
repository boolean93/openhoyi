package io.openhoyi.mobile

import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.CoffeeAlarmCatalog
import io.openhoyi.session.DeviceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class OpenMcpDeviceStateNormalizerTest {

    private fun idle(
        sleepStateRaw: Int = 0,
        alarmBits: Int = 0,
        brewTempHundredths: Int = 9300,
    ): IdleTelemetry = IdleTelemetry(
        brewTemperatureHundredthsC = brewTempHundredths,
        steamTemperatureHundredthsC = 12500,
        brewPressureTenthsBar = 0,
        steamPressureTenthsBar = 12,
        sleepStateRaw = sleepStateRaw,
        alarmBits = alarmBits,
        cupCount = 42,
        extraSensorRaw = 0,
        raw = ByteFrame(ByteArray(0)),
    )

    private fun extraction(
        elapsedSeconds: Int = 12,
        pressureTenthsBar: Int = 90,
        flowTenthsMl: Int = 25,
        waterTenthsMl: Int = 360,
    ): ExtractionTelemetry = ExtractionTelemetry(
        slotOrPhase = 1,
        elapsedSeconds = elapsedSeconds,
        pressureTenthsBar = pressureTenthsBar,
        flowTenthsMlPerSecond = flowTenthsMl,
        totalWaterTenthsMl = waterTenthsMl,
        brewTemperatureHundredthsC = 9310,
        statusBits = 0x40,
        manualStageRaw = 0,
        raw = ByteFrame(ByteArray(0)),
    )

    private fun scaleObs(
        receivedAtMs: Long,
        hundredthsGram: Int = 1820,
        flowHundredths: Int = 15,
        batteryPercent: Int? = 85,
    ): ScaleObservation = ScaleObservation(
        hundredthsGram = hundredthsGram,
        receivedAtMs = receivedAtMs,
        capabilities = ScaleCapabilities(weight = true, tare = true, battery = batteryPercent != null),
        evidence = ScaleEvidence.VERIFIED_TRANSPORT,
        deviceFlowHundredths = flowHundredths,
        batteryPercent = batteryPercent,
        raw = ByteFrame(ByteArray(0)),
    )

    private val forbiddenStates = setOf(
        DeviceState.CONNECTING.name,
        DeviceState.DISCOVERING.name,
        DeviceState.SUBSCRIBING.name,
        DeviceState.INITIALIZING.name,
        DeviceState.SYNCHRONIZING.name,
        DeviceState.FAILED.name,
    )

    @Test
    fun transitionalStatesNeverLeakAndInitialRetryStormEmitsZeroEvents() {
        var mono = 1_000L
        var wall = 1_700_000_000_000L
        val normalizer = OpenMcpDeviceStateNormalizer(
            offlineDebounceMs = 10_000L,
            staleTelemetryMs = 15_000L,
            monotonicClockMs = { mono },
            wallClockMs = { wall },
        )

        val retrySequence = listOf(
            DeviceState.DISCONNECTED,
            DeviceState.CONNECTING,
            DeviceState.DISCOVERING,
            DeviceState.SUBSCRIBING,
            DeviceState.INITIALIZING,
            DeviceState.SYNCHRONIZING,
            DeviceState.FAILED,
            DeviceState.DISCONNECTED,
            DeviceState.CONNECTING,
            DeviceState.SUBSCRIBING,
            DeviceState.SYNCHRONIZING,
            DeviceState.FAILED,
            DeviceState.DISCONNECTED,
        )

        for (raw in retrySequence) {
            mono += 1_000L
            wall += 1_000L
            val snap = MobileSnapshot(coffeeState = raw, scaleState = raw)
            val obs = normalizer.observe(snap)
            assertTrue("No events should fire during initial retry loop ($raw)", obs.events.isEmpty())
            assertFalse("Coffee state must not leak $raw", obs.view.coffee.connectionState in forbiddenStates)
            assertFalse("Scale state must not leak $raw", obs.view.scale.connectionState in forbiddenStates)
            assertEquals(OpenMcpConnectionStatus.DISCONNECTED, obs.view.coffee.status)
            assertEquals("DISCONNECTED", obs.view.coffee.connectionState)
            assertEquals(OpenMcpConnectionStatus.DISCONNECTED, obs.view.scale.status)
            assertEquals("DISCONNECTED", obs.view.scale.connectionState)

            // Verify JSON outputs never expose raw transitional states either
            val statusJson = AiReadOnlyQuery.currentStatus(snap, mono, wall, obs.view)
            assertEquals("disconnected", statusJson.getJSONObject("machine").getString("connectionStatus"))
            assertEquals("DISCONNECTED", statusJson.getJSONObject("machine").getString("connectionState"))
            assertEquals("disconnected", statusJson.getJSONObject("scale").getString("connectionStatus"))
            assertEquals("DISCONNECTED", statusJson.getJSONObject("scale").getString("connectionState"))

            val telJson = OpenHoyiToolRegistry.buildLiveTelemetryJson(snap, mono, wall, obs.view)
            assertEquals("disconnected", telJson.getString("coffeeStatus"))
            assertEquals("DISCONNECTED", telJson.getString("coffeeState"))
            assertEquals("disconnected", telJson.getString("scaleStatus"))
            assertEquals("DISCONNECTED", telJson.getString("scaleState"))
        }

        // Stateless normalization also suppresses transitional and FAILED states
        for (raw in listOf(
            DeviceState.CONNECTING,
            DeviceState.DISCOVERING,
            DeviceState.SUBSCRIBING,
            DeviceState.INITIALIZING,
            DeviceState.SYNCHRONIZING,
            DeviceState.FAILED,
        )) {
            val snap = MobileSnapshot(coffeeState = raw, scaleState = raw)
            val statusJson = AiReadOnlyQuery.currentStatus(snap, mono, wall)
            assertEquals("offline", statusJson.getJSONObject("machine").getString("connectionStatus"))
            assertEquals("OFFLINE", statusJson.getJSONObject("machine").getString("connectionState"))
            assertEquals("offline", statusJson.getJSONObject("scale").getString("connectionStatus"))
            assertEquals("OFFLINE", statusJson.getJSONObject("scale").getString("connectionState"))
        }
    }

    @Test
    fun offlineDebounceSuppressesBriefFlapsAndCollapsesSustainedReconnectStorm() {
        var mono = 10_000L
        var wall = 1_700_000_010_000L
        val normalizer = OpenMcpDeviceStateNormalizer(
            offlineDebounceMs = 10_000L,
            staleTelemetryMs = 15_000L,
            monotonicClockMs = { mono },
            wallClockMs = { wall },
        )

        // 1. Coffee & scale come online -> exactly one device.online each
        val onlineSnap = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = idle(sleepStateRaw = 0, alarmBits = 0),
            coffeeAt = mono,
            alarmBits = 0,
            alarmAt = mono,
            scaleState = DeviceState.READY,
            scaleObservation = scaleObs(receivedAtMs = mono),
        )
        val first = normalizer.observe(onlineSnap)
        assertEquals(2, first.events.size)
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_ONLINE, first.events[0].type)
        assertEquals("coffee", first.events[0].summary.getString("device"))
        assertEquals("ready", first.events[0].summary.getString("status"))
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_ONLINE, first.events[1].type)
        assertEquals("scale", first.events[1].summary.getString("device"))

        // 2. Brief drop (< 10s debounce) with DISCONNECTED/CONNECTING/SUBSCRIBING/SYNCHRONIZING/FAILED flaps
        val dropAt = 12_000L
        val briefSteps = listOf(
            12_000L to DeviceState.DISCONNECTED,
            13_500L to DeviceState.CONNECTING,
            15_000L to DeviceState.SUBSCRIBING,
            17_000L to DeviceState.SYNCHRONIZING,
            19_000L to DeviceState.FAILED,
            21_999L to DeviceState.DISCONNECTED, // 9,999ms after drop -> still within 10,000ms debounce!
        )
        for ((t, st) in briefSteps) {
            mono = t
            wall = 1_700_000_000_000L + t
            val obs = normalizer.observe(MobileSnapshot(coffeeState = st, scaleState = st))
            assertTrue("Must not emit offline inside debounce at t=$t ($st)", obs.events.isEmpty())
            assertEquals(OpenMcpConnectionStatus.READY, obs.view.coffee.status)
            assertEquals("READY", obs.view.coffee.connectionState)
            assertFalse(obs.view.coffee.telemetryFresh)
            assertEquals(OpenMcpConnectionStatus.READY, obs.view.scale.status)
            assertEquals("READY", obs.view.scale.connectionState)
            assertEquals(dropAt + 10_000L, obs.nextDeadlineMonotonicMs)
        }

        // Recover right before debounce expires -> 0 offline/online storm events!
        mono = 21_999L
        val recovered = normalizer.observe(
            onlineSnap.copy(
                coffeeAt = mono,
                alarmAt = mono,
                scaleObservation = scaleObs(receivedAtMs = mono),
            ),
        )
        assertTrue("Recovery inside debounce must emit zero events", recovered.events.isEmpty())
        assertEquals(OpenMcpConnectionStatus.READY, recovered.view.coffee.status)
        assertTrue(recovered.view.coffee.telemetryFresh)

        // 3. Sustained drop >= 10s -> emits exactly ONE device.offline per device at exact boundary
        mono = 30_000L
        wall = 1_700_000_030_000L
        assertTrue(normalizer.observe(MobileSnapshot(coffeeState = DeviceState.DISCONNECTED, scaleState = DeviceState.DISCONNECTED)).events.isEmpty())

        mono = 39_999L
        wall = 1_700_000_039_999L
        assertTrue(normalizer.observe(MobileSnapshot(coffeeState = DeviceState.SYNCHRONIZING, scaleState = DeviceState.FAILED)).events.isEmpty())

        mono = 40_000L
        wall = 1_700_000_040_000L
        val matured = normalizer.observe(MobileSnapshot(coffeeState = DeviceState.FAILED, scaleState = DeviceState.DISCONNECTED))
        assertEquals(2, matured.events.size)
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_OFFLINE, matured.events[0].type)
        assertEquals("coffee", matured.events[0].summary.getString("device"))
        assertEquals("offline", matured.events[0].summary.getString("status"))
        assertEquals("connection_lost", matured.events[0].summary.getString("reason"))
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_OFFLINE, matured.events[1].type)
        assertEquals("scale", matured.events[1].summary.getString("device"))
        assertEquals(OpenMcpConnectionStatus.OFFLINE, matured.view.coffee.status)
        assertEquals("OFFLINE", matured.view.coffee.connectionState)
        assertEquals(OpenMcpConnectionStatus.OFFLINE, matured.view.scale.status)
        assertEquals("OFFLINE", matured.view.scale.connectionState)

        // Further DISCONNECTED <-> FAILED <-> SYNCHRONIZING <-> SUBSCRIBING oscillations stay stably OFFLINE with 0 events
        for ((idx, st) in listOf(
            DeviceState.DISCONNECTED,
            DeviceState.CONNECTING,
            DeviceState.SUBSCRIBING,
            DeviceState.SYNCHRONIZING,
            DeviceState.FAILED,
            DeviceState.DISCONNECTED,
        ).withIndex()) {
            mono = 42_000L + idx * 2_000L
            wall = 1_700_000_000_000L + mono
            val obs = normalizer.observe(MobileSnapshot(coffeeState = st, scaleState = st))
            assertTrue("Must emit zero events while already offline ($st)", obs.events.isEmpty())
            assertEquals(OpenMcpConnectionStatus.OFFLINE, obs.view.coffee.status)
            assertEquals("OFFLINE", obs.view.coffee.connectionState)
            assertEquals(OpenMcpConnectionStatus.OFFLINE, obs.view.scale.status)
            assertEquals("OFFLINE", obs.view.scale.connectionState)
        }

        // 4. Explicit manual disconnect settles immediately to DISCONNECTED without waiting 10s
        mono = 60_000L
        wall = 1_700_000_060_000L
        val backOnline = normalizer.observe(
            onlineSnap.copy(
                coffeeAt = mono,
                alarmAt = mono,
                scaleObservation = scaleObs(receivedAtMs = mono),
            ),
        )
        assertEquals(2, backOnline.events.size)
        assertTrue(backOnline.events.all { it.type == OpenMcpProtocol.EVENT_DEVICE_ONLINE })

        mono = 61_000L
        wall = 1_700_000_061_000L
        val manualDisc = normalizer.observe(
            snapshot = MobileSnapshot(coffeeState = DeviceState.DISCONNECTED, scaleState = DeviceState.DISCONNECTED),
            coffeeManualDisconnect = true,
            scaleManualDisconnect = true,
        )
        assertEquals(2, manualDisc.events.size)
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_OFFLINE, manualDisc.events[0].type)
        assertEquals("disconnected", manualDisc.events[0].summary.getString("reason"))
        assertEquals(OpenMcpConnectionStatus.DISCONNECTED, manualDisc.view.coffee.status)
        assertEquals("DISCONNECTED", manualDisc.view.coffee.connectionState)
        assertEquals(OpenMcpConnectionStatus.DISCONNECTED, manualDisc.view.scale.status)
        assertEquals("DISCONNECTED", manualDisc.view.scale.connectionState)
    }

    @Test
    fun staleReadyDistinguishesActiveOnlineSilentPhysicalSleepAndProlongedSilence() {
        var mono = 10_000L
        var wall = 1_700_000_010_000L
        val normalizer = OpenMcpDeviceStateNormalizer(
            offlineDebounceMs = 10_000L,
            staleTelemetryMs = 15_000L,
            monotonicClockMs = { mono },
            wallClockMs = { wall },
        )

        // Scenario 1: Active awake READY
        val awakeSnap = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = idle(sleepStateRaw = 0),
            coffeeAt = 10_000L,
            alarmBits = 0,
            alarmAt = 10_000L,
        )
        val s1 = normalizer.observe(awakeSnap)
        assertEquals(OpenMcpConnectionStatus.READY, s1.view.coffee.status)
        assertEquals("READY", s1.view.coffee.connectionState)
        assertTrue(s1.view.coffee.telemetryFresh)
        assertEquals("awake", s1.view.coffee.sleepState)
        assertEquals(false, s1.view.coffee.asleep)

        // Brief 3s settings-readback gap: fresh=false, still READY, no false offline event
        mono = 13_000L
        wall = 1_700_000_013_000L
        val gap = requireNotNull(normalizer.tick())
        assertTrue(gap.events.isEmpty())
        assertEquals(OpenMcpConnectionStatus.READY, gap.view.coffee.status)
        assertEquals("READY", gap.view.coffee.connectionState)
        assertFalse(gap.view.coffee.telemetryFresh)
        assertEquals(3_000L, gap.view.coffee.telemetryAgeMs)

        // Scenario 3: Non-sleep telemetry silence > 15s -> MUST NOT stay READY!
        mono = 25_001L
        wall = 1_700_000_025_001L
        val staleAwake = requireNotNull(normalizer.tick())
        assertEquals(OpenMcpConnectionStatus.OFFLINE, staleAwake.view.coffee.status)
        assertEquals("OFFLINE", staleAwake.view.coffee.connectionState)
        assertFalse(staleAwake.view.coffee.telemetryFresh)
        assertEquals(15_001L, staleAwake.view.coffee.telemetryAgeMs)
        assertEquals("unknown", staleAwake.view.coffee.sleepState)
        assertNull(staleAwake.view.coffee.asleep)
        assertEquals(1, staleAwake.events.size)
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_OFFLINE, staleAwake.events[0].type)
        assertEquals("telemetry_stale", staleAwake.events[0].summary.getString("reason"))
        assertEquals(15_001L, staleAwake.events[0].summary.getLong("telemetryAgeMs"))

        val staleStatusJson = AiReadOnlyQuery.currentStatus(awakeSnap, mono, wall, staleAwake.view).getJSONObject("machine")
        assertEquals("offline", staleStatusJson.getString("connectionStatus"))
        assertEquals("OFFLINE", staleStatusJson.getString("connectionState"))
        assertFalse(staleStatusJson.getBoolean("fresh"))
        assertFalse(staleStatusJson.getBoolean("telemetryFresh"))
        assertEquals(15_001L, staleStatusJson.getLong("telemetryAgeMs"))

        // Scenario 2a: Fresh physical sleep (sleepStateRaw=1, age <= 1500ms) -> PR #348 compatible READY + asleep
        mono = 30_000L
        wall = 1_700_000_030_000L
        val sleepSnap = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = idle(sleepStateRaw = 1),
            coffeeAt = 29_500L,
            alarmBits = 0,
            alarmAt = 29_500L,
        )
        val freshSleep = normalizer.observe(sleepSnap)
        assertEquals(OpenMcpConnectionStatus.ASLEEP, freshSleep.view.coffee.status)
        assertEquals("READY", freshSleep.view.coffee.connectionState)
        assertEquals("asleep", freshSleep.view.coffee.sleepState)
        assertEquals(true, freshSleep.view.coffee.asleep)
        assertTrue(freshSleep.view.coffee.telemetryFresh)
        assertEquals(1, freshSleep.events.size)
        assertEquals(OpenMcpProtocol.EVENT_DEVICE_ONLINE, freshSleep.events[0].type)
        assertEquals("asleep", freshSleep.events[0].summary.getString("status"))
        assertEquals(true, freshSleep.events[0].summary.getBoolean("asleep"))

        // Scenario 2b: 33 minutes silent physical sleep -> MUST report ASLEEP/asleep (NOT READY!), fresh=false, NO device.offline
        mono = 29_500L + 33L * 60L * 1000L
        wall = 1_700_000_000_000L + mono
        val silentSleep = requireNotNull(normalizer.tick())
        assertTrue("Silent physical sleep with BLE connected must not emit device.offline", silentSleep.events.isEmpty())
        assertEquals(OpenMcpConnectionStatus.ASLEEP, silentSleep.view.coffee.status)
        assertEquals("ASLEEP", silentSleep.view.coffee.connectionState)
        assertEquals("asleep", silentSleep.view.coffee.sleepState)
        assertEquals(true, silentSleep.view.coffee.asleep)
        assertFalse(silentSleep.view.coffee.telemetryFresh)
        assertEquals(33L * 60L * 1000L, silentSleep.view.coffee.telemetryAgeMs)

        val silentSleepJson = AiReadOnlyQuery.currentStatus(sleepSnap, mono, wall, silentSleep.view).getJSONObject("machine")
        assertEquals("asleep", silentSleepJson.getString("connectionStatus"))
        assertEquals("ASLEEP", silentSleepJson.getString("connectionState"))
        assertEquals("asleep", silentSleepJson.getString("sleepState"))
        assertTrue(silentSleepJson.getBoolean("asleep"))
        assertFalse(silentSleepJson.getBoolean("fresh"))
        assertFalse(silentSleepJson.getBoolean("telemetryFresh"))
        assertEquals(33L * 60L * 1000L, silentSleepJson.getLong("telemetryAgeMs"))

        // Stateless call on 33-min silent sleep also never misreports READY
        val statelessSilentSleep = AiReadOnlyQuery.currentStatus(sleepSnap, mono, wall).getJSONObject("machine")
        assertEquals("asleep", statelessSilentSleep.getString("connectionStatus"))
        assertEquals("ASLEEP", statelessSilentSleep.getString("connectionState"))
        assertEquals("asleep", statelessSilentSleep.getString("sleepState"))
        assertTrue(statelessSilentSleep.getBoolean("asleep"))
        assertFalse(statelessSilentSleep.getBoolean("telemetryFresh"))
    }

    @Test
    fun structuredAlarmsDecodeAllKeyMasksAcrossCurrentStatusLiveTelemetryAndMachineContext() {
        val now = 20_000L
        val epoch = 1_700_000_020_000L

        fun checkMask(
            bits: Int,
            expectedHex: String,
            expectedCodes: List<String>,
            expectedBlocking: Boolean,
            expectedActiveBlocking: List<String>,
            expectedZhSubstring: String,
            expectedSeverityForFirst: String,
        ) {
            val snap = MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idle(sleepStateRaw = 0, alarmBits = bits),
                coffeeAt = 19_600L,
                alarmBits = bits,
                alarmAt = 19_600L,
            )
            val statusMachine = AiReadOnlyQuery.currentStatus(snap, now, epoch).getJSONObject("machine")
            val liveTel = OpenHoyiToolRegistry.buildLiveTelemetryJson(snap, now, epoch)
            val ctx = AiReadOnlyQuery.machineContext(
                connectionState = "READY",
                settings = null,
                settingsAgeMs = null,
                weeklySleep = null,
                sleepUnconfigured = false,
                alarmBits = bits,
                presetSlots = emptyList(),
                alarmSnapshot = OpenMcpDeviceStateNormalizer.buildAlarmSnapshot(DeviceState.READY, bits, 19_600L, now),
            )

            for (payload in listOf(statusMachine, liveTel, ctx)) {
                assertEquals(bits, payload.getInt("alarmBits"))
                assertEquals(expectedHex, payload.getString("alarmHex"))
                assertTrue(payload.getBoolean("alarmFresh"))
                assertEquals(400L, payload.getLong("alarmAgeMs"))
                assertEquals(expectedBlocking, payload.getBoolean("alarmBlocking"))
                assertEquals(expectedActiveBlocking, jsonStringList(payload.getJSONArray("activeBlockingAlarms")))

                val alarmsArr = payload.getJSONArray("alarms")
                assertEquals(expectedCodes.size, alarmsArr.length())
                val codes = (0 until alarmsArr.length()).map { alarmsArr.getJSONObject(it).getString("code") }
                assertEquals(expectedCodes, codes)
                if (alarmsArr.length() > 0) {
                    val first = alarmsArr.getJSONObject(0)
                    assertEquals(expectedSeverityForFirst, first.getString("severity"))
                    assertTrue(
                        "Expected '$expectedZhSubstring' in '${first.getString("localizedMessage")}'",
                        first.getString("localizedMessage").contains(expectedZhSubstring),
                    )
                    assertTrue(first.getString("message").isNotBlank())
                }
            }
        }

        // C11 (1024)
        checkMask(1024, "0x0400", listOf("C11"), true, listOf("C11"), "水箱缺水", "blocking")
        // C14 (8192)
        checkMask(8192, "0x2000", listOf("C14"), true, listOf("C14"), "推回 OFF 档", "blocking")
        // C11 + C14 (9216)
        checkMask(9216, "0x2400", listOf("C11", "C14"), true, listOf("C11", "C14"), "水箱缺水", "blocking")
        // C16 (16384) non-blocking warning
        checkMask(16384, "0x4000", listOf("C16"), false, emptyList(), "水箱液位预警", "warning")
        // bit15 (32768) unknown blocking
        checkMask(32768, "0x8000", listOf("bit15"), true, listOf("bit15"), "未知告警位 15（原始 0x8000）", "blocking")
        // 0xFFFF all 16 bits must stay well within AiReadOnlyData MAX_OUTPUT_CHARS (6000)
        val allBitsSnap = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = idle(alarmBits = 0xFFFF),
            coffeeAt = 19_600L,
            alarmBits = 0xFFFF,
            alarmAt = 19_600L,
        )
        val allBitsStatus = AiReadOnlyQuery.currentStatus(allBitsSnap, now, epoch)
        assertTrue("0xFFFF status must stay within 6000 char budget", allBitsStatus.toString().length < 6000)
        assertEquals(16, allBitsStatus.getJSONObject("machine").getJSONArray("alarms").length())
        assertEquals(15, allBitsStatus.getJSONObject("machine").getJSONArray("activeBlockingAlarms").length())
    }

    @Test
    fun extraction0x80FramesMarkAlarmsStaleGrowAgeAndNeverEmitFalseAlarmCleared() {
        var mono = 10_000L
        var wall = 1_700_000_010_000L
        val normalizer = OpenMcpDeviceStateNormalizer(
            monotonicClockMs = { mono },
            wallClockMs = { wall },
        )

        // Pre-extraction fresh 0x40 with C16 (16384) non-blocking warning
        val preShot = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = idle(sleepStateRaw = 0, alarmBits = 16384),
            coffeeAt = 10_000L,
            alarmBits = 16384,
            alarmAt = 10_000L,
        )
        val r0 = normalizer.observe(preShot)
        assertEquals(listOf(OpenMcpProtocol.EVENT_DEVICE_ONLINE, OpenMcpProtocol.EVENT_ALARM_RAISED), r0.events.map { it.type })
        assertEquals("C16", r0.events[1].summary.getString("code"))
        assertFalse(r0.events[1].summary.getBoolean("blocking"))
        assertEquals("warning", r0.events[1].summary.getString("severity"))

        // During extraction: only 0x80 frames arrive for 12s; alarmBits stays 16384, alarmAt stays 10_000L!
        for (elapsedSec in 1..12) {
            mono = 10_000L + elapsedSec * 1_000L
            wall = 1_700_000_000_000L + mono
            val extSnap = MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = extraction(elapsedSeconds = elapsedSec),
                coffeeAt = mono,
                alarmBits = 16384,
                alarmAt = 10_000L,
            )
            val obs = normalizer.observe(extSnap)
            assertTrue("Must never emit alarm.cleared while only 0x80 arrives (t=$elapsedSec)", obs.events.isEmpty())
            val tel = OpenHoyiToolRegistry.buildLiveTelemetryJson(extSnap, mono, wall, obs.view)
            assertTrue(tel.getBoolean("brewing"))
            assertEquals(16384, tel.getInt("alarmBits"))
            assertEquals(elapsedSec * 1_000L, tel.getLong("alarmAgeMs"))
            assertEquals(elapsedSec == 1, tel.getBoolean("alarmFresh"))
            assertFalse(tel.getBoolean("alarmBlocking"))
        }

        // Also check stale blocking alarm during extraction has alarmFresh=false, alarmBlocking=false, activeBlockingAlarms=[]
        val staleBlockingSnap = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = extraction(elapsedSeconds = 12),
            coffeeAt = mono,
            alarmBits = 1024,
            alarmAt = 10_000L,
        )
        val staleBlockingTel = OpenHoyiToolRegistry.buildLiveTelemetryJson(staleBlockingSnap, mono, wall)
        assertEquals(1024, staleBlockingTel.getInt("alarmBits"))
        assertFalse(staleBlockingTel.getBoolean("alarmFresh"))
        assertEquals(12_000L, staleBlockingTel.getLong("alarmAgeMs"))
        assertFalse(staleBlockingTel.getBoolean("alarmBlocking"))
        assertEquals(0, staleBlockingTel.getJSONArray("activeBlockingAlarms").length())
        assertEquals(1, staleBlockingTel.getJSONArray("alarms").length())

        // Post-extraction fresh 0x40 STILL has C16 -> no duplicate alarm.raised
        mono = 25_000L
        wall = 1_700_000_025_000L
        val stillC16 = normalizer.observe(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idle(alarmBits = 16384),
                coffeeAt = mono,
                alarmBits = 16384,
                alarmAt = mono,
            ),
        )
        assertTrue(stillC16.events.isEmpty())

        // Tank refilled -> fresh 0x40 clears C16 -> emits ONE alarm.cleared
        mono = 26_000L
        wall = 1_700_000_026_000L
        val clearedC16 = normalizer.observe(
            MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idle(alarmBits = 0),
                coffeeAt = mono,
                alarmBits = 0,
                alarmAt = mono,
            ),
        )
        assertEquals(1, clearedC16.events.size)
        assertEquals(OpenMcpProtocol.EVENT_ALARM_CLEARED, clearedC16.events[0].type)
        assertEquals("C16", clearedC16.events[0].summary.getString("code"))
        assertEquals(0, clearedC16.events[0].summary.getInt("alarmBits"))
    }

    @Test
    fun alarmEventsDeduplicateCompositeTransitionsAndPreserveAcrossBriefGlitches() {
        var mono = 1_000L
        var wall = 1_700_000_001_000L
        val normalizer = OpenMcpDeviceStateNormalizer(
            offlineDebounceMs = 10_000L,
            monotonicClockMs = { mono },
            wallClockMs = { wall },
        )

        fun feedIdle(bits: Int, stepMs: Long = 1_000L): List<OpenMcpDeviceStateNormalizer.EmittedEvent> {
            mono += stepMs
            wall += stepMs
            return normalizer.observe(
                MobileSnapshot(
                    coffeeState = DeviceState.READY,
                    coffee = idle(alarmBits = bits),
                    coffeeAt = mono,
                    alarmBits = bits,
                    alarmAt = mono,
                ),
            ).events
        }

        // Initial online with clear alarms
        val ev0 = feedIdle(0)
        assertEquals(listOf(OpenMcpProtocol.EVENT_DEVICE_ONLINE), ev0.map { it.type })

        // C11 raised
        val ev1 = feedIdle(1024)
        assertEquals(listOf(OpenMcpProtocol.EVENT_ALARM_RAISED), ev1.map { it.type })
        assertEquals("C11", ev1[0].summary.getString("code"))
        assertEquals("水箱缺水", ev1[0].summary.getString("localizedMessage"))

        // Repeated 0x40 frames with same C11 -> 0 duplicates
        assertTrue(feedIdle(1024).isEmpty())
        assertTrue(feedIdle(1024).isEmpty())

        // Brief 3s BLE glitch while C11 active -> preserves activeAlarmBits, emits 0 events on drop & reconnect
        mono += 1_000L
        wall += 1_000L
        assertTrue(normalizer.observe(MobileSnapshot(coffeeState = DeviceState.DISCONNECTED)).events.isEmpty())
        mono += 2_000L
        wall += 2_000L
        assertTrue(normalizer.observe(MobileSnapshot(coffeeState = DeviceState.SYNCHRONIZING)).events.isEmpty())
        assertTrue("Reconnecting with same C11 within debounce must not re-raise", feedIdle(1024).isEmpty())

        // C14 added -> 9216 -> emits ONLY raised(C14)
        val ev2 = feedIdle(9216)
        assertEquals(listOf(OpenMcpProtocol.EVENT_ALARM_RAISED), ev2.map { it.type })
        assertEquals("C14", ev2[0].summary.getString("code"))
        assertEquals(9216, ev2[0].summary.getInt("alarmBits"))

        // C11 cleared while C14 stays -> 8192 -> emits ONLY cleared(C11)
        val ev3 = feedIdle(8192)
        assertEquals(listOf(OpenMcpProtocol.EVENT_ALARM_CLEARED), ev3.map { it.type })
        assertEquals("C11", ev3[0].summary.getString("code"))
        assertEquals(8192, ev3[0].summary.getInt("alarmBits"))

        // C14 cleared -> 0 -> emits cleared(C14)
        val ev4 = feedIdle(0)
        assertEquals(listOf(OpenMcpProtocol.EVENT_ALARM_CLEARED), ev4.map { it.type })
        assertEquals("C14", ev4[0].summary.getString("code"))
        assertEquals(0, ev4[0].summary.getInt("alarmBits"))

        // Unknown bit15 raised, then settled offline -> emits device.offline WITHOUT false alarm.cleared
        val ev5 = feedIdle(32768)
        assertEquals(listOf(OpenMcpProtocol.EVENT_ALARM_RAISED), ev5.map { it.type })
        assertEquals("bit15", ev5[0].summary.getString("code"))
        assertTrue(ev5[0].summary.getBoolean("blocking"))

        mono += 1_000L
        wall += 1_000L
        assertTrue(normalizer.observe(MobileSnapshot(coffeeState = DeviceState.DISCONNECTED)).events.isEmpty())
        mono += 10_000L
        wall += 10_000L
        val offlineEvs = requireNotNull(normalizer.tick()).events
        assertEquals(listOf(OpenMcpProtocol.EVENT_DEVICE_OFFLINE), offlineEvs.map { it.type })
    }

    @Test
    fun coffeeAlarmCatalogCopyMatchesAndroidStringResourcesExactly() {
        // Verify Chinese messages match DefaultStringResources (values/strings.xml)
        val machineAlarms = MachineAlarms(DefaultStringResources::resolve)
        val zhActive = machineAlarms.active(0xFFFF)
        val catalogDecoded = CoffeeAlarmCatalog.decode(0xFFFF)
        assertEquals(zhActive.size, catalogDecoded.size)
        for (i in zhActive.indices) {
            assertEquals("Code mismatch at bit $i", zhActive[i].code, catalogDecoded[i].code)
            assertEquals("Chinese copy mismatch at ${zhActive[i].code}", zhActive[i].description, catalogDecoded[i].localizedMessage)
        }

        // Verify English messages match values-en/strings.xml
        val enXml = locateResFile("src/main/res/values-en/strings.xml")
        val enMap = parseAndroidStringsXml(enXml)
        val enResourceNames = listOf(
            "alarm_c1", "alarm_c2", "alarm_c3", "alarm_c4", "alarm_c5", "alarm_c6", "alarm_c7",
            "alarm_c8", "alarm_c9", "alarm_c10", "alarm_c11", "alarm_c12", "alarm_c13", "alarm_c14",
            "alarm_c16",
        )
        for (bit in 0..14) {
            val expectedEn = requireNotNull(enMap[enResourceNames[bit]]) { "Missing ${enResourceNames[bit]} in values-en" }
            assertEquals("English copy mismatch at bit $bit", expectedEn, catalogDecoded[bit].message)
        }
        val expectedBit15Template = requireNotNull(enMap["alarm_unknown_bit"])
        assertEquals(expectedBit15Template.replace("%1\$s", "0xFFFF"), catalogDecoded[15].message)
    }

    @Test
    fun currentStatusToolDescriptionMatchesActualJsonFields() {
        val snap = MobileSnapshot(
            coffeeState = DeviceState.READY,
            coffee = extraction(elapsedSeconds = 15, pressureTenthsBar = 88, flowTenthsMl = 22, waterTenthsMl = 420),
            coffeeAt = 10_000L,
            alarmBits = 16384,
            alarmAt = 10_000L,
            scaleState = DeviceState.READY,
            scaleObservation = scaleObs(receivedAtMs = 10_000L, hundredthsGram = 3600, flowHundredths = 180, batteryPercent = 91),
        )
        val json = AiReadOnlyQuery.currentStatus(snap, 10_200L, 1_700_000_010_200L)
        val machine = json.getJSONObject("machine")
        val scale = json.getJSONObject("scale")

        // All documented fields must be present in JSON
        for (key in listOf(
            "connectionStatus", "connectionState", "ageMs", "telemetryAgeMs", "fresh", "telemetryFresh",
            "observedMode", "brewing", "brewTemperatureC", "brewPressureBar", "machineFlowMlPerSecond",
            "waterMl", "machineElapsedSeconds", "sleepState", "asleep",
            "alarmBits", "alarmHex", "alarmFresh", "alarmAgeMs", "alarmBlocking", "alarms", "activeBlockingAlarms",
        )) {
            assertTrue("machine JSON missing '$key'", machine.has(key))
        }
        for (key in listOf(
            "connectionStatus", "connectionState", "ageMs", "telemetryAgeMs", "fresh", "telemetryFresh",
            "weightGrams", "flowGramsPerSecond", "batteryPercent",
        )) {
            assertTrue("scale JSON missing '$key'", scale.has(key))
        }
        assertEquals(2.2, machine.getDouble("machineFlowMlPerSecond"), 0.001)
        assertEquals(42.0, machine.getDouble("waterMl"), 0.001)
        assertEquals(15, machine.getInt("machineElapsedSeconds"))
        assertTrue(machine.getBoolean("brewing"))
        assertEquals(36.0, scale.getDouble("weightGrams"), 0.001)
        assertEquals(1.8, scale.getDouble("flowGramsPerSecond"), 0.001)
        assertEquals(91, scale.getInt("batteryPercent"))

        // Verify tool descriptors mention new events & fields
        val registry = OpenHoyiToolRegistry(
            readOnlyDataProvider = { error("unused") },
            journalProvider = { error("unused") },
            inventoryProvider = { error("unused") },
            beanMetadataProvider = { error("unused") },
            beanPreparationProvider = { error("unused") },
            customCurvesProvider = { error("unused") },
            curveSequencesProvider = { error("unused") },
            factoryCurveFinder = { null },
            presetSequenceFinder = { null },
            shotReviewReader = { null },
            eventLog = OpenEventLog(),
            proposalInbox = OpenMcpProposalInbox(object : OpenMcpProposalInbox.Storage {
                override fun read(): String? = null
                override fun write(value: String) = Unit
            }),
            auditLog = OpenMcpAuditLog(object : OpenMcpAuditLog.Storage {
                override fun read(): String? = null
                override fun write(value: String) = Unit
            }),
            onBusinessEvent = { _, _, _, _ -> },
        )
        val statusDesc = registry.allTools().first { it.name == "get_current_status" }.description
        assertTrue(statusDesc.contains("connectionStatus"))
        assertTrue(statusDesc.contains("alarmFresh"))
        assertTrue(statusDesc.contains("activeBlockingAlarms"))

        val eventsDesc = registry.allTools().first { it.name == "list_recent_events" }.description
        assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_DEVICE_ONLINE))
        assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_DEVICE_OFFLINE))
        assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_ALARM_RAISED))
        assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_ALARM_CLEARED))
    }

    private fun jsonStringList(array: JSONArray): List<String> =
        (0 until array.length()).map { array.getString(it) }

    private fun locateResFile(relativeUnderMobile: String): File {
        val candidates = listOf(
            File(relativeUnderMobile),
            File("mobile/$relativeUnderMobile"),
        )
        return requireNotNull(candidates.firstOrNull { it.isFile }) {
            "Could not locate $relativeUnderMobile from ${File(".").absolutePath}"
        }
    }

    private fun parseAndroidStringsXml(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            val name = el.getAttribute("name")
            var text = el.textContent.orEmpty()
            if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
                text = text.substring(1, text.length - 1)
            }
            map[name] = text
        }
        return map
    }
}
