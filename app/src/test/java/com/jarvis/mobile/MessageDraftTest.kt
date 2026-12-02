package com.jarvis.mobile

import org.junit.Assert.*
import org.junit.Test

class MessageDraftTest {
    @Test fun `send requires the intended conversation and unchanged dictated text`() {
        val draft = MessageDraft("Alex Work", "Meet at 7")
        assertTrue(draft.matches("alex work", "Meet at 7"))
        assertFalse(draft.matches("Alex", "Meet at 7"))
        assertFalse(draft.matches("Alex Work", "Meet at 8"))
        assertFalse(draft.matches(null, "Meet at 7"))
        assertFalse(draft.matches("Alex Work", null))
    }
}
