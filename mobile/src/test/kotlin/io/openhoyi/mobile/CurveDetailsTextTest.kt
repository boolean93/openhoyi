package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CurveDetailsTextTest {
    @Test fun espressoShowsPressureAndWaterTogetherInEachStage() {
        val espresso = factoryLibrary().find("factory-v3-001")!!
        val details = CurveDetailsText(DefaultStringResources::resolve).render(espresso, true)

        assertTrue(details.contains("第 1 段：9.0 bar · 本段水量 50 mL"))
        assertTrue(details.contains("第 2 段：6.0 bar · 本段水量 20 mL"))
        assertTrue(details.indexOf("分段参数") in 1 until details.indexOf("冲煮建议"))
        assertFalse(details.contains(espresso.name + "\n"))
    }

    @Test fun originalRecipesKeepTimingAndEndRuleWithoutGuessingCapturedCompensation() {
        val text = CurveDetailsText(DefaultStringResources::resolve)
        val espresso = factoryLibrary().find("factory-v3-001")!!
        val factoryDetails = text.render(espresso, true)
        assertTrue(factoryDetails.contains("闷蒸 0 秒 · 首段时长设置 25 秒 · 重量补偿 0 g"))
        assertTrue(factoryDetails.contains("有秤时按目标杯重；无秤时按总水量上限"))

        val profile = CurveCatalog.profiles.first()
        val captured = CurveLibraryItem(profile.id, profile.name, "采集", "", profile)
        val capturedDetails = text.render(captured, false)
        assertTrue(capturedDetails.contains("闷蒸 0 秒 · 首段时长设置 22 秒"))
        assertTrue(capturedDetails.contains(profile.endMode))
        assertFalse(capturedDetails.contains("重量补偿"))
    }

    @Test fun mixedFactoryUsesTheUnitOfEachStage() {
        val mixed = factoryLibrary().find("factory-v3-003")!!
        val details = CurveDetailsText(DefaultStringResources::resolve).render(mixed, true)

        assertTrue(details.contains("第 1 段：2.0 bar · 本段水量 15 mL"))
        assertTrue(details.contains("第 2 段：3.0 mL/s · 本段水量 135 mL"))
    }

    @Test fun rawDraftDoesNotInventATargetUnitOrRoundStageWater() {
        val draft = CustomCurveDocument(CustomCurveDocument.newId(), "Raw fixture", 92, 0,
            CustomCurveDocument.ControlMode.FLOW_RAW, listOf(CustomCurveDocument.Stage(55, 125)))
        val item = CurveLibraryItem(draft.id, draft.name, "local-draft", "", null, customDocument = draft)
        val details = CurveDetailsText(DefaultStringResources::resolve).render(item, false)

        assertTrue(details.contains("第 1 段：目标原始值 55 · 本段水量 12.5 mL"))
        assertFalse(details.contains("bar"))
        assertFalse(details.contains("mL/s"))
    }

    private fun factoryLibrary(): CurveLibrary =
        CurveLibrary(File("src/main/assets/factory_curves_v3.tsv").inputStream().use(FactoryCurveCatalog::load))

    @Test fun factoryDetailsKeepSourceAdviceAndProofWithoutChangingExecution() {
        val factory = File("src/main/assets/factory_curves_v3.tsv").inputStream().use(FactoryCurveCatalog::load)
        val proof = File("src/main/assets/factory_wire_v1.tsv").inputStream().use { temporary ->
            File("src/main/assets/factory_slot_wire_v1.tsv").inputStream().use { slots ->
                FactoryWireProof.load(temporary, factory, slots)
            }
        }
        val text = CurveDetailsText(DefaultStringResources::resolve)
        for (library in listOf(CurveLibrary(factory), CurveLibrary(factory, proof))) {
            assertEquals(100, library.items.size)
            for (item in library.items) {
                val before = library.resolve(item.id, true)
                val details = text.render(item, library.canStart(item))
                val advice = requireNotNull(item.factoryCurve).tips.trim()
                val proofText = DefaultStringResources.template(
                    if (library.canStart(item)) R.string.curve_details_proof_available else R.string.curve_details_proof_missing)
                assertTrue(item.id, details.contains("旧版工厂曲线 v3"))
                assertEquals(item.id, 1, details.lineSequence().count { it == proofText })
                if (advice.isNotEmpty()) assertTrue(item.id, details.endsWith(advice))
                assertEquals(before, library.resolve(item.id, true))
            }
        }
    }

    @Test fun emptyTranslationDoesNotAlterEligibilityOrStoredDetails() {
        val factory = File("src/main/assets/factory_curves_v3.tsv").inputStream().use(FactoryCurveCatalog::load)
        val library = CurveLibrary(factory)
        val item = library.items.first()
        val before = library.resolve(item.id, true)
        val details = item.details
        val text = CurveDetailsText { _, _ -> "" }
        text.render(item, library.canStart(item))
        assertFalse(library.canStart(item))
        assertEquals(before, library.resolve(item.id, true))
        assertEquals(details, item.details)
    }

    @Test fun unknownMetadataRetainsOriginalDetails() {
        val item = CurveLibraryItem("external", "name", "category", "raw details %1\$s", null)
        assertEquals(item.details, CurveDetailsText { _, _ -> "" }.render(item, false))
    }
}
