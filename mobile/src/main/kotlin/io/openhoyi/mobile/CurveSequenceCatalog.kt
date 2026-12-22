package io.openhoyi.mobile

import android.content.Context
import java.util.Locale
import java.util.UUID
import kotlin.math.max

/**
 * Curated starter pour-over templates so users can immediately browse, run, or copy-edit
 * multi-pour recipes right from the Curve Library without configuring from scratch.
 */
internal object CurveSequenceCatalog {
    data class PourSpec(
        val label: String,
        val volumeMl: Int,
        val temperatureC: Int,
        val flowTenthsMlPerSecond: Int,
        val restAfterSeconds: Int,
    )

    enum class Preset(
        val id: String,
        val nameRes: Int,
        val shortLabelRes: Int,
        val config: CurveSequenceDocument.AutoPourConfig,
        val targetHundredthsGram: Int = 0,
        val preparationNoteRes: Int? = null,
    ) {
        LIGHT_FIVE(
            id = "seq-preset-light-five-pour",
            nameRes = R.string.sequence_preset_light_five_name,
            shortLabelRes = R.string.sequence_preset_light_short,
            config = CurveSequenceDocument.AutoPourConfig(
                pours = 5,
                waterPerPourMl = 45,
                firstPourMl = null,
                flowTenthsMlPerSecond = 40,
                cycleEverySeconds = 30,
                firstCycleSeconds = null,
                startTemperatureC = 93,
                laterTemperatureC = null,
                changeAtPour = 3,
                doseTenthsGram = 150,
            ),
        ),
        HYBRID_TEMP_DROP(
            id = "seq-preset-hybrid-temp-drop",
            nameRes = R.string.sequence_preset_hybrid_name,
            shortLabelRes = R.string.sequence_preset_hybrid_short,
            config = CurveSequenceDocument.AutoPourConfig(
                pours = 5,
                waterPerPourMl = 45,
                firstPourMl = 50,
                flowTenthsMlPerSecond = 40,
                cycleEverySeconds = 30,
                firstCycleSeconds = 35,
                startTemperatureC = 96,
                laterTemperatureC = 90,
                changeAtPour = 3,
                doseTenthsGram = 150,
            ),
        ),
        KASUYA_TEN_POUR(
            id = "seq-preset-kasuya-ten-pour",
            nameRes = R.string.sequence_preset_kasuya_ten_name,
            shortLabelRes = R.string.sequence_preset_kasuya_ten_short,
            config = CurveSequenceDocument.AutoPourConfig(
                pours = 10,
                waterPerPourMl = 30,
                firstPourMl = null,
                flowTenthsMlPerSecond = 50,
                cycleEverySeconds = 15,
                firstCycleSeconds = 30,
                startTemperatureC = 95,
                laterTemperatureC = null,
                changeAtPour = 3,
                doseTenthsGram = 200,
            ),
            preparationNoteRes = R.string.sequence_preset_kasuya_ten_note,
        ),
        DARK_GENTLE(
            id = "seq-preset-dark-four-pour",
            nameRes = R.string.sequence_preset_dark_name,
            shortLabelRes = R.string.sequence_preset_dark_short,
            config = CurveSequenceDocument.AutoPourConfig(
                pours = 4,
                waterPerPourMl = 50,
                firstPourMl = 40,
                flowTenthsMlPerSecond = 30,
                cycleEverySeconds = 30,
                firstCycleSeconds = 35,
                startTemperatureC = 88,
                laterTemperatureC = null,
                changeAtPour = 3,
                doseTenthsGram = 150,
            ),
        ),
        FAST_THREE(
            id = "seq-preset-fast-three-pour",
            nameRes = R.string.sequence_preset_fast_name,
            shortLabelRes = R.string.sequence_preset_fast_short,
            config = CurveSequenceDocument.AutoPourConfig(
                pours = 3,
                waterPerPourMl = 75,
                firstPourMl = 60,
                flowTenthsMlPerSecond = 50,
                cycleEverySeconds = 25,
                firstCycleSeconds = 30,
                startTemperatureC = 92,
                laterTemperatureC = null,
                changeAtPour = 2,
                doseTenthsGram = 140,
            ),
        );

        fun document(context: Context): CurveSequenceDocument = CurveSequenceDocument(
            id = id,
            name = context.getString(nameRes),
            targetHundredthsGram = targetHundredthsGram,
            mode = CurveSequenceDocument.Mode.AUTO_POUR,
            autoPour = config,
        ).also { it.validate() }
    }

    /**
     * Built-in general-purpose xBloom reference recipes adapted to OpenHOYI multi-stage
     * pour-over sequences. Every template enforces >= 80°C and <= 5°C temperature span.
     */
    enum class XBloomPreset(
        val id: String,
        val nameRes: Int,
        val doseTenthsGram: Int,
        val noteRes: Int,
        val pours: List<PourSpec>,
    ) {
        LIGHT_ROAST(
            id = "seq-preset-xbloom-light-roast",
            nameRes = R.string.sequence_preset_xbloom_light_name,
            doseTenthsGram = 150,
            noteRes = R.string.sequence_preset_xbloom_light_note,
            pours = listOf(
                PourSpec("Bloom", 50, 93, 30, 11),
                PourSpec("Pour 1", 65, 95, 35, 10),
                PourSpec("Pour 2", 65, 94, 35, 8),
                PourSpec("Pour 3", 60, 93, 35, 5),
            ),
        ),
        MEDIUM_ROAST(
            id = "seq-preset-xbloom-medium-roast",
            nameRes = R.string.sequence_preset_xbloom_medium_name,
            doseTenthsGram = 150,
            noteRes = R.string.sequence_preset_xbloom_medium_note,
            pours = listOf(
                PourSpec("Bloom", 50, 92, 30, 11),
                PourSpec("Pour 1", 70, 91, 35, 11),
                PourSpec("Pour 2", 65, 90, 35, 11),
                PourSpec("Pour 3", 55, 90, 35, 6),
            ),
        ),
        DARK_ROAST(
            id = "seq-preset-xbloom-dark-roast",
            nameRes = R.string.sequence_preset_xbloom_dark_name,
            doseTenthsGram = 150,
            noteRes = R.string.sequence_preset_xbloom_dark_note,
            pours = listOf(
                PourSpec("Bloom", 40, 88, 30, 12),
                PourSpec("Pour 1", 90, 90, 35, 12),
                PourSpec("Pour 2", 60, 88, 35, 11),
                PourSpec("Pour 3", 50, 88, 35, 5),
            ),
        ),
        OMNI_DRIPPER(
            id = "seq-preset-xbloom-omni-dripper",
            nameRes = R.string.sequence_preset_xbloom_omni_name,
            doseTenthsGram = 150,
            noteRes = R.string.sequence_preset_xbloom_omni_note,
            pours = listOf(
                PourSpec("Bloom", 50, 93, 30, 15),
                PourSpec("Pour 1", 80, 93, 35, 12),
                PourSpec("Pour 2", 65, 93, 35, 8),
                PourSpec("Pour 3", 60, 93, 35, 5),
            ),
        ),
        ICED_BREW(
            id = "seq-preset-xbloom-iced-brew",
            nameRes = R.string.sequence_preset_xbloom_iced_name,
            doseTenthsGram = 150,
            noteRes = R.string.sequence_preset_xbloom_iced_note,
            pours = listOf(
                PourSpec("Bloom", 50, 92, 30, 12),
                PourSpec("Pour 1", 50, 92, 35, 12),
                PourSpec("Pour 2", 50, 92, 35, 7),
                PourSpec("Pour 3", 60, 92, 35, 5),
            ),
        );

        fun document(context: Context): CurveSequenceDocument =
            buildDocument(name = context.getString(nameRes), brewNote = context.getString(noteRes))

        internal fun buildDocument(name: String, brewNote: String): CurveSequenceDocument =
            buildCustomGroupDocument(id, name, doseTenthsGram, brewNote, pours)
    }

    /**
     * Built-in Decent Filter3 15g adaptation (unofficial 15/22 scaling of DE1 Filter3).
     * Flow steps below OpenHOYI's 1.0 mL/s floor (0.75 mL/s) run at 1.0 mL/s with
     * cycle-matched rests to preserve the exact 216 mL total water and stage rhythm.
     */
    enum class DecentPreset(
        val id: String,
        val nameRes: Int,
        val doseTenthsGram: Int,
        val noteRes: Int,
        val pours: List<PourSpec>,
    ) {
        FILTER3_15G(
            id = "seq-preset-decent-filter3-15g",
            nameRes = R.string.sequence_preset_decent_filter3_15g_name,
            doseTenthsGram = 150,
            noteRes = R.string.sequence_preset_decent_filter3_15g_note,
            pours = listOf(
                PourSpec("Prewet", 51, 94, 34, 30),
                PourSpec("Wet 1a", 23, 92, 10, 7),
                PourSpec("Wet 1b", 22, 92, 10, 8),
                PourSpec("Wet 2", 45, 90, 10, 15),
                PourSpec("Wet 3", 75, 88, 10, 10),
            ),
        );

        fun document(context: Context): CurveSequenceDocument =
            buildDocument(name = context.getString(nameRes), brewNote = context.getString(noteRes))

        internal fun buildDocument(name: String, brewNote: String): CurveSequenceDocument =
            buildCustomGroupDocument(id, name, doseTenthsGram, brewNote, pours)
    }

    private fun buildCustomGroupDocument(
        id: String,
        name: String,
        doseTenthsGram: Int,
        brewNote: String,
        pours: List<PourSpec>,
    ): CurveSequenceDocument {
        val steps = pours.mapIndexed { index, spec ->
            val firstHalfMl = max(1, spec.volumeMl / 2)
            val secondHalfMl = max(1, spec.volumeMl - firstHalfMl)
            val stepCurve = CustomCurveDocument(
                id = "draft-${UUID.nameUUIDFromBytes("$id-pour-$index".toByteArray(Charsets.UTF_8))}",
                name = "$name #${index + 1}",
                temperatureC = spec.temperatureC,
                targetHundredthsGram = 0,
                controlMode = CustomCurveDocument.ControlMode.FLOW,
                stages = listOf(
                    CustomCurveDocument.Stage(spec.flowTenthsMlPerSecond, firstHalfMl * 10),
                    CustomCurveDocument.Stage(spec.flowTenthsMlPerSecond, secondHalfMl * 10),
                ),
                totalWaterLimitMl = spec.volumeMl,
                configuration = CustomCurveDocument.Configuration(
                    pressureLogic = false,
                    variableFlowLogic = true,
                    firstSegmentFlowMode = true,
                    preinfusionSeconds = 0,
                    firstDurationSeconds = 0,
                    compensationHundredthsGram = 0,
                    inactiveStages = listOf(CustomCurveDocument.Stage(0, 0), CustomCurveDocument.Stage(0, 0)),
                ),
            )
            CurveSequenceDocument.GroupStep(
                sourceCurveId = null,
                stepName = String.format(Locale.ROOT, "%s (%d mL)", spec.label, spec.volumeMl),
                curve = stepCurve,
                repeatCount = 1,
                restAfterSeconds = spec.restAfterSeconds.coerceIn(CurveSequenceDocument.MIN_SETTLE_SECONDS, 180),
            )
        }
        return CurveSequenceDocument(
            id = id,
            name = name,
            targetHundredthsGram = 0,
            mode = CurveSequenceDocument.Mode.CUSTOM_GROUP,
            customGroup = CurveSequenceDocument.CustomGroupConfig(steps = steps, groupRepeatCount = 1),
            doseTenthsGram = doseTenthsGram,
            brewNote = brewNote,
        ).also { it.validate() }
    }

    fun preparationNoteRes(doc: CurveSequenceDocument): Int? {
        val byId = Preset.entries.firstOrNull { it.id == doc.id }?.preparationNoteRes
        if (byId != null) return byId
        val auto = doc.autoPour ?: return null
        return Preset.entries.firstOrNull { it.config == auto }?.preparationNoteRes
    }

    fun builtInItems(context: Context): List<CurveLibraryItem> =
        Preset.entries.map { preset ->
            val doc = preset.document(context)
            CurveLibraryItem(
                id = doc.id,
                name = doc.name,
                category = CurveCategoryFilter.SEQUENCE.legacyKey,
                details = "",
                controlProfile = null,
                sequenceDocument = doc,
            )
        } + XBloomPreset.entries.map { preset ->
            val doc = preset.document(context)
            CurveLibraryItem(
                id = doc.id,
                name = doc.name,
                category = CurveCategoryFilter.SEQUENCE.legacyKey,
                details = "",
                controlProfile = null,
                sequenceDocument = doc,
            )
        } + DecentPreset.entries.map { preset ->
            val doc = preset.document(context)
            CurveLibraryItem(
                id = doc.id,
                name = doc.name,
                category = CurveCategoryFilter.SEQUENCE.legacyKey,
                details = "",
                controlProfile = null,
                sequenceDocument = doc,
            )
        }
}
