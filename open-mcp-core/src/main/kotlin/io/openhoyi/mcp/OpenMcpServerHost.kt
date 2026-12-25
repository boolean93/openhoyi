package io.openhoyi.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * OpenHOYI Open MCP Server Host:
 * - MCP Streamable HTTP (POST/GET/DELETE /v1/mcp) with multi-client sessions & SSE streaming
 * - BeanShelf-style 6-digit PIN pairing (/v1/mcp-pair/hello, /request, /poll)
 * - Per-client Bearer Token + dynamic Scope filtering on tools/list & tools/call
 * - OpenEventLog replay on SSE Last-Event-ID + live telemetry resource subscription
 */
class OpenMcpServerHost(
    private val delegate: Delegate,
    val eventLog: OpenEventLog,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class AuthorizedClient(
        val clientId: String,
        val clientName: String,
        val scopes: Set<OpenMcpScope>,
    )

    data class PendingPairRequest(
        val pairSessionId: String,
        val clientId: String,
        val clientDeviceName: String,
        val clientAppId: String,
        val requestedScopes: Set<OpenMcpScope>,
        val confirmationPin: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        @Volatile var status: String = OpenMcpProtocol.PAIR_STATUS_PENDING,
        @Volatile var grantedScopes: Set<OpenMcpScope> = OpenMcpScope.DEFAULT_SCOPES,
        @Volatile var pendingTokenDelivery: String? = null,
        @Volatile var tokenDelivered: Boolean = false,
    )

    data class ActivePinInfo(
        val pin: String,
        val expiresAtMs: Long,
    )

    data class McpSession(
        val sessionId: String,
        val clientId: String,
        val clientName: String,
        val createdAtMs: Long,
        @Volatile var lastActiveAtMs: Long,
        @Volatile var subscribeEvents: Boolean = true,
        @Volatile var subscribeTelemetry: Boolean = false,
    )

    interface Delegate {
        fun getServerId(): String
        fun getServerAppId(): String
        fun getServerBuildType(): String
        fun getServerVersionName(): String
        fun getDeviceName(): String

        /** Validates a raw Bearer token and returns the client record if active, null otherwise. */
        fun authenticateBearerToken(rawToken: String): AuthorizedClient?

        /** Records recent activity timestamp for a client (best-effort). */
        fun recordClientActivity(clientId: String, atMs: Long) {}

        /** Persists a newly approved paired client with the freshly generated bearer token. */
        fun savePairedClient(
            clientId: String,
            clientName: String,
            clientAppId: String,
            rawToken: String,
            grantedScopes: Set<OpenMcpScope>,
            pairedAtMs: Long,
        )

        fun onPendingPairRequestsChanged(pending: List<PendingPairRequest>) {}
        fun onClientPaired(clientId: String, clientName: String, grantedScopes: Set<OpenMcpScope>) {}

        /** Returns the complete list of registered MCP tools. */
        fun listAllTools(): List<McpToolDefinition>

        /** Returns latest live telemetry JSON for resources/read on openhoyi://telemetry/live. */
        fun readLiveTelemetryJson(): JSONObject = JSONObject().put("status", "unavailable")
    }

    private val sseHub = SseConnectionHub()
    private val httpServer = McpHttpServer(object : McpHttpServer.Handler {
        override fun handle(request: McpHttpServer.HttpRequest): McpHttpServer.HttpAction = route(request)
    })

    private val sessions = ConcurrentHashMap<String, McpSession>()
    private val pairLock = Any()
    private val pairSessions = LinkedHashMap<String, PendingPairRequest>()
    private val failureStates = HashMap<String, LongArray>() // [count, lockedUntilMs]
    private var activePin: String? = null
    private var activePinExpiresAtMs: Long = 0L

    @Throws(IOException::class)
    fun start(bindAddress: InetAddress?, port: Int): Int {
        sseHub.start()
        return try {
            httpServer.start(bindAddress, port)
        } catch (e: IOException) {
            sseHub.stop()
            throw e
        }
    }

    fun stop() {
        httpServer.stop()
        sseHub.stop()
        sessions.clear()
        synchronized(pairLock) {
            pairSessions.clear()
        }
    }

    fun isRunning(): Boolean = httpServer.isRunning()
    fun getBoundPort(): Int = httpServer.getBoundPort()
    fun activeSseCount(): Int = sseHub.activeCount()
    fun hasTelemetrySubscribers(): Boolean = sseHub.hasTelemetrySubscribers()

    fun emitBusinessEvent(
        type: String,
        shotId: String? = null,
        proposalId: String? = null,
        summary: JSONObject = JSONObject(),
        occurredAtMs: Long = clock(),
    ): OpenEvent {
        val event = eventLog.append(type, shotId, proposalId, summary, occurredAtMs)
        if (httpServer.isRunning()) {
            sseHub.broadcastBusinessEvent(event)
        }
        return event
    }

    fun broadcastLiveTelemetry(telemetryPayload: JSONObject) {
        if (httpServer.isRunning() && sseHub.hasTelemetrySubscribers()) {
            sseHub.broadcastTelemetry(telemetryPayload)
        }
    }

    fun revokeClientConnections(clientId: String) {
        val toRemove = sessions.values.filter { it.clientId == clientId }.map { it.sessionId }
        for (sid in toRemove) sessions.remove(sid)
        sseHub.closeClient(clientId)
    }

    fun ensureActivePin(): ActivePinInfo = synchronized(pairLock) {
        val now = clock()
        if (activePin == null || now >= activePinExpiresAtMs) {
            activePin = OpenMcpProtocol.generatePin6()
            activePinExpiresAtMs = now + OpenMcpProtocol.PAIR_PIN_TTL_MS
        }
        ActivePinInfo(activePin!!, activePinExpiresAtMs)
    }

    fun rotatePin(): ActivePinInfo = synchronized(pairLock) {
        val now = clock()
        activePin = OpenMcpProtocol.generatePin6()
        activePinExpiresAtMs = now + OpenMcpProtocol.PAIR_PIN_TTL_MS
        ActivePinInfo(activePin!!, activePinExpiresAtMs)
    }

    fun getPendingPairRequests(): List<PendingPairRequest> = synchronized(pairLock) {
        pruneExpiredPairingsLocked(clock())
        pairSessions.values.filter { it.status == OpenMcpProtocol.PAIR_STATUS_PENDING }
    }

    fun approvePairRequest(
        pairSessionId: String,
        grantedScopes: Set<OpenMcpScope> = OpenMcpScope.DEFAULT_SCOPES,
    ): Boolean {
        val now = clock()
        val effectiveScopes = if (grantedScopes.isEmpty()) OpenMcpScope.DEFAULT_SCOPES else (grantedScopes + OpenMcpScope.READ)
        val approvedReq: PendingPairRequest
        val token: String
        val pendingSnapshot: List<PendingPairRequest>
        synchronized(pairLock) {
            pruneExpiredPairingsLocked(now)
            val req = pairSessions[pairSessionId] ?: return false
            if (req.status != OpenMcpProtocol.PAIR_STATUS_PENDING) return false
            token = OpenMcpProtocol.generateBearerToken()
            req.status = OpenMcpProtocol.PAIR_STATUS_APPROVED
            req.grantedScopes = effectiveScopes
            req.pendingTokenDelivery = token
            req.tokenDelivered = false
            // Rotate PIN immediately after approval so old PIN cannot be reused.
            activePin = null
            activePinExpiresAtMs = 0L
            approvedReq = req
            pendingSnapshot = pairSessions.values.filter { it.status == OpenMcpProtocol.PAIR_STATUS_PENDING }
        }
        delegate.savePairedClient(
            clientId = approvedReq.clientId,
            clientName = approvedReq.clientDeviceName.ifBlank { approvedReq.clientId },
            clientAppId = approvedReq.clientAppId,
            rawToken = token,
            grantedScopes = effectiveScopes,
            pairedAtMs = now,
        )
        delegate.onClientPaired(
            approvedReq.clientId,
            approvedReq.clientDeviceName.ifBlank { approvedReq.clientId },
            effectiveScopes,
        )
        delegate.onPendingPairRequestsChanged(pendingSnapshot)
        return true
    }

    fun rejectPairRequest(pairSessionId: String): Boolean {
        val pendingSnapshot: List<PendingPairRequest>
        synchronized(pairLock) {
            val req = pairSessions[pairSessionId] ?: return false
            if (req.status != OpenMcpProtocol.PAIR_STATUS_PENDING) return false
            req.status = OpenMcpProtocol.PAIR_STATUS_REJECTED
            req.pendingTokenDelivery = null
            pendingSnapshot = pairSessions.values.filter { it.status == OpenMcpProtocol.PAIR_STATUS_PENDING }
        }
        delegate.onPendingPairRequestsChanged(pendingSnapshot)
        return true
    }

    private fun route(request: McpHttpServer.HttpRequest): McpHttpServer.HttpAction {
        if (request.method == "OPTIONS") {
            return McpHttpServer.HttpAction.Response.empty(204, corsHeaders())
        }
        return when (request.path) {
            OpenMcpProtocol.PATH_PAIR_HELLO -> handlePairHello(request)
            OpenMcpProtocol.PATH_PAIR_REQUEST -> handlePairRequest(request)
            OpenMcpProtocol.PATH_PAIR_POLL -> handlePairPoll(request)
            OpenMcpProtocol.PATH_MCP -> handleMcp(request)
            else -> McpHttpServer.HttpAction.Response.json(404, """{"error":"NOT_FOUND"}""", corsHeaders())
        }
    }

    // ---- Pairing endpoints ----

    private fun handlePairHello(request: McpHttpServer.HttpRequest): McpHttpServer.HttpAction {
        if (request.method != "GET") {
            return McpHttpServer.HttpAction.Response.json(405, """{"error":"METHOD_NOT_ALLOWED"}""", corsHeaders())
        }
        val body = JSONObject()
            .put("protocolVersion", OpenMcpProtocol.PAIR_PROTOCOL_VERSION)
            .put("mcpProtocolVersion", OpenMcpProtocol.PROTOCOL_VERSION)
            .put("serverId", delegate.getServerId())
            .put("serverAppId", delegate.getServerAppId())
            .put("serverBuildType", delegate.getServerBuildType())
            .put("serverVersionName", delegate.getServerVersionName())
            .put("deviceName", delegate.getDeviceName())
            .put("mcpPath", OpenMcpProtocol.PATH_MCP)
            .put("availableScopes", JSONArray(OpenMcpScope.entries.map { it.wire }))
        return McpHttpServer.HttpAction.Response.json(200, body.toString(), corsHeaders())
    }

    private fun handlePairRequest(request: McpHttpServer.HttpRequest): McpHttpServer.HttpAction {
        if (request.method != "POST") {
            return McpHttpServer.HttpAction.Response.json(405, """{"error":"METHOD_NOT_ALLOWED"}""", corsHeaders())
        }
        val root = runCatching { JSONObject(request.bodyUtf8()) }.getOrNull()
            ?: return McpHttpServer.HttpAction.Response.json(400, """{"error":"BAD_JSON"}""", corsHeaders())
        val pin = root.optString("pin", "").trim()
        val clientId = root.optString("clientId", "").trim().ifEmpty { "mcp-${UUID.randomUUID().toString().take(8)}" }
        val deviceName = root.optString("clientDeviceName", "").trim().ifEmpty {
            root.optString("clientName", "").trim().ifEmpty { clientId }
        }.take(64)
        val appId = root.optString("clientAppId", "").trim().take(80)
        val rawScopes = mutableListOf<String>()
        val scopeArr = root.optJSONArray("requestedScopes")
        if (scopeArr != null) {
            for (i in 0 until scopeArr.length()) {
                scopeArr.optString(i, "").takeIf { it.isNotBlank() }?.let(rawScopes::add)
            }
        }
        val requestedScopes = OpenMcpScope.parseList(rawScopes)
        val now = clock()
        val rateKey = request.remoteAddress.ifBlank { clientId }

        val pendingSnapshot: List<PendingPairRequest>
        val created: PendingPairRequest
        synchronized(pairLock) {
            pruneExpiredPairingsLocked(now)
            val fail = failureStates[rateKey]
            if (fail != null && now < fail[1]) {
                val retryAfterSec = ((fail[1] - now + 999L) / 1000L).coerceAtLeast(1L)
                return McpHttpServer.HttpAction.Response.json(
                    429,
                    JSONObject().put("error", "RATE_LIMITED").put("retryAfterSeconds", retryAfterSec).toString(),
                    corsHeaders(),
                )
            }
            val currentPin = activePin
            val pinValid = currentPin != null && now < activePinExpiresAtMs &&
                OpenMcpProtocol.constantTimeEquals(currentPin, pin)
            if (!pinValid) {
                val state = failureStates.getOrPut(rateKey) { longArrayOf(0L, 0L) }
                state[0]++
                if (state[0] >= OpenMcpProtocol.PAIR_MAX_FAILURES) {
                    state[0] = 0L
                    state[1] = now + OpenMcpProtocol.PAIR_LOCKOUT_MS
                }
                return McpHttpServer.HttpAction.Response.json(
                    401,
                    JSONObject().put("error", "INVALID_OR_EXPIRED_PIN").toString(),
                    corsHeaders(),
                )
            }
            failureStates.remove(rateKey)
            val sessionId = UUID.randomUUID().toString()
            created = PendingPairRequest(
                pairSessionId = sessionId,
                clientId = clientId,
                clientDeviceName = deviceName,
                clientAppId = appId,
                requestedScopes = requestedScopes,
                confirmationPin = pin,
                createdAtMs = now,
                expiresAtMs = now + OpenMcpProtocol.PAIR_PIN_TTL_MS,
            )
            pairSessions[sessionId] = created
            pendingSnapshot = pairSessions.values.filter { it.status == OpenMcpProtocol.PAIR_STATUS_PENDING }
        }
        delegate.onPendingPairRequestsChanged(pendingSnapshot)
        val resp = JSONObject()
            .put("pairSessionId", created.pairSessionId)
            .put("status", created.status)
            .put("expiresAtMs", created.expiresAtMs)
        return McpHttpServer.HttpAction.Response.json(200, resp.toString(), corsHeaders())
    }

    private fun handlePairPoll(request: McpHttpServer.HttpRequest): McpHttpServer.HttpAction {
        if (request.method != "GET") {
            return McpHttpServer.HttpAction.Response.json(405, """{"error":"METHOD_NOT_ALLOWED"}""", corsHeaders())
        }
        val params = parseQuery(request.query)
        val pairSessionId = params["pairSessionId"].orEmpty().trim()
        if (pairSessionId.isEmpty()) {
            return McpHttpServer.HttpAction.Response.json(400, """{"error":"MISSING_PAIR_SESSION_ID"}""", corsHeaders())
        }
        val now = clock()
        synchronized(pairLock) {
            pruneExpiredPairingsLocked(now)
            val req = pairSessions[pairSessionId]
                ?: return McpHttpServer.HttpAction.Response.json(404, """{"error":"NOT_FOUND"}""", corsHeaders())
            val resp = JSONObject()
                .put("pairSessionId", req.pairSessionId)
                .put("status", req.status)
            if (req.status == OpenMcpProtocol.PAIR_STATUS_APPROVED) {
                resp.put("clientId", req.clientId)
                resp.put("mcpPath", OpenMcpProtocol.PATH_MCP)
                resp.put("grantedScopes", JSONArray(req.grantedScopes.map { it.wire }))
                if (!req.tokenDelivered && req.pendingTokenDelivery != null) {
                    resp.put("bearerToken", req.pendingTokenDelivery)
                    req.tokenDelivered = true
                    req.pendingTokenDelivery = null
                }
            }
            return McpHttpServer.HttpAction.Response.json(200, resp.toString(), corsHeaders())
        }
    }

    private fun pruneExpiredPairingsLocked(now: Long) {
        val it = pairSessions.entries.iterator()
        while (it.hasNext()) {
            val req = it.next().value
            if (req.status == OpenMcpProtocol.PAIR_STATUS_PENDING && now >= req.expiresAtMs) {
                req.status = OpenMcpProtocol.PAIR_STATUS_EXPIRED
                req.pendingTokenDelivery = null
            }
            if (now - req.createdAtMs > 10L * 60L * 1000L) {
                it.remove()
            }
        }
    }

    // ---- MCP Streamable HTTP endpoints ----

    private fun authenticateRequest(request: McpHttpServer.HttpRequest): AuthorizedClient? {
        val auth = request.header(OpenMcpProtocol.HEADER_AUTHORIZATION)?.trim() ?: return null
        if (!auth.startsWith("Bearer ", ignoreCase = true)) return null
        val token = auth.substring(7).trim()
        if (token.isEmpty()) return null
        val client = delegate.authenticateBearerToken(token) ?: return null
        delegate.recordClientActivity(client.clientId, clock())
        return client
    }

    private fun handleMcp(request: McpHttpServer.HttpRequest): McpHttpServer.HttpAction {
        val client = authenticateRequest(request)
            ?: return McpHttpServer.HttpAction.Response.json(
                401,
                JSONObject().put("error", "UNAUTHORIZED").put("message", "Valid Authorization: Bearer <token> required").toString(),
                corsHeaders() + ("WWW-Authenticate" to "Bearer"),
            )

        pruneIdleSessions(clock())
        return when (request.method) {
            "POST" -> handleMcpPost(request, client)
            "GET" -> handleMcpGetSse(request, client)
            "DELETE" -> handleMcpDelete(request, client)
            else -> McpHttpServer.HttpAction.Response.json(405, """{"error":"METHOD_NOT_ALLOWED"}""", corsHeaders())
        }
    }

    private fun handleMcpDelete(request: McpHttpServer.HttpRequest, client: AuthorizedClient): McpHttpServer.HttpAction {
        val sid = request.header(OpenMcpProtocol.HEADER_SESSION_ID)?.trim()
        if (!sid.isNullOrEmpty()) {
            val existing = sessions[sid]
            if (existing != null && existing.clientId == client.clientId) {
                sessions.remove(sid)
                sseHub.closeSession(sid)
            }
        }
        return McpHttpServer.HttpAction.Response.empty(204, corsHeaders())
    }

    private fun handleMcpGetSse(request: McpHttpServer.HttpRequest, client: AuthorizedClient): McpHttpServer.HttpAction {
        val accept = request.header("accept").orEmpty()
        if (accept.isNotEmpty() && !accept.contains("text/event-stream", ignoreCase = true) && !accept.contains("*/*")) {
            return McpHttpServer.HttpAction.Response.json(406, """{"error":"NOT_ACCEPTABLE"}""", corsHeaders())
        }
        val queryParams = parseQuery(request.query)
        val reqSid = request.header(OpenMcpProtocol.HEADER_SESSION_ID)?.trim()?.ifEmpty { null }
        val session = reqSid?.let { sessions[it]?.takeIf { s -> s.clientId == client.clientId } }
        val subscribeTelemetry = session?.subscribeTelemetry == true ||
            queryParams["telemetry"].equals("true", ignoreCase = true) ||
            queryParams["telemetry"] == "1"
        val subscribeEvents = session?.subscribeEvents ?: true

        val lastEventId = request.header(OpenMcpProtocol.HEADER_LAST_EVENT_ID)?.trim()?.toLongOrNull()
        val replayFrames = if (lastEventId != null) {
            eventLog.since(lastEventId).map(SseConnectionHub::formatBusinessEventFrame)
        } else {
            emptyList()
        }

        val initialFrames = buildList {
            add(": connected server=${delegate.getServerId()} latestSeq=${eventLog.latestSeq()}\n\n")
            addAll(replayFrames)
        }
        val extraHeaders = LinkedHashMap<String, String>(corsHeaders())
        if (session != null) {
            extraHeaders[OpenMcpProtocol.HEADER_SESSION_ID] = session.sessionId
            session.lastActiveAtMs = clock()
        }

        return McpHttpServer.HttpAction.SseUpgrade(extraHeaders) { socket, output ->
            sseHub.attach(
                clientId = client.clientId,
                sessionId = session?.sessionId,
                socket = socket,
                output = output,
                subscribeEvents = subscribeEvents,
                subscribeTelemetry = subscribeTelemetry,
                initialFrames = initialFrames,
            ) != null
        }
    }

    private fun handleMcpPost(request: McpHttpServer.HttpRequest, client: AuthorizedClient): McpHttpServer.HttpAction {
        val rawBody = request.bodyUtf8().trim()
        val msg = runCatching { JSONObject(rawBody) }.getOrNull()
            ?: return McpHttpServer.HttpAction.Response.json(
                400,
                rpcError(JSONObject.NULL, -32700, "Parse error: invalid JSON").toString(),
                corsHeaders(),
            )

        val id: Any = if (msg.has("id")) msg.get("id") else JSONObject.NULL
        val hasId = msg.has("id") && !msg.isNull("id")
        val method = msg.optString("method", "")
        val params = msg.optJSONObject("params") ?: JSONObject()

        val incomingSid = request.header(OpenMcpProtocol.HEADER_SESSION_ID)?.trim()?.ifEmpty { null }
        val activeSession = incomingSid?.let { sessions[it]?.takeIf { s -> s.clientId == client.clientId } }
        if (activeSession != null) {
            activeSession.lastActiveAtMs = clock()
        }

        if (method.isEmpty()) {
            return McpHttpServer.HttpAction.Response.json(
                400,
                rpcError(id, -32600, "Invalid Request: missing method").toString(),
                corsHeaders(),
            )
        }

        // JSON-RPC notifications (no id) get 202 Accepted per MCP Streamable HTTP spec.
        if (!hasId) {
            return McpHttpServer.HttpAction.Response.empty(202, corsHeaders())
        }

        val responseHeaders = LinkedHashMap<String, String>(corsHeaders())
        if (activeSession != null) {
            responseHeaders[OpenMcpProtocol.HEADER_SESSION_ID] = activeSession.sessionId
        }

        val responseObj: JSONObject = when (method) {
            "initialize" -> {
                val session = createOrReuseSession(client)
                responseHeaders[OpenMcpProtocol.HEADER_SESSION_ID] = session.sessionId
                val requestedVersion = params.optString("protocolVersion", OpenMcpProtocol.PROTOCOL_VERSION)
                val negotiated = if (requestedVersion in OpenMcpProtocol.SUPPORTED_PROTOCOL_VERSIONS) {
                    requestedVersion
                } else {
                    OpenMcpProtocol.PROTOCOL_VERSION
                }
                val result = JSONObject()
                    .put("protocolVersion", negotiated)
                    .put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject().put("listChanged", true))
                            .put("resources", JSONObject().put("subscribe", true).put("listChanged", false)),
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "openhoyi")
                            .put("title", "OpenHOYI (${delegate.getDeviceName()})")
                            .put("version", delegate.getServerVersionName()),
                    )
                    .put("instructions", OpenMcpProtocol.SERVER_INSTRUCTIONS)
                rpcResult(id, result)
            }

            "ping" -> rpcResult(id, JSONObject())

            "tools/list" -> {
                val visible = delegate.listAllTools()
                    .filter { it.requiredScope in client.scopes }
                    .map { it.toDescriptorJson() }
                rpcResult(id, JSONObject().put("tools", JSONArray(visible)))
            }

            "tools/call" -> handleToolCall(id, params, client)

            "resources/list" -> {
                val list = JSONArray()
                    .put(
                        JSONObject()
                            .put("uri", OpenMcpProtocol.RESOURCE_EVENTS)
                            .put("name", "OpenHOYI Business Events")
                            .put(
                                "description",
                                "Sequenced stream of completed shots (shot.completed), brew note updates (shot.updated), " +
                                    "reverted shots (shot.reverted), proposal resolutions (proposal.resolved), " +
                                    "denoised device connectivity changes (device.online, device.offline), " +
                                    "and machine alarm transitions (alarm.raised, alarm.cleared). Supports SSE Last-Event-ID replay.",
                            )
                            .put("mimeType", "application/json"),
                    )
                    .put(
                        JSONObject()
                            .put("uri", OpenMcpProtocol.RESOURCE_TELEMETRY_LIVE)
                            .put("name", "OpenHOYI Live Telemetry")
                            .put(
                                "description",
                                "Throttled ~1 Hz live machine & scale telemetry stream with denoised connection/sleep status " +
                                    "(coffeeStatus/coffeeState, scaleStatus/scaleState, sleepState, asleep, telemetryFresh, telemetryAgeMs), " +
                                    "pressure, flow, water, compensated temperature, weight, brewing state, and structured machine alarms " +
                                    "(alarmBits, alarmHex, alarmFresh, alarmAgeMs, alarmBlocking, alarms, activeBlockingAlarms).",
                            )
                            .put("mimeType", "application/json"),
                    )
                rpcResult(id, JSONObject().put("resources", list))
            }

            "resources/read" -> {
                val uri = params.optString("uri", "")
                when (uri) {
                    OpenMcpProtocol.RESOURCE_EVENTS -> {
                        val payload = JSONObject()
                            .put("latestSeq", eventLog.latestSeq())
                            .put("events", JSONArray(eventLog.latest(30).map { it.toJson() }))
                        rpcResult(
                            id,
                            JSONObject().put(
                                "contents",
                                JSONArray().put(
                                    JSONObject()
                                        .put("uri", uri)
                                        .put("mimeType", "application/json")
                                        .put("text", payload.toString()),
                                ),
                            ),
                        )
                    }
                    OpenMcpProtocol.RESOURCE_TELEMETRY_LIVE -> {
                        val payload = delegate.readLiveTelemetryJson()
                        rpcResult(
                            id,
                            JSONObject().put(
                                "contents",
                                JSONArray().put(
                                    JSONObject()
                                        .put("uri", uri)
                                        .put("mimeType", "application/json")
                                        .put("text", payload.toString()),
                                ),
                            ),
                        )
                    }
                    else -> rpcError(id, -32602, "Unknown resource URI: $uri")
                }
            }

            "resources/subscribe" -> {
                val uri = params.optString("uri", "")
                val sess = activeSession ?: createOrReuseSession(client).also {
                    responseHeaders[OpenMcpProtocol.HEADER_SESSION_ID] = it.sessionId
                }
                when (uri) {
                    OpenMcpProtocol.RESOURCE_EVENTS -> {
                        sess.subscribeEvents = true
                        sseHub.updateSessionSubscriptions(sess.sessionId, sess.subscribeEvents, sess.subscribeTelemetry)
                        rpcResult(id, JSONObject().put("subscribed", uri))
                    }
                    OpenMcpProtocol.RESOURCE_TELEMETRY_LIVE -> {
                        sess.subscribeTelemetry = true
                        sseHub.updateSessionSubscriptions(sess.sessionId, sess.subscribeEvents, sess.subscribeTelemetry)
                        rpcResult(id, JSONObject().put("subscribed", uri))
                    }
                    else -> rpcError(id, -32602, "Unknown resource URI: $uri")
                }
            }

            "resources/unsubscribe" -> {
                val uri = params.optString("uri", "")
                if (activeSession != null) {
                    when (uri) {
                        OpenMcpProtocol.RESOURCE_EVENTS -> activeSession.subscribeEvents = false
                        OpenMcpProtocol.RESOURCE_TELEMETRY_LIVE -> activeSession.subscribeTelemetry = false
                    }
                    sseHub.updateSessionSubscriptions(
                        activeSession.sessionId,
                        activeSession.subscribeEvents,
                        activeSession.subscribeTelemetry,
                    )
                }
                rpcResult(id, JSONObject().put("unsubscribed", uri))
            }

            else -> rpcError(id, -32601, "Method not found: $method")
        }

        return McpHttpServer.HttpAction.Response.json(200, responseObj.toString(), responseHeaders)
    }

    private fun handleToolCall(id: Any, params: JSONObject, client: AuthorizedClient): JSONObject {
        val toolName = params.optString("name", "").trim()
        if (toolName.isEmpty()) {
            return rpcError(id, -32602, "Missing tool name")
        }
        val tool = delegate.listAllTools().firstOrNull { it.name == toolName }
            ?: return rpcError(id, -32602, "Unknown tool: $toolName. Call tools/list to inspect available tools.")
        if (tool.requiredScope !in client.scopes) {
            return rpcError(
                id,
                -32003,
                "Forbidden: tool '$toolName' requires scope '${tool.requiredScope.wire}', which is not granted to this client.",
            )
        }
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val ctx = McpCallContext(client.clientId, client.clientName, client.scopes)
        val result = try {
            tool.execute(args, ctx)
        } catch (e: IllegalArgumentException) {
            McpToolResult(
                JSONObject().put("status", "invalid_arguments").put("message", e.message ?: "Invalid arguments").toString(),
                isError = true,
            )
        } catch (e: Exception) {
            McpToolResult(
                JSONObject().put("status", "error").put("message", e.message ?: e.javaClass.simpleName).toString(),
                isError = true,
            )
        }
        return rpcResult(
            id,
            JSONObject()
                .put(
                    "content",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", result.contentText),
                    ),
                )
                .put("isError", result.isError),
        )
    }

    private fun createOrReuseSession(client: AuthorizedClient): McpSession {
        val now = clock()
        pruneIdleSessions(now)
        while (sessions.size >= OpenMcpProtocol.MAX_SESSIONS) {
            val oldest = sessions.values.minByOrNull { it.lastActiveAtMs } ?: break
            sessions.remove(oldest.sessionId)
            sseHub.closeSession(oldest.sessionId)
        }
        val sid = UUID.randomUUID().toString()
        val session = McpSession(
            sessionId = sid,
            clientId = client.clientId,
            clientName = client.clientName,
            createdAtMs = now,
            lastActiveAtMs = now,
        )
        sessions[sid] = session
        return session
    }

    private fun pruneIdleSessions(now: Long) {
        for ((sid, sess) in sessions.entries.toList()) {
            if (now - sess.lastActiveAtMs > OpenMcpProtocol.SESSION_IDLE_TTL_MS) {
                sessions.remove(sid)
                sseHub.closeSession(sid)
            }
        }
    }

    private fun rpcResult(id: Any, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("result", result)

    private fun rpcError(id: Any, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("error", JSONObject().put("code", code).put("message", message))

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, DELETE, OPTIONS",
        "Access-Control-Allow-Headers" to "Content-Type, Authorization, Mcp-Session-Id, Last-Event-ID, Accept",
        "Access-Control-Expose-Headers" to "Mcp-Session-Id",
    )

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (query.isEmpty()) return map
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val k = if (eq >= 0) part.substring(0, eq) else part
            val v = if (eq >= 0) part.substring(eq + 1) else ""
            map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
        }
        return map
    }

    companion object {
        /** Builds a standard MCP Streamable HTTP JSON snippet ready for Muse / Claude / Cursor. */
        fun buildStandardMcpConfigJson(
            host: String,
            port: Int,
            bearerToken: String,
            serverKey: String = "openhoyi",
        ): String {
            val url = "http://$host:$port${OpenMcpProtocol.PATH_MCP}"
            val serverObj = JSONObject()
                .put("type", "http")
                .put("url", url)
                .put("headers", JSONObject().put("Authorization", "Bearer $bearerToken"))
            return JSONObject()
                .put("mcpServers", JSONObject().put(serverKey, serverObj))
                .toString(2)
        }
    }
}
