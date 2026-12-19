package ai.antigem.ui.components

import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.text.selection.SelectionContainer
import kotlinx.coroutines.ensureActive
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.NativeServiceInventory
import ai.antigem.data.local.NativeServicePhase
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.theme.*
import kotlinx.coroutines.delay

private enum class LocalServerDialogMode {
    REMOTE,
    EXTERNAL,
    LOCAL
}

private enum class NativeServiceListState {
    LOADING,
    WARNING,
    EMPTY,
    LIST
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalServerOutputDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val preferences = remember(context) { AuthPreferences.getInstance(context) }
    val remote by preferences.observeRemoteMode().collectAsState(initial = AuthPreferences.currentRemoteMode)
    val bridgeUrl by preferences.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by preferences.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val external = remember(remote, bridgeUrl, hubUrl) { AuthPreferences.isRemoteEndpoint() }
    val local = !external
    val remoteStatus by LocalServerManager.status.collectAsState()
    val hostStatus by LocalServerManager.rustHostStatus.collectAsState()
    val hub by LocalServerManager.agyHubPreviewStatus.collectAsState()
    val status = if (external) remoteStatus else hostStatus
    val remoteLog by RemoteServerManager.log.collectAsState()
    val sshState by RemoteServerManager.sshState.collectAsState()
    val connection = LocalServerManager.rustHostConnection()
    var inventory by remember(local, connection.generation) { mutableStateOf<NativeServiceInventory?>(null) }
    var confirmStop by remember(local, remote, connection.generation) { mutableStateOf(false) }
    LaunchedEffect(remote, local, bridgeUrl, hubUrl, hostStatus, connection.generation) {
        while (true) {
            if (remote) RemoteServerManager.refreshLog(context)
            else if (local) {
                val result = LocalServerManager.nativeServiceInventory()
                ensureActive()
                inventory = result
            }
            delay(3000)
        }
    }
    val statusText = when (val s = status) {
        is LocalServerStatus.Running -> resources.getString(R.string.local_server_output_dialog_running)
        is LocalServerStatus.Starting -> resources.getString(R.string.local_server_output_dialog_starting)
        is LocalServerStatus.Stopping -> resources.getString(R.string.local_server_output_dialog_stopping)
        is LocalServerStatus.Stopped -> resources.getString(R.string.local_server_output_dialog_stopped)
        is LocalServerStatus.Error -> resources.getString(R.string.local_server_output_dialog_error_message, s.message)
        is LocalServerStatus.Idle -> resources.getString(R.string.local_server_output_dialog_idle)
    }
    val observed = inventory?.takeIf { it.hostGeneration != null && it.hostGeneration == connection.generation }
    val content = if (remote) remoteLog.ifBlank { resources.getString(R.string.local_server_output_dialog_empty_ssh, sshState.message) }
    else if (!local) resources.getString(R.string.local_server_output_dialog_external_notice)
    else buildString {
        appendLine("Rust Bridge · $statusText")
        connection.generation?.let { appendLine(resources.getString(R.string.local_server_output_dialog_host_generation, it)) }
        if (hub.selected) appendLine(resources.getString(R.string.local_server_output_dialog_hub_phase, hub.phase))
        if (observed == null) appendLine(resources.getString(R.string.local_server_output_dialog_unverified))
        else for (entry in observed.entries) {
            appendLine("${entry.agent} · ${resources.getString(entry.phase.labelRes())}" +
                (entry.generation?.let { " · " + resources.getString(R.string.local_server_output_dialog_generation, it) } ?: "") +
                (entry.exitCode?.let { " · " + resources.getString(R.string.local_server_output_dialog_exit_code, it) } ?: "") +
                (entry.pendingTurns?.let { " · " + resources.getString(R.string.local_server_output_dialog_pending, it) } ?: ""))
        }
        appendLine()
        appendLine(resources.getString(R.string.local_server_output_dialog_copy_note))
    }
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCardColor()
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
        ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val tone = status.toDsStatusTone()
                    Column(Modifier.weight(1f)) {
                        Text(if (remote) stringResource(R.string.local_server_output_dialog_server_logs_ssh)
                            else if (local) resources.getString(R.string.local_server_output_dialog_local_title) else resources.getString(R.string.local_server_output_dialog_external_title), style = AgclioDesign.typography.rowTitle)
                        DsStatusPill(label = if (!local && !remote) resources.getString(R.string.local_server_output_dialog_external_connection) else if (status is LocalServerStatus.Error) resources.getString(R.string.local_server_output_dialog_error) else statusText,
                            tone = if (!local && !remote) DsStatusTone.NEUTRAL else tone, lifecycleDot = true)
                    }
                    DsIconButton(icon = DsRoundedIcons.Copy,
                        label = stringResource(R.string.local_server_output_dialog_copy_log),
                        onClick = {
                            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Service diagnostics", content))
                        }, modifier = Modifier.size(AgclioDesign.sizes.touchTarget))
                    if ((local || remote) && (status is LocalServerStatus.Running || status is LocalServerStatus.Starting)) {
                        DsIconButton(icon = DsRoundedIcons.Stop,
                            label = stringResource(R.string.local_server_output_dialog_stop_server),
                            onClick = {
                                if ((remote && AuthPreferences.currentRemoteMode) || (local && !AuthPreferences.isRemoteEndpoint())) {
                                    confirmStop = true
                                }
                            },
                            modifier = Modifier.size(AgclioDesign.sizes.touchTarget), tint = AppColors.danger)
                    } else if (local || remote) {
                        DsIconButton(icon = DsRoundedIcons.Play,
                            label = stringResource(R.string.local_server_output_dialog_start_server),
                            onClick = { if (remote && AuthPreferences.currentRemoteMode) LocalServerManager.restartServer(context)
                                else if (local && !AuthPreferences.isRemoteEndpoint()) LocalServerManager.startRustHost(context) },
                            enabled = status !is LocalServerStatus.Stopping,
                            modifier = Modifier.size(AgclioDesign.sizes.touchTarget))
                    }
                    DsIconButton(icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close), onClick = onDismiss,
                        modifier = Modifier.size(AgclioDesign.sizes.touchTarget))
                }
                Spacer(Modifier.height(10.dp))
                val dialogMode = when {
                    remote -> LocalServerDialogMode.REMOTE
                    !local -> LocalServerDialogMode.EXTERNAL
                    else -> LocalServerDialogMode.LOCAL
                }
                DsMorphingContent(
                    targetState = dialogMode,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    label = "local_server_dialog_mode"
                ) { mode ->
                    when (mode) {
                        LocalServerDialogMode.REMOTE -> {
                            // ui-native: preserve the remote terminal log palette and text selection.
                            Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(AgclioDesign.radii.md),
                                color = AppColors.terminalBg, border = BorderStroke(1.dp, AppColors.editorBorder)) {
                                Column(Modifier.fillMaxSize().padding(10.dp).verticalScroll(rememberScrollState())) {
                                    SelectionContainer {
                                        Text(content, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                                            lineHeight = 18.sp, color = AppColors.editorText)
                                    }
                                }
                            }
                        }
                        LocalServerDialogMode.EXTERNAL -> {
                            DsSectionFooter(text = content)
                        }
                        LocalServerDialogMode.LOCAL -> {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                val hostSubtitle = connection.generation?.let { resources.getString(R.string.local_server_output_dialog_host_generation, it) } ?: resources.getString(R.string.local_server_output_dialog_host_unknown)
                                val showBridgeSection = status is LocalServerStatus.Error || hub.selected
                                if (showBridgeSection) {
                                    DsSectionHeader(resources.getString(R.string.local_server_output_dialog_bridge_section), subtitle = hostSubtitle)
                                    if (status is LocalServerStatus.Error) DsHintBanner(text = statusText, tone = DsStatusTone.DANGER)
                                    if (hub.selected) {
                                        DsSettingsGroup(1) {
                                            DsSettingsRow(title = resources.getString(R.string.local_server_output_dialog_core_service), subtitle = when (hub.phase.name) {
                                                "READY" -> if (hub.loggedIn == true) resources.getString(R.string.local_server_output_dialog_authenticated) else resources.getString(R.string.local_server_output_dialog_login_pending)
                                                "STARTING" -> resources.getString(R.string.local_server_output_dialog_phase_starting)
                                                "FAILED", "UNREACHABLE" -> hub.error?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.local_server_output_dialog_connection_unknown)
                                                "EXITED" -> resources.getString(R.string.local_server_output_dialog_exited)
                                                "STOPPED" -> resources.getString(R.string.local_server_output_dialog_stopped)
                                                else -> resources.getString(R.string.local_server_output_dialog_unknown)
                                            })
                                        }
                                    }
                                }
                                DsSectionHeader(resources.getString(R.string.local_server_output_dialog_native_status), subtitle = if (showBridgeSection) null else hostSubtitle)
                                val serviceListState = when {
                                    observed == null && status is LocalServerStatus.Running && inventory == null -> NativeServiceListState.LOADING
                                    observed == null -> NativeServiceListState.WARNING
                                    observed.entries.isEmpty() -> NativeServiceListState.EMPTY
                                    else -> NativeServiceListState.LIST
                                }
                                DsMorphingContent(
                                    targetState = serviceListState,
                                    modifier = Modifier.fillMaxWidth(),
                                    label = "native_service_list_state"
                                ) { state ->
                                    when (state) {
                                        NativeServiceListState.LOADING ->
                                            DsLoadingRow(resources.getString(R.string.local_server_output_dialog_loading))
                                        NativeServiceListState.WARNING ->
                                            DsHintBanner(text = resources.getString(R.string.local_server_output_dialog_warning), tone = DsStatusTone.WARNING)
                                        NativeServiceListState.EMPTY ->
                                            DsEmptyState(icon = DsRoundedIcons.Terminal,
                                                title = resources.getString(R.string.local_server_output_dialog_empty), kind = DsEmptyStateKind.INLINE)
                                        NativeServiceListState.LIST -> {
                                            val entries = observed?.entries.orEmpty()
                                            DsSettingsGroup(entries.size) { index ->
                                                val entry = entries[index]
                                                DsSettingsRow(title = entry.agent.name, subtitle = listOfNotNull(
                                                    entry.generation?.let { resources.getString(R.string.local_server_output_dialog_generation, it) }, entry.exitCode?.let { resources.getString(R.string.local_server_output_dialog_exit_code, it) },
                                                    entry.pendingTurns?.let { resources.getString(R.string.local_server_output_dialog_pending, it) }).joinToString(" · ").ifBlank { null },
                                                    trailing = { DsStatusPill(stringResource(entry.phase.labelRes()), entry.phase.toVisualStatus().tone) })
                                            }
                                        }
                                    }
                                }
                                DsSectionFooter(text = resources.getString(R.string.local_server_output_dialog_footer))
                            }
                        }
                    }
                }
        }
    }
    if (confirmStop && (local || remote)) {
        DsConfirmDialog(
            title = if (remote) resources.getString(R.string.local_server_output_dialog_stop_remote) else resources.getString(R.string.local_server_output_dialog_stop_local),
            message = if (remote) {
                resources.getString(R.string.local_server_output_dialog_stop_remote_warning)
            } else {
                resources.getString(R.string.local_server_output_dialog_stop_local_warning)
            },
            confirmLabel = resources.getString(R.string.local_server_output_dialog_stop),
            dismissLabel = resources.getString(R.string.local_server_output_dialog_cancel),
            destructive = true,
            confirmEnabled = status is LocalServerStatus.Running || status is LocalServerStatus.Starting,
            onDismiss = { confirmStop = false },
            onConfirm = {
                confirmStop = false
                if (remote && AuthPreferences.currentRemoteMode) {
                    if (status is LocalServerStatus.Running || status is LocalServerStatus.Starting) {
                        LocalServerManager.stopServer()
                    }
                } else if (local && !AuthPreferences.isRemoteEndpoint() &&
                    connection.generation == LocalServerManager.rustHostConnection().generation &&
                    (status is LocalServerStatus.Running || status is LocalServerStatus.Starting)
                ) {
                    LocalServerManager.stopRustHost()
                }
            }
        )
    }
}

private fun NativeServicePhase.labelRes(): Int = when (this) {
    NativeServicePhase.UNSUPPORTED -> R.string.local_server_output_dialog_unsupported
    NativeServicePhase.UNBOUND -> R.string.local_server_output_dialog_unbound
    NativeServicePhase.STARTING -> R.string.local_server_output_dialog_phase_starting
    NativeServicePhase.LIVE -> R.string.local_server_output_dialog_live
    NativeServicePhase.STOPPING -> R.string.local_server_output_dialog_phase_stopping
    NativeServicePhase.REAPED -> R.string.local_server_output_dialog_reaped
    NativeServicePhase.FAILED -> R.string.local_server_output_dialog_failed
    NativeServicePhase.UNKNOWN -> R.string.local_server_output_dialog_unknown
}

