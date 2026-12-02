package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeHostClient
import ai.antigem.data.local.RuntimeHostKind
import ai.antigem.data.local.RuntimeHostPhase
import ai.antigem.theme.AppColors
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsHairlineDivider
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A view of existing connection states, never a liveness probe. */
@Composable
internal fun WorkspaceRuntimeDot(runtimeId: String?, onClick: () -> Unit) {
    val rust by LocalServerManager.rustHostStatus.collectAsState()
    val terminalConnected by RuntimeHostClient.connected.collectAsState()
    val color = when {
        runtimeId == null -> MaterialTheme.colorScheme.onSurfaceVariant
        rust is LocalServerStatus.Error -> AppColors.danger
        rust is LocalServerStatus.Running && terminalConnected -> AppColors.success
        rust is LocalServerStatus.Starting || rust is LocalServerStatus.Stopping ||
            rust is LocalServerStatus.Running || terminalConnected -> AppColors.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = stringResource(R.string.workspace_runtime_tab)
    Box(
        Modifier.size(32.dp).clip(CircleShape)
            .clickable(onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
    }
}

private fun runtimeName(id: String): String = when {
    id == "app:termux" -> "Termux"
    id == "app:android" -> "Android"
    id.startsWith("app:chroot:") -> "Ubuntu (chroot)"
    id.startsWith("app:linux:") -> id.removePrefix("app:linux:").replaceFirstChar { it.uppercaseChar() }
    else -> id
}

private fun serviceEnvironment(id: String?): String? = when {
    id == "app:termux" -> "termux"
    id == "app:android" -> "android"
    id?.startsWith("app:linux:") == true -> id.removePrefix("app:linux:")
    else -> null
}

@Composable
internal fun WorkspaceRuntimePanel(runtimeId: String?, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rust by LocalServerManager.rustHostStatus.collectAsState()
    val connected by RuntimeHostClient.connected.collectAsState()
    val snapshot by RuntimeHostClient.snapshot.collectAsState()
    val sessions by LocalTerminalManager.sessions.collectAsState()
    var connecting by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    val unavailableLabel = stringResource(R.string.runtime_native_host_unavailable)
    val unknownLabel = stringResource(R.string.workspace_runtime_connection_unconfirmed)
    val reconnect = stringResource(R.string.workspace_runtime_reconnect)
    val reconnectTerminal: () -> Unit = {
        if (!connecting) {
            connecting = true
            connectError = null
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { RuntimeHostClient.connect(context.applicationContext) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    connectError = failure.message ?: unknownLabel
                } finally {
                    connecting = false
                }
            }
        }
    }
    val rustLabel = when (rust) {
        is LocalServerStatus.Running -> R.string.runtime_host_running
        is LocalServerStatus.Starting -> R.string.runtime_host_starting
        is LocalServerStatus.Stopping -> R.string.runtime_host_stopping
        is LocalServerStatus.Error -> R.string.runtime_host_failed
        else -> R.string.workspace_runtime_not_connected
    }
    val rustColor = when (rust) {
        is LocalServerStatus.Running -> AppColors.success
        is LocalServerStatus.Starting, is LocalServerStatus.Stopping -> AppColors.warning
        is LocalServerStatus.Error -> AppColors.danger
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val targetTabs = remember(runtimeId, sessions) {
        if (runtimeId == null) emptyList()
        else sessions.filter { it.runtime?.id == runtimeId }
    }
    val environment = serviceEnvironment(runtimeId)
    val otherRecords = remember(environment, snapshot, targetTabs) {
        if (environment == null) emptyList() else {
            val tabIds = targetTabs.map { it.id }.toSet()
            snapshot?.sessions.orEmpty().filter {
                it.environment == environment &&
                    it.kind in setOf(RuntimeHostKind.ANDROID_PTY, RuntimeHostKind.LINUX_PTY, RuntimeHostKind.TERMUX_PTY) &&
                    "hosted-${it.requestId}" !in tabIds
            }.sortedWith(compareByDescending<ai.antigem.data.local.RuntimeHostSession> { it.phase.active }
                .thenByDescending { it.startedAt }).let { records ->
                    records.filter { it.phase.active } + records.filterNot { it.phase.active }.take(8)
                }
        }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(runtimeId?.let(::runtimeName) ?: stringResource(R.string.workspace_runtime_owner_unknown),
            style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.workspace_runtime_shared),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        WorkspaceRuntimeRow(stringResource(R.string.runtime_local_role_bridge), stringResource(rustLabel), rustColor,
            action = if (rust !is LocalServerStatus.Running && rust !is LocalServerStatus.Starting && rust !is LocalServerStatus.Stopping) {
                {
                    if (LocalServerManager.rustHostAvailable(context)) {
                        LocalServerManager.startRustHost(context, restart = false)
                    } else {
                        ai.antigem.ui.components.AppToastHelper.showToast(unavailableLabel,
                            ai.antigem.ui.components.ChatToastType.ERROR)
                    }
                }
            } else null, actionLabel = reconnect)
        (rust as? LocalServerStatus.Error)?.message?.let { Text(it,
            style = MaterialTheme.typography.bodySmall, color = AppColors.danger) }
        DsHairlineDivider()
        WorkspaceRuntimeRow(
            stringResource(R.string.workspace_runtime_terminal_service),
            stringResource(when {
                connecting -> R.string.workspace_runtime_connecting
                connected -> R.string.workspace_runtime_connected
                else -> R.string.workspace_runtime_not_connected
            }),
            when {
                connecting -> AppColors.warning
                connected -> AppColors.success
                connectError != null -> AppColors.danger
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            action = if (!connected && !connecting) reconnectTerminal else null, actionLabel = reconnect
        )
        connectError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = AppColors.danger) }
        DsHairlineDivider()
        Text(stringResource(R.string.workspace_runtime_sessions), style = MaterialTheme.typography.titleSmall)
        if (runtimeId == null || targetTabs.isEmpty() && otherRecords.isEmpty()) {
            Text(stringResource(when {
                runtimeId == null -> R.string.workspace_runtime_owner_unknown
                !connected -> R.string.workspace_runtime_connection_unconfirmed
                else -> R.string.workspace_runtime_no_sessions
            }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        targetTabs.forEach { session ->
            key(session.id) {
                WorkspaceTerminalTab(session, connected, connecting, reconnectTerminal) {
                    LocalTerminalManager.selectSession(session.id, context)
                    onOpenTerminal()
                }
            }
        }
        otherRecords.forEach { record ->
            val phase = if (!connected && record.phase.active) RuntimeHostPhase.UNKNOWN else record.phase
            val label = when (phase) {
                RuntimeHostPhase.STARTING -> R.string.runtime_host_starting
                RuntimeHostPhase.RUNNING -> R.string.runtime_host_running
                RuntimeHostPhase.STOPPING -> R.string.runtime_host_stopping
                RuntimeHostPhase.EXITED -> R.string.runtime_host_exited
                RuntimeHostPhase.NONZERO -> R.string.runtime_host_nonzero
                RuntimeHostPhase.CANCELLED -> R.string.runtime_host_cancelled
                RuntimeHostPhase.FAILED -> R.string.runtime_host_failed
                RuntimeHostPhase.LOST, RuntimeHostPhase.UNKNOWN -> R.string.runtime_host_unknown
            }
            WorkspaceRuntimeRow(record.executor + " · " + record.requestId.take(8), stringResource(label),
                when (phase) {
                    RuntimeHostPhase.RUNNING -> AppColors.success
                    RuntimeHostPhase.STARTING, RuntimeHostPhase.STOPPING -> AppColors.warning
                    RuntimeHostPhase.FAILED, RuntimeHostPhase.NONZERO -> AppColors.danger
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                })
            record.detail?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // This is the general terminal UI, not an implicit command or new shell launch.
        TextButton(onClick = onOpenTerminal) { Text(stringResource(R.string.workspace_runtime_open_terminal)) }
    }
}

@Composable
private fun WorkspaceTerminalTab(
    session: LocalPtySession,
    connected: Boolean,
    connecting: Boolean,
    reconnect: () -> Unit,
    onOpen: () -> Unit
) {
    val title by session.title.collectAsState()
    val exited by session.isExited.collectAsState()
    val exitCode by session.exitCode.collectAsState()
    val detail by session.hostStatus.collectAsState()
    val label = when {
        exited && exitCode != null -> stringResource(R.string.workspace_runtime_exit_code, exitCode!!)
        exited -> stringResource(R.string.runtime_local_execution_exited)
        session.serviceOwned && (!connected || detail != null) -> stringResource(R.string.workspace_runtime_connection_unconfirmed)
        session.serviceOwned -> stringResource(R.string.workspace_runtime_connected)
        else -> stringResource(R.string.workspace_runtime_session_alive)
    }
    val color = when {
        exited && exitCode != null && exitCode != 0 -> AppColors.danger
        exited -> MaterialTheme.colorScheme.onSurfaceVariant
        session.serviceOwned && (!connected || detail != null) -> AppColors.warning
        session.serviceOwned -> AppColors.success
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    WorkspaceRuntimeRow(title, label, color,
        onClick = onOpen, action = if (!exited && session.serviceOwned && !connecting && (!connected || detail != null)) reconnect else null,
        actionLabel = stringResource(R.string.workspace_runtime_reconnect))
    detail?.takeIf { it.isNotBlank() }?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WorkspaceRuntimeRow(
    title: String,
    status: String,
    color: Color,
    action: (() -> Unit)? = null,
    actionLabel: String = "",
    onClick: (() -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(status, style = MaterialTheme.typography.labelSmall, color = color,
            modifier = Modifier.widthIn(max = 112.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (action != null) TextButton(onClick = action, contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(actionLabel, style = MaterialTheme.typography.labelMedium)
        }
    }
}
