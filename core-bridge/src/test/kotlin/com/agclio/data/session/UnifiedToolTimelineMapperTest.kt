package com.agclio.data.session

import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolSemanticCategory
import com.agclio.domain.model.ToolType
import com.agclio.domain.model.toSemanticCategory
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedToolTimelineMapperTest {

    @Test
    fun resolveToolType_coversT3CodeZedAndVibeKanbanKindsWithoutProviderGate() {
        assertEquals(ToolType.BASH, UnifiedToolTimelineMapper.resolveToolType("command_execution", "exec"))
        assertEquals(ToolType.BASH, UnifiedToolTimelineMapper.resolveToolType("run_command", "bash"))
        assertEquals(ToolType.EDIT_FILE, UnifiedToolTimelineMapper.resolveToolType("file_change", "apply_patch"))
        assertEquals(ToolType.VIEW_FILE, UnifiedToolTimelineMapper.resolveToolType("file_read", "read"))
        assertEquals(ToolType.GREP_SEARCH, UnifiedToolTimelineMapper.resolveToolType("search", "ripgrep"))
        assertEquals(ToolType.FIND, UnifiedToolTimelineMapper.resolveToolType("glob", "find"))
        assertEquals(ToolType.SEARCH_WEB, UnifiedToolTimelineMapper.resolveToolType("web_search", "web_search"))
        assertEquals(ToolType.READ_URL, UnifiedToolTimelineMapper.resolveToolType("web_fetch", "fetch"))
        assertEquals(ToolType.MCP, UnifiedToolTimelineMapper.resolveToolType("mcp_tool_call", "github"))
        assertEquals(ToolType.GENERATE_IMAGE, UnifiedToolTimelineMapper.resolveToolType("image_view", "view_image"))
        assertEquals(ToolType.ASK_CHOICE, UnifiedToolTimelineMapper.resolveToolType("ask_question", "ask"))
        assertEquals(
            ToolSemanticCategory.SUBAGENT,
            UnifiedToolTimelineMapper.resolveToolType("collab_agent_tool_call", "collab_agent_tool_call")
                .toSemanticCategory("collab_agent_tool_call"),
        )
    }

    @Test
    fun nativeCodexImageReceiptUsesTheImageCard() {
        val record = ToolRecord(id = "img", kind = "generate_image", name = "imageGeneration", status = "completed")
        assertEquals(ToolType.GENERATE_IMAGE, record.toToolCall().toolType)
        assertEquals(ToolType.MCP, UnifiedToolTimelineMapper.resolveToolType("mcp", "imageGeneration"))
    }

    @Test
    fun agyNativeStepKindsSelectExistingActionSemanticsWithoutReadingTheDisplayTitle() {
        val expected = mapOf(
            "view_file" to ToolType.VIEW_FILE,
            "grep_search" to ToolType.GREP_SEARCH,
            "find" to ToolType.FIND,
            "list_directory" to ToolType.LIST_DIR,
            "read_url_content" to ToolType.READ_URL,
            "search_web" to ToolType.SEARCH_WEB,
            // The broad native code-action kind does not identify a specific tool operation.
            "code_action" to ToolType.UNKNOWN,
        )
        expected.forEach { (suffix, type) ->
            val kind = "cortex_step_type_$suffix"
            assertEquals(type, UnifiedToolTimelineMapper.resolveToolType(kind, "Native description"))
        }
    }

    @Test
    fun executionState_parsesExtendedStatusesAndComputesWorstSeverity() {
        assertEquals(ExecutionState.QUEUED, ExecutionState.fromLegacyStatus("created"))
        assertEquals(ExecutionState.RUNNING, ExecutionState.fromLegacyStatus("inProgress"))
        assertEquals(ExecutionState.WAITING_APPROVAL, ExecutionState.fromLegacyStatus("waiting_for_confirmation"))
        assertEquals(ExecutionState.FAILED, ExecutionState.fromLegacyStatus("timed_out"))
        assertEquals(ExecutionState.REJECTED, ExecutionState.fromLegacyStatus("denied"))
        assertEquals(ExecutionState.CANCELED, ExecutionState.fromLegacyStatus("aborted"))

        assertEquals(
            ExecutionState.FAILED,
            ExecutionState.worstOf(listOf(ExecutionState.SUCCESS, ExecutionState.RUNNING, ExecutionState.FAILED, ExecutionState.REJECTED)),
        )
        assertEquals(
            ExecutionState.REJECTED,
            ExecutionState.worstOf(listOf(ExecutionState.SUCCESS, ExecutionState.WAITING_APPROVAL, ExecutionState.REJECTED)),
        )
        assertEquals(
            ExecutionState.WAITING_APPROVAL,
            ExecutionState.worstOf(listOf(ExecutionState.SUCCESS, ExecutionState.RUNNING, ExecutionState.WAITING_APPROVAL)),
        )
    }

    @Test
    fun sessionMessage_projectsUnifiedFileDiffSubagentAndPlanBlocks() {
        val editRecord = ToolRecord(
            id = "t-edit",
            name = "apply_patch",
            kind = "file_change",
            command = "src/App.kt",
            status = "completed",
            meta = buildJsonObject {
                put("path", "src/App.kt")
                put("diff", "@@ -1,2 +1,3 @@\n-old\n+new1\n+new2")
            },
        )
        val subagentRecord = ToolRecord(
            id = "t-sub",
            name = "collab_agent_tool_call",
            kind = "collab_agent_tool_call",
            command = "Audit settings module",
            status = "inProgress",
            meta = buildJsonObject {
                put("childConversationId", "child-42")
                put("role", "Code Reviewer")
                put("agentType", "codex")
            },
        )
        val planRecord = ToolRecord(
            id = "t-plan",
            name = "update_plan",
            kind = "plan",
            command = "Migration steps",
            status = "inProgress",
            meta = buildJsonObject {
                put("title", "Unified Timeline Plan")
                put("steps", buildJsonArray {
                    add(buildJsonObject {
                        put("content", "Normalize tool types")
                        put("status", "completed")
                    })
                    add(buildJsonObject {
                        put("content", "Wire diff tab")
                        put("status", "in_progress")
                    })
                })
            },
        )

        val msg = SessionMessage(
            id = "m-1",
            role = "assistant",
            text = "Done",
            toolCalls = listOf(editRecord, subagentRecord, planRecord),
            blocks = listOf(
                MessageBlock.ToolCall("t-edit"),
                MessageBlock.ToolCall("t-sub"),
                MessageBlock.ToolCall("t-plan"),
                MessageBlock.Text("Done"),
            ),
        ).toChatMessage(conversationId = "conv-1")

        val diffs = msg.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>()
        assertEquals(1, diffs.size)
        assertEquals("tool_diff_t-edit", diffs.first().id)
        assertEquals(2, diffs.first().entries.first().addedLines)
        assertEquals(1, diffs.first().entries.first().removedLines)

        val subagents = msg.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>()
        assertEquals(1, subagents.size)
        assertEquals("child-42", subagents.first().childConversationId)
        assertEquals("Code Reviewer", subagents.first().role)
        assertEquals(ExecutionState.RUNNING, subagents.first().status)

        val plans = msg.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>()
        assertEquals(1, plans.size)
        assertEquals(2, plans.first().steps.size)
        assertEquals(1, plans.first().completedCount)
        assertTrue(msg.toolCalls.first().toolType == ToolType.EDIT_FILE)
    }
}
