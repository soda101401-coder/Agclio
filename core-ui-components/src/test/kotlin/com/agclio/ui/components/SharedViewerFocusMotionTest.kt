package com.agclio.ui.components

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import org.junit.Assert.*
import org.junit.Test

class SharedViewerFocusMotionTest {
    private val base = ChatMessage(conversationId = "room", role = MessageRole.ASSISTANT, content = "正文")

    @Test fun plainBodyAndUserLiteralTextCanFloat() {
        assertTrue(sharedViewerBodySupportsFocusMotion(base))
        assertTrue(sharedViewerBodySupportsFocusMotion(base.copy(role = MessageRole.USER, content = "```mermaid")))
    }

    @Test fun nativeSurfaceCandidatesAndLiveBodyStayStatic() {
        listOf("```mermaid", "~~~interactive_ui", "![video](url.mp4)", "<video src='x'>").forEach {
            assertFalse(sharedViewerBodySupportsFocusMotion(base.copy(content = it)))
        }
        assertFalse(sharedViewerBodySupportsFocusMotion(base.copy(isStreaming = true)))
    }
}
