package io.openhoyi.mcp

import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated SSE connection hub decoupled from the short-request HTTP worker pool.
 * Enforces max concurrent connections, bounded per-client frame queues, telemetry backpressure
 * (drop oldest telemetry frame rather than blocking or growing unbounded), and periodic keepalive.
 */
class SseConnectionHub(
    private val maxConnections: Int = OpenMcpProtocol.MAX_SSE_CONNECTIONS,
    private val queueCapacity: Int = OpenMcpProtocol.SSE_QUEUE_CAPACITY,
    private val keepaliveMs: Long = OpenMcpProtocol.SSE_KEEPALIVE_MS,
) {
    private data class SseFrame(
        val wireBytes: ByteArray,
        val isTelemetry: Boolean = false,
    )

    class Connection internal constructor(
        val id: String,
        val clientId: String,
        val sessionId: String?,
        private val socket: Socket,
        private val output: OutputStream,
        queueCapacity: Int,
        private val onClosed: (String) -> Unit,
    ) {
        @Volatile var subscribeEvents: Boolean = true
        @Volatile var subscribeTelemetry: Boolean = false

        private val closed = AtomicBoolean(false)
        private val queue = ArrayBlockingQueue<SseFrame>(queueCapacity)
        private val writerThread = Thread({ runWriter() }, "openhoyi-mcp-sse-$id").apply { isDaemon = true }

        internal fun start() {
            writerThread.start()
        }

        fun enqueueRaw(rawSseText: String, isTelemetry: Boolean = false): Boolean {
            if (closed.get()) return false
            val frame = SseFrame(rawSseText.toByteArray(Charsets.UTF_8), isTelemetry)
            if (queue.offer(frame)) return true
            if (isTelemetry) {
                // Drop stale queued frames to prefer freshest telemetry without stalling business events.
                queue.poll()
                return queue.offer(frame)
            }
            // Business event queue overflow: slow/dead client gets disconnected to protect server memory.
            close()
            return false
        }

        private fun runWriter() {
            try {
                while (!closed.get()) {
                    val frame = queue.take()
                    if (closed.get()) break
                    output.write(frame.wireBytes)
                    output.flush()
                }
            } catch (_: InterruptedException) {
                // Normal shutdown
            } catch (_: IOException) {
                // Client disconnected
            } finally {
                close()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            writerThread.interrupt()
            try {
                socket.close()
            } catch (_: IOException) {
            }
            onClosed(id)
        }
    }

    private val connections = ConcurrentHashMap<String, Connection>()
    private val running = AtomicBoolean(false)
    private var keepaliveExecutor: ScheduledExecutorService? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "openhoyi-mcp-sse-keepalive").apply { isDaemon = true }
        }
        keepaliveExecutor = exec
        exec.scheduleAtFixedRate({
            val comment = ": keepalive\n\n"
            for (conn in connections.values) {
                conn.enqueueRaw(comment, isTelemetry = true)
            }
        }, keepaliveMs, keepaliveMs, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        keepaliveExecutor?.shutdownNow()
        keepaliveExecutor = null
        val snapshot = connections.values.toList()
        connections.clear()
        for (conn in snapshot) {
            conn.close()
        }
    }

    fun activeCount(): Int = connections.size

    /**
     * Registers an already-upgraded SSE socket (response headers already written and flushed).
     * Returns null if maxConnections is reached (caller should close socket).
     */
    fun attach(
        clientId: String,
        sessionId: String?,
        socket: Socket,
        output: OutputStream,
        subscribeEvents: Boolean = true,
        subscribeTelemetry: Boolean = false,
        initialFrames: List<String> = emptyList(),
    ): Connection? {
        if (!running.get()) return null
        synchronized(this) {
            if (connections.size >= maxConnections) return null
            val id = UUID.randomUUID().toString().substring(0, 8)
            val conn = Connection(
                id = id,
                clientId = clientId,
                sessionId = sessionId,
                socket = socket,
                output = output,
                queueCapacity = queueCapacity,
                onClosed = { cid -> connections.remove(cid) },
            )
            conn.subscribeEvents = subscribeEvents
            conn.subscribeTelemetry = subscribeTelemetry
            connections[id] = conn
            for (frame in initialFrames) {
                conn.enqueueRaw(frame, isTelemetry = false)
            }
            conn.start()
            return conn
        }
    }

    fun updateSessionSubscriptions(sessionId: String, subscribeEvents: Boolean, subscribeTelemetry: Boolean) {
        for (conn in connections.values) {
            if (conn.sessionId == sessionId) {
                conn.subscribeEvents = subscribeEvents
                conn.subscribeTelemetry = subscribeTelemetry
            }
        }
    }

    fun closeSession(sessionId: String) {
        for (conn in connections.values) {
            if (conn.sessionId == sessionId) {
                conn.close()
            }
        }
    }

    fun closeClient(clientId: String) {
        for (conn in connections.values) {
            if (conn.clientId == clientId) {
                conn.close()
            }
        }
    }

    fun hasTelemetrySubscribers(): Boolean = connections.values.any { it.subscribeTelemetry }

    fun broadcastBusinessEvent(event: OpenEvent) {
        val frame = formatBusinessEventFrame(event)
        for (conn in connections.values) {
            if (conn.subscribeEvents) {
                conn.enqueueRaw(frame, isTelemetry = false)
            }
        }
    }

    fun broadcastTelemetry(telemetryPayload: JSONObject) {
        if (!hasTelemetrySubscribers()) return
        val rpc = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/resources/updated")
            .put(
                "params",
                JSONObject()
                    .put("uri", OpenMcpProtocol.RESOURCE_TELEMETRY_LIVE)
                    .put("data", telemetryPayload),
            )
        val frame = "event: message\ndata: $rpc\n\n"
        for (conn in connections.values) {
            if (conn.subscribeTelemetry) {
                conn.enqueueRaw(frame, isTelemetry = true)
            }
        }
    }

    companion object {
        fun formatBusinessEventFrame(event: OpenEvent): String {
            val rpc = JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "notifications/resources/updated")
                .put(
                    "params",
                    JSONObject()
                        .put("uri", OpenMcpProtocol.RESOURCE_EVENTS)
                        .put("event", event.toJson()),
                )
            return "id: ${event.seq}\nevent: message\ndata: $rpc\n\n"
        }
    }
}
