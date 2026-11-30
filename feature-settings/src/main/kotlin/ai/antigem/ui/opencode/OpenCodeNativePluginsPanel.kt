package ai.antigem.ui.opencode

import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** OpenCode owns the plugin runtime; shared Skills remain a separate inventory. */
@Composable
internal fun OpenCodeNativePluginsPanel(backend: OpenCodeChatBackend) {
    val project by IdeDaemonManager.activeProject.collectAsState()
    val revision by backend.nativePluginRevision.collectAsState()
    val scope = rememberCoroutineScope()
    var inventory by remember(project?.path) { mutableStateOf<OpenCodeChatBackend.NativePluginInventory?>(null) }
    var busy by remember(project?.path) { mutableStateOf(false) }
    var failure by remember(project?.path) { mutableStateOf<String?>(null) }
    var confirm by remember(project?.path) { mutableStateOf<OpenCodeBridgeClient.NativePlugin?>(null) }

    suspend fun reload(checkUpdates: Boolean = false) {
        if (busy) return
        busy = true
        failure = null
        try {
            val previous = if (checkUpdates) inventory ?: error("请先读取插件目录。") else null
            inventory = backend.readNativePlugins(previous, checkUpdates).getOrThrow()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            inventory = null
            failure = e.message ?: "无法读取原生插件。"
        } finally { busy = false }
    }

    LaunchedEffect(project?.path, revision) {
        if (!busy) reload()
    }
    SettingsContentCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("OpenCode 原生插件", style = AntiGemDesign.typography.rowTitle)
                Text(inventory?.directory ?: "当前选中的工作区", style = AntiGemDesign.typography.rowSubtitle)
            }
            DsButton(text = "刷新", kind = DsButtonKind.TEXT, enabled = !busy,
                onClick = { scope.launch { reload() } })
            if (inventory?.canCheck == true) DsButton(text = "检查更新", kind = DsButtonKind.TEXT,
                enabled = !busy, onClick = { scope.launch { reload(checkUpdates = true) } })
        }
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        if (busy) DsLoadingRow(label = "正在与 OpenCode 同步插件…")
        val items = inventory?.entries
        if (items?.isEmpty() == true) Text("当前没有原生插件", style = AntiGemDesign.typography.rowSubtitle)
        items.orEmpty().forEachIndexed { index, plugin ->
            if (index > 0) DsHairlineDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(plugin.id ?: plugin.target ?: plugin.path ?: plugin.sourceType,
                        style = AntiGemDesign.typography.rowTitle)
                    val source = when (plugin.sourceType) {
                        "package" -> "包插件"
                        "builtin" -> "内置"
                        "local" -> "本地"
                        "sdk" -> "SDK"
                        else -> plugin.sourceType
                    }
                    val status = when {
                        plugin.updating -> "更新中"
                        plugin.state == "failed" -> "加载失败"
                        plugin.outdated -> "有可用更新"
                        plugin.state == "active" -> "已加载"
                        else -> plugin.state
                    }
                    Text(listOfNotNull(source, plugin.version, status).joinToString(" · "),
                        style = AntiGemDesign.typography.rowSubtitle)
                    if (plugin.features.isNotEmpty()) Text(plugin.features.joinToString(" · "),
                        style = AntiGemDesign.typography.rowSubtitle)
                    plugin.failure?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                if (inventory?.canUpdate == true && plugin.sourceType == "package" && plugin.outdated && !plugin.updating) {
                    DsButton(text = "更新", kind = DsButtonKind.TEXT, enabled = !busy,
                        onClick = { confirm = plugin })
                }
            }
        }
        Text("此处显示 OpenCode 自身加载的插件。共享 Skills 仍在下方管理。桌面 GUI 插件不会在 Android 执行。",
            style = AntiGemDesign.typography.rowSubtitle)
    }

    confirm?.let { plugin ->
        DsConfirmDialog(title = "更新原生插件",
            message = "更新 ${plugin.target}？由 OpenCode 安装新版包并通知已加载的位置重新加载。插件可能执行代码，请确认信任来源。",
            confirmLabel = "更新", dismissLabel = "取消", confirmEnabled = !busy,
            onDismiss = { confirm = null },
            onConfirm = {
                val before = inventory
                confirm = null
                if (before != null && !busy) {
                    busy = true
                    scope.launch {
                        try {
                            backend.updateNativePlugin(before, plugin).getOrThrow()
                            AppToastHelper.showToast("OpenCode 已完成包更新，正在重新读取插件状态。", ChatToastType.INFO)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            AppToastHelper.showToast("更新未确认：${e.message}。请核对插件状态，不会自动重试。", ChatToastType.ERROR)
                        } finally { busy = false }
                        reload()
                    }
                }
            })
    }
}
