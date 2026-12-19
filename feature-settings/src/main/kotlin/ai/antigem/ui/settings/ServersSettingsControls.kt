package ai.antigem.ui.settings

import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.toDsStatusTone
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.designsystem.dsStatusContentColor
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun PortForwardsCard(
    cardBg: Color,
    subtle: Color,
    reservedPorts: Set<Int>,
    editingIndex: Int?,
    onEditingIndexChange: (Int?) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    var list by remember { mutableStateOf(prefs.getPortForwardsSync()) }
    var deleting by remember { mutableStateOf<Int?>(null) }
    var lastEditIndex by remember { mutableIntStateOf(-1) }
    var serverPort by remember { mutableStateOf("") }
    var localPort by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var serverError by remember { mutableStateOf<Int?>(null) }
    var localError by remember { mutableStateOf<Int?>(null) }
    val forwards by RemoteServerManager.localForwards.collectAsState()
    val ssh by RemoteServerManager.sshState.collectAsState()
    val live = AuthPreferences.currentRemoteMode
    val persistScope = rememberCoroutineScope()
    val scrollToTop = LocalDsScrollToTop.current

    fun persist(next: List<AuthPreferences.PortForward>) {
        list = next
        persistScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            prefs.savePortForwardsSync(next)
            RemoteServerManager.resyncTunnels()
        }
    }

    LaunchedEffect(editingIndex) {
        val idx = editingIndex ?: return@LaunchedEffect
        val wasOpen = lastEditIndex != idx && editingIndex != null
        lastEditIndex = idx
        val item = list.getOrNull(idx)
        serverPort = item?.serverPort?.toString().orEmpty()
        localPort = item?.localPort?.toString().orEmpty()
        name = item?.name.orEmpty()
        serverError = null
        localError = null
        if (wasOpen) scrollToTop?.invoke()
    }

    val formIndex = editingIndex ?: lastEditIndex

    DsTopBarExpandCard(
        expanded = editingIndex != null,
        title = stringResource(if (formIndex < 0) R.string.forward_add else R.string.forward_edit),
        label = "port_forward_expand_card"
    ) {
        DsTextField(
            label = stringResource(R.string.forward_name_optional),
            value = name,
            onValueChange = { name = it.take(40) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.forward_server_port),
                value = serverPort,
                onValueChange = { serverPort = it; serverError = null; if (localPort.isBlank()) localError = null },
                supportingText = serverError?.let { stringResource(it) },
                isError = serverError != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            DsFormFieldRow(
                label = stringResource(R.string.forward_phone_port),
                value = localPort,
                onValueChange = { localPort = it; localError = null },
                supportingText = stringResource(localError ?: R.string.forward_phone_port_hint),
                isError = localError != null,
                showDivider = false,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        }
        list.getOrNull(formIndex)?.let { item ->
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.forward_copy),
                icon = DsRoundedIcons.Copy,
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    val copied = try {
                        if (cm == null) false else {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                context.getString(R.string.forward_clipboard_label), "http://127.0.0.1:${item.localPort}"
                            ))
                            true
                        }
                    } catch (_: RuntimeException) {
                        false
                    }
                    AppToastHelper.showToast(
                        context.getString(if (copied) R.string.forward_copied else R.string.forward_copy_failed),
                        if (copied) ChatToastType.SUCCESS else ChatToastType.ERROR
                    )
                }
            )
            DsSettingsRow(
                title = stringResource(R.string.forward_delete),
                destructive = true,
                onClick = {
                    onEditingIndexChange(null)
                    deleting = formIndex
                }
            )
        }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.claude_providers_page_save),
            onSecondary = { onEditingIndexChange(null) },
            onPrimary = {
                val index = editingIndex ?: return@DsActionPair
                val sp = serverPort.trim().toIntOrNull()
                val lp = if (localPort.isBlank()) sp else localPort.trim().toIntOrNull()
                serverError = if (sp == null || sp !in 1..65535) R.string.forward_invalid_server else null
                localError = when {
                    localPort.isBlank() && serverError != null -> null
                    lp == null || lp !in 1024..65535 -> R.string.forward_invalid_local
                    lp in reservedPorts -> R.string.forward_reserved
                    list.withIndex().any { it.index != index && it.value.localPort == lp } -> R.string.forward_duplicate
                    else -> null
                }
                if (serverError == null && localError == null && sp != null && lp != null) {
                    val item = AuthPreferences.PortForward(sp, lp, name.trim(), list.getOrNull(index)?.enabled ?: true)
                    persist(if (index < 0) list + item else list.toMutableList().also { it[index] = item })
                    onEditingIndexChange(null)
                }
            }
        )
    }

    DsSectionHeader(stringResource(R.string.forward_rules, list.size))
    if (list.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Server, title = stringResource(R.string.forward_empty))
    else DsSettingsGroup(list.size, containerColor = cardBg) { index ->
        val f = list[index]
        val status = forwards[f.localPort]?.takeIf { live && ssh.connected && it.serverPort == f.serverPort }
        val active = status?.opened == true
        val failed = status?.opened == false
        val state = stringResource(when {
            !f.enabled -> R.string.forward_disabled
            active -> R.string.forward_open
            failed -> R.string.forward_failed
            !live -> R.string.forward_apply_server
            !ssh.connected -> R.string.forward_wait_ssh
            else -> R.string.forward_opening
        })
        DsSettingsRow(title = f.name.ifBlank { stringResource(R.string.forward_port_name, f.serverPort) },
            subtitle = stringResource(R.string.forward_summary, f.serverPort, f.localPort, state),
            leading = { Box(Modifier.size(8.dp).clip(CircleShape).background(
                when { active && f.enabled -> QuotaGreen; failed && f.enabled -> AppColors.danger; f.enabled -> AppColors.warning; else -> subtle })) },
            trailing = { DsSwitch(checked = f.enabled, onCheckedChange = { on ->
                persist(list.toMutableList().also { it[index] = f.copy(enabled = on) })
            }) }, showChevron = true, onClick = { onEditingIndexChange(index) })
    }
    deleting?.let { index ->
        DsConfirmDialog(title = stringResource(R.string.forward_confirm_delete), confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = true,
            onConfirm = { persist(list.filterIndexed { i, _ -> i != index }); deleting = null },
            onDismiss = { deleting = null })
    }
}

@Composable
internal fun AgyHubOwnerControls() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0] ?: java.util.Locale.getDefault()
    val scope = rememberCoroutineScope()
    val statuses by LocalServerManager.agyHubStatuses.collectAsState()
    val currentRuntime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = remember(context) { RuntimeEnvironments.current(context) })
    val currentRuntimeLabel = when (currentRuntime.identity.type) {
        ai.antigem.data.local.RuntimeEnvironmentType.TERMUX -> "Termux"
        ai.antigem.data.local.RuntimeEnvironmentType.INDEPENDENT_LINUX ->
            RuntimeEnvironments.independentDistro(currentRuntime)?.title ?: currentRuntime.id
        ai.antigem.data.local.RuntimeEnvironmentType.ANDROID_NATIVE -> "Android Native"
    }
    val state = statuses[currentRuntime.id] ?: LocalServerManager.AgyHubPreviewStatus(runtimeId = currentRuntime.id)
    val available = LocalServerManager.agyHubSelectionAvailable(context)
    val pageOperation = rememberSettingsOperation(currentRuntime.id)
    val busy by pageOperation.busy
    var action by remember(currentRuntime.id) { mutableStateOf<String?>(null) }
    var error by remember(currentRuntime.id) { mutableStateOf<String?>(null) }
    val phase = when (state.phase) {
        LocalServerManager.AgyHubPreviewPhase.READY -> if (state.loggedIn == true) stringResource(R.string.agclio_hub_controls_authenticated) else stringResource(R.string.agclio_hub_controls_pending_login)
        LocalServerManager.AgyHubPreviewPhase.STARTING -> stringResource(R.string.agclio_hub_controls_starting)
        LocalServerManager.AgyHubPreviewPhase.FAILED -> if (state.selected) stringResource(R.string.agclio_hub_controls_unconfirmed_owner) else stringResource(R.string.agclio_hub_controls_start_failed)
        LocalServerManager.AgyHubPreviewPhase.UNREACHABLE -> stringResource(R.string.agclio_hub_controls_connection_unconfirmed)
        LocalServerManager.AgyHubPreviewPhase.EXITED -> stringResource(R.string.agclio_hub_controls_exited)
        LocalServerManager.AgyHubPreviewPhase.STOPPED -> stringResource(R.string.agclio_hub_controls_stopped)
    }
    val metaRows = buildList {
        state.runtimeLabel?.let { label ->
            val exec = state.executor?.let { " · $it" }.orEmpty()
            add(stringResource(R.string.agclio_hub_controls_runtime) to "$label$exec")
        }
        state.componentVersion?.let { add("AGY CLI" to it) }
        state.lsVersion?.let { add(stringResource(R.string.agclio_hub_controls_language_server) to it) }
        state.exitCode?.let { add(stringResource(R.string.agclio_hub_controls_exit_code) to it.toString()) }
        state.exitedAtMs?.let { time ->
            add(stringResource(R.string.agclio_hub_controls_exited_at) to java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.MEDIUM, locale).format(java.util.Date(time)))
        }
    }
    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Text("Rust Hub", style = AgclioDesign.typography.rowTitle)
            DsStatusPill(label = phase, tone = when (state.phase) {
                LocalServerManager.AgyHubPreviewPhase.READY -> if (state.loggedIn == true) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                LocalServerManager.AgyHubPreviewPhase.FAILED, LocalServerManager.AgyHubPreviewPhase.UNREACHABLE -> DsStatusTone.WARNING
                else -> DsStatusTone.NEUTRAL
            })
            metaRows.forEach { (k, v) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        k,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        v,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    )
                }
            }
            state.error?.takeIf { state.phase in setOf(LocalServerManager.AgyHubPreviewPhase.FAILED, LocalServerManager.AgyHubPreviewPhase.UNREACHABLE) }?.let {
                DsHintBanner(text = it, tone = DsStatusTone.WARNING)
            }
        }
        var hasRowAbove = false
        state.cliPath?.takeIf { it.isNotBlank() }?.let { cliPath ->
            DsHairlineDivider()
            AgentSettingsDetails(
                title = stringResource(R.string.agclio_hub_controls_hub_cli_path),
                icon = DsRoundedIcons.Terminal,
                standalone = false,
            ) {
                SelectionContainer {
                    Text(cliPath, style = AgclioDesign.typography.codeInline)
                }
            }
            hasRowAbove = true
        }
        if (available || state.selected) {
            val startLabel = if (state.selected) stringResource(R.string.agclio_hub_controls_restart) else stringResource(R.string.agclio_hub_controls_start)
            if (hasRowAbove) DsInsetDivider() else DsHairlineDivider()
            DsSettingsRow(
                title = startLabel,
                icon = if (state.selected) DsRoundedIcons.Refresh else DsRoundedIcons.Play,
                showChevron = true,
                enabled = !busy && state.phase != LocalServerManager.AgyHubPreviewPhase.STARTING,
                onClick = { action = "restart" },
            )
            if (state.selected) {
                DsInsetDivider()
                DsDangerRow(
                    label = stringResource(R.string.agclio_hub_controls_stop),
                    icon = DsRoundedIcons.Stop,
                    enabled = !busy,
                    standalone = false,
                    onClick = { action = "stop" },
                )
            }
        }
    }
    if (busy) DsLoadingRow(label = stringResource(R.string.agclio_hub_controls_wait_confirmation))
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    action?.let { requested ->
        DsConfirmDialog(title = when {
            requested == "stop" -> stringResource(R.string.agclio_hub_controls_stop)
            state.selected -> stringResource(R.string.agclio_hub_controls_restart)
            else -> stringResource(R.string.agclio_hub_controls_start)
        }, message = if (!state.selected && requested != "stop") {
            stringResource(R.string.agclio_hub_controls_start_message, currentRuntimeLabel)
        } else {
            stringResource(R.string.agclio_hub_controls_scope_message, currentRuntimeLabel)
        },
            confirmLabel = stringResource(R.string.agclio_hub_controls_continue), dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = requested == "stop",
            confirmEnabled = !busy, onDismiss = { action = null },
            onConfirm = {
                action = null
                if (ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime(currentRuntime.id) ||
                    ai.antigem.data.remote.AgyAccounts.busyForRuntime(currentRuntime.id)) {
                    error = resources.getString(R.string.agclio_hub_controls_active_tasks)
                } else {
                    pageOperation.launch(scope, onStart = { error = null }) {
                        try {
                            val lifecycle = ai.antigem.data.local.LocalAgentLifecycleSignal
                            val agent = ai.antigem.domain.model.AgentKind.AGY
                            if (requested == "stop") {
                                lifecycle.manualStop(context, agent, currentRuntime.id)
                                LocalServerManager.stopSelectedAgyHub(currentRuntime.id)
                            } else {
                                lifecycle.userStart(context, agent, currentRuntime.id)
                                LocalServerManager.restartSelectedAgyHub(context, currentRuntime)
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            error = failure.message?.take(200) ?: resources.getString(R.string.agclio_hub_controls_hub_action_unconfirmed)
                        }
                    }
                }
            })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RustHostControls() {
    val context = LocalContext.current
    val status by LocalServerManager.rustHostStatus.collectAsState()
    val connection = LocalServerManager.rustHostConnection()
    val scope = rememberCoroutineScope()
    var version by remember(connection.generation, status) { mutableStateOf<String?>(null) }
    var tested by remember(connection.generation, status) { mutableStateOf<Boolean?>(null) }
    var testing by remember(connection.generation, status) { mutableStateOf(false) }
    LaunchedEffect(connection.generation, status) {
        version = LocalServerManager.rustHostVersion(connection.generation)
    }
    val label = when (status) {
        is LocalServerStatus.Running -> R.string.rust_host_running
        is LocalServerStatus.Starting -> R.string.rust_host_starting
        is LocalServerStatus.Stopping -> R.string.rust_host_stopping
        is LocalServerStatus.Error -> R.string.rust_host_failed
        else -> R.string.rust_host_stopped
    }
    val running = status is LocalServerStatus.Running
    val busy = status is LocalServerStatus.Starting || status is LocalServerStatus.Stopping
    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsStatusPill(label = stringResource(label),
                    tone = status.toDsStatusTone(), lifecycleDot = true)
                tested?.let {
                    DsStatusPill(
                        label = if (it) stringResource(R.string.rust_host_bridge_reachable) else stringResource(R.string.rust_host_bridge_unreachable),
                        tone = if (it) DsStatusTone.SUCCESS else DsStatusTone.DANGER
                    )
                }
            }
            (status as? LocalServerStatus.Error)?.let {
                DsHintBanner(text = it.message, tone = DsStatusTone.DANGER)
            }
            connection.baseUrl?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            version?.let { Text(stringResource(R.string.rust_host_version_label, it), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        DsHairlineDivider()
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_test_bridge),
            subtitle = if (testing) stringResource(R.string.settings_dialog_testing) else null,
            icon = DsRoundedIcons.Gauge,
            showChevron = true,
            enabled = running && !testing,
            onClick = {
                testing = true
                scope.launch {
                    val observed = LocalServerManager.rustHostVersion(connection.generation)
                    version = observed
                    tested = observed != null
                    testing = false
                }
            },
        )
        DsInsetDivider()
        DsSettingsRow(
            title = stringResource(if (running) R.string.codex_settings_screen_restart else R.string.servers_settings_screen_start),
            icon = if (running) DsRoundedIcons.Refresh else DsRoundedIcons.Play,
            showChevron = true,
            enabled = !busy,
            onClick = { LocalServerManager.startRustHost(context, restart = running) },
        )
        if (running || status is LocalServerStatus.Error) {
            var confirmStopRust by remember { mutableStateOf(false) }
            DsInsetDivider()
            DsDangerRow(
                label = stringResource(R.string.chat_input_bar_stop),
                icon = DsRoundedIcons.Stop,
                enabled = !busy,
                standalone = false,
                onClick = { confirmStopRust = true },
            )
            if (confirmStopRust) {
                DsConfirmDialog(
                    title = stringResource(R.string.rust_host_stop_confirm_title),
                    message = stringResource(R.string.rust_host_stop_confirm_message),
                    confirmLabel = stringResource(R.string.chat_input_bar_stop),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    destructive = true,
                    onDismiss = { confirmStopRust = false },
                    onConfirm = {
                        confirmStopRust = false
                        LocalServerManager.stopRustHost()
                    }
                )
            }
        }
    }
}

@Composable
internal fun RemoteServerCard(cardBg: Color, subtle: Color, onShowLog: () -> Unit) {
    val context = LocalContext.current
    val status by LocalServerManager.status.collectAsState()
    val ssh by RemoteServerManager.sshState.collectAsState()
    val detail by RemoteServerManager.detail.collectAsState()
    val tunnels by RemoteServerManager.tunnels.collectAsState()

    val errorMessage = (status as? LocalServerStatus.Error)?.message
    val label = when (status) {
        is LocalServerStatus.Running -> stringResource(R.string.agclio_hub_controls_remote_running)
        is LocalServerStatus.Starting -> stringResource(R.string.agclio_hub_controls_remote_starting)
        is LocalServerStatus.Stopping -> stringResource(R.string.agclio_hub_controls_remote_stopping)
        is LocalServerStatus.Stopped -> stringResource(R.string.agclio_hub_controls_remote_stopped)
        is LocalServerStatus.Error -> stringResource(R.string.rust_host_failed)
        is LocalServerStatus.Idle -> stringResource(R.string.agclio_hub_controls_remote_idle)
    }
    val tone = status.toDsStatusTone()

    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(stringResource(R.string.servers_settings_screen_server_control), style = AgclioDesign.typography.rowTitle)
            DsStatusPill(label = label, tone = tone, lifecycleDot = true)
            errorMessage?.takeIf { it.isNotBlank() }?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (detail.isNotBlank() && detail != errorMessage) {
                Text(detail, style = AgclioDesign.typography.rowSubtitle, color = subtle)
            }
            Text("SSH: " + ssh.message, style = AgclioDesign.typography.rowSubtitle,
                color = if (ssh.connected) dsStatusContentColor(DsStatusTone.SUCCESS) else subtle)
            if (tunnels.isNotEmpty()) {
                Text(stringResource(R.string.servers_settings_screen_ssh_tunnels), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                tunnels.forEach { Text("• $it", style = AgclioDesign.typography.codeInline, color = subtle) }
            }
        }
        val running = status is LocalServerStatus.Running
        val busy = status is LocalServerStatus.Starting || status is LocalServerStatus.Stopping
        DsHairlineDivider()
        if (!running) {
            DsSettingsRow(
                title = stringResource(R.string.servers_settings_screen_start),
                icon = DsRoundedIcons.Play,
                showChevron = true,
                enabled = !busy,
                onClick = { LocalServerManager.startServer(context, forceRestart = false) },
            )
            DsInsetDivider()
        }
        DsSettingsRow(
            title = stringResource(R.string.codex_settings_screen_restart),
            icon = DsRoundedIcons.Refresh,
            showChevron = true,
            enabled = !busy,
            onClick = { LocalServerManager.restartServer(context) },
        )
        if (status is LocalServerStatus.Error || AppBuildConfig.isDebug) {
            DsInsetDivider()
            DsSettingsRow(
                title = stringResource(R.string.servers_settings_screen_server_log),
                icon = DsRoundedIcons.Terminal,
                showChevron = true,
                onClick = onShowLog,
            )
        }
        if (running || status is LocalServerStatus.Error || status is LocalServerStatus.Starting) {
            var confirmStopServer by remember { mutableStateOf(false) }
            DsInsetDivider()
            DsDangerRow(
                label = stringResource(R.string.chat_input_bar_stop),
                icon = DsRoundedIcons.Stop,
                enabled = status !is LocalServerStatus.Stopping,
                standalone = false,
                onClick = { confirmStopServer = true },
            )
            if (confirmStopServer) {
                DsConfirmDialog(
                    title = stringResource(R.string.agclio_hub_controls_remote_stop_title),
                    message = stringResource(R.string.agclio_hub_controls_remote_stop_message),
                    confirmLabel = stringResource(R.string.chat_input_bar_stop),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    destructive = true,
                    onDismiss = { confirmStopServer = false },
                    onConfirm = {
                        confirmStopServer = false
                        LocalServerManager.stopServer()
                    }
                )
            }
        }
    }
}
