package ai.antigem.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot

/** Localize generic app phases without discarding a backend's more specific status. */
@Composable
fun planRunStatusLabel(snapshot: AgentRunSnapshot?): String {
    if (snapshot == null) return stringResource(R.string.agclio_execution_plan_status_unreported)
    // Some backends put the app default in label; treat it like an absent custom label.
    snapshot.label.takeIf { it.isNotBlank() && it != snapshot.phase.defaultLabel() }?.let { return it }
    return stringResource(when (snapshot.phase) {
        AgentRunPhase.IDLE -> R.string.agclio_execution_phase_idle
        AgentRunPhase.QUEUED -> R.string.agclio_execution_state_queued
        AgentRunPhase.WAITING_MODEL -> R.string.agclio_execution_phase_waiting_model
        AgentRunPhase.THINKING -> R.string.agclio_execution_thinking
        AgentRunPhase.GENERATING -> R.string.agclio_execution_phase_generating
        AgentRunPhase.READING -> R.string.agclio_execution_phase_reading
        AgentRunPhase.SEARCHING -> R.string.agclio_execution_phase_searching
        AgentRunPhase.EDITING -> R.string.agclio_execution_phase_editing
        AgentRunPhase.RUNNING_COMMAND -> R.string.run_notification_command
        AgentRunPhase.CALLING_MCP -> R.string.agclio_execution_phase_calling_mcp
        AgentRunPhase.TESTING_BUILDING -> R.string.agclio_execution_phase_testing_building
        AgentRunPhase.DELEGATING -> R.string.agclio_execution_phase_delegating
        AgentRunPhase.WAITING_APPROVAL -> R.string.run_notification_approval
        AgentRunPhase.WAITING_INPUT -> R.string.agclio_execution_phase_waiting_input
        AgentRunPhase.COMPACTING -> R.string.agclio_execution_phase_compacting
        AgentRunPhase.RETRYING -> R.string.agclio_execution_phase_retrying
        AgentRunPhase.RATE_LIMITED -> R.string.agclio_execution_phase_rate_limited
        AgentRunPhase.RECONNECTING -> R.string.agclio_execution_phase_reconnecting
        AgentRunPhase.COMPLETED -> R.string.agclio_execution_state_success
        AgentRunPhase.INTERRUPTED -> R.string.agclio_execution_phase_interrupted
        AgentRunPhase.FAILED -> R.string.agclio_execution_phase_failed
        AgentRunPhase.CANCELED -> R.string.agclio_execution_state_canceled
    })
}
