package io.openhoyi.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JDK HTTP/1.1 server supporting both bounded short-lived JSON requests and
 * zero-thread-starvation SSE socket handoffs.
 */
class McpHttpServer(
    private val handler: Handler,
    private val maxBodyBytes: Int = OpenMcpProtocol.MAX_BODY_BYTES,
    private val readTimeoutMs: Int = OpenMcpProtocol.READ_TIMEOUT_MS,
) {
    interface Handler {
        fun handle(request: HttpRequest): HttpAction
    }

    data class HttpRequest(
        val method: String,
        val path: String,
        val query: String,
        val remoteAddress: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
        fun bodyUtf8(): String = if (body.isEmpty()) "" else String(body, Charsets.UTF_8)
    }

    sealed class HttpAction {
        data class Response(
            val status: Int,
            val reason: String,
            val body: ByteArray,
            val contentType: String,
            val extraHeaders: Map<String, String> = emptyMap(),
        ) : HttpAction() {
            companion object {
                fun json(
                    status: Int,
                    jsonBody: String,
                    extraHeaders: Map<String, String> = emptyMap(),
                ): Response = Response(
                    status = status,
                    reason = reasonPhrase(status),
                    body = jsonBody.toByteArray(Charsets.UTF_8),
                    contentType = "application/json; charset=utf-8",
                    extraHeaders = extraHeaders,
                )

                fun empty(
                    status: Int,
                    extraHeaders: Map<String, String> = emptyMap(),
                ): Response = Response(
                    status = status,
                    reason = reasonPhrase(status),
                    body = ByteArray(0),
                    contentType = "",
                    extraHeaders = extraHeaders,
                )
            }
        }

        /**
         * Upgrades the connection to text/event-stream and hands off socket ownership to [onUpgraded].
         * If [onUpgraded] returns false, McpHttpServer closes the socket immediately.
         */
        data class SseUpgrade(
            val extraHeaders: Map<String, String> = emptyMap(),
            val onUpgraded: (Socket, OutputStream) -> Boolean,
        ) : HttpAction()
    }

    @Volatile private var running: Boolean = false
    private var serverSocket: ServerSocket? = null
    private var workers: ExecutorService? = null
    private var acceptThread: Thread? = null
    @Volatile private var boundPort: Int = -1

    @Synchronized
    @Throws(IOException::class)
    fun start(bindAddress: InetAddress?, port: Int): Int {
        if (running) return boundPort
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bindAddress ?: InetAddress.getByName("0.0.0.0"), port), 32)
        serverSocket = ss
        boundPort = ss.localPort
        running = true

        val seq = AtomicInteger(1)
        workers = Executors.newFixedThreadPool(OpenMcpProtocol.SERVER_THREADS) { r ->
            Thread(r, "openhoyi-mcp-http-${seq.getAndIncrement()}").apply { isDaemon = true }
        }
        acceptThread = Thread({ acceptLoop() }, "openhoyi-mcp-accept").apply {
            isDaemon = true
            start()
        }
        return boundPort
    }

    @Synchronized
    fun stop() {
        running = false
        boundPort = -1
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        workers?.shutdownNow()
        workers = null
        acceptThread = null
    }

    fun isRunning(): Boolean = running
    fun getBoundPort(): Int = boundPort

    private fun acceptLoop() {
        while (running) {
            val ss = serverSocket ?: break
            try {
                val client = ss.accept()
                val pool = workers
                if (pool == null || pool.isShutdown) {
                    closeQuietly(client)
                    break
                }
                pool.execute { handleConnection(client) }
            } catch (_: SocketException) {
                if (!running) break
            } catch (_: IOException) {
                if (!running) break
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        var handedOff = false
        try {
            socket.soTimeout = readTimeoutMs
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()

            val request = try {
                parseRequest(input, socket.inetAddress?.hostAddress.orEmpty())
            } catch (e: HttpParseException) {
                writeResponse(output, HttpAction.Response.json(e.status, """{"error":"${e.message}"}"""))
                return
            } ?: return

            val action = try {
                handler.handle(request)
            } catch (_: Throwable) {
                HttpAction.Response.json(500, """{"error":"INTERNAL_ERROR"}""")
            }

            when (action) {
                is HttpAction.Response -> writeResponse(output, action)
                is HttpAction.SseUpgrade -> {
                    writeSseHeaders(output, action.extraHeaders)
                    socket.soTimeout = 0
                    handedOff = action.onUpgraded(socket, output)
                }
            }
        } catch (_: IOException) {
            // Connection reset / timeout
        } finally {
            if (!handedOff) {
                closeQuietly(socket)
            }
        }
    }

    private fun parseRequest(input: BufferedInputStream, remoteAddr: String): HttpRequest? {
        val headerBytes = readHeaderBlock(input) ?: return null
        val headerStr = String(headerBytes, Charsets.ISO_8859_1)
        val lines = headerStr.split("\r\n")
        if (lines.isEmpty() || lines[0].isEmpty()) {
            throw HttpParseException(400, "BAD_REQUEST")
        }
        val reqParts = lines[0].split(" ")
        if (reqParts.size < 2) {
            throw HttpParseException(400, "BAD_REQUEST")
        }
        val method = reqParts[0].uppercase(Locale.US)
        val rawTarget = reqParts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

        if (!path.startsWith("/") || path.contains("..") || path.contains("\\")) {
            throw HttpParseException(400, "BAD_REQUEST")
        }

        val headers = LinkedHashMap<String, String>()
        var count = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            count++
            if (count > OpenMcpProtocol.MAX_HEADER_COUNT) {
                throw HttpParseException(431, "HEADERS_TOO_LARGE")
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val k = line.substring(0, colon).trim().lowercase(Locale.US)
            val v = line.substring(colon + 1).trim()
            headers[k] = v
        }

        var contentLength = 0
        val cl = headers["content-length"]
        if (cl != null) {
            contentLength = cl.toIntOrNull() ?: throw HttpParseException(400, "BAD_CONTENT_LENGTH")
            if (contentLength < 0) throw HttpParseException(400, "BAD_CONTENT_LENGTH")
            if (contentLength > maxBodyBytes) throw HttpParseException(413, "PAYLOAD_TOO_LARGE")
        }

        val body = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)
        return HttpRequest(method, path, query, remoteAddr, headers, body)
    }

    private fun readHeaderBlock(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else throw HttpParseException(400, "TRUNCATED_HEADERS")
            }
            out.write(b)
            if (out.size() > OpenMcpProtocol.MAX_HEADER_BYTES) {
                throw HttpParseException(431, "HEADERS_TOO_LARGE")
            }
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) {
                val arr = out.toByteArray()
                return arr.copyOf(arr.size - 4)
            }
        }
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) throw HttpParseException(400, "TRUNCATED_BODY")
            offset += read
        }
        return buf
    }

    private fun writeResponse(output: OutputStream, response: HttpAction.Response) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason).append("\r\n")
        if (response.contentType.isNotEmpty()) {
            sb.append("Content-Type: ").append(response.contentType).append("\r\n")
        }
        sb.append("Content-Length: ").append(response.body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Cache-Control: no-store\r\n")
        for ((k, v) in response.extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (response.body.isNotEmpty()) {
            output.write(response.body)
        }
        output.flush()
    }

    private fun writeSseHeaders(output: OutputStream, extraHeaders: Map<String, String>) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: text/event-stream; charset=utf-8\r\n")
        sb.append("Cache-Control: no-cache\r\n")
        sb.append("Connection: keep-alive\r\n")
        sb.append("X-Accel-Buffering: no\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private class HttpParseException(val status: Int, message: String) : IOException(message)

    companion object {
        fun reasonPhrase(status: Int): String = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            503 -> "Service Unavailable"
            else -> "Error"
        }
    }
}
