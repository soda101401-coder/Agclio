package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.DsRoundedIcons

import android.app.Application
import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsSwitch
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private data class BuiltInAcpDownloadInfo(
    val binary: String,
    val url: String,
    val label: String,
)

private fun builtInAcpDownloadInfo(agent: AgentKind): BuiltInAcpDownloadInfo? = when (agent) {
    AgentKind.CODEX -> BuiltInAcpDownloadInfo(
        binary = "codex-acp",
        url = "https://github.com/agentclientprotocol/codex-acp",
        label = "下载 codex-acp",
    )
    AgentKind.OPENCODE -> BuiltInAcpDownloadInfo(
        binary = "opencode",
        url = "https://opencode.ai/docs/cli/",
        label = "安装 OpenCode CLI",
    )
    AgentKind.AGY -> BuiltInAcpDownloadInfo(
        binary = "agy",
        url = "https://antigravity.google",
        label = "获取 Antigravity CLI",
    )
    else -> null
}

/** Per-agent transport mode row (Native / ACP) embedded inside each Agent's own settings hub. */
@Composable
internal fun AgentTransportModeSection(agent: AgentKind) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val providers by preferences.providers.collectAsState()
    val builtIn = AcpPreferences.builtIn(agent)
    val options = buildList {
        add("" to "原生")
        if (builtIn != null) add("acp" to "ACP")
        if (agent != AgentKind.AGY) providers.firstOrNull {
            it.id == "custom" && it.enabled && !it.usesAgyAccount
        }?.let { add(it.id to it.name) }
    }
    if (options.size <= 1) return

    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
    val managedAgy = LocalCliJobs.available(context) &&
        RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
    var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
    val agyCompletion = cliJobs["agy"]?.takeUnless { it.running }.takeIf { agent == AgentKind.AGY }
    val builtInInstalled by produceState<Boolean?>(null, builtIn, runtime, selected, agyCompletion) {
        value = null
        val bin = builtIn?.command?.firstOrNull()
        if (selected == "acp" && bin != null) {
            value = withContext(Dispatchers.IO) {
                val executor = runtime
                executor.isInstalled && executor.supportsStdio && try {
                    executor.resolveExecutable(bin, executor.homePath)
                    true
                } catch (_: java.io.IOException) {
                    false
                }
            }
        }
    }

    DsHairlineDivider(Modifier.padding(horizontal = 16.dp))
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "传输模式",
                style = AntiGemDesign.typography.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            DsSlidingSelector(
                options = options.map { (id, label) -> DsSegmentOption(id, label) },
                selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
                onSelect = { id ->
                    preferences.select(agent, id)
                    selected = id
                    if (agent == AgentKind.AGY && id == "acp") backend.prepareAgyConnection()
                },
                style = DsSlidingSelectorStyle.HighContrast,
                modifier = Modifier.weight(1f),
                equalWidth = true
            )
        }
        if (selected == "acp" && builtInInstalled == false &&
            !(agent == AgentKind.AGY && managedAgy)) {
            val guide = builtInAcpDownloadInfo(agent)
            if (guide != null) {
                Spacer(Modifier.height(8.dp))
                ai.antigem.ui.designsystem.DsConnectionNotice(
                    title = stringResource(R.string.agclio_connection_disconnected),
                    detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                    actionLabel = stringResource(R.string.agclio_connection_install_guide),
                    onAction = { runCatching { uriHandler.openUri(guide.url) } }
                )
            }
        }
    }
}

@Composable
internal fun AcpSettings(enabled: Set<AgentKind>, showBuiltInModes: Boolean = true) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val providers by preferences.providers.collectAsState()
    val sessions by backend.sessions.collectAsState()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<AcpProvider?>(null) }
    var deleting by remember { mutableStateOf<AcpProvider?>(null) }
    var discovered by remember { mutableStateOf<List<AcpProvider>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }

    fun check(action: suspend () -> String) {
        checking = true
        status = null
        scope.launch {
            try {
                status = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                status = failure.message ?: "ACP 检测失败"
            } finally {
                checking = false
            }
        }
    }

    val enabledList = if (showBuiltInModes) AgentKind.entries.filter { it in enabled } else emptyList()
    if (showBuiltInModes && enabledList.isEmpty() && providers.isEmpty()) return

    if (showBuiltInModes) Spacer(Modifier.height(16.dp))
    DsGroupedCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (showBuiltInModes) "传输模式（ACP）" else "自定义 ACP 提供商",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.width(8.dp))
                DsPrimaryPillButton(
                    text = "添加 ACP",
                    onClick = { editing = AcpProvider(AcpPreferences.newId(), "", emptyList()) },
                )
            }

            if (enabledList.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                DsHairlineDivider()

                val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
                    .collectAsState(initial = RuntimeEnvironments.current(context))
                val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
                val managedAgy = LocalCliJobs.available(context) &&
                    RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
                enabledList.forEachIndexed { index, agent ->
                    val builtIn = AcpPreferences.builtIn(agent)
                    var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
                    val agyCompletion = cliJobs["agy"]?.takeUnless { it.running }.takeIf { agent == AgentKind.AGY }
                    val builtInInstalled by produceState<Boolean?>(null, builtIn, runtime, selected, agyCompletion) {
                        value = null
                        val bin = builtIn?.command?.firstOrNull()
                        if (selected == "acp" && bin != null) {
                            value = withContext(Dispatchers.IO) {
                                val executor = runtime
                                executor.isInstalled && executor.supportsStdio && try {
                                    executor.resolveExecutable(bin, executor.homePath)
                                    true
                                } catch (_: java.io.IOException) {
                                    false
                                }
                            }
                        }
                    }
                    val options = buildList {
                        add("" to "原生")
                        if (builtIn != null) add("acp" to "ACP")
                        if (agent != AgentKind.AGY) providers.firstOrNull {
                            it.id == "custom" && it.enabled && !it.usesAgyAccount
                        }?.let { add(it.id to it.name) }
                    }

                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AgentBrandLogo(
                                agent = agent,
                                size = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                tone = BrandLogoTone.BrandColor,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = agent.label(),
                                style = AntiGemDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            DsSlidingSelector(
                                options = options.map { (id, label) -> DsSegmentOption(id, label) },
                                selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
                                onSelect = { id ->
                                    preferences.select(agent, id)
                                    selected = id
                                    if (agent == AgentKind.AGY && id == "acp") backend.prepareAgyConnection()
                                },
                                style = DsSlidingSelectorStyle.HighContrast,
                                modifier = Modifier.weight(1f),
                                equalWidth = true
                            )
                        }

                        if (selected == "acp" && builtInInstalled == false &&
                            !(agent == AgentKind.AGY && managedAgy)) {
                            val guide = builtInAcpDownloadInfo(agent)
                            if (guide != null) {
                                Spacer(Modifier.height(8.dp))
                                ai.antigem.ui.designsystem.DsConnectionNotice(
                                    title = stringResource(R.string.agclio_connection_disconnected),
                                    detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                                    actionLabel = stringResource(R.string.agclio_connection_install_guide),
                                    onAction = { runCatching { uriHandler.openUri(guide.url) } }
                                )
                            }
                        }
                    }

                    if (index < enabledList.lastIndex) {
                        DsHairlineDivider()
                    }
                }
            }

            if (providers.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                DsHairlineDivider()
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "已注册 ACP Provider",
                    style = AntiGemDesign.typography.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                providers.forEach { provider ->
                    val running = sessions.values.count {
                        it.transcript.provider.id == provider.id && (it.busy || it.connected)
                    }
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(
                            text = if (running == 0) provider.name else "${provider.name} · $running 个运行会话",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            DsButton(text = "编辑", onClick = { editing = provider }, kind = DsButtonKind.TEXT)
                            DsButton(
                                text = if (provider.enabled) "停用" else "启用",
                                onClick = { preferences.save(provider.copy(enabled = !provider.enabled)) },
                                kind = DsButtonKind.TEXT
                            )
                            DsButton(
                                text = "验证连接",
                                enabled = !checking,
                                kind = DsButtonKind.TEXT,
                                onClick = {
                                    check {
                                        val result = backend.probe(provider)
                                        val auth = result.authState ?: if (result.offersLogin) "提供登录方式，当前账号未知" else "未报告登录状态"
                                        listOfNotNull(provider.name, result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                                    }
                                }
                            )
                            if (running > 0) {
                                DsButton(text = "断开会话", onClick = { backend.disconnectProvider(provider.id) }, kind = DsButtonKind.TEXT)
                            }
                            DsButton(
                                text = "移除",
                                onClick = { deleting = provider },
                                kind = DsButtonKind.TEXT,
                                contentColor = AppColors.danger
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            DsHairlineDivider()
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsButton(
                    text = if (checking) "检测中…" else "发现已安装 Agent",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 36.dp,
                    modifier = Modifier.weight(1f),
                    enabled = !checking,
                    loading = checking,
                    onClick = {
                        if (!checking) {
                            check {
                                val result = backend.discover()
                                discovered = result.providers
                                val source = if (result.registryAvailable) "" else "（官方目录暂不可用）"
                                "找到 ${discovered.size} 个本地启动项$source"
                            }
                        }
                    }
                )
                DsButton(
                    text = "ACP 官方目录",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 36.dp,
                    modifier = Modifier.weight(1f),
                    leadingIcon = DsRoundedIcons.External,
                    onClick = { runCatching { uriHandler.openUri("https://agentclientprotocol.com") } }
                )
            }

            status?.let { msg ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = msg,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val newCandidates = discovered.filterNot { found ->
                found.id == "agy" || found.usesAgyAccount || providers.any { it.command == found.command }
            }
            if (newCandidates.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                DsHairlineDivider()
                newCandidates.forEachIndexed { idx, candidate ->
                    if (idx > 0) DsHairlineDivider()
                    ai.antigem.ui.designsystem.DsSettingsRow(
                        title = candidate.name,
                        subtitle = candidate.command.first(),
                        trailingText = "添加",
                        showChevron = true,
                        onClick = { editing = candidate.copy(id = AcpPreferences.newId()) }
                    )
                }
            }
        }
    }

    deleting?.let { provider ->
        DsConfirmDialog(
            title = "移除 ${provider.name}？",
            message = "历史会话保留注册时的 Provider 配置。",
            confirmLabel = "移除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = { preferences.remove(provider.id); deleting = null },
            onDismiss = { deleting = null }
        )
    }

    editing?.let { custom ->
        var name by remember { mutableStateOf(custom.name) }
        var executable by remember { mutableStateOf(custom.command.firstOrNull().orEmpty()) }
        var arguments by remember { mutableStateOf(custom.command.drop(1).joinToString("\n")) }
        var directory by remember { mutableStateOf(custom.directory) }
        var environment by remember { mutableStateOf(custom.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
        var mcp by remember { mutableStateOf(custom.mcpServers.takeIf { it.isNotEmpty() }?.toString().orEmpty()) }
        val servers = if (mcp.isBlank()) JsonArray(emptyList()) else runCatching { Json.parseToJsonElement(mcp) as? JsonArray }.getOrNull()
        val lines = environment.lineSequence().filter(String::isNotBlank).toList()
        val valid = servers != null && servers.all { it is JsonObject } && name.isNotBlank() && executable.isNotBlank() &&
            (directory.isBlank() || directory.startsWith("/")) &&
            lines.all { it.substringBefore('=').matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '=' in it }
        DsConfirmDialog(
            title = "自定义 ACP Provider",
            confirmLabel = "保存",
            dismissLabel = "取消",
            confirmEnabled = valid,
            onDismiss = { editing = null },
            onConfirm = {
                val command = listOf(executable.trim()) + arguments.lines().filter(String::isNotBlank)
                val overrides = lines.associate { it.substringBefore('=') to it.substringAfter('=') }
                preferences.save(
                    custom.copy(
                        name = name.trim(),
                        command = command,
                        directory = directory.trim(),
                        environment = overrides,
                        usesAgyAccount = custom.usesAgyAccount && command == custom.command && overrides == custom.environment,
                        mcpServers = servers ?: JsonArray(emptyList()),
                    )
                )
                editing = null
            }
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsTextField(value = name, onValueChange = { name = it }, label = "名称", modifier = Modifier.fillMaxWidth(), placeholder = "例如 my-agent", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsTextField(value = executable, onValueChange = { executable = it }, label = "可执行程序", modifier = Modifier.fillMaxWidth(), placeholder = "例如 npx 或 /usr/bin/my-agent", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsTextField(value = arguments, onValueChange = { arguments = it }, label = "启动参数，每行一个", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "每行一个参数，例如 --stdio", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsTextField(value = directory, onValueChange = { directory = it }, label = "工作目录（可选）", modifier = Modifier.fillMaxWidth(), placeholder = "例如 /sdcard/Projects", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsTextField(value = environment, onValueChange = { environment = it }, label = "环境变量，每行 NAME=value", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "NAME=value", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsTextField(value = mcp, onValueChange = { mcp = it }, label = "MCP servers（ACP JSON 数组，可选）", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "例如 [{\"name\":\"fs\",\"command\":\"...\"}]", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            }
        }
    }
}

// Advanced AGY ACP startup permission setting.
@Composable
fun AgyAcpPermissionControl() {
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return
    val context = LocalContext.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val fullAccess by preferences.agyFullAccessState.collectAsState()
    val sessions by backend.sessions.collectAsState()
    val canChange = sessions.let { backend.canReloadAgyPermissions() }
    var confirmEnable by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun apply(value: Boolean) {
        error = if (backend.reloadAgyPermissions(value)) null
            else "AGY 尚有运行任务或权限请求，请先完成或停止任务，再修改启动权限。"
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("ACP 跳过工具审批", style = AntiGemDesign.typography.rowTitle)
                Text("关闭时遵循 CLI 原生权限策略 · 影响所有本地 AGY ACP 会话", style = AntiGemDesign.typography.rowSubtitle)
            }
            SettingsSwitch(fullAccess, onCheckedChange = {
                if (!canChange) error = "请先完成或停止 AGY 任务。"
                else if (it) confirmEnable = true else apply(false)
            })
        }
        if (!canChange) Text("任务运行中：权限模式暂不可切换。", style = AntiGemDesign.typography.rowSubtitle)
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    }
    if (confirmEnable) ai.antigem.ui.designsystem.DsConfirmDialog(
        title = "启用 AGY 跳过工具审批？",
        message = "官方 --dangerously-skip-permissions 会自动批准工具权限请求。所有本地 AGY ACP 会话将以此参数重新连接；这不是沙箱隔离。仅在信任代码与工具时启用。",
        confirmLabel = "启用", dismissLabel = "取消", confirmEnabled = canChange,
        onDismiss = { confirmEnable = false },
        onConfirm = { confirmEnable = false; apply(true) }
    )
}
