package io.openhoyi.printer

/**
 * Platform-independent byte transport for a label printer (BLE GATT, Classic RFCOMM SPP, or Mock).
 */
interface LabelPrinterTransport : AutoCloseable {
    val transportKind: TransportKind

    /**
     * Effective maximum payload bytes per single write call:
     * - BLE GATT: `min(negotiatedMtu - 3, 128)`
     * - Classic RFCOMM: up to 512 bytes (protocol still chunks 512 B frames at 128 B when desired)
     */
    val maxWriteChunkBytes: Int

    /**
     * Whether the printer firmware sends a reply frame after each 512-byte data frame.
     * Verified across `heeen/supvan-cups/crates/supvan-proto/src/spp_pipe.rs` and
     * `khromov/supvan-katasymbol-printer-web-ui/src/lib/printer/families/t5080-bt.ts`:
     * - Classic RFCOMM SPP: `true`
     * - BLE GATT: `false` (waiting for data-frame acks over BLE stalls on every frame)
     */
    val acksDataFrames: Boolean

    /**
     * Whether this connected transport has an active notification / incoming byte channel
     * (e.g. BLE Notify `FF03` subscribed). Protocols with optional flow-control notify
     * characteristics inspect this flag to fall back to fixed inter-packet pacing.
     */
    val hasNotifyChannel: Boolean get() = true

    val isConnected: Boolean

    suspend fun connect(address: String, timeoutMs: Long = 6_000L)

    suspend fun write(bytes: ByteArray, withResponse: Boolean = true)

    /** Reads the next chunk of incoming bytes from Notify / InputStream, or `null` on timeout. */
    suspend fun readNext(timeoutMs: Long): ByteArray?

    /** Non-blocking poll of any queued incoming bytes; returns `null` if queue is currently empty. */
    fun tryReadNext(): ByteArray? = null

    /** Discards stale queued bytes before issuing a new command (mirrors vendor `clear()`). */
    fun drainInput()

    suspend fun disconnect()

    override fun close() {
        // Concrete transports may also release synchronous resources here.
    }
}
