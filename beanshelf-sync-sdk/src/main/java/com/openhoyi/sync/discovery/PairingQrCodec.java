package com.openhoyi.sync.discovery;

import com.openhoyi.sync.protocol.SyncProtocol;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Encodes and decodes offline pairing QR URIs:
 * openhoyi://sync-pair?v=1&host=192.168.1.20&port=19731&pin=482916&sid=...&app=io.openhoyi.mobile&bt=release&dn=...
 */
public final class PairingQrCodec {
    public static final String SCHEME = "openhoyi";
    public static final String HOST_AUTHORITY = "sync-pair";
    public static final String PREFIX = SCHEME + "://" + HOST_AUTHORITY;

    private PairingQrCodec() {}

    public static final class Payload {
        public final int protocolVersion;
        public final String host;
        public final int port;
        public final String pin;
        public final String serverId;
        public final String serverAppId;
        public final String serverBuildType;
        public final String deviceName;

        public Payload(
            int protocolVersion, String host, int port, String pin,
            String serverId, String serverAppId, String serverBuildType, String deviceName
        ) {
            this.protocolVersion = protocolVersion;
            this.host = trim(host);
            this.port = port;
            this.pin = trim(pin);
            this.serverId = trim(serverId);
            this.serverAppId = trim(serverAppId);
            this.serverBuildType = trim(serverBuildType);
            this.deviceName = trim(deviceName);
        }
    }

    private static String trim(String s) { return s == null ? "" : s.trim(); }

    public static String encode(Payload p) {
        if (p == null) throw new IllegalArgumentException("Payload required");
        if (p.host.isEmpty()) throw new IllegalArgumentException("Host required");
        if (p.port <= 0 || p.port > 65535) throw new IllegalArgumentException("Invalid port");
        if (p.serverId.isEmpty()) throw new IllegalArgumentException("Server ID required");

        StringBuilder sb = new StringBuilder(160);
        sb.append(PREFIX).append("?v=").append(p.protocolVersion > 0 ? p.protocolVersion : SyncProtocol.PROTOCOL_VERSION);
        appendParam(sb, "host", p.host);
        appendParam(sb, "port", String.valueOf(p.port));
        if (!p.pin.isEmpty()) appendParam(sb, "pin", p.pin);
        appendParam(sb, "sid", p.serverId);
        if (!p.serverAppId.isEmpty()) appendParam(sb, "app", p.serverAppId);
        if (!p.serverBuildType.isEmpty()) appendParam(sb, "bt", p.serverBuildType);
        if (!p.deviceName.isEmpty()) appendParam(sb, "dn", p.deviceName);
        return sb.toString();
    }

    public static Payload decode(String uri) {
        if (uri == null) return null;
        String trimmed = uri.trim();
        if (!trimmed.startsWith(PREFIX + "?")) return null;
        String query = trimmed.substring(PREFIX.length() + 1);
        Map<String, String> params = parseQuery(query);
        int version;
        int port;
        try {
            version = Integer.parseInt(nonNull(params.get("v")));
            port = Integer.parseInt(nonNull(params.get("port")));
        } catch (NumberFormatException e) {
            return null;
        }
        String host = nonNull(params.get("host")).trim();
        String sid = nonNull(params.get("sid")).trim();
        if (version <= 0 || port <= 0 || port > 65535 || host.isEmpty() || sid.isEmpty()) {
            return null;
        }
        return new Payload(
            version,
            host,
            port,
            nonNull(params.get("pin")),
            sid,
            nonNull(params.get("app")),
            nonNull(params.get("bt")),
            nonNull(params.get("dn"))
        );
    }

    private static void appendParam(StringBuilder sb, String key, String value) {
        sb.append('&').append(key).append('=').append(urlEncode(value));
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = urlDecode(pair.substring(0, eq));
            String v = urlDecode(pair.substring(eq + 1));
            if (!k.isEmpty()) out.put(k, v);
        }
        return out;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
