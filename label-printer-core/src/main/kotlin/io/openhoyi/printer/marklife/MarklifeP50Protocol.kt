package io.openhoyi.printer.marklife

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Clean-room BLE protocol implementation for Marklife / Ningyou P50S thermal label printers.
 *
 * Flow-control & anti-deadlock state machine:
 * - Chunks the assembled job stream into `min(90, transport.maxWriteChunkBytes)` packets sent via
 *   BLE Write Without Response (`withResponse = false`).
 * - When `FF03` notify is subscribed (`transport.hasNotifyChannel == true`), runs a dedicated
 *   receiver coroutine parsing `[0x01, n]` credits (`n == 4` sets credits = 4, else `+= n`) and
 *   executes a 3-stage anti-deadlock bootstrap:
 *   1. Wait `initialCreditWaitMs` (250 ms) for unsolicited initial credits.
 *   2. If still none, send `1F B2 00` and wait `bleModeProbeWaitMs` (250 ms).
 *   3. If still none, send chunk 0 and wait `firstPacketProbeWaitMs` (300 ms); if still silent,
 *      degrade cleanly to 30 ms/packet fixed pacing (`p50s.flow.degraded_to_pacing`).
 * - When `FF03` is absent (`transport.hasNotifyChannel == false`), immediately uses 30 ms/packet
 *   fixed pacing.
 * - Waits `postJobDisconnectDelayMs` (400 ms) after the final packet so the trailing `1F 11 50`
 *   feed command flushes over BLE before the caller closes the exclusive connection.
 */
class MarklifeP50Protocol(
    private val tuning: MarklifeHardwareTuning = MarklifeHardwareTuning(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val trace: (String) -> Unit = {},
) : LabelPrinterProtocol {
    override val protocolId: String = PROTOCOL_ID
    override val family: LabelPrinterFamily = LabelPrinterFamily.MARKLIFE_P50S
    override val capabilities: PrinterCapabilities = CAPABILITIES

    override suspend fun handshake(transport: LabelPrinterTransport): PrinterDeviceInfo {
        ensureConnected(transport)
        trace("p50s.handshake via=${transport.transportKind.key} notify=${transport.hasNotifyChannel} mtuChunk=${transport.maxWriteChunkBytes}")
        return PrinterDeviceInfo(
            deviceName = DEFAULT_MODEL_HINT,
            modelHint = DEFAULT_MODEL_HINT,
            firmwareVersion = null,
            protocolRevision = null,
            transportKind = transport.transportKind,
        )
    }

    override suspend fun queryStatus(transport: LabelPrinterTransport): PrinterStatus {
        ensureConnected(transport)
        // §6 query commands are unverified; return neutral status without battery or error flags.
        return PrinterStatus()
    }

    override suspend fun queryMedia(
        transport: LabelPrinterTransport,
        fallbackSpec: LabelPaperSpec,
    ): DetectedMedia {
        ensureConnected(transport)
        return DetectedMedia.UnsupportedByPrinter(manualSpec = fallbackSpec)
    }

    override suspend fun printBitmap(
        transport: LabelPrinterTransport,
        bitmap: MonoBitmap,
        config: PrintJobConfig,
        onProgress: (PrintProgress) -> Unit,
    ) {
        ensureConnected(transport)
        val totalCopies = config.copies
        onProgress(PrintProgress(PrintPhase.RENDERING, currentCopy = 1, totalCopies = totalCopies))

        val jobStream = MarklifeP50Codec.buildPrintJobStream(bitmap, config, tuning)
        val chunkSize = minOf(tuning.maxChunkBytes, transport.maxWriteChunkBytes.coerceAtLeast(20))
        val chunks = MarklifeP50Codec.chunkBytes(jobStream, chunkSize)
        trace(
            "p50s.job.prepared size=${jobStream.size}B chunks=${chunks.size} chunkSize=$chunkSize " +
                "paper=${config.paperSpec.displaySize} type=${config.paperSpec.type.name} " +
                "offset=${config.horizontalOffsetDots} copies=$totalCopies notify=${transport.hasNotifyChannel}",
        )

        var completedCopies = 0
        try {
            coroutineScope {
                val creditMutex = Mutex()
                val creditSignal = Channel<Unit>(capacity = Channel.CONFLATED)
                var credits = 0
                var sawFlowNotification = false

                suspend fun drainAlreadyQueuedNotifications() {
                    while (true) {
                        val queued = transport.tryReadNext() ?: break
                        val creditVal = MarklifeP50Codec.parseFlowControlCredit(queued)
                        if (creditVal != null) {
                            creditMutex.withLock {
                                credits = MarklifeP50Codec.applyCreditUpdate(credits, creditVal)
                                sawFlowNotification = true
                            }
                            trace("p50s.flow.rx_credit n=$creditVal credits=$credits")
                            creditSignal.trySend(Unit)
                        } else {
                            trace("p50s.flow.rx_other hex=${queued.toHexShort()}")
                        }
                    }
                }

                val receiverJob = if (transport.hasNotifyChannel) {
                    launch {
                        while (isActive && transport.isConnected) {
                            val packet = transport.readNext(100L) ?: continue
                            val creditVal = MarklifeP50Codec.parseFlowControlCredit(packet)
                            if (creditVal != null) {
                                val updated = creditMutex.withLock {
                                    credits = MarklifeP50Codec.applyCreditUpdate(credits, creditVal)
                                    sawFlowNotification = true
                                    credits
                                }
                                trace("p50s.flow.rx_credit n=$creditVal credits=$updated")
                                creditSignal.trySend(Unit)
                            } else {
                                trace("p50s.flow.rx_other hex=${packet.toHexShort()}")
                            }
                        }
                    }
                } else null

                try {
                    suspend fun waitForCredit(timeoutMs: Long): Boolean {
                        val deadline = clockMs() + timeoutMs
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            ensureConnected(transport)
                            val acquired = creditMutex.withLock {
                                if (credits > 0) {
                                    credits--
                                    true
                                } else false
                            }
                            if (acquired) return true
                            val remaining = deadline - clockMs()
                            if (remaining <= 0L) return false
                            withTimeoutOrNull(minOf(remaining, 100L)) {
                                creditSignal.receive()
                            }
                        }
                    }

                    suspend fun waitForAnyFlowNotification(timeoutMs: Long): Boolean {
                        val deadline = clockMs() + timeoutMs
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            ensureConnected(transport)
                            val seen = creditMutex.withLock { sawFlowNotification }
                            if (seen) return true
                            val remaining = deadline - clockMs()
                            if (remaining <= 0L) return false
                            withTimeoutOrNull(minOf(remaining, 50L)) {
                                creditSignal.receive()
                            }
                        }
                    }

                    var usePacingFallback = !transport.hasNotifyChannel
                    var needFirstPacketProbe = false

                    if (!usePacingFallback) {
                        drainAlreadyQueuedNotifications()
                        // Stage 1: wait briefly for unsolicited initial FF03 credit packet
                        if (!waitForAnyFlowNotification(tuning.initialCreditWaitMs)) {
                            // Stage 2: send optional 1F B2 00 handshake and observe FF03 again
                            trace("p50s.flow.probe_ble_mode")
                            transport.write(MarklifeP50Codec.CMD_BLE_COMM_MODE, withResponse = false)
                            if (!waitForAnyFlowNotification(tuning.bleModeProbeWaitMs)) {
                                // Stage 3: allow first data packet to probe FF03 before degrading
                                needFirstPacketProbe = true
                                trace("p50s.flow.probe_first_packet")
                            }
                        }
                    } else {
                        trace("p50s.flow.no_notify_pacing delayMs=${tuning.fallbackInterPacketDelayMs}")
                    }

                    for (copyIndex in 1..totalCopies) {
                        currentCoroutineContext().ensureActive()
                        if (copyIndex > 1 && tuning.interCopyDelayMs > 0L) {
                            delay(tuning.interCopyDelayMs)
                        }

                        for (chunkIdx in chunks.indices) {
                            currentCoroutineContext().ensureActive()
                            ensureConnected(transport)
                            onProgress(
                                PrintProgress(
                                    phase = PrintPhase.TRANSMITTING,
                                    currentCopy = copyIndex,
                                    totalCopies = totalCopies,
                                    completedCopies = completedCopies,
                                    sentBlocks = chunkIdx,
                                    totalBlocks = chunks.size,
                                ),
                            )

                            val chunk = chunks[chunkIdx]
                            if (usePacingFallback) {
                                transport.write(chunk, withResponse = false)
                                if (tuning.fallbackInterPacketDelayMs > 0L) {
                                    delay(tuning.fallbackInterPacketDelayMs)
                                }
                            } else if (needFirstPacketProbe) {
                                needFirstPacketProbe = false
                                transport.write(chunk, withResponse = false)
                                if (!waitForAnyFlowNotification(tuning.firstPacketProbeWaitMs)) {
                                    usePacingFallback = true
                                    trace("p50s.flow.degraded_to_pacing delayMs=${tuning.fallbackInterPacketDelayMs}")
                                } else if (tuning.flowControlInterPacketDelayMs > 0L) {
                                    delay(tuning.flowControlInterPacketDelayMs)
                                }
                            } else {
                                if (!waitForCredit(tuning.creditWaitTimeoutMs)) {
                                    throw PrinterError.Timeout("p50s_flow_credit")
                                }
                                transport.write(chunk, withResponse = false)
                                if (tuning.flowControlInterPacketDelayMs > 0L) {
                                    delay(tuning.flowControlInterPacketDelayMs)
                                }
                            }
                        }
                        completedCopies = copyIndex
                    }

                    onProgress(
                        PrintProgress(
                            phase = PrintPhase.PRINTING,
                            currentCopy = totalCopies,
                            totalCopies = totalCopies,
                            completedCopies = completedCopies,
                            sentBlocks = chunks.size,
                            totalBlocks = chunks.size,
                        ),
                    )
                    if (tuning.postJobDisconnectDelayMs > 0L) {
                        delay(tuning.postJobDisconnectDelayMs)
                    }
                } finally {
                    receiverJob?.cancel()
                    creditSignal.close()
                }
            }
        } catch (cancel: CancellationException) {
            onProgress(
                PrintProgress(
                    phase = PrintPhase.CANCELLED,
                    currentCopy = (completedCopies + 1).coerceAtMost(totalCopies),
                    totalCopies = totalCopies,
                    completedCopies = completedCopies,
                    totalBlocks = chunks.size,
                ),
            )
            throw PrinterError.Cancelled
        }

        onProgress(
            PrintProgress(
                phase = PrintPhase.COMPLETED,
                currentCopy = totalCopies,
                totalCopies = totalCopies,
                completedCopies = completedCopies,
                sentBlocks = chunks.size,
                totalBlocks = chunks.size,
            ),
        )
    }

    override suspend fun cancelActiveJob(transport: LabelPrinterTransport) {
        // P50S has no verified cancel command; caller disconnects the ephemeral BLE link.
    }

    private fun ensureConnected(transport: LabelPrinterTransport) {
        if (!transport.isConnected) {
            throw PrinterError.Disconnected("Printer transport is not connected")
        }
    }

    private fun ByteArray.toHexShort(): String =
        take(16).joinToString(" ") { b -> "%02X".format(b.toInt() and 0xFF) }

    companion object {
        const val PROTOCOL_ID = "marklife-p50s-ble"
        const val DEFAULT_MODEL_HINT = "Marklife P50S"

        val CAPABILITIES = PrinterCapabilities(
            connectionPolicy = PrinterConnectionPolicy.EPHEMERAL_PER_JOB,
            supportsRfid = false,
            supportsBatteryQuery = false,
            supportsClassicRfcomm = false,
            supportsHorizontalOffset = true,
        )
    }
}
