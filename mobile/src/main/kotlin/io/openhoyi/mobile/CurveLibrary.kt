package io.openhoyi.mobile

import java.util.Locale

/** Display selection and BLE eligibility stay separate: factory metadata never becomes a command. */
data class CurveLibraryItem(
    val id: String,
    val name: String,
    val category: String,
    val details: String,
    val controlProfile: CurveProfile?,
    val factoryCurve: FactoryCurve? = null,
    val customDocument: CustomCurveDocument? = null,
    val sequenceDocument: CurveSequenceDocument? = null,
) {
    val advancedProfile: AdvancedCurveProfile? get() = customDocument?.advancedProfile
    val isAdvancedCurve: Boolean get() = customDocument?.isAdvancedMode == true
    val isBuiltInAdvancedPreset: Boolean get() = customDocument?.isBuiltInPreset == true
}

class CurveLibrary(factory: List<FactoryCurve>, private val proof: FactoryWireProof? = null,
                   private val draftsProvider: () -> List<CurveLibraryItem> = { emptyList() },
                   private val enableCustomPressureExecution:Boolean=false,
                   val presetBinding: (Int, String?) -> String? = { _, stored -> stored },
                   private val sequencesProvider: () -> List<CurveLibraryItem> = { emptyList() },
                   private val advancedPresetsProvider: () -> List<CurveLibraryItem> = { emptyList() }) {
    private fun permitsSequenceParameters(sequence: CurveSequenceDocument, parameters: io.openhoyi.protocol.StartParameters): Boolean {
        if (parameters.slot != 7) return false
        val initialTemp = sequence.initialTemperatureC
        return sequence.buildRuns().any { run ->
            run.parameters == parameters ||
                (run.desiredTemperatureC < initialTemp &&
                    parameters.temperatureC in run.desiredTemperatureC..(initialTemp + 2) &&
                    run.parameters.copy(temperatureC = parameters.temperatureC) == parameters)
        }
    }
    fun permitsCustomPressureStart(selectedId:String?,parameters:io.openhoyi.protocol.StartParameters):Boolean {
        if (selectedId != null && CurveSequenceDocument.isSequenceId(selectedId)) {
            if (!io.openhoyi.protocol.CustomPressureStartPolicy.permits(parameters)) return false
            val sequence = find(selectedId)?.sequenceDocument ?: return false
            return permitsSequenceParameters(sequence, parameters)
        }
        if(selectedId == null || !selectedId.startsWith("draft-") || parameters.slot != 7 ||
            !io.openhoyi.protocol.CustomPressureStartPolicy.permits(parameters))return false
        val customDoc = find(selectedId)?.customDocument ?: return false
        if (customDoc.configuration != null || customDoc.isAdvancedMode) return false
        return listOf(false,true).any { resolve(selectedId,it)?.parameters == parameters }
    }
    fun permitsCustomStart(selectedId: String?, parameters: io.openhoyi.protocol.StartParameters): Boolean {
        if (selectedId != null && CurveSequenceDocument.isSequenceId(selectedId)) {
            val sequence = find(selectedId)?.sequenceDocument ?: return false
            if (!io.openhoyi.protocol.CustomCurveStartPolicy.permits(parameters) &&
                !io.openhoyi.protocol.CustomPressureStartPolicy.permits(parameters)) return false
            return permitsSequenceParameters(sequence, parameters)
        }
        if (selectedId == null || parameters.slot != 7) return false
        if (!selectedId.startsWith("draft-") && !AdvancedCurveProfile.isPresetId(selectedId)) return false
        val document = find(selectedId)?.customDocument ?: return false
        document.advancedProfile?.let { advanced ->
            return advanced.permitsHotSwitchParameters(document.temperatureC, parameters)
        }
        if (document.configuration == null) return permitsCustomPressureStart(selectedId, parameters)
        if (!io.openhoyi.protocol.CustomCurveStartPolicy.permits(parameters)) return false
        return listOf(false, true).any { resolve(selectedId, it)?.parameters == parameters }
    }
    val legacyVerifiedStartFrames: Set<String> get() = proof?.allowedFrames() ?: emptySet()
    private val verifiedItems: List<CurveLibraryItem> = java.util.Collections.unmodifiableList(
        factory.map { curve ->
            CurveLibraryItem(curve.id, curve.name, categoryName(curve.category),
                "旧版工厂曲线 v3 · ${if (proof == null) "报文校验不可用，仅供浏览" else "启动报文对照通过，待实机验收"}\n温度 ${curve.temperatureC} °C · 水量 ${curve.flowMl} ml · ${curve.segmentCount} 段\n目标重量 ${if (curve.weightTenthsGram == 0) "不使用" else "${format(curve.weightTenthsGram / 10.0)} g"}\n分段目标 ${curve.targets.take(curve.segmentCount).joinToString(" / ")}\n分段水量 ${curve.segmentFlowMl.take(curve.segmentCount).joinToString(" / ")} ml\n\n${curve.tips}",
                null, curve)
        })
    val items: List<CurveLibraryItem> get() = java.util.Collections.unmodifiableList(verifiedItems + advancedPresetsProvider().filter {
        it.customDocument != null && it.customDocument.isAdvancedMode && it.id == it.customDocument.id &&
            it.controlProfile == null && it.factoryCurve == null && it.sequenceDocument == null &&
            AdvancedCurveProfile.isPresetId(it.id)
    } + draftsProvider().filter {
        it.customDocument != null && it.id == it.customDocument.id && it.controlProfile == null && it.factoryCurve == null &&
            it.sequenceDocument == null && it.id.startsWith("draft-")
    } + sequencesProvider().filter {
        it.sequenceDocument != null && it.id == it.sequenceDocument.id && it.controlProfile == null &&
            it.factoryCurve == null && it.customDocument == null && CurveSequenceDocument.isSequenceId(it.id)
    })
    fun find(id: String): CurveLibraryItem? = items.firstOrNull { it.id == id }
    fun canStart(item: CurveLibraryItem): Boolean {
        if (item.sequenceDocument != null) return enableCustomPressureExecution && find(item.id) == item &&
            item.sequenceDocument.firstStepProfile(false) != null
        if(item.customDocument!=null)return enableCustomPressureExecution && find(item.id)==item &&
            CustomCurveAdapter.profile(item.customDocument,false)!=null
        return !item.id.startsWith("draft-") && !AdvancedCurveProfile.isPresetId(item.id) &&
            !CurveSequenceDocument.isSequenceId(item.id) &&
            (item.factoryCurve != null && proof != null)
    }
    fun resolve(id: String, scaleConnected: Boolean, slot: Int = 7): CurveProfile? {
        val item = find(id) ?: return null
        if (item.sequenceDocument != null) return if (enableCustomPressureExecution && slot == 7)
            item.sequenceDocument.firstStepProfile(scaleConnected) else null
        if(item.customDocument!=null)return if(enableCustomPressureExecution && slot==7)
            CustomCurveAdapter.profile(item.customDocument,scaleConnected,slot) else null
        if (item.id.startsWith("draft-") || AdvancedCurveProfile.isPresetId(item.id) || CurveSequenceDocument.isSequenceId(item.id)) return null
        val curve = item.factoryCurve ?: return null
        if (slot !in 1..5 && slot != 7) return null
        return FactoryCurveAdapter.profile(curve, scaleConnected, slot).takeIf { proof?.validated(it) == true }
    }
    fun validated(profile: CurveProfile): Boolean {
        if(profile.id.startsWith("draft-") || AdvancedCurveProfile.isPresetId(profile.id) || CurveSequenceDocument.isSequenceId(profile.id))return profile.scaleMode?.let {
            val resolved = resolve(profile.id, it, profile.parameters.slot)
            if (resolved == profile) true
            else find(profile.id)?.customDocument?.let { doc ->
                doc.isAdvancedMode && resolved != null &&
                    resolved.parameters == profile.parameters &&
                    resolved.id == profile.id &&
                    resolved.scaleMode == profile.scaleMode
            } == true
        } == true
        return proof?.validated(profile) == true
    }
    companion object {
        private fun format(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
        fun categoryName(raw: String): String = when (raw) {
            "dark" -> "深烘"; "medium" -> "中烘"; "light" -> "浅烘"; "super" -> "超萃"; else -> "其它"
        }
    }
}
