package io.openhoyi.mobile

import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ScaleCapabilities
import io.openhoyi.protocol.ScaleEvidence
import io.openhoyi.protocol.ScaleObservation
import io.openhoyi.session.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MissingScaleFallbackTest {
    private fun customItem(targetHundredthsGram: Int, totalWaterMl: Int = 70): CurveLibraryItem {
        val doc = CustomCurveDocument(
            id = "draft-${UUID.fromString("00000000-0000-4000-8000-000000000001")}",
            name = "Test Latte",
            temperatureC = 92,
            targetHundredthsGram = targetHundredthsGram,
            controlMode = CustomCurveDocument.ControlMode.PRESSURE,
            stages = listOf(
                CustomCurveDocument.Stage(target = 20, waterTenthsMl = 150),
                CustomCurveDocument.Stage(target = 90, waterTenthsMl = (totalWaterMl - 15) * 10),
            ),
            totalWaterLimitMl = totalWaterMl,
            configuration = CustomCurveDocument.Configuration(
                pressureLogic = true,
                variableFlowLogic = false,
                firstSegmentFlowMode = false,
                preinfusionSeconds = 4,
                firstDurationSeconds = 5,
                compensationHundredthsGram = 0,
                inactiveStages = List(2) { CustomCurveDocument.Stage(0, 0) },
            ),
        )
        return CurveLibraryItem(
            id = doc.id,
            name = doc.name,
            category = "中烘",
            details = "",
            controlProfile = null,
            customDocument = doc,
        )
    }

    @Test fun weightTargetCustomCurveWarnsWhenScaleNotReadyAndClearsWhenReady() {
        val item = customItem(targetHundredthsGram = 3000, totalWaterMl = 70)
        val doc = requireNotNull(item.customDocument)
        val disconnectedProfile = requireNotNull(CustomCurveAdapter.profile(doc, scaleConnected = false))
        assertEquals(0, disconnectedProfile.targetHundredthsGram)

        for (state in listOf(DeviceState.DISCONNECTED, DeviceState.CONNECTING, DeviceState.FAILED)) {
            val warning = MissingScaleFallback.warningFor(item, disconnectedProfile, state)
            assertEquals(MissingScaleFallback.Warning(3000, 70), warning)
        }

        val readyProfile = requireNotNull(CustomCurveAdapter.profile(doc, scaleConnected = true))
        assertNull(MissingScaleFallback.warningFor(item, readyProfile, DeviceState.READY))
    }

    @Test fun waterOnlyCustomCurveDoesNotWarnWithoutScale() {
        val item = customItem(targetHundredthsGram = 0, totalWaterMl = 70)
        val profile = requireNotNull(CustomCurveAdapter.profile(item.customDocument!!, scaleConnected = false))
        assertNull(MissingScaleFallback.warningFor(item, profile, DeviceState.DISCONNECTED))
    }

    @Test fun factoryCurveUsesTenthsGramTargetWhenScaleMissing() {
        val factory = FactoryCurve(
            id = "factory-test",
            category = "medium",
            name = "Factory Shot",
            tips = "",
            iconPath = "",
            flowMl = 60,
            weightTenthsGram = 360,
            weightCompensationTenthsGram = 0,
            preinfusionSeconds = 3,
            temperatureC = 92,
            pressureLogic = true,
            variableFlowLogic = false,
            segmentCount = 2,
            targets = listOf(20, 90, 0, 0),
            segmentFlowMl = listOf(15, 45, 0, 0),
            firstDurationSeconds = 5,
        )
        val item = CurveLibraryItem(factory.id, factory.name, "中烘", "", null, factoryCurve = factory)
        val profile = FactoryCurveAdapter.profile(factory, scaleConnected = false, slot = 7)
        assertEquals(
            MissingScaleFallback.Warning(3600, 60),
            MissingScaleFallback.warningFor(item, profile, DeviceState.DISCONNECTED),
        )
        assertNull(MissingScaleFallback.warningFor(item, FactoryCurveAdapter.profile(factory, true, 7), DeviceState.READY))
    }

    @Test fun sequenceCurveWithCutoffTargetWarnsWithPlannedTotalWater() {
        val seq = CurveSequenceDocument(
            id = "seq-00000000-0000-4000-8000-000000000002",
            name = "Pour Over",
            targetHundredthsGram = 20000,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceCatalog.Preset.LIGHT_FIVE.config,
        )
        val item = CurveLibraryItem(seq.id, seq.name, "手冲编排", "", null, sequenceDocument = seq)
        val profile = requireNotNull(seq.firstStepProfile(scaleConnected = false))
        assertEquals(
            MissingScaleFallback.Warning(20000, seq.totalPlannedWaterMl),
            MissingScaleFallback.warningFor(item, profile, DeviceState.DISCONNECTED),
        )
        assertNull(MissingScaleFallback.warningFor(item, seq.firstStepProfile(true), DeviceState.READY))
    }

    @Test fun weightControlActiveMatchesEligibleProtocolsAndPreservesOwnerBoundaries() {
        fun sampleFor(adapter: ScaleProtocolAdapter) = ScaleObservation(
            hundredthsGram = 1234,
            receivedAtMs = 1000L,
            capabilities = adapter.capabilities,
            evidence = adapter.observationEvidence,
            raw = ByteFrame(byteArrayOf()),
        )

        val weightControlAdapters = listOf(
            BookooScaleProtocolAdapter,
            BookooUltraLegacyScaleProtocolAdapter,
            TimemoreDotScaleProtocolAdapter,
            TimemoreBasicLinkScaleProtocolAdapter,
            TimemoreEspScaleProtocolAdapter,
            FelicitaScaleProtocolAdapter,
            DiFluidScaleProtocolAdapter,
            DiFluidTiScaleProtocolAdapter,
            AcaiaLegacyScaleProtocolAdapter,
            AcaiaPearlScaleProtocolAdapter,
            FelicitaReadOnlyScaleProtocolAdapter,
            TimemoreLegacyReadOnlyScaleProtocolAdapter,
        )
        for (adapter in weightControlAdapters) {
            val obs = sampleFor(adapter)
            assertTrue(adapter.id, MissingScaleFallback.weightControlActive(DeviceState.READY, obs, mockMode = false))
            assertFalse(adapter.id, MissingScaleFallback.weightControlActive(DeviceState.DISCONNECTED, obs, mockMode = false))
        }

        // Offline / synthetic non-tare observations never gain real-mode target-weight control.
        val offlineObs = ScaleObservation(0, 1000L, ScaleCapabilities(), ScaleEvidence.OFFLINE_CANDIDATE, raw = ByteFrame(byteArrayOf()))
        assertFalse(MissingScaleFallback.weightControlActive(DeviceState.READY, offlineObs, mockMode = false))
        // Ordinary Mock mode emits OFFLINE_CANDIDATE observations and relies on mockMode=true.
        assertTrue(MissingScaleFallback.weightControlActive(DeviceState.READY, offlineObs, mockMode = true))
        assertFalse(MissingScaleFallback.weightControlActive(DeviceState.DISCONNECTED, offlineObs, mockMode = true))
        assertFalse(MissingScaleFallback.weightControlActive(DeviceState.READY, null, mockMode = false))
    }

    @Test fun softwareTareNoticeIdentifiesReadOnlyUnitVerificationStatusOnly() {
        assertEquals(
            MissingScaleFallback.SoftwareTareNotice.UNVERIFIED_UNIT,
            MissingScaleFallback.softwareTareNoticeFor(
                DeviceState.READY,
                TimemoreLegacyReadOnlyScaleProtocolAdapter.capabilities,
                mockMode = false,
            ),
        )
        assertEquals(
            MissingScaleFallback.SoftwareTareNotice.VERIFIED_UNIT,
            MissingScaleFallback.softwareTareNoticeFor(
                DeviceState.READY,
                FelicitaReadOnlyScaleProtocolAdapter.capabilities,
                mockMode = false,
            ),
        )
        assertNull(
            MissingScaleFallback.softwareTareNoticeFor(
                DeviceState.DISCONNECTED,
                TimemoreLegacyReadOnlyScaleProtocolAdapter.capabilities,
                mockMode = false,
            ),
        )
        assertNull(
            MissingScaleFallback.softwareTareNoticeFor(
                DeviceState.READY,
                TimemoreLegacyReadOnlyScaleProtocolAdapter.capabilities,
                mockMode = true,
            ),
        )
        for (adapter in ScaleProtocolRegistry.connectable) {
            assertNull(
                adapter.id,
                MissingScaleFallback.softwareTareNoticeFor(DeviceState.READY, adapter.capabilities, mockMode = false),
            )
        }
    }

    @Test fun connectedNonControlScaleFallsBackToSafeNormalWaterLimitWithNoWeightControlReason() {
        val factory = FactoryCurve(
            id = "factory-v3-001",
            category = "dark",
            name = "Espresso深烘",
            tips = "",
            iconPath = "",
            flowMl = 70,
            weightTenthsGram = 360,
            weightCompensationTenthsGram = 0,
            preinfusionSeconds = 3,
            temperatureC = 92,
            pressureLogic = true,
            variableFlowLogic = false,
            segmentCount = 2,
            targets = listOf(20, 90, 0, 0),
            segmentFlowMl = listOf(50, 20, 0, 0),
            firstDurationSeconds = 5,
        )
        val factoryItem = CurveLibraryItem(factory.id, factory.name, "深烘", "", null, factoryCurve = factory)
        val nonControlProfile = FactoryCurveAdapter.profile(factory, scaleConnected = false, slot = 7)
        // Must use safe normal flowMl (70 mL), NEVER the 4x scale-mode backup limit (144 mL).
        assertEquals(70, nonControlProfile.parameters.maximumWaterMl)
        assertEquals(0, nonControlProfile.targetHundredthsGram)
        assertEquals(
            MissingScaleFallback.Warning(3600, 70, MissingScaleFallback.Reason.SCALE_NO_WEIGHT_CONTROL),
            MissingScaleFallback.warningFor(factoryItem, nonControlProfile, DeviceState.READY, scaleWeightControlActive = false),
        )

        val customItem = customItem(targetHundredthsGram = 3000, totalWaterMl = 65)
        val customProfile = requireNotNull(CustomCurveAdapter.profile(customItem.customDocument!!, scaleConnected = false))
        assertEquals(65, customProfile.parameters.maximumWaterMl)
        assertEquals(0, customProfile.targetHundredthsGram)
        assertEquals(
            MissingScaleFallback.Warning(3000, 65, MissingScaleFallback.Reason.SCALE_NO_WEIGHT_CONTROL),
            MissingScaleFallback.warningFor(customItem, customProfile, DeviceState.READY, scaleWeightControlActive = false),
        )

        val waterOnlyItem = customItem(targetHundredthsGram = 0, totalWaterMl = 65)
        val waterOnlyProfile = requireNotNull(CustomCurveAdapter.profile(waterOnlyItem.customDocument!!, scaleConnected = false))
        assertNull(MissingScaleFallback.warningFor(waterOnlyItem, waterOnlyProfile, DeviceState.READY, scaleWeightControlActive = false))

        val seq = CurveSequenceDocument(
            id = "seq-00000000-0000-4000-8000-000000000003",
            name = "Pour Over Weighted",
            targetHundredthsGram = 20000,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = CurveSequenceCatalog.Preset.LIGHT_FIVE.config,
        )
        val seqItem = CurveLibraryItem(seq.id, seq.name, "手冲编排", "", null, sequenceDocument = seq)
        val seqProfile = requireNotNull(seq.firstStepProfile(scaleConnected = false))
        assertEquals(0, seqProfile.targetHundredthsGram)
        assertEquals(
            MissingScaleFallback.Warning(20000, seq.totalPlannedWaterMl, MissingScaleFallback.Reason.SCALE_NO_WEIGHT_CONTROL),
            MissingScaleFallback.warningFor(seqItem, seqProfile, DeviceState.READY, scaleWeightControlActive = false),
        )
    }
}
