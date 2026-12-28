package io.openhoyi.mobile

import io.openhoyi.protocol.*
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import org.junit.Assert.*
import org.junit.Test

class ExtractionScaleReadoutTest {
    private val origin = ExtractionScaleReadout.ScaleOrigin(1, 0)
    private val ready = DeviceState.READY
    private fun sample(weight: Int = 1234, at: Long = 1000) = ScaleObservation(weight, at,
        ScaleCapabilities(), ScaleEvidence.LIVE_READ_ONLY, raw = ByteFrame(byteArrayOf()))
    @Test fun rawSignedOneDecimalReadOnlyDoesNotRequireTareOrControl() {
        val sample = sample(-1250)
        assertFalse(sample.eligibleForTargetWeight)
        assertEquals("-12.5", ExtractionScaleReadout.live(sample, ready, 1000).number)
        assertEquals("12.3", ExtractionScaleReadout.live(sample(1234), ready, 1000).number)
    }
    @Test fun missingStaleDisconnectedAndNonWeightNeverBecomeZero() {
        assertEquals(ExtractionScaleReadout.Reason.NO_SCALE, ExtractionScaleReadout.live(null, ready, 1000).reason)
        assertEquals(ExtractionScaleReadout.Reason.STALE, ExtractionScaleReadout.live(sample(), ready, 2501).reason)
        assertEquals(ExtractionScaleReadout.Reason.DISCONNECTED, ExtractionScaleReadout.live(sample(), DeviceState.DISCONNECTED, 1000).reason)
        assertEquals("—", ExtractionScaleReadout.live(sample().copy(capabilities=ScaleCapabilities(weight=false)), ready, 1000).number)
    }
    @Test fun firstObservedEndFreezesEvenAfterCupRemovalAndReconnection() {
        val p = ExtractionScaleReadout(); p.begin("a", 3600); p.brewing()
        p.observedIdle(sample(3520), ready, 1000, origin)
        p.observedIdle(sample(-20000, 1100), ready, 1100, origin)
        p.finish(true)
        val end = p.value(sample(-20000, 2000), ready, 2000)
        assertEquals(3520, end.hundredthsGram); assertTrue(end.ended)
        assertEquals(3600, end.targetHundredthsGram)
    }
    @Test fun missingEndCannotBeBackfilledByFreshPostEndSample() {
        val p=ExtractionScaleReadout();p.begin("a", null);p.brewing()
        p.observedIdle(sample(), ready, 2501, origin);p.finish(true)
        assertEquals(ExtractionScaleReadout.Reason.END_UNAVAILABLE,p.value(sample(5000,3000),ready,3000).reason)
    }
    @Test fun nextCupResetsFrozenAndTargetAndFreshReconnectCanDisplay() {
        val p=ExtractionScaleReadout();p.begin("a", 3600);p.finish(true)
        p.begin("b", null)
        val v=p.value(sample(-100),ready,1000)
        assertEquals(-100,v.hundredthsGram);assertNull(v.targetHundredthsGram);assertFalse(v.ended)
    }
    @Test fun unknownAndNoBrewingEndNeverClaimNormalReading() {
        val p=ExtractionScaleReadout();p.begin("a", 3600)
        assertEquals(ExtractionScaleReadout.Reason.UNKNOWN,p.value(sample(),ready,1000,true).reason)
        p.observedIdle(sample(),ready,1000, origin);p.finish(true)
        assertNull(p.value(sample(),ready,1000).hundredthsGram)
        p.begin("b", 0);p.finish(false)
        assertEquals(ExtractionScaleReadout.Reason.UNKNOWN,p.value(sample(),ready,1000).reason)
    }
    @Test fun transientIdleIsDiscardedWhenBrewingResumes() {
        val p = ExtractionScaleReadout(); p.begin("a", 3600); p.brewing()
        p.observedIdle(sample(1000), ready, 1000, origin)
        p.brewing()
        p.observedIdle(sample(3500, 2000), ready, 2000, origin)
        p.finish(true)
        assertEquals(3500, p.value(sample(), ready, 3000).hundredthsGram)
    }

    @Test fun ordinaryMockPublishesStoppedSampleBeforeWatchFinishes() {
        val runtime = MockDeviceRuntime { "" }
        val p = ExtractionScaleReadout(); p.begin("mock", 3600)
        runtime.start(1000)
        val running = runtime.sample(2000)
        assertTrue(running.coffee is ExtractionTelemetry)
        p.brewing()
        runtime.stop()
        val stopped = runtime.sample(2000)
        assertTrue(stopped.coffee is IdleTelemetry)
        p.observedIdle(stopped.scaleObservation, stopped.scaleState, 2000, origin)
        p.finish(true)
        assertEquals(70, p.value(null, ready, 9000).hundredthsGram)
    }

    private val hub=Any()
    private val controller=Any()
    private fun owner(serial:Long=1,epoch:Long=1,address:String="AA:BB:CC:DD:EE:FF") =
        ExtractionScaleReadout.Owner(hub,controller,serial,epoch,address)
    private fun proof(serial:Long=1,baseline:Int=40,at:Long=1000) = ExtractionScaleReadout.Proof(serial,baseline,at)
    private fun netProjection():ExtractionScaleReadout = ExtractionScaleReadout().apply {
        begin("app",3600,owner());observeProof(owner(),proof(),ExtractionState.RUNNING)
    }
    @Test fun confirmedNetSubtractsBaselineNotControlCompensationAndPreservesNegative() {
        val p=netProjection()
        assertEquals(1194,p.value(sample(1234),ready,1000).hundredthsGram)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE,p.value(sample(),ready,1000).source)
        assertEquals(-140,p.value(sample(-100),ready,1000).hundredthsGram)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(1234,999),ready,1000).source)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(),ready,2501).source)
        assertNull(p.value(sample(),ready,2501).hundredthsGram)
    }
    @Test fun rawWithoutThisShotProofIncludingFlowOnlyPassiveAndMockGlobalTare() {
        for(bound in listOf(null,owner())) {
            val p=ExtractionScaleReadout();p.begin("raw",null,bound)
            p.observeProof(owner(),null,ExtractionState.RUNNING)
            assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(),ready,1000).source)
        }
        val flow=ExtractionScaleReadout();flow.begin("flow-only",null,owner())
        flow.observeProof(owner(),proof(),ExtractionState.RUNNING)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,flow.value(sample(),ready,1000).source)
        val p=ExtractionScaleReadout();p.begin("passive",null)
        // Even a leftover controller proof/global tare cannot authorize a passive or Mock begin.
        p.observeProof(owner(),proof(),ExtractionState.RUNNING)
        assertEquals(1234,p.value(sample(),ready,1000).hundredthsGram)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(),ready,1000).source)
    }
    @Test fun startMustSucceedAndAllOwnershipFieldsMustMatch() {
        val p=ExtractionScaleReadout();p.begin("a",3600,owner())
        p.observeProof(owner(),proof(),ExtractionState.STARTING)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(),ready,1000).source)
        p.observeProof(owner(),proof(),ExtractionState.RUNNING)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE,p.value(sample(),ready,1000).source)
        for(other in listOf(owner(serial=2),owner(epoch=2),owner(address="11:22:33:44:55:66"),
            owner().copy(hub=Any()),owner().copy(controller=Any()))) {
            val q=netProjection();q.observeProof(other,proof(),ExtractionState.RUNNING)
            q.observeProof(owner(),proof(),ExtractionState.RUNNING)
            assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,q.value(sample(),ready,1000).source)
        }
    }
    @Test fun disconnectReconnectAndManualTareEpochPermanentlyRevokeOnlyThisCup() {
        val p=netProjection();p.observeProof(null,null,ExtractionState.STOP_REQUESTED)
        p.observeProof(owner(),proof(),ExtractionState.RUNNING)
        assertEquals(1234,p.value(sample(),ready,1000).hundredthsGram)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(),ready,1000).source)
        p.begin("next",3600,owner(serial=2,epoch=2))
        p.observeProof(owner(serial=2,epoch=2),proof(serial=2),ExtractionState.RUNNING)
        assertEquals(1194,p.value(sample(),ready,1000).hundredthsGram)
    }
    @Test fun endpointFreezesItsValueAndNameEvenIfOwnershipLaterChanges() {
        val p=netProjection();p.brewing();p.observedIdle(sample(3540),ready,1000, origin)
        p.observeProof(owner(epoch=2),null,ExtractionState.ENDED_OBSERVED)
        p.finish(true)
        val end=p.value(sample(-20000,3000),ready,3000)
        assertEquals(3500,end.hundredthsGram);assertEquals(ExtractionScaleReadout.Source.BEVERAGE,end.source)
        p.observeProof(null,null,ExtractionState.IDLE)
        assertEquals(end,p.value(null,DeviceState.DISCONNECTED,9000))
        p.begin("next-passive",null)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,p.value(sample(),ready,1000).source)
    }
    @Test fun unknownFinishNeverReusesNetEndpoint() {
        val p=netProjection();p.brewing();p.observedIdle(sample(3540),ready,1000, origin);p.finish(false)
        val end=p.value(sample(),ready,1000)
        assertNull(end.hundredthsGram);assertEquals(ExtractionScaleReadout.Reason.UNKNOWN,end.reason)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE,end.source)
    }

    private fun completionBrewing() = ExtractionTelemetry(1, 15, 65, 150, 9300, 25, 64, 0,
        ByteFrame(byteArrayOf()))
    private fun completionIdle() = IdleTelemetry(9300, 12000, 0, 0, 0, 0, 128, 0,
        ByteFrame(byteArrayOf()))
    private fun ExtractionScaleReadout.completionFrame(
        frame: HoyiMessage, at: Long, now: Long = at, reading: ScaleObservation? = null, currentShot: Boolean = true,
        scaleOrigin: ExtractionScaleReadout.ScaleOrigin = origin,
    ) = observeFrame(frame, at, now, currentShot, reading, ready, scaleOrigin)

    @Test fun completionSubtractsOpeningCupWeightWithoutTaring() {
        val cup = ExtractionScaleReadout()
        cup.begin("manual", null)
        cup.completionFrame(completionBrewing().copy(elapsedSeconds = 1), 1000, reading = sample(12000, 1000))
        cup.completionFrame(completionBrewing(), 15000, reading = sample(14000, 15000))
        cup.completionFrame(completionIdle(), 18000, reading = sample(15490, 18000))
        cup.completionFrame(completionIdle(), 18200, reading = sample(0, 18200))
        cup.finish(true)
        assertEquals(ExtractionScaleReadout.CompletionWeight(3490, ExtractionScaleReadout.Source.BEVERAGE),
            cup.completionWeight("manual"))
    }

    @Test fun completionNeverSubtractsAcrossAReconnectOrTare() {
        for (endOrigin in listOf(origin.copy(connectionEpoch = 2), origin.copy(tareGeneration = 1))) {
            val cup = ExtractionScaleReadout()
            cup.begin("app", null)
            cup.completionFrame(completionBrewing().copy(elapsedSeconds = 0), 1000, reading = sample(1000, 1000))
            cup.completionFrame(completionIdle(), 18000, reading = sample(3490, 18000), scaleOrigin = endOrigin)
            cup.finish(true)
            assertEquals(ExtractionScaleReadout.CompletionWeight(3490, ExtractionScaleReadout.Source.RAW_SCALE),
                cup.completionWeight("app"))
        }
    }

    @Test fun cardDistinguishesNetAndRawAtThisShotsEndpoint() {
        val confirmed = netProjection()
        confirmed.completionFrame(completionBrewing(), 1000)
        confirmed.completionFrame(completionIdle(), 2000, reading = sample(3660, 2000))
        assertNull(confirmed.completionWeight("app"))
        confirmed.finish(true)
        assertEquals(ExtractionScaleReadout.CompletionWeight(3620, ExtractionScaleReadout.Source.BEVERAGE), confirmed.completionWeight("app"))
        assertNull(confirmed.completionWeight("other"))

        for ((grams, expected) in listOf(
            40 to ExtractionScaleReadout.CompletionWeight(0, ExtractionScaleReadout.Source.BEVERAGE),
            39 to ExtractionScaleReadout.CompletionWeight(39, ExtractionScaleReadout.Source.RAW_SCALE),
        )) {
            val net = netProjection()
            net.completionFrame(completionBrewing(), 1000)
            net.completionFrame(completionIdle(), 2000, reading = sample(grams, 2000))
            net.finish(true)
            assertEquals(expected, net.completionWeight("app"))
        }

        val raw = ExtractionScaleReadout()
        raw.begin("passive", null)
        raw.completionFrame(completionBrewing(), 1000)
        raw.completionFrame(completionIdle(), 2000, reading = sample(3620, 2000))
        raw.finish(true)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE, raw.completionWeight("passive")?.source)
    }

    @Test fun completionKeepsTheSameRawReadingAfterCupRemovalWithoutTareProof() {
        val readout = ExtractionScaleReadout()
        readout.begin("manual", null)
        readout.completionFrame(completionBrewing(), 1000)
        readout.completionFrame(completionIdle(), 2000, reading = sample(3490, 2000))
        readout.completionFrame(completionIdle(), 2100, reading = sample(0, 2100))
        readout.finish(true)
        val weight = readout.completionWeight("manual")
        assertEquals(ExtractionScaleReadout.CompletionWeight(3490, ExtractionScaleReadout.Source.RAW_SCALE), weight)
        assertEquals(readout.value(null, ready, 3000).hundredthsGram, weight?.hundredthsGram)
    }

    @Test fun cardSkipsStaleReverseAndOutOfShotIdleButDoesNotBackfillMissingValidEndpoint() {
        val net = netProjection()
        net.completionFrame(completionBrewing(), 2000)
        net.completionFrame(completionIdle(), 1900, now = 2000, reading = sample(3620, 1900))
        net.completionFrame(completionIdle(), 2100, now = 3601, reading = sample(3620, 2100))
        net.completionFrame(completionIdle(), 3690, reading = sample(3620, 3690), currentShot = false)
        net.completionFrame(completionIdle(), 3700)
        net.completionFrame(completionIdle(), 3800, reading = sample(5000, 3800))
        net.finish(true)
        assertNull(net.completionWeight("app"))
    }

    @Test fun cardUsesOriginalScaleReadingWhenTareProofIsRevokedBeforeFinish() {
        val net = netProjection()
        net.completionFrame(completionBrewing(), 1000)
        val endpoint = sample(3660, 2000)
        net.completionFrame(completionIdle(), 2000, reading = endpoint)
        net.observeProof(owner(epoch = 2), null, ExtractionState.ENDED_OBSERVED)
        net.finish(true)
        assertEquals(3620, net.value(null, DeviceState.DISCONNECTED, 4000).hundredthsGram)
        assertEquals(ExtractionScaleReadout.CompletionWeight(3660, ExtractionScaleReadout.Source.RAW_SCALE),
            net.completionWeight("app"))
    }

    @Test fun cardEvidenceAlreadyFrozenDoesNotChangeAfterLaterDisconnect() {
        val net = netProjection()
        net.completionFrame(completionBrewing(), 1000)
        net.completionFrame(completionIdle(), 2000, reading = sample(3660, 2000))
        net.finish(true)
        net.observeProof(null, null, ExtractionState.IDLE)
        assertEquals(3620, net.completionWeight("app")?.hundredthsGram)
    }

    @Test fun passiveAutoTareProofSwitchesToBeverageAndPreservesCompletionWeightAfterTare() {
        val passiveOwner = ExtractionScaleReadout.PassiveOwner(hub, "manual-1", 1L, "AA:BB:CC:DD:EE:FF")
        val passiveProof = ExtractionScaleReadout.PassiveProof("manual-1", 15, 2700L)
        val cup = ExtractionScaleReadout()
        cup.begin(
            id = "manual-1",
            targetHundredthsGram = null,
            openingWeight = ExtractionScaleReadout.OpeningWeight(1000L, 18000, origin),
            passiveOwner = passiveOwner,
        )
        // Before 1.5s auto-tare confirms: stays RAW_SCALE without revoking
        cup.observePassiveProof(passiveOwner, null)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE, cup.value(sample(18000, 1500), ready, 1500).source)
        cup.completionFrame(completionBrewing().copy(elapsedSeconds = 1), 1500, reading = sample(18000, 1500))

        // After auto-tare confirms near-zero: switches to BEVERAGE and subtracts baseline
        cup.observePassiveProof(passiveOwner, passiveProof)
        val live = cup.value(sample(3615, 18000), ready, 18000)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, live.source)
        assertEquals(3600, live.hundredthsGram)
        assertEquals(3600, live.confirmedBeverageSample())

        // Idle endpoint after tare (tareGeneration incremented from 0 -> 1) preserves BEVERAGE completion weight
        cup.completionFrame(completionIdle(), 18000, reading = sample(3615, 18000), scaleOrigin = origin.copy(tareGeneration = 1))
        cup.finish(true)
        cup.observePassiveProof(null, null)
        assertEquals(
            ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
            cup.completionWeight("manual-1"),
        )
    }

    @Test fun passiveProofDisconnectOrMismatchPermanentlyRevokesOnlyThisCup() {
        val passiveOwner = ExtractionScaleReadout.PassiveOwner(hub, "manual-2", 1L, "AA:BB:CC:DD:EE:FF")
        val passiveProof = ExtractionScaleReadout.PassiveProof("manual-2", 10, 2700L)
        val cup = ExtractionScaleReadout()
        cup.begin("manual-2", null, passiveOwner = passiveOwner)
        cup.observePassiveProof(passiveOwner, passiveProof)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, cup.value(sample(1010, 3000), ready, 3000).source)

        // Epoch change revokes permanently even if the original owner is replayed
        cup.observePassiveProof(passiveOwner.copy(scaleEpoch = 2L), null)
        cup.observePassiveProof(passiveOwner, passiveProof)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE, cup.value(sample(1010, 3200), ready, 3200).source)
    }

    @Test fun passiveCupPlacementRetareSuspendsThenPromotesToGenerationTwoBeverage() {
        val passiveOwner = ExtractionScaleReadout.PassiveOwner(hub, "manual-3", 1L, "AA:BB:CC:DD:EE:FF")
        val initialProof = ExtractionScaleReadout.PassiveProof("manual-3", 5, 1300L, generation = 1)
        val retareProof = ExtractionScaleReadout.PassiveProof("manual-3", 10, 4000L, generation = 2)
        val cup = ExtractionScaleReadout()
        cup.begin("manual-3", null, passiveOwner = passiveOwner)
        cup.observePassiveProof(passiveOwner, initialProof)
        cup.completionFrame(completionBrewing().copy(elapsedSeconds = 1), 1500, reading = sample(5, 1500))
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, cup.value(sample(5, 1500), ready, 1500).source)

        // Cup lands -> reTaring=true suspends prior proof without permanently revoking
        cup.observePassiveProof(passiveOwner, null, reTaring = true)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE, cup.value(sample(15000, 3200), ready, 3200).source)

        // Re-tare confirms generation=2 -> resumes BEVERAGE cleanly
        cup.observePassiveProof(passiveOwner, retareProof, reTaring = false)
        val live = cup.value(sample(3610, 18000), ready, 18000)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, live.source)
        assertEquals(3600, live.hundredthsGram)

        cup.completionFrame(completionIdle(), 18000, reading = sample(3610, 18000), scaleOrigin = origin.copy(tareGeneration = 2))
        cup.finish(true)
        assertEquals(
            ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
            cup.completionWeight("manual-3"),
        )
    }

    @Test fun softwareTareAcceptsNonZeroCupBaselineForAppAndPassiveWhileHardwareStaysNearZeroOnly() {
        // 1. Hardware proof still rejects non-zero baseline (> 0.50g).
        val hw = ExtractionScaleReadout()
        hw.begin("hw-1", 3600, owner())
        hw.observeProof(owner(), ExtractionScaleReadout.Proof(1L, 18000, 1000L, softwareTare = false), ExtractionState.RUNNING)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE, hw.value(sample(21600, 2000L), ready, 2000L).source)

        // 2. App software-tare proof accepts 180.00g cup baseline and yields 36.00g beverage net.
        val appSw = ExtractionScaleReadout()
        appSw.begin("sw-app", 3600, owner())
        appSw.observeProof(owner(), ExtractionScaleReadout.Proof(1L, 18000, 1000L, softwareTare = true), ExtractionState.RUNNING)
        val liveApp = appSw.value(sample(21600, 18000L), ready, 18000L)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, liveApp.source)
        assertEquals(3600, liveApp.hundredthsGram)
        appSw.completionFrame(completionBrewing(), 1000L)
        appSw.completionFrame(completionIdle(), 18000L, reading = sample(21600, 18000L))
        appSw.finish(true)
        assertEquals(
            ExtractionScaleReadout.CompletionWeight(3600, ExtractionScaleReadout.Source.BEVERAGE),
            appSw.completionWeight("sw-app"),
        )

        // 3. Passive software-tare proof accepts non-zero gen 1 -> cup re-tare gen 2 (195.00g) and preserves net yield.
        val pOwner = ExtractionScaleReadout.PassiveOwner(hub, "sw-manual", 1L, "AA:BB:CC:DD:EE:FF")
        val passiveSw = ExtractionScaleReadout()
        passiveSw.begin("sw-manual", null, passiveOwner = pOwner)
        passiveSw.observePassiveProof(pOwner, ExtractionScaleReadout.PassiveProof("sw-manual", 1250, 1100L, generation = 1, softwareTare = true))
        assertEquals(0, passiveSw.value(sample(1250, 1200L), ready, 1200L).hundredthsGram)
        passiveSw.observePassiveProof(pOwner, null, reTaring = true)
        assertEquals(ExtractionScaleReadout.Source.RAW_SCALE, passiveSw.value(sample(19500, 3000L), ready, 3000L).source)
        passiveSw.observePassiveProof(pOwner, ExtractionScaleReadout.PassiveProof("sw-manual", 19500, 3400L, generation = 2, softwareTare = true))
        val livePassive = passiveSw.value(sample(23100, 18000L), ready, 18000L)
        assertEquals(ExtractionScaleReadout.Source.BEVERAGE, livePassive.source)
        assertEquals(3600, livePassive.hundredthsGram)
    }

}
