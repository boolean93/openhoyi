package io.openhoyi.mobile

import io.openhoyi.bean.InventoryEvent
import io.openhoyi.bean.InventoryEventKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BeanLedgerReasonFormatterTest {

    private val zhLabels = BeanLedgerReasonFormatter.Labels(
        physicalLever = "物理拨杆",
        leverSuffix = " · 拨杆",
        genericConsume = "萃取消耗",
    )

    private val enLabels = BeanLedgerReasonFormatter.Labels(
        physicalLever = "Physical lever",
        leverSuffix = " · Lever",
        genericConsume = "Brewed",
    )

    private fun consumeEvent(eventId: String) = InventoryEvent(
        eventId = eventId,
        batchId = "b-1",
        deltaMg = -18_000L,
        balanceMg = 232_000L,
        kind = InventoryEventKind.CONSUME,
        reason = null,
        occurredAtEpochMs = 1_766_000_000_000L,
    )

    @Test
    fun adjustAndAddKeepExistingReasonOrDash() {
        val adjust = InventoryEvent("adj-1", "b-1", 18_000L, 250_000L, InventoryEventKind.ADJUST, "撤销误关联萃取", 1L)
        assertEquals(
            BeanLedgerReasonFormatter.Formatted("撤销误关联萃取", null),
            BeanLedgerReasonFormatter.format(adjust, { null }, { null }, zhLabels),
        )

        val add = InventoryEvent("add-1", "b-1", 250_000L, 250_000L, InventoryEventKind.ADD, null, 1L)
        assertEquals(
            BeanLedgerReasonFormatter.Formatted("—", null),
            BeanLedgerReasonFormatter.format(add, { null }, { null }, zhLabels),
        )
    }

    @Test
    fun formatsAppCurveConsumeWithoutRedundantAppPrefix() {
        val ev = consumeEvent("shot-dose:s-app-1")
        val origin = BeanLedgerReasonFormatter.ShotOrigin(
            curveId = "factory-v3-001",
            slot = 7,
            reason = "MACHINE_IDLE",
        )
        val formatted = BeanLedgerReasonFormatter.format(
            event = ev,
            lookupShot = { if (it == "s-app-1") origin else null },
            resolveCurveName = { if (it == "factory-v3-001") "Espresso深烘" else null },
            labels = zhLabels,
        )
        assertEquals("Espresso深烘", formatted.primary)
        assertNull(formatted.suffix)
        assertEquals("Espresso深烘", formatted.fullText)
    }

    @Test
    fun formatsRightLeverNamedCurveWithPreservedTailSuffix() {
        val ev = consumeEvent("shot-dose:s-lever-named")
        val origin = BeanLedgerReasonFormatter.ShotOrigin(
            curveId = "factory-v3-001",
            slot = ShotHistory.RIGHT_LEVER_SLOT,
            reason = "目标液重停机",
        )
        val zh = BeanLedgerReasonFormatter.format(
            event = ev,
            lookupShot = { if (it == "s-lever-named") origin else null },
            resolveCurveName = { "Espresso深烘" },
            labels = zhLabels,
        )
        assertEquals("Espresso深烘", zh.primary)
        assertEquals(" · 拨杆", zh.suffix)
        assertEquals("Espresso深烘 · 拨杆", zh.fullText)

        val en = BeanLedgerReasonFormatter.format(
            event = ev,
            lookupShot = { if (it == "s-lever-named") origin else null },
            resolveCurveName = { "Dark Espresso" },
            labels = enLabels,
        )
        assertEquals("Dark Espresso", en.primary)
        assertEquals(" · Lever", en.suffix)
        assertEquals("Dark Espresso · Lever", en.fullText)
    }

    @Test
    fun backfillsTrimmedLegacyRightLeverRecordViaPassiveReasonHeuristic() {
        val ev = consumeEvent("shot-dose:s-old-right")
        val legacyTrimmed = BeanLedgerReasonFormatter.ShotOrigin(
            curveId = "draft-1234",
            slot = null,
            reason = "机器待机回报",
        )
        val formatted = BeanLedgerReasonFormatter.format(
            event = ev,
            lookupShot = { if (it == "s-old-right") legacyTrimmed else null },
            resolveCurveName = { if (it == "draft-1234") "粕谷哲十段萃" else null },
            labels = zhLabels,
        )
        assertEquals("粕谷哲十段萃", formatted.primary)
        assertEquals(" · 拨杆", formatted.suffix)
    }

    @Test
    fun formatsLeftManualAndUnnamedRightLeverAsPhysicalLever() {
        val manualEv = consumeEvent("shot-dose:s-manual")
        val manualOrigin = BeanLedgerReasonFormatter.ShotOrigin(ShotHistory.MANUAL_CURVE_ID, slot = 6, reason = "机器待机回报")
        assertEquals(
            BeanLedgerReasonFormatter.Formatted("物理拨杆", null),
            BeanLedgerReasonFormatter.format(manualEv, { manualOrigin }, { null }, zhLabels),
        )

        val autoEv = consumeEvent("shot-dose:s-lever-auto")
        val autoOrigin = BeanLedgerReasonFormatter.ShotOrigin(ShotHistory.LEVER_AUTO_CURVE_ID, slot = 9, reason = "机器待机回报")
        assertEquals(
            BeanLedgerReasonFormatter.Formatted("物理拨杆", null),
            BeanLedgerReasonFormatter.format(autoEv, { autoOrigin }, { null }, zhLabels),
        )
    }

    @Test
    fun fallsBackToGenericConsumeForMissingShotOrLegacyPreDeductedUuid() {
        assertEquals(
            BeanLedgerReasonFormatter.Formatted("萃取消耗", null),
            BeanLedgerReasonFormatter.format(consumeEvent("shot-dose:deleted-shot"), { null }, { null }, zhLabels),
        )
        assertEquals(
            BeanLedgerReasonFormatter.Formatted("萃取消耗", null),
            BeanLedgerReasonFormatter.format(consumeEvent("legacy-uuid-1234"), { null }, { null }, zhLabels),
        )
    }
}
