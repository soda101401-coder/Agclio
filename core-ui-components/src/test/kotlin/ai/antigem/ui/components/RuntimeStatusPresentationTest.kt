package ai.antigem.ui.components

import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeHostPhase
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ExecutionState
import ai.antigem.theme.ChatContentColors
import ai.antigem.theme.ChatPalettePreset
import ai.antigem.theme.ChatColorRole
import androidx.compose.ui.graphics.Color
import ai.antigem.ui.designsystem.DsStatusTone
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeStatusPresentationTest {

    @Test
    fun terminalExecutionLabelsKeepDistinctResults() {
        val results = listOf(ExecutionState.SUCCESS, ExecutionState.FAILED, ExecutionState.REJECTED,
            ExecutionState.TERMINATED, ExecutionState.CANCELED)
        assertEquals(results.size, results.map(::executionStateLabel).distinct().size)
    }

    @Test
    fun chatActionAndResultColorsFollowEveryPalette() {
        val neutral = Color.Gray
        for (preset in ChatPalettePreset.entries) {
            for (dark in listOf(false, true)) {
                val base = ChatContentColors.forTheme(dark, preset)
                for (colors in listOf(base, base.withOverrides(mapOf(ChatColorRole.ACTIVITY to 0xFF123456.toInt(), ChatColorRole.SUCCESS to 0xFF654321.toInt())))) {
                    assertEquals(colors.editing, colors.runIndicator(AgentRunPhase.EDITING, neutral))
                    assertEquals(colors.collaboration, colors.runIndicator(AgentRunPhase.DELEGATING, neutral))
                    assertEquals(colors.interaction, colors.runIndicator(AgentRunPhase.WAITING_INPUT, neutral))
                    assertEquals(colors.warning, colors.runIndicator(AgentRunPhase.WAITING_APPROVAL, neutral))
                    assertEquals(neutral, colors.runIndicator(AgentRunPhase.QUEUED, neutral))
                    assertEquals(neutral, colors.runIndicator(AgentRunPhase.CANCELED, neutral))
                    assertEquals(colors.editing, colors.executionActionColor(ExecutionState.SUCCESS, colors.editing, neutral))
                    assertEquals(colors.success, colors.executionResultColor(ExecutionState.SUCCESS, colors.editing, neutral))
                    assertEquals(colors.error, colors.executionResultColor(ExecutionState.TERMINATED, colors.editing, neutral))
                    assertEquals(neutral, colors.executionResultColor(ExecutionState.REJECTED, colors.editing, neutral))
                }
            }
        }
    }


    @Test
    fun localServerStatusMapsConsistentlyToTones() {
        assertEquals(DsStatusTone.SUCCESS, LocalServerStatus.Running.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, LocalServerStatus.Starting.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, LocalServerStatus.Stopping.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, LocalServerStatus.Error("boom").toDsStatusTone())
        assertEquals(DsStatusTone.NEUTRAL, LocalServerStatus.Stopped.toDsStatusTone())
        assertEquals(DsStatusTone.NEUTRAL, LocalServerStatus.Idle.toDsStatusTone())
    }

    @Test
    fun runtimeHostPhaseMapsConsistentlyToTones() {
        assertEquals(DsStatusTone.SUCCESS, RuntimeHostPhase.RUNNING.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, RuntimeHostPhase.STARTING.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, RuntimeHostPhase.STOPPING.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.FAILED.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.NONZERO.toDsStatusTone())
        assertEquals(DsStatusTone.NEUTRAL, RuntimeHostPhase.EXITED.toDsStatusTone())
        assertEquals(DsStatusTone.NEUTRAL, RuntimeHostPhase.CANCELLED.toDsStatusTone())
        assertEquals(DsStatusTone.NEUTRAL, RuntimeHostPhase.UNKNOWN.toDsStatusTone())
    }

    @Test
    fun fullVisualStatusAndToneHaveOneMapping() {
        val serverStates = listOf(LocalServerStatus.Idle, LocalServerStatus.Starting, LocalServerStatus.Running,
            LocalServerStatus.Stopping, LocalServerStatus.Stopped, LocalServerStatus.Error("test"))
        serverStates.forEach { assertEquals(it.toVisualStatus().tone, it.toDsStatusTone()) }
        RuntimeHostPhase.entries.forEach { assertEquals(it.toVisualStatus().tone, it.toDsStatusTone()) }
    }

    @Test
    fun workspaceRuntimeDotReflectsCombinedTruthStreams() {
        assertEquals(DsStatusTone.NEUTRAL, workspaceRuntimeTone(null, LocalServerStatus.Running, true))
        assertEquals(DsStatusTone.DANGER, workspaceRuntimeTone("app:termux", LocalServerStatus.Error("err"), true))
        assertEquals(DsStatusTone.SUCCESS, workspaceRuntimeTone("app:termux", LocalServerStatus.Running, true))
        assertEquals(DsStatusTone.WARNING, workspaceRuntimeTone("app:termux", LocalServerStatus.Running, false))
        assertEquals(DsStatusTone.WARNING, workspaceRuntimeTone("app:termux", LocalServerStatus.Stopped, true))
        assertEquals(DsStatusTone.NEUTRAL, workspaceRuntimeTone("app:termux", LocalServerStatus.Stopped, false))
    }

    @Test
    fun agentRunPhaseMapsTerminalAndAttentionStates() {
        assertEquals(DsStatusTone.SUCCESS, AgentRunPhase.COMPLETED.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, AgentRunPhase.FAILED.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, AgentRunPhase.WAITING_APPROVAL.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, AgentRunPhase.WAITING_INPUT.toDsStatusTone())
        assertEquals(DsStatusTone.NEUTRAL, AgentRunPhase.THINKING.toDsStatusTone())
    }
}
