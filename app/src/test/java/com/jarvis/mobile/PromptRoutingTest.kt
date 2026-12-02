package com.jarvis.mobile

import org.junit.Assert.*
import org.junit.Test

class PromptRoutingTest {
    @Test fun `unrelated screen labels do not load extra guides`() {
        val clean = buildSystemPrompt("set an alarm tomorrow at seven", "")
        val noisy = buildSystemPrompt("set an alarm tomorrow at seven",
            "Current app: com.jarvis.mobile; on screen: codex, git, camera, notes, calendar")
        assertEquals(clean, noisy)
        assertFalse(noisy.contains("The laptop is a separate machine"))
    }

    @Test fun `a followup uses app identity without dragging in the last answer`() {
        val prompt = buildSystemPrompt("send it again",
            "Conversation context — last app: whatsapp; last answer: code a python camera project\n" +
                "Current app: com.whatsapp; on screen: git repository")
        assertTrue(prompt.contains("Messaging and calling someone ALWAYS"))
        assertFalse(prompt.contains("The laptop is a separate machine"))
    }
}
