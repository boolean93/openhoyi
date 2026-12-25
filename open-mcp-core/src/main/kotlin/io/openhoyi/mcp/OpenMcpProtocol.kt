package io.openhoyi.mcp

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Protocol constants, scopes, resource URIs, and offline pairing QR codec for
 * OpenHOYI Open MCP Server (Streamable HTTP + SSE). Pure Kotlin/JDK, zero third-party runtime deps.
 */
object OpenMcpProtocol {
    const val PROTOCOL_VERSION = "2025-03-26"
    val SUPPORTED_PROTOCOL_VERSIONS: Set<String> = setOf("2025-03-26", "2025-06-18", "2024-11-05")
    const val PAIR_PROTOCOL_VERSION = 1

    const val DEFAULT_PORT_RELEASE = 19733
    const val DEFAULT_PORT_MOCK = 19734

    const val NSD_SERVICE_TYPE = "_openhoyi-mcp._tcp."
    const val NSD_SERVICE_NAME_PREFIX = "OpenHOYI-MCP-"

    const val PATH_MCP = "/v1/mcp"
    const val PATH_PAIR_HELLO = "/v1/mcp-pair/hello"
    const val PATH_PAIR_REQUEST = "/v1/mcp-pair/request"
    const val PATH_PAIR_POLL = "/v1/mcp-pair/poll"

    const val HEADER_SESSION_ID = "Mcp-Session-Id"
    const val HEADER_LAST_EVENT_ID = "Last-Event-ID"
    const val HEADER_AUTHORIZATION = "Authorization"

    const val MAX_BODY_BYTES = 2 * 1024 * 1024
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_HEADER_COUNT = 64
    const val READ_TIMEOUT_MS = 15_000
    const val SERVER_THREADS = 4
    const val MAX_SESSIONS = 16
    const val SESSION_IDLE_TTL_MS = 30L * 60L * 1000L
    const val MAX_SSE_CONNECTIONS = 8
    const val SSE_QUEUE_CAPACITY = 64
    const val SSE_KEEPALIVE_MS = 25_000L
    const val MAX_EVENT_LOG_SIZE = 200

    const val PAIR_PIN_TTL_MS = 60_000L
    const val PAIR_MAX_FAILURES = 5
    const val PAIR_LOCKOUT_MS = 300_000L

    const val PAIR_STATUS_PENDING = "PENDING_APPROVAL"
    const val PAIR_STATUS_APPROVED = "APPROVED"
    const val PAIR_STATUS_REJECTED = "REJECTED"
    const val PAIR_STATUS_EXPIRED = "EXPIRED"

    const val RESOURCE_EVENTS = "openhoyi://events"
    const val RESOURCE_TELEMETRY_LIVE = "openhoyi://telemetry/live"

    const val EVENT_SHOT_COMPLETED = "shot.completed"
    const val EVENT_SHOT_UPDATED = "shot.updated"
    const val EVENT_SHOT_REVERTED = "shot.reverted"
    const val EVENT_PROPOSAL_RESOLVED = "proposal.resolved"
    const val EVENT_DEVICE_ONLINE = "device.online"
    const val EVENT_DEVICE_OFFLINE = "device.offline"
    const val EVENT_ALARM_RAISED = "alarm.raised"
    const val EVENT_ALARM_CLEARED = "alarm.cleared"

    const val SERVER_INSTRUCTIONS =
        "OpenHOYI is an Android espresso & pour-over companion app for HOYI coffee machines, Bluetooth scales, " +
            "bean inventory, and extraction recipes. Units: pressure in bar, temperature in °C, weight/dose in g, " +
            "water in mL, flow in mL/s or g/s, timestamps in Unix epoch ms. " +
            "Call list_extraction_history first to obtain exact shotId values before calling get_extraction_samples. " +
            "Call list_beans first to obtain exact beanId/batchId values before calling get_bean_detail or editing beans. " +
            "Call get_curve_document before replacing or copying a curve. " +
            "UNKNOWN shot status is not a confirmed completed extraction. " +
            "All propose_* tools queue drafts for in-app user confirmation and never save silently. " +
            "Device control is strictly limited to gated Bluetooth transport disconnect (disconnect_device, requires control:device) " +
            "and gated idle coffee machine sleep (sleep_coffee_machine, requires control:power). " +
            "Heating, brewing start/stop, emergency stop, and machine setting writes are never exposed."

    private val secureRandom = SecureRandom()

    fun generatePin6(): String = "%06d".format(secureRandom.nextInt(1_000_000))

    fun generateBearerToken(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "ohmcp_$hex"
    }

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(ab, bb)
    }

    fun tokenPrefix(token: String): String =
        if (token.length <= 12) token else "${token.take(10)}...${token.takeLast(4)}"
}

enum class OpenMcpScope(val wire: String) {
    READ("read"),
    PROPOSE("propose"),
    WRITE_NOTES("write:notes"),
    WRITE_BEANS("write:beans"),
    WRITE_CURVES("write:curves"),
    CONTROL_DEVICE("control:device"),
    CONTROL_POWER("control:power");

    companion object {
        val DEFAULT_SCOPES: Set<OpenMcpScope> = setOf(READ)

        fun fromWire(value: String?): OpenMcpScope? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }

        fun parseList(raw: Collection<String>?): Set<OpenMcpScope> {
            if (raw.isNullOrEmpty()) return DEFAULT_SCOPES
            val parsed = raw.mapNotNull(::fromWire).toMutableSet()
            if (parsed.isEmpty()) parsed += READ
            return parsed
        }
    }
}

/**
 * Offline pairing QR URI codec for OpenHOYI Open MCP:
 * openhoyi://mcp-pair?v=1&host=192.168.1.20&port=19733&pin=482916&sid=...&app=...&bt=...&dn=...&path=/v1/mcp
 */
object OpenMcpPairingQrCodec {
    const val SCHEME = "openhoyi"
    const val HOST_AUTHORITY = "mcp-pair"
    const val PREFIX = "$SCHEME://$HOST_AUTHORITY"

    data class Payload(
        val protocolVersion: Int = OpenMcpProtocol.PAIR_PROTOCOL_VERSION,
        val host: String,
        val port: Int,
        val pin: String,
        val serverId: String,
        val serverAppId: String,
        val serverBuildType: String,
        val deviceName: String,
        val mcpPath: String = OpenMcpProtocol.PATH_MCP,
    )

    fun encode(payload: Payload): String {
        require(payload.host.isNotBlank()) { "host required" }
        require(payload.port in 1..65535) { "invalid port" }
        require(payload.serverId.isNotBlank()) { "serverId required" }
        val sb = StringBuilder(192)
        sb.append(PREFIX).append("?v=").append(payload.protocolVersion)
        appendParam(sb, "host", payload.host.trim())
        appendParam(sb, "port", payload.port.toString())
        if (payload.pin.isNotBlank()) appendParam(sb, "pin", payload.pin.trim())
        appendParam(sb, "sid", payload.serverId.trim())
        if (payload.serverAppId.isNotBlank()) appendParam(sb, "app", payload.serverAppId.trim())
        if (payload.serverBuildType.isNotBlank()) appendParam(sb, "bt", payload.serverBuildType.trim())
        if (payload.deviceName.isNotBlank()) appendParam(sb, "dn", payload.deviceName.trim())
        if (payload.mcpPath.isNotBlank()) appendParam(sb, "path", payload.mcpPath.trim())
        return sb.toString()
    }

    fun decode(uri: String?): Payload? {
        if (uri.isNullOrBlank()) return null
        val trimmed = uri.trim()
        if (!trimmed.startsWith("$PREFIX?")) return null
        val query = trimmed.substring(PREFIX.length + 1)
        val params = parseQuery(query)
        val version = params["v"]?.toIntOrNull() ?: return null
        val port = params["port"]?.toIntOrNull() ?: return null
        val host = params["host"]?.trim().orEmpty()
        val sid = params["sid"]?.trim().orEmpty()
        if (version <= 0 || port !in 1..65535 || host.isEmpty() || sid.isEmpty()) return null
        return Payload(
            protocolVersion = version,
            host = host,
            port = port,
            pin = params["pin"]?.trim().orEmpty(),
            serverId = sid,
            serverAppId = params["app"]?.trim().orEmpty(),
            serverBuildType = params["bt"]?.trim().orEmpty(),
            deviceName = params["dn"]?.trim().orEmpty(),
            mcpPath = params["path"]?.trim().orEmpty().ifEmpty { OpenMcpProtocol.PATH_MCP },
        )
    }

    private fun appendParam(sb: StringBuilder, key: String, value: String) {
        sb.append('&').append(key).append('=').append(URLEncoder.encode(value, "UTF-8"))
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            val rawVal = if (eq >= 0) part.substring(eq + 1) else ""
            map[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(rawVal, "UTF-8")
        }
        return map
    }
}
