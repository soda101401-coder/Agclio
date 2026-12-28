package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.NativeServicePhase
import com.agclio.data.local.RuntimeHostPhase
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.ExecutionState
import com.agclio.theme.ChatContentColors
import com.agclio.theme.ChatPalettePreset
import com.agclio.theme.ChatColorRole
import androidx.compose.ui.graphics.Color
import com.agclio.ui.designsystem.DsStatusTone
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeStatusPresentationTest {

    @Test
    fun onlyTraceHeadersSummarizeRoutineTools() {
        val actions = listOf(AgentRunPhase.READING, AgentRunPhase.SEARCHING, AgentRunPhase.EDITING,
            AgentRunPhase.RUNNING_COMMAND, AgentRunPhase.CALLING_MCP, AgentRunPhase.TESTING_BUILDING)
        for (phase in AgentRunPhase.entries) {
            val label = phase.compactLabelResource()
            assertEquals(label, workingLabelResource(label, summarizeTools = false))
            val expected = if (phase in actions) R.string.agclio_chat_run_phase_executing else label
            assertEquals(expected, workingLabelResource(label, summarizeTools = true))
        }
        val analyzing = R.string.agclio_chat_run_status_analyzing
        assertEquals(analyzing, workingLabelResource(analyzing, summarizeTools = true))
    }


    @Test
    fun terminalExecutionLabelsKeepDistinctResults() {
        val results = listOf(ExecutionState.SUCCESS, ExecutionState.FAILED, ExecutionState.REJECTED,
            ExecutionState.TERMINATED, ExecutionState.CANCELED)
        assertEquals(results.size, results.map(::executionStateLabelRes).distinct().size)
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
        assertEquals(DsStatusTone.SUCCESS, LocalServerStatus.Running(startTimeMs = 1L).toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, LocalServerStatus.Starting.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, LocalServerStatus.Stopping.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, LocalServerStatus.Error("boom").toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, LocalServerStatus.Stopped(stopTimeMs = 2L).toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, LocalServerStatus.Idle.toDsStatusTone())
    }

    @Test
    fun runtimeHostPhaseMapsConsistentlyToTones() {
        assertEquals(DsStatusTone.SUCCESS, RuntimeHostPhase.RUNNING.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, RuntimeHostPhase.STARTING.toDsStatusTone())
        assertEquals(DsStatusTone.WARNING, RuntimeHostPhase.STOPPING.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.FAILED.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.NONZERO.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.EXITED.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.CANCELLED.toDsStatusTone())
        assertEquals(DsStatusTone.DANGER, RuntimeHostPhase.UNKNOWN.toDsStatusTone())
    }

    @Test
    fun fullVisualStatusAndToneHaveOneMapping() {
        val serverStates = listOf(LocalServerStatus.Idle, LocalServerStatus.Starting, LocalServerStatus.Running(startTimeMs = 1L),
            LocalServerStatus.Stopping, LocalServerStatus.Stopped(stopTimeMs = 2L), LocalServerStatus.Error("test"))
        serverStates.forEach { assertEquals(it.toVisualStatus().tone, it.toDsStatusTone()) }
        RuntimeHostPhase.entries.forEach { assertEquals(it.toVisualStatus().tone, it.toDsStatusTone()) }
    }

    @Test
    fun nativeServiceStatusPreservesExistingLabelsAndTones() {
        assertEquals(RuntimeStatusVisual(R.string.runtime_native_unsupported, DsStatusTone.NEUTRAL), NativeServicePhase.UNSUPPORTED.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_native_unbound, DsStatusTone.NEUTRAL), NativeServicePhase.UNBOUND.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_host_starting, DsStatusTone.WARNING), NativeServicePhase.STARTING.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_native_live, DsStatusTone.SUCCESS), NativeServicePhase.LIVE.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_host_stopping, DsStatusTone.WARNING), NativeServicePhase.STOPPING.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_native_reaped, DsStatusTone.NEUTRAL), NativeServicePhase.REAPED.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_host_failed, DsStatusTone.DANGER), NativeServicePhase.FAILED.toVisualStatus())
        assertEquals(RuntimeStatusVisual(R.string.runtime_host_unknown, DsStatusTone.WARNING), NativeServicePhase.UNKNOWN.toVisualStatus())
    }

    @Test
    fun workspaceRuntimeDotReflectsCombinedTruthStreams() {
        assertEquals(DsStatusTone.DANGER, workspaceRuntimeTone(null, LocalServerStatus.Running(startTimeMs = 1L), true))
        assertEquals(DsStatusTone.DANGER, workspaceRuntimeTone("app:termux", LocalServerStatus.Error("err"), true))
        assertEquals(DsStatusTone.SUCCESS, workspaceRuntimeTone("app:termux", LocalServerStatus.Running(startTimeMs = 1L), true))
        assertEquals(DsStatusTone.WARNING, workspaceRuntimeTone("app:termux", LocalServerStatus.Running(startTimeMs = 1L), false))
        assertEquals(DsStatusTone.WARNING, workspaceRuntimeTone("app:termux", LocalServerStatus.Stopped(stopTimeMs = 2L), true))
        assertEquals(DsStatusTone.DANGER, workspaceRuntimeTone("app:termux", LocalServerStatus.Stopped(stopTimeMs = 2L), false))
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
