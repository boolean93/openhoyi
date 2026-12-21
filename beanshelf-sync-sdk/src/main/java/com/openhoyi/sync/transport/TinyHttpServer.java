package com.openhoyi.sync.transport;

import com.openhoyi.sync.protocol.SyncProtocol;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal pure-JDK8 HTTP/1.1 JSON server built directly on ServerSocket + fixed 4-thread pool.
 * Enforces 4 MiB body limit, 16 KiB header limit, 15s read timeout, and path traversal checks.
 */
public final class TinyHttpServer {
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_HEADER_COUNT = 64;

    public interface Handler {
        HttpResponse handle(HttpRequest request);
    }

    public static final class HttpRequest {
        public final String method;
        public final String path;
        public final String query;
        public final String remoteAddress;
        public final Map<String, String> headers;
        public final byte[] body;

        public HttpRequest(
            String method,
            String path,
            String query,
            String remoteAddress,
            Map<String, String> headers,
            byte[] body
        ) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.remoteAddress = remoteAddress;
            this.headers = headers;
            this.body = body;
        }

        public String header(String name) {
            if (name == null) return null;
            return headers.get(name.toLowerCase(Locale.US));
        }

        public String bodyUtf8() {
            return body == null || body.length == 0 ? "" : new String(body, StandardCharsets.UTF_8);
        }
    }

    public static final class HttpResponse {
        public final int status;
        public final String reason;
        public final byte[] body;
        public final String contentType;

        public HttpResponse(int status, String reason, byte[] body, String contentType) {
            this.status = status;
            this.reason = reason;
            this.body = body == null ? new byte[0] : body;
            this.contentType = contentType;
        }

        public static HttpResponse json(int status, String jsonBody) {
            byte[] bytes = (jsonBody == null ? "{}" : jsonBody).getBytes(StandardCharsets.UTF_8);
            return new HttpResponse(status, status == 200 ? "OK" : "Error", bytes, "application/json; charset=utf-8");
        }
    }

    private final Handler handler;
    private final int maxBodyBytes;
    private final int readTimeoutMs;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService workers;
    private Thread acceptThread;
    private volatile int boundPort = -1;

    public TinyHttpServer(Handler handler) {
        this(handler, SyncProtocol.MAX_BODY_BYTES, SyncProtocol.READ_TIMEOUT_MS);
    }

    public TinyHttpServer(Handler handler, int maxBodyBytes, int readTimeoutMs) {
        if (handler == null) throw new IllegalArgumentException("Handler required");
        this.handler = handler;
        this.maxBodyBytes = maxBodyBytes;
        this.readTimeoutMs = readTimeoutMs;
    }

    public synchronized int start(int preferredPort, boolean fallbackToEphemeral) throws IOException {
        if (running) return boundPort;
        ServerSocket ss = bindSocket(preferredPort, fallbackToEphemeral);
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;

        final AtomicInteger seq = new AtomicInteger(1);
        this.workers = Executors.newFixedThreadPool(SyncProtocol.SERVER_THREADS, r -> {
            Thread t = new Thread(r, "hoyi-sync-http-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        this.acceptThread = new Thread(() -> acceptLoop(ss), "hoyi-sync-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
        return boundPort;
    }

    private ServerSocket bindSocket(int preferredPort, boolean fallbackToEphemeral) throws IOException {
        try {
            return openBound(Math.max(0, preferredPort));
        } catch (IOException e) {
            if (!fallbackToEphemeral || preferredPort == 0) throw e;
            return openBound(0);
        }
    }

    private ServerSocket openBound(int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 32);
        return ss;
    }

    public synchronized void stop() {
        running = false;
        boundPort = -1;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        acceptThread = null;
    }

    public boolean isRunning() {
        return running;
    }

    public int getBoundPort() {
        return boundPort;
    }

    private void acceptLoop(ServerSocket ss) {
        while (running) {
            try {
                final Socket client = ss.accept();
                ExecutorService pool = this.workers;
                if (!running || pool == null || pool.isShutdown()) {
                    closeQuietly(client);
                    break;
                }
                pool.execute(() -> handleClient(client));
            } catch (SocketException e) {
                if (!running) break;
            } catch (IOException ignored) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(readTimeoutMs);
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = socket.getOutputStream();

            HttpResponse response;
            try {
                HttpRequest req = readRequest(in, socket);
                if (req == null) return;
                response = handler.handle(req);
                if (response == null) {
                    response = HttpResponse.json(500, "{\"errorCode\":\"INTERNAL_ERROR\"}");
                }
            } catch (IllegalArgumentException e) {
                String msg = e.getMessage() == null ? "400:BAD_REQUEST" : e.getMessage();
                int st = msg.startsWith("413:") ? 413 : msg.startsWith("405:") ? 405 : 400;
                String code = st == 413 ? SyncProtocol.ERR_PAYLOAD_TOO_LARGE : SyncProtocol.ERR_BAD_REQUEST;
                response = HttpResponse.json(st, "{\"errorCode\":\"" + code + "\",\"message\":\"" + escapeJson(msg) + "\"}");
            } catch (Exception e) {
                response = HttpResponse.json(500, "{\"errorCode\":\"INTERNAL_ERROR\"}");
            }
            writeResponse(out, response);
        } catch (IOException ignored) {
        } finally {
            closeQuietly(socket);
        }
    }

    private HttpRequest readRequest(InputStream in, Socket socket) throws IOException {
        byte[] headerBytes = readUntilHeaderEnd(in);
        if (headerBytes == null) return null;
        String[] lines = new String(headerBytes, StandardCharsets.ISO_8859_1).split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) throw new IllegalArgumentException("400:Empty request");
        String[] parts = lines[0].split(" ");
        if (parts.length != 3) throw new IllegalArgumentException("400:Bad request line");
        String method = parts[0].toUpperCase(Locale.US);
        if (!"GET".equals(method) && !"POST".equals(method)) throw new IllegalArgumentException("405:Method");
        String rawTarget = parts[1];
        if (!rawTarget.startsWith("/") || rawTarget.contains("..") || rawTarget.contains("\\") || rawTarget.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("400:Bad path");
        }
        String path = rawTarget;
        String query = "";
        int qIdx = rawTarget.indexOf('?');
        if (qIdx >= 0) {
            path = rawTarget.substring(0, qIdx);
            query = rawTarget.substring(qIdx + 1);
        }
        if (lines.length - 1 > MAX_HEADER_COUNT) throw new IllegalArgumentException("400:Headers");
        Map<String, String> headers = new LinkedHashMap<String, String>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("400:Header");
            String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
            if (name.isEmpty()) throw new IllegalArgumentException("400:Header");
            headers.put(name, line.substring(colon + 1).trim());
        }
        int contentLength = 0;
        String clHeader = headers.get("content-length");
        if (clHeader != null) {
            try { contentLength = Integer.parseInt(clHeader); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("400:Length"); }
            if (contentLength < 0) throw new IllegalArgumentException("400:Length");
            if (contentLength > maxBodyBytes) throw new IllegalArgumentException("413:Payload");
        }
        String te = headers.get("transfer-encoding");
        if (te != null && !te.isEmpty()) throw new IllegalArgumentException("400:Transfer-Encoding");
        byte[] body = new byte[contentLength];
        int offset = 0;
        while (offset < contentLength) {
            int n = in.read(body, offset, contentLength - offset);
            if (n < 0) throw new IllegalArgumentException("400:Truncated");
            offset += n;
        }
        String remote = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "";
        return new HttpRequest(method, path, query, remote, Collections.unmodifiableMap(headers), body);
    }

    private byte[] readUntilHeaderEnd(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (buf.size() > MAX_HEADER_BYTES) throw new IllegalArgumentException("400:Header size");
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') {
                byte[] all = buf.toByteArray();
                byte[] trimmed = new byte[all.length - 4];
                System.arraycopy(all, 0, trimmed, 0, trimmed.length);
                return trimmed;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        if (buf.size() == 0) return null;
        throw new IllegalArgumentException("400:Incomplete headers");
    }

    private void writeResponse(OutputStream out, HttpResponse resp) throws IOException {
        StringBuilder sb = new StringBuilder(160);
        sb.append("HTTP/1.1 ").append(resp.status).append(' ').append(resp.reason).append("\r\n");
        sb.append("Content-Type: ").append(resp.contentType).append("\r\n");
        sb.append("Content-Length: ").append(resp.body.length).append("\r\n");
        sb.append("X-Sync-Protocol: ").append(SyncProtocol.PROTOCOL_VERSION).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (resp.body.length > 0) {
            out.write(resp.body);
        }
        out.flush();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
