package io.openhoyi.mcp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OpenMcpServerLoopbackTest {

    private class FakeDelegate : OpenMcpServerHost.Delegate {
        val clientsByTokenHash = ConcurrentHashMap<String, OpenMcpServerHost.AuthorizedClient>()
        val tools = mutableListOf<McpToolDefinition>()

        fun addClient(clientId: String, name: String, token: String, scopes: Set<OpenMcpScope>) {
            clientsByTokenHash[OpenMcpProtocol.sha256Hex(token)] = OpenMcpServerHost.AuthorizedClient(clientId, name, scopes)
        }

        override fun getServerId() = "srv-test-001"
        override fun getServerAppId() = "io.openhoyi.mobile.mock"
        override fun getServerBuildType() = "mock"
        override fun getServerVersionName() = "0.1.0-test"
        override fun getDeviceName() = "Test Tablet"
        override fun authenticateBearerToken(rawToken: String): OpenMcpServerHost.AuthorizedClient? =
            clientsByTokenHash[OpenMcpProtocol.sha256Hex(rawToken)]

        override fun savePairedClient(
            clientId: String,
            clientName: String,
            clientAppId: String,
            rawToken: String,
            grantedScopes: Set<OpenMcpScope>,
            pairedAtMs: Long,
        ) {
            addClient(clientId, clientName, rawToken, grantedScopes)
        }

        override fun listAllTools(): List<McpToolDefinition> = tools
        override fun readLiveTelemetryJson(): JSONObject = JSONObject().put("status", "available").put("pressureBar", 9.0)
    }

    @Test
    fun pairingQrCodecRoundTripAndValidation() {
        val payload = OpenMcpPairingQrCodec.Payload(
            host = "192.168.31.201",
            port = 19734,
            pin = "482916",
            serverId = "ohmcp-srv-123456",
            serverAppId = "io.openhoyi.mobile.mock",
            serverBuildType = "mock",
            deviceName = "Xiaomi Pad 5 Pro",
        )
        val uri = OpenMcpPairingQrCodec.encode(payload)
        assertTrue(uri.startsWith("openhoyi://mcp-pair?"))
        val decoded = OpenMcpPairingQrCodec.decode(uri)
        assertNotNull(decoded)
        assertEquals(payload, decoded)
        assertNull(OpenMcpPairingQrCodec.decode("openhoyi://sync-pair?v=1&host=1.2.3.4&port=19731&sid=abc"))
    }

    @Test
    fun pinPairingFlowLockoutAndOneTimeTokenDelivery() {
        val delegate = FakeDelegate()
        val host = OpenMcpServerHost(delegate, OpenEventLog())
        val port = host.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val hello = httpGet("http://127.0.0.1:$port${OpenMcpProtocol.PATH_PAIR_HELLO}")
            assertEquals(200, hello.first)
            assertEquals("/v1/mcp", JSONObject(hello.second).getString("mcpPath"))

            val pinInfo = host.ensureActivePin()

            // Wrong PIN 5 times -> 6th gets 429 rate limited
            for (i in 1..5) {
                val bad = httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_PAIR_REQUEST}",
                    JSONObject().put("pin", "000000").put("clientDeviceName", "Attacker").toString(),
                )
                assertEquals(401, bad.first)
            }
            val locked = httpPost(
                "http://127.0.0.1:$port${OpenMcpProtocol.PATH_PAIR_REQUEST}",
                JSONObject().put("pin", pinInfo.pin).put("clientDeviceName", "Attacker").toString(),
            )
            assertEquals(429, locked.first)
        } finally {
            host.stop()
        }

        // Fresh host for happy-path pairing
        val delegate2 = FakeDelegate()
        val host2 = OpenMcpServerHost(delegate2, OpenEventLog())
        val port2 = host2.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val pinInfo = host2.ensureActivePin()
            val req = httpPost(
                "http://127.0.0.1:$port2${OpenMcpProtocol.PATH_PAIR_REQUEST}",
                JSONObject()
                    .put("pin", pinInfo.pin)
                    .put("clientId", "muse-laptop")
                    .put("clientDeviceName", "Muse MacBook")
                    .put("requestedScopes", JSONArray(listOf("read", "propose")))
                    .toString(),
            )
            assertEquals(200, req.first)
            val pairSessionId = JSONObject(req.second).getString("pairSessionId")
            assertEquals(1, host2.getPendingPairRequests().size)

            // Before approval -> PENDING_APPROVAL
            val poll1 = httpGet("http://127.0.0.1:$port2${OpenMcpProtocol.PATH_PAIR_POLL}?pairSessionId=$pairSessionId")
            assertEquals(OpenMcpProtocol.PAIR_STATUS_PENDING, JSONObject(poll1.second).getString("status"))

            // Approve with READ + PROPOSE
            assertTrue(host2.approvePairRequest(pairSessionId, setOf(OpenMcpScope.READ, OpenMcpScope.PROPOSE)))

            // First poll delivers bearerToken once
            val poll2 = httpGet("http://127.0.0.1:$port2${OpenMcpProtocol.PATH_PAIR_POLL}?pairSessionId=$pairSessionId")
            val poll2Json = JSONObject(poll2.second)
            assertEquals(OpenMcpProtocol.PAIR_STATUS_APPROVED, poll2Json.getString("status"))
            val token = poll2Json.getString("bearerToken")
            assertTrue(token.startsWith("ohmcp_"))

            // Second poll must NOT re-deliver bearerToken
            val poll3 = httpGet("http://127.0.0.1:$port2${OpenMcpProtocol.PATH_PAIR_POLL}?pairSessionId=$pairSessionId")
            assertFalse(JSONObject(poll3.second).has("bearerToken"))

            // Token works immediately on POST /v1/mcp initialize
            val init = httpPost(
                "http://127.0.0.1:$port2${OpenMcpProtocol.PATH_MCP}",
                JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize").put("params", JSONObject()).toString(),
                headers = mapOf("Authorization" to "Bearer $token"),
            )
            assertEquals(200, init.first)
            assertTrue(JSONObject(init.second).getJSONObject("result").getString("instructions").contains("OpenHOYI"))
        } finally {
            host2.stop()
        }
    }

    @Test
    fun multiClientScopeFilteringAndSseReplayAndLiveTelemetry() {
        val delegate = FakeDelegate()
        delegate.tools += McpToolDefinition(
            name = "get_status",
            title = "Get Status",
            description = "Read status",
            requiredScope = OpenMcpScope.READ,
            inputSchema = McpSchemaBuilder.obj(),
            annotations = McpToolAnnotations(readOnlyHint = true),
        ) { _, _ -> McpToolResult("""{"ok":true}""") }
        delegate.tools += McpToolDefinition(
            name = "update_notes",
            title = "Update Notes",
            description = "Write notes",
            requiredScope = OpenMcpScope.WRITE_NOTES,
            inputSchema = McpSchemaBuilder.obj(),
            annotations = McpToolAnnotations(readOnlyHint = false),
        ) { _, ctx -> McpToolResult("""{"updatedBy":"${ctx.clientName}"}""") }

        delegate.addClient("c-read", "Reader", "tok_read_123", setOf(OpenMcpScope.READ))
        delegate.addClient("c-write", "Muse", "tok_write_456", setOf(OpenMcpScope.READ, OpenMcpScope.WRITE_NOTES))

        val host = OpenMcpServerHost(delegate, OpenEventLog())
        val port = host.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            // Unauthorized fails 401
            val unauth = httpPost(
                "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""",
            )
            assertEquals(401, unauth.first)

            // Client 1 (READ only) only sees get_status and is rejected on update_notes
            val listRead = httpPost(
                "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                headers = mapOf("Authorization" to "Bearer tok_read_123"),
            )
            assertEquals(200, listRead.first)
            val readTools = JSONObject(listRead.second).getJSONObject("result").getJSONArray("tools")
            assertEquals(1, readTools.length())
            assertEquals("get_status", readTools.getJSONObject(0).getString("name"))

            val forbiddenCall = httpPost(
                "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"update_notes","arguments":{}}}""",
                headers = mapOf("Authorization" to "Bearer tok_read_123"),
            )
            assertEquals(-32003, JSONObject(forbiddenCall.second).getJSONObject("error").getInt("code"))

            // Client 2 (READ + WRITE_NOTES) sees both tools and succeeds calling update_notes
            val listWrite = httpPost(
                "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                """{"jsonrpc":"2.0","id":4,"method":"tools/list"}""",
                headers = mapOf("Authorization" to "Bearer tok_write_456"),
            )
            assertEquals(2, JSONObject(listWrite.second).getJSONObject("result").getJSONArray("tools").length())

            val okWrite = httpPost(
                "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"update_notes","arguments":{}}}""",
                headers = mapOf("Authorization" to "Bearer tok_write_456"),
            )
            val text = JSONObject(okWrite.second).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
            assertTrue(text.contains("Muse"))

            // Emit 2 events before SSE connects, then connect with Last-Event-ID: 1 -> must replay event #2 + receive live event #3 + live telemetry!
            val ev1 = host.emitBusinessEvent(OpenMcpProtocol.EVENT_SHOT_COMPLETED, shotId = "shot-1")
            val ev2 = host.emitBusinessEvent(OpenMcpProtocol.EVENT_SHOT_UPDATED, shotId = "shot-1")
            assertEquals(1L, ev1.seq)
            assertEquals(2L, ev2.seq)

            val received = mutableListOf<String>()
            val gotAll = CountDownLatch(3) // replay ev2 + live ev3 + telemetry
            val sseConn = URL("http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}?telemetry=1").openConnection() as HttpURLConnection
            sseConn.requestMethod = "GET"
            sseConn.setRequestProperty("Authorization", "Bearer tok_write_456")
            sseConn.setRequestProperty("Accept", "text/event-stream")
            sseConn.setRequestProperty("Last-Event-ID", "1")
            sseConn.connectTimeout = 3000
            sseConn.readTimeout = 5000

            val readerThread = Thread {
                BufferedReader(InputStreamReader(sseConn.inputStream, Charsets.UTF_8)).use { br ->
                    while (gotAll.count > 0) {
                        val line = br.readLine() ?: break
                        if (line.startsWith("data: ")) {
                            synchronized(received) { received += line.removePrefix("data: ") }
                            gotAll.countDown()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            // Wait briefly for SSE to attach, then broadcast live event #3 and telemetry
            val deadline = System.currentTimeMillis() + 2000L
            while (host.activeSseCount() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals(1, host.activeSseCount())
            assertTrue(host.hasTelemetrySubscribers())
            host.emitBusinessEvent(OpenMcpProtocol.EVENT_SHOT_COMPLETED, shotId = "shot-2")
            host.broadcastLiveTelemetry(JSONObject().put("pressureBar", 8.8).put("brewing", true))

            assertTrue("Expected replay + live event + live telemetry over SSE", gotAll.await(4, TimeUnit.SECONDS))
            sseConn.disconnect()
            readerThread.join(1000)

            synchronized(received) {
                assertTrue(received.any { it.contains("shot.updated") && it.contains("shot-1") })
                assertTrue(received.any { it.contains("shot.completed") && it.contains("shot-2") })
                assertTrue(received.any { it.contains("openhoyi://telemetry/live") && it.contains("8.8") })
            }
        } finally {
            host.stop()
        }
    }

    @Test
    fun controlScopesAreDefaultOffAndStrictlyIsolated() {
        assertEquals(setOf(OpenMcpScope.READ), OpenMcpScope.DEFAULT_SCOPES)
        assertFalse(OpenMcpScope.CONTROL_DEVICE in OpenMcpScope.DEFAULT_SCOPES)
        assertFalse(OpenMcpScope.CONTROL_POWER in OpenMcpScope.DEFAULT_SCOPES)
        assertEquals(OpenMcpScope.CONTROL_DEVICE, OpenMcpScope.fromWire("control:device"))
        assertEquals(OpenMcpScope.CONTROL_POWER, OpenMcpScope.fromWire("control:power"))

        val legacyParsed = OpenMcpScope.parseList(listOf("read", "propose", "write:notes", "write:beans", "write:curves"))
        assertFalse(OpenMcpScope.CONTROL_DEVICE in legacyParsed)
        assertFalse(OpenMcpScope.CONTROL_POWER in legacyParsed)
        assertEquals(setOf(OpenMcpScope.READ), OpenMcpScope.parseList(emptyList()))

        val delegate = FakeDelegate()
        delegate.tools += McpToolDefinition(
            name = "disconnect_device",
            title = "Disconnect Device",
            description = "Disconnect Bluetooth link",
            requiredScope = OpenMcpScope.CONTROL_DEVICE,
            inputSchema = McpSchemaBuilder.obj(required = listOf("device")) {
                put("device", McpSchemaBuilder.string("device", enum = listOf("coffee", "scale")))
            },
            annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true),
        ) { args, _ -> McpToolResult(JSONObject().put("status", "disconnected").put("device", args.getString("device")).toString()) }
        delegate.tools += McpToolDefinition(
            name = "sleep_coffee_machine",
            title = "Sleep Coffee Machine",
            description = "Send idle sleep command",
            requiredScope = OpenMcpScope.CONTROL_POWER,
            inputSchema = McpSchemaBuilder.obj(),
            annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true),
        ) { _, _ -> McpToolResult(JSONObject().put("status", "sleep_requested").toString()) }

        delegate.addClient(
            "c-legacy",
            "LegacyClient",
            "tok_legacy",
            setOf(OpenMcpScope.READ, OpenMcpScope.PROPOSE, OpenMcpScope.WRITE_NOTES, OpenMcpScope.WRITE_BEANS, OpenMcpScope.WRITE_CURVES),
        )
        delegate.addClient("c-dev", "DeviceOnly", "tok_dev", setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_DEVICE))
        delegate.addClient("c-pwr", "PowerOnly", "tok_pwr", setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_POWER))

        val host = OpenMcpServerHost(delegate, OpenEventLog())
        val port = host.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            // /v1/mcp-pair/hello advertises both new scopes
            val hello = JSONObject(httpGet("http://127.0.0.1:$port${OpenMcpProtocol.PATH_PAIR_HELLO}").second)
            val avail = (0 until hello.getJSONArray("availableScopes").length())
                .map { hello.getJSONArray("availableScopes").getString(it) }
                .toSet()
            assertTrue("control:device" in avail)
            assertTrue("control:power" in avail)

            // Default approval grants READ only even if client requested control scopes
            val pin = host.ensureActivePin().pin
            val reqResp = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_PAIR_REQUEST}",
                    JSONObject()
                        .put("pin", pin)
                        .put("clientId", "req-ctrl")
                        .put("clientDeviceName", "Agent")
                        .put("requestedScopes", JSONArray(listOf("read", "control:device", "control:power")))
                        .toString(),
                ).second,
            )
            val sid = reqResp.getString("pairSessionId")
            assertTrue(host.approvePairRequest(sid))
            val poll = JSONObject(httpGet("http://127.0.0.1:$port${OpenMcpProtocol.PATH_PAIR_POLL}?pairSessionId=$sid").second)
            val grantedArr = poll.getJSONArray("grantedScopes")
            assertEquals(1, grantedArr.length())
            assertEquals("read", grantedArr.getString(0))

            // Legacy client with all old write scopes sees neither control tool and gets -32003 on both
            val legacyList = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":10,"method":"tools/list"}""",
                    headers = mapOf("Authorization" to "Bearer tok_legacy"),
                ).second,
            ).getJSONObject("result").getJSONArray("tools")
            assertEquals(0, legacyList.length())

            val legacyDisc = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"disconnect_device","arguments":{"device":"scale"}}}""",
                    headers = mapOf("Authorization" to "Bearer tok_legacy"),
                ).second,
            )
            assertEquals(-32003, legacyDisc.getJSONObject("error").getInt("code"))
            assertTrue(legacyDisc.getJSONObject("error").getString("message").contains("control:device"))

            val legacySleep = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"sleep_coffee_machine","arguments":{}}}""",
                    headers = mapOf("Authorization" to "Bearer tok_legacy"),
                ).second,
            )
            assertEquals(-32003, legacySleep.getJSONObject("error").getInt("code"))
            assertTrue(legacySleep.getJSONObject("error").getString("message").contains("control:power"))

            // control:device client sees only disconnect_device and is rejected on sleep_coffee_machine
            val devList = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":13,"method":"tools/list"}""",
                    headers = mapOf("Authorization" to "Bearer tok_dev"),
                ).second,
            ).getJSONObject("result").getJSONArray("tools")
            assertEquals(1, devList.length())
            assertEquals("disconnect_device", devList.getJSONObject(0).getString("name"))

            val devSleep = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"sleep_coffee_machine","arguments":{}}}""",
                    headers = mapOf("Authorization" to "Bearer tok_dev"),
                ).second,
            )
            assertEquals(-32003, devSleep.getJSONObject("error").getInt("code"))

            // control:power client sees only sleep_coffee_machine and is rejected on disconnect_device
            val pwrList = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":15,"method":"tools/list"}""",
                    headers = mapOf("Authorization" to "Bearer tok_pwr"),
                ).second,
            ).getJSONObject("result").getJSONArray("tools")
            assertEquals(1, pwrList.length())
            assertEquals("sleep_coffee_machine", pwrList.getJSONObject(0).getString("name"))

            val pwrDisc = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":16,"method":"tools/call","params":{"name":"disconnect_device","arguments":{"device":"coffee"}}}""",
                    headers = mapOf("Authorization" to "Bearer tok_pwr"),
                ).second,
            )
            assertEquals(-32003, pwrDisc.getJSONObject("error").getInt("code"))
        } finally {
            host.stop()
        }
    }

    @Test
    fun resourcesAdvertiseAndDeliverDeviceConnectivityAndAlarmBusinessEvents() {
        val delegate = FakeDelegate()
        delegate.addClient("c-read", "Reader", "tok_read_ev", setOf(OpenMcpScope.READ))
        val host = OpenMcpServerHost(delegate, OpenEventLog())
        val port = host.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val resList = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":20,"method":"resources/list"}""",
                    headers = mapOf("Authorization" to "Bearer tok_read_ev"),
                ).second,
            ).getJSONObject("result").getJSONArray("resources")
            val byUri = (0 until resList.length())
                .map { resList.getJSONObject(it) }
                .associateBy { it.getString("uri") }
            val eventsDesc = byUri.getValue(OpenMcpProtocol.RESOURCE_EVENTS).getString("description")
            assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_DEVICE_ONLINE))
            assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_DEVICE_OFFLINE))
            assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_ALARM_RAISED))
            assertTrue(eventsDesc.contains(OpenMcpProtocol.EVENT_ALARM_CLEARED))

            val telDesc = byUri.getValue(OpenMcpProtocol.RESOURCE_TELEMETRY_LIVE).getString("description")
            assertTrue(telDesc.contains("alarmFresh"))
            assertTrue(telDesc.contains("activeBlockingAlarms"))

            host.emitBusinessEvent(
                type = OpenMcpProtocol.EVENT_DEVICE_ONLINE,
                summary = JSONObject().put("device", "coffee").put("status", "ready"),
                occurredAtMs = 1_700_000_001_000L,
            )
            host.emitBusinessEvent(
                type = OpenMcpProtocol.EVENT_ALARM_RAISED,
                summary = JSONObject().put("device", "coffee").put("code", "C11").put("blocking", true),
                occurredAtMs = 1_700_000_002_000L,
            )

            val readEvents = JSONObject(
                httpPost(
                    "http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}",
                    """{"jsonrpc":"2.0","id":21,"method":"resources/read","params":{"uri":"${OpenMcpProtocol.RESOURCE_EVENTS}"}}""",
                    headers = mapOf("Authorization" to "Bearer tok_read_ev"),
                ).second,
            ).getJSONObject("result").getJSONArray("contents").getJSONObject(0).getString("text")
            val parsed = JSONObject(readEvents)
            val events = parsed.getJSONArray("events")
            assertEquals(2, events.length())
            assertEquals(OpenMcpProtocol.EVENT_DEVICE_ONLINE, events.getJSONObject(0).getString("type"))
            assertEquals(1_700_000_001_000L, events.getJSONObject(0).getLong("occurredAtMs"))
            assertEquals(OpenMcpProtocol.EVENT_ALARM_RAISED, events.getJSONObject(1).getString("type"))
            assertEquals("C11", events.getJSONObject(1).getJSONObject("summary").getString("code"))
        } finally {
            host.stop()
        }
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        headers.forEach(conn::setRequestProperty)
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to body
    }

    private fun httpPost(url: String, body: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        headers.forEach(conn::setRequestProperty)
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to resp
    }
}
