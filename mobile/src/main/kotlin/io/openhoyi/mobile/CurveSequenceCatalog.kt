package io.openhoyi.mobile

import android.content.Context

/**
 * Curated starter pour-over templates so users can immediately browse, run, or copy-edit
 * multi-pour recipes right from the Curve Library without configuring from scratch.
 */
internal object CurveSequenceCatalog {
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

    fun preparationNoteRes(doc: CurveSequenceDocument): Int? {
        val byId = Preset.entries.firstOrNull { it.id == doc.id }?.preparationNoteRes
        if (byId != null) return byId
        val auto = doc.autoPour ?: return null
        return Preset.entries.firstOrNull { it.config == auto }?.preparationNoteRes
    }

    fun builtInItems(context: Context): List<CurveLibraryItem> = Preset.entries.map { preset ->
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
