package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolActionsTest {
    @Test fun transportKindsAreNotMcpToolNames() {
        val known = ToolCall(name = "commandExecution", command = "echo hi", toolType = ToolType.BASH)
        assertTrue(isFixedToolProtocolName(known))
        assertEquals("commandExecution", known.name)
        assertFalse(isFixedToolProtocolName(known.copy(name = "server/commandExecution", toolType = ToolType.MCP)))
        assertFalse(isFixedToolProtocolName(known.copy(name = "commandExecution", toolType = ToolType.MCP)))
        val review = ToolCall(name = "autoApprovalReview", command = "git status", toolType = ToolType.UNKNOWN)
        assertEquals(R.string.agclio_chat_tool_action_approval_review, toolActionLabelResource(review))
        assertEquals("git status", review.command)
        assertFalse(isFixedToolProtocolName(review.copy(name = "customTool")))
    }
}
