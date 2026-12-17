package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.settings.McpDraft
import ai.antigem.ui.settings.splitMcpCommand
import ai.antigem.ui.settings.AgentMcpServerEditor

import ai.antigem.ui.settings.AgentMcpHeader
import ai.antigem.ui.settings.AgentMcpPresets
import ai.antigem.ui.settings.AgentMcpPresetUi
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSettingsRow

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeAuth
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.layout.Box

private class OpenCodeMcpPreset(val name: String, val subtitle: String, val icon: ImageVector, val draft: McpDraft?)

private fun lines(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key}: ${it.value}" }

/** "Key: value" / "KEY=value" lines → map (blank lines skipped). */
private fun parsePairs(text: String, sep: Char): Map<String, String> =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() && it.contains(sep) }
        .associate { it.substringBefore(sep).trim() to it.substringAfter(sep).trim() }

/**
 * Settings → OpenCode → MCP servers: the app's presets (its own MCP servers: browser, terminal, Android, notes,
 * the servers OpenCode knows with their state, and adding a remote or local server. Servers added here are
 * kept in the bridge's OpenCode config, so they survive restarts; the ones from the user's own OpenCode config are shown
 * but changed there.
 */
@Composable
fun OpenCodeMcpPage(backend: OpenCodeChatBackend, conversation: ai.antigem.domain.model.Conversation? = null,
    globalDirectory: String? = null) {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val direct = conversation?.takeIf { it.agent == ai.antigem.domain.model.AgentKind.OPENCODE && !it.paseo && it.acpProvider == null }
    key(backend, direct?.id, direct?.workspaceUri, direct?.workingDirectory, globalDirectory, runtime.id, remote, endpoint) {
        OpenCodeMcpPageContent(backend, direct, globalDirectory, runtime.id, endpoint, remote)
    }
}

@Composable
private fun OpenCodeMcpPageContent(backend: OpenCodeChatBackend, conversation: ai.antigem.domain.model.Conversation?,
    globalDirectory: String?, selectedRuntimeId: String, endpoint: String, remote: Boolean) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var servers by remember { mutableStateOf<List<OpenCodeBridgeClient.McpServer>>(emptyList()) }
    var resourceCatalog by remember { mutableStateOf<OpenCodeBridgeClient.OpenCodeMcpResourceCatalog?>(null) }
    var resourceLoading by remember { mutableStateOf(false) }
    var resourceError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<McpDraft?>(null) }
    var pendingRemoveMcp by remember { mutableStateOf<String?>(null) }
    val revision by backend.mcpRevision.collectAsState()
    var location by remember { mutableStateOf<OpenCodeBridgeClient.McpLocation?>(null) }
    val directory = location?.directory
    var busyName by remember { mutableStateOf<String?>(null) }
    var signingIn by remember(directory) {
        mutableStateOf<Pair<OpenCodeAuth.Integration, OpenCodeBridgeClient.McpLocation>?>(null)
    }

    suspend fun reload() {
        loading = true
        resourceLoading = true
        try {
            val current = backend.mcpSettingsLocation(conversation, globalDirectory)
            val result = backend.client.mcpList(current).getOrThrow()
            location = current
            servers = result
            error = null
            if (current.isNative && !current.isNativeConnected) {
                resourceCatalog = null
                resourceError = "OpenCode 原生服务尚未连接，暂时无法读取资源目录。"
            } else {
                backend.client.mcpResourceCatalog(current)
                    .onSuccess {
                        resourceCatalog = it
                        resourceError = null
                    }
                    .onFailure {
                        resourceCatalog = null
                        resourceError = it.message ?: "无法读取 OpenCode MCP 资源目录。"
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            location = null
            servers = emptyList()
            resourceCatalog = null
            resourceError = failure.message
            error = failure.message
        } finally {
            loading = false
            resourceLoading = false
        }
    }
    LaunchedEffect(revision, busyName) {
        delay(200)
        if (busyName == null) reload()
    }

    suspend fun control(srv: OpenCodeBridgeClient.McpServer, current: OpenCodeBridgeClient.McpLocation) {
        busyName = srv.name
        try {
            val integrationId = srv.integrationId
            if (srv.status == "needs_auth" && integrationId != null) {
                signingIn = backend.client.mcpIntegration(integrationId, current).getOrThrow() to current
            } else {
                val enable = srv.status != "connected"
                backend.client.setMcpConnected(srv.name, enable, current).getOrThrow()
                val after = backend.client.mcpList(current).getOrThrow()
                servers = after
                error = null
                val actual = after.firstOrNull { it.name == srv.name }
                val actualIntegrationId = actual?.integrationId
                if (enable && actual?.status == "needs_auth" && actualIntegrationId != null) {
                    signingIn = backend.client.mcpIntegration(actualIntegrationId, current).getOrThrow() to current
                } else if (actual?.status == "failed") {
                    error = actual.error ?: "MCP 连接失败"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppToastHelper.showToast(failure.message ?: "MCP 操作失败", ChatToastType.ERROR)
        } finally {
            busyName = null
        }
    }

    val deviceId = remember(context) {
        runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
    }
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    fun local(name: String, path: String) = McpDraft(name = name, url = "http://127.0.0.1:${bridge.DEFAULT_PORT}$path", headers = lines(deviceHeaders))
    val androidPreset = bridge.instance.androidAutomationPreset()
    val presets = listOf(
        OpenCodeMcpPreset("终端", "在终端里执行命令", DsRoundedIcons.Terminal, local("terminal_mcp", "/terminal")),
        OpenCodeMcpPreset("Android", stringResource(if (androidPreset == null) R.string.phone_preset_unavailable
            else R.string.phone_preset_summary), DsRoundedIcons.Device,
            androidPreset?.let { McpDraft(name = it.name, url = it.url, headers = lines(it.headers)) }),
        OpenCodeMcpPreset("主题", "创建并切换应用主题", DsRoundedIcons.Theme, local(bridge.THEME_MCP_NAME, "/theme")),
        OpenCodeMcpPreset("Stitch", "Google Stitch UI 设计 · API 密钥", DsRoundedIcons.Palette,
            McpDraft(name = "stitch", url = "https://stitch.googleapis.com/mcp", headers = "X-Goog-Api-Key: "))
    )

    val targetLabel = if (remote) endpoint else location?.runtimeId ?: conversation?.id?.let(backend::nativeRuntimeId) ?: selectedRuntimeId
    AgentMcpHeader(
        count = servers.size,
        subtitle = listOf(targetLabel, directory ?: stringResource(R.string.open_code_registered_skills_default_workspace)).joinToString(" · "),
    ) {
        if (location != null && !loading) draft = McpDraft()
        else AppToastHelper.showToast("请先读取目标环境的 MCP 配置。", ChatToastType.INFO)
    }
    DsGroupedCard {
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER, modifier = Modifier.padding(SettingsDesign.PageGutter)) }
        when {
            servers.isEmpty() && loading -> DsLoadingRow(label = "正在加载 MCP 服务器…", modifier = Modifier.padding(SettingsDesign.PageGutter))
            servers.isEmpty() && error == null -> DsEmptyState(icon = DsRoundedIcons.Mcp, title = "暂无 MCP 服务器")
        }
        servers.forEachIndexed { i, srv ->
            if (i > 0) DsHairlineDivider()
            val (label, color) = when (srv.status) {
                "connected" -> stringResource(R.string.open_code_providers_page_connected) to AppColors.success
                "failed" -> "失败" to MaterialTheme.colorScheme.error
                "disabled" -> "已断开" to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                "needs_auth", "needs_client_registration" -> "需要登录" to ai.antigem.theme.AppColors.warning
                "pending" -> "连接中…" to ai.antigem.theme.AppColors.warning
                null -> "实时状态未知" to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                else -> srv.status to MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            }
            DsSettingsRow(
                title = srv.name, leading = { Icon(DsRoundedIcons.Mcp, contentDescription = null, tint = color) }, subtitle = label + if (!srv.saved) " · 来自你的 OpenCode 配置" else if (srv.config.bool("disabled") == true) " · 配置已停用" else " · 配置已启用",
                trailing = { Row(verticalAlignment = Alignment.CenterVertically) {
                    val current = location
                    if (current != null && current.directory == directory && srv.status in setOf("connected", "disabled", "failed", "needs_auth") &&
                        (srv.status != "needs_auth" || srv.integrationId != null)) {
                        DsButton(
                            text = when (srv.status) { "connected" -> stringResource(R.string.agy_cloud_ui_disconnect); "needs_auth" -> stringResource(R.string.agclio_opencode_auth_sign_in); else -> stringResource(R.string.agy_cloud_ui_connect) },
                            kind = DsButtonKind.TEXT,
                            enabled = busyName == null && !loading,
                            loading = busyName == srv.name,
                            onClick = { scope.launch { control(srv, current) } }
                        )
                    }
                    if (srv.saved) {
                        var srvMenuOpen by remember(srv.name) { mutableStateOf(false) }
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.open_code_saved_rules_more),
                                onClick = { srvMenuOpen = true }
                            )
                            DsAnchoredPopup(
                                expanded = srvMenuOpen,
                                onDismissRequest = { srvMenuOpen = false },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.chat_screen_edit)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                    onClick = {
                                        srvMenuOpen = false
                                        val c = srv.config
                                        draft = if (c?.str("type") == "local") McpDraft(
                                            name = srv.name, remote = false,
                                            command = c.a("command").orEmpty().joinToString(" ") { e -> (e as? JsonPrimitive)?.content.orEmpty().let { if (it.contains(' ')) "\"$it\"" else it } },
                                            env = c.o("environment")?.entries?.joinToString("\n") { "${it.key}=${(it.value as? JsonPrimitive)?.content.orEmpty()}" }.orEmpty(),
                                            isNew = false, disabled = c.bool("disabled") == true
                                        ) else McpDraft(
                                            name = srv.name, url = c.str("url").orEmpty(),
                                            headers = c.o("headers")?.entries?.joinToString("\n") { "${it.key}: ${(it.value as? JsonPrimitive)?.content.orEmpty()}" }.orEmpty(),
                                            isNew = false, disabled = c.bool("disabled") == true
                                        )
                                    }
                                )
                                DsActionItem(
                                    text = { Text(stringResource(R.string.browser_screen_remove)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                    destructive = true,
                                    onClick = {
                                        srvMenuOpen = false
                                        pendingRemoveMcp = srv.name
                                    }
                                )
                            }
                        }
                    }
                } }
            )
            srv.error?.takeIf { it.isNotBlank() }?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
        }
    }

    fun copyResourceUri(uri: String) {
        context.getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText("MCP resource URI", uri))
        AppToastHelper.showToast("资源 URI 已复制", ChatToastType.SUCCESS)
    }

    DsGroupedCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 10.dp)) {
            Text("原生资源目录", style = MaterialTheme.typography.titleSmall)
            Text(
                resourceCatalog?.let { "${it.resources.size} 个资源 · ${it.templates.size} 个资源模板" }
                    ?: "读取 OpenCode 当前工作区可见的 MCP 资源",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        when {
            resourceLoading -> DsLoadingRow(label = "正在读取资源目录…", modifier = Modifier.padding(SettingsDesign.PageGutter))
            resourceError != null -> DsHintBanner(
                text = resourceError.orEmpty(),
                tone = DsStatusTone.WARNING,
                modifier = Modifier.padding(SettingsDesign.PageGutter)
            )
            resourceCatalog == null || (resourceCatalog!!.resources.isEmpty() && resourceCatalog!!.templates.isEmpty()) ->
                DsEmptyState(icon = DsRoundedIcons.Mcp, title = "当前没有可见的 MCP 资源")
            else -> Column(
                Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState())
            ) {
                resourceCatalog!!.resources.forEachIndexed { index, resource ->
                    if (index > 0) DsHairlineDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(resource.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    listOfNotNull(resource.server, resource.mimeType).filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DsButton(text = "复制 URI", kind = DsButtonKind.TEXT, onClick = { copyResourceUri(resource.uri) })
                        }
                        Text(resource.uri, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        resource.description?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                resourceCatalog!!.templates.forEachIndexed { index, template ->
                    if (index > 0 || resourceCatalog!!.resources.isNotEmpty()) DsHairlineDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(template.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    listOfNotNull(template.server, template.mimeType, "模板").filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DsButton(text = "复制模板", kind = DsButtonKind.TEXT, onClick = { copyResourceUri(template.uriTemplate) })
                        }
                        Text(template.uriTemplate, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        template.description?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        DsHairlineDivider()
        Column(Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter, vertical = 10.dp)) {
            Text("工具目录", style = MaterialTheme.typography.titleSmall)
            Text(
                "OpenCode 当前公开 HTTP API 未提供 MCP tools/list 的独立目录接口。工具发现、参数 Schema、授权和执行由 OpenCode 原生 MCP Client 与 Code Mode 管理；Agclio 不重复连接 MCP 服务器，也不根据聊天记录猜测完整工具清单。实际执行仍由 OpenCode 负责；Agclio 展示其返回的原生工具执行记录，Code Mode 内部工具调用不保证拆成单独行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    signingIn?.let { (integration, current) ->
        ProviderSignInSheet(backend, integration, location = current, onDismiss = { signingIn = null }) {
            signingIn = null
            scope.launch { reload() }
        }
    }

    AgentMcpPresets(presets.map { p ->
        val draftValue = p.draft
        val name = draftValue?.name.orEmpty()
        val added = name.isNotBlank() && servers.any { it.name == name }
        AgentMcpPresetUi(p.name, p.subtitle, p.icon, added, draftValue != null && !added && location != null && !loading) {
            if (draftValue != null && location != null && !loading) draft = draftValue
        }
    })

    pendingRemoveMcp?.let { name ->
        DsConfirmDialog(
            title = "移除 MCP 服务「$name」？",
            message = "移除后 OpenCode 将不再连接该 MCP 服务。",
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveMcp = null },
            onConfirm = {
                pendingRemoveMcp = null
                scope.launch {
                    val targetLoc = location ?: return@launch
                    backend.client.removeMcp(name, location = targetLoc)
                        .onSuccess { AppToastHelper.showToast("$name 已移除", ChatToastType.SUCCESS) }
                        .onFailure { AppToastHelper.showToast("无法移除：${it.message}", ChatToastType.ERROR) }
                    reload()
                }
            }
        )
    }
    draft?.let { d ->
        val target = location
        if (target != null) AgentMcpServerEditor(d.copy(disabled = d.disabled ?: false), serverHint = stringResource(R.string.open_code_mcp_page_it_runs_on_the_server_in_opencode), onDismiss = { draft = null }) { saved, done ->
            scope.launch {
                val r = if (saved.remote) backend.client.addRemoteMcp(saved.name.trim(), saved.url.trim(), parsePairs(saved.headers, ':'), target, disabled = saved.disabled)
                else backend.client.addLocalMcp(saved.name.trim(), splitMcpCommand(saved.command), parsePairs(saved.env, '='), target, disabled = saved.disabled)
                r.onSuccess {
                    AppToastHelper.showToast("${saved.name.trim()} 已保存", ChatToastType.SUCCESS)
                    draft = null
                    reload()
                }.onFailure { AppToastHelper.showToast("无法保存：${it.message}", ChatToastType.ERROR) }
                done()
            }
        }
    }
}
