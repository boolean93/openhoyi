package io.openhoyi.session

import org.junit.Assert.*
import org.junit.Test

class CoffeeAlarmPolicyTest {
    @Test fun everyWireCombinationAllowsOnlyNoAlarmOrTailWaterAlone() {
        for (bits in 0..0xFFFF) {
            assertEquals("alarm 0x${bits.toString(16)}", bits == 0 || bits == 0x4000,
                CoffeeAlarmPolicy.permitsNewControl(bits))
        }
    }

    @Test fun firstFaultFollowsLegacyPriorityAndUnknownHighBitBlocks() {
        assertNull(CoffeeAlarmPolicy.firstBlockingBit(0))
        assertNull(CoffeeAlarmPolicy.firstBlockingBit(0x4000))
        for (bit in 0..15) {
            if (bit == 14) continue
            assertEquals(bit, CoffeeAlarmPolicy.firstBlockingBit((1 shl bit) or 0x4000))
        }
        assertEquals(15, CoffeeAlarmPolicy.firstBlockingBit(0xC000))
        assertEquals(0, CoffeeAlarmPolicy.firstBlockingBit(0xFFFF))
        assertEquals(9, CoffeeAlarmPolicy.firstBlockingBit(0xC200))
    }

    @Test fun catalogCoversAll16BitsAndMatchesBlockingPolicy() {
        assertEquals(16, CoffeeAlarmCatalog.entries.size)
        assertEquals((0..15).toList(), CoffeeAlarmCatalog.entries.map { it.bit })
        assertEquals(
            listOf("C1", "C2", "C3", "C4", "C5", "C6", "C7", "C8", "C9", "C10", "C11", "C12", "C13", "C14", "C16", "bit15"),
            CoffeeAlarmCatalog.entries.map { it.code },
        )

        for (desc in CoffeeAlarmCatalog.entries) {
            assertEquals(desc.bit != 14, desc.blocking)
            assertEquals(
                if (desc.bit == 14) CoffeeAlarmSeverity.WARNING else CoffeeAlarmSeverity.BLOCKING,
                desc.severity,
            )
            assertEquals(!desc.blocking, CoffeeAlarmPolicy.permitsNewControl(desc.mask))
        }

        // Empty
        assertTrue(CoffeeAlarmCatalog.decode(0).isEmpty())

        // C11 (1024)
        val c11 = CoffeeAlarmCatalog.decode(1024).single()
        assertEquals(10, c11.bit)
        assertEquals(1024, c11.mask)
        assertEquals("C11", c11.code)
        assertTrue(c11.blocking)
        assertEquals(CoffeeAlarmSeverity.BLOCKING, c11.severity)
        assertEquals("Water tank empty", c11.message)
        assertEquals("水箱缺水", c11.localizedMessage)

        // C14 (8192)
        val c14 = CoffeeAlarmCatalog.decode(8192).single()
        assertEquals(13, c14.bit)
        assertEquals("C14", c14.code)
        assertTrue(c14.blocking)
        assertEquals("蒸汽/热水拨杆误触发；推回 OFF 档", c14.localizedMessage)

        // C11 + C14 (9216)
        val combo = CoffeeAlarmCatalog.decode(9216)
        assertEquals(listOf("C11", "C14"), combo.map { it.code })
        assertTrue(combo.all { it.blocking })

        // C16 (16384) non-blocking warning
        val c16 = CoffeeAlarmCatalog.decode(16384).single()
        assertEquals(14, c16.bit)
        assertEquals("C16", c16.code)
        assertFalse(c16.blocking)
        assertEquals(CoffeeAlarmSeverity.WARNING, c16.severity)
        assertEquals("水箱液位预警（尾水允许中）", c16.localizedMessage)

        // bit15 (32768) unknown blocking with formatted raw hex
        val bit15 = CoffeeAlarmCatalog.decode(32768).single()
        assertEquals(15, bit15.bit)
        assertEquals("bit15", bit15.code)
        assertTrue(bit15.blocking)
        assertEquals(CoffeeAlarmSeverity.BLOCKING, bit15.severity)
        assertEquals("Unknown alarm bit 15 (raw 0x8000)", bit15.message)
        assertEquals("未知告警位 15（原始 0x8000）", bit15.localizedMessage)
    }
}
