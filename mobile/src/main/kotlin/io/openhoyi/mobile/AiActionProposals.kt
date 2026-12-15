package io.openhoyi.mobile

import io.openhoyi.bean.Bean
import org.json.JSONObject
import java.math.BigDecimal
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
        SEQUENCE_CREATE(Domain.SEQUENCE),
        SEQUENCE_REPLACE(Domain.SEQUENCE),
        SEQUENCE_COPY_PRESET(Domain.SEQUENCE),
        BREW_REVIEW(Domain.BREW_REVIEW),
    }

    val domain: Domain get() = kind.domain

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
    )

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

        fun bean(proposal: BeanProposal): AiActionCard {
            val kind = when (proposal.operation) {
                "create_bean_batch" -> Kind.BEAN_CREATE
                "add_batch_to_bean" -> Kind.BEAN_ADD_BATCH
                "update_bean_flavor" -> Kind.BEAN_FLAVOR
                else -> error("Unsupported bean operation")
            }
            val payload = JSONObject()
                .put("operation", proposal.operation)
                .put("beanId", proposal.beanId ?: JSONObject.NULL)
                .put("beanName", proposal.beanName)
                .put("initialMg", proposal.initialMg ?: JSONObject.NULL)
                .put("flavorNotes", proposal.flavorNotes ?: JSONObject.NULL)
                .put("purchasedOn", proposal.purchasedOn ?: JSONObject.NULL)
                .put("roastedOn", proposal.roastedOn ?: JSONObject.NULL)
                .put("openedOn", proposal.openedOn ?: JSONObject.NULL)
                .toString()
            val baseline = if (kind == Kind.BEAN_CREATE) null else JSONObject()
                .put("beanId", requireNotNull(proposal.beanId))
                .put("beanName", proposal.beanName)
                .put("previousFlavor", proposal.previousFlavor ?: JSONObject.NULL)
                .toString()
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

        private fun decodeNotes(o: JSONObject): BrewJournal.Notes {
            require(o.keys().asSequence().toSet() == setOf("beanId", "beanName", "doseMg", "grind", "curveExpectation", "taste", "nextAdjustment"))
            val beanId = if (o.isNull("beanId")) null else o.getString("beanId")
            val beanName = if (o.isNull("beanName")) null else o.getString("beanName")
            require((beanId == null) == (beanName == null))
            val doseMg = if (o.isNull("doseMg")) null else o.getLong("doseMg").also { require(it > 0L) }
            return BrewJournal.Notes(
                beanId = beanId,
                beanName = beanName,
                doseMg = doseMg,
                grind = o.getString("grind"),
                curveExpectation = o.getString("curveExpectation"),
                taste = o.getString("taste"),
                nextAdjustment = o.getString("nextAdjustment"),
            )
        }

        private fun decodeBean(kind: Kind, p: JSONObject, b: JSONObject?): BeanProposal {
            require(p.keys().asSequence().toSet() == setOf("operation", "beanId", "beanName", "initialMg", "flavorNotes", "purchasedOn", "roastedOn", "openedOn"))
            val op = p.getString("operation")
            val beanId = if (p.isNull("beanId")) null else p.getString("beanId")
            val beanName = p.getString("beanName")
            val initialMg = if (p.isNull("initialMg")) null else p.getLong("initialMg")
            val flavor = if (p.isNull("flavorNotes")) null else p.getString("flavorNotes")
            val purchased = if (p.isNull("purchasedOn")) null else p.getString("purchasedOn")
            val roasted = if (p.isNull("roastedOn")) null else p.getString("roastedOn")
            val opened = if (p.isNull("openedOn")) null else p.getString("openedOn")
            require(isSafeSingleLine(beanName, 200))
            flavor?.let { require(it == BeanMetadataStore.normalizeFlavor(it) && isSafeMultiLine(it, BeanMetadataStore.MAX_FLAVOR_CHARS)) }
            listOfNotNull(purchased, roasted, opened).forEach { require(isValidIsoDate(it)) }
            when (kind) {
                Kind.BEAN_CREATE -> {
                    require(op == "create_bean_batch" && beanId == null && b == null)
                    require(initialMg != null && initialMg in 1L..100_000_000L)
                }
                Kind.BEAN_ADD_BATCH -> {
                    require(op == "add_batch_to_bean" && !beanId.isNullOrBlank() && beanId.length <= 256 && b != null)
                    require(initialMg != null && initialMg in 1L..100_000_000L)
                }
                Kind.BEAN_FLAVOR -> {
                    require(op == "update_bean_flavor" && !beanId.isNullOrBlank() && beanId.length <= 256 && b != null)
                    require(initialMg == null && purchased == null && roasted == null && opened == null && flavor != null)
                }
                else -> error("Invalid bean card kind")
            }
            val prevFlavor = b?.let {
                require(it.keys().asSequence().toSet() == setOf("beanId", "beanName", "previousFlavor"))
                require(it.getString("beanId") == beanId && it.getString("beanName") == beanName)
                if (it.isNull("previousFlavor")) null else it.getString("previousFlavor")
            }
            return BeanProposal(op, beanId, beanName, initialMg, flavor, purchased, roasted, opened, prevFlavor)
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
    private val findUserSequence: (String) -> CurveSequenceDocument? = { null },
    private val findPresetSequence: (String) -> CurveSequenceDocument? = { null },
    private val findShot: (String) -> BrewJournal.Entry? = { null },
    private val selectedHistoryId: String? = null,
    private val otherPendingCount: () -> Int = { 0 },
) {
    private val pending = linkedMapOf<AiActionCard.Domain, AiActionCard>()
    private var activeEpoch: AiCurveWriteCoordinator.Epoch? = null

    @Synchronized
    fun cancel() {
        pending.clear()
        activeEpoch = null
    }

    @Synchronized
    fun snapshot(epoch: AiCurveWriteCoordinator.Epoch): List<AiActionCard> =
        if (activeEpoch == epoch) pending.values.toList() else emptyList()

    @Synchronized
    fun proposeBean(argumentsJson: String, epoch: AiCurveWriteCoordinator.Epoch): AiCurveProposalStatus =
        stage(AiActionCard.Domain.BEAN, epoch, argumentsJson) { root ->
            val op = CurveDocumentJson.string(root, "operation")
            val allowed = when (op) {
                "create_bean_batch" -> setOf("operation", "beanName", "initialGrams", "flavorNotes", "purchasedOn", "roastedOn", "openedOn")
                "add_batch_to_bean" -> setOf("operation", "beanId", "initialGrams", "flavorNotes", "purchasedOn", "roastedOn", "openedOn")
                "update_bean_flavor" -> setOf("operation", "beanId", "flavorNotes")
                else -> error("Unsupported operation")
            }
            require(root.keys().asSequence().all { it in allowed }) { "Unexpected keys" }
            when (op) {
                "create_bean_batch" -> {
                    val name = CurveDocumentJson.string(root, "beanName").trim()
                    require(AiActionCard.isSafeSingleLine(name, 200))
                    val mg = parsePositiveGramsToMg(root.get("initialGrams"), 100_000.0)
                    val flavor = optionalNormalizedFlavor(root)
                    val purchased = optionalIsoDate(root, "purchasedOn")
                    val roasted = optionalIsoDate(root, "roastedOn")
                    val opened = optionalIsoDate(root, "openedOn")
                    AiActionCard.bean(AiActionCard.BeanProposal(op, null, name, mg, flavor, purchased, roasted, opened, null))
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
                    AiActionCard.bean(AiActionCard.BeanProposal(op, bean.id, bean.name, mg, flavor, purchased, roasted, opened, previousFlavor))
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
            val allowed = setOf("shotId", "beanId", "doseGrams", "grind", "curveExpectation", "taste", "nextAdjustment")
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
        if (activeEpoch != null && activeEpoch != epoch) {
            pending.clear()
            activeEpoch = null
        }
        if (domain in pending) return AiCurveProposalStatus.REQUIRES_CANCEL
        if (pending.size + otherPendingCount() >= AiActionCard.MAX_CARDS_PER_TURN) {
            return AiCurveProposalStatus.REQUIRES_CANCEL
        }
        if (argumentsJson.toByteArray(Charsets.UTF_8).size > AiActionCard.MAX_ARGUMENT_BYTES) {
            return AiCurveProposalStatus.INVALID_ARGUMENTS
        }
        return try {
            val root = CurveDocumentJson.objectFrom(argumentsJson)
            val card = parse(root)
            activeEpoch = epoch
            pending[domain] = card
            AiCurveProposalStatus.AWAITING_EDITOR
        } catch (_: Exception) {
            AiCurveProposalStatus.INVALID_ARGUMENTS
        }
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
        private val onCommitted: () -> Unit = {},
    ) {
        private var closed = false
        @Synchronized fun available(): Boolean = !closed && runCatching {
            check(originCurrent())
            proposal.beanId?.let { id ->
                check(beanExists(id))
                if (proposal.flavorNotes != null) {
                    check(currentFlavor(id).orEmpty() == proposal.previousFlavor.orEmpty())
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
            actualJournal.edit(proposal.shotId, edited)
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
