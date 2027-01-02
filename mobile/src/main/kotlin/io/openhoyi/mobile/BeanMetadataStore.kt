package io.openhoyi.mobile

import io.openhoyi.bean.BeanBatch
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Durable per-bean & per-batch metadata sidecar (schema v1/v2/v3), kept separate from the
 * immutable BeanInventory binary event ledger so existing inventories stay fully compatible.
 */
internal class BeanMetadataStore(
    private val storage: Storage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    enum class BeanPhase {
        UNKNOWN,
        RESTING,
        PEAK,
        DECLINE,
        FROZEN,
        CHILLED,
        TRANSIT,
        DONE,
    }

    data class BeanPhaseInfo(
        val phase: BeanPhase,
        val daysSinceRoast: Int? = null,
        val daysRemainingInPhase: Int? = null,
        val daysPastPeak: Int? = null,
        val restDays: Int? = null,
        val peakDays: Int? = null,
    )

    data class BeanCostInfo(
        val priceCents: Long,
        val currency: String,
        val pricePerGramCents: Double,
        val costPerCupCents: Double?,
        val doseMg: Long?,
    ) {
        val pricePerGramYuan: Double get() = pricePerGramCents / 100.0
        val costPerCupYuan: Double? get() = costPerCupCents?.div(100.0)
    }

    data class Metadata(
        val flavorNotes: String = "",
        val displayName: String = "",
        val defaultCurveId: String = "",
        val defaultDoseMg: Long? = null,
        val lastGrind: String = "",
        // v3 extended specialty coffee archive fields
        val roaster: String = "",
        val country: String = "",
        val region: String = "",
        val farm: String = "",
        val process: String = "",
        val variety: String = "",
        val altitude: String = "",
        val roastLevel: String = "",
        val agtron: Int? = null,
        val restDays: Int? = null,
        val peakDays: Int? = null,
        val brewStyle: String = "",
        val rating: Int? = null,
        val brewNotes: String = "",
        val pinned: Boolean = false,
        val updatedAt: Map<String, Long> = emptyMap(),
    ) {
        fun isEmpty(): Boolean = flavorNotes.isEmpty() && displayName.isEmpty() &&
            defaultCurveId.isEmpty() && defaultDoseMg == null && lastGrind.isEmpty() &&
            isV2Only()

        fun isV1Only(): Boolean = displayName.isEmpty() && defaultCurveId.isEmpty() &&
            defaultDoseMg == null && lastGrind.isEmpty() && isV2Only()

        fun isV2Only(): Boolean = roaster.isEmpty() && country.isEmpty() && region.isEmpty() &&
            farm.isEmpty() && process.isEmpty() && variety.isEmpty() && altitude.isEmpty() &&
            roastLevel.isEmpty() && agtron == null && restDays == null && peakDays == null &&
            brewStyle.isEmpty() && rating == null && brewNotes.isEmpty() && !pinned &&
            updatedAt.isEmpty()

        fun hasSpecialtyArchive(): Boolean = roaster.isNotEmpty() || country.isNotEmpty() ||
            region.isNotEmpty() || farm.isNotEmpty() || process.isNotEmpty() ||
            variety.isNotEmpty() || altitude.isNotEmpty() || roastLevel.isNotEmpty() ||
            agtron != null || brewStyle.isNotEmpty() || rating != null || brewNotes.isNotEmpty()
    }

    data class BatchMetadata(
        val openedOn: String = "",
        val archived: Boolean = false,
        val openedOnCleared: Boolean = false,
        // v3 batch-level fields
        val lotCode: String = "",
        val roastedOnOverride: String = "",
        val roastedOnCleared: Boolean = false,
        val priceCents: Long? = null,
        val currency: String = "",
        val storageStatus: String = "",
        val remark: String = "",
        val coverHash: String = "",
        val updatedAt: Map<String, Long> = emptyMap(),
        // v4 soft-delete fields (never mutates immutable BeanInventory ledger)
        val deleted: Boolean = false,
        val deletedAtMs: Long? = null,
    ) {
        fun isEmpty(): Boolean = openedOn.isEmpty() && !archived && !openedOnCleared && isV2Only() && isV3Only()

        fun isV2Only(): Boolean = lotCode.isEmpty() && roastedOnOverride.isEmpty() &&
            !roastedOnCleared && priceCents == null && currency.isEmpty() &&
            storageStatus.isEmpty() && remark.isEmpty() && coverHash.isEmpty() &&
            updatedAt.isEmpty() && isV3Only()

        fun isV3Only(): Boolean = !deleted && deletedAtMs == null
    }

    private data class Snapshot(
        val beans: LinkedHashMap<String, Metadata>,
        val batches: LinkedHashMap<String, BatchMetadata>,
    )

    private var entries: LinkedHashMap<String, Metadata>
    private var batchEntries: LinkedHashMap<String, BatchMetadata>
    @Volatile
    var revision: Long = 0L
        private set

    init {
        val loaded = storage.read()?.let(::decode) ?: Snapshot(linkedMapOf(), linkedMapOf())
        entries = loaded.beans
        batchEntries = loaded.batches
    }

    @Synchronized
    fun flavorOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.flavorNotes }?.takeIf(String::isNotBlank)

    @Synchronized
    fun displayNameOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.displayName }?.takeIf(String::isNotBlank)

    @Synchronized
    fun defaultCurveIdOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.defaultCurveId }?.takeIf(String::isNotBlank)

    @Synchronized
    fun defaultDoseMgOf(beanId: String?): Long? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.defaultDoseMg }?.takeIf { it > 0L }

    @Synchronized
    fun lastGrindOf(beanId: String?): String? =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it]?.lastGrind }?.takeIf(String::isNotBlank)

    @Synchronized
    fun metadataOf(beanId: String?): Metadata =
        beanId?.takeIf(String::isNotBlank)?.let { entries[it] } ?: Metadata()

    @Synchronized
    fun batchMetadataOf(batchId: String?): BatchMetadata =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it] } ?: BatchMetadata()

    @Synchronized
    fun openedOnOf(batchId: String?): LocalDate? =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.openedOn }
            ?.takeIf(String::isNotBlank)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    @Synchronized
    fun isOpenedOnCleared(batchId: String?): Boolean =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.openedOnCleared } == true

    @Synchronized
    fun roastedOnOverrideOf(batchId: String?): LocalDate? =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.roastedOnOverride }
            ?.takeIf(String::isNotBlank)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    @Synchronized
    fun isRoastedOnCleared(batchId: String?): Boolean =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.roastedOnCleared } == true

    @Synchronized
    fun isArchived(batchId: String?): Boolean =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.archived } == true

    @Synchronized
    fun isDeleted(batchId: String?): Boolean =
        batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it]?.deleted } == true

    @Synchronized
    fun effectiveRoastedOn(batch: BeanBatch): LocalDate? =
        effectiveRoastedOn(batch, batchEntries[batch.id])

    @Synchronized
    fun effectiveOpenedOn(batch: BeanBatch): LocalDate? =
        effectiveOpenedOn(batch, batchEntries[batch.id])

    @Synchronized
    fun effectiveStorageStatus(batchId: String?): String =
        effectiveStorageStatus(batchId?.takeIf(String::isNotBlank)?.let { batchEntries[it] })

    /**
     * Computes bean resting/peak/decline phase strictly matching BeanShelf's Bean.phase() semantics:
     * days < restDays => RESTING; restDays..peakDays => PEAK; > peakDays => DECLINE
     * (peakDays is total days from roast date, NOT restDays + peakDays).
     */
    @Synchronized
    fun beanPhase(batch: BeanBatch, today: LocalDate = LocalDate.now()): BeanPhaseInfo =
        beanPhase(batch, metadataOf(batch.bean.id), batchEntries[batch.id], today)

    /** Computes per-gram price and estimated per-cup cost from batch priceCents & initialMg. */
    @Synchronized
    fun beanCost(batch: BeanBatch, doseMg: Long? = null): BeanCostInfo? =
        beanCost(batch, metadataOf(batch.bean.id), batchMetadataOf(batch.id), doseMg)

    // ---- Existing v1/v2 setters (preserve minimal schema downgrade when timestamp is omitted) ----

    @Synchronized
    fun setFlavor(beanId: String, rawFlavor: String, updatedAtMs: Long? = null) {
        val cleaned = normalizeFlavor(rawFlavor)
        updateBean(beanId) { cur ->
            cur.copy(
                flavorNotes = cleaned,
                updatedAt = touch(cur.updatedAt, "flavorNotes", updatedAtMs),
            )
        }
    }

    @Synchronized
    fun setDisplayName(beanId: String, rawName: String, updatedAtMs: Long? = null) {
        val cleaned = normalizeDisplayName(rawName)
        updateBean(beanId) { cur ->
            cur.copy(
                displayName = cleaned,
                updatedAt = touch(cur.updatedAt, "name", updatedAtMs),
            )
        }
    }

    @Synchronized
    fun setDefaultCurveId(beanId: String, rawCurveId: String?) {
        val cleaned = cleanSingleLine(rawCurveId.orEmpty(), MAX_CURVE_ID_CHARS, "Curve ID")
        updateBean(beanId) { it.copy(defaultCurveId = cleaned) }
    }

    @Synchronized
    fun setDefaultDoseMg(beanId: String, doseMg: Long?, updatedAtMs: Long? = null) {
        require(doseMg == null || doseMg in 1L..MAX_DOSE_MG) { "Invalid default dose" }
        updateBean(beanId) { cur ->
            cur.copy(
                defaultDoseMg = doseMg,
                updatedAt = touch(cur.updatedAt, "defaultDoseMg", updatedAtMs),
            )
        }
    }

    @Synchronized
    fun setLastGrind(beanId: String, rawGrind: String) {
        val cleaned = cleanSingleLine(rawGrind, MAX_GRIND_CHARS, "Grind setting")
        updateBean(beanId) { it.copy(lastGrind = cleaned) }
    }

    @Synchronized
    fun setOpenedOn(batchId: String, date: LocalDate?) {
        updateBatch(batchId) {
            if (date == null) it.copy(openedOn = "", openedOnCleared = true)
            else it.copy(openedOn = date.toString(), openedOnCleared = false)
        }
    }

    @Synchronized
    fun setArchived(batchId: String, archived: Boolean, updatedAtMs: Long? = null) {
        updateBatch(batchId) { cur ->
            val nextStatus = if (cur.storageStatus.isNotEmpty() || updatedAtMs != null) {
                if (archived) STATUS_DONE else STATUS_STOCK
            } else {
                cur.storageStatus
            }
            cur.copy(
                archived = archived,
                storageStatus = nextStatus,
                updatedAt = touch(cur.updatedAt, "storageStatus", updatedAtMs),
            )
        }
    }

    // ---- v3 extended setters & transactional profile updates ----

    @Synchronized
    fun setRoastedOnOverride(batchId: String, date: LocalDate?, updatedAtMs: Long? = clock()) {
        updateBatch(batchId) { cur ->
            val nextTs = touch(cur.updatedAt, "roastDateIso", updatedAtMs)
            if (date == null) cur.copy(roastedOnOverride = "", roastedOnCleared = true, updatedAt = nextTs)
            else cur.copy(roastedOnOverride = date.toString(), roastedOnCleared = false, updatedAt = nextTs)
        }
    }

    @Synchronized
    fun setStorageStatus(batchId: String, rawStatus: String, updatedAtMs: Long? = clock()) {
        val normalized = normalizeStorageStatus(rawStatus)
        val archived = normalized == STATUS_DONE || normalized == STATUS_FROZEN
        updateBatch(batchId) { cur ->
            cur.copy(
                storageStatus = normalized,
                archived = archived,
                updatedAt = touch(cur.updatedAt, "storageStatus", updatedAtMs),
            )
        }
    }

    /** Marks a batch soft-deleted while preserving the immutable BeanInventory event ledger. */
    @Synchronized
    fun setDeleted(
        batchId: String,
        deleted: Boolean,
        deletedAtMs: Long? = if (deleted) clock() else null,
        updatedAtMs: Long? = clock(),
    ) {
        if (deletedAtMs != null) require(deletedAtMs >= 0L) { "deletedAtMs must be non-negative" }
        updateBatch(batchId) { cur ->
            if (deleted) {
                cur.copy(
                    deleted = true,
                    deletedAtMs = deletedAtMs ?: clock(),
                    archived = true,
                    storageStatus = STATUS_DONE,
                    updatedAt = touch(cur.updatedAt, "storageStatus", updatedAtMs),
                )
            } else {
                cur.copy(
                    deleted = false,
                    deletedAtMs = null,
                    archived = false,
                    storageStatus = STATUS_STOCK,
                    updatedAt = touch(cur.updatedAt, "storageStatus", updatedAtMs),
                )
            }
        }
    }

    /** Atomically marks a batch finished (DONE) and archived without deleting it. */
    @Synchronized
    fun markDoneAndArchive(batchId: String, updatedAtMs: Long? = clock()) {
        updateBatch(batchId) { cur ->
            cur.copy(
                deleted = false,
                deletedAtMs = null,
                archived = true,
                storageStatus = STATUS_DONE,
                updatedAt = touch(cur.updatedAt, "storageStatus", updatedAtMs),
            )
        }
    }

    /** Restores an archived, done, frozen, or soft-deleted batch back to active STOCK. */
    @Synchronized
    fun restore(batchId: String, updatedAtMs: Long? = clock()) {
        updateBatch(batchId) { cur ->
            cur.copy(
                deleted = false,
                deletedAtMs = null,
                archived = false,
                storageStatus = STATUS_STOCK,
                updatedAt = touch(cur.updatedAt, "storageStatus", updatedAtMs),
            )
        }
    }

    @Synchronized
    fun setPrice(batchId: String, priceCents: Long?, currency: String = DEFAULT_CURRENCY, updatedAtMs: Long? = clock()) {
        require(priceCents == null || priceCents in 0L..MAX_PRICE_CENTS) { "Invalid price" }
        val normalizedPrice = priceCents?.takeIf { it > 0L }
        val cleanCur = if (normalizedPrice == null) "" else cleanSingleLine(currency.ifBlank { DEFAULT_CURRENCY }, MAX_CURRENCY_CHARS, "Currency")
        updateBatch(batchId) { cur ->
            val ts = touch(touch(cur.updatedAt, "priceCents", updatedAtMs), "currency", updatedAtMs)
            cur.copy(priceCents = normalizedPrice, currency = cleanCur, updatedAt = ts)
        }
    }

    @Synchronized
    fun setLotCode(batchId: String, rawLotCode: String, updatedAtMs: Long? = clock()) {
        val cleaned = cleanSingleLine(rawLotCode, MAX_LOT_CODE_CHARS, "Lot code")
        updateBatch(batchId) { cur ->
            cur.copy(lotCode = cleaned, updatedAt = touch(cur.updatedAt, "lotCode", updatedAtMs))
        }
    }

    @Synchronized
    fun setRemark(batchId: String, rawRemark: String, updatedAtMs: Long? = clock()) {
        val cleaned = cleanMultiLine(rawRemark, MAX_REMARK_CHARS, "Remark")
        updateBatch(batchId) { cur ->
            cur.copy(remark = cleaned, updatedAt = touch(cur.updatedAt, "remark", updatedAtMs))
        }
    }

    /** Atomically updates a bean's v3 metadata record with full validation and optional LWW timestamps. */
    @Synchronized
    fun putBeanMetadata(beanId: String, metadata: Metadata) {
        val validated = sanitizeBeanMetadata(metadata)
        updateBean(beanId) { validated }
    }

    /** Atomically updates a batch's v3 metadata record with full validation and optional LWW timestamps. */
    @Synchronized
    fun putBatchMetadata(batchId: String, metadata: BatchMetadata) {
        val validated = sanitizeBatchMetadata(metadata)
        updateBatch(batchId) { validated }
    }

    /** Convenience helper for UI editors: applies diff and stamps LWW timestamps only on modified fields. */
    @Synchronized
    fun editBeanProfile(beanId: String, updatedAtMs: Long = clock(), edit: (Metadata) -> Metadata) {
        updateBean(beanId) { cur ->
            val candidate = sanitizeBeanMetadata(edit(cur))
            val ts = LinkedHashMap(candidate.updatedAt)
            if (candidate.displayName != cur.displayName) ts["name"] = updatedAtMs
            if (candidate.flavorNotes != cur.flavorNotes) ts["flavorNotes"] = updatedAtMs
            if (candidate.defaultDoseMg != cur.defaultDoseMg) ts["defaultDoseMg"] = updatedAtMs
            if (candidate.roaster != cur.roaster) ts["roaster"] = updatedAtMs
            if (candidate.country != cur.country) ts["country"] = updatedAtMs
            if (candidate.region != cur.region) ts["region"] = updatedAtMs
            if (candidate.farm != cur.farm) ts["farm"] = updatedAtMs
            if (candidate.process != cur.process) ts["process"] = updatedAtMs
            if (candidate.variety != cur.variety) ts["variety"] = updatedAtMs
            if (candidate.altitude != cur.altitude) ts["altitude"] = updatedAtMs
            if (candidate.roastLevel != cur.roastLevel) ts["roastLevel"] = updatedAtMs
            if (candidate.agtron != cur.agtron) ts["agtron"] = updatedAtMs
            if (candidate.restDays != cur.restDays) ts["restDays"] = updatedAtMs
            if (candidate.peakDays != cur.peakDays) ts["peakDays"] = updatedAtMs
            if (candidate.brewStyle != cur.brewStyle) ts["brewStyle"] = updatedAtMs
            if (candidate.rating != cur.rating) ts["rating"] = updatedAtMs
            if (candidate.brewNotes != cur.brewNotes) ts["brewNotes"] = updatedAtMs
            if (candidate.pinned != cur.pinned) ts["pinned"] = updatedAtMs
            candidate.copy(updatedAt = ts)
        }
    }

    /** Convenience helper for UI editors: applies batch diff and stamps LWW timestamps only on modified fields. */
    @Synchronized
    fun editBatchProfile(batchId: String, updatedAtMs: Long = clock(), edit: (BatchMetadata) -> BatchMetadata) {
        updateBatch(batchId) { cur ->
            val candidate = sanitizeBatchMetadata(edit(cur))
            val ts = LinkedHashMap(candidate.updatedAt)
            if (candidate.lotCode != cur.lotCode) ts["lotCode"] = updatedAtMs
            if (candidate.roastedOnOverride != cur.roastedOnOverride || candidate.roastedOnCleared != cur.roastedOnCleared) {
                ts["roastDateIso"] = updatedAtMs
            }
            if (candidate.priceCents != cur.priceCents) ts["priceCents"] = updatedAtMs
            if (candidate.currency != cur.currency) ts["currency"] = updatedAtMs
            if (candidate.storageStatus != cur.storageStatus || candidate.archived != cur.archived) {
                ts["storageStatus"] = updatedAtMs
            }
            if (candidate.remark != cur.remark) ts["remark"] = updatedAtMs
            candidate.copy(updatedAt = ts)
        }
    }

    @Synchronized
    fun all(): Map<String, Metadata> = LinkedHashMap(entries)

    @Synchronized
    fun allBatches(): Map<String, BatchMetadata> = LinkedHashMap(batchEntries)

    private fun touch(map: Map<String, Long>, key: String, ts: Long?): Map<String, Long> {
        if (ts == null) return map
        require(ts >= 0L) { "Timestamp must be non-negative" }
        return LinkedHashMap(map).apply { put(key, ts) }
    }

    private fun updateBean(beanId: String, transform: (Metadata) -> Metadata) {
        require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
        val current = entries[beanId]
        val updated = transform(current ?: Metadata())
        val next = LinkedHashMap(entries)
        if (updated.isEmpty()) {
            if (current == null) return
            next.remove(beanId)
        } else {
            if (current == updated) return
            next[beanId] = updated
        }
        storage.write(encode(next, batchEntries))
        entries = next
        revision++
    }

    private fun updateBatch(batchId: String, transform: (BatchMetadata) -> BatchMetadata) {
        require(batchId.isNotBlank() && batchId.length <= MAX_BEAN_ID_CHARS) { "Invalid batch ID" }
        val current = batchEntries[batchId]
        val updated = transform(current ?: BatchMetadata())
        val next = LinkedHashMap(batchEntries)
        if (updated.isEmpty()) {
            if (current == null) return
            next.remove(batchId)
        } else {
            if (current == updated) return
            next[batchId] = updated
        }
        storage.write(encode(entries, next))
        batchEntries = next
        revision++
    }

    private fun encode(records: Map<String, Metadata>, batches: Map<String, BatchMetadata>): String {
        val useV1 = batches.isEmpty() && records.values.all { it.isV1Only() }
        val useV2 = !useV1 && records.values.all { it.isV2Only() } && batches.values.all { it.isV2Only() }
        val useV3 = !useV1 && !useV2 && batches.values.all { it.isV3Only() }
        val schema = when {
            useV1 -> SCHEMA_VERSION_V1
            useV2 -> SCHEMA_VERSION_V2
            useV3 -> SCHEMA_VERSION_V3
            else -> SCHEMA_VERSION
        }

        val beansJson = JSONObject()
        records.keys.sorted().forEach { beanId ->
            val meta = records.getValue(beanId)
            val obj = JSONObject()
            if (useV1) {
                obj.put("flavorNotes", meta.flavorNotes)
            } else {
                if (meta.flavorNotes.isNotEmpty()) obj.put("flavorNotes", meta.flavorNotes)
                if (meta.displayName.isNotEmpty()) obj.put("displayName", meta.displayName)
                if (meta.defaultCurveId.isNotEmpty()) obj.put("defaultCurveId", meta.defaultCurveId)
                meta.defaultDoseMg?.let { obj.put("defaultDoseMg", it) }
                if (meta.lastGrind.isNotEmpty()) obj.put("lastGrind", meta.lastGrind)
                if (schema >= SCHEMA_VERSION_V3) {
                    if (meta.roaster.isNotEmpty()) obj.put("roaster", meta.roaster)
                    if (meta.country.isNotEmpty()) obj.put("country", meta.country)
                    if (meta.region.isNotEmpty()) obj.put("region", meta.region)
                    if (meta.farm.isNotEmpty()) obj.put("farm", meta.farm)
                    if (meta.process.isNotEmpty()) obj.put("process", meta.process)
                    if (meta.variety.isNotEmpty()) obj.put("variety", meta.variety)
                    if (meta.altitude.isNotEmpty()) obj.put("altitude", meta.altitude)
                    if (meta.roastLevel.isNotEmpty()) obj.put("roastLevel", meta.roastLevel)
                    meta.agtron?.let { obj.put("agtron", it) }
                    meta.restDays?.let { obj.put("restDays", it) }
                    meta.peakDays?.let { obj.put("peakDays", it) }
                    if (meta.brewStyle.isNotEmpty()) obj.put("brewStyle", meta.brewStyle)
                    meta.rating?.let { obj.put("rating", it) }
                    if (meta.brewNotes.isNotEmpty()) obj.put("brewNotes", meta.brewNotes)
                    if (meta.pinned) obj.put("pinned", true)
                    if (meta.updatedAt.isNotEmpty()) obj.put("updatedAt", encodeUpdatedAt(meta.updatedAt))
                }
            }
            beansJson.put(beanId, obj)
        }

        if (useV1) {
            return JSONObject()
                .put("schema", SCHEMA_VERSION_V1)
                .put("beans", beansJson)
                .put("checksum", checksum(beansJson))
                .toString()
        }

        val batchesJson = JSONObject()
        batches.keys.sorted().forEach { batchId ->
            val meta = batches.getValue(batchId)
            val obj = JSONObject()
            if (meta.openedOn.isNotEmpty()) obj.put("openedOn", meta.openedOn)
            if (meta.openedOnCleared && meta.openedOn.isEmpty()) obj.put("openedOnCleared", true)
            if (meta.archived) obj.put("archived", true)
            if (schema >= SCHEMA_VERSION_V3) {
                if (meta.lotCode.isNotEmpty()) obj.put("lotCode", meta.lotCode)
                if (meta.roastedOnOverride.isNotEmpty()) obj.put("roastedOnOverride", meta.roastedOnOverride)
                if (meta.roastedOnCleared && meta.roastedOnOverride.isEmpty()) obj.put("roastedOnCleared", true)
                meta.priceCents?.let { obj.put("priceCents", it) }
                if (meta.currency.isNotEmpty()) obj.put("currency", meta.currency)
                if (meta.storageStatus.isNotEmpty()) obj.put("storageStatus", meta.storageStatus)
                if (meta.remark.isNotEmpty()) obj.put("remark", meta.remark)
                if (meta.coverHash.isNotEmpty()) obj.put("coverHash", meta.coverHash)
                if (meta.updatedAt.isNotEmpty()) obj.put("updatedAt", encodeUpdatedAt(meta.updatedAt))
            }
            if (schema >= SCHEMA_VERSION) {
                if (meta.deleted) obj.put("deleted", true)
                if (meta.deleted) meta.deletedAtMs?.let { obj.put("deletedAtMs", it) }
            }
            batchesJson.put(batchId, obj)
        }

        val payload = JSONObject().put("beans", beansJson).put("batches", batchesJson)
        return JSONObject()
            .put("schema", schema)
            .put("beans", beansJson)
            .put("batches", batchesJson)
            .put("checksum", checksum(payload))
            .toString()
    }

    private fun encodeUpdatedAt(map: Map<String, Long>): JSONObject {
        val obj = JSONObject()
        map.keys.sorted().forEach { k -> obj.put(k, map.getValue(k)) }
        return obj
    }

    private fun decode(raw: String): Snapshot {
        try {
            val tokenizer = JSONTokener(raw)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000') { "Trailing or invalid bean metadata input" }
            val schemaAny = root.get("schema")
            require(schemaAny is Int || schemaAny is Long) { "Unsupported bean metadata schema" }
            return when ((schemaAny as Number).toLong()) {
                SCHEMA_VERSION_V1.toLong() -> decodeV1(root)
                SCHEMA_VERSION_V2.toLong() -> decodeV2(root)
                SCHEMA_VERSION_V3.toLong() -> decodeV3OrV4(root, allowV4 = false)
                SCHEMA_VERSION.toLong() -> decodeV3OrV4(root, allowV4 = true)
                else -> error("Unsupported bean metadata schema")
            }
        } catch (e: Exception) {
            throw IllegalStateException("Bean metadata is damaged or unsupported; original document retained", e)
        }
    }

    private fun decodeV1(root: JSONObject): Snapshot {
        require(root.keys().asSequence().toSet() == setOf("schema", "beans", "checksum")) { "Unexpected root keys" }
        val beans = root.getJSONObject("beans")
        require(root.get("checksum") is String && root.getString("checksum") == checksum(beans)) {
            "Bean metadata checksum mismatch"
        }
        val result = linkedMapOf<String, Metadata>()
        beans.keys().asSequence().sorted().forEach { beanId ->
            require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
            val item = beans.getJSONObject(beanId)
            require(item.keys().asSequence().toSet() == setOf("flavorNotes")) { "Unexpected metadata keys" }
            val rawFlavor = item.get("flavorNotes")
            require(rawFlavor is String) { "Flavor notes must be text" }
            val normalized = normalizeFlavor(rawFlavor)
            if (normalized.isNotEmpty()) {
                result[beanId] = Metadata(flavorNotes = normalized)
            }
        }
        return Snapshot(result, linkedMapOf())
    }

    private fun decodeV2(root: JSONObject): Snapshot {
        require(root.keys().asSequence().toSet() == setOf("schema", "beans", "batches", "checksum")) { "Unexpected root keys" }
        val beans = root.getJSONObject("beans")
        val batches = root.getJSONObject("batches")
        val payload = JSONObject().put("beans", beans).put("batches", batches)
        require(root.get("checksum") is String && root.getString("checksum") == checksum(payload)) {
            "Bean metadata checksum mismatch"
        }
        val beanResult = linkedMapOf<String, Metadata>()
        beans.keys().asSequence().sorted().forEach { beanId ->
            require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
            val item = beans.getJSONObject(beanId)
            require(item.keys().asSequence().all { it in ALLOWED_BEAN_KEYS_V2 }) { "Unexpected bean metadata keys" }
            val meta = decodeBeanV2Fields(item)
            if (!meta.isEmpty()) beanResult[beanId] = meta
        }
        val batchResult = linkedMapOf<String, BatchMetadata>()
        batches.keys().asSequence().sorted().forEach { batchId ->
            require(batchId.isNotBlank() && batchId.length <= MAX_BEAN_ID_CHARS) { "Invalid batch ID" }
            val item = batches.getJSONObject(batchId)
            require(item.keys().asSequence().all { it in ALLOWED_BATCH_KEYS_V2 }) { "Unexpected batch metadata keys" }
            val meta = decodeBatchV2Fields(item)
            if (!meta.isEmpty()) batchResult[batchId] = meta
        }
        return Snapshot(beanResult, batchResult)
    }

    private fun decodeV3OrV4(root: JSONObject, allowV4: Boolean): Snapshot {
        require(root.keys().asSequence().toSet() == setOf("schema", "beans", "batches", "checksum")) { "Unexpected root keys" }
        val beans = root.getJSONObject("beans")
        val batches = root.getJSONObject("batches")
        val payload = JSONObject().put("beans", beans).put("batches", batches)
        require(root.get("checksum") is String && root.getString("checksum") == checksum(payload)) {
            "Bean metadata checksum mismatch"
        }
        val beanResult = linkedMapOf<String, Metadata>()
        beans.keys().asSequence().sorted().forEach { beanId ->
            require(beanId.isNotBlank() && beanId.length <= MAX_BEAN_ID_CHARS) { "Invalid bean ID" }
            val item = beans.getJSONObject(beanId)
            require(item.keys().asSequence().all { it in ALLOWED_BEAN_KEYS_V3 }) { "Unexpected v3 bean metadata keys" }
            val base = decodeBeanV2Fields(item)
            val meta = base.copy(
                roaster = optStr(item, "roaster")?.let { cleanSingleLine(it, MAX_ROASTER_CHARS, "Roaster") } ?: "",
                country = optStr(item, "country")?.let { cleanSingleLine(it, MAX_COUNTRY_CHARS, "Country") } ?: "",
                region = optStr(item, "region")?.let { cleanSingleLine(it, MAX_REGION_CHARS, "Region") } ?: "",
                farm = optStr(item, "farm")?.let { cleanSingleLine(it, MAX_FARM_CHARS, "Farm") } ?: "",
                process = optStr(item, "process")?.let { cleanSingleLine(it, MAX_PROCESS_CHARS, "Process") } ?: "",
                variety = optStr(item, "variety")?.let { cleanSingleLine(it, MAX_VARIETY_CHARS, "Variety") } ?: "",
                altitude = optStr(item, "altitude")?.let { cleanSingleLine(it, MAX_ALTITUDE_CHARS, "Altitude") } ?: "",
                roastLevel = optStr(item, "roastLevel")?.let { cleanSingleLine(it, MAX_ROAST_LEVEL_CHARS, "Roast level") } ?: "",
                agtron = optLong(item, "agtron")?.also { require(it in 1L..MAX_AGTRON.toLong()) }?.toInt(),
                restDays = optLong(item, "restDays")?.also { require(it in 0L..MAX_REST_DAYS.toLong()) }?.toInt(),
                peakDays = optLong(item, "peakDays")?.also { require(it in 0L..MAX_PEAK_DAYS.toLong()) }?.toInt(),
                brewStyle = optStr(item, "brewStyle")?.let(::normalizeBrewStyle) ?: "",
                rating = optLong(item, "rating")?.also { require(it in 1L..5L) }?.toInt(),
                brewNotes = optStr(item, "brewNotes")?.let { cleanMultiLine(it, MAX_BREW_NOTES_CHARS, "Brew notes") } ?: "",
                pinned = optBool(item, "pinned") ?: false,
                updatedAt = decodeUpdatedAt(item),
            )
            if (!meta.isEmpty()) beanResult[beanId] = meta
        }
        val allowedBatchKeys = if (allowV4) ALLOWED_BATCH_KEYS_V4 else ALLOWED_BATCH_KEYS_V3
        val batchResult = linkedMapOf<String, BatchMetadata>()
        batches.keys().asSequence().sorted().forEach { batchId ->
            require(batchId.isNotBlank() && batchId.length <= MAX_BEAN_ID_CHARS) { "Invalid batch ID" }
            val item = batches.getJSONObject(batchId)
            require(item.keys().asSequence().all { it in allowedBatchKeys }) { "Unexpected batch metadata keys" }
            val base = decodeBatchV2Fields(item)
            val roastedOnOverride = optStr(item, "roastedOnOverride")?.let {
                if (it.isNotEmpty()) LocalDate.parse(it).toString() else ""
            } ?: ""
            val roastedOnCleared = (optBool(item, "roastedOnCleared") ?: false) && roastedOnOverride.isEmpty()
            val priceCents = optLong(item, "priceCents")?.also { require(it in 0L..MAX_PRICE_CENTS) }
            val currency = optStr(item, "currency")?.let { cleanSingleLine(it, MAX_CURRENCY_CHARS, "Currency") } ?: ""
            val storageStatus = optStr(item, "storageStatus")?.let(::normalizeStorageStatus) ?: ""
            val deleted = if (allowV4) (optBool(item, "deleted") ?: false) else false
            val deletedAtMs = if (allowV4 && deleted) {
                optLong(item, "deletedAtMs")?.also { require(it >= 0L) { "deletedAtMs must be non-negative" } }
            } else null
            val meta = base.copy(
                lotCode = optStr(item, "lotCode")?.let { cleanSingleLine(it, MAX_LOT_CODE_CHARS, "Lot code") } ?: "",
                roastedOnOverride = roastedOnOverride,
                roastedOnCleared = roastedOnCleared,
                priceCents = priceCents,
                currency = currency,
                storageStatus = storageStatus,
                remark = optStr(item, "remark")?.let { cleanMultiLine(it, MAX_REMARK_CHARS, "Remark") } ?: "",
                coverHash = optStr(item, "coverHash")?.let { cleanSingleLine(it, MAX_COVER_HASH_CHARS, "Cover hash") } ?: "",
                updatedAt = decodeUpdatedAt(item),
                deleted = deleted,
                deletedAtMs = deletedAtMs,
            )
            if (!meta.isEmpty()) batchResult[batchId] = meta
        }
        return Snapshot(beanResult, batchResult)
    }

    private fun decodeBeanV2Fields(item: JSONObject): Metadata {
        val flavor = optStr(item, "flavorNotes")?.let(::normalizeFlavor) ?: ""
        val displayName = optStr(item, "displayName")?.let(::normalizeDisplayName) ?: ""
        val defaultCurveId = optStr(item, "defaultCurveId")?.let {
            cleanSingleLine(it, MAX_CURVE_ID_CHARS, "Curve ID")
        } ?: ""
        val defaultDoseMg = optLong(item, "defaultDoseMg")?.also { require(it in 1L..MAX_DOSE_MG) }
        val lastGrind = optStr(item, "lastGrind")?.let {
            cleanSingleLine(it, MAX_GRIND_CHARS, "Grind setting")
        } ?: ""
        return Metadata(flavor, displayName, defaultCurveId, defaultDoseMg, lastGrind)
    }

    private fun decodeBatchV2Fields(item: JSONObject): BatchMetadata {
        val openedOn = optStr(item, "openedOn")?.let {
            if (it.isNotEmpty()) LocalDate.parse(it).toString() else ""
        } ?: ""
        val openedOnCleared = (optBool(item, "openedOnCleared") ?: false) && openedOn.isEmpty()
        val archived = optBool(item, "archived") ?: false
        return BatchMetadata(openedOn, archived, openedOnCleared)
    }

    private fun decodeUpdatedAt(item: JSONObject): Map<String, Long> {
        if (!item.has("updatedAt")) return emptyMap()
        val raw = item.get("updatedAt")
        require(raw is JSONObject) { "updatedAt must be an object" }
        val out = linkedMapOf<String, Long>()
        raw.keys().asSequence().sorted().forEach { k ->
            require(k.isNotBlank() && k.length <= 64) { "Invalid updatedAt field key" }
            val v = raw.get(k)
            require(v is Int || v is Long) { "updatedAt value must be integer" }
            val ts = (v as Number).toLong()
            require(ts >= 0L) { "updatedAt value must be non-negative" }
            out[k] = ts
        }
        return out
    }

    private fun optStr(item: JSONObject, key: String): String? {
        if (!item.has(key)) return null
        val v = item.get(key)
        require(v is String) { "$key must be text" }
        return v
    }

    private fun optLong(item: JSONObject, key: String): Long? {
        if (!item.has(key)) return null
        val v = item.get(key)
        require(v is Int || v is Long) { "$key must be integer" }
        return (v as Number).toLong()
    }

    private fun optBool(item: JSONObject, key: String): Boolean? {
        if (!item.has(key)) return null
        val v = item.get(key)
        require(v is Boolean) { "$key must be boolean" }
        return v
    }

    private fun canonical(value: Any?): String = when {
        value == null || value === JSONObject.NULL -> "z"
        value is JSONObject -> "{" + value.keys().asSequence().toList().sorted()
            .joinToString("") { canonical(it) + canonical(value.get(it)) } + "}"
        value is String -> "s${value.length}:$value"
        value is Number -> "n$value;"
        value is Boolean -> if (value) "t" else "f"
        else -> error("Unsupported bean metadata value")
    }

    private fun checksum(payload: JSONObject): String =
        MessageDigest.getInstance("SHA-256").digest(canonical(payload).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val SCHEMA_VERSION_V1 = 1
        const val SCHEMA_VERSION_V2 = 2
        const val SCHEMA_VERSION_V3 = 3
        const val SCHEMA_VERSION = 4

        const val MAX_BEAN_ID_CHARS = 256
        const val MAX_FLAVOR_CHARS = 300
        const val MAX_DISPLAY_NAME_CHARS = 120
        const val MAX_CURVE_ID_CHARS = 256
        const val MAX_GRIND_CHARS = 80
        const val MAX_DOSE_MG = 1_000_000L

        const val MAX_ROASTER_CHARS = 80
        const val MAX_COUNTRY_CHARS = 100
        const val MAX_REGION_CHARS = 120
        const val MAX_FARM_CHARS = 120
        const val MAX_PROCESS_CHARS = 100
        const val MAX_VARIETY_CHARS = 120
        const val MAX_ALTITUDE_CHARS = 40
        const val MAX_ROAST_LEVEL_CHARS = 24
        const val MAX_AGTRON = 150
        const val MAX_REST_DAYS = 180
        const val MAX_PEAK_DAYS = 365
        const val MAX_BREW_NOTES_CHARS = 2000
        const val MAX_LOT_CODE_CHARS = 80
        const val MAX_PRICE_CENTS = 100_000_000L
        const val MAX_CURRENCY_CHARS = 8
        const val MAX_REMARK_CHARS = 500
        const val MAX_COVER_HASH_CHARS = 64

        const val DEFAULT_CURRENCY = "CNY"
        const val STATUS_STOCK = "STOCK"
        const val STATUS_CHILLED = "CHILLED"
        const val STATUS_FROZEN = "FROZEN"
        const val STATUS_TRANSIT = "TRANSIT"
        const val STATUS_DONE = "DONE"

        const val STYLE_HAND = "HAND"
        const val STYLE_ESP = "ESP"
        const val STYLE_OMNI = "OMNI"

        private val VALID_STORAGE_STATUSES = setOf("", STATUS_STOCK, STATUS_CHILLED, STATUS_FROZEN, STATUS_TRANSIT, STATUS_DONE)
        private val VALID_BREW_STYLES = setOf("", STYLE_HAND, STYLE_ESP, STYLE_OMNI)

        private val ALLOWED_BEAN_KEYS_V2 = setOf(
            "flavorNotes", "displayName", "defaultCurveId", "defaultDoseMg", "lastGrind",
        )
        private val ALLOWED_BEAN_KEYS_V3 = ALLOWED_BEAN_KEYS_V2 + setOf(
            "roaster", "country", "region", "farm", "process", "variety", "altitude",
            "roastLevel", "agtron", "restDays", "peakDays", "brewStyle", "rating",
            "brewNotes", "pinned", "updatedAt",
        )
        private val ALLOWED_BATCH_KEYS_V2 = setOf("openedOn", "openedOnCleared", "archived")
        private val ALLOWED_BATCH_KEYS_V3 = ALLOWED_BATCH_KEYS_V2 + setOf(
            "lotCode", "roastedOnOverride", "roastedOnCleared", "priceCents", "currency",
            "storageStatus", "remark", "coverHash", "updatedAt",
        )
        private val ALLOWED_BATCH_KEYS_V4 = ALLOWED_BATCH_KEYS_V3 + setOf(
            "deleted", "deletedAtMs",
        )

        fun effectiveRoastedOn(batch: BeanBatch, batchMeta: BatchMetadata?): LocalDate? {
            if (batchMeta?.roastedOnCleared == true) return null
            val override = batchMeta?.roastedOnOverride?.takeIf(String::isNotBlank)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            return override ?: batch.roastedOn
        }

        fun effectiveOpenedOn(batch: BeanBatch, batchMeta: BatchMetadata?): LocalDate? {
            if (batchMeta?.openedOnCleared == true) return null
            val override = batchMeta?.openedOn?.takeIf(String::isNotBlank)
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            return override ?: batch.openedOn
        }

        fun effectiveStorageStatus(batchMeta: BatchMetadata?): String {
            if (batchMeta == null) return STATUS_STOCK
            if (batchMeta.storageStatus.isNotEmpty()) return batchMeta.storageStatus
            return if (batchMeta.archived) STATUS_DONE else STATUS_STOCK
        }

        fun beanPhase(
            batch: BeanBatch,
            beanMeta: Metadata?,
            batchMeta: BatchMetadata?,
            today: LocalDate = LocalDate.now(),
        ): BeanPhaseInfo {
            val status = effectiveStorageStatus(batchMeta)
            val roastDate = effectiveRoastedOn(batch, batchMeta)
            val days = roastDate?.let { ChronoUnit.DAYS.between(it, today).toInt().coerceAtLeast(0) }
            val rest = beanMeta?.restDays
            val peak = beanMeta?.peakDays

            when (status) {
                STATUS_DONE -> return BeanPhaseInfo(BeanPhase.DONE, days, null, null, rest, peak)
                STATUS_TRANSIT -> return BeanPhaseInfo(BeanPhase.TRANSIT, days, null, null, rest, peak)
                STATUS_FROZEN -> return BeanPhaseInfo(BeanPhase.FROZEN, days, null, null, rest, peak)
                STATUS_CHILLED -> return BeanPhaseInfo(BeanPhase.CHILLED, days, null, null, rest, peak)
            }
            if (days == null) {
                return BeanPhaseInfo(BeanPhase.UNKNOWN, null, null, null, rest, peak)
            }
            if (rest != null && rest > 0 && days < rest) {
                return BeanPhaseInfo(BeanPhase.RESTING, days, rest - days, null, rest, peak)
            }
            if (peak != null && peak > 0) {
                return if (days <= peak) {
                    BeanPhaseInfo(BeanPhase.PEAK, days, peak - days, null, rest, peak)
                } else {
                    BeanPhaseInfo(BeanPhase.DECLINE, days, null, days - peak, rest, peak)
                }
            }
            return BeanPhaseInfo(BeanPhase.UNKNOWN, days, null, null, rest, peak)
        }

        fun beanCost(
            batch: BeanBatch,
            beanMeta: Metadata?,
            batchMeta: BatchMetadata?,
            doseMg: Long? = null,
        ): BeanCostInfo? {
            val priceCents = batchMeta?.priceCents?.takeIf { it > 0L } ?: return null
            if (batch.initialMg <= 0L) return null
            val currency = batchMeta.currency.ifEmpty { DEFAULT_CURRENCY }
            val grams = batch.initialMg / 1000.0
            val perGramCents = priceCents.toDouble() / grams
            val effectiveDose = doseMg?.takeIf { it > 0L } ?: beanMeta?.defaultDoseMg?.takeIf { it > 0L }
            val perCupCents = effectiveDose?.let { priceCents.toDouble() * it.toDouble() / batch.initialMg.toDouble() }
            return BeanCostInfo(
                priceCents = priceCents,
                currency = currency,
                pricePerGramCents = perGramCents,
                costPerCupCents = perCupCents,
                doseMg = effectiveDose,
            )
        }

        fun stripControlChars(raw: String, allowNewline: Boolean): String {
            if (raw.isEmpty()) return ""
            val sb = StringBuilder(raw.length)
            for (c in raw) {
                if (c == '\r') continue
                if (c == '\n') {
                    sb.append(if (allowNewline) '\n' else ' ')
                } else if (c.code >= 0x20 && c.code != 0x7F) {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        fun cleanSingleLine(raw: String, maxChars: Int, label: String): String {
            val cleaned = stripControlChars(raw, allowNewline = false).trim().replace(Regex("\\s+"), " ")
            require(cleaned.length <= maxChars) { "$label must be at most $maxChars characters" }
            return cleaned
        }

        fun cleanMultiLine(raw: String, maxChars: Int, label: String): String {
            val cleaned = stripControlChars(raw.replace("\r\n", "\n").replace('\r', '\n'), allowNewline = true).trim()
            require(cleaned.length <= maxChars) { "$label must be at most $maxChars characters" }
            return cleaned
        }

        fun normalizeStorageStatus(raw: String): String {
            val cleaned = cleanSingleLine(raw, 16, "Storage status").uppercase()
            require(cleaned in VALID_STORAGE_STATUSES) { "Invalid storage status: $cleaned" }
            return cleaned
        }

        fun normalizeBrewStyle(raw: String): String {
            val cleaned = cleanSingleLine(raw, 16, "Brew style").uppercase()
            require(cleaned in VALID_BREW_STYLES) { "Invalid brew style: $cleaned" }
            return cleaned
        }

        fun normalizeFlavor(raw: String): String {
            val cleaned = stripControlChars(raw.replace("\r\n", "\n").replace('\r', '\n'), allowNewline = true)
                .lines()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .joinToString(" · ")
            require(cleaned.length <= MAX_FLAVOR_CHARS) {
                "Flavor notes must be at most $MAX_FLAVOR_CHARS characters"
            }
            return cleaned
        }

        fun normalizeDisplayName(raw: String): String =
            cleanSingleLine(raw, MAX_DISPLAY_NAME_CHARS, "Display name")

        fun sanitizeBeanMetadata(meta: Metadata): Metadata {
            require(meta.defaultDoseMg == null || meta.defaultDoseMg in 1L..MAX_DOSE_MG) { "Invalid default dose" }
            require(meta.agtron == null || meta.agtron in 1..MAX_AGTRON) { "Invalid agtron" }
            require(meta.restDays == null || meta.restDays in 0..MAX_REST_DAYS) { "Invalid restDays" }
            require(meta.peakDays == null || meta.peakDays in 0..MAX_PEAK_DAYS) { "Invalid peakDays" }
            require(meta.rating == null || meta.rating in 1..5) { "Invalid rating" }
            meta.updatedAt.forEach { (k, v) ->
                require(k.isNotBlank() && k.length <= 64 && v >= 0L) { "Invalid updatedAt entry" }
            }
            return Metadata(
                flavorNotes = normalizeFlavor(meta.flavorNotes),
                displayName = normalizeDisplayName(meta.displayName),
                defaultCurveId = cleanSingleLine(meta.defaultCurveId, MAX_CURVE_ID_CHARS, "Curve ID"),
                defaultDoseMg = meta.defaultDoseMg,
                lastGrind = cleanSingleLine(meta.lastGrind, MAX_GRIND_CHARS, "Grind setting"),
                roaster = cleanSingleLine(meta.roaster, MAX_ROASTER_CHARS, "Roaster"),
                country = cleanSingleLine(meta.country, MAX_COUNTRY_CHARS, "Country"),
                region = cleanSingleLine(meta.region, MAX_REGION_CHARS, "Region"),
                farm = cleanSingleLine(meta.farm, MAX_FARM_CHARS, "Farm"),
                process = cleanSingleLine(meta.process, MAX_PROCESS_CHARS, "Process"),
                variety = cleanSingleLine(meta.variety, MAX_VARIETY_CHARS, "Variety"),
                altitude = cleanSingleLine(meta.altitude, MAX_ALTITUDE_CHARS, "Altitude"),
                roastLevel = cleanSingleLine(meta.roastLevel, MAX_ROAST_LEVEL_CHARS, "Roast level"),
                agtron = meta.agtron,
                restDays = meta.restDays,
                peakDays = meta.peakDays,
                brewStyle = normalizeBrewStyle(meta.brewStyle),
                rating = meta.rating,
                brewNotes = cleanMultiLine(meta.brewNotes, MAX_BREW_NOTES_CHARS, "Brew notes"),
                pinned = meta.pinned,
                updatedAt = LinkedHashMap(meta.updatedAt),
            )
        }

        fun sanitizeBatchMetadata(meta: BatchMetadata): BatchMetadata {
            val openedOn = if (meta.openedOn.isNotEmpty()) LocalDate.parse(meta.openedOn).toString() else ""
            val openedOnCleared = meta.openedOnCleared && openedOn.isEmpty()
            val roastedOnOverride = if (meta.roastedOnOverride.isNotEmpty()) LocalDate.parse(meta.roastedOnOverride).toString() else ""
            val roastedOnCleared = meta.roastedOnCleared && roastedOnOverride.isEmpty()
            require(meta.priceCents == null || meta.priceCents in 0L..MAX_PRICE_CENTS) { "Invalid priceCents" }
            require(meta.deletedAtMs == null || meta.deletedAtMs >= 0L) { "Invalid deletedAtMs" }
            meta.updatedAt.forEach { (k, v) ->
                require(k.isNotBlank() && k.length <= 64 && v >= 0L) { "Invalid updatedAt entry" }
            }
            return BatchMetadata(
                openedOn = openedOn,
                archived = meta.archived,
                openedOnCleared = openedOnCleared,
                lotCode = cleanSingleLine(meta.lotCode, MAX_LOT_CODE_CHARS, "Lot code"),
                roastedOnOverride = roastedOnOverride,
                roastedOnCleared = roastedOnCleared,
                priceCents = meta.priceCents,
                currency = cleanSingleLine(meta.currency, MAX_CURRENCY_CHARS, "Currency"),
                storageStatus = normalizeStorageStatus(meta.storageStatus),
                remark = cleanMultiLine(meta.remark, MAX_REMARK_CHARS, "Remark"),
                coverHash = cleanSingleLine(meta.coverHash, MAX_COVER_HASH_CHARS, "Cover hash"),
                updatedAt = LinkedHashMap(meta.updatedAt),
                deleted = meta.deleted,
                deletedAtMs = if (meta.deleted) meta.deletedAtMs else null,
            )
        }
    }
}
