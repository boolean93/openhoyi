package io.openhoyi.mobile

import ai.koog.http.client.KoogHttpClient
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.ConnectException
import javax.net.ssl.SSLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.reflect.KClass

internal data class AiTransportEndpoint(
    val chatEndpoint: String = AiSafeTransport.ENDPOINT,
    val searchEndpoint: String? = AiSafeTransport.SEARCH_ENDPOINT,
    val protocol: AiWireProtocol = AiWireProtocol.DEEPSEEK_NATIVE,
    val allowOptionalKey: Boolean = false,
    val allowInsecureLanHttp: Boolean = false,
    val sendStreamOptions: Boolean = false,
    val extraHeaders: Map<String, String> = emptyMap(),
    val dnsResolver: ((String) -> Array<InetAddress>)? = null,
) {
    companion object {
        val DEEPSEEK = AiTransportEndpoint()

        fun fromProvider(provider: AiProviderConfig, dnsResolver: ((String) -> Array<InetAddress>)? = null): AiTransportEndpoint =
            AiTransportEndpoint(
                chatEndpoint = provider.chatCompletionsUrl(),
                searchEndpoint = if (provider.supportsWebSearch) AiSafeTransport.SEARCH_ENDPOINT else null,
                protocol = provider.protocol,
                allowOptionalKey = provider.authMode == AiAuthMode.OPTIONAL_BEARER,
                allowInsecureLanHttp = provider.allowInsecureLanHttp,
                sendStreamOptions = provider.sendStreamOptions,
                extraHeaders = provider.extraHeaders,
                dnsResolver = dnsResolver,
            )
    }
}

internal sealed class AiConnectionTestResult {
    data class Success(val latencyMillis: Long) : AiConnectionTestResult()
    data class Failure(
        val problem: AiProblem,
        val httpStatus: Int? = null,
        val endpointReason: AiEndpointRejectReason? = null,
    ) : AiConnectionTestResult()
}

internal class AiRequestBudget {
    private val requests = AtomicInteger()
    private val searches = AtomicInteger()
    private val tools = AtomicInteger()
    private val toolBytes = AtomicInteger()
    // Koog may turn a thrown tool exception into a tool-result message. Latch hard
    // exhaustion so the subsequent model request cannot spend again after that error.
    private val terminal = AtomicReference<AiFailure?>()
    private fun checkTerminal() { terminal.get()?.let { throw it } }
    private val diagnostics = AiDiagnostics()
    // Per visible reply, not a global quota. Search and local-tool caps remain independent.
    fun request() { checkTerminal(); if (requests.incrementAndGet() > MAX_MODEL_REQUESTS) exhausted(AiFailureKind.MODEL_REQUEST_BUDGET) }
    fun search() { checkTerminal(); if (searches.incrementAndGet() > AiChatPolicy.SEARCH_CALLS) exhausted(AiFailureKind.SEARCH_BUDGET) }
    fun tool() { checkTerminal(); if (tools.incrementAndGet() > AiChatPolicy.TOOL_CALLS) exhausted(AiFailureKind.TOOL_CALL_BUDGET) }
    fun toolResult(value: String): String {
        checkTerminal()
        // Tools already paginate/validate structured data. Do not impose a second tiny
        // character quota that aborts normal multi-page research. Bound retained tool bytes
        // using the transport ceiling; this is not the full wire size. The complete
        // protocol/transport still checks actual context and serialized request bytes.
        val max = AiContextPolicy.REQUEST_BYTES
        if (value.length > max) resultTooLarge()
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > max || toolBytes.addAndGet(bytes) > max) resultTooLarge()
        return value // Never truncate JSON, recipe fields or source evidence.
    }
    private fun resultTooLarge(): Nothing {
        diagnostics.stage = AiStage.BUDGET
        val failure = AiFailure(AiProblem.REQUEST_LIMIT, diagnostics.failure(AiFailureKind.REQUEST_SIZE_LIMIT, status = null))
        terminal.compareAndSet(null, failure)
        throw requireNotNull(terminal.get())
    }
    private fun exhausted(kind: AiFailureKind): Nothing {
        diagnostics.stage = AiStage.BUDGET
        val failure = AiFailure(AiProblem.TOOL_LIMIT, diagnostics.failure(kind, status = null))
        // Search exhaustion is deliberately recoverable; it returns a bounded tool
        // status and allows the model to answer using already gathered evidence.
        if (kind != AiFailureKind.SEARCH_BUDGET) {
            terminal.compareAndSet(null, failure)
            throw requireNotNull(terminal.get())
        }
        throw failure
    }
    companion object { const val MAX_MODEL_REQUESTS = AiChatPolicy.MODEL_REQUESTS }
}

/** Dedicated POST-only adapter. The SDK never receives the key, an arbitrary URL or a raw HTTP error. */
internal class AiSafeTransport(
    private val key: () -> String,
    private val keyStillCurrent: () -> Boolean,
    private val budget: AiRequestBudget,
    private val connection: ((URL) -> HttpURLConnection)? = null,
    private val maxResponseBytes: Int = AiContextPolicy.RESPONSE_BYTES,
    private val diagnostics: AiDiagnostics = AiDiagnostics(),
    private val errorReadTimeoutMillis: Long = 2000,
    private val usage: AiUsageRecorder = AiUsageRecorder(emptyList()),
    private val retryState: AiRetryState? = null,
    private val onRetry: (AiRetryProgress?) -> Unit = {},
    private val onProgress: (AiStreamDelta) -> Unit = {},
    private val sendPermit: () -> Boolean = { true },
    private val beforeChatWrite: () -> Unit = {},
    private val readTimeoutMillis: Int = 30_000,
    private val endpointConfig: AiTransportEndpoint = AiTransportEndpoint.DEEPSEEK,
) : KoogHttpClient {
    init { require(errorReadTimeoutMillis in 1..2000); require(readTimeoutMillis in 1..120_000) }
    override val clientName = if (endpointConfig.protocol == AiWireProtocol.DEEPSEEK_NATIVE) "OpenHOYI-DeepSeek" else "OpenHOYI-OpenAICompat"
    private val closed = AtomicBoolean()
    private val closeSignal = CompletableDeferred<Unit>()
    private val active = AtomicReference<HttpURLConnection?>()

    override suspend fun <T : Any, R : Any> post(path: String, requestBody: T, requestBodyType: KClass<T>,
        responseType: KClass<R>, parameters: Map<String, String>, headers: Map<String, String>): R {
        diagnostics.httpStatus = null
        diagnostics.stage = AiStage.TRANSPORT
        if (path != "chat/completions" || requestBody !is String || requestBodyType != String::class ||
            responseType != String::class || parameters.isNotEmpty() || headers.isNotEmpty()) throw AiFailure(AiProblem.NETWORK, diagnostics.failure(AiFailureKind.TRANSPORT_CONTRACT))
        return send(requestBody, false) as R
    }

    suspend fun search(query: String): String {
        if (endpointConfig.protocol != AiWireProtocol.DEEPSEEK_NATIVE || endpointConfig.searchEndpoint == null) {
            throw AiFailure(AiProblem.TOOL_LIMIT)
        }
        val body = AiWebSearch.request(query) ?: throw AiFailure(AiProblem.TOOL_LIMIT)
        return send(body, true)
    }

    private fun requestedModel(raw: String): String = try {
        val model = Json.parseToJsonElement(raw).jsonObject["model"]?.jsonPrimitive?.content
        AiUsagePolicy.model(model) ?: "unknown"
    } catch (_: Exception) { "unknown" }

    private fun openCheckedConnection(endpoint: String, allowLanHttp: Boolean): HttpURLConnection {
        val customFactory = connection
        if (customFactory != null) {
            val validated = AiEndpointPolicy.validateUrl(endpoint, allowLanHttp)
            endpointConfig.dnsResolver?.let { resolver ->
                AiEndpointPolicy.validateAndResolve(endpoint, allowLanHttp, resolver)
            }
            val socket = customFactory(validated.url)
            if (socket.url.toString() != endpoint) throw AiFailure(AiProblem.NETWORK)
            return socket
        }
        val resolver = endpointConfig.dnsResolver ?: sandboxDnsResolver ?: { host -> InetAddress.getAllByName(host) }
        val resolved = AiEndpointPolicy.validateAndResolve(endpoint, allowLanHttp, resolver)
        return AiEndpointPolicy.openPinnedConnection(resolved, connectTimeoutMs = 15_000, allowInsecureLanHttp = allowLanHttp)
    }

    private suspend fun send(requestBody: String, search: Boolean): String {
        diagnostics.httpStatus = null
        diagnostics.stage = AiStage.TRANSPORT
        val endpoint = if (search) requireNotNull(endpointConfig.searchEndpoint) else endpointConfig.chatEndpoint
        val allowLan = if (search) false else endpointConfig.allowInsecureLanHttp
        val protocol = endpointConfig.protocol
        var bytes = requestBody.toByteArray(Charsets.UTF_8)
        if (bytes.size > AiContextPolicy.REQUEST_BYTES) { bytes.fill(0); throw AiFailure(AiProblem.REQUEST_LIMIT) }
        val corrected = if (search) requestBody else AiRequestContract.forProtocol(
            AiSseCompletion.request(requestBody), protocol, endpointConfig.sendStreamOptions
        )
        if (corrected != requestBody) { bytes.fill(0); bytes = corrected.toByteArray(Charsets.UTF_8) }
        if (bytes.size > AiContextPolicy.REQUEST_BYTES) { bytes.fill(0); throw AiFailure(AiProblem.REQUEST_LIMIT) }
        try { if (search) budget.search() else budget.request() } catch (failure: AiFailure) { bytes.fill(0); throw failure }
        var usageId: String? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                checkAvailable { true }
                diagnostics.httpStatus = null
                diagnostics.stage = AiStage.TRANSPORT
                try {
                    return withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<String> { pending ->
                var owner: HttpURLConnection? = null
                val cancelled = AtomicBoolean()
                val writeBoundary = AtomicBoolean()
                var localStage = AiStage.TRANSPORT
                fun stage(next: AiStage) { localStage = next; diagnostics.stage = next }
                val answer: Result<String> = try {
                    checkAvailable { pending.isActive && !cancelled.get() }
                    AiEndpointPolicy.validateHeaders(endpointConfig.extraHeaders)
                    val socket = openCheckedConnection(endpoint, allowLan).also { owner = it }
                    if (!active.compareAndSet(null, socket)) throw AiFailure(AiProblem.NETWORK)
                    pending.invokeOnCancellation { cancelled.set(true); close() }
                    checkAvailable { pending.isActive && !cancelled.get() }
                    socket.instanceFollowRedirects = false
                    socket.useCaches = false
                    socket.requestMethod = "POST"
                    socket.connectTimeout = 15000
                    socket.readTimeout = readTimeoutMillis
                    socket.doOutput = true
                    socket.setFixedLengthStreamingMode(bytes.size)
                    socket.setRequestProperty("Content-Type", "application/json")
                    socket.setRequestProperty("Accept", if (search) "application/json" else "text/event-stream")
                    socket.setRequestProperty("Connection", "close")
                    if (!search) {
                        endpointConfig.extraHeaders.forEach { (k, v) -> socket.setRequestProperty(k, v) }
                    }
                    // A fresh short-lived value is obtained only at the final send boundary.
                    val credential = key()
                    val useAuthHeader = when {
                        credential.isEmpty() && endpointConfig.allowOptionalKey -> false
                        !AiKeyCodec.valid(credential) -> throw AiFailure(AiProblem.KEY)
                        else -> true
                    }
                    checkAvailable { pending.isActive && !cancelled.get() }
                    // Linearize optional background consent before adding credentials or
                    // contacting the provider. Do not hold any caller lock across socket I/O.
                    if (!sendPermit()) throw AiFailure(AiProblem.KEY)
                    checkAvailable { pending.isActive && !cancelled.get() }
                    if (useAuthHeader) socket.setRequestProperty("Authorization", "Bearer $credential")
                    stage(AiStage.CONNECT)
                    if (usageId == null) usageId = usage.begin(if (search) AiUsageKind.SEARCH else AiUsageKind.CHAT, if (search) "unknown" else requestedModel(corrected))
                    checkAvailable { pending.isActive && !cancelled.get() }
                    socket.connect()
                    checkAvailable { pending.isActive && !cancelled.get() }
                    stage(AiStage.WRITE)
                    if (!search) {
                        beforeChatWrite()
                        checkAvailable { pending.isActive && !cancelled.get() }
                    }
                    writeBoundary.set(true) // Before the getter: obtaining an output stream can already send headers.
                    notifyRetry(null)
                    socket.outputStream.use { output ->
                        checkAvailable { pending.isActive && !cancelled.get() }
                        output.write(bytes)
                    }
                    checkAvailable { pending.isActive && !cancelled.get() }
                    stage(AiStage.RESPONSE_HEADERS)
                    val status = socket.responseCode
                    diagnostics.httpStatus = status.takeIf { it in 100..599 }
                    if (status !in 200..299) {
                        usageId?.let { usage.finish(it, search = AiSearchOutcome.FAILED) }
                        // Only HTTP400 receives bounded, closed-vocabulary classification.
                        // Nothing from the body, responseMessage or Location reaches SDK/UI/logs.
                        val provider = if (status == 400) {
                            val expired = AtomicBoolean()
                            val watchdog = CoroutineScope(pending.context).launch(Dispatchers.IO) {
                                delay(errorReadTimeoutMillis)
                                expired.set(true)
                                runCatching { socket.disconnect() }
                            }
                            try {
                                val classified = readBadRequest(socket) { checkAvailable { pending.isActive && !cancelled.get() } }
                                if (expired.get()) AiProviderDiagnostic(AiProviderReason.UNAVAILABLE) else classified
                            } finally { watchdog.cancel() }
                        } else { runCatching { socket.errorStream?.close() }; null }
                        checkAvailable { pending.isActive && !cancelled.get() }
                        throw AiFailure(when (status) {
                            401, 403 -> AiProblem.AUTH
                            402, 429 -> AiProblem.RATE_LIMIT
                            404 -> AiProblem.MODEL_NOT_FOUND
                            else -> AiProblem.NETWORK
                        }, diagnostics.failure(AiFailureKind.HTTP, status, provider))
                    }
                    stage(AiStage.RESPONSE_BODY)
                    val rawResponse = socket.inputStream.use { input ->
                        if (!search) AiSseCompletion.read(input.buffered(4096), maxResponseBytes,
                            check = { checkAvailable { pending.isActive && !cancelled.get() } },
                            emit = { delta ->
                                checkAvailable { pending.isActive && !cancelled.get() }
                                try { onProgress(delta) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { }
                            }, diagnostics = diagnostics, onUsage = { reported -> usageId?.let { usage.finish(it, reported = reported) } },
                            protocol = protocol)
                        else {
                            val output = ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            while (true) {
                                checkAvailable { pending.isActive && !cancelled.get() }
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (output.size() + count > maxResponseBytes) throw AiFailure(AiProblem.RESPONSE_LIMIT)
                                output.write(buffer, 0, count)
                            }
                            output.toString(Charsets.UTF_8.name())
                        }
                    }
                    usageId?.let { usage.finish(it, reported = if (search) null else AiUsagePolicy.reported(rawResponse, strictTotal = protocol == AiWireProtocol.DEEPSEEK_NATIVE),
                        search = if (search) AiUsagePolicy.searchOutcome(rawResponse) else AiSearchOutcome.UNKNOWN) }
                    checkAvailable { pending.isActive && !cancelled.get() }
                    if (rawResponse.isEmpty()) throw AiFailure(AiProblem.EMPTY)
                    stage(AiStage.VALIDATE)
                    val response = rawResponse.also { if (!search) AiResponsePolicy.validate(it, diagnostics, protocol) }
                    stage(AiStage.SDK_RESPONSE)
                    Result.success(response)
                } catch (failure: AiFailure) { Result.failure(if (failure.diagnostic == null && diagnostics.stage == AiStage.VALIDATE)
                    AiFailure(failure.problem, diagnostics.failure(AiFailureKind.RESPONSE_POLICY)) else failure) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (rejected: AiEndpointRejectedException) {
                    val kind = when (rejected.reason) {
                        AiEndpointRejectReason.DNS_FAILED -> AiFailureKind.DNS
                        else -> AiFailureKind.TRANSPORT_CONTRACT
                    }
                    Result.failure(AiFailure(AiProblem.NETWORK, diagnostics.failure(kind)))
                }
                catch (failure: Exception) {
                    val kind = when (failure) {
                        is UnknownHostException -> AiFailureKind.DNS
                        is SSLException -> AiFailureKind.TLS
                        is SocketTimeoutException -> when (localStage) {
                            AiStage.CONNECT -> AiFailureKind.CONNECT_TIMEOUT
                            AiStage.RESPONSE_HEADERS, AiStage.RESPONSE_BODY -> AiFailureKind.READ_TIMEOUT
                            else -> AiFailureKind.IO_TIMEOUT
                        }
                        is ConnectException -> AiFailureKind.CONNECT
                        is java.io.IOException -> AiFailureKind.IO
                        else -> AiFailureKind.SDK
                    }
                    val retryKind = AiRetryPolicy.connectionFailure(failure, localStage, writeBoundary.get())
                    Result.failure(if (!keyStillCurrent()) AiFailure(AiProblem.KEY, diagnostics.failure(kind))
                        else if (retryKind != null) UnsentConnectionFailure(retryKind, diagnostics.failure(kind))
                        else AiFailure(AiProblem.NETWORK, diagnostics.failure(kind)))
                }
                finally {
                    owner?.let { socket -> active.compareAndSet(socket, null); runCatching { socket.disconnect() } }
                }
                if (pending.isActive) answer.fold(pending::resume, pending::resumeWithException)
            }
                    }
                } catch (failure: UnsentConnectionFailure) {
                    currentCoroutineContext().ensureActive()
                    checkAvailable { true }
                    val retries = retryState ?: throw failure
                    val progress = retries.reserve(failure.retryKind) ?: throw failure
                    notifyRetry(progress)
                    awaitRetry(retries, progress)
                    currentCoroutineContext().ensureActive()
                    checkAvailable { true }
                    notifyRetry(progress.copy(waitMillis = 0))
                }
            }
        } finally {
            try { usageId?.let { usage.finish(it) } }
            finally { bytes.fill(0); notifyRetry(null) }
        }
    }
    private suspend fun awaitRetry(retries: AiRetryState, progress: AiRetryProgress) = coroutineScope {
        val timer = async { retries.await(progress) }
        try {
            select<Unit> {
                timer.onAwait { }
                closeSignal.onAwait { checkAvailable { false } }
            }
        } finally { timer.cancel() }
    }
    private class UnsentConnectionFailure(val retryKind: AiFailureKind, diagnostic: AiDiagnostic) : AiFailure(AiProblem.NETWORK, diagnostic)
    private fun notifyRetry(progress: AiRetryProgress?) { try { onRetry(progress) } catch (_: Exception) { } }

    private fun readBadRequest(socket: HttpURLConnection, check: () -> Unit): AiProviderDiagnostic {
        val deadline = System.nanoTime() + errorReadTimeoutMillis * 1_000_000L
        return try {
            check()
            socket.readTimeout = errorReadTimeoutMillis.toInt()
            socket.errorStream?.use { input ->
                AiHttpErrorPolicy.read(input) {
                    check()
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) throw java.net.SocketTimeoutException()
                    socket.readTimeout = (remaining / 1_000_000).coerceIn(1, errorReadTimeoutMillis).toInt()
                }
            } ?: AiProviderDiagnostic(AiProviderReason.UNAVAILABLE)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: AiFailure) { throw failure }
        catch (_: Exception) { AiProviderDiagnostic(AiProviderReason.UNAVAILABLE) }
    }

    private fun checkAvailable(pending: () -> Boolean) {
        if (!keyStillCurrent()) throw AiFailure(AiProblem.KEY)
        if (!pending() || closed.get()) throw CancellationException()
    }
    override fun close() { closed.set(true); closeSignal.complete(Unit); active.getAndSet(null)?.let { runCatching { it.disconnect() } } }
    override suspend fun <R : Any> get(path: String, responseType: KClass<R>, parameters: Map<String, String>, headers: Map<String, String>): R =
        throw AiFailure(AiProblem.NETWORK)
    override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>, dataFilter: (String?) -> Boolean,
        decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?, parameters: Map<String, String>, headers: Map<String, String>): Flow<O> =
        flow { throw AiFailure(AiProblem.NETWORK) }
    override fun <T : Any> lines(path: String, requestBody: T, requestBodyType: KClass<T>, parameters: Map<String, String>, headers: Map<String, String>): Flow<String> =
        flow { throw AiFailure(AiProblem.NETWORK) }
    internal companion object {
        const val SEARCH_ENDPOINT = "https://api.deepseek.com/v1/tools/search"
        const val ENDPOINT = "https://api.deepseek.com/chat/completions"
        @Volatile internal var sandboxDnsResolver: ((String) -> Array<InetAddress>)? = null
            private set

        internal fun installSandboxDnsResolver(resolver: ((String) -> Array<InetAddress>)?) {
            check(BuildConfig.DEBUG || BuildConfig.MOCK_MODE) { "Sandbox DNS override is forbidden in Release" }
            sandboxDnsResolver = resolver
        }
    }
}

/** Lightweight max_tokens=1 connection test without relying on GET /models. Never leaks keys or raw provider bodies. */
internal object AiConnectionTester {
    private const val MAX_TEST_BODY_BYTES = 32 * 1024

    suspend fun test(
        endpoint: AiTransportEndpoint,
        modelId: String,
        credential: String,
        useMaxCompletionTokens: Boolean = false,
        connection: ((URL) -> HttpURLConnection)? = null,
    ): AiConnectionTestResult = test(
        endpoint = endpoint,
        modelId = modelId,
        credentialProvider = { credential },
        useMaxCompletionTokens = useMaxCompletionTokens,
        connection = connection,
    )

    suspend fun test(
        endpoint: AiTransportEndpoint,
        modelId: String,
        credentialProvider: () -> String,
        useMaxCompletionTokens: Boolean = false,
        connection: ((URL) -> HttpURLConnection)? = null,
    ): AiConnectionTestResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        var socket: HttpURLConnection? = null
        try {
            if (!AiProviderCatalog.validModelId(modelId)) {
                return@withContext AiConnectionTestResult.Failure(AiProblem.MODEL)
            }
            AiEndpointPolicy.validateHeaders(endpoint.extraHeaders)
            val credential = try { credentialProvider() } catch (_: Exception) {
                return@withContext AiConnectionTestResult.Failure(AiProblem.KEY)
            }
            val useAuth = when {
                credential.isEmpty() && endpoint.allowOptionalKey -> false
                !AiKeyCodec.valid(credential) -> return@withContext AiConnectionTestResult.Failure(AiProblem.KEY)
                else -> true
            }
            val body = buildJsonObject {
                put("model", modelId)
                if (useMaxCompletionTokens) put("max_completion_tokens", 1) else put("max_tokens", 1)
                put("stream", false)
                put("messages", buildJsonArray {
                    add(buildJsonObject { put("role", "user"); put("content", "ping") })
                })
            }.toString().toByteArray(Charsets.UTF_8)
            socket = if (connection != null) {
                val validated = AiEndpointPolicy.validateUrl(endpoint.chatEndpoint, endpoint.allowInsecureLanHttp)
                endpoint.dnsResolver?.let { AiEndpointPolicy.validateAndResolve(endpoint.chatEndpoint, endpoint.allowInsecureLanHttp, it) }
                connection(validated.url)
            } else {
                val resolver = endpoint.dnsResolver ?: AiSafeTransport.sandboxDnsResolver ?: { InetAddress.getAllByName(it) }
                val resolved = AiEndpointPolicy.validateAndResolve(endpoint.chatEndpoint, endpoint.allowInsecureLanHttp, resolver)
                AiEndpointPolicy.openPinnedConnection(resolved, 10_000, allowInsecureLanHttp = endpoint.allowInsecureLanHttp)
            }
            socket.instanceFollowRedirects = false
            socket.useCaches = false
            socket.requestMethod = "POST"
            socket.connectTimeout = 10_000
            socket.readTimeout = 15_000
            socket.doOutput = true
            socket.setFixedLengthStreamingMode(body.size)
            socket.setRequestProperty("Content-Type", "application/json")
            socket.setRequestProperty("Accept", "application/json")
            socket.setRequestProperty("Connection", "close")
            endpoint.extraHeaders.forEach { (k, v) -> socket.setRequestProperty(k, v) }
            if (useAuth) socket.setRequestProperty("Authorization", "Bearer $credential")
            socket.connect()
            socket.outputStream.use { it.write(body) }
            val status = socket.responseCode
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            if (status in 200..299) {
                val raw = try {
                    socket.inputStream?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(2048)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (out.size() + n > MAX_TEST_BODY_BYTES) return@withContext AiConnectionTestResult.Failure(AiProblem.PROTOCOL, httpStatus = status)
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }.orEmpty()
                } catch (_: Exception) {
                    return@withContext AiConnectionTestResult.Failure(AiProblem.PROTOCOL, httpStatus = status)
                }
                val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                    ?: return@withContext AiConnectionTestResult.Failure(AiProblem.PROTOCOL, httpStatus = status)
                if (parsed["error"] != null && parsed["error"] != JsonNull) {
                    return@withContext AiConnectionTestResult.Failure(AiProblem.PROTOCOL, httpStatus = status)
                }
                if (parsed["choices"] !is JsonArray) {
                    return@withContext AiConnectionTestResult.Failure(AiProblem.PROTOCOL, httpStatus = status)
                }
                AiConnectionTestResult.Success(elapsed)
            } else {
                runCatching { socket.errorStream?.close() }
                val problem = when (status) {
                    401, 403 -> AiProblem.AUTH
                    402, 429 -> AiProblem.RATE_LIMIT
                    404 -> AiProblem.MODEL_NOT_FOUND
                    else -> AiProblem.NETWORK
                }
                AiConnectionTestResult.Failure(problem, httpStatus = status)
            }
        } catch (rejected: AiEndpointRejectedException) {
            AiConnectionTestResult.Failure(AiProblem.NETWORK, endpointReason = rejected.reason)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AiConnectionTestResult.Failure(AiProblem.NETWORK)
        } finally {
            runCatching { socket?.disconnect() }
        }
    }
}
