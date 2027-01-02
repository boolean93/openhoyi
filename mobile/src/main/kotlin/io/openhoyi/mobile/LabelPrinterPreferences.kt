package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.LabelPrinterFamily
import io.openhoyi.printer.LabelPrinterRegistry
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog

internal data class LabelPrinterSettings(
    val boundAddress: String? = null,
    val boundName: String? = null,
    val boundModelHint: String? = null,
    val preferredTransport: TransportKind? = null,
    /** Persisted protocol ID (`supvan-t50-7e5a` or `marklife-p50s-ble`); null falls back to inference / Supvan. */
    val boundProtocolId: String? = null,
    /** User-facing density preset `1..4` (maps via [PrintJobConfig.hardwareDensityForPreset]). */
    val densityPreset: Int = 2,
    val lastManualSpec: LabelPaperSpec = SupvanMediaCatalog.SPEC_40x30,
    /** Fine horizontal alignment offset in 203 DPI dots (`-32..+32`, step `4` = `0.5 mm`). */
    val horizontalOffsetDots: Int = 0,
    val includeFlavor: Boolean = true,
    val includeQr: Boolean = true,
    val includeAiReview: Boolean = true,
) {
    val isBound: Boolean get() = !boundAddress.isNullOrBlank()
    val hardwareDensity: Int get() = PrintJobConfig.hardwareDensityForPreset(densityPreset)
    val resolvedFamily: LabelPrinterFamily
        get() = LabelPrinterFamily.fromProtocolId(boundProtocolId)
            ?: LabelPrinterRegistry.inferFamilyFromHint(boundModelHint)
            ?: LabelPrinterRegistry.inferFamilyFromHint(boundName)
            ?: LabelPrinterFamily.SUPVAN_T50
    val horizontalOffsetMm: Float
        get() = horizontalOffsetDots / LabelPaperSpec.DOTS_PER_MM.toFloat()
}

/**
 * Persistent preferences for thermal label printers (Supvan T50 series & Marklife P50S), stored
 * separately from coffee machine / scale `"devices"` preferences so auto-connect never sees or touches it.
 */
internal class LabelPrinterPreferences(private val storage: Storage) {
    interface Storage {
        fun read(key: String): String?
        fun write(values: Map<String, String?>): Boolean
    }

    fun current(): LabelPrinterSettings {
        val widthMm = storage.read(KEY_MANUAL_WIDTH_MM)?.toIntOrNull()
        val heightMm = storage.read(KEY_MANUAL_HEIGHT_MM)?.toIntOrNull()
        val paperTypeCode = storage.read(KEY_MANUAL_TYPE)?.toIntOrNull()
        val manualSpec = if (widthMm != null && heightMm != null) {
            SupvanMediaCatalog.customSpec(
                widthMm = widthMm,
                heightMm = heightMm,
                type = LabelPaperType.fromWireCode(paperTypeCode ?: LabelPaperType.DIE_CUT.wireCode),
            )
        } else {
            SupvanMediaCatalog.SPEC_40x30
        }
        val rawOffset = storage.read(KEY_HORIZONTAL_OFFSET_DOTS)?.toIntOrNull() ?: 0
        val clampedOffset = rawOffset.coerceIn(
            -PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS,
            PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS,
        )
        return LabelPrinterSettings(
            boundAddress = storage.read(KEY_ADDRESS)?.trim()?.takeIf(String::isNotBlank),
            boundName = storage.read(KEY_NAME)?.trim()?.takeIf(String::isNotBlank),
            boundModelHint = storage.read(KEY_MODEL)?.trim()?.takeIf(String::isNotBlank),
            preferredTransport = TransportKind.fromKey(storage.read(KEY_TRANSPORT)),
            boundProtocolId = storage.read(KEY_PROTOCOL_ID)?.trim()?.takeIf(String::isNotBlank),
            densityPreset = (storage.read(KEY_DENSITY_PRESET)?.toIntOrNull() ?: 2).coerceIn(1, 4),
            lastManualSpec = manualSpec,
            horizontalOffsetDots = clampedOffset,
            includeFlavor = storage.read(KEY_INCLUDE_FLAVOR)?.let { it != "false" } ?: true,
            includeQr = storage.read(KEY_INCLUDE_QR)?.let { it != "false" } ?: true,
            includeAiReview = storage.read(KEY_INCLUDE_AI)?.let { it != "false" } ?: true,
        )
    }

    fun save(settings: LabelPrinterSettings): Boolean = storage.write(
        mapOf(
            KEY_ADDRESS to settings.boundAddress?.trim()?.takeIf(String::isNotBlank),
            KEY_NAME to settings.boundName?.trim()?.takeIf(String::isNotBlank),
            KEY_MODEL to settings.boundModelHint?.trim()?.takeIf(String::isNotBlank),
            KEY_TRANSPORT to settings.preferredTransport?.key,
            KEY_PROTOCOL_ID to settings.boundProtocolId?.trim()?.takeIf(String::isNotBlank),
            KEY_DENSITY_PRESET to settings.densityPreset.coerceIn(1, 4).toString(),
            KEY_MANUAL_WIDTH_MM to settings.lastManualSpec.widthMm.toString(),
            KEY_MANUAL_HEIGHT_MM to settings.lastManualSpec.heightMm.toString(),
            KEY_MANUAL_TYPE to settings.lastManualSpec.type.wireCode.toString(),
            KEY_HORIZONTAL_OFFSET_DOTS to settings.horizontalOffsetDots.coerceIn(
                -PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS,
                PrintJobConfig.MAX_HORIZONTAL_OFFSET_DOTS,
            ).toString(),
            KEY_INCLUDE_FLAVOR to settings.includeFlavor.toString(),
            KEY_INCLUDE_QR to settings.includeQr.toString(),
            KEY_INCLUDE_AI to settings.includeAiReview.toString(),
        ),
    )

    fun bindDevice(
        address: String,
        name: String,
        modelHint: String,
        transport: TransportKind,
        protocolId: String? = null,
    ): Boolean {
        val resolvedProtocol = LabelPrinterFamily.fromProtocolId(protocolId)?.protocolId
            ?: LabelPrinterRegistry.inferFamilyFromHint(modelHint)?.protocolId
            ?: LabelPrinterRegistry.inferFamilyFromHint(name)?.protocolId
            ?: LabelPrinterFamily.SUPVAN_T50.protocolId
        return save(
            current().copy(
                boundAddress = address,
                boundName = name,
                boundModelHint = modelHint,
                preferredTransport = transport,
                boundProtocolId = resolvedProtocol,
            ),
        )
    }

    fun unbindDevice(): Boolean =
        save(
            current().copy(
                boundAddress = null,
                boundName = null,
                boundModelHint = null,
                preferredTransport = null,
                boundProtocolId = null,
            ),
        )

    companion object {
        const val PREFS_NAME = "label_printer_preferences"
        private const val KEY_ADDRESS = "bound_address"
        private const val KEY_NAME = "bound_name"
        private const val KEY_MODEL = "bound_model"
        private const val KEY_TRANSPORT = "preferred_transport"
        private const val KEY_PROTOCOL_ID = "bound_protocol_id"
        private const val KEY_DENSITY_PRESET = "density_preset"
        private const val KEY_MANUAL_WIDTH_MM = "manual_width_mm"
        private const val KEY_MANUAL_HEIGHT_MM = "manual_height_mm"
        private const val KEY_MANUAL_TYPE = "manual_type"
        private const val KEY_HORIZONTAL_OFFSET_DOTS = "horizontal_offset_dots"
        private const val KEY_INCLUDE_FLAVOR = "include_flavor"
        private const val KEY_INCLUDE_QR = "include_qr"
        private const val KEY_INCLUDE_AI = "include_ai"

        fun from(context: Context): LabelPrinterPreferences {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return LabelPrinterPreferences(object : Storage {
                override fun read(key: String): String? = prefs.getString(key, null)
                override fun write(values: Map<String, String?>): Boolean {
                    val editor = prefs.edit()
                    values.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putString(k, v) }
                    return editor.commit()
                }
            })
        }
    }
}
