package io.openhoyi.bluetooth.printer

import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.marklife.MarklifeP50Codec
import io.openhoyi.printer.marklife.MarklifeP50Protocol
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import io.openhoyi.printer.supvan.SupvanT50Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiBrandPrinterDiscoveryAndGattTest {
    @Test
    fun discoveryClassifierDistinguishesSupvanAndMarklifeWithoutCollision() {
        val p50 = PrinterDiscoveryClassifier.classify(
            address = "11:22:33:44:55:66",
            advertisedName = "P50S_A1B2",
            serviceUuids = listOf(MarklifeP50Codec.BLE_SERVICE_UUID),
            rssi = -52,
            supportsBle = true,
            supportsClassicBonded = true,
        )
        assertNotNull(p50)
        assertEquals(MarklifeP50Protocol.PROTOCOL_ID, p50!!.protocolId)
        assertEquals(MarklifeP50Protocol.DEFAULT_MODEL_HINT, p50.modelHint)
        assertTrue(p50.supportsBle)
        assertFalse("P50S is BLE-only and must not expose Classic RFCOMM", p50.supportsClassicBonded)

        val marklife = PrinterDiscoveryClassifier.classify(
            address = "11:22:33:44:55:67",
            advertisedName = "Marklife_P50S",
        )
        assertEquals(MarklifeP50Protocol.PROTOCOL_ID, marklife!!.protocolId)

        val genericPrinterPrefix = PrinterDiscoveryClassifier.classify(
            address = "11:22:33:44:55:68",
            advertisedName = "Printer_9901",
        )
        assertEquals(MarklifeP50Protocol.PROTOCOL_ID, genericPrinterPrefix!!.protocolId)

        val supvan = PrinterDiscoveryClassifier.classify(
            address = "A4:93:40:11:22:33",
            advertisedName = "T0145B251201",
            serviceUuids = listOf(SupvanMediaCatalog.PRIMARY_BLE_SERVICE_UUID),
            supportsBle = true,
            supportsClassicBonded = true,
        )
        assertNotNull(supvan)
        assertEquals(SupvanT50Protocol.PROTOCOL_ID, supvan!!.protocolId)
        assertEquals("T50 Pro", supvan.modelHint)
        assertTrue(supvan.supportsClassicBonded)

        val unrelated = PrinterDiscoveryClassifier.classify(
            address = "AA:BB:CC:DD:EE:FF",
            advertisedName = "Bookoo Scale",
            includeAllBonded = false,
        )
        assertNull(unrelated)
    }

    @Test
    fun gattProfileMatcherIsolatesSharedFf00BetweenMarklifeFf03AndSupvanFf01() {
        val marklifeWithFf03 = listOf(
            DiscoveredGattService(
                serviceUuid = MarklifeP50Codec.BLE_SERVICE_UUID,
                characteristicUuids = listOf(
                    MarklifeP50Codec.BLE_WRITE_CHAR_UUID,
                    MarklifeP50Codec.BLE_NOTIFY_CHAR_UUID,
                ),
            ),
        )
        val matchedMarklife = GattProfileMatcher.match(marklifeWithFf03, targetFamily = LabelPrinterFamily.MARKLIFE_P50S)
        assertNotNull(matchedMarklife)
        assertEquals(LabelPrinterFamily.MARKLIFE_P50S, matchedMarklife!!.profile.family)
        assertEquals(MarklifeP50Codec.BLE_WRITE_CHAR_UUID, matchedMarklife.writeCharUuid)
        assertEquals(MarklifeP50Codec.BLE_NOTIFY_CHAR_UUID, matchedMarklife.notifyCharUuid)

        // Auto-detect also resolves FF00 + FF02 + FF03 to Marklife P50S
        val autoMarklife = GattProfileMatcher.match(marklifeWithFf03, targetFamily = null)
        assertEquals(LabelPrinterFamily.MARKLIFE_P50S, autoMarklife!!.profile.family)

        // Supvan target must NOT match a P50S that lacks FF01
        assertNull(GattProfileMatcher.match(marklifeWithFf03, targetFamily = LabelPrinterFamily.SUPVAN_T50))

        // Supvan FF00 (FF02 + FF01) resolves to Supvan
        val supvanFf00 = listOf(
            DiscoveredGattService(
                serviceUuid = "0000ff00-0000-1000-8000-00805f9b34fb",
                characteristicUuids = listOf(
                    "0000ff02-0000-1000-8000-00805f9b34fb",
                    "0000ff01-0000-1000-8000-00805f9b34fb",
                ),
            ),
        )
        val autoSupvan = GattProfileMatcher.match(supvanFf00, targetFamily = null)
        assertEquals(LabelPrinterFamily.SUPVAN_T50, autoSupvan!!.profile.family)
        assertEquals("0000ff01-0000-1000-8000-00805f9b34fb", autoSupvan.notifyCharUuid)

        // Marklife P50S variant without FF03 still matches degraded (notifyCharUuid = null)
        val marklifeNoFf03 = listOf(
            DiscoveredGattService(
                serviceUuid = MarklifeP50Codec.BLE_SERVICE_UUID,
                characteristicUuids = listOf(MarklifeP50Codec.BLE_WRITE_CHAR_UUID),
            ),
        )
        val degraded = GattProfileMatcher.match(marklifeNoFf03, targetFamily = LabelPrinterFamily.MARKLIFE_P50S)
        assertNotNull(degraded)
        assertEquals(LabelPrinterFamily.MARKLIFE_P50S, degraded!!.profile.family)
        assertNull(degraded.notifyCharUuid)
        assertNull(GattProfileMatcher.match(marklifeNoFf03, targetFamily = LabelPrinterFamily.SUPVAN_T50))
    }
}
