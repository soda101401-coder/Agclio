package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.data.preferences.AppBuildConfig
import androidx.compose.foundation.shape.RoundedCornerShape
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeHostClient
import ai.antigem.data.local.RuntimeHostKind
import ai.antigem.data.local.RuntimeHostPhase
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.terminalServiceVisualStatus
import ai.antigem.ui.components.terminalSessionTone
import ai.antigem.ui.components.toVisualStatus
import ai.antigem.ui.components.workspaceRuntimeTone
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsStatusContentColor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer

/** A view of existing connection states, never a liveness probe. */
@Composable
internal fun WorkspaceRuntimeDot(
    runtimeId: String?,
    interactionSource: MutableInteractionSource? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val rust by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val terminalConnected by RuntimeHostClient.connected.collectAsStateWithLifecycle()
    val color = dsStatusContentColor(workspaceRuntimeTone(runtimeId, rust, terminalConnected))
    val pulsing = rust is LocalServerStatus.Starting || rust is LocalServerStatus.Stopping
    val pulseAlpha = ai.antigem.theme.AppMotion.statusPulseAlpha(active = pulsing)
    val label = stringResource(R.string.workspace_runtime_tab)
    val reducedMotion = AgclioDesign.reducedMotion
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier
            .height(32.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = label,
                onClick = onClick
            )
            .padding(start = 10.dp, end = 5.dp)
            .semantics { contentDescription = label }
            .graphicsLayer { alpha = if (pressed) 0.68f else 1f },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.size(7.dp)
                .graphicsLayer {
                    val s = if (pressed && !reducedMotion) 1.2f else 1f
                    scaleX = s
                    scaleY = s
                    alpha = pulseAlpha?.value ?: 1f
                }
                .background(color, CircleShape)
        )
    }
}

private fun runtimeName(id: String): String = when {
    id == "app:termux" -> "Termux"
    id == "app:android" -> "Android"
    id.startsWith("app:chroot:") -> "Ubuntu"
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
    val rust by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val connected by RuntimeHostClient.connected.collectAsStateWithLifecycle()
    val snapshot by RuntimeHostClient.snapshot.collectAsStateWithLifecycle()
    val sessions by LocalTerminalManager.sessions.collectAsStateWithLifecycle()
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
    val rustVisual = rust.toVisualStatus()
    val targetTabs = remember(runtimeId, sessions) {
        if (runtimeId == null) emptyList()
        else sessions.filter { it.runtime?.id == runtimeId }
    }
    val environment = serviceEnvironment(runtimeId)
    val otherRecords = remember(environment, snapshot, targetTabs) {
        if (environment == null) emptyList() else {
            val tabIds = targetTabs.map { it.id }.toSet()
            snapshot?.sessions.orEmpty().filter {
                it.phase.active &&
                    it.environment == environment &&
                    it.kind in setOf(RuntimeHostKind.ANDROID_PTY, RuntimeHostKind.LINUX_PTY, RuntimeHostKind.TERMUX_PTY) &&
                    "hosted-${it.requestId}" !in tabIds
            }.sortedByDescending { it.startedAt }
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
        WorkspaceRuntimeRow(stringResource(R.string.runtime_local_role_bridge), stringResource(rustVisual.labelRes), rustVisual.tone,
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
            style = MaterialTheme.typography.bodySmall, color = dsStatusContentColor(DsStatusTone.DANGER)) }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
        val terminalVisual = terminalServiceVisualStatus(connected, connecting, connectError != null)
        WorkspaceRuntimeRow(
            stringResource(R.string.workspace_runtime_terminal_service),
            stringResource(terminalVisual.labelRes),
            terminalVisual.tone,
            action = if (!connected && !connecting) reconnectTerminal else null, actionLabel = reconnect
        )
        connectError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = dsStatusContentColor(DsStatusTone.DANGER)) }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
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
            val visual = phase.toVisualStatus()
            WorkspaceRuntimeRow(
                if (AppBuildConfig.isDebug) record.executor + " · " + record.requestId.take(8) else record.executor,
                stringResource(visual.labelRes),
                visual.tone
            )
            record.detail?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // This is the general terminal UI, not an implicit command or new shell launch.
        DsButton(
            text = stringResource(R.string.workspace_runtime_open_terminal),
            onClick = onOpenTerminal,
            kind = DsButtonKind.TEXT
        )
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
    val title by session.title.collectAsStateWithLifecycle()
    val exited by session.isExited.collectAsStateWithLifecycle()
    val exitCode by session.exitCode.collectAsStateWithLifecycle()
    val detail by session.hostStatus.collectAsStateWithLifecycle()
    val label = when {
        exited && exitCode != null && exitCode != 0 -> stringResource(R.string.workspace_runtime_exit_code, exitCode!!)
        exited -> stringResource(R.string.runtime_local_execution_exited)
        session.serviceOwned && (!connected || detail != null) -> stringResource(R.string.workspace_runtime_connection_unconfirmed)
        session.serviceOwned -> stringResource(R.string.workspace_runtime_connected)
        else -> stringResource(R.string.workspace_runtime_session_alive)
    }
    val tone = terminalSessionTone(
        exited = exited,
        exitCode = exitCode,
        serviceOwned = session.serviceOwned,
        connected = connected,
        hasDetail = detail != null
    )
    WorkspaceRuntimeRow(title, label, tone,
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
    tone: DsStatusTone,
    action: (() -> Unit)? = null,
    actionLabel: String = "",
    onClick: (() -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp)
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        DsStatusPill(label = status, tone = tone, lifecycleDot = true)
        if (action != null) {
            DsButton(text = actionLabel, onClick = action, kind = DsButtonKind.TEXT)
        }
    }
}
