package io.openhoyi.bluetooth.printer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.openhoyi.bluetooth.ScanCoordinator
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.supvan.SupvanT50Protocol
import java.util.LinkedHashMap

/**
 * A discovered thermal label printer candidate (Supvan T50 series or Marklife / Ningyou P50S).
 */
data class DiscoveredLabelPrinter(
    val address: String,
    val name: String,
    val modelHint: String,
    val rssi: Int?,
    val supportsBle: Boolean,
    val supportsClassicBonded: Boolean,
    val protocolId: String = SupvanT50Protocol.PROTOCOL_ID,
)

/**
 * Pure JVM advertisement & bonded-device classifier shared by [PrinterDiscoveryScanner] and unit tests.
 */
object PrinterDiscoveryClassifier {
    fun classify(
        address: String,
        advertisedName: String?,
        serviceUuids: List<String> = emptyList(),
        rssi: Int? = null,
        supportsBle: Boolean = true,
        supportsClassicBonded: Boolean = false,
        includeAllBonded: Boolean = false,
        existing: DiscoveredLabelPrinter? = null,
    ): DiscoveredLabelPrinter? {
        val rawName = advertisedName?.trim().orEmpty()
        val identified = LabelPrinterRegistry.identifyFromAdvertisement(
            advertisedName = rawName,
            address = address,
            serviceUuids = serviceUuids,
        )
        if (identified == null && !includeAllBonded) return null

        val family = identified?.family ?: LabelPrinterFamily.SUPVAN_T50
        val model = identified?.modelHint
            ?: existing?.modelHint
            ?: if (includeAllBonded) "Bluetooth" else "T50 Pro"
        val caps = LabelPrinterRegistry.capabilitiesFor(family)

        return DiscoveredLabelPrinter(
            address = address,
            name = rawName.ifBlank { existing?.name ?: address },
            modelHint = model,
            rssi = rssi ?: existing?.rssi,
            supportsBle = supportsBle || existing?.supportsBle == true,
            supportsClassicBonded = caps.supportsClassicRfcomm &&
                (supportsClassicBonded || existing?.supportsClassicBonded == true),
            protocolId = family.protocolId,
        )
    }
}

/**
 * On-demand Supvan T50 Pro discovery scanner with strict coexistence safeguards:
 *
 * 1. Refuses scanning while coffee extraction is unsettled (`DeviceConnectionGate.unsettled`).
 * 2. Acquires an exclusive `ScanCoordinator.Owner.PRINTER` lease (suspending automatic scale
 *    reconnect scans) so the process never triggers Android's 5-scans/30s throttling limit.
 * 3. **NEVER calls Classic Bluetooth `startDiscovery()`** — Classic BT candidates are read
 *    solely from `adapter.bondedDevices` so 2.4 GHz radio duty-cycle never drops coffee frames.
 * 4. Reuses existing `bluetooth-android` manifest permissions with zero new permission declarations.
 */
class PrinterDiscoveryScanner(
    context: Context,
    private val scanCoordinatorProvider: () -> ScanCoordinator? = { null },
    private val isExtractionUnsettled: () -> Boolean = { false },
    private val trace: (String) -> Unit = {},
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCallback: ScanCallback? = null
    private var timeoutTask: Runnable? = null
    private var leasedCoordinator: ScanCoordinator? = null

    fun missingPermissions(): List<String> {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.filter { appContext.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    /**
     * Reads already-bonded Bluetooth devices without touching the RF radio.
     * Safe to show immediately while BLE scan runs.
     */
    @SuppressLint("MissingPermission")
    fun listBondedCandidates(includeAllBonded: Boolean = false): List<DiscoveredLabelPrinter> {
        if (Build.VERSION.SDK_INT >= 31 &&
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()

        return adapter.bondedDevices.orEmpty()
            .mapNotNull { device ->
                val rawName = runCatching { device.name }.getOrNull()?.trim().orEmpty()
                PrinterDiscoveryClassifier.classify(
                    address = device.address,
                    advertisedName = rawName,
                    supportsBle = device.type == BluetoothDevice.DEVICE_TYPE_LE ||
                        device.type == BluetoothDevice.DEVICE_TYPE_DUAL,
                    supportsClassicBonded = device.type != BluetoothDevice.DEVICE_TYPE_LE,
                    includeAllBonded = includeAllBonded,
                )
            }
            .sortedBy { it.name }
    }

    /**
     * Starts a bounded BLE scan merged with bonded Classic BT candidates.
     * Must be invoked on the Main Looper (dispatches safely if called off-main).
     */
    @SuppressLint("MissingPermission")
    fun startScan(
        durationMs: Long = 8_000L,
        includeAllBonded: Boolean = false,
        onUpdated: (List<DiscoveredLabelPrinter>) -> Unit,
        onFinished: (PrinterError?) -> Unit,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { startScan(durationMs, includeAllBonded, onUpdated, onFinished) }
            return
        }

        if (isExtractionUnsettled()) {
            onFinished(PrinterError.ExtractionInProgress)
            return
        }
        if (missingPermissions().isNotEmpty()) {
            onFinished(PrinterError.PermissionRequired)
            return
        }
        if (Build.VERSION.SDK_INT < 31) {
            val location = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val enabled = location != null && (
                if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled
                else location.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                )
            if (!enabled) {
                onFinished(PrinterError.PermissionRequired)
                return
            }
        }

        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onFinished(PrinterError.BluetoothDisabled)
            return
        }

        stopScan()

        // Acquire ScanCoordinator lease to suspend automatic scale scan and prevent scanner collisions.
        val coordinator = scanCoordinatorProvider()
        if (coordinator != null && !coordinator.acquireExternalScanLease(ScanCoordinator.Owner.PRINTER)) {
            onFinished(PrinterError.Busy)
            return
        }
        leasedCoordinator = coordinator

        val results = LinkedHashMap<String, DiscoveredLabelPrinter>()
        for (bonded in listBondedCandidates(includeAllBonded)) {
            results[bonded.address.uppercase()] = bonded
        }
        if (results.isNotEmpty()) {
            onUpdated(results.values.toList())
        }

        val bleScanner = runCatching { adapter.bluetoothLeScanner }.getOrNull()
        if (bleScanner == null) {
            releaseCoordinator()
            onFinished(if (results.isEmpty()) PrinterError.BluetoothDisabled else null)
            return
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                mainHandler.post {
                    if (activeCallback !== this) return@post
                    if (isExtractionUnsettled()) {
                        stopScan()
                        onFinished(PrinterError.ExtractionInProgress)
                        return@post
                    }
                    try {
                        val addr = result.device.address ?: return@post
                        val localName = result.scanRecord?.deviceName?.trim().orEmpty()
                        val devName = runCatching { result.device.name }.getOrNull()?.trim().orEmpty()
                        val bestName = localName.ifBlank { devName }
                        val uuids = result.scanRecord?.serviceUuids?.map { it.uuid.toString() }.orEmpty()
                        val key = addr.uppercase()
                        val existing = results[key]
                        val classified = PrinterDiscoveryClassifier.classify(
                            address = addr,
                            advertisedName = bestName,
                            serviceUuids = uuids,
                            rssi = result.rssi,
                            supportsBle = true,
                            supportsClassicBonded = existing?.supportsClassicBonded == true,
                            includeAllBonded = false,
                            existing = existing,
                        ) ?: return@post
                        results[key] = classified
                        onUpdated(results.values.sortedByDescending { it.rssi ?: Int.MIN_VALUE })
                    } catch (_: SecurityException) {
                        stopScan()
                        onFinished(PrinterError.PermissionRequired)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                mainHandler.post {
                    if (activeCallback !== this) return@post
                    trace("printer.scan.failed code=$errorCode")
                    stopScan()
                    onFinished(PrinterError.ProtocolRejected("BLE scan failed ($errorCode)"))
                }
            }
        }

        activeCallback = callback
        val stop = Runnable {
            if (activeCallback === callback) {
                stopScan()
                onFinished(null)
            }
        }
        timeoutTask = stop

        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            bleScanner.startScan(null, settings, callback)
            mainHandler.postDelayed(stop, durationMs.coerceIn(2_000L, 15_000L))
            trace("printer.scan.started durationMs=$durationMs bonded=${results.size}")
        } catch (_: SecurityException) {
            stopScan()
            onFinished(PrinterError.PermissionRequired)
        } catch (_: IllegalStateException) {
            stopScan()
            onFinished(PrinterError.BluetoothDisabled)
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        timeoutTask?.let(mainHandler::removeCallbacks)
        timeoutTask = null
        val cb = activeCallback
        activeCallback = null
        if (cb != null) {
            runCatching {
                val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                adapter?.bluetoothLeScanner?.stopScan(cb)
            }
            trace("printer.scan.stopped")
        }
        releaseCoordinator()
    }

    private fun releaseCoordinator() {
        val coord = leasedCoordinator
        leasedCoordinator = null
        if (coord != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                coord.releaseExternalScanLease(ScanCoordinator.Owner.PRINTER)
            } else {
                mainHandler.post { coord.releaseExternalScanLease(ScanCoordinator.Owner.PRINTER) }
            }
        }
    }

    override fun close() {
        stopScan()
    }
}
