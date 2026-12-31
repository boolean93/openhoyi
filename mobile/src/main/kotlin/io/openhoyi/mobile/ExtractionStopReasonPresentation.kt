package io.openhoyi.mobile

import androidx.annotation.StringRes
import io.openhoyi.session.StopReason

/** Maps single-shot [StopReason] and sequence `terminalReason` values to user-facing labels. */
internal object ExtractionStopReasonPresentation {
    @StringRes
    fun labelResOrNull(reason: String): Int? = when (reason) {
        StopReason.TARGET_WEIGHT.name, "目标液重停机" -> R.string.extraction_stop_target
        StopReason.STAGE_COMPLETE.name -> R.string.extraction_stop_stage_complete
        StopReason.SCALE_UNAVAILABLE.name -> R.string.extraction_stop_scale
        StopReason.TARE_UNCONFIRMED.name -> R.string.extraction_stop_tare
        StopReason.START_CONDITIONS_CHANGED.name -> R.string.extraction_stop_changed
        StopReason.MANUAL.name, "手动停止" -> R.string.extraction_stop_manual
        SequenceExecutionController.REASON_COMPLETED -> R.string.extraction_stop_sequence_completed
        SequenceExecutionController.REASON_NEXT_RUN_NOT_STARTED -> R.string.extraction_stop_sequence_next_not_started
        SequenceExecutionController.REASON_NEXT_RUN_CONDITIONS_NOT_MET -> R.string.extraction_stop_sequence_next_conditions_not_met
        SequenceExecutionController.REASON_NEXT_RUN_UNKNOWN -> R.string.extraction_stop_sequence_next_unknown
        SequenceExecutionController.REASON_SUB_RUN_UNKNOWN -> R.string.extraction_stop_sequence_sub_unknown
        SequenceExecutionController.REASON_INTER_POUR_DISCONNECTED,
        SequenceExecutionController.REASON_CONNECTION_UNAVAILABLE -> R.string.extraction_stop_sequence_disconnected
        SequenceExecutionController.REASON_DEVICE_STATE_CHANGED -> R.string.extraction_stop_sequence_device_changed
        SequenceExecutionController.REASON_INTER_POUR_PREHEAT_UNKNOWN -> R.string.extraction_stop_sequence_preheat_unknown
        SequenceExecutionController.REASON_INTER_POUR_PREHEAT_NOT_SENT -> R.string.extraction_stop_sequence_preheat_not_sent
        SequenceExecutionController.REASON_INTER_POUR_TEMP_TIMEOUT -> R.string.extraction_stop_sequence_temp_timeout
        SequenceExecutionController.REASON_INTER_POUR_HEATING_OFF -> R.string.extraction_stop_sequence_heating_off
        SequenceExecutionController.REASON_INTER_POUR_FW114_CAP -> R.string.extraction_stop_sequence_fw114_cap
        else -> null
    }

    @StringRes
    fun labelRes(reason: String): Int = labelResOrNull(reason) ?: R.string.extraction_stop_unknown

    @StringRes
    fun preflightAbortMessageRes(reason: StopReason): Int = when (reason) {
        StopReason.START_CONDITIONS_CHANGED -> R.string.service_event_conditions_changed
        StopReason.TARE_UNCONFIRMED -> R.string.service_event_tare_unconfirmed
        StopReason.SCALE_UNAVAILABLE -> R.string.extraction_stop_scale
        else -> labelRes(reason.name)
    }
}
