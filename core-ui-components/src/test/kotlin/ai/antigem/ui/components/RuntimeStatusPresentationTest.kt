package ai.antigem.ui.components

import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeHostPhase
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.ui.designsystem.DsStatusTone
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeStatusPresentationTest {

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
