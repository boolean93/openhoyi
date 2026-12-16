package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.printer.LabelPaperSpec
import io.openhoyi.printer.LabelPaperType
import io.openhoyi.printer.PrintJobConfig
import io.openhoyi.printer.TransportKind
import io.openhoyi.printer.supvan.SupvanMediaCatalog

internal data class LabelPrinterSettings(
    val boundAddress: String? = null,
    val boundName: String? = null,
    val boundModelHint: String? = null,
    val preferredTransport: TransportKind? = null,
    /** User-facing density preset `1..4` (maps via [PrintJobConfig.hardwareDensityForPreset]). */
    val densityPreset: Int = 2,
    val lastManualSpec: LabelPaperSpec = SupvanMediaCatalog.SPEC_40x30,
    val includeFlavor: Boolean = true,
    val includeQr: Boolean = true,
    val includeAiReview: Boolean = true,
) {
    val isBound: Boolean get() = !boundAddress.isNullOrBlank()
    val hardwareDensity: Int get() = PrintJobConfig.hardwareDensityForPreset(densityPreset)
}

/**
 * Persistent preferences for the Supvan T50 Pro label printer, stored separately from
 * coffee machine / scale `"devices"` preferences so auto-connect never sees or touches it.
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
        return LabelPrinterSettings(
            boundAddress = storage.read(KEY_ADDRESS)?.trim()?.takeIf(String::isNotBlank),
            boundName = storage.read(KEY_NAME)?.trim()?.takeIf(String::isNotBlank),
            boundModelHint = storage.read(KEY_MODEL)?.trim()?.takeIf(String::isNotBlank),
            preferredTransport = TransportKind.fromKey(storage.read(KEY_TRANSPORT)),
            densityPreset = (storage.read(KEY_DENSITY_PRESET)?.toIntOrNull() ?: 2).coerceIn(1, 4),
            lastManualSpec = manualSpec,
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
            KEY_DENSITY_PRESET to settings.densityPreset.coerceIn(1, 4).toString(),
            KEY_MANUAL_WIDTH_MM to settings.lastManualSpec.widthMm.toString(),
            KEY_MANUAL_HEIGHT_MM to settings.lastManualSpec.heightMm.toString(),
            KEY_MANUAL_TYPE to settings.lastManualSpec.type.wireCode.toString(),
            KEY_INCLUDE_FLAVOR to settings.includeFlavor.toString(),
            KEY_INCLUDE_QR to settings.includeQr.toString(),
            KEY_INCLUDE_AI to settings.includeAiReview.toString(),
        ),
    )

    fun bindDevice(address: String, name: String, modelHint: String, transport: TransportKind): Boolean =
        save(
            current().copy(
                boundAddress = address,
                boundName = name,
                boundModelHint = modelHint,
                preferredTransport = transport,
            ),
        )

    fun unbindDevice(): Boolean =
        save(
            current().copy(
                boundAddress = null,
                boundName = null,
                boundModelHint = null,
                preferredTransport = null,
            ),
        )

    companion object {
        private const val PREFS_NAME = "label_printer_preferences"
        private const val KEY_ADDRESS = "bound_address"
        private const val KEY_NAME = "bound_name"
        private const val KEY_MODEL = "bound_model"
        private const val KEY_TRANSPORT = "preferred_transport"
        private const val KEY_DENSITY_PRESET = "density_preset"
        private const val KEY_MANUAL_WIDTH_MM = "manual_width_mm"
        private const val KEY_MANUAL_HEIGHT_MM = "manual_height_mm"
        private const val KEY_MANUAL_TYPE = "manual_type"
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
