package io.openhoyi.printer

import kotlin.math.roundToInt

/**
 * Physical transport channel used to reach a label printer.
 */
enum class TransportKind(val key: String) {
    BLE_GATT("ble_gatt"),
    CLASSIC_RFCOMM("classic_rfcomm"),
    MOCK("mock");

    companion object {
        fun fromKey(key: String?): TransportKind? =
            entries.firstOrNull { it.key == key }
    }
}

/**
 * Supported thermal label printer protocol families.
 */
enum class LabelPrinterFamily(val protocolId: String) {
    SUPVAN_T50("supvan-t50-7e5a"),
    MARKLIFE_P50S("marklife-p50s-ble");

    companion object {
        fun fromProtocolId(protocolId: String?): LabelPrinterFamily? =
            entries.firstOrNull { it.protocolId.equals(protocolId?.trim(), ignoreCase = true) }
    }
}

/**
 * Bluetooth link lifecycle policy for a label printer protocol family.
 */
enum class PrinterConnectionPolicy {
    /** Connect on workbench entry / print, keep alive for 45 s idle, disconnect on exit/background. */
    ON_DEMAND_KEEP_ALIVE_45S,

    /**
     * Exclusive BLE link: never pre-connect on preview entry; connect only when printing
     * (or verifying connectivity) and disconnect immediately once the job finishes so other
     * companion apps are not locked out.
     */
    EPHEMERAL_PER_JOB,
}

/**
 * Feature & lifecycle capability matrix advertised by each [LabelPrinterProtocol].
 */
data class PrinterCapabilities(
    val connectionPolicy: PrinterConnectionPolicy = PrinterConnectionPolicy.ON_DEMAND_KEEP_ALIVE_45S,
    val supportsRfid: Boolean = true,
    val supportsBatteryQuery: Boolean = true,
    val supportsClassicRfcomm: Boolean = true,
    val supportsHorizontalOffset: Boolean = false,
)

/**
 * BLE GATT service & characteristic profile for a label printer family.
 */
data class PrinterBleGattProfile(
    val name: String,
    val family: LabelPrinterFamily,
    val serviceUuid: String,
    val writeCharUuid: String,
    val notifyCharUuid: String? = null,
    val secondaryNotifyCharUuid: String? = null,
    val notifyOptional: Boolean = false,
)

/**
 * Supvan firmware material/paper types (`PaperTypeEnum` from heeen/supvan-cups `rfid.rs`).
 */
enum class LabelPaperType(val wireCode: Int) {
    CONTINUOUS(0),
    DIE_CUT(1),
    MARKER_CARD(3),
    FLAG(4),
    BLACK_MARK(12),
    UNKNOWN(255);

    companion object {
        fun fromWireCode(code: Int): LabelPaperType =
            entries.firstOrNull { it.wireCode == code } ?: UNKNOWN
    }
}

/**
 * Physical dimensions & media geometry of a thermal label at 203 DPI (8 dots/mm).
 *
 * Supvan T50 Pro coordinate convention (cross-verified across `heeen/supvan-cups`,
 * `louisalexander/labelibre`, and `khromov/supvan-katasymbol-printer-web-ui`):
 * - [widthMm] is across the 384-dot (48 mm) thermal printhead (clamped at printhead width).
 * - [heightMm] is along the paper feed direction.
 */
data class LabelPaperSpec(
    val id: String,
    val widthMm: Int,
    val heightMm: Int,
    val gapMm: Int = 3,
    val type: LabelPaperType = LabelPaperType.DIE_CUT,
    val labelCode: Int = 30000,
) {
    init {
        require(widthMm in MIN_WIDTH_MM..MAX_WIDTH_MM) { "widthMm=$widthMm outside $MIN_WIDTH_MM..$MAX_WIDTH_MM" }
        require(heightMm in MIN_HEIGHT_MM..MAX_HEIGHT_MM) { "heightMm=$heightMm outside $MIN_HEIGHT_MM..$MAX_HEIGHT_MM" }
        require(gapMm in 0..15) { "gapMm=$gapMm outside 0..15" }
    }

    /** Canvas width in dots at 203 DPI (`1 mm = 8 dots`). */
    val widthDots: Int get() = widthMm * DOTS_PER_MM

    /** Canvas height (feed length) in dots at 203 DPI (`1 mm = 8 dots`). */
    val heightDots: Int get() = heightMm * DOTS_PER_MM

    /** Effective printable dots across the T50 Pro 48 mm (384-dot) printhead. */
    val printableWidthDots: Int get() = widthDots.coerceAtMost(T50_HEAD_WIDTH_DOTS)

    /** True when the physical roll is wider than the 48 mm printhead (e.g. 50 mm roll -> 1 mm margin each side). */
    val exceedsPrintheadWidth: Boolean get() = widthDots > T50_HEAD_WIDTH_DOTS

    val displaySize: String get() = "${widthMm}×${heightMm}mm"

    companion object {
        const val DOTS_PER_MM = 8
        const val T50_HEAD_WIDTH_MM = 48
        const val T50_HEAD_WIDTH_DOTS = T50_HEAD_WIDTH_MM * DOTS_PER_MM // 384 dots
        const val T50_BYTES_PER_LINE = T50_HEAD_WIDTH_DOTS / 8          // 48 bytes
        const val MIN_WIDTH_MM = 20
        const val MAX_WIDTH_MM = 50
        const val MIN_HEIGHT_MM = 15
        const val MAX_HEIGHT_MM = 150
    }
}

/**
 * Media detection outcome from querying the printer's RFID reader (`CMD_RETURN_MAT = 0x30`).
 */
sealed class DetectedMedia {
    /** Genuine Supvan consumable with a readable NTAG RFID tag. */
    data class RfidDetected(
        val spec: LabelPaperSpec,
        val uuidHex: String,
        val codeHex: String,
        val remainingCount: Int?,
        val serialNumber: Int,
    ) : DetectedMedia()

    /**
     * Third-party / no-chip thermal paper (or unreadable foreign tag where `RETURN_MAT`
     * returns an all-zero UUID). Not an error state — prints seamlessly using user-selected
     * dimensions and optional synthetic `0x5D` (`SET_RFID_DATA`) provisioning.
     */
    data class NoChipFallback(
        val fallbackSpec: LabelPaperSpec,
        val rawUuidHex: String = "00000000000000",
    ) : DetectedMedia()

    /**
     * Printer model does not support RFID consumable detection (e.g. Marklife P50S).
     * UI keeps manual paper size selection active without showing a "no original chip" warning.
     */
    data class UnsupportedByPrinter(
        val manualSpec: LabelPaperSpec,
    ) : DetectedMedia()
}

/**
 * Printer identity collected during protocol handshake.
 */
data class PrinterDeviceInfo(
    val deviceName: String,
    val modelHint: String,
    val firmwareVersion: Int? = null,
    val protocolRevision: String? = null,
    val transportKind: TransportKind,
)

/**
 * Parsed status from `CMD_INQUIRY_STA` (0x11) response.
 *
 * Bit layout verified across `heeen/supvan-cups/crates/supvan-proto/src/status.rs`,
 * `louisalexander/labelibre/supvan/protocol.py`, and
 * `khromov/supvan-katasymbol-printer-web-ui/src/lib/printer/families/t5080-bt.ts`:
 * - MSTA low  (BT frame[14]): 0x01 bufFull, 0x02 labelRwError, 0x04 labelEnd, 0x08 labelModeError,
 *                             0x10 rollNotSeated (`ribbon_rw_error`), 0x20 ribbonEnd, 0x40 lowBattery
 * - MSTA high (BT frame[15]): 0x04 deviceBusy, 0x08 headTempHigh
 * - FSTA low  (BT frame[16]): 0x08 coverOpen, 0x10 usbInserted, 0x40 printing
 * - FSTA high (BT frame[17]): 0x01 labelNotInstalled, 0x80 charging
 * - Print count (BT frame[18..19]): LE u16
 * - Battery voltage (optional, BT frame[24..25] when len >= 26): millivolts LE u16
 */
data class PrinterStatus(
    val bufFull: Boolean = false,
    val labelRwError: Boolean = false,
    val labelEnd: Boolean = false,
    val labelModeError: Boolean = false,
    val rollNotSeated: Boolean = false,
    val ribbonEnd: Boolean = false,
    val lowBattery: Boolean = false,
    val deviceBusy: Boolean = false,
    val headTempHigh: Boolean = false,
    val coverOpen: Boolean = false,
    val usbInserted: Boolean = false,
    val printing: Boolean = false,
    val labelNotInstalled: Boolean = false,
    val charging: Boolean = false,
    val printCount: Int = 0,
    val batteryVolts: Float? = null,
    val batteryPercent: Int? = null,
    val rawRegs: ByteArray = ByteArray(4),
) {
    /**
     * Returns the highest-priority blocking hardware error, or `null` if ready to print.
     *
     * Note on [labelRwError]: when third-party no-chip paper is loaded, the T50 Pro firmware
     * sets `labelRwError` until a synthetic `0x5D` (`SET_RFID_DATA`) record is written. Pass
     * [allowNoChipRwError] = `true` when checking status before/during third-party paper setup.
     */
    fun blockingError(
        allowNoChipRwError: Boolean = false,
        completedCopies: Int = 0,
        totalCopies: Int = 1,
    ): PrinterError? = when {
        coverOpen -> PrinterError.CoverOpen
        headTempHigh -> PrinterError.HeadOverheat
        labelEnd || labelNotInstalled -> PrinterError.PaperOut(completedCopies, totalCopies)
        rollNotSeated -> PrinterError.RollNotSeated
        labelModeError -> PrinterError.LabelModeError
        labelRwError && !allowNoChipRwError -> PrinterError.PaperOut(completedCopies, totalCopies)
        else -> null
    }

    val hasLowBatteryWarning: Boolean
        get() = lowBattery || (batteryPercent != null && batteryPercent <= 15)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PrinterStatus) return false
        return bufFull == other.bufFull &&
            labelRwError == other.labelRwError &&
            labelEnd == other.labelEnd &&
            labelModeError == other.labelModeError &&
            rollNotSeated == other.rollNotSeated &&
            ribbonEnd == other.ribbonEnd &&
            lowBattery == other.lowBattery &&
            deviceBusy == other.deviceBusy &&
            headTempHigh == other.headTempHigh &&
            coverOpen == other.coverOpen &&
            usbInserted == other.usbInserted &&
            printing == other.printing &&
            labelNotInstalled == other.labelNotInstalled &&
            charging == other.charging &&
            printCount == other.printCount &&
            batteryVolts == other.batteryVolts &&
            batteryPercent == other.batteryPercent &&
            rawRegs.contentEquals(other.rawRegs)
    }

    override fun hashCode(): Int {
        var result = bufFull.hashCode()
        result = 31 * result + labelRwError.hashCode()
        result = 31 * result + labelEnd.hashCode()
        result = 31 * result + labelModeError.hashCode()
        result = 31 * result + rollNotSeated.hashCode()
        result = 31 * result + ribbonEnd.hashCode()
        result = 31 * result + lowBattery.hashCode()
        result = 31 * result + deviceBusy.hashCode()
        result = 31 * result + headTempHigh.hashCode()
        result = 31 * result + coverOpen.hashCode()
        result = 31 * result + usbInserted.hashCode()
        result = 31 * result + printing.hashCode()
        result = 31 * result + labelNotInstalled.hashCode()
        result = 31 * result + charging.hashCode()
        result = 31 * result + printCount
        result = 31 * result + (batteryVolts?.hashCode() ?: 0)
        result = 31 * result + (batteryPercent ?: 0)
        result = 31 * result + rawRegs.contentHashCode()
        return result
    }

    companion object {
        /**
         * Maps millivolt readings to approximate percentage using the Katasymbol Android app's
         * 1-cell (< 5 V) and 2-cell (>= 5 V) thresholds (`t5080-bt.ts:273-276`).
         */
        fun batteryPercentFromVolts(volts: Float): Int {
            if (!volts.isFinite() || volts <= 0f) return 0
            val (minV, maxV) = if (volts < 5.0f) 3.55f to 4.10f else 6.60f to 8.20f
            return (((volts - minV) / (maxV - minV)) * 100f).roundToInt().coerceIn(0, 100)
        }
    }
}

/**
 * Hardware calibration parameters isolated in one configuration struct so first-run real-device
 * validation on CN Supvan T50 Pro firmware can tweak orientation or timing without touching protocol logic.
 *
 * Defaults match the cross-verified open-source drivers (`heeen/supvan-cups`,
 * `khromov/supvan-katasymbol-printer-web-ui`, `louisalexander/labelibre`).
 */
data class SupvanHardwareTuning(
    /**
     * Mirror pixels horizontally across the printhead.
     * Both `louisalexander/labelibre` (`mirror=True`) and `khromov/supvan-katasymbol-printer-web-ui`
     * (`rotate(-90)` on portrait raster) place head dot 0 at the right edge of the label.
     * Toggle to `false` if a CN firmware batch prints horizontally mirrored.
     */
    val mirrorAcrossHead: Boolean = true,
    /** Physical printhead width in dots (T50 Pro = 48 mm * 8 dots/mm = 384 dots). */
    val headWidthDots: Int = LabelPaperSpec.T50_HEAD_WIDTH_DOTS,
    /** Maximum single write fragment size; vendor Android app uses 128 B (`SPP_CHUNK = 128`). */
    val maxWriteFragmentBytes: Int = 128,
    /** Inter-fragment pacing delay in milliseconds (`SPP_CHUNK_DELAY = 10 ms`). */
    val interFragmentDelayMs: Long = 10L,
    /** Delay between final data frame of a block and `CMD_BUF_FULL` (`20 ms` in Android app). */
    val preBufFullDelayMs: Long = 20L,
    /** Max 4096-byte print buffers grouped into a single LZMA block (`MAX_GROUP_BUFFERS = 4`). */
    val maxBuffersPerLzmaBlock: Int = 4,
    /** Send synthetic 80-byte `0x5D` (`SET_RFID_DATA`) record when no RFID chip is detected. */
    val provisionSyntheticRfidOnNoChip: Boolean = true,
    /** Command reply timeout in milliseconds (4 s matches vendor BLE poll budget 200 × 20 ms). */
    val commandTimeoutMs: Long = 4_000L,
    /** Status poll interval during job start/finish in milliseconds (100 ms in Android app). */
    val statusPollIntervalMs: Long = 100L,
    /** Buffer drain poll interval in milliseconds (20 ms in Android app). */
    val bufferPollIntervalMs: Long = 20L,
    /** Maximum time to wait for a single page to finish printing. */
    val pageCompletionTimeoutMs: Long = 20_000L,
    /** Optional fixed feed speed override (null = auto from vendor density table). */
    val fixedSpeedOverride: Int? = null,
)

/**
 * Configuration for one print job.
 */
data class PrintJobConfig(
    val paperSpec: LabelPaperSpec,
    /** User density level mapped to Supvan hardware trim `0..15` (default 8 = balanced crispness). */
    val density: Int = DEFAULT_DENSITY,
    val copies: Int = 1,
    /** Top margin in dots written to buffer header `[8..9]` (`DEFAULT_MARGIN_DOTS = 8` = 1 mm). */
    val marginTopDots: Int = DEFAULT_MARGIN_DOTS,
    /** Bottom margin in dots written to buffer header `[10..11]`. */
    val marginBottomDots: Int = DEFAULT_MARGIN_DOTS,
    /** True when the loaded roll has no RFID chip (allows `labelRwError` + triggers `0x5D` setup). */
    val noChipPaperMode: Boolean = false,
    /**
     * Fine horizontal alignment offset in 203 DPI dots (`4 dots = 0.5 mm`, range `-32..+32 dots`)
     * applied by protocols with [PrinterCapabilities.supportsHorizontalOffset] (e.g. Marklife P50S).
     */
    val horizontalOffsetDots: Int = 0,
    val tuning: SupvanHardwareTuning = SupvanHardwareTuning(),
) {
    init {
        require(density in 0..MAX_DENSITY) { "density=$density outside 0..$MAX_DENSITY" }
        require(copies in 1..MAX_COPIES) { "copies=$copies outside 1..$MAX_COPIES" }
        require(marginTopDots in 0..900) { "marginTopDots=$marginTopDots outside 0..900" }
        require(marginBottomDots in 0..900) { "marginBottomDots=$marginBottomDots outside 0..900" }
        require(horizontalOffsetDots in -MAX_HORIZONTAL_OFFSET_DOTS..MAX_HORIZONTAL_OFFSET_DOTS) {
            "horizontalOffsetDots=$horizontalOffsetDots outside -$MAX_HORIZONTAL_OFFSET_DOTS..$MAX_HORIZONTAL_OFFSET_DOTS"
        }
    }

    companion object {
        const val DEFAULT_DENSITY = 8
        const val MAX_DENSITY = 15
        const val MAX_COPIES = 20
        const val DEFAULT_MARGIN_DOTS = 8
        const val HORIZONTAL_OFFSET_STEP_DOTS = 4 // 0.5 mm at 203 DPI
        const val MAX_HORIZONTAL_OFFSET_DOTS = 32 // ±4.0 mm at 203 DPI

        /** Maps a 1..4 user UI density preset to Supvan's 0..15 hardware `nodu` trim. */
        fun hardwareDensityForPreset(preset: Int): Int = when (preset.coerceIn(1, 4)) {
            1 -> 4
            2 -> 8
            3 -> 11
            else -> 14
        }

        /** Maps Supvan's 0..15 hardware trim back to the nearest 1..4 UI preset. */
        fun presetForHardwareDensity(density: Int): Int = when {
            density <= 5 -> 1
            density <= 9 -> 2
            density <= 12 -> 3
            else -> 4
        }
    }
}

/**
 * Lifecycle phase of a label print operation.
 */
enum class PrintPhase {
    IDLE,
    CONNECTING,
    QUERYING_STATUS,
    QUERYING_MEDIA,
    PROVISIONING_MEDIA,
    RENDERING,
    TRANSMITTING,
    PRINTING,
    COMPLETED,
    CANCELLED,
    ERROR,
}

/**
 * Structured progress update emitted by [LabelPrinterProtocol.printBitmap].
 */
data class PrintProgress(
    val phase: PrintPhase,
    val currentCopy: Int = 0,
    val totalCopies: Int = 1,
    val completedCopies: Int = 0,
    val sentBlocks: Int = 0,
    val totalBlocks: Int = 0,
)

/**
 * Structured domain error taxonomy for label printing.
 */
sealed class PrinterError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    data object CoverOpen : PrinterError("Printer cover is open")
    data class PaperOut(val completedCopies: Int = 0, val totalCopies: Int = 1) :
        PrinterError("Label paper out or not installed ($completedCopies/$totalCopies)")
    data object RollNotSeated : PrinterError("Label roll is not seated or aligned")
    data object LabelModeError : PrinterError("Label type not recognized")
    data object HeadOverheat : PrinterError("Printhead temperature is too high")
    data object LowBatteryBlocked : PrinterError("Printer battery too low to print")
    data object Busy : PrinterError("Printer is busy")
    data object ExtractionInProgress : PrinterError("Coffee extraction in progress; printer Bluetooth paused")
    data object PermissionRequired : PrinterError("Bluetooth permissions required")
    data object BluetoothDisabled : PrinterError("Bluetooth is disabled")
    data object DeviceNotFound : PrinterError("No compatible label printer found")
    data object Cancelled : PrinterError("Print job cancelled")
    data class Disconnected(val detail: String = "Connection lost") : PrinterError(detail)
    data class Timeout(val stage: String) : PrinterError("Printer timed out during $stage")
    data class ProtocolRejected(val detail: String) : PrinterError(detail)
    data class CompressionOverflow(val bytes: Int) :
        PrinterError("Compressed print buffer ($bytes B) exceeds 4096 B printer receive buffer")
}
