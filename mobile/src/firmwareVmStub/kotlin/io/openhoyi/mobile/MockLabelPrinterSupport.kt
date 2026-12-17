package io.openhoyi.mobile

import io.openhoyi.bluetooth.printer.DiscoveredLabelPrinter
import io.openhoyi.printer.LabelPrinterTransport

/** Non-mock builds (`debug`, `release`, `realBleExistingId`) never bundle a mock label printer. */
internal object MockLabelPrinterSupport {
    fun mockDiscoveredPrinters(): List<DiscoveredLabelPrinter> = emptyList()

    @Suppress("UNUSED_PARAMETER")
    fun isMockAddress(address: String?): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun createTransportIfMock(address: String): LabelPrinterTransport? = null
}
