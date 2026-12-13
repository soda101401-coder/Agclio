package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import ai.antigem.ui.designsystem.DsSegmentedContent

@Composable
internal fun DshMcpPageContent(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val liveServers by backend.mcpServers.collectAsState()
    val scope = rememberCoroutineScope()

    var configured by remember { mutableStateOf<Map<String, JsonObject>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var busyServer by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var probeResults by remember { mutableStateOf<Map<String, DshMcpProbeResult>>(emptyMap()) }
    var showAddDialog by remember { mutableStateOf(false) }
    var editServer by remember { mutableStateOf<Pair<String, JsonObject>?>(null) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }

    fun reload() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.configuredMcpServers()
                .onSuccess { configured = it }
                .onFailure { feedback = (it.message ?: "读取 MCP 配置失败") to false }
            loading = false
        }
    }

    LaunchedEffect(connected) {
        if (connected) reload()
    }

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@SettingsPageBody
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsButton(
                text = "添加 MCP",
                leadingIcon = DsRoundedIcons.Add,
                onClick = { showAddDialog = true },
                modifier = Modifier.weight(1f)
            )

        }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = "关闭",
                onAction = { feedback = null }
            )
        }

        if (loading && liveServers.isEmpty() && configured.isEmpty()) {
            DsLoadingRow("正在读取 DSH MCP 服务器…")
        }

        val liveByName = remember(liveServers) { liveServers.associateBy { it.name } }
        val allNames = remember(configured, liveServers) {
            (configured.keys + liveServers.map { it.name }).distinct()
        }
        val isRemoteBridge = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
        val hasMemoryMcp = "agclio-memory" in allNames
        if (!isRemoteBridge && !hasMemoryMcp) {
            val memoryBusy = busyServer == "agclio-memory"
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Agclio 共享记忆 MCP", style = AgclioDesign.typography.rowTitle)
                        Text(
                            "接入本地共享记忆库（~/.agclio/memory），与其他智能体互通偏好与项目约定。",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsButton(
                        text = if (memoryBusy) "接入中…" else "一键接入",
                        kind = DsButtonKind.PRIMARY,
                        enabled = !memoryBusy && !loading,
                        onClick = {
                            scope.launch {
                                busyServer = "agclio-memory"
                                backend.ensureMemoryMcpAttached(force = true)
                                    .onSuccess {
                                        feedback = "已接入并启用 Agclio 共享记忆 MCP" to true
                                        reload()
                                    }
                                    .onFailure { feedback = (it.message ?: "接入记忆 MCP 失败") to false }
                                busyServer = null
                            }
                        }
                    )
                }
            }
        }

        if (!loading && allNames.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Mcp,
                title = "暂无 MCP 服务器",
                subtitle = "支持热添加 stdio 或 streamable-http 服务器，也可在「设置 › 扩展 › 共享 MCP」一键同步到 DSH。",
                actionLabel = "添加 MCP",
                onAction = { showAddDialog = true }
            )
        } else {
            allNames.forEach { name ->
                val cfg = configured[name]
                val live = liveByName[name]
                val isConfigured = cfg != null
                val enabled = (cfg?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: !(live?.isDisabled ?: false)
                val transport = (cfg?.get("transport") as? JsonPrimitive)?.contentOrNull
                    ?: if (cfg?.get("url") != null) "streamable-http" else if (cfg?.get("command") != null) "stdio" else "plugin"
                val endpoint = (cfg?.get("url") as? JsonPrimitive)?.contentOrNull
                    ?: (cfg?.get("command") as? JsonPrimitive)?.contentOrNull?.let { cmd ->
                        val args = (cfg["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                        (listOf(cmd) + args).joinToString(" ")
                    }
                    ?: "由插件注册"
                val probe = probeResults[name]
                val isBusy = busyServer == name

                val stateLabel = when {
                    live?.isConnected == true -> live.toolCount?.let { "已连接 · $it 工具" } ?: "已连接"
                    live?.isConnecting == true -> "连接中"
                    live?.isFailed == true -> "异常"
                    !enabled || live?.isDisabled == true -> "已停用"
                    else -> transport
                }
                ai.antigem.ui.designsystem.DsObjectCard(
                    title = name,
                    meta = "$endpoint · $stateLabel",
                    menuLabel = "服务器操作",
                    checked = if (isConfigured) enabled else null,
                    onCheckedChange = if (isConfigured) {
                        { next ->
                            scope.launch {
                                busyServer = name
                                backend.setMcpServerEnabled(name, next)
                                    .onSuccess {
                                        feedback = (if (next) "已启用 $name" else "已停用 $name") to true
                                        reload()
                                    }
                                    .onFailure { feedback = (it.message ?: "切换失败") to false }
                                busyServer = null
                            }
                        }
                    } else null,
                    menu = {
                        ai.antigem.ui.designsystem.DsActionItem(
                            text = { Text(if (isBusy) "处理中…" else "测试连接") },
                            leadingIcon = { Icon(DsRoundedIcons.Play, null) },
                            enabled = !isBusy,
                            onClick = {
                                scope.launch {
                                    busyServer = name
                                    backend.probeMcpServer(name)
                                        .onSuccess { res -> probeResults = probeResults + (name to res) }
                                        .onFailure { feedback = (it.message ?: "探测失败") to false }
                                    busyServer = null
                                }
                            },
                        )
                        if (enabled) {
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text("重启") },
                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                enabled = !isBusy,
                                onClick = {
                                    scope.launch {
                                        busyServer = name
                                        backend.restartMcpServer(name)
                                            .onSuccess { feedback = "已重启 $name" to true }
                                            .onFailure { feedback = (it.message ?: "重启失败") to false }
                                        busyServer = null
                                    }
                                },
                            )
                        }
                        if (isConfigured) {
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text("编辑") },
                                leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                enabled = !isBusy,
                                onClick = { cfg?.let { editServer = name to it } },
                            )
                            ai.antigem.ui.designsystem.DsActionItem(
                                text = { Text("删除") },
                                leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                destructive = true,
                                enabled = !isBusy,
                                onClick = { confirmDelete = name },
                            )
                        }
                    },
                    footer = {
                        live?.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                            Text(
                                text = err,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = AppColors.danger,
                            )
                        }
                        probe?.let { p ->
                            val text = if (p.ok) {
                                val title = listOfNotNull(p.serverName, p.serverVersion).joinToString(" ")
                                val toolsText = if (p.toolNames.isNotEmpty()) "发现 ${p.toolNames.size} 个工具" else "连接成功"
                                if (title.isNotBlank()) "探测成功：$title · $toolsText" else "探测成功：$toolsText"
                            } else {
                                "探测失败：${p.errorMessage ?: p.stage ?: "未知错误"}"
                            }
                            Text(
                                text = text,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = if (p.ok) AppColors.success else AppColors.danger,
                            )
                        }
                    },
                )
            }
        }
    }

    if (showAddDialog) {
        DshAddMcpDialog(
            onDismiss = { showAddDialog = false },
            onSave = { name, config ->
                showAddDialog = false
                scope.launch {
                    busyServer = name
                    backend.upsertMcpServer(name, config)
                        .onSuccess {
                            feedback = "已保存并热加载 MCP：$name" to true
                            reload()
                        }
                        .onFailure { feedback = (it.message ?: "保存 MCP 失败") to false }
                    busyServer = null
                }
            }
        )
    }

    editServer?.let { (originalName, config) ->
        DshAddMcpDialog(
            onDismiss = { editServer = null },
            initialName = originalName,
            initialConfig = config,
            onSave = { name, newConfig ->
                editServer = null
                scope.launch {
                    busyServer = originalName
                    backend.upsertMcpServer(name, newConfig)
                        .onSuccess {
                            var removeError: String? = null
                            if (name != originalName) {
                                backend.removeMcpServer(originalName)
                                    .onFailure { removeError = it.message ?: "重命名后移除旧配置失败" }
                            }
                            probeResults = probeResults - originalName - name
                            feedback = if (removeError != null) {
                                removeError!! to false
                            } else {
                                "已更新并热加载 MCP：$name" to true
                            }
                            reload()
                        }
                        .onFailure { feedback = (it.message ?: "更新 MCP 失败") to false }
                    busyServer = null
                }
            }
        )
    }

    confirmDelete?.let { target ->
        DsConfirmDialog(
            title = "删除 MCP 服务器",
            message = "确定要从 DSH 移除「$target」吗？这会立即卸载该服务器提供的工具。",
            confirmLabel = "删除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                confirmDelete = null
                scope.launch {
                    busyServer = target
                    backend.removeMcpServer(target)
                        .onSuccess {
                            feedback = "已删除 $target" to true
                            reload()
                        }
                        .onFailure { feedback = (it.message ?: "删除失败") to false }
                    busyServer = null
                }
            },
            onDismiss = { confirmDelete = null }
        )
    }
}

@Composable
private fun DshAddMcpDialog(
    onDismiss: () -> Unit,
    onSave: (String, JsonObject) -> Unit,
    initialName: String? = null,
    initialConfig: JsonObject? = null
) {
    val initialStdio = initialConfig?.let { cfg ->
        cfg["transport"]?.toString()?.contains("stdio") == true || cfg["command"] != null
    } ?: false
    val initialEnabled = initialConfig?.get("enabled")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: true
    var transportTab by remember { mutableIntStateOf(if (initialStdio) 1 else 0) } // 0: streamable-http, 1: stdio
    var name by remember { mutableStateOf(initialName.orEmpty()) }
    var url by remember { mutableStateOf(initialConfig?.get("url")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()) }
    var headersText by remember {
        mutableStateOf(initialConfig?.get("headers")?.let { jsonObjectLines(it, ':') }.orEmpty())
    }
    var command by remember { mutableStateOf(initialConfig?.get("command")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()) }
    var argsText by remember {
        mutableStateOf(
            (initialConfig?.get("args") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.joinToString("\n")
                .orEmpty()
        )
    }
    var envText by remember {
        mutableStateOf(initialConfig?.get("env")?.let { jsonObjectLines(it, '=') }.orEmpty())
    }
    var validationError by remember { mutableStateOf<String?>(null) }
    val editing = initialConfig != null

    DsConfirmDialog(
        title = if (editing) "编辑 DSH MCP 服务器" else "添加 DSH MCP 服务器",
        confirmLabel = if (editing) "保存" else "保存并启用",
        dismissLabel = "取消",
        onConfirm = {
            val trimmedName = name.trim()
            if (!trimmedName.matches(Regex("^[A-Za-z0-9_-]{1,32}$"))) {
                validationError = "名称仅支持 1-32 位字母、数字、下划线或连字符"
                return@DsConfirmDialog
            }
            if (transportTab == 0) {
                val trimmedUrl = url.trim()
                if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
                    validationError = "请输入有效的 http:// 或 https:// 地址"
                    return@DsConfirmDialog
                }
                val headers = parseKeyValueLines(headersText, ':')
                val cfg = buildJsonObject {
                    put("transport", JsonPrimitive("streamable-http"))
                    put("url", JsonPrimitive(trimmedUrl))
                    put("enabled", JsonPrimitive(initialEnabled))
                    if (headers.isNotEmpty()) {
                        put("headers", buildJsonObject { headers.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
                    }
                }
                onSave(trimmedName, cfg)
            } else {
                val trimmedCmd = command.trim()
                if (trimmedCmd.isBlank()) {
                    validationError = "请输入启动命令"
                    return@DsConfirmDialog
                }
                val args = argsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                val env = parseKeyValueLines(envText, '=')
                val cfg = buildJsonObject {
                    put("transport", JsonPrimitive("stdio"))
                    put("command", JsonPrimitive(trimmedCmd))
                    put("enabled", JsonPrimitive(initialEnabled))
                    if (args.isNotEmpty()) {
                        put("args", buildJsonArray { args.forEach { add(JsonPrimitive(it)) } })
                    }
                    if (env.isNotEmpty()) {
                        put("env", buildJsonObject { env.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
                    }
                }
                onSave(trimmedName, cfg)
            }
        },
        onDismiss = onDismiss
    ) {
                DsSlidingSelector(
                    options = listOf(
                        DsSegmentOption(0, "远程 HTTP"),
                        DsSegmentOption(1, "本地命令")
                    ),
                    selected = transportTab,
                    onSelect = { transportTab = it },
                    equalWidth = true,
                    style = DsSlidingSelectorStyle.HighContrast
                )
                DsTextField(
                    value = name,
                    onValueChange = { name = it; validationError = null },
                    label = "名称（字母/数字/-/_）",
                    placeholder = "例如 github 或 vercel"
                )
                DsSegmentedContent(
                    selected = transportTab,
                    indexOf = { it },
                    modifier = Modifier.fillMaxWidth(),
                    label = "dsh_mcp_transport"
                ) { tab ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (tab == 0) {
                            DsTextField(
                                value = url,
                                onValueChange = { url = it; validationError = null },
                                label = "服务器 URL",
                                placeholder = "https://example.com/mcp"
                            )
                            DsTextField(
                                value = headersText,
                                onValueChange = { headersText = it },
                                label = "请求头（可选，每行 Key: Value）",
                                placeholder = "Authorization: Bearer \${credential:TOKEN}",
                                singleLine = false
                            )
                        } else {
                            DsTextField(
                                value = command,
                                onValueChange = { command = it; validationError = null },
                                label = "启动命令",
                                placeholder = "npx 或 node"
                            )
                            DsTextField(
                                value = argsText,
                                onValueChange = { argsText = it },
                                label = "参数（每行一个）",
                                placeholder = "-y\n@modelcontextprotocol/server-github",
                                singleLine = false
                            )
                            DsTextField(
                                value = envText,
                                onValueChange = { envText = it },
                                label = "环境变量（可选，每行 KEY=VALUE）",
                                placeholder = "GITHUB_TOKEN=\${credential:GITHUB_TOKEN}",
                                singleLine = false
                            )
                        }
                    }
                }
                validationError?.let {
                    Text(it, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
                }
    }
}

private fun jsonObjectLines(element: JsonElement, delimiter: Char): String {
    val entries = (element as? JsonObject)?.entries ?: return ""
    return entries.mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.contentOrNull?.let { "$key$delimiter$it" }
    }.joinToString("\n")
}

private fun parseKeyValueLines(text: String, delimiter: Char): Map<String, String> =
    text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.contains(delimiter) }
        .associate { line ->
            val idx = line.indexOf(delimiter)
            line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }
        .filterKeys { it.isNotEmpty() }
