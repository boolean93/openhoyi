package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class CurveListRowSummaryTest {
    private fun factoryItem(): CurveLibraryItem {
        val curve = FactoryCurve(
            id = "factory-v3-001",
            category = "dark",
            name = "深烘Bloom变流",
            tips = "",
            iconPath = "",
            flowMl = 70,
            weightTenthsGram = 360,
            weightCompensationTenthsGram = 0,
            preinfusionSeconds = 5,
            temperatureC = 92,
            pressureLogic = true,
            variableFlowLogic = true,
            segmentCount = 3,
            targets = listOf(20, 45, 22, 0),
            segmentFlowMl = listOf(20, 40, 10, 0),
            firstDurationSeconds = 0,
        )
        return CurveLibraryItem(curve.id, curve.name, "深烘", "", null, factoryCurve = curve)
    }

    private fun customItem(mode: CustomCurveDocument.ControlMode): CurveLibraryItem {
        val doc = CustomCurveDocument(
            id = "draft-00000000-0000-0000-0000-000000000001",
            name = "自定义浅烘",
            temperatureC = 93,
            targetHundredthsGram = 3600,
            controlMode = mode,
            stages = listOf(
                CustomCurveDocument.Stage(20, 200),
                CustomCurveDocument.Stage(80, 550),
            ),
            totalWaterLimitMl = 75,
        )
        return CurveLibraryItem(doc.id, doc.name, "自定义", "", null, customDocument = doc)
    }

    private fun format(item: CurveLibraryItem, usageCount: Long?): String =
        CurveListRowSummary.buildParts(
            item = item,
            usageCount = usageCount,
            preview = CurveStageParameters.preview(item),
            customLabel = "自定义",
            rawUnitLabel = "目标单位未确认",
            formatUsage = { "使用 $it 次" },
        ).joinToString(" · ")

    @Test
    fun factoryCurveIncludesTemperatureWaterAndPositiveUsageCount() {
        assertEquals("92 °C · 70 mL · 使用 5 次", format(factoryItem(), 5L))
    }

    @Test
    fun factoryCurveOmitsZeroOrUnavailableUsageCount() {
        assertEquals("92 °C · 70 mL", format(factoryItem(), 0L))
        assertEquals("92 °C · 70 mL", format(factoryItem(), null))
    }

    @Test
    fun customEditableCurveShowsCustomLabelRecipeSummaryAndUsage() {
        val item = customItem(CustomCurveDocument.ControlMode.PRESSURE)
        assertEquals("自定义 · 93 °C · 75 mL · 使用 2 次", format(item, 2L))
        assertEquals("自定义 · 93 °C · 75 mL", format(item, 0L))
    }

    @Test
    fun customRawUnconfirmedCurveRetainsRawUnitWarning() {
        val item = customItem(CustomCurveDocument.ControlMode.FLOW_RAW)
        assertEquals("自定义 · 目标单位未确认", format(item, 0L))
        assertEquals("自定义 · 目标单位未确认 · 使用 1 次", format(item, 1L))
    }

    @Test
    fun emptyFallbackItemProducesBlankSummaryForSingleLineRow() {
        val item = CurveLibraryItem("empty-1", "空白曲线", "其它", "", null)
        assertEquals("", format(item, 0L))
        assertEquals("使用 3 次", format(item, 3L))
    }
}
