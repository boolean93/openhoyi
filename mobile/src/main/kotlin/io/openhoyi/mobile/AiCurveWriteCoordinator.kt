package io.openhoyi.mobile

import org.json.JSONObject
import io.openhoyi.protocol.CustomCurveStartPolicy
import io.openhoyi.protocol.CustomPressureStartPolicy
import java.util.UUID

/** A proposal is data, never authority. Only native UI calls confirm; not a provider tool. */
internal class AiCurveWriteCoordinator(
    private val store: CustomCurveStore,
    private val resolveFactory: (String) -> CurveLibraryItem? = { null },
    private val permitted: (String) -> Boolean = { true },
) {
    data class Epoch(val session: String, val credential: Long)
    class Proposal internal constructor(
        val token: String,
        val epoch: Epoch,
        val operation: String,
        private val beforeJson: String?,
        private val afterJson: String,
        internal val revision: Long,
        private val factorySourceJson: String? = null,
    ) {
        // Decode copies on every access so no caller can mutate the authorized snapshot's lists.
        val factorySource: AiCurveCard? get() = factorySourceJson?.let { AiCurveCard.decode(JSONObject(it)) }
        val before: CustomCurveDocument? get() = beforeJson?.let(CustomCurveDocument::decode)
        val after: CustomCurveDocument get() = CustomCurveDocument.decode(afterJson)
    }
    private var pending: Proposal? = null
    @Synchronized fun pending(epoch: Epoch): Proposal? = pending?.takeIf { it.epoch == epoch }
    @Synchronized fun cancel() { pending = null }
    @Synchronized fun readDocument(id: String): CustomCurveDocument? {
        if (!AiCurveDetail.validId(id)) return null
        val document = store.aiWriteSnapshot(id).second?.takeIf { it.isEditable } ?: return null
        return CustomCurveDocument.decode(document.encode())
    }

    /** Exact schema: operation + curve (normal document excluding id), and targetId only for replace. */
    @Synchronized fun propose(arguments: String, epoch: Epoch): Proposal {
        check(pending == null) { "A proposal is already awaiting confirmation" }
        require(arguments.toByteArray(Charsets.UTF_8).size <= MAX_ARGUMENT_BYTES)
        val root = CurveDocumentJson.objectFrom(arguments)
        val operation = CurveDocumentJson.string(root, "operation")
        require(operation in setOf("create", "replace", "copy_from_factory"))
        CurveDocumentJson.keys(root, setOf("operation", "curve") + when (operation) { "replace" -> setOf("targetId"); "copy_from_factory" -> setOf("sourceId"); else -> emptySet() })
        val target = if (operation == "replace") CurveDocumentJson.string(root, "targetId") else null
        val (revision, before) = store.aiWriteSnapshot(target)
        if (operation == "replace") {
            require(target?.startsWith("draft-") == true)
            require(before != null && before.id == target && before.isEditable) { "Editable custom curve required" }
        }
        val curve = root.get("curve")
        require(curve is JSONObject && !curve.has("id"))
        val factory = if (operation == "copy_from_factory") {
            val sourceId = CurveDocumentJson.string(root, "sourceId")
            require(AiCurveDetail.validFactoryId(sourceId) || AiCurveDetail.validAdvancedPresetId(sourceId)) {
                "Invalid sourceId: expected factory-v3-001..100 or adv-preset-*"
            }
            val item = requireNotNull(resolveFactory(sourceId)) { "Source curve not found: $sourceId" }
            val isFactory = AiCurveDetail.validFactoryId(sourceId) && item.id == sourceId && item.factoryCurve != null && item.customDocument == null
            val isAdvancedPreset = AiCurveDetail.validAdvancedPresetId(sourceId) && item.id == sourceId && item.isBuiltInAdvancedPreset
            require(isFactory || isAdvancedPreset) { "Unsupported copy source: $sourceId" }
            AiCurveCard.recommendation(item)
        } else null
        val id = target ?: CustomCurveDocument.newId()
        val after = decodeProposalDocument(curve, id)
        require(after.isEditable)
        if (operation == "replace" && before != null && before.isAdvancedMode && !after.isAdvancedMode) {
            throw IllegalArgumentException(
                "Cannot overwrite advanced curve (schema 4) with a legacy curve payload without advancedProfile; " +
                    "preserve schema 4 advancedProfile or use propose_curve_meta for rename/category."
            )
        }
        if (after.isAdvancedMode) {
            val advanced = requireNotNull(after.advancedProfile)
            advanced.validate()
            require(listOf(false, true).all { scale ->
                CustomCurveAdapter.profile(after, scale)?.let { profile ->
                    advanced.permitsHotSwitchParameters(after.temperatureC, profile.parameters)
                } == true
            }) { "Advanced curve cannot be executed safely" }
        } else {
            require(listOf(false, true).all { scale -> CustomCurveAdapter.profile(after, scale)?.let {
                if (after.configuration == null) CustomPressureStartPolicy.permits(it.parameters)
                else CustomCurveStartPolicy.permits(it.parameters)
            } == true }) { "Curve cannot be executed safely" }
        }
        require(after.name.none { Character.isISOControl(it) || Character.getType(it) in setOf(Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt()) }) { "Unsafe curve name" }
        val baseline = before?.encode() ?: factory?.let { CustomCurveDocument.fromLibraryItem(it.item, id).encode() }
        return Proposal(UUID.randomUUID().toString(), epoch, operation, baseline, after.encode(), revision, factory?.encode()?.toString())
            .also { pending = it }
    }

    /** One use even on IO failure. Never persisted, replayed, or callable via model tool arguments. */
    @Synchronized fun confirm(token: String, epoch: Epoch): CustomCurveDocument {
        val proposal = pending
        pending = null
        check(proposal != null && proposal.token == token && proposal.epoch == epoch) { "Confirmation expired" }
        val after = proposal.after
        check(proposal.factorySource == null) { "Factory copies must be reviewed in the editor" }
        store.saveAiConfirmed(after, proposal.before, proposal.revision) { proposal.before == null || permitted(after.id) }
        return after
    }
    companion object {
        const val MAX_ARGUMENT_BYTES = 16 * 1024
        private val SCHEMA4_REQUIRED_KEYS = setOf("schema", "kind", "name", "temperatureC", "advancedProfile")
        private val SCHEMA4_ALLOWED_KEYS = SCHEMA4_REQUIRED_KEYS + setOf(
            "category", "targetHundredthsGram", "controlMode", "stages", "totalWaterLimitMl",
        )
        private val ADVANCED_PROFILE_ALLOWED_KEYS = setOf("stages", "compensationHundredthsGram")
        private val ADVANCED_STAGE_REQUIRED_KEYS = setOf("action", "targetTenths", "exitType", "exitValue")
        private val ADVANCED_STAGE_ALLOWED_KEYS = ADVANCED_STAGE_REQUIRED_KEYS + setOf(
            "name", "secondaryExitType", "secondaryExitValue", "safetyTimeoutSeconds", "safetyWaterMl",
        )

        /**
         * Decodes a proposal `curve` payload (without `id`). For schema 4 advanced curves, allows
         * callers to omit redundant legacy compatibility fields (`stages`, `controlMode`,
         * `targetHundredthsGram`, `totalWaterLimitMl`), optional `compensationHundredthsGram`
         * (default 0), and optional stage `name` (default ""), deriving canonical values directly
         * from `advancedProfile` while still enforcing strict key whitelists and domain validation.
         */
        internal fun decodeProposalDocument(curve: JSONObject, id: String): CustomCurveDocument {
            val schema = CurveDocumentJson.number(curve, "schema")
            if (schema != 4) {
                return CustomCurveDocument.decode(JSONObject(curve.toString()).put("id", id).toString())
            }
            val keys = curve.keys().asSequence().toSet()
            require(keys.containsAll(SCHEMA4_REQUIRED_KEYS) && keys.all { it in SCHEMA4_ALLOWED_KEYS }) {
                "Unexpected schema 4 curve keys"
            }
            require(CurveDocumentJson.string(curve, "kind") == "openhoyi.local-curve") { "Unsupported curve kind" }
            val name = CurveDocumentJson.string(curve, "name")
            val temperatureC = CurveDocumentJson.number(curve, "temperatureC")
            val category = if (curve.has("category") && !curve.isNull("category")) {
                CurveDocumentJson.string(curve, "category")
            } else null
            if (curve.has("controlMode") && !curve.isNull("controlMode")) {
                val cm = CurveDocumentJson.string(curve, "controlMode")
                require(cm == "pressure" || cm == "flow") { "Unsupported schema 4 controlMode: $cm" }
            }
            if (curve.has("targetHundredthsGram") && !curve.isNull("targetHundredthsGram")) {
                CurveDocumentJson.number(curve, "targetHundredthsGram")
            }
            if (curve.has("totalWaterLimitMl") && !curve.isNull("totalWaterLimitMl")) {
                CurveDocumentJson.number(curve, "totalWaterLimitMl")
            }
            if (curve.has("stages") && !curve.isNull("stages")) {
                val legacyArr = curve.getJSONArray("stages")
                require(legacyArr.length() in 1..4) { "Legacy summary stages must have 1..4 items" }
            }
            val rawProfile = curve.get("advancedProfile")
            require(rawProfile is JSONObject) { "advancedProfile must be an object" }
            val profileKeys = rawProfile.keys().asSequence().toSet()
            require("stages" in profileKeys && profileKeys.all { it in ADVANCED_PROFILE_ALLOWED_KEYS }) {
                "Unexpected advancedProfile keys"
            }
            val normalizedProfile = JSONObject()
                .put(
                    "compensationHundredthsGram",
                    if (rawProfile.has("compensationHundredthsGram") && !rawProfile.isNull("compensationHundredthsGram")) {
                        CurveDocumentJson.number(rawProfile, "compensationHundredthsGram")
                    } else 0,
                )
            val rawStages = rawProfile.get("stages")
            require(rawStages is org.json.JSONArray && rawStages.length() in 1..AdvancedCurveProfile.MAX_STAGES) {
                "Advanced stage count out of range (1..${AdvancedCurveProfile.MAX_STAGES})"
            }
            val normalizedStages = org.json.JSONArray()
            for (i in 0 until rawStages.length()) {
                val st = rawStages.get(i)
                require(st is JSONObject) { "Stage ${i + 1} must be an object" }
                val stKeys = st.keys().asSequence().toSet()
                require(stKeys.containsAll(ADVANCED_STAGE_REQUIRED_KEYS) && stKeys.all { it in ADVANCED_STAGE_ALLOWED_KEYS }) {
                    "Unexpected keys in advanced stage ${i + 1}"
                }
                val item = JSONObject()
                    .put(
                        "name",
                        if (st.has("name") && !st.isNull("name")) CurveDocumentJson.string(st, "name") else "",
                    )
                    .put("action", CurveDocumentJson.string(st, "action"))
                    .put("targetTenths", CurveDocumentJson.number(st, "targetTenths"))
                    .put("exitType", CurveDocumentJson.string(st, "exitType"))
                    .put("exitValue", CurveDocumentJson.number(st, "exitValue"))
                if (st.has("secondaryExitType") && !st.isNull("secondaryExitType")) {
                    item.put("secondaryExitType", CurveDocumentJson.string(st, "secondaryExitType"))
                }
                if (st.has("secondaryExitValue") && !st.isNull("secondaryExitValue")) {
                    item.put("secondaryExitValue", CurveDocumentJson.number(st, "secondaryExitValue"))
                }
                if (st.has("safetyTimeoutSeconds") && !st.isNull("safetyTimeoutSeconds")) {
                    item.put("safetyTimeoutSeconds", CurveDocumentJson.number(st, "safetyTimeoutSeconds"))
                }
                if (st.has("safetyWaterMl") && !st.isNull("safetyWaterMl")) {
                    item.put("safetyWaterMl", CurveDocumentJson.number(st, "safetyWaterMl"))
                }
                normalizedStages.put(item)
            }
            normalizedProfile.put("stages", normalizedStages)
            val advanced = AdvancedCurveProfile.fromJson(normalizedProfile)
            return CustomCurveDocument(
                id = id,
                name = name,
                temperatureC = temperatureC,
                targetHundredthsGram = advanced.finalTargetWeightHundredthsGram,
                controlMode = if (advanced.hasFlow && !advanced.hasPressure) {
                    CustomCurveDocument.ControlMode.FLOW
                } else CustomCurveDocument.ControlMode.PRESSURE,
                stages = advanced.legacySummaryStages(),
                totalWaterLimitMl = advanced.totalSafetyWaterBudgetMl,
                configuration = null,
                category = category,
                advancedProfile = advanced,
            ).also { it.validate() }
        }
    }
}

/** Complete native before/after recipe, including inactive slots; no model-authored summary. */
internal object AiCurveWritePresentation {
    fun recipe(document: CustomCurveDocument, english: Boolean): String = buildString {
        fun row(en: String, zh: String, value: Any?) { append(if (english) en else zh).append(": ").append(value).append('\n') }
        row("Name", "名称", document.name.map { if (Character.isISOControl(it) || Character.getType(it) in setOf(Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt())) "\\u%04X".format(it.code) else it.toString() }.joinToString(""))
        row("ID", "ID", document.id)
        row("Temperature", "温度", "${document.temperatureC} °C")
        val advanced = document.advancedProfile
        if (advanced != null) {
            row("Mode", "模式", if (english) "Advanced (weight-first)" else "高级模式（液重优先）")
            val finalTarget = advanced.finalTargetWeightHundredthsGram
            row("Weight target (0 = off)", "目标重量（0 = 关闭）", "${CurveDraftNumber.format(finalTarget, 2)} g")
            row("Weight compensation", "重量补偿", "${CurveDraftNumber.format(advanced.compensationHundredthsGram, 2)} g")
            row("Safety water budget", "安全总水量上限", "${advanced.totalSafetyWaterBudgetMl} mL")
            row("Stages", "阶段数", advanced.stages.size)
            advanced.stages.forEachIndexed { index, stage ->
                val summary = formatAdvancedStage(stage, english)
                val title = if (stage.name.isNotBlank()) " (${stage.name})" else ""
                row("Stage ${index + 1}$title", "第 ${index + 1} 段$title", summary)
            }
            return@buildString
        }
        row("Weight target (0 = off)", "目标重量（0 = 关闭）", "${CurveDraftNumber.format(document.targetHundredthsGram, 2)} g")
        row("Control mode", "控制模式", if (document.controlMode == CustomCurveDocument.ControlMode.FLOW) { if (english) "Variable flow" else "变流量" } else { if (english) "Variable pressure" else "变压" })
        row("Active stages", "启用段数", document.stages.size)
        row("Water ceiling", "总水量上限", document.totalWaterLimitMl?.let { "$it ml" } ?: if (english) "stage sum (${CurveDraftNumber.format(document.assignedWaterTenthsMl, 1)} ml)" else "按分段合计（${CurveDraftNumber.format(document.assignedWaterTenthsMl, 1)} ml）")
        val c = document.configuration ?: CustomCurveDocument.Configuration()
        row("Pressure logic", "压力逻辑", if (c.variableFlowLogic) { if (c.pressureLogic) "Hs" else "Ls" } else if (english) { if (c.pressureLogic) "Follow" else "Constant pressure" } else { if (c.pressureLogic) "跟随" else "恒压" })
        row("Variable flow logic", "变流量逻辑", if (english) { if (c.variableFlowLogic) "On" else "Off" } else { if (c.variableFlowLogic) "开启" else "关闭" })
        row("First stage flow mode", "首段流量模式", if (english) { if (c.firstSegmentFlowMode) "On" else "Off" } else { if (c.firstSegmentFlowMode) "开启" else "关闭" })
        row("Preinfusion", "预浸时间", "${c.preinfusionSeconds} s")
        row("First stage duration", "首段时间", "${c.firstDurationSeconds} s")
        row("Weight compensation", "重量补偿", "${CurveDraftNumber.format(c.compensationHundredthsGram, 2)} g")
        document.allStages.forEachIndexed { index, stage ->
            val active = index < document.stages.size
            val unit = if (c.variableFlowLogic && (index > 0 || c.firstSegmentFlowMode)) "ml/s" else "bar"
            val value = if (!active && document.configuration == null) {
                if (english) "no stored parameters" else "无已存参数"
            } else "${CurveDraftNumber.format(stage.target, 1)} $unit; ${CurveDraftNumber.format(stage.waterTenthsMl, 1)} ml"
            row("Stage ${index + 1} (${if (active) "active" else "inactive"})", "第 ${index + 1} 段（${if (active) "启用" else "停用"}）", value)
        }
    }

    internal fun formatAdvancedStage(stage: AdvancedCurveProfile.Stage, english: Boolean): String {
        val actionText = when (stage.action) {
            AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT ->
                "${if (english) "Constant pressure" else "恒压"} ${CurveDraftNumber.format(stage.targetTenths, 1)} bar"
            AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW ->
                "${if (english) "Follow pressure" else "跟随压"} ${CurveDraftNumber.format(stage.targetTenths, 1)} bar"
            AdvancedCurveProfile.StageAction.FLOW ->
                "${if (english) "Flow" else "控流"} ${CurveDraftNumber.format(stage.targetTenths, 1)} mL/s"
            AdvancedCurveProfile.StageAction.BLOOM ->
                if (english) "Bloom (pump off)" else "闷蒸（停泵）"
        }
        fun formatCond(type: AdvancedCurveProfile.ExitConditionType, value: Int): String = when (type) {
            AdvancedCurveProfile.ExitConditionType.WEIGHT ->
                "${if (english) "at" else "达"} ${CurveDraftNumber.format(value, 2)} g"
            AdvancedCurveProfile.ExitConditionType.TIME ->
                "$value s"
            AdvancedCurveProfile.ExitConditionType.WATER ->
                "${CurveDraftNumber.format(value, 1)} mL"
            AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER ->
                "${if (english) "pressure" else "压力"} ≥ ${CurveDraftNumber.format(value, 1)} bar"
            AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER ->
                "${if (english) "pressure" else "压力"} ≤ ${CurveDraftNumber.format(value, 1)} bar"
            AdvancedCurveProfile.ExitConditionType.FLOW_OVER ->
                "${if (english) "flow" else "流速"} ≥ ${CurveDraftNumber.format(value, 1)} mL/s"
            AdvancedCurveProfile.ExitConditionType.FLOW_UNDER ->
                "${if (english) "flow" else "流速"} ≤ ${CurveDraftNumber.format(value, 1)} mL/s"
        }
        val exitText = buildString {
            append(formatCond(stage.exitType, stage.exitValue))
            stage.secondaryExitCondition?.let { sec ->
                append(if (english) " or " else " 或 ")
                append(formatCond(sec.type, sec.value))
            }
        }
        val guards = buildList {
            stage.safetyTimeoutSeconds?.let { add(if (english) "max ${it}s" else "超时 ${it}s") }
            stage.safetyWaterMl?.let { add(if (english) "max ${it}mL" else "限水 ${it}mL") }
        }
        val guardSuffix = if (guards.isEmpty()) "" else " [${guards.joinToString(", ")}]"
        return "$actionText · $exitText$guardSuffix"
    }
}
