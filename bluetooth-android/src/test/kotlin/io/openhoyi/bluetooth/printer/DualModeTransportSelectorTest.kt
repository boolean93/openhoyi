package io.openhoyi.bluetooth.printer

import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.TransportKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DualModeTransportSelectorTest {
    private class StubTransport(
        override val transportKind: TransportKind,
        private val failWith: Throwable? = null,
    ) : LabelPrinterTransport {
        override val maxWriteChunkBytes: Int = if (transportKind == TransportKind.BLE_GATT) 128 else 512
        override val acksDataFrames: Boolean = transportKind == TransportKind.CLASSIC_RFCOMM
        override var isConnected: Boolean = false
        var connectCalls = 0
        var closed = false

        override suspend fun connect(address: String, timeoutMs: Long) {
            connectCalls++
            if (failWith != null) throw failWith
            isConnected = true
        }

        override suspend fun write(bytes: ByteArray, withResponse: Boolean) = Unit
        override suspend fun readNext(timeoutMs: Long): ByteArray? = null
        override fun drainInput() = Unit
        override suspend fun disconnect() { isConnected = false }
        override fun close() { closed = true }
    }

    @Test
    fun fallsBackFromBleToRfcommAndCleansUpFailedTransport() = runBlocking {
        val ble = StubTransport(TransportKind.BLE_GATT, failWith = PrinterError.Timeout("ble_connect"))
        val rfcomm = StubTransport(TransportKind.CLASSIC_RFCOMM)
        val selector = DualModeTransportSelector(
            createTransport = { kind -> if (kind == TransportKind.BLE_GATT) ble else rfcomm },
        )

        val selected = selector.connect("A4:93:40:11:22:33")
        assertEquals(TransportKind.CLASSIC_RFCOMM, selected.kind)
        assertTrue(selected.transport.isConnected)
        assertEquals(1, ble.connectCalls)
        assertTrue(ble.closed)
        assertEquals(1, rfcomm.connectCalls)
    }

    @Test
    fun respectsRememberedRfcommChannelFirst() = runBlocking {
        val ble = StubTransport(TransportKind.BLE_GATT)
        val rfcomm = StubTransport(TransportKind.CLASSIC_RFCOMM)
        val selector = DualModeTransportSelector(
            createTransport = { kind -> if (kind == TransportKind.BLE_GATT) ble else rfcomm },
        )

        val selected = selector.connect("A4:93:40:11:22:33", preferredKind = TransportKind.CLASSIC_RFCOMM)
        assertEquals(TransportKind.CLASSIC_RFCOMM, selected.kind)
        assertEquals(1, rfcomm.connectCalls)
        assertEquals(0, ble.connectCalls)
    }

    @Test
    fun blocksConnectImmediatelyWhenExtractionIsUnsettled() = runBlocking {
        var created = 0
        val selector = DualModeTransportSelector(
            createTransport = { kind -> created++; StubTransport(kind) },
            isExtractionUnsettled = { true },
        )

        try {
            selector.connect("A4:93:40:11:22:33")
            fail("Expected ExtractionInProgress")
        } catch (err: PrinterError) {
            assertEquals(PrinterError.ExtractionInProgress, err)
            assertEquals(0, created)
        }
    }

    @Test
    fun doesNotFallbackOnPermissionOrBluetoothDisabledErrors() = runBlocking {
        val ble = StubTransport(TransportKind.BLE_GATT, failWith = PrinterError.PermissionRequired)
        val rfcomm = StubTransport(TransportKind.CLASSIC_RFCOMM)
        val selector = DualModeTransportSelector(
            createTransport = { kind -> if (kind == TransportKind.BLE_GATT) ble else rfcomm },
        )

        try {
            selector.connect("A4:93:40:11:22:33")
            fail("Expected PermissionRequired")
        } catch (err: PrinterError) {
            assertEquals(PrinterError.PermissionRequired, err)
            assertEquals(0, rfcomm.connectCalls)
        }
    }

    @Test
    fun disablesClassicRfcommFallbackForBleOnlyPrintersLikeMarklifeP50S() = runBlocking {
        val ble = StubTransport(TransportKind.BLE_GATT, failWith = PrinterError.Timeout("ble_connect"))
        val rfcomm = StubTransport(TransportKind.CLASSIC_RFCOMM)
        val selector = DualModeTransportSelector(
            createTransport = { kind -> if (kind == TransportKind.BLE_GATT) ble else rfcomm },
        )

        try {
            selector.connect(
                address = "B0:50:50:00:00:01",
                preferredKind = TransportKind.BLE_GATT,
                allowFallback = false,
            )
            fail("Expected BLE timeout without RFCOMM fallback")
        } catch (err: PrinterError.Timeout) {
            assertEquals("ble_connect", err.stage)
            assertEquals(1, ble.connectCalls)
            assertEquals(0, rfcomm.connectCalls)
        }
    }
}
