package ai.antigem.ui.settings

import ai.antigem.core.resources.R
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
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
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
import ai.antigem.ui.designsystem.dsStatusContentColor
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
internal fun PortForwardsCard(cardBg: Color, subtle: Color, reservedPorts: Set<Int>) {
    val context = LocalContext.current
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    var list by remember { mutableStateOf(prefs.getPortForwardsSync()) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var deleting by remember { mutableStateOf<Int?>(null) }
    var serverPort by remember { mutableStateOf("") }
    var localPort by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var serverError by remember { mutableStateOf<Int?>(null) }
    var localError by remember { mutableStateOf<Int?>(null) }
    val forwards by RemoteServerManager.localForwards.collectAsState()
    val ssh by RemoteServerManager.sshState.collectAsState()
    val live = AuthPreferences.currentRemoteMode
    val persistScope = rememberCoroutineScope()

    fun persist(next: List<AuthPreferences.PortForward>) {
        list = next
        persistScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            prefs.savePortForwardsSync(next)
            RemoteServerManager.resyncTunnels()
        }
    }
    fun edit(index: Int) {
        val item = list.getOrNull(index)
        serverPort = item?.serverPort?.toString().orEmpty()
        localPort = item?.localPort?.toString().orEmpty()
        name = item?.name.orEmpty()
        serverError = null
        localError = null
        editing = index
    }
    DsSectionHeader(stringResource(R.string.forward_rules, list.size)) {
        DsIconButton(icon = DsRoundedIcons.Add, label = stringResource(R.string.forward_add), onClick = { edit(-1) })
    }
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
            }) }, showChevron = true, onClick = { edit(index) })
    }
    editing?.let { index ->
        DsConfirmDialog(title = stringResource(if (index < 0) R.string.forward_add else R.string.forward_edit),
            confirmLabel = stringResource(R.string.claude_providers_page_save),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onDismiss = { editing = null },
            onConfirm = {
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
                    editing = null
                }
            }) {
            DsTextField(name, { name = it.take(40) },
                label = stringResource(R.string.forward_name_optional))
            DsTextField(serverPort, { serverPort = it; serverError = null; if (localPort.isBlank()) localError = null },
                label = stringResource(R.string.forward_server_port),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                supportingText = serverError?.let { stringResource(it) }, isError = serverError != null)
            DsTextField(localPort, { localPort = it; localError = null },
                label = stringResource(R.string.forward_phone_port),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                supportingText = stringResource(localError ?: R.string.forward_phone_port_hint),
                isError = localError != null)
            list.getOrNull(index)?.let { item ->
                DsSettingsRow(title = stringResource(R.string.forward_copy), icon = DsRoundedIcons.Copy, onClick = {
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
                })
                DsSettingsRow(title = stringResource(R.string.forward_delete), destructive = true, onClick = { editing = null; deleting = index })
            }
        }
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
    val scope = rememberCoroutineScope()
    val statuses by LocalServerManager.agyHubStatuses.collectAsState()
    val currentRuntime by RuntimeEnvironments.observeCurrent(context).collectAsState(
        initial = remember { RuntimeEnvironments.current(context) }
    )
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
        LocalServerManager.AgyHubPreviewPhase.READY -> if (state.loggedIn == true) "已认证" else "已启动 · 待登录"
        LocalServerManager.AgyHubPreviewPhase.STARTING -> "正在启动"
        LocalServerManager.AgyHubPreviewPhase.FAILED -> if (state.selected) "未确认 · 保留所有权保护" else "启动失败"
        LocalServerManager.AgyHubPreviewPhase.UNREACHABLE -> "原生连接未确认"
        LocalServerManager.AgyHubPreviewPhase.EXITED -> "已退出"
        LocalServerManager.AgyHubPreviewPhase.STOPPED -> "已停止"
    }
    val metaRows = buildList {
        state.runtimeLabel?.let { label ->
            val exec = state.executor?.let { " · $it" }.orEmpty()
            add("运行环境" to "$label$exec")
        }
        state.componentVersion?.let { add("AGY CLI" to it) }
        state.lsVersion?.let { add("语言服务" to it) }
        state.exitCode?.let { add("退出码" to it.toString()) }
        state.exitedAtMs?.let { time ->
            add("退出时间" to java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time)))
        }
    }
    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsStatusPill(label = "Rust Hub · $phase", tone = when (state.phase) {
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
                title = "Hub CLI 路径",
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
            val startLabel = if (state.selected) "重启 Rust Hub" else "启动 Rust Hub"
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
                    label = "停止 Rust Hub",
                    icon = DsRoundedIcons.Stop,
                    detail = "需确认",
                    enabled = !busy,
                    standalone = false,
                    onClick = { action = "stop" },
                )
            }
        }
    }
    if (busy) DsLoadingRow(label = "等待原生服务确认…")
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    action?.let { requested ->
        DsConfirmDialog(title = when {
            requested == "stop" -> "停止 Rust Hub"
            state.selected -> "重启 Rust Hub"
            else -> "启动 Rust Hub"
        }, message = if (!state.selected && requested != "stop") {
            "在 $currentRuntimeLabel 启动独立 AGY Hub，其他环境不受影响。"
        } else {
            "仅操作 $currentRuntimeLabel 的 Hub，现有账户和会话文件保留。"
        },
            confirmLabel = "继续", dismissLabel = "取消", destructive = requested == "stop",
            confirmEnabled = !busy, onDismiss = { action = null },
            onConfirm = {
                action = null
                if (ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime(currentRuntime.id) ||
                    ai.antigem.data.remote.AgyAccounts.busyForRuntime(currentRuntime.id)) {
                    error = "AGY 仍有运行任务，请先停止任务。"
                } else {
                    pageOperation.launch(scope, onStart = { error = null }) {
                        try {
                            if (requested == "stop") LocalServerManager.stopSelectedAgyHub(currentRuntime.id)
                            else LocalServerManager.restartSelectedAgyHub(context, currentRuntime)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            error = failure.message?.take(200) ?: "Hub 操作未确认"
                        }
                    }
                }
            })
    }
}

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
            Text(stringResource(R.string.rust_host_title), style = AgclioDesign.typography.rowTitle)
            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                DsStatusPill(label = stringResource(label),
                    tone = status.toDsStatusTone(), lifecycleDot = true)
                tested?.let {
                    ai.antigem.ui.designsystem.DsStatusPill(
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
                detail = stringResource(R.string.choice_questionnaire_card_request_title),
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

    val label = when (val s = status) {
        is LocalServerStatus.Running -> "桥接正在服务器上运行"
        is LocalServerStatus.Starting -> "启动中…"
        is LocalServerStatus.Stopping -> "停止中…"
        is LocalServerStatus.Stopped -> "桥接已停止"
        is LocalServerStatus.Error -> s.message
        is LocalServerStatus.Idle -> "未启动"
    }
    val tone = status.toDsStatusTone()

    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(stringResource(R.string.servers_settings_screen_server_control), style = AgclioDesign.typography.rowTitle)
            Row(verticalAlignment = Alignment.Top) {
                Column {
                    DsStatusPill(label = label, tone = tone, lifecycleDot = true)
                    if (detail.isNotBlank()) Text(detail, style = AgclioDesign.typography.rowSubtitle, color = subtle)
                }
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
        DsInsetDivider()
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_server_log),
            icon = DsRoundedIcons.Terminal,
            showChevron = true,
            onClick = onShowLog,
        )
        if (running || status is LocalServerStatus.Error || status is LocalServerStatus.Starting) {
            var confirmStopServer by remember { mutableStateOf(false) }
            DsInsetDivider()
            DsDangerRow(
                label = stringResource(R.string.chat_input_bar_stop),
                detail = "需确认",
                icon = DsRoundedIcons.Stop,
                enabled = status !is LocalServerStatus.Stopping,
                standalone = false,
                onClick = { confirmStopServer = true },
            )
            if (confirmStopServer) {
                DsConfirmDialog(
                    title = "停止远程桥接服务？",
                    message = "将断开当前 SSH 隧道与服务器桥接连接。",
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
