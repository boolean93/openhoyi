package io.openhoyi.mobile

import android.os.Handler
import android.os.Looper
import io.openhoyi.bluetooth.printer.BleLabelPrinterTransport
import io.openhoyi.bluetooth.printer.DiscoveredLabelPrinter
import io.openhoyi.bluetooth.printer.DualModeTransportSelector
import io.openhoyi.bluetooth.printer.PrinterDiscoveryScanner
import io.openhoyi.bluetooth.printer.RfcommLabelPrinterTransport
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterProtocol
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterCapabilities
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.PrinterDeviceInfo
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.PrinterStatus
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.marklife.MarklifeP50Protocol
import io.openhoyi.printer.supvan.SupvanT50Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArraySet

internal enum class LabelPrinterConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    PRINTING,
}

internal enum class LabelPrinterStatusHint {
    QUICK_TEST_OK,
    PRINTED_DISCONNECTED,
}

internal data class LabelPrinterSnapshot(
    val connectionState: LabelPrinterConnectionState = LabelPrinterConnectionState.DISCONNECTED,
    val connectedAddress: String? = null,
    val deviceInfo: PrinterDeviceInfo? = null,
    val status: PrinterStatus? = null,
    val detectedMedia: DetectedMedia? = null,
    val progress: PrintProgress? = null,
    val lastError: PrinterError? = null,
    val pendingResumeCopies: Int = 0,
    val statusHint: LabelPrinterStatusHint? = null,
) {
    val isConnected: Boolean
        get() = connectionState == LabelPrinterConnectionState.CONNECTED ||
            connectionState == LabelPrinterConnectionState.PRINTING
    val isPrinting: Boolean
        get() = connectionState == LabelPrinterConnectionState.PRINTING
}

/**
 * Lazily-initialized application-level manager for on-demand Supvan T50 Pro label printing.
 *
 * Strict Bluetooth coexistence guarantees:
 * - Never enters `NativeDeviceHub`, `MobileService` foreground keep-alive, `DeviceAutoConnectOwner`,
 *   or `DeviceRole`.
 * - Checks `app.activeExtractionUnsettledProvider()` before scanning or connecting.
 * - Coordinates BLE discovery with `ScanCoordinator` (`Owner.PRINTER`) to avoid Android scan throttling.
 * - Auto-disconnects after 45 s of idle time, immediately when the app goes to background (if no job
 *   is running), and immediately when `LabelPrintActivity` exits (if no job is running).
 */
internal class LabelPrintManager(private val app: MobileApplication) {
    val preferences: LabelPrinterPreferences = LabelPrinterPreferences.from(app)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val listeners = CopyOnWriteArraySet<(LabelPrinterSnapshot) -> Unit>()

    private val trace: (String) -> Unit = { line ->
        runCatching { app.logs.record("label_printer", mapOf("msg" to line)) }
    }

    private val supvanProtocol = SupvanT50Protocol(trace = trace)
    private val marklifeProtocol = MarklifeP50Protocol(trace = trace)

    private fun protocolFor(family: LabelPrinterFamily): LabelPrinterProtocol = when (family) {
        LabelPrinterFamily.SUPVAN_T50 -> supvanProtocol
        LabelPrinterFamily.MARKLIFE_P50S -> marklifeProtocol
    }

    fun boundFamily(): LabelPrinterFamily = preferences.current().resolvedFamily

    fun boundCapabilities(): PrinterCapabilities = protocolFor(boundFamily()).capabilities

    fun shouldAutoConnectOnWorkbenchEntry(): Boolean {
        val current = preferences.current()
        if (!current.isBound) return false
        return boundCapabilities().connectionPolicy == PrinterConnectionPolicy.ON_DEMAND_KEEP_ALIVE_45S
    }

    private val scanner = PrinterDiscoveryScanner(
        context = app,
        scanCoordinatorProvider = { app.activeScanCoordinatorProvider() },
        isExtractionUnsettled = { app.activeExtractionUnsettledProvider() },
        trace = trace,
    )

    @Volatile private var activeTransport: LabelPrinterTransport? = null
    @Volatile private var activePrintJob: Job? = null
    @Volatile private var idleDisconnectJob: Job? = null
    @Volatile var snapshot: LabelPrinterSnapshot = LabelPrinterSnapshot()
        private set

    init {
        // Release GATT/RFCOMM immediately when the app moves to background without an active job.
        app.visibility.observe("label-printer-idle-disconnect") { visible ->
            if (!visible) {
                disconnectIfIdle("app_background")
            }
        }
    }

    fun observe(listener: (LabelPrinterSnapshot) -> Unit): () -> Unit {
        listeners += listener
        mainHandler.post { listener(snapshot) }
        return { listeners -= listener }
    }

    fun missingPermissions(): List<String> =
        if (MockLabelPrinterSupport.mockDiscoveredPrinters().isNotEmpty()) emptyList()
        else scanner.missingPermissions()

    fun isExtractionActive(): Boolean = app.activeExtractionUnsettledProvider()

    fun startDiscovery(
        durationMs: Long = 8_000L,
        includeAllBonded: Boolean = false,
        onUpdated: (List<DiscoveredLabelPrinter>) -> Unit,
        onFinished: (PrinterError?) -> Unit,
    ) {
        val mockPrinters = MockLabelPrinterSupport.mockDiscoveredPrinters()
        if (mockPrinters.isNotEmpty()) {
            // In Mock buildType, expose mock T50 Pro devices immediately alongside any real candidates
            if (isExtractionActive()) {
                mainHandler.post { onFinished(PrinterError.ExtractionInProgress) }
                return
            }
            mainHandler.post {
                onUpdated(mockPrinters)
                onFinished(null)
            }
            return
        }
        scanner.startScan(
            durationMs = durationMs,
            includeAllBonded = includeAllBonded,
            onUpdated = onUpdated,
            onFinished = onFinished,
        )
    }

    fun stopDiscovery() {
        scanner.stopScan()
    }

    fun connectBound(onComplete: (Result<LabelPrinterSnapshot>) -> Unit = {}) {
        val settings = preferences.current()
        val addr = settings.boundAddress
        if (addr.isNullOrBlank()) {
            mainHandler.post { onComplete(Result.failure(PrinterError.DeviceNotFound)) }
            return
        }
        val family = settings.resolvedFamily
        connectDevice(
            address = addr,
            displayName = settings.boundName ?: addr,
            modelHint = settings.boundModelHint ?: defaultModelHint(family),
            preferredKind = settings.preferredTransport,
            protocolId = family.protocolId,
            onComplete = onComplete,
        )
    }

    fun connectDevice(
        address: String,
        displayName: String,
        modelHint: String,
        preferredKind: TransportKind? = null,
        protocolId: String? = null,
        onComplete: (Result<LabelPrinterSnapshot>) -> Unit = {},
    ) {
        cancelIdleTimer()
        scope.launch {
            val result = runCatching {
                opMutex.withLock {
                    if (isExtractionActive()) {
                        throw PrinterError.ExtractionInProgress
                    }
                    val targetFamily = resolveTargetFamily(protocolId, modelHint, displayName)
                    val targetProto = protocolFor(targetFamily)
                    val caps = targetProto.capabilities

                    // Reuse live connection if already attached to this exact address (for keep-alive printers)
                    val existing = activeTransport
                    if (caps.connectionPolicy == PrinterConnectionPolicy.ON_DEMAND_KEEP_ALIVE_45S &&
                        existing != null && existing.isConnected &&
                        snapshot.connectedAddress.equals(address, ignoreCase = true)
                    ) {
                        val refreshed = queryDeviceStateLocked(existing, targetProto, snapshot.deviceInfo)
                        scheduleIdleDisconnect()
                        return@withLock refreshed
                    }

                    closeActiveTransportLocked()
                    publish(
                        snapshot.copy(
                            connectionState = LabelPrinterConnectionState.CONNECTING,
                            connectedAddress = address,
                            lastError = null,
                            progress = null,
                            statusHint = null,
                        ),
                    )

                    val selector = DualModeTransportSelector(
                        createTransport = { kind -> createTransport(address, kind, targetFamily) },
                        isExtractionUnsettled = { isExtractionActive() },
                        trace = trace,
                    )
                    val requestedKind = when {
                        MockLabelPrinterSupport.isMockAddress(address) -> TransportKind.MOCK
                        !caps.supportsClassicRfcomm -> TransportKind.BLE_GATT
                        else -> preferredKind
                    }
                    val selected = selector.connect(
                        address = address,
                        preferredKind = requestedKind,
                        timeoutMs = 6_000L,
                        allowFallback = requestedKind != TransportKind.MOCK && caps.supportsClassicRfcomm,
                    )
                    activeTransport = selected.transport

                    val resolvedFamily = (selected.transport as? BleLabelPrinterTransport)?.detectedFamily
                        ?: targetFamily
                    val activeProto = protocolFor(resolvedFamily)
                    val activeCaps = activeProto.capabilities
                    val info = activeProto.handshake(selected.transport)
                    val resolvedName = displayName.ifBlank { info.deviceName }
                    val resolvedModel = info.modelHint.ifBlank { modelHint }
                    preferences.bindDevice(
                        address = address,
                        name = resolvedName,
                        modelHint = resolvedModel,
                        transport = selected.kind,
                        protocolId = resolvedFamily.protocolId,
                    )

                    if (activeCaps.connectionPolicy == PrinterConnectionPolicy.EPHEMERAL_PER_JOB) {
                        trace("printer.disconnect reason=ephemeral_test_complete")
                        closeActiveTransportLocked()
                        val verifiedSnap = LabelPrinterSnapshot(
                            connectionState = LabelPrinterConnectionState.DISCONNECTED,
                            deviceInfo = info,
                            detectedMedia = DetectedMedia.UnsupportedByPrinter(preferences.current().lastManualSpec),
                            statusHint = LabelPrinterStatusHint.QUICK_TEST_OK,
                        )
                        publish(verifiedSnap)
                        verifiedSnap
                    } else {
                        val connectedSnap = queryDeviceStateLocked(selected.transport, activeProto, info)
                        scheduleIdleDisconnect()
                        connectedSnap
                    }
                }
            }
            result.onFailure { err ->
                val domainErr = (err as? PrinterError) ?: PrinterError.Disconnected(err.message ?: "Connect failed")
                publish(
                    LabelPrinterSnapshot(
                        connectionState = LabelPrinterConnectionState.DISCONNECTED,
                        lastError = domainErr,
                    ),
                )
            }
            mainHandler.post { onComplete(result) }
        }
    }

    fun refreshStatusAndMedia(onComplete: (Result<LabelPrinterSnapshot>) -> Unit = {}) {
        scope.launch {
            val result = runCatching {
                opMutex.withLock {
                    val transport = activeTransport?.takeIf { it.isConnected }
                        ?: throw PrinterError.Disconnected()
                    val proto = protocolFor(preferences.current().resolvedFamily)
                    val snap = queryDeviceStateLocked(transport, proto, snapshot.deviceInfo)
                    scheduleIdleDisconnect()
                    snap
                }
            }
            result.onFailure { err ->
                val domainErr = (err as? PrinterError) ?: PrinterError.Disconnected(err.message ?: "Query failed")
                if (domainErr is PrinterError.Disconnected || domainErr is PrinterError.Timeout) {
                    scope.launch { opMutex.withLock { closeActiveTransportLocked() } }
                }
                publish(snapshot.copy(lastError = domainErr))
            }
            mainHandler.post { onComplete(result) }
        }
    }

    fun printBitmap(
        bitmap: MonoBitmap,
        config: PrintJobConfig,
        onFinished: (Result<Unit>) -> Unit = {},
    ) {
        if (snapshot.isPrinting) {
            mainHandler.post { onFinished(Result.failure(PrinterError.Busy)) }
            return
        }
        cancelIdleTimer()
        val job = scope.launch {
            val currentSettings = preferences.current()
            var activeFamily = currentSettings.resolvedFamily
            val result = runCatching {
                opMutex.withLock {
                    if (isExtractionActive()) {
                        throw PrinterError.ExtractionInProgress
                    }
                    var proto = protocolFor(activeFamily)
                    var caps = proto.capabilities
                    var transport = activeTransport
                    if (transport == null || !transport.isConnected) {
                        // Auto-connect to bound device on demand
                        val settings = preferences.current()
                        val addr = settings.boundAddress ?: throw PrinterError.DeviceNotFound
                        publish(
                            snapshot.copy(
                                connectionState = LabelPrinterConnectionState.CONNECTING,
                                connectedAddress = addr,
                                lastError = null,
                                statusHint = null,
                            ),
                        )
                        val selector = DualModeTransportSelector(
                            createTransport = { kind -> createTransport(addr, kind, activeFamily) },
                            isExtractionUnsettled = { isExtractionActive() },
                            trace = trace,
                        )
                        val requestedKind = when {
                            MockLabelPrinterSupport.isMockAddress(addr) -> TransportKind.MOCK
                            !caps.supportsClassicRfcomm -> TransportKind.BLE_GATT
                            else -> settings.preferredTransport
                        }
                        val selected = selector.connect(
                            address = addr,
                            preferredKind = requestedKind,
                            timeoutMs = 6_000L,
                            allowFallback = requestedKind != TransportKind.MOCK && caps.supportsClassicRfcomm,
                        )
                        activeTransport = selected.transport
                        transport = selected.transport
                        activeFamily = (selected.transport as? BleLabelPrinterTransport)?.detectedFamily
                            ?: activeFamily
                        proto = protocolFor(activeFamily)
                        caps = proto.capabilities
                        val info = proto.handshake(selected.transport)
                        preferences.bindDevice(
                            address = addr,
                            name = settings.boundName ?: info.deviceName,
                            modelHint = info.modelHint,
                            transport = selected.kind,
                            protocolId = activeFamily.protocolId,
                        )
                        if (caps.connectionPolicy == PrinterConnectionPolicy.ON_DEMAND_KEEP_ALIVE_45S) {
                            queryDeviceStateLocked(selected.transport, proto, info)
                        }
                    }

                    val active = requireNotNull(transport)
                    val effectiveConfig = if (caps.supportsHorizontalOffset) {
                        config.copy(horizontalOffsetDots = preferences.current().horizontalOffsetDots)
                    } else {
                        config
                    }
                    publish(
                        snapshot.copy(
                            connectionState = LabelPrinterConnectionState.PRINTING,
                            lastError = null,
                            pendingResumeCopies = 0,
                            statusHint = null,
                        ),
                    )
                    proto.printBitmap(
                        transport = active,
                        bitmap = bitmap,
                        config = effectiveConfig,
                    ) { progress ->
                        val nextState = when {
                            caps.connectionPolicy == PrinterConnectionPolicy.EPHEMERAL_PER_JOB ->
                                LabelPrinterConnectionState.PRINTING
                            progress.phase == PrintPhase.COMPLETED || progress.phase == PrintPhase.CANCELLED ->
                                LabelPrinterConnectionState.CONNECTED
                            else -> LabelPrinterConnectionState.PRINTING
                        }
                        publish(
                            snapshot.copy(
                                connectionState = nextState,
                                progress = progress,
                            ),
                        )
                    }

                    if (caps.connectionPolicy == PrinterConnectionPolicy.EPHEMERAL_PER_JOB) {
                        trace("printer.disconnect reason=ephemeral_print_complete")
                        closeActiveTransportLocked()
                        publish(
                            LabelPrinterSnapshot(
                                connectionState = LabelPrinterConnectionState.DISCONNECTED,
                                deviceInfo = snapshot.deviceInfo,
                                detectedMedia = DetectedMedia.UnsupportedByPrinter(effectiveConfig.paperSpec),
                                progress = PrintProgress(
                                    phase = PrintPhase.COMPLETED,
                                    currentCopy = effectiveConfig.copies,
                                    totalCopies = effectiveConfig.copies,
                                    completedCopies = effectiveConfig.copies,
                                ),
                                statusHint = LabelPrinterStatusHint.PRINTED_DISCONNECTED,
                            ),
                        )
                    } else {
                        // Refresh status/remaining labels after job completes
                        runCatching { queryDeviceStateLocked(active, proto, snapshot.deviceInfo) }
                        scheduleIdleDisconnect()
                    }
                }
            }
            activePrintJob = null
            result.onFailure { err ->
                val domainErr = when (err) {
                    is PrinterError -> err
                    is CancellationException -> PrinterError.Cancelled
                    else -> PrinterError.Disconnected(err.message ?: "Print failed")
                }
                val resumeRemaining = if (domainErr is PrinterError.PaperOut && domainErr.completedCopies > 0) {
                    (domainErr.totalCopies - domainErr.completedCopies).coerceAtLeast(1)
                } else 0
                val isEphemeral = protocolFor(activeFamily).capabilities.connectionPolicy ==
                    PrinterConnectionPolicy.EPHEMERAL_PER_JOB

                if (isEphemeral || domainErr is PrinterError.Disconnected || domainErr is PrinterError.Timeout) {
                    opMutex.withLock { closeActiveTransportLocked() }
                    publish(
                        LabelPrinterSnapshot(
                            connectionState = LabelPrinterConnectionState.DISCONNECTED,
                            lastError = domainErr,
                            pendingResumeCopies = resumeRemaining,
                            progress = if (domainErr is PrinterError.Cancelled) {
                                PrintProgress(PrintPhase.CANCELLED)
                            } else null,
                        ),
                    )
                } else {
                    val stillConnected = activeTransport?.isConnected == true
                    publish(
                        snapshot.copy(
                            connectionState = if (stillConnected) {
                                LabelPrinterConnectionState.CONNECTED
                            } else {
                                LabelPrinterConnectionState.DISCONNECTED
                            },
                            lastError = domainErr,
                            pendingResumeCopies = resumeRemaining,
                            progress = if (domainErr is PrinterError.Cancelled) {
                                PrintProgress(PrintPhase.CANCELLED)
                            } else {
                                snapshot.progress
                            },
                        ),
                    )
                    if (stillConnected) scheduleIdleDisconnect()
                }
            }
            val modelHint = snapshot.deviceInfo?.modelHint
                ?: preferences.current().boundModelHint
                ?: defaultModelHint(activeFamily)
            app.analytics.trackPrinterUsed(
                printerType = "label",
                paperOrModel = modelHint,
                success = result.isSuccess,
            )
            mainHandler.post { onFinished(result) }
        }
        activePrintJob = job
    }

    fun cancelActivePrint() {
        activePrintJob?.cancel(CancellationException("User cancelled print"))
    }

    fun clearError() {
        if (snapshot.lastError != null) {
            publish(snapshot.copy(lastError = null))
        }
    }

    fun unbindPrinter() {
        preferences.unbindDevice()
        disconnectIfIdle("unbind")
    }

    fun disconnectIfIdle(reason: String = "ui_exit") {
        if (activePrintJob?.isActive == true) return
        cancelIdleTimer()
        scope.launch {
            opMutex.withLock {
                if (activePrintJob?.isActive == true) return@withLock
                if (activeTransport != null) {
                    trace("printer.disconnect reason=$reason")
                    closeActiveTransportLocked()
                }
                publish(
                    LabelPrinterSnapshot(
                        connectionState = LabelPrinterConnectionState.DISCONNECTED,
                    ),
                )
            }
        }
    }

    /**
     * Synchronous, bounded disconnect for Open MCP (`disconnect_device`, device=`label_printer`).
     * Never called on the Android main thread; refuses to interrupt an active print or handshake.
     */
    internal fun disconnectForMcp(timeoutMs: Long = 3_000L): McpLabelDisconnectResult {
        val current = snapshot
        if (activePrintJob?.isActive == true || current.isPrinting) {
            return McpLabelDisconnectResult.PrintInProgress
        }
        if (current.connectionState == LabelPrinterConnectionState.CONNECTING) {
            return McpLabelDisconnectResult.ConnectingInProgress
        }
        if (current.connectionState == LabelPrinterConnectionState.DISCONNECTED && activeTransport == null) {
            return McpLabelDisconnectResult.AlreadyDisconnected
        }
        cancelIdleTimer()
        val latch = java.util.concurrent.CountDownLatch(1)
        var outcome: McpLabelDisconnectResult = McpLabelDisconnectResult.AlreadyDisconnected
        scope.launch {
            try {
                opMutex.withLock {
                    if (activePrintJob?.isActive == true || snapshot.isPrinting) {
                        outcome = McpLabelDisconnectResult.PrintInProgress
                        return@withLock
                    }
                    if (snapshot.connectionState == LabelPrinterConnectionState.CONNECTING) {
                        outcome = McpLabelDisconnectResult.ConnectingInProgress
                        return@withLock
                    }
                    val hadTransport = activeTransport != null || snapshot.isConnected
                    if (hadTransport) {
                        trace("printer.disconnect reason=mcp_disconnect")
                        closeActiveTransportLocked()
                        publish(
                            LabelPrinterSnapshot(
                                connectionState = LabelPrinterConnectionState.DISCONNECTED,
                            ),
                        )
                        outcome = McpLabelDisconnectResult.Disconnected
                    } else {
                        outcome = McpLabelDisconnectResult.AlreadyDisconnected
                    }
                }
            } catch (e: Exception) {
                outcome = McpLabelDisconnectResult.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                latch.countDown()
            }
        }
        return if (latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            outcome
        } else {
            McpLabelDisconnectResult.Failed("Timed out waiting to disconnect label printer")
        }
    }

    private suspend fun queryDeviceStateLocked(
        transport: LabelPrinterTransport,
        proto: LabelPrinterProtocol,
        info: PrinterDeviceInfo?,
    ): LabelPrinterSnapshot {
        val status = proto.queryStatus(transport)
        val fallbackSpec = preferences.current().lastManualSpec
        val media = runCatching { proto.queryMedia(transport, fallbackSpec) }
            .getOrElse {
                if (proto.capabilities.supportsRfid) DetectedMedia.NoChipFallback(fallbackSpec)
                else DetectedMedia.UnsupportedByPrinter(fallbackSpec)
            }
        val updated = snapshot.copy(
            connectionState = LabelPrinterConnectionState.CONNECTED,
            deviceInfo = info ?: snapshot.deviceInfo,
            status = status,
            detectedMedia = media,
            lastError = null,
        )
        publish(updated)
        return updated
    }

    private suspend fun closeActiveTransportLocked() {
        val old = activeTransport
        activeTransport = null
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }
    }

    private fun resolveTargetFamily(
        protocolId: String?,
        modelHint: String?,
        displayName: String?,
    ): LabelPrinterFamily =
        LabelPrinterFamily.fromProtocolId(protocolId)
            ?: LabelPrinterRegistry.inferFamilyFromHint(modelHint)
            ?: LabelPrinterRegistry.inferFamilyFromHint(displayName)
            ?: LabelPrinterFamily.SUPVAN_T50

    private fun defaultModelHint(family: LabelPrinterFamily): String = when (family) {
        LabelPrinterFamily.MARKLIFE_P50S -> MarklifeP50Protocol.DEFAULT_MODEL_HINT
        LabelPrinterFamily.SUPVAN_T50 -> "T50 Pro"
    }

    private fun createTransport(
        address: String,
        kind: TransportKind,
        targetFamily: LabelPrinterFamily,
    ): LabelPrinterTransport {
        MockLabelPrinterSupport.createTransportIfMock(address)?.let { return it }
        return when (kind) {
            TransportKind.BLE_GATT -> BleLabelPrinterTransport(app, targetFamily = targetFamily, trace = trace)
            TransportKind.CLASSIC_RFCOMM -> RfcommLabelPrinterTransport(app, trace = trace)
            TransportKind.MOCK -> BleLabelPrinterTransport(app, targetFamily = targetFamily, trace = trace)
        }
    }

    private fun scheduleIdleDisconnect() {
        cancelIdleTimer()
        idleDisconnectJob = scope.launch {
            delay(IDLE_DISCONNECT_MS)
            disconnectIfIdle("idle_timeout_45s")
        }
    }

    private fun cancelIdleTimer() {
        idleDisconnectJob?.cancel()
        idleDisconnectJob = null
    }

    private fun publish(next: LabelPrinterSnapshot) {
        snapshot = next
        mainHandler.post {
            listeners.forEach { it(next) }
        }
    }

    companion object {
        const val IDLE_DISCONNECT_MS = 45_000L
    }
}
