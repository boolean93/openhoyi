package io.openhoyi.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Isolated import sub-extension for xBloom shared recipe links.
 *
 * Keeps all third-party link parsing, network lookup, and parameter adaptation decoupled
 * from [CurveShareCodec] and the core curve store. Any upstream xBloom endpoint change
 * degrades cleanly inside this extension without affecting OpenHOYI native imports.
 */
internal enum class XBloomRegion(
    val recipeDetailEndpoint: String,
    val shareReferer: String,
) {
    GLOBAL(
        recipeDetailEndpoint = "https://client-api.xbloom.com/RecipeDetail.html",
        shareReferer = "https://share-h5.xbloom.com/",
    ),
    CHINA(
        recipeDetailEndpoint = "https://clientcn-api.xbloomcoffee.cn/RecipeDetail.html",
        shareReferer = "https://share-h5.xbloomcoffee.cn/",
    ),
}

internal sealed interface XBloomLinkTarget {
    data class ShareId(val id: String, val region: XBloomRegion = XBloomRegion.GLOBAL) : XBloomLinkTarget
    data class CollectiveRecipeId(val communityRecipeId: Long) : XBloomLinkTarget
}

internal sealed class XBloomImportError(message: String) : IllegalArgumentException(message) {
    class InvalidLink : XBloomImportError("Invalid xBloom share link")
    class NetworkFailure(val detail: String?) : XBloomImportError(detail ?: "Network error")
    class UpstreamRefused(val serverMessage: String?) : XBloomImportError(serverMessage ?: "Upstream refused")
    class MalformedPayload(val detail: String) : XBloomImportError(detail)
    class TeaRecipeUnsupported : XBloomImportError("xBloom tea recipes are not supported")
    class PourCountOutOfRange(val count: Int) : XBloomImportError("Unsupported pour count: $count")
    class TemperatureTooLow(val minTempC: Int) : XBloomImportError("Temperature below 80C: $minTempC")
    class TemperatureTooHigh(val maxTempC: Int) : XBloomImportError("Temperature above 105C: $maxTempC")
    class TemperatureSpanTooWide(val minTempC: Int, val maxTempC: Int) :
        XBloomImportError("Temperature span exceeds 5C: $minTempC..$maxTempC")
    class InvalidStageParameter(val detail: String) : XBloomImportError(detail)
}

internal data class XBloomImportedRecipe(
    val share: DecodedCurveShare,
    val recipeName: String,
    val doseTenthsGram: Int?,
    val grinderSize: Int?,
    val grinderRpm: Int?,
    val cupTypeName: String?,
    val bypassVolumeMl: Int?,
    val bypassTempC: Int?,
    val clampedPauseCount: Int,
    val hasPatternOrAgitation: Boolean,
    val persistedNote: String,
) {
    fun formatImportNotice(context: Context): String = buildList {
        add(context.getString(R.string.xbloom_import_notice_header))
        if (bypassVolumeMl != null && bypassTempC != null) {
            add(context.getString(R.string.xbloom_import_notice_bypass, bypassVolumeMl, bypassTempC))
        }
        if (clampedPauseCount > 0) {
            add(context.getString(R.string.xbloom_import_notice_pause_clamped, CurveSequenceDocument.MIN_SETTLE_SECONDS))
        }
        if (hasPatternOrAgitation) {
            add(context.getString(R.string.xbloom_import_notice_fixed_showerhead))
        }
    }.joinToString("\n• ")
}

internal object XBloomLinkParser {
    private const val MAX_INPUT_CHARS = CurveSequenceDocument.MAX_BYTES
    private const val MAX_SHARE_ID_LENGTH = 256
    private val URL_CANDIDATE_REGEX = Regex("""https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)
    private val COLLECTIVE_PATH_REGEX = Regex("""^(?:/[a-z]{2}(?:-[a-z]{2})?)?/recipes?/(\d+)/?$""", RegexOption.IGNORE_CASE)
    private val XBLOOM_HOST_REGEX = Regex("""(^|\.)xbloom(coffee)?\.(com|cn)$""", RegexOption.IGNORE_CASE)
    private val TRAILING_URL_PUNCTUATION = charArrayOf('.', ',', ';', '!', '?', ')', ']', '}', '>', '\'', '"')

    fun parse(raw: String): XBloomLinkTarget? {
        val text = CurveShareCodec.stripInvisibleFormatChars(raw).trim()
        if (text.isEmpty() || text.length > MAX_INPUT_CHARS) return null
        parseSingleUrl(text)?.let { return it }
        for (match in URL_CANDIDATE_REGEX.findAll(text)) {
            val cleaned = match.value.trimEnd(*TRAILING_URL_PUNCTUATION)
            parseSingleUrl(cleaned)?.let { return it }
        }
        return null
    }

    private fun parseSingleUrl(candidate: String): XBloomLinkTarget? {
        val cleaned = candidate.trim().trimEnd(*TRAILING_URL_PUNCTUATION)
        val uri = runCatching { URI(cleaned) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (!XBLOOM_HOST_REGEX.containsMatchIn(host)) return null

        val querySources = buildList {
            uri.rawQuery?.takeIf { it.isNotBlank() }?.let(::add)
            uri.rawFragment?.substringAfter('?', "")?.takeIf { it.isNotBlank() }?.let(::add)
        }
        for (rawQuery in querySources) {
            val idParam = rawQuery.split('&')
                .mapNotNull { part ->
                    val eq = part.indexOf('=')
                    if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
                }
                .firstOrNull { (k, _) -> k.equals("id", ignoreCase = true) }
                ?.second
                ?.trimEnd(*TRAILING_URL_PUNCTUATION)
                ?.let { encoded ->
                    // Preserve literal '+' inside Base64 RSA IDs (URLDecoder treats '+' as space).
                    runCatching { URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8") }.getOrNull()
                }
                ?.trim()
            if (!idParam.isNullOrEmpty() && idParam.length <= MAX_SHARE_ID_LENGTH) {
                val region = if (host.endsWith(".cn")) XBloomRegion.CHINA else XBloomRegion.GLOBAL
                return XBloomLinkTarget.ShareId(idParam, region)
            }
        }

        val path = uri.path.orEmpty()
        if (host == "collective.xbloom.com" || host == "www.collective.xbloom.com" || host == "collective.xbloomcoffee.cn") {
            val idStr = COLLECTIVE_PATH_REGEX.matchEntire(path)?.groupValues?.getOrNull(1)
            val numericId = idStr?.toLongOrNull()
            if (numericId != null && numericId > 0L) {
                return XBloomLinkTarget.CollectiveRecipeId(numericId)
            }
        }
        return null
    }
}

internal object XBloomCurveImporter {
    const val MIN_ALLOWED_TEMPERATURE_C = 80
    const val MAX_ALLOWED_TEMPERATURE_C = 105
    const val MAX_TEMPERATURE_SPAN_C = 5
    private const val MIN_POUR_VOLUME_ML = 2
    private const val MAX_POUR_VOLUME_ML = 800
    private const val MIN_FLOW_TENTHS = 10
    private const val MAX_FLOW_TENTHS = 100
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_RESPONSE_BYTES = 1024 * 1024

    private const val COLLECTIVE_DETAIL_ENDPOINT = "https://collective-api.xbloom.com/communityRecipe/recipe/detail"
    private const val PUBLIC_INTERFACE_VERSION = 19700101
    private const val PUBLIC_SKEY = "testskey"

    internal fun interface HttpPoster {
        fun postJson(url: String, headers: Map<String, String>, body: String): String
    }

    private val defaultPoster = HttpPoster { url, headers, body ->
        val conn = (URL(url).openConnection() as? HttpURLConnection)
            ?: throw XBloomImportError.NetworkFailure("Unsupported URL transport")
        try {
            conn.requestMethod = "POST"
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doInput = true
            conn.doOutput = true
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val payload = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }

            val code = conn.responseCode
            if (code !in 200..299) {
                throw XBloomImportError.NetworkFailure("HTTP $code")
            }
            val lengthHeader = conn.contentLengthLong
            if (lengthHeader > MAX_RESPONSE_BYTES) {
                throw XBloomImportError.MalformedPayload("Response too large")
            }
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            conn.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (out.size() + read > MAX_RESPONSE_BYTES) {
                        throw XBloomImportError.MalformedPayload("Response exceeded limit")
                    }
                    out.write(buffer, 0, read)
                }
            }
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (e: XBloomImportError) {
            throw e
        } catch (e: IOException) {
            throw XBloomImportError.NetworkFailure(e.message)
        } catch (e: Exception) {
            throw XBloomImportError.MalformedPayload(e.message ?: "Malformed response")
        } finally {
            conn.disconnect()
        }
    }

    fun importFromLink(rawInput: String, poster: HttpPoster = defaultPoster): XBloomImportedRecipe {
        val target = XBloomLinkParser.parse(rawInput) ?: throw XBloomImportError.InvalidLink()
        val shareTarget = when (target) {
            is XBloomLinkTarget.ShareId -> target
            is XBloomLinkTarget.CollectiveRecipeId -> resolveCollectiveShareTarget(target.communityRecipeId, poster)
        }
        val rawDetail = fetchRecipeDetailJson(shareTarget, poster)
        return mapRecipeDetailJson(rawDetail)
    }

    private fun resolveCollectiveShareTarget(communityRecipeId: Long, poster: HttpPoster): XBloomLinkTarget.ShareId {
        val body = JSONObject()
            .put("id", communityRecipeId)
            .put("type", 1)
            .toString()
        val raw = poster.postJson(
            url = COLLECTIVE_DETAIL_ENDPOINT,
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
            body = body,
        )
        val root = parseJsonObject(raw)
        val code = root.optInt("code", -1)
        if (code != 200) {
            throw XBloomImportError.UpstreamRefused(root.optString("msg").takeIf { it.isNotBlank() })
        }
        val data = root.optJSONObject("data")
            ?: throw XBloomImportError.MalformedPayload("Missing collective recipe data")
        val link = data.optString("shareRecipeLink").trim()
        return XBloomLinkParser.parse(link) as? XBloomLinkTarget.ShareId
            ?: throw XBloomImportError.MalformedPayload("Collective recipe missing share link")
    }

    private fun fetchRecipeDetailJson(target: XBloomLinkTarget.ShareId, poster: HttpPoster): String {
        val body = JSONObject()
            .put("tableIdOfRSA", target.id)
            .put("interfaceVersion", PUBLIC_INTERFACE_VERSION)
            .put("skey", PUBLIC_SKEY)
            .toString()
        return poster.postJson(
            url = target.region.recipeDetailEndpoint,
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json, text/plain, */*",
                "Referer" to target.region.shareReferer,
            ),
            body = body,
        )
    }

    internal fun mapRecipeDetailJson(rawJson: String): XBloomImportedRecipe {
        val root = parseJsonObject(rawJson)
        val result = root.optString("result")
        if (result != "success") {
            throw XBloomImportError.UpstreamRefused(root.optString("info").takeIf { it.isNotBlank() })
        }
        val vo = root.optJSONObject("recipeVo")
            ?: throw XBloomImportError.MalformedPayload("Missing recipeVo")

        val cupType = vo.optInt("cupType", 1)
        if (cupType == 4) {
            throw XBloomImportError.TeaRecipeUnsupported()
        }

        val pourArray = vo.optJSONArray("pourList")
            ?: throw XBloomImportError.MalformedPayload("Missing pourList")
        val declaredCount = if (vo.has("pourCount") && !vo.isNull("pourCount")) {
            vo.optInt("pourCount", pourArray.length())
        } else pourArray.length()
        val count = declaredCount.coerceAtMost(pourArray.length())
        if (count !in 1..CurveSequenceDocument.MAX_GROUP_STEPS) {
            throw XBloomImportError.PourCountOutOfRange(count)
        }

        data class ParsedPour(
            val label: String,
            val volumeMl: Int,
            val temperatureC: Int,
            val flowTenths: Int,
            val rawPauseSeconds: Int,
            val pattern: Int,
            val vibrationBefore: Boolean,
            val vibrationAfter: Boolean,
        )

        val pours = (0 until count).map { idx ->
            val obj = pourArray.optJSONObject(idx)
                ?: throw XBloomImportError.MalformedPayload("Invalid pour entry at $idx")
            val rawTemp = requireFiniteDouble(obj, "temperature")
            val tempC = rawTemp.roundToInt()
            val rawVol = requireFiniteDouble(obj, "volume")
            val volMl = rawVol.roundToInt()
            if (volMl !in MIN_POUR_VOLUME_ML..MAX_POUR_VOLUME_ML) {
                throw XBloomImportError.InvalidStageParameter("Pour #${idx + 1} volume out of range: $volMl mL")
            }
            val rawFlow = requireFiniteDouble(obj, "flowRate")
            val flowTenths = (rawFlow * 10.0).roundToInt()
            if (flowTenths !in MIN_FLOW_TENTHS..MAX_FLOW_TENTHS) {
                throw XBloomImportError.InvalidStageParameter("Pour #${idx + 1} flow out of range: $rawFlow mL/s")
            }
            val pauseSec = if (obj.has("pausing") && !obj.isNull("pausing")) {
                requireFiniteDouble(obj, "pausing").roundToInt().coerceAtLeast(0)
            } else 0
            val defaultLabel = if (idx == 0) "Bloom" else "Pour $idx"
            val label = obj.optString("theName").trim().ifEmpty { defaultLabel }.take(40)
            ParsedPour(
                label = label,
                volumeMl = volMl,
                temperatureC = tempC,
                flowTenths = flowTenths,
                rawPauseSeconds = pauseSec,
                pattern = obj.optInt("pattern", 2),
                vibrationBefore = obj.optInt("isEnableVibrationBefore", 2) == 1,
                vibrationAfter = obj.optInt("isEnableVibrationAfter", 2) == 1,
            )
        }

        // Enforce strict user temperature rules: >= 80°C for every pour and total span <= 5°C.
        val minTempC = pours.minOf { it.temperatureC }
        val maxTempC = pours.maxOf { it.temperatureC }
        if (minTempC < MIN_ALLOWED_TEMPERATURE_C) {
            throw XBloomImportError.TemperatureTooLow(minTempC)
        }
        if (maxTempC > MAX_ALLOWED_TEMPERATURE_C) {
            throw XBloomImportError.TemperatureTooHigh(maxTempC)
        }
        if (maxTempC - minTempC > MAX_TEMPERATURE_SPAN_C) {
            throw XBloomImportError.TemperatureSpanTooWide(minTempC, maxTempC)
        }

        val podsVo = vo.optJSONObject("podsVo")
        val rawName = vo.optString("theName").trim()
        val podName = podsVo?.optString("theName")?.trim().orEmpty()
        val baseName = when {
            rawName.isNotEmpty() -> rawName
            podName.isNotEmpty() -> podName
            else -> "xBloom Recipe"
        }
        val recipeName = (if (baseName.contains("xbloom", ignoreCase = true)) baseName else "xBloom · $baseName").take(100)

        val doseRaw = if (vo.has("dose") && !vo.isNull("dose")) vo.optDouble("dose", Double.NaN) else Double.NaN
        val doseTenths = if (doseRaw.isFinite() && doseRaw in 5.0..50.0) (doseRaw * 10.0).roundToInt() else null

        val grinderEnabled = vo.optInt("isSetGrinderSize", 2) == 1
        val grinderRaw = if (vo.has("grinderSize") && !vo.isNull("grinderSize")) vo.optDouble("grinderSize", Double.NaN) else Double.NaN
        val grinderSize = if (grinderEnabled && grinderRaw.isFinite() && grinderRaw in 1.0..80.0) grinderRaw.roundToInt() else null
        val rpmRaw = vo.optInt("rpm", 0)
        val grinderRpm = if (grinderSize != null && rpmRaw in 60..120) rpmRaw else null

        val cupTypeName = vo.optString("cupTypeName").trim().ifEmpty {
            when (cupType) {
                1 -> "XPOD"
                2 -> "OMNI"
                3 -> "OTHER"
                else -> null
            }
        }

        val bypassEnabled = vo.optInt("isEnableBypassWater", 2) == 1
        val bypassVolRaw = vo.optDouble("bypassVolume", Double.NaN)
        val bypassTempRaw = vo.optDouble("bypassTemp", Double.NaN)
        val bypassVolumeMl = if (bypassEnabled && bypassVolRaw.isFinite() && bypassVolRaw >= 1.0) bypassVolRaw.roundToInt() else null
        val bypassTempC = if (bypassVolumeMl != null && bypassTempRaw.isFinite()) bypassTempRaw.roundToInt() else null

        var clampedPauseCount = 0
        pours.forEachIndexed { idx, p ->
            if (idx < pours.lastIndex && p.rawPauseSeconds < CurveSequenceDocument.MIN_SETTLE_SECONDS) {
                clampedPauseCount++
            }
        }
        val hasPatternOrAgitation = pours.any { it.pattern in 1..3 || it.vibrationBefore || it.vibrationAfter }

        val totalWaterMl = pours.sumOf { it.volumeMl }
        val persistedNote = buildPersistedNote(
            doseTenths = doseTenths,
            totalWaterMl = totalWaterMl,
            grinderSize = grinderSize,
            grinderRpm = grinderRpm,
            cupTypeName = cupTypeName,
            bypassVolumeMl = bypassVolumeMl,
            bypassTempC = bypassTempC,
            clampedPauseCount = clampedPauseCount,
        )

        val tableIdSeed = vo.optLong("tableId", 0L).takeIf { it > 0L }?.toString()
            ?: "$recipeName:${pours.joinToString("|") { "${it.volumeMl}@${it.temperatureC}@${it.flowTenths}" }}"

        val share: DecodedCurveShare = if (pours.size == 1) {
            val p = pours[0]
            val single = buildPourCurve(
                seedKey = "xbloom-single-$tableIdSeed",
                name = recipeName,
                temperatureC = p.temperatureC,
                flowTenths = p.flowTenths,
                volumeMl = p.volumeMl,
            )
            DecodedCurveShare.SingleCurve(single)
        } else {
            val steps = pours.mapIndexed { idx, p ->
                val stepCurve = buildPourCurve(
                    seedKey = "xbloom-$tableIdSeed-step-$idx",
                    name = "$recipeName #${idx + 1}".take(100),
                    temperatureC = p.temperatureC,
                    flowTenths = p.flowTenths,
                    volumeMl = p.volumeMl,
                )
                val rest = p.rawPauseSeconds.coerceIn(CurveSequenceDocument.MIN_SETTLE_SECONDS, 180)
                CurveSequenceDocument.GroupStep(
                    sourceCurveId = null,
                    stepName = String.format(Locale.ROOT, "%s (%d mL)", p.label, p.volumeMl).take(100),
                    curve = stepCurve,
                    repeatCount = 1,
                    restAfterSeconds = rest,
                )
            }
            val seqId = "seq-${UUID.nameUUIDFromBytes("xbloom-import:$tableIdSeed".toByteArray(Charsets.UTF_8))}"
            val seqDoc = CurveSequenceDocument(
                id = seqId,
                name = recipeName,
                targetHundredthsGram = 0,
                mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
                customGroup = CurveSequenceDocument.CustomGroupConfig(steps = steps, groupRepeatCount = 1),
                doseTenthsGram = doseTenths,
                brewNote = persistedNote,
            ).also { it.validate() }
            DecodedCurveShare.Sequence(seqDoc)
        }

        return XBloomImportedRecipe(
            share = share,
            recipeName = recipeName,
            doseTenthsGram = doseTenths,
            grinderSize = grinderSize,
            grinderRpm = grinderRpm,
            cupTypeName = cupTypeName,
            bypassVolumeMl = bypassVolumeMl,
            bypassTempC = bypassTempC,
            clampedPauseCount = clampedPauseCount,
            hasPatternOrAgitation = hasPatternOrAgitation,
            persistedNote = persistedNote,
        )
    }

    fun formatErrorMessage(context: Context, error: XBloomImportError): String = when (error) {
        is XBloomImportError.InvalidLink -> context.getString(R.string.xbloom_import_err_invalid_link)
        is XBloomImportError.NetworkFailure -> context.getString(R.string.xbloom_import_err_network)
        is XBloomImportError.UpstreamRefused -> context.getString(R.string.xbloom_import_err_not_found)
        is XBloomImportError.MalformedPayload -> context.getString(R.string.xbloom_import_err_malformed)
        is XBloomImportError.TeaRecipeUnsupported -> context.getString(R.string.xbloom_import_err_tea_unsupported)
        is XBloomImportError.PourCountOutOfRange -> context.getString(
            R.string.xbloom_import_err_pour_count,
            error.count,
            CurveSequenceDocument.MAX_GROUP_STEPS,
        )
        is XBloomImportError.TemperatureTooLow -> context.getString(
            R.string.xbloom_import_err_temp_too_low,
            error.minTempC,
            MIN_ALLOWED_TEMPERATURE_C,
        )
        is XBloomImportError.TemperatureTooHigh -> context.getString(
            R.string.xbloom_import_err_temp_too_high,
            error.maxTempC,
            MAX_ALLOWED_TEMPERATURE_C,
        )
        is XBloomImportError.TemperatureSpanTooWide -> context.getString(
            R.string.xbloom_import_err_temp_span,
            error.minTempC,
            error.maxTempC,
            error.maxTempC - error.minTempC,
            MAX_TEMPERATURE_SPAN_C,
        )
        is XBloomImportError.InvalidStageParameter -> context.getString(R.string.xbloom_import_err_invalid_stage)
    }

    private fun buildPourCurve(
        seedKey: String,
        name: String,
        temperatureC: Int,
        flowTenths: Int,
        volumeMl: Int,
    ): CustomCurveDocument {
        val firstHalfMl = max(1, volumeMl / 2)
        val secondHalfMl = max(1, volumeMl - firstHalfMl)
        return CustomCurveDocument(
            id = "draft-${UUID.nameUUIDFromBytes(seedKey.toByteArray(Charsets.UTF_8))}",
            name = name,
            temperatureC = temperatureC,
            targetHundredthsGram = 0,
            controlMode = CustomCurveDocument.ControlMode.FLOW,
            stages = listOf(
                CustomCurveDocument.Stage(flowTenths, firstHalfMl * 10),
                CustomCurveDocument.Stage(flowTenths, secondHalfMl * 10),
            ),
            totalWaterLimitMl = volumeMl,
            configuration = CustomCurveDocument.Configuration(
                pressureLogic = false,
                variableFlowLogic = true,
                firstSegmentFlowMode = true,
                preinfusionSeconds = 0,
                firstDurationSeconds = 0,
                compensationHundredthsGram = 0,
                inactiveStages = listOf(CustomCurveDocument.Stage(0, 0), CustomCurveDocument.Stage(0, 0)),
            ),
        ).also { it.validate() }
    }

    private fun buildPersistedNote(
        doseTenths: Int?,
        totalWaterMl: Int,
        grinderSize: Int?,
        grinderRpm: Int?,
        cupTypeName: String?,
        bypassVolumeMl: Int?,
        bypassTempC: Int?,
        clampedPauseCount: Int,
    ): String {
        val parts = mutableListOf<String>()
        val sourceTag = if (cupTypeName != null) "xBloom ($cupTypeName)" else "xBloom"
        parts += sourceTag
        if (doseTenths != null) {
            val ratio = String.format(Locale.ROOT, "1:%.1f", totalWaterMl * 10.0 / doseTenths)
            parts += String.format(Locale.ROOT, "%.1fg (%s)", doseTenths / 10.0, ratio)
        }
        if (grinderSize != null) {
            val rpmPart = grinderRpm?.let { " / ${it} RPM" }.orEmpty()
            parts += "Grind #$grinderSize$rpmPart"
        }
        if (bypassVolumeMl != null && bypassTempC != null) {
            parts += "Bypass +${bypassVolumeMl}mL@${bypassTempC}°C"
        }
        if (clampedPauseCount > 0) {
            parts += "Min pause ${CurveSequenceDocument.MIN_SETTLE_SECONDS}s"
        }
        return parts.joinToString(" · ").take(CurveSequenceDocument.MAX_BREW_NOTE_CHARS)
    }

    private fun parseJsonObject(raw: String): JSONObject = try {
        JSONObject(raw)
    } catch (e: Exception) {
        throw XBloomImportError.MalformedPayload(e.message ?: "Invalid JSON")
    }

    private fun requireFiniteDouble(obj: JSONObject, key: String): Double {
        if (!obj.has(key) || obj.isNull(key)) {
            throw XBloomImportError.MalformedPayload("Missing $key")
        }
        val raw = obj.opt(key)
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: Double.NaN
            else -> Double.NaN
        }
        if (!value.isFinite()) {
            throw XBloomImportError.MalformedPayload("Invalid numeric field $key")
        }
        return value
    }
}
