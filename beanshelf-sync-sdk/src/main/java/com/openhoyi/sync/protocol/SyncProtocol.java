package com.openhoyi.sync.protocol;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Wire protocol constants, paths, headers, error codes, and domain enums shared between
 * OpenHOYI (Server) and BeanShelf / Doucang (Client). Pure Java 8, zero third-party deps.
 */
public final class SyncProtocol {
    private SyncProtocol() {}

    public static final int PROTOCOL_VERSION = 1;
    public static final int MIN_COMPATIBLE_VERSION = 1;

    public static final int DEFAULT_PORT_RELEASE = 19731;
    public static final int DEFAULT_PORT_MOCK = 19732;

    public static final String NSD_SERVICE_TYPE = "_openhoyi-sync._tcp.";
    public static final String NSD_SERVICE_NAME_PREFIX = "OpenHOYI-";

    public static final String TXT_VERSION = "v";
    public static final String TXT_SERVER_ID = "sid";
    public static final String TXT_APP_ID = "app";
    public static final String TXT_BUILD_TYPE = "bt";
    public static final String TXT_DEVICE_NAME = "dn";

    public static final String APP_ID_OPENHOYI = "io.openhoyi.mobile";
    public static final String APP_ID_OPENHOYI_MOCK = "io.openhoyi.mobile.mock";
    public static final String APP_ID_BEANSHELF = "com.cjz.beanshelf";

    public static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    public static final int CONNECT_TIMEOUT_MS = 5000;
    public static final int READ_TIMEOUT_MS = 15000;
    public static final int SERVER_THREADS = 4;

    public static final long CLOCK_SKEW_MAX_MS = 300_000L;
    public static final long NONCE_WINDOW_MS = 300_000L;
    public static final long PAIR_PIN_TTL_MS = 60_000L;
    public static final int PAIR_MAX_FAILURES = 5;
    public static final long PAIR_LOCKOUT_MS = 300_000L;

    public static final String HEADER_PROTOCOL = "X-Sync-Protocol";
    public static final String HEADER_CLIENT_ID = "X-Client-Id";
    public static final String HEADER_TIMESTAMP_MS = "X-Timestamp-Ms";
    public static final String HEADER_NONCE = "X-Nonce";
    public static final String HEADER_SIGNATURE = "X-Signature";

    public static final String PATH_HELLO = "/v1/hello";
    public static final String PATH_PAIR_REQUEST = "/v1/pair/request";
    public static final String PATH_PAIR_POLL = "/v1/pair/poll";
    public static final String PATH_SESSION_BEGIN = "/v1/sync/session/begin";
    public static final String PATH_RECONCILE_LINKS = "/v1/sync/reconcile-links";
    public static final String PATH_SYNC_BEANS = "/v1/sync/beans";
    public static final String PATH_SYNC_LEDGER = "/v1/sync/ledger";
    public static final String PATH_SYNC_BREWS = "/v1/sync/brews";
    public static final String PATH_SESSION_COMMIT = "/v1/sync/session/commit";

    public static final String ERR_BAD_REQUEST = "BAD_REQUEST";
    public static final String ERR_UNAUTHORIZED = "UNAUTHORIZED";
    public static final String ERR_CLOCK_SKEW = "CLOCK_SKEW";
    public static final String ERR_REPLAY_NONCE = "REPLAY_NONCE";
    public static final String ERR_RATE_LIMITED = "RATE_LIMITED";
    public static final String ERR_NOT_FOUND = "NOT_FOUND";
    public static final String ERR_PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
    public static final String ERR_INCOMPATIBLE_VERSION = "INCOMPATIBLE_VERSION";
    public static final String ERR_INTERNAL = "INTERNAL_ERROR";

    public static final String PAIR_STATUS_PENDING = "PENDING_APPROVAL";
    public static final String PAIR_STATUS_APPROVED = "APPROVED";
    public static final String PAIR_STATUS_REJECTED = "REJECTED";
    public static final String PAIR_STATUS_EXPIRED = "EXPIRED";
    public static final String PAIR_STATUS_RATE_LIMITED = "RATE_LIMITED";

    public static final String LINK_PREFIX_BEANSHELF = "bs:";
    public static final String LINK_PREFIX_OPENHOYI = "hy:";

    public static final String EVENT_PREFIX_SYNC_RECONCILE = "sync-reconcile:";
    public static final String EVENT_PREFIX_SYNC_ADD = "sync-add:";
    public static final String EVENT_PREFIX_SYNC_FLOOR_CLAMP = "sync-floor-clamp:";
    public static final String EVENT_PREFIX_CELLAR_LOG = "cellar-log:";
    public static final String EVENT_PREFIX_CELLAR_REVERT = "cellar-revert:";
    public static final String EVENT_PREFIX_BREW_DELETE = "brew-delete:";
    public static final String EVENT_PREFIX_SHOT_DOSE = "shot-dose:";
    public static final String EVENT_PREFIX_SHOT_REVERT = "shot-revert:";

    public static final String WARN_BALANCE_FLOOR_CLAMPED = "BALANCE_FLOOR_CLAMPED";

    public static final String STATUS_STOCK = "STOCK";
    public static final String STATUS_CHILLED = "CHILLED";
    public static final String STATUS_FROZEN = "FROZEN";
    public static final String STATUS_TRANSIT = "TRANSIT";
    public static final String STATUS_DONE = "DONE";

    public static final String STYLE_HAND = "HAND";
    public static final String STYLE_ESP = "ESP";
    public static final String STYLE_OMNI = "OMNI";

    public static final String LEDGER_KIND_IN = "IN";
    public static final String LEDGER_KIND_OUT = "OUT";
    public static final String LEDGER_KIND_BREW_MANUAL = "BREW_MANUAL";
    public static final String LEDGER_KIND_CONSUME = "CONSUME";
    public static final String LEDGER_KIND_ADJUST = "ADJUST";
    public static final String LEDGER_KIND_REFUND = "REFUND";

    public static final String BREW_MODE_ESPRESSO = "ESPRESSO";
    public static final String BREW_MODE_AUTO_POUR = "AUTO_POUR";
    public static final String BREW_MODE_CUSTOM_GROUP = "CUSTOM_GROUP";
    public static final String BREW_MODE_MANUAL_LEVER = "MANUAL_LEVER";
    public static final String BREW_MODE_RIGHT_LEVER = "RIGHT_LEVER";

    public static final String DURATION_SOURCE_MACHINE = "MACHINE";
    public static final String DURATION_SOURCE_SAMPLE_COVERAGE = "SAMPLE_COVERAGE";

    public static final String CAP_BEAN_V3 = "bean_v3";
    public static final String CAP_LEDGER_V1 = "ledger_v1";
    public static final String CAP_BREW_V1 = "brew_v1";
    public static final String CAP_BREW_REVERT_V1 = "brew_revert_v1";
    public static final String CAP_CLIENT_BREW_REVERT_V1 = "client_brew_revert_v1";
    public static final String CAP_TELEMETRY_SUMMARY_V1 = "telemetry_summary_v1";

    public static final List<String> DEFAULT_CAPABILITIES = Collections.unmodifiableList(Arrays.asList(
        CAP_BEAN_V3,
        CAP_LEDGER_V1,
        CAP_BREW_V1,
        CAP_BREW_REVERT_V1,
        CAP_CLIENT_BREW_REVERT_V1,
        CAP_TELEMETRY_SUMMARY_V1
    ));

    public static final long BALANCE_EPSILON_MG = 50L;

    public static String beanShelfLinkId(String externalBeanId) {
        return LINK_PREFIX_BEANSHELF + externalBeanId;
    }

    public static String openHoyiLinkId(String localBatchId) {
        return LINK_PREFIX_OPENHOYI + localBatchId;
    }

    public static String reconcileEventId(String linkId) {
        return EVENT_PREFIX_SYNC_RECONCILE + linkId + ":1";
    }

    public static String syncAddEventId(String peerId, String externalBeanId) {
        return EVENT_PREFIX_SYNC_ADD + peerId + ":" + externalBeanId;
    }

    public static String floorClampEventId(String sourceEventId) {
        return EVENT_PREFIX_SYNC_FLOOR_CLAMP + sourceEventId;
    }

    public static boolean isInternalSyncEventId(String eventId) {
        if (eventId == null) return false;
        return eventId.startsWith(EVENT_PREFIX_SYNC_RECONCILE)
            || eventId.startsWith(EVENT_PREFIX_SYNC_ADD)
            || eventId.startsWith(EVENT_PREFIX_SYNC_FLOOR_CLAMP)
            || eventId.startsWith(EVENT_PREFIX_CELLAR_LOG)
            || eventId.startsWith(EVENT_PREFIX_CELLAR_REVERT)
            || eventId.startsWith(EVENT_PREFIX_BREW_DELETE);
    }

    /**
     * Identifies an explicit positive refund/reversal ledger event emitted by the client
     * (e.g. deleting a local manual brew record). Unlike historical pre-link stock logs,
     * explicit positive refunds must not be swallowed by the pre-link timestamp guard.
     */
    public static boolean isClientRefundLedgerEvent(String eventId, String kind, long deltaMg) {
        if (deltaMg <= 0L) return false;
        if (LEDGER_KIND_REFUND.equals(kind)) return true;
        if (eventId == null) return false;
        return eventId.startsWith(EVENT_PREFIX_CELLAR_REVERT)
            || eventId.startsWith(EVENT_PREFIX_BREW_DELETE)
            || (eventId.startsWith(EVENT_PREFIX_CELLAR_LOG)
                && (eventId.startsWith("refund", 11) || eventId.startsWith("revert", 11)));
    }

    public static boolean isArchivedStorageStatus(String status) {
        return STATUS_DONE.equals(status) || STATUS_FROZEN.equals(status);
    }

    public static boolean isSyncEligibleNewCellarStatus(String status) {
        return STATUS_STOCK.equals(status) || STATUS_CHILLED.equals(status);
    }
}
