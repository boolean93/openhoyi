package com.openhoyi.sync.transport;

import com.openhoyi.sync.protocol.SyncProtocol;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Minimal pure-JDK8 HTTP/1.1 client built on HttpURLConnection.
 * Always forces Proxy.NO_PROXY so LAN (192.168.x.x) and loopback (127.0.0.1) traffic bypasses
 * VPN / Clash / system HTTP proxies.
 */
public final class TinyHttpClient {
    public static final class Response {
        public final int status;
        public final String body;

        public Response(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }

    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxBodyBytes;

    public TinyHttpClient() {
        this(SyncProtocol.CONNECT_TIMEOUT_MS, SyncProtocol.READ_TIMEOUT_MS, SyncProtocol.MAX_BODY_BYTES);
    }

    public TinyHttpClient(int connectTimeoutMs, int readTimeoutMs, int maxBodyBytes) {
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.maxBodyBytes = maxBodyBytes;
    }

    public Response get(String host, int port, String path, Map<String, String> headers) throws IOException {
        return execute("GET", host, port, path, null, headers);
    }

    public Response postJson(String host, int port, String path, byte[] bodyBytes, Map<String, String> headers)
        throws IOException {
        return execute("POST", host, port, path, bodyBytes == null ? new byte[0] : bodyBytes, headers);
    }

    private Response execute(
        String method,
        String host,
        int port,
        String path,
        byte[] bodyBytes,
        Map<String, String> headers
    ) throws IOException {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("Host must not be empty");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid port: " + port);
        }
        String normalizedPath = (path == null || path.isEmpty()) ? "/" : (path.startsWith("/") ? path : "/" + path);
        String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        URL url = new URL("http://" + formattedHost + ":" + port + normalizedPath);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty(SyncProtocol.HEADER_PROTOCOL, String.valueOf(SyncProtocol.PROTOCOL_VERSION));
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        conn.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
            if (bodyBytes != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Content-Length", String.valueOf(bodyBytes.length));
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(bodyBytes);
                    os.flush();
                } finally {
                    os.close();
                }
            }

            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respBody = stream == null ? "" : readBoundedUtf8(stream);
            return new Response(status, respBody);
        } finally {
            conn.disconnect();
        }
    }

    private String readBoundedUtf8(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBodyBytes) {
                    throw new IOException("Response exceeds maximum size of " + maxBodyBytes + " bytes");
                }
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }
}
