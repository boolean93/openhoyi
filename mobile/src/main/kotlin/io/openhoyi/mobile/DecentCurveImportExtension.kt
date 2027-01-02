package io.openhoyi.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Isolated offline import extension for Decent Espresso profiles (`.json` v1/v2 and `.tcl`).
 *
 * Security boundary: `.tcl` files are tokenized by a pure Kotlin read-only lexical parser —
 * zero script evaluation, zero reflection, zero external process/network calls.
 *
 * Both `.json` and `.tcl` lower into the same [DecentProfileIr] and pass through a single
 * deterministic mapper that produces a validated Schema-4 [CustomCurveDocument] plus an
 * honest [DecentTranslationReport] detailing any hardware approximations or degradations.
 */
internal sealed class DecentImportError(message: String) : IllegalArgumentException(message) {
    class MalformedInput(val detail: String) : DecentImportError(detail)
    class EmptySteps : DecentImportError("Decent profile contains no steps")
    class TooManyStages(val count: Int) : DecentImportError("Decent profile exceeds ${AdvancedCurveProfile.MAX_STAGES} stages: $count")
    class InvalidParameters(val detail: String) : DecentImportError(detail)
}

internal data class DecentTranslationReport(
    val sourceFormat: SourceFormat,
    val author: String = "",
    val notes: String = "",
    val issues: List<Issue> = emptyList(),
) {
    enum class SourceFormat(val wireKey: String) {
        JSON("json"),
        TCL("tcl");

        companion object {
            fun fromWire(key: String): SourceFormat =
                entries.firstOrNull { it.wireKey == key } ?: JSON
        }
    }

    sealed class Issue {
        data class TemperatureStepping(
            val firstTempC: Int,
            val lastTempC: Int,
            val minTempC: Int,
            val maxTempC: Int,
            val chosenTempC: Int,
        ) : Issue()

        data class DualLoopLimiterIgnored(
            val affectedStageCount: Int,
        ) : Issue()

        data class SmoothRampSplit(
            val rampCount: Int,
            val finalStageCount: Int,
        ) : Issue()

        data class StagesMergedToLimit(
            val originalStageCount: Int,
            val mergedStageCount: Int,
        ) : Issue()

        data class LowTargetAdjusted(
            val adjustedStageCount: Int,
        ) : Issue()

        data class WaterBudgetClamped(
            val rawTotalMl: Int,
            val clampedMl: Int,
        ) : Issue()

        fun formatHumanLine(context: Context): String = when (this) {
            is TemperatureStepping -> context.getString(
                R.string.decent_report_issue_temp_stepping,
                firstTempC,
                lastTempC,
                chosenTempC,
            )
            is DualLoopLimiterIgnored -> context.getString(
                R.string.decent_report_issue_limiter,
            )
            is SmoothRampSplit -> context.getString(
                R.string.decent_report_issue_smooth_ramp,
                rampCount,
                finalStageCount,
            )
            is StagesMergedToLimit -> context.getString(
                R.string.decent_report_issue_stages_merged,
                originalStageCount,
                mergedStageCount,
            )
            is LowTargetAdjusted -> context.getString(
                R.string.decent_report_issue_low_target,
            )
            is WaterBudgetClamped -> context.getString(
                R.string.decent_report_issue_water_clamped,
                rawTotalMl,
                clampedMl,
            )
        }

        fun toJson(): JSONObject = when (this) {
            is TemperatureStepping -> JSONObject()
                .put("kind", "temp_stepping")
                .put("firstTempC", firstTempC)
                .put("lastTempC", lastTempC)
                .put("minTempC", minTempC)
                .put("maxTempC", maxTempC)
                .put("chosenTempC", chosenTempC)
            is DualLoopLimiterIgnored -> JSONObject()
                .put("kind", "limiter")
                .put("affectedStageCount", affectedStageCount)
            is SmoothRampSplit -> JSONObject()
                .put("kind", "smooth_ramp")
                .put("rampCount", rampCount)
                .put("finalStageCount", finalStageCount)
            is StagesMergedToLimit -> JSONObject()
                .put("kind", "stages_merged")
                .put("originalStageCount", originalStageCount)
                .put("mergedStageCount", mergedStageCount)
            is LowTargetAdjusted -> JSONObject()
                .put("kind", "low_target")
                .put("adjustedStageCount", adjustedStageCount)
            is WaterBudgetClamped -> JSONObject()
                .put("kind", "water_clamped")
                .put("rawTotalMl", rawTotalMl)
                .put("clampedMl", clampedMl)
        }

        companion object {
            fun fromJson(obj: JSONObject): Issue? = when (obj.optString("kind")) {
                "temp_stepping" -> TemperatureStepping(
                    firstTempC = obj.optInt("firstTempC", 93),
                    lastTempC = obj.optInt("lastTempC", 93),
                    minTempC = obj.optInt("minTempC", 93),
                    maxTempC = obj.optInt("maxTempC", 93),
                    chosenTempC = obj.optInt("chosenTempC", 93),
                )
                "limiter" -> DualLoopLimiterIgnored(obj.optInt("affectedStageCount", 1))
                "smooth_ramp" -> SmoothRampSplit(
                    rampCount = obj.optInt("rampCount", 1),
                    finalStageCount = obj.optInt("finalStageCount", 1),
                )
                "stages_merged" -> StagesMergedToLimit(
                    originalStageCount = obj.optInt("originalStageCount", 21),
                    mergedStageCount = obj.optInt("mergedStageCount", 20),
                )
                "low_target" -> LowTargetAdjusted(obj.optInt("adjustedStageCount", 1))
                "water_clamped" -> WaterBudgetClamped(
                    rawTotalMl = obj.optInt("rawTotalMl", 500),
                    clampedMl = obj.optInt("clampedMl", 500),
                )
                else -> null
            }
        }
    }

    val isLossless: Boolean get() = issues.isEmpty()

    fun toJson(): JSONObject = JSONObject()
        .put("sourceFormat", sourceFormat.wireKey)
        .put("author", author)
        .put("notes", notes)
        .put("issues", JSONArray(issues.map { it.toJson() }))

    companion object {
        fun fromJson(raw: String): DecentTranslationReport? = runCatching {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("issues") ?: JSONArray()
            val list = (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let(Issue::fromJson)
            }
            DecentTranslationReport(
                sourceFormat = SourceFormat.fromWire(obj.optString("sourceFormat")),
                author = obj.optString("author").trim(),
                notes = obj.optString("notes").trim(),
                issues = list,
            )
        }.getOrNull()
    }
}

internal data class DecentImportedCurve(
    val document: CustomCurveDocument,
    val report: DecentTranslationReport,
)

/** Unified intermediate representation shared by Decent `.json` and `.tcl` parsers. */
internal data class DecentProfileIr(
    val sourceFormat: DecentTranslationReport.SourceFormat,
    val title: String,
    val author: String,
    val notes: String,
    val defaultTemperatureC: Double?,
    val targetWeightGrams: Double?,
    val targetVolumeMl: Double?,
    val steps: List<StepIr>,
) {
    enum class PumpMode { PRESSURE, FLOW }
    enum class TransitionMode { FAST, SMOOTH }
    enum class ExitTriggerKind { PRESSURE_OVER, PRESSURE_UNDER, FLOW_OVER, FLOW_UNDER }

    data class ExitTriggerIr(
        val kind: ExitTriggerKind,
        val value: Double,
    )

    data class StepIr(
        val name: String,
        val pump: PumpMode,
        val transition: TransitionMode,
        val pressureBar: Double,
        val flowMlPerSec: Double,
        val temperatureC: Double?,
        val seconds: Double,
        val volumeMl: Double,
        val weightGrams: Double,
        val exitTrigger: ExitTriggerIr?,
        val limiterValue: Double,
    )
}

/**
 * Pure Kotlin read-only lexical parser for Decent `.tcl` profile files.
 * Parses Tcl word lists, `{...}` brace-quoted strings (nested balance, `\{`/`\}` escapes),
 * and `"..."` double-quoted strings without ever evaluating commands or variables.
 */
internal object DecentTclLexer {
    fun tokenizeList(raw: String): List<String> {
        val tokens = mutableListOf<String>()
        val len = raw.length
        var i = 0

        fun skipSpacesAndComments() {
            while (i < len) {
                val c = raw[i]
                when {
                    c == ' ' || c == '\t' || c == '\r' || c == '\n' -> i++
                    c == '#' && (i == 0 || raw[i - 1] == '\n' || raw[i - 1] == '\r') -> {
                        while (i < len && raw[i] != '\n') i++
                    }
                    else -> return
                }
            }
        }

        while (i < len) {
            skipSpacesAndComments()
            if (i >= len) break
            when (val ch = raw[i]) {
                '{' -> {
                    i++ // consume opening '{'
                    var depth = 1
                    val sb = StringBuilder()
                    while (i < len && depth > 0) {
                        val c = raw[i]
                        if (c == '\\' && i + 1 < len) {
                            val next = raw[i + 1]
                            if (next == '{' || next == '}' || next == '\\') {
                                sb.append(next)
                                i += 2
                                continue
                            } else if (next == '\n') {
                                sb.append(' ')
                                i += 2
                                continue
                            }
                        }
                        if (c == '{') {
                            depth++
                            sb.append(c)
                        } else if (c == '}') {
                            depth--
                            if (depth > 0) sb.append(c)
                        } else {
                            sb.append(c)
                        }
                        i++
                    }
                    if (depth != 0) throw DecentImportError.MalformedInput("Unclosed brace in Tcl profile")
                    tokens += sb.toString()
                }
                '"' -> {
                    i++ // consume opening '"'
                    val sb = StringBuilder()
                    var closed = false
                    while (i < len) {
                        val c = raw[i]
                        if (c == '\\' && i + 1 < len) {
                            val next = raw[i + 1]
                            sb.append(
                                when (next) {
                                    'n' -> '\n'
                                    'r' -> '\r'
                                    't' -> '\t'
                                    '"' -> '"'
                                    '\\' -> '\\'
                                    else -> next
                                },
                            )
                            i += 2
                            continue
                        }
                        if (c == '"') {
                            i++
                            closed = true
                            break
                        }
                        sb.append(c)
                        i++
                    }
                    if (!closed) throw DecentImportError.MalformedInput("Unclosed quote in Tcl profile")
                    tokens += sb.toString()
                }
                else -> {
                    val sb = StringBuilder()
                    while (i < len) {
                        val c = raw[i]
                        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') break
                        if (c == '\\' && i + 1 < len) {
                            sb.append(raw[i + 1])
                            i += 2
                            continue
                        }
                        sb.append(c)
                        i++
                    }
                    tokens += sb.toString()
                }
            }
        }
        return tokens
    }

    fun parseDict(raw: String): Map<String, String> {
        val tokens = tokenizeList(raw)
        if (tokens.size % 2 != 0) {
            throw DecentImportError.MalformedInput("Odd number of key/value tokens in Tcl dictionary (${tokens.size})")
        }
        val map = LinkedHashMap<String, String>(tokens.size / 2)
        var i = 0
        while (i < tokens.size) {
            map[tokens[i]] = tokens[i + 1]
            i += 2
        }
        return map
    }
}

internal object DecentCurveImporter {
    private const val MAX_INPUT_BYTES = CustomCurveDocument.MAX_BYTES
    private const val MAX_SAFE_WATER_BUDGET_ML = 500
    private const val MAX_STAGES = AdvancedCurveProfile.MAX_STAGES
    private const val MAX_RAMP_SUBSTEPS = 4

    /** Fast non-throwing heuristic to recognize Decent `.json` or `.tcl` without stealing OpenHOYI documents. */
    fun looksLikeDecent(raw: String): Boolean {
        val trimmed = CurveShareCodec.stripInvisibleFormatChars(raw).trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_INPUT_BYTES) return false
        if (trimmed.startsWith("{")) {
            val obj = runCatching { parseStrictJsonObject(trimmed) }.getOrNull() ?: return false
            val kind = obj.optString("kind")
            if (kind.startsWith("openhoyi.", ignoreCase = true)) return false
            val steps = obj.optJSONArray("steps")
            if (steps != null && steps.length() > 0) {
                val first = steps.optJSONObject(0) ?: return false
                return first.has("pump") || first.has("pressure") || first.has("flow") || first.has("transition")
            }
            return obj.has("advanced_shot") || obj.has("profile_title")
        }
        // Tcl profile markers
        return trimmed.contains("advanced_shot") ||
            (trimmed.contains("profile_title") && (
                trimmed.contains("settings_profile_type") ||
                    trimmed.contains("espresso_temperature") ||
                    trimmed.contains("final_desired_shot_weight") ||
                    trimmed.contains("preinfusion_time")
                ))
    }

    fun import(raw: String): DecentImportedCurve {
        val trimmed = CurveShareCodec.stripInvisibleFormatChars(raw).trim()
        if (trimmed.isEmpty()) throw DecentImportError.MalformedInput("Empty input")
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_INPUT_BYTES) {
            throw DecentImportError.MalformedInput("Profile exceeds maximum size")
        }
        val ir = if (trimmed.startsWith("{")) {
            parseJsonProfile(trimmed)
        } else {
            parseTclProfile(trimmed)
        }
        return mapToAdvancedCurve(ir)
    }

    fun formatErrorMessage(context: Context, error: DecentImportError): String = when (error) {
        is DecentImportError.EmptySteps -> context.getString(R.string.decent_import_err_empty_steps)
        is DecentImportError.TooManyStages -> context.getString(R.string.decent_import_err_too_many_stages, error.count, MAX_STAGES)
        is DecentImportError.MalformedInput -> context.getString(R.string.decent_import_err_malformed)
        is DecentImportError.InvalidParameters -> context.getString(R.string.decent_import_err_invalid_params)
    }

    private fun parseStrictJsonObject(raw: String): JSONObject {
        val tokener = JSONTokener(raw)
        val root = tokener.nextValue()
        if (root !is JSONObject || tokener.nextClean() != '\u0000') {
            throw DecentImportError.MalformedInput("Invalid JSON object")
        }
        return root
    }

    private fun parseJsonProfile(raw: String): DecentProfileIr {
        val root = try {
            parseStrictJsonObject(raw)
        } catch (e: DecentImportError) {
            throw e
        } catch (e: Exception) {
            throw DecentImportError.MalformedInput(e.message ?: "Invalid JSON")
        }
        if (root.optString("kind").startsWith("openhoyi.", ignoreCase = true)) {
            throw DecentImportError.MalformedInput("Not a Decent profile")
        }
        val stepsArr = root.optJSONArray("steps")
            ?: throw DecentImportError.EmptySteps()
        if (stepsArr.length() == 0) throw DecentImportError.EmptySteps()

        val title = root.optString("title").trim()
            .ifEmpty { root.optString("profile_title").trim() }
            .ifEmpty { "Decent Profile" }
            .take(100)
        val author = root.optString("author").trim()
        val notes = root.optString("notes").trim()
            .ifEmpty { root.optString("profile_notes").trim() }
        val defaultTemp = optFiniteDouble(root, "espresso_temperature")
            ?: optFiniteDouble(root, "temperature")
        val targetWeight = (optFiniteDouble(root, "target_weight")
            ?: optFiniteDouble(root, "final_desired_shot_weight_advanced")
            ?: optFiniteDouble(root, "final_desired_shot_weight"))
            ?.takeIf { it > 0.0 }
        val targetVolume = (optFiniteDouble(root, "target_volume")
            ?: optFiniteDouble(root, "final_desired_shot_volume_advanced")
            ?: optFiniteDouble(root, "final_desired_shot_volume"))
            ?.takeIf { it > 0.0 }

        val steps = (0 until stepsArr.length()).map { idx ->
            val obj = stepsArr.optJSONObject(idx)
                ?: throw DecentImportError.MalformedInput("Step #$idx is not an object")
            parseJsonStep(obj)
        }
        return DecentProfileIr(
            sourceFormat = DecentTranslationReport.SourceFormat.JSON,
            title = title,
            author = author,
            notes = notes,
            defaultTemperatureC = defaultTemp,
            targetWeightGrams = targetWeight,
            targetVolumeMl = targetVolume,
            steps = steps,
        )
    }

    private fun parseJsonStep(obj: JSONObject): DecentProfileIr.StepIr {
        val name = obj.optString("name").trim().take(AdvancedCurveProfile.MAX_STAGE_NAME_LENGTH)
        val pump = when (obj.optString("pump").trim().lowercase(Locale.ROOT)) {
            "flow" -> DecentProfileIr.PumpMode.FLOW
            else -> DecentProfileIr.PumpMode.PRESSURE
        }
        val transition = when (obj.optString("transition").trim().lowercase(Locale.ROOT)) {
            "smooth" -> DecentProfileIr.TransitionMode.SMOOTH
            else -> DecentProfileIr.TransitionMode.FAST
        }
        val pressure = (optFiniteDouble(obj, "pressure") ?: 0.0).coerceAtLeast(0.0)
        val flow = (optFiniteDouble(obj, "flow") ?: 0.0).coerceAtLeast(0.0)
        val temp = optFiniteDouble(obj, "temperature")
        val seconds = (optFiniteDouble(obj, "seconds") ?: 0.0).coerceAtLeast(0.0)
        val volume = (optFiniteDouble(obj, "volume") ?: 0.0).coerceAtLeast(0.0)
        val weight = (optFiniteDouble(obj, "weight") ?: 0.0).coerceAtLeast(0.0)

        // Support BOTH Decent v2 nested `exit: { type, condition, value }` AND flat v1/tcl `exit_if` / `exit_type`.
        val exitTrigger = parseJsonExitTrigger(obj)

        // Support BOTH nested `limiter: { value, range }` AND flat `max_flow_or_pressure`.
        val limiterObj = obj.optJSONObject("limiter")
        val limiterVal = (limiterObj?.let { optFiniteDouble(it, "value") }
            ?: optFiniteDouble(obj, "max_flow_or_pressure")
            ?: 0.0).coerceAtLeast(0.0)

        return DecentProfileIr.StepIr(
            name = name,
            pump = pump,
            transition = transition,
            pressureBar = pressure,
            flowMlPerSec = flow,
            temperatureC = temp,
            seconds = seconds,
            volumeMl = volume,
            weightGrams = weight,
            exitTrigger = exitTrigger,
            limiterValue = limiterVal,
        )
    }

    private fun parseJsonExitTrigger(obj: JSONObject): DecentProfileIr.ExitTriggerIr? {
        val exitObj = obj.optJSONObject("exit")
        if (exitObj != null) {
            val type = exitObj.optString("type").trim().lowercase(Locale.ROOT)
            val cond = exitObj.optString("condition").trim().lowercase(Locale.ROOT)
            val value = optFiniteDouble(exitObj, "value") ?: return null
            if (value <= 0.0) return null
            val kind = when ("${type}_$cond") {
                "pressure_over" -> DecentProfileIr.ExitTriggerKind.PRESSURE_OVER
                "pressure_under" -> DecentProfileIr.ExitTriggerKind.PRESSURE_UNDER
                "flow_over" -> DecentProfileIr.ExitTriggerKind.FLOW_OVER
                "flow_under" -> DecentProfileIr.ExitTriggerKind.FLOW_UNDER
                else -> null
            } ?: return null
            return DecentProfileIr.ExitTriggerIr(kind, value)
        }
        val exitIf = when (val raw = obj.opt("exit_if")) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.trim() == "1" || raw.trim().equals("true", ignoreCase = true)
            else -> false
        }
        if (!exitIf) return null
        val exitType = obj.optString("exit_type").trim().lowercase(Locale.ROOT)
        return parseFlatExitTrigger(
            exitType = exitType,
            pressureOver = optFiniteDouble(obj, "exit_pressure_over") ?: 0.0,
            pressureUnder = optFiniteDouble(obj, "exit_pressure_under") ?: 0.0,
            flowOver = optFiniteDouble(obj, "exit_flow_over") ?: 0.0,
            flowUnder = optFiniteDouble(obj, "exit_flow_under") ?: 0.0,
        )
    }

    private fun parseFlatExitTrigger(
        exitType: String,
        pressureOver: Double,
        pressureUnder: Double,
        flowOver: Double,
        flowUnder: Double,
    ): DecentProfileIr.ExitTriggerIr? = when (exitType) {
        "pressure_over" -> pressureOver.takeIf { it > 0.0 }?.let {
            DecentProfileIr.ExitTriggerIr(DecentProfileIr.ExitTriggerKind.PRESSURE_OVER, it)
        }
        "pressure_under" -> pressureUnder.takeIf { it > 0.0 }?.let {
            DecentProfileIr.ExitTriggerIr(DecentProfileIr.ExitTriggerKind.PRESSURE_UNDER, it)
        }
        "flow_over" -> flowOver.takeIf { it > 0.0 }?.let {
            DecentProfileIr.ExitTriggerIr(DecentProfileIr.ExitTriggerKind.FLOW_OVER, it)
        }
        "flow_under" -> flowUnder.takeIf { it > 0.0 }?.let {
            DecentProfileIr.ExitTriggerIr(DecentProfileIr.ExitTriggerKind.FLOW_UNDER, it)
        }
        else -> null
    }

    private fun parseTclProfile(raw: String): DecentProfileIr {
        val dict = DecentTclLexer.parseDict(raw)
        val title = dict["profile_title"]?.trim().orEmpty()
            .ifEmpty { dict["title"]?.trim().orEmpty() }
            .ifEmpty { "Decent Profile" }
            .take(100)
        val author = dict["author"]?.trim().orEmpty()
        val notes = dict["profile_notes"]?.trim().orEmpty()
        val defaultTemp = dict["espresso_temperature"]?.toDoubleOrNull()
        val targetWeight = (dict["final_desired_shot_weight_advanced"]?.toDoubleOrNull()
            ?.takeIf { it > 0.0 }
            ?: dict["final_desired_shot_weight"]?.toDoubleOrNull()?.takeIf { it > 0.0 })
        val targetVolume = (dict["final_desired_shot_volume_advanced"]?.toDoubleOrNull()
            ?.takeIf { it > 0.0 }
            ?: dict["final_desired_shot_volume"]?.toDoubleOrNull()?.takeIf { it > 0.0 })

        val advancedShotRaw = dict["advanced_shot"]?.trim().orEmpty()
        val steps: List<DecentProfileIr.StepIr> = if (advancedShotRaw.isNotEmpty()) {
            val stepBlocks = DecentTclLexer.tokenizeList(advancedShotRaw)
            if (stepBlocks.isEmpty()) throw DecentImportError.EmptySteps()
            stepBlocks.map { block ->
                val stepDict = DecentTclLexer.parseDict(block)
                parseTclStep(stepDict)
            }
        } else {
            parseSimpleTclProfile(dict, defaultTemp)
        }
        if (steps.isEmpty()) throw DecentImportError.EmptySteps()

        return DecentProfileIr(
            sourceFormat = DecentTranslationReport.SourceFormat.TCL,
            title = title,
            author = author,
            notes = notes,
            defaultTemperatureC = defaultTemp,
            targetWeightGrams = targetWeight,
            targetVolumeMl = targetVolume,
            steps = steps,
        )
    }

    private fun parseTclStep(d: Map<String, String>): DecentProfileIr.StepIr {
        val name = d["name"]?.trim().orEmpty().take(AdvancedCurveProfile.MAX_STAGE_NAME_LENGTH)
        val pump = when (d["pump"]?.trim()?.lowercase(Locale.ROOT)) {
            "flow" -> DecentProfileIr.PumpMode.FLOW
            else -> DecentProfileIr.PumpMode.PRESSURE
        }
        val transition = when (d["transition"]?.trim()?.lowercase(Locale.ROOT)) {
            "smooth" -> DecentProfileIr.TransitionMode.SMOOTH
            else -> DecentProfileIr.TransitionMode.FAST
        }
        val pressure = (d["pressure"]?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)
        val flow = (d["flow"]?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)
        val temp = d["temperature"]?.toDoubleOrNull()
        val seconds = (d["seconds"]?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)
        val volume = (d["volume"]?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)
        val weight = (d["weight"]?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)
        val exitIf = d["exit_if"]?.trim()?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
        val exitTrigger = if (exitIf) {
            parseFlatExitTrigger(
                exitType = d["exit_type"]?.trim()?.lowercase(Locale.ROOT).orEmpty(),
                pressureOver = d["exit_pressure_over"]?.toDoubleOrNull() ?: 0.0,
                pressureUnder = d["exit_pressure_under"]?.toDoubleOrNull() ?: 0.0,
                flowOver = d["exit_flow_over"]?.toDoubleOrNull() ?: 0.0,
                flowUnder = d["exit_flow_under"]?.toDoubleOrNull() ?: 0.0,
            )
        } else null
        val limiterVal = (d["max_flow_or_pressure"]?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)

        return DecentProfileIr.StepIr(
            name = name,
            pump = pump,
            transition = transition,
            pressureBar = pressure,
            flowMlPerSec = flow,
            temperatureC = temp,
            seconds = seconds,
            volumeMl = volume,
            weightGrams = weight,
            exitTrigger = exitTrigger,
            limiterValue = limiterVal,
        )
    }

    /** Fallback parser for legacy simple Decent `.tcl` profiles (`settings_2a` pressure / `settings_2b` flow). */
    private fun parseSimpleTclProfile(
        dict: Map<String, String>,
        defaultTemp: Double?,
    ): List<DecentProfileIr.StepIr> {
        val profileType = dict["settings_profile_type"]?.trim().orEmpty()
        val steps = mutableListOf<DecentProfileIr.StepIr>()
        val preTime = dict["preinfusion_time"]?.toDoubleOrNull() ?: 0.0
        val preFlow = dict["preinfusion_flow_rate"]?.toDoubleOrNull() ?: 4.0
        val preStopP = dict["preinfusion_stop_pressure"]?.toDoubleOrNull() ?: 4.0
        if (preTime > 0.0) {
            steps += DecentProfileIr.StepIr(
                name = "Preinfusion",
                pump = DecentProfileIr.PumpMode.FLOW,
                transition = DecentProfileIr.TransitionMode.FAST,
                pressureBar = 0.0,
                flowMlPerSec = preFlow,
                temperatureC = defaultTemp,
                seconds = preTime,
                volumeMl = 0.0,
                weightGrams = 0.0,
                exitTrigger = preStopP.takeIf { it > 0.0 }?.let {
                    DecentProfileIr.ExitTriggerIr(DecentProfileIr.ExitTriggerKind.PRESSURE_OVER, it)
                },
                limiterValue = 0.0,
            )
        }
        val isFlow = profileType == "settings_2b"
        val holdTime = dict["espresso_hold_time"]?.toDoubleOrNull() ?: 0.0
        val declineTime = dict["espresso_decline_time"]?.toDoubleOrNull() ?: 0.0
        if (isFlow) {
            val holdFlow = dict["flow_profile_hold"]?.toDoubleOrNull() ?: 2.0
            val declineFlow = dict["flow_profile_decline"]?.toDoubleOrNull() ?: 1.0
            if (holdTime > 0.0) {
                steps += DecentProfileIr.StepIr(
                    name = "Hold",
                    pump = DecentProfileIr.PumpMode.FLOW,
                    transition = DecentProfileIr.TransitionMode.FAST,
                    pressureBar = 0.0,
                    flowMlPerSec = holdFlow,
                    temperatureC = defaultTemp,
                    seconds = holdTime,
                    volumeMl = 0.0,
                    weightGrams = 0.0,
                    exitTrigger = null,
                    limiterValue = dict["maximum_pressure"]?.toDoubleOrNull() ?: 0.0,
                )
            }
            if (declineTime > 0.0) {
                steps += DecentProfileIr.StepIr(
                    name = "Decline",
                    pump = DecentProfileIr.PumpMode.FLOW,
                    transition = DecentProfileIr.TransitionMode.SMOOTH,
                    pressureBar = 0.0,
                    flowMlPerSec = declineFlow,
                    temperatureC = defaultTemp,
                    seconds = declineTime,
                    volumeMl = 0.0,
                    weightGrams = 0.0,
                    exitTrigger = null,
                    limiterValue = dict["maximum_pressure"]?.toDoubleOrNull() ?: 0.0,
                )
            }
        } else {
            val holdPressure = dict["espresso_pressure"]?.toDoubleOrNull() ?: 9.0
            val endPressure = dict["pressure_end"]?.toDoubleOrNull() ?: 6.0
            if (holdTime > 0.0) {
                steps += DecentProfileIr.StepIr(
                    name = "Hold",
                    pump = DecentProfileIr.PumpMode.PRESSURE,
                    transition = DecentProfileIr.TransitionMode.FAST,
                    pressureBar = holdPressure,
                    flowMlPerSec = 0.0,
                    temperatureC = defaultTemp,
                    seconds = holdTime,
                    volumeMl = 0.0,
                    weightGrams = 0.0,
                    exitTrigger = null,
                    limiterValue = dict["maximum_flow"]?.toDoubleOrNull() ?: 0.0,
                )
            }
            if (declineTime > 0.0) {
                steps += DecentProfileIr.StepIr(
                    name = "Decline",
                    pump = DecentProfileIr.PumpMode.PRESSURE,
                    transition = DecentProfileIr.TransitionMode.SMOOTH,
                    pressureBar = endPressure,
                    flowMlPerSec = 0.0,
                    temperatureC = defaultTemp,
                    seconds = declineTime,
                    volumeMl = 0.0,
                    weightGrams = 0.0,
                    exitTrigger = null,
                    limiterValue = dict["maximum_flow"]?.toDoubleOrNull() ?: 0.0,
                )
            }
        }
        return steps
    }

    private fun mapToAdvancedCurve(ir: DecentProfileIr): DecentImportedCurve {
        val rawSteps = ir.steps.filter { it.seconds > 0.0 || it.volumeMl > 0.0 || it.weightGrams > 0.0 || it.exitTrigger != null }
        if (rawSteps.isEmpty()) throw DecentImportError.EmptySteps()

        val issues = mutableListOf<DecentTranslationReport.Issue>()

        // 1. Resolve single boiler temperature (hardware hard limit)
        val stepTemps = rawSteps.mapNotNull { it.temperatureC ?: ir.defaultTemperatureC }
        val chosenRawTemp = pickMainExtractionTemperature(rawSteps, ir.defaultTemperatureC)
        val chosenTempC = chosenRawTemp.roundToInt().coerceIn(75, 105)
        if (stepTemps.isNotEmpty()) {
            val roundedTemps = stepTemps.map { it.roundToInt() }
            val distinctTemps = roundedTemps.distinct()
            if (distinctTemps.size > 1 || roundedTemps.any { it !in 75..105 }) {
                issues += DecentTranslationReport.Issue.TemperatureStepping(
                    firstTempC = roundedTemps.first(),
                    lastTempC = roundedTemps.last(),
                    minTempC = roundedTemps.min(),
                    maxTempC = roundedTemps.max(),
                    chosenTempC = chosenTempC,
                )
            }
        }

        // 2. Detect hardware dual-loop limiter (控压限流 / 控流限压)
        val limiterCount = rawSteps.count { it.limiterValue > 0.0 }
        if (limiterCount > 0) {
            issues += DecentTranslationReport.Issue.DualLoopLimiterIgnored(limiterCount)
        }

        // 3. Map each step (handling bloom, low-target clamping, smooth ramps, and dual exits)
        var lowTargetAdjustedCount = 0
        var smoothRampSplitCount = 0
        val mappedStages = mutableListOf<AdvancedCurveProfile.Stage>()

        var prevPump: DecentProfileIr.PumpMode? = null
        var prevTargetVal: Double? = null

        rawSteps.forEach { step ->
            val rawTarget = if (step.pump == DecentProfileIr.PumpMode.FLOW) step.flowMlPerSec else step.pressureBar
            val isPureBloom = (step.pump == DecentProfileIr.PumpMode.FLOW && step.flowMlPerSec <= 0.05) ||
                (step.pump == DecentProfileIr.PumpMode.PRESSURE && step.pressureBar <= 0.2)
            val isUltraLowToBloom = !isPureBloom && rawTarget <= 0.3 && step.seconds > 0.0

            if ((isPureBloom || isUltraLowToBloom) && step.seconds > 0.0) {
                if (isUltraLowToBloom) lowTargetAdjustedCount++
                val sec = step.seconds.roundToInt().coerceIn(
                    AdvancedCurveProfile.MIN_TIME_EXIT_SEC,
                    AdvancedCurveProfile.MAX_TIME_EXIT_SEC,
                )
                mappedStages += AdvancedCurveProfile.Stage(
                    name = step.name,
                    action = AdvancedCurveProfile.StageAction.BLOOM,
                    targetTenths = 0,
                    exitType = AdvancedCurveProfile.ExitConditionType.TIME,
                    exitValue = sec,
                )
                prevPump = null
                prevTargetVal = null
                return@forEach
            }

            val clampedTargetVal = if (rawTarget < 1.0) {
                lowTargetAdjustedCount++
                1.0
            } else {
                rawTarget
            }
            val maxBound = if (step.pump == DecentProfileIr.PumpMode.FLOW) 10.0 else 12.0
            val boundedTargetVal = clampedTargetVal.coerceIn(1.0, maxBound)
            val targetTenths = (boundedTargetVal * 10.0).roundToInt().coerceIn(10, if (step.pump == DecentProfileIr.PumpMode.FLOW) 100 else 120)

            val deltaFromPrev = if (prevPump == step.pump && prevTargetVal != null) {
                boundedTargetVal - prevTargetVal!!
            } else 0.0

            // Smooth ramp handling:
            // - Short pressure ramp-up (<= 12s) -> native PRESSURE_FOLLOW
            // - Longer smooth ramp/decline (|delta| >= 0.8 and seconds >= 6s) -> split into 2..4 staircase steps
            val isShortPressureRampUp = step.transition == DecentProfileIr.TransitionMode.SMOOTH &&
                step.pump == DecentProfileIr.PumpMode.PRESSURE &&
                deltaFromPrev >= 0.8 &&
                step.seconds in 1.0..12.0

            val shouldSplitSmoothRamp = step.transition == DecentProfileIr.TransitionMode.SMOOTH &&
                !isShortPressureRampUp &&
                prevPump == step.pump &&
                prevTargetVal != null &&
                abs(deltaFromPrev) >= 0.8 &&
                step.seconds >= 6.0 &&
                mappedStages.size + 2 <= MAX_STAGES + 4

            if (shouldSplitSmoothRamp) {
                val startVal = prevTargetVal!!
                val desiredParts = when {
                    abs(deltaFromPrev) >= 3.0 && step.seconds >= 18.0 -> 4
                    abs(deltaFromPrev) >= 1.8 && step.seconds >= 10.0 -> 3
                    else -> 2
                }.coerceAtMost(MAX_RAMP_SUBSTEPS)
                val stepSec = (step.seconds / desiredParts).roundToInt().coerceIn(1, 120)
                val stepVol = if (step.volumeMl > 0.0) step.volumeMl / desiredParts else 0.0
                smoothRampSplitCount++
                for (part in 1..desiredParts) {
                    val frac = part.toDouble() / desiredParts.toDouble()
                    val interpVal = (startVal + (boundedTargetVal - startVal) * frac).coerceIn(1.0, maxBound)
                    val interpTenths = (interpVal * 10.0).roundToInt().coerceIn(10, if (step.pump == DecentProfileIr.PumpMode.FLOW) 100 else 120)
                    val isFinalPart = part == desiredParts
                    val action = if (step.pump == DecentProfileIr.PumpMode.FLOW) {
                        AdvancedCurveProfile.StageAction.FLOW
                    } else {
                        AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT
                    }
                    val partName = if (step.name.isBlank()) "" else {
                        "${step.name} $part/$desiredParts".take(AdvancedCurveProfile.MAX_STAGE_NAME_LENGTH)
                    }
                    val partStep = if (isFinalPart) {
                        step.copy(name = partName, seconds = stepSec.toDouble(), volumeMl = stepVol)
                    } else {
                        step.copy(
                            name = partName,
                            seconds = stepSec.toDouble(),
                            volumeMl = stepVol,
                            weightGrams = 0.0,
                            // Keep early-exit sensor triggers on intermediate ramp steps too if threshold is reached early
                            exitTrigger = step.exitTrigger,
                        )
                    }
                    mappedStages += buildMappedStage(partStep, action, interpTenths)
                }
            } else {
                val action = when {
                    step.pump == DecentProfileIr.PumpMode.FLOW -> AdvancedCurveProfile.StageAction.FLOW
                    isShortPressureRampUp -> AdvancedCurveProfile.StageAction.PRESSURE_FOLLOW
                    else -> AdvancedCurveProfile.StageAction.PRESSURE_CONSTANT
                }
                mappedStages += buildMappedStage(step, action, targetTenths)
            }

            prevPump = step.pump
            prevTargetVal = boundedTargetVal
        }

        if (lowTargetAdjustedCount > 0) {
            issues += DecentTranslationReport.Issue.LowTargetAdjusted(lowTargetAdjustedCount)
        }

        // 4. Stage count > 20: attempt merging adjacent low-delta stages; still > 20 -> fail clearly.
        val originalStageCount = mappedStages.size
        val boundedStages = if (mappedStages.size > MAX_STAGES) {
            val merged = mergeStagesToLimit(mappedStages, MAX_STAGES)
            if (merged.size > MAX_STAGES) {
                throw DecentImportError.TooManyStages(originalStageCount)
            }
            issues += DecentTranslationReport.Issue.StagesMergedToLimit(originalStageCount, merged.size)
            merged
        } else {
            mappedStages.toList()
        }

        if (smoothRampSplitCount > 0) {
            issues += DecentTranslationReport.Issue.SmoothRampSplit(smoothRampSplitCount, boundedStages.size)
        }

        // 5. Apply top-level target_weight to the final stage (preserving sensor trigger as secondary OR condition)
        val withTopWeight = applyTopLevelTargetWeight(boundedStages, ir.targetWeightGrams)

        // 6. Enforce strictly monotonic weights & verify/clamp total safety water budget to 500 mL
        var profile = AdvancedCurveProfile(withTopWeight, compensationHundredthsGram = 0).withMonotonicWeights()
        val rawWaterSum = profile.stages.indices.sumOf { profile.effectiveSafetyWaterMl(it) }
        if (rawWaterSum > MAX_SAFE_WATER_BUDGET_ML) {
            profile = clampWaterBudgetToLimit(profile, MAX_SAFE_WATER_BUDGET_ML)
            issues += DecentTranslationReport.Issue.WaterBudgetClamped(rawWaterSum, MAX_SAFE_WATER_BUDGET_ML)
        }
        try {
            profile.validate()
        } catch (e: Exception) {
            throw DecentImportError.InvalidParameters(e.message ?: "Invalid translated profile")
        }

        val doc = CustomCurveDocument(
            id = CustomCurveDocument.newId(),
            name = ir.title.ifBlank { "Decent Profile" }.take(100),
            temperatureC = chosenTempC,
            targetHundredthsGram = profile.finalTargetWeightHundredthsGram,
            controlMode = if (profile.hasFlow && !profile.hasPressure) {
                CustomCurveDocument.ControlMode.FLOW
            } else {
                CustomCurveDocument.ControlMode.PRESSURE
            },
            stages = profile.legacySummaryStages(),
            totalWaterLimitMl = profile.totalSafetyWaterBudgetMl,
            configuration = null,
            category = null,
            advancedProfile = profile,
        ).also { it.validate() }

        return DecentImportedCurve(
            document = doc,
            report = DecentTranslationReport(
                sourceFormat = ir.sourceFormat,
                author = ir.author,
                notes = ir.notes,
                issues = issues,
            ),
        )
    }

    private fun pickMainExtractionTemperature(
        steps: List<DecentProfileIr.StepIr>,
        fallbackTemp: Double?,
    ): Double {
        fun isBloom(s: DecentProfileIr.StepIr): Boolean =
            ((s.pump == DecentProfileIr.PumpMode.FLOW && s.flowMlPerSec <= 0.3) ||
                (s.pump == DecentProfileIr.PumpMode.PRESSURE && s.pressureBar <= 0.3)) && s.seconds > 0.0

        // 1. First high-pressure stage (>= 4 bar)
        val firstHighPressure = steps.firstOrNull {
            !isBloom(it) && it.pump == DecentProfileIr.PumpMode.PRESSURE && it.pressureBar >= 4.0 && it.temperatureC != null
        }
        if (firstHighPressure?.temperatureC != null) return firstHighPressure.temperatureC

        // 2. Longest non-bloom stage with temperature
        val longestNonBloom = steps
            .filter { !isBloom(it) && it.temperatureC != null }
            .maxByOrNull { it.seconds }
        if (longestNonBloom?.temperatureC != null) return longestNonBloom.temperatureC

        // 3. First stage temperature -> profile default -> 93.0°C
        return steps.firstNotNullOfOrNull { it.temperatureC } ?: fallbackTemp ?: 93.0
    }

    private fun buildMappedStage(
        step: DecentProfileIr.StepIr,
        action: AdvancedCurveProfile.StageAction,
        targetTenths: Int,
    ): AdvancedCurveProfile.Stage {
        val sensorCond = step.exitTrigger?.let { tr ->
            when (tr.kind) {
                DecentProfileIr.ExitTriggerKind.PRESSURE_OVER -> AdvancedCurveProfile.ExitCondition(
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_OVER,
                    (tr.value * 10.0).roundToInt().coerceIn(
                        AdvancedCurveProfile.MIN_PRESSURE_EXIT_TENTHS,
                        AdvancedCurveProfile.MAX_PRESSURE_EXIT_TENTHS,
                    ),
                )
                DecentProfileIr.ExitTriggerKind.PRESSURE_UNDER -> AdvancedCurveProfile.ExitCondition(
                    AdvancedCurveProfile.ExitConditionType.PRESSURE_UNDER,
                    (tr.value * 10.0).roundToInt().coerceIn(
                        AdvancedCurveProfile.MIN_PRESSURE_EXIT_TENTHS,
                        AdvancedCurveProfile.MAX_PRESSURE_EXIT_TENTHS,
                    ),
                )
                DecentProfileIr.ExitTriggerKind.FLOW_OVER -> AdvancedCurveProfile.ExitCondition(
                    AdvancedCurveProfile.ExitConditionType.FLOW_OVER,
                    (tr.value * 10.0).roundToInt().coerceIn(
                        AdvancedCurveProfile.MIN_FLOW_EXIT_TENTHS,
                        AdvancedCurveProfile.MAX_FLOW_EXIT_TENTHS,
                    ),
                )
                DecentProfileIr.ExitTriggerKind.FLOW_UNDER -> AdvancedCurveProfile.ExitCondition(
                    AdvancedCurveProfile.ExitConditionType.FLOW_UNDER,
                    (tr.value * 10.0).roundToInt().coerceIn(
                        AdvancedCurveProfile.MIN_FLOW_EXIT_TENTHS,
                        AdvancedCurveProfile.MAX_FLOW_EXIT_TENTHS,
                    ),
                )
            }
        }

        val weightCond = step.weightGrams.takeIf { it >= 0.5 }?.let { g ->
            val hg = (((g * 100.0).roundToInt() + 5) / 10 * 10).coerceIn(
                AdvancedCurveProfile.MIN_WEIGHT_EXIT_HG,
                AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG,
            )
            AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.WEIGHT, hg)
        }

        // Volume in Decent is often 0 (disabled) or a real step volume limit (5..300 mL).
        val waterCond = step.volumeMl.takeIf { it >= 5.0 && it <= 300.0 }?.let { ml ->
            val tenths = (ml.roundToInt() * 10).coerceIn(
                AdvancedCurveProfile.MIN_WATER_EXIT_TENTHS,
                AdvancedCurveProfile.MAX_WATER_EXIT_TENTHS,
            )
            AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.WATER, tenths)
        }

        val secRounded = step.seconds.roundToInt()
        val timeCond = secRounded.takeIf { it >= 1 }?.let { s ->
            AdvancedCurveProfile.ExitCondition(
                AdvancedCurveProfile.ExitConditionType.TIME,
                s.coerceIn(AdvancedCurveProfile.MIN_TIME_EXIT_SEC, AdvancedCurveProfile.MAX_TIME_EXIT_SEC),
            )
        }

        val safetySecFromStep = secRounded.takeIf { it >= AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC }
            ?.coerceIn(AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC, AdvancedCurveProfile.MAX_SAFETY_TIMEOUT_SEC)
        val safetyWaterFromStep = step.volumeMl.roundToInt()
            .takeIf { it >= AdvancedCurveProfile.MIN_SAFETY_WATER_ML }
            ?.coerceIn(AdvancedCurveProfile.MIN_SAFETY_WATER_ML, AdvancedCurveProfile.MAX_SAFETY_WATER_ML)

        var primary: AdvancedCurveProfile.ExitCondition
        var secondary: AdvancedCurveProfile.ExitCondition? = null
        var safetyTimeout: Int? = null
        var safetyWater: Int? = null

        when {
            sensorCond != null -> {
                primary = sensorCond
                when {
                    weightCond != null -> {
                        secondary = weightCond
                        safetyTimeout = safetySecFromStep
                        safetyWater = safetyWaterFromStep
                    }
                    waterCond != null && waterCond.value <= 2500 -> {
                        // Meaningful volume exit alongside sensor exit -> dual OR conditions + timeout guard.
                        secondary = waterCond
                        safetyTimeout = safetySecFromStep
                    }
                    timeCond != null && timeCond.value < AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC -> {
                        // Sub-5s timeout cannot sit in safetyTimeoutSeconds (min 5s), so preserve as secondary TIME.
                        secondary = timeCond
                        safetyWater = safetyWaterFromStep
                    }
                    else -> {
                        safetyTimeout = safetySecFromStep
                        safetyWater = safetyWaterFromStep
                    }
                }
            }
            weightCond != null -> {
                primary = weightCond
                when {
                    waterCond != null && waterCond.value <= 2500 -> {
                        secondary = waterCond
                        safetyTimeout = safetySecFromStep
                    }
                    timeCond != null && timeCond.value < AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC -> {
                        secondary = timeCond
                        safetyWater = safetyWaterFromStep
                    }
                    else -> {
                        safetyTimeout = safetySecFromStep
                        safetyWater = safetyWaterFromStep
                    }
                }
            }
            waterCond != null -> {
                if (timeCond != null && timeCond.value < 60) {
                    primary = timeCond
                    secondary = waterCond
                } else {
                    primary = waterCond
                    safetyTimeout = safetySecFromStep
                }
            }
            timeCond != null -> {
                primary = timeCond
                safetyWater = safetyWaterFromStep
            }
            else -> {
                primary = AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.TIME, 10)
            }
        }

        return AdvancedCurveProfile.Stage(
            name = step.name,
            action = action,
            targetTenths = targetTenths,
            exitType = primary.type,
            exitValue = primary.value,
            safetyTimeoutSeconds = safetyTimeout,
            safetyWaterMl = safetyWater,
            secondaryExitCondition = secondary,
        )
    }

    private fun applyTopLevelTargetWeight(
        stages: List<AdvancedCurveProfile.Stage>,
        targetWeightGrams: Double?,
    ): List<AdvancedCurveProfile.Stage> {
        val g = targetWeightGrams?.takeIf { it >= 0.5 } ?: return stages
        if (stages.isEmpty()) return stages
        val last = stages.last()
        if (last.action == AdvancedCurveProfile.StageAction.BLOOM) return stages
        if (last.weightExitValue != null) return stages

        val weightHg = (((g * 100.0).roundToInt() + 5) / 10 * 10).coerceIn(
            AdvancedCurveProfile.MIN_WEIGHT_EXIT_HG,
            AdvancedCurveProfile.MAX_WEIGHT_EXIT_HG,
        )
        val weightCond = AdvancedCurveProfile.ExitCondition(AdvancedCurveProfile.ExitConditionType.WEIGHT, weightHg)

        val updatedLast = when {
            last.exitType == AdvancedCurveProfile.ExitConditionType.TIME -> {
                val timeout = last.exitValue.coerceIn(
                    AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC,
                    AdvancedCurveProfile.MAX_SAFETY_TIMEOUT_SEC,
                )
                last.copy(
                    exitType = weightCond.type,
                    exitValue = weightCond.value,
                    safetyTimeoutSeconds = last.safetyTimeoutSeconds ?: timeout,
                )
            }
            last.exitType.isSensorTrigger -> {
                // Keep sensor trigger + final stop weight as dual OR conditions (weight as primary so target pill works).
                val timeout = last.safetyTimeoutSeconds
                    ?: last.secondaryExitCondition?.takeIf { it.type == AdvancedCurveProfile.ExitConditionType.TIME }?.value
                        ?.coerceIn(AdvancedCurveProfile.MIN_SAFETY_TIMEOUT_SEC, AdvancedCurveProfile.MAX_SAFETY_TIMEOUT_SEC)
                last.copy(
                    exitType = weightCond.type,
                    exitValue = weightCond.value,
                    secondaryExitCondition = last.primaryExitCondition,
                    safetyTimeoutSeconds = timeout,
                )
            }
            last.exitType == AdvancedCurveProfile.ExitConditionType.WATER -> {
                val waterMl = (last.exitValue / 10).coerceIn(
                    AdvancedCurveProfile.MIN_SAFETY_WATER_ML,
                    AdvancedCurveProfile.MAX_SAFETY_WATER_ML,
                )
                last.copy(
                    exitType = weightCond.type,
                    exitValue = weightCond.value,
                    safetyWaterMl = last.safetyWaterMl ?: waterMl,
                )
            }
            else -> last
        }
        return stages.dropLast(1) + updatedLast
    }

    private fun mergeStagesToLimit(
        stages: List<AdvancedCurveProfile.Stage>,
        maxStages: Int,
    ): List<AdvancedCurveProfile.Stage> {
        val list = stages.toMutableList()
        while (list.size > maxStages) {
            // Find adjacent pair with same non-bloom action and smallest target difference (<= 1.0 bar / <= 0.6 mL/s)
            var bestIdx = -1
            var bestDelta = Int.MAX_VALUE
            for (i in 0 until list.lastIndex) {
                val a = list[i]
                val b = list[i + 1]
                if (a.action.isBloom || b.action.isBloom) continue
                val sameFamily = (a.action.isPressure && b.action.isPressure) || (a.action.isFlow && b.action.isFlow)
                if (!sameFamily) continue
                // Never merge away a weight exit on stage a if stage b also has a weight exit
                if (a.weightExitValue != null && b.weightExitValue != null) continue
                val delta = abs(a.targetTenths - b.targetTenths)
                val maxAllowedDelta = if (a.action.isFlow) 10 else 15
                if (delta <= maxAllowedDelta && delta < bestDelta) {
                    bestDelta = delta
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            val a = list[bestIdx]
            val b = list[bestIdx + 1]
            val avgTarget = ((a.targetTenths + b.targetTenths) / 2)
                .coerceIn(10, if (a.action.isFlow) 100 else 120)
            val merged = when {
                a.exitType == AdvancedCurveProfile.ExitConditionType.TIME &&
                    b.exitType == AdvancedCurveProfile.ExitConditionType.TIME &&
                    a.secondaryExitCondition == null && b.secondaryExitCondition == null ->
                    b.copy(
                        name = a.name.ifBlank { b.name },
                        targetTenths = avgTarget,
                        exitValue = (a.exitValue + b.exitValue).coerceIn(1, AdvancedCurveProfile.MAX_TIME_EXIT_SEC),
                    )
                else -> b.copy(
                    name = b.name.ifBlank { a.name },
                    targetTenths = avgTarget,
                )
            }
            list[bestIdx] = merged
            list.removeAt(bestIdx + 1)
        }
        return list
    }

    private fun clampWaterBudgetToLimit(
        profile: AdvancedCurveProfile,
        maxBudgetMl: Int,
    ): AdvancedCurveProfile {
        val effWaters = profile.stages.indices.map { profile.effectiveSafetyWaterMl(it) }
        val total = effWaters.sum().coerceAtLeast(1)
        if (total <= maxBudgetMl) return profile
        val scale = maxBudgetMl.toDouble() / total.toDouble()
        val adjusted = profile.stages.mapIndexed { idx, st ->
            if (st.action.isBloom) st
            else {
                val scaled = (effWaters[idx] * scale).toInt()
                    .coerceIn(AdvancedCurveProfile.MIN_SAFETY_WATER_ML, AdvancedCurveProfile.MAX_SAFETY_WATER_ML)
                st.copy(safetyWaterMl = scaled)
            }
        }
        return profile.copy(stages = adjusted)
    }

    private fun optFiniteDouble(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        }
        return value?.takeIf { it.isFinite() }
    }
}
