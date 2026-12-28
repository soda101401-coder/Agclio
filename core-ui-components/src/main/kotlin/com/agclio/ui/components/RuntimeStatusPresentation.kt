package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.NativeServicePhase
import com.agclio.data.local.RuntimeHostPhase
import com.agclio.domain.model.AgentRunPhase
import com.agclio.ui.designsystem.DsStatusTone
import androidx.annotation.StringRes

/**
 * Canonical visual projection from existing runtime/service/agent states to shared [DsStatusTone]
 * and localized status labels. Pure projection only — never probes or duplicates backend state.
 */
data class RuntimeStatusVisual(
    @StringRes val labelRes: Int,
    val tone: DsStatusTone
)

fun LocalServerStatus.toDsStatusTone(): DsStatusTone = toVisualStatus().tone

fun LocalServerStatus.toVisualStatus(): RuntimeStatusVisual = when (this) {
    is LocalServerStatus.Running -> RuntimeStatusVisual(R.string.runtime_host_running, DsStatusTone.SUCCESS)
    is LocalServerStatus.Starting -> RuntimeStatusVisual(R.string.runtime_host_starting, DsStatusTone.WARNING)
    is LocalServerStatus.Stopping -> RuntimeStatusVisual(R.string.runtime_host_stopping, DsStatusTone.WARNING)
    is LocalServerStatus.Error -> RuntimeStatusVisual(R.string.runtime_host_failed, DsStatusTone.DANGER)
    is LocalServerStatus.Idle, is LocalServerStatus.Stopped ->
        RuntimeStatusVisual(R.string.workspace_runtime_not_connected, DsStatusTone.DANGER)
}

fun RuntimeHostPhase.toDsStatusTone(): DsStatusTone = toVisualStatus().tone

fun RuntimeHostPhase.toVisualStatus(): RuntimeStatusVisual = when (this) {
    RuntimeHostPhase.STARTING -> RuntimeStatusVisual(R.string.runtime_host_starting, DsStatusTone.WARNING)
    RuntimeHostPhase.RUNNING -> RuntimeStatusVisual(R.string.runtime_host_running, DsStatusTone.SUCCESS)
    RuntimeHostPhase.STOPPING -> RuntimeStatusVisual(R.string.runtime_host_stopping, DsStatusTone.WARNING)
    RuntimeHostPhase.EXITED -> RuntimeStatusVisual(R.string.runtime_host_exited, DsStatusTone.DANGER)
    RuntimeHostPhase.NONZERO -> RuntimeStatusVisual(R.string.runtime_host_nonzero, DsStatusTone.DANGER)
    RuntimeHostPhase.CANCELLED -> RuntimeStatusVisual(R.string.runtime_host_cancelled, DsStatusTone.DANGER)
    RuntimeHostPhase.FAILED -> RuntimeStatusVisual(R.string.runtime_host_failed, DsStatusTone.DANGER)
    RuntimeHostPhase.LOST, RuntimeHostPhase.UNKNOWN ->
        RuntimeStatusVisual(R.string.runtime_host_unknown, DsStatusTone.DANGER)
}

/** Native service evidence differs from host process state: unknown service evidence is a warning. */
fun NativeServicePhase.toVisualStatus(): RuntimeStatusVisual = when (this) {
    NativeServicePhase.UNSUPPORTED -> RuntimeStatusVisual(R.string.runtime_native_unsupported, DsStatusTone.NEUTRAL)
    NativeServicePhase.UNBOUND -> RuntimeStatusVisual(R.string.runtime_native_unbound, DsStatusTone.NEUTRAL)
    NativeServicePhase.STARTING -> RuntimeStatusVisual(R.string.runtime_host_starting, DsStatusTone.WARNING)
    NativeServicePhase.LIVE -> RuntimeStatusVisual(R.string.runtime_native_live, DsStatusTone.SUCCESS)
    NativeServicePhase.STOPPING -> RuntimeStatusVisual(R.string.runtime_host_stopping, DsStatusTone.WARNING)
    NativeServicePhase.REAPED -> RuntimeStatusVisual(R.string.runtime_native_reaped, DsStatusTone.NEUTRAL)
    NativeServicePhase.FAILED -> RuntimeStatusVisual(R.string.runtime_host_failed, DsStatusTone.DANGER)
    NativeServicePhase.UNKNOWN -> RuntimeStatusVisual(R.string.runtime_host_unknown, DsStatusTone.WARNING)
}

fun workspaceRuntimeTone(
    runtimeId: String?,
    rustStatus: LocalServerStatus,
    terminalConnected: Boolean
): DsStatusTone = when {
    runtimeId == null -> DsStatusTone.DANGER
    rustStatus is LocalServerStatus.Error -> DsStatusTone.DANGER
    rustStatus is LocalServerStatus.Running && terminalConnected -> DsStatusTone.SUCCESS
    rustStatus is LocalServerStatus.Starting || rustStatus is LocalServerStatus.Stopping ||
        rustStatus is LocalServerStatus.Running || terminalConnected -> DsStatusTone.WARNING
    else -> DsStatusTone.DANGER
}

fun terminalServiceVisualStatus(
    connected: Boolean,
    connecting: Boolean,
    hasError: Boolean
): RuntimeStatusVisual = when {
    connecting -> RuntimeStatusVisual(R.string.workspace_runtime_connecting, DsStatusTone.WARNING)
    connected -> RuntimeStatusVisual(R.string.workspace_runtime_connected, DsStatusTone.SUCCESS)
    hasError -> RuntimeStatusVisual(R.string.workspace_runtime_not_connected, DsStatusTone.DANGER)
    else -> RuntimeStatusVisual(R.string.workspace_runtime_not_connected, DsStatusTone.DANGER)
}

fun AgentRunPhase.toDsStatusTone(): DsStatusTone = when (this) {
    AgentRunPhase.COMPLETED -> DsStatusTone.SUCCESS
    AgentRunPhase.FAILED -> DsStatusTone.DANGER
    AgentRunPhase.WAITING_APPROVAL,
    AgentRunPhase.WAITING_INPUT,
    AgentRunPhase.RATE_LIMITED,
    AgentRunPhase.RETRYING,
    AgentRunPhase.RECONNECTING -> DsStatusTone.WARNING
    else -> DsStatusTone.NEUTRAL
}

/** The trace already shows individual actions. Keep other surfaces and exceptional phases specific. */
@StringRes
internal fun workingLabelResource(@StringRes label: Int, summarizeTools: Boolean): Int {
    if (!summarizeTools) return label
    return when (label) {
        R.string.agclio_chat_run_phase_reading,
        R.string.agclio_chat_run_phase_searching,
        R.string.agclio_chat_run_phase_editing,
        R.string.agclio_chat_run_phase_running_command,
        R.string.agclio_chat_run_phase_calling_mcp,
        R.string.agclio_chat_run_phase_testing_building -> R.string.agclio_chat_run_phase_executing
        else -> label
    }
}

/** The compact UI label, without rewriting native diagnostics or phase values. */
@StringRes
fun AgentRunPhase.compactLabelResource(): Int = when (this) {
    AgentRunPhase.IDLE -> R.string.agclio_chat_run_phase_idle
    AgentRunPhase.QUEUED -> R.string.agclio_execution_state_queued
    AgentRunPhase.WAITING_MODEL -> R.string.agclio_chat_run_phase_waiting_model
    AgentRunPhase.THINKING -> R.string.agclio_chat_run_phase_thinking
    AgentRunPhase.GENERATING -> R.string.agclio_chat_run_phase_generating
    AgentRunPhase.READING -> R.string.agclio_chat_run_phase_reading
    AgentRunPhase.SEARCHING -> R.string.agclio_chat_run_phase_searching
    AgentRunPhase.EDITING -> R.string.agclio_chat_run_phase_editing
    AgentRunPhase.RUNNING_COMMAND -> R.string.agclio_chat_run_phase_running_command
    AgentRunPhase.CALLING_MCP -> R.string.agclio_chat_run_phase_calling_mcp
    AgentRunPhase.TESTING_BUILDING -> R.string.agclio_chat_run_phase_testing_building
    AgentRunPhase.DELEGATING -> R.string.agclio_chat_run_phase_delegating
    AgentRunPhase.WAITING_APPROVAL -> R.string.agclio_execution_state_waiting_approval
    AgentRunPhase.WAITING_INPUT -> R.string.agclio_execution_state_waiting_input
    AgentRunPhase.COMPACTING -> R.string.agclio_chat_run_phase_compacting
    AgentRunPhase.RETRYING -> R.string.agclio_chat_run_phase_retrying
    AgentRunPhase.RATE_LIMITED -> R.string.agclio_chat_run_phase_rate_limited
    AgentRunPhase.RECONNECTING -> R.string.agclio_chat_run_phase_reconnecting
    AgentRunPhase.COMPLETED -> R.string.agclio_execution_state_success
    AgentRunPhase.INTERRUPTED -> R.string.agclio_chat_run_phase_interrupted
    AgentRunPhase.FAILED -> R.string.agclio_execution_state_failed
    AgentRunPhase.CANCELED -> R.string.agclio_execution_state_canceled
}
