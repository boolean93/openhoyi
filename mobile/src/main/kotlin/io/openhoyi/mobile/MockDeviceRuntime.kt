package io.openhoyi.mobile

import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.CoffeeSessionFailure
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.protocol.MachineSettingChange
import io.openhoyi.protocol.Settings
import io.openhoyi.protocol.SleepDay
import io.openhoyi.protocol.SleepPart
import io.openhoyi.protocol.WeeklySleepDay
import io.openhoyi.protocol.WeeklySleepSchedule
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState

/** Deterministic UI fixture. It has no Bluetooth transport and cannot encode a GATT command. */
internal class MockDeviceRuntime(private val text: (Int) -> String) {
    /** Fixture state only: never controls a Bluetooth connection. */
    var coffeeState: DeviceState = DeviceState.READY
    var coffeeFailure: CoffeeSessionFailure? = null
    var scaleConnected = true
    private val emptyFrame = ByteFrame(byteArrayOf())
    private var schedule = WeeklySleepSchedule(List(7) { index ->
        WeeklySleepDay(index in 1..5, SleepDay(23, 0, 7, 0))
    })
    private var settings = Settings(1, 1, 3, 0x31, 93, 0, 120, 30, 80, 42, 0, emptyFrame)
    private var idleWeightHundredths = 1250
    private var brewTemperatureHundredths = 9300
    private var preheatFromHundredths = 9300
    private var preheatTargetHundredths: Int? = null
    private var preheatStartedAtMs = 0L
    private var sleeping = false
    var lastSetting: MachineSettingChange? = null
        private set
    var scheduleChanged = false
        private set
    var tareChanged = false
        private set
    var cupReset = false
        private set
    val isSleeping get() = sleeping
    val preheatActive get() = preheatTargetHundredths != null
    var shotState = ExtractionState.IDLE
        private set
    private var startedAtMs = 0L
    private var lastShotElapsedMs = 0L
    private var activeSlot = 1

    fun start(now: Long, slot: Int = 1) {
        require(slot in 1..8)
        // Captured temporary slot 7 starts report telemetry phase 8.
        activeSlot = if (slot == 7) 8 else slot
        shotState = ExtractionState.RUNNING
        startedAtMs = now
        lastShotElapsedMs = 0L
        idleWeightHundredths = 0
    }

    fun stop() {
        idleWeightHundredths = (lastShotElapsedMs * 70 / 1000).toInt()
        shotState = ExtractionState.ENDED_OBSERVED
    }

    private fun editable(): String? = when {
        shotState == ExtractionState.RUNNING -> text(R.string.service_shot_mock_running)
        sleeping -> text(R.string.service_shot_mock_sleeping)
        preheatActive -> text(R.string.mock_runtime_preheating)
        else -> null
    }

    private fun advanceTemperature(now: Long) {
        val target = preheatTargetHundredths ?: return
        val elapsed = (now - preheatStartedAtMs).coerceIn(0L, 5000L)
        brewTemperatureHundredths = preheatFromHundredths +
            ((target - preheatFromHundredths).toLong() * elapsed / 5000L).toInt()
    }

    fun beginPreheat(targetC: Int, now: Long): String? {
        editable()?.let { return it }
        if (settings.flags and 0x04 == 0) return text(R.string.mock_runtime_not_studio)
        if (targetC !in 75..105) return text(R.string.mock_runtime_preheat_range)
        val targetRaw = targetC * 100 + settings.brewCompensationTenthsC * 10
        if (BrewPreparation.isAtTarget(brewTemperatureHundredths - settings.brewCompensationTenthsC * 10,
                targetC)) return text(R.string.mock_runtime_target_reached)
        preheatFromHundredths = brewTemperatureHundredths
        preheatTargetHundredths = targetRaw
        preheatStartedAtMs = now
        return null
    }

    fun cancelPreheat(now: Long): String? = cancelPreheatMessage(now)?.render { id, _ -> text(id) }

    fun cancelPreheatMessage(now: Long): ResourceMessage? {
        if (!preheatActive) return ResourceMessage(R.string.mock_runtime_no_preheat)
        advanceTemperature(now)
        preheatTargetHundredths = null
        return null
    }

    fun changeSetting(change: MachineSettingChange): String? {
        editable()?.let { return it }
        if (change is MachineSettingChange.StandbyDelay && change.temperatureC != settings.standbyTemperatureC)
            return text(R.string.mock_runtime_standby_temperature_changed)
        if (change is MachineSettingChange.StandbyTemperature && change.minutes != settings.standbyMinutes)
            return text(R.string.mock_runtime_standby_delay_changed)
        fun flag(mask: Int, enabled: Boolean): Int = if (enabled) settings.flags or mask else settings.flags and mask.inv()
        settings = when (change) {
            is MachineSettingChange.RunMode -> settings.copy(flags = flag(0x04, change.studio))
            is MachineSettingChange.WaterSupply -> settings.copy(flags = flag(0x02, change.piped))
            is MachineSettingChange.SleepScheduleEnabled -> settings.copy(flags = flag(0x01, change.enabled))
            is MachineSettingChange.StandbyDelay -> settings.copy(standbyMinutes = change.minutes)
            is MachineSettingChange.StandbyTemperature -> settings.copy(standbyTemperatureC = change.celsius)
            is MachineSettingChange.LeverMode -> settings.copy(flags =
                (settings.flags and 0xC0.inv()) or (if (change.pressure) 0x80 else 0) or
                    (if (change.flow) 0x40 else 0))
            is MachineSettingChange.BrewTemperature -> settings.copy(brewTemperatureC = change.celsius)
            is MachineSettingChange.BrewCompensation -> settings.copy(brewCompensationTenthsC = change.celsius * 10)
            is MachineSettingChange.SteamTemperature -> settings.copy(steamTemperatureC = change.celsius)
            is MachineSettingChange.BrewHeating -> settings.copy(flags = flag(0x20, change.enabled))
            is MachineSettingChange.SteamHeating -> settings.copy(flags = flag(0x10, change.enabled))
            is MachineSettingChange.Light -> settings.copy(flags = flag(0x08, change.enabled))
        }
        lastSetting = change
        return null
    }

    fun changeSchedule(expected: WeeklySleepSchedule, target: WeeklySleepSchedule, allDays: Boolean = false): String? {
        editable()?.let { return it }
        if (expected.days != schedule.days) return text(R.string.mock_runtime_schedule_changed)
        if (!SleepScheduleEdit.accepts(expected, target, allDays))
            return text(R.string.mock_runtime_single_day_only)
        schedule = target
        scheduleChanged = true
        return null
    }

    fun tare(): String? {
        editable()?.let { return it }
        idleWeightHundredths = 0
        tareChanged = true
        return null
    }

    fun resetCupCount(expected: Int): String? {
        editable()?.let { return it }
        if (expected <= 0 || settings.cupCount != expected) return text(R.string.mock_runtime_cups_changed)
        settings = settings.copy(cupCount = 0)
        cupReset = true
        return null
    }

    fun sleepNow(): String? {
        editable()?.let { return it }
        sleeping = true
        return null
    }

    fun sample(now: Long): MobileSnapshot {
        advanceTemperature(now)
        // Synthetic value progress follows milliseconds; only the wire's elapsed-seconds field is integral.
        // Keep the existing 250ms Mock callback schedule and protocol-unit quantization.
        val elapsedMs = if (shotState == ExtractionState.RUNNING) (now - startedAtMs).coerceIn(0L, 32_000L) else 0L
        val elapsed = (elapsedMs / 1000).toInt()
        if (shotState == ExtractionState.RUNNING) {
            lastShotElapsedMs = elapsedMs
            if (elapsedMs >= 32_000L) stop()
        }
        val extracting = shotState == ExtractionState.RUNNING
        val coffee = if (extracting) ExtractionTelemetry(
            slotOrPhase = activeSlot, elapsedSeconds = elapsed, pressureTenthsBar = (elapsedMs * 10 / 1000).toInt().coerceAtMost(90),
            totalWaterTenthsMl = (elapsedMs * 6 / 1000).toInt(), brewTemperatureHundredthsC = brewTemperatureHundredths,
            flowTenthsMlPerSecond = if (elapsed < 4) 8 else 20,
            statusBits = 64, manualStageRaw = 0, raw = emptyFrame,
        ) else IdleTelemetry(
            brewTemperatureHundredthsC = brewTemperatureHundredths, steamTemperatureHundredthsC = 12000,
            brewPressureTenthsBar = 0, steamPressureTenthsBar = 8, sleepStateRaw = if (sleeping) 1 else 0,
            alarmBits = 0, cupCount = settings.cupCount, extraSensorRaw = 0, raw = emptyFrame,
        )
        val coffeeReady = coffeeState == DeviceState.READY
        return MobileSnapshot(
            coffeeState = coffeeState, scaleState = if (scaleConnected) DeviceState.READY else DeviceState.DISCONNECTED,
            scaleCapabilities = if (scaleConnected) ScaleCapabilities(weight = true, deviceFlow = true) else null,
            coffee = if (coffeeReady) coffee else null, coffeeAt = if (coffeeReady) now else null,
            alarmBits = if (coffeeReady) 0 else null, alarmAt = if (coffeeReady) now else null,
            settings = if (coffeeReady) settings else null, settingsAt = if (coffeeReady) now else null,
            sleepFirstAt = if (coffeeReady) now else null, sleepSecondAt = if (coffeeReady) now else null,
            sleepFirst = if (coffeeReady) SleepPart(0, schedule.days.foldIndexed(0) { index, bits, day ->
                bits or if (day.enabled) (0x80 shr index) else 0
            }, schedule.days.take(4).map(WeeklySleepDay::time), emptyFrame) else null,
            sleepSecond = if (coffeeReady) SleepPart(4, null, schedule.days.drop(4).map(WeeklySleepDay::time), emptyFrame) else null,
            scaleObservation = if (scaleConnected) ScaleObservation(
                if (extracting) (elapsedMs * 70 / 1000).toInt() else idleWeightHundredths,
                now, ScaleCapabilities(weight = true, deviceFlow = true),
                ScaleEvidence.OFFLINE_CANDIDATE, if (extracting) 70 else 0, raw = emptyFrame) else null,
            message = SnapshotMessage.resource(ResourceMessage(R.string.mock_runtime_sample_notice)) { id, _ -> text(id) },
            coffeeFailure = coffeeFailure,
        )
    }
}
