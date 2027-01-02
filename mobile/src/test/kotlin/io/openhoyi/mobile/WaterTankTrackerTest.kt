package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaterTankTrackerTest {
    private val raw = ByteFrame(byteArrayOf())
    private val addrA = "AA:BB:CC:DD:EE:01"
    private val addrB = "AA:BB:CC:DD:EE:02"

    private class MemoryTankStorage : WaterTankStore.Storage {
        var value: String? = null
        var writeCount: Int = 0
        override fun read(): String? = value
        override fun write(value: String): Boolean {
            this.value = value
            writeCount++
            return true
        }
    }

    private fun settings(
        piped: Boolean = false,
        cupCount: Int = 10,
        firmwareMinor: Int = 1,
        firmwarePatch: Int = 4,
        filterInstalled: Boolean = false,
    ): Settings = Settings(
        firmwareMajor = 1,
        firmwareMinor = firmwareMinor,
        firmwarePatch = firmwarePatch,
        flags = if (piped) 0x33 else 0x31,
        brewTemperatureC = 93,
        brewCompensationTenthsC = 0,
        steamTemperatureC = 125,
        standbyMinutes = 30,
        standbyTemperatureC = 70,
        cupCount = cupCount,
        filterFlags = if (filterInstalled) 0x02 else 0x00,
        raw = raw,
    )

    private fun idle(alarmBits: Int = 0, cupCount: Int = 10): IdleTelemetry = IdleTelemetry(
        brewTemperatureHundredthsC = 9300,
        steamTemperatureHundredthsC = 12500,
        brewPressureTenthsBar = 0,
        steamPressureTenthsBar = 12,
        sleepStateRaw = 0,
        alarmBits = alarmBits,
        cupCount = cupCount,
        extraSensorRaw = 0,
        raw = raw,
    )

    private fun extraction(
        slot: Int = 1,
        sec: Int = 1,
        waterTenths: Int = 0,
        flowTenths: Int = 20,
        valveOpen: Boolean = true,
        brewWait: Boolean = false,
    ): ExtractionTelemetry {
        val bits = (if (valveOpen) 0x40 else 0) or (if (brewWait) 0x20 else 0) or 0x01
        return ExtractionTelemetry(
            slotOrPhase = slot,
            elapsedSeconds = sec,
            pressureTenthsBar = 90,
            totalWaterTenthsMl = waterTenths,
            brewTemperatureHundredthsC = 9300,
            flowTenthsMlPerSecond = flowTenths,
            statusBits = bits,
            manualStageRaw = 93,
            raw = raw,
        )
    }

    @Test
    fun uncalibratedColdStartDoesNotFakeFullOrDeduct() {
        val storage = MemoryTankStorage()
        var now = 1000L
        val store = WaterTankStore(storage, elapsedClock = { now }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), now)
        val displayBefore = WaterTankPolicy.projectDisplay(
            record = store.recordFor(addrA),
            connected = true,
            liveSettings = settings(piped = false),
            activeC11 = false,
            activeC16 = false,
            undo = null,
            nowElapsedMs = now,
        )
        assertEquals(WaterTankVisualState.UNCALIBRATED, displayBefore.visualState)
        assertFalse(displayBefore.record.calibrated)
        assertEquals(0, displayBefore.record.remainingTenthsMl)

        // Dispensing while uncalibrated does not fabricate negative or fake full level
        meter.observeRawFrame(addrA, 1L, extraction(slot = 7, sec = 1, waterTenths = 50), now + 1000L)
        assertEquals(0, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(0, store.recordFor(addrA).cycleDispensedTenthsMl)
    }

    @Test
    fun metersNormalCurveLeftLeverShortFlushRightLeverAndIgnoresBrewWait() {
        val storage = MemoryTankStorage()
        var now = 1_000L
        val store = WaterTankStore(storage, elapsedClock = { now }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), now)
        store.markRefilled(addrA, armUndo = false)
        assertEquals(18_000, store.recordFor(addrA).remainingTenthsMl)

        // 1. Brew-wait closed valve (preheat): zero deduction even if water field non-zero
        now += 1000L
        meter.observeRawFrame(addrA, 1L, extraction(slot = 7, sec = 0, waterTenths = 40, valveOpen = false, brewWait = true), now)
        assertEquals(18_000, store.recordFor(addrA).remainingTenthsMl)

        // 2. Normal App curve: 45.0 mL (with duplicate tail frame that must not double-count)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 1, waterTenths = 100), now + 1000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 2, waterTenths = 250), now + 2000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 3, waterTenths = 450), now + 3000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 3, waterTenths = 450, valveOpen = false), now + 3500L)
        meter.observeRawFrame(addrA, 1L, idle(), now + 5000L)
        assertEquals(17_550, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(450, store.recordFor(addrA).cycleDispensedTenthsMl)

        // 3. Left lever short < 12s flush (slot 6, only 2 seconds, 18.5 mL)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 6, sec = 1, waterTenths = 90), now + 6000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 6, sec = 2, waterTenths = 185), now + 7000L)
        meter.observeRawFrame(addrA, 1L, idle(), now + 9000L)
        assertEquals(17_365, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(635, store.recordFor(addrA).cycleDispensedTenthsMl)

        // 4. Right lever auto recipe (slot 9, 62.0 mL)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 9, sec = 1, waterTenths = 120), now + 10_000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 9, sec = 5, waterTenths = 620), now + 14_000L)
        meter.observeRawFrame(addrA, 1L, idle(), now + 16_000L)
        assertEquals(16_745, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(1255, store.recordFor(addrA).cycleDispensedTenthsMl)
    }

    @Test
    fun hotSwitchStitchedWaterDoesNotDoubleCountAcrossReset() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), 1000L)
        store.markRefilled(addrA, armUndo = false)

        // Defer raw 0x80 and feed stitched water across a 0x02 hot-switch reset
        meter.observeRawFrame(addrA, 1L, extraction(slot = 7, sec = 1, waterTenths = 80), 2000L, deferToHotSwitch = true)
        meter.observeHotSwitchStitchedWater(addrA, 1L, stitchedWaterTenthsMl = 80, brewWait = false, nowElapsedMs = 2000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 7, sec = 3, waterTenths = 200), 4000L, deferToHotSwitch = true)
        meter.observeHotSwitchStitchedWater(addrA, 1L, stitchedWaterTenthsMl = 200, brewWait = false, nowElapsedMs = 4000L)
        // Hot-switch occurred: raw firmware resets to 0 then climbs to 150 -> stitched climbs smoothly to 350
        meter.observeRawFrame(addrA, 1L, extraction(slot = 7, sec = 0, waterTenths = 0), 5000L, deferToHotSwitch = true)
        meter.observeHotSwitchStitchedWater(addrA, 1L, stitchedWaterTenthsMl = 200, brewWait = false, nowElapsedMs = 5000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 7, sec = 2, waterTenths = 150), 7000L, deferToHotSwitch = true)
        meter.observeHotSwitchStitchedWater(addrA, 1L, stitchedWaterTenthsMl = 350, brewWait = false, nowElapsedMs = 7000L)
        meter.observeRawFrame(addrA, 1L, idle(), 9000L)

        assertEquals(17_650, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(350, store.recordFor(addrA).cycleDispensedTenthsMl)
    }

    @Test
    fun rejectsChecksumLessCorruptedSpikeFrame() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        var spikes = 0
        val meter = WaterTankMeter(store) { _, _, _, _ -> spikes++ }

        meter.observeRawFrame(addrA, 1L, settings(piped = false), 1000L)
        store.markRefilled(addrA, armUndo = false)

        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 1, waterTenths = 100), 2000L)
        // Corrupted frame jumps from 10.0 mL to 2500.0 mL in 1 second!
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 2, waterTenths = 25_000), 3000L)
        // Subsequent valid frame at 20.0 mL continues cleanly from 10.0 mL
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 3, waterTenths = 200), 4000L)
        meter.observeRawFrame(addrA, 1L, idle(), 6000L)

        assertEquals(1, spikes)
        assertEquals(17_800, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(200, store.recordFor(addrA).cycleDispensedTenthsMl)
    }

    @Test
    fun disconnectAndBriefReconnectContinuesDeltaWithoutDoubleCounting() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), 1000L)
        store.markRefilled(addrA, armUndo = false)

        // Dispense 30.0 mL before BLE drops
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 1, waterTenths = 100), 2000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 4, waterTenths = 300), 5000L)
        val writesBeforeDisconnect = storage.writeCount
        meter.onDisconnected(addrA, 5500L)
        assertTrue(storage.writeCount >= writesBeforeDisconnect)
        assertEquals(17_700, store.recordFor(addrA).remainingTenthsMl)

        // Reconnect 4 seconds later on generation 2 mid-shot: machine now reports 48.0 mL
        meter.observeRawFrame(addrA, 2L, settings(piped = false), 9500L)
        meter.observeRawFrame(addrA, 2L, extraction(slot = 1, sec = 8, waterTenths = 480), 9600L)
        meter.observeRawFrame(addrA, 2L, extraction(slot = 1, sec = 10, waterTenths = 600), 11_600L)
        meter.observeRawFrame(addrA, 2L, idle(), 14_000L)

        // Total consumed should be exactly 60.0 mL (NOT 30 + 48 + 12 = 90 mL!)
        assertEquals(17_400, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(600, store.recordFor(addrA).cycleDispensedTenthsMl)
    }

    @Test
    fun floorsRemainingAtZeroWhileContinuingCycleDispensedAccumulation() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), 1000L)
        store.calibrateRemainingMl(addrA, 50) // 50.0 mL remaining

        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 2, waterTenths = 300), 2000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 5, waterTenths = 700), 5000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 8, waterTenths = 950), 8000L)
        meter.observeRawFrame(addrA, 1L, idle(), 10_000L)

        val rec = store.recordFor(addrA)
        assertEquals(0, rec.remainingTenthsMl)
        assertEquals(950, rec.cycleDispensedTenthsMl)
    }

    @Test
    fun hardwareC11C16AnchoringAndRefillPromptWithoutSilentReset() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), 1000L)
        store.markRefilled(addrA, armUndo = false) // 1800 mL

        // C16 arrives while prediction is high (1800 mL) -> clamps down to 150 mL
        meter.observeRawFrame(addrA, 1L, idle(alarmBits = WaterTankPolicy.C16_MASK), 2000L)
        assertEquals(1500, store.recordFor(addrA).remainingTenthsMl)
        assertTrue(meter.activeC16)
        assertFalse(store.recordFor(addrA).refillPromptPending)

        // Dispense 40 mL -> down to 110 mL; subsequent C16 must NOT raise 110 mL back to 150 mL!
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 2, waterTenths = 400), 3000L)
        meter.observeRawFrame(addrA, 1L, idle(alarmBits = WaterTankPolicy.C16_MASK), 5000L)
        assertEquals(1100, store.recordFor(addrA).remainingTenthsMl)

        // C11 arrives -> clamps to 0 mL
        meter.observeRawFrame(addrA, 1L, idle(alarmBits = WaterTankPolicy.C11_MASK), 6000L)
        assertEquals(0, store.recordFor(addrA).remainingTenthsMl)
        assertTrue(meter.activeC11)

        // User refills tank and reinserts -> C11/C16 clear -> MUST NOT silently reset to 100%, sets refillPromptPending
        meter.observeRawFrame(addrA, 1L, idle(alarmBits = 0), 7000L)
        val afterClear = store.recordFor(addrA)
        assertEquals(0, afterClear.remainingTenthsMl)
        assertTrue(afterClear.refillPromptPending)

        // User confirms refill -> clears refillPromptPending and resets to 100%
        store.markRefilled(addrA, armUndo = true)
        val afterRefill = store.recordFor(addrA)
        assertEquals(18_000, afterRefill.remainingTenthsMl)
        assertFalse(afterRefill.refillPromptPending)
    }

    @Test
    fun offlineCupCountDriftDetectsMissedShotsAndIgnoresInSessionOrReset() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        // Connection gen 1: cupCount = 20
        meter.observeRawFrame(addrA, 1L, settings(piped = false, cupCount = 20), 1000L)
        store.markRefilled(addrA, armUndo = false)
        // Same connection gen 1: shot finishes and cupCount becomes 21 -> NOT offline drift!
        meter.observeRawFrame(addrA, 1L, idle(cupCount = 21), 5000L)
        assertEquals(0, store.recordFor(addrA).offlineDriftCups)
        assertEquals(21, store.recordFor(addrA).lastKnownCupCount)

        meter.onDisconnected(addrA, 6000L)

        // Connection gen 2: machine was used offline for 3 shots (cupCount = 24)
        meter.observeRawFrame(addrA, 2L, settings(piped = false, cupCount = 24), 20_000L)
        assertEquals(3, store.recordFor(addrA).offlineDriftCups)
        assertEquals(24, store.recordFor(addrA).lastKnownCupCount)

        // Connection gen 3: user manually reset machine cupCount to 0 -> must NOT add drift
        meter.onDisconnected(addrA, 25_000L)
        meter.observeRawFrame(addrA, 3L, settings(piped = false, cupCount = 0), 30_000L)
        assertEquals(3, store.recordFor(addrA).offlineDriftCups)
        assertEquals(0, store.recordFor(addrA).lastKnownCupCount)

        // Visual calibration clears drift
        store.calibrateRemainingMl(addrA, 900)
        assertEquals(0, store.recordFor(addrA).offlineDriftCups)
    }

    @Test
    fun undoWithinFiveSecondsRestoresCompletePreRefillSnapshotAndExpiresAfterFiveSeconds() {
        val storage = MemoryTankStorage()
        var now = 10_000L
        var wall = 1_700_000_000_000L
        val store = WaterTankStore(storage, elapsedClock = { now }, wallClock = { wall })

        store.saveRecord(
            WaterTankRecord(
                address = addrA,
                enabled = true,
                capacityMl = 1800,
                calibrated = true,
                remainingTenthsMl = 3200,
                cycleDispensedTenthsMl = 14_800,
                lastRefillAtMs = 1_699_990_000_000L,
                lastWaterSupply = WaterSupplyMode.TANK,
                offlineDriftCups = 2,
                refillPromptPending = true,
            ),
        )

        store.markRefilled(addrA, armUndo = true)
        assertEquals(18_000, store.recordFor(addrA).remainingTenthsMl)
        assertEquals(0, store.recordFor(addrA).cycleDispensedTenthsMl)
        assertEquals(0, store.recordFor(addrA).offlineDriftCups)
        assertFalse(store.recordFor(addrA).refillPromptPending)
        assertNotNull(store.activeUndoFor(addrA))

        // Within 5s window (4.5s) -> undo succeeds and restores EVERY field
        now += 4_500L
        assertTrue(store.undoRefill(addrA))
        val restored = store.recordFor(addrA)
        assertEquals(3200, restored.remainingTenthsMl)
        assertEquals(14_800, restored.cycleDispensedTenthsMl)
        assertEquals(1_699_990_000_000L, restored.lastRefillAtMs)
        assertEquals(2, restored.offlineDriftCups)
        assertTrue(restored.refillPromptPending)
        assertNull(store.activeUndoFor(addrA))

        // Refill again and let 5s window expire -> undo returns false
        wall += 60_000L
        store.markRefilled(addrA, armUndo = true)
        now += 5_000L
        assertNull(store.activeUndoFor(addrA))
        assertFalse(store.undoRefill(addrA))
        assertEquals(18_000, store.recordFor(addrA).remainingTenthsMl)
    }

    @Test
    fun plumbedModeAndMasterToggleHideAndPauseMetering() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)

        meter.observeRawFrame(addrA, 1L, settings(piped = false), 1000L)
        store.markRefilled(addrA, armUndo = false)

        // Switch to plumbed -> hidden & metering paused
        val pipedSettings = settings(piped = true)
        meter.observeRawFrame(addrA, 1L, pipedSettings, 2000L)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 3, waterTenths = 500), 4000L)
        assertEquals(18_000, store.recordFor(addrA).remainingTenthsMl)
        val pipedDisplay = WaterTankPolicy.projectDisplay(
            record = store.recordFor(addrA),
            connected = true,
            liveSettings = pipedSettings,
            activeC11 = false,
            activeC16 = false,
            undo = null,
            nowElapsedMs = 4000L,
        )
        assertEquals(WaterTankVisualState.HIDDEN, pipedDisplay.visualState)
        assertFalse(pipedDisplay.visibleOnHome)

        // Switch back to tank, disable master toggle -> hidden & paused
        meter.observeRawFrame(addrA, 1L, settings(piped = false), 6000L)
        store.setEnabled(addrA, false)
        meter.observeRawFrame(addrA, 1L, extraction(slot = 1, sec = 3, waterTenths = 300), 8000L)
        assertEquals(18_000, store.recordFor(addrA).remainingTenthsMl)
        val disabledDisplay = WaterTankPolicy.projectDisplay(
            record = store.recordFor(addrA),
            connected = true,
            liveSettings = settings(piped = false),
            activeC11 = false,
            activeC16 = false,
            undo = null,
            nowElapsedMs = 8000L,
        )
        assertEquals(WaterTankVisualState.HIDDEN, disabledDisplay.visualState)
    }

    @Test
    fun storePersistsPerMacIsolatesMachinesAndMatchesBackupAllowlist() {
        val storage = MemoryTankStorage()
        val store1 = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        store1.touchActiveMachine(addrA)
        store1.setCapacityMl(addrA, 2200)
        store1.setLowThresholdPercent(addrA, 25)
        store1.markRefilled(addrA, armUndo = false)
        store1.calibrateRemainingMl(addrA, 1500)

        store1.touchActiveMachine(addrB)
        store1.setCapacityMl(addrB, 1500)
        store1.markRefilled(addrB, armUndo = false)

        // Reload from storage into fresh WaterTankStore
        val store2 = WaterTankStore(storage, elapsedClock = { 2000L }, wallClock = { 1_700_000_000_000L })
        assertEquals(addrB, store2.lastActiveMachineAddress())
        assertEquals(2200, store2.recordFor(addrA).capacityMl)
        assertEquals(25, store2.recordFor(addrA).lowThresholdPercent)
        assertEquals(15_000, store2.recordFor(addrA).remainingTenthsMl)
        assertEquals(1500, store2.recordFor(addrB).capacityMl)
        assertEquals(15_000, store2.recordFor(addrB).remainingTenthsMl)

        // Backup spec allowlist
        assertTrue(AppBackupSpec.isAllowedArchivePath("prefs/${WaterTankStore.PREFS_NAME}.json"))
    }

    @Test
    fun formatterAndDeviceHubSnapshotFollowSpec() {
        assertEquals("1.8 L", WaterTankFormatter.formatHonestVolume(18_000))
        assertEquals("1.3 L", WaterTankFormatter.formatHonestVolume(12_600))
        assertEquals("320 mL", WaterTankFormatter.formatHonestVolume(3_240))
        assertEquals("10 mL", WaterTankFormatter.formatHonestVolume(40))
        assertEquals("0 mL", WaterTankFormatter.formatHonestVolume(0))
        assertEquals("1,260 mL", WaterTankFormatter.formatDetailRemainingMl(12_640))
        assertEquals("1,800 mL", WaterTankFormatter.formatExactCapacityMl(1800))
        assertEquals("360 mL", WaterTankFormatter.formatThresholdMl(1800, 20))
        assertEquals("1.0 L", WaterTankFormatter.formatThresholdMl(4000, 25))

        // DeviceHub readback includes WATER_TANK_LEVEL only in tank mode when summary is provided
        val tankSnap = DeviceHubV3Policy.coffeeReadbackSnapshot(settings(piped = false), "待校准")!!
        val tankWaterItems = tankSnap.groups.first { it.key == DeviceHubV3Policy.CoffeeParamGroupKey.WATER_MODE }.items
        assertTrue(tankWaterItems.any { it.key == DeviceHubV3Policy.CoffeeParamItemKey.WATER_TANK_LEVEL })

        val pipedSnap = DeviceHubV3Policy.coffeeReadbackSnapshot(settings(piped = true), "待校准")!!
        val pipedWaterItems = pipedSnap.groups.first { it.key == DeviceHubV3Policy.CoffeeParamGroupKey.WATER_MODE }.items
        assertFalse(pipedWaterItems.any { it.key == DeviceHubV3Policy.CoffeeParamItemKey.WATER_TANK_LEVEL })
    }

    @Test
    fun segmentGaugePolicyComputesFourteenPrecisionSegmentsAcrossAllStates() {
        assertEquals(14, WaterTankSegmentGaugePolicy.SEGMENT_COUNT)
        assertEquals(0, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.HIDDEN, 1.0f))
        assertEquals(0, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.UNCALIBRATED, 1.0f))
        assertEquals(0, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.EMPTY, 0.0f))
        assertEquals(14, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.NORMAL, 1.0f))
        assertEquals(7, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.NORMAL, 0.5f))
        // Non-zero low water always lights at least 1 segment
        assertEquals(1, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.LOW, 0.01f))
        assertEquals(1, WaterTankSegmentGaugePolicy.targetLitSegments(WaterTankVisualState.TAIL_WATER_C16, 0.08f))

        // Full-width edge-to-edge layout spans 100% of available width across narrow & wide cards
        val density = 2.0f
        listOf(100f, 180f, 320f, 560f).forEach { widthDp ->
            val widthPx = widthDp * density
            val layout = WaterTankSegmentGaugePolicy.computeLayout(widthPx, density)
            assertTrue("barWidth positive at ${widthDp}dp", layout.barWidthPx > 0f)
            assertTrue("gap positive at ${widthDp}dp", layout.gapPx >= 1.5f * density)
            assertEquals(0f, layout.leftOf(0), 0.01f)
            assertEquals(widthPx, layout.rightOf(WaterTankSegmentGaugePolicy.SEGMENT_COUNT - 1), 0.1f)
        }
    }

    @Test
    fun mockRuntimeWaterSupplyToggleDrivesWaterTankVisibility() {
        val storage = MemoryTankStorage()
        val store = WaterTankStore(storage, elapsedClock = { 1000L }, wallClock = { 1_700_000_000_000L })
        val meter = WaterTankMeter(store)
        val mock = MockDeviceRuntime { "mock" }

        // Default Mock is water tank mode
        val initialSettings = mock.sample(1000L).settings!!
        meter.observeRawFrame(addrA, 1L, initialSettings, 1000L)
        assertEquals(WaterSupplyMode.TANK, store.recordFor(addrA).lastWaterSupply)

        // Flip to plumbed in Mock -> immediately projects HIDDEN
        assertNull(mock.changeSetting(io.openhoyi.protocol.MachineSettingChange.WaterSupply(true)))
        val pipedSettings = mock.sample(2000L).settings!!
        meter.observeRawFrame(addrA, 1L, pipedSettings, 2000L)
        assertEquals(WaterSupplyMode.PLUMBED, store.recordFor(addrA).lastWaterSupply)
        val hidden = WaterTankPolicy.projectDisplay(
            record = store.recordFor(addrA),
            connected = true,
            liveSettings = pipedSettings,
            activeC11 = false,
            activeC16 = false,
            undo = null,
            nowElapsedMs = 2000L,
        )
        assertEquals(WaterTankVisualState.HIDDEN, hidden.visualState)

        // Flip back to tank -> visible again
        assertNull(mock.changeSetting(io.openhoyi.protocol.MachineSettingChange.WaterSupply(false)))
        val tankSettings = mock.sample(3000L).settings!!
        meter.observeRawFrame(addrA, 1L, tankSettings, 3000L)
        assertEquals(WaterSupplyMode.TANK, store.recordFor(addrA).lastWaterSupply)
    }
}
