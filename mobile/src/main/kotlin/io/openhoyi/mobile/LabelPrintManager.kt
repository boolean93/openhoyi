package io.openhoyi.mobile

import android.os.Handler
import android.os.Looper
import io.openhoyi.bluetooth.printer.BleLabelPrinterTransport
import io.openhoyi.bluetooth.printer.DiscoveredLabelPrinter
import io.openhoyi.bluetooth.printer.DualModeTransportSelector
import io.openhoyi.bluetooth.printer.PrinterDiscoveryScanner
import io.openhoyi.bluetooth.printer.RfcommLabelPrinterTransport
import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterDeviceInfo
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.PrinterStatus
import io.openhoyi.printer.TransportKind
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

internal data class LabelPrinterSnapshot(
    val connectionState: LabelPrinterConnectionState = LabelPrinterConnectionState.DISCONNECTED,
    val connectedAddress: String? = null,
    val deviceInfo: PrinterDeviceInfo? = null,
    val status: PrinterStatus? = null,
    val detectedMedia: DetectedMedia? = null,
    val progress: PrintProgress? = null,
    val lastError: PrinterError? = null,
    val pendingResumeCopies: Int = 0,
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

    private val protocol = SupvanT50Protocol(trace = trace)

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
        connectDevice(
            address = addr,
            displayName = settings.boundName ?: addr,
            modelHint = settings.boundModelHint ?: "Supvan T50 Pro",
            preferredKind = settings.preferredTransport,
            onComplete = onComplete,
        )
    }

    fun connectDevice(
        address: String,
        displayName: String,
        modelHint: String,
        preferredKind: TransportKind? = null,
        onComplete: (Result<LabelPrinterSnapshot>) -> Unit = {},
    ) {
        cancelIdleTimer()
        scope.launch {
            val result = runCatching {
                opMutex.withLock {
                    if (isExtractionActive()) {
                        throw PrinterError.ExtractionInProgress
                    }
                    // Reuse live connection if already attached to this exact address
                    val existing = activeTransport
                    if (existing != null && existing.isConnected &&
                        snapshot.connectedAddress.equals(address, ignoreCase = true)
                    ) {
                        val refreshed = queryDeviceStateLocked(existing, snapshot.deviceInfo)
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
                        ),
                    )

                    val selector = DualModeTransportSelector(
                        createTransport = { kind -> createTransport(address, kind) },
                        isExtractionUnsettled = { isExtractionActive() },
                        trace = trace,
                    )
                    val requestedKind = if (MockLabelPrinterSupport.isMockAddress(address)) {
                        TransportKind.MOCK
                    } else {
                        preferredKind
                    }
                    val selected = selector.connect(
                        address = address,
                        preferredKind = requestedKind,
                        timeoutMs = 6_000L,
                        allowFallback = requestedKind != TransportKind.MOCK,
                    )
                    activeTransport = selected.transport

                    val info = protocol.handshake(selected.transport)
                    val resolvedName = displayName.ifBlank { info.deviceName }
                    val resolvedModel = info.modelHint.ifBlank { modelHint }
                    preferences.bindDevice(address, resolvedName, resolvedModel, selected.kind)

                    val connectedSnap = queryDeviceStateLocked(selected.transport, info)
                    scheduleIdleDisconnect()
                    connectedSnap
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
                    val snap = queryDeviceStateLocked(transport, snapshot.deviceInfo)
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
            val result = runCatching {
                opMutex.withLock {
                    if (isExtractionActive()) {
                        throw PrinterError.ExtractionInProgress
                    }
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
                            ),
                        )
                        val selector = DualModeTransportSelector(
                            createTransport = { kind -> createTransport(addr, kind) },
                            isExtractionUnsettled = { isExtractionActive() },
                            trace = trace,
                        )
                        val requestedKind = if (MockLabelPrinterSupport.isMockAddress(addr)) {
                            TransportKind.MOCK
                        } else {
                            settings.preferredTransport
                        }
                        val selected = selector.connect(
                            address = addr,
                            preferredKind = requestedKind,
                            timeoutMs = 6_000L,
                            allowFallback = requestedKind != TransportKind.MOCK,
                        )
                        activeTransport = selected.transport
                        transport = selected.transport
                        val info = protocol.handshake(selected.transport)
                        preferences.bindDevice(
                            addr,
                            settings.boundName ?: info.deviceName,
                            info.modelHint,
                            selected.kind,
                        )
                        queryDeviceStateLocked(selected.transport, info)
                    }

                    val active = requireNotNull(transport)
                    publish(
                        snapshot.copy(
                            connectionState = LabelPrinterConnectionState.PRINTING,
                            lastError = null,
                            pendingResumeCopies = 0,
                        ),
                    )
                    protocol.printBitmap(
                        transport = active,
                        bitmap = bitmap,
                        config = config,
                    ) { progress ->
                        publish(
                            snapshot.copy(
                                connectionState = if (progress.phase == PrintPhase.COMPLETED ||
                                    progress.phase == PrintPhase.CANCELLED
                                ) {
                                    LabelPrinterConnectionState.CONNECTED
                                } else {
                                    LabelPrinterConnectionState.PRINTING
                                },
                                progress = progress,
                            ),
                        )
                    }
                    // Refresh status/remaining labels after job completes
                    runCatching { queryDeviceStateLocked(active, snapshot.deviceInfo) }
                    scheduleIdleDisconnect()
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

                if (domainErr is PrinterError.Disconnected || domainErr is PrinterError.Timeout) {
                    opMutex.withLock { closeActiveTransportLocked() }
                    publish(
                        LabelPrinterSnapshot(
                            connectionState = LabelPrinterConnectionState.DISCONNECTED,
                            lastError = domainErr,
                            pendingResumeCopies = resumeRemaining,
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
                ?: "t50_pro"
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
        info: PrinterDeviceInfo?,
    ): LabelPrinterSnapshot {
        val status = protocol.queryStatus(transport)
        val fallbackSpec = preferences.current().lastManualSpec
        val media = runCatching { protocol.queryMedia(transport, fallbackSpec) }
            .getOrElse { DetectedMedia.NoChipFallback(fallbackSpec) }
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

    private fun createTransport(address: String, kind: TransportKind): LabelPrinterTransport {
        MockLabelPrinterSupport.createTransportIfMock(address)?.let { return it }
        return when (kind) {
            TransportKind.BLE_GATT -> BleLabelPrinterTransport(app, trace = trace)
            TransportKind.CLASSIC_RFCOMM -> RfcommLabelPrinterTransport(app, trace = trace)
            TransportKind.MOCK -> BleLabelPrinterTransport(app, trace = trace)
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
