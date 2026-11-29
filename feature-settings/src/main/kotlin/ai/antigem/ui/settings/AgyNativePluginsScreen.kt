package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyNativePluginSnapshot
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AgyNativePluginsScreen() {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val manager = remember(context) { AgyNativePluginManager(context) }
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    var snapshot by remember(runtime.id) { mutableStateOf<AgyNativePluginSnapshot?>(null) }
    var busy by remember(runtime.id) { mutableStateOf(false) }
    var error by remember(runtime.id) { mutableStateOf<String?>(null) }
    var install by remember(runtime.id) { mutableStateOf(false) }
    var name by remember(runtime.id) { mutableStateOf("") }
    var pending by remember(runtime.id) { mutableStateOf<Pair<String, String>?>(null) }

    fun perform(operation: suspend () -> AgyNativePluginSnapshot) {
        if (busy) return
        busy = true
        error = null
        val expected = runtime.id
        scope.launch {
            try {
                val result = operation()
                if (result.runtimeId == expected) snapshot = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                snapshot = null
                error = failure.message ?: "AGY 插件操作失败。"
            } finally { busy = false }
        }
    }
    LaunchedEffect(runtime.id) { perform { manager.inspect() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DsHintBanner(text = "使用 AGY 官方插件管理。插件中的自定义 Agent 可能增加额度消耗；建议优先使用内置 Agent、Rules 和 Skills。")
        DsSettingsGroup(3) { index ->
            when (index) {
                0 -> DsSettingsRow(title = "刷新已安装插件", icon = DsRoundedIcons.Refresh,
                    enabled = !busy, trailingText = snapshot?.plugins?.size?.toString(), onClick = { perform { manager.inspect() } })
                1 -> DsSettingsRow(title = "安装 Google 官方插件", icon = DsRoundedIcons.Add,
                    enabled = !busy && snapshot != null, showChevron = true,
                    onClick = { name = ""; install = true })
                else -> DsSettingsRow(title = "查看官方插件目录", icon = DsRoundedIcons.External,
                    onClick = { uri.openUri("https://antigravity.google/docs/marketplace/") })
            }
        }
        if (busy) DsLoadingRow(label = "正在读取 AGY CLI…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        snapshot?.plugins?.let { plugins ->
            if (plugins.isEmpty()) Text("未安装插件", style = MaterialTheme.typography.bodyMedium)
            plugins.forEach { plugin ->
                DsGroupedCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(plugin.name, style = MaterialTheme.typography.titleMedium)
                        Text(listOfNotNull(plugin.version, plugin.source,
                            when (plugin.enabled) { true -> "已启用"; false -> "已停用"; null -> "状态未知" }).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall)
                        plugin.components.filterValues { it.isNotEmpty() }.forEach { (kind, names) ->
                            Text("$kind · ${names.size}", style = MaterialTheme.typography.labelLarge)
                            Text(names.joinToString("、"), style = MaterialTheme.typography.bodySmall)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (plugin.enabled != null) DsButton(
                                text = if (plugin.enabled) "停用" else "启用",
                                enabled = !busy, kind = DsButtonKind.SECONDARY,
                                onClick = { pending = plugin.name to if (plugin.enabled) "disable" else "enable" })
                            DsButton(text = "卸载", enabled = !busy, kind = DsButtonKind.TEXT,
                                onClick = { pending = plugin.name to "uninstall" })
                        }
                    }
                }
            }
        }
        DsHintBanner(text = "本页仅管理 CLI 已安装插件。独立 Skills、Rules、Hooks 和原生任务面板仍由 AGY 官方终端管理；修改后请在下次连接时确认生效。")
    }
    if (install) DsConfirmDialog(title = "安装 Google 官方插件",
        message = "仅从 antigravity-plugins-official 安装，不自动启用额外 Agent。",
        confirmLabel = "安装", dismissLabel = "取消",
        confirmEnabled = !busy && AgyNativePluginManager.validName(name.trim()),
        onDismiss = { install = false }, onConfirm = {
            val before = snapshot
            val target = name.trim()
            install = false
            if (before != null) perform { manager.installOfficial(before, target) }
        }, content = { DsTextField(value = name, onValueChange = { name = it }, label = "官方插件名称") })
    pending?.let { (target, action) ->
        DsConfirmDialog(title = when (action) { "enable" -> "启用 $target？"; "disable" -> "停用 $target？"; else -> "卸载 $target？" },
            message = if (action == "enable") "启用插件可能增加工具和自定义 Agent 的额度消耗。" else "由 AGY CLI 修改原生插件配置。",
            confirmLabel = "确认", dismissLabel = "取消", destructive = action == "uninstall",
            onDismiss = { pending = null }, onConfirm = {
                val before = snapshot
                pending = null
                if (before != null) perform { manager.change(before, target, action) }
            })
    }
}
