package com.openhoyi.sync.protocol;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class SyncMatcherTest {

    @Test
    public void normalizeNameAndFlavorBridgingWork() {
        assertEquals("埃塞班莎soe", SyncMatcher.normalizeName(" 埃塞 · 班莎 - ＳＯＥ "));
        assertEquals("dukesblend", SyncMatcher.normalizeName("Dukes_Blend / "));

        List<String> notes = SyncMatcher.splitFlavorNotes("草莓、柑橘，红茶;白桃\n蜂蜜");
        assertEquals(Arrays.asList("草莓", "柑橘", "红茶", "白桃", "蜂蜜"), notes);
        assertEquals("草莓 · 柑橘 · 红茶 · 白桃 · 蜂蜜", SyncMatcher.joinFlavorForOpenHoyi(notes, 300));
        assertEquals("草莓 · 柑橘", SyncMatcher.joinFlavorForOpenHoyi(notes, 7));
        assertEquals("草莓、柑橘、红茶、白桃、蜂蜜", SyncMatcher.joinFlavorForBeanShelf(notes));
    }

    @Test
    public void existingBeanAutoClaimingRespectsRoastDateAndExclusivity() {
        SyncDtos.UnlinkedCellarBean c1 = new SyncDtos.UnlinkedCellarBean();
        c1.externalBeanId = "1001";
        c1.name = "埃塞-班莎 日晒";
        c1.roastDateIso = "2026-12-01";
        c1.initialMg = 250_000L;
        c1.balanceMg = 160_000L;
        c1.status = SyncProtocol.STATUS_STOCK;

        SyncDtos.UnlinkedCellarBean c2 = new SyncDtos.UnlinkedCellarBean();
        c2.externalBeanId = "1002";
        c2.name = "在途瑰夏";
        c2.roastDateIso = "2026-12-10";
        c2.initialMg = 100_000L;
        c2.balanceMg = 100_000L;
        c2.status = SyncProtocol.STATUS_TRANSIT;

        SyncDtos.UnlinkedCellarBean c3 = new SyncDtos.UnlinkedCellarBean();
        c3.externalBeanId = "1003";
        c3.name = "Dukes Blend";
        c3.roastDateIso = "";
        c3.initialMg = 500_000L;
        c3.balanceMg = 400_000L;
        c3.status = SyncProtocol.STATUS_CHILLED;

        SyncDtos.ServerBeanSummary s1Old = new SyncDtos.ServerBeanSummary();
        s1Old.localBeanId = "b-1";
        s1Old.localBatchId = "batch-1-archived";
        s1Old.name = "埃塞 班莎 日晒";
        s1Old.roastDateIso = "2026-12-01";
        s1Old.initialMg = 250_000L;
        s1Old.balanceMg = 160_000L;
        s1Old.archived = true;

        SyncDtos.ServerBeanSummary s1Active = new SyncDtos.ServerBeanSummary();
        s1Active.localBeanId = "b-1";
        s1Active.localBatchId = "batch-1-active";
        s1Active.name = "埃塞 · 班莎 日晒";
        s1Active.roastDateIso = "2026-12-02"; // +1 day timezone boundary
        s1Active.initialMg = 250_000L;
        s1Active.balanceMg = 180_000L;
        s1Active.archived = false;

        SyncDtos.ServerBeanSummary s2Transit = new SyncDtos.ServerBeanSummary();
        s2Transit.localBeanId = "b-2";
        s2Transit.localBatchId = "batch-2";
        s2Transit.name = "在途瑰夏";
        s2Transit.roastDateIso = "2026-12-10";
        s2Transit.initialMg = 100_000L;
        s2Transit.balanceMg = 100_000L;

        SyncDtos.ServerBeanSummary s3NoDate = new SyncDtos.ServerBeanSummary();
        s3NoDate.localBeanId = "b-3";
        s3NoDate.localBatchId = "batch-3";
        s3NoDate.name = "dukes_blend";
        s3NoDate.roastDateIso = "";
        s3NoDate.initialMg = 503_000L; // within 5g tolerance
        s3NoDate.balanceMg = 400_000L;

        List<SyncMatcher.MatchPair> pairs = SyncMatcher.matchExistingBeans(
            Arrays.asList(c1, c2, c3),
            Arrays.asList(s1Old, s1Active, s2Transit, s3NoDate)
        );
        assertEquals(2, pairs.size());
        assertEquals("1001", pairs.get(0).cellarBean.externalBeanId);
        // Active batch beats archived batch even when +1 day vs 0 day
        assertEquals("batch-1-active", pairs.get(0).serverBean.localBatchId);
        assertEquals("1003", pairs.get(1).cellarBean.externalBeanId);
        assertEquals("batch-3", pairs.get(1).serverBean.localBatchId);
    }

    @Test
    public void fieldLevelLwwMergesIndependentlyAndPreservesUnsetRoastLevel() {
        SyncDtos.BeanSnapshotDto local = new SyncDtos.BeanSnapshotDto();
        local.linkId = "bs:1001";
        local.localBeanId = "local-b1";
        local.localBatchId = "local-batch-1";
        local.name = "埃塞 班莎";
        local.defaultDoseMg = 19_000L;
        local.roastLevel = ""; // explicitly unset
        local.flavorNotes = Collections.singletonList("柑橘");
        local.defaultCurveName = "经典 9 bar";
        local.lastGrind = "DF64 12.5";
        local.openedOnIso = "2026-12-10";
        local.storageStatus = SyncProtocol.STATUS_STOCK;
        local.fieldUpdatedAtMs.put("defaultDoseMg", 2000L);
        local.fieldUpdatedAtMs.put("flavorNotes", 1000L);

        SyncDtos.BeanSnapshotDto remote = new SyncDtos.BeanSnapshotDto();
        remote.linkId = "bs:1001";
        remote.externalBeanId = "1001";
        remote.name = "埃塞 班莎";
        remote.roaster = "治光师";
        remote.defaultDoseMg = 18_000L;
        remote.roastLevel = ""; // also unset -> must remain "" and NEVER become "浅烘"
        remote.flavorNotes = Arrays.asList("草莓", "红茶");
        remote.storageStatus = SyncProtocol.STATUS_DONE;
        remote.archived = true;
        remote.fieldUpdatedAtMs.put("defaultDoseMg", 1000L);
        remote.fieldUpdatedAtMs.put("flavorNotes", 3000L);
        remote.fieldUpdatedAtMs.put("roaster", 3000L);
        remote.fieldUpdatedAtMs.put("storageStatus", 3000L);

        SyncMatcher.BeanMergeResult res = SyncMatcher.mergeBeanFieldsLww(local, remote);
        assertTrue(res.localChanged);
        assertTrue(res.remoteChanged);

        // Local newer defaultDoseMg wins
        assertEquals(Long.valueOf(19_000L), res.merged.defaultDoseMg);
        // Remote newer flavorNotes, roaster, storageStatus win
        assertEquals(Arrays.asList("草莓", "红茶"), res.merged.flavorNotes);
        assertEquals("治光师", res.merged.roaster);
        assertEquals(SyncProtocol.STATUS_DONE, res.merged.storageStatus);
        assertTrue(res.merged.archived);
        // Unset roastLevel remains empty
        assertEquals("", res.merged.roastLevel);
        // OpenHOYI-only fields preserved
        assertEquals("经典 9 bar", res.merged.defaultCurveName);
        assertEquals("DF64 12.5", res.merged.lastGrind);
        assertEquals("2026-12-10", res.merged.openedOnIso);
    }

    @Test
    public void balanceConvergenceAppliesPositiveFirstAndClampsConcurrentUnderflow() {
        // Case 1: Positive restock arrives out-of-order after negative consume -> positive-first avoids clamp
        SyncDtos.LedgerEventDto neg = new SyncDtos.LedgerEventDto();
        neg.eventId = "cellar-log:1";
        neg.linkId = "bs:1";
        neg.deltaMg = -15_000L;
        neg.occurredAtMs = 1000L;

        SyncDtos.LedgerEventDto pos = new SyncDtos.LedgerEventDto();
        pos.eventId = "cellar-log:2";
        pos.linkId = "bs:1";
        pos.deltaMg = 20_000L;
        pos.occurredAtMs = 2000L;

        SyncMatcher.ConvergencePlan plan1 = SyncMatcher.planBalanceConvergence(5_000L, Arrays.asList(neg, pos));
        assertTrue(plan1.warnings.isEmpty());
        assertEquals(2, plan1.steps.size());
        assertEquals("cellar-log:2", plan1.steps.get(0).eventId);
        assertEquals("cellar-log:1", plan1.steps.get(1).eventId);
        assertEquals(10_000L, plan1.finalBalanceMg);

        // Case 2: True concurrent depletion (local 2g left, remote -15g) -> emits floor clamp +13g then -15g -> 0g
        SyncDtos.LedgerEventDto overdraw = new SyncDtos.LedgerEventDto();
        overdraw.eventId = "cellar-log:99";
        overdraw.linkId = "bs:1";
        overdraw.deltaMg = -15_000L;
        overdraw.occurredAtMs = 3000L;
        overdraw.reason = "手冲 V60";

        SyncMatcher.ConvergencePlan plan2 = SyncMatcher.planBalanceConvergence(2_000L, Collections.singletonList(overdraw));
        assertEquals(1, plan2.warnings.size());
        assertEquals(SyncProtocol.WARN_BALANCE_FLOOR_CLAMPED, plan2.warnings.get(0).code);
        assertEquals(2, plan2.steps.size());
        assertTrue(plan2.steps.get(0).isFloorClamp);
        assertEquals("sync-floor-clamp:cellar-log:99", plan2.steps.get(0).eventId);
        assertEquals(13_000L, plan2.steps.get(0).deltaMg);
        assertFalse(plan2.steps.get(1).isFloorClamp);
        assertEquals("cellar-log:99", plan2.steps.get(1).eventId);
        assertEquals(-15_000L, plan2.steps.get(1).deltaMg);
        assertEquals(0L, plan2.finalBalanceMg);

        // Case 3: Whitespace-only reason falls back to non-blank default label (prevents BeanInventory HTTP 400)
        SyncDtos.LedgerEventDto blankReason = new SyncDtos.LedgerEventDto();
        blankReason.eventId = "cellar-revert:100";
        blankReason.linkId = "bs:1";
        blankReason.kind = SyncProtocol.LEDGER_KIND_REFUND;
        blankReason.deltaMg = 18_000L;
        blankReason.occurredAtMs = 4000L;
        blankReason.reason = "   \t  ";

        SyncMatcher.ConvergencePlan plan3 = SyncMatcher.planBalanceConvergence(0L, Collections.singletonList(blankReason));
        assertEquals(1, plan3.steps.size());
        assertEquals("来自豆仓同步流水", plan3.steps.get(0).reason);
        assertEquals(18_000L, plan3.finalBalanceMg);
        assertTrue(SyncProtocol.isInternalSyncEventId("cellar-revert:100"));
        assertTrue(SyncProtocol.isInternalSyncEventId("brew-delete:100"));
        assertTrue(SyncProtocol.isClientRefundLedgerEvent("cellar-revert:100", SyncProtocol.LEDGER_KIND_ADJUST, 18_000L));
        assertTrue(SyncProtocol.isClientRefundLedgerEvent("cellar-log:refund-1", SyncProtocol.LEDGER_KIND_ADJUST, 18_000L));
        assertTrue(SyncProtocol.isClientRefundLedgerEvent("custom:1", SyncProtocol.LEDGER_KIND_REFUND, 18_000L));
        assertFalse(SyncProtocol.isClientRefundLedgerEvent("cellar-log:in-245", SyncProtocol.LEDGER_KIND_ADJUST, 250_000L));
        assertFalse(SyncProtocol.isClientRefundLedgerEvent("cellar-revert:100", SyncProtocol.LEDGER_KIND_REFUND, -18_000L));
    }
}
