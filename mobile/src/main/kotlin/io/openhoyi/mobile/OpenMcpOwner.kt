package io.openhoyi.mobile

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.openhoyi.mcp.McpToolDefinition
import io.openhoyi.mcp.OpenEventLog
import io.openhoyi.mcp.OpenMcpPairingQrCodec
import io.openhoyi.mcp.OpenMcpProtocol
import io.openhoyi.mcp.OpenMcpScope
import io.openhoyi.mcp.OpenMcpServerHost
import io.openhoyi.session.DeviceRole
import io.openhoyi.session.SleepNowTracker
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun openMcpDefaultPort(appId: String, mockMode: Boolean): Int =
    if (mockMode || appId.endsWith(".mock")) {
        OpenMcpProtocol.DEFAULT_PORT_MOCK
    } else {
        OpenMcpProtocol.DEFAULT_PORT_RELEASE
    }

/**
 * Registers the OpenHOYI Open MCP server via Android NsdManager (_openhoyi-mcp._tcp.).
 * Completely independent from beanshelf-sync-sdk.
 */
internal class OpenMcpNsdAdvertiser(context: Context) {
    interface Listener {
        fun onRegistered(serviceName: String, port: Int)
        fun onUnregistered(serviceName: String)
        fun onError(stage: String, errorCode: Int)
    }

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var registeredName: String? = null
    private var started = false

    @Synchronized
    fun start(
        port: Int,
        serverId: String,
        appId: String,
        buildType: String,
        deviceName: String,
        listener: Listener?,
    ) {
        stop()
        val mgr = nsdManager
        if (mgr == null) {
            listener?.onError("unavailable", -1)
            return
        }
        val shortId = serverId.replace("[^A-Za-z0-9]".toRegex(), "").takeLast(6).ifEmpty { "000000" }
        val info = NsdServiceInfo().apply {
            serviceName = OpenMcpProtocol.NSD_SERVICE_NAME_PREFIX + shortId
            serviceType = OpenMcpProtocol.NSD_SERVICE_TYPE
            setPort(port)
            setAttribute("v", OpenMcpProtocol.PAIR_PROTOCOL_VERSION.toString())
            setAttribute("sid", serverId.take(64))
            setAttribute("app", appId.take(64))
            setAttribute("bt", buildType.take(24))
            setAttribute("dn", truncateUtf8(deviceName, 32))
            setAttribute("path", OpenMcpProtocol.PATH_MCP)
        }
        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                synchronized(this@OpenMcpNsdAdvertiser) {
                    registeredName = serviceInfo.serviceName
                }
                listener?.onRegistered(serviceInfo.serviceName, port)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                synchronized(this@OpenMcpNsdAdvertiser) {
                    started = false
                    registrationListener = null
                }
                listener?.onError("register", errorCode)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                val name = synchronized(this@OpenMcpNsdAdvertiser) {
                    val prev = registeredName
                    registeredName = null
                    started = false
                    prev.orEmpty()
                }
                listener?.onUnregistered(name)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                listener?.onError("unregister", errorCode)
            }
        }
        registrationListener = regListener
        started = true
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (_: Exception) {
            started = false
            registrationListener = null
            listener?.onError("register_exception", -2)
        }
    }

    @Synchronized
    fun stop() {
        val current = registrationListener
        registrationListener = null
        started = false
        registeredName = null
        val mgr = nsdManager
        if (mgr != null && current != null) {
            runCatching { mgr.unregisterService(current) }
        }
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return value
        var len = value.length
        while (len > 0 && value.substring(0, len).toByteArray(Charsets.UTF_8).size > maxBytes) {
            len--
        }
        return value.substring(0, len)
    }
}

/**
 * Application-owned controller for the OpenHOYI Open MCP Server (Streamable HTTP + SSE).
 * Completely independent from BeanShelfSyncOwner in port, UI toggle, mDNS type, and auth tokens,
 * while sharing the same process isolation guard and MobileService DATA_SYNC keepalive policy.
 */
internal class OpenMcpOwner(private val app: MobileApplication) {
    data class UiState(
        val enabled: Boolean = false,
        val running: Boolean = false,
        val nsdRegistered: Boolean = false,
        val nsdServiceName: String = "",
        val lanIp: String? = null,
        val boundPort: Int = -1,
        val serverId: String = "",
        val serverAppId: String = "",
        val serverBuildType: String = "",
        val activePin: String? = null,
        val activePinExpiresAtMs: Long = 0L,
        val pairingQrUri: String? = null,
        val activeSseCount: Int = 0,
        val pendingPairRequests: List<OpenMcpServerHost.PendingPairRequest> = emptyList(),
        val authorizedClients: List<OpenMcpClientStore.ClientRecord> = emptyList(),
        val pendingProposals: List<OpenMcpProposalInbox.Entry> = emptyList(),
        val recentAudit: List<OpenMcpAuditLog.Entry> = emptyList(),
        val lastError: String? = null,
    ) {
        val endpointUrl: String
            get() {
                if (boundPort <= 0) return ""
                val host = lanIp ?: "127.0.0.1"
                return "http://$host:$boundPort${OpenMcpProtocol.PATH_MCP}"
            }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { OpenMcpPreferences(app) }
    private val nsdAdvertiser by lazy { OpenMcpNsdAdvertiser(app) }
    private val observers = LinkedHashMap<String, (UiState) -> Unit>()
    private val lock = Any()

    internal val clientStore: OpenMcpClientStore by lazy {
        val atomic = AtomicDocumentStorage(File(app.filesDir, OpenMcpClientStore.FILE_NAME).toPath())
        OpenMcpClientStore(object : OpenMcpClientStore.Storage {
            override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
            override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
        })
    }

    internal val proposalInbox: OpenMcpProposalInbox by lazy {
        val atomic = AtomicDocumentStorage(File(app.filesDir, OpenMcpProposalInbox.FILE_NAME).toPath())
        OpenMcpProposalInbox(object : OpenMcpProposalInbox.Storage {
            override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
            override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
        })
    }

    internal val auditLog: OpenMcpAuditLog by lazy {
        val atomic = AtomicDocumentStorage(File(app.filesDir, OpenMcpAuditLog.FILE_NAME).toPath())
        OpenMcpAuditLog(object : OpenMcpAuditLog.Storage {
            override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
            override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
        })
    }

    internal val eventLog: OpenEventLog by lazy {
        val atomic = AtomicDocumentStorage(File(app.filesDir, "open_mcp_events_v1.json").toPath())
        OpenEventLog(object : OpenEventLog.Storage {
            override fun read(): String? = atomic.read()?.toString(Charsets.UTF_8)
            override fun write(value: String) = atomic.write(value.toByteArray(Charsets.UTF_8))
        })
    }

    internal val stateNormalizer: OpenMcpDeviceStateNormalizer = OpenMcpDeviceStateNormalizer()
    private val deadlineLock = Any()
    private var pendingDeadlineRunnable: Runnable? = null
    private var pendingDeadlineAtMonoMs: Long = Long.MAX_VALUE

    private val deviceController: OpenMcpDeviceController by lazy {
        GatedOpenMcpDeviceController(
            snapshotProvider = {
                runOnMainSync {
                    activeService?.mcpDeviceSnapshot() ?: OpenMcpDeviceSnapshot(
                        serviceAvailable = false,
                        coffeeAutoReconnectPaused = app.autoConnectOrNull?.paused(DeviceRole.COFFEE) == true,
                        scaleAutoReconnectPaused = app.autoConnectOrNull?.paused(DeviceRole.BOOKOO) == true,
                    )
                }
            },
            disconnectCoffeeAction = {
                runOnMainSync { activeService?.mcpDisconnectDevice(DeviceRole.COFFEE) == true }
            },
            disconnectScaleAction = {
                runOnMainSync { activeService?.mcpDisconnectDevice(DeviceRole.BOOKOO) == true }
            },
            sleepCoffeeAction = {
                runOnMainSync { invokeServiceSleep(activeService) { it.enterSleepNow() } }
            },
            disconnectLabelPrinterAction = {
                app.labelPrinters.disconnectForMcp()
            },
            postSleepStateProvider = {
                runOnMainSync { activeService?.sleepNowState ?: SleepNowTracker.State.IDLE }
            },
        )
    }

    private val toolRegistry by lazy {
        OpenHoyiToolRegistry(
            readOnlyDataProvider = {
                LocalAiReadOnlyData(
                    context = app,
                    selectedHistoryId = null,
                    authorizedShotId = null,
                    normalizedViewProvider = { snap, nowMono, nowEpoch ->
                        observeSnapshotForMcp(snap, nowMono, nowEpoch).view
                    },
                ) {
                    app.latestSnapshotProvider()
                }
            },
            journalProvider = { app.journalResult.getOrThrow() },
            inventoryProvider = { app.beanInventoryResult.getOrThrow() },
            beanMetadataProvider = { app.beanMetadataResult.getOrThrow() },
            beanPreparationProvider = { app.beanPreparationResult.getOrThrow() },
            defaultBeanProvider = { app.defaultBeanPreferences },
            customCurvesProvider = { app.customCurvesResult.getOrThrow() },
            curveSequencesProvider = { app.curveSequencesResult.getOrThrow() },
            factoryCurveFinder = { id -> app.curves.find(id) },
            presetSequenceFinder = { id ->
                CurveSequenceCatalog.builtInItems(app).firstOrNull { it.id == id }?.sequenceDocument
            },
            shotReviewReader = { shotId -> runCatching { app.shotReviews.readCachedResult(shotId) }.getOrNull() },
            eventLog = eventLog,
            proposalInbox = proposalInbox,
            auditLog = auditLog,
            onBusinessEvent = { type, shotId, proposalId, summary ->
                serverHost.emitBusinessEvent(type, shotId, proposalId, summary)
            },
            onInboxOrAuditChanged = { publishState() },
            deviceController = deviceController,
        )
    }

    internal val serverHost: OpenMcpServerHost by lazy {
        OpenMcpServerHost(
            delegate = object : OpenMcpServerHost.Delegate {
                override fun getServerId(): String = clientStore.serverId()
                override fun getServerAppId(): String = app.packageName
                override fun getServerBuildType(): String = BuildConfig.BUILD_TYPE
                override fun getServerVersionName(): String = BuildConfig.VERSION_NAME
                override fun getDeviceName(): String = resolveDeviceName()

                override fun authenticateBearerToken(rawToken: String): OpenMcpServerHost.AuthorizedClient? {
                    val rec = clientStore.authenticate(rawToken) ?: return null
                    return OpenMcpServerHost.AuthorizedClient(rec.clientId, rec.clientName, rec.scopes)
                }

                override fun recordClientActivity(clientId: String, atMs: Long) {
                    clientStore.recordActivity(clientId, atMs)
                }

                override fun savePairedClient(
                    clientId: String,
                    clientName: String,
                    clientAppId: String,
                    rawToken: String,
                    grantedScopes: Set<OpenMcpScope>,
                    pairedAtMs: Long,
                ) {
                    clientStore.registerClient(
                        clientId = clientId,
                        clientName = clientName,
                        clientAppId = clientAppId,
                        source = OpenMcpClientStore.SOURCE_PAIRED,
                        rawToken = rawToken,
                        scopes = grantedScopes,
                        createdAtMs = pairedAtMs,
                    )
                }

                override fun onPendingPairRequestsChanged(pending: List<OpenMcpServerHost.PendingPairRequest>) {
                    pendingRequests = pending
                    publishState()
                }

                override fun onClientPaired(clientId: String, clientName: String, grantedScopes: Set<OpenMcpScope>) {
                    publishState()
                }

                override fun listAllTools(): List<McpToolDefinition> = toolRegistry.allTools()

                override fun readLiveTelemetryJson(): JSONObject {
                    val snap = app.latestSnapshotProvider()
                    val nowMono = MobileMonotonicClock.elapsedRealtime()
                    val nowEpoch = System.currentTimeMillis()
                    val obs = snap?.let { observeSnapshotForMcp(it, nowMono, nowEpoch) }
                    return OpenHoyiToolRegistry.buildLiveTelemetryJson(
                        state = snap,
                        nowMonotonicMs = nowMono,
                        nowEpochMs = nowEpoch,
                        normalizedView = obs?.view,
                    )
                }
            },
            eventLog = eventLog,
        )
    }

    @Volatile private var activeService: MobileService? = null
    @Volatile private var pendingRequests: List<OpenMcpServerHost.PendingPairRequest> = emptyList()
    @Volatile private var nsdRegistered = false
    @Volatile private var nsdServiceName = ""
    @Volatile private var lastError: String? = null
    @Volatile private var lastTelemetrySentAtMs: Long = 0L
    private val noteDebounceRunnables = ConcurrentHashMap<String, Runnable>()
    @Volatile private var cachedState: UiState = UiState(
        serverAppId = app.packageName,
        serverBuildType = BuildConfig.BUILD_TYPE,
    )

    val state: UiState
        get() = cachedState

    fun observe(key: String, listener: (UiState) -> Unit) {
        val current = synchronized(lock) {
            observers[key] = listener
            rebuildStateLocked()
        }
        listener(current)
    }

    fun unobserve(key: String) {
        synchronized(lock) { observers.remove(key) }
    }

    fun serviceCreated(service: MobileService) {
        activeService = service
        if (prefs.enabled) {
            startServerInternal()
        } else {
            publishState()
        }
    }

    fun serviceDestroyed(service: MobileService) {
        if (activeService === service) {
            activeService = null
        }
        if (!prefs.enabled) {
            stopServerInternal()
        } else {
            publishState()
        }
    }

    private fun <T> runOnMainSync(timeoutMs: Long = 3_000L, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var outcome: Result<T>? = null
        mainHandler.post {
            outcome = runCatching(block)
            latch.countDown()
        }
        check(latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            "Timed out waiting for main thread device operation"
        }
        return requireNotNull(outcome).getOrThrow()
    }

    fun setEnabled(enabled: Boolean) {
        prefs.enabled = enabled
        if (enabled) {
            startServerInternal()
        } else {
            stopServerInternal()
            releaseKeepaliveIfUnused()
        }
    }

    fun startIfEnabled() {
        if (prefs.enabled) {
            startServerInternal()
        } else {
            publishState()
        }
    }

    fun shutdown() {
        stopServerInternal()
    }

    fun ensurePairingPin(): OpenMcpServerHost.ActivePinInfo {
        val pin = serverHost.ensureActivePin()
        publishState()
        return pin
    }

    fun rotatePairingPin(): OpenMcpServerHost.ActivePinInfo {
        val pin = serverHost.rotatePin()
        publishState()
        return pin
    }

    fun approvePairing(pairSessionId: String, grantedScopes: Set<OpenMcpScope>): Boolean {
        val ok = serverHost.approvePairRequest(pairSessionId, grantedScopes)
        publishState()
        return ok
    }

    fun rejectPairing(pairSessionId: String): Boolean {
        val ok = serverHost.rejectPairRequest(pairSessionId)
        publishState()
        return ok
    }

    data class CreatedManualClient(
        val record: OpenMcpClientStore.ClientRecord,
        val rawToken: String,
        val endpointUrl: String,
        val mcpConfigJson: String,
    )

    fun createManualClient(name: String, scopes: Set<OpenMcpScope>): CreatedManualClient {
        val (rec, rawToken) = clientStore.createManualClient(name, scopes)
        val snap = state
        val host = snap.lanIp ?: "127.0.0.1"
        val port = snap.boundPort.takeIf { it > 0 } ?: openMcpDefaultPort(app.packageName, BuildConfig.MOCK_MODE)
        val endpoint = "http://$host:$port${OpenMcpProtocol.PATH_MCP}"
        val configJson = OpenMcpServerHost.buildStandardMcpConfigJson(host, port, rawToken)
        publishState()
        return CreatedManualClient(rec, rawToken, endpoint, configJson)
    }

    fun updateClientScopes(clientId: String, scopes: Set<OpenMcpScope>): Boolean {
        val updated = clientStore.updateScopes(clientId, scopes) != null
        if (updated) publishState()
        return updated
    }

    fun revokeClient(clientId: String): Boolean {
        val removed = clientStore.revokeClient(clientId)
        if (removed) {
            serverHost.revokeClientConnections(clientId)
            publishState()
        }
        return removed
    }

    fun dismissProposal(proposalId: String): Boolean {
        val resolved = proposalInbox.markResolved(proposalId, OpenMcpProposalInbox.Status.DISMISSED) ?: return false
        serverHost.emitBusinessEvent(
            type = OpenMcpProtocol.EVENT_PROPOSAL_RESOLVED,
            proposalId = resolved.proposalId,
            summary = JSONObject()
                .put("status", resolved.status.wire)
                .put("domain", resolved.domain.name.lowercase())
                .put("title", resolved.title),
        )
        publishState()
        return true
    }

    /**
     * Opens an external pending proposal in its corresponding native OpenHOYI editor using the exact
     * same one-shot draft transaction mechanism as HOYI.AI. Never writes until the user taps Save.
     */
    fun openProposalInNativeEditor(activity: Activity, proposalId: String): Boolean {
        val entry = proposalInbox.find(proposalId)?.takeIf { it.status == OpenMcpProposalInbox.Status.PENDING }
            ?: return false
        val onCommitted: () -> Unit = {
            val resolved = proposalInbox.markResolved(proposalId, OpenMcpProposalInbox.Status.ACCEPTED)
            if (resolved != null) {
                serverHost.emitBusinessEvent(
                    type = OpenMcpProtocol.EVENT_PROPOSAL_RESOLVED,
                    proposalId = resolved.proposalId,
                    summary = JSONObject()
                        .put("status", resolved.status.wire)
                        .put("domain", resolved.domain.name.lowercase())
                        .put("title", resolved.title),
                )
            }
            publishState()
        }
        return runCatching {
            when (entry.domain) {
                OpenMcpProposalInbox.Domain.CURVE -> {
                    val card = AiCurveCard.decode(JSONObject(entry.cardJson))
                    val store = app.customCurvesResult.getOrThrow()
                    val draft = AiCurveEditorDraft.open(
                        card = card,
                        store = store,
                        resolveFactory = { id -> app.curves.find(id) },
                        originCurrent = { proposalInbox.find(proposalId)?.status == OpenMcpProposalInbox.Status.PENDING },
                        onCommitted = onCommitted,
                    )
                    val token = AiCurveEditorDrafts.put(draft)
                    activity.startActivity(
                        Intent(activity, CurveEditorActivity::class.java)
                            .putExtra(CurveEditorActivity.AI_DRAFT, token),
                    )
                    true
                }
                OpenMcpProposalInbox.Domain.BEAN -> {
                    val card = AiActionCard.decode(JSONObject(entry.cardJson))
                    val proposal = requireNotNull(card.beanProposal())
                    val inventory = app.beanInventoryResult.getOrThrow()
                    val draft = AiActionEditorDrafts.BeanDraft(
                        proposal = proposal,
                        beanExists = { id -> inventory.batches().any { it.batch.bean.id == id && !app.isBatchDeleted(it.batch.id) } },
                        originCurrent = { proposalInbox.find(proposalId)?.status == OpenMcpProposalInbox.Status.PENDING },
                        currentFlavor = { id -> app.beanFlavorFor(id) },
                        currentEditSnapshot = { bid ->
                            val batch = inventory.batches()
                                .firstOrNull { it.batch.id == bid && !app.isBatchDeleted(it.batch.id) }
                                ?.batch
                            batch?.let {
                                AiActionCard.BeanEditSnapshot.from(
                                    batch = it,
                                    beanMeta = app.beanMetadataFor(it.bean.id),
                                    batchMeta = app.beanBatchMetadataFor(it.id),
                                )
                            }
                        },
                        onCommitted = onCommitted,
                    )
                    val token = AiActionEditorDrafts.putBean(draft)
                    val intent = if (proposal.operation == "edit_bean_batch" && !proposal.batchId.isNullOrBlank()) {
                        BeanEntryActivity.intentForEdit(activity, proposal.batchId)
                            .putExtra(BeanEntryActivity.AI_DRAFT, token)
                    } else {
                        Intent(activity, BeanEntryActivity::class.java)
                            .putExtra(BeanEntryActivity.AI_DRAFT, token)
                    }
                    activity.startActivity(intent)
                    true
                }
                OpenMcpProposalInbox.Domain.SEQUENCE -> {
                    val card = AiActionCard.decode(JSONObject(entry.cardJson))
                    val proposal = requireNotNull(card.sequenceProposal())
                    val store = app.curveSequencesResult.getOrThrow()
                    val draft = AiActionEditorDrafts.SequenceDraft(
                        proposal = proposal,
                        store = store,
                        expectedRevision = store.revision,
                        originCurrent = { proposalInbox.find(proposalId)?.status == OpenMcpProposalInbox.Status.PENDING },
                        onCommitted = onCommitted,
                    )
                    val token = AiActionEditorDrafts.putSequence(draft)
                    activity.startActivity(
                        Intent(activity, CurveSequenceEditorActivity::class.java)
                            .putExtra(CurveSequenceEditorActivity.AI_DRAFT, token),
                    )
                    true
                }
                OpenMcpProposalInbox.Domain.BREW_REVIEW -> {
                    val card = AiActionCard.decode(JSONObject(entry.cardJson))
                    val proposal = requireNotNull(card.reviewProposal())
                    val journal = app.journalResult.getOrThrow()
                    val draft = AiActionEditorDrafts.ReviewDraft(
                        proposal = proposal,
                        journal = journal,
                        originCurrent = { proposalInbox.find(proposalId)?.status == OpenMcpProposalInbox.Status.PENDING },
                        onCommitted = onCommitted,
                    )
                    val token = AiActionEditorDrafts.putReview(draft)
                    activity.startActivity(
                        Intent(activity, BrewReviewActivity::class.java)
                            .putExtra(BrewReviewActivity.SHOT_ID, proposal.shotId)
                            .putExtra(BrewReviewActivity.AI_DRAFT, token),
                    )
                    true
                }
            }
        }.getOrElse {
            // Baseline changed or expired; mark expired so user isn't stuck with a dead proposal.
            proposalInbox.markResolved(proposalId, OpenMcpProposalInbox.Status.EXPIRED)
            publishState()
            false
        }
    }

    fun refreshNetworkAndBroadcast() {
        synchronized(lock) {
            if (serverHost.isRunning()) {
                val port = serverHost.getBoundPort()
                if (port > 0) startNsdLocked(port)
            } else if (prefs.enabled) {
                startServerInternal()
                return
            }
        }
        publishState()
    }

    // ---- Domain event hooks ----

    fun onShotCompleted(entry: ShotHistory.Entry) {
        if (!prefs.enabled && !serverHost.isRunning()) return
        if (entry.status != ShotHistory.Status.ENDED) return
        val rinse = isShortManualRinse(
            entry.curveId,
            ended = true,
            seconds = entry.observedMachineElapsedSeconds,
            interrupted = entry.machineTimingInterrupted,
        )
        if (rinse) return
        val notes = runCatching { app.journalResult.getOrNull()?.find(entry.id)?.notes }.getOrNull()
        val summary = JSONObject()
            .put("curveId", entry.curveId)
            .put("curveName", app.historicalCurveName(entry.curveId) ?: entry.curveId)
            .put("startedAtMs", entry.startedAtMs)
            .put("endedAtMs", entry.endedAtMs ?: JSONObject.NULL)
            .put("elapsedSeconds", entry.observedMachineElapsedSeconds ?: JSONObject.NULL)
            .put("finalWeightGrams", entry.weightHundredthsGram?.div(100.0) ?: JSONObject.NULL)
            .put("beanId", notes?.beanId ?: JSONObject.NULL)
            .put("beanName", notes?.beanName ?: JSONObject.NULL)
            .put("doseGrams", notes?.doseMg?.div(1000.0) ?: JSONObject.NULL)
        serverHost.emitBusinessEvent(OpenMcpProtocol.EVENT_SHOT_COMPLETED, shotId = entry.id, summary = summary)
    }

    fun onShotNotesUpdated(shotId: String, notes: BrewJournal.Notes) {
        if (!prefs.enabled && !serverHost.isRunning()) return
        noteDebounceRunnables.remove(shotId)?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            noteDebounceRunnables.remove(shotId)
            val summary = JSONObject()
                .put("rating", notes.rating ?: JSONObject.NULL)
                .put("grind", notes.grind)
                .put("taste", notes.taste.take(120))
                .put("notesUpdatedAtMs", notes.notesUpdatedAtMs ?: System.currentTimeMillis())
            serverHost.emitBusinessEvent(OpenMcpProtocol.EVENT_SHOT_UPDATED, shotId = shotId, summary = summary)
        }
        noteDebounceRunnables[shotId] = task
        mainHandler.postDelayed(task, 5_000L)
    }

    fun onShotReverted(shotId: String) {
        if (!prefs.enabled && !serverHost.isRunning()) return
        serverHost.emitBusinessEvent(
            OpenMcpProtocol.EVENT_SHOT_REVERTED,
            shotId = shotId,
            summary = JSONObject().put("shotId", shotId),
        )
    }

    fun onLiveSnapshotUpdated(snapshot: MobileSnapshot) {
        if (!prefs.enabled && !serverHost.isRunning()) return
        val nowMono = MobileMonotonicClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        val obs = observeSnapshotForMcp(snapshot, nowMono, nowEpoch)
        if (!serverHost.isRunning() || !serverHost.hasTelemetrySubscribers()) return
        if (!obs.semanticChanged && nowMono - lastTelemetrySentAtMs < 1_000L) return
        lastTelemetrySentAtMs = nowMono
        val payload = OpenHoyiToolRegistry.buildLiveTelemetryJson(snapshot, nowMono, nowEpoch, obs.view)
        serverHost.broadcastLiveTelemetry(payload)
    }

    private fun observeSnapshotForMcp(
        snapshot: MobileSnapshot,
        nowMono: Long,
        nowEpoch: Long,
    ): OpenMcpDeviceStateNormalizer.ObservationResult {
        val coffeeManualPaused = app.autoConnectOrNull?.paused(DeviceRole.COFFEE) == true
        val scaleManualPaused = app.autoConnectOrNull?.paused(DeviceRole.BOOKOO) == true
        val obs = stateNormalizer.observe(
            snapshot = snapshot,
            coffeeManualDisconnect = coffeeManualPaused,
            scaleManualDisconnect = scaleManualPaused,
            nowMonotonicMs = nowMono,
            nowEpochMs = nowEpoch,
        )
        if (prefs.enabled || serverHost.isRunning()) {
            for (ev in obs.events) {
                serverHost.emitBusinessEvent(
                    type = ev.type,
                    summary = ev.summary,
                    occurredAtMs = ev.occurredAtMs,
                )
            }
            scheduleStateDeadline(obs.nextDeadlineMonotonicMs, nowMono)
        }
        return obs
    }

    private fun scheduleStateDeadline(deadlineMonoMs: Long?, nowMono: Long) {
        synchronized(deadlineLock) {
            if (deadlineMonoMs == null) {
                pendingDeadlineRunnable?.let(mainHandler::removeCallbacks)
                pendingDeadlineRunnable = null
                pendingDeadlineAtMonoMs = Long.MAX_VALUE
                return
            }
            if (pendingDeadlineRunnable != null && deadlineMonoMs >= pendingDeadlineAtMonoMs) {
                return
            }
            pendingDeadlineRunnable?.let(mainHandler::removeCallbacks)
            val delayMs = (deadlineMonoMs - nowMono).coerceAtLeast(1L)
            val runnable = Runnable {
                synchronized(deadlineLock) {
                    pendingDeadlineRunnable = null
                    pendingDeadlineAtMonoMs = Long.MAX_VALUE
                }
                if (!prefs.enabled && !serverHost.isRunning()) return@Runnable
                val snap = app.latestSnapshotProvider() ?: return@Runnable
                val tickMono = MobileMonotonicClock.elapsedRealtime()
                val tickEpoch = System.currentTimeMillis()
                val obs = observeSnapshotForMcp(snap, tickMono, tickEpoch)
                if (obs.semanticChanged && serverHost.isRunning() && serverHost.hasTelemetrySubscribers()) {
                    lastTelemetrySentAtMs = tickMono
                    val payload = OpenHoyiToolRegistry.buildLiveTelemetryJson(snap, tickMono, tickEpoch, obs.view)
                    serverHost.broadcastLiveTelemetry(payload)
                }
            }
            pendingDeadlineRunnable = runnable
            pendingDeadlineAtMonoMs = deadlineMonoMs
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    private fun cancelStateDeadline() {
        synchronized(deadlineLock) {
            pendingDeadlineRunnable?.let(mainHandler::removeCallbacks)
            pendingDeadlineRunnable = null
            pendingDeadlineAtMonoMs = Long.MAX_VALUE
        }
    }

    // ---- Internal lifecycle ----

    private fun startServerInternal() {
        val procName = currentProcessName()
        if (!beanShelfSyncProcessAllowed(app.packageName, procName, BuildConfig.MOCK_MODE)) return
        synchronized(lock) {
            if (serverHost.isRunning()) {
                publishStateLocked()
                return
            }
            val preferredPort = openMcpDefaultPort(app.packageName, BuildConfig.MOCK_MODE)
            try {
                val bound = try {
                    serverHost.start(null, preferredPort)
                } catch (_: Exception) {
                    serverHost.start(null, 0)
                }
                lastError = null
                startNsdLocked(bound)
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
            publishStateLocked()
        }
        if (prefs.enabled && serverHost.isRunning()) {
            app.latestSnapshotProvider()?.let { snap ->
                observeSnapshotForMcp(snap, MobileMonotonicClock.elapsedRealtime(), System.currentTimeMillis())
            }
            requestKeepaliveService()
        }
    }

    private fun stopServerInternal() {
        cancelStateDeadline()
        synchronized(lock) {
            nsdAdvertiser.stop()
            nsdRegistered = false
            nsdServiceName = ""
            serverHost.stop()
            pendingRequests = emptyList()
            publishStateLocked()
        }
    }

    private fun startNsdLocked(port: Int) {
        nsdAdvertiser.start(
            port = port,
            serverId = clientStore.serverId(),
            appId = app.packageName,
            buildType = BuildConfig.BUILD_TYPE,
            deviceName = resolveDeviceName(),
            listener = object : OpenMcpNsdAdvertiser.Listener {
                override fun onRegistered(serviceName: String, port: Int) {
                    nsdRegistered = true
                    nsdServiceName = serviceName
                    publishState()
                }

                override fun onUnregistered(serviceName: String) {
                    nsdRegistered = false
                    nsdServiceName = ""
                    publishState()
                }

                override fun onError(stage: String, errorCode: Int) {
                    nsdRegistered = false
                    publishState()
                }
            },
        )
    }

    private fun requestKeepaliveService() {
        runCatching {
            val intent = Intent(app, MobileService::class.java).setAction(MobileService.SYNC_KEEPALIVE)
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
        }
    }

    private fun releaseKeepaliveIfUnused() {
        if (app.beanShelfSync.state.enabled) return
        runCatching {
            val intent = Intent(app, MobileService::class.java).setAction(MobileService.SYNC_RELEASE)
            app.startService(intent)
        }
    }

    private fun publishState() {
        val (snap, listeners) = synchronized(lock) {
            rebuildStateLocked() to observers.values.toList()
        }
        mainHandler.post { listeners.forEach { it(snap) } }
    }

    private fun publishStateLocked() {
        val snap = rebuildStateLocked()
        val listeners = observers.values.toList()
        mainHandler.post { listeners.forEach { it(snap) } }
    }

    private fun rebuildStateLocked(): UiState {
        val running = serverHost.isRunning()
        val boundPort = if (running) serverHost.getBoundPort() else -1
        val ip = detectLanIpv4()
        val pinInfo = if (running) serverHost.ensureActivePin() else null
        val sid = runCatching { clientStore.serverId() }.getOrDefault("")
        val qrUri = if (running && !ip.isNullOrBlank() && boundPort > 0 && pinInfo != null && sid.isNotBlank()) {
            runCatching {
                OpenMcpPairingQrCodec.encode(
                    OpenMcpPairingQrCodec.Payload(
                        host = ip,
                        port = boundPort,
                        pin = pinInfo.pin,
                        serverId = sid,
                        serverAppId = app.packageName,
                        serverBuildType = BuildConfig.BUILD_TYPE,
                        deviceName = resolveDeviceName(),
                    ),
                )
            }.getOrNull()
        } else null
        val snap = UiState(
            enabled = prefs.enabled,
            running = running,
            nsdRegistered = nsdRegistered,
            nsdServiceName = nsdServiceName,
            lanIp = ip,
            boundPort = boundPort,
            serverId = sid,
            serverAppId = app.packageName,
            serverBuildType = BuildConfig.BUILD_TYPE,
            activePin = pinInfo?.pin,
            activePinExpiresAtMs = pinInfo?.expiresAtMs ?: 0L,
            pairingQrUri = qrUri,
            activeSseCount = serverHost.activeSseCount(),
            pendingPairRequests = pendingRequests,
            authorizedClients = runCatching { clientStore.listClients() }.getOrDefault(emptyList()),
            pendingProposals = runCatching { proposalInbox.pendingEntries() }.getOrDefault(emptyList()),
            recentAudit = runCatching { auditLog.recent(30) }.getOrDefault(emptyList()),
            lastError = lastError,
        )
        cachedState = snap
        return snap
    }

    private fun resolveDeviceName(): String {
        val m = Build.MODEL?.trim().orEmpty()
        val b = Build.MANUFACTURER?.trim().orEmpty()
        return when {
            m.isEmpty() -> "OpenHOYI"
            b.isNotEmpty() && !m.startsWith(b, ignoreCase = true) -> "$b $m"
            else -> m
        }.take(32)
    }

    private fun currentProcessName(): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName() else null
    }.getOrNull()

    private fun detectLanIpv4(): String? = runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
        var fallback: String? = null
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                        return ip
                    }
                    if (fallback == null) fallback = ip
                }
            }
        }
        fallback
    }.getOrNull()

    companion object {
        internal const val SERVICE_UNAVAILABLE_MESSAGE = "Mobile device service unavailable"

        /**
         * Bridges nullable [MobileService] to a nullable-error sleep function where `null` means success.
         * Never use `service?.enterSleepNow() ?: error` because a `null` success return would be
         * misclassified as service unavailability.
         */
        internal fun <S> invokeServiceSleep(
            service: S?,
            enterSleep: (S) -> String?,
        ): String? {
            val svc = service ?: return SERVICE_UNAVAILABLE_MESSAGE
            return enterSleep(svc)
        }
    }
}
