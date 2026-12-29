package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.session.BrewPreparation
import io.openhoyi.session.CupResetTracker
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.MachineRecoveryWarningPolicy
import io.openhoyi.session.MachineWriteAutoClearPolicy
import io.openhoyi.session.MachineWriteRecoveryState
import io.openhoyi.session.MachineWriteRegistration
import io.openhoyi.session.MachineWriteResult
import io.openhoyi.session.OperationResult
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.ShotRecoveryState
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.SleepScheduleWriteTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionUnknownWriteRegressionTest {
    private fun memoryMachineStorage() = object : MachineWriteRecoveryState.Storage {
        private var record = MachineWriteRecoveryState.Record(null, null)
        override fun read(): MachineWriteRecoveryState.Record = record
        override fun write(record: MachineWriteRecoveryState.Record): Boolean {
            this.record = record
            return true
        }
    }

    private fun memoryShotStorage(initial: ShotRecoveryState.Record) = object : ShotRecoveryState.Storage {
        var record = initial
        override fun read(): ShotRecoveryState.Record = record
        override fun write(record: ShotRecoveryState.Record): Boolean {
            this.record = record
            return true
        }
    }

    @Test
    fun passiveShotClearResetsStaleManualSafetySoSubsequentExtractionsShowZeroUnknownWrite() {
        val address = "AA:BB:CC:DD:EE:01"
        val shotStorage = memoryShotStorage(ShotRecoveryState.Record(pending = true, address = address))
        val shotRecovery = ShotRecoveryState(shotStorage)
        var manualSafetyResource: Int? = R.string.machine_recovery_shot_restart

        // A later committed passive cup on the same machine clears shotRecovery cleanly.
        assertTrue(shotRecovery.mayClearAfterPassiveShot(preExisting = true, candidate = address))
        val owner = requireNotNull(shotRecovery.captureOwnership())
        val cleared = shotRecovery.clear(owner)
        assertTrue(cleared)
        assertFalse(shotRecovery.pending)

        manualSafetyResource = PassiveRecoveryResolution.nextManualSafetyResource(
            currentResource = manualSafetyResource,
            cleared = cleared,
            shotRecoveryStillPending = shotRecovery.pending,
            clearFailedResource = R.string.service_event_shot_clear_failed,
        )
        assertNull(manualSafetyResource)

        // Subsequent App extraction (e.g. multi-stage pour-over) must emit ZERO UnknownWrite capsules.
        val islandItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = true,
                observeOnly = false,
                running = true,
                alarmBits = 0,
                primaryAlarmShortLabel = null,
                alarmDetail = null,
                preheatRecoveryUnknown = false,
                genericWriteUnknown = manualSafetyResource != null,
                unknownDetail = null,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
            ),
        )
        assertTrue(islandItems.isEmpty())

        // If clearing failed, clearFailedResource MUST be preserved.
        assertEquals(
            R.string.service_event_shot_clear_failed,
            PassiveRecoveryResolution.nextManualSafetyResource(
                currentResource = null,
                cleared = false,
                shotRecoveryStillPending = true,
                clearFailedResource = R.string.service_event_shot_clear_failed,
            ),
        )
    }

    @Test
    fun multiStagePourOverWithStudioPreheatAndBloomEmitsZeroUnknownWriteAcrossAllPhases() {
        val address = "AA:BB:CC:DD:EE:01"
        val recovery = MachineWriteRecoveryState(memoryMachineStorage())
        val brewPreparation = BrewPreparation()

        // 1. Studio preheat reaches READY before starting the multi-stage pour-over.
        val reg = MachineWriteRegistration.begin(
            recovery,
            address,
            MachineWriteRegistration.Request.BrewWait(brewPreparation, "seq-pourover", 93),
        ) as MachineWriteRegistration.Result.Registered
        assertEquals(
            MachineWriteResult.Outcome.WAITING,
            MachineWriteResult.apply(
                reg.token,
                OperationResult.Success(),
                MachineWriteResult.Request.BrewWait(brewPreparation, 1L),
            ),
        )
        assertTrue(brewPreparation.observe(2L, 9300))
        assertEquals(BrewPreparation.State.READY, brewPreparation.state)

        // 2. Start multi-stage pour-over: consumes brewPreparation while keeping durable BREW_WAIT until sequence ends.
        brewPreparation.consumed()
        val brewWaitShotStarted = true
        val doc = CurveSequenceDocument(
            id = "seq-pourover",
            name = "V60 3-Stage Pour-Over",
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceDocument.AutoPourConfig(
                pours = 3,
                waterPerPourMl = 90,
                firstPourMl = 45,
                flowTenthsMlPerSecond = 45,
                cycleEverySeconds = 30,
                firstCycleSeconds = 30,
                startTemperatureC = 93,
            ),
        )
        val seq = SequenceExecutionController(
            document = doc,
            runs = doc.buildRuns(),
            shotId = "shot-1",
            scaleMode = false,
            totalTargetHundredthsGram = 0,
            startedAtMs = 1_000L,
        )

        fun assertNoUnknownWriteDuringActiveSequence() {
            val shotState = seq.effectiveExtractionState
            assertTrue(ShotGate.active(shotState))
            val consumed = brewWaitShotStarted &&
                recovery.kind == MachineWriteRecoveryState.Kind.BREW_WAIT &&
                ShotGate.active(shotState) &&
                shotState != ExtractionState.OUTCOME_UNKNOWN
            assertTrue(consumed)
            assertNull(MachineRecoveryWarningPolicy.warningKind(recovery.kind, brewPreparation.state, consumed))
            assertNull(MachineRecoveryText.resource(recovery.kind, brewPreparation.state, consumed))
            val items = ExtractionIslandQueue.build(
                ExtractionIslandQueue.Facts(
                    extracting = true,
                    observeOnly = false,
                    running = true,
                    alarmBits = 0,
                    primaryAlarmShortLabel = null,
                    alarmDetail = null,
                    preheatRecoveryUnknown = false,
                    genericWriteUnknown = false,
                    unknownDetail = null,
                    unconfirmedDoseBeanName = null,
                    unconfirmedDoseAmountMg = null,
                    studio = true,
                    targetTempC = 93,
                    correctedTempHundredthsC = 9300,
                ),
            )
            assertTrue(items.isEmpty())
        }

        // Pour #1 (POURING) -> Bloom / Rest (RESTING) + inter-pour 0x11 retry -> Pour #2 (POURING).
        assertEquals(SequenceExecutionController.Phase.POURING, seq.phase)
        assertNoUnknownWriteDuringActiveSequence()

        seq.onUnderlyingState(ExtractionState.ENDED_OBSERVED, nowMs = 10_000L)
        assertEquals(SequenceExecutionController.Phase.RESTING, seq.phase)
        assertNoUnknownWriteDuringActiveSequence()

        // Inter-pour 0x11 transient failure then success during RESTING must never arm BREW_WAIT warning.
        assertTrue(seq.markInterPourPreheatRequesting(runIndex = 1, targetC = 94, nowMs = 11_000L))
        seq.markInterPourPreheatResult(runIndex = 1, targetC = 94, succeeded = false, unknown = false, nowMs = 11_500L)
        assertEquals(SequenceExecutionController.Phase.RESTING, seq.phase)
        assertNoUnknownWriteDuringActiveSequence()

        assertTrue(seq.markInterPourPreheatRequesting(runIndex = 1, targetC = 94, nowMs = 15_000L))
        seq.markInterPourPreheatResult(runIndex = 1, targetC = 94, succeeded = true, unknown = false, nowMs = 15_200L)
        assertNoUnknownWriteDuringActiveSequence()

        seq.markNextRunDispatched(runIndex = 1, nowMs = 31_000L)
        assertEquals(SequenceExecutionController.Phase.POURING, seq.phase)
        assertNoUnknownWriteDuringActiveSequence()
    }

    @Test
    fun postRestartResidualBrewWaitRetainsOnPreheatWaitAndAutoClearsOnActiveBloomFrame() {
        val address = "AA:BB:CC:DD:EE:01"
        val storage = object : MachineWriteRecoveryState.Storage {
            var record = MachineWriteRecoveryState.Record(MachineWriteRecoveryState.Kind.BREW_WAIT, address)
            override fun read(): MachineWriteRecoveryState.Record = record
            override fun write(record: MachineWriteRecoveryState.Record): Boolean {
                this.record = record
                return true
            }
        }
        val recovery = MachineWriteRecoveryState(storage)
        val brewPreparation = BrewPreparation() // IDLE after process restart

        // 1. Machine still in 0x11 preheat wait (0x80 statusBits=0x20: valveOpen=false, brewWait=true) -> retain BREW_WAIT.
        val preheatWaitTelemetry = ExtractionTelemetry(
            slotOrPhase = 0,
            elapsedSeconds = 0,
            pressureTenthsBar = 0,
            totalWaterTenthsMl = 0,
            brewTemperatureHundredthsC = 9100,
            flowTenthsMlPerSecond = 0,
            statusBits = 0x20,
            manualStageRaw = 0,
            raw = ByteFrame(byteArrayOf(0x80.toByte())),
        )
        val preheatFrame = requireNotNull(
            MachineWriteAutoClearPolicy.classifyExtractionFrame(
                preheatWaitTelemetry.valveOpen,
                preheatWaitTelemetry.brewWait,
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.NONE,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                MachineWriteAutoClearPolicy.AutoClearFacts(
                    recoveryKind = recovery.kind,
                    recoveryMatchesConnectedDevice = recovery.matchesDevice(address),
                    connectedReady = true,
                    connectedAddressPresent = true,
                    downlinkControlUnresponsive = false,
                    opaqueV2RecoveryFence = false,
                    splitOwned = false,
                    frame = preheatFrame,
                    frameFresh = true,
                    brewState = brewPreparation.state,
                    brewWaitConsumedByActiveShot = false,
                    settingsState = SettingsWriteTracker.State.IDLE,
                    cupResetState = CupResetTracker.State.IDLE,
                    scheduleState = SleepScheduleWriteTracker.State.IDLE,
                    sleepNowState = SleepNowTracker.State.IDLE,
                    idleSerialAfterBoundary = false,
                    sleepSerialAfterBoundary = false,
                    settingsFreshAfterBoundary = false,
                    cupPairMatchedAfterBoundary = false,
                    schedulePairFreshAfterBoundary = false,
                    hasFreshAwakeOrAsleepIdle = false,
                ),
            ),
        )
        assertTrue(recovery.pending)

        // 2. Machine enters active bloom pause (0x80 statusBits=0x60: valveOpen=true, brewWait=true) -> auto-clears!
        val bloomTelemetry = preheatWaitTelemetry.copy(
            slotOrPhase = 8,
            elapsedSeconds = 5,
            totalWaterTenthsMl = 120,
            brewTemperatureHundredthsC = 9410,
            statusBits = 0x60,
        )
        val bloomFrame = requireNotNull(
            MachineWriteAutoClearPolicy.classifyExtractionFrame(
                bloomTelemetry.valveOpen,
                bloomTelemetry.brewWait,
            ),
        )
        assertEquals(
            MachineWriteAutoClearPolicy.Target.BREW_WAIT_RECORD,
            MachineWriteAutoClearPolicy.evaluateAutoClear(
                MachineWriteAutoClearPolicy.AutoClearFacts(
                    recoveryKind = recovery.kind,
                    recoveryMatchesConnectedDevice = recovery.matchesDevice(address),
                    connectedReady = true,
                    connectedAddressPresent = true,
                    downlinkControlUnresponsive = false,
                    opaqueV2RecoveryFence = false,
                    splitOwned = false,
                    frame = bloomFrame,
                    frameFresh = true,
                    brewState = brewPreparation.state,
                    brewWaitConsumedByActiveShot = false,
                    settingsState = SettingsWriteTracker.State.IDLE,
                    cupResetState = CupResetTracker.State.IDLE,
                    scheduleState = SleepScheduleWriteTracker.State.IDLE,
                    sleepNowState = SleepNowTracker.State.IDLE,
                    idleSerialAfterBoundary = false,
                    sleepSerialAfterBoundary = false,
                    settingsFreshAfterBoundary = false,
                    cupPairMatchedAfterBoundary = false,
                    schedulePairFreshAfterBoundary = false,
                    hasFreshAwakeOrAsleepIdle = false,
                ),
            ),
        )
        assertTrue(recovery.clear())
        assertFalse(recovery.pending)
        assertNull(MachineRecoveryText.resource(recovery.kind, brewPreparation.state, consumedByActiveShot = false))
    }

    @Test
    fun quietNonSafetyKindsStaySilentAcrossAllSurfacesWhileSafetyAlertsRemainStrictlyVisible() {
        val quietKinds = listOf(
            MachineWriteRecoveryState.Kind.SETTING,
            MachineWriteRecoveryState.Kind.CUP_RESET,
            MachineWriteRecoveryState.Kind.SLEEP_SCHEDULE,
            MachineWriteRecoveryState.Kind.SLEEP_NOW,
        )
        for (kind in quietKinds) {
            assertTrue(MachineRecoveryWarningPolicy.isQuietNonSafety(kind))
            assertNull(MachineRecoveryWarningPolicy.warningKind(kind, BrewPreparation.State.IDLE))
            assertNull(MachineRecoveryText.resource(kind, BrewPreparation.State.IDLE))
            assertNull(MachineRecoveryGuide.visibleKindForWrite(kind, BrewPreparation.State.IDLE))
            assertFalse(
                HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                    splitRecovery = false,
                    hasManualSafetyMessage = false,
                    machineWriteRecoveryKind = kind,
                    brewPreparationState = BrewPreparation.State.IDLE,
                    brewWaitConsumedByActiveShot = false,
                    machineWriteAcknowledgementAvailable = true,
                    localWriteProgress = false,
                ),
            )
            val warning = MachineRecoveryText.resource(kind, BrewPreparation.State.IDLE)
            assertNull(SafetyNotificationPresentation.from(null, null, warning).warningResource)
        }

        // All 5 true safety/fault classes remain strictly visible:
        // 1. Critical hardware alarm (C11)
        val alarmItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = false,
                observeOnly = false,
                running = true,
                alarmBits = 1 shl 10,
                primaryAlarmShortLabel = "C11",
                alarmDetail = "C11",
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = null,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
            ),
        )
        assertTrue(alarmItems.single() is ExtractionIslandQueue.Item.CriticalAlarm)

        // 2. SHOT / SPLIT recovery
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = true,
                machineWriteRecoveryKind = null,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = false,
                localWriteProgress = false,
            ),
        )
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = true,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = null,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = false,
                localWriteProgress = false,
            ),
        )
        assertEquals(
            R.string.service_v2_split_pending,
            SafetyNotificationPresentation.machineAttention(
                R.string.service_v2_split_pending,
                writeProgress = false,
                splitRecovery = true,
            ),
        )

        // 3. True disconnected BREW_WAIT (unconsumed)
        assertEquals(
            R.string.machine_recovery_brew_wait,
            MachineRecoveryText.resource(
                MachineWriteRecoveryState.Kind.BREW_WAIT,
                BrewPreparation.State.UNKNOWN,
                consumedByActiveShot = false,
            ),
        )
        assertEquals(
            MachineRecoveryGuide.Kind.BREW_WAIT,
            MachineRecoveryGuide.visibleKindForWrite(
                MachineWriteRecoveryState.Kind.BREW_WAIT,
                BrewPreparation.State.IDLE,
                consumedByActiveShot = false,
            ),
        )
        assertTrue(
            HomeRecoveryNoticePolicy.shouldShowAcknowledgeButton(
                splitRecovery = false,
                hasManualSafetyMessage = false,
                machineWriteRecoveryKind = MachineWriteRecoveryState.Kind.BREW_WAIT,
                brewPreparationState = BrewPreparation.State.IDLE,
                brewWaitConsumedByActiveShot = false,
                machineWriteAcknowledgementAvailable = true,
                localWriteProgress = false,
            ),
        )

        // 4. Downlink control unresponsive (PR #363)
        val downlinkItems = ExtractionIslandQueue.build(
            ExtractionIslandQueue.Facts(
                extracting = false,
                observeOnly = false,
                running = true,
                alarmBits = 0,
                primaryAlarmShortLabel = null,
                alarmDetail = null,
                preheatRecoveryUnknown = false,
                genericWriteUnknown = false,
                unknownDetail = null,
                unconfirmedDoseBeanName = null,
                unconfirmedDoseAmountMg = null,
                studio = true,
                targetTempC = 93,
                correctedTempHundredthsC = 9300,
                controlUnresponsive = true,
            ),
        )
        assertEquals(listOf(ExtractionIslandQueue.Item.ControlUnresponsive), downlinkItems)

        // 5. Corrupt durable record Kind.UNKNOWN / V2 fail-closed fence
        assertEquals(
            R.string.machine_recovery_unknown,
            MachineRecoveryText.resource(MachineWriteRecoveryState.Kind.UNKNOWN, BrewPreparation.State.IDLE),
        )
        assertEquals(
            MachineRecoveryGuide.Kind.UNKNOWN,
            MachineRecoveryGuide.visibleKindForWrite(MachineWriteRecoveryState.Kind.UNKNOWN),
        )
        assertEquals(
            R.string.machine_recovery_unknown,
            SafetyNotificationPresentation.machineAttention(
                R.string.machine_recovery_unknown,
                writeProgress = false,
                splitRecovery = false,
            ),
        )
        assertEquals(
            R.string.service_v2_split_recovery_blocked,
            SafetyNotificationPresentation.machineAttention(
                R.string.service_v2_split_recovery_blocked,
                writeProgress = false,
                splitRecovery = false,
            ),
        )
    }
}
