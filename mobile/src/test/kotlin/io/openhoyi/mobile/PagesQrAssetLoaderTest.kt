package io.openhoyi.mobile

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PagesQrAssetLoaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakePng(tag: Byte = 1): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, tag, 0x00, 0x01, 0x02)

    private class FakeConnection(
        url: URL,
        private val bytes: ByteArray = ByteArray(0),
        private val code: Int = 200,
        private val length: Long = -1,
        private val responseHeaders: Map<String, String> = emptyMap(),
    ) : HttpsURLConnection(url) {
        val sentHeaders = linkedMapOf<String, String>()
        var disconnected = false

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) sentHeaders[key] = value
            super.setRequestProperty(key, value)
        }

        override fun getResponseCode(): Int = code
        override fun getHeaderField(name: String?): String? =
            responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getContentLengthLong(): Long = length
        override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
        override fun disconnect() { disconnected = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    @Test
    fun prefersCnbMirrorFollowsAssetRedirectAndPersistsCacheWithConditionalHeaders() {
        val cacheDir = tempFolder.newFolder("qr-cache")
        val urls = mutableListOf<String>()
        val connections = mutableListOf<FakeConnection>()
        val png = fakePng(1)
        val assetUrl = "https://asset.cnb.cool/assets/t/qr-token-1"

        val store = PagesQrAssetStore(cacheDir, nowMillis = { 1_700_000_000_000L }) { url ->
            urls += url.toString()
            if (url.toString() == PagesQrAsset.WECHAT_GROUP.cnbUrl()) {
                FakeConnection(
                    url = url,
                    code = 302,
                    responseHeaders = mapOf("Location" to assetUrl),
                ).also { connections += it }
            } else {
                FakeConnection(
                    url = url,
                    bytes = png,
                    code = 200,
                    responseHeaders = mapOf(
                        "ETag" to "\"abc-123\"",
                        "Last-Modified" to "Wed, 09 Dec 2026 17:13:18 GMT",
                    ),
                ).also { connections += it }
            }
        }

        val result = store.newFetchCall(PagesQrAsset.WECHAT_GROUP).execute()
        assertEquals(PagesQrFetchStatus.UPDATED, result.status)
        assertArrayEquals(png, result.bytes)
        assertEquals(listOf(PagesQrAsset.WECHAT_GROUP.cnbUrl(), assetUrl), urls)
        assertTrue(connections.all { it.disconnected })
        assertArrayEquals(png, store.readCachedBytes(PagesQrAsset.WECHAT_GROUP))
        assertEquals("\"abc-123\"", store.readMeta(PagesQrAsset.WECHAT_GROUP).etag)

        val secondConnections = mutableListOf<FakeConnection>()
        val store2 = PagesQrAssetStore(cacheDir) { url ->
            if (url.toString() == PagesQrAsset.WECHAT_GROUP.cnbUrl()) {
                FakeConnection(url = url, code = 302, responseHeaders = mapOf("Location" to assetUrl))
                    .also { secondConnections += it }
            } else {
                FakeConnection(url = url, code = 304).also { secondConnections += it }
            }
        }
        val secondResult = store2.newFetchCall(PagesQrAsset.WECHAT_GROUP).execute()
        assertEquals(PagesQrFetchStatus.NOT_MODIFIED, secondResult.status)
        assertArrayEquals(png, secondResult.bytes)
        assertEquals("\"abc-123\"", secondConnections.last().sentHeaders["If-None-Match"])
        assertEquals("Wed, 09 Dec 2026 17:13:18 GMT", secondConnections.last().sentHeaders["If-Modified-Since"])
    }

    @Test
    fun fallsBackToCloudflareThenGithubPagesAndRejectsUntrustedCnbRedirect() {
        val cacheDir = tempFolder.newFolder("qr-fallback")
        val urls = mutableListOf<String>()
        val png = fakePng(2)

        val store = PagesQrAssetStore(cacheDir) { url ->
            urls += url.toString()
            when (urls.size) {
                1 -> FakeConnection(url = url, code = 302, responseHeaders = mapOf("Location" to "https://evil.example/assets/x"))
                2 -> throw IOException("Cloudflare unreachable")
                else -> FakeConnection(url = url, bytes = png, code = 200)
            }
        }

        val result = store.newFetchCall(PagesQrAsset.WECHAT_SPONSOR).execute()
        assertEquals(PagesQrFetchStatus.UPDATED, result.status)
        assertArrayEquals(png, result.bytes)
        assertEquals(
            listOf(
                PagesQrAsset.WECHAT_SPONSOR.cnbUrl(),
                PagesQrAsset.WECHAT_SPONSOR.acceleratedUrl(),
                PagesQrAsset.WECHAT_SPONSOR.githubPagesUrl(),
            ),
            urls,
        )
    }

    @Test
    fun rejectsNonImageHtmlResponseWithoutCorruptingExistingCache() {
        val cacheDir = tempFolder.newFolder("qr-html")
        val initialPng = fakePng(3)
        val html = "<html><body>404 Not Found</body></html>".toByteArray()

        val store = PagesQrAssetStore(cacheDir) { url ->
            FakeConnection(url = url, bytes = html, code = 200)
        }
        store.writeCache(PagesQrAsset.WECHAT_GROUP, initialPng, PagesQrCacheMeta(etag = "\"v1\""))

        try {
            store.newFetchCall(PagesQrAsset.WECHAT_GROUP).execute()
            fail("Expected HTML payload to be rejected")
        } catch (_: IOException) {
            // Expected
        }
        assertArrayEquals(initialPng, store.readCachedBytes(PagesQrAsset.WECHAT_GROUP))
    }

    @Test
    fun forceRefreshAddsCacheBusterAndSkipsConditionalHeaders() {
        val cacheDir = tempFolder.newFolder("qr-force")
        val oldPng = fakePng(4)
        val newPng = fakePng(5)
        val urls = mutableListOf<String>()
        val connections = mutableListOf<FakeConnection>()

        val store = PagesQrAssetStore(cacheDir, nowMillis = { 123456789L }) { url ->
            urls += url.toString()
            FakeConnection(url = url, bytes = newPng, code = 200, responseHeaders = mapOf("ETag" to "\"v2\""))
                .also { connections += it }
        }
        store.writeCache(PagesQrAsset.WECHAT_GROUP, oldPng, PagesQrCacheMeta(etag = "\"v1\""))

        val result = store.newFetchCall(PagesQrAsset.WECHAT_GROUP, forceRefresh = true).execute()
        assertEquals(PagesQrFetchStatus.UPDATED, result.status)
        assertArrayEquals(newPng, result.bytes)
        assertEquals(listOf("${PagesQrAsset.WECHAT_GROUP.cnbUrl()}?t=123456789"), urls)
        assertNull(connections.single().sentHeaders["If-None-Match"])
        assertNull(connections.single().sentHeaders["If-Modified-Since"])
    }

    @Test
    fun rejectsOversizedPayloadAndValidatesImageMagicBytes() {
        val cacheDir = tempFolder.newFolder("qr-size")
        val store = PagesQrAssetStore(cacheDir) { url ->
            FakeConnection(
                url = url,
                bytes = fakePng(),
                code = 200,
                length = PagesQrAssets.MAX_IMAGE_BYTES.toLong() + 1L,
            )
        }
        try {
            store.newFetchCall(PagesQrAsset.WECHAT_SPONSOR).execute()
            fail("Expected oversized image to be rejected")
        } catch (_: IOException) {
            // Expected
        }
        assertTrue(PagesQrAssets.isSupportedImageBytes(fakePng()))
        assertTrue(PagesQrAssets.isSupportedImageBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(PagesQrAssets.isSupportedImageBytes("RIFF1234WEBP".toByteArray()))
        assertFalse(PagesQrAssets.isSupportedImageBytes("<html>404</html>".toByteArray()))
    }
}
