package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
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
    val remote = AuthPreferences.currentRemoteMode
    val remoteStatus by LocalServerManager.status.collectAsState()
    val hostStatus by LocalServerManager.rustHostStatus.collectAsState()
    val hub by LocalServerManager.agyHubPreviewStatus.collectAsState()
    val status = if (remote) remoteStatus else hostStatus
    val remoteLog by RemoteServerManager.log.collectAsState()
    val sshState by RemoteServerManager.sshState.collectAsState()
    var inventory by remember(remote) { mutableStateOf(NativeServiceInventory(null, emptyList())) }
    LaunchedEffect(remote, hostStatus) {
        while (true) {
            if (remote) RemoteServerManager.refreshLog(context)
            else inventory = LocalServerManager.nativeServiceInventory()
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
    val connection = LocalServerManager.rustHostConnection()
    val content = if (remote) remoteLog.ifBlank { "SSH：${sshState.message}\n\n还没有日志。" }
    else buildString {
        appendLine("Rust Bridge · $statusText")
        connection.generation?.let { appendLine("宿主代次：$it") }
        if (hub.selected) appendLine("AGY Hub：${hub.phase}")
        if (inventory.hostGeneration != null && inventory.hostGeneration == connection.generation) {
            for (entry in inventory.entries) {
                val phase = when (entry.phase) {
                    NativeServicePhase.UNSUPPORTED -> "不支持"
                    NativeServicePhase.UNBOUND -> "未绑定"
                    NativeServicePhase.STARTING -> "启动中"
                    NativeServicePhase.LIVE -> "服务在线"
                    NativeServicePhase.STOPPING -> "停止中"
                    NativeServicePhase.REAPED -> "已回收"
                    NativeServicePhase.FAILED -> "失败"
                    NativeServicePhase.UNKNOWN -> "未确认"
                }
                appendLine("${entry.agent} · $phase" +
                    (entry.generation?.let { " · 代次 $it" } ?: "") +
                    (entry.exitCode?.let { " · 退出码 $it" } ?: ""))
            }
        }
        appendLine()
        appendLine("以上为实际服务状态，不是 Agent 终端日志。")
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.85f),
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(Modifier.fillMaxSize().padding(AntiGemDesign.spacing.md)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val dot = when (status) {
                        is LocalServerStatus.Running -> AppColors.success
                        is LocalServerStatus.Starting, is LocalServerStatus.Stopping -> AppColors.warning
                        is LocalServerStatus.Error -> AppColors.danger
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (remote) stringResource(R.string.local_server_output_dialog_server_logs_ssh)
                            else "本地运行服务", style = AntiGemDesign.typography.rowTitle)
                        Text(statusText, style = AntiGemDesign.typography.rowSubtitle, color = dot)
                    }
                    DsIconButton(icon = DsRoundedIcons.Copy,
                        label = stringResource(R.string.local_server_output_dialog_copy_log),
                        onClick = {
                            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Service diagnostics", content))
                        }, modifier = Modifier.size(AntiGemDesign.sizes.touchTarget))
                    if (status is LocalServerStatus.Running || status is LocalServerStatus.Starting) {
                        DsIconButton(icon = DsRoundedIcons.Stop,
                            label = stringResource(R.string.local_server_output_dialog_stop_server),
                            onClick = { if (remote) LocalServerManager.stopServer() else LocalServerManager.stopRustHost() },
                            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget), tint = AppColors.danger)
                    } else {
                        DsIconButton(icon = DsRoundedIcons.Play,
                            label = stringResource(R.string.local_server_output_dialog_start_server),
                            onClick = { LocalServerManager.restartServer(context) },
                            enabled = status !is LocalServerStatus.Stopping,
                            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget))
                    }
                    DsIconButton(icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close), onClick = onDismiss,
                        modifier = Modifier.size(AntiGemDesign.sizes.touchTarget))
                }
                Spacer(Modifier.height(10.dp))
                Surface(Modifier.fillMaxWidth().weight(1f), shape = RoundedCornerShape(AntiGemDesign.radii.md),
                    color = AppColors.terminalBg, border = BorderStroke(1.dp, AppColors.editorBorder)) {
                    Column(Modifier.fillMaxSize().padding(10.dp).verticalScroll(rememberScrollState())) {
                        Text(content, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            lineHeight = 18.sp, color = AppColors.editorText)
                    }
                }
            }
        }
    }
}
