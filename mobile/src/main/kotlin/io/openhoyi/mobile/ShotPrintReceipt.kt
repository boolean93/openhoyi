package io.openhoyi.mobile

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

internal enum class ThermalPaperSpec(
    val key: String,
    val rollWidthMm: Int,
    val printableDots: Int,
    val canvasWidthPx: Int,
    val canvasHeightPx: Int,
) {
    PAPER_80MM("80mm", 80, 576, 1248, 576),
    PAPER_58MM("58mm", 58, 384, 912, 384);

    companion object {
        fun fromKey(key: String?): ThermalPaperSpec =
            entries.firstOrNull { it.key == key } ?: PAPER_80MM
    }
}

internal enum class CompactTextPriority(val key: String) {
    BEAN_FLAVOR("flavor"),
    TASTING_NOTE("taste"),
    RECIPE_INFO("recipe");

    companion object {
        fun fromKey(key: String?): CompactTextPriority =
            entries.firstOrNull { it.key == key } ?: BEAN_FLAVOR
    }
}

internal data class ShotPrintOptions(
    val paper: ThermalPaperSpec = ThermalPaperSpec.PAPER_80MM,
    val shopSignature: String = "",
    val includeBeanFlavor: Boolean = true,
    val includeNotes: Boolean = true,
    val includeRecipeInfo: Boolean = true,
    val compactPriority: CompactTextPriority = CompactTextPriority.BEAN_FLAVOR,
    val autoCut: Boolean = true,
    val printerAddress: String? = null,
    val printerName: String? = null,
)

internal class ShotPrintPreferences(private val storage: Storage) {
    interface Storage {
        fun read(key: String): String?
        fun write(values: Map<String, String?>): Boolean
    }

    fun current(): ShotPrintOptions = ShotPrintOptions(
        paper = ThermalPaperSpec.fromKey(storage.read(KEY_PAPER)),
        shopSignature = storage.read(KEY_SIGNATURE)?.trim()?.take(MAX_SIGNATURE_CHARS).orEmpty(),
        includeBeanFlavor = storage.read(KEY_INCLUDE_BEAN_FLAVOR)?.let { it != "false" } ?: true,
        includeNotes = storage.read(KEY_INCLUDE_NOTES)?.let { it != "false" } ?: true,
        includeRecipeInfo = storage.read(KEY_INCLUDE_RECIPE_INFO)?.let { it != "false" } ?: true,
        compactPriority = CompactTextPriority.fromKey(storage.read(KEY_COMPACT_PRIORITY)),
        autoCut = storage.read(KEY_AUTO_CUT)?.let { it != "false" } ?: true,
        printerAddress = storage.read(KEY_PRINTER_ADDRESS)?.takeIf(String::isNotBlank),
        printerName = storage.read(KEY_PRINTER_NAME)?.takeIf(String::isNotBlank),
    )

    fun save(options: ShotPrintOptions): Boolean = storage.write(
        mapOf(
            KEY_PAPER to options.paper.key,
            KEY_SIGNATURE to options.shopSignature.trim().take(MAX_SIGNATURE_CHARS),
            KEY_INCLUDE_BEAN_FLAVOR to options.includeBeanFlavor.toString(),
            KEY_INCLUDE_NOTES to options.includeNotes.toString(),
            KEY_INCLUDE_RECIPE_INFO to options.includeRecipeInfo.toString(),
            KEY_COMPACT_PRIORITY to options.compactPriority.key,
            KEY_AUTO_CUT to options.autoCut.toString(),
            KEY_PRINTER_ADDRESS to options.printerAddress?.trim()?.takeIf(String::isNotBlank),
            KEY_PRINTER_NAME to options.printerName?.trim()?.takeIf(String::isNotBlank),
        ),
    )

    companion object {
        const val MAX_SIGNATURE_CHARS = 32
        private const val KEY_PAPER = "paper"
        private const val KEY_SIGNATURE = "shop_signature"
        private const val KEY_INCLUDE_BEAN_FLAVOR = "include_bean_flavor"
        private const val KEY_INCLUDE_NOTES = "include_notes"
        private const val KEY_INCLUDE_RECIPE_INFO = "include_recipe_info"
        private const val KEY_COMPACT_PRIORITY = "compact_priority"
        private const val KEY_AUTO_CUT = "auto_cut"
        private const val KEY_PRINTER_ADDRESS = "printer_address"
        private const val KEY_PRINTER_NAME = "printer_name"
    }
}

internal data class ReceiptTracePoint(val seconds: Float, val value: Float)

internal enum class SecondaryScaleKind { SCALE_FLOW_GPS, SCALE_WEIGHT_GRAMS, NONE }

internal data class ShotPrintModel(
    val shotId: String,
    val curveTitle: String,
    val dateLine: String,
    val timeLine: String,
    val statusBadge: String?,
    val doseGrams: String?,
    val yieldGrams: String?,
    val ratioText: String?,
    val durationSeconds: String?,
    val durationIsCoverage: Boolean,
    val waterMl: String?,
    val temperatureSummary: String?,
    val beanName: String?,
    val beanFlavor: String? = null,
    val grindSetting: String?,
    val recipeHeadline: String?,
    val recipeAdvice: String?,
    val tastingNote: String?,
    val compactPriority: CompactTextPriority = CompactTextPriority.BEAN_FLAVOR,
    val shopSignature: String?,
    val pressureSegments: List<List<ReceiptTracePoint>>,
    val waterFlowSegments: List<List<ReceiptTracePoint>>,
    val scaleSegments: List<List<ReceiptTracePoint>>,
    val scaleKind: SecondaryScaleKind,
    val temperatureSegments: List<List<ReceiptTracePoint>>,
    val timeAxisMaxSeconds: Int,
    val timeTickStepSeconds: Int,
    val leftAxisMax: Int,
    val leftTickStep: Int,
    val tempAxisLow: Int,
    val tempAxisHigh: Int,
    val tempTickStep: Int,
    val nonBrewingBreakSec: List<Float> = emptyList(),
    val stageMarkersMs: List<Long> = emptyList(),
) {
    val hasChartSamples: Boolean
        get() = pressureSegments.isNotEmpty() || waterFlowSegments.isNotEmpty() ||
            scaleSegments.isNotEmpty() || temperatureSegments.isNotEmpty()
}

internal object ShotPrintReceiptBuilder {
    fun build(
        entry: ShotHistory.Entry,
        curveTitle: String,
        points: List<ShotPoint>,
        notes: BrewJournal.Notes?,
        recipeSummaryHeadline: String?,
        recipeAdvice: String?,
        statusBadge: String?,
        options: ShotPrintOptions,
        beanFlavor: String? = null,
        stageMarkersMs: List<Long> = emptyList(),
    ): ShotPrintModel {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        val started = Date(entry.startedAtMs)

        val doseMg = notes?.doseMg?.takeIf { it > 0L }
        val doseGrams = doseMg?.let { BeanQuantity.formatGrams(it) + " g" }
        val yieldHundredths = entry.weightHundredthsGram
        val yieldGrams = yieldHundredths?.let { "%.1f g".format(Locale.ROOT, it / 100.0) }
        val ratioText = if (doseMg != null && yieldHundredths != null && yieldHundredths > 0) {
            val doseG = doseMg / 1000.0
            val yieldG = yieldHundredths / 100.0
            if (doseG > 0.1) "1:%.1f".format(Locale.ROOT, yieldG / doseG) else null
        } else null

        val durationSeconds = entry.timingValue?.let { "$it s" }
        val durationIsCoverage = entry.observedMachineElapsedSeconds == null && entry.observedSampleCoverageMs != null
        val waterMl = points.lastOrNull()?.waterTenthsMl?.takeIf { points.isNotEmpty() }
            ?.let { "%.1f ml".format(Locale.ROOT, it / 10.0) }

        val validPoints = points.filter { it.elapsedMs >= 0L }
        val brewingTemps = validPoints
            .filter { it.brewing != false }
            .map { it.displayTemperatureC }
            .filter { it in 40f..120f }
        val temperatureSummary = when {
            brewingTemps.isEmpty() -> null
            else -> "%.1f °C".format(Locale.ROOT, brewingTemps.last())
        }

        val pressureSegments = segmentByPredicate(validPoints) { point ->
            point.chartPressureBar?.takeIf { it >= 0f }
        }
        val waterFlowSegments = segmentByPredicate(validPoints) { point ->
            if (point.brewing == false) null else (point.machineFlowTenthsMlPerSecond / 10f).coerceAtLeast(0f)
        }

        val hasScaleFlow = validPoints.any { it.scaleFlowHundredths != null }
        val hasScaleWeight = validPoints.any { it.weightHundredthsGram != null }
        val (scaleKind, scaleSegments) = when {
            hasScaleFlow -> SecondaryScaleKind.SCALE_FLOW_GPS to segmentByPredicate(validPoints) { point ->
                point.scaleFlowHundredths?.let { (it / 100f).coerceAtLeast(0f) }
            }
            hasScaleWeight -> SecondaryScaleKind.SCALE_WEIGHT_GRAMS to segmentByPredicate(validPoints) { point ->
                // Map raw grams onto 0..10 axis at 1:5 scale (e.g. 40g -> 8.0) only when flow rate wasn't sampled.
                point.weightHundredthsGram?.let { (it / 500f).coerceAtLeast(0f) }
            }
            else -> SecondaryScaleKind.NONE to emptyList()
        }

        val temperatureSegments = segmentByPredicate(validPoints) { point ->
            point.displayTemperatureC.takeIf { it in 40f..120f }
        }

        val maxSampleSeconds = validPoints.maxOfOrNull { it.elapsedMs / 1000f } ?: 0f
        val recordedSeconds = entry.timingValue?.toFloatOrNull() ?: 0f
        val rawMaxTime = max(maxSampleSeconds, recordedSeconds)
        val timeStep = when {
            rawMaxTime <= 35f -> 5
            rawMaxTime <= 70f -> 10
            else -> 15
        }
        val timeAxisMax = max(25, (ceil(max(20f, rawMaxTime) / timeStep).toInt() * timeStep))

        val peakLeft = listOf(
            pressureSegments.flatten().maxOfOrNull { it.value } ?: 0f,
            waterFlowSegments.flatten().maxOfOrNull { it.value } ?: 0f,
            scaleSegments.flatten().maxOfOrNull { it.value } ?: 0f,
        ).maxOrNull() ?: 0f
        val leftAxisMax = when {
            peakLeft <= 10f -> 10
            peakLeft <= 12f -> 12
            else -> ceil(peakLeft / 2f).toInt() * 2
        }
        val leftTickStep = 2

        val allTemps = temperatureSegments.flatten().map { it.value }
        val (tempLow, tempHigh) = if (allTemps.isEmpty()) {
            80 to 100
        } else {
            val minT = allTemps.minOrNull() ?: 88f
            val maxT = allTemps.maxOrNull() ?: 94f
            val low = ((minT - 4f).toInt() / 5) * 5
            val high = max(low + 15, (((maxT + 4.9f).toInt() + 4) / 5) * 5)
            low.coerceIn(50, 95) to high.coerceIn(70, 110)
        }
        val tempSpan = (tempHigh - tempLow).coerceAtLeast(10)
        val tempStep = if (tempSpan <= 20) 5 else 10

        val tasteParts = if (options.includeNotes && notes != null) {
            listOfNotNull(
                notes.taste.trim().takeIf(String::isNotBlank),
                notes.curveExpectation.trim().takeIf(String::isNotBlank),
                notes.nextAdjustment.trim().takeIf(String::isNotBlank),
            )
        } else emptyList()

        return ShotPrintModel(
            shotId = entry.id,
            curveTitle = curveTitle,
            dateLine = dateFormat.format(started),
            timeLine = timeFormat.format(started),
            statusBadge = statusBadge,
            doseGrams = doseGrams,
            yieldGrams = yieldGrams,
            ratioText = ratioText,
            durationSeconds = durationSeconds,
            durationIsCoverage = durationIsCoverage,
            waterMl = waterMl,
            temperatureSummary = temperatureSummary,
            beanName = notes?.beanName?.trim()?.takeIf(String::isNotBlank),
            beanFlavor = if (options.includeBeanFlavor) beanFlavor?.trim()?.takeIf(String::isNotBlank) else null,
            grindSetting = notes?.grind?.trim()?.takeIf(String::isNotBlank),
            recipeHeadline = if (options.includeRecipeInfo) recipeSummaryHeadline?.trim()?.takeIf(String::isNotBlank) else null,
            recipeAdvice = if (options.includeRecipeInfo) recipeAdvice?.trim()?.takeIf(String::isNotBlank) else null,
            tastingNote = tasteParts.joinToString(" · ").takeIf(String::isNotBlank),
            compactPriority = options.compactPriority,
            shopSignature = options.shopSignature.trim().takeIf(String::isNotBlank),
            pressureSegments = pressureSegments,
            waterFlowSegments = waterFlowSegments,
            scaleSegments = scaleSegments,
            scaleKind = scaleKind,
            temperatureSegments = temperatureSegments,
            timeAxisMaxSeconds = timeAxisMax,
            timeTickStepSeconds = timeStep,
            leftAxisMax = leftAxisMax,
            leftTickStep = leftTickStep,
            tempAxisLow = tempLow,
            tempAxisHigh = tempHigh,
            tempTickStep = tempStep,
            nonBrewingBreakSec = validPoints.mapNotNull { pt -> (pt.elapsedMs / 1000f).takeIf { pt.brewing == false } },
            stageMarkersMs = stageMarkersMs.filter { it >= 0L }.distinct().sorted(),
        )
    }

    private fun segmentByPredicate(
        points: List<ShotPoint>,
        extractor: (ShotPoint) -> Float?,
    ): List<List<ReceiptTracePoint>> {
        val segments = mutableListOf<MutableList<ReceiptTracePoint>>()
        var current: MutableList<ReceiptTracePoint>? = null
        for (point in points) {
            val value = extractor(point)
            if (value == null || !value.isFinite()) {
                current = null
            } else {
                val target = current ?: mutableListOf<ReceiptTracePoint>().also { segments += it; current = it }
                target += ReceiptTracePoint(point.elapsedMs / 1000f, value)
            }
        }
        return segments.filter { it.isNotEmpty() }
    }
}
