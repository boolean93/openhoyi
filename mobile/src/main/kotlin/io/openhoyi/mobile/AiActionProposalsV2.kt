package io.openhoyi.mobile

import org.json.JSONArray
import org.json.JSONObject

/**
 * Codec and data models for v2 AI action proposal cards:
 * - Bean stock adjustment, lifecycle (mark done / restore / soft delete), default bean, preparation
 * - Shot cleanup (delete + optional bean revert)
 * - Custom curve lightweight metadata edit, custom curve/sequence deletion, Home A-D preset slot
 */
internal object AiActionCardV2 {

    data class StockAdjustItem(
        val batchId: String,
        val beanId: String,
        val beanName: String,
        val currentMg: Long,
        val targetMg: Long,
        val reason: String,
        val markDone: Boolean,
        val previousArchived: Boolean,
        val previousStatus: String,
    ) {
        val deltaMg: Long get() = targetMg - currentMg
    }

    data class StockAdjustProposal(
        val items: List<StockAdjustItem>,
    )

    data class BeanLifecycleItem(
        val batchId: String,
        val beanId: String,
        val beanName: String,
        val balanceMg: Long,
        val shotCount: Int,
        val isDefaultBean: Boolean,
        val previousArchived: Boolean,
        val previousStatus: String,
        val previousDeleted: Boolean,
    )

    data class BeanLifecycleProposal(
        val action: String, // "mark_done" | "restore" | "delete"
        val zeroRemaining: Boolean,
        val reason: String?,
        val items: List<BeanLifecycleItem>,
    )

    data class DefaultBeanProposal(
        val clear: Boolean,
        val beanId: String?,
        val beanName: String?,
        val preferredBatchId: String?,
        val doseMg: Long?,
        val previousBeanId: String?,
        val previousBeanName: String?,
        val previousBatchId: String?,
        val previousDoseMg: Long?,
    )

    data class BeanPreparationProposal(
        val clear: Boolean,
        val batchId: String?,
        val beanId: String?,
        val beanName: String?,
        val doseMg: Long?,
        val previousBatchId: String?,
        val previousBeanName: String?,
        val previousDoseMg: Long?,
    )

    data class ShotCleanupItem(
        val shotId: String,
        val curveId: String,
        val curveName: String,
        val startedAtMs: Long,
        val beanName: String?,
        val revertBeans: Boolean,
        val refundableMg: Long,
    )

    data class ShotCleanupProposal(
        val items: List<ShotCleanupItem>,
    )

    data class CurveMetaProposal(
        val curveId: String,
        val beforeName: String,
        val afterName: String,
        val beforeCategory: String?,
        val afterCategory: String?,
        val expectedDocumentJson: String,
    )

    data class CurveDeleteProposal(
        val targetId: String,
        val isSequence: Boolean,
        val name: String,
        val affectedSlots: List<Int>,
        val expectedDocumentJson: String,
    )

    data class PresetSlotProposal(
        val slot: Int,
        val beforeCurveId: String?,
        val beforeCurveName: String?,
        val afterCurveId: String?,
        val afterCurveName: String?,
    )

    const val MAX_STOCK_ITEMS = 10
    const val MAX_LIFECYCLE_ITEMS = 20
    const val MAX_SHOT_CLEANUP_ITEMS = 10

    // ---- Stock Adjust ----

    fun encodeStockAdjust(p: StockAdjustProposal): Pair<String, String> {
        require(p.items.size in 1..MAX_STOCK_ITEMS)
        val itemsArr = JSONArray()
        val baseArr = JSONArray()
        p.items.forEach { it ->
            itemsArr.put(
                JSONObject()
                    .put("batchId", it.batchId)
                    .put("beanId", it.beanId)
                    .put("beanName", it.beanName)
                    .put("currentMg", it.currentMg)
                    .put("targetMg", it.targetMg)
                    .put("reason", it.reason)
                    .put("markDone", it.markDone),
            )
            baseArr.put(
                JSONObject()
                    .put("batchId", it.batchId)
                    .put("balanceMg", it.currentMg)
                    .put("archived", it.previousArchived)
                    .put("storageStatus", it.previousStatus),
            )
        }
        return JSONObject().put("items", itemsArr).toString() to JSONObject().put("before", baseArr).toString()
    }

    fun decodeStockAdjust(p: JSONObject, b: JSONObject?): StockAdjustProposal {
        require(p.keys().asSequence().toSet() == setOf("items") && b != null)
        require(b.keys().asSequence().toSet() == setOf("before"))
        val arr = p.getJSONArray("items")
        val baseArr = b.getJSONArray("before")
        require(arr.length() in 1..MAX_STOCK_ITEMS && arr.length() == baseArr.length())
        val seen = mutableSetOf<String>()
        val items = (0 until arr.length()).map { idx ->
            val o = arr.getJSONObject(idx)
            val bo = baseArr.getJSONObject(idx)
            val batchId = reqString(o, "batchId", 256)
            require(seen.add(batchId)) { "Duplicate batchId" }
            require(reqString(bo, "batchId", 256) == batchId)
            val currentMg = reqLong(o, "currentMg").also { require(it >= 0L) }
            require(reqLong(bo, "balanceMg") == currentMg)
            val targetMg = reqLong(o, "targetMg").also { require(it in 0L..100_000_000L) }
            val reason = reqString(o, "reason", 300)
            val markDone = o.getBoolean("markDone")
            StockAdjustItem(
                batchId = batchId,
                beanId = reqString(o, "beanId", 256),
                beanName = reqString(o, "beanName", 200),
                currentMg = currentMg,
                targetMg = targetMg,
                reason = reason,
                markDone = markDone,
                previousArchived = bo.getBoolean("archived"),
                previousStatus = reqString(bo, "storageStatus", 16),
            )
        }
        return StockAdjustProposal(items)
    }

    // ---- Bean Lifecycle ----

    fun encodeBeanLifecycle(p: BeanLifecycleProposal): Pair<String, String> {
        require(p.action in setOf("mark_done", "restore", "delete"))
        require(p.items.size in 1..MAX_LIFECYCLE_ITEMS)
        val itemsArr = JSONArray()
        val baseArr = JSONArray()
        p.items.forEach { it ->
            itemsArr.put(
                JSONObject()
                    .put("batchId", it.batchId)
                    .put("beanId", it.beanId)
                    .put("beanName", it.beanName)
                    .put("balanceMg", it.balanceMg)
                    .put("shotCount", it.shotCount)
                    .put("isDefaultBean", it.isDefaultBean),
            )
            baseArr.put(
                JSONObject()
                    .put("batchId", it.batchId)
                    .put("balanceMg", it.balanceMg)
                    .put("archived", it.previousArchived)
                    .put("storageStatus", it.previousStatus)
                    .put("deleted", it.previousDeleted),
            )
        }
        val payload = JSONObject()
            .put("action", p.action)
            .put("zeroRemaining", p.zeroRemaining)
            .put("reason", p.reason ?: JSONObject.NULL)
            .put("items", itemsArr)
        return payload.toString() to JSONObject().put("before", baseArr).toString()
    }

    fun decodeBeanLifecycle(expectedAction: String, p: JSONObject, b: JSONObject?): BeanLifecycleProposal {
        require(p.keys().asSequence().toSet() == setOf("action", "zeroRemaining", "reason", "items") && b != null)
        require(b.keys().asSequence().toSet() == setOf("before"))
        val action = reqString(p, "action", 32)
        require(action == expectedAction)
        val zeroRemaining = p.getBoolean("zeroRemaining")
        val reason = optString(p, "reason", 300)
        val arr = p.getJSONArray("items")
        val baseArr = b.getJSONArray("before")
        require(arr.length() in 1..MAX_LIFECYCLE_ITEMS && arr.length() == baseArr.length())
        val seen = mutableSetOf<String>()
        val items = (0 until arr.length()).map { idx ->
            val o = arr.getJSONObject(idx)
            val bo = baseArr.getJSONObject(idx)
            val batchId = reqString(o, "batchId", 256)
            require(seen.add(batchId))
            require(reqString(bo, "batchId", 256) == batchId)
            val balanceMg = reqLong(o, "balanceMg").also { require(it >= 0L) }
            require(reqLong(bo, "balanceMg") == balanceMg)
            val shotCount = reqLong(o, "shotCount").also { require(it in 0L..1_000_000L) }.toInt()
            BeanLifecycleItem(
                batchId = batchId,
                beanId = reqString(o, "beanId", 256),
                beanName = reqString(o, "beanName", 200),
                balanceMg = balanceMg,
                shotCount = shotCount,
                isDefaultBean = o.getBoolean("isDefaultBean"),
                previousArchived = bo.getBoolean("archived"),
                previousStatus = reqString(bo, "storageStatus", 16),
                previousDeleted = bo.getBoolean("deleted"),
            )
        }
        return BeanLifecycleProposal(action, zeroRemaining, reason, items)
    }

    // ---- Default Bean ----

    fun encodeDefaultBean(p: DefaultBeanProposal): Pair<String, String> {
        val payload = JSONObject()
            .put("clear", p.clear)
            .put("beanId", p.beanId ?: JSONObject.NULL)
            .put("beanName", p.beanName ?: JSONObject.NULL)
            .put("preferredBatchId", p.preferredBatchId ?: JSONObject.NULL)
            .put("doseMg", p.doseMg ?: JSONObject.NULL)
        val baseline = JSONObject()
            .put("beanId", p.previousBeanId ?: JSONObject.NULL)
            .put("beanName", p.previousBeanName ?: JSONObject.NULL)
            .put("preferredBatchId", p.previousBatchId ?: JSONObject.NULL)
            .put("doseMg", p.previousDoseMg ?: JSONObject.NULL)
        return payload.toString() to baseline.toString()
    }

    fun decodeDefaultBean(p: JSONObject, b: JSONObject?): DefaultBeanProposal {
        require(b != null)
        require(p.keys().asSequence().toSet() == setOf("clear", "beanId", "beanName", "preferredBatchId", "doseMg"))
        require(b.keys().asSequence().toSet() == setOf("beanId", "beanName", "preferredBatchId", "doseMg"))
        val clear = p.getBoolean("clear")
        val beanId = optString(p, "beanId", 256)
        val beanName = optString(p, "beanName", 200)
        val preferredBatchId = optString(p, "preferredBatchId", 256)
        val doseMg = optLong(p, "doseMg")?.also { require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) }
        if (clear) require(beanId == null) else require(!beanId.isNullOrBlank() && !beanName.isNullOrBlank())
        return DefaultBeanProposal(
            clear = clear,
            beanId = beanId,
            beanName = beanName,
            preferredBatchId = preferredBatchId,
            doseMg = doseMg,
            previousBeanId = optString(b, "beanId", 256),
            previousBeanName = optString(b, "beanName", 200),
            previousBatchId = optString(b, "preferredBatchId", 256),
            previousDoseMg = optLong(b, "doseMg")?.also { require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) },
        )
    }

    // ---- Bean Preparation ----

    fun encodeBeanPreparation(p: BeanPreparationProposal): Pair<String, String> {
        val payload = JSONObject()
            .put("clear", p.clear)
            .put("batchId", p.batchId ?: JSONObject.NULL)
            .put("beanId", p.beanId ?: JSONObject.NULL)
            .put("beanName", p.beanName ?: JSONObject.NULL)
            .put("doseMg", p.doseMg ?: JSONObject.NULL)
        val baseline = JSONObject()
            .put("batchId", p.previousBatchId ?: JSONObject.NULL)
            .put("beanName", p.previousBeanName ?: JSONObject.NULL)
            .put("doseMg", p.previousDoseMg ?: JSONObject.NULL)
        return payload.toString() to baseline.toString()
    }

    fun decodeBeanPreparation(p: JSONObject, b: JSONObject?): BeanPreparationProposal {
        require(b != null)
        require(p.keys().asSequence().toSet() == setOf("clear", "batchId", "beanId", "beanName", "doseMg"))
        require(b.keys().asSequence().toSet() == setOf("batchId", "beanName", "doseMg"))
        val clear = p.getBoolean("clear")
        val batchId = optString(p, "batchId", 256)
        val beanId = optString(p, "beanId", 256)
        val beanName = optString(p, "beanName", 200)
        val doseMg = optLong(p, "doseMg")?.also { require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) }
        if (clear) require(batchId == null) else require(!batchId.isNullOrBlank() && !beanId.isNullOrBlank() && !beanName.isNullOrBlank() && doseMg != null)
        return BeanPreparationProposal(
            clear = clear,
            batchId = batchId,
            beanId = beanId,
            beanName = beanName,
            doseMg = doseMg,
            previousBatchId = optString(b, "batchId", 256),
            previousBeanName = optString(b, "beanName", 200),
            previousDoseMg = optLong(b, "doseMg")?.also { require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) },
        )
    }

    // ---- Shot Cleanup ----

    fun encodeShotCleanup(p: ShotCleanupProposal): Pair<String, String> {
        require(p.items.size in 1..MAX_SHOT_CLEANUP_ITEMS)
        val arr = JSONArray()
        val base = JSONArray()
        p.items.forEach { it ->
            arr.put(
                JSONObject()
                    .put("shotId", it.shotId)
                    .put("curveId", it.curveId)
                    .put("curveName", it.curveName)
                    .put("startedAtMs", it.startedAtMs)
                    .put("beanName", it.beanName ?: JSONObject.NULL)
                    .put("revertBeans", it.revertBeans)
                    .put("refundableMg", it.refundableMg),
            )
            base.put(
                JSONObject()
                    .put("shotId", it.shotId)
                    .put("refundableMg", it.refundableMg),
            )
        }
        return JSONObject().put("items", arr).toString() to JSONObject().put("before", base).toString()
    }

    fun decodeShotCleanup(p: JSONObject, b: JSONObject?): ShotCleanupProposal {
        require(b != null && p.keys().asSequence().toSet() == setOf("items") && b.keys().asSequence().toSet() == setOf("before"))
        val arr = p.getJSONArray("items")
        val base = b.getJSONArray("before")
        require(arr.length() in 1..MAX_SHOT_CLEANUP_ITEMS && arr.length() == base.length())
        val seen = mutableSetOf<String>()
        val items = (0 until arr.length()).map { idx ->
            val o = arr.getJSONObject(idx)
            val bo = base.getJSONObject(idx)
            val shotId = reqString(o, "shotId", 64).also { require(AiExtractionSamples.validId(it)) }
            require(seen.add(shotId) && reqString(bo, "shotId", 64) == shotId)
            val refundableMg = reqLong(o, "refundableMg").also { require(it >= 0L) }
            require(reqLong(bo, "refundableMg") == refundableMg)
            ShotCleanupItem(
                shotId = shotId,
                curveId = reqString(o, "curveId", 256),
                curveName = reqString(o, "curveName", 200),
                startedAtMs = reqLong(o, "startedAtMs").also { require(it >= 0L) },
                beanName = optString(o, "beanName", 200),
                revertBeans = o.getBoolean("revertBeans"),
                refundableMg = refundableMg,
            )
        }
        return ShotCleanupProposal(items)
    }

    // ---- Curve Meta ----

    fun encodeCurveMeta(p: CurveMetaProposal): Pair<String, String> {
        val payload = JSONObject()
            .put("curveId", p.curveId)
            .put("afterName", p.afterName)
            .put("afterCategory", p.afterCategory ?: JSONObject.NULL)
        val baseline = JSONObject()
            .put("beforeName", p.beforeName)
            .put("beforeCategory", p.beforeCategory ?: JSONObject.NULL)
            .put("expectedDocument", p.expectedDocumentJson)
        return payload.toString() to baseline.toString()
    }

    fun decodeCurveMeta(p: JSONObject, b: JSONObject?): CurveMetaProposal {
        require(b != null)
        require(p.keys().asSequence().toSet() == setOf("curveId", "afterName", "afterCategory"))
        require(b.keys().asSequence().toSet() == setOf("beforeName", "beforeCategory", "expectedDocument"))
        val curveId = reqString(p, "curveId", 80).also { require(AiCurveDetail.validId(it)) }
        val afterName = reqString(p, "afterName", 100).also { require(AiActionCard.isSafeSingleLine(it, 100)) }
        val afterCategory = optString(p, "afterCategory", 40)?.also { require(it in CustomCurveDocument.ALLOWED_CATEGORIES) }
        val beforeName = reqString(b, "beforeName", 100)
        val beforeCategory = optString(b, "beforeCategory", 40)
        val expectedDoc = reqString(b, "expectedDocument", 32768)
        require(CustomCurveDocument.decode(expectedDoc).id == curveId)
        require(beforeName != afterName || beforeCategory != afterCategory)
        return CurveMetaProposal(curveId, beforeName, afterName, beforeCategory, afterCategory, expectedDoc)
    }

    // ---- Curve / Sequence Delete ----

    fun encodeCurveDelete(p: CurveDeleteProposal): Pair<String, String> {
        val slotsArr = JSONArray().apply { p.affectedSlots.forEach { put(it) } }
        val payload = JSONObject()
            .put("targetId", p.targetId)
            .put("isSequence", p.isSequence)
            .put("name", p.name)
            .put("affectedSlots", slotsArr)
        val baseline = JSONObject()
            .put("expectedDocument", p.expectedDocumentJson)
        return payload.toString() to baseline.toString()
    }

    fun decodeCurveDelete(p: JSONObject, b: JSONObject?): CurveDeleteProposal {
        require(b != null)
        require(p.keys().asSequence().toSet() == setOf("targetId", "isSequence", "name", "affectedSlots"))
        require(b.keys().asSequence().toSet() == setOf("expectedDocument"))
        val targetId = reqString(p, "targetId", 80)
        val isSequence = p.getBoolean("isSequence")
        if (isSequence) require(CurveSequenceDocument.isUserId(targetId))
        else require(AiCurveDetail.validId(targetId))
        val name = reqString(p, "name", 120)
        val slotsArr = p.getJSONArray("affectedSlots")
        val slots = (0 until slotsArr.length()).map { idx ->
            slotsArr.getInt(idx).also { require(it in PresetSlots.userFacing) }
        }.distinct().sorted()
        val expectedDoc = reqString(b, "expectedDocument", 32768)
        if (isSequence) require(CurveSequenceDocument.decode(expectedDoc).id == targetId)
        else require(CustomCurveDocument.decode(expectedDoc).id == targetId)
        return CurveDeleteProposal(targetId, isSequence, name, slots, expectedDoc)
    }

    // ---- Home Preset Slot ----

    fun encodePresetSlot(p: PresetSlotProposal): Pair<String, String> {
        require(p.slot in PresetSlots.userFacing)
        val payload = JSONObject()
            .put("slot", p.slot)
            .put("afterCurveId", p.afterCurveId ?: JSONObject.NULL)
            .put("afterCurveName", p.afterCurveName ?: JSONObject.NULL)
        val baseline = JSONObject()
            .put("beforeCurveId", p.beforeCurveId ?: JSONObject.NULL)
            .put("beforeCurveName", p.beforeCurveName ?: JSONObject.NULL)
        return payload.toString() to baseline.toString()
    }

    fun decodePresetSlot(p: JSONObject, b: JSONObject?): PresetSlotProposal {
        require(b != null)
        require(p.keys().asSequence().toSet() == setOf("slot", "afterCurveId", "afterCurveName"))
        require(b.keys().asSequence().toSet() == setOf("beforeCurveId", "beforeCurveName"))
        val slot = reqLong(p, "slot").also { require(it in 1L..4L) }.toInt()
        val afterId = optString(p, "afterCurveId", 80)
        val afterName = optString(p, "afterCurveName", 120)
        val beforeId = optString(b, "beforeCurveId", 80)
        val beforeName = optString(b, "beforeCurveName", 120)
        require(beforeId != afterId)
        return PresetSlotProposal(slot, beforeId, beforeName, afterId, afterName)
    }

    // ---- Helpers ----

    private fun reqString(o: JSONObject, key: String, maxLen: Int): String {
        require(o.has(key) && !o.isNull(key)) { "$key required" }
        val raw = o.get(key)
        require(raw is String && raw.isNotBlank() && raw.length <= maxLen) { "Invalid $key" }
        return raw
    }

    private fun optString(o: JSONObject, key: String, maxLen: Int): String? {
        if (!o.has(key) || o.isNull(key)) return null
        val raw = o.get(key)
        require(raw is String && raw.length <= maxLen) { "Invalid $key" }
        return raw.takeIf { it.isNotEmpty() }
    }

    private fun reqLong(o: JSONObject, key: String): Long {
        require(o.has(key) && !o.isNull(key)) { "$key required" }
        val raw = o.get(key)
        require(raw is Int || raw is Long) { "$key must be integer" }
        return (raw as Number).toLong()
    }

    private fun optLong(o: JSONObject, key: String): Long? {
        if (!o.has(key) || o.isNull(key)) return null
        val raw = o.get(key)
        require(raw is Int || raw is Long) { "$key must be integer" }
        return (raw as Number).toLong()
    }
}
