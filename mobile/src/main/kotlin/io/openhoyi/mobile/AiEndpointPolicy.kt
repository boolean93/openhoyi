package io.openhoyi.mobile

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

internal enum class AiEndpointRejectReason {
    EMPTY,
    MALFORMED,
    INVALID_SCHEME,
    HTTPS_REQUIRED,
    USERINFO_FORBIDDEN,
    QUERY_OR_FRAGMENT_FORBIDDEN,
    INVALID_PORT,
    DNS_FAILED,
    PRIVATE_OR_LOOPBACK_BLOCKED,
    CLOUD_METADATA_BLOCKED,
    PUBLIC_HTTP_BLOCKED,
    UNSAFE_ADDRESS,
    UNSAFE_HEADER,
}

internal class AiEndpointRejectedException(val reason: AiEndpointRejectReason) : IOException(reason.name)

internal data class AiValidatedUrl(
    val url: URL,
    val scheme: String,
    val host: String,
    val port: Int,
    val normalizedHostPort: String,
) {
    val isHttps: Boolean get() = scheme == "https"
}

internal data class AiResolvedEndpoint(
    val validated: AiValidatedUrl,
    val addresses: List<InetAddress>,
)

/**
 * Dual-layer URL + DNS security guard against SSRF, DNS rebinding, cloud metadata access,
 * userinfo/query/fragment injection, and accidental plaintext HTTP over public networks.
 */
internal object AiEndpointPolicy {
    private val FORBIDDEN_HEADERS = setOf(
        "host", "cookie", "connection", "transfer-encoding", "authorization",
        "content-length", "proxy-authorization", "te", "upgrade",
    )

    fun validateHeaders(headers: Map<String, String>) {
        headers.forEach { (k, v) ->
            if (k.isBlank() || k.lowercase() in FORBIDDEN_HEADERS) {
                throw AiEndpointRejectedException(AiEndpointRejectReason.UNSAFE_HEADER)
            }
            if (k.any { it.code < 33 || it.code > 126 || it == ':' } ||
                v.any { it == '\r' || it == '\n' || it.code == 0 || it.code < 32 }) {
                throw AiEndpointRejectedException(AiEndpointRejectReason.UNSAFE_HEADER)
            }
        }
    }

    fun validateUrl(raw: String, allowInsecureLanHttp: Boolean): AiValidatedUrl {
        if (raw.any { it == '\r' || it == '\n' || it.code == 0 }) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.MALFORMED)
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw AiEndpointRejectedException(AiEndpointRejectReason.EMPTY)
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.MALFORMED)
        }
        val uri = try { URI(trimmed) } catch (_: Exception) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.MALFORMED)
        }
        val scheme = uri.scheme?.lowercase() ?: throw AiEndpointRejectedException(AiEndpointRejectReason.INVALID_SCHEME)
        when (scheme) {
            "https" -> Unit
            "http" -> if (!allowInsecureLanHttp) throw AiEndpointRejectedException(AiEndpointRejectReason.HTTPS_REQUIRED)
            else -> throw AiEndpointRejectedException(AiEndpointRejectReason.INVALID_SCHEME)
        }
        if (uri.rawUserInfo != null || uri.userInfo != null) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.USERINFO_FORBIDDEN)
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.QUERY_OR_FRAGMENT_FORBIDDEN)
        }
        val host = uri.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: throw AiEndpointRejectedException(AiEndpointRejectReason.MALFORMED)
        if (host.contains('@')) throw AiEndpointRejectedException(AiEndpointRejectReason.USERINFO_FORBIDDEN)
        val rawPort = uri.port
        if (rawPort != -1 && rawPort !in 1..65535) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.INVALID_PORT)
        }
        val port = if (rawPort == -1) (if (scheme == "https") 443 else 80) else rawPort
        val url = try { uri.toURL() } catch (_: Exception) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.MALFORMED)
        }
        val normalizedHostPort = if (rawPort == -1) host else "$host:$port"
        return AiValidatedUrl(url, scheme, host, port, normalizedHostPort)
    }

    fun validateAndResolve(
        rawUrl: String,
        allowInsecureLanHttp: Boolean,
        dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    ): AiResolvedEndpoint {
        val validated = validateUrl(rawUrl, allowInsecureLanHttp)
        val resolved = try {
            dnsResolver(validated.host).toList()
        } catch (_: Exception) {
            throw AiEndpointRejectedException(AiEndpointRejectReason.DNS_FAILED)
        }
        if (resolved.isEmpty()) throw AiEndpointRejectedException(AiEndpointRejectReason.DNS_FAILED)
        for (addr in resolved) {
            validateAddress(addr, validated.isHttps, allowInsecureLanHttp)
        }
        return AiResolvedEndpoint(validated, resolved)
    }

    internal fun validateAddress(address: InetAddress, isHttps: Boolean, allowInsecureLanHttp: Boolean) {
        val ipv4 = extractIpv4Bytes(address)
        if (ipv4 != null) {
            val b0 = ipv4[0].toInt() and 0xFF
            val b1 = ipv4[1].toInt() and 0xFF
            // 169.254.0.0/16: Link-local & Cloud Metadata (169.254.169.254) — permanently blocked everywhere.
            if (b0 == 169 && b1 == 254) throw AiEndpointRejectedException(AiEndpointRejectReason.CLOUD_METADATA_BLOCKED)
            // 0.0.0.0/8 (unspecified), 224.0.0.0/4 (multicast), 240.0.0.0/4 (reserved/broadcast)
            if (b0 == 0 || b0 >= 224) throw AiEndpointRejectedException(AiEndpointRejectReason.UNSAFE_ADDRESS)

            val isLoopback = b0 == 127
            val isRfc1918 = (b0 == 10) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168)
            val isCgnat = b0 == 100 && b1 in 64..127

            if (!isHttps) {
                // Plaintext HTTP is ONLY permitted for loopback or RFC1918 LAN addresses.
                if (!allowInsecureLanHttp) throw AiEndpointRejectedException(AiEndpointRejectReason.HTTPS_REQUIRED)
                if (!isLoopback && !isRfc1918) throw AiEndpointRejectedException(AiEndpointRejectReason.PUBLIC_HTTP_BLOCKED)
            } else if (!allowInsecureLanHttp) {
                // Cloud HTTPS mode blocks loopback, RFC1918 private, and CGNAT.
                if (isLoopback || isRfc1918 || isCgnat) {
                    throw AiEndpointRejectedException(AiEndpointRejectReason.PRIVATE_OR_LOOPBACK_BLOCKED)
                }
            }
            return
        }

        // Pure IPv6 handling
        val bytes = address.address
        require(bytes.size == 16)
        val isUnspecified = bytes.all { it == 0.toByte() }
        val isMulticast = (bytes[0].toInt() and 0xFF) == 0xFF
        if (isUnspecified || isMulticast) throw AiEndpointRejectedException(AiEndpointRejectReason.UNSAFE_ADDRESS)

        // Link-local fe80::/10 — permanently blocked everywhere.
        val isLinkLocal = (bytes[0].toInt() and 0xFF) == 0xFE && ((bytes[1].toInt() and 0xC0) == 0x80)
        // AWS IPv6 IMDS fd00:ec2::254 (0x0254) — permanently blocked everywhere.
        val isAwsImdsV6 = (bytes[0].toInt() and 0xFF) == 0xFD && bytes[1] == 0.toByte() &&
            (bytes[2].toInt() and 0xFF) == 0x0E && (bytes[3].toInt() and 0xFF) == 0xC2 &&
            (bytes[14].toInt() and 0xFF) == 0x02 && (bytes[15].toInt() and 0xFF) == 0x54
        if (isLinkLocal || isAwsImdsV6) throw AiEndpointRejectedException(AiEndpointRejectReason.CLOUD_METADATA_BLOCKED)

        val isLoopback = address.isLoopbackAddress
        val isUla = (bytes[0].toInt() and 0xFE) == 0xFC // fc00::/7

        if (!isHttps) {
            if (!allowInsecureLanHttp) throw AiEndpointRejectedException(AiEndpointRejectReason.HTTPS_REQUIRED)
            if (!isLoopback) throw AiEndpointRejectedException(AiEndpointRejectReason.PUBLIC_HTTP_BLOCKED)
        } else if (!allowInsecureLanHttp) {
            if (isLoopback || isUla) {
                throw AiEndpointRejectedException(AiEndpointRejectReason.PRIVATE_OR_LOOPBACK_BLOCKED)
            }
        }
    }

    /** Extract IPv4 bytes for plain IPv4, IPv4-mapped IPv6 (::ffff:a.b.c.d), and deprecated IPv4-compatible IPv6 (::a.b.c.d). */
    private fun extractIpv4Bytes(address: InetAddress): ByteArray? {
        if (address is Inet4Address) return address.address
        if (address is Inet6Address) {
            val b = address.address
            if (b.size == 16 && (0 until 10).all { b[it] == 0.toByte() }) {
                if (b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()) {
                    return b.copyOfRange(12, 16)
                }
                // Deprecated IPv4-compatible IPv6 ::a.b.c.d (excluding ::0 and ::1).
                if (b[10] == 0.toByte() && b[11] == 0.toByte()) {
                    val isZero = b[12] == 0.toByte() && b[13] == 0.toByte() && b[14] == 0.toByte() && b[15] == 0.toByte()
                    val isLoopback = b[12] == 0.toByte() && b[13] == 0.toByte() && b[14] == 0.toByte() && b[15] == 1.toByte()
                    if (!isZero && !isLoopback) return b.copyOfRange(12, 16)
                }
            }
        }
        return null
    }

    internal fun createPinnedSslSocketFactory(
        resolved: AiResolvedEndpoint,
        allowInsecureLanHttp: Boolean,
        delegate: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
        connectTimeoutMs: Int = 15_000,
    ): SSLSocketFactory = PinnedSSLSocketFactory(
        delegate = delegate,
        allowedAddresses = resolved.addresses,
        sniHost = resolved.validated.host,
        allowInsecureLanHttp = allowInsecureLanHttp,
        connectTimeoutMs = connectTimeoutMs,
    )

    /**
     * Opens a pinned connection using the already-validated InetAddress list so DNS cannot rebind
     * between policy verification and TCP connect, while preserving TLS SNI, hostname verification,
     * and Android instrumentation HTTP sandbox compatibility.
     */
    fun openPinnedConnection(
        resolved: AiResolvedEndpoint,
        connectTimeoutMs: Int = 15_000,
        allowInsecureLanHttp: Boolean = !resolved.validated.isHttps,
    ): HttpURLConnection {
        val validated = resolved.validated
        if (validated.isHttps) {
            val conn = validated.url.openConnection() as HttpsURLConnection
            conn.sslSocketFactory = createPinnedSslSocketFactory(
                resolved = resolved,
                allowInsecureLanHttp = allowInsecureLanHttp,
                delegate = conn.sslSocketFactory,
                connectTimeoutMs = connectTimeoutMs,
            )
            return conn
        } else {
            // Prefer IPv4 first on dual-stack LAN hosts if available, and strip any IPv6 %scopeId.
            val targetAddress = resolved.addresses.firstOrNull { it is Inet4Address } ?: resolved.addresses.first()
            val cleanHostAddress = targetAddress.hostAddress?.substringBefore('%').orEmpty()
            val ipHost = if (targetAddress is Inet6Address) "[$cleanHostAddress]" else cleanHostAddress
            val pinnedUrl = URL("http", ipHost, validated.port, validated.url.file)
            val conn = pinnedUrl.openConnection() as HttpURLConnection
            conn.setRequestProperty("Host", validated.normalizedHostPort)
            return conn
        }
    }

    fun normalizedHostKey(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return runCatching {
            val uri = URI(trimmed)
            val host = uri.host?.lowercase().orEmpty()
            val port = uri.port
            if (port > 0) "$host:$port" else host
        }.getOrDefault("")
    }

    fun normalizedSchemeHostKey(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.lowercase().orEmpty()
            val port = uri.port
            val hostPort = if (port > 0) "$host:$port" else host
            if (scheme.isNotEmpty() && hostPort.isNotEmpty()) "$scheme|$hostPort" else hostPort
        }.getOrDefault("")
    }

    private class PinnedSSLSocketFactory(
        private val delegate: SSLSocketFactory,
        private val allowedAddresses: List<InetAddress>,
        private val sniHost: String,
        private val allowInsecureLanHttp: Boolean,
        private val connectTimeoutMs: Int,
    ) : SSLSocketFactory() {
        private val allowedRawBytes: List<ByteArray> = allowedAddresses.map { it.address }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        private fun verifyPeerAddress(peer: InetAddress?) {
            if (peer == null) throw AiEndpointRejectedException(AiEndpointRejectReason.UNSAFE_ADDRESS)
            // First run full IP policy so cloud metadata / RFC1918 / loopback get exact rejection reasons.
            validateAddress(peer, isHttps = true, allowInsecureLanHttp = allowInsecureLanHttp)
            // Then enforce strict membership in the pre-validated DNS resolution set (blocks DNS rebinding to any other IP).
            val raw = peer.address
            if (allowedRawBytes.none { it.contentEquals(raw) }) {
                throw AiEndpointRejectedException(AiEndpointRejectReason.UNSAFE_ADDRESS)
            }
        }

        override fun createSocket(): Socket = PinnedConnectSocket(allowedAddresses, connectTimeoutMs)

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            if (s != null) {
                try {
                    verifyPeerAddress(s.inetAddress)
                } catch (rejected: AiEndpointRejectedException) {
                    runCatching { s.close() }
                    throw rejected
                }
            }
            return delegate.createSocket(s, sniHost, port, autoClose)
        }

        override fun createSocket(host: String?, port: Int): Socket = createPinned(port)
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = createPinned(port)
        override fun createSocket(host: InetAddress?, port: Int): Socket = createPinned(port)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createPinned(port)

        private fun createPinned(port: Int): Socket {
            var lastError: IOException? = null
            for (addr in allowedAddresses) {
                val raw = Socket()
                try {
                    raw.connect(InetSocketAddress(addr, port), connectTimeoutMs)
                    return delegate.createSocket(raw, sniHost, port, true)
                } catch (e: IOException) {
                    runCatching { raw.close() }
                    lastError = e
                }
            }
            throw lastError ?: AiEndpointRejectedException(AiEndpointRejectReason.DNS_FAILED)
        }
    }

    /** Unconnected socket that ignores any untrusted connect() hostname and connects strictly to validated IPs. */
    private class PinnedConnectSocket(
        private val allowedAddresses: List<InetAddress>,
        private val defaultTimeoutMs: Int,
    ) : Socket() {
        override fun connect(endpoint: java.net.SocketAddress?) {
            connect(endpoint, defaultTimeoutMs)
        }

        override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
            val port = (endpoint as? InetSocketAddress)?.port
                ?: throw AiEndpointRejectedException(AiEndpointRejectReason.MALFORMED)
            val effectiveTimeout = if (timeout > 0) timeout else defaultTimeoutMs
            var lastError: IOException? = null
            for (addr in allowedAddresses) {
                try {
                    super.connect(InetSocketAddress(addr, port), effectiveTimeout)
                    return
                } catch (e: IOException) {
                    lastError = e
                }
            }
            throw lastError ?: AiEndpointRejectedException(AiEndpointRejectReason.DNS_FAILED)
        }
    }
}

/**
 * Debug/Mock-only local proxy override so QA can route even cloud presets through
 * scripts/mock_ai_provider_server.py over `adb reverse tcp:18080 tcp:18080`.
 * Physically unreachable in Release builds.
 */
internal object AiDebugProxyOverride {
    private const val PREFS = "ai_debug_proxy_override_v1"
    private const val KEY_PREFIX = "base_url_"

    fun isAvailable(): Boolean = BuildConfig.DEBUG || BuildConfig.MOCK_MODE

    fun resolveBaseUrl(context: Context, providerId: String): String? {
        if (!isAvailable()) return null
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("$KEY_PREFIX$providerId", null)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // Debug/Mock override only allows loopback proxy endpoints.
        val validated = runCatching { AiEndpointPolicy.validateUrl(raw, allowInsecureLanHttp = true) }.getOrNull() ?: return null
        return if (validated.host == "127.0.0.1" || validated.host == "localhost") raw else null
    }

    fun setOverride(context: Context, providerId: String, baseUrl: String?): Boolean {
        if (!isAvailable()) return false
        val editor = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (baseUrl.isNullOrBlank()) editor.remove("$KEY_PREFIX$providerId")
        else editor.putString("$KEY_PREFIX$providerId", baseUrl.trim())
        return editor.commit()
    }

    fun clearAll(context: Context): Boolean {
        if (!isAvailable()) return false
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }
}
