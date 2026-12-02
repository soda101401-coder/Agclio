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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.NativeServiceInventory
import ai.antigem.data.local.NativeServicePhase
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.theme.*
import kotlinx.coroutines.delay

@Composable
fun LocalServerOutputDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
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
    var confirmStop by remember(local, connection.generation) { mutableStateOf(false) }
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
        is LocalServerStatus.Running -> "运行中"
        is LocalServerStatus.Starting -> "启动中…"
        is LocalServerStatus.Stopping -> "停止中…"
        is LocalServerStatus.Stopped -> "已停止"
        is LocalServerStatus.Error -> "错误：${s.message}"
        is LocalServerStatus.Idle -> "空闲"
    }
    val observed = inventory?.takeIf { it.hostGeneration != null && it.hostGeneration == connection.generation }
    val content = if (remote) remoteLog.ifBlank { "SSH：${sshState.message}\n\n还没有日志。" }
    else if (!local) "当前连接为外部服务，不能使用本地宿主控制。"
    else buildString {
        appendLine("Rust Bridge · $statusText")
        connection.generation?.let { appendLine("宿主代次：$it") }
        if (hub.selected) appendLine("AGY Hub：${hub.phase}")
        if (observed == null) appendLine("原生服务清单未确认")
        else for (entry in observed.entries) {
            appendLine("${entry.agent} · ${entry.phase.displayLabel()}" +
                (entry.generation?.let { " · 代次 $it" } ?: "") +
                (entry.exitCode?.let { " · 退出码 $it" } ?: "") +
                (entry.pendingTurns?.let { " · 待处理轮次 $it" } ?: ""))
        }
        appendLine()
        appendLine("以上为实际服务状态，不是 Agent 终端日志。")
    }
    DsModalDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.85f),
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(Modifier.fillMaxSize().padding(AntiGemDesign.spacing.md)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val tone = when (status) {
                        is LocalServerStatus.Running -> DsStatusTone.SUCCESS
                        is LocalServerStatus.Starting, is LocalServerStatus.Stopping -> DsStatusTone.WARNING
                        is LocalServerStatus.Error -> DsStatusTone.DANGER
                        else -> DsStatusTone.NEUTRAL
                    }
                    Column(Modifier.weight(1f)) {
                        Text(if (remote) stringResource(R.string.local_server_output_dialog_server_logs_ssh)
                            else if (local) "本地运行服务" else "外部服务", style = AntiGemDesign.typography.rowTitle)
                        DsStatusPill(label = if (!local && !remote) "外部连接" else if (status is LocalServerStatus.Error) "错误" else statusText,
                            tone = if (!local && !remote) DsStatusTone.NEUTRAL else tone, lifecycleDot = true)
                    }
                    DsIconButton(icon = DsRoundedIcons.Copy,
                        label = stringResource(R.string.local_server_output_dialog_copy_log),
                        onClick = {
                            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Service diagnostics", content))
                        }, modifier = Modifier.size(AntiGemDesign.sizes.touchTarget))
                    if ((local || remote) && (status is LocalServerStatus.Running || status is LocalServerStatus.Starting)) {
                        DsIconButton(icon = DsRoundedIcons.Stop,
                            label = stringResource(R.string.local_server_output_dialog_stop_server),
                            onClick = { if (remote && AuthPreferences.currentRemoteMode) LocalServerManager.stopServer()
                                else if (local && !AuthPreferences.isRemoteEndpoint()) confirmStop = true },
                            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget), tint = AppColors.danger)
                    } else if (local || remote) {
                        DsIconButton(icon = DsRoundedIcons.Play,
                            label = stringResource(R.string.local_server_output_dialog_start_server),
                            onClick = { if (remote && AuthPreferences.currentRemoteMode) LocalServerManager.restartServer(context)
                                else if (local && !AuthPreferences.isRemoteEndpoint()) LocalServerManager.startRustHost(context) },
                            enabled = status !is LocalServerStatus.Stopping,
                            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget))
                    }
                    DsIconButton(icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close), onClick = onDismiss,
                        modifier = Modifier.size(AntiGemDesign.sizes.touchTarget))
                }
                Spacer(Modifier.height(10.dp))
                if (remote) {
                    Surface(Modifier.fillMaxWidth().weight(1f), shape = RoundedCornerShape(AntiGemDesign.radii.md),
                        color = AppColors.terminalBg, border = BorderStroke(1.dp, AppColors.editorBorder)) {
                        Column(Modifier.fillMaxSize().padding(10.dp).verticalScroll(rememberScrollState())) {
                            SelectionContainer {
                                Text(content, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                                    lineHeight = 18.sp, color = AppColors.editorText)
                            }
                        }
                    }
                } else if (!local) {
                    DsHintBanner(text = content)
                } else {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsSectionHeader("Rust Bridge", subtitle = connection.generation?.let { "宿主代次：$it" } ?: "宿主身份未确认")
                        if (status is LocalServerStatus.Error) DsHintBanner(text = statusText, tone = DsStatusTone.DANGER)
                        if (hub.selected) {
                            DsSettingsGroup(1) {
                                DsSettingsRow(title = "AGY Hub", subtitle = when (hub.phase.name) {
                                    "READY" -> if (hub.loggedIn == true) "已认证" else "已启动 · 待登录"
                                    "STARTING" -> "启动中"
                                    "FAILED", "UNREACHABLE" -> hub.error?.takeIf { it.isNotBlank() } ?: "连接未确认"
                                    "EXITED" -> "已退出"
                                    "STOPPED" -> "已停止"
                                    else -> "未确认"
                                })
                            }
                        }
                        DsSectionHeader("原生服务状态")
                        when {
                            observed == null && status is LocalServerStatus.Running && inventory == null ->
                                DsLoadingRow("正在核验原生服务…")
                            observed == null -> DsHintBanner(text = "当前宿主的原生服务清单未确认。", tone = DsStatusTone.WARNING)
                            observed.entries.isEmpty() -> DsEmptyState(icon = DsRoundedIcons.Terminal,
                                title = "未返回原生服务记录", kind = DsEmptyStateKind.INLINE)
                            else -> DsSettingsGroup(observed.entries.size) { index ->
                                val entry = observed.entries[index]
                                DsSettingsRow(title = entry.agent.name, subtitle = listOfNotNull(
                                    entry.generation?.let { "代次 $it" }, entry.exitCode?.let { "退出码 $it" },
                                    entry.pendingTurns?.let { "待处理轮次 $it" }).joinToString(" · ").ifBlank { null },
                                    trailing = { DsStatusPill(entry.phase.displayLabel(), entry.phase.displayTone()) })
                            }
                        }
                        DsHintBanner(text = "此处显示实际服务状态，不是 Agent 终端日志。")
                    }
                }
            }
        }
    }
    if (confirmStop && local) DsConfirmDialog(title = "停止本地运行服务",
        message = "停止 Rust 宿主及其受管服务可能中断正在运行的任务，请先结束任务。",
        confirmLabel = "停止", dismissLabel = "取消", destructive = true,
        confirmEnabled = status is LocalServerStatus.Running || status is LocalServerStatus.Starting,
        onDismiss = { confirmStop = false }, onConfirm = {
            confirmStop = false
            if (!AuthPreferences.isRemoteEndpoint() && connection.generation == LocalServerManager.rustHostConnection().generation &&
                (status is LocalServerStatus.Running || status is LocalServerStatus.Starting)) LocalServerManager.stopRustHost()
        })
}

private fun NativeServicePhase.displayLabel(): String = when (this) {
    NativeServicePhase.UNSUPPORTED -> "不支持"
    NativeServicePhase.UNBOUND -> "未绑定"
    NativeServicePhase.STARTING -> "启动中"
    NativeServicePhase.LIVE -> "服务在线"
    NativeServicePhase.STOPPING -> "停止中"
    NativeServicePhase.REAPED -> "已回收"
    NativeServicePhase.FAILED -> "失败"
    NativeServicePhase.UNKNOWN -> "未确认"
}

private fun NativeServicePhase.displayTone(): DsStatusTone = when (this) {
    NativeServicePhase.LIVE -> DsStatusTone.SUCCESS
    NativeServicePhase.STARTING, NativeServicePhase.STOPPING, NativeServicePhase.UNKNOWN -> DsStatusTone.WARNING
    NativeServicePhase.FAILED -> DsStatusTone.DANGER
    else -> DsStatusTone.NEUTRAL
}
