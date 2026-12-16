package io.openhoyi.mobile

import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class LabelPrinterPreferencesTest {
    private class MemoryStorage : LabelPrinterPreferences.Storage {
        private val map = mutableMapOf<String, String>()
        override fun read(key: String): String? = map[key]
        override fun write(values: Map<String, String?>): Boolean {
            values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            return true
        }
    }

    @Test
    fun defaultsAndBindUnbindRoundtrip() {
        val prefs = LabelPrinterPreferences(MemoryStorage())
        val initial = prefs.current()
        assertFalse(initial.isBound)
        assertEquals(2, initial.densityPreset)
        assertEquals(8, initial.hardwareDensity)
        assertEquals(40, initial.lastManualSpec.widthMm)
        assertEquals(30, initial.lastManualSpec.heightMm)

        assertTrue(prefs.bindDevice("A4:93:40:11:22:33", "T0145B251201", "T50 Pro", TransportKind.BLE_GATT))
        val bound = prefs.current()
        assertTrue(bound.isBound)
        assertEquals("A4:93:40:11:22:33", bound.boundAddress)
        assertEquals("T0145B251201", bound.boundName)
        assertEquals("T50 Pro", bound.boundModelHint)
        assertEquals(TransportKind.BLE_GATT, bound.preferredTransport)

        assertTrue(
            prefs.save(
                bound.copy(
                    densityPreset = 4,
                    lastManualSpec = SupvanMediaCatalog.customSpec(50, 80, LabelPaperType.CONTINUOUS),
                    includeQr = false,
                ),
            ),
        )
        val updated = prefs.current()
        assertEquals(4, updated.densityPreset)
        assertEquals(14, updated.hardwareDensity)
        assertEquals(50, updated.lastManualSpec.widthMm)
        assertEquals(80, updated.lastManualSpec.heightMm)
        assertEquals(LabelPaperType.CONTINUOUS, updated.lastManualSpec.type)
        assertFalse(updated.includeQr)

        assertTrue(prefs.unbindDevice())
        val unbound = prefs.current()
        assertFalse(unbound.isBound)
        assertNull(unbound.boundAddress)
        assertNull(unbound.preferredTransport)
        // User's manual paper size & density survive unbind
        assertEquals(50, unbound.lastManualSpec.widthMm)
        assertEquals(4, unbound.densityPreset)
    }

    @Test
    fun beanRestingDaysHandlesPastPresentAndFutureRoastDates() {
        val today = LocalDate.of(2026, 12, 16)
        assertEquals(14L, BeanJarLabelModel.computeRestingDays(LocalDate.of(2026, 12, 2), today))
        assertEquals(0L, BeanJarLabelModel.computeRestingDays(today, today))
        assertNull(BeanJarLabelModel.computeRestingDays(LocalDate.of(2026, 12, 20), today))
        assertNull(BeanJarLabelModel.computeRestingDays(null, today))
    }

    @Test
    fun hardwareDensityPresetMappingRoundtrips() {
        for (preset in 1..4) {
            val hw = PrintJobConfig.hardwareDensityForPreset(preset)
            assertEquals(preset, PrintJobConfig.presetForHardwareDensity(hw))
        }
    }
}
