package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshConnectorButton
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginRegistries
import android.content.Context
import android.content.Intent
import android.net.Uri
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.AgentSkillsPanel
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

@Composable
internal fun DshMcpPage(backend: DshChatBackend) {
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

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@Column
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

                SettingsContentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    name,
                                    style = AgclioDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val (pillLabel, pillTone) = when {
                                    live?.isConnected == true -> (live.toolCount?.let { "已连接 · $it 工具" } ?: "已连接") to DsStatusTone.SUCCESS
                                    live?.isConnecting == true -> "连接中" to DsStatusTone.WARNING
                                    live?.isFailed == true -> "异常" to DsStatusTone.DANGER
                                    !enabled || live?.isDisabled == true -> "已停用" to DsStatusTone.NEUTRAL
                                    else -> transport to DsStatusTone.NEUTRAL
                                }
                                DsStatusPill(label = pillLabel, tone = pillTone)
                            }
                            Text(
                                endpoint,
                                style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (isConfigured) {
                            if (cfg != null && (cfg["url"] != null || cfg["command"] != null)) {
                                DsButton(
                                    text = "编辑",
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = !isBusy,
                                    onClick = { editServer = name to cfg }
                                )
                            }
                            DsSwitch(
                                checked = enabled,
                                enabled = !isBusy,
                                onCheckedChange = { next ->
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
                            )
                        }
                    }

                    live?.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                        Spacer(Modifier.height(6.dp))
                        Text(
                            err,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = AppColors.danger
                        )
                    }

                    probe?.let { p ->
                        Spacer(Modifier.height(6.dp))
                        val text = if (p.ok) {
                            val title = listOfNotNull(p.serverName, p.serverVersion).joinToString(" ")
                            val toolsText = if (p.toolNames.isNotEmpty()) "发现 ${p.toolNames.size} 个工具" else "连接成功"
                            if (title.isNotBlank()) "探测成功：$title · $toolsText" else "探测成功：$toolsText"
                        } else {
                            "探测失败：${p.errorMessage ?: p.stage ?: "未知错误"}"
                        }
                        Text(
                            text,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = if (p.ok) AppColors.success else AppColors.danger
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = if (isBusy) "处理中…" else "测试连接",
                            leadingIcon = DsRoundedIcons.Play,
                            kind = DsButtonKind.SECONDARY,
                            enabled = !isBusy,
                            onClick = {
                                scope.launch {
                                    busyServer = name
                                    backend.probeMcpServer(name)
                                        .onSuccess { res -> probeResults = probeResults + (name to res) }
                                        .onFailure { feedback = (it.message ?: "探测失败") to false }
                                    busyServer = null
                                }
                            }
                        )
                        if (enabled) {
                            DsButton(
                                text = "重启",
                                leadingIcon = DsRoundedIcons.Refresh,
                                kind = DsButtonKind.SECONDARY,
                                enabled = !isBusy,
                                onClick = {
                                    scope.launch {
                                        busyServer = name
                                        backend.restartMcpServer(name)
                                            .onSuccess { feedback = "已重启 $name" to true }
                                            .onFailure { feedback = (it.message ?: "重启失败") to false }
                                        busyServer = null
                                    }
                                }
                            )
                        }
                        if (isConfigured) {
                            DsButton(
                                text = "删除",
                                leadingIcon = DsRoundedIcons.Delete,
                                kind = DsButtonKind.DANGER,
                                enabled = !isBusy,
                                onClick = { confirmDelete = name }
                            )
                        }
                    }
                }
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
                if (transportTab == 0) {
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
                validationError?.let {
                    Text(it, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
                }
    }
}

@Composable
internal fun DshPluginsPage(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val installRequestId by backend.pluginInstallRequestId.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var selectedTab by remember { mutableIntStateOf(0) } // 0: 已安装, 1: 插件市场
    var bundles by remember { mutableStateOf<List<DshPluginBundle>>(emptyList()) }
    var pluginEntries by remember { mutableStateOf<List<DshPluginEntry>>(emptyList()) }
    var busyEntryId by remember { mutableStateOf<String?>(null) }
    var registries by remember { mutableStateOf(DshPluginRegistries()) }
    var marketIndexes by remember { mutableStateOf<List<DshMarketIndexSummary>>(emptyList()) }
    var selectedMarketUrl by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var marketPlugins by remember { mutableStateOf<List<DshMarketPlugin>>(emptyList()) }
    var marketVersions by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var connectorAccounts by remember { mutableStateOf<Map<String, DshConnectorAccount>>(emptyMap()) }
    var followedOpIds by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var openedAuthUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyConnectorKey by remember { mutableStateOf<String?>(null) }
    var confirmConnectorAction by remember { mutableStateOf<Pair<DshConnectorAccount, DshConnectorButton>?>(null) }

    var loading by remember { mutableStateOf(false) }
    var marketLoading by remember { mutableStateOf(false) }
    var busyName by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var showInstallDialog by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<DshPluginBundle?>(null) }

    fun reloadInstalled() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.listPluginBundles()
                .onSuccess { bundles = it }
                .onFailure { feedback = (it.message ?: "读取插件列表失败") to false }
            backend.listPluginEntries()
                .onSuccess { pluginEntries = it }
                .onFailure { pluginEntries = emptyList() }
            backend.pluginRegistries().onSuccess { registries = it }
            loading = false
        }
    }

    fun reloadMarket(query: String = marketQuery, indexUrl: String? = selectedMarketUrl) {
        if (!backend.connected.value) return
        scope.launch {
            marketLoading = true
            val indexes = backend.listMarketIndexes().getOrDefault(emptyList())
            marketIndexes = indexes
            val target = indexUrl?.takeIf { u -> indexes.any { it.url == u } } ?: indexes.firstOrNull()?.url
            selectedMarketUrl = target
            if (target != null) {
                backend.searchMarket(target, text = query)
                    .onSuccess {
                        marketPlugins = it
                        marketVersions = it.mapNotNull { plugin ->
                            plugin.latestVersion?.takeIf { v -> v.isNotBlank() }?.let { v -> plugin.name to v }
                        }.toMap()
                    }
                    .onFailure { feedback = (it.message ?: "加载插件市场失败") to false }
            } else {
                marketPlugins = emptyList()
            }
            marketLoading = false
        }
    }

    fun checkUpdates() {
        if (!backend.connected.value) return
        scope.launch {
            marketLoading = true
            val indexes = backend.listMarketIndexes().getOrDefault(emptyList())
            marketIndexes = indexes
            val target = selectedMarketUrl?.takeIf { u -> indexes.any { it.url == u } } ?: indexes.firstOrNull()?.url
            selectedMarketUrl = target
            if (indexes.isEmpty()) {
                feedback = "未配置插件市场索引源，无法检查更新" to false
            } else {
                val aggregatedVersions = linkedMapOf<String, String>()
                var anySuccess = false
                var firstError: String? = null
                indexes.forEach { idx ->
                    backend.searchMarket(idx.url, text = "")
                        .onSuccess { plugins ->
                            anySuccess = true
                            if (idx.url == target) {
                                marketPlugins = plugins
                            }
                            plugins.forEach { plugin ->
                                plugin.latestVersion?.takeIf { v -> v.isNotBlank() }?.let { v ->
                                    aggregatedVersions[plugin.name] = v
                                }
                            }
                        }
                        .onFailure { err ->
                            if (firstError == null) firstError = err.message
                        }
                }
                if (anySuccess) {
                    marketVersions = aggregatedVersions
                    val available = bundles.count { bundle ->
                        val latest = aggregatedVersions[bundle.name]
                        latest != null && latest != bundle.version
                    }
                    feedback = if (available > 0) {
                        "发现 $available 个可更新插件" to true
                    } else {
                        "所有插件均为最新版本" to true
                    }
                } else {
                    feedback = (firstError ?: "检查更新失败") to false
                }
            }
            marketLoading = false
        }
    }

    fun runConnectorButton(account: DshConnectorAccount, button: DshConnectorButton) {
        when (button.commandKind) {
            "start" -> {
                val op = button.operation?.takeIf { it.isNotBlank() } ?: return
                scope.launch {
                    busyConnectorKey = account.key
                    backend.startConnectorOperation(account.key, op)
                        .onSuccess { opId ->
                            followedOpIds = followedOpIds + (account.key to opId)
                            val current = connectorAccounts[account.packageName]
                            val url = current?.operation?.takeIf { it.id == opId }?.authorizationUrl
                            if (url != null && url !in openedAuthUrls) {
                                openedAuthUrls = openedAuthUrls + url
                                openConnectorAuthorizationUrl(context, url)?.let { err ->
                                    feedback = err to false
                                }
                            }
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: "启动连接器授权失败") to false
                        }
                    busyConnectorKey = null
                }
            }
            "cancel" -> {
                val opId = account.operation?.id?.takeIf { it.isNotBlank() } ?: return
                scope.launch {
                    busyConnectorKey = account.key
                    backend.cancelConnectorOperation(account.key, opId)
                        .onSuccess {
                            if (followedOpIds[account.key] == opId) {
                                followedOpIds = followedOpIds - account.key
                            }
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: "取消连接器操作失败") to false
                        }
                    busyConnectorKey = null
                }
            }
            "open" -> {
                val url = account.operation?.authorizationUrl?.takeIf { it.isNotBlank() }
                if (url != null) {
                    openedAuthUrls = openedAuthUrls + url
                    openConnectorAuthorizationUrl(context, url)?.let { err ->
                        feedback = err to false
                    }
                } else {
                    feedback = "当前没有可打开的授权链接" to false
                }
            }
        }
    }

    fun handleConnectorButtonClick(account: DshConnectorAccount, button: DshConnectorButton) {
        if (!button.confirmTitle.isNullOrBlank() || !button.confirmBody.isNullOrBlank()) {
            confirmConnectorAction = account to button
        } else {
            runConnectorButton(account, button)
        }
    }

    var overflowOpen by remember { mutableStateOf(false) }

    LaunchedEffect(connected) {
        if (connected) reloadInstalled()
    }

    LaunchedEffect(connected) {
        if (!connected) {
            connectorAccounts = emptyMap()
            followedOpIds = emptyMap()
            return@LaunchedEffect
        }
        val flow = backend.watchConnectorAccounts() ?: return@LaunchedEffect
        try {
            flow.collect { accounts ->
                connectorAccounts = accounts.associateBy { it.packageName }
                val activeKeys = accounts.map { it.key }.toSet()
                if (followedOpIds.keys.any { it !in activeKeys }) {
                    followedOpIds = followedOpIds.filterKeys { it in activeKeys }
                }
                accounts.forEach { acc ->
                    val followedId = followedOpIds[acc.key] ?: return@forEach
                    val op = acc.operation
                    val url = op?.takeIf { it.id == followedId }?.authorizationUrl
                    if (url != null && url !in openedAuthUrls) {
                        openedAuthUrls = openedAuthUrls + url
                        openConnectorAuthorizationUrl(context, url)?.let { err ->
                            feedback = err to false
                        }
                    }
                    if (op != null && op.id != followedId) {
                        followedOpIds = followedOpIds - acc.key
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Keep plugins page usable if connector stream is unavailable
        }
    }

    LaunchedEffect(connected, selectedTab) {
        if (connected && selectedTab == 1 && marketIndexes.isEmpty()) {
            reloadMarket()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@Column
        }

        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(0, "已安装 (${bundles.count { it.readOnlyReason == null || it.optional }})"),
                DsSegmentOption(1, "插件市场")
            ),
            selected = selectedTab,
            onSelect = { selectedTab = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = "关闭",
                onAction = { feedback = null }
            )
        }

        if (installRequestId != null) {
            DsHintBanner(
                text = "正在安装插件，可随时取消。",
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING,
                actionLabel = "取消安装",
                onAction = {
                    scope.launch {
                        backend.cancelPluginInstall()
                            .onSuccess { feedback = "已取消插件安装" to true }
                            .onFailure { feedback = (it.message ?: "取消安装失败") to false }
                    }
                }
            )
        }

        if (selectedTab == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DsButton(
                    text = "安装插件",
                    leadingIcon = DsRoundedIcons.Download,
                    onClick = { showInstallDialog = true },
                    modifier = Modifier.weight(1f)
                )
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = "更多操作",
                        onClick = { overflowOpen = true },
                    )
                    DsAnchoredPopup(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                        DsActionItem(
                            text = { Text(if (marketLoading) "检查中…" else "检查更新") },
                            leadingIcon = { Icon(DsRoundedIcons.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                            enabled = !loading && !marketLoading,
                            onClick = {
                                overflowOpen = false
                                checkUpdates()
                            },
                        )
                    }
                }
            }

            if (loading && bundles.isEmpty()) {
                DsLoadingRow("正在读取已安装插件…")
            } else if (bundles.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Extensions,
                    title = "暂无可管理插件",
                    subtitle = "点击上方「安装插件」按 npm 包名或 Git 地址安装，或切换到「插件市场」浏览。"
                )
            } else {
                val installedThirdParty = remember(bundles) { bundles.filter { !it.optional && it.readOnlyReason == null } }
                val optionalOfficial = remember(bundles) { bundles.filter { it.optional } }
                val builtinReadOnly = remember(bundles) { bundles.filter { !it.optional && it.readOnlyReason != null } }
                var showBuiltinBundles by remember { mutableStateOf(false) }

                if (installedThirdParty.isNotEmpty()) {
                    Text("已安装插件", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    installedThirdParty.forEach { bundle ->
                        val connector = connectorAccounts[bundle.name]
                        DshBundleCard(
                            bundle = bundle,
                            busy = busyName == bundle.name,
                            connectorAccount = connector,
                            connectorBusy = connector != null && busyConnectorKey == connector.key,
                            onConnectorButton = { acc, btn -> handleConnectorButtonClick(acc, btn) },
                            onToggle = { next ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.setPluginBundleEnabled(bundle.name, next)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "${if (next) "已启用" else "已停用"} ${bundle.displayTitle}$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "操作被拒绝") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "切换插件失败") to false }
                                    busyName = null
                                }
                            },
                            onRemove = if (bundle.removable) { { confirmRemove = bundle } } else null,
                            latestVersion = marketVersions[bundle.name]?.takeIf { it.isNotBlank() && it != bundle.version },
                            onUpdate = { version ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.updatePluginBundle(bundle.name, version)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "已更新 ${bundle.displayTitle} 到 v$version$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "更新未生效") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "更新失败") to false }
                                    busyName = null
                                }
                            }
                        )
                    }
                }

                if (optionalOfficial.isNotEmpty()) {
                    Text("官方可选 / 实验性插件", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    optionalOfficial.forEach { bundle ->
                        val connector = connectorAccounts[bundle.name]
                        DshBundleCard(
                            bundle = bundle,
                            busy = busyName == bundle.name,
                            connectorAccount = connector,
                            connectorBusy = connector != null && busyConnectorKey == connector.key,
                            onConnectorButton = { acc, btn -> handleConnectorButtonClick(acc, btn) },
                            onToggle = { next ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.setPluginBundleEnabled(bundle.name, next)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "${if (next) "已启用" else "已停用"} ${bundle.displayTitle}$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "操作被拒绝") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "切换插件失败") to false }
                                    busyName = null
                                }
                            },
                            onRemove = null,
                            latestVersion = marketVersions[bundle.name]?.takeIf { it.isNotBlank() && it != bundle.version },
                            onUpdate = { version ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.updatePluginBundle(bundle.name, version)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "已更新 ${bundle.displayTitle} 到 v$version$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "更新未生效") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "更新失败") to false }
                                    busyName = null
                                }
                            }
                        )
                    }
                }

                if (builtinReadOnly.isNotEmpty()) {
                    SettingsContentCard {
                        DsDisclosureHeader(
                            title = "内置核心组件（${builtinReadOnly.size}，只读）",
                            expanded = showBuiltinBundles,
                            onToggle = { showBuiltinBundles = !showBuiltinBundles }
                        )
                        DsExpandableContent(expanded = showBuiltinBundles) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                builtinReadOnly.forEach { bundle ->
                                    DshBundleCard(
                                        bundle = bundle,
                                        busy = false,
                                        onToggle = {},
                                        onRemove = null
                                    )
                                }
                            }
                        }
                    }
                }

                if (pluginEntries.isNotEmpty()) {
                    Text("运行时插件条目", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SettingsContentCard {
                        pluginEntries.forEachIndexed { index, entry ->
                            if (index > 0) DsHairlineDivider()
                            val entryBusy = busyEntryId == entry.entryId
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        entry.moduleName?.takeIf { it.isNotBlank() } ?: entry.entryId,
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    entry.rowId?.takeIf { it.isNotBlank() && it != entry.entryId }?.let { row ->
                                        Text(
                                            row,
                                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    entry.phase?.takeIf { it.isNotBlank() }?.let { phase ->
                                        Text(
                                            phase,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    entry.diagnostic?.takeIf { it.isNotBlank() }?.let { diagnostic ->
                                        Text(
                                            diagnostic,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = AppColors.danger
                                        )
                                    }
                                }
                                DsSwitch(
                                    checked = entry.enabled,
                                    enabled = !entryBusy && busyName == null,
                                    onCheckedChange = { next ->
                                        scope.launch {
                                            busyEntryId = entry.entryId
                                            backend.setPluginEntryEnabled(entry.entryId, next)
                                                .onSuccess { res ->
                                                    val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                                    feedback = if (res.applied) {
                                                        "${if (next) "已启用" else "已停用"} ${entry.moduleName ?: entry.entryId}$suffix" to true
                                                    } else {
                                                        (res.errorMessage ?: "操作被拒绝") to false
                                                    }
                                                    reloadInstalled()
                                                }
                                                .onFailure { feedback = (it.message ?: "切换插件条目失败") to false }
                                            busyEntryId = null
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        } else {
            // Official Plugin Market tab
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DsTextField(
                    value = marketQuery,
                    onValueChange = { marketQuery = it },
                    placeholder = "搜索插件名称或关键词",
                    modifier = Modifier.weight(1f)
                )
                DsButton(
                    text = "搜索",
                    leadingIcon = DsRoundedIcons.Search,
                    enabled = !marketLoading,
                    onClick = { reloadMarket(query = marketQuery) }
                )
            }

            if (marketLoading) {
                DsLoadingRow("正在加载官方插件市场…")
            } else if (marketPlugins.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Store,
                    title = if (marketIndexes.isEmpty()) "未配置市场索引源" else "未找到匹配插件",
                    subtitle = if (marketIndexes.isEmpty()) "仍可通过「已安装 › 安装插件」直接输入 npm 包名或 Git 地址安装。" else "换个关键词试试，或直接输入包名安装。"
                )
            } else {
                marketPlugins.forEach { plugin ->
                    val isBusy = busyName == plugin.name
                    val isInstalled = plugin.installationStatus == "installed" || plugin.installationStatus == "provided"
                    val latestVersion = plugin.latestVersion?.takeIf { it.isNotBlank() }
                    val installedVersion = plugin.installedVersion?.takeIf { it.isNotBlank() }
                    val updateTarget = latestVersion?.takeIf { isInstalled && it != installedVersion }
                    SettingsContentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        plugin.displayTitle,
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    plugin.latestVersion?.takeIf { it.isNotBlank() }?.let { v ->
                                        DsStatusPill(label = "v$v", tone = DsStatusTone.NEUTRAL)
                                    }
                                    if (isInstalled) {
                                        val installedLabel = installedVersion?.let { "已安装 v$it" } ?: "已安装"
                                        DsStatusPill(label = installedLabel, tone = DsStatusTone.SUCCESS)
                                    }
                                    if (updateTarget != null) {
                                        DsStatusPill(label = "可更新", tone = DsStatusTone.WARNING)
                                    }
                                }
                                Text(
                                    plugin.name,
                                    style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                plugin.description?.takeIf { it.isNotBlank() }?.let { desc ->
                                    Text(desc, style = AgclioDesign.typography.rowSubtitle)
                                }
                            }
                            if (!isInstalled) {
                                DsButton(
                                    text = if (isBusy) "安装中…" else "安装",
                                    leadingIcon = DsRoundedIcons.Download,
                                    enabled = !isBusy && plugin.compatible,
                                    onClick = {
                                        scope.launch {
                                            busyName = plugin.name
                                            backend.installPluginBundle(
                                                spec = plugin.installSpec,
                                                enabled = true,
                                                registry = plugin.installRegistry ?: registries.mirror
                                            ).onSuccess { res ->
                                                feedback = if (res.applied) {
                                                    "已安装并启用 ${plugin.displayTitle}" to true
                                                } else {
                                                    (res.errorMessage ?: "安装未生效") to false
                                                }
                                                reloadInstalled()
                                                reloadMarket()
                                            }.onFailure { feedback = (it.message ?: "安装失败") to false }
                                            busyName = null
                                        }
                                    }
                                )
                            } else if (updateTarget != null) {
                                DsButton(
                                    text = if (isBusy) "更新中…" else "更新到 v$updateTarget",
                                    leadingIcon = DsRoundedIcons.Refresh,
                                    enabled = !isBusy && plugin.compatible,
                                    onClick = {
                                        scope.launch {
                                            busyName = plugin.name
                                            backend.updatePluginBundle(plugin.name, updateTarget)
                                                .onSuccess { res ->
                                                    val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                                    feedback = if (res.applied) {
                                                        "已更新 ${plugin.displayTitle} 到 v$updateTarget$suffix" to true
                                                    } else {
                                                        (res.errorMessage ?: "更新未生效") to false
                                                    }
                                                    reloadInstalled()
                                                    reloadMarket()
                                                }
                                                .onFailure { feedback = (it.message ?: "更新失败") to false }
                                            busyName = null
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showInstallDialog) {
        DshInstallPluginDialog(
            registries = registries,
            onDismiss = { showInstallDialog = false },
            onInstall = { spec, registry ->
                showInstallDialog = false
                scope.launch {
                    busyName = spec
                    feedback = "正在安装 $spec，请稍候…" to true
                    backend.installPluginBundle(spec = spec, enabled = true, registry = registry)
                        .onSuccess { res ->
                            feedback = if (res.applied) {
                                "已安装并启用 $spec" to true
                            } else {
                                (res.errorMessage ?: "安装失败") to false
                            }
                            reloadInstalled()
                        }
                        .onFailure { feedback = (it.message ?: "安装失败") to false }
                    busyName = null
                }
            }
        )
    }

    confirmRemove?.let { target ->
        DsConfirmDialog(
            title = "卸载插件",
            message = "确定要卸载「${target.displayTitle}」（${target.name}）吗？",
            confirmLabel = "卸载",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                confirmRemove = null
                scope.launch {
                    busyName = target.name
                    backend.removePluginBundle(target.name)
                        .onSuccess { res ->
                            feedback = if (res.applied) "已卸载 ${target.displayTitle}" to true
                            else (res.errorMessage ?: "卸载失败") to false
                            reloadInstalled()
                        }
                        .onFailure { feedback = (it.message ?: "卸载失败") to false }
                    busyName = null
                }
            },
            onDismiss = { confirmRemove = null }
        )
    }

    confirmConnectorAction?.let { (account, button) ->
        DsConfirmDialog(
            title = button.confirmTitle?.takeIf { it.isNotBlank() } ?: button.label,
            message = button.confirmBody?.takeIf { it.isNotBlank() },
            confirmLabel = button.confirmLabel?.takeIf { it.isNotBlank() } ?: "确认",
            dismissLabel = "取消",
            onConfirm = {
                confirmConnectorAction = null
                runConnectorButton(account, button)
            },
            onDismiss = { confirmConnectorAction = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DshBundleCard(
    bundle: DshPluginBundle,
    busy: Boolean,
    connectorAccount: DshConnectorAccount? = null,
    connectorBusy: Boolean = false,
    onConnectorButton: (DshConnectorAccount, DshConnectorButton) -> Unit = { _, _ -> },
    onToggle: (Boolean) -> Unit,
    onRemove: (() -> Unit)?,
    latestVersion: String? = null,
    onUpdate: ((String) -> Unit)? = null
) {
    SettingsContentCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        bundle.displayTitle,
                        style = AgclioDesign.typography.rowTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    bundle.version?.takeIf { it.isNotBlank() }?.let { v ->
                        DsStatusPill(label = "v$v", tone = DsStatusTone.NEUTRAL)
                    }
                    if (bundle.official) {
                        DsStatusPill(label = "官方", tone = DsStatusTone.NEUTRAL)
                    }
                }
                Text(
                    bundle.name,
                    style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                bundle.description?.takeIf { it.isNotBlank() }?.let { desc ->
                    Text(desc, style = AgclioDesign.typography.rowSubtitle)
                }
                bundle.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                    val readableErr = when (err) {
                        "unsupported-platform" -> "当前平台不支持此插件"
                        "missing-dependency" -> "缺少运行依赖"
                        else -> err
                    }
                    Text(readableErr, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
                }
            }
            DsSwitch(
                checked = bundle.enabled,
                enabled = !busy && bundle.readOnlyReason == null,
                onCheckedChange = onToggle
            )
        }
        connectorAccount?.let { account ->
            Spacer(Modifier.height(10.dp))
            DsHairlineDivider()
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "连接器账号",
                        style = MaterialTheme.typography.labelLarge
                    )
                    DsStatusPill(
                        label = account.badge?.takeIf { it.isNotBlank() } ?: connectorPhaseLabel(account.phase),
                        tone = connectorPhaseTone(account.phase)
                    )
                }
                if (account.statusText.isNotBlank()) {
                    Text(
                        account.statusText,
                        style = AgclioDesign.typography.rowSubtitle
                    )
                }
                account.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                    Text(
                        detail,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                account.noticeText?.takeIf { it.isNotBlank() }?.let { notice ->
                    Text(
                        notice,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = AppColors.success
                    )
                }
                account.failureText?.takeIf { it.isNotBlank() }?.let { failure ->
                    Text(
                        failure,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = AppColors.danger
                    )
                }
                if (account.buttons.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        account.buttons.forEach { button ->
                            val buttonEnabled = !connectorBusy && when (button.commandKind) {
                                "open" -> !account.operation?.authorizationUrl.isNullOrBlank()
                                "cancel" -> account.operation != null
                                else -> true
                            }
                            val leading = when (button.commandKind) {
                                "open" -> DsRoundedIcons.External
                                "cancel" -> DsRoundedIcons.Close
                                "start" -> DsRoundedIcons.Link
                                else -> null
                            }
                            DsButton(
                                text = button.label,
                                kind = if (button.primary) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                leadingIcon = leading,
                                enabled = buttonEnabled,
                                onClick = { onConnectorButton(account, button) }
                            )
                        }
                    }
                }
            }
        }
        if (latestVersion != null && onUpdate != null) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "可更新到 v$latestVersion",
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                DsButton(
                    text = if (busy) "更新中…" else "更新",
                    leadingIcon = DsRoundedIcons.Refresh,
                    kind = DsButtonKind.SECONDARY,
                    enabled = !busy,
                    onClick = { onUpdate.invoke(latestVersion) }
                )
            }
        }
        if (onRemove != null) {
            Spacer(Modifier.height(8.dp))
            DsButton(
                text = "卸载",
                leadingIcon = DsRoundedIcons.Delete,
                kind = DsButtonKind.DANGER,
                enabled = !busy,
                onClick = onRemove
            )
        }
    }
}

private fun connectorPhaseLabel(phase: String): String = when (phase) {
    "connected" -> "已连接"
    "connecting" -> "连接中"
    "checking" -> "检查中"
    "unavailable" -> "不可用"
    "disconnected" -> "未连接"
    else -> phase
}

private fun connectorPhaseTone(phase: String): DsStatusTone = when (phase) {
    "connected" -> DsStatusTone.SUCCESS
    "connecting", "checking", "unavailable" -> DsStatusTone.WARNING
    "failed", "error" -> DsStatusTone.DANGER
    else -> DsStatusTone.NEUTRAL
}

private val CONNECTOR_LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

private fun openConnectorAuthorizationUrl(context: Context, rawUrl: String): String? {
    val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return "授权链接格式无效"
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val allowed = scheme == "https" || (scheme == "http" && host != null && host in CONNECTOR_LOOPBACK_HOSTS)
    if (!allowed) return "不支持的授权链接协议"
    return runCatching {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        null
    }.getOrElse { err ->
        err.message ?: "无法打开系统浏览器完成授权"
    }
}

@Composable
private fun DshInstallPluginDialog(
    registries: DshPluginRegistries,
    onDismiss: () -> Unit,
    onInstall: (spec: String, registry: String?) -> Unit
) {
    var spec by remember { mutableStateOf("") }
    var regTab by remember { mutableIntStateOf(0) } // 0: mirror, 1: official, 2: default

    DsConfirmDialog(
        title = "安装 DSH 插件",
        confirmLabel = "安装",
        dismissLabel = "取消",
        confirmEnabled = spec.trim().isNotEmpty(),
        onConfirm = {
            val reg = when (regTab) {
                0 -> registries.mirror
                1 -> registries.official
                else -> null
            }
            onInstall(spec.trim(), reg)
        },
        onDismiss = onDismiss
    ) {
        DsTextField(
            value = spec,
            onValueChange = { spec = it },
            label = "npm 包名或 Git 地址",
            placeholder = "例如 @scope/dsh-plugin 或 github:user/repo"
        )
        Text("安装源", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(0, "国内镜像"),
                DsSegmentOption(1, "npm 官方"),
                DsSegmentOption(2, "引擎默认")
            ),
            selected = regTab,
            onSelect = { regTab = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
    }
}

@Composable
internal fun DshSkillsPage(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val runtimeSkills by backend.runtimeSkills.collectAsState()

    LaunchedEffect(connected) {
        if (connected) backend.refreshSlashCommands()
    }

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        if (connected) {
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("DSH 运行时已加载技能", style = AgclioDesign.typography.rowTitle)
                        Text(
                            "包含内置技能、已启用插件技能与本地目录技能，在聊天框输入 / 可直接调用",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    DsButton(
                        text = "刷新",
                        leadingIcon = DsRoundedIcons.Refresh,
                        kind = DsButtonKind.SECONDARY,
                        onClick = { backend.refreshSlashCommands() }
                    )
                }

                if (runtimeSkills.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    runtimeSkills.forEachIndexed { idx, skill ->
                        if (idx > 0) DsHairlineDivider()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                "/${skill.name}",
                                style = AgclioDesign.typography.rowTitle.copy(fontFamily = FontFamily.Monospace)
                            )
                            val desc = skill.description.ifBlank { skill.whenToUse.orEmpty() }
                            if (desc.isNotBlank()) {
                                Text(
                                    desc,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        AgentSkillsPanel(AgentKind.DSH, AppColors.primary)
    }
}

@Composable
internal fun DshNotConnectedCard(
    backend: DshChatBackend,
    subtitle: String = "插件管理、插件市场和实时 MCP 管理器需要连接到本地或远程 DSH 引擎后才能使用。",
    fullWidthButton: Boolean = false
) {
    val runtimeStatus by backend.runtimeStatus.collectAsState()
    val isStarting = runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.STARTING
    val isInstalling = runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.INSTALLING
    val isBusy = isStarting || isInstalling
    SettingsContentCard {
        Text(
            text = when {
                isInstalling -> "正在安装本地 DSH 引擎"
                isStarting -> "正在启动本地 DSH 引擎"
                else -> "DSH 引擎尚未连接"
            },
            style = AgclioDesign.typography.rowTitle
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = when {
                isInstalling -> "正在本地运行环境中安装 @deepseek-ai/dsh，完成后将自动连接。"
                isStarting -> "本地 DSH 引擎正在后台预热加载，就绪后会自动连接并刷新此页面。"
                !runtimeStatus.error.isNullOrBlank() -> "$subtitle\n最近错误：${runtimeStatus.error}"
                else -> subtitle
            },
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))
        DsButton(
            text = when {
                isInstalling -> "正在安装…"
                isStarting -> "正在启动…"
                else -> "连接本地 DSH 引擎"
            },
            leadingIcon = if (isBusy) null else DsRoundedIcons.Play,
            loading = isBusy,
            enabled = !isBusy,
            onClick = { backend.start(autoInstallIfMissing = false) },
            modifier = if (fullWidthButton) Modifier.fillMaxWidth() else Modifier
        )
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
