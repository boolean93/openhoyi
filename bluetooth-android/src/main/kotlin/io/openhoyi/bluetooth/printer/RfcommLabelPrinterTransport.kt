package io.openhoyi.bluetooth.printer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Classic Bluetooth RFCOMM SPP (`00001101-0000-1000-8000-00805F9B34FB`) transport for
 * Supvan T50 Pro label printers.
 *
 * All blocking socket operations run on [Dispatchers.IO] and never block the Main Looper.
 * Calling [disconnect] or [close] immediately closes the socket to interrupt any blocking read.
 * Never invokes Classic Bluetooth `startDiscovery()`.
 */
class RfcommLabelPrinterTransport(
    context: Context,
    private val trace: (String) -> Unit = {},
) : LabelPrinterTransport {
    private val appContext = context.applicationContext
    private val writeMutex = Mutex()
    private val connectedFlag = AtomicBoolean(false)
    private val rxChannel = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var readerJob: Job? = null

    override val transportKind: TransportKind = TransportKind.CLASSIC_RFCOMM
    override val maxWriteChunkBytes: Int = 512
    override val acksDataFrames: Boolean = true
    override val isConnected: Boolean
        get() = connectedFlag.get() && socket?.isConnected == true

    @SuppressLint("MissingPermission")
    override suspend fun connect(address: String, timeoutMs: Long) {
        if (!hasConnectPermission()) throw PrinterError.PermissionRequired
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw PrinterError.BluetoothDisabled
        val adapter = manager.adapter ?: throw PrinterError.BluetoothDisabled
        if (!adapter.isEnabled) throw PrinterError.BluetoothDisabled

        disconnect()
        drainInput()

        val device = runCatching { adapter.getRemoteDevice(address) }
            .getOrElse { throw PrinterError.ProtocolRejected("Invalid Bluetooth address: $address") }

        val sppUuid = UUID.fromString(SupvanMediaCatalog.CLASSIC_SPP_UUID)
        trace("printer.rfcomm.connect start addr=$address")

        val opened = withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                var candidate: BluetoothSocket? = null
                try {
                    candidate = device.createRfcommSocketToServiceRecord(sppUuid)
                    candidate.connect()
                    candidate
                } catch (firstErr: IOException) {
                    runCatching { candidate?.close() }
                    trace("printer.rfcomm.secure_failed retrying insecure: ${firstErr.javaClass.simpleName}")
                    val insecure = device.createInsecureRfcommSocketToServiceRecord(sppUuid)
                    try {
                        insecure.connect()
                        insecure
                    } catch (secondErr: IOException) {
                        runCatching { insecure.close() }
                        throw PrinterError.Disconnected(
                            secondErr.message ?: "RFCOMM connection failed",
                        )
                    }
                } catch (se: SecurityException) {
                    runCatching { candidate?.close() }
                    throw PrinterError.PermissionRequired
                }
            }
        } ?: throw PrinterError.Timeout("rfcomm_connect")

        socket = opened
        connectedFlag.set(true)
        startReaderLoop(opened)
        trace("printer.rfcomm.connected addr=$address")
    }

    private fun startReaderLoop(activeSocket: BluetoothSocket) {
        readerJob?.cancel()
        readerJob = readerScope.launch {
            val buf = ByteArray(1024)
            try {
                val input = activeSocket.inputStream
                while (isActive && connectedFlag.get()) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        rxChannel.trySend(buf.copyOf(read))
                    }
                }
            } catch (_: IOException) {
                // Expected when socket.close() interrupts blocking read on disconnect/cancel
            } finally {
                if (socket === activeSocket) {
                    connectedFlag.set(false)
                }
            }
        }
    }

    override suspend fun write(bytes: ByteArray, withResponse: Boolean) {
        writeMutex.withLock {
            val active = socket ?: throw PrinterError.Disconnected()
            if (!connectedFlag.get()) throw PrinterError.Disconnected()
            withContext(Dispatchers.IO) {
                try {
                    val out = active.outputStream
                    out.write(bytes)
                    out.flush()
                } catch (e: IOException) {
                    connectedFlag.set(false)
                    throw PrinterError.Disconnected(e.message ?: "RFCOMM write failed")
                }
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
            // discard stale bytes
        }
    }

    override suspend fun disconnect() {
        connectedFlag.set(false)
        val old = socket
        socket = null
        readerJob?.cancel()
        readerJob = null
        if (old != null) {
            withContext(Dispatchers.IO) {
                runCatching { old.close() }
            }
            trace("printer.rfcomm.disconnected")
        }
        drainInput()
    }

    override fun close() {
        connectedFlag.set(false)
        val old = socket
        socket = null
        readerJob?.cancel()
        readerJob = null
        if (old != null) {
            runCatching { old.close() }
        }
        rxChannel.close()
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
