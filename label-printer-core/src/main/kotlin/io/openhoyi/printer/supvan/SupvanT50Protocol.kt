package io.openhoyi.printer.supvan

import io.openhoyi.printer.DetectedMedia
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterProtocol
import io.openhoyi.printer.LabelPrinterTransport
import io.openhoyi.printer.MonoBitmap
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.PrintPhase
import io.openhoyi.printer.PrintProgress
import io.openhoyi.printer.PrinterCapabilities
import io.openhoyi.printer.PrinterConnectionPolicy
import io.openhoyi.printer.PrinterDeviceInfo
import io.openhoyi.printer.PrinterError
import io.openhoyi.printer.PrinterStatus
import io.openhoyi.printer.SupvanHardwareTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Supvan T50 Pro / Katasymbol T50M Pro Bluetooth protocol state machine (`7E 5A` + 8 KiB LZMA).
 *
 * Job execution flow cross-verified against `heeen/supvan-cups/crates/supvan-proto/src/printer.rs`,
 * `khromov/supvan-katasymbol-printer-web-ui/src/lib/printer/families/t5080-bt.ts`, and
 * `louisalexander/labelibre/supvan/ble.py`:
 *
 * 1. Optional `SET_RFID_DATA (0x5D)` synthetic material provisioning for no-chip third-party rolls.
 * 2. Per copy (enabling mid-job cancellation and accurate remaining-copy resume after paper-out):
 *    a. `CHECK_DEVICE (0x12)` -> poll `INQUIRY_STA (0x11)` until `!deviceBusy && !printing`.
 *    b. `START_PRINT (0x13, 0)` -> poll `INQUIRY_STA (0x11)` until `printing == true`.
 *    c. For each compressed LZMA block:
 *       - Poll `INQUIRY_STA (0x11)` until `!bufFull` (handles firmware flow control).
 *       - Send `NEXT_ZIPPEDBULK (0x5C, 512, frameCount)`.
 *       - Write each 512-byte `AA BB` data frame in chunks (`<= min(transport.maxWriteChunkBytes, 128)`),
 *         reading per-frame acks on Classic SPP (`0 .. last-1`) and skipping them on BLE.
 *       - Wait `preBufFullDelayMs` (20 ms) -> send `BUF_FULL (0x10, block.size, speed)`.
 *    d. Poll `INQUIRY_STA (0x11)` until `!printing && !deviceBusy` (and `!bufFull`).
 * 3. On cancellation or mid-print error: issue `STOP_PRINT (0x14)` inside `NonCancellable`
 *    so the printer never remains stuck in `printing` state.
 */
class SupvanT50Protocol(
    private val defaultTuning: SupvanHardwareTuning = SupvanHardwareTuning(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val trace: (String) -> Unit = {},
) : LabelPrinterProtocol {
    override val protocolId: String = PROTOCOL_ID
    override val family: LabelPrinterFamily = LabelPrinterFamily.SUPVAN_T50
    override val capabilities: PrinterCapabilities = CAPABILITIES

    private val accumulator = Supvan7E5ACodec.FrameAccumulator()

    override suspend fun handshake(transport: LabelPrinterTransport): PrinterDeviceInfo {
        ensureConnected(transport)
        // RFCOMM channels sometimes drop the very first frame while settling; retry up to 4 times
        // (mirrors `t5080-bt.ts::handshake`).
        var lastError: Throwable? = null
        var statusOk = false
        for (attempt in 1..4) {
            currentCoroutineContext().ensureActive()
            try {
                val frame = sendCommand(
                    transport = transport,
                    cmd = Supvan7E5ACodec.CMD_INQUIRY_STA,
                    timeoutMs = 1_500L,
                    retryOnce = false,
                )
                if (Supvan7E5ACodec.parseStatusFrame(frame) != null) {
                    statusOk = true
                    break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                delay(200L)
            }
        }
        if (!statusOk) {
            throw (lastError as? PrinterError)
                ?: PrinterError.Timeout("handshake")
        }

        val name = runCatching {
            val resp = sendCommand(transport, Supvan7E5ACodec.CMD_RD_DEV_NAME, timeoutMs = 1_500L, retryOnce = false)
            Supvan7E5ACodec.parseDeviceNameFrame(resp)
        }.getOrNull().orEmpty().ifBlank { "Supvan T50 Pro" }

        val fw = runCatching {
            val resp = sendCommand(transport, Supvan7E5ACodec.CMD_READ_FWVER, timeoutMs = 1_500L, retryOnce = false)
            Supvan7E5ACodec.parseFirmwareVersionFrame(resp)
        }.getOrNull()

        val rev = runCatching {
            val resp = sendCommand(transport, Supvan7E5ACodec.CMD_READ_REV, timeoutMs = 1_500L, retryOnce = false)
            Supvan7E5ACodec.parseRevisionFrame(resp)
        }.getOrNull()

        val modelHint = SupvanMediaCatalog.identifyModel(name) ?: "Supvan T50 Pro"
        trace("supvan.handshake name=$name model=$modelHint fw=$fw rev=$rev via=${transport.transportKind}")
        return PrinterDeviceInfo(
            deviceName = name,
            modelHint = modelHint,
            firmwareVersion = fw,
            protocolRevision = rev,
            transportKind = transport.transportKind,
        )
    }

    override suspend fun queryStatus(transport: LabelPrinterTransport): PrinterStatus {
        ensureConnected(transport)
        val frame = sendCommand(transport, Supvan7E5ACodec.CMD_INQUIRY_STA)
        return Supvan7E5ACodec.parseStatusFrame(frame)
            ?: throw PrinterError.ProtocolRejected("Malformed INQUIRY_STA frame (${frame.size} B)")
    }

    override suspend fun queryMedia(
        transport: LabelPrinterTransport,
        fallbackSpec: LabelPaperSpec,
    ): DetectedMedia {
        ensureConnected(transport)
        val frame = sendCommand(
            transport = transport,
            cmd = Supvan7E5ACodec.CMD_RETURN_MAT,
            timeoutMs = defaultTuning.commandTimeoutMs.coerceAtLeast(4_000L),
            retryOnce = false,
        )
        return Supvan7E5ACodec.parseMaterialFrame(frame, fallbackSpec)
            ?: DetectedMedia.NoChipFallback(fallbackSpec = fallbackSpec)
    }

    /**
     * Pushes an 80-byte synthetic material record via `CMD_SET_RFID_DATA (0x5D)` so third-party
     * no-chip rolls clear `label_rw_error` and use the requested dimensions and heat profile.
     */
    suspend fun provisionSyntheticMaterial(
        transport: LabelPrinterTransport,
        spec: LabelPaperSpec,
        tuning: SupvanHardwareTuning = defaultTuning,
    ): Boolean {
        ensureConnected(transport)
        val record = Supvan7E5ACodec.buildSyntheticRfidRecord(spec)
        val ack = runCatching {
            sendCommand(
                transport = transport,
                cmd = Supvan7E5ACodec.CMD_SET_RFID_DATA,
                param1 = record.size,
                timeoutMs = tuning.commandTimeoutMs,
                retryOnce = false,
            )
        }.getOrNull() ?: return false
        if (!Supvan7E5ACodec.validateResponse(ack, Supvan7E5ACodec.CMD_SET_RFID_DATA)) return false

        val frames = Supvan7E5ACodec.buildDataFrames(record)
        sendDataFrames(transport, frames, tuning)
        // Brief settle wait matching `printer.rs::provision_material`
        delay(200L)
        trace("supvan.provision_rfid size=${spec.displaySize} type=${spec.type.name}")
        return true
    }

    override suspend fun printBitmap(
        transport: LabelPrinterTransport,
        bitmap: MonoBitmap,
        config: PrintJobConfig,
        onProgress: (PrintProgress) -> Unit,
    ) {
        ensureConnected(transport)
        val tuning = config.tuning
        val totalCopies = config.copies

        onProgress(PrintProgress(PrintPhase.RENDERING, currentCopy = 1, totalCopies = totalCopies))
        val packed = bitmap.packColumnMajorForPrinthead(
            headWidthDots = tuning.headWidthDots,
            mirrorAcrossHead = tuning.mirrorAcrossHead,
        )
        val buffers = Supvan7E5ACodec.splitIntoPrintBuffers(
            raster = packed,
            marginTopDots = config.marginTopDots,
            marginBottomDots = config.marginBottomDots,
            density = config.density,
            printEndOnLastBuffer = true,
        )
        val page = Supvan7E5ACodec.compressBuffersGrouped(
            buffers = buffers,
            maxGroupBuffers = tuning.maxBuffersPerLzmaBlock,
            fixedSpeedOverride = tuning.fixedSpeedOverride,
        )

        var allowNoChipRw = config.noChipPaperMode
        if (config.noChipPaperMode && tuning.provisionSyntheticRfidOnNoChip) {
            onProgress(PrintProgress(PrintPhase.PROVISIONING_MEDIA, currentCopy = 1, totalCopies = totalCopies))
            val provisioned = runCatching {
                provisionSyntheticMaterial(transport, config.paperSpec, tuning)
            }.getOrDefault(false)
            if (provisioned) {
                // Once provisioned, firmware should clear label_rw_error; keep graceful fallback
                // in case a CN firmware revision does not clear the bit immediately.
                allowNoChipRw = true
            }
        }

        var completedCopies = 0
        for (copyIndex in 1..totalCopies) {
            currentCoroutineContext().ensureActive()
            onProgress(
                PrintProgress(
                    phase = PrintPhase.QUERYING_STATUS,
                    currentCopy = copyIndex,
                    totalCopies = totalCopies,
                    completedCopies = completedCopies,
                    totalBlocks = page.blocks.size,
                ),
            )

            // 1. CHECK_DEVICE + wait until idle
            val checkResp = sendCommand(transport, Supvan7E5ACodec.CMD_CHECK_DEVICE, timeoutMs = tuning.commandTimeoutMs)
            if (!Supvan7E5ACodec.validateResponse(checkResp, Supvan7E5ACodec.CMD_CHECK_DEVICE)) {
                throw PrinterError.ProtocolRejected("CHECK_DEVICE rejected")
            }
            pollStatusUntil(
                transport = transport,
                stage = "ready",
                timeoutMs = 6_000L,
                intervalMs = tuning.statusPollIntervalMs,
                allowNoChipRw = allowNoChipRw,
                completedCopies = completedCopies,
                totalCopies = totalCopies,
            ) { s -> !s.deviceBusy && !s.printing }

            // 2. START_PRINT(0) + wait for printing bit
            sendCommand(transport, Supvan7E5ACodec.CMD_START_PRINT, param1 = 0, timeoutMs = tuning.commandTimeoutMs)

            var jobStarted = true
            try {
                pollStatusUntil(
                    transport = transport,
                    stage = "start_print",
                    timeoutMs = 6_000L,
                    intervalMs = tuning.statusPollIntervalMs,
                    allowNoChipRw = allowNoChipRw,
                    completedCopies = completedCopies,
                    totalCopies = totalCopies,
                ) { s -> s.printing }

                // 3. Stream each compressed LZMA block with BUF_FULL flow control
                page.blocks.forEachIndexed { blockIdx, block ->
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        PrintProgress(
                            phase = PrintPhase.TRANSMITTING,
                            currentCopy = copyIndex,
                            totalCopies = totalCopies,
                            completedCopies = completedCopies,
                            sentBlocks = blockIdx,
                            totalBlocks = page.blocks.size,
                        ),
                    )

                    // Wait until printer buffer has room (`bufFull == false`)
                    pollStatusUntil(
                        transport = transport,
                        stage = "buffer_drain",
                        timeoutMs = 15_000L,
                        intervalMs = tuning.bufferPollIntervalMs,
                        allowNoChipRw = allowNoChipRw,
                        completedCopies = completedCopies,
                        totalCopies = totalCopies,
                    ) { s ->
                        if (!s.printing && !s.deviceBusy && !s.lowBattery) {
                            throw PrinterError.ProtocolRejected("Printing stopped unexpectedly on device")
                        }
                        !s.bufFull
                    }

                    val frames = Supvan7E5ACodec.buildDataFrames(block.compressedBytes)
                    sendCommand(
                        transport = transport,
                        cmd = Supvan7E5ACodec.CMD_NEXT_ZIPPEDBULK,
                        param1 = Supvan7E5ACodec.DATA_FRAME_LEN,
                        param2 = frames.size,
                        timeoutMs = tuning.commandTimeoutMs,
                    )
                    sendDataFrames(transport, frames, tuning)

                    if (tuning.preBufFullDelayMs > 0L) {
                        delay(tuning.preBufFullDelayMs)
                    }
                    // Commit block to printhead at computed speed
                    sendCommand(
                        transport = transport,
                        cmd = Supvan7E5ACodec.CMD_BUF_FULL,
                        param1 = block.compressedBytes.size,
                        param2 = page.speed,
                        timeoutMs = tuning.commandTimeoutMs,
                    )
                }

                // 4. Wait until the printhead finishes this copy
                onProgress(
                    PrintProgress(
                        phase = PrintPhase.PRINTING,
                        currentCopy = copyIndex,
                        totalCopies = totalCopies,
                        completedCopies = completedCopies,
                        sentBlocks = page.blocks.size,
                        totalBlocks = page.blocks.size,
                    ),
                )
                val finalStatus = pollStatusUntil(
                    transport = transport,
                    stage = "page_completion",
                    timeoutMs = tuning.pageCompletionTimeoutMs,
                    intervalMs = tuning.statusPollIntervalMs,
                    allowNoChipRw = allowNoChipRw,
                    completedCopies = completedCopies,
                    totalCopies = totalCopies,
                ) { s -> !s.printing && !s.deviceBusy }

                if (finalStatus.bufFull) {
                    throw PrinterError.ProtocolRejected("Printer stopped with unprinted data still in buffer")
                }

                jobStarted = false
                completedCopies = copyIndex
            } catch (cancel: CancellationException) {
                if (jobStarted && transport.isConnected) {
                    withContext(NonCancellable) {
                        runCatching { cancelActiveJob(transport) }
                    }
                }
                onProgress(
                    PrintProgress(
                        phase = PrintPhase.CANCELLED,
                        currentCopy = copyIndex,
                        totalCopies = totalCopies,
                        completedCopies = completedCopies,
                        totalBlocks = page.blocks.size,
                    ),
                )
                throw PrinterError.Cancelled
            } catch (err: Throwable) {
                if (jobStarted && transport.isConnected) {
                    withContext(NonCancellable) {
                        runCatching { cancelActiveJob(transport) }
                    }
                }
                throw err
            }
        }

        onProgress(
            PrintProgress(
                phase = PrintPhase.COMPLETED,
                currentCopy = totalCopies,
                totalCopies = totalCopies,
                completedCopies = completedCopies,
                sentBlocks = page.blocks.size,
                totalBlocks = page.blocks.size,
            ),
        )
    }

    override suspend fun cancelActiveJob(transport: LabelPrinterTransport) {
        if (!transport.isConnected) return
        val status = runCatching { queryStatus(transport) }.getOrNull()
        if (status != null && !status.printing) return
        runCatching {
            sendCommand(transport, Supvan7E5ACodec.CMD_STOP_PRINT, param1 = 0, timeoutMs = 2_000L, retryOnce = false)
        }
        repeat(25) {
            val s = runCatching { queryStatus(transport) }.getOrNull() ?: return
            if (!s.printing) return
            delay(40L)
        }
    }

    // --- Wire helpers ---

    private fun ensureConnected(transport: LabelPrinterTransport) {
        if (!transport.isConnected) {
            throw PrinterError.Disconnected("Printer transport is not connected")
        }
    }

    private suspend fun sendCommand(
        transport: LabelPrinterTransport,
        cmd: Int,
        param1: Int = 0,
        param2: Int = 0,
        timeoutMs: Long = defaultTuning.commandTimeoutMs,
        retryOnce: Boolean = true,
    ): ByteArray {
        ensureConnected(transport)
        val frame = Supvan7E5ACodec.buildCommandFrame(cmd, param1, param2)
        val attempts = if (retryOnce) 2 else 1
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            accumulator.clear()
            transport.drainInput()
            writeFragmented(transport, frame, defaultTuning)
            val reply = awaitFrame(transport, timeoutMs) { f ->
                Supvan7E5ACodec.validateResponse(f, cmd)
            }
            if (reply != null) return reply
        }
        throw PrinterError.Timeout("cmd 0x${cmd.toString(16)}")
    }

    private suspend fun sendDataFrames(
        transport: LabelPrinterTransport,
        frames: List<ByteArray>,
        tuning: SupvanHardwareTuning,
    ) {
        val lastIdx = frames.lastIndex
        for (i in frames.indices) {
            currentCoroutineContext().ensureActive()
            accumulator.clear()
            transport.drainInput()
            writeFragmented(transport, frames[i], tuning)
            // Classic SPP acks every 512B data frame; skip waiting on the final frame of a block
            // to avoid the ~400ms firmware digest stall documented in `heeen/supvan-cups/spp_pipe.rs`.
            // BLE GATT never acks data frames.
            if (transport.acksDataFrames && i < lastIdx) {
                awaitFrame(transport, timeoutMs = 2_000L) { true }
            }
        }
    }

    private suspend fun writeFragmented(
        transport: LabelPrinterTransport,
        bytes: ByteArray,
        tuning: SupvanHardwareTuning,
    ) {
        val maxChunk = minOf(
            transport.maxWriteChunkBytes.coerceAtLeast(20),
            tuning.maxWriteFragmentBytes.coerceAtLeast(20),
        )
        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            if (offset > 0 && tuning.interFragmentDelayMs > 0L) {
                delay(tuning.interFragmentDelayMs)
            }
            val end = (offset + maxChunk).coerceAtMost(bytes.size)
            val piece = if (offset == 0 && end == bytes.size) bytes else bytes.copyOfRange(offset, end)
            transport.write(piece, withResponse = true)
            offset = end
        }
    }

    private suspend fun awaitFrame(
        transport: LabelPrinterTransport,
        timeoutMs: Long,
        predicate: (ByteArray) -> Boolean,
    ): ByteArray? {
        val deadline = clockMs() + timeoutMs
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = deadline - clockMs()
            if (remaining <= 0L) return null
            val chunk = transport.readNext(remaining) ?: return null
            val frames = accumulator.push(chunk)
            for (f in frames) {
                if (predicate(f)) return f
            }
        }
    }

    private suspend fun pollStatusUntil(
        transport: LabelPrinterTransport,
        stage: String,
        timeoutMs: Long,
        intervalMs: Long,
        allowNoChipRw: Boolean,
        completedCopies: Int,
        totalCopies: Int,
        predicate: (PrinterStatus) -> Boolean,
    ): PrinterStatus {
        val deadline = clockMs() + timeoutMs
        while (true) {
            currentCoroutineContext().ensureActive()
            val status = queryStatus(transport)
            status.blockingError(
                allowNoChipRwError = allowNoChipRw,
                completedCopies = completedCopies,
                totalCopies = totalCopies,
            )?.let { throw it }
            if (predicate(status)) return status
            if (clockMs() >= deadline) {
                throw PrinterError.Timeout(stage)
            }
            if (intervalMs > 0L) delay(intervalMs)
        }
    }

    companion object {
        const val PROTOCOL_ID = "supvan-t50-7e5a"
        val CAPABILITIES = PrinterCapabilities(
            connectionPolicy = PrinterConnectionPolicy.ON_DEMAND_KEEP_ALIVE_45S,
            supportsRfid = true,
            supportsBatteryQuery = true,
            supportsClassicRfcomm = true,
            supportsHorizontalOffset = false,
        )
    }
}
