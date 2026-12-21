package com.openhoyi.sync.discovery;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import com.openhoyi.sync.protocol.SyncProtocol;
import java.nio.charset.StandardCharsets;

/**
 * Registers the OpenHOYI LAN sync server via Android NsdManager (API 21+).
 * Service type: _openhoyi-sync._tcp.
 * TXT records: v, sid, app, bt, dn (<= 32 UTF-8 bytes).
 */
public final class NsdAdvertiser {
    public interface Listener {
        void onRegistered(String serviceName, int port);
        void onUnregistered(String serviceName);
        void onError(String stage, int errorCode);
    }

    private final NsdManager nsdManager;
    private NsdManager.RegistrationListener registrationListener;
    private String registeredName;
    private boolean started;

    public NsdAdvertiser(Context context) {
        if (context == null) throw new IllegalArgumentException("Context required");
        this.nsdManager = (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE);
    }

    public synchronized void start(
        int port,
        String serverId,
        String appId,
        String buildType,
        String deviceName,
        final Listener listener
    ) {
        stop();
        if (nsdManager == null) {
            if (listener != null) listener.onError("unavailable", -1);
            return;
        }
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(buildServiceName(serverId));
        info.setServiceType(SyncProtocol.NSD_SERVICE_TYPE);
        info.setPort(port);
        info.setAttribute(SyncProtocol.TXT_VERSION, String.valueOf(SyncProtocol.PROTOCOL_VERSION));
        info.setAttribute(SyncProtocol.TXT_SERVER_ID, safeAttr(serverId, 64));
        info.setAttribute(SyncProtocol.TXT_APP_ID, safeAttr(appId, 64));
        info.setAttribute(SyncProtocol.TXT_BUILD_TYPE, safeAttr(buildType, 24));
        info.setAttribute(SyncProtocol.TXT_DEVICE_NAME, truncateUtf8(deviceName, 32));

        NsdManager.RegistrationListener regListener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo nsdServiceInfo) {
                synchronized (NsdAdvertiser.this) {
                    registeredName = nsdServiceInfo.getServiceName();
                }
                if (listener != null) listener.onRegistered(nsdServiceInfo.getServiceName(), port);
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                synchronized (NsdAdvertiser.this) {
                    started = false;
                    registrationListener = null;
                }
                if (listener != null) listener.onError("register", errorCode);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo arg0) {
                String name;
                synchronized (NsdAdvertiser.this) {
                    name = registeredName;
                    registeredName = null;
                    started = false;
                }
                if (listener != null) listener.onUnregistered(name == null ? "" : name);
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                if (listener != null) listener.onError("unregister", errorCode);
            }
        };

        this.registrationListener = regListener;
        this.started = true;
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener);
        } catch (Exception e) {
            this.started = false;
            this.registrationListener = null;
            if (listener != null) listener.onError("register_exception", -2);
        }
    }

    public synchronized void stop() {
        NsdManager.RegistrationListener current = this.registrationListener;
        this.registrationListener = null;
        this.started = false;
        this.registeredName = null;
        if (nsdManager != null && current != null) {
            try {
                nsdManager.unregisterService(current);
            } catch (Exception ignored) {
            }
        }
    }

    public synchronized boolean isStarted() {
        return started;
    }

    public synchronized String getRegisteredName() {
        return registeredName;
    }

    public static String buildServiceName(String serverId) {
        String clean = serverId == null ? "" : serverId.replaceAll("[^A-Za-z0-9]", "");
        String suffix = clean.length() >= 4 ? clean.substring(clean.length() - 4) : (clean.isEmpty() ? "0000" : clean);
        return SyncProtocol.NSD_SERVICE_NAME_PREFIX + suffix;
    }

    static String safeAttr(String value, int maxBytes) {
        return truncateUtf8(value == null ? "" : value.trim(), maxBytes);
    }

    static String truncateUtf8(String value, int maxBytes) {
        if (value == null || value.isEmpty() || maxBytes <= 0) return "";
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return value;
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            int charBytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8).length;
            if (used + charBytes > maxBytes) break;
            sb.append(c);
            used += charBytes;
        }
        return sb.toString();
    }
}
