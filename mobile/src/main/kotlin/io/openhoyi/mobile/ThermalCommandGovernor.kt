package io.openhoyi.mobile

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Exact replica of HOYI firmware `1.1.4` / `1.1.6` heater control loop (`0x0800BFFC` + `0x0800BED0`).
 *
 * Firmware executes every 600 ms (`6 × 100 ms` main ticks) and computes PWM duty in `[0.0, 1.0]`:
 * - When brewing (`S+0x28 == 2`): `Kp = 20, Ki = 100, I_limit = 15%`, plus forced `100%` override
 *   whenever `flow > 2.5 mL/s && T_ntc < T_set` (`0x0800C1B8`).
 * - When idle (`S+0x28 != 2`, 3-way solenoid vented): piecewise PI by error `e = T_set - T_ntc`:
 *   - `e <= -0.1`: integral reset to 0, output `0%`
 *   - `-0.1 < e < 1.0`: `Kp = 23, Ki = 0.5, I_limit = 3%`
 *   - `1.0 <= e < 1.5`: `Kp = 10, Ki = 2.0, I_limit = 15%`
 *   - `1.5 <= e < 10.0`: `Kp = 5, Ki = 2.0, I_limit = 10%`
 *   - `e >= 10.0`: direct `100%` bang-bang (bypasses PI)
 *
 * Importantly, both idle and `0x02` pour heating compare against `S+0xF0` (written by `0x11 brewWait`
 * or restored from global `S+0xF8` via `brewWait(0)`).
 */
internal class FirmwareHeaterPiModel(
    private var integralAccum: Double = 0.0,
    private var accumSec: Double = 0.0,
    private var lastDuty: Double = 0.05,
) {
    fun copy(): FirmwareHeaterPiModel = FirmwareHeaterPiModel(integralAccum, accumSec, lastDuty)

    fun step(dtSec: Double, setpointC: Double, tempC: Double, isBrewing: Boolean, flowMlPerSec: Double): Double {
        accumSec += dtSec
        if (accumSec + 1e-9 >= PI_PERIOD_SEC) {
            accumSec -= PI_PERIOD_SEC
            val error = setpointC - tempC
            val outPct = if (isBrewing) {
                var pct = runPi(error, kp = 20.0, ki = 100.0, iLimitPct = 15.0)
                if (flowMlPerSec > 2.5 && tempC < setpointC) {
                    pct = 100.0
                }
                pct
            } else {
                when {
                    error < 1.0 -> runPi(error, kp = 23.0, ki = 0.5, iLimitPct = 3.0)
                    error < 1.5 -> runPi(error, kp = 10.0, ki = 2.0, iLimitPct = 15.0)
                    error < 10.0 -> runPi(error, kp = 5.0, ki = 2.0, iLimitPct = 10.0)
                    else -> 100.0
                }
            }
            lastDuty = (outPct / 100.0).coerceIn(0.0, 1.0)
        }
        return lastDuty
    }

    private fun runPi(error: Double, kp: Double, ki: Double, iLimitPct: Double): Double {
        if (error <= -0.1) {
            integralAccum = 0.0
            return 0.0
        }
        val pTerm = kp * error
        val lim = 100.0 * iLimitPct
        integralAccum = (integralAccum + ki * error).coerceIn(-lim, lim)
        return (pTerm + integralAccum / 100.0).coerceIn(0.0, 100.0)
    }

    companion object {
        internal const val PI_PERIOD_SEC = 0.6
    }
}

/**
 * 2-node grey-box Kalman thermal observer (`x = [T_core, T_ntc]`) + transport-delay FIFO buffers,
 * fitted directly to real HOYI thermoblock hardware logs (`0.422 °C` open-loop RMSE over 172 s).
 *
 * Physical ODE:
 * ```
 * dT_core/dt = kHeat * u(t - L_u) - kFlow * F(t - L_f) * (T_core - T_in)
 *              - k12 * (T_core - T_ntc) - kAmb * (T_core - T_amb)
 * dT_ntc/dt  = k21 * (T_core - T_ntc) - kF2 * F(t - L_f) * (T_ntc - T_in)
 *              - kAmb * (T_ntc - T_amb)
 * ```
 * Runs continuously across both pouring and resting phases in `0.2 s` sub-steps so pour heat injection
 * and cold-water cooling carry directly into the following drawdown rest.
 */
internal class GreyBoxThermalObserver {
    private var initialized: Boolean = false
    private var lastObservedMs: Long = 0L

    // State vector x = [T_core, T_ntc]
    private var tCore: Double = 93.0
    private var tNtc: Double = 93.0

    // 2x2 symmetric error covariance P = [[p00, p01], [p01, p11]]
    private var p00: Double = 2.0
    private var p01: Double = 0.0
    private var p11: Double = 0.1

    private val pi = FirmwareHeaterPiModel()
    private val uDelayBuf = ArrayDeque<Double>(U_DELAY_STEPS + 2)
    private val fDelayBuf = ArrayDeque<Double>(F_DELAY_STEPS + 2)

    val isInitialized: Boolean get() = initialized
    val estimatedCoreC: Double get() = tCore
    val estimatedNtcC: Double get() = tNtc

    fun reset() {
        initialized = false
        lastObservedMs = 0L
        uDelayBuf.clear()
        fDelayBuf.clear()
    }

    /**
     * Ingests a live corrected NTC sample (`tempC`), active firmware setpoint `S+0xF0` (`activeSetpointC`),
     * brewing flag (`isBrewing`), and machine pump flow (`flowMlPerSec`) at monotonic `nowMs`.
     */
    fun observe(
        tempC: Double,
        activeSetpointC: Double,
        isBrewing: Boolean,
        flowMlPerSec: Double,
        nowMs: Long,
    ) {
        if (!initialized) {
            initializeAt(tempC, nowMs)
            return
        }
        val rawDtSec = (nowMs - lastObservedMs) / 1000.0
        if (rawDtSec < 0.05) return
        val clampedDtSec = rawDtSec.coerceAtMost(MAX_CATCHUP_SEC)
        val steps = max(1, kotlin.math.round(clampedDtSec / STEP_SEC).toInt())
        val dt = clampedDtSec / steps
        val clampedFlow = flowMlPerSec.coerceIn(0.0, 15.0)
        for (i in 0 until steps) {
            val isFinalSubStep = (i == steps - 1)
            stepKalman(
                dt = dt,
                tMeas = if (isFinalSubStep) tempC else null,
                setpointC = activeSetpointC,
                isBrewing = isBrewing,
                flow = clampedFlow,
            )
        }
        lastObservedMs = nowMs
    }

    /**
     * Predicts the idle (`flow = 0`) temperature trajectory over [horizonSec] when holding
     * `0x11 brewWait = holdSetpointC` for [holdSec] and then switching to [afterSetpointC].
     * Returns `(peakNtcC, endNtcC)`.
     */
    fun forecastIdle(
        holdSetpointC: Double,
        holdSec: Double,
        afterSetpointC: Double,
        horizonSec: Double = DEFAULT_HORIZON_SEC,
    ): ForecastResult {
        if (!initialized) return ForecastResult(tNtc, tNtc)
        val totalSteps = max(1, kotlin.math.round(horizonSec / STEP_SEC).toInt())
        val holdSteps = kotlin.math.round(holdSec / STEP_SEC).toInt().coerceIn(0, totalSteps)

        var th = tCore
        var tn = tNtc
        val piSim = pi.copy()
        val uBuf = DoubleArray(uDelayBuf.size) { uDelayBuf[it] }
        val fBuf = DoubleArray(fDelayBuf.size) { fDelayBuf[it] }
        var uHead = 0
        var fHead = 0

        var peak = tn
        for (k in 0 until totalSteps) {
            val cmd = if (k < holdSteps) holdSetpointC else afterSetpointC
            val uNow = piSim.step(STEP_SEC, cmd, tn, isBrewing = false, flowMlPerSec = 0.0)
            val uDel = uBuf[uHead]
            uBuf[uHead] = uNow
            uHead = (uHead + 1) % uBuf.size

            val fDel = fBuf[fHead]
            fBuf[fHead] = 0.0
            fHead = (fHead + 1) % fBuf.size

            val next = rk2Step(th, tn, uDel, fDel, STEP_SEC)
            th = next.first
            tn = next.second
            if (tn > peak) peak = tn
        }
        return ForecastResult(peakC = peak, endC = tn)
    }

    private fun initializeAt(tempC: Double, nowMs: Long) {
        tNtc = tempC
        tCore = tempC + (K_AMB / K21) * (tempC - T_AMB)
        p00 = 2.0
        p01 = 0.0
        p11 = 0.1
        uDelayBuf.clear()
        fDelayBuf.clear()
        val uEq = ((K_AMB * (tCore - T_AMB) + K12 * (tCore - tNtc)) / K_HEAT).coerceIn(0.0, 0.25)
        repeat(U_DELAY_STEPS + 1) { uDelayBuf.addLast(uEq) }
        repeat(F_DELAY_STEPS + 1) { fDelayBuf.addLast(0.0) }
        lastObservedMs = nowMs
        initialized = true
    }

    private fun stepKalman(
        dt: Double,
        tMeas: Double?,
        setpointC: Double,
        isBrewing: Boolean,
        flow: Double,
    ) {
        val uNow = pi.step(dt, setpointC, tMeas ?: tNtc, isBrewing, flow)
        uDelayBuf.addLast(uNow)
        val uDel = uDelayBuf.removeFirst()
        fDelayBuf.addLast(flow)
        val fDel = fDelayBuf.removeFirst()

        // 1. State predict via RK2
        val (thPred, tnPred) = rk2Step(tCore, tNtc, uDel, fDel, dt)

        // 2. Covariance predict: P_pred = F * P * F^T + Q
        val f00 = 1.0 + dt * (-K_FLOW * fDel - K12 - K_AMB)
        val f01 = dt * K12
        val f10 = dt * K21
        val f11 = 1.0 + dt * (-K21 - K_F2 * fDel - K_AMB)

        val a00 = f00 * p00 + f01 * p01
        val a01 = f00 * p01 + f01 * p11
        val a10 = f10 * p00 + f11 * p01
        val a11 = f10 * p01 + f11 * p11

        val dtScale = dt / STEP_SEC
        val pp00 = a00 * f00 + a01 * f01 + Q_CORE * dtScale
        val pp01 = a00 * f10 + a01 * f11
        val pp11 = a10 * f10 + a11 * f11 + Q_NTC * dtScale

        if (tMeas == null) {
            tCore = thPred
            tNtc = tnPred
            p00 = pp00
            p01 = pp01
            p11 = pp11
            return
        }

        // 3. Measurement update: y = T_ntc (H = [0, 1])
        val innov = tMeas - tnPred
        val s = pp11 + R_MEAS
        val k0 = pp01 / s
        val k1 = pp11 / s

        tCore = (thPred + k0 * innov).coerceIn(20.0, 125.0)
        tNtc = (tnPred + k1 * innov).coerceIn(20.0, 120.0)
        p00 = max(1e-5, pp00 - k0 * pp01)
        p01 = pp01 - k0 * pp11
        p11 = max(1e-5, pp11 - k1 * pp11)
    }

    private fun rk2Step(th: Double, tn: Double, u: Double, flow: Double, dt: Double): Pair<Double, Double> {
        val dh1 = K_HEAT * u - K_FLOW * flow * (th - T_IN) - K12 * (th - tn) - K_AMB * (th - T_AMB)
        val dn1 = K21 * (th - tn) - K_F2 * flow * (tn - T_IN) - K_AMB * (tn - T_AMB)
        val thMid = th + 0.5 * dt * dh1
        val tnMid = tn + 0.5 * dt * dn1
        val dh2 = K_HEAT * u - K_FLOW * flow * (thMid - T_IN) - K12 * (thMid - tnMid) - K_AMB * (thMid - T_AMB)
        val dn2 = K21 * (thMid - tnMid) - K_F2 * flow * (tnMid - T_IN) - K_AMB * (tnMid - T_AMB)
        return (th + dt * dh2) to (tn + dt * dn2)
    }

    data class ForecastResult(
        val peakC: Double,
        val endC: Double,
    )

    companion object {
        internal const val STEP_SEC = 0.2
        internal const val MAX_CATCHUP_SEC = 5.0
        internal const val DEFAULT_HORIZON_SEC = 18.0

        // Fitted real-machine HOYI thermoblock parameters (70e562f2, 172s open-loop RMSE = 0.422 °C)
        internal const val K_HEAT = 1.24083
        internal const val K_FLOW = 0.00349
        internal const val K12 = 0.04380
        internal const val K21 = 0.07593
        internal const val K_F2 = 0.00076
        internal const val K_AMB = 0.00060
        internal const val T_IN = 22.0
        internal const val T_AMB = 25.0
        internal const val U_DELAY_STEPS = 25 // 4.91 s / 0.2 s
        internal const val F_DELAY_STEPS = 22 // 4.50 s / 0.2 s

        // 2-state Kalman noise covariances (per 0.2 s step)
        internal const val Q_CORE = 0.08
        internal const val Q_NTC = 0.002
        internal const val R_MEAS = 0.09
    }
}

/**
 * Two-Sided Reference / Command Governor for HOYI Studio Mode inter-pour thermal recovery.
 *
 * Uses [GreyBoxThermalObserver] + [FirmwareHeaterPiModel] to choose temporary RAM-only
 * `0x11 brewWait` setpoints during drawdown rests:
 * - **Predictive Boost** (`targetC + 1 .. maxPreheatC`): selects the highest integer setpoint
 *   whose 2 s hold + coast-up peak stays within `targetC + 0.25 °C` — automatically preventing
 *   low-temperature (`86–88 °C`) bang-bang overshoot while accelerating recovery at `90–96 °C`.
 * - **Active 0%-PWM Brake** (`max(75, floor(T_meas) - 2)`): when stored core heat is already
 *   sufficient to coast to `targetC`, cuts firmware idle PI to `0%` instead of letting `T_set = targetC`
 *   keep adding 20–30% idle power on top of pour inertia.
 * - **Pre-Pour Clean Restore**: ~1.2 s before `nextRunAtMs`, restores `S+0xF0` back to `targetC`
 *   (or cancels via `0` when `targetC == boilerSetpointC`, unconditionally clearing firmware `S+0xd6`).
 */
internal object ThermalCommandGovernor {
    internal const val MIN_BREW_WAIT_C = 75
    internal const val MAX_PREHEAT_C = 96
    internal const val PRE_POUR_RESTORE_WINDOW_MS = 1_200L
    internal const val MIN_COMMAND_DWELL_MS = 2_000L
    internal const val ZERO_HEAT_PEAK_MARGIN_C = 0.05
    internal const val HOLD_TARGET_OVERSHOOT_MARGIN_C = 0.30
    internal const val BOOST_PEAK_MARGIN_C = 0.25
    internal const val BOOST_HOLD_EVAL_SEC = 2.0
    internal const val BOOST_DEFICIT_THRESHOLD_C = 0.50

    /**
     * Computes the desired `0x11 brewWait` command (`75..96`, or `0` to cancel back to global setpoint)
     * for an active drawdown rest.
     */
    fun chooseRestSetpoint(
        observer: GreyBoxThermalObserver,
        measuredTempC: Double,
        targetC: Int,
        remainingToDueMs: Long,
        maxCommandC: Int = MAX_PREHEAT_C,
    ): Int {
        val clampedMax = maxCommandC.coerceIn(targetC.coerceIn(MIN_BREW_WAIT_C, 105), 105)
        val brakeC = (floor(measuredTempC).toInt() - 2).coerceIn(MIN_BREW_WAIT_C, clampedMax)

        if (!observer.isInitialized) {
            return targetC.coerceIn(MIN_BREW_WAIT_C, clampedMax)
        }

        val remSec = max(0.0, remainingToDueMs / 1000.0)
        val horizonSec = min(22.0, max(15.0, remSec + 4.0))

        // 1. Check pure 0%-PWM coast-up trajectory first
        val zeroHeat = observer.forecastIdle(
            holdSetpointC = brakeC.toDouble(),
            holdSec = 0.0,
            afterSetpointC = brakeC.toDouble(),
            horizonSec = horizonSec,
        )
        if (zeroHeat.peakC >= targetC + ZERO_HEAT_PEAK_MARGIN_C) {
            // Core already has enough stored heat to reach target with ZERO additional heating.
            // If we're already at/below target and the end of the horizon cools below target - 0.3C, hold target.
            return if (measuredTempC <= targetC + ZERO_HEAT_PEAK_MARGIN_C && zeroHeat.endC < targetC - 0.30) {
                targetC.coerceIn(MIN_BREW_WAIT_C, clampedMax)
            } else {
                brakeC
            }
        }

        // 2. Check holding steady targetC: if firmware's own idle PI will overshoot, apply 0%-PWM brake
        val steadyTarget = observer.forecastIdle(
            holdSetpointC = targetC.toDouble(),
            holdSec = horizonSec,
            afterSetpointC = targetC.toDouble(),
            horizonSec = horizonSec,
        )
        if (steadyTarget.peakC >= targetC + HOLD_TARGET_OVERSHOOT_MARGIN_C) {
            return brakeC
        }

        // 3. Thermal deficit exists: only boost above targetC when at least 0.5°C below target.
        if (measuredTempC >= targetC - BOOST_DEFICIT_THRESHOLD_C) {
            return targetC.coerceIn(MIN_BREW_WAIT_C, clampedMax)
        }
        var bestCmd = targetC.coerceIn(MIN_BREW_WAIT_C, clampedMax)
        for (cand in (targetC + 1)..clampedMax) {
            val forecast = observer.forecastIdle(
                holdSetpointC = cand.toDouble(),
                holdSec = BOOST_HOLD_EVAL_SEC,
                afterSetpointC = brakeC.toDouble(),
                horizonSec = horizonSec,
            )
            if (forecast.peakC <= targetC + BOOST_PEAK_MARGIN_C) {
                bestCmd = cand
            }
        }
        return bestCmd
    }

    /**
     * Predicts the coast-up peak (°C) under zero additional heating (`0% PWM`) over the next 12 s.
     * Used to decide whether the thermoblock core is already thermally charged for early lead start.
     */
    fun predictedZeroHeatPeakC(observer: GreyBoxThermalObserver, measuredTempC: Double): Double {
        if (!observer.isInitialized) return measuredTempC
        val brakeC = (floor(measuredTempC).toInt() - 2).coerceIn(MIN_BREW_WAIT_C, MAX_PREHEAT_C)
        return observer.forecastIdle(
            holdSetpointC = brakeC.toDouble(),
            holdSec = 0.0,
            afterSetpointC = brakeC.toDouble(),
            horizonSec = 12.0,
        ).peakC
    }
}
