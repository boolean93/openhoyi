package io.openhoyi.bluetooth.printer

import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind

/**
 * Dual-mode (BLE GATT / Classic RFCOMM SPP) transport selector with automatic fallback
 * and active-extraction safety gate.
 *
 * Strategy:
 * - Refuses to open a new Bluetooth link while a coffee extraction is unsettled
 *   (`DeviceConnectionGate.unsettled`), protecting machine telemetry & scale streams.
 * - Tries the remembered [preferredKind] first (default [TransportKind.BLE_GATT] because
 *   Supvan T50 Pro BLE requires zero OS pairing prompt); if that fails with a connection or
 *   service-discovery error, cleanly disconnects and falls back to the alternate transport.
 */
class DualModeTransportSelector(
    private val createTransport: (TransportKind) -> LabelPrinterTransport,
    private val isExtractionUnsettled: () -> Boolean = { false },
    private val trace: (String) -> Unit = {},
) {
    data class SelectedConnection(
        val transport: LabelPrinterTransport,
        val kind: TransportKind,
    )

    suspend fun connect(
        address: String,
        preferredKind: TransportKind? = null,
        timeoutMs: Long = 6_000L,
        allowFallback: Boolean = true,
    ): SelectedConnection {
        if (isExtractionUnsettled()) {
            throw PrinterError.ExtractionInProgress
        }

        val order = buildChannelOrder(preferredKind, allowFallback)
        var lastError: Throwable? = null
        for (kind in order) {
            if (isExtractionUnsettled()) {
                throw PrinterError.ExtractionInProgress
            }
            val transport = createTransport(kind)
            try {
                trace("printer.selector.try kind=${kind.key} addr=$address")
                transport.connect(address, timeoutMs)
                trace("printer.selector.connected kind=${kind.key} addr=$address")
                return SelectedConnection(transport, kind)
            } catch (err: PrinterError.PermissionRequired) {
                runCatching { transport.disconnect() }
                runCatching { transport.close() }
                throw err
            } catch (err: PrinterError.BluetoothDisabled) {
                runCatching { transport.disconnect() }
                runCatching { transport.close() }
                throw err
            } catch (err: PrinterError.ExtractionInProgress) {
                runCatching { transport.disconnect() }
                runCatching { transport.close() }
                throw err
            } catch (err: Throwable) {
                lastError = err
                trace("printer.selector.failed kind=${kind.key} reason=${err.message}")
                runCatching { transport.disconnect() }
                runCatching { transport.close() }
            }
        }
        throw (lastError as? PrinterError)
            ?: PrinterError.Disconnected(lastError?.message ?: "Unable to connect to label printer")
    }

    internal fun buildChannelOrder(
        preferredKind: TransportKind?,
        allowFallback: Boolean,
    ): List<TransportKind> {
        if (preferredKind == TransportKind.MOCK) return listOf(TransportKind.MOCK)
        val primary = preferredKind ?: TransportKind.BLE_GATT
        if (!allowFallback) return listOf(primary)
        val secondary = if (primary == TransportKind.BLE_GATT) {
            TransportKind.CLASSIC_RFCOMM
        } else {
            TransportKind.BLE_GATT
        }
        return listOf(primary, secondary)
    }
}
