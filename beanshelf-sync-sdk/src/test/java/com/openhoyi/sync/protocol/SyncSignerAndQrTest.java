package com.openhoyi.sync.protocol;

import static org.junit.Assert.*;

import com.openhoyi.sync.discovery.PairingQrCodec;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class SyncSignerAndQrTest {

    @Test
    public void hmacSigningVerifiesAndRejectsTampering() {
        String token = SyncSigner.generateAuthToken();
        assertEquals(43, token.length());
        assertFalse(token.contains("+"));
        assertFalse(token.contains("/"));
        assertFalse(token.contains("="));

        byte[] body = "{\"hello\":\"世界\"}".getBytes(StandardCharsets.UTF_8);
        long ts = 1_766_218_000_000L;
        String nonce = SyncSigner.generateNonceHex();
        assertEquals(32, nonce.length());

        String sig = SyncSigner.signRequest(token, "POST", "/v1/sync/beans", ts, nonce, body);
        assertEquals(64, sig.length());
        assertTrue(SyncSigner.verifyRequest(token, "POST", "/v1/sync/beans", ts, nonce, body, sig));
        assertTrue(SyncSigner.verifyRequest(token, "post", "/v1/sync/beans", ts, nonce, body, sig.toUpperCase()));

        // Tampering any component must fail verification
        assertFalse(SyncSigner.verifyRequest(token, "GET", "/v1/sync/beans", ts, nonce, body, sig));
        assertFalse(SyncSigner.verifyRequest(token, "POST", "/v1/sync/ledger", ts, nonce, body, sig));
        assertFalse(SyncSigner.verifyRequest(token, "POST", "/v1/sync/beans", ts + 1, nonce, body, sig));
        assertFalse(SyncSigner.verifyRequest(token, "POST", "/v1/sync/beans", ts, nonce + "0", body, sig));
        assertFalse(SyncSigner.verifyRequest(token, "POST", "/v1/sync/beans", ts, nonce, "{}".getBytes(StandardCharsets.UTF_8), sig));
        assertFalse(SyncSigner.verifyRequest("wrong-token", "POST", "/v1/sync/beans", ts, nonce, body, sig));
    }

    @Test
    public void pinAndClockSkewAndNonceReplayWindowWork() {
        String pin = SyncSigner.generatePin6();
        assertEquals(6, pin.length());
        assertTrue(pin.matches("\\d{6}"));

        long now = 1_766_218_000_000L;
        assertTrue(SyncSigner.isTimestampWithinWindow(now, now, SyncProtocol.CLOCK_SKEW_MAX_MS));
        assertTrue(SyncSigner.isTimestampWithinWindow(now + 300_000L, now, SyncProtocol.CLOCK_SKEW_MAX_MS));
        assertTrue(SyncSigner.isTimestampWithinWindow(now - 300_000L, now, SyncProtocol.CLOCK_SKEW_MAX_MS));
        assertFalse(SyncSigner.isTimestampWithinWindow(now + 300_001L, now, SyncProtocol.CLOCK_SKEW_MAX_MS));
        assertFalse(SyncSigner.isTimestampWithinWindow(now - 300_001L, now, SyncProtocol.CLOCK_SKEW_MAX_MS));

        SyncSigner.NonceCache cache = new SyncSigner.NonceCache(300_000L, 16);
        assertTrue(cache.checkAndRecord("cli-1", "abcdef0123456789", now));
        assertFalse(cache.checkAndRecord("cli-1", "abcdef0123456789", now + 1000L));
        // Different client can use same nonce
        assertTrue(cache.checkAndRecord("cli-2", "abcdef0123456789", now + 1000L));
        // After sliding window expires, nonce is evicted and reusable
        assertTrue(cache.checkAndRecord("cli-1", "abcdef0123456789", now + 300_001L));
    }

    @Test
    public void pairingQrCodecRoundTripsAndValidates() {
        PairingQrCodec.Payload orig = new PairingQrCodec.Payload(
            1,
            "192.168.31.108",
            19731,
            "482916",
            "hoyi-srv-1234",
            "io.openhoyi.mobile",
            "release",
            "吧台平板 Xiaomi Pad 6"
        );
        String uri = PairingQrCodec.encode(orig);
        assertTrue(uri.startsWith("openhoyi://sync-pair?v=1&"));

        PairingQrCodec.Payload decoded = PairingQrCodec.decode(uri);
        assertNotNull(decoded);
        assertEquals(1, decoded.protocolVersion);
        assertEquals("192.168.31.108", decoded.host);
        assertEquals(19731, decoded.port);
        assertEquals("482916", decoded.pin);
        assertEquals("hoyi-srv-1234", decoded.serverId);
        assertEquals("io.openhoyi.mobile", decoded.serverAppId);
        assertEquals("release", decoded.serverBuildType);
        assertEquals("吧台平板 Xiaomi Pad 6", decoded.deviceName);

        assertNull(PairingQrCodec.decode("https://example.com"));
        assertNull(PairingQrCodec.decode("openhoyi://sync-pair?v=1&host=192.168.1.2&port=99999&sid=abc"));
        assertNull(PairingQrCodec.decode("openhoyi://sync-pair?v=1&host=&port=19731&sid=abc"));
    }
}
