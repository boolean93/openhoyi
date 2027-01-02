package com.openhoyi.sync.engine;

import static org.junit.Assert.*;

import com.openhoyi.sync.protocol.SyncDtos;
import com.openhoyi.sync.protocol.SyncMatcher;
import com.openhoyi.sync.protocol.SyncProtocol;
import com.openhoyi.sync.protocol.SyncSigner;
import com.openhoyi.sync.transport.TinyHttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SyncLoopbackE2ETest {
    private AtomicLong fakeClock;
    private FakeServerDelegate serverDelegate;
    private SyncServerHost serverHost;
    private int port;

    @Before
    public void setUp() throws Exception {
        fakeClock = new AtomicLong(1_766_218_000_000L);
        serverDelegate = new FakeServerDelegate();
        serverHost = new SyncServerHost(serverDelegate, new SyncServerHost.Clock() {
            @Override
            public long nowMs() {
                return fakeClock.get();
            }
        });
        port = serverHost.start(0, true);
        assertTrue(serverHost.isRunning());
        assertTrue(port > 0);
    }

    @After
    public void tearDown() {
        serverHost.stop();
        assertFalse(serverHost.isRunning());
    }

    @Test
    public void helloAndInteractivePairingAndOneTimeTokenDeliveryWork() throws Exception {
        SyncClientEngine client = new SyncClientEngine(new TinyHttpClient(), new SyncServerHost.Clock() {
            @Override
            public long nowMs() {
                return fakeClock.get();
            }
        });

        SyncDtos.HelloResponse hello = client.probeHello("127.0.0.1", port, "bs-cli-1");
        assertEquals(SyncProtocol.PROTOCOL_VERSION, hello.protocolVersion);
        assertEquals("hoyi-srv-test", hello.serverId);
        assertEquals(SyncProtocol.APP_ID_OPENHOYI, hello.serverAppId);
        assertFalse(hello.pairedWithClient);

        SyncDtos.PairRequest req = new SyncDtos.PairRequest();
        req.clientId = "bs-cli-1";
        req.clientAppId = SyncProtocol.APP_ID_BEANSHELF;
        req.clientVersionName = "5.64.27";
        req.clientDeviceName = "Pixel 9";

        SyncDtos.PairResponse p1 = client.requestPairing("127.0.0.1", port, req);
        assertEquals(SyncProtocol.PAIR_STATUS_PENDING, p1.status);
        assertNull(p1.authToken);
        assertEquals(1, serverHost.getPendingPairRequests().size());

        SyncDtos.PairResponse pollPending = client.pollPairing("127.0.0.1", port, "bs-cli-1", p1.pairSessionId);
        assertEquals(SyncProtocol.PAIR_STATUS_PENDING, pollPending.status);
        assertNull(pollPending.authToken);

        SyncServerHost.PairedClientInfo approved = serverHost.approvePairing(p1.pairSessionId);
        assertNotNull(approved);
        assertEquals(0, serverHost.getPendingPairRequests().size());

        // First poll delivers authToken once
        SyncDtos.PairResponse pollApproved = client.pollPairing("127.0.0.1", port, "bs-cli-1", p1.pairSessionId);
        assertEquals(SyncProtocol.PAIR_STATUS_APPROVED, pollApproved.status);
        assertEquals(approved.authToken, pollApproved.authToken);

        // Second poll must NOT re-expose authToken
        SyncDtos.PairResponse pollSecond = client.pollPairing("127.0.0.1", port, "bs-cli-1", p1.pairSessionId);
        assertEquals(SyncProtocol.PAIR_STATUS_APPROVED, pollSecond.status);
        assertNull(pollSecond.authToken);

        SyncDtos.HelloResponse helloAfter = client.probeHello("127.0.0.1", port, "bs-cli-1");
        assertTrue(helloAfter.pairedWithClient);
    }

    @Test
    public void pinExpiryAndFiveFailureLockoutAndAuthGuardsWork() throws Exception {
        SyncClientEngine client = new SyncClientEngine(new TinyHttpClient(), new SyncServerHost.Clock() {
            @Override
            public long nowMs() {
                return fakeClock.get();
            }
        });

        SyncServerHost.ActivePinInfo pinInfo = serverHost.rotatePin();
        // Advance past 60s TTL -> PIN expired
        fakeClock.addAndGet(61_000L);
        SyncDtos.PairRequest expiredReq = new SyncDtos.PairRequest();
        expiredReq.clientId = "bs-cli-pin";
        expiredReq.pin = pinInfo.pin;
        SyncDtos.PairResponse expiredResp = client.requestPairing("127.0.0.1", port, expiredReq);
        assertEquals(SyncProtocol.PAIR_STATUS_REJECTED, expiredResp.status);

        // Fresh PIN: 4 more wrong attempts -> 5th failure triggers 5-min lockout (RATE_LIMITED)
        SyncServerHost.ActivePinInfo freshPin = serverHost.rotatePin();
        for (int i = 0; i < 3; i++) {
            SyncDtos.PairRequest bad = new SyncDtos.PairRequest();
            bad.clientId = "bs-cli-pin";
            bad.pin = "000000".equals(freshPin.pin) ? "111111" : "000000";
            assertEquals(SyncProtocol.PAIR_STATUS_REJECTED, client.requestPairing("127.0.0.1", port, bad).status);
        }
        SyncDtos.PairRequest fifthBad = new SyncDtos.PairRequest();
        fifthBad.clientId = "bs-cli-pin";
        fifthBad.pin = "000000".equals(freshPin.pin) ? "111111" : "000000";
        SyncDtos.PairResponse locked = client.requestPairing("127.0.0.1", port, fifthBad);
        assertEquals(SyncProtocol.PAIR_STATUS_RATE_LIMITED, locked.status);
        assertTrue(locked.retryAfterSeconds > 0);

        // Even correct PIN is rejected while locked
        SyncDtos.PairRequest duringLock = new SyncDtos.PairRequest();
        duringLock.clientId = "bs-cli-pin";
        duringLock.pin = freshPin.pin;
        assertEquals(SyncProtocol.PAIR_STATUS_RATE_LIMITED, client.requestPairing("127.0.0.1", port, duringLock).status);

        // Advance 5 minutes -> lockout clears, new PIN succeeds
        fakeClock.addAndGet(SyncProtocol.PAIR_LOCKOUT_MS + 1000L);
        SyncServerHost.ActivePinInfo unlockedPin = serverHost.rotatePin();
        SyncDtos.PairRequest okReq = new SyncDtos.PairRequest();
        okReq.clientId = "bs-cli-pin";
        okReq.pin = unlockedPin.pin;
        SyncDtos.PairResponse okResp = client.requestPairing("127.0.0.1", port, okReq);
        assertEquals(SyncProtocol.PAIR_STATUS_APPROVED, okResp.status);
        assertNotNull(okResp.authToken);

        // Verify clock skew and nonce replay rejection on /v1/sync/session/begin
        TinyHttpClient raw = new TinyHttpClient();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String nonce = SyncSigner.generateNonceHex();
        long skewedTs = fakeClock.get() + 400_000L;
        Map<String, String> skewedHeaders = new LinkedHashMap<String, String>();
        skewedHeaders.put(SyncProtocol.HEADER_CLIENT_ID, "bs-cli-pin");
        skewedHeaders.put(SyncProtocol.HEADER_TIMESTAMP_MS, String.valueOf(skewedTs));
        skewedHeaders.put(SyncProtocol.HEADER_NONCE, nonce);
        skewedHeaders.put(SyncProtocol.HEADER_SIGNATURE,
            SyncSigner.signRequest(okResp.authToken, "POST", SyncProtocol.PATH_SESSION_BEGIN, skewedTs, nonce, body));
        TinyHttpClient.Response skewResp = raw.postJson("127.0.0.1", port, SyncProtocol.PATH_SESSION_BEGIN, body, skewedHeaders);
        assertEquals(401, skewResp.status);
        assertEquals(SyncProtocol.ERR_CLOCK_SKEW, new JSONObject(skewResp.body).getString("errorCode"));

        // Valid request once, then exact replay rejected with REPLAY_NONCE
        long validTs = fakeClock.get();
        Map<String, String> validHeaders = new LinkedHashMap<String, String>();
        validHeaders.put(SyncProtocol.HEADER_CLIENT_ID, "bs-cli-pin");
        validHeaders.put(SyncProtocol.HEADER_TIMESTAMP_MS, String.valueOf(validTs));
        validHeaders.put(SyncProtocol.HEADER_NONCE, nonce);
        validHeaders.put(SyncProtocol.HEADER_SIGNATURE,
            SyncSigner.signRequest(okResp.authToken, "POST", SyncProtocol.PATH_SESSION_BEGIN, validTs, nonce, body));
        assertEquals(200, raw.postJson("127.0.0.1", port, SyncProtocol.PATH_SESSION_BEGIN, body, validHeaders).status);
        TinyHttpClient.Response replayResp = raw.postJson("127.0.0.1", port, SyncProtocol.PATH_SESSION_BEGIN, body, validHeaders);
        assertEquals(401, replayResp.status);
        assertEquals(SyncProtocol.ERR_REPLAY_NONCE, new JSONObject(replayResp.body).getString("errorCode"));
    }

    @Test
    public void fullFiveStepLoopbackHandshakeReconcilesMergesAndCommits() throws Exception {
        // Pair via PIN
        SyncClientEngine client = new SyncClientEngine(new TinyHttpClient(), new SyncServerHost.Clock() {
            @Override
            public long nowMs() {
                return fakeClock.get();
            }
        });
        String pin = serverHost.rotatePin().pin;
        SyncDtos.PairRequest pairReq = new SyncDtos.PairRequest();
        pairReq.clientId = "bs-cli-e2e";
        pairReq.clientAppId = SyncProtocol.APP_ID_BEANSHELF;
        pairReq.clientDeviceName = "iPhone 16";
        pairReq.pin = pin;
        String authToken = client.requestPairing("127.0.0.1", port, pairReq).authToken;
        assertNotNull(authToken);

        FakeClientDelegate clientDelegate = new FakeClientDelegate();
        SyncClientEngine.SyncReport report = client.runFullSync("127.0.0.1", port, "bs-cli-e2e", authToken, clientDelegate);

        assertEquals(1, report.reconciledLinks);
        assertEquals(1, report.mergedBeansApplied);
        assertEquals(1, report.newBeansFromServer);
        assertEquals(1, report.clientLedgerEventsAcked);
        // Shot-bound CONSUME event is excluded from ledger apply and handled in brews step
        assertEquals(1, report.serverLedgerEventsApplied);
        assertEquals(1, report.newBrewsApplied);
        assertEquals(1, report.revertedShotsApplied);
        assertEquals(1, report.serverNoteUpdatesApplied);
        assertEquals(10L, report.committedEventSeq);
        assertEquals(20L, report.committedBrewSeq);
        assertEquals(10L, clientDelegate.committedEventSeq);
        assertEquals(20L, clientDelegate.committedBrewSeq);
        assertEquals("shot-revert-1", clientDelegate.appliedReverts.get(0).shotId);
        assertEquals(Collections.singletonList("shot-1"), serverDelegate.ackedShotIds);
        assertEquals(Collections.singletonList("shot-revert-1"), serverDelegate.ackedRevertShotIds);
        assertEquals(Long.valueOf(0L), clientDelegate.appliedBrews.get(0).deductedDoseMg);
        assertTrue(clientDelegate.appliedBrews.get(0).historicalBackfill);
        assertTrue(clientDelegate.appliedBrews.get(0).stockAlreadySettled);
        assertEquals(Integer.valueOf(5), serverDelegate.receivedClientNotes.get(0).rating);
        assertEquals(1, report.clientRevertedShotsAcked);
        assertEquals(1, serverDelegate.receivedClientReverts.size());
        assertEquals("shot-client-del-1", serverDelegate.receivedClientReverts.get(0).shotId);
        assertEquals(Collections.singletonList("shot-client-del-1"), clientDelegate.ackedClientReverts);
        assertTrue(client.probeHello("127.0.0.1", port, "bs-cli-e2e").capabilities.contains(SyncProtocol.CAP_CLIENT_BREW_REVERT_V1));
    }

    @Test
    public void legacyClientWithoutClientRevertedShotsRemainsFullyCompatible() throws Exception {
        // Verify JSON without clientRevertedShots / appliedClientRevertShotIds parses cleanly to empty lists
        JSONObject legacyReqJson = new JSONObject()
            .put("peerId", "legacy-cli")
            .put("sinceBrewSeq", 3L)
            .put("clientNoteUpdates", new org.json.JSONArray());
        SyncDtos.SyncBrewsRequest parsedReq = SyncDtos.syncBrewsReqFromJson(legacyReqJson);
        assertTrue(parsedReq.clientRevertedShots.isEmpty());

        JSONObject legacyRespJson = new JSONObject()
            .put("brewSeq", 4L)
            .put("brews", new org.json.JSONArray())
            .put("revertedShots", new org.json.JSONArray())
            .put("noteUpdatesFromServer", new org.json.JSONArray());
        SyncDtos.SyncBrewsResponse parsedResp = SyncDtos.syncBrewsRespFromJson(legacyRespJson);
        assertTrue(parsedResp.appliedClientRevertShotIds.isEmpty());
    }

    private static final class FakeServerDelegate implements SyncServerHost.SyncServerDelegate {
        final Map<String, String> tokens = new HashMap<String, String>();
        final List<SyncDtos.BrewNoteUpdateDto> receivedClientNotes = new ArrayList<SyncDtos.BrewNoteUpdateDto>();
        final List<SyncDtos.RevertedShotDto> receivedClientReverts = new ArrayList<SyncDtos.RevertedShotDto>();
        final List<String> ackedShotIds = new ArrayList<String>();
        final List<String> ackedRevertShotIds = new ArrayList<String>();

        @Override public String getServerId() { return "hoyi-srv-test"; }
        @Override public String getServerAppId() { return SyncProtocol.APP_ID_OPENHOYI; }
        @Override public String getServerBuildType() { return "release"; }
        @Override public String getServerVersionName() { return "0.2.0-test"; }
        @Override public String getDeviceName() { return "Test Pad"; }
        @Override public String getAuthToken(String clientId) { return tokens.get(clientId); }
        @Override public void savePairedClient(SyncServerHost.PairedClientInfo info) { tokens.put(info.clientId, info.authToken); }
        @Override public void onPendingPairRequestsChanged(List<SyncServerHost.PendingPairRequest> pending) {}
        @Override public void onClientPaired(SyncServerHost.PairedClientInfo info) {}

        @Override
        public SyncDtos.SessionBeginResponse beginSession(String clientId, SyncDtos.SessionBeginRequest request) {
            SyncDtos.SessionBeginResponse r = new SyncDtos.SessionBeginResponse();
            r.sessionId = "sess-1";
            r.serverTimeMs = 1_766_218_000_000L;
            r.isInitialLink = true;
            return r;
        }

        @Override
        public SyncDtos.ReconcileLinksResponse reconcileLinks(String clientId, SyncDtos.ReconcileLinksRequest request) {
            SyncDtos.ReconcileLinksResponse r = new SyncDtos.ReconcileLinksResponse();
            SyncDtos.MatchedLink m = new SyncDtos.MatchedLink();
            m.linkId = "bs:1001";
            m.externalBeanId = "1001";
            m.localBeanId = "local-b1";
            m.localBatchId = "local-batch-1";
            m.reconcileEventId = SyncProtocol.reconcileEventId("bs:1001");
            m.reconcileDeltaMg = -10_000L;
            m.alignedBalanceMg = 160_000L;
            r.matchedLinks.add(m);
            return r;
        }

        @Override
        public SyncDtos.SyncBeansResponse syncBeans(String clientId, SyncDtos.SyncBeansRequest request) {
            SyncDtos.SyncBeansResponse r = new SyncDtos.SyncBeansResponse();
            r.mergedBeans.add(request.beans.get(0));
            SyncDtos.BeanSnapshotDto fromServer = new SyncDtos.BeanSnapshotDto();
            fromServer.linkId = "hy:batch-server-only";
            fromServer.name = "服务器本地豆";
            fromServer.initialMg = 200_000L;
            fromServer.balanceMg = 180_000L;
            r.newFromServer.add(fromServer);
            return r;
        }

        @Override
        public SyncDtos.SyncLedgerResponse syncLedger(String clientId, SyncDtos.SyncLedgerRequest request) {
            SyncDtos.SyncLedgerResponse r = new SyncDtos.SyncLedgerResponse();
            r.serverEventSeq = 10L;
            for (SyncDtos.LedgerEventDto e : request.clientEvents) {
                r.appliedClientEventIds.add(e.eventId);
            }
            SyncDtos.LedgerEventDto shotEv = new SyncDtos.LedgerEventDto();
            shotEv.eventId = "shot-dose:shot-1";
            shotEv.linkId = "bs:1001";
            shotEv.kind = SyncProtocol.LEDGER_KIND_CONSUME;
            shotEv.deltaMg = -18_000L;
            shotEv.shotId = "shot-1";
            r.serverEvents.add(shotEv);

            SyncDtos.LedgerEventDto manualAdj = new SyncDtos.LedgerEventDto();
            manualAdj.eventId = "adj-1";
            manualAdj.linkId = "bs:1001";
            manualAdj.kind = SyncProtocol.LEDGER_KIND_ADJUST;
            manualAdj.deltaMg = -5_000L;
            manualAdj.reason = "洗磨";
            r.serverEvents.add(manualAdj);
            return r;
        }

        @Override
        public SyncDtos.SyncBrewsResponse syncBrews(String clientId, SyncDtos.SyncBrewsRequest request) {
            receivedClientNotes.addAll(request.clientNoteUpdates);
            receivedClientReverts.addAll(request.clientRevertedShots);
            SyncDtos.SyncBrewsResponse r = new SyncDtos.SyncBrewsResponse();
            for (SyncDtos.RevertedShotDto rev : request.clientRevertedShots) {
                if (rev != null && !rev.shotId.isEmpty()) r.appliedClientRevertShotIds.add(rev.shotId);
            }
            r.brewSeq = 20L;
            SyncDtos.BrewRecordDto brew = new SyncDtos.BrewRecordDto();
            brew.shotId = "shot-1";
            brew.linkId = "bs:1001";
            brew.doseMg = 18_000L;
            brew.deductedDoseMg = 0L;
            brew.stockAlreadySettled = true;
            brew.historicalBackfill = true;
            brew.yieldHundredthsGram = 3800;
            brew.durationSeconds = 29;
            brew.measuredTempAvgHundredthsC = 9260;
            brew.tempCompensated = true;
            r.brews.add(brew);

            r.revertedShots.add(new SyncDtos.RevertedShotDto("shot-revert-1", "shot-revert:shot-revert-1", 1_766_218_001_000L));

            SyncDtos.BrewNoteUpdateDto srvNote = new SyncDtos.BrewNoteUpdateDto();
            srvNote.shotId = "shot-2";
            srvNote.rating = 3;
            srvNote.taste = "均衡甜感";
            srvNote.notesUpdatedAtMs = 1_766_218_002_000L;
            r.noteUpdatesFromServer.add(srvNote);
            return r;
        }

        @Override
        public SyncDtos.SessionCommitResponse commitSession(String clientId, SyncDtos.SessionCommitRequest request) {
            ackedShotIds.addAll(request.ackedShotIds);
            ackedRevertShotIds.addAll(request.ackedRevertShotIds);
            SyncDtos.SessionCommitResponse r = new SyncDtos.SessionCommitResponse();
            r.committed = true;
            r.serverTimeMs = 1_766_218_005_000L;
            r.committedEventSeq = request.ackedServerEventSeq;
            r.committedBrewSeq = request.ackedServerBrewSeq;
            return r;
        }
    }

    private static final class FakeClientDelegate implements SyncClientEngine.SyncClientDelegate {
        long committedEventSeq;
        long committedBrewSeq;
        final List<SyncDtos.BrewRecordDto> appliedBrews = new ArrayList<SyncDtos.BrewRecordDto>();
        final List<SyncDtos.RevertedShotDto> appliedReverts = new ArrayList<SyncDtos.RevertedShotDto>();
        final List<String> ackedClientReverts = new ArrayList<String>();

        @Override public String getClientAppId() { return SyncProtocol.APP_ID_BEANSHELF; }
        @Override public String getClientVersionName() { return "5.64.27"; }
        @Override public String getClientDeviceName() { return "iPhone 16"; }
        @Override public long getLastServerEventSeq(String serverId) { return 0L; }
        @Override public long getLastServerBrewSeq(String serverId) { return 0L; }
        @Override public long getLastSyncMs(String serverId) { return 0L; }

        @Override
        public List<SyncDtos.UnlinkedCellarBean> collectUnlinkedCellarBeans(String serverId) {
            SyncDtos.UnlinkedCellarBean b = new SyncDtos.UnlinkedCellarBean();
            b.externalBeanId = "1001";
            b.name = "埃塞 班莎";
            b.roastDateIso = "2026-12-01";
            b.initialMg = 250_000L;
            b.balanceMg = 160_000L;
            b.status = SyncProtocol.STATUS_STOCK;
            return Collections.singletonList(b);
        }

        @Override public void applyReconciledLinks(String serverId, List<SyncDtos.MatchedLink> matchedLinks) {}

        @Override
        public List<SyncDtos.BeanSnapshotDto> collectBeansToSync(String serverId, long sinceMs) {
            SyncDtos.BeanSnapshotDto b = new SyncDtos.BeanSnapshotDto();
            b.linkId = "bs:1001";
            b.externalBeanId = "1001";
            b.name = "埃塞 班莎";
            b.flavorNotes = Arrays.asList("草莓", "柑橘");
            return Collections.singletonList(b);
        }

        @Override
        public void applyBeansFromServer(
            String serverId,
            List<SyncDtos.BeanSnapshotDto> mergedBeans,
            List<SyncDtos.BeanSnapshotDto> newFromServer,
            SyncClientEngine.SyncReport report
        ) {
            report.mergedBeansApplied = mergedBeans.size();
            report.newBeansFromServer = newFromServer.size();
        }

        @Override
        public List<SyncDtos.LedgerEventDto> collectOutgoingLedgerEvents(String serverId) {
            SyncDtos.LedgerEventDto e = new SyncDtos.LedgerEventDto();
            e.eventId = "cellar-log:500";
            e.linkId = "bs:1001";
            e.kind = SyncProtocol.LEDGER_KIND_OUT;
            e.deltaMg = -15_000L;
            e.occurredAtMs = 1_766_215_000_000L;
            return Collections.singletonList(e);
        }

        @Override public void applyServerLedgerEvents(String serverId, List<String> appliedClientEventIds, List<SyncDtos.LedgerEventDto> nonShotServerEvents, List<SyncDtos.SyncWarningDto> warnings) {}

        @Override
        public List<SyncDtos.BrewNoteUpdateDto> collectClientBrewNoteUpdates(String serverId, long sinceMs) {
            SyncDtos.BrewNoteUpdateDto u = new SyncDtos.BrewNoteUpdateDto();
            u.shotId = "shot-old";
            u.rating = 5;
            u.taste = "莓果香气极佳";
            u.notesUpdatedAtMs = 1_766_217_900_000L;
            return Collections.singletonList(u);
        }

        @Override
        public List<SyncDtos.RevertedShotDto> collectClientRevertedShots(String serverId) {
            return Collections.singletonList(new SyncDtos.RevertedShotDto("shot-client-del-1", "cellar-revert:shot-client-del-1", 1_766_217_950_000L));
        }

        @Override
        public void onClientRevertedShotsApplied(String serverId, List<String> appliedShotIds) {
            ackedClientReverts.addAll(appliedShotIds);
        }

        @Override
        public void applyBrewsFromServer(
            String serverId,
            List<SyncDtos.BrewRecordDto> brews,
            List<SyncDtos.RevertedShotDto> revertedShots,
            List<SyncDtos.BrewNoteUpdateDto> serverNoteUpdates,
            List<String> ackedShotIdsOut,
            List<String> ackedRevertShotIdsOut,
            SyncClientEngine.SyncReport report
        ) {
            appliedBrews.addAll(brews);
            appliedReverts.addAll(revertedShots);
            for (SyncDtos.BrewRecordDto b : brews) ackedShotIdsOut.add(b.shotId);
            for (SyncDtos.RevertedShotDto rv : revertedShots) ackedRevertShotIdsOut.add(rv.shotId);
            report.newBrewsApplied = brews.size();
            report.revertedShotsApplied = revertedShots.size();
            report.serverNoteUpdatesApplied = serverNoteUpdates.size();
        }

        @Override
        public void commitSyncCursors(String serverId, long eventSeq, long brewSeq, long syncedAtMs) {
            committedEventSeq = eventSeq;
            committedBrewSeq = brewSeq;
        }
    }
}
