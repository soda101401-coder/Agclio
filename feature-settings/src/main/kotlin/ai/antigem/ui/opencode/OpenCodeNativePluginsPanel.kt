package ai.antigem.ui.opencode

import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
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
    val context = androidx.compose.ui.platform.LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    key(backend, runtime.id, remote, endpoint) {
        OpenCodeNativePluginsContent(backend)
    }
}

@Composable
private fun OpenCodeNativePluginsContent(backend: OpenCodeChatBackend) {
    val project by IdeDaemonManager.activeProject.collectAsState()
    val revision by backend.nativePluginRevision.collectAsState()
    val scope = rememberCoroutineScope()
    var inventory by remember(backend, project?.path) { mutableStateOf<OpenCodeChatBackend.NativePluginInventory?>(null) }
    val pageOperation = rememberSettingsOperation(backend, project?.path)
    val busy by pageOperation.busy
    var failure by remember(backend, project?.path) { mutableStateOf<String?>(null) }
    var confirm by remember(backend, project?.path) { mutableStateOf<OpenCodeBridgeClient.NativePlugin?>(null) }

    suspend fun reload(checkUpdates: Boolean = false) {
        failure = null
        try {
            val previous = if (checkUpdates) inventory ?: error("请先读取插件目录。") else null
            inventory = backend.readNativePlugins(previous, checkUpdates).getOrThrow()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            inventory = null
            failure = e.message ?: "无法读取原生插件。"
        }
    }

    LaunchedEffect(backend, project?.path, revision) {
        pageOperation.run { reload() }
    }
    SettingsContentCard {
        DsSectionHeader("OpenCode 原生插件", subtitle = inventory?.directory ?: "当前选中的工作区")
        DsActionGroup(actions = buildList {
            add(DsAction("刷新", { scope.launch { pageOperation.run { reload() } } }, DsButtonKind.TEXT, enabled = !busy,
                leadingIcon = DsRoundedIcons.Refresh))
            if (inventory?.canCheck == true) add(DsAction("检查更新", { scope.launch { pageOperation.run { reload(checkUpdates = true) } } },
                DsButtonKind.SECONDARY, enabled = !busy))
        })
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (busy) DsLoadingRow(label = "正在与 OpenCode 同步插件…")
        val items = inventory?.entries
        if (!busy && items?.isEmpty() == true) DsEmptyState(icon = DsRoundedIcons.Extensions,
            title = "当前没有原生插件", kind = DsEmptyStateKind.INLINE)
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
                    Text(listOfNotNull(source, plugin.version).joinToString(" · "), style = AntiGemDesign.typography.rowSubtitle)
                    DsStatusPill(label = status, tone = when {
                        plugin.state == "failed" -> DsStatusTone.DANGER
                        plugin.outdated -> DsStatusTone.WARNING
                        plugin.state == "active" && !plugin.updating -> DsStatusTone.SUCCESS
                        else -> DsStatusTone.NEUTRAL
                    })
                    if (plugin.features.isNotEmpty()) Text(plugin.features.joinToString(" · "),
                        style = AntiGemDesign.typography.rowSubtitle)
                    plugin.failure?.let {
                        DsHintBanner(text = it, tone = DsStatusTone.DANGER)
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
                if (before != null) {
                    scope.launch {
                        pageOperation.run {
                            try {
                                backend.updateNativePlugin(before, plugin).getOrThrow()
                                AppToastHelper.showToast("OpenCode 已完成包更新，正在重新读取插件状态。", ChatToastType.INFO)
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                AppToastHelper.showToast("更新未确认：${e.message}。请核对插件状态，不会自动重试。", ChatToastType.ERROR)
                            }
                            reload()
                        }
                    }
                }
            })
    }
}
