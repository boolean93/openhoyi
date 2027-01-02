package io.openhoyi.printer

/**
 * Protocol abstraction for thermal label printers.
 *
 * Adding future protocols (Niimbot, HPRT, TSPL, CPCL, unified ESC/POS) only requires
 * implementing this interface in `:label-printer-core`.
 */
interface LabelPrinterProtocol {
    val protocolId: String

    val family: LabelPrinterFamily
        get() = LabelPrinterFamily.fromProtocolId(protocolId) ?: LabelPrinterFamily.SUPVAN_T50

    val capabilities: PrinterCapabilities
        get() = PrinterCapabilities()

    suspend fun handshake(transport: LabelPrinterTransport): PrinterDeviceInfo

    suspend fun queryStatus(transport: LabelPrinterTransport): PrinterStatus

    suspend fun queryMedia(
        transport: LabelPrinterTransport,
        fallbackSpec: LabelPaperSpec,
    ): DetectedMedia

    suspend fun printBitmap(
        transport: LabelPrinterTransport,
        bitmap: MonoBitmap,
        config: PrintJobConfig,
        onProgress: (PrintProgress) -> Unit = {},
    )

    suspend fun cancelActiveJob(transport: LabelPrinterTransport)
}
