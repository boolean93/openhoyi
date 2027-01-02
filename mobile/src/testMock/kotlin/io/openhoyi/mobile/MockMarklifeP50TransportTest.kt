package io.openhoyi.mobile

import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.marklife.MarklifeHardwareTuning
import io.openhoyi.printer.marklife.MarklifeP50Codec
import io.openhoyi.printer.marklife.MarklifeP50Protocol
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MockMarklifeP50TransportTest {
    @Test
    fun mockMarklifeTransportExposesDeviceValidatesZlibW10AndDisconnectsCleanly() = runBlocking {
        val discovered = MockLabelPrinterSupport.mockDiscoveredPrinters()
        val p50 = discovered.firstOrNull { it.address == MockLabelPrinterSupport.MOCK_ADDRESS_MARKLIFE_P50S }
        assertNotNull(p50)
        assertEquals("P50S-MOCK-BLE", p50!!.name)
        assertEquals(MarklifeP50Protocol.PROTOCOL_ID, p50.protocolId)
        assertFalse(p50.supportsClassicBonded)

        val transport = MockLabelPrinterSupport.createTransportIfMock(MockLabelPrinterSupport.MOCK_ADDRESS_MARKLIFE_P50S)
        assertNotNull(transport)
        MockLabelPrinterSupport.lastDecodedMarklifeJob = null
        val beforeDisconnects = MockLabelPrinterSupport.lastMarklifeDisconnectCount

        transport!!.connect(MockLabelPrinterSupport.MOCK_ADDRESS_MARKLIFE_P50S)
        assertTrue(transport.isConnected)
        assertTrue(transport.hasNotifyChannel)

        val proto = MarklifeP50Protocol(
            tuning = MarklifeHardwareTuning(
                flowControlInterPacketDelayMs = 0L,
                fallbackInterPacketDelayMs = 0L,
                postJobDisconnectDelayMs = 0L,
            ),
        )
        val bmp = MonoBitmap.createSelfTestPattern(SupvanMediaCatalog.SPEC_40x60)
        proto.printBitmap(
            transport = transport,
            bitmap = bmp,
            config = PrintJobConfig(
                paperSpec = SupvanMediaCatalog.SPEC_40x60,
                horizontalOffsetDots = 4,
            ),
        )
        transport.disconnect()

        assertFalse(transport.isConnected)
        assertEquals(beforeDisconnects + 1, MockLabelPrinterSupport.lastMarklifeDisconnectCount)
        val decoded = MockLabelPrinterSupport.lastDecodedMarklifeJob
        assertNotNull(decoded)
        assertEquals(MarklifeP50Codec.PAPER_CODE_GAP, decoded!!.paperTypeCode)
        assertEquals(48, decoded.widthBytes)
        assertEquals(480, decoded.heightDots)
        val expectedRaster = MarklifeP50Codec.packMsbRightAligned(bmp, horizontalOffsetDots = 4)
        assertTrue(expectedRaster.data.contentEquals(decoded.rasterBytes))
    }
}
