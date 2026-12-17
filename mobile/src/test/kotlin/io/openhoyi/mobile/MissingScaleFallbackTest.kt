package io.openhoyi.mobile

import io.openhoyi.session.DeviceState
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
}
