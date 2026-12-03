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

/**
 * Lossless compact binary codec + share URL parser for [CustomCurveDocument].
 *
 * Permanent framing invariant (v1 and all future versions):
 * - byte[0]: protocol version (1..255; v1 = 0x01). Any incompatible format bump increments this byte.
 * - last 2 bytes: big-endian CRC-16/CCITT-FALSE over all preceding bytes.
 *   Older clients verify CRC-16 before checking byte[0] so genuine future versions reliably
 *   trigger an upgrade notice while corrupted/random payloads still report invalid format.
 *
 * Wire format v1 (big-endian, before Base64URL-without-padding):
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
 */
internal object CurveShareCodec {
    private const val VERSION_V1 = 0x01
    const val MAX_SUPPORTED_VERSION = VERSION_V1
    private const val MAX_PAYLOAD_CHARS = 1024
    private const val MAX_NAME_BYTES = 300

    const val PAGES_BASE_URL = "https://boolean93.github.io/openhoyi/curve/#"
    const val DEEP_LINK_PREFIX = "openhoyi://curve#"

    fun encodePayload(document: CustomCurveDocument, includeUuid: Boolean = false): String {
        document.validate()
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

        val body = out.toByteArray()
        val crc = crc16(body, body.size)
        writeU16(out, crc)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    fun encodeShareUrl(document: CustomCurveDocument): String = PAGES_BASE_URL + encodePayload(document)

    fun encodeDeepLink(document: CustomCurveDocument): String = DEEP_LINK_PREFIX + encodePayload(document)

    fun decodePayload(payload: String): CustomCurveDocument {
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
        val expectedCrc = readU16(bytes, bytes.size - 2)
        val actualCrc = crc16(bytes, bytes.size - 2)
        require(expectedCrc == actualCrc) { "Curve payload checksum mismatch" }

        var offset = 0
        val limit = bytes.size - 2
        fun need(count: Int) { require(offset + count <= limit) { "Curve payload truncated" } }
        fun nextU8(): Int { need(1); return bytes[offset++].toInt() and 0xFF }
        fun nextU16(): Int { need(2); val value = readU16(bytes, offset); offset += 2; return value }
        fun nextI16(): Int { return nextU16().toShort().toInt() }
        fun nextLong(): Long {
            need(8)
            var result = 0L
            repeat(8) { result = (result shl 8) or (bytes[offset++].toLong() and 0xFFL) }
            return result
        }

        val version = nextU8()
        if (version > VERSION_V1) {
            throw UnsupportedCurveShareVersionException(foundVersion = version, maxSupportedVersion = VERSION_V1)
        }
        require(version == VERSION_V1) { "Unsupported curve share version: $version" }
        require(bytes.size >= 12) { "Curve payload truncated" }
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
            val seed = ByteArray("openhoyi-share-v1:".length + limit)
            "openhoyi-share-v1:".toByteArray(Charsets.UTF_8).copyInto(seed, 0)
            bytes.copyInto(seed, "openhoyi-share-v1:".length, 0, limit)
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
        val name = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, nameLen))
            .toString()
        offset += nameLen
        require(offset == limit) { "Unexpected trailing bytes in curve payload" }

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

    /**
     * Extract payload from a supported OpenHOYI curve share URL or deep link, or return null if [raw] is not a link.
     * Supports:
     * - https://boolean93.github.io/openhoyi/curve/#<payload>
     * - https://boolean93.github.io/openhoyi/curve#<payload>
     * - openhoyi://curve#<payload>
     * - openhoyi://curve?d=<payload>
     */
    fun extractPayloadFromLink(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_PAYLOAD_CHARS + 128) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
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
        if (fragment != null) return fragment.removePrefix("c=").removePrefix("d=").trim()
        val query = uri.rawQuery ?: return null
        return query.split('&')
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
            }
            .firstOrNull { (key, _) -> key == "d" || key == "c" }
            ?.second
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * Unified import decoder: accepts share links, deep links, or legacy/standard JSON documents.
     */
    fun decodeImportInput(raw: String): CustomCurveDocument {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Empty curve input" }
        val linkPayload = extractPayloadFromLink(trimmed)
        if (linkPayload != null) return decodePayload(linkPayload)
        return CustomCurveDocument.decode(trimmed)
    }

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
