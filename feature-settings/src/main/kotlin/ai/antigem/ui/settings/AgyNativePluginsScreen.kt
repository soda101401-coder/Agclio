package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyNativePluginSnapshot
import ai.antigem.data.agent.agy.AgyPluginMarketplace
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
    val pageOperation = rememberSettingsOperation(runtime.id)
    val busy by pageOperation.busy
    var error by remember(runtime.id) { mutableStateOf<String?>(null) }
    var install by remember(runtime.id) { mutableStateOf(false) }
    var installFeedback by remember(runtime.id) { mutableStateOf(false) }
    var name by remember(runtime.id) { mutableStateOf("") }
    var marketplace by remember(runtime.id) { mutableStateOf(AgyPluginMarketplace.GOOGLE) }
    var pending by remember(runtime.id) { mutableStateOf<Pair<String, String>?>(null) }

    fun perform(operation: suspend () -> AgyNativePluginSnapshot) {
        val expected = runtime.id
        scope.launch {
            pageOperation.run {
                error = null
                try {
                    val result = operation()
                    if (result.runtimeId == expected) snapshot = result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    snapshot = null
                    error = failure.message ?: "AGY 插件操作失败。"
                }
            }
        }
    }
    LaunchedEffect(runtime.id) { perform { manager.inspect() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        DsHintBanner(text = "使用 AGY 官方插件管理。插件中的自定义 Agent 可能增加额度消耗；建议优先使用内置 Agent、Rules 和 Skills。")
        DsSettingsGroup(5) { index ->
            when (index) {
                0 -> DsSettingsRow(title = "刷新已安装插件", icon = DsRoundedIcons.Refresh,
                    enabled = !busy, trailingText = snapshot?.plugins?.size?.toString(), onClick = { perform { manager.inspect() } })
                1 -> DsSettingsRow(title = "安装 Google 官方插件", icon = DsRoundedIcons.Add,
                    enabled = !busy && snapshot != null, showChevron = true,
                    onClick = { name = ""; marketplace = AgyPluginMarketplace.GOOGLE; install = true })
                2 -> DsSettingsRow(title = "安装官方目录合作伙伴插件", icon = DsRoundedIcons.Add,
                    enabled = !busy && snapshot != null, showChevron = true,
                    onClick = { name = ""; marketplace = AgyPluginMarketplace.PARTNER; install = true })
                3 -> DsSettingsRow(title = "安装原生反馈插件", subtitle = "仅观察本应用启动的 AGY 会话 · 不添加 Agent 或 MCP",
                    icon = DsRoundedIcons.Add, enabled = !busy && snapshot != null &&
                        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.TERMUX &&
                        snapshot?.plugins?.none { it.name == ai.antigem.data.local.AgyNativeFeedbackLease.PLUGIN_NAME } == true,
                    onClick = { installFeedback = true })
                else -> DsSettingsRow(title = "查看官方插件目录", icon = DsRoundedIcons.External,
                    onClick = { uri.openUri("https://antigravity.google/docs/marketplace/") })
            }
        }
        if (busy) DsLoadingRow(label = "正在读取 AGY CLI…")
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        snapshot?.plugins?.let { plugins ->
            if (!busy && plugins.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Skills, title = "未安装插件", kind = DsEmptyStateKind.INLINE)
            plugins.forEach { plugin ->
                DsGroupedCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(plugin.name, style = MaterialTheme.typography.titleMedium)
                        val details = listOfNotNull(plugin.version, plugin.source).joinToString(" · ")
                        if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall)
                        DsStatusPill(label = when (plugin.enabled) { true -> "已启用"; false -> "已停用"; null -> "状态未知" },
                            tone = if (plugin.enabled == true) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL)
                        plugin.components.filterValues { it.isNotEmpty() }.forEach { (kind, names) ->
                            Text("$kind · ${names.size}", style = MaterialTheme.typography.labelLarge)
                            Text(names.joinToString("、"), style = MaterialTheme.typography.bodySmall)
                        }
                        DsActionGroup(actions = buildList {
                            add(DsAction("卸载", { pending = plugin.name to "uninstall" }, DsButtonKind.TEXT, enabled = !busy))
                            plugin.enabled?.let { enabled ->
                                add(DsAction(if (enabled) "停用" else "启用",
                                    { pending = plugin.name to if (enabled) "disable" else "enable" },
                                    enabled = !busy))
                            }
                        })
                    }
                }
            }
        }
        DsHintBanner(text = "本页管理 CLI 已安装插件。独立 Skills、Rules、Hooks 在扩展管理另一页编辑；实际加载和任务面板仍由 AGY CLI 确认。")
    }
    if (installFeedback) DsConfirmDialog(title = "启用 AGY 生命周期反馈？",
        message = "通过官方 CLI 安装仅含观察 Hooks 的本地插件。只记录本应用新启动进程的生命周期、步骤、工具名称及错误，不修改现有 Hooks，不注入提示或权限。可在此停用或卸载。",
        confirmLabel = "安装", dismissLabel = "取消", confirmEnabled = !busy,
        onDismiss = { installFeedback = false }, onConfirm = {
            val before = snapshot
            installFeedback = false
            if (before != null) perform { manager.installFeedback(before) }
        })
    if (install) DsConfirmDialog(title = if (marketplace == AgyPluginMarketplace.GOOGLE) "安装 Google 官方插件" else "安装合作伙伴插件",
        message = "从 ${marketplace.source} 安装。插件可能包含可执行 Hooks、MCP 服务及额外 Agent，请先核对来源和权限。",
        confirmLabel = "安装", dismissLabel = "取消",
        confirmEnabled = !busy && AgyNativePluginManager.validName(name.trim()),
        onDismiss = { install = false }, onConfirm = {
            val before = snapshot
            val target = name.trim()
            val source = marketplace
            install = false
            if (before != null) perform { manager.installOfficial(before, target, source) }
        }, content = { DsTextField(value = name, onValueChange = { name = it }, label = "官方插件名称", placeholder = "例如 official-plugin-name", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())) })
    pending?.let { (target, action) ->
        DsConfirmDialog(title = when (action) { "enable" -> "启用 $target？"; "disable" -> "停用 $target？"; else -> "卸载 $target？" },
            message = if (action == "enable") "启用插件可能增加工具和自定义 Agent 的额度消耗。" else "由 AGY CLI 修改原生插件配置。",
            confirmLabel = when (action) { "enable" -> "启用"; "disable" -> "停用"; else -> "卸载" },
            dismissLabel = "取消", destructive = action == "uninstall", confirmEnabled = !busy,
            onDismiss = { pending = null }, onConfirm = {
                val before = snapshot
                pending = null
                if (before != null) perform { manager.change(before, target, action) }
            })
    }
}
