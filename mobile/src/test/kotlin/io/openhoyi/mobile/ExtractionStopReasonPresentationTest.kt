package io.openhoyi.mobile

import io.openhoyi.session.StopReason
import org.junit.Assert.*
import org.junit.Test

class ExtractionStopReasonPresentationTest {
    @Test
    fun mapsAllStopReasonsAndSequenceTerminalReasonsWithoutFallingBackToUnknown() {
        val expectedMappings = mapOf(
            StopReason.TARGET_WEIGHT.name to R.string.extraction_stop_target,
            StopReason.STAGE_COMPLETE.name to R.string.extraction_stop_stage_complete,
            StopReason.SCALE_UNAVAILABLE.name to R.string.extraction_stop_scale,
            StopReason.TARE_UNCONFIRMED.name to R.string.extraction_stop_tare,
            StopReason.START_CONDITIONS_CHANGED.name to R.string.extraction_stop_changed,
            StopReason.MANUAL.name to R.string.extraction_stop_manual,
            "目标液重停机" to R.string.extraction_stop_target,
            "手动停止" to R.string.extraction_stop_manual,
            SequenceExecutionController.REASON_COMPLETED to R.string.extraction_stop_sequence_completed,
            SequenceExecutionController.REASON_NEXT_RUN_NOT_STARTED to R.string.extraction_stop_sequence_next_not_started,
            SequenceExecutionController.REASON_NEXT_RUN_CONDITIONS_NOT_MET to R.string.extraction_stop_sequence_next_conditions_not_met,
            SequenceExecutionController.REASON_NEXT_RUN_UNKNOWN to R.string.extraction_stop_sequence_next_unknown,
            SequenceExecutionController.REASON_SUB_RUN_UNKNOWN to R.string.extraction_stop_sequence_sub_unknown,
            SequenceExecutionController.REASON_INTER_POUR_DISCONNECTED to R.string.extraction_stop_sequence_disconnected,
            SequenceExecutionController.REASON_CONNECTION_UNAVAILABLE to R.string.extraction_stop_sequence_disconnected,
            SequenceExecutionController.REASON_DEVICE_STATE_CHANGED to R.string.extraction_stop_sequence_device_changed,
            SequenceExecutionController.REASON_INTER_POUR_PREHEAT_UNKNOWN to R.string.extraction_stop_sequence_preheat_unknown,
            SequenceExecutionController.REASON_INTER_POUR_PREHEAT_NOT_SENT to R.string.extraction_stop_sequence_preheat_not_sent,
            SequenceExecutionController.REASON_INTER_POUR_TEMP_TIMEOUT to R.string.extraction_stop_sequence_temp_timeout,
            SequenceExecutionController.REASON_INTER_POUR_HEATING_OFF to R.string.extraction_stop_sequence_heating_off,
            SequenceExecutionController.REASON_INTER_POUR_FW114_CAP to R.string.extraction_stop_sequence_fw114_cap,
        )

        for (stopReason in StopReason.entries) {
            assertTrue("Missing StopReason.${stopReason.name} in test matrix", stopReason.name in expectedMappings)
        }

        for ((raw, expectedRes) in expectedMappings) {
            assertEquals("Unexpected labelResOrNull for '$raw'", expectedRes, ExtractionStopReasonPresentation.labelResOrNull(raw))
            assertEquals("Unexpected labelRes for '$raw'", expectedRes, ExtractionStopReasonPresentation.labelRes(raw))
            assertNotEquals("'$raw' must not fall back to extraction_stop_unknown", R.string.extraction_stop_unknown, expectedRes)
        }

        assertNull(ExtractionStopReasonPresentation.labelResOrNull("unrecognized-reason"))
        assertEquals(R.string.extraction_stop_unknown, ExtractionStopReasonPresentation.labelRes("unrecognized-reason"))
    }
}
