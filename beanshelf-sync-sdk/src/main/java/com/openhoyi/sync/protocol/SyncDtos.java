package com.openhoyi.sync.protocol;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Strongly-typed wire DTOs and centralized JSON codecs for all OpenHOYI <-> BeanShelf endpoints.
 * Pure Java 8 + org.json; explicitly guards against JSONObject.NULL stringification traps.
 */
public final class SyncDtos {
    private SyncDtos() {}

    private static Object raw(JSONObject o, String k) {
        return (o == null || o.isNull(k)) ? null : o.opt(k);
    }

    static String s(JSONObject o, String k) {
        Object v = raw(o, k);
        return v == null ? "" : String.valueOf(v);
    }

    static String ns(JSONObject o, String k) {
        Object v = raw(o, k);
        return v == null ? null : String.valueOf(v);
    }

    static Integer ni(JSONObject o, String k) {
        Long v = nl(o, k);
        return v == null ? null : v.intValue();
    }

    static Long nl(JSONObject o, String k) {
        Object v = raw(o, k);
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception e) { return null; }
    }

    static List<String> sl(JSONObject o, String k) {
        List<String> out = new ArrayList<String>();
        JSONArray a = (o == null || o.isNull(k)) ? null : o.optJSONArray(k);
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                if (!a.isNull(i)) {
                    String v = a.optString(i, "");
                    if (v != null && !v.isEmpty()) out.add(v);
                }
            }
        }
        return out;
    }

    static JSONArray ja(List<String> list) {
        JSONArray a = new JSONArray();
        if (list != null) for (String v : list) if (v != null) a.put(v);
        return a;
    }

    static Map<String, Long> lm(JSONObject o, String k) {
        Map<String, Long> out = new LinkedHashMap<String, Long>();
        JSONObject m = (o == null || o.isNull(k)) ? null : o.optJSONObject(k);
        if (m != null) {
            Iterator<String> it = m.keys();
            while (it.hasNext()) {
                String key = it.next();
                Long v = nl(m, key);
                if (v != null && v >= 0L) out.put(key, v);
            }
        }
        return out;
    }

    static JSONObject jlm(Map<String, Long> map) throws JSONException {
        JSONObject o = new JSONObject();
        if (map != null) {
            for (Map.Entry<String, Long> e : map.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) o.put(e.getKey(), e.getValue().longValue());
            }
        }
        return o;
    }

    static void po(JSONObject o, String k, Object v) throws JSONException {
        o.put(k, v != null ? v : JSONObject.NULL);
    }

    static void pne(JSONObject o, String k, String v) throws JSONException {
        if (v != null && !v.isEmpty()) o.put(k, v);
    }

    public static JSONObject errorJson(String code, String message, long serverTimeMs, int retryAfterSeconds) throws JSONException {
        JSONObject o = new JSONObject()
            .put("errorCode", code == null ? "" : code)
            .put("message", message == null ? "" : message)
            .put("serverTimeMs", serverTimeMs);
        if (retryAfterSeconds > 0) o.put("retryAfterSeconds", retryAfterSeconds);
        return o;
    }

    public static JSONObject toJson(HelloResponse r) throws JSONException {
        return new JSONObject()
            .put("protocolVersion", r.protocolVersion)
            .put("minCompatibleVersion", r.minCompatibleVersion)
            .put("serverId", r.serverId)
            .put("serverAppId", r.serverAppId)
            .put("serverBuildType", r.serverBuildType)
            .put("serverVersionName", r.serverVersionName)
            .put("deviceName", r.deviceName)
            .put("serverTimeMs", r.serverTimeMs)
            .put("capabilities", ja(r.capabilities))
            .put("requiresPairing", r.requiresPairing)
            .put("pairedWithClient", r.pairedWithClient);
    }

    public static HelloResponse helloFromJson(JSONObject o) {
        HelloResponse r = new HelloResponse();
        r.protocolVersion = o.optInt("protocolVersion", 0);
        r.minCompatibleVersion = o.optInt("minCompatibleVersion", 0);
        r.serverId = s(o, "serverId");
        r.serverAppId = s(o, "serverAppId");
        r.serverBuildType = s(o, "serverBuildType");
        r.serverVersionName = s(o, "serverVersionName");
        r.deviceName = s(o, "deviceName");
        r.serverTimeMs = o.optLong("serverTimeMs", 0L);
        r.capabilities = sl(o, "capabilities");
        r.requiresPairing = o.optBoolean("requiresPairing", true);
        r.pairedWithClient = o.optBoolean("pairedWithClient", false);
        return r;
    }

    public static JSONObject toJson(PairRequest r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("clientId", r.clientId)
            .put("clientAppId", r.clientAppId)
            .put("clientVersionName", r.clientVersionName)
            .put("clientDeviceName", r.clientDeviceName);
        pne(o, "pin", r.pin);
        return o;
    }

    public static PairRequest pairReqFromJson(JSONObject o) {
        PairRequest r = new PairRequest();
        r.clientId = s(o, "clientId");
        r.clientAppId = s(o, "clientAppId");
        r.clientVersionName = s(o, "clientVersionName");
        r.clientDeviceName = s(o, "clientDeviceName");
        r.pin = ns(o, "pin");
        return r;
    }

    public static JSONObject toJson(PairResponse r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("pairSessionId", r.pairSessionId)
            .put("status", r.status)
            .put("expiresInSeconds", r.expiresInSeconds);
        po(o, "authToken", r.authToken);
        pne(o, "message", r.message);
        if (r.retryAfterSeconds > 0) o.put("retryAfterSeconds", r.retryAfterSeconds);
        return o;
    }

    public static PairResponse pairRespFromJson(JSONObject o) {
        PairResponse r = new PairResponse();
        r.pairSessionId = s(o, "pairSessionId");
        r.status = s(o, "status");
        r.expiresInSeconds = o.optInt("expiresInSeconds", 0);
        r.authToken = ns(o, "authToken");
        r.message = ns(o, "message");
        r.retryAfterSeconds = o.optInt("retryAfterSeconds", 0);
        return r;
    }

    public static JSONObject toJson(SessionBeginRequest r) throws JSONException {
        return new JSONObject()
            .put("peerId", r.peerId)
            .put("clientAppId", r.clientAppId)
            .put("clientVersionName", r.clientVersionName)
            .put("clientDeviceName", r.clientDeviceName)
            .put("lastServerEventSeq", r.lastServerEventSeq)
            .put("lastServerBrewSeq", r.lastServerBrewSeq)
            .put("lastSyncMs", r.lastSyncMs);
    }

    public static SessionBeginRequest beginReqFromJson(JSONObject o) {
        SessionBeginRequest r = new SessionBeginRequest();
        r.peerId = s(o, "peerId");
        r.clientAppId = s(o, "clientAppId");
        r.clientVersionName = s(o, "clientVersionName");
        r.clientDeviceName = s(o, "clientDeviceName");
        r.lastServerEventSeq = o.optLong("lastServerEventSeq", 0L);
        r.lastServerBrewSeq = o.optLong("lastServerBrewSeq", 0L);
        r.lastSyncMs = o.optLong("lastSyncMs", 0L);
        return r;
    }

    public static JSONObject toJson(ServerBeanSummary r) throws JSONException {
        return new JSONObject()
            .put("linkId", r.linkId)
            .put("localBeanId", r.localBeanId)
            .put("localBatchId", r.localBatchId)
            .put("name", r.name)
            .put("roastDateIso", r.roastDateIso)
            .put("initialMg", r.initialMg)
            .put("balanceMg", r.balanceMg)
            .put("archived", r.archived)
            .put("storageStatus", r.storageStatus);
    }

    public static ServerBeanSummary serverBeanFromJson(JSONObject o) {
        ServerBeanSummary r = new ServerBeanSummary();
        r.linkId = s(o, "linkId");
        r.localBeanId = s(o, "localBeanId");
        r.localBatchId = s(o, "localBatchId");
        r.name = s(o, "name");
        r.roastDateIso = s(o, "roastDateIso");
        r.initialMg = o.optLong("initialMg", 0L);
        r.balanceMg = o.optLong("balanceMg", 0L);
        r.archived = o.optBoolean("archived", false);
        r.storageStatus = s(o, "storageStatus");
        return r;
    }

    public static JSONObject toJson(SessionBeginResponse r) throws JSONException {
        JSONArray a = new JSONArray();
        for (ServerBeanSummary b : r.activeUnlinkedBeans) a.put(toJson(b));
        return new JSONObject()
            .put("sessionId", r.sessionId)
            .put("serverTimeMs", r.serverTimeMs)
            .put("isInitialLink", r.isInitialLink)
            .put("serverEventSeq", r.serverEventSeq)
            .put("serverBrewSeq", r.serverBrewSeq)
            .put("linkedCount", r.linkedCount)
            .put("activeUnlinkedBeans", a);
    }

    public static SessionBeginResponse beginRespFromJson(JSONObject o) {
        SessionBeginResponse r = new SessionBeginResponse();
        r.sessionId = s(o, "sessionId");
        r.serverTimeMs = o.optLong("serverTimeMs", 0L);
        r.isInitialLink = o.optBoolean("isInitialLink", false);
        r.serverEventSeq = o.optLong("serverEventSeq", 0L);
        r.serverBrewSeq = o.optLong("serverBrewSeq", 0L);
        r.linkedCount = o.optInt("linkedCount", 0);
        JSONArray a = o.optJSONArray("activeUnlinkedBeans");
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject it = a.optJSONObject(i);
            if (it != null) r.activeUnlinkedBeans.add(serverBeanFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(UnlinkedCellarBean r) throws JSONException {
        return new JSONObject()
            .put("externalBeanId", r.externalBeanId)
            .put("name", r.name)
            .put("roastDateIso", r.roastDateIso)
            .put("initialMg", r.initialMg)
            .put("balanceMg", r.balanceMg)
            .put("status", r.status);
    }

    public static UnlinkedCellarBean unlinkedCellarFromJson(JSONObject o) {
        UnlinkedCellarBean r = new UnlinkedCellarBean();
        r.externalBeanId = s(o, "externalBeanId");
        r.name = s(o, "name");
        r.roastDateIso = s(o, "roastDateIso");
        r.initialMg = o.optLong("initialMg", 0L);
        r.balanceMg = o.optLong("balanceMg", 0L);
        r.status = s(o, "status");
        return r;
    }

    public static JSONObject toJson(ReconcileLinksRequest r) throws JSONException {
        JSONArray a = new JSONArray();
        for (UnlinkedCellarBean b : r.unlinkedCellarBeans) a.put(toJson(b));
        JSONObject o = new JSONObject().put("peerId", r.peerId).put("unlinkedCellarBeans", a);
        pne(o, "sessionId", r.sessionId);
        return o;
    }

    public static ReconcileLinksRequest reconcileReqFromJson(JSONObject o) {
        ReconcileLinksRequest r = new ReconcileLinksRequest();
        r.peerId = s(o, "peerId");
        r.sessionId = s(o, "sessionId");
        JSONArray a = o.optJSONArray("unlinkedCellarBeans");
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject it = a.optJSONObject(i);
            if (it != null) r.unlinkedCellarBeans.add(unlinkedCellarFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(MatchedLink r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("linkId", r.linkId)
            .put("externalBeanId", r.externalBeanId)
            .put("localBeanId", r.localBeanId)
            .put("localBatchId", r.localBatchId)
            .put("reconcileDeltaMg", r.reconcileDeltaMg)
            .put("alignedBalanceMg", r.alignedBalanceMg);
        po(o, "reconcileEventId", r.reconcileEventId);
        return o;
    }

    public static MatchedLink matchedLinkFromJson(JSONObject o) {
        MatchedLink r = new MatchedLink();
        r.linkId = s(o, "linkId");
        r.externalBeanId = s(o, "externalBeanId");
        r.localBeanId = s(o, "localBeanId");
        r.localBatchId = s(o, "localBatchId");
        r.reconcileEventId = ns(o, "reconcileEventId");
        r.reconcileDeltaMg = o.optLong("reconcileDeltaMg", 0L);
        r.alignedBalanceMg = o.optLong("alignedBalanceMg", 0L);
        return r;
    }

    public static JSONObject toJson(ReconcileLinksResponse r) throws JSONException {
        JSONArray a = new JSONArray();
        for (MatchedLink m : r.matchedLinks) a.put(toJson(m));
        return new JSONObject().put("matchedLinks", a).put("unmatchedCellarBeanIds", ja(r.unmatchedCellarBeanIds));
    }

    public static ReconcileLinksResponse reconcileRespFromJson(JSONObject o) {
        ReconcileLinksResponse r = new ReconcileLinksResponse();
        JSONArray a = o.optJSONArray("matchedLinks");
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject it = a.optJSONObject(i);
            if (it != null) r.matchedLinks.add(matchedLinkFromJson(it));
        }
        r.unmatchedCellarBeanIds = sl(o, "unmatchedCellarBeanIds");
        return r;
    }

    public static JSONObject toJson(BeanSnapshotDto r) throws JSONException {
        JSONObject o = new JSONObject().put("linkId", r.linkId)
            .put("name", r.name).put("roaster", r.roaster).put("country", r.country)
            .put("region", r.region).put("farm", r.farm).put("process", r.process)
            .put("variety", r.variety).put("altitude", r.altitude).put("lotCode", r.lotCode)
            .put("roastLevel", r.roastLevel).put("roastDateIso", r.roastDateIso)
            .put("purchasedDateIso", r.purchasedDateIso).put("initialMg", r.initialMg)
            .put("balanceMg", r.balanceMg).put("currency", r.currency)
            .put("storageStatus", r.storageStatus).put("archived", r.archived)
            .put("brewStyle", r.brewStyle).put("pinned", r.pinned)
            .put("flavorNotes", ja(r.flavorNotes)).put("brewNotes", r.brewNotes)
            .put("remark", r.remark).put("fieldUpdatedAtMs", jlm(r.fieldUpdatedAtMs));
        pne(o, "externalBeanId", r.externalBeanId); pne(o, "localBeanId", r.localBeanId); pne(o, "localBatchId", r.localBatchId);
        if (r.roastDateCleared) o.put("roastDateCleared", true);
        pne(o, "openedOnIso", r.openedOnIso); pne(o, "defaultCurveName", r.defaultCurveName); pne(o, "lastGrind", r.lastGrind);
        po(o, "agtron", r.agtron); po(o, "restDays", r.restDays); po(o, "peakDays", r.peakDays);
        po(o, "defaultDoseMg", r.defaultDoseMg); po(o, "priceCents", r.priceCents); po(o, "rating", r.rating);
        return o;
    }

    public static BeanSnapshotDto beanFromJson(JSONObject o) {
        BeanSnapshotDto r = new BeanSnapshotDto();
        r.linkId = s(o, "linkId");
        r.externalBeanId = s(o, "externalBeanId");
        r.localBeanId = s(o, "localBeanId");
        r.localBatchId = s(o, "localBatchId");
        r.name = s(o, "name");
        r.roaster = s(o, "roaster");
        r.country = s(o, "country");
        r.region = s(o, "region");
        r.farm = s(o, "farm");
        r.process = s(o, "process");
        r.variety = s(o, "variety");
        r.altitude = s(o, "altitude");
        r.lotCode = s(o, "lotCode");
        r.roastLevel = s(o, "roastLevel");
        r.agtron = ni(o, "agtron");
        r.roastDateIso = s(o, "roastDateIso");
        r.roastDateCleared = o.optBoolean("roastDateCleared", false);
        r.purchasedDateIso = s(o, "purchasedDateIso");
        r.openedOnIso = s(o, "openedOnIso");
        r.restDays = ni(o, "restDays");
        r.peakDays = ni(o, "peakDays");
        r.initialMg = o.optLong("initialMg", 0L);
        r.balanceMg = o.optLong("balanceMg", 0L);
        r.defaultDoseMg = nl(o, "defaultDoseMg");
        r.priceCents = nl(o, "priceCents");
        String cur = s(o, "currency");
        r.currency = cur.isEmpty() ? "CNY" : cur;
        String st = s(o, "storageStatus");
        r.storageStatus = st.isEmpty() ? SyncProtocol.STATUS_STOCK : st;
        r.archived = o.optBoolean("archived", SyncProtocol.isArchivedStorageStatus(r.storageStatus));
        r.brewStyle = s(o, "brewStyle");
        r.rating = ni(o, "rating");
        r.pinned = o.optBoolean("pinned", false);
        r.flavorNotes = sl(o, "flavorNotes");
        r.brewNotes = s(o, "brewNotes");
        r.remark = s(o, "remark");
        r.defaultCurveName = s(o, "defaultCurveName");
        r.lastGrind = s(o, "lastGrind");
        r.fieldUpdatedAtMs = lm(o, "fieldUpdatedAtMs");
        return r;
    }

    public static JSONObject toJson(SyncBeansRequest r) throws JSONException {
        JSONArray a = new JSONArray();
        for (BeanSnapshotDto b : r.beans) a.put(toJson(b));
        JSONObject o = new JSONObject().put("peerId", r.peerId).put("sinceMs", r.sinceMs).put("beans", a);
        pne(o, "sessionId", r.sessionId);
        return o;
    }

    public static SyncBeansRequest syncBeansReqFromJson(JSONObject o) {
        SyncBeansRequest r = new SyncBeansRequest();
        r.peerId = s(o, "peerId");
        r.sessionId = s(o, "sessionId");
        r.sinceMs = o.optLong("sinceMs", 0L);
        JSONArray a = o.optJSONArray("beans");
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject it = a.optJSONObject(i);
            if (it != null) r.beans.add(beanFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(SyncBeansResponse r) throws JSONException {
        JSONArray m = new JSONArray();
        for (BeanSnapshotDto b : r.mergedBeans) m.put(toJson(b));
        JSONArray n = new JSONArray();
        for (BeanSnapshotDto b : r.newFromServer) n.put(toJson(b));
        return new JSONObject().put("mergedBeans", m).put("newFromServer", n);
    }

    public static SyncBeansResponse syncBeansRespFromJson(JSONObject o) {
        SyncBeansResponse r = new SyncBeansResponse();
        JSONArray m = o.optJSONArray("mergedBeans");
        if (m != null) for (int i = 0; i < m.length(); i++) {
            JSONObject it = m.optJSONObject(i);
            if (it != null) r.mergedBeans.add(beanFromJson(it));
        }
        JSONArray n = o.optJSONArray("newFromServer");
        if (n != null) for (int i = 0; i < n.length(); i++) {
            JSONObject it = n.optJSONObject(i);
            if (it != null) r.newFromServer.add(beanFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(LedgerEventDto r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("eventId", r.eventId).put("linkId", r.linkId).put("kind", r.kind)
            .put("deltaMg", r.deltaMg).put("occurredAtMs", r.occurredAtMs);
        po(o, "shotId", r.shotId);
        po(o, "reason", r.reason);
        return o;
    }

    public static LedgerEventDto ledgerEventFromJson(JSONObject o) {
        LedgerEventDto r = new LedgerEventDto();
        r.eventId = s(o, "eventId");
        r.linkId = s(o, "linkId");
        r.kind = s(o, "kind");
        r.deltaMg = o.optLong("deltaMg", 0L);
        r.occurredAtMs = o.optLong("occurredAtMs", 0L);
        r.shotId = ns(o, "shotId");
        r.reason = ns(o, "reason");
        return r;
    }

    public static JSONObject toJson(SyncWarningDto r) throws JSONException {
        return new JSONObject().put("code", r.code).put("linkId", r.linkId).put("eventId", r.eventId).put("message", r.message);
    }

    public static SyncWarningDto warningFromJson(JSONObject o) {
        return new SyncWarningDto(s(o, "code"), s(o, "linkId"), s(o, "eventId"), s(o, "message"));
    }

    public static JSONObject toJson(SyncLedgerRequest r) throws JSONException {
        JSONArray a = new JSONArray();
        for (LedgerEventDto e : r.clientEvents) a.put(toJson(e));
        JSONObject o = new JSONObject().put("peerId", r.peerId).put("sinceServerEventSeq", r.sinceServerEventSeq).put("clientEvents", a);
        pne(o, "sessionId", r.sessionId);
        return o;
    }

    public static SyncLedgerRequest syncLedgerReqFromJson(JSONObject o) {
        SyncLedgerRequest r = new SyncLedgerRequest();
        r.peerId = s(o, "peerId");
        r.sessionId = s(o, "sessionId");
        r.sinceServerEventSeq = o.optLong("sinceServerEventSeq", 0L);
        JSONArray a = o.optJSONArray("clientEvents");
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject it = a.optJSONObject(i);
            if (it != null) r.clientEvents.add(ledgerEventFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(SyncLedgerResponse r) throws JSONException {
        JSONArray w = new JSONArray();
        for (SyncWarningDto it : r.warnings) w.put(toJson(it));
        JSONArray se = new JSONArray();
        for (LedgerEventDto it : r.serverEvents) se.put(toJson(it));
        return new JSONObject()
            .put("serverEventSeq", r.serverEventSeq)
            .put("appliedClientEventIds", ja(r.appliedClientEventIds))
            .put("warnings", w)
            .put("serverEvents", se);
    }

    public static SyncLedgerResponse syncLedgerRespFromJson(JSONObject o) {
        SyncLedgerResponse r = new SyncLedgerResponse();
        r.serverEventSeq = o.optLong("serverEventSeq", 0L);
        r.appliedClientEventIds = sl(o, "appliedClientEventIds");
        JSONArray w = o.optJSONArray("warnings");
        if (w != null) for (int i = 0; i < w.length(); i++) {
            JSONObject it = w.optJSONObject(i);
            if (it != null) r.warnings.add(warningFromJson(it));
        }
        JSONArray se = o.optJSONArray("serverEvents");
        if (se != null) for (int i = 0; i < se.length(); i++) {
            JSONObject it = se.optJSONObject(i);
            if (it != null) r.serverEvents.add(ledgerEventFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(BrewNoteUpdateDto r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("shotId", r.shotId).put("taste", r.taste).put("grind", r.grind).put("notesUpdatedAtMs", r.notesUpdatedAtMs);
        po(o, "rating", r.rating);
        pne(o, "curveExpectation", r.curveExpectation);
        pne(o, "nextAdjustment", r.nextAdjustment);
        return o;
    }

    public static BrewNoteUpdateDto noteUpdateFromJson(JSONObject o) {
        BrewNoteUpdateDto r = new BrewNoteUpdateDto();
        r.shotId = s(o, "shotId");
        r.rating = ni(o, "rating");
        r.taste = s(o, "taste");
        r.grind = s(o, "grind");
        r.curveExpectation = s(o, "curveExpectation");
        r.nextAdjustment = s(o, "nextAdjustment");
        r.notesUpdatedAtMs = o.optLong("notesUpdatedAtMs", 0L);
        return r;
    }

    public static JSONObject toJson(BrewRecordDto r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("shotId", r.shotId).put("linkId", r.linkId).put("reverted", r.reverted)
            .put("startedAtMs", r.startedAtMs).put("endedAtMs", r.endedAtMs)
            .put("mode", r.mode).put("curveId", r.curveId).put("curveName", r.curveName)
            .put("doseMg", r.doseMg).put("durationSeconds", r.durationSeconds)
            .put("durationSource", r.durationSource).put("tempCompensated", r.tempCompensated)
            .put("grind", r.grind).put("taste", r.taste)
            .put("curveExpectation", r.curveExpectation).put("nextAdjustment", r.nextAdjustment);
        pne(o, "recipeShareUrl", r.recipeShareUrl);
        po(o, "deductEventId", r.deductEventId);
        po(o, "deductedDoseMg", r.deductedDoseMg);
        if (r.stockAlreadySettled) o.put("stockAlreadySettled", true);
        if (r.historicalBackfill) o.put("historicalBackfill", true);
        po(o, "yieldHundredthsGram", r.yieldHundredthsGram);
        po(o, "totalWaterTenthsMl", r.totalWaterTenthsMl);
        po(o, "targetTempC", r.targetTempC);
        po(o, "measuredTempAvgHundredthsC", r.measuredTempAvgHundredthsC);
        po(o, "measuredTempEndHundredthsC", r.measuredTempEndHundredthsC);
        po(o, "peakPressureTenthsBar", r.peakPressureTenthsBar);
        po(o, "avgPressureTenthsBar", r.avgPressureTenthsBar);
        po(o, "avgMachineFlowTenthsMlPerSec", r.avgMachineFlowTenthsMlPerSec);
        po(o, "avgCupFlowHundredthsGps", r.avgCupFlowHundredthsGps);
        po(o, "firstDropMs", r.firstDropMs);
        po(o, "rating", r.rating);
        po(o, "notesUpdatedAtMs", r.notesUpdatedAtMs);
        return o;
    }

    public static BrewRecordDto brewFromJson(JSONObject o) {
        BrewRecordDto r = new BrewRecordDto();
        r.shotId = s(o, "shotId");
        r.linkId = s(o, "linkId");
        r.reverted = o.optBoolean("reverted", false);
        r.deductEventId = ns(o, "deductEventId");
        r.startedAtMs = o.optLong("startedAtMs", 0L);
        r.endedAtMs = o.optLong("endedAtMs", 0L);
        String m = s(o, "mode");
        r.mode = m.isEmpty() ? SyncProtocol.BREW_MODE_ESPRESSO : m;
        r.curveId = s(o, "curveId");
        r.curveName = s(o, "curveName");
        r.recipeShareUrl = s(o, "recipeShareUrl");
        r.doseMg = o.optLong("doseMg", 0L);
        r.deductedDoseMg = nl(o, "deductedDoseMg");
        r.stockAlreadySettled = o.optBoolean("stockAlreadySettled", false);
        r.historicalBackfill = o.optBoolean("historicalBackfill", false);
        r.yieldHundredthsGram = ni(o, "yieldHundredthsGram");
        r.totalWaterTenthsMl = ni(o, "totalWaterTenthsMl");
        r.durationSeconds = o.optInt("durationSeconds", 0);
        String ds = s(o, "durationSource");
        r.durationSource = ds.isEmpty() ? SyncProtocol.DURATION_SOURCE_MACHINE : ds;
        r.targetTempC = ni(o, "targetTempC");
        r.measuredTempAvgHundredthsC = ni(o, "measuredTempAvgHundredthsC");
        r.measuredTempEndHundredthsC = ni(o, "measuredTempEndHundredthsC");
        r.tempCompensated = o.optBoolean("tempCompensated", false);
        r.peakPressureTenthsBar = ni(o, "peakPressureTenthsBar");
        r.avgPressureTenthsBar = ni(o, "avgPressureTenthsBar");
        r.avgMachineFlowTenthsMlPerSec = ni(o, "avgMachineFlowTenthsMlPerSec");
        r.avgCupFlowHundredthsGps = ni(o, "avgCupFlowHundredthsGps");
        r.firstDropMs = nl(o, "firstDropMs");
        r.grind = s(o, "grind");
        r.taste = s(o, "taste");
        r.curveExpectation = s(o, "curveExpectation");
        r.nextAdjustment = s(o, "nextAdjustment");
        r.rating = ni(o, "rating");
        r.notesUpdatedAtMs = nl(o, "notesUpdatedAtMs");
        return r;
    }

    public static JSONObject toJson(RevertedShotDto r) throws JSONException {
        return new JSONObject().put("shotId", r.shotId).put("revertEventId", r.revertEventId).put("revertedAtMs", r.revertedAtMs);
    }

    public static RevertedShotDto revertedShotFromJson(JSONObject o) {
        return new RevertedShotDto(s(o, "shotId"), s(o, "revertEventId"), o.optLong("revertedAtMs", 0L));
    }

    public static JSONObject toJson(SyncBrewsRequest r) throws JSONException {
        JSONArray a = new JSONArray();
        for (BrewNoteUpdateDto u : r.clientNoteUpdates) a.put(toJson(u));
        JSONObject o = new JSONObject().put("peerId", r.peerId).put("sinceBrewSeq", r.sinceBrewSeq).put("clientNoteUpdates", a);
        pne(o, "sessionId", r.sessionId);
        return o;
    }

    public static SyncBrewsRequest syncBrewsReqFromJson(JSONObject o) {
        SyncBrewsRequest r = new SyncBrewsRequest();
        r.peerId = s(o, "peerId");
        r.sessionId = s(o, "sessionId");
        r.sinceBrewSeq = o.optLong("sinceBrewSeq", 0L);
        JSONArray a = o.optJSONArray("clientNoteUpdates");
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject it = a.optJSONObject(i);
            if (it != null) r.clientNoteUpdates.add(noteUpdateFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(SyncBrewsResponse r) throws JSONException {
        JSONArray b = new JSONArray();
        for (BrewRecordDto it : r.brews) b.put(toJson(it));
        JSONArray rv = new JSONArray();
        for (RevertedShotDto it : r.revertedShots) rv.put(toJson(it));
        JSONArray nu = new JSONArray();
        for (BrewNoteUpdateDto it : r.noteUpdatesFromServer) nu.put(toJson(it));
        return new JSONObject().put("brewSeq", r.brewSeq).put("brews", b).put("revertedShots", rv).put("noteUpdatesFromServer", nu);
    }

    public static SyncBrewsResponse syncBrewsRespFromJson(JSONObject o) {
        SyncBrewsResponse r = new SyncBrewsResponse();
        r.brewSeq = o.optLong("brewSeq", 0L);
        JSONArray b = o.optJSONArray("brews");
        if (b != null) for (int i = 0; i < b.length(); i++) {
            JSONObject it = b.optJSONObject(i);
            if (it != null) r.brews.add(brewFromJson(it));
        }
        JSONArray rv = o.optJSONArray("revertedShots");
        if (rv != null) for (int i = 0; i < rv.length(); i++) {
            JSONObject it = rv.optJSONObject(i);
            if (it != null) r.revertedShots.add(revertedShotFromJson(it));
        }
        JSONArray nu = o.optJSONArray("noteUpdatesFromServer");
        if (nu != null) for (int i = 0; i < nu.length(); i++) {
            JSONObject it = nu.optJSONObject(i);
            if (it != null) r.noteUpdatesFromServer.add(noteUpdateFromJson(it));
        }
        return r;
    }

    public static JSONObject toJson(SessionCommitRequest r) throws JSONException {
        JSONObject o = new JSONObject()
            .put("peerId", r.peerId)
            .put("ackedServerEventSeq", r.ackedServerEventSeq)
            .put("ackedServerBrewSeq", r.ackedServerBrewSeq)
            .put("clientSyncMs", r.clientSyncMs)
            .put("ackedShotIds", ja(r.ackedShotIds))
            .put("ackedRevertShotIds", ja(r.ackedRevertShotIds));
        pne(o, "sessionId", r.sessionId);
        return o;
    }

    public static SessionCommitRequest commitReqFromJson(JSONObject o) {
        SessionCommitRequest r = new SessionCommitRequest();
        r.peerId = s(o, "peerId");
        r.sessionId = s(o, "sessionId");
        r.ackedServerEventSeq = o.optLong("ackedServerEventSeq", 0L);
        r.ackedServerBrewSeq = o.optLong("ackedServerBrewSeq", 0L);
        r.clientSyncMs = o.optLong("clientSyncMs", 0L);
        r.ackedShotIds = sl(o, "ackedShotIds");
        r.ackedRevertShotIds = sl(o, "ackedRevertShotIds");
        return r;
    }

    public static JSONObject toJson(SessionCommitResponse r) throws JSONException {
        return new JSONObject()
            .put("committed", r.committed)
            .put("serverTimeMs", r.serverTimeMs)
            .put("committedEventSeq", r.committedEventSeq)
            .put("committedBrewSeq", r.committedBrewSeq);
    }

    public static SessionCommitResponse commitRespFromJson(JSONObject o) {
        SessionCommitResponse r = new SessionCommitResponse();
        r.committed = o.optBoolean("committed", false);
        r.serverTimeMs = o.optLong("serverTimeMs", 0L);
        r.committedEventSeq = o.optLong("committedEventSeq", 0L);
        r.committedBrewSeq = o.optLong("committedBrewSeq", 0L);
        return r;
    }

    // ---- Pure Data POJOs ----

    public static final class HelloResponse {
        public int protocolVersion = SyncProtocol.PROTOCOL_VERSION, minCompatibleVersion = SyncProtocol.MIN_COMPATIBLE_VERSION;
        public String serverId = "", serverAppId = "", serverBuildType = "", serverVersionName = "", deviceName = "";
        public long serverTimeMs;
        public List<String> capabilities = new ArrayList<String>(SyncProtocol.DEFAULT_CAPABILITIES);
        public boolean requiresPairing = true, pairedWithClient;
    }

    public static final class PairRequest {
        public String clientId = "", clientAppId = "", clientVersionName = "", clientDeviceName = "", pin;
    }

    public static final class PairResponse {
        public String pairSessionId = "", status = "", authToken, message;
        public int expiresInSeconds, retryAfterSeconds;
    }

    public static final class SessionBeginRequest {
        public String peerId = "", clientAppId = "", clientVersionName = "", clientDeviceName = "";
        public long lastServerEventSeq, lastServerBrewSeq, lastSyncMs;
    }

    public static final class ServerBeanSummary {
        public String linkId = "", localBeanId = "", localBatchId = "", name = "", roastDateIso = "", storageStatus = SyncProtocol.STATUS_STOCK;
        public long initialMg, balanceMg;
        public boolean archived;
    }

    public static final class SessionBeginResponse {
        public String sessionId = "";
        public long serverTimeMs, serverEventSeq, serverBrewSeq;
        public boolean isInitialLink;
        public int linkedCount;
        public List<ServerBeanSummary> activeUnlinkedBeans = new ArrayList<ServerBeanSummary>();
    }

    public static final class UnlinkedCellarBean {
        public String externalBeanId = "", name = "", roastDateIso = "", status = SyncProtocol.STATUS_STOCK;
        public long initialMg, balanceMg;
    }

    public static final class ReconcileLinksRequest {
        public String peerId = "", sessionId = "";
        public List<UnlinkedCellarBean> unlinkedCellarBeans = new ArrayList<UnlinkedCellarBean>();
    }

    public static final class MatchedLink {
        public String linkId = "", externalBeanId = "", localBeanId = "", localBatchId = "", reconcileEventId;
        public long reconcileDeltaMg, alignedBalanceMg;
    }

    public static final class ReconcileLinksResponse {
        public List<MatchedLink> matchedLinks = new ArrayList<MatchedLink>();
        public List<String> unmatchedCellarBeanIds = new ArrayList<String>();
    }

    public static final class BeanSnapshotDto implements Cloneable {
        public String linkId = "", externalBeanId = "", localBeanId = "", localBatchId = "";
        public String name = "", roaster = "", country = "", region = "", farm = "", process = "";
        public String variety = "", altitude = "", lotCode = "", roastLevel = "", roastDateIso = "";
        public String purchasedDateIso = "", openedOnIso = "", currency = "CNY", storageStatus = SyncProtocol.STATUS_STOCK;
        public String brewStyle = "", brewNotes = "", remark = "", defaultCurveName = "", lastGrind = "";
        public Integer agtron, restDays, peakDays, rating;
        public Long defaultDoseMg, priceCents;
        public long initialMg, balanceMg;
        public boolean roastDateCleared, archived, pinned;
        public List<String> flavorNotes = new ArrayList<String>();
        public Map<String, Long> fieldUpdatedAtMs = new LinkedHashMap<String, Long>();

        @Override
        public BeanSnapshotDto clone() {
            try { return (BeanSnapshotDto) super.clone(); } catch (CloneNotSupportedException e) { throw new AssertionError(e); }
        }
    }

    public static final class SyncBeansRequest {
        public String peerId = "", sessionId = "";
        public long sinceMs;
        public List<BeanSnapshotDto> beans = new ArrayList<BeanSnapshotDto>();
    }

    public static final class SyncBeansResponse {
        public List<BeanSnapshotDto> mergedBeans = new ArrayList<BeanSnapshotDto>();
        public List<BeanSnapshotDto> newFromServer = new ArrayList<BeanSnapshotDto>();
    }

    public static final class LedgerEventDto {
        public String eventId = "", linkId = "", kind = "", shotId, reason;
        public long deltaMg, occurredAtMs;
    }

    public static final class SyncWarningDto {
        public String code = "", linkId = "", eventId = "", message = "";
        public SyncWarningDto() {}
        public SyncWarningDto(String c, String l, String e, String m) { code = c; linkId = l; eventId = e; message = m; }
    }

    public static final class SyncLedgerRequest {
        public String peerId = "", sessionId = "";
        public long sinceServerEventSeq;
        public List<LedgerEventDto> clientEvents = new ArrayList<LedgerEventDto>();
    }

    public static final class SyncLedgerResponse {
        public long serverEventSeq;
        public List<String> appliedClientEventIds = new ArrayList<String>();
        public List<SyncWarningDto> warnings = new ArrayList<SyncWarningDto>();
        public List<LedgerEventDto> serverEvents = new ArrayList<LedgerEventDto>();
    }

    public static final class BrewNoteUpdateDto {
        public String shotId = "", taste = "", grind = "", curveExpectation = "", nextAdjustment = "";
        public Integer rating;
        public long notesUpdatedAtMs;
    }

    public static final class BrewRecordDto {
        public String shotId = "", linkId = "", deductEventId, mode = SyncProtocol.BREW_MODE_ESPRESSO;
        public String curveId = "", curveName = "", recipeShareUrl = "", durationSource = SyncProtocol.DURATION_SOURCE_MACHINE;
        public String grind = "", taste = "", curveExpectation = "", nextAdjustment = "";
        public long startedAtMs, endedAtMs, doseMg;
        public Long deductedDoseMg;
        public int durationSeconds;
        public boolean reverted, tempCompensated, stockAlreadySettled, historicalBackfill;
        public Integer yieldHundredthsGram, totalWaterTenthsMl, targetTempC;
        public Integer measuredTempAvgHundredthsC, measuredTempEndHundredthsC;
        public Integer peakPressureTenthsBar, avgPressureTenthsBar, avgMachineFlowTenthsMlPerSec, avgCupFlowHundredthsGps, rating;
        public Long firstDropMs, notesUpdatedAtMs;
    }

    public static final class RevertedShotDto {
        public String shotId = "", revertEventId = "";
        public long revertedAtMs;
        public RevertedShotDto() {}
        public RevertedShotDto(String s, String e, long t) { shotId = s; revertEventId = e; revertedAtMs = t; }
    }

    public static final class SyncBrewsRequest {
        public String peerId = "", sessionId = "";
        public long sinceBrewSeq;
        public List<BrewNoteUpdateDto> clientNoteUpdates = new ArrayList<BrewNoteUpdateDto>();
    }

    public static final class SyncBrewsResponse {
        public long brewSeq;
        public List<BrewRecordDto> brews = new ArrayList<BrewRecordDto>();
        public List<RevertedShotDto> revertedShots = new ArrayList<RevertedShotDto>();
        public List<BrewNoteUpdateDto> noteUpdatesFromServer = new ArrayList<BrewNoteUpdateDto>();
    }

    public static final class SessionCommitRequest {
        public String peerId = "", sessionId = "";
        public long ackedServerEventSeq, ackedServerBrewSeq, clientSyncMs;
        public List<String> ackedShotIds = new ArrayList<String>();
        public List<String> ackedRevertShotIds = new ArrayList<String>();
    }

    public static final class SessionCommitResponse {
        public boolean committed;
        public long serverTimeMs, committedEventSeq, committedBrewSeq;
    }
}
