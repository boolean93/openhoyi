package com.openhoyi.sync.engine;

import com.openhoyi.sync.protocol.SyncDtos;
import com.openhoyi.sync.protocol.SyncProtocol;
import com.openhoyi.sync.protocol.SyncSigner;
import com.openhoyi.sync.transport.TinyHttpClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * BeanShelf (Client) side sync engine orchestrating HELLO, pairing, and the full
 * 5-step idempotent incremental sync state machine against OpenHOYI Server.
 */
public final class SyncClientEngine {
    public static final class SyncException extends Exception {
        public final int httpStatus;
        public final String errorCode;
        public final long serverTimeMs;
        public final int retryAfterSeconds;

        public SyncException(int httpStatus, String errorCode, String message, long serverTimeMs, int retryAfterSeconds) {
            super(message == null || message.isEmpty() ? errorCode : message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.serverTimeMs = serverTimeMs;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    public static final class SyncReport {
        public String sessionId = "";
        public int reconciledLinks;
        public int mergedBeansApplied;
        public int newBeansFromServer;
        public int clientLedgerEventsAcked;
        public int serverLedgerEventsApplied;
        public int newBrewsApplied;
        public int revertedShotsApplied;
        public int clientRevertedShotsAcked;
        public int serverNoteUpdatesApplied;
        public long committedEventSeq;
        public long committedBrewSeq;
        public long serverTimeMs;
        public List<SyncDtos.SyncWarningDto> warnings = new ArrayList<SyncDtos.SyncWarningDto>();
    }

    public interface SyncClientDelegate {
        String getClientAppId();
        String getClientVersionName();
        String getClientDeviceName();

        long getLastServerEventSeq(String serverId);
        long getLastServerBrewSeq(String serverId);
        long getLastSyncMs(String serverId);

        List<SyncDtos.UnlinkedCellarBean> collectUnlinkedCellarBeans(String serverId);
        void applyReconciledLinks(String serverId, List<SyncDtos.MatchedLink> matchedLinks);

        List<SyncDtos.BeanSnapshotDto> collectBeansToSync(String serverId, long sinceMs);
        void applyBeansFromServer(
            String serverId,
            List<SyncDtos.BeanSnapshotDto> mergedBeans,
            List<SyncDtos.BeanSnapshotDto> newFromServer,
            SyncReport report
        );

        List<SyncDtos.LedgerEventDto> collectOutgoingLedgerEvents(String serverId);
        void applyServerLedgerEvents(
            String serverId,
            List<String> appliedClientEventIds,
            List<SyncDtos.LedgerEventDto> nonShotServerEvents,
            List<SyncDtos.SyncWarningDto> warnings
        );

        List<SyncDtos.BrewNoteUpdateDto> collectClientBrewNoteUpdates(String serverId, long sinceMs);

        default List<SyncDtos.RevertedShotDto> collectClientRevertedShots(String serverId) {
            return Collections.emptyList();
        }

        default void onClientRevertedShotsApplied(String serverId, List<String> appliedShotIds) {}

        void applyBrewsFromServer(
            String serverId,
            List<SyncDtos.BrewRecordDto> brews,
            List<SyncDtos.RevertedShotDto> revertedShots,
            List<SyncDtos.BrewNoteUpdateDto> serverNoteUpdates,
            List<String> ackedShotIdsOut,
            List<String> ackedRevertShotIdsOut,
            SyncReport report
        );

        void commitSyncCursors(String serverId, long eventSeq, long brewSeq, long syncedAtMs);
    }

    private final TinyHttpClient httpClient;
    private final SyncServerHost.Clock clock;

    public SyncClientEngine() {
        this(new TinyHttpClient(), System::currentTimeMillis);
    }

    public SyncClientEngine(TinyHttpClient httpClient, SyncServerHost.Clock clock) {
        this.httpClient = httpClient == null ? new TinyHttpClient() : httpClient;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    public SyncDtos.HelloResponse probeHello(String host, int port, String optionalClientId)
        throws IOException, SyncException {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        if (optionalClientId != null && !optionalClientId.isEmpty()) {
            headers.put(SyncProtocol.HEADER_CLIENT_ID, optionalClientId);
        }
        TinyHttpClient.Response resp = httpClient.get(host, port, SyncProtocol.PATH_HELLO, headers);
        JSONObject json = parseOrThrow(resp);
        return SyncDtos.helloFromJson(json);
    }

    public SyncDtos.PairResponse requestPairing(String host, int port, SyncDtos.PairRequest request)
        throws IOException, SyncException {
        try {
            byte[] body = SyncDtos.toJson(request).toString().getBytes(StandardCharsets.UTF_8);
            TinyHttpClient.Response resp = httpClient.postJson(host, port, SyncProtocol.PATH_PAIR_REQUEST, body, null);
            if (resp.status == 200 || resp.status == 403 || resp.status == 429) {
                return SyncDtos.pairRespFromJson(new JSONObject(resp.body));
            }
            parseOrThrow(resp);
            throw new SyncException(resp.status, SyncProtocol.ERR_INTERNAL, "Unexpected response", 0L, 0);
        } catch (JSONException e) {
            throw new SyncException(0, SyncProtocol.ERR_BAD_REQUEST, e.getMessage(), 0L, 0);
        }
    }

    public SyncDtos.PairResponse pollPairing(String host, int port, String clientId, String pairSessionId)
        throws IOException, SyncException {
        try {
            byte[] body = new JSONObject().put("clientId", clientId).put("pairSessionId", pairSessionId)
                .toString().getBytes(StandardCharsets.UTF_8);
            return SyncDtos.pairRespFromJson(parseOrThrow(httpClient.postJson(host, port, SyncProtocol.PATH_PAIR_POLL, body, null)));
        } catch (JSONException e) {
            throw new SyncException(0, SyncProtocol.ERR_BAD_REQUEST, e.getMessage(), 0L, 0);
        }
    }

    /**
     * Runs the complete 5-step idempotent sync handshake. Cursors advance only on final commit.
     */
    public SyncReport runFullSync(
        String host,
        int port,
        String clientId,
        String authToken,
        SyncClientDelegate delegate
    ) throws IOException, SyncException {
        if (delegate == null) throw new IllegalArgumentException("Delegate required");
        if (clientId == null || clientId.isEmpty() || authToken == null || authToken.isEmpty()) {
            throw new SyncException(401, SyncProtocol.ERR_UNAUTHORIZED, "Missing client credentials", 0L, 0);
        }

        SyncDtos.HelloResponse hello = probeHello(host, port, clientId);
        if (hello.minCompatibleVersion > SyncProtocol.PROTOCOL_VERSION || hello.protocolVersion < SyncProtocol.MIN_COMPATIBLE_VERSION) {
            throw new SyncException(400, SyncProtocol.ERR_INCOMPATIBLE_VERSION,
                "Incompatible protocol version: " + hello.protocolVersion, hello.serverTimeMs, 0);
        }
        String serverId = hello.serverId;
        long sinceEventSeq = delegate.getLastServerEventSeq(serverId);
        long sinceBrewSeq = delegate.getLastServerBrewSeq(serverId);
        long sinceMs = delegate.getLastSyncMs(serverId);

        SyncReport report = new SyncReport();

        try {
            // Step 1: session/begin
            SyncDtos.SessionBeginRequest beginReq = new SyncDtos.SessionBeginRequest();
            beginReq.peerId = clientId;
            beginReq.clientAppId = delegate.getClientAppId();
            beginReq.clientVersionName = delegate.getClientVersionName();
            beginReq.clientDeviceName = delegate.getClientDeviceName();
            beginReq.lastServerEventSeq = sinceEventSeq;
            beginReq.lastServerBrewSeq = sinceBrewSeq;
            beginReq.lastSyncMs = sinceMs;
            SyncDtos.SessionBeginResponse beginResp = SyncDtos.beginRespFromJson(
                signedPost(host, port, SyncProtocol.PATH_SESSION_BEGIN, clientId, authToken, SyncDtos.toJson(beginReq)));
            String sid = beginResp.sessionId;
            report.sessionId = sid;

            // Step 2: reconcile-links
            List<SyncDtos.UnlinkedCellarBean> unlinked = delegate.collectUnlinkedCellarBeans(serverId);
            if (unlinked != null && !unlinked.isEmpty()) {
                SyncDtos.ReconcileLinksRequest recReq = new SyncDtos.ReconcileLinksRequest();
                recReq.peerId = clientId; recReq.sessionId = sid; recReq.unlinkedCellarBeans = unlinked;
                SyncDtos.ReconcileLinksResponse recResp = SyncDtos.reconcileRespFromJson(
                    signedPost(host, port, SyncProtocol.PATH_RECONCILE_LINKS, clientId, authToken, SyncDtos.toJson(recReq)));
                if (!recResp.matchedLinks.isEmpty()) {
                    delegate.applyReconciledLinks(serverId, recResp.matchedLinks);
                    report.reconciledLinks = recResp.matchedLinks.size();
                }
            }

            // Step 3: sync/beans
            SyncDtos.SyncBeansRequest beansReq = new SyncDtos.SyncBeansRequest();
            beansReq.peerId = clientId; beansReq.sessionId = sid; beansReq.sinceMs = sinceMs;
            List<SyncDtos.BeanSnapshotDto> outBeans = delegate.collectBeansToSync(serverId, sinceMs);
            if (outBeans != null) beansReq.beans = outBeans;
            SyncDtos.SyncBeansResponse beansResp = SyncDtos.syncBeansRespFromJson(
                signedPost(host, port, SyncProtocol.PATH_SYNC_BEANS, clientId, authToken, SyncDtos.toJson(beansReq)));
            delegate.applyBeansFromServer(serverId, beansResp.mergedBeans, beansResp.newFromServer, report);

            // Step 4: sync/ledger
            SyncDtos.SyncLedgerRequest ledgerReq = new SyncDtos.SyncLedgerRequest();
            ledgerReq.peerId = clientId; ledgerReq.sessionId = sid; ledgerReq.sinceServerEventSeq = sinceEventSeq;
            List<SyncDtos.LedgerEventDto> outEvents = delegate.collectOutgoingLedgerEvents(serverId);
            if (outEvents != null) ledgerReq.clientEvents = outEvents;
            SyncDtos.SyncLedgerResponse ledgerResp = SyncDtos.syncLedgerRespFromJson(
                signedPost(host, port, SyncProtocol.PATH_SYNC_LEDGER, clientId, authToken, SyncDtos.toJson(ledgerReq)));
            List<SyncDtos.LedgerEventDto> nonShotEvents = new ArrayList<SyncDtos.LedgerEventDto>();
            for (SyncDtos.LedgerEventDto e : ledgerResp.serverEvents) {
                if (e.shotId == null || e.shotId.isEmpty()) nonShotEvents.add(e);
            }
            delegate.applyServerLedgerEvents(serverId, ledgerResp.appliedClientEventIds, nonShotEvents, ledgerResp.warnings);
            report.clientLedgerEventsAcked = ledgerResp.appliedClientEventIds.size();
            report.serverLedgerEventsApplied = nonShotEvents.size();
            report.warnings.addAll(ledgerResp.warnings);

            // Step 5: sync/brews
            SyncDtos.SyncBrewsRequest brewsReq = new SyncDtos.SyncBrewsRequest();
            brewsReq.peerId = clientId; brewsReq.sessionId = sid; brewsReq.sinceBrewSeq = sinceBrewSeq;
            List<SyncDtos.BrewNoteUpdateDto> noteUpdates = delegate.collectClientBrewNoteUpdates(serverId, sinceMs);
            if (noteUpdates != null) brewsReq.clientNoteUpdates = noteUpdates;
            List<SyncDtos.RevertedShotDto> clientReverts = delegate.collectClientRevertedShots(serverId);
            if (clientReverts != null) brewsReq.clientRevertedShots = clientReverts;
            SyncDtos.SyncBrewsResponse brewsResp = SyncDtos.syncBrewsRespFromJson(
                signedPost(host, port, SyncProtocol.PATH_SYNC_BREWS, clientId, authToken, SyncDtos.toJson(brewsReq)));
            if (!brewsResp.appliedClientRevertShotIds.isEmpty()) {
                delegate.onClientRevertedShotsApplied(serverId, brewsResp.appliedClientRevertShotIds);
                report.clientRevertedShotsAcked = brewsResp.appliedClientRevertShotIds.size();
            }
            List<String> ackedShots = new ArrayList<String>();
            List<String> ackedReverts = new ArrayList<String>();
            delegate.applyBrewsFromServer(
                serverId, brewsResp.brews, brewsResp.revertedShots, brewsResp.noteUpdatesFromServer,
                ackedShots, ackedReverts, report);

            // Step 6: session/commit
            SyncDtos.SessionCommitRequest commitReq = new SyncDtos.SessionCommitRequest();
            commitReq.peerId = clientId; commitReq.sessionId = sid;
            commitReq.ackedServerEventSeq = ledgerResp.serverEventSeq;
            commitReq.ackedServerBrewSeq = brewsResp.brewSeq;
            commitReq.clientSyncMs = clock.nowMs();
            commitReq.ackedShotIds = ackedShots;
            commitReq.ackedRevertShotIds = ackedReverts;
            SyncDtos.SessionCommitResponse commitResp = SyncDtos.commitRespFromJson(
                signedPost(host, port, SyncProtocol.PATH_SESSION_COMMIT, clientId, authToken, SyncDtos.toJson(commitReq)));
            report.committedEventSeq = commitResp.committedEventSeq;
            report.committedBrewSeq = commitResp.committedBrewSeq;
            report.serverTimeMs = commitResp.serverTimeMs;
            delegate.commitSyncCursors(serverId, commitResp.committedEventSeq, commitResp.committedBrewSeq, commitResp.serverTimeMs);
            return report;
        } catch (JSONException e) {
            throw new SyncException(0, SyncProtocol.ERR_BAD_REQUEST, e.getMessage(), 0L, 0);
        }
    }

    public JSONObject signedPost(
        String host,
        int port,
        String path,
        String clientId,
        String authToken,
        JSONObject payload
    ) throws IOException, SyncException {
        byte[] bodyBytes = (payload == null ? "{}" : payload.toString()).getBytes(StandardCharsets.UTF_8);
        long nowMs = clock.nowMs();
        String nonce = SyncSigner.generateNonceHex();
        String sig = SyncSigner.signRequest(authToken, "POST", path, nowMs, nonce, bodyBytes);

        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put(SyncProtocol.HEADER_CLIENT_ID, clientId);
        headers.put(SyncProtocol.HEADER_TIMESTAMP_MS, String.valueOf(nowMs));
        headers.put(SyncProtocol.HEADER_NONCE, nonce);
        headers.put(SyncProtocol.HEADER_SIGNATURE, sig);

        TinyHttpClient.Response resp = httpClient.postJson(host, port, path, bodyBytes, headers);
        return parseOrThrow(resp);
    }

    private JSONObject parseOrThrow(TinyHttpClient.Response resp) throws SyncException {
        JSONObject json;
        try {
            json = new JSONObject(resp.body == null || resp.body.isEmpty() ? "{}" : resp.body);
        } catch (JSONException e) {
            throw new SyncException(resp.status, SyncProtocol.ERR_BAD_REQUEST,
                "Invalid JSON response (HTTP " + resp.status + ")", 0L, 0);
        }
        if (resp.status >= 200 && resp.status < 300) {
            return json;
        }
        String errCode = json.isNull("errorCode") ? "" : json.optString("errorCode", "");
        String errMsg = json.isNull("message") ? "" : json.optString("message", "");
        throw new SyncException(
            resp.status,
            errCode.isEmpty() ? ("HTTP_" + resp.status) : errCode,
            errMsg,
            json.optLong("serverTimeMs", 0L),
            json.optInt("retryAfterSeconds", 0)
        );
    }
}
