package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import io.openhoyi.bean.BeanBatch
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID

/** Narrow proposal-only capability for bean, sequence and brew-review drafts. Never carries write authority. */
internal interface AiActionProposalSink {
    fun proposeBean(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus = AiCurveProposalStatus.UNAVAILABLE
    fun proposeSequence(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus = AiCurveProposalStatus.UNAVAILABLE
    fun proposeReview(argumentsJson: String, credentialRevision: Long): AiCurveProposalStatus = AiCurveProposalStatus.UNAVAILABLE
}

/** Display-only proposal evidence persisted in chat lines. Never carries confirmation tokens or write permits. */
internal class AiActionCard private constructor(
    val kind: Kind,
    val fingerprint: String,
    private val payloadJson: String,
    private val baselineJson: String?,
) {
    enum class Domain { BEAN, SEQUENCE, BREW_REVIEW }
    enum class Kind(val domain: Domain) {
        BEAN_CREATE(Domain.BEAN),
        BEAN_ADD_BATCH(Domain.BEAN),
        BEAN_FLAVOR(Domain.BEAN),
        BEAN_EDIT(Domain.BEAN),
        SEQUENCE_CREATE(Domain.SEQUENCE),
        SEQUENCE_REPLACE(Domain.SEQUENCE),
        SEQUENCE_COPY_PRESET(Domain.SEQUENCE),
        BREW_REVIEW(Domain.BREW_REVIEW),
    }

    val domain: Domain get() = kind.domain

    data class BeanEditSnapshot(
        val beanName: String,
        val flavorNotes: String = "",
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
        val defaultDoseMg: Long? = null,
        val rating: Int? = null,
        val brewNotes: String = "",
        val lotCode: String = "",
        val priceCents: Long? = null,
        val currency: String = "",
        val storageStatus: String = BeanMetadataStore.STATUS_STOCK,
        val remark: String = "",
        val roastedOn: String? = null,
        val openedOn: String? = null,
        val defaultCurveId: String = "",
    ) {
        companion object {
            fun from(
                batch: BeanBatch,
                beanMeta: BeanMetadataStore.Metadata,
                batchMeta: BeanMetadataStore.BatchMetadata,
            ): BeanEditSnapshot {
                val price = batchMeta.priceCents?.takeIf { it > 0L }
                val currency = if (price != null) {
                    batchMeta.currency.ifBlank { BeanMetadataStore.DEFAULT_CURRENCY }
                } else ""
                return BeanEditSnapshot(
                    beanName = beanMeta.displayName.ifEmpty { batch.bean.name },
                    flavorNotes = beanMeta.flavorNotes,
                    roaster = beanMeta.roaster,
                    country = beanMeta.country,
                    region = beanMeta.region,
                    farm = beanMeta.farm,
                    process = beanMeta.process,
                    variety = beanMeta.variety,
                    altitude = beanMeta.altitude,
                    roastLevel = beanMeta.roastLevel,
                    agtron = beanMeta.agtron,
                    restDays = beanMeta.restDays,
                    peakDays = beanMeta.peakDays,
                    brewStyle = beanMeta.brewStyle,
                    defaultDoseMg = beanMeta.defaultDoseMg?.takeIf { it > 0L },
                    rating = beanMeta.rating,
                    brewNotes = beanMeta.brewNotes,
                    lotCode = batchMeta.lotCode,
                    priceCents = price,
                    currency = currency,
                    storageStatus = BeanMetadataStore.effectiveStorageStatus(batchMeta),
                    remark = batchMeta.remark,
                    roastedOn = BeanMetadataStore.effectiveRoastedOn(batch, batchMeta)?.toString(),
                    openedOn = BeanMetadataStore.effectiveOpenedOn(batch, batchMeta)?.toString(),
                    defaultCurveId = beanMeta.defaultCurveId,
                )
            }
        }
    }

    data class BeanProposal(
        val operation: String,
        val beanId: String?,
        val beanName: String,
        val initialMg: Long?,
        val flavorNotes: String?,
        val purchasedOn: String?,
        val roastedOn: String?,
        val openedOn: String?,
        val previousFlavor: String? = null,
        val batchId: String? = null,
        val roaster: String? = null,
        val country: String? = null,
        val region: String? = null,
        val farm: String? = null,
        val process: String? = null,
        val variety: String? = null,
        val altitude: String? = null,
        val roastLevel: String? = null,
        val agtron: Int? = null,
        val restDays: Int? = null,
        val peakDays: Int? = null,
        val brewStyle: String? = null,
        val defaultDoseMg: Long? = null,
        val rating: Int? = null,
        val brewNotes: String? = null,
        val lotCode: String? = null,
        val priceCents: Long? = null,
        val currency: String? = null,
        val storageStatus: String? = null,
        val remark: String? = null,
        val defaultCurveId: String? = null,
        val editBaseline: BeanEditSnapshot? = null,
    ) {
        fun hasV3RoastFields(): Boolean = !roaster.isNullOrBlank() || !roastLevel.isNullOrBlank() ||
            agtron != null || !brewStyle.isNullOrBlank() || defaultDoseMg != null || defaultCurveId != null

        fun hasV3OriginFields(): Boolean = !country.isNullOrBlank() || !region.isNullOrBlank() ||
            !farm.isNullOrBlank() || !altitude.isNullOrBlank() || !process.isNullOrBlank() ||
            !variety.isNullOrBlank() || !lotCode.isNullOrBlank()

        fun hasV3TastingFields(): Boolean = restDays != null || peakDays != null ||
            priceCents != null || rating != null || !brewNotes.isNullOrBlank() ||
            !remark.isNullOrBlank() || !storageStatus.isNullOrBlank()
    }

    data class SequenceProposal(
        val operation: String,
        val sourcePresetId: String?,
        val before: CurveSequenceDocument?,
        val after: CurveSequenceDocument,
    )

    data class BrewReviewProposal(
        val shotId: String,
        val curveId: String,
        val startedAtMs: Long,
        val before: BrewJournal.Notes,
        val after: BrewJournal.Notes,
    )

    override fun toString() = "AiActionCard(${kind.name})"
    override fun equals(other: Any?) = other is AiActionCard && kind == other.kind &&
        fingerprint == other.fingerprint && payloadJson == other.payloadJson && baselineJson == other.baselineJson
    override fun hashCode() = listOf(kind, fingerprint, payloadJson, baselineJson).hashCode()

    fun beanProposal(): BeanProposal? = if (domain != Domain.BEAN) null else decodeBean(kind, JSONObject(payloadJson), baselineJson?.let(::JSONObject))
    fun sequenceProposal(): SequenceProposal? = if (domain != Domain.SEQUENCE) null else decodeSequence(kind, JSONObject(payloadJson), baselineJson?.let(::JSONObject))
    fun reviewProposal(): BrewReviewProposal? = if (domain != Domain.BREW_REVIEW) null else decodeReview(JSONObject(payloadJson), baselineJson?.let(::JSONObject))

    fun encode(): JSONObject = JSONObject()
        .put("schema", 1)
        .put("kind", kind.name)
        .put("fingerprint", fingerprint)
        .put("payload", payloadJson)
        .put("baseline", baselineJson ?: JSONObject.NULL)

    companion object {
        const val MAX_CARDS_PER_TURN = 2
        const val MAX_PAYLOAD_BYTES = 48 * 1024
        const val MAX_BASELINE_BYTES = 48 * 1024
        const val MAX_ENCODED_BYTES = 96 * 1024
        const val MAX_ARGUMENT_BYTES = 24 * 1024

        private val REQUIRED_NOTE_KEYS = setOf(
            "beanId", "beanName", "doseMg", "grind", "curveExpectation", "taste", "nextAdjustment",
        )
        private val ALLOWED_NOTE_KEYS = REQUIRED_NOTE_KEYS + setOf("rating", "notesUpdatedAtMs")

        private val REQUIRED_BEAN_PAYLOAD_KEYS = setOf(
            "operation", "beanId", "beanName", "initialMg", "flavorNotes", "purchasedOn", "roastedOn", "openedOn",
        )
        private val OPTIONAL_BEAN_V3_KEYS = setOf(
            "batchId", "roaster", "country", "region", "farm", "process", "variety", "altitude",
            "roastLevel", "agtron", "restDays", "peakDays", "brewStyle", "defaultDoseMg", "rating",
            "brewNotes", "lotCode", "priceCents", "currency", "storageStatus", "remark", "defaultCurveId",
        )
        private val ALLOWED_BEAN_PAYLOAD_KEYS = REQUIRED_BEAN_PAYLOAD_KEYS + OPTIONAL_BEAN_V3_KEYS

        private val ALLOWED_EDIT_SNAPSHOT_KEYS = setOf(
            "beanName", "flavorNotes", "roaster", "country", "region", "farm", "process", "variety",
            "altitude", "roastLevel", "agtron", "restDays", "peakDays", "brewStyle", "defaultDoseMg",
            "rating", "brewNotes", "lotCode", "priceCents", "currency", "storageStatus", "remark",
            "roastedOn", "openedOn", "defaultCurveId",
        )

        fun bean(proposal: BeanProposal): AiActionCard {
            val kind = when (proposal.operation) {
                "create_bean_batch" -> Kind.BEAN_CREATE
                "add_batch_to_bean" -> Kind.BEAN_ADD_BATCH
                "update_bean_flavor" -> Kind.BEAN_FLAVOR
                "edit_bean_batch" -> Kind.BEAN_EDIT
                else -> error("Unsupported bean operation")
            }
            val payloadObj = JSONObject()
                .put("operation", proposal.operation)
                .put("beanId", proposal.beanId ?: JSONObject.NULL)
                .put("beanName", proposal.beanName)
                .put("initialMg", proposal.initialMg ?: JSONObject.NULL)
                .put("flavorNotes", proposal.flavorNotes ?: JSONObject.NULL)
                .put("purchasedOn", proposal.purchasedOn ?: JSONObject.NULL)
                .put("roastedOn", proposal.roastedOn ?: JSONObject.NULL)
                .put("openedOn", proposal.openedOn ?: JSONObject.NULL)
            proposal.batchId?.let { payloadObj.put("batchId", it) }
            proposal.roaster?.let { payloadObj.put("roaster", it) }
            proposal.country?.let { payloadObj.put("country", it) }
            proposal.region?.let { payloadObj.put("region", it) }
            proposal.farm?.let { payloadObj.put("farm", it) }
            proposal.process?.let { payloadObj.put("process", it) }
            proposal.variety?.let { payloadObj.put("variety", it) }
            proposal.altitude?.let { payloadObj.put("altitude", it) }
            proposal.roastLevel?.let { payloadObj.put("roastLevel", it) }
            proposal.agtron?.let { payloadObj.put("agtron", it) }
            proposal.restDays?.let { payloadObj.put("restDays", it) }
            proposal.peakDays?.let { payloadObj.put("peakDays", it) }
            proposal.brewStyle?.let { payloadObj.put("brewStyle", it) }
            proposal.defaultDoseMg?.let { payloadObj.put("defaultDoseMg", it) }
            proposal.rating?.let { payloadObj.put("rating", it) }
            proposal.brewNotes?.let { payloadObj.put("brewNotes", it) }
            proposal.lotCode?.let { payloadObj.put("lotCode", it) }
            proposal.priceCents?.let { payloadObj.put("priceCents", it) }
            proposal.currency?.let { payloadObj.put("currency", it) }
            proposal.storageStatus?.let { payloadObj.put("storageStatus", it) }
            proposal.remark?.let { payloadObj.put("remark", it) }
            proposal.defaultCurveId?.let { payloadObj.put("defaultCurveId", it) }
            val payload = payloadObj.toString()
            val baseline = when (kind) {
                Kind.BEAN_CREATE -> null
                Kind.BEAN_EDIT -> JSONObject()
                    .put("beanId", requireNotNull(proposal.beanId))
                    .put("batchId", requireNotNull(proposal.batchId))
                    .put("before", encodeBeanEditSnapshot(requireNotNull(proposal.editBaseline)))
                    .toString()
                else -> JSONObject()
                    .put("beanId", requireNotNull(proposal.beanId))
                    .put("beanName", proposal.beanName)
                    .put("previousFlavor", proposal.previousFlavor ?: JSONObject.NULL)
                    .toString()
            }
            return make(kind, payload, baseline)
        }

        fun sequence(proposal: SequenceProposal): AiActionCard {
            val kind = when (proposal.operation) {
                "create" -> Kind.SEQUENCE_CREATE
                "replace" -> Kind.SEQUENCE_REPLACE
                "copy_from_preset" -> Kind.SEQUENCE_COPY_PRESET
                else -> error("Unsupported sequence operation")
            }
            val payload = JSONObject()
                .put("operation", proposal.operation)
                .put("sourcePresetId", proposal.sourcePresetId ?: JSONObject.NULL)
                .put("after", proposal.after.encode())
                .toString()
            val baseline = proposal.before?.let { JSONObject().put("before", it.encode()).toString() }
            return make(kind, payload, baseline)
        }

        fun brewReview(proposal: BrewReviewProposal): AiActionCard {
            val payload = JSONObject()
                .put("shotId", proposal.shotId)
                .put("curveId", proposal.curveId)
                .put("startedAtMs", proposal.startedAtMs)
                .put("after", encodeNotes(proposal.after))
                .toString()
            val baseline = JSONObject()
                .put("before", encodeNotes(proposal.before))
                .toString()
            return make(Kind.BREW_REVIEW, payload, baseline)
        }

        fun decode(value: JSONObject): AiActionCard {
            require(value.toString().toByteArray(Charsets.UTF_8).size <= MAX_ENCODED_BYTES)
            require(value.keys().asSequence().toSet() == setOf("schema", "kind", "fingerprint", "payload", "baseline"))
            require(value.getInt("schema") == 1)
            val kind = Kind.valueOf(value.getString("kind"))
            val payload = value.getString("payload")
            val baseline = if (value.isNull("baseline")) null else value.getString("baseline")
            val card = make(kind, payload, baseline)
            require(card.fingerprint == value.getString("fingerprint"))
            return card
        }

        private fun make(kind: Kind, payload: String, baseline: String?): AiActionCard {
            require(payload.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES)
            require(baseline == null || baseline.toByteArray(Charsets.UTF_8).size <= MAX_BASELINE_BYTES)
            when (kind.domain) {
                Domain.BEAN -> decodeBean(kind, JSONObject(payload), baseline?.let(::JSONObject))
                Domain.SEQUENCE -> decodeSequence(kind, JSONObject(payload), baseline?.let(::JSONObject))
                Domain.BREW_REVIEW -> decodeReview(JSONObject(payload), baseline?.let(::JSONObject))
            }
            val bytes = "${kind.name}\n$payload\n${baseline ?: ""}".toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            return AiActionCard(kind, digest, payload, baseline).also { card ->
                require(card.encode().toString().toByteArray(Charsets.UTF_8).size <= MAX_ENCODED_BYTES)
            }
        }

        private fun encodeNotes(notes: BrewJournal.Notes): JSONObject = JSONObject()
            .put("beanId", notes.beanId ?: JSONObject.NULL)
            .put("beanName", notes.beanName ?: JSONObject.NULL)
            .put("doseMg", notes.doseMg ?: JSONObject.NULL)
            .put("grind", notes.grind)
            .put("curveExpectation", notes.curveExpectation)
            .put("taste", notes.taste)
            .put("nextAdjustment", notes.nextAdjustment)
            .apply {
                notes.rating?.let { put("rating", it) }
                notes.notesUpdatedAtMs?.let { put("notesUpdatedAtMs", it) }
            }

        private fun strictOptLong(o: JSONObject, key: String): Long? {
            if (!o.has(key) || o.isNull(key)) return null
            val raw = o.get(key)
            require(raw is Int || raw is Long) { "$key must be integer" }
            return (raw as Number).toLong()
        }

        private fun strictOptString(o: JSONObject, key: String): String? {
            if (!o.has(key) || o.isNull(key)) return null
            val raw = o.get(key)
            require(raw is String) { "$key must be string" }
            return raw
        }

        private fun decodeNotes(o: JSONObject): BrewJournal.Notes {
            val keys = o.keys().asSequence().toSet()
            require(keys.containsAll(REQUIRED_NOTE_KEYS) && keys.all { it in ALLOWED_NOTE_KEYS })
            val beanId = strictOptString(o, "beanId")
            val beanName = strictOptString(o, "beanName")
            require((beanId == null) == (beanName == null))
            val doseMg = strictOptLong(o, "doseMg")?.also { require(it > 0L) }
            val rating = strictOptLong(o, "rating")?.also { require(it in 1L..5L) }?.toInt()
            val notesUpdatedAtMs = strictOptLong(o, "notesUpdatedAtMs")?.also { require(it >= 0L) }
            return BrewJournal.Notes(
                beanId = beanId,
                beanName = beanName,
                doseMg = doseMg,
                grind = requireNotNull(strictOptString(o, "grind")),
                curveExpectation = requireNotNull(strictOptString(o, "curveExpectation")),
                taste = requireNotNull(strictOptString(o, "taste")),
                nextAdjustment = requireNotNull(strictOptString(o, "nextAdjustment")),
                rating = rating,
                notesUpdatedAtMs = notesUpdatedAtMs,
            )
        }

        private fun encodeBeanEditSnapshot(s: BeanEditSnapshot): JSONObject = JSONObject()
            .put("beanName", s.beanName)
            .apply {
                if (s.flavorNotes.isNotEmpty()) put("flavorNotes", s.flavorNotes)
                if (s.roaster.isNotEmpty()) put("roaster", s.roaster)
                if (s.country.isNotEmpty()) put("country", s.country)
                if (s.region.isNotEmpty()) put("region", s.region)
                if (s.farm.isNotEmpty()) put("farm", s.farm)
                if (s.process.isNotEmpty()) put("process", s.process)
                if (s.variety.isNotEmpty()) put("variety", s.variety)
                if (s.altitude.isNotEmpty()) put("altitude", s.altitude)
                if (s.roastLevel.isNotEmpty()) put("roastLevel", s.roastLevel)
                s.agtron?.let { put("agtron", it) }
                s.restDays?.let { put("restDays", it) }
                s.peakDays?.let { put("peakDays", it) }
                if (s.brewStyle.isNotEmpty()) put("brewStyle", s.brewStyle)
                s.defaultDoseMg?.let { put("defaultDoseMg", it) }
                s.rating?.let { put("rating", it) }
                if (s.brewNotes.isNotEmpty()) put("brewNotes", s.brewNotes)
                if (s.lotCode.isNotEmpty()) put("lotCode", s.lotCode)
                s.priceCents?.let { put("priceCents", it) }
                if (s.currency.isNotEmpty()) put("currency", s.currency)
                if (s.storageStatus.isNotEmpty()) put("storageStatus", s.storageStatus)
                if (s.remark.isNotEmpty()) put("remark", s.remark)
                s.roastedOn?.let { put("roastedOn", it) }
                s.openedOn?.let { put("openedOn", it) }
                if (s.defaultCurveId.isNotEmpty()) put("defaultCurveId", s.defaultCurveId)
            }

        private fun decodeBeanEditSnapshot(o: JSONObject): BeanEditSnapshot {
            val keys = o.keys().asSequence().toSet()
            require("beanName" in keys && keys.all { it in ALLOWED_EDIT_SNAPSHOT_KEYS })
            val beanName = requireNotNull(strictOptString(o, "beanName"))
            require(isSafeSingleLine(beanName, 200))
            val flavorNotes = strictOptString(o, "flavorNotes")?.also {
                require(it == BeanMetadataStore.normalizeFlavor(it) && isSafeMultiLine(it, BeanMetadataStore.MAX_FLAVOR_CHARS))
            } ?: ""
            val roaster = strictOptString(o, "roaster")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_ROASTER_CHARS))
            } ?: ""
            val country = strictOptString(o, "country")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_COUNTRY_CHARS))
            } ?: ""
            val region = strictOptString(o, "region")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_REGION_CHARS))
            } ?: ""
            val farm = strictOptString(o, "farm")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_FARM_CHARS))
            } ?: ""
            val process = strictOptString(o, "process")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_PROCESS_CHARS))
            } ?: ""
            val variety = strictOptString(o, "variety")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_VARIETY_CHARS))
            } ?: ""
            val altitude = strictOptString(o, "altitude")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_ALTITUDE_CHARS))
            } ?: ""
            val roastLevel = strictOptString(o, "roastLevel")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_ROAST_LEVEL_CHARS))
            } ?: ""
            val agtron = strictOptLong(o, "agtron")?.also { require(it in 1L..BeanMetadataStore.MAX_AGTRON.toLong()) }?.toInt()
            val restDays = strictOptLong(o, "restDays")?.also { require(it in 0L..BeanMetadataStore.MAX_REST_DAYS.toLong()) }?.toInt()
            val peakDays = strictOptLong(o, "peakDays")?.also { require(it in 0L..BeanMetadataStore.MAX_PEAK_DAYS.toLong()) }?.toInt()
            val brewStyle = strictOptString(o, "brewStyle")?.also {
                require(it == BeanMetadataStore.normalizeBrewStyle(it))
            } ?: ""
            val defaultDoseMg = strictOptLong(o, "defaultDoseMg")?.also { require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) }
            val rating = strictOptLong(o, "rating")?.also { require(it in 1L..5L) }?.toInt()
            val brewNotes = strictOptString(o, "brewNotes")?.also {
                require(isSafeMultiLine(it, BeanMetadataStore.MAX_BREW_NOTES_CHARS))
            } ?: ""
            val lotCode = strictOptString(o, "lotCode")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_LOT_CODE_CHARS))
            } ?: ""
            val priceCents = strictOptLong(o, "priceCents")?.also { require(it in 1L..BeanMetadataStore.MAX_PRICE_CENTS) }
            val currency = strictOptString(o, "currency")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_CURRENCY_CHARS))
            } ?: ""
            val storageStatus = strictOptString(o, "storageStatus")?.also {
                require(it == BeanMetadataStore.normalizeStorageStatus(it))
            } ?: BeanMetadataStore.STATUS_STOCK
            val remark = strictOptString(o, "remark")?.also {
                require(isSafeMultiLine(it, BeanMetadataStore.MAX_REMARK_CHARS))
            } ?: ""
            val roastedOn = strictOptString(o, "roastedOn")?.also { require(isValidIsoDate(it)) }
            val openedOn = strictOptString(o, "openedOn")?.also { require(isValidIsoDate(it)) }
            val defaultCurveId = strictOptString(o, "defaultCurveId")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_CURVE_ID_CHARS))
            } ?: ""
            return BeanEditSnapshot(
                beanName = beanName,
                flavorNotes = flavorNotes,
                roaster = roaster,
                country = country,
                region = region,
                farm = farm,
                process = process,
                variety = variety,
                altitude = altitude,
                roastLevel = roastLevel,
                agtron = agtron,
                restDays = restDays,
                peakDays = peakDays,
                brewStyle = brewStyle,
                defaultDoseMg = defaultDoseMg,
                rating = rating,
                brewNotes = brewNotes,
                lotCode = lotCode,
                priceCents = priceCents,
                currency = currency,
                storageStatus = storageStatus,
                remark = remark,
                roastedOn = roastedOn,
                openedOn = openedOn,
                defaultCurveId = defaultCurveId,
            )
        }

        private fun decodeBean(kind: Kind, p: JSONObject, b: JSONObject?): BeanProposal {
            val keys = p.keys().asSequence().toSet()
            require(keys.containsAll(REQUIRED_BEAN_PAYLOAD_KEYS) && keys.all { it in ALLOWED_BEAN_PAYLOAD_KEYS })
            val op = requireNotNull(strictOptString(p, "operation"))
            val beanId = strictOptString(p, "beanId")
            val beanName = requireNotNull(strictOptString(p, "beanName"))
            val initialMg = strictOptLong(p, "initialMg")
            val flavor = strictOptString(p, "flavorNotes")
            val purchased = strictOptString(p, "purchasedOn")
            val roasted = strictOptString(p, "roastedOn")
            val opened = strictOptString(p, "openedOn")
            val batchId = strictOptString(p, "batchId")
            val roaster = strictOptString(p, "roaster")
            val country = strictOptString(p, "country")
            val region = strictOptString(p, "region")
            val farm = strictOptString(p, "farm")
            val process = strictOptString(p, "process")
            val variety = strictOptString(p, "variety")
            val altitude = strictOptString(p, "altitude")
            val roastLevel = strictOptString(p, "roastLevel")
            val agtron = strictOptLong(p, "agtron")?.also { require(it in 1L..BeanMetadataStore.MAX_AGTRON.toLong()) }?.toInt()
            val restDays = strictOptLong(p, "restDays")?.also { require(it in 0L..BeanMetadataStore.MAX_REST_DAYS.toLong()) }?.toInt()
            val peakDays = strictOptLong(p, "peakDays")?.also { require(it in 0L..BeanMetadataStore.MAX_PEAK_DAYS.toLong()) }?.toInt()
            val brewStyle = strictOptString(p, "brewStyle")?.also {
                require(it.isNotEmpty() && it == BeanMetadataStore.normalizeBrewStyle(it))
            }
            val defaultDoseMg = strictOptLong(p, "defaultDoseMg")?.also { require(it in 1L..BeanMetadataStore.MAX_DOSE_MG) }
            val rating = strictOptLong(p, "rating")?.also { require(it in 1L..5L) }?.toInt()
            val brewNotes = strictOptString(p, "brewNotes")?.also {
                require(isSafeMultiLine(it, BeanMetadataStore.MAX_BREW_NOTES_CHARS))
            }
            val lotCode = strictOptString(p, "lotCode")?.also {
                require(isSafeSingleLine(it, BeanMetadataStore.MAX_LOT_CODE_CHARS))
            }
            val priceCents = strictOptLong(p, "priceCents")?.also { require(it in 1L..BeanMetadataStore.MAX_PRICE_CENTS) }
            val currency = strictOptString(p, "currency")?.also {
                require(isSafeSingleLine(it, BeanMetadataStore.MAX_CURRENCY_CHARS))
            }
            val storageStatus = strictOptString(p, "storageStatus")?.also {
                require(it.isNotEmpty() && it == BeanMetadataStore.normalizeStorageStatus(it))
            }
            val remark = strictOptString(p, "remark")?.also {
                require(isSafeMultiLine(it, BeanMetadataStore.MAX_REMARK_CHARS))
            }
            val defaultCurveId = strictOptString(p, "defaultCurveId")?.also {
                require(it.isEmpty() || isSafeSingleLine(it, BeanMetadataStore.MAX_CURVE_ID_CHARS))
            }

            require(isSafeSingleLine(beanName, if (kind == Kind.BEAN_EDIT) BeanMetadataStore.MAX_DISPLAY_NAME_CHARS else 200))
            flavor?.let { require(it == BeanMetadataStore.normalizeFlavor(it) && isSafeMultiLine(it, BeanMetadataStore.MAX_FLAVOR_CHARS)) }
            roaster?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_ROASTER_CHARS)) }
            country?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_COUNTRY_CHARS)) }
            region?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_REGION_CHARS)) }
            farm?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_FARM_CHARS)) }
            process?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_PROCESS_CHARS)) }
            variety?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_VARIETY_CHARS)) }
            altitude?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_ALTITUDE_CHARS)) }
            roastLevel?.let { require(isSafeSingleLine(it, BeanMetadataStore.MAX_ROAST_LEVEL_CHARS)) }
            listOfNotNull(purchased, roasted, opened).forEach { require(isValidIsoDate(it)) }

            val hasAnyV3 = listOf<Any?>(
                batchId, roaster, country, region, farm, process, variety, altitude, roastLevel,
                agtron, restDays, peakDays, brewStyle, defaultDoseMg, rating, brewNotes,
                lotCode, priceCents, currency, storageStatus, remark, defaultCurveId,
            ).any { it != null }

            var prevFlavor: String? = null
            var editBaseline: BeanEditSnapshot? = null
            when (kind) {
                Kind.BEAN_CREATE -> {
                    require(op == "create_bean_batch" && beanId == null && batchId == null && b == null)
                    require(initialMg != null && initialMg in 1L..100_000_000L)
                }
                Kind.BEAN_ADD_BATCH -> {
                    require(op == "add_batch_to_bean" && !beanId.isNullOrBlank() && beanId.length <= 256 && batchId == null && b != null)
                    require(initialMg != null && initialMg in 1L..100_000_000L)
                    require(b.keys().asSequence().toSet() == setOf("beanId", "beanName", "previousFlavor"))
                    require(b.getString("beanId") == beanId && b.getString("beanName") == beanName)
                    prevFlavor = strictOptString(b, "previousFlavor")
                }
                Kind.BEAN_FLAVOR -> {
                    require(op == "update_bean_flavor" && !beanId.isNullOrBlank() && beanId.length <= 256 && b != null)
                    require(initialMg == null && purchased == null && roasted == null && opened == null && flavor != null && !hasAnyV3)
                    require(b.keys().asSequence().toSet() == setOf("beanId", "beanName", "previousFlavor"))
                    require(b.getString("beanId") == beanId && b.getString("beanName") == beanName)
                    prevFlavor = strictOptString(b, "previousFlavor")
                }
                Kind.BEAN_EDIT -> {
                    require(op == "edit_bean_batch" && !beanId.isNullOrBlank() && beanId.length <= 256)
                    require(!batchId.isNullOrBlank() && batchId.length <= 256 && initialMg == null && purchased == null && b != null)
                    require(b.keys().asSequence().toSet() == setOf("beanId", "batchId", "before"))
                    require(b.getString("beanId") == beanId && b.getString("batchId") == batchId)
                    editBaseline = decodeBeanEditSnapshot(b.getJSONObject("before"))
                }
                else -> error("Invalid bean card kind")
            }
            return BeanProposal(
                operation = op,
                beanId = beanId,
                beanName = beanName,
                initialMg = initialMg,
                flavorNotes = flavor,
                purchasedOn = purchased,
                roastedOn = roasted,
                openedOn = opened,
                previousFlavor = prevFlavor,
                batchId = batchId,
                roaster = roaster,
                country = country,
                region = region,
                farm = farm,
                process = process,
                variety = variety,
                altitude = altitude,
                roastLevel = roastLevel,
                agtron = agtron,
                restDays = restDays,
                peakDays = peakDays,
                brewStyle = brewStyle,
                defaultDoseMg = defaultDoseMg,
                rating = rating,
                brewNotes = brewNotes,
                lotCode = lotCode,
                priceCents = priceCents,
                currency = currency,
                storageStatus = storageStatus,
                remark = remark,
                defaultCurveId = defaultCurveId,
                editBaseline = editBaseline,
            )
        }

        private fun decodeSequence(kind: Kind, p: JSONObject, b: JSONObject?): SequenceProposal {
            require(p.keys().asSequence().toSet() == setOf("operation", "sourcePresetId", "after"))
            val op = p.getString("operation")
            val sourcePresetId = if (p.isNull("sourcePresetId")) null else p.getString("sourcePresetId")
            val after = CurveSequenceDocument.decode(p.getString("after"))
            require(after.isUserEditable && isSafeSingleLine(after.name, 100))
            val before = b?.let {
                require(it.keys().asSequence().toSet() == setOf("before"))
                CurveSequenceDocument.decode(it.getString("before"))
            }
            when (kind) {
                Kind.SEQUENCE_CREATE -> require(op == "create" && sourcePresetId == null && before == null)
                Kind.SEQUENCE_REPLACE -> require(op == "replace" && sourcePresetId == null && before != null && before.isUserEditable && before.id == after.id)
                Kind.SEQUENCE_COPY_PRESET -> require(op == "copy_from_preset" && sourcePresetId != null && CurveSequenceDocument.isPresetId(sourcePresetId) && before != null && before.isPreset && before.id == sourcePresetId)
                else -> error("Invalid sequence card kind")
            }
            return SequenceProposal(op, sourcePresetId, before, after)
        }

        private fun decodeReview(p: JSONObject, b: JSONObject?): BrewReviewProposal {
            require(p.keys().asSequence().toSet() == setOf("shotId", "curveId", "startedAtMs", "after"))
            require(b != null && b.keys().asSequence().toSet() == setOf("before"))
            val shotId = p.getString("shotId")
            require(AiExtractionSamples.validId(shotId))
            val curveId = p.getString("curveId")
            require(curveId.isNotBlank() && curveId.length <= 256)
            val startedAtMs = p.getLong("startedAtMs")
            require(startedAtMs >= 0L)
            val before = decodeNotes(b.getJSONObject("before"))
            val after = decodeNotes(p.getJSONObject("after"))
            require(before != after)
            return BrewReviewProposal(shotId, curveId, startedAtMs, before, after)
        }

        internal fun isSafeSingleLine(value: String, maxChars: Int): Boolean =
            value.isNotBlank() && value.length <= maxChars && value.none {
                Character.isISOControl(it) || Character.getType(it) in setOf(
                    Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
                )
            }

        internal fun isSafeMultiLine(value: String, maxChars: Int): Boolean =
            value.length <= maxChars && value.none {
                (Character.isISOControl(it) && it != '\n' && it != '\r') || Character.getType(it) in setOf(
                    Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
                )
            }

        internal fun isValidIsoDate(value: String): Boolean =
            Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(value) && runCatching { LocalDate.parse(value) }.isSuccess
    }
}

/** Validates and stages non-curve proposal drafts per turn. Never writes to disk. */
internal class AiActionProposalCoordinator(
    private val findBean: (String) -> Bean? = { null },
    private val beanFlavor: (String) -> String? = { null },
    private val findBatch: (String) -> BeanBatch? = { null },
    private val beanMetadata: (String) -> BeanMetadataStore.Metadata = { BeanMetadataStore.Metadata() },
    private val batchMetadata: (String) -> BeanMetadataStore.BatchMetadata = { BeanMetadataStore.BatchMetadata() },
    private val findUserSequence: (String) -> CurveSequenceDocument? = { null },
    private val findPresetSequence: (String) -> CurveSequenceDocument? = { null },
    private val findShot: (String) -> BrewJournal.Entry? = { null },
    private val resolveBindableCurve: (String) -> String? = { null },
    private val selectedHistoryId: String? = null,
    private val otherPendingCount: () -> Int = { 0 },
) {
    private val pending = linkedMapOf<AiActionCard.Domain, AiActionCard>()
    private var activeEpoch: AiCurveWriteCoordinator.Epoch? = null
    private var lastError: String? = null

    @Synchronized
    fun lastErrorMessage(): String? = lastError

    @Synchronized
    fun cancel() {
        pending.clear()
        activeEpoch = null
        lastError = null
    }

    @Synchronized
    fun snapshot(epoch: AiCurveWriteCoordinator.Epoch): List<AiActionCard> =
        if (activeEpoch == epoch) pending.values.toList() else emptyList()

    @Synchronized
    fun proposeBean(argumentsJson: String, epoch: AiCurveWriteCoordinator.Epoch): AiCurveProposalStatus =
        stage(AiActionCard.Domain.BEAN, epoch, argumentsJson) { root ->
            val op = CurveDocumentJson.string(root, "operation")
            val v3OptionalKeys = setOf(
                "roaster", "country", "region", "farm", "process", "variety", "altitude",
                "roastLevel", "agtron", "restDays", "peakDays", "brewStyle", "defaultDoseGrams",
                "rating", "brewNotes", "lotCode", "priceYuan", "priceCents", "currency",
                "storageStatus", "remark", "defaultCurveId",
            )
            val allowed = when (op) {
                "create_bean_batch" -> setOf("operation", "beanName", "initialGrams", "flavorNotes", "purchasedOn", "roastedOn", "openedOn") + v3OptionalKeys
                "add_batch_to_bean" -> setOf("operation", "beanId", "initialGrams", "flavorNotes", "purchasedOn", "roastedOn", "openedOn") + v3OptionalKeys
                "update_bean_flavor" -> setOf("operation", "beanId", "flavorNotes")
                "edit_bean_batch" -> setOf("operation", "batchId", "beanName", "flavorNotes", "roastedOn", "openedOn") + v3OptionalKeys
                else -> error("Unsupported operation")
            }
            val unexpected = root.keys().asSequence().filter { it !in allowed }.toList()
            require(unexpected.isEmpty()) { "Unexpected keys: ${unexpected.joinToString(", ")}" }
            when (op) {
                "create_bean_batch" -> {
                    val name = CurveDocumentJson.string(root, "beanName").trim()
                    require(AiActionCard.isSafeSingleLine(name, 200))
                    val mg = parsePositiveGramsToMg(root.get("initialGrams"), 100_000.0)
                    val flavor = optionalNormalizedFlavor(root)
                    val purchased = optionalIsoDate(root, "purchasedOn")
                    val roasted = optionalIsoDate(root, "roastedOn")
                    val opened = optionalIsoDate(root, "openedOn")
                    val v3 = parseOptionalBeanV3(root)
                    val defaultCurveId = when (val curveEdit = parseDefaultCurveEdit(root)) {
                        DefaultCurveEdit.Omitted, DefaultCurveEdit.Clear -> null
                        is DefaultCurveEdit.Bind -> curveEdit.curveId
                    }
                    AiActionCard.bean(
                        AiActionCard.BeanProposal(
                            operation = op,
                            beanId = null,
                            beanName = name,
                            initialMg = mg,
                            flavorNotes = flavor,
                            purchasedOn = purchased,
                            roastedOn = roasted,
                            openedOn = opened,
                            previousFlavor = null,
                            roaster = v3.roaster,
                            country = v3.country,
                            region = v3.region,
                            farm = v3.farm,
                            process = v3.process,
                            variety = v3.variety,
                            altitude = v3.altitude,
                            roastLevel = v3.roastLevel,
                            agtron = v3.agtron,
                            restDays = v3.restDays,
                            peakDays = v3.peakDays,
                            brewStyle = v3.brewStyle,
                            defaultDoseMg = v3.defaultDoseMg,
                            rating = v3.rating,
                            brewNotes = v3.brewNotes,
                            lotCode = v3.lotCode,
                            priceCents = v3.priceCents,
                            currency = v3.currency,
                            storageStatus = v3.storageStatus,
                            remark = v3.remark,
                            defaultCurveId = defaultCurveId,
                        ),
                    )
                }
                "add_batch_to_bean" -> {
                    val beanId = CurveDocumentJson.string(root, "beanId")
                    val bean = requireNotNull(findBean(beanId)) { "Bean not found" }
                    val mg = parsePositiveGramsToMg(root.get("initialGrams"), 100_000.0)
                    val flavor = optionalNormalizedFlavor(root)
                    val purchased = optionalIsoDate(root, "purchasedOn")
                    val roasted = optionalIsoDate(root, "roastedOn")
                    val opened = optionalIsoDate(root, "openedOn")
                    val previousFlavor = beanFlavor(bean.id)
                    val v3 = parseOptionalBeanV3(root)
                    val existingCurveId = beanMetadata(bean.id).defaultCurveId
                    val defaultCurveId = when (val curveEdit = parseDefaultCurveEdit(root)) {
                        DefaultCurveEdit.Omitted -> null
                        DefaultCurveEdit.Clear -> if (existingCurveId.isNotEmpty()) "" else null
                        is DefaultCurveEdit.Bind -> curveEdit.curveId
                    }
                    AiActionCard.bean(
                        AiActionCard.BeanProposal(
                            operation = op,
                            beanId = bean.id,
                            beanName = bean.name,
                            initialMg = mg,
                            flavorNotes = flavor,
                            purchasedOn = purchased,
                            roastedOn = roasted,
                            openedOn = opened,
                            previousFlavor = previousFlavor,
                            roaster = v3.roaster,
                            country = v3.country,
                            region = v3.region,
                            farm = v3.farm,
                            process = v3.process,
                            variety = v3.variety,
                            altitude = v3.altitude,
                            roastLevel = v3.roastLevel,
                            agtron = v3.agtron,
                            restDays = v3.restDays,
                            peakDays = v3.peakDays,
                            brewStyle = v3.brewStyle,
                            defaultDoseMg = v3.defaultDoseMg,
                            rating = v3.rating,
                            brewNotes = v3.brewNotes,
                            lotCode = v3.lotCode,
                            priceCents = v3.priceCents,
                            currency = v3.currency,
                            storageStatus = v3.storageStatus,
                            remark = v3.remark,
                            defaultCurveId = defaultCurveId,
                        ),
                    )
                }
                "edit_bean_batch" -> {
                    val batchId = CurveDocumentJson.string(root, "batchId")
                    val batch = requireNotNull(findBatch(batchId)) { "Batch not found" }
                    val before = AiActionCard.BeanEditSnapshot.from(
                        batch = batch,
                        beanMeta = beanMetadata(batch.bean.id),
                        batchMeta = batchMetadata(batch.id),
                    )
                    val nextName = optionalSingleLine(root, "beanName", BeanMetadataStore.MAX_DISPLAY_NAME_CHARS)
                        ?: before.beanName
                    val nextFlavor = optionalNormalizedFlavor(root) ?: before.flavorNotes
                    val nextRoasted = optionalIsoDate(root, "roastedOn") ?: before.roastedOn
                    val nextOpened = optionalIsoDate(root, "openedOn") ?: before.openedOn
                    val v3 = parseOptionalBeanV3(root)
                    val nextDefaultCurveId = when (val curveEdit = parseDefaultCurveEdit(root)) {
                        DefaultCurveEdit.Omitted -> before.defaultCurveId
                        DefaultCurveEdit.Clear -> ""
                        is DefaultCurveEdit.Bind -> curveEdit.curveId
                    }
                    val nextPriceCents = v3.priceCents ?: before.priceCents
                    val nextCurrency = when {
                        v3.currency != null -> v3.currency
                        nextPriceCents != null -> before.currency.ifBlank { BeanMetadataStore.DEFAULT_CURRENCY }
                        else -> ""
                    }
                    val after = AiActionCard.BeanEditSnapshot(
                        beanName = nextName,
                        flavorNotes = nextFlavor,
                        roaster = v3.roaster ?: before.roaster,
                        country = v3.country ?: before.country,
                        region = v3.region ?: before.region,
                        farm = v3.farm ?: before.farm,
                        process = v3.process ?: before.process,
                        variety = v3.variety ?: before.variety,
                        altitude = v3.altitude ?: before.altitude,
                        roastLevel = v3.roastLevel ?: before.roastLevel,
                        agtron = v3.agtron ?: before.agtron,
                        restDays = v3.restDays ?: before.restDays,
                        peakDays = v3.peakDays ?: before.peakDays,
                        brewStyle = v3.brewStyle ?: before.brewStyle,
                        defaultDoseMg = v3.defaultDoseMg ?: before.defaultDoseMg,
                        rating = v3.rating ?: before.rating,
                        brewNotes = v3.brewNotes ?: before.brewNotes,
                        lotCode = v3.lotCode ?: before.lotCode,
                        priceCents = nextPriceCents,
                        currency = nextCurrency,
                        storageStatus = v3.storageStatus ?: before.storageStatus,
                        remark = v3.remark ?: before.remark,
                        roastedOn = nextRoasted,
                        openedOn = nextOpened,
                        defaultCurveId = nextDefaultCurveId,
                    )
                    require(after != before) { "Bean edit draft must change at least one field" }
                    val proposalDefaultCurveId = when {
                        after.defaultCurveId.isNotEmpty() -> after.defaultCurveId
                        before.defaultCurveId.isNotEmpty() -> ""
                        else -> null
                    }
                    AiActionCard.bean(
                        AiActionCard.BeanProposal(
                            operation = op,
                            beanId = batch.bean.id,
                            beanName = after.beanName,
                            initialMg = null,
                            flavorNotes = after.flavorNotes.ifEmpty { null },
                            purchasedOn = null,
                            roastedOn = after.roastedOn,
                            openedOn = after.openedOn,
                            previousFlavor = before.flavorNotes.ifEmpty { null },
                            batchId = batch.id,
                            roaster = after.roaster.ifEmpty { null },
                            country = after.country.ifEmpty { null },
                            region = after.region.ifEmpty { null },
                            farm = after.farm.ifEmpty { null },
                            process = after.process.ifEmpty { null },
                            variety = after.variety.ifEmpty { null },
                            altitude = after.altitude.ifEmpty { null },
                            roastLevel = after.roastLevel.ifEmpty { null },
                            agtron = after.agtron,
                            restDays = after.restDays,
                            peakDays = after.peakDays,
                            brewStyle = after.brewStyle.ifEmpty { null },
                            defaultDoseMg = after.defaultDoseMg,
                            rating = after.rating,
                            brewNotes = after.brewNotes.ifEmpty { null },
                            lotCode = after.lotCode.ifEmpty { null },
                            priceCents = after.priceCents,
                            currency = after.currency.ifEmpty { null },
                            storageStatus = after.storageStatus.ifEmpty { null },
                            remark = after.remark.ifEmpty { null },
                            defaultCurveId = proposalDefaultCurveId,
                            editBaseline = before,
                        ),
                    )
                }
                else -> {
                    val beanId = CurveDocumentJson.string(root, "beanId")
                    val bean = requireNotNull(findBean(beanId)) { "Bean not found" }
                    require(root.has("flavorNotes") && !root.isNull("flavorNotes"))
                    val rawFlavor = CurveDocumentJson.string(root, "flavorNotes")
                    require(AiActionCard.isSafeMultiLine(rawFlavor, BeanMetadataStore.MAX_FLAVOR_CHARS))
                    val flavor = BeanMetadataStore.normalizeFlavor(rawFlavor)
                    val previousFlavor = beanFlavor(bean.id).orEmpty()
                    require(flavor != previousFlavor) { "No flavor change" }
                    AiActionCard.bean(AiActionCard.BeanProposal(op, bean.id, bean.name, null, flavor, null, null, null, previousFlavor.ifEmpty { null }))
                }
            }
        }

    @Synchronized
    fun proposeSequence(argumentsJson: String, epoch: AiCurveWriteCoordinator.Epoch): AiCurveProposalStatus =
        stage(AiActionCard.Domain.SEQUENCE, epoch, argumentsJson) { root ->
            val op = CurveDocumentJson.string(root, "operation")
            require(op in setOf("create", "replace", "copy_from_preset"))
            val expectedKeys = setOf("operation", "sequence") + when (op) {
                "replace" -> setOf("targetId")
                "copy_from_preset" -> setOf("sourceId")
                else -> emptySet()
            }
            CurveDocumentJson.keys(root, expectedKeys)
            val seqObj = root.get("sequence")
            require(seqObj is JSONObject && !seqObj.has("id"))
            val (id, before, sourcePresetId) = when (op) {
                "replace" -> {
                    val targetId = CurveDocumentJson.string(root, "targetId")
                    require(CurveSequenceDocument.isUserId(targetId))
                    val existing = requireNotNull(findUserSequence(targetId)) { "Sequence not found" }
                    Triple(targetId, existing, null)
                }
                "copy_from_preset" -> {
                    val sourceId = CurveDocumentJson.string(root, "sourceId")
                    require(CurveSequenceDocument.isPresetId(sourceId))
                    val preset = requireNotNull(findPresetSequence(sourceId)) { "Preset not found" }
                    Triple(CurveSequenceDocument.newId(), preset, sourceId)
                }
                else -> Triple(CurveSequenceDocument.newId(), null, null)
            }
            val after = CurveSequenceDocument.decode(JSONObject(seqObj.toString()).put("id", id).toString())
            require(after.isUserEditable && AiActionCard.isSafeSingleLine(after.name, 100))
            after.brewNote?.let { require(AiActionCard.isSafeMultiLine(it, CurveSequenceDocument.MAX_BREW_NOTE_CHARS)) }
            AiActionCard.sequence(AiActionCard.SequenceProposal(op, sourcePresetId, before, after))
        }

    @Synchronized
    fun proposeReview(argumentsJson: String, epoch: AiCurveWriteCoordinator.Epoch): AiCurveProposalStatus =
        stage(AiActionCard.Domain.BREW_REVIEW, epoch, argumentsJson) { root ->
            val allowed = setOf("shotId", "beanId", "doseGrams", "grind", "curveExpectation", "taste", "nextAdjustment", "rating")
            require(root.has("shotId") && root.keys().asSequence().all { it in allowed })
            val shotId = CurveDocumentJson.string(root, "shotId")
            require(AiExtractionSamples.validId(shotId))
            require(selectedHistoryId == null || shotId == selectedHistoryId) { "Shot outside selected history scope" }
            val entry = requireNotNull(findShot(shotId)) { "Shot not found" }
            val before = entry.notes
            var nextBeanId = before.beanId
            var nextBeanName = before.beanName
            if (root.has("beanId")) {
                if (root.isNull("beanId")) {
                    nextBeanId = null; nextBeanName = null
                } else {
                    val requestedId = CurveDocumentJson.string(root, "beanId")
                    val resolved = findBean(requestedId) ?: if (requestedId == before.beanId && before.beanName != null) {
                        Bean(requestedId, before.beanName)
                    } else null
                    val trusted = requireNotNull(resolved) { "Bean not found" }
                    nextBeanId = trusted.id
                    nextBeanName = trusted.name
                }
            }
            val nextDoseMg = if (root.has("doseGrams")) {
                if (root.isNull("doseGrams")) null else parsePositiveGramsToMg(root.get("doseGrams"), 500.0)
            } else before.doseMg
            val nextRating = if (root.has("rating")) {
                if (root.isNull("rating")) null else {
                    val raw = root.get("rating")
                    require(raw is Int || raw is Long) { "rating must be integer" }
                    val value = (raw as Number).toInt()
                    require(value in setOf(1, 3, 5)) { "rating must be 1, 3, or 5" }
                    value
                }
            } else before.rating
            fun optionalNoteField(key: String, fallback: String): String {
                if (!root.has(key) || root.isNull(key)) return fallback
                val text = CurveDocumentJson.string(root, key).trim()
                if (text.isEmpty()) return fallback
                require(AiActionCard.isSafeMultiLine(text, 4000))
                return text
            }
            val after = BrewJournal.Notes(
                beanId = nextBeanId,
                beanName = nextBeanName,
                doseMg = nextDoseMg,
                grind = optionalNoteField("grind", before.grind),
                curveExpectation = optionalNoteField("curveExpectation", before.curveExpectation),
                taste = optionalNoteField("taste", before.taste),
                nextAdjustment = optionalNoteField("nextAdjustment", before.nextAdjustment),
                rating = nextRating,
                notesUpdatedAtMs = before.notesUpdatedAtMs,
            )
            require(after != before) { "Review draft must change at least one field" }
            AiActionCard.brewReview(
                AiActionCard.BrewReviewProposal(
                    shotId = entry.observation.id,
                    curveId = entry.observation.curveId,
                    startedAtMs = entry.observation.startedAtMs,
                    before = before,
                    after = after,
                ),
            )
        }

    private fun stage(
        domain: AiActionCard.Domain,
        epoch: AiCurveWriteCoordinator.Epoch,
        argumentsJson: String,
        parse: (JSONObject) -> AiActionCard,
    ): AiCurveProposalStatus {
        lastError = null
        if (activeEpoch != null && activeEpoch != epoch) {
            pending.clear()
            activeEpoch = null
        }
        if (domain in pending) return AiCurveProposalStatus.REQUIRES_CANCEL
        if (pending.size + otherPendingCount() >= AiActionCard.MAX_CARDS_PER_TURN) {
            return AiCurveProposalStatus.REQUIRES_CANCEL
        }
        if (argumentsJson.toByteArray(Charsets.UTF_8).size > AiActionCard.MAX_ARGUMENT_BYTES) {
            lastError = "Payload exceeds maximum size (${AiActionCard.MAX_ARGUMENT_BYTES} bytes)."
            return AiCurveProposalStatus.INVALID_ARGUMENTS
        }
        return try {
            val root = CurveDocumentJson.objectFrom(argumentsJson)
            val card = parse(root)
            activeEpoch = epoch
            pending[domain] = card
            AiCurveProposalStatus.AWAITING_EDITOR
        } catch (e: Exception) {
            lastError = e.message?.takeIf { it.isNotBlank() }
            AiCurveProposalStatus.INVALID_ARGUMENTS
        }
    }

    private sealed class DefaultCurveEdit {
        data object Omitted : DefaultCurveEdit()
        data object Clear : DefaultCurveEdit()
        data class Bind(val curveId: String) : DefaultCurveEdit()
    }

    private fun parseDefaultCurveEdit(root: JSONObject): DefaultCurveEdit {
        if (!root.has("defaultCurveId")) return DefaultCurveEdit.Omitted
        if (root.isNull("defaultCurveId")) return DefaultCurveEdit.Clear
        val raw = root.get("defaultCurveId")
        require(raw is String) {
            "Invalid defaultCurveId: must be a curve ID string or null to unbind."
        }
        require(raw.isNotEmpty()) {
            "Invalid defaultCurveId '': empty string is not allowed; pass null to unbind, or an exact curve ID from list_curves / list_curve_sequences."
        }
        require(AiActionCard.isSafeSingleLine(raw, BeanMetadataStore.MAX_CURVE_ID_CHARS) && raw == raw.trim()) {
            "Invalid defaultCurveId '$raw': expected an exact curve ID from list_curves / list_curve_sequences (or null to unbind)."
        }
        val validFormat = AiCurveDetail.validFactoryId(raw) ||
            AiCurveDetail.validId(raw) ||
            CurveSequenceDocument.isUserId(raw) ||
            CurveSequenceDocument.isPresetId(raw)
        require(validFormat) {
            "Invalid defaultCurveId '$raw': expected factory-v3-001..100, draft-<UUID>, seq-<UUID>, or seq-preset-* (or null to unbind)."
        }
        val resolvedName = resolveBindableCurve(raw)
        require(!resolvedName.isNullOrBlank()) {
            "Curve '$raw' not found. Call list_curves or list_curve_sequences first to obtain an existing curve ID, or pass null to unbind."
        }
        return DefaultCurveEdit.Bind(raw)
    }

    private data class ParsedBeanV3(
        val roaster: String?,
        val country: String?,
        val region: String?,
        val farm: String?,
        val process: String?,
        val variety: String?,
        val altitude: String?,
        val roastLevel: String?,
        val agtron: Int?,
        val restDays: Int?,
        val peakDays: Int?,
        val brewStyle: String?,
        val defaultDoseMg: Long?,
        val rating: Int?,
        val brewNotes: String?,
        val lotCode: String?,
        val priceCents: Long?,
        val currency: String?,
        val storageStatus: String?,
        val remark: String?,
    )

    private fun parseOptionalBeanV3(root: JSONObject): ParsedBeanV3 {
        val roaster = optionalSingleLine(root, "roaster", BeanMetadataStore.MAX_ROASTER_CHARS)
        val country = optionalSingleLine(root, "country", BeanMetadataStore.MAX_COUNTRY_CHARS)
        val region = optionalSingleLine(root, "region", BeanMetadataStore.MAX_REGION_CHARS)
        val farm = optionalSingleLine(root, "farm", BeanMetadataStore.MAX_FARM_CHARS)
        val process = optionalSingleLine(root, "process", BeanMetadataStore.MAX_PROCESS_CHARS)
        val variety = optionalSingleLine(root, "variety", BeanMetadataStore.MAX_VARIETY_CHARS)
        val altitude = optionalSingleLine(root, "altitude", BeanMetadataStore.MAX_ALTITUDE_CHARS)
        val roastLevel = optionalSingleLine(root, "roastLevel", BeanMetadataStore.MAX_ROAST_LEVEL_CHARS)
        val agtron = optionalIntInRange(root, "agtron", 1, BeanMetadataStore.MAX_AGTRON)
        val restDays = optionalIntInRange(root, "restDays", 0, BeanMetadataStore.MAX_REST_DAYS)
        val peakDays = optionalIntInRange(root, "peakDays", 0, BeanMetadataStore.MAX_PEAK_DAYS)
        val brewStyle = optionalSingleLine(root, "brewStyle", 16)?.let {
            BeanMetadataStore.normalizeBrewStyle(it).also { normalized -> require(normalized.isNotEmpty()) }
        }
        val defaultDoseMg = if (root.has("defaultDoseGrams") && !root.isNull("defaultDoseGrams")) {
            parsePositiveGramsToMg(root.get("defaultDoseGrams"), BeanMetadataStore.MAX_DOSE_MG / 1000.0)
        } else null
        val rating = optionalIntInRange(root, "rating", 1, 5)
        val brewNotes = optionalMultiLine(root, "brewNotes", BeanMetadataStore.MAX_BREW_NOTES_CHARS)
        val lotCode = optionalSingleLine(root, "lotCode", BeanMetadataStore.MAX_LOT_CODE_CHARS)
        val priceFromYuan = if (root.has("priceYuan") && !root.isNull("priceYuan")) {
            parsePositiveYuanToCents(root.get("priceYuan"))
        } else null
        val priceFromCents = if (root.has("priceCents") && !root.isNull("priceCents")) {
            val raw = root.get("priceCents")
            require(raw is Int || raw is Long) { "priceCents must be integer" }
            val cents = (raw as Number).toLong()
            require(cents in 1L..BeanMetadataStore.MAX_PRICE_CENTS) { "priceCents out of range" }
            cents
        } else null
        if (priceFromYuan != null && priceFromCents != null) {
            require(priceFromYuan == priceFromCents) { "Conflicting priceYuan and priceCents" }
        }
        val priceCents = priceFromCents ?: priceFromYuan
        val rawCurrency = optionalSingleLine(root, "currency", BeanMetadataStore.MAX_CURRENCY_CHARS)?.uppercase()
        val currency = rawCurrency ?: if (priceCents != null) BeanMetadataStore.DEFAULT_CURRENCY else null
        val storageStatus = optionalSingleLine(root, "storageStatus", 16)?.let {
            BeanMetadataStore.normalizeStorageStatus(it).also { normalized -> require(normalized.isNotEmpty()) }
        }
        val remark = optionalMultiLine(root, "remark", BeanMetadataStore.MAX_REMARK_CHARS)
        return ParsedBeanV3(
            roaster = roaster,
            country = country,
            region = region,
            farm = farm,
            process = process,
            variety = variety,
            altitude = altitude,
            roastLevel = roastLevel,
            agtron = agtron,
            restDays = restDays,
            peakDays = peakDays,
            brewStyle = brewStyle,
            defaultDoseMg = defaultDoseMg,
            rating = rating,
            brewNotes = brewNotes,
            lotCode = lotCode,
            priceCents = priceCents,
            currency = currency,
            storageStatus = storageStatus,
            remark = remark,
        )
    }

    private fun optionalSingleLine(root: JSONObject, key: String, maxChars: Int): String? {
        if (!root.has(key) || root.isNull(key)) return null
        val raw = CurveDocumentJson.string(root, key)
        if (raw.trim().isEmpty()) return null
        require(AiActionCard.isSafeSingleLine(raw.trim(), maxChars))
        return BeanMetadataStore.cleanSingleLine(raw, maxChars, key)
    }

    private fun optionalMultiLine(root: JSONObject, key: String, maxChars: Int): String? {
        if (!root.has(key) || root.isNull(key)) return null
        val raw = CurveDocumentJson.string(root, key)
        if (raw.trim().isEmpty()) return null
        require(AiActionCard.isSafeMultiLine(raw, maxChars))
        return BeanMetadataStore.cleanMultiLine(raw, maxChars, key)
    }

    private fun optionalIntInRange(root: JSONObject, key: String, min: Int, max: Int): Int? {
        if (!root.has(key) || root.isNull(key)) return null
        val raw = root.get(key)
        require(raw is Int || raw is Long) { "$key must be integer" }
        val value = (raw as Number).toLong()
        require(value in min.toLong()..max.toLong()) { "$key out of range" }
        return value.toInt()
    }

    private fun parsePositiveYuanToCents(raw: Any?): Long {
        val bd = when (raw) {
            is Int -> BigDecimal.valueOf(raw.toLong())
            is Long -> BigDecimal.valueOf(raw)
            is BigDecimal -> raw
            is Double -> {
                require(raw.isFinite())
                BigDecimal.valueOf(raw)
            }
            is Float -> {
                require(raw.isFinite())
                BigDecimal.valueOf(raw.toDouble())
            }
            is String -> BigDecimal(raw.trim())
            else -> error("Invalid priceYuan")
        }
        require(bd > BigDecimal.ZERO)
        val cents = bd.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).longValueExact()
        require(cents in 1L..BeanMetadataStore.MAX_PRICE_CENTS)
        return cents
    }

    private fun optionalNormalizedFlavor(root: JSONObject): String? {
        if (!root.has("flavorNotes") || root.isNull("flavorNotes")) return null
        val raw = CurveDocumentJson.string(root, "flavorNotes")
        require(AiActionCard.isSafeMultiLine(raw, BeanMetadataStore.MAX_FLAVOR_CHARS))
        return BeanMetadataStore.normalizeFlavor(raw).ifEmpty { null }
    }

    private fun optionalIsoDate(root: JSONObject, key: String): String? {
        if (!root.has(key) || root.isNull(key)) return null
        val raw = CurveDocumentJson.string(root, key).trim()
        if (raw.isEmpty()) return null
        require(AiActionCard.isValidIsoDate(raw))
        return raw
    }

    private fun parsePositiveGramsToMg(raw: Any?, maxGrams: Double): Long {
        val text = when (raw) {
            is Int -> raw.toString()
            is Long -> raw.toString()
            is BigDecimal -> {
                require(raw > BigDecimal.ZERO && raw <= BigDecimal.valueOf(maxGrams))
                raw.stripTrailingZeros().toPlainString()
            }
            is Double -> {
                require(raw.isFinite() && raw > 0.0 && raw <= maxGrams)
                BigDecimal.valueOf(raw).stripTrailingZeros().toPlainString()
            }
            is Float -> {
                require(raw.isFinite() && raw > 0f && raw <= maxGrams)
                BigDecimal.valueOf(raw.toDouble()).stripTrailingZeros().toPlainString()
            }
            is String -> raw.trim()
            else -> error("Invalid grams")
        }
        val mg = BeanQuantity.parseGrams(text)
        require(mg > 0L && mg <= (maxGrams * 1000.0).toLong())
        return mg
    }
}

/** Process-local one-shot prefilled drafts for native editors. Never serialized into Intent extras. */
internal object AiActionEditorDrafts {
    class BeanDraft(
        val proposal: AiActionCard.BeanProposal,
        private val beanExists: (String) -> Boolean,
        private val originCurrent: () -> Boolean,
        private val currentFlavor: (String) -> String? = { null },
        private val currentEditSnapshot: ((String) -> AiActionCard.BeanEditSnapshot?)? = null,
        private val onCommitted: () -> Unit = {},
    ) {
        private var closed = false
        @Synchronized fun available(): Boolean = !closed && runCatching {
            check(originCurrent())
            if (proposal.operation == "edit_bean_batch") {
                val batchId = requireNotNull(proposal.batchId)
                val baseline = requireNotNull(proposal.editBaseline)
                check(currentEditSnapshot?.invoke(batchId) == baseline)
            } else {
                proposal.beanId?.let { id ->
                    check(beanExists(id))
                    if (proposal.flavorNotes != null) {
                        check(currentFlavor(id).orEmpty() == proposal.previousFlavor.orEmpty())
                    }
                }
            }
            true
        }.getOrDefault(false)
        @Synchronized fun commit(write: () -> Unit): Boolean {
            if (!available()) return false
            write()
            closed = true
            runCatching { onCommitted() }
            return true
        }
        @Synchronized fun close() { closed = true }
    }

    class SequenceDraft(
        val proposal: AiActionCard.SequenceProposal,
        private val store: CurveSequenceStore,
        private val expectedRevision: Long,
        private val originCurrent: () -> Boolean,
        private val onCommitted: () -> Unit = {},
    ) {
        private var closed = false
        @Synchronized fun available(): Boolean = !closed && runCatching {
            check(originCurrent())
            check(store.revision == expectedRevision)
            if (proposal.operation == "replace") {
                check(store.find(proposal.after.id) == proposal.before)
            } else {
                check(store.find(proposal.after.id) == null)
            }
            true
        }.getOrDefault(false)
        @Synchronized fun saveFromEditor(
            edited: CurveSequenceDocument,
            actualStore: CurveSequenceStore,
            permitted: (String) -> Boolean = { true },
        ): CurveSequenceDocument? {
            if (actualStore !== store || !available()) return null
            if (edited.id != proposal.after.id) return null
            if (proposal.operation == "replace") {
                if (!permitted(edited.id)) return null
                actualStore.save(edited, proposal.before)
            } else {
                actualStore.save(edited, null)
            }
            closed = true
            runCatching { onCommitted() }
            return edited
        }
        @Synchronized fun close() { closed = true }
    }

    class ReviewDraft(
        val proposal: AiActionCard.BrewReviewProposal,
        private val journal: BrewJournal,
        private val originCurrent: () -> Boolean,
        private val onCommitted: () -> Unit = {},
    ) {
        private var closed = false
        @Synchronized fun available(): Boolean = !closed && runCatching {
            check(originCurrent())
            val current = journal.find(proposal.shotId)
            check(current != null && current.notes == proposal.before)
            true
        }.getOrDefault(false)
        @Synchronized fun saveFromEditor(
            edited: BrewJournal.Notes,
            actualJournal: BrewJournal,
        ): Boolean {
            if (actualJournal !== journal || !available()) return false
            actualJournal.editUserNotes(proposal.shotId, edited)
            closed = true
            runCatching { onCommitted() }
            return true
        }
        @Synchronized fun close() { closed = true }
    }

    private val beanDrafts = linkedMapOf<String, BeanDraft>()
    private val sequenceDrafts = linkedMapOf<String, SequenceDraft>()
    private val reviewDrafts = linkedMapOf<String, ReviewDraft>()

    @Synchronized fun putBean(draft: BeanDraft): String {
        check(draft.available())
        if (beanDrafts.size >= 8) beanDrafts.remove(beanDrafts.keys.first())?.close()
        return UUID.randomUUID().toString().also { beanDrafts[it] = draft }
    }
    @Synchronized fun getBean(token: String?): BeanDraft? = token?.takeIf { it.length == 36 }?.let(beanDrafts::get)
    @Synchronized fun removeBean(token: String?) { beanDrafts.remove(token)?.close() }

    @Synchronized fun putSequence(draft: SequenceDraft): String {
        check(draft.available())
        if (sequenceDrafts.size >= 8) sequenceDrafts.remove(sequenceDrafts.keys.first())?.close()
        return UUID.randomUUID().toString().also { sequenceDrafts[it] = draft }
    }
    @Synchronized fun getSequence(token: String?): SequenceDraft? = token?.takeIf { it.length == 36 }?.let(sequenceDrafts::get)
    @Synchronized fun removeSequence(token: String?) { sequenceDrafts.remove(token)?.close() }

    @Synchronized fun putReview(draft: ReviewDraft): String {
        check(draft.available())
        if (reviewDrafts.size >= 8) reviewDrafts.remove(reviewDrafts.keys.first())?.close()
        return UUID.randomUUID().toString().also { reviewDrafts[it] = draft }
    }
    @Synchronized fun getReview(token: String?): ReviewDraft? = token?.takeIf { it.length == 36 }?.let(reviewDrafts::get)
    @Synchronized fun removeReview(token: String?) { reviewDrafts.remove(token)?.close() }
}
