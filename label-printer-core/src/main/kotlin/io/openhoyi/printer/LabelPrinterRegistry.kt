package io.openhoyi.printer

import io.openhoyi.printer.marklife.MarklifeP50Codec
import io.openhoyi.printer.marklife.MarklifeP50Protocol
import io.openhoyi.printer.supvan.SupvanMediaCatalog
import io.openhoyi.printer.supvan.SupvanT50Protocol
import java.util.Locale

/**
 * Result of classifying a Bluetooth advertisement or bonded device into a supported label printer family.
 */
data class IdentifiedLabelPrinter(
    val family: LabelPrinterFamily,
    val modelHint: String,
)

/**
 * Unified multi-brand registry for label printer advertisement classification, GATT profile routing,
 * and protocol capability lookup.
 *
 * Isolates overlapping `0000FF00` BLE service UUIDs between Supvan (`FF02` write / `FF01` notify)
 * and Marklife P50S (`FF02` write / optional `FF03` notify).
 */
object LabelPrinterRegistry {
    const val CCCD_UUID = SupvanMediaCatalog.CCCD_UUID
    const val CLASSIC_SPP_UUID = SupvanMediaCatalog.CLASSIC_SPP_UUID

    private val SUPVAN_EXCLUSIVE_SERVICE_UUIDS: Set<String> = setOf(
        SupvanMediaCatalog.PRIMARY_BLE_SERVICE_UUID.lowercase(Locale.ROOT),
        "0000a002-0000-1000-8000-00805f9b34fb",
    )

    private val SUPVAN_FALLBACK_SERVICE_UUIDS: Set<String> = setOf(
        "000018f0-0000-1000-8000-00805f9b34fb",
        "0000fee7-0000-1000-8000-00805f9b34fb",
    )

    private val MARKLIFE_NAME_PREFIXES: List<String> = listOf(
        "marklife",
        "p50",
        "printer",
    )

    val SUPVAN_GATT_PROFILES: List<PrinterBleGattProfile> = SupvanMediaCatalog.BLE_GATT_PROFILES.map { p ->
        PrinterBleGattProfile(
            name = p.name,
            family = LabelPrinterFamily.SUPVAN_T50,
            serviceUuid = p.serviceUuid,
            writeCharUuid = p.writeCharUuid,
            notifyCharUuid = p.notifyCharUuid,
            secondaryNotifyCharUuid = p.secondaryNotifyCharUuid,
            notifyOptional = false,
        )
    }

    val MARKLIFE_GATT_PROFILES: List<PrinterBleGattProfile> = listOf(
        PrinterBleGattProfile(
            name = "FF00 (Marklife P50S)",
            family = LabelPrinterFamily.MARKLIFE_P50S,
            serviceUuid = MarklifeP50Codec.BLE_SERVICE_UUID,
            writeCharUuid = MarklifeP50Codec.BLE_WRITE_CHAR_UUID,
            notifyCharUuid = MarklifeP50Codec.BLE_NOTIFY_CHAR_UUID,
            notifyOptional = true,
        ),
    )

    /**
     * Returns ordered GATT profiles to match when connecting to [targetFamily],
     * or all profiles when [targetFamily] is `null` (auto-detect).
     *
     * Note on auto-detect ordering for shared `FF00` service:
     * 1. Supvan exclusive services (`E0FF`, `A002`)
     * 2. Marklife `FF00` (`FF02` + required `FF03`)
     * 3. Supvan `FF00` (`FF02` + required `FF01`)
     * 4. Supvan fallback services (`18F0`, `FEE7`)
     * 5. Marklife `FF00` degraded (`FF02` only, no `FF03`/`FF01`)
     */
    fun gattProfilesFor(targetFamily: LabelPrinterFamily?): List<PrinterBleGattProfile> = when (targetFamily) {
        LabelPrinterFamily.SUPVAN_T50 -> SUPVAN_GATT_PROFILES
        LabelPrinterFamily.MARKLIFE_P50S -> MARKLIFE_GATT_PROFILES
        null -> buildList {
            addAll(SUPVAN_GATT_PROFILES.filter { it.serviceUuid.lowercase(Locale.ROOT) in SUPVAN_EXCLUSIVE_SERVICE_UUIDS })
            add(
                PrinterBleGattProfile(
                    name = "FF00 (Marklife P50S FF03)",
                    family = LabelPrinterFamily.MARKLIFE_P50S,
                    serviceUuid = MarklifeP50Codec.BLE_SERVICE_UUID,
                    writeCharUuid = MarklifeP50Codec.BLE_WRITE_CHAR_UUID,
                    notifyCharUuid = MarklifeP50Codec.BLE_NOTIFY_CHAR_UUID,
                    notifyOptional = false,
                ),
            )
            addAll(SUPVAN_GATT_PROFILES.filter { it.serviceUuid.equals(MarklifeP50Codec.BLE_SERVICE_UUID, ignoreCase = true) })
            addAll(SUPVAN_GATT_PROFILES.filter { it.serviceUuid.lowercase(Locale.ROOT) in SUPVAN_FALLBACK_SERVICE_UUIDS })
            addAll(MARKLIFE_GATT_PROFILES)
        }
    }

    fun capabilitiesFor(family: LabelPrinterFamily): PrinterCapabilities = when (family) {
        LabelPrinterFamily.SUPVAN_T50 -> SupvanT50Protocol.CAPABILITIES
        LabelPrinterFamily.MARKLIFE_P50S -> MarklifeP50Protocol.CAPABILITIES
    }

    /**
     * Returns `true` if [advertisedName] matches a known Marklife / Ningyou P50S advertisement prefix
     * (`P50`, `Marklife`, `Printer`) without colliding with Supvan prefixes.
     */
    fun isMarklifeP50Name(advertisedName: String?): Boolean {
        val normalized = advertisedName?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return false
        if (SupvanMediaCatalog.identifyModel(normalized) != null) return false
        return MARKLIFE_NAME_PREFIXES.any { normalized.startsWith(it) }
    }

    /**
     * Classifies a Bluetooth candidate from its advertised name, MAC address, and advertised service UUIDs.
     *
     * Priority:
     * 1. Explicit Supvan name / `T0dd` firmware serial / Supvan MAC OUI / Supvan-exclusive services (`E0FF`, `A002`).
     * 2. Explicit Marklife P50S name prefix (`P50`, `Marklife`, `Printer`).
     * 3. Supvan fallback services (`18F0`, `FEE7`).
     * 4. Shared `FF00` service without a recognized brand name defaults to Marklife P50S only if not Supvan OUI
     *    (actual GATT discovery resolves `FF03` vs `FF01` unambiguously).
     */
    fun identifyFromAdvertisement(
        advertisedName: String?,
        address: String? = null,
        serviceUuids: List<String> = emptyList(),
    ): IdentifiedLabelPrinter? {
        val lowerUuids = serviceUuids.map { it.lowercase(Locale.ROOT) }
        val supvanModel = SupvanMediaCatalog.identifyModel(advertisedName)
        if (supvanModel != null) {
            return IdentifiedLabelPrinter(LabelPrinterFamily.SUPVAN_T50, supvanModel)
        }

        val trimmedUpper = advertisedName?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val isSupvanSerial = trimmedUpper.length >= 6 &&
            trimmedUpper.startsWith("T0") &&
            trimmedUpper[2].isDigit() &&
            trimmedUpper[3].isDigit()
        val isSupvanOui = address != null &&
            address.uppercase(Locale.ROOT).startsWith(SupvanMediaCatalog.SUPVAN_MAC_OUI_PREFIX)
        val hasSupvanExclusiveSvc = lowerUuids.any { it in SUPVAN_EXCLUSIVE_SERVICE_UUIDS }
        if (isSupvanSerial || isSupvanOui || hasSupvanExclusiveSvc) {
            return IdentifiedLabelPrinter(LabelPrinterFamily.SUPVAN_T50, "T50 Pro")
        }

        if (isMarklifeP50Name(advertisedName)) {
            return IdentifiedLabelPrinter(LabelPrinterFamily.MARKLIFE_P50S, MarklifeP50Protocol.DEFAULT_MODEL_HINT)
        }

        if (lowerUuids.any { it in SUPVAN_FALLBACK_SERVICE_UUIDS }) {
            return IdentifiedLabelPrinter(LabelPrinterFamily.SUPVAN_T50, "T50 Pro")
        }

        if (lowerUuids.any { it == MarklifeP50Codec.BLE_SERVICE_UUID.lowercase(Locale.ROOT) }) {
            return IdentifiedLabelPrinter(LabelPrinterFamily.MARKLIFE_P50S, MarklifeP50Protocol.DEFAULT_MODEL_HINT)
        }

        return null
    }

    /**
     * Infers the protocol family from a persisted model hint or device name (used for backward-compatible
     * preference migration when `bound_protocol_id` is absent).
     */
    fun inferFamilyFromHint(hintOrName: String?): LabelPrinterFamily? {
        val text = hintOrName?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        if (SupvanMediaCatalog.identifyModel(text) != null) return LabelPrinterFamily.SUPVAN_T50
        if (text.contains("marklife") || text.contains("p50s") || text.contains("凝优") || text.startsWith("p50")) {
            return LabelPrinterFamily.MARKLIFE_P50S
        }
        if (text.startsWith("t0") && text.length >= 4 && text[2].isDigit() && text[3].isDigit()) {
            return LabelPrinterFamily.SUPVAN_T50
        }
        return null
    }
}
