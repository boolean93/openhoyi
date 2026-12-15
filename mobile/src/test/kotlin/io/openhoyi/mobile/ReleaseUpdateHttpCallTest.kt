package io.openhoyi.mobile

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReleaseUpdateHttpCallTest {
    private fun fixture(code: Int = 94) = JSONObject(mapOf(
        "schemaVersion" to 1, "channel" to "develop-test", "repository" to "boolean93/openhoyi",
        "packageName" to "io.openhoyi.mobile", "versionCode" to code, "versionName" to "0.2.0-dev.$code",
        "apkSha256" to "a".repeat(64), "signerCertificateSha256" to "b".repeat(64),
        "declaredSourceCommit" to "c".repeat(40), "sourceCommitVerified" to false, "releaseTag" to "dev-$code",
        "publishedAt" to "2026-11-12T11:40:15Z", "apkFile" to "OpenHOYI.apk", "apkSize" to 100,
        "releaseUrl" to "https://github.com/boolean93/openhoyi/releases/tag/dev-$code",
        "downloadUrl" to "https://github.com/boolean93/openhoyi/releases/download/dev-$code/OpenHOYI.apk",
        "distributionUrl" to "https://github.com/boolean93/openhoyi/releases/download/dev-$code/distribution.json",
        "checksumsUrl" to "https://github.com/boolean93/openhoyi/releases/download/dev-$code/SHA256SUMS.txt",
    )).toString().toByteArray()
    private class Connection(val bytes: ByteArray, val code: Int = 200, val length: Long = -1,
        val headers: Map<String,String> = emptyMap()) : HttpsURLConnection(URL(ReleaseUpdateIndex.URL)) {
        var disconnected = false
        var inputClosed = false
        var stream: InputStream = object : ByteArrayInputStream(bytes) {
            override fun close() { inputClosed = true; super.close() }
        }
        override fun getResponseCode() = code
        override fun getHeaderField(name: String?) = headers[name]
        override fun getContentLengthLong() = length
        override fun getInputStream() = stream
        override fun disconnect() { disconnected = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
    private fun fails(block: () -> Unit) {
        try { block(); fail("Invalid HTTP response accepted") } catch (_: Exception) { }
    }
    @Test fun cnbIsPreferredByDefaultAndFollowsSingleExactAssetRedirect() {
        val urls = mutableListOf<String>()
        val assetUrl = "https://asset.cnb.cool/assets/t/index-token-1"
        val result = ReleaseUpdateHttpCall { url ->
            urls += url.toString()
            if (url.toString() == ReleaseUpdateIndex.CNB_URL) {
                Connection(byteArrayOf(), 302, headers = mapOf("Location" to assetUrl))
            } else {
                Connection(fixture())
            }
        }.execute()
        assertEquals(94L, result.versionCode)
        assertEquals(listOf(ReleaseUpdateIndex.CNB_URL, assetUrl), urls)
    }
    @Test fun mismatchedMirrorSignerCannotMaskCanonicalRelease() {
        val urls = mutableListOf<String>()
        val result = ReleaseUpdateHttpCall(acceleratedEnabled = true, installedVersionCode = 93,
            installedSignerSha256 = "b".repeat(64)) { url ->
            urls += url.toString()
            if (urls.size <= 2) Connection(String(fixture(96)).replace("b".repeat(64), "d".repeat(64)).toByteArray())
            else Connection(fixture(95))
        }.execute()
        assertEquals(95L, result.versionCode)
        assertEquals(listOf(ReleaseUpdateIndex.CNB_URL, ReleaseUpdateIndex.ACCELERATED_URL, ReleaseUpdateIndex.URL), urls)
    }
    @Test fun domesticFirstAnonymousBoundedRequest() {
        val c = Connection(fixture()); val urls = mutableListOf<String>()
        val result = ReleaseUpdateHttpCall(acceleratedEnabled = true) { url -> urls += url.toString(); c }.execute()
        assertEquals(94L, result.versionCode); assertEquals(listOf(ReleaseUpdateIndex.CNB_URL), urls)
        assertFalse(c.instanceFollowRedirects); assertFalse(c.useCaches)
        assertEquals(2000, c.connectTimeout); assertEquals(2000, c.readTimeout)
        assertEquals("GET", c.requestMethod); assertNull(c.getRequestProperty("Authorization"))
        assertTrue(c.inputClosed); assertTrue(c.disconnected)
    }
    @Test fun untrustedRedirectsAreRejectedAndFallBackAcrossSources() {
        for (bad in listOf("https://evil.test/updates", "http://asset.cnb.cool/assets/t/x",
            "https://asset.cnb.cool/assets/../secret", ReleaseUpdateIndex.URL,
            ReleaseUpdateIndex.ACCELERATED_URL + "?token=secret")) {
            val attempts = mutableListOf<String>()
            assertEquals(94L, ReleaseUpdateHttpCall { url ->
                attempts += url.toString()
                if (attempts.size <= 2) Connection(byteArrayOf(), 302, headers = mapOf("Location" to bad))
                else Connection(fixture())
            }.execute().versionCode)
            assertEquals(listOf(ReleaseUpdateIndex.CNB_URL, ReleaseUpdateIndex.ACCELERATED_URL, ReleaseUpdateIndex.URL), attempts)
        }
    }
    @Test fun networkHttpAndMalformedMirrorFallBackToCloudflareThenGithub() {
        for (bad in listOf(Connection(fixture(),404),Connection(byteArrayOf(0xc3.toByte(),0x28)),
            Connection("not JSON".toByteArray()),Connection(fixture(),length=ReleaseUpdateIndex.MAX_BYTES+1L),
            Connection(ByteArray(ReleaseUpdateIndex.MAX_BYTES+1){32}),Connection(fixture()).apply {
                stream=object:InputStream(){override fun read():Int=throw SocketTimeoutException("secret URL")}
            })) {
            val urls=mutableListOf<String>(); val good=Connection(fixture())
            assertEquals(94L,ReleaseUpdateHttpCall(acceleratedEnabled = true) { url ->
                urls+=url.toString()
                if(urls.size==1) bad else if (urls.size==2) Connection(byteArrayOf(), 503) else good
            }.execute().versionCode)
            assertEquals(listOf(ReleaseUpdateIndex.CNB_URL,ReleaseUpdateIndex.ACCELERATED_URL,ReleaseUpdateIndex.URL),urls)
            assertTrue(bad.disconnected);assertTrue(good.inputClosed);assertTrue(good.disconnected)
        }
    }
    @Test fun noRetryLoopAndPreserveCooldownIfAllSourcesFail() {
        var calls=0
        try { ReleaseUpdateHttpCall(acceleratedEnabled = true) { calls++;Connection(byteArrayOf(),if(calls==1)429 else 500,
            headers=mapOf("Retry-After" to "120")) }.execute();fail("failure expected") }
        catch(error:ReleaseUpdateHttpException){assertEquals(429,error.code);assertEquals("120",error.retryAfter)}
        assertEquals(3,calls)
        fails { ReleaseUpdateHttpCall(acceleratedEnabled = true) { Connection(byteArrayOf(),302) }.execute() }
    }
    @Test fun cancellationNeverStartsFallbackAndTotalDeadlineIsBounded() {
        var calls=0;val before=ReleaseUpdateHttpCall(acceleratedEnabled = true) { calls++;Connection(fixture()) };before.cancel()
        fails{before.execute()};assertEquals(0,calls)
        lateinit var active:ReleaseUpdateHttpCall
        val c=Connection(fixture()).apply{stream=object:ByteArrayInputStream(fixture()){
            override fun read(b:ByteArray,off:Int,len:Int):Int{active.cancel();return super.read(b,off,len)}
        }}
        active=ReleaseUpdateHttpCall(acceleratedEnabled = true) { calls++;c };fails{active.execute()};assertEquals(1,calls);assertTrue(c.disconnected)
        var time=0L;calls=0
        fails{ReleaseUpdateHttpCall(acceleratedEnabled = true, clock={time}) { calls++;time=11_000_000_000;Connection(fixture()) }.execute()}
        assertEquals(1,calls)
    }
    @Test fun staleMirrorChecksGithubButKeepsHealthyMirrorWhenGithubFails() {
        var calls=0
        assertEquals(95L,ReleaseUpdateHttpCall(acceleratedEnabled = true, installedVersionCode=94){calls++;Connection(fixture(if(calls<=2)94 else 95))}.execute().versionCode)
        assertEquals(3,calls);calls=0
        assertEquals(94L,ReleaseUpdateHttpCall(acceleratedEnabled = true, installedVersionCode=94){calls++;Connection(fixture(),if(calls==1)200 else 500)}.execute().versionCode)
        assertEquals(3,calls);calls=0
        assertEquals(95L,ReleaseUpdateHttpCall(acceleratedEnabled = true, installedVersionCode=94){calls++;Connection(fixture(95))}.execute().versionCode)
        assertEquals(1,calls)
    }
}
