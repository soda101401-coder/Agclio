package ai.antigem.data.agent.codex

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexSubagentProjectionTest {
    @Test
    fun sameRoleDoesNotMergeUnrelatedEvents() {
        val first = activity("first")
        val second = activity("second")
        assertEquals(listOf(first, second), deduplicateSubagentBlocks(listOf(first, second), emptySet()))
    }

    @Test
    fun completedDispatchDoesNotReplaceNativeChildProgress() {
        val dispatch = activity("dispatch", "child", ExecutionState.SUCCESS).copy(taskPrompt = "Review the patch")
        val child = activity("native", "child")
        for (blocks in listOf(listOf(dispatch, child), listOf(child, dispatch))) {
            val merged = deduplicateSubagentBlocks(blocks, setOf("native")).single() as StructuredBlock.SubagentActivity
            assertEquals(ExecutionState.RUNNING, merged.status)
            assertEquals("Review the patch", merged.taskPrompt)
            assertEquals("native", merged.nativeEventId)
        }
    }

    private fun activity(id: String, child: String? = null, status: ExecutionState = ExecutionState.RUNNING) =
        StructuredBlock.SubagentActivity(
            id = id, nativeEventId = id, childConversationId = child, status = status, role = "Reviewer"
        )
}
