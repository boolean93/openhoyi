package io.openhoyi.mobile

import org.junit.Assert.*
import org.junit.Test

class AiChatPendingDraftTest {
    @Test fun sendClearsComposerAndShowsPendingUntilAtomicCommit() {
        val state = AiChatPendingDraft().apply { draft = "First question" }
        assertTrue(state.begin(state.draft))
        assertEquals("", state.draft)
        assertEquals("First question", state.pending)
        assertFalse(state.begin("duplicate"))
        assertEquals("First question", state.release())
        assertNull(state.pending)
        assertEquals("", state.draft)
    }

    @Test fun interruptionSeparatesTheSentQuestionFromTheNextDraft() {
        val state = AiChatPendingDraft()
        assertTrue(state.begin("first question"))
        state.draft = "next draft"
        assertEquals("first question", state.release())
        assertEquals("next draft", state.draft)
        assertNull(state.pending)
    }

    @Test fun conversationSwitchDiscardsPendingAndBlankOrRepeatedSendCannotStart() {
        val state = AiChatPendingDraft()
        assertFalse(state.begin(" \n "))
        assertTrue(state.begin("old conversation"))
        assertFalse(state.begin("second while busy"))
        state.clear()
        assertNull(state.pending)
        assertEquals("", state.draft)
        assertTrue(state.begin("new conversation"))
        assertEquals("new conversation", state.pending)
    }
}
