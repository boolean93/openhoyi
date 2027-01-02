package io.openhoyi.mobile

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.UUID

/**
 * Thrown when a valid OpenHOYI curve share payload carries a newer protocol version
 * than this build supports, so callers can prompt the user to update OpenHOYI.
 */
internal class UnsupportedCurveShareVersionException(
    val foundVersion: Int,
    val maxSupportedVersion: Int = CurveShareCodec.MAX_SUPPORTED_VERSION,
) : IllegalArgumentException(
    "Unsupported curve share protocol version: v$foundVersion (max supported: v$maxSupportedVersion)",
)

/** Unified result of decoding an OpenHOYI curve or multi-curve sequence share payload. */
internal sealed interface DecodedCurveShare {
    data class SingleCurve(val document: CustomCurveDocument) : DecodedCurveShare
    data class Sequence(val document: CurveSequenceDocument) : DecodedCurveShare

    fun encodeAsJson(): String = when (this) {
        is SingleCurve -> document.encode()
        is Sequence -> document.encode()
    }
}

/**
 * Lossless compact binary codec + share URL parser for [CustomCurveDocument] (v1)
 * and [CurveSequenceDocument] (v2, Auto Pour-Over & Multi-Curve Custom Groups).
 *
 * Permanent framing invariant (v1 and all future versions):
 * - byte[0]: protocol version (1..255; v1 = single curve, v2 = multi-curve sequence).
 *   Any incompatible format bump increments this byte.
 * - last 2 bytes: big-endian CRC-16/CCITT-FALSE over all preceding bytes.
 *   Older clients verify CRC-16 before checking byte[0] so genuine future versions reliably
 *   trigger an upgrade notice while corrupted/random payloads still report invalid format.
 *
 * Wire format v1 (single [CustomCurveDocument], big-endian, before Base64URL-without-padding):
 * - byte[0]: version = 0x01
 * - byte[1]: flags1:
 *     bits 0..1: schema (1, 2, 3)
 *     bits 2..3: controlMode (0 = PRESSURE, 1 = FLOW, 2 = FLOW_RAW)
 *     bits 4..5: stageCount - 1 (0..3 -> 1..4)
 *     bit  6:    hasTotalWaterLimit (1 = uint16 follows targetHundredthsGram)
 *     bit  7:    hasUuid (0 = deterministic draft UUID derived from payload; 1 = 16-byte UUID follows flags1)
 * - [if hasUuid]: 16 bytes UUID (msb, lsb)
 * - uint8: temperatureC (75..105)
 * - uint16: targetHundredthsGram (0..20000)
 * - [if hasTotalWaterLimit]: uint16 totalWaterLimitMl (1..65535)
 * - [if schema == 3]:
 *     uint8 configFlags (bit0 pressureLogic, bit1 variableFlowLogic, bit2 firstSegmentFlowMode)
 *     uint8 preinfusionSeconds (0..127)
 *     uint8 firstDurationSeconds (0..255)
 *     int16 compensationHundredthsGram (-10000..10000)
 * - stages: (schema == 3 ? 4 : stageCount) entries, each:
 *     uint8 target (0..255)
 *     uint16 waterTenthsMl (0..65535)
 * - uint16 nameLength (1..300) + UTF-8 bytes of name
 * - uint16 CRC-16/CCITT-FALSE over all preceding bytes
 *
 * Wire format v2 (multi-curve [CurveSequenceDocument], big-endian, before Base64URL-without-padding):
 * - byte[0]: version = 0x02
 * - byte[1]: seqFlags (bit 0: 0 = AUTO_POUR, 1 = CUSTOM_GROUP; bits 1..7 reserved 0)
 * - uint16: targetHundredthsGram (0..60000, multiple of 10)
 * - uint16: nameLength (1..300) + UTF-8 bytes of name
 * - [if AUTO_POUR]:
 *     uint8 apFlags (bit0 hasFirstPourMl, bit1 hasFirstCycleSeconds, bit2 hasLaterTemperatureC; bits 3..7 = 0)
 *     uint8 pours (2..10)
 *     uint8 waterPerPourMl (10..200)
 *     [if hasFirstPourMl] uint8 firstPourMl (10..200)
 *     uint8 flowTenthsMlPerSecond (10..100)
 *     uint8 cycleEverySeconds (10..180)
 *     [if hasFirstCycleSeconds] uint8 firstCycleSeconds (10..180)
 *     uint8 startTemperatureC (75..105)
 *     [if hasLaterTemperatureC] uint8 laterTemperatureC (75..105)
 *     uint8 changeAtPour (2..pours)
 *     uint16 doseTenthsGram (50..500)
 * - [if CUSTOM_GROUP]:
 *     uint8 groupRepeatCount (1..5)
 *     uint8 stepCount (1..10)
 *     steps[stepCount]:
 *       uint8 repeatCount (1..10)
 *       uint8 restAfterSeconds (4..180)
 *       uint16 stepNameLen (1..300) + UTF-8 bytes of stepName
 *       uint16 curveV1BodyLen + raw v1 bytes (from byte[0]=0x01 through name bytes, without inner CRC-16)
 * - uint16 CRC-16/CCITT-FALSE over all preceding bytes
 */
internal object CurveShareCodec {
    private const val VERSION_V1 = 0x01
    private const val VERSION_V2 = 0x02
    private const val VERSION_V3 = 0x03
    private const val VERSION_V4 = 0x04
    const val MAX_SUPPORTED_VERSION = VERSION_V4
    private const val MAX_PAYLOAD_CHARS = 2048
    private const val MAX_NAME_BYTES = 300
    private val V3_CATEGORIES = listOf("深烘", "中烘", "浅烘", "超萃")

    const val PAGES_BASE_URL = "https://boolean93.github.io/openhoyi/curve/#"
    const val DEEP_LINK_PREFIX = "openhoyi://curve#"

    fun encodePayload(document: CustomCurveDocument, includeUuid: Boolean = false): String {
        val body = if (document.isAdvancedMode) {
            if (document.advancedProfile?.requiresV4ShareCodec == true) {
                encodeV4Body(document, includeUuid)
            } else {
                encodeV3Body(document, includeUuid)
            }
        } else {
            encodeV1Body(document, includeUuid)
        }
        return finalizeFrame(body)
    }

    fun encodePayload(sequence: CurveSequenceDocument): String {
        sequence.validate()
        val nameBytes = sequence.name.toByteArray(Charsets.UTF_8)
        require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_NAME_BYTES) { "Sequence name UTF-8 size out of range" }
        val out = ByteArrayOutputStream(96 + nameBytes.size)
        out.write(VERSION_V2)
        val seqFlags = when (sequence.mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> 0x00
            CurveSequenceDocument.Mode.CUSTOM_GROUP -> 0x01
        }
        out.write(seqFlags)
        writeU16(out, sequence.targetHundredthsGram)
        writeU16(out, nameBytes.size)
        out.write(nameBytes)

        when (sequence.mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> {
                val c = requireNotNull(sequence.autoPour)
                val apFlags = (if (c.firstPourMl != null) 0x01 else 0) or
                    (if (c.firstCycleSeconds != null) 0x02 else 0) or
                    (if (c.laterTemperatureC != null) 0x04 else 0)
                out.write(apFlags)
                out.write(c.pours and 0xFF)
                out.write(c.waterPerPourMl and 0xFF)
                c.firstPourMl?.let { out.write(it and 0xFF) }
                out.write(c.flowTenthsMlPerSecond and 0xFF)
                out.write(c.cycleEverySeconds and 0xFF)
                c.firstCycleSeconds?.let { out.write(it and 0xFF) }
                out.write(c.startTemperatureC and 0xFF)
                c.laterTemperatureC?.let { out.write(it and 0xFF) }
                out.write(c.changeAtPour and 0xFF)
                writeU16(out, c.doseTenthsGram)
            }
            CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
                val g = requireNotNull(sequence.customGroup)
                out.write(g.groupRepeatCount and 0xFF)
                out.write(g.steps.size and 0xFF)
                g.steps.forEach { step ->
                    val stepNameBytes = step.stepName.toByteArray(Charsets.UTF_8)
                    require(stepNameBytes.isNotEmpty() && stepNameBytes.size <= MAX_NAME_BYTES) {
                        "Step name UTF-8 size out of range"
                    }
                    val curveBody = encodeV1Body(step.curve, includeUuid = false)
                    out.write(step.repeatCount and 0xFF)
                    out.write(step.restAfterSeconds and 0xFF)
                    writeU16(out, stepNameBytes.size)
                    out.write(stepNameBytes)
                    writeU16(out, curveBody.size)
                    out.write(curveBody)
                }
            }
        }
        return finalizeFrame(out.toByteArray())
    }

    fun encodeShareUrl(document: CustomCurveDocument): String = PAGES_BASE_URL + encodePayload(document)

    fun encodeShareUrl(sequence: CurveSequenceDocument): String = PAGES_BASE_URL + encodePayload(sequence)

    /**
     * Encodes any [CurveLibraryItem] (multi-curve sequence, custom draft, built-in factory curve,
     * or captured control profile) into its canonical OpenHOYI share URL.
     */
    fun encodeShareUrl(item: CurveLibraryItem): String? {
        item.sequenceDocument?.let { seq ->
            return runCatching { encodeShareUrl(seq) }.getOrNull()
        }
        val doc = item.customDocument
            ?: runCatching { CustomCurveDocument.fromLibraryItem(item) }.getOrNull()
            ?: return null
        return runCatching { encodeShareUrl(doc) }.getOrNull()
    }

    fun encodeDeepLink(document: CustomCurveDocument): String = DEEP_LINK_PREFIX + encodePayload(document)

    fun encodeDeepLink(sequence: CurveSequenceDocument): String = DEEP_LINK_PREFIX + encodePayload(sequence)

    fun decodePayload(payload: String): CustomCurveDocument = when (val decoded = decodeSharePayload(payload)) {
        is DecodedCurveShare.SingleCurve -> decoded.document
        is DecodedCurveShare.Sequence -> throw IllegalArgumentException("Expected single curve payload, got sequence")
    }

    fun decodeSharePayload(payload: String): DecodedCurveShare {
        val trimmed = payload.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_PAYLOAD_CHARS) { "Invalid curve payload length" }
        require(trimmed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) {
            "Invalid base64url character in curve payload"
        }
        val bytes = try {
            Base64.getUrlDecoder().decode(trimmed)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid curve payload encoding", e)
        }
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == trimmed) {
            "Non-canonical base64url payload"
        }
        require(bytes.size >= 4) { "Curve payload truncated" }
        val limit = bytes.size - 2
        val expectedCrc = readU16(bytes, limit)
        val actualCrc = crc16(bytes, limit)
        require(expectedCrc == actualCrc) { "Curve payload checksum mismatch" }

        val version = bytes[0].toInt() and 0xFF
        if (version > MAX_SUPPORTED_VERSION) {
            throw UnsupportedCurveShareVersionException(foundVersion = version, maxSupportedVersion = MAX_SUPPORTED_VERSION)
        }
        return when (version) {
            VERSION_V1 -> DecodedCurveShare.SingleCurve(decodeV1Body(bytes, 0, limit))
            VERSION_V2 -> DecodedCurveShare.Sequence(decodeV2Body(bytes, 0, limit))
            VERSION_V3 -> DecodedCurveShare.SingleCurve(decodeV3Body(bytes, 0, limit))
            VERSION_V4 -> DecodedCurveShare.SingleCurve(decodeV4Body(bytes, 0, limit))
            else -> throw IllegalArgumentException("Unsupported curve share version: $version")
        }
    }

    private val INVISIBLE_FORMAT_CHARS_REGEX = Regex("[\u200B-\u200F\u202A-\u202E\u2060\uFEFF\u00AD]")

    private val EMBEDDED_LINK_REGEX = Regex(
        """(?:https://boolean93\.github\.io/openhoyi/curve(?:/index\.html|/)?(?:\?[^\s#"')\]}>，。！？、；：）】」》]*)?#(?:(?:c|d)=)?[A-Za-z0-9_-]+|https://boolean93\.github\.io/openhoyi/curve(?:/index\.html|/)?\?(?:[^\s#"')\]}>，。！？、；：）】」》]*&)?(?:d|c)=[A-Za-z0-9_-]+|openhoyi://curve(?:/|\?[^\s#"')\]}>，。！？、；：）】」》]*)?#(?:(?:c|d)=)?[A-Za-z0-9_-]+|openhoyi://curve/?\?(?:[^\s#"')\]}>，。！？、；：）】」》]*&)?(?:d|c)=[A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val MARKDOWN_CODE_FENCE_REGEX = Regex(
        """```(?:json)?\s*(\{[\s\S]*?\})\s*```""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAILING_LINK_PUNCTUATION = charArrayOf(
        '.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '\'', '"',
        '。', '，', '；', '：', '！', '？', '）', '】', '」', '》', '、',
    )

    internal fun stripInvisibleFormatChars(raw: String): String =
        INVISIBLE_FORMAT_CHARS_REGEX.replace(raw, "")

    /**
     * Extract payload from a supported OpenHOYI curve share URL, deep link, or a human-readable
     * share message containing one (with or without whitespace around the URL).
     * Returns null if no supported link is found.
     * Supports:
     * - https://boolean93.github.io/openhoyi/curve/#<payload>
     * - https://boolean93.github.io/openhoyi/curve#<payload>
     * - https://boolean93.github.io/openhoyi/curve/?d=<payload> (or ?c=<payload>)
     * - openhoyi://curve#<payload>
     * - openhoyi://curve?d=<payload> (or ?c=<payload>)
     * - chat messages / Markdown links wrapping any of the above links
     */
    fun extractPayloadFromLink(raw: String): String? {
        val text = stripInvisibleFormatChars(raw).trim()
        if (text.isEmpty() || text.length > CurveSequenceDocument.MAX_BYTES) return null
        extractPayloadFromExactUri(text)?.let { return it }
        val candidates = EMBEDDED_LINK_REGEX.findAll(text)
            .mapNotNull { extractPayloadFromExactUri(it.value) }
            .toList()
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        return candidates.firstOrNull { candidate ->
            try {
                decodeSharePayload(candidate)
                true
            } catch (_: UnsupportedCurveShareVersionException) {
                true
            } catch (_: Throwable) {
                false
            }
        } ?: candidates[0]
    }

    private fun extractPayloadFromExactUri(text: String): String? {
        val cleaned = text.trim().trimEnd(*TRAILING_LINK_PUNCTUATION)
        if (cleaned.length > MAX_PAYLOAD_CHARS + 256) return null
        val uri = runCatching { URI(cleaned) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()
        val path = uri.path.orEmpty()
        val matchesTarget = when (scheme) {
            "openhoyi" -> host == "curve" && (path.isEmpty() || path == "/")
            "https" -> host == "boolean93.github.io" &&
                (path == "/openhoyi/curve" || path == "/openhoyi/curve/" || path == "/openhoyi/curve/index.html")
            else -> false
        }
        if (!matchesTarget) return null
        val fragment = uri.rawFragment?.takeIf { it.isNotBlank() }
        if (fragment != null) {
            return normalizeExtractedPayload(stripPayloadPrefix(fragment))
        }
        val query = uri.rawQuery ?: return null
        val rawParam = query.split('&')
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
            }
            .firstOrNull { (key, _) -> key.equals("d", ignoreCase = true) || key.equals("c", ignoreCase = true) }
            ?.second
            ?: return null
        return normalizeExtractedPayload(rawParam)
    }

    private fun stripPayloadPrefix(raw: String): String {
        val trimmed = raw.trim().removePrefix("#")
        return when {
            trimmed.startsWith("c=", ignoreCase = true) -> trimmed.substring(2)
            trimmed.startsWith("d=", ignoreCase = true) -> trimmed.substring(2)
            else -> trimmed
        }
    }

    private fun normalizeExtractedPayload(raw: String): String? {
        val cleaned = raw.trim().trimEnd(*TRAILING_LINK_PUNCTUATION)
        if (cleaned.isEmpty() || cleaned.length > MAX_PAYLOAD_CHARS) return null
        if (!cleaned.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) return null
        return cleaned
    }

    /** Formats a human-readable recipe summary + share URL that round-trips through [decodeAnyImportInput]. */
    fun formatShareMessage(
        headerLine: String,
        summaryLine: String,
        brewNote: String?,
        footerLine: String,
        shareUrl: String,
    ): String = buildString {
        append(headerLine.trim())
        if (summaryLine.isNotBlank()) {
            append('\n').append(summaryLine.trim())
        }
        brewNote?.trim()?.takeIf(String::isNotBlank)?.let {
            append('\n').append(it)
        }
        append('\n').append(footerLine.trim())
        append('\n').append(shareUrl.trim())
    }

    /** Single-curve import decoder (retained for backward compatibility with single-curve callers/tests). */
    fun decodeImportInput(raw: String): CustomCurveDocument = when (val share = decodeAnyImportInput(raw)) {
        is DecodedCurveShare.SingleCurve -> share.document
        is DecodedCurveShare.Sequence -> throw IllegalArgumentException("Expected single curve input, got sequence")
    }

    /**
     * Unified import decoder: accepts v1/v2 share links, deep links, chat messages wrapping links,
     * single-curve JSON, sequence JSON, Markdown-fenced JSON, or bare share payload codes.
     */
    fun decodeAnyImportInput(raw: String): DecodedCurveShare {
        val trimmed = stripInvisibleFormatChars(raw).trim()
        require(trimmed.isNotEmpty()) { "Empty curve input" }
        val linkPayload = extractPayloadFromLink(trimmed)
        if (linkPayload != null) return decodeSharePayload(linkPayload)
        decodeJsonCandidate(trimmed)?.let { return it }
        // Support Markdown code fences (e.g. ```json { ... } ```) or AI/chat messages wrapping a JSON object.
        for (fence in MARKDOWN_CODE_FENCE_REGEX.findAll(trimmed)) {
            decodeJsonCandidate(fence.groupValues[1])?.let { return it }
        }
        if (trimmed.contains("openhoyi.", ignoreCase = true) && trimmed.contains('{') && trimmed.contains('}')) {
            extractEmbeddedJsonObject(trimmed)?.let { candidate ->
                decodeJsonCandidate(candidate)?.let { return it }
            }
        }
        // Support bare OpenHOYI share payload codes (e.g. copied fragment after `#`).
        val bareCandidate = normalizeExtractedPayload(stripPayloadPrefix(trimmed))
        if (bareCandidate != null && bareCandidate.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) {
            try {
                return decodeSharePayload(bareCandidate)
            } catch (e: UnsupportedCurveShareVersionException) {
                throw e
            } catch (_: Throwable) {
                // Fall through to standard JSON error below.
            }
        }
        return DecodedCurveShare.Sequence(CurveSequenceDocument.decode(trimmed))
    }

    private fun decodeJsonCandidate(candidate: String): DecodedCurveShare? {
        val clean = candidate.trim()
        if (!clean.startsWith('{') || !clean.endsWith('}')) return null
        runCatching { CustomCurveDocument.decode(clean) }.getOrNull()?.let {
            return DecodedCurveShare.SingleCurve(it)
        }
        runCatching { CurveSequenceDocument.decode(clean) }.getOrNull()?.let {
            return DecodedCurveShare.Sequence(it)
        }
        return null
    }

    private fun extractEmbeddedJsonObject(text: String): String? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }

    private fun encodeV1Body(document: CustomCurveDocument, includeUuid: Boolean): ByteArray {
        document.validate()
        require(!document.isAdvancedMode) { "Advanced curves (schema 4) cannot be encoded in v1 body" }
        val nameBytes = document.name.toByteArray(Charsets.UTF_8)
        require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_NAME_BYTES) { "Curve name UTF-8 size out of range" }
        val schema = when {
            document.configuration != null -> 3
            document.totalWaterLimitMl != null -> 2
            else -> 1
        }
        val modeBits = when (document.controlMode) {
            CustomCurveDocument.ControlMode.PRESSURE -> 0
            CustomCurveDocument.ControlMode.FLOW -> 1
            CustomCurveDocument.ControlMode.FLOW_RAW -> 2
        }
        val hasLimit = document.totalWaterLimitMl != null
        val flags1 = (schema and 0x03) or
            ((modeBits and 0x03) shl 2) or
            (((document.stages.size - 1) and 0x03) shl 4) or
            (if (hasLimit) 0x40 else 0) or
            (if (includeUuid) 0x80 else 0)

        val out = ByteArrayOutputStream(64 + nameBytes.size)
        out.write(VERSION_V1)
        out.write(flags1)
        if (includeUuid) {
            val uuid = UUID.fromString(document.id.removePrefix("draft-"))
            writeLong(out, uuid.mostSignificantBits)
            writeLong(out, uuid.leastSignificantBits)
        }
        out.write(document.temperatureC and 0xFF)
        writeU16(out, document.targetHundredthsGram)
        document.totalWaterLimitMl?.let { writeU16(out, it) }

        val config = document.configuration
        if (config != null) {
            val configFlags = (if (config.pressureLogic) 0x01 else 0) or
                (if (config.variableFlowLogic) 0x02 else 0) or
                (if (config.firstSegmentFlowMode) 0x04 else 0)
            out.write(configFlags)
            out.write(config.preinfusionSeconds and 0xFF)
            out.write(config.firstDurationSeconds and 0xFF)
            writeU16(out, config.compensationHundredthsGram and 0xFFFF)
        }

        val stagesToWrite = if (schema == 3) document.allStages else document.stages
        stagesToWrite.forEach { stage ->
            out.write(stage.target and 0xFF)
            writeU16(out, stage.waterTenthsMl)
        }

        writeU16(out, nameBytes.size)
        out.write(nameBytes)
        return out.toByteArray()
    }

    private fun decodeV1Body(bytes: ByteArray, start: Int, end: Int): CustomCurveDocument {
        val bodyLen = end - start
        require(bodyLen >= 10) { "Curve payload truncated" }
        var offset = start
        fun need(count: Int) { require(offset + count <= end) { "Curve payload truncated" } }
        fun nextU8(): Int { need(1); return bytes[offset++].toInt() and 0xFF }
        fun nextU16(): Int { need(2); val value = readU16(bytes, offset); offset += 2; return value }
        fun nextI16(): Int = nextU16().toShort().toInt()
        fun nextLong(): Long {
            need(8)
            var result = 0L
            repeat(8) { result = (result shl 8) or (bytes[offset++].toLong() and 0xFFL) }
            return result
        }

        val version = nextU8()
        require(version == VERSION_V1) { "Invalid v1 curve version: $version" }
        val flags1 = nextU8()
        val schema = flags1 and 0x03
        require(schema in 1..3) { "Unsupported curve schema: $schema" }
        val mode = when ((flags1 ushr 2) and 0x03) {
            0 -> CustomCurveDocument.ControlMode.PRESSURE
            1 -> CustomCurveDocument.ControlMode.FLOW
            2 -> CustomCurveDocument.ControlMode.FLOW_RAW
            else -> throw IllegalArgumentException("Unsupported control mode")
        }
        val stageCount = ((flags1 ushr 4) and 0x03) + 1
        val hasLimit = (flags1 and 0x40) != 0
        val hasUuid = (flags1 and 0x80) != 0

        val id = if (hasUuid) {
            "draft-${UUID(nextLong(), nextLong())}"
        } else {
            val prefix = "openhoyi-share-v1:".toByteArray(Charsets.UTF_8)
            val seed = ByteArray(prefix.size + bodyLen)
            prefix.copyInto(seed, 0)
            bytes.copyInto(seed, prefix.size, start, end)
            "draft-${UUID.nameUUIDFromBytes(seed)}"
        }

        val temperatureC = nextU8()
        val targetHundredthsGram = nextU16()
        val totalWaterLimitMl = if (hasLimit) nextU16() else null
        require(!(schema == 1 && hasLimit)) { "Schema 1 cannot carry totalWaterLimitMl" }
        require(!(schema == 2 && !hasLimit)) { "Schema 2 requires totalWaterLimitMl" }

        val configHeader = if (schema == 3) {
            val configFlags = nextU8()
            require((configFlags and 0xF8) == 0) { "Unknown configuration flag bits" }
            val preinfusion = nextU8()
            val firstDuration = nextU8()
            val compensation = nextI16()
            ConfigHeader(
                pressureLogic = (configFlags and 0x01) != 0,
                variableFlowLogic = (configFlags and 0x02) != 0,
                firstSegmentFlowMode = (configFlags and 0x04) != 0,
                preinfusionSeconds = preinfusion,
                firstDurationSeconds = firstDuration,
                compensationHundredthsGram = compensation,
            )
        } else null

        val stageTotal = if (schema == 3) 4 else stageCount
        val rawStages = List(stageTotal) {
            val target = nextU8()
            val water = nextU16()
            CustomCurveDocument.Stage(target, water)
        }
        val activeStages = rawStages.take(stageCount)
        val configuration = configHeader?.let { header ->
            CustomCurveDocument.Configuration(
                pressureLogic = header.pressureLogic,
                variableFlowLogic = header.variableFlowLogic,
                firstSegmentFlowMode = header.firstSegmentFlowMode,
                preinfusionSeconds = header.preinfusionSeconds,
                firstDurationSeconds = header.firstDurationSeconds,
                compensationHundredthsGram = header.compensationHundredthsGram,
                inactiveStages = rawStages.drop(stageCount),
            )
        }

        val nameLen = nextU16()
        require(nameLen in 1..MAX_NAME_BYTES) { "Invalid curve name length" }
        need(nameLen)
        val name = decodeUtf8(bytes, offset, nameLen)
        offset += nameLen
        require(offset == end) { "Unexpected trailing bytes in curve payload" }

        return CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = temperatureC,
            targetHundredthsGram = targetHundredthsGram,
            controlMode = mode,
            stages = activeStages,
            totalWaterLimitMl = totalWaterLimitMl,
            configuration = configuration,
        ).also { it.validate() }
    }

    private fun decodeV2Body(bytes: ByteArray, start: Int, end: Int): CurveSequenceDocument {
        val bodyLen = end - start
        require(bodyLen >= 10) { "Sequence payload truncated" }
        var offset = start
        fun need(count: Int) { require(offset + count <= end) { "Sequence payload truncated" } }
        fun nextU8(): Int { need(1); return bytes[offset++].toInt() and 0xFF }
        fun nextU16(): Int { need(2); val value = readU16(bytes, offset); offset += 2; return value }

        val version = nextU8()
        require(version == VERSION_V2) { "Invalid v2 sequence version: $version" }
        val seqFlags = nextU8()
        require((seqFlags and 0xFE) == 0) { "Unknown sequence flag bits" }
        val mode = if ((seqFlags and 0x01) == 0) CurveSequenceDocument.Mode.AUTO_POUR else CurveSequenceDocument.Mode.CUSTOM_GROUP
        val targetHundredthsGram = nextU16()
        val nameLen = nextU16()
        require(nameLen in 1..MAX_NAME_BYTES) { "Invalid sequence name length" }
        need(nameLen)
        val name = decodeUtf8(bytes, offset, nameLen)
        offset += nameLen

        val prefix = "openhoyi-share-v2:".toByteArray(Charsets.UTF_8)
        val seed = ByteArray(prefix.size + bodyLen)
        prefix.copyInto(seed, 0)
        bytes.copyInto(seed, prefix.size, start, end)
        val id = "seq-${UUID.nameUUIDFromBytes(seed)}"

        val doc = when (mode) {
            CurveSequenceDocument.Mode.AUTO_POUR -> {
                val apFlags = nextU8()
                require((apFlags and 0xF8) == 0) { "Unknown auto-pour flag bits" }
                val pours = nextU8()
                val waterPerPourMl = nextU8()
                val firstPourMl = if ((apFlags and 0x01) != 0) nextU8() else null
                val flowTenths = nextU8()
                val cycleEvery = nextU8()
                val firstCycle = if ((apFlags and 0x02) != 0) nextU8() else null
                val startTemp = nextU8()
                val laterTemp = if ((apFlags and 0x04) != 0) nextU8() else null
                val changeAtPour = nextU8()
                val doseTenths = nextU16()
                CurveSequenceDocument(
                    id = id,
                    name = name,
                    targetHundredthsGram = targetHundredthsGram,
                    mode = CurveSequenceDocument.Mode.AUTO_POUR,
                    autoPour = CurveSequenceDocument.AutoPourConfig(
                        pours = pours,
                        waterPerPourMl = waterPerPourMl,
                        firstPourMl = firstPourMl,
                        flowTenthsMlPerSecond = flowTenths,
                        cycleEverySeconds = cycleEvery,
                        firstCycleSeconds = firstCycle,
                        startTemperatureC = startTemp,
                        laterTemperatureC = laterTemp,
                        changeAtPour = changeAtPour,
                        doseTenthsGram = doseTenths,
                    ),
                )
            }
            CurveSequenceDocument.Mode.CUSTOM_GROUP -> {
                val groupRepeatCount = nextU8()
                val stepCount = nextU8()
                require(stepCount in 1..CurveSequenceDocument.MAX_GROUP_STEPS) { "Sequence step count out of range" }
                val steps = List(stepCount) {
                    val repeatCount = nextU8()
                    val restAfter = nextU8()
                    val stepNameLen = nextU16()
                    require(stepNameLen in 1..MAX_NAME_BYTES) { "Invalid step name length" }
                    need(stepNameLen)
                    val stepName = decodeUtf8(bytes, offset, stepNameLen)
                    offset += stepNameLen
                    val curveBodyLen = nextU16()
                    require(curveBodyLen >= 10) { "Invalid embedded curve length" }
                    need(curveBodyLen)
                    val curve = decodeV1Body(bytes, offset, offset + curveBodyLen)
                    offset += curveBodyLen
                    CurveSequenceDocument.GroupStep(
                        sourceCurveId = null,
                        stepName = stepName,
                        curve = curve,
                        repeatCount = repeatCount,
                        restAfterSeconds = restAfter,
                    )
                }
                CurveSequenceDocument(
                    id = id,
                    name = name,
                    targetHundredthsGram = targetHundredthsGram,
                    mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
                    customGroup = CurveSequenceDocument.CustomGroupConfig(
                        steps = steps,
                        groupRepeatCount = groupRepeatCount,
                    ),
                )
            }
        }
        require(offset == end) { "Unexpected trailing bytes in sequence payload" }
        return doc.also { it.validate() }
    }

    private fun encodeV3Body(document: CustomCurveDocument, includeUuid: Boolean): ByteArray {
        document.validate()
        val advanced = requireNotNull(document.advancedProfile) { "v3 share payload requires advancedProfile" }
        val nameBytes = document.name.toByteArray(Charsets.UTF_8)
        require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_NAME_BYTES) { "Curve name UTF-8 size out of range" }
        val canEmbedUuid = includeUuid && document.id.startsWith("draft-")
        val categoryIdx = document.category?.let { V3_CATEGORIES.indexOf(it) }?.takeIf { it >= 0 }
        val flags = (if (canEmbedUuid) 0x01 else 0) or (if (categoryIdx != null) 0x02 else 0)

        val out = ByteArrayOutputStream(96 + nameBytes.size + advanced.stages.size * 16)
        out.write(VERSION_V3)
        out.write(flags)
        if (canEmbedUuid) {
            val uuid = UUID.fromString(document.id.removePrefix("draft-"))
            writeLong(out, uuid.mostSignificantBits)
            writeLong(out, uuid.leastSignificantBits)
        }
        out.write(document.temperatureC and 0xFF)
        writeU16(out, document.targetHundredthsGram)
        writeU16(out, advanced.compensationHundredthsGram and 0xFFFF)
        if (categoryIdx != null) {
            out.write(categoryIdx and 0xFF)
        }
        out.write(advanced.stages.size and 0xFF)
        advanced.stages.forEach { st ->
            val stNameBytes = st.name.toByteArray(Charsets.UTF_8)
            require(stNameBytes.size <= 120) { "Stage name UTF-8 size out of range" }
            val packed = (st.action.code and 0x07) or
                ((st.exitType.code and 0x07) shl 3) or
                (if (st.safetyTimeoutSeconds != null) 0x40 else 0) or
                (if (st.safetyWaterMl != null) 0x80 else 0)
            out.write(packed)
            out.write(st.targetTenths and 0xFF)
            writeU16(out, st.exitValue)
            st.safetyTimeoutSeconds?.let { out.write(it and 0xFF) }
            st.safetyWaterMl?.let { writeU16(out, it) }
            out.write(stNameBytes.size and 0xFF)
            out.write(stNameBytes)
        }
        writeU16(out, nameBytes.size)
        out.write(nameBytes)
        return out.toByteArray()
    }

    private fun decodeV3Body(bytes: ByteArray, start: Int, end: Int): CustomCurveDocument {
        val bodyLen = end - start
        require(bodyLen >= 10) { "Advanced curve payload truncated" }
        var offset = start
        fun need(count: Int) { require(offset + count <= end) { "Advanced curve payload truncated" } }
        fun nextU8(): Int { need(1); return bytes[offset++].toInt() and 0xFF }
        fun nextU16(): Int { need(2); val value = readU16(bytes, offset); offset += 2; return value }
        fun nextI16(): Int = nextU16().toShort().toInt()
        fun nextLong(): Long {
            need(8)
            var result = 0L
            repeat(8) { result = (result shl 8) or (bytes[offset++].toLong() and 0xFFL) }
            return result
        }

        val version = nextU8()
        require(version == VERSION_V3) { "Invalid v3 curve version: $version" }
        val flags = nextU8()
        require((flags and 0xFC) == 0) { "Unknown v3 curve flag bits" }
        val hasUuid = (flags and 0x01) != 0
        val hasCategory = (flags and 0x02) != 0
        val id = if (hasUuid) {
            "draft-${UUID(nextLong(), nextLong())}"
        } else {
            val prefix = "openhoyi-share-v3:".toByteArray(Charsets.UTF_8)
            val seed = ByteArray(prefix.size + bodyLen)
            prefix.copyInto(seed, 0)
            bytes.copyInto(seed, prefix.size, start, end)
            "draft-${UUID.nameUUIDFromBytes(seed)}"
        }
        val temperatureC = nextU8()
        val targetHundredthsGram = nextU16()
        val compensation = nextI16()
        val category = if (hasCategory) {
            val idx = nextU8()
            require(idx in V3_CATEGORIES.indices) { "Invalid v3 category index" }
            V3_CATEGORIES[idx]
        } else null
        val stageCount = nextU8()
        require(stageCount in 1..AdvancedCurveProfile.MAX_STAGES) { "Advanced stage count out of range" }
        val stages = List(stageCount) {
            val packed = nextU8()
            val action = AdvancedCurveProfile.StageAction.fromCode(packed and 0x07)
            val exitCode = (packed ushr 3) and 0x07
            require(exitCode in 0..2) { "Unsupported v3 exit condition code: $exitCode" }
            val exitType = AdvancedCurveProfile.ExitConditionType.fromCode(exitCode)
            val hasTimeout = (packed and 0x40) != 0
            val hasWater = (packed and 0x80) != 0
            val targetTenths = nextU8()
            val exitValue = nextU16()
            val safetyTimeout = if (hasTimeout) nextU8() else null
            val safetyWater = if (hasWater) nextU16() else null
            val stNameLen = nextU8()
            require(stNameLen <= 120) { "Invalid stage name length" }
            need(stNameLen)
            val stName = if (stNameLen == 0) "" else decodeUtf8(bytes, offset, stNameLen)
            offset += stNameLen
            AdvancedCurveProfile.Stage(
                name = stName,
                action = action,
                targetTenths = targetTenths,
                exitType = exitType,
                exitValue = exitValue,
                safetyTimeoutSeconds = safetyTimeout,
                safetyWaterMl = safetyWater,
            )
        }
        val nameLen = nextU16()
        require(nameLen in 1..MAX_NAME_BYTES) { "Invalid curve name length" }
        need(nameLen)
        val name = decodeUtf8(bytes, offset, nameLen)
        offset += nameLen
        require(offset == end) { "Unexpected trailing bytes in v3 curve payload" }
        val advanced = AdvancedCurveProfile(stages, compensation).also { it.validate() }
        return CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = temperatureC,
            targetHundredthsGram = targetHundredthsGram,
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

    private fun encodeV4Body(document: CustomCurveDocument, includeUuid: Boolean): ByteArray {
        document.validate()
        val advanced = requireNotNull(document.advancedProfile) { "v4 share payload requires advancedProfile" }
        val nameBytes = document.name.toByteArray(Charsets.UTF_8)
        require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_NAME_BYTES) { "Curve name UTF-8 size out of range" }
        val canEmbedUuid = includeUuid && document.id.startsWith("draft-")
        val categoryIdx = document.category?.let { V3_CATEGORIES.indexOf(it) }?.takeIf { it >= 0 }
        val flags = (if (canEmbedUuid) 0x01 else 0) or (if (categoryIdx != null) 0x02 else 0)

        val out = ByteArrayOutputStream(96 + nameBytes.size + advanced.stages.size * 20)
        out.write(VERSION_V4)
        out.write(flags)
        if (canEmbedUuid) {
            val uuid = UUID.fromString(document.id.removePrefix("draft-"))
            writeLong(out, uuid.mostSignificantBits)
            writeLong(out, uuid.leastSignificantBits)
        }
        out.write(document.temperatureC and 0xFF)
        writeU16(out, document.targetHundredthsGram)
        writeU16(out, advanced.compensationHundredthsGram and 0xFFFF)
        if (categoryIdx != null) {
            out.write(categoryIdx and 0xFF)
        }
        out.write(advanced.stages.size and 0xFF)
        advanced.stages.forEach { st ->
            val stNameBytes = st.name.toByteArray(Charsets.UTF_8)
            require(stNameBytes.size <= 120) { "Stage name UTF-8 size out of range" }
            val packed = (st.action.code and 0x07) or
                ((st.exitType.code and 0x07) shl 3) or
                (if (st.safetyTimeoutSeconds != null) 0x40 else 0) or
                (if (st.safetyWaterMl != null) 0x80 else 0)
            val sec = st.secondaryExitCondition
            val extFlags = if (sec != null) 0x01 or ((sec.type.code and 0x07) shl 1) else 0x00
            out.write(packed)
            out.write(extFlags)
            out.write(st.targetTenths and 0xFF)
            writeU16(out, st.exitValue)
            sec?.let { writeU16(out, it.value) }
            st.safetyTimeoutSeconds?.let { out.write(it and 0xFF) }
            st.safetyWaterMl?.let { writeU16(out, it) }
            out.write(stNameBytes.size and 0xFF)
            out.write(stNameBytes)
        }
        writeU16(out, nameBytes.size)
        out.write(nameBytes)
        return out.toByteArray()
    }

    private fun decodeV4Body(bytes: ByteArray, start: Int, end: Int): CustomCurveDocument {
        val bodyLen = end - start
        require(bodyLen >= 10) { "Advanced v4 curve payload truncated" }
        var offset = start
        fun need(count: Int) { require(offset + count <= end) { "Advanced v4 curve payload truncated" } }
        fun nextU8(): Int { need(1); return bytes[offset++].toInt() and 0xFF }
        fun nextU16(): Int { need(2); val value = readU16(bytes, offset); offset += 2; return value }
        fun nextI16(): Int = nextU16().toShort().toInt()
        fun nextLong(): Long {
            need(8)
            var result = 0L
            repeat(8) { result = (result shl 8) or (bytes[offset++].toLong() and 0xFFL) }
            return result
        }

        val version = nextU8()
        require(version == VERSION_V4) { "Invalid v4 curve version: $version" }
        val flags = nextU8()
        require((flags and 0xFC) == 0) { "Unknown v4 curve flag bits" }
        val hasUuid = (flags and 0x01) != 0
        val hasCategory = (flags and 0x02) != 0
        val id = if (hasUuid) {
            "draft-${UUID(nextLong(), nextLong())}"
        } else {
            val prefix = "openhoyi-share-v4:".toByteArray(Charsets.UTF_8)
            val seed = ByteArray(prefix.size + bodyLen)
            prefix.copyInto(seed, 0)
            bytes.copyInto(seed, prefix.size, start, end)
            "draft-${UUID.nameUUIDFromBytes(seed)}"
        }
        val temperatureC = nextU8()
        val targetHundredthsGram = nextU16()
        val compensation = nextI16()
        val category = if (hasCategory) {
            val idx = nextU8()
            require(idx in V3_CATEGORIES.indices) { "Invalid v4 category index" }
            V3_CATEGORIES[idx]
        } else null
        val stageCount = nextU8()
        require(stageCount in 1..AdvancedCurveProfile.MAX_STAGES) { "Advanced stage count out of range" }
        val stages = List(stageCount) {
            val packed = nextU8()
            val action = AdvancedCurveProfile.StageAction.fromCode(packed and 0x07)
            val exitType = AdvancedCurveProfile.ExitConditionType.fromCode((packed ushr 3) and 0x07)
            val hasTimeout = (packed and 0x40) != 0
            val hasWater = (packed and 0x80) != 0
            val extFlags = nextU8()
            require((extFlags and 0xF0) == 0) { "Unknown v4 stage extension flag bits" }
            val hasSecondary = (extFlags and 0x01) != 0
            val secCode = (extFlags ushr 1) and 0x07
            if (!hasSecondary) require(secCode == 0) { "Non-zero secondary type without flag" }
            val targetTenths = nextU8()
            val exitValue = nextU16()
            val secondary = if (hasSecondary) {
                AdvancedCurveProfile.ExitCondition(
                    type = AdvancedCurveProfile.ExitConditionType.fromCode(secCode),
                    value = nextU16(),
                )
            } else null
            val safetyTimeout = if (hasTimeout) nextU8() else null
            val safetyWater = if (hasWater) nextU16() else null
            val stNameLen = nextU8()
            require(stNameLen <= 120) { "Invalid stage name length" }
            need(stNameLen)
            val stName = if (stNameLen == 0) "" else decodeUtf8(bytes, offset, stNameLen)
            offset += stNameLen
            AdvancedCurveProfile.Stage(
                name = stName,
                action = action,
                targetTenths = targetTenths,
                exitType = exitType,
                exitValue = exitValue,
                safetyTimeoutSeconds = safetyTimeout,
                safetyWaterMl = safetyWater,
                secondaryExitCondition = secondary,
            )
        }
        val nameLen = nextU16()
        require(nameLen in 1..MAX_NAME_BYTES) { "Invalid curve name length" }
        need(nameLen)
        val name = decodeUtf8(bytes, offset, nameLen)
        offset += nameLen
        require(offset == end) { "Unexpected trailing bytes in v4 curve payload" }
        val advanced = AdvancedCurveProfile(stages, compensation).also { it.validate() }
        return CustomCurveDocument(
            id = id,
            name = name,
            temperatureC = temperatureC,
            targetHundredthsGram = targetHundredthsGram,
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

    private fun finalizeFrame(body: ByteArray): String {
        val frame = ByteArray(body.size + 2)
        body.copyInto(frame, 0)
        val crc = crc16(body, body.size)
        frame[body.size] = ((crc ushr 8) and 0xFF).toByte()
        frame[body.size + 1] = (crc and 0xFF).toByte()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(frame)
        require(encoded.length <= MAX_PAYLOAD_CHARS) { "Encoded share payload exceeds QR limit" }
        return encoded
    }

    private fun decodeUtf8(bytes: ByteArray, offset: Int, length: Int): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, offset, length))
        .toString()

    private data class ConfigHeader(
        val pressureLogic: Boolean,
        val variableFlowLogic: Boolean,
        val firstSegmentFlowMode: Boolean,
        val preinfusionSeconds: Int,
        val firstDurationSeconds: Int,
        val compensationHundredthsGram: Int,
    )

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeLong(out: ByteArrayOutputStream, value: Long) {
        for (shift in 56 downTo 0 step 8) out.write(((value ushr shift) and 0xFFL).toInt())
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    internal fun crc16(bytes: ByteArray, length: Int): Int {
        var crc = 0xFFFF
        for (index in 0 until length) {
            crc = crc xor ((bytes[index].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) and 0xFFFF
                else (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }
}

/**
 * Deduplicates consecutive `recipe_imported` failure analytics events when a user repeatedly taps
 * "Import preview" on the same unchanged invalid input, and ignores empty/whitespace-only inputs.
 */
internal class CurveImportFailureTracker {
    private var lastFailedKey: Pair<String, String>? = null

    fun shouldTrackFailure(source: String, rawInput: String): Boolean {
        val normalized = CurveShareCodec.stripInvisibleFormatChars(rawInput).trim()
        if (normalized.isEmpty()) return false
        val key = source to normalized
        if (lastFailedKey == key) return false
        lastFailedKey = key
        return true
    }

    fun onInputChanged(currentInput: String) {
        val normalized = CurveShareCodec.stripInvisibleFormatChars(currentInput).trim()
        if (lastFailedKey?.second != normalized) {
            lastFailedKey = null
        }
    }

    fun onSuccess() {
        lastFailedKey = null
    }
}
