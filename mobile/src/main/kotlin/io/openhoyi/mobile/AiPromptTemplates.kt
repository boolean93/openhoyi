package io.openhoyi.mobile

/** Guided prompt templates mapped to HOYI.AI's real local/vision/tool capabilities. */
internal data class AiPromptTemplate(
    val id: String,
    val labelRes: Int,
    val promptRes: Int,
)

internal object AiPromptTemplates {
    enum class ApplyAction { INSERT_DIRECTLY, CONFIRM_OVERWRITE, NO_OP }

    val all: List<AiPromptTemplate> = listOf(
        AiPromptTemplate("bean_bag", R.string.ai_template_bean_bag_label, R.string.ai_template_bean_bag_prompt),
        AiPromptTemplate("recommend_curve", R.string.ai_template_recommend_curve_label, R.string.ai_template_recommend_curve_prompt),
        AiPromptTemplate("review_latest", R.string.ai_template_review_latest_label, R.string.ai_template_review_latest_prompt),
        AiPromptTemplate("compare_shots", R.string.ai_template_compare_shots_label, R.string.ai_template_compare_shots_prompt),
        AiPromptTemplate("custom_curve", R.string.ai_template_custom_curve_label, R.string.ai_template_custom_curve_prompt),
        AiPromptTemplate("sequence", R.string.ai_template_sequence_label, R.string.ai_template_sequence_prompt),
        AiPromptTemplate("machine_check", R.string.ai_template_machine_check_label, R.string.ai_template_machine_check_prompt),
    )

    fun applyAction(currentDraft: String, templateText: String): ApplyAction = when {
        currentDraft == templateText -> ApplyAction.NO_OP
        currentDraft.isBlank() -> ApplyAction.INSERT_DIRECTLY
        else -> ApplyAction.CONFIRM_OVERWRITE
    }

    /** Places the cursor inside a guided fill-in slot (`：，` / `: ,`) when present, otherwise at the end. */
    fun cursorIndex(templateText: String): Int {
        val zhSlot = templateText.indexOf("：，")
        if (zhSlot >= 0) return zhSlot + 1
        val enSlot = templateText.indexOf(": ,")
        if (enSlot >= 0) return enSlot + 2
        return templateText.length
    }
}
