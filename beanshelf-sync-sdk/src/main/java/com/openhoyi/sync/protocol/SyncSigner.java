package com.openhoyi.sync.protocol;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HMAC-SHA256 request signing/verification, constant-time equality, 6-digit pairing PIN,
 * API 21-safe Base64URL token encoding, and 5-minute sliding-window replay nonce cache.
 */
public final class SyncSigner {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final char[] B64URL =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    private SyncSigner() {}

    public static String generatePin6() {
        int code = RANDOM.nextInt(1_000_000);
        return String.format(Locale.US, "%06d", code);
    }

    /** Generates a 256-bit random auth token encoded as 43-char Base64URL without padding. */
    public static String generateAuthToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return base64UrlEncode(bytes);
    }

    /** Generates a 16-byte random hex nonce (32 lowercase hex characters). */
    public static String generateNonceHex() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return toHex(bytes);
    }

    public static String sha256Hex(String utf8) {
        byte[] data = utf8 == null ? new byte[0] : utf8.getBytes(StandardCharsets.UTF_8);
        return sha256Hex(data);
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data == null ? new byte[0] : data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String hmacSha256Hex(String secret, String payload) {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("Secret must not be empty");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal((payload == null ? "" : payload).getBytes(StandardCharsets.UTF_8));
            return toHex(sig);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static String canonicalSigningInput(
        String method,
        String path,
        long timestampMs,
        String nonce,
        String bodySha256Hex
    ) {
        String m = method == null ? "" : method.toUpperCase(Locale.US);
        String p = path == null ? "" : path;
        String n = nonce == null ? "" : nonce;
        String h = bodySha256Hex == null ? "" : bodySha256Hex.toLowerCase(Locale.US);
        return m + "\n" + p + "\n" + timestampMs + "\n" + n + "\n" + h;
    }

    public static String signRequest(
        String authToken,
        String method,
        String path,
        long timestampMs,
        String nonce,
        byte[] bodyBytes
    ) {
        String input = canonicalSigningInput(method, path, timestampMs, nonce, sha256Hex(bodyBytes));
        return hmacSha256Hex(authToken, input);
    }

    public static boolean verifyRequest(
        String authToken,
        String method,
        String path,
        long timestampMs,
        String nonce,
        byte[] bodyBytes,
        String providedSignatureHex
    ) {
        if (authToken == null || authToken.isEmpty() || providedSignatureHex == null || providedSignatureHex.isEmpty()) {
            return false;
        }
        String expected = signRequest(authToken, method, path, timestampMs, nonce, bodyBytes);
        return constantTimeEquals(expected, providedSignatureHex.toLowerCase(Locale.US));
    }

    public static boolean isTimestampWithinWindow(long requestTimestampMs, long nowMs, long maxSkewMs) {
        long diff = requestTimestampMs - nowMs;
        if (diff < 0) {
            if (diff == Long.MIN_VALUE) return false;
            diff = -diff;
        }
        return diff <= maxSkewMs;
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] ba = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        if (ba.length != bb.length) return false;
        int diff = 0;
        for (int i = 0; i < ba.length; i++) {
            diff |= (ba[i] ^ bb[i]);
        }
        return diff == 0;
    }

    public static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    /** Pure Java 8 Base64URL encoder without padding (safe on Android API 21+). */
    public static String base64UrlEncode(byte[] data) {
        if (data == null || data.length == 0) return "";
        StringBuilder sb = new StringBuilder(((data.length + 2) / 3) * 4);
        int i = 0;
        int len = data.length;
        while (i + 3 <= len) {
            int n = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8) | (data[i + 2] & 0xFF);
            sb.append(B64URL[(n >>> 18) & 0x3F]);
            sb.append(B64URL[(n >>> 12) & 0x3F]);
            sb.append(B64URL[(n >>> 6) & 0x3F]);
            sb.append(B64URL[n & 0x3F]);
            i += 3;
        }
        int rem = len - i;
        if (rem == 1) {
            int n = (data[i] & 0xFF) << 16;
            sb.append(B64URL[(n >>> 18) & 0x3F]);
            sb.append(B64URL[(n >>> 12) & 0x3F]);
        } else if (rem == 2) {
            int n = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8);
            sb.append(B64URL[(n >>> 18) & 0x3F]);
            sb.append(B64URL[(n >>> 12) & 0x3F]);
            sb.append(B64URL[(n >>> 6) & 0x3F]);
        }
        return sb.toString();
    }

    /** Sliding-window anti-replay nonce store. */
    public static final class NonceCache {
        private final long windowMs;
        private final int maxEntries;
        private final LinkedHashMap<String, Long> seen = new LinkedHashMap<String, Long>(128, 0.75f, false);

        public NonceCache() {
            this(SyncProtocol.NONCE_WINDOW_MS, 4096);
        }

        public NonceCache(long windowMs, int maxEntries) {
            this.windowMs = windowMs;
            this.maxEntries = maxEntries;
        }

        /**
         * Records a nonce for a client. Returns true if fresh, false if replayed or invalid.
         */
        public synchronized boolean checkAndRecord(String clientId, String nonce, long nowMs) {
            if (clientId == null || clientId.isEmpty() || nonce == null || nonce.length() < 8 || nonce.length() > 128) {
                return false;
            }
            evictExpired(nowMs);
            String key = clientId + ":" + nonce;
            if (seen.containsKey(key)) {
                return false;
            }
            if (seen.size() >= maxEntries) {
                Iterator<String> it = seen.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            seen.put(key, nowMs);
            return true;
        }

        public synchronized void clear() {
            seen.clear();
        }

        private void evictExpired(long nowMs) {
            Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> e = it.next();
                if (nowMs - e.getValue() > windowMs) {
                    it.remove();
                } else {
                    break;
                }
            }
        }
    }
}
