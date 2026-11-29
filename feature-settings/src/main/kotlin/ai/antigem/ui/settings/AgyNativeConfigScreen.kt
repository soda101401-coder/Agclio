package ai.antigem.ui.settings

import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun usesNativeAgySettings(): Boolean {
    val context = LocalContext.current
    return !AuthPreferences.currentRemoteMode && AcpPreferences.get(context).selection(AgentKind.AGY) == "acp"
}

@Composable
internal fun AgyNativeConfigScreen(kind: AgyNativeConfigKind) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    key(runtime.id, kind) {
        val scope = rememberCoroutineScope()
        var snapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
        var draft by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var saved by remember { mutableStateOf(false) }
        var confirmSave by remember { mutableStateOf(false) }
        var confirmReload by remember { mutableStateOf(false) }
        var showEditor by remember { mutableStateOf(false) }

        fun perform(save: Boolean) {
            if (busy) return
            val before = snapshot
            val text = draft
            busy = true
            error = null
            saved = false
            scope.launch {
                try {
                    val result = if (save) manager.save(checkNotNull(before), text) else manager.inspect(kind)
                    snapshot = result
                    draft = result.text
                    saved = save
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法处理原生配置。"
                } finally { busy = false }
            }
        }
        LaunchedEffect(Unit) { perform(false) }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            DsHintBanner(text = if (kind == AgyNativeConfigKind.MCP)
                "直接管理 AGY 全局 MCP 原生配置。不会通过 ACP 注入工具，也不会测试连接或调用模型。工作区与插件配置仍由 CLI 自己加载。"
            else "直接管理 AGY 官方全局 settings.json。权限规则、沙箱、执行模式及额度相关配置由 CLI 自己解释；不修改 Android 或 Hub 权限。")
            snapshot?.let { state ->
                val entries = remember(state) {
                    ai.antigem.data.agent.agy.nativeAgyConfigEntries(kind, state.text)
                }
                if (entries == null) {
                    DsHintBanner(text = "现有配置无法解析。可在原生编辑区修正，不会自动覆盖文件。", tone = DsStatusTone.DANGER)
                } else if (entries.isNotEmpty()) {
                    DsSectionHeader(if (kind == AgyNativeConfigKind.MCP) "已配置服务器" else "当前原生设置")
                    DsSettingsGroup(entries.size) { index ->
                        val entry = entries[index]
                        DsSettingsRow(title = entry.name, subtitle = entry.detail)
                    }
                } else if (kind == AgyNativeConfigKind.MCP) {
                    DsHintBanner(text = "全局配置中没有 MCP 服务器。项目及插件自带的服务器不在此列表中。")
                }
                DsGroupedCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(state.path, style = MaterialTheme.typography.bodySmall)
                        Text(if (state.exists) "原生配置已读取" else "尚无文件 · 保存时创建",
                            style = MaterialTheme.typography.bodySmall)
                        DsSettingsRow(title = "编辑原生配置", expanded = showEditor,
                            onClick = { showEditor = !showEditor })
                        DsExpandableContent(expanded = showEditor) {
                            Text("配置可能包含密钥，请勿共享。只保存你明确修改的内容。",
                                style = MaterialTheme.typography.bodySmall)
                            DsTextField(value = draft, onValueChange = { draft = it; saved = false },
                                enabled = !busy, singleLine = false, minLines = 8, maxLines = 22,
                                placeholder = "{}")
                            DsActionPair(secondaryLabel = "重新读取", primaryLabel = "保存",
                                onSecondary = { if (draft != state.text) confirmReload = true else perform(false) },
                                onPrimary = { confirmSave = true },
                                primaryEnabled = !busy && draft != state.text, secondaryEnabled = !busy)
                        }
                    }
                }
            }
            if (busy) DsLoadingRow(label = "正在处理原生配置…")
            error?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER,
                    actionLabel = "重新读取", onAction = {
                        if (snapshot?.text != draft && snapshot != null) confirmReload = true else perform(false)
                    })
            }
            if (saved) DsHintBanner(text = "文件已保存并重新读取核对。CLI 是否已重新加载，请在下次连接或原生终端确认。")
            DsSettingsGroup(1) {
                DsSettingsRow(title = "官方配置定义", icon = DsRoundedIcons.External,
                    onClick = { uri.openUri(if (kind == AgyNativeConfigKind.MCP)
                        "https://antigravity.google/docs/mcp?tab=cli" else "https://antigravity.google/docs/settings?tab=cli") })
            }
        }
        if (confirmSave) DsConfirmDialog(title = "保存原生配置？",
            message = "直接修改当前运行环境的官方配置文件。请确认工具来源、权限和额度设置符合预期。",
            confirmLabel = "保存", dismissLabel = "取消", onDismiss = { confirmSave = false },
            onConfirm = { confirmSave = false; perform(true) })
        if (confirmReload) DsConfirmDialog(title = "放弃未保存修改？",
            message = "重新读取 CLI 原始配置，不保存当前编辑。", confirmLabel = "重新读取", dismissLabel = "取消",
            onDismiss = { confirmReload = false }, onConfirm = { confirmReload = false; perform(false) })
    }
}
