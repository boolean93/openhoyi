package io.openhoyi.bluetooth.printer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.PrinterBleGattProfile
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Pure JVM representation of a discovered GATT service for deterministic profile-matching tests. */
data class DiscoveredGattService(
    val serviceUuid: String,
    val characteristicUuids: List<String>,
)

/** Result of matching discovered GATT services against registered label printer profiles. */
data class MatchedGattProfileSelection(
    val profile: PrinterBleGattProfile,
    val writeCharUuid: String,
    val notifyCharUuid: String?,
    val secondaryNotifyCharUuid: String?,
)

/**
 * Pure JVM GATT service/characteristic matcher separating Supvan (`E0FF`, `A002`, `FF00+FF01`, …)
 * from Marklife P50S (`FF00+FF02` with optional `FF03` notify).
 */
object GattProfileMatcher {
    fun match(
        services: List<DiscoveredGattService>,
        targetFamily: LabelPrinterFamily? = null,
    ): MatchedGattProfileSelection? {
        val candidates = LabelPrinterRegistry.gattProfilesFor(targetFamily)
        for (profile in candidates) {
            val svc = services.firstOrNull { it.serviceUuid.equals(profile.serviceUuid, ignoreCase = true) }
                ?: continue
            val writeUuid = svc.characteristicUuids.firstOrNull {
                it.equals(profile.writeCharUuid, ignoreCase = true)
            } ?: continue
            val notifyUuid = profile.notifyCharUuid?.let { expected ->
                svc.characteristicUuids.firstOrNull { it.equals(expected, ignoreCase = true) }
            }
            if (!profile.notifyOptional && notifyUuid == null) continue
            val secNotifyUuid = profile.secondaryNotifyCharUuid?.let { expected ->
                svc.characteristicUuids.firstOrNull { it.equals(expected, ignoreCase = true) }
            }
            return MatchedGattProfileSelection(
                profile = profile,
                writeCharUuid = writeUuid,
                notifyCharUuid = notifyUuid,
                secondaryNotifyCharUuid = secNotifyUuid,
            )
        }
        return null
    }
}

/**
 * Independent on-demand BLE GATT transport for thermal label printers (Supvan T50 series & Marklife P50S).
 *
 * Strictly isolated from `NativeDeviceHub`, `AndroidGattDriver`, `MobileService`, and
 * `DeviceAutoConnectOwner` so label printing never shares locks or radio queues with
 * the coffee machine or Bluetooth scale.
 */
class BleLabelPrinterTransport(
    context: Context,
    private val targetFamily: LabelPrinterFamily? = null,
    private val trace: (String) -> Unit = {},
) : LabelPrinterTransport {
    private val appContext = context.applicationContext
    private val writeMutex = Mutex()
    private val connectedFlag = AtomicBoolean(false)
    private val notifySubscribedFlag = AtomicBoolean(false)
    private val rxChannel = Channel<ByteArray>(capacity = Channel.UNLIMITED)

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var writeCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var activeProfile: PrinterBleGattProfile? = null
    @Volatile private var negotiatedMtu: Int = 23

    @Volatile private var pendingConnect: CompletableDeferred<Int>? = null
    @Volatile private var pendingDiscover: CompletableDeferred<Int>? = null
    @Volatile private var pendingMtu: CompletableDeferred<Int>? = null
    @Volatile private var pendingDescriptorWrite: CompletableDeferred<Int>? = null
    @Volatile private var pendingCharWrite: CompletableDeferred<Int>? = null

    override val transportKind: TransportKind = TransportKind.BLE_GATT
    override val maxWriteChunkBytes: Int
        get() = (negotiatedMtu - 3).coerceIn(20, 128)
    override val acksDataFrames: Boolean = false
    override val hasNotifyChannel: Boolean
        get() = notifySubscribedFlag.get()
    override val isConnected: Boolean
        get() = connectedFlag.get() && gatt != null && writeCharacteristic != null

    val detectedFamily: LabelPrinterFamily?
        get() = activeProfile?.family

    @SuppressLint("MissingPermission")
    override suspend fun connect(address: String, timeoutMs: Long) {
        if (!hasConnectPermission()) throw PrinterError.PermissionRequired
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw PrinterError.BluetoothDisabled
        val adapter = manager.adapter ?: throw PrinterError.BluetoothDisabled
        if (!adapter.isEnabled) throw PrinterError.BluetoothDisabled

        disconnect()
        negotiatedMtu = 23
        drainInput()

        val device = runCatching { adapter.getRemoteDevice(address) }
            .getOrElse { throw PrinterError.ProtocolRejected("Invalid Bluetooth address: $address") }

        val connectDeferred = CompletableDeferred<Int>().also { pendingConnect = it }
        val instance = try {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (se: SecurityException) {
            throw PrinterError.PermissionRequired
        }
        if (instance == null) {
            throw PrinterError.Disconnected("connectGatt returned null for $address")
        }
        gatt = instance
        trace("printer.ble.connect start addr=$address sdk=${Build.VERSION.SDK_INT}")

        try {
            val connectStatus = withTimeoutOrNull(timeoutMs) { connectDeferred.await() }
                ?: throw PrinterError.Timeout("ble_connect")
            if (connectStatus != BluetoothGatt.GATT_SUCCESS) {
                throw PrinterError.Disconnected("BLE connect failed (status=$connectStatus)")
            }

            // Negotiate ATT MTU >= 200 (vendor Android app requests 200; 247 is standard BLE 4.2 DLE)
            val mtuDeferred = CompletableDeferred<Int>().also { pendingMtu = it }
            if (instance.requestMtu(247)) {
                val mtu = withTimeoutOrNull(1_500L) { mtuDeferred.await() }
                if (mtu != null && mtu >= 23) {
                    negotiatedMtu = mtu
                }
            }
            trace("printer.ble.mtu negotiated=$negotiatedMtu chunk=$maxWriteChunkBytes")

            // Discover services
            val discoverDeferred = CompletableDeferred<Int>().also { pendingDiscover = it }
            if (!instance.discoverServices()) {
                throw PrinterError.Disconnected("discoverServices failed")
            }
            val discoverStatus = withTimeoutOrNull(timeoutMs) { discoverDeferred.await() }
                ?: throw PrinterError.Timeout("ble_discover_services")
            if (discoverStatus != BluetoothGatt.GATT_SUCCESS) {
                throw PrinterError.Disconnected("Service discovery failed (status=$discoverStatus)")
            }

            // Match first supported GATT service profile for the target printer family
            val matched = selectPrinterProfile(instance)
                ?: throw PrinterError.ProtocolRejected("No supported label printer GATT service found on $address")

            activeProfile = matched.profile
            writeCharacteristic = matched.writeChar
            trace(
                "printer.ble.profile name=${matched.profile.name} family=${matched.profile.family.name} " +
                    "svc=${matched.profile.serviceUuid} write=${matched.writeChar.uuid} " +
                    "props=0x${matched.writeChar.properties.toString(16)} notify=${matched.notifyChar?.uuid ?: "none"}",
            )

            if (matched.notifyChar != null) {
                if (matched.profile.notifyOptional) {
                    val subscribed = runCatching {
                        enableNotifications(instance, matched.notifyChar, timeoutMs)
                    }.isSuccess
                    notifySubscribedFlag.set(subscribed)
                    if (!subscribed) {
                        trace("printer.ble.notify_optional_failed uuid=${matched.notifyChar.uuid}")
                    }
                } else {
                    enableNotifications(instance, matched.notifyChar, timeoutMs)
                    notifySubscribedFlag.set(true)
                }
            } else {
                notifySubscribedFlag.set(false)
                trace("printer.ble.notify_absent_degraded family=${matched.profile.family.name}")
            }
            matched.secondaryNotifyChar?.let { sec ->
                runCatching { enableNotifications(instance, sec, 1_500L) }
            }
            connectedFlag.set(true)
        } catch (t: Throwable) {
            disconnect()
            throw t
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableNotifications(
        instance: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        timeoutMs: Long,
    ) {
        if (!instance.setCharacteristicNotification(characteristic, true)) {
            throw PrinterError.ProtocolRejected("setCharacteristicNotification failed for ${characteristic.uuid}")
        }
        val cccd = characteristic.getDescriptor(UUID.fromString(LabelPrinterRegistry.CCCD_UUID))
            ?: return // Some peripherals notify without a 0x2902 descriptor
        val deferred = CompletableDeferred<Int>().also { pendingDescriptorWrite = it }
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            instance.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            instance.writeDescriptor(cccd)
        }
        if (!ok) {
            pendingDescriptorWrite = null
            throw PrinterError.ProtocolRejected("writeDescriptor rejected for ${characteristic.uuid}")
        }
        val status = withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: throw PrinterError.Timeout("ble_subscribe")
        if (status != BluetoothGatt.GATT_SUCCESS) {
            throw PrinterError.ProtocolRejected("CCCD subscribe failed (status=$status)")
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
        writeMutex.withLock {
            val instance = gatt ?: throw PrinterError.Disconnected()
            val ch = writeCharacteristic ?: throw PrinterError.Disconnected()
            if (!connectedFlag.get()) throw PrinterError.Disconnected()
            if (!hasConnectPermission()) throw PrinterError.PermissionRequired

            val supportsWithResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
            val supportsNoResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            val writeType = when {
                withResponse && supportsWithResp -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                !withResponse && supportsNoResp -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                supportsWithResp -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                supportsNoResp -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }

            val deferred = CompletableDeferred<Int>().also { pendingCharWrite = it }
            val started = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    instance.writeCharacteristic(ch, bytes, writeType) == BluetoothStatusCodes.SUCCESS
                } else {
                    ch.writeType = writeType
                    @Suppress("DEPRECATION")
                    ch.value = bytes
                    @Suppress("DEPRECATION")
                    instance.writeCharacteristic(ch)
                }
            } catch (se: SecurityException) {
                pendingCharWrite = null
                throw PrinterError.PermissionRequired
            }

            if (!started) {
                pendingCharWrite = null
                throw PrinterError.Disconnected("BLE writeCharacteristic rejected (${bytes.size} B)")
            }

            val status = withTimeoutOrNull(3_000L) { deferred.await() }
                ?: throw PrinterError.Timeout("ble_write")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                throw PrinterError.Disconnected("BLE write failed (status=$status)")
            }
        }
    }

    override suspend fun readNext(timeoutMs: Long): ByteArray? =
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            rxChannel.receive()
        }

    override fun tryReadNext(): ByteArray? = rxChannel.tryReceive().getOrNull()

    override fun drainInput() {
        while (rxChannel.tryReceive().isSuccess) {
            // discard stale frames
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun disconnect() {
        connectedFlag.set(false)
        notifySubscribedFlag.set(false)
        failAllPending(PrinterError.Disconnected("Disconnected"))
        val old = gatt
        gatt = null
        writeCharacteristic = null
        activeProfile = null
        negotiatedMtu = 23
        if (old != null) {
            runCatching {
                if (hasConnectPermission()) old.disconnect()
            }
            runCatching { old.close() }
            trace("printer.ble.disconnected")
        }
        drainInput()
    }

    override fun close() {
        connectedFlag.set(false)
        notifySubscribedFlag.set(false)
        val old = gatt
        gatt = null
        writeCharacteristic = null
        activeProfile = null
        if (old != null) {
            runCatching {
                if (hasConnectPermission()) old.disconnect()
            }
            runCatching { old.close() }
        }
        rxChannel.close()
    }

    private fun failAllPending(error: Throwable) {
        pendingConnect?.completeExceptionally(error); pendingConnect = null
        pendingDiscover?.completeExceptionally(error); pendingDiscover = null
        pendingMtu?.completeExceptionally(error); pendingMtu = null
        pendingDescriptorWrite?.completeExceptionally(error); pendingDescriptorWrite = null
        pendingCharWrite?.completeExceptionally(error); pendingCharWrite = null
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private data class MatchedGatt(
        val profile: PrinterBleGattProfile,
        val writeChar: BluetoothGattCharacteristic,
        val notifyChar: BluetoothGattCharacteristic?,
        val secondaryNotifyChar: BluetoothGattCharacteristic?,
    )

    private fun selectPrinterProfile(instance: BluetoothGatt): MatchedGatt? {
        val services = instance.services.orEmpty()
        trace(
            "printer.ble.services count=${services.size} uuids=" +
                services.joinToString(",") { it.uuid.toString().take(8) },
        )
        val discovered = services.map { svc ->
            DiscoveredGattService(
                serviceUuid = svc.uuid.toString(),
                characteristicUuids = svc.characteristics.orEmpty().map { it.uuid.toString() },
            )
        }
        val selection = GattProfileMatcher.match(discovered, targetFamily) ?: return null
        val svc = services.firstOrNull { it.uuid.toString().equals(selection.profile.serviceUuid, ignoreCase = true) }
            ?: return null
        val writeChar = svc.characteristics.firstOrNull {
            it.uuid.toString().equals(selection.writeCharUuid, ignoreCase = true)
        } ?: return null
        val notifyChar = selection.notifyCharUuid?.let { nUuid ->
            svc.characteristics.firstOrNull { it.uuid.toString().equals(nUuid, ignoreCase = true) }
        }
        val secondaryNotify = selection.secondaryNotifyCharUuid?.let { sUuid ->
            svc.characteristics.firstOrNull { it.uuid.toString().equals(sUuid, ignoreCase = true) }
        }
        return MatchedGatt(selection.profile, writeChar, notifyChar, secondaryNotify)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            trace("printer.ble.state status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    pendingConnect?.complete(status)
                    pendingConnect = null
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectedFlag.set(false)
                    val err = PrinterError.Disconnected("BLE link dropped (status=$status)")
                    pendingConnect?.complete(if (status == BluetoothGatt.GATT_SUCCESS) -1 else status)
                    pendingConnect = null
                    failAllPending(err)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            pendingMtu?.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
            pendingMtu = null
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            pendingDiscover?.complete(status)
            pendingDiscover = null
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt) return
            pendingDescriptorWrite?.complete(status)
            pendingDescriptorWrite = null
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (g !== gatt) return
            pendingCharWrite?.complete(status)
            pendingCharWrite = null
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (g !== gatt) return
            if (value.isNotEmpty()) {
                rxChannel.trySend(value.copyOf())
            }
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT >= 33 || g !== gatt) return
            val value = characteristic.value ?: return
            if (value.isNotEmpty()) {
                rxChannel.trySend(value.copyOf())
            }
        }
    }
}
