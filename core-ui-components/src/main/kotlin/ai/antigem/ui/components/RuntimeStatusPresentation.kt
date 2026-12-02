package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeHostPhase
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.annotation.StringRes

/**
 * Canonical visual projection from existing runtime/service/agent states to shared [DsStatusTone]
 * and localized status labels. Pure projection only — never probes or duplicates backend state.
 */
data class RuntimeStatusVisual(
    @StringRes val labelRes: Int,
    val tone: DsStatusTone
)

fun LocalServerStatus.toDsStatusTone(): DsStatusTone = when (this) {
    is LocalServerStatus.Running -> DsStatusTone.SUCCESS
    is LocalServerStatus.Starting, is LocalServerStatus.Stopping -> DsStatusTone.WARNING
    is LocalServerStatus.Error -> DsStatusTone.DANGER
    is LocalServerStatus.Idle, is LocalServerStatus.Stopped -> DsStatusTone.NEUTRAL
}

fun LocalServerStatus.toVisualStatus(): RuntimeStatusVisual = when (this) {
    is LocalServerStatus.Running -> RuntimeStatusVisual(R.string.runtime_host_running, DsStatusTone.SUCCESS)
    is LocalServerStatus.Starting -> RuntimeStatusVisual(R.string.runtime_host_starting, DsStatusTone.WARNING)
    is LocalServerStatus.Stopping -> RuntimeStatusVisual(R.string.runtime_host_stopping, DsStatusTone.WARNING)
    is LocalServerStatus.Error -> RuntimeStatusVisual(R.string.runtime_host_failed, DsStatusTone.DANGER)
    is LocalServerStatus.Idle, is LocalServerStatus.Stopped ->
        RuntimeStatusVisual(R.string.workspace_runtime_not_connected, DsStatusTone.NEUTRAL)
}

fun RuntimeHostPhase.toDsStatusTone(): DsStatusTone = when (this) {
    RuntimeHostPhase.RUNNING -> DsStatusTone.SUCCESS
    RuntimeHostPhase.STARTING, RuntimeHostPhase.STOPPING -> DsStatusTone.WARNING
    RuntimeHostPhase.FAILED, RuntimeHostPhase.NONZERO -> DsStatusTone.DANGER
    RuntimeHostPhase.EXITED,
    RuntimeHostPhase.CANCELLED,
    RuntimeHostPhase.LOST,
    RuntimeHostPhase.UNKNOWN -> DsStatusTone.NEUTRAL
}

fun RuntimeHostPhase.toVisualStatus(): RuntimeStatusVisual = when (this) {
    RuntimeHostPhase.STARTING -> RuntimeStatusVisual(R.string.runtime_host_starting, DsStatusTone.WARNING)
    RuntimeHostPhase.RUNNING -> RuntimeStatusVisual(R.string.runtime_host_running, DsStatusTone.SUCCESS)
    RuntimeHostPhase.STOPPING -> RuntimeStatusVisual(R.string.runtime_host_stopping, DsStatusTone.WARNING)
    RuntimeHostPhase.EXITED -> RuntimeStatusVisual(R.string.runtime_host_exited, DsStatusTone.NEUTRAL)
    RuntimeHostPhase.NONZERO -> RuntimeStatusVisual(R.string.runtime_host_nonzero, DsStatusTone.DANGER)
    RuntimeHostPhase.CANCELLED -> RuntimeStatusVisual(R.string.runtime_host_cancelled, DsStatusTone.NEUTRAL)
    RuntimeHostPhase.FAILED -> RuntimeStatusVisual(R.string.runtime_host_failed, DsStatusTone.DANGER)
    RuntimeHostPhase.LOST, RuntimeHostPhase.UNKNOWN ->
        RuntimeStatusVisual(R.string.runtime_host_unknown, DsStatusTone.NEUTRAL)
}

fun workspaceRuntimeTone(
    runtimeId: String?,
    rustStatus: LocalServerStatus,
    terminalConnected: Boolean
): DsStatusTone = when {
    runtimeId == null -> DsStatusTone.NEUTRAL
    rustStatus is LocalServerStatus.Error -> DsStatusTone.DANGER
    rustStatus is LocalServerStatus.Running && terminalConnected -> DsStatusTone.SUCCESS
    rustStatus is LocalServerStatus.Starting || rustStatus is LocalServerStatus.Stopping ||
        rustStatus is LocalServerStatus.Running || terminalConnected -> DsStatusTone.WARNING
    else -> DsStatusTone.NEUTRAL
}

fun terminalServiceVisualStatus(
    connected: Boolean,
    connecting: Boolean,
    hasError: Boolean
): RuntimeStatusVisual = when {
    connecting -> RuntimeStatusVisual(R.string.workspace_runtime_connecting, DsStatusTone.WARNING)
    connected -> RuntimeStatusVisual(R.string.workspace_runtime_connected, DsStatusTone.SUCCESS)
    hasError -> RuntimeStatusVisual(R.string.workspace_runtime_not_connected, DsStatusTone.DANGER)
    else -> RuntimeStatusVisual(R.string.workspace_runtime_not_connected, DsStatusTone.NEUTRAL)
}

fun terminalSessionTone(
    exited: Boolean,
    exitCode: Int?,
    serviceOwned: Boolean,
    connected: Boolean,
    hasDetail: Boolean
): DsStatusTone = when {
    exited && exitCode != null && exitCode != 0 -> DsStatusTone.DANGER
    exited -> DsStatusTone.NEUTRAL
    serviceOwned && (!connected || hasDetail) -> DsStatusTone.WARNING
    serviceOwned -> DsStatusTone.SUCCESS
    else -> DsStatusTone.NEUTRAL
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
