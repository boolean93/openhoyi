package com.openhoyi.sync.engine;

import com.openhoyi.sync.protocol.SyncDtos;
import com.openhoyi.sync.protocol.SyncProtocol;
import com.openhoyi.sync.protocol.SyncSigner;
import com.openhoyi.sync.transport.TinyHttpServer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * OpenHOYI Server host: manages HTTP routing, 6-digit pairing state machine (60s TTL,
 * 5-failure 5-minute lockout), HMAC-SHA256 + clock-skew + nonce replay verification,
 * and serialized transaction locking for all sync endpoints.
 */
public final class SyncServerHost {
    public interface Clock {
        long nowMs();
    }

    public static final class PairedClientInfo {
        public final String clientId;
        public final String clientAppId;
        public final String clientVersionName;
        public final String clientDeviceName;
        public final String authToken;
        public final long pairedAtMs;

        public PairedClientInfo(
            String clientId,
            String clientAppId,
            String clientVersionName,
            String clientDeviceName,
            String authToken,
            long pairedAtMs
        ) {
            this.clientId = clientId;
            this.clientAppId = clientAppId;
            this.clientVersionName = clientVersionName;
            this.clientDeviceName = clientDeviceName;
            this.authToken = authToken;
            this.pairedAtMs = pairedAtMs;
        }
    }

    public static final class PendingPairRequest {
        public final String pairSessionId;
        public final String clientId;
        public final String clientAppId;
        public final String clientVersionName;
        public final String clientDeviceName;
        public final String confirmationPin;
        public final long createdAtMs;
        public final long expiresAtMs;
        String status;
        String pendingTokenDelivery;
        boolean tokenDelivered;

        public PendingPairRequest(
            String pairSessionId,
            String clientId,
            String clientAppId,
            String clientVersionName,
            String clientDeviceName,
            String confirmationPin,
            long createdAtMs,
            long expiresAtMs
        ) {
            this.pairSessionId = pairSessionId;
            this.clientId = clientId;
            this.clientAppId = clientAppId;
            this.clientVersionName = clientVersionName;
            this.clientDeviceName = clientDeviceName;
            this.confirmationPin = confirmationPin;
            this.createdAtMs = createdAtMs;
            this.expiresAtMs = expiresAtMs;
            this.status = SyncProtocol.PAIR_STATUS_PENDING;
        }
    }

    public static final class ActivePinInfo {
        public final String pin;
        public final long expiresAtMs;

        public ActivePinInfo(String pin, long expiresAtMs) {
            this.pin = pin;
            this.expiresAtMs = expiresAtMs;
        }
    }

    public interface SyncServerDelegate {
        String getServerId();
        String getServerAppId();
        String getServerBuildType();
        String getServerVersionName();
        String getDeviceName();
        String getAuthToken(String clientId);
        void savePairedClient(PairedClientInfo info);
        void onPendingPairRequestsChanged(List<PendingPairRequest> pending);
        void onClientPaired(PairedClientInfo info);

        SyncDtos.SessionBeginResponse beginSession(String clientId, SyncDtos.SessionBeginRequest request);
        SyncDtos.ReconcileLinksResponse reconcileLinks(String clientId, SyncDtos.ReconcileLinksRequest request);
        SyncDtos.SyncBeansResponse syncBeans(String clientId, SyncDtos.SyncBeansRequest request);
        SyncDtos.SyncLedgerResponse syncLedger(String clientId, SyncDtos.SyncLedgerRequest request);
        SyncDtos.SyncBrewsResponse syncBrews(String clientId, SyncDtos.SyncBrewsRequest request);
        SyncDtos.SessionCommitResponse commitSession(String clientId, SyncDtos.SessionCommitRequest request);
    }

    private final SyncServerDelegate delegate;
    private final Clock clock;
    private final SyncSigner.NonceCache nonceCache = new SyncSigner.NonceCache();
    private final Object pairLock = new Object();
    private final Object syncTxLock = new Object();

    private final LinkedHashMap<String, PendingPairRequest> pairSessions = new LinkedHashMap<String, PendingPairRequest>();
    private final Map<String, long[]> failureStates = new HashMap<String, long[]>();

    private String activePin;
    private long activePinExpiresAtMs;

    private final TinyHttpServer httpServer;

    public SyncServerHost(SyncServerDelegate delegate) {
        this(delegate, System::currentTimeMillis);
    }

    public SyncServerHost(SyncServerDelegate delegate, Clock clock) {
        if (delegate == null) throw new IllegalArgumentException("Delegate required");
        this.delegate = delegate;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.httpServer = new TinyHttpServer(this::route);
    }

    public int start(int preferredPort, boolean fallbackToEphemeral) throws IOException {
        return httpServer.start(preferredPort, fallbackToEphemeral);
    }

    public void stop() {
        httpServer.stop();
        synchronized (pairLock) {
            pairSessions.clear();
        }
        nonceCache.clear();
    }

    public boolean isRunning() {
        return httpServer.isRunning();
    }

    public int getBoundPort() {
        return httpServer.getBoundPort();
    }

    /** Returns an active 6-digit pairing PIN, generating a fresh one if absent or expired. */
    public ActivePinInfo ensureActivePin() {
        synchronized (pairLock) {
            long now = clock.nowMs();
            if (activePin == null || now >= activePinExpiresAtMs) {
                activePin = SyncSigner.generatePin6();
                activePinExpiresAtMs = now + SyncProtocol.PAIR_PIN_TTL_MS;
            }
            return new ActivePinInfo(activePin, activePinExpiresAtMs);
        }
    }

    /** Forces generation of a brand new 6-digit pairing PIN valid for 60 seconds. */
    public ActivePinInfo rotatePin() {
        synchronized (pairLock) {
            long now = clock.nowMs();
            activePin = SyncSigner.generatePin6();
            activePinExpiresAtMs = now + SyncProtocol.PAIR_PIN_TTL_MS;
            return new ActivePinInfo(activePin, activePinExpiresAtMs);
        }
    }

    public ActivePinInfo getActivePinIfValid() {
        synchronized (pairLock) {
            long now = clock.nowMs();
            if (activePin != null && now < activePinExpiresAtMs) {
                return new ActivePinInfo(activePin, activePinExpiresAtMs);
            }
            return null;
        }
    }

    public List<PendingPairRequest> getPendingPairRequests() {
        synchronized (pairLock) {
            pruneExpiredPairSessionsLocked(clock.nowMs());
            return buildPendingListLocked();
        }
    }

    /** Tablet UI approves a pending pairing request. Returns PairedClientInfo if approved. */
    public PairedClientInfo approvePairing(String pairSessionId) {
        PairedClientInfo info;
        List<PendingPairRequest> pending;
        synchronized (pairLock) {
            long now = clock.nowMs();
            pruneExpiredPairSessionsLocked(now);
            PendingPairRequest session = pairSessions.get(pairSessionId);
            if (session == null || !SyncProtocol.PAIR_STATUS_PENDING.equals(session.status)) {
                return null;
            }
            String token = SyncSigner.generateAuthToken();
            session.status = SyncProtocol.PAIR_STATUS_APPROVED;
            session.pendingTokenDelivery = token;
            session.tokenDelivered = false;
            failureStates.remove(session.clientId);
            info = new PairedClientInfo(
                session.clientId,
                session.clientAppId,
                session.clientVersionName,
                session.clientDeviceName,
                token,
                now
            );
            pending = buildPendingListLocked();
        }
        delegate.savePairedClient(info);
        delegate.onClientPaired(info);
        delegate.onPendingPairRequestsChanged(pending);
        return info;
    }

    /** Tablet UI rejects a pending pairing request. */
    public boolean rejectPairing(String pairSessionId) {
        List<PendingPairRequest> pending;
        synchronized (pairLock) {
            long now = clock.nowMs();
            pruneExpiredPairSessionsLocked(now);
            PendingPairRequest session = pairSessions.get(pairSessionId);
            if (session == null || !SyncProtocol.PAIR_STATUS_PENDING.equals(session.status)) {
                return false;
            }
            session.status = SyncProtocol.PAIR_STATUS_REJECTED;
            recordFailureLocked(session.clientId, now);
            pending = buildPendingListLocked();
        }
        delegate.onPendingPairRequestsChanged(pending);
        return true;
    }

    /** Package-visible for direct unit testing without sockets if desired. */
    TinyHttpServer.HttpResponse route(TinyHttpServer.HttpRequest req) {
        try {
            if ("GET".equals(req.method) && SyncProtocol.PATH_HELLO.equals(req.path)) {
                return handleHello(req);
            }
            if ("POST".equals(req.method) && SyncProtocol.PATH_PAIR_REQUEST.equals(req.path)) {
                return handlePairRequest(req);
            }
            if (("POST".equals(req.method) || "GET".equals(req.method)) && SyncProtocol.PATH_PAIR_POLL.equals(req.path)) {
                return handlePairPoll(req);
            }
            if ("POST".equals(req.method) && req.path.startsWith("/v1/sync/")) {
                return handleAuthenticatedSync(req);
            }
            return errorJson(404, SyncProtocol.ERR_NOT_FOUND, "Unknown endpoint: " + req.path, 0);
        } catch (JSONException e) {
            return errorJson(400, SyncProtocol.ERR_BAD_REQUEST, "Invalid JSON payload", 0);
        } catch (IllegalArgumentException e) {
            return errorJson(400, SyncProtocol.ERR_BAD_REQUEST, e.getMessage(), 0);
        } catch (Exception e) {
            return errorJson(500, SyncProtocol.ERR_INTERNAL, e.getClass().getSimpleName(), 0);
        }
    }

    private TinyHttpServer.HttpResponse handleHello(TinyHttpServer.HttpRequest req) throws JSONException {
        SyncDtos.HelloResponse resp = new SyncDtos.HelloResponse();
        resp.protocolVersion = SyncProtocol.PROTOCOL_VERSION;
        resp.minCompatibleVersion = SyncProtocol.MIN_COMPATIBLE_VERSION;
        resp.serverId = safe(delegate.getServerId());
        resp.serverAppId = safe(delegate.getServerAppId());
        resp.serverBuildType = safe(delegate.getServerBuildType());
        resp.serverVersionName = safe(delegate.getServerVersionName());
        resp.deviceName = safe(delegate.getDeviceName());
        resp.serverTimeMs = clock.nowMs();
        resp.capabilities = new ArrayList<String>(SyncProtocol.DEFAULT_CAPABILITIES);
        resp.requiresPairing = true;
        String clientId = req.header(SyncProtocol.HEADER_CLIENT_ID);
        if (clientId != null && !clientId.isEmpty()) {
            String token = delegate.getAuthToken(clientId);
            resp.pairedWithClient = token != null && !token.isEmpty();
        }
        return TinyHttpServer.HttpResponse.json(200, SyncDtos.toJson(resp).toString());
    }

    private TinyHttpServer.HttpResponse handlePairRequest(TinyHttpServer.HttpRequest req) throws JSONException {
        SyncDtos.PairRequest pairReq = SyncDtos.pairReqFromJson(new JSONObject(req.bodyUtf8()));
        if (pairReq.clientId.isEmpty() || pairReq.clientId.length() > 128) {
            return errorJson(400, SyncProtocol.ERR_BAD_REQUEST, "Invalid clientId", 0);
        }
        long now = clock.nowMs();
        PairedClientInfo autoApproved = null;
        List<PendingPairRequest> pendingChanged = null;
        SyncDtos.PairResponse resp = new SyncDtos.PairResponse();
        int httpStatus = 200;

        synchronized (pairLock) {
            pruneExpiredPairSessionsLocked(now);
            int retrySec = lockedRetrySecondsLocked(pairReq.clientId, req.remoteAddress, now);
            if (retrySec > 0) {
                resp.status = SyncProtocol.PAIR_STATUS_RATE_LIMITED;
                resp.retryAfterSeconds = retrySec;
                resp.message = "Too many failed pairing attempts";
                return TinyHttpServer.HttpResponse.json(429, SyncDtos.toJson(resp).toString());
            }

            if (pairReq.pin != null && !pairReq.pin.trim().isEmpty()) {
                boolean valid = activePin != null && now < activePinExpiresAtMs
                    && SyncSigner.constantTimeEquals(activePin, pairReq.pin.trim());
                if (valid) {
                    String token = SyncSigner.generateAuthToken();
                    activePin = null;
                    activePinExpiresAtMs = 0L;
                    failureStates.remove(pairReq.clientId);
                    if (req.remoteAddress != null && !req.remoteAddress.isEmpty()) failureStates.remove("ip:" + req.remoteAddress);
                    autoApproved = new PairedClientInfo(pairReq.clientId, pairReq.clientAppId,
                        pairReq.clientVersionName, pairReq.clientDeviceName, token, now);
                    resp.pairSessionId = "ps-" + UUID.randomUUID();
                    resp.status = SyncProtocol.PAIR_STATUS_APPROVED;
                    resp.authToken = token;
                } else {
                    boolean nowLocked = recordFailureLocked(pairReq.clientId, now);
                    if (req.remoteAddress != null && !req.remoteAddress.isEmpty()) recordFailureLocked("ip:" + req.remoteAddress, now);
                    httpStatus = nowLocked ? 429 : 403;
                    resp.status = nowLocked ? SyncProtocol.PAIR_STATUS_RATE_LIMITED : SyncProtocol.PAIR_STATUS_REJECTED;
                    resp.retryAfterSeconds = nowLocked ? (int) (SyncProtocol.PAIR_LOCKOUT_MS / 1000L) : 0;
                    resp.message = nowLocked ? "Locked" : "Invalid PIN";
                }
            } else {
                ActivePinInfo pinInfo = ensureActivePin();
                String sid = "ps-" + UUID.randomUUID();
                long expiresAt = now + SyncProtocol.PAIR_PIN_TTL_MS;
                pairSessions.put(sid, new PendingPairRequest(sid, pairReq.clientId, pairReq.clientAppId,
                    pairReq.clientVersionName, pairReq.clientDeviceName, pinInfo.pin, now, expiresAt));
                pendingChanged = buildPendingListLocked();
                resp.pairSessionId = sid;
                resp.status = SyncProtocol.PAIR_STATUS_PENDING;
                resp.expiresInSeconds = (int) Math.max(1L, (expiresAt - now) / 1000L);
            }
        }

        if (autoApproved != null) {
            delegate.savePairedClient(autoApproved);
            delegate.onClientPaired(autoApproved);
        }
        if (pendingChanged != null) {
            delegate.onPendingPairRequestsChanged(pendingChanged);
        }
        return TinyHttpServer.HttpResponse.json(httpStatus, SyncDtos.toJson(resp).toString());
    }

    private TinyHttpServer.HttpResponse handlePairPoll(TinyHttpServer.HttpRequest req) throws JSONException {
        String clientId;
        String pairSessionId;
        if ("POST".equals(req.method) && req.body.length > 0) {
            JSONObject pollJson = new JSONObject(req.bodyUtf8());
            clientId = pollJson.optString("clientId", "");
            pairSessionId = pollJson.optString("pairSessionId", "");
        } else {
            Map<String, String> q = parseSimpleQuery(req.query);
            clientId = safe(q.get("clientId"));
            pairSessionId = safe(q.get("pairSessionId"));
        }
        if (clientId.isEmpty() || pairSessionId.isEmpty()) {
            return errorJson(400, SyncProtocol.ERR_BAD_REQUEST, "clientId and pairSessionId required", 0);
        }

        SyncDtos.PairResponse resp = new SyncDtos.PairResponse();
        resp.pairSessionId = pairSessionId;
        List<PendingPairRequest> pendingChanged = null;

        synchronized (pairLock) {
            long now = clock.nowMs();
            if (pruneExpiredPairSessionsLocked(now)) {
                pendingChanged = buildPendingListLocked();
            }
            PendingPairRequest session = pairSessions.get(pairSessionId);
            if (session == null || !session.clientId.equals(clientId)) {
                resp.status = SyncProtocol.PAIR_STATUS_EXPIRED;
            } else {
                resp.status = session.status;
                if (SyncProtocol.PAIR_STATUS_PENDING.equals(session.status)) {
                    resp.expiresInSeconds = (int) Math.max(0L, (session.expiresAtMs - now) / 1000L);
                } else if (SyncProtocol.PAIR_STATUS_APPROVED.equals(session.status) && !session.tokenDelivered) {
                    resp.authToken = session.pendingTokenDelivery;
                    session.pendingTokenDelivery = null;
                    session.tokenDelivered = true;
                }
            }
        }
        if (pendingChanged != null) {
            delegate.onPendingPairRequestsChanged(pendingChanged);
        }
        return TinyHttpServer.HttpResponse.json(200, SyncDtos.toJson(resp).toString());
    }

    private TinyHttpServer.HttpResponse handleAuthenticatedSync(TinyHttpServer.HttpRequest req) throws JSONException {
        String clientId = req.header(SyncProtocol.HEADER_CLIENT_ID);
        String tsStr = req.header(SyncProtocol.HEADER_TIMESTAMP_MS);
        String nonce = req.header(SyncProtocol.HEADER_NONCE);
        String signature = req.header(SyncProtocol.HEADER_SIGNATURE);

        if (clientId == null || clientId.isEmpty() || tsStr == null || nonce == null || signature == null) {
            return errorJson(401, SyncProtocol.ERR_UNAUTHORIZED, "Missing authentication headers", 0);
        }
        long timestampMs;
        try {
            timestampMs = Long.parseLong(tsStr.trim());
        } catch (NumberFormatException e) {
            return errorJson(401, SyncProtocol.ERR_UNAUTHORIZED, "Invalid timestamp header", 0);
        }
        long now = clock.nowMs();
        if (!SyncSigner.isTimestampWithinWindow(timestampMs, now, SyncProtocol.CLOCK_SKEW_MAX_MS)) {
            return errorJson(401, SyncProtocol.ERR_CLOCK_SKEW, "Clock skew exceeds 5 minutes", 0);
        }
        String authToken = delegate.getAuthToken(clientId);
        if (authToken == null || authToken.isEmpty()) {
            return errorJson(401, SyncProtocol.ERR_UNAUTHORIZED, "Client is not paired", 0);
        }
        if (!SyncSigner.verifyRequest(authToken, req.method, req.path, timestampMs, nonce, req.body, signature)) {
            return errorJson(401, SyncProtocol.ERR_UNAUTHORIZED, "Invalid HMAC signature", 0);
        }
        if (!nonceCache.checkAndRecord(clientId, nonce, now)) {
            return errorJson(401, SyncProtocol.ERR_REPLAY_NONCE, "Replayed or invalid nonce", 0);
        }

        JSONObject jsonBody = new JSONObject(req.body.length == 0 ? "{}" : req.bodyUtf8());
        synchronized (syncTxLock) {
            JSONObject out;
            if (SyncProtocol.PATH_SESSION_BEGIN.equals(req.path)) {
                out = SyncDtos.toJson(delegate.beginSession(clientId, SyncDtos.beginReqFromJson(jsonBody)));
            } else if (SyncProtocol.PATH_RECONCILE_LINKS.equals(req.path)) {
                out = SyncDtos.toJson(delegate.reconcileLinks(clientId, SyncDtos.reconcileReqFromJson(jsonBody)));
            } else if (SyncProtocol.PATH_SYNC_BEANS.equals(req.path)) {
                out = SyncDtos.toJson(delegate.syncBeans(clientId, SyncDtos.syncBeansReqFromJson(jsonBody)));
            } else if (SyncProtocol.PATH_SYNC_LEDGER.equals(req.path)) {
                out = SyncDtos.toJson(delegate.syncLedger(clientId, SyncDtos.syncLedgerReqFromJson(jsonBody)));
            } else if (SyncProtocol.PATH_SYNC_BREWS.equals(req.path)) {
                out = SyncDtos.toJson(delegate.syncBrews(clientId, SyncDtos.syncBrewsReqFromJson(jsonBody)));
            } else if (SyncProtocol.PATH_SESSION_COMMIT.equals(req.path)) {
                out = SyncDtos.toJson(delegate.commitSession(clientId, SyncDtos.commitReqFromJson(jsonBody)));
            } else {
                return errorJson(404, SyncProtocol.ERR_NOT_FOUND, "Unknown endpoint", 0);
            }
            return TinyHttpServer.HttpResponse.json(200, out.toString());
        }
    }

    private TinyHttpServer.HttpResponse errorJson(int status, String code, String msg, int retryAfterSec) {
        try {
            return TinyHttpServer.HttpResponse.json(status, SyncDtos.errorJson(code, safe(msg), clock.nowMs(), retryAfterSec).toString());
        } catch (JSONException e) {
            return TinyHttpServer.HttpResponse.json(status, "{\"errorCode\":\"" + code + "\"}");
        }
    }

    private int lockedRetrySecondsLocked(String clientId, String remoteIp, long now) {
        int sec = retrySecondsForKeyLocked(clientId, now);
        if (remoteIp != null && !remoteIp.isEmpty()) {
            sec = Math.max(sec, retrySecondsForKeyLocked("ip:" + remoteIp, now));
        }
        return sec;
    }

    private int retrySecondsForKeyLocked(String key, long now) {
        long[] fs = failureStates.get(key);
        if (fs == null) return 0;
        if (fs[1] > now) {
            return (int) Math.max(1L, (fs[1] - now + 999L) / 1000L);
        }
        if (fs[1] > 0L) {
            fs[1] = 0L;
            fs[0] = 0L;
        }
        return 0;
    }

    private boolean recordFailureLocked(String key, long now) {
        long[] fs = failureStates.get(key);
        if (fs == null) {
            fs = new long[2];
            failureStates.put(key, fs);
        }
        fs[0]++;
        if (fs[0] >= SyncProtocol.PAIR_MAX_FAILURES) {
            fs[1] = now + SyncProtocol.PAIR_LOCKOUT_MS;
            fs[0] = 0L;
            return true;
        }
        return false;
    }

    private boolean pruneExpiredPairSessionsLocked(long now) {
        boolean expiredAny = false;
        Iterator<Map.Entry<String, PendingPairRequest>> it = pairSessions.entrySet().iterator();
        while (it.hasNext()) {
            PendingPairRequest s = it.next().getValue();
            if (SyncProtocol.PAIR_STATUS_PENDING.equals(s.status) && now >= s.expiresAtMs) {
                s.status = SyncProtocol.PAIR_STATUS_EXPIRED;
                expiredAny = true;
            }
            if (now - s.createdAtMs > SyncProtocol.PAIR_LOCKOUT_MS) it.remove();
        }
        return expiredAny;
    }

    private List<PendingPairRequest> buildPendingListLocked() {
        List<PendingPairRequest> out = new ArrayList<PendingPairRequest>();
        for (PendingPairRequest s : pairSessions.values()) {
            if (SyncProtocol.PAIR_STATUS_PENDING.equals(s.status)) out.add(s);
        }
        return Collections.unmodifiableList(out);
    }

    private static Map<String, String> parseSimpleQuery(String query) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (query == null || query.isEmpty()) return out;
        String[] parts = query.split("&");
        for (String p : parts) {
            int eq = p.indexOf('=');
            if (eq > 0) {
                out.put(p.substring(0, eq), p.substring(eq + 1));
            }
        }
        return out;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
