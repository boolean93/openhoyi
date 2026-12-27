package io.openhoyi.session

/**
 * Pure, deterministic state machine for detecting one-way BLE downlink stalls
 * (healthy 0x40/0x80 uplink while 0x02/0x01 GATT writes silently fail to reach STM32)
 * and executing the 3-step self-recovery policy:
 *
 * 1. Read-only 0x01 probe (3s timeout) when awake idle, never touching pump/heater/scale.
 * 2. Bounded single coffee BLE reconnect (never touching scale, never resending 0x02).
 * 3. Persistent P1 CONTROL_UNRESPONSIVE state when reconnect fails or handshake gets no 0x83,
 *    preserving uplink telemetry for physical manual-lever recording and auto-clearing on reboot.
 */
enum class CoffeeDownlinkPhase {
    HEALTHY,
    START_UNRESPONSIVE,
    PROBING,
    AUTO_RECONNECTING,
    CONTROL_UNRESPONSIVE,
}

enum class CoffeeDownlinkTrigger {
    NONE,
    TRUNCATED_PACKET_SENTINEL,
    START_UNRESPONSIVE,
    EARLY_MANUAL_STOP,
    MANUAL_RECONNECT,
}

enum class CoffeeDownlinkProbeOutcome {
    REPLIED_OK,
    TIMED_OUT,
    ABORTED_ACTIVE,
    CANCELLED_OR_OTHER,
}

sealed interface CoffeeDownlinkAction {
    data object StartReadOnlyProbe : CoffeeDownlinkAction
    data object CancelReadOnlyProbe : CoffeeDownlinkAction
    data object ExecuteBoundedAutoReconnect : CoffeeDownlinkAction
    data object ExecuteManualReconnectNow : CoffeeDownlinkAction
    data object BeginStopCleanupThenManualReconnect : CoffeeDownlinkAction
}

data class CoffeeDownlinkSnapshot(
    val phase: CoffeeDownlinkPhase = CoffeeDownlinkPhase.HEALTHY,
    val trigger: CoffeeDownlinkTrigger = CoffeeDownlinkTrigger.NONE,
    val showReconnectedNotice: Boolean = false,
    val pendingSentinelProbe: Boolean = false,
    val pendingEarlyStopProbe: Boolean = false,
    val pendingReconnectAfterCleanup: Boolean = false,
    val autoProbesUsedInCycle: Int = 0,
    val autoReconnectsUsedInCycle: Int = 0,
) {
    val isStartUnresponsive: Boolean get() = phase == CoffeeDownlinkPhase.START_UNRESPONSIVE
    val isControlUnresponsive: Boolean get() = phase == CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
    val isProbing: Boolean get() = phase == CoffeeDownlinkPhase.PROBING
    val isAutoReconnecting: Boolean get() = phase == CoffeeDownlinkPhase.AUTO_RECONNECTING
}

class CoffeeDownlinkRecovery {
    companion object {
        /**
         * Time after 0x02 start write completion (excluding scale tare preflight) with zero 0x80
         * extraction frames before entering START_UNRESPONSIVE.
         * Real HOYI 1.1.3-1.1.6 cold-start first 0x80 latency is 41-440ms (>15x margin at 7s).
         */
        const val START_UNRESPONSIVE_THRESHOLD_MS = 7_000L

        /** Minimum wait with zero 0x80 frames before manual stop arms post-stop read-only probe. */
        const val EARLY_MANUAL_STOP_PROBE_THRESHOLD_MS = 3_000L

        /** Step 1 bounded read-only 0x01 probe timeout. */
        const val PROBE_TIMEOUT_MS = 3_000L

        /**
         * Scale-tare preflight single-frame idle jitter tolerance (1.5s -> 3s).
         * Real state changes (sleep / alarm / manual lever / BLE disconnect) still block instantly.
         */
        const val TARE_PREFLIGHT_IDLE_MAX_AGE_MS = 3_000L

        /** Sync timeout during downlink-recovery reconnect before preserving uplink-only read mode. */
        const val RECOVERY_SYNC_TIMEOUT_MS = 5_000L

        const val MAX_AUTO_PROBES_PER_CYCLE = 1
        const val MAX_AUTO_RECONNECTS_PER_CYCLE = 1
    }

    private var phase: CoffeeDownlinkPhase = CoffeeDownlinkPhase.HEALTHY
    private var trigger: CoffeeDownlinkTrigger = CoffeeDownlinkTrigger.NONE
    private var showReconnectedNotice: Boolean = false
    private var userPerceivedFault: Boolean = false

    private var trackedAddress: String? = null
    private var activeStartGeneration: Long? = null
    private var activeStartSentAtMs: Long? = null
    private var sawExtractionSinceStart: Boolean = false

    private var pendingSentinelProbe: Boolean = false
    private var pendingSentinelGeneration: Long? = null
    private var pendingEarlyStopProbe: Boolean = false
    private var pendingEarlyStopGeneration: Long? = null
    private var pendingReconnectAfterCleanup: Boolean = false

    private var probeSilent: Boolean = false
    private var probeGeneration: Long? = null
    private var autoReconnectSilent: Boolean = false
    private var autoReconnectFromGeneration: Long? = null
    private var manualReconnectInFlight: Boolean = false
    private var sawExternalDisconnect: Boolean = false

    private var autoProbesUsedInCycle: Int = 0
    private var autoReconnectsUsedInCycle: Int = 0

    val snapshot: CoffeeDownlinkSnapshot
        get() = CoffeeDownlinkSnapshot(
            phase = phase,
            trigger = trigger,
            showReconnectedNotice = showReconnectedNotice,
            pendingSentinelProbe = pendingSentinelProbe,
            pendingEarlyStopProbe = pendingEarlyStopProbe,
            pendingReconnectAfterCleanup = pendingReconnectAfterCleanup,
            autoProbesUsedInCycle = autoProbesUsedInCycle,
            autoReconnectsUsedInCycle = autoReconnectsUsedInCycle,
        )

    fun reset() {
        phase = CoffeeDownlinkPhase.HEALTHY
        trigger = CoffeeDownlinkTrigger.NONE
        showReconnectedNotice = false
        userPerceivedFault = false
        trackedAddress = null
        activeStartGeneration = null
        activeStartSentAtMs = null
        sawExtractionSinceStart = false
        pendingSentinelProbe = false
        pendingSentinelGeneration = null
        pendingEarlyStopProbe = false
        pendingEarlyStopGeneration = null
        pendingReconnectAfterCleanup = false
        probeSilent = false
        probeGeneration = null
        autoReconnectSilent = false
        autoReconnectFromGeneration = null
        manualReconnectInFlight = false
        sawExternalDisconnect = false
        autoProbesUsedInCycle = 0
        autoReconnectsUsedInCycle = 0
    }

    fun onTargetDevice(address: String?) {
        if (address != null && trackedAddress != null && !address.equals(trackedAddress, ignoreCase = true)) {
            reset()
        }
        if (address != null) trackedAddress = address
    }

    /** Entry A: record unrecognizable/truncated coffee packet; probe waits until safe idle. */
    fun onMalformedCoffeeFrame(generation: Long, @Suppress("UNUSED_PARAMETER") atMs: Long) {
        if (phase != CoffeeDownlinkPhase.HEALTHY) return
        if (autoProbesUsedInCycle >= MAX_AUTO_PROBES_PER_CYCLE) return
        pendingSentinelProbe = true
        pendingSentinelGeneration = generation
    }

    /** Called once 0x02 start write is handed off / completed (strictly AFTER scale tare). */
    fun onStartCommandSent(generation: Long, sentAtMs: Long) {
        activeStartGeneration = generation
        activeStartSentAtMs = sentAtMs
        sawExtractionSinceStart = false
        showReconnectedNotice = false
        pendingReconnectAfterCleanup = false
        if (phase == CoffeeDownlinkPhase.START_UNRESPONSIVE) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
        }
    }

    /** Any live 0x80 extraction frame (app shot or physical manual lever). */
    fun onExtractionTelemetryObserved(generation: Long, @Suppress("UNUSED_PARAMETER") atMs: Long): List<CoffeeDownlinkAction> {
        val actions = mutableListOf<CoffeeDownlinkAction>()
        if (activeStartGeneration == generation && activeStartSentAtMs != null) {
            sawExtractionSinceStart = true
        }
        // Real extraction started during stop cleanup: never disconnect an active extraction.
        if (pendingReconnectAfterCleanup) {
            pendingReconnectAfterCleanup = false
        }
        if (phase == CoffeeDownlinkPhase.START_UNRESPONSIVE) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
        }
        // Safety rule 3: physical lever or active extraction during the 3s probe aborts immediately.
        if (phase == CoffeeDownlinkPhase.PROBING) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
            probeGeneration = null
            actions += CoffeeDownlinkAction.CancelReadOnlyProbe
        }
        return actions
    }

    /** Entry B: manual stop after >=3s with zero 0x80 arms Step 1 probe after stop settles. */
    fun onManualStopRequested(generation: Long, nowMs: Long) {
        val sentAt = activeStartSentAtMs
        val waitedEnough = sentAt != null && !sawExtractionSinceStart &&
            nowMs >= sentAt && nowMs - sentAt >= EARLY_MANUAL_STOP_PROBE_THRESHOLD_MS
        if (!pendingReconnectAfterCleanup && (waitedEnough || phase == CoffeeDownlinkPhase.START_UNRESPONSIVE)) {
            userPerceivedFault = true
            if (autoProbesUsedInCycle < MAX_AUTO_PROBES_PER_CYCLE) {
                pendingEarlyStopProbe = true
                pendingEarlyStopGeneration = generation
            }
        }
        activeStartSentAtMs = null
        activeStartGeneration = null
        if (phase == CoffeeDownlinkPhase.START_UNRESPONSIVE) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
        }
    }

    /** Entry C: user explicitly taps Reconnect in Dynamic Island, nav card, or dialog. */
    fun onManualReconnectRequested(
        shotState: ExtractionState,
        isManualLeverActive: Boolean,
    ): List<CoffeeDownlinkAction> {
        if (isManualLeverActive) return emptyList()
        val actions = mutableListOf<CoffeeDownlinkAction>()
        if (phase == CoffeeDownlinkPhase.PROBING) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
            probeGeneration = null
            actions += CoffeeDownlinkAction.CancelReadOnlyProbe
        }
        // Safety rule 2: manual reconnect resets the automatic self-recovery budget.
        autoProbesUsedInCycle = 0
        autoReconnectsUsedInCycle = 0
        pendingSentinelProbe = false
        pendingSentinelGeneration = null
        pendingEarlyStopProbe = false
        pendingEarlyStopGeneration = null
        showReconnectedNotice = false

        val unsettledAppShot = shotState in setOf(
            ExtractionState.STARTING,
            ExtractionState.RUNNING,
            ExtractionState.STOP_REQUESTED,
        )
        if (unsettledAppShot) {
            pendingReconnectAfterCleanup = true
            userPerceivedFault = true
            trigger = CoffeeDownlinkTrigger.MANUAL_RECONNECT
            if (phase == CoffeeDownlinkPhase.START_UNRESPONSIVE) {
                phase = CoffeeDownlinkPhase.HEALTHY
            }
            activeStartSentAtMs = null
            activeStartGeneration = null
            actions += CoffeeDownlinkAction.BeginStopCleanupThenManualReconnect
        } else {
            manualReconnectInFlight = true
            userPerceivedFault = userPerceivedFault ||
                phase == CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE ||
                phase == CoffeeDownlinkPhase.START_UNRESPONSIVE
            trigger = CoffeeDownlinkTrigger.MANUAL_RECONNECT
            actions += CoffeeDownlinkAction.ExecuteManualReconnectNow
        }
        return actions
    }

    /** Called when an app shot settles to IDLE, ENDED_OBSERVED, or OUTCOME_UNKNOWN. */
    fun onShotSettled(
        generation: Long,
        nowMs: Long,
        coffeeState: DeviceState,
        isMachineAwakeIdle: Boolean,
        isManualLeverActive: Boolean,
        canProbeNow: Boolean,
    ): List<CoffeeDownlinkAction> {
        activeStartSentAtMs = null
        activeStartGeneration = null
        sawExtractionSinceStart = false
        if (phase == CoffeeDownlinkPhase.START_UNRESPONSIVE) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
        }
        if (pendingReconnectAfterCleanup) {
            pendingReconnectAfterCleanup = false
            if (!isManualLeverActive) {
                manualReconnectInFlight = true
                trigger = CoffeeDownlinkTrigger.MANUAL_RECONNECT
                return listOf(CoffeeDownlinkAction.ExecuteManualReconnectNow)
            }
            return emptyList()
        }
        return maybeStartPendingProbe(
            generation = generation,
            coffeeState = coffeeState,
            isMachineAwakeIdle = isMachineAwakeIdle,
            isManualLeverActive = isManualLeverActive,
            canProbeNow = canProbeNow,
        )
    }

    fun tick(
        nowMs: Long,
        coffeeState: DeviceState,
        generation: Long,
        shotState: ExtractionState,
        isMachineAwakeIdle: Boolean,
        isManualLeverActive: Boolean,
        canProbeNow: Boolean,
    ): List<CoffeeDownlinkAction> {
        val sentAt = activeStartSentAtMs
        if (sentAt != null && !sawExtractionSinceStart &&
            activeStartGeneration == generation &&
            shotState == ExtractionState.RUNNING &&
            coffeeState == DeviceState.READY &&
            phase == CoffeeDownlinkPhase.HEALTHY &&
            nowMs >= sentAt &&
            nowMs - sentAt >= START_UNRESPONSIVE_THRESHOLD_MS
        ) {
            phase = CoffeeDownlinkPhase.START_UNRESPONSIVE
            trigger = CoffeeDownlinkTrigger.START_UNRESPONSIVE
            userPerceivedFault = true
        }

        val appShotUnsettled = shotState in setOf(
            ExtractionState.STARTING,
            ExtractionState.RUNNING,
            ExtractionState.STOP_REQUESTED,
        )
        if (!appShotUnsettled && !isManualLeverActive) {
            if (pendingReconnectAfterCleanup) {
                pendingReconnectAfterCleanup = false
                manualReconnectInFlight = true
                trigger = CoffeeDownlinkTrigger.MANUAL_RECONNECT
                return listOf(CoffeeDownlinkAction.ExecuteManualReconnectNow)
            }
            return maybeStartPendingProbe(
                generation = generation,
                coffeeState = coffeeState,
                isMachineAwakeIdle = isMachineAwakeIdle,
                isManualLeverActive = isManualLeverActive,
                canProbeNow = canProbeNow,
            )
        }
        return emptyList()
    }

    private fun maybeStartPendingProbe(
        generation: Long,
        coffeeState: DeviceState,
        isMachineAwakeIdle: Boolean,
        isManualLeverActive: Boolean,
        canProbeNow: Boolean,
    ): List<CoffeeDownlinkAction> {
        if (phase != CoffeeDownlinkPhase.HEALTHY ||
            coffeeState != DeviceState.READY ||
            !isMachineAwakeIdle ||
            isManualLeverActive ||
            !canProbeNow
        ) {
            return emptyList()
        }
        val earlyMatches = pendingEarlyStopProbe && pendingEarlyStopGeneration == generation
        val sentinelMatches = pendingSentinelProbe && pendingSentinelGeneration == generation
        if (!earlyMatches && !sentinelMatches) return emptyList()

        if (autoProbesUsedInCycle >= MAX_AUTO_PROBES_PER_CYCLE) {
            pendingEarlyStopProbe = false
            pendingEarlyStopGeneration = null
            pendingSentinelProbe = false
            pendingSentinelGeneration = null
            return emptyList()
        }

        val chosenTrigger = if (earlyMatches) {
            pendingEarlyStopProbe = false
            pendingEarlyStopGeneration = null
            pendingSentinelProbe = false
            pendingSentinelGeneration = null
            CoffeeDownlinkTrigger.EARLY_MANUAL_STOP
        } else {
            pendingSentinelProbe = false
            pendingSentinelGeneration = null
            CoffeeDownlinkTrigger.TRUNCATED_PACKET_SENTINEL
        }

        autoProbesUsedInCycle++
        phase = CoffeeDownlinkPhase.PROBING
        trigger = chosenTrigger
        probeGeneration = generation
        probeSilent = chosenTrigger == CoffeeDownlinkTrigger.TRUNCATED_PACKET_SENTINEL && !userPerceivedFault
        return listOf(CoffeeDownlinkAction.StartReadOnlyProbe)
    }

    fun onProbeResult(generation: Long, outcome: CoffeeDownlinkProbeOutcome): List<CoffeeDownlinkAction> {
        if (phase != CoffeeDownlinkPhase.PROBING || probeGeneration != generation) return emptyList()
        probeGeneration = null
        return when (outcome) {
            CoffeeDownlinkProbeOutcome.REPLIED_OK -> {
                phase = CoffeeDownlinkPhase.HEALTHY
                trigger = CoffeeDownlinkTrigger.NONE
                emptyList()
            }
            CoffeeDownlinkProbeOutcome.ABORTED_ACTIVE,
            CoffeeDownlinkProbeOutcome.CANCELLED_OR_OTHER -> {
                phase = CoffeeDownlinkPhase.HEALTHY
                trigger = CoffeeDownlinkTrigger.NONE
                emptyList()
            }
            CoffeeDownlinkProbeOutcome.TIMED_OUT -> {
                if (autoReconnectsUsedInCycle < MAX_AUTO_RECONNECTS_PER_CYCLE) {
                    autoReconnectsUsedInCycle++
                    phase = CoffeeDownlinkPhase.AUTO_RECONNECTING
                    autoReconnectFromGeneration = generation
                    autoReconnectSilent = probeSilent && !userPerceivedFault
                    listOf(CoffeeDownlinkAction.ExecuteBoundedAutoReconnect)
                } else {
                    phase = CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
                    userPerceivedFault = true
                    showReconnectedNotice = false
                    emptyList()
                }
            }
        }
    }

    fun onAutoReconnectStartRejected() {
        if (phase != CoffeeDownlinkPhase.AUTO_RECONNECTING) return
        phase = CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
        userPerceivedFault = true
        showReconnectedNotice = false
        autoReconnectFromGeneration = null
    }

    fun onManualReconnectStartRejected() {
        if (!manualReconnectInFlight) return
        manualReconnectInFlight = false
        if (userPerceivedFault) {
            phase = CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
            showReconnectedNotice = false
        }
    }

    fun onCoffeeConnectedReady(
        generation: Long,
        freshSettingsHandshake: Boolean,
        uplinkOnlyDegraded: Boolean,
    ) {
        activeStartSentAtMs = null
        activeStartGeneration = null
        sawExtractionSinceStart = false
        pendingSentinelProbe = false
        pendingSentinelGeneration = null
        pendingEarlyStopProbe = false
        pendingEarlyStopGeneration = null
        pendingReconnectAfterCleanup = false

        if (uplinkOnlyDegraded) {
            manualReconnectInFlight = false
            autoReconnectFromGeneration = null
            phase = CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
            userPerceivedFault = true
            showReconnectedNotice = false
            return
        }

        if (!freshSettingsHandshake) return

        val wasAutoReconnect = phase == CoffeeDownlinkPhase.AUTO_RECONNECTING
        val wasSilentAutoReconnect = wasAutoReconnect && autoReconnectSilent && !userPerceivedFault
        val wasUserPerceivedRecovery = !wasSilentAutoReconnect && (
            userPerceivedFault ||
                manualReconnectInFlight ||
                phase in setOf(
                    CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE,
                    CoffeeDownlinkPhase.START_UNRESPONSIVE,
                    CoffeeDownlinkPhase.AUTO_RECONNECTING,
                )
            )

        // Reset automatic self-recovery budget on manual reconnect or reboot/external reconnect handshake.
        if (manualReconnectInFlight || sawExternalDisconnect || !wasAutoReconnect) {
            autoProbesUsedInCycle = 0
            autoReconnectsUsedInCycle = 0
        }

        phase = CoffeeDownlinkPhase.HEALTHY
        trigger = CoffeeDownlinkTrigger.NONE
        manualReconnectInFlight = false
        autoReconnectFromGeneration = null
        probeGeneration = null
        sawExternalDisconnect = false
        userPerceivedFault = false
        showReconnectedNotice = wasUserPerceivedRecovery
    }

    fun onCoffeeDisconnectedOrFailed(generation: Long, isExpectedReconnectTransition: Boolean) {
        activeStartSentAtMs = null
        activeStartGeneration = null
        sawExtractionSinceStart = false
        pendingSentinelProbe = false
        pendingSentinelGeneration = null
        pendingEarlyStopProbe = false
        pendingEarlyStopGeneration = null

        if (isExpectedReconnectTransition) return

        if (phase == CoffeeDownlinkPhase.AUTO_RECONNECTING) {
            val fromGen = autoReconnectFromGeneration
            if (fromGen == null || generation > fromGen) {
                phase = CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
                userPerceivedFault = true
                showReconnectedNotice = false
                autoReconnectFromGeneration = null
            }
            return
        }

        if (manualReconnectInFlight) {
            manualReconnectInFlight = false
            phase = CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE
            userPerceivedFault = true
            showReconnectedNotice = false
            return
        }

        sawExternalDisconnect = true
        if (phase == CoffeeDownlinkPhase.CONTROL_UNRESPONSIVE) {
            // Machine was likely powered off during fault; remain faulted until reboot handshake succeeds.
            showReconnectedNotice = false
            return
        }

        if (phase in setOf(CoffeeDownlinkPhase.PROBING, CoffeeDownlinkPhase.START_UNRESPONSIVE)) {
            phase = CoffeeDownlinkPhase.HEALTHY
            trigger = CoffeeDownlinkTrigger.NONE
            probeGeneration = null
        }
    }

    fun dismissReconnectedNotice() {
        showReconnectedNotice = false
    }
}
