package io.openhoyi.mobile

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.net.URL
import java.util.Properties
import javax.net.ssl.HttpsURLConnection

internal enum class PagesQrAsset(
    val cacheKey: String,
    val relativePath: String,
    val cnbFileName: String,
    val galleryFileName: String,
) {
    WECHAT_GROUP(
        cacheKey = "wechat-group",
        relativePath = "assets/community/wechat-group.png",
        cnbFileName = "wechat-group.png",
        galleryFileName = "openhoyi-wechat-group.png",
    ),
    WECHAT_SPONSOR(
        cacheKey = "wechat-pay",
        relativePath = "assets/sponsor/wechat-pay.png",
        cnbFileName = "wechat-pay.png",
        galleryFileName = "openhoyi-wechat-pay.png",
    );

    fun cnbUrl(cacheBuster: Long? = null): String =
        appendCacheBuster(PagesQrAssets.CNB_BASE + cnbFileName, cacheBuster)

    fun acceleratedUrl(cacheBuster: Long? = null): String =
        appendCacheBuster(PagesQrAssets.ACCELERATED_BASE + relativePath, cacheBuster)

    fun githubPagesUrl(cacheBuster: Long? = null): String =
        appendCacheBuster(PagesQrAssets.GITHUB_PAGES_BASE + relativePath, cacheBuster)

    private fun appendCacheBuster(base: String, cacheBuster: Long?): String =
        if (cacheBuster == null) base else "$base?t=$cacheBuster"
}

internal object PagesQrAssets {
    const val CNB_BASE = "https://cnb.cool/openhoyi/openhoyi/-/releases/download/site-assets/"
    const val ACCELERATED_BASE = "https://openhoyi.ios.dog/boolean93.github.io/openhoyi/"
    const val GITHUB_PAGES_BASE = "https://boolean93.github.io/openhoyi/"
    const val SUPPORT_PAGE_URL = "https://boolean93.github.io/openhoyi/#support"
    const val CACHE_DIR_NAME = "pages_qr_cache"
    const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

    fun cacheDir(baseCacheDir: File): File = File(baseCacheDir, CACHE_DIR_NAME)

    /** Rejects non-image payloads (such as HTML 404/proxy pages) before touching disk cache. */
    fun isSupportedImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) return true
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) return true
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) return true
        return false
    }
}

internal data class PagesQrCacheMeta(
    val etag: String? = null,
    val lastModified: String? = null,
)

internal enum class PagesQrFetchStatus {
    UPDATED,
    NOT_MODIFIED,
}

internal data class PagesQrFetchResult(
    val status: PagesQrFetchStatus,
    val bytes: ByteArray,
    val sourceUrl: String,
)

/**
 * Fetches static QR images directly from the deployed GitHub Pages files
 * (accelerated mirror first, GitHub Pages fallback) with atomic disk caching
 * and conditional ETag/Last-Modified validation.
 */
internal class PagesQrAssetStore(
    private val cacheDirectory: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    fun imageFile(asset: PagesQrAsset): File = File(cacheDirectory, "${asset.cacheKey}.img")
    private fun metaFile(asset: PagesQrAsset): File = File(cacheDirectory, "${asset.cacheKey}.meta")

    fun readCachedBytes(asset: PagesQrAsset): ByteArray? {
        val file = imageFile(asset)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size > PagesQrAssets.MAX_IMAGE_BYTES || !PagesQrAssets.isSupportedImageBytes(bytes)) {
            runCatching { file.delete() }
            runCatching { metaFile(asset).delete() }
            return null
        }
        return bytes
    }

    internal fun readMeta(asset: PagesQrAsset): PagesQrCacheMeta {
        val file = metaFile(asset)
        if (!file.isFile) return PagesQrCacheMeta()
        val props = Properties()
        return runCatching {
            file.inputStream().use(props::load)
            PagesQrCacheMeta(
                etag = props.getProperty("etag")?.takeIf { it.isNotBlank() },
                lastModified = props.getProperty("lastModified")?.takeIf { it.isNotBlank() },
            )
        }.getOrDefault(PagesQrCacheMeta())
    }

    internal fun writeCache(asset: PagesQrAsset, bytes: ByteArray, meta: PagesQrCacheMeta) {
        require(bytes.size <= PagesQrAssets.MAX_IMAGE_BYTES && PagesQrAssets.isSupportedImageBytes(bytes)) {
            "Refusing to cache invalid QR image bytes"
        }
        cacheDirectory.mkdirs()
        atomicWrite(imageFile(asset), bytes)
        val props = Properties().apply {
            meta.etag?.takeIf { it.isNotBlank() }?.let { setProperty("etag", it) }
            meta.lastModified?.takeIf { it.isNotBlank() }?.let { setProperty("lastModified", it) }
        }
        val out = ByteArrayOutputStream()
        props.store(out, null)
        atomicWrite(metaFile(asset), out.toByteArray())
    }

    fun newFetchCall(asset: PagesQrAsset, forceRefresh: Boolean = false): PagesQrFetchCall =
        PagesQrFetchCall(this, asset, forceRefresh, nowMillis, open)

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, "${target.name}.${Thread.currentThread().id}.tmp")
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                target.writeBytes(bytes)
                temp.delete()
            }
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }
}

internal class PagesQrFetchCall(
    private val store: PagesQrAssetStore,
    private val asset: PagesQrAsset,
    private val forceRefresh: Boolean,
    private val nowMillis: () -> Long,
    private val open: (URL) -> HttpsURLConnection,
) {
    @Volatile private var cancelled = false
    @Volatile private var activeConnection: HttpsURLConnection? = null

    fun cancel() {
        cancelled = true
        runCatching { activeConnection?.disconnect() }
    }

    private fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("QR asset fetch cancelled")
        }
    }

    fun execute(): PagesQrFetchResult {
        checkActive()
        val cachedBytes = store.readCachedBytes(asset)
        val cachedMeta = if (!forceRefresh && cachedBytes != null) store.readMeta(asset) else PagesQrCacheMeta()
        val cacheBuster = if (forceRefresh) nowMillis() else null
        val urls = listOf(
            asset.cnbUrl(cacheBuster),
            asset.acceleratedUrl(cacheBuster),
            asset.githubPagesUrl(cacheBuster),
        )
        var lastError: Exception? = null
        for (url in urls) {
            checkActive()
            try {
                return request(url, cachedBytes, cachedMeta)
            } catch (interrupted: InterruptedIOException) {
                throw interrupted
            } catch (error: Exception) {
                checkActive()
                lastError = error
            }
        }
        throw (lastError ?: IOException("Unable to load QR asset ${asset.relativePath}"))
    }

    private fun request(
        url: String,
        cachedBytes: ByteArray?,
        cachedMeta: PagesQrCacheMeta,
    ): PagesQrFetchResult {
        val initialUri = URI(url)
        var address = initialUri
        var redirects = 0
        while (true) {
            checkActive()
            val connection = open(address.toURL())
            activeConnection = connection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 4_000
                connection.readTimeout = 6_000
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "image/png,image/webp,image/jpeg,*/*;q=0.8")
                connection.setRequestProperty("Cache-Control", "no-cache")
                if (!forceRefresh && cachedBytes != null) {
                    cachedMeta.etag?.let { connection.setRequestProperty("If-None-Match", it) }
                    cachedMeta.lastModified?.let { connection.setRequestProperty("If-Modified-Since", it) }
                }
                val code = connection.responseCode
                checkActive()
                if (initialUri.host == "cnb.cool" && code in setOf(301, 302, 303, 307, 308)) {
                    if (++redirects > 1) throw IOException("Too many QR redirects")
                    val location = connection.getHeaderField("Location") ?: throw IOException("Missing QR redirect")
                    val resolved = address.resolve(location)
                    if (!cnbAssetRedirectAllowed(resolved)) throw IOException("QR redirect rejected")
                    address = resolved
                    continue
                }
                if (code == 304) {
                    if (cachedBytes != null) {
                        return PagesQrFetchResult(
                            status = PagesQrFetchStatus.NOT_MODIFIED,
                            bytes = cachedBytes,
                            sourceUrl = url,
                        )
                    }
                    throw IOException("Received 304 without valid cached image")
                }
                if (code != 200) {
                    throw IOException("Unexpected QR HTTP status $code")
                }
                if (connection.contentLengthLong > PagesQrAssets.MAX_IMAGE_BYTES) {
                    throw IOException("QR image exceeds max size")
                }
                val bytes = connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        checkActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        if (output.size() + count > PagesQrAssets.MAX_IMAGE_BYTES) {
                            throw IOException("QR image stream exceeds max size")
                        }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                checkActive()
                if (!PagesQrAssets.isSupportedImageBytes(bytes)) {
                    throw IOException("QR response is not a supported image")
                }
                val meta = PagesQrCacheMeta(
                    etag = connection.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() },
                    lastModified = connection.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() },
                )
                store.writeCache(asset, bytes, meta)
                return PagesQrFetchResult(
                    status = PagesQrFetchStatus.UPDATED,
                    bytes = bytes,
                    sourceUrl = url,
                )
            } finally {
                activeConnection = null
                runCatching { connection.disconnect() }
            }
        }
    }
}
