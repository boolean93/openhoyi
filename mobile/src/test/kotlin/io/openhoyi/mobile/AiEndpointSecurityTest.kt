package io.openhoyi.mobile

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.URL

/**
 * Layer 1 security guard tests:
 * - HTTPS enforcement for cloud endpoints
 * - No 301/302 redirects
 * - Cloud metadata (169.254.169.254, fe80::, ::ffff:169.254.169.254) blocked in ALL modes
 * - RFC1918 / loopback / ULA SSRF blocked in cloud mode
 * - Public plaintext HTTP blocked even when LAN HTTP is enabled
 * - DNS rebinding validation & userinfo/query/fragment/header injection rejection
 * - Secret key never leaks into exceptions or diagnostics
 */
class AiEndpointSecurityTest {
    private fun ip(vararg bytes: Int): InetAddress =
        InetAddress.getByAddress(bytes.map { it.toByte() }.toByteArray())

    private fun ipv6(hex: String): InetAddress = InetAddress.getByName(hex)

    @Test fun cloudModeEnforcesHttpsAndBlocksInjectionSyntax() {
        val rejected = listOf(
            "" to AiEndpointRejectReason.EMPTY,
            "http://api.openai.com/v1/chat/completions" to AiEndpointRejectReason.HTTPS_REQUIRED,
            "ftp://api.openai.com/v1/chat/completions" to AiEndpointRejectReason.INVALID_SCHEME,
            "https://user:pass@api.openai.com/v1/chat/completions" to AiEndpointRejectReason.USERINFO_FORBIDDEN,
            "https://api.openai.com/v1/chat/completions?key=123" to AiEndpointRejectReason.QUERY_OR_FRAGMENT_FORBIDDEN,
            "https://api.openai.com/v1/chat/completions#frag" to AiEndpointRejectReason.QUERY_OR_FRAGMENT_FORBIDDEN,
            "https://api.openai.com/v1/chat/completions\r\n" to AiEndpointRejectReason.MALFORMED,
        )
        for ((url, expected) in rejected) {
            val err = runCatching { AiEndpointPolicy.validateUrl(url, allowInsecureLanHttp = false) }
                .exceptionOrNull() as? AiEndpointRejectedException
            assertNotNull("Expected rejection for $url", err)
            assertEquals("Wrong reason for $url", expected, err!!.reason)
        }
        val ok = AiEndpointPolicy.validateUrl("https://api.openai.com/v1/chat/completions", allowInsecureLanHttp = false)
        assertEquals("api.openai.com", ok.host)
        assertEquals(443, ok.port)
    }

    @Test fun cloudMetadataAndLinkLocalArePermanentlyBlockedInBothCloudAndLanModes() {
        val metadataAddresses = listOf(
            ip(169, 254, 169, 254),
            ip(169, 254, 0, 1),
            ipv6("fe80::1"),
            ipv6("::ffff:169.254.169.254"),
            ipv6("fd00:ec2::254"),
        )
        for (addr in metadataAddresses) {
            for (allowLan in listOf(false, true)) {
                val url = if (allowLan) "http://metadata.internal/v1/chat/completions" else "https://metadata.example.com/v1/chat/completions"
                val err = runCatching {
                    AiEndpointPolicy.validateAndResolve(url, allowInsecureLanHttp = allowLan) { arrayOf(addr) }
                }.exceptionOrNull() as? AiEndpointRejectedException
                assertNotNull("Metadata IP $addr must be blocked (allowLan=$allowLan)", err)
                assertEquals(AiEndpointRejectReason.CLOUD_METADATA_BLOCKED, err!!.reason)
            }
        }
    }

    @Test fun cloudHttpsBlocksLoopbackPrivateRfc1918CgnatAndIpv6Ula() {
        val blockedInCloud = listOf(
            ip(127, 0, 0, 1),
            ip(10, 0, 0, 5),
            ip(172, 16, 0, 1),
            ip(172, 31, 255, 254),
            ip(192, 168, 1, 10),
            ip(100, 64, 0, 1),
            ipv6("::1"),
            ipv6("fc00::1"),
            ipv6("fd12:3456::1"),
            ipv6("::ffff:192.168.1.1"),
            ipv6("::ffff:127.0.0.1"),
        )
        for (addr in blockedInCloud) {
            val err = runCatching {
                AiEndpointPolicy.validateAndResolve("https://rebind.example.com/v1/chat/completions", allowInsecureLanHttp = false) {
                    // Simulate DNS returning one public IP and one private IP (DNS rebinding / split-horizon).
                    arrayOf(ip(93, 184, 216, 34), addr)
                }
            }.exceptionOrNull() as? AiEndpointRejectedException
            assertNotNull("Expected SSRF block for $addr", err)
            assertEquals(AiEndpointRejectReason.PRIVATE_OR_LOOPBACK_BLOCKED, err!!.reason)
        }
        // Legitimate public IP passes cleanly.
        val resolved = AiEndpointPolicy.validateAndResolve("https://api.openai.com/v1/chat/completions", allowInsecureLanHttp = false) {
            arrayOf(ip(104, 18, 7, 192))
        }
        assertEquals(1, resolved.addresses.size)
    }

    @Test fun plaintextHttpPermitsOnlyLoopbackAndRfc1918AndPermanentlyBlocksPublicIps() {
        // Loopback & RFC1918 allowed when explicitly enabled
        val allowedLan = listOf(ip(127, 0, 0, 1), ip(10, 1, 2, 3), ip(172, 20, 1, 1), ip(192, 168, 1, 88), ipv6("::1"))
        for (addr in allowedLan) {
            val resolved = AiEndpointPolicy.validateAndResolve("http://ollama.local:11434/v1/chat/completions", allowInsecureLanHttp = true) {
                arrayOf(addr)
            }
            assertEquals(addr, resolved.addresses.single())
        }

        // Public IP over plaintext HTTP is PERMANENTLY blocked even with allowInsecureLanHttp = true!
        val publicIps = listOf(ip(8, 8, 8, 8), ip(1, 1, 1, 1), ip(93, 184, 216, 34), ipv6("2606:4700:4700::1111"))
        for (addr in publicIps) {
            val err = runCatching {
                AiEndpointPolicy.validateAndResolve("http://public-proxy.example.com/v1/chat/completions", allowInsecureLanHttp = true) {
                    arrayOf(addr)
                }
            }.exceptionOrNull() as? AiEndpointRejectedException
            assertNotNull("Public plaintext HTTP must be blocked for $addr", err)
            assertEquals(AiEndpointRejectReason.PUBLIC_HTTP_BLOCKED, err!!.reason)
        }
    }

    @Test fun unsafeHeadersAndRedirectsAreRejectedAndKeysNeverLeak() = runBlocking {
        for (bad in listOf(
            mapOf("Host" to "evil.example.com"),
            mapOf("Cookie" to "sid=1"),
            mapOf("Authorization" to "Bearer steal"),
            mapOf("X-Test" to "ok\r\nInjected: bad"),
        )) {
            val err = runCatching { AiEndpointPolicy.validateHeaders(bad) }.exceptionOrNull() as? AiEndpointRejectedException
            assertEquals(AiEndpointRejectReason.UNSAFE_HEADER, err?.reason)
        }
        // Safe controlled headers pass.
        AiEndpointPolicy.validateHeaders(mapOf("X-Title" to "OpenHOYI", "HTTP-Referer" to "https://openhoyi.io"))

        // Redirects (301/302) are rejected with instanceFollowRedirects=false and never leak key!
        val secretKey = "sk-secret-never-leak-987654"
        for (code in listOf(301, 302)) {
            val fake = FakeAiConnection(code, "Redirect to https://evil.invalid/$secretKey", URL("https://api.openai.com/v1/chat/completions"))
            val transport = AiSafeTransport(
                key = { secretKey },
                keyStillCurrent = { true },
                budget = AiRequestBudget(),
                connection = { fake },
                endpointConfig = AiTransportEndpoint(
                    chatEndpoint = "https://api.openai.com/v1/chat/completions",
                    searchEndpoint = null,
                    protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                ),
            )
            val failure = runCatching {
                transport.post("chat/completions", """{"model":"gpt-4o"}""", String::class, String::class)
            }.exceptionOrNull() as AiFailure
            assertEquals(AiProblem.NETWORK, failure.problem)
            assertFalse(fake.instanceFollowRedirects)
            assertFalse(fake.errorRead)
            assertFalse(failure.toString().contains(secretKey))
            assertFalse(failure.diagnostic?.label().orEmpty().contains(secretKey))
        }
    }

    @Test fun ssrfDnsFailureInsideTransportBlocksBeforeConnectionOpens() = runBlocking {
        var opened = 0
        val transport = AiSafeTransport(
            key = { "sk-valid-sentinel-key" },
            keyStillCurrent = { true },
            budget = AiRequestBudget(),
            connection = { opened++; FakeAiConnection(url = it) },
            endpointConfig = AiTransportEndpoint(
                chatEndpoint = "https://evil-ssrf.example.com/v1/chat/completions",
                searchEndpoint = null,
                protocol = AiWireProtocol.OPENAI_COMPATIBLE,
                allowInsecureLanHttp = false,
                dnsResolver = { arrayOf(ip(169, 254, 169, 254)) },
            ),
        )
        val failure = runCatching {
            transport.post("chat/completions", """{"model":"gpt-4o"}""", String::class, String::class)
        }.exceptionOrNull() as AiFailure
        assertEquals(AiProblem.NETWORK, failure.problem)
        assertEquals(AiFailureKind.TRANSPORT_CONTRACT, failure.diagnostic?.kind)
        assertEquals(0, opened)
    }

    @Test fun pinnedSslSocketFactoryFourArgAndZeroArgBlockDnsRebindingAndPreserveSni() {
        val allowedPublicIp = ip(104, 18, 7, 192)
        val resolved = AiEndpointPolicy.validateAndResolve(
            "https://api.openai.com/v1/chat/completions",
            allowInsecureLanHttp = false,
        ) { arrayOf(allowedPublicIp) }

        var capturedSniHost: String? = null
        val fakeDelegate = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: java.net.Socket?, host: String?, port: Int, autoClose: Boolean): java.net.Socket {
                capturedSniHost = host
                return s ?: java.net.Socket()
            }
            override fun createSocket(host: String?, port: Int): java.net.Socket = java.net.Socket()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): java.net.Socket = java.net.Socket()
            override fun createSocket(host: InetAddress?, port: Int): java.net.Socket = java.net.Socket()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): java.net.Socket = java.net.Socket()
        }
        val factory = AiEndpointPolicy.createPinnedSslSocketFactory(
            resolved = resolved,
            allowInsecureLanHttp = false,
            delegate = fakeDelegate,
        )

        fun fakeConnectedSocket(peer: InetAddress): Pair<java.net.Socket, java.util.concurrent.atomic.AtomicBoolean> {
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val sock = object : java.net.Socket() {
                override fun getInetAddress(): InetAddress = peer
                override fun close() { closed.set(true) }
            }
            return sock to closed
        }

        // 1. Rebound to cloud metadata 169.254.169.254 -> rejected + socket closed immediately!
        val (imdsSock, imdsClosed) = fakeConnectedSocket(ip(169, 254, 169, 254))
        val imdsErr = runCatching { factory.createSocket(imdsSock, "api.openai.com", 443, true) }
            .exceptionOrNull() as? AiEndpointRejectedException
        assertEquals(AiEndpointRejectReason.CLOUD_METADATA_BLOCKED, imdsErr?.reason)
        assertTrue(imdsClosed.get())

        // 2. Rebound to loopback 127.0.0.1 -> rejected + socket closed immediately!
        val (loSock, loClosed) = fakeConnectedSocket(ip(127, 0, 0, 1))
        val loErr = runCatching { factory.createSocket(loSock, "api.openai.com", 443, true) }
            .exceptionOrNull() as? AiEndpointRejectedException
        assertEquals(AiEndpointRejectReason.PRIVATE_OR_LOOPBACK_BLOCKED, loErr?.reason)
        assertTrue(loClosed.get())

        // 3. Rebound to unvalidated third-party public IP (not in pre-validated DNS set) -> rejected + closed!
        val (otherPublicSock, otherClosed) = fakeConnectedSocket(ip(93, 184, 216, 34))
        val otherErr = runCatching { factory.createSocket(otherPublicSock, "api.openai.com", 443, true) }
            .exceptionOrNull() as? AiEndpointRejectedException
        assertEquals(AiEndpointRejectReason.UNSAFE_ADDRESS, otherErr?.reason)
        assertTrue(otherClosed.get())

        // 4. Legitimate pre-validated IP passes and preserves SNI hostname!
        val (okSock, okClosed) = fakeConnectedSocket(allowedPublicIp)
        factory.createSocket(okSock, "104.18.7.192", 443, true)
        assertFalse(okClosed.get())
        assertEquals("api.openai.com", capturedSniHost)

        // 5. 0-arg createSocket() is supported (for OpenJDK HttpsClient) instead of throwing UnsupportedOperationException.
        assertNotNull(factory.createSocket())

        // 6. Deprecated IPv4-compatible IPv6 ::169.254.169.254 and ::127.0.0.1 are also blocked!
        val compatImds = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))
        val compatErr = runCatching {
            AiEndpointPolicy.validateAndResolve("https://compat.example.com/v1/chat/completions", allowInsecureLanHttp = false) {
                arrayOf(compatImds)
            }
        }.exceptionOrNull() as? AiEndpointRejectedException
        assertEquals(AiEndpointRejectReason.CLOUD_METADATA_BLOCKED, compatErr?.reason)
    }
}
