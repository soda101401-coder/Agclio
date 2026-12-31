package com.agclio.ui.team

import com.agclio.data.session.ToolRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DotExecutionPresentationTest {
    private val commandReceipts = listOf(
        ToolRecord("codex", "bash", "commandExecution", "RUNNING"),
        ToolRecord("claude", "bash", "Bash", "RUNNING"),
        ToolRecord("agy", "run_command", "run_command", "RUNNING"),
        ToolRecord("opencode", "bash", "shell", "RUNNING"),
        ToolRecord("dsh", "shell", "shell", "RUNNING"),
        ToolRecord("acp", "bash", "Execute shell command", "RUNNING"),
    )

    @Test fun nativeTerminalStepsDoNotCreateWorkChatExecutionRows() {
        for (phase in listOf("RUNNING", "QUEUED", "WAITING", "SUCCESS", "COMPLETED")) {
            assertTrue(phase, visibleDotExecutionTools(commandReceipts.map { it.copy(status = phase) }).isEmpty())
        }
    }

    @Test fun terminalFailureRemainsAvailableWithoutItsCommandHeading() {
        val failed = commandReceipts.first().copy(status = "FAILED", command = "fixture", output = "failure", exitCode = 1)
        val interrupted = commandReceipts.last().copy(status = "CANCELED")
        val visible = visibleDotExecutionTools(listOf(failed, interrupted))
        assertEquals(listOf(failed, interrupted), visible)
        assertSame(failed, visible.first())
        assertTrue(isDotTerminalTool(failed))
        assertTrue(isDotTerminalTool(interrupted))
    }

    @Test fun realWorkAndInteractionToolsRemainInOrderWithTheirReceipts() {
        val video = ToolRecord("video", "mcp", "video_plan", "RUNNING", output = "v17")
        val phone = ToolRecord("phone", "mcp", "android_tap", "SUCCESS", output = "clicked")
        val memory = ToolRecord("memory", "mcp", "memory_write", "FAILED", output = "error")
        val question = ToolRecord("question", "ask_question", "ask_question", "WAITING")
        val custom = ToolRecord("custom", "mcp", "execute_render", "RUNNING")
        val unknown = ToolRecord("unknown", "custom", "custom", "RUNNING")
        val original = listOf(video, commandReceipts.first(), phone, memory, question, custom, unknown)
        val expected = listOf(video, phone, memory, question, custom, unknown)
        val visible = visibleDotExecutionTools(original)
        assertEquals(expected, visible)
        expected.zip(visible).forEach { (expectedRecord, actualRecord) ->
            assertSame(expectedRecord, actualRecord)
            assertFalse(isDotTerminalTool(actualRecord))
        }
        // The persisted/native list continues to contain the shell receipt verbatim.
        assertEquals(7, original.size)
        assertSame(commandReceipts.first(), original[1])
    }

    @Test fun legacyHistoryUsesSameTerminalProjectionWithoutCommandOrMetadata() {
        val historical = commandReceipts.map { ToolRecord(it.id, it.kind, it.name, "SUCCESS") }
        assertTrue(visibleDotExecutionTools(historical).isEmpty())
    }
}
