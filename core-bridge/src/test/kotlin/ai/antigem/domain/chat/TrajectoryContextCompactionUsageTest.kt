package ai.antigem.domain.chat

import ai.antigem.domain.model.MetricSource
import exa.language_server_pb.AgentStateUpdate
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.CompactionInfo
import exa.language_server_pb.ContextWindowUsage
import exa.language_server_pb.CortexStepMetadata
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.ModelUsageStats
import exa.language_server_pb.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrajectoryContextCompactionUsageTest {
    private fun TrajectoryEngine.planner(index: Int, tokens: Long) {
        activeStepsMap[index] = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE,
            status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
            metadata = CortexStepMetadata(model_usage = ModelUsageStats(input_tokens = tokens)),
        )
    }

    private fun usage(index: Int, tokens: Int, afterCompaction: Boolean = false) = ContextWindowUsage(
        last_step_index = index,
        estimated_tokens_used = tokens,
        max_context_tokens = 100_000,
        estimated_after_compaction = afterCompaction,
    )

    private fun TrajectoryEngine.frame(
        usage: ContextWindowUsage? = null, checkpoint: Int? = null,
    ) = ingestAgentStateUpdate(AgentStateUpdate(
        status = CascadeRunStatus.CASCADE_RUN_STATUS_IDLE,
        fully_idle = true,
        context_window_usage = usage,
        compaction_info = checkpoint?.let { CompactionInfo(compacted_at_step_indices = listOf(it)) },
    ))

    @Test fun terminalAndDeltaFramesDoNotReplaceNativePostCompactOccupancyWithEarlierPrompt() {
        val engine = TrajectoryEngine()
        engine.reset("compact")
        engine.planner(4, 88_000)
        engine.frame(usage(4, 88_000))
        engine.frame(usage(5, 24_000, afterCompaction = true), checkpoint = 5)
        engine.frame()
        engine.frame(usage(4, 88_000)) // delayed pre-checkpoint snapshot
        val context = engine.contextState.value
        assertEquals(24_000, context.currentTokens.value)
        assertEquals(MetricSource.ESTIMATED, context.currentTokens.source)
        assertEquals(false, context.isCompacting)
        assertEquals(24_000, context.lastCompaction?.afterTokens)
        assertEquals(100_000, context.maxContextTokens.value)
    }

    @Test fun checkpointWithoutNativeOccupancyNeverReplaysOldPromptTokens() {
        val engine = TrajectoryEngine()
        engine.reset("compact")
        engine.planner(4, 88_000)
        engine.frame(usage(4, 88_000))
        engine.frame(checkpoint = 5)
        engine.frame()
        assertNull(engine.contextState.value.currentTokens.value)
        assertNull(engine.contextState.value.lastCompaction?.afterTokens)
        engine.planner(7, 26_000)
        engine.frame()
        assertEquals(26_000, engine.contextState.value.currentTokens.value)
        assertEquals(MetricSource.LAST_KNOWN, engine.contextState.value.currentTokens.source)
        engine.reset("new")
        engine.planner(1, 900)
        engine.frame()
        assertEquals(900, engine.contextState.value.currentTokens.value)
    }
}
