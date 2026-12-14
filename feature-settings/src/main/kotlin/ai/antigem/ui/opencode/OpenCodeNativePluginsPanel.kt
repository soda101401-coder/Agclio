package ai.antigem.ui.opencode

import androidx.compose.material3.MaterialTheme
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.PluginMonogramBadge
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ai.antigem.ui.settings.SettingsSection

internal enum class OpenCodePluginLoadStatus { LOADED, FAILED, UNCONFIRMED }

internal fun openCodePluginLoadStatus(state: String): OpenCodePluginLoadStatus = when (state) {
    "active" -> OpenCodePluginLoadStatus.LOADED
    "failed" -> OpenCodePluginLoadStatus.FAILED
    else -> OpenCodePluginLoadStatus.UNCONFIRMED
}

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
        OpenCodeNativePluginsContent(backend, canInstall = !remote)
    }
}

@Composable
private fun OpenCodeNativePluginsContent(backend: OpenCodeChatBackend, canInstall: Boolean) {
    val project by IdeDaemonManager.activeProject.collectAsState()
    val revision by backend.nativePluginRevision.collectAsState()
    val scope = rememberCoroutineScope()
    var inventory by remember(backend, project?.path) { mutableStateOf<OpenCodeChatBackend.NativePluginInventory?>(null) }
    val pageOperation = rememberSettingsOperation(backend, project?.path)
    val busy by pageOperation.busy
    var failure by remember(backend, project?.path) { mutableStateOf<String?>(null) }
    var confirm by remember(backend, project?.path) { mutableStateOf<OpenCodeBridgeClient.NativePlugin?>(null) }
    var showAddPlugin by remember(backend, project?.path) { mutableStateOf(false) }
    var pluginSpec by remember(backend, project?.path) { mutableStateOf("") }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current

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
    SettingsSection(
        title = "OpenCode 原生插件",
        footer = "此处只显示当前工作区返回的已启用插件及其加载状态，未列出不等于已卸载。停用或移除请在插件所属的 OpenCode 配置中处理。桌面 GUI 插件不会在 Android 执行。"
    ) {
        val actionRows = buildList {
            if (canInstall) add(Triple("添加 npm 插件", DsRoundedIcons.Add, { pluginSpec = ""; showAddPlugin = true }))
            if (inventory?.canCheck == true) add(Triple("检查更新", DsRoundedIcons.Download, { scope.launch { pageOperation.run { reload(checkUpdates = true) } }; Unit }))
            add(Triple("浏览 OpenCode 社区插件目录", DsRoundedIcons.External, { uriHandler.openUri("https://github.com/awesome-opencode/awesome-opencode") }))
        }
        DsSettingsGroup(actionRows.size) { idx ->
            val (label, icon, click) = actionRows[idx]
            DsSettingsRow(
                title = label,
                subtitle = if (icon == DsRoundedIcons.External) "awesome-opencode（npm 包与生态插件索引）" else null,
                icon = icon,
                showChevron = true,
                enabled = icon == DsRoundedIcons.External || (!busy && (icon != DsRoundedIcons.Add || inventory != null)),
                onClick = click,
            )
        }
        SettingsContentCard {
            inventory?.directory?.takeIf { it.isNotBlank() }?.let { dir ->
                Text(dir, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (busy) DsLoadingRow(label = "正在读取 OpenCode 插件状态…")
        val items = inventory?.entries
        if (!busy && items?.isEmpty() == true) DsEmptyState(icon = DsRoundedIcons.Extensions,
            title = "此工作区未返回已启用的 OpenCode 插件", kind = DsEmptyStateKind.INLINE)
        items.orEmpty().forEachIndexed { index, plugin ->
            if (index > 0) DsHairlineDivider()
            val pluginTitle = plugin.id ?: plugin.target ?: plugin.path ?: plugin.sourceType
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PluginMonogramBadge(name = pluginTitle, seed = pluginTitle)
                Column(Modifier.weight(1f)) {
                    Text(pluginTitle,
                        style = AgclioDesign.typography.rowTitle)
                    val source = when (plugin.sourceType) {
                        "package" -> "包插件"
                        "builtin" -> "内置"
                        "local" -> "本地"
                        "sdk" -> "SDK"
                        else -> plugin.sourceType
                    }
                    val updates = when {
                        plugin.updating -> "正在更新包"
                        plugin.outdated -> "有可用更新"
                        else -> null
                    }
                    Text(listOfNotNull(source, plugin.version, updates).joinToString(" · "), style = AgclioDesign.typography.rowSubtitle)
                    val (label, tone) = when (openCodePluginLoadStatus(plugin.state)) {
                        OpenCodePluginLoadStatus.LOADED -> "服务端已加载" to DsStatusTone.SUCCESS
                        OpenCodePluginLoadStatus.FAILED -> "加载失败" to DsStatusTone.DANGER
                        OpenCodePluginLoadStatus.UNCONFIRMED -> "未确认加载" to DsStatusTone.NEUTRAL
                    }
                    DsStatusPill(label = label, tone = tone)
                    if (plugin.features.isNotEmpty()) Text(plugin.features.joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle)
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
        }
    }
    if (canInstall && showAddPlugin) {
        val trimmed = pluginSpec.trim()
        val validSpec = trimmed.length in 1..214 &&
            trimmed.matches(Regex("^(@[a-z0-9-~][a-z0-9-._~]*/)?[a-z0-9-~][a-z0-9-._~]*(@[A-Za-z0-9._^~-]+)?$"))
        DsConfirmDialog(
            title = "添加 OpenCode npm 插件",
            message = "将调用本机 OpenCode 的 plugin add。配置位置由 CLI 决定，可能写入全局配置并影响其他工作区。第三方插件可执行代码，请先确认来源可信。",
            confirmLabel = "安装",
            dismissLabel = "取消",
            confirmEnabled = !busy && validSpec,
            onDismiss = { showAddPlugin = false },
            onConfirm = {
                val before = inventory
                val spec = trimmed
                showAddPlugin = false
                if (before != null) {
                    scope.launch {
                        pageOperation.run {
                            backend.installNativePlugin(before, spec)
                                .onSuccess {
                                    AppToastHelper.showToast("OpenCode 已完成添加操作，正在读取当前工作区的加载状态。", ChatToastType.INFO)
                                }
                                .onFailure { e ->
                                    AppToastHelper.showToast(e.message ?: "安装插件失败。", ChatToastType.ERROR)
                                }
                            reload()
                        }
                    }
                }
            },
            content = {
                DsTextField(
                    value = pluginSpec,
                    onValueChange = { pluginSpec = it },
                    label = "npm 插件包名",
                    placeholder = "例如 @tavily/opencode-plugin 或 opencode-mem",
                    singleLine = true,
                    colors = dsTextFieldColors(dsGroupedCardColor())
                )
            }
        )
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
