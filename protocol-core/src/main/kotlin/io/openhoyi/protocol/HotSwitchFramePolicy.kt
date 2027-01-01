package io.openhoyi.protocol

/**
 * Per-stage control mode for 0x02 hot-switching while extraction is active (`S+0x28 == 2`).
 * Verified on stock STM32 firmware 1.1.4 / 1.1.5 / 1.1.6 (and blind-basket 1.1.3):
 * direct 20-byte 0x02 dispatch switches target without venting 3-way solenoid `PA11` or zeroing pump PWM.
 */
enum class HotSwitchStageMode {
    PRESSURE_CONSTANT,
    PRESSURE_FOLLOW,
    FLOW,
    BLOOM,
}

/**
 * Builds and validates 20-byte `0x02` hot-switch frames against all firmware safety invariants:
 * - Pressure stages lock `firstDurationSeconds = 254`, `segmentCount >= 2`, `target1 == target2`
 *   to avoid firmware 1.1.4+ exiting `state 1` at `t=1s` when `firstDurationSeconds == 0`.
 * - Flow stages lock `variableFlowLogic = true`, `firstSegmentFlowMode = true`, `segmentCount >= 2`,
 *   `firstDurationSeconds = 254`, `target1 == target2`.
 * - Bloom stages enter firmware `state 2` (pump off, 3-way solenoid closed) via `preinfusionSeconds`
 *   with `firstDurationSeconds = 0`, `target1 = 5`, `target2 = 10`.
 * - Every frame carries a bounded remaining safety water hard ceiling (`1..MAX_SAFETY_WATER_ML`)
 *   so the machine stops safely even if the App disconnects or crashes.
 */
object HotSwitchFrameBuilder {
    const val SLOT = 7
    const val MAX_SAFETY_WATER_ML = 500
    const val PRESSURE_FIRST_DURATION_LOCK = 254
    const val BLOOM_BUFFER_SECONDS = 3
    const val MAX_BLOOM_WIRE_SECONDS = 127

    fun build(
        mode: HotSwitchStageMode,
        targetTenths: Int,
        temperatureC: Int,
        remainingSafetyWaterMl: Int,
        bloomSeconds: Int = 0,
    ): StartParameters {
        require(temperatureC in 75..105) { "temperatureC outside 75..105" }
        require(remainingSafetyWaterMl in 1..MAX_SAFETY_WATER_ML) {
            "remainingSafetyWaterMl outside 1..$MAX_SAFETY_WATER_ML"
        }
        val waterTenths = remainingSafetyWaterMl * 10
        return when (mode) {
            HotSwitchStageMode.PRESSURE_CONSTANT, HotSwitchStageMode.PRESSURE_FOLLOW -> {
                require(targetTenths in 10..120) { "Pressure hot-switch target outside 10..120 (1.0..12.0 bar)" }
                StartParameters(
                    pressureLogic = mode == HotSwitchStageMode.PRESSURE_FOLLOW,
                    variableFlowLogic = false,
                    segmentCount = 2,
                    slot = SLOT,
                    temperatureC = temperatureC,
                    maximumWaterMl = remainingSafetyWaterMl,
                    firstSegmentFlowMode = false,
                    preinfusionSeconds = 0,
                    target1 = targetTenths,
                    target2 = targetTenths,
                    target3 = 0,
                    target4 = 0,
                    firstFlowTenths = waterTenths,
                    firstDurationSeconds = PRESSURE_FIRST_DURATION_LOCK,
                    secondFlowTenths = waterTenths,
                    thirdFlowTenths = 0,
                    fourthFlowTenths = 0,
                )
            }
            HotSwitchStageMode.FLOW -> {
                require(targetTenths in 10..100) { "Flow hot-switch target outside 10..100 (1.0..10.0 mL/s)" }
                StartParameters(
                    pressureLogic = false,
                    variableFlowLogic = true,
                    segmentCount = 2,
                    slot = SLOT,
                    temperatureC = temperatureC,
                    maximumWaterMl = remainingSafetyWaterMl,
                    firstSegmentFlowMode = true,
                    preinfusionSeconds = 0,
                    target1 = targetTenths,
                    target2 = targetTenths,
                    target3 = 0,
                    target4 = 0,
                    firstFlowTenths = waterTenths,
                    firstDurationSeconds = PRESSURE_FIRST_DURATION_LOCK,
                    secondFlowTenths = waterTenths,
                    thirdFlowTenths = 0,
                    fourthFlowTenths = 0,
                )
            }
            HotSwitchStageMode.BLOOM -> {
                require(bloomSeconds in 1..120) { "Bloom duration outside 1..120s" }
                val wireBloom = (bloomSeconds + BLOOM_BUFFER_SECONDS).coerceIn(1, MAX_BLOOM_WIRE_SECONDS)
                StartParameters(
                    pressureLogic = false,
                    variableFlowLogic = false,
                    segmentCount = 2,
                    slot = SLOT,
                    temperatureC = temperatureC,
                    maximumWaterMl = remainingSafetyWaterMl,
                    firstSegmentFlowMode = false,
                    preinfusionSeconds = wireBloom,
                    target1 = 5,
                    target2 = 10,
                    target3 = 0,
                    target4 = 0,
                    firstFlowTenths = 10,
                    firstDurationSeconds = 0,
                    secondFlowTenths = waterTenths,
                    thirdFlowTenths = 0,
                    fourthFlowTenths = 0,
                )
            }
        }
    }
}

/** Narrow protocol gate for mid-extraction `0x02` hot-switch frames. */
object HotSwitchFramePolicy {
    fun permits(p: StartParameters): Boolean {
        if (p.slot != HotSwitchFrameBuilder.SLOT) return false
        if (p.segmentCount < 2) return false
        if (p.maximumWaterMl !in 1..HotSwitchFrameBuilder.MAX_SAFETY_WATER_ML) return false
        if (!CustomCurveStartPolicy.permits(p)) return false
        return when {
            !p.variableFlowLogic && p.preinfusionSeconds > 0 ->
                p.firstDurationSeconds == 0 && p.target1 == 5 && p.target2 == 10 &&
                    p.firstFlowTenths == 10 && !p.pressureLogic && !p.firstSegmentFlowMode
            !p.variableFlowLogic ->
                p.firstDurationSeconds == HotSwitchFrameBuilder.PRESSURE_FIRST_DURATION_LOCK &&
                    p.target1 == p.target2 && p.preinfusionSeconds == 0 && !p.firstSegmentFlowMode
            else ->
                p.firstSegmentFlowMode &&
                    p.firstDurationSeconds == HotSwitchFrameBuilder.PRESSURE_FIRST_DURATION_LOCK &&
                    p.target1 == p.target2 && p.preinfusionSeconds == 0
        }
    }
}
