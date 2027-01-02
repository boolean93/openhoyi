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
    var hasPairedCoffeeOnce: Boolean = false
    var scaleConnected = true
    /** Optional Mock-only battery percentage (0..100); defaults to null so startup and existing Mock tests stay unchanged. */
    var scaleBatteryPercent: Int? = null
        set(value) {
            field = value?.takeIf { it in 0..100 }
        }
    private fun mockScaleCapabilities(): ScaleCapabilities =
        ScaleCapabilities(weight = true, deviceFlow = true, battery = scaleBatteryPercent != null)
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
    private var singleCurveParameters: io.openhoyi.protocol.StartParameters? = null
    private var singleLastSampleMs = 0L
    private var singleFwState = 1 // 1=stage1, 2=bloom, 3=stage2, 4=stage3, 5=stage4
    private var singleStageElapsedMs = 0L
    private var singleWaterTenths = 0.0
    private var singleHotSwitchPriorWaterTenths = 0.0
    private var singleV1ActualTenths = 0.0
    private var singlePressureTenths = 0.0
    private var singleWeightHundredths = 0.0
    private var sequencePourParameters: io.openhoyi.protocol.StartParameters? = null
    private var sequenceModeActive = false
    private var sequenceCompletedWaterTenths = 0
    private var sequenceLastSampleMs = 0L
    private var sequenceDrippedHundredths = 0
    var manualLeverActive = false
        private set
    private var manualLeverStartedAtMs = 0L
    private var manualLeverLastSampleMs = 0L
    private var manualLeverWaterTenths = 0.0
    private var manualLeverWeightHundredths = 0.0
    private var manualLeverPressureTenths = 0.0

    fun start(now: Long, slot: Int = 1, parameters: io.openhoyi.protocol.StartParameters? = null) {
        require(slot in 1..8)
        manualLeverActive = false
        sequencePourParameters = null
        sequenceModeActive = false
        singleCurveParameters = parameters
        singleLastSampleMs = now
        singleFwState = 1
        singleStageElapsedMs = 0L
        singleWaterTenths = 0.0
        singleHotSwitchPriorWaterTenths = 0.0
        singleV1ActualTenths = 0.0
        singlePressureTenths = 0.0
        singleWeightHundredths = 0.0
        // Captured temporary slot 7 starts report telemetry phase 8.
        activeSlot = if (slot == 7) 8 else slot
        shotState = ExtractionState.RUNNING
        startedAtMs = now
        lastShotElapsedMs = 0L
        idleWeightHundredths = 0
        if (parameters != null) {
            brewTemperatureHundredths = parameters.temperatureC * 100 + settings.brewCompensationTenthsC * 10
        }
    }

    /**
     * Simulates real STM32 firmware 0x02 hot-switching while active:
     * - Resets raw `startedAtMs` (`0x80` `elapsedSeconds`) and raw `singleWaterTenths` (`0x80` water) to 0
     *   so [HotSwitchExecutionController] stitching is exercised faithfully in Mock mode.
     * - Preserves physical pressure continuity and cumulative cup beverage weight (zero decompression!).
     */
    fun hotSwitch(now: Long, parameters: io.openhoyi.protocol.StartParameters) {
        if (shotState != ExtractionState.RUNNING) return
        singleHotSwitchPriorWaterTenths += singleWaterTenths
        singleCurveParameters = parameters
        startedAtMs = now
        lastShotElapsedMs = 0L
        singleLastSampleMs = now
        singleStageElapsedMs = 0L
        singleWaterTenths = 0.0
        singleV1ActualTenths = 0.0
        val isBloomHotSwitch = parameters.preinfusionSeconds > 0 &&
            parameters.firstDurationSeconds == 0 &&
            (parameters.firstFlowTenths == 0 || parameters.firstFlowTenths == 10)
        singleFwState = if (isBloomHotSwitch) 2 else 1
    }

    fun startSequencePour(now: Long, parameters: io.openhoyi.protocol.StartParameters, firstPour: Boolean) {
        manualLeverActive = false
        activeSlot = 8
        sequencePourParameters = parameters
        sequenceModeActive = true
        shotState = ExtractionState.RUNNING
        startedAtMs = now
        lastShotElapsedMs = 0L
        sequenceLastSampleMs = now
        if (firstPour) {
            sequenceCompletedWaterTenths = 0
            sequenceDrippedHundredths = 0
            idleWeightHundredths = 0
            brewTemperatureHundredths = parameters.temperatureC * 100 + settings.brewCompensationTenthsC * 10
        }
    }

    fun endSequenceMode() {
        sequencePourParameters = null
        sequenceModeActive = false
    }

    fun stop() {
        if (sequenceModeActive) {
            val params = sequencePourParameters
            if (params != null && shotState == ExtractionState.RUNNING) {
                val flowTenths = params.target1.coerceAtLeast(10)
                val durationMs = (params.maximumWaterMl * 10_000L / flowTenths).coerceAtLeast(1_500L)
                val subWater = (lastShotElapsedMs.coerceIn(0L, durationMs) * params.maximumWaterMl * 10L / durationMs).toInt()
                sequenceCompletedWaterTenths += subWater
            }
            idleWeightHundredths = sequenceDrippedHundredths
            shotState = ExtractionState.ENDED_OBSERVED
            return
        }
        if (singleCurveParameters != null) {
            idleWeightHundredths = singleWeightHundredths.toInt()
            shotState = ExtractionState.ENDED_OBSERVED
            return
        }
        idleWeightHundredths = (lastShotElapsedMs * 70 / 1000).toInt()
        shotState = ExtractionState.ENDED_OBSERVED
    }

    fun startManualLever(now: Long): String? {
        editable()?.let { return it }
        sequencePourParameters = null
        sequenceModeActive = false
        singleCurveParameters = null
        manualLeverActive = true
        manualLeverStartedAtMs = now
        manualLeverLastSampleMs = now
        manualLeverWaterTenths = 0.0
        manualLeverWeightHundredths = 0.0
        manualLeverPressureTenths = 4.0
        idleWeightHundredths = 0
        return null
    }

    fun stopManualLever() {
        if (!manualLeverActive) return
        idleWeightHundredths = manualLeverWeightHundredths.toInt()
        manualLeverActive = false
    }

    private fun editable(): String? = when {
        shotState == ExtractionState.RUNNING || manualLeverActive -> text(R.string.service_shot_mock_running)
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
        if (manualLeverActive) {
            return sampleManualLever(now)
        }
        if (sequenceModeActive) {
            val dtMs = if (sequenceLastSampleMs > 0L) (now - sequenceLastSampleMs).coerceIn(0L, 2_000L) else 250L
            sequenceLastSampleMs = now
            if (!preheatActive) {
                val boilerGoal = settings.brewTemperatureC * 100 + settings.brewCompensationTenthsC * 10
                val diff = boilerGoal - brewTemperatureHundredths
                if (diff != 0) {
                    val maxStep = (dtMs * 30 / 1000).toInt().coerceAtLeast(1)
                    brewTemperatureHundredths += diff.coerceIn(-maxStep, maxStep)
                }
            }
            val params = sequencePourParameters
            val extracting = shotState == ExtractionState.RUNNING && params != null
            var activeSubWaterTenths = 0
            val coffee = if (extracting) {
                val p = requireNotNull(params)
                val flowTenths = p.target1.coerceAtLeast(10)
                val durationMs = (p.maximumWaterMl * 10_000L / flowTenths).coerceAtLeast(1_500L)
                val elapsedMs = (now - startedAtMs).coerceIn(0L, durationMs)
                lastShotElapsedMs = elapsedMs
                activeSubWaterTenths = (elapsedMs * p.maximumWaterMl * 10L / durationMs).toInt()
                    .coerceIn(0, p.maximumWaterMl * 10)
                val pressureTenths = if (p.variableFlowLogic) 3 else p.target1.coerceAtMost(90)
                if (elapsedMs >= durationMs) {
                    sequenceCompletedWaterTenths += p.maximumWaterMl * 10
                    activeSubWaterTenths = 0
                    shotState = ExtractionState.ENDED_OBSERVED
                }
                ExtractionTelemetry(
                    slotOrPhase = activeSlot,
                    elapsedSeconds = (elapsedMs / 1000L).toInt(),
                    pressureTenthsBar = pressureTenths,
                    totalWaterTenthsMl = if (shotState == ExtractionState.RUNNING) activeSubWaterTenths else p.maximumWaterMl * 10,
                    brewTemperatureHundredthsC = brewTemperatureHundredths,
                    flowTenthsMlPerSecond = flowTenths,
                    statusBits = 64,
                    manualStageRaw = 0,
                    raw = emptyFrame,
                )
            } else {
                IdleTelemetry(
                    brewTemperatureHundredthsC = brewTemperatureHundredths,
                    steamTemperatureHundredthsC = 12000,
                    brewPressureTenthsBar = 0,
                    steamPressureTenthsBar = 8,
                    sleepStateRaw = if (sleeping) 1 else 0,
                    alarmBits = 0,
                    cupCount = settings.cupCount,
                    extraSensorRaw = 0,
                    raw = emptyFrame,
                )
            }
            val cumulativeWaterTenths = sequenceCompletedWaterTenths + activeSubWaterTenths
            val equilibriumYieldHundredths = cumulativeWaterTenths * 9 // ~90% yield into server after bed absorption
            val remainingToDrip = (equilibriumYieldHundredths - sequenceDrippedHundredths).coerceAtLeast(0)
            val dripDelta = if (extracting) {
                (remainingToDrip * dtMs / 2_200L).toInt().coerceAtLeast(if (remainingToDrip > 0) 1 else 0)
            } else {
                (remainingToDrip * dtMs / 3_500L).toInt().coerceAtLeast(if (remainingToDrip > 8) 1 else 0)
            }
            sequenceDrippedHundredths = (sequenceDrippedHundredths + dripDelta).coerceAtMost(equilibriumYieldHundredths)
            idleWeightHundredths = sequenceDrippedHundredths
            val instantFlowHundredths = if (dtMs > 0L) (dripDelta * 1000L / dtMs).toInt() else 0
            val scaleCaps = if (scaleConnected) mockScaleCapabilities() else null
            return MobileSnapshot(
                coffeeState = DeviceState.READY,
                scaleState = if (scaleConnected) DeviceState.READY else DeviceState.DISCONNECTED,
                scaleCapabilities = scaleCaps,
                coffee = coffee, coffeeAt = now, alarmBits = 0, alarmAt = now,
                settings = settings, settingsAt = now, sleepFirstAt = now, sleepSecondAt = now,
                sleepFirst = SleepPart(0, schedule.days.foldIndexed(0) { index, bits, day ->
                    bits or if (day.enabled) (0x80 shr index) else 0
                }, schedule.days.take(4).map(WeeklySleepDay::time), emptyFrame),
                sleepSecond = SleepPart(4, null, schedule.days.drop(4).map(WeeklySleepDay::time), emptyFrame),
                scaleObservation = if (scaleConnected) ScaleObservation(
                    sequenceDrippedHundredths, now, requireNotNull(scaleCaps),
                    ScaleEvidence.OFFLINE_CANDIDATE, instantFlowHundredths,
                    batteryPercent = scaleBatteryPercent, raw = emptyFrame) else null,
                message = SnapshotMessage.resource(ResourceMessage(R.string.mock_runtime_sample_notice)) { id, _ -> text(id) },
            )
        }
        val singleParams = singleCurveParameters
        if (singleParams != null) {
            return sampleSingleCurve(now, singleParams)
        }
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
        val scaleCaps = if (scaleConnected) mockScaleCapabilities() else null
        return MobileSnapshot(
            coffeeState = coffeeState, scaleState = if (scaleConnected) DeviceState.READY else DeviceState.DISCONNECTED,
            scaleCapabilities = scaleCaps,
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
                now, requireNotNull(scaleCaps),
                ScaleEvidence.OFFLINE_CANDIDATE, if (extracting) 70 else 0,
                batteryPercent = scaleBatteryPercent, raw = emptyFrame) else null,
            message = SnapshotMessage.resource(ResourceMessage(R.string.mock_runtime_sample_notice)) { id, _ -> text(id) },
            coffeeFailure = coffeeFailure,
        )
    }

    private fun sampleSingleCurve(now: Long, p: io.openhoyi.protocol.StartParameters): MobileSnapshot {
        val dtMs = if (singleLastSampleMs > 0L) (now - singleLastSampleMs).coerceIn(0L, 1_500L) else 0L
        singleLastSampleMs = now
        val elapsedMs = if (shotState == ExtractionState.RUNNING) (now - startedAtMs).coerceAtLeast(0L) else lastShotElapsedMs
        val elapsedSec = (elapsedMs / 1000L).toInt()
        var currentFlowTenths = 0
        var inBloom = false

        if (shotState == ExtractionState.RUNNING) {
            lastShotElapsedMs = elapsedMs
            singleStageElapsedMs += dtMs
            val segCount = p.segmentCount.coerceIn(1, 4)
            val totalLimitTenths = (p.maximumWaterMl * 10).coerceAtLeast(100).toDouble()

            when (singleFwState) {
                1 -> {
                    val isFlow = p.variableFlowLogic && p.firstSegmentFlowMode
                    val target = p.target1.toDouble()
                    val goalPressure = if (isFlow) (target * 0.45).coerceIn(4.0, 45.0) else target
                    val flowTenths = if (isFlow) target.coerceAtLeast(10.0) else (12.0 + target * 0.28).coerceIn(14.0, 42.0)
                    currentFlowTenths = flowTenths.toInt()
                    singlePressureTenths += (goalPressure - singlePressureTenths) * (dtMs / 900.0).coerceAtMost(1.0)
                    singleWaterTenths += flowTenths * (dtMs / 1000.0)
                    val stageSec = (singleStageElapsedMs / 1000L).toInt()
                    val timeExit = p.firstDurationSeconds > 0 && stageSec > p.firstDurationSeconds
                    val waterExit = p.firstFlowTenths > 0 && singleWaterTenths > p.firstFlowTenths
                    if (segCount > 1 && (timeExit || waterExit)) {
                        singleV1ActualTenths = singleWaterTenths
                        singleStageElapsedMs = 0L
                        singleFwState = if (p.preinfusionSeconds > 0) 2 else 3
                    } else if (segCount == 1 && singleWaterTenths >= totalLimitTenths) {
                        stop()
                    }
                }
                2 -> {
                    inBloom = true
                    currentFlowTenths = 0
                    val decayGoal = (singlePressureTenths * 0.25).coerceAtLeast(8.0)
                    singlePressureTenths += (decayGoal - singlePressureTenths) * (dtMs / 1400.0).coerceAtMost(1.0)
                    val bloomSec = (singleStageElapsedMs / 1000L).toInt()
                    if (bloomSec >= p.preinfusionSeconds) {
                        singleStageElapsedMs = 0L
                        singleFwState = 3
                    }
                }
                3, 4, 5 -> {
                    val isFlow = p.variableFlowLogic
                    val target = when (singleFwState) {
                        3 -> p.target2
                        4 -> p.target3
                        else -> p.target4
                    }.toDouble()
                    val goalPressure = if (isFlow) (target * 0.65).coerceIn(5.0, 75.0) else target
                    val flowTenths = if (isFlow) target.coerceAtLeast(10.0) else (14.0 + target * 0.14).coerceIn(14.0, 32.0)
                    currentFlowTenths = flowTenths.toInt()
                    singlePressureTenths += (goalPressure - singlePressureTenths) * (dtMs / 850.0).coerceAtMost(1.0)
                    singleWaterTenths += flowTenths * (dtMs / 1000.0)
                    if (singleFwState == 3 && segCount > 2 && p.secondFlowTenths > 0 &&
                        singleWaterTenths > singleV1ActualTenths + p.secondFlowTenths) {
                        singleStageElapsedMs = 0L
                        singleFwState = 4
                    } else if (singleFwState == 4 && segCount > 3 && p.thirdFlowTenths > 0 &&
                        singleWaterTenths >= singleV1ActualTenths + p.secondFlowTenths + p.thirdFlowTenths) {
                        singleStageElapsedMs = 0L
                        singleFwState = 5
                    } else if (singleWaterTenths >= totalLimitTenths) {
                        stop()
                    }
                }
            }
            if (elapsedMs >= 120_000L && shotState == ExtractionState.RUNNING) stop()

            // Beverage weight lags puck wetting (~14 mL absorption before cup drops begin).
            val cumulativeWaterTenths = singleHotSwitchPriorWaterTenths + singleWaterTenths
            val yieldRatio = if (p.variableFlowLogic) 0.84 else 0.68
            val wetOffsetTenths = if (p.variableFlowLogic) 80.0 else 140.0
            val equilibriumHg = ((cumulativeWaterTenths - wetOffsetTenths).coerceAtLeast(0.0) * 10.0 * yieldRatio)
            val deltaHg = (equilibriumHg - singleWeightHundredths).coerceAtLeast(0.0)
            singleWeightHundredths += deltaHg * (dtMs / 1_100.0).coerceAtMost(1.0)
            idleWeightHundredths = singleWeightHundredths.toInt()
        }

        val extracting = shotState == ExtractionState.RUNNING
        val instantScaleFlowHg = if (extracting && !inBloom && (singleHotSwitchPriorWaterTenths + singleWaterTenths) > 120.0) {
            (currentFlowTenths * 7).coerceIn(10, 450)
        } else 0
        val coffee = if (extracting) ExtractionTelemetry(
            slotOrPhase = activeSlot,
            elapsedSeconds = elapsedSec,
            pressureTenthsBar = singlePressureTenths.toInt().coerceIn(0, 140),
            totalWaterTenthsMl = singleWaterTenths.toInt().coerceIn(0, 65535),
            brewTemperatureHundredthsC = brewTemperatureHundredths,
            flowTenthsMlPerSecond = currentFlowTenths.coerceIn(0, 255),
            statusBits = if (inBloom) 0x60 else 0x40,
            manualStageRaw = 0,
            raw = emptyFrame,
        ) else IdleTelemetry(
            brewTemperatureHundredthsC = brewTemperatureHundredths,
            steamTemperatureHundredthsC = 12000,
            brewPressureTenthsBar = 0,
            steamPressureTenthsBar = 8,
            sleepStateRaw = if (sleeping) 1 else 0,
            alarmBits = 0,
            cupCount = settings.cupCount,
            extraSensorRaw = 0,
            raw = emptyFrame,
        )
        val coffeeReady = coffeeState == DeviceState.READY
        val scaleCaps = if (scaleConnected) mockScaleCapabilities() else null
        return MobileSnapshot(
            coffeeState = coffeeState,
            scaleState = if (scaleConnected) DeviceState.READY else DeviceState.DISCONNECTED,
            scaleCapabilities = scaleCaps,
            coffee = if (coffeeReady) coffee else null,
            coffeeAt = if (coffeeReady) now else null,
            alarmBits = if (coffeeReady) 0 else null,
            alarmAt = if (coffeeReady) now else null,
            settings = if (coffeeReady) settings else null,
            settingsAt = if (coffeeReady) now else null,
            sleepFirstAt = if (coffeeReady) now else null,
            sleepSecondAt = if (coffeeReady) now else null,
            sleepFirst = if (coffeeReady) SleepPart(0, schedule.days.foldIndexed(0) { index, bits, day ->
                bits or if (day.enabled) (0x80 shr index) else 0
            }, schedule.days.take(4).map(WeeklySleepDay::time), emptyFrame) else null,
            sleepSecond = if (coffeeReady) SleepPart(4, null, schedule.days.drop(4).map(WeeklySleepDay::time), emptyFrame) else null,
            scaleObservation = if (scaleConnected) ScaleObservation(
                if (extracting) singleWeightHundredths.toInt() else idleWeightHundredths,
                now, requireNotNull(scaleCaps),
                ScaleEvidence.OFFLINE_CANDIDATE, instantScaleFlowHg,
                batteryPercent = scaleBatteryPercent, raw = emptyFrame,
            ) else null,
            message = SnapshotMessage.resource(ResourceMessage(R.string.mock_runtime_sample_notice)) { id, _ -> text(id) },
            coffeeFailure = coffeeFailure,
        )
    }

    private fun sampleManualLever(now: Long): MobileSnapshot {
        val elapsedMs = (now - manualLeverStartedAtMs).coerceAtLeast(0L)
        if (elapsedMs >= MANUAL_LEVER_DURATION_MS) {
            stopManualLever()
        }
        val dtMs = (now - manualLeverLastSampleMs).coerceIn(0L, 1_500L)
        manualLeverLastSampleMs = now
        val extracting = manualLeverActive
        var opening = 0
        var flowTenths = 0
        var instantScaleFlowHg = 0
        if (extracting) {
            opening = manualLeverOpeningAt(elapsedMs)
            val targetPressureTenths = (opening * 1.05).coerceIn(2.0, 92.0)
            if (dtMs > 0L) {
                manualLeverPressureTenths += (targetPressureTenths - manualLeverPressureTenths) *
                    (dtMs / 650.0).coerceAtMost(1.0)
            }
            flowTenths = (6.0 + opening * 0.24).toInt().coerceIn(6, 28)
            manualLeverWaterTenths += flowTenths * (dtMs / 1000.0)
            val equilibriumHg = (manualLeverWaterTenths - 90.0).coerceAtLeast(0.0) * 10.0 * 0.74
            val deltaHg = (equilibriumHg - manualLeverWeightHundredths).coerceAtLeast(0.0)
            if (dtMs > 0L) {
                manualLeverWeightHundredths += deltaHg * (dtMs / 900.0).coerceAtMost(1.0)
                idleWeightHundredths = manualLeverWeightHundredths.toInt()
                instantScaleFlowHg = if (manualLeverWaterTenths > 90.0) {
                    (deltaHg * 1000.0 / 900.0).toInt().coerceIn(0, 350)
                } else 0
            }
        }
        val tempHundredths = brewTemperatureHundredths +
            if (extracting) (kotlin.math.sin(elapsedMs / 4500.0) * 18.0).toInt() else 0
        val coffee = if (extracting) ExtractionTelemetry(
            slotOrPhase = MANUAL_LEVER_SLOT,
            elapsedSeconds = (elapsedMs / 1000L).toInt(),
            pressureTenthsBar = manualLeverPressureTenths.toInt().coerceIn(0, 120),
            totalWaterTenthsMl = manualLeverWaterTenths.toInt().coerceIn(0, 65535),
            brewTemperatureHundredthsC = tempHundredths,
            flowTenthsMlPerSecond = flowTenths,
            statusBits = 0x40,
            manualStageRaw = opening,
            raw = emptyFrame,
        ) else IdleTelemetry(
            brewTemperatureHundredthsC = brewTemperatureHundredths,
            steamTemperatureHundredthsC = 12000,
            brewPressureTenthsBar = 0,
            steamPressureTenthsBar = 8,
            sleepStateRaw = if (sleeping) 1 else 0,
            alarmBits = 0,
            cupCount = settings.cupCount,
            extraSensorRaw = 0,
            raw = emptyFrame,
        )
        val coffeeReady = coffeeState == DeviceState.READY
        val scaleCaps = if (scaleConnected) mockScaleCapabilities() else null
        return MobileSnapshot(
            coffeeState = coffeeState,
            scaleState = if (scaleConnected) DeviceState.READY else DeviceState.DISCONNECTED,
            scaleCapabilities = scaleCaps,
            coffee = if (coffeeReady) coffee else null,
            coffeeAt = if (coffeeReady) now else null,
            alarmBits = if (coffeeReady) 0 else null,
            alarmAt = if (coffeeReady) now else null,
            settings = if (coffeeReady) settings else null,
            settingsAt = if (coffeeReady) now else null,
            sleepFirstAt = if (coffeeReady) now else null,
            sleepSecondAt = if (coffeeReady) now else null,
            sleepFirst = if (coffeeReady) SleepPart(0, schedule.days.foldIndexed(0) { index, bits, day ->
                bits or if (day.enabled) (0x80 shr index) else 0
            }, schedule.days.take(4).map(WeeklySleepDay::time), emptyFrame) else null,
            sleepSecond = if (coffeeReady) SleepPart(4, null, schedule.days.drop(4).map(WeeklySleepDay::time), emptyFrame) else null,
            scaleObservation = if (scaleConnected) ScaleObservation(
                if (extracting) manualLeverWeightHundredths.toInt() else idleWeightHundredths,
                now, requireNotNull(scaleCaps),
                ScaleEvidence.OFFLINE_CANDIDATE, instantScaleFlowHg,
                batteryPercent = scaleBatteryPercent, raw = emptyFrame,
            ) else null,
            message = SnapshotMessage.resource(ResourceMessage(R.string.mock_runtime_sample_notice)) { id, _ -> text(id) },
            coffeeFailure = coffeeFailure,
        )
    }

    companion object {
        const val MANUAL_LEVER_SLOT = 7
        const val MANUAL_LEVER_DURATION_MS = 30_000L

        /**
         * Representative ~30s barista manual lever profile:
         * 0-5s pre-infusion ramp (3% -> 35% plateau) -> 5-12s full pressure (85%) ->
         * 12-20s stepped taper (68%) -> 20-25s tail (42%) -> 25-30s smooth close (12%).
         */
        fun manualLeverOpeningAt(elapsedMs: Long): Int {
            val t = elapsedMs.coerceIn(0L, MANUAL_LEVER_DURATION_MS)
            fun lerp(t0: Long, t1: Long, v0: Int, v1: Int): Int {
                val frac = (t - t0).toDouble() / (t1 - t0).toDouble()
                return kotlin.math.round(v0 + (v1 - v0) * frac).toInt()
            }
            val value = when {
                t < 2_000L -> lerp(0L, 2_000L, 3, 35)
                t < 5_000L -> 35
                t < 7_500L -> lerp(5_000L, 7_500L, 35, 85)
                t < 12_000L -> 85
                t < 14_500L -> lerp(12_000L, 14_500L, 85, 68)
                t < 20_000L -> 68
                t < 22_500L -> lerp(20_000L, 22_500L, 68, 42)
                t < 25_000L -> 42
                else -> lerp(25_000L, MANUAL_LEVER_DURATION_MS, 42, 12)
            }
            return value.coerceIn(0, 100)
        }
    }
}
