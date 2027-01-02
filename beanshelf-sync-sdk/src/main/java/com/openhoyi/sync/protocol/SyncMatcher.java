package com.openhoyi.sync.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java 8 (API 21 safe) shared algorithms for:
 * 1) Existing bean auto-claiming by normalized name + roast date / initial weight;
 * 2) Field-level LWW metadata merging with deterministic tie-breaking;
 * 3) Flavor separator bridging ("、" <-> " · ");
 * 4) Positive-first + balance >= 0 floor-clamp ledger convergence planning.
 */
public final class SyncMatcher {
    private final Map<String, Long> lTs;
    private final Map<String, Long> rTs;
    private final Map<String, Long> mTs = new LinkedHashMap<String, Long>();
    private boolean localChanged;
    private boolean remoteChanged;

    private SyncMatcher(Map<String, Long> lTs, Map<String, Long> rTs) {
        this.lTs = lTs != null ? lTs : Collections.<String, Long>emptyMap();
        this.rTs = rTs != null ? rTs : Collections.<String, Long>emptyMap();
    }

    public static final long INITIAL_WEIGHT_TOLERANCE_MG = 5_000L;

    /**
     * Normalizes a bean name for matching: trims, converts fullwidth ASCII to halfwidth,
     * lowercases, and strips whitespace and common separators (- _ · / • ・ – —).
     */
    public static String normalizeName(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u3000') {
                continue;
            }
            if (c >= '\uFF01' && c <= '\uFF5E') {
                c = (char) (c - 0xFEE0);
            }
            if (Character.isWhitespace(c)) continue;
            if (c == '-' || c == '_' || c == '·' || c == '/' || c == '•' || c == '・' || c == '–' || c == '—') {
                continue;
            }
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /**
     * Parses strict ISO date "YYYY-MM-DD" to epoch day without java.time (Android API 21 safe).
     * Returns Long.MIN_VALUE if null, empty, or invalid.
     */
    public static long parseIsoEpochDay(String iso) {
        if (iso == null || iso.length() != 10 || iso.charAt(4) != '-' || iso.charAt(7) != '-') {
            return Long.MIN_VALUE;
        }
        int y, m, d;
        try {
            y = Integer.parseInt(iso.substring(0, 4));
            m = Integer.parseInt(iso.substring(5, 7));
            d = Integer.parseInt(iso.substring(8, 10));
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
        if (m < 1 || m > 12 || d < 1 || d > 31) return Long.MIN_VALUE;
        // Howard Hinnant civil-from-days inverse algorithm
        long yr = m <= 2 ? (long) y - 1 : (long) y;
        long era = (yr >= 0 ? yr : yr - 399) / 400;
        long yoe = yr - era * 400;
        long doy = (153L * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146097 + doe - 719468;
    }

    /** Returns absolute days between two ISO dates, or -1 if either is unset/invalid. */
    public static long absDaysBetweenIso(String isoA, String isoB) {
        long a = parseIsoEpochDay(isoA);
        long b = parseIsoEpochDay(isoB);
        if (a == Long.MIN_VALUE || b == Long.MIN_VALUE) return -1L;
        return Math.abs(a - b);
    }

    /** Splits flavor notes separated by "、", "，", ",", ";", "；", "·", "•", or newlines. */
    public static List<String> splitFlavorNotes(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null || raw.isEmpty()) return out;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '、' || c == '，' || c == ',' || c == ';' || c == '；'
                || c == '\n' || c == '\r' || c == '·' || c == '•' || c == '・') {
                String token = cur.toString().trim();
                if (!token.isEmpty()) out.add(token);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String last = cur.toString().trim();
        if (!last.isEmpty()) out.add(last);
        return out;
    }

    /** Joins flavor notes for OpenHOYI (" · "), safely truncating within maxChars. */
    public static String joinFlavorForOpenHoyi(List<String> notes, int maxChars) {
        if (notes == null || notes.isEmpty() || maxChars <= 0) return "";
        StringBuilder sb = new StringBuilder();
        for (String item : notes) {
            if (item == null) continue;
            String t = item.trim();
            if (t.isEmpty()) continue;
            if (sb.length() == 0) {
                if (t.length() > maxChars) return t.substring(0, maxChars);
                sb.append(t);
            } else {
                if (sb.length() + 3 + t.length() > maxChars) break;
                sb.append(" · ").append(t);
            }
        }
        return sb.toString();
    }

    /** Joins flavor notes for BeanShelf ("、"). */
    public static String joinFlavorForBeanShelf(List<String> notes) {
        if (notes == null || notes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String item : notes) {
            if (item == null) continue;
            String t = item.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append('、');
            sb.append(t);
        }
        return sb.toString();
    }

    public static final class MatchPair {
        public final SyncDtos.UnlinkedCellarBean cellarBean;
        public final SyncDtos.ServerBeanSummary serverBean;
        public final long roastDayDiff;

        public MatchPair(SyncDtos.UnlinkedCellarBean cellarBean, SyncDtos.ServerBeanSummary serverBean, long roastDayDiff) {
            this.cellarBean = cellarBean;
            this.serverBean = serverBean;
            this.roastDayDiff = roastDayDiff;
        }
    }

    /**
     * Strong auto-claiming matcher shared across both ends.
     * Matches unlinked BeanShelf STOCK/CHILLED beans to unlinked OpenHOYI batches 1:1.
     */
    public static List<MatchPair> matchExistingBeans(
        List<SyncDtos.UnlinkedCellarBean> cellarBeans,
        List<SyncDtos.ServerBeanSummary> serverBeans
    ) {
        List<MatchPair> matched = new ArrayList<MatchPair>();
        if (cellarBeans == null || serverBeans == null || cellarBeans.isEmpty() || serverBeans.isEmpty()) {
            return matched;
        }
        Set<String> claimedBatchIds = new HashSet<String>();
        for (SyncDtos.UnlinkedCellarBean cb : cellarBeans) {
            if (cb == null || cb.externalBeanId == null || cb.externalBeanId.isEmpty()) continue;
            if (!SyncProtocol.isSyncEligibleNewCellarStatus(cb.status)) continue;
            String normCellar = normalizeName(cb.name);
            if (normCellar.isEmpty()) continue;
            long cellarRoastDay = parseIsoEpochDay(cb.roastDateIso);

            SyncDtos.ServerBeanSummary best = null;
            long bestDayDiff = Long.MAX_VALUE;
            long bestBalanceDiff = Long.MAX_VALUE;

            for (SyncDtos.ServerBeanSummary sb : serverBeans) {
                if (sb == null || sb.localBatchId == null || sb.localBatchId.isEmpty()) continue;
                if (sb.linkId != null && !sb.linkId.isEmpty()) continue;
                if (claimedBatchIds.contains(sb.localBatchId)) continue;
                if (!normCellar.equals(normalizeName(sb.name))) continue;

                long serverRoastDay = parseIsoEpochDay(sb.roastDateIso);
                long dayDiff;
                if (cellarRoastDay != Long.MIN_VALUE && serverRoastDay != Long.MIN_VALUE) {
                    dayDiff = Math.abs(cellarRoastDay - serverRoastDay);
                    if (dayDiff > 1L) continue;
                } else if (cellarRoastDay == Long.MIN_VALUE && serverRoastDay == Long.MIN_VALUE) {
                    if (Math.abs(cb.initialMg - sb.initialMg) > INITIAL_WEIGHT_TOLERANCE_MG) continue;
                    dayDiff = 0L;
                } else {
                    continue;
                }

                long balanceDiff = Math.abs(cb.balanceMg - sb.balanceMg);
                if (isBetterCandidate(sb, dayDiff, balanceDiff, best, bestDayDiff, bestBalanceDiff)) {
                    best = sb;
                    bestDayDiff = dayDiff;
                    bestBalanceDiff = balanceDiff;
                }
            }

            if (best != null) {
                claimedBatchIds.add(best.localBatchId);
                matched.add(new MatchPair(cb, best, bestDayDiff));
            }
        }
        return matched;
    }

    private static boolean isBetterCandidate(
        SyncDtos.ServerBeanSummary cand,
        long candDayDiff,
        long candBalanceDiff,
        SyncDtos.ServerBeanSummary best,
        long bestDayDiff,
        long bestBalanceDiff
    ) {
        if (best == null) return true;
        if (cand.archived != best.archived) return !cand.archived;
        if (candDayDiff != bestDayDiff) return candDayDiff < bestDayDiff;
        if (candBalanceDiff != bestBalanceDiff) return candBalanceDiff < bestBalanceDiff;
        return cand.localBatchId.compareTo(best.localBatchId) < 0;
    }

    public static final class BeanMergeResult {
        public final SyncDtos.BeanSnapshotDto merged;
        public final boolean localChanged;
        public final boolean remoteChanged;

        public BeanMergeResult(SyncDtos.BeanSnapshotDto merged, boolean localChanged, boolean remoteChanged) {
            this.merged = merged;
            this.localChanged = localChanged;
            this.remoteChanged = remoteChanged;
        }
    }

    /**
     * Field-level Last-Write-Wins merge between OpenHOYI (local) and BeanShelf (remote).
     * When timestamps tie and values differ: prefers non-empty value; if both non-empty,
     * tie-breaker is remote (BeanShelf as archive primary source).
     */
    public static BeanMergeResult mergeBeanFieldsLww(
        SyncDtos.BeanSnapshotDto local,
        SyncDtos.BeanSnapshotDto remote
    ) {
        SyncDtos.BeanSnapshotDto out = local.clone();
        out.flavorNotes = new ArrayList<String>(local.flavorNotes);
        out.linkId = !remote.linkId.isEmpty() ? remote.linkId : local.linkId;
        if (!remote.externalBeanId.isEmpty()) out.externalBeanId = remote.externalBeanId;
        if (!local.localBeanId.isEmpty()) out.localBeanId = local.localBeanId;
        if (!local.localBatchId.isEmpty()) out.localBatchId = local.localBatchId;
        out.defaultCurveName = local.defaultCurveName;
        out.lastGrind = local.lastGrind;
        out.openedOnIso = local.openedOnIso;
        out.initialMg = local.initialMg > 0 ? local.initialMg : remote.initialMg;
        out.balanceMg = local.balanceMg;

        SyncMatcher m = new SyncMatcher(local.fieldUpdatedAtMs, remote.fieldUpdatedAtMs);
        out.name = m.str("name", local.name, remote.name);
        out.roaster = m.str("roaster", local.roaster, remote.roaster);
        out.country = m.str("country", local.country, remote.country);
        out.region = m.str("region", local.region, remote.region);
        out.farm = m.str("farm", local.farm, remote.farm);
        out.process = m.str("process", local.process, remote.process);
        out.variety = m.str("variety", local.variety, remote.variety);
        out.altitude = m.str("altitude", local.altitude, remote.altitude);
        out.lotCode = m.str("lotCode", local.lotCode, remote.lotCode);
        out.roastLevel = m.str("roastLevel", local.roastLevel, remote.roastLevel);
        out.agtron = m.obj("agtron", local.agtron, remote.agtron);

        if (m.choose("roastDateIso", !isEmpty(local.roastDateIso), !isEmpty(remote.roastDateIso),
            safeEq(local.roastDateIso, remote.roastDateIso)) > 0) {
            out.roastDateIso = safe(remote.roastDateIso);
            out.roastDateCleared = remote.roastDateCleared || isEmpty(remote.roastDateIso);
        } else {
            out.roastDateIso = safe(local.roastDateIso);
            out.roastDateCleared = local.roastDateCleared;
        }

        out.restDays = m.obj("restDays", local.restDays, remote.restDays);
        out.peakDays = m.obj("peakDays", local.peakDays, remote.peakDays);
        out.defaultDoseMg = m.obj("defaultDoseMg", local.defaultDoseMg, remote.defaultDoseMg);
        out.priceCents = m.obj("priceCents", local.priceCents, remote.priceCents);
        out.currency = m.str("currency", local.currency, remote.currency);
        if (out.currency.isEmpty()) out.currency = "CNY";

        out.storageStatus = m.str("storageStatus", local.storageStatus, remote.storageStatus);
        if (out.storageStatus.isEmpty()) out.storageStatus = SyncProtocol.STATUS_STOCK;
        boolean derivedArchived = SyncProtocol.isArchivedStorageStatus(out.storageStatus);
        if (derivedArchived != local.archived) m.localChanged = true;
        if (derivedArchived != remote.archived) m.remoteChanged = true;
        out.archived = derivedArchived;

        out.brewStyle = m.str("brewStyle", local.brewStyle, remote.brewStyle);
        out.rating = m.obj("rating", local.rating, remote.rating);
        out.pinned = m.choose("pinned", local.pinned, remote.pinned, local.pinned == remote.pinned) > 0 ? remote.pinned : local.pinned;

        List<String> lf = local.flavorNotes != null ? local.flavorNotes : Collections.<String>emptyList();
        List<String> rf = remote.flavorNotes != null ? remote.flavorNotes : Collections.<String>emptyList();
        out.flavorNotes = new ArrayList<String>(m.choose("flavorNotes", !lf.isEmpty(), !rf.isEmpty(), lf.equals(rf)) > 0 ? rf : lf);

        out.brewNotes = m.str("brewNotes", local.brewNotes, remote.brewNotes);
        out.remark = m.str("remark", local.remark, remote.remark);
        out.fieldUpdatedAtMs = m.mTs;
        return new BeanMergeResult(out, m.localChanged, m.remoteChanged);
    }

    private String str(String key, String localVal, String remoteVal) {
        String l = safe(localVal);
        String r = safe(remoteVal);
        return choose(key, !l.isEmpty(), !r.isEmpty(), l.equals(r)) > 0 ? r : l;
    }

    private <T> T obj(String key, T localVal, T remoteVal) {
        return choose(key, localVal != null, remoteVal != null, safeEq(localVal, remoteVal)) > 0 ? remoteVal : localVal;
    }

    private int choose(String key, boolean localPresent, boolean remotePresent, boolean equal) {
        long lt = getTs(lTs, key);
        long rt = getTs(rTs, key);
        if (equal) {
            long max = Math.max(lt, rt);
            if (max > 0L) mTs.put(key, max);
            return -1;
        }
        if (rt > lt) {
            mTs.put(key, rt);
            localChanged = true;
            return 1;
        }
        if (lt > rt) {
            mTs.put(key, lt);
            remoteChanged = true;
            return -1;
        }
        if (remotePresent && !localPresent) {
            if (rt > 0L) mTs.put(key, rt);
            localChanged = true;
            return 1;
        }
        if (localPresent && !remotePresent) {
            if (lt > 0L) mTs.put(key, lt);
            remoteChanged = true;
            return -1;
        }
        if (rt > 0L) mTs.put(key, rt);
        localChanged = true;
        return 1;
    }

    private static long getTs(Map<String, Long> map, String key) {
        Long v = map.get(key);
        return v == null || v < 0L ? 0L : v;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static boolean safeEq(Object a, Object b) {
        return a == b || (a != null && a.equals(b));
    }

    public static final class ConvergenceStep {
        public final String eventId;
        public final String linkId;
        public final long deltaMg;
        public final long occurredAtMs;
        public final String reason;
        public final boolean isFloorClamp;
        public final String sourceEventId;

        public ConvergenceStep(
            String eventId,
            String linkId,
            long deltaMg,
            long occurredAtMs,
            String reason,
            boolean isFloorClamp,
            String sourceEventId
        ) {
            this.eventId = eventId;
            this.linkId = linkId;
            this.deltaMg = deltaMg;
            this.occurredAtMs = occurredAtMs;
            this.reason = reason;
            this.isFloorClamp = isFloorClamp;
            this.sourceEventId = sourceEventId;
        }
    }

    public static final class ConvergencePlan {
        public final List<ConvergenceStep> steps;
        public final long finalBalanceMg;
        public final List<SyncDtos.SyncWarningDto> warnings;

        public ConvergencePlan(
            List<ConvergenceStep> steps,
            long finalBalanceMg,
            List<SyncDtos.SyncWarningDto> warnings
        ) {
            this.steps = steps;
            this.finalBalanceMg = finalBalanceMg;
            this.warnings = warnings;
        }
    }

    /**
     * Plans ledger event application to satisfy OpenHOYI's strict balance >= 0 invariant:
     * 1) Positive delta events run first (ordered by occurredAtMs asc, eventId asc);
     * 2) Negative delta events run next (ordered by occurredAtMs asc, eventId asc);
     * 3) If a negative event would drop balance below 0, inserts a deterministic
     *    "sync-floor-clamp:<eventId>" positive adjustment first so balance converges cleanly to 0
     *    while still recording the original eventId for idempotency.
     */
    public static ConvergencePlan planBalanceConvergence(
        long initialBalanceMg,
        List<SyncDtos.LedgerEventDto> incomingEvents
    ) {
        List<ConvergenceStep> steps = new ArrayList<ConvergenceStep>();
        List<SyncDtos.SyncWarningDto> warnings = new ArrayList<SyncDtos.SyncWarningDto>();
        if (incomingEvents == null || incomingEvents.isEmpty()) {
            return new ConvergencePlan(steps, Math.max(0L, initialBalanceMg), warnings);
        }

        List<SyncDtos.LedgerEventDto> sorted = new ArrayList<SyncDtos.LedgerEventDto>();
        for (SyncDtos.LedgerEventDto e : incomingEvents) {
            if (e != null && e.deltaMg != 0L && e.eventId != null && !e.eventId.isEmpty()) {
                sorted.add(e);
            }
        }
        Collections.sort(sorted, (a, b) -> {
            int aPos = a.deltaMg > 0L ? 0 : 1;
            int bPos = b.deltaMg > 0L ? 0 : 1;
            if (aPos != bPos) return aPos - bPos;
            if (a.occurredAtMs != b.occurredAtMs) return a.occurredAtMs < b.occurredAtMs ? -1 : 1;
            return a.eventId.compareTo(b.eventId);
        });

        long running = Math.max(0L, initialBalanceMg);
        for (SyncDtos.LedgerEventDto e : sorted) {
            if (e.deltaMg < 0L && running + e.deltaMg < 0L) {
                long shortfall = -(running + e.deltaMg);
                String clampId = SyncProtocol.floorClampEventId(e.eventId);
                steps.add(new ConvergenceStep(
                    clampId,
                    e.linkId,
                    shortfall,
                    e.occurredAtMs,
                    "离线并发扣减保底对齐(0g)",
                    true,
                    e.eventId
                ));
                running += shortfall;
                warnings.add(new SyncDtos.SyncWarningDto(
                    SyncProtocol.WARN_BALANCE_FLOOR_CLAMPED,
                    e.linkId,
                    e.eventId,
                    String.format(Locale.US, "并发扣减保底对齐 +%.1fg -> 0g", shortfall / 1000.0)
                ));
            }
            String normalizedReason = e.reason != null ? e.reason.trim() : "";
            steps.add(new ConvergenceStep(
                e.eventId,
                e.linkId,
                e.deltaMg,
                e.occurredAtMs,
                !normalizedReason.isEmpty() ? normalizedReason : "来自豆仓同步流水",
                false,
                e.eventId
            ));
            running += e.deltaMg;
        }
        return new ConvergencePlan(steps, running, warnings);
    }
}
