package io.openhoyi.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiChatUxImprovementsTest {
    @Test fun cameraFileNameValidationRejectsTraversalAndUnexpectedNames() {
        val generated = AiAttachmentCameraPolicy.newFileName()
        assertTrue(AiAttachmentCameraPolicy.isValidFileName(generated))
        assertFalse(AiAttachmentCameraPolicy.isValidFileName(null))
        assertFalse(AiAttachmentCameraPolicy.isValidFileName(""))
        assertFalse(AiAttachmentCameraPolicy.isValidFileName("../$generated"))
        assertFalse(AiAttachmentCameraPolicy.isValidFileName("photo-1234.jpg"))
        assertFalse(AiAttachmentCameraPolicy.isValidFileName(generated.replace(".jpg", ".png")))
    }

    @Test fun cameraGateEnforcesBusyModelCountAndSessionBoundaries() {
        assertEquals(
            AiAttachmentCameraPolicy.Gate.IGNORE,
            AiAttachmentCameraPolicy.gate(busy = true, attachmentBusy = false, dialogOpen = false, modelId = AiModelPolicy.FLASH, existingCount = 0, hasEpoch = true),
        )
        assertEquals(
            AiAttachmentCameraPolicy.Gate.IGNORE,
            AiAttachmentCameraPolicy.gate(busy = false, attachmentBusy = true, dialogOpen = false, modelId = AiModelPolicy.FLASH, existingCount = 0, hasEpoch = true),
        )
        assertEquals(
            AiAttachmentCameraPolicy.Gate.IGNORE,
            AiAttachmentCameraPolicy.gate(busy = false, attachmentBusy = false, dialogOpen = true, modelId = AiModelPolicy.FLASH, existingCount = 0, hasEpoch = true),
        )
        assertEquals(
            AiAttachmentCameraPolicy.Gate.MODEL_UNSUPPORTED,
            AiAttachmentCameraPolicy.gate(busy = false, attachmentBusy = false, dialogOpen = false, modelId = AiModelPolicy.PRO, existingCount = 0, hasEpoch = true),
        )
        assertEquals(
            AiAttachmentCameraPolicy.Gate.LIMIT_REACHED,
            AiAttachmentCameraPolicy.gate(busy = false, attachmentBusy = false, dialogOpen = false, modelId = AiModelPolicy.FLASH, existingCount = AiAttachmentPolicy.MAX_COUNT, hasEpoch = true),
        )
        assertEquals(
            AiAttachmentCameraPolicy.Gate.SESSION_UNAVAILABLE,
            AiAttachmentCameraPolicy.gate(busy = false, attachmentBusy = false, dialogOpen = false, modelId = AiModelPolicy.FLASH, existingCount = 0, hasEpoch = false),
        )
        assertEquals(
            AiAttachmentCameraPolicy.Gate.READY,
            AiAttachmentCameraPolicy.gate(busy = false, attachmentBusy = false, dialogOpen = false, modelId = AiModelPolicy.FLASH, existingCount = 2, hasEpoch = true),
        )
    }

    @Test fun scrollPolicyJumpsToLatestOnlyOnFreshEntryWithContent() {
        assertFalse(AiChatScrollPolicy.shouldScrollToLatestOnEntry(freshSession = true, lineCount = 0, hasUnfinished = false))
        assertTrue(AiChatScrollPolicy.shouldScrollToLatestOnEntry(freshSession = true, lineCount = 2, hasUnfinished = false))
        assertTrue(AiChatScrollPolicy.shouldScrollToLatestOnEntry(freshSession = true, lineCount = 0, hasUnfinished = true))
        assertFalse(AiChatScrollPolicy.shouldScrollToLatestOnEntry(freshSession = false, lineCount = 10, hasUnfinished = false))
        assertFalse(AiChatScrollPolicy.shouldScrollToLatestOnEntry(freshSession = false, lineCount = 2, hasUnfinished = true))
    }

    @Test fun bottomScrollYClampsToNonNegativeBottomOffset() {
        assertEquals(0, AiChatScrollPolicy.bottomScrollY(contentHeight = 600, viewportHeight = 900))
        assertEquals(1180, AiChatScrollPolicy.bottomScrollY(contentHeight = 2180, viewportHeight = 1000))
        assertEquals(1200, AiChatScrollPolicy.bottomScrollY(contentHeight = 2180, viewportHeight = 1000, paddingTop = 8, paddingBottom = 12))
    }

    @Test fun promptTemplatesCoverCoreCapabilitiesAndPromptOverwritePolicy() {
        assertEquals(7, AiPromptTemplates.all.size)
        assertEquals(7, AiPromptTemplates.all.map { it.id }.toSet().size)

        val template = "我想新建或调整一条萃取曲线，豆子和期望口感是：，请生成可核对保存的曲线草稿。"
        assertEquals(AiPromptTemplates.ApplyAction.INSERT_DIRECTLY, AiPromptTemplates.applyAction("", template))
        assertEquals(AiPromptTemplates.ApplyAction.INSERT_DIRECTLY, AiPromptTemplates.applyAction("   \n ", template))
        assertEquals(AiPromptTemplates.ApplyAction.NO_OP, AiPromptTemplates.applyAction(template, template))
        assertEquals(AiPromptTemplates.ApplyAction.CONFIRM_OVERWRITE, AiPromptTemplates.applyAction("自己写的草稿", template))
        assertEquals(AiPromptTemplates.ApplyAction.CONFIRM_OVERWRITE, AiPromptTemplates.applyAction("另一个模板", template))

        val zhCursor = AiPromptTemplates.cursorIndex(template)
        assertEquals("我想新建或调整一条萃取曲线，豆子和期望口感是：", template.substring(0, zhCursor))

        val enTemplate = "I want to create or tweak an extraction curve. Bean and target taste: , please generate a curve draft I can review and save."
        val enCursor = AiPromptTemplates.cursorIndex(enTemplate)
        assertEquals("I want to create or tweak an extraction curve. Bean and target taste: ", enTemplate.substring(0, enCursor))

        val plain = "看看我现有的咖啡豆库存，结合豆子特点推荐一条合适的萃取曲线。"
        assertEquals(plain.length, AiPromptTemplates.cursorIndex(plain))
    }
}
