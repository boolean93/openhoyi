package com.openhoyi.sync.discovery;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import com.openhoyi.sync.protocol.SyncDtos;
import com.openhoyi.sync.protocol.SyncProtocol;
import com.openhoyi.sync.transport.TinyHttpClient;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.json.JSONObject;

/**
 * Discovers OpenHOYI sync servers over LAN mDNS/NSD (API 21+) with serialized resolve queue,
 * serverId deduplication, and optional same-device 127.0.0.1 loopback probing.
 */
public final class NsdDiscoverer {
    public static final class DiscoveredServer {
        public final String serverId;
        public final String host;
        public final int port;
        public final String appId;
        public final String buildType;
        public final String deviceName;
        public final int protocolVersion;
        public final boolean loopback;
        public final String serviceName;

        public DiscoveredServer(
            String serverId, String host, int port, String appId, String buildType,
            String deviceName, int protocolVersion, boolean loopback, String serviceName
        ) {
            this.serverId = nn(serverId);
            this.host = nn(host);
            this.port = port;
            this.appId = nn(appId);
            this.buildType = nn(buildType);
            this.deviceName = nn(deviceName);
            this.protocolVersion = protocolVersion;
            this.loopback = loopback;
            this.serviceName = nn(serviceName);
        }

        public String dedupKey() {
            return !serverId.isEmpty() ? serverId : (host + ":" + port);
        }
    }

    public interface Listener {
        void onServersChanged(List<DiscoveredServer> servers);
        void onError(String stage, int errorCode);
    }

    private final NsdManager nsdManager;
    private final Handler mainHandler;
    private final Map<String, DiscoveredServer> foundByKey = new LinkedHashMap<String, DiscoveredServer>();
    private final Map<String, String> serviceNameToKey = new LinkedHashMap<String, String>();
    private final Queue<NsdServiceInfo> resolveQueue = new LinkedList<NsdServiceInfo>();

    private NsdManager.DiscoveryListener discoveryListener;
    private Listener listener;
    private boolean running;
    private boolean resolving;

    public NsdDiscoverer(Context context) {
        if (context == null) throw new IllegalArgumentException("Context required");
        this.nsdManager = (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE);
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    public synchronized void start(boolean probeLoopback, boolean includeMockLoopback, Listener listener) {
        stop();
        this.listener = listener;
        this.running = true;
        foundByKey.clear();
        serviceNameToKey.clear();
        resolveQueue.clear();
        resolving = false;

        if (probeLoopback) {
            startLoopbackProbe(includeMockLoopback);
        }

        if (nsdManager == null) {
            if (listener != null) postError(listener, "unavailable", -1);
            return;
        }

        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) return;
                String type = serviceInfo.getServiceType();
                if (type == null || !type.contains("_openhoyi-sync._tcp")) return;
                enqueueResolve(serviceInfo);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) return;
                removeByServiceName(serviceInfo.getServiceName());
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                stop();
                Listener l = NsdDiscoverer.this.listener;
                if (l != null) postError(l, "start_discovery", errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
        };
        this.discoveryListener = dl;
        try {
            nsdManager.discoverServices(SyncProtocol.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl);
        } catch (Exception e) {
            this.discoveryListener = null;
            if (listener != null) postError(listener, "discover_exception", -2);
        }
    }

    public synchronized void stop() {
        running = false;
        NsdManager.DiscoveryListener dl = this.discoveryListener;
        this.discoveryListener = null;
        resolveQueue.clear();
        resolving = false;
        if (nsdManager != null && dl != null) {
            try {
                nsdManager.stopServiceDiscovery(dl);
            } catch (Exception ignored) {
            }
        }
    }

    public synchronized List<DiscoveredServer> getServers() {
        return Collections.unmodifiableList(new ArrayList<DiscoveredServer>(foundByKey.values()));
    }

    private void startLoopbackProbe(final boolean includeMockLoopback) {
        Thread t = new Thread(() -> {
            TinyHttpClient client = new TinyHttpClient(1200, 2000, SyncProtocol.MAX_BODY_BYTES);
            probeOneLoopback(client, SyncProtocol.DEFAULT_PORT_RELEASE);
            if (includeMockLoopback && running) {
                probeOneLoopback(client, SyncProtocol.DEFAULT_PORT_MOCK);
            }
        }, "hoyi-sync-loopback-probe");
        t.setDaemon(true);
        t.start();
    }

    private void probeOneLoopback(TinyHttpClient client, int port) {
        if (!running) return;
        try {
            TinyHttpClient.Response resp = client.get("127.0.0.1", port, SyncProtocol.PATH_HELLO, null);
            if (resp.status == 200) {
                SyncDtos.HelloResponse hello = SyncDtos.helloFromJson(new JSONObject(resp.body));
                if (hello.serverId != null && !hello.serverId.isEmpty()) {
                    DiscoveredServer server = new DiscoveredServer(
                        hello.serverId,
                        "127.0.0.1",
                        port,
                        hello.serverAppId,
                        hello.serverBuildType,
                        hello.deviceName,
                        hello.protocolVersion,
                        true,
                        "loopback:" + port
                    );
                    putServer(server);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private synchronized void enqueueResolve(NsdServiceInfo info) {
        if (!running) return;
        resolveQueue.offer(info);
        if (!resolving) {
            drainNextResolveLocked();
        }
    }

    private void drainNextResolveLocked() {
        if (!running || nsdManager == null) {
            resolving = false;
            return;
        }
        NsdServiceInfo next = resolveQueue.poll();
        if (next == null) {
            resolving = false;
            return;
        }
        resolving = true;
        try {
            nsdManager.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    synchronized (NsdDiscoverer.this) {
                        drainNextResolveLocked();
                    }
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    handleResolved(resolved);
                    synchronized (NsdDiscoverer.this) {
                        drainNextResolveLocked();
                    }
                }
            });
        } catch (Exception e) {
            resolving = false;
        }
    }

    private void handleResolved(NsdServiceInfo info) {
        if (info == null) return;
        InetAddress addr = info.getHost();
        int port = info.getPort();
        if (addr == null || port <= 0) return;
        String host = addr.getHostAddress();
        if (host == null || host.isEmpty()) return;

        Map<String, byte[]> attrs = info.getAttributes();
        String sid = txtAttr(attrs, SyncProtocol.TXT_SERVER_ID);
        String appId = txtAttr(attrs, SyncProtocol.TXT_APP_ID);
        String buildType = txtAttr(attrs, SyncProtocol.TXT_BUILD_TYPE);
        String deviceName = txtAttr(attrs, SyncProtocol.TXT_DEVICE_NAME);
        int protoVersion = parseIntOrDefault(txtAttr(attrs, SyncProtocol.TXT_VERSION), SyncProtocol.PROTOCOL_VERSION);

        DiscoveredServer server = new DiscoveredServer(
            sid,
            host,
            port,
            appId,
            buildType,
            deviceName.isEmpty() ? info.getServiceName() : deviceName,
            protoVersion,
            "127.0.0.1".equals(host),
            info.getServiceName()
        );
        putServer(server);
    }

    private void putServer(DiscoveredServer server) {
        synchronized (this) {
            if (!running) return;
            String key = server.dedupKey();
            DiscoveredServer existing = foundByKey.get(key);
            if (existing != null && existing.loopback && !server.loopback) return;
            foundByKey.put(key, server);
            if (!server.serviceName.isEmpty()) serviceNameToKey.put(server.serviceName, key);
            notifyServersLocked();
        }
    }

    private void removeByServiceName(String serviceName) {
        if (serviceName == null || serviceName.isEmpty()) return;
        synchronized (this) {
            String key = serviceNameToKey.remove(serviceName);
            if (key == null) return;
            DiscoveredServer existing = foundByKey.get(key);
            if (existing != null && !existing.loopback) foundByKey.remove(key);
            notifyServersLocked();
        }
    }

    private void notifyServersLocked() {
        final Listener l = this.listener;
        if (l == null) return;
        final List<DiscoveredServer> snapshot = Collections.unmodifiableList(new ArrayList<DiscoveredServer>(foundByKey.values()));
        mainHandler.post(() -> l.onServersChanged(snapshot));
    }

    private void postError(final Listener l, final String stage, final int code) {
        mainHandler.post(() -> l.onError(stage, code));
    }

    private static String nn(String s) { return s == null ? "" : s; }

    private static String txtAttr(Map<String, byte[]> attrs, String key) {
        if (attrs == null) return "";
        byte[] val = attrs.get(key);
        if (val == null || val.length == 0) return "";
        return new String(val, StandardCharsets.UTF_8).trim();
    }

    private static int parseIntOrDefault(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
