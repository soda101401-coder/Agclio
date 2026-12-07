package ai.antigem.domain.chat

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.parseMarkdownBlocks
import exa.language_server_pb.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryErrorIngestionTest {

    @Test
    fun firstUserMessageIsNotASupplementEvenWithLegacyTag() {
        val engine = TrajectoryEngine()
        val steeringTag = ai.antigem.data.remote.services.AgyChatService.STEERING_TAG
        fun userStep(text: String, tags: List<String> = emptyList()) = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            user_input = CortexStepUserInput(query = text, tags = tags)
        )
        val messages = engine.ingestStepsDirect(
            listOf(
                userStep("First request", listOf(steeringTag)),
                userStep("Next ordinary request"),
                userStep("Explicit supplement", listOf(steeringTag))
            ),
            "test-supplement"
        ).filter { it.role == MessageRole.USER }
        assertEquals(listOf(false, false, true), messages.map { it.isSupplement })
    }

    @Test
    fun testErrorMessageStepIngestion() {
        val engine = TrajectoryEngine()
        engine.reset("test-conv-error")

        val steps = listOf(
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                user_input = CortexStepUserInput(
                    query = "Hello error test"
                )
            ),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                error_message = CortexStepErrorMessage(
                    error = CortexErrorDetails(
                        user_error_message = "Agent execution terminated due to error.",
                        short_error = "failed to construct executor: unknown model key MODEL_XYZ: model not found",
                        full_error = "stack trace ... model not found",
                        error_code = 2,
                        error_id = "err-123"
                    ),
                    should_show_user = true
                )
            )
        )

        val msgs = engine.ingestStepsDirect(steps, "test-conv-error")
        val asstMsg = msgs.firstOrNull { it.role == MessageRole.ASSISTANT }
        assertNotNull(asstMsg)
        assertTrue(asstMsg!!.content.contains("<!-- error:1 -->"))

        val mdBlocks = parseMarkdownBlocks(asstMsg.content)
        val agentErr = mdBlocks.filterIsInstance<MarkdownBlock.AgentError>().firstOrNull()
        assertNotNull(agentErr)
        assertEquals("模型配置错误", agentErr!!.title)
        assertEquals("Agent execution terminated due to error.", agentErr.userMessage)
        assertEquals("failed to construct executor: unknown model key MODEL_XYZ: model not found", agentErr.shortError)
        assertEquals("stack trace ... model not found", agentErr.fullError)
        assertEquals(2, agentErr.errorCode)
    }

    @Test
    fun failedToolKeepsIdentityAndCompleteDiagnostic() {
        val engine = TrajectoryEngine()
        val detail = "native error ".repeat(500)
        val steps = listOf(
            Step(type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                user_input = CortexStepUserInput(query = "Read")),
            Step(type = CortexStepType.CORTEX_STEP_TYPE_VIEW_FILE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_ERROR,
                error = CortexErrorDetails(short_error = "failed to read", full_error = detail, error_id = "tool-err"))
        )
        val reply = engine.ingestStepsDirect(steps, "failed-tool").single { it.role == MessageRole.ASSISTANT }
        val tool = reply.toolCalls.single()
        assertEquals(ToolType.VIEW_FILE, tool.toolType)
        assertEquals("FAILED", tool.status)
        assertTrue(tool.output.contains(detail))
        assertTrue(tool.output.contains("tool-err"))
        assertTrue(parseMarkdownBlocks(reply.content, reply.toolCalls).none { it is MarkdownBlock.AgentError })
    }

    @Test
    fun testSystemNoticeToolCallIngestion() {
        val engine = TrajectoryEngine()
        engine.reset("test-conv-sys")

        val steps = listOf(
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                user_input = CortexStepUserInput(query = "Schedule a timer")
            ),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_SYSTEM_MESSAGE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                system_message = CortexStepSystemMessage(
                    message = "Schedule timer: Timer has expired: [Message] timestamp=2026-09-25T16:02:39Z sender=task-2 content=30 seconds have passed.",
                    render_info = StepRenderInfo(title = "Schedule Timer")
                )
            )
        )

        val msgs = engine.ingestStepsDirect(steps, "test-conv-sys")
        val asstMsg = msgs.firstOrNull { it.role == MessageRole.ASSISTANT }
        assertNotNull(asstMsg)
        assertEquals(1, asstMsg!!.toolCalls.size)
        val tool = asstMsg.toolCalls.first()
        assertEquals(ToolType.SYSTEM_NOTIFICATION, tool.toolType)
        assertEquals("Schedule Timer", tool.command)
        assertTrue(tool.output.contains("30 seconds have passed"))
        assertTrue(asstMsg.content.contains("<!-- tool_call:notice_1 -->"))
    }

    @Test
    fun completedAssistantProjectionIsReusedUntilHistoryReload() {
        val engine = TrajectoryEngine()
        val steps = listOf(
            Step(type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                user_input = CortexStepUserInput(query = "Request")),
            Step(type = CortexStepType.CORTEX_STEP_TYPE_SYSTEM_MESSAGE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                system_message = CortexStepSystemMessage(message = "Finished"))
        )
        val initial = engine.ingestStepsDirect(steps, "cache-test")
        val first = initial.single { it.role == MessageRole.ASSISTANT }
        val next = engine.toChatMessages("cache-test")
        val reused = next.single { it.role == MessageRole.ASSISTANT }
        assertSame(first, reused)
        assertSame(initial.single { it.role == MessageRole.USER }, next.single { it.role == MessageRole.USER })
        val reloaded = engine.ingestStepsDirect(steps, "cache-test").single { it.role == MessageRole.ASSISTANT }
        assertNotSame(first, reloaded)
        assertEquals(first.content, reloaded.content)
        val other = engine.toChatMessages("other").single { it.role == MessageRole.ASSISTANT }
        assertEquals("other", other.conversationId)
    }

    @Test
    fun testPlainWarningStaysMarkdown() {
        val warningText = "⚠️ Authentication Required\nPlease log in to your account to continue.\n\nFull stack trace at line 42"
        val mdBlocks = parseMarkdownBlocks(warningText)
        assertTrue(mdBlocks.none { it is MarkdownBlock.AgentError })
        assertTrue(mdBlocks.filterIsInstance<MarkdownBlock.Paragraph>().any { it.text.contains("Authentication Required") })
    }
}
