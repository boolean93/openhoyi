package io.openhoyi.mobile

import io.openhoyi.bean.BeanInventory
import io.openhoyi.bean.InventoryStorage
import io.openhoyi.mcp.McpCallContext
import io.openhoyi.mcp.McpToolDefinition
import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.mcp.OpenMcpScope
import io.openhoyi.mcp.OpenMcpServerHost
import io.openhoyi.protocol.ByteFrame
import io.openhoyi.protocol.ExtractionTelemetry
import io.openhoyi.protocol.IdleTelemetry
import io.openhoyi.session.AutoConnectTiming
import io.openhoyi.session.DeviceState
import io.openhoyi.session.ExtractionState
import io.openhoyi.session.SettingsWriteTracker
import io.openhoyi.session.SleepNowTracker
import io.openhoyi.session.StandaloneTare
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

class OpenMcpDeviceControlTest {

    private class MemoryStringStorage(var value: String? = null) :
        OpenMcpClientStore.Storage,
        OpenMcpProposalInbox.Storage,
        OpenMcpAuditLog.Storage,
        BrewJournal.Storage,
        BeanMetadataStore.Storage,
        BeanPreparation.Storage,
        CustomCurveStore.Storage,
        CurveSequenceStore.Storage {
        override fun read(): String? = value
        override fun write(value: String) {
            this.value = value
        }
    }

    private class MemoryBytesStorage : InventoryStorage {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) {
            this.bytes = bytes
        }
    }

    private fun idleTelemetry(
        sleepStateRaw: Int = 0,
        alarmBits: Int = 0,
    ): IdleTelemetry = IdleTelemetry(
        brewTemperatureHundredthsC = 9300,
        steamTemperatureHundredthsC = 12000,
        brewPressureTenthsBar = 0,
        steamPressureTenthsBar = 8,
        sleepStateRaw = sleepStateRaw,
        alarmBits = alarmBits,
        cupCount = 42,
        extraSensorRaw = 0,
        raw = ByteFrame(byteArrayOf()),
    )

    private fun extractionTelemetry(): ExtractionTelemetry = ExtractionTelemetry(
        slotOrPhase = 1,
        elapsedSeconds = 12,
        pressureTenthsBar = 90,
        totalWaterTenthsMl = 280,
        brewTemperatureHundredthsC = 9300,
        flowTenthsMlPerSecond = 22,
        statusBits = 0x40,
        manualStageRaw = 0,
        raw = ByteFrame(byteArrayOf()),
    )

    private class Harness(initialSnapshot: OpenMcpDeviceSnapshot) {
        var snap: OpenMcpDeviceSnapshot = initialSnapshot
        var coffeeDisconnectCalls = 0
        var scaleDisconnectCalls = 0
        var sleepCalls = 0
        var sleepErrorToReturn: String? = null
        var postSleepState: SleepNowTracker.State = SleepNowTracker.State.WRITING
        var labelDisconnectResult: McpLabelDisconnectResult = McpLabelDisconnectResult.Disconnected
        var labelDisconnectCalls = 0

        val eventLog = OpenEventLog()
        val inbox = OpenMcpProposalInbox(MemoryStringStorage())
        val audit = OpenMcpAuditLog(MemoryStringStorage())

        val controller = GatedOpenMcpDeviceController(
            snapshotProvider = { snap },
            disconnectCoffeeAction = {
                coffeeDisconnectCalls++
                snap = snap.copy(coffeeState = DeviceState.DISCONNECTED, coffeeAutoReconnectPaused = true)
                true
            },
            disconnectScaleAction = {
                scaleDisconnectCalls++
                snap = snap.copy(scaleState = DeviceState.DISCONNECTED, scaleAutoReconnectPaused = true)
                true
            },
            sleepCoffeeAction = {
                sleepCalls++
                sleepErrorToReturn
            },
            disconnectLabelPrinterAction = {
                labelDisconnectCalls++
                labelDisconnectResult
            },
            postSleepStateProvider = { postSleepState },
        )

        val registry = OpenHoyiToolRegistry(
            readOnlyDataProvider = {
                object : AiReadOnlyData {
                    override fun currentStatus() = """{"status":"available"}"""
                    override fun curves(query: String, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                    override fun history(curveId: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                    override fun samples(shotId: String, offset: Int, limit: Int) = """{"status":"available"}"""
                    override fun beans(query: String, includeEmpty: Boolean, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                    override fun beanDetail(batchId: String) = """{"status":"available"}"""
                    override fun sequences(query: String, mode: String?, offset: Int, limit: Int) = """{"status":"available","items":[]}"""
                    override fun sequenceDocument(id: String) = """{"status":"available"}"""
                    override fun machineContext() = """{"status":"available"}"""
                }
            },
            journalProvider = { BrewJournal(MemoryStringStorage()) },
            inventoryProvider = { BeanInventory(MemoryBytesStorage()) },
            beanMetadataProvider = { BeanMetadataStore(MemoryStringStorage()) },
            beanPreparationProvider = { BeanPreparation(MemoryStringStorage()) },
            customCurvesProvider = { CustomCurveStore(MemoryStringStorage()) },
            curveSequencesProvider = { CurveSequenceStore(MemoryStringStorage()) },
            factoryCurveFinder = { null },
            presetSequenceFinder = { null },
            shotReviewReader = { null },
            eventLog = eventLog,
            proposalInbox = inbox,
            auditLog = audit,
            onBusinessEvent = { type, shotId, proposalId, summary ->
                eventLog.append(type, shotId, proposalId, summary)
            },
            deviceController = controller,
        )

        fun call(
            toolName: String,
            args: JSONObject = JSONObject(),
            scopes: Set<OpenMcpScope> = setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_DEVICE, OpenMcpScope.CONTROL_POWER),
        ) = registry.allTools().first { it.name == toolName }.execute(
            args,
            McpCallContext("client-1", "TestAgent", scopes),
        )
    }

    private fun readyIdleSnapshot(
        alarmBits: Int = 0,
        sleepStateRaw: Int = 0,
        nowMs: Long = 10_000L,
        telemetryAtMs: Long = 9_500L,
    ): OpenMcpDeviceSnapshot = OpenMcpDeviceSnapshot(
        serviceAvailable = true,
        coffeeState = DeviceState.READY,
        scaleState = DeviceState.READY,
        coffeeTelemetry = idleTelemetry(sleepStateRaw = sleepStateRaw, alarmBits = alarmBits),
        coffeeTelemetryAtMs = telemetryAtMs,
        nowMonotonicMs = nowMs,
        shotState = ExtractionState.IDLE,
        sleepSupported = true,
    )

    @Test
    fun legacyClientStoreDeserializationNeverGrantsNewControlScopes() {
        val rawToken = "ohmcp_legacy_token_123456"
        val legacyJson = JSONObject()
            .put("schema", 1)
            .put("serverId", "ohmcp-srv-legacy")
            .put(
                "clients",
                JSONArray().put(
                    JSONObject()
                        .put("clientId", "legacy-1")
                        .put("clientName", "Legacy Muse")
                        .put("clientAppId", "muse")
                        .put("source", OpenMcpClientStore.SOURCE_PAIRED)
                        .put("tokenHash", OpenMcpProtocol.sha256Hex(rawToken))
                        .put("tokenPreview", OpenMcpProtocol.tokenPrefix(rawToken))
                        .put("scopes", JSONArray(listOf("read", "propose", "write:notes", "write:beans", "write:curves")))
                        .put("createdAtMs", 1_700_000_000_000L)
                        .put("lastUsedAtMs", 1_700_000_010_000L),
                ),
            )
            .toString()

        val storage = MemoryStringStorage(legacyJson)
        val store = OpenMcpClientStore(storage)
        val rec = store.authenticate(rawToken)
        assertNotNull(rec)
        assertFalse(OpenMcpScope.CONTROL_DEVICE in rec!!.scopes)
        assertFalse(OpenMcpScope.CONTROL_POWER in rec.scopes)
        assertTrue(OpenMcpScope.WRITE_BEANS in rec.scopes)

        // Explicitly granting new control scopes persists and reloads properly
        val (newRec, newToken) = store.createManualClient(
            "ControlledAgent",
            setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_DEVICE, OpenMcpScope.CONTROL_POWER),
        )
        val reloaded = OpenMcpClientStore(storage)
        val authNew = reloaded.authenticate(newToken)
        assertNotNull(authNew)
        assertEquals(newRec.clientId, authNew!!.clientId)
        assertTrue(OpenMcpScope.CONTROL_DEVICE in authNew.scopes)
        assertTrue(OpenMcpScope.CONTROL_POWER in authNew.scopes)
        // Legacy client still has neither control scope after reload
        val authLegacy = reloaded.authenticate(rawToken)!!
        assertFalse(OpenMcpScope.CONTROL_DEVICE in authLegacy.scopes)
        assertFalse(OpenMcpScope.CONTROL_POWER in authLegacy.scopes)
    }

    @Test
    fun toolSchemasAnnotationsAndToolsListScopeIsolation() {
        val h = Harness(readyIdleSnapshot())
        val tools = h.registry.allTools()
        val disc = tools.first { it.name == "disconnect_device" }
        val sleep = tools.first { it.name == "sleep_coffee_machine" }

        assertEquals(OpenMcpScope.CONTROL_DEVICE, disc.requiredScope)
        assertFalse(disc.annotations.readOnlyHint)
        assertFalse(disc.annotations.destructiveHint)
        assertTrue(disc.annotations.idempotentHint)
        val deviceProp = disc.inputSchema.getJSONObject("properties").getJSONObject("device")
        val enumValues = (0 until deviceProp.getJSONArray("enum").length())
            .map { deviceProp.getJSONArray("enum").getString(it) }
        assertEquals(listOf("coffee", "scale", "label_printer", "receipt_printer"), enumValues)
        assertEquals("device", disc.inputSchema.getJSONArray("required").getString(0))

        assertEquals(OpenMcpScope.CONTROL_POWER, sleep.requiredScope)
        assertFalse(sleep.annotations.readOnlyHint)
        assertTrue(sleep.annotations.destructiveHint)
        assertTrue(sleep.annotations.idempotentHint)
        assertEquals(0, sleep.inputSchema.getJSONObject("properties").length())

        // Ensure no unauthorized hardware control tools exist
        val allNames = tools.map { it.name }.toSet()
        assertFalse(allNames.any { it.contains("heat") || it.contains("start_extraction") || it.contains("emergency") || it.contains("setting") })

        // Verify loopback server enforces tools/list visibility and -32003 rejection
        val host = OpenMcpServerHost(
            delegate = object : OpenMcpServerHost.Delegate {
                override fun getServerId() = "srv-1"
                override fun getServerAppId() = "io.openhoyi.mobile.mock"
                override fun getServerBuildType() = "mock"
                override fun getServerVersionName() = "test"
                override fun getDeviceName() = "Test"
                override fun authenticateBearerToken(rawToken: String): OpenMcpServerHost.AuthorizedClient? = when (rawToken) {
                    "tok_read" -> OpenMcpServerHost.AuthorizedClient("c1", "ReadOnly", setOf(OpenMcpScope.READ))
                    "tok_dev" -> OpenMcpServerHost.AuthorizedClient("c2", "DevCtrl", setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_DEVICE))
                    "tok_pwr" -> OpenMcpServerHost.AuthorizedClient("c3", "PwrCtrl", setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_POWER))
                    else -> null
                }
                override fun savePairedClient(
                    clientId: String,
                    clientName: String,
                    clientAppId: String,
                    rawToken: String,
                    grantedScopes: Set<OpenMcpScope>,
                    pairedAtMs: Long,
                ) = Unit
                override fun listAllTools(): List<McpToolDefinition> = h.registry.allTools()
            },
            eventLog = h.eventLog,
        )
        val port = host.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            fun rpc(token: String, body: String): JSONObject {
                val conn = URL("http://127.0.0.1:$port${OpenMcpProtocol.PATH_MCP}").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val text = (if (conn.responseCode >= 400) conn.errorStream else conn.inputStream)
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()
                return JSONObject(text)
            }

            fun toolNames(token: String): Set<String> {
                val arr = rpc(token, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                    .getJSONObject("result").getJSONArray("tools")
                return (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }.toSet()
            }

            assertFalse("disconnect_device" in toolNames("tok_read"))
            assertFalse("sleep_coffee_machine" in toolNames("tok_read"))
            assertTrue("disconnect_device" in toolNames("tok_dev"))
            assertFalse("sleep_coffee_machine" in toolNames("tok_dev"))
            assertFalse("disconnect_device" in toolNames("tok_pwr"))
            assertTrue("sleep_coffee_machine" in toolNames("tok_pwr"))

            val deniedDisc = rpc(
                "tok_read",
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"disconnect_device","arguments":{"device":"scale"}}}""",
            )
            assertEquals(-32003, deniedDisc.getJSONObject("error").getInt("code"))
            assertEquals(0, h.scaleDisconnectCalls)

            val deniedSleep = rpc(
                "tok_dev",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"sleep_coffee_machine","arguments":{}}}""",
            )
            assertEquals(-32003, deniedSleep.getJSONObject("error").getInt("code"))
            assertEquals(0, h.sleepCalls)
        } finally {
            host.stop()
        }
    }

    @Test
    fun directCallWithoutRequiredScopeIsRejectedDefensively() {
        val h = Harness(readyIdleSnapshot())
        val discRes = h.call(
            "disconnect_device",
            JSONObject().put("device", "scale"),
            scopes = setOf(OpenMcpScope.READ),
        )
        assertTrue(discRes.isError)
        assertEquals("forbidden", JSONObject(discRes.contentText).getString("status"))
        assertEquals(0, h.scaleDisconnectCalls)

        val sleepRes = h.call(
            "sleep_coffee_machine",
            JSONObject(),
            scopes = setOf(OpenMcpScope.READ, OpenMcpScope.CONTROL_DEVICE),
        )
        assertTrue(sleepRes.isError)
        assertEquals("forbidden", JSONObject(sleepRes.contentText).getString("status"))
        assertEquals(0, h.sleepCalls)
    }

    @Test
    fun scaleDisconnectSuccessPausesAutoReconnectAndIsIdempotent() {
        val h = Harness(readyIdleSnapshot())
        val first = h.call("disconnect_device", JSONObject().put("device", "scale"))
        assertFalse(first.isError)
        val firstJson = JSONObject(first.contentText)
        assertEquals("disconnected", firstJson.getString("status"))
        assertEquals("scale", firstJson.getString("device"))
        assertTrue(firstJson.getBoolean("disconnected"))
        assertFalse(firstJson.getBoolean("alreadyDisconnected"))
        assertTrue(firstJson.getBoolean("autoReconnectPaused"))
        assertEquals(AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS, firstJson.getLong("autoReconnectPauseMs"))
        assertEquals(1, h.scaleDisconnectCalls)
        assertTrue(h.snap.scaleAutoReconnectPaused)
        assertEquals(1, h.audit.recent().size)
        assertEquals("disconnect_device", h.audit.recent().first().toolName)

        // Second call is idempotent without error or duplicate disconnect
        val second = h.call("disconnect_device", JSONObject().put("device", "scale"))
        assertFalse(second.isError)
        val secondJson = JSONObject(second.contentText)
        assertEquals("already_disconnected", secondJson.getString("status"))
        assertFalse(secondJson.getBoolean("disconnected"))
        assertTrue(secondJson.getBoolean("alreadyDisconnected"))
        assertTrue(secondJson.getBoolean("autoReconnectPaused"))
        assertEquals(1, h.scaleDisconnectCalls)
    }

    @Test
    fun coffeeDisconnectSuccessPausesAutoReconnectAndIsIdempotent() {
        val h = Harness(readyIdleSnapshot())
        val first = h.call("disconnect_device", JSONObject().put("device", "coffee"))
        assertFalse(first.isError)
        val firstJson = JSONObject(first.contentText)
        assertEquals("disconnected", firstJson.getString("status"))
        assertEquals("coffee", firstJson.getString("device"))
        assertTrue(firstJson.getBoolean("disconnected"))
        assertTrue(firstJson.getBoolean("autoReconnectPaused"))
        assertEquals(AutoConnectTiming.MANUAL_DISCONNECT_PAUSE_MS, firstJson.getLong("autoReconnectPauseMs"))
        assertEquals(1, h.coffeeDisconnectCalls)
        assertTrue(h.snap.coffeeAutoReconnectPaused)

        val second = h.call("disconnect_device", JSONObject().put("device", "coffee"))
        assertFalse(second.isError)
        val secondJson = JSONObject(second.contentText)
        assertEquals("already_disconnected", secondJson.getString("status"))
        assertFalse(secondJson.getBoolean("disconnected"))
        assertTrue(secondJson.getBoolean("alreadyDisconnected"))
        assertEquals(1, h.coffeeDisconnectCalls)
    }

    @Test
    fun coffeeAndScaleDisconnectBlockedDuringActiveExtractionStatesAndTargetWeightMode() {
        val unsettledStates = listOf(
            ExtractionState.STARTING,
            ExtractionState.RUNNING,
            ExtractionState.STOP_REQUESTED,
            ExtractionState.OUTCOME_UNKNOWN,
        )
        for (state in unsettledStates) {
            val h = Harness(readyIdleSnapshot().copy(shotState = state))
            val coffeeRes = h.call("disconnect_device", JSONObject().put("device", "coffee"))
            assertTrue("coffee disconnect must be rejected in $state", coffeeRes.isError)
            val coffeeJson = JSONObject(coffeeRes.contentText)
            assertEquals("extraction_active", coffeeJson.getString("reason"))
            assertEquals(state.name, coffeeJson.getString("extractionState"))
            assertEquals(0, h.coffeeDisconnectCalls)

            val scaleRes = h.call("disconnect_device", JSONObject().put("device", "scale"))
            assertTrue("scale disconnect must be rejected in $state", scaleRes.isError)
            assertEquals("extraction_active", JSONObject(scaleRes.contentText).getString("reason"))
            assertEquals(0, h.scaleDisconnectCalls)
        }

        // Target-weight extraction gives dedicated target_weight_extraction_active reason for scale
        val targetWeightHarness = Harness(
            readyIdleSnapshot().copy(shotState = ExtractionState.RUNNING, targetWeightActive = true),
        )
        val twScale = targetWeightHarness.call("disconnect_device", JSONObject().put("device", "scale"))
        assertTrue(twScale.isError)
        assertEquals("target_weight_extraction_active", JSONObject(twScale.contentText).getString("reason"))
        assertEquals(0, targetWeightHarness.scaleDisconnectCalls)

        // Right-lever manual target-weight extraction also blocks scale disconnect
        val manualTargetHarness = Harness(
            readyIdleSnapshot().copy(manualShotActive = true, targetWeightActive = true),
        )
        val mtScale = manualTargetHarness.call("disconnect_device", JSONObject().put("device", "scale"))
        assertTrue(mtScale.isError)
        assertEquals("target_weight_extraction_active", JSONObject(mtScale.contentText).getString("reason"))
        assertEquals(0, manualTargetHarness.scaleDisconnectCalls)

        // Manual shot blocks coffee disconnect
        val manualCoffee = manualTargetHarness.call("disconnect_device", JSONObject().put("device", "coffee"))
        assertTrue(manualCoffee.isError)
        assertEquals("manual_extraction_active", JSONObject(manualCoffee.contentText).getString("reason"))
        assertEquals(0, manualTargetHarness.coffeeDisconnectCalls)

        // Preheat active blocks coffee disconnect (never silently sends cancel-preheat!)
        val preheatHarness = Harness(readyIdleSnapshot().copy(preheatActive = true))
        val preheatCoffee = preheatHarness.call("disconnect_device", JSONObject().put("device", "coffee"))
        assertTrue(preheatCoffee.isError)
        assertEquals("preheat_active", JSONObject(preheatCoffee.contentText).getString("reason"))
        assertEquals(0, preheatHarness.coffeeDisconnectCalls)

        // Busy machine writes block coffee disconnect
        for (busySnap in listOf(
            readyIdleSnapshot().copy(cupResetBusy = true),
            readyIdleSnapshot().copy(scheduleBusy = true),
            readyIdleSnapshot().copy(splitWriteOwned = true),
            readyIdleSnapshot().copy(settingWriteState = SettingsWriteTracker.State.WRITING),
            readyIdleSnapshot().copy(sleepNowState = SleepNowTracker.State.WAITING_ASLEEP),
        )) {
            val bh = Harness(busySnap)
            val res = bh.call("disconnect_device", JSONObject().put("device", "coffee"))
            assertTrue(res.isError)
            assertEquals("machine_write_busy", JSONObject(res.contentText).getString("reason"))
            assertEquals(0, bh.coffeeDisconnectCalls)
        }

        // Standalone tare in progress blocks scale disconnect
        for (tareState in listOf(StandaloneTare.State.WRITING, StandaloneTare.State.WAITING_ZERO)) {
            val th = Harness(readyIdleSnapshot().copy(tareState = tareState))
            val res = th.call("disconnect_device", JSONObject().put("device", "scale"))
            assertTrue(res.isError)
            assertEquals("tare_in_progress", JSONObject(res.contentText).getString("reason"))
            assertEquals(0, th.scaleDisconnectCalls)
        }
    }

    @Test
    fun labelPrinterAndReceiptPrinterDisconnectSemantics() {
        val h = Harness(readyIdleSnapshot())

        // Label printer connected -> disconnected
        h.labelDisconnectResult = McpLabelDisconnectResult.Disconnected
        val ok = h.call("disconnect_device", JSONObject().put("device", "label_printer"))
        assertFalse(ok.isError)
        assertEquals("disconnected", JSONObject(ok.contentText).getString("status"))
        assertTrue(JSONObject(ok.contentText).getBoolean("disconnected"))

        // Label printer printing -> rejected
        h.labelDisconnectResult = McpLabelDisconnectResult.PrintInProgress
        val printing = h.call("disconnect_device", JSONObject().put("device", "label_printer"))
        assertTrue(printing.isError)
        assertEquals("print_in_progress", JSONObject(printing.contentText).getString("reason"))

        // Label printer connecting -> rejected
        h.labelDisconnectResult = McpLabelDisconnectResult.ConnectingInProgress
        val connecting = h.call("disconnect_device", JSONObject().put("device", "label_printer"))
        assertTrue(connecting.isError)
        assertEquals("connecting_in_progress", JSONObject(connecting.contentText).getString("reason"))

        // Label printer already disconnected -> idempotent OK
        h.labelDisconnectResult = McpLabelDisconnectResult.AlreadyDisconnected
        val already = h.call("disconnect_device", JSONObject().put("device", "label_printer"))
        assertFalse(already.isError)
        assertEquals("already_disconnected", JSONObject(already.contentText).getString("status"))
        assertTrue(JSONObject(already.contentText).getBoolean("alreadyDisconnected"))

        // Receipt printer -> no persistent connection (ephemeral SPP)
        val receipt = h.call("disconnect_device", JSONObject().put("device", "receipt_printer"))
        assertFalse(receipt.isError)
        val receiptJson = JSONObject(receipt.contentText)
        assertEquals("no_persistent_connection", receiptJson.getString("status"))
        assertFalse(receiptJson.getBoolean("disconnected"))
        assertTrue(receiptJson.getBoolean("alreadyDisconnected"))
        assertFalse(receiptJson.getBoolean("persistentConnection"))
    }

    @Test
    fun coffeeSleepSuccessIdempotencyAndAdvisoryAlarmPolicy() {
        // Normal awake idle -> sleep sent, clearly notes BLE remains connected
        val h = Harness(readyIdleSnapshot(alarmBits = 0))
        val res = h.call("sleep_coffee_machine")
        assertFalse(res.isError)
        val json = JSONObject(res.contentText)
        assertEquals("sleep_requested", json.getString("status"))
        assertTrue(json.getBoolean("sleepSent"))
        assertFalse(json.getBoolean("alreadyAsleep"))
        assertTrue(json.getBoolean("bleRemainsConnected"))
        assertTrue(json.getString("message").contains("disconnect_device"))
        assertEquals(1, h.sleepCalls)
        assertEquals(1, h.audit.recent().size)
        assertEquals("sleep_coffee_machine", h.audit.recent().first().toolName)

        // Advisory-only bit 14 (0x4000 / C16 tail water) is allowed by CoffeeAlarmPolicy
        val c16 = Harness(readyIdleSnapshot(alarmBits = 0x4000))
        val c16Res = c16.call("sleep_coffee_machine")
        assertFalse(c16Res.isError)
        assertEquals(1, c16.sleepCalls)

        // Already asleep (sleepStateRaw == 1) -> idempotent without error or duplicate command
        val asleep = Harness(readyIdleSnapshot(sleepStateRaw = 1))
        val asleepRes = asleep.call("sleep_coffee_machine")
        assertFalse(asleepRes.isError)
        val asleepJson = JSONObject(asleepRes.contentText)
        assertEquals("already_asleep", asleepJson.getString("status"))
        assertFalse(asleepJson.getBoolean("sleepSent"))
        assertTrue(asleepJson.getBoolean("alreadyAsleep"))
        assertTrue(asleepJson.getBoolean("bleRemainsConnected"))
        assertEquals(0, asleep.sleepCalls)
    }

    @Test
    fun coffeeSleepRejectsUnsafeStatesAlarmsAndUnsupportedCapabilities() {
        // Service unavailable
        run {
            val h = Harness(readyIdleSnapshot().copy(serviceAvailable = false))
            val res = h.call("sleep_coffee_machine")
            assertTrue(res.isError)
            assertEquals("service_unavailable", JSONObject(res.contentText).getString("reason"))
            assertEquals(0, h.sleepCalls)
        }

        // Disconnected / connecting / failed
        for (state in listOf(DeviceState.DISCONNECTED, DeviceState.CONNECTING, DeviceState.FAILED)) {
            val h = Harness(readyIdleSnapshot().copy(coffeeState = state))
            val res = h.call("sleep_coffee_machine")
            assertTrue(res.isError)
            assertEquals("not_connected", JSONObject(res.contentText).getString("reason"))
            assertEquals(state.name, JSONObject(res.contentText).getString("coffeeState"))
            assertEquals(0, h.sleepCalls)
        }

        // Unsupported firmware
        run {
            val h = Harness(readyIdleSnapshot().copy(coffeeState = DeviceState.UNSUPPORTED))
            val res = h.call("sleep_coffee_machine")
            assertTrue(res.isError)
            assertEquals("firmware_unsupported", JSONObject(res.contentText).getString("reason"))
            assertEquals(0, h.sleepCalls)
        }

        // Sleep capability unsupported
        run {
            val h = Harness(readyIdleSnapshot().copy(sleepSupported = false))
            val res = h.call("sleep_coffee_machine")
            assertTrue(res.isError)
            assertEquals("sleep_not_supported", JSONObject(res.contentText).getString("reason"))
            assertEquals(0, h.sleepCalls)
        }

        // Active / unsettled extraction states
        for (state in listOf(
            ExtractionState.STARTING,
            ExtractionState.RUNNING,
            ExtractionState.STOP_REQUESTED,
            ExtractionState.OUTCOME_UNKNOWN,
        )) {
            val h = Harness(readyIdleSnapshot().copy(shotState = state))
            val res = h.call("sleep_coffee_machine")
            assertTrue(res.isError)
            assertEquals("extraction_active", JSONObject(res.contentText).getString("reason"))
            assertEquals(0, h.sleepCalls)
        }

        // Manual extraction, preheat, recovery, busy writes, sleep in flight
        run {
            val manual = Harness(readyIdleSnapshot().copy(manualShotActive = true))
            assertEquals("manual_extraction_active", JSONObject(manual.call("sleep_coffee_machine").contentText).getString("reason"))

            val preheat = Harness(readyIdleSnapshot().copy(preheatActive = true))
            assertEquals("preheat_active", JSONObject(preheat.call("sleep_coffee_machine").contentText).getString("reason"))

            val recovery = Harness(readyIdleSnapshot().copy(machineControlSafetyMessage = "Unresolved shot"))
            assertEquals("recovery_required", JSONObject(recovery.call("sleep_coffee_machine").contentText).getString("reason"))

            val busy = Harness(readyIdleSnapshot().copy(scheduleBusy = true))
            assertEquals("machine_write_busy", JSONObject(busy.call("sleep_coffee_machine").contentText).getString("reason"))

            val inFlight = Harness(readyIdleSnapshot().copy(sleepNowState = SleepNowTracker.State.WAITING_ASLEEP))
            assertEquals("sleep_in_progress", JSONObject(inFlight.call("sleep_coffee_machine").contentText).getString("reason"))
        }

        // Non-idle telemetry, stale telemetry, unknown sleep state
        run {
            val extTel = Harness(readyIdleSnapshot().copy(coffeeTelemetry = extractionTelemetry()))
            assertEquals("extraction_active", JSONObject(extTel.call("sleep_coffee_machine").contentText).getString("reason"))

            val noTel = Harness(readyIdleSnapshot().copy(coffeeTelemetry = null))
            assertEquals("not_idle", JSONObject(noTel.call("sleep_coffee_machine").contentText).getString("reason"))

            val stale = Harness(readyIdleSnapshot(nowMs = 20_000L, telemetryAtMs = 1_000L))
            assertEquals("telemetry_stale", JSONObject(stale.call("sleep_coffee_machine").contentText).getString("reason"))

            val unknownSleep = Harness(readyIdleSnapshot(sleepStateRaw = 2))
            assertEquals("sleep_state_unknown", JSONObject(unknownSleep.call("sleep_coffee_machine").contentText).getString("reason"))
        }

        // Blocking alarms: 1024 (bit 10), 8192 (bit 13), 32768 (bit 15), 0x4001 (advisory + bit 0)
        for ((bits, expectedBit) in listOf(1024 to 10, 8192 to 13, 32768 to 15, 0x4001 to 0)) {
            val h = Harness(readyIdleSnapshot(alarmBits = bits))
            val res = h.call("sleep_coffee_machine")
            assertTrue("alarmBits=$bits must block sleep", res.isError)
            val json = JSONObject(res.contentText)
            assertEquals("blocking_alarm", json.getString("reason"))
            assertEquals(bits, json.getInt("alarmBits"))
            assertEquals(expectedBit, json.getInt("firstBlockingAlarmBit"))
            assertEquals(0, h.sleepCalls)
        }
    }

    @Test
    fun invokeServiceSleepBridgeDistinguishesNullSuccessFromMissingServiceAndError() {
        // 1. Service present and enterSleepNow() returns null -> success (never misclassified as unavailable!)
        val okService = Any()
        assertEquals(null, OpenMcpOwner.invokeServiceSleep(okService) { null })

        // Verify full end-to-end through GatedOpenMcpDeviceController using invokeServiceSleep
        var sleepInvoked = 0
        val controller = GatedOpenMcpDeviceController(
            snapshotProvider = { readyIdleSnapshot() },
            disconnectCoffeeAction = { false },
            disconnectScaleAction = { false },
            sleepCoffeeAction = {
                OpenMcpOwner.invokeServiceSleep(okService) {
                    sleepInvoked++
                    null
                }
            },
            disconnectLabelPrinterAction = { McpLabelDisconnectResult.AlreadyDisconnected },
            postSleepStateProvider = { SleepNowTracker.State.CONFIRMED },
        )
        val okOutcome = controller.sleepCoffeeMachine()
        assertTrue("Expected SleepRequested when enterSleepNow returns null", okOutcome is OpenMcpSleepOutcome.SleepRequested)
        assertEquals(1, sleepInvoked)
        assertEquals("CONFIRMED", (okOutcome as OpenMcpSleepOutcome.SleepRequested).sleepNowState)

        // 2. Service present and enterSleepNow() returns error string -> rejected with exact message
        assertEquals("Machine busy", OpenMcpOwner.invokeServiceSleep(okService) { "Machine busy" })
        val errController = GatedOpenMcpDeviceController(
            snapshotProvider = { readyIdleSnapshot() },
            disconnectCoffeeAction = { false },
            disconnectScaleAction = { false },
            sleepCoffeeAction = { OpenMcpOwner.invokeServiceSleep(okService) { "Machine busy" } },
            disconnectLabelPrinterAction = { McpLabelDisconnectResult.AlreadyDisconnected },
        )
        val errOutcome = errController.sleepCoffeeMachine()
        assertTrue(errOutcome is OpenMcpSleepOutcome.Rejected)
        assertEquals("sleep_rejected", (errOutcome as OpenMcpSleepOutcome.Rejected).reason)
        assertEquals("Machine busy", errOutcome.message)

        // 3. Service is null -> returns Mobile device service unavailable
        assertEquals(
            OpenMcpOwner.SERVICE_UNAVAILABLE_MESSAGE,
            OpenMcpOwner.invokeServiceSleep<Any>(null) { error("must not invoke") },
        )
    }

    @Test
    fun mockScaleDisconnectThenReconnectRestoresConnectedStateAndClearsPause() {
        val mock = MockDeviceRuntime { "" }
        assertEquals(DeviceState.READY, mock.sample(1_000L).scaleState)

        var scalePaused = false
        var refreshCount = 0
        applyMockMcpDisconnect(
            mock = mock,
            role = io.openhoyi.session.DeviceRole.BOOKOO,
            setPaused = { role, paused ->
                assertEquals(io.openhoyi.session.DeviceRole.BOOKOO, role)
                scalePaused = paused
            },
            refresh = { refreshCount++ },
        )
        assertFalse(mock.scaleConnected)
        assertTrue(scalePaused)
        assertEquals(1, refreshCount)
        assertEquals(DeviceState.DISCONNECTED, mock.sample(2_000L).scaleState)

        // Reconnecting Mock scale restores scaleConnected=true, clears pause, and refreshes snapshot
        applyMockScaleReconnect(
            mock = mock,
            setPaused = { paused -> scalePaused = paused },
            refresh = { refreshCount++ },
        )
        assertTrue(mock.scaleConnected)
        assertFalse(scalePaused)
        assertEquals(2, refreshCount)
        val restored = mock.sample(3_000L)
        assertEquals(DeviceState.READY, restored.scaleState)
        assertNotNull(restored.scaleObservation)
    }

    @Test
    fun currentStatusExposesBackwardCompatibleSleepStateFields() {
        val now = 10_000L
        val awakeStatus = AiReadOnlyQuery.currentStatus(
            state = MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idleTelemetry(sleepStateRaw = 0),
                coffeeAt = 9_500L,
            ),
            now = now,
            capturedAtEpochMs = 1_700_000_000_000L,
        ).getJSONObject("machine")
        assertEquals("READY", awakeStatus.getString("connectionState"))
        assertEquals("idle", awakeStatus.getString("observedMode"))
        assertEquals("awake", awakeStatus.getString("sleepState"))
        assertFalse(awakeStatus.getBoolean("asleep"))

        val asleepStatus = AiReadOnlyQuery.currentStatus(
            state = MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idleTelemetry(sleepStateRaw = 1),
                coffeeAt = 9_500L,
            ),
            now = now,
            capturedAtEpochMs = 1_700_000_000_000L,
        ).getJSONObject("machine")
        assertEquals("READY", asleepStatus.getString("connectionState"))
        assertEquals("idle", asleepStatus.getString("observedMode"))
        assertEquals("asleep", asleepStatus.getString("sleepState"))
        assertTrue(asleepStatus.getBoolean("asleep"))

        val unknownSleepStatus = AiReadOnlyQuery.currentStatus(
            state = MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = idleTelemetry(sleepStateRaw = 2),
                coffeeAt = 9_500L,
            ),
            now = now,
            capturedAtEpochMs = 1_700_000_000_000L,
        ).getJSONObject("machine")
        assertEquals("idle", unknownSleepStatus.getString("observedMode"))
        assertEquals("unknown", unknownSleepStatus.getString("sleepState"))
        assertTrue(unknownSleepStatus.isNull("asleep"))

        val extractionStatus = AiReadOnlyQuery.currentStatus(
            state = MobileSnapshot(
                coffeeState = DeviceState.READY,
                coffee = extractionTelemetry(),
                coffeeAt = 9_500L,
            ),
            now = now,
            capturedAtEpochMs = 1_700_000_000_000L,
        ).getJSONObject("machine")
        assertEquals("extraction", extractionStatus.getString("observedMode"))
        assertEquals("awake", extractionStatus.getString("sleepState"))
        assertFalse(extractionStatus.getBoolean("asleep"))

        val disconnectedStatus = AiReadOnlyQuery.currentStatus(
            state = MobileSnapshot(coffeeState = DeviceState.DISCONNECTED),
            now = now,
            capturedAtEpochMs = 1_700_000_000_000L,
        ).getJSONObject("machine")
        assertEquals("unknown", disconnectedStatus.getString("observedMode"))
        assertEquals("unknown", disconnectedStatus.getString("sleepState"))
        assertTrue(disconnectedStatus.isNull("asleep"))
    }
}
