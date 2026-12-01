package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CurveListRowSummaryTest {
    private fun factoryItem(
        variableFlow: Boolean = false,
        targets: List<Int> = listOf(90, 60, 0, 0),
        segmentCount: Int = 2,
        flowMl: Int = 70,
        weightTenthsGram: Int = 360,
    ): CurveLibraryItem {
        val curve = FactoryCurve(
            id = "factory-v3-001",
            category = "dark",
            name = "Espresso深烘",
            tips = "",
            iconPath = "",
            flowMl = flowMl,
            weightTenthsGram = weightTenthsGram,
            weightCompensationTenthsGram = 0,
            preinfusionSeconds = 0,
            temperatureC = 92,
            pressureLogic = variableFlow,
            variableFlowLogic = variableFlow,
            segmentCount = segmentCount,
            targets = targets,
            segmentFlowMl = listOf(50, 20, 0, 0),
            firstDurationSeconds = 0,
        )
        return CurveLibraryItem(curve.id, curve.name, "深烘", "", null, factoryCurve = curve)
    }

    private fun customItem(
        mode: CustomCurveDocument.ControlMode,
        targetHundredthsGram: Int = 3600,
    ): CurveLibraryItem {
        val doc = CustomCurveDocument(
            id = "draft-00000000-0000-0000-0000-000000000001",
            name = "自定义浅烘",
            temperatureC = 93,
            targetHundredthsGram = targetHundredthsGram,
            controlMode = mode,
            stages = listOf(
                CustomCurveDocument.Stage(25, 200),
                CustomCurveDocument.Stage(85, 550),
            ),
            totalWaterLimitMl = 75,
        )
        return CurveLibraryItem(doc.id, doc.name, "自定义", "", null, customDocument = doc)
    }

    private fun build(item: CurveLibraryItem, usageCount: Long?): CurveListRowSummary.RowText =
        CurveListRowSummary.build(
            item = item,
            usageCount = usageCount,
            preview = CurveStageParameters.preview(item),
            rawUnitLabel = "目标单位未确认",
            formatUsage = { "使用 $it 次" },
        )

    @Test
    fun pressureFactoryCurveShowsCompactStagePressuresTargetWeightAndUsageBadge() {
        val item = factoryItem(variableFlow = false, targets = listOf(90, 60, 0, 0), segmentCount = 2, weightTenthsGram = 360)
        assertEquals(CurveListRowSummary.RowText("9→6bar · 36g", "使用 5 次"), build(item, 5L))
        assertEquals(CurveListRowSummary.RowText("9→6bar · 36g", null), build(item, 0L))
        assertEquals(CurveListRowSummary.RowText("9→6bar · 36g", null), build(item, null))
    }

    @Test
    fun pressureCurveWithoutTargetWeightFallsBackToWaterLimit() {
        val item = factoryItem(variableFlow = false, targets = listOf(30, 90, 60, 0), segmentCount = 3, flowMl = 75, weightTenthsGram = 0)
        assertEquals(CurveListRowSummary.RowText("3→9→6bar · 75mL", "使用 41 次"), build(item, 41L))
    }

    @Test
    fun mixedPressureAndFlowCurveShowsBothPressureAndFlowStageTargets() {
        val withWeight = factoryItem(variableFlow = true, targets = listOf(20, 45, 25, 0), segmentCount = 3, flowMl = 70, weightTenthsGram = 360)
        assertEquals(CurveListRowSummary.RowText("2bar→4.5→2.5mL/s · 36g", "使用 2 次"), build(withWeight, 2L))

        val turbo = factoryItem(variableFlow = true, targets = listOf(20, 30, 0, 0), segmentCount = 2, flowMl = 150, weightTenthsGram = 0)
        assertEquals(CurveListRowSummary.RowText("2bar→3mL/s · 150mL", null), build(turbo, 0L))
    }

    @Test
    fun customEditableCurveFormatsDecimalTargetsAndWeightsWithoutTemperature() {
        val item = customItem(CustomCurveDocument.ControlMode.PRESSURE, targetHundredthsGram = 3650)
        assertEquals(CurveListRowSummary.RowText("2.5→8.5bar · 36.5g", "使用 2 次"), build(item, 2L))

        val noWeight = customItem(CustomCurveDocument.ControlMode.PRESSURE, targetHundredthsGram = 0)
        assertEquals(CurveListRowSummary.RowText("2.5→8.5bar · 75mL", null), build(noWeight, 0L))
    }

    @Test
    fun customRawUnconfirmedCurveRetainsRawUnitWarning() {
        val item = customItem(CustomCurveDocument.ControlMode.FLOW_RAW)
        assertEquals(CurveListRowSummary.RowText("目标单位未确认", null), build(item, 0L))
        assertEquals(CurveListRowSummary.RowText("目标单位未确认", "使用 1 次"), build(item, 1L))
    }

    @Test
    fun emptyFallbackItemProducesBlankSubtitleAndOptionalUsage() {
        val item = CurveLibraryItem("empty-1", "空白曲线", "其它", "", null)
        val unused = build(item, 0L)
        assertEquals("", unused.subtitle)
        assertNull(unused.usageBadge)
        assertEquals(CurveListRowSummary.RowText("", "使用 3 次"), build(item, 3L))
    }

    @Test
    fun usageNumberRangeMatchesDigitsInZhAndEnBadges() {
        val zh = "使用 41 次"
        val zhRange = CurveListRowSummary.usageNumberRange(zh)
        assertEquals("41", zh.substring(zhRange!!))

        val en = "Used 12 times"
        val enRange = CurveListRowSummary.usageNumberRange(en)
        assertEquals("12", en.substring(enRange!!))

        assertNull(CurveListRowSummary.usageNumberRange("无数字"))
    }
}
