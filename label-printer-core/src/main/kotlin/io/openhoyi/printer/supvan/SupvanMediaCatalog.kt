package io.openhoyi.printer.supvan

import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import java.util.Locale

/**
 * Known Supvan BLE GATT service & characteristic UUID profile.
 *
 * Ordered by priority from `khromov/supvan-katasymbol-printer-web-ui/src/lib/printer/ble.ts`
 * and `heeen/supvan-cups/crates/supvan-proto/src/ble.rs` (derived from `BLEUtils.java`):
 * 1. `0000e0ff-3c17-d293-8e48-14fe2e4da212` -> Write `ffe9`, Notify `ffe1` (optional `ffea`) — primary T50/T50 Pro/T80
 * 2. `0000a002-...` -> Write `c302`, Notify `c305`
 * 3. `0000ff00-...` -> Write `ff02`, Notify `ff01`
 * 4. `000018f0-...` -> Write `2af1`, Notify `2af0` (iOS SFBLEManager fallback)
 * 5. `0000fee7-...` -> Write/Notify `fec1` (generic service, tried last)
 */
data class SupvanBleGattProfile(
    val name: String,
    val serviceUuid: String,
    val writeCharUuid: String,
    val notifyCharUuid: String,
    val secondaryNotifyCharUuid: String? = null,
)

/**
 * Supvan T50 Pro media catalog, device discovery signatures, and GATT/RFCOMM UUID registry.
 *
 * Advertised Bluetooth name prefixes transcribed from `heeen/supvan-cups/data/models.toml`
 * (which itself transcribes `DeviceConstants.java` from the Katasymbol app).
 */
object SupvanMediaCatalog {
    const val CLASSIC_SPP_UUID = "00001101-0000-1000-8000-00805f9b34fb"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    const val PRIMARY_BLE_SERVICE_UUID = "0000e0ff-3c17-d293-8e48-14fe2e4da212"
    const val SUPVAN_MAC_OUI_PREFIX = "A4:93:40"

    val BLE_GATT_PROFILES: List<SupvanBleGattProfile> = listOf(
        SupvanBleGattProfile(
            name = "E0FF (T50/T80)",
            serviceUuid = PRIMARY_BLE_SERVICE_UUID,
            writeCharUuid = "0000ffe9-0000-1000-8000-00805f9b34fb",
            notifyCharUuid = "0000ffe1-0000-1000-8000-00805f9b34fb",
            secondaryNotifyCharUuid = "0000ffea-0000-1000-8000-00805f9b34fb",
        ),
        SupvanBleGattProfile(
            name = "A002",
            serviceUuid = "0000a002-0000-1000-8000-00805f9b34fb",
            writeCharUuid = "0000c302-0000-1000-8000-00805f9b34fb",
            notifyCharUuid = "0000c305-0000-1000-8000-00805f9b34fb",
        ),
        SupvanBleGattProfile(
            name = "FF00",
            serviceUuid = "0000ff00-0000-1000-8000-00805f9b34fb",
            writeCharUuid = "0000ff02-0000-1000-8000-00805f9b34fb",
            notifyCharUuid = "0000ff01-0000-1000-8000-00805f9b34fb",
        ),
        SupvanBleGattProfile(
            name = "18F0",
            serviceUuid = "000018f0-0000-1000-8000-00805f9b34fb",
            writeCharUuid = "00002af1-0000-1000-8000-00805f9b34fb",
            notifyCharUuid = "00002af0-0000-1000-8000-00805f9b34fb",
        ),
        SupvanBleGattProfile(
            name = "FEE7",
            serviceUuid = "0000fee7-0000-1000-8000-00805f9b34fb",
            writeCharUuid = "0000fec1-0000-1000-8000-00805f9b34fb",
            notifyCharUuid = "0000fec1-0000-1000-8000-00805f9b34fb",
        ),
    )

    /** Standard presets for T50 Pro (also used as manual fallback specs for third-party no-chip rolls). */
    val SPEC_40x30 = LabelPaperSpec("40x30", widthMm = 40, heightMm = 30, gapMm = 3, type = LabelPaperType.DIE_CUT)
    val SPEC_50x30 = LabelPaperSpec("50x30", widthMm = 50, heightMm = 30, gapMm = 3, type = LabelPaperType.DIE_CUT)
    val SPEC_40x60 = LabelPaperSpec("40x60", widthMm = 40, heightMm = 60, gapMm = 3, type = LabelPaperType.DIE_CUT)
    val SPEC_50x80 = LabelPaperSpec("50x80", widthMm = 50, heightMm = 80, gapMm = 3, type = LabelPaperType.DIE_CUT)
    val SPEC_30x20 = LabelPaperSpec("30x20", widthMm = 30, heightMm = 20, gapMm = 3, type = LabelPaperType.DIE_CUT)
    val SPEC_48x70 = LabelPaperSpec("48x70", widthMm = 48, heightMm = 70, gapMm = 3, type = LabelPaperType.DIE_CUT)
    val SPEC_50x30_CONTINUOUS = LabelPaperSpec("50x30-cont", widthMm = 50, heightMm = 30, gapMm = 0, type = LabelPaperType.CONTINUOUS)

    val PRESETS: List<LabelPaperSpec> = listOf(
        SPEC_40x30,
        SPEC_50x30,
        SPEC_40x60,
        SPEC_50x80,
        SPEC_30x20,
        SPEC_48x70,
        SPEC_50x30_CONTINUOUS,
    )

    fun presetById(id: String?): LabelPaperSpec? = PRESETS.firstOrNull { it.id == id }

    fun customSpec(
        widthMm: Int,
        heightMm: Int,
        type: LabelPaperType = LabelPaperType.DIE_CUT,
    ): LabelPaperSpec {
        val w = widthMm.coerceIn(LabelPaperSpec.MIN_WIDTH_MM, LabelPaperSpec.MAX_WIDTH_MM)
        val h = heightMm.coerceIn(LabelPaperSpec.MIN_HEIGHT_MM, LabelPaperSpec.MAX_HEIGHT_MM)
        val gap = if (type == LabelPaperType.CONTINUOUS) 0 else 3
        return LabelPaperSpec(
            id = "custom-${w}x${h}-${type.wireCode}",
            widthMm = w,
            heightMm = h,
            gapMm = gap,
            type = type,
        )
    }

    /**
     * Exact Bluetooth advertised-name prefixes for T50-family printers (`heeen/supvan-cups/data/models.toml`).
     * Sorted longest-prefix-first for unambiguous matching.
     */
    private val MODEL_PREFIXES: List<Pair<String, String>> = listOf(
        // T50 Pro (CN domestic & global)
        "t0046a" to "T50 Pro", "t0100a" to "T50 Pro", "t0112a" to "T50 Pro", "t0113a" to "T50 Pro",
        "t0145b" to "T50 Pro", "t0149b" to "T50 Pro", "t0150b" to "T50 Pro", "t0151b" to "T50 Pro",
        "t0152b" to "T50 Pro", "t0159b" to "T50 Pro", "t0160b" to "T50 Pro",
        "t0200" to "T50 Pro", "t0201" to "T50 Pro", "t0202" to "T50 Pro",
        // T50M Pro (Katasymbol overseas counterpart)
        "t0096a" to "T50M Pro", "t0117a" to "T50M Pro", "t0118a" to "T50M Pro", "t0129a" to "T50M Pro",
        "t0147b" to "T50M Pro", "t0148b" to "T50M Pro", "t0162b" to "T50M Pro", "t0163b" to "T50M Pro",
        "t0170b" to "T50M Pro", "t0178b" to "T50M Pro", "t0211b" to "T50M Pro", "t0212b" to "T50M Pro",
        "t0213b" to "T50M Pro", "t0205" to "T50M Pro",
        // T50 Plus / T50M Plus / T50M / T50A / T50S / T50 Max
        "t0013b" to "T50 Plus", "t0020b" to "T50 Plus",
        "t0021b" to "T50M Plus", "t0102b" to "T50M Plus", "t0103b" to "T50M Plus", "t0116b" to "T50M Plus",
        "t0021a" to "T50M", "t0022a" to "T50M", "t0104a" to "T50M", "t50m" to "T50M",
        "t0013a" to "T50A", "t0020a" to "T50A", "t0121a" to "T50A", "t50a" to "T50A",
        "t0099a" to "T50S", "t50s" to "T50S",
        "t0192" to "T50 Max", "t0204" to "T50 Max",
        // Marketing names
        "t50 pro" to "T50 Pro", "t50m pro" to "T50M Pro", "t50 plus" to "T50 Plus", "t50" to "T50",
    ).sortedByDescending { it.first.length }

    /**
     * Resolves a human-friendly model name from a Bluetooth advertised name or `RD_DEV_NAME` serial,
     * or returns `null` if the name does not match a known Supvan T50-family printer.
     */
    fun identifyModel(advertisedName: String?): String? {
        val normalized = advertisedName?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        for ((prefix, model) in MODEL_PREFIXES) {
            if (normalized.startsWith(prefix)) return model
        }
        if (normalized.contains("supvan") || normalized.contains("katasymbol")) {
            return "Supvan T50"
        }
        return null
    }

    /**
     * Returns `true` if the advertised name, service UUID list, or MAC OUI matches a Supvan T50 candidate.
     *
     * Note: T50 Pro may omit service UUIDs from its BLE advertisement packet (confirmed in
     * `khromov/supvan-katasymbol-printer-web-ui/src/lib/printer/ble.ts`), so name/OUI matching
     * is required alongside `0xE0FF` service matching.
     */
    fun isCandidateSupvanPrinter(
        advertisedName: String?,
        address: String? = null,
        serviceUuids: List<String> = emptyList(),
    ): Boolean {
        if (identifyModel(advertisedName) != null) return true
        val trimmed = advertisedName?.trim()?.uppercase(Locale.ROOT).orEmpty()
        // Firmware serial pattern e.g. T0148B2507018663 / T0117A2410211517
        if (trimmed.length >= 6 && trimmed.startsWith("T0") && trimmed[2].isDigit() && trimmed[3].isDigit()) {
            return true
        }
        val knownServices = BLE_GATT_PROFILES.map { it.serviceUuid.lowercase(Locale.ROOT) }.toSet()
        if (serviceUuids.any { it.lowercase(Locale.ROOT) in knownServices }) return true
        if (address != null && address.uppercase(Locale.ROOT).startsWith(SUPVAN_MAC_OUI_PREFIX)) {
            return true
        }
        return false
    }

    fun matchGattProfile(serviceUuid: String): SupvanBleGattProfile? {
        val lower = serviceUuid.lowercase(Locale.ROOT)
        return BLE_GATT_PROFILES.firstOrNull { it.serviceUuid.equals(lower, ignoreCase = true) }
    }
}
